;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-scope-test
  (:require
   [app.common.files.validate :as val]
   [app.common.types.file :as ctf]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]
   [save-validation-scope :as scope]))

(def ^:private page (uuid/next))
(def ^:private other (uuid/next))
(def ^:private leaf (uuid/next))

(t/deftest every-reported-family-has-a-policy
  (t/is (= val/error-codes (into #{} cat (vals scope/findings))))
  (t/is (= #{:missing-tokens-status} (:full-file-only scope/findings)))
  (t/is (= [:map-of :map-of :and] (mapv first [ctf/schema:pages-index ctp/schema:objects cts/schema:shape])))
  (t/is (= ctp/schema:page (last ctf/schema:pages-index)))
  (t/is (= cts/schema:shape (last ctp/schema:objects))))

(t/deftest plugin-writes-are-not-referential-checks
  (t/is (= {:pages #{} :components #{} :schema #{page}}
           (scope/selection [{:type :set-plugin-data :object-type :shape :page-id page}]))))

(t/deftest restoring-selects-a-component-and-its-page-but-not-page-schema
  (t/is (= {:pages #{page} :components #{leaf} :schema #{}}
           (scope/selection [{:type :restore-component :id leaf :page-id page}]))))

(t/deftest the-embedded-page-wins
  (t/is (= {:pages #{other} :components #{} :schema #{other}}
           (scope/selection [{:type :add-page :id page :page {:id other}}]))))

(t/deftest file-only-and-unrecognized-are-distinct
  (t/is (= #{} (:schema (scope/selection [{:type :set-token}]))))
  (t/is (nil? (:schema (scope/selection [{:type :future}])))))

(t/deftest the-control-visits-real-pages-before-component-records
  (let [calls   (volatile! [])
        data    {:pages-index (array-map other {:id other} page {:id page})
                 :components {leaf {:id leaf}}}
        changes [{:type :mod-page :id page} {:type :mod-page :id other}
                 {:type :mod-component :id leaf} {:type :mod-component :id (uuid/next)}]]
    (with-redefs-fn {#'val/check-page (fn [_ p _] (vswap! calls conj (:id p)))
                     #'val/check-component (fn [c _] (vswap! calls conj (:id c)))
                     #'val/check-objects-only-variant-boards (fn [c _] (vswap! calls conj [:board (:id c)]))}
      #(val/validate-file-affected {:data data :features #{"components/v2"}} {} changes))
    (t/is (= [other page leaf [:board leaf]] @calls))
    (t/is (= {:pages [other page] :components [leaf]}
             (scope/visit-order data (scope/selection changes))))))

(t/deftest obligations-depend-on-effects-not-the-request
  (let [change {:type :mod-obj :page-id page :id leaf}
        edits  {leaf #{:opacity :token-values}}
        rules  (scope/obligations edits)]
    (t/is (= (scope/selection [change]) (scope/selection [change change])))
    (t/is (= {:schema #{leaf}} rules))
    (t/is (= #{leaf} (:touched (scope/obligations {leaf #{:opacity :touched}}))))
    (t/is (= #{leaf} (:unknown (scope/obligations {leaf #{:future}}))))))

(t/deftest admission-bounds-operations-and-changes
  (let [change {:type :mod-obj :operations (vec (repeat 32 {:type :set}))}]
    (t/is (scope/bounded? (vec (repeat 1024 change))))
    (t/is (not (scope/bounded? (vec (repeat 1025 change)))))
    (t/is (not (scope/bounded? [(update change :operations conj {:type :set})])))))
