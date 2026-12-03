;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.plugins.shape-bugfixes-test
  (:require
   [app.common.data :as d]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.component :as ctk]
   [app.common.uuid :as uuid]
   [app.main.data.exports.wasm :as wasm-exports]
   [app.main.data.jobs :as jobs]
   [app.main.data.persistence :as persistence]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.interactions :as dwi]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.texts :as dwt]
   [app.main.data.workspace.tokens.application :as dwta]
   [app.main.data.workspace.variants :as dwv]
   [app.main.features :as features]
   [app.main.repo :as repo]
   [app.main.store :as st]
   [app.plugins.api :as api]
   [app.plugins.flex :as flex]
   [app.plugins.grid :as grid]
   [app.plugins.public-utils :as public-utils]
   [app.plugins.register :as r]
   [app.plugins.shape :as shape]
   [app.plugins.utils :as u]
   [app.util.http :as http]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [potok.v2.core :as ptk]))

(def ^:private plugin-id "00000000-0000-0000-0000-000000000000")

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- child-shapes
  "Ordered child shape ids of `board`, read back from the live store
   (the observable result of a z-order operation)."
  [store ^js context ^js board]
  (let [file-id  (aget (. context -currentFile) "$id")
        page-id  (aget (. context -currentPage) "$id")
        board-id (aget board "$id")]
    (get-in @store [:files file-id :data :pages-index page-id
                    :objects board-id :shapes])))

(defn- page-guides
  "The guides map of the current page, read back from the live store."
  [store ^js context]
  (let [file-id (aget (. context -currentFile) "$id")
        page-id (aget (. context -currentPage) "$id")]
    (get-in @store [:files file-id :data :pages-index page-id :guides])))

;; ---------------------------------------------------------------------------
;; Tests
;; ---------------------------------------------------------------------------

