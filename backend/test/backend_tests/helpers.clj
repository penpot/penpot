;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.helpers
  (:require
   [app.auth]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.flags :as flags]
   [app.common.pprint :as pp]
   [app.common.schema :as sm]
   [app.common.spec :as us]
   [app.common.time :as ct]
   [app.common.transit :as tr]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.http.middleware :as mw]
   [app.jobs :as jobs]
   [app.main :as main]
   [app.media]
   [app.media :as-alias mtx]
   [app.metrics :as metrics]
   [app.migrations]
   [app.msgbus :as-alias mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as-alias climit]
   [app.rpc.commands.auth :as cmd.auth]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.files-create :as files.create]
   [app.rpc.commands.projects :as projects]
   [app.rpc.commands.teams :as teams]
   [app.rpc.helpers :as rph]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.tasks.file-gc :as fgc]
   [app.util.blob :as blob]
   [app.util.services :as sv]
   [app.worker :as-alias wrk]
   [app.worker.runner :as runner]
   [clojure.java.io :as io]
   [clojure.spec.alpha :as s]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [environ.core :refer [env]]
   [expound.alpha :as expound]
   [integrant.core :as ig]
   [mockery.core :as mk]
   [promesa.core :as p]
   [promesa.exec :as px]
   [ring.core.protocols :as rcp]
   [yetti.request :as yreq]
   [yetti.response :as yres])
  (:import
   io.prometheus.client.Collector$MetricFamilySamples
   io.prometheus.client.Collector$MetricFamilySamples$Sample
   io.prometheus.client.CollectorRegistry
   java.io.PipedInputStream
   java.io.PipedOutputStream
   java.nio.file.attribute.PosixFilePermissions
   java.nio.file.Files
   java.nio.file.LinkOption
   java.util.UUID
   org.postgresql.ds.PGSimpleDataSource))

(def ^:dynamic *system* nil)
(def ^:dynamic *pool* nil)

(defn validate-test-tmp-dir
  [value]
  (let [path  (fs/path value)
        root  (fs/real "/tmp/penpot")
        links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])]
    (when-not (and (.isAbsolute path)
                   (= path (.normalize path))
                   (not (Files/isSymbolicLink path))
                   (Files/isDirectory path links)
                   (= path (fs/real path))
                   (= (.getParent (fs/real path)) root)
                   (= (str (.getOwner (Files/getFileAttributeView path java.nio.file.attribute.PosixFileAttributeView links)))
                      (System/getProperty "user.name"))
                   (= (Files/getPosixFilePermissions path links)
                      (PosixFilePermissions/fromString "rwx------")))
      (throw (ex-info "Invalid isolated test temporary directory" {:path (str path)})))
    path))

(defn get-isolated-test-tmp-dir
  []
  (System/getenv "PENPOT_TEST_TMP_DIR"))

(defn get-test-tmp-dir
  []
  (if-let [path (get-isolated-test-tmp-dir)]
    (validate-test-tmp-dir path)
    (fs/path "/tmp/penpot")))

(defn clean-test-tmp-dir
  [path]
  (let [path (validate-test-tmp-dir path)]
    (when-not (= path (some-> (get-isolated-test-tmp-dir) fs/path))
      (throw (ex-info "Temporary directory does not belong to this test run" {:path (str path)})))
    (with-open [entries (Files/newDirectoryStream path)]
      (doseq [entry entries]
        (fs/delete entry)))))

(defn with-test-tmp-dir
  [next]
  (let [dir (get-test-tmp-dir)]
    (fs/create-dir dir)
    (with-redefs [tmp/default-tmp-dir (str dir)]
      (next))))

(defn get-counter-total
  "Sum every series with this exact Prometheus sample name."
  [sample-name]
  (let [^CollectorRegistry registry (metrics/get-registry (::metrics/metrics *system*))]
    (->> (.metricFamilySamples registry)
         (enumeration-seq)
         (mapcat (fn [^Collector$MetricFamilySamples family] (.-samples family)))
         (keep (fn [^Collector$MetricFamilySamples$Sample sample]
                 (when (= sample-name (.-name sample))
                   (.-value sample))))
         (reduce + 0.0))))

