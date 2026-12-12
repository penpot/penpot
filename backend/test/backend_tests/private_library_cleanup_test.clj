;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.private-library-cleanup-test
  (:require
   [app.db :as db]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- run-cleanup
  []
  (db/run! th/*pool*
           (fn [{:keys [::db/conn]}]
             (with-open [stmt (.createStatement conn)]
               (try
                 (.execute stmt (slurp "scripts/cleanup-private-library-links.sql"))
                 (catch Exception cause
                   (.execute stmt "ROLLBACK")
                   (throw cause)))))))

(defn- insert-link
  [file-id library-id]
  (let [link {:file-id file-id :library-file-id library-id}]
    (th/db-insert! :file-library-rel link)
    (th/db-insert! :file-library-sync link)
    link))

(t/deftest cleanup-removes-only-private-destinations-and-is-repeatable
  (let [profile   (th/create-profile* 1)
        opts      {:profile-id (:id profile) :project-id (:default-project-id profile)}
        consumer  (th/create-file* 1 opts)
        private   (th/create-file* 2 opts)
        published (th/create-file* 3 (assoc opts :is-shared true))
        incoming  (insert-link (:id consumer) (:id private))
        outgoing  (insert-link (:id private) (:id published))
        before    (th/db-get :file {:id (:id consumer)})]
    (run-cleanup)
    (t/is (nil? (th/db-get :file-library-rel incoming)))
    (t/is (nil? (th/db-get :file-library-sync incoming)))
    (t/is (some? (th/db-get :file-library-rel outgoing)))
    (t/is (some? (th/db-get :file-library-sync outgoing)))
    (t/is (= (select-keys before [:revn :vern :modified-at])
             (select-keys (th/db-get :file {:id (:id consumer)})
                          [:revn :vern :modified-at])))
    (t/is (= (seq (:data before))
             (seq (:data (th/db-get :file {:id (:id consumer)})))))
    (run-cleanup)
    (t/is (nil? (th/db-get :file-library-rel incoming)))
    (t/is (some? (th/db-get :file-library-sync outgoing)))))

(t/deftest cleanup-rechecks-publication-before-deleting
  (let [profile  (th/create-profile* 1)
        opts     {:profile-id (:id profile) :project-id (:default-project-id profile)}
        consumer (th/create-file* 1 opts)
        library  (th/create-file* 2 opts)
        link     (insert-link (:id consumer) (:id library))]
    (th/db-update! :file {:is-shared true} {:id (:id library)})
    (run-cleanup)
    (t/is (some? (th/db-get :file-library-rel link)))
    (t/is (some? (th/db-get :file-library-sync link)))))

(t/deftest cleanup-fails-safely-when-a-writer-holds-a-lock
  (let [profile  (th/create-profile* 1)
        opts     {:profile-id (:id profile) :project-id (:default-project-id profile)}
        consumer (th/create-file* 1 opts)
        library  (th/create-file* 2 opts)
        link     (insert-link (:id consumer) (:id library))]
    (db/tx-run! th/*pool*
                (fn [{:keys [::db/conn]}]
                  (db/exec! conn ["UPDATE file SET is_shared = false WHERE id = ?" (:id library)])
                  (t/is (thrown? Exception (run-cleanup)))))
    (t/is (some? (th/db-get :file-library-rel link)))
    (t/is (some? (th/db-get :file-library-sync link)))
    (run-cleanup)
    (t/is (nil? (th/db-get :file-library-rel link)))
    (t/is (nil? (th/db-get :file-library-sync link)))))

(t/deftest cleanup-rolls-back-sync-when-relation-delete-fails
  (let [profile  (th/create-profile* 1)
        opts     {:profile-id (:id profile) :project-id (:default-project-id profile)}
        consumer (th/create-file* 1 opts)
        library  (th/create-file* 2 opts)
        link     (insert-link (:id consumer) (:id library))]
    (db/exec! th/*pool* ["CREATE FUNCTION test_reject_private_link_delete() RETURNS trigger
                         LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'test failure'; END $$"])
    (try
      (db/exec! th/*pool* ["CREATE TRIGGER test_reject_private_link_delete
                            BEFORE DELETE ON file_library_rel FOR EACH ROW
                            EXECUTE FUNCTION test_reject_private_link_delete()"])
      (t/is (thrown? Exception (run-cleanup)))
      (t/is (some? (th/db-get :file-library-rel link)))
      (t/is (some? (th/db-get :file-library-sync link)))
      (finally
        (db/exec! th/*pool* ["DROP TRIGGER IF EXISTS test_reject_private_link_delete ON file_library_rel"])
        (db/exec! th/*pool* ["DROP FUNCTION test_reject_private_link_delete()"])))))
