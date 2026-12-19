;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.hard-delete-audit-test
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.loggers.audit :as audit]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-submit audit/submit)

(defn- get-events
  []
  (mapv (fn [row]
          (-> row
              (update :props db/decode-transit-pgobject)
              (update :context db/decode-transit-pgobject)))
        (th/db-exec! ["SELECT * FROM audit_log WHERE name = 'hard-delete-objects' ORDER BY source"])))

(t/deftest reason-is-stored-with-the-event-and-excluded-from-telemetry
  (let [id     (uuid/next)
        root   (uuid/next)
        reason {:version 1 :root {:type :team :id root}}]
    (th/with-audit-config #{:nexus :telemetry}
      [audit/submit real-submit]
      (audit/submit-hard-delete-event th/*system* "purge-file" :file-ids [id] {:reason reason})
      (let [[event shadow :as events] (get-events)]
        (t/is (= 2 (count events)))
        (t/is (= "backend" (:source event)))
        (t/is (= "command" (:type event)))
        (t/is (= {:objects {:file-ids [id]} :reason reason} (:props event)))
        (t/is (= {:triggered-by "purge-file"} (:context event)))
        (t/is (= "telemetry:backend" (:source shadow)))
        (t/is (= {} (:props shadow)))
        (t/is (= {} (:context shadow)))))))

(t/deftest legacy-event-has-no-reason
  (let [id (uuid/next)]
    (th/with-audit-config #{:nexus}
      [audit/submit real-submit]
      (audit/submit-hard-delete-event th/*system* "objects-gc" :file-ids [id])
      (let [[event :as events] (get-events)]
        (t/is (= 1 (count events)))
        (t/is (= {:objects {:file-ids [id]}} (:props event)))
        (t/is (= {:triggered-by "objects-gc"} (:context event)))))))

(t/deftest nil-reason-is-omitted
  (let [id (uuid/next)]
    (th/with-audit-config #{:nexus}
      [audit/submit real-submit]
      (audit/submit-hard-delete-event th/*system* "purge-file" :file-ids [id] {:reason nil :other "ignored"})
      (let [[event :as events] (get-events)]
        (t/is (= 1 (count events)))
        (t/is (= {:objects {:file-ids [id]}} (:props event)))))))

(t/deftest rollback-discards-the-event
  (let [id     (uuid/next)
        reason {:version 1 :root {:type :file :id id}}]
    (th/with-audit-config #{:nexus :telemetry}
      [audit/submit real-submit]
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"rollback"
                              (db/tx-run! th/*system*
                                          (fn [cfg]
                                            (audit/submit-hard-delete-event cfg "purge-file" :file-ids [id] {:reason reason})
                                            (throw (ex-info "rollback" {}))))))
      (t/is (empty? (get-events))))))
