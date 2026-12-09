;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.dashboard.organization-viewer-banner
  (:require-macros [app.main.style :as stl])
  (:require
   [app.main.data.team :as dtm]
   [app.main.ui.ds.notifications.context-notification :refer [context-notification*]]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(mf/defc organization-viewer-banner*
  "Explains why the Personal Projects of a Viewer in an organization are
  read-only. Renders nothing for any other team."
  [{:keys [team]}]
  (when-let [organization (dtm/get-viewer-organization team)]
    [:div {:class (stl/css :organization-viewer-banner)}
     [:> context-notification* {:level :info}
      (tr "dashboard.personal-projects.organization-viewer" (:name organization))]]))
