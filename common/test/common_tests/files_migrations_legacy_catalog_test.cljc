;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-legacy-catalog-test
  (:require
   [app.common.data :as d]
   [app.common.files.migrations :as cfm]
   [app.common.files.revision-replay :as replay]
   [app.common.files.swap-slots :as cfss]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]
   [common-tests.files-migration-catalog-test :as catalog]))

(t/use-fixtures :each catalog/with-wire-redo)

(def ^:private page-id #uuid "00000000-0000-0000-0000-000000000001")
(def ^:private objects-path [:pages-index page-id :objects])

(defn- with-page-shapes
  [data shapes]
  (update-in data objects-path merge (d/index-by :id shapes)))

(defn- get-object
  [data shape]
  (get (get-in data objects-path) (:id shape)))

(defn- migrate-one-shape
  [shape step]
  (-> {}
      (with-page-shapes [shape])
      (cfm/migrate-data step)
      (get-object shape)))

(defn- make-historical-file
  [shapes root-children]
  (let [file (ctf/make-file {:name "Historical file"} :page-id page-id)]
    (update file :data #(-> %
                            (with-page-shapes shapes)
                            (assoc-in (conj objects-path uuid/zero :shapes) root-children)))))

(defn- migrate-pending
  [file & steps]
  (-> file
      (assoc :migrations (apply disj cfm/available-migrations steps))
      (cfm/migrate-file (delay {}))))

(defn- make-shape
  [shape-type attrs]
  (cts/setup-shape (merge {:id (uuid/next) :type shape-type
                           :name "Historical shape" :x 0 :y 0 :width 20 :height 30
                           :parent-id uuid/zero :frame-id uuid/zero}
                          attrs)))

(def ^:private segments
  [{:command :move-to :params {:x 10 :y 20}}
   {:command :line-to :params {:x 40 :y 60}}])

(defn- make-curve
  []
  (-> (make-shape :path {:content segments})
      (dissoc :content)
      (assoc :type :curve
             :segments [(gpt/point 10 20) (gpt/point 40 60)]
             :close? true)))

