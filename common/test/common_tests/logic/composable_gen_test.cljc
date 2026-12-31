;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.composable-gen-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.shapes :as cls]
   [app.common.logic.variants :as clv]
   [app.common.math :as mth]
   [app.common.schema.test :as smt]
   [app.common.test-helpers.composable.comp.files :as cf]
   [app.common.test-helpers.composable.comp.nodes :as n]
   [app.common.test-helpers.composable.comp.runner :as r]
   [app.common.test-helpers.composable.comp.setups :as setup]
   [app.common.test-helpers.composable.core :as tm]
   [app.common.test-helpers.composable.gen :as cg]
   [app.common.test-helpers.composable.geometry :as geom]
   [app.common.test-helpers.composable.grid :as grid]
   [app.common.test-helpers.composable.oracle :as oracle]
   [app.common.test-helpers.composable.shadow :as shadow]
   [app.common.test-helpers.composable.variants :as variants]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.test-helpers.texts :as thtx]
   [app.common.types.component :as ctk]
   [app.common.uuid :as uuid]
   [clojure.test :as t]
   [clojure.walk :as walk]))

(t/use-fixtures :each thi/test-fixture)

(t/deftest canonical-retained-references-survive-independent-uuid-allocation
  (let [program     {:world [0 0 {:library true :library-depth 0 :library-grid true :stale-libraries true}]
                     :ops [[:library-add-child 0] [:library-add-child 0] [:library-sync] [:library-undo 0]]}
        situation   (:situation (cg/run program))
        identifiers (atom #{})
        _           (walk/postwalk #(do (when (uuid? %) (swap! identifiers conj %)) %) situation)
        mapping     (into {uuid/zero uuid/zero}
                          (map #(vector % (uuid/next))) (sort-by str (disj @identifiers uuid/zero)))
        renamed     (walk/postwalk #(if (uuid? %) (get mapping %) %) situation)
        expected    (oracle/canonical situation)
        actual      (oracle/canonical renamed)]
    (t/is (true? (oracle/equivalent? expected actual)))
    (t/is (empty? (for [file (vals expected)
                        objects (cf/object-trees file)
                        shape (vals objects)
                        :when (uuid? (:shape-ref shape))]
                    (:shape-ref shape))))))

(t/deftest canonical-retained-references-preserve-identity-and-reject-corruption
  (let [situation (:situation
                   (cg/run {:world [0 0 {:library true :library-depth 0 :library-grid true :stale-libraries true}]
                            :ops [[:library-add-child 0] [:library-add-child 0] [:library-sync]
                                  [:library-undo 0] [:library-undo 0] [:library-add-child 0]]}))
        source-op (cg/resolve-op situation {} [:library-add-child 0])
        owner     (:library-id source-op)
        main-id   (get-in source-op [:shape :id])
        source    (get (cf/all-files situation) owner)
        current   (:shapes (tm/shape-by-id (tm/with-file situation source) main-id))
        copy      (:shape (first (filter #(= main-id (get-in % [:shape :shape-ref])) (cg/tree situation))))
        accepted  (get (cf/reference-libraries situation copy) owner)
        prior     (:shapes (tm/shape-by-id (tm/with-file situation accepted) main-id))
        retained  (set (remove (set current) prior))
        objects   (:objects (thf/current-page (tm/file situation)))
        images    (filterv #(contains? retained (:shape-ref (get objects %))) (:shapes copy))
        id        (first images)
        other     (second images)
        canonical (oracle/canonical situation)
        trees     (mapcat cf/object-trees (vals canonical))
        live-ids  (into #{} (mapcat keys) trees)
        missing   (remove live-ids (keep :shape-ref (mapcat vals trees)))
        replaced  (first (remove (set prior) current))
        corrupt   (fn [changes]
                    (let [file    (tm/file situation)
                          page-id (:id (thf/current-page file))]
                      (oracle/canonical
                       (tm/with-file situation
                         (reduce-kv #(assoc-in %1 [:data :pages-index page-id :objects %2 :shape-ref] %3)
                                    file changes)))))]
    (t/is (= 2 (count retained)))
    (t/is (= [2 2] (sort (vals (frequencies missing)))))
    (t/is (not-any? uuid? missing))
    (doseq [changes [{id (uuid/next)}
                     {id (:shape-ref (get objects other))}
                     {id (:shape-ref (get objects other)) other (:shape-ref (get objects id))}
                     {id replaced}]]
      (t/is (false? (oracle/equivalent? canonical (corrupt changes)))))
    (let [file (first (filter #(= (:name source) (:name %)) (vals canonical)))
          main (first (filter :main-instance (mapcat vals (cf/object-trees file))))]
      (t/is (= (mapv #(conj (:id main) %) (range (count (:shapes main)))) (:shapes main))))))

(t/deftest canonical-retained-versions-do-not-merge-replacements-at-the-same-path
  (let [situation (:situation
                   (cg/run {:world [0 0 {:library true :library-depth 0 :library-grid true :stale-libraries true}]
                            :ops [[:library-add-child 0] [:reset 0] [:library-undo 0]
                                  [:library-add-child 0] [:reset 1] [:library-undo 0]]}))
        canonical (oracle/canonical situation)
        trees     (mapcat cf/object-trees (vals canonical))
        live-ids  (into #{} (mapcat keys) trees)
        retained  (remove live-ids (keep :shape-ref (mapcat vals trees)))
        objects   (:objects (thf/current-page (tm/file situation)))
        missing   (vec (filter #(and (:shape-ref %) (not (some (fn [tree] (get tree (:shape-ref %)))
                                                               (mapcat cf/object-trees (vals (cf/all-files situation))))))
                               (vals objects)))
        file      (tm/file situation)
        page-id   (:id (thf/current-page file))
        swapped   (-> file
                      (assoc-in [:data :pages-index page-id :objects (:id (first missing)) :shape-ref] (:shape-ref (second missing)))
                      (assoc-in [:data :pages-index page-id :objects (:id (second missing)) :shape-ref] (:shape-ref (first missing))))]
    (t/is (= 2 (count retained) (count (set retained)) (count missing)))
    (t/is (not-any? uuid? retained))
    (t/is (false? (oracle/equivalent? canonical (oracle/canonical (tm/with-file situation swapped)))))))

(t/deftest empty-grid-direction-edits-resolve-and-change-the-requested-shape
  (doseq [depth [0 1]
          scope [nil 1]]
    (let [spec      [1 depth {:layout :grid :grid-empty true}]
          initial   (cg/initial-state spec)
          situation (:situation initial)
          tuple     [:grid-direction 0 0 1 scope]
          resolved  (cg/resolve-op situation {} tuple)
          grids     (filter #(= :grid (get-in % [:shape :layout])) (cg/tree situation))
          target-id (:id (:shape (first (filter #(= :grid (get-in % [:shape :layout]))
                                                (cg/candidates situation {} :edit scope)))))
          real      (r/settle (r/step situation (n/edit-grid (constantly target-id) :direction :column)))
          stepped   (cg/step initial tuple)]
      (t/is (some? (thf/validate-file! (tm/file situation) (cf/libraries situation))))
      (t/is (seq grids))
      (t/is (every? #(and (empty? (get-in % [:shape :shapes]))
                          (= {} (get-in % [:shape :layout-grid-cells]))) grids))
      (t/is (= :column (:layout-grid-dir (tm/shape-by-id real target-id))))
      (t/is (= (oracle/snapshot situation) (oracle/snapshot (r/step real (n/undo)))))
      (t/is (= :executed (get-in resolved [:trace :status])))
      (t/is (= target-id (get-in resolved [:shape :id])))
      (t/is (= 1 (get-in stepped [:coverage :random :grid-direction :changed])))
      (t/is (nil? (:op (cg/resolve-op situation {} [:grid-cell 0 0 0 scope]))))
      (t/is (true? (try (cg/run {:world spec :ops [tuple [:undo] [:redo]]}) true
                        (catch #?(:clj Exception :cljs js/Error) error
                          (select-keys (ex-data error) [:invariant :phase :group :failing-op]))))))))

(t/deftest ^:generative empty-grid-direction-intent-survives-component-histories
  (doseq [depth [0 1]
          tail [[[:grid-direction 0 0 0 1]] [[:update-main 0]] [[:reset 0]]
                [[:duplicate 0]] [[:detach 0]] [[:add-child 0]]]]
    (let [program {:world [1 depth {:layout :grid :grid-empty true}]
                   :ops (into [[:grid-direction 0 0 1 1]] (concat tail [[:sync] [:undo] [:redo]]))}]
      (t/is (true? (try (cg/run program) true
                        (catch #?(:clj Exception :cljs js/Error) error
                          (select-keys (ex-data error) [:invariant :phase :group :failing-op]))))
            (pr-str program)))))

(t/deftest ^:generative generated-grid-growth-retains-authored-cells-through-sync-and-undo
  (doseq [direction [:row :column]
          turn-copy? [false true]]
    (let [ops (vec (concat (when (= direction :column) [[:grid-direction 0 0 1 0]])
                           [[:grid-cell 0 0 0 1]]
                           (when turn-copy? [[:grid-direction 0 0 (if (= direction :row) 1 0) 1]])
                           [[:add-child 0] [:add-child 0] [:sync] [:undo] [:redo]]))
          program {:world [1 0 {:layout :grid :layout-children true :grid-square true}]
                   :ops ops}]
      (t/is (true? (try (cg/run program) true
                        (catch #?(:clj Exception :cljs js/Error) error
                          (select-keys (ex-data error) [:invariant :phase :group :failing-op]))))
            (pr-str program)))))

(t/deftest grown-grid-intent-ignores-result-cells-and-copy-track-bounds
  (let [before    (-> (cg/initial-state [1 0 {:layout :grid :layout-children true :grid-square true}])
                      (cg/step [:grid-cell 0 0 0 1]) cg/settle-state
                      (cg/step [:add-child 0]) cg/settle-state)
        id        (get-in (cg/resolve-op (:situation before) (:model before) [:grid-cell 0 0 0 1]) [:shape :id])
        grown     (-> before (cg/step [:add-child 0]) cg/settle-state)
        situation (:situation grown)
        file      (tm/file situation)
        page      (thf/current-page file)
        objects   (:objects page)
        shape     (get objects id)
        source    (get objects (:shape-ref shape))
        cell-id   (:id (first (filter #(= [1 3] [(:row %) (:column %)]) (vals (:layout-grid-cells shape)))))
        extra-id  (uuid/next)
        expected  (:model grown)
        cells     (get-in expected [id :layout-grid-cells :layout-grid-cells])
        predict   (fn [copy reference]
                    (shadow/settle (:model before) (assoc objects id copy) {id reference}))
        check     (fn [copy model]
                    (let [file (assoc-in file [:data :pages-index (:id page) :objects id] copy)]
                      (try (oracle/check (tm/with-file situation file) model) nil
                           (catch #?(:clj Exception :cljs js/Error) error (:invariant (ex-data error))))))]
    (t/is (= 6 (count cells)))
    (t/is (= #{[1 1] [1 2] [1 3] [2 1] [2 2] [2 3]} (set (map (juxt :row :column) cells))))
    (t/is (= (frequencies (:shapes shape)) (frequencies (mapcat :shapes cells))))
    (t/is (nil? (check shape expected)))
    (let [stale   (tm/shape-by-id (:situation before) id)
          pending (predict stale source)]
      (t/is (= (:model before) pending) "A source ahead of its pending copy cannot grow that copy's model")
      (t/is (grid/matches-context? stale (get-in pending [id :layout-grid-cells :layout-grid-cells]))))
    (t/is (= expected (predict shape (update source :layout-grid-cells
                                             #(update-vals % (fn [cell] (assoc cell :align-self :end :shapes [])))))))
    (doseq [corrupt [#(assoc-in % [:layout-grid-cells cell-id :align-self] :end)
                     #(assoc-in % [:layout-grid-cells cell-id :justify-self] :center)
                     #(assoc-in % [:layout-grid-cells cell-id :position] :manual)
                     #(assoc-in % [:layout-grid-cells cell-id :shapes] [])
                     #(assoc-in % [:layout-grid-cells cell-id :shapes] [(first (:shapes shape))])
                     #(assoc-in % [:layout-grid-cells cell-id :column] 4)
                     #(assoc-in % [:layout-grid-cells extra-id]
                                {:id extra-id :row 2 :column 4 :row-span 1 :column-span 1
                                 :position :auto :align-self :auto :justify-self :auto :shapes []})
                     #(update % :layout-grid-columns conj {:type :flex :value 1})
                     #(assoc % :layout-grid-dir :column)]]
      (let [copy  (corrupt shape)
            model (predict copy source)]
        (t/is (= expected model) "Corrupt result values cannot supply expected cells")
        (t/is (= :I9 (check copy model)))))
    (t/is (= :I3 (check (update shape :touched disj :layout-grid-cells) expected)))
    (let [remapped (grid/remap-groups (get expected id) (zipmap (:shapes shape) (reverse (:shapes shape))))
          cells    (get-in remapped [:layout-grid-cells :layout-grid-cells])]
      (t/is (false? (grid/matches-context? (update shape :layout-grid-columns conj {:type :flex :value 1}) cells))))
    (let [prior    (get-in before [:model id :layout-grid-cells :layout-grid-cells])
          ;; Both source and copy lose their track growth, while the new child remains.
          dropped  (assoc shape :layout-grid-columns (vec (take 2 (:layout-grid-columns shape))))
          context  (grid/get-context dropped)
          cells    (grid/settle-cells prior dropped objects context)]
      (t/is (= 6 (count cells)))
      (t/is (= (frequencies (:shapes shape)) (frequencies (mapcat :shapes cells))))
      (t/is (false? (grid/matches-context? dropped cells))))))

(t/deftest ^:generative grid-growth-context-survives-remapping-and-library-acceptance
  (doseq [program
          (concat
           (for [tail [[[:duplicate 0] [:undo] [:redo]] [[:update-main 0] [:undo] [:redo]]
                       [[:reset 0] [:undo] [:redo]] [[:detach 0] [:undo] [:redo]]]]
             {:world [1 0 {:layout :grid :layout-children true :grid-square true}]
              :ops (into [[:grid-cell 0 0 0 1] [:add-child 0] [:add-child 0] [:sync 1]] tail)})
           [{:world [1 1 {:layout :grid :layout-children true :grid-square true}]
             :ops [[:grid-cell 0 0 0 1] [:add-child 0] [:add-child 0] [:sync 1] [:detach 0] [:undo] [:redo]]}
            {:world [1 0 {:library true :library-depth 0 :library-grid true :stale-libraries true}]
             :ops [[:grid-cell 0 0 0 2] [:library-add-child 0] [:library-add-child 0]
                   [:edit 0 1 1 2] [:library-sync] [:undo] [:redo]]}])]
    (t/is (true? (try (cg/run program) true
                      (catch #?(:clj Exception :cljs js/Error) error
                        (select-keys (ex-data error) [:invariant :phase :group :failing-op]))))
          (pr-str program))))

(t/deftest ^:generative whole-program-failures-keep-the-same-signature-without-a-skipped-tail
  (doseq [[world ops source?]
          [[[1 0] [[:edit 0 0 1 1] [:edit 0 1 1 1]] false]
           [[1 0 {:library true}] [[:edit 0 0 1 1] [:edit 0 1 1 1]] false]
           [[1 0 {:library true :stale-libraries true}]
            [[:library-edit 0 0 1] [:library-edit 0 1 1]] true]]
          direction [:undo :redo]]
    (let [short-program {:world world :ops ops}
          long-program  (update short-program :ops conj [:restore 0])
          phase         (keyword (str (when source? "source-") "sequence-" (name direction)))
          step          r/step
          previous      (atom nil)
          corrupt       (fn [situation]
                          (let [file    (tm/file situation)
                                page    (thf/current-page file)
                                id      (get-in (first (filter #(get-in % [:shape :main-instance])
                                                               (cg/tree situation))) [:shape :id])
                                changes (cls/generate-update-shapes
                                         (pcb/empty-changes nil (:id page)) [id]
                                         #(assoc % :opacity 0.375) (:objects page) {:ignore-touched true})]
                            (tm/with-file situation (thf/apply-changes file changes))))
          failure       (fn [run]
                          (try (reset! previous nil) (run) nil
                               (catch #?(:clj Exception :cljs js/Error) error
                                 (select-keys (ex-data error) [:invariant :phase :failing-op :trace]))))
          coverage      (atom {})
          signature     (atom nil)
          real          (cg/run long-program)]
      (t/is (map? (cg/run short-program)) "Real whole-program undo/redo passes")
      (t/is (= 2 (get-in real [:executed (if source? :library-edit :edit)])))
      (t/is (= :skip (:status (peek (:trace real)))))
      (with-redefs [r/step (fn [situation op]
                             (let [after (step situation op)
                                   kind  (n/op-kind op)
                                   prior @previous]
                               (reset! previous kind)
                               (if (= direction prior kind) (corrupt after) after)))]
        (doseq [program [long-program short-program]]
          (let [data (failure #(cg/run program))]
            (t/is (= :I7 (:invariant data)))
            (t/is (= phase (:phase data)))
            (t/is (= [:executed :executed]
                     (mapv :status (take 2 (:trace data)))))
            (t/is (nil? (:failing-op data)) "The failure belongs to the whole history")))
        (t/is (some? (failure #(cg/check-program long-program coverage signature))))
        (t/is (= [:I7 nil phase nil] @signature))
        (t/is (some? (failure #(cg/check-program short-program coverage signature)))
              "Removing the skipped tail must preserve the whole-program failure")))))

(t/deftest ^:generative deferred-failures-name-the-executed-action-and-keep-the-shrink-signature
  (let [short-program {:world [1 0] :ops [[:edit 0 0 1 1] [:update-main 0]]}
        long-program  (update short-program :ops conj [:style 0 3 1 1])
        settle        r/settle
        corrupt       (fn [situation]
                        (let [id   ((n/main-head-of "random-0") situation)
                              main (tm/shape-by-id situation id)]
                          (if (= "#ff0000" (get-in main [:fills 0 :fill-color]))
                            (let [file    (tm/file situation)
                                  page    (thf/current-page file)
                                  ids     (mapv (comp :id :shape)
                                                (filter #(= (:component-id main) (get-in % [:shape :component-id]))
                                                        (cg/tree situation)))
                                  changes (cls/generate-update-shapes
                                           (pcb/empty-changes nil (:id page)) ids
                                           #(assoc % :fills (ths/sample-fills-color :fill-color "#FFFFFF"))
                                           (:objects page) {:ignore-touched true})]
                              (tm/with-file situation (thf/apply-changes file changes)))
                            situation)))
        failure       (fn [run]
                        (try (run) nil
                             (catch #?(:clj Exception :cljs js/Error) error
                               (select-keys (ex-data error) [:invariant :phase :failing-op :trace]))))
        coverage      (atom {})
        signature     (atom nil)]
    (t/is (map? (cg/run long-program)) "The real program passes before corrupting settlement")
    (with-redefs [r/settle (fn
                             ([situation] (corrupt (settle situation (r/pending-components situation))))
                             ([situation ids] (corrupt (settle situation ids))))]
      (doseq [program [long-program short-program]]
        (let [data (failure #(cg/run program))]
          (t/is (= :I9 (:invariant data)))
          (t/is (= :requested-update-main (:phase data)))
          (t/is (= [:edit :update-main] (mapv :kind (:trace data))))
          (t/is (= [:update-main 0] (:failing-op data)))))
      (t/is (some? (failure #(cg/check-program long-program coverage signature))))
      (t/is (= [:I9 nil :requested-update-main :update-main] @signature))
      (t/is (some? (failure #(cg/check-program short-program coverage signature)))
            "Removing an unexecuted tuple must preserve the failure"))
    (with-redefs [n/change-property (fn [target _property _value] (n/reset target))]
      (let [data (failure #(cg/run short-program))]
        (t/is (= :I9 (:invariant data)))
        (t/is (= :requested-scalar (:phase data)))
        (t/is (= [:edit 0 0 1 1] (:failing-op data))))
      (t/is (true? (cg/check-program short-program coverage signature))
            "A genuinely different shrink failure remains rejected"))))

(t/deftest immediate-failures-name-the-action-being-executed
  (let [program {:world [1 0] :ops [[:edit 0 0 1 1] [:update-main 0]]}
        failure (with-redefs [n/update-main n/reset]
                  (try (cg/run program) nil
                       (catch #?(:clj Exception :cljs js/Error) error (ex-data error))))]
    (t/is (= :I9 (:invariant failure)))
    (t/is (= :requested-update-main (:phase failure)))
    (t/is (= [:edit] (mapv :kind (:trace failure))))
    (t/is (= [:update-main 0] (:failing-op failure)))))

(t/deftest ^:generative update-main-intent-rejects-losing-the-copy-value-while-every-copy-agrees
  (doseq [program [{:world [1 0] :ops [[:edit 0 0 1 1] [:update-main 0]]}
                   {:world [1 0 {:library true}] :ops [[:edit 0 0 1 2] [:update-main 0]]}
                   {:world [1 0 {:library true :library-depth 0 :library-grid true}]
                    :ops [[:grid-cell 0 0 0 2] [:update-main 0]]}
                   {:world [1 0 {:layout :grid :layout-children true :grid-square true}]
                    :ops [[:grid-cell 0 0 0 1] [:update-main 0]]}]]
    (t/is (map? (cg/run program)) "Real update-main preserves the authored value")
    (let [failure (with-redefs [n/update-main n/reset]
                    (try (cg/run program) nil
                         (catch #?(:clj Exception :cljs js/Error) error (ex-data error))))]
      (t/is (= :I9 (:invariant failure)) (pr-str failure))
      (t/is (= :requested-update-main (:phase failure)) (pr-str failure)))))

(t/deftest ^:generative update-main-checks-scalar-text-and-geometry-intent
  (let [styles   (for [property (range (count cg/style-edits))]
                   {:world [1 0 {:layout (if (= property 26) :grid :flex)
                                 :layout-children true :layout-item-margins true}]
                    :ops [[:style 0 property (if (= property 27) 0 1) 1] [:update-main 0]]})
        texts    (for [unit (range (count cg/text-style-edits))]
                   {:world [1 0 {:text true :text-styles true}]
                    :ops [[:text-style 1 unit 1] [:update-main 0]]})
        geometry (for [action (range 1 6)]
                   {:world [1 0] :ops [[:transform 0 action 2 4] [:update-main 0]]})
        programs (concat styles texts geometry
                         [{:world [1 0 {:text true :text-styles true}]
                           :ops [[:text 1 0 1] [:update-main 0]]}
                          {:world [1 0] :ops [[:transform 0 0 1 2] [:update-main 0]]}])]
    (doseq [program programs]
      (let [result  (cg/run program)
            failure (with-redefs [n/update-main n/reset]
                      (try (cg/run program) nil
                           (catch #?(:clj Exception :cljs js/Error) error (ex-data error))))]
        (t/is (= 1 (get-in result [:coverage :random :update-main :changed])) (pr-str program))
        (t/is (= :I9 (:invariant failure)) (pr-str [program failure]))
        (t/is (= :requested-update-main (:phase failure)) (pr-str [program failure]))))))

(t/deftest update-main-intent-survives-until-deferred-sync-finishes
  (let [edited    (-> (cg/initial-state [1 0]) (cg/step [:edit 0 0 1 1]) cg/settle-state)
        id        (get-in (cg/resolve-op (:situation edited) (:model edited) [:update-main 0]) [:shape :id])
        source    (tm/shape-by-id (:situation edited) id)
        main      (tm/shape-by-id (:situation edited) (:shape-ref source))
        ids       (mapv (comp :id :shape) (filter #(= (:component-id source) (get-in % [:shape :component-id]))
                                                  (cg/tree (:situation edited))))
        updated   (cg/step edited [:update-main 0])
        settle    r/settle
        corrupt   (fn [situation]
                    (let [file    (tm/file situation)
                          page    (thf/current-page file)
                          changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page)) ids
                                                              #(assoc % :fills (:fills main)) (:objects page)
                                                              {:ignore-touched true})]
                      (tm/with-file situation (thf/apply-changes file changes))))
        check     (fn [synchronize]
                    (with-redefs [r/settle (fn
                                             ([situation] (corrupt (settle situation (r/pending-components situation))))
                                             ([situation components] (corrupt (settle situation components))))]
                      (try (cg/settle-state (cond-> updated synchronize (cg/step [:sync]))) nil
                           (catch #?(:clj Exception :cljs js/Error) error (ex-data error)))))]
    (t/is (= (:fills source) (:fills (tm/shape-by-id (:situation updated) (:id main)))))
    (doseq [synchronize [false true]]
      (let [failure (check synchronize)]
        (t/is (= :I9 (:invariant failure)) (pr-str failure))
        (t/is (= :requested-update-main (:phase failure)) (pr-str failure))))))

(t/deftest authored-grid-cell-values-are-checked-against-intent-instead-of-the-main
  (let [situation (cg/world [1 0 {:layout :grid :layout-children true}])
        id        ((n/nth-copy-head-of "random-0" 0) situation)
        shape     (tm/shape-by-id situation id)
        cell-id   (:id (first (sort-by (juxt :row :column) (vals (:layout-grid-cells shape)))))
        intended  (assoc-in shape [:layout-grid-cells cell-id :align-self] :end)
        file      (tm/file situation)
        page      (thf/current-page file)
        changes   (cls/generate-update-shapes (pcb/empty-changes nil (:id page)) [id]
                                              (constantly intended) (:objects page) {})
        edited    (tm/with-file situation (thf/apply-changes file changes))
        model     {id {:layout-grid-cells (shadow/values intended :layout-grid-cells)}}
        failure   (try (oracle/check edited model) nil
                       (catch #?(:clj Exception :cljs js/Error) error (ex-data error)))]
    (t/is (= #{:layout-grid-cells} (:touched (tm/shape-by-id edited id))))
    (t/is (nil? failure) (pr-str failure))))

(t/deftest ^:generative grid-overrides-survive-component-histories
  (doseq [ops [[[:grid-direction 0 0 1 1] [:grid-direction 0 0 1 0]
                [:grid-direction 0 0 0 0] [:update-main 0]
                [:grid-direction 0 0 0 1] [:reset 0] [:undo] [:redo]]
               [[:grid-cell 0 0 0 1] [:grid-cell 0 1 1 0] [:grid-cell 0 0 2 0]
                [:update-main 0] [:grid-cell 0 1 2 1] [:reset 0] [:undo] [:redo]]
               [[:grid-cell 0 0 0 1] [:duplicate 0] [:undo] [:redo] [:update-main 0]]
               [[:grid-direction 0 0 1 1] [:add-child 0] [:undo] [:redo]]
               [[:grid-cell 0 0 0 1] [:remove-child 0] [:undo] [:redo]]
               [[:grid-cell 0 0 0 1] [:detach 0] [:undo] [:redo]]]]
    (let [result (cg/run {:world [1 0 {:layout :grid :layout-children true :grid-square true}] :ops ops})]
      (doseq [kind (set (map first ops))]
        (t/is (zero? (get-in result [:coverage :random kind :skipped] 0)) (str kind " in " ops))
        (when-not (#{:undo :redo} kind)
          (t/is (pos? (get-in result [:coverage :random kind :changed] 0)) (str kind " in " ops)))))))

(t/deftest grid-directions-track-both-groups-and-reject-dropped-main-edits
  (let [initial  (cg/initial-state [1 0 {:layout :grid :layout-children true :grid-square true}])
        resolved (cg/resolve-op (:situation initial) {} [:grid-direction 0 0 1 1])
        id       (get-in resolved [:shape :id])
        edited   (-> initial (cg/step [:grid-direction 0 0 1 1]) cg/settle-state)
        file     (tm/file (:situation edited))
        path     [:data :pages-index (:id (thf/current-page file)) :objects id]
        check    (fn [file]
                   (try (oracle/check (tm/with-file (:situation edited) file) (:model edited)) nil
                        (catch #?(:clj Exception :cljs js/Error) error (:invariant (ex-data error)))))
        main     (tm/shape-by-id (:situation initial) (:shape-ref (:shape resolved)))
        dropped  (fn [action value]
                   (try (oracle/check-requested-grid main main action value) nil
                        (catch #?(:clj Exception :cljs js/Error) error (:invariant (ex-data error)))))]
    (t/is (= #{:layout-grid-dir :layout-grid-cells} (set (keys (get (:model edited) id)))))
    (t/is (= :I9 (check (assoc-in file (conj path :layout-grid-dir) :row))))
    (t/is (= :I3 (check (update-in file (conj path :touched) disj :layout-grid-dir))))
    (t/is (= :I3 (check (update-in file (conj path :touched) disj :layout-grid-cells))))
    (t/is (= :I9 (dropped :direction :column)))))

(t/deftest detaching-an-outer-copy-remaps-inherited-grid-cell-intent
  (let [result (cg/run {:world [1 1 {:layout :grid :layout-children true :grid-square true}]
                        :ops [[:grid-cell 0 0 0 1] [:detach 0] [:undo] [:redo]]})]
    (t/is (= 1 (get-in result [:coverage :random :grid-cell :changed])))
    (t/is (= 1 (get-in result [:coverage :random :detach :changed])))))

(t/deftest grid-intent-rejects-corrupt-values-members-and-missing-groups
  (let [initial   (cg/initial-state [1 0 {:layout :grid :layout-children true :grid-square true}])
        resolved  (cg/resolve-op (:situation initial) {} [:grid-cell 0 0 0 1])
        id        (get-in resolved [:shape :id])
        cell-id   (:id (first (sort-by (juxt :row :column) (vals (get-in resolved [:shape :layout-grid-cells])))))
        edited    (-> initial (cg/step [:grid-cell 0 0 0 1]) cg/settle-state)
        situation (:situation edited)
        file      (tm/file situation)
        path      [:data :pages-index (:id (thf/current-page file)) :objects id]
        invariant (fn [file]
                    (try (oracle/check (tm/with-file situation file) (:model edited)) nil
                         (catch #?(:clj Exception :cljs js/Error) error (:invariant (ex-data error)))))]
    (t/is (= :I9 (invariant (assoc-in file (into path [:layout-grid-cells cell-id :align-self]) :start))))
    (t/is (= :I9 (invariant (assoc-in file (into path [:layout-grid-cells cell-id :justify-self]) :end))))
    (t/is (= :I9 (invariant (assoc-in file (into path [:layout-grid-cells cell-id :shapes]) []))))
    (t/is (= :I4 (invariant (update-in file (conj path :shapes) #(vec (reverse %))))))
    (t/is (= :I3 (invariant (update-in file (conj path :touched) disj :layout-grid-cells))))))

(t/deftest ^:generative nesting-a-copy-alongside-a-hidden-layout-child-stays-settled
  (t/is (map? (cg/run {:world [3 0 {:text true :text-styles true :layout :flex}]
                       :ops [[:delete 9 9 1 2] [:text 5 9 1 3] [:style 3 1 1]
                             [:restore 5 8 1 6] [:nest 5 6 0 2] [:undo] [:redo]]}))))

(t/deftest ^:generative swapping-a-copy-with-authored-position-constraints-stays-settled
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true :rich-variants true
                                    :text true :text-styles true :layout :flex :layout-copies true}]
                       :ops [[:style 12 9 11 6] [:delete 10 14 10 12] [:swap 17 2 14 5]
                             [:undo] [:redo]]}))))

(t/deftest ^:generative nesting-a-swapped-copy-in-a-blocked-main-authors-its-lock
  (t/is (map? (cg/run {:world [2 0 {:library true :variants true :rich-variants true
                                    :text true :text-styles true :layout nil :layout-copies true}]
                       :ops [[:style 3 2 1] [:swap 0 0 0 0] [:nest 0 0 0 0]
                             [:undo] [:redo]]}))))

(t/deftest nesting-lock-expectations-reject-a-missing-lock-or-override
  (let [state (reduce cg/step
                      (cg/initial-state [2 0 {:library true :variants true :rich-variants true
                                              :text true :text-styles true :layout nil :layout-copies true}])
                      [[:style 3 2 1] [:swap 0 0 0 0]])
        id (get-in (cg/resolve-op (:situation state) (:model state) [:nest 0]) [:shape :id])
        nested (-> state (cg/step [:nest 0]) cg/settle-state)
        situation (:situation nested)
        model (:model nested)
        file (tm/file situation)
        path [:data :pages-index (:id (thf/current-page file)) :objects id]
        invariant (fn [file]
                    (try (oracle/check (tm/with-file situation file) model) nil
                         (catch #?(:clj Exception :cljs js/Error) error
                           (:invariant (ex-data error)))))]
    (t/is (= {:blocked true} (get-in model [id :modifiable-group])))
    (t/is (= :I9 (invariant (assoc-in file (conj path :blocked) false))))
    (t/is (= :I3 (invariant (update-in file (conj path :touched) disj :modifiable-group))))))

(t/deftest ^:generative generated-swap-can-target-a-loaded-library-component
  (t/is (map? (cg/run {:world [2 0 {:library true :stale-libraries true
                                    :library-variants true :variants true}]
                       :ops [[:delete 0] [:swap 3]]}))))

(t/deftest ^:generative scalar-style-edits-author-their-own-group-and-propagate-from-mains
  (doseq [property (range 14)]
    (let [result (cg/run {:world [2 1 {:layout :flex}]
                          :ops [[:style 0 property 1 1] [:style 1 property 1 0]
                                [:sync] [:undo] [:redo]]})]
      (t/is (pos? (get-in result [:coverage :random :style :changed] 0))
            (str "style property " property)))))

(t/deftest frame-only-styles-target-frames-in-each-edit-scope
  (let [situation (cg/world [2 1 {:library true :text true}])]
    (doseq [property [5 6] scope [0 1 2]]
      (let [resolved (cg/resolve-op situation {} [:style 1 property 1 scope])]
        (t/is (= :frame (get-in resolved [:shape :type]))
              (str "property " property ", scope " scope))))))

(t/deftest generated-effect-and-corner-edits-have-distinct-inputs
  (let [situation (cg/world [2 1 {}])]
    (doseq [[index attr] [[14 :shadow] [15 :blur] [16 :background-blur]
                          [17 :r2] [18 :r3] [19 :r4]]]
      (let [resolved (cg/resolve-op situation {} [:style 0 index 1 1])]
        (t/is (= attr (:property resolved)))
        (t/is (some? (:op resolved)))
        (when (= attr (:property resolved))
          (t/is (not= (get (:shape resolved) attr) (:value resolved))))))))

(t/deftest effect-and-corner-overrides-reject-lost-values-or-groups
  (doseq [[index attr group] [[14 :shadow :shadow-group] [15 :blur :blur-group]
                              [16 :background-blur :blur-group] [17 :r2 :radius-group]
                              [18 :r3 :radius-group] [19 :r4 :radius-group]]]
    (let [initial   (cg/initial-state [1 0 {}])
          resolved  (cg/resolve-op (:situation initial) {} [:style 0 index 1 1])
          shape     (:shape resolved)
          expected  (shadow/values (assoc shape attr (:value resolved)) group)
          edited    (-> initial (cg/step [:style 0 index 1 1]) cg/settle-state)
          situation (:situation edited)
          model     (:model edited)
          file      (tm/file situation)
          path      [:data :pages-index (:id (thf/current-page file)) :objects (:id shape)]
          invariant (fn [file]
                      (try (oracle/check (tm/with-file situation file) model) nil
                           (catch #?(:clj Exception :cljs js/Error) error
                             (:invariant (ex-data error)))))]
      (t/is (= expected (get-in model [(:id shape) group])))
      (t/is (= :I9 (invariant (update-in file path
                                         #(merge (dissoc % attr) (select-keys shape [attr]))))))
      (t/is (= :I3 (invariant (update-in file (conj path :touched) disj group)))))))

(t/deftest ^:generative main-effect-and-corner-edits-reach-clean-copies-and-spare-overrides
  (doseq [property (range 14 20)]
    (let [initial    (cg/initial-state [1 0 {}])
          situation  (:situation initial)
          resolved   (cg/resolve-op situation {} [:style 0 property 1 1])
          copy       (:shape resolved)
          attr       (:property resolved)
          main-index (first (keep-indexed (fn [index entry]
                                            (when (= (:shape-ref copy) (get-in entry [:shape :id])) index))
                                          (cg/candidates situation {} :edit 0)))
          main-edit  [:style main-index property 0 0]
          copies     (filter #(= (:shape-ref copy) (get-in % [:shape :shape-ref])) (cg/tree situation))
          inherited  (-> initial (cg/step main-edit) cg/settle-state)
          overridden (-> inherited (cg/step [:style 0 property 1 1]) cg/settle-state)
          updated    (-> overridden (cg/step (assoc main-edit 3 2)) cg/settle-state)
          requested  (:value (cg/resolve-op situation {} (assoc main-edit 3 2)))]
      (t/is (some? main-index))
      (t/is (= 2 (count copies)))
      (t/is (not= requested (:value resolved)))
      (doseq [{:keys [shape]} copies]
        (let [actual (tm/shape-by-id (:situation updated) (:id shape))]
          (t/is (= (if (= (:id copy) (:id shape)) (:value resolved) requested) (get actual attr)))
          (t/is (= (= (:id copy) (:id shape)) (boolean (seq (:touched actual)))))))
      (t/is (map? (cg/run {:world [1 0 {}]
                           :ops [main-edit [:style 0 property 1 1] (assoc main-edit 3 2)
                                 [:undo] [:redo]]}))))))

(t/deftest ^:generative generated-effects-and-corners-survive-component-operations
  (doseq [property (range 14 20)]
    (t/is (map? (cg/run {:world [2 1 {:variants true :rich-variants true}]
                         :ops [[:style 0 property 1 1] [:style 1 property 1 0]
                               [:undo] [:redo] [:update-main 0]
                               [:style 0 property 0 1] [:reset 0]
                               [:style 0 property 1 1] [:detach 0]
                               [:undo] [:redo]]})))))

(t/deftest generated-layout-container-edits-have-distinct-inputs
  (let [situation (cg/world [1 0 {:layout :flex}])]
    (doseq [[index attr] [[20 :layout-flex-dir] [21 :layout-wrap-type]
                          [22 :layout-justify-content] [23 :layout-align-content]
                          [24 :layout-gap-type] [25 :layout-padding-type]]]
      (let [resolved (cg/resolve-op situation {} [:style 0 index 1 1])]
        (t/is (= attr (:property resolved)))
        (t/is (some? (:op resolved)))
        (t/is (not= (get (:shape resolved) attr) (:value resolved)))))))

(t/deftest layout-container-fixture-has-several-children-before-copying
  (doseq [layout [:flex :grid]]
    (let [situation (cg/world [1 0 {:layout layout :layout-children true}])
          main-id   ((n/main-head-of "random-0") situation)
          entries   (cg/tree situation)
          heads     (filter #(or (= main-id (get-in % [:shape :id]))
                                 (= main-id (get-in % [:shape :shape-ref]))) entries)
          ids       (map (comp :id :shape) entries)]
      (t/is (= 3 (count heads)))
      (t/is (= (count ids) (count (set ids))))
      (doseq [{:keys [shape]} heads]
        (t/is (= 3 (count (:shapes shape))))
        (t/is (= {:row-gap 5 :column-gap 9} (:layout-gap shape)))
        (t/is (= {:p1 3 :p2 6 :p3 9 :p4 12} (:layout-padding shape)))))))

(def layout-container-cases
  [[20 :layout-flex-dir :layout-flex-dir #{:flex}]
   [21 :layout-wrap-type :layout-wrap-type #{:flex}]
   [22 :layout-justify-content :layout-justify-content #{:flex :grid}]
   [23 :layout-align-content :layout-align-content #{:flex :grid}]
   [24 :layout-gap-type :layout-gap #{:flex :grid}]
   [25 :layout-padding-type :layout-padding #{:flex :grid}]
   [26 :layout-justify-items :layout-justify-items #{:grid}]])

(def layout-item-cases
  [[27 :layout-item-margin-type :layout-item-margin #{:flex :grid}]
   [28 :layout-item-align-self :layout-item-align-self #{:flex}]
   [29 :layout-item-h-sizing :layout-item-h-sizing #{:flex :grid}]
   [30 :layout-item-v-sizing :layout-item-v-sizing #{:flex :grid}]
   [31 :layout-item-min-w :layout-item-min-w #{:flex :grid}]
   [32 :layout-item-max-w :layout-item-max-w #{:flex :grid}]
   [33 :layout-item-min-h :layout-item-min-h #{:flex :grid}]
   [34 :layout-item-max-h :layout-item-max-h #{:flex :grid}]
   [35 :layout-item-absolute :layout-item-absolute #{:flex :grid}]
   [36 :layout-item-z-index :layout-item-z-index #{:flex :grid}]])

(t/deftest remaining-layout-inputs-resolve-only-in-their-own-context
  (doseq [layout [nil :flex :grid]
          [property attr _ layouts] (into [[26 :layout-justify-items :layout-justify-items #{:grid}]]
                                          layout-item-cases)]
    (let [situation (cg/world [1 0 {:layout layout :layout-children true}])
          resolved  (cg/resolve-op situation {} [:style 0 property 1 1])
          parent    (tm/shape-by-id situation (get-in resolved [:shape :parent-id]))]
      (t/is (= attr (:property resolved)))
      (if (contains? layouts layout)
        (do
          (t/is (some? (:op resolved)))
          (t/is (not= (get (:shape resolved) attr) (:value resolved)))
          (t/is (= layout (if (= property 26) (get-in resolved [:shape :layout]) (:layout parent)))))
        (do
          (t/is (nil? (:op resolved)))
          (t/is (= :skip (get-in resolved [:trace :status]))))))))

(t/deftest asymmetric-item-margins-are-settled-before-copying
  (doseq [layout [:flex :grid]]
    (let [situation (cg/world [1 0 {:layout layout :layout-children true :layout-item-margins true}])
          main-id   ((n/main-rect-of "random-0") situation)
          images    (filter #(or (= main-id (get-in % [:shape :id]))
                                 (= main-id (get-in % [:shape :shape-ref]))) (cg/tree situation))]
      (t/is (= 3 (count images)))
      (doseq [{:keys [shape]} images]
        (t/is (= {:m1 2 :m2 4 :m3 6 :m4 8} (:layout-item-margin shape)))
        (t/is (= :multiple (:layout-item-margin-type shape))))
      (t/is (= :valid (try (oracle/check situation {}) :valid
                           (catch #?(:clj Exception :cljs js/Error) error
                             (select-keys (ex-data error) [:invariant :group]))))))))

(t/deftest multi-child-layout-fixtures-start-settled-before-user-actions
  (doseq [layout [:flex :grid] depth [0 1]]
    (let [situation (cg/world [2 depth {:layout layout :layout-copies true :layout-children true}])
          main      (ths/get-shape (tm/file situation) :sync-random-0-head)]
      (t/is (= {:row-gap 5 :column-gap 9} (:layout-gap main)))
      (t/is (= {:p1 3 :p2 6 :p3 9 :p4 12} (:layout-padding main)))
      (when (= layout :grid)
        (let [assigned (mapcat :shapes (vals (:layout-grid-cells main)))]
          (t/is (= (set (:shapes main)) (set assigned)))
          (t/is (= (count (:shapes main)) (count assigned)))))
      (t/is (= :valid (try (oracle/check situation {}) :valid
                           (catch #?(:clj Exception :cljs js/Error) error
                             (select-keys (ex-data error) [:invariant :group]))))))))

(t/deftest ^:generative empty-grid-fixtures-keep-children-of-other-grids-assigned
  (doseq [depth [0 1 2] layout-children [false true]]
    (let [spec      [2 depth {:layout :grid :grid-empty true :layout-copies true
                              :layout-children layout-children}]
          situation (cg/world spec)]
      (doseq [{:keys [shape]} (cg/tree situation)
              :when (= :grid (:layout shape))]
        (t/is (= (set (:shapes shape)) (set (mapcat :shapes (vals (:layout-grid-cells shape)))))
              (pr-str spec (:name shape))))
      (t/is (map? (cg/run {:world spec :ops [[:sync] [:grid-direction 0 0 1 1]]}))
            (pr-str spec)))))

(t/deftest ^:generative generated-layout-worlds-start-with-settled-layouts
  (doseq [layout [:flex :grid] margins [false true] copies [false true]]
    (let [spec      [2 2 {:variants true :rich-variants true :text true :text-styles true
                          :layout layout :layout-item-margins margins :layout-copies copies}]
          situation (cg/world spec)
          reflowed  (cf/apply-changes situation (n/get-layout-reflow-changes situation))]
      (t/is (= (:data (tm/file situation)) (:data (tm/file reflowed))) (pr-str spec))))
  (t/is (map? (cg/run {:world [2 2 {:variants true :rich-variants true :text true :text-styles true
                                    :layout :grid :layout-item-margins true :layout-copies true}]
                       :ops [[:grid-direction 0 0 0 1] [:grid-cell 0 0 0 1]]}))))

(t/deftest moving-a-flow-layout-child-does-not-author-initial-reflow
  (let [result (cg/run {:world [2 0 {:text true :text-styles true :layout :flex :layout-children true}]
                        :ops [[:transform 0 0 0 2]]})]
    (t/is (empty? (:model result)))
    (t/is (every? #(empty? (get-in % [:shape :touched])) (cg/tree (:situation result))))))

(t/deftest ^:generative changing-source-margin-settles-copies-before-moving-a-flow-child
  (let [result (cg/run {:world [2 0 {:text true :text-styles true :layout :flex :layout-children true}]
                        :ops [[:style 0 10 1] [:transform 0 0 0 2]]})]
    (t/is (every? #(not (contains? % :geometry-group)) (vals (:model result))))))

(t/deftest ^:generative justifying-a-single-flex-child-keeps-layout-finite
  (t/is (map? (cg/run {:world [2 0 {:library true :variants true :rich-variants true
                                    :text true :text-styles true :layout :flex :layout-copies true}]
                       :ops [[:style 0 22 1]]}))))

(t/deftest editing-library-copy-text-does-not-author-an-empty-typography
  (let [result (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true
                                     :stale-libraries true :library-depth 1 :library true
                                     :rich-variants true :library-text true :layout-copies true :text true}]
                        :ops [[:text-style 14 0 0 0]]})]
    (t/is (every? #(not (contains? % :text-content-typography)) (vals (:model result))))))

(t/deftest layout-property-reflow-joins-the-primary-undo-group
  (let [initial (cg/world [1 0 {:layout :flex :layout-children true}])
        id      (thi/id :sync-random-0-copyhead-0)
        ids     (:shapes (tm/shape-by-id initial id))
        points  (fn [situation] (mapv #(:points (tm/shape-by-id situation %)) ids))
        changed (r/step initial (n/change-property :sync-random-0-copyhead-0 :layout-gap
                                                   {:row-gap 20 :column-gap 25}))
        undone  (r/step changed (n/undo))
        redone  (r/step undone (n/redo))]
    (t/is (not= (points initial) (points changed)))
    (t/is (= #{:layout-gap} (:touched (tm/shape-by-id changed id))))
    (t/is (every? #(empty? (:touched (tm/shape-by-id changed %))) ids))
    (t/is (= (oracle/snapshot initial) (oracle/snapshot undone)))
    (t/is (= (oracle/snapshot changed) (oracle/snapshot redone)))))

(t/deftest layout-container-edits-refuse-inapplicable-targets
  (doseq [layout [nil :flex :grid] scope [0 1 2]]
    (let [situation (cg/world [2 1 {:layout layout :layout-copies true :library true :text true}])]
      (doseq [[property attr _ layouts] layout-container-cases]
        (let [resolved (cg/resolve-op situation {} [:style 0 property 1 scope])]
          (t/is (= attr (:property resolved)))
          (if (and (contains? layouts layout) (not= scope 2))
            (do
              (t/is (some? (:op resolved)))
              (t/is (= :frame (get-in resolved [:shape :type])))
              (t/is (= layout (get-in resolved [:shape :layout]))))
            (do
              (t/is (nil? (:op resolved)))
              (t/is (= :skip (get-in resolved [:trace :status]))))))))))

(t/deftest layout-container-overrides-retain-values-and-companions
  (doseq [[property attr group layouts] layout-container-cases
          layout (sort layouts)]
    (t/testing (str attr " in " layout)
      (let [initial    (cg/initial-state [1 0 {:layout layout :layout-children true}])
            situation  (:situation initial)
            resolved   (cg/resolve-op situation {} [:style 0 property 1 1])
            shape      (:shape resolved)
            id         (:id shape)
            expected   (case attr
                         :layout-gap-type {:layout-gap-type (:value resolved) :layout-gap (:layout-gap shape)}
                         :layout-padding-type {:layout-padding-type (:value resolved) :layout-padding (:layout-padding shape)}
                         {attr (:value resolved)})
            edited     (-> initial (cg/step [:style 0 property 1 1]) cg/settle-state)
            after      (:situation edited)
            file       (tm/file after)
            path       [:data :pages-index (:id (thf/current-page file)) :objects id]
            invariant  (fn [file]
                         (try (oracle/check (tm/with-file after file) (:model edited)) nil
                              (catch #?(:clj Exception :cljs js/Error) error
                                (:invariant (ex-data error)))))
            main-index (first (keep (fn [index]
                                      (when (= (:shape-ref shape)
                                               (get-in (cg/resolve-op situation {} [:style index property 0 0])
                                                       [:shape :id])) index))
                                    (range (count (cg/tree situation)))))
            updated    (-> edited (cg/step [:style main-index property 1 0]) cg/settle-state
                           (cg/step [:style main-index property 0 0]) cg/settle-state)
            value      (:value (cg/resolve-op situation {} [:style main-index property 0 0]))
            copies     (filter #(= (:shape-ref shape) (get-in % [:shape :shape-ref])) (cg/tree situation))]
        (t/is (= expected (get-in edited [:model id group])))
        (t/is (= #{group} (:touched (tm/shape-by-id after id))))
        (t/is (= (select-keys shape [:layout-gap :layout-padding])
                 (select-keys (tm/shape-by-id after id) [:layout-gap :layout-padding])))
        (t/is (= :I9 (invariant (assoc-in file (conj path attr) (get shape attr)))))
        (t/is (= :I3 (invariant (update-in file (conj path :touched) disj group))))
        (t/is (some? main-index))
        (t/is (= 2 (count copies)))
        (doseq [{copy :shape} copies]
          (let [actual (tm/shape-by-id (:situation updated) (:id copy))]
            (t/is (= (if (= id (:id copy)) (:value resolved) value) (get actual attr)))
            (t/is (= (if (= id (:id copy)) #{group} #{}) (set (:touched actual))))))
        (t/is (= expected (get-in updated [:model id group])))))))

(t/deftest ^:generative layout-container-histories-survive-component-operations
  (doseq [[property _ _ layouts] layout-container-cases
          layout (sort layouts)]
    (let [result (cg/run {:world [1 0 {:layout layout :layout-children true}]
                          :ops [[:style 0 property 1 1] [:style 0 property 1 0]
                                [:style 0 property 0 0] [:undo] [:redo] [:update-main 0]
                                [:style 0 property 0 1] [:reset 0]
                                [:style 0 property 0 1] [:detach 0] [:undo] [:redo]]})]
      (doseq [kind [:style :update-main :reset :detach]]
        (t/is (pos? (get-in result [:coverage :random kind :changed] 0))
              (str kind " changes " property " in " layout))))))

(t/deftest ^:generative adding-a-flex-child-before-making-a-copy-child-absolute-stays-settled
  (t/is (map? (cg/run {:world [1 0 {:layout :flex :layout-children true}]
                       :ops [[:add-child 0] [:style 2 35 1 1]]}))))

(t/deftest full-settlement-comparison-still-rejects-absolute-child-drift
  (let [initial      (-> (cg/initial-state [1 0 {:layout :flex :layout-children true}])
                         (cg/step [:add-child 0]) cg/settle-state)
        id           (get-in (cg/resolve-op (:situation initial) {} [:style 2 35 1 1]) [:shape :id])
        edited       (cg/step initial [:style 2 35 1 1])
        settled      (assoc edited :situation (r/settle (:situation edited)) :checkpoint nil)
        settle       r/settle
        corrupt-full (fn [situation component-ids]
                       (let [result (settle situation component-ids)
                             file   (tm/file result)
                             path   [:data :pages-index (:id (thf/current-page file)) :objects id]]
                         (tm/with-file result (update-in file path gsh/move (gpt/point 0.25 0)))))
        invariant    (with-redefs [r/settle (fn
                                              ([situation] (settle situation (r/pending-components situation)))
                                              ([situation ids] (corrupt-full situation ids)))]
                       (try (cg/settle-state settled) nil
                            (catch #?(:clj Exception :cljs js/Error) error
                              (:invariant (ex-data error)))))]
    (t/is (= :I6 invariant))))

(t/deftest layout-item-overrides-retain-values-and-companions
  (doseq [[property attr group layouts] layout-item-cases
          layout (sort layouts)]
    (t/testing (str attr " in " layout)
      (let [initial    (cg/initial-state [1 0 {:layout layout :layout-children true :layout-item-margins true}])
            situation  (:situation initial)
            authored   (if (= property 27) 0 1)
            other      (if (= property 27) 1 0)
            resolved   (cg/resolve-op situation {} [:style 0 property authored 1])
            shape      (:shape resolved)
            id         (:id shape)
            expected   (if (= property 27)
                         {:layout-item-margin-type :simple :layout-item-margin {:m1 2 :m2 4 :m3 6 :m4 8}}
                         {attr (:value resolved)})
            edited     (-> initial (cg/step [:style 0 property authored 1]) cg/settle-state)
            after      (:situation edited)
            file       (tm/file after)
            path       [:data :pages-index (:id (thf/current-page file)) :objects id]
            invariant  (fn [file]
                         (try (oracle/check (tm/with-file after file) (:model edited)) nil
                              (catch #?(:clj Exception :cljs js/Error) error
                                (:invariant (ex-data error)))))
            reverted   (cond-> (if (contains? shape attr)
                                 (assoc-in file (conj path attr) (get shape attr))
                                 (update-in file path dissoc attr))
                         (and (= property 35) (= layout :grid))
                         (assoc-in (conj (pop path) (:parent-id shape) :layout-grid-cells)
                                   (:layout-grid-cells (tm/shape-by-id situation (:parent-id shape)))))
            main-index (first (keep (fn [index]
                                      (when (= (:shape-ref shape)
                                               (get-in (cg/resolve-op situation {} [:style index property other 0])
                                                       [:shape :id])) index))
                                    (range (count (cg/tree situation)))))
            updated    (-> edited (cg/step [:style main-index property authored 0]) cg/settle-state
                           (cg/step [:style main-index property other 0]) cg/settle-state)
            value      (:value (cg/resolve-op situation {} [:style main-index property other 0]))
            copies     (filter #(= (:shape-ref shape) (get-in % [:shape :shape-ref])) (cg/tree situation))
            ;; leaving the layout's flow keeps the copy's place as its own
            groups     (cond-> #{group} (= attr :layout-item-absolute) (conj :geometry-group))]
        (t/is (= expected (get-in edited [:model id group])))
        (t/is (= groups (:touched (tm/shape-by-id after id))))
        (t/is (= (:layout-item-margin shape) (:layout-item-margin (tm/shape-by-id after id))))
        (t/is (= :I9 (invariant reverted)))
        (t/is (= :I3 (invariant (update-in file (conj path :touched) disj group))))
        (t/is (some? main-index))
        (t/is (= 2 (count copies)))
        (doseq [{copy :shape} copies]
          (let [actual (tm/shape-by-id (:situation updated) (:id copy))]
            (t/is (= (if (= id (:id copy)) (:value resolved) value) (get actual attr)))
            (t/is (= (if (= id (:id copy)) groups #{}) (set (:touched actual))))))
        (t/is (= expected (get-in updated [:model id group])))))))

(t/deftest ^:generative hug-sizing-edits-target-layout-boards-and-survive-component-histories
  (doseq [property [29 30] scope [0 1 2]]
    (t/is (nil? (:op (cg/resolve-op (cg/world [1 0 {}]) {} [:style 0 property 2 scope])))
          "hug needs the board's own layout"))
  (doseq [layout [:flex :grid] property [29 30] scope [0 1]
          tail [[] [[:update-main 0]] [[:reset 0]] [[:undo] [:redo]]]]
    (let [program {:world [1 0 {:layout layout :layout-children true :layout-copies true}]
                   :ops (into [[:style 0 property 2 scope]] tail)}
          result  (cg/run program)]
      (t/is (= 1 (get-in result [:coverage :random :style :changed])) (pr-str program)))))

(t/deftest ^:generative layout-item-histories-survive-component-operations
  (doseq [[property _ _ layouts] layout-item-cases
          layout (sort layouts)]
    (let [authored (if (= property 27) 0 1)
          other    (if (= property 27) 1 0)
          result   (cg/run {:world [1 0 {:layout layout :layout-children true :layout-item-margins true}]
                            :ops [[:style 0 property authored 1] [:style 0 property authored 0]
                                  [:style 0 property other 0] [:undo] [:redo] [:update-main 0]
                                  [:style 0 property other 1] [:reset 0]
                                  [:style 0 property other 1] [:detach 0] [:undo] [:redo]]})]
      (doseq [kind [:style :update-main :reset :detach]]
        (t/is (pos? (get-in result [:coverage :random kind :changed] 0))
              (str kind " changes " property " in " layout))))))

(t/deftest ^:generative text-style-edits-cover-every-style-unit
  (doseq [[unit group] (map-indexed vector
                                    [:text-content-family :text-content-weight :text-content-size
                                     :text-content-line-height :text-content-spacing :text-content-decoration
                                     :text-content-case :text-content-fills :text-content-typography
                                     :text-content-align :text-content-direction :text-content-valign])]
    (let [result (cg/run {:world [2 1 {:text true :text-styles true}]
                          :ops [[:text-style 1 unit 1] [:sync] [:undo] [:redo]]})
          id (thi/id :copy-child)]
      (t/is (= 1 (get-in result [:coverage :random :text-style :changed])) (str group))
      (t/is (contains? (get (:model result) id) group) (str group)))))

(t/deftest text-style-intent-rejects-a-dropped-main-commit
  (doseq [unit (range 12)]
    (let [initial (cg/initial-state [2 1 {:text true :text-styles true}])]
      (t/is (= {:invariant :I9 :phase :requested-text}
               (try (with-redefs [r/step (fn [situation _] situation)]
                      (cg/step initial [:text-style 0 unit 1]))
                    nil
                    (catch #?(:clj Exception :cljs js/Error) error
                      (select-keys (ex-data error) [:invariant :phase]))))
            (str "text unit " unit)))))

(t/deftest ^:generative library-dependencies-wait-for-each-consumers-acceptance
  (let [initial (cg/initial-state [2 0 {:library true :stale-libraries true :library-dependency true}])
        situation (:situation initial)
        files (tm/aux-files situation)
        source-id (some (fn [[id file]] (when (= "random-library" (:name file)) id)) files)
        dependent-id (some (fn [[id file]] (when (= "dependent-library" (:name file)) id)) files)
        source-shape (some #(when (and (= :rect (get-in % [:shape :type]))
                                       (nil? (get-in % [:shape :shape-ref]))) (:shape %))
                           (cg/tree (tm/with-file situation (get files source-id))))
        source-index (some #(when (= (:id source-shape)
                                     (:id (:shape (cg/resolve-op situation {} [:library-edit % 0 1])))) %) (range 20))
        dependent-child (some #(when (= (:id source-shape) (get-in % [:shape :shape-ref])) (:shape %))
                              (cg/tree (tm/with-file situation (get files dependent-id))))
        copy-id (some #(when (= (:id dependent-child) (get-in % [:shape :shape-ref]))
                         (get-in % [:shape :id])) (cg/tree situation))
        edited (-> initial (cg/step [:library-edit source-index 0 1]) cg/settle-state)
        dependent-accepted (-> edited (cg/step [:library-accept 0]) cg/settle-state)
        accepted (-> dependent-accepted (cg/step [:library-sync 0]) cg/settle-state)
        fill #(get-in (tm/shape-by-id (:situation %) copy-id) [:fills 0 :fill-color])]
    (t/is (some? dependent-child))
    (t/is (some? copy-id))
    (t/is (= setup/labeled-fill (fill edited)))
    (t/is (= setup/labeled-fill (fill dependent-accepted)))
    (t/is (= "#ff0000" (fill accepted)))
    (t/is (map? (cg/run {:world [2 0 {:library true :stale-libraries true :library-dependency true}]
                         :ops [[:library-edit source-index 0 1] [:library-accept 0] [:library-sync 0]
                               [:library-undo 0] [:library-redo 0] [:undo] [:redo]]})))))

(t/deftest ^:generative a-local-cascade-keeps-an-unaccepted-swaps-library-inputs
  (let [program {:world [2 1 {:library true :stale-libraries true :library-dependency true}]
                 :ops [[:swap 1] [:swap 18] [:library-add-child 16] [:edit 0 1 1 :copy-head]]}
        result (cg/run program)
        situation (:situation result)
        head-at #(some (fn [{:keys [path shape]}] (when (= [2 0] path) shape)) (cg/tree %))
        head (head-at situation)
        owner (:component-file head)
        main-id (get-in (cf/all-files situation) [owner :data :components (:component-id head) :main-instance-id])
        main #(tm/shape-by-id (tm/with-file situation (get % owner)) main-id)
        advanced (cf/remember-subtree situation (:id (tm/file situation)) (:id head) (cf/all-files situation))]
    (t/is (= 1 (count (:shapes head))))
    (t/is (= 1 (count (:shapes (main (cf/reference-libraries situation head))))))
    (t/is (= 2 (count (:shapes (main (cf/all-files situation))))))
    (t/is (= :I4 (try (oracle/check advanced (:model result)) nil
                      (catch #?(:clj Exception :cljs js/Error) error (:invariant (ex-data error))))))
    (let [accepted (cg/run (update program :ops conj [:library-sync 1]))]
      (t/is (= 2 (count (:shapes (head-at (:situation accepted)))))))))

(t/deftest ^:generative geometry-edits-cover-mains-copy-children-and-nested-copies
  (doseq [action (range 6) scope (range 5)]
    (let [result (cg/run {:world [2 2]
                          :ops [[:transform 0 action 3 scope] [:sync] [:undo] [:redo]]})]
      (t/is (= 1 (get-in result [:coverage :random :transform :changed] 0))
            (str "geometry action " action ", scope " scope)))))

(t/deftest ^:generative hiding-a-grid-main-child-then-moving-its-main-stays-synced
  (t/is (map? (cg/run {:world [2 1 {:text true :text-styles true :layout :grid}]
                       :ops [[:style 3 1 3 0] [:transform 0 0 0 0]]}))))

(t/deftest ^:generative showing-a-hidden-grid-main-child-assigns-it-a-cell-again
  (let [result (cg/run {:world [2 1 {:text true :text-styles true :layout :grid}]
                        :ops [[:style 3 1 1 0] [:style 3 1 0 0]]})
        situation (:situation result)
        shape (:shape (cg/resolve-op situation (:model result) [:style 3 1 0 0]))
        parent (tm/shape-by-id situation (:parent-id shape))]
    (t/is (false? (:hidden shape)))
    (t/is (some #(some #{(:id shape)} (:shapes %)) (vals (:layout-grid-cells parent))))))

(t/deftest ^:generative hiding-a-grid-copy-child-keeps-derived-cells-consistent
  (t/is (map? (cg/run {:world [2 1 {:text true :text-styles true :layout :grid}]
                       :ops [[:style 6 1 3 0] [:transform 0 0 0 0]
                             [:undo] [:redo]]}))))

(t/deftest ^:generative applying-a-typography-after-a-swap-is-already-fully-synced
  (t/is (map? (cg/run {:world [2 0 {:library true :variants true :rich-variants true
                                    :text true :text-styles true :layout nil :layout-copies true}]
                       :ops [[:swap 2] [:text-style 4 8 1] [:add-child 0] [:undo] [:undo] [:undo] [:redo] [:redo] [:redo]]}))))

(t/deftest ^:generative detaching-after-a-nested-switch-keeps-placement-stable-through-sync
  (t/is (map? (cg/run {:world [2 2 {:library true :variants true :rich-variants true
                                    :text true :text-styles true :layout :flex :layout-copies true}]
                       :ops [[:nest 7 0 0 0] [:switch 3 0 0 0] [:style 3 7 1] [:detach 6 0 0 0]
                             [:undo] [:undo] [:undo] [:undo] [:redo] [:redo] [:redo] [:redo]]}))))

(t/deftest ^:generative applying-typography-to-a-main-drops-a-mixed-copys-link-without-an-override
  (t/is (map? (cg/run {:world [2 0 {:library true :variants true :rich-variants true
                                    :text true :text-styles true :layout nil :layout-copies true}]
                       :ops [[:swap 0 0 0 0] [:text 23 3 1 0] [:text-style 22 8 1]
                             [:undo] [:undo] [:undo] [:redo] [:redo] [:redo]]}))))

(t/deftest typography-reference-oracle-rejects-wrong-retention-and-missing-inheritance
  (doseq [mixed? [true false]]
    (let [state     (cond-> (cg/initial-state [2 0 {:text true :text-styles true}])
                      mixed? (cg/step [:text 1 1 1]))
          state     (-> state (cg/step [:text-style 0 8 1]) (update :situation r/settle))
          situation (:situation state)
          file      (tm/file situation)
          page      (thf/current-page file)
          copy      (ths/get-shape file :copy-child)
          content   (-> (thtx/view (:content copy))
                        (thtx/restyle :typography (when mixed? :generated-typography))
                        thtx/content)
          corrupted (tm/with-file situation
                      (assoc-in file [:data :pages-index (:id page) :objects (:id copy) :content] content))]
      (t/is (nil? (oracle/check situation (:model state))))
      (t/is (= :I4 (try (oracle/check corrupted (:model state)) nil
                        (catch #?(:clj Exception :cljs js/Error) error (:invariant (ex-data error)))))
            (if mixed? "mixed styles must lose the reference" "fully inherited styles must keep the reference")))))

(t/deftest ^:generative detaching-a-rotated-switched-copy-keeps-nested-placement-stable
  (doseq [angle (range 4)]
    (t/is (map? (cg/run {:world [2 0 {:library true :variants true :rich-variants true
                                      :text true :text-styles true :layout nil :layout-copies true}]
                         :ops [[:duplicate 1 0 0 0] [:duplicate 1 0 0 0] [:switch 3 0 0 0]
                               [:rotate 5 0 0 angle] [:detach 5 0 0 0]
                               [:undo] [:undo] [:undo] [:undo] [:undo]
                               [:redo] [:redo] [:redo] [:redo] [:redo]]})))))

(t/deftest detaching-settles-new-placement-without-pulling-stale-content
  (let [state     (-> (reduce cg/step
                              (cg/initial-state [2 0 {:library true :variants true :rich-variants true
                                                      :text true :text-styles true :layout nil :layout-copies true}])
                              [[:duplicate 1 0 0 0] [:duplicate 1 0 0 0] [:switch 3 0 0 0] [:rotate 5]])
                      cg/settle-state)
        situation (:situation state)
        copy      (:shape (first (filter #(= [:file 0 :page 0 5 0] (:path %)) (cg/forest situation))))
        near      (tm/shape-by-id situation (:shape-ref copy))
        source-id (:shape-ref near)
        stale     (tm/with-file situation (ths/update-shape-by-id (tm/file situation) source-id :opacity 0.25))
        detached  (r/step stale (:op (cg/resolve-op stale (:model state) [:detach 5])))
        head      (tm/shape-by-id detached (:id copy))
        swapped   (tm/shape-by-id detached (first (:shapes head)))]
    (t/is (= 0.25 (:opacity (tm/shape-by-id detached source-id))))
    (t/is (= (:opacity copy) (:opacity head)) "detach must not accept the main's new content")
    (t/is (= #{:swap-group} (:touched swapped)) "the placement correction stays inherited")))

(t/deftest applying-an-inherited-typography-authors-even-equal-units
  (let [state (-> (cg/initial-state [2 0 {:text true :text-styles true}])
                  (cg/step [:text-style 0 8 1]) cg/settle-state)
        before (tm/shape-by-id (:situation state) (thi/id :copy-child))
        result (-> state (cg/step [:text-style 1 8 1]) cg/settle-state)
        after (tm/shape-by-id (:situation result) (thi/id :copy-child))
        groups #{:content-group :text-content-typography :text-content-family
                 :text-content-weight :text-content-size :text-content-line-height
                 :text-content-spacing :text-content-case}]
    (t/is (= (thtx/view (:content before)) (thtx/view (:content after))))
    (t/is (empty? (:touched before)))
    (t/is (= groups (:touched after)))
    (t/is (= groups (set (keys (get (:model result) (:id after))))))
    (let [undone (-> result (cg/step [:undo]) cg/settle-state)]
      (t/is (= (oracle/snapshot (:situation state)) (oracle/snapshot (:situation undone)))))
    (t/is (= 2 (get-in result [:coverage :random :text-style :changed] 0))
          "both the main's value edit and the copy's authorship count as mutations")))

(t/deftest ^:generative deleted-variant-content-keeps-its-size-when-the-position-resizes
  (t/is (map? (cg/run {:world [2 2 {:variants true :variant-diff false}]
                       :ops [[:switch 1] [:delete 0] [:restore 0] [:delete 1]
                             [:resize 0] [:undo] [:redo]]}))))

(defn- translate-result
  [situation id]
  (let [file (tm/file situation)
        page (thf/current-page file)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page)) [id]
                                            #(gsh/move % (gpt/point 5 0)) (:objects page)
                                            {:ignore-touched true})]
    (tm/with-file situation (thf/apply-changes file changes))))

(t/deftest geometry-expectations-do-not-read-the-primary-result
  (doseq [tuple [[:resize 0 0 1] [:rotate 0 0 1] [:transform 0 0 1 0]]]
    (let [initial (cg/initial-state [2 1])
          original r/step
          invariant (try
                      (with-redefs [r/step (fn [situation op]
                                             (let [result (original situation op)]
                                               (if (:target op)
                                                 (translate-result result (tm/target-shape-id situation (:target op)))
                                                 result)))]
                        (cg/step initial tuple))
                      nil
                      (catch #?(:clj Exception :cljs js/Error) error
                        (select-keys (ex-data error) [:invariant :phase])))]
      (t/is (= {:invariant :I9 :phase :requested-geometry} invariant)))))

(t/deftest authored-child-position-follows-its-parent-and-rejects-drift
  (let [initial (cg/initial-state [2 1])
        id (get-in (cg/resolve-op (:situation initial) {} [:transform 0 0 1 2]) [:shape :id])
        authored (-> initial (cg/step [:transform 0 0 1 2]) cg/settle-state)
        moved (-> authored (cg/step [:transform 0 0 1 4]) cg/settle-state)
        broken (translate-result (:situation moved) id)]
    (t/is (nil? (oracle/check (:situation moved) (:model moved))))
    (t/is (= :I9 (try (oracle/check broken (:model moved) false) nil
                      (catch #?(:clj Exception :cljs js/Error) error (:invariant (ex-data error))))))))

(t/deftest ^:generative pushed-authored-child-position-uses-the-main-frame
  (t/is (map? (cg/run {:world [2 2 {:variants true :variant-diff false}]
                       :ops [[:transform 0 0 0 3] [:edit 1 0 1 1] [:update-main 1]]}))))

(t/deftest ^:generative accepting-an-upstream-library-after-its-dependent-was-refreshed
  (t/is (map? (cg/run {:world [2 0 {:library true :stale-libraries true :library-dependency true}]
                       :ops [[:library-edit 3 0 1] [:library-accept 0] [:library-sync 1]]}))))

(t/deftest ^:generative detached-inherited-child-position-uses-the-copy-parent-frame
  (t/is (map? (cg/run {:world [3 2 {:text true :layout nil}]
                       :ops [[:transform 1 0 0 2] [:nest 3] [:detach 2]]}))))

(t/deftest ^:generative reflecting-a-rotated-copy-settles-descendant-flips
  (t/is (map? (cg/run {:world [2 1 {:text true :layout :grid}]
                       :ops [[:rotate 1] [:transform 2 16 0 9]]}))))

(t/deftest ^:generative reflecting-a-plain-copy-child-settles-descendant-flips
  ;; the main detaches its nested copy, so the copy's nested head is a plain
  ;; copy child; reflecting it leaves its turned child as a full sync does
  (t/is (map? (cg/run {:world [3 1 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:transform 3 9 1 7] [:remove-child 0 0 0 0] [:detach 4 0 0 0]
                             [:transform 0 4 0 7]]}))))

(t/deftest ^:generative swapping-after-a-resized-variant-keeps-child-placement
  (t/is (map? (cg/run {:world [2 2 {:variants true :variant-diff false :rich-variants true
                                    :text true :layout nil :layout-copies true}]
                       :ops [[:resize 0] [:switch 0] [:swap 0]]}))))

(t/deftest ^:generative switching-after-a-main-move-and-child-removal-stays-settled
  (t/is (map? (cg/run {:world [2 0 {:library true :variants true :rich-variants true :text true
                                    :layout :flex :layout-copies true}]
                       :ops [[:delete 0] [:restore 0] [:transform 4 0 0 0] [:remove-child 8]
                             [:style 5 7 0 0] [:switch 4] [:rotate 0 2 0 0]]}))))

(t/deftest ^:generative reflecting-a-rotated-nested-copy-settles-descendant-flips
  (t/is (map? (cg/run {:world [2 1 {:text true :layout :grid}]
                       :ops [[:nest 11] [:rotate 1] [:transform 2 16 0 18]]}))))

(t/deftest ^:generative detach-keeps-an-authored-swap-inside-a-surviving-copy
  (t/is (map? (cg/run {:world [2 2 {:variants true :variant-diff false}]
                       :ops [[:switch 10] [:switch 0] [:detach 2]]}))))

(t/deftest ^:generative reflecting-a-parent-keeps-an-authored-childs-relative-orientation
  (t/is (map? (cg/run {:world [2 1]
                       :ops [[:transform 0 0 1 2] [:rotate 0] [:transform 0 4 0 4]
                             [:undo] [:redo]]}))))

(t/deftest variant-worlds-contain-distinct-structure-size-text-and-properties
  (let [situation (cg/world [2 2 {:variants true :rich-variants true :text true
                                  :layout :grid :layout-copies true}])
        members (:members (n/variant-set situation "random-variants"))
        roots (map #(tm/shape-by-id situation (thi/id (:root-label %))) members)
        components (map #(get-in (tm/file situation) [:data :components (:component-id %)]) members)]
    (t/is (= 4 (count members)))
    (t/is (true? (every? #(= 3 (count (:variant-properties %))) components)))
    (t/is (> (count (set (map (juxt :width :height) roots))) 1))
    (t/is (> (count (set (map (comp count :shapes) roots))) 1))
    (t/is (true? (every? (fn [root] (some #(= :text (:type (tm/shape-by-id situation %))) (:shapes root))) roots)))
    (t/is (boolean (some #(and (:layout (:shape %))
                               (some (fn [id] (:component-id (tm/shape-by-id situation id)))
                                     (:shapes (:shape %)))) (cg/tree situation))))))

(t/deftest nearest-variant-prefers-earlier-properties-and-rejects-a-wrong-choice
  (let [initial (cg/initial-state [2 2 {:variants true :rich-variants true}])
        situation (:situation initial)
        file (tm/file situation)
        members (:members (n/variant-set situation "random-variants"))
        [a b _ d] (map #(get-in file [:data :components (:component-id %)]) members)
        shape {:component-file (:id file) :component-id (:id a)}
        items (cg/candidates situation {} :switch nil)
        index (some (fn [[index entry]]
                      (when (and (= (:id a) (get-in entry [:shape :component-id]))
                                 (= 0 (:variant-pos entry))
                                 (= (:id b) (get-in entry [:destination :shape :component-id]))) index))
                    (map-indexed vector items))]
    (t/is (= (:id b) (:id (variants/nearest file shape 0 "Large"))))
    (t/is (some? index))
    (t/is (= {:invariant :I9 :phase :requested-component}
             (try (with-redefs [clv/find-switch-target (constantly d)]
                    (cg/step initial [:switch index]))
                  nil
                  (catch #?(:clj Exception :cljs js/Error) error
                    (select-keys (ex-data error) [:invariant :phase])))))))

(t/deftest switch-shadow-carries-compatible-text-style-units
  (doseq [[new-size carry?] [[14 true] [22 false]]]
    (let [content #(thtx/content [[["Same text" {:size %}]]])
          root {:type :frame :name "Board" :width 100 :height 100 :rotation 0}
          old-main (assoc root :id :old :shapes [:old-text])
          new-main (assoc root :id :new :shapes [:new-text])
          text {:type :text :name "Caption" :width 70 :height 25 :rotation 0}
          before {:old old-main :old-text (assoc text :id :old-text :parent-id :old :content (content 14))
                  :copy (assoc root :id :copy :shape-ref :old :shapes [:copy-text])
                  :copy-text (assoc text :id :copy-text :shape-ref :old-text :parent-id :copy :content (content 18))}
          after {:new new-main :new-text (assoc text :id :new-text :parent-id :new :content (content new-size))
                 :copy (assoc root :id :copy :shape-ref :new :shapes [:result-text])
                 :result-text (assoc text :id :result-text :shape-ref :new-text :parent-id :copy :content (content new-size))}
          model {:copy-text {:content-group {} :text-content-size {:content (content 18)}}}
          result (shadow/swap model before after :copy :old :new true)
          expected (get-in result [:result-text :text-content-size])]
      (t/is (= carry? (some? expected)))
      (when carry?
        (t/is (= {} (get-in result [:result-text :content-group])))
        (t/is (false? (shadow/same-value? (:result-text after) :text-content-size expected)))))))

(t/deftest switch-shadow-keeps-a-typography-only-with-its-style-ownership
  (thi/new-id! :file1)
  (thi/new-id! :heading)
  (doseq [[new-size keep-reference?] [[14 true] [22 false]]]
    (let [content #(thtx/content [[["Same text" {:size %}]]])
          applied (thtx/content
                   (thtx/apply-typography [[["Same text"]]] :heading
                                          {:family "Roboto" :weight 700 :italic true :size 22
                                           :line-height 1.6 :spacing 2 :case "uppercase"}))
          root {:type :frame :name "Board" :width 100 :height 100 :rotation 0}
          text {:type :text :name "Caption" :width 70 :height 25 :rotation 0}
          before {:old (assoc root :id :old :shapes [:old-text])
                  :old-text (assoc text :id :old-text :parent-id :old :content (content 14))
                  :copy (assoc root :id :copy :shape-ref :old :shapes [:copy-text])
                  :copy-text (assoc text :id :copy-text :shape-ref :old-text :parent-id :copy :content applied)}
          after {:new (assoc root :id :new :shapes [:new-text])
                 :new-text (assoc text :id :new-text :parent-id :new :content (content new-size))
                 :copy (assoc root :id :copy :shape-ref :new :shapes [:result-text])
                 ;; A corrupt result must not supply the model's expected values.
                 :result-text (assoc text :id :result-text :shape-ref :new-text :parent-id :copy
                                     :content (content 99))}
          groups #{:content-group :text-content-typography :text-content-family
                   :text-content-weight :text-content-size :text-content-line-height
                   :text-content-spacing :text-content-case}
          model {:copy-text (zipmap groups (repeat {:content applied}))}
          predicted (get (shadow/swap model before after :copy :old :new true) :result-text)
          expected-groups (cond-> groups
                            (not keep-reference?) (disj :text-content-size :text-content-typography))]
      (t/is (= expected-groups (set (keys predicted))))
      (t/is (false? (shadow/same-value? (:result-text after) :text-content-family
                                        (:text-content-family predicted))))
      (when keep-reference?
        (t/is (false? (shadow/same-value? (:result-text after) :text-content-typography
                                          (:text-content-typography predicted))))))))

(t/deftest ^:generative typography-ownership-stays-consistent-when-a-variant-changes-size
  (t/is (map? (cg/run {:world [2 0 {:library true :variants true :rich-variants true
                                    :text true :text-styles true :layout nil :layout-copies true}]
                       :ops [[:text-style 4 8 1] [:switch 1 0 0 0]
                             [:undo] [:undo] [:redo] [:redo]]}))))

(t/deftest accepting-a-library-does-not-record-equal-numeric-geometry
  (let [before (-> (cg/initial-state [2 1 {:library true :variants true}])
                   (cg/step [:resize 10 2 2 10]) cg/settle-state)
        after (-> before (cg/step [:library-sync 3 1 2 8]) cg/settle-state)]
    (t/is (= (r/undo-depth (:situation before)) (r/undo-depth (:situation after))))
    (t/is (= (oracle/snapshot (:situation before)) (oracle/snapshot (:situation after))))))

(t/deftest source-library-edits-wait-for-explicit-consumer-acceptance
  (let [initial (cg/initial-state [2 1 {:library true :stale-libraries true}])
        situation (:situation initial)
        library (first (vals (tm/aux-files situation)))
        source (:shape (first (filter #(and (= :rect (get-in % [:shape :type]))
                                            (nil? (get-in % [:shape :shape-ref])))
                                      (cg/tree (tm/with-file situation library)))))
        copies (filter #(= (:id source) (get-in % [:shape :shape-ref])) (cg/tree situation))
        copy-id (get-in (first copies) [:shape :id])
        edited (-> initial (cg/step [:library-edit 0 0 1]) cg/settle-state)
        source-after (get-in (cf/all-files (:situation edited))
                             [(:id library) :data :pages-index (first (get-in library [:data :pages]))
                              :objects (:id source)])
        accepted (-> edited (cg/step [:library-sync]) cg/settle-state)
        undone (-> accepted (cg/step [:undo]) cg/settle-state)
        redone (-> undone (cg/step [:redo]) cg/settle-state)
        fill #(get-in (tm/shape-by-id (:situation %) copy-id) [:fills 0 :fill-color])]
    (t/is (seq copies))
    (t/is (= "#ff0000" (get-in source-after [:fills 0 :fill-color])))
    (t/is (= (get (oracle/snapshot situation) (:id (tm/file situation)))
             (get (oracle/snapshot (:situation edited)) (:id (tm/file situation)))))
    (t/is (= setup/labeled-fill (fill edited)))
    (t/is (= "#ff0000" (fill accepted)))
    (t/is (= setup/labeled-fill (fill undone)))
    (t/is (= "#ff0000" (fill redone)))
    (t/is (= 1 (get-in accepted [:coverage :random :library-sync :changed])))))

(t/deftest independent-source-edits-and-acceptance-have-cross-file-inverses
  (let [result (cg/run {:world [2 1 {:library true :stale-libraries true}]
                        :ops [[:library-edit 0 0 1] [:library-undo] [:library-redo]
                              [:library-sync] [:undo] [:redo]]})]
    (t/is (= 1 (get-in result [:coverage :random :library-edit :changed])))
    (t/is (= 1 (get-in result [:coverage :random :library-sync :changed])))
    (t/is (= 1 (count (tm/aux-files (:situation result)))))))

(t/deftest ^:generative stale-copy-edits-survive-acceptance-and-reset-uses-the-loaded-main
  (let [spec [2 1 {:library true :stale-libraries true}]
        initial (cg/initial-state spec)
        situation (:situation initial)
        library-id (first (keys (tm/aux-files situation)))
        candidates (cg/candidates situation {} :edit 2)
        [index entry] (first (keep-indexed (fn [index entry]
                                             (when (= :rect (get-in entry [:shape :type])) [index entry]))
                                           candidates))
        id (get-in entry [:shape :id])
        parent (get-in entry [:shape :parent-id])
        reset-index (first (keep-indexed #(when (= parent (get-in %2 [:shape :id])) %1)
                                         (cg/candidates situation {} :reset nil)))
        edited (-> initial (cg/step [:library-edit 0 0 1])
                   (cg/step [:edit index 0 2 2]) cg/settle-state)
        accepted (-> edited (cg/step [:library-sync]) cg/settle-state)
        reset (-> edited (cg/step [:reset reset-index]) cg/settle-state)
        reset-accepted (-> reset (cg/step [:library-sync]) cg/settle-state)
        fill #(get-in (tm/shape-by-id (:situation %) id) [:fills 0 :fill-color])]
    (t/is (some? library-id))
    (t/is (some? reset-index))
    (t/is (= "#00ff00" (fill accepted)))
    (t/is (= #{:fill-group} (set (:touched (tm/shape-by-id (:situation accepted) id)))))
    (t/is (= "#ff0000" (fill reset)))
    (t/is (= "#ff0000" (fill reset-accepted)))
    (t/is (map? (cg/run {:world spec
                         :ops [[:library-edit 0 0 1] [:edit index 0 2 2]
                               [:reset reset-index] [:library-sync] [:undo] [:redo]]})))))

(t/deftest selective-pull-journals-reference-inputs-for-an-unchanged-head
  (let [initial   (cg/initial-state [0 0 {:library true :library-depth 0 :stale-libraries true}])
        situation (:situation initial)
        target    (get-in (cg/resolve-op situation {} [:reset 0]) [:shape :id])
        head      (tm/shape-by-id situation target)
        owner     (:component-file head)
        sibling   (first (for [{:keys [shape]} (cg/tree situation)
                               :when (and (= (:shape-ref head) (:shape-ref shape)) (not= target (:id shape)))]
                           (:id shape)))
        original  (:data (get (cf/all-files situation) owner))
        edited    (-> initial (cg/step [:library-edit 0 0 1]) cg/settle-state)
        loaded    (:data (get (cf/all-files (:situation edited)) owner))
        pulled    (-> edited (cg/step [:reset 0]) cg/settle-state)
        undone    (-> pulled (cg/step [:undo]) cg/settle-state)
        redone    (-> undone (cg/step [:redo]) cg/settle-state)
        reference (fn [state id]
                    (:data (get (cf/reference-libraries (:situation state)
                                                        (tm/shape-by-id (:situation state) id)) owner)))]
    (t/is (some? sibling))
    (t/is (= (tm/shape-by-id (:situation edited) target) (tm/shape-by-id (:situation pulled) target)))
    (t/is (not= (oracle/snapshot (:situation edited)) (oracle/snapshot (:situation pulled))))
    (t/is (= loaded (reference pulled target)))
    (t/is (= original (reference pulled sibling)))
    (t/is (= (oracle/snapshot (:situation edited)) (oracle/snapshot (:situation undone))))
    (t/is (= original (reference undone target)))
    (t/is (= loaded (:data (get (cf/all-files (:situation undone)) owner))))
    (t/is (= (oracle/snapshot (:situation pulled)) (oracle/snapshot (:situation redone))))
    (t/is (= loaded (reference redone target)))
    (t/is (= original (reference redone sibling)))))

(t/deftest library-acceptance-journals-unchanged-heads-in-each-copy
  (doseq [depth [0 1]]
    (let [initial   (cg/initial-state [0 0 {:library true :library-depth depth :stale-libraries true}])
          situation (:situation initial)
          head      (:shape (cg/resolve-op situation {} [:reset 0]))
          owner     (:component-file head)
          ids       (vec (for [{:keys [shape]} (cg/tree situation)
                               :when (= (:shape-ref head) (:shape-ref shape))]
                           (:id shape)))
          original  (:data (get (cf/all-files situation) owner))
          edited    (-> initial (cg/step [:library-edit 0 0 1]) cg/settle-state)
          loaded    (:data (get (cf/all-files (:situation edited)) owner))
          accepted  (-> edited (cg/step [:library-sync]) cg/settle-state)
          undone    (-> accepted (cg/step [:undo]) cg/settle-state)
          redone    (-> undone (cg/step [:redo]) cg/settle-state)
          reference (fn [state id]
                      (:data (get (cf/reference-libraries (:situation state)
                                                          (tm/shape-by-id (:situation state) id)) owner)))]
      (t/is (= 2 (count ids)))
      (doseq [id ids]
        (t/is (= (tm/shape-by-id (:situation edited) id) (tm/shape-by-id (:situation accepted) id)))
        (t/is (= loaded (reference accepted id)))
        (t/is (= original (reference undone id)))
        (t/is (= loaded (reference redone id))))
      (t/is (not= (oracle/snapshot (:situation edited)) (oracle/snapshot (:situation accepted))))
      (t/is (= (oracle/snapshot (:situation edited)) (oracle/snapshot (:situation undone))))
      (t/is (= (oracle/snapshot (:situation accepted)) (oracle/snapshot (:situation redone))))
      (t/is (= loaded (:data (get (cf/all-files (:situation undone)) owner)))))))

(t/deftest stale-copy-can-swap-before-accepting-the-library-update
  (let [spec [2 1 {:library true :stale-libraries true}]
        initial (cg/initial-state spec)
        situation (:situation initial)
        library-id (first (keys (tm/aux-files situation)))
        index (first (keep-indexed #(when (= library-id (get-in %2 [:shape :component-file])) %1)
                                   (cg/candidates situation {} :swap nil)))
        result (cg/run {:world spec
                        :ops [[:library-edit 0 0 1] [:swap index]
                              [:library-sync] [:undo] [:redo]]})]
    (t/is (some? index))
    (t/is (= 1 (get-in result [:coverage :random :swap :changed])))
    (t/is (= 1 (get-in result [:coverage :random :library-sync :changed])))))

(t/deftest ^:generative update-main-does-not-nest-a-component-inside-itself
  ;; A swap in a variant's main reaches a slot switched to that variant inside
  ;; a copy of the swap's new component, so the copy holds its own component.
  (let [program {:world [2 2 {:variants true :rich-variants true :text true :text-styles true
                              :library true :layout :flex :layout-copies true}]
                 :ops [[:nest 9 0 0 0] [:switch 9 0 0 0] [:nest 2 0 0 0] [:delete 0 0 0 0]
                       [:swap 10 0 0 0] [:edit 3 0 1 1] [:update-main 3]]}
        before (:situation (cg/settle-state (reduce cg/step (cg/initial-state (:world program))
                                                    (butlast (:ops program)))))
        objects (:objects (thf/current-page (tm/file before)))
        nests-itself? (fn [shape]
                        (some #(= (:component-id shape) (:component-id %))
                              (cfh/get-children objects (:id shape))))
        copy (some #(when (and (ctk/instance-root? %) (not (ctk/main-instance? %)) (nests-itself? %)) %)
                   (vals objects))
        updated (-> before (r/step (n/update-main (constantly (:id copy)))) r/settle)]
    (t/is (some? copy))
    (t/is (= (oracle/snapshot before) (oracle/snapshot updated)))
    (t/is (map? (cg/run program)))))

(t/deftest pushing-a-local-override-does-not-accept-unrelated-source-edits
  (let [spec [2 1 {:library true :stale-libraries true :library-variants true}]
        initial (cg/initial-state spec)
        situation (:situation initial)
        {:keys [shape library-id]} (cg/resolve-op situation {} [:library-edit 1 0 1])
        copy-id (some #(when (= (:id shape) (get-in % [:shape :shape-ref]))
                         (get-in % [:shape :id])) (cg/tree situation))
        pushed (-> initial (cg/step [:library-edit 1 0 1])
                   (cg/step [:edit 0 1 1 2]) (cg/step [:update-main 0]) cg/settle-state)
        after (:situation pushed)
        source (tm/with-file after (get (tm/aux-files after) library-id))
        reference (get (cf/reference-libraries after (:id (tm/file after)) copy-id) library-id)]
    (t/is (some? copy-id))
    (t/is (= setup/labeled-fill (get-in (tm/shape-by-id after copy-id) [:fills 0 :fill-color])))
    (t/is (= setup/labeled-fill
             (get-in (tm/shape-by-id (tm/with-file after reference) (:id shape)) [:fills 0 :fill-color])))
    (t/is (= "#ff0000" (get-in (tm/shape-by-id source (:id shape)) [:fills 0 :fill-color])))
    (t/is (= 1 (get-in pushed [:coverage :random :update-main :changed])))))

(t/deftest ^:generative source-history-does-not-undo-consumer-edits
  (t/is (map? (cg/run {:world [2 1 {:library true :stale-libraries true}]
                       :ops [[:library-edit 0 0 1] [:edit 0 1 1 2]
                             [:library-sync] [:library-undo] [:library-redo]
                             [:undo] [:undo] [:redo] [:redo]]}))))

(t/deftest ^:generative no-op-acceptance-does-not-rewrite-an-earlier-edits-undo-baseline
  (t/is (map? (cg/run {:world [2 0 {:library true :stale-libraries true}]
                       :ops [[:edit 1 0 2 2] [:library-edit 0 0 1]
                             [:library-sync] [:undo] [:undo] [:redo] [:redo]]}))))

(t/deftest coverage-distinguishes-random-changes-no-ops-and-skips
  (let [result (cg/run {:world [2 0]
                        :ops [[:edit 0 0 1 1] [:edit 0 0 1 1]
                              [:restore 0] [:sync 0]]})]
    (t/is (= {:attempted 2 :eligible 2 :changed 1 :no-op 1}
             (select-keys (get-in result [:coverage :random :edit])
                          [:attempted :eligible :changed :no-op])))
    (t/is (= {:attempted 1 :eligible 0 :skipped 1}
             (select-keys (get-in result [:coverage :random :restore])
                          [:attempted :eligible :skipped])))
    (t/is (= 1 (get-in result [:coverage :random :sync :no-op])))))

(t/deftest setup-does-not-count-as-random-mutation-coverage
  (let [result (cg/run {:world [2 0]
                        :prefix [[:edit 0 0 1 1]]
                        :ops [[:restore 0] [:sync 0]]})]
    (t/is (= 1 (get-in result [:coverage :setup :edit :changed])))
    (t/is (nil? (get-in result [:coverage :random :edit])))
    (t/is (= 1 (get-in result [:coverage :random :restore :skipped])))))

(t/deftest coverage-rejects-vacuous-random-tails-and-underrepresented-kinds
  (doseq [counts [{:attempted 100 :eligible 0 :skipped 100}
                  {:attempted 100 :eligible 100 :no-op 100}]]
    (t/is (seq (cg/coverage-errors {:setup {:edit {:changed 100}}
                                    :random {:edit counts}}
                                   [:edit]))))
  (t/is (seq (cg/coverage-errors {:random {:edit {:attempted 1000 :changed 1000}
                                           :reset {:attempted 1000 :changed 1 :no-op 999}}}
                                 [:edit :reset])))
  (t/is (empty? (cg/coverage-errors {:random {:edit {:attempted 10 :changed 10}
                                              :sync {:attempted 10 :no-op 10}}}
                                    [:edit :sync]))))

(t/deftest oracle-rejects-phantom-and-missing-overrides
  (let [situation (setup/simple-component-with-labeled-copy)
        shape (tm/resolve-shape situation :copy-child)
        changed (-> (tm/file situation)
                    (ths/update-shape :copy-child :opacity 0.4))
        authored (shadow/edit {} shape :opacity 0.4)
        missing (ths/update-shape changed :copy-child :touched nil)]
    (t/is (nil? (oracle/check situation {})))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (oracle/check (tm/with-file situation changed) {})))
    (t/is (nil? (oracle/check (tm/with-file situation changed) authored)))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (oracle/check (tm/with-file situation missing) authored)))))

(t/deftest oracle-rejects-lost-propagation-and-overwritten-values
  (let [situation (setup/simple-component-with-labeled-copy)
        shape (tm/resolve-shape situation :copy-child)
        changed (ths/update-shape (tm/file situation) :copy-child :opacity 0.4)
        authored (shadow/edit {} shape :opacity 0.4)
        stale (ths/update-shape changed :copy-child :touched nil)
        lost (ths/update-shape changed :copy-child :opacity 0.7)]
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (oracle/check (tm/with-file situation stale) {})))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (oracle/check (tm/with-file situation lost) authored)))))

(t/deftest equal-values-do-not-clear-an-authored-group
  (let [result (cg/run {:world [2 0] :ops [[:edit 3 1 1] [:edit 3 1 0]
                                           [:sync 0] [:undo] [:redo]]})]
    (t/is (pos? (get-in result [:executed :edit] 0)))
    (t/is (seq (:trace result)))))

(t/deftest replay-preserves-targets-and-skips
  (let [program {:world [2 1] :ops [[:reset 0] [:edit 3 0 1] [:sync 1]
                                    [:update-main 0] [:detach 0] [:undo] [:redo]]}
        result (cg/run program)]
    (t/is (= (:trace result) (:trace (cg/run program (:trace result)))))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (cg/run program [{:kind :wrong}])))))

(t/deftest transforms-run-without-a-frontend-and-check-their-inverses
  (let [result (cg/run {:world [2 0] :ops [[:edit 0 0 1]
                                           [:resize 0 0 0] [:sync 0] [:rotate 0 0 0]
                                           [:edit 0 0 2] [:undo] [:redo]]})]
    (t/is (= 1 (get-in result [:executed :resize] 0)))
    (t/is (= 1 (get-in result [:executed :rotate] 0)))))

(t/deftest structure-and-text-operations-run-through-production-nodes
  (let [result (cg/run {:world [2 0 {:text true :layout :flex}]
                        :ops [[:edit 0 0 1] [:add-child 0] [:remove-child 0]
                              [:duplicate 0] [:nest 0] [:delete 0] [:restore 0]
                              [:text 0 0 1] [:undo] [:redo]]})]
    (doseq [kind [:add-child :remove-child :duplicate :nest :delete :restore :text]]
      (t/is (pos? (get-in result [:executed kind] 0)) (str kind " did not execute")))))

(t/deftest empty-candidates-are-logged-and-empty-runs-rejected
  (let [result (cg/run {:world [2 0] :ops [[:restore 0] [:edit 0 0 1]]})]
    (t/is (= :skip (get-in result [:trace 0 :status])))
    (t/is (string? (get-in result [:trace 0 :reason]))))
  (t/is (thrown? #?(:clj Exception :cljs js/Error)
                 (cg/run {:world [2 0] :ops [[:restore 0]]}))))

;; programs each random composition test draws: on the JVM enough for every
;; kind to reach its coverage share; in JS a parity check of the same code
(def ^:private coverage-programs #?(:clj 100 :cljs 15))

(defn- coverage-errors
  "The coverage errors of `cg/coverage-errors` on the JVM, whose programs
   are enough to tell them; none in JS, whose fewer programs are not."
  [& args]
  #?(:clj (apply cg/coverage-errors args)
     :cljs (do args [])))

(t/deftest ^:generative random-compositions
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num coverage-programs)
    (println "Component operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage [:edit :reset :update-main :detach :sync :undo :redo]))
          (pr-str (coverage-errors @coverage [:edit :reset :update-main :detach :sync :undo :redo])))))

(t/deftest ^:generative random-structure-compositions
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/structure-program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num coverage-programs)
    (println "Structure operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage cg/structure-kinds))
          (pr-str (coverage-errors @coverage cg/structure-kinds)))))

(t/deftest partial-sync-keeps-independent-components-pending
  (let [situation (cg/world [3 0])
        mains (take 2 (filter #(get-in % [:shape :main-instance]) (cg/tree situation)))
        pending (reduce (fn [s entry]
                          (r/step s (n/change-property
                                     (constantly (get-in entry [:shape :id])) :fills "#ff0000")))
                        situation mains)
        ids (r/pending-components pending)
        partial (r/settle pending [(first (sort-by str ids))])
        settled (r/settle partial)]
    (t/is (= 2 (count ids)))
    (t/is (= 1 (count (r/pending-components partial))))
    (t/is (empty? (r/pending-components settled)))))

(t/deftest swaps-and-variant-switches-run-in-a-three-level-world
  (let [program {:world [2 2 {:variants true}]
                 :ops [[:switch 0] [:swap 0] [:undo] [:redo]
                       [:reset 0] [:switch 1] [:sync 0]]}
        result (cg/run program)]
    (t/is (pos? (get-in result [:executed :swap] 0)))
    (t/is (pos? (get-in result [:executed :switch] 0)))
    (t/is (= (:trace result) (:trace (cg/run program (:trace result)))))))

(t/deftest variant-carry-follows-the-two-mains
  (doseq [differ? [false true]]
    (let [spec [2 2 {:variants true :variant-diff differ?}]
          initial (cg/initial-state spec)
          situation (:situation initial)
          head (:shape (cg/resolve-op situation {} [:switch 0]))
          child (first (:shapes head))
          index (first (keep-indexed #(when (= child (get-in %2 [:shape :id])) %1)
                                     (cg/candidates situation {} :edit 1)))
          result (cg/run {:world spec :ops [[:edit index 0 2 1] [:switch 0] [:sync 0]
                                            [:undo] [:redo]]})
          groups (mapcat keys (vals (:model result)))]
      (t/is (some? index))
      (t/is (= (not differ?) (boolean (some #{:fill-group} groups)))))))

(t/deftest ^:generative random-swap-compositions
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/swap-program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num coverage-programs)
    (println "Swap operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage cg/swap-kinds))
          (pr-str (coverage-errors @coverage cg/swap-kinds)))))

(t/deftest ^:generative generated-variant-set-edits-cover-every-edit
  (let [spec [2 2 {:variants true :rich-variants true}]
        situation (cg/world spec)]
    (doseq [[selector edit] (map vector (range 5) [:add :remove :rename :reorder :set-value])]
      (t/is (= edit (get-in (cg/resolve-op situation {} [:variant-property 0 selector 1 1]) [:trace :edit])))
      (t/is (= 1 (get-in (cg/run {:world spec :ops [[:variant-property 0 selector 1 1] [:switch 0]
                                                    [:undo] [:redo] [:sync 0]]})
                         [:executed :variant-property]))))))

(t/deftest variant-set-edit-intent-keeps-values-and-unique-names
  (let [props [{:name "Size" :value "Small"} {:name "State" :value "Idle"}]
        component {:id :c :variant-properties props}
        added (get-in (variants/property-edit [component] 0 1 1) [:expected :c])
        renamed (get-in (variants/property-edit [component] 2 0 0) [:expected :c])]
    (t/is (variants/properties-match? added (conj props {:name "Size (1)" :value "On"})))
    (t/is (not (variants/properties-match? added (conj props {:name "Size" :value "On"}))))
    (t/is (not (variants/properties-match? added (conj props {:name "Size (1)" :value ""}))))
    (t/is (variants/properties-match? renamed [{:name "State (1)" :value "Small"} {:name "State" :value "Idle"}]))
    (t/is (not (variants/properties-match? renamed props)))
    (t/is (= [{:name "State" :value "Idle"} {:name "Size" :value "Small"}]
             (get-in (variants/property-edit [component] 3 0 2) [:expected :c])))
    (t/is (nil? (variants/property-edit [{:id :c :variant-properties [(first props)]}] 1 0 0)))))

(t/deftest added-variants-join-their-set-with-a-new-value
  (let [result (cg/run {:world [2 2 {:variants true :rich-variants true}]
                        :ops [[:add-variant 0] [:switch 0] [:add-variant 1] [:undo] [:redo] [:sync 0]]})]
    (t/is (= 2 (get-in result [:executed :add-variant])))))

(t/deftest ^:generative adding-a-variant-after-deleting-a-member-takes-a-value-no-member-has
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:add-variant 0] [:switch 0] [:add-variant 0 0 0 0] [:delete 2 0 0 0]
                             [:add-variant 0 0 0 0]]}))))

(t/deftest ^:generative switching-a-copy-text-without-the-mains-typography-keeps-that-override
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:add-variant 0] [:switch 5] [:delete 25 0 0 0] [:text-style 12 8 1]
                             [:text 26 3 0 0] [:add-variant 2] [:switch 0] [:variant-property 0 0 0 0]
                             [:switch 20]]}))))

(t/deftest ^:generative adding-a-variant-to-a-set-of-many-properties-takes-a-new-last-value
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:variant-property 0 0 0 0] [:switch 0] [:variant-property 0 0 0 0] [:switch 0]
                             [:variant-property 0 0 0 0] [:variant-property 0 0 0 0] [:switch 0]
                             [:variant-property 0 0 0 0] [:switch 0] [:variant-property 0 0 0 0] [:switch 0]
                             [:add-variant 0] [:switch 0] [:add-variant 0] [:switch 0]]}))))

(t/deftest ^:generative switching-a-copy-text-that-holds-a-typography-keeps-all-its-styles
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:text-style 13 0 1] [:add-variant 11 0 0 0] [:nest 7 0 0 0]
                             [:variant-property 0 0 0 0] [:switch 4] [:text-style 20 20 1 0]
                             [:add-variant 0] [:switch 0] [:variant-property 0 0 0 0] [:switch 14]
                             [:sync 0 0 0 0]]}))))

(t/deftest ^:generative generated-transforms-and-combines-make-sets-to-switch-in
  (let [spec [2 2 {:variants true :rich-variants true :text true}]]
    (doseq [kind [:make-variant :combine]]
      (let [result (cg/run {:world spec :ops [[kind 0] [:switch 0] [:variant-property 0 0 0 0]
                                              [:undo] [:redo] [:sync 0]]})]
        (t/is (= 1 (get-in result [:executed kind])))))))

(t/deftest ^:generative generated-library-set-edits-reach-the-consumer
  (let [spec [2 1 {:library true :stale-libraries true :library-variants true :library-text true
                   :library-depth 1 :variants true :rich-variants true :text true :text-styles true}]]
    (doseq [ops (concat (for [selector (range 5)] [[:library-variant-property 0 selector 1 1]])
                        [[[:library-add-variant 0]] [[:library-make-variant 0]] [[:library-combine 0]]])]
      (let [result (cg/run {:world spec :ops (into ops [[:library-sync] [:switch 0] [:library-undo]
                                                        [:library-redo] [:library-sync] [:sync 0]])})]
        (t/is (= 1 (get-in result [:executed (ffirst ops)])))))))

(t/deftest ^:generative undoing-a-library-variant-a-consumer-switched-to-keeps-it-deleted
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout nil :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:swap 0 0 0 0] [:library-add-variant 0 0 0 0] [:library-sync] [:switch 0]]}))))

(t/deftest ^:generative moving-a-shape-in-a-restored-library-variant-moves-it-by-the-requested-offset
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout nil :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:library-make-variant 0] [:library-sync] [:switch 0] [:library-delete 1]
                             [:library-sync] [:library-restore 1] [:library-sync] [:library-transform 0 0 4 1]]}))))

(t/deftest ^:generative switching-a-copy-keeps-the-layout-item-overrides-of-its-children
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children true :grid-empty true :layout-copies true :text true}]
                       :ops [[:make-variant 2 0 0 0] [:make-variant 14 0 0 0] [:make-variant 14 0 0 0]
                             [:style 13 27 1] [:make-variant 0] [:switch 18]]}))))

(t/deftest ^:generative making-a-variant-of-a-hidden-main-lays-out-its-board
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:style 0 1 1] [:make-variant 0 0 0 0]]}))))

(t/deftest ^:generative switching-a-copy-to-an-identical-grid-keeps-its-cell-override
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:grid-direction 0 0 0 1] [:grid-cell 0 0 0 1] [:swap 0 0 0 0] [:make-variant 4]
                             [:switch 0]]}))))

(t/deftest ^:generative switching-a-copy-ends-a-swap-its-new-variant-also-holds
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:make-variant 2] [:switch 0] [:variant-property 0 0 0 0] [:switch 4]
                             [:variant-property 0 0 0 0] [:switch 1] [:make-variant 13 0 0 0]
                             [:variant-property 0 0 0 0] [:switch 6]]}))))

(t/deftest ^:generative switching-a-copy-to-an-identical-grid-it-already-shows-adds-no-override
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:grid-cell 1 0 0 0] [:delete 5 0 0 0] [:make-variant 4 0 0 0]
                             [:variant-property 0 0 0 0] [:switch 9]]}))))

(t/deftest ^:generative a-swap-a-switch-ends-shows-its-new-position
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:swap 8 0 0 0] [:resize 0 0 0 0] [:make-variant 7] [:switch 6]
                             [:combine 13 0 0 0] [:variant-property 0 0 0 0] [:switch 13] [:make-variant 0]
                             [:switch 0] [:make-variant 2 0 0 0] [:make-variant 0] [:switch 16]]}))))

(t/deftest ^:generative updating-a-variant-main-from-a-renamed-copy-keeps-the-variant-name
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:duplicate 0 0 0 0] [:edit 2 2 0 1] [:combine 0] [:switch 0]
                             [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative switching-a-copy-carries-the-constraints-it-leaves-unset
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:variant-property 0 0 0 0] [:switch 3] [:style 25 7 1] [:combine 0] [:switch 1]
                             [:make-variant 19] [:switch 26]]}))))

(t/deftest ^:generative updating-a-main-from-a-switched-copy-keeps-the-text-overrides-it-pushes
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:combine 0] [:switch 10] [:text-style 6 0 1] [:text-style 12 8 1]
                             [:edit 3 0 1 1] [:update-main 3]]}))))

(t/deftest ^:generative updating-a-main-from-a-copy-in-a-variant-it-moves-keeps-the-copy-in-place
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 0 0 0 0] [:rotate 0 0 0 0] [:make-variant 0 0 0 0] [:swap 0 0 0 0]
                             [:duplicate 0 0 0 0] [:text-style 0 0 1] [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative switching-a-resized-copy-text-to-a-typography-variant-holds-no-typography
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:text 4 1 1 0] [:text-style 0 8 1] [:switch 1 0 0 0] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative switching-a-turned-copy-keeps-the-flip-its-child-inherits
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 17 0 0 0] [:duplicate 9 0 0 0] [:make-variant 21 0 0 0]
                             [:transform 6 16 0 18] [:rotate 15 0 0 0] [:switch 14 0 0 0]]}))))

(t/deftest ^:generative switching-a-turned-copy-back-keeps-its-child-in-place
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 0 0 0 0] [:variant-property 0 1 0 0] [:switch 0] [:delete 4 0 0 0]
                             [:delete 7 0 0 0] [:make-variant 8 0 0 0] [:transform 13 3 7 0] [:combine 7]
                             [:switch 7] [:resize 10 0 0 0] [:combine 1] [:switch 10]]}))))

(t/deftest ^:generative switching-a-copy-drops-a-swap-where-the-new-variant-holds-a-plain-board
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:combine 0] [:switch 1] [:make-variant 1 0 0 0] [:add-variant 4] [:switch 8]
                             [:make-variant 0 0 0 0] [:detach 0 0 0 0] [:variant-property 0 0 0 0]
                             [:switch 12]]}))))

(t/deftest ^:generative switching-a-copy-carries-no-override-of-a-swap-its-main-makes
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:edit 3 0 0 1] [:variant-property 0 6 0 0] [:switch 0] [:make-variant 5]
                             [:switch 13] [:make-variant 13 0 0 0] [:add-variant 0] [:switch 10]]}))))

(t/deftest ^:generative adding-variants-beside-a-scaled-member-keeps-the-file-valid
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 0] [:restore 0] [:style 1 8 1] [:add-variant 0] [:switch 0]
                             [:add-variant 0 0 0 0]]}))))

(t/deftest ^:generative switching-a-copy-whose-text-equals-the-new-variant-holds-no-override
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout nil :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:library-text-style 0 8 1] [:text 10 0 1] [:library-add-variant 0 0 0 0]
                             [:library-make-variant 0] [:library-sync] [:switch 0] [:library-text 0 0 1]
                             [:library-text 5 0 1] [:library-variant-property 0 0 0 0] [:library-sync]
                             [:switch 6] [:swap 7 0 0 0] [:library-make-variant 0] [:library-sync]
                             [:switch 12]]}))))

(t/deftest ^:generative switching-a-copy-sized-like-the-new-variant-keeps-its-typography
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout nil :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 0 0 0 0] [:text-style 20 4 1] [:library-text-style 0 4 15 0]
                             [:library-add-variant 0] [:library-sync] [:switch 0] [:library-text-style 6 8 1]
                             [:library-variant-property 0 0 0 0] [:library-sync] [:switch 19]]}))))

(t/deftest ^:generative switching-a-copy-to-the-variant-its-child-swaps-to-drops-the-swap
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout nil :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:library-make-variant 8 0 0 0] [:library-combine 0 0 0 0] [:detach 0 0 0 0]
                             [:library-add-variant 16] [:library-sync] [:switch 4]
                             [:library-variant-property 0 0 0 0] [:library-sync] [:switch 6]
                             [:library-variant-property 0 0 0 0] [:library-sync] [:switch 4]]}))))

(t/deftest ^:generative restoring-a-variant-an-undo-removed-keeps-its-swap
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:make-variant 10 0 0 0] [:make-variant 0] [:switch 0] [:combine 4] [:switch 12]
                             [:combine 15] [:switch 19] [:combine 0 0 0 0] [:make-variant 14 0 0 0]
                             [:undo 0 0 0 0] [:restore 0 0 0 0]]}))))

(t/deftest ^:generative switching-a-copy-to-the-variant-its-swap-holds-carries-no-override
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 18 0 0 0] [:swap 0 0 0 0] [:switch 0 0 0 0] [:add-variant 0 0 0 0]
                             [:combine 17 0 0 0] [:make-variant 2 0 0 0] [:make-variant 6 0 0 0]
                             [:swap 11 0 0 0] [:make-variant 4] [:switch 9] [:switch 16 0 0 0]
                             [:combine 7] [:switch 11]]}))))

(t/deftest ^:generative resetting-a-fill-off-a-swapped-child-gives-it-its-own-size
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :flex :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 26 0 0 0] [:delete 16] [:restore 16] [:delete 23] [:restore 23]
                             [:swap 26 0 0 0] [:switch 0] [:nest 29 0 0 0] [:duplicate 3 0 0 0]
                             [:reset 0 0 0 0] [:nest 14 0 0 0] [:switch 6 0 0 0] [:style 11 29 1]
                             [:reset 2]]}))))

(t/deftest ^:generative constraining-a-shape-after-its-parent-resized-keeps-it-in-place
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:detach 7 0 0 0] [:combine 21 0 0 0] [:detach 9 0 0 0] [:add-variant 9 0 0 0]
                             [:transform 12 0 0 18] [:add-variant 8] [:switch 0] [:add-variant 11 0 0 0]
                             [:resize 25 0 0 0] [:style 22 9 1]]}))))

(t/deftest ^:generative switching-a-copy-drops-a-swap-holding-a-copy-it-would-be-inside
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 18 0 0 0] [:swap 0 0 0 0] [:switch 0 0 0 0] [:add-variant 0 0 0 0]
                             [:combine 17 0 0 0] [:make-variant 2 0 0 0] [:make-variant 6 0 0 0]
                             [:swap 12 0 0 0] [:make-variant 4] [:switch 9] [:switch 16 0 0 0]
                             [:combine 7] [:switch 11]]}))))

