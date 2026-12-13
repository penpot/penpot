;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.files-thumbnails
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.helpers :as cfh]
   [app.common.files.tokens :as cfo]
   [app.common.geom.shapes :as gsh]
   [app.common.schema :as sm]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape-tree :as ctt]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as-alias sql]
   [app.features.fdata :as fdata]
   [app.loggers.audit :as-alias audit]
   [app.loggers.webhooks :as-alias webhooks]
   [app.media.svg :as svg]
   [app.media.validation :as media.v]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as-alias climit]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.teams :as teams]
   [app.rpc.cond :as-alias cond]
   [app.rpc.doc :as-alias doc]
   [app.rpc.retry :as rtry]
   [app.storage :as sto]
   [app.util.pointer-map :as pmap]
   [app.util.services :as sv]
   [cuerdas.core :as str]))

;; --- FEATURES

(def long-cache-duration
  (ct/duration {:days 7}))

;; --- COMMAND QUERY: get-file-object-thumbnails

(defn- get-object-thumbnails-by-tag
  [conn file-id tag]
  (let [sql (str/concat
             "select object_id, media_id, tag "
             "  from file_tagged_object_thumbnail"
             " where file_id=? and tag=? and deleted_at is null")
        res (db/exec! conn [sql file-id tag])]
    (->> res
         (d/index-by :object-id :media-id)
         (d/without-nils))))

(defn- get-object-thumbnails
  ([conn file-id]
   (let [sql (str/concat
              "select object_id, media_id, tag "
              "  from file_tagged_object_thumbnail"
              " where file_id=? and deleted_at is null")
         res (db/exec! conn [sql file-id])]
     (->> res
          (d/index-by :object-id :media-id)
          (d/without-nils))))

  ([conn file-id object-ids]
   (let [sql (str/concat
              "select object_id, media_id, tag "
              "  from file_tagged_object_thumbnail"
              " where file_id=? and object_id = ANY(?) and deleted_at is null")
         ids (db/create-array conn "text" (seq object-ids))
         res (db/exec! conn [sql file-id ids])]

     (->> res
          (d/index-by :object-id :media-id)
          (d/without-nils)))))

(sv/defmethod ::get-file-object-thumbnails
  "Retrieve a file object thumbnails."
  {::doc/added "1.17"
   ::doc/module :files
   ::sm/params [:map {:title "get-file-object-thumbnails"}
                [:file-id ::sm/uuid]
                [:tag {:optional true} [:string {:max 50}]]]
   ::sm/result [:map-of [:string {:max 250}] [:string {:max 250}]]}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id file-id tag] :as params}]
  (dm/with-open [conn (db/open pool)]
    (files/check-read-permissions! cfg profile-id file-id)
    (if tag
      (get-object-thumbnails-by-tag conn file-id tag)
      (get-object-thumbnails conn file-id))))

;; --- COMMAND QUERY: get-file-data-for-thumbnail

(defn- get-thumbnail-frame-candidates
  "Only decode the objects whose encoded form can carry the flag."
  [objects]
  (if (omap/objects-map? objects)
    (keep (fn [[id encoded]]
            (when (str/includes? encoded "use-for-thumbnail")
              (get objects id)))
          (omap/get-data objects))
    (vals objects)))

(defn- get-thumbnail-frame
  "Find the frame marked to be used as thumbnail, loading pages lazily.
  Returns a [frame page-id] pair instead of stamping the page-id onto
  the frame itself."
  [data]
  (d/seek some?
          (for [page (-> data :pages-index vals)
                :let [page  (cond-> page (pmap/pointer-map? page) deref)
                      frame (d/seek #(and (cfh/frame-shape? %)
                                          (or (:use-for-thumbnail %)
                                              (:use-for-thumbnail? %))) ; NOTE: backward comp (remove on v1.21)
                                    (get-thumbnail-frame-candidates (:objects page)))]
                :when frame]
            [frame (:id page)])))

