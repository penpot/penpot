;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.hard-delete-audit-test
  (:require
   [app.common.time :as ct]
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

(t/deftest deletion-source-is-stored-with-the-event-and-excluded-from-telemetry
  (let [{:keys [id default-project-id]} (th/create-profile* 1)
        file-id                        (:id (th/create-file* 1 {:profile-id id :project-id default-project-id}))
        deletion-source                {:type :file :id file-id}]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (th/with-audit-config #{:nexus :telemetry}
      [audit/submit real-submit]
      (t/is (= {:admitted 1} (th/run-task! :purge-file-scheduler)))
      (t/is (empty? (get-events)))
      (let [job (th/db-get :job {:name "purge-file" :label (str "file:" file-id)})]
        (t/is (= {:deleted true} (:result (th/execute-job th/*system* job)))))
      (let [[event shadow :as events] (get-events)]
        (t/is (= 2 (count events)))
        (t/is (= "backend" (:source event)))
        (t/is (= "command" (:type event)))
        (t/is (= {:objects {:file-ids [file-id]} :deletion-source deletion-source} (:props event)))
        (t/is (= {:triggered-by "purge-file"} (:context event)))
        (t/is (= "telemetry:backend" (:source shadow)))
        (t/is (= {} (:props shadow)))
        (t/is (= {} (:context shadow)))))))

(t/deftest losing-the-attempt-keeps-the-delete-and-both-audit-rows-without-settling-the-job
  (let [{:keys [id default-project-id]} (th/create-profile* 1)
        file-id                        (:id (th/create-file* 1 {:profile-id id :project-id default-project-id}))]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (th/run-task! :purge-file-scheduler)
    (let [job (th/db-get :job {:name "purge-file" :label (str "file:" file-id)})]
      (th/with-audit-config #{:nexus :telemetry}
        [audit/submit (fn [cfg event]
                        (real-submit cfg event)
                        (th/db-update! :job {:status "aborted"} {:id (:id job)}))]
        (t/is (= "aborted" (:status (th/execute-job th/*system* job)))))
      (t/is (empty? (th/db-query :job-event {:job-id (:id job) :kind "end"})))
      (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false})))
      (t/is (= ["backend" "telemetry:backend"] (mapv :source (get-events)))))))

(t/deftest audit-failure-rolls-back-the-delete-and-both-audit-rows
  (let [{:keys [id default-project-id]} (th/create-profile* 1)
        file-id                        (:id (th/create-file* 1 {:profile-id id :project-id default-project-id}))]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (th/run-task! :purge-file-scheduler)
    (let [job (th/db-get :job {:name "purge-file" :label (str "file:" file-id)})]
      (th/with-audit-config #{:nexus :telemetry}
        [audit/submit (fn [cfg event]
                        (real-submit cfg event)
                        (throw (ex-info "audit unavailable" {})))]
        (t/is (= "retry" (:status (th/execute-job th/*system* job)))))
      (t/is (some? (:deleted-at (th/db-get :file {:id file-id} {::db/remove-deleted false}))))
      (t/is (empty? (get-events))))))
