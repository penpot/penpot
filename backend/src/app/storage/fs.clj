;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.storage.fs
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.uri :as u]
   [app.storage :as-alias sto]
   [app.storage.impl :as impl]
   [app.storage.tmp :as tmp]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [datoteka.io :as io]
   [integrant.core :as ig])
  (:import
   java.io.InputStream
   java.io.OutputStream
   java.nio.file.AccessDeniedException
   java.nio.file.AtomicMoveNotSupportedException
   java.nio.file.attribute.BasicFileAttributes
   java.nio.file.CopyOption
   java.nio.file.Files
   java.nio.file.LinkOption
   java.nio.file.NoSuchFileException
   java.nio.file.NotDirectoryException
   java.nio.file.Path
   java.nio.file.StandardCopyOption))

(set! *warn-on-reflection* true)

;; --- BACKEND INIT

(defmethod ig/assert-key ::backend
  [_ params]
  ;; FIXME:  path (?)
  (assert (string? (::directory params))))

(defmethod ig/init-key ::backend
  [_ cfg]
  ;; Return a valid backend data structure only if all optional
  ;; parameters are provided.
  (when (string? (::directory cfg))
    (let [dir (fs/normalize (::directory cfg))]
      (assoc cfg
             ::sto/type :fs
             ::directory (str dir)
             ::uri (u/uri (str "file://" dir))))))

(def ^:private schema:backend
  [:map {:title "fs-backend"}
   [::directory :string]
   [::uri ::sm/uri]
   [::sto/type [:= :fs]]])

(sm/register! ::backend schema:backend)

(def ^:private valid-backend?
  (sm/validator schema:backend))

;; --- API IMPL

(defmethod impl/put-object :fs
  [backend {:keys [id] :as object} content]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (let [base (fs/path (::directory backend))
        path (fs/path (impl/id->path id))
        full (fs/normalize (fs/join base path))
        parent-dir (fs/parent full)]

    (when-not (fs/exists? parent-dir)
      (fs/create-dir parent-dir))

    ;; Create temp file in the same directory (same filesystem → atomic
    ;; move preserved) and register with cleanup queue (crashed-JVM files
    ;; are swept ~60min later).
    (let [tmp (tmp/tempfile :dir (str parent-dir)
                            :prefix (str (fs/name full) ".")
                            :suffix ".tmp"
                            :min-age "1h")]

      ;; Write to a temporary file in the same directory and atomically move
      ;; it into place, so a failed write never leaves a partial blob at the
      ;; final path.
      (try
        (with-open [^InputStream src (io/input-stream content)]
          (with-open [^OutputStream dst (io/output-stream tmp)]
            (io/copy src dst)))
        ;; ATOMIC_MOVE is POSIX-only; on non-POSIX filesystems (e.g. Windows)
        ;; this may throw FileAlreadyExistsException if the target exists.
        (try
          (Files/move ^Path tmp ^Path full
                      (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
          (catch AtomicMoveNotSupportedException _
            (Files/move ^Path tmp ^Path full
                        (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))
        (catch Throwable cause
          ;; Temp file cleanup is handled by the cleanup queue; just rethrow.
          (throw cause))))

    object))

(defmethod impl/exists-object? :fs
  [backend {:keys [id]}]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (let [^Path base (fs/path (::directory backend))
        ^Path path (fs/path (impl/id->path id))
        ^Path full (fs/normalize (fs/join base path))]
    (fs/exists? full)))

(defn- check-root-access
  [^Path base]
  (let [^"[Ljava.nio.file.LinkOption;" options (make-array LinkOption 0)
        ^BasicFileAttributes attrs             (Files/readAttributes base BasicFileAttributes options)]
    (when-not (.isDirectory attrs)
      (throw (NotDirectoryException. (str base))))
    (when-not (Files/isReadable base)
      (throw (AccessDeniedException. (str base))))))

(defmethod impl/readable-object? :fs
  [backend {:keys [id]}]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (let [^Path base (fs/path (::directory backend))
        ^Path full (fs/normalize (fs/join base (fs/path (impl/id->path id))))
        ^"[Ljava.nio.file.LinkOption;" options (make-array LinkOption 0)]
    (try
      (Files/readAttributes full BasicFileAttributes options)
      true
      (catch NoSuchFileException _
        ;; A missing storage root is a backend failure, not a missing blob.
        (check-root-access base)
        false))))

(defn- get-object-path
  [backend id]
  (let [^Path base (fs/path (::directory backend))
        ^Path path (fs/path (impl/id->path id))]
    (fs/normalize (fs/join base path))))

(defmethod impl/get-object-data :fs
  [backend {:keys [id]}]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (let [full (get-object-path backend id)]
    (when-not (fs/exists? full)
      (ex/raise :type :internal
                :code :filesystem-object-does-not-exists
                :path (str full)))
    (io/input-stream full)))

(defmethod impl/get-object-bytes :fs
  [backend {:keys [id]}]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (try
    (with-open [^InputStream input (io/input-stream (get-object-path backend id))]
      (io/read input))
    (catch NoSuchFileException cause
      (ex/raise :type :internal
                :code ::impl/object-bytes-not-found
                :hint "storage object bytes are missing"
                :cause cause))))

(defmethod impl/get-object-bytes-bounded :fs
  [backend {:keys [id size]}]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (try
    (with-open [^InputStream input (io/input-stream (get-object-path backend id))]
      (let [data (.readNBytes input (int (inc size)))]
        (when (= (alength data) size)
          data)))
    (catch NoSuchFileException cause
      (check-root-access (fs/path (::directory backend)))
      (ex/raise :type :internal
                :code ::impl/object-bytes-not-found
                :hint "storage object bytes are missing"
                :cause cause))))

(defmethod impl/get-object-url :fs
  [{:keys [::uri] :as backend} {:keys [id] :as object} _]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (update uri :path
          (fn [existing]
            (if (str/ends-with? existing "/")
              (str existing (impl/id->path id))
              (str existing "/" (impl/id->path id))))))

(defmethod impl/del-object :fs
  [backend {:keys [id] :as object}]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (let [base (fs/path (::directory backend))
        path (fs/path (impl/id->path id))
        path (fs/join base path)]
    (Files/deleteIfExists ^Path path)))

(defmethod impl/del-objects-in-bulk :fs
  [backend ids]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (let [base   (fs/path (::directory backend))
        failed (reduce (fn [fail-ids id]
                         (impl/check-interrupted)
                         (let [path (get-object-path backend id)]
                           (try
                             (when-not (Files/deleteIfExists ^Path path)
                               (check-root-access base))
                             fail-ids
                             (catch Exception cause
                               (impl/check-interrupted cause)
                               (conj fail-ids id)))))
                       #{} ids)]
    (impl/check-interrupted)
    failed))