(t/deftest trigger-setter-updates-the-interaction-event-type
  ;; Regression: the `trigger` setter must update the interaction of the
  ;; located shape. Asserting on the observable interaction (read back through
  ;; the proxy from the live store) covers that without coupling to which
  ;; internal action gets emitted.
  (thw/with-wasm-mocks*
    (fn []
      (let [store       (ths/setup-store (cthf/sample-file :file1 :page-label :page1))
            ^js context (api/create-context plugin-id)
            _           (set! st/state store)
            ^js board   (.createBoard context)]
        (.addInteraction board "click" #js {:type "open-url" :url "https://example.com"})
        (let [^js interaction (aget (.-interactions board) 0)]
          (t/is (= "click" (.-trigger interaction))
                "the interaction starts with the click trigger")
          (set! (.-trigger interaction) "mouse-over")
          (t/is (= "mouse-over" (.-trigger interaction))
                "the trigger setter updates the interaction event-type"))))))

(t/deftest center-shapes-empty-input-returns-nil
  (t/is (nil? (public-utils/centerShapes #js []))))

(t/deftest background-blur-reads-background-blur-key
  (let [file-id  (uuid/next)
        page-id  (uuid/next)
        shape-id (uuid/next)
        blur-id  (uuid/next)
        proxy    (shape/shape-proxy plugin-id file-id page-id shape-id)]
    (with-redefs [u/proxy->shape (constantly {:background-blur {:id blur-id
                                                                :value 12
                                                                :hidden false}})]
      (let [blur (.-backgroundBlur proxy)]
        (t/is (= (str blur-id) (aget blur "id")))
        (t/is (= 12 (aget blur "value")))))))

(t/deftest flatten-returns-proxies-for-converted-shapes
  ;; `convert-selected-to-path` runs the WASM boolean/path pipeline, so this
  ;; test stays at the proxy boundary: it verifies `flatten` forwards the
  ;; selected ids to the conversion and wraps the result back into proxies.
  (let [file-id  (uuid/next)
        page-id  (uuid/next)
        shape-id (uuid/next)
        input    (shape/shape-proxy plugin-id file-id page-id shape-id)
        emitted  (atom nil)
        context  (api/create-context plugin-id)]
    (set! st/state (atom {:current-file-id file-id
                          :current-page-id page-id
                          :permissions {:can-edit true}}))
    (with-redefs [dw/convert-selected-to-path
                  (mock/stub (fn [ids]
                               (reset! emitted ids)
                               :convert-selected-to-path))
                  st/emit! mock/noop
                  shape/shape-proxy
                  (mock/stub (fn [_plugin file page id]
                               #js {"$file" file "$page" page "$id" id}))]
      (let [result (.flatten context #js [input])]
        (t/is (= #{shape-id} @emitted))
        (t/is (array? result))
        (t/is (= shape-id (aget result 0 "$id")))
        (t/is (= file-id (aget result 0 "$file")))
        (t/is (= page-id (aget result 0 "$page")))))))

(t/deftest z-order-methods-reorder-the-shape-within-its-parent
  ;; Asserts the observable child order in the parent after each z-order
  ;; method, instead of merely checking which location keyword was emitted.
  ;; The assertions are independent of the parent's `:shapes` ordering
  ;; convention: a reorder is verified by relative movement and extremes.
  (thw/with-wasm-mocks*
    (fn []
      (let [store       (ths/setup-store (cthf/sample-file :file1 :page-label :page1))
            ^js context (api/create-context plugin-id)
            _           (set! st/state store)
            ^js board   (.createBoard context)
            children    (mapv (fn [_] (.createRectangle context)) (range 4))
            ids         (mapv #(aget % "$id") children)
            order       #(child-shapes store context board)]
        (doseq [^js c children] (.appendChild board c))

        ;; Operate on a shape that is currently interior (so both a forward
        ;; and a backward step are observable).
        (let [mid-id  (nth (order) 1)
              ^js mid (nth children (d/index-of ids mid-id))]

          (t/testing "bringForward and sendBackward move in opposite directions"
            (let [i0 (d/index-of (order) mid-id)
                  _  (.bringForward mid)
                  i1 (d/index-of (order) mid-id)
                  _  (.sendBackward mid)
                  i2 (d/index-of (order) mid-id)]
              (t/is (not= i0 i1) "bringForward changes the order")
              (t/is (not= i1 i2) "sendBackward changes the order")
              (t/is (= (pos? (- i1 i0)) (neg? (- i2 i1)))
                    "the two steps move the shape in opposite directions")))

          (t/testing "bringToFront and sendToBack move to opposite extremes"
            (let [n  (count (order))
                  _  (.bringToFront mid)
                  p1 (d/index-of (order) mid-id)
                  _  (.sendToBack mid)
                  p2 (d/index-of (order) mid-id)]
              (t/is (contains? #{0 (dec n)} p1) "bringToFront moves to an extreme")
              (t/is (contains? #{0 (dec n)} p2) "sendToBack moves to an extreme")
              (t/is (not= p1 p2) "front and back are opposite extremes"))))))))

(t/deftest is-variant-container-predicate-returns-boolean
  (t/is (false? (ctk/is-variant-container? {})))
  (t/is (true? (ctk/is-variant-container? {:is-variant-container true}))))

(t/deftest combine-as-variants-uses-the-passed-component-ids
  ;; `combine-as-variants` needs real main components and the variant pipeline,
  ;; so this stays at the proxy boundary and verifies the component ids that
  ;; the head proxy collects from its argument before delegating.
  (let [file-id   (uuid/next)
        page-id   (uuid/next)
        head-id   (uuid/next)
        other-id  (uuid/next)
        third-id  (uuid/next)
        proxy     (shape/shape-proxy plugin-id file-id page-id head-id)
        captured  (atom nil)]
    (with-redefs [u/locate-shape (fn [_file _page id] {:id id :component-id id})
                  u/locate-library-component (constantly {:id (uuid/next)})
                  ctk/is-variant? (constantly false)
                  dwv/valid-components-for-variants? (constantly true)
                  dwv/combine-as-variants
                  (fn [ids opts]
                    (reset! captured {:ids ids :opts opts})
                    ;; return value flows through `se/add-event` (which
                    ;; calls `with-meta`), so it must support metadata
                    {:event :combine-as-variants})
                  st/emit! mock/noop
                  shape/shape-proxy (mock/stub (fn [& _] #js {}))]
      ;; the collected ids must be ordered (head shape first, then the passed
      ;; ids in their given order, deduplicated), since the order determines
      ;; the order of the resulting variant components
      (.combineAsVariants proxy #js [(str other-id) (str head-id) (str third-id) (str other-id)])
      (t/is (= [head-id other-id third-id] (:ids @captured))))))

(t/deftest remove-ruler-guide-deletes-the-guide-from-the-page
  ;; Adds a real ruler guide through the API and asserts it is gone from the
  ;; page guides after removeRulerGuide, rather than checking the removal call.
  (thw/with-wasm-mocks*
    (fn []
      (let [store       (ths/setup-store (cthf/sample-file :file1 :page-label :page1))
            ^js context (api/create-context plugin-id)
            _           (set! st/state store)
            ^js board   (.createBoard context)
            ^js guide   (.addRulerGuide board "horizontal" 10)]
        (t/is (= 1 (count (page-guides store context)))
              "addRulerGuide stores one guide on the page")
        (.removeRulerGuide board guide)
        (t/is (empty? (page-guides store context))
              "removeRulerGuide deletes the guide from the page")))))

(t/deftest group-empty-input-returns-nil
  (let [context (api/create-context plugin-id)]
    (t/is (nil? (.group context #js [])))))

;; ---------------------------------------------------------------------------
;; Permission checks (T9-F-04)
;; ---------------------------------------------------------------------------

(t/deftest commit-fills-text-shape-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/proxy->shape (constantly {:id shape-id :type :text})
                  u/not-valid    (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!       mock/noop]
      (let [proxy (shape/shape-proxy plugin-id file-id page-id shape-id)]
        (set! (.-fills proxy) #js [#js {:fillColor "#ff0000" :fillOpacity 1}])
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :fills "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest interaction-trigger-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/not-valid (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!    mock/noop]
      (let [inter (shape/interaction-proxy plugin-id file-id page-id shape-id nil 0)]
        (set! (.-trigger inter) "click")
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :trigger "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest interaction-delay-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/not-valid (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!    mock/noop]
      (let [inter (shape/interaction-proxy plugin-id file-id page-id shape-id nil 0)]
        (set! (.-delay inter) 100)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :delay "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest interaction-action-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/proxy->interaction (constantly {:event-type :click :delay 0 :action-type :open-url :url "https://example.com"})
                  u/not-valid (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!    mock/noop]
      (let [inter (shape/interaction-proxy plugin-id file-id page-id shape-id nil 0)]
        (set! (.-action inter) #js {:type "open-url" :url "https://example.com"})
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :action "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest interaction-remove-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/not-valid (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!    mock/noop]
      (let [inter (shape/interaction-proxy plugin-id file-id page-id shape-id nil 0)]
        (.remove inter)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :remove "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest add-interaction-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/locate-shape (constantly {:id shape-id})
                  u/not-valid    (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!       mock/noop]
      (let [proxy (shape/shape-proxy plugin-id file-id page-id shape-id)]
        (.addInteraction proxy "click" #js {:type "open-url" :url "https://example.com"})
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :addInteraction "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest remove-interaction-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/not-valid (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!    mock/noop]
      (let [proxy (shape/shape-proxy plugin-id file-id page-id shape-id)
            inter (shape/interaction-proxy plugin-id file-id page-id shape-id nil 0)]
        (.removeInteraction proxy inter)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :removeInteraction "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest detach-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/page-active? (constantly true)
                  u/not-valid    (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!       mock/noop]
      (let [proxy (shape/shape-proxy plugin-id file-id page-id shape-id)]
        (.detach proxy)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :detach "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest export-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/not-valid (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)]
      (let [proxy (shape/shape-proxy plugin-id file-id page-id shape-id)]
        (.export proxy #js {:type "png" :scale 1})
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :export "Plugin doesn't have 'content:read' permission"]
                 (first @errors)))))))

(defn- ^:async check-export-response
  [local? response expected-success?]
  (let [file-id (uuid/next)
        page-id (uuid/next)
        shape-id (uuid/next)
        job-id (uuid/next)
        failure (ex-info "Job request failed" {:code response})
        calls (atom [])
        bytes (js/Uint8Array. #js [1 2 3])
        blob #js {:arrayBuffer (fn [] (js/Promise.resolve (.-buffer bytes)))}
        proxy (shape/shape-proxy plugin-id file-id page-id shape-id)]
    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn :socket})
        st/emit! mock/noop
        r/check-permission (fn [_ _] true)
        features/active-feature? (fn [_ _] local?)
        u/locate-shape (fn [_ _ _] {:id shape-id :name "Shape"})
        wasm-exports/export-image-uri (fn [_] "/local")
        persistence/wait-persisted (mock/stub (fn [_] (rx/empty)))
        repo/cmd! (mock/stub (fn [cmd params]
                               (swap! calls conj [:create cmd params])
                               (if (= response :create-failed)
                                 (rx/throw failure)
                                 (rx/of {:id job-id}))))
        jobs/watch-job (fn [socket id]
                         (swap! calls conj [:watch socket id])
                         (case response
                           :watch-failed (rx/throw failure)
                           :job-failed (rx/of {:status "failed" :error {:code :job-failed}})
                           (rx/of {:status "completed" :result {:resource-uri "/artifact"}})))
        http/send! (fn [request]
                     (swap! calls conj [:fetch request])
                     (if (= response :network)
                       (rx/throw (js/Error. "network"))
                       (rx/of {:status response :body blob})))}
       (let [result (try
                      {:value (await (.export proxy #js {:type "png" :scale 1}))}
                      (catch :default error {:error error}))]
         (if expected-success?
           (t/is (= [1 2 3] (vec (:value result))))
           (do
             (t/is (some? (:error result)))
             (when (number? response)
               (t/is (= response (:status (ex-data (:error result))))))
             (when (contains? #{:create-failed :watch-failed :job-failed} response)
               (t/is (= response (:code (ex-data (:error result))))))))
         (t/is (= (cond
                    local? [:fetch]
                    (= response :create-failed) [:create]
                    (contains? #{:watch-failed :job-failed} response) [:create :watch]
                    :else [:create :watch :fetch])
                  (mapv first @calls)))
         (when-not local?
           (t/is (= :create-export-assets-job (second (first @calls))))
           (when-not (= response :create-failed)
             (t/is (= [:watch :socket job-id] (second @calls)))))
         (when (= :fetch (first (last @calls)))
           (t/is (= (if local? "/local" "/artifact") (:uri (second (last @calls)))))))))))

(t/deftest ^:async export-server-success
  (await (check-export-response false 200 true)))

(t/deftest ^:async export-server-client-error
  (await (check-export-response false 404 false)))

(t/deftest ^:async export-server-server-error
  (await (check-export-response false 500 false)))

(t/deftest ^:async export-server-network-error
  (await (check-export-response false :network false)))

(t/deftest ^:async export-server-creation-error
  (await (check-export-response false :create-failed false)))

(t/deftest ^:async export-server-watch-error
  (await (check-export-response false :watch-failed false)))

(t/deftest ^:async export-server-failed-job
  (await (check-export-response false :job-failed false)))

(t/deftest ^:async export-local-success
  (await (check-export-response true 200 true)))

(t/deftest ^:async export-local-http-error
  (await (check-export-response true 500 false)))

(t/deftest apply-token-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        set-id    (uuid/next)
        token-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/locate-token (constantly {:id token-id :name "test" :type :color})
                  shape/token-proxy? (constantly true)
                  u/not-valid    (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!       mock/noop]
      (let [proxy (shape/shape-proxy plugin-id file-id page-id shape-id)
            token #js {"$set-id" (str set-id) "$id" (str token-id)}]
        (.applyToken proxy token #js [])
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :applyToken "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest switch-variant-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/locate-shape (constantly {:id shape-id :component-id shape-id})
                  u/locate-library-component (constantly {:id (uuid/next)})
                  u/page-active? (constantly true)
                  u/not-valid    (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!       mock/noop]
      (let [proxy (shape/shape-proxy plugin-id file-id page-id shape-id)]
        (.switchVariant proxy 0 "value")
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :switchVariant "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

(t/deftest combine-as-variants-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        other-id  (uuid/next)
        errors    (atom [])]
    (with-redefs [u/locate-shape (fn [_file _page id] {:id id :component-id id})
                  u/locate-library-component (constantly {:id (uuid/next)})
                  ctk/is-variant? (constantly false)
                  u/not-valid    (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  r/check-permission (constantly false)
                  st/emit!       mock/noop]
      (let [proxy (shape/shape-proxy plugin-id file-id page-id shape-id)]
        (.combineAsVariants proxy #js [(str other-id)])
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :combineAsVariants "Plugin doesn't have 'content:write' permission"]
                 (first @errors)))))))

;; ---------------------------------------------------------------------------
;; Variant container append / insert
;; ---------------------------------------------------------------------------

(def ^:private variant-append-msg
  "Only main instances can be added to a variant container")

(defn- variant-append-objects
  [child-attrs]
  (let [container-id (uuid/next)
        child-id     (uuid/next)]
    {:container-id container-id
     :child-id     child-id
     :objects      {container-id {:id container-id
                                  :type :frame
                                  :is-variant-container true
                                  :shapes []}
                    child-id (merge {:id child-id
                                     :type :rect
                                     :parent-id uuid/zero}
                                    child-attrs)}}))

(defn- with-append-stubs
  [objects f]
  (let [errors  (atom [])
        emitted (atom [])]
    (with-redefs [u/locate-shape     (fn [_file _page id] (get objects id))
                  ;; Multi-arity: CLJS callers hit IFn$_invoke$arity$2; `constantly`
                  ;; only installs arity-variadic and breaks those calls.
                  u/locate-objects   (fn
                                       ([] objects)
                                       ([_file _page] objects))
                  u/page-active?     (constantly true)
                  u/natural-child-ordering? (constantly false)
                  r/check-permission (constantly true)
                  u/not-valid        (mock/stub (fn [pid prop msg]
                                                  (swap! errors conj [pid prop msg])))
                  st/emit!           (fn [& args]
                                       (swap! emitted conj args)
                                       nil)]
      (f errors emitted))))

(t/deftest append-child-rejects-plain-shape-into-variant-container
  (let [{:keys [container-id child-id objects]} (variant-append-objects {})]
    (with-append-stubs
      objects
      (fn [errors emitted]
        (let [container (shape/shape-proxy plugin-id (uuid/next) (uuid/next) container-id)
              child     (shape/shape-proxy plugin-id (uuid/next) (uuid/next) child-id)]
          (.appendChild container child)
          (t/is (= 1 (count @errors)))
          (t/is (= variant-append-msg (last (first @errors))))
          (t/is (empty? @emitted)))))))

(t/deftest append-child-rejects-copy-into-variant-container
  (let [{:keys [container-id child-id objects]}
        (variant-append-objects {:type :frame
                                 :component-id (uuid/next)
                                 :component-root true})]
    (with-append-stubs
      objects
      (fn [errors emitted]
        (let [container (shape/shape-proxy plugin-id (uuid/next) (uuid/next) container-id)
              child     (shape/shape-proxy plugin-id (uuid/next) (uuid/next) child-id)]
          (.appendChild container child)
          (t/is (= 1 (count @errors)))
          (t/is (= variant-append-msg (last (first @errors))))
          (t/is (empty? @emitted)))))))

(t/deftest append-child-allows-main-into-variant-container
  (let [{:keys [container-id child-id objects]}
        (variant-append-objects {:type :frame
                                 :main-instance true
                                 :component-id (uuid/next)
                                 :component-root true})]
    (with-append-stubs
      objects
      (fn [errors emitted]
        (let [container (shape/shape-proxy plugin-id (uuid/next) (uuid/next) container-id)
              child     (shape/shape-proxy plugin-id (uuid/next) (uuid/next) child-id)]
          (.appendChild container child)
          (t/is (empty? @errors))
          (t/is (pos? (count @emitted))))))))

(t/deftest insert-child-rejects-plain-shape-into-variant-container
  (let [{:keys [container-id child-id objects]} (variant-append-objects {})]
    (with-append-stubs
      objects
      (fn [errors emitted]
        (let [container (shape/shape-proxy plugin-id (uuid/next) (uuid/next) container-id)
              child     (shape/shape-proxy plugin-id (uuid/next) (uuid/next) child-id)]
          (.insertChild container 0 child)
          (t/is (= 1 (count @errors)))
          (t/is (= [plugin-id :insertChild variant-append-msg] (first @errors)))
          (t/is (empty? @emitted)))))))

(t/deftest flex-append-child-rejects-plain-shape-into-variant-container
  (let [{:keys [container-id child-id objects]} (variant-append-objects {})]
    (with-append-stubs
      objects
      (fn [errors emitted]
        (with-redefs [flex/shape-proxy? (constantly true)]
          (let [layout (flex/flex-layout-proxy plugin-id (uuid/next) (uuid/next) container-id)
                child  (shape/shape-proxy plugin-id (uuid/next) (uuid/next) child-id)]
            (.appendChild layout child)
            (t/is (= 1 (count @errors)))
            (t/is (= variant-append-msg (last (first @errors))))
            (t/is (empty? @emitted))))))))

(t/deftest grid-append-child-rejects-plain-shape-into-variant-container
  (let [{:keys [container-id child-id objects]} (variant-append-objects {})]
    (with-append-stubs
      objects
      (fn [errors emitted]
        (with-redefs [grid/shape-proxy? (constantly true)]
          (let [layout (grid/grid-layout-proxy plugin-id (uuid/next) (uuid/next) container-id)
                child  (shape/shape-proxy plugin-id (uuid/next) (uuid/next) child-id)]
            (.appendChild layout child 0 0)
            (t/is (= 1 (count @errors)))
            (t/is (= variant-append-msg (last (first @errors))))
            (t/is (empty? @emitted))))))))

(t/deftest remove-rejects-the-page-root
  ;; `page.findShapes()` returns the page root, so a plugin that removes
  ;; every shape it finds used to delete the root and leave the page
  ;; without one (penpot/penpot#13416). Removing the root must be rejected
  ;; while any other shape is still removed.
  (let [file-id  (uuid/next)
        page-id  (uuid/next)
        shape-id (uuid/next)
        errors   (atom [])
        emitted  (atom [])]
    (set! st/state (atom {:current-file-id file-id
                          :current-page-id page-id
                          :permissions {:can-edit true}}))
    (with-redefs [u/not-valid (mock/stub (fn [pid prop msg]
                                           (swap! errors conj [pid prop msg])))
                  st/emit!    (mock/stub (fn [event]
                                           (swap! emitted conj event)))]
      (.remove (shape/shape-proxy plugin-id file-id page-id uuid/zero))
      (t/is (= [[plugin-id :remove (str "Cannot remove the root shape of a page; "
                                        "to clear a page, remove the children of "
                                        "page.root")]]
               @errors))
      (t/is (empty? @emitted))

      (.remove (shape/shape-proxy plugin-id file-id page-id shape-id))
      (t/is (= 1 (count @errors)))
      (t/is (= [:app.main.data.workspace.shapes/delete-shapes]
               (map ptk/type @emitted))))))

(t/deftest ungroup-rejects-the-page-root
  ;; The root is a frame, so ungrouping it moved its children to its own
  ;; parent and then deleted it, the same corruption as removing it
  ;; (penpot/penpot#13416).
  (let [file-id  (uuid/next)
        page-id  (uuid/next)
        board-id (uuid/next)
        errors   (atom [])
        emitted  (atom [])
        context  (api/create-context plugin-id)]
    (set! st/state (atom {:current-file-id file-id
                          :current-page-id page-id
                          :permissions {:can-edit true}}))
    (with-redefs [u/not-valid (mock/stub (fn [pid prop msg]
                                           (swap! errors conj [pid prop msg])))
                  st/emit!    (mock/stub (fn [event]
                                           (swap! emitted conj event)))]
      (.ungroup context (shape/shape-proxy plugin-id file-id page-id uuid/zero))
      (t/is (= [[plugin-id :ungroup "Cannot ungroup the root shape of a page"]]
               @errors))
      (t/is (empty? @emitted))

      (.ungroup context (shape/shape-proxy plugin-id file-id page-id board-id))
      (t/is (= 1 (count @errors)))
      (t/is (= [:app.main.data.workspace.groups/ungroup-shapes]
               (map ptk/type @emitted))))))

;; ---------------------------------------------------------------------------
;; resetOverrides
;; ---------------------------------------------------------------------------

(defn- reset-overrides-setup
  "A consumer file with a copy (and a child inside it) of a component of a
   library. `library-fn` receives the library and returns the entry stored in
   `:files` for it."
  [library-fn]
  (let [library  (-> (cthf/sample-file :library-file :page-label :library-page)
                     (cths/add-sample-shape :main :type :frame)
                     (cths/add-sample-shape :main-child :parent-label :main)
                     (cthc/make-component :comp :main))
        file     (-> (cthf/sample-file :consumer-file :page-label :consumer-page)
                     (cthc/instantiate-component :comp :copy
                                                 :library library
                                                 :children-labels [:copy-child]))
        store    (ths/setup-store file {:libraries [(library-fn library file)]})]
    (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
    {:file file :store store}))

(defn- reset-overrides-on
  "Calls `resetOverrides` on the shape labelled `label`; returns the thrown
   message (or nil) and the emitted events."
  [{:keys [file store]} label]
  (let [events (atom [])]
    (mock/with-mocks*
      {st/state           store
       st/emit!           (mock/stub (fn [& emitted] (swap! events into emitted)))
       r/check-permission (mock/stub (constantly true))}
      (let [shape (shape/shape-proxy plugin-id (:id file) (:id (cthf/current-page file)) (thi/id label))
            error (try (.resetOverrides shape) nil
                       (catch js/Error cause (ex-message cause)))]
        {:error error :events @events}))))

(t/deftest ^:async reset-overrides-rejects-a-copy-of-a-library-without-data
  (let [setup  (reset-overrides-setup (fn [library _] (select-keys library [:id :name])))
        result (await (reset-overrides-on setup :copy))]
    (t/is (re-find #"main component does not exist" (:error result)))
    (t/is (empty? (:events result)))))

(t/deftest ^:async reset-overrides-rejects-a-copy-of-a-deleted-component
  (let [setup  (reset-overrides-setup
                (fn [library file]
                  (-> library
                      (assoc :library-of (:id file))
                      (assoc-in [:data :components (thi/id :comp) :deleted] true))))
        result (await (reset-overrides-on setup :copy))]
    (t/is (re-find #"main component does not exist" (:error result)))
    (t/is (empty? (:events result)))))

(t/deftest ^:async reset-overrides-resets-the-copy-of-an-existing-component
  (let [setup  (reset-overrides-setup (fn [library file] (assoc library :library-of (:id file))))
        result (await (reset-overrides-on setup :copy))
        event  (first (:events result))]
    (t/is (nil? (:error result)))
    (t/is (= 1 (count (:events result))))
    (t/is (= ::dwl/reset-component (ptk/type event)))
    (t/is (= (thi/id :copy) (.-id event)))))

(t/deftest ^:async reset-overrides-rejects-a-nested-shape
  (let [setup  (reset-overrides-setup (fn [library file] (assoc library :library-of (:id file))))
        result (await (reset-overrides-on setup :copy-child))]
    (t/is (re-find #"not a component copy head" (:error result)))
    (t/is (empty? (:events result)))))
