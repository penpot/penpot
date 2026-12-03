;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns common-tests.files-branch-merge-cycles-test
  "Two valid sides can merge into a document that closes a cycle neither
  side wrote: a token alias pair, or two main components that each hold
  a copy of the other. The merge and the update refuse such a result and
  name both entities."
  (:require
   [app.common.files.branch-merge :as bm]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(defn- with-tokens
  [lib]
  {:pages-index  {}
   :colors       {}
   :typographies {}
   :components   {}
   :media        {}
   :tokens-lib   lib})

(defn- refusals
  "The `:unsupported` entries of a summary."
  [summary]
  (filterv #(= :unsupported (:status %)) (:changes summary)))

(defn- refused-names
  "The names of the entities the refusals of `summary` name."
  [summary]
  (into #{} (comp (mapcat #(concat (:tokens %) (:components %))) (map :name))
        (refusals summary)))

(defn- integrate
  "The summary and the change vector of integrating in direction `dir`,
  called the way the backend calls them: a merge runs the branch into the
  source, an update the source into the branch."
  [base source branch dir]
  (let [summary (bm/compute-merge base source branch dir)]
    {:summary summary
     :result  (if (= dir :branch->source)
                (bm/compute-changes base source branch {} summary)
                (bm/compute-changes base branch source {} summary))}))

;; --- token aliases

(defn- token-pair
  "A lib with one set holding colour tokens `a` (black) and `b` (white)."
  [sid aid bid]
  (-> (ctob/make-tokens-lib)
      (ctob/add-set (ctob/make-token-set {:id sid :name "core"}))
      (ctob/add-token sid (ctob/make-token {:id aid :name "a" :type :color :value "#000000"}))
      (ctob/add-token sid (ctob/make-token {:id bid :name "b" :type :color :value "#ffffff"}))))

(defn- set-value
  [lib sid tid value]
  (ctob/update-token lib sid tid #(ctob/make-token (assoc (into {} %) :value value))))

(t/deftest crossed-token-aliases-refuse-naming-both-tokens
  (let [sid (uuid/next) aid (uuid/next) bid (uuid/next)
        lib    (token-pair sid aid bid)
        base   (with-tokens lib)
        source (with-tokens (set-value lib sid aid "{b}"))
        branch (with-tokens (set-value lib sid bid "{a}"))]
    (doseq [dir [:branch->source :source->branch]]
      (t/testing (str dir)
        (let [{:keys [summary result]} (integrate base source branch dir)]
          (t/is (= #{"a" "b"} (refused-names summary)))
          (t/is (contains? (:unsupported result) :token-cycle)))))))

(t/deftest token-aliases-that-close-no-cycle-merge-unchanged
  (let [sid (uuid/next) aid (uuid/next) bid (uuid/next)
        lib    (token-pair sid aid bid)
        base   (with-tokens lib)
        source (with-tokens (set-value lib sid aid "{b}"))
        branch (with-tokens (set-value lib sid bid "#123456"))]
    (doseq [dir [:branch->source :source->branch]]
      (t/testing (str dir)
        (let [{:keys [summary result]} (integrate base source branch dir)]
          (t/is (empty? (refusals summary)))
          (t/is (empty? (:unsupported result)))
          (t/is (= [:token] (mapv :kind (:changes summary))))
          (t/is (some #(= :set-token (:type %)) (:changes result))))))))

;; --- component nesting

(defn- two-components
  []
  (-> (thf/sample-file :file1)
      (tho/add-simple-component :ca :a-main :a-child :root-params {:name "A"})
      (tho/add-simple-component :cb :b-main :b-child :root-params {:name "B"})))

(t/deftest crossed-component-nesting-refuses-naming-both-components
  (thi/test-fixture
   (fn []
     (let [file   (two-components)
           source (thc/instantiate-component file :cb :b-copy :parent-label :a-main)
           branch (thc/instantiate-component file :ca :a-copy :parent-label :b-main)]
       (doseq [dir [:branch->source :source->branch]]
         (t/testing (str dir)
           (let [{:keys [summary result]} (integrate (:data file) (:data source) (:data branch) dir)]
             (t/is (= #{"A" "B"} (refused-names summary)))
             (t/is (contains? (:unsupported result) :component-cycle)))))))))

(t/deftest component-nesting-that-closes-no-cycle-merges-unchanged
  (thi/test-fixture
   (fn []
     (let [file   (two-components)
           source (thc/instantiate-component file :cb :b-copy :parent-label :a-main)
           branch (thc/instantiate-component file :ca :a-copy)]
       (doseq [dir [:branch->source :source->branch]]
         (t/testing (str dir)
           (let [{:keys [summary result]} (integrate (:data file) (:data source) (:data branch) dir)]
             (t/is (empty? (refusals summary)))
             (t/is (empty? (:unsupported result)))
             (t/is (seq (:changes result))))))))))
