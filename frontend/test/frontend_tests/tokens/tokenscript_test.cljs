;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.tokens.tokenscript-test
  (:require
   [app.common.files.changes :as ch]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.tokens :as cfo]
   [app.common.logic.tokens :as clo]
   [app.common.logic.tokens-resolution :as ctr]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.config :as cf]
   [app.main.data.style-dictionary :as sd]
   [app.main.data.tokenscript :as ts]
   [app.main.data.workspace.tokens.application :as dwta]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]))

(defn- tokens-map
  "Tokens map of a library with one set holding `tokens`."
  [& tokens]
  (let [lib (-> (ctob/make-tokens-lib)
                (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :core-set) :name "core")))]
    (-> (reduce (fn [lib token] (ctob/add-token lib (cthi/id :core-set) (ctob/make-token token))) lib tokens)
        (ctob/get-all-tokens-map))))

(t/deftest resolve-tokens-test
  (t/testing "resolves references and converts units to pixels"
    (let [resolved (ts/resolve-tokens
                    (tokens-map {:name "borderRadius.sm" :value "12px" :type :border-radius}
                                {:name "borderRadius.md-with-dashes" :value "{borderRadius.sm} * 2" :type :border-radius}
                                {:name "borderRadius.rem" :value "2rem" :type :border-radius}
                                {:name "opacity.half" :value "50%" :type :opacity}
                                {:name "borderRadius.large" :value "123456789012345" :type :border-radius}
                                {:name "borderRadius.largePx" :value "123456789012345px" :type :border-radius}
                                {:name "borderRadius.largeFn" :value "{borderRadius.sm} * 200000000" :type :border-radius}
                                {:name "borderRadius.infinite" :value "10 ^ 400" :type :border-radius}
                                {:name "borderRadius.infiniteRef" :value "{borderRadius.infinite} * 2" :type :border-radius}))]
      (t/is (= 12 (get-in resolved ["borderRadius.sm" :resolved-value])))
      (t/is (= 24 (get-in resolved ["borderRadius.md-with-dashes" :resolved-value])))
      (t/is (= 32 (get-in resolved ["borderRadius.rem" :resolved-value])))
      (t/is (= 0.5 (get-in resolved ["opacity.half" :resolved-value])))
      (doseq [name ["borderRadius.large" "borderRadius.largePx" "borderRadius.largeFn"
                    "borderRadius.infinite" "borderRadius.infiniteRef"]]
        (t/is (nil? (get-in resolved [name :resolved-value])))
        (t/is (= :error.token/number-too-large (get-in resolved [name :errors 0 :error/code])))))))

(t/deftest resolve-tokens-colors-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "color.red" :value "#ff0000" :type :color}
                              {:name "color.alias" :value "{color.red}" :type :color}
                              {:name "color.alpha" :value "#ff000080" :type :color}
                              {:name "color.named" :value "red" :type :color}
                              {:name "color.light" :value "lighten({color.red}, 0.2)" :type :color}))]
    (t/is (= "#ff0000" (get-in resolved ["color.alias" :resolved-value])))
    (t/is (= "#ff000080" (get-in resolved ["color.alpha" :resolved-value])) "alpha is kept as hex8")
    (t/is (= "#FF0000" (get-in resolved ["color.named" :resolved-value])) "css names resolve")
    (t/is (string? (get-in resolved ["color.light" :resolved-value])) "color functions resolve to hex")))

(t/deftest resolve-tokens-errors-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "a" :value "{missing}" :type :border-radius}
                              {:name "b" :value "{a} + 1" :type :border-radius}
                              {:name "x" :value "{y}" :type :border-radius}
                              {:name "y" :value "{x}" :type :border-radius}
                              {:name "z" :value "{x} + 1" :type :border-radius}
                              {:name "bad" :value "1 ´ 2" :type :border-radius}))]
    (t/is (= :error.style-dictionary/missing-reference (get-in resolved ["a" :errors 0 :error/code])))
    (t/is (= ["missing"] (get-in resolved ["a" :errors 0 :error/value])))
    (t/is (= :error.style-dictionary/missing-reference (get-in resolved ["b" :errors 0 :error/code]))
          "dependents report the missing token")
    (t/is (= ["missing"] (get-in resolved ["b" :errors 0 :error/value])))
    (t/is (= :error.token/circular-reference (get-in resolved ["x" :errors 0 :error/code])))
    (t/is (= :error.token/circular-reference (get-in resolved ["y" :errors 0 :error/code])))
    (t/is (= :error.token/circular-reference (get-in resolved ["z" :errors 0 :error/code]))
          "dependents of a cycle report the cycle")
    (t/is (= :error.style-dictionary/invalid-token-value (get-in resolved ["bad" :errors 0 :error/code])))))

(t/deftest resolve-tokens-error-codes-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "zero" :value "1 / 0" :type :number}
                              {:name "mod-zero" :value "mod(4, 0)" :type :number}
                              {:name "units" :value "1px * 2em" :type :sizing}
                              {:name "fn" :value "foo(1)" :type :number}
                              {:name "ln" :value "ln(0)" :type :number}
                              {:name "ref" :value "{zero} + 1" :type :number}))
        error (fn [name] (select-keys (get-in resolved [name :errors 0]) [:error/code :error/value]))]
    (t/is (= {:error/code :error.token/division-by-zero :error/value nil} (error "zero")))
    (t/is (= {:error/code :error.token/division-by-zero :error/value nil} (error "mod-zero")))
    (t/is (= {:error/code :error.token/incompatible-units :error/value ["px" "em"]} (error "units")))
    (t/is (= {:error/code :error.token/unknown-function :error/value "foo"} (error "fn")))
    (t/is (= {:error/code :error.token/function-argument-out-of-range :error/value "ln"} (error "ln")))
    (t/is (= {:error/code :error.style-dictionary/invalid-token-value :error/value "{zero} + 1"} (error "ref"))
          "a token failing through its reference is an invalid value")))

