;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.tokens.settings
  (:require
   [app.main.data.modal :as modal]
   [app.main.ui.ds.layout.modal :refer [modal-header*]]
   [app.main.ui.modal :refer [dialog*]]
   [app.main.ui.workspace.tokens.settings.menu :refer [token-settings*]]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(mf/defc token-settings-modal*
  {::mf/register modal/components
   ::mf/register-as :tokens/settings}
  []
  [:> dialog* {:size "medium"
               :data-testid "token-font-settings-modal"}
   [:> modal-header* {:title (tr "workspace.tokens.settings")}]
   [:> token-settings*]])
