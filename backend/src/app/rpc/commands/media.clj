;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.media
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [app.jobs :as jobs]
   [app.loggers.audit :as-alias audit]
   [app.media :as media]
   [app.media.svg :as svg]
   [app.media.validation :as media.v]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as climit]
   [app.rpc.commands.files :as files]
   [app.rpc.doc :as-alias doc]
   [app.rpc.quotes :as quotes]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.util.services :as sv]
   [datoteka.fs :as fs]
   [datoteka.io :as io])
  (:import
   java.io.OutputStream))

(def thumbnail-options
  {:width 100
   :height 100
   :quality 85
   :format :jpeg})

;; --- Create File Media object (upload)

(declare ^:private create-file-media-object)

(def ^:private schema:upload-file-media-object
  [:map {:title "upload-file-media-object" :closed true}
   [:file-id ::sm/uuid]
   [:is-local ::sm/boolean]
   [:name [:string {:max 250}]]
   [:content media.v/schema:upload]])

(sv/defmethod ::upload-file-media-object
  {::doc/added "1.17"
   ::doc/changes [["2.19" "The optional :id param is rejected with a params-validation error; the server always generates the identifier"]]
   ::sm/params schema:upload-file-media-object
   ::rpc/multipart-only-params [:content]
   ::climit/id [[:process-image/by-profile ::rpc/profile-id]
                [:process-image/global]]}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id file-id content] :as params}]
  (files/check-edition-permissions! pool profile-id file-id)
  (media.v/check-upload-path content)
  (media.v/check-media-type content)
  (media.v/check-media-size content)

  ;; The byte quota stays disabled; it would sum storage per upload. The
  ;; attachment returns the team under lock for audit attribution.
  (let [[mobj team-id] (create-file-media-object cfg params)]
    (with-meta mobj
      {::audit/replace-props
       {:name (:name params)
        :file-id file-id
        :team-id team-id
        :is-local (:is-local params)
        :size (:size content)
        :mtype (:mtype content)}})))

(defn- big-enough-for-thumbnail?
  "Checks if the provided image info is big enough for
  create a separate thumbnail storage object."
  [info]
  (or (> (:width info) (:width thumbnail-options))
      (> (:height info) (:height thumbnail-options))))

(defn- svg-image?
  [info]
  (= (:mtype info) "image/svg+xml"))

;; NOTE: we use the `on conflict do update` instead of `do nothing`
;; because postgresql does not returns anything if no update is
;; performed, the `do update` does the trick.