;; A token cannot contain tokens: next to a token "a", the tokens "a.b"
;; and "a.b.c" get a name collision error and `{a.b}` is missing (#9584).
(t/deftest resolve-tokens-name-collision-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "a" :value "8px" :type :border-radius}
                              {:name "a.b" :value "12px" :type :border-radius}
                              {:name "a.b.c" :value "1px" :type :border-radius}
                              {:name "c" :value "{a} + {a.b}" :type :border-radius}))
        error (fn [name] (select-keys (get-in resolved [name :errors 0]) [:error/code :error/value]))]
    (t/is (= 8 (get-in resolved ["a" :resolved-value])))
    (t/is (nil? (get-in resolved ["a" :errors])))
    (t/is (nil? (get-in resolved ["a.b" :resolved-value])))
    (t/is (= {:error/code :error.token/name-collision :error/value "a.b"} (error "a.b")))
    (t/is (= {:error/code :error.token/name-collision :error/value "a.b.c"} (error "a.b.c")))
    (t/is (= {:error/code :error.style-dictionary/missing-reference :error/value ["a.b"]} (error "c"))))
  (t/testing "a new token below an existing one collides"
    (let [sets [[:core (tokens-map {:name "rad1" :value "8px" :type :border-radius})]]
          resolved (ts/resolve-draft sets {:name "rad1.bad" :value "10" :type :border-radius})]
      (t/is (= :error.token/name-collision (get-in resolved [:errors 0 :error/code]))))))

(t/deftest resolve-tokens-composites-test
  (t/testing "typography and shadow tokens resolve field by field"
    (let [resolved (ts/resolve-tokens
                    (tokens-map {:name "size" :value "16" :type :font-size}
                                {:name "typo" :type :typography
                                 :value {:font-family ["Roboto" "Arial"]
                                         :font-size "{size} * 2"
                                         :font-weight "700 Italic"
                                         :line-height "48px"}}
                                {:name "shadow" :type :shadow
                                 :value [{:offset-x "2" :offset-y "{size}" :blur "4" :spread "0"
                                          :color "#000" :inset false}]}))]
      (t/is (= {:font-family ["Roboto" "Arial"] :font-size 32 :font-weight "700 Italic" :line-height 1.5}
               (get-in resolved ["typo" :resolved-value]))
            "line heights in pixels become a ratio of the font size")
      (t/is (= [{:offset-x 2 :offset-y 16 :blur 4 :spread 0 :color "#000" :inset false}]
               (get-in resolved ["shadow" :resolved-value])))))
  (t/testing "font families referencing a font family token are flattened"
    (let [resolved (ts/resolve-tokens
                    (tokens-map {:name "families" :value ["Arial" "sans-serif"] :type :font-family}
                                {:name "single" :value "Roboto" :type :font-family}
                                {:name "typo" :value {:font-family ["{families}"]} :type :typography}))]
      (t/is (= ["Arial" "sans-serif"] (get-in resolved ["families" :resolved-value])))
      (t/is (= ["Roboto"] (get-in resolved ["single" :resolved-value])))
      (t/is (= ["Arial" "sans-serif"] (get-in resolved ["typo" :resolved-value :font-family])))))
  (t/testing "a typography token with an array value is invalid"
    (let [resolved (ts/resolve-tokens (tokens-map {:name "typography.bad" :value ["Roboto"] :type :typography}))]
      (t/is (nil? (get-in resolved ["typography.bad" :resolved-value])))
      (t/is (= :error.style-dictionary/invalid-token-value-typography
               (get-in resolved ["typography.bad" :errors 0 :error/code]))))))

(t/deftest resolve-tokens-value-validation-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "opacity.bad" :value "2" :type :opacity}
                              {:name "stroke.bad" :value "-1" :type :stroke-width}
                              {:name "case.ok" :value "uppercase" :type :text-case}
                              {:name "case.bad" :value "wat" :type :text-case}
                              {:name "weight.ok" :value "bold" :type :font-weight}
                              {:name "weight.bad" :value "heavyish" :type :font-weight}
                              {:name "radius.negative" :value "-4" :type :border-radius}
                              {:name "radius.unit" :value "10deg" :type :border-radius}
                              {:name "font-size.negative" :value "-12px" :type :font-size}
                              {:name "sizing.negative" :value "-10" :type :sizing}
                              {:name "typography.negative" :value {:font-size "-12"} :type :typography}))]
    (t/is (= :error.style-dictionary/invalid-token-value-opacity (get-in resolved ["opacity.bad" :errors 0 :error/code])))
    (t/is (= :error.style-dictionary/invalid-token-value-stroke-width (get-in resolved ["stroke.bad" :errors 0 :error/code])))
    (t/is (= "uppercase" (get-in resolved ["case.ok" :resolved-value])))
    (t/is (= :error.style-dictionary/invalid-token-value-text-case (get-in resolved ["case.bad" :errors 0 :error/code])))
    (t/is (= "bold" (get-in resolved ["weight.ok" :resolved-value])))
    (t/is (= :error.style-dictionary/invalid-token-value-font-weight (get-in resolved ["weight.bad" :errors 0 :error/code])))
    ;; Since tokenscript v0.5.0, radii, font sizes, sizes and line heights
    ;; can't be negative, and lengths take only length units
    (doseq [name ["radius.negative" "radius.unit" "font-size.negative" "sizing.negative"]]
      (t/is (nil? (get-in resolved [name :resolved-value])))
      (t/is (= :error.style-dictionary/invalid-token-value (get-in resolved [name :errors 0 :error/code]))))
    (t/is (nil? (get-in resolved ["typography.negative" :resolved-value])))
    (t/is (= :error.style-dictionary/invalid-token-value-typography
             (get-in resolved ["typography.negative" :errors 0 :error/code])))))

