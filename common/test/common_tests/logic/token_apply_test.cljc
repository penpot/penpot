;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.token-apply-test
  (:require
   [app.common.data :as d]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.migrations :as migrations]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.test-helpers.tokens :as tht]
   [app.common.transit :as transit]
   [app.common.types.container :as ctn]
   [app.common.types.modifiers :as ctm]
   [app.common.types.stroke :as stroke]
   [app.common.types.text :as txt]
   [app.common.types.token :as cto]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- edit
  [file label f opts]
  (let [page (thf/current-page file)]
    (-> (pcb/empty-changes nil (:id page))
        (cls/generate-update-shapes [(thi/id label)] f (:objects page) opts))))

(defn- assign
  [file label attr token-name]
  (edit file label #(cto/apply-token-to-shape {:shape % :attributes [attr]
                                               :token {:name token-name}}) {}))

(defn- copy-file
  []
  (-> (thf/sample-file :file)
      (tho/add-minimal-component-with-copy :component :main :copy)
      (ths/update-shape :copy :remote-synced true)))

(t/deftest undo-token-and-derived-value-preserves-independent-copy-overrides
  (let [file    (copy-file)
        names   (assign file :copy :fill "Paint")
        fills   (ths/sample-fills-color :fill-color "#abcdef")
        values  (edit (thf/apply-changes file names) :copy #(assoc % :fills fills)
                      {:ignore-touched true})
        local   (pcb/concat-changes names values)
        peer    (assign file :copy :stroke-color "Border")
        both    (-> file (thf/apply-changes local) (thf/apply-changes peer))
        undone  (thf/apply-undo-changes both local)
        copy    (ths/get-shape undone :copy)
        redone  (ths/get-shape (thf/apply-changes undone local) :copy)]
    (t/is (= [:patch-applied-tokens :set] (map :type (mapcat :operations (:redo-changes local)))))
    (t/is (not-any? #(= :set-touched (:type %)) (mapcat :operations (:undo-changes local))))
    (t/is (= {:stroke-color "Border"} (:applied-tokens copy)))
    (t/is (= #{:stroke-group} (:touched copy)))
    (t/is (not (:remote-synced copy)))
    (t/is (= (:fills (ths/get-shape file :copy)) (:fills copy)))
    (t/is (= {:stroke-color "Border" :fill "Paint"} (:applied-tokens redone)))
    (t/is (= #{:stroke-group :fill-group} (:touched redone)))
    (t/is (= fills (:fills redone)))))

(t/deftest undo-assignment-on-otherwise-untouched-copy-restores-remote-sync
  (let [file   (copy-file)
        edit   (assign file :copy :fill "Paint")
        edited (thf/apply-changes file edit)
        copy   (ths/get-shape (thf/apply-undo-changes edited edit) :copy)]
    (t/is (not (:remote-synced (ths/get-shape edited :copy))))
    (t/is (:remote-synced copy))
    (t/is (nil? (:touched copy)))
    (t/is (not (contains? copy :applied-tokens)))))

(t/deftest undo-automatic-unapply-restores-only-the-edited-assignment
  (let [file    (-> (thf/sample-file :file)
                    (tho/add-minimal-component-with-copy :component :main :copy
                                                         :main-root-params {:applied-tokens {:fill "Paint"}}))
        local   (edit file :copy #(assoc % :fills (ths/sample-fills-color :fill-color "#abcdef"))
                      {:attrs [:fills]})
        peer    (assign file :copy :stroke-color "Border")
        edited  (thf/apply-changes file local)
        undone  (-> edited (thf/apply-changes peer) (thf/apply-undo-changes local))
        copy    (ths/get-shape undone :copy)]
    (t/is (= {} (:applied-tokens (ths/get-shape edited :copy))))
    (t/is (= :validate-shapes (:type (peek (:redo-changes local)))))
    (t/is (= [[:fill]] (keep :remove (mapcat :operations (:redo-changes local)))))
    (t/is (not-any? #(= :set-touched (:type %)) (mapcat :operations (:undo-changes local))))
    (t/is (= {:fill "Paint" :stroke-color "Border"} (:applied-tokens copy)))
    (t/is (= #{:stroke-group} (:touched copy)))))

(t/deftest buffered-assignment-and-concrete-value-keep-their-shared-undo-group
  (let [file    (-> (thf/sample-file :file)
                    (tho/add-rect :rect))
        page    (thf/current-page file)
        changes (-> (pcb/empty-changes nil (:id page))
                    (pcb/with-objects (:objects page))
                    (pcb/set-undo-group :paint)
                    (cls/generate-update-shapes [(thi/id :rect)]
                                                #(update % :applied-tokens merge {:fill "color.primary"})
                                                nil {})
                    (cls/generate-update-shapes [(thi/id :rect)]
                                                #(assoc % :fills (ths/sample-fills-color :fill-color "#ff0000"))
                                                nil {:ignore-touched true :attrs [:fills]}))
        redo    (mapcat :operations (:redo-changes changes))
        undo    (mapcat :operations (:undo-changes changes))
        peer    (assign file :rect :stroke-color "Border")
        remote  (thf/apply-changes file peer)
        edited  (thf/apply-changes remote changes)]
    (t/is (= :paint (:undo-group changes)))
    (t/is (= [:patch-applied-tokens :set] (map :type redo)))
    (t/is (= [:set :patch-applied-tokens] (map :type undo)))
    (t/is (= [{:fill "color.primary"}] (keep :set redo)))
    (t/is (= [[:fill]] (keep :remove undo)))
    (t/is (= {:fill "color.primary" :stroke-color "Border"} (:applied-tokens (ths/get-shape edited :rect))))
    (t/is (= (ths/get-shape remote :rect) (ths/get-shape (thf/apply-undo-changes edited changes) :rect)))))

(t/deftest remapping-a-copy-keeps-remote-sync-and-existing-assignments
  (let [file    (-> (thf/sample-file :file)
                    (tho/add-minimal-component-with-copy :component :main :copy
                                                         :main-root-params {:applied-tokens {:fill "color.primary" :r1 "Radius"}})
                    (ths/update-shape :copy :remote-synced true))
        changes (edit file :copy #(assoc-in % [:applied-tokens :fill] "brand.primary") {:ignore-touched true})
        redo    (mapcat :operations (:redo-changes changes))
        undo    (mapcat :operations (:undo-changes changes))
        edited  (thf/apply-changes file changes)]
    (t/is (= [{:type :patch-applied-tokens :set {:fill "brand.primary"} :ignore-touched true}] redo))
    (t/is (= [{:type :patch-applied-tokens :set {:fill "color.primary"} :ignore-touched true}] undo))
    (t/is (:remote-synced (ths/get-shape edited :copy)))
    (t/is (= (ths/get-shape file :copy) (ths/get-shape (thf/apply-undo-changes edited changes) :copy)))))

(t/deftest automatic-unapply-does-not-serialize-derived-copy-flags
  (let [file    (-> (thf/sample-file :file)
                    (tho/add-minimal-component-with-copy :component :main :copy
                                                         :main-root-params {:applied-tokens {:fill "Paint"}})
                    (ths/update-shape :copy :remote-synced true))
        changes (edit file :copy #(ctn/set-shape-attr % :fills []) {})
        peer    (assign file :copy :stroke-color "Border")
        remote  (thf/apply-changes file peer)
        edited  (thf/apply-changes remote changes)
        undone  (thf/apply-undo-changes edited changes)]
    (t/is (= #{:stroke-group :fill-group} (:touched (ths/get-shape edited :copy))))
    (t/is (= (ths/get-shape remote :copy) (ths/get-shape undone :copy)))))

(t/deftest automatic-unapply-respects-the-concrete-attribute-filter
  (let [file    (-> (thf/sample-file :file)
                    (tho/add-rect :rect :applied-tokens {:fill "Paint" :r1 "Radius"}))
        changes (edit file :rect #(assoc % :fills [] :applied-tokens {}) {:attrs [:fills]})
        edited  (thf/apply-changes file changes)]
    (t/is (= {:r1 "Radius"} (:applied-tokens (ths/get-shape edited :rect))))
    (t/is (= [[:fill]] (keep :remove (mapcat :operations (:redo-changes changes)))))))

(defn- side-edit
  [file side token-name width]
  (let [names  (assign file :rect side token-name)
        values (edit (thf/apply-changes file names) :rect
                     #(update-in % [:strokes 0] stroke/set-width-to-single-side side width)
                     {:ignore-touched true})]
    (pcb/concat-changes names values)))

(t/deftest side-assignments-compose-but-the-last-stroke-vector-wins
  (let [file     (-> (thf/sample-file :file)
                     (tho/add-rect :rect :strokes [stroke/default-stroke]))
        top      (side-edit file :stroke-width-top "Top" 4)
        left     (side-edit file :stroke-width-left "Left" 6)
        reopen   (fn [first-edit last-edit]
                   (-> (thf/apply-changes file (pcb/concat-changes first-edit last-edit))
                       (update :data #(-> % transit/encode-str transit/decode-str))
                       (ths/get-shape :rect)))
        last-top (reopen left top)
        last-lft (reopen top left)
        undone   (-> file (thf/apply-changes top) (thf/apply-undo-changes top))]
    (t/is (= {:stroke-width-top "Top" :stroke-width-left "Left"}
             (:applied-tokens last-top) (:applied-tokens last-lft)))
    (t/is (= [(stroke/set-width-to-single-side stroke/default-stroke :stroke-width-top 4)]
             (:strokes last-top)))
    (t/is (= [(stroke/set-width-to-single-side stroke/default-stroke :stroke-width-left 6)]
             (:strokes last-lft)))
    (t/is (= [stroke/default-stroke] (:strokes (ths/get-shape undone :rect))))
    (t/is (= (:strokes last-top) (:strokes (ths/get-shape (thf/apply-changes undone top) :rect))))))

(t/deftest fill-assignment-and-resolved-stroke-migration-commute
  (let [file     (-> (thf/sample-file :file)
                     (tho/add-rect :rect :applied-tokens {:stroke-width "Legacy"}))
        page     (thf/current-page file)
        migrated (migrations/migrate-data (:data file) "0031-migrate-stroke-width-token-attr")
        delta    {:redo-changes (patches/derive-objects {:page-id (:id page)} (:objects page)
                                                        (get-in migrated [:pages-index (:id page) :objects]))}
        fill     (assign file :rect :fill "Paint")
        forward  (-> file (thf/apply-changes fill) (thf/apply-changes delta))
        reverse' (-> file (thf/apply-changes delta) (thf/apply-changes fill))]
    (t/is (= (assoc (zipmap cto/per-side-stroke-width-keys (repeat "Legacy")) :fill "Paint")
             (:applied-tokens (ths/get-shape forward :rect))
             (:applied-tokens (ths/get-shape reverse' :rect))))
    (t/is (= (:applied-tokens (ths/get-shape (thf/apply-undo-changes forward fill) :rect))
             (zipmap cto/per-side-stroke-width-keys (repeat "Legacy"))))))

(defn- setup-file
  []
  (-> (tht/sample-file-with-tokens
       :lib-fn #(-> %
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :test-token-set)
                                                       :name "test-token-set"))
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :test-theme)
                                                           :name "test-theme"
                                                           :sets #{"test-token-set"}))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-radius)
                                                     :name "token-radius"
                                                     :type :border-radius
                                                     :value 10))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-rotation)
                                                     :name "token-rotation"
                                                     :type :rotation
                                                     :value 30))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-opacity)
                                                     :name "token-opacity"
                                                     :type :opacity
                                                     :value 0.7))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-stroke-width)
                                                     :name "token-stroke-width"
                                                     :type :stroke-width
                                                     :value 2))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-color)
                                                     :name "token-color"
                                                     :type :color
                                                     :value "#00ff00"))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-dimensions)
                                                     :name "token-dimensions"
                                                     :type :dimensions
                                                     :value 100))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-font-size)
                                                     :name "token-font-size"
                                                     :type :font-size
                                                     :value 24))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-letter-spacing)
                                                     :name "token-letter-spacing"
                                                     :type :letter-spacing
                                                     :value 2))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-font-family)
                                                     :name "token-font-family"
                                                     :type :font-family
                                                     :value ["Helvetica" "Arial" "sans-serif"]))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-sizing)
                                                     :name "token-sizing"
                                                     :type :sizing
                                                     :value 10))
                    (ctob/add-token (thi/id :test-token-set)
                                    (ctob/make-token :id (thi/new-id! :token-spacing)
                                                     :name "token-spacing"
                                                     :type :spacing
                                                     :value 30)))
       :status-fn #(-> %
                       (ctos/set-tokens-status #{(thi/id :test-theme)}
                                               #{(thi/id :test-token-set)})))
      (tho/add-frame :frame1
                     :layout                 :flex     ;; TODO: those values come from main.data.workspace.shape_layout/default-layout-params
                     :layout-flex-dir        :row      ;;       it should be good to use it directly, but first it should be moved to common.logic
                     :layout-gap-type        :multiple
                     :layout-gap             {:row-gap 0 :column-gap 0}
                     :layout-align-items     :start
                     :layout-justify-content :start
                     :layout-align-content   :stretch
                     :layout-wrap-type       :nowrap
                     :layout-padding-type    :simple
                     :layout-padding         {:p1 0 :p2 0 :p3 0 :p4 0})
      (ths/add-sample-shape :circle1 :parent-label :frame-1)
      (tho/add-text :text1 "Hello World!")))

