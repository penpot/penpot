;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.objects-map-test
  (:require
   #?(:clj [app.common.fressian :as fres])
   [app.common.json :as json]
   [app.common.pprint :as pp]
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.common.schema.test :as smt]
   [app.common.transit :as transit]
   [app.common.types.objects-map :as omap]
   [app.common.types.path :as path]
   [app.common.types.plugins :refer [schema:plugin-data]]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.datafy :refer [datafy]]
   [clojure.test :as t]
   [cuerdas.core :as str]))

(t/deftest basic-operations
  (t/testing "assoc"
    (let [id  (uuid/custom 0 1)
          id' (uuid/custom 0 2)
          obj (-> (omap/create) (assoc id {:foo 1}))]
      (t/is (not= id id'))
      (t/is (not (contains? obj id')))
      (t/is (contains? obj id))))

  (t/testing "assoc-with-non-uuid-keys"
    (let [obj (-> (omap/create)
                  (assoc :a {:foo 1})
                  (assoc :b {:bar 1}))]
      (t/is (not (contains? obj :c)))
      (t/is (contains? obj :a))
      (t/is (contains? obj :b))))

  (t/testing "dissoc"
    (let [id  (uuid/custom 0 1)
          obj (-> (omap/create) (assoc id {:foo 1}))]
      (t/is (contains? obj id))
      (let [obj (dissoc obj id)]
        (t/is (not (contains? obj id))))))

  (t/testing "seq"
    (let [id  (uuid/custom 0 1)
          obj (-> (omap/create) (assoc id 1))]
      (t/is (contains? obj id))
      (let [[entry] (seq obj)]
        (t/is (map-entry? entry))
        (t/is (= (key entry) id))
        (t/is (= (val entry) 1)))))

  (t/testing "cons & count"
    (let [obj (into (omap/create) [[uuid/zero 1]])]
      (t/is (contains? obj uuid/zero))
      (t/is (= 1 (count obj)))
      (t/is (omap/objects-map? obj))))

  (t/testing "wrap"
    (let [obj1 (omap/wrap {})
          tmp  (omap/create)
          obj2 (omap/wrap tmp)]
      (t/is (omap/objects-map? obj1))
      (t/is (omap/objects-map? obj2))
      (t/is (identical? tmp obj2))
      (t/is (= 0 (count obj1)))
      (t/is (= 0 (count obj2))))))

(t/deftest internal-state
  (t/testing "modified & compact"
    (let [obj (-> (omap/create)
                  (assoc :a 1)
                  (assoc :b 2))]
      (t/is (= 2 (count obj)))
      (t/is (-> obj datafy :modified))
      (let [obj (omap/compact obj)]
        (t/is (not (-> obj datafy :modified))))))

  (t/testing "create from other"
    (let [obj1 (-> (omap/create)
                   (assoc :a {:foo 1})
                   (assoc :b {:bar 2}))
          obj2 (omap/create obj1)]

      (t/is (not (identical? obj1 obj2)))
      (t/is (= obj1 obj2))
      (t/is (= (hash obj1) (hash obj2)))
      (t/is (= (get obj1 :a) (get obj2 :a)))
      (t/is (= (get obj1 :b) (get obj2 :b))))))

(t/deftest creation-and-duplication
  (smt/check!
   (smt/for [data (->> (sg/map-of (sg/uuid) (sg/generator cts/schema:shape))
                       (sg/not-empty))]
     (let [obj1 (omap/wrap data)
           obj2 (omap/create obj1)]
       (and (= (hash obj1) (hash obj2))
            (= obj1 obj2))))
   {:num 100}))

#?(:clj
   (t/deftest fressian-encode-decode
     (smt/check!
      (smt/for [data (->> (sg/map-of (sg/uuid) (sg/generator cts/schema:shape))
                          (sg/not-empty)
                          (sg/fmap omap/wrap)
                          (sg/fmap (fn [o] {:objects o})))]

        (let [res (-> data fres/encode fres/decode)]
          (and (contains? res :objects)
               (omap/objects-map? (:objects res))
               (= res data))))
      {:num 100})))

(t/deftest transit-encode-decode
  (smt/check!
   (smt/for [data (->> (sg/map-of (sg/uuid) (sg/generator cts/schema:shape))
                       (sg/not-empty)
                       (sg/fmap omap/wrap)
                       (sg/fmap (fn [o] {:objects o})))]
     (let [res (-> data transit/encode-str transit/decode-str)]
       ;; (app.common.pprint/pprint data)
       ;; (app.common.pprint/pprint res)
       (and (every? (fn [[k v]]
                      (= v (get-in data [:objects k])))
                    (:objects res))
            (omap/objects-map? (:objects data))
            (omap/objects-map? (:objects res)))))
   {:num 100}))

(t/deftest transit-objects-map-v2-wire-keeps-string-entries
  (let [id      uuid/zero
        value   {:name "雪 🎨"}
        encoded (transit/encode-str (omap/wrap {id value}))
        decoded (transit/decode-str encoded)]
    (t/is (str/includes? encoded "penpot/objects-map/v2"))
    (t/is (omap/objects-map? decoded))
    (t/is (empty? (:cache (datafy decoded))))
    (t/is (string? (get (omap/get-data decoded) id)))
    (t/is (= value (get decoded id)))))

#?(:clj
   (do
     (t/deftest from-data-owns-bytes
       (let [raw     (transit/encode {:name "雪 🎨"})
             objects (omap/from-data {uuid/zero raw})
             clone   (omap/create objects)]
         (aset-byte raw 0 (byte 0))
         (t/is (string? (get-in (datafy objects) [:data uuid/zero])))
         (t/is (empty? (:cache (datafy objects))))
         (t/is (= {uuid/zero (transit/encode-str {:name "雪 🎨"})} (omap/get-data objects)))
         (t/is (= {:name "雪 🎨"} (get clone uuid/zero)))
         (t/is (= clone objects))
         (t/is (= (hash clone) (hash objects)))))

     (t/deftest create-preserves-byte-entries-in-a-cold-copy
       (let [id     (uuid/custom 1)
             source (-> (omap/from-data {uuid/zero (transit/encode :stored)})
                        (assoc id :pending))
             copy   (omap/create source)]
         (t/is (empty? (omap/get-cache copy)))
         (t/is (:modified (datafy source)))
         (with-redefs [transit/decode-str (fn [& _] (throw (ex-info "Unexpected string decode" {})))]
           (t/is (= :stored (get copy uuid/zero)))
           (t/is (= :pending (get copy id))))))

     (t/deftest byte-backed-map-operations
       (let [id      (uuid/custom 1)
             objects (omap/from-data {uuid/zero (transit/encode false) id (transit/encode nil)})
             absent  (uuid/custom 2)
             edited  (-> objects (assoc id 2) (dissoc uuid/zero) omap/compact)]
         (t/is (empty? (:cache (datafy objects))))
         (t/is (false? (get objects uuid/zero)))
         (t/is (false? (get objects uuid/zero)))
         (t/is (nil? (get objects id :missing)))
         (t/is (= :missing (get objects absent :missing)))
         (t/is (nil? (get objects absent)))
         (t/is (contains? (:cache (datafy objects)) absent))
         (t/is (= {id 2} (into {} edited)))
         (t/is (= {id (transit/encode-str 2)} (omap/get-data edited)))
         (t/is (= (omap/wrap {id 2}) edited))))

     (defn- unchanged-state?
       [snapshot objects]
       (let [current (datafy objects)]
         (every? #(identical? (get snapshot %) (get current %)) [:data :cache :modified :hash])))

     (defn- compare-entries
       [before after]
       (let [left   (datafy before)
             right  (datafy after)
             result (omap/get-entry-candidates before after (+ (count before) (count after)) 32)]
         (t/is (unchanged-state? left before))
         (t/is (unchanged-state? right after))
         (t/is (= (+ (count before) (count after)) (:inspected result)))
         (:candidates result)))

     (t/deftest missed-lookup-is-not-a-pending-write
       (let [base (omap/create)]
         (t/is (nil? (get base uuid/zero)))
         (t/is (contains? (:cache (datafy base)) uuid/zero))
         (t/is (= {uuid/zero {:after 1}} (compare-entries base (assoc base uuid/zero 1))))))

     (t/deftest pending-entries-have-independent-values
       (let [base (assoc (omap/create) uuid/zero 1)]
         (t/is (= {uuid/zero {:before 1 :after 2}} (compare-entries base (assoc base uuid/zero 2))))))

     (t/deftest equal-counts-can-hide-a-replaced-key
       (let [id     (uuid/custom 1)
             base   (omap/from-data {uuid/zero (transit/encode-str 1)})
             edited (-> base (dissoc uuid/zero) (assoc id 2))]
         (get edited uuid/zero)
         (t/is (= {uuid/zero {:before 1} id {:after 2}} (compare-entries base edited)))))

     (t/deftest a-present-nil-is-not-an-absent-key
       (let [base (omap/create)]
         (t/is (= {uuid/zero {:after nil}} (compare-entries base (assoc base uuid/zero nil))))))

     (t/deftest derived-read-and-untouched-entries-need-no-decodes
       (let [id    (uuid/custom 1)
             raw   (transit/encode-str {:x 1})
             base  (omap/from-data {uuid/zero raw id raw})
             other (omap/create base)]
         (t/is (= {:x 1} (get other id)))
         (t/is (contains? (:cache (datafy other)) id))
         (with-redefs [transit/decode-str (fn [& _] (throw (ex-info "Unexpected decode" {})))]
           (t/is (= {} (compare-entries base other))))))

     (t/deftest restored-write-still-counts-after-compaction
       (let [raw    (transit/encode-str {:x 1})
             base   (omap/from-data {uuid/zero raw})
             edited (-> base (assoc uuid/zero {:x 2}) (assoc uuid/zero {:x 1}) omap/compact)
             saved  (get (:data (datafy edited)) uuid/zero)]
         (t/is (= raw saved))
         (t/is (not (identical? raw saved)))
         (t/is (= {uuid/zero {:before {:x 1} :after {:x 1}}} (compare-entries base edited)))))

     (t/deftest shared-bytes-do-not-decode-but-a-restored-write-is-a-candidate
       (let [id     (uuid/custom 1)
             base   (omap/from-data {uuid/zero (transit/encode {:a 1})
                                     id (transit/encode {:b 2})})
             edited (assoc base id {:b 2})]
         (with-redefs [transit/decode (fn [& _] (throw (ex-info "Unexpected decode" {})))]
           (t/is (= {:inspected 4 :candidates {}} (omap/get-entry-candidates base base 4 0))))
         (t/is (= {id {:before {:b 2} :after {:b 2}}}
                  (:candidates (omap/get-entry-candidates base (omap/compact edited) 4 1))))))

     (t/deftest fressian-write-preserves-the-exact-encoding
       (let [id       (uuid/custom 1)
             value    {:name "雪 🎨"}
             text     (transit/encode-str value)
             base     (omap/from-data {uuid/zero text})
             live     (assoc base id (int 1))
             prepared (with-redefs [transit/decode (fn [& _] (throw (ex-info "Unexpected decode" {})))
                                    transit/decode-str (fn [& _] (throw (ex-info "Unexpected decode" {})))]
                        (fres/decode (fres/encode live)))]
         (t/is (empty? (:cache (datafy prepared))))
         (t/is (= text (get (omap/get-data prepared) uuid/zero)))
         (t/is (instance? Integer (get live id)))
         (t/is (instance? Long (omap/get-encoded-entry-value prepared id)))
         (t/is (empty? (:cache (datafy prepared))))
         (t/is (= value (get prepared uuid/zero)))))

     (t/deftest fressian-write-rejects-lossy-utf8-conversion
       (let [raw (String. (char-array [(char 0xD800)]))]
         (t/is (thrown? java.nio.charset.CharacterCodingException
                        (fres/encode (omap/from-data {uuid/zero raw}))))))

     (t/deftest distinct-strings-with-equal-text-are-not-shared
       (let [raw (transit/encode-str 1)]
         (t/is (= {uuid/zero {:before 1 :after 1}}
                  (compare-entries (omap/from-data {uuid/zero raw})
                                   (omap/from-data {uuid/zero (String. ^String raw)}))))))

     (t/deftest compacted-write-keeps-its-cached-type-despite-equal-text
       (let [raw    (transit/encode-str 1)
             base   (omap/from-data {uuid/zero raw})
             edited (omap/compact (assoc base uuid/zero (int 1)))
             entry  (get (compare-entries base edited) uuid/zero)]
         (t/is (= raw (get (:data (datafy edited)) uuid/zero)))
         (t/is (instance? Long (:before entry)))
         (t/is (instance? Integer (:after entry)))))

     (t/deftest dropping-a-cached-value-can-change-its-type
       (let [base  (omap/wrap {uuid/zero (int 1)})
             entry (get (compare-entries base (omap/create base)) uuid/zero)]
         (t/is (instance? Integer (:before entry)))
         (t/is (instance? Long (:after entry)))))

     (t/deftest entry-and-candidate-limits-precede-decoding
       (let [base   (omap/from-data {uuid/zero (transit/encode-str 1)})
             edited (assoc base uuid/zero 2 (uuid/custom 1) 3)]
         (with-redefs [transit/decode-str (fn [& _] (throw (ex-info "Unexpected decode" {})))]
           (t/is (= {:reason :entry-limit} (omap/get-entry-candidates base edited 2 2)))
           (t/is (= {:reason :candidate-limit} (omap/get-entry-candidates base edited 3 1))))
         (t/is (= 2 (count (:candidates (omap/get-entry-candidates base edited 3 2)))))))

     (t/deftest a-missing-pending-value-is-not-a-removal
       (t/is (= {:reason :representation}
                (omap/get-entry-candidates (omap/create) (omap/from-data {uuid/zero nil}) 1 1))))

     (t/deftest malformed-shared-entry-is-not-proof-of-equality
       (let [base (omap/from-data {uuid/zero 1})]
         (t/is (= {:reason :representation} (omap/get-entry-candidates base base 2 0)))))

     (t/deftest a-non-uuid-key-is-not-a-comparable-entry
       (let [base (omap/from-data {:invalid (transit/encode-str 1)})]
         (t/is (= {:reason :representation} (omap/get-entry-candidates base base 2 0)))))

     (t/deftest an-unreadable-candidate-propagates-the-decode-failure
       (let [base (omap/from-data {uuid/zero "not Transit"})]
         (t/is (thrown? RuntimeException (omap/get-entry-candidates base (omap/create) 1 1)))
         (t/is (empty? (:cache (datafy base))))))

     (defn- apply-step
       [objects [op n]]
       (let [id (uuid/custom n)]
         (case op
           :read    (do (get objects id) objects)
           :write   (assoc objects id {:x (inc n)})
           :remove  (dissoc objects id)
           :restore (assoc objects id {:x n})
           :compact (omap/compact objects))))

     (t/deftest candidates-cover-the-materialized-difference
       (smt/check!
        (smt/for [steps (sg/vector (sg/tuple (sg/elements [:read :write :remove :restore :compact])
                                             (sg/elements (range 16))) 1 40)]
          (let [base   (omap/from-data (into {} (map (fn [n] [(uuid/custom n) (transit/encode-str {:x n})]))
                                             (range 12)))
                edited (reduce apply-step base steps)
                left   (datafy base)
                right  (datafy edited)
                result (omap/get-entry-candidates base edited 32 16)]
            ;; Check state before the independent public reads warm the maps.
            (and (unchanged-state? left base) (unchanged-state? right edited)
                 (map? (:candidates result))
                 (let [a (into {} base)
                       b (into {} edited)]
                   (every? (fn [id]
                             (if-let [entry (get (:candidates result) id)]
                               (= entry (cond-> {}
                                          (contains? a id) (assoc :before (get a id))
                                          (contains? b id) (assoc :after (get b id))))
                               (= (find a id) (find b id))))
                           (concat (keys a) (keys b)))))))
        {:num 100 :seed 1201}))))

#?(:cljs
   (t/deftest js-map-round-trip
     (smt/check!
      (smt/for [data (->> (sg/map-of (sg/uuid) (sg/generator cts/schema:shape))
                          (sg/not-empty)
                          (sg/fmap omap/wrap))]
        (let [res (-> data omap/->js-map js/structuredClone omap/from-js-map)]
          (and (omap/objects-map? res)
               (= data res))))
      {:num 100})))

#?(:cljs
   (t/deftest js-map-conversion
     (t/testing "entries stay encoded strings"
       (let [id           (uuid/custom 0 1)
             ^js entries (omap/->js-map (omap/wrap {id {:foo 1}}))]
         (t/is (= 1 (.-size entries)))
         (t/is (string? (.get entries (str id))))))

     (t/testing "added and removed shapes"
       (let [id1 (uuid/custom 0 1)
             id2 (uuid/custom 0 2)
             id3 (uuid/custom 0 3)
             obj (-> (omap/wrap {id1 {:foo 1} id2 {:bar 2}})
                     (assoc id3 {:baz 3})
                     (dissoc id1))
             res (-> obj omap/->js-map omap/from-js-map)]
         (t/is (= 2 (count res)))
         (t/is (not (contains? res id1)))
         (t/is (= {:bar 2} (get res id2)))
         (t/is (= {:baz 3} (get res id3)))))

     (t/testing "empty map"
       (let [res (-> (omap/create) omap/->js-map omap/from-js-map)]
         (t/is (omap/objects-map? res))
         (t/is (zero? (count res)))))))
