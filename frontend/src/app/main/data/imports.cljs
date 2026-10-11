;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.imports
  "Reading a penpot package and importing it as a job.

  Both steps run in the main thread: reading the manifest of the package
  is cheap (it scales with the number of entries, not with the size of the
  file) and the work itself belongs to the server, so the only thing the
  client has to be near is the websocket that reports the progress of the
  job."
  (:require
   [app.common.exceptions :as ex]
   [app.common.json :as json]
   [app.common.logging :as log]
   [app.common.schema :as sm]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.jobs :as dj]
   [app.main.data.uploads :as uploads]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.util.http :as http]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.zip :as uz]
   [beicon.v2.core :as rx]
   [clojure.string :as cstr]
   [cuerdas.core :as str]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; MESSAGES OF A FAILURE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(declare format-file-size)

(defn- limit-text
  "The sentence that names the import limit an error exceeded, with the
  configured value the server reports in `:max`. Falls back to the generic
  sentence when the value is missing (older servers, v1 packages). A file
  over the chunks of an upload session gets its size limit from `:quote`."
  [{:keys [code target] limit :max chunks :quote}]
  (let [size (when (number? limit) (format-file-size limit))]
    (case code
      :max-quote-reached
      (when (= "upload-chunks-per-session" (some-> target name))
        (if (number? chunks)
          (tr "dashboard.import.limit-file-size"
              (format-file-size (* chunks cf/upload-chunk-size)))
          (tr "dashboard.import.limit-size")))

      :binfile-text-entry-too-large
      (if size
        (tr "dashboard.import.limit-text-entry" size)
        (tr "dashboard.import.limit-size"))

      :binfile-text-total-too-large
      (if size
        (tr "dashboard.import.limit-text-total" size)
        (tr "dashboard.import.limit-size"))

      :binfile-binary-entry-too-large
      (if size
        (tr "dashboard.import.limit-binary-entry" size)
        (tr "dashboard.import.limit-size"))

      :too-many-zip-entries
      (if (number? limit)
        (tr "dashboard.import.limit-entries" (.toLocaleString ^js limit))
        (tr "dashboard.import.limit-size"))

      :max-file-size-reached
      (tr "dashboard.import.limit-size")

      nil)))

(defn- limit-message
  "The message of an error that exceeded an import limit, or nil. Outside
  Penpot SaaS (no `:subscriptions` flag) an administrator can raise the
  limit, so the message says so."
  [error]
  (when-let [text (limit-text (if (map? error) error (ex-data error)))]
    (if (contains? cf/flags :subscriptions)
      text
      (str text " " (tr "dashboard.import.limit-admin")))))

(defn- resolve-hint
  "The hint or the explanation of an error, trimmed, or nil."
  [error]
  (let [data (if (map? error) error (ex-data error))]
    (or (some-> (:hint data) str/trim not-empty)
        (some-> (:explain data) str/trim not-empty))))

(defn- cause-message
  "The message of a failure of the transport: the hint the server sent,
  then the explanation, then the message of the cause and finally the
  generic one. The wrapper of an aborted stream says nothing useful, so it
  is skipped."
  [cause default]
  (let [message (some-> (ex-message cause) str/trim)]
    (or (resolve-hint cause)
        (when-not (or (str/blank? message) (= message "stream exception"))
          message)
        default)))

(defn- job-message
  "The message of a job that failed."
  [error]
  (if (= :file-in-components-v1 (:code error))
    (tr "dashboard.import.components-v1-error")
    (or (resolve-hint error) (tr "labels.error"))))

(defn- failure-message
  "The message of the entries of a package whose import failed with
  `error`. A limit error carries `:error-kind :limit`: its text is written
  for the user, so the wizard shows it instead of its generic message. Any
  other error gets `default`."
  [error default]
  (if-let [text (limit-message error)]
    {:status :error :error text :error-kind :limit}
    {:status :error :error default}))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; READING A PACKAGE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- slurp-uri
  [uri response-type]
  (->> (http/send! {:uri uri :response-type response-type :method :get})
       (rx/map :body)))

(defn- parse-mtype
  "The mime type behind the first bytes of a file, guessed the same way the
  browser would: only a zip can be a penpot package of version 3."
  [ba]
  (let [u8 (js/Uint8Array. ba 0 4)
        sg (areduce u8 i ret "" (str ret (if (zero? i) "" " ") (.toString (aget u8 i) 8)))]
    (case sg
      "120 113 3 4" "application/zip"
      "1 13 32 206" "application/octet-stream"
      "other")))

