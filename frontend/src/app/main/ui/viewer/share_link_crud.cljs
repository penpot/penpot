;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.viewer.share-link-crud
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.logging :as log]
   [app.config :as cf]
   [app.main.data.common :as dc]
   [app.main.data.event :as ev]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.refs :as refs]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.checkbox :refer [checkbox*]]
   [app.main.ui.ds.controls.select :refer [select*]]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.util.clipboard :as clipboard]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(log/set-level! :warn)

(defn- link-params
  [{:keys [pages who-comment who-inspect]}]
  {:pages pages
   :who-comment who-comment
   :who-inspect who-inspect})

(defn- permission-label
  [value]
  (if (= "all" value)
    (tr "common.share-link.all-users")
    (tr "common.share-link.team-members")))

(defn- link->url
  [router route page-ids zoom-type link]
  (let [page-id (d/seek #(contains? (:pages link) %) page-ids)
        params  (-> (:query-params route)
                    (assoc :share-id (:id link))
                    (assoc :page-id page-id)
                    (assoc :index "0"))
        params  (if (nil? zoom-type)
                  (dissoc params :zoom)
                  (assoc params :zoom zoom-type))]
    (rt/resolve-uri router :viewer params)))

(defn- copy-url-to-clipboard
  [url]
  (clipboard/to-clipboard url)
  (st/emit! (ntf/show {:level :info
                       :type :toast
                       :content (tr "common.share-link.link-copied-success")
                       :timeout 1000})
            (ev/event {::ev/name "copy-share-link"
                       ::ev/origin "viewer"})))

(defn- use-collapsible
  []
  (let [expanded*  (mf/use-state false)
        expanded   (deref expanded*)
        content-id (mf/use-id)
        toggle     (mf/use-fn
                    #(swap! expanded* not))]
    {:expanded expanded
     :content-id content-id
     :toggle toggle}))

(mf/defc link-editor-actions*
  {::mf/private true}
  [{:keys [changed? on-destroy on-cancel on-save]}]
  [:div {:class (stl/css :form-actions)}
   [:> button* {:variant "destructive"
                :type "button"
                :on-click on-destroy}
    (tr "common.share-link.destroy-link")]
   [:div {:class (stl/css :form-actions-end)}
    [:> button* {:variant "secondary"
                 :type "button"
                 :on-click on-cancel}
     (tr "labels.cancel")]
    [:> button* {:variant "primary"
                 :type "button"
                 :disabled (not changed?)
                 :on-click on-save}
     (tr "labels.save")]]])

(declare permissions-section*)

(defn can-manage-share-link?
  "Whether the current user can edit or delete a share link."
  [profile-id can-edit is-admin link]
  (and can-edit
       (or (and (some? profile-id)
                (= profile-id (:owner-id link)))
           is-admin)))

(mf/defc collapsible-link*
  {::mf/private true
   ::mf/memo true}
  [{:keys [file page link get-link-url on-request-destroy on-save
           profile-id can-edit is-admin]}]
  (let [{:keys [pages who-comment who-inspect]} link
        page-names (dc/get-link-page-names file pages)
        url        (get-link-url link)

        {:keys [expanded content-id toggle]} (use-collapsible)

        link-options* (mf/use-state (link-params link))
        link-options  (deref link-options*)
        changed?      (not= (link-params link) (link-params link-options))
        editable      (can-manage-share-link? profile-id can-edit is-admin link)
        page-ids      (dm/get-in file [:data :pages])
        all-page-ids  (into #{} page-ids)

        on-copy-to-clipboard
        (mf/use-fn
         (mf/deps url)
         (fn [_]
           (copy-url-to-clipboard url)))

        on-toggle-all
        (fn [_event]
          (swap! link-options*
                 (fn [{:keys [pages] :as state}]
                   (if (= pages all-page-ids)
                     (assoc state :pages #{(:id page)})
                     (assoc state :pages all-page-ids)))))

        on-checked-page
        (fn [page-id event]
          (let [checked? (dom/checked? (dom/get-target event))]
            (swap! link-options*
                   (fn [{:keys [pages] :as state}]
                     (let [pages (if checked?
                                   (conj pages page-id)
                                   (disj pages page-id))]
                       (if (seq pages)
                         (assoc state :pages pages)
                         state))))))

        on-comment-change
        (fn [value]
          (swap! link-options* assoc :who-comment value))

        on-inspect-change
        (fn [value]
          (swap! link-options* assoc :who-inspect value))

        on-cancel
        (fn [_]
          (reset! link-options* (link-params link))
          (toggle))

        on-save-link
        (fn [_]
          (on-save (assoc (link-params link-options) :id (:id link)))
          (toggle))

        on-request-destroy-link
        (fn [event]
          (on-request-destroy link event))]

    [:div {:class (stl/css :collapsible-link)}
     [:div {:class (stl/css :collapsible-link-header)}
      [:button {:class (stl/css :collapsible-title :collapsible-title-link)
                :type "button"
                :aria-expanded expanded
                :aria-controls content-id
                :on-click toggle}
       [:> icon* {:icon-id (if expanded i/arrow-down i/arrow-right)
                  :class (stl/css :collapsible-title-icon)}]
       [:span {:class (stl/css :collapsible-link-url) :title url} url]]

      [:> icon-button* {:variant "ghost"
                        :aria-label (tr "viewer.header.share.copy-link")
                        :icon i/clipboard
                        :on-click on-copy-to-clipboard}]]

     (when ^boolean expanded
       [:div {:id content-id}
        (if editable
          [:div {:class (stl/css :link-editor)}
           [:> permissions-section* {:file file
                                     :page page
                                     :id-prefix (dm/str "share-link-" (:id link))
                                     :link-options link-options
                                     :on-toggle-all on-toggle-all
                                      :on-checked-page on-checked-page
                                      :on-comment-change on-comment-change
                                      :on-inspect-change on-inspect-change}]
            [:> link-editor-actions* {:changed? changed?
                                      :on-destroy on-request-destroy-link
                                      :on-cancel on-cancel
                                      :on-save on-save-link}]]
          [:div {:class (stl/css :collapsible-link-details)}
           [:span {:class (stl/css :collapsible-link-label)} (tr "common.share-link.permissions-pages")]
           [:span {:class (stl/css :collapsible-link-value)} (if (str/empty? page-names)
                                                               (tr "common.share-link.no-pages")
                                                               page-names)]

           [:span {:class (stl/css :collapsible-link-label)} (tr "common.share-link.permissions-can-comment")]
           [:span {:class (stl/css :collapsible-link-value)} (permission-label who-comment)]

           [:span {:class (stl/css :collapsible-link-label)} (tr "common.share-link.permissions-can-inspect")]
           [:span {:class (stl/css :collapsible-link-value)} (permission-label who-inspect)]])])]))

(mf/defc permissions-select-row*
  {::mf/private true}
  [{:keys [label value options on-change]}]
  [:div {:class (stl/css :permissions-select-row)}
   [:div {:class (stl/css :permissions-label)} label]
   [:div {:class (stl/css :permissions-control)}
    [:> select* {:default-selected (dm/str value)
                 :options options
                 :has-portal true
                 :aria-label label
                 :on-change on-change}]]])

(mf/defc permissions-page-selection*
  {::mf/private true}
  [{:keys [file page selected id-prefix on-toggle-all on-checked-page]}]
  (let [pages         (->> (get-in file [:data :pages])
                           (map #(get-in file [:data :pages-index %])))
        page-id       (:id page)
        all-selected? (= selected (into #{} (map :id) pages))]

    [:div {:class (stl/css :permissions-pages-field)}
     [:div {:class (stl/css :permissions-label)}
      (tr "common.share-link.permissions-pages")]
     [:div {:class (stl/css :permissions-control)}
      (if (= 1 (count pages))
        [:div {:class (stl/css :permissions-page-row)}
         [:> checkbox* {:id (dm/str id-prefix "-page-" page-id)
                        :class (stl/css :permissions-checkbox)
                        :label (:name page)
                        :checked true
                        :disabled true}]
         [:span {:class (stl/css :permissions-current-tag)}
          (tr "common.share-link.current-tag")]]

        [:*
         [:div {:class (stl/css :permissions-select-all-row)}
          [:> checkbox* {:id (dm/str id-prefix "-view-all")
                         :class (stl/css :permissions-checkbox)
                         :label (tr "common.share-link.view-all")
                         :checked all-selected?
                         :on-change on-toggle-all}]
          [:span {:class (stl/css :permissions-page-count)}
           (tr "common.share-link.page-shared" (i18n/c (count selected)))]]

         [:ul {:class (stl/css :permissions-pages-selection)}
          (for [{:keys [id name]} pages]
            (let [checked?       (contains? selected id)
                  only-selected? (and checked? (= 1 (count selected)))]
               [:li {:class (stl/css :permissions-page-row)
                     :key (dm/str id)}
                [:> checkbox* {:id (dm/str id-prefix "-page-" id)
                               :class (stl/css :permissions-checkbox)
                              :label name
                              :checked checked?
                              :disabled only-selected?
                              :on-change #(on-checked-page id %)}]
               (when (= page-id id)
                 [:span {:class (stl/css :permissions-current-tag)}
                  (tr "common.share-link.current-tag")])]))]])]]))

(mf/defc permissions-section*
  {::mf/private true}
  [{:keys [file page id-prefix link-options on-toggle-all on-checked-page
           on-comment-change on-inspect-change]}]
  (let [locale      (mf/deref i18n/locale)
        selected    (:pages link-options)
        permissions (mf/with-memo [locale]
                      [{:id "team" :label (tr "common.share-link.team-members")}
                       {:id "all"  :label (tr "common.share-link.all-users")}])]

    [:div {:class (stl/css :permissions-section)}
     [:div {:class (stl/css :permissions-content)}
      [:> permissions-page-selection* {:file file
                                       :page page
                                       :id-prefix id-prefix
                                       :selected selected
                                       :on-toggle-all on-toggle-all
                                       :on-checked-page on-checked-page}]

      [:> permissions-select-row* {:label (tr "common.share-link.permissions-can-comment")
                                   :value (:who-comment link-options)
                                   :options permissions
                                   :on-change on-comment-change}]

      [:> permissions-select-row* {:label (tr "common.share-link.permissions-can-inspect")
                                   :value (:who-inspect link-options)
                                   :options permissions
                                   :on-change on-inspect-change}]]]))

(mf/defc new-link-form*
  {::mf/private true}
  [{:keys [file page link-options on-toggle-all on-checked-page
           on-comment-change on-inspect-change on-cancel on-create]}]
  [:div {:class (stl/css :collapsible-link :new-link-form)}
   [:h3 {:class (stl/css :new-link-title)}
    [:> icon* {:icon-id i/detach
               :class (stl/css :new-link-title-icon)}]
    (tr "common.share-link.new-link")]
   [:> permissions-section* {:file file
                             :page page
                             :id-prefix "new-share-link"
                             :link-options link-options
                             :on-toggle-all on-toggle-all
                             :on-checked-page on-checked-page
                             :on-comment-change on-comment-change
                             :on-inspect-change on-inspect-change}]
   [:div {:class (stl/css :form-actions :create-actions)}
    [:> button* {:variant "secondary"
                 :type "button"
                 :on-click on-cancel}
     (tr "labels.cancel")]
    [:> button* {:variant "primary"
                 :type "button"
                 :on-click on-create}
     (tr "labels.create")]]])

(mf/defc links-section*
  {::mf/private true}
  [{:keys [file page links get-link-url on-request-destroy on-save
           profile-id can-edit is-admin create-link? link-options
           on-toggle-all on-checked-page on-comment-change
           on-inspect-change on-open-create on-cancel-create
           on-create-link]}]
  (let [title (dm/str (tr "common.share-link.links-title")
                      " (" (count links) ")")]
    [:section {:class (stl/css :links-section)
               :aria-labelledby "share-links-title"}
      [:div {:class (stl/css :links-header)}
       [:h3 {:id "share-links-title"
             :class (stl/css :collapsible-title
                             :collapsible-title-panel
                             :links-header-title)}
        title]
      [:> button* {:variant "primary"
                   :type "button"
                   :disabled create-link?
                   :on-click on-open-create}
       (tr "common.share-link.new-link")]]

     [:div
      (when create-link?
        [:> new-link-form* {:file file
                            :page page
                            :link-options link-options
                            :on-toggle-all on-toggle-all
                            :on-checked-page on-checked-page
                            :on-comment-change on-comment-change
                            :on-inspect-change on-inspect-change
                            :on-cancel on-cancel-create
                            :on-create on-create-link}])
      [:ul {:class (stl/css :links-content)}
       (for [{:keys [id] :as link} links]
         [:li {:key (dm/str id)}
          [:> collapsible-link* {:file file
                                 :page page
                                 :link link
                                 :get-link-url get-link-url
                                 :on-request-destroy on-request-destroy
                                 :on-save on-save
                                 :profile-id profile-id
                                 :can-edit can-edit
                                 :is-admin is-admin}]])]]]))

(mf/defc destroy-confirmation*
  {::mf/private true}
  [{:keys [on-cancel on-destroy]}]
  (let [cancel-ref (mf/use-ref nil)

        on-cancel-ref
        (mf/use-fn
         (fn [node]
           (mf/set-ref-val! cancel-ref node)))

        on-key-down
        (fn [event]
          (when (kbd/esc? event)
            (dom/stop-propagation event)
            (on-cancel event)))]

    (mf/with-effect []
      (some-> (mf/ref-val cancel-ref) dom/focus!))

    [:div {:class (stl/css :confirm)
           :role "alertdialog"
           :aria-modal true
           :aria-labelledby "share-link-title"
           :aria-describedby "share-link-confirm-description"
           :tab-index "-1"
           :on-key-down on-key-down}

     [:div {:id "share-link-confirm-description"
            :class (stl/css :confirm-description)}
      (tr "common.share-link.confirm-deletion-link-description")]

     [:div {:class (stl/css :confirm-actions)}
      [:> button* {:variant "secondary"
                   :type "button"
                   :on-ref on-cancel-ref
                   :on-click on-cancel}
       (tr "labels.cancel")]
      [:> button* {:variant "destructive"
                   :type "button"
                   :on-click on-destroy}
       (tr "common.share-link.destroy-link")]]]))

(mf/defc modal-content*
  {::mf/private true}
  [{:keys [file page on-request-destroy]}]
  (let [share-links      (mf/deref refs/share-links)
        router           (mf/deref refs/router)
        route            (mf/deref refs/route)
        zoom-type        (mf/deref refs/viewer-zoom-type)
        profile          (mf/deref refs/profile)
        permissions      (mf/deref refs/permissions)

        page-ids         (dm/get-in file [:data :pages])
        all-page-ids     (into #{} page-ids)

        show-links?      (contains? cf/flags :shared-links)

        create-link?*    (mf/use-state false)
        create-link?     (deref create-link?*)

        link-options*    (mf/use-state
                          {:pages #{(:id page)}
                           :who-comment "team"
                           :who-inspect "team"})
        link-options     (deref link-options*)

        get-link-url
        (mf/use-fn
         (mf/deps router route page-ids zoom-type)
         (fn [link]
           (link->url router route page-ids zoom-type link)))

        on-toggle-all
        (fn [_event]
          (swap! link-options*
                 (fn [{:keys [pages] :as state}]
                    (if (= pages all-page-ids)
                      (assoc state :pages #{(:id page)})
                      (assoc state :pages all-page-ids)))))

        on-checked-page
        (fn [page-id event]
          (let [checked? (dom/checked? (dom/get-target event))]
            (swap! link-options*
                   (fn [{:keys [pages] :as state}]
                     (let [pages (if checked?
                                   (conj pages page-id)
                                   (disj pages page-id))]
                       (if (seq pages)
                         (assoc state :pages pages)
                         state))))))

        on-open-create
        (fn [_]
          (reset! link-options* {:pages #{(:id page)}
                                 :who-comment "team"
                                 :who-inspect "team"})
          (reset! create-link?* true))

        on-cancel-create
        (fn [_]
          (reset! link-options* {:pages #{(:id page)}
                                 :who-comment "team"
                                 :who-inspect "team"})
          (reset! create-link?* false))

        on-create-link
        (fn [_]
          (let [params (link-params link-options)
                params (assoc params :file-id (:id file))]
            (st/emit! (dc/create-share-link params)
                      (ev/event {::ev/name "create-share-link"
                                 ::ev/origin "viewer"
                                 :can-comment (:who-comment params)
                                 :can-inspect-code (:who-inspect params)}))
            (reset! create-link?* false)))

        on-save-link
        (fn [params]
          (st/emit! (dc/update-share-link params)))

        on-inspect-change
        (fn [value]
          (swap! link-options* assoc :who-inspect value))

        on-comment-change
        (fn [value]
          (swap! link-options* assoc :who-comment value))]

    [:div {:class (stl/css :modal-content)}
     (if show-links?
       [:> links-section* {:file file
                           :page page
                           :links share-links
                           :get-link-url get-link-url
                           :on-request-destroy on-request-destroy
                           :on-save on-save-link
                           :profile-id (:id profile)
                           :can-edit (:can-edit permissions)
                           :is-admin (:is-admin permissions)
                           :create-link? create-link?
                           :link-options link-options
                           :on-toggle-all on-toggle-all
                           :on-checked-page on-checked-page
                           :on-comment-change on-comment-change
                           :on-inspect-change on-inspect-change
                           :on-open-create on-open-create
                           :on-cancel-create on-cancel-create
                           :on-create-link on-create-link}]
       [:section {:class (stl/css :main-section)}
        (if create-link?
        [:> new-link-form* {:file file
                            :page page
                            :link-options link-options
                              :on-toggle-all on-toggle-all
                              :on-checked-page on-checked-page
                              :on-comment-change on-comment-change
                              :on-inspect-change on-inspect-change
                              :on-cancel on-cancel-create
                              :on-create on-create-link}]
          [:> button* {:variant "primary"
                       :type "button"
                       :on-click on-open-create}
           (tr "common.share-link.new-link")])])]))

(mf/defc modal
  {::mf/register modal/components
   ::mf/register-as :share-link-crud
   ::mf/wrap-props false}
  [{:keys [file page]}]
  (let [link-to-destroy* (mf/use-state nil)
        link-to-destroy  (deref link-to-destroy*)

        dialog-ref       (mf/use-ref nil)
        focus-target*    (mf/use-ref nil)

        on-close
        (mf/use-fn
         (fn [event]
           (dom/prevent-default event)
           (modal/hide!)))

        on-request-destroy
        (mf/use-fn
         (fn [link event]
           (mf/set-ref-val! focus-target* (.-currentTarget event))
           (reset! link-to-destroy* link)))

        on-destroy-link
        (fn [_]
          (let [link link-to-destroy]
            (mf/set-ref-val! focus-target* :dialog)
            (reset! link-to-destroy* nil)
            (st/emit! (dc/delete-share-link link))))

        on-cancel-destroy
        (fn [_]
          (reset! link-to-destroy* nil))]

    (mf/with-effect []
      (some-> (mf/ref-val dialog-ref) dom/focus!))

    (mf/with-effect [link-to-destroy]
      (when (nil? link-to-destroy)
        (when-let [target (mf/ref-val focus-target*)]
          (mf/set-ref-val! focus-target* nil)
          (if (= target :dialog)
            (some-> (mf/ref-val dialog-ref) dom/focus!)
            (some-> target dom/focus!)))))

    [:div {:class (stl/css :modal)}
     [:div {:ref dialog-ref
            :class (stl/css :modal-inner)
            :role "dialog"
            :aria-modal true
            :aria-labelledby "share-link-title"
            :tab-index "-1"}
      [:div {:class (stl/css :modal-header)}
       [:h2 {:id "share-link-title"
             :class (stl/css :modal-title)}
        (tr "common.share-link.title")]
       [:> icon-button* {:variant "ghost"
                         :class (stl/css :modal-close-button)
                         :aria-label (tr "labels.close")
                         :icon i/close
                         :on-click on-close}]]

      [:div {:class (stl/css :modal-scroll)
             :hidden (some? link-to-destroy)}
       [:> modal-content* {:file file
                           :page page
                           :on-request-destroy on-request-destroy}]]

      (when (some? link-to-destroy)
        [:> destroy-confirmation* {:on-cancel on-cancel-destroy
                                   :on-destroy on-destroy-link}])]]))
