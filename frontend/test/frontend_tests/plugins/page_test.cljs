;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.plugins.page-test
  (:require
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.tokens.correction :as dwtc]
   [app.main.store :as st]
   [app.plugins.api :as api]
   [app.plugins.page :as page]
   [app.plugins.register :as r]
   [app.plugins.shape :as shape]
   [app.plugins.utils :as u]
   [app.render-wasm.api :as wasm.api]
   [app.util.object :as obj]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as a]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (thw/setup-wasm-mocks!)
             (wasm.api/reset-page-export-ready))
   :after  (fn []
             (wasm.api/reset-page-export-ready)
             (thw/teardown-wasm-mocks!))})

(defn- setup
  "Creates a file with two pages (page1 as current) and a plugin context."
  []
  (let [file    (-> (cthf/sample-file :file1 :page-label :page1)
                    (cthf/add-sample-page :page2)
                    (cthf/switch-to-page :page1))
        store   (ths/setup-store file)
        _       (set! st/state store)
        _       (set! st/stream (ptk/input-stream store))
        _       (ptk/emit! store #(assoc-in % [:plugins :flags "00000000-0000-0000-0000-000000000000" :throw-validation-errors] true))
        context (api/create-context "00000000-0000-0000-0000-000000000000")]
    {:file file :store store :context context}))

(def ^:private plugin-id "00000000-0000-0000-0000-000000000000")

(defn- setup-with-board
  "Creates a file with a board on the current page and a plugin context."
  []
  (let [file    (-> (cthf/sample-file :file1 :page-label :page1)
                    (cths/add-sample-shape :board1 :type :frame))
        store   (ths/setup-store file)
        _       (set! st/state store)
        _       (set! st/stream (ptk/input-stream store))
        context (api/create-context plugin-id)]
    {:file file :store store :context context :board-id (thi/id :board1)}))

(t/deftest test-create-flow-starting-board-is-valid
  ;; Regression: the flow proxy returned by createFlow (and obtained later via
  ;; page.flows) must expose a valid board proxy for `startingBoard`, carrying
  ;; the plugin id rather than a corrupted handle. See issue #10203.
  (let [result          (setup-with-board)
        ^js context     (:context result)
        board-id        (:board-id result)
        ^js page        (.-currentPage context)
        ^js board       (.getShapeById page (str board-id))
        ^js flow        (.createFlow page "flow1" board)
        ^js sb          (.-startingBoard flow)]
    (t/is (shape/shape-proxy? sb))
    (t/is (= (str board-id) (.-id sb)))
    (t/is (= plugin-id (obj/get sb "$plugin")))

    ;; Re-fetching the flow through page.flows must yield the same valid board
    (let [^js flow2 (aget (.-flows page) 0)
          ^js sb2   (.-startingBoard flow2)]
      (t/is (shape/shape-proxy? sb2))
      (t/is (= (str board-id) (.-id sb2)))
      (t/is (= plugin-id (obj/get sb2 "$plugin"))))))

(defn- mock-tokens-ready
  [store page-id]
  (let [state @store]
    (ptk/emit! store (ptk/data-event ::dwtc/tokens-ready
                                     {:page-id page-id
                                      :opening (select-keys state [:current-file-id :workspace-load-id])
                                      :vern (get-in state [:files (:current-file-id state) :vern])}))))

(defn- mock-page-initialized
  "Simulates opening a page without routing: the page becomes current,
  tokens are ready, and the renderer can export it."
  [store page-id]
  (ptk/emit! store #(assoc % :current-page-id page-id))
  (ptk/emit! store (ptk/data-event ::dwpg/initialized page-id))
  (mock-tokens-ready store page-id)
  (wasm.api/mark-page-export-ready page-id))

(defn- mock-page-store-initialized
  "Simulates initialize-page* only: the page is current, WASM is not ready."
  [store page-id]
  (ptk/emit! store #(assoc % :current-page-id page-id))
  (ptk/emit! store (ptk/data-event ::dwpg/initialized page-id)))

(t/deftest test-open-page-returns-promise
  (let [^js context (:context (setup))
        ^js pages   (.. context -currentFile -pages)
        ^js page2   (aget pages 1)]
    (t/is (instance? js/Promise (.openPage context page2)))))

(t/deftest test-open-page-new-window-returns-promise
  (let [^js context (:context (setup))
        ^js pages   (.. context -currentFile -pages)
        ^js page2   (aget pages 1)]
    (t/is (instance? js/Promise (.openPage context page2 true)))))

(t/deftest test-open-page-invalid-arg-throws
  ;; With throwValidationErrors enabled an invalid argument surfaces as an
  ;; exception instead of being silently logged.
  (let [^js context (:context (setup))]
    (t/is (thrown? js/Error (.openPage context "not-a-page")))))

(t/deftest ^:async test-open-page-resolves-when-page-changes
  (let [result      (setup)
        store       (:store result)
        ^js context (:context result)
        ^js pages   (.. context -currentFile -pages)
        ^js page2   (aget pages 1)
        page2-id    (obj/get page2 "$id")
        ready       (.openPage context page2)
        resolved?   (atom false)]
    (.then ready #(reset! resolved? true))
    (mock-page-initialized store page2-id)
    (await (a/wait-for #(deref resolved?) "openPage resolves after page and token readiness"))
    (t/is (= (:current-page-id @store) page2-id))))

(t/deftest test-open-page-waits-until-wasm-export-ready
  (t/async done
    (let [result      (setup)
          store       (:store result)
          ^js context (:context result)
          ^js pages   (.. context -currentFile -pages)
          ^js page2   (aget pages 1)
          page2-id    (obj/get page2 "$id")
          resolved?   (atom false)]
      (-> (.openPage context page2)
          (.then (fn [_] (reset! resolved? true))))
      (mock-page-store-initialized store page2-id)
      (mock-tokens-ready store page2-id)
      (js/setTimeout
       (fn []
         (t/is (not @resolved?))
         (wasm.api/mark-page-export-ready page2-id)
         (js/setTimeout
          (fn []
            (t/is @resolved?)
            (done))
          0))
       0))))

(t/deftest test-page-open-page-waits-until-wasm-export-ready
  (t/async done
    (let [result      (setup)
          store       (:store result)
          ^js context (:context result)
          ^js pages   (.. context -currentFile -pages)
          ^js page2   (aget pages 1)
          page2-id    (obj/get page2 "$id")
          resolved?   (atom false)]
      (-> (.openPage page2)
          (.then (fn [_] (reset! resolved? true))))
      (mock-page-store-initialized store page2-id)
      (mock-tokens-ready store page2-id)
      (js/setTimeout
       (fn []
         (t/is (not @resolved?))
         (wasm.api/mark-page-export-ready page2-id)
         (js/setTimeout
          (fn []
            (t/is @resolved?)
            (done))
          0))
       0))))

(t/deftest test-flows-returns-empty-array-when-no-flows
  ;; page.flows must always return an array, even when the page has no flows
  (let [^js context (:context (setup))
        ^js pages   (.. context -currentFile -pages)
        ^js page1   (aget pages 0)
        ^js flows   (.-flows page1)]
    (t/is (array? flows))
    (t/is (= 0 (.-length flows)))))

(t/deftest ^:async recovered-flow-proxy-updates-and-removes-only-its-map-key
  (let [file       (-> (cthf/sample-file :file1 :page-label :page1)
                       (cths/add-sample-shape :board1 :type :frame))
        page-id    (cthf/current-page-id file)
        board-id   (thi/id :board1)
        flow-a     (uuid/next)
        flow-b     (uuid/next)
        file       (update-in file [:data :pages-index page-id]
                              #(ctp/recover-page-flows
                                (assoc % :flows
                                       {flow-a {:id flow-b :name "Recovered" :starting-frame board-id}
                                        flow-b {:id flow-b :name "Other" :starting-frame board-id}})))
        store      (ths/setup-store file)
        _          (set! st/state store)
        _          (set! st/stream (ptk/input-stream store))
        ^js ctx    (api/create-context plugin-id)
        ^js page   (.-currentPage ctx)
        flows      (array-seq (.-flows page))
        ^js target (first (filter #(= "Recovered" (.-name ^js %)) flows))
        ^js other  (first (filter #(= "Other" (.-name ^js %)) flows))]
    (t/is (= 2 (count flows)))
    (t/is (some? target))
    (t/is (some? other))
    (t/is (= (str board-id) (.. target -startingBoard -id)))
    (set! (.-name target) "Renamed")
    (await (a/wait-for #(= "Renamed" (.-name target)) "recovered flow rename"))
    (t/is (= "Other" (.-name other)))
    (.remove target)
    (await (a/wait-for #(= 1 (.-length (.-flows page))) "recovered flow removal"))
    (t/is (= "Other" (.-name other)))
    (t/is (= "Other" (.-name ^js (aget (.-flows page) 0))))))

(t/deftest test-open-page-does-not-resolve-for-wrong-page
  ;; Promise should not resolve when a different page is initialized
  (t/async done
    (let [result                  (setup)
          store                   (:store result)
          ^js context             (:context result)
          ^js pages               (.. context -currentFile -pages)
          ^js page1               (aget pages 0)
          ^js page2               (aget pages 1)
          page1-id                (obj/get page1 "$id")
          page2-id                (obj/get page2 "$id")
          resolved?               (atom false)]

      (-> (.openPage context page2)
          (.then (fn [_] (reset! resolved? true))))

      ;; Initialize page1 (wrong page) — promise should not resolve
      (mock-page-initialized store page1-id)

      ;; Give microtasks a chance to run, then verify promise is still pending
      (js/setTimeout
       (fn []
         (t/is (not @resolved?))
         ;; Now initialize the correct page and confirm it resolves
         (-> (.openPage context page2)
             (.then (fn [_]
                      (t/is (= (:current-page-id @store) page2-id))
                      (done))))
         (mock-page-initialized store page2-id))
       0))))

;; ---------------------------------------------------------------------------
;; Permission checks (T9-F-03)
;; ---------------------------------------------------------------------------

(t/deftest flow-name-setter-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        flow-id   (uuid/next)
        errors    (atom [])]
    (with-redefs [r/check-permission (constantly false)
                  u/not-valid        (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  st/emit!           mock/noop]
      (let [proxy (page/flow-proxy plugin-id file-id page-id flow-id)]
        (set! (.-name proxy) "new-name")
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :name "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest flow-starting-board-setter-checks-permission
  ;; The board must be a valid flow starting frame, otherwise the setter
  ;; rejects the value before it ever checks the permission.
  (let [result   (setup-with-board)
        file-id  (:id (:file result))
        page-id  (cthf/current-page-id (:file result))
        board-id (:board-id result)
        flow-id  (uuid/next)
        errors   (atom [])]
    (with-redefs [r/check-permission (constantly false)
                  u/not-valid        (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  st/emit!           mock/noop]
      (let [proxy (page/flow-proxy plugin-id file-id page-id flow-id)
            board (shape/shape-proxy plugin-id file-id page-id board-id)]
        (set! (.-startingBoard proxy) board)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :startingBoard "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest flow-remove-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        flow-id   (uuid/next)
        errors    (atom [])]
    (with-redefs [r/check-permission (constantly false)
                  u/not-valid        (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  st/emit!           mock/noop]
      (let [proxy (page/flow-proxy plugin-id file-id page-id flow-id)]
        (.remove proxy)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :remove "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest create-flow-checks-permission
  ;; The frame must be a valid flow starting frame, otherwise createFlow
  ;; rejects the argument before it ever checks the permission.
  (let [result   (setup-with-board)
        file-id  (:id (:file result))
        page-id  (cthf/current-page-id (:file result))
        board-id (:board-id result)
        errors   (atom [])]
    (with-redefs [r/check-permission (constantly false)
                  u/not-valid        (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  st/emit!           mock/noop]
      (let [proxy (page/page-proxy plugin-id file-id page-id)
            frame (shape/shape-proxy plugin-id file-id page-id board-id)]
        (.createFlow proxy "flow-name" frame)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :createFlow "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest remove-flow-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        flow-id   (uuid/next)
        errors    (atom [])]
    (with-redefs [r/check-permission (constantly false)
                  u/not-valid        (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  st/emit!           mock/noop
                  page/flow-proxy?   (constantly true)]
      (let [proxy (page/page-proxy plugin-id file-id page-id)]
        (.removeFlow proxy (page/flow-proxy plugin-id file-id page-id flow-id))
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :removeFlow "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))
