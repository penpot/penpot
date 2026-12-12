;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.font-variant-purge-scheduler
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.library-purge :as libraries]
   [app.jobs :as jobs]
   [app.tasks.purge-queue :as purge-queue]
   [integrant.core :as ig]))

(def ^:private sql:get-fonts
  "SELECT id FROM team_font_variant
    WHERE deleted_at IS NOT NULL AND deleted_at <= ?
      AND (?::uuid IS NULL OR id > ?::uuid)
    ORDER BY id LIMIT ?")

(def ^:private sql:lock-fonts
  "SELECT id, team_id FROM team_font_variant
    WHERE id = ANY(?::uuid[])
      AND deleted_at IS NOT NULL AND deleted_at <= ?
    FOR UPDATE SKIP LOCKED")

(def ^:private sql:get-team-hints
  "SELECT t.id
     FROM team AS t
    WHERE t.id = ANY(?)
      AND NOT EXISTS (
        SELECT 1 FROM root_only_deletion_marker AS m
         WHERE m.object_type = 'team' AND m.object_id = t.id)
      AND (t.deleted_at IS NULL OR NOT (
        EXISTS (SELECT 1 FROM profile AS p WHERE p.default_team_id = t.id)
        OR EXISTS (SELECT 1 FROM profile AS p JOIN project AS j ON j.id = p.default_project_id
                    WHERE j.team_id = t.id)
        OR EXISTS (SELECT 1 FROM team_profile_rel AS r JOIN profile AS p ON p.id = r.profile_id
                    WHERE r.team_id = t.id AND r.is_owner AND p.deleted_at IS NOT NULL)
        OR EXISTS (SELECT 1 FROM object_deletion_order AS d
                    WHERE d.object_type = 'team' AND d.object_id = t.id AND d.root_type = 'profile'
                      AND NOT EXISTS (SELECT 1 FROM profile_purge_target AS h
                                       WHERE h.team_id = t.id AND h.profile_id = d.root_id
                                         AND h.generation = d.generation))
      ))")

(defn- get-eligible-fonts
  [{:keys [::db/conn] :as cfg} rows]
  (when (seq rows)
    (let [team-ids (into #{} (map :team-id) rows)
          allowed  (into #{} (map :id)
                         (db/exec! conn [sql:get-team-hints (db/create-array conn "uuid" team-ids)]))
          owned    (libraries/get-owned-teams cfg allowed)
          hidden   (deletion-model/get-profile-root-hidden-team-ids conn allowed)]
      ;; A marked team with an independent order belongs to the team purge
      ;; even before its deadline. A live shared team, unlike a hidden sole
      ;; owner's team, can still expire its own fonts.
      (filterv (fn [{:keys [team-id]}]
                 (and (contains? allowed team-id)
                      (not (contains? owned team-id))
                      (not (contains? hidden team-id))))
               rows))))

(defn- schedule-page
  [cfg threshold chunk-size budget]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as cfg}]
                  (let [tenant (cf/get :tenant)
                        free   (purge-queue/get-free-slots conn tenant)]
                    (when (pos? (or free 0))
                      (let [key      (str "objects-gc-font-variant:" tenant)
                            _        (db/exec-one! conn ["INSERT INTO purge_discovery_cursor (object_type)
                                                         VALUES (?) ON CONFLICT DO NOTHING" key])
                            after    (:after-id (db/exec-one! conn ["SELECT after_id FROM purge_discovery_cursor
                                                                    WHERE object_type = ? FOR UPDATE" key]))
                            limit    (min chunk-size free budget)
                            ids      (mapv :id (db/exec! conn [sql:get-fonts threshold after after limit]))
                            ;; Lock only the variant to recheck expiry and skip
                            ;; busy variants. Team and membership are hints;
                            ;; the purge worker checks their state under locks.
                            rows     (when (seq ids)
                                       (->> (db/exec! conn [sql:lock-fonts (db/create-array conn "uuid" ids) threshold])
                                            (get-eligible-fonts cfg)))
                            more     (= limit (count ids))
                            last-id  (when more (peek ids))
                            admitted (reduce (fn [total {:keys [id team-id]}]
                                               (if (purge-queue/submit-hierarchy
                                                    cfg :team-font-variant id
                                                    {:team-id team-id :font-variant-id id
                                                     :reason {:version 1 :root {:type :font-variant :id id}}})
                                                 (inc total)
                                                 total))
                                             0
                                             rows)]
                        (db/exec-one! conn ["UPDATE purge_discovery_cursor SET after_at = ?, after_id = ?
                                             WHERE object_type = ?"
                                            (when last-id (ct/now)) last-id key])
                        {:more more :scanned (count ids) :admitted admitted})))))
    (catch Throwable cause
      (l/err :hint "error on font variant admission, retrying on the next run"
             :cause cause)
      nil)))

(defn- execute
  [cfg chunk-size]
  ;; Commit the cursor with admission. Later sweeps retry skipped locks and
  ;; failed jobs. A full queue leaves the cursor where it was.
  (let [threshold (ct/now)]
    (loop [budget 128
           total  0]
      (let [{:keys [more scanned admitted]} (schedule-page cfg threshold chunk-size budget)
            remaining                       (- budget (or scanned 0))
            total                           (+ total (or admitted 0))]
        (jobs/heartbeat cfg)
        (if (and more (pos? remaining))
          (recur remaining total)
          {:admitted total})))))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}
                [:chunk-size {:optional true} [:int {:min 1 :max 100}]]]]
    {::jobs/name :font-variant-purge-scheduler
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:admitted :int]]
     ::jobs/handler (fn [_ {:keys [chunk-size] :or {chunk-size 100}}]
                      (execute cfg chunk-size))}))
