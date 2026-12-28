;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files.component-index-test
  (:require
   [app.common.files.changes :as cfc]
   [app.common.files.component-index :as cfci]
   [app.common.schema.test :as smt]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.composable.gen :as cg]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.component :as ctk]
   [app.common.types.file :as ctf]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- get-instance-ids
  "The ids of the instances of `component-id` by container, as the index
  finds them."
  [index file-data library-id component-id]
  (mapv (fn [[container shapes]]
          [(:id container) (mapv :id shapes)])
        (cfci/get-instances index file-data library-id component-id)))

(defn- scan-instance-ids
  "As `get-instance-ids`, reading every shape of the file."
  [file-data library-id component-id]
  (into []
        (keep (fn [container]
                (when-let [shapes (->> (vals (:objects container))
                                       (filter #(ctk/instance-of? % library-id component-id))
                                       (seq))]
                  [(:id container) (mapv :id shapes)])))
        (ctf/object-containers-seq file-data)))

(defn- add-nesting-component
  "`file` with a component `label`, whose main `root-label` holds a copy
  `head-label` of the component `inner-label`."
  [file label root-label inner-label head-label]
  (-> file
      (tho/add-frame root-label)
      (thc/instantiate-component inner-label head-label :parent-label root-label)
      (thc/make-component label root-label)))

(defn- sample-file
  "Component :outer holds a copy of :inner. Each has a copy in the first
  page and :inner another in the second."
  []
  (-> (thf/sample-file :file1 :page-label :page1)
      (tho/add-simple-component :inner :inner-root :inner-child)
      (add-nesting-component :outer :outer-root :inner :outer-head)
      (thc/instantiate-component :inner :inner-copy)
      (thc/instantiate-component :outer :outer-copy)
      (thf/add-sample-page :page2)
      (thc/instantiate-component :inner :inner-copy2)))

(defn- advance
  "The data of `file` after `changes`, and the index of `file` advanced over
  them."
  [file changes]
  (let [data  (:data file)
        data' (cfc/process-changes data changes false)]
    [data' (cfci/advance (cfci/build-index data) data' changes)]))

(t/deftest a-new-index-finds-what-a-scan-finds-in-its-order
  (let [file  (sample-file)
        data  (:data file)
        index (cfci/build-index data)]
    (doseq [label [:inner :outer]]
      (t/is (= (scan-instance-ids data (:id file) (thi/id label))
               (get-instance-ids index data (:id file) (thi/id label)))))
    (t/is (= #{(thi/id :page1) (thi/id :page2)}
             (into #{} (map first) (get-instance-ids index data (:id file) (thi/id :inner)))))))

(t/deftest an-instance-of-another-library-is-left-out
  (let [file  (sample-file)
        data  (:data file)
        index (cfci/build-index data)]
    (t/is (empty? (get-instance-ids index data (uuid/next) (thi/id :inner))))))

(t/deftest an-added-copy-and-the-heads-in-it-are-found
  (let [file       (sample-file)
        page-id    (thi/id :page2)
        page       (thf/get-page file :page1)
        copy-id    (thi/id :outer-copy)
        head-id    (first (:shapes (ths/get-shape (thf/switch-to-page file :page1) :outer-copy)))
        objects    (:objects page)
        [new-copy-id new-head-id] [(uuid/next) (uuid/next)]
        changes    [{:type :add-obj :id new-copy-id :page-id page-id
                     :parent-id uuid/zero :frame-id uuid/zero
                     :obj (assoc (get objects copy-id) :id new-copy-id :shapes [])}
                    {:type :add-obj :id new-head-id :page-id page-id
                     :parent-id new-copy-id :frame-id new-copy-id
                     :obj (assoc (get objects head-id) :id new-head-id :shapes []
                                 :parent-id new-copy-id :frame-id new-copy-id)}]
        [data' index'] (advance file changes)
        ids-in     (fn [label]
                     (into #{} (mapcat second)
                           (get-instance-ids index' data' (:id file) (thi/id label))))]
    (t/is (contains? (ids-in :outer) new-copy-id))
    (t/is (contains? (ids-in :inner) new-head-id))))

(t/deftest a-deleted-copy-is-not-found
  (let [file (sample-file)
        [data' index'] (advance file [{:type :del-obj :id (thi/id :inner-copy2) :page-id (thi/id :page2)}])]
    (t/is (= (scan-instance-ids data' (:id file) (thi/id :inner))
             (get-instance-ids index' data' (:id file) (thi/id :inner))))
    (t/is (= [(thi/id :page1)]
             (mapv first (get-instance-ids index' data' (:id file) (thi/id :inner)))))))

(defn- finds-swapped-copy?
  "Whether the index finds :inner-copy2 among the instances of the component
  `label`, after `operation` made it an instance of :outer."
  [operation label]
  (let [file           (sample-file)
        [data' index'] (advance file [{:type       :mod-obj
                                       :id         (thi/id :inner-copy2)
                                       :page-id    (thi/id :page2)
                                       :operations [(operation (thi/id :outer))]}])]
    (contains? (into #{} (mapcat second)
                     (get-instance-ids index' data' (:id file) (thi/id label)))
               (thi/id :inner-copy2))))

(t/deftest a-copy-with-its-component-set-is-found-in-the-new-one-only
  (let [operation (fn [id] {:type :set :attr :component-id :val id :ignore-touched true})]
    (t/is (false? (finds-swapped-copy? operation :inner)))
    (t/is (true? (finds-swapped-copy? operation :outer)))))

(t/deftest a-copy-with-its-component-assigned-is-found-in-the-new-one-only
  (let [operation (fn [id] {:type :assign :value {:component-id id} :ignore-touched true})]
    (t/is (false? (finds-swapped-copy? operation :inner)))
    (t/is (true? (finds-swapped-copy? operation :outer)))))

(t/deftest the-shapes-of-a-deleted-component-are-found
  (let [file (sample-file)
        [data' index'] (advance file [{:type :del-component :id (thi/id :outer)}])]
    (t/is (= (scan-instance-ids data' (:id file) (thi/id :inner))
             (get-instance-ids index' data' (:id file) (thi/id :inner))))
    (t/is (contains? (into #{} (map first)
                           (get-instance-ids index' data' (:id file) (thi/id :inner)))
                     (thi/id :outer)))))

(t/deftest a-copy-in-a-new-page-is-found
  (let [file    (sample-file)
        page    (assoc (thf/get-page file :page2) :id (uuid/next) :name "Copy")
        [data' index'] (advance file [{:type :add-page :id (:id page) :page page}])]
    (t/is (contains? (into #{} (map first)
                           (get-instance-ids index' data' (:id file) (thi/id :inner)))
                     (:id page)))))

(t/deftest inner-components-sort-before-those-that-hold-them
  (let [file (-> (thf/sample-file :file1)
                 (tho/add-simple-component :a :a-root :a-child)
                 (add-nesting-component :b :b-root :a :b-head)
                 (add-nesting-component :c :c-root :b :c-head)
                 ;; :d holds :c and, by a shorter path, :a
                 (tho/add-frame :d-root)
                 (thc/instantiate-component :a :d-head-a :parent-label :d-root)
                 (thc/instantiate-component :c :d-head-c :parent-label :d-root)
                 (thc/make-component :d :d-root)
                 (tho/add-simple-component :other :other-root :other-child))
        data (:data file)]
    (t/is (= [:a :b :c :d]
             (mapv thi/label
                   (cfci/sort-by-dependency (cfci/build-index data) data [(thi/id :a)]))))))

(t/deftest a-deleted-component-sorts-between-those-it-holds-and-those-that-hold-it
  (let [file  (-> (thf/sample-file :file1)
                  (tho/add-simple-component :a :a-root :a-child)
                  (add-nesting-component :b :b-root :a :b-head)
                  (add-nesting-component :c :c-root :b :c-head))
        [data index] (advance file [{:type :del-component :id (thi/id :b)}
                                    {:type :del-obj :id (thi/id :b-root) :page-id (thf/current-page-id file)}])]
    (t/is (= [:a :b :c]
             (mapv thi/label
                   (cfci/sort-by-dependency index data [(thi/id :a)]))))))

(t/deftest components-that-hold-each-other-sort-once
  (let [file (-> (thf/sample-file :file1)
                 (tho/add-simple-component :a :a-root :a-child)
                 (add-nesting-component :b :b-root :a :b-head)
                 ;; A damaged file: the main of :a holds a copy of :b
                 (ths/update-shape :a-child :component-id (thi/id :b)))
        data (:data file)]
    (t/is (= #{(thi/id :a) (thi/id :b)}
             (set (cfci/sort-by-dependency (cfci/build-index data) data [(thi/id :a)]))))))

(defn- finds-every-instance?
  "Whether `index` finds the same instances of each component as a scan of
  `file-data`."
  [index file-data]
  (let [instances (for [container (ctf/object-containers-seq file-data)
                        shape     (vals (:objects container))
                        :when     (:component-id shape)]
                    [[(:component-file shape) (:component-id shape)] (:id container) (:id shape)])]
    (every? (fn [[[library-id component-id] instances]]
              (= (into #{} (map (comp vec rest)) instances)
                 (into #{}
                       (mapcat (fn [[container-id shape-ids]]
                                 (map #(vector container-id %) shape-ids)))
                       (get-instance-ids index file-data library-id component-id))))
            (group-by first instances))))

(defn- run-program
  "Run a random program for the syncs it makes. Whether its own checks pass
  is for `composable-gen-test` to tell."
  [program]
  (try
    (cg/run program)
    (catch #?(:clj Throwable :cljs :default) _
      nil)))

(defn- check-carried-index
  "Check, in the syncs that random programs of `program-gen` run, that each
  index carried over the changes of a sync finds every instance."
  [program-gen]
  (let [advance cfci/advance
        checked (atom 0)]
    (smt/check!
     (smt/for [program program-gen]
       (let [missed (atom 0)]
         (with-redefs [cfci/advance (fn [index file-data changes]
                                      (let [index (advance index file-data changes)]
                                        (swap! checked inc)
                                        (when-not (finds-every-instance? index file-data)
                                          (swap! missed inc))
                                        index))]
           (run-program program))
         (zero? @missed)))
     :max-size 30
     :default-num 40)
    (t/is (pos? @checked))))

(t/deftest ^:generative an-index-carried-over-swaps-finds-every-instance
  (check-carried-index cg/swap-program-gen))

(t/deftest ^:generative an-index-carried-over-structure-edits-finds-every-instance
  (check-carried-index cg/structure-program-gen))