(def sql:create-file-media-object
  "insert into file_media_object (id, file_id, is_local, name, media_id, thumbnail_id, width, height, mtype)
   values (?, ?, ?, ?, ?, ?, ?, ?, ?)
       on conflict (id) do update set created_at=file_media_object.created_at
       returning *")

;; Uploads are independent of the attachment transaction. Touch blobs so
;; storage GC can reclaim any we fail to attach, after checking references.

(defn- process-main-image
  [info]
  (let [{:keys [path mtype]} (svg/sanitize-svg-upload info)
        hash  (sto/calculate-hash path)
        data  (-> (sto/content path)
                  (sto/wrap-with-hash hash))]
    {::sto/content data
     ::sto/deduplicate? true
     ::sto/touch true
     ::sto/touched-at (:ts info)
     :content-type mtype
     :bucket "file-media-object"}))

(defn- process-thumb-image
  [cfg info]
  (let [thumb (media/run cfg (assoc thumbnail-options
                                    :cmd :generic-thumbnail
                                    :input info))
        hash  (sto/calculate-hash (:data thumb))
        data  (-> (sto/content (:data thumb) (:size thumb))
                  (sto/wrap-with-hash hash))]
    {::sto/content data
     ::sto/deduplicate? true
     ::sto/touch true
     ::sto/touched-at (:ts info)
     :content-type (:mtype thumb)
     :bucket "file-media-object"}))

(defn- process-image
  [cfg content]
  (let [info (media/run cfg {:cmd :info :input content})]
    (cond-> info
      (and (not (svg-image? info))
           (big-enough-for-thumbnail? info))
      (assoc ::thumb (process-thumb-image cfg info))

      :always
      (assoc ::image (process-main-image info)))))

(defn- create-file-media-object
  [{:keys [::sto/storage] :as cfg}
   {:keys [::rpc/profile-id id file-id is-local name content from-url? session-id]}]

  (let [tpoint (ct/tpoint)
        id     (or id (uuid/next))
        origin (cond
                 from-url?
                 "url"
                 session-id
                 "chunks"
                 :else
                 "direct")]

    (l/dbg :hint "create file-media-object"
           :step "init"
           :id (str id)
           :mtype (:mtype content)
           :size (:size content)
           :path (str (:path content))
           :origin origin)

    (let [result  (process-image cfg content)
          image   (sto/put-object! storage (::image result))
          thumb   (when-let [params (::thumb result)]
                    (sto/put-object! storage params))
          elapsed (tpoint)]

      (l/dbg :hint "create file-media-object"
             :step "end"
             :id (str id)
             :mtype (:mtype content)
             :size (:size content)
             :path (str (:path content))
             :origin origin
             :elapsed (ct/format-duration elapsed))

      (db/tx-run! cfg
                  (fn [{:keys [::db/conn]}]
                    (let [{:keys [team-id]} (lifecycle/lock-live-file-path conn file-id)]
                      (files/check-edition-permissions! conn profile-id file-id)
                      (let [mobj (db/exec-one! conn [sql:create-file-media-object
                                                     id file-id is-local name
                                                     (:id image) (:id thumb)
                                                     (:width result) (:height result) (:mtype result)])]
                        [mobj team-id])))))))

;; --- Create File Media Object (from URL)

(def ^:private schema:create-file-media-object-from-url
  [:map {:title "create-file-media-object-from-url" :closed true}
   [:file-id ::sm/uuid]
   [:is-local ::sm/boolean]
   [:url ::sm/uri]
   [:name {:optional true} [:string {:max 250}]]])

(sv/defmethod ::create-file-media-object-from-url
  {::doc/added "1.17"
   ::doc/changes [["2.19" "The optional :id param is rejected with a params-validation error; the server always generates the identifier"]]
   ::climit/id [[:process-image/by-profile ::rpc/profile-id]
                [:process-image/global]]
   ::sm/params schema:create-file-media-object-from-url}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id file-id url name] :as params}]
  (files/check-edition-permissions! pool profile-id file-id)
  (let [content (media/download-image cfg url)
        [mobj]  (create-file-media-object cfg (assoc params
                                                     :from-url? true
                                                     :content content
                                                     :name (d/nilv name "unknown")))]
    mobj))


;; --- Clone File Media object (Upload and create from url)

(declare clone-file-media-object)

(def ^:private schema:clone-file-media-object
  [:map {:title "clone-file-media-object"}
   [:file-id ::sm/uuid]
   [:is-local ::sm/boolean]
   [:id ::sm/uuid]])

(sv/defmethod ::clone-file-media-object
  {::doc/added "1.17"
   ::sm/params schema:clone-file-media-object
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id file-id] :as params}]
  (files/check-edition-permissions! conn profile-id file-id)
  (clone-file-media-object cfg params))

(defn clone-file-media-object
  [{:keys [::db/conn]} {:keys [::rpc/profile-id id file-id is-local]}]
  (let [mobj (db/get-by-id conn :file-media-object id)]
    (when-not mobj
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "source media object not found"))
    (files/check-read-permissions! conn profile-id (:file-id mobj))
    (lifecycle/lock-live-file-path conn file-id)
    (files/check-edition-permissions! conn profile-id file-id)
    (db/insert! conn :file-media-object
                {:id (uuid/next)
                 :file-id file-id
                 :is-local is-local
                 :name (:name mobj)
                 :media-id (:media-id mobj)
                 :thumbnail-id (:thumbnail-id mobj)
                 :width  (:width mobj)
                 :height (:height mobj)
                 :mtype  (:mtype mobj)})))

;; --- Chunked Upload: Create an upload session

(def ^:private schema:create-upload-session
  [:map {:title "create-upload-session"}
   [:total-chunks [::sm/int {:min 1}]]])

(def ^:private schema:create-upload-session-result
  [:map {:title "create-upload-session-result"}
   [:session-id ::sm/uuid]])

(sv/defmethod ::create-upload-session
  {::doc/added "2.17"
   ::sm/params schema:create-upload-session
   ::sm/result schema:create-upload-session-result}
  [{:keys [::db/pool] :as cfg}
   {:keys [::rpc/profile-id total-chunks]}]

  (let [max-chunks (cf/get :quotes-upload-chunks-per-session)]
    (when (> total-chunks max-chunks)
      (ex/raise :type :restriction
                :code :max-quote-reached
                :target "upload-chunks-per-session"
                :quote max-chunks
                :count total-chunks)))

  (quotes/check! cfg {::quotes/id ::quotes/upload-sessions-per-profile
                      ::quotes/profile-id profile-id})

  (let [session-id (uuid/next)]
    (db/insert! pool :upload-session
                {:id           session-id
                 :profile-id   profile-id
                 :total-chunks total-chunks})
    {:session-id session-id}))