(t/deftest ^:generative switching-a-turned-copy-keeps-the-turn-its-child-authors
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :flex :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children true :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 3 0 0 0] [:library-add-child 0] [:library-sync] [:remove-child 5 0 0 0]
                             [:library-delete 2 0 0 0] [:library-combine 10] [:library-sync] [:switch 10]
                             [:library-add-variant 1 0 0 0] [:transform 12 3 0 7] [:library-add-variant 1 0 0 0]
                             [:library-add-variant 0 0 0 0] [:library-transform 0 3 4 0] [:library-add-child 5]
                             [:library-sync] [:library-variant-property 0 0 0 0] [:library-sync] [:switch 10]]}))))

(t/deftest ^:generative switching-a-grid-copy-places-its-kept-swap-in-its-cell
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square true :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:combine 14] [:switch 5] [:make-variant 6 0 0 0] [:make-variant 16] [:switch 1]
                             [:nest 19 0 0 0] [:grid-direction 9 0 3 0] [:nest 8 0 0 0] [:add-variant 0]
                             [:switch 12] [:make-variant 2] [:switch 14]]}))))

(t/deftest ^:generative filling-an-unturned-copy-of-a-turned-main-keeps-its-left-text-width
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :flex :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 7 0 0 0] [:transform 3 3 0 0] [:switch 1 0 0 0] [:style 3 29 1]]}))))

