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
   [app.main.data.workspace.modifiers :as dwm]
   [app.main.data.workspace.texts :as dwt]
   [app.main.data.workspace.wasm-text :as dwwt]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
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
                       [(dwt/update-text-with-function id identity
                                                       {:revision-tags #{:derived/tokens}
                                                        :revision-undo-group group})])
                     (fn [commits] (some matches? commits))))
            commit (first (filter matches? (:commits result)))]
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
                      commits)]
    (t/is (= [100 60] widths))
    (t/is (seq edits))
    (t/is (not-any? resize-commit? edits))
    (t/is (= 1 (count (filter resize-commit? commits))))))
