;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.files-update
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-json :as changes-json]
   [app.common.files.helpers :as cfh]
   [app.common.files.migrations :as fmg]
   [app.common.files.repair :as cfr]
   [app.common.files.revision-commits :as rc]
   [app.common.files.validate :as val]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.container :as ctn]
   [app.common.types.objects-map :as omap]
   [app.common.types.tokens-lib :as tokens]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.file-migrations :as fmigr]
   [app.features.file-revisions :as frev]
   [app.features.file-snapshots :as fsnap]
   [app.features.logical-deletion :as ldel]
   [app.features.project-modified :as project-modified]
   [app.http.content-negotiation :as cnegot]
   [app.http.errors :as errors]
   [app.loggers.audit :as audit]
   [app.loggers.webhooks :as webhooks]
   [app.metrics :as mtx]
   [app.redis :as rds]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as climit]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.teams :as teams]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.rpc.notifications :as notifications]
   [app.rpc.rlimit :as-alias rlimit]
   [app.storage.impl :as-alias stimpl]
   [app.util.pointer-map :as pmap]
   [app.util.services :as sv]
   [clojure.set :as set]
   [cuerdas.core :as str])
  (:import
   java.sql.SQLTransientException))

(declare ^:private update-file)
(declare ^:private update-file*)
(declare ^:private process-changes-and-validate)
(declare ^:private take-snapshot?)
(declare ^:private invalidate-caches!)
(declare ^:private infrastructure-error?)
(declare ^:private sql:catch-up-head)
(declare ^:private catch-up-base-covers?)

;; PUBLIC API; intended to be used outside of this module
(declare update-file-data!)
(declare persist-file!)
(declare get-file)

(def ^:private catch-up-row-limit 128)
(def ^:private catch-up-redo-limit (* 4 1024 1024))
(def ^:private catch-up-decoded-limit (* 16 1024 1024))
(def ^:private catch-up-window (ct/duration "24h"))

;; --- SCHEMA

(def ^:private
  schema:editor-tags
  [:and
   ;; Keep the wire type: the RPC collection transformer would otherwise
   ;; coerce a Transit set or list to a vector.
   {:decode/json (fn [tags] (when (vector? tags) tags))}
   [:vector {:max (count rc/editor-tags)} [::sm/one-of rc/editor-tags]]
   ;; The explainer can run this predicate even if the vector schema fails.
   [:fn (fn [tags]
          (and (vector? tags)
               (<= (count tags) (count rc/editor-tags))
               (= (count tags) (count (set tags)))))]])

(def ^:private
  schema:update-file-v2
  [:map {:title "update-file-v2" :closed true}
   [:id ::sm/uuid]
   [:session-id ::sm/uuid]
   [:revn {:min 0} ::sm/int]
   [:vern ::sm/safe-int]
   [:features {:optional true} ::cfeat/features]
   [:commits
    [:vector {:min 1}
     [:map {:closed true}
      [:commit-id ::sm/uuid]
      [:base-revn [::sm/int {:min 0}]]
      [:undo-group [:maybe ::sm/uuid]]
      [:tags schema:editor-tags]
      [:changes [:vector {:min 1} cpc/schema:editor-change]]]]]])

(def ^:private schema:rejection-detail
  [:or
   [:map {:closed true}
    [:code [::sm/one-of val/error-codes]]
    [:hint :string]
    [:file-id ::sm/uuid]
    [:page-id {:optional true} ::sm/uuid]
    [:shape-id {:optional true} ::sm/uuid]]
   [:map {:closed true}
    [:code [:= :invalid-move]]
    [:hint :string]
    [:page-id [:maybe ::sm/uuid]]
    [:component-id [:maybe ::sm/uuid]]
    [:parent-id ::sm/uuid]
    [:shape-ids [:vector ::sm/uuid]]
    [:reason [:enum :parent-not-found :shape-not-found]]]])

(def ^:private schema:rejected-commits
  [:map
   [:commit-ids [:vector ::sm/uuid]]
   ;; The data the failed commit touches was invalid before it
   [:preexisting-damage {:optional true} :boolean]
   [:error
    [:map
     [:type :keyword]
     [:code {:optional true} [:maybe :keyword]]
     [:hint {:optional true} [:maybe :string]]
     [:details {:optional true} [:vector schema:rejection-detail]]]]])

(def ^:private schema:revision-identity
  [:map {:closed true}
   [:revn [::sm/int {:min 0}]]
   [:id ::sm/uuid]])

