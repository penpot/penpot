;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.deletion-model-test
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest markers-distinguish-types-with-the-same-id
  (let [id (uuid/next)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (model/record cfg :profile id)
                  (model/record cfg :team id)
                  (model/record cfg :project id)
                  (model/record cfg :file id)))
    (t/is (model/registered? th/*system* :profile id))
    (t/is (model/registered? th/*system* :team id))
    (t/is (model/registered? th/*system* :project id))
    (t/is (model/registered? th/*system* :file id))
    (t/is (not (model/registered? th/*system* :file (uuid/next))))))

(t/deftest record-is-idempotent-and-forget-is-scoped
  (let [id (uuid/next)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (model/record cfg :team id)
                  (model/record cfg :team id)
                  (model/record cfg :project id)
                  (t/is (= 1 (:total (db/exec-one! cfg ["SELECT count(*) AS total FROM root_only_deletion_marker WHERE object_type = 'team' AND object_id = ?" id]))))
                  (model/forget cfg :team id)
                  (model/forget cfg :team id)))
    (t/is (not (model/registered? th/*system* :team id)))
    (t/is (model/registered? th/*system* :project id))))

(t/deftest marker-cleanup-preserves-existing-deletion-order
  (let [id         (uuid/next)
        generation (uuid/next)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (orders/record-order cfg :file id {:generation generation :root-type :file :root-id id})
                  (model/record cfg :file id)
                  (model/forget cfg :file id)))
    (t/is (not (model/registered? th/*system* :file id)))
    (t/is (= generation (:generation (orders/get-deletion-order th/*system* :file id))))))

(t/deftest writes-rollback-with-the-caller
  (let [id (uuid/next)]
    (db/tx-run! (assoc th/*system* ::db/rollback true)
                (fn [cfg]
                  (model/record cfg :file id)
                  (t/is (model/registered? cfg :file id))))
    (t/is (not (model/registered? th/*system* :file id)))
    (db/tx-run! th/*system* #(model/record % :file id))
    (db/tx-run! (assoc th/*system* ::db/rollback true)
                (fn [cfg]
                  (model/forget cfg :file id)
                  (t/is (not (model/registered? cfg :file id)))))
    (t/is (model/registered? th/*system* :file id))))

(t/deftest unsupported-type-is-rejected
  (t/is (thrown? java.sql.SQLException
                 (db/tx-run! th/*system*
                             #(model/record % :snapshot (uuid/next))))))
