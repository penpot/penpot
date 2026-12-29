;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.router
  (:refer-clojure :exclude [resolve])
  (:require
   [app.common.data.macros :as dm]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.event :as ev]
   [app.util.browser-history :as bhistory]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [app.util.timers :as ts]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

;; --- Router API

;; Query-string routing: `router` is the set of enabled route names
;; (see `app.main.ui.routes/routes`). The `screen` query param carries
;; the route name; every other param travels as a plain query param.

(def ^:private history-path-prefix
  "The application base path. The history token is the query string
  appended to it; the path never carries the token."
  (:path cf/public-uri))

(defn create
  [routes]
  routes)

(defn resolve
  "Build the history token (`?screen=<name>&params`) for a route.
  Returns nil when the route id is not enabled."
  ([router id]
   (resolve router id {}))
  ([router id params]
   (when (contains? router id)
     ;; The target screen always wins: callers often forward the
     ;; current query params (which carry the previous screen).
     (let [params  (dissoc params :screen)
           section (:section params)
           params  (dissoc params :section)
           query   (u/map->query-string
                    (into {:screen (name id)} params))]
       (if (some? section)
         ;; A `&section=` that follows another query param is decoded as
         ;; `§ion=` by tools that decode HTML entities, which breaks
         ;; copied links and address-bar URLs (#13632, #13742). Leading
         ;; with `section` keeps that sequence out of the URL; the
         ;; viewer reads query params by name, so their order is
         ;; irrelevant to it.
         (str "?" (u/map->query-string {:section section}) "&" query)
         (str "?" query))))))

(defn resolve-uri
  "Build the absolute URL string for a route under `cf/public-uri`."
  [router id params]
  (when-let [token (resolve router id params)]
    (dm/str cf/public-uri "?" (subs token 1))))

(defn initialize-router
  [routes]
  (ptk/reify ::initialize-router
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :router (create routes)))))

(defn encode-url
  [url]
  (js/encodeURIComponent url))

;; --- Navigate (Event)

(defn get-query-param
  "Safely extracts a scalar value for a query param key from a params
  map. When the same key appears multiple times in a URL,
  query-string->map returns a vector for that key; this function
  always returns a single (last) element in that case, so downstream
  consumers such as parse-long always receive a plain string or nil."
  [params k]
  (let [v (get params k)]
    (if (sequential? v) (peek v) v)))

(defn match
  "Given the enabled routes and the current history token (the query
  string, `?screen=<name>&params`), return a match shaped like the old
  reitit one (`:data/:name`, `:params/:query`, `:query-params`).
  Return nil when there is no usable `screen`."
  [router token]
  (let [query        (if (str/starts-with? (or token "") "?")
                       (subs token 1)
                       (or token ""))
        query-params (u/query-string->map query)
        screen       (some-> (get-query-param query-params :screen) keyword)]
    (when (contains? router screen)
      {:data {:name screen}
       :params {:path {} :query query-params}
       :query-params query-params})))

(defn navigated
  [match send-event-info?]
  (ptk/reify ::navigated
    IDeref
    (-deref [_] match)

    ptk/WatchEvent
    (watch [_ _ _]
      (when send-event-info?
        (let [route   (dm/get-in match [:data :name])
              params  (get match :query-params)
              viewer? (= :viewer route)
              team-id (when-not viewer? (some-> (:team-id params) uuid/parse*))
              params  (dissoc params :share-id :team-id)]
          (rx/of (ev/event
                  (cond-> (assoc params ::ev/name "navigate" :route (name route))
                    team-id (assoc :team-id team-id)))))))

    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (assoc :route match)
          (dissoc :exception)))))

(defn navigate
  [id params & {:keys [::replace ::new-window] :as options}]
  (ptk/reify ::navigate
    IDeref
    (-deref [_]
      {:id id
       :params params
       :options options})

    ptk/EffectEvent
    (effect [_ state _]
      (let [router (:router state)
            path   (resolve router id params)]

        (if ^boolean new-window
          (let [name   (or (::window-name options) "_blank")
                uri    (assoc cf/public-uri :query (some-> path (subs 1)))]
            (dom/open-new-window uri name nil))
          (ts/asap
           #(if ^boolean replace
              (bhistory/replace-token! history-path-prefix path)
              (bhistory/set-token! history-path-prefix path))))))))

