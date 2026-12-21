;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.main.data.common :as dcm]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.plugins :as dpl]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.branch-reviews :as dwbr]
   [app.main.data.workspace.branches :as dwb]
   [app.main.data.workspace.drawing :as dwd]
   [app.main.data.workspace.tasks :as dwtk]
   [app.main.features :as features]
   [app.main.fonts :as fonts]
   [app.main.refs :as refs]
   [app.main.router :as-alias rt]
   [app.main.store :as st]
   [app.main.ui.context :as ctx]
   [app.main.ui.ds.product.loader :refer [loader*]]
   [app.main.ui.hooks :as hooks]
   [app.main.ui.hooks.resize :refer [use-resize-observer]]
   [app.main.ui.modal :refer [modal-container*]]
   [app.main.ui.workspace.colorpicker]
   [app.main.ui.workspace.components-debugger :refer [components-debugger*]]
   [app.main.ui.workspace.context-menu :refer [context-menu*]]
   [app.main.ui.workspace.coordinates :as coordinates]
   [app.main.ui.workspace.file-restored-modal]
   [app.main.ui.workspace.libraries]
   [app.main.ui.workspace.nudge]
   [app.main.ui.workspace.palette :refer [palette*]]
   [app.main.ui.workspace.plugins]
   [app.main.ui.workspace.review.details]
   [app.main.ui.workspace.sidebar :refer [sidebar*]]
   [app.main.ui.workspace.sidebar.branch-reviews :refer [review-banner*]]
   [app.main.ui.workspace.sidebar.branches :refer [branch-context-banner*]]
   [app.main.ui.workspace.sidebar.history :refer [history-toolbox*]]
   [app.main.ui.workspace.tokens.export]
   [app.main.ui.workspace.tokens.export.modal]
   [app.main.ui.workspace.tokens.import]
   [app.main.ui.workspace.tokens.import.modal]
   [app.main.ui.workspace.tokens.management.forms.modals]
   [app.main.ui.workspace.tokens.management.forms.rename-node-modal]
   [app.main.ui.workspace.tokens.remapping-modal]
   [app.main.ui.workspace.tokens.settings]
   [app.main.ui.workspace.tokens.themes.create-modal]
   [app.main.ui.workspace.viewport :refer [viewport*]]
   [app.main.ui.workspace.webgl-unavailable-modal]
   [app.util.debug :as dbg]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [goog.events :as events]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(mf/defc workspace-content*
  {::mf/private true}
  [{:keys [file layout page wglobal scroll-store]}]

  (let [palete-size (mf/use-state nil)
        selected    (mf/deref refs/selected-shapes)
        page-id     (get page :id)

        vport       (mf/deref refs/workspace-vport)
        {:keys [options-mode]} wglobal


        ;; FIXME: pass this down to viewport and reuse it from here
        ;; instead of making an other deref on viewport for the same
        ;; data
        drawing
        (mf/deref refs/workspace-drawing)

        colorpalette?  (:colorpalette layout)
        textpalette?   (:textpalette layout)
        hide-ui?       (:hide-ui layout)
        bottom-bar     (mf/deref refs/bottom-bar)

        on-resize
        (mf/use-fn
         (mf/deps vport)
         (fn [resize-type size]
           (when (and vport (not= size vport))
             (st/emit! (dw/update-viewport-size resize-type size)
                       (dw/sync-wasm-workspace-viewport)))))

        on-resize-palette
        (mf/use-fn
         (fn [size]
           (reset! palete-size size)))

        node-ref (use-resize-observer on-resize)

        pr-preview (mf/deref refs/branch-review-preview)]
    [:*
     (when (not ^boolean hide-ui?)
       ;; during a branch review the review banner replaces the branch
       ;; banner. The canvas is still the live, editable branch, which
       ;; is what the reviewers see
       (if (some? pr-preview)
         [:> review-banner* {}]
         [:> branch-context-banner* {:file-id (get file :id)}]))

     (when (not ^boolean hide-ui?)
       [:> palette* {:layout layout
                     :on-change-size on-resize-palette}])

     [:section
      {:key (dm/str "workspace-" page-id)
       :class (stl/css :workspace-content)
       :ref node-ref}

      [:section {:class (stl/css :workspace-viewport)}
       (when (dbg/enabled? :coordinates)
         [:> coordinates/coordinates* {:is-colorpalette colorpalette?}])

       (when (dbg/enabled? :history-overlay)
         [:div {:class (stl/css :history-debug-overlay)}
          [:button {:on-click #(st/emit! dw/reinitialize-undo)} "CLEAR"]
          [:> history-toolbox*]])

       [:> viewport*
        {:file file
         :page page
         :wglobal wglobal
         :selected selected
         :layout layout
         :palete-size
         (when (and (or colorpalette? textpalette?)
                    (not hide-ui?)
                    (contains? #{nil :palette} bottom-bar))
           ;; on a branch the palettes sit higher, at the level of its bar
           (cond-> @palete-size
             (some? bottom-bar) (+ 8)))}]]]

     (when-not hide-ui?
       [:> sidebar* {:layout layout
                     ;; FIXME
                     :file-id (get file :id)
                     :page-id page-id
                     :file file
                     :scroll-store scroll-store
                     :selected selected
                     :section options-mode
                     :drawing-tool (get drawing :tool)}])]))

(mf/defc workspace-loader*
  {::mf/private true}
  []
  [:> loader*  {:title (tr "labels.loading")
                :class (stl/css :workspace-loader)
                :overlay true
                :file-loading true}])

(defn- make-file-ref
  [file-id]
  (l/derived (fn [state]
               (when (= (get state :current-file-id) file-id)
                 (let [files  (get state :files)
                       file   (get files file-id)
                       ready? (= (:workspace-ready state) file-id)]
                   (-> file
                       (dissoc :data)
                       (assoc ::has-data (and ready? (contains? file :data)))))))
             st/state
             =))

(defn- make-page-ref
  [file-id page-id]
  (l/derived (fn [state]
               (let [current-page-id (get state :current-page-id)]
                 ;; NOTE: for ensure ordering of execution, we need to
                 ;; wait the page initialization completly success until
                 ;; mark this file availablea and unlock the rendering
                 ;; of the following components
                 (when (= current-page-id page-id)
                   (dsh/lookup-page state file-id page-id))))
             st/state))

(mf/defc workspace-inner*
  {::mf/private true}
  [{:keys [page-id file-id file layout wglobal]}]
  (let [page-ref      (mf/with-memo [file-id page-id]
                        (make-page-ref file-id page-id))
        page          (mf/deref page-ref)

        ;; NOTE: lives here because the sidebar unmounts on every page
        ;; switch (the loader replaces `workspace-content*` until the
        ;; new page is ready), so the scroll positions must outlive it
        scroll-store* (mf/use-var {})]

    (mf/with-effect []
      (let [focus-out #(st/emit! (dw/workspace-focus-lost))
            key       (events/listen js/window "blur" focus-out)]
        (partial events/unlistenByKey key)))

    (mf/with-effect [file-id page-id]
      (st/emit! (dw/initialize-page file-id page-id))
      (fn []
        (st/emit! (dw/finalize-page file-id page-id))))

    (if (some? page)
      [:> workspace-content* {:file file
                              :page page
                              :wglobal wglobal
                              :layout layout
                              :scroll-store scroll-store*}]
      [:> workspace-loader*])))

(mf/defc workspace*
  {::mf/wrap [mf/memo]}
  [{:keys [team-id project-id file-id page-id pr-id task-id layout-name]}]

  (let [layout           (mf/deref refs/workspace-layout)
        wglobal          (mf/deref refs/workspace-global)

        file-ref         (mf/with-memo [file-id]
                           (make-file-ref file-id))

        file             (mf/deref file-ref)

        file-loaded?     (get file ::has-data)

        file-name        (:name file)
        ;; a merged or archived branch takes no edits: `refs/permissions`
        ;; drops `:can-edit` for it, and the contexts below pass that on
        permissions      (mf/deref refs/permissions)

        read-only?       (mf/deref refs/workspace-read-only?)
        read-only?       (or read-only? (not (:can-edit permissions)))

        design-tokens?   (features/use-feature "design-tokens/v1")

        wasm-renderer-enabled? (features/use-feature "render-wasm/v1")

        first-frame-rendered?  (mf/use-state false)

        background-color (:background-color wglobal)]

    (mf/with-effect []
      (st/emit! (dps/initialize-persistence)
                (dpl/update-plugins-permissions-peek)))

    (mf/with-effect []
      (fonts/prefetch-preview-sprite!))

    ;; Setting the layout preset by its name
    (mf/with-effect [layout-name]
      (st/emit! (dw/initialize-workspace-layout layout-name)))

    (mf/with-effect [file-name]
      (when file-name
        (dom/set-html-title (tr "title.workspace" file-name))))

    (mf/with-effect [team-id file-id]
      (st/emit! (dw/initialize-workspace team-id file-id))
      (fn []
        (st/emit! ::dps/force-persist
                  (dw/finalize-workspace team-id file-id))))

    (mf/with-effect [file-id page-id file-loaded?]
      (when (and file-loaded? (not page-id))
        (st/emit! (dcm/go-to-workspace :file-id file-id ::rt/replace true))))

    ;; Review context: once the (branch) file is initialized, attach the
    ;; branch review info so the review banner and actions show up; the
    ;; file itself stays a normal, editable workspace file. The event is
    ;; idempotent per pr-id, so page navigation re-running this effect
    ;; is harmless.
    (mf/with-effect [file-id page-id pr-id file-loaded?]
      (when (and file-loaded? page-id pr-id)
        (st/emit! (dwbr/initialize-branch-review-preview pr-id))))

    ;; a link to a task (the email that assigns it) opens the task
    (mf/with-effect [file-id task-id file-loaded?]
      (when (and file-loaded? task-id)
        (st/emit! (dwd/select-for-drawing :comments)
                  (dwtk/open-task-link task-id))))

    (mf/with-effect [file-id page-id]
      (reset! first-frame-rendered? false))

    (mf/with-effect []
      (let [handle-wasm-render
            (fn [_]
              (reset! first-frame-rendered? true))
            listener-key (events/listen js/document "penpot:wasm:render" handle-wasm-render)]
        (fn []
          (events/unlistenByKey listener-key))))

    [:> (mf/provider ctx/current-project-id) {:value project-id}
     [:> (mf/provider ctx/current-file-id) {:value file-id}
      [:> (mf/provider ctx/current-page-id) {:value page-id}
       [:> (mf/provider ctx/design-tokens) {:value design-tokens?}
        [:> (mf/provider ctx/permissions) {:value permissions}
         [:> (mf/provider ctx/can-edit?) {:value (:can-edit permissions)}
          [:> (mf/provider ctx/workspace-read-only?) {:value read-only?}
           [:> modal-container*]
           [:> components-debugger*]
           [:section {:class (stl/css :workspace)
                      :style {:background-color background-color
                              :touch-action "none"
                              :position "relative"}}
            [:> context-menu*]
            (when (and file-loaded? page-id)
              [:> workspace-inner*
               {:page-id page-id
                :file-id file-id
                :file file
                :wglobal wglobal
                :layout layout}])
            (when (or (not (and file-loaded? page-id))
                      ;; in wasm renderer, extend the pixel loader until the first frame is rendered
                      ;; but do not apply it when switching pages
                      (and wasm-renderer-enabled?
                           (not file-loaded?)
                           (not @first-frame-rendered?)))
              [:> workspace-loader*])]]]]]]]]))

(mf/defc workspace-page*
  {::mf/lazy-load true}
  [{:keys [file-id page-id] :as props}]
  (let [file-id (hooks/use-equal-memo file-id)
        page-id (hooks/use-equal-memo page-id)
        ;; the file of a branch this session ended is most likely gone: it
        ;; is asked for before the workspace opens it
        ended*  (mf/use-state #(some? (dwb/get-ended-source file-id)))
        ended?  (deref ended*)
        props   (mf/spread-props props {:file-id file-id
                                        :page-id page-id})]

    (mf/with-effect [file-id ended?]
      (when ended?
        (st/emit! (dwb/check-ended-branch file-id #(reset! ended* false)))))

    (cond
      (not (uuid? file-id)) nil
      ended?                [:> workspace-loader*]
      :else                 [:> workspace* props])))
