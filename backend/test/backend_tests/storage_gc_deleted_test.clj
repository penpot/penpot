;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.storage-gc-deleted-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.metrics :as mtx]
   [app.metrics.definition :as-alias mdef]
   [app.storage :as sto]
   [app.storage.fs :as-alias sfs]
   [app.storage.gc-deleted :as gcd]
   [app.storage.impl :as impl]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.fs :as fs])
  (:import
   (io.prometheus.client Counter Counter$Child)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

;; The GC processes marked objects in chunks of 25 (see `clean-deleted`), so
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

(t/deftest deletes-the-marked-objects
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

(defn- get-deleted-object-count
  []
  (let [metrics   (::mtx/metrics th/*system*)
        collector (mtx/get-collector metrics :storage-gc-deleted-objects)
        instance  (::mdef/instance collector)]
    (.get ^Counter$Child (.labels ^Counter instance (into-array String ["fs"])))))

(t/deftest partial-blob-deletion-rolls-back-and-is-retried-on-the-next-run
  (let [storage (::sto/storage th/*system*)
        first   (mapv (fn [_] (put-object! (ct/in-past "30m"))) (range chunk-size))
        failed  (peek first)
        removed (pop first)
        later   (put-object! (ct/in-past "5m"))
        live    (put-object! nil)
        delete  impl/del-objects-in-bulk
        before  (get-deleted-object-count)]
    (th/db-update! :storage-object {:status "deleting"} {:id (:id failed)})
    (th/db-update! :storage-object {:status "deleting"} {:id (:id later)})
    (with-redefs [impl/del-objects-in-bulk
                  (fn [backend ids]
                    (if (contains? ids (:id failed))
                      (do
                        (delete backend (disj ids (:id failed)))
                        #{(:id failed)})
                      (delete backend ids)))]
      (t/is (= {:deleted 1} (th/run-task! :storage-gc-deleted))))
    (t/is (= (inc before) (get-deleted-object-count)))
    (t/is (= "deleting" (:status (find-object (:id failed)))))
    (t/is (sto/readable-object? storage failed))
    (t/is (every? #(find-object (:id %)) removed))
    (t/is (not-any? #(sto/readable-object? storage %) removed))
    (t/is (nil? (find-object (:id later))))
    (t/is (= {:deleted chunk-size} (th/run-task! :storage-gc-deleted)))
    (t/is (= (+ before 1 chunk-size) (get-deleted-object-count)))
    (t/is (not-any? #(find-object (:id %)) first))
    (t/is (not (sto/readable-object? storage failed)))
    (t/is (= "valid" (:status (find-object (:id live)))))
    (t/is (sto/readable-object? storage live))))

(t/deftest an-interrupt-flag-after-io-rolls-back-and-stops-the-sweep
  (let [storage (::sto/storage th/*system*)
        first   (mapv (fn [_] (put-object! (ct/in-past "30m"))) (range chunk-size))
        later   (put-object! (ct/in-past "5m"))
        delete  impl/del-objects-in-bulk
        before  (get-deleted-object-count)]
    (with-redefs [impl/del-objects-in-bulk
                  (fn [backend ids]
                    (let [failed (delete backend ids)]
                      (.interrupt (Thread/currentThread))
                      failed))]
      (try
        (t/is (thrown? InterruptedException (th/run-task! :storage-gc-deleted)))
        (finally
          (Thread/interrupted))))
    (t/is (= before (get-deleted-object-count)))
    (t/is (every? #(find-object (:id %)) first))
    (t/is (not-any? #(sto/readable-object? storage %) first))
    (t/is (some? (find-object (:id later))))
    (t/is (sto/readable-object? storage later))))

(t/deftest missing-filesystem-root-keeps-rows-for-retry
  (let [storage (::sto/storage th/*system*)
        object  (put-object! (ct/in-past "30m"))
        root    (fs/path (th/get-test-tmp-dir) (str "missing-storage-" (uuid/random)))
        broken  (assoc-in th/*system* [::sto/storage ::sto/backends :fs ::sfs/directory] (str root))]
    (th/db-update! :storage-object {:status "deleting"} {:id (:id object)})
    (t/is (= {:deleted 0} (gcd/execute-storage-gc-deleted broken)))
    (t/is (= "deleting" (:status (find-object (:id object)))))
    (t/is (sto/readable-object? storage object))
    (t/is (= {:deleted 1} (th/run-task! :storage-gc-deleted)))
    (t/is (nil? (find-object (:id object))))
    (t/is (not (sto/readable-object? storage object)))))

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

(t/deftest file-data-reference-blocks-physical-io-for-every-backend-in-the-chunk
  (let [storage (::sto/storage th/*system*)
        profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})

        ;; The first backend has no blocked rows, but must not delete any
        ;; blobs if the second backend's SQL delete fails.
        early   (put-object! (ct/in-past "40m"))
        _       (th/db-update! :storage-object {:backend "assets-fs"} {:id (:id early)})
        blocked (blocked-by-file-data! (:id file))
        others  (mapv (fn [_] (put-object! (ct/in-past "20m"))) (range (- chunk-size 2)))
        last-id (:id (put-object! (ct/in-past "5m")))

        result  (th/run-task! :storage-gc-deleted {})]

    (t/testing "the run finishes and only the object of the second chunk is deleted"
      (t/is (= 1 (:deleted result))))

    (t/testing "the object referenced by the file data row is still alive"
      (t/is (some? (find-object (:id blocked)))))

    (t/testing "the other objects of the failed chunk are still alive"
      (t/is (every? #(some? (find-object (:id %))) others)))

    (t/testing "no blob from the blocked chunk was removed"
      (t/is (some? (find-object (:id early))))
      (t/is (every? #(sto/readable-object? storage %) (conj others early blocked))))

    (t/testing "the object of the next chunk is gone"
      (t/is (nil? (find-object last-id))))))
