;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-changes-test
  (:require
   [app.common.features :as ffeat]
   [app.common.files.changes :as ch]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.changes-merge :as mch]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.shapes :as cls]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.common.schema.test :as smt]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.test-helpers.variants :as thv]
   [app.common.time :as ct]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.types.typography :as ctt]
   [app.common.uuid :as uuid]
   [clojure.datafy :refer [datafy]]
   [clojure.set :as set]
   [clojure.test :as t]
   [clojure.walk :as walk]
   [common-tests.types.shape-decode-encode-test :refer [json-roundtrip]]))

(t/use-fixtures :each thi/test-fixture)

(defn- make-file-data
  [file-id page-id]
  (binding [ffeat/*current* #{"components/v2"}]
    (ctf/make-file-data file-id page-id)))

(t/deftest a-storage-rewrite-does-not-mark-the-component-modified
  (let [file    (-> (thf/sample-file :file)
                    (tho/add-simple-component :component :main :child))
        page-id (thf/current-page-id file)
        path    [:components (thi/id :component) :modified-at]
        before  (ct/inst 0)
        data    (assoc-in (:data file) path before)
        child   (thi/id :child)
        change  {:type :mod-obj :page-id page-id :id child
                 :ignore-component-modified true
                 :operations [{:type :set :attr :opacity :val 0.6 :ignore-touched true}]}
        result  (ch/process-changes data [change])]
    (t/is (= 0.6 (get-in result [:pages-index page-id :objects child :opacity])))
    (t/is (= before (get-in result path)))
    (t/is (not= before (get-in (ch/process-changes data [(dissoc change :ignore-component-modified)])
                               path)))))

(t/deftest checked-replay-sees-a-page-created-by-the-previous-change
  (let [data    (make-file-data (uuid/next) (uuid/next))
        page-id (uuid/next)
        changes [{:type :add-page :id page-id :name "New page"}
                 {:type :mod-page :id page-id :name "Renamed page"}]
        admit?  (fn [candidate {:keys [type id]}]
                  (or (= :add-page type) (contains? (:pages-index candidate) id)))
        result  (ch/process-changes data changes false nil admit?)]
    (t/is (= "Renamed page" (get-in result [:pages-index page-id :name])))))

(t/deftest checked-replay-does-not-return-a-partial-candidate
  (let [data    (make-file-data (uuid/next) (uuid/next))
        page-id (uuid/next)
        changes [{:type :add-page :id page-id :name "New page"}
                 {:type :mod-page :id (uuid/next) :name "Missing page"}]
        admit?  (fn [candidate {:keys [type id]}]
                  (or (= :add-page type) (contains? (:pages-index candidate) id)))]
    (t/is (nil? (ch/process-changes data changes false nil admit?)))))

(t/deftest set-flow-rejects-missing-board
  (let [page-id (uuid/next)
        flow-id (uuid/next)
        data    (make-file-data (uuid/next) page-id)
        change  {:type :set-flow :page-id page-id :id flow-id
                 :params {:id flow-id :name "Start" :starting-frame (uuid/next)}}]
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (ch/process-changes data [change])))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (ch/process-file-changes {:data data} [change])))))

(t/deftest set-flow-accepts-a-board-added-later-in-the-batch
  (let [page-id  (uuid/next)
        flow-id  (uuid/next)
        board-id (uuid/next)
        data     (make-file-data (uuid/next) page-id)
        changes  [{:type :set-flow :page-id page-id :id flow-id
                   :params {:id flow-id :name "Start" :starting-frame board-id}}
                  {:type :add-obj :page-id page-id :id board-id :frame-id uuid/zero
                   :obj (cts/setup-shape {:id board-id :type :frame :name "Board"
                                          :frame-id uuid/zero :parent-id uuid/zero})}]
        result   (ch/process-changes data changes)]
    (t/is (= board-id (get-in result [:pages-index page-id :flows flow-id :starting-frame])))))

(t/deftest deleting-a-board-without-its-flow-is-rejected
  (let [page-id  (uuid/next)
        flow-id  (uuid/next)
        board-id (uuid/next)
        data     (-> (make-file-data (uuid/next) page-id)
                     (assoc-in [:pages-index page-id :objects board-id]
                               (cts/setup-shape {:id board-id :type :frame :name "Board"
                                                 :frame-id uuid/zero :parent-id uuid/zero}))
                     (assoc-in [:pages-index page-id :flows flow-id]
                               {:id flow-id :name "Start" :starting-frame board-id}))
        changes  [{:type :del-obj :page-id page-id :id board-id}]]
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (ch/process-changes data changes)))))

(t/deftest replacing-a-flow-board-with-a-non-board-is-rejected
  (let [page-id  (uuid/next)
        flow-id  (uuid/next)
        board-id (uuid/next)
        data     (-> (make-file-data (uuid/next) page-id)
                     (assoc-in [:pages-index page-id :objects board-id]
                               (cts/setup-shape {:id board-id :type :frame :name "Board"
                                                 :frame-id uuid/zero :parent-id uuid/zero}))
                     (assoc-in [:pages-index page-id :flows flow-id]
                               {:id flow-id :name "Start" :starting-frame board-id}))
        change   {:type :add-obj :page-id page-id :id board-id :frame-id uuid/zero
                  :obj (cts/setup-shape {:id board-id :type :rect :name "Rectangle"
                                         :frame-id uuid/zero :parent-id uuid/zero})}]
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (ch/process-changes data [change])))))

(t/deftest adding-a-page-rejects-a-flow-with-a-mismatched-id
  (let [file-id  (uuid/next)
        old-page (uuid/next)
        page-id  (uuid/next)
        board-id (uuid/next)
        flow-id  (uuid/next)
        page     (-> (get-in (make-file-data file-id page-id) [:pages-index page-id])
                     (assoc-in [:objects board-id]
                               (cts/setup-shape {:id board-id :type :frame}))
                     (assoc-in [:flows flow-id]
                               {:id (uuid/next) :name "Start" :starting-frame board-id}))
        change   {:type :add-page :page page}]
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (ch/process-changes (make-file-data file-id old-page) [change])))))

(t/deftest adding-a-page-checks-the-effective-page-id
  (let [file-id  (uuid/next)
        old-page (uuid/next)
        page-id  (uuid/next)
        flow-id  (uuid/next)
        page     (-> (get-in (make-file-data file-id page-id) [:pages-index page-id])
                     (assoc-in [:flows flow-id]
                               {:id flow-id :name "Start" :starting-frame (uuid/next)}))
        change   {:type :add-page :id (uuid/next) :page page}]
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (ch/process-changes (make-file-data file-id old-page) [change])))))

(t/deftest adding-a-page-rejects-an-explicit-nil-flow-container
  (let [file-id  (uuid/next)
        old-page (uuid/next)
        page-id  (uuid/next)
        page     (get-in (make-file-data file-id page-id) [:pages-index page-id])
        data     (make-file-data file-id old-page)]
    (t/is (some? (get-in (ch/process-changes data [{:type :add-page :page page}])
                         [:pages-index page-id])))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (ch/process-changes data [{:type :add-page :page (assoc page :flows nil)}])))))

(t/deftest deleting-and-restoring-a-board-and-shared-flows
  (let [page-id  (uuid/next)
        flow-a   (uuid/next)
        flow-b   (uuid/next)
        board-id (uuid/next)
        board    (cts/setup-shape {:id board-id :type :frame :name "Board"
                                   :frame-id uuid/zero :parent-id uuid/zero})
        flow     {:id flow-a :name "Start" :starting-frame board-id}
        other    {:id flow-b :name "Other" :starting-frame board-id}
        data     (-> (make-file-data (uuid/next) page-id)
                     (assoc-in [:pages-index page-id :objects board-id] board)
                     (assoc-in [:pages-index page-id :flows] {flow-a flow flow-b other}))
        delete   [{:type :set-flow :page-id page-id :id flow-a :params nil}
                  {:type :set-flow :page-id page-id :id flow-b :params nil}
                  {:type :del-obj :page-id page-id :id board-id}]
        restore  [{:type :set-flow :page-id page-id :id flow-a :params flow}
                  {:type :set-flow :page-id page-id :id flow-b :params other}
                  {:type :add-obj :page-id page-id :id board-id :frame-id uuid/zero :obj board}]
        deleted  (ch/process-changes data delete)
        restored (ch/process-changes deleted restore)
        redone   (ch/process-changes restored delete)]
    (t/is (= {flow-a flow flow-b other} (get-in restored [:pages-index page-id :flows])))
    (t/is (nil? (get-in redone [:pages-index page-id :flows])))))
(t/deftest builder-scopes-token-undo-to-the-edited-assignment
  (let [shape   (assoc (cts/setup-shape {:type :rect})
                       :shape-ref (uuid/next)
                       :touched #{:fill-group :name-group}
                       :applied-tokens {:fill "Old" :r1 "Radius"})
        builder (-> (pcb/empty-changes nil (uuid/next))
                    (pcb/with-objects {(:id shape) shape}))
        changes (pcb/update-shapes builder [(:id shape)] #(assoc-in % [:applied-tokens :fill] "New"))
        redo    (mapcat :operations (:redo-changes changes))
        undo    (mapcat :operations (:undo-changes changes))]
    (t/is (= [:patch-applied-tokens] (map :type redo) (map :type undo)))
    (t/is (= {:fill "New"} (:set (first redo))))
    (t/is (= {:fill "Old"} (:set (first undo))))
    (t/is (= #{:fill-group} (:restore-touched (first undo))))
    (t/is (= shape (reduce ch/process-operation shape (concat redo undo))))))

(t/deftest independent-token-operations-on-copy
  (let [shape (assoc (cts/setup-shape {:type :rect}) :shape-ref (uuid/next)
                     :remote-synced true :token-values {:r1 2})
        fill  {:type :patch-applied-tokens :set {:fill "Paint"}}
        side  {:type :patch-applied-tokens :set {:stroke-width-top "Wide"}}
        undo  {:type :patch-applied-tokens :remove [:fill] :restore-touched #{}}
        apply' #(reduce ch/process-operation shape %)
        both  (apply' [fill side])]
    (t/is (= both (apply' [side fill fill])))
    (t/is (= {:fill "Paint" :stroke-width-top "Wide"} (:applied-tokens both)))
    (t/is (= (apply' [side]) (apply' [fill side undo])))
    (t/is (not (:remote-synced both)))
    (t/is (= (:token-values shape) (:token-values both)))
    (t/is (not (contains? (apply' [fill undo]) :applied-tokens)))
    (t/is (= {} (:applied-tokens (apply' [fill (assoc undo :empty :map)]))))))

(t/deftest resolved-library-effects-distinguish-definitions-from-assignments
  (let [assign [{:type :patch-entry :tokens {:set {:fill "Blue"}}}]
        lib    (ctob/make-tokens-lib)
        added  (ctob/add-set lib (ctob/make-token-set {:name "New"}))
        items  [{:type :patch-data :set {:tokens-lib added}}]]
    (t/is (not (ch/tokens-lib-changed? assign)))
    (t/is (ch/tokens-lib-changed? items))
    (t/is (ch/tokens-lib-changed? [{:type :patch-data :remove [:tokens-lib]}]))
    (t/is (not (ch/tokens-lib-changed? [{:type :patch-data :set {:options {}}}])))
    (t/is (ch/notifiable-token-change-occured? items lib added))
    (t/is (not (ch/notifiable-token-change-occured? items added added)))))

(t/deftest removing-an-unassigned-token-is-a-no-op
  (let [shape (assoc (cts/setup-shape {:type :rect}) :applied-tokens {})
        op    {:type :patch-applied-tokens :remove [:r1]}]
    (t/is (identical? shape (ch/process-operation shape op)))))

(t/deftest resolved-context-refuses-contradictory-updates
  (let [valid? #(ch/valid-change? (assoc % :type :patch-file-context))]
    (t/is (not (valid? {:version 1 :remove [:version]})))
    (t/is (not (valid? {:add-features ["a"] :remove-features ["a"]})))
    (t/is (not (valid? {:migrations ["a" "a"]})))))

(t/deftest typography-assignments-exclude-conflicting-keys-at-application
  (let [shape {:applied-tokens {:other "Legacy"}}
        font  {:type :patch-applied-tokens :set {:font-size "Size"}}
        typo  {:type :patch-applied-tokens :set {:typography "Title"}}]
    (t/is (= {:other "Legacy" :typography "Title"}
             (:applied-tokens (reduce ch/process-operation shape [font typo]))))
    (t/is (= {:other "Legacy" :font-size "Size"}
             (:applied-tokens (reduce ch/process-operation shape [typo font]))))))

(t/deftest token-patch-schema-rejects-ambiguous-or-legacy-keys
  (let [valid? #(ch/valid-change? {:type :mod-obj :id (uuid/next)
                                   :operations [(assoc % :type :patch-applied-tokens)]})]
    (t/is (valid? {:set {:fill "Paint"}}))
    (t/is (valid? {:remove [:stroke-width-left]}))
    (t/is (not (valid? {:set {:typography "Title" :font-size "Size"}})))
    (t/is (not (valid? {:remove [:fill :fill]})))
    (t/is (not (valid? {:remove [:stroke-width]})))
    (t/is (not (valid? {:set {:other "Unknown"}})))
    (t/is (not (valid? {:set {:fill "Bad name"}})))
    (t/is (not (valid? {:set {:fill "Paint"} :remove [:fill]})))))

(defn- without-modified-at
  [data]
  (walk/prewalk
   (fn [value]
     ;; Expose opaque token types so they compare by value and their nested
     ;; timestamps are excluded too.
     (let [value (if (or (ctob/tokens-lib? value)
                         (ctob/token-set? value)
                         (ctos/tokens-status? value))
                   (datafy value)
                   value)]
       (if (map? value)
         (dissoc value :modified-at)
         value)))
   data))

(t/deftest add-page-uses-the-page-id-for-redo-and-undo
  (let [data    (make-file-data (uuid/next) (uuid/next))
        page-id (uuid/next)
        page    (ctp/make-empty-page {:id page-id :name "Duplicate"})
        changes (pcb/add-page (pcb/empty-changes nil) page)
        added   (ch/process-changes data (:redo-changes changes))
        undone  (ch/process-changes added (:undo-changes changes))]
    (t/is (= [{:type :add-page :id page-id :page page}]
             (:redo-changes changes)))
    (t/is (= page (get-in added [:pages-index page-id])))
    (t/is (= (:pages data) (:pages undone)))
    (t/is (= (:pages-index data) (:pages-index undone)))))

(defn- assert-idempotent
  [data changes]
  ;; Modification timestamps may differ; all other stored data must agree.
  ;; Exercise validation and the touched second pass at distinct times.
  (let [once  (with-redefs [ct/now (constantly (ct/inst 1000))]
                (ch/process-changes data changes))
        twice (with-redefs [ct/now (constantly (ct/inst 2000))]
                (ch/process-changes once changes))]
    (t/is (= (without-modified-at once)
             (without-modified-at twice))
          "Replaying changes must preserve file data except modification timestamps")
    ;; Ordered maps compare equal regardless of iteration order, but set order
    ;; determines which token wins when active sets contain the same name.
    (when (:tokens-lib once)
      (t/is (= (vec (ctob/get-set-names (:tokens-lib once)))
               (vec (ctob/get-set-names (:tokens-lib twice))))
            "Replaying changes must preserve token set order"))))

(t/deftest library-changes-are-idempotent
  (let [file-id      (uuid/custom 10 1)
        page-id      (uuid/custom 10 2)
        shape-id     (uuid/custom 10 3)
        component-id (uuid/custom 10 4)
        color        {:id (uuid/custom 10 5) :name "Red" :color "#ff0000" :opacity 1}
        typography   (ctt/make-typography {:id (uuid/custom 10 6)})
        component    {:type :add-component
                      :id component-id
                      :name "Component"
                      :path ""
                      :main-instance-id shape-id
                      :main-instance-page page-id}
        base         (ch/process-changes
                      (make-file-data file-id page-id)
                      [{:type :add-obj
                        :id shape-id
                        :page-id page-id
                        :frame-id uuid/zero
                        :obj (cts/setup-shape
                              {:id shape-id :type :frame :name "Main"
                               :frame-id uuid/zero :parent-id uuid/zero
                               :component-id component-id :component-file file-id
                               :main-instance true :component-root true})}])
        populated    (with-redefs [ct/now (constantly (ct/inst 0))]
                       (ch/process-changes base
                                           [component
                                            {:type :add-color :color color}
                                            {:type :add-typography :typography typography}]))
        deleted      (ch/process-changes populated [{:type :del-component :id component-id}])]
    (doseq [[label data change]
            [["add color" base {:type :add-color :color color}]
             ["modify color" populated {:type :mod-color :color (assoc color :name "Renamed")}]
             ["delete color" populated {:type :del-color :id (:id color)}]
             ["add typography" base {:type :add-typography :typography typography}]
             ["modify typography" populated {:type :mod-typography
                                             :typography (assoc typography :name "Renamed")}]
             ["delete typography" populated {:type :del-typography :id (:id typography)}]
             ["add component" base component]
             ["modify component" populated {:type :mod-component :id component-id :name "Renamed"}]
             ["delete component" populated {:type :del-component :id component-id}]
             ["delete component permanently" populated {:type :del-component :id component-id
                                                        :skip-undelete? true}]
             ["restore component" deleted {:type :restore-component :id component-id :page-id page-id}]
             ["purge component" populated {:type :purge-component :id component-id}]
             ["set main instance attribute" populated
              {:type :mod-obj :id shape-id :page-id page-id
               :operations [{:type :set :attr :name :val "Renamed"}]}]
             ["assign main instance attribute" populated
              {:type :mod-obj :id shape-id :page-id page-id
               :operations [{:type :assign :value {:name "Renamed"}}]}]]]
      (t/testing label
        (assert-idempotent data [change])))))

(defn- make-deleted-component
  "File data with a deleted component, so it keeps the shapes of its main
   instance inside its own `:objects` map. Returns the file data and the ids
   needed to address those shapes."
  []
  (let [file-id      (uuid/custom 20 1)
        page-id      (uuid/custom 20 2)
        main-id      (uuid/custom 20 3)
        child-id     (uuid/custom 20 4)
        component-id (uuid/custom 20 5)
        data         (-> (make-file-data file-id page-id)
                         (ch/process-changes
                          [{:type :add-obj
                            :id main-id :page-id page-id :frame-id uuid/zero
                            :obj (cts/setup-shape
                                  {:id main-id :type :frame :name "Main"
                                   :frame-id uuid/zero :parent-id uuid/zero
                                   :component-id component-id :component-file file-id
                                   :main-instance true :component-root true})}
                           {:type :add-obj
                            :id child-id :page-id page-id :frame-id main-id :parent-id main-id
                            :obj (cts/setup-shape
                                  {:id child-id :type :rect :name "Child"
                                   :frame-id main-id :parent-id main-id
                                   :x 0 :y 0 :width 10 :height 10})}
                           {:type :add-component
                            :id component-id :name "Component" :path ""
                            :main-instance-id main-id :main-instance-page page-id}
                           {:type :del-component :id component-id}]))]
    {:data data
     :page-id page-id
     :main-id main-id
     :child-id child-id
     :component-id component-id}))

(t/deftest restore-component-alone-does-not-restore-shapes
  (let [{:keys [data page-id main-id child-id component-id]} (make-deleted-component)
        deleted (ch/process-changes data [{:type :del-obj :id main-id :page-id page-id}])
        restored (ch/process-changes deleted [{:type :restore-component
                                               :id component-id :page-id page-id}])
        component (get-in restored [:components component-id])]
    (t/is (true? (get-in deleted [:components component-id :deleted])))
    (t/is (some? (get-in deleted [:components component-id :objects main-id])))
    (t/is (not (contains? component :deleted)))
    (t/is (not (contains? component :objects)))
    (t/is (= page-id (:main-instance-page component)))
    (t/is (nil? (get-in restored [:pages-index page-id :objects main-id])))
    (t/is (nil? (get-in restored [:pages-index page-id :objects child-id])))))

(t/deftest update-component-does-not-carry-the-objects-map
  (let [{:keys [data component-id]} (make-deleted-component)
        changes (pcb/update-component (pcb/with-library-data (pcb/empty-changes nil) data)
                                      component-id
                                      #(assoc % :name "Renamed"))
        change  (first (:redo-changes changes))]

    (t/testing "the change carries component metadata only"
      (t/is (= :mod-component (:type change)))
      (t/is (= "Renamed" (:name change)))
      (t/is (not (contains? change :objects))
            "resending the whole objects map on every touch is what bloated the changes")
      (t/is (not (contains? (first (:undo-changes changes)) :objects))))

    (t/testing "applying the change keeps the component shapes"
      (let [data' (ch/process-changes data (:redo-changes changes))]
        (t/is (= 2 (count (get-in data' [:components component-id :objects]))))))))

(t/deftest mod-component-touches-objects-only-when-it-carries-them
  (let [{:keys [data component-id]} (make-deleted-component)
        objects (:objects (get-in data [:components component-id]))]

    (t/testing "a change without :objects leaves the stored shapes alone"
      (let [data' (ch/process-changes data [{:type :mod-component
                                             :id component-id :name "Renamed"}])]
        (t/is (= objects (get-in data' [:components component-id :objects])))))

    (t/testing "an explicit nil :objects drops them"
      (let [data' (ch/process-changes data [{:type :mod-component
                                             :id component-id :objects nil}])]
        (t/is (not (contains? (get-in data' [:components component-id]) :objects)))))

    (t/testing "a change with :objects replaces them"
      (let [data' (ch/process-changes data [{:type :mod-component
                                             :id component-id :objects {}}])]
        (t/is (= {} (get-in data' [:components component-id :objects])))))))

(defn- make-variant-file
  []
  (-> (thf/sample-file :file1)
      (thv/add-variant :v01 :c01 :m01 :c02 :m02)
      (thc/update-component :c01 {:annotation "Server note"})))

(defn- stale-library-data
  "The library data of a session that has not received the variant data, the
  annotation, the name and the path of the component `label`."
  [file label]
  (let [id (thi/id label)]
    (update-in (:data file) [:components id]
               #(-> %
                    (dissoc :variant-id :variant-properties :annotation)
                    (assoc :name "Stale name" :path "Stale path")))))

(defn- apply-undo-changes
  [file changes]
  (ctf/update-file-data file #(ch/process-changes % (:undo-changes changes) true)))

(defn- touch-change
  [data id modified-at]
  (-> (pcb/empty-changes nil)
      (pcb/with-library-data data)
      (pcb/touch-component id modified-at)))

(t/deftest touch-from-a-stale-copy-changes-only-modified-at
  (let [file     (make-variant-file)
        id       (thi/id :c01)
        before   (thc/get-component file :c01)
        stale    (stale-library-data file :c01)
        later    (ct/inst 1000)
        changes  (touch-change stale id later)
        file'    (thf/apply-changes file changes)
        after    (thc/get-component file' :c01)]

    (t/is (= later (:modified-at after)))
    (t/is (= (:variant-id before) (:variant-id after)))
    (t/is (= (:variant-properties before) (:variant-properties after)))
    (t/is (= "Server note" (:annotation after)))
    (t/is (= (:name before) (:name after)))
    (t/is (= (:path before) (:path after)))))

(t/deftest touch-ignores-the-outdated-values-it-carries
  (let [file   (make-variant-file)
        id     (thi/id :c01)
        before (thc/get-component file :c01)
        stale  (update-in (:data file) [:components id] assoc
                          :annotation "Old note"
                          :variant-id (uuid/next)
                          :variant-properties [{:name "Old" :value "Old"}])
        file'  (thf/apply-changes file (touch-change stale id (ct/inst 1000)))
        after  (thc/get-component file' :c01)]

    (t/is (= (:annotation before) (:annotation after)))
    (t/is (= (:variant-id before) (:variant-id after)))
    (t/is (= (:variant-properties before) (:variant-properties after)))))

(t/deftest rename-from-a-stale-copy-keeps-variant-data
  (let [file    (make-variant-file)
        id      (thi/id :c01)
        before  (thc/get-component file :c01)
        stale   (stale-library-data file :c01)
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-library-data stale)
                    (pcb/update-component id #(assoc % :name "Renamed")))
        change  (first (:redo-changes changes))
        file'   (thf/apply-changes file changes :validate? false)
        after   (thc/get-component file' :c01)]

    (t/is (= "Renamed" (:name after)))
    (t/is (= (:variant-id before) (:variant-id after)))
    (t/is (= (:variant-properties before) (:variant-properties after)))
    (t/is (= "Server note" (:annotation after)))
    (t/is (not (contains? change :annotation)))
    (t/is (not (contains? change :variant-id)))
    (t/is (not (contains? change :variant-properties)))))

(t/deftest rename-of-a-plain-component-carries-no-optional-keys
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-simple-component :c01 :m01 :r01))
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-library-data (:data file))
                    (pcb/update-component (thi/id :c01) #(assoc % :name "Renamed")))]
    (doseq [change (concat (:redo-changes changes) (:undo-changes changes))]
      (t/is (= [] (:removed-attrs change)))
      (t/is (not (contains? change :annotation)))
      (t/is (not (contains? change :variant-id)))
      (t/is (not (contains? change :variant-properties))))))

(t/deftest touch-carries-the-optional-fields-for-consumers-without-the-marker
  (let [file      (make-variant-file)
        id        (thi/id :c01)
        component (thc/get-component file :c01)
        change    (first (:redo-changes (touch-change (:data file) id (ct/inst 1000))))]

    (t/is (true? (:only-modified-at change)))
    (t/is (= [] (:removed-attrs change)))
    (t/is (= (select-keys component [:annotation :variant-id :variant-properties])
             (select-keys change [:annotation :variant-id :variant-properties])))
    (t/is (not (contains? change :name)))
    (t/is (not (contains? change :path)))))

(t/deftest touch-of-a-missing-component-emits-no-change
  (let [file    (make-variant-file)
        changes (touch-change (:data file) (uuid/next) (ct/inst 1000))]
    (t/is (empty? (:redo-changes changes)))))

(t/deftest mod-component-removes-variant-data-and-annotation-on-explicit-nil
  (let [file  (make-variant-file)
        id    (thi/id :c01)
        data' (ch/process-changes (:data file)
                                  [{:type :mod-component
                                    :id id
                                    :variant-id nil
                                    :variant-properties nil
                                    :annotation nil}]
                                  false)
        comp' (get-in data' [:components id])]

    (t/is (not (contains? comp' :variant-id)))
    (t/is (not (contains? comp' :variant-properties)))
    (t/is (not (contains? comp' :annotation)))))

(defn- apply-mod-component
  "Apply a `:mod-component` change with `attrs` to the component `label`, and
  return that component."
  [file label attrs]
  (let [id (thi/id label)]
    (-> (:data file)
        (ch/process-changes [(merge {:type :mod-component :id id} attrs)])
        (get-in [:components id]))))

(t/deftest mod-component-without-removed-attrs-removes-absent-fields
  (let [file  (make-variant-file)
        comp' (apply-mod-component file :c01 {:modified-at (ct/inst 1000)})]

    (t/is (not (contains? comp' :variant-id)))
    (t/is (not (contains? comp' :variant-properties)))
    (t/is (not (contains? comp' :annotation)))))

(t/deftest mod-component-with-empty-removed-attrs-keeps-absent-fields
  (let [file   (make-variant-file)
        before (thc/get-component file :c01)
        comp'  (apply-mod-component file :c01 {:removed-attrs []})]

    (t/is (= (:variant-id before) (:variant-id comp')))
    (t/is (= (:variant-properties before) (:variant-properties comp')))
    (t/is (= "Server note" (:annotation comp')))))

(t/deftest mod-component-removes-only-the-listed-attrs
  (let [file   (make-variant-file)
        before (thc/get-component file :c01)
        comp'  (apply-mod-component file :c01 {:removed-attrs [:variant-id]})]

    (t/is (not (contains? comp' :variant-id)))
    (t/is (= (:variant-properties before) (:variant-properties comp')))
    (t/is (= "Server note" (:annotation comp')))))

(t/deftest mod-component-only-modified-at-removes-nothing
  (let [file   (make-variant-file)
        before (thc/get-component file :c01)
        comp'  (apply-mod-component file :c01 {:modified-at (ct/inst 1000)
                                               :only-modified-at true
                                               :removed-attrs [:annotation]})]

    (t/is (= (:variant-id before) (:variant-id comp')))
    (t/is (= (:variant-properties before) (:variant-properties comp')))
    (t/is (= "Server note" (:annotation comp')))))

(t/deftest update-component-removal-lists-the-removed-fields
  (let [file    (make-variant-file)
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-library-data (:data file))
                    (pcb/update-component (thi/id :c01)
                                          #(dissoc % :variant-id :variant-properties :annotation)))
        change  (first (:redo-changes changes))]

    (t/is (= #{:annotation :variant-id :variant-properties}
             (set (:removed-attrs change))))
    (t/is (not (contains? change :annotation)))
    (t/is (not (contains? change :variant-id)))
    (t/is (not (contains? change :variant-properties)))))

(t/deftest update-component-undo-of-an-addition-lists-the-removed-fields
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-simple-component :c01 :m01 :r01))
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-library-data (:data file))
                    (pcb/update-component (thi/id :c01)
                                          #(assoc % :annotation "Added"
                                                  :variant-id (uuid/next)
                                                  :variant-properties [{:name "P" :value "V"}])))
        change  (first (:undo-changes changes))]

    (t/is (= #{:annotation :variant-id :variant-properties}
             (set (:removed-attrs change))))
    (t/is (not (contains? change :annotation)))
    (t/is (not (contains? change :variant-id)))
    (t/is (not (contains? change :variant-properties)))))

(defn- without-removed-attrs
  "Encode `change` as a session that does not know `:removed-attrs` sends it: a
  removed field is just absent."
  [change]
  (if (= :mod-component (:type change))
    (into {}
          (remove (fn [[k v]]
                    (or (= :removed-attrs k)
                        (and (#{:annotation :variant-id :variant-properties} k)
                             (nil? v)))))
          change)
    change))

(t/deftest variant-moved-out-of-its-set-without-removed-attrs-leaves-a-valid-file
  (let [file    (-> (thf/sample-file :file1)
                    (thv/add-variant :v01 :c01 :m01 :c02 :m02))
        page    (thf/current-page file)
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-page page)
                    (pcb/with-objects (:objects page))
                    (pcb/with-library-data (:data file))
                    (cls/generate-relocate uuid/zero 0 #{(thi/id :m01)})
                    (update :redo-changes #(mapv without-removed-attrs %)))
        file'   (thf/apply-changes file changes)
        comp'   (thc/get-component file' :c01)]

    (t/is (not (contains? comp' :variant-id)))
    (t/is (not (contains? comp' :variant-properties)))))

(t/deftest update-component-removal-round-trips-through-undo
  (let [file    (make-variant-file)
        id      (thi/id :c01)
        before  (thc/get-component file :c01)
        data    (:data file)
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-library-data data)
                    (pcb/update-component id #(dissoc % :variant-id :variant-properties :annotation)))
        removed (thf/apply-changes file changes :validate? false)
        comp-r  (thc/get-component removed :c01)
        undone  (apply-undo-changes removed changes)
        comp-u  (thc/get-component undone :c01)]

    (t/testing "the redo change removes the fields"
      (t/is (not (contains? comp-r :variant-id)))
      (t/is (not (contains? comp-r :variant-properties)))
      (t/is (not (contains? comp-r :annotation))))

    (t/testing "the undo change restores them"
      (t/is (= (:variant-id before) (:variant-id comp-u)))
      (t/is (= (:variant-properties before) (:variant-properties comp-u)))
      (t/is (= (:annotation before) (:annotation comp-u))))))

(t/deftest undo-of-an-update-component-that-adds-fields-removes-them
  (let [file    (-> (thf/sample-file :file1)
                    (thv/add-variant :v01 :c01 :m01 :c02 :m02))
        id      (thi/id :c01)
        data    (update-in (:data file) [:components id]
                           dissoc :variant-id :variant-properties :annotation)
        file    (assoc file :data data)
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-library-data data)
                    (pcb/update-component id #(assoc % :annotation "Added"
                                                     :variant-id (thi/id :v01)
                                                     :variant-properties [{:name "P" :value "V"}])))
        added   (thf/apply-changes file changes :validate? false)
        undone  (apply-undo-changes added changes)
        comp-u  (thc/get-component undone :c01)]

    (t/is (= "Added" (:annotation (thc/get-component added :c01))))
    (t/is (not (contains? comp-u :variant-id)))
    (t/is (not (contains? comp-u :variant-properties)))
    (t/is (not (contains? comp-u :annotation)))))

(t/deftest shape-change-scoped-to-a-component-matches-the-whole-map-change
  (let [{:keys [data child-id component-id]} (make-deleted-component)
        objects (:objects (get-in data [:components component-id]))
        scoped-change {:type :mod-obj
                       :component-id component-id :id child-id
                       :operations [{:type :set :attr :name :val "Renamed"}]}
        ;; what `update-component` used to emit: the whole objects map rewritten
        whole-map-change {:type :mod-component
                          :id component-id
                          :objects (assoc objects child-id
                                          (assoc (get objects child-id) :name "Renamed"))}]

    (t/is (= (without-modified-at (ch/process-changes data [whole-map-change]))
             (without-modified-at (ch/process-changes data [scoped-change]))))))

#?(:clj
   (t/deftest mod-component-rejects-objects-with-empty-gradients
     (let [component-id (uuid/custom 11 1)
           shape-id     (uuid/custom 11 2)
           data         {:components {component-id {:id component-id :name "Component"}}}
           gradient     {:type :linear :start-x 0 :start-y 0 :end-x 1 :end-y 1
                         :width 1 :stops []}
           shape        {:id shape-id :type :rect :fills [{:fill-color-gradient gradient}]}
           change       {:type :mod-component :id component-id :objects {shape-id shape}}]
       (t/is (thrown-with-msg? clojure.lang.ExceptionInfo
                               #"invalid shape gradient"
                               (ch/process-changes data [change]))))))

(t/deftest mod-component-retains-objects-with-valid-gradients
  (let [component-id (uuid/custom 11 1)
        shape-id     (uuid/custom 11 2)
        data         {:components {component-id {:id component-id :name "Component"}}}
        gradient     {:type :linear :start-x 0 :start-y 0 :end-x 1 :end-y 1 :width 1
                      :stops [{:color "#fabada" :offset 0}]}
        shape        {:id shape-id :type :rect :fills [{:fill-color-gradient gradient}]}
        change       {:type :mod-component :id component-id :objects {shape-id shape}}]
    (t/is (= shape (get-in (ch/process-changes data [change])
                           [:components component-id :objects shape-id])))))

(t/deftest component-gradient-check-rejects-invalid-legacy-text-gradients
  (let [gradient {:type :linear :start-x 0 :start-y 0 :end-x 1 :end-y 1
                  :width 1 :stops []}
        shape    {:type :text :position-data [{:fill-color-gradient gradient}]}]
    (t/is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core/ExceptionInfo)
                            #"invalid shape gradient"
                            (cts/check-shape-gradients shape)))))

(t/deftest token-changes-are-idempotent
  (let [set-id      (uuid/custom 20 1)
        other-id    (uuid/custom 20 2)
        token-id    (uuid/custom 20 3)
        theme-id    (uuid/custom 20 4)
        token-attrs {:id token-id :name "spacing" :type :spacing :value "8"
                     :modified-at (ct/inst 0)}
        theme-attrs {:id theme-id :name "Light" :sets #{"base"}
                     :modified-at (ct/inst 0)}
        lib         (with-redefs [ct/now (constantly (ct/inst 0))]
                      (-> (ctob/make-tokens-lib)
                          (ctob/add-set (ctob/make-token-set :id set-id :name "base"))
                          (ctob/add-set (ctob/make-token-set :id other-id :name "group/other"))
                          (ctob/add-token set-id (ctob/make-token token-attrs))
                          (ctob/add-theme (ctob/make-token-theme theme-attrs))))
        data        (assoc (make-file-data (uuid/custom 20 5) (uuid/custom 20 6)) :tokens-lib lib)]
    (doseq [[label change]
            [["update token with serialized timestamp"
              {:type :set-token :set-id set-id :token-id token-id
               :attrs (assoc token-attrs :value "16")}]
             ["delete token"
              {:type :set-token :set-id set-id :token-id token-id :attrs nil}]
             ["set token set without optional timestamp"
              {:type :set-token-set :id set-id :attrs {:id set-id :name "base"}}]
             ["set token set with timestamp"
              {:type :set-token-set :id set-id
               :attrs {:id set-id :name "base" :modified-at (ct/inst 0)}}]
             ["delete token set"
              {:type :set-token-set :id set-id :attrs nil}]
             ["update theme with serialized timestamp"
              {:type :set-token-theme :id theme-id
               :attrs (assoc theme-attrs :sets #{"group/other"})}]
             ["delete theme"
              {:type :set-token-theme :id theme-id :attrs nil}]
             ["set tokens status"
              {:type :set-tokens-status :theme-ids #{theme-id} :set-ids #{set-id}}]
             ["reorder token set"
              {:type :move-token-set :from-path ["base"] :to-path ["base"]
               :before-path nil :before-group false}]
             ["move token set to another group"
              {:type :move-token-set :from-path ["base"] :to-path ["group" "base"]
               :before-path nil :before-group false}]
             ["reorder token set group"
              {:type :move-token-set-group :from-path ["group"] :to-path ["group"]
               :before-path ["base"] :before-group false}]
             ["move token set group"
              {:type :move-token-set-group :from-path ["group"] :to-path ["renamed"]
               :before-path nil :before-group false}]
             ["rename token set group"
              {:type :rename-token-set-group :set-group-path ["group"] :set-group-fname "renamed"}]
             ["rename token set group to its current name"
              {:type :rename-token-set-group :set-group-path ["group"] :set-group-fname "group"}]]]
      (t/testing label
        (assert-idempotent data [change])))))

(t/deftest registering-nested-groups-is-idempotent
  (let [file-id   (uuid/custom 30 1)
        page-id   (uuid/custom 30 2)
        outer-id  (uuid/custom 30 3)
        inner-id  (uuid/custom 30 4)
        rect-id   (uuid/custom 30 5)
        data      (ch/process-changes
                   (make-file-data file-id page-id)
                   (mapv (fn [[id parent-id type]]
                           {:type :add-obj :id id :page-id page-id
                            :frame-id uuid/zero :parent-id parent-id
                            :obj (cts/setup-shape
                                  {:id id :type type :name (name type)
                                   :frame-id uuid/zero :parent-id parent-id
                                   :x 0 :y 0 :width 10 :height 10})})
                         [[outer-id uuid/zero :group]
                          [inner-id outer-id :group]
                          [rect-id inner-id :rect]]))
        moved     (gsh/move (get-in data [:pages-index page-id :objects rect-id])
                            (gpt/point 100 0))
        data      (ch/process-changes
                   data
                   [{:type :mod-obj :id rect-id :page-id page-id
                     :operations (mapv (fn [[attr val]] {:type :set :attr attr :val val})
                                       (select-keys moved [:x :y :selrect :points]))}])]
    (t/testing "child before parent"
      (assert-idempotent data [{:type :reg-objects :page-id page-id :shapes [inner-id outer-id]}]))
    (t/testing "parent before child"
      (let [changes [{:type :reg-objects :page-id page-id :shapes [outer-id inner-id]}]
            result  (ch/process-changes data changes)]
        (t/is (= {:x 100.0 :y 0.0 :width 10.0 :height 10.0}
                 (select-keys (get-in result [:pages-index page-id :objects outer-id])
                              [:x :y :width :height]))
              "The first application must update the outer group's bounds")
        (assert-idempotent data changes)))))

(t/deftest registering-sibling-groups-is-idempotent
  (let [page-id  (uuid/custom 31 1)
        outer-id (uuid/custom 31 2)
        group-a  (uuid/custom 31 3)
        group-b  (uuid/custom 31 4)
        rect-a   (uuid/custom 31 5)
        rect-b   (uuid/custom 31 6)
        data     (ch/process-changes
                  (make-file-data (uuid/custom 31 7) page-id)
                  (mapv (fn [[id parent-id type]]
                          {:type :add-obj :id id :page-id page-id
                           :frame-id uuid/zero :parent-id parent-id
                           :obj (cts/setup-shape
                                 {:id id :type type :name (name type)
                                  :frame-id uuid/zero :parent-id parent-id
                                  :x 0 :y 0 :width 10 :height 10})})
                        [[outer-id uuid/zero :group]
                         [group-a outer-id :group]
                         [group-b outer-id :group]
                         [rect-a group-a :rect]
                         [rect-b group-b :rect]]))
        data     (ch/process-changes
                  data
                  (mapv (fn [[id dx]]
                          (let [shape (get-in data [:pages-index page-id :objects id])
                                moved (gsh/move shape (gpt/point dx 0))]
                            {:type :mod-obj :id id :page-id page-id
                             :operations (mapv (fn [[attr val]] {:type :set :attr attr :val val})
                                               (select-keys moved [:x :y :selrect :points]))}))
                        [[rect-a 100] [rect-b 200]]))]
    (doseq [shapes [[group-a group-b] [group-b group-a]
                    [outer-id group-a group-b] [group-a outer-id group-b]]]
      (t/testing (str "Group order " shapes)
        (let [changes [{:type :reg-objects :page-id page-id :shapes shapes}]
              result  (ch/process-changes data changes)]
          (t/is (= {:x 100.0 :y 0.0 :width 110.0 :height 10.0}
                   (select-keys (get-in result [:pages-index page-id :objects outer-id])
                                [:x :y :width :height]))
                "The parent must use the updated bounds of both children")
          (assert-idempotent data changes))))))

(defn- make-nested-groups
  "Two pages, each with a group holding a group that holds a rect."
  []
  (let [page-a   (uuid/custom 41 1)
        page-b   (uuid/custom 41 2)
        outer-a  (uuid/custom 41 3)
        inner-a  (uuid/custom 41 4)
        rect-a   (uuid/custom 41 5)
        outer-b  (uuid/custom 41 6)
        inner-b  (uuid/custom 41 7)
        rect-b   (uuid/custom 41 8)]

    {:page-a page-a :page-b page-b
     :outer-a outer-a :inner-a inner-a :rect-a rect-a
     :outer-b outer-b :inner-b inner-b :rect-b rect-b
     :data (ch/process-changes
            (make-file-data (uuid/custom 41 9) page-a)
            (into [{:type :add-page :id page-b
                    :page (ctp/make-empty-page {:id page-b :name "page-b"})}]
                  (map (fn [[id page-id parent-id type]]
                         {:type :add-obj :id id :page-id page-id
                          :frame-id uuid/zero :parent-id parent-id
                          :obj (cts/setup-shape
                                {:id id :type type :name (name type)
                                 :frame-id uuid/zero :parent-id parent-id
                                 :x 0 :y 0 :width 10 :height 10})})
                       [[outer-a page-a uuid/zero :group]
                        [inner-a page-a outer-a :group]
                        [rect-a page-a inner-a :rect]
                        [outer-b page-b uuid/zero :group]
                        [inner-b page-b outer-b :group]
                        [rect-b page-b inner-b :rect]])))}))

(defn- resize-rect
  "The changes the component sync emits after resizing a rect: the new geometry
  followed by a `:reg-objects` for the rect's parents, plus the inverse pair.
  `parents` is `[inner-id outer-id]`, the groups above the rect."
  [data page-id rect-id parents dx]
  (let [shape (get-in data [:pages-index page-id :objects rect-id])
        moved (gsh/move shape (gpt/point dx 0))
        redo  [{:type :mod-obj :id rect-id :page-id page-id
                :operations (mapv (fn [[attr val]] {:type :set :attr attr :val val})
                                  (select-keys moved [:x :y :selrect :points]))}
               {:type :reg-objects :page-id page-id :shapes parents}]]
    {:redo redo
     ;; The inverse: the shape back to its previous geometry, then the same
     ;; `reg-objects` so the groups shrink with it.
     :undo (list* {:type :mod-obj :id rect-id :page-id page-id
                   :operations (mapv (fn [op]
                                       {:type :set :attr (:attr op)
                                        :val (get shape (:attr op))})
                                     (:operations (first redo)))}
                  [(second redo)])}))

(defn- move-rect-changes [data page-id rect-id parents dx]
  (:redo (resize-rect data page-id rect-id parents dx)))

(t/deftest prepare-change-uses-the-current-candidate-without-flushing-touched-effects
  (let [{:keys [data page-a rect-a inner-a outer-a]} (make-nested-groups)
        frame-id    (uuid/custom 41 10)
        component   (uuid/custom 41 11)
        initial     (ct/inst 500)
        edited      (ct/inst 1000)
        comp-path   [:components component]
        data        (-> (ch/process-changes
                         data [{:type :add-obj :id frame-id :page-id page-a
                                :frame-id uuid/zero :parent-id uuid/zero
                                :obj (cts/setup-shape
                                      {:id frame-id :type :frame :name "Main"
                                       :component-id component :component-file (:id data)
                                       :main-instance true :component-root true})}])
                        (assoc-in comp-path {:id component :name "Main" :path ""
                                             :main-instance-id frame-id :main-instance-page page-a
                                             :modified-at initial}))
        rect-path   [:pages-index page-a :objects rect-a]
        outer-path  [:pages-index page-a :objects outer-a]
        observations (atom [])
        prepare     (fn [candidate change]
                      (if (= :reg-objects (:type change))
                        (let [x (get-in candidate (conj rect-path :x))]
                          (swap! observations conj
                                 [(double x) (double (get-in candidate (conj outer-path :x)))
                                  (get-in candidate (conj comp-path :modified-at))])
                          (cond-> candidate
                            (== 100 x) (update-in rect-path gsh/move (gpt/point 10 0))))
                        candidate))
        items       (ch/flatten-commit-redo
                     [{:received-at edited
                       :redo-changes
                       (into [{:type :mod-obj :id frame-id :page-id page-a
                               :operations [{:type :set :attr :opacity :val 0.4}]}]
                             (concat (move-rect-changes data page-a rect-a [outer-a inner-a] 100)
                                     (move-rect-changes data page-a rect-a [outer-a inner-a] 200)))}])
        result      (ch/process-file-changes {:data data} items :file nil nil prepare)]
    (t/is (= [[100.0 0.0 initial] [200.0 110.0 initial]] @observations))
    (t/is (== 200 (get-in (:data result) (conj outer-path :x))))
    (t/is (= edited (get-in (:data result) (conj comp-path :modified-at))))))

(t/deftest merge-reg-objects-collapses-per-container
  (t/testing "one change per container, with the union of the shapes"
    (let [{:keys [data page-a rect-a inner-a outer-a]} (make-nested-groups)
          parents [inner-a outer-a]
          batch  (concat (move-rect-changes data page-a rect-a parents 100)
                         (move-rect-changes data page-a rect-a parents 50))
          merged (mch/merge-reg-objects batch)
          regs   (filterv #(= :reg-objects (:type %)) merged)]

      (t/is (= 1 (count regs))
            "both reg-objects of the same container collapse into one")
      (t/is (= page-a (:page-id (first regs))))
      (t/is (= #{inner-a outer-a} (set (:shapes (first regs))))
            "the merged change carries every shape, no duplicates")
      (t/is (= (- (count batch) 1) (count merged))
            "only the redundant reg-objects disappear, everything else is kept")
      (t/is (= (count (remove #(= :reg-objects (:type %)) batch))
               (count (remove #(= :reg-objects (:type %)) merged)))
            "non reg-objects changes keep their order and count")))

  (t/testing "the merged change goes last, so groups see the final children"
    (let [{:keys [data page-a rect-a inner-a outer-a]} (make-nested-groups)
          batch  (vec (move-rect-changes data page-a rect-a [inner-a outer-a] 100))
          merged (mch/merge-reg-objects batch)]
      (t/is (= :reg-objects (:type (last merged)))
            "a group recomputed before its child resized keeps a stale selrect")))

  (t/testing "batches without reg-objects are returned untouched"
    (let [batch [{:type :mod-obj :id (uuid/custom 41 5) :page-id (uuid/custom 41 1)
                  :operations [{:type :set :attr :name :val "x"}]}]]
      (t/is (= batch (mch/merge-reg-objects batch)))))

  (t/testing "a batch with a single reg-objects keeps one change"
    (let [{:keys [data page-a rect-a inner-a outer-a]} (make-nested-groups)
          batch (vec (move-rect-changes data page-a rect-a [inner-a outer-a] 100))
          merged (mch/merge-reg-objects batch)]
      (t/is (= 1 (count (filter #(= :reg-objects (:type %)) merged))))
      (t/is (= (count batch) (count merged))))))

(t/deftest merge-reg-objects-is-equivalent-to-the-separate-changes
  (let [{:keys [data page-a page-b inner-a outer-a inner-b outer-b
                rect-a rect-b]} (make-nested-groups)
        ;; Two pages, and on one of them a second resize that lands after the
        ;; first reg-objects: the case where position matters.
        batch (vec (concat (move-rect-changes data page-a rect-a [inner-a outer-a] 100)
                           (move-rect-changes data page-b rect-b [inner-b outer-b] 100)
                           (move-rect-changes data page-a rect-a [inner-a outer-a] 50)))
        merged (mch/merge-reg-objects batch)
        result-separate (with-redefs [ct/now (constantly (ct/inst 1000))]
                          (ch/process-changes data batch))
        result-merged   (with-redefs [ct/now (constantly (ct/inst 1000))]
                          (ch/process-changes data merged))]

    (t/testing "two of the three reg-objects collapse, one per container"
      (t/is (= 2 (count (filter #(= :reg-objects (:type %)) merged))))
      (t/is (= (- (count batch) 1) (count merged))))

    (t/testing "applying the merged batch matches applying them one by one"
      (t/is (= (without-modified-at result-separate)
               (without-modified-at result-merged))
            "fusing reg-objects must not move any group to a stale geometry"))

    (t/testing "the group ends up wrapping the last resize"
      ;; Both resizes are computed from the same base data, so the second one
      ;; wins: the rect lands at x=50 and the group must wrap it there.
      (t/is (= {:x 50 :y 0 :width 10 :height 10}
               (update-vals (select-keys (get-in result-merged
                                                 [:pages-index page-a :objects outer-a])
                                         [:x :y :width :height])
                            #(long (mth/round %))))
            "a group left at the first reg-objects would still wrap x=0"))

    (t/testing "the merged batch is still a valid change batch"
      (t/is (ch/check-changes merged))
      (t/is (ch/check-changes batch)
            "sanity: the original batch validates too"))))

(t/deftest merge-reg-objects-works-on-undo-changes
  (t/testing "undo-changes are a list and merge like redo-changes"
    (let [{:keys [data page-a page-b rect-a rect-b inner-a outer-a inner-b outer-b]}
          (make-nested-groups)
          resize-a1 (resize-rect data page-a rect-a [inner-a outer-a] 100)
          resize-a2 (resize-rect data page-a rect-a [inner-a outer-a] 50)
          resize-b  (resize-rect data page-b rect-b [inner-b outer-b] 100)

          ;; Undo entry for three resizes: every `reg-objects` behind its shape
          ;; change, two of them on the same page, which is what merging is for.
          undo (apply list (concat (:undo resize-a1)
                                   (:undo resize-a2)
                                   (:undo resize-b)))

          after (ch/process-changes data (vec (concat (:redo resize-a1)
                                                      (:redo resize-a2)
                                                      (:redo resize-b))))
          merged (mch/merge-reg-objects undo)
          undone-separate (with-redefs [ct/now (constantly (ct/inst 1000))]
                            (ch/process-changes after undo))
          undone-merged   (with-redefs [ct/now (constantly (ct/inst 1000))]
                            (ch/process-changes after merged))]

      (t/is (list? undo)
            "the builder hands undo-changes over as a list")
      (t/is (= 6 (count undo)))
      (t/is (= 3 (count (filter #(= :reg-objects (:type %)) undo))))

      (t/testing "the three reg-objects collapse to one per container"
        (t/is (= 5 (count merged)))
        (t/is (= 2 (count (filter #(= :reg-objects (:type %)) merged))))
        (t/is (= :reg-objects (:type (last merged)))
              "the group must be recomputed after the child is back in place"))

      (t/testing "undoing gives the same result merged or not"
        (t/is (= (without-modified-at undone-separate)
                 (without-modified-at undone-merged))))

      (t/testing "and the groups shrink back with their children"
        (doseq [[page-id outer-id] [[page-a outer-a] [page-b outer-b]]]
          (t/is (= {:x 0.0 :y 0.0 :width 10.0 :height 10.0}
                   (select-keys (get-in undone-merged [:pages-index page-id :objects outer-id])
                                [:x :y :width :height]))
                "a group recomputed before the child was restored keeps a stale selrect"))))))

(t/deftest add-obj
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        data    (make-file-data file-id page-id)
        id-a    (uuid/custom 2 1)
        id-b    (uuid/custom 2 2)
        id-c    (uuid/custom 2 3)]

    (t/testing "Adds single object"
      (let [chg  {:type :add-obj
                  :page-id page-id
                  :id id-a
                  :parent-id uuid/zero
                  :frame-id uuid/zero
                  :obj (cts/setup-shape
                        {:frame-id uuid/zero
                         :parent-id uuid/zero
                         :id id-a
                         :type :rect
                         :name "rect"})}
            res (ch/process-changes data [chg])]

        (let [objects (get-in res [:pages-index page-id :objects])]
          (t/is (= 2 (count objects)))
          (t/is (= (:obj chg) (get objects id-a)))

          (t/is (= [id-a] (get-in objects [uuid/zero :shapes]))))))


    (t/testing "Adds several objects with different indexes"
      (let [chg  (fn [id index]
                   {:type :add-obj
                    :page-id page-id
                    :id id
                    :frame-id uuid/zero
                    :index index
                    :obj (cts/setup-shape
                          {:id id
                           :frame-id uuid/zero
                           :type :rect
                           :name (str id)})})
            res (ch/process-changes data [(chg id-a 0)
                                          (chg id-b 0)
                                          (chg id-c 1)])]

        ;; (clojure.pprint/pprint data)
        ;; (clojure.pprint/pprint res)
        (let [objects (get-in res [:pages-index page-id :objects])]
          (t/is (= 4 (count objects)))
          (t/is (not (nil? (get objects id-a))))
          (t/is (not (nil? (get objects id-b))))
          (t/is (not (nil? (get objects id-c))))
          (t/is (= [id-b id-c id-a] (get-in objects [uuid/zero :shapes]))))))))

(t/deftest mod-obj
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        data    (make-file-data file-id page-id)]

    (t/testing "simple mod-obj"
      (let [chg  {:type :mod-obj
                  :page-id page-id
                  :id uuid/zero
                  :operations [{:type :set
                                :attr :name
                                :val "foobar"}]}
            res (ch/process-changes data [chg])]
        (let [objects (get-in res [:pages-index page-id :objects])]
          (t/is (= "foobar" (get-in objects [uuid/zero :name]))))))

    (t/testing "mod-obj for not existing shape"
      (let [chg  {:type :mod-obj
                  :page-id page-id
                  :id (uuid/next)
                  :operations [{:type :set
                                :attr :name
                                :val "foobar"}]}
            res (ch/process-changes data [chg])]
        (t/is (= res data))))))

(t/deftest mod-page
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        data    (make-file-data file-id page-id)]

    (t/testing "sets background and background-token together"
      (let [chg  {:type :mod-page
                  :id page-id
                  :background "#ffffff"
                  :background-token "brand.bg"}
            res  (ch/process-changes data [chg])
            page (get-in res [:pages-index page-id])]
        (t/is (= "#ffffff" (:background page)))
        (t/is (= "brand.bg" (:background-token page)))))

    (t/testing "clears background-token while leaving background untouched"
      (let [data' (-> data
                      (assoc-in [:pages-index page-id :background] "#ffffff")
                      (assoc-in [:pages-index page-id :background-token] "brand.bg"))
            chg   {:type :mod-page
                   :id page-id
                   :background-token nil}
            res   (ch/process-changes data' [chg])
            page  (get-in res [:pages-index page-id])]
        (t/is (= "#ffffff" (:background page)))
        (t/is (not (contains? page :background-token)))))))

(t/deftest del-obj
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        id      (uuid/custom 2 1)
        data    (make-file-data file-id page-id)
        data    (-> data
                    (assoc-in [:pages-index page-id :objects uuid/zero :shapes] [id])
                    (assoc-in [:pages-index page-id :objects id]
                              {:id id
                               :frame-id uuid/zero
                               :type :rect
                               :name "rect"}))]
    (t/testing "delete"
      (let [chg  {:type :del-obj
                  :page-id page-id
                  :id id}
            res  (ch/process-changes data [chg])]

        (let [objects (get-in res [:pages-index page-id :objects])]
          (t/is (= 1 (count objects)))
          (t/is (= [] (get-in objects [uuid/zero :shapes]))))))

    (t/testing "delete idempotency"
      (let [chg  {:type :del-obj
                  :page-id page-id
                  :id id}
            res1 (ch/process-changes data [chg])
            res2 (ch/process-changes res1 [chg])]

        (t/is (= res1 res2))
        (let [objects (get-in res1 [:pages-index page-id :objects])]
          (t/is (= 1 (count objects)))
          (t/is (= [] (get-in objects [uuid/zero :shapes]))))))))


(t/deftest move-objects-1
  (let [frame-a-id (uuid/custom 0 1)
        frame-b-id (uuid/custom 0 2)
        group-a-id (uuid/custom 0 3)
        group-b-id (uuid/custom 0 4)
        rect-a-id  (uuid/custom 0 5)
        rect-b-id  (uuid/custom 0 6)
        rect-c-id  (uuid/custom 0 7)
        rect-d-id  (uuid/custom 0 8)
        rect-e-id  (uuid/custom 0 9)

        file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        data    (make-file-data file-id page-id)

        data    (update-in data [:pages-index page-id :objects]
                           #(-> %
                                (assoc-in [uuid/zero :shapes] [frame-a-id frame-b-id])
                                (assoc-in [frame-a-id]
                                          (cts/setup-shape
                                           {:id frame-a-id
                                            :parent-id uuid/zero
                                            :frame-id uuid/zero
                                            :name "Frame a"
                                            :shapes [group-a-id group-b-id rect-e-id]
                                            :type :frame}))

                                (assoc-in [frame-b-id]
                                          (cts/setup-shape
                                           {:id frame-b-id
                                            :parent-id uuid/zero
                                            :frame-id uuid/zero
                                            :name "Frame b"
                                            :shapes []
                                            :type :frame}))

                                ;; Groups
                                (assoc-in [group-a-id]
                                          (cts/setup-shape
                                           {:id group-a-id
                                            :name "Group A"
                                            :type :group
                                            :parent-id frame-a-id
                                            :frame-id frame-a-id
                                            :shapes [rect-a-id rect-b-id rect-c-id]}))
                                (assoc-in [group-b-id]
                                          (cts/setup-shape
                                           {:id group-b-id
                                            :name "Group B"
                                            :type :group
                                            :parent-id frame-a-id
                                            :frame-id frame-a-id
                                            :shapes [rect-d-id]}))

                                ;; Shapes
                                (assoc-in [rect-a-id]
                                          (cts/setup-shape
                                           {:id rect-a-id
                                            :name "Rect A"
                                            :type :rect
                                            :parent-id group-a-id
                                            :frame-id frame-a-id}))

                                (assoc-in [rect-b-id]
                                          (cts/setup-shape
                                           {:id rect-b-id
                                            :name "Rect B"
                                            :type :rect
                                            :parent-id group-a-id
                                            :frame-id frame-a-id}))

                                (assoc-in [rect-c-id]
                                          (cts/setup-shape
                                           {:id rect-c-id
                                            :name "Rect C"
                                            :type :rect
                                            :parent-id group-a-id
                                            :frame-id frame-a-id}))

                                (assoc-in [rect-d-id]
                                          (cts/setup-shape
                                           {:id rect-d-id
                                            :name "Rect D"
                                            :parent-id group-b-id
                                            :type :rect
                                            :frame-id frame-a-id}))

                                (assoc-in [rect-e-id]
                                          (cts/setup-shape
                                           {:id rect-e-id
                                            :name "Rect E"
                                            :type :rect
                                            :parent-id frame-a-id
                                            :frame-id frame-a-id}))))]

    (t/testing "Create new group an add objects from the same group"
      (let [new-group-id (uuid/next)
            changes [{:type :add-obj
                      :page-id page-id
                      :id new-group-id
                      :frame-id frame-a-id
                      :obj (cts/setup-shape
                            {:id new-group-id
                             :type :group
                             :frame-id frame-a-id
                             :name "Group C"})}
                     {:type :mov-objects
                      :page-id page-id
                      :parent-id new-group-id
                      :shapes [rect-b-id rect-c-id]}]
            res (ch/process-changes data changes)]

        ;; (clojure.pprint/pprint data)
        ;; (println "===============")
        ;; (clojure.pprint/pprint res)

        (let [objects (get-in res [:pages-index page-id :objects])]
          (t/is (= [group-a-id group-b-id rect-e-id new-group-id]
                   (get-in objects [frame-a-id :shapes])))
          (t/is (= [rect-b-id rect-c-id]
                   (get-in objects [new-group-id :shapes])))
          (t/is (= [rect-a-id]
                   (get-in objects [group-a-id :shapes]))))))

    (t/testing "Move elements to an existing group at index"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id group-b-id
                      :index 0
                      :shapes [rect-a-id rect-c-id]}]
            res (ch/process-changes data changes)]

        (let [objects (get-in res [:pages-index page-id :objects])]
          (t/is (= [group-a-id group-b-id rect-e-id]
                   (get-in objects [frame-a-id :shapes])))
          (t/is (= [rect-b-id]
                   (get-in objects [group-a-id :shapes])))
          (t/is (= [rect-a-id rect-c-id rect-d-id]
                   (get-in objects [group-b-id :shapes]))))))

    (t/testing "Move elements from group and frame to an existing group at index"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id group-b-id
                      :index 0
                      :shapes [rect-a-id rect-e-id]}]
            res (ch/process-changes data changes)]

        (let [objects (get-in res [:pages-index page-id :objects])]
          (t/is (= [group-a-id group-b-id]
                   (get-in objects [frame-a-id :shapes])))
          (t/is (= [rect-b-id rect-c-id]
                   (get-in objects [group-a-id :shapes])))
          (t/is (= [rect-a-id rect-e-id rect-d-id]
                   (get-in objects [group-b-id :shapes]))))))

    (t/testing "Move elements from several groups"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id group-b-id
                      :index 0
                      :shapes [rect-a-id rect-e-id]}]
            res (ch/process-changes data changes)]

        (let [objects (get-in res [:pages-index page-id :objects])]
          (t/is (= [group-a-id group-b-id]
                   (get-in objects [frame-a-id :shapes])))
          (t/is (= [rect-b-id rect-c-id]
                   (get-in objects [group-a-id :shapes])))
          (t/is (= [rect-a-id rect-e-id rect-d-id]
                   (get-in objects [group-b-id :shapes]))))))

    (t/testing "Move all elements from a group"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id group-a-id
                      :shapes [rect-d-id]}]
            res (ch/process-changes data changes)]

        (let [objects (get-in res [:pages-index page-id :objects])]
          (t/is (= [group-a-id group-b-id rect-e-id]
                   (get-in objects [frame-a-id :shapes])))
          (t/is (empty? (get-in objects [group-b-id :shapes]))))))

    (t/testing "Move elements to a group with different frame"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id frame-b-id
                      :shapes [group-a-id]}]
            res (ch/process-changes data changes)]

        ;; (pprint (get-in data [:pages-index page-id :objects]))
        ;; (println "==========")
        ;; (pprint (get-in res [:pages-index page-id :objects]))

        (let [objects (get-in res [:pages-index page-id :objects])]
          (t/is (= [group-b-id rect-e-id] (get-in objects [frame-a-id :shapes])))
          (t/is (= [group-a-id] (get-in objects [frame-b-id :shapes])))
          (t/is (= frame-b-id (get-in objects [group-a-id :frame-id])))
          (t/is (= frame-b-id (get-in objects [rect-a-id :frame-id])))
          (t/is (= frame-b-id (get-in objects [rect-b-id :frame-id])))
          (t/is (= frame-b-id (get-in objects [rect-c-id :frame-id]))))))

    (t/testing "Move elements to frame zero"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id uuid/zero
                      :shapes [group-a-id]
                      :index 0}]
            res (ch/process-changes data changes)]

        (let [objects (get-in res [:pages-index page-id :objects])]
          ;; (pprint (get-in data [:objects uuid/zero]))
          ;; (println "==========")
          ;; (pprint (get-in objects [uuid/zero]))

          (t/is (= [group-a-id frame-a-id frame-b-id]
                   (get-in objects [uuid/zero :shapes]))))))

    (t/testing "Don't allow to move inside self"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id group-a-id
                      :shapes [group-a-id]}]
            res (ch/process-changes data changes)]
        (t/is (= data res))))))


(t/deftest mov-objects-regression-1
  (let [shape-1-id (uuid/custom 2 1)
        shape-2-id (uuid/custom 2 2)
        shape-3-id (uuid/custom 2 3)
        frame-id   (uuid/custom 1 1)
        file-id    (uuid/custom 4 4)
        page-id    (uuid/custom 0 1)

        changes [{:type :add-obj
                  :id frame-id
                  :page-id page-id
                  :parent-id uuid/zero
                  :frame-id uuid/zero
                  :obj (cts/setup-shape
                        {:type :frame
                         :name "Frame"})}
                 {:type :add-obj
                  :page-id page-id
                  :frame-id frame-id
                  :parent-id frame-id
                  :id shape-1-id
                  :obj (cts/setup-shape
                        {:type :rect
                         :name "Shape 1"})}
                 {:type :add-obj
                  :page-id page-id
                  :id shape-2-id
                  :parent-id uuid/zero
                  :frame-id uuid/zero
                  :obj (cts/setup-shape
                        {:type :rect
                         :name "Shape 2"})}

                 {:type :add-obj
                  :page-id page-id
                  :id shape-3-id
                  :parent-id uuid/zero
                  :frame-id uuid/zero
                  :obj (cts/setup-shape
                        {:type :rect
                         :name "Shape 3"})}]
        data (make-file-data file-id page-id)
        data (ch/process-changes data changes)]

    (t/testing "preserve order on multiple shape mov 1"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :shapes [shape-2-id shape-3-id]
                      :parent-id uuid/zero
                      :index 0}]
            res (ch/process-changes data changes)]

        ;; (println "==> BEFORE")
        ;; (pprint (get-in data [:objects]))
        ;; (println "==> AFTER")
        ;; (pprint (get-in res [:objects]))

        (t/is (= [frame-id shape-2-id shape-3-id]
                 (get-in data [:pages-index page-id :objects uuid/zero :shapes])))
        (t/is (= [shape-2-id shape-3-id frame-id]
                 (get-in res [:pages-index page-id :objects uuid/zero :shapes])))))

    (t/testing "preserve order on multiple shape mov 1"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :shapes [shape-3-id shape-2-id]
                      :parent-id uuid/zero
                      :index 0}]
            res (ch/process-changes data changes)]

        ;; (println "==> BEFORE")
        ;; (pprint (get-in data [:objects]))
        ;; (println "==> AFTER")
        ;; (pprint (get-in res [:objects]))

        (t/is (= [frame-id shape-2-id shape-3-id]
                 (get-in data [:pages-index page-id :objects uuid/zero :shapes])))
        (t/is (= [shape-3-id shape-2-id frame-id]
                 (get-in res [:pages-index page-id :objects uuid/zero :shapes])))))

    (t/testing "move inside->outside-inside"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :shapes [shape-2-id]
                      :parent-id frame-id}
                     {:type :mov-objects
                      :page-id page-id
                      :shapes [shape-2-id]
                      :parent-id uuid/zero}]
            res (ch/process-changes data changes)]

        (t/is (= (get-in res [:pages-index page-id :objects shape-1-id :frame-id])
                 (get-in data [:pages-index page-id :objects shape-1-id :frame-id])))
        (t/is (= (get-in res [:pages-index page-id :objects shape-2-id :frame-id])
                 (get-in data [:pages-index page-id :objects shape-2-id :frame-id])))))))


(t/deftest move-objects-2
  (let [shape-1-id (uuid/custom 1 1)
        shape-2-id (uuid/custom 1 2)
        shape-3-id (uuid/custom 1 3)
        shape-4-id (uuid/custom 1 4)
        group-1-id (uuid/custom 1 5)
        file-id    (uuid/custom 1 6)
        page-id    (uuid/custom 0 1)

        changes [{:type :add-obj
                  :page-id page-id
                  :id shape-1-id
                  :frame-id uuid/zero
                  :obj (cts/setup-shape
                        {:id shape-1-id
                         :type :rect
                         :name "Shape a"})}
                 {:type :add-obj
                  :page-id page-id
                  :id shape-2-id
                  :frame-id uuid/zero
                  :obj (cts/setup-shape
                        {:id shape-2-id
                         :type :rect
                         :name "Shape b"})}
                 {:type :add-obj
                  :page-id page-id
                  :id shape-3-id
                  :frame-id uuid/zero
                  :obj (cts/setup-shape
                        {:id shape-3-id
                         :type :rect
                         :name "Shape c"})}
                 {:type :add-obj
                  :page-id page-id
                  :id shape-4-id
                  :frame-id uuid/zero
                  :obj (cts/setup-shape
                        {:id shape-4-id
                         :type :rect
                         :name "Shape d"})}
                 {:type :add-obj
                  :page-id page-id
                  :id group-1-id
                  :frame-id uuid/zero
                  :obj (cts/setup-shape
                        {:id group-1-id
                         :type :group
                         :name "Group"})}
                 {:type :mov-objects
                  :page-id page-id
                  :parent-id group-1-id
                  :shapes [shape-1-id shape-2-id]}]

        data (make-file-data file-id page-id)
        data (ch/process-changes data changes)]

    (t/testing "case 1"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id uuid/zero
                      :index 2
                      :shapes [shape-3-id]}]
            res (ch/process-changes data changes)]

        ;; Before

        (t/is (= [shape-3-id shape-4-id group-1-id]
                 (get-in data [:pages-index page-id :objects uuid/zero :shapes])))

        ;; After

        (t/is (= [shape-4-id shape-3-id group-1-id]
                 (get-in res [:pages-index page-id :objects uuid/zero :shapes])))

        ;; (pprint (get-in data [:pages-index page-id :objects uuid/zero]))
        ;; (pprint (get-in res [:pages-index page-id :objects uuid/zero]))
        ))

    (t/testing "case 2"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id group-1-id
                      :index 2
                      :shapes [shape-3-id]}]
            res (ch/process-changes data changes)]

        ;; Before

        (t/is (= [shape-3-id shape-4-id group-1-id]
                 (get-in data [:pages-index page-id :objects uuid/zero :shapes])))

        (t/is (= [shape-1-id shape-2-id]
                 (get-in data [:pages-index page-id :objects group-1-id :shapes])))

        ;; After:

        (t/is (= [shape-4-id group-1-id]
                 (get-in res [:pages-index page-id :objects uuid/zero :shapes])))

        (t/is (= [shape-1-id shape-2-id shape-3-id]
                 (get-in res [:pages-index page-id :objects group-1-id :shapes])))

        ;; (pprint (get-in data [:pages-index page-id :objects group-1-id]))
        ;; (pprint (get-in res [:pages-index page-id :objects group-1-id]))
        ))

    (t/testing "case 3"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id group-1-id
                      :index 1
                      :shapes [shape-3-id]}]
            res (ch/process-changes data changes)]

        ;; Before

        (t/is (= [shape-3-id shape-4-id group-1-id]
                 (get-in data [:pages-index page-id :objects uuid/zero :shapes])))

        (t/is (= [shape-1-id shape-2-id]
                 (get-in data [:pages-index page-id :objects group-1-id :shapes])))

        ;; After

        (t/is (= [shape-4-id group-1-id]
                 (get-in res [:pages-index page-id :objects uuid/zero :shapes])))

        (t/is (= [shape-1-id shape-3-id shape-2-id]
                 (get-in res [:pages-index page-id :objects group-1-id :shapes])))

        ;; (pprint (get-in data [:pages-index page-id :objects group-1-id]))
        ;; (pprint (get-in res [:pages-index page-id :objects group-1-id]))
        ))

    (t/testing "case 4"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id group-1-id
                      :index 0
                      :shapes [shape-3-id]}]
            res (ch/process-changes data changes)]

        ;; Before

        (t/is (= [shape-3-id shape-4-id group-1-id]
                 (get-in data [:pages-index page-id :objects uuid/zero :shapes])))

        (t/is (= [shape-1-id shape-2-id]
                 (get-in data [:pages-index page-id :objects group-1-id :shapes])))

        ;; After

        (t/is (= [shape-4-id group-1-id]
                 (get-in res [:pages-index page-id :objects uuid/zero :shapes])))

        (t/is (= [shape-3-id shape-1-id shape-2-id]
                 (get-in res [:pages-index page-id :objects group-1-id :shapes])))

        ;; (pprint (get-in data [:pages-index page-id :objects group-1-id]))
        ;; (pprint (get-in res [:pages-index page-id :objects group-1-id]))
        ))

    (t/testing "case 5"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id uuid/zero
                      :index 0
                      :shapes [shape-2-id]}]
            res (ch/process-changes data changes)]

        ;; (pprint (get-in data [:pages-index page-id :objects uuid/zero]))
        ;; (pprint (get-in res [:pages-index page-id :objects uuid/zero]))

        ;; (pprint (get-in data [:pages-index page-id :objects group-1-id]))
        ;; (pprint (get-in res [:pages-index page-id :objects group-1-id]))

        ;; Before

        (t/is (= [shape-3-id shape-4-id group-1-id]
                 (get-in data [:pages-index page-id :objects uuid/zero :shapes])))

        (t/is (= [shape-1-id shape-2-id]
                 (get-in data [:pages-index page-id :objects group-1-id :shapes])))

        ;; After

        (t/is (= [shape-2-id shape-3-id shape-4-id group-1-id]
                 (get-in res [:pages-index page-id :objects uuid/zero :shapes])))

        (t/is (= [shape-1-id]
                 (get-in res [:pages-index page-id :objects group-1-id :shapes])))))

    (t/testing "case 6"
      (let [changes [{:type :mov-objects
                      :page-id page-id
                      :parent-id uuid/zero
                      :index 0
                      :shapes [shape-2-id shape-1-id]}]
            res (ch/process-changes data changes)]

        ;; (pprint (get-in data [:pages-index page-id :objects uuid/zero]))
        ;; (pprint (get-in res [:pages-index page-id :objects uuid/zero]))

        ;; (pprint (get-in data [:pages-index page-id :objects group-1-id]))
        ;; (pprint (get-in res [:pages-index page-id :objects group-1-id]))

        ;; Before

        (t/is (= [shape-3-id shape-4-id group-1-id]
                 (get-in data [:pages-index page-id :objects uuid/zero :shapes])))

        (t/is (= [shape-1-id shape-2-id]
                 (get-in data [:pages-index page-id :objects group-1-id :shapes])))

        ;; After

        (t/is (= [shape-2-id shape-1-id shape-3-id shape-4-id group-1-id]
                 (get-in res [:pages-index page-id :objects uuid/zero :shapes])))

        (t/is (not= nil
                    (get-in res [:pages-index page-id :objects group-1-id])))))))

(t/deftest set-guide-json-encode-decode
  (let [schema ch/schema:set-guide-change
        encode (sm/encoder schema (sm/json-transformer))
        decode (sm/decoder schema (sm/json-transformer))]
    (smt/check!
     (smt/for [data (sg/generator schema)]
       (let [data-1 (encode data)
             data-2 (json-roundtrip data-1)
             data-3 (decode data-2)]
         ;; (app.common.pprint/pprint data-2)
         ;; (app.common.pprint/pprint data-3)
         (= data data-3)))
     {:num 1000})))

(t/deftest set-guide-1
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        data    (make-file-data file-id page-id)]

    (smt/check!
     (smt/for [change (sg/generator ch/schema:set-guide-change)]
       (let [change (assoc change :page-id page-id)
             result (ch/process-changes data [change])]
         (= (:params change)
            (get-in result [:pages-index page-id :guides (:id change)]))))
     {:num 1000})))

(t/deftest set-guide-2
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        data    (make-file-data file-id page-id)]

    (smt/check!
     (smt/for [change (->> (sg/generator ch/schema:set-guide-change)
                           (sg/filter :params))]
       (let [change1 (assoc change :page-id page-id)
             result1 (ch/process-changes data [change1])

             change2 (assoc change1 :params nil)
             result2 (ch/process-changes result1 [change2])]

         (and (some? (:params change1))
              (= (:params change1)
                 (get-in result1 [:pages-index page-id :guides (:id change1)]))

              (nil? (:params change2))
              (nil? (get-in result2 [:pages-index page-id :guides])))))

     {:num 1000})))

(t/deftest set-comment-thread-position
  (let [file-id   (uuid/custom 2 2)
        page-id   (uuid/custom 1 1)
        thread-id (uuid/custom 3 1)
        frame-id  (uuid/custom 4 1)
        data      (make-file-data file-id page-id)]

    (t/testing "stores position and frame-id"
      (let [change {:type :set-comment-thread-position
                    :page-id page-id
                    :comment-thread-id thread-id
                    :frame-id frame-id
                    :position (gpt/point 10 20)}
            res    (ch/process-changes data [change])]
        (t/is (= {:frame-id frame-id :position (gpt/point 10 20)}
                 (get-in res [:pages-index page-id :comment-thread-positions thread-id])))))

    (t/testing "removes the position when frame-id and position are nil"
      (let [data (ch/process-changes data [{:type :set-comment-thread-position
                                            :page-id page-id
                                            :comment-thread-id thread-id
                                            :frame-id frame-id
                                            :position (gpt/point 10 20)}])
            res  (ch/process-changes data [{:type :set-comment-thread-position
                                            :page-id page-id
                                            :comment-thread-id thread-id
                                            :frame-id nil
                                            :position nil}])]
        (t/is (nil? (get-in res [:pages-index page-id :comment-thread-positions thread-id])))))

    (t/testing "builder round-trips the position through undo and redo"
      (let [data    (ch/process-changes data [{:type :set-comment-thread-position
                                               :page-id page-id
                                               :comment-thread-id thread-id
                                               :frame-id frame-id
                                               :position (gpt/point 10 20)}])
            page    (get-in data [:pages-index page-id])
            changes (-> (pcb/empty-changes)
                        (pcb/with-page page)
                        (pcb/set-comment-thread-position {:id thread-id
                                                          :frame-id frame-id
                                                          :position (gpt/point 100 200)}))
            redone  (ch/process-changes data (:redo-changes changes))
            undone  (ch/process-changes redone (:undo-changes changes))]
        (t/is (= (gpt/point 100 200)
                 (get-in redone [:pages-index page-id :comment-thread-positions thread-id :position])))
        (t/is (= (gpt/point 10 20)
                 (get-in undone [:pages-index page-id :comment-thread-positions thread-id :position])))))))

(t/deftest set-plugin-data-json-encode-decode
  (let [schema ch/schema:set-plugin-data-change
        encode (sm/encoder schema (sm/json-transformer))
        decode (sm/decoder schema (sm/json-transformer))]
    (smt/check!
     (smt/for [data (sg/generator schema)]
       (let [data-1 (encode data)
             data-2 (json-roundtrip data-1)
             data-3 (decode data-2)]
         (= data data-3)))
     {:num 1000})))

(t/deftest set-plugin-data-gen-and-validate
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        data    (make-file-data file-id page-id)]
    (smt/check!
     (smt/for [change (sg/generator ch/schema:set-plugin-data-change)]
       (sm/validate ch/schema:set-plugin-data-change change))
     {:num 1000})))

(t/deftest set-flow-json-encode-decode
  (let [schema ch/schema:set-flow-change
        encode (sm/encoder schema (sm/json-transformer))
        decode (sm/decoder schema (sm/json-transformer))]
    (smt/check!
     (smt/for [data (sg/generator schema)]
       (let [data-1 (encode data)
             data-2 (json-roundtrip data-1)
             data-3 (decode data-2)]
         ;; (app.common.pprint/pprint data-2)
         ;; (app.common.pprint/pprint data-3)
         (= data data-3)))
     {:num 1000})))

(t/deftest set-flow-1
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        board-id (uuid/custom 3 3)
        data    (assoc-in (make-file-data file-id page-id)
                          [:pages-index page-id :objects board-id]
                          (cts/setup-shape {:id board-id :type :frame}))]

    (smt/check!
     (smt/for [change (sg/generator ch/schema:set-flow-change)]
       (let [change (cond-> (assoc change :page-id page-id)
                      (:params change) (assoc-in [:params :starting-frame] board-id))
             result (ch/process-changes data [change])]
         (= (:params change)
            (get-in result [:pages-index page-id :flows (:id change)]))))
     {:num 1000})))

(t/deftest set-flow-2
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        board-id (uuid/custom 3 3)
        data    (assoc-in (make-file-data file-id page-id)
                          [:pages-index page-id :objects board-id]
                          (cts/setup-shape {:id board-id :type :frame}))]

    (smt/check!
     (smt/for [change (->> (sg/generator ch/schema:set-flow-change)
                           (sg/filter :params))]
       (let [change1 (-> change
                         (assoc :page-id page-id)
                         (assoc-in [:params :starting-frame] board-id))
             result1 (ch/process-changes data [change1])

             change2 (assoc change1 :params nil)
             result2 (ch/process-changes result1 [change2])]

         (and (some? (:params change1))
              (= (:params change1)
                 (get-in result1 [:pages-index page-id :flows (:id change1)]))

              (nil? (:params change2))
              (nil? (get-in result2 [:pages-index page-id :flows])))))

     {:num 1000})))

(t/deftest set-default-grid-json-encode-decode
  (let [schema ch/schema:set-default-grid-change
        encode (sm/encoder schema (sm/json-transformer))
        decode (sm/decoder schema (sm/json-transformer))]
    (smt/check!
     (smt/for [data (sg/generator schema)]
       (let [data-1 (encode data)
             data-2 (json-roundtrip data-1)
             data-3 (decode data-2)]
         ;; (println "==========")
         ;; (app.common.pprint/pprint data-2)
         ;; (app.common.pprint/pprint data-3)
         ;; (println "==========")
         (= data data-3)))
     {:num 1000})))

(t/deftest set-default-grid-1
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        data    (make-file-data file-id page-id)]

    (smt/check!
     (smt/for [change (sg/generator ch/schema:set-default-grid-change)]
       (let [change (assoc change :page-id page-id)
             result (ch/process-changes data [change])]
         ;; (app.common.pprint/pprint change)
         (= (:params change)
            (get-in result [:pages-index page-id :default-grids (:grid-type change)]))))
     {:num 1000})))

(t/deftest set-default-grid-2
  (let [file-id (uuid/custom 2 2)
        page-id (uuid/custom 1 1)
        data    (make-file-data file-id page-id)]

    (smt/check!
     (smt/for [change (->> (sg/generator ch/schema:set-default-grid-change)
                           (sg/filter :params))]
       (let [change1 (assoc change :page-id page-id)
             result1 (ch/process-changes data [change1])

             change2 (assoc change1 :params nil)
             result2 (ch/process-changes result1 [change2])]

         ;; (app.common.pprint/pprint change1)

         (and (some? (:params change1))
              (= (:params change1)
                 (get-in result1 [:pages-index page-id :default-grids (:grid-type change1)]))

              (nil? (:params change2))
              (nil? (get-in result2 [:pages-index page-id :default-grids])))))

     {:num 1000})))

;; --- Candidate object ids

(defn- add-shape-change
  [page-id [id parent-id frame-id type]]
  {:type :add-obj :id id :page-id page-id
   :frame-id frame-id :parent-id parent-id
   :obj (cts/setup-shape
         {:id id :type type :name (name type)
          :frame-id frame-id :parent-id parent-id
          :x 0 :y 0 :width 10 :height 10})})

(defn- make-tree-data
  "A board with a group of two rects, a rect at the root, and two nested
  groups around a rect."
  [page-id ids]
  (ch/process-changes
   (make-file-data (uuid/custom 40 99) page-id)
   (mapv (partial add-shape-change page-id)
         [[(ids :board)  uuid/zero    uuid/zero    :frame]
          [(ids :group)  (ids :board) (ids :board) :group]
          [(ids :rect-a) (ids :group) (ids :board) :rect]
          [(ids :rect-b) (ids :group) (ids :board) :rect]
          [(ids :rect-c) uuid/zero    uuid/zero    :rect]
          [(ids :outer)  uuid/zero    uuid/zero    :group]
          [(ids :inner)  (ids :outer) uuid/zero    :group]
          [(ids :rect-d) (ids :inner) uuid/zero    :rect]])))

(def ^:private tree-ids
  (zipmap [:board :group :rect-a :rect-b :rect-c :outer :inner :rect-d :new]
          (map #(uuid/custom 40 %) (range 1 10))))

(defn- get-changed-ids
  [old-objects new-objects]
  (into #{}
        (filter #(not= (get old-objects %) (get new-objects %)))
        (set/union (set (keys old-objects)) (set (keys new-objects)))))

(defn- apply-and-get-candidates
  "Applies `changes`, checks that the candidates cover every changed id,
  and returns the candidates."
  [data page-id changes]
  (let [old-objects (get-in data [:pages-index page-id :objects])
        result      (ch/process-changes data changes)
        new-objects (get-in result [:pages-index page-id :objects])
        candidates  (ch/get-candidate-object-ids old-objects new-objects page-id changes)]
    (t/is (set/subset? (get-changed-ids old-objects new-objects) candidates)
          "Every changed object must be a candidate")
    candidates))

(t/deftest candidate-ids-of-added-shapes
  (let [page-id (uuid/custom 40 100)
        ids     tree-ids
        data    (make-tree-data page-id ids)]
    (t/testing "A shape added at the root gives the shape and the root"
      (t/is (= #{(ids :new) uuid/zero}
               (apply-and-get-candidates
                data page-id
                [(add-shape-change page-id [(ids :new) uuid/zero uuid/zero :rect])]))))
    (t/testing "A shape added inside a board gives the shape and the board"
      (t/is (= #{(ids :new) (ids :board)}
               (apply-and-get-candidates
                data page-id
                [(add-shape-change page-id [(ids :new) (ids :board) (ids :board) :rect])]))))))

(t/deftest candidate-ids-of-modified-shape
  (let [page-id (uuid/custom 40 100)
        ids     tree-ids
        data    (make-tree-data page-id ids)]
    (t/is (= #{(ids :rect-a)}
             (apply-and-get-candidates
              data page-id
              [{:type :mod-obj :id (ids :rect-a) :page-id page-id
                :operations [{:type :set :attr :name :val "renamed"}]}])))))

(t/deftest candidate-ids-of-deleted-group
  (let [page-id    (uuid/custom 40 100)
        ids        tree-ids
        data       (make-tree-data page-id ids)
        candidates (apply-and-get-candidates
                    data page-id
                    [{:type :del-obj :id (ids :group) :page-id page-id}])]
    (t/is (set/subset? #{(ids :group) (ids :rect-a) (ids :rect-b) (ids :board)}
                       candidates))))

(t/deftest candidate-ids-of-moved-group
  (let [page-id    (uuid/custom 40 100)
        ids        tree-ids
        data       (make-tree-data page-id ids)
        candidates (apply-and-get-candidates
                    data page-id
                    [{:type :mov-objects :page-id page-id
                      :parent-id (ids :board) :shapes [(ids :outer)]}])]
    (t/is (set/subset? #{(ids :outer) (ids :inner) (ids :rect-d) (ids :board) uuid/zero}
                       candidates))))

(t/deftest candidate-ids-of-registered-objects
  (let [page-id (uuid/custom 40 100)
        ids     tree-ids
        data    (make-tree-data page-id ids)
        rect    (get-in data [:pages-index page-id :objects (ids :rect-d)])
        moved   (gsh/move rect (gpt/point 100 0))
        data    (ch/process-changes
                 data
                 [{:type :mod-obj :id (ids :rect-d) :page-id page-id
                   :operations (mapv (fn [[attr val]] {:type :set :attr attr :val val})
                                     (select-keys moved [:x :y :selrect :points]))}])]
    (t/is (set/subset? #{(ids :inner) (ids :outer)}
                       (apply-and-get-candidates
                        data page-id
                        [{:type :reg-objects :page-id page-id :shapes [(ids :rect-d)]}])))))

(t/deftest candidate-ids-of-reordered-children
  (let [page-id (uuid/custom 40 100)
        ids     tree-ids
        data    (make-tree-data page-id ids)]
    (t/is (= #{(ids :group)}
             (apply-and-get-candidates
              data page-id
              [{:type :reorder-children :page-id page-id
                :parent-id (ids :group) :shapes [(ids :rect-b) (ids :rect-a)]}])))))

(t/deftest candidate-ids-ignore-other-pages
  (let [page-id (uuid/custom 40 100)
        ids     tree-ids
        data    (make-tree-data page-id ids)]
    (t/is (= #{}
             (ch/get-candidate-object-ids
              (get-in data [:pages-index page-id :objects])
              (get-in data [:pages-index page-id :objects])
              page-id
              [{:type :mod-obj :id (ids :rect-a) :page-id (uuid/custom 40 101)
                :operations [{:type :set :attr :name :val "renamed"}]}
               {:type :set-plugin-data :object-type :shape :object-id (ids :rect-a)
                :page-id page-id :namespace "ns" :key "k" :value "v"}])))))

;; --- Token values

(defn- make-token-values-data
  "File data with the frame `frame-id` and the rect `rect-id` in it on the
  root of `page-id`, the rect merged with `attrs`."
  [page-id frame-id rect-id attrs]
  (-> (make-file-data (uuid/custom 2 2) page-id)
      (update-in [:pages-index page-id :objects]
                 #(-> %
                      (assoc-in [uuid/zero :shapes] [frame-id rect-id])
                      (assoc frame-id (cts/setup-shape
                                       {:id frame-id
                                        :parent-id uuid/zero
                                        :frame-id uuid/zero
                                        :name "Frame"
                                        :type :frame}))
                      (assoc rect-id (-> (cts/setup-shape
                                          {:id rect-id
                                           :parent-id uuid/zero
                                           :frame-id uuid/zero
                                           :name "Rect"
                                           :type :rect})
                                         (merge attrs)))))))

(def ^:private token-values-attrs
  {:applied-tokens {:fill "color.brand"}
   :token-values {:fill "#ff0000"}})

(defn- get-token-values
  [data page-id id]
  (get-in data [:pages-index page-id :objects id :token-values] ::missing))

(t/deftest set-token-values-operation
  (let [page-id (uuid/custom 1 1)
        rect-id (uuid/custom 3 2)
        data    (make-token-values-data page-id (uuid/custom 3 1) rect-id
                                        {:applied-tokens {:fill "color.brand"
                                                          :r1 "radius"
                                                          :opacity "opacity"}})
        set-op  (fn [values]
                  {:type :mod-obj
                   :page-id page-id
                   :id rect-id
                   :operations [{:type :set-token-values :values values}]})]

    (t/testing "validates"
      (t/is (ch/valid-change? (set-op {:fill "#ff0000" :r1 nil})))
      (t/is (not (ch/valid-change? (set-op {"fill" "#ff0000"})))))

    (t/testing "sets the values of a shape without them"
      (let [res (ch/process-changes data [(set-op {:fill "#ff0000" :r1 4})])]
        (t/is (= {:fill "#ff0000" :r1 4} (get-token-values res page-id rect-id)))))

    (t/testing "removes the values set to nil"
      (let [res (ch/process-changes data [(set-op {:fill "#ff0000" :r1 4})
                                          (set-op {:r1 nil :opacity 0.5})])]
        (t/is (= {:fill "#ff0000" :opacity 0.5} (get-token-values res page-id rect-id)))))))

(t/deftest writes-mark-token-values-stale
  (let [page-id  (uuid/custom 1 1)
        frame-id (uuid/custom 3 1)
        rect-id  (uuid/custom 3 2)
        data     (make-token-values-data page-id frame-id rect-id token-values-attrs)
        mod-obj  (fn [& operations]
                   {:type :mod-obj :page-id page-id :id rect-id :operations (vec operations)})
        process  #(get-token-values (ch/process-changes data [%]) page-id rect-id)
        fills    [{:fill-color "#0000ff" :fill-opacity 1}]]

    (t/testing "a write to an attribute that a token may set"
      (t/is (= {} (process (mod-obj {:type :set :attr :fills :val fills}))))
      (t/is (= {} (process (mod-obj {:type :assign :value {:fills fills}})))))

    (t/testing "writes that keep the values"
      (t/is (= {:fill "#ff0000"}
               (process (mod-obj {:type :set :attr :name :val "Renamed"}))))
      (t/is (= {:fill "#ff0000"}
               (process (mod-obj {:type :set :attr :position-data :val nil}))))
      (t/is (= {:fill "#ff0000"}
               (process (mod-obj {:type :set
                                  :attr :applied-tokens
                                  :val {:fill "color.other"}}))))
      (t/is (= {:fill "#ff0000"}
               (process (mod-obj {:type :set-touched :touched nil})))))

    (t/testing "a write to an attribute that no token sets"
      (t/is (= {:fill "#ff0000"}
               (process (mod-obj {:type :set :attr :hidden :val true})))))))

(def ^:private placed-token-values-attrs
  {:applied-tokens {:fill "color.brand" :m1 "space"}
   :token-values {:fill "#ff0000" :m1 4}})

(t/deftest a-move-to-another-parent-marks-the-margins-stale
  (let [page-id  (uuid/custom 1 1)
        frame-id (uuid/custom 3 1)
        rect-id  (uuid/custom 3 2)
        data     (make-token-values-data page-id frame-id rect-id placed-token-values-attrs)
        res      (ch/process-changes data [{:type :mov-objects
                                            :page-id page-id
                                            :parent-id frame-id
                                            :shapes [rect-id]}])]
    (t/is (= {:fill "#ff0000"} (get-token-values res page-id rect-id)))))

(t/deftest a-move-in-the-same-parent-keeps-the-values
  (let [page-id (uuid/custom 1 1)
        rect-id (uuid/custom 3 2)
        data    (make-token-values-data page-id (uuid/custom 3 1) rect-id placed-token-values-attrs)
        res     (ch/process-changes data [{:type :mov-objects
                                           :page-id page-id
                                           :parent-id uuid/zero
                                           :index 0
                                           :shapes [rect-id]}])]
    (t/is (= {:fill "#ff0000" :m1 4} (get-token-values res page-id rect-id)))))

(t/deftest an-added-shape-gets-its-margins-stale
  (let [page-id (uuid/custom 1 1)
        rect-id (uuid/custom 3 2)
        id      (uuid/custom 3 3)
        data    (make-token-values-data page-id (uuid/custom 3 1) rect-id placed-token-values-attrs)
        obj     (-> (get-in data [:pages-index page-id :objects rect-id])
                    (assoc :id id))
        res     (ch/process-changes data [{:type :add-obj
                                           :page-id page-id
                                           :id id
                                           :parent-id uuid/zero
                                           :frame-id uuid/zero
                                           :obj obj}])]
    (t/is (= {:fill "#ff0000"} (get-token-values res page-id id)))))

(t/deftest writes-keep-shapes-without-token-values
  (let [page-id  (uuid/custom 1 1)
        frame-id (uuid/custom 3 1)
        rect-id  (uuid/custom 3 2)
        data     (make-token-values-data page-id frame-id rect-id
                                         {:applied-tokens {:fill "color.brand"}})
        res      (ch/process-changes
                  data
                  [{:type :mod-obj
                    :page-id page-id
                    :id rect-id
                    :operations [{:type :set
                                  :attr :fills
                                  :val [{:fill-color "#0000ff" :fill-opacity 1}]}]}
                   {:type :mov-objects
                    :page-id page-id
                    :parent-id frame-id
                    :shapes [rect-id]}])]
    (t/is (= ::missing (get-token-values res page-id rect-id)))))

(defn- move-change
  [file parent-id ids]
  {:type :mov-objects
   :page-id (thf/current-page-id file)
   :parent-id parent-id
   :shapes (vec ids)
   :index 0})

(defn- process-rejecting
  [file changes]
  (binding [ch/*reject-invalid-moves* true]
    (ch/process-changes (:data file) changes)))

(defn- raised-data
  [f]
  (try
    (f)
    nil
    (catch #?(:clj Exception :cljs :default) cause
      (ex-data cause))))

(defn- move-fixture
  []
  (-> (thf/sample-file :file1)
      (tho/add-frame :frame1)
      (tho/add-rect :rect1)
      (tho/add-simple-component-with-copy :c01 :main1 :main-child1 :copy1)))

(t/deftest mov-objects-to-missing-parent-raises-when-rejecting
  (let [file    (move-fixture)
        changes [(move-change file (uuid/next) [(thi/id :rect1)])]
        data    (raised-data #(process-rejecting file changes))]
    (t/is (= :validation (:type data)))
    (t/is (= :invalid-move (:code data)))
    (t/is (= :parent-not-found (-> data :details first :reason)))
    (t/is (= :invalid-move (-> data :details first :code)))))

(t/deftest mov-objects-into-component-copy-is-skipped-when-rejecting
  (let [file    (move-fixture)
        changes [(move-change file (thi/id :copy1) [(thi/id :rect1)])]
        data'   (volatile! nil)]
    (t/is (nil? (raised-data #(vreset! data' (process-rejecting file changes)))))
    (t/is (= (without-modified-at (:data file))
             (without-modified-at @data')))))

(t/deftest mov-objects-reorder-inside-component-copy-is-skipped-when-rejecting
  (let [file       (move-fixture)
        copy-child (first (:shapes (ths/get-shape file :copy1)))
        changes    [(move-change file (thi/id :copy1) [copy-child])]
        data'      (volatile! nil)]
    (t/is (nil? (raised-data #(vreset! data' (process-rejecting file changes)))))
    (t/is (= (without-modified-at (:data file))
             (without-modified-at @data')))))

(t/deftest mov-objects-of-missing-shape-raises-when-rejecting
  (let [file    (move-fixture)
        missing (uuid/next)
        changes [(move-change file (thi/id :frame1) [missing])]
        data    (raised-data #(process-rejecting file changes))]
    (t/is (= :invalid-move (:code data)))
    (t/is (= :shape-not-found (-> data :details first :reason)))
    (t/is (= [missing] (-> data :details first :shape-ids)))))

(t/deftest mov-objects-valid-move-applies-when-rejecting
  (let [file    (move-fixture)
        changes [(move-change file (thi/id :frame1) [(thi/id :rect1)])]
        data'   (process-rejecting file changes)
        file'   (assoc file :data data')]
    (t/is (= (thi/id :frame1) (:parent-id (ths/get-shape file' :rect1))))))

(t/deftest mov-objects-invalid-moves-are-skipped-by-default
  (let [file    (move-fixture)
        changes [(move-change file (uuid/next) [(thi/id :rect1)])
                 (move-change file (thi/id :copy1) [(thi/id :rect1)])
                 (move-change file (thi/id :frame1) [(uuid/next)])]
        data'   (ch/process-changes (:data file) changes)]
    (t/is (= (without-modified-at (:data file))
             (without-modified-at data')))))

(t/deftest mov-objects-empty-shapes-never-raises
  (let [file    (move-fixture)
        changes [(move-change file (uuid/next) [])]]
    (t/is (nil? (raised-data #(process-rejecting file changes))))))

(t/deftest apply-changes-local-skips-validate-shapes
  ;; The builder applies pending changes to a local copy of the data, which
  ;; has neither the real file id nor the libraries, so a :validate-shapes
  ;; change must not run there. On CLJS it would report false errors.
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-simple-component :c01 :m01 :r01))
        page    (thf/current-page file)
        main    (ths/get-shape file :m01)
        comp-id (:id (thc/get-component file :c01))

        changes (-> (pcb/empty-changes nil)
                    (pcb/with-page-id (:id page))
                    (pcb/with-library-data (:data file))
                    (pcb/with-objects (:objects page))
                    (pcb/validate-shapes (:id page) [(:id main)] "test")
                    (pcb/update-component comp-id (fn [c] (assoc c :name "New name"))
                                          {:apply-changes-local-library? true}))]

    (t/is (= 2 (count (:redo-changes changes))))))

(t/deftest update-shapes-without-page-skips-validation
  ;; generate-update-shapes only validates when the changes have a page. For
  ;; changes on a component container it must not fail on the page-id getter.
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-simple-component :c01 :m01 :r01))
        page    (thf/current-page file)
        main    (ths/get-shape file :m01)
        comp    (thc/get-component file :c01)

        changes (cls/generate-update-shapes (-> (pcb/empty-changes nil)
                                                (pcb/with-container (ctn/make-container comp :component)))
                                            [(:id main)]
                                            #(assoc % :name "New name")
                                            (:objects page)
                                            {})]

    (t/is (seq (:redo-changes changes)))
    (t/is (not-any? #(= :validate-shapes (:type %)) (:redo-changes changes)))))

(t/deftest update-shapes-on-page-validates-the-instance
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-simple-component :c01 :m01 :r01))
        page    (thf/current-page file)
        main    (ths/get-shape file :m01)

        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            [(:id main)]
                                            #(assoc % :x 10)
                                            (:objects page)
                                            {})]

    (t/is (some #(= :validate-shapes (:type %)) (:redo-changes changes)))))

(t/deftest update-shapes-with-skip-validation-does-not-validate
  ;; Transforms only change geometry, so they skip the validation of the
  ;; whole instance, which could stop on copies not synced yet.
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-simple-component :c01 :m01 :r01))
        page    (thf/current-page file)
        main    (ths/get-shape file :m01)

        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            [(:id main)]
                                            #(assoc % :x 10)
                                            (:objects page)
                                            {:skip-validation? true})]

    (t/is (seq (:redo-changes changes)))
    (t/is (not-any? #(= :validate-shapes (:type %)) (:redo-changes changes)))))

(t/deftest skip-validate-changes
  (let [changes [{:type :mod-obj :id (uuid/next)}
                 {:type :validate-shapes :page-id (uuid/next) :shape-ids []}
                 {:type :del-obj :id (uuid/next)}]]
    (t/is (= [:mod-obj :del-obj]
             (map :type (ch/skip-validate-changes changes))))))
(t/deftest structural-changes-in-a-deleted-main-trigger-its-component-sync
  (let [component-id (uuid/next)
        id (uuid/next)
        parent-id (uuid/next)]
    (doseq [change [{:type :add-obj :id id :parent-id parent-id}
                    {:type :del-obj :id id}
                    {:type :mov-objects :parent-id parent-id :shapes [id]}]]
      (t/is (= #{component-id}
               (ch/components-changed {} (assoc change :component-id component-id)))))))
