;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-wasm-text-test
  "An auto-grow text keeps the size its layout parent gives on a Fill axis;
  WASM measures only the axes the text owns."
  (:require
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as-alias dps]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.modifiers :as dwm]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.texts :as dwt]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.wasm-text :as dwwt]
   [app.main.worker :as mw]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.api.fonts :as wasm.fonts]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (cthi/reset-idmap!)
             (thw/setup-wasm-mocks!))
   :after thw/teardown-wasm-mocks!})

;; The WASM mock measures every text at 100x20.

(defn- text-shape
  [parent-id grow-type attrs]
  (merge {:id (uuid/next)
          :type :text
          :parent-id parent-id
          :grow-type grow-type
          :selrect {:x 16 :y 0 :width 268 :height 300}}
         attrs))

(defn- objects-with
  [layout text]
  (let [parent-id (:parent-id text)]
    {parent-id (cond-> {:id parent-id :type :frame :parent-id uuid/zero}
                 (some? layout) (assoc :layout layout))
     (:id text) text}))

(defn- new-size
  [layout grow-type attrs]
  (let [text (text-shape (uuid/next) grow-type attrs)]
    (thw/with-wasm-mocks*
      #(dwwt/get-wasm-text-new-size (objects-with layout text) text))))

(t/deftest auto-width-text-keeps-the-fill-width-of-its-layout
  (t/is (= {:width 268 :height 20}
           (new-size :flex :auto-width {:layout-item-h-sizing :fill}))))

(t/deftest auto-width-text-keeps-the-fill-height-of-its-layout
  (t/is (= {:width 100 :height 300}
           (new-size :flex :auto-width {:layout-item-v-sizing :fill}))))

(t/deftest auto-height-text-keeps-the-fill-height-of-its-layout
  (t/is (= {:width 268 :height 300}
           (new-size :grid :auto-height {:layout-item-v-sizing :fill}))))

(t/deftest auto-width-text-without-fill-takes-its-measured-size
  (t/is (= {:width 100 :height 20}
           (new-size :flex :auto-width {:layout-item-h-sizing :fix}))))

(t/deftest fill-outside-a-layout-does-not-count
  (t/is (= {:width 100 :height 20}
           (new-size nil :auto-width {:layout-item-h-sizing :fill
                                      :layout-item-v-sizing :fill}))))

(t/deftest a-text-the-renderer-does-not-hold-is-not-measured
  (with-redefs [wasm.api/has-shape (constantly false)]
    (t/is (nil? (new-size nil :auto-width {})))
    (t/is (zero? (thw/call-count :use-shape))
          "selecting it would create an empty shape in the renderer")))

(t/deftest disposing-a-store-releases-text-resize-before-debounce
  (let [store   (ths/setup-store (cthf/sample-file :file))
        id      (uuid/next)
        settled (atom false)]
    (ptk/emit! store (dwwt/resize-wasm-text-debounce id))
    (let [sub (rx/subs! (fn [_] (reset! settled true)) (wrf/settled [id]))]
      (try
        (t/is (false? @settled) "the debounce keeps the request pending")
        (rx/dispose! store)
        (t/is (true? @settled) "the closed store releases the request without a commit")
        (finally (rx/dispose! sub))))))

(t/deftest ^:async disposing-a-store-releases-all-text-resizes-during-a-font-wait
  (let [store    (ths/setup-store (cthf/sample-file :file))
        a        (uuid/next)
        b        (uuid/next)
        opts     {:page-id (:current-page-id @store)
                  ::dch/undo-origin (uuid/next)
                  ::dch/derived-from (dch/get-commit-context @store (:current-file-id @store))}
        debounce rx/debounce
        timer    rx/timer
        go$      (rx/subject)
        pending$ (rx/subject)
        waiting  (atom false)
        settled  (atom false)]
    (await
     (mock/with-mocks*
       {rx/debounce (mock/stub (fn [ms events]
                                 (if (= ms dwwt/debounce-resize-text-time)
                                   (rx/buffer-until go$ events)
                                   (debounce ms events))))
        rx/timer    (mock/stub (fn [& args]
                                 (if (= [20] args)
                                   (rx/defer #(do (reset! waiting true)
                                                  (rx/finalize (fn [] (reset! waiting false)) pending$)))
                                   (apply timer args))))
        wasm.fonts/get-content-fonts (mock/stub (constantly [{:font-id "sourcesanspro"}]))
        wasm.fonts/font-ready?       (mock/stub (constantly false))}
       (ptk/emit! store (dwwt/resize-wasm-text-debounce a opts))
       (rx/push! go$ :debounce)
       (t/is (true? @waiting) "the resize is waiting for the font")
       (ptk/emit! store (dwwt/resize-wasm-text-debounce b opts))
       (let [sub (rx/subs! (fn [_] (reset! settled true)) (wrf/settled [a b]))]
         (try
           (t/is (false? @settled))
           (rx/dispose! store)
           (t/is (true? @settled) "the closed store releases both requests")
           (t/is (false? @waiting) "the closed store cancels the font retry")
           (finally
             (rx/dispose! sub)
             (rx/end! go$)
             (rx/end! pending$))))))))

(defn- ^:async check-unowned-font-wait-cancellation
  [reason]
  (let [file       (-> (cthf/sample-file :file)
                       (cths/add-sample-shape :text :type :text :grow-type :auto-width
                                              :width 50 :height 20 :content (txt/change-text nil "Live")))
        file-id    (:id file)
        page-id    (cthf/current-page-id file)
        text-id    (cthi/id :text)
        store      (ths/setup-store file)
        group      (uuid/next)
        ready      (atom false)
        retry$     (rx/subject)
        measure$   (rx/subject)
        retries    (atom 0)
        commits    (atom [])
        debounce   rx/debounce
        delay      rx/delay
        sub        (->> (ptk/input-stream store)
                        (rx/filter dch/commit?)
                        (rx/subs! #(swap! commits conj @%)))]
    (try
      (await
       (mock/with-mocks*
         {rx/debounce (mock/stub (fn [ms events]
                                   (if (= ms dwwt/debounce-resize-text-time)
                                     (rx/buffer-until measure$ events)
                                     (debounce ms events))))
          rx/delay    (mock/stub (fn [ms events]
                                   (if (= 20 ms)
                                     (rx/defer #(do (swap! retries inc)
                                                    (->> (rx/concat (rx/ignore (rx/take 1 retry$)) events)
                                                         (rx/finalize (fn [] (swap! retries dec))))))
                                     (delay ms events))))
          wasm.fonts/get-content-fonts (mock/stub (constantly [{:font-id "sourcesanspro"}]))
          wasm.fonts/font-ready?       (mock/stub (fn [_] @ready))}
         (ptk/emit! store (dwwt/resize-wasm-text-debounce text-id {:undo-group (uuid/next)}))
         (t/is (= 1 @retries))
         (let [settled (atom false)
               wait    (rx/subs! (fn [_] (reset! settled true)) (wrf/settled [text-id]))]
           (try
             (t/is (false? @settled))
             (when (= reason :handed-off)
               (reset! ready true)
               (rx/push! retry$ :ready)
               (t/is (= 0 @retries))
               (t/is (false? @settled) "the handoff keeps the debounce pending"))
             (case reason
               :dispose (rx/dispose! store)
               :opening (ptk/emit! store #(assoc % :workspace-load-id (uuid/next))
                                   (ptk/data-event ::dw/initialize-workspace))
               (:base :handed-off) (ptk/emit! store #(assoc-in % [:files file-id :vern] 1)
                                              (ptk/data-event ::dps/reconciliation-result)))
             (t/is (= 0 @retries) "the old font retry is unsubscribed")
             (when-not (= reason :handed-off)
               (t/is (true? @settled) "the old request no longer holds reflow"))
             (reset! ready true)
             (rx/push! retry$ :stale)
             (t/is (empty? @commits))
             (when-not (= reason :dispose)
               (ptk/emit! store (dwwt/resize-wasm-text-debounce
                                 text-id {:page-id page-id
                                          ::dch/undo-origin group
                                          ::dch/derived-from (dch/get-commit-context @store file-id)}))
               (rx/push! measure$ :measure)
               (t/is (= [group] (mapv :undo-group @commits)) "a new resize has no stale competing cause")
               (t/is (= [group] (mapv :revision-undo-group @commits)))
               (t/is (true? @settled)))
             (finally (rx/dispose! wait))))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)
        (rx/end! retry$)
        (rx/end! measure$)))))

(t/deftest ^:async disposing-a-store-cancels-its-unowned-font-wait
  (await (check-unowned-font-wait-cancellation :dispose)))

(t/deftest ^:async changing-the-opening-cancels-an-unowned-font-wait
  (await (check-unowned-font-wait-cancellation :opening)))

(t/deftest ^:async replacing-the-base-cancels-an-unowned-font-wait
  (await (check-unowned-font-wait-cancellation :base)))

(t/deftest ^:async an-old-font-wait-in-the-batch-does-not-taint-a-resize-on-the-new-base
  (await (check-unowned-font-wait-cancellation :handed-off)))

(t/deftest leaving-the-page-cancels-the-delegated-resize-waiting-for-a-buffer-commit
  (let [file    (cthf/sample-file :file)
        store   (ths/setup-store file)
        id      (uuid/next)
        paste   (js/Symbol)
        other   (js/Symbol)
        settled (atom false)]
    (try
      (with-redefs [mw/instance nil]
        (ptk/emit! store (dwu/start-undo-transaction other :timeout 0)
                   (dwu/start-undo-transaction paste :timeout 0)
                   (dwsh/update-shapes-buffer-start)
                   (dwwt/resize-wasm-text-all [id] {:undo-id paste}))
        (let [sub (rx/subs! (fn [_] (reset! settled true)) (wrf/settled [id]))]
          (try
            (t/is (false? @settled))
            (t/is (= #{paste other} (set (keys (get-in @store [:workspace-undo :transactions-pending])))))
            (ptk/emit! store (dwpg/finalize-page (:id file) (:current-page-id @store)))
            (t/is (true? @settled) "there is no wait left to release on a later buffer commit")
            (t/is (= #{other} (set (keys (get-in @store [:workspace-undo :transactions-pending]))))
                  "the canceled request closes only its own undo id")
            (ptk/emit! store (dwsh/update-shapes-buffer-commit))
            (t/is (empty? (::dwwt/resize-wasm-text-debounce-requests @store)))
            (finally (rx/dispose! sub)))))
      (finally (rx/dispose! store)))))

(defn- ^:async resize-commits
  [renderer events get-result]
  (let [text   (txt/change-text nil "before")
        file   (-> (cthf/sample-file :file)
                   (cths/add-sample-shape :first :type :text :grow-type :auto-width
                                          :width 50 :height 20 :content text)
                   (cths/add-sample-shape :second :type :text :grow-type :auto-width
                                          :width 60 :height 20 :content text)
                   (cths/add-sample-shape :already-sized :type :text :grow-type :auto-width
                                          :width 100 :height 20 :content text))
        store  (ths/setup-store file {:renderer renderer})
        a      (cthi/id :first)
        b      (cthi/id :second)
        commits (atom [])
        sub    (->> (ptk/input-stream store)
                    (rx/filter dch/commit?)
                    (rx/map deref)
                    (rx/subs! #(swap! commits conj %)))]
    (try
      (apply ptk/emit! store (events @store a b))
      (await (async/wait-for-store store #(get-result @commits) "resize commits"))
      (await (async/settle))
      {:commits @commits
       :widths (mapv #(get-in (dsh/lookup-page-objects @store) [% :width]) [a b])}
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(t/deftest ^:async unowned-text-resize-checks-fonts-before-debounce
  (let [font-ready (atom true)
        checks     (atom [])]
    (await
     (mock/with-mocks*
       {wasm.fonts/get-content-fonts (mock/stub (constantly [{:font-id "sourcesanspro"}]))
        wasm.fonts/font-ready?       (mock/stub (fn [_]
                                                  (swap! checks conj @font-ready)
                                                  @font-ready))}
       (let [{:keys [commits widths]}
             (await (resize-commits
                     :wasm
                     (fn [_ id _]
                       [(dwwt/resize-wasm-text-debounce id)
                        (fn [state]
                          (reset! font-ready false)
                          state)])
                     seq))]
         (t/is (= [true] @checks) "the batch does not reopen the unowned font wait")
         (t/is (= 1 (count commits)))
         (t/is (= [100 60] widths)))))))

(defn- resize-commit?
  [commit]
  (contains? (:revision-tags commit) :derived/text-resize))

(t/deftest ^:async text-selection-commit-keeps-propagation-metadata
  (let [original wasm.api/apply-styles-to-selection
        content  (txt/change-text nil "Selection changed by tokens")
        group    (uuid/next)
        matches? (fn [commit]
                   (some (fn [{:keys [attr val]}]
                           (and (= :content attr) (= content val)))
                         (mapcat :operations (:redo-changes commit))))]
    (try
      (let [result (await
                    (resize-commits
                     :wasm
                     (fn [_state id _other]
                       (set! wasm.api/apply-styles-to-selection
                             (fn [_update-fn & _options] {:shape-id id :content content}))
                       [(dwt/update-text-with-function id #(assoc % :font-size "48")
                                                       {:revision-tags #{:derived/tokens}
                                                        :revision-undo-group group})])
                     (fn [commits] (some matches? commits))))
            commit (first (filter matches? (:commits result)))]
        (t/is (= 1 (count (:commits result))) "the whole text was not restyled first")
        (t/is (= #{:derived/tokens} (:revision-tags commit)))
        (t/is (= group (:revision-undo-group commit))))
      (finally
        (set! wasm.api/apply-styles-to-selection original)))))

(t/deftest ^:async direct-wasm-resize-uses-an-explicit-revision-group
  (let [local-group (uuid/next)
        revision-group (uuid/next)
        {:keys [commits widths]}
        (await (resize-commits
                :wasm
                (fn [_ a _]
                  [(dwwt/resize-wasm-text a {:undo-group local-group
                                             :revision-undo-group revision-group})])
                seq))
        [commit] commits]
    (t/is (= 1 (count commits)))
    (t/is (= [100 60] widths))
    (t/is (= #{:derived/text-resize} (:revision-tags commit)))
    (t/is (= revision-group (:revision-undo-group commit)))
    (t/is (= local-group (:undo-group commit)))
    (t/is (empty? (:tags commit)))))

(t/deftest ^:async debounced-wasm-resizes-share-a-known-group
  (let [group (uuid/next)
        {:keys [commits widths]}
        (await (resize-commits
                :wasm
                (fn [_ a b]
                  [(dwwt/resize-wasm-text-debounce a {:undo-group group})
                   (dwwt/resize-wasm-text-debounce b {:undo-group group})])
                seq))
        [commit] commits]
    (t/is (= 1 (count commits)))
    (t/is (= [100 100] widths))
    (t/is (resize-commit? commit))
    (t/is (= group (:revision-undo-group commit)))
    (t/is (= group (:undo-group commit)))))

(t/deftest ^:async a-restore-drain-filters-unproven-requests-out-of-a-text-resize-batch
  (let [accepted-group (uuid/next)
        draft-group    (uuid/next)
        {:keys [commits widths]}
        (await (resize-commits
                :wasm
                (fn [state a b]
                  (let [context (dch/get-commit-context state (:current-file-id state))]
                    [(dwwt/resize-wasm-text-debounce a {:undo-group accepted-group
                                                        ::dch/derived-from context})
                     (dwwt/resize-wasm-text-debounce a {:undo-group draft-group})
                     (dwwt/resize-wasm-text-debounce b {:undo-group draft-group})
                     #(assoc-in % [:workspace-versions :restore]
                                {:phase :draining :opening (:opening context)})]))
                seq))
        [commit] commits]
    (t/is (= 1 (count commits)))
    (t/is (= [100 60] widths))
    (t/is (= accepted-group (:revision-undo-group commit)))
    (t/is (= accepted-group (:undo-group commit)))))

(t/deftest ^:async debounced-wasm-resizes-do-not-ascribe-history-to-the-last-action
  (let [action-a (uuid/next)
        action-b (uuid/next)
        {:keys [commits widths]}
        (await (resize-commits
                :wasm
                (fn [_ a b]
                  [(dwwt/resize-wasm-text-debounce a {:undo-group action-a})
                   (dwwt/resize-wasm-text-debounce b {:undo-group action-b})])
                seq))
        [commit] commits]
    (t/is (= 1 (count commits)))
    (t/is (= [100 100] widths))
    (t/is (resize-commit? commit))
    (t/is (contains? commit :revision-undo-group))
    (t/is (nil? (:revision-undo-group commit)))
    (t/is (= action-b (:undo-group commit)))))

(t/deftest ^:async debounced-wasm-resizes-still-split-active-actions
  (let [action-a (uuid/next)
        action-b (uuid/next)
        {:keys [commits widths]}
        (await (resize-commits
                :wasm
                (fn [_ a b]
                  [#(assoc % :workspace-undo {:actions #{action-a action-b}
                                              :items [{:undo-group action-a
                                                       :redo-changes [{:type :mod-obj :id a}]}
                                                      {:undo-group action-b
                                                       :redo-changes [{:type :mod-obj :id b}]}]})
                   (dwwt/resize-wasm-text-debounce a)
                   (dwwt/resize-wasm-text-debounce b)])
                #(= 2 (count %))))]
    (t/is (= 2 (count commits)))
    (t/is (= [100 100] widths))
    (t/is (every? resize-commit? commits))
    (t/is (= {action-a action-a action-b action-b}
             (into {} (map (juxt :undo-group :revision-undo-group)) commits)))))

(t/deftest ^:async a-wasm-request-without-a-size-change-does-not-affect-revision-grouping
  (let [group        (uuid/next)
        no-op-group  (uuid/next)
        {:keys [commits widths]}
        (await (resize-commits
                :wasm
                (fn [_ a _]
                  [(dwwt/resize-wasm-text-debounce a {:undo-group group})
                   (dwwt/resize-wasm-text-debounce (cthi/id :already-sized) {:undo-group no-op-group})])
                seq))
        [commit] commits]
    (t/is (= 1 (count commits)))
    (t/is (= [100 60] widths))
    (t/is (resize-commit? commit))
    (t/is (= group (:revision-undo-group commit)))
    (t/is (= no-op-group (:undo-group commit)))))

(t/deftest ^:async classic-resize-keeps-the-cause-separate-from-local-undo
  (let [group (uuid/next)
        {:keys [commits widths]}
        (await (resize-commits
                :svg
                (fn [_ a _]
                  [(dwt/resize-text a 100 20 {:revision-undo-group group})])
                seq))
        [commit] commits]
    (t/is (= 1 (count commits)))
    (t/is (= [100 60] widths))
    (t/is (resize-commit? commit))
    (t/is (= group (:revision-undo-group commit)))
    (t/is (uuid? (:undo-group commit)))
    (t/is (not= group (:undo-group commit)))
    (t/is (true? (:stack-undo? commit)))))

(t/deftest ^:async classic-batch-with-two-causes-does-not-choose-one
  (let [action-a (uuid/next)
        action-b (uuid/next)
        {:keys [commits widths]}
        (await (resize-commits
                :svg
                (fn [_ a b]
                  [(dwt/resize-text a 100 20 {:revision-undo-group action-a})
                   (dwt/resize-text b 100 20 {:revision-undo-group action-b})])
                seq))
        [commit] commits]
    (t/is (= 1 (count commits)))
    (t/is (= [100 100] widths))
    (t/is (resize-commit? commit))
    (t/is (contains? commit :revision-undo-group))
    (t/is (nil? (:revision-undo-group commit)))))

(t/deftest ^:async classic-heal-does-not-inherit-a-pending-action-on-the-same-text
  (let [group (uuid/next)
        {:keys [commits widths]}
        (await (resize-commits
                :svg
                (fn [_ a _]
                  [#(assoc % :workspace-undo {:actions #{group}
                                              :items [{:undo-group group
                                                       :redo-changes [{:type :mod-obj :id a}]}]})
                   (dwt/resize-text a 100 20 {:save-undo? false})])
                seq))
        [commit] commits]
    (t/is (= 1 (count commits)))
    (t/is (= [100 60] widths))
    (t/is (resize-commit? commit))
    (t/is (contains? commit :revision-undo-group))
    (t/is (nil? (:revision-undo-group commit)))
    (t/is (false? (:save-undo? commit)))
    (t/is (true? (:skip-component-sync? commit)))))

(t/deftest ^:async preview-and-direct-application-are-not-derived-resizes
  (let [{:keys [commits widths]}
        (await (resize-commits
                :wasm
                (fn [state a _]
                  (let [objects (dsh/lookup-page-objects state)
                        tree    (dwwt/resize-wasm-text-modifiers objects (get objects a))]
                    [(dwm/set-wasm-modifiers tree :interactive? false)
                     (dwm/apply-wasm-modifiers tree)]))
                seq))]
    (t/is (= 1 (thw/call-count :set-modifiers)))
    (t/is (= 1 (count commits)))
    (t/is (= [100 60] widths))
    (t/is (not-any? resize-commit? commits))))

(t/deftest ^:async finalizing-an-edit-tags-the-separate-resize-but-not-the-content
  (let [{:keys [commits widths]}
        (await (resize-commits
                :wasm
                (fn [_ a _]
                  [(dwt/update-text-shape-content a (txt/change-text nil "typing"))
                   (dwt/update-text-shape-content a (txt/change-text nil "final") :finalize? true)])
                #(>= (count %) 3)))
        edits (filter (fn [commit]
                        (some #(= :content (:attr %))
                              (mapcat :operations (:redo-changes commit))))
                      commits)
        resizes (filter resize-commit? commits)]
    (t/is (= [100 60] widths))
    (t/is (seq edits))
    (t/is (not-any? resize-commit? edits))
    (t/is (= 1 (count resizes)))
    (t/is (false? (:save-undo? (first resizes))))))
