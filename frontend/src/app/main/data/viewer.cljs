;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.viewer
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.features :as cfeat]
   [app.common.files.changes :as cpc]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.logic.tokens-propagation :as cltp]
   [app.common.logic.tokens-resolution :as ctr]
   [app.common.schema :as sm]
   [app.common.transit :as t]
   [app.common.types.file :as ctf]
   [app.common.types.page :as ctp]
   [app.common.types.shape-tree :as ctt]
   [app.common.types.shape.interactions :as ctsi]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.comments :as dcmt]
   [app.main.data.common :as dcm]
   [app.main.data.event :as ev]
   [app.main.data.fonts :as df]
   [app.main.data.helpers :as dsh]
   [app.main.data.notifications :as ntf]
   [app.main.features :as features]
   [app.main.features.pointer-map :as fpmap]
   [app.main.fonts :as fonts]
   [app.main.render-viewer-wasm :as rwv]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.reader-texts :as rtx]
   [app.util.globals :as ug]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]
   [promesa.core :as p]))

;; --- Local State Initialization

(def ^:private
  default-local-state
  {:zoom 1
   :fullscreen? false
   :chrome-hidden? false
   :interactions-mode :show-on-click
   :show-interactions false
   :comments-mode :all
   :comments-show :unresolved
   :selected #{}
   :collapsed #{}
   :hover nil
   :share-id ""})

(declare fetch-comment-threads)
(declare fetch-bundle)
(declare bundle-fetched)
(declare resolve-token-values)
(declare zoom-to-fill)
(declare zoom-to-fit)

(def ^:private
  schema:initialize
  [:map {:title "initialize"}
   [:file-id ::sm/uuid]
   [:share-id {:optional true} [:maybe ::sm/uuid]]
   [:page-id {:optional true} [:maybe ::sm/uuid]]])

(defn initialize
  [{:keys [file-id share-id] :as params}]
  (dm/assert!
   "expected valid params"
   (sm/check schema:initialize params))

  (ptk/reify ::initialize
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (assoc :current-file-id file-id)
          (assoc :current-share-id share-id)
          (update :viewer-local
                  (fn [lstate]
                    (if (nil? lstate)
                      default-local-state
                      lstate)))
          (assoc-in [:viewer-local :share-id] share-id)
          ;; Hiding the chrome is a way of looking at this viewer visit,
          ;; not a preference: every visit starts with the interface on.
          (assoc-in [:viewer-local :chrome-hidden?] false)
          (update :comments-local dcmt/merge-persisted-filters)))

    ptk/WatchEvent
    (watch [_ state _]
      (rx/of (fetch-bundle (d/without-nils params))
             ;; Only fetch threads for logged-in users
             (when (some? (:profile state))
               (fetch-comment-threads params))
             (when (:share-id params)
               (rx/of (ev/event {::ev/name "shared-prototipe-visited"})))))
    ptk/EffectEvent
    (effect [_ _ _]
      ;; Set the window name, the window name is used on inter-tab
      ;; navigation; in other words: when a user opens a tab with a
      ;; name, if there are already opened tab with that name, the
      ;; browser just focus the opened tab instead of creating new
      ;; tab.
      (let [name (str "viewer-" file-id)]
        (unchecked-set ug/global "name" name))
      ;; Make every `cf/resolve-file-media` call (inspector, code panel,
      ;; image previews, ...) share-link aware for the lifetime of this
      ;; viewer. Cleared by `finalize` below.
      (cf/set-current-share-id! share-id)
      (cf/set-current-media-file-id :viewer file-id))))

(defn finalize
  [{:keys [file-id]}]
  (ptk/reify ::finalize
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state :viewer))
    ptk/EffectEvent
    (effect [_ _ _]
      (cf/set-current-share-id! nil)
      (cf/clear-current-media-file-id :viewer file-id))))

;; --- Data Fetching

(def ^:private
  schema:fetch-bundle
  [:map {:title "fetch-bundle"}
   [:page-id {:optional true} ::sm/uuid]
   [:file-id ::sm/uuid]
   [:share-id {:optional true} ::sm/uuid]])

(defn resolve-viewer-fragment
  "Resolves one pointer-mapped entry of the view-only bundle into a
  [key data] pair. Thin wrapper over the shared `fpmap/resolve-pointer`
  with share-link scoping; see it for the failure contract."
  [file-id share-id entry]
  (fpmap/resolve-pointer file-id share-id entry))

(defn- page-placeholder
  "The page `id` of a pointer-mapped file before its fragment is fetched:
  its id and `name`, with the `pointer` to the fragment in its metadata."
  [id pointer name]
  (with-meta {:id id :name name} {::fragment pointer}))

(defn- page-fragment
  "The pointer to the fragment of `page` when it is a placeholder."
  [page]
  (::fragment (meta page)))

