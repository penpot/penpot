;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.tokens.sidebar
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.files.tokens :as cfo]
   [app.common.types.tokens-lib :as ctob]
   [app.config :as cf]
   [app.main.data.modal :as modal]
   [app.main.refs :as refs]
   [app.main.ui.components.title-bar :refer [title-bar*]]
   [app.main.ui.context :as ctx]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.layout.menu :refer [menu* menu-item*]]
   [app.main.ui.hooks :as h]
   [app.main.ui.hooks.resize :refer [use-resize-hook]]
   [app.main.ui.workspace.sidebar.scroll :as sc]
   [app.main.ui.workspace.tokens.management :refer [tokens-section*]]
   [app.main.ui.workspace.tokens.sets :as tsets]
   [app.main.ui.workspace.tokens.sets.context-menu :refer [token-set-context-menu*]]
   [app.main.ui.workspace.tokens.sets.lists :as tsetslist]
   [app.main.ui.workspace.tokens.themes :refer [themes-header*]]
   [app.main.ui.workspace.tokens.tokens-source :refer [tokens-source-info*]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [rumext.v2 :as mf]
   [shadow.resource]))

;; Components ------------------------------------------------------------------

(mf/defc token-sets-list*
  {::mf/private true}
  []
  (let [tokens-lib
        (mf/use-ctx ctx/tokens-lib)

        token-sets
        (some-> tokens-lib (ctob/get-set-tree))

        selected-token-set-id
        (mf/deref refs/selected-token-set-id)

        {:keys [token-set-edition-id
                token-set-new-path]}
        (mf/deref refs/workspace-tokens)]

    (if (and (empty? token-sets)
             (not token-set-new-path))

      (when-not token-set-new-path
        [:> tsetslist/inline-add-button*])

      [:> h/sortable-container* {}
       [:> tsets/sets-list*
        {:tokens-lib tokens-lib
         :new-path token-set-new-path
         :edition-id token-set-edition-id
         :selected selected-token-set-id}]])))

(mf/defc token-management-section*
  {::mf/private true}
  [{:keys [resize-height current-file-data] :as props}]

  (let [can-edit-tokens?
        (mf/use-ctx ctx/can-edit-tokens?)

        tokens-source
        (mf/with-memo [current-file-data]
          (cfo/get-effective-tokens-source current-file-data))]
    [:*
     [:> token-set-context-menu*]
     [:section {:data-testid "token-management-sidebar"
                :class (stl/css :token-management-section-wrapper)
                :style {"--resize-height" (str resize-height "px")}}
      [:> tokens-source-info* {:tokens-source tokens-source
                               :file-id (:id current-file-data)}]
      [:> themes-header* {:tokens-source tokens-source}]
      [:div {:class (stl/css :sidebar-header)}
       [:> title-bar* {:title (tr "labels.sets")}
        (when can-edit-tokens?
          [:> tsetslist/add-button*])]]

      [:> token-sets-list* props]]]))

(mf/defc import-export-button*
  []
  (let [show-menu* (mf/use-state false)
        show-menu? (deref show-menu*)

        can-edit-tokens?
        (mf/use-ctx ctx/can-edit-tokens?)

        toggle-menu
        (mf/use-fn
         (fn [event]
           (dom/stop-propagation event)
           (swap! show-menu* not)))

        ;; The workspace takes Enter and Space as shortcuts: the button
        ;; opens the menu on its own keydown.
        on-menu-button-key-down
        (mf/use-fn
         (mf/deps toggle-menu)
         (fn [event]
           (when (or (kbd/enter? event) (kbd/space? event))
             (dom/prevent-default event)
             (toggle-menu event))))

        on-menu-open-change
        (mf/use-fn
         (fn [open]
           (reset! show-menu* open)))

        on-export
        (mf/use-fn
         (fn []
           (modal/show! :tokens/export {})))

        on-modal-show
        (mf/use-fn
         (fn []
           (modal/show! :tokens/import {})))

        open-settings-modal
        (mf/use-fn
         (fn [event]
           (dom/stop-propagation event)
           (modal/show! :tokens/settings {})))]

    [:div {:class (stl/css :import-export-button-wrapper)}
     [:> menu* {:is-open show-menu?
                :on-open-change on-menu-open-change
                :placement "top end"
                :is-dense true
                :class (stl/css :import-export-menu)
                :trigger
                (mf/html
                 [:> button* {:on-click toggle-menu
                              :on-key-down on-menu-button-key-down
                              :type "button"
                              :icon i/import-export
                              :variant "secondary"}
                  (tr "workspace.tokens.tools")])}
      (when can-edit-tokens?
        [:> menu-item* {:id "import"
                        :on-action on-modal-show}
         (tr "labels.import")])
      [:> menu-item* {:id "export"
                      :on-action on-export}
       (tr "labels.export")]]

     (when (and can-edit-tokens? (contains? cf/flags :token-base-font-size))
       [:> icon-button* {:variant "secondary"
                         :icon i/settings
                         :aria-label "Settings"
                         :on-click open-settings-modal}])]))

(mf/defc tokens-sidebar-tab*
  [{:keys [scroll-store] :as props}]
  (let [{on-pointer-down-pages :on-pointer-down
         on-lost-pointer-capture-pages :on-lost-pointer-capture
         on-pointer-move-pages :on-pointer-move
         size-pages-opened :size}
        (use-resize-hook :tokens 200 38 "0.6" :y false nil)
        current-file-data
        (mf/deref refs/workspace-data)

        can-edit-file?
        (mf/use-ctx ctx/can-edit?)

        can-edit-tokens?
        (mf/with-memo [can-edit-file? current-file-data]
          (and can-edit-file?
               (cfo/editable-tokens? current-file-data)))

        set-id
        (mf/deref refs/selected-token-set-id)

        tokens-ref
        (mf/use-ref nil)

        on-scroll-save
        (mf/use-fn
         (mf/deps set-id)
         (fn [event]
           (sc/save-scroll! scroll-store [:tokens set-id] event)))]

    (sc/use-restore-scroll scroll-store :tokens set-id tokens-ref)

    [:> (mf/provider ctx/can-edit-tokens?) {:value can-edit-tokens?}
     [:div {:class (stl/css :sidebar-wrapper)}
      [:> token-management-section*
       {:resize-height size-pages-opened
        :current-file-data current-file-data}]
      [:article {:class (stl/css :tokens-section-wrapper)
                 :data-testid "tokens-sidebar"
                 :data-scroll-container true
                 :on-scroll on-scroll-save
                 :ref tokens-ref}
       [:div {:class (stl/css :resize-area-horiz)
              :on-pointer-down on-pointer-down-pages
              :on-lost-pointer-capture on-lost-pointer-capture-pages
              :on-pointer-move on-pointer-move-pages}
        [:div {:class (stl/css :resize-handle-horiz)}]]
       [:> tokens-section* props]]
      [:> import-export-button*]]]))
