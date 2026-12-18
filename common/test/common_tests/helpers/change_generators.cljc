;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.helpers.change-generators
  (:require
   #?(:clj [clojure.java.io :as io])
   #?(:cljs ["node:fs" :as fs])
   [app.common.data :as d]
   [app.common.files.revision-replay :as replay]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.tokens-lib :as tokens]
   [app.common.types.tokens-status :as status]
   [app.common.uuid :as uuid]
   [clojure.datafy :refer [datafy]]
   [clojure.test :as t]
   [clojure.test.check :as tc]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [clojure.walk :as walk]))

(defn check
  [generator predicate]
  (let [property (prop/for-all* [generator] predicate)
        result   (tc/quick-check 30 property :seed 20261208)
        shrunk   (:shrunk result)]
    (t/is (:pass? result)
          (pr-str {:seed (:seed result)
                   :smallest (:smallest shrunk)
                   :result (:result shrunk)}))))

(def token-name (gen/fmap #(str "Token" %) (gen/choose 1 99)))
(def independent-assignments
  (gen/tuple (gen/tuple (gen/elements [:fill :r1]) token-name)
             (gen/tuple (gen/elements [:stroke-width-top :stroke-width-left]) token-name)))
(def edits (gen/vector (gen/tuple (gen/elements [:name :fill :r1 :stroke-width-top]) token-name) 3))
(def timestamp (gen/fmap #(+ 1730000000000 %) (gen/choose 0 9999)))

(defn make-file
  []
  (with-redefs [uuid/next thi/next-uuid]
    (-> (thf/sample-file :file :page-label :page
                         :created-at (ct/inst 1730000000000)
                         :migrations (d/ordered-set "0001-remove-tokens-from-groups"
                                                    "0002-normalize-bool-content-v2"))
        (ths/add-sample-shape :rect :name "Original")
        (thf/validate-file!))))

(defn shape-path
  [label]
  [:data :pages-index (thi/id :page) :objects (thi/id label)])

(defn edit
  [label & operations]
  {:type :mod-obj :page-id (thi/id :page) :id (thi/id label)
   :operations (vec operations)})

(defn assign-token
  [k value]
  {:type :patch-applied-tokens :set {k value}})

(defn change
  [[k value]]
  (edit :rect (if (= k :name)
                {:type :set :attr :name :val value}
                (assign-token k value))))

(defn expected-edit
  "Model the generated subset without applying a change or deriving a patch."
  [file [k value]]
  (let [path (shape-path :rect)]
    (if (= k :name)
      (assoc-in file (conj path :name) value)
      (assoc-in file (conj path :applied-tokens k) value))))

(defn logical-value
  "Keep order where it affects replay, and compare instants at wire precision."
  [value]
  (walk/prewalk
   (fn [v]
     (cond
       (ct/inst? v) (inst-ms v)
       (or (d/ordered-set? v) (d/ordered-map? v)) (vec v)
       (or (tokens/tokens-lib? v) (tokens/token-set? v) (status/tokens-status? v)) (datafy v)
       :else v))
   value))

(defn- make-set
  [id name color ms]
  (let [token (tokens/make-token :id (uuid/custom (+ 100 id)) :name "Paint"
                                 :type :color :value color :modified-at (ct/inst ms))]
    (tokens/make-token-set :id (uuid/custom id) :name name :tokens {"Paint" token}
                           :modified-at (ct/inst ms))))

(defn transit-case
  "The same token resolves differently when the two active sets swap places."
  [file ms]
  (with-redefs [ct/now (constantly (ct/inst ms))]
    (let [light    (make-set 10 "Light" "#ffffff" ms)
          dark     (make-set 11 "Dark" "#000000" (inc ms))
          library  (tokens/make-tokens-lib)
          install  (fn [first-set last-set]
                     {:type :set-tokens-lib
                      :tokens-lib (-> library
                                      (tokens/add-set first-set)
                                      (tokens/add-set last-set))})
          base     (thf/apply-changes file {:redo-changes
                                            [(install light dark)
                                             {:type :set-tokens-status :theme-ids #{}
                                              :set-ids #{(tokens/get-id light) (tokens/get-id dark)}}]})
          expected (-> base
                       (thf/apply-changes {:redo-changes [(install dark light)
                                                          (change [:fill "Paint"])]})
                       (update :migrations #(into (d/ordered-set) (reverse %))))]
      {:base base :items (replay/derive-resolved base expected) :expected expected})))

(def ^:private fixture-path "common_tests/helpers/resolved-jvm.transit")

;; Regenerate from common/ on the JVM with clojure -M:dev and (write-jvm-fixture).
#?(:clj
   (defn write-jvm-fixture
     []
     (thi/test-fixture
      #(spit (io/file "test" fixture-path)
             (transit/encode-str (transit-case (make-file) 1730000000123))))))

(defn read-jvm-fixture
  ([] (read-jvm-fixture fixture-path))
  ([path]
   (transit/decode-str #?(:clj (slurp (io/resource path))
                          :cljs (.readFileSync fs (str "test/" path) "utf8")))))
