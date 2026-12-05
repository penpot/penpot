;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.fix-deleted-fonts
  (:require
   [app.main.data.changes :as dwc]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.pages :as-alias dwpg]
   [app.main.features :as features]
   [app.main.fonts :as fonts]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.render-wasm.api :as-alias wasm.api]
   [app.worker.fix-deleted-fonts :as wff]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

;; Remap texts/typographies whose custom font-id is gone but whose
;; family still exists. Typical causes:
;;
;; - Exporting/importing files across teams or instances
;; - Moving files between teams
;; - Custom fonts deleted in the team area
;;
;; With WASM, page scans run on the worker after the first paint
;; (`::wasm.api/page-painted`) so opening a large page does not block
;; the switch by realizing ObjectsMap on the Window. Any resulting
;; `:content` commit updates WASM the usual way. Without WASM, the
;; worker scan starts as soon as the page is initialized. Library
;; typographies stay on main.
;;
;; Per workspace-open memo: each page is scanned at most once while the
;; file stays open. The memo is cleared when leaving or (re)opening a
;; workspace file so a font uploaded after an empty first scan remaps on
;; the next open. Pages waiting for paint or an in-flight ask are
;; tracked as pending so a second init does not stack waiters.

(defonce ^:private scanned-pages-ref (atom #{}))
(defonce ^:private pending-pages-ref (atom #{}))

(defn clear-fixed-pages-state
  "Drop the memo of pages scanned or waiting for a deleted-font scan.
  Called when leaving or (re)opening a workspace file, and from tests."
  []
  (reset! scanned-pages-ref #{})
  (reset! pending-pages-ref #{}))

(defn page-needs-deleted-fonts-scan?
  [file-id page-id]
  (let [key [file-id page-id]]
    (and (not (contains? @scanned-pages-ref key))
         (not (contains? @pending-pages-ref key)))))

(defn mark-page-deleted-fonts-scan-pending
  [file-id page-id]
  (swap! pending-pages-ref conj [file-id page-id]))

(defn clear-page-deleted-fonts-scan-pending
  [file-id page-id]
  (swap! pending-pages-ref disj [file-id page-id]))

(defn mark-page-deleted-fonts-scanned
  [file-id page-id]
  (let [key [file-id page-id]]
    (swap! pending-pages-ref disj key)
    (swap! scanned-pages-ref conj key)))

(defn- fonts-snapshot
  []
  (wff/fonts-snapshot (deref fonts/fontsdb)))

(defn- commit-deleted-font-fixes
  [origin changes]
  (when (not-empty changes)
    (dwc/commit-changes
     {:origin origin
      :redo-changes changes
      :undo-changes []
      :save-undo? false
      ;; After paint, push remapped text content into WASM normally.
      :ignore-wasm? false})))

(defn- ask-worker-page-fixes
  [it file-id page-id]
  (let [page (dsh/lookup-page @st/state file-id page-id)]
    (if-not page
      (do
        (clear-page-deleted-fonts-scan-pending file-id page-id)
        (rx/empty))
      (->> (mw/ask! {:cmd :fonts/fix-deleted-page
                     :page page
                     :fonts (fonts-snapshot)})
           (rx/mapcat
            (fn [result]
              ;; Mark only after a successful reply (including empty
              ;; changes) so a failed ask can retry later this session.
              (mark-page-deleted-fonts-scanned file-id page-id)
              (if-let [event (commit-deleted-font-fixes it (:changes result))]
                (rx/of event)
                (rx/empty))))
           (rx/catch
            (fn [_]
              (clear-page-deleted-fonts-scan-pending file-id page-id)
              (rx/empty)))))))

(defn- deleted-fonts-scan-stopper
  [stream]
  (rx/filter
   (fn [event]
     (or (= ::dw/finalize-workspace (ptk/type event))
         (= ::dwpg/finalize-page (ptk/type event))))
   stream))

(defn fix-deleted-fonts-for-page
  "Ask the worker to scan the page for deleted fonts. With WASM, waits
  for the first paint so geometry upload/reveal is not contested."
  [file-id page-id]
  (ptk/reify ::fix-deleted-fonts-for-page
    ptk/WatchEvent
    (watch [it state stream]
      (when (page-needs-deleted-fonts-scan? file-id page-id)
        (mark-page-deleted-fonts-scan-pending file-id page-id)
        (let [stopper (deleted-fonts-scan-stopper stream)
              scan    (fn []
                        (ask-worker-page-fixes it file-id page-id))]
          (if (features/active-feature? state "render-wasm/v1")
            (->> stream
                 (rx/filter (ptk/type? ::wasm.api/page-painted))
                 (rx/filter #(= page-id (deref %)))
                 (rx/take 1)
                 (rx/take-until stopper)
                 (rx/mapcat (fn [_] (scan)))
                 (rx/finalize
                  #(clear-page-deleted-fonts-scan-pending file-id page-id)))
            (->> (scan)
                 (rx/finalize
                  #(clear-page-deleted-fonts-scan-pending file-id page-id)))))))))

(defn fix-deleted-fonts-for-local-library
  "Looks the file local library for deleted fonts and emit changes if
  invalid but fixable typographies found."
  [file-id]
  (ptk/reify ::fix-deleted-fonts-for-local-library
    ptk/WatchEvent
    (watch [it state _]
      (let [fdata   (dsh/lookup-file-data state file-id)
            changes (wff/generate-library-changes fdata (deref fonts/fontsdb))]
        (when-let [event (commit-deleted-font-fixes it changes)]
          (rx/of event))))))
