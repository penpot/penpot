;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.sidebar
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.common.files.tokens :as cfo]
   [app.common.types.tokens-lib :as ctob]
   [app.config :as cf]
   [app.main.constants :refer [left-sidebar-default-max-width
                               left-sidebar-default-width
                               right-sidebar-default-max-width
                               right-sidebar-default-width]]
   [app.main.data.common :as dcm]
   [app.main.data.event :as ev]
   [app.main.data.style-dictionary :as sd]
   [app.main.data.tokenscript :as ts]
   [app.main.data.workspace :as dw]
   [app.main.features :as features]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.context :as ctx]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.main.ui.ds.layout.tab-switcher :refer [tab-switcher*]]
   [app.main.ui.hooks :as hooks]
   [app.main.ui.hooks.resize :refer [use-resize-hook]]
   [app.main.ui.workspace.comments :refer [comments-sidebar*]]
   [app.main.ui.workspace.compare.detail :refer [compare-detail*]]
   [app.main.ui.workspace.compare.list :refer [compare-list*]]
   [app.main.ui.workspace.left-header :refer [left-header*]]
   [app.main.ui.workspace.review.panel :refer [review-panel*]]
   [app.main.ui.workspace.right-header :refer [right-header*]]
   [app.main.ui.workspace.sidebar.assets :refer [assets-toolbox*]]
   [app.main.ui.workspace.sidebar.debug :refer [debug-panel*]]
   [app.main.ui.workspace.sidebar.history :refer [history-toolbox*]]
   [app.main.ui.workspace.sidebar.layers :refer [layers-toolbox*]]
   [app.main.ui.workspace.sidebar.options :refer [options-toolbox*]]
   [app.main.ui.workspace.sidebar.scale :refer [scale-sidebar*]]
   [app.main.ui.workspace.sidebar.shortcuts :refer [shortcuts-container*]]
   [app.main.ui.workspace.sidebar.sitemap :refer [sitemap*]]
   [app.main.ui.workspace.sidebar.versions :refer [menu-open-ref versions-toolbox*]]
   [app.main.ui.workspace.tokens.sidebar :refer [tokens-sidebar-tab*]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

;; --- Left Sidebar (Component)

(def ^:private toggle-collapse-left-sidebar
  (partial st/emit! (dw/toggle-layout-flag :collapse-left-sidebar)))

(mf/defc collapse-button*
  {::mf/private true}
  []
  ;; NOTE: This custom button may be replace by an action button when this variant is designed
  [:button {:class (stl/css :collapse-button)
            :on-click toggle-collapse-left-sidebar}
   [:> icon* {:icon-id i/arrow
              :size "s"
              :aria-label (tr "workspace.sidebar.collapse")}]])

(mf/defc collapsed-button*
  {::mf/memo true
   ::mf/private true}
  []
  [:div {:id "left-sidebar-aside"
         :data-width "0"
         :class (stl/css :collapsed-sidebar)}
   [:div {:class (stl/css :collapsed-title)}
    [:button {:class (stl/css :collapsed-button)
              :title (tr "workspace.sidebar.expand")
              :on-click toggle-collapse-left-sidebar}
     [:> icon* {:icon-id i/arrow
                :class (stl/css :collapsed-button-icon)
                :size "s"
                :aria-label (tr "workspace.sidebar.expand")}]]]])

(mf/defc layers-content*
  {::mf/private true
   ::mf/memo true}
  [{:keys [width layout scroll-store]}]
  (let [{on-pointer-down :on-pointer-down
         on-lost-pointer-capture :on-lost-pointer-capture
         on-pointer-move :on-pointer-move
         height :size}
        (use-resize-hook :sitemap 200 38 "0.6" :y false nil)

        sitemap-collapsed*
        (hooks/use-persisted-state ::sitemap-collapsed false)

        sitemap-collapsed?
        (deref sitemap-collapsed*)

        on-toggle-sitemap-collapsed
        (mf/use-fn #(reset! sitemap-collapsed* not))

        sitemap-height
        (if sitemap-collapsed? 32 height)]

    [:article {:class (stl/css :layers-tab)}
     [:> sitemap* {:layout layout
                   :height sitemap-height
                   :scroll-store scroll-store
                   :collapsed sitemap-collapsed?
                   :on-toggle-collapsed on-toggle-sitemap-collapsed}]

     (when-not ^boolean sitemap-collapsed?
       [:div {:class (stl/css :layers-tab-resize-area)
              :on-pointer-down on-pointer-down
              :on-lost-pointer-capture on-lost-pointer-capture
              :on-pointer-move on-pointer-move}

        [:div {:class (stl/css :layers-tab-resize-handle)}]])

     [:> layers-toolbox* {:size-parent width
                          :scroll-store scroll-store}]]))


(mf/defc left-sidebar*
  {::mf/memo true}
  [{:keys [layout file tokens-lib tokens-status active-tokens resolved-active-tokens scroll-store]}]
  (let [options-mode   (mf/deref refs/options-mode-global)
        project        (mf/deref refs/project)
        file-id        (get file :id)

        design-tokens? (features/use-feature "design-tokens/v1")
        ;; a branch review is read-only: it shows the pages and layers alone
        reviewing?     (some? (mf/deref refs/branch-review-preview))
        ;; comparing the branch with main, the changes take their place
        comparing?     (some? (mf/deref refs/compare-mode))
        mode-inspect?  (or reviewing? (= options-mode :inspect))
        shortcuts?     (contains? layout :shortcuts)
        show-debug?    (contains? layout :debug-panel)

        section        (cond
                         (or mode-inspect? (contains? layout :layers)) :layers
                         (contains? layout :assets) :assets
                         (contains? layout :tokens) :tokens)

        {on-pointer-down :on-pointer-down
         on-lost-pointer-capture :on-lost-pointer-capture
         on-pointer-move :on-pointer-move
         parent-ref :parent-ref
         width :size}
        (use-resize-hook :left-sidebar left-sidebar-default-width left-sidebar-default-width left-sidebar-default-max-width :x false :left)

        on-tab-change
        (mf/use-fn
         (fn [id]
           (st/emit! (dcm/go-to-workspace :layout (keyword id)))
           (when (= id "tokens")
             (st/emit! (ev/event {::ev/name "open-tokens-tab"})))))

        tabs
        (mf/with-memo [mode-inspect? design-tokens?]
          (if ^boolean mode-inspect?
            [{:label (tr "workspace.sidebar.layers")
              :id "layers"}]
            (if ^boolean design-tokens?
              [{:label (tr "workspace.sidebar.layers")
                :id "layers"}
               {:label (tr "workspace.toolbar.assets")
                :id "assets"}
               ;; This string is intentionally not translated.
               {:label "Tokens"
                :id "tokens"}]
              [{:label (tr "workspace.sidebar.layers")
                :id "layers"}
               {:label (tr "workspace.toolbar.assets")
                :id "assets"}])))

        aside-class
        (stl/css-case :left-sidebar      true
                      :global/two-row    (<= width 300)
                      :global/three-row  (and (> width 300) (<= width 400))
                      :global/four-row   (> width 400))

        tabs-action-button
        (mf/with-memo []
          (mf/html [:> collapse-button* {}]))]

    [:> (mf/provider ctx/sidebar) {:value :left}
     [:aside {:ref parent-ref
              :id "left-sidebar-aside"
              :data-testid "left-sidebar"
              :data-width (str width)
              :class aside-class
              :on-context-menu dom/prevent-default-context-menu
              :style {:--left-sidebar-width (dm/str width "px")}}

      [:> left-header* {:file file
                        :layout layout
                        :project project
                        :class (stl/css :left-sidebar-header)}]

      [:div {:on-pointer-down on-pointer-down
             :on-lost-pointer-capture on-lost-pointer-capture
             :on-pointer-move on-pointer-move
             :class (stl/css :left-sidebar-resize-area)}]

      (cond
        (true? shortcuts?)
        [:> shortcuts-container* {:class (stl/css :left-sidebar-content)}]

        (true? show-debug?)
        [:> debug-panel* {:class (stl/css :left-sidebar-content)}]

        ^boolean comparing?
        [:> compare-list* {:class (stl/css :left-sidebar-content)}]

        ^boolean reviewing?
        [:div {:class (stl/css :left-sidebar-content)}
         [:> layers-content* {:layout layout
                              :width width
                              :scroll-store scroll-store}]]

        :else
        [:div {:class (stl/css  :left-sidebar-content)}
         [:> tab-switcher* {:tabs tabs
                            :default "layers"
                            :selected (name section)
                            :on-change on-tab-change
                            :class (stl/css :left-sidebar-tabs)
                            :action-button-position "start"
                            :action-button tabs-action-button}

          (case section
            :assets
            [:> assets-toolbox* {:size (- width  58)
                                 :file-id file-id
                                 :scroll-store scroll-store}]

            :tokens
            [:> tokens-sidebar-tab*
             {:tokens-lib tokens-lib
              :tokens-status tokens-status
              :active-tokens active-tokens
              :resolved-active-tokens resolved-active-tokens
              :scroll-store scroll-store}]

            :layers
            [:> layers-content* {:layout layout
                                 :width width
                                 :scroll-store scroll-store}])]])]]))

;; --- Right Sidebar (Component)

(defn- on-close-document-history
  []
  (st/emit! (dw/remove-layout-flag :document-history)))

(mf/defc history-content*
  {::mf/private true
   ::mf/memo true}
  []
  (let [selected*
        (hooks/use-persisted-state ::history-sidebar "history")

        selected
        (deref selected*)

        menu-open
        (mf/deref menu-open-ref)

        panel-ref
        (mf/use-ref nil)

        ;; Focus the panel when it opens, so Escape reaches it whether it
        ;; was opened from the header, the shortcut or the main menu.
        on-panel-ref
        (mf/use-fn
         (fn [node]
           (mf/set-ref-val! panel-ref node)
           (when (some? node)
             (dom/focus! node))))

        ;; The open menu closes itself on the keyup of this same Escape,
        ;; so the panel only has to stay open. Focus would stay on the
        ;; menu's trigger, where the browser draws its focus ring after a
        ;; key press; the panel takes it back instead, since it has no
        ;; ring and the next Escape closes it. The rename box stops its
        ;; own Escape, so it never reaches the panel.
        dismiss-nested
        (mf/use-fn
         (mf/deps menu-open)
         (fn []
           (when menu-open
             (some-> (mf/ref-val panel-ref) (dom/focus!))
             true)))

        on-key-down
        (hooks/use-escape-to-close on-close-document-history dismiss-nested)

        ;; The DS select keeps its own keys, so the panel takes the focus
        ;; back when the filter list closes, and gets the next Escape.
        focus-panel
        (mf/use-fn
         #(some-> (mf/ref-val panel-ref) (dom/focus!)))

        on-change-tab
        (mf/use-fn
         #(reset! selected* %))

        tabs
        (mf/with-memo []
          [{:label (tr "workspace.versions.tab.history")
            :id "history"}
           {:label (tr "workspace.versions.tab.actions")
            :id "actions"}])

        button
        (mf/with-memo []
          (mf/html
           [:> icon-button* {:variant "ghost"
                             :aria-label (tr "labels.close")
                             :on-click on-close-document-history
                             :icon i/close}]))]

    [:div {:class (stl/css :history-content)
           :ref on-panel-ref
           :tab-index -1
           :on-key-down on-key-down}
     [:> tab-switcher* {:tabs tabs
                        :selected selected
                        :on-change on-change-tab
                        :class (stl/css :left-sidebar-tabs)
                        :action-button-position "end"
                        :action-button button}

      (case selected
        "history"
        [:article {:class (stl/css :history-tab)}
         [:> versions-toolbox* {:on-filter-close focus-panel}]]

        "actions"
        [:article {:class (stl/css :versions-tab)}
         [:> history-toolbox*]])]]))

(mf/defc right-sidebar*
  [{:keys [layout section file-id page-id drawing-tool active-tokens] :as props}]
  (let [reviewing?       (some? (mf/deref refs/branch-review-preview))
        ;; comparing the branch with main, the panel shows the change
        ;; chosen; a commenting tool brings the comments and tasks back
        is-comparing?    (and (some? (mf/deref refs/compare-mode))
                              (not= drawing-tool :comments))
        is-comments?     (and (not reviewing?) (= drawing-tool :comments))
        is-history?      (contains? layout :document-history)
        is-scale?        (contains? layout :scale-text)
        is-inspect?      (= section :inspect)
        is-debug?        (= section :debug)

        current-section* (mf/use-state :info)
        current-section  (deref current-section*)

        can-be-expanded?
        (and (not is-comments?)
             (not is-history?)
             (not is-scale?)
             is-inspect?
             (= current-section :code))

        {on-pointer-down :on-pointer-down
         on-lost-pointer-capture :on-lost-pointer-capture
         on-pointer-move :on-pointer-move
         set-width :set-size
         width :size}
        (use-resize-hook :code right-sidebar-default-width right-sidebar-default-width right-sidebar-default-max-width :x true :right)

        on-change-section
        (mf/use-fn
         #(reset! current-section* %))

        on-expand
        (mf/use-fn
         (mf/deps width set-width)
         (fn []
           (set-width (if (> width right-sidebar-default-width)
                        right-sidebar-default-width
                        right-sidebar-default-max-width))))

        active-tokens-by-type
        (mf/with-memo [active-tokens]
          (delay (ctob/group-by-type active-tokens)))]

    [:> (mf/provider ctx/sidebar) {:value :right}
     [:> (mf/provider ctx/active-tokens-by-type) {:value active-tokens-by-type}
      [:aside
       {:class (stl/css-case :right-sidebar true
                             :not-expand (not can-be-expanded?)
                             :expanded (or is-debug? (> width right-sidebar-default-width)))

        :id "right-sidebar-aside"
        :data-testid "right-sidebar"
        :data-size (str width)
        :on-context-menu dom/prevent-default-context-menu
        :style {:--right-sidebar-width (cond
                                         is-debug? (dm/str right-sidebar-default-max-width "px")
                                         can-be-expanded? (dm/str width "px")
                                         :else (dm/str right-sidebar-default-width "px"))}}

       (when can-be-expanded?
         [:div {:class (stl/css :resize-area)
                :on-pointer-down on-pointer-down
                :on-lost-pointer-capture on-lost-pointer-capture
                :on-pointer-move on-pointer-move}])

       [:> right-header* {:file-id file-id
                          :layout layout
                          :page-id page-id}]

       [:div {:class (stl/css :right-sidebar-content)}
        (cond
          (and is-comparing? (not is-history?))
          [:> compare-detail* {}]

          ;; inside a branch review the panel shows the inspect of the
          ;; selection (the same one the workspace has) and the comments and
          ;; tasks of the review
          (and reviewing? (not is-history?))
          [:> review-panel* {:inspect
                             (mf/html
                              [:> options-toolbox*
                               (mf/spread-props props
                                                {:on-change-section on-change-section
                                                 :on-expand on-expand})])}]

          is-comments?
          [:> comments-sidebar* {}]

          is-history?
          [:> history-content* {}]

          is-scale?
          [:> scale-sidebar* {}]

          :else
          (let [props (mf/spread-props props
                                       {:on-change-section on-change-section
                                        :on-expand on-expand})]
            [:> options-toolbox* props]))]]]]))

(mf/defc sidebar*
  [{:keys [layout file file-id page-id section drawing-tool selected scroll-store]}]
  (let [tokens-lib
        (mf/deref refs/tokens-lib)

        tokens-status
        (mf/deref refs/tokens-status)

        active-tokens
        (mf/with-memo [tokens-status tokens-lib]
          (if (and tokens-status tokens-lib)
            (cfo/get-tokens-in-active-sets tokens-status tokens-lib)
            {}))

        selected-token-set-id
        (mf/deref refs/selected-token-set-id)

        active-tokens-force-set
        (mf/with-memo [tokens-status tokens-lib selected-token-set-id]
          (if (and tokens-status tokens-lib selected-token-set-id)
            (cfo/get-tokens-in-active-sets-force tokens-status tokens-lib selected-token-set-id)
            {}))

        tokenscript? (contains? cf/flags :tokenscript)

        resolved-active-tokens
        (sd/use-resolved-tokens* (when-not tokenscript? active-tokens))

        ;; Tokenscript takes the sets unmerged and resolves what changed
        tokenscript-resolved-active-tokens
        (mf/with-memo [tokens-status tokens-lib tokenscript?]
          (when tokenscript?
            (if (and tokens-status tokens-lib)
              (ts/resolve-sets (cfo/get-active-token-sets tokens-status tokens-lib))
              {})))

        tokenscript-resolved-active-tokens-force-set
        (mf/with-memo [tokens-status tokens-lib selected-token-set-id tokenscript?]
          (when tokenscript?
            (if (and tokens-status tokens-lib selected-token-set-id)
              (ts/resolve-sets (cfo/get-active-token-sets-force tokens-status tokens-lib selected-token-set-id))
              {})))

        resolved-active-tokens-force-set
        (sd/use-resolved-tokens* (when-not tokenscript? active-tokens-force-set))]

    [:> (mf/provider ctx/tokens-lib) {:value tokens-lib}
     [:> (mf/provider ctx/tokens-status) {:value tokens-status}
      (if (:collapse-left-sidebar layout)
        [:> collapsed-button*]
        [:> left-sidebar* {:layout layout
                           :file file
                           :page-id page-id
                           :scroll-store scroll-store
                           :tokens-lib tokens-lib
                           :tokens-status tokens-status
                           :active-tokens active-tokens-force-set
                           :resolved-active-tokens (if tokenscript?
                                                     tokenscript-resolved-active-tokens-force-set
                                                     resolved-active-tokens-force-set)}])
      [:> right-sidebar* {:section section
                          :selected selected
                          :drawing-tool drawing-tool
                          :layout layout
                          :file file
                          :file-id file-id
                          :page-id page-id
                          :tokens-lib tokens-lib
                          :active-tokens (if tokenscript?
                                           tokenscript-resolved-active-tokens
                                           resolved-active-tokens)}]]]))
