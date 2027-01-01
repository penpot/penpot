;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.ds-controls-numeric-input-test
  (:require
   ["react-dom" :as rd]
   [app.common.data :as d]
   [app.main.ui.ds.controls.numeric-input :refer [next-focus-index numeric-input* parse-value token-shortcut]]
   [app.main.ui.formats :as fmt]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.transfer-dialog :as fixture]
   [rumext.v2 :as mf]))

;; ── format-number / parse-double roundtrip ──
;; These tests guard against the contamination chain that caused issue #10638:
;;   format-number returns string → last-value* contaminated → mth/finite? on
;;   CLJS accepts strings via js/isFinite → backend Malli rejects → 500.

(t/deftest test-format-number-returns-string
  (t/testing "format-number returns a string, not a number"
    (let [result (fmt/format-number 16)]
      (t/is (string? result))
      (t/is (not (number? result))))))

(t/deftest test-parse-double-roundtrip
  (t/testing "parse-double of a formatted number returns a number"
    (let [formatted (fmt/format-number 16)
          reparsed  (d/parse-double formatted)]
      (t/is (number? reparsed))
      (t/is (= 16 reparsed))))

  (t/testing "parse-double of empty string returns nil"
    (t/is (nil? (d/parse-double ""))))

  (t/testing "parse-double of nil returns nil"
    (t/is (nil? (d/parse-double nil))))

  (t/testing "parse-double of non-numeric string returns nil"
    (t/is (nil? (d/parse-double "abc"))))

  (t/testing "parse-double is idempotent for numbers"
    (let [result (d/parse-double (d/parse-double (fmt/format-number 42)))]
      (t/is (number? result))
      (t/is (= 42 result)))))

;; Regression pins for https://github.com/penpot/penpot/issues/10638:
;; parse-value is the only source of committed values, and it must yield
;; numbers or nil — never strings. last-value* holds its numeric output.

(t/deftest test-parse-value-returns-numbers-or-nil
  (t/testing "plain numbers parse"
    (t/is (= 33 (parse-value "33" nil nil nil false)))
    (t/is (= 33.5 (parse-value "33.5" nil nil nil false))))

  (t/testing "decimal comma is accepted"
    (t/is (= 33.5 (parse-value "33,5" nil nil nil false))))

  (t/testing "invalid text yields nil, not a fallback string"
    (t/is (nil? (parse-value "abc" 33 nil nil false)))
    (t/is (nil? (parse-value "abc" 33 nil nil true))))

  (t/testing "unit suffixes are rejected"
    (t/is (nil? (parse-value "33px" 10 nil nil false))))

  (t/testing "empty input yields nil"
    (t/is (nil? (parse-value "" 33 nil nil false)))
    (t/is (nil? (parse-value nil nil nil nil true))))

  (t/testing "expressions evaluate at full precision"
    (t/is (= (/ 10 3) (parse-value "10/3" nil nil nil false))))

  (t/testing "relative expressions use the last committed NUMBER as base"
    (t/is (= 25 (parse-value "+5" 20 nil nil false)))
    (t/is (= 40 (parse-value "*2" 20 nil nil false)))
    (t/is (= 10 (parse-value "50%" 20 nil nil false))))

  (t/testing "relative expressions with no committed value fall back to 0"
    (t/is (= 5 (parse-value "+5" nil nil nil false))))

  (t/testing "whitespace-only input yields nil"
    (t/is (nil? (parse-value "   " 33 nil nil false))))

  (t/testing "division by zero yields nil, not Infinity"
    (t/is (nil? (parse-value "1/0" 5 nil nil false))))

  (t/testing "leading/trailing dot forms parse"
    (t/is (= 0.5 (parse-value ".5" nil nil nil false)))
    (t/is (= 33 (parse-value "33." nil nil nil false))))

  (t/testing "huge values clamp to the safe-int range"
    (t/is (= 1073741823.5 (parse-value "99999999999999999999" nil nil nil false))))

  (t/testing "min/max clamping produces numbers"
    (t/is (= 0 (parse-value "-5" nil 0 nil false)))
    (t/is (= 100 (parse-value "500" nil 0 100 false)))))

