;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-delta-test
  (:require
   [app.common.files.changes :as cpc]
   [app.common.transit :as transit]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.util.pointer-map :as pmap]
   [clojure.core.protocols :as cp]
   [clojure.set :as set]
   [clojure.test :as t]
   [save-validation-delta :as delta]))

(def ^:private owner (uuid/custom 1 1))
(def ^:private page (uuid/custom 1 2))
(def ^:private other (uuid/custom 1 3))
(def ^:private leaf (uuid/custom 2 0))
(def ^:private sibling (uuid/custom 2 1))
(def ^:private path [:pages-index page :objects])

(defn- rect
  [id]
  (cts/setup-shape {:id id :type :rect :name "Before" :x 0 :y 0 :width 10 :height 10
                    :parent-id uuid/zero :frame-id uuid/zero}))

(defn- make-data
  [n]
  (let [raw (into {} (map (fn [i]
                            (let [id (uuid/custom 2 i)]
                              [id (transit/encode-str (rect id))])))
                  (range n))]
    {:id owner
     :pages [page other]
     :pages-index {page {:id page :name "Page" :objects (omap/from-data raw)}
                   other (pmap/create (uuid/next) {:file-id owner})}
     :components (pmap/create (uuid/next) {:file-id owner})}))

(defn- rename
  [data value]
  (cpc/process-changes data [{:type :mod-obj :id leaf :page-id page
                              :operations [{:type :set :attr :name :val value}]}]))

(defn- materialize
  "Use the public API only, on small fixtures, after observing the detector."
  [objects]
  (into {} (map (fn [[id shape]] [id (into {} shape)])) objects))

