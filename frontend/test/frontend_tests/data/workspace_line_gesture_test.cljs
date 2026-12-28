;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-line-gesture-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react" :as react]
   ["react-dom/client" :as rdc]
   [app.common.geom.point :as gpt]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.path :as path]
   [app.common.types.path.helpers :as path.helpers]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence.commits :as pcm]
   [app.main.data.persistence.lock :as plk]
   [app.main.data.workspace.layout :as layout]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.transforms :as dwt]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.versions :as versions]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.streams :as ms]
   [app.main.ui.workspace.shapes.path :as path-ui]
   [app.main.worker :as mw]
   [app.render-wasm.shape :as wasm.shape]
   [app.util.mouse :as mse]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [okulary.core :as l]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(t/use-fixtures :each {:before cthi/reset-idmap!})

(defn- line-content
  [end-x]
  (path/content [{:command :move-to :params {:x 0 :y 0}}
                 {:command :line-to :params {:x end-x :y 0}}]))

(defn- end-x
  [store id]
  (-> (dsh/lookup-page-objects @store)
      (get id) :content (nth 1) path.helpers/segment->point :x))

(defn- with-drag
  [phase f & [renderer]]
  (let [data       (:data (-> (cthf/sample-file :file :page-label :page)
                              (cths/add-sample-shape :line :type :path
                                                     :content (line-content 20))))
        file-id    (:id data)
        page-id    (cthi/id :page)
        line-id    (cthi/id :line)
        opening    {:current-file-id file-id :workspace-load-id (uuid/next)}
        store      (ptk/store {:state (cond-> (assoc opening
                                                     :current-page-id page-id
                                                     :files {file-id {:id file-id :revn 1 :vern 1 :data data}}
                                                     :features (when (= renderer :wasm) #{"render-wasm/v1"})
                                                     :permissions {:can-edit true})
                                        phase (assoc-in [:workspace-versions :restore]
                                                        {:opening opening :phase phase}))
                               :on-error #(t/is false (str %))})
        position   (rx/behavior-subject (gpt/point 20 0))
        tick       (rx/subject)
        commits    (atom [])
        sub        (->> (ptk/input-stream store)
                        (rx/filter dch/commit?)
                        (rx/subs! #(swap! commits conj @%)))
        undo-sub   (rx/subs! #(ptk/emit! store %) (dwu/watch-commits (ptk/input-stream store)))
        shape      (get (dsh/lookup-page-objects @store) line-id)
        replace    (fn [key]
                     (ptk/emit! store
                                (fn [state]
                                  (-> (case key
                                        :vern (assoc-in state [:files file-id :vern] 2)
                                        :opening (assoc state :workspace-load-id (uuid/next)))
                                      (update :workspace-versions dissoc :restore)
                                      (assoc-in [:files file-id :data :pages-index page-id :objects line-id]
                                                (path/update-geometry (assoc shape :content (line-content 40))))))))]
    (try
      (with-redefs [st/state store
                    mw/ask! (mock/stub (fn [_] (rx/empty)))
                    ms/mouse-position position
                    ms/mouse-position-shift (rx/behavior-subject true)
                    rx/sample (mock/stub (fn [_ source] (rx/sample-when tick source)))]
        (ptk/emit! store (dwt/start-move-line-point shape 1))
        (f {:store store :commits commits :line-id line-id :replace-base replace
            :move (fn []
                    (rx/push! position (gpt/point 60 0))
                    (rx/push! tick true))
            :release #(ptk/emit! store (mse/->MouseEvent :up false false false false))}))
      (finally
        (rx/dispose! undo-sub)
        (rx/dispose! sub)
        (rx/dispose! store)))))

(defn- check-blocked-drag
  [phase]
  (with-drag
    phase
    (fn [{:keys [store commits line-id replace-base move release]}]
      (t/is (nil? (get-in @store [:workspace-local :transform])) "The drag never starts")
      (ptk/emit! store (dws/select-shape line-id false))
      (t/is (contains? (dsh/lookup-selected @store) line-id) "Read-only selection still works")
      (replace-base :vern)
      (move)
      (release)
      (t/is (= 40 (end-x store line-id)))
      (t/is (empty? @commits) "No edit reaches persistence or the undo watcher"))))

(t/deftest an-endpoint-drag-cannot-start-during-restore-drain
  (check-blocked-drag :draining))

(t/deftest an-endpoint-drag-cannot-start-during-the-restore-rpc
  (check-blocked-drag :restoring))

(t/deftest an-endpoint-drag-cannot-start-during-the-restore-read
  (check-blocked-drag :loading))

(defn- check-stale-drag
  [base]
  (with-drag
    nil
    (fn [{:keys [store commits line-id replace-base move release]}]
      (move)
      (replace-base base)
      (t/is (nil? (get-in @store [:workspace-local :transform])) "The old preview is cleared before release")
      (move)
      (t/is (= 40 (end-x store line-id)) "A sampled preview does not write to the new base")
      (release)
      (t/is (= 40 (end-x store line-id)) "Releasing the drag does not write to the new base")
      (t/is (empty? @commits)))))

(t/deftest a-late-endpoint-preview-and-drop-cannot-write-to-a-replaced-version
  (check-stale-drag :vern))

(t/deftest a-late-endpoint-preview-and-drop-cannot-write-to-a-new-opening
  (check-stale-drag :opening))

(t/deftest a-normal-endpoint-drag-commits-only-one-undo-step
  (with-drag
    nil
    (fn [{:keys [store commits line-id move release]}]
      (move)
      (t/is (= 20 (end-x store line-id)) "Preview does not write to the model")
      (t/is (empty? @commits))
      (release)
      (t/is (= 60 (end-x store line-id)))
      (t/is (= [true] (mapv :save-undo? @commits)))
      (ptk/emit! store dwu/undo)
      (t/is (= 20 (end-x store line-id))))))

(t/deftest restore-cancellation-stops-an-active-endpoint-drag
  (with-drag
    nil
    (fn [{:keys [store commits line-id move release]}]
      (move)
      (ptk/emit! store (ptk/data-event ::plk/cancel-gestures))
      (move)
      (release)
      (t/is (= 20 (end-x store line-id)))
      (t/is (empty? @commits)))))

(t/deftest wasm-endpoint-preview-restores-renderer-geometry-on-cancellation
  (let [rendered (atom nil)]
    (with-redefs [wasm.shape/process-shape-changes!
                  (mock/stub (fn [objects changes]
                               (doseq [[id attrs] changes]
                                 (when (contains? (set attrs) :content)
                                   (reset! rendered (-> (get objects id) :content
                                                        (nth 1) path.helpers/segment->point :x))))))]
      (with-drag
        nil
        (fn [{:keys [store commits line-id move release]}]
          (move)
          (t/is (= 60 @rendered))
          (t/is (= 20 (end-x store line-id)))
          (ptk/emit! store (ptk/data-event ::plk/cancel-gestures))
          (t/is (= 20 @rendered))
          (release)
          (t/is (empty? @commits)))
        :wasm))))

(mf/defc drag-path*
  [{:keys [objects line-id]}]
  (let [shape (get (mf/deref objects) line-id)]
    [:svg [:> path-ui/path-wrapper* {:shape shape}]]))

(defn- ^:async with-mounted-path
  [store line-id f]
  (let [dom          (JSDOM. "<!doctype html><div id='root'></div>")
        window       (.-window dom)
        document     (.-document window)
        old-window   (.-window js/globalThis)
        old-document (.-document js/globalThis)
        old-act      (.-IS_REACT_ACT_ENVIRONMENT js/globalThis)
        container    (.getElementById document "root")]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) true)
    (try
      (let [root    (rdc/createRoot container)
            objects (l/derived dsh/lookup-page-objects store)]
        (try
          (await (react/act #(.render root (mf/html [:> drag-path* {:objects objects :line-id line-id}]))))
          (await (f (fn []
                      (some-> (.querySelector container "path[d]") (.getAttribute "d")))))
          (finally
            (await (react/act #(.unmount root))))))
      (finally
        (.close window)
        (set! (.-window js/globalThis) old-window)
        (set! (.-document js/globalThis) old-document)
        (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) old-act)))))

(t/deftest ^:async confirming-restore-discards-the-visible-endpoint-preview-before-the-rpc
  (let [restore (rx/subject)
        posts   (atom [])
        errors  (atom [])
        fail    (ex-info "Restore failed" {:type :network})]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [page-id  (uuid/next)
               line-id  (uuid/next)
               position (rx/behavior-subject (gpt/point 20 0))
               tick     (rx/subject)
               data     (thp/file-data page-id line-id "Line" :type :path :content (line-content 20))
               data     (update-in data [:pages-index page-id :objects line-id] path/update-geometry)
               stream   (ptk/input-stream store)
               commits  (atom [])
               at-rpc   (atom nil)
               rpc-sub  (->> requests$
                             (rx/filter (fn [[cmd]] (= :restore-file-snapshot cmd)))
                             (rx/subs! (fn [_]
                                         (reset! at-rpc
                                                 {:end-x (end-x store line-id)
                                                  :transform (get-in @store [:workspace-local :transform])}))))
               undo-sub (rx/subs! #(ptk/emit! store %) (dwu/watch-commits stream))
               sub      (->> stream (rx/filter dch/commit?) (rx/subs! #(swap! commits conj @%)))]
           (try
             (ptk/emit! store (thp/open-file file-id page-id data) #(assoc % :workspace-load-id (uuid/next)))
             (await
              (mock/with-mocks*
                {st/state store
                 refs/persistence (l/derived :persistence store)
                 refs/workspace-local (l/derived :workspace-local store)
                 layout/persist-layout-flags! (mock/stub identity)
                 ms/mouse-position position
                 ms/mouse-position-shift (rx/behavior-subject true)
                 rx/sample (mock/stub (fn [_ source] (rx/sample-when tick source)))}
                (await
                 (with-mounted-path
                   store line-id
                   (^:async fn [get-path]
                     (let [original (get-path)
                           shape    (get (dsh/lookup-page-objects @store) line-id)
                           move     (fn [x]
                                      (rx/push! position (gpt/point x 0))
                                      (rx/push! tick nil))]
                       (t/is (= (str (line-content 20)) original))
                       (await (react/act #(ptk/emit! store (dwt/start-move-line-point shape 1))))
                       (await (react/act #(move 50)))
                       (t/is (= (str (line-content 50)) (get-path)))
                       (await (react/act #(ptk/emit! store (versions/enter-restore (uuid/next)))))
                       (await (react/act #(move 60)))
                       (t/is (= (str (line-content 60)) (get-path)) "Confirmation alone does not block the gesture")
                       (t/is (= 20 (end-x store line-id)))
                       (t/is (empty? @commits))
                       (await
                        (react/act
                         (^:async fn []
                           (ptk/emit! store (versions/confirm-restore (:token (versions/get-version-controls @store))))
                           (await (async/wait-for #(some (fn [[cmd]] (= :restore-file-snapshot cmd)) @requests)
                                                  "restore reaches the transport"
                                                  {:signal requests$})))))
                       (t/is (= original (get-path)))
                       (t/is (= {:end-x 20 :transform nil} @at-rpc))
                       (await (react/act #(rx/error! restore fail)))
                       (await (async/wait-for #(seq @errors) "the restore error reaches the store"))
                       (await (react/act #(ptk/emit! store (mse/->MouseEvent :up false false false false))))
                       (t/is (= original (get-path)))
                       (t/is (= [fail] @errors))
                       (t/is (= 20 (end-x store line-id)))
                       (t/is (empty? @commits))
                       (t/is (empty? (pcm/pending-commits (:persistence @store) file-id)))
                       (t/is (empty? (get-in @store [:workspace-undo :items])))
                       (t/is (empty? @posts))))))))
             (finally
               (rx/dispose! sub)
               (rx/dispose! rpc-sub)
               (rx/dispose! undo-sub)))))
       (fn [cmd params]
         (case cmd
           :restore-file-snapshot (rx/take 1 restore)
           :update-file-v2 (do (swap! posts conj params)
                               (rx/of (thp/save-response (:revn params) (:vern params))))))
       #(swap! errors conj %)))))
