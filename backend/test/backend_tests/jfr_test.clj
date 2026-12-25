;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.jfr-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.features.jfr :as jfr]
   [app.storage.tmp :as tmp]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.fs :as fs]
   [integrant.core :as ig])
  (:import
   java.io.IOException
   java.nio.file.attribute.FileAttribute
   java.nio.file.attribute.PosixFilePermissions
   java.nio.file.Files
   java.nio.file.Path
   jdk.jfr.consumer.RecordingFile))

(def ^:dynamic *service* nil)

(defn- with-jfr
  [run]
  (let [root (Files/createTempDirectory
              "penpot-jfr-test-"
              (into-array FileAttribute [(PosixFilePermissions/asFileAttribute
                                          (PosixFilePermissions/fromString "rwx------"))]))]
    (try
      (with-redefs [cf/flags (conj cf/flags :admin-jfr)
                    cf/audit-persist? true
                    tmp/schedule-deletion (constantly true)]
        (let [service (ig/init-key ::jfr/service {:dir (str root)})]
          (try
            (t/is (some? service))
            (binding [*service* service]
              (run))
            (finally
              (ig/halt-key! ::jfr/service service)))))
      (finally
        (with-open [entries (Files/newDirectoryStream root)]
          (doseq [^Path file entries]
            (Files/deleteIfExists file)))
        (Files/delete root)))))

(t/use-fixtures :each with-jfr)

(defn- status
  [{:keys [instance-id recording-id]}]
  (jfr/get-status *service* instance-id recording-id))

(defn- await-finished
  [record]
  (let [deadline (+ (System/nanoTime) 10000000000)]
    (loop []
      (let [{:keys [status] :as result} (status record)]
        (cond
          (#{:ready :failed} status)
          result

          (< (System/nanoTime) deadline)
          (do (Thread/sleep 25) (recur))

          :else
          (throw (ex-info "JFR did not finish within the test deadline" {:status status})))))))

(defn- error-code
  [f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo cause
      (th/ex-code cause))))

(t/deftest recording-stops-and-queues-the-completed-artifact
  (let [scheduled (promise)]
    (with-redefs [tmp/schedule-deletion (fn [path ttl]
                                          (deliver scheduled [path ttl])
                                          true)]
      (let [record          (jfr/start *service* 1 identity)
            result          (await-finished record)
            [^Path path ttl] (deref scheduled 1000 nil)]
        (t/is (= :ready (:status result)))
        (t/is (= (ct/duration "1h") ttl))
        (t/is (pos? (:size-bytes result)))
        (with-open [recording (RecordingFile. path)]
          (t/is (.hasMoreEvents recording)))
        (t/is (= result (status record)))))))

(t/deftest a-second-start-cannot-replace-the-running-recording
  (let [started (jfr/start *service* 10 identity)]
    (t/is (= :jfr-capacity-exceeded
             (error-code #(jfr/start *service* 1 identity))))
    (t/is (= :recording (:status (status started))))))

(t/deftest looking-up-a-capture-does-not-extend-its-expiry
  (let [record (jfr/start *service* 1 identity)
        ready  (await-finished record)]
    (t/is (= :ready (:status ready)))
    (with-redefs [ct/now (constantly (:expires-at ready))]
      (t/is (= :jfr-recording-not-found (error-code #(status record)))))))

(t/deftest lookup-checks-instance-before-recording-id
  (t/is (= :jfr-instance-mismatch
           (error-code #(jfr/get-status *service* (uuid/next) (uuid/next))))))

(t/deftest failed-start-audit-does-not-occupy-the-recording-slot
  (t/is (thrown-with-msg? IllegalStateException #"audit unavailable"
                          (jfr/start *service* 10 (fn [_]
                                                    (throw (IllegalStateException. "audit unavailable"))))))
  (t/is (= :recording (:status (jfr/start *service* 10 identity)))))

(t/deftest completed-artifact-is-not-downloadable-if-deletion-cannot-be-queued
  (with-redefs [tmp/schedule-deletion (constantly false)]
    (let [{:keys [instance-id recording-id] :as record} (jfr/start *service* 1 identity)
          result (await-finished record)]
      (t/is (= :failed (:status result)))
      (t/is (= :jfr-cleanup-unavailable (:failure-code result)))
      (t/is (= :jfr-recording-not-ready
               (error-code #(jfr/open-download *service* instance-id recording-id)))))))

(t/deftest download-does-not-follow-a-symbolic-link
  (let [{:keys [instance-id recording-id] :as record} (jfr/start *service* 1 identity)
        result (await-finished record)
        path   (fs/join (:root *service*) (str "capture-" recording-id ".jfr"))
        target (fs/join (:root *service*) "other.jfr")]
    (t/is (= :ready (:status result)))
    (fs/move path target #{:atomic})
    (try
      (fs/create-symlink path target)
      (t/is (thrown? IOException
                     (let [{:keys [release]} (jfr/open-download *service* instance-id recording-id)]
                       (release))))
      (finally
        (fs/delete target {:recursive? false})))))

(t/deftest download-reports-a-missing-artifact
  (let [{:keys [instance-id recording-id] :as record} (jfr/start *service* 1 identity)
        result (await-finished record)]
    (t/is (= :ready (:status result)))
    (fs/delete (fs/join (:root *service*) (str "capture-" recording-id ".jfr"))
               {:recursive? false})
    (t/is (= :jfr-recording-not-found
             (error-code #(jfr/open-download *service* instance-id recording-id))))))
