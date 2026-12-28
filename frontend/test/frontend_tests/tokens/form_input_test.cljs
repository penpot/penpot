;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.tokens.form-input-test
  (:require
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.types.tokens-lib :as ctob]
   [app.config :as cf]
   [app.main.ui.workspace.tokens.management.forms.controls.color-input :as color-input]
   [app.main.ui.workspace.tokens.management.forms.controls.input :as input]
   [app.main.ui.workspace.tokens.management.forms.controls.utils :as csu]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]))

(def ^:private value-resolver @#'input/value-resolver)
(def ^:private resolve-color @#'color-input/resolve-value)
(def ^:private field-cleared? csu/field-cleared?)

(defn- tokens-map
  "Tokens map of a library with one set holding `tokens`."
  [& tokens]
  (let [lib (-> (ctob/make-tokens-lib)
                (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :core-set) :name "core")))]
    (-> (reduce (fn [lib token] (ctob/add-token lib (cthi/id :core-set) (ctob/make-token token))) lib tokens)
        (ctob/get-all-tokens-map))))

(def ^:private sets
  [[:core (tokens-map {:name "size" :value "16" :type :font-size}
                      {:name "type.body" :type :typography
                       :value {:font-size "{size}"}})]])

(defn- resolve-field
  "What a field of the token form for `token` shows for `value`, with
  tokenscript enabled. Tokenscript resolves synchronously."
  [token value]
  (let [result (atom nil)]
    (with-redefs [cf/flags (conj cf/flags :tokenscript)]
      (rx/sub! ((value-resolver nil sets token "type.new") value)
               #(reset! result %)))
    @result))

(t/deftest composite-fields-resolve-with-tokenscript
  (t/testing "a typography field resolves with its own type"
    (t/is (= {:value 32} (resolve-field {:type :font-size} "{size} * 2")))
    (t/is (= {:value 16} (resolve-field {:type :font-size} "1rem"))))

  (t/testing "a shadow field resolves as a dimension"
    (t/is (= {:value 8} (resolve-field {:type :dimensions} "{size} / 2"))))

  (t/testing "the reference field resolves the referenced typography"
    (t/is (= {:font-size 16}
             (:value (resolve-field {:type :typography} "{type.body}")))))

  (t/testing "a missing reference is an error"
    (t/is (= :error.style-dictionary/missing-reference
             (get-in (resolve-field {:type :font-size} "{missing}") [:error :error/code])))))

(defn- cleared-with-tokenscript?
  [input result]
  (with-redefs [cf/flags (conj cf/flags :tokenscript)]
    (field-cleared? input result)))

(t/deftest emptied-fields-are-cleared
  (t/testing "tokenscript resolves an empty field to an empty value, so the text of the field decides"
    (t/is (cleared-with-tokenscript? "" (resolve-field {:type :font-size} ""))))

  (t/testing "a field with a value is kept, resolved or not"
    (t/is (not (cleared-with-tokenscript? "16" (resolve-field {:type :font-size} "16"))))
    (t/is (not (cleared-with-tokenscript? "{missing}" (resolve-field {:type :font-size} "{missing}")))))

  (t/testing "an error without a value keeps the field"
    (let [result (resolve-field {:type :font-size} "{size} / 0")]
      (t/is (= :error.token/division-by-zero (get-in result [:error :error/code])))
      (t/is (not (cleared-with-tokenscript? "{size} / 0" result))))
    (let [result (resolve-field {:type :font-size} "{type.new}")]
      (t/is (= :error.token/circular-reference (get-in result [:error :error/code])))
      (t/is (not (cleared-with-tokenscript? "{type.new}" result))))))

(t/deftest shadow-color-field-keeps-a-circular-reference
  (let [result (atom nil)]
    (with-redefs [cf/flags (conj cf/flags :tokenscript)]
      (rx/sub! (resolve-color nil sets {:type :color} "shadow.new" "{shadow.new}")
               #(reset! result %)))
    (t/is (= :error.token/circular-reference (get-in @result [:error :error/code])))
    (t/is (not (cleared-with-tokenscript? "{shadow.new}" @result)))))

(t/deftest fields-resolve-with-style-dictionary-without-tokenscript
  (t/async
    done
    (let [tokens   (tokens-map {:name "size" :value "16" :type :font-size})
          resolver (with-redefs [cf/flags (disj cf/flags :tokenscript)]
                     (value-resolver tokens nil {:type :font-size} "type.new"))]
      (->> (rx/concat (resolver "{size} * 2") (resolver ""))
           (rx/reduce conj [])
           (rx/subs!
            (fn [[resolved emptied]]
              (t/is (= {:value 32} resolved))
              (t/is (with-redefs [cf/flags (disj cf/flags :tokenscript)]
                      (field-cleared? nil emptied))
                    "an emptied field is an invalid value on an empty string, which clears it")
              (done))
            (fn [cause]
              (t/is (nil? cause))
              (done)))))))
