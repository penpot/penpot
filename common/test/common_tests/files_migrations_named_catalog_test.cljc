;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-named-catalog-test
  (:require
   [app.common.data :as d]
   [app.common.files.migrations :as cfm]
   [app.common.files.swap-slots :as cfss]
   [app.common.types.file :as ctf]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]
   [common-tests.files-migration-catalog-test :as catalog]))

(t/use-fixtures :each catalog/with-wire-redo)

(defn- make-data
  [shapes]
  {:pages-index {uuid/zero {:objects (d/index-by :id shapes)}}})

(defn- migrate-shape
  [shape migration]
  (get-in (cfm/migrate-data (make-data [shape]) migration)
          [:pages-index uuid/zero :objects (:id shape)]))

(defn- get-objects-path
  [file]
  [:data :pages-index (first (get-in file [:data :pages])) :objects])

(defn- make-file
  [shapes]
  (let [file (ctf/make-file {:name "Historical file"})]
    (update-in file (get-objects-path file)
               (fn [objects]
                 (-> (into objects (map (juxt :id identity)) shapes)
                     (assoc-in [uuid/zero :shapes]
                               (into [] (comp (filter #(= uuid/zero (:parent-id %))) (map :id)) shapes)))))))

(defn- get-shape
  [file id]
  (get-in file (conj (get-objects-path file) id)))

(defn- migrate-pending
  [file libraries & migrations]
  (cfm/migrate-file
   (assoc file :migrations (apply disj cfm/available-migrations migrations))
   (delay libraries)))

(defn- make-text-content
  [spans]
  {:type "root"
   :children [{:type "paragraph-set"
               :children [{:type "paragraph" :children spans}]}]})

(defn- get-spans
  [shape]
  (get-in shape [:content :children 0 :children 0 :children]))

(defn- make-fragment
  [text fills]
  {:x 2 :y 4 :width 20 :height 10 :text text :fills fills})

(t/deftest migration-0002-decodes-interactions-and-discards-invalid-entries
  (let [id          "0002-clean-shape-interactions"
        destination (uuid/next)
        navigate    {:event-type :click :action-type :navigate :destination destination}
        url         {:event-type :click :action-type :open-url :url "https://example.com/"}
        rect        {:id (uuid/next) :type :rect
                     :interactions [(assoc navigate :event-type "click" :action-type "navigate"
                                           :destination (str destination))
                                    (assoc url :url 42)
                                    url]}
        control     {:id (uuid/next) :type :rect}
        base        (assoc (make-data [rect control])
                           :components {uuid/zero {:objects {(:id rect) rect}}})
        result      (cfm/migrate-data base id)
        expected    (assoc rect :interactions [navigate url])]
    (t/is (= expected (get-in result [:pages-index uuid/zero :objects (:id rect)])))
    (t/is (= expected (get-in result [:components uuid/zero :objects (:id rect)])))
    (t/is (= control (get-in result [:pages-index uuid/zero :objects (:id control)])))
    (t/is (= result (cfm/migrate-data result id)))))

(t/deftest migration-0003-restores-typed-roots-and-removes-only-file-level-nils
  (let [id        "0003-fix-root-shape"
        root      (cts/setup-shape {:id uuid/zero :type :frame :name "Root"
                                    :x 10 :y 20 :width 40 :height 50
                                    :parent-id uuid/zero :frame-id uuid/zero})
        damaged   (assoc (into {} root) :parent-id (uuid/next) :frame-id (uuid/next)
                         :selrect nil :points [])
        base      (assoc (make-data [damaged]) :components {uuid/zero {:objects {uuid/zero damaged}}}
                         :recent-colors nil
                         :options {:legacy-option nil})
        result    (cfm/migrate-data base id)
        page-root (get-in result [:pages-index uuid/zero :objects uuid/zero])
        comp-root (get-in result [:components uuid/zero :objects uuid/zero])]
    (t/is (= root page-root comp-root))
    (t/is (cts/shape? page-root))
    (t/is (cts/shape? comp-root))
    (t/is (not (contains? result :recent-colors)))
    (t/is (= {:legacy-option nil} (:options result)))
    (t/is (= result (cfm/migrate-data result id)))))

(t/deftest historical-interactions-and-root-geometry-survive-the-same-read-migration
  (let [interactions "0002-clean-shape-interactions"
        geometry     "0003-fix-root-shape"
        shape        (assoc (cts/setup-shape {:id (uuid/next) :type :rect
                                              :parent-id uuid/zero :frame-id uuid/zero})
                            :interactions [{:event-type "click" :action-type "prev-screen"}])
        file         (make-file [shape])
        root         (get-shape file uuid/zero)
        base         (-> file
                         (update-in (conj (get-objects-path file) uuid/zero)
                                    #(assoc (into {} %) :points [] :selrect nil))
                         (assoc-in [:data :recent-colors] nil))
        result       (migrate-pending base {} geometry interactions)]
    (t/is (= [interactions geometry] (vec (::cfm/migrated (meta result)))))
    (t/is (= [{:event-type :click :action-type :prev-screen}]
             (:interactions (get-shape result (:id shape)))))
    (t/is (= root (get-shape result uuid/zero)))
    (t/is (not (contains? (:data result) :recent-colors)))))

(t/deftest migration-0006-promotes-flat-fills-and-parses-only-valid-references
  (let [id      "0006-fix-old-texts-fills"
        ref-id  (uuid/next)
        kept    {:text "Current" :fills [{:fill-color "#112233"}]}
        shape   {:id (uuid/next) :type :text
                 :content (make-text-content
                           [{:text "Legacy" :fill-color "#445566" :fill-opacity 0.5
                             :fill-color-ref-id (str ref-id) :fill-color-ref-file "not a uuid"}
                            (assoc kept :fill-color "#777777")])}
        result  (migrate-shape shape id)]
    (t/is (= [{:text "Legacy" :fills [{:fill-color "#445566" :fill-opacity 0.5
                                       :fill-color-ref-id ref-id}]}
              kept]
             (get-spans result)))
    (t/is (= result (migrate-shape result id)))))

(t/deftest migration-0013-cleans-nested-fills-and-stroke-styles-at-each-text-scope
  (let [id      "0013-clear-invalid-strokes-and-fills"
        fill    {:fill-color "#224466"}
        stroke  {:stroke-color "#113355" :stroke-style :solid :stroke-width 2}
        fills   [{:fills [(assoc fill :unknown true) {:fill-color "#GGGGGG"}]}]
        strokes [(assoc stroke :stroke-style :svg :unknown true)
                 (assoc stroke :stroke-style :none :stroke-width -1)]
        span    {:text "Paint" :fills fills :strokes strokes}
        content (assoc-in (make-text-content [span]) [:children 0 :fills] fills)
        shape   {:id (uuid/next) :type :text :content content :strokes strokes
                 :position-data [(make-fragment "Paint" fills)]}
        result  (migrate-shape shape id)]
    (t/is (= [stroke] (:strokes result)))
    (t/is (= [{:text "Paint" :fills [fill] :strokes [stroke]}] (get-spans result)))
    (t/is (= [(make-fragment "Paint" [fill])] (:position-data result)))
    (t/is (not (contains? (get-in result [:content :children 0]) :fills)))
    (t/is (= result (migrate-shape result id)))))

(t/deftest flat-text-fills-are-promoted-before-invalid-paints-are-filtered
  (let [promote "0006-fix-old-texts-fills"
        clean   "0013-clear-invalid-strokes-and-fills"
        shape   (cts/setup-shape {:id (uuid/next) :type :text
                                  :parent-id uuid/zero :frame-id uuid/zero
                                  :content (make-text-content
                                            [{:text "Keep" :fill-color "#123456"}
                                             {:text "Drop invalid opacity" :fill-color "#654321"
                                              :fill-opacity 2}])})
        file    (make-file [shape])
        result  (migrate-pending file {} clean promote)]
    (t/is (= [promote clean] (vec (::cfm/migrated (meta result)))))
    (t/is (= [{:text "Keep" :fills [{:fill-color "#123456"}]}
              {:text "Drop invalid opacity" :fills []}]
             (get-spans (get-shape result (:id shape)))))))

(t/deftest migration-0012-decodes-text-position-fills-without-changing-nontext-data
  (let [id      "0012-fix-position-data"
        ref-id  (uuid/next)
        fill    {:fill-color "#224466" :fill-color-ref-id ref-id}
        old     (make-fragment "Text" [(assoc fill :fill-color-ref-id (str ref-id))])
        text    {:id (uuid/next) :type :text :position-data [old]}
        other   {:id (uuid/next) :type :rect :position-data [old]}
        base    (assoc (make-data [text other])
                       :components {uuid/zero {:objects {(:id text) text}}})
        result  (cfm/migrate-data base id)
        decoded (assoc text :position-data [(make-fragment "Text" [fill])])]
    (t/is (= decoded (get-in result [:pages-index uuid/zero :objects (:id text)])))
    (t/is (= decoded (get-in result [:components uuid/zero :objects (:id text)])))
    (t/is (= other (get-in result [:pages-index uuid/zero :objects (:id other)])))
    (t/is (= result (cfm/migrate-data result id)))))

(t/deftest migration-0015-restores-text-defaults-without-adding-absent-attrs
  (let [id     "0015-fix-text-attrs-blank-strings"
        shape  {:id (uuid/next) :type :text
                :content (make-text-content [{:text "Old" :font-size "" :direction nil :font-family "Custom"}
                                             {:text "Keep" :font-style "italic"}])
                :position-data [(assoc (make-fragment "Old" [])
                                       :font-weight "  " :font-size "18")]}
        result (migrate-shape shape id)]
    (t/is (= [{:text "Old" :font-size "14" :direction "ltr" :font-family "Custom"}
              {:text "Keep" :font-style "italic"}]
             (get-spans result)))
    (t/is (= [(assoc (make-fragment "Old" []) :font-weight "400" :font-size "18")]
             (:position-data result)))
    (t/is (= result (migrate-shape result id)))))

(t/deftest migration-0016-copies-fragment-fills-in-order-and-keeps-ambiguous-text
  (let [id       "0016-copy-fills-from-position-data-to-text-node"
        first    [{:fill-color "#112233"}]
        second   [{:fill-color "#445566"}]
        spans    [{:text "First"} {:text "Second" :fills []}]
        shape    {:id (uuid/next) :type :text
                  :content (make-text-content spans)
                  :position-data [(make-fragment "First" first) (make-fragment "Second" second)]}
        mismatch (update shape :position-data pop)
        styled   (assoc-in shape [:content :children 0 :children 0 :children 0 :fills] first)
        result   (migrate-shape shape id)]
    (t/is (= [{:text "First" :fills first} {:text "Second" :fills second}]
             (get-spans result)))
    (t/is (= (:position-data shape) (:position-data result)))
    (t/is (= mismatch (migrate-shape mismatch id)))
    (t/is (= styled (migrate-shape styled id)))
    (t/is (= result (migrate-shape result id)))))

(t/deftest position-data-is-decoded-and-defaults-restored-before-copying-text-fills
  (let [decode   "0012-fix-position-data"
        defaults "0015-fix-text-attrs-blank-strings"
        copy     "0016-copy-fills-from-position-data-to-text-node"
        ref-id   (uuid/next)
        fill     {:fill-color "#112233" :fill-color-ref-id ref-id}
        text     (assoc (cts/setup-shape {:id (uuid/next) :type :text
                                          :parent-id uuid/zero :frame-id uuid/zero
                                          :content (make-text-content [{:text "Legacy" :font-size "  "}])})
                        :position-data [(assoc (make-fragment "Legacy" [(assoc fill :fill-color-ref-id (str ref-id))])
                                               :font-weight nil)])
        result   (migrate-pending (make-file [text]) {} copy defaults decode)
        shape    (get-shape result (:id text))]
    (t/is (= [decode defaults copy] (vec (::cfm/migrated (meta result)))))
    (t/is (= [{:text "Legacy" :font-size "14" :fills [fill]}] (get-spans shape)))
    (t/is (= [(assoc (make-fragment "Legacy" [fill]) :font-weight "400")]
             (:position-data shape)))))

(t/deftest migration-0015-normalizes-shadow-reference-keys-and-filters-invalid-shadows
  (let [id        "0015-clean-shadow-color"
        ref-id    (uuid/next)
        ref-file  (uuid/next)
        old-color {:color "#123456" :opacity 0.5 :id (str ref-id) :file-id (str ref-file)
                   :legacy/private "drop"}
        shadow    {:id (uuid/next) :style :drop-shadow :offset-x 1 :offset-y 2
                   :blur 3 :spread 0 :hidden false :color old-color}
        survivor  (assoc shadow :id (uuid/next) :color {:color "#654321" :opacity 1})
        shape     {:id (uuid/next) :type :rect :shadow [shadow (assoc shadow :blur -1) survivor]}
        result    (migrate-shape shape id)]
    (t/is (= [(assoc shadow :color {:color "#123456" :opacity 0.5 :ref-id ref-id :ref-file ref-file})
              survivor]
             (:shadow result)))
    (t/is (= result (migrate-shape result id)))))

(t/deftest migration-0013-restores-missing-and-nil-component-paths
  (let [id      "0013-fix-component-path"
        missing {:id (uuid/next) :name "Missing"}
        nil-row {:id (uuid/next) :name "Nil" :path nil}
        custom  {:id (uuid/next) :name "Custom" :path "Folder / Nested"}
        base    {:components (d/index-by :id [missing nil-row custom])}
        result  (cfm/migrate-data base id)]
    (t/is (= {:components (d/index-by :id [(assoc missing :path "") (assoc nil-row :path "") custom])}
             result))
    (t/is (= result (cfm/migrate-data result id)))))

(t/deftest migration-0014-clears-nil-component-attrs-and-keeps-empty-objects
  (let [id      "0014-clear-components-nil-objects"
        missing {:id (uuid/next) :name "Nil objects" :deleted true :objects nil :path nil}
        empty   {:id (uuid/next) :name "Empty objects" :path "" :objects {}}
        base    {:components (d/index-by :id [missing empty])}
        result  (cfm/migrate-data base id)]
    (t/is (= {:components (d/index-by :id [(dissoc missing :objects :path) empty])} result))
    (t/is (= result (cfm/migrate-data result id)))))

(t/deftest migration-0018-keeps-stored-objects-only-on-deleted-components
  (let [id       "0018-remove-unneeded-objects-from-components"
        shape    {:id (uuid/next) :type :rect}
        live     {:id (uuid/next) :name "Live" :objects {(:id shape) shape}}
        missing  {:id (uuid/next) :name "Deleted without objects" :deleted true}
        stored   {:id (uuid/next) :name "Deleted with objects" :deleted true :objects {(:id shape) shape}}
        base     {:components (d/index-by :id [live missing stored])}
        expected {:components (d/index-by :id [(dissoc live :objects) (assoc missing :objects {}) stored])}
        result   (cfm/migrate-data base id)]
    (t/is (= expected result))
    (t/is (= result (cfm/migrate-data result id)))))

(t/deftest component-paths-and-objects-are-normalized-in-registry-order
  (let [paths  "0013-fix-component-path"
        nils   "0014-clear-components-nil-objects"
        scope  "0018-remove-unneeded-objects-from-components"
        live   {:id (uuid/next) :name "Live" :objects {}}
        trash  {:id (uuid/next) :name "Deleted" :deleted true :path nil :objects nil}
        file   (assoc-in (make-file []) [:data :components] (d/index-by :id [live trash]))
        result (migrate-pending file {} scope nils paths)]
    (t/is (= [paths nils scope] (vec (::cfm/migrated (meta result)))))
    (t/is (= (d/index-by :id [(-> live (assoc :path "") (dissoc :objects))
                              (assoc trash :path "" :objects {})])
             (get-in result [:data :components])))))

(t/deftest partial-text-overrides-are-derived-from-a-deleted-library-component
  (let [partial   "0009-add-partial-text-touched-flags"
        aggregate "0011-fix-invalid-text-touched-flags"
        lib-id    (uuid/next)
        comp-id   (uuid/next)
        source-id (uuid/next)
        head-id   (uuid/next)
        original  {:text "Source" :font-weight "400"}
        source    {:id source-id :type :text :content (make-text-content [original])}
        libraries {lib-id {:id lib-id :data {:id lib-id
                                             :components {comp-id {:id comp-id :name "Deleted"
                                                                   :deleted true :objects {source-id source}}}}}}
        make-copy (fn [spans]
                    (cts/setup-shape {:id (uuid/next) :type :text :parent-id head-id
                                      :frame-id head-id :shape-ref source-id
                                      :content (make-text-content spans) :touched #{:name-group}}))
        changed   (make-copy [(assoc original :text "Edited")])
        styled    (make-copy [(assoc original :font-weight "700")])
        split     (make-copy [original {:text "Additional span"}])
        same      (make-copy [original])
        copies    [changed styled split same]
        head      (cts/setup-shape {:id head-id :type :frame :parent-id uuid/zero :frame-id uuid/zero
                                    :component-id comp-id :component-file lib-id :component-root true
                                    :shape-ref (uuid/next) :shapes (mapv :id copies)})
        base      (make-file (conj copies head))
        direct    (cfm/migrate-data (assoc (:data base) :libs (delay libraries)) partial)
        direct    (assoc base :data direct)
        result    (migrate-pending base libraries aggregate partial)
        no-lib    (migrate-pending base {} aggregate partial)]
    (t/is (= #{:name-group :text-content-text} (:touched (get-shape direct (:id changed)))))
    (t/is (= #{:name-group :text-content-attribute} (:touched (get-shape direct (:id styled)))))
    (t/is (= #{:name-group :text-content-structure} (:touched (get-shape direct (:id split)))))
    (t/is (= [partial aggregate] (vec (::cfm/migrated (meta result)))))
    (t/is (= #{:name-group :text-content-text :content-group}
             (:touched (get-shape result (:id changed)))))
    (t/is (= same (get-shape result (:id same))))
    (t/is (= (:data base) (:data no-lib)))))

(defn- make-swapped-copies
  []
  (let [library      (make-file [])
        lib-id       (:id library)
        component-id (uuid/next)
        main-id      (uuid/next)
        original-id  (uuid/next)
        head-id      (uuid/next)
        inner-id     (uuid/next)
        inner-main   (cts/setup-shape {:id (uuid/next) :type :frame
                                       :parent-id uuid/zero :frame-id uuid/zero
                                       :component-id inner-id :component-file lib-id
                                       :main-instance true :component-root true})
        main         (cts/setup-shape {:id main-id :type :frame
                                       :parent-id uuid/zero :frame-id uuid/zero
                                       :shapes [original-id] :component-id component-id
                                       :component-file lib-id :main-instance true :component-root true})
        original     (cts/setup-shape {:id original-id :type :frame :parent-id main-id :frame-id main-id
                                       :component-id inner-id :component-file lib-id
                                       :shape-ref (:id inner-main)})
        objects-path (get-objects-path library)
        page-id      (first (get-in library [:data :pages]))
        library      (-> library
                         (update-in objects-path assoc main-id main original-id original (:id inner-main) inner-main)
                         (assoc-in (conj objects-path uuid/zero :shapes) [main-id (:id inner-main)])
                         (assoc-in [:data :components inner-id]
                                   {:id inner-id :name "Inner" :path ""
                                    :main-instance-id (:id inner-main) :main-instance-page page-id})
                         (assoc-in [:data :components component-id]
                                   {:id component-id :name "Original" :path ""
                                    :main-instance-id main-id :main-instance-page page-id}))
        swap         (cts/setup-shape {:id (uuid/next) :type :frame :parent-id head-id :frame-id head-id
                                       :component-id (uuid/next) :component-file (uuid/next)
                                       :shape-ref (uuid/next) :touched #{:name-group}})
        head         (cts/setup-shape {:id head-id :type :frame :parent-id uuid/zero :frame-id uuid/zero
                                       :component-id component-id :component-file lib-id :component-root true
                                       :shape-ref main-id :shapes [(:id swap)]})]
    {:file (make-file [head swap]) :libraries {lib-id library} :slot original-id :swap-id (:id swap)}))

(t/deftest migration-0010-keeps-a-resolved-swap-slot-but-clears-a-stale-one
  (let [id         "0010-fix-swap-slots-pointing-non-existent-shapes"
        {:keys [file libraries slot swap-id]} (make-swapped-copies)
        shape-path (conj (get-objects-path file) swap-id)
        resolved   (update-in file shape-path cfss/set-swap-slot slot)
        stale      (update-in file shape-path cfss/set-swap-slot (uuid/next))
        keep       (migrate-pending resolved libraries id)
        remove     (migrate-pending stale libraries id)]
    (t/is (= slot (cfss/get-swap-slot (get-in keep shape-path))))
    (t/is (= (get-shape resolved swap-id) (get-shape keep swap-id)))
    (t/is (= #{:name-group} (:touched (get-in remove shape-path))))
    (t/is (= (get-shape file swap-id) (get-shape remove swap-id)))))

(t/deftest a-stale-swap-slot-is-removed-before-the-near-main-slot-is-restored
  (let [clean      "0010-fix-swap-slots-pointing-non-existent-shapes"
        restore    "0019-fix-missing-swap-slots"
        {:keys [file libraries slot swap-id]} (make-swapped-copies)
        stale-slot (uuid/next)
        base       (update-in file (conj (get-objects-path file) swap-id) cfss/set-swap-slot stale-slot)
        blocked    (migrate-pending base libraries restore)
        result     (migrate-pending base libraries restore clean)
        shape      (get-shape result swap-id)]
    (t/is (= stale-slot (cfss/get-swap-slot (get-shape blocked swap-id))))
    (t/is (= [clean restore] (vec (::cfm/migrated (meta result)))))
    (t/is (= slot (cfss/get-swap-slot shape)))
    (t/is (= (get-shape file swap-id) (cfss/remove-swap-slot shape)))))

(t/deftest historical-stroke-caps-and-paints-are-repaired-in-order
  (let [caps      "0024b-fix-stroke-cap-placement"
        clamp     "0028-normalize-constrained-values"
        blur      "0029-move-background-blur-out-of-blur"
        strokes   "0030-remove-stroke-per-side-attr"
        tokens    "0031-migrate-stroke-width-token-attr"
        shadow    "0015-clean-shadow-color"
        ref-id    (uuid/next)
        shadow'   {:id (uuid/next) :style :drop-shadow :offset-x 0 :offset-y 2
                   :blur 4 :spread 0 :hidden false :color {:color "#112233" :ref-id ref-id}}
        rect      (assoc (cts/setup-shape {:id (uuid/next) :type :rect :parent-id uuid/zero :frame-id uuid/zero})
                         :stroke-cap-start "round"
                         :strokes [{:stroke-color "#000000" :stroke-width -3 :stroke-per-side true
                                    :stroke-width-top 7}]
                         :blur {:id (uuid/next) :type :background-blur :value -2 :hidden false}
                         :shadow [(assoc shadow' :color {:color "#112233" :id (str ref-id)})]
                         :applied-tokens {:stroke-width "stroke.global" :stroke-width-top "stroke.top"})
        file      (make-file [rect])
        result    (migrate-pending file {} tokens strokes blur clamp caps shadow)
        migrated  (get-shape result (:id rect))]
    (t/is (= [shadow caps clamp blur strokes tokens] (vec (::cfm/migrated (meta result)))))
    (t/is (= [shadow'] (:shadow migrated)))
    (t/is (not (contains? migrated :stroke-cap-start)))
    (t/is (= [{:stroke-color "#000000" :stroke-width 0 :stroke-width-top 7
               :stroke-cap-start :round}]
             (:strokes migrated)))
    (t/is (not (contains? migrated :blur)))
    (t/is (= (assoc (:blur rect) :value 0) (:background-blur migrated)))
    (t/is (= {:stroke-width-top "stroke.top" :stroke-width-right "stroke.global"
              :stroke-width-bottom "stroke.global" :stroke-width-left "stroke.global"}
             (:applied-tokens migrated)))))

(t/deftest paragraph-defaults-survive-repair-of-a-missing-text-span
  (let [defaults "0015-fix-text-attrs-blank-strings"
        repair   "0025-repair-empty-text-content"
        text     (-> (cts/setup-shape {:id (uuid/next) :type :text
                                       :parent-id uuid/zero :frame-id uuid/zero})
                     (assoc :content {:type "root"
                                      :children [{:type "paragraph-set"
                                                  :children [{:type "paragraph" :font-size " "}]}]}))
        result   (migrate-pending (make-file [text]) {} repair defaults)
        shape    (get-shape result (:id text))]
    (t/is (= [defaults repair] (vec (::cfm/migrated (meta result)))))
    (t/is (= "14" (get-in shape [:content :children 0 :children 0 :font-size])))
    (t/is (= [{:text "" :fills [{:fill-color "#000000" :fill-opacity 1}]}] (get-spans shape)))))

(t/deftest legacy-svg-children-are-coerced-before-general-tree-and-svg-normalization
  (let [svg-ids   "0026-fix-svg-raw-shapes-uuids"
        tree      "0033-normalize-main-instance-names-v3"
        normalize "0037-fix-shape-svg-attrs-and-defs-v2"
        group-id  (uuid/next)
        raw-id    (uuid/next)
        child-id  (uuid/next)
        group     (cts/setup-shape {:id group-id :type :group :parent-id uuid/zero :frame-id uuid/zero
                                    :shapes [(str raw-id) raw-id]})
        raw       (assoc (cts/setup-shape {:id raw-id :type :svg-raw :name "Imported SVG"
                                           :parent-id group-id :frame-id uuid/zero})
                         :shapes [(str child-id)]
                         :content {:tag "g" :attrs {:strokeDasharray "1 2"}})
        child     (cts/setup-shape {:id child-id :type :rect :parent-id raw-id :frame-id uuid/zero})
        file      (make-file [group raw child])
        direct    (assoc file :data (cfm/migrate-data (:data file) svg-ids))
        result    (migrate-pending file {} normalize tree svg-ids)]
    (t/is (= [child-id] (:shapes (get-shape direct raw-id))))
    (t/is (= [(str raw-id) raw-id] (:shapes (get-shape direct group-id))))
    (t/is (= [svg-ids tree normalize] (vec (::cfm/migrated (meta result)))))
    (t/is (= [child-id] (:shapes (get-shape result raw-id))))
    (t/is (= [raw-id] (:shapes (get-shape result group-id))))
    (t/is (= {:tag :g :attrs {:stroke-dasharray "1 2"}} (:content (get-shape result raw-id))))))

(t/deftest binary-path-conversion-feeds-the-offset-repair
  (let [convert  "0003-convert-path-content-v2"
        repair   "0034-fix-path-content-offset"
        triangle (fn [x]
                   [{:command :move-to :params {:x x :y 20}}
                    {:command :line-to :params {:x (+ x 10) :y 20}}
                    {:command :line-to :params {:x x :y 30}}
                    {:command :close-path}])
        original (cts/setup-shape {:id (uuid/next) :type :path :parent-id uuid/zero :frame-id uuid/zero
                                   :content (triangle 10)})
        base     (make-file [(assoc original :content (triangle 110))])
        typed    (migrate-pending base {} convert)
        fixed    (migrate-pending base {} repair convert)
        shape    (get-shape fixed (:id original))]
    (t/is (= (path/content (triangle 110)) (:content (get-shape typed (:id original)))))
    (t/is (= [convert repair] (vec (::cfm/migrated (meta fixed)))))
    (t/is (= (:content original) (:content shape)))
    (t/is (= (:selrect original) (:selrect shape)))
    (t/is (= (:points original) (:points shape)))))

(t/deftest parent-links-and-unsafe-child-geometry-are-repaired-in-the-same-read
  (let [links  "0032-fix-children-not-in-parent"
        reset  "0041-reset-out-of-range-geometry"
        board  (cts/setup-shape {:id (uuid/next) :type :frame :x 30 :y 40 :width 100 :height 100
                                 :parent-id uuid/zero :frame-id uuid/zero :shapes []})
        child  (assoc (cts/setup-shape {:id (uuid/next) :type :rect :x 55 :y 65 :width 10 :height 20
                                        :parent-id (:id board) :frame-id (:id board)})
                      :x 1.0e13)
        result (migrate-pending (make-file [board child]) {} reset links)
        shape  (get-shape result (:id child))]
    (t/is (= [links reset] (vec (::cfm/migrated (meta result)))))
    (t/is (= [(:id child)] (:shapes (get-shape result (:id board)))))
    (t/is (= [30 65 10 20] ((juxt :x :y :width :height) shape)))
    (t/is (= [30 65] ((juxt :x :y) (:selrect shape))))
    (t/is (= (:id board) (:parent-id shape)))))
