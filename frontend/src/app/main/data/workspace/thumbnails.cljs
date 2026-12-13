;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.thumbnails
  (:require
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.logging :as l]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.component :as ctc]
   [app.common.types.shape-tree :as ctt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as-alias dps]
   [app.main.data.workspace.notifications :as-alias wnt]
   [app.main.data.workspace.pages :as-alias dwpg]
   [app.main.rasterizer :as thr]
   [app.main.refs :as refs]
   [app.main.render :as render]
   [app.main.repo :as rp]
   [app.util.queue :as q]
   [app.util.storage :as storage]
   [app.util.timers :as tm]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

(l/set-level! :warn)

(defn- find-request
  [params item]
  (and (= (unchecked-get params "file-id")
          (unchecked-get item "file-id"))
       (= (unchecked-get params "page-id")
          (unchecked-get item "page-id"))
       (= (unchecked-get params "shape-id")
          (unchecked-get item "shape-id"))
       (= (unchecked-get params "tag")
          (unchecked-get item "tag"))))

(defn- create-request
  "Creates a request to generate a thumbnail for the given ids."
  [file-id page-id shape-id tag]
  #js {:file-id file-id
       :page-id page-id
       :shape-id shape-id
       :tag tag})

;; Defines the thumbnail queue
(defonce queue
  (q/create find-request (/ 1000 30)))

(defn clear-queue!
  []
  (l/dbg :hint "clearing thumbnail queue")
  (q/clear! queue))

;; This function first renders the HTML calling `render/render-frame` that
;; returns HTML as a string, then we send that data to the iframe rasterizer
;; that returns the image as a Blob. Finally we create a URI for that blob.
(defn- render-thumbnail
  "Returns the thumbnail for the given ids"
  [state file-id page-id frame-id tag]
  (let [object-id (thc/fmt-object-id file-id page-id frame-id tag)
        tp        (ct/tpoint-ms)
        objects   (-> (dsh/lookup-file-data state file-id)
                      (dsh/get-page page-id)
                      :objects)
        shape     (get objects frame-id)]

    (->> (render/render-frame objects shape object-id)
         (rx/take 1)
         (rx/filter some?)
         (rx/mapcat thr/render)
         (rx/tap #(l/dbg :hint "thumbnail rendered"
                         :elapsed (dm/str (tp) "ms"))))))