;; `black` is also a CSS color name, which tokenscript reads as a color
;; (#13540).
(t/deftest resolve-tokens-font-weight-names-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "weight.black" :value "black" :type :font-weight}
                              {:name "weight.black-upper" :value "Black" :type :font-weight}
                              {:name "weight.black-italic" :value "black italic" :type :font-weight}
                              {:name "weight.extra-black" :value "Extra black italic" :type :font-weight}
                              {:name "weight.alias" :value "{weight.black}" :type :font-weight}
                              {:name "weight.number" :value "700 Italic" :type :font-weight}
                              {:name "typo" :type :typography
                               :value {:font-family ["Roboto"] :font-size "16" :font-weight "Black"}}))]
    (doseq [[name value] [["weight.black" "black"]
                          ["weight.black-upper" "Black"]
                          ["weight.black-italic" "black italic"]
                          ["weight.extra-black" "Extra black italic"]
                          ["weight.alias" "black"]
                          ["weight.number" "700 Italic"]]]
      (t/is (nil? (get-in resolved [name :errors])) name)
      (t/is (= value (get-in resolved [name :resolved-value])) name))
    (t/is (nil? (get-in resolved ["typo" :errors])))
    (t/is (= "Black" (get-in resolved ["typo" :resolved-value :font-weight])))))

;; The interpreter validates the kind of value of each token type: `1foo`
;; and `1 2` are lists, not numbers.
(t/deftest resolve-tokens-type-validation-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "size.glued" :value "1foo" :type :dimensions}
                              {:name "size.list" :value "1 2" :type :sizing}
                              {:name "size.ok" :value "1rem" :type :sizing}
                              {:name "number.glued" :value "1foo" :type :number}
                              {:name "number.unit" :value "10px" :type :number}
                              {:name "number.ok" :value "1.5" :type :number}
                              {:name "opacity.percent" :value "150%" :type :opacity}
                              {:name "typography.bad" :value {:font-size "1foo" :line-height "1.5"} :type :typography}
                              {:name "shadow.bad" :value "8" :type :shadow}))
        code (fn [name] (get-in resolved [name :errors 0 :error/code]))]
    (doseq [name ["size.glued" "size.list" "number.glued"]]
      (t/is (nil? (get-in resolved [name :resolved-value])))
      (t/is (= :error.style-dictionary/invalid-token-value (code name))))
    (t/is (= "1foo" (get-in resolved ["size.glued" :errors 0 :error/value])))
    (t/is (= :error.style-dictionary/value-with-units (code "number.unit")))
    (t/is (= :error.style-dictionary/invalid-token-value-opacity (code "opacity.percent")))
    (t/is (= :error.style-dictionary/invalid-token-value-typography (code "typography.bad")))
    (t/is (= :error.style-dictionary/invalid-token-value-shadow (code "shadow.bad")))
    (t/is (= 16 (get-in resolved ["size.ok" :resolved-value])))
    (t/is (= 1.5 (get-in resolved ["number.ok" :resolved-value])))))

;; Dimension tokens take px, rem and %, letter spacing px and rem, and
;; line heights also a plain multiplier. Any other unit is an error.
(t/deftest resolve-tokens-units-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "size.px" :value "8px" :type :sizing}
                              {:name "size.rem" :value "2rem" :type :sizing}
                              {:name "size.plain" :value "8" :type :dimensions}
                              {:name "size.percent" :value "50%" :type :sizing}
                              {:name "size.em" :value "2em" :type :sizing}
                              {:name "size.vw" :value "10vw" :type :dimensions}
                              {:name "radius.deg" :value "4deg" :type :border-radius}
                              {:name "font.pt" :value "12pt" :type :font-size}
                              {:name "spacing.em-ref" :value "{size.plain} * 1em" :type :spacing}
                              {:name "stroke.em" :value "1em" :type :stroke-width}
                              {:name "letter.rem" :value "0.1rem" :type :letter-spacing}
                              {:name "letter.percent" :value "10%" :type :letter-spacing}))
        code (fn [name] (get-in resolved [name :errors 0 :error/code]))]
    (t/testing "px and rem resolve to pixels, a plain number is pixels"
      (t/is (= 8 (get-in resolved ["size.px" :resolved-value])))
      (t/is (= 32 (get-in resolved ["size.rem" :resolved-value])))
      (t/is (= 8 (get-in resolved ["size.plain" :resolved-value])))
      (t/is (= 1.6 (get-in resolved ["letter.rem" :resolved-value]))))
    (t/testing "a percentage is still taken"
      (t/is (nil? (get-in resolved ["size.percent" :errors]))))
    (t/testing "other units are invalid values"
      (doseq [name ["size.em" "size.vw" "radius.deg" "font.pt" "spacing.em-ref" "stroke.em"]]
        (t/is (nil? (get-in resolved [name :resolved-value])) name)
        (t/is (= :error.style-dictionary/invalid-token-value (code name)) name))
      (t/is (= "2em" (get-in resolved ["size.em" :errors 0 :error/value]))))
    (t/testing "letter spacing takes no percentage"
      (t/is (= :error.style-dictionary/value-with-percent (code "letter.percent"))))))

