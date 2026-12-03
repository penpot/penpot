;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.dashboard.change-owner
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.schema :as sm]
   [app.common.uuid :as uuid]
   [app.main.data.modal :as modal]
   [app.main.ui.components.forms :as fm]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.util.i18n :as i18n :refer [tr]]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(def ^:private schema:leave-modal-form
  [:map {:title "LeaveModalForm"}
   [:member-id ::sm/uuid]])

(defn get-new-owner-candidates
  "The members of the team who can take it over when `profile` leaves:
  everybody else but the Viewers of the organization, who can only be
  viewers in its teams. With only Viewers left, the organization owner
  `organization-owner-id` takes it over, unless they are who leaves."
  [members profile organization-owner-id]
  (let [others     (remove #(= (:email %) (:email profile)) members)
        candidates (into [] (remove :is-organization-viewer) others)]
    (if (and (empty? candidates)
             (seq others)
             (some? organization-owner-id)
             (not= organization-owner-id (:id profile)))
      [{:id organization-owner-id
        :name (tr "modals.leave-and-reassign.organization-owner")}]
      candidates)))

(defn get-default-new-owner
  "The candidate offered first to take the team over: an admin, when one
  of them is."
  [candidates]
  (or (d/seek :is-admin candidates)
      (first candidates)))

(mf/defc leave-and-reassign-modal
  {::mf/register modal/components
   ::mf/register-as :leave-and-reassign}
  [{:keys [profile team accept]}]
  (let [form        (fm/use-form :schema schema:leave-modal-form :initial {})
        members     (get-new-owner-candidates (get team :members)
                                              profile
                                              (dm/get-in team [:organization :owner-id]))

        options
        (into [{:value ""
                :label (tr "modals.leave-and-reassign.select-member-to-promote")}]
              (map #(hash-map :label (:name %) :value (str (:id %))))
              members)

        on-accept
        (fn [_]
          (let [member-id (get-in @form [:clean-data :member-id])]
            (accept member-id)))]

    [:div {:class (stl/css :modal-overlay)}
     [:div {:class (stl/css :modal-container)}
      [:div {:class (stl/css :modal-header)}
       [:h2 {:class (stl/css :modal-title)} (tr "modals.leave-and-reassign.title")]
       [:> icon-button* {:variant "ghost"
                         :tooltip-class (stl/css :modal-close-btn)
                         :aria-label (tr "labels.close")
                         :icon i/close
                         :on-click modal/hide!}]]

      [:div {:class (stl/css :modal-content)}
       [:p {:class (stl/css :modal-msg)}
        (tr "modals.leave-and-reassign.hint1" (:name team))]

       (if (empty? members)
         [:p {:class (stl/css :modal-msg)}
          (tr "modals.leave-and-reassign.forbidden")]
         [:*
          [:& fm/form {:form form}
           [:& fm/select {:name :member-id
                          :options options}]]])]

      [:div {:class (stl/css :modal-footer)}
       [:div {:class (stl/css :action-buttons)}
        [:> button* {:variant "secondary"
                     :type "button"
                     :on-click modal/hide!}
         (tr "labels.cancel")]

        [:> button* {:variant (if (:valid @form) "destructive" "primary")
                     :type "button"
                     :disabled (not (:valid @form))
                     :on-click on-accept}
         (tr "modals.leave-and-reassign.promote-and-leave")]]]]]))



(mf/defc ^:private team-member-select*
  [{:keys [team profile organization-owner-id form field-name default-member-id]}]
  (let [candidates (get-new-owner-candidates (get team :members) profile organization-owner-id)
        options    (->> candidates
                        (map #(hash-map :label (:name %) :value (str (:id %)))))]
    [:div {:class (stl/css :team-select-container)}
     [:div {:class (stl/css :team-name)} (:name team)]
     (if (empty? candidates)
       [:p {:class (stl/css :modal-msg)}
        (tr "modals.leave-and-reassign.forbidden")]
       [:& fm/select {:name field-name
                      :select-class (stl/css :team-member)
                      :dropdown-class (stl/css :team-member)
                      :options options
                      :form form
                      :default default-member-id}])]))

(defn- make-leave-organization-modal-form-schema [teams]
  (into
   [:map {:title "LeaveOrgModalForm"}]
   (for [team teams]
     [(keyword (str "member-id-" (:id team))) ::sm/text])))


(mf/defc leave-and-reassign-organization-modal
  {::mf/register modal/components
   ::mf/register-as :leave-and-reassign-organization
   ::mf/wrap [mf/memo]}
  [{:keys [profile organization-owner-id teams-to-transfer num-teams-to-delete accept] :as props}]
  (let [schema (mf/with-memo [teams-to-transfer]
                 (make-leave-organization-modal-form-schema teams-to-transfer))
        ;; Compute initial values for each team select
        team-fields (mf/with-memo [teams-to-transfer organization-owner-id]
                      (for [team teams-to-transfer]
                        (let [candidates        (get-new-owner-candidates (get team :members) profile organization-owner-id)
                              default-member    (get-default-new-owner candidates)
                              default-member-id (if default-member (str (:id default-member)) "")
                              field-name        (keyword (str "member-id-" (:id team)))]
                          {:team team
                           :field-name field-name
                           :default-member-id default-member-id})))

        initial-values (mf/with-memo [team-fields]
                         (d/index-by :field-name :default-member-id team-fields))

        form (fm/use-form :schema schema :initial initial-values)

        all-valid? (every?
                    (fn [{:keys [field-name]}]
                      (let [val (get-in @form [:clean-data field-name])]
                        (not (str/blank? val))))
                    team-fields)

        on-accept (fn [_]
                    (let [teams-to-transfer (mapv (fn [{:keys [team field-name]}]
                                                    (let [val (get-in @form [:clean-data field-name])]
                                                      {:id (:id team)
                                                       :reassign-to (uuid/parse val)}))
                                                  team-fields)]
                      (accept {:teams-to-transfer teams-to-transfer})))]
    [:div {:class (stl/css :modal-overlay)}
     [:div {:class (stl/css :modal-organization-container)}
      [:div {:class (stl/css :modal-header)}
       [:h2 {:class (stl/css :modal-organization-title)} (tr "modals.before-leave-organization.title")]
       [:> icon-button* {:variant "ghost"
                         :tooltip-class (stl/css :modal-close-btn)
                         :aria-label (tr "labels.close")
                         :icon i/close
                         :on-click modal/hide!}]]

      [:div {:class (stl/css :modal-content)}
       (if (zero? num-teams-to-delete)
         [:p {:class (stl/css :modal-organization-msg)}
          (tr "modals.leave-organization-and-reassign.hint")]
         [:*
          [:p {:class (stl/css :modal-organization-msg)}
           (tr "modals.leave-organization-and-reassign.hint-delete")]
          [:p {:class (stl/css :modal-organization-msg)}
           (tr "modals.leave-organization-and-reassign.hint-promote")]])
       [:& fm/form {:form form}
        [:div {:class (stl/css :teams-container)}
         (for [{:keys [team field-name default-member-id]} team-fields]
           ^{:key (:id team)}
           [:> team-member-select* {:team team
                                    :profile profile
                                    :organization-owner-id organization-owner-id
                                    :form form
                                    :field-name field-name
                                    :default-member-id default-member-id}])]]]

      [:div {:class (stl/css :modal-footer)}
       [:div {:class (stl/css :action-buttons)}
        [:> button* {:variant "secondary"
                     :type "button"
                     :on-click modal/hide!}
         (tr "labels.cancel")]

        [:> button* {:variant (if all-valid? "destructive" "primary")
                     :type "button"
                     :disabled (not all-valid?)
                     :on-click on-accept}
         (tr "modals.leave-and-reassign.promote-and-leave")]]]]]))