(defn- request-thumbnail
  "Enqueues a request to generate a thumbnail for the given ids.

  The render runs inside `rx/defer` and catches its errors, so a failing
  render completes its queue item instead of reaching the queue error
  callback, which would leave the remaining items unprocessed."
  [state file-id page-id shape-id tag]
  (let [request (create-request file-id page-id shape-id tag)]
    (q/enqueue-unique
     queue request
     (fn []
       (->> (rx/defer #(render-thumbnail state file-id page-id shape-id tag))
            (rx/catch (fn [cause]
                        (.error js/console cause)
                        (rx/empty))))))))

(defn- item-object-id
  [file-id page-id [tag frame-id]]
  (thc/fmt-object-id file-id page-id frame-id tag))

(defn- render-batch-item
  [state file-id page-id item]
  (let [[tag frame-id] item]
    (->> (request-thumbnail state file-id page-id frame-id tag)
         (rx/map (fn [blob] {:item item :blob blob})))))

(defn- clear-thumbnail-batch
  []
  (let [pending (volatile! nil)]
    (ptk/reify ::clear-thumbnail-batch
      ptk/UpdateEvent
      (update [_ state]
        (let [items (get state ::thumbnails-deletion-queue)]
          (when (seq items)
            (vreset! pending items))
          (dissoc state ::thumbnails-deletion-queue)))

      ptk/WatchEvent
      (watch [_ _ _]
        (let [items (reduce-kv (fn [acc object-id uri]
                                 (when (str/starts-with? uri "blob:")
                                   (tm/schedule-on-idle (partial wapi/revoke-uri uri)))
                                 (conj acc object-id))
                               []
                               @pending)]
          (l/dbg :hint "clear-thumbnail-batch" :total (count items))
          (->> (rx/from (partition-all 200 items))
               (rx/mapcat
                (fn [batch]
                  (l/dbg :hint "clear-thumbnail-batch" :batch-size (count batch))
                  (->> (rp/cmd! :delete-file-object-thumbnails
                                {:object-ids (vec batch)})
                       (rx/catch rx/empty)
                       (rx/ignore))))))))))

(defn remove-from-deletion-queue
  "Removes an object-id from the pending deletion queue in state.
   Used by update-thumbnail to cancel a pending batched delete before
   creating a new thumbnail for the same object."
  [object-id]
  (ptk/reify ::remove-from-deletion-queue
    ptk/UpdateEvent
    (update [_ state]
      (update state ::thumbnails-deletion-queue dissoc object-id))))

(defn clear-thumbnail
  ([file-id page-id frame-id tag]
   (clear-thumbnail file-id (thc/fmt-object-id file-id page-id frame-id tag)))
  ([_file-id object-id]
   (ptk/reify ::clear-thumbnail
     cljs.core/IDeref
     (-deref [_] object-id)

     ptk/UpdateEvent
     (update [_ state]
       (let [uri (dm/get-in state [:thumbnails object-id :uri])]
         (l/dbg :hint "clear-thumbnail" :object-id object-id :uri uri)
         (-> state
             (update ::thumbnails-deletion-queue assoc object-id uri)
             (update :thumbnails dissoc object-id))))

     ptk/WatchEvent
     (watch [_ _ stream]
       (let [stopper-s (->> stream
                            (rx/filter (ptk/type? ::clear-thumbnail)))]
         (->> (rx/timer 200)
              (rx/take 1)
              (rx/map (fn [_] (clear-thumbnail-batch)))
              (rx/take-until stopper-s)))))))

(defn clear-stale-thumbnails
  "Events that clear the thumbnails of the root frames `frame-ids`, with
  their component thumbnails, and of the main components `main-ids` of
  `page-id`."
  [file-id page-id {:keys [frame-ids main-ids]}]
  (rx/concat
   (->> (rx/from frame-ids)
        (rx/mapcat (fn [id]
                     (rx/of (clear-thumbnail file-id page-id id "frame")
                            (clear-thumbnail file-id page-id id "component")))))
   (->> (rx/from main-ids)
        (rx/map #(clear-thumbnail file-id page-id % "component")))))

(defn assoc-thumbnail
  [object-id uri]
  (let [prev-uri* (volatile! nil)]
    (ptk/reify ::assoc-thumbnail
      ptk/UpdateEvent
      (update [_ state]
        (let [prev-entry (dm/get-in state [:thumbnails object-id])
              now        (ct/now)]
          (some->> prev-entry :uri (vreset! prev-uri*))
          (l/trc :hint "assoc thumbnail" :object-id object-id :uri uri)
          (-> state
              (update :thumbnails assoc object-id {:uri uri :rendered-at now}))))

      ptk/EffectEvent
      (effect [_ _ _]
        (tm/schedule-on-idle
         (fn []
           (when-let [uri (deref prev-uri*)]
             (wapi/revoke-uri uri))))))))

(defn duplicate-thumbnail
  [old-id new-id]
  (ptk/reify ::duplicate-thumbnail
    ptk/UpdateEvent
    (update [_ state]
      (let [old-id (dm/str old-id)
            new-id (dm/str new-id)
            thumbnail (dm/get-in state [:thumbnails old-id])]
        (update state :thumbnails assoc new-id thumbnail)))))

(defn update-thumbnail
  "Updates the thumbnail information for the given `id`"
  [file-id page-id frame-id tag requester]
  (let [object-id (thc/fmt-object-id file-id page-id frame-id tag)]
    (ptk/reify ::update-thumbnail
      cljs.core/IDeref
      (-deref [_] object-id)

      ptk/WatchEvent
      (watch [_ state stream]
        (l/dbg :hint "update thumbnail" :requester requester :object-id object-id :tag tag)
        (let [tp (ct/tpoint-ms)]
          ;; Send the update to the back-end
          (->> (request-thumbnail state file-id page-id frame-id tag)
               (rx/mapcat (fn [blob]
                            (let [uri    (wapi/create-uri blob)
                                  params {:file-id file-id
                                          :object-id object-id
                                          :media blob
                                          :tag (or tag "frame")}]

                              (rx/merge
                               (rx/of (assoc-thumbnail object-id uri)
                                      (remove-from-deletion-queue object-id))
                               (->> (rp/cmd! :create-file-object-thumbnail params)
                                    (rx/catch rx/empty)
                                    (rx/ignore))))))

               (rx/catch (fn [cause]
                           (.error js/console cause)
                           (rx/empty)))

               (rx/tap #(l/dbg :hint "thumbnail updated" :elapsed (dm/str (tp) "ms")))

               ;; We cancel all the stream if user starts editing while
               ;; thumbnail is generating
               (rx/take-until
                (->> stream
                     (rx/filter (ptk/type? ::clear-thumbnail))
                     (rx/filter #(= (deref %) object-id))))))))))

(defn update-thumbnails
  "Renders and persists a batch of thumbnails of the same file."
  [file-id page-id items requester]
  (ptk/reify ::update-thumbnails
    cljs.core/IDeref
    (-deref [_] (mapv #(item-object-id file-id page-id %) items))

    ptk/WatchEvent
    (watch [_ state stream]
      (let [tp         (ct/tpoint-ms)
            object-ids (mapv #(item-object-id file-id page-id %) items)
            cleared    (volatile! #{})
            clear-sub  (rx/subscribe
                        (->> stream
                             (rx/filter (ptk/type? ::clear-thumbnail))
                             (rx/tap (fn [event]
                                       (let [object-id (deref event)]
                                         (when (some #(= % object-id) object-ids)
                                           (vswap! cleared conj object-id))))))
                        (fn [_] nil))
            rendered   (->> (apply rx/merge (map #(render-batch-item state file-id page-id %) items))
                            (rx/share))
            events     (->> (rx/merge
                             (->> rendered
                                  (rx/mapcat
                                   (fn [{:keys [item blob]}]
                                     (let [object-id (item-object-id file-id page-id item)]
                                       (if (contains? @cleared object-id)
                                         (rx/empty)
                                         (let [uri (wapi/create-uri blob)]
                                           (rx/from
                                            [(assoc-thumbnail object-id uri)
                                             (remove-from-deletion-queue object-id)])))))))
                             (->> rendered
                                  (rx/reduce conj [])
                                  (rx/mapcat
                                   (fn [results]
                                     (let [valid  (remove (fn [{:keys [item]}]
                                                            (contains? @cleared
                                                                       (item-object-id file-id page-id item)))
                                                          results)
                                           params {:file-id file-id
                                                   :object-ids (mapv #(item-object-id file-id page-id (:item %)) valid)
                                                   :tags (mapv #(first (:item %)) valid)
                                                   :media (mapv :blob valid)}]
                                       (if (seq valid)
                                         (->> (rp/cmd! :create-file-object-thumbnails params)
                                              (rx/catch rx/empty)
                                              (rx/ignore))
                                         (rx/empty)))))))
                            (rx/tap #(l/dbg :hint "thumbnails updated"
                                            :requester requester
                                            :elapsed (dm/str (tp) "ms")))
                            (rx/finalize #(rx/dispose! clear-sub)))]
        events))))

(defn- extract-frame-changes
  "Process a changes set in a commit to extract the frames that are changing"
  [page-id [event [old-data new-data]]]

  (let [changes (:changes event)
        ;; cache for the get-frame-ids function
        frame-id-cache (atom {})]

    (letfn [(lookup-data-objects [data page-id]
              (dm/get-in data [:pages-index page-id :objects]))

            (extract-ids [{:keys [page-id type] :as change}]
              (case type
                :add-obj [[page-id (:id change)]]
                :mod-obj [[page-id (:id change)]]
                :del-obj [[page-id (:id change)]]
                :mov-objects (->> (:shapes change) (map #(vector page-id %)))
                []))

            (get-frame-ids [id]
              (let [old-objects     (lookup-data-objects old-data page-id)
                    new-objects     (lookup-data-objects new-data page-id)

                    new-shape       (get new-objects id)
                    old-shape       (get old-objects id)

                    old-frame-id    (if (cfh/frame-shape? old-shape) id (:frame-id old-shape))
                    new-frame-id    (if (cfh/frame-shape? new-shape) id (:frame-id new-shape))

                    root-frame-old? (cfh/root-frame? old-objects old-frame-id)
                    root-frame-new? (cfh/root-frame? new-objects new-frame-id)
                    instance-root?  (ctc/instance-root? new-shape)
                    local-result    (cond-> #{}
                                      root-frame-old?
                                      (conj ["frame" old-frame-id])

                                      root-frame-new?
                                      (conj ["frame" new-frame-id])

                                      instance-root?
                                      (conj ["component" id]))]

                (swap! frame-id-cache assoc id local-result)

                (let [result
                      (cond-> local-result
                        (and (uuid? (:frame-id old-shape))
                             (not= uuid/zero (:frame-id old-shape))
                             (not= id (:frame-id old-shape)))
                        (into (get-frame-ids-cached (:frame-id old-shape)))

                        (and (uuid? (:frame-id new-shape))
                             (not= uuid/zero (:frame-id new-shape))
                             (not= id (:frame-id new-shape)))
                        (into (get-frame-ids-cached (:frame-id new-shape))))]
                  (swap! frame-id-cache assoc id result)
                  result)))

            (get-frame-ids-cached [id]
              (if (contains? @frame-id-cache id)
                (get @frame-id-cache id)
                (get-frame-ids id)))]
      (into #{}
            (comp (mapcat extract-ids)
                  (filter (fn [[page-id']] (= page-id page-id')))
                  (map (fn [[_ id]] id))
                  (mapcat get-frame-ids-cached))
            changes))))

;; Board thumbnails used to render text shapes without position-data as
;; nothing instead of falling back to the foreignObject renderer (see
;; frame-imposter in app.main.render), so any board thumbnail cached before
;; that fix may be missing its text. The backend doesn't tell the client
;; when a fetched thumbnail was generated, so we can't tell stale apart from
;; fresh by inspecting it; instead each board thumbnail with text content is
;; regenerated at most once per browser, tracked via local-storage so repeat
;; visits (once healed) don't keep re-rendering it.
(def ^:private healed-storage-key ::healed-text-thumbnails)

(defn- frame-has-text?
  [objects frame-id]
  (->> (cfh/get-children-with-self objects frame-id)
       (some cfh/text-shape?)
       (some?)))

(defn- unhealed-text-thumbnail?
  [state object-id]
  (and (some? (dm/get-in state [:thumbnails object-id :uri]))
       (not (contains? (get @storage/global healed-storage-key) object-id))))

(defn- mark-thumbnail-healed!
  [object-id]
  (swap! storage/global update healed-storage-key (fnil conj #{}) object-id))

(defn- heal-stale-text-thumbnails
  "Emits an `update-thumbnail` for every board on the page that has text
  content and hasn't already been healed (see `healed-storage-key`) in this
  browser."
  [state file-id page-id]
  (let [objects   (-> (dsh/lookup-file-data state file-id)
                      (dsh/get-page page-id)
                      :objects)
        frame-ids (ctt/get-root-frames-ids objects)
        xf        (comp
                   (filter #(frame-has-text? objects %))
                   (keep
                    (fn [frame-id]
                      (let [object-id (thc/fmt-object-id file-id page-id frame-id "frame")]
                        (when (unhealed-text-thumbnail? state object-id)
                          [frame-id object-id])))))]
    (->> (rx/from (eduction xf frame-ids))
         (rx/map
          (fn [[frame-id object-id]]
            (mark-thumbnail-healed! object-id)
            (update-thumbnail file-id page-id frame-id "frame" "heal-stale-text-thumbnails"))))))

(defn watch-state-changes
  "Watch the state for changes inside frames. If a change is detected will force a rendering
  of the frame data so the thumbnail can be updated."
  [file-id page-id]
  (ptk/reify ::watch-state-changes
    ptk/WatchEvent
    (watch [_ state stream]
      (let [stopper-s (rx/filter
                       (fn [event]
                         (as-> (ptk/type event) type
                           (or (= ::dwpg/finalize-page type)
                               (= ::watch-state-changes type))))
                       stream)

            workspace-data-s
            (->> (rx/concat
                  (rx/of nil)
                  (rx/from-atom refs/workspace-data {:emit-current-value? true}))
                 ;; We need to keep the old-objects so we can check the frame for the
                 ;; deleted objects
                 (rx/buffer 2 1)
                 (rx/share))

            ;; All commits stream, indepentendly of the source of the commit.
            ;; A rollback's rebase is not a commit but changes the data too.
            all-commits-s
            (->> stream
                 (rx/filter #(or (dch/commit? %)
                                 (ptk/type? ::dch/rebase-commits %)))
                 (rx/map deref)
                 (rx/observe-on :async)
                 (rx/with-latest-from workspace-data-s)
                 (rx/merge-map (partial extract-frame-changes page-id))
                 (rx/tap #(l/trc :hint "inconming change" :origin "all" :frame-id (dm/str %)))
                 (rx/share))

            notifier-s
            (->> stream
                 (rx/filter (ptk/type? ::dps/commit-persisted))
                 (rx/debounce 5000)
                 (rx/tap #(l/trc :hint "buffer initialized")))]

        (->> (rx/merge
              ;; Heal boards with text whose cached thumbnail may predate the
              ;; text-position fix (see heal-stale-text-thumbnails).
              (heal-stale-text-thumbnails state file-id page-id)

              ;; Perform instant thumbnail cleaning of affected frames
              ;; and interrupt any ongoing update-thumbnail process
              ;; related to current frame-id
              (->> all-commits-s
                   ;; Ensure each clear-thumbnail event is dispatched in its
                   ;; own macrotask tick. Without this, multiple changes
                   ;; arriving on the same synchronous tick would emit
                   ;; several clear-thumbnail events back-to-back, causing
                   ;; their debounce timers (rx/take-until stopper-s) to
                   ;; race and potentially leave multiple clear-thumbnail-batch
                   ;; timers alive simultaneously.
                   (rx/observe-on :async)
                   (rx/mapcat (fn [[tag frame-id]]
                                (rx/of (clear-thumbnail file-id page-id frame-id tag)))))

              ;; Generate thumbnails in batches, once user becomes
              ;; inactive for some instant.
              (->> all-commits-s
                   (rx/buffer-until notifier-s)
                   (rx/map #(into #{} %))
                   (rx/mapcat #(partition-all 25 %))
                   (rx/filter seq)
                   (rx/map (fn [batch]
                             (update-thumbnails file-id page-id (vec batch) "watch-state-changes")))))

             (rx/take-until stopper-s))))))
