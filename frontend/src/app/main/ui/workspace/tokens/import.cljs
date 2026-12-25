(ns app.main.ui.workspace.tokens.import
  (:require
   [app.main.data.modal :as modal]
   [app.main.ui.ds.layout.modal :refer [modal-header*]]
   [app.main.ui.modal :refer [dialog*]]
   [app.main.ui.workspace.tokens.import.modal :refer [import-modal-body*]]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(mf/defc import-modal*
  {::mf/register modal/components
   ::mf/register-as :tokens/import}
  []
  [:> dialog* {:size "medium"}
   [:> modal-header* {:title (tr "workspace.tokens.import-tokens")}]
   [:> import-modal-body*]])
