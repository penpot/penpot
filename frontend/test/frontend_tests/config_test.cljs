;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.config-test
  (:require
   [app.common.flags :as flags]
   [app.common.uri :as u]
   [app.config :as cf]
   [app.main.worker :as main-worker]
   [app.util.worker :as uw]
   [app.worker.impl :as worker]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]))

(def ^:private apply-devenv-defaults @#'cf/apply-devenv-defaults)
(def ^:private resolve-public-uri @#'cf/resolve-public-uri)
(def ^:private asset-href @#'cf/asset-href)

(t/deftest release-assets-use-the-build-directory
  (t/is (= "/penpot/js/build-123/worker/main.js"
           (asset-href (u/uri "https://example.com/penpot/") "build-123" true "js/worker/main.js")))
  (t/is (= "/js/build-123/render-wasm.wasm"
           (asset-href (u/uri "https://example.com/") "build-123" true "js/render-wasm.wasm")))
  (t/is (= "/penpot/js/build-123/render-wasm.js"
           (asset-href (u/uri "https://example.com/penpot/") "build-123" true "js/render-wasm.js"))))

(t/deftest development-assets-retain-version-queries
  (t/is (= "/penpot/js/worker/main.js?version=develop"
           (asset-href (u/uri "https://example.com/penpot/") "develop" false "js/worker/main.js")))
  (t/is (= "/js/render-wasm.wasm?version=develop"
           (asset-href (u/uri "https://example.com/") "develop" false "js/render-wasm.wasm"))))

(t/deftest worker-configuration-precedes-asset-resolution
  (let [old-uri cf/public-uri
        old-tag cf/version-tag]
    (try
      (worker/handler {:cmd :configure
                       :config {:public-uri (u/uri "https://example.com/penpot/")
                                :version-tag "worker-build"}})
      (t/is (= "/penpot/js/render-wasm.wasm?version=worker-build"
               (cf/resolve-asset-href "js/render-wasm.wasm")))
      (finally
        (set! cf/public-uri old-uri)
        (set! cf/version-tag old-tag)))))

(t/deftest versioned-worker-uses-the-configured-build-tag
  (let [old-uri cf/public-uri
        old-tag cf/version-tag]
    (try
      (worker/handler {:cmd :configure
                       :config {:public-uri (u/uri "https://example.com/penpot/")
                                :version-tag "worker-build"}})
      (with-redefs [cf/versioned-assets true
                    cf/target :webworker]
        (t/is (= "/penpot/js/worker-build/render-wasm.wasm"
                 (cf/resolve-asset-href "js/render-wasm.wasm"))))
      (finally
        (set! cf/public-uri old-uri)
        (set! cf/version-tag old-tag)))))

(t/deftest versioned-browser-uses-the-compiled-build-tag
  (with-redefs [cf/versioned-assets true
                cf/target :browser
                cf/public-uri (u/uri "https://example.com/")
                cf/version-tag "html-build"
                cf/compiled-version-tag "compiled-build"]
    (t/is (= "/js/compiled-build/worker/main.js"
             (cf/resolve-asset-href "js/worker/main.js")))))

(t/deftest worker-initialization-sends-the-compiled-release-tag
  (let [message* (atom nil)
        old-instance main-worker/instance]
    (try
      (with-redefs [cf/versioned-assets true
                    cf/compiled-version-tag "compiled-build"
                    cf/version-tag "html-build"
                    uw/init (fn [_ _] :worker)
                    uw/ask! (fn
                              ([_ message] (reset! message* message))
                              ([_ message _] (reset! message* message)))]
        (main-worker/init!)
        (t/is (= "compiled-build" (get-in @message* [:config :version-tag])))
        (t/is (= cf/public-uri (get-in @message* [:config :public-uri]))))
      (finally
        (set! main-worker/instance old-instance)))))

(t/deftest media-url-carries-and-clears-consumer-context
  (let [file-id #uuid "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        other-id #uuid "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
        media-id #uuid "cccccccc-cccc-cccc-cccc-cccccccccccc"
        share-id #uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"]
    (try
      (cf/set-current-media-file-id :workspace file-id)
      (cf/set-current-share-id! share-id)
      (let [url (cf/resolve-file-media {:id media-id} true)]
        (t/is (str/includes? url (str media-id "/thumbnail")))
        (t/is (str/includes? url (str "file-id=" file-id)))
        (t/is (str/includes? url (str "share-id=" share-id))))
      (cf/clear-current-media-file-id :viewer file-id)
      (cf/clear-current-media-file-id :workspace other-id)
      (t/is (str/includes? (cf/resolve-file-media {:id media-id}) (str "file-id=" file-id)))
      (cf/clear-current-media-file-id :workspace file-id)
      (t/is (not (str/includes? (cf/resolve-file-media {:id media-id}) "file-id=")))
      (finally
        (cf/set-current-share-id! nil)
        (cf/clear-current-media-file-id :workspace file-id)))))

(t/deftest public-uri-uses-only-a-configured-alternate-origin
  (let [base    "https://primary.example:8443/penpot"
        origins " https://other.example,\n HTTPS://Alias.Example:443 https://alias.example:9443 "
        resolve (fn [origin]
                  (str (resolve-public-uri base origin (js/btoa origins))))]
    (t/is (= "https://alias.example/penpot/" (resolve "https://alias.example")))
    (t/is (= "https://alias.example:9443/penpot/" (resolve "https://alias.example:9443")))
    (t/is (= "https://primary.example:8443/penpot/" (resolve "https://alias.example:8443")))
    (t/is (= "https://primary.example:8443/penpot/" (resolve "https://primary.example:8443")))
    (t/is (= "https://primary.example:8443/penpot/" (resolve "https://unlisted.example")))))

(t/deftest public-uri-supports-http-and-ipv6-aliases
  (let [base    "https://primary.example/penpot/"
        origins (js/btoa "http://localhost:80 https://[::1]:9443")]
    (t/is (= "http://localhost/penpot/"
             (str (resolve-public-uri base "http://localhost" origins))))
    (t/is (= "https://[::1]:9443/penpot/"
             (str (resolve-public-uri base "https://[::1]:9443" origins))))))

(t/deftest public-uri-ignores-malformed-alternate-origins
  (let [base "https://primary.example/penpot/"]
    (doseq [[origin value] [["https://alias.example" "https://alias.example/"]
                            ["https://alias.example" "https://alias.example?"]
                            ["https://alias.example" "https://alias.example#"]
                            ["https://alias.example" "https://user@alias.example"]
                            ["https://alias.example" "https://alias.example:"]
                            ["https://alias.example" "https://alias.example:65536"]
                            ["https://alias.example" "https://*.example"]
                            ["https://alias.example" "https://alias.example\\"]
                            ["https://alias.example" "https://%61lias.example"]
                            ["https://a.-example" "https://a.-example"]
                            ["https://a.1example" "https://a.1example"]
                            ["http://127.0.0.1" "http://127.1"]
                            ["http://127.0.0.1" "http://0x7f000001"]]]
      (t/is (= base (str (resolve-public-uri base origin (js/btoa value)))) value))
    (t/is (= base (str (resolve-public-uri base "https://alias.example" "%"))))
    (t/is (= base (str (resolve-public-uri base "https://alias.example" nil))))
    (t/is (= "http://localhost:9001/"
             (str (resolve-public-uri nil "http://localhost:9001" nil))))))

(t/deftest devenv-enables-demo-users-by-default
  (t/is (contains? (flags/parse flags/default (apply-devenv-defaults true []))
                   :demo-users)))

(t/deftest devenv-user-can-disable-demo-users
  (t/is (not (contains? (flags/parse flags/default (apply-devenv-defaults true [:disable-demo-users]))
                        :demo-users))))

(t/deftest demo-users-remain-disabled-outside-devenv
  (t/is (not (contains? (flags/parse flags/default (apply-devenv-defaults false []))
                        :demo-users))))

(t/deftest devenv-default-disables-admin-console
  (t/testing "in devenv, without user flags, the admin-console is disabled by default"
    (t/is (not (contains? (flags/parse flags/default (apply-devenv-defaults true []))
                          :admin-console))))
  (t/testing "in devenv, the user can re-enable it with enable-admin-console"
    (t/is (contains? (flags/parse flags/default (apply-devenv-defaults true [:enable-admin-console]))
                     :admin-console)))
  (t/testing "in devenv, the user's disable-admin-console is idempotent"
    (t/is (not (contains? (flags/parse flags/default (apply-devenv-defaults true [:disable-admin-console]))
                          :admin-console))))
  (t/testing "outside devenv, no default is injected and the flags defaults apply"
    (t/is (contains? (flags/parse flags/default (apply-devenv-defaults false []))
                     :admin-console))))
