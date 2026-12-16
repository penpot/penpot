;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.kitchen
  "Kitchen on the backend: which experiments a file requires, kept up to
  date on save, the checks that keep data of experiments a file can't
  take out of it, the kill switch, and the experiments the instance has
  run, compared with the build's registry at startup."
  (:require
   [app.binfile.common :as bfc]
   [app.common.exceptions :as ex]
   [app.common.files.validate :as cfv]
   [app.common.kitchen :as ckit]
   [app.common.kitchen.fallbacks :as fallbacks]
   [app.common.kitchen.installed :as installed]
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-snapshots :as fsnap]
   [app.msgbus :as mbus]
   [cuerdas.core :as str]
   [integrant.core :as ig]))

;; ---- Kill switch

(defn get-disabled
  "Returns the set of experiment ids the kill switch
  (`disabled-experiments` in the instance config) turns off."
  [_cfg]
  (into #{} (map keyword) (cf/get :disabled-experiments)))

;; ---- Installed experiments

(def ^:private sql:get-removed
  "SELECT id FROM kitchen_experiment WHERE state = 'removed'")

(defn get-removed
  "Returns the set of ids of the experiments the registry dropped."
  [cfg]
  (into #{}
        (map (comp keyword :id))
        (db/exec! cfg [sql:get-removed])))

(defn compare-experiments
  "Compares `known`, a map from experiment id to the state the instance
  stored (`:installed` or `:removed`), with `registered`, the ids the
  build's registry lists. Returns `{:added :restored :removed}`: ids new
  to the instance, ids the registry lists again, and installed ids the
  registry no longer lists."
  [known registered]
  (let [registered (set registered)]
    {:added    (into (sorted-set) (remove #(contains? known %)) registered)
     :restored (into (sorted-set) (filter #(= :removed (get known %))) registered)
     :removed  (into (sorted-set)
                     (keep (fn [[id state]]
                             (when (and (= :installed state)
                                        (not (contains? registered id)))
                               id)))
                     known)}))

(def ^:private sql:get-known
  "SELECT id, state FROM kitchen_experiment")

(def ^:private sql:get-profiles-mentioning
  ;; A first filter: transit writes a keyword key as `~:<id>`. The
  ;; decoded props decide.
  "SELECT id, props FROM profile WHERE props::text LIKE ?")

(defn- drop-from-profiles
  "Turns the experiment `id` off in every profile that has it on, with
  every experiment that requires it, as turning it off by hand does.
  Those are left out of the build too, so `left-out` tells which."
  [conn id]
  (let [known (into installed/experiments installed/left-out)
        rows  (db/exec! conn [sql:get-profiles-mentioning (str "%~:" (name id) "%")])]
    (doseq [{profile-id :id props :props} rows]
      (let [props (db/decode-transit-pgobject props)]
        (when (contains? (:experiments props) id)
          (db/update! conn :profile
                      {:props (db/tjson (update props :experiments
                                                #(ckit/disable known % id)))}
                      {:id profile-id}
                      {::db/return-keys false}))))))

(def ^:private lock-id
  ;; Advisory lock that keeps two instances starting at once from
  ;; comparing at the same time.
  7023114911)

(defn sync-experiments
  "Compares the experiments the instance stored with `registered`, the
  ids of the build's registry, and records the result: new ids are
  installed, listed ids that were removed are installed again, and
  installed ids the registry dropped are removed and turned off for
  every user. Removed ids stay. Returns the comparison."
  [{:keys [::db/conn]} registered]
  (db/xact-lock! conn lock-id)
  (let [known  (into {}
                     (map (fn [{:keys [id state]}] [(keyword id) (keyword state)]))
                     (db/exec! conn [sql:get-known]))
        result (compare-experiments known registered)
        now    (ct/now)]
    (doseq [id (:added result)]
      (db/insert! conn :kitchen-experiment
                  {:id (name id) :state "installed"}
                  {::db/return-keys false}))
    (doseq [id (:restored result)]
      (db/update! conn :kitchen-experiment
                  {:state "installed" :removed-at nil :modified-at now}
                  {:id (name id)}
                  {::db/return-keys false}))
    (doseq [id (:removed result)]
      (db/update! conn :kitchen-experiment
                  {:state "removed" :removed-at now :modified-at now}
                  {:id (name id)}
                  {::db/return-keys false})
      (drop-from-profiles conn id))
    result))

(defmethod ig/assert-key ::experiments
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected valid database pool"))

(defmethod ig/init-key ::experiments
  [_ cfg]
  ;; Core's build lists no experiment: comparing would mark every one
  ;; removed when core runs against a database a woven build used.
  (if (empty? installed/registered)
    (l/inf :hint "kitchen: no registry in this build, experiments left as stored")
    (let [result (db/tx-run! cfg sync-experiments installed/registered)]
      (l/inf :hint "kitchen: experiments compared with the registry"
             :added (count (:added result))
             :restored (count (:restored result))
             :removed (count (:removed result)))))
  nil)

;; ---- Files

(defn get-file-active-experiments
  "Returns the active set inside `file`: the experiments the file
  requires plus `client`, the client's active set (a map from id to
  variant). The client's set stands for the user's: a user can turn any
  installed experiment on, so trusting it opens nothing they couldn't."
  [cfg file client]
  (ckit/get-active-experiments installed/experiments
                               {:user (update-vals (or client {}) (fn [variant] {:variant variant}))
                                :file (:kitchen file)
                                :disabled (get-disabled cfg)}))

(defn get-file-only-experiments
  "Returns the active set of `file` for a page or worker without a user
  (render page, thumbnail worker, exporter): the experiments the file
  requires, without those the kill switch turns off."
  [cfg file]
  (get-file-active-experiments cfg file nil))

(defn update-requirements
  "Returns the file's Kitchen data after a save with `changes`: it
  requires every experiment whose data the changes carry, with the
  variant `variants` (the client's active set) gives it. Raises a
  `:restriction` error when the changes carry data of an experiment the
  file can't take: not installed in this build, disabled, or excluded
  by the file."
  [cfg file changes variants]
  (let [ids (ckit/get-experiment-ids changes)]
    (if (empty? ids)
      (:kitchen file)
      (let [kitchen  (:kitchen file)
            problems (ckit/get-requirement-problems installed/experiments kitchen ids
                                                    (get-disabled cfg))]
        (when (seq problems)
          (ex/raise :type :restriction
                    :code :kitchen-experiment-not-allowed
                    :hint "the changes carry data of experiments the file can't take"
                    :file-id (:id file)
                    :experiments (mapv #(update % :id name) problems)))
        (ckit/add-requirements installed/experiments kitchen ids variants)))))

(defn send-kitchen-change
  "Tells the clients that have the file open that its Kitchen data
  changed, so they reload it with the experiments it now requires.
  Without `session-id`, every client reloads, the one that made the
  change too."
  [cfg {:keys [id kitchen]} session-id]
  (mbus/pub! (::mbus/msgbus cfg)
             :topic id
             :message (cond-> {:type :file-kitchen-change
                               :file-id id
                               :kitchen kitchen}
                        (some? session-id)
                        (assoc :session-id session-id))))

;; ---- Removing experiments from a file

(defn remove-experiments
  "Removes the experiments `ids` from the file `file-id`, with every
  experiment the file requires that requires one of them: takes a
  system snapshot, turns the shapes of their types into core shapes
  where an experiment in the build has a fallback for them, deletes the
  rest of their data from the whole file, drops the requirements and,
  with `exclude`, records the exclusions so pastes and library syncs
  don't bring the data back. Only the fallbacks need experiment code,
  so it works for broken, unknown and removed experiments. Expects a
  transaction. Returns the ids removed and the new Kitchen data."
  [cfg file-id ids profile-id & {:keys [exclude] :or {exclude true}}]
  (let [file     (bfc/get-file cfg file-id :lock-for-update? true :realize? true)
        kitchen  (:kitchen file)
        ids      (ckit/get-removal-ids installed/experiments kitchen ids)
        kitchen  (ckit/exclude-experiments kitchen ids exclude)
        ;; An experiment in the build turns its shapes into core
        ;; shapes; the others' shapes go
        in-build (remove (get-disabled cfg) ids)
        data     (-> (:data file)
                     (ckit/apply-fallbacks fallbacks/fallbacks in-build)
                     (ckit/remove-experiment-data ids))
        file'    (-> file
                     (assoc :data data)
                     (assoc :kitchen kitchen)
                     (update :revn inc)
                     ;; A new version: the clients' unsaved edits were
                     ;; made on the data the removal replaced
                     (assoc :vern (rand-int Integer/MAX_VALUE)))]

    (cfv/validate-file-schema! file')

    (fsnap/create! cfg file
                   {:label (str "Before removing " (str/join ", " (map name (sort ids))))
                    :created-by "system"
                    :profile-id profile-id})

    (bfc/update-file! cfg file')
    (send-kitchen-change cfg file' nil)
    {:ids ids :kitchen kitchen}))

(defn include-experiment
  "Lifts the file's exclusion of the experiment `id`. Expects a
  transaction. Returns the new Kitchen data."
  [{:keys [::db/conn] :as cfg} file-id id]
  (let [file    (bfc/get-file cfg file-id :lock-for-update? true :load-data? false)
        kitchen (ckit/include-experiment (:kitchen file) id)]
    (db/update! conn :file
                {:kitchen (bfc/encode-kitchen kitchen)}
                {:id file-id}
                {::db/return-keys false})
    (send-kitchen-change cfg (assoc file :kitchen kitchen) nil)
    kitchen))
