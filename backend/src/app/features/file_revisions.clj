;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.features.file-revisions
  (:require
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as cpc]
   [app.common.files.migrations :as fmg]
   [app.common.files.revision-replay :as replay]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.file.revision :as revision]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.util.blob :as blob]))

(defn compatible-context?
  "The opening may precede a migration, but must not require a newer reader."
  [{:keys [version features migrations]}]
  (and (= fmg/version version)
       (set? features) (every? cfeat/supported-features features)
       (set? migrations)
       (every? replay/known-migration-record? migrations)))

(defn- resolved-projection
  [{:keys [commits]}]
  (into [] (comp (mapcat :redo-changes) (remove #(= :validate-shapes (:type %)))) commits))

(defn- revision-metadata
  [{:keys [redo-changes catch-up-vern replay-vern version origin session-id profile-id
           repaired library-change] :as row}]
  (cond
    (some? replay-vern)
    (do
      ;; A filtered library projection is never the canonical file effect.
      (when-not (and (sm/valid-safe-int? replay-vern)
                     (= fmg/version version)
                     (nil? catch-up-vern)
                     (if (= :system origin)
                       (and (nil? session-id) (nil? profile-id))
                       (and (nil? origin) (uuid? session-id) (uuid? profile-id)))
                     (not (contains? row :replacement))
                     (= redo-changes (resolved-projection row))
                     (replay/valid-resolved-projection? redo-changes))
        (ex/raise :type :internal :code :invalid-revision
                  :hint "replay proof requires the full resolved revision"))
      (cond-> {:replay-vern replay-vern}
        origin (assoc :origin "system")
        repaired (assoc :repaired true)
        library-change (assoc :library-change true)))

    (nil? redo-changes) {:requires-reload true}
    (some? catch-up-vern) {:catch-up-vern catch-up-vern}))

(defn insert-revision
  "Write both halves of a retained revision in the caller's transaction,
  under its file lock. Return the canonical bytes and metadata for an
  optional save proof, without reading back the payload. An adopting edit
  may also reference the base snapshot of its result."
  [{:keys [::db/conn] :as cfg}
   {:keys [id session-id profile-id created-at file-id revn vern version features migrations
           base-source-change-id redo-changes] :as row}]
  (let [payload  (select-keys row [:commits :source-commits :replacement])
        metadata (revision-metadata row)]
    (when-not (and (revision/valid-payload? payload)
                   (or (nil? redo-changes)
                       (and (vector? redo-changes)
                            (= redo-changes
                               (if (:replay-vern row)
                                 (resolved-projection payload)
                                 (into [] (mapcat :redo-changes) (:commits payload)))))))
      (ex/raise :type :internal :code :invalid-revision-payload
                :hint "Invalid file revision payload"))
    (let [bytes (blob/encode payload)]
      (db/insert! conn :file-change
                  (cond-> {:id id
                           :kind fchanges/revision-kind
                           :session-id session-id
                           :profile-id profile-id
                           :created-at created-at
                           :updated-at created-at
                           :file-id file-id
                           :branch-id uuid/zero
                           :revn revn
                           :vern vern
                           :version version
                           :base-source-change-id base-source-change-id
                           ;; Keep the flat projection for history inspection, not for replay.
                           :changes (some-> redo-changes blob/encode)}
                    base-source-change-id
                    (assoc :features (into-array features)
                           :migrations (into-array migrations)))
                  {::db/return-keys false})
      (fdata/upsert! cfg (cond-> {:id id
                                  :file-id file-id
                                  :type "revision"
                                  :created-at created-at
                                  :storage-object-id nil
                                  :data bytes}
                           metadata (assoc :metadata metadata)))
      {:bytes bytes :metadata metadata})))

(def ^:private revision-metadata-keys
  #{:origin :catch-up-vern :replay-vern :repaired :library-change})

(defn readable-revision?
  "Check predecessor identity and context metadata, not replay safety."
  [vern {row-vern :vern :keys [session-id profile-id version metadata]}]
  (and (or (nil? metadata) (map? metadata))
       (or (nil? row-vern) (= vern row-vern))
       (let [{:keys [origin catch-up-vern replay-vern repaired library-change]} metadata]
         (and (or (= fmg/version version) (and (nil? version) (nil? metadata)))
              (every? revision-metadata-keys (keys metadata))
              (if (contains? metadata :replay-vern)
                (and (= vern replay-vern)
                     (not (contains? metadata :catch-up-vern))
                     (or (not (contains? metadata :repaired)) (boolean? repaired))
                     (or (not (contains? metadata :library-change)) (boolean? library-change))
                     (if (contains? metadata :origin)
                       (and (= "system" origin) (nil? session-id) (nil? profile-id))
                       (and (uuid? session-id) (uuid? profile-id))))
                (and (uuid? session-id)
                     (or (not (contains? metadata :catch-up-vern)) (= vern catch-up-vern))
                     (not-any? #(contains? metadata %) [:origin :replay-vern :repaired :library-change])))))))

(defn replay-certified?
  [vern {:keys [metadata] :as row}]
  (and (readable-revision? vern row)
       (= vern (if (contains? metadata :replay-vern) (:replay-vern metadata) (:catch-up-vern metadata)))))

(defn includes-shape-validation?
  [changes]
  (some #(= :validate-shapes (:type %)) changes))

(defn- public-projection
  "Select the entire certified effect. An explicit effect always supersedes
  the commits, even if that effect cannot be published."
  [metadata {:keys [commits] :as payload}]
  (when (and (revision/valid-payload? payload) (seq commits))
    (if (contains? metadata :replay-vern)
      (let [changes (resolved-projection payload)]
        (when (replay/valid-resolved-projection? changes)
          changes))
      (let [changes (into [] (mapcat :redo-changes) commits)]
        (when (and (seq changes)
                   (not-any? cpc/resolved-change? changes)
                   (not-any? #(some (fn [op] (= :patch-applied-tokens (:type op)))
                                    (when (= :mod-obj (:type %)) (:operations %))) changes)
                   (not (includes-shape-validation? changes)))
          changes)))))

(defn decode-public-projection
  "Budget the entire canonical payload, not just its public projection.
  The caller must check the persisted replay certificate before decoding.
  An invalid effect returns nil and a size refusal returns :over-budget."
  [metadata ^bytes bytes decoded-limit]
  (try
    (let [{:keys [data uncompressed-size]} (blob/decode-bounded bytes decoded-limit)]
      (when-let [changes (public-projection metadata data)]
        {:changes changes :uncompressed-size uncompressed-size}))
    (catch Exception cause
      (cond
        (ex/instance? InterruptedException cause) (throw cause)
        (= :blob-too-large (:code (ex-data cause))) :over-budget))))

(defn- build-transition
  [before after result tag changes]
  (let [revn (inc (:revn before))
        file (merge (dissoc after :version :features :migrations)
                    (select-keys result [:data :version :features :migrations]))]
    {:file (assoc file :revn revn)
     :row {:id (uuid/next)
           :file-id (:id before)
           :revn revn
           :vern (:vern before)
           :version (:version file)
           :created-at (ct/now)
           :commits [{:id (uuid/next) :base-revn (:revn before)
                      :undo-group nil :tags [tag] :redo-changes changes}]}}))

(defn- compatible-projection?
  [before after changes]
  (and (= (:id before) (:id after) (get-in before [:data :id]) (get-in after [:data :id]))
       (= (:vern before) (:vern after))
       (compatible-context? before)
       (compatible-context? after)
       (replay/valid-resolved-projection? changes)
       (not (fmg/need-migration? after))))

(defn- certified-projection
  [before after changes]
  (when (and (compatible-projection? before after changes)
             (replay/projection-matches? before after changes))
    {:replay-vern (:vern before)
     :redo-changes changes}))

(defn- derive-effect
  [before after]
  (try
    (replay/derive-resolved before after)
    (catch clojure.lang.ExceptionInfo cause
      ;; Keep the same vocabulary for exact history when legacy links
      ;; prevent the current editor from replaying the entire effect.
      (if (#{[:validation :invalid-revision]
             [:validation :missing-revision-target]
             [:assertion :data-validation]}
           ((juxt :type :code) (ex-data cause)))
        (replay/derive-changes before after)
        (throw cause)))))

(defn resolve-edit
  "Describe and check an unnumbered edit on its changed materialized positions.
  Apply only generated patches to check the effect, never the submitted edit.
  Soft validation may admit damaged links into exact storage history, but
  cannot certify them for delivery. Return nil only for an unchanged result."
  [before after & {:keys [allow-uncertified-links]}]
  (when-not (and (= (:id before) (:id after))
                 (= (:vern before) (:vern after))
                 (= (:revn before) (:revn after)))
    (ex/raise :type :internal :code :invalid-revision :hint "edit base does not match its result"))
  (let [changes      (replay/describe-effect before after)
        needs-proof? (and (seq changes) (compatible-context? before) (compatible-context? after))
        supported?   (and needs-proof? (compatible-projection? before after changes))]
    (cond
      (and supported? (replay/projection-matches? before after changes))
      {:redo-changes changes :replay-vern (:vern before)}

      (and (or (not needs-proof?)
               (and supported? allow-uncertified-links
                    (not (replay/valid-effect-links? before after changes))))
           (replay/stored-effect-matches? before after changes))
      (when (seq changes)
        {:redo-changes changes})

      :else
      (ex/raise :type :internal :code :invalid-revision :hint "cannot represent the exact edit effect"))))

(defn prepare-transition
  "Prepare one autonomous step without writing or publishing. Supply the
  locked materialized base and effective target, including migration order.
  An incompatible context keeps its history but requires a full read."
  [before after tag & {:keys [library-change emitted-content]}]
  (when-not (and (uuid? (:id before)) (= (:id before) (:id after))
                 (sm/valid-safe-int? (:vern before)) (= (:vern before) (:vern after))
                 (nat-int? (:revn before)) (= (:revn before) (:revn after))
                 (empty? (fdata/get-used-pointer-ids (:data before)))
                 (empty? (fdata/get-used-pointer-ids (:data after))))
    (ex/raise :type :internal :code :invalid-revision
              :hint "expected materialized files from the same base revision and epoch"))
  (let [{changes :redo-changes result :file}
        (if (some? emitted-content)
          (replay/complete-migration before after emitted-content)
          (let [changes (derive-effect before after)]
            {:redo-changes changes :file (replay/apply-changes before changes)}))]
    (when (seq changes)
      (let [step (build-transition before after result tag changes)]
        (if-let [proof (certified-projection before after changes)]
          (update step :row merge (cond-> (assoc proof :origin :system)
                                    (= tag :derived/repair) (assoc :repaired true)
                                    library-change (assoc :library-change true)))
          step)))))

(defn transition
  "Keep the materialized base until the writer can verify the actual
  migration order."
  [before after tag & {:keys [emitted-content]}]
  (when-let [step (prepare-transition before after tag :emitted-content emitted-content)]
    (assoc step :before before :tag tag :emitted-content emitted-content)))

(defn migration-transition
  "Prepare a migration only from the runner's emitted content. An empty
  vector allows a context-only transition; absent evidence is an error."
  [before after emitted-content]
  (when-not (vector? emitted-content)
    (ex/raise :type :internal :code :invalid-revision :hint "missing emitted migration changes"))
  (transition before after :derived/migration :emitted-content emitted-content))

(defn effective-row
  "Use the registration order read back under the same lock. For emitted
  content rebuild only its context; never rerun the migration."
  [{:keys [before file row tag emitted-content]} migrations]
  (if (and before (not= (seq migrations) (seq (:migrations file))))
    (or (:row (transition before (assoc file :revn (:revn before) :migrations migrations) tag
                          :emitted-content emitted-content))
        (ex/raise :type :internal :code :invalid-revision
                  :hint "the persisted transition has no effect"))
    row))

(defn document-fields
  "Only fields a revision writer can change on Document. Keep migration
  order over Transit and never traverse the file's pages."
  [{:keys [data] :as file}]
  (cond-> (select-keys file [:revn :version :features :migrations :modified-at :has-media-trimmed :backend])
    (:migrations file) (update :migrations vec)
    (:options data) (assoc :options (:options data))))

(defn document-attrs
  "Internal file-topic supplement, computed while the write is in scope."
  [before file written]
  (let [after (cond-> (document-fields file)
                written (assoc :backend (if (:storage-object-id written) "storage" "db")))]
    (patches/diff-fields before after)))