;; --- Chunked Upload: Upload a single chunk

(declare ^:private check-upload-chunk-slot)

(def ^:private schema:upload-chunk
  [:map {:title "upload-chunk"}
   [:session-id ::sm/uuid]
   [:index      ::sm/int]
   [:content    media.v/schema:upload]])

(def ^:private schema:upload-chunk-result
  [:map {:title "upload-chunk-result"}
   [:session-id ::sm/uuid]
   [:index      ::sm/int]])

(def ^:private sql:link-upload-session-chunk
  "UPDATE upload_session_chunk
      SET object_id = ?
    WHERE session_id = ?
      AND chunk_index = ?
      AND object_id IS NULL")

(defn- link-upload-session-chunk!
  "Links a stored blob to its reserved (session, index) slot. Returns the
  number of updated mappings (0 when the mapping vanished concurrently:
  the session was consumed or purged after the reserve)."
  [pool object-id session-id index]
  (-> (db/exec-one! pool [sql:link-upload-session-chunk object-id session-id index])
      (db/get-update-count)))

(sv/defmethod ::upload-chunk
  {::doc/added "2.17"
   ::sm/params schema:upload-chunk
   ::rpc/multipart-only-params [:content]
   ::sm/result schema:upload-chunk-result}
  [{:keys [::db/pool] :as cfg}
   {:keys [::rpc/profile-id session-id index content] :as _params}]
  (media.v/check-upload-path content)
  (let [session (db/tx-run! cfg check-upload-chunk-slot session-id profile-id index content)]
    (l/trc :hint "upload-chunk"
           :session-id session-id
           :chunk (str index "/" (:total-chunks session))
           :size (:size content)
           :path (:path content))

    ;; NOTE: the blob is written outside any transaction on purpose (see
    ;; mem:backend/storage): a failed write must never mingle with the
    ;; mapping transaction. If the write or the link below fails, the
    ;; reserved mapping is removed and the error propagates, so the client
    ;; retries the index in the same session. If the process dies between
    ;; the reserve and the link, a NULL mapping is left behind and the
    ;; client starts a new session (sessions are ephemeral).
    (let [storage (sto/resolve cfg)
          data    (sto/content (:path content))
          object  (try
                    (sto/put-object! storage
                                     {::sto/content      data
                                      ::sto/deduplicate? false
                                      ::sto/touched-at   (ct/in-future {:hours 1})
                                      :content-type      (:mtype content)
                                      :bucket            sto/upload-session-bucket})
                    (catch Throwable cause
                      (db/delete! pool :upload-session-chunk
                                  {:session-id session-id :chunk-index index})
                      (throw cause)))
          linked  (try
                    (link-upload-session-chunk! pool (:id object) session-id index)
                    (catch Throwable cause
                      ;; The blob was stored but the link failed: drop the
                      ;; reservation so the client can retry the index in
                      ;; the same session; the orphaned object stays
                      ;; touched so touched-gc reclaims it.
                      (db/delete! pool :upload-session-chunk
                                  {:session-id session-id :chunk-index index})
                      (throw cause)))]
      (when (zero? linked)
        ;; The mapping vanished concurrently (session consumed or purged
        ;; after the reserve); the orphaned object stays touched so
        ;; touched-gc reclaims it.
        (ex/raise :type :not-found
                  :code :object-not-found
                  :hint "upload session no longer available"
                  :session-id session-id))))

  {:session-id session-id
   :index      index})

(defn- check-upload-chunk-slot
  "Reserves the (session, index) slot: locks the session row, runs all
  validations and inserts the mapping with a NULL object_id, all in one
  transaction. Concurrent uploads of the same session serialize on the
  session lock, so the UNIQUE(session_id, chunk_index) constraint can
  never fire."
  [{:keys [::db/conn]} session-id profile-id index content]
  (let [session (db/get conn :upload-session {:id session-id :profile-id profile-id} {::db/for-update true})]
    (when (:deleted-at session)
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "upload session already consumed"
                :session-id session-id))

    (when (or (neg? index) (>= index (:total-chunks session)))
      (ex/raise :type :validation
                :code :invalid-chunk-index
                :hint "chunk index is out of range for this session"
                :session-id session-id
                :total-chunks (:total-chunks session)
                :index index))

    (when (> (:size content) (cf/get :upload-max-chunk-size))
      (ex/raise :type :validation
                :code :chunk-too-large
                :hint "chunk size exceeds the maximum allowed"
                :session-id session-id
                :index index
                :size (:size content)
                :max-size (cf/get :upload-max-chunk-size)))

    ;; NOTE: a mapping with NULL object_id also counts as occupied: either
    ;; its upload is still in flight, or its process died mid-flight and
    ;; the client must start a new session. Known failures (write or link)
    ;; remove the reservation above, so they stay retryable in the same
    ;; session.
    (when (db/get* conn :upload-session-chunk {:session-id session-id :chunk-index index})
      (ex/raise :type :validation
                :code :chunk-already-exists
                :hint "chunk already uploaded for this session and index"
                :session-id session-id
                :index index))

    (db/insert! conn :upload-session-chunk
                {:session-id  session-id
                 :object-id   nil
                 :chunk-index index})

    session))