(t/deftest ^:generative a-swapped-copy-turned-to-fill-a-row-settles-like-its-main
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 0] [:restore 0] [:add-variant 0 0 0 0] [:swap 6 0 0 0] [:combine 5 0 0 0]
                             [:delete 12 0 0 0] [:combine 9 0 0 0] [:nest 0 0 0 0] [:restore 0 0 0 0]
                             [:combine 8] [:switch 3] [:style 0 30 1] [:detach 1 0 0 0] [:combine 0]
                             [:switch 7] [:nest 4 0 0 0] [:rotate 2 0 0 0] [:combine 0] [:switch 0]]}))))

(t/deftest ^:generative switching-a-grid-copy-places-its-kept-swap-in-a-cell
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children true :grid-empty false :layout-copies true :text true}]
                       :ops [[:combine 21 0 0 0] [:variant-property 15 4 0 0] [:switch 0] [:add-variant 4]
                             [:switch 0] [:make-variant 11 0 0 0] [:combine 4 0 0 0] [:make-variant 7 0 0 0]
                             [:nest 12 0 0 0] [:detach 0 0 0 0] [:delete 4] [:restore 4] [:make-variant 5]
                             [:switch 3] [:variant-property 0 0 0 0] [:switch 14] [:add-variant 0 0 0 0]
                             [:duplicate 1 0 0 0] [:rotate 7 0 0 0] [:variant-property 0 19 4 0]
                             [:switch 20]]}))))