(def ^:private schema:manifest
  [:map {:title "Manifest"}
   [:type :string]
   [:files
    [:vector
     [:map
      [:id ::sm/uuid]
      [:name :string]]]]])

(def ^:private decode-manifest
  (sm/decoder schema:manifest sm/json-transformer))

(defn- read-zip-manifest
  [zip-reader]
  (->> (rx/from (uz/get-entry zip-reader "manifest.json"))
       (rx/mapcat (fn [entry]
                    (if (nil? entry)
                      (rx/throw (ex/error :type :validation
                                          :code :invalid-penpot-file
                                          :hint "Not a valid Penpot file: manifest.json is missing"))
                      (uz/read-as-text entry))))
       (rx/map json/decode)))

(defn- segment-of
  "The segment of a zip path that follows `prefix`, up to the next slash,
  or nil when the path does not start with it."
  [prefix path]
  (when (str/starts-with? path prefix)
    (let [rest (subs path (count prefix))
          idx  (str/index-of rest "/")]
      (if (some? idx) (subs rest 0 idx) rest))))

(defn- file-of-entry
  "The file of a container a zip entry belongs to. A container keeps every
  file of a package under its own prefix: `files/<id>.json` for its data
  and `files/<id>/…` for the rest."
  [path]
  (some-> (segment-of "files/" path)
          (str/replace #"\.json$" "")))

(defn- object-of-entry
  "The storage object a zip entry holds. A container keeps the media and
  the thumbnails of its files shared under `objects/`, and both the
  metadata (`objects/<id>.json`) and the binary (`objects/<id>.<ext>`)
  belong to the same object."
  [path]
  (when-some [segment (segment-of "objects/" path)]
    (let [dot (str/index-of segment ".")]
      (if (some? dot) (subs segment 0 dot) segment))))

(defn- reference-entry?
  "Whether an entry of a file is the metadata of one of the media or the
  thumbnails that file references, the only place that links a file to the
  objects it occupies."
  [version path]
  (or (str/includes? path "/media/")
      (str/includes? path "/thumbnails/")
      (and (= version 2)
           (boolean (re-find #"/(media|thumbnails)\.json(?:\.[^/]+)?$" path)))))

(defn- index-container
  "Index what every file of the
   package occupies by itself, what every storage object occupies, and the
   entries that say which objects a file references."
  [version entries]
  (let [families (into #{}
                       (keep (fn [entry]
                               (some->> (.-filename ^js entry)
                                        (re-matches #"(files/[^/]+/(?:media|thumbnails))\.json(?:\.[^/]+)?")
                                        second)))
                       entries)]
    (reduce
     (fn [index entry]
       (let [path    (.-filename ^js entry)
             size    (.-compressedSize ^js entry)
             file-id (file-of-entry path)
             [_ family] (when (= version 2)
                          (re-matches #"(files/[^/]+/(?:media|thumbnails))/chunks/[+-]?\d+\.json(?:\.[^/]+)?" path))
             orphan? (and family (not (contains? families family)))]
         (cond
           (some? file-id)
           (cond-> (update-in index [:files file-id] (fnil + 0) size)
             (and (reference-entry? version path) (not orphan?))
             (update :references conj [file-id entry]))

           :else
           (if-some [object-id (object-of-entry path)]
             (update-in index [:objects object-id] (fnil + 0) size)
             index))))
     {:files {} :objects {} :references []}
     entries)))

(defn- decode-reference
  [version path text]
  (let [chunk? (and (= version 2) (boolean (re-find #"/(media|thumbnails)/chunks/[+-]?\d+\.json$" path)))
        packed? (and (= version 2) (boolean (re-find #"/(media|thumbnails)\.json$" path)))
        descriptors
        (cond
          chunk?
          (mapv (fn [line]
                  (let [pair (json/decode line)]
                    (when-not (and (vector? pair) (= 2 (count pair)) (map? (second pair)))
                      (throw (ex-info "Invalid reference record" {})))
                    (second pair)))
                (cstr/split-lines text))

          packed?
          (let [data (json/decode text)]
            (when-not (map? data)
              (throw (ex-info "Invalid packed references" {})))
            (if (contains? data :chunks) [] (vals data)))

          :else
          [(json/decode text)])]
    (when-not (every? map? descriptors)
      (throw (ex-info "Invalid reference descriptor" {})))
    descriptors))

(defn- read-reference
  "The metadata of one of the media or the thumbnails of a file, decoded,
  paired with the file it belongs to. A reference that cannot be read is
  unknown, never a failure of the package: it only leaves the size of its
  file unknown."
  [version file-id entry]
  (let [path (.-filename ^js entry)]
    (if (and (= version 2) (re-find #"\.json\.[^/]+$" path))
      (rx/of [file-id ::unreadable])
      (->> (rx/from (uz/read-as-text entry))
           (rx/map (fn [text] [file-id (decode-reference version path text)]))
           (rx/catch (fn [cause]
                       (log/warn :msg "cannot read a reference of the package"
                                 :file-id file-id
                                 :entry path
                                 :cause cause)
                       (rx/of [file-id ::unreadable])))))))

(defn- read-objects
  "The objects every file of a container references, read from the
  metadata of its media and its thumbnails, one entry at a time.

  Every read opens its own decompression stream and the container of a
  big file can hold thousands of references: reading them all at once
  opens thousands of streams and is what breaks the analysis on the
  browsers that cannot keep up with them."
  [version references]
  (->> (rx/from references)
       (rx/mapcat (fn [[file-id entry]]
                    (read-reference version file-id entry)))
       (rx/reduce
        (fn [[referenced unreadable] [file-id data]]
          (if (= ::unreadable data)
            [referenced (conj unreadable file-id)]
            [(reduce (fn [referenced object-id]
                       (update referenced file-id (fnil conj #{}) object-id))
                     referenced
                     (mapcat (fn [descriptor]
                               (keep #(get descriptor %) [:media-id :thumbnail-id]))
                             data))
             unreadable]))
        [{} #{}])))

(defn- file-sizes
  "How much every file of a container occupies inside it: its own entries
  plus the storage objects it references, which the container keeps shared
  and which are only linked from the file. The manifest carries neither a
  size, so the parts of a package are the only account of what it
  occupies."
  [version entries]
  (let [{:keys [files objects references]} (index-container version entries)]
    (if (= version 3)
      (rx/of {})
      (->> (read-objects version references)
           (rx/map
            (fn [[referenced unreadable]]
              (let [sizes (reduce-kv (fn [sizes file-id object-ids]
                                       (update sizes file-id (fnil + 0)
                                               (reduce + 0 (keep objects object-ids))))
                                     files
                                     referenced)]
                ;; a file with a reference that could not be read has no
                ;; size at all: a number that misses one of its objects is
                ;; worse than no number
                (reduce dissoc sizes unreadable))))))))

(defn- analyze-file
  "The entries of one file the user dropped: one per file of a version 3
  package, one for a version 1 file, and an error for anything else.

  A container carries its own weight and the weight of every file in it:
  the entry of a file of a version 3 package sizes the file inside its
  container, and keeps what the container itself occupies in
  `:container-size`, which is what the upload of the package is measured
  on."
  [{:keys [uri size] :as file}]
  (let [stream (->> (slurp-uri uri :buffer)
                    (rx/merge-map
                     (fn [body]
                       (let [mtype (parse-mtype body)]
                         (cond
                           (= "application/zip" mtype)
                           (let [zip-reader (uz/reader body)]
                             (->> (read-zip-manifest zip-reader)
                                  (rx/merge-map
                                   (fn [manifest]
                                     (if (= (:type manifest) "penpot/export-files")
                                       (->> (rx/from (uz/get-entries zip-reader))
                                            (rx/mapcat (partial file-sizes (:version manifest)))
                                            (rx/map (fn [sizes]
                                                      (-> file
                                                          (assoc :type :binfile-v3)
                                                          (assoc :container-size size)
                                                          (assoc :files (:files (decode-manifest manifest)))
                                                          (assoc :sizes sizes)))))
                                       (rx/of (assoc file :type :unknown)))))
                                  (rx/finalize (partial uz/close zip-reader))))

                           (= "application/octet-stream" mtype)
                           (rx/of (assoc file
                                         :type (if (contains? cf/flags :binfile-v1)
                                                 :binfile-v1
                                                 :unknown)
                                         :container-size size))

                           :else
                           (rx/of (assoc file :type :unknown))))))
                    (rx/share))]

    (->> (rx/merge
          (->> stream
               (rx/filter (fn [entry] (= :binfile-v1 (:type entry))))
               (rx/map (fn [entry]
                         (let [file-id (uuid/next)]
                           (-> entry
                               (assoc :file-id file-id)
                               (assoc :name (:name file))
                               (assoc :status :success))))))

          (->> stream
               (rx/filter (fn [entry] (= :binfile-v3 (:type entry))))
               (rx/merge-map (fn [{:keys [files sizes] :as entry}]
                               (->> (rx/from files)
                                    (rx/map (fn [file]
                                              (-> entry
                                                  (dissoc :files :sizes)
                                                  (assoc :name (:name file))
                                                  (assoc :file-id (:id file))
                                                  ;; the size the file itself
                                                  ;; occupies inside the
                                                  ;; container, never the
                                                  ;; container's
                                                  (assoc :size (get sizes (str (:id file))))
                                                  (assoc :status :success))))))))

          (->> stream
               (rx/filter (fn [data] (= :unknown (:type data))))
               (rx/map (fn [_]
                         {:uri    (:uri file)
                          :name   (:name file)
                          :size   (:size file)
                          :container-size (:size file)
                          :type   :unknown
                          :status :error
                          :error  (tr "dashboard.import.analyze-error")}))))

         (rx/catch (fn [cause]
                     (let [error (cause-message cause (tr "dashboard.import.analyze-error"))]
                       (rx/of (assoc file :error error :status :error))))))))

(defn analyze
  "Read the manifest of every file the user dropped and answer with the
  entries the wizard shows: one per file of a package."
  [files]
  (->> (rx/from files)
       (rx/merge-map analyze-file)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; IMPORTING A PACKAGE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- packages
  "The packages to import: a version 1 file is one package of one entry,
  and the entries of a version 3 file share their upload, which the uri
  of the dropped file identifies."
  [entries]
  (concat
   (->> entries
        (filter #(= :binfile-v1 (:type %)))
        (map (fn [entry]
               {:uri     (:uri entry)
                :version 1
                :name    (str/replace (:name entry) #".penpot$" "")
                :entries [entry]})))

   (->> entries
        (filter #(= :binfile-v3 (:type %)))
        (group-by :uri)
        (map (fn [[uri entries]]
               {:uri     uri
                :version 3
                :name    (:name (first entries))
                :entries entries})))))

(defn- entry-messages
  "The message of every entry of a package: the job works on the package,
  and each of its entries shows the same step."
  [entries message]
  (map (fn [entry] (assoc message :file-id (:file-id entry))) entries))

(defn- upload-milestone
  "The milestone of the upload phase: the chunks done out of the total.
  It is built on the client, never comes from the backend, and reuses
  the milestone shape so the wizard shows it like any other step."
  [{:keys [current total]}]
  {:stage :upload :counters {:upload {:current current :total total}}})

(defn- import-package
  "One package as a job: the blob is uploaded in chunks, the job is created
  with the upload and followed, and its outcome becomes the messages of
  the wizard.

  The callback map reports this package's creation and job lifecycle."
  [ws-conn project-id resolutions {:keys [uri version name entries]} {:keys [on-job on-job-end on-package can-start]}]
  (let [upload-events (rx/subject)
        phase* (atom :upload)
        upload-ended? (atom false)
        finish-upload! (fn []
                         (when (compare-and-set! upload-ended? false true)
                           (rx/end! upload-events)))
        report-upload! (fn [progress]
                         (doseq [message (entry-messages entries {:status   :progress
                                                                  :progress (upload-milestone progress)})]
                           (rx/push! upload-events message)))]
    (rx/merge
     upload-events
     (->> (if-let [blob (:blob (first entries))]
            (rx/of blob)
            ;; Template links can supply only a URL.
            (slurp-uri uri :blob))
          (rx/mapcat (fn [blob]
                       (->> (uploads/upload-blob-chunked blob :on-progress report-upload!)
                            (rx/tap (fn [_] (finish-upload!))))))
          (rx/mapcat (fn [{:keys [session-id]}]
                       (if (or (nil? can-start) (can-start))
                         (do
                           (reset! phase* :creating)
                           (when (fn? on-package)
                             (on-package :pending))
                           (rp/cmd! :create-import-binfile-job
                                    {:params    {:project-id project-id
                                                 :name       name
                                                 :version    version}
                                     :upload-id session-id}))
                         (rx/empty))))
          (rx/mapcat (fn [{job-id :id}]
                       (when (fn? on-job)
                         (on-job job-id))
                       (reset! phase* :watching)
                       (when (fn? on-package)
                         (on-package :settled))
                       ;; the job exists but may wait for a worker: tell
                       ;; every entry it is queued before following it
                       (rx/concat
                        (rx/from (entry-messages entries {:status :queued}))
                        (->> (dj/watch-job ws-conn job-id)
                             (rx/tap (fn [{:keys [status]}]
                                       (when (and (fn? on-job-end)
                                                  (contains? #{"completed" "failed" "cancelled"} status))
                                         (on-job-end job-id))))
                             (rx/mapcat (fn [{:keys [kind status result error] :as emission}]
                                          (cond
                                            (= "completed" status)
                                            (do
                                              (when-let [resolution (not-empty (:resolution result))]
                                                (vswap! resolutions merge resolution))
                                              (rx/from (entry-messages entries {:status :finish})))

                                            (= "failed" status)
                                            (rx/from (entry-messages entries (failure-message error (job-message error))))

                                            (= "cancelled" status)
                                            (rx/from (entry-messages entries {:status :error
                                                                              :error  (tr "jobs.import-cancelled")}))

                                            (= :progress kind)
                                            (rx/from (entry-messages entries {:status   :progress
                                                                              :progress (:payload emission)}))

                                            ;; a worker picked it up (or will
                                            ;; retry it): no milestone yet
                                            (contains? #{:start :retry} kind)
                                            (rx/from (entry-messages entries {:status :started}))

                                            :else
                                            (rx/empty))))))))
          (rx/catch (fn [cause]
                      (finish-upload!)
                      (when (and (fn? on-package) (= :creating @phase*))
                        (on-package (if (dj/definitive-creation-error? :import cause)
                                      :settled
                                      :ambiguous)))
                      (rx/from (entry-messages entries (failure-message cause (cause-message cause (tr "labels.error")))))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; WIZARD STEP, UPLOAD AND FILE SIZE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn format-file-size
  "Human size of a dropped file, like `234MB` or `512KB`.
  Returns nil when the size is unknown, so the row shows no subtitle."
  [size]
  (when (and (some? size) (number? size) (>= size 0))
    (let [kb 1024
          mb (* kb 1024)
          gb (* mb 1024)]
      (cond
        (< size kb)
        (str (js/Math.round size) "B")

        (< size mb)
        (let [v (/ size kb)]
          (str (if (< v 10)
                 (-> (.toFixed v 1)
                     (str/replace #"\.0$" ""))
                 (str (js/Math.round v)))
               "KB"))

        (< size gb)
        (let [v (/ size mb)]
          (str (if (< v 10)
                 (-> (.toFixed v 1)
                     (str/replace #"\.0$" ""))
                 (str (js/Math.round v)))
               "MB"))

        :else
        (let [v (/ size gb)]
          (str (if (< v 10)
                 (-> (.toFixed v 1)
                     (str/replace #"\.0$" ""))
                 (str (js/Math.round v)))
               "GB"))))))

(defn- upload-ratio
  "The fraction of the container of an entry already sent: the chunks
  uploaded over the chunks the file has, or nil while its upload has not
  started."
  [entry]
  (let [{:keys [current total]} (get-in entry [:progress :counters :upload])]
    (when (and (some? current) (some? total) (pos? total))
      (/ current total))))

(defn- uploaded-ratio
  "The fraction of the container of an entry already uploaded. A container
  is uploaded whole before its job exists, so from the moment its entries
  leave the upload stage they count as sent: only an entry still sending
  chunks, or one that has not started, says less than everything."
  [entry]
  (cond
    (= :upload (get-in entry [:progress :stage])) (or (upload-ratio entry) 0)
    (contains? #{:analyze :import-ready} (:status entry)) 0
    :else 1))

(defn upload-done?
  "Whether the container of an entry finished uploading: the chunks sent
  reached the chunks the file has."
  [entry]
  (let [{:keys [current total]} (get-in entry [:progress :counters :upload])]
    (and (some? current) (some? total) (= current total))))

(defn upload-pct
  "The percentage of the whole upload: the bytes already sent over the
  bytes of every container. The containers are weighted by their size,
  never averaged, because a `.penpot` is uploaded whole: a container of
  200MB moves the bar as much as four of 50MB."
  [entries]
  (let [containers (map (comp first :entries) (packages entries))
        total      (reduce + 0 (keep :container-size containers))]
    (when (pos? total)
      (let [sent (reduce + 0 (map (fn [{:keys [container-size] :as entry}]
                                    (* container-size (uploaded-ratio entry)))
                                  containers))]
        (js/Math.round (* 100 (/ sent total)))))))

(defn- files-done
  "How many files of a container are already rebuilt. A container that
  finished leaves all of its files behind; while it runs, its milestone
  says which file it is working on, one based, so the ones before it are
  done."
  [entries]
  (if (every? #(= :import-success (:status %)) entries)
    (count entries)
    (let [{:keys [current total]} (get-in (first entries) [:progress :counters :files])
          total (or total (count entries))]
      (-> (or current 1) dec (max 0) (min total)))))

(defn imported-count
  "How many of the files being imported are already rebuilt: the files of
  the containers that finished plus the ones a running container left
  behind. A container rebuilds its files one by one, so counting only the
  finished containers (or only their files) would leave the number still
  for the whole import."
  [entries]
  (reduce + 0 (map (comp files-done :entries) (packages entries))))

(defn waiting-slot?
  "Whether every file of the wizard waits for a free slot: the jobs of the
  containers exist, but no worker picked them up yet."
  [entries]
  (and (pos? (count entries))
       (every? #(= :import-queued (:status %)) entries)))

(defn- pending-upload?
  "Whether a file is still to be uploaded, or is being uploaded right now:
  the wizard is in its upload step while any file is pending."
  [entry]
  (or (= :import-ready (:status entry))
      (= :upload (get-in entry [:progress :stage]))))

(defn import-step
  "The wizard step the header paints: `:check` while the entries are
  analyzed, `:upload` until every file of every container is uploaded, and
  `:import` once the jobs run or the wizard reaches its outcome.

  A file leaves the upload behind when its job exists: the queued message
  carries no milestone, and the upload one disappears with it, so the
  presence of a milestone is not enough to keep the step in the upload."
  [status entries]
  (case status
    (:analyze :import-ready)
    :check

    :import-progress
    (if (some pending-upload? entries)
      :upload
      :import)

    (:import-success :import-error :library-resolution :library-summary)
    :import

    :check))

(defn awaiting-analysis?
  "Whether the wizard hides the rows and shows the checking placeholder
  instead: the dialog is still analyzing and no entry failed yet. Entries
  that fail during analyze take the error-summary path instead of rows."
  [status errors?]
  (and (= :analyze status) (not errors?)))

(defn importable-entries
  "The entries that take part in the import. A file that failed its
  analysis stays in the wizard with its error, but it is never uploaded."
  [entries]
  (filterv #(not= :analyze-error (:status %)) entries))

(defn ready-to-import?
  "Whether the wizard can offer its import step: the analysis is over and
  it found files to import, whatever files failed it. A ready file is not
  enough on its own: until the analysis ends the wizard does not know how
  many files the dropped containers carry, and the ones still to arrive
  would never be imported."
  [entries analysis-ended?]
  (let [entries (importable-entries entries)]
    (and analysis-ended?
         (pos? (count entries))
         (every? #(= :import-ready (:status %)) entries))))

(defn import-outcome
  "The outcome of the import once every file in it is over:
  `:import-success`, or `:import-error` when any of them failed. Nil while
  a file is still to finish."
  [entries]
  (let [statuses (into #{} (map :status) (importable-entries entries))]
    (cond
      (= #{:import-success} statuses)
      :import-success

      (and (contains? statuses :import-error)
           (every? #{:import-success :import-error} statuses))
      :import-error)))

(defn import-files
  "Import the entries the wizard analyzed, one job per package.

  Answers with the messages the wizard already understands: the step of
  the job for every entry (progress, finish or error) and, once every
  package is over, the resolution of the libraries they brought.

  Optional callbacks: `:on-package` receives `:pending` at the start of
  each package's creation, followed by `:settled` or `:ambiguous`. `:on-job`
  receives the package's job id before `:settled`; `:on-job-end` receives
  that id only for a confirmed terminal outcome, not a watch failure."
  [{:keys [project-id entries on-job on-job-end on-package can-start]}]
  (let [ws-conn     (:ws-conn @st/state)
        resolutions (volatile! {})
        importing   (->> (rx/from (packages entries))
                         (rx/merge-map (fn [package]
                                         (import-package ws-conn project-id resolutions package
                                                         {:on-job on-job
                                                          :on-job-end on-job-end
                                                          :on-package on-package
                                                          :can-start can-start}))))]
    (rx/concat importing
               (->> (rx/defer #(rx/of @resolutions))
                    (rx/map (fn [resolution]
                              {:libraries-resolution resolution}))))))