;; --- Chunked Upload: shared helpers

(def ^:private sql:get-upload-session-chunks
  "SELECT so.id, so.size
     FROM upload_session_chunk AS usc
     JOIN storage_object AS so ON (so.id = usc.object_id)
    WHERE usc.session_id = ?
      AND so.deleted_at IS NULL
      AND so.status = 'valid'
    ORDER BY usc.chunk_index ASC")

(defn- get-upload-chunks
  [conn session-id]
  (db/exec! conn [sql:get-upload-session-chunks session-id]))

(defn validate-upload-session
  "Lock an owned upload and return its linked valid chunks. Incomplete,
  missing and consumed sessions are rejected without reading any blob."
  [{:keys [::db/conn]} profile-id session-id]
  (let [session (db/get conn :upload-session {:id session-id :profile-id profile-id}
                        {::db/for-update true})]
    (when (:deleted-at session)
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "upload session already consumed"
                :session-id session-id))
    (let [chunks (get-upload-chunks conn session-id)]
      (when (not= (count chunks) (:total-chunks session))
        (ex/raise :type :validation
                  :code :missing-chunks
                  :hint "number of stored chunks does not match expected total"
                  :session-id session-id
                  :expected (:total-chunks session)
                  :found (count chunks)))
      chunks)))

(def ^:private sql:consume-upload-sessions
  "Release quota on commit but keep mappings available to the reader until
  the GC deadline. PostgreSQL measures the hour from transaction start."
  "UPDATE upload_session SET deleted_at = now() + interval '1 hour'
    WHERE profile_id = ? AND id = ANY(?::uuid[]) AND deleted_at IS NULL
    RETURNING id")

(defn consume-upload-sessions
  "Admit an image or font batch before reading any bytes. Lock in UUID
  order and check import reservations in a fresh snapshot after each lock.
  Return ordered chunks by session ID only after consumption commits."
  [cfg profile-id session-ids]
  (let [expected (set session-ids)
        cfg      (assoc (db/own-transaction cfg) ::db/isolation :read-committed)]
    (when-not (= (count session-ids) (count expected))
      (ex/raise :type :validation :code :duplicate-upload-session
                :hint "each format needs a separate upload session"))
    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as tx-cfg}]
                  (let [uploads (reduce (fn [acc id]
                                          (let [chunks (validate-upload-session tx-cfg profile-id id)]
                                            (when (jobs/active-import-for-upload? tx-cfg {:id id :profile-id profile-id})
                                              (ex/raise :type :not-found :code :object-not-found))
                                            (assoc acc id chunks)))
                                        {} (sort session-ids))
                        ids     (db/create-array conn "uuid" session-ids)
                        rows    (db/exec! conn [sql:consume-upload-sessions profile-id ids])]
                    (when-not (= expected (into #{} (map :id) rows))
                      (ex/raise :type :not-found :code :object-not-found))
                    uploads)))))

(defn- concat-chunks
  "Reads all chunk storage objects in order and writes them to a single
  temporary file on the local filesystem. Returns a path to that file."
  [storage chunks on-chunk]
  (let [tmp (tmp/tempfile :prefix "penpot.chunked-upload.")]
    (try
      (with-open [^OutputStream out (io/output-stream tmp)]
        (doseq [{:keys [id]} chunks]
          (on-chunk)
          (let [sobj  (sto/get-object storage id)
                bytes (sto/get-object-bytes storage sobj)]
            (.write out ^bytes bytes))))
      tmp
      (catch Throwable cause
        (fs/delete tmp)
        (throw cause)))))