(t/deftest ^:generative switching-a-grid-copy-orders-its-children-as-its-kept-cells-flow
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children true :grid-empty false :layout-copies true :text true}]
                       :ops [[:grid-direction 11 0 0 1] [:grid-cell 11 0 0 1] [:swap 16 0 0 0] [:make-variant 4]
                             [:switch 10] [:add-variant 4] [:switch 9]]}))))

(t/deftest ^:generative undoing-an-update-main-restores-the-main-children-it-replaced-in-order
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:duplicate 0 0 0 0] [:duplicate 0 0 0 0] [:variant-property 0 0 0 0] [:switch 12]
                             [:duplicate 16 0 0 0] [:make-variant 0] [:switch 12] [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative switching-a-hidden-grid-child-to-a-shown-variant-gives-it-a-cell
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:add-variant 0 0 0 0] [:add-variant 2] [:switch 5] [:nest 8 0 0 0] [:delete 0]
                             [:restore 0] [:style 6 1 1] [:variant-property 0 0 0 0] [:switch 0]]}))))

(t/deftest ^:generative switching-a-hidden-grid-child-of-a-library-variant-gives-it-a-cell
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :grid :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 6 0 0 0] [:style 3 1 1] [:library-variant-property 0 0 0 0] [:library-sync]
                             [:switch 6]]}))))

(t/deftest ^:generative resetting-a-resized-grid-copy-gives-a-cell-to-the-child-back-in-its-flow
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children true :grid-empty false :layout-copies true :text true}]
                       :ops [[:make-variant 4 0 0 0] [:combine 0 0 0 0] [:transform 6 7 0 0] [:nest 1 0 0 0]
                             [:combine 3] [:switch 6] [:style 16 35 1] [:edit 8 1 1 :copy-head] [:reset 8]]}))))

(t/deftest ^:generative pushing-a-swap-into-a-main-leaves-out-the-flip-its-children-show-from-their-copy
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:switch 7 0 0 0] [:update-main 0 0 0 0] [:delete 0 0 0 0] [:duplicate 14 0 0 0]
                             [:transform 4 4 0 4] [:combine 1] [:switch 9] [:transform 5 0 0 7]
                             [:update-main 3 0 0 0] [:edit 1 0 1 1] [:update-main 1]]}))))

(t/deftest ^:generative pushing-a-style-of-a-typography-into-a-main-drops-the-mains-typography
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:combine 0] [:switch 2] [:make-variant 0 0 0 0] [:swap 4 0 0 0] [:add-variant 20 0 0 0]
                             [:text-style 6 8 1] [:make-variant 0] [:switch 5] [:make-variant 0] [:switch 6]
                             [:edit 6 0 1 1] [:update-main 6] [:add-variant 0] [:switch 3] [:edit 0 0 1 1]
                             [:update-main 0]]}))))

(t/deftest ^:generative switching-to-a-flipped-variant-carries-no-flip-the-variants-do-not-share
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 1 0 0 0] [:combine 0 0 0 0] [:combine 2] [:switch 0] [:rotate 7 0 5 0]
                             [:make-variant 0] [:switch 0] [:make-variant 8 0 0 0] [:make-variant 0] [:switch 2]
                             [:transform 10 4 0 0] [:make-variant 0] [:switch 17]]}))))

(t/deftest ^:generative swapping-a-resized-board-for-a-grid-component-places-its-old-children-in-cells
  (t/is (map? (cg/run {:world [1 0 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:combine 2] [:switch] [:swap 3]]}))))

(t/deftest ^:generative switching-flips-a-child-transform-with-the-flip-both-variants-share
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text true}]
                       :ops [[:make-variant 15] [:make-variant] [:make-variant 20] [:swap 8]
                             [:transform 0 10 0 18] [:rotate 21] [:switch]]}))))

(t/deftest ^:generative switching-turns-a-child-keeping-the-flip-of-its-new-variant
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles false :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text true}]
                       :ops [[:combine 8] [:transform 13 4 0 6] [:nest 8] [:make-variant] [:make-variant 7]
                             [:make-variant] [:transform 0 9 0 2] [:combine 9] [:switch 6]]}))))

(t/deftest ^:generative updating-a-main-from-a-turned-copy-unturns-a-mirrored-swap-by-its-own-turn
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:combine] [:make-variant] [:swap 4] [:add-variant 20] [:make-variant]
                             [:text-style 6 0 1] [:make-variant] [:switch] [:update-main] [:make-variant]
                             [:switch 8] [:switch 18] [:rotate 3] [:make-variant] [:resize 14]
                             [:add-variant 15] [:transform 5 5 0 18] [:update-main 20] [:update-main]]}))))

(t/deftest ^:generative switching-a-text-with-a-typography-file-but-no-typography-carries-no-override
  (t/is (map? (cg/run {:world [1 0 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:text-style 3 8 1] [:text-style 3 1] [:nest] [:switch] [:text-style 0 8 1]
                             [:switch 1]]}))))

(t/deftest ^:generative switching-a-copy-holding-a-turned-copy-of-itself-in-a-swap-carries-no-turn
  (t/is (map? (cg/run {:world [1 0 {:variants true :text-styles false :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:detach 2] [:switch 8] [:text 4] [:switch] [:nest 2] [:rotate] [:switch]
                             [:combine] [:switch 2]]}))))

(t/deftest ^:generative updating-a-main-with-a-swap-to-its-position-component-places-its-children-like-the-position
  (t/is (map? (cg/run {:world [1 2 {:variants true :text-styles false :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:delete] [:add-variant] [:make-variant 1] [:switch 19] [:style 18 29]
                             [:add-variant] [:add-variant] [:add-variant] [:switch 4] [:transform 0 0 0 7]
                             [:update-main 22]]}))))

(t/deftest ^:generative updating-a-main-with-a-swap-to-its-position-component-gives-the-head-the-positions-size
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text true}]
                       :ops [[:variant-property] [:switch 3] [:combine 11] [:combine 12] [:resize 10]
                             [:variant-property 8 9] [:add-variant] [:switch 2] [:update-main]]}))))

(t/deftest ^:generative updating-a-main-from-a-mirrored-copy-pushes-its-swap-without-a-geometry-override
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square true :rich-variants true
                                    :layout-children true :grid-empty false :layout-copies true :text false}]
                       :ops [[:swap 6 5 0] [:add-variant 4 5 3] [:make-variant 4] [:make-variant 0 1 5]
                             [:make-variant 1] [:switch 2] [:detach 0 2 6] [:combine] [:swap 2 2 0] [:switch]
                             [:nest 6 3 3] [:add-variant 1 5 5] [:rotate 0 4 5] [:nest 3 3 4] [:switch]
                             [:switch] [:transform 0 4 0 2] [:update-main]]}))))

(t/deftest ^:generative updating-a-fill-main-from-a-resized-copy-fixes-the-main-size
  (t/is (map? (cg/run {:world [1 0 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants false
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:combine] [:swap] [:make-variant] [:style 0 30 1] [:detach] [:detach]
                             [:switch] [:resize] [:nest] [:switch] [:update-main]]}))))

(t/deftest ^:generative updating-a-turned-fill-main-from-its-copy-fixes-the-main-size
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:remove-child 12] [:combine 6] [:combine 18] [:combine] [:make-variant 18]
                             [:style 4 30 1] [:rotate 8] [:make-variant 5] [:update-main]]}))))

(t/deftest ^:generative updating-a-main-with-a-turned-copy-keeps-the-fill-of-its-laid-out-children
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:style 0 29 1] [:rotate 23 0 0 0] [:edit 3 0 1 1] [:update-main 3]]}))))

(t/deftest ^:generative updating-a-main-whose-copy-padding-resized-a-fill-child-keeps-its-fill
  (t/is (map? (cg/run {:world [1 2 {:variants false :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants false
                                    :layout-children true :grid-empty true :layout-copies true :text true}]
                       :ops [[:make-variant 1] [:style 4 29 1] [:style 7 12] [:update-main]]}))))

(t/deftest ^:generative updating-a-main-whose-copy-fills-a-child-of-touched-geometry-keeps-its-fill
  (t/is (map? (cg/run {:world [1 2 {:variants true :text-styles false :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants false
                                    :layout-children true :grid-empty false :layout-copies false :text true}]
                       :ops [[:style 4 21 1] [:detach 8] [:style 0 29 1] [:update-main]]}))))

(t/deftest ^:generative resetting-a-nested-copy-of-a-swapped-layout-head-restores-its-sizing
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff true
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:variant-property 5 1 3] [:variant-property 0 6 3] [:combine 6]
                             [:add-variant 0 6 7] [:combine 4 4 7] [:resize 3 7 4] [:switch 6] [:delete 5]
                             [:restore 0 5 7 5] [:swap 1 3 1 5] [:style 0 30 1] [:reset 3]]}))))

(t/deftest ^:generative switching-a-copy-carries-the-turn-of-a-mirrored-child-stored-as-the-other-turn
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text true}]
                       :ops [[:swap] [:make-variant 12] [:rotate] [:delete] [:transform 6 5]
                             [:transform 3 9 0 13] [:switch]]}))))

(t/deftest ^:generative switching-a-copy-carries-the-turn-of-a-mirrored-child-with-its-transform
  (let [situation (:situation
                   (cg/run {:world [2 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                         :layout-item-margins false :grid-square false :rich-variants true
                                         :layout-children false :grid-empty false :layout-copies false :text true}]
                            :ops [[:swap] [:make-variant 12] [:rotate] [:delete] [:transform 6 5]
                                  [:transform 3 9 0 13] [:switch]]}))
        turned    (for [file (vals (cf/all-files situation))
                        objects (cf/object-trees file)
                        shape (vals objects)
                        :when (and (ctk/touched-group? shape :geometry-group) (:flip-y shape))]
                    shape)]
    (t/is (seq turned))
    (t/is (every? geom/decomposes? turned))))

(t/deftest ^:generative switching-a-copy-carries-no-turn-a-mirrored-child-only-stores-the-other-way
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text true}]
                       :ops [[:swap] [:make-variant 12] [:rotate] [:delete] [:transform 6 5] [:switch]]}))))

(t/deftest ^:generative switching-a-copy-carries-a-mirrored-turn-that-shares-the-new-copys-rotation
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text true}]
                       :ops [[:swap] [:make-variant 12] [:rotate 0 0 1] [:delete] [:transform 6 5]
                             [:transform 3 9 7 13] [:switch]]}))))

(t/deftest ^:generative switching-a-copy-carries-no-mirrored-turn-stored-the-other-way-in-the-model
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text true}]
                       :ops [[:swap] [:make-variant 12] [:rotate] [:delete] [:transform 6 5]
                             [:transform 3 0 0 13] [:switch]]}))))

(t/deftest ^:generative updating-a-turned-main-from-a-swapped-head-turns-the-new-head-with-its-parent
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles false :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants false
                                    :layout-children false :grid-empty false :layout-copies false :text true}]
                       :ops [[:combine 10] [:combine 1] [:rotate 8] [:combine 13] [:combine 8] [:switch]
                             [:combine 18] [:make-variant] [:switch 18] [:combine] [:rotate 8]
                             [:update-main]]}))))

(t/deftest ^:generative nesting-a-copy-that-squeezes-a-fill-frame-moves-the-child-at-its-end
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles false :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:add-variant] [:delete 10] [:restore] [:delete 10] [:restore] [:combine 12]
                             [:combine 9] [:combine] [:style 0 29 1] [:add-variant] [:add-variant]
                             [:make-variant] [:combine] [:add-variant] [:add-variant] [:add-variant]
                             [:add-variant] [:combine] [:add-variant] [:combine] [:update-main]
                             [:nest 13]]}))))

(t/deftest ^:generative updating-a-main-keeps-on-the-copy-a-margin-a-switch-carried-out-of-a-layout
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:combine 10] [:add-variant 3] [:combine 1] [:rotate 8] [:combine 13] [:combine 8]
                             [:delete 3] [:restore] [:add-variant 4] [:switch 24] [:switch] [:combine 18]
                             [:style 17 0 15] [:remove-child] [:remove-child 22] [:make-variant] [:combine]
                             [:style 22 27] [:text-style 7 0 1] [:detach 20] [:transform 14 0 0 8]
                             [:add-variant] [:switch 22] [:duplicate 1] [:detach 20] [:text-style 23 0 1]
                             [:switch 6] [:update-main 22]]}))))

(t/deftest ^:generative updating-a-main-from-a-resized-root-keeps-the-turn-its-parent-gives-a-swapped-head
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff true
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty true :layout-copies false :text false}]
                       :ops [[:make-variant 3] [:nest 4] [:combine 4] [:rotate 2] [:detach 1] [:combine 3]
                             [:switch] [:update-main] [:detach 2] [:resize 2] [:switch 5] [:update-main]]}))))

(t/deftest ^:generative switching-to-a-head-under-a-plain-parent-keeps-the-margin-its-main-never-took
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout :flex :variant-diff true
                                    :layout-item-margins true :grid-square true :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:edit 26 0 1 1] [:update-main 26] [:combine 10 4 3 4] [:edit 24 0 1 1]
                             [:update-main 24] [:add-variant 3 22 9 6] [:combine 1] [:rotate 8 0 15 17]
                             [:combine 13] [:switch 24] [:variant-property 8 6 27 16] [:switch 19]
                             [:duplicate 14 16 18 1] [:delete 2] [:restore 2] [:transform 15 16 17 19]
                             [:combine 8 20 15 5] [:restore 3] [:delete 15 13 14 0] [:restore 15 2 3 23]
                             [:add-variant 4] [:switch 24] [:switch 0 22 11 21] [:restore 18]
                             [:combine 18 2 19 17] [:style 17 7 15 20] [:resize 10 7 1 6]
                             [:text-style 27 21 20 1] [:remove-child 9 13 12 10]
                             [:variant-property 16 3 25 0] [:rotate 26 0 8 14] [:remove-child 22 15 10 27]
                             [:grid-cell 4 13 3 12] [:make-variant 15 11 13 10] [:edit 16 1 1 :copy-head]
                             [:reset 16] [:switch 18 17 4 10] [:combine 21 21 15 3] [:style 22 27 20 12]
                             [:add-child 7 16 13 1] [:restore 17 14 17 0] [:switch 2] [:text-style 7 8 1]
                             [:delete 4] [:restore 4] [:restore 11 2 5 7] [:detach 20 14 19 7]
                             [:text-style 3 5 1] [:transform 14 12 18 8] [:add-variant 25] [:switch 22]
                             [:make-variant 17 1 20 5] [:rotate 8 9 10 1] [:duplicate 1 12 11 0]
                             [:style 3 26 1] [:style 2 20 5 21] [:grid-direction 24 0 0 1]
                             [:grid-cell 24 4 3 1] [:text-style 10 1 1] [:update-main 20 3 12 15]
                             [:variant-property 21 3 19 2] [:switch 24] [:switch 22 26 5 15]
                             [:grid-cell 11 20 18 3] [:detach 20 23 12 11] [:add-variant 13 0 2 27]
                             [:add-child 13 24 12 16] [:undo 14 10 15 25] [:edit 15 1 1 :copy-head]
                             [:reset 15] [:remove-child 23 17 24 27] [:reset 27 21 15 14]
                             [:add-variant 1 19 19 11] [:duplicate 7 20 19 8] [:add-variant 11 26 22 16]
                             [:make-variant 4] [:switch 6] [:redo 6 18 5 13] [:nest 23 14 6 6]
                             [:update-main 22 21 23 7] [:text-style 18 0 25 10] [:variant-property 1 9 23 5]
                             [:switch 20]]}))))

(t/deftest ^:generative switching-a-copy-carries-no-mirrored-turn-its-mains-store-alike-but-point-apart
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text true}]
                       :ops [[:swap] [:make-variant 12] [:rotate 0 0 1] [:delete 5] [:restore] [:transform 6 5]
                             [:transform 3 9 7 13] [:switch] [:undo] [:update-main 1] [:duplicate 2]
                             [:update-main 15] [:switch]]}))))

(t/deftest ^:generative syncing-a-resized-copy-parent-authors-the-size-it-gives-a-swapped-head
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:add-variant 15] [:duplicate 10] [:make-variant 8] [:switch 15] [:style 21 9 1]
                             [:update-main] [:duplicate 16] [:resize 16]]}))))

(t/deftest ^:generative resizing-a-copy-parent-leaves-unauthored-the-size-it-gives-a-swapped-head
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles false :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants false
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:make-variant 17] [:style 16 9 1] [:switch 7] [:detach 15] [:resize 15]]}))))

(t/deftest ^:generative swapping-a-copy-head-keeps-the-margin-it-authors
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:combine 10] [:make-variant 12] [:make-variant 4] [:make-variant 1] [:swap 8]
                             [:style 0 10] [:swap 25]]}))))

(t/deftest ^:generative pushing-a-grid-direction-orders-the-copies-like-the-reflowed-main
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square true :rich-variants false
                                    :layout-children true :grid-empty false :layout-copies false :text true}]
                       :ops [[:make-variant] [:make-variant 6] [:combine] [:make-variant 11] [:combine]
                             [:remove-child 9] [:grid-direction 0 0 13] [:update-main]]}))))

(t/deftest ^:generative moving-a-flex-copy-child-after-a-switch-resized-its-sibling-authors-no-geometry
  (t/is (map? (cg/run {:world [1 2 {:variants true :text-styles false :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 8] [:switch 17] [:duplicate 8] [:transform 9 0 0 3]]}))))

(t/deftest ^:generative turning-a-flipped-copy-turns-a-child-stored-as-the-other-mirror-turn
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:swap 5 0 0 0] [:delete 8 0 0 0] [:delete 5 0 0 0] [:combine 7 0 0 0]
                             [:restore 0 0 0 0] [:add-variant 5] [:switch 0] [:combine 0] [:switch 3]
                             [:make-variant 14] [:switch 2] [:duplicate 0 0 0 0] [:delete 4 0 0 0]
                             [:add-variant 7 0 0 0] [:transform 15 1 0 2] [:combine 0] [:switch 1]
                             [:duplicate 1 0 0 0] [:transform 1 4 0 4] [:variant-property 0 0 0 0]
                             [:switch 6] [:rotate 10 0 0 0] [:rotate 1 0 0 0]]}))))

(t/deftest ^:generative switching-a-copy-places-the-child-of-its-turned-nested-copy
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 15 0 0 0] [:resize 9 0 0 0] [:nest 7 0 0 0] [:combine 4 0 0 0]
                             [:make-variant 2 0 0 0] [:make-variant 6 0 0 0] [:swap 3 0 0 0]
                             [:transform 14 3 0 13] [:make-variant 4] [:switch 9]]}))))

(t/deftest ^:generative updating-a-main-keeps-a-pushed-swap-its-main-converged-to
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:make-variant 1] [:switch 11] [:make-variant 2] [:switch 10] [:swap 1 0 0 0]
                             [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative random-variant-compositions
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/variant-program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num coverage-programs)
    (println "Variant operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage cg/variant-coverage-kinds))
          (pr-str (coverage-errors @coverage cg/variant-coverage-kinds)))))

(t/deftest ^:generative centring-a-nested-copy-after-its-copy-resized-keeps-its-children-in-place
  (t/is (map? (cg/run {:world [1 0 {:variants true :text-styles false :library-variants false :stale-libraries false
                                    :layout :grid :layout-item-margins false :grid-square false :library-depth 1
                                    :library false :rich-variants true :layout-children false :library-text false
                                    :grid-empty false :layout-copies false :text false}]
                       :ops [[:nest 4] [:resize 1] [:style 15 9 3]]}))))

(t/deftest ^:generative undoing-an-edit-compares-the-corners-of-a-copy-bool-in-any-order
  (t/is (map? (cg/run {:world [3 1 {:variants true :rich-variants true :text true :layout nil
                                    :layout-copies true :layout-children false}]
                       :ops [[:detach 0 0 0 0] [:detach 14 0 0 0] [:add-child 0] [:structure 9 4 0]
                             [:transform 7 16 0 4] [:edit 21 0 1 1] [:update-main 21]]}))))

(t/deftest ^:generative unmasking-in-a-flex-main-leaves-its-layout-as-the-unmask-event-does
  (t/is (map? (cg/run {:world [2 0 {:variants false :rich-variants false :text true :layout :flex
                                    :layout-copies false :layout-children true}]
                       :ops [[:structure 11 1 13] [:structure 0 3]]}))))

(t/deftest ^:generative a-moved-copy-that-hugs-its-grid-keeps-its-first-corner
  (t/is (map? (cg/run {:world [1 1 {:variants false :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square true :rich-variants false
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:transform 0 0 0 13] [:style 0 29 14]]}))))

(t/deftest ^:generative turning-a-copy-whose-main-holds-a-bool-keeps-its-corners
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout nil
                                    :layout-copies true :layout-children false}]
                       :ops [[:delete 0] [:restore 0] [:add-child 0] [:structure 0 4 0] [:rotate 0 0 0 0]]}))))

(t/deftest ^:generative detaching-after-a-main-adds-a-row-leaves-the-copy-boards-unauthored
  (t/is (map? (cg/run {:world [1 1 {:variants true :layout :grid :layout-item-margins false :grid-square false
                                    :rich-variants true :layout-children false :grid-empty false
                                    :layout-copies true :text true}]
                       :ops [[:nest 7] [:swap 7] [:grid-cell] [:grid-track 7] [:detach 1]]}))))

(t/deftest ^:generative detaching-keeps-unauthored-a-nested-copy-a-grid-fills
  (t/is (map? (cg/run {:world [3 2 {:variants true :layout :grid :layout-item-margins false :grid-square false
                                    :rich-variants true :layout-children false :grid-empty false
                                    :layout-copies true :text true}]
                       :ops [[:nest 6 0 0 0] [:nest 9 0 0 0] [:style 2 29 1] [:detach 5 0 0 0]]}))))

(t/deftest ^:generative a-copy-with-its-own-columns-takes-its-main-cells-within-them
  (t/is (map? (cg/run {:world [1 0 {:variants false :layout :grid :layout-item-margins false :grid-square false
                                    :rich-variants false :layout-children false :grid-empty false
                                    :layout-copies false :text false}]
                       :ops [[:grid-track 10 5 0 11] [:grid-track 0 1] [:grid-cell 0 0 0 1]]}))))

(t/deftest ^:generative updating-a-main-keeps-the-fill-sizing-its-child-authors
  (t/is (map? (cg/run {:world [1 1 {:variants false :text-styles false :layout :flex :layout-item-margins false
                                    :grid-square false :library false :rich-variants false :layout-children true
                                    :grid-empty false :layout-copies true :text false}]
                       :ops [[:style 8 35 1] [:style 0 29 1] [:update-main]]}))))

(t/deftest ^:generative updating-a-main-after-a-reset-keeps-the-size-a-switch-gave-the-copy
  (t/is (map? (cg/run {:world [4 4 {:variants true :text-styles true :scale false :layout :flex :variant-diff false
                                    :grid-square false :copies 6 :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies false :text false}]
                       :ops [[:resize] [:combine 1] [:add-variant] [:switch 5] [:switch] [:reset] [:update-main]]}))))

(t/deftest ^:generative updating-a-main-keeps-the-max-width-override-a-switched-copy-holds
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles false :layout :grid :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 1 0 0 6] [:text 2] [:combine 3 0 0 16] [:style 14 32] [:delete] [:restore]
                             [:add-variant 20 0] [:add-variant 20] [:update-main 3 0 0] [:grid-cell 11 6]
                             [:add-variant 0 0 0 16] [:variant-property 0 19 12] [:switch 20] [:edit 6 0 0 1]
                             [:update-main 6]]}))))

(t/deftest ^:generative updating-a-main-pushes-a-swapped-shape-nested-in-a-swap-with-its-children
  (t/is (map? (cg/run {:world [3 3 {:variants true :text-styles true :scale true :layout :flex :variant-diff true
                                    :grid-square false :copies 5 :rich-variants true :layout-children true
                                    :grid-empty false :layout-copies false :text true}]
                       :ops [[:delete] [:restore] [:combine 21] [:swap 24] [:switch 27] [:rotate 14] [:switch 11]
                             [:combine 11] [:switch 6] [:switch 5] [:edit 16] [:edit 0 0 0 1] [:update-main 24]]}))))

(t/deftest ^:generative switching-a-copy-takes-the-swap-of-a-nested-board-from-its-main
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 0 0 0 0] [:combine 6 0 0 0] [:add-variant 0] [:switch 1] [:add-variant 9 0 0 0]
                             [:combine 5] [:switch 0] [:variant-property 0 0 0 0] [:switch 1] [:combine 0] [:switch 4]
                             [:combine 0] [:switch 0]]}))))