(t/deftest legacy-3-converts-point-segments-and-recomputes-board-bounds
  (let [curve   (make-curve)
        frame   (assoc (make-shape :frame {:x 4 :y 8 :width 12 :height 16})
                       :selrect (grc/make-rect 100 200 40 30))
        data    (with-page-shapes {} [curve frame])
        result  (cfm/migrate-data data "legacy-3")
        path'   (get-object result curve)
        frame'  (get-object result frame)
        content (vec (:content path'))]
    (t/is (= :path (:type path')))
    (t/is (not (contains? path' :segments)))
    (t/is (not (contains? path' :close?)))
    (t/is (= [:move-to :line-to :close-path] (mapv :command content)))
    (t/is (== 40 (get-in content [1 :params :x])))
    (t/is (== 60 (get-in content [1 :params :y])))
    (t/is (= (grc/make-rect 10.0 20.0 30.0 40.0) (:selrect path')))
    (t/is (= (grc/make-rect 4 8 12 16) (:selrect frame')))
    (t/is (= (grc/rect->points (grc/make-rect 4 8 12 16)) (:points frame')))))

(defn- make-group
  [parent-id child-ids]
  (make-shape :group {:parent-id parent-id :shapes child-ids}))

(t/deftest legacy-8-cascades-empty-group-deletion-in-stored-components
  (let [component-id (uuid/next)
        parent       (make-group uuid/zero [])
        empty-child  (make-group (:id parent) [])
        survivor     (make-shape :rect {})
        parent       (assoc parent :shapes [(:id empty-child)])
        component    {:id component-id :name "Stored component" :deleted true
                      :legacy-nil nil :objects (d/index-by :id [parent empty-child survivor])}
        data         {:components {component-id component}}
        changes      (cfm/emit-migration data "legacy-8")
        result       (cfm/migrate-data data "legacy-8")]
    (t/is (= [:delete :delete :modify] (mapv :op changes)))
    (t/is (= #{(:id parent) (:id empty-child)} (into #{} (map :id) (take 2 changes))))
    (t/is (= {:type :patch-entry :section :components :id component-id :op :modify :remove [:legacy-nil]}
             (peek changes)))
    (t/is (= {:id component-id :name "Stored component" :deleted true
              :objects {(:id survivor) survivor}}
             (get-in result [:components component-id])))
    (t/is (= result (cfm/migrate-data result "legacy-8")))))

(defn- make-dangling-group-branch
  []
  (let [parent (make-group uuid/zero [])
        child  (make-group (:id parent) [(uuid/next)])]
    [(assoc parent :shapes [(:id child)]) child]))

(t/deftest legacy-9-deletes-groups-with-only-dangling-children-and-unlinks-them
  (let [[parent child] (make-dangling-group-branch)
        survivor       (make-shape :rect {})
        file           (make-historical-file [parent child survivor] [(:id parent) (:id survivor)])
        changes        (cfm/emit-migration (:data file) "legacy-9")
        result         (cfm/migrate-data (:data file) "legacy-9")
        objects        (get-in result objects-path)]
    (t/is (= [:delete :delete :modify] (mapv :op changes)))
    (t/is (= #{(:id parent) (:id child)} (into #{} (map :id) (take 2 changes))))
    (t/is (= {:type :patch-entry :page-id page-id :id uuid/zero :op :modify :set {:shapes [(:id survivor)]}}
             (peek changes)))
    (t/is (= #{uuid/zero (:id survivor)} (set (keys objects))))
    (t/is (= [(:id survivor)] (get-in objects [uuid/zero :shapes])))
    (t/is (= survivor (get objects (:id survivor))))
    (t/is (= result (cfm/migrate-data result "legacy-9")))))

(t/deftest legacy-9-targets-an-empty-group-by-its-slot-on-a-nil-page
  (let [group  (make-group uuid/zero [])
        id     (:id group)
        file   (make-historical-file [group] [id])
        page   (get-in file [:data :pages-index page-id])
        data   {:pages-index {nil (-> page
                                      (assoc :id nil)
                                      (assoc-in [:objects id :id] nil))}}
        redo   (cfm/emit-migration data "legacy-9")
        result (cfm/migrate-data data "legacy-9")]
    (t/is (= [{:type :patch-entry :page-id nil :id id :op :delete}
              {:type :patch-entry :page-id nil :id uuid/zero :op :modify :set {:shapes []}}]
             redo))
    (t/is (= #{uuid/zero} (set (keys (get-in result [:pages-index nil :objects])))))))

(t/deftest legacy-11-drops-missing-board-children-without-reordering-the-survivors
  (let [frame  (make-shape :frame {})
        first' (make-shape :rect {:parent-id (:id frame) :frame-id (:id frame)})
        last'  (make-shape :rect {:parent-id (:id frame) :frame-id (:id frame)})
        frame  (assoc frame :shapes [(:id first') (uuid/next) (:id last')])
        data   (with-page-shapes {} [frame first' last'])
        result (cfm/migrate-data data "legacy-11")]
    (t/is (= [(:id first') (:id last')] (:shapes (get-object result frame))))
    (t/is (= first' (get-object result first')))
    (t/is (= last' (get-object result last')))))

(t/deftest legacy-11-replaces-a-present-nil-page-without-creating-an-absent-page
  (let [data {:pages-index {nil nil}}
        redo (cfm/emit-migration data "legacy-11")]
    (t/is (= [{:type :patch-entry :section :pages-index :id nil :op :replace :value {:objects {}}}]
             redo))
    (t/is (= {:pages-index {nil {:objects {}}}} (cfm/migrate-data data "legacy-11")))
    (t/is (= [] (cfm/emit-migration {:pages-index {}} "legacy-11")))))

(t/deftest legacy-14-removes-container-metadata-without-replacing-objects
  (let [data   (-> (make-historical-file [] [])
                   :data
                   (assoc-in [:pages-index page-id :legacy-nil] nil))
        redo   (cfm/emit-migration data "legacy-14")
        result (cfm/migrate-data data "legacy-14")]
    (t/is (= [{:type :patch-entry :section :pages-index :id page-id :op :modify
               :remove [:legacy-nil]}]
             redo))
    (t/is (identical? (get-in data objects-path) (get-in result objects-path)))
    (t/is (not (contains? (get-in result [:pages-index page-id]) :legacy-nil)))))

(t/deftest legacy-tree-chain-removes-empty-and-dangling-groups-and-rebuilds-the-root
  (let [[parent child] (make-dangling-group-branch)
        empty-group    (make-group uuid/zero [])
        curve          (make-curve)
        other          (make-shape :rect {})
        children       (map :id [parent empty-group curve other])
        file           (make-historical-file [parent child empty-group curve other] children)
        base           (:data file)
        step-2         (cfm/migrate-data base "legacy-2")
        step-3         (cfm/migrate-data step-2 "legacy-3")
        step-8         (cfm/migrate-data step-3 "legacy-8")
        step-9         (cfm/migrate-data step-8 "legacy-9")
        step-10        (cfm/migrate-data step-9 "legacy-10")
        result         (:data (migrate-pending file "legacy-33" "legacy-10" "legacy-9"
                                               "legacy-8" "legacy-3" "legacy-2"))
        root           (get-in result (conj objects-path uuid/zero))]
    (t/is (vector? (get-in step-2 (conj objects-path uuid/zero :shapes))))
    (t/is (= :path (:type (get-object step-3 curve))))
    (t/is (not (get-object step-8 empty-group)))
    (t/is (= child (get-object step-8 child)))
    (t/is (not (get-object step-9 child)))
    (t/is (not (get-object step-9 parent)))
    (t/is (nil? (get-in step-10 (conj objects-path uuid/zero :selrect))))
    (t/is (grc/rect? (:selrect root)))
    (t/is (= 4 (count (:points root))))
    (t/is (= [(:id curve) (:id other)] (:shapes root)))
    (t/is (= other (get-object result other)))
    (t/is (= :path (:type (get-object result curve))))))

(t/deftest legacy-33-rebuilds-root-bounds-and-fixes-both-self-links
  (let [child  (make-shape :rect {})
        file   (make-historical-file [child] [(:id child)])
        loc    (conj objects-path uuid/zero)
        data   (update-in (:data file) loc assoc :parent-id (uuid/next) :frame-id (uuid/next)
                          :selrect (grc/make-rect 100 200 10 20) :points [])
        result (cfm/migrate-data data "legacy-33")
        root   (get-in result loc)]
    (t/is (= uuid/zero (:parent-id root) (:frame-id root)))
    (t/is (= (grc/make-rect 0 0 0.01 0.01) (:selrect root)))
    (t/is (= 4 (count (:points root))))
    (t/is (= [(:id child)] (:shapes root)))
    (t/is (= child (get-object result child)))))

(t/deftest legacy-frame-id-repair-uses-nearest-board-and-preserves-unknown-ancestors
  (let [frame    (make-shape :frame {})
        nested  (make-shape :frame {:parent-id (:id frame) :frame-id (:id frame)})
        group   (make-group (:id nested) [])
        child   (make-shape :rect {:parent-id (:id group) :frame-id (:id frame)})
        orphan  (make-shape :rect {:parent-id (uuid/next) :frame-id (:id frame)})
        data    (with-page-shapes {} [frame nested group child orphan])
        result  (cfm/migrate-data data "legacy-28")]
    (t/is (= (:id nested) (:frame-id (get-object result child))))
    (t/is (= orphan (get-object result orphan)))))

(t/deftest legacy-11-28-and-45-repair-board-children-and-the-childs-backlinks
  (let [frame      (make-shape :frame {})
        child      (make-shape :rect {:frame-id (:id frame) :parent-id (:id frame)})
        recovered  (assoc child :parent-id nil)
        displaced  (assoc (make-shape :rect {:parent-id (:id frame)}) :frame-id uuid/zero)
        frame      (assoc frame :shapes [(:id displaced) (uuid/next) (:id recovered)])
        file       (make-historical-file [frame recovered displaced] [(:id frame)])
        result     (:data (migrate-pending file "legacy-45" "legacy-28" "legacy-11"))]
    (t/is (= [(:id displaced) (:id recovered)] (:shapes (get-object result frame))))
    (t/is (= (:id frame) (:frame-id (get-object result displaced))))
    (t/is (= (:id frame) (:parent-id (get-object result recovered))))))

(t/deftest legacy-grid-auto-size-is-normalized-before-promotion-to-page-defaults
  (let [file     (make-historical-file [] [])
        location [:data :pages-index page-id]
        column   {:size :auto :gutter 8 :color {:color "#112233" :opacity 0.5}}
        file     (-> file
                     (assoc-in (conj location :options :saved-grids :column) column)
                     (assoc-in [:data :pages-index nil :options :saved-grids :column] column))
        result   (migrate-pending file "legacy-57" "legacy-55" "legacy-12")
        page     (get-in result location)
        expected (assoc column :size nil)]
    (t/is (= expected (get-in page [:options :saved-grids :column])))
    (t/is (= expected (get-in page [:default-grids :column])))
    (t/is (contains? (get-in page [:default-grids :column]) :size))
    (t/is (not (contains? (get-in result [:data :pages-index]) nil)))))

(defn- make-image
  [attrs]
  (let [metadata {:id (uuid/next) :width 20 :height 30 :mtype "image/png"}]
    (make-shape :image (assoc attrs :metadata metadata))))

(t/deftest legacy-14-clears-only-default-gray-images-and-their-board-thumbnails
  (let [board   (make-shape :frame {:thumbnail "stale"})
        keep    (make-shape :frame {:thumbnail "keep"})
        gray    (make-image {:parent-id (:id board) :frame-id (:id board)
                             :fill-color "#b1b2b5" :fill-opacity 1})
        custom  (make-image {:parent-id (:id keep) :frame-id (:id keep)
                             :fill-color "#112233" :fill-opacity 1})
        data    (with-page-shapes {} [board keep gray custom])
        result  (cfm/migrate-data data "legacy-14")]
    (t/is (= (dissoc gray :fill-color :fill-opacity) (get-object result gray)))
    (t/is (= (dissoc board :thumbnail) (get-object result board)))
    (t/is (= custom (get-object result custom)))
    (t/is (= keep (get-object result keep)))))

(t/deftest legacy-17-clears-only-a-matching-opaque-default-image-fill
  (let [gray    (make-image {:fill-color "#7b7d85" :fill-opacity 1
                             :fills [{:fill-color "#7B7D85" :fill-opacity 1}]})
        tinted  (assoc gray :fills [{:fill-color "#7B7D85" :fill-opacity 0.5}])
        changed (assoc gray :fills [{:fill-color "#112233" :fill-opacity 1}])]
    (t/is (= (assoc gray :fills []) (migrate-one-shape gray "legacy-17")))
    (t/is (= tinted (migrate-one-shape tinted "legacy-17")))
    (t/is (= changed (migrate-one-shape changed "legacy-17")))))

(t/deftest historical-images-keep-media-custom-fills-and-radii-as-rectangles
  (let [board     (make-shape :frame {:thumbnail "stale"})
        gray      (-> (make-image {:parent-id (:id board) :frame-id (:id board)
                                   :fill-color "#b1b2b5" :fill-opacity 1})
                      (dissoc :fills :r1 :r2 :r3 :r4))
        custom    (-> (make-image {:parent-id (:id board) :frame-id (:id board)
                                   :fill-color "#112233" :fill-opacity 0.5 :rx 6 :ry 4})
                      (dissoc :fills :r1 :r2 :r3 :r4))
        board     (assoc board :shapes [(:id gray) (:id custom)])
        file      (make-historical-file [board gray custom] [(:id board)])
        radii     (cfm/migrate-data (:data file) "legacy-13")
        color     (cfm/migrate-data radii "legacy-14")
        fills     (cfm/migrate-data color "legacy-16")
        result    (:data (migrate-pending file "0013-clear-invalid-strokes-and-fills"
                                          "0005-deprecate-image-type" "legacy-66"
                                          "legacy-16" "legacy-14" "legacy-13"))
        gray'     (get-object result gray)
        custom'   (get-object result custom)
        gray-fill {:fill-image (assoc (:metadata gray) :keep-aspect-ratio false) :fill-opacity 1}
        custom-fill {:fill-image (assoc (:metadata custom) :keep-aspect-ratio false) :fill-opacity 1}]
    (t/is (= {:rx 0 :ry 0} (select-keys (get-object radii gray) [:rx :ry])))
    (t/is (not (contains? (get-object color gray) :fill-color)))
    (t/is (not (contains? (get-object color board) :thumbnail)))
    (t/is (= [{:fill-color "#112233" :fill-opacity 0.5}] (:fills (get-object fills custom))))
    (t/is (= :rect (:type gray') (:type custom')))
    (t/is (= [gray-fill] (:fills gray')))
    (t/is (= [custom-fill {:fill-color "#112233" :fill-opacity 0.5}] (:fills custom')))
    (t/is (not (contains? custom' :metadata)))
    (t/is (= {:r1 6 :r2 6 :r3 6 :r4 6} (select-keys custom' [:r1 :r2 :r3 :r4])))))

(t/deftest a-default-fill-added-from-flat-image-attrs-is-cleared-before-image-conversion
  (let [image  (dissoc (make-image {:fill-color "#7b7d85" :fill-opacity 1}) :fills)
        file   (make-historical-file [image] [(:id image)])
        data   (:data file)
        wrapped (cfm/migrate-data data "legacy-16")
        cleared (cfm/migrate-data wrapped "legacy-17")
        result  (:data (migrate-pending file "legacy-16" "legacy-17" "0005-deprecate-image-type"
                                        "0013-clear-invalid-strokes-and-fills"))]
    (t/is (= [{:fill-color "#7b7d85" :fill-opacity 1}] (:fills (get-object wrapped image))))
    (t/is (= [] (:fills (get-object cleared image))))
    (t/is (= [{:fill-image (assoc (:metadata image) :keep-aspect-ratio false)
               :fill-opacity 1}]
             (:fills (get-object result image))))))

(def ^:private text-node-path [:content :children 0 :children 0 :children 0])

(defn- make-text
  [span attrs]
  (make-shape :text (assoc attrs :content {:type "root"
                                           :children [{:type "paragraph-set"
                                                       :children [{:type "paragraph"
                                                                   :children [span]}]}]})))

(defn- get-text-node
  [shape]
  (get-in shape text-node-path))

(def ^:private solid-fill {:fill-color "#112233" :fill-opacity 0.5})

(def ^:private position-fragment
  {:x 5 :y 15 :width 5 :height 7 :text "Text" :fills [solid-fill]})

(t/deftest legacy-18-removes-derived-layout-without-changing-content
  (let [text   (make-text {:text "Text"} {:position-data [position-fragment]})
        rect   (make-shape :rect {:position-data [position-fragment]})
        data   (with-page-shapes {} [text rect])
        result (cfm/migrate-data data "legacy-18")]
    (t/is (= (dissoc text :position-data) (get-object result text)))
    (t/is (= rect (get-object result rect)))))

(t/deftest legacy-19-drops-only-derived-layout-outside-the-text-bounds
  (let [near   (make-text {:text "Text"} {:position-data [position-fragment]})
        far    (make-text {:text "Text"} {:position-data [(assoc position-fragment :x 500)]})
        data   (with-page-shapes {} [near far])
        result (cfm/migrate-data data "legacy-19")]
    (t/is (= near (get-object result near)))
    (t/is (= (dissoc far :position-data) (get-object result far)))))

(t/deftest only-overlapping-layout-can-supply-missing-text-fills
  (let [near   (make-text {:text "Text"} {:position-data [position-fragment]})
        far    (make-text {:text "Text"} {:position-data [(assoc position-fragment :x 500)]})
        file   (make-historical-file [near far] [(:id near) (:id far)])
        result (:data (migrate-pending file "0016-copy-fills-from-position-data-to-text-node"
                                       "legacy-19"))]
    (t/is (= {:text "Text" :fills [solid-fill]} (get-text-node (get-object result near))))
    (t/is (= [position-fragment] (:position-data (get-object result near))))
    (t/is (= {:text "Text"} (get-text-node (get-object result far))))
    (t/is (not (contains? (get-object result far) :position-data)))))

(t/deftest legacy-29-nils-non-uuid-text-refs-and-preserves-valid-uuid-refs
  (let [ok-id (uuid/next)
        span  {:text "Text" :typography-ref-file ok-id :typography-ref-id (str ok-id)
               :fill-color-ref-file "stale" :fill-color-ref-id ok-id}
        text  (make-text span {})
        fixed (migrate-one-shape text "legacy-29")]
    (t/is (= (assoc span :typography-ref-id nil :fill-color-ref-file nil)
             (get-text-node fixed)))
    (t/is (= fixed (migrate-one-shape fixed "legacy-29")))))

(t/deftest legacy-43-normalizes-text-font-numbers-and-filters-invalid-fills
  (let [span   {:text "Text" :font-size 12 :font-weight 700 :font-family nil
                :fills [{:fill-color "invalid"} solid-fill]}
        text   (make-text span {})
        result (migrate-one-shape text "legacy-43")]
    (t/is (= {:text "Text" :font-size "12" :font-weight "700" :fills [solid-fill]}
             (get-text-node result)))
    (t/is (= result (migrate-one-shape result "legacy-43")))))

(t/deftest legacy-text-chain-clears-stale-layout-and-normalizes-content
  (let [typography (uuid/next)
        text       (make-text {:text "Text" :font-size 12 :font-weight 700
                               :typography-ref-file typography :typography-ref-id (str typography)}
                              {:position-data [position-fragment]})
        file       (make-historical-file [text] [(:id text)])
        cleared    (cfm/migrate-data (:data file) "legacy-18")
        refs       (cfm/migrate-data cleared "legacy-29")
        result     (:data (migrate-pending file "legacy-43" "legacy-29" "legacy-18"))
        text'      (get-object result text)]
    (t/is (not (contains? (get-object cleared text) :position-data)))
    (t/is (= "12" (:font-size (get-text-node text'))))
    (t/is (= "700" (:font-weight (get-text-node text'))))
    (t/is (= typography (:typography-ref-file (get-text-node text'))))
    (t/is (nil? (:typography-ref-id (get-text-node (get-object refs text)))))
    (t/is (not (contains? (get-text-node text') :typography-ref-id)))
    (t/is (not (contains? text' :position-data)))))

(def ^:private gradient
  {:type "linear" :start-x 0 :start-y 0 :end-x 1 :end-y 1 :width 1
   :stops [{:color "#112233" :offset 0}]})

(t/deftest legacy-38-keywordizes-gradients-in-shape-fills-and-text-data
  (let [paint  {:fill-color-gradient gradient}
        text   (make-text (assoc paint :text "Text")
                          {:fills [paint] :position-data [(assoc position-fragment :fills [paint])]})
        result (migrate-one-shape text "legacy-38")
        fixed  (assoc-in paint [:fill-color-gradient :type] :linear)]
    (t/is (= [fixed] (:fills result)))
    (t/is (= (assoc fixed :text "Text") (get-text-node result)))
    (t/is (= [fixed] (get-in result [:position-data 0 :fills])))))

(t/deftest legacy-56-clears-invalid-fills-and-removes-only-a-nil-shape-ref
  (let [fills  [{:fill-color "invalid"} solid-fill]
        text   (-> (make-text {:text "Text" :fills fills} {:fills fills})
                   (assoc :shape-ref nil))
        result (migrate-one-shape text "legacy-56")
        ref-id (uuid/next)]
    (t/is (not (contains? result :shape-ref)))
    (t/is (= [solid-fill] (:fills result) (:fills (get-text-node result))))
    (t/is (= ref-id (:shape-ref (migrate-one-shape (assoc text :shape-ref ref-id) "legacy-56"))))))

(t/deftest string-gradient-types-are-repaired-before-invalid-fills-are-filtered
  (let [paint   {:fill-color-gradient gradient}
        shape   (make-shape :rect {:fills [paint {:fill-color "invalid"}]})
        file    (make-historical-file [shape] [(:id shape)])
        result  (:data (migrate-pending file "legacy-56" "legacy-38"))
        fixed   (assoc-in paint [:fill-color-gradient :type] :linear)]
    (t/is (= [fixed] (:fills (get-object result shape))))))

(defn- make-old-svg
  []
  (make-shape :rect {:svg-attrs {:fill-rule "evenodd" :not-an-svg-prop "drop"}
                     :svg-viewbox {:x 2 :y 4 :width 20 :height 30}}))

(t/deftest legacy-32-converts-historical-svg-props-and-viewbox-type
  (let [shape  (make-old-svg)
        result (migrate-one-shape shape "legacy-32")]
    (t/is (= {:fillRule "evenodd"} (:svg-attrs result)))
    (t/is (grc/rect? (:svg-viewbox result)))
    (t/is (= (grc/make-rect 2 4 20 30) (:svg-viewbox result)))))

(t/deftest legacy-svg-props-return-to-storage-spelling-with-a-typed-viewbox
  (let [shape    (make-old-svg)
        file     (make-historical-file [shape] [(:id shape)])
        legacy   (cfm/migrate-data (:data file) "legacy-32")
        result   (migrate-pending file "0037-fix-shape-svg-attrs-and-defs-v2" "legacy-32")
        shape'   (get-object (:data result) shape)]
    (t/is (= {:fillRule "evenodd"} (:svg-attrs (get-object legacy shape))))
    (t/is (grc/rect? (:svg-viewbox (get-object legacy shape))))
    (t/is (= {:fill-rule "evenodd"} (:svg-attrs shape')))
    (t/is (grc/rect? (:svg-viewbox shape')))
    (t/is (contains? (:features result) "fdata/shape-data-type"))))

(t/deftest legacy-39-seeds-missing-path-and-boolean-content-without-replacing-present-values
  (let [path    (dissoc (make-shape :path {:content segments}) :content)
        bool    (-> (make-shape :bool {:bool-type :union})
                    (dissoc :content :bool-content))
        present (assoc path :content nil)]
    (t/is (= [] (:content (migrate-one-shape path "legacy-39"))))
    (t/is (= [] (:bool-content (migrate-one-shape bool "legacy-39"))))
    (t/is (= present (migrate-one-shape present "legacy-39")))))

(t/deftest legacy-empty-boolean-children-and-content-become-a-valid-binary-path
  (let [bool    (-> (make-shape :bool {:bool-type :union})
                    (dissoc :content :bool-content :shapes))
        file    (make-historical-file [bool] [(:id bool)])
        data    (:data file)
        seeded  (cfm/migrate-data data "legacy-39")
        renamed (cfm/migrate-data seeded "0002-normalize-bool-content-v2")
        result  (:data (migrate-pending file "0003-convert-path-content-v2" "legacy-42"
                                        "0002-normalize-bool-content-v2" "legacy-39"))
        bool'   (get-object result bool)]
    (t/is (= [] (:bool-content (get-object seeded bool))))
    (t/is (= [] (:content (get-object renamed bool))))
    (t/is (not (contains? bool' :bool-content)))
    (t/is (= [] (:shapes bool')))
    (t/is (path/content? (:content bool')))
    (t/is (empty? (vec (:content bool'))))))

(defn- make-frame-with-path-content
  []
  (let [rect (grc/make-rect 10 20 30 40)]
    (make-shape :frame {:content segments :shapes [] :selrect rect})))

(t/deftest legacy-40-reclassifies-an-empty-board-with-path-content
  (let [frame  (make-frame-with-path-content)
        normal (assoc frame :shapes [(uuid/next)])
        path'  (migrate-one-shape frame "legacy-40")]
    (t/is (= :path (:type path')))
    (t/is (= segments (:content path')))
    (t/is (= (:selrect frame) (:selrect path')))
    (t/is (every? nil? ((juxt :x :y :width :height) path')))
    (t/is (= normal (migrate-one-shape normal "legacy-40")))))

(t/deftest legacy-41-reconstructs-all-scalar-geometry-from-the-selrect
  (let [rect   (assoc (make-shape :rect {:x 5 :y 10 :width 20 :height 30})
                      :x 100 :height nil)
        path   (make-shape :path {:content segments})
        result (migrate-one-shape rect "legacy-41")]
    (t/is (= [5 10 20 30] ((juxt :x :y :width :height) result)))
    (t/is (= (:selrect rect) (:selrect result)))
    (t/is (= path (migrate-one-shape path "legacy-41")))))

(t/deftest legacy-geometry-chain-distinguishes-real-rectangles-from-paths
  (let [old-path (assoc (make-shape :path {:content segments}) :content segments)
        disguised (make-frame-with-path-content)
        rect      (assoc (make-shape :rect {:x 5 :y 10}) :width nil)
        file      (make-historical-file [old-path disguised rect] (mapv :id [old-path disguised rect]))
        cleared   (cfm/migrate-data (:data file) "legacy-34")
        result    (:data (migrate-pending file "0003-convert-path-content-v2" "legacy-41"
                                          "legacy-40" "legacy-34"))
        path'     (get-object result old-path)
        repaired  (get-object result disguised)]
    (t/is (every? nil? ((juxt :x :y :width :height) (get-object cleared old-path))))
    (t/is (= :path (:type repaired)))
    (t/is (every? nil? ((juxt :x :y :width :height) path')))
    (t/is (every? nil? ((juxt :x :y :width :height) repaired)))
    (t/is (path/content? (:content path')))
    (t/is (= (path/content segments) (:content repaired)))
    (t/is (= [5 10 20 30] ((juxt :x :y :width :height) (get-object result rect))))))

(t/deftest legacy-thumbnail-flag-survives-thumbnail-cache-removal
  (let [board  (make-shape :frame {:use-for-thumbnail? false :thumbnail "old cache"})
        file   (make-historical-file [board] [(:id board)])
        result (:data (migrate-pending file "legacy-46" "legacy-31"))
        board' (get-object result board)]
    (t/is (contains? board' :use-for-thumbnail))
    (t/is (false? (:use-for-thumbnail board')))
    (t/is (not (contains? board' :thumbnail)))
    (t/is (not (contains? board' :use-for-thumbnail?)))))

(defn- make-click
  [destination]
  {:event-type :click :action-type :navigate :destination destination})

(t/deftest interaction-cleanup-precedes-revealing-valid-navigation-targets
  (let [valid    (make-shape :frame {:hide-in-viewer true})
        unlinked (make-shape :frame {:hide-in-viewer true})
        source   (make-shape :rect {:hide-in-viewer true
                                    :interactions [(make-click (:id valid)) (make-click (uuid/next))]})
        file     (make-historical-file [valid unlinked source] (mapv :id [valid unlinked source]))
        data     (:data file)
        links    (cfm/migrate-data data "legacy-7")
        result   (:data (migrate-pending file "legacy-7" "legacy-49"))]
    (t/is (= [(make-click (:id valid))] (:interactions (get-object links source))))
    (t/is (= (:interactions (get-object links source)) (:interactions (get-object result source))))
    (t/is (not (contains? (get-object result source) :hide-in-viewer)))
    (t/is (not (contains? (get-object result valid) :hide-in-viewer)))
    (t/is (= unlinked (get-object result unlinked)))))

(t/deftest legacy-51-retains-valid-library-colors-instead-of-clearing-the-section
  (let [id      (uuid/next)
        bad-id  (uuid/next)
        valid   {:id id :name "Valid" :color "#112233" :opacity 0.5}
        bad     {:id bad-id :name "Damaged" :color "#112233" :opacity -1}
        data    {:colors {id valid bad-id bad}}
        result  (cfm/migrate-data data "legacy-51")]
    (t/is (= {:colors {id valid}} result))
    (t/is (= result (cfm/migrate-data result "legacy-51")))))

(t/deftest legacy-flex-wrap-and-row-direction-use-current-layout-keywords
  (let [board  (make-shape :frame {:layout :flex :layout-wrap-type :no-wrap :layout-flex-dir :reverse-row})
        file   (make-historical-file [board] [(:id board)])
        result (:data (migrate-pending file "0017-fix-layout-flex-dir" "legacy-52"))
        board' (get-object result board)]
    (t/is (= :nowrap (:layout-wrap-type board')))
    (t/is (= :row-reverse (:layout-flex-dir board')))))

(t/deftest legacy-shadow-filtering-precedes-reversing-the-stack
  (let [make-shadow (fn [color]
                      {:id (uuid/next) :style :drop-shadow :offset-x 1 :offset-y 2
                       :blur 3 :spread 0 :hidden false :color color})
        first'      (make-shadow {:color "#112233" :opacity 1 :ref-id nil})
        last'       (make-shadow {:color "#445566" :opacity 0.5})
        broken      (make-shadow {:opacity 1})
        rect        (make-shape :rect {:shadow [first' broken last']})
        file        (make-historical-file [rect] [(:id rect)])
        result      (:data (migrate-pending file "legacy-67" "legacy-54"))
        clean       (update first' :color dissoc :ref-id)]
    (t/is (= [last' clean] (:shadow (get-object result rect))))))

(t/deftest legacy-text-touched-strings-are-normalized-before-restoring-the-aggregate-group
  (let [text   (make-text {:text "Text"} {:touched ["text-content-text" "name-group"]})
        file   (make-historical-file [text] [(:id text)])
        result (:data (migrate-pending file "0011-fix-invalid-text-touched-flags" "legacy-59"))]
    (t/is (= #{:text-content-text :content-group :name-group}
             (:touched (get-object result text))))))

(t/deftest legacy-root-nil-cleanup-replays-alongside-thumbnail-removal
  (let [board     (make-shape :frame {:thumbnail "old cache"})
        file      (-> (make-historical-file [board] [(:id board)])
                      (assoc-in [:data :unknown-legacy-field] nil)
                      (assoc-in [:data :legacy-metadata] {:nested nil}))
        result    (migrate-pending file "legacy-46" "legacy-37")
        changes   (cfm/get-emitted-changes result)
        payload   (-> {:commits [{:redo-changes changes}]} transit/encode-str transit/decode-str)
        replayed  (:data (replay/apply-revision file payload))]
    (t/is (= [:patch-data :patch-entry] (mapv :type changes)))
    (t/is (= (:data result) replayed))
    (t/is (not (contains? replayed :unknown-legacy-field)))
    (t/is (= {:nested nil} (:legacy-metadata replayed)))
    (t/is (not (contains? (get-object replayed board) :thumbnail)))))

(defn- make-legacy-copy-tree
  [file-id referenced-file-id]
  (let [outer-id (uuid/next)
        inner-id (uuid/next)
        slot     (uuid/next)
        own-slot (uuid/next)
        main     (make-shape :frame {:main-instance true :component-root true :component-id outer-id
                                     :component-file file-id})
        ref      (cfss/set-swap-slot
                  (make-shape :frame {:parent-id (:id main) :frame-id (:id main)
                                      :component-id inner-id :component-file file-id})
                  slot)
        top      (cfss/set-swap-slot
                  (make-shape :frame {:component-id outer-id :component-root true
                                      :component-file referenced-file-id :shape-ref (:id main)})
                  own-slot)
        inherit  (cfss/set-swap-slot
                  (make-shape :frame {:parent-id (:id top) :frame-id (:id top)
                                      :shape-ref (:id ref) :component-file referenced-file-id
                                      :component-id inner-id :touched #{:name-group}})
                  slot)
        swapped  (cfss/set-swap-slot
                  (assoc inherit :id (uuid/next) :touched #{:name-group})
                  own-slot)
        main     (assoc main :shapes [(:id ref)])
        top      (assoc top :shapes [(:id inherit) (:id swapped)])
        root     (make-shape :frame {:id uuid/zero :shapes [(:id main) (:id top)]})
        row      {:id outer-id :name "Outer" :path "" :main-instance-id (:id main)
                  :main-instance-page page-id}
        data     (-> {:id file-id :pages [page-id] :components {outer-id row}
                      :pages-index {page-id {:id page-id :name "Page with a cloned component"}}}
                     (with-page-shapes [root main ref top inherit swapped]))]
    {:data data :top top :inherit inherit :swapped swapped :reference ref
     :main main :inner-id inner-id :slot slot :own-slot own-slot}))

(t/deftest legacy-47-removes-inherited-slots-even-when-clones-reference-the-old-file-id
  (let [file-id (uuid/next)
        old-id  (uuid/next)
        {:keys [data inherit swapped reference slot own-slot]} (make-legacy-copy-tree file-id old-id)
        result  (cfm/migrate-data data "legacy-47")
        fixed   (get-object result inherit)]
    (t/is (= old-id (:component-file fixed)))
    (t/is (= #{:name-group} (:touched fixed)))
    (t/is (= own-slot (cfss/get-swap-slot (get-object result swapped))))
    (t/is (= slot (cfss/get-swap-slot (get-object result reference))))))

(t/deftest legacy-48-keeps-swap-slots-only-on-nested-copy-heads
  (let [file-id (uuid/next)
        {:keys [data top inherit own-slot slot]} (make-legacy-copy-tree file-id file-id)
        result  (cfm/migrate-data data "legacy-48")]
    (t/is (= own-slot (cfss/get-swap-slot top)))
    (t/is (nil? (cfss/get-swap-slot (get-object result top))))
    (t/is (= slot (cfss/get-swap-slot (get-object result inherit))))))

(t/deftest local-component-file-ids-are-restored-before-cleaning-inherited-swap-slots
  (let [file-id (uuid/next)
        {:keys [data top inherit swapped own-slot]} (make-legacy-copy-tree file-id nil)
        linked  (cfm/migrate-data data "legacy-5")
        slots   (cfm/migrate-data linked "legacy-47")
        file    (update (ctf/make-file {:id file-id :name "Historical swap slots"} :page-id page-id) :data merge data)
        result  (:data (migrate-pending file "legacy-5" "legacy-47" "legacy-48"))]
    (t/is (= file-id (:component-file (get-object linked top))))
    (t/is (= file-id (:component-file (get-object linked inherit))))
    (t/is (= #{:name-group} (:touched (get-object slots inherit))))
    (t/is (= file-id (:component-file (get-object result inherit))))
    (t/is (= #{:name-group} (:touched (get-object result inherit))))
    (t/is (nil? (cfss/get-swap-slot (get-object result top))))
    (t/is (= own-slot (cfss/get-swap-slot (get-object result swapped))))))

(t/deftest renamed-false-component-root-is-removed-before-the-near-main-is-synced
  (let [file-id (uuid/next)
        {:keys [data inherit inner-id]} (make-legacy-copy-tree file-id file-id)
        stale-id (uuid/next)
        corrupt  (-> inherit
                     (dissoc :touched)
                     (assoc :component-root? false :component-id stale-id))
        data     (with-page-shapes data [corrupt])
        renamed  (cfm/migrate-data data "legacy-27")
        earlier  (cfm/migrate-data renamed "0020-sync-component-id-with-near-main")
        file     (update (ctf/make-file {:id file-id :name "Historical component root"} :page-id page-id) :data merge data)
        result   (:data (migrate-pending file "legacy-27" "0020-sync-component-id-with-near-main"
                                         "0022-normalize-component-root-and-resync"))]
    (t/is (false? (:component-root (get-object renamed inherit))))
    (t/is (= stale-id (:component-id (get-object earlier inherit))))
    (t/is (not (contains? (get-object result inherit) :component-root)))
    (t/is (= inner-id (:component-id (get-object result inherit))))))

(defn- make-stored-copy-cycle
  []
  (let [component-id (uuid/next)
        outer        (make-shape :frame {})
        copy-head    (make-shape :frame {:parent-id (:id outer) :component-id (uuid/next)
                                         :component-file (uuid/next) :shape-ref (uuid/next)})
        bad-child    (make-shape :rect {:parent-id (:id copy-head)})
        bad-child    (assoc bad-child :shape-ref (:id bad-child) :touched #{:name-group})
        deeper       (make-shape :frame {:component-id (uuid/next) :component-file (uuid/next)
                                         :parent-id (:id copy-head) :shape-ref (uuid/next)
                                         :touched ["fill-group"]})
        copy-head    (assoc copy-head :shapes [(:id bad-child) (:id deeper)])
        outer        (assoc outer :shapes [(:id copy-head)])
        location     [:components component-id :objects]
        data         (assoc-in {} [:components component-id]
                               {:id component-id :name "Deleted component" :deleted true
                                :objects (d/index-by :id [outer copy-head bad-child deeper])})]
    {:data data :location location :outer outer :head copy-head :bad bad-child :deeper deeper}))

(t/deftest legacy-62-detaches-the-copy-with-a-self-reference-but-not-a-deeper-instance
  (let [{:keys [data location outer head bad deeper]} (make-stored-copy-cycle)
        result  (cfm/migrate-data data "legacy-62")
        objects (get-in result location)
        head'   (get objects (:id head))
        bad'    (get objects (:id bad))]
    (t/is (= outer (get objects (:id outer))))
    (t/is (= (dissoc head :component-id :component-file :shape-ref) head'))
    (t/is (= (dissoc bad :shape-ref :touched) bad'))
    (t/is (= deeper (get objects (:id deeper))))
    (t/is (= result (cfm/migrate-data result "legacy-62")))))

(t/deftest deleted-component-recovery-preserves-normalized-touched-groups-in-a-deeper-instance
  (let [{:keys [data location head bad deeper]} (make-stored-copy-cycle)
        normalized (cfm/migrate-data data "legacy-59")
        file       (update (ctf/make-file {:name "Historical component cycle"}) :data merge data)
        result     (:data (migrate-pending file "legacy-59" "legacy-62"))]
    (t/is (= #{:fill-group} (get-in normalized (conj location (:id deeper) :touched))))
    (t/is (= #{:fill-group} (get-in result (conj location (:id deeper) :touched))))
    (t/is (= (:shape-ref deeper) (get-in result (conj location (:id deeper) :shape-ref))))
    (t/is (not (contains? (get-in result (conj location (:id head))) :component-id)))
    (t/is (not (contains? (get-in result (conj location (:id bad))) :shape-ref)))))

(t/deftest legacy-65-cleans-only-the-expected-plugin-data-scopes
  (let [color-id     (uuid/next)
        typography-id (uuid/next)
        component-id (uuid/next)
        dirty        {:old-plugin nil :active-plugin {"setting" "value"}}
        clean        {:active-plugin {"setting" "value"}}
        rect         (make-shape :rect {:plugin-data dirty})
        location     [:pages-index page-id]
        data         (-> {:plugin-data dirty
                          :colors {color-id {:id color-id :plugin-data dirty}}
                          :typographies {typography-id {:id typography-id :plugin-data dirty}}
                          :components {component-id {:id component-id :plugin-data dirty
                                                     :objects {(:id rect) rect}}}}
                         (with-page-shapes [rect])
                         (assoc-in (conj location :plugin-data) dirty))
        result       (cfm/migrate-data data "legacy-65")]
    (t/is (= clean (:plugin-data result)))
    (t/is (= clean (get-in result (conj location :plugin-data))))
    (t/is (= clean (:plugin-data (get-object result rect))))
    (t/is (= clean (get-in result [:colors color-id :plugin-data])))
    (t/is (= clean (get-in result [:typographies typography-id :plugin-data])))
    (t/is (= clean (get-in result [:components component-id :plugin-data])))
    (t/is (= rect (get-in result [:components component-id :objects (:id rect)])))))

(t/deftest root-and-plugin-data-cleanups-do-not-remove-a-valid-library-color
  (let [valid-id (uuid/next)
        bad-id   (uuid/next)
        valid    {:id valid-id :name "Valid" :color "#112233"}
        bad      {:id bad-id :name "Damaged" :color "invalid"}
        file     (-> (make-historical-file [] [])
                     (assoc-in [:data :colors] {valid-id valid bad-id bad})
                     (assoc-in [:data :dead-field] nil)
                     (assoc-in [:data :plugin-data] {:old-plugin nil :enabled {"name" "value"}}))
        result   (:data (migrate-pending file "legacy-65" "legacy-51" "legacy-37"))]
    (t/is (= {valid-id valid} (:colors result)))
    (t/is (= {:enabled {"name" "value"}} (:plugin-data result)))
    (t/is (not (contains? result :dead-field)))))
