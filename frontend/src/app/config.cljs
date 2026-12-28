;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.config
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.flags :as flags]
   [app.common.logging :as log]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.common.version :as v]
   [app.util.avatars :as avatars]
   [app.util.extends]
   [app.util.globals :refer [global location]]
   [app.util.navigator :as nav]
   [app.util.object :as obj]
   [app.util.storage :as sto]
   [app.util.timers :as ts]
   [cuerdas.core :as str]))

(set! *assert* js/goog.DEBUG)

;; --- Auxiliar Functions

(def valid-browsers
  #{:chrome :firefox :safari :safari-16 :safari-17 :safari-18 :safari-26 :edge :other})

(def valid-platforms
  #{:windows :linux :macos :other})

(defn- parse-browser
  []
  (let [user-agent (-> (nav/get-user-agent) str/lower)
        check-chrome? (fn [] (str/includes? user-agent "chrom"))
        check-firefox? (fn [] (str/includes? user-agent "firefox"))
        check-edge? (fn [] (str/includes? user-agent "edg"))
        check-safari? (fn [] (str/includes? user-agent "safari"))
        check-safari-16? (fn [] (and (check-safari?) (str/includes? user-agent "version/16")))
        check-safari-17? (fn [] (and (check-safari?) (str/includes? user-agent "version/17")))
        check-safari-18? (fn [] (and (check-safari?) (str/includes? user-agent "version/18")))
        check-safari-26? (fn [] (and (check-safari?) (str/includes? user-agent "version/26")))]
    (cond
      ^boolean (check-edge?)      :edge
      ^boolean (check-chrome?)    :chrome
      ^boolean (check-firefox?)   :firefox
      ^boolean (check-safari-16?) :safari-16
      ^boolean (check-safari-17?) :safari-17
      ^boolean (check-safari-18?) :safari-18
      ^boolean (check-safari-26?) :safari-26
      ^boolean (check-safari?)    :safari
      :else                       :unknown)))

(defn- parse-platform
  []
  (let [user-agent     (str/lower (nav/get-user-agent))
        check-windows? (fn [] (str/includes? user-agent "windows"))
        check-linux?   (fn [] (str/includes? user-agent "linux"))
        check-macos?   (fn [] (str/includes? user-agent "mac os"))]
    (cond
      ^boolean (check-windows?) :windows
      ^boolean (check-linux?)   :linux
      ^boolean (check-macos?)   :macos
      :else            :other)))

(defn- parse-target
  [global]
  (if (some? (obj/get global "document"))
    :browser
    :webworker))

;; --- Compile-time devenv switch
;;
;; Set to true only by the devenv containers (PENPOT_DEVENV=true in
;; docker-compose.main.yml); production builds leave the default. When true,
;; the frontend disables the admin-console and enables demo users by default.
;; User flags in `config.js` parse after these defaults, so they can override them.
(goog-define devenv-mode false)

(defn- apply-devenv-defaults
  "Prepends devenv defaults before user flags, so user flags can override them."
  [devenv? flags]
  (if devenv? (concat [:disable-admin-console :enable-demo-users] flags) flags))

(defn- parse-flags
  [global]
  (let [flags (obj/get global "penpotFlags" "")
        flags (sequence (map keyword) (str/words flags))
        flags (apply-devenv-defaults devenv-mode flags)]
    (flags/parse flags/default flags)))

(defn- parse-version
  [global]
  (-> (obj/get global "penpotVersion")
      (v/parse)))

(defn parse-build-date
  [global]
  (let [date (obj/get global "penpotBuildDate")]
    (if (= date "%buildDate%")
      "unknown"
      date)))

;; --- Compile-time version tag
;;
;; This value is baked into the compiled JS at build time via closure-defines,
;; so it travels with the JS bundle. In contrast, `version-tag` (below) is read
;; at runtime from globalThis.penpotVersionTag which is set by the always-fresh
;; index.html. Comparing the two lets us detect when the browser has loaded
;; stale cached JS files.

(goog-define compiled-version-tag "develop")
(goog-define versioned-assets false)

;; --- Global Config Vars

(def default-theme  "default")
(def default-language "en")

(def themes               (obj/get global "penpotThemes"))

(def build-date           (parse-build-date global))
(def flags                (parse-flags global))
(def target               (parse-target global))
(def browser              (parse-browser))
(def platform             (parse-platform))
(def session-id           (uuid/next))

(def version              (parse-version global))
(def version-tag          (obj/get global "penpotVersionTag"))


(defn stale-build?
  "Returns true when the compiled JS was built with a different version
  tag than the one present in the current index.html. This indicates
  the browser has cached JS from a previous deployment."
  ^boolean
  []
  (not= compiled-version-tag version-tag))

;; --- Throttled reload
;;
;; A generic reload mechanism with loop protection via sessionStorage.
;; Used by both the boot-time stale-build check and the runtime
;; stale-asset error handler.

(def ^:private reload-storage-key "penpot-last-reload-timestamp")
(def ^:private reload-cooldown-ms 30000)

(defn throttled-reload
  "Force a hard page reload unless one was already triggered within the
  last 30 seconds (tracked in sessionStorage). Returns true when a
  reload is initiated, false when suppressed."
  [& {:keys [reason]}]
  (let [now     (ct/now)
        prev-ts (-> (sto/get-item sto/session-storage reload-storage-key)
                    (d/parse-integer))]
    (if (and (some? prev-ts)
             (< (- now prev-ts) reload-cooldown-ms))
      (do
        (log/wrn :hint "reload suppressed (cooldown active)"
                 :reason reason)
        false)
      (do
        (log/wrn :hint "forcing page reload" :reason reason)
        (sto/set-item sto/session-storage reload-storage-key (str now))
        (ts/asap #(.reload ^js location true))
        true))))

(def saas?                (obj/get global "penpotIsSaas" false))
(def terms-of-service-uri (obj/get global "penpotTermsOfServiceURI"))
(def oidc-name            (obj/get global "penpotOIDCName"))
(def privacy-policy-uri   (obj/get global "penpotPrivacyPolicyURI"))
(def flex-help-uri        (obj/get global "penpotGridHelpURI" "https://help.penpot.app/user-guide/flexible-layouts/"))
(def grid-help-uri        (obj/get global "penpotGridHelpURI" "https://help.penpot.app/user-guide/flexible-layouts/"))
(def plugins-list-uri     (obj/get global "penpotPluginsListURI" "https://penpot.app/penpothub/plugins"))
(def plugins-whitelist    (into #{} (obj/get global "penpotPluginsWhitelist" [])))
(def templates-uri        (obj/get global "penpotTemplatesURI" "https://penpot.github.io/penpot-files/"))
(def upload-chunk-size    (obj/get global "penpotUploadChunkSize" (* 1024 1024 25))) ;; 25 MiB

;; We set the current parsed flags under common for make
;; it available for common code without the need to pass
;; the flags all arround on parameters.
(set! app.common.flags/*current* flags)

(defn- normalize-uri
  [uri-str]
  ;; Ensure that the path always ends with "/"; this ensures that
  ;; all path join operations works as expected.
  (u/ensure-path-slash uri-str))

(defn- normalize-trusted-origin
  [value]
  (when-let [[value host]
             (re-matches #"https?://(\[[0-9a-f:.]+\]|[a-z0-9.-]+)(?::[0-9]+)?"
                         (str/lower value))]
    (try
      (let [url (js/URL. value)]
        ;; Do not let URL parsing turn a different host spelling into a
        ;; trusted host, or accept DNS names the backend does not parse.
        (when (and (= host (.-hostname url))
                   (or (str/starts-with? host "[")
                       (re-matches #"[0-9]+(?:\.[0-9]+){3}" host)
                       (re-matches #"[a-z0-9]+(?:[a-z0-9-]*[a-z0-9])?" host)
                       (re-matches #"(?:[a-z0-9]+(?:[a-z0-9-]*[a-z0-9])?\.)*[a-z](?:[a-z0-9-]*[a-z0-9])?\.?" host)))
          (.-origin url)))
      (catch :default _ nil))))

(defn- decode-trusted-origins
  [encoded]
  (when (string? encoded)
    (try
      (into #{} (keep normalize-trusted-origin)
            (str/split (js/atob encoded) #"[ \t\n\r\f\u000b,]+"))
      (catch :default _ nil))))

(defn- resolve-public-uri
  [canonical browser-origin encoded-origins]
  (let [base    (normalize-uri (or canonical browser-origin))
        origins (decode-trusted-origins encoded-origins)]
    (if (contains? origins browser-origin)
      (let [{:keys [scheme host port]} (u/uri browser-origin)]
        (assoc base :scheme scheme :host host :port port))
      base)))

(def public-uri
  (resolve-public-uri (obj/get global "penpotPublicURI")
                      (obj/get location "origin")
                      (obj/get global "penpotTrustedOrigins")))

(def mcp-ws-uri
  (or (some-> (obj/get global "penpotMcpServerURI") u/uri)
      (u/join public-uri "mcp/ws")))

(def rasterizer-uri
  (or (some-> (obj/get global "penpotRasterizerURI") normalize-uri)
      public-uri))

(defn- asset-href
  [base tag versioned? resource]
  (let [path (if versioned?
               (str "js/" tag "/" (subs resource 3))
               resource)
        href (-> base (u/ensure-path-slash) (u/join path) (get :path))]
    (if versioned? href (str href "?version=" tag))))

(defn resolve-asset-href
  [resource]
  (asset-href public-uri
              (if (and versioned-assets (= target :browser))
                compiled-version-tag
                version-tag)
              versioned-assets
              resource))

(def worker-uri
  (resolve-asset-href "js/worker/main.js"))

(def fonts-preview-sprite-uri
  (-> public-uri
      (u/join "fonts/fonts-preview-sprite.svg")
      (str)))

(defn external-feature-flag
  [flag value]
  (let [f (obj/get global "externalFeatureFlag")]
    (when (fn? f)
      (f flag value))))

(defn external-session-id
  []
  (let [f (obj/get global "externalSessionId")]
    (when (fn? f) (f))))

(defn external-context-info
  []
  (let [f (obj/get global "externalContextInfo")]
    (when (fn? f) (f))))

(defn external-notify-register-success
  [profile-id]
  (let [f (obj/get global "externalNotifyRegisterSuccess")]
    (when (fn? f) (f (str profile-id)))))

(defn initialize-external-context-info
  []
  (let [f (obj/get global "initializeExternalConfigInfo")]
    (when (fn? f) (f))))

(defn- get-or-create-event-callbacks-map
  "Return the host-facing Map of event-name → callback(s), creating it
  on globalThis when absent."
  []
  (let [existing (obj/get global "penpotEventCallbacks")]
    (if (instance? js/Map existing)
      existing
      (let [m (js/Map.)]
        (obj/set! global "penpotEventCallbacks" m)
        m))))

(defn add-event-callback
  "Register a callback for a named frontend audit event.

  Hosts (config.js / SaaS shell) call this as
  `globalThis.penpotAddEventCallback(name, fn)`. Multiple callbacks per
  name are kept in registration order."
  [event-name callback]
  (let [m     (get-or-create-event-callbacks-map)
        entry (.get m event-name)]
    (cond
      (nil? entry)
      (.set m event-name #js [callback])

      (array? entry)
      (.push entry callback)

      (fn? entry)
      (.set m event-name #js [entry callback])

      :else
      (.set m event-name #js [callback]))
    nil))

(defn get-event-callbacks
  "Return the callbacks registered for `event-name`, or nil.

  Accepts a single function or a JS array of functions under that name
  on `globalThis.penpotEventCallbacks`."
  [event-name]
  (let [m (obj/get global "penpotEventCallbacks")]
    (when (instance? js/Map m)
      (let [entry (.get m event-name)]
        (cond
          (fn? entry)
          [entry]

          (array? entry)
          (array-seq entry)

          :else
          nil)))))

;; Fallback install when the early `js/event-callbacks.js` stub (loaded
;; before config.js) is missing. Leave a host- or stub-provided function
;; alone so registrations from config.js stay on the same Map.
(when-not (fn? (obj/get global "penpotAddEventCallback"))
  (obj/set! global "penpotAddEventCallback" add-event-callback))

(def mcp-server-url (-> public-uri u/ensure-path-slash (u/join "mcp/stream") str))
(def mcp-help-center-uri "https://help.penpot.app/mcp/")

;; --- Helper Functions

(defn ^boolean check-browser? [candidate]
  (dm/assert! (contains? valid-browsers candidate))
  (if (= candidate :safari)
    (contains? #{:safari :safari-16 :safari-17 :safari-18 :safari-26} browser)
    (= candidate browser)))

(defn ^boolean check-platform? [candidate]
  (dm/assert! (contains? valid-platforms candidate))
  (= candidate platform))

(defn resolve-profile-photo-url
  [{:keys [photo-id fullname name color] :as profile}]
  (if (nil? photo-id)
    (avatars/generate {:name (or fullname name) :color color})
    (dm/str (u/join public-uri "assets/by-id/" photo-id))))

(defn resolve-team-photo-url
  [{:keys [photo-id name] :as team}]
  (if (nil? photo-id)
    (avatars/generate {:name name})
    (dm/str (u/join public-uri "assets/by-id/" photo-id))))

(defn resolve-media
  [id]
  (dm/str (u/join public-uri "assets/by-id/" (str id))))

;; Current share-id for asset URL building. The share-link viewer sets
;; this in `app.main.data.viewer/initialize` so every caller of
;; `resolve-file-media` (inspector, code panel, image previews,
;; code generators, etc.) automatically receives a share-id without
;; having to thread it through every call site. Workspace callers
;; leave the share-id nil.
(defonce ^:private ^{:doc "Active share-id used by `resolve-file-media`."
                     :dynamic true}
  current-share-id
  nil)

(defn set-current-share-id!
  "Set the share-id used by `resolve-file-media`. Pass `nil` to clear it
  (e.g. when leaving the viewer)."
  [share-id]
  (set! current-share-id share-id))

(defonce ^:private ^:dynamic current-media-context nil)

(defn set-current-media-file-id
  [scope file-id]
  (set! current-media-context [scope file-id]))

(defn clear-current-media-file-id
  [scope file-id]
  (when (= current-media-context [scope file-id])
    (set! current-media-context nil)))

(defn resolve-file-media
  ([media]
   (resolve-file-media media false))
  ([{:keys [id data-uri] :as media} thumbnail?]
   (or data-uri
       (dm/str
        (cond-> (u/join public-uri "assets/by-file-media-id/")
          (true? thumbnail?) (u/join (dm/str id "/thumbnail"))
          (false? thumbnail?) (u/join (dm/str id))
          (some? current-share-id) (u/add-query-param :share-id (str current-share-id))
          (some? current-media-context) (u/add-query-param :file-id (str (second current-media-context))))))))

(defn resolve-href
  [resource]
  (let [href (-> public-uri
                 (u/ensure-path-slash)
                 (u/join resource)
                 (get :path))]
    (str href "?version=" version-tag)))
