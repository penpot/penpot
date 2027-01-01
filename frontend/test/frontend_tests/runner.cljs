(ns frontend-tests.runner
  (:require
   [app.common.logging :as l]
   [cljs.test :as t]
   [clojure.string :as str]
   [clojure.tools.cli :refer [parse-opts]]
   [frontend-tests.basic-shapes-test]
   [frontend-tests.browser-history-test]
   [frontend-tests.code-gen-style-test]
   [frontend-tests.composable-tests.comp.sync-test]
   [frontend-tests.composable-tests.completion-contract-test]
   [frontend-tests.composable-tests.generated-test]
   [frontend-tests.composable-tests.grid-layout-test]
   [frontend-tests.config-test]
   [frontend-tests.copy-as-svg-test]
   [frontend-tests.data.auth-test]
   [frontend-tests.data.changes-test]
   [frontend-tests.data.changes-wasm-sync-test]
   [frontend-tests.data.clipboard-test]
   [frontend-tests.data.comments-batches-test]
   [frontend-tests.data.comments-filters-test]
   [frontend-tests.data.common-test]
   [frontend-tests.data.component-index-test]
   [frontend-tests.data.dashboard-test]
   [frontend-tests.data.event-test]
   [frontend-tests.data.exports-assets-test]
   [frontend-tests.data.exports-files-test]
   [frontend-tests.data.fix-deleted-fonts-test]
   [frontend-tests.data.fonts-test]
   [frontend-tests.data.imports-test]
   [frontend-tests.data.jobs-test]
   [frontend-tests.data.modal-test]
   [frontend-tests.data.nitrate-test]
   [frontend-tests.data.persistence-commits-test]
   [frontend-tests.data.persistence-lock-test]
   [frontend-tests.data.persistence-retry-test]
   [frontend-tests.data.persistence-rollback-test]
   [frontend-tests.data.persistence-test]
   [frontend-tests.data.pointer-map-test]
   [frontend-tests.data.profile-test]
   [frontend-tests.data.repo-test]
   [frontend-tests.data.store-test]
   [frontend-tests.data.svg-upload-test]
   [frontend-tests.data.team-test]
   [frontend-tests.data.uploads-test]
   [frontend-tests.data.viewer-test]
   [frontend-tests.data.workspace-align-test]
   [frontend-tests.data.workspace-board-link-test]
   [frontend-tests.data.workspace-clipboard-copy-test]
   [frontend-tests.data.workspace-clipboard-image-test]
   [frontend-tests.data.workspace-clipboard-text-test]
   [frontend-tests.data.workspace-colors-test]
   [frontend-tests.data.workspace-comments-test]
   [frontend-tests.data.workspace-context-menu-test]
   [frontend-tests.data.workspace-edit-watchers-test]
   [frontend-tests.data.workspace-fit-content-test]
   [frontend-tests.data.workspace-focus-test]
   [frontend-tests.data.workspace-font-variants-test]
   [frontend-tests.data.workspace-frame-guides-undo-test]
   [frontend-tests.data.workspace-heal-undo-test]
   [frontend-tests.data.workspace-hug-parents-test]
   [frontend-tests.data.workspace-interactions-test]
   [frontend-tests.data.workspace-layout-other-page-test]
   [frontend-tests.data.workspace-layout-owned-sizes-test]
   [frontend-tests.data.workspace-libraries-change-test]
   [frontend-tests.data.workspace-libraries-link-test]
   [frontend-tests.data.workspace-libraries-load-test]
   [frontend-tests.data.workspace-libraries-sync-test]
   [frontend-tests.data.workspace-libraries-test]
   [frontend-tests.data.workspace-library-colors-test]
   [frontend-tests.data.workspace-library-links-test]
   [frontend-tests.data.workspace-library-updates-test]
   [frontend-tests.data.workspace-line-gesture-test]
   [frontend-tests.data.workspace-mcp-test]
   [frontend-tests.data.workspace-media-test]
   [frontend-tests.data.workspace-notifications-test]
   [frontend-tests.data.workspace-nudge-test]
   [frontend-tests.data.workspace-pages-test]
   [frontend-tests.data.workspace-path-edition-test]
   [frontend-tests.data.workspace-position-data-test]
   [frontend-tests.data.workspace-reflow-test]
   [frontend-tests.data.workspace-remote-cascade-test]
   [frontend-tests.data.workspace-remove-layout-wasm-test]
   [frontend-tests.data.workspace-shape-layout-test]
   [frontend-tests.data.workspace-shortcuts-test]
   [frontend-tests.data.workspace-show-component-in-assets-test]
   [frontend-tests.data.workspace-sync-barrier-test]
   [frontend-tests.data.workspace-sync-text-wasm-test]
   [frontend-tests.data.workspace-sync-wasm-text-test]
   [frontend-tests.data.workspace-text-modifier-test]
   [frontend-tests.data.workspace-text-path-test]
   [frontend-tests.data.workspace-texts-test]
   [frontend-tests.data.workspace-thumbnails-test]
   [frontend-tests.data.workspace-thumbnails-wasm-test]
   [frontend-tests.data.workspace-token-context-test]
   [frontend-tests.data.workspace-undo-stack-test]
   [frontend-tests.data.workspace-undo-test]
   [frontend-tests.data.workspace-undo-translation-test]
   [frontend-tests.data.workspace-variant-rename-test]
   [frontend-tests.data.workspace-variant-switch-wasm-test]
   [frontend-tests.data.workspace-variants-test]
   [frontend-tests.data.workspace-versions-test]
   [frontend-tests.data.workspace-wasm-text-test]
   [frontend-tests.debug-logging-test]
   [frontend-tests.errors-governor-test]
   [frontend-tests.errors-test]
   [frontend-tests.fonts-test]
   [frontend-tests.helpers-shapes-test]
   [frontend-tests.helpers.async-test]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.logic.bool-move-test]
   [frontend-tests.logic.comp-move-swapped-copies-test]
   [frontend-tests.logic.comp-watcher-test]
   [frontend-tests.logic.components-and-tokens]
   [frontend-tests.logic.copy-paste-typography-test]
   [frontend-tests.logic.copying-and-duplicating-test]
   [frontend-tests.logic.cut-paste-undo-test]
   [frontend-tests.logic.drag-on-save-failure-test]
   [frontend-tests.logic.frame-guides-test]
   [frontend-tests.logic.groups-test]
   [frontend-tests.logic.main-structure-propagation-test]
   [frontend-tests.logic.move-shapes-to-frame-test]
   [frontend-tests.logic.multi-variant-switch-test]
   [frontend-tests.logic.nudge-selected-shapes-test]
   [frontend-tests.logic.pasting-in-containers-test]
   [frontend-tests.logic.path-actions-test]
   [frontend-tests.logic.path-clipboard-test]
   [frontend-tests.logic.path-helpers-test]
   [frontend-tests.logic.path-lifecycle-test]
   [frontend-tests.logic.path-tools-test]
   [frontend-tests.logic.rename-variant-test]
   [frontend-tests.logic.resize-booleans-test]
   [frontend-tests.logic.scale-selected-test]
   [frontend-tests.logic.sidebar-transform-coalescing-test]
   [frontend-tests.logic.swap-in-main-test]
   [frontend-tests.logic.text-path-move-test]
   [frontend-tests.logic.transform-in-variant-test]
   [frontend-tests.logic.update-position-test]
   [frontend-tests.logic.wasm-modifiers-bool-test]
   [frontend-tests.logic.wasm-modifiers-nil-id-test]
   [frontend-tests.logic.wasm-modifiers-rotation-test]
   [frontend-tests.logic.wasm-pixel-snap-test]
   [frontend-tests.main-errors-test]
   [frontend-tests.main.refs-test]
   [frontend-tests.plugins.comments-test]
   [frontend-tests.plugins.context-shapes-test]
   [frontend-tests.plugins.creation-parent-test]
   [frontend-tests.plugins.events-test]
   [frontend-tests.plugins.file-test]
   [frontend-tests.plugins.flex-test]
   [frontend-tests.plugins.fonts-test]
   [frontend-tests.plugins.format-test]
   [frontend-tests.plugins.grid-test]
   [frontend-tests.plugins.interactions-test]
   [frontend-tests.plugins.library-test]
   [frontend-tests.plugins.local-storage-test]
   [frontend-tests.plugins.location-test]
   [frontend-tests.plugins.management-test]
   [frontend-tests.plugins.page-active-validation-test]
   [frontend-tests.plugins.page-test]
   [frontend-tests.plugins.parser-test]
   [frontend-tests.plugins.plugin-data-test]
   [frontend-tests.plugins.read-only-test]
   [frontend-tests.plugins.register-test]
   [frontend-tests.plugins.runtime-unavailable-test]
   [frontend-tests.plugins.shape-bugfixes-test]
   [frontend-tests.plugins.shape-export-test]
   [frontend-tests.plugins.system-events-test]
   [frontend-tests.plugins.text-test]
   [frontend-tests.plugins.tokens-test]
   [frontend-tests.plugins.user-test]
   [frontend-tests.plugins.utils-test]
   [frontend-tests.plugins.value-objects-test]
   [frontend-tests.plugins.wait-for-save-test]
   [frontend-tests.render-dimensions-test]
   [frontend-tests.render-export-images-test]
   [frontend-tests.render-wasm.call-test]
   [frontend-tests.render-wasm.fonts-test]
   [frontend-tests.render-wasm.frame-grids-test]
   [frontend-tests.render-wasm.layout-data-test]
   [frontend-tests.render-wasm.load-failure-test]
   [frontend-tests.render-wasm.mem-tests]
   [frontend-tests.render-wasm.modifiers-test]
   [frontend-tests.render-wasm.page-export-ready-test]
   [frontend-tests.render-wasm.page-painted-test]
   [frontend-tests.render-wasm.process-objects-test]
   [frontend-tests.render-wasm.process-pending-test]
   [frontend-tests.render-wasm.reader-texts-test]
   [frontend-tests.render-wasm.serialization-test]
   [frontend-tests.render-wasm.set-objects-async-test]
   [frontend-tests.render-wasm.shape-proxy-test]
   [frontend-tests.render-wasm.shape-test]
   [frontend-tests.render-wasm.stale-text-selrects-test]
   [frontend-tests.render-wasm.store-raster-image-test]
   [frontend-tests.render-wasm.store-svg-image-test]
   [frontend-tests.render-wasm.text-editor-apply-styles-test]
   [frontend-tests.render-wasm.text-editor-caret-color-test]
   [frontend-tests.render-wasm.text-editor-content-range-test]
   [frontend-tests.render-wasm.text-editor-merge-test]
   [frontend-tests.render-wasm.text-paste-test]
   [frontend-tests.render-wasm.text-serialization-test]
   [frontend-tests.render-wasm.viewer-lifecycle-test]
   [frontend-tests.render-wasm.viewer-viewport-test]
   [frontend-tests.render-wasm.webgl-test]
   [frontend-tests.router-test]
   [frontend-tests.svg-fills-test]
   [frontend-tests.svg-filters-test]
   [frontend-tests.text-editor-paste-guard-test]
   [frontend-tests.tokens.context-menu-test]
   [frontend-tests.tokens.copy-paste-props-test]
   [frontend-tests.tokens.correction-test]
   [frontend-tests.tokens.drain-test]
   [frontend-tests.tokens.export-modal-test]
   [frontend-tests.tokens.form-input-test]
   [frontend-tests.tokens.import-export-test]
   [frontend-tests.tokens.import-from-library-modal-test]
   [frontend-tests.tokens.leader-test]
   [frontend-tests.tokens.logic.token-actions-test]
   [frontend-tests.tokens.logic.token-change-propagation-test]
   [frontend-tests.tokens.logic.token-data-test]
   [frontend-tests.tokens.logic.token-dimension-application-test]
   [frontend-tests.tokens.logic.token-remapping-test]
   [frontend-tests.tokens.logic.tokens-source-test]
   [frontend-tests.tokens.logic.tokens-status-test]
   [frontend-tests.tokens.lookup-test]
   [frontend-tests.tokens.missing-tokens-status-test]
   [frontend-tests.tokens.previews-test]
   [frontend-tests.tokens.progress-test]
   [frontend-tests.tokens.propagation-test]
   [frontend-tests.tokens.readers-test]
   [frontend-tests.tokens.referenced-token-value-test]
   [frontend-tests.tokens.save-lock-test]
   [frontend-tests.tokens.shadow-form-test]
   [frontend-tests.tokens.style-dictionary-test]
   [frontend-tests.tokens.theme-create-modal-test]
   [frontend-tests.tokens.token-application-test]
   [frontend-tests.tokens.token-color-test]
   [frontend-tests.tokens.token-errors-test]
   [frontend-tests.tokens.token-format-test]
   [frontend-tests.tokens.token-group-test]
   [frontend-tests.tokens.token-parsing-test]
   [frontend-tests.tokens.token-path-test]
   [frontend-tests.tokens.token-pill-test]
   [frontend-tests.tokens.token-tree-test]
   [frontend-tests.tokens.token-warnings-test]
   [frontend-tests.tokens.tokenscript-test]
   [frontend-tests.tokens.typography-form-test]
   [frontend-tests.tokens.workspace-tokens-remap-test]
   [frontend-tests.ui.assets-components-test]
   [frontend-tests.ui.check-updates-test]
   [frontend-tests.ui.color-selection-test]
   [frontend-tests.ui.color-token-position-test]
   [frontend-tests.ui.color-tokens-scroll-test]
   [frontend-tests.ui.colorpicker-token-set-order-test]
   [frontend-tests.ui.comment-input-ime-test]
   [frontend-tests.ui.comments-clustering-test]
   [frontend-tests.ui.comments-position-modifier-test]
   [frontend-tests.ui.context-menu-prototype-test]
   [frontend-tests.ui.context-menu-submenu-test]
   [frontend-tests.ui.copy-button-test]
   [frontend-tests.ui.dashboard-drag-test]
   [frontend-tests.ui.dashboard-fonts-test]
   [frontend-tests.ui.dashboard-import-errors-test]
   [frontend-tests.ui.dashboard-import-linking-test]
   [frontend-tests.ui.dashboard-import-status-test]
   [frontend-tests.ui.dashboard-move-files-test]
   [frontend-tests.ui.dashboard-search-test]
   [frontend-tests.ui.dashboard-templates-import-test]
   [frontend-tests.ui.delete-shared-test]
   [frontend-tests.ui.dialog-keyboard-test]
   [frontend-tests.ui.drawarea-test]
   [frontend-tests.ui.ds-combobox-disabled-reason-test]
   [frontend-tests.ui.ds-controls-numeric-input-test]
   [frontend-tests.ui.ds-controls-radio-buttons-test]
   [frontend-tests.ui.ds-input-with-meta-test]
   [frontend-tests.ui.ds-select-open-change-test]
   [frontend-tests.ui.editable-select-test]
   [frontend-tests.ui.error-boundary-test]
   [frontend-tests.ui.export-preview-test]
   [frontend-tests.ui.file-restored-modal-test]
   [frontend-tests.ui.file-transfer-escape-test]
   [frontend-tests.ui.flow-order-test]
   [frontend-tests.ui.gradient-handlers-test]
   [frontend-tests.ui.history-test]
   [frontend-tests.ui.inspect-color-copy-test]
   [frontend-tests.ui.inspect-geometry-test]
   [frontend-tests.ui.inspect-gradient-css-test]
   [frontend-tests.ui.inspect-stroke-tokens-test]
   [frontend-tests.ui.inspect-text-list-test]
   [frontend-tests.ui.jobs-progress-test]
   [frontend-tests.ui.layout-container-multiple-test]
   [frontend-tests.ui.layout-item-size-constraints-test]
   [frontend-tests.ui.layout-item-sizing-test]
   [frontend-tests.ui.mcp-authorize-test]
   [frontend-tests.ui.measurements-test]
   [frontend-tests.ui.measures-menu-props-test]
   [frontend-tests.ui.modal-test]
   [frontend-tests.ui.options-path-editing-test]
   [frontend-tests.ui.organization-team-switch-test]
   [frontend-tests.ui.paste-without-formatting-menu-test]
   [frontend-tests.ui.routes-test]
   [frontend-tests.ui.scale-sidebar-test]
   [frontend-tests.ui.settings-password-schema-test]
   [frontend-tests.ui.settings-shortcuts-test]
   [frontend-tests.ui.shape-filters-test]
   [frontend-tests.ui.shortcuts-labels-test]
   [frontend-tests.ui.sidebar-scroll-test]
   [frontend-tests.ui.sortable-auto-scroll-test]
   [frontend-tests.ui.static-test]
   [frontend-tests.ui.stroke-menu-test]
   [frontend-tests.ui.subscription-dashboard-test]
   [frontend-tests.ui.subscription-test]
   [frontend-tests.ui.team-container-test]
   [frontend-tests.ui.text-attrs-multiple-test]
   [frontend-tests.ui.text-editor-v3-input-test]
   [frontend-tests.ui.text-styles-test]
   [frontend-tests.ui.truncated-text-test]
   [frontend-tests.ui.viewer-header-test]
   [frontend-tests.ui.viewer-share-link-test]
   [frontend-tests.ui.viewport-render-label-test]
   [frontend-tests.ui.viewport-texts-html-test]
   [frontend-tests.ui.viewport-top-bar-test]
   [frontend-tests.ui.webgl-unavailable-modal-test]
   [frontend-tests.ui.workspace-libraries-test]
   [frontend-tests.ui.workspace-version-preview-test]
   [frontend-tests.util-activity-test]
   [frontend-tests.util-clipboard-test]
   [frontend-tests.util-dom-test]
   [frontend-tests.util-http-test]
   [frontend-tests.util-i18n-test]
   [frontend-tests.util-keyboard-test]
   [frontend-tests.util-modules-test]
   [frontend-tests.util-object-test]
   [frontend-tests.util-quadtree-test]
   [frontend-tests.util-queue-test]
   [frontend-tests.util-range-tree-test]
   [frontend-tests.util-simple-math-test]
   [frontend-tests.util-text-clipboard-test]
   [frontend-tests.util-text-editor-test]
   [frontend-tests.util-theme-test]
   [frontend-tests.util-webapi-test]
   [frontend-tests.util-worker-test]
   [frontend-tests.util-zip-test]
   [frontend-tests.util.avatars-test]
   [frontend-tests.util.code-gen-markup-svg-wasm-test]
   [frontend-tests.util.dom.dnd-test]
   [frontend-tests.util.dom.foreign-changes-test]
   [frontend-tests.util.dom.pointer-test]
   [frontend-tests.worker-index-test]
   [frontend-tests.worker-snap-test]
   [frontend-tests.worker.component-thumbnails-test]
   [frontend-tests.worker.exports-test]
   [frontend-tests.worker.fonts-sync-test]
   [frontend-tests.worker.index-test]
   [frontend-tests.worker.messages-test]
   [frontend-tests.worker.selection-test]
   [frontend-tests.worker.thumbnails-test]
   [frontend-tests.worker.trim-test]
   [goog.object :as gobj]))

