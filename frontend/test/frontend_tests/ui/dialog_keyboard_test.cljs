;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dialog-keyboard-test
  (:require
   [app.main.data.dashboard.shortcuts.customize :as customize]
   [app.main.data.event :as ev]
   [app.main.data.exports.assets :as exports-data]
   [app.main.data.exports.files :as exports-files-data]
   [app.main.data.modal :as modal]
   [app.main.data.profile :as profile]
   [app.main.data.shortcuts :as shortcuts]
   [app.main.repo :as repo]
   [app.main.router :as router]
   [app.main.store :as st]
   [app.main.ui.alert :as alert]
   [app.main.ui.confirm :as confirm]
   [app.main.ui.dashboard.check-updates :as check-updates]
   [app.main.ui.dashboard.team :as team]
   [app.main.ui.delete-shared :as delete-shared]
   [app.main.ui.exports.assets :as exports-assets-ui]
   [app.main.ui.exports.files :as exports-files-ui]
   [app.main.ui.modal :refer [dialog*]]
   [app.main.ui.nitrate.nitrate-activation-success-modal :as nitrate-activation-success]
   [app.main.ui.settings.delete-account :as delete-account]
   [app.main.ui.settings.import-shortcuts-diff-modal :as import-shortcuts-diff]
   [app.main.ui.settings.restore-shortcuts-modal :as restore-shortcuts]
   [app.main.ui.settings.subscription :as subscription]
   [app.main.ui.workspace.libraries :as libraries]
   [app.main.ui.workspace.plugins :as plugins]
   [app.main.ui.workspace.sidebar.options.menus.variants-help-modal :as variants-help]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.transfer-dialog :as fixture]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))
(mf/defc test-dialog*
  []
  [:> dialog* {:size "small"}
   [:div "Dialog content"]])

(defn- ^:async with-dialog
  [components type props f]
  (await
   (fixture/with-dom
     components
     (^:async fn [{:keys [window document app] :as context}]
       (let [events (atom [])]
         (await
          (mock/with-mocks*
            {globals/document document
             globals/window window
             dom/get-root (fn [] app)
             dom/get-body (fn [] (.-body document))
             i18n/tr (fn ([key] key) ([key & _] key))
             st/emit! (mock/stub (fn [& emitted] (swap! events into emitted)))}
            (await
             (fixture/with-mounted-dialog
               context type props
               (^:async fn [context]
                 (await (f (assoc context :events events)))))))))))))

(defn- find-button
  [container label]
  (some (fn [button]
          (when (= label (.-textContent button))
            button))
        (array-seq (.querySelectorAll container "button"))))

(defn- focused-dialog
  [container]
  (let [dialog (.querySelector container "[role='dialog']")]
    (t/is (some? dialog))
    (t/is (dom/active? dialog))
    dialog))

(defn- press-enter
  ([window target]
   (press-enter window target {}))
  ([window target {:keys [repeat] :or {repeat false}}]
   (let [event (new (.-KeyboardEvent window) "keydown"
                    #js {:key "Enter" :code "Enter" :bubbles true :cancelable true
                         :repeat (boolean repeat)})]
     (.dispatchEvent target event)
     event)))

(defn- press-enter-focused
  [container window]
  (press-enter window (focused-dialog container)))

(defn- event-types
  [events]
  (mapv ptk/type @events))