(t/deftest ^:generative resizing-a-variant-main-resizes-a-switched-copy-child-through-its-constraint
  (t/is (map? (cg/run {:world [1 0 {:variants true :text-styles false :library-variants false :stale-libraries false
                                    :layout :grid :layout-item-margins false :grid-square false :library-depth 2
                                    :library false :rich-variants true :layout-children false :library-text false
                                    :grid-empty false :layout-copies false :text false}]
                       :ops [[:transform 0 2 0 7] [:delete] [:switch] [:transform 1 1]]}))))

(t/deftest ^:generative switching-a-copy-head-keeps-the-place-its-own-constraint-kept
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles false :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text true}]
                       :ops [[:add-variant] [:variant-property 0 9 25] [:make-variant 11] [:resize 19]
                             [:add-child] [:style 19 9 1] [:switch 9]]}))))

(t/deftest ^:generative undoing-an-edit-leaves-the-copies-an-undone-creation-stored
  (t/is (map? (cg/run {:world [1 2 {:variants false :text-styles false :scale false :layout nil :variant-diff false
                                    :grid-square false :copies 5 :rich-variants false :layout-children false
                                    :grid-empty false :layout-copies false :text false}]
                       :ops [[:make-variant] [:edit 0 0 0 :copy-head] [:make-variant 1] [:undo] [:undo]]}))))

(t/deftest ^:generative a-token-edit-sets-the-corners-of-a-flipped-copy-as-it-shows-them
  (t/is (map? (cg/run {:world [1 0 {:tokens true :variants true :rich-variants false :text false :layout :flex
                                    :layout-copies false}]
                       :ops [[:transform 0 10 0 8] [:apply-token 12 11] [:style 12 3 0 1] [:token-value 0 2]]}))))

(t/deftest ^:generative an-ungroup-in-a-bool-combines-its-shapes-again
  ;; ungrouping the group a bool combines makes the bool combine its shapes,
  ;; so undoing a later edit gives the state before it
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout nil :layout-copies true
                                    :layout-children false}]
                       :ops [[:delete 3 0 0 0] [:structure 3 0 7 0] [:add-child 2] [:structure 2 5 0] [:delete 2]
                             [:restore 2] [:swap 2 0 0 0] [:structure 3 2 0 0] [:text-style 2 0 1]]}))))

(t/deftest ^:generative a-switched-head-in-a-copy-scales-with-its-parent
  ;; the head authors the size the switch carried, which its copy parent's
  ;; later resize scales through its constraint
  (t/is (map? (cg/run {:world [2 2 {:tokens true :variants true :rich-variants true :text true :layout nil
                                    :layout-copies true}]
                       :ops [[:paste 10 0 0 0] [:nest 12 0 0 0] [:nest 16 0 0 0] [:style 17 9 6 0] [:move 0 0 0 0]
                             [:resize 3 0 0 0] [:move 0 0 0 0] [:switch 15 0 0 0] [:resize 17 0 0 0]]}))))

(t/deftest ^:generative an-update-main-of-a-swap-keeps-the-constraints-its-children-showed
  ;; a swap pushed inside a copy of the main takes the place of a board whose
  ;; icon scrolls fixed; the pushed icon keeps the copy's constraints as an
  ;; override of its new reference
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:variant-property 0 9 3 0] [:switch 4] [:combine 2] [:switch 8] [:style 11 7 1]
                             [:update-main 2 0 0 0]]}))))

(t/deftest ^:generative an-ungroup-fills-a-grid-copy-of-a-copy-in-its-references-layer-order
  ;; a bool ungrouped in a grid main whose copy of a copy holds its own
  ;; cells: the copy's new shapes take its free cells in the layer order of
  ;; their references, which keep the order the ungroup gives them
  (t/is (map? (cg/run {:world [3 2 {:variants true :rich-variants true :text true :layout :grid :layout-copies true
                                    :layout-children true}]
                       :ops [[:add-child 0] [:structure 2 0 0] [:add-child 0] [:structure 0 0 0] [:delete 0]
                             [:restore 0] [:add-child 0] [:structure 3 4 15] [:grid-direction 15 0 0 1]
                             [:grid-cell 15 0 0 1] [:add-child 0] [:structure 12 0 0] [:add-child 0]
                             [:structure 13 0 0] [:detach 9 0 0 0] [:add-child 0] [:structure 0 0 0]
                             [:add-child 0] [:structure 9 2 0]]}))))

(t/deftest ^:generative a-synced-masked-group-fits-the-mask-its-copy-turned
  ;; a copy turns the mask of a masked group; a sync gives the group its
  ;; main's geometry and then fits it to the turned mask again
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout nil :layout-copies true
                                    :layout-children false}]
                       :ops [[:add-child 1] [:structure 3 1 0] [:transform 2 3 0 2]]}))))

(t/deftest ^:generative a-pasted-copy-compares-with-the-main-the-file-accepted
  ;; the library widened a main the stale file has not accepted: a copy
  ;; pasted from it shows the accepted size, which is no override
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout nil :layout-item-margins false :grid-square false :library-depth 2
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:library-delete 0] [:library-sync] [:library-restore 0] [:library-sync]
                             [:library-transform 0 1 4 0] [:paste 23 0 0 0]]}))))

(t/deftest ^:generative moving-the-mask-of-a-group-a-flex-places-leaves-it-in-place
  ;; the mask moves its group, which the flex puts back in its place
  (t/is (map? (cg/run {:world [2 1 {:variants true :rich-variants true :text true :layout :flex
                                    :layout-copies true :layout-children true}]
                       :ops [[:add-child 0] [:structure 0 0 0] [:nest 5 0 0 0] [:add-child 0 0 0 0]
                             [:add-child 6] [:structure 14 1 0] [:transform 6 0 0 12]]}))))

(t/deftest ^:generative a-copy-moved-into-a-blocked-board-is-blocked
  ;; as a nest into a blocked parent, a move blocks the copy, an override
  (t/is (map? (cg/run {:world [3 2 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:style 0 2 1] [:remove-child 0 0 0 0] [:move 11 0 0 0]]}))))

(t/deftest ^:generative a-flip-moves-the-radius-tokens-a-copy-authored
  ;; a copy that set one corner by hand keeps its radius tokens on the
  ;; corners they apply to once a flip mirrors it
  (t/is (map? (cg/run {:world [2 0 {:tokens true :variants true :rich-variants true :text true :layout nil
                                    :layout-copies true}]
                       :ops [[:apply-token 10 0] [:style 10 3 0 1] [:transform 5 16 0 0]]}))))

(t/deftest ^:generative a-token-edit-keeps-the-square-corner-of-a-mirrored-copy
  ;; a copy mirrored horizontally takes its main's radius tokens on the
  ;; corners it shows them on, so a token edit leaves the corner its main
  ;; keeps square by hand alone
  (t/is (map? (cg/run {:world [2 0 {:tokens true :variants true :rich-variants true :text true :layout nil
                                    :layout-copies true}]
                       :ops [[:apply-token 2 5] [:token-value 0 5 1] [:apply-token 0 0] [:style 0 3 0 1]
                             [:transform 0 4 0 3] [:apply-token 0 2] [:token-value 0 2 1]]}))))

(t/deftest ^:generative switching-a-copy-carries-the-radius-tokens-it-applied
  (t/is (map? (cg/run {:world [1 0 {:tokens true :variants true :rich-variants false :text false :layout :flex
                                    :layout-copies false}]
                       :ops [[:apply-token 11] [:switch 7]]}))))

(t/deftest ^:generative switching-a-copy-carries-each-corner-token-with-its-radius
  (t/is (map? (cg/run {:world [1 0 {:tokens true :variants true :rich-variants false :text false :layout :grid
                                    :layout-copies false}]
                       :ops [[:remove-child 1] [:delete] [:apply-token 0 1] [:style 0 3 0 1] [:apply-token 1]
                             [:token-value 0 1] [:switch]]}))))

(t/deftest ^:generative syncing-the-shapes-of-a-flipped-copy-group-keeps-them-flipped
  (t/is (map? (cg/run {:world [1 0 {:variants true :rich-variants true :text true :layout :flex
                                    :layout-copies false :layout-children true}]
                       :ops [[:add-child 5] [:structure 12] [:transform 12 10 0 12]]}))))

(t/deftest ^:generative the-shapes-of-a-moved-copy-group-follow-it
  (t/is (map? (cg/run {:world [2 0 {:variants false :rich-variants false :text false :layout :flex
                                    :layout-copies false :layout-children true}]
                       :ops [[:add-child] [:structure 9] [:transform 10 0 0 12]]}))))

(t/deftest ^:generative syncing-a-copy-group-keeps-the-place-its-shape-authors
  (t/is (map? (cg/run {:world [1 0 {:variants true :rich-variants false :text false :layout :grid
                                    :layout-copies false :layout-children false}]
                       :ops [[:add-child 1] [:structure 2] [:transform 2 0 0 2]]}))))

(t/deftest ^:generative undoing-a-turn-of-a-copy-group-gives-the-groups-of-its-copies-their-bounds-back
  (t/is (map? (cg/run {:world [2 2 {:variants true :rich-variants true :text true :layout nil
                                    :layout-copies false :layout-children false}]
                       :ops [[:add-child 7] [:add-child 7] [:structure 13] [:transform 10 15 0 12]]}))))

(t/deftest ^:generative syncing-a-copy-group-keeps-the-size-its-shape-authors
  (t/is (map? (cg/run {:world [1 0 {:variants true :rich-variants false :text false :layout :grid
                                    :layout-copies false :layout-children false}]
                       :ops [[:add-child 1] [:structure 2] [:transform 2 2 0 2]]}))))

(t/deftest ^:generative undoing-an-update-main-that-turns-a-group-gives-the-group-its-size-back
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text false :layout :flex
                                    :layout-copies false :layout-children true}]
                       :ops [[:rotate] [:add-child] [:structure 17] [:update-main]]}))))

(t/deftest ^:generative syncing-a-copy-with-its-own-columns-keeps-the-ids-of-their-cells
  (t/is (map? (cg/run {:world [1 2 {:variants false :layout :grid :layout-item-margins false :grid-square false
                                    :rich-variants false :layout-children true :grid-empty true
                                    :layout-copies true :text false}]
                       :ops [[:grid-track 3 5 0 2] [:grid-track 0 3] [:grid-cell 3 0 0 1]]}))))

(t/deftest ^:generative detaching-keeps-a-shape-of-a-copy-bool-unauthored-where-its-main-places-it
  (t/is (map? (cg/run {:world [2 2 {:variants true :rich-variants true :text true :layout :flex
                                    :layout-copies false :layout-children false}]
                       :ops [[:delete 11] [:detach 5] [:swap 10] [:add-child] [:structure 0 6 3] [:nest 11]
                             [:transform 2 0 0 7] [:detach 13]]}))))

(t/deftest ^:generative removing-the-mask-of-a-main-unmasks-its-copies-without-overriding-them
  (t/is (map? (cg/run {:world [1 0 {:variants true :rich-variants true :text false :layout :grid
                                    :layout-copies false :layout-children false}]
                       :ops [[:structure 1 1 1] [:remove-child 1]]}))))

(t/deftest ^:generative syncing-the-shapes-of-a-flipped-copy-bool-keeps-them-flipped
  (t/is (map? (cg/run {:world [1 0 {:variants false :rich-variants false :text false :layout :grid
                                    :layout-copies false :layout-children false}]
                       :ops [[:structure 0 4] [:transform 0 4 0 2]]}))))

(t/deftest ^:generative flipping-the-mask-of-a-copy-group-flips-the-group-for-good
  (t/is (map? (cg/run {:world [3 1 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies false :layout-children false}]
                       :ops [[:remove-child 9] [:add-child 7] [:delete 7] [:add-child] [:undo]
                             [:structure 10 1] [:transform 10 5 0 2]]}))))

(t/deftest ^:generative undoing-an-update-main-compares-a-bool-by-its-children-not-its-segments
  (t/is (map? (cg/run {:world [1 1 {:variants false :rich-variants false :text false :layout nil
                                    :layout-copies false :layout-children false}]
                       :ops [[:transform 0 5 0 3] [:structure 0 5] [:update-main]]}))))

(t/deftest ^:generative an-empty-bool-in-a-copy-keeps-its-corners-in-one-order
  (t/is (map? (cg/run {:world [3 1 {:variants true :rich-variants true :text true :layout nil
                                    :layout-copies true :layout-children false}]
                       :ops [[:add-child 7] [:structure 0 0 0] [:add-child 7] [:structure 3 4 3] [:add-child 0]
                             [:structure 3 0 0] [:add-child 7] [:structure 7 5 7]]}))))

(t/deftest ^:generative a-copy-bool-and-its-shapes-are-compared-by-their-corners
  (t/is (map? (cg/run {:world [2 1 {:variants true :rich-variants true :text true :layout :flex
                                    :layout-copies false :layout-children true}]
                       :ops [[:transform 6 17 0 9] [:add-child 16] [:structure] [:remove-child 11] [:structure 6 6]
                             [:update-main] [:transform 0 13 0 17]]}))))

(t/deftest ^:generative undoing-a-text-style-refits-a-flipped-group-to-the-same-corners
  (t/is (map? (cg/run {:world [1 0 {:variants true :rich-variants true :text false :layout nil
                                    :layout-copies false :layout-children false}]
                       :ops [[:delete] [:transform 0 22 0 18] [:structure 0 0 5] [:text-style 0 0 1]]}))))

(t/deftest ^:generative a-turned-copy-shape-in-a-group-orders-a-corner-level-with-its-centre-once
  (t/is (map? (cg/run {:world [1 1 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies true :layout-children true}]
                       :ops [[:add-child] [:structure 11 4 5] [:swap 6] [:rotate] [:style 8 11]]}))))

(t/deftest ^:generative updating-a-main-from-a-shape-in-a-copy-bool-reads-the-bool-size
  (t/is (map? (cg/run {:world [3 1 {:variants true :rich-variants false :text true :layout nil
                                    :layout-copies false :layout-children false}]
                       :ops [[:add-child 5] [:remove-child] [:undo] [:add-child] [:structure 17] [:structure 16 7]
                             [:transform 18 0 0 17] [:update-main]]}))))

(t/deftest ^:generative a-bool-made-in-a-variant-main-orders-the-corners-of-its-turned-copies
  (t/is (map? (cg/run {:world [3 0 {:variants true :rich-variants true :text true :layout nil
                                    :layout-copies false :layout-children false}]
                       :ops [[:rotate 12] [:swap 2] [:swap 19] [:add-child] [:structure] [:structure 3 5 21]]}))))

(t/deftest ^:generative switching-a-head-a-grid-places-authors-no-size-when-the-grid-grows
  (t/is (map? (cg/run {:world [1 1 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies true :layout-children false}]
                       :ops [[:style 8 29 1] [:nest 6] [:switch 9]]}))))

(t/deftest ^:generative a-grid-copy-with-its-own-cells-grows-a-column-for-a-new-child-for-good
  (t/is (map? (cg/run {:world [2 2 {:variants true :layout :grid :layout-item-margins false :grid-square false
                                    :rich-variants true :layout-children false :grid-empty true
                                    :layout-copies true :text true}]
                       :ops [[:detach 0] [:grid-cell 0 0 0 1] [:grid-track 4 4 0 9] [:swap 7] [:grid-track 0 3]
                             [:grid-track 7] [:nest 18]]}))))

(t/deftest ^:generative a-grid-copy-keeps-an-aligned-cell-its-main-takes-a-column-from
  (t/is (map? (cg/run {:world [1 1 {:variants false :layout :grid :layout-item-margins false :grid-square false
                                    :rich-variants false :layout-children false :grid-empty true
                                    :layout-copies true :text false}]
                       :ops [[:grid-cell 4 25] [:grid-track 3] [:grid-track 0 3]]}))))

(t/deftest ^:generative a-grid-copy-keeps-its-aligned-cell-when-its-main-adds-a-row
  (t/is (map? (cg/run {:world [1 0 {:variants false :layout :grid :layout-item-margins false :grid-square true
                                    :rich-variants false :layout-children true :grid-empty false
                                    :layout-copies false :text false}]
                       :ops [[:grid-cell 0 15 0 1] [:grid-track 0 2]]}))))

(t/deftest ^:generative a-grid-copy-gives-free-cells-to-children-in-their-main-order
  (t/is (map? (cg/run {:world [3 1 {:variants false :layout :grid :layout-item-margins false :grid-square false
                                    :rich-variants false :layout-children true :grid-empty false
                                    :layout-copies false :text true}]
                       :ops [[:grid-cell 13] [:grid-track 0 0 11] [:grid-track 0 3] [:add-child 8] [:grid-track 0 2]]}))))

(t/deftest ^:generative an-authored-size-follows-a-resize-of-its-main-through-its-constraint
  (t/is (map? (cg/run {:world [1 0 {:variants true :layout :grid :layout-item-margins false :grid-square false
                                    :rich-variants false :layout-children false :grid-empty false
                                    :layout-copies false :text false}]
                       :ops [[:duplicate] [:swap] [:resize] [:resize 2] [:style 0 9 1] [:edit 2 0 0 1] [:update-main 2]]}))))

(t/deftest ^:generative a-switch-carries-no-size-the-old-layout-gave-a-child
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:combine 20] [:switch 0] [:add-variant 0] [:switch 0] [:combine 16 0 0 0]
                             [:rotate 23 0 0 0] [:style 26 29 1] [:combine 25 0 0 0] [:variant-property 0 0 0 0]
                             [:switch 16]]}))))

(t/deftest ^:generative a-flipped-turned-copy-switches-without-losing-its-geometry
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:transform 0 4 0 17] [:rotate 0 0 0 0] [:switch 0]]}))))

(t/deftest ^:generative a-turned-pushed-copy-made-a-variant-keeps-a-valid-file
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:rotate 7 0 0 0] [:update-main 0 0 0 0] [:make-variant 19 0 0 0] [:style 0 29 4 0]]}))))

(t/deftest ^:generative the-shapes-of-a-copy-bool-a-grid-fills-are-sized-with-it
  (t/is (map? (cg/run {:world [1 1 {:variants true :rich-variants true :text false :layout :grid
                                    :layout-copies false :layout-children true}]
                       :ops [[:add-child] [:structure] [:swap 5] [:add-child] [:add-child] [:structure 6 4 5]
                             [:style 0 29 1]]}))))

(t/deftest ^:generative moving-a-shape-of-a-copy-group-a-layout-places-keeps-the-arrangement
  (t/is (map? (cg/run {:world [1 0 {:variants false :rich-variants false :text false :layout :flex
                                    :layout-copies false :layout-children true}]
                       :ops [[:structure 0 0 19] [:transform 10 0 0 12]]}))))

(t/deftest ^:generative turning-a-whole-copy-authors-nothing-in-its-laid-out-groups
  (t/is (map? (cg/run {:world [3 0 {:variants true :rich-variants false :text true :layout :grid
                                    :layout-copies false :layout-children false}]
                       :ops [[:remove-child] [:structure 9] [:rotate 6]]}))))

(t/deftest ^:generative settling-a-bool-in-a-grid-copy-twice-keeps-its-shapes-in-place
  (t/is (map? (cg/run {:world [3 0 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies true :layout-children true}]
                       :ops [[:rotate 16 0 7 0] [:grid-direction 0 0 0 1] [:grid-cell 0 10 0 1] [:add-child 0]
                             [:structure 3 6 15] [:grid-direction 0 0 0 1] [:grid-cell 0 4 2 1]]}))))

(t/deftest ^:generative a-copy-group-whose-main-turns-matches-its-corners-whatever-its-flips
  (t/is (map? (cg/run {:world [3 0 {:variants true :rich-variants true :text true :layout nil
                                    :layout-copies true :layout-children false}]
                       :ops [[:transform 16 4 0 0] [:add-child 0] [:structure 2 0 0] [:rotate 0 0 0 0]]}))))

(t/deftest ^:generative a-copy-shape-in-a-bool-takes-its-place-from-its-board-when-the-main-flips
  (t/is (map? (cg/run {:world [3 0 {:variants true :rich-variants true :text true :layout nil
                                    :layout-copies true :layout-children false}]
                       :ops [[:resize 5 0 0 0] [:add-child 0] [:structure 0 0 0] [:add-child 0] [:structure 8 4 0]
                             [:delete 8 0 0 0] [:delete 3] [:restore 3] [:transform 9 4 0 0]]}))))

(t/deftest ^:generative undoing-an-unmask-restores-a-turned-mask-within-the-bounds-tolerance
  (t/is (map? (cg/run {:world [2 1 {:variants true :rich-variants true :text true :layout nil
                                    :layout-copies true :layout-children false}]
                       :ops [[:add-child 0 0 0 0] [:add-child 0] [:structure 0 0 0] [:add-child 0] [:structure 0 0 0]
                             [:add-child 0 0 0 0] [:add-child 0] [:structure 14 1 0] [:rotate 15 0 0 0]
                             [:add-child 0] [:structure 0 3 0]]}))))

(t/deftest ^:generative a-bool-made-in-a-main-group-gives-the-copy-groups-its-bounds
  (t/is (map? (cg/run {:world [1 0 {:variants true :rich-variants true :text false :layout :flex
                                    :layout-copies false :layout-children false}]
                       :ops [[:delete] [:swap] [:add-child 1] [:structure] [:structure 4 0 1] [:structure 2 5 3]]}))))

(t/deftest ^:generative random-shape-structure-compositions
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/shape-structure-program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num coverage-programs)
    (println "Shape structure operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage cg/shape-structure-coverage-kinds))
          (pr-str (coverage-errors @coverage cg/shape-structure-coverage-kinds)))))

(t/deftest ^:generative random-grid-compositions
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/grid-program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num coverage-programs)
    (println "Grid operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage cg/grid-coverage-kinds))
          (pr-str (coverage-errors @coverage cg/grid-coverage-kinds)))))

(t/deftest ^:generative random-token-compositions
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/token-program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num coverage-programs)
    (println "Token operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage cg/token-coverage-kinds))
          (pr-str (coverage-errors @coverage cg/token-coverage-kinds)))))

(t/deftest ^:generative random-scale-compositions
  ;; scale programs run several times longer than the others; the gates draw more
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/scale-program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num 12)
    (println "Scale operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage cg/scale-coverage-kinds))
          (pr-str (coverage-errors @coverage cg/scale-coverage-kinds)))))

(t/deftest random-renames-leave-variant-management-to-its-own-operations
  (let [situation (cg/world [2 2 {:variants true}])
        file (tm/file situation)]
    (doseq [index (range (count (cg/tree situation)))
            :let [shape (:shape (cg/resolve-op situation {} [:edit index 2 1]))]]
      (t/is (not (:is-variant-container shape)))
      (t/is (nil? (:variant-id shape)))
      (t/is (nil? (get-in file [:data :components (:component-id shape) :variant-id]))))))

(t/deftest generated-library-world-has-remote-mains-and-local-copies
  (let [situation (cg/world [2 1 {:library true}])
        file (tm/file situation)
        libraries (tm/aux-files situation)
        remote (filter #(contains? libraries (:component-file (:shape %))) (cg/tree situation))]
    (t/is (= 1 (count libraries)))
    (t/is (seq remote))
    (t/is (every? :shape-ref (map :shape remote)))
    (t/is (not (contains? libraries (:id file))))))

(t/deftest ^:generative generated-library-update-main-checks-remote-and-local-inverses
  (let [program {:world [2 1 {:library true :variants true}]
                 :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                       [:undo] [:redo] [:sync 1]]}
        result (cg/run program)]
    (t/is (= 1 (get-in result [:executed :update-main])))
    (t/is (= 1 (get-in result [:executed :library-sync])))
    (t/is (= 1 (count (tm/aux-files (:situation result)))))))

(t/deftest ^:generative clearing-a-library-typography-in-a-copy-drops-its-reference
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true
                                    :stale-libraries true :layout nil :layout-item-margins false
                                    :grid-square false :library-depth 1 :library true
                                    :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 0 0 0 0] [:delete 10 0 0 0] [:swap 3 0 0 0]
                             [:library-text-style 0 8 1] [:delete 0 0 0 0] [:library-edit 0 0 0]
                             [:edit 0 1 1 2] [:library-sync] [:text-style 14 8 0 0]]}))))

(t/deftest ^:generative switching-a-copy-text-marked-with-an-unapplied-typography-holds-none
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library-variants true
                                    :stale-libraries true :layout nil :layout-item-margins false
                                    :grid-square false :library-depth 1 :library true
                                    :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:library-add-variant 0] [:library-sync] [:switch 3] [:library-text-style 11 8 1]
                             [:library-make-variant 20 0 0 0] [:nest 0 0 0 0] [:library-make-variant 0]
                             [:library-sync] [:switch 0] [:nest 12 0 0 0] [:text 12 15 1] [:nest 4 0 0 0]
                             [:library-text-style 19 0 1] [:library-delete 0 0 0 0]
                             [:library-variant-property 0 0 0 0] [:library-sync] [:switch 19]]}))))

(t/deftest ^:generative random-library-compositions
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/library-program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num coverage-programs)
    (println "Library operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage cg/library-kinds))
          (pr-str (coverage-errors @coverage cg/library-kinds)))))

(t/deftest ^:generative random-stale-library-compositions
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/stale-library-program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num coverage-programs)
    (println "Stale library operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage cg/stale-library-coverage-kinds #{:sync}))
          (pr-str (coverage-errors @coverage cg/stale-library-coverage-kinds #{:sync})))))

(t/deftest ^:generative random-library-dependency-compositions
  (let [coverage (atom {})
        failure (atom nil)]
    (smt/check!
     (smt/for [program cg/dependency-program-gen]
       (cg/check-program program coverage failure))
     :max-size 30
     :default-num coverage-programs)
    (println "Library dependency operation coverage:" (pr-str @coverage))
    (t/is (empty? (coverage-errors @coverage cg/dependency-kinds #{:sync}))
          (pr-str (coverage-errors @coverage cg/dependency-kinds #{:sync})))))

(t/deftest ^:generative update-main-moves-an-authored-swap-to-the-replaced-main-shape
  (let [result (cg/run {:world [2 1 {:library true :variants true}]
                        :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                              [:undo] [:redo] [:reset 0] [:sync 1]
                              [:switch 2 0 0 0] [:update-main 0 0 0 0]]})]
    (t/is (some #(contains? % :swap-group) (vals (:model result))))))

(t/deftest ^:generative swap-after-updating-a-rotated-main-is-already-fully-synced
  (t/is (map? (cg/run {:world [2 2 {:variants true :variant-diff false}]
                       :ops [[:edit 0 0 1 1] [:switch 0] [:switch 0] [:swap 0]
                             [:undo] [:redo] [:reset 0] [:edit 0 1 1 1]
                             [:update-main 0] [:sync 1] [:rotate 0 0 0 0]
                             [:update-main 0 0 0 0] [:swap 0 0 0 0] [:restore 0 0 0 0]]}))))

(t/deftest ^:generative update-main-after-deleting-a-swapped-main-keeps-the-model-in-step
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 1 0 0 0] [:delete 2 0 0 0] [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative detach-from-a-deleted-near-main-inherits-only-the-skipped-level
  (t/is (map? (cg/run {:world [3 2 {:text true :layout nil}]
                       :ops [[:add-child 0] [:remove-child 0] [:duplicate 0] [:nest 0]
                             [:delete 0] [:restore 0] [:text 0 0 1] [:text 1 1 1]
                             [:resize 0 0 2] [:rotate 0 0 0] [:reset 0]
                             [:edit 0 0 1 1] [:update-main 0] [:sync 1]
                             [:detach 0] [:undo] [:redo] [:delete 1 0 0 0]
                             [:detach 13 0 0 0]]}))))

(t/deftest ^:generative switch-keeps-root-geometry-inherited-through-a-near-main
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:rotate 0 0 0 0] [:switch 1 0 0 0]]}))))

(t/deftest ^:generative a-main-detach-removes-an-indirect-copys-invalid-swap
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 1 0 0 0] [:detach 0 0 0 0] [:delete 0 0 0 0]]}))))

(t/deftest ^:generative undo-after-a-main-child-add-and-root-rotation-is-fully-settled
  (t/is (map? (cg/run {:world [2 0 {:text true :layout nil}]
                       :ops [[:add-child 0] [:remove-child 0] [:duplicate 0] [:nest 0]
                             [:delete 0] [:restore 0] [:text 0 0 1] [:text 1 1 1]
                             [:resize 0 0 2] [:rotate 0 0 0] [:reset 0]
                             [:edit 0 0 1 1] [:update-main 0] [:sync 1]
                             [:detach 0] [:undo] [:redo] [:undo 0 0 0 0]
                             [:add-child 17 0 0 0] [:rotate 19 0 0 0] [:undo 0 0 0 0]]}))))

(t/deftest ^:generative resizing-a-copy-scales-a-child-through-its-authored-constraint
  (let [program   {:world [2 1 {:text true :text-styles true :layout nil}]
                   :ops [[:delete 0 0 0 0] [:style 5 9 1] [:resize 1 0 0 0]]}
        situation (:situation (cg/run program))
        file      (tm/file situation)
        page      (thf/current-page file)
        child     (:shape (first (filter #(= [2 0 0] (:path %)) (cg/tree situation))))
        expected  (oracle/expected-geometry file page (cf/libraries situation) child)]
    (t/is (= :scale (:constraints-v child)))
    (t/is (= #{:constraints-group} (:touched child)))
    ;; The parent shrinks from 100 to 80, so a scaled 50 child becomes 40.
    (t/is (gsh/close-attrs? :height 40 (:height expected) 0.01))
    (t/is (gsh/close-attrs? :height 40 (:height child) 0.01))))

(t/deftest ^:generative switching-to-an-equally-rotated-variant-adds-no-geometry-override
  ;; The swapped copy keeps a 45 degree turn, which the new variant main
  ;; already has after update-main; the switch result differs only by noise.
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :library true :rich-variants true :layout-children false
                                    :layout-copies true :text true}]
                       :ops [[:rotate 0 0 0 0] [:edit 0 0 1 1] [:update-main 0] [:delete 0]
                             [:restore 0] [:nest 0 0 0 0] [:swap 0 0 0 0] [:switch 0 0 0 0]]}))))

(t/deftest authored-sizes-tolerate-float-noise-but-reject-a-lost-size
  (let [expected {:width 100 :height 100 :rotation 45}
        copy     {:width 99.99999999988826 :height 99.99999999988826 :rotation 45}]
    (t/is (shadow/same-value? copy :geometry-group expected))
    (t/is (false? (shadow/same-value? (assoc copy :width 99.5) :geometry-group expected)))
    (t/is (false? (shadow/same-value? (assoc copy :rotation 45.001) :geometry-group expected)))))

(t/deftest ^:generative swapping-back-after-a-turned-swap-keeps-the-authored-size
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :rich-variants true :layout-children false
                                    :layout-copies true :text true}]
                       :ops [[:swap 16 0 0 0] [:rotate 1 0 0 0] [:delete 0 0 0 0] [:swap 11 0 0 0]]}))))

(t/deftest ^:generative updating-a-main-from-a-copy-turned-by-its-parent-keeps-the-main-unturned
  (let [program   {:world [2 2 {:text true :text-styles true :layout nil}]
                   :ops [[:rotate 6 0 0 0] [:nest 13 0 0 0] [:transform 0 0 0 13]
                         [:update-main 3 0 0 0] [:update-main 0 0 0 0]]}
        situation (:situation (cg/run program))
        rotation  #(-> (tm/shape-by-id situation (thi/id %)) :rotation (or 0) (mod 360))]
    ;; The nested copy inherits 45 degrees from its updated parent; its main
    ;; stays unturned and the copy keeps the turn it had.
    (t/is (mth/close? 0 (rotation :sync-random-0-outer-0) 0.01))
    (t/is (mth/close? 45 (rotation :sync-random-0-innercopy-1) 0.01))))

(t/deftest ^:generative a-pushed-swap-authors-the-constraints-of-its-old-position
  (let [program   {:world [2 0 {:variants true :text-styles true :layout nil :layout-item-margins false
                                :library true :rich-variants true :layout-children false
                                :layout-copies true :text true}]
                   :ops [[:style 12 7 7 0] [:nest 0 0 0 0] [:swap 8 0 0 0] [:edit 0 0 1 1] [:update-main 0]]}
        situation (:situation (cg/run program))
        outer     (tm/shape-by-id situation (thi/id :sync-variant-outer-0))
        pushed    (tm/shape-by-id situation (first (:shapes outer)))]
    ;; The old position authored fixed scroll; the new nested copy keeps it
    ;; against its own main, which does not scroll.
    (t/is (true? (:fixed-scroll pushed)))
    (t/is (contains? (:touched pushed) :constraints-group))))

(t/deftest ^:generative updating-a-main-from-a-resized-copy-turned-by-its-parent-keeps-its-turn
  ;; The nested copy authors only its size; its 45 degree turn still comes
  ;; from its parent, so update-main must not turn the main.
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :library true :rich-variants true :layout-children false
                                    :layout-copies true :text true}]
                       :ops [[:transform 6 15 0 0] [:resize 0 0 0 0] [:resize 2 0 0 0] [:resize 1 0 0 0]
                             [:edit 22 20 0 0] [:edit 11 0 1 1] [:update-main 11]]}))))

(t/deftest ^:generative minimum-size-transform-sync-shrunk-regression
  (t/is (map? (cg/run {:world [2 0 {:text true :layout nil}]
                       :ops [[:add-child 0] [:remove-child 0] [:duplicate 0] [:nest 0]
                             [:delete 0] [:restore 0] [:text 0 0 1] [:text 1 1 1]
                             [:resize 0 0 2] [:rotate 0 0 0] [:reset 0]
                             [:edit 0 0 1 1] [:update-main 0] [:sync 1]
                             [:detach 0] [:undo] [:redo] [:rotate 2 0 0 0]
                             [:resize 7 0 0 0] [:duplicate 0 0 0 0]]}))))

(t/deftest ^:generative detached-swapped-head-follows-its-own-component-without-position-overrides
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:duplicate 1 0 0 0] [:swap 13 0 0 0] [:detach 16 0 0 0]]}))))

(t/deftest ^:generative detaching-an-outer-copy-keeps-its-surviving-inner-swap
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 3 0 0 0] [:detach 3 0 0 0]]}))))

(t/deftest ^:generative pushed-swap-followed-by-nesting-undoes-exactly
  (t/is (map? (cg/run {:world [2 2 {:variants true :variant-diff false}]
                       :ops [[:edit 0 0 1 1] [:switch 0] [:switch 0] [:swap 0]
                             [:undo] [:redo] [:reset 0] [:edit 0 1 1 1]
                             [:update-main 0] [:sync 1] [:swap 0 0 0 0]
                             [:switch 1 0 0 0] [:update-main 0 0 0 0] [:nest 0 0 0 0]]}))))

(t/deftest ^:generative updating-a-rotated-outer-main-composes-authored-child-orientation
  (t/is (map? (cg/run {:world [2 0 {:text true :layout nil}]
                       :ops [[:add-child 0] [:remove-child 0] [:duplicate 0] [:nest 0]
                             [:delete 0] [:restore 0] [:text 0 0 1] [:text 1 1 1]
                             [:resize 0 0 2] [:rotate 0 0 0] [:reset 0]
                             [:edit 0 0 1 1] [:update-main 0] [:sync 1]
                             [:detach 0] [:undo] [:redo] [:duplicate 0 0 0 0]
                             [:resize 0 0 0 0] [:nest 0 0 0 0] [:rotate 4 0 0 0]
                             [:detach 3 0 0 0] [:update-main 4 0 0 0]]}))))

