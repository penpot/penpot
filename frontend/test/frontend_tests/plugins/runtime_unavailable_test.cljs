;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.plugins.runtime-unavailable-test
  (:require
   ["@penpot/plugins-runtime" :as runtime]
   [app.common.uri :as u]
   [app.config :as cf]
   [app.main.data.modal :as modal]
   [app.main.data.plugins :as dp]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.plugins :as plugins]
   [app.plugins.api :as api]
   [app.plugins.register :as preg]
   [app.util.globals :as ug]
   [app.util.http :as http]
   [app.util.object :as obj]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as a]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]
   [promesa.core :as p]))

(t/use-fixtures :each
  (let [previous (volatile! nil)]
    {:before (fn []
               (vreset! previous cf/public-uri)
               (set! cf/public-uri (u/uri "https://app.example.test/penpot/")))
     :after  (fn []
               (set! cf/public-uri @previous))}))

(t/deftest runtime-initialization-forwards-compiled-build-tag
  (let [config (atom nil)
        builder (atom nil)
        ready (atom false)
        context #js {}]
    (try
      (runtime/setInitializeHandler
       (fn [context-builder options]
         (reset! builder context-builder)
         (reset! config options)))
      (with-redefs [preg/signal-runtime-ready #(reset! ready true)
                    api/create-context (fn [_] context)]
        (plugins/init-plugins-runtime)
        (t/is (= cf/compiled-version-tag
                 (when-some [options @config]
                   (.-resourceCacheTag ^js options))))
        (t/is (identical? context (@builder "plugin-id")))
        (t/is @ready))
      (finally
        (runtime/setInitializeHandler nil)))))

(def ^:private test-manifest
  {:plugin-id "test-plugin"
   :name "Test plugin"
   :description "A plugin used by the runtime availability tests"
   :host "https://example.com"
   :code ""})

(defn- with-load-plugin
  "Calls dp/open-plugin! with a mocked st/emit! and the given ɵloadPlugin
  value on the global object, returning the emitted events."
  [load-plugin-fn]
  (let [global        ug/global
        had-plugin?   (obj/contains? global "ɵloadPlugin")
        previous      (obj/get global "ɵloadPlugin")
        emitted       (atom [])]
    (if (fn? load-plugin-fn)
      (obj/set! global "ɵloadPlugin" load-plugin-fn)
      (obj/unset! global "ɵloadPlugin"))
    (-> (mock/with-mocks*
          {st/emit! (fn [event & events] (swap! emitted into (cons event events)))}
          (dp/open-plugin! test-manifest nil))
        (p/then (fn [_] @emitted))
        (p/finally (fn []
                     (if had-plugin?
                       (obj/set! global "ɵloadPlugin" previous)
                       (obj/unset! global "ɵloadPlugin")))))))

(t/deftest ^:async load-plugin-notifies-when-runtime-is-unavailable
  (let [emitted (await (with-load-plugin nil))
        types   (mapv ptk/type emitted)]
    (t/is (some #{:app.main.data.notifications/show} types)
          "emits a notification when the plugin runtime is unavailable")
    (t/is (some #{::dp/remove-current-plugin} types)
          "still removes the plugin from the open list")))

(t/deftest ^:async load-plugin-does-not-notify-when-runtime-is-available
  (let [emitted (await (with-load-plugin (fn [_ _] (p/resolved nil))))
        types   (mapv ptk/type emitted)]
    (t/is (not-any? #{:app.main.data.notifications/show} types)
          "does not emit a notification when the plugin runtime is available")))

(t/deftest ^:async manifest-requests-use-build-tag-with-stable-plugin-identity
  (let [url      "https://example.com/plugins/manifest.json?x=a%2Fb&version=old#route"
        requests (atom [])
        dialogs  (atom [])
        emitted  (atom [])
        body     #js {:name "Cache test plugin"
                      :description "Test plugin"
                      :code "plugin.js"
                      :version 2
                      :permissions #js ["content:read"]}]
    (await
     (mock/with-mocks*
       {http/send! (mock/stub (fn [request]
                                (swap! requests conj request)
                                (->> (rx/of {:body body}) (rx/observe-on :async))))
        rp/cmd! (mock/stub (fn [_ _] (->> (rx/of {}) (rx/observe-on :async))))
        modal/show! (mock/stub (fn [kind props] (swap! dialogs conj [kind props])))
        st/emit! (fn
                   ([event] (swap! emitted conj event))
                   ([event & events] (swap! emitted into (cons event events))))}
       (let [installed (await (a/->promise (dp/fetch-manifest url)))]
         (preg/install-plugin! installed)
         (dp/open-plugin! installed true)
         (await (a/wait-for #(some #{::dp/save-current-plugin} (map ptk/type @emitted))
                            "plugin reopen effects"))
         (await (a/settle))
         (let [[first-request second-request] @requests
               first-url    (u/uri (:uri first-request))
               second-url   (u/uri (:uri second-request))
               first-query  (u/query-string->map (:query first-url))
               second-query (u/query-string->map (:query second-url))]
           (t/is (= cf/compiled-version-tag (:version first-query) (:version second-query)))
           (t/is (= "a/b" (:x first-query)))
           (t/is (= "route" (:fragment first-url) (:fragment second-url)))
           (t/is (= :get (:method first-request)))
           (t/is (:omit-default-headers first-request))
           (t/is (= :json (:response-type first-request)))
           (t/is (= url (:url installed)))
           (t/is (= installed (preg/get-plugin (:plugin-id installed))))
           (t/is (empty? @dialogs))
           (t/is (some #{::dp/save-current-plugin} (map ptk/type @emitted)))))))))

(t/deftest ^:async relative-v2-manifest-opens-using-the-configured-public-uri
  (let [global            ug/global
        page              "https://app.example.test/other/?screen=workspace"
        reference         "plugins/demo/manifest.json"
        base              "https://app.example.test/penpot/plugins/demo/"
        requests          (atom [])
        dialogs           (atom [])
        loaded            (atom nil)
        body              #js {:name "Relative v2 plugin"
                               :code "plugin.js"
                               :version 2
                               :permissions #js ["content:read"]}
        previous-location (js/Object.getOwnPropertyDescriptor global "location")
        previous-loader   (js/Object.getOwnPropertyDescriptor global "ɵloadPlugin")]
    (try
      (obj/set! global "location" #js {:href page})
      (obj/set! global "ɵloadPlugin"
                (fn [manifest _]
                  (reset! loaded manifest)
                  (p/resolved nil)))
      (await
       (mock/with-mocks*
         {http/send! (mock/stub (fn [request]
                                  (swap! requests conj (:uri request))
                                  (->> (rx/of {:body body}) (rx/observe-on :async))))
          rp/cmd! (mock/stub (fn [_ _] (->> (rx/of {}) (rx/observe-on :async))))
          modal/show! (mock/stub (fn [kind _] (swap! dialogs conj kind)))
          st/emit! (fn ([_]) ([_ & _events]))}
         (let [installed (await (a/->promise (dp/fetch-manifest reference)))]
           (preg/install-plugin! installed)
           (try
             (dp/open-plugin! installed true)
             (await (a/wait-for #(or @loaded (seq @dialogs)) "plugin reopen effects"))
             (await (a/settle))
             (let [request-url (u/uri (first @requests))
                   params      (u/query-string->map (:query request-url))
                   manifest    @loaded
                   host        (obj/get manifest "host")
                   code        (obj/get manifest "code")]
               (t/is (= (str base "manifest.json") (str (assoc request-url :query nil))))
               (t/is (= cf/compiled-version-tag (:version params)))
               (t/is (= reference (:url (preg/get-plugin (:plugin-id installed)))))
               (t/is (= base host))
               (t/is (= (str base "plugin.js") (str (u/join host code))))
               (t/is (= (:plugin-id installed) (obj/get manifest "pluginId")))
               (t/is (empty? @dialogs)))
             (finally
               (await (a/settle))
               (preg/remove-plugin! installed)
               (await (a/settle)))))))
      (finally
        (if previous-location
          (js/Object.defineProperty global "location" previous-location)
          (obj/unset! global "location"))
        (if previous-loader
          (js/Object.defineProperty global "ɵloadPlugin" previous-loader)
          (obj/unset! global "ɵloadPlugin"))))))

(t/deftest ^:async absolute-v1-manifest-resolves-code-from-the-origin-root
  (let [reference "https://example.com/plugins/v1/manifest.json"
        body      #js {:name "Absolute v1 plugin"
                       :code "plugin.js"
                       :version 1
                       :permissions #js ["content:read"]}]
    (await
     (mock/with-mocks*
       {http/send! (mock/stub (fn [_] (->> (rx/of {:body body}) (rx/observe-on :async))))}
       (let [{:keys [url host code]} (await (a/->promise (dp/fetch-manifest reference)))]
         (t/is (= reference url))
         (t/is (= "https://example.com/plugin.js" (str (u/join host code)))))))))

(t/deftest ^:async non-http-manifest-url-is-rejected
  (let [requests (atom [])
        errors   (atom [])]
    (await
     (mock/with-mocks*
       {http/send! (mock/stub (fn [request]
                                (swap! requests conj request)
                                (rx/of {})))}
       (await (a/observe (dp/fetch-manifest "data:application/json,%7B%7D")
                         :on-error #(swap! errors conj %)))
       (t/is (empty? @requests))
       (t/is (= :validation (:type (ex-data (first @errors)))))
       (t/is (= :invalid-manifest-url (:code (ex-data (first @errors)))))))))

(t/deftest ^:async malformed-manifest-url-is-rejected
  (let [requests (atom [])
        errors   (atom [])]
    (await
     (mock/with-mocks*
       {http/send! (mock/stub (fn [request]
                                (swap! requests conj request)
                                (rx/of {})))}
       (await (a/observe (dp/fetch-manifest "https://[invalid")
                         :on-error #(swap! errors conj %)))
       (t/is (empty? @requests))
       (t/is (= :validation (:type (ex-data (first @errors)))))
       (t/is (= :invalid-manifest-url (:code (ex-data (first @errors)))))))))

(t/deftest ^:async manifest-permissions-still-reject-untrusted-global-plugin
  (let [errors (atom [])]
    (await
     (mock/with-mocks*
       {http/send! (mock/stub
                    (fn [_]
                      (->> (rx/of {:body #js {:name "Untrusted"
                                              :description "Test plugin"
                                              :code "plugin.js"
                                              :scope "global"}})
                           (rx/observe-on :async))))}
       (await (a/observe (dp/fetch-manifest "https://example.com/manifest.json")
                         :on-error #(swap! errors conj %)))
       (t/is (= ::preg/global-not-allowed (:type (ex-data (first @errors)))))))))
