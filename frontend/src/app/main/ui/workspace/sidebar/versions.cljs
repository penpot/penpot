;; This Source Code Form is subject to the terms of the Mozilla Public
;; License v. 2.0. If a copy of the MPL was not distributed with this
;; file You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.sidebar.versions
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cfg]
   [app.main.data.event :as ev]
   [app.main.data.nitrate :as dnt]
   [app.main.data.workspace.versions :as dwv]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.components.dropdown :refer [dropdown]]
   [app.main.ui.dashboard.subscription :refer [get-subscription-type]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.select :refer [select*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.product.cta :refer [cta*]]
   [app.main.ui.ds.product.empty-state :refer [empty-state*]]
   [app.main.ui.ds.product.milestone :refer [milestone*]]
   [app.main.ui.ds.product.milestone-group :refer [milestone-group*]]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [cuerdas.core :as str]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private versions
  (l/derived :workspace-versions st/state))

(def menu-open-ref
  "True while a menu in the History tab is open."
  (l/derived #(some? (:menu %)) versions))

(defn- get-versions-stored-days
  [team profile]
  (let [subscription-type (get-subscription-type (:subscription team))
        nitrate-type      (dm/get-in profile [:subscription :type])
        nitrate-active?   (dnt/is-valid-license? profile)]
    (cond
      (and nitrate-active?
           (contains? #{"enterprise" "nitrate"} nitrate-type)) 90

      (= subscription-type "unlimited") 30
      (= subscription-type "enterprise") 90
      :else 7)))

(defn- get-versions-warning-subtext
  [team]
  (let [subscription-type   (get-subscription-type (:subscription team))
        is-owner?           (-> team :permissions :is-owner)
        email-owner         (:email (some #(when (:is-owner %) %) (:members team)))
        support-email       "support@penpot.app"
        go-to-subscription  (dm/str cfg/public-uri "?screen=settings-subscription")]

    (if (contains? cfg/flags :subscriptions)
      (if is-owner?
        (if (= "enterprise" subscription-type)
          (tr "subscription.workspace.versions.warning.enterprise.subtext-owner" support-email support-email)
          (tr "subscription.workspace.versions.warning.subtext-owner" go-to-subscription))
        (tr "subscription.workspace.versions.warning.subtext-member" email-owner email-owner))
      (tr "workspace.versions.warning.subtext" support-email))))

(defn- group-snapshots
  "History entries of `data`: each pinned version, and the system
  snapshots grouped by day, the copies kept before a repair apart from
  the autosaves."
  [data]
  (->> (concat
        (->> data
             (filter #(= "user" (:created-by %)))
             (map #(assoc % :type :version)))
        (->> data
             (filter #(= "system" (:created-by %)))
             (group-by (juxt #(ct/format-inst (:created-at %) :iso-date)
                             #(if (dwv/repair-snapshot? %) :repair :autosave)))
             (map (fn [[[day kind] entries]]
                    {:type :snapshot
                     :kind kind
                     :created-at (ct/inst day)
                     :snapshots entries}))))
       ;; On the same day the copies before a repair come above the autosaves
       (sort-by (juxt :created-at #(if (= :repair (:kind %)) 1 0)))
       (map-indexed (fn [index item]
                      (assoc item :index index)))
       (reverse)))

(defn- on-name-input-focus
  [event]
  (dom/select-text! (dom/get-target event)))

(defn- extract-id-from-event
  [event]
  (-> event dom/get-current-target (dom/get-data "id") uuid/parse))

(defn- on-create-version
  []
  (st/emit! (dwv/create-version)))

(defn- on-edit-version
  [id _event]
  (st/emit! (dwv/update-versions-state {:editing id})))

(defn- on-cancel-version-edition
  [_id _event]
  (st/emit! (dwv/update-versions-state {:editing nil})))

(defn- on-rename-version
  [id label]
  (st/emit! (dwv/rename-version id label)))

(defn- on-delete-version
  [id]
  (st/emit! (dwv/delete-version id)))

(defn- on-pin-version
  [id]
  (st/emit! (dwv/pin-version id)))

(defn- on-lock-version
  [id]
  (st/emit! (dwv/lock-version id)))

(defn- on-unlock-version
  [id]
  (st/emit! (dwv/unlock-version id)))

(defn- use-menu-tracking
  "Record the menu `id` as the open menu of the panel while `open` is
  true, so the panel leaves the next Escape to it."
  [id open]
  (mf/with-effect [id open]
    (when ^boolean open
      (st/emit! (dwv/open-menu id))
      #(st/emit! (dwv/close-menu id)))))

(mf/defc version-entry*
  {::mf/private true}
  [{:keys [entry current-profile on-preview on-restore on-delete on-rename on-lock on-unlock on-edit on-cancel-edit is-editing reveal]}]
  (let [show-menu? (mf/use-state false)
        profiles   (mf/deref refs/profiles)
        row-ref    (mf/use-ref nil)

        created-by (get profiles (:profile-id entry))

        restore-focus-ref (mf/use-ref false)

        on-open-menu
        (mf/use-fn #(reset! show-menu? true))

        on-close-menu
        (mf/use-fn #(reset! show-menu? false))

        on-edit
        (mf/use-fn
         (mf/deps on-edit entry)
         (fn [event]
           (on-edit (:id entry) event)))

        on-preview
        (mf/use-fn
         (mf/deps entry on-preview)
         (fn []
           (when (fn? on-preview)
             (on-preview (:id entry)))))

        on-restore
        (mf/use-fn
         (mf/deps entry on-restore)
         (fn []
           (when (fn? on-restore)
             (on-restore (:id entry)))))

        on-delete
        (mf/use-callback
         (mf/deps entry on-delete)
         (fn [event]
           (when (fn? on-delete)
             (on-delete (:id entry) event))))

        on-lock
        (mf/use-callback
         (mf/deps entry on-lock)
         (fn []
           (when on-lock
             (on-lock (:id entry)))))

        on-unlock
        (mf/use-callback
         (mf/deps entry on-unlock)
         (fn []
           (when on-unlock
             (on-unlock (:id entry)))))

        on-name-input-blur
        (mf/use-fn
         (mf/deps entry on-rename on-cancel-edit)
         (fn [event]
           (let [value     (dom/get-target-val event)
                 label     (str/trim value)
                 old-label (:label entry)]
             (if (and (not (str/empty? label))
                      (not= old-label value)
                      (not= old-label label)
                      (fn? on-rename))
               (on-rename (:id entry) label event)
               (on-cancel-edit (:id entry) event)))))

        on-name-input-key-down
        (mf/use-fn
         (mf/deps entry on-cancel-edit on-name-input-blur)
         (fn [event]
           (cond
             (kbd/enter? event)
             (do
               ;; Focus moves to the menu button while this key is
               ;; still being handled; without this, the rest of the
               ;; Enter press would activate the button and open the
               ;; menu again.
               (dom/prevent-default event)
               (mf/set-ref-val! restore-focus-ref true)
               (on-name-input-blur event))

             (kbd/esc? event)
             (when (fn? on-cancel-edit)
               ;; This Escape only cancels the rename; keep it from the
               ;; History panel, which would close on it.
               (dom/stop-propagation event)
               (mf/set-ref-val! restore-focus-ref true)
               (on-cancel-edit (:id entry) event)))))]

    (mf/with-effect [reveal]
      (when reveal
        (dom/scroll-into-view! (mf/ref-val row-ref) #js {:block "nearest"})
        (st/emit! (dwv/update-versions-state {:reveal nil}))))

    (use-menu-tracking (:id entry) @show-menu?)

    ;; Ending the rename from the keyboard removes the focused input and
    ;; leaves focus on the body, outside the History panel, where the
    ;; next Escape would not reach it. Give focus back to the menu button
    ;; that started the rename. It runs once the input is gone, so its
    ;; blur handler cannot rename again.
    (mf/with-effect [is-editing]
      (when (and (not ^boolean is-editing)
                 ^boolean (mf/ref-val restore-focus-ref))
        (mf/set-ref-val! restore-focus-ref false)
        (some-> (mf/ref-val row-ref)
                (dom/query "button")
                (dom/focus!))))

    [:li {:ref row-ref
          :class (stl/css :version-entry-wrap)}
     [:> milestone* {:label (:label entry)
                     :profile created-by
                     :editing is-editing
                     :created-at (:created-at entry)
                     :locked (some? (:locked-by entry))
                     :on-open-menu on-open-menu
                     :on-focus-input on-name-input-focus
                     :on-blur-input on-name-input-blur
                     :on-key-down-input on-name-input-key-down}]

     [:& dropdown {:show @show-menu?
                   :on-close on-close-menu}
      (let [current-user-id  (:id current-profile)
            locked-by-id     (:locked-by entry)
            im-the-owner?    (= current-user-id (:id created-by))
            is-locked-by-me? (= current-user-id locked-by-id)
            is-locked?       (some? locked-by-id)
            can-delete?      (or (not is-locked?)
                                 (and is-locked?
                                      is-locked-by-me?))]
        [:ul {:class (stl/css :version-options-dropdown)}
         (when im-the-owner?
           [:li {:class (stl/css :menu-option)
                 :role "button"
                 :on-click on-edit}
            (tr "labels.rename")])

         [:li {:class (stl/css :menu-option)
               :role "button"
               :on-click on-preview}
          (tr "workspace.versions.button.preview")]

         [:li {:class (stl/css :menu-option)
               :role "button"
               :on-click on-restore}
          (tr "labels.restore")]

         (cond
           is-locked-by-me?
           [:li {:class (stl/css :menu-option)
                 :role "button"
                 :on-click on-unlock}
            (tr "labels.unlock")]

           (and im-the-owner? (not is-locked?))
           [:li {:class (stl/css :menu-option)
                 :role "button"
                 :on-click on-lock}
            (tr "labels.lock")])

         (when can-delete?
           [:li {:class (stl/css :menu-option)
                 :role "button"
                 :on-click on-delete}
            (tr "labels.delete")])])]]))

(mf/defc snapshot-entry*
  [{:keys [entry on-pin-snapshot on-restore-snapshot on-preview-snapshot]}]

  (let [open-menu* (mf/use-state nil)
        entry-ref (mf/use-ref nil)

        on-pin-snapshot
        (mf/use-fn
         (mf/deps on-pin-snapshot)
         (fn [event]
           (when (fn? on-pin-snapshot)
             (on-pin-snapshot (extract-id-from-event event) event))))

        on-restore-snapshot
        (mf/use-fn
         (mf/deps on-restore-snapshot)
         (fn [event]
           (when (fn? on-restore-snapshot)
             (on-restore-snapshot (extract-id-from-event event) event))))

        on-preview-snapshot
        (mf/use-fn
         (mf/deps on-preview-snapshot)
         (fn [event]
           (when (fn? on-preview-snapshot)
             (on-preview-snapshot (extract-id-from-event event) event))))

        on-open-snapshot-menu
        (mf/use-fn
         (mf/deps entry)
         (fn [index event]
           (let [snapshot   (nth (:snapshots entry) index)
                 current-bb (-> entry-ref mf/ref-val dom/get-bounding-rect :top)
                 target-bb  (-> event dom/get-target dom/get-bounding-rect :top)
                 offset     (+ (- target-bb current-bb) 32)]
             (swap! open-menu* assoc
                    :snapshot (:id snapshot)
                    :offset offset))))]

    (use-menu-tracking (:snapshot @open-menu*) (some? @open-menu*))

    [:li {:ref entry-ref :class (stl/css :version-entry-wrap)}
     [:> milestone-group*
      {:label (let [day (ct/format-inst (:created-at entry) :localized-date)]
                (if (= :repair (:kind entry))
                  (tr "workspace.versions.repair.version" day)
                  (tr "workspace.versions.autosaved.version" day)))
       :snapshots (mapv :created-at (:snapshots entry))
       :on-menu-click on-open-snapshot-menu}]

     [:& dropdown {:show (some? @open-menu*)
                   :on-close #(reset! open-menu* nil)}
      [:ul {:class (stl/css :version-options-dropdown)
            :style {"--offset" (dm/str (:offset @open-menu*) "px")}}
       [:li {:class (stl/css :menu-option)
             :role "button"
             :data-id (dm/str (:snapshot @open-menu*))
             :on-click on-preview-snapshot}
        (tr "workspace.versions.button.preview")]
       [:li {:class (stl/css :menu-option)
             :role "button"
             :data-id (dm/str (:snapshot @open-menu*))
             :on-click on-restore-snapshot}
        (tr "workspace.versions.button.restore")]
       [:li {:class (stl/css :menu-option)
             :role "button"
             :data-id (dm/str (:snapshot @open-menu*))
             :on-click on-pin-snapshot}
        (tr "workspace.versions.button.pin")]]]]))

(mf/defc versions-toolbox*
  "History tab of the panel. `on-filter-close` is called when Escape
  closes the author filter list, so the panel can take the focus back
  and receive the next Escape. A list closed by a choice keeps the focus
  on the filter."
  [{:keys [on-filter-close]}]
  (let [profiles (mf/deref refs/profiles)
        profile  (mf/deref refs/profile)
        team     (mf/deref refs/team)

        {:keys [status data editing reveal] author-filter :filter}
        (mf/deref versions)

        users
        (mf/with-memo [data]
          (into #{}
                (keep (fn [{:keys [created-by profile-id]}]
                        (when (= "user" created-by)
                          profile-id)))
                data))

        entries
        (mf/with-memo [data author-filter]
          (->> data
               (filter #(or (not author-filter)
                            (and (= "user" (:created-by %))
                                 (= author-filter (:profile-id %)))))
               (group-snapshots)))

        on-preview-version
        (mf/use-fn
         (fn [id]
           (st/emit! (dwv/enter-preview id)
                     (ev/event {::ev/name "preview-version"
                                ::ev/origin "workspace:sidebar"
                                :type "pinned-version"}))))

        on-preview-snapshot
        (mf/use-fn
         (fn [id _event]
           (st/emit! (dwv/enter-preview id)
                     (ev/event {::ev/name "preview-version"
                                ::ev/origin "workspace:sidebar"
                                :type "autosaved-version"}))))

        on-restore-version
        (mf/use-fn
         (fn [id _event]
           (st/emit! (dwv/enter-restore id)
                     (ev/event {::ev/name "restore-version"
                                ::ev/origin "workspace:sidebar"
                                :type "pinned-version"}))))

        on-restore-snapshot
        (mf/use-fn
         (fn [id _event]
           (st/emit! (dwv/enter-restore id)
                     (ev/event {::ev/name "restore-version"
                                ::ev/origin "workspace:sidebar"
                                :type "autosaved-version"}))))

        on-change-filter
        (mf/use-fn
         (mf/deps profile)
         (fn [id]
           (case id
             "all" (st/emit! (dwv/update-versions-state {:filter nil}))
             "own" (st/emit! (dwv/update-versions-state {:filter (:id profile)}))
             (st/emit! (dwv/update-versions-state {:filter (uuid/parse id)})))))

        ;; Whether the last key pressed on the filter was Escape
        filter-escape-ref
        (mf/use-ref false)

        on-filter-key-down
        (mf/use-fn
         (fn [event]
           (mf/set-ref-val! filter-escape-ref (kbd/esc? event))))

        on-filter-open-change
        (mf/use-fn
         (mf/deps on-filter-close)
         (fn [open]
           (if ^boolean open
             (st/emit! (dwv/open-menu :filter))
             (do
               (st/emit! (dwv/close-menu :filter))
               (when (and (fn? on-filter-close)
                          (mf/ref-val filter-escape-ref))
                 (on-filter-close))))
           (mf/set-ref-val! filter-escape-ref false)))

        selected-filter
        (cond
          (nil? author-filter) "all"
          (= author-filter (:id profile)) "own"
          :else (str author-filter))

        options
        (mf/with-memo [users profile profiles]
          (let [current-profile-id (get profile :id)]
            (into [{:id "all" :label (tr "workspace.versions.filter.all")}
                   {:id "own" :label (tr "workspace.versions.filter.mine")}]
                  (keep (fn [id]
                          (when (not= id current-profile-id)
                            (when-let [fullname (-> profiles (get id) (get :fullname))]
                              {:id (str id) :label (tr "workspace.versions.filter.user" fullname)}))))
                  users)))]

    (mf/with-effect []
      ;; Saving from the menu has already loaded the list and opened History.
      (when-not reveal
        (st/emit! (dwv/init-versions-state))))

    [:div {:class (stl/css :version-toolbox)}
     [:div {:on-key-down-capture on-filter-key-down}
      [:> select* {:default-selected selected-filter
                   :aria-label (tr "workspace.versions.filter.label")
                   :options options
                   :on-change on-change-filter
                   :on-open-change on-filter-open-change}]]

     (cond
       (= status :loading)
       [:div {:class (stl/css :versions-empty)}
        [:> empty-state* {:icon i/clock
                          :text (tr "workspace.versions.loading")}]]

       (= status :loaded)
       [:*
        [:div {:class (stl/css :version-save-version)}
         (tr "workspace.versions.button.save")
         [:> icon-button* {:variant "ghost"
                           :aria-label (tr "workspace.versions.button.save")
                           :on-click on-create-version
                           :icon i/pin}]]

        (if (empty? data)
          [:div {:class (stl/css :versions-empty)}
           [:> empty-state* {:icon i/history
                             :text (tr "workspace.versions.empty")}]]

          [:ul {:class (stl/css :versions-entries)}
           (for [entry entries]
             (case (:type entry)
               :version
               [:> version-entry* {:key (dm/str (:id entry))
                                   :entry entry
                                   :is-editing (= (:id entry) editing)
                                   :reveal (= (:id entry) reveal)
                                   :current-profile profile
                                   :on-edit on-edit-version
                                   :on-cancel-edit on-cancel-version-edition
                                   :on-rename on-rename-version
                                   :on-preview on-preview-version
                                   :on-restore on-restore-version
                                   :on-delete on-delete-version
                                   :on-lock on-lock-version
                                   :on-unlock on-unlock-version}]

               :snapshot
               [:> snapshot-entry* {:key (:index entry)
                                    :entry entry
                                    :on-preview-snapshot on-preview-snapshot
                                    :on-restore-snapshot on-restore-snapshot
                                    :on-pin-snapshot on-pin-version}]

               nil))])

        [:> cta* {:title (tr "workspace.versions.warning.text" (get-versions-stored-days team profile))}
         [:> i18n/tr-html*
          {:tag-name "div"
           :class (stl/css :cta)
           :content (get-versions-warning-subtext team)}]]])]))