(t/deftest ^:generative swapping-main-subtrees-with-several-children-undoes-their-order
  (t/is (map? (cg/run {:world [2 2 {:variants true :variant-diff false}]
                       :ops [[:edit 0 0 1 1] [:switch 0] [:switch 0] [:swap 0]
                             [:undo] [:redo] [:reset 0] [:edit 0 1 1 1]
                             [:update-main 0] [:sync 1] [:add-child 1 0 0 0]
                             [:add-child 1 0 0 0] [:add-child 1 0 0 0]
                             [:swap 0 0 0 0] [:swap 0 0 0 0] [:text 0 0 0 0]]}))))

(t/deftest ^:generative updating-main-then-swapping-a-child-restores-parent-state
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 5 0 0 0] [:update-main 0 0 0 0] [:swap 13 0 0 0]]}))))

(t/deftest ^:generative pushed-variant-subtree-restores-its-main-parent-order
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:resize 0 0 0 0] [:duplicate 0 0 0 0]
                             [:switch 2 0 0 0] [:update-main 2 0 0 0]]}))))

(t/deftest ^:generative updating-a-duplicated-switched-copy-restores-the-main-order
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 1 0 0 0] [:duplicate 0 0 0 0]
                             [:update-main 0 0 0 0] [:redo 0 0 0 0]]}))))

(t/deftest ^:generative switching-a-detached-rotated-copy-keeps-its-resize
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:rotate 1 0 0 0] [:detach 1 0 0 0]
                             [:detach 2 0 0 0] [:resize 2 0 0 0] [:switch 2 0 0 0]]}))))

(t/deftest ^:generative minimum-size-parent-orientation-does-not-amplify-oracle-drift
  (t/is (map? (cg/run {:world [3 0 {:text true :layout nil}]
                       :ops [[:add-child 0] [:remove-child 0] [:duplicate 0] [:nest 0]
                             [:delete 0] [:restore 0] [:text 0 0 1] [:text 1 1 1]
                             [:resize 0 0 2] [:rotate 0 0 0] [:reset 0]
                             [:edit 0 0 1 1] [:update-main 0] [:sync 1]
                             [:detach 0] [:undo] [:redo] [:edit 4 0 0 0]
                             [:duplicate 3 0 0 0] [:nest 10 0 0 0] [:rotate 9 0 0 0]
                             [:update-main 7 0 0 0] [:delete 0 0 0 0]]}))))

(t/deftest ^:generative detaching-a-rotated-parent-inherits-geometry-in-the-copy-frame
  (t/is (map? (cg/run {:world [2 0 {:text true :layout nil}]
                       :ops [[:add-child 0] [:remove-child 0] [:duplicate 0] [:nest 0]
                             [:delete 0] [:restore 0] [:text 0 0 1] [:text 1 1 1]
                             [:resize 0 0 2] [:rotate 0 0 0] [:reset 0]
                             [:edit 0 0 1 1] [:update-main 0] [:sync 1]
                             [:detach 0] [:undo] [:redo] [:resize 0 0 0 0]
                             [:delete 0 0 0 0] [:rotate 0 0 0 0] [:detach 0 0 0 0]]}))))

(t/deftest detach-shadow-does-not-read-the-resulting-child-orientation
  (let [before {:root {:id :root :shapes [:child]}
                :child {:id :child :shape-ref :near :rotation 90}
                :near {:id :near :shape-ref :main :rotation 45}}
        after {:root {:id :root :shapes [:child]}
               :child {:id :child :shape-ref :main :rotation 0}}
        model (shadow/detach {:near {:geometry-group {:rotation 45}}} before after :root)]
    (t/is (= 90 (get-in model [:child :geometry-group :rotation])))
    (t/is (false? (shadow/same-value? (:child after) :geometry-group
                                      (get-in model [:child :geometry-group]))))))

(t/deftest switch-shadow-tolerates-main-size-noise-but-rejects-real-size-changes
  (doseq [[difference expected] [[1e-12 80] [1 nil]]]
    (let [main {:id :old :name "Board" :type :frame :width 100 :height 100 :rotation 0}
          copy (assoc main :id :copy :shape-ref :old :height 80 :parent-id :page)
          target (assoc main :id :new :height (+ 100 difference))
          result (shadow/swap {:copy {:geometry-group (shadow/values copy :geometry-group)}}
                              {:old main :copy copy}
                              {:new target :copy (assoc copy :shape-ref :new)}
                              :copy :old :new true)]
      (t/is (= expected (get-in result [:copy :geometry-group :height]))))))

(t/deftest switch-shadow-follows-authored-content-through-a-swapped-near-main
  (doseq [swapped? [false true]]
    (let [main    {:id :a :name "Board" :type :frame :main-instance true
                   :component-id :a-component :component-file :local :fills [:white]}
          before  {:a main
                   :b (assoc main :id :b :component-id :b-component)
                   :position (assoc main :id :position :main-instance false :shape-ref :b
                                    :component-id :b-component :fills [:blue])
                   :near (assoc main :id :near :main-instance false :shape-ref (if swapped? :position :a)
                                :parent-id :outer-main :fills [:green])
                   :parent {:id :parent :shape-ref :outer-main}
                   :copy (assoc main :id :copy :main-instance false :shape-ref :near
                                :parent-id :parent :fills [:green])}
          after   (assoc before :copy (assoc (:copy before) :component-id :b-component
                                             :fills [:wrong]))
          model   {:near (cond-> {:fill-group {:fills [:green]}}
                           swapped? (assoc :swap-group {}))
                   :position {:fill-group {:fills [:blue]}}}
          result  (shadow/swap model before after :copy :a :b true)
          expected (get-in result [:copy :fill-group])]
      (t/is (= [:green] (:fills expected)))
      (t/is (false? (shadow/same-value? (:copy after) :fill-group expected))))))

(t/deftest ^:generative switching-a-copy-of-a-swap-keeps-position-overrides-inherited
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 13 0 0 0] [:rotate 0 0 0 0] [:switch 2 0 0 0]]}))))

(t/deftest ^:generative rotated-swapped-head-keeps-its-position-anchor-with-a-different-content-size
  (t/is (map? (cg/run {:world [2 2 {:variants true :variant-diff false}]
                       :ops [[:edit 0 0 1 1] [:switch 0] [:switch 0] [:swap 0]
                             [:undo] [:redo] [:reset 0] [:edit 0 1 1 1] [:update-main 0]
                             [:sync 1] [:swap 17 0 0 0] [:resize 0 0 0 0] [:rotate 0 0 0 0]]}))))

(t/deftest pushed-swap-shadow-predicts-orientation-without-reading-the-new-child
  (let [before {:copy {:id :copy :shape-ref :main :shapes [:child]}
                :main {:id :main :rotation 0}
                :child {:id :child :parent-id :copy :component-id :target :shape-ref :position
                        :rotation 45 :width 100 :height 100}
                :target-main {:id :target-main :component-id :target :parent-id :page
                              :rotation 0 :width 100 :height 100}
                :page {:id :page :rotation 0}}
        after (-> before
                  (assoc-in [:child :shape-ref] :pushed)
                  (assoc :pushed (assoc (:target-main before) :id :pushed
                                        :shape-ref :target-main :parent-id :main)))
        model (shadow/update-main {:child {:swap-group {}}} before after :copy)
        expected (get-in model [:pushed :geometry-group])]
    (t/is (= 45 (:rotation expected)))
    (t/is (false? (shadow/same-value? (:pushed after) :geometry-group expected)))))

(t/deftest pushed-swap-shadow-leaves-out-the-turn-of-a-turned-copy-root
  (let [geometry {:width 100 :height 120 :rotation 45 :flip-x nil :flip-y nil :content-scale nil}
        before {:copy {:id :copy :shape-ref :main :component-root true :rotation 45 :shapes [:child]}
                :main {:id :main :component-root true :rotation 0}
                :child (merge {:id :child :parent-id :copy :component-id :target :shape-ref :position}
                              geometry)
                :target-main {:id :target-main :component-id :target :parent-id :page
                              :rotation 0 :width 100 :height 100}
                :page {:id :page :rotation 0}}
        after (-> before
                  (assoc-in [:child :shape-ref] :pushed)
                  (assoc :pushed (assoc (:target-main before) :id :pushed
                                        :shape-ref :target-main :parent-id :main)))
        model (shadow/update-main {:child {:swap-group {} :geometry-group geometry}} before after :copy)
        expected (get-in model [:pushed :geometry-group])]
    (t/is (= 0 (:rotation expected)))
    (t/is (= 120 (:height expected)))))

(t/deftest pushed-swap-shadow-leaves-out-the-flip-a-child-shows-from-its-flipped-copy
  (let [geometry {:width 50 :height 50 :rotation 0 :flip-x true :flip-y nil :content-scale nil}
        before {:copy {:id :copy :shape-ref :main :component-root true :flip-x true :shapes [:child]}
                :main {:id :main :component-root true}
                :child {:id :child :parent-id :copy :component-id :target :shape-ref :position
                        :flip-x true :shapes [:leaf]}
                :leaf (merge {:id :leaf :parent-id :child :shape-ref :position-leaf} geometry)
                :position {:id :position :component-id :target :shapes [:position-leaf]}
                :position-leaf {:id :position-leaf :parent-id :position}}
        after (-> before
                  (assoc-in [:child :shape-ref] :pushed)
                  (assoc-in [:leaf :shape-ref] :pushed-leaf)
                  (assoc :pushed {:id :pushed :component-id :target :shape-ref :position
                                  :parent-id :main :shapes [:pushed-leaf]}
                         :pushed-leaf {:id :pushed-leaf :shape-ref :position-leaf :parent-id :pushed}))
        model (shadow/update-main {:child {:swap-group {}} :leaf {:geometry-group geometry}}
                                  before after :copy)]
    (t/is (false? (get-in model [:pushed-leaf :geometry-group :flip-x])))
    (t/is (= 50 (get-in model [:pushed-leaf :geometry-group :width])))))

(t/deftest update-main-shadow-drops-the-main-typography-a-pushed-style-mixes
  (let [before {:copy {:id :copy :shape-ref :main :component-root true :shapes [:text]}
                :main {:id :main :component-root true :shapes [:main-text]}
                :text {:id :text :type :text :parent-id :copy :shape-ref :main-text :content :copy-content}
                :main-text {:id :main-text :type :text :parent-id :main :shape-ref :position
                            :content :main-content}
                :position {:id :position :type :text}}
        model  (shadow/update-main {:text {:text-content-family {:content :copy-content} :content-group {}}
                                    :main-text {:text-content-typography {:content :main-content}
                                                :text-content-size {:content :main-content}
                                                :content-group {}}}
                                   before before :copy)]
    (t/is (= {:content :copy-content} (get-in model [:main-text :text-content-typography])))
    (t/is (= {:content :copy-content} (get-in model [:main-text :text-content-family])))
    (t/is (= {:content :main-content} (get-in model [:main-text :text-content-size])))))

(t/deftest pushed-swap-shadow-predicts-content-without-reading-the-new-child
  (let [before {:copy {:id :copy :shape-ref :main :shapes [:child]}
                :main {:id :main}
                :child {:id :child :parent-id :copy :component-id :target
                        :fills [:white] :shapes [:leaf]}
                :leaf {:id :leaf :parent-id :child :fills [:white]}
                :position {:id :position :component-id :target :fills [:green]}
                :position-leaf {:id :position-leaf :fills [:green]}}
        after (-> before
                  (assoc-in [:child :shape-ref] :pushed)
                  (assoc-in [:leaf :shape-ref] :pushed-leaf)
                  (assoc :pushed {:id :pushed :component-id :target :shape-ref :position
                                  :parent-id :main :fills [:green]}
                         :pushed-leaf {:id :pushed-leaf :shape-ref :position-leaf
                                       :parent-id :pushed :fills [:green]}))
        model (shadow/update-main {:child {:swap-group {}}} before after :copy)]
    (doseq [id [:pushed :pushed-leaf]]
      (t/is (= {:fills [:white] :hide-fill-on-export nil} (get-in model [id :fill-group])))
      (t/is (false? (shadow/same-value? (get after id) :fill-group (get-in model [id :fill-group])))))))

(t/deftest ^:generative generated-library-pushed-swap-authors-content-against-its-new-position
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 2 0 0 0] [:edit 8 0 0 0] [:switch 0 0 0 0]
                             [:update-main 7 0 0 0]]}))))

(t/deftest ^:generative generated-library-swap-back-syncs-the-near-positions-overrides
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 15 0 0 0] [:duplicate 16 0 0 0] [:edit 8 0 0 0]
                             [:switch 4 0 0 0] [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative generated-library-move-restores-existing-component-nesting-on-undo
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 5 0 0 0] [:nest 8 0 0 0] [:nest 5 0 0 0]
                             [:restore 0 0 0 0]]}))))

(t/deftest ^:generative generated-library-authored-child-follows-its-parents-synced-turn
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:resize 0 0 0 0] [:switch 2 0 0 0] [:rotate 1 0 0 0]
                             [:remove-child 0 0 0 0]]}))))

(t/deftest switch-shadow-keeps-inherited-orientation-even-if-the-result-loses-it
  (let [before {:page {:id :page}
                :main-a {:id :main-a :parent-id :page :name "A" :rotation 45}
                :main-b {:id :main-b :parent-id :page :name "B" :rotation 0}
                :copy {:id :copy :parent-id :page :shape-ref :main-a :rotation 45}}
        after (assoc before :copy (assoc (:copy before) :shape-ref :main-b :rotation 0))
        model (shadow/swap {} before after :copy :main-a :main-b true)
        expected (get-in model [:copy :geometry-group])]
    (t/is (= 45 (:rotation expected)))
    (t/is (false? (shadow/same-value? (:copy after) :geometry-group expected)))))

(t/deftest switch-shadow-combines-carried-size-with-retained-orientation
  (let [before {:page {:id :page}
                :main-a {:id :main-a :parent-id :page :name "A" :width 100 :height 100 :rotation 45}
                :main-b {:id :main-b :parent-id :page :name "B" :width 100 :height 100 :rotation 0}
                :copy {:id :copy :parent-id :page :shape-ref :main-a
                       :width 100 :height 80 :rotation 90}}
        after (assoc before :copy (assoc (:copy before) :shape-ref :main-b :rotation 0))
        model (shadow/swap {:copy {:geometry-group (shadow/values (:copy before) :geometry-group)}}
                           before after :copy :main-a :main-b true)
        expected (get-in model [:copy :geometry-group])]
    (t/is (= 80 (:height expected)))
    (t/is (= 90 (:rotation expected)))
    (t/is (false? (shadow/same-value? (:copy after) :geometry-group expected)))))

(t/deftest ^:generative switch-keeps-retained-orientation-together-with-carried-size
  (t/is (map? (cg/run {:world [2 2 {:variants true :variant-diff false}]
                       :ops [[:edit 0 0 1 1] [:switch 0] [:switch 0] [:swap 0] [:undo] [:redo]
                             [:reset 0] [:edit 0 1 1 1] [:update-main 0] [:sync 1]
                             [:swap 0 0 0 0] [:delete 0 0 0 0] [:rotate 0 0 0 0]
                             [:nest 0 0 0 0] [:detach 0 0 0 0] [:update-main 0 0 0 0]
                             [:switch 0 0 0 0]]}))))

(t/deftest ^:generative switching-an-untouched-rotated-copy-survives-full-sync
  (t/is (map? (cg/run {:world [3 2 {:variants true :variant-diff false}]
                       :ops [[:edit 0 0 1 1] [:switch 0] [:switch 0] [:swap 0] [:undo] [:redo]
                             [:reset 0] [:edit 0 1 1 1] [:update-main 0] [:sync 1]
                             [:edit 11 0 0 0] [:rotate 2 0 0 0] [:nest 3 0 0 0] [:resize 3 0 0 0]
                             [:nest 3 0 0 0] [:swap 10 0 0 0] [:resize 3 0 0 0]
                             [:update-main 5 0 0 0] [:switch 0 0 0 0] [:detach 0 0 0 0]]}))))

(t/deftest ^:generative pushing-a-swap-keeps-the-orientation-inherited-from-its-position
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:rotate 0 0 0 0] [:swap 13 0 0 0] [:update-main 1 0 0 0]]}))))

(t/deftest ^:generative resizing-a-copy-of-an-empty-flex-main-keeps-layout-valid
  (t/is (map? (cg/run {:world [3 0 {:text true :layout :flex}]
                       :ops [[:add-child 0] [:remove-child 0] [:duplicate 0] [:nest 0]
                             [:delete 0] [:restore 0] [:text 0 0 1] [:text 1 1 1]
                             [:resize 0 0 2] [:rotate 0 0 0] [:reset 0]
                             [:edit 0 0 1 1] [:update-main 0] [:sync 1]
                             [:detach 0] [:undo] [:redo] [:remove-child 0 0 0 0]
                             [:reset 0 0 0 0] [:nest 0 0 0 0] [:resize 0 0 0 0]]}))))

(t/deftest ^:generative updating-a-main-after-successive-rotations-keeps-child-flips
  (t/is (map? (cg/run {:world [2 1]
                       :ops [[:rotate 1 0 0 0] [:rotate 1 0 1 0] [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative pushing-a-switched-child-uses-its-parents-pushed-frame
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 5 0 0 0] [:rotate 1 0 0 0] [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative generated-library-switch-keeps-overrides-from-a-deleted-near-main
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:delete 0 0 0 0] [:delete 3 0 0 0] [:resize 0 0 0 0]
                             [:delete 9 0 0 0] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-library-duplicate-refuses-an-expanding-component-branch
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 5] [:nest 8] [:duplicate 1]]}))))

(t/deftest ^:generative generated-library-parent-turn-settles-swapped-placement
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 2 0 0 0] [:resize 0 0 0 0] [:rotate 2 0 0 0]]}))))

(t/deftest ^:generative generated-library-restored-variant-syncs-its-converted-name
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:delete 3 0 0 0] [:delete 1 0 0 0] [:restore 7 0 0 0]
                             [:delete 1 0 0 0] [:restore 0 0 0 0]]}))))

(t/deftest ^:generative generated-library-switch-inherits-a-swapped-near-mains-authored-fill
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:edit 12 0 0 0] [:nest 10 0 0 0]
                             [:switch 7 0 0 0] [:switch 2 0 0 0]]}))))

(t/deftest ^:generative generated-library-reset-places-new-children-after-clearing-rotation
  (t/is (map? (cg/run {:world [2 1 {:library true :variants true}]
                       :ops [[:edit 0 0 1 2] [:update-main 0] [:library-sync]
                             [:undo] [:redo] [:reset 0] [:sync 1]
                             [:switch 1 0 0 0] [:rotate 1 0 0 0] [:duplicate 0 0 0 0]
                             [:reset 2 0 0 0] [:redo 0 0 0 0]]}))))

(t/deftest ^:generative generated-update-main-settles-a-turned-swapped-position
  (let [result (cg/run {:world [2 2 {:variants true :variant-diff false}]
                        :ops [[:edit 0 0 1 1] [:switch 0] [:switch 0] [:swap 0] [:undo] [:redo]
                              [:reset 0] [:edit 0 1 1 1] [:update-main 0] [:sync 1]
                              [:delete 8 0 0 0] [:swap 15 0 0 0] [:edit 14 0 0 0]
                              [:resize 4 0 0 0] [:resize 0 0 0 0] [:nest 4 0 0 0]
                              [:rotate 5 0 0 0] [:update-main 14 0 0 0] [:duplicate 0 0 0 0]]})]
    (t/is (pos? (get-in result [:executed :update-main] 0)))
    (t/is (pos? (get-in result [:executed :rotate] 0)))))

(t/deftest ^:generative generated-copy-child-made-absolute-keeps-its-own-layouts-place
  ;; the copy's own gap places its Rectangle, which stays there as absolute
  (let [result  (cg/run {:world [2 0 {:layout :grid :grid-square true :layout-children true :layout-copies true}]
                         :ops [[:style 2 11 1] [:style 6 35 1]]})
        objects (:objects (thf/current-page (tm/file (:situation result))))
        child   (some #(when (:layout-item-absolute %) %) (vals objects))]
    (t/is (:shape-ref child))
    (t/is (contains? (:touched child) :geometry-group))))

(t/deftest ^:generative generated-reset-shows-a-hidden-head-back-in-its-grid-cell
  ;; a detached grid holds a nested head its copy hid; the reset shows it
  ;; again, and the resize lays the grid out
  (let [result  (cg/run {:world [2 0 {:text true :text-styles true :layout :grid}]
                         :ops [[:nest 0 0 0 0] [:detach 1 0 0 0] [:style 1 1 1 1]
                               [:edit 1 1 1 :copy-head] [:reset 1] [:resize 1 0 0 0]]})
        objects (:objects (thf/current-page (tm/file (:situation result))))]
    (doseq [grid (filter #(= :grid (:layout %)) (vals objects))
            :let [in-cells (set (mapcat :shapes (vals (:layout-grid-cells grid))))]
            id (:shapes grid)
            :let [child (get objects id)]
            :when (not (or (:hidden child) (:layout-item-absolute child)))]
      (t/is (contains? in-cells id) (:name child)))))

(t/deftest ^:generative generated-moved-child-follows-its-nested-parent-shifted-by-a-main-layout
  ;; a child moved in a copy keeps its place in its nested parent copy, which
  ;; sync moves when a new child shifts the main's flex layout
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :library true
                                    :rich-variants true :layout-copies true :text true}]
                       :ops [[:transform 7 0 0 8] [:delete 0] [:restore 0] [:add-child 9 0 0 0]]}))))

(t/deftest ^:generative generated-reset-of-an-absolute-grid-head-gives-it-back-its-cell
  ;; a copy makes a nested head absolute and authors its grid's cells; the
  ;; reset takes the head back into the flow and into a cell
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :grid :library-depth 1 :library true :rich-variants true
                                    :layout-children true :library-text true :layout-copies true :text true}]
                       :ops [[:style 11 35 1] [:grid-direction 13 0 0 1] [:grid-cell 13 0 0 1] [:reset 14 0 0 0]]}))))

(t/deftest ^:generative generated-copy-child-hidden-from-its-own-layout-may-stay-in-place
  ;; the copy's own gap places its Rectangle, which the copy then hides
  (let [result  (cg/run {:world [2 0 {:layout :grid :grid-square true :layout-children true :layout-copies true}]
                         :ops [[:style 1 11 1] [:style 5 1 1]]})
        objects (:objects (thf/current-page (tm/file (:situation result))))
        child   (some #(when (:hidden %) %) (vals objects))]
    (t/is (:shape-ref child))
    (t/is (not (contains? (:touched child) :geometry-group)))))

(t/deftest ^:generative generated-reset-keeps-a-head-out-of-its-parents-unaccepted-turn
  ;; the base library widens a nested label, the dependent library turns
  ;; the card holding it; the consumer accepts only the first and resets the
  ;; label: it takes the new width upright, from its own corner
  (t/is (map? (cg/run {:world [2 0 {:library true :stale-libraries true :library-dependency true :library-text true}]
                       :ops [[:library-transform 3 1 4 0] [:library-transform 0 9 0 0]
                             [:library-accept 0 0 0 0] [:reset 9 0 0 0]]}))))

(t/deftest ^:generative generated-child-of-a-filling-copy-board-follows-its-margin
  ;; a board that fills its main's grid cell gets a margin in a copy: it
  ;; shrinks and moves, and its left-constrained child moves with it
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :rich-variants true :grid-empty true :layout-copies true :text true}]
                       :ops [[:style 0 29 1] [:style 1 10 1]]}))))

(t/deftest ^:generative generated-child-of-a-resized-filling-board-follows-it
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :flex :library-depth 1 :library true :rich-variants true
                                    :layout-children true :library-text true :layout-copies true :text true}]
                       :ops [[:nest 9 0 0 0] [:resize 6 0 0 0] [:style 6 30 1]]}))))

(t/deftest ^:generative generated-library-sync-keeps-another-librarys-pending-turn-out
  ;; a copy holds a component of the dependent library swapped into a slot
  ;; of the base library, which turns the slot; accepting the dependent
  ;; library leaves the base library's turn pending
  (t/is (map? (cg/run {:world [2 1 {:library true :stale-libraries true :library-dependency true :library-text true}]
                       :ops [[:swap 4 0 0 0] [:swap 9 0 0 0] [:library-transform 5 3 4 0] [:library-sync 0 0 0 0]]}))))

(t/deftest ^:generative generated-swap-to-a-board-without-grid-drops-a-copys-cell-override
  ;; a copy authors the cells of a nested grid head; its main swaps the head
  ;; for a component without grid, so the override has no grid to carry to
  (let [result  (cg/run {:world [2 0 {:variants true :text-styles true :layout :grid :grid-square true :library true
                                      :rich-variants true :layout-copies true :text true}]
                         :ops [[:swap 5 0 0 0] [:grid-direction 1 0 0 1] [:grid-cell 1 0 0 1] [:swap 0 0 0 0]]})
        objects (into {} (mapcat cf/object-trees) (vals (cf/all-files (:situation result))))]
    (doseq [shape (vals objects)
            :when (not= :grid (:layout shape))]
      (t/is (empty? (:layout-grid-cells shape)) (:name shape))
      (t/is (not (contains? (:touched shape) :layout-grid-cells)) (:name shape)))))

(t/deftest ^:generative generated-detach-in-a-stale-file-drops-a-child-the-library-removed
  ;; the library removes a child of a component nested in another; a stale
  ;; file detaches a copy of the outer one, so the nested copy's child has
  ;; no main left in the loaded library and becomes a plain shape
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :library-depth 1 :library true :rich-variants true :library-text true
                                    :layout-copies true :text true}]
                       :ops [[:library-remove-child 0 0 0 0] [:detach 13 0 0 0]]}))))

(t/deftest ^:generative generated-update-main-pushes-a-swap-in-its-mains-orientation
  ;; a nested copy turned with the main that holds it swaps a child and
  ;; pushes it into its own unturned main, which takes it unturned
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:swap 6 0 0 0] [:transform 17 3 0 0] [:swap 9 0 0 0] [:edit 0 0 1 1] [:update-main 0]]}))))

(t/deftest ^:generative generated-library-sync-keeps-what-a-reset-took-inside-a-swap
  ;; a copy of the dependent library swaps in a base component; a reset
  ;; inside the swap takes a pending base move, which accepting the
  ;; dependent library keeps
  (t/is (map? (cg/run {:world [2 0 {:library true :stale-libraries true :library-dependency true :library-text true}]
                       :ops [[:swap 27 0 0 0] [:library-transform 3 0 4 1] [:edit 6 1 1 :copy-head] [:reset 6]
                             [:library-edit 0 0 0] [:edit 0 1 1 2] [:library-sync]]}))))

(t/deftest ^:generative generated-sync-reflows-a-swapped-head-that-fills-its-layout
  ;; a board swapped into a flex slot is set to fill, which shrinks it and
  ;; its icon; a full sync gives both their main's size and the reflow
  ;; shrinks them again
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :layout :flex :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:swap 6 0 0 0] [:swap 11 0 0 0] [:style 0 29 1]]}))))

(t/deftest ^:generative generated-reset-under-a-stale-mirrored-main-keeps-a-consistent-rotation
  ;; the library turns and flips an outer component; a file that has not
  ;; accepted it resets a nested head of an unturned copy, which keeps a
  ;; rotation its transform agrees with
  (t/is (map? (cg/run {:world [2 1 {:library true :stale-libraries true :library-dependency true :library-text true}]
                       :ops [[:library-transform 2 3 4 0] [:library-delete 0] [:library-sync] [:library-restore 0]
                             [:library-sync] [:library-undo 0 0 0 0] [:library-transform 16 4 4 0]
                             [:edit 17 1 1 :copy-head] [:reset 17]]}))))

(t/deftest ^:generative generated-turned-fill-copy-skews-the-grid-children-it-holds
  ;; a copy filling a main's grid cell is turned 45 degrees; the cell skews
  ;; it, and the children of its nested grid skew with it, as a sync places
  ;; them
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :rich-variants true
                                    :layout-children true :grid-empty true :layout-copies true :text true}]
                       :ops [[:style 4 29 1] [:detach 0 0 0 0] [:rotate 5 0 0 0]]}))))

(t/deftest ^:generative generated-resized-main-keeps-a-turned-copy-at-its-first-corner
  ;; a main is narrowed while a copy of it is turned by a detached parent;
  ;; the copy keeps its first corner, and a child it overrides keeps its
  ;; place against it
  (t/is (map? (cg/run {:world [2 2 {:text true :text-styles true}]
                       :ops [[:detach 6 0 0 0] [:delete 0] [:restore 0] [:duplicate 2 0 0 0] [:edit 0 0 0 0]
                             [:transform 8 0 0 2] [:delete 0 0 0 0] [:rotate 8 0 0 0] [:delete 0] [:restore 0]
                             [:edit 7 0 1 1] [:update-main 7] [:transform 7 7 0 0]]}))))

(t/deftest ^:generative generated-turned-swap-of-another-size-keeps-the-corner-of-its-position
  ;; a nested head switched to a wider variant is turned 45 degrees with the
  ;; chain of copies it is in; it keeps the corner of its narrower position,
  ;; and a reset lands on it
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:switch 6 0 0 0] [:rotate 0 0 0 0] [:reset 5 0 0 0]]}))))

(t/deftest ^:generative generated-switch-to-a-turned-variant-keeps-the-orientation-of-its-position
  ;; a nested head whose position in the enclosing main has a resize override
  ;; switches to a variant turned 45 degrees; it keeps the orientation of its
  ;; position, which sync gives it, so it has no geometry override
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :variant-diff false :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:transform 3 3 0 0] [:resize 0 0 0 0] [:switch 4 0 0 0]]}))))

(t/deftest ^:generative generated-full-settle-reflows-a-switched-head-that-fills-its-layout
  ;; a switched head fills a flex main; settling every component writes its
  ;; main's width, which the reflow replaces with the one the flex gives it
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :layout :flex :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:swap 6 0 0 0] [:swap 10 0 0 0] [:switch 0 0 0 0] [:style 0 29 1]
                             [:edit 0 0 1 1] [:update-main 0]]}))))

(t/deftest ^:generative generated-switch-of-a-moved-child-carries-no-size
  ;; a moved child keeps its old main's size, 50.0 against the new main's
  ;; 50; a switch carries no geometry for it
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :library-depth 1 :library true :rich-variants true :library-text true
                                    :layout-copies true :text true}]
                       :ops [[:transform 0 0 0 2] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-switch-in-a-turned-main-keeps-the-first-corner
  ;; a head in a main turned 45 degrees switches to a wider variant; it
  ;; keeps its first corner, as its copies do through sync
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :library-depth 1 :library true :rich-variants true :library-text true
                                    :layout-copies true :text true}]
                       :ops [[:rotate 1 0 0 0] [:switch 3 0 0 0]]}))))

(t/deftest ^:generative generated-copy-moved-out-of-a-layout-loses-its-margins-without-an-override
  ;; a copy whose margin type a reset kept is nested out of its flex parent;
  ;; leaving the layout clears its margins, which is no override
  (t/is (map? (cg/run {:world [2 1 {:text true :text-styles true :layout :flex :layout-children true}]
                       :ops [[:remove-child 0 0 0 0] [:nest 0 0 0 0] [:style 2 27 1]
                             [:edit 0 1 1 :copy-head] [:reset 0] [:nest 0 0 0 0]]}))))

(t/deftest ^:generative generated-nest-refuses-a-loop-through-a-switched-copy
  ;; a copy whose nested head was switched away from Board is nested into
  ;; Board's main; the main of that head still holds a Board, which a reset
  ;; brings back, so the nest would loop
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:switch 3 0 0 0] [:nest 9 0 0 0] [:edit 7 1 1 :copy-head] [:reset 7]]}))))

(t/deftest ^:generative generated-copy-with-its-own-geometry-keeps-children-of-a-main-set-to-fill
  ;; a nested copy made absolute in a copy keeps its size when its main is
  ;; set to fill a grid; its children stay where the copy has them
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :rich-variants true :grid-empty true :layout-copies true :text true}]
                       :ops [[:style 1 35 1] [:style 0 29 1]]}))))

(t/deftest ^:generative generated-restyled-copy-text-drops-its-library-typography
  ;; resizing the letters of a copy text styled by a library typography
  ;; drops the whole reference, its file included, as the design panel does
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :library-depth 2 :library true :rich-variants true :library-text true
                                    :layout-copies true :text true}]
                       :ops [[:library-text-style 0 8 1] [:library-edit 0 0 0] [:edit 0 1 1 2]
                             [:library-sync] [:text 10 7 1]]}))))

(t/deftest ^:generative generated-grid-direction-in-a-copy-fixes-cells-after-a-manual-one
  ;; a copy grid turned to flow by columns meets its manual cell before an
  ;; auto one that holds a shape; the layout makes that one manual
  (t/is (map? (cg/run {:world [2 0 {:text true :text-styles true :layout :grid :layout-children true
                                    :grid-square true}]
                       :ops [[:remove-child 1 0 0 0] [:add-child 1 0 0 0] [:grid-direction 0 0 1 1]
                             [:grid-cell 0 0 0 1]]}))))

(t/deftest ^:generative generated-duplicate-of-a-stale-copy-is-stale-too
  ;; undoing a library sync leaves its copies on the older library; a
  ;; duplicate of one copies its values, which follow that version too
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :library-depth 1 :library true :rich-variants true :library-text true
                                    :layout-copies true :text true}]
                       :ops [[:library-edit 2 0 0] [:edit 2 1 1 2] [:library-sync] [:undo 0 0 0 0]
                             [:duplicate 15 0 0 0]]}))))

(t/deftest ^:generative generated-detached-copy-keeps-the-text-it-shows
  ;; a copy text that overrides its family drops the typography its main
  ;; applies; detaching its parent copy keeps that text as it is
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:text-style 25 0 1] [:duplicate 9 0 0 0] [:delete 0 0 0 0] [:nest 15 0 0 0]
                             [:text-style 18 8 1] [:duplicate 1 0 0 0] [:detach 18 0 0 0]]}))))

(t/deftest ^:generative generated-reset-nested-head-keeps-the-size-its-resized-parent-gives
  ;; a copy taller than its main scales a nested head set to scale
  ;; vertically; resetting the head keeps the size that sync gives it
  (t/is (map? (cg/run {:world [2 0 {:text true :text-styles true :layout :grid :grid-empty true}]
                       :ops [[:resize 0 0 0 0] [:nest 20 0 0 0] [:style 9 9 1] [:edit 20 1 1 :copy-head]
                             [:reset 20]]}))))

(t/deftest ^:generative generated-copy-grid-with-its-own-cells-follows-their-flow
  ;; a copy with its own cells, pushed to its main grid flowing by columns,
  ;; orders the children of both as those cells flow
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :grid-square true :rich-variants true :layout-children true
                                    :layout-copies true :text true}]
                       :ops [[:grid-direction 0 0 0 1] [:grid-cell 0 0 0 1] [:grid-direction 0 0 15 0]
                             [:edit 3 0 1 1] [:update-main 3] [:style 1 11 0 0]]}))))

(t/deftest ^:generative generated-turned-head-set-to-fill-takes-its-size-from-the-layout
  ;; a nested head turned 45 degrees in a flex main is set to fill; the
  ;; layout resizes it along the main's axis, which sets both its sizes
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :flex :library-depth 1 :library true :rich-variants true
                                    :library-text true :layout-copies true :text true}]
                       :ops [[:rotate 5 0 0 0] [:style 8 29 1]]}))))

(t/deftest ^:generative generated-removed-flex-child-reflows-its-layout
  ;; a child removed from a flex main closes the gap it leaves in the main
  ;; and its copies, so a later move of a copy child keeps its place
  (t/is (map? (cg/run {:world [2 0 {:text true :text-styles true :layout :flex :layout-children true}]
                       :ops [[:remove-child 1 0 0 0] [:transform 0 0 0 2]]}))))