(t/deftest test-parse-value-wraps-cyclic-values
  (t/testing "values out of range wrap around instead of being clamped"
    (t/is (= 0 (parse-value "360" 0 nil nil false :wrap 360)))
    (t/is (= 40 (parse-value "400" 0 nil nil false :wrap 360)))
    (t/is (= 0 (parse-value "720" 0 nil nil false :wrap 360)))
    (t/is (= 320 (parse-value "-400" 0 nil nil false :wrap 360)))
    (t/is (= 315 (parse-value "-45" 0 nil nil false :wrap 360))))

  (t/testing "values in range are kept"
    (t/is (= 0 (parse-value "0" 90 nil nil false :wrap 360)))
    (t/is (= 359.5 (parse-value "359.5" 0 nil nil false :wrap 360))))

  (t/testing "relative expressions wrap their result"
    (t/is (= 10 (parse-value "+20" 350 nil nil false :wrap 360))))

  (t/testing "invalid and empty values stay nil"
    (t/is (nil? (parse-value "abc" 90 nil nil false :wrap 360)))
    (t/is (nil? (parse-value "" 90 nil nil false :wrap 360)))))

(def ^:private sample-options
  [{:id "a" :type :item :name "Alpha"}
   {:id "b" :type :group :name "Group"}
   {:id "c" :type :item :name "Charlie"}
   {:id "d" :type :separator :name "---"}
   {:id "e" :type :item :name "Echo"}])

(t/deftest test-token-shortcut
  (t/testing "opens the token dropdown on { when tokens are enabled"
    (t/is (= :open (token-shortcut #js {:key "{"} false))))

  (t/testing "applies the token on } when tokens are enabled"
    (t/is (= :apply (token-shortcut #js {:key "}"} false))))

  (t/testing "ignores other keys"
    (t/is (nil? (token-shortcut #js {:key "a"} false))))

  (t/testing "is inert when tokens are disabled for the input"
    (t/is (nil? (token-shortcut #js {:key "{"} true)))
    (t/is (nil? (token-shortcut #js {:key "}"} true)))))

(t/deftest test-next-focus-index
  (t/testing "returns index of next focusable item going down"
    (t/is (= 2 (next-focus-index sample-options "a" :down))))

  (t/testing "returns index of next focusable item going up"
    (t/is (= 0 (next-focus-index sample-options "c" :up))))

  (t/testing "wraps around going down"
    (t/is (= 0 (next-focus-index sample-options "e" :down))))

  (t/testing "wraps around going up"
    (t/is (= 4 (next-focus-index sample-options "a" :up))))

  (t/testing "works when options is a delay"
    (let [delayed-options (delay sample-options)]
      (t/is (= 2 (next-focus-index delayed-options "a" :down)))))

  (t/testing "works with nil focused-id (no current selection)"
    (t/is (= 0 (next-focus-index sample-options nil :down)))))

(defn- next-immediate
  "Resolves after the tasks React's scheduler queued with `setImmediate`
  so far have run."
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- ^:async get-opacity-pill-text
  "The text of the pill of an opacity field at 50% with `token` applied."
  [token]
  (let [text (atom nil)]
    (await
     (fixture/with-dom
       {}
       (^:async fn [{:keys [document app container ^js root]}]
         (await
          (mock/with-mocks*
            {dom/get-root (fn [] app)
             dom/get-body (fn [] (.-body document))
             dom/create-element (fn
                                  ([tag] (.createElement document tag))
                                  ([ns tag] (.createElementNS document ns tag))
                                  ([doc ns tag] (.createElementNS doc ns tag)))
             i18n/tr (fn ([key] key) ([key & _] key))}
            (rd/flushSync
             #(.render root (mf/element numeric-input*
                                        #js {:name :opacity
                                             :property "Opacity"
                                             :value 50
                                             :appliedTokenName (:name token)
                                             :tokens {:opacity [token]}})))
            (reset! text (some (fn [button]
                                 (not-empty (.-textContent button)))
                               (array-seq (.querySelectorAll container "button"))))
            (rd/flushSync #(.unmount root))
            (await (next-immediate)))))))
    @text))

(t/deftest ^:async opacity-pill-shows-a-valid-token-as-a-percentage
  (t/is (= "40" (await (get-opacity-pill-text {:id (random-uuid)
                                               :name "fade"
                                               :type :opacity
                                               :value "40%"
                                               :resolved-value 0.4})))))

(t/deftest ^:async opacity-pill-shows-the-layer-opacity-when-the-token-is-broken
  (t/is (= "50" (await (get-opacity-pill-text {:id (random-uuid)
                                               :name "fade"
                                               :type :opacity
                                               :value "1 / 0"
                                               :errors [{:error/code :error.token/invalid}]})))))
