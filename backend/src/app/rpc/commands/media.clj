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
   [app.common.media :as cm]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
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

(declare create-file-media-object)

;; TEMPORARILY DISABLED (2026-10-19): the media-storage-bytes-per-team
;; quote check that used this lookup is disabled below. Kept active
;; because the audit props of the upload still report the team id.
(defn- audio-upload?
  "True when the uploaded `content` declares an audio type and the
  instance takes audio uploads (`:audio-uploads`)."
  [content]
  (and (contains? cf/flags :audio-uploads)
       (contains? cm/audio-types (:mtype content))))

(defn- check-content
  "Checks an uploaded `content` and returns it: an audio file (see
  `media.v/check-audio`) when `audio-upload?`, an image otherwise."
  [content]
  (if (audio-upload? content)
    (media.v/check-audio content)
    (-> content
        (media.v/check-media-type (cm/get-upload-image-types cf/flags))
        (media.v/check-media-size))))

(def ^:private sql:get-team-id-for-file
  "SELECT p.team_id
     FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
    WHERE f.id = ?")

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

  (let [content (check-content content)
        params  (assoc params :content content)
        team-id (:team-id (db/exec-one! pool [sql:get-team-id-for-file file-id]))]
    ;; TEMPORARILY DISABLED (2026-10-19): media-storage-bytes-per-team
    ;; quote performs a full SUM over storage_object per upload (3-12s in
    ;; prod on a 3.5TB DB, ~34 slow executions/hour). Disabled until we
    ;; land a cheaper approximation (cached counter / rewritten query).
    ;; TODO: re-enable with the new implementation.
    ;; (quotes/check! cfg {::quotes/id        ::quotes/media-storage-bytes-per-team
    ;;                     ::quotes/profile-id profile-id
    ;;                     ::quotes/team-id    team-id
    ;;                     ::quotes/incr       (:size content)})
    (db/run! cfg (fn [{:keys [::db/conn] :as cfg}]
                   ;; We get the minimal file for proper checking if
                   ;; file is not already deleted
                   (let [_      (files/get-minimal-file conn file-id)
                         mobj   (create-file-media-object cfg params)]

                     (db/update! conn :file
                                 {:modified-at (ct/now)
                                  :has-media-trimmed false}
                                 {:id file-id}
                                 {::db/return-keys false})

                     (with-meta mobj
                       {::audit/replace-props
                        {:name (:name params)
                         :file-id file-id
                         :team-id team-id
                         :is-local (:is-local params)
                         :size (:size content)
                         :mtype (:mtype content)}}))))))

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

;; NOTE: the following function executes without a transaction, this
;; means that if something fails in the middle of this function, it
;; will probably leave leaked/unreferenced objects in the database and
;; probably in the storage layer. For handle possible object leakage,
;; we create all media objects marked as touched, this ensures that if
;; something fails, all leaked (already created storage objects) will
;; be eventually marked as deleted by the touched-gc task.
;;
;; The touched-gc task, performs periodic analysis of all touched
;; storage objects and check references of it. This is the reason why
;; `reference` metadata exists: it indicates the name of the table
;; witch holds the reference to storage object (it some kind of
;; inverse, soft referential integrity).

