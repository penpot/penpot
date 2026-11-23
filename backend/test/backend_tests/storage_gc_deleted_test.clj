;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.storage-gc-deleted-test
  (:require
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.metrics :as mtx]
   [app.metrics.definition :as-alias mdef]
   [app.storage :as sto]
   [app.storage.impl :as impl]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.fs :as fs])
  (:import
   (io.prometheus.client
    Counter
    Counter$Child)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

;; The GC processes the pending objects in chunks of 25 (see `clean-deleted`), so
;; a chunk boundary is what separates a blocked object from the objects of the
;; next chunk.

(def ^:private chunk-size 25)

(defn- put-object!
  "Puts a tiny object in storage and returns it."
  [deleted-at]
  (let [sobject (sto/put-object! (::sto/storage th/*system*)
                                 {::sto/content (sto/content "sobject")
                                  :content-type "text/plain"
                                  :bucket "file-media-object"})]
    (th/db-update! :storage-object {:deleted-at deleted-at} {:id (:id sobject)})
    sobject))

(defn- blocked-object!
  "Puts an object that cannot be deleted because a `file_media_object` points
  at it as its thumbnail (a `NO ACTION` foreign key)."
  [file-id]
  (let [media   (sto/put-object! (::sto/storage th/*system*)
                                 {::sto/content (sto/content "media")
                                  :content-type "text/plain"
                                  :bucket "file-media-object"})
        blocked (put-object! (ct/in-past "30m"))]

    (th/db-insert! :file-media-object
                   {:id (uuid/next)
                    :file-id file-id
                    :is-local true
                    :name "sample"
                    :media-id (:id media)
                    :thumbnail-id (:id blocked)
                    :width 100
                    :height 100
                    :mtype "image/svg+xml"})

    blocked))

(defn- find-object
  [id]
  (th/db-get :storage-object {:id id} {::db/remove-deleted false}))

(defn- blob-exists?
  [object]
  (fs/exists? (sto/get-object-path (::sto/storage th/*system*) object)))

(defn- get-deleted-counter
  [backend]
  (let [metrics   (mtx/instance th/*system*)
        collector (mtx/get-collector metrics :storage-gc-deleted-objects)
        instance  (::mdef/instance collector)]
    (.get ^Counter$Child (.labels ^Counter instance (into-array String [(name backend)])))))

(t/deftest deletes-the-pending-objects
  (let [objects (mapv (fn [_] (put-object! (ct/in-past "10m"))) (range 3))
        result  (th/run-task! :storage-gc-deleted {})]

    (t/is (= 3 (:deleted result)))

    (doseq [sobject objects]
      (t/is (nil? (find-object (:id sobject)))))))

(t/deftest blocked-chunk-does-not-stop-the-run
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})

        ;; The blocked object goes first in `deleted_at` order, so it lands in
        ;; the first chunk, together with the objects that fill it up. The last
        ;; object of the batch lands in the next chunk: it is the one that
        ;; proves the run kept going after the failure.
        blocked (blocked-object! (:id file))
        _       (mapv (fn [_] (put-object! (ct/in-past "20m"))) (range (dec chunk-size)))
        last-id (:id (put-object! (ct/in-past "5m")))

        result  (th/run-task! :storage-gc-deleted {})]

    (t/testing "the run finishes and only the object of the second chunk is deleted"
      (t/is (= 1 (:deleted result))))

    (t/testing "the blocked object is still pending"
      (t/is (some? (find-object (:id blocked)))))

    (t/testing "the object of the next chunk is gone"
      (t/is (nil? (find-object last-id))))))

(t/deftest failed-batch-is-not-visited-again-in-the-same-run
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})

        ;; A full first batch of deletable objects.
        batch1  (mapv (fn [_] (put-object! (ct/in-past "30m"))) (range chunk-size))

        ;; The blocked object leads a second full batch, in `deleted_at` order
        ;; after the first one: the whole batch fails and must be skipped, and
        ;; the cursor must not come back to any of its objects.
        blocked (blocked-object! (:id file))
        fillers (mapv (fn [_] (put-object! (ct/in-past "20m"))) (range (dec chunk-size)))

        ;; Objects after the failed batch: the next read batch starts right
        ;; after the `(deleted_at, id)` of the last row of the failed one.
        batch3  (mapv (fn [_] (put-object! (ct/in-past "5m"))) (range 5))

        result  (th/run-task! :storage-gc-deleted {})]

    (t/testing "the first and the last batches are fully deleted"
      (t/is (= (+ (count batch1) (count batch3)) (:deleted result))))

    (t/testing "the objects of the first batch are gone"
      (t/is (every? #(nil? (find-object (:id %))) batch1)))

    (t/testing "the objects of the failed batch are still pending"
      (t/is (some? (find-object (:id blocked))))
      (t/is (every? #(some? (find-object (:id %))) fillers)))

    (t/testing "the objects after the failed batch are gone"
      (t/is (every? #(nil? (find-object (:id %))) batch3)))))

(t/deftest physical-failure-rolls-back-the-chunk-and-continues
  "Pins the chunk rollback semantics: the physical delete of the first
  chunk fails (mocked) after its rows were already deleted inside the
  transaction, so the transaction must roll back (the rows stay pending)
  while the run skips the failed chunk and deletes the rest."
  (let [;; A full first chunk of deletable objects, older in
        ;; `deleted_at` order than the rest, so the failing physical
        ;; delete hits exactly this chunk.
        old     (mapv (fn [_] (put-object! (ct/in-past "30m"))) (range chunk-size))
        recent  (mapv (fn [_] (put-object! (ct/in-past "5m"))) (range 5))

        failing (atom true)
        orig    impl/del-objects-in-bulk
        result  (with-redefs [impl/del-objects-in-bulk
                              (fn [backend ids]
                                (if @failing
                                  (do (reset! failing false)
                                      (throw (ex-info "simulated backend failure" {})))
                                  (orig backend ids)))]
                  (th/run-task! :storage-gc-deleted {}))]

    (t/testing "the run finishes and only the objects after the failed chunk are deleted"
      (t/is (= (count recent) (:deleted result))))

    (t/testing "the objects of the failed chunk are still pending"
      (t/is (every? #(some? (find-object (:id %))) old)))

    (t/testing "the objects after the failed chunk are gone"
      (t/is (every? #(nil? (find-object (:id %))) recent)))))

(t/deftest partial-physical-deletion-keeps-the-whole-chunk-for-a-later-pass
  (let [chunk     (mapv (fn [_] (put-object! (ct/in-past "30m"))) (range chunk-size))
        failed    (first chunk)
        failed-id (:id failed)
        later     (put-object! (ct/in-past "5m"))
        backend   (:backend failed)
        before    (get-deleted-counter backend)
        delete    impl/del-objects-in-bulk]
    (t/is (every? blob-exists? chunk))

    (with-redefs [impl/del-objects-in-bulk
                  (fn [backend ids]
                    (if (contains? ids failed-id)
                      (conj (delete backend (disj ids failed-id)) failed-id)
                      (delete backend ids)))]
      (t/is (= {:deleted 1} (th/run-task! :storage-gc-deleted {}))))

    (t/is (every? (comp :deleted-at find-object :id) chunk))
    (t/is (blob-exists? failed))
    (t/is (not-any? blob-exists? (rest chunk)))
    (t/is (nil? (find-object (:id later))))
    (t/is (not (blob-exists? later)))
    (t/is (= 1.0 (- (get-deleted-counter backend) before)))

    ;; The rest of the first chunk is already missing from storage.
    (t/is (= {:deleted chunk-size} (th/run-task! :storage-gc-deleted {})))
    (t/is (not-any? (comp find-object :id) chunk))
    (t/is (not (blob-exists? failed)))
    (t/is (= (double (inc chunk-size)) (- (get-deleted-counter backend) before)))))

(t/deftest deleted-gc-skips-an-object-locked-by-another-transaction
  (let [locked (put-object! (ct/in-past "30m"))
        free   (put-object! (ct/in-past "5m"))]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM storage_object WHERE id = ? FOR UPDATE" (:id locked)])
                  (t/is (= {:deleted 1} (th/run-task! :storage-gc-deleted {})))
                  (t/is (some? (find-object (:id locked))))
                  (t/is (blob-exists? locked))
                  (t/is (nil? (find-object (:id free))))))
    (t/is (= {:deleted 1} (th/run-task! :storage-gc-deleted {})))
    (t/is (nil? (find-object (:id locked))))
    (t/is (not (blob-exists? locked)))))

(defn- blocked-by-file-data!
  "Puts an object referenced by a `file_data` row, so the `NO ACTION`
  foreign key of `storage_object_id` refuses the physical delete."
  [file-id]
  (let [blocked (put-object! (ct/in-past "30m"))]
    ;; `main` always carries `id = file_id`: point the real row at the object
    ;; instead of inventing a second main row.
    (th/db-update! :file-data
                   {:backend "storage"
                    :data nil
                    :storage-object-id (:id blocked)}
                   {:file-id file-id :id file-id})
    blocked))

(def ^:private blocked-chunk-hint
  "chunk deletion blocked by a live reference; fix the reference and let the next run reclaim the chunk")

(defn- blocked-chunk-log
  "The first captured error record with the blocked-chunk hint, waiting for it
  because logging is asynchronous."
  [records]
  (let [deadline (+ (System/currentTimeMillis) 30000)]
    (loop []
      (let [record (first (filter (fn [record]
                                    (and (= :error (::l/level record))
                                         (= blocked-chunk-hint
                                            (get (::l/props record) :hint))))
                                  @records))]
        (cond
          record record
          (> (System/currentTimeMillis) deadline) nil
          :else (do (Thread/sleep 10) (recur)))))))

(t/deftest file-data-reference-blocks-its-chunk
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})

        ;; The blocked object goes first in `deleted_at` order, so it lands in
        ;; the first chunk with the objects that fill it up. The last object
        ;; lands in the next chunk: it proves the run kept going.
        blocked (blocked-by-file-data! (:id file))
        others  (mapv (fn [_] (put-object! (ct/in-past "20m"))) (range (dec chunk-size)))
        last-id (:id (put-object! (ct/in-past "5m")))

        records (atom [])
        _       (add-watch l/log-record ::capture
                           (fn [_ _ _ record] (swap! records conj record)))
        result  (try
                  (th/run-task! :storage-gc-deleted {})
                  (finally
                    (remove-watch l/log-record ::capture)))]

    (t/testing "the run finishes and only the object of the second chunk is deleted"
      (t/is (= 1 (:deleted result))))

    (t/testing "the object referenced by the file data row is still alive"
      (t/is (some? (find-object (:id blocked))))
      (t/is (blob-exists? blocked)))

    (t/testing "the other objects of the failed chunk are still alive"
      (t/is (every? #(some? (find-object (:id %))) others)))

    (t/testing "the blocked chunk names the constraint that blocks it"
      (let [record (blocked-chunk-log records)]
        (t/is (some? record))
        (t/is (= "file_data_storage_object_id_fkey"
                 (get (::l/props record) :constraint)))
        (t/is (= "file_data" (get (::l/props record) :table)))))

    (t/testing "the object of the next chunk is gone"
      (t/is (nil? (find-object last-id))))))
