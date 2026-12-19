;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.file-purge-data-marker-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.tasks.purge-authorization :as authorization]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest file-root-authorization-rechecks-deadline-and-identity
  (let [profile (th/create-profile* 1)
        file (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)})
        file-id (:id file)
        params {:file-id file-id
                :reason {:version 1 :root {:type :file :id file-id}}}]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn] :as cfg}]
                  (db/update! cfg :file {:deleted-at (ct/in-past "1h")} {:id file-id})
                  (t/is (= file-id (:file-id (authorization/get-locked-authorization conn :file params))))
                  (t/is (nil? (authorization/get-locked-authorization conn :file
                                                                      (assoc-in params [:reason :root :id] (uuid/next)))))
                  (db/update! cfg :file {:deleted-at (ct/in-future "1h")} {:id file-id})
                  (t/is (nil? (authorization/get-locked-authorization conn :file params)))))))
