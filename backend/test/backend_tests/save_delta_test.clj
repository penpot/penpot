;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-delta-test
  (:require
   [app.common.data :as d]
   [app.common.files.changes :as cpc]
   [app.common.schema.generators :as sg]
   [app.common.schema.test :as smt]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.features.save.delta :as delta]
   [app.util.pointer-map :as pmap]
   [clojure.set :as set]
   [clojure.test :as t]))

(def ^:private owner (uuid/custom 1))
(def ^:private page (uuid/custom 2))
(def ^:private other (uuid/custom 3))
(def ^:private leaf (uuid/custom 4))
(def ^:private sibling (uuid/custom 5))
(def ^:private component (uuid/custom 6))
(def ^:private path [:pages-index page :objects])
(def ^:private target (conj path leaf))

(defn- rect
  [id]
  (cts/setup-shape {:id id :type :rect :name "Before" :x 0 :y 0 :width 10 :height 10
                    :parent-id uuid/zero :frame-id uuid/zero}))

(defn- make-data
  []
  (let [make-page (fn [id]
                    {:id id :name "Page"
                     :objects (omap/from-data {leaf (transit/encode-str (rect leaf))
                                               sibling (transit/encode-str (rect sibling))})})]
    {:id owner :pages [page other]
     :pages-index {page (make-page page) other (make-page other)}
     :components {component {:id component :name "Component"}}}))

(defn- rename
  [page-id value]
  {:type :mod-obj :id leaf :page-id page-id
   :operations [{:type :set :attr :name :val value}]})

(def ^:private changes [(rename page "After")])

(defn- apply-batch
  [data redo]
  (d/without-nils (cpc/process-changes data redo)))