(defn assign-exception
  [error]
  (ptk/reify ::assign-exception
    ptk/UpdateEvent
    (update [_ state]
      (if (nil? error)
        (dissoc state :exception)
        (assoc state :exception error)))))

(defn nav
  ([id] (navigate id nil))
  ([id params] (navigate id params))
  ([id params & {:as options}]
   (navigate id params options)))

(defn lookup-name
  [state]
  (dm/get-in state [:route :data :name]))

;; FIXME: rename to lookup-params
(defn get-params
  [state]
  (dm/get-in state [:route :params :query]))

(defn nav-back
  []
  (ptk/reify ::nav-back
    ptk/EffectEvent
    (effect [_ _ _]
      (ts/asap dom/browser-back))))

(defn nav-back-local
  "Navigate back only if the previous page is in penpot app."
  []
  (let [location (.-location js/document)
        referrer (u/uri (.-referrer js/document))]
    (when (or (nil? (:host referrer))
              (= (.-hostname location) (:host referrer)))
      (nav-back))))

(defn nav-root
  "Navigate to the root page."
  []
  (ptk/reify ::nav-root
    ptk/EffectEvent
    (effect [_ _ _]
      (set! (.-href globals/location) "/"))))

(defn reload
  [force?]
  (ptk/reify ::reload
    ptk/EffectEvent
    (effect [_ _ _]
      (ts/asap (partial dom/reload-current-window force?)))))

(defn nav-raw
  "Navigate to a raw URL, out of the router.

   The destination is exposed through `@event`, like `navigate` does, so
   listeners and tests can tell where the user is being sent."
  [& {:keys [href uri] :as props}]
  (ptk/reify ::nav-raw
    IDeref
    (-deref [_] props)

    ptk/EffectEvent
    (effect [_ _ _]
      (cond
        (string? uri)
        (.replace globals/location uri)

        (string? href)
        (set! (.-href globals/location) href)))))

(defn get-current-href
  []
  (.-href globals/location))

(defn token->query-string
  "The query string of `token`, without the `?` that separates it from the
  path. The history token is `location.search`, so it carries that delimiter;
  a query string does not, and this is what the organization SSO RPC takes: the
  server joins it under its own public URI and puts the separator back."
  [token]
  (let [token (or token "")]
    (if (str/starts-with? token "?")
      (subs token 1)
      token)))

(defn token->url
  "Build the absolute URL for a route token under `cf/public-uri`. Accepts
  the token in either shape: with its leading `?` or as a bare query string.
  A blank token lands on the public URI, without a trailing separator."
  [token]
  (let [query-string (token->query-string token)]
    (if (str/blank? query-string)
      (str cf/public-uri)
      (str cf/public-uri "?" query-string))))

(defn get-current-token
  "Return the current history token: the query string that carries the route,
  with the leading `?` that separates it from the path. The application
  concatenates it over the base path, so it keeps the delimiter; use
  `get-current-query-string` for the value the SSO flow sends to the backend.
  The server builds the destination URL out of that one, so the client never
  chooses the origin of it."
  []
  (bhistory/get-token))

(defn get-current-query-string
  "The query string of the current route (see `token->query-string`)."
  []
  (token->query-string (get-current-token)))

;; --- History API

;; Check the urls to see if we need to send the navigated event.
;; If two query strings select the same screen we only send the event
;; when there is a change in the parameters `screen`, `file-id`,
;; `page-id` or `team-id`
(defn- send-event-info?
  [old-url new-url]
  (let [params [:screen :file-id :page-id :team-id]
        new-params (-> (u/uri new-url) :query u/query-string->map (select-keys params))
        old-params (-> (u/uri old-url) :query u/query-string->map (select-keys params))]
    (not= new-params old-params)))

(defn initialize-history
  [on-change]
  (ptk/reify ::initialize-history
    ptk/EffectEvent
    (effect [_ state stream]
      (let [stopper (rx/filter (ptk/type? ::initialize-history) stream)
            router  (:router state)]
        (ts/schedule #(on-change router (bhistory/get-token) true))
        (->> (rx/concat
              (rx/of nil nil)
              bhistory/token-changes)
             (rx/buffer 2 1)
             (rx/take-until stopper)
             (rx/subs!
              (fn [[old-url new-url]]
                (when (some? new-url)
                  (let [send? (or (nil? old-url) (send-event-info? old-url new-url))]
                    (on-change router new-url send?))))))))))