(enable-console-print!)

(defmethod t/report [:cljs.test/default :begin-test-var] [m]
  (let [v (:var m)]
    (println (str "  ▸ " (:ns (meta v)) "/" (:name (meta v))))))

(defmethod t/report [:cljs.test/default :end-run-tests] [m]
  (if (cljs.test/successful? m)
    (.exit js/process 0)
    (.exit js/process 1)))

(def test-namespaces
  ['frontend-tests.basic-shapes-test
   'frontend-tests.code-gen-style-test
   'frontend-tests.composable-tests.comp.sync-test
   'frontend-tests.config-test
   'frontend-tests.composable-tests.completion-contract-test
   'frontend-tests.composable-tests.generated-test
   'frontend-tests.composable-tests.grid-layout-test
   'frontend-tests.copy-as-svg-test
   'frontend-tests.data.auth-test
   'frontend-tests.data.changes-wasm-sync-test
   'frontend-tests.data.changes-test
   'frontend-tests.data.clipboard-test
   'frontend-tests.data.comments-batches-test
   'frontend-tests.data.comments-filters-test
   'frontend-tests.data.common-test
   'frontend-tests.data.component-index-test
   'frontend-tests.data.dashboard-test
   'frontend-tests.data.event-test
   'frontend-tests.data.fix-deleted-fonts-test
   'frontend-tests.data.modal-test
   'frontend-tests.data.nitrate-test
   'frontend-tests.data.persistence-commits-test
   'frontend-tests.data.persistence-lock-test
   'frontend-tests.data.persistence-retry-test
   'frontend-tests.data.persistence-rollback-test
   'frontend-tests.data.persistence-test
   'frontend-tests.data.pointer-map-test
   'frontend-tests.data.profile-test
   'frontend-tests.data.repo-test
   'frontend-tests.data.store-test
   'frontend-tests.data.exports-assets-test
   'frontend-tests.data.exports-files-test
   'frontend-tests.data.fonts-test
   'frontend-tests.data.imports-test
   'frontend-tests.data.jobs-test
   'frontend-tests.worker.component-thumbnails-test
   'frontend-tests.worker.exports-test
   'frontend-tests.worker.fonts-sync-test
   'frontend-tests.worker.index-test
   'frontend-tests.worker.messages-test
   'frontend-tests.worker.selection-test
   'frontend-tests.worker.thumbnails-test
   'frontend-tests.worker.trim-test
   'frontend-tests.data.svg-upload-test
   'frontend-tests.data.team-test
   'frontend-tests.data.uploads-test
   'frontend-tests.data.viewer-test
   'frontend-tests.data.workspace-align-test
   'frontend-tests.data.workspace-board-link-test
   'frontend-tests.data.workspace-clipboard-copy-test
   'frontend-tests.data.workspace-clipboard-image-test
   'frontend-tests.data.workspace-clipboard-text-test
   'frontend-tests.data.workspace-colors-test
   'frontend-tests.data.workspace-comments-test
   'frontend-tests.data.workspace-context-menu-test
   'frontend-tests.data.workspace-fit-content-test
   'frontend-tests.data.workspace-text-path-test
   'frontend-tests.data.workspace-edit-watchers-test
   'frontend-tests.data.workspace-focus-test
   'frontend-tests.data.workspace-heal-undo-test
   'frontend-tests.data.workspace-hug-parents-test
   'frontend-tests.data.workspace-interactions-test
   'frontend-tests.data.workspace-layout-other-page-test
   'frontend-tests.data.workspace-libraries-change-test
   'frontend-tests.data.workspace-libraries-link-test
   'frontend-tests.data.workspace-libraries-load-test
   'frontend-tests.data.workspace-layout-owned-sizes-test
   'frontend-tests.data.workspace-font-variants-test
   'frontend-tests.data.workspace-frame-guides-undo-test
   'frontend-tests.data.workspace-libraries-sync-test
   'frontend-tests.data.workspace-text-modifier-test
   'frontend-tests.data.workspace-libraries-test
   'frontend-tests.data.workspace-library-colors-test
   'frontend-tests.data.workspace-library-links-test
   'frontend-tests.data.workspace-library-updates-test
   'frontend-tests.data.workspace-line-gesture-test
   'frontend-tests.data.workspace-mcp-test
   'frontend-tests.data.workspace-media-test
   'frontend-tests.data.workspace-notifications-test
   'frontend-tests.data.workspace-nudge-test
   'frontend-tests.data.workspace-pages-test
   'frontend-tests.data.workspace-path-edition-test
   'frontend-tests.data.workspace-position-data-test
   'frontend-tests.data.workspace-reflow-test
   'frontend-tests.data.workspace-remote-cascade-test
   'frontend-tests.data.workspace-remove-layout-wasm-test
   'frontend-tests.data.workspace-shape-layout-test
   'frontend-tests.data.workspace-shortcuts-test
   'frontend-tests.data.workspace-show-component-in-assets-test
   'frontend-tests.data.workspace-sync-text-wasm-test
   'frontend-tests.data.workspace-sync-wasm-text-test
   'frontend-tests.data.workspace-texts-test
   'frontend-tests.data.workspace-thumbnails-test
   'frontend-tests.data.workspace-thumbnails-wasm-test
   'frontend-tests.data.workspace-sync-barrier-test
   'frontend-tests.data.workspace-token-context-test
   'frontend-tests.data.workspace-undo-stack-test
   'frontend-tests.data.workspace-undo-test
   'frontend-tests.data.workspace-undo-translation-test
   'frontend-tests.data.workspace-variant-rename-test
   'frontend-tests.data.workspace-variant-switch-wasm-test
   'frontend-tests.data.workspace-variants-test
   'frontend-tests.data.workspace-versions-test
   'frontend-tests.data.workspace-wasm-text-test
   'frontend-tests.debug-logging-test
   'frontend-tests.errors-governor-test
   'frontend-tests.errors-test
   'frontend-tests.fonts-test
   'frontend-tests.helpers-shapes-test
   'frontend-tests.helpers.async-test
   'frontend-tests.logic.bool-move-test
   'frontend-tests.logic.comp-watcher-test
   'frontend-tests.logic.comp-move-swapped-copies-test
   'frontend-tests.logic.components-and-tokens
   'frontend-tests.logic.copy-paste-typography-test
   'frontend-tests.logic.copying-and-duplicating-test
   'frontend-tests.logic.cut-paste-undo-test
   'frontend-tests.logic.drag-on-save-failure-test
   'frontend-tests.logic.frame-guides-test
   'frontend-tests.logic.groups-test
   'frontend-tests.logic.main-structure-propagation-test
   'frontend-tests.logic.move-shapes-to-frame-test
   'frontend-tests.logic.multi-variant-switch-test
   'frontend-tests.logic.nudge-selected-shapes-test
   'frontend-tests.logic.path-actions-test
   'frontend-tests.logic.path-clipboard-test
   'frontend-tests.logic.path-helpers-test
   'frontend-tests.logic.path-lifecycle-test
   'frontend-tests.logic.path-tools-test
   'frontend-tests.logic.rename-variant-test
   'frontend-tests.logic.resize-booleans-test
   'frontend-tests.logic.pasting-in-containers-test
   'frontend-tests.logic.scale-selected-test
   'frontend-tests.logic.transform-in-variant-test
   'frontend-tests.main.refs-test
   'frontend-tests.main-errors-test
   'frontend-tests.logic.sidebar-transform-coalescing-test
   'frontend-tests.logic.swap-in-main-test
   'frontend-tests.logic.text-path-move-test
   'frontend-tests.logic.update-position-test
   'frontend-tests.logic.wasm-modifiers-bool-test
   'frontend-tests.logic.wasm-modifiers-nil-id-test
   'frontend-tests.logic.wasm-modifiers-rotation-test
   'frontend-tests.logic.wasm-pixel-snap-test
   'frontend-tests.plugins.comments-test
   'frontend-tests.plugins.context-shapes-test
   'frontend-tests.plugins.creation-parent-test
   'frontend-tests.plugins.events-test
   'frontend-tests.plugins.management-test
   'frontend-tests.plugins.file-test
   'frontend-tests.plugins.flex-test
   'frontend-tests.plugins.fonts-test
   'frontend-tests.plugins.format-test
   'frontend-tests.plugins.grid-test
   'frontend-tests.plugins.interactions-test
   'frontend-tests.plugins.library-test
   'frontend-tests.plugins.local-storage-test
   'frontend-tests.plugins.location-test
   'frontend-tests.plugins.page-active-validation-test
   'frontend-tests.plugins.page-test
   'frontend-tests.plugins.parser-test
   'frontend-tests.plugins.plugin-data-test
   'frontend-tests.plugins.read-only-test
   'frontend-tests.plugins.register-test
   'frontend-tests.plugins.runtime-unavailable-test
   'frontend-tests.plugins.shape-bugfixes-test
   'frontend-tests.plugins.shape-export-test
   'frontend-tests.plugins.system-events-test
   'frontend-tests.plugins.text-test
   'frontend-tests.plugins.tokens-test
   'frontend-tests.plugins.user-test
   'frontend-tests.plugins.utils-test
   'frontend-tests.plugins.value-objects-test
   'frontend-tests.plugins.wait-for-save-test
   'frontend-tests.render-wasm.call-test
   'frontend-tests.render-wasm.modifiers-test
   'frontend-tests.render-wasm.fonts-test
   'frontend-tests.render-wasm.layout-data-test
   'frontend-tests.render-wasm.load-failure-test
   'frontend-tests.render-wasm.mem-tests
   'frontend-tests.render-wasm.frame-grids-test
   'frontend-tests.render-wasm.page-export-ready-test
   'frontend-tests.render-wasm.page-painted-test
   'frontend-tests.render-wasm.process-objects-test
   'frontend-tests.render-wasm.process-pending-test
   'frontend-tests.render-wasm.reader-texts-test
   'frontend-tests.render-wasm.serialization-test
   'frontend-tests.render-wasm.set-objects-async-test
   'frontend-tests.render-wasm.shape-proxy-test
   'frontend-tests.render-wasm.text-serialization-test
   'frontend-tests.render-wasm.stale-text-selrects-test
   'frontend-tests.render-wasm.shape-test
   'frontend-tests.render-wasm.store-raster-image-test
   'frontend-tests.render-wasm.store-svg-image-test
   'frontend-tests.render-wasm.text-editor-apply-styles-test
   'frontend-tests.render-wasm.text-editor-caret-color-test
   'frontend-tests.render-wasm.text-editor-content-range-test
   'frontend-tests.render-wasm.text-editor-merge-test
   'frontend-tests.render-wasm.text-paste-test
   'frontend-tests.render-wasm.viewer-lifecycle-test
   'frontend-tests.render-wasm.viewer-viewport-test
   'frontend-tests.render-wasm.webgl-test
   'frontend-tests.browser-history-test
   'frontend-tests.router-test
   'frontend-tests.svg-fills-test
   'frontend-tests.svg-filters-test
   'frontend-tests.tokens.copy-paste-props-test
   'frontend-tests.tokens.context-menu-test
   'frontend-tests.tokens.export-modal-test
   'frontend-tests.tokens.form-input-test
   'frontend-tests.tokens.correction-test
   'frontend-tests.tokens.previews-test
   'frontend-tests.tokens.readers-test
   'frontend-tests.tokens.propagation-test
   'frontend-tests.tokens.save-lock-test
   'frontend-tests.tokens.progress-test
   'frontend-tests.tokens.leader-test
   'frontend-tests.tokens.drain-test
   'frontend-tests.tokens.import-export-test
   'frontend-tests.tokens.import-from-library-modal-test
   'frontend-tests.tokens.lookup-test
   'frontend-tests.tokens.logic.token-actions-test
   'frontend-tests.tokens.logic.token-change-propagation-test
   'frontend-tests.tokens.logic.token-data-test
   'frontend-tests.tokens.logic.token-dimension-application-test
   'frontend-tests.tokens.logic.token-remapping-test
   'frontend-tests.tokens.missing-tokens-status-test
   'frontend-tests.tokens.referenced-token-value-test
   'frontend-tests.tokens.shadow-form-test
   'frontend-tests.tokens.style-dictionary-test
   'frontend-tests.tokens.theme-create-modal-test
   'frontend-tests.tokens.token-application-test
   'frontend-tests.tokens.token-color-test
   'frontend-tests.tokens.token-errors-test
   'frontend-tests.tokens.token-format-test
   'frontend-tests.tokens.token-group-test
   'frontend-tests.tokens.token-parsing-test
   'frontend-tests.tokens.token-path-test
   'frontend-tests.tokens.token-pill-test
   'frontend-tests.tokens.token-tree-test
   'frontend-tests.tokens.token-warnings-test
   'frontend-tests.tokens.tokenscript-test
   'frontend-tests.tokens.typography-form-test
   'frontend-tests.tokens.logic.tokens-source-test
   'frontend-tests.tokens.logic.tokens-status-test
   'frontend-tests.tokens.workspace-tokens-remap-test
   'frontend-tests.ui.assets-components-test
   'frontend-tests.ui.check-updates-test
   'frontend-tests.ui.color-selection-test
   'frontend-tests.ui.color-token-position-test
   'frontend-tests.ui.color-tokens-scroll-test
   'frontend-tests.ui.colorpicker-token-set-order-test
   'frontend-tests.ui.comment-input-ime-test
   'frontend-tests.ui.comments-clustering-test
   'frontend-tests.ui.comments-position-modifier-test
   'frontend-tests.ui.context-menu-prototype-test
   'frontend-tests.ui.context-menu-submenu-test
   'frontend-tests.ui.copy-button-test
   'frontend-tests.ui.dashboard-drag-test
   'frontend-tests.ui.dashboard-fonts-test
   'frontend-tests.ui.dashboard-import-errors-test
   'frontend-tests.ui.dashboard-import-linking-test
   'frontend-tests.ui.dashboard-import-status-test
   'frontend-tests.ui.dashboard-move-files-test
   'frontend-tests.ui.dashboard-search-test
   'frontend-tests.ui.dashboard-templates-import-test
   'frontend-tests.ui.delete-shared-test
   'frontend-tests.ui.dialog-keyboard-test
   'frontend-tests.ui.drawarea-test
   'frontend-tests.ui.ds-combobox-disabled-reason-test
   'frontend-tests.ui.ds-controls-numeric-input-test
   'frontend-tests.ui.ds-controls-radio-buttons-test
   'frontend-tests.ui.ds-input-with-meta-test
   'frontend-tests.ui.ds-select-open-change-test
   'frontend-tests.ui.editable-select-test
   'frontend-tests.ui.error-boundary-test
   'frontend-tests.ui.export-preview-test
   'frontend-tests.ui.file-restored-modal-test
   'frontend-tests.ui.file-transfer-escape-test
   'frontend-tests.ui.gradient-handlers-test
   'frontend-tests.ui.history-test
   'frontend-tests.ui.inspect-color-copy-test
   'frontend-tests.ui.inspect-geometry-test
   'frontend-tests.ui.inspect-gradient-css-test
   'frontend-tests.ui.inspect-stroke-tokens-test
   'frontend-tests.ui.inspect-text-list-test
   'frontend-tests.ui.jobs-progress-test
   'frontend-tests.ui.layout-container-multiple-test
   'frontend-tests.ui.layout-item-size-constraints-test
   'frontend-tests.ui.layout-item-sizing-test
   'frontend-tests.ui.measurements-test
   'frontend-tests.ui.measures-menu-props-test
   'frontend-tests.ui.modal-test
   'frontend-tests.ui.options-path-editing-test
   'frontend-tests.ui.organization-team-switch-test
   'frontend-tests.ui.paste-without-formatting-menu-test
   'frontend-tests.ui.mcp-authorize-test
   'frontend-tests.ui.routes-test
   'frontend-tests.ui.scale-sidebar-test
   'frontend-tests.render-dimensions-test
   'frontend-tests.render-export-images-test
   'frontend-tests.text-editor-paste-guard-test
   'frontend-tests.ui.settings-password-schema-test
   'frontend-tests.ui.settings-shortcuts-test
   'frontend-tests.ui.flow-order-test
   'frontend-tests.ui.shape-filters-test
   'frontend-tests.ui.shortcuts-labels-test
   'frontend-tests.ui.sidebar-scroll-test
   'frontend-tests.ui.sortable-auto-scroll-test
   'frontend-tests.ui.static-test
   'frontend-tests.ui.stroke-menu-test
   'frontend-tests.ui.subscription-dashboard-test
   'frontend-tests.ui.subscription-test
   'frontend-tests.ui.team-container-test
   'frontend-tests.ui.text-attrs-multiple-test
   'frontend-tests.ui.text-editor-v3-input-test
   'frontend-tests.ui.text-styles-test
   'frontend-tests.ui.truncated-text-test
   'frontend-tests.ui.viewer-header-test
   'frontend-tests.ui.viewer-share-link-test
   'frontend-tests.ui.viewport-render-label-test
   'frontend-tests.ui.viewport-texts-html-test
   'frontend-tests.ui.viewport-top-bar-test
   'frontend-tests.ui.webgl-unavailable-modal-test
   'frontend-tests.ui.workspace-libraries-test
   'frontend-tests.ui.workspace-version-preview-test
   'frontend-tests.util-activity-test
   'frontend-tests.util-clipboard-test
   'frontend-tests.util-dom-test
   'frontend-tests.util-http-test
   'frontend-tests.util-i18n-test
   'frontend-tests.util-keyboard-test
   'frontend-tests.util-modules-test
   'frontend-tests.util-object-test
   'frontend-tests.util-quadtree-test
   'frontend-tests.util-queue-test
   'frontend-tests.util-range-tree-test
   'frontend-tests.util-simple-math-test
   'frontend-tests.util-text-clipboard-test
   'frontend-tests.util-text-editor-test
   'frontend-tests.util-theme-test
   'frontend-tests.util-webapi-test
   'frontend-tests.util-worker-test
   'frontend-tests.util.avatars-test
   'frontend-tests.util.code-gen-markup-svg-wasm-test
   'frontend-tests.util.dom.dnd-test
   'frontend-tests.util.dom.foreign-changes-test
   'frontend-tests.util.dom.pointer-test
   'frontend-tests.util-zip-test
   'frontend-tests.worker-index-test
   'frontend-tests.worker-snap-test])

(assert (every? find-ns-obj test-namespaces)
        "test-namespaces contains a namespace that isn't required in runner.cljs")

;; This runner intentionally mirrors common-tests.runner. Both runners need
;; forwarded CLI args, focused namespace/var execution, fixture preservation,
;; and app log-level setup. A shared helper could own those mechanics, but we
;; keep the logic local while there are only two test targets because sharing
;; it would add cross-module test classpath coupling.
(def ^:private log-levels
  #{:trace :debug :info :warn :error})

(def cli-options
  [["-f" "--focus FOCUS" "Run one test namespace or one test var, e.g. frontend-tests.logic.components-and-tokens/change-token-in-main"]
   ["-g" "--generative" "Run only the generative tests (generated component programs), which the default run leaves out"]
   ["-l" "--log-level LEVEL" "Set app logger level: trace|debug|info|warn|error"
    :parse-fn keyword
    :validate [log-levels "must be one of trace, debug, info, warn, error"]]
   ["-h" "--help"]])

(defn- argv
  []
  (let [args (->> (.-argv js/process)
                  (array-seq)
                  (drop 2))]
    ;; `pnpm run test -- --focus ...` forwards the separator to the node
    ;; process, so drop one leading `--` before handing args to tools.cli.
    (cond-> args
      (= "--" (first args)) rest)))

(defn- usage
  [summary]
  (str "Usage: pnpm run test -- [options]\n\n"
       "Options:\n"
       summary "\n\n"
       "Focus examples:\n"
       "  pnpm run test -- --focus frontend-tests.logic.components-and-tokens\n"
       "  pnpm run test -- --focus frontend-tests.logic.components-and-tokens/change-token-in-main\n\n"
       "Generative tests (left out of the default run):\n"
       "  pnpm run test:generative\n\n"
       "Log level example (quiets app logging during the run):\n"
       "  pnpm run test -- --focus frontend-tests.logic.groups-test --log-level warn"))

(defn- fail!
  [message]
  (js/console.error message)
  (.exit js/process 1))

(defn- parse-focus
  [focus]
  (let [[ns-name test-name & extra] (str/split focus #"/")]
    (cond
      (or (str/blank? ns-name) (seq extra))
      (fail! (str "Invalid --focus value: " focus))

      (some? test-name)
      {:ns (symbol ns-name) :test test-name}

      :else
      {:ns (symbol ns-name)})))

(defn- fixture-value
  [ns-obj fixture-name]
  (let [value (gobj/get ns-obj (munge fixture-name))]
    (when-not (undefined? value)
      value)))

(defn- ns-test-vars
  [ns-sym]
  (when-let [ns-obj (find-ns-obj ns-sym)]
    (->> (js-keys ns-obj)
         (keep (fn [key]
                 (some-> (gobj/get ns-obj key)
                         (.-cljs$lang$var))))
         (filter (comp :test meta))
         (sort-by (comp :line meta)))))

(defn- ns-fixtures
  [ns-sym vars]
  (when-let [ns-obj (find-ns-obj ns-sym)]
    (let [ns-key        (or (some-> vars first meta :ns) ns-sym)
          once-fixtures (fixture-value ns-obj "cljs-test-once-fixtures")
          each-fixtures (fixture-value ns-obj "cljs-test-each-fixtures")]
      {:once (when once-fixtures {ns-key once-fixtures})
       :each (when each-fixtures {ns-key each-fixtures})})))

(defn- selected-tests
  [{:keys [ns test]}]
  (when-not (some #{ns} test-namespaces)
    (fail! (str "Unknown test namespace: " ns)))
  (let [vars (vec (ns-test-vars ns))]
    (when (empty? vars)
      (fail! (str "No tests found in namespace: " ns)))
    (if test
      (let [test-sym (symbol test)
            test-var (some #(when (= test-sym (:name (meta %))) %) vars)]
        (if test-var
          {:vars [test-var]
           :fixtures (ns-fixtures ns [test-var])}
          (fail! (str "Unknown test var: " ns "/" test))))
      {:vars vars
       :fixtures (ns-fixtures ns vars)})))

(defn- merge-fixtures
  [fixtures]
  {:once (apply merge (keep :once fixtures))
   :each (apply merge (keep :each fixtures))})

(defn- run-test-vars!
  [tests]
  (let [vars     (vec (mapcat :vars tests))
        fixtures (merge-fixtures (map :fixtures tests))
        env      (assoc (t/empty-env)
                        :once-fixtures (:once fixtures)
                        :each-fixtures (:each fixtures))
        summary  (volatile! {:test 0 :pass 0 :fail 0 :error 0 :type :summary})]

    (t/set-env! env)

    (t/run-block
     (concat (t/test-vars-block vars)
             [(fn []
                (vswap! summary
                        (partial merge-with +)
                        (:report-counters (t/get-current-env))))
              (fn []
                (t/report @summary)
                (t/report (assoc @summary :type :end-run-tests)))]))))

(defn- run-focused-test!
  [focus]
  (run-test-vars! [(selected-tests (parse-focus focus))]))

(defn- select-vars
  "Keep in each of `tests` only the vars `pred` accepts, dropping the
  namespaces left without any."
  [pred tests]
  (->> tests
       (map #(update % :vars (partial filterv pred)))
       (filter (comp seq :vars))))

(defn- generative?
  [test-var]
  (true? (:generative (meta test-var))))

(defn- run-all-tests
  "Run every test but the generative ones, or only those with
  `generative-only?`."
  [generative-only?]
  (run-test-vars!
   (select-vars (if generative-only? generative? (complement generative?))
                (map #(selected-tests {:ns %}) test-namespaces))))

(defn init
  []
  (let [{:keys [options errors summary]} (parse-opts (argv) cli-options)]
    (cond
      (seq errors)
      (fail! (str/join "\n" errors))

      (:help options)
      (do
        (println (usage summary))
        (.exit js/process 0))

      :else
      (do
        (l/setup! {:app (or (:log-level options) :warn)})

        ;; The thumbnail queue outlives individual tests: a render enqueued by
        ;; one test can fire during another one, where no DOM exists. Stub the
        ;; seam for the whole process instead of relying on per-namespace
        ;; fixtures.
        (ths/stub-thumbnail-rendering)

        (if (:focus options)
          (run-focused-test! (:focus options))
          (run-all-tests (:generative options)))))))