(def ^:private schema:save-recovery
  [:or
   [:map {:closed true}
    [:mode [::sm/one-of #{:none :reload}]]]
   [:map {:closed true}
    [:mode [::sm/one-of #{:wait :catch-up :reload}]]
    [:since [::sm/int {:min 0}]]
    [:until [::sm/int {:min 0}]]
    [:required [:vector {:min 1 :max catch-up-row-limit} schema:revision-identity]]]])

(def ^:private schema:update-file-v2-result
  [:map {:title "update-file-v2-result" :closed true}
   ;; The revision the file had before the edit, after any migration.
   [:revn {:min 0} ::sm/int]
   [:vern ::sm/safe-int]
   [:written
    [:vector {:max 1}
     [:map {:closed true}
      [:id ::sm/uuid]
      [:revn {:min 0} ::sm/int]
      [:kind [::sm/one-of #{:edit}]]]]]
   [:recovery schema:save-recovery]
   [:accepted-no-effect {:optional true} [:enum true]]
   [:received-at {:optional true} ::ct/inst]
   [:media-relinked {:optional true} ::sm/boolean]
   [:repair {:optional true}
    [:map {:closed true}
     [:id ::sm/uuid]
     [:revn {:min 0} ::sm/int]
     [:position [::sm/one-of #{:before-edit :replace-edit}]]
     [:repaired {:optional true} :boolean]
     [:changes [:vector cpc/schema:change]]]]
   [:rejected {:optional true} schema:rejected-commits]])

(def ^:private schema:get-file-changes
  [:map {:title "get-file-changes" :closed true}
   [:file-id ::sm/uuid]
   [:since [::sm/int {:min 0}]]
   [:vern ::sm/safe-int]
   [:until {:optional true} [::sm/int {:min 0}]]
   [:expected-next-revision-id {:optional true} ::sm/uuid]])

(def ^:private schema:catch-up-row
  (let [row (into schema:revision-identity
                  [[:changes [:vector {:min 1} cpc/schema:change]]
                   [:repaired {:optional true} :boolean]
                   [:library-change {:optional true} :boolean]])]
    [:or
     (conj row [:session-id ::sm/uuid])
     (conj row [:origin [:= :system]])]))

(def ^:private schema:get-file-changes-result
  [:or
   [:map {:closed true}
    [:head [::sm/int {:min 0}]]
    [:vern ::sm/safe-int]
    [:status [:= :unavailable]]
    [:reason [::sm/one-of #{:head-behind :base-mismatch :history-unavailable :over-budget :disabled}]]]
   [:map {:closed true}
    [:head [::sm/int {:min 0}]]
    [:vern ::sm/safe-int]
    [:head-modified-at ::ct/inst]
    [:through [::sm/int {:min 0}]]
    [:rows [:vector schema:catch-up-row]]]])

;; --- JSON boundary

(defn- decode-v2-json-params
  [decode {:keys [commits] :as params}]
  (if (vector? commits)
    ;; Decode the envelope separately so Malli cannot transform the codec's
    ;; already decoded native values a second time.
    (let [envelope (update params :commits (partial mapv #(cond-> % (map? %) (dissoc :changes))))]
      (update (decode envelope) :commits
              (fn [decoded]
                (mapv (fn [commit original]
                        (if (and (map? commit) (contains? original :changes))
                          (assoc commit :changes
                                 (try
                                   (changes-json/decode-changes (:changes original))
                                   (catch clojure.lang.ExceptionInfo cause
                                     (when-not (= :params-validation (:code (ex-data cause)))
                                       (throw cause))
                                     nil)))
                          commit))
                      decoded commits))))
    (decode params)))

(defn- with-wire-changes
  "Prepare the whole JSON vector before committing to a replay response.
  The native value stays available for validation and Transit."
  [json? {:keys [changes] :as row}]
  (if (and row json?)
    (try
      (vary-meta row assoc ::wire-changes (changes-json/encode-changes changes))
      (catch InterruptedException cause (throw cause))
      (catch Exception _ nil))
    row))

(defn- get-wire-row
  [row]
  (assoc row :changes (::wire-changes (meta row))))

(defn- encode-update-response
  [{:keys [repair] :as result}]
  (cond-> result
    repair (update :repair get-wire-row)))

(defn- encode-catch-up-response
  [result]
  (cond-> result
    (contains? result :rows) (update :rows #(mapv get-wire-row %))))

;; --- HELPERS

(def ^:private token-change-types
  #{:set-tokens-lib
    :set-token
    :set-token-set
    :set-token-theme
    :rename-token-set-group
    :move-token-set
    :move-token-set-group
    :set-base-font-size})

(defn- referential-integrity-error?
  [cause]
  (= :referential-integrity (:code (ex-data cause))))

(defn- record-metric
  "Bisection and callers outside the service can run without metrics."
  [cfg params]
  (when (mtx/metrics? (::mtx/metrics cfg))
    (mtx/run! (mtx/instance cfg) params)))

(defn- data-code
  "Use only server error codes or types, never exception messages."
  [{:keys [type code]}]
  (let [code (or code type)]
    (if (and (keyword? type) (keyword? code))
      (name code)
      "unexpected-error")))

(defn- refusal-code
  [cause]
  (if (infrastructure-error? cause)
    "infrastructure"
    (data-code (ex-data cause))))

(defn- step-stage
  "Timings are recorded even when a step raises. Use the last hard step."
  [timings]
  (cond
    (contains? timings :validate-schema-ms)   "schema"
    (contains? timings :validate-affected-ms) "referential"
    (contains? timings :process-changes-ms)   "changes"
    :else                                     "pre-changes"))

(defn- refusal-stage
  [timings]
  (or (::failed-stage timings) (step-stage timings)))

(defn- record-refusal
  [cfg timings code outcome]
  (record-metric cfg {:id :update-file-refused
                      :labels [(refusal-stage timings) code outcome]
                      :inc 1}))

(defn- record-rejection
  [cfg rejected total]
  (let [code       (data-code (:error rejected))
        rejected-n (count (:commit-ids rejected))
        outcome    (if (= rejected-n total) "refused" "partial")]
    (record-refusal cfg @(::validation-timings cfg) code outcome)
    (record-metric cfg {:id :update-file-rejected-commits
                        :labels [code]
                        :inc rejected-n})))

(defn- record-repair-outcome
  [cfg outcome]
  (record-metric cfg {:id :update-file-repair
                      :labels [(name outcome)]
                      :inc 1}))

(defn- error-codes
  [errors]
  (into [] (keep :code) errors))

(defn- commit-params
  "Normalizes `update-file-v2` commits and flattens their changes in edit order."
  [{:keys [commits] :as params} received-at]
  (let [groups (mapv (fn [{:keys [changes] :as commit}]
                       (-> commit
                           (assoc :received-at received-at :redo-changes changes)
                           (dissoc :changes)))
                     commits)]
    (assoc params
           :redo-changes (cpc/flatten-commit-redo groups)
           :commits groups)))

(defn- update-file
  "Save the normalized forward changes and commit groups of `update-file-v2`."
  [{:keys [::mtx/metrics ::db/conn] :as cfg}
   {:keys [::rpc/profile-id id redo-changes] :as params}]

  (files/check-edition-permissions! conn profile-id id)
  (db/xact-lock! conn id)

  (let [file     (get-file cfg id)
        team     (teams/get-team conn
                                 :profile-id profile-id
                                 :team-id (:team-id file))

        features (-> (cfeat/get-team-enabled-features cf/flags team)
                     (cfeat/check-client-features! (:features params))
                     (cfeat/check-file-features! (:features file)))

        team-features-to-add (-> features
                                 (set/difference (:features team))
                                 (set/difference cfeat/no-team-inheritable-features)
                                 (not-empty))

        params   (-> params
                     (assoc :profile-id profile-id)
                     (assoc :features (set/difference features cfeat/frontend-only-features))
                     (assoc :team team)
                     (assoc :team-features-to-add team-features-to-add)
                     (assoc :file file))

        ;; Transit carries instants at millisecond precision. Use the
        ;; same instant for PostgreSQL and live Document projection.
        cfg      (assoc cfg ::timestamp (ct/truncate (ct/now) :millis)
                        ::validation-timings (atom {})
                        ::incoming-revn (:revn params)
                        ::stored-revn (:revn file))

        tpoint   (ct/tpoint)]

    (when (not= (:vern params)
                (:vern file))
      (ex/raise :type :validation
                :code :vern-conflict
                :hint "A different version has been restored for the file."
                :context {:incoming-revn (:revn params)
                          :stored-revn (:revn file)}))

    (when (> (:revn params)
             (:revn file))
      (ex/raise :type :validation
                :code :revn-conflict
                :hint "The incoming revision number is greater that stored version."
                :context {:incoming-revn (:revn params)
                          :stored-revn (:revn file)}))

    (when (some #(> (:base-revn %) (:revn file)) (:commits params))
      (ex/raise :type :validation
                :code :base-revn-conflict
                :hint "A commit base revision is ahead of the stored revision."))

    (when (< (::incoming-revn cfg) (::stored-revn cfg))
      (record-metric cfg {:id :update-file-lagged :inc 1}))

    (binding [l/*context* (some-> (meta params)
                                  (get :app.http/request)
                                  (errors/request->context))]
      (try
        (mtx/run! metrics {:id :update-file-changes :inc (count redo-changes)})

        (-> (update-file* cfg params)
            (rph/with-defer #(let [elapsed (tpoint)
                                   timings @(::validation-timings cfg)]
                               (l/dbg :hint "update-file"
                                      :file-id (str (:id file))
                                      :project-id (str (:project-id file))
                                      :team-id (str (:team-id file))
                                      :status "success"
                                      :time (ct/format-duration elapsed)
                                      :resolve-libs-ms (get timings :resolve-libs-ms)
                                      :process-changes-ms (get timings :process-changes-ms)
                                      :soft-validate-affected-ms (get timings :soft-validate-affected-ms)
                                      :soft-validate-schema-ms (get timings :soft-validate-schema-ms)
                                      :validate-affected-ms (get timings :validate-affected-ms)
                                      :validate-schema-ms (get timings :validate-schema-ms)
                                      :repair-ms (get timings :repair-ms)
                                      :reprocess-changes-ms (get timings :reprocess-changes-ms)))))
        (catch Throwable cause
          ;; NOTE: `with-defer` hooks only run on the success path
          ;; (`handle-response`), so timings collected before a hard
          ;; validation failure would be lost without this inline log.
          (let [timings @(::validation-timings cfg)]
            (record-refusal cfg timings (refusal-code cause) "refused")
            (l/dbg :hint "update-file"
                   :file-id (str (:id file))
                   :project-id (str (:project-id file))
                   :team-id (str (:team-id file))
                   :status "error"
                   :resolve-libs-ms (get timings :resolve-libs-ms)
                   :process-changes-ms (get timings :process-changes-ms)
                   :soft-validate-affected-ms (get timings :soft-validate-affected-ms)
                   :soft-validate-schema-ms (get timings :soft-validate-schema-ms)
                   :validate-affected-ms (get timings :validate-affected-ms)
                   :validate-schema-ms (get timings :validate-schema-ms)
                   :repair-ms (get timings :repair-ms)
                   :reprocess-changes-ms (get timings :reprocess-changes-ms)))
          (throw cause))))))

(sv/defmethod ::update-file
  "Reject the retired v1 save before writing. A compatibility tab must reload manually."
  {::doc/module :files
   ::doc/added "1.17"}
  [_cfg _params]
  (ex/raise :type :validation
            :code :update-file-v2-required
            :hint "update-file-v2 required; no edit was saved"))

(defn- json-response?
  [params]
  (when-let [request (-> params meta :app.http/request)]
    (= :json (cnegot/negotiate-format request))))

(sv/defmethod ::update-file-v2
  "Save editor commits. Server-only changes are never writable."
  {::rpc/id-type :file
   ::climit/id [[:update-file/by-profile ::rpc/profile-id]
                [:update-file/global]]

   ;; The command replaces `update-file`: the rate limits keep one bucket and
   ;; one counter per profile for both, so moving a client does not double
   ;; the quota.
   ::rlimit/method "update-file"

   ::webhooks/event? true
   ::webhooks/batch-timeout (ct/duration "2m")
   ::webhooks/batch-key (webhooks/key-fn ::rpc/profile-id :id)

   ::sm/params schema:update-file-v2
   ::rpc/schema-only-validation-error true
   ::sm/result schema:update-file-v2-result
   ::rpc/decode-json-params decode-v2-json-params
   ::rpc/encode-json-response encode-update-response
   ::doc/module :files
   ::doc/added "2.21"
   ::db/transaction true}
  [cfg params]
  (let [received-at (ct/truncate (ct/now) :millis)
        json?       (json-response? params)
        params      (commit-params params received-at)]
    ;; The audit log, the webhooks and the telemetry keep the name of the
    ;; command this one replaces.
    (-> (update-file cfg (assoc params ::json-response json?))
        (rph/with-meta {::audit/name "update-file"}))))

(defn- revision-commit
  [{:keys [commit-id base-revn undo-group tags redo-changes received-at] :or {tags []}}]
  (cond-> {:id commit-id
           :base-revn base-revn
           :undo-group undo-group
           :tags tags
           :redo-changes redo-changes}
    received-at (assoc :received-at received-at)))

(defn- generated-commit
  [base-revn tags redo-changes]
  (revision-commit {:commit-id (uuid/next) :base-revn base-revn
                    :tags tags :redo-changes redo-changes}))

(defn- build-save-revision
  [session-id revn commits repair media-relinked effect]
  (let [sources (cond-> (mapv revision-commit commits)
                  repair (->> (into [(generated-commit revn [:derived/repair] nil)]))
                  media-relinked (conj (generated-commit revn [:derived/media-relink] nil)))]
    (cond-> (assoc effect :id (uuid/next) :kind :edit :session-id session-id :revn (inc revn)
                   :commits [(generated-commit revn [] (:redo-changes effect))]
                   :source-commits (mapv #(dissoc % :redo-changes) sources))
      repair (assoc :repaired true))))

(def ^:private sql:revisions-for-save-recovery
  "Reads the IDs and retention metadata for revisions between the client's
   cursor (exclusive) and the locked file's pre-save revision (inclusive).
   The save response uses these IDs to check the client's base without
   returning redo or including the revision written by this save. A base
   revision cannot prove a predecessor delta. Retained revision pairs can
   prove identity without proving replay.
   Requires migration 0160 to scope history by branch and kind."
  "SELECT s.id, s.revn, s.vern, s.created_at, s.session_id, s.profile_id, s.version, fd.metadata,
          ((s.deleted_at IS NULL OR s.deleted_at > now()) AND
           (fd.deleted_at IS NULL OR fd.deleted_at > now())) AS live
     FROM file_change AS s
     JOIN file_data AS fd ON (fd.file_id = s.file_id AND fd.id = s.id AND fd.type = 'revision')
     WHERE s.file_id = ? AND s.branch_id = ? AND s.revn > ? AND s.revn <= ?
       AND s.kind = ? AND s.base_source_change_id IS NULL
    ORDER BY s.revn
    LIMIT ?")

(defn- contiguous-revisions?
  [since until rows]
  (and (= (- until since) (count rows))
       (every? true? (map-indexed (fn [i row] (= (+ since i 1) (:revn row))) rows))))

(defn- recent-revision?
  [cutoff {:keys [created-at]}]
  (ct/is-after-or-equal? created-at cutoff))

(defn- get-revision-candidates
  [conn query]
  (mapv #(update % :metadata db/decode-json-pgobject) (db/exec! conn query)))

(defn- get-save-recovery
  [{:keys [::db/conn ::timestamp]} {:keys [id vern] since :revn} until catch-up-proof?]
  (cond
    (= since until)
    {:mode :none}

    (> (- until since) catch-up-row-limit)
    {:mode :reload}

    :else
    (let [rows (get-revision-candidates conn [sql:revisions-for-save-recovery id uuid/zero since until
                                              fchanges/revision-kind (inc catch-up-row-limit)])]
      ;; Age and expiry affect recovery but do not erase a complete identity proof.
      (if (and (contiguous-revisions? since until rows)
               (every? #(frev/readable-revision? vern %) rows))
        (let [cutoff (ct/minus timestamp catch-up-window)
              mode   (cond
                       (not-every? #(and (:live %) (recent-revision? cutoff %)) rows)
                       :reload

                       (not (and catch-up-proof? (contains? cf/flags :file-catch-up)))
                       :wait

                       ;; The save must prove the same epoch the GET requires.
                       (not (catch-up-base-covers?
                             (db/exec-one! conn [sql:catch-up-head uuid/zero id])
                             since))
                       :reload

                       :else
                       :catch-up)]
          {:mode mode
           :since since
           :until until
           :required (mapv #(select-keys % [:id :revn]) rows)})
        {:mode :reload}))))

(defn- projection-file
  "Exclude identical page and root fragments on both sides before resolving
  the affected positions. Keep current ObjectsMaps lazy and the write map intact."
  [cfg file other]
  (let [data  (:data other)
        pages (:pages-index data)
        file  (update file :data
                      #(-> (d/removem (fn [[k entry]]
                                        (and (pmap/pointer-map? entry)
                                             (identical? entry (get data k))))
                                      %)
                           (d/update-when :pages-index
                                          (fn [index]
                                            (d/removem (fn [[id page]]
                                                         (identical? page (get pages id ::absent)))
                                                       index)))))]
    (-> (fdata/realize-pointers cfg file)
        (update :data fdata/process-objects #(if (omap/objects-map? %) % (into {} %))))))

(defn- get-certified-row
  "A proof is optional. Budget and validate the canonical revision
  without turning an unavailable proof into a failed acknowledgement."
  [{:keys [id revn replay-vern] :as row} {:keys [bytes metadata]}]
  (when (and replay-vern (<= (alength ^bytes bytes) catch-up-redo-limit)
             (frev/replay-certified? replay-vern (assoc row :metadata metadata)))
    (when-let [changes (:changes (frev/decode-public-projection metadata bytes catch-up-decoded-limit))]
      {:id id :revn revn :vern replay-vern :changes changes})))

(defn- get-update-file-v2-result
  [cfg {:keys [vern ::json-response] :as params} revn row accepted-no-effect? repair replace-edit?]
  (let [certified (::certified-row row)
        effect    (when (and row (or repair replace-edit?))
                    (with-wire-changes
                      json-response
                      (if replace-edit?
                        (when certified
                          (cond-> (assoc (dissoc certified :vern) :position :replace-edit)
                            repair (assoc :repaired true)))
                        {:id (:id row) :revn (:revn row) :position :before-edit
                         :changes (vec (cpc/skip-validate-changes (:changes repair)))})))
        reload?   (and row (or repair replace-edit?) (nil? effect))
        received  (when reload? (some :received-at (:source-commits row)))
        recovery  (get-save-recovery cfg params revn
                                     (or accepted-no-effect?
                                         (and (:replay-vern row)
                                              (nil? (:base-source-change-id row))
                                              (not reload?)
                                              (or (nil? repair) (= :replace-edit (:position effect))))))]
    (cond-> {:revn revn
             :vern vern
             :written (if row [(select-keys row [:id :revn :kind])] [])
             ;; IDs can still protect History when the write needs a full read.
             :recovery (if reload? (assoc recovery :mode :reload) recovery)}
      received (assoc :received-at received)
      accepted-no-effect? (assoc :accepted-no-effect true)
      effect (assoc :repair effect))))

(defn- write-save-revision
  [{:keys [::timestamp] :as cfg} {:keys [profile-id]} file row]
  (let [row       (cond-> (assoc row :profile-id profile-id :file-id (:id file)
                                 :vern (:vern file) :version (:version file) :created-at timestamp)
                    (:base-source-change-id row)
                    (merge (select-keys file [:features :migrations]))

                    (and (:replay-vern row) (:is-shared file)
                         (some fchanges/library-effect? (:redo-changes row)))
                    (assoc :library-change true))
        canonical (frev/insert-revision cfg row)]
    (cond-> row
      (:replay-vern row) (assoc ::certified-row (get-certified-row row canonical)))))

(defn- notify-save
  [cfg file {:keys [session-id] :as row} document-attrs]
  (if (:replay-vern row)
    (notifications/notify-revision cfg file row document-attrs :file-delta (some? (::certified-row row)))
    (notifications/notify-file-invalidated cfg file session-id)))

(defn- lock-save-path
  [conn profile-id {:keys [id project-id team-id]} team-features-to-add]
  (let [mode (if team-features-to-add :save-with-team-update :save)
        path (lifecycle/lock-live-file-path conn id mode)]
    ;; The project may have moved while we applied changes using its team.
    (when (or (not= (:team-id path) team-id)
              (not= (:project-id path) project-id))
      (throw (SQLTransientException. "File hierarchy changed during save")))
    (when-not (:can-edit (bfc/get-file-permissions-for-path conn profile-id id project-id team-id))
      (ex/raise :type :not-found :code :object-not-found :hint "not found"))))

(defn- update-file*
  "Apply one accepted prefix and write only the effective transitions."
  [{:keys [::db/conn ::timestamp] :as cfg}
   {:keys [profile-id team features redo-changes commits session-id team-features-to-add]
    stored :file :as params}]

  (fdata/with-tracked-pointers cfg

    (let [file-features
          (-> features
              (set/difference cfeat/frontend-only-features)
              (set/union (:features stored)))

          candidate
          (binding [cfeat/*current* features
                    cfeat/*previous* (:features stored)]
            (update-file-data! (assoc cfg ::file-features file-features)
                               stored
                               process-changes-and-validate
                               redo-changes commits false))

          ;; Lock the hierarchy before relinking media or persisting any data.
          _                   (lock-save-path conn profile-id stored team-features-to-add)
          accepted-commits    (::accepted-commits candidate)
          accepted?           (boolean (seq accepted-commits))
          rejected            (::rejected candidate)
          before              (::projection-base candidate)
          repair              (::repair candidate)
          migration           (when accepted? (::migration candidate))
          revn                (if migration (:revn before) (:revn stored))
          media-refs          (when accepted? (::media-refs candidate))
          relinked            (if media-refs
                                (bfc/update-media-references! cfg candidate media-refs)
                                candidate)
          media-relinked      (not (identical? candidate relinked))
          replace-edit?       (or media-relinked (::replace-edit candidate))
          allow-damaged-links (not (contains? cf/flags :file-validation))
          effect              (when accepted?
                                (fdata/with-untracked
                                  (frev/resolve-edit (projection-file cfg before relinked)
                                                     (projection-file cfg relinked before)
                                                     :allow-uncertified-links allow-damaged-links)))
          row                 (when effect
                                (build-save-revision session-id revn accepted-commits
                                                     repair media-relinked effect))
          accepted-no-effect? (and accepted? (nil? row))
          persist?            (or (some? migration) (some? row))
          snapshot            (when persist? (::snapshot candidate))
          file                (cond
                                row (assoc relinked :revn (:revn row))
                                migration before
                                :else stored)
          file                (if persist?
                                (assoc file :modified-at timestamp :has-media-trimmed false)
                                file)
          _ (when (and persist? team-features-to-add)
              (let [current  (teams/get-team conn :profile-id profile-id :team-id (:team-id file))
                    features (-> team-features-to-add
                                 (set/union (:features current))
                                 (set/difference cfeat/no-team-inheritable-features)
                                 (into-array))]
                (try
                  (db/update! conn :team
                              {:features features}
                              {:id (:id current)}
                              {::db/return-keys false})
                  (catch Throwable cause
                    (when-let [timings (::validation-timings cfg)]
                      (swap! timings assoc ::failed-stage "pre-changes"))
                    (throw cause)))))

          _ (when snapshot
              (fsnap/create cfg snapshot
                            {:label (str "internal/snapshot/" (:revn snapshot))
                             :created-by "system"
                             :deleted-at (ct/plus timestamp (ldel/get-deletion-delay team))
                             :profile-id profile-id
                             :session-id session-id
                             :skip-existing true}))

          ;; A net-zero edit may still have prepared intermediate fragments.
          _ (when (and migration (nil? row))
              (reset! pmap/*tracked* (::projection-tracked candidate)))

          written
          (when persist?
            (persist-file! cfg file))

          ;; The registration order belongs to the migration, not the
          ;; following edit. Read it once under the lock after the write.
          file
          (if migration
            (fmigr/resolve-applied-migrations cfg file)
            file)

          _ (when migration
              (let [formerly (:file migration)
                    migrated (if row (assoc formerly :migrations (:migrations file)) file)]
                (bfc/record-transition cfg migration migrated (when-not row written))))

          row
          (when row
            (let [snapshot-id (fsnap/adopt-current-base cfg file timestamp)
                  row         (cond-> row
                                snapshot-id (assoc :base-source-change-id snapshot-id))]
              (write-save-revision cfg params file row)))]

      (when row
        (when repair
          (l/wrn :hint "file auto-repaired"
                 :file-id (str (:id file))
                 :error-codes (error-codes (:errors repair))
                 :error-count (count (:errors repair))
                 :change-count (count (:changes repair)))
          (record-repair-outcome cfg :repaired)))

      (when persist?
        (when (contains? cf/flags :redis-cache)
          (invalidate-caches! cfg file)))

      (when row
        (notify-save cfg file row
                     (frev/document-attrs (frev/document-fields (assoc before :migrations (:migrations file)))
                                          file written)))

      ;; A rejection result is counted only if this transaction commits,
      ;; even when the accepted prefix wrote no revision.
      (when (some? rejected)
        (db/after-commit #(record-rejection cfg rejected (count commits))))

      (with-meta (cond-> (get-update-file-v2-result cfg params revn row accepted-no-effect?
                                                    repair replace-edit?)
                   (and row media-relinked)
                   (assoc :media-relinked true)

                   (some? rejected)
                   (assoc :rejected rejected))
        {::audit/replace-props
         (cond-> {:id          (:id file)
                  :name        (:name file)
                  :features    (:features file)
                  :project-id  (:project-id file)
                  :team-id     (:team-id file)
                  :revn        (:revn file)
                  ;; This describes admission, not whether a revision was written.
                  :outcome     (cond
                                 (not accepted?)  "rejected"
                                 (some? rejected) "partial"
                                 :else            "saved")
                  :modified-at (:modified-at file)}
           (and accepted-no-effect? (not persist?))
           (assoc :file-changed false)

           row
           (assoc :file-change-id (:id row)))}))))

(defn get-file
  "Get not-decoded file, only decodes the features set.

  The read takes the `file` row with FOR UPDATE: the save persists the
  map it read, so it must hold the row from the read to the write. The
  lock is exclusive, not shared, because the migration-on-read path may
  re-read the same row with FOR UPDATE, and a shared lock that upgrades
  deadlocks two concurrent readers."
  [cfg id]
  (bfc/get-file cfg id :decode? false :lock-for-update? true))

(defn persist-file!
  "Persist effective file data and register the deferred project timestamp."
  [cfg file]
  (project-modified/register cfg (:project-id file) (:modified-at file))
  (bfc/update-file! cfg file ::bfc/preserve-project? true))

(defn- invalidate-caches!
  [cfg {:keys [id] :as file}]
  (rds/run! cfg (fn [{:keys [::rds/conn]}]
                  (let [key (files/file-summary-cache-key id)]
                    (rds/del conn key)))))

(defn- update-file-data!
  "Perform a file data transformation in with all update context setup.

  This function expected not-decoded file and transformation function. Returns
  an encoded file.

  This function is not responsible of saving the file. Fragment rows are
  persisted later by `persist-file!` (via `bfc/update-file!` inside the
  same transaction); nothing is written to `file_data` here."

  [cfg {:keys [id] :as file} update-fn & args]
  (let [base            (fdata/decode-file-data cfg file)
        file            (-> base
                            (assoc :features (::file-features cfg))
                            (update :data assoc :id id))
        need-migration? (fmg/need-migration? file)
        ;; Capture before migration so untouched, value-equal fragments can
        ;; keep their ids. Nothing is loaded here.
        original
        (fdata/original-pointers (:data base))

        ;; Do not track intermediate migration pointers. The accepted
        ;; materialized result is wrapped and tracked by encode-file.
        file
        (if need-migration?
          (fdata/with-untracked
            (fmg/migrate-file file (delay (bfc/get-resolved-file-libraries cfg file))))
          file)

        step
        (when (or need-migration?
                  (not= id (get-in base [:data :id]))
                  (not= (:features base) (:features file)))
          (frev/migration-transition (fdata/realize cfg base)
                                     (fdata/realize cfg file)
                                     (if need-migration? (fmg/get-emitted-changes file) [])))

        file
        (if step
          (let [objects-map-added? (and (not (contains? (:features base) "fdata/objects-map"))
                                        (contains? (:features file) "fdata/objects-map"))]
            (cond-> (assoc (:file step) ::migration step)
              (not objects-map-added?)
              (->> (fdata/reattach-after-migration original (:emitted-content step)))))
          file)]

    ;; Save the pre-migration root; its clean pointers still name stored bytes.
    (apply update-fn cfg (cond-> file (take-snapshot? base) (assoc ::snapshot base)) args)))

(defn- get-schema-error-path
  "Get declared keys from the deepest Malli schema path, not instance keys."
  [cause]
  (let [{:keys [path type]}
        (reduce (fn [deepest error]
                  (if (>= (count (:path error)) (count (:path deepest)))
                    error
                    deepest))
                nil
                (get-in (ex-data cause) [::sm/explain :errors]))]
    (when (seq path)
      ;; Malli appends the document's key to the schema path for extra keys.
      (let [path (if (= type :malli.core/extra-key) (pop path) path)]
        (not-empty (filterv keyword? path))))))

(defn- soft-validate-file-schema!
  [cfg file changes]
  (try
    (val/validate-file-schema-affected! file changes)
    (catch Throwable cause
      (let [path (get-schema-error-path cause)]
        (record-metric cfg {:id :update-file-soft-failure
                            :labels ["schema" (or (some-> path peek name) "unknown")]
                            :inc 1})
        (l/error :hint "file schema validation error"
                 :file-id (str (:id file))
                 :incoming-revn (::incoming-revn cfg)
                 :stored-revn (::stored-revn cfg)
                 :code (refusal-code cause)
                 :path path
                 :cause cause)))))

(defn- record-validation-timing
  [cfg step-key step-label elapsed-ms]
  (record-metric cfg {:id :update-file-validation-timing
                      :labels [step-label]
                      :val (double elapsed-ms)})
  (when-let [timings (::validation-timings cfg)]
    (swap! timings assoc step-key elapsed-ms)))

(defn- soft-validate-file!
  [cfg file libs changes]
  (try
    (val/validate-file-affected! file libs changes)
    (catch Throwable cause
      (let [{:keys [code page-id shape-id]} (get-in (ex-data cause) [:details 0])
            reason (if (contains? val/error-codes code) (name code) "unknown")]
        (record-metric cfg {:id :update-file-soft-failure
                            :labels ["affected" reason]
                            :inc 1})
        (l/error :hint "file validation error"
                 :file-id (str (:id file))
                 :incoming-revn (::incoming-revn cfg)
                 :stored-revn (::stored-revn cfg)
                 :code reason
                 :page-id (when (uuid? page-id) (str page-id))
                 :shape-id (when (uuid? shape-id) (str shape-id))
                 :cause cause)))))

(defmacro ^:private with-validation-timing
  "Runs `body` and records its time as the validation step `step-key`
  (`step-label` in the metric), also when it throws."
  [cfg step-key step-label & body]
  `(let [t# (ct/tpoint)]
     (try
       ~@body
       (finally
         (record-validation-timing ~cfg ~step-key ~step-label (inst-ms (t#)))))))

(defn- validate-file
  "Validates the entities `changes` affect and the schema of the data they
  modify."
  [cfg file libs changes skip-validate]
  (fdata/with-untracked
    (when (contains? cf/flags :soft-file-validation)
      (with-validation-timing cfg :soft-validate-affected-ms "soft-validate-affected"
        (soft-validate-file! cfg file libs changes)))

    (when (contains? cf/flags :soft-file-schema-validation)
      (with-validation-timing cfg :soft-validate-schema-ms "soft-validate-schema"
        (soft-validate-file-schema! cfg file changes)))

    (when (and (contains? cf/flags :file-validation)
               (not skip-validate))
      (with-validation-timing cfg :validate-affected-ms "validate-affected"
        (val/validate-file-affected! file libs changes)))

    (when (and (contains? cf/flags :file-schema-validation)
               (not skip-validate))
      (with-validation-timing cfg :validate-schema-ms "validate-schema"
        (val/validate-file-schema-affected! file changes)))))

(def ^:private debug-fault-prefix
  "Start of the plugin data key that asks for a debug save fault."
  "save-fault:")

(defn- get-debug-fault
  "Name of the fault a debug marker in `changes` asks for, or nil. A marker
  is a `:set-plugin-data` of the file in the `:penpot-debug` namespace with
  no value, so applying it changes nothing."
  [changes]
  (some (fn [{:keys [type namespace key]}]
          (when (and (= :set-plugin-data type)
                     (= :penpot-debug namespace)
                     (str/starts-with? key debug-fault-prefix))
            (subs key (count debug-fault-prefix))))
        changes))

(defn- raise-debug-fault
  "Throws the error named `fault`, standing in for a real failure while the
  changes are applied."
  [fault]
  (let [message "debug save fault"]
    (case fault
      "validation"     (ex/raise :type :validation :code :debug-fault :hint message)
      "runtime"        (throw (RuntimeException. message))
      "ex-info"        (throw (ex-info message {}))
      "assertion"      (throw (AssertionError. message))
      "sql"            (throw (org.postgresql.util.PSQLException.
                               message org.postgresql.util.PSQLState/CONNECTION_FAILURE))
      "io"             (throw (java.net.SocketTimeoutException. message))
      "eof"            (throw (java.io.EOFException. message))
      "interrupted"    (throw (InterruptedException. message))
      "not-found"      (ex/raise :type :not-found :code :object-not-found :hint message)
      "stack-overflow" (throw (StackOverflowError. message))
      (ex/raise :type :validation :code :unknown-debug-fault :hint fault))))

(defn- apply-normalized-redo
  [{:keys [::timestamp]} file changes]
  ;; Only the editor attempt gets the time captured after locking the
  ;; file. The recorded effect carries the resulting dates, not a clock.
  (let [changed (binding [cpc/*reject-invalid-moves* true
                          ct/*asset-change-instant* timestamp]
                  (cpc/process-changes (:data file) changes))
        data    (d/without-nils changed)]
    (cond-> (assoc file :data data)
      (not (identical? changed data)) (assoc ::normalized true))))

(defn- apply-redo-changes
  "Applies the edit. With the `debug-save-faults` flag, a debug marker
  in the changes makes this fail with the error it names."
  [cfg file changes]
  (when (contains? cf/flags :debug-save-faults)
    (some-> (get-debug-fault changes) (raise-debug-fault)))
  (with-validation-timing cfg :process-changes-ms "process-changes"
    (apply-normalized-redo cfg file changes)))

(defn- apply-changes
  [cfg file libs changes skip-validate]
  (let [file (apply-redo-changes cfg file changes)]
    (validate-file cfg file libs changes skip-validate)
    file))

(defn- decode-objects
  "Decodes the objects of the pages `changes` touch. Every file derived from
  `file` shares them, so each attempt does not decode them again."
  [file changes]
  (doseq [page-id (into #{} (keep :page-id) changes)]
    (let [objects (get-in file [:data :pages-index page-id :objects])]
      (doseq [id (keys objects)]
        (get objects id)))))

(defn- infrastructure-error?
  [cause]
  (some (fn [cause]
          (or (instance? java.sql.SQLException cause)
              (instance? java.io.IOException cause)
              (instance? InterruptedException cause)
              ;; An application interrupt or file data that cannot be
              ;; loaded (even when another exception wraps the failure).
              (contains? #{:not-found :interrupt ::fdata/read-failed} (:type (ex-data cause)))
              (contains? #{:fragment-not-found :missing-storage-object ::stimpl/object-bytes-not-found}
                         (:code (ex-data cause)))))
        (take-while some? (iterate ex-cause cause))))

(defn- change-failure?
  "True when `cause` comes from applying or validating changes. Only these
  reject a commit; any other error fails the whole request."
  [cause]
  (and (or (instance? Exception cause)
           (instance? AssertionError cause))
       (not (infrastructure-error? cause))))

(defn- preexisting-damage?
  "True when `file` already fails validation on the pages and components
  `changes` touch, before they are applied."
  [file libs changes skip-validate]
  (try
    (fdata/with-untracked
      (when (and (contains? cf/flags :file-validation)
                 (not skip-validate))
        (val/validate-file-affected! file libs changes))
      (when (and (contains? cf/flags :file-schema-validation)
                 (not skip-validate))
        (val/validate-file-schema-affected! file changes)))
    false
    (catch Throwable cause
      (if (change-failure? cause)
        true
        (throw cause)))))

(defn- rejection
  "Describes `commits` as rejected, the first one failing with `cause`.
  With `damaged`, the data that commit touches was invalid before it."
  [commits cause damaged]
  (let [data (ex-data cause)]
    (cond-> {:commit-ids       (mapv :commit-id commits)
             ;; An ex-info without a type reports like any unexpected exception
             :error            (if (:type data)
                                 (cond-> {:type (:type data)
                                          :code (:code data)
                                          :hint (or (:hint data) (ex-message cause))}
                                   (seq (:details data))
                                   (merge (case (:code data)
                                            :referential-integrity
                                            {:details (mapv #(select-keys % [:code :hint :file-id :page-id :shape-id])
                                                            (:details data))}

                                            :invalid-move
                                            {:details (mapv #(-> (select-keys % [:code :hint :page-id :component-id
                                                                                 :parent-id :shape-ids :reason])
                                                                 (update :shape-ids (partial filterv uuid?)))
                                                            (:details data))}

                                            nil)))
                                 {:type :internal
                                  :code :unexpected-error
                                  :hint (or (ex-message cause) (.getName (class cause)))})}
      damaged
      (assoc :preexisting-damage true))))

(defn- apply-prefix
  "Applies and validates the first `n` commits of `attempt`, starting from
  its `:file` and its `:tracked` pointers. Returns the resulting `:file`,
  with the pointers to persist in `:tracked` and the media refs in `:refs`,
  or the cause of the failure."
  [{:keys [cfg file libs commits skip-validate state tracked]} n]
  (reset! pmap/*tracked* tracked)
  (reset! state {})
  (let [prefix       (subvec commits 0 n)
        redo-changes (cpc/flatten-commit-redo prefix)]
    (try
      (let [file (apply-changes cfg file libs redo-changes skip-validate)]
        {:file    (assoc file ::redo-changes redo-changes ::accepted-commits prefix)
         :tracked @pmap/*tracked*
         :refs    @state})
      (catch Throwable cause
        (when-not (change-failure? cause)
          (throw cause))
        cause))))

(defn- apply-commits
  "Keeps an applied and validated prefix of the `:commits`, or none, and
   rejects the rest. Bisection can miss a longer valid prefix when a later
   commit repairs an earlier one. Leaves only the kept prefix's pointers,
   and media refs. The rejection says whether the data the first
   rejected commit touches was already invalid."
  [cfg {:keys [file libs commits skip-validate state tracked] :as attempt} cause]
  (let [tpoint (ct/tpoint)]
    (with-validation-timing cfg :retry-ms "retry"
      (loop [lo       0
             hi       (count commits)
             cause    cause
             attempts 0
             accepted nil]
        (if (> (- hi lo) 1)
          (let [mid    (quot (+ lo hi) 2)
                result (apply-prefix attempt mid)]
            (if (instance? Throwable result)
              (recur lo mid result (inc attempts) accepted)
              (recur mid hi cause (inc attempts) result)))
          (let [rejected (subvec commits lo)
                base     (:file accepted file)
                damaged  (preexisting-damage? base libs (:redo-changes (first rejected))
                                              skip-validate)]
            (reset! pmap/*tracked* (:tracked accepted tracked))
            (reset! state (:refs accepted {}))
            (l/error :hint "update-file commit rejected"
                     :file-id (str (:id file))
                     :commit-id (str (:commit-id (first rejected)))
                     :rejected (count rejected)
                     :commits (count commits)
                     :attempts attempts
                     :preexisting-damage damaged
                     :elapsed (ct/format-duration (tpoint))
                     :cause cause)
            (assoc (:file accepted (assoc file ::redo-changes [] ::accepted-commits []))
                   ::rejected (rejection rejected cause damaged))))))))

(defn- run-repair
  [file libs changes errors]
  (cfr/repair-file-until-valid
   file libs
   (fn [file applied]
     (fdata/with-untracked
       (val/validate-file-affected file libs (into applied changes))))
   :initial-errors errors))

(defn- repair-before-edit
  "Repairs preexisting damage in the affected data, then reapplies and
   validates the submitted changes on the repaired base."
  [cfg original libs changes]
  (try
    (when-let [errors (fdata/with-untracked
                        (val/validate-file-affected original libs changes))]
      (let [result (with-validation-timing cfg :repair-ms "repair"
                     (run-repair original libs changes errors))
            fixes  (:changes result)]
        (if-let [remaining (seq (:errors result))]
          (do
            (l/wrn :hint "file auto-repair did not recover the file"
                   :file-id (str (:id original))
                   :error-codes (error-codes remaining)
                   :error-count (count remaining))
            (record-repair-outcome cfg :unrepaired)
            nil)
          (do
            ;; Collect media refs from the edit, not intermediate repair passes.
            (reset! cpc/*state* {})
            (let [file (with-validation-timing cfg :reprocess-changes-ms "reprocess-changes"
                         (apply-normalized-redo cfg (:file result) changes))]
              (fdata/with-untracked
                (val/validate-file-affected! file libs (into fixes changes))
                (when (contains? cf/flags :file-schema-validation)
                  (with-validation-timing cfg :validate-schema-ms "validate-schema"
                    (val/validate-file-schema! file))))
              {:file file :repaired-file (:file result) :changes fixes :errors errors})))))
    (catch Throwable cause
      (when-not (change-failure? cause)
        (throw cause))
      (l/wrn :hint "file auto-repair failed"
             :file-id (str (:id original))
             :cause cause)
      (record-repair-outcome cfg :unrepaired)
      nil)))

(defn- repair-or-reject
  "Handles the failure `cause` of applying all `changes` at once. Repairs
  damage `original` already had when `cause` is a referential integrity
  error. If that does not save every change and there are `commits`,
  keeps an applied and validated prefix found by bisection, if any."
  [cfg original file libs changes commits skip-validate tracked cause]
  ;; The repair can time its own schema check. Keep the stage that failed
  ;; before it or the bisection runs.
  (when-let [timings (::validation-timings cfg)]
    (swap! timings #(assoc % ::failed-stage (step-stage %))))
  (let [repaired
        (when (and (change-failure? cause)
                   (referential-integrity-error? cause)
                   (contains? cf/flags :file-validation)
                   (not skip-validate))
          (reset! pmap/*tracked* tracked)
          (reset! cpc/*state* {})
          (repair-before-edit cfg original (or libs {}) changes))]
    (cond
      (some? repaired)
      (assoc (:file repaired)
             ::redo-changes changes
             ::accepted-commits commits
             ::repair (dissoc repaired :file))

      (and (some? commits)
           (change-failure? cause))
      (apply-commits cfg
                     {;; The retries record no step timings
                      :cfg           (dissoc cfg ::mtx/metrics ::validation-timings)
                      :file          file
                      :libs          libs
                      :commits       (vec commits)
                      :skip-validate skip-validate
                      :state         cpc/*state*
                      :tracked       tracked}
                     cause)

      :else
      (throw cause))))

(defn- may-touch-component?
  [data {:keys [component-id page-id id type]} check-touched?]
  ;; Only a single edit still has its own touched flag. A later edit
  ;; can clear it without cancelling the first edit's pending touch.
  (let [objects (when page-id (get-in data [:pages-index page-id :objects]))]
    (or component-id
        (and id objects
             (or (not check-touched?) (= :reorder-children type) (::ctn/touched (meta (get objects id))))
             (some #(:main-instance (get objects %))
                   (take (count objects) (cfh/get-parent-ids-seq-with-self objects id)))))))

(defn- generates-component-date?
  [before after changes]
  ;; Only a direct date write, a structural edit or a final touched
  ;; shape can renew the date. An annotation alone does not.
  (let [components     (:components before)
        updated        (:components after)
        check-touched? (and (identical? components updated) (= 1 (count changes)))]
    ;; A touched component was necessarily read, but assoc can reuse
    ;; the original map if the clock returned the very same Instant.
    (and updated
         (or (not (pmap/pointer-map? updated)) (pmap/loaded? updated))
         (some (fn [{:keys [type id skip-undelete?] :as change}]
                 (case type
                   (:add-component :restore-component) true
                   (:mod-obj :reorder-children) (may-touch-component? after change check-touched?)
                   :del-component (not skip-undelete?)
                   :mod-component
                   (let [old (get components id)]
                     (or (and (some? (:modified-at change))
                              (or (::cpc/received-at (meta change))
                                  (not= (:modified-at old) (:modified-at change))))
                         (contains? change :objects)
                         (some #(and (some? (get change %)) (not= (get change %) (get old %)))
                               [:name :path :main-instance-id :main-instance-page])))
                   false))
               changes))))

(defn- generates-token-values?
  [before after changes]
  (let [old (:tokens-lib before)
        lib (:tokens-lib after)]
    (when-not (identical? old lib)
      ;; A complete assignment supplies the final values. In contrast,
      ;; even a status change can create the library and its hidden theme.
      (let [definitions (filter #(token-change-types (:type %)) changes)
            {:keys [type id attrs from-path to-path]} (first definitions)]
        (cond
          (and lib (some #(identical? lib (:tokens-lib %)) definitions)) false
          (or (nil? old) (next definitions)) true
          ;; Replacing a set can also rename it in existing themes.
          (= :set-token-set type)
          (or (nil? (:modified-at attrs))
              (when-let [prev (tokens/get-set old id)]
                (not= (tokens/get-name prev) (:name attrs))))

          (= :set-token-theme type)
          (and attrs
               ;; Updating an existing theme renews its date even when
               ;; the request supplies both fields.
               (or (some? (tokens/get-theme old id))
                   (nil? (:external-id attrs))
                   (nil? (:modified-at attrs))))

          (= :move-token-set-group type) (not= from-path to-path)
          :else true)))))

(defn- generates-edit-values?
  [before after changes]
  (or (some (fn [{:keys [type color typography]}]
              (case type
                (:add-color :add-typography) true
                :mod-color (contains? (:colors before) (:id color))
                :mod-typography (contains? (:typographies before) (:id typography))
                false))
            changes)
      (generates-component-date? before after changes)
      (generates-token-values? before after changes)))

(defn- process-changes-and-validate
  "Applies and validates all `changes` at once. On a change failure, repairs
   damage the file already had or keeps an applied and validated prefix."
  [cfg file changes commits skip-validate]
  (let [original file

        should-resolve-libs?
        (and (or (contains? cf/flags :file-validation)
                 (contains? cf/flags :soft-file-validation))
             (not skip-validate))

        libs
        (when should-resolve-libs?
          (with-validation-timing cfg :resolve-libs-ms "resolve-libs"
            (bfc/get-resolved-file-libraries cfg file)))

        ;; The main purpose of this atom is provide a contextual state
        ;; for the changes subsystem where optionally some hints can
        ;; be provided for the changes processing. Right now we are
        ;; using it for notify about the existence of media refs when
        ;; a new shape is added.
        state
        (atom {})

        ;; True when validation reads every object of the touched pages
        schema-check?
        (or (contains? cf/flags :soft-file-schema-validation)
            (and (contains? cf/flags :file-schema-validation)
                 (not skip-validate)))

        file
        (files/check-version! file)

        tracked
        @pmap/*tracked*

        file
        (binding [cpc/*state* state]
          ;; Decoded on `file`, the objects the schema check reads are
          ;; shared by every retry
          (when (and (next commits) schema-check?)
            (decode-objects file changes))
          (try
            (assoc (apply-changes cfg file libs changes skip-validate)
                   ::redo-changes changes ::accepted-commits commits)
            (catch Throwable cause
              (repair-or-reject cfg original file libs changes commits skip-validate tracked cause))))

        refs
        (not-empty (:media-refs @state))

        replace-edit?
        (or (::normalized file)
            (::rejected file)
            (generates-edit-values? (:data original) (:data file) (::redo-changes file)))]

    (cond-> (assoc file ::projection-base original ::projection-tracked tracked)
      refs
      (assoc ::media-refs refs)

      replace-edit?
      (assoc ::replace-edit true))))

(defn- take-snapshot?
  "Defines the rule when file `data` snapshot should be saved."
  [{:keys [revn modified-at] :as file}]
  (when (contains? cf/flags :auto-file-snapshot)
    (let [freq    (or (cf/get :auto-file-snapshot-every) 20)
          timeout (or (cf/get :auto-file-snapshot-timeout)
                      (ct/duration {:hours 1}))]

      (or (= 1 freq)
          (zero? (mod revn freq))
          (> (inst-ms (ct/diff modified-at (ct/now)))
             (inst-ms timeout))))))

(def ^:private sql:catch-up-head
  "SELECT f.id, f.revn, f.vern, f.version, f.features, f.modified_at,
          b.replay_base_revn, b.replay_base_vern
     FROM file AS f
     JOIN project AS p ON (p.id = f.project_id AND p.deleted_at IS NULL)
     JOIN team AS t ON (t.id = p.team_id AND t.deleted_at IS NULL)
     LEFT JOIN file_branch AS b ON (b.file_id = f.id AND b.id = ?)
    WHERE f.id = ? AND f.deleted_at IS NULL")

(def ^:private sql:catch-up-next-revision
  ;; The caller already holds this edit's ACK. Check its identity and
  ;; certificate, without reading or charging its payload to the range.
  "SELECT s.id, s.vern, s.session_id, s.profile_id, s.version, fd.metadata
     FROM file_change AS s
     JOIN file_data AS fd ON (fd.file_id = s.file_id AND fd.id = s.id
                              AND fd.type = 'revision'
                              AND (fd.deleted_at IS NULL OR fd.deleted_at > now()))
     WHERE s.file_id = ? AND s.branch_id = ? AND s.kind = ? AND s.revn = ?
       AND s.base_source_change_id IS NULL
       AND (s.deleted_at IS NULL OR s.deleted_at > now())")

(def ^:private sql:catch-up-candidates
  "WITH candidates AS MATERIALIZED (
     SELECT s.id, s.file_id, s.revn, s.vern, s.session_id, s.profile_id, s.version, s.created_at,
            (s.deleted_at IS NULL OR s.deleted_at > now()) AS live
       FROM file_change AS s
      WHERE s.file_id = ? AND s.branch_id = ? AND s.revn > ? AND s.revn <= ?
        AND s.kind = ? AND s.base_source_change_id IS NULL
      ORDER BY s.revn
      LIMIT ?
   ), payloads AS (
     SELECT c.id, c.revn, c.vern, c.session_id, c.profile_id, c.version, c.created_at, c.live,
            fd.metadata, fd.backend, fd.storage_object_id,
            CASE fd.backend
              WHEN 'db' THEN CASE WHEN fd.storage_object_id IS NULL THEN octet_length(fd.data) END
              WHEN 'storage' THEN CASE WHEN fd.data IS NULL AND so.size >= 0 THEN so.size END
            END AS payload_size
       FROM candidates AS c
       LEFT JOIN file_data AS fd ON (fd.file_id = c.file_id AND fd.id = c.id
                                    AND fd.type = 'revision'
                                    AND (fd.deleted_at IS NULL OR fd.deleted_at > now()))
       LEFT JOIN storage_object AS so ON (so.id = fd.storage_object_id
                                          AND so.deleted_at IS NULL AND so.status = 'valid')
   )
   SELECT *, sum(payload_size) OVER () <= ? AS within_budget
     FROM payloads
    ORDER BY revn")

(defn- catch-up-base-covers?
  "An explicit base bounds the interval; every delta still needs proof."
  [{:keys [replay-base-revn replay-base-vern vern revn]} since]
  (and (some? replay-base-revn)
       (= vern replay-base-vern)
       (<= replay-base-revn since revn)))

(defn- expected-next-revision?
  [conn file-id vern through expected-id]
  (let [row (db/exec-one! conn [sql:catch-up-next-revision file-id uuid/zero
                                fchanges/revision-kind (inc through)])]
    (and (= expected-id (:id row))
         (uuid? (:session-id row))
         (uuid? (:profile-id row))
         (frev/replay-certified? vern (update row :metadata db/decode-json-pgobject)))))

(defn- eligible-catch-up-row?
  [vern cutoff {:keys [live payload-size] :as row}]
  (and live payload-size (recent-revision? cutoff row) (frev/replay-certified? vern row)))

(defn- get-catch-up-candidates
  [conn file-id since end vern cutoff]
  (let [candidates (if (= since end)
                     []
                     (get-revision-candidates conn [sql:catch-up-candidates file-id uuid/zero since end
                                                    fchanges/revision-kind (inc catch-up-row-limit)
                                                    catch-up-redo-limit]))]
    (cond
      (not (and (contiguous-revisions? since end candidates)
                (every? #(eligible-catch-up-row? vern cutoff %) candidates)))
      :history-unavailable

      (not-every? :within-budget candidates)
      :over-budget

      :else candidates)))

(defn- get-catch-up-rows
  [cfg file-id candidates]
  (let [{inline "db" offloaded "storage"} (group-by :backend candidates)
        inline-limit (reduce - catch-up-redo-limit (map :payload-size offloaded))]
    (if-let [blobs (if (seq inline)
                     (fdata/get-inline-revision-bytes cfg file-id inline inline-limit)
                     {})]
      (loop [candidates (seq candidates)
             encoded    catch-up-redo-limit
             decoded    catch-up-decoded-limit
             result     []]
        (if-let [{:keys [id revn session-id metadata payload-size backend] :as candidate} (first candidates)]
          (let [bytes      (case backend
                             "db" (get blobs id)
                             "storage" (fdata/get-offloaded-revision-bytes cfg candidate encoded))
                projection (when (and bytes (= payload-size (alength ^bytes bytes)))
                             (frev/decode-public-projection metadata bytes decoded))]
            (cond
              (nil? projection)
              :history-unavailable

              (= :over-budget projection)
              :over-budget

              :else
              (let [{:keys [changes uncompressed-size]} projection
                    row (cond-> {:id id :revn revn :changes changes}
                          session-id (assoc :session-id session-id)
                          (:origin metadata) (assoc :origin :system)
                          :always (merge (select-keys metadata [:repaired :library-change])))]
                (recur (next candidates)
                       (- encoded payload-size)
                       (- decoded uncompressed-size)
                       (conj result row)))))
          result))
      :history-unavailable)))

(defn- get-catch-up-range
  [{:keys [::db/conn] :as cfg} file-id vern since through json?]
  (let [cutoff     (ct/minus (ct/now) catch-up-window)
        candidates (get-catch-up-candidates conn file-id since through vern cutoff)
        result     (if (keyword? candidates) candidates (get-catch-up-rows cfg file-id candidates))]
    (if (and json? (vector? result))
      (let [wire (mapv #(with-wire-changes true %) result)]
        (if (every? some? wire) wire :history-unavailable))
      result)))

(defn- get-file-changes*
  [{:keys [::db/conn] :as cfg}
   {:keys [::rpc/profile-id file-id since until vern expected-next-revision-id] :as params}]
  (files/check-read-permissions! cfg profile-id file-id)
  (let [{head :revn head-vern :vern head-modified-at :modified-at :as file}
        (files/decode-row (db/get-with-sql conn [sql:catch-up-head uuid/zero file-id]))
        through (or until head)
        result  (cond
                  (not (contains? cf/flags :file-catch-up))
                  :disabled

                  (or (not= vern head-vern) (and until (< until since)))
                  :base-mismatch

                  (or (> since head) (> through head)
                      (and expected-next-revision-id (= through head)))
                  :head-behind

                  (or (not (catch-up-base-covers? file since))
                      (let [file (fmigr/resolve-applied-migrations cfg file)]
                        (or (not (frev/compatible-context? file)) (fmg/need-migration? file)))
                      (and expected-next-revision-id
                           (not (expected-next-revision? conn file-id vern through expected-next-revision-id))))
                  :base-mismatch

                  (> (- through since) catch-up-row-limit)
                  :over-budget

                  :else
                  (get-catch-up-range cfg file-id vern since through (json-response? params)))
        envelope {:head head :vern head-vern}]
    (if (keyword? result)
      (assoc envelope :status :unavailable :reason result)
      (assoc envelope :through through :rows result :head-modified-at head-modified-at))))

(sv/defmethod ::get-file-changes
  "Read a complete reproducible revision range, or report why it is unavailable."
  {::doc/added "2.21"
   ::doc/module :files
   ::audit/skip true
   ::rpc/id-type :file
   ::sm/params schema:get-file-changes
   ::rpc/encode-json-response encode-catch-up-response
   ::sm/result schema:get-file-changes-result}
  [cfg {:keys [until expected-next-revision-id] :as params}]
  (when (and (some? expected-next-revision-id) (nil? until))
    (ex/raise :type :validation
              :code :params-validation
              :hint "expected-next-revision-id requires an explicit until"))
  (-> (db/transact! (::db/pool cfg)
                    (fn [conn] (get-file-changes* (assoc cfg ::db/conn conn) params))
                    {:read-only true :isolation :repeatable-read})
      (rph/with-header "cache-control" "no-store")))
