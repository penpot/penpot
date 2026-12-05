;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.fix-deleted-fonts-test
  (:require
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dwc]
   [app.main.data.workspace.fix-deleted-fonts :as fdf]
   [app.main.fonts :as fonts]
   [app.worker.fix-deleted-fonts :as wff]
   [app.worker.impl :as impl]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (cthi/reset-idmap!)
             (fdf/clear-fixed-pages-state))})

(def ^:private missing-font-id
  "custom-missing-font-id")

(defn- text-content-with-font
  [text font-id font-family]
  (-> (cts/setup-shape {:type :text :x 0 :y 0 :grow-type :auto-width})
      :content
      (txt/change-text text :font-id font-id :font-family font-family)))

(defn- file-with-text-shape
  [font-id font-family]
  (-> (cthf/sample-file :file1 :page-label :page1)
      (cths/add-sample-shape :text
                             {:type :text
                              :content (text-content-with-font "TEST"
                                                               font-id
                                                               font-family)})))

(defn- page-of
  [file]
  (get-in file [:data :pages-index (cthf/current-page-id file)]))

(defn- worker-font-fixes
  [file fonts]
  (:changes
   (impl/handler {:cmd :fonts/fix-deleted-page
                  :page (page-of file)
                  :fonts (wff/fonts-snapshot fonts)})))

(t/deftest fix-deleted-fonts-skips-unfixable-missing-font
  (let [file  (file-with-text-shape missing-font-id "Gibson")
        fixes (worker-font-fixes file {})]
    (t/is (empty? fixes)
          "missing custom fonts with no replacement must not produce changes")))

(t/deftest fix-deleted-fonts-remaps-when-replacement-exists
  (let [replacement-id "custom-gibson-replacement"
        fonts          {replacement-id {:id replacement-id
                                        :family "Gibson"
                                        :name "Gibson"
                                        :variants []}}
        file           (file-with-text-shape missing-font-id "Gibson")
        fixes          (worker-font-fixes file fonts)]
    (t/is (= 1 (count fixes)))
    (t/is (= :mod-obj (:type (first fixes))))))

(t/deftest fix-deleted-fonts-session-memo
  (let [file-id (uuid/next)
        page-id (uuid/next)]
    (t/is (fdf/page-needs-deleted-fonts-scan? file-id page-id))
    (fdf/mark-page-deleted-fonts-scanned file-id page-id)
    (t/is (not (fdf/page-needs-deleted-fonts-scan? file-id page-id)))))

(t/deftest fix-deleted-fonts-memo-clears-on-workspace-reset
  (let [file-id (uuid/next)
        page-id (uuid/next)]
    (fdf/mark-page-deleted-fonts-scanned file-id page-id)
    (t/is (not (fdf/page-needs-deleted-fonts-scan? file-id page-id)))
    ;; Leaving the file (dashboard) or reopening must drop the memo so a
    ;; font uploaded after the first empty scan can remap on the next open.
    (fdf/clear-fixed-pages-state)
    (t/is (fdf/page-needs-deleted-fonts-scan? file-id page-id))))

(t/deftest fix-deleted-fonts-pending-scan-blocks-duplicate
  (let [file-id (uuid/next)
        page-id (uuid/next)]
    (fdf/mark-page-deleted-fonts-scan-pending file-id page-id)
    (t/is (not (fdf/page-needs-deleted-fonts-scan? file-id page-id)))
    (fdf/clear-page-deleted-fonts-scan-pending file-id page-id)
    (t/is (fdf/page-needs-deleted-fonts-scan? file-id page-id))))

(t/deftest fix-deleted-fonts-scanned-clears-pending
  (let [file-id (uuid/next)
        page-id (uuid/next)]
    (fdf/mark-page-deleted-fonts-scan-pending file-id page-id)
    (fdf/mark-page-deleted-fonts-scanned file-id page-id)
    (t/is (not (fdf/page-needs-deleted-fonts-scan? file-id page-id)))
    (fdf/clear-page-deleted-fonts-scan-pending file-id page-id)
    (t/is (not (fdf/page-needs-deleted-fonts-scan? file-id page-id)))))

(t/deftest fix-deleted-fonts-for-local-library-emits-commit
  (let [replacement-id "custom-gibson-replacement"
        typo-id        (cthi/new-id! :typo)
        cleanup        #(swap! fonts/fontsdb dissoc replacement-id)]
    (try
      (swap! fonts/fontsdb assoc replacement-id
             {:id replacement-id
              :family "Gibson"
              :name "Gibson"
              :variants []})
      (let [file (-> (cthf/sample-file :file1 :page-label :page1)
                     (assoc-in [:data :typographies typo-id]
                               {:id typo-id
                                :font-id missing-font-id
                                :font-family "Gibson"}))
            store  (ths/setup-store file)
            events (atom [])
            result (ptk/watch (fdf/fix-deleted-fonts-for-local-library (:id file))
                              @store
                              (rx/empty))]
        (when result
          (->> result (rx/subs! #(swap! events conj %))))
        (t/is (= 1 (count @events)))
        (t/is (ptk/type? ::dwc/commit-changes (first @events))))
      (finally
        (cleanup)))))