(defn assemble-upload-chunks
  "Copy previously validated chunks without holding the session lock.
  The caller owns the temporary file. This does not consume the session."
  [cfg chunks on-chunk]
  (let [size (reduce #(+ %1 (:size %2)) 0 chunks)]
    {:filename "upload"
     :size size
     :path (concat-chunks (sto/resolve cfg) chunks on-chunk)}))

(defn check-assembled-size
  "A decoder can accept a truncated image or font. Compare the local copy
  with the size from Storage metadata, not a client-supplied length."
  [{:keys [size path] :as content}]
  (when-not (= size (fs/size path))
    (ex/raise :type :internal :code :incomplete-upload
              :hint "assembled upload size does not match stored chunks"))
  content)

(defn get-upload-session-content
  "Read the owned session under a transaction lock without consuming it."
  ([cfg profile-id session-id]
   (get-upload-session-content cfg profile-id session-id (constantly nil) (constantly nil)))
  ([cfg profile-id session-id on-chunk on-assembled]
   (let [chunks  (validate-upload-session cfg profile-id session-id)
         storage (sto/resolve cfg ::db/reuse-conn true)
         path    (concat-chunks storage chunks on-chunk)]
     (try
       (on-assembled path)
       {:filename "upload"
        :path path
        :size (reduce #(+ %1 (:size %2)) 0 chunks)}
       (catch Throwable cause
         (fs/delete path)
         (throw cause))))))

(defn consume-upload-session
  "Consume an assembled import immediately in the caller's transaction."
  [conn profile-id session-id]
  (let [result (db/update! conn :upload-session
                           {:deleted-at (ct/now)}
                           {:id session-id :profile-id profile-id :deleted-at nil}
                           {::db/return-keys false})]
    (when (zero? (db/get-update-count result))
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "upload session no longer available"
                :session-id session-id))))

(defn assemble-chunks
  "Read and consume an owned session in the caller's transaction. The optional
  callbacks run before each chunk and after assembly, before consumption.
  upload-sessions-gc later removes the chunk mappings and touches their blobs."
  ([cfg profile-id session-id]
   (assemble-chunks cfg profile-id session-id (constantly nil)))
  ([cfg profile-id session-id on-chunk]
   (assemble-chunks cfg profile-id session-id on-chunk (constantly nil)))
  ([{:keys [::db/conn] :as cfg} profile-id session-id on-chunk on-assembled]
   (let [content (get-upload-session-content cfg profile-id session-id on-chunk on-assembled)]
     (try
       (consume-upload-session conn profile-id session-id)
       content
       (catch Throwable cause
         (fs/delete (:path content))
         (throw cause))))))

;; --- Chunked Upload: Assemble all chunks into a final media object

(def ^:private schema:assemble-file-media-object
  [:map {:title "assemble-file-media-object" :closed true}
   [:session-id ::sm/uuid]
   [:file-id    ::sm/uuid]
   [:is-local   ::sm/boolean]
   [:name       [:string {:max 250}]]
   [:mtype      :string]])

(sv/defmethod ::assemble-file-media-object
  "Consume the owned session before downloading chunks. After admission,
  even a failed attachment requires a new upload."
  {::doc/added "2.17"
   ::doc/changes [["2.19" "The optional :id param is rejected with a params-validation error; the server always generates the identifier"]]
   ::sm/params schema:assemble-file-media-object
   ::climit/id [[:process-image/by-profile ::rpc/profile-id]
                [:process-image/global]]}
  [{:keys [::db/pool] :as cfg}
   {:keys [::rpc/profile-id session-id file-id is-local name mtype] :as params}]
  (files/check-edition-permissions! pool profile-id file-id)

  (let [cfg     (db/own-transaction cfg)
        uploads (consume-upload-sessions cfg profile-id [session-id])
        content (assemble-upload-chunks cfg (get uploads session-id) (constantly nil))]
    (try
      (let [content (-> content
                        (check-assembled-size)
                        (assoc :filename (str "upload:" name) :mtype mtype)
                        (media.v/check-media-type)
                        (media.v/check-media-size))
            [mobj]  (create-file-media-object cfg (assoc params :content content))]
        (with-meta mobj
          {::audit/replace-props
           {:name name :file-id file-id :is-local is-local :mtype mtype}}))
      (finally
        (fs/delete (:path content))))))
