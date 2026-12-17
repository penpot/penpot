;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.jfr
  (:require
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.storage.tmp :as tmp]
   [integrant.core :as ig])
  (:import
   java.io.Closeable
   java.io.IOException
   java.nio.channels.FileChannel
   java.nio.file.attribute.PosixFilePermissions
   java.nio.file.CopyOption
   java.nio.file.Files
   java.nio.file.LinkOption
   java.nio.file.NoSuchFileException
   java.nio.file.OpenOption
   java.nio.file.Path
   java.nio.file.StandardCopyOption
   java.nio.file.StandardOpenOption
   java.time.Duration
   java.util.concurrent.ScheduledThreadPoolExecutor
   java.util.concurrent.TimeUnit
   jdk.jfr.Configuration
   jdk.jfr.FlightRecorder
   jdk.jfr.Recording
   jdk.jfr.RecordingState))

(defonce ^:private instance-id (uuid/next))
(defonce ^:private service-owner (atom nil))
(def ^:private recording-target (* 64 1024 1024))
(def ^:private max-artifact-size (* 128 1024 1024))
(def ^:private artifact-ttl (ct/duration "1h"))
(def ^:private max-artifacts 2)
(def ^:private private-permissions (PosixFilePermissions/fromString "rwx------"))
(def ^:private no-follow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private artifact-name
  #"capture-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\.(?:jfr|part)")

(defn- clean-path
  [^Path path]
  (try
    (Files/deleteIfExists path)
    true
    (catch IOException _
      (l/warn :hint "unable to delete a local jfr artifact")
      false)))

(defn- validate-root
  [dir]
  (when-not (string? dir)
    (throw (IllegalArgumentException. "JFR requires a private local directory")))
  (let [path (.normalize (Path/of ^String dir (make-array String 0)))]
    (when-not (and (.isAbsolute path)
                   (Files/isDirectory path no-follow)
                   (= path (.toRealPath path (make-array LinkOption 0)))
                   (= private-permissions (Files/getPosixFilePermissions path no-follow))
                   (Files/isWritable path))
      (throw (IllegalArgumentException. "JFR requires a writable, private directory without symlinks")))
    path))

(defn- delete-orphans
  [^Path root]
  ;; The lock excludes other service instances using this directory. Never
  ;; descend into unknown entries or touch the JVM's own chunk repository.
  (with-open [entries (Files/newDirectoryStream root)]
    (doseq [^Path path entries
            :when (re-matches artifact-name (str (.getFileName path)))]
      (when (and (not (Files/isDirectory path no-follow))
                 (not (clean-path path)))
        (throw (IOException. "Unable to clean prior JFR artifacts"))))))

(defn- get-artifact-path
  ^Path [service id suffix]
  (.resolve ^Path (:root service) (str "capture-" id suffix)))

(defn- expired?
  [{:keys [expires-at]}]
  (and (some? expires-at) (not (ct/is-after? expires-at (ct/now)))))

(defn- reap
  [{:keys [state]}]
  (doseq [[id {:keys [path partial] :as record}] (:records @state)
          :when (and (expired? record) (not= id (:download @state)))]
    (when (and (or (nil? path) (clean-path path))
               (or (nil? partial) (clean-path partial)))
      (swap! state update :records dissoc id))))

(defn- finalize-recording
  [{:keys [state] :as service} id ^Recording recording]
  (let [part       (get-artifact-path service id ".part")
        target     (get-artifact-path service id ".jfr")
        failure    (fn [code]
                     (clean-path part)
                     {:status :failed :failure-code code :partial part :path target})
        result     (try
                     (swap! state assoc-in [:records id :status] :finalizing)
                     (try
                       (.dump recording part)
                       (let [size (Files/size part)]
                         (if (<= 1 size max-artifact-size)
                           (do
                             (Files/move part target (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
                             (if (tmp/schedule-deletion target artifact-ttl)
                               {:status :ready :size-bytes size :path target}
                               (failure :jfr-cleanup-unavailable)))
                           (failure :jfr-artifact-too-large)))
                       (catch Exception _
                         (l/warn :hint "unable to finalize a local jfr recording")
                         (failure :jfr-finalization-failed)))
                     (finally
                       (try
                         (.close recording)
                         (finally
                           (swap! state dissoc :active)))))
        ready?     (= :ready (:status result))
        expires-at (ct/in-future (if ready? artifact-ttl (ct/duration "1m")))]
    (when (and (not ready?) (:path result))
      (clean-path (:path result)))
    (swap! state update-in [:records id] merge
           (assoc result :expires-at expires-at))))

(defn- maintain
  [{:keys [state] :as service}]
  (locking state
    (when-not (:closed @state)
      (let [{:keys [id recording]} (:active @state)]
        (when (and recording (= RecordingState/STOPPED (.getState ^Recording recording)))
          (finalize-recording service id recording)))
      (reap service))))

(defn- init-service
  [dir]
  (when-not (FlightRecorder/isAvailable)
    (throw (IllegalStateException. "JFR is unavailable on this JVM")))
  (let [root          (validate-root dir)
        configuration (Configuration/getConfiguration "default")
        lock-path     (.resolve root ".penpot-jfr.lock")
        channel       (FileChannel/open lock-path
                                        (into-array OpenOption [StandardOpenOption/CREATE
                                                                StandardOpenOption/WRITE
                                                                LinkOption/NOFOLLOW_LINKS]))]
    (try
      (when-not (compare-and-set! service-owner nil channel)
        (throw (IllegalStateException. "This JVM already has a JFR service")))
      (when-not (.tryLock channel)
        (throw (IllegalStateException. "The JFR directory is already in use")))
      (delete-orphans root)
      (let [executor (doto (ScheduledThreadPoolExecutor. 2 (.factory (.name (Thread/ofVirtual) "penpot/jfr-" 0)))
                       (.setRemoveOnCancelPolicy true))
            service  {:root root
                      :channel channel
                      :configuration configuration
                      :executor executor
                      :instance-id instance-id
                      :state (atom {:records {}})}]
        (try
          (.scheduleWithFixedDelay executor ^Runnable #(try
                                                         (maintain service)
                                                         (catch Exception _
                                                           (l/warn :hint "jfr maintenance failed")))
                                   250 250 TimeUnit/MILLISECONDS)
          service
          (catch Throwable cause
            (.shutdownNow executor)
            (throw cause))))
      (catch Throwable cause
        (try
          (.close channel)
          (finally
            (compare-and-set! service-owner channel nil)))
        (throw cause)))))

(defmethod ig/init-key ::service
  [_ {:keys [dir]}]
  (when (contains? cf/flags :admin-jfr)
    (if-not cf/audit-persist?
      (l/warn :hint "admin jfr requires persistent audit events")
      (try
        (init-service dir)
        (catch Exception _
          (l/warn :hint "admin jfr is unavailable; check the runtime and private local directory"))))))

(defn- remove-active
  [{:keys [state]} id]
  (when (= id (get-in @state [:active :id]))
    (let [^Recording recording (get-in @state [:active :recording])]
      (try
        (.close recording)
        (finally
          (swap! state (fn [state] (-> state
                                       (dissoc :active)
                                       (update :records dissoc id)))))))))

(defmethod ig/halt-key! ::service
  [_ {:keys [^ScheduledThreadPoolExecutor executor ^FileChannel channel state] :as service}]
  (when executor
    (.shutdownNow executor)
    (try
      (locking state
        (swap! state assoc :closed true)
        (when-let [id (get-in @state [:active :id])]
          (remove-active service id))
        (when-let [^Closeable stream (:download-stream @state)]
          (.close stream))
        (doseq [{:keys [path partial]} (vals (:records @state))]
          (when path (clean-path path))
          (when partial (clean-path partial))))
      (finally
        (try
          (.close channel)
          (finally
            (compare-and-set! service-owner channel nil)))))))

(defn- public-status
  [record]
  (select-keys record [:instance-id :recording-id :status :started-at :ends-at
                       :expires-at :size-bytes :failure-code]))

(defn start
  "Reserve and start one recording. If on-start fails (e.g. audit), discard it."
  [{:keys [state root ^Configuration configuration instance-id] :as service} duration-seconds on-start]
  (locking state
    (reap service)
    (when (or (:closed @state)
              (:active @state)
              (>= (count (:records @state)) max-artifacts)
              (< (.getUsableSpace (Files/getFileStore root)) (+ max-artifact-size recording-target)))
      (ex/raise :type :restriction
                :code :jfr-capacity-exceeded
                :hint "this instance has no capacity for another jfr recording"))
    (let [id        (uuid/next)
          duration  (Duration/ofSeconds duration-seconds)
          recording (Recording. configuration)]
      (swap! state assoc :active {:id id :recording recording})
      (try
        (.setToDisk recording true)
        (.setDuration recording duration)
        (.setMaxSize recording recording-target)
        (.start recording)
        (let [now    (ct/now)
              record {:instance-id instance-id
                      :recording-id id
                      :started-at now
                      :ends-at (ct/plus now duration)
                      :status :recording}]
          (on-start record)
          (swap! state assoc-in [:records id] record)
          record)
        (catch Throwable cause
          (remove-active service id)
          (throw cause))))))

(defn- get-record
  [service instance id]
  (when-not (= instance (:instance-id service))
    (ex/raise :type :restriction
              :code :jfr-instance-mismatch
              :hint "the recording belongs to a different backend instance"))
  (let [state  @(:state service)
        record (get-in state [:records id])]
    (when (or (:closed state) (nil? record) (expired? record))
      (ex/raise :type :not-found
                :code :jfr-recording-not-found
                :hint "jfr recording not found"))
    record))

(defn get-status
  [service instance id]
  (public-status (get-record service instance id)))

(defn- get-ready
  [service instance id]
  (let [record (get-record service instance id)]
    (when-not (= :ready (:status record))
      (ex/raise :type :restriction
                :code :jfr-recording-not-ready
                :hint "jfr recording is not ready to download"))
    record))

(defn get-download-size
  [service instance id]
  (:size-bytes (get-ready service instance id)))

(defn open-download
  "Open a completed artifact and hold the sole download slot until released."
  [{:keys [state] :as service} instance id]
  (locking state
    (let [{:keys [^Path path size-bytes]} (get-ready service instance id)]
      (when (:download @state)
        (ex/raise :type :restriction
                  :code :jfr-capacity-exceeded
                  :hint "another jfr download is in progress"))
      (let [input    (try
                       (Files/newInputStream path (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))
                       (catch NoSuchFileException _
                         (ex/raise :type :not-found
                                   :code :jfr-recording-not-found
                                   :hint "jfr recording not found")))
            released (atom false)]
        (swap! state assoc :download id :download-stream input)
        {:input input
         :size-bytes size-bytes
         :release (fn []
                    (when (compare-and-set! released false true)
                      (try
                        (.close input)
                        (finally
                          (locking state
                            (swap! state dissoc :download :download-stream))))))}))))

(defn schedule-download-timeout
  [{:keys [^ScheduledThreadPoolExecutor executor]} abort]
  (.schedule executor ^Runnable abort 180 TimeUnit/SECONDS))
