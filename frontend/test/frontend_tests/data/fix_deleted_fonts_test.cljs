;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.fix-deleted-fonts-test
  (:require
   [app.common.files.fix-deleted-fonts :as cff]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dwc]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace.fix-deleted-fonts :as fdf]
   [app.main.features :as features]
   [app.main.fonts :as fonts]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.render-wasm.api :as-alias wasm.api]
   [app.worker.fix-deleted-fonts]
   [app.worker.impl :as impl]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as tha]
   [frontend-tests.helpers.mock :as mock]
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

(defn- gibson-fonts
  [replacement-id]
  {replacement-id {:id replacement-id
                   :family "Gibson"
                   :name "Gibson"
                   :variants []}})

(defn- worker-shape-ids
  [file fonts]
  (:shape-ids
   (impl/handler {:cmd :fonts/fix-deleted-page
                  :page (page-of file)
                  :fonts (cff/fonts-snapshot fonts)})))

(defn- first-font-id
  [content]
  (->> (txt/node-seq txt/is-text-node? content)
       (keep :font-id)
       first))

(defn- first-text
  [content]
  (->> (txt/node-seq txt/is-text-node? content)
       (keep :text)
       first))

(t/deftest fix-deleted-fonts-skips-unfixable-missing-font
  (let [file (file-with-text-shape missing-font-id "Gibson")
        ids  (worker-shape-ids file {})]
    (t/is (empty? ids)
          "missing custom fonts with no replacement must not produce shape ids")))

(t/deftest fix-deleted-fonts-finds-fixable-shape-ids
  (let [replacement-id "custom-gibson-replacement"
        fonts          (gibson-fonts replacement-id)
        file           (file-with-text-shape missing-font-id "Gibson")
        ids            (worker-shape-ids file fonts)]
    (t/is (= 1 (count ids)))
    (t/is (= (cthi/id :text) (first ids)))))