(defn get-file-data-for-thumbnail
  [{:keys [::db/conn] :as cfg} {:keys [data id] :as file} strip-frames-with-thumbnails]
  (letfn [;; function responsible to filter objects data structure of
          ;; all unneeded shapes if a concrete frame is provided. If no
          ;; frame, all objects are returned as a plain map.
          (filter-objects [objects frame-id]
            (if (some? frame-id)
              (d/index-by :id (cfh/get-children-with-self objects frame-id))
              (into {} objects)))

          ;; With the tokens of another file, a change of them doesn't
          ;; clear the thumbnails of this one: the frames that apply
          ;; tokens are rendered from their shapes, set to the current
          ;; values by the reader
          (stale-thumbnail? [objects frame-id]
            (and (bfc/token-values? file)
                 (not (cfo/effective-tokens-source? data id))
                 (some (comp seq :applied-tokens)
                       (cfh/get-children-with-self objects frame-id))))

          ;; function responsible of assoc available thumbnails
          ;; to frames and remove all children shapes from objects if
          ;; thumbnails is available
          (assoc-thumbnails [objects page-id thumbnails]
            (loop [objects objects
                   frames  (filter cfh/frame-shape? (vals objects))]

              (if-let [frame  (-> frames first)]
                (let [frame-id  (:id frame)
                      object-id (thc/fmt-object-id (:id file) page-id frame-id "frame")

                      frame     (if-let [media-id (and (not (stale-thumbnail? objects frame-id))
                                                       (get thumbnails object-id))]
                                  (-> frame
                                      (assoc :thumbnail-id media-id)
                                      (assoc :shapes []))
                                  (dissoc frame :thumbnail))

                      children-ids
                      (cfh/get-children-ids objects frame-id)

                      bounds
                      (when (:show-content frame)
                        (gsh/shapes->rect (cons frame (map (d/getf objects) children-ids))))

                      frame
                      (cond-> frame
                        (some? bounds)
                        (assoc :children-bounds bounds))]

                  (if (:thumbnail frame)
                    (recur (-> objects
                               (assoc frame-id frame)
                               (d/without-keys children-ids))
                           (rest frames))
                    (recur (assoc objects frame-id frame)
                           (rest frames))))

                objects)))]

    (fdata/with-pointers cfg
      (let [[frame page-id] (get-thumbnail-frame data)
            frame-id  (:id frame)
            page-id   (or page-id
                          (-> data :pages first))

            page      (dm/get-in data [:pages-index page-id])
            page      (cond-> page (pmap/pointer-map? page) deref)
            frame-ids (if (some? frame) (list frame-id) (map :id (ctt/get-frames (:objects page))))

            obj-ids   (map #(thc/fmt-object-id (:id file) page-id % "frame") frame-ids)
            thumbs    (get-object-thumbnails conn id obj-ids)]

        ;; The tokens of the page, so the thumbnail sets the shapes that
        ;; are out of date
        (cond-> (bfc/assoc-page-tokens cfg file (update page :objects filter-objects frame-id))
          ;; If we have frame, we need to specify it on the page level
          (some? frame-id)
          (assoc :thumbnail-frame-id frame-id)

          ;; Assoc the available thumbnails and prune not visible shapes
          ;; for avoid transfer unnecessary data.
          strip-frames-with-thumbnails
          (update :objects assoc-thumbnails page-id thumbs))))))

(def ^:private
  schema:get-file-data-for-thumbnail
  [:map {:title "get-file-data-for-thumbnail"}
   [:file-id ::sm/uuid]])

(def ^:private
  schema:partial-file
  [:map {:title "PartialFile"}
   [:id ::sm/uuid]
   [:revn {:min 0} ::sm/int]
   [:page [:map-of :keyword ::sm/any]]
   [:strip-frames-with-thumbnails {:optional true} ::sm/boolean]])

(sv/defmethod ::get-file-data-for-thumbnail
  "Retrieves the data for generate the thumbnail of the file. Used
  mainly for render thumbnails on dashboard."
  {::doc/added "1.17"
   ::doc/module :files
   ::sm/params schema:get-file-data-for-thumbnail
   ::sm/result schema:partial-file}
  [cfg {:keys [::rpc/profile-id file-id strip-frames-with-thumbnails] :as params}]
  (db/run! cfg (fn [cfg]
                 (files/check-read-permissions! cfg profile-id file-id)
                 (let [team (teams/get-team cfg
                                            :profile-id profile-id
                                            :file-id file-id)
                       file (bfc/get-file cfg file-id
                                          :include-deleted? true
                                          :read-only? true)
                       strip-frames-with-thumbnails
                       (or (nil? strip-frames-with-thumbnails) ;; if not present, default to true
                           (true? strip-frames-with-thumbnails))]

                   (-> (cfeat/get-team-enabled-features cf/flags team)
                       (cfeat/check-file-features! (:features file)))

                   {:file-id file-id
                    :revn (:revn file)
                    :page (get-file-data-for-thumbnail cfg file strip-frames-with-thumbnails)}))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; MUTATION COMMANDS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def sql:get-file-object-thumbnail
  "SELECT * FROM file_tagged_object_thumbnail
    WHERE file_id = ? AND object_id = ? AND tag = ?
      FOR UPDATE")

(def sql:create-file-object-thumbnail
  "INSERT INTO file_tagged_object_thumbnail (file_id, object_id, tag, media_id)
   VALUES (?, ?, ?, ?)
       ON CONFLICT (file_id, object_id, tag)
       DO UPDATE SET updated_at=?, media_id=?, deleted_at=?
   RETURNING *")

(defn- persist-thumbnail!
  [storage media created-at]
  (let [{:keys [path mtype]} (svg/sanitize-svg-upload media)
        hash  (sto/calculate-hash path)
        data  (-> (sto/content path)
                  (sto/wrap-with-hash hash))]

    (sto/put-object! storage
                     {::sto/content data
                      ::sto/deduplicate? true
                      ::sto/touched-at created-at
                      :content-type mtype
                      :bucket "file-object-thumbnail"})))

(defn- create-file-object-thumbnail!
  [{:keys [::sto/storage] :as cfg} file object-id media tag]
  (let [file-id   (:id file)
        timestamp (ct/now)
        media     (persist-thumbnail! storage media timestamp)
        [th1 th2] (db/tx-run! cfg (fn [{:keys [::db/conn]}]
                                    (let [th1 (db/exec-one! conn [sql:get-file-object-thumbnail file-id object-id tag])
                                          th2 (db/exec-one! conn [sql:create-file-object-thumbnail
                                                                  file-id object-id tag
                                                                  (:id media)
                                                                  timestamp
                                                                  (:id media)
                                                                  (:deleted-at file)])]
                                      [th1 th2])))]

    (when (and (some? th1)
               (not= (:media-id th1)
                     (:media-id th2)))
      (sto/touch-object! storage (:media-id th1)))

    th2))

(def ^:private
  schema:create-file-object-thumbnail
  ;; The export reads the object id as `file/page/frame/tag`, so a row whose id
  ;; is anything else is stored and then skipped in silence: the id must have
  ;; that shape, carry this file as the first segment and a usable tag. The tag
  ;; also ends up as one segment of the thumbnail key
  ;; (`tag/page-id/frame-id`) of the package, so it cannot carry the separator.
  [:and
   [:map {:title "create-file-object-thumbnail"}
    [:file-id ::sm/uuid]
    [:object-id [:and
                 [:string {:max 250}]
                 [:fn {:error/message "the object id is not file/page/frame/tag"}
                  (fn [object-id]
                    (some? (thc/parse-object-id-strict object-id)))]]]
    [:media media.v/schema:upload]
    [:tag {:optional true}
     [:and [:string {:max 50 :min 1}]
      [:re #"^[^/]+$"]]]]
   [:fn {:error/message "the tag must match the last segment of the object id"}
    (fn [{:keys [object-id tag]}]
      (= (or tag "frame") (:tag (thc/parse-object-id-strict object-id))))]
   [:fn {:error/message "the object id must belong to the file"}
    (fn [{:keys [file-id object-id]}]
      (= file-id (:file-id (thc/parse-object-id-strict object-id))))]])

(sv/defmethod ::create-file-object-thumbnail
  {::doc/added "1.19"
   ::doc/module :files
   ::climit/id [[:file-thumbnail-ops/by-profile ::rpc/profile-id]
                [:file-thumbnail-ops/global]]
   ::rtry/enabled true
   ::rtry/when rtry/conflict-exception?
   ::audit/skip true
   ::sm/params schema:create-file-object-thumbnail
   ::rpc/multipart-only-params [:media]}

  [cfg {:keys [::rpc/profile-id file-id object-id media tag]}]
  (media.v/check-upload-path media)
  (media.v/check-media-type media)
  (media.v/check-media-size media)

  (db/run! cfg files/check-edition-permissions! profile-id file-id)
  (when-let [file (files/get-minimal-file cfg file-id {::db/check-deleted false})]
    (create-file-object-thumbnail! cfg file object-id media (or tag "frame"))))

;; --- MUTATION COMMAND: create-file-object-thumbnails

(def ^:private max-batch-size 25)

(def ^:private validation-error-codes
  #{:params-validation
    :media-type-not-allowed
    :media-type-mismatch
    :media-max-file-size-reached
    :font-max-file-size-reached
    :invalid-svg-file})

(def ^:private
  schema:create-file-object-thumbnails
  [:map {:title "create-file-object-thumbnails"}
   [:file-id ::sm/uuid]
   [:object-ids [:or [:string {:max 250}]
                 [:vector {:max max-batch-size} [:string {:max 250}]]]]
   [:tags {:optional true}
    [:or [:string {:max 50}]
     [:vector {:max max-batch-size} [:string {:max 50}]]]]
   [:media [:or media.v/schema:upload
            [:vector {:max max-batch-size} media.v/schema:upload]]]])

(def sql:get-file-object-thumbnails
  "SELECT object_id, tag, media_id
     FROM file_tagged_object_thumbnail
    WHERE file_id = ?
      AND (tag, object_id) IN (SELECT u.tag, u.object_id
                                 FROM unnest(?::text[], ?::text[]) AS u(tag, object_id))
    ORDER BY tag, object_id
      FOR UPDATE")

(def sql:create-file-object-thumbnails
  "INSERT INTO file_tagged_object_thumbnail (file_id, object_id, tag, media_id)
   SELECT ?, u.object_id, u.tag, u.media_id
     FROM unnest(?::text[], ?::text[], ?::uuid[]) AS u(object_id, tag, media_id)
    ORDER BY u.tag, u.object_id
   ON CONFLICT (file_id, tag, object_id)
   DO UPDATE SET updated_at = ?, media_id = EXCLUDED.media_id, deleted_at = ?
   RETURNING *")

(defn- as-vector
  [value]
  (cond
    (nil? value) []
    (vector? value) value
    :else [value]))

(defn- validation-error?
  [cause]
  (and (instance? clojure.lang.ExceptionInfo cause)
       (contains? validation-error-codes (:code (ex-data cause)))))

(defn- normalize-batch
  [{:keys [object-ids tags media] :as params}]
  (let [medias     (as-vector media)
        object-ids (as-vector object-ids)
        tags       (if (seq tags)
                     (as-vector tags)
                     (vec (repeat (count medias) "frame")))
        items      (mapv (fn [object-id tag media]
                           {:object-id object-id :tag tag :media media})
                         object-ids tags medias)
        keys       (map (juxt :tag :object-id) items)]
    (when (or (zero? (count medias))
              (> (count medias) max-batch-size)
              (not= (count object-ids) (count medias))
              (not= (count tags) (count medias))
              (not= (count items) (count medias))
              (not= (count items) (count (distinct keys))))
      (ex/raise :type :validation
                :code :params-validation
                :hint "invalid thumbnail batch"))
    (assoc params :items items)))

(defn- prepare-thumbnail
  [storage timestamp {:keys [object-id tag media]}]
  (try
    (media.v/check-upload-path media)
    (media.v/check-media-type media)
    (media.v/check-media-size media)
    (when-let [id (:id (persist-thumbnail! storage media timestamp))]
      {:object-id object-id :tag tag :media-id id})
    (catch clojure.lang.ExceptionInfo cause
      (when-not (validation-error? cause)
        (throw cause))
      nil)))

(defn- create-file-object-thumbnails!
  [{:keys [::sto/storage] :as cfg} file items]
  (let [timestamp (ct/now)
        ;; Sort so both statements acquire row locks in the same
        ;; `(tag, object_id)` order as the read above and each other.
        prepared  (->> items
                       (keep #(prepare-thumbnail storage timestamp %))
                       (sort-by (juxt :tag :object-id))
                       vec)]
    (if (empty? prepared)
      []
      (let [[old-rows rows]
            (db/tx-run! cfg
                        (fn [{:keys [::db/conn]}]
                          (let [tags      (db/create-array conn "text" (mapv :tag prepared))
                                object-ids (db/create-array conn "text" (mapv :object-id prepared))
                                media-ids  (db/create-array conn "uuid" (mapv :media-id prepared))]
                            [(db/exec! conn [sql:get-file-object-thumbnails (:id file) tags object-ids])
                             (db/exec! conn [sql:create-file-object-thumbnails
                                             (:id file) object-ids tags media-ids
                                             timestamp (:deleted-at file)])])))
            old-media (into {} (map (juxt (juxt :tag :object-id) :media-id) old-rows))
            new-media (into {} (map (juxt (juxt :tag :object-id) :media-id) rows))
            replaced  (->> old-media
                           (filter (fn [[key media-id]]
                                     (and (contains? new-media key)
                                          (not= media-id (get new-media key)))))
                           (map second)
                           (distinct)
                           (sort))]
        (doseq [media-id replaced]
          (sto/touch-object! storage media-id))
        rows))))

(sv/defmethod ::create-file-object-thumbnails
  {::doc/added "1.20"
   ::doc/module :files
   ::climit/id [[:file-thumbnail-ops/by-profile ::rpc/profile-id]
                [:file-thumbnail-ops/global]]
   ::rtry/enabled true
   ::rtry/when rtry/conflict-exception?
   ::audit/skip true
   ::sm/params schema:create-file-object-thumbnails
   ::rpc/multipart-only-params [:media]}

  [cfg {:keys [::rpc/profile-id] :as params}]
  (let [{:keys [file-id items]} (normalize-batch params)]
    (db/run! cfg files/check-edition-permissions! profile-id file-id)
    (when-let [file (files/get-minimal-file cfg file-id {::db/check-deleted false})]
      (create-file-object-thumbnails! cfg file items))))

;; --- MUTATION COMMAND: delete-file-object-thumbnail

(defn- delete-file-object-thumbnail!
  [{:keys [::db/conn] :as cfg} file-id object-id]
  (when-let [{:keys [media-id tag]} (db/get* conn :file-tagged-object-thumbnail
                                             {:file-id file-id
                                              :object-id object-id}
                                             {::sql/for-update true})]
    (let [storage (sto/resolve cfg ::db/reuse-conn true)]
      (sto/touch-object! storage media-id)
      (db/update! conn :file-tagged-object-thumbnail
                  {:deleted-at (ct/now)}
                  {:file-id file-id
                   :object-id object-id
                   :tag tag}))))

(defn- delete-file-object-thumbnails!
  "Soft-deletes multiple object thumbnails in a single UPDATE statement
   with RETURNING, then touches all returned media objects."
  [{:keys [::db/conn] :as cfg} object-ids]
  (let [storage (sto/resolve cfg ::db/reuse-conn true)
        ids     (db/create-array conn "text" (seq object-ids))
        sql      (str/concat
                  "UPDATE file_tagged_object_thumbnail"
                  " SET deleted_at = now()"
                  " WHERE object_id = ANY(?)"
                  "   AND deleted_at IS NULL"
                  " RETURNING media_id")
        rows    (db/exec! conn [sql ids])]
    (doseq [{:keys [media-id]} rows]
      (sto/touch-object! storage media-id))))

(def ^:private schema:delete-file-object-thumbnail
  [:map {:title "delete-file-object-thumbnail"}
   [:file-id ::sm/uuid]
   [:object-id [:string {:max 250}]]])

(def ^:private schema:delete-file-object-thumbnails
  [:map {:title "delete-file-object-thumbnails"}
   [:object-ids [:vector {:max 200} [:string {:max 250}]]]])

(sv/defmethod ::delete-file-object-thumbnail
  {::doc/added "1.19"
   ::doc/module :files
   ::sm/params schema:delete-file-object-thumbnail
   ::audit/skip true}
  [cfg {:keys [::rpc/profile-id file-id object-id]}]
  (files/check-edition-permissions! cfg profile-id file-id)
  (db/tx-run! cfg (fn [cfg]
                    (delete-file-object-thumbnail! cfg file-id object-id)
                    nil)))

(sv/defmethod ::delete-file-object-thumbnails
  {::doc/added "1.19"
   ::doc/module :files
   ::climit/id [[:file-thumbnail-ops/by-profile ::rpc/profile-id]
                [:file-thumbnail-ops/global]]
   ::sm/params schema:delete-file-object-thumbnails
   ::audit/skip true}
  [cfg {:keys [::rpc/profile-id object-ids]}]
  (when (seq object-ids)
    ;; Extract unique file-ids from object-ids for permission checks
    (let [file-ids (->> object-ids
                        (map thc/get-file-id)
                        (into #{}))]
      ;; Check permissions for each unique file using a single connection
      (db/run! cfg (fn [{:keys [::db/conn]}]
                     (doseq [file-id file-ids]
                       (files/check-edition-permissions! conn profile-id file-id))))
      ;; Delete all matching thumbnails in one transaction
      (db/tx-run! cfg delete-file-object-thumbnails! object-ids))))

;; --- MUTATION COMMAND: create-file-thumbnail

(def ^:private
  schema:create-file-thumbnail
  [:map {:title "create-file-thumbnail"}
   [:file-id ::sm/uuid]
   [:revn ::sm/int]
   [:media media.v/schema:upload]])

(sv/defmethod ::create-file-thumbnail
  "Creates or updates the file thumbnail. Mainly used for paint the
  grid thumbnails."
  {::doc/added "1.19"
   ::doc/module :files
   ::audit/skip true
   ::climit/id [[:file-thumbnail-ops/by-profile ::rpc/profile-id]
                [:file-thumbnail-ops/global]]
   ::rtry/enabled true
   ::rtry/when rtry/conflict-exception?
   ::sm/params schema:create-file-thumbnail
   ::rpc/multipart-only-params [:media]}

  [cfg {:keys [::rpc/profile-id file-id] :as params}]
  (media.v/check-upload-path (:media params))
  (media.v/check-media-type (:media params))
  (media.v/check-media-size (:media params))

  (db/run! cfg files/check-edition-permissions! profile-id file-id)

  (when-not (db/read-only? (::db/pool cfg))
    (let [storage (::sto/storage cfg)
          file    (bfc/get-file cfg file-id :include-deleted? true :load-data? false)
          props   (db/tjson (or (:props params) {}))
          {:keys [path mtype]} (svg/sanitize-svg-upload (:media params))
          hash    (sto/calculate-hash path)
          data    (-> (sto/content path)
                      (sto/wrap-with-hash hash))
          tnow    (ct/now)

          media   (sto/put-object! storage
                                   {::sto/content data
                                    ::sto/deduplicate? true
                                    ::sto/touched-at tnow
                                    :content-type mtype
                                    :bucket "file-thumbnail"})

          revn    (:revn params)

          result  (db/tx-run! cfg
                              (fn [{:keys [::db/conn]}]
                                (let [thumb (db/get* conn :file-thumbnail
                                                     {:file-id file-id :revn revn}
                                                     {::db/remove-deleted false
                                                      ::sql/for-update true})]
                                  (if (some? thumb)
                                    (do
                                      (when (not= (:id media) (:media-id thumb))
                                        (sto/touch-object! storage (:media-id thumb)))
                                      (db/update! conn :file-thumbnail
                                                  {:media-id (:id media)
                                                   :deleted-at (:deleted-at file)
                                                   :updated-at tnow
                                                   :props props}
                                                  {:file-id file-id :revn revn}))
                                    (db/insert! conn :file-thumbnail
                                                {:file-id file-id
                                                 :revn revn
                                                 :created-at tnow
                                                 :updated-at tnow
                                                 :deleted-at (:deleted-at file)
                                                 :props props
                                                 :media-id (:id media)}))
                                  media)))]

      (when result
        {:uri (files/resolve-public-uri (:id result))
         :id (:id result)}))))
