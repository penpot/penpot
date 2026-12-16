(ns save-overlap-experiment
  "Local experiment only. Run from the repo root with scripts/run-isolated:

  ./scripts/run-isolated run --version 18 -- env PENPOT_FLAGS=enable-backend-asserts clojure -M:dev -m save-overlap-experiment /path/to/file.penpot 24 all

  `all` interleaves the three modes and runs an untimed rollback probe after
  the samples. Discard the first two serial saves, which warm up the JVM and
  file. Timings are nested. The RPC duration excludes fixture import and HTTP
  transport, and uses an isolated PostgreSQL instance without durable writes."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.features :as cfeat]
   [app.common.files.validate :as val]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-migrations :as fmigr]
   [app.rpc.commands.files-update :as save]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io])
  (:import
   java.util.concurrent.Callable
   java.util.concurrent.ExecutionException
   java.util.concurrent.Executors
   java.util.concurrent.ExecutorService
   java.util.concurrent.Future))

(defn- elapsed-ms
  [started]
  (/ (- (System/nanoTime) started) 1e6))

(defn- timed
  [measurements label f]
  (fn [& args]
    (let [started (System/nanoTime)]
      (try
        (apply f args)
        (finally
          (swap! measurements update label (fnil + 0.0) (elapsed-ms started)))))))

