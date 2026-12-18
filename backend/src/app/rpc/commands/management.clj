;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.management
  "A collection of RPC methods for manage the files, projects and team organization."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v1 :as bf.v1]
   [app.binfile.v3 :as bf.v3]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.team :as types.team]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http.sse :as sse]
   [app.loggers.audit :as audit]
   [app.loggers.webhooks :as-alias webhooks]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.projects :as proj]
   [app.rpc.commands.teams :as teams]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.rpc.notifications :as ntf]
   [app.rpc.permissions :as perms]
   [app.rpc.prepare :as prepare]
   [app.setup :as-alias setup]
   [app.setup.templates :as tmpl]
   [app.storage.tmp :as tmp]
   [app.util.services :as sv]))

;; --- COMMAND: Duplicate File

(defn duplicate-file
  "Duplicates `file-id` in its project. When `profile-id` is a uuid, it
  authorizes edit on the source project through the shared authorizer; a
  nil `profile-id` is a trusted profile-less SREPL caller and omits both
  the check and the new owner relation."
  [{:keys [::db/conn ::bfc/timestamp] :as cfg} {:keys [profile-id file-id name reset-shared-flag] :as params}]
  (let [;; We don't touch the original file on duplication
        file       (bfc/get-file cfg file-id :realize? true)
        project-id (:project-id file)
        file       (-> file
                       (update :id bfc/lookup-index)
                       (update :project-id bfc/lookup-index)
                       (cond-> (string? name)
                         (assoc :name name))
                       (cond-> (true? reset-shared-flag)
                         (assoc :is-shared false)))

        flibs  (bfc/get-files-rels cfg #{file-id})
        fmeds  (bfc/get-file-media cfg file)]

    (when (uuid? profile-id)
      (perms/authorize cfg profile-id {:resource [:project project-id]
                                       :access   :edit}))

    (vswap! bfc/*state* update :index bfc/update-index fmeds :id)

    ;; Process and persist file
    (let [file (bfc/process-file cfg file)]
      (bfc/insert-file! cfg file ::db/return-keys false)

      ;; The file profile creation is optional, so when no profile is
      ;; present (when this function is called from profile less
      ;; environment: SREPL) we just omit the creation of the relation
      (when (uuid? profile-id)
        (db/insert! conn :file-profile-rel
                    {:file-id (:id file)
                     :profile-id profile-id
                     :is-owner true
                     :is-admin true
                     :can-edit true}
                    {::db/return-keys false}))

      (doseq [params (sequence (comp
                                (map #(bfc/remap-id % :file-id))
                                (map #(bfc/remap-id % :library-file-id))
                                (map #(assoc % :created-at timestamp)))
                               flibs)]
        (let [rel-params (dissoc params :synced-at)]
          (db/insert! conn :file-library-rel rel-params ::db/return-keys false)
          (bfc/upsert-file-library-sync! conn {:file-id (:file-id rel-params)
                                               :library-file-id (:library-file-id rel-params)
                                               :synced-at (or (:synced-at params)
                                                              timestamp)})))

      (doseq [params (sequence (comp
                                (map #(bfc/remap-id % :id))
                                (map #(assoc % :created-at timestamp))
                                (map #(bfc/remap-id % :file-id)))
                               fmeds)]
        (db/insert! conn :file-media-object params ::db/return-keys false))

      ;; The storage pointer of the source file is internal bookkeeping: the
      ;; new file does not inherit it, and it never leaves the backend.
      (bfc/file->response file))))

(def ^:private
  schema:duplicate-file
  [:map {:title "duplicate-file"}
   [:file-id ::sm/uuid]
   [:name {:optional true} [:string {:max 250}]]])

(sv/defmethod ::duplicate-file
  "Duplicate a single file in the same team."
  {::doc/added "1.16"
   ::webhooks/event? true
   ::sm/params schema:duplicate-file}
  [cfg {:keys [::rpc/profile-id file-id] :as params}]
  (db/tx-run! cfg (fn [{:keys [::db/conn] :as cfg}]
                    (db/exec-one! conn ["SET CONSTRAINTS ALL DEFERRED"])

                    (binding [bfc/*state* (volatile! {:index {file-id (uuid/next)}})]
                      (-> (duplicate-file (assoc cfg ::bfc/timestamp (ct/now))
                                          (-> params
                                              (assoc :profile-id profile-id)
                                              (assoc :reset-shared-flag true)))
                          ;; Clients only need the metadata, don't send the full file contents.
                          (dissoc :data))))))

;; --- COMMAND: Duplicate Project

(defn duplicate-project
  "Duplicates `project-id` and its files in the same team. Authorizes edit
  on the source team for `profile-id`; each duplicated file also checks
  edit on its source project through `duplicate-file` when the profile is
  present."
  [{:keys [::db/conn ::bfc/timestamp] :as cfg} {:keys [profile-id project-id name] :as params}]
  (binding [bfc/*state* (volatile! {:index {project-id (uuid/next)}})]
    (let [project (-> (db/get-by-id conn :project project-id)
                      (assoc :created-at timestamp)
                      (assoc :modified-at timestamp)
                      (assoc :is-pinned false)
                      (update :id bfc/lookup-index)
                      (cond-> (string? name)
                        (assoc :name name)))

          files   (bfc/get-project-files cfg project-id)]

      ;; Update index with the project files and the project-id
      (vswap! bfc/*state* update :index bfc/update-index files)


      ;; Check if the source team-id allow creating new project for current user
      (teams/check-edition-permissions! conn profile-id (:team-id project))

      ;; create the duplicated project and assign the current profile as
      ;; a project owner
      (let [project (teams/create-project conn project)]
        ;; The project profile creation is optional, so when no profile is
        ;; present (when this function is called from profile less
        ;; environment: SREPL) we just omit the creation of the relation
        (when (uuid? profile-id)
          (teams/create-project-role conn profile-id (:id project) :owner))

        ;; The new entities are created by internal calls, so they carry no
        ;; event of their own; emit one per entity for a local projection.
        (audit/submit-create-event cfg params "create-project"
                                   {:id (:id project)
                                    :team-id (:team-id project)
                                    :name (:name project)
                                    :created-at (:created-at project)
                                    :modified-at (:modified-at project)})

        (doseq [file-id files]
          (let [params (-> params
                           (dissoc :name)
                           (assoc :file-id file-id)
                           (assoc :reset-shared-flag false))
                file   (duplicate-file cfg params)]
            (audit/submit-create-event cfg params "create-file"
                                       {:id (:id file)
                                        :project-id (:project-id file)
                                        :team-id (:team-id project)
                                        :name (:name file)
                                        :created-at (:created-at file)
                                        :modified-at (:modified-at file)
                                        :revn (:revn file)})))

        project))))

(def ^:private
  schema:duplicate-project
  [:map {:title "duplicate-project"}
   [:project-id ::sm/uuid]
   [:name {:optional true} [:string {:max 250}]]])

(sv/defmethod ::duplicate-project
  "Duplicate an entire project with all the files"
  {::doc/added "1.16"
   ::webhooks/event? true
   ::sm/params schema:duplicate-project}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (db/tx-run! cfg (fn [cfg]
                    ;; Defer all constraints
                    (db/exec-one! cfg ["SET CONSTRAINTS ALL DEFERRED"])
                    (-> (assoc cfg ::bfc/timestamp (ct/now))
                        (duplicate-project (assoc params :profile-id profile-id))))))

(defn duplicate-team
  "Duplicates `team-id`. When `profile-id` is a uuid, authorizes read on
  the source team, and each duplicated file authorizes edit on its source
  project through `duplicate-file`. A nil `profile-id` is a trusted
  profile-less SREPL caller and omits those checks and owner relations."
  [{:keys [::db/conn ::bfc/timestamp] :as cfg} & {:keys [profile-id team-id name] :as params}]

  ;; Check if the source team-id allowed to be read by the user if
  ;; profile-id is present; it can be ommited if this function is
  ;; called from SREPL helpers where no profile is available
  (when (uuid? profile-id)
    (teams/check-read-permissions! cfg profile-id team-id))

  (binding [bfc/*state* (volatile! {:index {team-id (uuid/next)}})]
    (let [projs (bfc/get-team-projects cfg team-id)
          files (bfc/get-team-files-ids cfg team-id)
          frels (bfc/get-files-rels cfg files)

          team  (-> (db/get-by-id conn :team team-id)
                    (assoc :created-at timestamp)
                    (assoc :modified-at timestamp)
                    (update :id bfc/lookup-index)
                    (cond-> (string? name)
                      (assoc :name name)))

          fonts (db/query conn :team-font-variant
                          {:team-id team-id})]

      (vswap! bfc/*state* update :index
              (fn [index]
                (-> index
                    (bfc/update-index projs)
                    (bfc/update-index files)
                    (bfc/update-index fonts :id))))

      ;; FIXME: disallow clone default team
      ;; Create the new team in the database
      (db/insert! conn :team team)

      ;; Duplicate team <-> profile relations
      (doseq [params frels]
        (let [params (-> params
                         (assoc :id (uuid/next))
                         (update :team-id bfc/lookup-index)
                         (assoc :created-at timestamp)
                         (assoc :modified-at timestamp))]
          (teams/add-profile-to-team! cfg params)))

      ;; Duplicate team fonts
      (doseq [font fonts]
        (let [params (-> font
                         (update :id bfc/lookup-index)
                         (update :team-id bfc/lookup-index)
                         (assoc :created-at timestamp)
                         (assoc :modified-at timestamp))]
          (db/insert! conn :team-font-variant params
                      {::db/return-keys false})))

      ;; Duplicate projects; We don't reuse the `duplicate-project`
      ;; here because we handle files duplication by whole team
      ;; instead of by project and we want to preserve some project
      ;; props which are reset on the `duplicate-project` impl
      (doseq [project-id projs]
        (let [project (db/get conn :project {:id project-id})
              project (-> project
                          (assoc :created-at timestamp)
                          (assoc :modified-at timestamp)
                          (update :id bfc/lookup-index)
                          (update :team-id bfc/lookup-index))]
          (teams/create-project conn project)

          ;; The project profile creation is optional, so when no profile is
          ;; present (when this function is called from profile less
          ;; environment: SREPL) we just omit the creation of the relation
          (when (uuid? profile-id)
            (teams/create-project-role conn profile-id (:id project) :owner))))

      (doseq [file-id files]
        (let [params (-> params
                         (dissoc :name)
                         (assoc :file-id file-id)
                         (assoc :reset-shared-flag false))]
          (duplicate-file cfg params)))

      team)))

;; --- COMMAND: Move file

(defn- notify-team-access-changed
  "Announces a possible read-access change for `team-ids`.

  Moving content can take it out of the reach of a whole team, and the
  only place that knows who was relying on it is the set of open
  connections. One event per team: the watcher resolves the members
  itself, so a large team cannot overflow the bounded publish buffers."
  [cfg team-ids]
  (doseq [team-id (into #{} (remove nil?) team-ids)]
    (ntf/notify-team-permissions-changed cfg team-id)))

(def sql:get-files
  "select f.id, f.features, f.project_id, p.team_id
     from file as f
     join project as p on (p.id = f.project_id)
    where f.id = ANY(?)")

(def sql:move-files
  "update file set project_id = ? where id = ANY(?)")

(def sql:delete-broken-relations
  "with broken as (
     (select * from file_library_rel as flr
       inner join file as f on (flr.file_id = f.id)
       inner join project as p on (f.project_id = p.id)
       inner join file as lf on (flr.library_file_id = lf.id)
       inner join project as lp on (lf.project_id = lp.id)
       where p.id = ANY(?)
         and lp.team_id != p.team_id)
   )
   delete from file_library_rel as rel
    using broken as br
    where rel.file_id = br.file_id
       and rel.library_file_id = br.library_file_id")

(defn- check-move-files-complete
  [ids files]
  (when-not (= (set ids) (into #{} (map :id) files))
    (ex/raise :type :not-found
              :code :object-not-found
              :hint "not found")))

(defn- check-files-move
  "Raises the error of a move of `files`, rows of `sql:get-files`, to the
  project `project-id` that `profile-id` may not make: files of more than
  one team, a file already in the destination, or a project the profile
  may not edit."
  [conn profile-id files project-id prepared]
  (let [source       (into #{} (map :project-id) files)
        ;; A move carries a single origin team in its props: refuse
        ;; mixed-origin requests up front instead of guessing.
        source-teams (into #{} (keep :team-id) files)]

    (when (> (count source-teams) 1)
      (ex/raise :type :validation
                :code :cant-move-from-multiple-teams
                :hint "Unable to move files from different teams at once"))

    (when (contains? source project-id)
      (ex/raise :type :validation
                :code :cant-move-to-same-project
                :hint "Unable to move a file to the same project"))

    ;; Check if we have permissions on the destination project
    (when-not prepared
      (proj/check-edition-permissions! conn profile-id project-id))

    ;; Check if we have permissions on all source projects
    (when-not prepared
      (doseq [project-id source]
        (proj/check-edition-permissions! conn profile-id project-id)))))

(defn- get-move-team
  [conn profile-id team-id prepared]
  (if prepared
    (or (some-> (db/exec-one! conn ["SELECT * FROM team WHERE id = ? AND deleted_at IS NULL" team-id])
                teams/decode-row)
        (ex/raise :type :not-found :code :team-does-not-exist))
    (teams/get-team conn :profile-id profile-id :team-id team-id)))

(defn- get-move-files-state
  [conn ids project-id]
  (let [rows (db/exec! conn ["SELECT f.id AS file_id, p.id AS project_id, p.team_id
                                FROM file f JOIN project p ON p.id = f.project_id
                               WHERE f.id = ANY(?) AND f.deleted_at IS NULL AND p.deleted_at IS NULL
                              UNION ALL
                              SELECT NULL::uuid, p.id, p.team_id FROM project p
                               WHERE p.id = ? AND p.deleted_at IS NULL"
                             (db/create-array conn "uuid" ids) project-id])]
    {:files (into {} (keep (fn [{:keys [file-id project-id]}]
                             (when file-id [file-id project-id]))) rows)
     :projects (into {} (map (juxt :project-id :team-id)) rows)}))

(defn- check-move-files-state
  [ids project-id state]
  (when-not (and (= (set ids) (set (keys (:files state))))
                 (contains? (:projects state) project-id)
                 (every? #(contains? (:projects state) %) (vals (:files state))))
    (ex/raise :type :not-found :code :object-not-found :hint "not found")))

(defn- lock-move-files-state
  [conn ids project-id]
  (let [candidate (get-move-files-state conn ids project-id)]
    (check-move-files-state ids project-id candidate)
    ;; PostgreSQL's UUID order, not Java's signed UUID order, governs both batches.
    (let [project-ids (set (keys (:projects candidate)))
          projects (db/exec! conn ["SELECT id FROM project WHERE id = ANY(?) ORDER BY id FOR NO KEY UPDATE"
                                   (db/create-array conn "uuid" project-ids)])
          files (db/exec! conn ["SELECT id FROM file WHERE id = ANY(?) ORDER BY id FOR NO KEY UPDATE"
                                (db/create-array conn "uuid" ids)])
          locked (get-move-files-state conn ids project-id)]
      (when-not (and (= project-ids (into #{} (map :id) projects))
                     (= (set ids) (into #{} (map :id) files)))
        (ex/raise :type :not-found :code :object-not-found :hint "not found"))
      (check-move-files-state ids project-id locked)
      (when-not (= candidate locked)
        (ex/raise :type :not-found :code :object-not-found :hint "move ownership changed"))
      locked)))

(defn move-files
  [{:keys [::db/conn] :as cfg} {:keys [profile-id ids project-id] :as params}]

  (let [state        (lock-move-files-state conn ids project-id)
        authorization (:move-files-authorization (prepare/get-context params))
        prepared     (and (= profile-id (:profile-id authorization))
                          (= project-id (:project-id authorization))
                          (= (set ids) (:ids authorization)))
        _            (when (and prepared (not= state (:state authorization)))
                       (ex/raise :type :not-found :code :object-not-found :hint "move ownership changed"))
        fids         (db/create-array conn "uuid" ids)
        files        (->> (db/exec! conn [sql:get-files fids])
                          (map files/decode-row))
        source       (into #{} (map :project-id) files)
        pids         (->> (conj source project-id)
                          (db/create-array conn "uuid"))
        source-teams (into #{} (keep :team-id) files)]

    (check-move-files-complete ids files)
    (check-files-move conn profile-id files project-id prepared)

    ;; Check the team compatibility, then move: the destination team
    ;; is already loaded here, so the event props below need no extra
    ;; query.
    (let [orig-team (get-move-team conn profile-id (first source-teams) prepared)
          dest-team (get-move-team conn profile-id (get-in state [:projects project-id]) prepared)]
      (cfeat/check-teams-compatibility! orig-team dest-team)

      ;; Check if all pending to move files are compaib
      (let [features (cfeat/get-team-enabled-features cf/flags dest-team)]
        (doseq [file files]
          (cfeat/check-file-features! features (:features file))))

      ;; move all files to the project
      (db/exec-one! conn [sql:move-files project-id fids])

      ;; delete possible broken relations on moved files
      (db/exec-one! conn [sql:delete-broken-relations pids])

      ;; Update the modification date of the all affected projects
      ;; ensuring that the destination project is the most recent one.
      (loop [project-ids (into (list project-id) source)
             modified-at (ct/now)]
        (when-let [project-id (first project-ids)]
          (db/update! conn :project
                      {:modified-at modified-at}
                      {:id project-id})
          (recur (rest project-ids)
                 (ct/plus modified-at 10))))

      ;; Moving files can take them out of the reach of the team they came
      ;; from. Only the open connections know who was relying on them, so
      ;; the source teams are announced wholesale and the watcher re-checks
      ;; each member against the subscriptions they actually hold.
      (notify-team-access-changed
       cfg
       (keep (partial perms/get-team-id-for-project conn) source))

      ;; Both teams travel explicitly in the event props so a consumer
      ;; never joins production tables.
      (rph/with-meta (rph/wrap)
        {::audit/props {:source-team-id (first source-teams)
                        :dest-team-id (:id dest-team)}}))))

(def ^:private
  schema:move-files
  [:map {:title "move-files"}
   [:ids [::sm/set {:min 1} ::sm/uuid]]
   [:project-id ::sm/uuid]])

(def ^:private sql:prepare-move-files
  "WITH refs AS (
     SELECT f.id AS file_id, p.id AS project_id, p.team_id, p.deleted_at
       FROM file f JOIN project p ON p.id = f.project_id
      WHERE f.id = ANY(?) AND f.deleted_at IS NULL
     UNION ALL
     SELECT NULL::uuid, p.id, p.team_id, p.deleted_at FROM project p WHERE p.id = ?
   )
   SELECT refs.file_id, refs.project_id, refs.team_id, refs.deleted_at,
          m.is_owner, m.is_admin, m.can_edit, m.present
     FROM refs
     LEFT JOIN team t ON t.id = refs.team_id AND t.deleted_at IS NULL
     LEFT JOIN LATERAL (
       SELECT r.is_owner, r.is_admin, r.can_edit, true AS present
         FROM team_profile_rel r WHERE r.team_id = refs.team_id AND r.profile_id = ?
       UNION ALL
       SELECT r.is_owner, r.is_admin, r.can_edit, true AS present
         FROM project_profile_rel r
        WHERE r.project_id = refs.project_id AND r.profile_id = ?
          AND EXISTS (SELECT 1 FROM team_profile_rel tr
                       WHERE tr.team_id = refs.team_id AND tr.profile_id = r.profile_id)
     ) m ON t.id IS NOT NULL")

(defn- prepare-move-files
  "Preparation of move-files: checks edit access to the destination project
  and to the project of every moved file, and returns their references.
  The source set constraints stay in the handler after the SSO gate."
  [cfg {:keys [::rpc/profile-id ids project-id] :as params}]
  (db/run! cfg
           (fn [{:keys [::db/conn]}]
             ;; A single statement binds file ownership, project ownership and
             ;; membership, even inside an existing caller transaction.
             (let [rows (db/exec! conn [sql:prepare-move-files (db/create-array conn "uuid" ids)
                                        project-id profile-id profile-id])
                   files (into {} (keep (fn [{:keys [file-id project-id]}]
                                          (when file-id [file-id project-id]))) rows)
                   projects (into {} (map (juxt :project-id :team-id)) rows)
                   state {:files files :projects projects}]
               (check-move-files-state ids project-id state)
               (doseq [[_ prows] (group-by :project-id rows)]
                 (when-not (and (nil? (:deleted-at (first prows)))
                                (:can-edit (types.team/derive-role-flags (filter :present prows))))
                   (ex/raise :type :not-found :code :object-not-found :hint "not found")))
               {:params params
                :context {:move-files-authorization {:profile-id profile-id
                                                     :project-id project-id
                                                     :ids (set ids)
                                                     :state state}}
                :sso-refs (into [{:type :project :id project-id :team-id (get projects project-id)}]
                                (map (fn [[id source]]
                                       {:type :file :id id :team-id (get projects source)}))
                                files)}))))

(sv/defmethod ::move-files
  "Move a set of files from one project to other."
  {::doc/added "1.16"
   ::doc/changes [["2.20" "Files from more than one source team are rejected with :cant-move-from-multiple-teams"]]
   ::webhooks/event? true
   ::rpc/prepare prepare-move-files
   ::sm/params schema:move-files}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (db/tx-run! cfg move-files (assoc params :profile-id profile-id)))

;; --- COMMAND: Move project

(defn- check-project-move
  "Returns the project `project-id` once the profile may move it to
  `team-id`: it exists, belongs to another team, and the profile may edit
  both teams. Raises the error of the first check that fails otherwise."
  [cfg profile-id project-id team-id]
  (let [project (db/get-by-id cfg :project project-id {:columns [:id :team-id]})]
    (when (= team-id (:team-id project))
      (ex/raise :type :validation
                :code :cant-move-to-same-team
                :hint "Unable to move a project to same team"))

    (teams/check-edition-permissions! cfg profile-id (:team-id project))
    (teams/check-edition-permissions! cfg profile-id team-id)
    project))

(defn move-project
  "Moves a project from one team to another.

  Performs comprehensive validation including:
  - Permission checks on both source and destination teams, unless the RPC
    preparation already accepted them
  - Team compatibility verification between source and destination
  - File features compatibility with destination team

  The operation also:
  - Updates the project's team assignment
  - Cleans up any broken library relations after the move

  Throws:
  - :cant-move-to-same-team if trying to move project to its current team
  - Permission exceptions if user lacks required permissions
  - Team compatibility exceptions if teams are incompatible"
  [{:keys [::db/conn] :as cfg} {:keys [profile-id team-id project-id] :as params}]
  ;; Lock before reading or validating; retain get-by-id's not-found behavior.
  (proj/get-project-for-update cfg project-id)
  (let [{:keys [move-project-authorization]} (prepare/get-context params)
        prepared (and (= {:profile-id profile-id :project-id project-id :team-id team-id}
                         move-project-authorization)
                      move-project-authorization)
        project (if prepared
                  (let [project (db/get-by-id conn :project project-id {:columns [:id :team-id]})]
                    (when (= team-id (:team-id project))
                      (ex/raise :type :validation
                                :code :cant-move-to-same-team
                                :hint "Unable to move a project to same team"))
                    project)
                  (check-project-move conn profile-id project-id team-id))
        pids    (->> (db/query conn :project {:team-id (:team-id project)} {:columns [:id]})
                     (map :id)
                     (db/create-array conn "uuid"))]

    ;; Check the teams compatibility
    (let [get-team (fn [id]
                     (if prepared
                       (or (some-> (db/exec-one! conn ["SELECT * FROM team WHERE id = ? AND deleted_at IS NULL" id])
                                   teams/decode-row)
                           (ex/raise :type :not-found :code :team-does-not-exist))
                       (teams/get-team conn :profile-id profile-id :team-id id)))
          orig-team (get-team (:team-id project))
          dest-team (get-team team-id)]
      (cfeat/check-teams-compatibility! orig-team dest-team)

      ;; Check if all pending to move files are compaib
      (let [features (cfeat/get-team-enabled-features cf/flags dest-team)]
        (doseq [file (->> (db/query conn :file
                                    {:project-id project-id}
                                    {:columns [:features]})
                          (map files/decode-row))]
          (cfeat/check-file-features! features (:features file)))))

    ;; move project to the destination team
    (db/update! conn :project
                {:team-id team-id}
                {:id project-id})

    ;; delete possible broken relations on moved files
    (db/exec-one! conn [sql:delete-broken-relations pids])

    ;; The project, and everything under it, leaves the source team. The
    ;; destination team only gains access, so it is not announced.
    (notify-team-access-changed cfg [(:team-id project)])

    ;; Both teams travel explicitly in the event props so a consumer
    ;; never joins production tables.
    (rph/with-meta (rph/wrap)
      {::audit/props {:source-team-id (:team-id project)
                      :dest-team-id team-id}})))

(def ^:private
  schema:move-project
  [:map {:title "move-project"}
   [:team-id ::sm/uuid]
   [:project-id ::sm/uuid]])

(defn- prepare-move-project
  "Preparation of move-project: resolves the source team of the project
  and checks source-team edit access in one database statement, then checks
  the destination team. The same destination team constraint stays in the
  handler after the SSO gate."
  [cfg {:keys [::rpc/profile-id team-id project-id] :as params}]
  (let [rows (db/exec! cfg ["SELECT p.team_id, r.is_owner, r.is_admin, r.can_edit
                               FROM project p
                               JOIN team t ON t.id = p.team_id AND t.deleted_at IS NULL
                               JOIN team_profile_rel r ON r.team_id = t.id AND r.profile_id = ?
                              WHERE p.id = ?" profile-id project-id])
        source-team-id (:team-id (first rows))]
    ;; Ownership and team membership must come from the same statement
    ;; snapshot, even when cfg joins a caller's existing transaction.
    (when-not (and source-team-id (:can-edit (types.team/derive-role-flags rows)))
      (ex/raise :type :not-found :code :object-not-found :hint "not found"))
    (when-not (= source-team-id team-id)
      (perms/authorize cfg profile-id {:resource [:team team-id] :access :edit}))
    {:params   params
     :context  {:move-project-authorization {:profile-id profile-id
                                             :project-id project-id
                                             :team-id team-id}}
     :sso-refs [{:type :project :id project-id :team-id source-team-id}
                {:type :team :id team-id :team-id team-id}]}))

(sv/defmethod ::move-project
  "Move projects between teams"
  {::doc/added "1.16"
   ::webhooks/event? true
   ::rpc/prepare prepare-move-project
   ::sm/params schema:move-project}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (db/tx-run! cfg #(move-project % (assoc params :profile-id profile-id))))

;; --- COMMAND: Clone Template

(defn clone-template
  [{:keys [::db/pool] :as cfg} {:keys [project-id profile-id] :as params} template]
  (let [template (tmp/tempfile-from template
                                    :prefix "penpot.template."
                                    :suffix ""
                                    :min-age "30m")

        format   (bfc/parse-file-format template)
        team     (teams/get-team pool
                                 :profile-id profile-id
                                 :project-id project-id)

        cfg      (-> cfg
                     (assoc ::bfc/project-id project-id)
                     (assoc ::bfc/profile-id profile-id)
                     (assoc ::bfc/team-id (:id team))
                     (assoc ::bfc/input template)
                     (assoc ::bfc/features (cfeat/get-team-enabled-features cf/flags team))
                     (assoc ::bfc/import-max-binary-entry-size (cf/get :binfile-import-max-binary-entry-size))
                     (assoc ::bfc/import-max-text-entry-size (cf/get :binfile-import-max-text-entry-size))
                     (assoc ::bfc/import-max-text-total-size (cf/get :binfile-import-max-text-total-size))
                     (assoc ::bfc/import-max-zip-entries (cf/get :binfile-import-max-zip-entries)))

        result   (if (= format :binfile-v3)
                   (bf.v3/import-files! cfg)
                   (bf.v1/import-files! cfg))]

    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as cfg}]
                  (db/update! conn :project
                              {:modified-at (ct/now)}
                              {:id project-id}
                              {::db/return-keys false})

                  (doseq [file-id (:file-ids result)]
                    (audit/submit-file-created-event
                     cfg
                     (assoc params :profile-id profile-id)
                     file-id
                     {:team-id (:id team)}))))

    result))

(def ^:private
  schema:clone-template
  [:map {:title "clone-template"}
   [:project-id ::sm/uuid]
   [:template-id ::sm/word-string]])

(sv/defmethod ::clone-template
  "Clone into the specified project the template by its id."
  {::doc/added "1.16"
   ::sse/stream? true
   ::webhooks/event? true
   ::sm/params schema:clone-template}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id project-id template-id] :as params}]
  (let [project   (db/get-by-id pool :project project-id {:columns [:id :team-id]})
        _         (teams/check-edition-permissions! pool profile-id (:team-id project))
        template  (tmpl/get-template-stream cfg template-id)
        params    (assoc params :profile-id profile-id)]

    (when-not template
      (ex/raise :type :not-found
                :code :template-not-found
                :hint "template not found"))

    (sse/response #(clone-template cfg params template))))

;; --- COMMAND: Get list of builtin templates

(sv/defmethod ::get-builtin-templates
  {::doc/added "1.19"}
  [cfg _params]
  (mapv #(select-keys % [:id :name]) (::setup/templates cfg)))
