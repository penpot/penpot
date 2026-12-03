;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.renderer-test
  "The renderer facade: malli validation and dispatch to the browser
  or wasm drivers, against a stub browser pool and a stub wasm
  pool."
  (:require
   ["generic-pool" :as gp]
   ["node:events" :as events]
   ["node:os" :as os]
   [app.common.transit :as transit]
   [app.common.uri :as uri]
   [app.common.uuid :as uuid]
   [cljs.test :as t :include-macros true]
   [exporter.browser.scope :as bscope]
   [exporter.config :as cf]
   [exporter.renderer :as renderer]
   [exporter.wasm.scope :as wscope]))

;; --- stub browser side (bitmap only: navigate once, shoot objects) ---

(defn- stub-locator
  [calls]
  #js {:waitFor    (fn [_opts] (js/Promise.resolve nil))
       :screenshot (fn [opts]
                     (swap! calls conj [:screenshot (unchecked-get opts "path")])
                     (js/Promise.resolve nil))})

(defn- stub-page
  [calls]
  #js {:goto            (fn [url _opts]
                          (swap! calls conj [:goto (str url)])
                          (js/Promise.resolve nil))
       :waitForTimeout  (fn [ms] (swap! calls conj [:sleep ms]) (js/Promise.resolve nil))
       :waitForFunction (fn [_src _arg _opts] (js/Promise.resolve nil))
       :locator         (fn [sel] (swap! calls conj [:select sel]) (stub-locator calls))
       :$$              (fn [sel]
                          (swap! calls conj [:select-all sel])
                          (js/Promise.resolve #js []))
       :evaluate        (fn [_f & _args] (js/Promise.resolve nil))})

(defn- stub-context
  [page]
  #js {:newPage (fn [] (js/Promise.resolve page))
       :close   (fn [] (js/Promise.resolve nil))})

(defn- stub-browser
  [page]
  #js {:newContext  (fn [_opts] (js/Promise.resolve (stub-context page)))
       :isConnected (fn [] true)
       :close       (fn [] (js/Promise.resolve nil))})