(defn- import-file
  [profile path]
  (let [started (System/nanoTime)
        result  (v3/import-files!
                 (assoc th/*system*
                        ::bfc/project-id (:default-project-id profile)
                        ::bfc/profile-id (:id profile)
                        ::bfc/team-id (:default-team-id profile)
                        ::bfc/input (io/file path)))
        file-id (first (:file-ids result))]
    (when-not (= 1 (count (:file-ids result)))
      (throw (ex-info "Expected one imported file" {})))
    (println (pr-str {:phase :import :elapsed-ms (elapsed-ms started)}))
    (flush)
    file-id))

(defn- get-target
  [file-id]
  (let [file (bfc/get-file th/*system* file-id)]
    (fdata/with-pointers th/*system*
      (let [pages       (get-in file [:data :pages-index])
            [page-id n] (apply max-key second
                               (map (fn [[id page]] [id (count (:objects page))]) pages))
            objects     (get-in pages [page-id :objects])
            get-ids     #(into [] (comp (filter (fn [entry] (= % (:type (val entry))))) (map key))
                               objects)
            ids         (or (not-empty (get-ids :rect)) (get-ids :path))]
        (when-not (seq ids)
          (throw (ex-info "The largest page has no rectangles or paths" {})))
        {:file file :page-id page-id :shape-ids ids :page-count (count pages) :shape-count n}))))

(defn- isolate-schema-input
  "Detach the mutable fragment and objects maps used by the schema pass."
  [file changes]
  (let [page-ids (#'val/touched-page-ids changes)
        data     (cond-> (:data file) page-ids (update :pages-index select-keys page-ids))
        data     (-> data
                     (fdata/process-pointers deref)
                     (fdata/process-objects (partial into {})))]
    {:data (cond-> data
             (:components data)
             (update :components update-vals
                     (fn [component]
                       (cond-> component
                         (:objects component) (update :objects #(into {} %))))))}))

(defn- await-validation
  [^Future result]
  (try
    (.get result)
    (catch ExecutionException cause
      (throw (.getCause cause)))))

(defn- with-save-overlap
  "Only models the successful ordinary-save path. Errors roll back the request,
  not into the production prefix acceptance loop. Never use outside this study."
  [^ExecutorService executor mode timings probes run]
  (let [schema       (get probes #'val/validate-file-schema-affected!)
        revision     (get probes #'save/insert-revision!)
        persist      (get probes #'save/persist-file!)
        response     @#'save/get-update-file-v2-result
        prepare      (timed timings :isolate-schema-input isolate-schema-input)
        join         (timed timings :join-schema await-validation)
        pending      (volatile! nil)
        checkpoint   (volatile! nil)
        queued       (volatile! [])
        staging      (volatile! false)
        owner        (Thread/currentThread)
        staged?      (= mode :overlap-encode)
        stage-write  (fn [write]
                       (fn [& args]
                         (if (and @staging (identical? owner (Thread/currentThread)))
                           (do (vswap! queued conj #(apply write args)) nil)
                           (apply write args))))
        start-schema (fn [file changes]
                       (when @pending
                         (throw (ex-info "Unexpected second candidate" {})))
                       (let [candidate (prepare file changes)]
                         (vreset! pending
                                  (.submit executor ^Callable #(schema candidate changes)))))
        write        (fn [f cfg row]
                       (when-not @pending
                         (throw (ex-info "Missing strict schema check" {})))
                       (if staged?
                         (try
                           (vreset! staging true)
                           (f cfg row)
                           (finally
                             (vreset! staging false)))
                         (do
                           (when-not @checkpoint
                             (let [conn (::db/conn cfg)]
                               (vreset! checkpoint [conn (db/savepoint conn)])))
                           (f cfg row))))
        finish       (fn [& args]
                       (join @pending)
                       (when staged?
                         ((timed timings :flush-writes #(run! (fn [f] (f)) @queued))))
                       (when-let [[conn sp] @checkpoint]
                         (db/release! conn sp))
                       (vreset! checkpoint nil)
                       (apply response args))]
    (with-redefs-fn
      (merge probes
             {#'val/validate-file-schema-affected! start-schema
              #'save/insert-revision! (partial write revision)
              #'save/persist-file! (partial write persist)
              #'save/get-update-file-v2-result
              (fn [& args]
                (try
                  (apply finish args)
                  (catch Throwable cause
                    (when-let [[conn sp] @checkpoint]
                      (db/rollback! conn sp))
                    (throw cause))))}
             (when staged?
               (into {} (map (fn [v] [v (stage-write (get probes v @v))]))
                     [#'db/insert! #'db/update! #'fdata/upsert! #'fmigr/upsert-migrations!])))
      (fn []
        (try
          (run)
          (finally
            (when-let [^Future work @pending]
              (.cancel work false))))))))

(defn- run-save
  [executor mode profile-id {:keys [id revn vern]} page-id ids sample]
  (let [rollback? (= mode :rollback-probe)
        changes (mapv (fn [id]
                        {:type :mod-obj
                         :page-id page-id
                         :id id
                         :operations [{:type :set :attr :name :val (str "Benchmark " sample)}]})
                      ids)
        timings (atom {})
        probes  (cond-> (into {}
                              (map (fn [[v label]] [v (timed timings label @v)]))
                              {#'save/process-changes-and-validate :apply-and-validate
                               #'val/validate-file-affected! :referential
                               #'val/validate-file-schema-affected! :schema
                               #'save/insert-revision! :revision-stage
                               #'save/persist-file! :file-stage
                               #'blob/encode :all-encode
                               #'fdata/upsert! :all-file-data-upserts})
                  rollback?
                  (assoc #'val/validate-file-schema-affected!
                         (fn [& _]
                           (throw (ex-info "Injected schema failure" {:code :rollback-probe}))))
                  rollback?
                  (update #'save/persist-file!
                          (fn [persist]
                            (fn [cfg row]
                              (persist cfg row)
                              (let [revision (db/get* cfg :file-change {:file-id id :revn (inc revn)})]
                                (when (and (= (inc revn) (:revn (db/get* cfg :file {:id id})))
                                           (db/get* cfg :file-data {:file-id id :id (:id revision)
                                                                    :type "revision"}))
                                  (swap! timings assoc :uncommitted-revision (:id revision))))))))
        params  {::th/type :update-file-v2
                 :app.rpc/profile-id profile-id
                 :id id
                 :session-id (uuid/next)
                 :revn revn
                 :vern vern
                 :features cfeat/supported-features
                 :commits [(th/editor-commit changes revn)]}
        started (System/nanoTime)
        run     #(th/command! params)
        result  (if (= mode :serial)
                  (with-redefs-fn probes run)
                  (with-save-overlap executor mode timings probes run))
        elapsed (elapsed-ms started)
        saved   (get-in result [:result :saved-revn])]
    (if rollback?
      (let [cause       (:error result)
            revision-id (:uncommitted-revision @timings)]
        (when-not (and (= :rollback-probe (:code (ex-data cause)))
                       revision-id
                       (= revn (:revn (th/db-get :file {:id id})))
                       (empty? (th/db-query :file-change {:file-id id :revn (inc revn)}))
                       (empty? (th/db-query :file-data {:file-id id :id revision-id :type "revision"})))
          (throw (ex-info "The optimistic write did not roll back cleanly" {} cause)))
        (println (pr-str {:phase :rollback-probe :passed true}))
        revn)
      (do
        (when-not (and (= saved (inc revn)) (nil? (get-in result [:result :rejected])))
          (throw (ex-info "Benchmark save did not accept the full edit"
                          {:error-code (some-> (:error result) ex-data :code)
                           :rejection-code (get-in result [:result :rejected :error :code])}
                          (:error result))))
        (println (pr-str (assoc @timings :phase :save :mode mode :sample sample
                                :edits (count ids) :rpc elapsed)))
        (flush)
        saved))))

(defn -main
  [path & [sample-count mode-list]]
  (when-not (and (re-matches #"test-[0-9a-f]{32}" (or (System/getenv "PENPOT_TEST_TENANT") ""))
                 (re-matches #"/tmp/penpot/isolated-.+" (or (System/getenv "PENPOT_TEST_TMP_DIR") "")))
    (throw (ex-info "Run this experiment under scripts/run-isolated" {})))
  (th/state-init
   (fn []
     (binding [cf/flags (-> cf/flags
                            (conj :file-validation :file-schema-validation)
                            (disj :soft-file-validation :soft-file-schema-validation
                                  :auto-file-snapshot :file-catch-up :redis-cache))]
       (when-not (= "db" (cf/get :file-data-backend))
         (throw (ex-info "Only transactional PostgreSQL payloads are supported" {})))
       (let [profile (th/create-profile* 1)
             file-id (import-file profile path)
             {:keys [file page-id shape-ids page-count shape-count]} (get-target file-id)
             samples (parse-long (or sample-count "8"))
             modes   (if (= mode-list "all") [:serial :overlap-encode :overlap-write] [:serial])]
         (println (pr-str {:phase :target :pages page-count :shapes shape-count
                           :eligible-shapes (count shape-ids)
                           :features (select-keys (zipmap (:features file) (repeat true))
                                                  ["fdata/pointer-map" "fdata/objects-map"])}))
         (flush)
         (with-open [executor (Executors/newSingleThreadExecutor)]
           (let [schedule (concat [[-2 :serial] [-1 :serial]]
                                  (for [sample (range samples)
                                        mode   (take (count modes) (drop sample (cycle modes)))]
                                    [sample mode]))
                 final    (reduce (fn [file [sample mode]]
                                    (let [ids  (take (if (even? sample) 1 2000) shape-ids)
                                          revn (run-save executor mode (:id profile) file page-id ids
                                                         (:revn file))]
                                      (assoc file :revn revn)))
                                  (select-keys file [:id :revn :vern])
                                  schedule)]
             (when (= mode-list "all")
               (run-save executor :rollback-probe (:id profile) final page-id (take 1 shape-ids)
                         (:revn final))))))))))