(t/deftest resolve-tokens-composite-units-test
  (let [typography (fn [fields] {:type :typography :value (merge {:font-size "16"} fields)})
        resolved   (ts/resolve-tokens
                    (tokens-map (assoc (typography {:line-height "150%"}) :name "lh.percent")
                                (assoc (typography {:line-height "1.5"}) :name "lh.plain")
                                (assoc (typography {:line-height "24px"}) :name "lh.px")
                                (assoc (typography {:line-height "1.5rem"}) :name "lh.rem")
                                (assoc (typography {:line-height "1.5em"}) :name "lh.em")
                                (assoc (typography {:letter-spacing "10%"}) :name "ls.percent")
                                {:name "shadow.em" :type :shadow
                                 :value [{:offset-x "0" :offset-y "4" :blur "1em" :spread "0"
                                          :color "#000" :inset false}]}))
        code (fn [name] (get-in resolved [name :errors 0 :error/code]))]
    (t/testing "a line height is a percentage, a multiplier, or pixels and rems relative to the font size"
      (doseq [name ["lh.percent" "lh.plain" "lh.px" "lh.rem"]]
        (t/is (= 1.5 (get-in resolved [name :resolved-value :line-height])) name)))
    (t/testing "a field in another unit fails its composite"
      (t/is (= :error.style-dictionary/invalid-token-value-typography (code "lh.em")))
      (t/is (= :error.style-dictionary/invalid-token-value-shadow (code "shadow.em"))))
    (t/testing "a percentage letter spacing says so"
      (t/is (= :error.style-dictionary/value-with-percent (code "ls.percent"))))))

;; A token with a `nil` value (e.g. a composite typography token saved via
;; the workspace form with no fields filled in) is tagged with an empty
;; input error and does not affect the other tokens.
(t/deftest resolve-tokens-nil-value-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "typography.empty" :value nil :type :typography}
                              {:name "borderRadius.sm" :value "12px" :type :border-radius}))]
    (t/is (nil? (get-in resolved ["typography.empty" :resolved-value])))
    (t/is (= :error.token/empty-input (get-in resolved ["typography.empty" :errors 0 :error/code])))
    (t/is (= 12 (get-in resolved ["borderRadius.sm" :resolved-value])))))

;; Text case and text decoration values are keywords in any letter case;
;; they resolve to the lower case keyword the text attributes use, as with
;; Style Dictionary (#13543).
(t/deftest resolve-tokens-keyword-case-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "case.capitalize" :value "Capitalize" :type :text-case}
                              {:name "case.upper" :value "UPPERCASE" :type :text-case}
                              {:name "case.spaces" :value " None " :type :text-case}
                              {:name "case.ref" :value "{case.upper}" :type :text-case}
                              {:name "decoration.underline" :value "Underline" :type :text-decoration}
                              {:name "decoration.strike" :value "Strike-Through" :type :text-decoration}
                              {:name "decoration.bad" :value "Wavy" :type :text-decoration}
                              {:name "typo" :type :typography
                               :value {:text-case "Capitalize" :text-decoration "{decoration.underline}"}}))
        value (fn [name] (get-in resolved [name :resolved-value]))]
    (t/is (= "capitalize" (value "case.capitalize")))
    (t/is (= "uppercase" (value "case.upper")))
    (t/is (= "none" (value "case.spaces")))
    (t/is (= "uppercase" (value "case.ref")))
    (t/is (= "underline" (value "decoration.underline")))
    (t/is (= "strike-through" (value "decoration.strike")))
    (t/is (= {:error/code :error.style-dictionary/invalid-token-value-text-decoration :error/value "Wavy"}
             (select-keys (get-in resolved ["decoration.bad" :errors 0]) [:error/code :error/value]))
          "an invalid keyword is reported as written")
    (t/is (= {:text-case "capitalize" :text-decoration "underline"} (value "typo")))))