(defn- apply-all-tokens
  [file]
  (-> file
      (tht/apply-token-to-shape :frame1 "token-radius" [:r1 :r2 :r3 :r4] [:r1 :r2 :r3 :r4] 10)
      (tht/apply-token-to-shape :frame1 "token-rotation" [:rotation] [:rotation] 30)
      (tht/apply-token-to-shape :frame1 "token-opacity" [:opacity] [:opacity] 0.7)
      (tht/apply-token-to-shape :frame1 "token-stroke-width" cto/per-side-stroke-width-keys [:stroke-width] 2)
      (tht/apply-token-to-shape :frame1 "token-color" [:stroke-color] [:stroke-color] "#00ff00")
      (tht/apply-token-to-shape :frame1 "token-color" [:fill] [:fill] "#00ff00")
      (tht/apply-token-to-shape :frame1 "token-dimensions" [:width :height] [:width :height] 100)
      (tht/apply-token-to-shape :text1 "token-font-size" [:font-size] [:font-size] "24")
      (tht/apply-token-to-shape :text1 "token-letter-spacing" [:letter-spacing] [:letter-spacing] "2")
      (tht/apply-token-to-shape :text1 "token-font-family" [:font-family] [:font-family] ["Helvetica" "Arial" "sans-serif"])
      (tht/apply-token-to-shape :circle1
                                "token-sizing"
                                [:layout-item-max-h :layout-item-max-w :layout-item-min-h :layout-item-min-w]
                                [:layout-item-max-h :layout-item-max-w :layout-item-min-h :layout-item-min-w]
                                10)
      (tht/apply-token-to-shape :circle1
                                "token-spacing"
                                [:m1 :m2 :m3 :m4]
                                [:layout-item-margin]
                                {:m1 30 :m2 30 :m3 30 :m4 30})))

