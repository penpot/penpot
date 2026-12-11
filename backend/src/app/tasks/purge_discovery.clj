;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-discovery
  "Bounded discovery only; candidates never authorize deletion."
  (:require
   [app.common.logging :as l]
   [app.db :as db]))

(def ^:private max-page-size 128)

(def ^:private tables
  {:profile "profile" :team "team" :project "project" :file "file"})

(defn get-page
  "Read due marks for one entity type. Entity tables are global, not tenant
   scoped. :next is valid only after every row has been processed; for partial
   processing resume from [(:deleted-at row) (:id row)] of the last processed
   row, or the input cursor if none was processed. A nil :next means wrap to nil
   on the next sweep. Concurrent changes behind a cursor require another sweep.
   Marker presence is a hint: lock the entity and recheck it before acting."
  [conn object-type after limit]
  (let [table (get tables object-type)]
    (when-not (and table (integer? limit) (<= 1 limit max-page-size)
                   (or (nil? after) (and (vector? after) (= 2 (count after))
                                         (some? (first after)) (uuid? (second after)))))
      (throw (ex-info "Invalid purge discovery arguments" {:object-type object-type :limit limit})))
    (let [[after-at after-id] after
          sql      (str "SELECT e.id, e.deleted_at, EXISTS (
                       SELECT 1 FROM root_only_deletion_marker AS m
                        WHERE m.object_type = ? AND m.object_id = e.id
                     ) AS root_only
                       FROM " table " AS e
                      WHERE e.deleted_at <= CURRENT_TIMESTAMP
                        AND (?::timestamptz IS NULL OR (e.deleted_at, e.id) > (?::timestamptz, ?::uuid))
                      ORDER BY e.deleted_at, e.id LIMIT ?")
          rows     (db/exec! conn [sql (name object-type) after-at after-at after-id limit])
          last-row (peek rows)]
      {:rows rows
       :next (when (= limit (count rows))
               [(:deleted-at last-row) (:id last-row)])})))

(defn scan
  "Rotate one bounded page in the caller's transaction. The cursor is a
   discovery hint, never authority to admit a purge job."
  [conn object-type]
  (db/exec-one! conn ["INSERT INTO purge_discovery_cursor (object_type) VALUES (?)
                       ON CONFLICT DO NOTHING" (name object-type)])
  (let [cursor  (db/exec-one! conn ["SELECT after_at, after_id FROM purge_discovery_cursor
                                     WHERE object_type = ? FOR UPDATE" (name object-type)])
        after   (when (:after-at cursor) [(:after-at cursor) (:after-id cursor)])
        page    (get-page conn object-type after 32)
        [at id] (:next page)
        roots   (count (filter :root-only (:rows page)))
        legacy  (mapv :id (remove :root-only (:rows page)))
        ordered (if (seq legacy)
                  (:total (db/exec-one! conn ["SELECT count(*) AS total FROM object_deletion_order
                                                WHERE object_type = ? AND object_id = ANY(?)"
                                              (name object-type) (db/create-array conn "uuid" legacy)]))
                  0)]
    (db/exec-one! conn ["UPDATE purge_discovery_cursor SET after_at = ?, after_id = ?
                         WHERE object_type = ?" at id (name object-type)])
    (when (seq (:rows page))
      (db/after-commit
       #(l/info :hint "purge discovery scanned due marks"
                :object-type object-type :root-only roots
                :legacy-without-order (- (count legacy) ordered)
                :legacy-with-order ordered)))
    (some? (:next page))))