(t/deftest apply-remaps-preserve-edits-on-current-content
  (let [replacement-id "custom-gibson-replacement"
        fonts          (cff/fonts-snapshot (gibson-fonts replacement-id))
        file           (file-with-text-shape missing-font-id "Gibson")
        page           (page-of file)
        shape-id       (cthi/id :text)
        ids            (cff/find-page-shape-ids-needing-fix page fonts)
        edited         (update-in page [:objects shape-id :content]
                                  #(txt/change-text % "EDITED"))
        changes        (cff/generate-page-changes-from-shape-ids
                        edited ids fonts)
        new-content    (-> changes first :operations first :val)]
    (t/is (= ids [shape-id]))
    (t/is (= 1 (count changes)))
    (t/is (= "EDITED" (first-text new-content))
          "remap must keep concurrent text edits")
    (t/is (= replacement-id (first-font-id new-content))
          "remap must still replace the missing font-id")))

(t/deftest apply-remaps-skip-shapes-no-longer-fixable
  (let [replacement-id "custom-gibson-replacement"
        fonts          (cff/fonts-snapshot (gibson-fonts replacement-id))
        file           (file-with-text-shape missing-font-id "Gibson")
        page           (page-of file)
        shape-id       (cthi/id :text)
        ids            (cff/find-page-shape-ids-needing-fix page fonts)
        fixed          (update-in page [:objects shape-id :content]
                                  (fn [content]
                                    (txt/transform-nodes
                                     #(= missing-font-id (:font-id %))
                                     #(assoc % :font-id replacement-id)
                                     content)))
        changes        (cff/generate-page-changes-from-shape-ids
                        fixed ids fonts)]
    (t/is (empty? changes)
          "already-valid shapes must not be rewritten")))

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

(defn- state-with-file
  "Minimal workspace state for page-scan watches (no features/initialize)."
  [file]
  {:current-file-id (:id file)
   :current-page-id (cthf/current-page-id file)
   :permissions {:can-edit true}
   :files {(:id file) file}
   :features #{"render-wasm/v1"}})

(t/deftest ^:async fix-deleted-fonts-for-page-commits-after-page-painted
  (let [replacement-id "custom-gibson-replacement"
        file           (file-with-text-shape missing-font-id "Gibson")
        file-id        (:id file)
        page-id        (cthf/current-page-id file)
        shape-id       (cthi/id :text)
        state-atom     (atom (state-with-file file))
        asks           (atom [])
        events         (atom [])
        stream         (rx/subject)]
    (swap! fonts/fontsdb assoc replacement-id
           {:id replacement-id :family "Gibson" :name "Gibson" :variants []})
    (try
      (await
       (mock/with-mocks*
         {mw/instance (js-obj)
          mw/ask! (fn
                    ([message]
                     (swap! asks conj message)
                     (rx/of {:shape-ids [shape-id]}))
                    ([message _transfer]
                     (swap! asks conj message)
                     (rx/of {:shape-ids [shape-id]})))
          st/state state-atom
          features/active-feature? (fn [_ feat] (= feat "render-wasm/v1"))}
         (let [watch (ptk/watch (fdf/fix-deleted-fonts-for-page file-id page-id)
                                @state-atom
                                stream)
               done  (tha/observe watch
                                  :on-next #(swap! events conj %)
                                  :timeout-ms 2000)]
           (await (tha/settle))
           (t/is (empty? @asks)
                 "must not ask the worker before page-painted")
           ;; Guard against a timer fallback racing heavy paints (Alotor).
           (await (js/Promise. (fn [resolve _] (js/setTimeout resolve 100))))
           (t/is (empty? @asks)
                 "must not start the scan from a timer before page-painted")
           (rx/push! stream (ptk/data-event ::wasm.api/page-painted (uuid/next)))
           (await (tha/settle))
           (t/is (empty? @asks)
                 "page-painted for another page must be ignored")
           (rx/push! stream (ptk/data-event ::wasm.api/page-painted page-id))
           (await done)
           (t/is (= 1 (count @asks)))
           (t/is (= :fonts/fix-deleted-page (:cmd (first @asks))))
           (t/is (= 1 (count @events)))
           (t/is (ptk/type? ::dwc/commit-changes (first @events)))
           ;; Pending/scanned blocks a second schedule.
           (t/is (nil? (ptk/watch (fdf/fix-deleted-fonts-for-page file-id page-id)
                                  @state-atom
                                  stream))))))
      (finally
        (swap! fonts/fontsdb dissoc replacement-id)))))

(t/deftest ^:async fix-deleted-fonts-for-page-applies-live-content
  (let [replacement-id "custom-gibson-replacement"
        file           (file-with-text-shape missing-font-id "Gibson")
        file-id        (:id file)
        page-id        (cthf/current-page-id file)
        shape-id       (cthi/id :text)
        state-atom     (atom (state-with-file file))
        seen-text      (atom nil)
        events         (atom [])
        stream         (rx/subject)
        orig-generate  cff/generate-page-changes-from-shape-ids]
    (swap! fonts/fontsdb assoc replacement-id
           {:id replacement-id :family "Gibson" :name "Gibson" :variants []})
    (try
      (await
       (mock/with-mocks*
         {mw/instance (js-obj)
          mw/ask! (fn
                    ([_]
                     (->> (rx/timer 30)
                          (rx/map (fn [_] {:shape-ids [shape-id]}))))
                    ([_ _]
                     (->> (rx/timer 30)
                          (rx/map (fn [_] {:shape-ids [shape-id]})))))
          st/state state-atom
          features/active-feature? (fn [_ feat] (= feat "render-wasm/v1"))
          cff/generate-page-changes-from-shape-ids
          (fn [page ids fonts]
            (reset! seen-text
                    (first-text (get-in page [:objects shape-id :content])))
            (orig-generate page ids fonts))}
         (let [watch (ptk/watch (fdf/fix-deleted-fonts-for-page file-id page-id)
                                @state-atom
                                stream)
               done  (tha/observe watch
                                  :on-next #(swap! events conj %)
                                  :timeout-ms 2000)]
           (rx/push! stream (ptk/data-event ::wasm.api/page-painted page-id))
           (await (tha/settle))
           ;; Edit text while the worker is still "scanning".
           (swap! state-atom
                  (fn [state]
                    (dsh/update-page
                     state file-id page-id
                     (fn [page]
                       (update-in page [:objects shape-id :content]
                                  #(txt/change-text % "EDITED"))))))
           (await done)
           (t/is (= 1 (count @events)))
           (t/is (= "EDITED" @seen-text)
                 "commit must remap the live edited content, not the snapshot"))))
      (finally
        (swap! fonts/fontsdb dissoc replacement-id)))))

(t/deftest ^:async fix-deleted-fonts-for-page-skips-paint-wait-when-disabled
  (let [replacement-id "custom-gibson-replacement"
        file           (file-with-text-shape missing-font-id "Gibson")
        file-id        (:id file)
        page-id        (cthf/current-page-id file)
        shape-id       (cthi/id :text)
        state-atom     (atom (state-with-file file))
        asks           (atom [])
        events         (atom [])
        stream         (rx/subject)]
    (swap! fonts/fontsdb assoc replacement-id
           {:id replacement-id :family "Gibson" :name "Gibson" :variants []})
    (try
      (await
       (mock/with-mocks*
         {mw/instance (js-obj)
          mw/ask! (fn
                    ([message]
                     (swap! asks conj message)
                     (rx/of {:shape-ids [shape-id]}))
                    ([message _transfer]
                     (swap! asks conj message)
                     (rx/of {:shape-ids [shape-id]})))
          st/state state-atom
          features/active-feature? (fn [_ feat] (= feat "render-wasm/v1"))}
         (let [watch (ptk/watch (fdf/fix-deleted-fonts-for-page
                                 file-id page-id :wait-paint? false)
                                @state-atom
                                stream)
               done  (tha/observe watch
                                  :on-next #(swap! events conj %)
                                  :timeout-ms 2000)]
           (await done)
           (t/is (= 1 (count @asks))
                 "must ask the worker without waiting for page-painted")
           (t/is (= 1 (count @events)))
           (t/is (ptk/type? ::dwc/commit-changes (first @events))))))
      (finally
        (swap! fonts/fontsdb dissoc replacement-id)))))