;; A percentage is a fraction only where the attribute is one (opacity,
;; typography line heights); the other types take its number, as with
;; Style Dictionary (#13538). Arithmetic with percentages is not as with
;; Style Dictionary: see `percent-math-unlike-style-dictionary-test`.
(t/deftest resolve-tokens-percent-test
  (let [resolved (ts/resolve-tokens
                  (tokens-map {:name "font.size" :value "120%" :type :font-size}
                              {:name "font.ref" :value "{font.size}" :type :font-size}
                              {:name "size" :value "50%" :type :sizing}
                              {:name "sum" :value "{size} + 50%" :type :sizing}
                              {:name "radius" :value "50%" :type :border-radius}
                              {:name "opacity" :value "50%" :type :opacity}
                              {:name "spacing" :value "10%" :type :letter-spacing}
                              {:name "typo" :type :typography
                               :value {:font-size "{font.size}" :line-height "150%"}}
                              {:name "typo-px" :type :typography
                               :value {:font-size "200%" :line-height "300px"}}
                              {:name "typo-spacing" :type :typography
                               :value {:font-size "16" :letter-spacing "10%"}}))
        value (fn [name] (get-in resolved [name :resolved-value]))
        code  (fn [name] (get-in resolved [name :errors 0 :error/code]))]
    (t/is (= 120 (value "font.size")))
    (t/is (= 120 (value "font.ref")))
    (t/is (= 50 (value "size")))
    (t/is (= 100 (value "sum")) "percentages add up to a percentage")
    (t/is (= 50 (value "radius")))
    (t/is (= 0.5 (value "opacity")))
    (t/is (= {:font-size 120 :line-height 1.5} (value "typo")))
    (t/is (= {:font-size 200 :line-height 1.5} (value "typo-px")))
    (t/is (= :error.style-dictionary/value-with-percent (code "spacing"))
          "letter spacing has no percentages")
    (t/is (= :error.style-dictionary/value-with-percent (code "typo-spacing"))))
  (t/testing "the plugin value takes a percentage font size as its number and a percentage line height as a fraction"
    (let [resolved (ts/resolve-tokens
                    (tokens-map {:name "typo" :type :typography
                                 :value {:font-size "120%" :line-height "150%"}}))]
      (t/is (= {:font-size 120 :line-height 1.5} (ts/plugin-value (get resolved "typo")))))))

;; BREAKING CHANGE from Style Dictionary: arithmetic with percentages.
;;
;; Tokenscript computes these token values differently, so a file whose
;; tokens do math with percentages resolves to other numbers than it did
;; with Style Dictionary. Each row is `[type value tokenscript
;; style-dictionary]`; the test below checks both resolvers. In the
;; rows, `pct` is `50%`, `base` is `16px` and `o` is an opacity of `25%`.
(def ^:private percent-math-unlike-style-dictionary
  (let [invalid :error.style-dictionary/invalid-token-value]
    [;; A percentage multiplied or divided by a number is a factor, where
     ;; Style Dictionary kept it a percentage.
     [:font-size "50% * 3" 1.5 150]
     [:font-size "3 * 50%" 1.5 150]
     [:sizing "{pct} / 2" 0.25 25]
     [:sizing "(50% + 50%) * 2" 2 200]

     ;; A number or a length times a percentage is that share of it,
     ;; where Style Dictionary multiplied the two numbers.
     [:font-size "16 * 150%" 24 2400]
     [:font-size "{base} * 150%" 24 2400]

     ;; Style Dictionary rejects these; tokenscript computes them.
     [:font-size "16 + 50%" 24 invalid]
     [:font-size "{base} + 50%" 24 invalid]
     [:sizing "100 / 50%" 200 invalid]
     [:sizing "50% * 50%" 2500 invalid]
     [:sizing "50% / 25%" 2 invalid]
     [:number "50% * 3" 1.5 invalid]

     ;; Opacities add up as percentages, where Style Dictionary added a
     ;; fraction and a percentage.
     [:opacity "{o} + 25%" 0.5 0.0025]]))

(t/deftest percent-math-unlike-style-dictionary-test
  (t/async
    done
    (let [rows        percent-math-unlike-style-dictionary
          case-name   #(str "case." %)
          tokens      (apply tokens-map
                             {:name "pct" :value "50%" :type :sizing}
                             {:name "base" :value "16px" :type :font-size}
                             {:name "o" :value "25%" :type :opacity}
                             (map-indexed (fn [index [token-type value]]
                                            {:name (case-name index) :value value :type token-type})
                                          rows))
          outcome     (fn [resolved index]
                        (let [token (get resolved (case-name index))]
                          (or (get-in token [:errors 0 :error/code])
                              (:resolved-value token))))
          tokenscript (ts/resolve-tokens tokens)]
      (->> (sd/resolve-tokens tokens)
           (rx/subs!
            (fn [style-dictionary]
              (doseq [[index [token-type value with-tokenscript with-style-dictionary]] (map-indexed vector rows)]
                (t/is (= with-tokenscript (outcome tokenscript index))
                      (str (name token-type) " " value " with tokenscript"))
                (t/is (= with-style-dictionary (outcome style-dictionary index))
                      (str (name token-type) " " value " with Style Dictionary")))
              (done))
            (fn [cause]
              (t/is (nil? cause))
              (done)))))))

(t/deftest resolve-draft-test
  (let [sets [[:core (tokens-map {:name "a" :value "8px" :type :border-radius})]]
        resolved (ts/resolve-draft sets {:name "b" :value "{a} * 2" :type :border-radius})]
    (t/is (= 16 (:resolved-value resolved)))))

;; Incremental resolution ------------------------------------------------------
;;
;; The adapter keeps the interpreter state of the last resolutions. A new
;; map re-resolves only the tokens that changed and their dependents; the
;; output entries of every other token are the previous objects.

(defn- token
  [attrs]
  (ctob/make-token attrs))

(defn- by-name
  [& tokens]
  (into {} (map (fn [t] [(:name t) t])) tokens))

(t/deftest resolve-tokens-incremental-test
  (let [base (token {:name "base" :value "8" :type :sizing})
        double (token {:name "double" :value "{base} * 2" :type :sizing})
        other (token {:name "other" :value "1" :type :sizing})
        first-run (ts/resolve-tokens (by-name base double other))
        edited (assoc base :value "10")
        edited-tokens (by-name edited double other)
        second-run (ts/resolve-tokens edited-tokens)]
    (t/is (= 16 (get-in first-run ["double" :resolved-value])))
    (t/is (= 10 (get-in second-run ["base" :resolved-value])))
    (t/is (= 20 (get-in second-run ["double" :resolved-value])) "dependents are re-resolved")
    (t/is (identical? (get first-run "other") (get second-run "other"))
          "tokens the edit did not reach keep their output object")
    (t/is (not (identical? (get first-run "double") (get second-run "double"))))
    (t/is (identical? second-run (ts/resolve-tokens edited-tokens))
          "the same input returns the cached output")))

(t/deftest resolve-tokens-incremental-errors-test
  (t/testing "a token fixed by an edit and the tokens waiting for it recover"
    (let [ref (token {:name "ref" :value "{missing}" :type :sizing})
          first-run (ts/resolve-tokens (by-name ref))
          missing (token {:name "missing" :value "4" :type :sizing})
          second-run (ts/resolve-tokens (by-name ref missing))
          third-run (ts/resolve-tokens (by-name ref))]
      (t/is (= :error.style-dictionary/missing-reference (get-in first-run ["ref" :errors 0 :error/code])))
      (t/is (= 4 (get-in second-run ["ref" :resolved-value])))
      (t/is (= :error.style-dictionary/missing-reference (get-in third-run ["ref" :errors 0 :error/code]))
            "deleting the token breaks the reference again")))
  (t/testing "a token that loses its value is an empty input and its references break"
    (let [a (token {:name "a" :value "8" :type :sizing})
          b (token {:name "b" :value "{a}" :type :sizing})
          first-run (ts/resolve-tokens (by-name a b))
          second-run (ts/resolve-tokens (by-name (assoc a :value nil) b))]
      (t/is (= 8 (get-in first-run ["b" :resolved-value])))
      (t/is (= :error.token/empty-input (get-in second-run ["a" :errors 0 :error/code])))
      (t/is (= :error.style-dictionary/missing-reference (get-in second-run ["b" :errors 0 :error/code]))))))

(t/deftest resolve-sets-test
  (let [core-base (token {:name "base" :value "8" :type :sizing})
        double (token {:name "double" :value "{base} * 2" :type :sizing})
        other (token {:name "other" :value "1" :type :sizing})
        theme-base (token {:name "base" :value "10" :type :sizing})
        core (by-name core-base double other)
        theme (by-name theme-base)
        resolved (ts/resolve-sets [[:core core] [:theme theme]])]
    (t/testing "a later set wins and the result holds the winning tokens"
      (t/is (= 10 (get-in resolved ["base" :resolved-value])))
      (t/is (= (:id theme-base) (get-in resolved ["base" :id])) "the output token is the winning record")
      (t/is (= 20 (get-in resolved ["double" :resolved-value]))))
    (t/testing "editing a token a later set overrides changes nothing visible"
      (let [resolved' (ts/resolve-sets [[:core (by-name (assoc core-base :value "99") double other)] [:theme theme]])]
        (t/is (= 10 (get-in resolved' ["base" :resolved-value])))
        (t/is (identical? (get resolved "double") (get resolved' "double")))))
    (t/testing "activating a set in the middle re-resolves the names it wins and their dependents"
      (let [mid (by-name (token {:name "other" :value "5" :type :sizing})
                         (token {:name "new" :value "{other} + 1" :type :sizing}))
            resolved' (ts/resolve-sets [[:core core] [:mid mid] [:theme theme]])]
        (t/is (= 5 (get-in resolved' ["other" :resolved-value])))
        (t/is (= 6 (get-in resolved' ["new" :resolved-value])))
        (t/is (identical? (get resolved "base") (get resolved' "base")))
        (t/is (identical? (get resolved "double") (get resolved' "double")))))
    (t/testing "an empty value in a later set hides the earlier definition"
      (let [resolved' (ts/resolve-sets [[:core core] [:theme (by-name (assoc theme-base :value nil))]])]
        (t/is (= :error.token/empty-input (get-in resolved' ["base" :errors 0 :error/code])))
        (t/is (= :error.style-dictionary/missing-reference (get-in resolved' ["double" :errors 0 :error/code])))))
    (t/testing "a preview against the same sets does not change their cached result"
      (let [preview (ts/resolve-sets [[:core core] [:theme theme] [:draft (by-name (assoc core-base :value "1"))]])]
        (t/is (= 2 (get-in preview ["double" :resolved-value])))
        (t/is (identical? resolved (ts/resolve-sets [[:core core] [:theme theme]])))))))

;; The active sets go to the resolver unmerged; the result is the one of
;; the merged active tokens.
(t/deftest resolve-active-sets-test
  (let [lib (-> (ctob/make-tokens-lib)
                (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :core) :name "core"))
                (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :dark) :name "dark"))
                (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :extra) :name "extra"))
                (ctob/add-token (cthi/id :core) (ctob/make-token {:name "base" :value "8" :type :sizing}))
                (ctob/add-token (cthi/id :core) (ctob/make-token {:name "double" :value "{base} * 2" :type :sizing}))
                (ctob/add-token (cthi/id :dark) (ctob/make-token {:name "base" :value "10" :type :sizing}))
                (ctob/add-token (cthi/id :extra) (ctob/make-token {:name "base" :value "1" :type :sizing})))
        status (ctos/make-tokens-status :active-set-ids #{(cthi/id :core) (cthi/id :dark)})
        values (fn [resolved] (update-vals resolved :resolved-value))
        by-sets (ts/resolve-sets (cfo/get-active-token-sets status lib))]
    (t/is (= {"base" 10 "double" 20} (values by-sets)))
    (t/is (= (values (ts/resolve-tokens (cfo/get-tokens-in-active-sets status lib))) (values by-sets)))
    (t/is (identical? by-sets (ts/resolve-sets (cfo/get-active-token-sets status lib)))
          "the same sets from the library return the cached output")
    (t/testing "a forced inactive set comes first, as in the merged variant"
      (let [forced (ts/resolve-sets (cfo/get-active-token-sets-force status lib (cthi/id :extra)))]
        (t/is (= (values (ts/resolve-tokens (cfo/get-tokens-in-active-sets-force status lib (cthi/id :extra))))
                 (values forced)))
        (t/is (= 10 (get-in forced ["base" :resolved-value])))))))

;; A token edited in a form resolves against every set of the library with
;; the selected set on top, and the draft on top of that.
(t/deftest resolve-edited-token-test
  (let [lib (-> (ctob/make-tokens-lib)
                (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :base) :name "base"))
                (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :brand) :name "brand"))
                (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :other) :name "other"))
                (ctob/add-token (cthi/id :base) (ctob/make-token {:name "size" :value "4" :type :sizing}))
                (ctob/add-token (cthi/id :base) (ctob/make-token {:name "double" :value "{size} * 2" :type :sizing}))
                (ctob/add-token (cthi/id :brand) (ctob/make-token {:name "size" :value "8" :type :sizing}))
                (ctob/add-token (cthi/id :other) (ctob/make-token {:name "size" :value "16" :type :sizing})))
        sets (cfo/get-token-sets-for-edit lib (cthi/id :brand))
        values (fn [resolved] (update-vals resolved :resolved-value))]
    (t/testing "the selected set is moved last and wins, as when merged over all tokens"
      (t/is (= [(cthi/id :base) (cthi/id :other) (cthi/id :brand)] (mapv first sets)))
      (t/is (= (values (ts/resolve-tokens (merge (ctob/get-all-tokens-map lib) (ctob/get-tokens lib (cthi/id :brand)))))
               (values (ts/resolve-sets sets))))
      (t/is (= 8 (get-in (ts/resolve-sets sets) ["size" :resolved-value]))))
    (t/testing "the draft wins over every set and its dependents see it"
      (t/is (= 3 (:resolved-value (ts/resolve-draft sets {:name "size" :value "3" :type :sizing}))))
      (t/is (= 14 (:resolved-value (ts/resolve-draft sets {:name "tmp" :value "{double} - 2" :type :sizing})))
            "each draft replaces the previous one"))
    (t/testing "a renamed token is left out of every set, so references to it break"
      (let [sets' (cfo/without-token sets "size")]
        (t/is (not-any? #(contains? (second %) "size") sets'))
        (t/is (= :error.style-dictionary/missing-reference
                 (get-in (ts/resolve-draft sets' {:name "tmp" :value "{size}" :type :sizing}) [:errors 0 :error/code]))))
      (t/is (= [false true true] (mapv identical? sets (cfo/without-token sets "double")))
            "sets without the token stay the same objects"))
    (t/testing "typing in a form does not push resolutions out of the cache"
      (let [active (cfo/get-active-token-sets (ctos/make-tokens-status :active-set-ids #{(cthi/id :base)}) lib)
            before (ts/resolve-sets active)]
        (doseq [v (range 20)]
          (ts/resolve-draft sets {:name "size" :value (str v) :type :sizing}))
        (t/is (identical? before (ts/resolve-sets active)))))))

(t/deftest resolve-sets-empty-test
  (t/is (= {} (ts/resolve-sets [])))
  (t/is (= {} (ts/resolve-tokens {}))))

;; Renaming a token, with or without updating the references to it (see
;; `clo/generate-rename-token-references`), resolves as with
;; StyleDictionary. The renamed library is resolved from the interpreter
;; state of the library before the rename, as in the workspace.

(defn- rename-token
  [lib set-name old-name new-name]
  (let [set-id (ctob/get-id (ctob/get-set-by-name lib set-name))
        token  (ctob/get-token-by-name lib set-name old-name)]
    (ctob/update-token lib set-id (:id token) #(assoc % :name new-name))))

(defn- update-references
  [lib old-name new-name]
  (let [data    {:tokens-lib lib}
        changes (-> (pcb/empty-changes)
                    (pcb/with-library-data data)
                    (clo/generate-rename-token-references {old-name new-name} {:scope :all}))]
    (:tokens-lib (ch/process-changes data (:redo-changes changes)))))

(defn- resolved-values
  [resolved]
  (update-vals resolved (fn [token]
                          (if-let [errors (seq (:errors token))]
                            (mapv :error/code errors)
                            (:resolved-value token)))))

(t/deftest rename-token-as-style-dictionary-test
  (t/async
    done
    (let [lib (-> (ctob/make-tokens-lib)
                  (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :core) :name "core"))
                  (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :theme) :name "theme"))
                  (ctob/add-token (cthi/id :core) (ctob/make-token {:name "size" :value "4" :type :sizing}))
                  (ctob/add-token (cthi/id :core) (ctob/make-token {:name "double" :value "{size} * 2" :type :sizing}))
                  (ctob/add-token (cthi/id :core) (ctob/make-token {:name "brand.color" :value "#ff0000" :type :color}))
                  (ctob/add-token (cthi/id :core) (ctob/make-token {:name "accent" :value "{brand.color}" :type :color}))
                  (ctob/add-token (cthi/id :core) (ctob/make-token {:name "radius" :value "{size} + 1" :type :border-radius}))
                  (ctob/add-token (cthi/id :theme) (ctob/make-token {:name "size" :value "8" :type :sizing})))
          status (ctos/make-tokens-status :active-set-ids #{(cthi/id :core) (cthi/id :theme)})
          cases  [["the visible definition, references updated"
                   #(-> % (rename-token "theme" "size" "space") (update-references "size" "space"))]
                  ["the visible definition, references kept: the earlier one shows through"
                   #(rename-token % "theme" "size" "space")]
                  ["a shadowed definition, references updated"
                   #(-> % (rename-token "core" "size" "space") (update-references "size" "space"))]
                  ["a shadowed definition, references kept"
                   #(rename-token % "core" "size" "space")]
                  ["a referenced token, references updated"
                   #(-> % (rename-token "core" "brand.color" "brand.primary") (update-references "brand.color" "brand.primary"))]
                  ["a referenced token, references kept: they break"
                   #(rename-token % "core" "brand.color" "brand.primary")]
                  ["to a name an earlier set defines"
                   #(rename-token % "theme" "size" "double")]
                  ["and back"
                   #(-> % (rename-token "theme" "size" "space") (rename-token "theme" "space" "size"))]]
          ;; each case resolves the library first, so the renamed one is
          ;; resolved incrementally from its state
          results (mapv (fn [[label rename]]
                          (let [lib' (rename lib)]
                            (ts/resolve-sets (cfo/get-active-token-sets status lib))
                            {:label label
                             :tokens (cfo/get-tokens-in-active-sets status lib')
                             :tokenscript (resolved-values (ts/resolve-sets (cfo/get-active-token-sets status lib')))}))
                        cases)]
      (->> (rx/from results)
           (rx/mapcat (fn [{:keys [tokens] :as result}]
                        (rx/map #(assoc result :style-dictionary (resolved-values %))
                                (sd/resolve-tokens tokens))))
           (rx/reduce conj [])
           (rx/subs!
            (fn [results]
              (doseq [{:keys [label tokenscript style-dictionary]} results]
                (t/is (= style-dictionary tokenscript) (str "renaming " label)))
              (let [[updated kept _ _ _ broken] (mapv :tokenscript results)]
                (t/is (= {"size" 4 "space" 8 "double" 16 "radius" 9}
                         (select-keys updated ["size" "space" "double" "radius"])))
                (t/is (= {"size" 4 "space" 8 "double" 8 "radius" 5}
                         (select-keys kept ["size" "space" "double" "radius"])))
                (t/is (= [:error.style-dictionary/missing-reference] (get broken "accent"))))
              (t/is (= 8 (count results)))
              (done))
            (fn [cause]
              (t/is (nil? cause))
              (done)))))))

(t/deftest text-values-resolve-as-with-style-dictionary
  (t/async
    done
    (let [tokens (tokens-map {:name "weight" :value "700" :type :font-weight}
                             {:name "weight.ref" :value "{weight}" :type :font-weight}
                             {:name "family" :value ["Work Sans" "sans-serif"] :type :font-family}
                             {:name "typo" :type :typography
                              :value {:font-family "Work Sans, sans-serif" :font-weight "400" :font-size "16"}}
                             {:name "typo.ref" :type :typography
                              :value {:font-family "{family}" :font-weight "{weight}"}})
          tokenscript (resolved-values (ts/resolve-tokens tokens))]
      (t/is (= "700" (get tokenscript "weight")) "font weights are strings")
      (t/is (= ["Work Sans" "sans-serif"] (get-in tokenscript ["typo" :font-family]))
            "a string of families is split at the commas, not at the spaces")
      (->> (sd/resolve-tokens tokens)
           (rx/map resolved-values)
           (rx/subs!
            (fn [style-dictionary]
              (doseq [token-name (keys tokens)]
                (t/is (= (get style-dictionary token-name) (get tokenscript token-name)) token-name))
              (done))
            (fn [cause]
              (t/is (nil? cause))
              (done)))))))

(t/deftest rem-values-take-the-base-font-size
  (t/async
    done
    (let [flags  cf/flags
          tokens (tokens-map {:name "size" :type :font-size :value "1.5rem"})]
      (set! cf/flags (conj flags :tokenscript))
      (->> (rx/zip (dwta/resolve-sets [[(cthi/id :core-set) tokens]] 16)
                   (dwta/resolve-sets [[(cthi/id :core-set) tokens]] 20))
           (rx/subs! (fn [[default base-20]]
                       (set! cf/flags flags)
                       (t/is (= 24 (get-in default ["size" :resolved-value])) "1rem = 16px by default")
                       (t/is (= 30 (get-in base-20 ["size" :resolved-value])) "1rem = the base font size")
                       (done)))))))

(t/deftest readers-resolve-with-tokenscript-and-the-rem-base
  (t/async
    done
    (let [tokens (tokens-map {:name "size" :type :font-size :value "1.5rem"}
                             {:name "broken" :type :font-size :value "{missing} * 2"})]
      (-> (ctr/resolve-for-reader tokens {:tokenscript? true :base-font-size "20"})
          (.then (fn [resolved]
                   (t/is (= 30 (get-in resolved ["size" :resolved-value])) "1rem = the file's base font size")
                   (t/is (not (contains? resolved "broken")) "a token that doesn't resolve is left out")
                   (done)))))))

(def ^:private motion-tokens
  [{:name "fast" :value "200ms" :type :duration}
   {:name "slow" :value "1.5s" :type :duration}
   {:name "plain" :value "80" :type :duration}
   {:name "alias" :value "{fast}" :type :duration}
   {:name "length" :value "20px" :type :duration}
   {:name "curve" :value "0.34, 1.56, 0.64, 1" :type :cubic-bezier}
   {:name "back" :value "0.4, -0.5, 0.2, 1" :type :cubic-bezier}
   {:name "curve-alias" :value "{curve}" :type :cubic-bezier}
   {:name "short" :value "0.4, 0, 0.2" :type :cubic-bezier}
   {:name "outside" :value "1.4, 0, 0.2, 1" :type :cubic-bezier}])

(defn- check-motion-tokens
  [resolved]
  (let [value #(get-in resolved [% :resolved-value])]
    (t/is (= 200 (value "fast")))
    (t/is (= 1500 (value "slow")))
    (t/is (= 80 (value "plain")))
    (t/is (= 200 (value "alias")))
    (t/is (= [0.34 1.56 0.64 1] (value "curve")))
    (t/is (= [0.4 -0.5 0.2 1] (value "back")))
    (t/is (= [0.34 1.56 0.64 1] (value "curve-alias")))
    (doseq [name ["length" "short" "outside"]]
      (t/is (nil? (value name)))
      (t/is (= :error.style-dictionary/invalid-token-value (get-in resolved [name :errors 0 :error/code])) name))))

(t/deftest resolve-motion-tokens-test
  (check-motion-tokens (ts/resolve-tokens (apply tokens-map motion-tokens))))

(t/deftest resolve-motion-tokens-style-dictionary-test
  (t/async done
    (->> (sd/resolve-tokens (apply tokens-map motion-tokens))
         (rx/subs! check-motion-tokens
                   (fn [cause]
                     (t/is (nil? cause))
                     (done))
                   done))))