(t/deftest ^:generative generated-copy-nested-in-a-flex-main-takes-its-place-in-the-layout
  ;; a copy nested into a flex main takes its place in that layout, in the
  ;; main and its copies, so a later move of one of those keeps it there
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :variant-diff false
                                    :rich-variants true :layout-copies true :text true}]
                       :ops [[:nest 6 0 0 0] [:transform 10 0 0 3]]}))))

(t/deftest ^:generative generated-copy-synced-to-a-gridless-swap-drops-its-own-cells
  ;; a main swaps a nested grid copy for a gridless one; syncing only that
  ;; component turns the copy with its own cells gridless, which drops them
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout :grid :library true
                                    :rich-variants true :layout-copies true :text true}]
                       :ops [[:swap 5 0 0 0] [:grid-cell 8 0 0 0] [:swap 0 0 0 0] [:sync 3 0 0 0]]}))))

(t/deftest ^:generative generated-flipped-copy-may-store-the-opposite-turn
  ;; under one flip, a turn before or after the flip stores opposite turns
  ;; for the same placement, so a synced copy of a turned and flipped main
  ;; keeps the turn it authored in either form
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :grid :library-depth 2 :library true :rich-variants true
                                    :library-text true :grid-empty true :layout-copies true :text true}]
                       :ops [[:transform 5 9 0 13] [:library-transform 7 4 4 0] [:library-edit 0 0 0]
                             [:edit 0 1 1 2] [:library-sync]]}))))

(t/deftest ^:generative generated-copy-text-with-its-own-family-and-weight-keeps-its-variant
  ;; a copy text sets its own family and the weight its main then takes too;
  ;; a later sync keeps the variant its own family names for that weight
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:nest 0 0 0 0] [:text-style 0 1 1] [:duplicate 0 0 0 0]
                             [:update-main 1 0 0 0] [:text-style 0 0 1]]}))))

(t/deftest ^:generative generated-resized-copy-in-a-turned-board-pushes-its-own-turn
  ;; a copy turned with a board that is detached and then resized pushes its
  ;; size to its main but not the board's turn, which sync gives it back
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:rotate 15 0 0 0] [:detach 15 0 0 0] [:delete 5] [:restore 5]
                             [:resize 14 0 0 0] [:edit 3 0 1 1] [:update-main 3]]}))))

(t/deftest ^:generative generated-switched-copy-keeps-its-childs-flip
  ;; a copy child flipped horizontally keeps its flip over a variant switch
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :library-depth 1 :library true :rich-variants true :library-text true
                                    :layout-copies true :text true}]
                       :ops [[:transform 0 4 0 2] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-turned-copy-child-set-to-fill-takes-both-layout-sizes
  ;; a copy child turned 45 degrees in a flex main fills its parent's width,
  ;; which resizes it along the parent's axes and so changes both its sizes
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :library true
                                    :rich-variants true :layout-copies true :text true}]
                       :ops [[:rotate 6 0 0 0] [:style 4 29 1]]}))))

(t/deftest ^:generative generated-copy-grid-with-its-own-direction-pins-a-new-main-child
  ;; a copy grid flowing by columns pins the main's new child in its row-order
  ;; cell, since its own flow would move the child out of that cell
  (t/is (map? (cg/run {:world [2 0 {:text true :text-styles true :layout :grid :grid-square true}]
                       :ops [[:grid-direction 0 0 1 1] [:grid-cell 0 0 3 1] [:add-child 4 0 0 0]]}))))

(t/deftest ^:generative generated-restored-main-reflows-its-copies-layouts
  ;; restoring a flex main syncs its copies, and the layout places again a
  ;; copy child with its own margin, so a later move of it overrides nothing
  (t/is (map? (cg/run {:world [2 0 {:text true :text-styles true :layout :flex :layout-children true}]
                       :ops [[:style 3 10 1] [:delete 4] [:restore 4] [:transform 0 0 0 7]]}))))

(t/deftest ^:generative generated-single-line-flex-set-to-space-between-lays-out
  ;; aligning the content of a one-line wrapped flex main by space-between
  ;; leaves no gap to share between its lines
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout :flex :library true
                                    :rich-variants true :layout-copies true :text true}]
                       :ops [[:style 0 23 18 0]]}))))

(t/deftest ^:generative generated-detached-copy-child-with-its-own-constraint-stays-in-place
  ;; a nested copy child with its own center constraint keeps its place when
  ;; the copy around it is detached, as an override of its new main, and a
  ;; later sync leaves it there
  (t/is (map? (cg/run {:world [2 2 {:text true :text-styles true}]
                       :ops [[:style 8 9 3 1] [:resize 2 0 0 0] [:detach 3 0 0 0]]}))))

(t/deftest ^:generative generated-turned-main-keeps-a-flipped-copys-rotation-consistent
  ;; a main turned 45 degrees turns the subtree of a flipped copy; a mirrored
  ;; child stores the rotation its transform and flip decompose into
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :variant-diff false
                                    :rich-variants true :layout-copies true :text true}]
                       :ops [[:rotate 3 0 5 0] [:duplicate 0 0 0 0] [:duplicate 0 0 0 0]
                             [:transform 5 4 0 4] [:rotate 0 0 0 0]]}))))

(t/deftest ^:generative generated-copy-child-override-keeps-its-constraint-when-sync-turns-and-resizes-its-parent
  ;; a copy child moved on its own stays at its distance from the top of its
  ;; parent when an update main turns the parent back and shrinks it
  (t/is (map? (cg/run {:world [2 0 {:text true :text-styles true}]
                       :ops [[:resize 2 0 0 0] [:detach 3 0 0 0] [:detach 11 0 0 0] [:rotate 10 0 0 0]
                             [:update-main 0 0 0 0] [:transform 0 0 0 12] [:update-main 7 0 0 0]]}))))

(t/deftest ^:generative generated-flipped-copies-compare-either-sign-of-their-turn
  ;; normal sync and a full sync may store opposite turns for the same
  ;; mirrored transform; both describe one design
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :variant-diff false
                                    :rich-variants true :layout-copies true :text true}]
                       :ops [[:rotate 1 0 0 0] [:swap 1 0 0 0] [:swap 1 0 0 0] [:switch 3 0 0 0]
                             [:transform 1 4 0 0]]}))))

(t/deftest ^:generative generated-detach-around-a-removed-library-child-leaves-it-plain-until-accepted
  ;; detaching a stale consumer copy unlinks a child whose library main was
  ;; removed; undoing the removal in the library leaves it plain until the
  ;; consumer accepts the library
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :library-depth 1 :library true :rich-variants true :library-text true
                                    :layout-copies true :text true}]
                       :ops [[:library-delete 0 0 0 0] [:library-restore 0 0 0 0] [:library-remove-child 3 0 0 0]
                             [:detach 11 0 0 0] [:library-undo] [:library-redo]]}))))

(t/deftest ^:generative generated-swap-brings-its-size-to-a-copy-child-with-its-own-constraint
  ;; a copy child with its own scale constraint takes the size of the
  ;; component its main swaps it for, as the other copies do
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library true
                                    :rich-variants true :layout-copies true :text true}]
                       :ops [[:style 24 8 1] [:swap 2 0 0 0] [:edit 3 0 1 1] [:update-main 3]
                             [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative generated-flipped-copy-child-may-store-another-rotation-for-its-transform
  ;; a flipped copy child turned and resized by an update main, and a copy
  ;; child under a flipped parent after a library sync, keep the corners of
  ;; their expected transform; the rotation each stores for it is not checked
  (t/is (map? (cg/run {:world [2 0 {:text true :text-styles true}]
                       :ops [[:resize 2 0 0 0] [:detach 3 0 0 0] [:detach 11 0 0 0] [:rotate 10 0 0 0]
                             [:rotate 10 0 0 0] [:update-main 0 0 0 0] [:transform 0 4 0 12]
                             [:update-main 7 0 0 0]]})))
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :library-depth 1 :library true :rich-variants true :library-text true
                                    :layout-copies true :text true}]
                       :ops [[:library-transform 0 3 4 0] [:swap 12 0 0 0] [:transform 10 11 0 3]
                             [:library-transform 0 5 4 1] [:library-edit 0 0 0] [:edit 0 1 1 2] [:library-sync]]}))))

(t/deftest ^:generative generated-detached-switched-head-keeps-its-own-size-at-a-moved-place
  ;; a switched head linked by a detach to a moved position main keeps that
  ;; place with the size of its own variant
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:switch 9 0 0 0] [:transform 0 0 0 8] [:detach 3 0 0 0]]}))))

(t/deftest ^:generative generated-pushed-switch-takes-the-place-its-copy-authored
  ;; a switched head pushed into a copy in a main takes the place the copy
  ;; child it replaces had moved to, as its own geometry
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :variant-diff false :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:delete 5 0 0 0] [:switch 3 0 0 0] [:transform 0 0 0 3] [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative generated-switched-head-in-a-turned-main-inherits-its-turn
  ;; a resized nested head of a turned main switches to a variant of
  ;; another size; it takes that size, and the turn its parent gives it is
  ;; not an override
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:resize 3 0 0 0] [:duplicate 0 0 0 0] [:transform 1 2 0 0] [:rotate 3 0 0 0]
                             [:update-main 4] [:nest 4 0 0 0] [:delete 5] [:resize 1 0 1 0] [:switch 3 0 0 0]]}))))

(t/deftest ^:generative generated-half-turn-of-a-flipped-copy-child-authors-its-turn
  ;; a half turn of a flipped copy child stores a rotation that reads like
  ;; its old one under the flip, while its corners turn
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :variant-diff false :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:rotate 0 0 5 0] [:transform 0 4 0 3] [:update-main 1 0 0 0] [:rotate 0 0 3 0]]}))))

(t/deftest ^:generative generated-switch-keeps-a-moved-copy-child-in-place-as-its-own
  ;; a copy child of a copy moved and switched to another variant keeps the
  ;; moved place as its own geometry
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:nest 4 0 0 0] [:transform 1 0 0 3] [:switch 3 0 0 0]]}))))

(t/deftest ^:generative generated-pushed-swap-of-a-main-child-keeps-its-own-size
  ;; a swap pushed into a main replaces a resized nested copy that the main
  ;; holds directly; the new nested copy keeps the size of its own component
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:swap 23 0 0 0] [:resize 0 0 0 0] [:edit 3 0 1 1] [:update-main 3]]}))))

(t/deftest ^:generative generated-switch-keeps-the-inherited-turn-of-a-copy-child
  ;; a copy child of a turned copy, whose position main is resized, keeps
  ;; the turn it inherits through a switch without an override
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :variant-diff false :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:resize 0 0 0 0] [:rotate 1 0 0 0] [:switch 4 0 0 0]]}))))

(t/deftest ^:generative generated-reflow-of-a-copy-grid-keeps-its-cells-inherited
  ;; a copy child switched to a hidden variant leaves its grid cell; the
  ;; layout reflow reassigns the copy grid's cells without authoring them
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                    :rich-variants true :layout-copies true :text true}]
                       :ops [[:nest 6 0 0 0] [:style 8 1 1] [:switch 4 0 0 0]]}))))

(t/deftest ^:generative generated-reset-in-a-reversed-flex-copy-stays-with-its-parent
  ;; a copy inside a nested copy that a resized, reversed flex copy places
  ;; elsewhere than its main is reset beside that parent
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout :flex :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:edit 18 0 0 0] [:delete 0 0 0 0] [:edit 3 0 1 1] [:update-main 3] [:update-main 0 0 0 0]
                             [:resize 6 0 0 0] [:nest 16 0 0 0] [:swap 16 0 0 0] [:detach 2 0 0 0] [:style 8 20 2 0]
                             [:reset 13 0 0 0]]}))))

(t/deftest ^:generative generated-switch-keeps-the-layout-item-override-it-carries
  ;; a nested copy in a main with its own layout item margin keeps the
  ;; margin through a switch, and the override that authors it
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout :flex :variant-diff false :rich-variants true
                                    :layout-children true :layout-copies true :text true}]
                       :ops [[:delete 6 0 0 0] [:swap 20 0 0 0] [:nest 7 0 0 0] [:style 13 27 1] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-pushed-resize-under-a-turned-copy-root-turns-once
  ;; update-main pushes a turned copy root and a resized copy child; the
  ;; main child takes the main's new turn once
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :variant-diff false :rich-variants true
                                    :layout-children true :layout-copies true :text true}]
                       :ops [[:transform 10 1 0 2] [:rotate 7 0 0 0] [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative generated-switch-in-a-turned-copy-keeps-a-turn-its-near-main-authors
  ;; a copy child inherits the turn of its turned near main and of its
  ;; turned copy parent; a switch keeps that authored turn as an override
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library true :rich-variants true
                                    :layout-copies true :text true}]
                       :ops [[:rotate 1 0 0 0] [:rotate 0 0 0 0] [:switch 3 0 0 0]]}))))

(t/deftest ^:generative generated-switch-resizes-a-kept-size-with-its-board
  ;; a copy child widens itself in a wide variant board; a switch to a
  ;; narrower variant resizes that size through the child's constraints
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:switch 0 0 0 0] [:transform 0 1 0 7] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-swap-keeps-a-moved-copy-child-in-place-as-its-own
  ;; a copy child of a copy moved and swapped for another component keeps
  ;; the moved place as its own geometry
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:text 14 0 0 0] [:nest 0 0 0 0] [:transform 0 0 0 18] [:swap 12 0 0 0]]}))))

(t/deftest ^:generative generated-update-main-resizes-a-main-childs-own-size-through-its-constraints
  ;; a main's nested copy authors its size and scales vertically; a copy
  ;; of that main pushes a new height, which resizes the nested copy with it
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:resize 1 0 0 0] [:delete 0] [:restore 0] [:style 1 9 1] [:resize 0 0 0 0]
                             [:update-main 1 0 0 0]]}))))

(t/deftest ^:generative a-swapped-minimum-size-head-takes-the-first-corner-of-its-turned-place
  ;; a 0.01 px head swapped into a turned copy; its transform is noisy at
  ;; that size, and it still takes the first corner of the place it fills
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square true :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 5 0 0 0] [:swap 4 0 0 0] [:nest 0 0 0 0] [:duplicate 1 0 0 0]
                             [:rotate 1 0 0 0] [:resize 1 0 0 0] [:rotate 4 0 2 0] [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative generated-update-main-keeps-the-mains-size-over-a-size-a-constraint-keeps
  ;; a copy child keeps its size through its own scale constraint while its
  ;; main, a main's nested copy, takes a height of 80; update main pushes
  ;; the constraint and the main keeps its 80
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:style 16 8 1] [:edit 11 11 0 0] [:resize 0 0 0 0] [:update-main 4 0 0 0]]}))))

(t/deftest ^:generative generated-switch-turns-a-carried-size-with-the-heads-kept-turn
  ;; the old variant main is turned, so its copy inherits the turn and keeps
  ;; it on switch; a widened copy child carries its size and turns with it
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 0] [:restore 0] [:transform 0 15 0 0] [:transform 0 1 0 17]
                             [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-detach-keeps-the-size-a-copy-constraint-keeps
  ;; a copy child keeps its size through its own scale constraint while the
  ;; main link it refers to authors a height; a detach of the copy around it
  ;; keeps the size it shows
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:style 16 8 1] [:resize 0 0 0 0] [:detach 1 0 0 0]]}))))

(t/deftest ^:generative generated-detach-keeps-the-turn-a-swapped-head-had-from-its-position
  ;; a swapped head turned by its position becomes a copy root of its own
  ;; unturned component when its copy root is detached; it keeps the turn
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:swap 15 0 0 0] [:nest 7 0 0 0] [:edit 3 0 1 1] [:update-main 3]
                             [:text-style 18 0 1] [:duplicate 0 0 0 0] [:nest 15 0 0 0] [:switch 6 0 0 0]
                             [:rotate 19 0 0 0] [:detach 3 0 0 0]]}))))

(t/deftest ^:generative generated-turned-fill-child-of-a-grid-settles
  ;; a grid main's child board fills its width and is turned 45 degrees
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :grid :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children true :library-text true
                                    :grid-empty true :layout-copies true :text true}]
                       :ops [[:style 13 29 1] [:rotate 5 0 0 0]]}))))

(t/deftest ^:generative generated-detach-leaves-a-nested-copy-that-only-takes-its-parents-turn
  ;; a turned copy root is detached; its nested copy, whose main sits at the
  ;; root of its page, only shows the turn of its now plain parent
  (t/is (map? (cg/run {:world [2 2 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:delete 0] [:restore 0] [:undo 0 0 0 0] [:delete 11] [:restore 11]
                             [:delete 1 0 0 0] [:delete 3 0 0 0] [:rotate 4 0 0 0] [:detach 11 0 0 0]]}))))

(t/deftest ^:generative generated-switch-does-not-carry-the-turn-a-child-takes-from-its-copy
  ;; a turned copy's child is moved and the copy switches: the child's turn
  ;; comes from the copy, so the switch carries no geometry override
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:rotate 0 0 0 0] [:transform 0 0 0 2] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-switch-keeps-a-flipped-heads-first-corner
  ;; both variant mains are flipped; a flipped nested copy switches to the
  ;; wider variant and keeps its first corner, its top right
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:transform 1 4 0 0] [:delete 5 0 0 0] [:delete 0] [:restore 0]
                             [:transform 1 4 0 0] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-move-of-a-resized-nested-copy-in-a-main-keeps-its-size-only
  ;; a main's nested copy is resized, then moved; its place in the main is
  ;; not an override, so only its size is expected
  (t/is (map? (cg/run {:world [2 2 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:resize 1 0 0 0] [:transform 1 0 0 4]]}))))

(t/deftest ^:generative generated-turning-a-grid-turns-its-fill-child-rigidly
  ;; a grid copy whose child fills its width is turned 45 degrees: the child
  ;; turns with it, unskewed, as a full sync places it
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :grid :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children true :library-text true
                                    :grid-empty true :layout-copies true :text true}]
                       :ops [[:style 13 29 1] [:rotate 6 0 0 0]]}))))

(t/deftest ^:generative generated-update-main-turns-a-pushed-child-once
  ;; an update main turns a main's nested board and pushes its absolute
  ;; child with the turn it already shows; the child is not turned again
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:style 7 35 1] [:rotate 6 0 0 0] [:update-main 3 0 0 0] [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative generated-switch-finds-the-main-of-a-copy-in-a-swapped-copy
  ;; a switch of a nested copy inside a swapped copy, itself inside a copy of
  ;; a deleted component, carries its child's text override from the main
  ;; the swapped copy holds
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 6 0 0 0] [:text 6 0 0 0] [:delete 6 0 0 0] [:swap 6 0 0 0] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-switch-carries-no-flip-a-head-takes-from-its-parent
  ;; a switched head inside a flipped copy takes the flip of its parent, and a
  ;; move of its main's nested copy is its position: neither is an override
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:transform 1 16 0 3] [:transform 0 0 0 3] [:switch 6 0 0 0]]}))))

(t/deftest ^:generative generated-duplicate-in-a-grid-resizes-a-copy-subtree-alone
  ;; a sync that resizes a copy in a grid lays out the copy's subtree while
  ;; the grid has a duplicated child with no cell yet; the program reaches
  ;; that sync on every other run, so it runs twice
  (dotimes [_ 2]
    (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false
                                      :layout-item-margins false :grid-square false :rich-variants true
                                      :layout-children false :grid-empty true :layout-copies true :text true}]
                         :ops [[:style 0 29 1] [:nest 9 0 0 0] [:duplicate 5 1 0 0]]})))))

(t/deftest ^:generative generated-switch-in-a-swapped-turned-copy-keeps-its-place
  ;; a switched copy in a swapped head of a turned copy is placed in the
  ;; main of the head's content, which holds it unturned; no turn is pending
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:rotate 3 0 0 0] [:nest 6 0 0 0] [:edit 0 0 0 2] [:resize 3 0 0 0] [:text 6 0 0 0]
                             [:edit 4 0 1 1] [:update-main 4] [:delete 6 0 0 0] [:swap 6 0 0 0] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-transform-keeps-a-turn-stored-with-both-flips-the-other-way
  ;; a transform of a restored, turned copy stores its flips and turn as the
  ;; other decomposition of the same transform: both flips inverted and the
  ;; turn half a turn on
  (t/is (map? (cg/run {:world [2 1 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:nest 1 0 0 0] [:delete 0] [:restore 0] [:rotate 0 0 5 0] [:transform 6 4 0 0]]}))))

(t/deftest ^:generative generated-switch-carries-no-geometry-the-new-copy-already-shows
  ;; a switched head inherits a turn its new copy already shows up to float
  ;; noise in the transform; the switch carries no geometry override for it
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 6 0 0 0] [:rotate 21 0 0 0] [:duplicate 21 0 0 0] [:switch 0 0 0 0]
                             [:switch 0 0 0 0] [:edit 6 0 1 1] [:update-main 6] [:switch 9 0 0 0]]})))
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:rotate 0 0 0 0] [:update-main 0 0 0 0] [:resize 0 0 0 0] [:switch 4 0 0 0]]}))))

(t/deftest ^:generative generated-switch-in-a-copy-takes-the-turn-of-its-position
  ;; a switch to a turned variant inside a copy carries the copy's height
  ;; override; the head keeps the turn of its position, not its new main's
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 0 0 0 0] [:resize 0 0 0 0] [:transform 14 3 0 0] [:switch 15 0 0 0]]}))))

(t/deftest ^:generative generated-switch-in-a-copy-keeps-a-turn-that-cancels-its-parents
  ;; a copy child shows no turn: its near main's half turn cancels its turned
  ;; copy parent's; a switch keeps that authored turn as an override
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:duplicate 0 0 0 0] [:rotate 16 0 7 0] [:duplicate 0 0 0 0] [:rotate 16 0 7 0]
                             [:switch 12 0 0 0]]}))))

(t/deftest ^:generative generated-copy-child-released-by-its-layout-keeps-the-layouts-size
  ;; a copy child authors a width, its main then fills its flex parent and
  ;; finally leaves the flow: the child keeps the width the fill gave it
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:transform 4 1 0 12] [:style 0 29 1] [:style 0 35 1]]}))))

(t/deftest ^:generative generated-switch-carries-no-layout-item-override-its-head-inherits
  ;; a copy's nested board inherits a margin its main's nested copy authors;
  ;; a switch keeps the margin without making it the head's own override
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout :flex :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 6 0 0 0] [:style 1 10 0 0] [:switch 3 0 0 0]]}))))

(t/deftest ^:generative generated-update-main-turns-a-child-under-a-pushed-turn-once
  ;; a copy turns a nested copy and resizes a grandchild below it; an update
  ;; main pushes both, and the grandchild takes the pushed turn once
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:swap 3 0 0 0] [:detach 1 0 0 0] [:transform 4 1 0 7] [:transform 3 3 0 8]
                             [:update-main 0 0 0 0]]}))))

(t/deftest ^:generative generated-moved-copy-child-scales-with-a-constraint-its-main-gets-later
  ;; a copy child authors a move; its main then scales it vertically with its
  ;; board, and a resize of the copy's board scales the moved child
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout nil :layout-item-margins false :grid-square false :library-depth 1
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:transform 0 0 0 2] [:delete 0 0 0 0] [:style 2 9 1] [:resize 0 0 0 0]]}))))

(t/deftest ^:generative generated-switch-undo-restores-a-swapped-child-the-new-variant-has-no-place-for
  ;; a switched head holds a swapped board whose place the new variant lacks;
  ;; the switch deletes it with the old head, and undo brings it back
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:swap 8 0 0 0] [:edit 18 1 1 :copy-head] [:reset 18] [:undo 0 0 0 0]
                             [:swap 2 0 0 0] [:duplicate 4 0 0 0] [:delete 8] [:restore 8] [:undo 0 0 0 0]
                             [:text-style 4 0 1] [:delete 0 0 0 0] [:nest 21 0 0 0] [:duplicate 0 0 0 0]
                             [:swap 16 0 0 0] [:switch 0 0 0 0]]}))))

(t/deftest ^:generative generated-switch-to-a-flipped-variant-stores-the-turn-its-transform-has
  ;; a switch to a variant whose main is flipped keeps the copy's unflipped
  ;; turn; the new head stores the rotation its transform decomposes into
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout nil :layout-item-margins false :grid-square false :library-depth 2
                                    :library true :rich-variants true :layout-children false :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:library-transform 9 3 4 0] [:delete 5] [:restore 5] [:library-transform 9 4 0 0]
                             [:library-transform 4 3 0 0] [:library-sync 0 0 0 0] [:switch 13 0 0 0]]}))))

(t/deftest ^:generative generated-switch-carries-a-heads-turn-and-flips-as-one
  ;; a switched head turned like its position switches between variants that
  ;; share their rotation but not their flip; its turn carries no override
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:swap 14 0 0 0] [:rotate 1 0 0 0] [:delete 2 0 0 0] [:transform 17 4 0 0]
                             [:nest 4 0 0 0] [:swap 0 0 0 0] [:switch 18 0 0 0]]}))))

(t/deftest ^:generative generated-direction-change-in-a-copy-lays-out-its-mains-cells
  ;; a copy without cell overrides takes its main's cells in the direction
  ;; it changes to, pins included; changing the direction back gives the
  ;; main's grid again
  (t/is (map? (cg/run {:world [3 0 {:text true :text-styles true :layout :grid :layout-children false
                                    :layout-item-margins false :grid-square true :grid-empty false}]
                       :ops [[:grid-direction 1 0 1 0] [:add-child 5 0 0 0] [:grid-direction 0 0 0 1]
                             [:grid-cell 0 0 0 1]]})))
  (t/is (map? (cg/run {:world [2 0 {:text true :text-styles true :layout :grid :layout-children true
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:delete 0 0 0 0] [:restore 0 0 0 0] [:delete 0 0 0 0] [:grid-direction 0 0 0 1]
                             [:grid-cell 0 0 0 1] [:restore 0 0 0 0] [:delete 0 0 0 0] [:grid-direction 5 0 3 0]
                             [:add-child 1 0 0 0] [:update-main 0 0 0 0] [:grid-direction 0 0 0 0]
                             [:grid-direction 0 0 3 0]]}))))

(t/deftest ^:generative generated-tiny-swapped-head-turns-its-content-rigidly
  ;; a swapped head shrunk to 0.01 px and turned has a transform carrying its
  ;; rounding; a nest into its content main turns the new child by the head's
  ;; axes alone, without scaling it
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout :flex :layout-item-margins true
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty true :layout-copies true :text true}]
                       :ops [[:rotate 3 0 0 0] [:delete 16] [:restore 16] [:delete 16 0 0 0]
                             [:style 1 10 1] [:delete 1 0 0 0] [:restore 0 0 0 0] [:edit 10 0 1 1]
                             [:update-main 10] [:undo 0 0 0 0] [:nest 19 0 0 0] [:detach 1 0 0 0]
                             [:detach 2 0 0 0] [:delete 23 0 0 0] [:restore 3 0 0 0] [:swap 13 0 0 0]
                             [:nest 21 0 0 0]]}))))

(t/deftest ^:generative generated-sync-may-store-a-mirror-with-the-other-flip
  ;; a full sync stores a mirrored grid child with flip-x where the settled
  ;; copy has flip-y, both with the same transform: the same design
  (t/is (map? (cg/run {:world [3 1 {:text true :text-styles true :layout :grid :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:rotate 4 0 0 0] [:nest 7 0 0 0] [:duplicate 0 0 0 0] [:rotate 4 0 0 0]
                             [:duplicate 0 0 0 0] [:grid-cell 8 0 0 0] [:detach 0 0 0 0] [:transform 6 4 0 9]]}))))

(t/deftest ^:generative generated-deleted-component-keeps-its-laid-out-geometry-out-of-sync
  ;; a component whose main holds a fill child in a turned grid is deleted:
  ;; its stored objects keep the geometry the layout gave that child and the
  ;; shapes below it, which a sync, laying nothing out, does not reproduce
  (t/is (map? (cg/run {:world [3 2 {:text true :text-styles true :layout :grid :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty true}]
                       :ops [[:text-style 7 0 1] [:nest 29 0 0 0] [:detach 0 0 0 0] [:style 10 5 1]
                             [:delete 8 0 0 0] [:rotate 12 0 0 0] [:delete 12 0 0 0] [:nest 13 0 0 0]
                             [:duplicate 11 0 0 0] [:style 0 29 4 0] [:update-main 11 0 0 0]
                             [:delete 1 0 0 0]]}))))

(t/deftest ^:generative generated-copy-may-name-its-weight-by-another-variant-id
  ;; a copy's bold takes the main's Roboto and keeps sourcesanspro's variant
  ;; id "bold"; restyling it to Roboto 700 names the same weight "700",
  ;; which leaves it untouched, and a full sync gives it back "bold"
  (t/is (map? (cg/run {:world [2 1 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:text-style 3 1 1] [:text-style 0 0 1] [:update-main 0 0 0 0]
                             [:text-style 1 1 3 0]]}))))

(t/deftest ^:generative generated-turned-mirror-keeps-the-way-its-rotation-turns
  ;; update main pushes a turn into a main whose nested copy is a mirror
  ;; storing the opposite of its transform's turn: the turn is subtracted
  (t/is (map? (cg/run {:world [3 1 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:nest 2 0 0 0] [:rotate 3 0 0 0] [:rotate 4 0 0 0] [:transform 4 4 0 4]
                             [:update-main 3 0 0 0]]}))))

(t/deftest ^:generative generated-switched-head-in-a-flex-flow-authors-no-place
  ;; a turned head switched in a copy's flex board keeps its size; the
  ;; layout places it, so its place is not an override
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 6 0 0 0] [:swap 6 0 0 0] [:transform 0 3 0 3] [:switch 1 0 0 0]]}))))

(t/deftest ^:generative generated-tiny-copy-in-a-resized-turned-main-keeps-its-children-size
  ;; a turned main resized past the minimum size of a nested 0.01 px copy
  ;; leaves a scale in that copy's transform; a full sync turns its children
  ;; without that scale, as the settled sync does
  (t/is (map? (cg/run {:world [2 1 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:duplicate 0 0 0 0] [:edit 8 0 0 0] [:resize 2 0 2 0] [:nest 0 0 0 0]
                             [:nest 12 0 0 0] [:delete 6 0 0 0] [:detach 8 0 0 0] [:restore 0 0 0 0]
                             [:duplicate 0 0 0 0] [:transform 3 3 0 8] [:delete 0] [:restore 0]
                             [:edit 4 0 1 1] [:update-main 4] [:delete 0 0 0 0] [:transform 2 2 0 0]]}))))

(t/deftest ^:generative generated-squashed-turned-shape-compares-what-its-inverse-undoes
  ;; a turned shape squashed to a ten-thousandth along one axis keeps a
  ;; rounding translation in its transform that its inverse magnifies; the
  ;; inverse is compared by what it undoes of the transform
  (t/is (map? (cg/run {:world [3 1 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:delete 0] [:restore 0] [:delete 2] [:restore 2] [:undo 0 0 0 0]
                             [:rotate 0 0 1 0] [:edit 0 0 1 1] [:update-main 0] [:duplicate 0 0 0 0]
                             [:nest 6 0 0 0] [:transform 9 0 0 3] [:delete 1 0 0 0] [:resize 0 0 0 0]
                             [:duplicate 0 0 0 0] [:edit 0 0 1 1] [:update-main 0] [:resize 2 0 0 0]
                             [:sync 0 0 0 0]]}))))

(t/deftest ^:generative generated-detached-nested-copy-kept-in-place-follows-its-parent-resize
  ;; a detach leaves a nested copy child where its new main would not place
  ;; it, so it keeps that place; a later resize of its copy parent still
  ;; sizes it through its scale constraint
  (t/is (map? (cg/run {:world [3 1 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:delete 0 0 0 0] [:delete 0] [:restore 0] [:delete 0 0 0 0] [:style 3 9 1]
                             [:restore 0 0 0 0] [:transform 5 0 0 1] [:detach 1 0 0 0]
                             [:transform 1 2 0 4]]}))))

(t/deftest ^:generative generated-direction-change-in-a-swapped-copy-overrides-its-moved-cells
  ;; a copy that keeps another component than its main's slot takes its
  ;; cells from its own component's main; a direction change that moves its
  ;; items makes them an override, though the slot's board has no grid
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :grid :layout-item-margins false :grid-square true :library-depth 1
                                    :library true :rich-variants true :layout-children true :library-text true
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 9 0 0 0] [:delete 0] [:restore 0] [:delete 17] [:restore 17]
                             [:swap 4 0 0 0] [:grid-direction 0 0 1 1] [:grid-cell 0 0 0 1]]}))))

(t/deftest ^:generative generated-turn-and-flips-match-by-the-transform-they-decompose
  ;; a stored rotation and flips are compared by the transform they
  ;; decompose: a mirrored child turned with its parent stores the turn
  ;; added, and both flips may store the turn their transform shows
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:transform 8 4 0 0] [:transform 5 3 5 2] [:transform 5 4 0 8]]})))
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :layout nil :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies true :text true}]
                       :ops [[:rotate 8 0 0 0] [:transform 9 4 0 14] [:rotate 9 0 0 0] [:edit 11 0 1 1]
                             [:update-main 11]]}))))

(t/deftest ^:generative generated-skewed-turned-copy-compares-its-stored-turn
  ;; a turned child of a copy squashed to almost no width skews: no turn
  ;; and flips make up its transform, so its stored rotation is compared
  (t/is (map? (cg/run {:world [2 0 {:text true :text-styles true :layout nil :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:detach 1 0 0 0] [:resize 0 0 0 0] [:nest 0 0 0 0] [:duplicate 0 0 0 0]
                             [:duplicate 0 0 0 0] [:detach 2 0 0 0] [:style 3 9 1] [:rotate 6 0 0 0]
                             [:detach 12 0 0 0]]}))))

(t/deftest ^:generative generated-undo-compares-the-corners-of-a-bool-masked-group-in-any-order
  ;; a masked group takes the corners of its mask, which a bool computes
  ;; again from its children in any order when a sync refits it
  (t/is (map? (cg/run {:world [1 0 {:variants true :rich-variants true :text false :layout :flex
                                    :layout-copies false :layout-children false}]
                       :ops [[:transform 0 4 0 3] [:structure] [:add-child 1] [:structure] [:structure 4 4]
                             [:add-child] [:structure 4 1] [:delete] [:structure 2 7 5]]}))))

(t/deftest ^:generative generated-resizing-a-copy-path-a-layout-places-authors-its-size
  ;; a path stores no width or height, so its size is read from its bounds
  (t/is (map? (cg/run {:world [1 1 {:variants true :rich-variants true :text false :layout :flex
                                    :layout-copies false :layout-children true}]
                       :ops [[:add-child] [:add-child] [:structure 7 8] [:transform 10 20 0 17]]}))))

(t/deftest ^:generative generated-updating-a-main-grid-copy-with-its-own-cells-orders-it-by-their-flow
  ;; an update main that turns the direction of a nested grid copy with its
  ;; own cells orders that copy's children as they flow in the new direction
  (t/is (map? (cg/run {:world [3 2 {:variants false :layout :grid :layout-item-margins false :grid-square true
                                    :rich-variants false :layout-children true :grid-empty false
                                    :layout-copies false :text false}]
                       :ops [[:remove-child 7] [:grid-direction 13 0 7 1] [:grid-cell 0 0 0 1] [:update-main 17]]}))))