(t/deftest suspended-shortcuts-do-not-run-or-prevent-default
  (let [calls     (atom 0)
        prevented (atom 0)
        event     #js {:type "keydown"
                       :preventDefault (fn [] (swap! prevented inc))}
        handler   (#'shortcuts/wrap-cb :test (fn [_] (swap! calls inc)))]
    (shortcuts/suspend-shortcuts)
    (try
      (handler event)
      (t/is (= 0 @calls))
      (t/is (= 0 @prevented))
      (finally
        (shortcuts/resume-shortcuts)))
    (handler event)
    (t/is (= 1 @calls))
    (t/is (= 1 @prevented))))

(t/deftest suspended-shortcuts-allow-keyup-callbacks
  (let [types     (atom [])
        prevented (atom 0)
        event     #js {:type "keyup"
                       :preventDefault (fn [] (swap! prevented inc))}
        handler   (#'shortcuts/wrap-cb
                   :test
                   (fn [event]
                     (swap! types conj (unchecked-get event "type"))))]
    (shortcuts/suspend-shortcuts)
    (try
      (handler event)
      (t/is (= ["keyup"] @types))
      (t/is (= 1 @prevented))
      (finally
        (shortcuts/resume-shortcuts)))))

(t/deftest ^:async a-ds-dialog-suspends-shortcuts-while-open
  (let [calls     (atom 0)
        prevented (atom 0)
        event     #js {:type "keydown"
                       :preventDefault (fn [] (swap! prevented inc))}
        handler   (#'shortcuts/wrap-cb :test (fn [_] (swap! calls inc)))]
    (await
     (with-dialog
       {:test-dialog test-dialog*}
       :test-dialog
       {}
       (^:async fn [_]
         (handler event)
         (t/is (= 0 @calls))
         (t/is (= 0 @prevented)))))
    (handler event)
    (t/is (= 1 @calls))
    (t/is (= 1 @prevented))))

(t/deftest ^:async confirm-does-not-accept-enter-from-cancel
  (let [accepted (atom 0)
        canceled (atom 0)]
    (await
     (with-dialog
       {:confirm confirm/confirm-dialog}
       :confirm
       {:title "Title"
        :message "Message"
        :on-accept #(swap! accepted inc)
        :on-cancel #(swap! canceled inc)}
       (^:async fn [{:keys [container window]}]
         (let [cancel (find-button container "ds.confirm-cancel")
               accept (find-button container "ds.confirm-ok")
               event  (press-enter window cancel)]
           (t/is (some? cancel))
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @canceled))
           (.click cancel)
           (t/is (= 1 @canceled))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async alert-leaves-enter-on-focused-button-to-native-activation
  (let [accepted (atom 0)]
    (await
     (with-dialog
       {:alert alert/alert-dialog}
       :alert
       {:title "Title"
        :message "Message"
        :on-accept #(swap! accepted inc)}
       (^:async fn [{:keys [container window]}]
         (let [accept (find-button container "ds.alert-ok")
               event  (press-enter window accept)]
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async delete-shared-does-not-accept-enter-from-cancel
  (let [accepted (atom 0)
        canceled (atom 0)]
    (await
     (with-dialog
       {:delete-shared-libraries delete-shared/delete-shared-dialog}
       :delete-shared-libraries
       {:ids #{}
        :origin :delete
        :count-libraries 1
        :on-accept #(swap! accepted inc)
        :on-cancel #(swap! canceled inc)}
       (^:async fn [{:keys [container window]}]
         (let [cancel (find-button container "labels.cancel")
               accept (find-button container "modals.delete-shared-confirm.accept")
               event  (press-enter window cancel)]
           (t/is (some? cancel))
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @canceled))
           (.click cancel)
           (t/is (= 1 @canceled))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async plugin-permissions-does-not-accept-enter-from-cancel
  (let [accepted (atom 0)
        closed   (atom 0)]
    (await
     (with-dialog
       {:plugin-permissions plugins/plugins-permissions-dialog}
       :plugin-permissions
       {:plugin {:name "Test" :host "example.com" :permissions #{}}
        :on-accept #(swap! accepted inc)
        :on-close #(swap! closed inc)}
       (^:async fn [{:keys [container window]}]
         (let [cancel (find-button container "ds.confirm-cancel")
               accept (find-button container "ds.confirm-allow")
               event  (press-enter window cancel)]
           (t/is (some? cancel))
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @closed))
           (.click cancel)
           (t/is (= 1 @closed))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async plugin-permissions-update-does-not-accept-enter-from-cancel
  (let [accepted (atom 0)
        closed   (atom 0)]
    (await
     (with-dialog
       {:plugin-permissions-update plugins/plugins-permissions-updated-dialog}
       :plugin-permissions-update
       {:plugin {:name "Test" :host "example.com" :permissions #{}}
        :on-accept #(swap! accepted inc)
        :on-close #(swap! closed inc)}
       (^:async fn [{:keys [container window]}]
         (let [cancel (find-button container "ds.confirm-cancel")
               accept (find-button container "ds.confirm-allow")
               event  (press-enter window cancel)]
           (t/is (some? cancel))
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @closed))
           (.click cancel)
           (t/is (= 1 @closed))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async plugin-try-out-does-not-accept-enter-from-cancel
  (let [accepted (atom 0)
        closed   (atom 0)]
    (await
     (with-dialog
       {:plugin-try-out plugins/plugins-try-out-dialog}
       :plugin-try-out
       {:plugin {:name "Test" :host "https://example.com" :icon "icon.png"}
        :on-accept #(swap! accepted inc)
        :on-close #(swap! closed inc)}
       (^:async fn [{:keys [container window]}]
         (let [cancel (find-button container "workspace.plugins.try-out.cancel")
               accept (find-button container "workspace.plugins.try-out.try")
               event  (press-enter window cancel)]
           (t/is (some? cancel))
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @closed))
           (.click cancel)
           (t/is (= 1 @closed))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async confirm-accepts-enter-when-dialog-is-focused
  (let [accepted (atom 0)
        canceled (atom 0)]
    (await
     (with-dialog
       {:confirm confirm/confirm-dialog}
       :confirm
       {:title "Title"
        :message "Message"
        :on-accept #(swap! accepted inc)
        :on-cancel #(swap! canceled inc)}
       (^:async fn [{:keys [container window]}]
         (let [event (press-enter window (focused-dialog container))]
           (t/is (true? (.-defaultPrevented event)))
           (t/is (= 1 @accepted))
           (t/is (= 0 @canceled))))))))

(t/deftest ^:async alert-accepts-enter-when-dialog-is-focused
  (let [accepted (atom 0)]
    (await
     (with-dialog
       {:alert alert/alert-dialog}
       :alert
       {:title "Title"
        :message "Message"
        :on-accept #(swap! accepted inc)}
       (^:async fn [{:keys [container window]}]
         (let [event (press-enter window (focused-dialog container))]
           (t/is (true? (.-defaultPrevented event)))
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async delete-shared-accepts-enter-when-dialog-is-focused
  (let [accepted (atom 0)
        canceled (atom 0)]
    (await
     (with-dialog
       {:delete-shared-libraries delete-shared/delete-shared-dialog}
       :delete-shared-libraries
       {:ids #{}
        :origin :delete
        :count-libraries 1
        :on-accept #(swap! accepted inc)
        :on-cancel #(swap! canceled inc)}
       (^:async fn [{:keys [container window]}]
         (let [event (press-enter window (focused-dialog container))]
           (t/is (true? (.-defaultPrevented event)))
           (t/is (= 1 @accepted))
           (t/is (= 0 @canceled))))))))

(t/deftest ^:async plugin-permissions-accepts-enter-when-dialog-is-focused
  (let [accepted (atom 0)
        closed   (atom 0)]
    (await
     (with-dialog
       {:plugin-permissions plugins/plugins-permissions-dialog}
       :plugin-permissions
       {:plugin {:name "Test" :host "example.com" :permissions #{}}
        :on-accept #(swap! accepted inc)
        :on-close #(swap! closed inc)}
       (^:async fn [{:keys [container window]}]
         (let [event (press-enter window (focused-dialog container))]
           (t/is (true? (.-defaultPrevented event)))
           (t/is (= 1 @accepted))
           (t/is (= 0 @closed))))))))

(t/deftest ^:async plugin-permissions-update-accepts-enter-when-dialog-is-focused
  (let [accepted (atom 0)
        closed   (atom 0)]
    (await
     (with-dialog
       {:plugin-permissions-update plugins/plugins-permissions-updated-dialog}
       :plugin-permissions-update
       {:plugin {:name "Test" :host "example.com" :permissions #{}}
        :on-accept #(swap! accepted inc)
        :on-close #(swap! closed inc)}
       (^:async fn [{:keys [container window]}]
         (let [event (press-enter window (focused-dialog container))]
           (t/is (true? (.-defaultPrevented event)))
           (t/is (= 1 @accepted))
           (t/is (= 0 @closed))))))))

(t/deftest ^:async plugin-try-out-accepts-enter-when-dialog-is-focused
  (let [accepted (atom 0)
        closed   (atom 0)]
    (await
     (with-dialog
       {:plugin-try-out plugins/plugins-try-out-dialog}
       :plugin-try-out
       {:plugin {:name "Test" :host "https://example.com" :icon "icon.png"}
        :on-accept #(swap! accepted inc)
        :on-close #(swap! closed inc)}
       (^:async fn [{:keys [container window]}]
         (let [event (press-enter window (focused-dialog container))]
           (t/is (true? (.-defaultPrevented event)))
           (t/is (= 1 @accepted))
           (t/is (= 0 @closed))))))))

(t/deftest ^:async plugin-permissions-ignores-held-enter
  (let [accepted (atom 0)
        closed   (atom 0)]
    (await
     (with-dialog
       {:plugin-permissions plugins/plugins-permissions-dialog}
       :plugin-permissions
       {:plugin {:name "Test" :host "example.com" :permissions #{}}
        :on-accept #(swap! accepted inc)
        :on-close #(swap! closed inc)}
       (^:async fn [{:keys [container window]}]
         (let [event (press-enter window
                                  (focused-dialog container)
                                  {:repeat true})]
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @closed))))))))


(t/deftest ^:async variants-help-modal-accepts-enter-when-dialog-is-focused
  (await
   (with-dialog
     {:variants-help-modal variants-help/variants-help-modal}
     :variants-help-modal
     {}
     (^:async fn [{:keys [container window events]}]
       (let [event (press-enter window (focused-dialog container))]
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::modal/hide-modal] (mapv ptk/type @events))))))))

(t/deftest ^:async restore-all-modal-accepts-enter-when-dialog-is-focused
  (await
   (with-dialog
     {:restore-all-modal restore-shortcuts/restore-all-modal}
     :restore-all-modal
     {:custom-shortcuts {}}
     (^:async fn [{:keys [container window events]}]
       (let [event (press-enter-focused container window)]
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::customize/reset-all-custom-shortcuts ::modal/hide-modal]
                  (event-types events))))))))

(t/deftest ^:async import-shortcuts-diff-modal-accepts-enter-when-dialog-is-focused
  (await
   (with-dialog
     {:import-shortcuts-diff-modal import-shortcuts-diff/import-shortcuts-diff-modal}
     :import-shortcuts-diff-modal
     {:imported-shortcuts {}
      :custom-shortcuts {}
      :all-shortcuts-raw {}}
     (^:async fn [{:keys [container window events]}]
       (let [event (press-enter-focused container window)]
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::profile/update-profile-props ::modal/hide-modal]
                  (event-types events))))))))

(t/deftest ^:async delete-account-modal-does-not-accept-enter-from-dialog
  (await
   (mock/with-mocks*
     {repo/cmd! (mock/stub (fn [& _] (rx/empty)))}
     (await
      (with-dialog
        {:delete-account delete-account/delete-account-modal}
        :delete-account
        {}
        (^:async fn [{:keys [container window events]}]
          (let [event (press-enter-focused container window)]
            (t/is (false? (.-defaultPrevented event)))
            (t/is (empty? @events)))))))))

(t/deftest ^:async export-dialog-accepts-enter-when-dialog-is-focused
  (let [called (atom false)]
    (await
     (with-dialog
       {::exports-files-data/export-files exports-files-ui/export-dialog}
       ::exports-files-data/export-files
       {:team-id (random-uuid)
        :files [{:id (random-uuid)
                 :name "File"
                 :has-libraries true}]
        :unsaved false}
       (^:async fn [{:keys [container window]}]
         (await
          (mock/with-mocks*
            {exports-files-data/export-files
             (mock/stub (fn [& _]
                          (reset! called true)
                          (rx/empty)))}
            (let [event (press-enter-focused container window)]
              (t/is (true? (.-defaultPrevented event)))
              (t/is (true? @called))))))))))

(t/deftest ^:async export-shapes-dialog-accepts-enter-when-dialog-is-focused
  (await
   (with-dialog
     {:export-shapes exports-assets-ui/export-shapes-dialog}
     :export-shapes
     {:exports [{:enabled true
                 :shape {:id (random-uuid)
                         :name "Rectangle"
                         :thumbnail "data:image/png;base64,"}
                 :type :png
                 :suffix ""}]
      :origin :dashboard
      :name "export"}
     (^:async fn [{:keys [container window events]}]
       (let [event (press-enter-focused container window)]
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::modal/hide-modal
                   ::exports-data/request-multiple-export
                   ::ev/event]
                  (event-types events))))))))

(t/deftest ^:async v2-info-dialog-accepts-enter-when-dialog-is-focused
  (await
   (with-dialog
     {:v2-info libraries/v2-info-dialog}
     :v2-info
     {}
     (^:async fn [{:keys [container window events]}]
       (let [event (press-enter-focused container window)]
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::modal/hide-modal ::profile/update-profile-props]
                  (event-types events))))))))

(t/deftest ^:async nitrate-activation-success-modal-accepts-enter-when-dialog-is-focused
  (await
   (with-dialog
     {:nitrate-activation-success
      nitrate-activation-success/nitrate-activation-success-modal*}
     :nitrate-activation-success
     {}
     (^:async fn [{:keys [container window events]}]
       (let [event (press-enter-focused container window)]
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::modal/hide-modal ::router/nav-raw]
                  (event-types events))))))))

(t/deftest ^:async subscription-success-dialog-accepts-enter-when-dialog-is-focused
  (await
   (with-dialog
     {:subscription-success subscription/subscription-success-dialog}
     :subscription-success
     {:subscription-name "professional"}
     (^:async fn [{:keys [container window events]}]
       (let [event (press-enter-focused container window)]
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::ev/event ::modal/hide-modal]
                  (event-types events))))))))

(t/deftest ^:async nitrate-contact-sales-dialog-accepts-enter-without-billing
  (await
   (with-dialog
     {:nitrate-contact-sales-dialog subscription/nitrate-contact-sales-dialog}
     :nitrate-contact-sales-dialog
     {:subscription-type "enterprise"
      :has-billing-access? false}
     (^:async fn [{:keys [container window events]}]
       (let [opened (atom nil)]
         (await
          (mock/with-mocks*
            {dom/open-new-window (mock/stub (fn [uri & _] (reset! opened uri)))}
            (let [event (press-enter-focused container window)]
              (t/is (true? (.-defaultPrevented event)))
              (t/is (= "mailto:sales@penpot.app?subject=Switch%20to%20the%20enterprise%20plan"
                       @opened))
              (t/is (empty? @events))))))))))

(t/deftest ^:async nitrate-contact-sales-dialog-accepts-enter-with-billing
  (await
   (with-dialog
     {:nitrate-contact-sales-dialog subscription/nitrate-contact-sales-dialog}
     :nitrate-contact-sales-dialog
     {:subscription-type "enterprise"
      :has-billing-access? true}
     (^:async fn [{:keys [container window events]}]
       (let [event (press-enter-focused container window)]
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::modal/hide-modal ::router/nav-raw]
                  (event-types events))))))))

(t/deftest ^:async nitrate-cancel-contact-sales-dialog-accepts-enter-when-dialog-is-focused
  (await
   (with-dialog
     {:nitrate-cancel-contact-sales-dialog
      subscription/nitrate-cancel-contact-sales-dialog}
     :nitrate-cancel-contact-sales-dialog
     {:email "user@example.com"}
     (^:async fn [{:keys [container window events]}]
       (let [opened (atom nil)]
         (await
          (mock/with-mocks*
            {dom/open-new-window (mock/stub (fn [uri & _] (reset! opened uri)))}
            (let [event (press-enter-focused container window)]
              (t/is (true? (.-defaultPrevented event)))
              (t/is (str/starts-with?
                     (or @opened "")
                     "mailto:sales@penpot.app?subject=Request%20to%20Cancel"))
              (t/is (str/includes? (or @opened "") "user%40example.com"))
              (t/is (empty? @events))))))))))

(t/deftest ^:async invite-restricted-members-modal-accepts-enter-when-dialog-is-focused
  (let [accepted (atom 0)]
    (await
     (with-dialog
       {:invite-restricted-members team/invite-restricted-members-modal}
       :invite-restricted-members
       {:blocked-emails ["blocked@example.com"]
        :on-accept #(swap! accepted inc)}
       (^:async fn [{:keys [container window events]}]
         (let [event (press-enter-focused container window)]
           (t/is (true? (.-defaultPrevented event)))
           (t/is (= 1 @accepted))
           (t/is (= [::modal/hide-modal] (event-types events)))))))))

(t/deftest ^:async invitation-modal-accepts-enter-when-dialog-is-focused
  (let [confirmed (atom 0)]
    (await
     (with-dialog
       {:invitation-modal team/invitation-modal}
       :invitation-modal
       {:selected [{:email "invited@example.com" :role :editor}]
        :delete true
        :on-confirm #(swap! confirmed inc)}
       (^:async fn [{:keys [container window events]}]
         (let [event (press-enter-focused container window)]
           (t/is (true? (.-defaultPrevented event)))
           (t/is (= 1 @confirmed))
           (t/is (empty? @events))))))))

(t/deftest ^:async check-updates-unable-modal-accepts-enter-when-dialog-is-focused
  (let [tried (atom false)]
    (await
     (with-dialog
       {:check-updates-unable check-updates/check-updates-unable-modal*}
       :check-updates-unable
       {}
       (^:async fn [{:keys [container window events]}]
         (await
          (mock/with-mocks*
            {check-updates/check-for-updates!
             (mock/stub (fn [& _] (reset! tried true)))}
            (let [event (press-enter-focused container window)]
              (t/is (true? (.-defaultPrevented event)))
              (t/is (true? @tried))
              (t/is (= [::modal/hide-modal] (event-types events)))))))))))

(t/deftest ^:async check-updates-uptodate-modal-accepts-enter-when-dialog-is-focused
  (await
   (with-dialog
     {:check-updates-uptodate check-updates/check-updates-uptodate-modal*}
     :check-updates-uptodate
     {:version "1.2.3"}
     (^:async fn [{:keys [container window events]}]
       (let [event (press-enter-focused container window)]
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::modal/hide-modal] (event-types events))))))))

(t/deftest ^:async check-updates-available-modal-accepts-enter-when-dialog-is-focused
  (await
   (with-dialog
     {:check-updates-available check-updates/check-updates-available-modal*}
     :check-updates-available
     {:installed "1.0.0"
      :latest "1.1.0"
      :highlights []}
     (^:async fn [{:keys [container window events]}]
       (let [opened (atom nil)]
         (await
          (mock/with-mocks*
            {dom/open-new-window (mock/stub (fn [uri & _] (reset! opened uri)))}
            (let [event (press-enter-focused container window)]
              (t/is (true? (.-defaultPrevented event)))
              (t/is (= "https://penpot.app/release-notes" @opened))
              (t/is (= [::ev/event] (event-types events)))))))))))
