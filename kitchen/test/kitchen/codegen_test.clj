;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.codegen-test
  (:require
   [clojure.edn :as edn]
   [clojure.test :as t]
   [kitchen.codegen :as codegen]))

(def ^:private manifests
  [{:id "zeta" :name "Zeta" :description "Last \"quoted\" one."
    :variants [{:id "default" :name "Default"} {:id "loud" :name "Loud"}]
    :requires ["alpha"]
    :incompatible-with []
    :entries {:viewer "exp.zeta.viewer"}}
   {:id "alpha" :name "Alpha" :description "First."
    :variants [{:id "default" :name "Default"}]
    :requires []
    :incompatible-with ["beta"]
    :entries {:viewer "exp.alpha.viewer" :settings "exp.alpha.settings"}}])

(defn- read-forms
  "Reads the top-level forms of a generated source."
  [source]
  (let [reader (java.io.PushbackReader. (java.io.StringReader. source))]
    (->> (repeatedly #(edn/read {:eof ::eof} reader))
         (take-while #(not= ::eof %))
         (vec))))

(t/deftest installed-lists-manifests-in-registry-order
  (let [[ns-form def-form] (read-forms (codegen/generate-installed manifests))]
    (t/is (= 'app.common.kitchen.installed (second ns-form)))
    (t/is (= [{:id :zeta
               :name "Zeta"
               :description "Last \"quoted\" one."
               :variants [{:id :default :name "Default"} {:id :loud :name "Loud"}]
               :requires [:alpha]
               :incompatible-with []}
              {:id :alpha
               :name "Alpha"
               :description "First."
               :variants [{:id :default :name "Default"}]
               :requires []
               :incompatible-with [:beta]}]
             (nth def-form 2)))))

(t/deftest installed-carries-marker-and-renders-when-set
  (let [manifest           (assoc (second manifests) :marker true :renders true)
        [_ def-form]       (read-forms (codegen/generate-installed [manifest]))]
    (t/is (= {:marker true :renders true}
             (select-keys (first (nth def-form 2)) [:marker :renders])))))

(t/deftest installed-is-empty-without-experiments
  (let [[_ def-form registered-form left-out-form] (read-forms (codegen/generate-installed []))]
    (t/is (= '(def experiments []) def-form))
    (t/is (= '(def registered #{}) registered-form))
    (t/is (= '(def left-out []) left-out-form))))

(t/deftest left-out-lists-their-names-and-requires
  (let [[_ _ _ left-out-form] (read-forms (codegen/generate-installed [] ["zeta"] [(first manifests)]))]
    (t/is (= '(def left-out [{:id :zeta :name "Zeta" :requires [:alpha]}]) left-out-form))))

(t/deftest registered-lists-every-registry-id
  (let [[_ _ registered-form] (read-forms (codegen/generate-installed manifests ["zeta" "alpha" "broken"]))]
    (t/is (= '(def registered #{:alpha :broken :zeta}) registered-form))))

(t/deftest registry-requires-the-entries-of-its-area-in-order
  (let [[ns-form def-form] (read-forms (codegen/generate-registry :viewer manifests))]
    (t/is (= '(:require [exp.zeta.viewer] [exp.alpha.viewer]) (last ns-form)))
    (t/is (= '[{:experiment :zeta :contribution exp.zeta.viewer/contribution}
               {:experiment :alpha :contribution exp.alpha.viewer/contribution}]
             (nth def-form 2)))))

(t/deftest registry-without-entries-requires-nothing
  (let [[ns-form def-form] (read-forms (codegen/generate-registry :workspace manifests))]
    (t/is (= 3 (count ns-form)))
    (t/is (= '(def contributions []) def-form))))

(t/deftest data-requires-the-data-namespaces-in-order
  (let [[ns-form def-form] (read-forms (codegen/generate-data [{:id "zeta" :data "exp.zeta.data"}
                                                               {:id "beta"}
                                                               {:id "alpha" :data "exp.alpha.data"}]))]
    (t/is (= 'app.common.kitchen.data (second ns-form)))
    (t/is (= '(:require [exp.zeta.data] [exp.alpha.data]) (last ns-form)))
    (t/is (= '[{:experiment :zeta :data exp.zeta.data/contribution}
               {:experiment :alpha :data exp.alpha.data/contribution}]
             (nth def-form 2)))))

(t/deftest data-is-empty-without-data-namespaces
  (let [[_ def-form] (read-forms (codegen/generate-data []))]
    (t/is (= '(def contributions []) def-form))))

(t/deftest fallbacks-map-shape-types-to-their-functions
  (let [[ns-form def-form] (read-forms
                            (codegen/generate-fallbacks
                             [{:id "star" :fallbacks [{:type "exp.star/star" :with "exp.star.fallback/to-path"}]}
                              {:id "beta"}
                              {:id "dot" :fallbacks [{:type "exp.dot/dot" :with "exp.dot.data/to-circle"}]}]))]
    (t/is (= 'app.common.kitchen.fallbacks (second ns-form)))
    (t/is (= '(:require [exp.star.fallback] [exp.dot.data]) (last ns-form)))
    (t/is (= '{:exp.star/star exp.star.fallback/to-path
               :exp.dot/dot exp.dot.data/to-circle}
             (nth def-form 2)))))

(t/deftest fallbacks-are-empty-without-any
  (let [[_ def-form] (read-forms (codegen/generate-fallbacks [{:id "beta"}]))]
    (t/is (= '(def fallbacks {}) def-form))))
