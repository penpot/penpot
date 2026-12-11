;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.call-test
  "Unit tests for the `app.common.render-wasm.helpers/call` macro."
  (:require
   [app.common.render-wasm.helpers :as h]
   [cljs.test :as t :include-macros true]))

(defn- fake-module
  "Module whose `_fail` export throws like a WASM trap after moving the
  shadow stack pointer down 64 bytes, leaking the frame as a trap does."
  [error-code]
  (let [sp       (atom 1000)
        restored (atom [])]
    {:sp       sp
     :restored restored
     :module   #js {"stackSave"        (fn [] @sp)
                    "stackRestore"     (fn [v]
                                         (swap! restored conj v)
                                         (reset! sp v))
                    "_read_error_code" (fn [] error-code)
                    "_ok"              (fn [x] (* 2 x))
                    "_fail"            (fn []
                                         (swap! sp - 64)
                                         (throw (js/Error. "unreachable")))}}))

(t/deftest failed-call-restores-stack-pointer
  (let [{:keys [module sp restored]} (fake-module 0x02)]
    (dotimes [_ 3]
      (t/is (thrown? js/Error (h/call module "_fail"))))
    (t/is (= 1000 @sp))
    (t/is (= [1000 1000 1000] @restored))))

(t/deftest failed-call-keeps-error-classification
  (let [{:keys [module]} (fake-module 0x01)
        data             (try
                           (h/call module "_fail")
                           nil
                           (catch :default cause
                             (ex-data cause)))]
    (t/is (= :wasm-error (:type data)))
    (t/is (= :non-blocking (:code data)))
    (t/is (= "_fail" (:fn data)))))

(t/deftest successful-call-does-not-restore
  (let [{:keys [module restored]} (fake-module 0)]
    (t/is (= 42 (h/call module "_ok" 21)))
    (t/is (empty? @restored))))

(t/deftest module-without-stack-methods-still-reports-errors
  (let [module #js {"_read_error_code" (fn [] 0x02)
                    "_fail"            (fn [] (throw (js/Error. "unreachable")))}
        data   (try
                 (h/call module "_fail")
                 nil
                 (catch :default cause
                   (ex-data cause)))]
    (t/is (= :panic (:code data)))))

(defn- failure-data
  "Calls a failing export of `module` and returns the thrown ex-data."
  [module]
  (try
    (h/call module "_fail")
    nil
    (catch :default cause
      (ex-data cause))))

(defn- module-with-message
  "Module whose failed call left `message` at address 8 of its memory, or
  nothing when `message` is nil."
  [error-code message]
  #js {"_read_error_code"    (fn [] error-code)
       "_read_error_message" (fn [] (if message 8 0))
       "UTF8ToString"        (fn [ptr] (when (= 8 ptr) message))
       "_fail"               (fn [] (throw (js/Error. "unreachable")))})

(t/deftest failed-call-reports-panic-message
  (let [message "index out of bounds (src/shapes.rs:12:5)"
        data    (failure-data (module-with-message 0x02 message))]
    (t/is (= :panic (:code data)))
    (t/is (= message (:message data)))))

(t/deftest failed-call-reports-recoverable-error-message
  (let [message "[Recoverable] Text content not found"
        data    (failure-data (module-with-message 0x01 message))]
    (t/is (= :non-blocking (:code data)))
    (t/is (= message (:message data)))))

(t/deftest failed-call-without-message-has-no-message-key
  (let [data (failure-data (module-with-message 0x02 nil))]
    (t/is (= :panic (:code data)))
    (t/is (not (contains? data :message)))))

(t/deftest module-without-message-reader-still-reports-errors
  (let [data (failure-data #js {"_read_error_code" (fn [] 0x02)
                                "_fail"            (fn [] (throw (js/Error. "unreachable")))})]
    (t/is (= :panic (:code data)))
    (t/is (not (contains? data :message)))))
