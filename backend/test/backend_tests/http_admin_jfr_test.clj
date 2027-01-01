;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.http-admin-jfr-test
  (:require
   [app.common.json :as json]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http :as http]
   [app.http.client :as client]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.main :as main]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]
   [datoteka.fs :as fs]
   [integrant.core :as ig]
   [yetti.adapter :as yt])
  (:import
   io.undertow.Undertow$ListenerInfo
   java.net.InetSocketAddress
   java.nio.file.attribute.FileAttribute
   java.nio.file.attribute.PosixFilePermissions
   java.nio.file.Files
   java.nio.file.LinkOption
   java.nio.file.Path
   java.time.Duration
   java.time.Instant
   java.util.Arrays
   java.util.Base64
   java.util.concurrent.Executors))

(def ^:dynamic *base-uri* nil)
(def ^:dynamic *operator* nil)
(def ^:dynamic *member* nil)
(def ^:dynamic *local-dir* nil)

(def ^:private submit-audit audit/submit)

(defn- get-paths
  [^Path dir]
  (with-open [paths (Files/walk dir (make-array java.nio.file.FileVisitOption 0))]
    (vec (iterator-seq (.iterator paths)))))

(defn- with-profiles-and-local-dir
  [run]
  (let [operator (th/create-profile* 1 {:is-active true})
        member   (th/create-profile* 2 {:is-active true})
        attrs    (PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rwx------"))
        dir      (Files/createTempDirectory (th/get-test-tmp-dir) "admin-jfr-"
                                            (into-array FileAttribute [attrs]))]
    (try
      (binding [*operator* operator
                *member* member
                *local-dir* dir
                cf/config (assoc cf/config
                                 :superusers #{(:email operator)}
                                 :jfr-local-dir (str dir))]
        (run))
      (finally
        (run! #(Files/deleteIfExists %) (rseq (get-paths dir)))))))

(t/use-fixtures :once (t/compose-fixtures
                       (partial th/init-config [:enable-access-tokens
                                                :enable-client-header-check-middleware])
                       th/init-system))
(t/use-fixtures :each th/database-reset with-profiles-and-local-dir)

(defn- with-router
  [flags run]
  (th/with-audit-config flags [audit/submit submit-audit]
    (let [config (-> main/system-config
                     (select-keys [:app.auth/superusers :app.rpc/admin-methods
                                   :app.rpc/routes :app.http/router :app.features.jfr/service])
                     (assoc-in [:app.features.jfr/service :dir] (cf/get :jfr-local-dir)))
          config (update-vals config
                              (fn [params]
                                (update-vals params
                                             (fn [value]
                                               (if (and (ig/ref? value)
                                                        (not (contains? config (ig/ref-key value))))
                                                 (get th/*system* (ig/ref-key value))
                                                 value)))))
          system (ig/init (ig/expand config))]
      (try
        ;; Query parsing and streamed bodies need a real Undertow exchange.
        (let [handler (#'http/router-handler (:app.http/router system))]
          (with-open [executor (Executors/newVirtualThreadPerTaskExecutor)]
            (let [server (yt/start! (yt/server (bound-fn [request] (handler request))
                                               {:http/host "127.0.0.1"
                                                :http/port 0
                                                :xnio/io-threads 1
                                                :xnio/dispatch executor}))]
              (try
                (let [listener (first (.getListenerInfo server))
                      address  (.getAddress ^Undertow$ListenerInfo listener)]
                  (binding [*base-uri* (str "http://127.0.0.1:" (.getPort ^InetSocketAddress address))]
                    (run)))
                (finally
                  (yt/stop! server))))))
        (finally
          (ig/halt! system))))))

(defn- with-jfr-router
  [run]
  (with-router (conj cf/flags :admin-jfr :nexus) run))

(defn- session-auth
  [profile]
  (let [session (session/create-session (:app.http.session/manager th/*system*)
                                        {:profile-id (:id profile)})
        token   (:token (#'session/assign-token th/*system* session))]
    {"cookie" (str (cf/get :auth-token-cookie-name) "=" token)}))

(defn- token-auth
  [issued]
  {"authorization" (str "Token " (:token issued))})

(defn- request
  [path auth & {:keys [method query params response-type]}]
  (let [request (cond-> {:uri (str *base-uri* path (when query (str "?" query)))
                         :method (or method :get)
                         :timeout 10000
                         :headers (merge {"accept" "application/json" "x-client" "admin-jfr-test"}
                                         auth)}
                  (some? params) (-> (assoc-in [:headers "content-type"] "application/json")
                                     (assoc :body (json/encode params :key-fn json/write-camel-key))))]
    (client/send! (:app.http.client/client th/*system*) request
                  (cond-> {} response-type (assoc :response-type response-type)))))

(defn- admin
  [method-name auth & {:as opts}]
  (request (str "/api/admin/methods/" method-name) auth opts))

(defn- get-body
  [response]
  (t/is (= "application/json" (get-in response [:headers "content-type"])))
  (json/decode (:body response) :key-fn json/read-kebab-key))

(defn- issue-token
  [auth owner permission]
  (let [response (admin "create-admin-token" auth :method :post
                        :params {:name permission
                                 :profile-id (:id owner)
                                 :perms [permission]})]
    (t/is (= 200 (:status response)))
    (get-body response)))

(defn- start-recording
  [auth duration]
  (admin "start-jfr-recording" auth :method :post
         :params {:duration-seconds duration}))

(defn- encode-id
  [^bytes bytes]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes))

(defn- decode-id
  [^String id]
  (.decode (Base64/getUrlDecoder) id))

(defn- recording-query
  [{:keys [recording-id]}]
  (str "recording-id=" recording-id))

(defn- change-id-byte
  [capture offset]
  (let [bytes (decode-id (:recording-id capture))]
    (aset-byte bytes offset (byte (bit-xor (aget bytes offset) 1)))
    (assoc capture :recording-id (encode-id bytes))))

(defn- get-ready-recording
  [auth query]
  (let [latest (volatile! nil)]
    (th/wait-for (fn []
                   (let [response (admin "get-jfr-recording-status" auth :query query)
                         body     (get-body response)]
                     (vreset! latest body)
                     (or (not= 200 (:status response))
                         (contains? #{"ready" "failed"} (:status body)))))
                 15000)
    @latest))

(defn- get-jfr-paths
  []
  (filterv #(str/ends-with? (str %) ".jfr") (get-paths *local-dir*)))

(defn- get-audit-events
  []
  (mapv #(-> %
             (update :props db/decode-transit-pgobject)
             (update :context db/decode-transit-pgobject))
        (th/db-exec! ["SELECT * FROM audit_log WHERE name IN (?, ?)"
                      "admin-start-jfr-recording" "admin-download-jfr-recording"])))

(defn- with-audit-insert-failure
  [event-name run]
  (let [insert db/insert!]
    (with-redefs [db/insert! (fn [cfg table params & opts]
                               (if (and (= :audit-log table) (= event-name (:name params)))
                                 (throw (ex-info "Test audit insert failure" {}))
                                 (apply insert cfg table params opts)))]
      (run))))

(t/deftest disabled-jfr-does-not-register-methods-or-create-a-directory
  (let [dir (.resolve ^Path *local-dir* "recordings")]
    (binding [cf/config (assoc cf/config :jfr-local-dir (str dir))]
      (with-router (disj (conj cf/flags :nexus) :admin-jfr)
        (fn []
          (let [operator (session-auth *operator*)
                query    (recording-query {:recording-id (encode-id (byte-array 32))})]
            (t/is (= ["admin:get-team"] (get-body (admin "get-admin-permissions" operator))))
            (t/is (= 404 (:status (start-recording operator 1))))
            (t/is (= 404 (:status (admin "get-jfr-recording-status" operator :query query))))
            (t/is (= 404 (:status (admin "get-jfr-recording" operator :query query))))
            (t/is (not (Files/exists dir (make-array LinkOption 0))))))))))

(t/deftest jfr-requires-persistent-audit
  (with-router (conj (disj cf/flags :nexus :admin-console) :admin-jfr)
    (fn []
      (let [operator (session-auth *operator*)]
        (t/is (= ["admin:get-team"] (get-body (admin "get-admin-permissions" operator))))
        (t/is (= 404 (:status (start-recording operator 1))))
        (t/is (= [*local-dir*] (get-paths *local-dir*)))))))

(defn- get-permissions-for-jfr-dir
  [dir]
  (binding [cf/config (assoc cf/config :jfr-local-dir (str dir))]
    (let [permissions (volatile! nil)]
      (with-jfr-router
        (fn []
          (vreset! permissions (get-body (admin "get-admin-permissions" (session-auth *operator*))))))
      @permissions)))

(t/deftest jfr-rejects-a-relative-recording-directory
  (binding [fs/*cwd* (fs/parent *local-dir*)]
    (t/is (= ["admin:get-team"] (get-permissions-for-jfr-dir (fs/name *local-dir*))))))

(t/deftest jfr-rejects-a-directory-with-nonprivate-permissions
  (let [dir (fs/create-dir (fs/join *local-dir* "recordings") :perms "rwxr-x---")]
    ;; Set permissions explicitly so the process umask cannot make this private.
    (Files/setPosixFilePermissions dir (PosixFilePermissions/fromString "rwxr-x---"))
    (t/is (= ["admin:get-team"] (get-permissions-for-jfr-dir dir)))))

(t/deftest jfr-rejects-a-symbolic-link-as-the-recording-directory
  (let [dir  (fs/create-dir (fs/join *local-dir* "recordings") :perms "rwx------")
        link (fs/create-symlink (fs/join *local-dir* "link") dir)]
    (t/is (= ["admin:get-team"] (get-permissions-for-jfr-dir link)))))

(t/deftest jfr-rejects-a-symbolic-link-in-a-recording-directory-parent
  (let [parent (fs/create-dir (fs/join *local-dir* "parent") :perms "rwx------")
        _      (fs/create-dir (fs/join parent "recordings") :perms "rwx------")
        link   (fs/create-symlink (fs/join *local-dir* "link") parent)]
    (t/is (= ["admin:get-team"]
             (get-permissions-for-jfr-dir (fs/join link "recordings"))))))

(t/deftest jfr-startup-cleans-only-matching-orphan-entries
  (let [artifact (fn [suffix] (fs/join *local-dir* (str "capture-" (uuid/next) suffix)))
        finished (fs/create-file (artifact ".jfr"))
        partial  (fs/create-file (artifact ".part"))
        other    (fs/create-file (fs/join *local-dir* "unrelated.jfr"))
        dir      (fs/create-dir (artifact ".jfr") :perms "rwx------")
        child    (fs/create-file (fs/join dir "keep"))]
    (t/is (some #{"admin:start-jfr-recording"} (get-permissions-for-jfr-dir *local-dir*)))
    (t/is (not (fs/exists? finished)))
    (t/is (not (fs/exists? partial)))
    (t/is (fs/exists? other))
    (t/is (fs/exists? child))))

(t/deftest jfr-rejects-anonymous-requests-ordinary-sessions-and-personal-tokens
  (with-jfr-router
    (fn []
      (let [member   (session-auth *member*)
            personal (-> (request "/api/main/methods/create-access-token" member
                                  :method :post :params {:name "Personal token"})
                         get-body
                         token-auth)]
        (t/is (= 401 (:status (start-recording nil 1))))
        (t/is (= 403 (:status (start-recording member 1))))
        (t/is (= 403 (:status (start-recording personal 1))))
        (t/is (empty? (get-audit-events)))))))

(t/deftest jfr-validates-the-start-and-lookup-parameters
  (with-jfr-router
    (fn []
      (let [operator (session-auth *operator*)
            query    (recording-query {:recording-id (encode-id (byte-array 32))})]
        (t/is (= 400 (:status (start-recording operator 0))))
        (t/is (= 400 (:status (start-recording operator 121))))
        (t/is (= 400 (:status (admin "start-jfr-recording" operator :method :post
                                     :params {:duration-seconds 1 :path "recording.jfr"}))))
        (t/is (= 400 (:status (admin "get-jfr-recording-status" operator))))
        (t/is (= 400 (:status (admin "get-jfr-recording" operator :query (str query "&path=recording.jfr")))))
        (t/is (= 400 (:status (admin "get-jfr-recording-status" operator
                                     :query (str query "&instance-id=" (uuid/next))))))
        (t/is (empty? (get-audit-events)))))))

(t/deftest jfr-rejects-a-malformed-recording-id
  (with-jfr-router
    (fn []
      (let [operator (session-auth *operator*)
            response (admin "get-jfr-recording-status" operator :query "recording-id=invalid")]
        (t/is (= 400 (:status response)))
        (t/is (= "params-validation" (:code (get-body response))))))))

(t/deftest jfr-rejects-a-noncanonical-recording-id
  (with-jfr-router
    (fn []
      (let [operator (session-auth *operator*)
            id       (encode-id (byte-array 32))
            query    (str "recording-id=" (subs id 0 42) "B")
            response (admin "get-jfr-recording" operator :query query)]
        (t/is (= 400 (:status response)))
        (t/is (= "params-validation" (:code (get-body response))))))))

(t/deftest jfr-rejects-extra-characters-around-a-recording-id
  (with-jfr-router
    (fn []
      (let [operator (session-auth *operator*)
            query    (str "recording-id=" (encode-id (byte-array 32)) "AA")
            response (admin "get-jfr-recording-status" operator :query query)]
        (t/is (= 400 (:status response)))
        (t/is (= "params-validation" (:code (get-body response))))))))

(t/deftest jfr-rejects-wrong-jvm-unknown-capture-and-premature-download
  (with-jfr-router
    (fn []
      (let [operator (session-auth *operator*)
            started  (admin "start-jfr-recording" operator :method :post :params {})
            capture  (get-body started)
            query    (recording-query capture)]
        (t/is (= 200 (:status started)))
        (t/is (= (Duration/ofSeconds 30)
                 (Duration/between (Instant/parse (:started-at capture))
                                   (Instant/parse (:ends-at capture)))))
        (let [response (admin "get-jfr-recording" operator :query query)]
          (t/is (= 400 (:status response)))
          (t/is (= "jfr-recording-not-ready" (:code (get-body response)))))
        (let [wrong-jvm (recording-query (change-id-byte capture 0))
              status    (admin "get-jfr-recording-status" operator :query wrong-jvm)
              download  (admin "get-jfr-recording" operator :query wrong-jvm)]
          (t/is (= 400 (:status status) (:status download)))
          (t/is (= "jfr-instance-mismatch" (:code (get-body status)) (:code (get-body download)))))
        (let [missing  (recording-query (change-id-byte capture 16))
              status   (admin "get-jfr-recording-status" operator :query missing)
              download (admin "get-jfr-recording" operator :query missing)]
          (t/is (= 404 (:status status) (:status download)))
          (t/is (= "jfr-recording-not-found" (:code (get-body status)) (:code (get-body download)))))))))

(t/deftest delegated-jfr-permissions-stay-separate-and-download-matches-the-local-file
  (with-router (conj cf/flags :admin-jfr :nexus :telemetry)
    (fn []
      (let [operator      (session-auth *operator*)
            permissions   (get-body (admin "get-admin-permissions" operator))
            starter-token (issue-token operator *member* "admin:start-jfr-recording")
            status-token  (issue-token operator *member* "admin:get-jfr-recording-status")
            reader-token  (issue-token operator *operator* "admin:get-jfr-recording")
            starter       (token-auth starter-token)
            status        (token-auth status-token)
            reader        (token-auth reader-token)
            started       (start-recording starter 1)
            capture       (get-body started)
            query         (recording-query capture)]
        (t/is (= #{"admin:get-team" "admin:start-jfr-recording"
                   "admin:get-jfr-recording-status" "admin:get-jfr-recording"}
                 (set permissions)))
        (t/is (= 200 (:status started)))
        (t/is (re-matches #"[A-Za-z0-9_-]{43}" (:recording-id capture)))
        (t/is (not (contains? capture :instance-id)))
        (t/is (= "recording" (:status capture)))
        (t/is (some? (:started-at capture)))
        (t/is (some? (:ends-at capture)))
        (t/is (= 403 (:status (admin "get-jfr-recording-status" starter :query query))))
        (t/is (= 403 (:status (admin "get-jfr-recording" starter :query query))))
        (t/is (= 403 (:status (admin "get-jfr-recording" starter :query query :method :head))))
        (t/is (= 403 (:status (start-recording status 1))))
        (t/is (= 403 (:status (admin "get-jfr-recording" status :query query))))
        (t/is (= 403 (:status (start-recording reader 1))))
        (t/is (= 403 (:status (admin "get-jfr-recording-status" reader :query query))))
        (let [ready (get-ready-recording status query)]
          (t/is (= "ready" (:status ready)) (pr-str ready))
          (t/is (= (:recording-id capture) (:recording-id ready)))
          (t/is (not (contains? ready :instance-id)))
          (when (= "ready" (:status ready))
            (let [download       (admin "get-jfr-recording" reader :query query :response-type :byte-array)
                  headers        (:headers download)
                  ^bytes bytes   (:body download)
                  [file :as all] (get-jfr-paths)]
              (t/is (= 200 (:status download)))
              (t/is (= "application/octet-stream" (get headers "content-type")))
              (t/is (= "no-store" (get headers "cache-control")))
              (t/is (= (str "attachment; filename=\"penpot-" (:recording-id capture) ".jfr\"")
                       (get headers "content-disposition")))
              (t/is (= 1 (count all)))
              (t/is (= (:size-bytes ready) (alength bytes)))
              (t/is (= (str (alength bytes)) (get headers "content-length")))
              (t/is (pos? (alength bytes)))
              (when file
                (t/is (Arrays/equals (Files/readAllBytes file) bytes)))

              (let [events (get-audit-events)
                    bytes  (decode-id (:recording-id capture))
                    ids    {:instance-id (uuid/from-bytes (Arrays/copyOfRange bytes 0 16))
                            :recording-id (uuid/from-bytes (Arrays/copyOfRange bytes 16 32))}]
                (t/is (= {"admin-start-jfr-recording" 1 "admin-download-jfr-recording" 1}
                         (frequencies (map :name events))))
                (doseq [{:keys [name source profile-id props context tracked-at]} events]
                  (let [start? (= name "admin-start-jfr-recording")
                        issued (if start? starter-token reader-token)
                        owner  (if start? *member* *operator*)]
                    (t/is (= "backend" source))
                    (t/is (= (:id owner) profile-id))
                    (t/is (= (:id issued) (:access-token-id context)))
                    (t/is (= "admin" (:access-token-type context)))
                    (t/is (some? (:request-id context)))
                    (t/is (some? tracked-at))
                    (t/is (= ids (select-keys props [:instance-id :recording-id])))
                    (t/is (every? #{:instance-id :recording-id :started-at :ends-at} (keys props)))
                    (t/is (not (str/includes? (pr-str context) (:token issued)))))))

              (let [head (admin "get-jfr-recording" reader :query query :method :head
                                :response-type :byte-array)
                    keys ["content-type" "content-disposition" "content-length" "cache-control"]]
                (t/is (= 200 (:status head)))
                (t/is (= (select-keys headers keys) (select-keys (:headers head) keys)))
                (t/is (zero? (alength ^bytes (:body head))))))))))))

(t/deftest jfr-start-audit-failure-releases-the-capture-slot
  (with-jfr-router
    (fn []
      (let [operator (session-auth *operator*)]
        (with-audit-insert-failure "admin-start-jfr-recording"
          (fn []
            (t/is (= 500 (:status (start-recording operator 30))))))
        (t/is (empty? (get-audit-events)))
        (t/is (empty? (get-jfr-paths)))
        (t/is (= 200 (:status (start-recording operator 1))))))))

(t/deftest jfr-download-audit-failure-does-not-send-the-artifact
  (with-jfr-router
    (fn []
      (let [operator (session-auth *operator*)
            response (start-recording operator 1)
            query    (recording-query (get-body response))
            ready    (get-ready-recording operator query)]
        (t/is (= 200 (:status response)))
        (t/is (= "ready" (:status ready)) (pr-str ready))
        (when (= "ready" (:status ready))
          (with-audit-insert-failure "admin-download-jfr-recording"
            (fn []
              (let [response (admin "get-jfr-recording" operator :query query)]
                (t/is (= 500 (:status response)))
                (t/is (nil? (get-in response [:headers "content-disposition"])))
                (get-body response))))
          (t/is (= ["admin-start-jfr-recording"] (mapv :name (get-audit-events))))
          (t/is (= 200 (:status (admin "get-jfr-recording" operator :query query
                                       :response-type :byte-array)))))))))