(defn- process-main-image
  [info]
  (let [{:keys [path mtype]} (svg/sanitize-svg-upload info)
        hash  (sto/calculate-hash path)
        data  (-> (sto/content path)
                  (sto/wrap-with-hash hash))]
    {::sto/content data
     ::sto/deduplicate? true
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

(defn- process-audio
  "Returns an audio `content` as it is stored: as uploaded, with no
  thumbnail and no size, since browsers decode it."
  [content]
  (let [path (:path content)
        hash (sto/calculate-hash path)]
    {:width  0
     :height 0
     :mtype  (:mtype content)
     ::image {::sto/content (-> (sto/content path)
                                (sto/wrap-with-hash hash))
              ::sto/deduplicate? true
              ::sto/touched-at (ct/now)
              :content-type (:mtype content)
              :bucket "file-media-object"}}))

(defn- create-file-media-object
  [{:keys [::sto/storage ::db/conn] :as cfg}
   {:keys [id file-id is-local name content from-url? from-chunks?]}]

  (let [tpoint (ct/tpoint)
        id     (or id (uuid/next))
        origin (cond
                 from-url?
                 "url"
                 from-chunks?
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

    (let [result  (if (contains? cm/audio-canonical-types (:mtype content))
                    (process-audio content)
                    (process-image cfg content))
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

      (db/exec-one! conn [sql:create-file-media-object
                          id
                          file-id is-local name
                          (:id image)
                          (:id thumb)
                          (:width result)
                          (:height result)
                          (:mtype result)]))))

;; --- Create File Media Object (from URL)

(declare ^:private create-file-media-object-from-url)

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
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id file-id] :as params}]
  (files/check-edition-permissions! pool profile-id file-id)
  ;; We get the minimal file for proper checking if file is not
  ;; already deleted
  (let [_    (files/get-minimal-file cfg file-id)
        mobj (create-file-media-object-from-url cfg (assoc params :profile-id profile-id))]

    (db/update! pool :file
                {:modified-at (ct/now)
                 :has-media-trimmed false}
                {:id file-id}
                {::db/return-keys false})

    mobj))

(defn- create-file-media-object-from-url
  [cfg {:keys [url name] :as params}]
  (let [content (media/download-image cfg url)
        params  (-> params
                    (assoc :from-url? true)
                    (assoc :content content)
                    (assoc :name (d/nilv name "unknown")))]
    (db/run! cfg create-file-media-object params)))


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
  [{:keys [::db/conn] :as cfg} {:keys [id file-id is-local] :as params}]
  (let [mobj (db/get-by-id conn :file-media-object id)]
    (when-not mobj
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "source media object not found"))
    (files/check-read-permissions! conn (::rpc/profile-id params) (:file-id mobj))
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

(defn assemble-chunks
  "Validates that all expected chunks are present for `session-id` and
  concatenates them into a single temporary file.  Returns a map
  conforming to `media.v/schema:upload` with `:filename`, `:path` and
  `:size`.

  Raises a :validation/:missing-chunks error when the number of stored
  chunks does not match `:total-chunks` recorded in the session row.
  Raises :not-found when the session does not belong to `profile-id` or
  was already consumed. Locks the session row until the caller's transaction
  ends and marks it as consumed (`deleted_at`); the chunk mappings stay
  until the objects-gc task purges them (touching the chunk objects so
  storage GC reclaims them), and the session row is purged afterwards.
  The optional `on-assembled` callback receives the temporary path before
  the session update, so a transaction owner can clean it if commit fails."
  ([cfg profile-id session-id]
   (assemble-chunks cfg profile-id session-id (constantly nil)))
  ([cfg profile-id session-id on-chunk]
   (assemble-chunks cfg profile-id session-id on-chunk (constantly nil)))
  ([{:keys [::db/conn] :as cfg} profile-id session-id on-chunk on-assembled]
   (let [chunks  (validate-upload-session cfg profile-id session-id)
         storage (sto/resolve cfg ::db/reuse-conn true)
         path    (concat-chunks storage chunks on-chunk)
         size    (reduce #(+ %1 (:size %2)) 0 chunks)]
     (try
       (on-assembled path)
       ;; The mappings stay until objects-gc touches and removes them.
       (db/update! conn :upload-session
                   {:deleted-at (ct/now)}
                   {:id session-id}
                   {::db/return-keys false})
       {:filename "upload"
        :path     path
        :size     size}
       (catch Throwable cause
         (fs/delete path)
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
  {::doc/added "2.17"
   ::doc/changes [["2.19" "The optional :id param is rejected with a params-validation error; the server always generates the identifier"]]
   ::sm/params schema:assemble-file-media-object
   ::climit/id [[:process-image/by-profile ::rpc/profile-id]
                [:process-image/global]]}
  [{:keys [::db/pool] :as cfg}
   {:keys [::rpc/profile-id session-id file-id is-local name mtype] :as params}]
  (files/check-edition-permissions! pool profile-id file-id)

  (db/tx-run! cfg
              (fn [{:keys [::db/conn] :as cfg}]
                (let [content (assemble-chunks cfg profile-id session-id)
                      content (-> content
                                  (assoc :filename (str "upload:" name))
                                  (assoc :mtype mtype)
                                  (check-content))
                      mobj    (create-file-media-object cfg (assoc params
                                                                   :from-chunks? true
                                                                   :content content))]

                  (db/update! conn :file
                              {:modified-at      (ct/now)
                               :has-media-trimmed false}
                              {:id file-id}
                              {::db/return-keys false})

                  (with-meta mobj
                    {::audit/replace-props
                     {:name      name
                      :file-id   file-id
                      :is-local  is-local
                      :mtype     mtype}})))))
