;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-incremental-test
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.validate :as cfv]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.types.objects-map :as omap]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.util.blob :as blob]
   [clojure.core.protocols :as cp]
   [clojure.test :as t]
   [save-validation-equivalence :as eq]))

(t/use-fixtures :each thi/test-fixture)

(defn- make-file
  []
  (-> (thf/sample-file :file :page-label :page)
      (tho/add-rect :leaf)
      (tho/add-rect :sibling)))

(defn- plugin-change
  []
  {:type :set-plugin-data :object-type :shape :object-id (thi/id :leaf)
   :page-id (thi/id :page) :namespace :plugin :key "key" :value "value"})

(defn- edit
  [file changes]
  (update file :data cpc/process-changes changes))

(t/deftest plugin-write-is-absent-from-object-candidates
  (let [file    (make-file)
        changes [(plugin-change)]
        edited  (edit file changes)
        before  (:objects (thf/current-page file))
        after   (:objects (thf/current-page edited))]
    (t/is (nil? (get-in before [(thi/id :leaf) :plugin-data])))
    (t/is (= "value" (get-in after [(thi/id :leaf) :plugin-data :plugin "key"])))
    (t/is (= #{} (cpc/get-candidate-object-ids before after (thi/id :page) changes)))))

(t/deftest comparator-detects-an-omitted-plugin-write-despite-identical-validation
  (let [input   (blob/encode (make-file))
        rename  (#'eq/set-attr (thi/id :page) (thi/id :sibling) :name "Edited")
        changes [rename (plugin-change)]
        observe (fn [applied]
                  (let [file (edit (blob/decode input) applied)]
                    {:data (:data file)
                     :referential (cfv/validate-file-affected! file {} changes)
                     :schema (some? (cfv/validate-file-schema-affected! file changes))}))]
    (t/is (= #{:data} (#'eq/differences (observe changes) (observe [rename]))))))

(t/deftest opacity-also-invalidates-resolved-token-values
  (let [file    (make-file)
        page    (thi/id :page)
        leaf    (thi/id :leaf)
        base    (edit file [{:type :mod-obj :page-id page :id leaf
                             :operations [{:type :set-token-values :values {:fill "#ff0000"}}]}])
        changes [(#'eq/set-attr page leaf :opacity 0.5)]
        edited  (edit base changes)
        path    [:data :pages-index page :objects leaf]]
    (t/is (= {:fill "#ff0000"} (:token-values (get-in base path))))
    (t/is (= (assoc (get-in base path) :opacity 0.5 :token-values {}) (get-in edited path)))
    (#'eq/check-validator edited changes nil)))

(t/deftest rename-exposes-preexisting-damage-on-another-leaf
  (let [file    (make-file)
        page    (thi/id :page)
        sibling (thi/id :sibling)
        base    (edit file [(#'eq/set-attr page sibling :frame-id (uuid/next))])
        changes [(#'eq/set-attr page (thi/id :leaf) :name "Edited")]
        edited  (edit base changes)]
    (t/is (= [sibling] (mapv :shape-id (cfv/validate-file-affected base {} changes))))
    (#'eq/check-validator edited changes [:frame-not-found] :repair true)))

(t/deftest missing-rectangle-width-fails-both-checks
  (let [file    (make-file)
        page    (thi/id :page)
        changes [(#'eq/set-attr page (thi/id :leaf) :name "Edited")]
        ;; A normal :mod-obj on the malformed sibling would fail in process-operations.
        base    (assoc-in file [:data :pages-index page :objects (thi/id :sibling) :width] nil)]
    (#'eq/check-validator (edit base changes) changes [:invalid-geometry] :schema-error true)))

(t/deftest moving-a-malformed-leaf-still-needs-the-final-schema-check
  (let [file    (tho/add-frame (make-file) :target)
        page    (thi/id :page)
        leaf    (thi/id :leaf)
        target  (thi/id :target)
        path    [:data :pages-index page :objects leaf]
        base    (assoc-in file (conj path :width) nil)
        changes [{:type :mov-objects :page-id page :parent-id target :shapes [leaf]}]
        edited  (edit base changes)]
    (t/is (= target (:parent-id (get-in edited path))))
    (#'eq/check-validator edited changes [:invalid-geometry] :schema-error true)))

(t/deftest copy-text-overrides-require-the-content-group
  (let [file    (-> (thf/sample-file :file :page-label :page)
                    (tho/add-simple-component-with-copy :component :main :child :copy))
        changes [(#'eq/set-attr (thi/id :page) (thi/id :copy) :touched #{:text-content-text})]]
    (#'eq/check-validator (edit file changes) changes [:invalid-text-touched])))

(t/deftest same-name-write-has-no-net-effect
  (let [file    (make-file)
        leaf    (thi/id :leaf)
        before  (:objects (thf/current-page file))
        changes [(#'eq/set-attr (thi/id :page) leaf :name (:name (get before leaf)))]
        edited  (edit file changes)
        after   (:objects (thf/current-page edited))]
    (t/is (= #{leaf} (cpc/get-candidate-object-ids before after (thi/id :page) changes)))
    (t/is (= (:data file) (:data edited)))
    (#'eq/check-validator edited changes nil)))

(t/deftest plugin-write-selects-the-page-only-for-schema
  (let [file    (make-file)
        page    (thi/id :page)
        base    (-> (edit file [(#'eq/set-attr page (thi/id :sibling) :frame-id (uuid/next))])
                    (assoc-in [:data :pages-index page :name] 42))
        changes [(plugin-change)]
        edited  (edit base changes)]
    (t/is (= [:frame-not-found] (mapv :code (cfv/validate-file edited {}))))
    (#'eq/check-validator edited changes nil :schema-error true)))

(t/deftest only-full-referential-validation-requires-tokens-status
  (let [file    (-> (make-file)
                    (assoc-in [:data :tokens-lib] (ctob/make-tokens-lib))
                    (update :data dissoc :tokens-status))
        changes [(#'eq/set-attr (thi/id :page) (thi/id :leaf) :name "Edited")]
        edited  (edit file changes)]
    (t/is (= [:missing-tokens-status] (mapv :code (cfv/validate-file edited {}))))
    (#'eq/check-validator edited changes nil)))

(t/deftest independent-validator-observations-start-with-cold-objects
  (let [file    (make-file)
        path    [:data :pages-index (thi/id :page) :objects]
        changes [(#'eq/set-attr (thi/id :page) (thi/id :leaf) :name "Edited")]
        edited  (update-in (edit file changes) path omap/wrap)
        observe (fn [validate]
                  (fn [current & args]
                    (let [objects (get-in current path)]
                      (t/is (omap/objects-map? objects))
                      (t/is (zero? (count (:cache (cp/datafy objects))))))
                    (apply validate current args)))]
    (binding [eq/*variants* {:original {}
                             :probe {#'cfv/validate-file-affected (observe cfv/validate-file-affected)
                                     #'cfv/validate-file-schema-affected! (observe cfv/validate-file-schema-affected!)}}]
      (#'eq/check-validator edited changes nil))))
