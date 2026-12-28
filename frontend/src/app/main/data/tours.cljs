;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.tours
  "Guided tours as the rest of the app sees them: which exist, which can
  run, how to start one. The engine that runs a tour is
  `app.main.data.workspace.tours`; nothing here loads workspace code."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.features :as cfeat]
   [app.common.files.helpers :as cfh]
   [app.common.time :as ct]
   [app.common.transit :as t]
   [app.config :as cf]
   [app.main.data.dashboard :as dd]
   [app.main.data.event :as ev]
   [app.main.data.modal :as modal]
   [app.main.data.profile :as du]
   [app.main.features :as features]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.util.globals :as ug]
   [app.util.i18n :refer [tr]]
   [app.util.storage :as storage]
   [beicon.v2.core :as rx]
   [clojure.set :as set]
   [okulary.core :as l]
   [potok.v2.core :as ptk]))

;; --- CATALOG
;;
;; Besides what the catalogue shows, a tour may carry:
;;
;; - `:requires`: the features it needs. Without them the catalogue shows it
;;   as unavailable.
;; - `:flags`: the configuration flags it needs. Without them it is hidden.
;; - `:starts-at`: `:dashboard` when its first step happens there. The
;;   definition says so too, but it is workspace code.

(def catalog
  [{:id       :stroke-per-side
    :title    (fn [] (tr "tours.stroke-per-side.title"))
    :gloss    (fn [] (tr "tours.stroke-per-side.gloss"))
    :minutes  3
    :version  "2.19"
    :requires #{"render-wasm/v1"}}
   {:id       :design-tokens
    :title    (fn [] (tr "tours.design-tokens.title"))
    :gloss    (fn [] (tr "tours.design-tokens.gloss"))
    :minutes  4
    :version  "2.6"
    :requires #{"design-tokens/v1"}}
   {:id       :shared-library
    :title    (fn [] (tr "tours.shared-library.title"))
    :gloss    (fn [] (tr "tours.shared-library.gloss"))
    :minutes  5
    :version  "2.0"
    :requires #{}}
   {:id        :component-swap
    :title     (fn [] (tr "tours.component-swap.title"))
    :gloss     (fn [] (tr "tours.component-swap.gloss"))
    :minutes   4
    :version   "2.21"
    :requires  #{}
    :starts-at :dashboard}])

(defn get-tour-info
  [id]
  (d/seek #(= id (:id %)) catalog))

(defn hidden?
  "True when a configuration flag that the tour needs is off. Nothing then
  names the tour, and one left half done is not resumed."
  [id]
  (not (every? #(contains? cf/flags %) (:flags (get-tour-info id)))))

(defn get-listed-tours
  "The tours that the catalogue shows, also those it shows as unavailable."
  []
  (remove #(hidden? (:id %)) catalog))

(defn available?
  "True when tours are enabled, this one is not hidden, and every feature it
  needs is active."
  [state id]
  (let [info (get-tour-info id)]
    (and (contains? cf/flags :guided-tours)
         (some? info)
         (not (hidden? id))
         (every? #(features/active-feature? state %) (:requires info)))))

(defn completed?
  [profile id]
  (contains? (dm/get-in profile [:props :completed-tours]) id))

(def ref:tour
  (l/derived :tour st/state))

;; --- BROWSER STORAGE
;;
;; One running tour per browser. A reload, or a later visit to one of its
;; places, resumes it. Writes skip the storage debounce: a reload right
;; after a step must find that step.
;;
;; `storage/user` reads localStorage once, when the page loads, and tabs
;; share the tour: a place may open in another one. So every read here
;; takes what localStorage holds now.
;;
;; `:on-dashboard` says that the tour has something to show on the
;; dashboard, which cannot read the definition: its module has no workspace
;; code. The engine keeps it up to date.

(def ^:private persistent-keys
  [:id :places :status :step :roles :done :complete :hint :on-dashboard])

(defn get-dashboard-id
  "The dashboard of a team, as `get-place` takes it."
  [team-id]
  [:dashboard team-id])

(defn get-place
  "Key of the place of `tour` that `open-id` is, or nil. `open-id` names what
  is open: the id of a file, or what `get-dashboard-id` gives. The place
  `:dashboard` is the dashboard of the team that holds the practice file, and
  only while the tour has something to show there. Ask only here: a place may
  come to need more than an id to be told apart."
  [tour open-id]
  (if (vector? open-id)
    (when (and (:on-dashboard tour)
               (= open-id (get-dashboard-id (dm/get-in tour [:places :home :team-id]))))
      :dashboard)
    (some (fn [[key place]]
            (when (= open-id (:file-id place))
              key))
          (:places tour))))

(defn get-home-id
  "Id of the practice file, which tells one run of a tour from another."
  [tour]
  (dm/get-in tour [:places :home :file-id]))

(defn same-tour?
  [a b]
  (let [home-id (get-home-id a)]
    (and (some? home-id)
         (= home-id (get-home-id b)))))

;; The name that `storage/user` gives to `::tour` in localStorage.
(def ^:private storage-item
  "penpot-user:app.main.data.tours/tour")

(defn- refresh-stored-tour
  "Brings `storage/user` up to date with what other tabs stored. The tour
  stays in `storage/user` because closing the session empties it."
  []
  (when (some? storage/local-storage)
    (let [tour (some-> (storage/get-item storage/local-storage storage-item)
                       (t/decode-str))]
      (when (not= tour (get storage/user ::tour))
        (binding [storage/*sync* true]
          (if (some? tour)
            (swap! storage/user assoc ::tour tour)
            (swap! storage/user dissoc ::tour)))))))

(defn watch-stored-tour
  "Emits when another tab changes the stored tour. The browser does not
  tell the tab that made the change."
  []
  (->> (rx/from-event ug/window "storage")
       ;; Without a key, the whole storage was emptied.
       (rx/filter (fn [event]
                    (let [item (.-key ^js event)]
                      (or (nil? item)
                          (= storage-item item)))))))

(defn get-stored-tour
  "The stored tour, unless it is hidden; with `open-id`, only when that is
  one of its places."
  ([]
   (refresh-stored-tour)
   (let [tour (get storage/user ::tour)]
     (when-not (hidden? (:id tour))
       tour)))
  ([open-id]
   (let [tour (get-stored-tour)]
     (when (some? (get-place tour open-id))
       tour))))

(defn store-tour
  [tour]
  (let [tour (select-keys tour persistent-keys)]
    (when (not= tour (get-stored-tour))
      (binding [storage/*sync* true]
        (swap! storage/user assoc ::tour tour)))))

(defn store-progress
  "Stores `tour`, unless another tab has ended or replaced it since."
  [tour]
  (when (same-tour? tour (get-stored-tour))
    (store-tour tour)))

(defn clear-stored-tour
  "Forgets the stored tour, unless `file-id` is none of its places."
  [file-id]
  (when (some? (get-stored-tour file-id))
    (binding [storage/*sync* true]
      (swap! storage/user dissoc ::tour))))

(defn store-place
  "Stores `place` as the place `key` of `tour`, unless another tab made that
  place first. Returns the place that holds, or nil when the tour is over."
  [tour key place]
  (let [stored (get-stored-tour)]
    (when (same-tour? tour stored)
      (or (dm/get-in stored [:places key])
          (do
            (store-tour (assoc-in stored [:places key] place))
            place)))))

;; --- CLAIMS
;;
;; Tabs with the same file open would each prepare it, and the file would
;; hold everything twice. So a tab claims the file first. A claim ends by
;; itself, because a tab may crash with one: only later than the longest
;; stretch of work that nothing renews it in.

(def ^:private claim-ms 25000)

(defn- get-claim-item
  [file-id]
  (dm/str "penpot-tour-claim:" file-id))

(defn- get-claim
  [file-id]
  (some-> (storage/get-item storage/local-storage (get-claim-item file-id))
          (t/decode-str)))

(defn claim-file
  "Claims for the work `id` the right to prepare the file, or renews it.
  Returns false when another tab holds it. The latest work of a tab takes
  over from the ones before."
  [file-id id]
  (let [claim (get-claim file-id)
        now   (inst-ms (ct/now))
        free  (or (nil? claim)
                  (= cf/session-id (:tab claim))
                  (< (:until claim) now))]
    (when free
      (storage/set-item storage/local-storage
                        (get-claim-item file-id)
                        (t/encode-str {:id id
                                       :tab cf/session-id
                                       :until (+ now claim-ms)})))
    free))

(defn release-file
  "Ends the claim of the work `id`, if it still holds the file."
  [file-id id]
  (when (= id (:id (get-claim file-id)))
    (.removeItem ^js storage/local-storage (get-claim-item file-id))))

;; --- FILES

(defn get-file-mark
  "The `data-tour` of the card of a file on the dashboard, where an anchor
  finds it."
  [file-id]
  (dm/str "file-" file-id))

(defn get-file-place
  "The place that a file just created becomes."
  [team-id file]
  {:team-id team-id
   :file-id (:id file)
   :page-id (-> file :data :pages first)})

(defn create-practice-file
  "Creates an empty file in the project and emits it. It is called `title`,
  or like it when a file there has that name."
  [state {:keys [team-id project-id title]}]
  (let [features (-> (features/get-enabled-features state team-id)
                     (set/difference cfeat/frontend-only-features))]
    ;; The files of the project may not be in the store, so ask for the
    ;; names in use.
    (->> (rp/cmd! :get-project-files {:project-id project-id})
         (rx/mapcat
          (fn [files]
            (let [unames (cfh/get-used-names files)]
              (rp/cmd! :create-file
                       {:project-id project-id
                        :name       (cfh/generate-unique-name title unames)
                        :features   features})))))))

;; --- EVENTS

(defn- tour-created
  [id team-id file]
  (let [tour {:id           id
              :places       {:home (get-file-place team-id file)}
              :place        :home
              :status       :pending
              :step         0
              :roles        {}
              :done         #{}
              :complete     #{}
              :hint         false
              :shown        false
              :on-dashboard (= :dashboard (:starts-at (get-tour-info id)))}]
    (ptk/reify ::tour-created
      ptk/UpdateEvent
      (update [_ state]
        (-> state
            (dissoc ::starting)
            (assoc :tour tour)))

      ptk/EffectEvent
      (effect [_ _ _]
        (store-tour tour)))))

(defn- start-failed
  []
  (ptk/reify ::start-failed
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state ::starting))))

(defn tour-closed
  "Ends the tour whose practice file is `file-id`. The storage keeps a tour
  that another tab has started since."
  [file-id]
  (ptk/reify ::tour-closed
    ptk/UpdateEvent
    (update [_ state]
      (cond-> state
        (= file-id (get-home-id (:tour state)))
        (dissoc :tour)))

    ptk/EffectEvent
    (effect [_ _ _]
      (clear-stored-tour file-id))))

(defn watch-practice-file
  "Ends the tour when the reader deletes its practice file from the open
  dashboard, also a tour that does not show there. It lives here because the
  engine may not be loaded."
  []
  (ptk/reify ::watch-practice-file
    ptk/WatchEvent
    (watch [_ _ stream]
      (->> stream
           (rx/filter (ptk/type? ::dd/delete-file))
           (rx/map (comp :file-id deref))
           (rx/filter #(or (= % (get-home-id (:tour @st/state)))
                           (= % (get-home-id (get-stored-tour)))))
           (rx/map tour-closed)
           (rx/take-until (rx/filter (ptk/type? ::dd/finalize) stream))))))

(defn start-tour
  "Creates the practice file of a tour in the profile's drafts and opens it,
  or opens the drafts when the tour starts at the dashboard. The tour runs
  from there. A second call while the file is being created does nothing."
  [{:keys [id origin]}]
  (let [accepted (volatile! false)]
    (ptk/reify ::start-tour
      ptk/UpdateEvent
      (update [_ state]
        (vreset! accepted (not (::starting state)))
        (assoc state ::starting true))

      ptk/WatchEvent
      (watch [_ state _]
        (when @accepted
          (let [profile    (:profile state)
                team-id    (:default-team-id profile)
                project-id (:default-project-id profile)
                info       (get-tour-info id)
                title      ((:title info))
                ;; The renderer can be chosen in the URL. The rest of the
                ;; current params belong to the screen that is left.
                params     (select-keys (rt/get-params state) [:wasm])]
            (->> (create-practice-file state {:team-id team-id
                                              :project-id project-id
                                              :title title})
                 (rx/mapcat
                  (fn [file]
                    (rx/of (dd/file-created file)
                           (tour-created id team-id file)
                           (ev/event {::ev/name "start-tour"
                                      ::ev/origin origin
                                      :tour (d/name id)
                                      :step 0})
                           (modal/hide)
                           (if (= :dashboard (:starts-at info))
                             (rt/nav :dashboard-files
                                     (assoc params
                                            :team-id team-id
                                            :project-id project-id))
                             (rt/nav :workspace
                                     (assoc params
                                            :team-id team-id
                                            :file-id (:id file)
                                            :page-id (-> file :data :pages first)))))))
                 (rx/catch
                  (fn [cause]
                    (rx/concat
                     (rx/of (start-failed))
                     (rx/throw cause)))))))))))

(defn mark-completed
  [id]
  (ptk/reify ::mark-completed
    ptk/WatchEvent
    (watch [_ state _]
      (let [profile (:profile state)]
        (when-not (completed? profile id)
          ;; The backend replaces a prop whole, so send every completed tour.
          (let [completed (dm/get-in profile [:props :completed-tours])]
            (rx/of (du/update-profile-props
                    {:completed-tours (conj (d/nilv completed #{}) id)}))))))))