(defn- reference
  [before after]
  (let [a    (materialize before)
        b    (materialize after)
        old  (set (keys a))
        new  (set (keys b))
        diff (fn [id]
               (let [left  (get a id)
                     right (get b id)
                     attrs (set/union (set (keys left)) (set (keys right)))
                     delta (set (remove #(= (find left %) (find right %)) attrs))]
                 (when (seq delta) [id delta])))]
    {:added (set/difference new old)
     :removed (set/difference old new)
     :modified (into {} (keep diff) (set/intersection old new))}))

(defn- check-delta
  [before after]
  (let [left   (get-in before path)
        right  (get-in after path)
        a      (cp/datafy left)
        b      (cp/datafy right)
        result (delta/detect before after page)]
    (t/is (= :delta (:mode result)))
    (t/is (= (+ (count left) (count right)) (:inspected result)))
    (t/is (= a (cp/datafy left)))
    (t/is (= b (cp/datafy right)))
    (t/is (= (reference left right) (select-keys result [:added :removed :modified])))
    result))

(t/deftest reading-an-entry-is-not-a-write
  (let [base (make-data 2)
        copy (update-in base path omap/create)]
    (t/is (= sibling (:id (get-in copy (conj path sibling)))))
    (let [result (check-delta base copy)]
      (t/is (zero? (:candidates result)))
      (t/is (= {} (:modified result))))))

(t/deftest a-new-shape-has-no-old-value
  (let [base (make-data 1)]
    (t/is (= #{sibling} (:added (check-delta base (update-in base path assoc sibling (rect sibling))))))))

(t/deftest deleting-a-cold-entry-leaves-no-pending-marker
  (let [base (make-data 2)]
    (t/is (= #{leaf} (:removed (check-delta base (update-in base path dissoc leaf)))))))

(t/deftest same-count-does-not-imply-same-keys
  (let [base   (make-data 1)
        edited (update-in base path #(-> % (dissoc leaf) (assoc sibling (rect sibling))))
        result (check-delta base edited)]
    (t/is (= 2 (:candidates result)))
    (t/is (= #{leaf} (:removed result)))
    (t/is (= #{sibling} (:added result)))))

(t/deftest delete-and-reinsert-the-same-shape
  (let [base   (make-data 1)
        shape  (get-in base (conj path leaf))
        edited (update-in base path #(-> % (dissoc leaf) (assoc leaf shape)))]
    (t/is (= {} (:modified (check-delta base edited))))))

(t/deftest repeated-writes-compare-the-final-shape
  (let [base   (make-data 2)
        edited (-> base (rename "First") (rename "Last"))
        result (check-delta base edited)]
    (t/is (= 1 (:candidates result)))
    (t/is (= {leaf #{:name}} (:modified result)))))

(t/deftest writing-back-the-original-value-is-a-candidate-not-a-modification
  (let [base   (make-data 2)
        result (check-delta base (-> base (rename "First") (rename "Before")))]
    (t/is (= 1 (:candidates result)))
    (t/is (= #{leaf} (:unchanged result)))
    (t/is (= {} (:modified result)))))

(t/deftest two-pending-shapes-need-their-own-values
  (let [base (rename (make-data 2) "First")]
    (t/is (= {leaf #{:name}} (:modified (check-delta base (rename base "Last")))))))

(t/deftest missing-and-nil-attributes-differ-in-both-directions
  (let [base   (assoc-in (make-data 1) (into path [leaf :old]) nil)
        edited (update-in base (conj path leaf) #(-> % (dissoc :old) (assoc :new nil)))]
    (t/is (= {leaf #{:old :new}} (:modified (check-delta base edited))))))

(t/deftest previously-compacted-write-survives-a-cold-reload
  (let [base   (make-data 2)
        edited (update-in (rename base "After") path omap/create)]
    (t/is (= {leaf #{:name}} (:modified (check-delta base edited))))))

(t/deftest equal-bytes-after-compaction-do-not-prove-a-cache-only-read
  (let [base   (make-data 1)
        old    (get-in base (conj path leaf))
        cold   (update-in base path omap/create)
        edited (update-in (assoc-in cold (conj path leaf) old) path omap/compact)
        raw    (fn [data] (get (:data (cp/datafy (get-in data path))) leaf))]
    (t/is (= (raw cold) (raw edited)))
    (t/is (not (identical? (raw cold) (raw edited))))
    (t/is (= 1 (:candidates (check-delta cold edited))))))

(t/deftest different-transit-strings-can-describe-the-same-shape
  (let [base   (make-data 2)
        raw    (:data (cp/datafy (get-in base path)))
        edited (assoc-in base path (omap/from-data (update raw leaf str " ")))
        result (check-delta base edited)]
    (t/is (= 1 (:candidates result)))
    (t/is (= {} (:modified result)))))

(t/deftest equal-sequences-can-have-different-schema-types
  (let [base   (assoc-in (make-data 1) (conj path leaf :fills) [{:values [1]}])
        edited (assoc-in base (conj path leaf :fills) [{:values '(1)}])]
    (t/is (= {leaf #{:fills}} (:modified (delta/detect base edited page))))))

(t/deftest plugin-writes-are-visible-without-change-candidates
  (let [base   (make-data 2)
        change {:type :set-plugin-data :object-type :shape :page-id page :object-id sibling
                :namespace :plugin :key "key" :value "value"}
        edited (cpc/process-changes base [change])]
    (t/is (= {sibling #{:plugin-data}} (:modified (check-delta base edited))))))

(t/deftest modified-page-pointers-can-share-an-id
  (let [base   (binding [pmap/*metadata* {:file-id owner}]
                 (update-in (make-data 2) [:pages-index page] pmap/wrap))
        edited (rename base "After")]
    (t/is (= (pmap/get-id (get-in base [:pages-index page]))
             (pmap/get-id (get-in edited [:pages-index page]))))
    (t/is (= {leaf #{:name}} (:modified (check-delta base edited))))))

(t/deftest missing-pending-value-is-not-a-deletion
  (let [base   (make-data 1)
        edited (assoc-in base path (omap/from-data {leaf nil}))]
    (t/is (= :full (:mode (delta/detect base edited page))))))

(t/deftest an-inconsistent-shape-id-is-not-an-attribute-change
  (let [base (make-data 1)]
    (t/is (= :full (:mode (delta/detect base (assoc-in base (conj path leaf) (rect sibling)) page))))))

(t/deftest a-known-id-mismatch-is-not-hidden-by-compaction
  (let [base (update-in (assoc-in (make-data 1) (conj path leaf) (rect sibling)) path omap/compact)]
    (t/is (= :full (:mode (delta/detect base base page))))))

(t/deftest unreadable-candidate-does-not-produce-a-delta
  (let [base   (make-data 1)
        edited (assoc-in base path (omap/from-data {leaf "not Transit"}))]
    (t/is (= :full (:mode (delta/detect base edited page))))))

(t/deftest a-non-shape-candidate-does-not-produce-a-delta
  (let [base   (make-data 1)
        edited (assoc-in base (conj path leaf) {:id leaf})]
    (t/is (= :full (:mode (delta/detect base edited page))))))

(t/deftest an-unsupported-encoded-value-cannot-establish-equality
  (let [base (assoc-in (make-data 1) path (omap/from-data {leaf 42}))]
    (t/is (= :full (:mode (delta/detect base base page))))))

(t/deftest a-plain-object-map-is-not-a-serialized-base
  (let [base (make-data 1)]
    (t/is (= :full (:mode (delta/detect base (assoc-in base path {}) page))))))

(t/deftest a-replaced-page-name-invalidates-the-scope
  (let [base (make-data 1)]
    (t/is (= :full (:mode (delta/detect base (assoc-in base [:pages-index page :name] "New") page))))))

(t/deftest a-different-page-owner-invalidates-the-scope
  (let [base   (binding [pmap/*metadata* {:file-id owner}]
                 (update-in (make-data 1) [:pages-index page] pmap/wrap))
        edited (update-in base [:pages-index page] vary-meta assoc :file-id (uuid/next))]
    (t/is (= :full (:mode (delta/detect base edited page))))))

(t/deftest a-wrong-page-id-cannot-authorize-an-object-comparison
  (let [base (assoc-in (make-data 1) [:pages-index page :id] other)]
    (t/is (= :full (:mode (delta/detect base (rename base "After") page))))))

(t/deftest a-replaced-page-key-invalidates-the-scope
  (let [base   (make-data 1)
        edited (update base :pages-index set/rename-keys {other (uuid/next)})]
    (t/is (= :full (:mode (delta/detect base edited page))))))

(t/deftest a-second-modified-page-is-not-proven-by-its-pointer-id
  (let [base   (assoc-in (make-data 1) [:pages-index other] (pmap/wrap {:name "Other"}))
        edited (assoc-in base [:pages-index other :name] "New")]
    (t/is (= :full (:mode (delta/detect base edited page))))))

(t/deftest a-non-page-write-invalidates-the-scope
  (let [base (make-data 1)]
    (t/is (= :full (:mode (delta/detect base (assoc base :tokens-status nil) page))))))

(t/deftest cold-pointers-are-never-loaded-for-a-comparison
  (let [base (make-data 1)]
    (t/is (= :full (:mode (delta/detect base base other))))
    (t/is (not (pmap/loaded? (get-in base [:pages-index other]))))))

(t/deftest checking-a-component-touch-does-not-load-cold-components
  (let [base (make-data 1)]
    (t/is (not (delta/component-touch? base base page leaf other)))
    (t/is (not (pmap/loaded? (:components base))))))

(t/deftest a-component-touch-cannot-cover-a-second-timestamp
  (let [base    (assoc (make-data 1) :components
                       {other   {:id other :main-instance-id leaf :main-instance-page page}
                        sibling {:id sibling}})
        now     (java.time.Instant/now)
        touched (assoc-in base [:components other :modified-at] now)
        extra   (assoc-in touched [:components sibling :modified-at] now)]
    (t/is (delta/component-touch? base touched page leaf other))
    (t/is (not (delta/component-touch? base extra page leaf other)))))

(t/deftest entry-budget-rejects-the-whole-comparison
  (let [base (make-data 2)]
    (t/is (= {:mode :full :reason :entry-limit}
             (delta/detect base (rename base "After") page {:max-entries 3})))))

(t/deftest candidate-budget-does-not-return-a-partial-delta
  (let [base   (make-data 2)
        edited (-> (rename base "After") (update-in path dissoc sibling))]
    (t/is (= {:mode :full :reason :candidate-limit}
             (delta/detect base edited page {:max-candidates 1})))))

(t/deftest candidate-budget-also-covers-additions
  (let [base   (make-data 1)
        edited (assoc-in base (conj path sibling) (rect sibling))]
    (t/is (= {:mode :full :reason :candidate-limit}
             (delta/detect base edited page {:max-candidates 0})))))

(defn- count-decodes
  [before edited n]
  (let [decodes (volatile! 0)
        decode  transit/decode-str
        result  (with-redefs [transit/decode-str (fn [raw & [opts]]
                                                   (vswap! decodes inc)
                                                   (decode raw opts))]
                  (delta/detect before edited page))]
    (t/is (= {leaf #{:name}} (:modified result)))
    (t/is (= (* 2 n) (:inspected result)))
    (t/is (= 1 (:candidates result)))
    @decodes))

(defn- measure-cold-edit
  [n]
  (let [base   (make-data n)
        edited (update-in (rename base "After") path omap/create)
        before (update-in base path omap/create)]
    (count-decodes before edited n)))

(t/deftest a-fixed-cold-edit-only-decodes-the-two-candidate-values
  (t/is (= 2 (measure-cold-edit 4) (measure-cold-edit 1024))))

(t/deftest reading-the-rest-of-the-page-after-a-rename-needs-no-extra-decodes
  (let [base   (make-data 32)
        edited (rename base "After")]
    (t/is (= 32 (count (materialize (get-in edited path)))))
    (t/is (zero? (count-decodes base edited 32)))))

(defn- two-pages
  [n]
  (let [a (make-data n)
        b (make-data n)]
    (-> a
        (assoc :components {leaf {:id leaf :name "Main"}})
        (assoc-in [:pages-index other] (assoc (get-in b [:pages-index page]) :id other)))))

(defn- edit-both
  [data]
  (-> data
      (rename "Edited")
      (assoc-in [:pages-index other :name] "Renamed")
      (assoc-in [:pages-index other :objects leaf :opacity] 0.7)
      (assoc-in [:components leaf :name] "Changed")
      (assoc :options {:base-font-size "16"})))

(t/deftest batch-keeps-equal-shape-ids-in-different-containers
  (let [a      (two-pages 2)
        result (delta/detect-batch a (edit-both a))
        before (two-pages 2)
        after  (edit-both before)
        oracle (fn [id]
                 (let [path [:pages-index id :objects]]
                   (reference (get-in before path) (get-in after path))))]
    (t/is (= :delta (:mode result)))
    (t/is (= #{:options} (:file result)))
    (t/is (= #{:name} (get-in result [:pages other :fields])))
    (t/is (= {leaf #{:name}} (:components result)))
    (t/is (= 1 (:records result)))
    (t/is (= (oracle page) (select-keys (get-in result [:pages page]) [:added :removed :modified])))
    (t/is (= (oracle other) (select-keys (get-in result [:pages other]) [:added :removed :modified])))))

(t/deftest batch-limits-are-shared-and-never-return-a-prefix
  (let [a (two-pages 2)
        b (edit-both a)]
    (t/is (= :delta (:mode (delta/detect-batch a b {:max-entries 8 :max-candidates 2}))))
    (t/is (= {:mode :full :reason :entry-limit} (delta/detect-batch a b {:max-entries 7})))
    (t/is (= {:mode :full :reason :candidate-limit} (delta/detect-batch a b {:max-candidates 1})))
    (t/is (= :full (:mode (delta/detect-batch a (update b :pages-index dissoc other)))))))

(t/deftest a-set-may-hide-a-nested-representation-change
  (let [a (assoc-in (make-data 1) (conj path leaf :future) #{[1]})
        b (assoc-in a (conj path leaf :future) #{'(1)})]
    (t/is (= #{:future} (get-in (delta/detect a b page) [:modified leaf])))))

(t/deftest batch-does-not-force-intact-pointers
  (let [a      (make-data 2)
        b      (-> (rename a "Before") (update-in path dissoc sibling)
                   (assoc-in (conj path other) (rect other)))
        result (delta/detect-batch a b)]
    (t/is (= {:removed #{sibling} :added #{other} :unchanged #{leaf}}
             (select-keys (get-in result [:pages page]) [:removed :added :unchanged])))
    (t/is (not (pmap/loaded? (:components a))))
    (t/is (not (pmap/loaded? (get-in a [:pages-index other]))))))