(t/deftest ^:generative generated-moves-take-shapes-between-parents-of-mains
  ;; a shape a main holds moves to the page, into another main, or within
  ;; its own; copies follow on sync, and undo and redo restore it
  (t/is (map? (cg/run {:world [2 1 {:text true :layout nil}]
                       :ops [[:move 0 0 0] [:sync] [:move 3 0 0] [:undo] [:redo]]})))
  (t/is (map? (cg/run {:world [2 1 {:text true :layout :flex :layout-children true}]
                       :ops [[:add-child 0] [:move 5 0 0] [:move 11 0 0] [:sync]]}))))

(t/deftest ^:generative generated-renames-give-a-component-a-path
  ;; the assets panel's rename splits the normalized name into the
  ;; component's path and name, and gives the main root the whole name
  (t/is (map? (cg/run {:world [2 1 {:text true :layout nil}]
                       :ops [[:rename 0 0 0] [:rename 1 0 2] [:rename 0 0 3] [:undo] [:sync]]}))))

(t/deftest ^:generative generated-annotations-survive-delete-and-restore
  ;; only an annotation edit changes a component's annotation
  (t/is (map? (cg/run {:world [2 1 {:text true :layout nil}]
                       :ops [[:annotate 0 0 0] [:delete 0] [:restore 0] [:annotate 1 0 2] [:undo] [:redo]]}))))

(t/deftest ^:generative generated-a-hidden-fill-child-of-a-grid-copy-keeps-the-size-it-was-given
  ;; a hidden layout child keeps the size its layout last gave it, which
  ;; sync may give back to its main's: the layout gives it again once shown
  (t/is (map? (cg/run {:world [3 1 {:text true :text-styles false :layout :grid :layout-children true
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:delete 8] [:style 0 29 1] [:style 4 1 3]]}))))

(t/deftest ^:generative generated-grouping-in-a-full-grid-main-leaves-its-copies-tracks
  ;; sync adds the group's copy before it removes the shapes the group
  ;; took, which grows the copy's columns; the copy ends with its main's
  (t/is (map? (cg/run {:world [1 0 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies false :layout-children true}]
                       :ops [[:add-child] [:style 0 35 1] [:add-child] [:add-child 8] [:structure 12 0 3]]}))))

(t/deftest ^:generative generated-pastes-carry-a-copy-and-its-overrides-to-the-page
  ;; a pasted top copy keeps the overrides of the copy it came from; a
  ;; pasted shape a main holds is a plain shape
  (t/is (map? (cg/run {:world [2 1 {:text true :layout nil}]
                       :ops [[:edit 1 1 1 :copy-head] [:paste 2] [:paste 0] [:sync] [:undo] [:redo]]})))
  (t/is (map? (cg/run {:world [2 1 {:text true :layout :flex :layout-children true}]
                       :ops [[:paste 1] [:paste 5] [:edit 0 0 1] [:sync]]}))))

(t/deftest ^:generative generated-a-pasted-copy-keeps-the-orientation-its-main-parent-gave-it
  ;; a nested copy pasted out of a flipped or turned main keeps the
  ;; orientation it showed as its own geometry
  (t/is (map? (cg/run {:world [1 2 {:text false :text-styles false :layout :grid :layout-children false
                                    :layout-item-margins false :grid-square false :grid-empty false}]
                       :ops [[:transform 19 17 0 4] [:detach] [:update-main] [:delete] [:restore] [:paste 14]]})))
  (t/is (map? (cg/run {:world [2 0 {:tokens false :variants true :rich-variants true :text true :layout :flex
                                    :layout-copies false}]
                       :ops [[:rotate 3] [:nest 7] [:update-main] [:paste 9]]}))))

(t/deftest ^:generative generated-a-head-switched-back-sits-in-the-parent-a-grid-moved
  ;; a swapped head switched back to its main's variant is placed in its
  ;; parent, which the grid of its copy moved by the gap it overrides
  (t/is (map? (cg/run {:world [1 2 {:variants true :layout :grid :layout-item-margins false :grid-square false
                                    :rich-variants true :layout-children false :grid-empty false
                                    :layout-copies true :text true}]
                       :ops [[:style 14 11 1] [:text-style 14 0 1] [:nest 7] [:switch 9] [:switch 9]]}))))

(t/deftest ^:generative generated-a-copy-shape-ungrouped-into-a-grid-is-placed-by-it
  ;; a copy shape that authored its place, then taken into a grid board by
  ;; an ungroup of its main, is placed by that grid
  (t/is (map? (cg/run {:world [2 2 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies true :layout-children false}]
                       :ops [[:transform 7 0 0 8] [:detach 6 0 0 0] [:add-child 0] [:structure 0 2 0]
                             [:sync 0 0 0 0]]}))))

(t/deftest ^:generative generated-a-duplicate-in-place-or-a-paste-marks-only-the-geometry-it-moves
  ;; a stale copy duplicated in place marks nothing; a pasted copy keeps what
  ;; it authored where it lands
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles false :library-variants false :stale-libraries true
                                    :layout nil :layout-item-margins false :grid-square false :library-depth 2
                                    :library true :rich-variants false :layout-children false :library-text false
                                    :grid-empty false :layout-copies false :text false}]
                       :ops [[:library-delete 1] [:library-restore] [:library-transform 11 5] [:duplicate 11]]})))
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles false :layout :grid :layout-item-margins false
                                    :grid-square false :library true :rich-variants true :layout-children false
                                    :grid-empty false :layout-copies false :text true}]
                       :ops [[:switch 11] [:switch 5] [:nest 17] [:add-child 15] [:rotate 15] [:style 12 9 1] [:paste 12]]}))))

(t/deftest ^:generative generated-a-moved-board-keeps-the-geometry-it-shows-in-a-turned-parent
  ;; a board that authored its geometry, moved into a turned main board,
  ;; keeps where and how it shows; the main's copies show it alike
  (t/is (map? (cg/run {:world [2 1 {:text true}]
                       :ops [[:move 0 0 0 0] [:resize 8 0 0 0] [:rotate 0 0 0 0] [:remove-child 0 0 0 0]
                             [:update-main 0] [:move 1 0 0 0]]}))))

(t/deftest ^:generative generated-an-update-main-of-a-pasted-swap-authors-no-empty-fills
  ;; a pasted copy holds empty fill and stroke lists where its main holds
  ;; none; pushing it to the main overrides nothing the two show alike
  (t/is (map? (cg/run {:world [3 2 {:variants true :rich-variants true}]
                       :ops [[:variant-property 0 16 0 0] [:switch 12] [:remove-child 0 0 0 0]
                             [:add-variant 0 0 0 0] [:paste 12 0 0 0] [:update-main 3 0 0 0]]}))))

(t/deftest ^:generative generated-an-absolute-fill-board-in-a-grid-keeps-its-size
  ;; a grid board set to fill a grid cell and then made absolute is no longer
  ;; filled by that grid: its layout settles at its size
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :layout :grid :library true
                                    :rich-variants true :layout-children true :layout-copies true :text true}]
                       :ops [[:remove-child 5 0 0 0] [:style 2 29 1] [:style 5 35 1]]}))))

(t/deftest ^:generative generated-an-ungroup-gives-a-grid-copy-with-its-own-cells-its-main-tracks
  ;; a grid copy with its own cells and direction but its main's tracks
  ;; takes the tracks an ungroup in the main adds before placing the shapes
  ;; it brings in
  (t/is (map? (cg/run {:world [3 1 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies true :layout-children true}]
                       :ops [[:detach 0 0 0 0] [:detach 17 0 0 0] [:grid-direction 2 0 0 1]
                             [:grid-cell 2 0 0 1] [:grid-direction 12 0 3 0] [:add-child 0]
                             [:structure 7 2 0]]}))))

(t/deftest ^:generative generated-an-ungroup-fills-a-grid-copy-with-its-own-cells-in-main-layer-order
  ;; shapes an ungroup in a grid main brings into a copy with its own cells
  ;; take its free cells in the main's layer order, as sync gives them
  (t/is (map? (cg/run {:world [2 2 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies true :layout-children true}]
                       :ops [[:add-child 8] [:structure 2 4 15] [:grid-direction 0 0 0 1] [:grid-cell 0 0 0 1]
                             [:add-child 0] [:structure 0 2 0]]}))))

(t/deftest ^:generative generated-a-resize-authors-the-size-it-gives-a-swapped-head
  ;; a resize of a copy board that scales its swapped child through its
  ;; constraint authors the child's new size, which later syncs keep
  (t/is (map? (cg/run {:world [1 0 {:variants true :text-styles false :scale false :layout :grid
                                    :variant-diff false :grid-square false :copies 3 :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:switch] [:add-child] [:style 4 9 1] [:switch 4] [:switch] [:resize 1]]})))
  (t/is (map? (cg/run {:world [1 0 {:variants true :text-styles false :layout :flex :variant-diff false
                                    :layout-item-margins false :grid-square false :rich-variants true
                                    :layout-children false :grid-empty false :layout-copies false :text false}]
                       :ops [[:delete 5] [:restore] [:add-variant] [:switch] [:add-variant] [:variant-property 0 1]
                             [:switch 13] [:style 5 8 7] [:add-variant]]}))))

(t/deftest ^:generative generated-a-flipped-turned-bool-gives-its-children-its-orientation
  ;; a bool that a sync fits keeps its turn and flips; its children take
  ;; the turn before the flips, as the flip of a turned shape stores them
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies false :layout-children true}]
                       :ops [[:add-child 12] [:structure 23 5 7] [:rotate] [:switch] [:transform 2 22 0 27]]})))
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies false :layout-children false}]
                       :ops [[:duplicate] [:structure 0 4] [:swap 7] [:rotate 11] [:transform 1 11 0 12]]}))))

(t/deftest ^:generative generated-a-bool-in-a-flipped-board-shows-its-segments
  ;; a turned bool in a flipped board may store a transform that does not
  ;; mirror, while its flags and segments show it as its board turns it
  (t/is (map? (cg/run {:world [2 1 {:variants true :rich-variants true :text true :layout nil
                                    :layout-copies true :layout-children false}]
                       :ops [[:remove-child 0 0 0 0] [:add-child 1] [:structure 0 4 0] [:transform 0 16 0 3]
                             [:rotate 0 0 0 0] [:rotate 1 0 0 0]]}))))

(t/deftest ^:generative interactions-stay-as-set-through-sync-swap-and-switch
  ;; interactions are no sync attribute: sync, reset and update main leave
  ;; them, and a swap or a switch keeps a head's
  (doseq [program [{:world [2 1 {:variants true :rich-variants true}]
                    :ops [[:interact 0 0 0 0] [:interact 5 0 0 1] [:interact 7 0 0 0] [:sync 0] [:swap 1]
                          [:switch 0] [:reset 2] [:update-main 3] [:undo] [:redo] [:interact 7 0 0 2]]}
                   {:world [2 2 {:variants true :layout :grid :layout-copies true :text true}]
                    :ops [[:interact 3 0 0 0] [:edit 3 0 1 1] [:detach 3] [:interact 9 0 0 1] [:switch 1]
                          [:swap 4] [:duplicate 2] [:paste 2] [:undo] [:undo] [:redo]]}]]
    (let [result (cg/run program)]
      (t/is (pos? (get-in result [:executed :interact] 0))))))

(t/deftest ^:generative generated-a-nested-copy-pasted-out-keeps-the-overrides-of-the-references-it-skips
  ;; a nested copy pasted out of its copy refers to its component's main and
  ;; overrides what the references it leaves behind override
  (t/is (map? (cg/run {:world [4 4 {:variants true :layout :grid :rich-variants true :grid-empty true :text true}]
                       :ops [[:edit 19 0 1 1] [:remove-child 10 6 4 27] [:paste 26 25 23 15]]}))))

(t/deftest ^:generative pastes-on-another-page-sync-and-undo-there
  ;; copies pasted on a second page sync from their mains and undo there
  (doseq [program [{:world [2 1 {:pages true :variants true}]
                    :ops [[:paste 3 0 0 1] [:edit 3 0 1 1] [:sync 0] [:paste 5 0 0 1] [:undo] [:redo]]}
                   {:world [2 2 {:pages true :variants true :rich-variants true :text true}]
                    :ops [[:edit 9 0 1 1] [:paste 9 0 0 1] [:paste 2 0 0 1] [:update-main 2] [:swap 2]
                          [:undo] [:undo] [:redo]]}]]
    (let [result (cg/run program)
          file   (tm/file (:situation (cg/settle-state (reduce cg/step (cg/initial-state (:world program))
                                                               (:ops program)))))
          other  (second (get-in file [:data :pages]))]
      (t/is (= 2 (get-in result [:executed :paste])))
      (t/is (< 1 (count (get-in file [:data :pages-index other :objects])))))))

(t/deftest ^:generative library-pastes-become-copies-of-the-library-components
  ;; library mains and copies pasted into the consumer become copies of the
  ;; library's components, which sync from it
  (doseq [program [{:world [2 1 {:library true :variants true :rich-variants true :text true}]
                    :ops [[:library-paste 0] [:library-paste 1] [:library-paste 2] [:edit 0 0 1 1]
                          [:library-sync 0] [:undo] [:redo]]}
                   {:world [2 2 {:library true :variants true :text true :layout :flex :layout-copies true}]
                    :ops [[:library-paste 2] [:library-paste 5] [:swap 1] [:undo] [:undo] [:redo] [:library-paste 7]]}]]
    (let [result (cg/run program)]
      (t/is (= 3 (get-in result [:executed :library-paste]))))))

(t/deftest ^:generative generated-an-update-main-into-a-nested-copy-authors-the-sizing-it-fixes
  ;; a copy child filling a row pushes a transform into the nested copy its
  ;; main holds, which takes it with its sizing fixed as its own override
  (t/is (map? (cg/run {:world [3 2 {:text true :layout :flex}] :ops [[:nest 24 11 9 6] [:delete 1] [:restore 1] [:add-child 15 16 4 29] [:move 23 24 12 20] [:edit 25 25 27 25] [:undo 23 17 15 25] [:style 23 29 25 20] [:transform 29 11 7 27] [:update-main 2 19 2 29]]}))))

(t/deftest ^:generative generated-a-paste-out-of-a-copy-follows-a-swap-in-its-main
  ;; a nested copy pasted out of its copy, whose main swapped the head it
  ;; refers to, becomes a plain copy of the component swapped in
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :flex :variant-diff true
                                    :layout-item-margins true :rich-variants true :layout-children true
                                    :grid-empty true :layout-copies true :text true}]
                       :ops [[:text-style 7 4 0 10] [:switch 28 12 25 15] [:edit 25 1 1 :copy-head] [:reset 25]
                             [:variant-property 7 7 24 6] [:make-variant 12 15 4 25] [:text 16 8 1] [:combine 11]
                             [:switch 20] [:paste 18 15 27 2] [:make-variant 27 18 6 12] [:transform 25 1 26 25]]}))))

(t/deftest ^:generative generated-a-swapped-nested-head-pasted-out-is-a-plain-copy
  ;; a swapped nested head pasted out of every copy level is a plain copy of
  ;; the component it shows, with no swap of its own
  (t/is (map? (cg/run {:world [4 3 {:variants true :rich-variants true :text true}]
                       :ops [[:combine 21] [:switch 15] [:delete 24] [:make-variant 19 5 5 30]
                             [:remove-child 11 11 16 13] [:combine 2] [:switch 3] [:nest 27 10 18 3]
                             [:switch 1 16 9 19] [:combine 0 25 21 2] [:paste 17 19 20 30]]}))))

(t/deftest ^:generative generated-a-union-of-hidden-shapes-is-left-untransformed
  ;; a union of hidden shapes has no area, and no transform targets it
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout-copies true}]
                       :ops [[:style 1 1 1 0] [:add-child 0] [:structure 0 0 0] [:add-child 0]
                             [:structure 1 4 0] [:transform 1 1 0 1]]}))))

(t/deftest ^:generative generated-a-swapped-nested-head-pasted-out-inherits-no-overrides-of-its-slot
  ;; the references a swapped head skips are those of the slot it replaced:
  ;; pasted out of its copy, it is a plain copy of the component it shows
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :rich-variants true :layout-copies true :text true}]
                       :ops [[:variant-property 0 0 0 0] [:switch 3] [:add-variant 15 0 0 0] [:combine 2]
                             [:switch 0] [:resize 0 0 0 0] [:paste 11 0 0 0]]}))))

(t/deftest ^:generative generated-a-copy-grid-with-its-own-columns-grows-them-to-hold-its-children
  ;; a main grid that loses a row leaves a copy with its own columns too few
  ;; cells for its children: the copy adds a default column, also to the
  ;; columns it authors
  (t/is (map? (cg/run {:world [2 1 {:variants true :layout :grid :grid-square true :rich-variants true
                                    :layout-children true :layout-copies true :text true}]
                       :ops [[:grid-track 9 5 0 0] [:grid-direction 0 0 0 1] [:grid-cell 0 0 0 1]
                             [:grid-track 0 2 0 0]]}))))

(t/deftest ^:generative generated-a-deleted-component-keeps-the-place-its-grid-gave-a-copy
  ;; a component deleted with a path its grid places keeps it where the grid
  ;; put it; a sync of its stored objects, which no layout lays out until it
  ;; is restored, is not compared with it
  (t/is (map? (cg/run {:world [2 2 {:variants true :rich-variants true :text true :layout :grid
                                    :layout-copies true :layout-children true}]
                       :ops [[:add-child 16] [:style 22 35 1] [:add-child 7] [:delete 15 18 10 19] [:add-child 7]
                             [:structure 7 8 4] [:delete 6 9 5 0] [:delete 7 10 18 17]]}))))

(t/deftest ^:generative generated-a-pasted-library-main-is-a-new-copy-without-overrides
  ;; a library main pasted into the consumer is a new copy of its component:
  ;; its nested copies show what the main's nested copies author, without
  ;; overriding it
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout :grid :library true :rich-variants true
                                    :grid-empty true :layout-copies true :text true}]
                       :ops [[:edit 5 0 0 2] [:edit 1 0 1 1] [:update-main 1] [:library-paste 4 0 0 0]]}))))

(t/deftest ^:generative generated-a-copy-grid-keeps-an-authored-empty-cell-where-it-was-when-it-grows-back
  ;; a copy grid with its own cells loses a row its main removes and grows it
  ;; back for its children: its authored empty cell keeps its place (user
  ;; decision)
  (t/is (map? (cg/run {:world [2 1 {:variants true :layout :grid :layout-item-margins false :grid-square true :rich-variants true :layout-children true :grid-empty false :layout-copies true :text true}] :ops [[:grid-track 9 5 0 0] [:grid-direction 0 0 1 1] [:grid-cell 0 15 0 1] [:grid-track 0 2 0 0]]}))))


(t/deftest ^:generative generated-an-intersection-is-made-only-of-overlapping-shapes
  ;; an intersection of shapes that do not overlap would be empty; the
  ;; programs make one only of shapes that overlap
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout :grid :layout-copies true :layout-children true}] :ops [[:add-child 0] [:structure 4 4 3] [:structure 5 6 3 0]]}))))


(t/deftest ^:generative generated-a-pasted-swapped-head-takes-the-placement-of-its-new-main
  ;; a swapped nested head pasted out of its copy takes its new main's
  ;; placement where it overrides none
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout :grid :layout-item-margins false :grid-square false :library true :rich-variants true :layout-children true :grid-empty true :layout-copies true :text true}] :ops [[:style 8 8 0 0] [:switch 7 0 0 0] [:delete 2 0 0 0] [:edit 3 0 1 1] [:update-main 3] [:paste 8 0 0 0]]}))))



(t/deftest ^:generative generated-a-detach-authors-no-geometry-for-float-noise
  ;; after a turn and a fill resize, the nested copies a detach advances sit
  ;; a few thousandths of a pixel from their new mains' places: no override
  (t/is (map? (cg/run {:world [3 2 {:variants true :layout :grid :rich-variants true :grid-empty true :layout-copies true :text true}] :ops [[:nest 7 2 4 2] [:rotate 6 2 4 1] [:duplicate 1 3 1 0] [:make-variant 2] [:duplicate 8 2 8 6] [:style 2 29 1] [:detach 8 6 8 2]]}))))

(t/deftest ^:generative generated-a-pasted-copy-of-a-swapped-reference-inherits-nothing-of-its-slot
  ;; a nested copy pasted out of its copy, whose reference is a head its main
  ;; swapped, takes its content from the component swapped in: nothing the
  ;; replaced slot overrides reaches it
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :library-variants true :stale-libraries true
                                    :layout :flex :library-depth 2 :library true :rich-variants true
                                    :layout-children true :library-text true :layout-copies true :text true}]
                       :ops [[:library-variant-property 0 0 0 0] [:library-sync] [:switch 23] [:edit 12 0 0 0]
                             [:delete 18 0 0 0] [:paste 12 0 0 0]]}))))

(t/deftest ^:generative generated-a-detach-keeps-a-mirrored-child-in-its-place
  ;; a nested copy whose child its near main mirrored keeps, detached, the
  ;; flip as its own: the mirror stays in its place, so it authors no geometry
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout nil :layout-copies true :layout-children false}]
                       :ops [[:add-child 0] [:structure 2 0 0] [:transform 3 4 0 7] [:detach 1 0 0 0]]}))))

(t/deftest ^:generative generated-a-switch-of-a-copy-mirrored-by-its-near-main-authors-no-flip
  ;; a switch in a copy whose near main authors the flip shows it from there
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout nil :variant-diff false :layout-item-margins false :grid-square false :pages false :rich-variants true :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:transform 0 4 0 3] [:switch 6 0 0 0]]}))))

(t/deftest ^:generative generated-a-switch-of-a-turned-board-that-fills-its-layout-keeps-the-turn-it-shows
  ;; a layout that a turned board fills skews it: a copy that switches it
  ;; keeps the turn of its axes, not the rotation the main stores
  (t/is (map? (cg/run {:world [3 3 {:variants true :text-styles true :scale true :layout :grid :variant-diff false :grid-square false :copies 3 :rich-variants true :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:rotate 1 0 0 0] [:swap 0 0 0 0] [:make-variant 1] [:switch 1] [:update-main 0 0 0 0] [:style 1 29 1] [:variant-property 0 0 0 0] [:switch 0]]}))))

(t/deftest ^:generative generated-a-copy-pasted-out-of-its-main-keeps-an-unset-default-constraint
  ;; a copy whose near main names a constraint that is the default shows it
  ;; unset, and pasted out of the copy it stays unset
  (t/is (map? (cg/run {:world [2 1 {:text true :text-styles true :layout :flex :layout-children true :layout-item-margins false :grid-square false :grid-empty false :pages false}]
                       :ops [[:duplicate 1 0 0 0] [:nest 1 0 0 0] [:style 6 8 0 0] [:paste 8 0 0 0]]}))))

(t/deftest ^:generative generated-an-update-main-that-replaces-a-grid-child-leaves-no-gap
  ;; an update of the main gives a copy grid a new child as another goes: it
  ;; fills the same cell, so the cells after it stay automatic
  (t/is (map? (cg/run {:world [2 1 {:variants true :text-styles true :layout :grid :layout-item-margins false :grid-square false :library true :rich-variants true :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:delete 2 0 0 0] [:delete 5] [:restore 5] [:delete 2 0 0 0] [:delete 0 0 0 0] [:nest 2 0 0 0] [:grid-direction 0 0 0 1] [:grid-cell 0 0 0 1] [:switch 4 0 0 0] [:duplicate 3 0 0 0] [:update-main 3 0 0 0]]}))))

(t/deftest ^:generative generated-a-copy-moved-out-of-its-layout-drops-its-layout-item-values
  ;; a copy moved out of a layout loses the margin it had there
  (t/is (map? (cg/run {:world [2 1 {:text true :text-styles true :layout :flex :layout-children false :layout-item-margins false :grid-square false :grid-empty false :pages false}]
                       :ops [[:nest 0 0 0 0] [:style 1 27 1] [:move 10 0 0 0]]}))))

(t/deftest ^:generative generated-a-rect-that-its-copy-moved-follows-the-mirror-of-a-main-path
  ;; a main rect that became a path and is mirrored by an update of the main
  ;; mirrors in its place the rect that a copy moved
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout nil :layout-copies true :layout-children false}]
                       :ops [[:delete 0] [:restore 0] [:add-child 8] [:structure 0 8 0] [:transform 8 0 0 12] [:add-child 11] [:structure 5 8 0] [:transform 6 16 0 2] [:edit 11 0 0 0] [:text 5 0 0 0] [:duplicate 7 0 0 0] [:edit 9 0 1 1] [:update-main 9]]}))))

(t/deftest ^:generative generated-a-flip-that-a-nested-copy-authors-stays-relative-to-its-parent
  ;; a nested copy authors its flip alone, and an update of the main mirrors
  ;; the copy around it: the nested copy mirrors with it and keeps its override
  (t/is (map? (cg/run {:world [3 2 {:variants true :text-styles true :layout nil :variant-diff false :layout-item-margins false :grid-square false :rich-variants true :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:transform 20 4 0 4] [:transform 21 16 0 18] [:switch 3 0 0 0] [:edit 26 0 1 1] [:update-main 26]]}))))

(t/deftest ^:generative generated-a-swapped-head-left-by-a-detach-keeps-the-flip-of-its-slot
  ;; the main of its slot shows a flip, which its own main lacks: once the
  ;; detach takes the slot away, the head keeps that flip as its own
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout nil :layout-copies true :layout-children false}]
                       :ops [[:transform 1 4 0 0] [:switch 3 0 0 0] [:duplicate 0 0 0 0] [:detach 2 0 0 0]]}))))

(t/deftest ^:generative generated-a-copy-grid-that-shrinks-makes-room-before-it-fits-its-own-cells
  ;; a main grid that loses a row leaves a copy with its own columns too few
  ;; cells: it adds a column, and the cell the copy aligned takes it
  (t/is (map? (cg/run {:world [2 1 {:variants true :layout :grid :layout-item-margins false :grid-square true :rich-variants true :layout-children true :grid-empty false :layout-copies true :text true}]
                       :ops [[:grid-track 9 23 0 0] [:grid-cell 2 2 0 0] [:grid-track 0 2 0 0]]}))))

(t/deftest ^:generative generated-a-swap-under-a-pending-library-turn-keeps-its-mirrored-corner
  ;; the library turned the parent, which the copy has not taken yet: the
  ;; small head swapped in sits at the mirrored corner of the place it takes
  (t/is (map? (cg/run {:world [2 0 {:library true :stale-libraries true :library-dependency true :library-text true}]
                       :ops [[:swap 3 0 0 0] [:library-transform 13 4 4 0] [:library-delete 1] [:library-sync] [:library-restore 1]
                             [:library-sync] [:library-transform 5 3 4 0] [:swap 8 0 0 0]]}))))

(t/deftest ^:generative generated-a-switch-out-of-a-mirrored-variant-carries-the-flip-of-a-child
  ;; an update mirrored the whole old main: within their boards both mains
  ;; show the icon alike, so the flip the copy authors on it carries
  (t/is (map? (cg/run {:world [2 0 {:variants true :text-styles true :layout :flex :layout-item-margins false :grid-square false :library true :rich-variants true :layout-children true :grid-empty false :layout-copies true :text true}]
                       :ops [[:swap 23 0 0 0] [:transform 0 22 0 19] [:transform 2 4 0 17] [:edit 0 0 1 1] [:update-main 0]
                             [:nest 4 0 0 0] [:switch 12 0 0 0]]}))))

(t/deftest ^:generative generated-a-swapped-head-pasted-out-keeps-the-constraints-of-its-slot
  ;; a swapped head shows the fixed scroll that the replaced head authors;
  ;; pasted out of its copy it keeps it as its own, as a detach does
  (t/is (map? (cg/run {:world [2 1 {:variants true :layout :grid :layout-item-margins false :grid-square false :rich-variants true :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:switch 3 0 0 0] [:style 12 7 1] [:paste 11 0 0 0]]}))))

(t/deftest ^:generative generated-a-text-in-a-copy-group-follows-the-flip-of-the-group
  ;; a flip in place is all the group overrides, and its text follows the
  ;; mirror of the group, though it authors none
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout nil :layout-copies true :layout-children false}]
                       :ops [[:move 0 0 0 0] [:add-child 1] [:structure 1 0 0] [:transform 4 4 0 7]]}))))

(t/deftest ^:generative generated-a-copy-of-a-flipped-main-left-in-a-flipped-turned-board-authors-no-turn
  ;; detaching the copy around it leaves the head pointing as its flipped main
  ;; does in that board, so its turn is no override
  (t/is (map? (cg/run {:world [2 2 {:tokens true :variants true :rich-variants true :text true :layout nil :layout-copies true}]
                       :ops [[:transform 7 4 0 4] [:transform 9 4 0 0] [:rotate 7 0 0 0] [:detach 7 0 0 0]]}))))

(t/deftest ^:generative generated-a-resized-copy-pasted-out-of-a-flipped-main-keeps-its-flip
  ;; a nested copy whose near main resized it and sits in a flipped board
  ;; keeps, pasted on the page, the flip that board gave it as its own
  (t/is (map? (cg/run {:world [2 2 {:text true :text-styles true :layout :flex :layout-children true :layout-item-margins false :grid-square false :grid-empty false :pages false}]
                       :ops [[:transform 2 4 0 0] [:add-child 0 0 0 0] [:duplicate 0 0 0 0] [:resize 2 0 0 0] [:delete 9] [:restore 9] [:paste 8 0 0 0]]}))))

(t/deftest ^:generative generated-an-absolute-child-moved-out-of-a-main-grid-takes-no-cell-in-its-copy
  ;; an absolute child moved out of a main grid goes from a copy with its own
  ;; cells, without taking an empty one of them on its way
  (t/is (map? (cg/run {:world [3 0 {:text true :text-styles true :layout :grid :layout-children true :layout-item-margins false :grid-square true :grid-empty false :pages false}]
                       :ops [[:style 1 35 1] [:grid-direction 0 0 1 1] [:grid-cell 0 0 0 1] [:remove-child 0 0 0 0] [:move 4 0 0 0]]}))))

(t/deftest ^:generative generated-update-main-from-a-mirrored-copy-keeps-the-radius-tokens-of-the-main
  ;; a copy its board mirrors shows the radius tokens of its main on the other
  ;; corners, and updating the main leaves them where the main has them
  (t/is (map? (cg/run {:world [3 2 {:tokens true :variants true :rich-variants true :text true :layout nil :layout-copies true}]
                       :ops [[:apply-token 17 0] [:token-value 0 0 0] [:text-style 14 0 1] [:nest 8 0 0 0]
                             [:transform 6 0 0 7] [:move 17 0 0 0] [:transform 12 4 0 0] [:delete 1 0 0 0]
                             [:apply-token 8 0] [:token-value 0 0 0] [:apply-token 17 0] [:style 17 3 0 1]
                             [:edit 3 0 1 1] [:update-main 3]]}))))

(t/deftest ^:generative generated-a-switch-of-a-copy-flipped-after-a-turn-keeps-the-way-it-points
  ;; the flip mirrors a turned copy on the canvas, so the copy points its axes
  ;; other than its near main mirrored on its own axes does
  (t/is (map? (cg/run {:world [3 3 {:variants true :text-styles true :scale true :layout nil :variant-diff false :grid-square false :copies 3 :rich-variants true :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:swap 0 0 0 0] [:rotate 1 0 2 0] [:make-variant 1 0 0 0] [:update-main 0 0 0 0]
                             [:transform 1 5 0 3] [:variant-property 0 0 0 0] [:switch 4]]}))))

(t/deftest ^:generative generated-a-flip-in-place-in-a-laid-out-copy-group-authors-only-the-flip
  ;; nothing moves in the bool a flex layout places, so the shapes of the copy
  ;; author no geometry
  (t/is (map? (cg/run {:world [2 0 {:variants true :rich-variants true :text true :layout :flex :layout-copies true :layout-children true}]
                       :ops [[:structure 2 4 3 0] [:transform 5 16 0 12]]}))))

(t/deftest ^:generative generated-update-main-pushes-the-flip-of-a-shape-its-constraint-keeps
  ;; a child that authors a scale constraint keeps the size sync leaves it, and
  ;; the main its own, but the flip the child authors goes to the main
  (t/is (map? (cg/run {:world [3 1 {:text true :text-styles true :layout :flex :layout-children false :layout-item-margins false :grid-square false :grid-empty false :pages false}]
                       :ops [[:resize 5 0 0 0] [:duplicate 5 0 0 0] [:remove-child 0 0 0 0] [:style 16 8 1] [:text 3 0 1]
                             [:edit 2 0 1 1] [:update-main 2] [:transform 0 4 0 12] [:update-main 22 0 0 0]]}))))

(t/deftest ^:generative generated-a-turned-bool-fits-the-bool-around-it-in-its-copies
  ;; the turn of a union makes the one around it larger, and one sync takes
  ;; its new bounds to the copies
  (t/is (map? (cg/run {:world [3 0 {:variants true :rich-variants true :text true :layout nil :layout-copies true :layout-children false}]
                       :ops [[:add-child 0] [:structure 0 2 0] [:swap 23 0 0 0] [:add-child 0] [:structure 0 0 0] [:add-child 0]
                             [:structure 0 0 0] [:add-child 9] [:structure 0 0 0] [:add-child 0] [:structure 13 4 0]
                             [:duplicate 12 0 0 0] [:add-child 0] [:structure 11 4 1] [:transform 6 21 0 17]]}))))

(t/deftest ^:generative generated-a-reset-that-puts-a-head-back-in-the-grid-restores-the-cells-of-its-copy
  ;; the reset head was absolute: back in the grid, the copy around it, which
  ;; has no cells of its own, takes its main's again
  (t/is (map? (cg/run {:world [2 2 {:variants true :layout :grid :layout-item-margins false :grid-square false :rich-variants true :layout-children false :grid-empty true :layout-copies true :text true}]
                       :ops [[:delete 0] [:restore 0] [:style 4 35 1] [:nest 7 0 0 0] [:detach 1 0 0 0] [:grid-track 0 3 0 0]
                             [:duplicate 0 0 0 0] [:grid-track 0 3 0 0] [:edit 13 1 1 :copy-head] [:reset 13]]}))))

(t/deftest ^:generative generated-a-swap-back-pushed-to-the-main-keeps-the-layout-item-values-it-shows
  ;; the pushed board stands for the main's first one again, whose rectangle
  ;; authors its margin: the values the copy showed become overrides
  (t/is (map? (cg/run {:world [2 1 {:variants true :rich-variants true :text true :layout :grid :layout-copies true :layout-children true}]
                       :ops [[:switch 4 0 0 0] [:edit 14 23 0 0] [:delete 17] [:restore 17] [:nest 20 0 0 0] [:style 6 27 1]
                             [:switch 3 0 0 0] [:style 21 5 1] [:paste 12 0 0 0] [:duplicate 13 0 0 0] [:transform 11 0 0 3]
                             [:edit 10 0 1 1] [:update-main 10]]}))))

(t/deftest ^:generative generated-a-swap-pushed-to-a-nested-grid-fills-the-cell-it-replaces
  ;; the copies of the updated main take its new child in the cell of the one
  ;; it replaces, and the cells after it stay automatic
  (t/is (map? (cg/run {:world [2 2 {:variants true :text-styles true :layout :grid :variant-diff false :layout-item-margins false :grid-square false :pages false :rich-variants true :layout-children false :grid-empty false :layout-copies true :text true}]
                       :ops [[:nest 6 0 0 0] [:switch 6 0 0 0] [:duplicate 4 0 0 0] [:duplicate 7 0 0 0] [:resize 0 0 0 0]
                             [:grid-direction 4 0 0 1] [:grid-cell 4 0 0 1] [:update-main 2 0 0 0]]}))))
