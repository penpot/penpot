;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-purge-checked-at-test
  (:require
   [app.db :as db]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [next.jdbc :as jdbc]))

(t/use-fixtures :once th/state-init)

(defn- apply-migration
  [conn]
  ((mg/resource "app/migrations/sql/0166-add-purge-checked-at.sql") conn))

(t/deftest fresh-order-table-gains-the-discovery-column
  (jdbc/with-transaction [conn th/*pool* {:rollback-only true}]
    (db/exec! conn ["CREATE TEMP TABLE object_deletion_order (id integer) ON COMMIT DROP"])
    (apply-migration conn)
    (db/exec! conn ["INSERT INTO object_deletion_order (id, purge_checked_at) VALUES (1, now())"])
    (t/is (= "timestamp with time zone"
             (:type (db/exec-one! conn ["SELECT pg_typeof(purge_checked_at)::text AS type
                                           FROM object_deletion_order WHERE id = 1"]))))))

(t/deftest legacy-discovery-column-and-its-values-survive-the-migration
  (jdbc/with-transaction [conn th/*pool* {:rollback-only true}]
    (db/exec! conn ["CREATE TEMP TABLE object_deletion_order (id integer, purge_checked_at timestamptz) ON COMMIT DROP"])
    (db/exec! conn ["INSERT INTO object_deletion_order VALUES (1, '2026-01-02 03:04:05+00')"])
    (apply-migration conn)
    (t/is (:preserved (db/exec-one! conn ["SELECT purge_checked_at = '2026-01-02 03:04:05+00'::timestamptz AS preserved
                                            FROM object_deletion_order WHERE id = 1"])))))
