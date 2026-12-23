;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.file-restored-modal
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.time :as ct]
   [app.main.data.modal :as modal]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.ds.layout.modal :refer [modal-header* modal-content* modal-footer*]]
   [app.main.ui.modal :refer [dialog*]]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(defn- restored-message
  "Who restored which version: the version by its `label`, else by its
  date, else as an earlier version."
  [fullname label created-at]
  (let [date (some-> created-at (ct/format-inst "PPp"))]
    (cond
      (and fullname label) (tr "workspace.file-restored.message-label" fullname label)
      label                (tr "workspace.file-restored.message-label-anonymous" label)
      (and fullname date)  (tr "workspace.file-restored.message-date" fullname date)
      date                 (tr "workspace.file-restored.message-date-anonymous" date)
      fullname             (tr "workspace.file-restored.message" fullname)
      :else                (tr "workspace.file-restored.message-anonymous"))))

#_{:clojure-lsp/ignore [:clojure-lsp/unused-public-var]}
(mf/defc file-restored-modal*
  "Tells a peer that another user restored a version of the open file,
  which was reloaded, and whether their edits not saved yet were lost."
  {::mf/register modal/components
   ::mf/register-as :file-restored}
  ;; The modal wrapper passes the props map without camelCasing its keys,
  ;; so every prop of this component must be a one-word name.
  [{:keys [fullname label date unsaved]}]
  (let [on-close (mf/use-fn #(st/emit! (modal/hide)))]
    [:> dialog* {:size "medium"
                 :hide-close true
                 :on-close on-close
                 :on-enter on-close}
     [:> modal-header* {:title (tr "workspace.file-restored.title")}]
     [:> modal-content* {:class (stl/css :modal-content)}
      [:> text* {:as "p" :typography t/body-large :class (stl/css :modal-text)}
       (restored-message fullname label date)]
      (when unsaved
        [:> text* {:as "p" :typography t/body-large :class (stl/css :modal-text)}
         (tr "workspace.file-restored.unsaved-changes")])]
     [:> modal-footer* {}
      [:> button* {:on-click on-close
                   :variant "primary"}
       (tr "workspace.file-restored.accept")]]]))
