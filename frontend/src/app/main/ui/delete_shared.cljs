;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.delete-shared
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.main.data.modal :as modal]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.layout.modal :refer [modal-header* modal-content* modal-footer*]]
   [app.main.ui.ds.notifications.context-notification :refer [context-notification*]]
   [app.main.ui.modal :refer [dialog*]]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [rumext.v2 :as mf]))

(def ^:private noop (constantly nil))

(defn- distinct-references
  "The `[file-id file-name]` pairs of `references` without repeated files: a
  file that uses several of the libraries is listed once."
  [references]
  (into [] (d/distinct-xf first) references))

(mf/defc delete-shared-dialog
  {::mf/register modal/components
   ::mf/register-as :delete-shared-libraries
   ::mf/wrap-props false}
  [{:keys [ids on-accept on-cancel accept-style origin count-libraries]}]
  (let [references*  (mf/use-state nil)
        references   (deref references*)

        on-accept    (or on-accept noop)
        on-cancel    (or on-cancel noop)

        cancel-label (tr "labels.cancel")
        accept-style (or accept-style :danger)

        title        (case origin
                       :delete    (tr "modals.delete-shared-confirm.title" (i18n/c count-libraries))
                       :unpublish (tr "modals.unpublish-shared-confirm.title" (i18n/c count-libraries))
                       :move      (tr "modals.move-shared-confirm.title" (i18n/c count-libraries)))

        subtitle     (case origin
                       :delete    (tr "modals.delete-shared-confirm.message" (i18n/c count-libraries))
                       :unpublish (tr "modals.unpublish-shared-confirm.message" (i18n/c count-libraries))
                       :move      (tr "modals.move-shared-confirm.message" (i18n/c count-libraries)))

        accept-label (case origin
                       :delete    (tr "modals.delete-shared-confirm.accept" (i18n/c count-libraries))
                       :unpublish (tr "modals.unpublish-shared-confirm.accept" (i18n/c count-libraries))
                       :move      (tr "modals.move-shared-confirm.accept" (i18n/c count-libraries)))

        scd-msg      (tr "modals.delete-shared-confirm.activated.scd-message" (i18n/c count-libraries))

        hint         (case origin
                       :delete (tr "modals.delete-shared-confirm.warning" (i18n/c count-libraries))
                       :unpublish (tr "modals.unpublish-shared-confirm.warning" (i18n/c count-libraries))
                       :move nil)

        accept
        (mf/use-fn
         (mf/deps on-accept)
         (fn []
           (st/emit! (modal/hide))
           (on-accept)))

        accept-fn
        (mf/use-fn
         (mf/deps accept)
         (fn [event]
           (dom/prevent-default event)
           (accept)))

        cancel
        (mf/use-fn
         (mf/deps on-cancel)
         (fn []
           (st/emit! (modal/hide))
           (on-cancel)))

        cancel-fn
        (mf/use-fn
         (mf/deps cancel)
         (fn [event]
           (dom/prevent-default event)
           (cancel)))]

    (mf/with-effect [ids]
      (let [subscription (->> (rx/from ids)
                              (rx/filter some?)
                              (rx/mapcat #(rp/cmd! :get-library-file-references {:file-id %}))
                              (rx/mapcat identity)
                              (rx/map (juxt :id :name))
                              (rx/reduce conj [])
                              (rx/map distinct-references)
                              (rx/catch (fn [_] (rx/of [])))
                              (rx/subs! #(reset! references* %)))]
        #(rx/dispose! subscription)))

    [:> dialog* {:size "medium"
                 :on-close cancel
                 :on-enter accept}
     [:> modal-header* {:title title}]

     [:> modal-content* {:class (stl/css :modal-content)}
      (when (and (string? subtitle) (not= subtitle ""))
        [:h3 {:class (stl/css :modal-subtitle)} subtitle])
      (when (pos? (count references))
        [:*
         (when (and (string? scd-msg) (not= scd-msg ""))
           [:p {:class (stl/css :modal-scd-msg)} scd-msg])
         [:ul {:class (stl/css :element-list)}
          (for [[file-id file-name] references]
            [:li {:class (stl/css :list-item)
                  :key (dm/str file-id)}
             [:span "- " file-name]])]])
      (when (and (string? hint) (not= hint ""))
        [:> context-notification* {:level :info
                                   :appearance :ghost}
         hint])]

     [:> modal-footer* {}
      (when-not (= cancel-label :omit)
        [:> button* {:variant "secondary"
                     :type "button"
                     :on-click cancel-fn}
         cancel-label])

      [:> button* {:variant (if (= accept-style :danger) "destructive" "primary")
                   :type "button"
                   :on-click accept-fn}
       accept-label]]]))
