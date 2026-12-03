;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.util.simple-math
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [cljs.spec.alpha :as s]
   [cuerdas.core :as str]
   [instaparse.core :as insta]))

(def parser
  (insta/parser
   ;; Note that there is ambiguity, so we don't allow relative substraction,
   ;; a leading '-' is always a negation.
   "opt-expr = '' | rel-expr | expr
     rel-expr = ('+'|'*'|'/') <spaces> factor
     expr = term (<spaces> ('+'|'-') <spaces> term)*
     term = factor (<spaces> ('*'|'/') <spaces> factor)*
     factor = number | neg | ('(' <spaces> expr <spaces> ')')
     neg = <'-'> <spaces> factor
     number = #'[0-9]*[.,]?[0-9]+%?'
     spaces = ' '*"))

(defn interpret
  [tree init-value]
  (let [token (first tree)
        args  (rest tree)]
    (case token
      :opt-expr
      (if (empty? args) nil (interpret (first args) init-value))

      :rel-expr
      (let [operator     (first args)
            second-value (interpret (second args) init-value)]
        (case operator
          "+" (+ init-value second-value)
          "*" (* init-value second-value)
          "/" (/ init-value second-value)))

      :neg
      (- (interpret (first args) init-value))

      :expr
      (let [value (interpret (first args) init-value)]
        (loop [value     value
               rest-expr (rest args)]
          (if (empty? rest-expr)
            value
            (let [operator     (first rest-expr)
                  second-value (interpret (second rest-expr) init-value)
                  rest-expr    (-> rest-expr rest rest)]
              (case operator
                "+" (recur (+ value second-value) rest-expr)
                "-" (recur (- value second-value) rest-expr))))))

      :term
      (let [value (interpret (first args) init-value)]
        (loop [value     value
               rest-expr (rest args)]
          (if (empty? rest-expr)
            value
            (let [operator     (first rest-expr)
                  second-value (interpret (second rest-expr) init-value)
                  rest-expr    (-> rest-expr rest rest)]
              (case operator
                "*" (recur (* value second-value) rest-expr)
                "/" (recur (/ value second-value) rest-expr))))))

      :factor
      (if (= (first args) "(")
        (interpret (second args) init-value)
        (interpret (first args) init-value))

      :number
      (let [value-str (str/replace (first args) "," ".")]
        (if-not (str/ends-with? value-str "%")
          (d/parse-double value-str)
          (-> value-str
              (str/replace "%" "")
              (d/parse-double)
              (/ 100)
              (* init-value))))

      (ex/raise :type :validation
                :hint (str "Unknown token" token args)))))

(defn- half-width-char
  "ASCII form of `c` when a Japanese or Chinese input method types it as a
  full-width character: digits, signs, the ideographic space, 。 for the
  decimal point and ー or − for minus."
  [c]
  (let [code (.charCodeAt c 0)]
    (cond
      (<= 0xFF01 code 0xFF5E) (js/String.fromCharCode (- code 0xFEE0))
      (= 0x3000 code)         " "
      (= "。" c)              "."
      (or (= "ー" c) (= "−" c)) "-"
      :else                   c)))

(defn half-width
  "`text` with the full-width characters of a CJK input method in ASCII, so
  a number typed in full width reads as one."
  [text]
  (str/replace text #"[\uFF01-\uFF5E\u3000。ー−]" half-width-char))

(defn expr-eval
  "Value of the expression `expr`, relative to `init-value` when it starts
  with an operator; nil when it is not a valid expression. Full-width
  characters count as their ASCII forms, and a trailing decimal point is
  ignored."
  [expr init-value]
  (s/assert string? expr)
  (let [expr       (-> expr half-width (str/strip-suffix "."))
        result     (parser expr)
        init-value (or init-value 0)]
    (s/assert number? init-value)
    (if-not (insta/failure? result)
      (try
        (let [value (interpret result init-value)]
          ;; Check for division by zero (Infinity or -Infinity)
          (if (or (js/Number.isFinite value) (nil? value))
            value
            nil))
        (catch :default err
          (js/console.debug (str "Expression evaluation error: " (ex-message err))
                            (str "Expression: '" expr "'"))
          nil))
      (let [text (:text result)
            index (:index result)
            expecting (->> result
                           :reason
                           (map :expecting)
                           (filter some?))]
        (js/console.debug
         (str "Invalid value '" text "' at index " index
              ". Expected one of " expecting "."))
        nil))))