(defn- ordinary?
  [result]
  (and (= :ordinary (:mode result)) (keyword? (:reason result))
       (= #{:mode :reason} (set (keys result)))))

(t/deftest plugin-write-does-not-depend-on-the-editor-candidate-list
  (let [a    (make-data)
        redo [{:type :set-plugin-data :object-type :shape :page-id page :object-id sibling
               :namespace :plugin :key "key" :value "value"}]
        b    (apply-batch a redo)]
    (t/is (empty? (cpc/get-candidate-object-ids (get-in a path) (get-in b path) page redo)))
    (t/is (= {sibling #{:plugin-data}} (get-in (delta/detect-batch a b redo) [:pages page :modified])))))

(t/deftest derived-writes-are-visible-outside-the-request
  (let [a      (assoc-in (make-data) (conj target :remote-synced) true)
        b      (-> (apply-batch a changes)
                   (update-in target dissoc :remote-synced)
                   (assoc-in (conj target :touched) #{:name-group})
                   (assoc-in (conj target :token-values) {:opacity 1})
                   (assoc-in [:pages-index other :objects leaf :opacity] 0.5)
                   (assoc-in [:pages-index other :name] "New")
                   (assoc-in [:components component :modified-at] (ct/now))
                   (assoc :options {:base-font-size "16"}))
        effect (delta/detect-batch a b changes)]
    (t/is (= :delta (:mode effect)))
    (t/is (= #{:options} (:file effect)))
    (t/is (= {component #{:modified-at}} (:components effect)))
    (t/is (= #{:name} (get-in effect [:pages other :fields])))
    (t/is (= {leaf #{:opacity}} (get-in effect [:pages other :modified])))
    (t/is (= {leaf #{:name :remote-synced :touched :token-values}}
             (get-in effect [:pages page :modified])))))

(t/deftest cancelling-writes-still-consume-a-candidate
  (let [a      (make-data)
        redo   [(rename page "After") (rename page "Before") (rename other "After")]
        b      (apply-batch a redo)
        effect (delta/detect-batch a b redo {:max-candidates 2})]
    (t/is (= 2 (:candidates effect)))
    (t/is (= #{leaf} (get-in effect [:pages page :unchanged])))
    (t/is (= {} (get-in effect [:pages page :modified])))
    (t/is (= {:mode :ordinary :reason :candidate-limit}
             (delta/detect-batch a b redo {:max-candidates 1})))))

(t/deftest nested-representation-changes-are-not-clojure-equality
  (let [a (update-in (make-data) target assoc :fills [{:values [1]}] :extra #{[1]} :optional nil)
        b (-> a
              (update-in target dissoc :optional)
              (update-in target assoc :fills [{:values '(1)}] :extra #{'(1)} :new nil))]
    (t/is (= #{:fills :extra :optional :new}
             (get-in (delta/detect-batch a b changes) [:pages page :modified leaf])))))

(t/deftest an-invalid-shape-key-invalidates-the-entire-attempt
  (let [a (make-data)
        b (assoc-in (apply-batch a changes) [:pages-index other :objects :invalid] (rect leaf))]
    (t/is (ordinary? (delta/detect-batch a b changes)))))

(t/deftest mismatched-shape-identity-cannot-be-a-field-change
  (let [a (make-data)]
    (t/is (ordinary? (delta/detect-batch a (assoc-in a target (rect sibling)) changes)))))

(t/deftest non-keyword-attributes-do-not-enter-the-delta
  (let [a (make-data)]
    (t/is (ordinary? (delta/detect-batch a (assoc-in a (conj target "name") "After") changes)))))

(t/deftest an-added-shape-with-an-invalid-attribute-delegates
  (let [id (uuid/custom 7)
        a  (make-data)
        b  (assoc-in (apply-batch a changes) [:pages-index other :objects id] (assoc (rect id) "name" "New"))]
    (t/is (ordinary? (delta/detect-batch a b changes)))))

(t/deftest a-plain-object-map-is-not-a-serialized-branch
  (let [a (make-data)
        b (update-in a path #(into {} %))]
    (t/is (ordinary? (delta/detect-batch a b changes)))))

(t/deftest without-nils-can-remove-a-file-field-outside-the-redo
  (let [a (assoc (make-data) :options nil)]
    (t/is (= #{:options} (:file (delta/detect-batch a (apply-batch a changes) changes))))))

(t/deftest a-cancelled-page-lifecycle-still-delegates
  (let [a    (make-data)
        redo [{:type :add-page :id sibling :name "Temporary"} {:type :del-page :id sibling}]]
    (t/is (= {:mode :ordinary :reason :lifecycle} (delta/detect-batch a a redo)))))

(t/deftest page-replacement-at-equal-cardinality-delegates
  (let [a (make-data)
        b (update a :pages-index #(-> % (dissoc page) (assoc sibling {:id sibling})))]
    (t/is (ordinary? (delta/detect-batch a b changes)))))

(t/deftest component-removal-delegates
  (let [a (make-data)]
    (t/is (ordinary? (delta/detect-batch a (update a :components dissoc component) changes)))))

(t/deftest soft-deleting-a-component-delegates
  (let [a (make-data)]
    (t/is (ordinary? (delta/detect-batch a (assoc-in a [:components component :deleted] true) changes)))))

(defn- wrap
  [m]
  (binding [pmap/*metadata* {:file-id owner}]
    (pmap/wrap m)))

(t/deftest loaded-pointers-with-the-same-id-can-have-different-content
  (let [a (-> (make-data) (update-in [:pages-index page] wrap) (update :components wrap))
        b (-> (apply-batch a changes) (assoc-in [:components component :name] "Changed"))
        d (delta/detect-batch a b changes)]
    (t/is (= (pmap/get-id (get-in a [:pages-index page])) (pmap/get-id (get-in b [:pages-index page]))))
    (t/is (= {component #{:name}} (:components d)))
    (t/is (= {leaf #{:name}} (get-in d [:pages page :modified])))))

(t/deftest shared-cold-pointers-are-not-loaded
  (let [cold (pmap/create (uuid/custom 10) {:file-id owner})
        libs (pmap/create (uuid/custom 11) {:file-id owner})
        a    (-> (make-data) (assoc-in [:pages-index other] cold) (assoc :components libs))]
    (t/is (= :delta (:mode (delta/detect-batch a (apply-batch a changes) changes))))
    (t/is (not (pmap/loaded? cold)))
    (t/is (not (pmap/loaded? libs)))))

(t/deftest a-replaced-cold-pointer-cannot-prove-content-by-id
  (let [cold #(pmap/create (uuid/custom 10) {:file-id owner})
        a    (assoc-in (make-data) [:pages-index other] (cold))
        b    (assoc-in a [:pages-index other] (cold))]
    (t/is (ordinary? (delta/detect-batch a b changes)))))

(t/deftest a-different-pointer-owner-delegates
  (let [a (update-in (make-data) [:pages-index page] wrap)
        b (update-in (apply-batch a changes) [:pages-index page] vary-meta assoc :file-id other)]
    (t/is (ordinary? (delta/detect-batch a b changes)))))

(t/deftest a-different-pointer-context-delegates
  (let [a (update-in (make-data) [:pages-index page] wrap)
        b (update-in (apply-batch a changes) [:pages-index page] vary-meta assoc :extra true)]
    (t/is (ordinary? (delta/detect-batch a b changes)))))

(t/deftest mixing-a-pointer-and-a-plain-page-delegates
  (let [a (make-data)]
    (t/is (ordinary? (delta/detect-batch a (update-in a [:pages-index page] wrap) changes)))))

(t/deftest a-loaded-page-with-an-unsupported-representation-delegates
  (let [a (update-in (make-data) [:pages-index page] wrap)
        b (assoc-in a [:pages-index page] (wrap (sorted-map :id page :objects (omap/create))))]
    (t/is (ordinary? (delta/detect-batch a b changes)))))

(t/deftest corrupt-candidate-read-errors-propagate
  (let [a (assoc-in (make-data) path (omap/from-data {leaf "not Transit"}))]
    (t/is (thrown? RuntimeException (delta/detect-batch a (update-in a path dissoc leaf) changes)))))

(t/deftest entry-budget-covers-both-pages-and-nested-containers
  (let [a      (assoc-in (make-data) (conj target :fills) [{:value 1}])
        b      (-> a
                   (assoc-in (conj target :fills) [{:value 2}])
                   (assoc-in [:pages-index other :objects leaf :opacity] 0.5)
                   (assoc-in [:components component :name] "New"))
        effect (delta/detect-batch a b changes)
        limit  (:inspected effect)]
    (t/is (= :delta (:mode effect)))
    (t/is (and (number? limit) (> limit 8)))
    (when limit
      (t/is (= effect (delta/detect-batch a b changes {:max-entries limit})))
      (t/is (= {:mode :ordinary :reason :entry-limit}
               (delta/detect-batch a b changes {:max-entries (dec limit)}))))))

(t/deftest default-candidate-limit-is-shared-between-pages
  (let [shape (rect leaf)
        add   (fn [data page-id]
                (reduce (fn [data n]
                          (let [id (uuid/custom n)]
                            (assoc-in data [:pages-index page-id :objects id] (assoc shape :id id))))
                        data (range 10 522)))
        a     (make-data)
        b     (-> a (add page) (add other))]
    (t/is (= 1024 (:candidates (delta/detect-batch a b changes))))
    (t/is (= {:mode :ordinary :reason :candidate-limit}
             (delta/detect-batch a (update-in b path dissoc leaf) changes)))))

(t/deftest default-entry-limit-includes-both-sides-of-nested-values
  (let [detect (fn [n m]
                 (let [a (assoc-in (make-data) (conj target :fills) (vec (repeat n 1)))
                       b (assoc-in a (conj target :fills) (vec (repeat m 2)))]
                   (delta/detect-batch a b changes)))
        left   (- 100000 (- (:inspected (detect 1 1)) 2))
        n      (quot left 2)
        m      (- left n)]
    (t/is (= 100000 (:inspected (detect n m))))
    (t/is (= {:mode :ordinary :reason :entry-limit} (detect n (inc m))))))

(t/deftest excess-work-is-rejected-before-value-comparison-or-hashing
  (let [trap (reify Object
               (hashCode [_] (throw (AssertionError. "Unexpected hash")))
               (equals [_ _] (throw (AssertionError. "Unexpected equality"))))
        a    (assoc-in (make-data) (conj target :fills) (vec (repeat 50001 trap)))
        b    (assoc-in a (conj target :fills) (vec (repeat 50001 (Object.))))]
    (t/is (= {:mode :ordinary :reason :entry-limit} (delta/detect-batch a b changes)))))

(t/deftest depth-is-bounded-before-recursion
  (let [nested #(nth (iterate vector %) %2)
        detect (fn [n]
                 (let [a (assoc-in (make-data) (conj target :fills) (nested 1 n))
                       b (assoc-in a (conj target :fills) (nested 2 n))]
                   (delta/detect-batch a b changes)))]
    (t/is (= :delta (:mode (detect 64))))
    (t/is (= {:mode :ordinary :reason :depth-limit} (detect 65)))))

(t/deftest change-and-operation-boundaries
  (let [a      (make-data)
        change (first changes)
        ops    (vec (repeat 32 (first (:operations change))))
        redo   (vec (repeat 1024 (assoc change :operations ops)))]
    (t/is (= :delta (:mode (delta/detect-batch a a redo))))
    (t/is (ordinary? (delta/detect-batch a a [])))
    (t/is (ordinary? (delta/detect-batch a a (conj redo change))))
    (t/is (ordinary? (delta/detect-batch a a (assoc-in redo [1023 :operations] []))))
    (t/is (ordinary? (delta/detect-batch a a (update-in redo [1023 :operations] conj (first ops)))))))

(defn- different-fields
  [a b]
  (into #{} (remove #(= (find a %) (find b %))) (concat (keys a) (keys b))))

(defn- reference-page
  [before after]
  (let [materialize #(into {} (map (fn [[k v]] [k (into {} v)])) (:objects %))
        a           (materialize before)
        b           (materialize after)
        old         (set (keys a))
        new         (set (keys b))]
    {:fields (different-fields (dissoc before :objects) (dissoc after :objects))
     :added (set/difference new old)
     :removed (set/difference old new)
     :modified (into {} (keep (fn [id]
                                (let [attrs (different-fields (a id) (b id))]
                                  (when (seq attrs) [id attrs]))))
                     (set/intersection old new))}))

(t/deftest generated-effects-match-independent-full-reads
  (smt/check!
   (smt/for [steps (sg/vector (sg/tuple (sg/elements [page other])
                                        (sg/elements [leaf sibling (uuid/custom 7)])
                                        (sg/elements [:add :remove :rename :restore :page :component :file]))
                              1 25)]
     (let [apply-step (fn [data [p id op]]
                        (let [loc [:pages-index p :objects]]
                          (case op
                            :add       (assoc-in data (conj loc id) (rect id))
                            :remove    (update-in data loc dissoc id)
                            :rename    (assoc-in data (conj loc id) (assoc (rect id) :name "Changed"))
                            :restore   (assoc-in data (conj loc id) (rect id))
                            :page      (assoc-in data [:pages-index p :name] "Changed")
                            :component (assoc-in data [:components component :name] "Changed")
                            :file      (assoc data :options {:base-font-size "16"}))))
           a          (make-data)
           b          (reduce apply-step a steps)
           effect     (delta/detect-batch a b changes)
           fields     (different-fields (get-in a [:components component]) (get-in b [:components component]))
           check-page (fn [id]
                        (let [loc [:pages-index id]
                              ref (reference-page (get-in a loc) (get-in b loc))
                              got (get-in effect [:pages id])]
                          (if got
                            (= ref (select-keys got (keys ref)))
                            (every? empty? (vals ref)))))]
       (and (= :delta (:mode effect))
            (= (:file effect) (different-fields (dissoc a :pages-index :components) (dissoc b :pages-index :components)))
            (= (:components effect) (if (seq fields) {component fields} {}))
            (check-page page) (check-page other))))
   {:num 100 :seed 1201}))