(defmacro with-audit-config
  "Rebind the flags and the values derived from them at boot. An optional
  binding vector rebinds other vars in the same scope."
  [flags & body]
  (let [extra (if (and (seq body) (vector? (first body)))
                (first body)
                [])
        body  (if (seq extra) (rest body) body)]
    `(let [flags# ~flags]
       (with-redefs [cf/flags flags#
                     cf/audit-persist? (cf/persist-audit-events? flags#)
                     cf/webhooks-enabled? (contains? flags# :webhooks)
                     cf/telemetry-enabled? (contains? flags# :telemetry)
                     cf/error-reporting-enabled? (contains? flags# :error-reporting)
                     ~@extra]
         ~@body))))

;; Test environment variables override these fallback values.
(def default
  {:database-uri "postgresql://postgres/penpot_test"
   :redis-uri "redis://valkey/1"
   :auto-file-snapshot-every 1
   :file-data-backend "db"})

(def config
  (cf/read-config :prefix "penpot-test"
                  :default (merge cf/default default)))

(def default-flags
  [:enable-secure-session-cookies
   :enable-email-verification
   :enable-smtp
   :enable-quotes
   :enable-rpc-climit
   :enable-auto-file-snapshot
   :disable-file-validation
   :disable-admin-console])

(defn init-config
  ([next]
   (init-config nil next))
  ([extra-flags next]
   (let [flags (flags/parse flags/default (into default-flags extra-flags))
         dir   (get-test-tmp-dir)]
     (with-redefs [app.config/flags flags
                   tmp/default-tmp-dir (str dir)
                   app.config/audit-persist? (cf/persist-audit-events? flags)
                   app.config/webhooks-enabled? (contains? flags :webhooks)
                   app.config/telemetry-enabled? (contains? flags :telemetry)
                   app.config/error-reporting-enabled? (contains? flags :error-reporting)
                   app.config/config config
                   app.loggers.audit/submit (constantly nil)
                   app.auth/derive-password identity
                   app.auth/verify-password (fn [a b] {:valid (= a b)})
                   app.common.features/get-enabled-features
                   ;; Package capabilities are supported but never enabled on teams or files.
                   (fn [& _] (disj app.common.features/supported-features
                                   app.common.features/binfile-compact-feature))]
       (cf/validate! :exit-on-error? false)
       (fs/create-dir dir)
       (next)))))

(defn init-system
  [next]
  (let [templates [{:id "test"
                    :name "test"
                    :file-uri "test"
                    :thumbnail-uri "test"
                    :path (-> "backend_tests/test_files/template.penpot" io/resource fs/path)}]
        system (-> (merge main/system-config main/worker-config)
                   (assoc-in [:app.setup/props :app.setup/key] "test-secret-key")
                   (assoc-in [:app.redis/client :app.redis/uri] (:redis-uri config))
                   (assoc-in [::db/pool ::db/uri] (:database-uri config))
                   (assoc-in [::db/pool ::db/username] (:database-username config))
                   (assoc-in [::db/pool ::db/password] (:database-password config))
                   (assoc-in [:app.rpc/methods :app.setup/templates] templates)
                   (assoc-in [:app.rpc/methods :app.setup/templates] templates)
                   (update :app.rpc/rlimit assoc
                           :app.loggers.mattermost/reporter nil
                           :app.loggers.database/reporter nil)
                   (update :app.rpc/methods assoc
                           :app.setup/templates templates
                           :app.loggers.mattermost/reporter nil
                           :app.loggers.database/reporter nil)
                   (dissoc :app.srepl/server
                           :app.http/server
                           :app.http/route
                           :app.setup/templates
                           :app.http.oauth/handler
                           :app.notifications/handler
                           :app.loggers.mattermost/reporter
                           :app.loggers.database/reporter
                           :app.loggers.metrics/reporter
                           :app.worker/cron
                           :app.worker/reconciler
                           ::wrk/runners
                           :app.loggers.audit.consumers.nexus/consumer
                           :app.loggers.audit.consumers.admin-console/consumer
                           :app.loggers.audit.consumers.telemetry/consumer))
        _      (ig/load-namespaces system)
        system (-> (ig/expand system) (ig/init))]
    (try
      (binding [*system* system
                *pool*   (:app.db/pool system)]
        (next))
      (finally
        (ig/halt! system)))))

(def state-init
  (t/compose-fixtures init-config init-system))

(defn database-reset
  [next]
  (let [sql (str "SELECT table_name "
                 "  FROM information_schema.tables "
                 " WHERE table_schema = 'public' "
                 "   AND table_name != 'migrations';")]
    (db/transact! *pool* (fn [conn]
                           (db/exec-one! conn ["SET CONSTRAINTS ALL DEFERRED"])
                           (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                           (let [result (->> (db/exec! conn [sql])
                                             (map :table-name))]
                             (doseq [table result]
                               (db/exec! conn [(str "delete from " table ";")])))))
    (next)))

(defn history-before-payload-fk
  "Exercise a historical migration or the paused collector with the schema
  it ran against. Restore the current constraint before the next test."
  [next]
  (let [sql     "ALTER TABLE file_change %s CONSTRAINT file_change_payload_fkey%s"
        {:keys [definition]}
        (db/exec-one! *pool* ["SELECT pg_get_constraintdef(oid) AS definition
                               FROM pg_constraint
                              WHERE conrelid = 'file_change'::regclass
                                AND conname = 'file_change_payload_fkey'"])]
    (db/exec-one! *pool* [(format sql "DROP" "")])
    (try
      (next)
      (finally
        (database-reset #(db/exec-one! *pool* [(format sql "ADD" (str " " definition))]))))))

(defmacro deftest-before-payload-fk
  [name & body]
  `(t/deftest ~name
     (history-before-payload-fk (fn [] ~@body))))

(defn clean-storage
  [next]
  (let [path (get-test-tmp-dir)]
    (if (get-isolated-test-tmp-dir)
      (clean-test-tmp-dir path)
      (do
        (when (fs/exists? path)
          (fs/delete path))
        (fs/create-dir path)))
    (next)))

(defn serial
  [& funcs]
  (fn [next]
    (loop [f   (first funcs)
           fs  (rest funcs)]
      (when f
        (let [prm (promise)]
          (f #(deliver prm true))
          (deref prm)
          (recur (first fs)
                 (rest fs)))))
    (next)))

(defn mk-uuid
  [prefix & args]
  (UUID/nameUUIDFromBytes (-> (apply str prefix args)
                              (.getBytes "UTF-8"))))
;; --- FACTORIES

(defn create-profile*
  ([i] (create-profile* *system* i {}))
  ([i params] (create-profile* *system* i params))
  ([system i params]
   (let [params (merge {:id (mk-uuid "profile" i)
                        :fullname (str "Profile " i)
                        :email (str "profile" i ".test@nodomain.com")
                        :password "Test123!"
                        :is-demo false}
                       params)]
     (db/run! system
              (fn [cfg]
                (->> params
                     (cmd.auth/create-profile cfg)
                     (cmd.auth/create-profile-rels cfg)))))))

(defn create-project*
  ([i params] (create-project* *system* i params))
  ([system i {:keys [profile-id team-id] :as params}]

   (assert (uuid? profile-id))
   (assert (uuid? team-id))
   (let [timestamp (ct/now)]
     (db/run! system
              (fn [cfg]
                (->> (merge {:id (mk-uuid "project" i)
                             :name (str "project" i)}
                            params
                            {::rpc/request-at timestamp})
                     (#'projects/create-project cfg)))))))

(defn create-file*
  ([i params]
   (create-file* *system* i params))
  ([system i {:keys [profile-id project-id] :as params}]
   (dm/assert! "expected uuid" (uuid? profile-id))
   (dm/assert! "expected uuid" (uuid? project-id))
   (db/tx-run! system
               (fn [system]
                 (let [features (cfeat/get-enabled-features cf/flags)]
                   (files.create/create-file system
                                             (merge {:id (mk-uuid "file" i)
                                                     :name (str "file" i)
                                                     :features features}
                                                    params)))))))

(defn create-job*
  "A job row in the state a worker finds it: running, in the `binfile-processing` queue,
  owned by `profile-id` and holding `resource-id` when it consumes one.
  `job-name` is the kind of the job (a keyword like the `::jobs/name` a caller
  would pass, or the text the row holds) and it is what resolves the job-def
  of the row when its result is read or checked."
  [job-name {:keys [profile-id resource-id params]}]
  (let [id (uuid/next)]
    (db/insert! *pool* :job {:id           id
                             :name         (name job-name)
                             :tenant       (cf/get :tenant)
                             :queue        "binfile-processing"
                             :delivery-mode "postgres"
                             :attempt-no   1
                             :attempt-token (uuid/random)
                             :lease-until  (ct/plus (ct/now) (cf/get-jobs-lease))
                             :params       (db/json (or params {}))
                             :priority     100
                             :max-retries  0
                             :retry-num    0
                             :status       "running"
                             :profile-id   profile-id
                             :resource-id  resource-id
                             :scheduled-at (ct/now)
                             :created-at   (ct/now)
                             :modified-at  (ct/now)})
    id))

(defn get-attempt-cfg
  "Add the execution token of a claimed test job to cfg."
  [cfg job-id]
  (assoc cfg ::jobs/attempt-token (:attempt-token (db/get* cfg :job {:id job-id}))))

(defn with-job-checkpoints
  "Run a handler fixture with a local checkpoint sink and no lease renewal."
  [job-id attempt-token sink f]
  (binding [jobs/*job-id* job-id
            jobs/*attempt-token* attempt-token
            jobs/*heartbeat-thread* (Thread/currentThread)
            jobs/*heartbeat-sink* sink]
    (f)))

(defn run-claimed-handler
  "Invoke the registered handler for an already-claimed fixture without settling it."
  ([cfg job-id params]
   (run-claimed-handler cfg job-id params (constantly true)))
  ([cfg job-id params checkpoint]
   (let [row        (db/get* cfg :job {:id job-id})
         definition (jobs/get-job-def (jobs/get-defs cfg) (:name row))]
     (with-job-checkpoints job-id (:attempt-token row) checkpoint
       #((::jobs/handler definition) (jobs/make-context row)
                                     (jobs/decode-params definition params))))))

(defn run-binfile-jobs
  "Start the binfile runner and wait for the requested jobs' terminal commits."
  [ids]
  (let [settled   (into {} (map (fn [id] [id (promise)])) ids)
        wrap-hook (fn [hook]
                    (fn [tx-cfg {:keys [id] :as job}]
                      (when hook (hook tx-cfg job))
                      (when-let [signal (get settled id)]
                        (db/after-commit #(deliver signal true)))))
        cfg       (-> (select-keys *system* [::db/pool ::metrics/metrics ::mbus/msgbus ::jobs/defs ::wrk/executor])
                      (assoc ::wrk/tenant (cf/get :tenant))
                      (update-in [::jobs/defs :export-binfile ::jobs/on-terminal] wrap-hook)
                      (update-in [::jobs/defs :import-binfile ::jobs/on-terminal] wrap-hook))
        system    (ig/init {::wrk/runners (assoc cfg ::wrk/queues {:binfile-processing 1})})]
    (try
      (doseq [[id signal] settled]
        (when-not (deref signal 15000 false)
          (throw (ex-info "timed out waiting for the binfile job" {:job-id id}))))
      (finally
        (ig/halt! system)))))

(defn with-observed-job-progress
  "Hold a handler at its first progress checkpoint until the observer commits it."
  [job-id f]
  (let [published (promise)
        heartbeat jobs/heartbeat
        supervise jobs/check-and-update-attempt]
    (with-redefs [jobs/heartbeat
                  (fn [cfg & {:keys [progress] :as options}]
                    (let [result (heartbeat cfg options)]
                      (when (and progress (= job-id jobs/*job-id*))
                        (when-not (deref published 15000 false)
                          (throw (ex-info "timed out waiting for job progress" {:job-id job-id}))))
                      result))
                  jobs/check-and-update-attempt
                  (fn [cfg job options]
                    (let [result (supervise cfg job options)]
                      (when (and (= job-id (:id job)) (= :progress result))
                        (deliver published true))
                      result))]
      (f))))

(defn mark-file-deleted*
  ([params]
   (mark-file-deleted* *system* params))
  ([system {:keys [id] :as params}]
   (db/tx-run! system
               (fn [cfg]
                 (#'files/mark-file-deleted cfg {} id)))))

(defn create-team*
  ([i params] (create-team* *system* i params))
  ([system i {:keys [profile-id] :as params}]
   (us/assert uuid? profile-id)
   (dm/with-open [conn (db/open system)]
     (let [id       (mk-uuid "team" i)
           features (cfeat/get-enabled-features cf/flags)]
       (teams/create-team {::db/conn conn} {:id id
                                            :profile-id profile-id
                                            :features features
                                            :name (str "team" i)})))))

(defn create-file-media-object*
  ([params] (create-file-media-object* *system* params))
  ([system {:keys [name width height mtype file-id is-local media-id]
            :or {name "sample" width 100 height 100 mtype "image/svg+xml" is-local true}}]

   (dm/with-open [conn (db/open system)]
     (db/insert! conn :file-media-object
                 {:id (uuid/next)
                  :file-id file-id
                  :is-local is-local
                  :name name
                  :media-id media-id
                  :width  width
                  :height height
                  :mtype  mtype}))))

(defn link-file-to-library*
  ([params] (link-file-to-library* *system* params))
  ([system params]
   (db/tx-run! system
               (fn [{:keys [::db/conn]}]
                 (#'files/lock-library-link conn params)
                 (#'files/link-file-to-library conn params)))))

(defn create-complaint-for
  [system {:keys [id created-at type]}]
  (dm/with-open [conn (db/open system)]
    (db/insert! conn :profile-complaint-report
                {:profile-id id
                 :created-at (or created-at (ct/now))
                 :type (name type)
                 :content (db/tjson {})})))

(defn create-global-complaint-for
  [system {:keys [email type created-at]}]
  (dm/with-open [conn (db/open system)]
    (db/insert! conn :global-complaint-report
                {:email email
                 :type (name type)
                 :created-at (or created-at (ct/now))
                 :content (db/tjson {})})))

(defn create-team-role*
  ([params] (create-team-role* *system* params))
  ([system {:keys [team-id profile-id role] :or {role :owner}}]
   (dm/with-open [conn (db/open system)]
     (#'teams/create-team-role {::db/conn conn}
                               {:team-id team-id
                                :profile-id profile-id
                                :role role}
                               profile-id))))

(defn create-project-role*
  ([params] (create-project-role* *system* params))
  ([system {:keys [project-id profile-id role] :or {role :owner}}]
   (dm/with-open [conn (db/open system)]
     (#'teams/create-project-role conn profile-id project-id role))))

(defn create-file-role*
  ([params] (create-file-role* *system* params))
  ([system {:keys [file-id profile-id role] :or {role :owner}}]
   (dm/with-open [conn (db/open system)]
     (files.create/create-file-role! conn {:file-id file-id
                                           :profile-id profile-id
                                           :role role}))))

(defn add-rect-change
  "A change that adds a 10x10 rect `id` to the root of `page-id`."
  [page-id id]
  {:type :add-obj
   :page-id page-id
   :id id
   :parent-id uuid/zero
   :frame-id uuid/zero
   :obj (cts/setup-shape {:id id
                          :type :rect
                          :name "rect"
                          :x 0 :y 0 :width 10 :height 10
                          :parent-id uuid/zero
                          :frame-id uuid/zero})})

(defn editor-commit
  "Builds an `update-file-v2` request entry."
  ([changes] (editor-commit changes 0))
  ([changes base-revn]
   {:commit-id (uuid/next)
    :base-revn base-revn
    :undo-group nil
    :tags []
    :changes (vec changes)}))

(declare command!)

(defn update-file!
  "Saves one editor commit through `update-file-v2` and asserts it was written."
  [& {:keys [profile-id file-id changes revn features]
      :or {revn 0 features cfeat/supported-features}}]
  (let [out (command! {::type :update-file-v2
                       ::rpc/profile-id profile-id
                       :id file-id
                       :session-id (uuid/random)
                       :revn revn
                       :vern 0
                       :features features
                       :commits [(editor-commit changes revn)]})]
    (t/is (nil? (:error out)))
    (t/is (nil? (get-in out [:result :rejected])))
    (t/is (seq (get-in out [:result :written])))
    (:result out)))


(defn create-webhook*
  ([params] (create-webhook* *system* params))
  ([system {:keys [team-id id uri mtype is-active]
            :or {is-active true
                 mtype "application/json"
                 uri "http://example.com/webhook"}}]
   (db/run! system (fn [{:keys [::db/conn]}]
                     (db/insert! conn :webhook
                                 {:id (or id (uuid/next))
                                  :team-id team-id
                                  :uri uri
                                  :is-active is-active
                                  :mtype mtype})))))

;; --- RPC HELPERS

(defn handle-error
  [^Throwable err]
  (if (instance? java.util.concurrent.ExecutionException err)
    (handle-error (.getCause err))
    err))

(defmacro try-on!
  [expr]
  `(try
     (let [result# ~expr
           result# (cond-> result# (rph/wrapped? result#) deref)]
       {:error nil
        :result result#})
     (catch Exception e#
       {:error (handle-error e#)
        :result nil})))

(defrecord DummyRequest [headers cookies method body-stream
                         remote-addr server-name server-port
                         scheme protocol path query ssl-client-cert]
  yreq/IRequestCookies
  (get-cookie [_ name]
    {:value (get cookies name)})

  yreq/IRequest
  (get-header [_ name]
    (get headers name))
  (method [_] method)
  (body [_] body-stream)
  (path [_] path)
  (query [_] query)
  (server-port [_] server-port)
  (server-name [_] server-name)
  (remote-addr [_] remote-addr)
  (ssl-client-cert [_] ssl-client-cert)
  (scheme [_] scheme)
  (protocol [_] protocol))

(defn make-dummy-request
  "Constructs a DummyRequest from options. Called with keyword
  arguments, a single options map, or no arguments; every key is
  optional and missing values fall back to sensible defaults. New
  fields added to DummyRequest won't break existing call sites
  as long as this constructor keeps its `:or` defaults in sync.

  Recognized keys:
    :headers         — map of header name → value
    :cookies         — map of cookie name → value
    :method          — HTTP method keyword (default :get)
    :body-stream     — InputStream for the body (used directly)
    :body-bytes      — bytes or string for the body; wrapped in a
                       ByteArrayInputStream if :body-stream is not
                       given
    :remote-addr     — string (default \"127.0.0.1\")
    :server-name     — string (default \"test\")
    :server-port     — long   (default 0)
    :scheme          — keyword (default :http)
    :protocol        — string (default \"HTTP/1.1\")
    :path            — string (default \"/test\")
    :query           — string or nil (default nil)
    :ssl-client-cert — X509Certificate or nil (default nil)"
  [& {:keys [headers cookies method body-stream body-bytes
             remote-addr server-name server-port scheme protocol
             path query ssl-client-cert]
      :or   {headers {} cookies {} method :get
             body-stream nil
             remote-addr "127.0.0.1" server-name "test" server-port 0
             scheme :http protocol "HTTP/1.1" path "/test" query nil
             ssl-client-cert nil}}]
  (let [body-stream (or body-stream
                        (when body-bytes
                          (java.io.ByteArrayInputStream.
                           (if (string? body-bytes)
                             (.getBytes ^String body-bytes "UTF-8")
                             body-bytes))))]
    (->DummyRequest headers cookies method body-stream
                    remote-addr server-name server-port
                    scheme protocol path query ssl-client-cert)))

(defn- build-rpc-params
  "Builds the params map for a command from `data` and the final request."
  [data request]
  (let [params  (reduce-kv (fn [params k v]
                             (if (qualified-keyword? k)
                               (assoc params k v)
                               params))
                           {}
                           (dissoc data ::type))
        request (update request :params merge (d/without-qualified data))]
    (-> params
        (assoc :app.rpc/request-at (ct/now))
        ;; Mirror of the production flag in `app.rpc/make-rpc-handler`:
        ;; upload maps are only trusted over multipart.
        (assoc ::rpc/is-multipart
               (str/starts-with?
                (str (yreq/get-header request "content-type"))
                "multipart/"))
        (with-meta {:app.http/request request}))))

(defn- get-supplied-request
  [data]
  (let [request (-> data meta :app.http/request)]
    ;; Non-map IRequest stubs cannot carry the body params.
    (when (map? request)
      request)))

(defn- prepare-rpc-params
  [data]
  (build-rpc-params data (or (get-supplied-request data) (make-dummy-request))))

(defn- resolve-method
  "Resolve a registered method fn from a method registry, raising the
  standard `rpc-method-not-found` error when missing."
  [registry type label]
  (let [[mdata method-fn] (get-in *system* [registry type])]
    (when-not method-fn
      (ex/raise :type :assertion
                :code :rpc-method-not-found
                :hint (str label " '" (name type) "' not found")))
    [mdata method-fn]))

(defn command!
  [{:keys [::type] :as data}]
  (let [[_ method-fn] (resolve-method :app.rpc/methods type "rpc method")
        params        (prepare-rpc-params data)]
    (try-on! (method-fn params))))

(defn command-raw!
  "Like `command!`, but returns the raw result without unwrapping it, so a test
  can read the result metadata (for example the audit props a command sets on a
  nil result). The HTTP layer unwraps it the same way in production."
  [{:keys [::type] :as data}]
  (let [[_ method-fn] (resolve-method :app.rpc/methods type "rpc method")
        params        (prepare-rpc-params data)]
    (method-fn params)))

(defn management-command!
  "Invokes a management RPC method.

  Resolves the shared-key id from an explicit `::rpc/auth-key-id`, from
  `:app.http/auth-key-id` on the data or on the supplied request, and falls
  back to the first id the method declares. The fallback lets the existing
  tests exercise the allowed path without repeating the key; a test that
  checks a rejection declares the key explicitly, including `nil`."
  [{:keys [::type] :as data}]
  (let [[mdata method-fn] (resolve-method :app.rpc/management-methods type "management rpc method")]
    (let [request (-> data meta :app.http/request)
          key-id  (cond
                    (contains? data ::rpc/auth-key-id)
                    (::rpc/auth-key-id data)

                    (contains? data :app.http/auth-key-id)
                    (:app.http/auth-key-id data)

                    (and (map? request)
                         (contains? request :app.http/auth-key-id))
                    (:app.http/auth-key-id request)

                    :else
                    (first (::rpc/allowed-shared-keys mdata)))
          data    (if (or (contains? data ::rpc/auth-key-id)
                          (nil? key-id))
                    data
                    (assoc data ::rpc/auth-key-id key-id))
          params  (prepare-rpc-params data)]
      (try-on! (method-fn params)))))

(defn command-through-middleware
  "Runs an RPC method wrapped in the HTTP trusted-origin middleware, so
  the request origin can override the config :public-uri.

  Accepts the same data map as `command!`. Its request metadata and the
  optional `:headers` and `:request-attrs` are merged into the dummy
  request before middleware runs. Explicit options take precedence."
  ([data]
   (command-through-middleware data {}))
  ([{:keys [::type] :as data} {:keys [headers request-attrs]}]
   (let [[_ method-fn] (resolve-method :app.rpc/methods type "rpc method")
         supplied      (get-supplied-request data)
         request       (-> (make-dummy-request)
                           (merge supplied request-attrs)
                           (assoc :headers (merge {} (:headers supplied) headers (:headers request-attrs))))
         handler       (fn [request]
                         (try-on! (method-fn (build-rpc-params data request))))]
     ((mw/wrap-trusted-origin handler) request))))

(def multipart-headers
  {"content-type" "multipart/form-data; boundary=test"})

(defn with-multipart
  "Attach a multipart content-type to RPC test params, declaring that the
  upload maps they carry arrived over multipart (as the production
  multipart parser would deliver them). Preserves any request metadata
  already present on the data."
  [data]
  (let [request (-> data meta :app.http/request)]
    (vary-meta data assoc :app.http/request
               (assoc (if (map? request) request {})
                      :headers (merge multipart-headers
                                      (when (map? request)
                                        (:headers request)))))))

(defn multipart-command!
  "Like `command!` but declares the request as multipart, for calls that
  carry upload maps (`:file`, `:content`, `:media`)."
  [data]
  (command! (with-multipart data)))

(defn multipart-management-command!
  "Like `management-command!` but declares the request as multipart."
  [data]
  (management-command! (with-multipart data)))

(defn run-task!
  "Execute a job handler directly (in-process, no row): the handler gets a
  nil context, because there is no job to describe."
  ([name]
   (run-task! name {}))
  ([name params]
   (jobs/invoke (-> *system*
                    (assoc ::jobs/name name)
                    (assoc ::jobs/params params)))))

(defn run-legacy-file-gc
  "Exercise the cleanup implementation without invoking the paused worker job."
  [params]
  (fgc/execute *system* params))

(defn get-purge-job-name
  [object]
  (if (= :team-font-variant object)
    "purge-team-font"
    (str "purge-" (name object))))

(defn claim-job
  "Claim the specified ready job without executing its neighbors."
  [cfg job-id]
  (let [{:keys [tenant queue name delivery-mode]} (db/get* cfg :job {:id job-id})]
    (when (= "postgres" delivery-mode)
      (db/tx-run! (db/own-transaction cfg)
                  (fn [tx-cfg]
                    ;; Simulate other workers holding the neighboring rows.
                    ;; The real claim still decides whether the target is ready.
                    (db/exec! tx-cfg ["SELECT id FROM job
                                       WHERE tenant = ? AND queue = ? AND name = ? AND id <> ?
                                         AND delivery_mode = 'postgres' AND status IN ('new', 'retry')
                                       FOR UPDATE SKIP LOCKED" tenant queue name job-id])
                    (let [job (jobs/claim cfg {:tenant tenant
                                               :queue queue
                                               :names [name]})]
                      (assert (or (nil? job) (= job-id (:id job))) "expected to claim the selected job")
                      job))))))

(defn execute-job
  "Claim and settle a test job, returning its decoded ledger state."
  [cfg {:keys [id]}]
  (let [job     (or (claim-job cfg id)
                    (throw (ex-info "Expected a ready test job" {:job-id id})))
        cfg     (assoc cfg ::jobs/attempt-token (:attempt-token job))
        outcome (#'runner/execute-job cfg job {:heartbeat-sink (constantly true)})]
    (#'runner/save-outcome cfg job outcome)
    (update (jobs/get-job cfg id) :error jobs/decode-job-error)))

(def sql:pending-jobs
  "select * from job
    where status = 'new'
    order by priority desc, scheduled_at")

(defn run-pending-jobs
  "Exercise handler side effects for pending fixtures, including delayed
   jobs, without claiming or changing their ledger state. Test the actual
   runner separately when the lifecycle or schedule is part of the contract."
  []
  (db/tx-run! *system*
              (fn [{:keys [::db/conn]}]
                (let [jobs-rows (db/exec! conn [sql:pending-jobs])]
                  (doseq [row jobs-rows]
                    (jobs/invoke (-> *system*
                                     ;; the row stores a string; invoke
                                     ;; takes the canonical keyword
                                     (assoc ::jobs/name (keyword (:name row)))
                                     (assoc ::jobs/params (:params row))
                                     (assoc ::jobs/context (jobs/make-context row)))))))))

(defn wait-for
  "Poll `pred` until it holds, up to `timeout` ms (5 s by default). Answers
  true when it held, false on timeout."
  ([pred] (wait-for pred 5000))
  ([pred timeout]
   (let [deadline (+ (System/currentTimeMillis) timeout)]
     (loop []
       (cond
         (pred) true
         (< (System/currentTimeMillis) deadline) (do (Thread/sleep 10) (recur))
         :else false)))))

(defn metrics-stub
  "A metrics instance with no collectors, where every `run!` is a no-op."
  []
  (reify metrics/IMetrics
    (get-handler [_] nil)
    (get-collector [_ _] nil)
    (get-registry [_] nil)))

(defn init-climit
  "Build a concurrency limiter component from an inline config map. The
  optional second argument is the metrics instance to publish to (a
  `metrics-stub` by default, where every `run!` is a no-op).

  The root limiters are added with permits that no test reaches: every
  request goes through them, and a test that does not list them would log a
  warning per request."
  ([config]
   (init-climit config (metrics-stub)))
  ([config metrics]
   (let [file (doto (java.io.File/createTempFile "climit" ".edn")
                (.deleteOnExit))]
     (spit file (pr-str (merge {:root/global {:permits 1000 :timeout 3000}
                                :root/by-profile {:permits 1000 :timeout 3000}}
                               config)))
     (ig/init-key ::rpc/climit
                  {::climit/enabled true
                   ::climit/config (.getAbsolutePath file)
                   ::metrics/metrics metrics}))))

(defmacro with-climit
  "Build a concurrency limiter from an inline config map, run the body and
  halt it, so the republisher thread it starts never outlives the test. An
  optional third binding element is the metrics instance to publish to."
  [[sym config & [metrics]] & body]
  `(let [~sym (init-climit ~config ~@(when metrics [metrics]))]
     (try
       ~@body
       (finally
         (ig/halt-key! ::rpc/climit ~sym)))))

;; --- UTILS

(defn print-error!
  [error]
  (let [data (ex-data error)]
    (cond
      (= :spec-validation (:code data))
      (println
       (us/pretty-explain data))

      (= :params-validation (:code data))
      (println
       (sm/humanize-explain (::sm/explain data)))

      (= :data-validation (:code data))
      (println
       (sm/humanize-explain (::sm/explain data)))

      (= :service-error (:type data))
      (print-error! (.getCause ^Throwable error))

      :else
      (.printStackTrace ^Throwable error))))

(defn print-result!
  [{:keys [error result]}]
  (if error
    (do
      (println "====> START ERROR")
      (print-error! error)
      (println "====> END ERROR"))
    (do
      (println "====> START RESPONSE")
      (pp/pprint result)
      (println "====> END RESPONSE"))))

(defn exception?
  [v]
  (instance? Throwable v))

(defn ex-info?
  [v]
  (ex/error? v))

(defn ex-type
  [e]
  (:type (ex-data e)))

(defn ex-code
  [e]
  (:code (ex-data e)))

(defn ex-of-type?
  [e type]
  (let [data (ex-data e)]
    (= type (:type data))))

(defn ex-of-code?
  [e code]
  (let [data (ex-data e)]
    (= code (:code data))))

(defn ex-with-code?
  [e code]
  (let [data (ex-data e)]
    (= code (:code data))))

(defn success?
  [{:keys [result error]}]
  (nil? error))

(defn tempfile
  [source]
  (let [rsc (io/resource source)
        tmp (fs/create-tempfile :dir (get-test-tmp-dir) :prefix "test-")]
    (io/copy (io/file rsc)
             (io/file tmp))
    tmp))

(defmacro with-temp-file
  "Evaluate `body` with `sym` bound to the path of a temporary file that
   holds `content`. The file is created under /tmp/penpot, one of the two
   places the upload validation accepts (/tmp/undertow is the other one),
   and it is deleted when the body ends, also when it throws."
  [[sym content] & body]
  `(let [path# (fs/create-tempfile :dir (get-test-tmp-dir) :prefix "penpot-test-")]
     (try
       (spit (str path#) ~content :encoding "UTF-8")
       (let [~sym path#]
         ~@body)
       (finally
         (when (fs/exists? path#)
           (fs/delete path#))))))

(defn pause
  []
  (let [^java.io.Console cnsl (System/console)]
    (println "[waiting RETURN]")
    (.readLine cnsl)
    nil))

(defn db-exec!
  [sql]
  (db/exec! *pool* sql))

(defn db-exec-one!
  [sql]
  (db/exec-one! *pool* sql))

(defn db-delete!
  [& params]
  (apply db/delete! *pool* params))

(defn db-update!
  [& params]
  (apply db/update! *pool* params))

(defn db-insert!
  [& params]
  (apply db/insert! *pool* params))

(defn check-upload-admission
  "Stop before the first Storage read. Check the committed deadline and
  session locks from a separate connection in an otherwise idle test pool."
  [request ids during-read]
  (let [active    #(:active-connections (db/pool-stats *pool*))
        before    (active)
        earliest  (:deadline (db-exec-one! ["SELECT now() + interval '1 hour' AS deadline"]))
        reading   (promise)
        release   (promise)
        get-bytes sto/get-object-bytes]
    (with-redefs [sto/get-object-bytes (fn [storage object]
                                         (deliver reading true)
                                         (when-not (deref release 15000 false)
                                           (throw (ex-info "Timed out waiting to copy upload" {})))
                                         (get-bytes storage object nil))]
      (let [worker (future (command! request))]
        (try
          (t/is (true? (deref reading 10000 false)))
          (t/is (= before (active)))
          (db/tx-run! *system*
                      (fn [{:keys [::db/conn]}]
                        (let [latest (:deadline (db/exec-one! conn ["SELECT now() + interval '1 hour' AS deadline"]))]
                          (doseq [id ids]
                            (let [row (db/get conn :upload-session {:id id} {::db/remove-deleted false})]
                              (t/is (and (:deleted-at row)
                                         (<= (inst-ms earliest) (inst-ms (:deleted-at row)) (inst-ms latest))))
                              (t/is (= id (:id (db/exec-one! conn ["SELECT id FROM upload_session WHERE id = ? FOR UPDATE NOWAIT" id])))))))))
          (during-read)
          (finally
            (deliver release true)
            (t/is (success? (deref worker 15000 {:error :timeout})))))))))

(defn stage-chunked-upload
  "Stage a file or bytes as one upload chunk and return the session UUID."
  [profile-id content]
  (let [upload-id (uuid/next)
        object    (sto/put-object! (sto/resolve *system*)
                                   {::sto/content (sto/content content)
                                    :bucket       sto/upload-session-bucket
                                    :content-type "application/zip"})]
    (db-insert! :upload-session
                {:id upload-id :profile-id profile-id :total-chunks 1})
    (db-insert! :upload-session-chunk
                {:session-id upload-id :chunk-index 0 :object-id (:id object)})
    upload-id))

(defn revision-payload
  "Build a canonical revision payload for a fixture with an unknown base."
  [redo-changes]
  {:commits [{:id           (uuid/next)
              :base-revn    nil
              :undo-group   nil
              :tags         []
              :redo-changes redo-changes}]})

(defn insert-history
  "Insert paired history fixtures. Pass a payload to override the default
  snapshot or revision payload."
  ([row]
   (insert-history row (if (= 1 (:kind row))
                         {:type "snapshot" :data (or (:data row) (blob/encode {:pages []}))}
                         {:type "revision"
                          :data (blob/encode (revision-payload (or (some-> (:changes row) blob/decode) [])))})))
  ([row payload]
   (let [id  (or (:id row) (uuid/next))
         key {:file-id (:file-id row) :id id}]
     (db/tx-run! *pool*
                 (fn [{:keys [::db/conn]}]
                   (let [history (db/insert! conn :file-change (merge row key))]
                     (db/insert! conn :file-data (merge {:backend "db" :deleted-at (:deleted-at row)}
                                                        payload key))
                     history))))))

(defn mark-revision-for-catch-up
  "Give a specific revision fixture the proof consumed by get-file-changes."
  [file-id id vern]
  (db-exec! ["UPDATE file_data
                 SET metadata = jsonb_set(coalesce(metadata, '{}'::jsonb),
                                          '{catch-up-vern}', to_jsonb(?::integer))
               WHERE file_id = ? AND id = ? AND type = 'revision'"
             vern file-id id]))

(defn db-delete!
  [& params]
  (apply db/delete! *pool* params))

(defn db-force-delete
  "Deletes rows whose table is guarded by `raise_deletion_protection`,
  inside a transaction that disables the guard. Test-only escape hatch:
  production delete paths disable protection in their own transaction
  (see `app.jobs.gc`)."
  [& params]
  (db/tx-run! *pool*
              (fn [{:keys [::db/conn]}]
                (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                (apply db/delete! conn params))))

(defn delete-snapshot-base-revisions
  "Unpin a test file's snapshots without dropping the base source FK or ordinary revisions."
  [cfg file-id]
  (db/exec! cfg ["WITH revisions AS (
                    DELETE FROM file_change AS r USING file_change AS s
                      WHERE r.file_id = ? AND s.file_id = r.file_id
                        AND s.id = r.base_source_change_id AND s.kind = 1
                  RETURNING r.file_id, r.id
                  )
                  DELETE FROM file_data AS d USING revisions AS r
                   WHERE d.file_id = r.file_id AND d.id = r.id"
                 file-id]))

(defn delete-file-snapshots
  "Remove a test file's snapshots and their dependent base revisions."
  [file-id]
  (db/tx-run! *pool*
              (fn [{:keys [::db/conn] :as cfg}]
                (delete-snapshot-base-revisions cfg file-id)
                (db/delete! conn :file-change {:file-id file-id :kind 1})
                (db/delete! conn :file-data {:file-id file-id :type "snapshot"}))))

(defn delete-initial-file-base
  "Remove only R0 and S0 from a fixture for legacy collection, without changing the head."
  [file-id]
  (db/tx-run! *pool*
              (fn [{:keys [::db/conn]}]
                (when-let [{:keys [id base-source-change-id]}
                           (db/exec-one! conn ["DELETE FROM file_change AS r USING file_change AS s
                                                  WHERE r.file_id = ? AND r.branch_id = ?
                                                    AND r.kind = 2 AND r.revn = 0
                                                    AND s.file_id = r.file_id AND s.id = r.base_source_change_id AND s.kind = 1
                                              RETURNING r.id, r.base_source_change_id"
                                               file-id uuid/zero])]
                  (db/delete! conn :file-change {:file-id file-id :id base-source-change-id})
                  (db/exec! conn ["DELETE FROM file_data WHERE file_id = ? AND id IN (?, ?)"
                                  file-id id base-source-change-id])))))

(defn store-file-data-in-storage
  "Give a test a specific storage-backed payload without running the offload job."
  [file-id id]
  (db/tx-run! *system*
              (fn [cfg]
                (db/get* cfg :file {:id file-id} {::db/for-update true})
                (let [row      (db/get* cfg :file-data {:file-id file-id :id id})
                      metadata (fdata/decode-metadata (:metadata row))]
                  (fdata/upsert! cfg (cond-> (-> (dissoc row :metadata)
                                                 (assoc :backend "storage"
                                                        :storage-object-id (:storage-object-id row)))
                                       (some? metadata) (assoc :metadata metadata)))))))

(defn db-query
  [& params]
  (apply db/query *pool* params))

(defn db-get
  [& params]
  (apply db/get* *pool* params))

(defn read-recording-sql
  "Run `f` and return [result sqls], where `sqls` are the SQL statements of
  every `db/get-with-sql` call. Those are exactly the file reads of
  `binfile.common/get-file`: the fragment loads go through `db/get*`."
  [f]
  (let [sqls (atom [])]
    (with-redefs [db/get-with-sql
                  (let [orig db/get-with-sql]
                    (fn [ds sql & opts]
                      (swap! sqls conj (first sql))
                      (apply orig ds sql opts)))]
      [(f) @sqls])))

(defn sleep
  [ms-or-duration]
  (Thread/sleep (inst-ms (ct/duration ms-or-duration))))

(defn config-get-mock
  [data]
  (fn
    ([key]
     (get data key (get cf/config key)))
    ([key default]
     (get data key (get cf/config key default)))))

(defn reset-mock!
  [m]
  (swap! m (fn [m]
             (-> m
                 (assoc :called? false)
                 (assoc :call-count 0)
                 (assoc :return-list [])
                 (assoc :call-args nil)
                 (assoc :call-args-list [])))))

(defn- slurp'
  [input & opts]
  (let [sw (java.io.StringWriter.)]
    (with-open [^java.io.Reader r (java.io.InputStreamReader. input "UTF-8")]
      (io/copy r sw)
      (.toString sw))))

(defn parse-sse
  [content]
  (let [state
        (reduce (fn [{:keys [events data event id] :as state} line]
                  (cond
                    ;; empty line → dispatch event if we have data
                    (str/blank? line)
                    (if (seq data)
                      (-> state
                          (update :events conj {:event (or event "message")
                                                :data (-> (str/join "\n" data))})
                          (assoc :data [] :event nil))
                      state)

                    ;; comment line (starts with :)
                    (str/starts-with? line ":")
                    state

                    :else
                    (let [[field raw-value] (str/split line #":" 2)
                          value (some-> raw-value (str/replace #"^ " ""))]
                      (case field
                        "data"  (update state :data conj (or value ""))
                        "event" (assoc state :event value)
                        ;; ignore retry and unknown fields
                        state))))
                {:events [] :data [] :event nil}
                (str/split content #"\r?\n"))

        ;; handle unterminated last event (no trailing blank line)
        state (if (seq (:data state))
                (update state :events conj
                        {:event (or (:event state) "message")
                         :data (str/join "\n" (:data state))})
                state)]

    (:events state)))

(defn consume-sse
  [callback]
  (let [{:keys [::yres/status ::yres/body ::yres/headers] :as response} (callback {})
        output (PipedOutputStream.)
        input  (PipedInputStream. output)]

    (try
      (px/exec! :virtual #(rcp/write-body-to-stream body nil output))
      (into []
            (map (fn [{:keys [event data]}]
                   (d/vec2 (keyword event)
                           (tr/decode-str data))))
            (parse-sse (slurp' input)))
      (finally
        (.close input)))))

(defn request-restore
  [profile file]
  (let [result (command! {::type :restore-deleted-team-files
                          ::rpc/profile-id (:id profile)
                          :team-id (:default-team-id profile)
                          :ids #{(:id file)}})]
    (t/is (nil? (:error result)))
    (let [[event data] (peek (consume-sse (:result result)))]
      (t/is (= (if (set? data) :end :error) event))
      data)))
