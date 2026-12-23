;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.plugins.shape-export-test
  (:require
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as cths]
   [app.main.data.exports.wasm :as wasm.exports]
   [app.main.store :as st]
   [app.plugins.api :as api]
   [app.plugins.shape :as shape]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [potok.v2.core :as ptk]))

(def ^:private plugin-id "00000000-0000-0000-0000-000000000000")

(t/use-fixtures :each
  {:before (fn []
             (thw/setup-wasm-mocks!)
             (wasm.api/reset-page-export-ready))
   :after  (fn []
             (wasm.api/reset-page-export-ready)
             (thw/teardown-wasm-mocks!))})

(defn- png-bytes
  []
  (js/Uint8Array. #js [0x89 0x50 0x4e 0x47 0x0d 0x0a 0x1a 0x0a]))

(defn- setup
  []
  (let [file    (-> (cthf/sample-file :file1 :page-label :page1)
                    (cths/add-sample-shape :rect1 :type :rect)
                    (cthf/add-sample-page :page2)
                    (cthf/switch-to-page :page2)
                    (cths/add-sample-shape :rect2 :type :rect)
                    (cthf/switch-to-page :page1))
        store   (ths/setup-store file)
        _       (set! st/state store)
        _       (set! st/stream (ptk/input-stream store))
        _       (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
        context (api/create-context plugin-id)
        page1   (cthf/current-page-id file)]
    {:file file
     :store store
     :context context
     :page1 page1
     :rect1 (thi/id :rect1)
     :rect2 (thi/id :rect2)}))

(defn- shape-on
  [file-id page-id shape-id]
  (shape/shape-proxy plugin-id file-id page-id shape-id))

(t/deftest ^:async export-rejects-a-shape-on-a-page-that-is-not-open
  (let [{:keys [file rect2]} (setup)
        proxy (shape-on (:id file) (thi/id :page2) rect2)
        error (atom nil)]
    (await (-> (.export proxy #js {:type "png"})
               (.then (fn [_] (reset! error :resolved))
                      (fn [cause] (reset! error cause)))))
    (t/is (instance? js/Error @error))
    (t/is (re-find #"page must be open" (.-message ^js @error)))))

(t/deftest ^:async export-waits-until-the-open-page-can-be-exported
  (let [{:keys [file page1 rect1]} (setup)
        proxy (shape-on (:id file) page1 rect1)
        result (atom nil)]
    (await
     (mock/with-mocks*
       {wasm.exports/export-bytes (mock/stub (fn [_] (png-bytes)))}
       (let [pending (.export proxy #js {:type "png"})]
         (t/is (nil? @result))
         (wasm.api/mark-page-export-ready page1)
         (let [bytes (await pending)]
           (reset! result bytes)))))
    (t/is (instance? js/Uint8Array @result))
    (t/is (= 0x89 (aget ^js @result 0)))
    (t/is (= 0x50 (aget ^js @result 1)))))

(t/deftest ^:async export-rejects-empty-bytes
  (let [{:keys [file page1 rect1]} (setup)
        proxy (shape-on (:id file) page1 rect1)
        error (atom nil)]
    (wasm.api/mark-page-export-ready page1)
    (await
     (mock/with-mocks*
       {wasm.exports/export-bytes (mock/stub (fn [_] (js/Uint8Array. 0)))}
       (await (-> (.export proxy #js {:type "png"})
                  (.then (fn [_] (reset! error :resolved))
                         (fn [cause] (reset! error cause)))))))
    (t/is (instance? js/Error @error))
    (t/is (re-find #"empty or invalid" (.-message ^js @error)))))

(t/deftest ^:async export-rejects-nil-bytes
  (let [{:keys [file page1 rect1]} (setup)
        proxy (shape-on (:id file) page1 rect1)
        error (atom nil)]
    (wasm.api/mark-page-export-ready page1)
    (await
     (mock/with-mocks*
       {wasm.exports/export-bytes (mock/stub (fn [_] nil))}
       (await (-> (.export proxy #js {:type "png"})
                  (.then (fn [_] (reset! error :resolved))
                         (fn [cause] (reset! error cause)))))))
    (t/is (instance? js/Error @error))
    (t/is (re-find #"empty or invalid" (.-message ^js @error)))))