(defn- stub-browser-pool
  [calls]
  (let [page (stub-page calls)]
    (gp/createPool #js {:create   (fn [] (js/Promise.resolve (stub-browser page)))
                        :destroy  (fn [browser] (.close ^js browser))
                        :validate (fn [_] true)}
                   #js {:max 1 :min 0})))

;; --- stub wasm side (one worker answering object+done) ---

(defn- stub-worker
  [calls]
  (let [^js emitter (events/EventEmitter.)]
    (unchecked-set emitter "postMessage"
                   (fn [msg]
                     (swap! calls conj [:post (unchecked-get msg "type")])
                     (js/setTimeout
                      (fn []
                        (.emit emitter "message" #js {:type "object"
                                                      :payload (transit/encode-str {:id "w1" :path "/tmp/w1.png"})})
                        (.emit emitter "message" #js {:type "done"}))
                      0)))
    (unchecked-set emitter "terminate"
                   (fn []
                     (swap! calls conj :terminate)
                     (js/Promise.resolve nil)))
    emitter))

(defn- stub-wasm-pool
  [calls worker]
  #js {:acquire (fn [] (swap! calls conj :acquire) (js/Promise.resolve worker))
       :release (fn [_] (swap! calls conj :release) (js/Promise.resolve nil))
       :destroy (fn [_] (swap! calls conj :destroy) (js/Promise.resolve nil))})

(defn- stub-check
  [calls]
  (fn []
    (swap! calls conj :check-cancelled)))

(defn- test-cfg
  [calls]
  (let [worker (stub-worker calls)]
    {:exporter.browser/pool    (stub-browser-pool calls)
     :exporter/tmpdir          (os/tmpdir)
     :base-uri                 (cf/get-internal-uri)
     :public-uri               (cf/get :public-uri)
     :management-key           "mgmt-key"
     :image-cache-size         100
     :svgo?                    false
     :exporter.wasm/pool {:pool (stub-wasm-pool calls worker) :timeout-ms 5000}}))

(defn- never-cancelled
  [calls]
  (stub-check calls))

(defn- test-params
  [type opts]
  (merge {:file-id (uuid/next)
          :page-id (uuid/next)
          :token   "token"
          :scale   1
          :type    type
          :name    "shape-a"
          :objects [{:id (uuid/uuid "1ac0612f-1ee8-8023-8008-d07a2aa96040")
                     :name "a" :suffix ".png" :filename "a.png"}]}
         opts))

(t/deftest wasm-reads-the-wasm-flag
  (t/is (true? (renderer/wasm? {:is-wasm true :type :png})))
  (t/is (false? (renderer/wasm? {:type :png})))
  (t/is (false? (renderer/wasm? {:is-wasm false :type :png}))))

(t/deftest ^:async render-routes-bitmaps-to-the-browser
  (try
    (let [calls (atom [])
          seen  (atom [])]
      (await ((renderer/render-fn (test-cfg calls))
              {:exports [(test-params :png nil)]
               :on-object (fn [object] (swap! seen conj object) nil)
               :check-cancelled (never-cancelled calls)}))
      (t/is (= [(uuid/uuid "1ac0612f-1ee8-8023-8008-d07a2aa96040")] (mapv :id @seen)))
      (t/is (some #(and (vector? %) (= :goto (first %))) @calls))
      (t/is (not-any? #(and (vector? %) (= :post (first %))) @calls)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-routes-wasm-to-the-worker
  (try
    (let [calls  (atom [])
          job-id (uuid/next)
          seen   (atom [])]
      (await ((renderer/render-fn (test-cfg calls))
              {:exports [(test-params :png {:is-wasm true :job-id job-id})]
               :on-object (fn [object] (swap! seen conj object) nil)
               :check-cancelled (never-cancelled calls)}))
      (t/is (= [{:id "w1" :path "/tmp/w1.png"}] @seen))
      (t/is (some #{[:post "render"]} @calls))
      (t/is (some #{:check-cancelled} @calls))
      (t/is (not-any? #(and (vector? %) (= :goto (first %))) @calls)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-posts-the-render-env-to-the-worker
  ;; Everything the worker thread needs beyond the export itself
  ;; travels in the posted params: the worker reads no config and no
  ;; globals, so the lease message carries the render env.
  (try
    (let [calls  (atom [])
          posted (atom nil)
          worker (let [^js emitter (events/EventEmitter.)]
                   (unchecked-set emitter "postMessage"
                                  (fn [msg]
                                    (reset! posted msg)
                                    (js/setTimeout
                                     (fn [] (.emit emitter "message" #js {:type "done"}))
                                     0)))
                   (unchecked-set emitter "terminate"
                                  (fn [] (js/Promise.resolve nil)))
                   emitter)
          cfg    (assoc (test-cfg calls)
                        :exporter.wasm/pool {:pool (stub-wasm-pool calls worker)
                                             :timeout-ms 5000})]
      (await ((renderer/render-fn cfg)
              {:exports [(test-params :png {:is-wasm true})]
               :on-object (fn [_] nil)
               :check-cancelled (never-cancelled calls)}))
      (let [params (transit/decode-str (unchecked-get @posted "params"))
            env    (:exporter.wasm.render/env params)]
        (t/is (= (cf/get-internal-uri) (:internal-uri env)))
        (t/is (= (cf/get :public-uri) (:public-uri env)))
        (t/is (= (os/tmpdir) (:tmpdir env)))
        (t/is (= 100 (:image-cache-size env)))
        (t/testing "and no management key: these routes never read one"
          (t/is (not (contains? env :management-key))))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-rejects-invalid-params
  (try
    (let [calls (atom [])]
      (try
        (await ((renderer/render-fn (test-cfg calls))
                {:exports [(dissoc (test-params :png nil) :objects)]
                 :on-object (fn [_] nil)
                 :check-cancelled (never-cancelled calls)}))
        (t/is false "render should have rejected params without objects")
        (catch :default cause
          (t/is (= :data-validation (-> cause ex-data :code))))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-rejects-a-non-fn-callback
  (try
    (let [calls (atom [])]
      (try
        (await ((renderer/render-fn (test-cfg calls))
                {:exports [(test-params :png nil)]
                 :on-object :not-a-fn
                 :check-cancelled (never-cancelled calls)}))
        (t/is false "render should have rejected a non-fn on-object")
        (catch :default cause
          (t/is (= :data-validation (-> cause ex-data :code))))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-shares-one-worker-across-wasm-renders
  (try
    (let [calls  (atom [])
          job-id (uuid/next)
          cfg    (test-cfg calls)
          seen   (atom [])]
      (t/is (nil? (await ((renderer/render-fn cfg)
                          {:exports [(test-params :png {:is-wasm true :job-id job-id})
                                     (test-params :png {:is-wasm true :job-id job-id})
                                     (test-params :png {:job-id job-id})]
                           :on-object (fn [object] (swap! seen conj object) nil)
                           :check-cancelled (never-cancelled calls)}))))
      (t/is (= 1 (count (filter #{:acquire} @calls))))
      (t/is (= 1 (count (filter #{:release} @calls))))
      (t/is (= 3 (count @seen))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-without-wasm-renders-directly
  (try
    (let [calls (atom [])
          cfg   (test-cfg calls)
          seen  (atom [])]
      (await ((renderer/render-fn cfg)
              {:exports [(test-params :png nil)]
               :on-object (fn [object] (swap! seen conj object) nil)
               :check-cancelled (never-cancelled calls)}))
      (t/is (= [(uuid/uuid "1ac0612f-1ee8-8023-8008-d07a2aa96040")] (mapv :id @seen)))
      (t/is (not-any? #{:acquire} @calls)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-validates-before-leasing
  (try
    (let [calls  (atom [])
          job-id (uuid/next)
          cfg    (test-cfg calls)]
      (try
        (await ((renderer/render-fn cfg)
                {:exports [(test-params :png {:is-wasm true :job-id job-id})
                           (dissoc (test-params :png nil) :objects)]
                 :on-object (fn [_] nil)
                 :check-cancelled (never-cancelled calls)}))
        (t/is false "render should have rejected the bad batch")
        (catch :default cause
          (t/is (= :data-validation (-> cause ex-data :code)))
          (t/testing "no worker was leased for a batch that never renders"
            (t/is (not-any? #{:acquire} @calls))))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-rejects-unknown-task-keys
  (try
    (let [calls (atom [])]
      (try
        (await ((renderer/render-fn (test-cfg calls))
                {:exports [(test-params :png nil)]
                 :on-objec (fn [_] nil)
                 :check-cancelled (never-cancelled calls)}))
        (t/is false "render should have rejected the misspelled key")
        (catch :default cause
          (t/is (= :data-validation (-> cause ex-data :code)))
          (t/is (not-any? #(and (vector? %) (= :goto (first %))) @calls)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-rejects-unknown-export-keys-before-any-pool
  (try
    (let [calls (atom [])]
      (try
        (await ((renderer/render-fn (test-cfg calls))
                {:exports [(assoc (test-params :png nil) :bogus-key 1)]
                 :on-object (fn [_] nil)
                 :check-cancelled (never-cancelled calls)}))
        (t/is false "render should have rejected the unknown export key")
        (catch :default cause
          (t/is (= :data-validation (-> cause ex-data :code)))
          (t/testing "no pool was touched for a batch that never renders"
            (t/is (not-any? #(and (vector? %) (= :goto (first %))) @calls))
            (t/is (not-any? #{:acquire} @calls))))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async task-overrides-are-isolated-and-reach-both-engines
  (let [calls   (atom [])
        seen    (atom [])
        cfg     (test-cfg calls)
        render  (renderer/render-fn cfg)
        url-a   (uri/uri "https://a.example/subpath/")
        url-b   (uri/uri "https://b.example/other/")
        task    (fn [name]
                  {:exports [(test-params :png {:name name})
                             (test-params :png {:name name :is-wasm true})]
                   :on-object (fn [_] nil)
                   :check-cancelled (fn [] nil)})]
    (with-redefs [bscope/run (fn [local exports]
                               (swap! seen conj [:browser (:name (first exports)) local])
                               (js/Promise.resolve nil))
                  wscope/run (fn [_ on-scope]
                               (on-scope (fn [params]
                                           (swap! seen conj [:wasm (:name params)
                                                             (:exporter.wasm.render/env params)])
                                           (js/Promise.resolve nil))))]
      (await (js/Promise.all
              #js [(render (assoc (task "a") :public-uri url-a :tmpdir "/tmp/job-a"))
                   (render (assoc (task "b") :public-uri url-b :tmpdir "/tmp/job-b"))
                   (render (task "legacy"))]))
      (let [lookup (fn [engine name] (nth (first (filter #(= [engine name] (subvec % 0 2)) @seen)) 2))
            a      (lookup :browser "a")
            b      (lookup :browser "b")
            old    (lookup :browser "legacy")]
        (t/is (= [url-a "/tmp/job-a"] [(:public-uri a) (:exporter/tmpdir a)]))
        (t/is (= [url-b "/tmp/job-b"] [(:public-uri b) (:exporter/tmpdir b)]))
        (t/is (= [(:public-uri cfg) (:exporter/tmpdir cfg)]
                 [(:public-uri old) (:exporter/tmpdir old)]))
        (t/is (= (:base-uri cfg) (:base-uri a) (:base-uri b)))
        (t/is (= [url-a "/tmp/job-a" (:base-uri cfg)]
                 ((juxt :public-uri :tmpdir :internal-uri) (lookup :wasm "a"))))
        (t/is (= [url-b "/tmp/job-b" (:base-uri cfg)]
                 ((juxt :public-uri :tmpdir :internal-uri) (lookup :wasm "b"))))
        (t/is (= [(:public-uri cfg) (:exporter/tmpdir cfg) (:base-uri cfg)]
                 ((juxt :public-uri :tmpdir :internal-uri) (lookup :wasm "legacy"))))
        (t/is (= (cf/get :public-uri) (:public-uri cfg)))
        (t/is (= (os/tmpdir) (:exporter/tmpdir cfg)))))))

(t/deftest ^:async mixed-engines-drain-before-first-error-escapes
  (let [release (atom nil)
        entered (atom nil)
        gate    (js/Promise. (fn [resolve] (reset! release resolve)))
        ready   (js/Promise. (fn [resolve] (reset! entered resolve)))
        failure (js/Error. "browser failed")
        settled (atom false)
        cfg     (test-cfg (atom []))]
    (with-redefs [bscope/run (fn [_ _] (js/Promise.reject failure))
                  wscope/run (fn [_ _] (@entered nil) gate)]
      (let [result (renderer/render cfg {:exports [(test-params :png nil)
                                                   (test-params :png {:is-wasm true})]
                                         :on-object (fn [_] nil)
                                         :check-cancelled (fn [] nil)})
            observed (.then result
                            (fn [_] (reset! settled true) nil)
                            (fn [cause] (reset! settled true) cause))]
        (await ready)
        (await (js/Promise. (fn [resolve] (js/setImmediate resolve))))
        (t/is (false? @settled))
        (@release nil)
        (t/is (identical? failure (await observed)))))))

(t/deftest ^:async queued-wasm-renders-settle-before-the-lease-ends
  (let [calls          (atom [])
        entered        (atom nil)
        release-object (atom nil)
        release-worker (atom nil)
        ready          (js/Promise. (fn [resolve] (reset! entered resolve)))
        object-gate    (js/Promise. (fn [resolve] (reset! release-object resolve)))
        worker-gate    (js/Promise. (fn [resolve] (reset! release-worker resolve)))
        settled        (atom false)
        posts          (atom 0)
        worker         (events/EventEmitter.)
        _              (unchecked-set worker "postMessage"
                                      (fn [_]
                                        (swap! posts inc)
                                        (js/setImmediate
                                         (fn []
                                           (.emit worker "message"
                                                  #js {:type "object"
                                                       :payload (transit/encode-str {:id "w1"})})))))
        _              (unchecked-set worker "terminate"
                                      (fn [] (swap! calls conj :terminate) worker-gate))
        cfg            (assoc (test-cfg calls)
                              :exporter.wasm/pool {:pool (stub-wasm-pool calls worker) :timeout-ms 5000})
        result         ((renderer/render-fn cfg)
                        {:exports [(test-params :png {:is-wasm true})
                                   (test-params :png {:is-wasm true})]
                         :on-object (fn [_] (@entered nil) object-gate)
                         :check-cancelled (fn [] nil)})
        observed       (.then result
                              (fn [_] (reset! settled true) nil)
                              (fn [cause] (reset! settled true) cause))]
    (await ready)
    (.emit worker "message" #js {:type "error"
                                 :code "first-error"
                                 :message "first failure"})
    (await (js/Promise. (fn [resolve] (js/setImmediate resolve))))
    (t/is (false? @settled))
    (t/is (= 1 @posts))
    (t/is (some #{:terminate} @calls))
    (t/is (not-any? #{:release :destroy} @calls))
    (@release-object nil)
    (await (js/Promise. (fn [resolve] (js/setImmediate resolve))))
    (t/is (false? @settled))
    (t/is (not-any? #{:release :destroy} @calls))
    (@release-worker nil)
    (let [cause (await observed)]
      (t/is (= :first-error (:code (ex-data cause))))
      (t/is (= 1 @posts))
      (t/is (not-any? #{:release} @calls))
      (t/is (some #{:destroy} @calls)))))

(t/deftest ^:async task-overrides-reject-invalid-values-before-leasing
  (let [calls (atom [])
        render (renderer/render-fn (test-cfg calls))
        task {:exports [(test-params :png nil)]
              :on-object (fn [_] nil)
              :check-cancelled (fn [] nil)}]
    (try
      (await (render (assoc task :public-uri "not-a-uri")))
      (t/is false "a public URI must be a URI value")
      (catch :default cause
        (t/is (= :data-validation (:code (ex-data cause))))))
    (try
      (await (render (assoc task :tmpdir 123)))
      (t/is false "a temp directory must be a string")
      (catch :default cause
        (t/is (= :data-validation (:code (ex-data cause))))))
    (t/is (not-any? #(and (vector? %) (= :goto (first %))) @calls))
    (t/is (not-any? #{:acquire} @calls))))