(t/deftest apply-tokens-to-shape
  (let [;; ==== Setup
        file                 (setup-file)
        page                 (thf/current-page file)
        frame1               (ths/get-shape file :frame1)
        text1                (ths/get-shape file :text1)
        circle1              (ths/get-shape file :circle1)
        token-radius         (tht/get-token file (thi/id :test-token-set) (thi/id :token-radius))
        token-rotation       (tht/get-token file (thi/id :test-token-set) (thi/id :token-rotation))
        token-opacity        (tht/get-token file (thi/id :test-token-set) (thi/id :token-opacity))
        token-stroke-width   (tht/get-token file (thi/id :test-token-set) (thi/id :token-stroke-width))
        token-color          (tht/get-token file (thi/id :test-token-set) (thi/id :token-color))
        token-dimensions     (tht/get-token file (thi/id :test-token-set) (thi/id :token-dimensions))
        token-font-size      (tht/get-token file (thi/id :test-token-set) (thi/id :token-font-size))
        token-letter-spacing (tht/get-token file (thi/id :test-token-set) (thi/id :token-letter-spacing))
        token-font-family    (tht/get-token file (thi/id :test-token-set) (thi/id :token-font-family))
        token-sizing         (tht/get-token file (thi/id :test-token-set) (thi/id :token-sizing))
        token-spacing        (tht/get-token file (thi/id :test-token-set) (thi/id :token-spacing))

        ;; ==== Action
        changes (-> (-> (pcb/empty-changes nil)
                        (pcb/with-page page)
                        (pcb/with-objects (:objects page)))
                    (cls/generate-update-shapes [(:id frame1)]
                                                (fn [shape]
                                                  (as-> shape $
                                                    (cto/apply-token-to-shape {:token token-radius
                                                                               :shape $
                                                                               :attributes [:r1 :r2 :r3 :r4]})
                                                    (cto/apply-token-to-shape {:token token-rotation
                                                                               :shape $
                                                                               :attributes [:rotation]})
                                                    (cto/apply-token-to-shape {:token token-opacity
                                                                               :shape $
                                                                               :attributes [:opacity]})
                                                    (cto/apply-token-to-shape {:token token-stroke-width
                                                                               :shape $
                                                                               :attributes cto/per-side-stroke-width-keys})
                                                    (cto/apply-token-to-shape {:token token-color
                                                                               :shape $
                                                                               :attributes [:stroke-color]})
                                                    (cto/apply-token-to-shape {:token token-color
                                                                               :shape $
                                                                               :attributes [:fill]})
                                                    (cto/apply-token-to-shape {:token token-dimensions
                                                                               :shape $
                                                                               :attributes [:width :height]})))
                                                (:objects page)
                                                {})
                    (cls/generate-update-shapes [(:id text1)]
                                                (fn [shape]
                                                  (as-> shape $
                                                    (cto/apply-token-to-shape {:token token-font-size
                                                                               :shape $
                                                                               :attributes [:font-size]})
                                                    (cto/apply-token-to-shape {:token token-letter-spacing
                                                                               :shape $
                                                                               :attributes [:letter-spacing]})
                                                    (cto/apply-token-to-shape {:token token-font-family
                                                                               :shape $
                                                                               :attributes [:font-family]})))
                                                (:objects page)
                                                {})
                    (cls/generate-update-shapes [(:id circle1)]
                                                (fn [shape]
                                                  (as-> shape $
                                                    (cto/apply-token-to-shape {:token token-sizing
                                                                               :shape $
                                                                               :attributes [:layout-item-max-h :layout-item-max-w :layout-item-min-h :layout-item-min-w]})
                                                    (cto/apply-token-to-shape {:token token-spacing
                                                                               :shape $
                                                                               :attributes [:m1 :m2 :m3 :m4]})))
                                                (:objects page)
                                                {}))

        file' (thf/apply-changes file changes)

        ;; ==== Get
        frame1'                  (ths/get-shape file' :frame1)
        frame1'-applied-tokens   (:applied-tokens frame1')
        text1'                   (ths/get-shape file' :text1)
        text1'-applied-tokens    (:applied-tokens text1')
        circle1'                 (ths/get-shape file' :circle1)
        circle1'-applied-tokens  (:applied-tokens circle1')]

    ;; ==== Check
    (t/is (= (count frame1'-applied-tokens) 14))
    (t/is (= (:r1 frame1'-applied-tokens) "token-radius"))
    (t/is (= (:r2 frame1'-applied-tokens) "token-radius"))
    (t/is (= (:r3 frame1'-applied-tokens) "token-radius"))
    (t/is (= (:r4 frame1'-applied-tokens) "token-radius"))
    (t/is (= (:rotation frame1'-applied-tokens) "token-rotation"))
    (t/is (= (:opacity frame1'-applied-tokens) "token-opacity"))
    (t/is (= (zipmap cto/per-side-stroke-width-keys (repeat "token-stroke-width"))
             (select-keys frame1'-applied-tokens cto/per-side-stroke-width-keys)))
    (t/is (= (:stroke-color frame1'-applied-tokens) "token-color"))
    (t/is (= (:fill frame1'-applied-tokens) "token-color"))
    (t/is (= (:width frame1'-applied-tokens) "token-dimensions"))
    (t/is (= (:height frame1'-applied-tokens) "token-dimensions"))

    (t/is (= (count text1'-applied-tokens) 3))
    (t/is (= (:font-size text1'-applied-tokens) "token-font-size"))
    (t/is (= (:letter-spacing text1'-applied-tokens) "token-letter-spacing"))
    (t/is (= (:font-family text1'-applied-tokens) "token-font-family"))

    (t/is (= (count circle1'-applied-tokens) 8))
    (t/is (= (:layout-item-max-h circle1'-applied-tokens) "token-sizing"))
    (t/is (= (:layout-item-min-h circle1'-applied-tokens) "token-sizing"))
    (t/is (= (:layout-item-max-w circle1'-applied-tokens) "token-sizing"))
    (t/is (= (:layout-item-min-w circle1'-applied-tokens) "token-sizing"))
    (t/is (= (:m1 circle1'-applied-tokens) "token-spacing"))
    (t/is (= (:m2 circle1'-applied-tokens) "token-spacing"))
    (t/is (= (:m3 circle1'-applied-tokens) "token-spacing"))
    (t/is (= (:m4 circle1'-applied-tokens) "token-spacing"))))

(t/deftest unapply-tokens-from-shape
  (let [;; ==== Setup
        file    (-> (setup-file)
                    (apply-all-tokens))
        page    (thf/current-page file)
        frame1  (ths/get-shape file :frame1)
        text1   (ths/get-shape file :text1)
        circle1 (ths/get-shape file :circle1)

        ;; ==== Action
        changes (-> (-> (pcb/empty-changes nil)
                        (pcb/with-page page)
                        (pcb/with-objects (:objects page)))
                    (cls/generate-update-shapes [(:id frame1)]
                                                (fn [shape]
                                                  (-> shape
                                                      (cto/unapply-tokens-from-shape [:r1 :r2 :r3 :r4])
                                                      (cto/unapply-tokens-from-shape [:rotation])
                                                      (cto/unapply-tokens-from-shape [:opacity])
                                                      (cto/unapply-tokens-from-shape cto/per-side-stroke-width-keys)
                                                      (cto/unapply-tokens-from-shape [:stroke-color])
                                                      (cto/unapply-tokens-from-shape [:fill])
                                                      (cto/unapply-tokens-from-shape [:width :height])))
                                                (:objects page)
                                                {})
                    (cls/generate-update-shapes [(:id text1)]
                                                (fn [shape]
                                                  (-> shape
                                                      (cto/unapply-tokens-from-shape [:font-size])
                                                      (cto/unapply-tokens-from-shape [:letter-spacing])
                                                      (cto/unapply-tokens-from-shape [:font-family])))
                                                (:objects page)
                                                {})
                    (cls/generate-update-shapes [(:id circle1)]
                                                (fn [shape]
                                                  (-> shape
                                                      (cto/unapply-tokens-from-shape [:layout-item-max-h :layout-item-min-h :layout-item-max-w :layout-item-min-w])
                                                      (cto/unapply-tokens-from-shape [:m1 :m2 :m3 :m4])))
                                                (:objects page)
                                                {}))

        file' (thf/apply-changes file changes)

        ;; ==== Get
        frame1'                 (ths/get-shape file' :frame1)
        frame1'-applied-tokens  (:applied-tokens frame1')
        text1'                  (ths/get-shape file' :text1)
        text1'-applied-tokens   (:applied-tokens text1')
        circle1'                (ths/get-shape file' :circle1)
        circle1'-applied-tokens (:applied-tokens circle1')]

    ;; ==== Check
    (t/is (= (count frame1'-applied-tokens) 0))
    (t/is (= (count text1'-applied-tokens) 0))
    (t/is (= (count circle1'-applied-tokens) 0))))

(t/deftest unapply-tokens-automatic
  (let [;; ==== Setup
        file    (-> (setup-file)
                    (apply-all-tokens))
        page    (thf/current-page file)
        frame1  (ths/get-shape file :frame1)
        text1   (ths/get-shape file :text1)
        circle1 (ths/get-shape file :circle1)

        ;; ==== Action
        changes (-> (-> (pcb/empty-changes nil)
                        (pcb/with-page page)
                        (pcb/with-objects (:objects page)))
                    (cls/generate-update-shapes [(:id frame1)]
                                                (fn [shape]
                                                  (-> shape
                                                      (ctn/set-shape-attr :r1 0)
                                                      (ctn/set-shape-attr :r2 0)
                                                      (ctn/set-shape-attr :r3 0)
                                                      (ctn/set-shape-attr :r4 0)
                                                      (ctn/set-shape-attr :rotation 0)
                                                      (ctn/set-shape-attr :opacity 0)
                                                      (ctn/set-shape-attr :strokes [])
                                                      (ctn/set-shape-attr :fills [])
                                                      (ctn/set-shape-attr :width 0)
                                                      (ctn/set-shape-attr :height 0)))
                                                (:objects page)
                                                {})
                    (cls/generate-update-shapes [(:id text1)]
                                                (fn [shape]
                                                  (txt/update-text-content
                                                   shape
                                                   txt/is-content-node?
                                                   d/txt-merge
                                                   {:fills (ths/sample-fills-color :fill-color "#fabada")
                                                    :font-size "1"
                                                    :letter-spacing "3"
                                                    :font-family "Arial"}))
                                                (:objects page)
                                                {})
                    (cls/generate-update-shapes [(:id circle1)]
                                                (fn [shape]
                                                  (-> shape
                                                      (ctn/set-shape-attr :layout-item-max-h 0)
                                                      (ctn/set-shape-attr :layout-item-min-h 0)
                                                      (ctn/set-shape-attr :layout-item-max-w 0)
                                                      (ctn/set-shape-attr :layout-item-min-w 0)
                                                      (ctn/set-shape-attr :layout-item-margin {})))
                                                (:objects page)
                                                {}))

        file' (thf/apply-changes file changes)

        ;; ==== Get
        frame1'                 (ths/get-shape file' :frame1)
        text1'                  (ths/get-shape file' :text1)
        circle1'                (ths/get-shape file' :circle1)
        applied-tokens-frame'   (:applied-tokens frame1')
        applied-tokens-text'    (:applied-tokens text1')
        applied-tokens-circle'  (:applied-tokens circle1')]

    ;; ==== Check
    (t/is (= (count applied-tokens-frame') 0))
    (t/is (= (count applied-tokens-text') 0))
    (t/is (= (count applied-tokens-circle') 0))))

(t/deftest unapply-the-token-of-the-corner-a-flipped-shape-shows
  (let [file    (-> (thf/sample-file :file1)
                    (ths/add-sample-shape :rect :type :rect :flip-x true
                                          :applied-tokens {:r1 "radius.s"}))
        page    (thf/current-page file)
        rect    (ths/get-shape file :rect)
        ;; the stored corner a flipped shape shows as its first one
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-page page)
                    (pcb/with-objects (:objects page))
                    (cls/generate-update-shapes [(:id rect)] #(assoc % :r2 8) (:objects page) {}))
        rect'   (ths/get-shape (thf/apply-changes file changes) :rect)]
    (t/is (= 8 (:r2 rect')))
    (t/is (empty? (:applied-tokens rect')))))

(t/deftest a-flip-moves-a-radius-token-with-its-corner
  (let [file    (-> (thf/sample-file :file1)
                    (ths/add-sample-shape :rect :type :rect :r1 8
                                          :applied-tokens {:r1 "radius.s"}))
        page    (thf/current-page file)
        rect    (ths/get-shape file :rect)
        flip    #(gsh/transform-shape % (ctm/resize-modifiers (gpt/point -1 1) (gsh/shape->center %)))
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-page page)
                    (pcb/with-objects (:objects page))
                    (cls/generate-update-shapes [(:id rect)] flip (:objects page) {:attrs ctm/transform-attrs}))
        rect'   (ths/get-shape (thf/apply-changes file changes) :rect)]
    ;; the corner it stores as the first shows second once flipped
    (t/is (true? (:flip-x rect')))
    (t/is (= 8 (:r1 rect')))
    (t/is (= {:r2 "radius.s"} (:applied-tokens rect')))))

(t/deftest unapply-only-changed-per-side-token
  (let [file    (-> (setup-file)
                    (tht/apply-token-to-shape :frame1 "token-stroke-width"
                                              [:stroke-width-right] [:stroke-width] 2))
        page    (thf/current-page file)
        frame1  (ths/get-shape file :frame1)

        changes (-> (-> (pcb/empty-changes nil)
                        (pcb/with-page page)
                        (pcb/with-objects (:objects page)))
                    (cls/generate-update-shapes [(:id frame1)]
                                                (fn [shape]
                                                  (ctn/set-shape-attr
                                                   shape :strokes
                                                   (assoc-in (:strokes shape) [0 :stroke-width-top] 5)))
                                                (:objects page)
                                                {:changed-sub-attr [:stroke-width-top :stroke-width]}))

        file'   (thf/apply-changes file changes)
        frame1' (ths/get-shape file' :frame1)]

    (t/testing "a token on an untouched side is preserved"
      (t/is (= (:stroke-width-right (:applied-tokens frame1')) "token-stroke-width")))

    (t/testing "the other sides have no token"
      (t/is (nil? (:stroke-width-top (:applied-tokens frame1'))))
      (t/is (nil? (:stroke-width-bottom (:applied-tokens frame1'))))
      (t/is (nil? (:stroke-width-left (:applied-tokens frame1')))))))

(t/deftest unapply-not-triggered-when-editing-a-later-stroke
  (let [;; Apply a token to the first stroke, then add a second one.
        file    (-> (setup-file)
                    (tht/apply-token-to-shape :frame1 "token-stroke-width"
                                              [:stroke-width-top] [:stroke-width] 2))
        strokes (:strokes (ths/get-shape file :frame1))
        file    (ths/update-shape file :frame1 :strokes
                                  (conj strokes {:stroke-alignment :inner
                                                 :stroke-style :solid
                                                 :stroke-color "#000000"
                                                 :stroke-opacity 1
                                                 :stroke-width 3}))
        page    (thf/current-page file)
        frame1  (ths/get-shape file :frame1)

        changes (-> (-> (pcb/empty-changes nil)
                        (pcb/with-page page)
                        (pcb/with-objects (:objects page)))
                    (cls/generate-update-shapes [(:id frame1)]
                                                (fn [shape]
                                                  (-> shape
                                                      (ctn/set-shape-attr :strokes
                                                                          (-> (:strokes shape)
                                                                              (assoc-in [1 :stroke-width-top] 7)
                                                                              (assoc-in [1 :stroke-width] 7)))))
                                                (:objects page)
                                                {:changed-sub-attr [:stroke-width-top :stroke-width]
                                                 :changed-item-index 1}))

        file'   (thf/apply-changes file changes)
        frame1' (ths/get-shape file' :frame1)]

    (t/testing "the token on the first stroke is preserved"
      (t/is (= (:stroke-width-top (:applied-tokens frame1')) "token-stroke-width")))

    (t/testing "the edited second stroke gets the new value"
      (t/is (= 7 (get-in frame1' [:strokes 1 :stroke-width-top]))))

    (t/testing "the first stroke is untouched"
      (t/is (= 2 (get-in frame1' [:strokes 0 :stroke-width]))))))

(t/deftest unapply-still-triggered-when-editing-the-first-stroke
  (let [file    (-> (setup-file)
                    (tht/apply-token-to-shape :frame1 "token-stroke-width"
                                              [:stroke-width-top] [:stroke-width] 2))
        page    (thf/current-page file)
        frame1  (ths/get-shape file :frame1)

        changes (-> (-> (pcb/empty-changes nil)
                        (pcb/with-page page)
                        (pcb/with-objects (:objects page)))
                    (cls/generate-update-shapes [(:id frame1)]
                                                (fn [shape]
                                                  (-> shape
                                                      (ctn/set-shape-attr :strokes
                                                                          (assoc-in (:strokes shape) [0 :stroke-width-top] 5))))
                                                (:objects page)
                                                {:changed-sub-attr [:stroke-width-top :stroke-width]
                                                 :changed-item-index 0}))

        file'   (thf/apply-changes file changes)
        frame1' (ths/get-shape file' :frame1)]

    (t/testing "editing the first stroke does unapply its token"
      (t/is (nil? (:stroke-width-top (:applied-tokens frame1')))))))

(t/deftest unapply-not-triggered-when-reordering-later-strokes
  (let [;; Apply a token to the first stroke, then add two more.
        file    (-> (setup-file)
                    (tht/apply-token-to-shape :frame1 "token-stroke-width"
                                              [:stroke-width-top] [:stroke-width] 2))
        strokes (:strokes (ths/get-shape file :frame1))
        file    (ths/update-shape file :frame1 :strokes
                                  (into strokes
                                        [{:stroke-alignment :inner
                                          :stroke-style :solid
                                          :stroke-color "#111111"
                                          :stroke-opacity 1
                                          :stroke-width 3}
                                         {:stroke-alignment :inner
                                          :stroke-style :solid
                                          :stroke-color "#222222"
                                          :stroke-opacity 1
                                          :stroke-width 4}]))
        page    (thf/current-page file)
        frame1  (ths/get-shape file :frame1)

        changes (-> (-> (pcb/empty-changes nil)
                        (pcb/with-page page)
                        (pcb/with-objects (:objects page)))
                    (cls/generate-update-shapes [(:id frame1)]
                                                (fn [shape]
                                                  (-> shape
                                                      (ctn/set-shape-attr :strokes
                                                                          (d/reorder (:strokes shape) 1 3))))
                                                (:objects page)
                                                {:attrs [:strokes]}))

        file'   (thf/apply-changes file changes)
        frame1' (ths/get-shape file' :frame1)]

    (t/testing "the token on the first stroke is preserved"
      (t/is (= (:stroke-width-top (:applied-tokens frame1')) "token-stroke-width")))

    (t/testing "the second and third strokes are swapped"
      (t/is (= "#222222" (get-in frame1' [:strokes 1 :stroke-color])))
      (t/is (= "#111111" (get-in frame1' [:strokes 2 :stroke-color]))))))

(t/deftest unapply-triggered-when-reordering-first-stroke
  (let [file    (-> (setup-file)
                    (tht/apply-token-to-shape :frame1 "token-stroke-width"
                                              [:stroke-width-top] [:stroke-width] 2))
        strokes (:strokes (ths/get-shape file :frame1))
        file    (ths/update-shape file :frame1 :strokes
                                  (conj strokes {:stroke-alignment :inner
                                                 :stroke-style :solid
                                                 :stroke-color "#111111"
                                                 :stroke-opacity 1
                                                 :stroke-width 3}))
        page    (thf/current-page file)
        frame1  (ths/get-shape file :frame1)

        changes (-> (-> (pcb/empty-changes nil)
                        (pcb/with-page page)
                        (pcb/with-objects (:objects page)))
                    (cls/generate-update-shapes [(:id frame1)]
                                                (fn [shape]
                                                  (-> shape
                                                      (ctn/set-shape-attr :strokes
                                                                          (d/reorder (:strokes shape) 0 2))))
                                                (:objects page)
                                                {:attrs [:strokes]}))

        file'   (thf/apply-changes file changes)
        frame1' (ths/get-shape file' :frame1)]

    (t/testing "moving the first stroke away unapplies its token"
      (t/is (nil? (:stroke-width-top (:applied-tokens frame1')))))))

(t/deftest dont-unapply-automatic-when-null-change
  (let [;; ==== Setup
        file    (-> (setup-file)
                    (tht/apply-token-to-shape :text1 "token-font-size" [:font-size] [:font-size] "14")
                    (tht/apply-token-to-shape :text1 "token-letter-spacing" [:letter-spacing] [:letter-spacing] "2")
                    (tht/apply-token-to-shape :text1 "token-font-family" [:font-family] [:font-family] ["Helvetica" "Arial" "sans-serif"]))
        page    (thf/current-page file)
        text1   (ths/get-shape file :text1)

        ;; ==== Action
        changes (-> (-> (pcb/empty-changes nil)
                        (pcb/with-page page)
                        (pcb/with-objects (:objects page)))
                    ;; Some changes in text content are not semantic changes
                    ;; and thus they don't unapply tokens (e.g. adding an attribute
                    ;; with value nil or with the default value).
                    (cls/generate-update-shapes [(:id text1)]
                                                (fn [shape]
                                                  (txt/update-text-content
                                                   shape
                                                   txt/is-content-node?
                                                   d/txt-merge
                                                   {:font-size nil
                                                    :line-height "3"
                                                    :nonexistent-attr "sample value"}))
                                                (:objects page)
                                                {}))

        file' (thf/apply-changes file changes)

        ;; ==== Get
        text1'                  (ths/get-shape file' :text1)
        applied-tokens-text'    (:applied-tokens text1')]

    ;; ==== Check
    (t/is (= (count applied-tokens-text') 3))))
(defn- move-shapes
  "`file` with the shapes `labels` moved 50 to the right, as moving them in
  the workspace does. With `skip-local?` the builder doesn't apply the
  changes to its objects, as a move of the render engine does."
  [file labels & {:keys [skip-local?]}]
  (let [page    (thf/current-page file)
        ids     (mapv #(:id (ths/get-shape file %)) labels)
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-page page)
                    (pcb/with-objects (:objects page))
                    (pcb/skip-local (boolean skip-local?))
                    (cls/generate-update-shapes ids
                                                #(gsh/move % (gpt/point 50 0))
                                                (:objects page)
                                                {}))]
    (thf/apply-changes file changes)))

(t/deftest moving-a-board-keeps-the-position-tokens-of-its-children
  (let [file  (-> (setup-file)
                  (tho/add-frame-with-child :board :child)
                  (tht/apply-token-to-shape :board "token-dimensions" [:x] [:x] 100)
                  (tht/apply-token-to-shape :child "token-dimensions" [:x] [:x] 100))
        moved (move-shapes file [:board :child])
        alone (move-shapes file [:child])]
    (t/is (= {:x "token-dimensions"} (:applied-tokens (ths/get-shape moved :child)))
          "the child stays at the same place in the board")
    (t/is (empty? (:applied-tokens (ths/get-shape moved :board)))
          "the board moved in its parent")
    (t/is (empty? (:applied-tokens (ths/get-shape alone :child)))
          "the child moved in the board")))

(t/deftest a-move-not-applied-locally-unapplies-the-position-tokens
  (let [file  (-> (setup-file)
                  (tho/add-frame-with-child :board :child)
                  (tht/apply-token-to-shape :board "token-dimensions" [:x] [:x] 100)
                  (tht/apply-token-to-shape :child "token-dimensions" [:x] [:x] 100))
        moved (move-shapes file [:board :child] :skip-local? true)
        alone (move-shapes file [:child] :skip-local? true)]
    (t/is (= {:x "token-dimensions"} (:applied-tokens (ths/get-shape moved :child)))
          "the child stays at the same place in the board")
    (t/is (empty? (:applied-tokens (ths/get-shape moved :board)))
          "the board moved in its parent")
    (t/is (empty? (:applied-tokens (ths/get-shape alone :child)))
          "the child moved in the board")))

(defn- setup-copy-with-radius-token
  "A component whose main child applies the radius token, and a copy of it."
  []
  (let [file (-> (setup-file)
                 (tho/add-simple-component-with-copy :component1 :main-root :main-child :copy-root
                                                     :main-child-params {:r1 10 :r2 10 :r3 10 :r4 10
                                                                         :applied-tokens {:r1 "token-radius" :r2 "token-radius"
                                                                                          :r3 "token-radius" :r4 "token-radius"}}))
        copy (ths/get-shape file :copy-root)]
    (thi/set-id! :copy-child (first (:shapes copy)))
    file))

(defn- update-copy-child
  [file f]
  (let [page (thf/current-page file)]
    (thf/apply-changes file
                       (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                   #{(thi/id :copy-child)}
                                                   f
                                                   (:objects page)
                                                   {}))))

(t/deftest taking-a-token-off-a-copy-authors-its-group
  (let [file  (update-copy-child (setup-copy-with-radius-token)
                                 #(cto/unapply-tokens-from-shape % [:r1 :r2 :r3 :r4]))
        child (ths/get-shape file :copy-child)]
    (t/is (empty? (:applied-tokens child)))
    (t/is (= #{:radius-group} (:touched child)))))

(t/deftest applying-a-token-on-a-copy-authors-its-group
  (let [file  (update-copy-child (setup-copy-with-radius-token)
                                 #(assoc % :applied-tokens {:r1 "token-radius" :r2 "token-radius"
                                                            :r3 "token-radius" :r4 "token-radius"
                                                            :rotation "token-rotation"}))
        child (ths/get-shape file :copy-child)]
    (t/is (contains? (:touched child) :geometry-group))
    (t/is (not (contains? (:touched child) :radius-group)))))

(t/deftest a-copy-that-took-a-token-off-keeps-it-off
  (let [file  (-> (setup-copy-with-radius-token)
                  (update-copy-child #(cto/unapply-tokens-from-shape % [:r1 :r2 :r3 :r4]))
                  (tho/update-bottom-color :main-child "#00ff00" :propagate-fn #(tho/propagate-component-changes % :component1)))
        child (ths/get-shape file :copy-child)]
    ;; other groups still follow the main
    (t/is (= "#00ff00" (-> child :fills first :fill-color)))
    (t/is (empty? (select-keys (:applied-tokens child) [:r1 :r2 :r3 :r4])))
    (t/is (= 10 (:r1 child)))))
