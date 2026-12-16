;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.kitchen-tokens-test
  (:require
   [app.common.kitchen.open :as open]
   [app.common.schema :as sm]
   [app.common.types.token :as cto]
   [clojure.test :as t]))

(defn- parse-ms
  "A duration in ms or s, as `200ms` or `0.2s`, in milliseconds."
  [value]
  (when (string? value)
    (when-let [[_ n unit] (re-matches #"([0-9.]+)(ms|s)?" value)]
      (cond-> (parse-double n)
        (= unit "s") (* 1000)))))

(def ^:private contributions
  (open/get-contributions
   [{:experiment :motion
     :data {:token-types {:exp.motion/duration {:dtcg "duration" :resolve parse-ms}
                          :exp.motion/spring {:dtcg "spring"
                                              :resolve (fn [{:keys [stiffness damping]}]
                                                         (when (and (number? stiffness) (number? damping))
                                                           {:stiffness stiffness :damping damping}))}}
            :token-attrs {:exp.motion/rotate-x {:token-types #{:rotation :number}
                                                :shape-types #{:rect :frame}}
                          :exp.motion/delay {:shape-types #{:rect}}}}}]))

(def ^:private token-types (open/get-token-types contributions))
(def ^:private token-attrs (open/get-token-attrs contributions))

;; Scenario: an experiment adds a token type.
;; Proves: core's type map gains its DTCG name, and core's stay.
(t/deftest token-types-gain-the-experiment-types
  (let [types (open/extend-token-types cto/token-type->dtcg-token-type token-types)]
    (t/is (= "duration" (get types :exp.motion/duration)))
    (t/is (= "spring" (get types :exp.motion/spring)))
    (t/is (= "color" (get types :color)))))

;; Scenario: an experiment lets tokens apply to its shape attributes.
;; Proves: core's attribute set, schema, shape types and inputs take
;; them in, and core's own answers stay.
(t/deftest token-attributes-join-core-sets
  (t/is (contains? (open/extend-token-attr-keys cto/all-keys token-attrs) :exp.motion/rotate-x))
  (let [schema (open/extend-applied-tokens-schema cto/schema:applied-tokens cto/schema:token-name token-attrs)]
    (t/is (sm/validate schema {:exp.motion/rotate-x "angle.small" :rotation "angle.small"}))
    (t/is (not (sm/validate schema {:exp.motion/rotate-x 12}))))
  (let [attributes (open/extend-shape-type->attributes cto/shape-type->attributes token-attrs)]
    (t/is (contains? (attributes :rect false) :exp.motion/delay))
    (t/is (contains? (attributes :frame false) :exp.motion/rotate-x))
    (t/is (not (contains? (attributes :frame false) :exp.motion/delay)))
    (t/is (= (cto/shape-type->attributes :circle false) (attributes :circle false)))
    (t/is (nil? (attributes :unknown false))))
  (let [by-input (open/extend-tokens-by-input cto/tokens-by-input token-attrs)]
    (t/is (= #{:rotation :number} (set (:exp.motion/rotate-x by-input))))
    (t/is (not (contains? by-input :exp.motion/delay)))
    (t/is (= [:color] (:fill by-input)))))

(t/deftest a-changed-experiment-attribute-affects-itself
  (let [token-attrs* (open/extend-shape-attr->token-attrs (constantly nil) token-attrs)]
    (t/is (= #{:exp.motion/rotate-x} (token-attrs* :exp.motion/rotate-x)))
    (t/is (= #{:exp.motion/rotate-x} (token-attrs* :exp.motion/rotate-x nil)))
    (t/is (nil? (token-attrs* :exp.motion/other)))))

;; Scenario: a token of an experiment's type is resolved.
;; Proves: both resolvers use the type's `:resolve`, reject what it
;; rejects, and leave core's types to core.
(t/deftest tokenscript-converts-experiment-types
  (let [convert (open/extend-token-convert (fn [_ s _] {:value [:core s]}) identity token-types)]
    (t/is (= {:value 200.0} (convert :exp.motion/duration "0.2s")))
    (t/is (= {:value {:stiffness 170 :damping 26}}
             (convert :exp.motion/spring {:stiffness 170 :damping 26 :mass 1} nil)))
    (t/is (thrown? #?(:clj Exception :cljs :default) (convert :exp.motion/duration "fast")))
    (t/is (= {:value [:core "12"]} (convert :number "12")))))

(t/deftest style-dictionary-parses-experiment-types
  (let [parse (open/extend-token-parse (fn [type _] (when (= type :font-weight) :core))
                                       (fn [value] [:invalid value])
                                       token-types)]
    (t/is (= {:value 150.0} (parse :exp.motion/duration "150ms")))
    (t/is (= {:errors [[:invalid "soon"]]} (parse :exp.motion/duration "soon")))
    (t/is (= :core (parse :font-weight "bold")))
    (t/is (nil? (parse :color "#fff")))))