(defn- fetch-bundle
  [{:keys [file-id share-id] :as params}]

  (dm/assert!
   "expected valid params"
   (sm/check schema:fetch-bundle params))

  (ptk/reify ::fetch-bundle
    ptk/WatchEvent
    (watch [_ _ _]
      (let [;; NOTE: in viewer we don't have access to the team when
            ;; user is not logged-in, so we can't know which features
            ;; are active from team, so in this case it is necesary
            ;; report the whole set of supported features instead of
            ;; the enabled ones.
            features cfeat/supported-features
            params'  (cond-> {:file-id file-id
                              :features features
                              :include-deleted-libraries true}
                       (uuid? share-id)
                       (assoc :share-id share-id))

            resolve  (partial resolve-viewer-fragment file-id share-id)]

        (->> (rp/cmd! :get-view-only-bundle params')
             (rx/mapcat
              (fn [{:keys [page-names] :as bundle}]
                (let [shown-id (or (:page-id params) (-> bundle :file :data :pages first))]
                  (->> (rx/from (-> bundle :file :data :pages-index seq))
                       (rx/merge-map
                        (fn [[id page :as kp]]
                          (cond
                            (not (t/pointer? page)) (rx/of kp)
                            (= id shown-id)         (resolve kp)
                            :else                   (rx/of [id (page-placeholder id page (get page-names id))]))))
                       (rx/reduce conj {})
                       (rx/map (fn [pages-index]
                                 (update-in bundle [:file :data] assoc :pages-index pages-index)))))))
             (rx/mapcat
              (fn [bundle]
                (->> (rx/from (-> bundle :file :data seq))
                     (rx/merge-map
                      (fn [[_ object :as kp]]
                        (if (t/pointer? object)
                          (resolve kp)
                          (rx/of kp))))
                     (rx/reduce conj {})
                     (rx/map (fn [data]
                               (update bundle :file assoc :data data))))))
             (rx/mapcat
              (fn [{:keys [permissions libraries] :as bundle}]
                (if (= :membership (:type permissions))
                  (->> (rx/from libraries)
                       (rx/merge-map (partial fpmap/resolve-linked-library file-id))
                       (rx/reduce conj [])
                       (rx/map #(assoc bundle :libraries %)))
                  (rx/of bundle))))
             (rx/mapcat
              (fn [{:keys [fonts team] :as bundle}]
                (rx/concat
                 (rx/of (df/fonts-fetched fonts)
                        (features/initialize (:features team)))
                 ;; The page holds the values of its tokens before the
                 ;; viewer shows it
                 (->> (resolve-token-values bundle (:page-id params))
                      (rx/map #(bundle-fetched (merge % params))))))))))))

(declare go-to-frame)
(declare go-to-frame-by-index)
(declare go-to-frame-auto)

(defn- viewer-page
  "The page `page-id` of `file` with the frames the viewer shows."
  [file page-id]
  (let [page       (get-in file [:data :pages-index page-id])
        ;; Sorted once: the frames are the ones not hidden in the viewer
        all-frames (ctt/get-viewer-frames (:objects page) {:all-frames? true})]
    (assoc page
           :frames (into [] (remove :hide-in-viewer) all-frames)
           :all-frames all-frames)))

(defn- apply-changes-viewer
  "Applies local changes to the current viewer page."
  [current-page? changes]
  (ptk/reify ::apply-changes-viewer
    ptk/UpdateEvent
    (update [_ state]
      (if (current-page? state)
        (let [file  (-> (dm/get-in state [:viewer :file])
                        (update :data cpc/process-changes changes false))
              pages (reduce (fn [pages page-id]
                              (update pages page-id merge (viewer-page file page-id)))
                            (dm/get-in state [:viewer :pages])
                            (into #{} (keep :page-id) changes))]
          (-> state
              (assoc-in [:viewer :file] file)
              (assoc-in [:viewer :pages] pages)))
        state))))

(defn layout-changes
  "Changes that set the shapes of `page-id` from `objects` to the ones of
  `objects'` that differ, as derived values."
  [objects objects' page-id]
  (into []
        (keep (fn [[id shape']]
                (let [shape (get objects id)]
                  (when (and (some? shape) (not= shape shape'))
                    {:type :mod-obj
                     :id id
                     :page-id page-id
                     :operations
                     (into []
                           (keep (fn [attr]
                                   (let [value (get shape' attr)]
                                     (when (not= (get shape attr) value)
                                       {:type :set
                                        :attr attr
                                        :val value
                                        :ignore-touched true
                                        :ignore-geometry true}))))
                           (distinct (concat (keys shape) (keys shape'))))}))))
        objects'))

(defn- with-viewer-renderer
  "Observable of the result of `layout`, a function that returns an
  observable, run on a temporary renderer of the viewer while
  `(current?)`, or of nil when it can't run."
  [current? layout]
  (rx/from
   (rwv/with-temporary-renderer
     64 64 current?
     (fn [_ _]
       (p/create
        (fn [resolve reject]
          (rx/subs! resolve reject (layout))))))))

(defn update-page-position-data
  "Event that lays out the texts of the page without position data, set
  to the values of their tokens without being measured: the ones that grow
  with their content are resized to it, with the layouts that hold them,
  and they all get their position data. Without the renderer the texts
  take the position data they had, moved with their box. The result applies
  only while the viewer still shows the page."
  [file-id page-id]
  (ptk/reify ::update-page-position-data
    ptk/WatchEvent
    (watch [_ state stream]
      ;; Fallback matches the viewer UI when the URL omits page-id.
      (let [page-id  (or page-id
                         (-> (dsh/lookup-file-data state file-id)
                             :pages
                             first))
            page     (dsh/lookup-page state file-id page-id)
            objects  (:objects page)
            share-id (:current-share-id state)

            current-page?
            (fn [state]
              (let [params (rt/get-params state)]
                (and (= :viewer (rt/lookup-name state))
                     (= share-id (uuid/parse* (rt/get-query-param params :share-id)))
                     (= file-id (uuid/parse* (rt/get-query-param params :file-id)))
                     (= page-id (uuid/parse* (rt/get-query-param params :page-id)))
                     (identical? objects (dsh/lookup-page-objects state file-id page-id)))))]

        (if (d/not-empty? (rtx/texts-without-position-data objects))
          (->> (rtx/layout-reader-texts @wasm.api/module
                                        objects
                                        (::stale-position-data page)
                                        (partial with-viewer-renderer #(current-page? @st/state)))
               (rx/mapcat
                (fn [objects']
                  (let [changes (layout-changes objects objects' page-id)]
                    (if (d/not-empty? changes)
                      (rx/of (apply-changes-viewer current-page? changes))
                      (rx/empty)))))
               ;; The renderer lays out one page at a time
               (rx/take-until (rx/filter (ptk/type? ::update-page-position-data) stream)))
          (rx/empty))))))

(defn- set-token-values
  "`data`, the data of the file, with the out of date shapes of `page-id`
  set to `resolved`, the resolved values of their tokens. The page keeps
  the position data its texts lose (`cltp/dropped-position-data`)."
  [data page-id resolved]
  (if (contains? (:pages-index data) page-id)
    (update-in data [:pages-index page-id]
               (fn [page]
                 (let [objects (cltp/correct-objects page resolved @fonts/fontsdb)
                       ;; Shown when the renderer can't lay out the texts
                       stale   (cltp/dropped-position-data (:objects page) objects)]
                   (cond-> (assoc page :objects objects)
                     (seq stale) (assoc ::stale-position-data stale)))))
    data))

(defn resolve-token-values
  "Observable of `bundle` with the shapes of `page-id`, or of its first
  page, set to the current values of their tokens: the tokens it carries,
  resolved. The bundle keeps them in `:resolved-tokens` for the other
  pages."
  [{:keys [tokens] :as bundle} page-id]
  (let [page-id (or page-id (first (get-in bundle [:file :data :pages])))]
    (->> (rx/from (ctr/resolve-for-reader tokens
                                          {:tokenscript? (contains? cf/flags :tokenscript)
                                           :base-font-size (ctf/get-base-font-size (get-in bundle [:file :data]))}))
         (rx/map (fn [resolved]
                   (-> bundle
                       (update-in [:file :data] set-token-values page-id resolved)
                       (assoc :resolved-tokens resolved)))))))

(defn- prepare-page
  "`state` with the page `page-id` of the viewer ready to show: its shapes
  set to the current values of their tokens and its frames, when the file
  has it and it isn't yet."
  [state page-id]
  (let [file (dm/get-in state [:viewer :file])]
    (if (or (contains? (dm/get-in state [:viewer :pages]) page-id)
            (not (contains? (dm/get-in file [:data :pages-index]) page-id)))
      state
      (let [file (update file :data set-token-values page-id
                         (dm/get-in state [:viewer :resolved-tokens]))]
        (-> state
            (assoc-in [:viewer :file] file)
            (assoc-in [:files (:id file)] file)
            (assoc-in [:viewer :pages page-id] (viewer-page file page-id)))))))

(defn- page-shown
  "Events that follow showing a page: the zoom, the position of its texts
  and its frame, from the route."
  [state]
  (let [qparams  (dm/get-in state [:route :query-params])
        index    (some-> (rt/get-query-param qparams :index) parse-long)
        frame-id (some-> (:frame-id qparams) uuid/parse)
        page-id  (some-> (rt/get-query-param qparams :page-id) uuid/parse)
        file-id  (some-> (rt/get-query-param qparams :file-id) uuid/parse)]
    (rx/of (case (:zoom qparams)
             "fit" zoom-to-fit
             "fill" zoom-to-fill
             nil)
           (update-page-position-data file-id page-id)
           (cond
             (some? frame-id) (go-to-frame frame-id)
             (some? index) (go-to-frame-by-index index)
             :else (go-to-frame-auto)))))

(declare show-page)

(defn- page-fetched
  "Event that keeps `page`, the fetched fragment of the page `page-id`,
  and shows it when the route still asks for it (`params` of `show-page`)."
  [page-id page params]
  (ptk/reify ::page-fetched
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id (dm/get-in state [:viewer :file :id])
            path    [:data :pages-index page-id]]
        (if (page-fragment (get-in state (into [:viewer :file] path)))
          (-> state
              (assoc-in (into [:viewer :file] path) page)
              (d/update-in-when [:files file-id] assoc-in path page))
          state)))

    ptk/WatchEvent
    (watch [_ state _]
      (let [route-id (some-> (rt/get-query-param (dm/get-in state [:route :query-params]) :page-id)
                             uuid/parse)]
        (when (= route-id (:page-id params))
          (rx/of (show-page params)))))))

(defn show-page
  "Event that shows the page `page-id` of the loaded file, or its first
  one. A page of a pointer-mapped file is fetched the first time it is
  shown; the others are prepared here, without fetching the file again."
  [{:keys [page-id share-id] :as params}]
  (let [shown-id #(or page-id (first (dm/get-in % [:viewer :file :data :pages])))
        fragment #(page-fragment (dm/get-in % [:viewer :file :data :pages-index (shown-id %)]))]
    (ptk/reify ::show-page
      ptk/UpdateEvent
      (update [_ state]
        (if (fragment state)
          state
          (-> (prepare-page state (shown-id state))
              (assoc-in [:viewer :page-id] page-id))))

      ptk/WatchEvent
      (watch [_ state _]
        (if-let [pointer (fragment state)]
          (->> (resolve-viewer-fragment (:current-file-id state) share-id [(shown-id state) pointer])
               (rx/map (fn [[id page]] (page-fetched id page params))))
          (rx/merge
           (page-shown state)
           ;; Only fetch threads for logged-in users
           (if (some? (:profile state))
             (rx/of (fetch-comment-threads (assoc params :file-id (:current-file-id state)
                                                  :share-id share-id)))
             (rx/empty))))))))

(def ^:private decoded-page-ref-re
  ;; A page uuid, optionally followed by `&section=` decoded as the HTML
  ;; entity `&sect;` (`§`)
  #"^([0-9a-fA-F-]{36})(?:§ion=(interactions|inspect|comments))?")

(defn- parse-decoded-page-ref
  "Reads a `page-id` query value that is not a uuid. A shared link
  whose `&section=` was decoded to `§ion=` keeps the page uuid at the
  start of the value and the section after it. Returns
  `{:page-id uuid :section string-or-nil}`, or nil."
  [value]
  (when-let [[_ page-id section] (re-find decoded-page-ref-re value)]
    (when-let [page-id (uuid/parse* page-id)]
      {:page-id page-id :section section})))

(defn bundle-fetched
  "Event that keeps the fetched `bundle` with the frames of the page it
  shows, `page-id` or the first one; the other pages are fetched, when the
  file is pointer-mapped, and prepared when they are shown (`show-page`)."
  [{:keys [project file team share-links libraries users permissions thumbnails page-id resolved-tokens] :as bundle}]
  (let [shown-id (or page-id (first (dm/get-in file [:data :pages])))
        pages    (if (contains? (dm/get-in file [:data :pages-index]) shown-id)
                   {shown-id (viewer-page file shown-id)}
                   {})]

    (ptk/reify ::bundle-fetched
      ptk/UpdateEvent
      (update [_ state]
        (let [team-id (:id team)
              team    (assoc team :members users)]
          (-> state
              (assoc :share-links share-links)
              (assoc :current-team-id team-id)
              (assoc :teams {team-id team})
              (assoc :files (-> (d/index-by :id libraries)
                                (assoc (:id file) file)))
              (assoc :viewer {:libraries (d/index-by :id libraries)
                              :users (d/index-by :id users)
                              :permissions permissions
                              :project project
                              :pages pages
                              ;; The page of the route, nil until it names one
                              :page-id page-id
                              :resolved-tokens resolved-tokens
                              :thumbnails thumbnails
                              :file file}))))

      ptk/WatchEvent
      (watch [_ state _]
        (let [qparams        (dm/get-in state [:route :query-params])
              raw-page-id    (rt/get-query-param qparams :page-id)
              page-id        (some-> raw-page-id uuid/parse*)
              recovered      (when (nil? page-id)
                               (some-> raw-page-id parse-decoded-page-ref))
              target-page-id (or (:page-id recovered)
                                 (-> file :data :pages first))]
          (if (and (nil? page-id) (some? target-page-id))
            ;; Every viewer event reads the page from the route, so a URL
            ;; without a valid page-id is replaced by one naming the
            ;; recovered page, or the first page; the viewer then shows it
            ;; (`show-page`).
            (rx/of (rt/nav :viewer
                           (cond-> (assoc (rt/get-params state) :page-id target-page-id)
                             (:section recovered)
                             (assoc :section (:section recovered)))
                           {::rt/replace true}))
            (page-shown state)))))))

(defn fetch-comment-threads
  [{:keys [file-id page-id share-id] :as params}]
  (letfn [(fetched [data state]
            (->> data
                 (filter #(= page-id (:page-id %)))
                 (d/index-by :id)
                 (assoc state :comment-threads)))
          (on-error [cause]
            (let [{:keys [type]} (ex-data cause)]
              (if (or (= :authentication type)
                      (= :not-found type))
                (rx/empty)
                (rx/throw cause))))]

    (ptk/reify ::fetch-comment-threads
      ptk/WatchEvent
      (watch [_ _ _]
        (->> (rp/cmd! :get-comment-threads {:file-id file-id :share-id share-id})
             (rx/map #(partial fetched %))
             (rx/catch on-error))))))

(defn refresh-comment-thread
  [{:keys [id file-id] :as thread}]
  (letfn [(fetched [thread state]
            (assoc-in state [:comment-threads id] thread))]
    (ptk/reify ::refresh-comment-thread
      ptk/WatchEvent
      (watch [_ _ _]
        (->> (rp/cmd! :get-comment-thread {:file-id file-id :id id})
             (rx/map #(partial fetched %)))))))

(defn fetch-comments
  [{:keys [thread-id]}]
  (assert (uuid? thread-id))
  (letfn [(fetched [comments state]
            (update state :comments assoc thread-id (d/index-by :id comments)))]
    (ptk/reify ::retrieve-comments
      ptk/WatchEvent
      (watch [_ _ _]
        (->> (rp/cmd! :get-comments {:thread-id thread-id})
             (rx/map #(partial fetched %)))))))

;; --- Zoom Management

(def update-zoom-querystring
  (ptk/reify ::update-zoom-querystring
    ptk/WatchEvent
    (watch [_ state _]
      (let [zoom-type (get-in state [:viewer-local :zoom-type])
            params    (rt/get-params state)
            current   (rt/get-query-param params :zoom)
            expected  (some-> zoom-type name)]
        ;; Zoom is view state: mirror it into the URL, replacing the history
        ;; entry, only when the query string does not already describe it.
        (when (not= current expected)
          (rx/of (rt/nav :viewer
                         (if (some? zoom-type)
                           (assoc params :zoom zoom-type)
                           (dissoc params :zoom))
                         {::rt/replace true})))))))

(def increase-zoom
  (ptk/reify ::increase-zoom
    ptk/UpdateEvent
    (update [_ state]
      (let [increase #(min (* % 1.3) 200)]
        (-> state
            (update-in  [:viewer-local :zoom] (fnil increase 1))
            (d/dissoc-in  [:viewer-local :zoom-type]))))))

(def decrease-zoom
  (ptk/reify ::decrease-zoom
    ptk/UpdateEvent
    (update [_ state]
      (let [decrease #(max (/ % 1.3) 0.01)]
        (-> state
            (update-in [:viewer-local :zoom] (fnil decrease 1))
            (d/dissoc-in  [:viewer-local :zoom-type]))))))

(def reset-zoom
  (ptk/reify ::reset-zoom
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (assoc-in  [:viewer-local :zoom] 1)
          (d/dissoc-in  [:viewer-local :zoom-type])))))

(def zoom-to-fit
  (ptk/reify ::zoom-to-fit
    ptk/UpdateEvent
    (update [_ state]
      (let [params (rt/get-params state)
            page-id (some-> (:page-id params) uuid/parse)
            index   (some-> (rt/get-query-param params :index) parse-long)

            frames  (dm/get-in state [:viewer :pages page-id :frames])
            index   (min (or index 0) (max 0 (dec (count frames))))
            srect   (-> (get frames index)
                        (get :selrect))
            osize   (dm/get-in state [:viewer-local :viewport-size])]
        ;; a page without boards has nothing to fit
        (if (some? srect)
          (let [wdiff   (/ (:width osize) (:width srect))
                hdiff   (/ (:height osize) (:height srect))
                minzoom (min wdiff hdiff)]
            (-> state
                (assoc-in  [:viewer-local :zoom] minzoom)
                (assoc-in  [:viewer-local :zoom-type] :fit)))
          state)))

    ptk/WatchEvent
    (watch [_ _ _] (rx/of update-zoom-querystring))))

(def zoom-to-fill
  (ptk/reify ::zoom-to-fill
    ptk/UpdateEvent
    (update [_ state]

      (let [params (rt/get-params state)
            page-id (some-> (:page-id params) uuid/parse)
            index   (some-> (rt/get-query-param params :index) parse-long)

            frames  (dm/get-in state [:viewer :pages page-id :frames])
            index   (min (or index 0) (max 0 (dec (count frames))))
            srect   (-> (get frames index)
                        (get :selrect))

            osize   (dm/get-in state [:viewer-local :viewport-size])]
        ;; a page without boards has nothing to fill
        (if (some? srect)
          (let [wdiff   (/ (:width osize) (:width srect))
                hdiff   (/ (:height osize) (:height srect))
                maxzoom (max wdiff hdiff)]
            (-> state
                (assoc-in  [:viewer-local :zoom] maxzoom)
                (assoc-in  [:viewer-local :zoom-type] :fill)))
          state)))

    ptk/WatchEvent
    (watch [_ _ _] (rx/of update-zoom-querystring))))

(def toggle-zoom-style
  (ptk/reify ::toggle-zoom-style
    ptk/WatchEvent
    (watch [_ state _]
      (let [zoom-type (get-in state [:viewer-local :zoom-type])]
        (if (= zoom-type :fit)
          (rx/of zoom-to-fill)
          (rx/of zoom-to-fit))))))

(def toggle-fullscreen
  (ptk/reify ::toggle-fullscreen
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:viewer-local :fullscreen?] not))))

(defn exit-fullscreen
  []
  (ptk/reify ::exit-fullscreen
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:viewer-local :fullscreen?] false))))

;; The "chrome" is everything the viewer puts around the frames: the top
;; bar, the previous/next buttons, the bottom bar with the reset button
;; and the frame counter, and the thumbnails panel. Hiding it is not the
;; same as `fullscreen`: it never touches the browser fullscreen API, so
;; the viewport keeps exactly the size of the browser window.

(def ^:private chrome-hidden-hint-timeout 2500)

(defn- inspect-section?
  "The inspect section brings its own panels and shows no chrome, so
  hiding it there would flip the state with nothing to hide."
  [state]
  (= "inspect" (get-in state [:route :query-params :section])))

(def toggle-chrome-hidden
  (ptk/reify ::toggle-chrome-hidden
    ptk/UpdateEvent
    (update [_ state]
      (if (inspect-section? state)
        state
        (-> state
            (update-in [:viewer-local :chrome-hidden?] (fnil not false))
            ;; The thumbnails panel is part of the chrome, and the only way
            ;; to open it is the top bar we are hiding.
            (assoc-in [:viewer-local :show-thumbnails] false))))

    ptk/WatchEvent
    (watch [_ state _]
      (if (and (not (inspect-section? state))
               (get-in state [:viewer-local :chrome-hidden?]))
        (rx/of (ntf/info (tr "viewer.interface-hidden-hint")
                         {:timeout chrome-hidden-hint-timeout}))
        (rx/empty)))))

(def show-chrome
  "Bring the chrome back. A no-op when it is already visible or the
   section shows no chrome, so binding it to `escape` cannot interfere
   with the controls that use escape."
  (ptk/reify ::show-chrome
    ptk/UpdateEvent
    (update [_ state]
      (if (and (not (inspect-section? state))
               (get-in state [:viewer-local :chrome-hidden?]))
        (assoc-in state [:viewer-local :chrome-hidden?] false)
        state))))

(defn set-viewport-size
  [{:keys [size]}]
  (ptk/reify ::set-viewport-size
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:viewer-local :viewport-size] size))))

;; --- Local State Management

(def toggle-thumbnails-panel
  (ptk/reify ::toggle-thumbnails-panel
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:viewer-local :show-thumbnails] not))))

(def close-thumbnails-panel
  (ptk/reify ::close-thumbnails-panel
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:viewer-local :show-thumbnails] false))))

(def select-prev-frame
  (ptk/reify ::select-prev-frame
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (dissoc :viewer-animations)
          (assoc  :viewer-overlays [])))

    ptk/WatchEvent
    (watch [_ state _]
      (let [params  (rt/get-params state)
            index   (some-> (rt/get-query-param params :index) parse-long)]
        (when (pos? index)
          (rx/of
           (dcmt/close-thread)
           (rt/nav :viewer (assoc params :index (dec index)))))))))

(def select-next-frame
  (ptk/reify ::select-next-frame
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (dissoc :viewer-animations)
          (assoc  :viewer-overlays [])))
    ptk/WatchEvent
    (watch [_ state _]
      (let [params  (rt/get-params state)
            index   (some-> (rt/get-query-param params :index) parse-long)
            page-id (some-> params :page-id uuid/parse)

            total   (count (get-in state [:viewer :pages page-id :frames]))]

        (when (< index (dec total))
          (rx/of
           (dcmt/close-thread)
           (rt/nav :viewer (assoc params :index (inc index)))))))))

(def select-first-frame
  (ptk/reify ::select-first-frame
    ptk/WatchEvent
    (watch [_ state _]
      (let [params (rt/get-params state)]
        (rx/of
         (dcmt/close-thread)
         (rt/nav :viewer (assoc params :index 0)))))))

(def valid-interaction-modes
  #{:hide :show :show-on-click})

(defn set-interactions-mode
  [mode]
  (dm/assert!
   "expected valid interaction mode"
   (contains? valid-interaction-modes mode))
  (ptk/reify ::set-interactions-mode
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (assoc-in [:viewer-local :interactions-mode] mode)
          (assoc-in [:viewer-local :show-interactions] (case mode
                                                         :hide false
                                                         :show true
                                                         :show-on-click false))))
    ptk/WatchEvent
    (watch [_ state _]
      (let [params  (rt/get-params state)]
        (rx/of (rt/nav :viewer (assoc params :interactions-mode mode)))))))

(declare flash-done)

(defn flash-interactions
  []
  (ptk/reify ::flash-interactions
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:viewer-local :show-interactions] true))

    ptk/WatchEvent
    (watch [_ _ stream]
      (let [stopper (rx/filter (ptk/type? ::flash-interactions) stream)]
        (->> (rx/of flash-done)
             (rx/delay 500)
             (rx/take-until stopper))))))

(def flash-done
  (ptk/reify ::flash-done
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:viewer-local :show-interactions] false))))

(defn set-nav-scroll
  [scroll]
  (ptk/reify ::set-nav-scroll
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:viewer-local :nav-scroll] scroll))))

(defn reset-nav-scroll
  []
  (ptk/reify ::reset-nav-scroll
    ptk/UpdateEvent
    (update [_ state]
      (d/dissoc-in state [:viewer-local :nav-scroll]))))

(defn update-exports-cache
  [shapes-key exports]
  (ptk/reify ::update-exports-cache
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:inspect-exports-cache shapes-key] exports))))

(defn complete-animation
  []
  (ptk/reify ::complete-animation
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state :viewer-animations))))

;; --- Navigation inside page

(defn go-to-frame-by-index
  [index]
  (ptk/reify ::go-to-frame-by-index
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :viewer-overlays []))

    ptk/WatchEvent
    (watch [_ state _]
      (let [params  (rt/get-params state)]
        (rx/of (rt/nav :viewer (assoc params :index index)))))))

(defn go-to-frame
  ([frame-id]
   (go-to-frame frame-id nil))

  ([frame-id animation]
   (dm/assert!
    "expected valid parameters"
    (and (uuid? frame-id)
         (or (nil? animation)
             (ctsi/check-animation! animation))))

   (ptk/reify ::go-to-frame
     ptk/UpdateEvent
     (update [_ state]
       (let [route   (:route state)
             qparams (:query-params route)
             page-id (some-> (:page-id qparams) uuid/parse)
             index   (some-> (rt/get-query-param qparams :index) parse-long)
             frames  (get-in state [:viewer :pages page-id :frames])
             frame   (get frames index)]
         (cond-> state
           :always
           (assoc :viewer-overlays [])

           (some? animation)
           (assoc-in [:viewer-animations (:id frame)]
                     {:kind :go-to-frame
                      :orig-frame-id (:id frame)
                      :animation animation}))))

     ptk/WatchEvent
     (watch [_ state _]
       (let [route   (:route state)
             qparams (:query-params route)
             page-id (some-> (:page-id qparams) uuid/parse)
             frames  (get-in state [:viewer :pages page-id :frames])
             index   (d/index-of-pred frames #(= (:id %) frame-id))]
         (rx/of (go-to-frame-by-index (or index 0))))))))

(defn go-to-frame-auto
  []
  (ptk/reify ::go-to-frame-auto
    ptk/WatchEvent
    (watch [_ state _]
      (let [route   (:route state)
            qparams (:query-params route)
            page-id (some-> (:page-id qparams) uuid/parse)
            {:keys [flows frames]} (get-in state [:viewer :pages page-id])

            frame-id
            (when (seq flows)
              (let [frame-ids (into #{} (map :id) frames)]
                (some frame-ids (map (comp :starting-frame val) (ctp/get-ordered-flows flows)))))]
        (if (some? frame-id)
          (rx/of (go-to-frame frame-id))
          (rx/of (go-to-frame-by-index 0)))))))

(defn go-to-section
  [section]
  (ptk/reify ::go-to-section
    ev/Event
    (-data [_]
      {::ev/origin "viewer"
       :section (name section)})

    ptk/UpdateEvent
    (update [_ state]
      (assoc state :viewer-overlays []))

    ptk/WatchEvent
    (watch [_ state _]
      (let [params (rt/get-params state)]
        (rx/of (rt/nav :viewer (assoc params :section section)))))))

;; --- Overlays

(defn- open-overlay*
  [state frame position snap-to close-click-outside background-overlay animation fixed-source?]
  (cond-> state
    :always
    (update :viewer-overlays conj
            {:frame frame
             :id (:id frame)
             :position position
             :snap-to snap-to
             :close-click-outside close-click-outside
             :background-overlay background-overlay
             :animation animation
             :fixed-source? fixed-source?})

    (some? animation)
    (assoc-in [:viewer-animations (:id frame)]
              {:kind :open-overlay
               :overlay-id (:id frame)
               :animation animation})))

(defn- close-overlay*
  [state frame-id animation]
  (if (nil? animation)
    (update state :viewer-overlays
            (fn [overlays]
              (d/removev #(= (:id (:frame %)) frame-id) overlays)))
    (assoc-in state [:viewer-animations frame-id]
              {:kind :close-overlay
               :overlay-id frame-id
               :animation animation})))

(defn open-overlay
  [frame-id position snap-to close-click-outside background-overlay animation fixed-source?]
  (dm/assert! (uuid? frame-id))
  (dm/assert! (gpt/point? position))
  (dm/assert! (or (nil? close-click-outside)
                  (boolean? close-click-outside)))
  (dm/assert! (or (nil? background-overlay)
                  (boolean? background-overlay)))
  (dm/assert! (or (nil? animation)
                  (ctsi/check-animation! animation)))
  (ptk/reify ::open-overlay
    ptk/UpdateEvent
    (update [_ state]
      (let [route    (:route state)
            qparams  (:query-params route)
            page-id  (some-> (:page-id qparams) uuid/parse)
            frames   (dm/get-in state [:viewer :pages page-id :all-frames])
            frame    (d/seek #(= (:id %) frame-id) frames)
            overlays (:viewer-overlays state)]
        (if-not (some #(= (:frame %) frame) overlays)
          (open-overlay* state
                         frame
                         position
                         snap-to
                         close-click-outside
                         background-overlay
                         animation
                         fixed-source?)
          state)))))


(defn toggle-overlay
  [frame-id position snap-to close-click-outside background-overlay animation fixed-source?]
  (dm/assert! (uuid? frame-id))
  (dm/assert! (gpt/point? position))
  (dm/assert! (or (nil? close-click-outside)
                  (boolean? close-click-outside)))
  (dm/assert! (or (nil? background-overlay)
                  (boolean? background-overlay)))
  (dm/assert! (or (nil? animation)
                  (ctsi/check-animation! animation)))

  (ptk/reify ::toggle-overlay
    ptk/UpdateEvent
    (update [_ state]
      (let [route    (:route state)
            qparams  (:query-params route)
            page-id  (some-> (:page-id qparams) uuid/parse)
            frames   (get-in state [:viewer :pages page-id :all-frames])
            frame    (d/seek #(= (:id %) frame-id) frames)
            overlays (:viewer-overlays state)]
        (if-not (some #(= (:frame %) frame) overlays)
          (open-overlay* state
                         frame
                         position
                         snap-to
                         close-click-outside
                         background-overlay
                         animation
                         fixed-source?)
          (close-overlay* state
                          (:id frame)
                          (ctsi/invert-direction animation)))))))

(defn close-overlay
  ([frame-id] (close-overlay frame-id nil))
  ([frame-id animation]
   (dm/assert! (uuid? frame-id))
   (dm/assert! (or (nil? animation)
                   (ctsi/check-animation! animation)))

   (ptk/reify ::close-overlay
     ptk/UpdateEvent
     (update [_ state]
       (close-overlay* state
                       frame-id
                       animation)))))

;; --- Objects selection

(defn deselect-all []
  (ptk/reify ::deselect-all
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:viewer-local :selected] #{}))))

(defn select-shape
  ([id]
   (ptk/reify ::select-shape
     ptk/UpdateEvent
     (update [_ state]
       (-> state
           (assoc-in [:viewer-local :selected] #{id}))))))

(defn toggle-selection
  [id]
  (ptk/reify ::toggle-selection
    ptk/UpdateEvent
    (update [_ state]
      (let [selected (get-in state [:viewer-local :selected])]
        (cond-> state
          (not (selected id)) (update-in [:viewer-local :selected] conj id)
          (selected id)       (update-in [:viewer-local :selected] disj id))))))

(defn shift-select-to
  [id]
  (ptk/reify ::shift-select-to
    ptk/UpdateEvent
    (update [_ state]
      (let [route     (:route state)
            qparams   (:query-params route)
            page-id   (some-> (:page-id qparams) uuid/parse)
            objects   (get-in state [:viewer :pages page-id :objects])
            selection (-> state
                          (get-in [:viewer-local :selected] #{})
                          (conj id))]
        (-> state
            (assoc-in [:viewer-local :selected]
                      (cfh/expand-region-selection objects selection)))))))

(defn select-all
  []
  (ptk/reify ::select-all
    ptk/UpdateEvent
    (update [_ state]
      (let [route     (:route state)
            qparams   (:query-params route)
            page-id   (some-> (:page-id qparams) uuid/parse)
            index     (some-> (rt/get-query-param qparams :index) parse-long)
            objects   (get-in state [:viewer :pages page-id :objects])
            frame-id  (get-in state [:viewer :pages page-id :frames index :id])

            selection (->> objects
                           (filter #(= (:frame-id (second %)) frame-id))
                           (map first)
                           (into #{frame-id}))]
        (-> state
            (assoc-in [:viewer-local :selected] selection))))))

(defn toggle-collapse [id]
  (ptk/reify ::toggle-collapse
    ptk/UpdateEvent
    (update [_ state]
      (let [toggled? (contains? (get-in state [:viewer-local :collapsed]) id)]
        (update-in state [:viewer-local :collapsed] (if toggled? disj conj) id)))))

(defn hover-shape
  [id hover?]
  (ptk/reify ::hover-shape
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:viewer-local :hover] (when hover? id)))))

;; --- Navigation outside page

(defn go-to-dashboard
  []
  (ptk/reify ::go-to-dashboard
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id (get-in state [:viewer :project :team-id])]
        (rx/of (dcm/go-to-dashboard-recent :team-id team-id))))))

(defn go-to-page
  [page-id]
  (ptk/reify ::go-to-page
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:viewer-local :overlays] []))

    ptk/WatchEvent
    (watch [_ state _]
      (let [params (-> (rt/get-params state)
                       (assoc :index 0)
                       (assoc :page-id page-id))]
        (rx/of (rt/nav :viewer params))))))

(defn go-to-workspace
  ([] (go-to-workspace nil))
  ([page-id]
   (ptk/reify ::go-to-workspace
     ptk/WatchEvent
     (watch [_ state _]
       (let [params  (rt/get-params state)
             file-id (get-in state [:viewer :file :id])
             team-id (get-in state [:viewer :project :team-id])
             page-id (or page-id
                         (some-> (:page-id params) uuid/parse))
             params {:page-id page-id
                     :file-id file-id
                     :team-id team-id}
             name   (dm/str "workspace-" file-id)]

         (rx/of (rt/nav :workspace params
                        ::rt/new-window true
                        ::rt/window-name name)))))))
