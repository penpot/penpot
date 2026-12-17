;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.config
  (:refer-clojure :exclude [get])
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.flags :as flags]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.common.version :as v]
   [app.util.overrides]
   [clojure.core :as c]
   [clojure.java.io :as io]
   [clojure.string :as cstr]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [environ.core :refer [env]]
   [integrant.core :as ig])
  (:import
   java.net.URI
   java.net.URISyntaxException))

(defmethod ig/init-key :default
  [_ data]
  (d/without-nils data))

(defmethod ig/expand-key :default
  [k v]
  {k (if (map? v)
       (d/without-nils v)
       v)})

(def default
  {:database-uri "postgresql://postgres/penpot"
   :database-username "penpot"
   :database-password "penpot"

   :default-blob-version 4

   :rpc-rlimit-config "resources/rlimit.edn"
   :rpc-climit-config "resources/climit.edn"

   :auto-file-snapshot-every 20
   :auto-file-snapshot-timeout "3h"

   :public-uri "http://localhost:3449"

   :host "localhost"
   :tenant "default"
   ;; The SaaS host also sets penpotIsSaas in the browser. Keep this server
   ;; value in sync so Admin Console can query the same deployment type.
   :is-saas false

   :redis-uri "redis://redis/0"

   :file-data-backend "db"

   :objects-storage-backend "fs"
   :objects-storage-fs-directory "assets"

   :auth-token-cookie-name "auth-token"

   :assets-path "/internal/assets/"
   :smtp-default-reply-to "Penpot <no-reply@example.com>"
   :smtp-default-from "Penpot <no-reply@example.com>"

   :profile-complaint-max-age (ct/duration {:days 7})
   :profile-complaint-threshold 2

   :profile-bounce-max-age (ct/duration {:days 7})
   :profile-bounce-threshold 10

   :login-lockout-max-attempts 5
   :login-lockout-window (ct/duration "15m")

   :telemetry-uri "https://telemetry.penpot.app/"

   :jobs-lease (ct/duration {:minutes 30})
   :jobs-retention (ct/duration {:days 7})
   :jobs-user-ttl (ct/duration {:days 7})
   :jobs-request-timeout (ct/duration {:minutes 2})

   :media-max-file-size (* 1024 1024 30) ; 30MiB
   :font-max-file-size  (* 1024 1024 30) ; 30MiB

   :font-process-mem 512    ;; 512 MiB address space ceiling
   :font-process-cpu 30     ;; 30 seconds CPU time
   :font-process-timeout 60 ;; 60 seconds wall-clock

   :ldap-user-query "(|(uid=:username)(mail=:username))"
   :ldap-attrs-username "uid"
   :ldap-attrs-email "mail"
   :ldap-attrs-fullname "cn"

   ;; a server prop key where initial project is stored.
   :initial-project-skey "initial-project"

   ;; time to avoid email sending after profile modification
   :email-verify-threshold "15m"

   :quotes-upload-sessions-per-profile 5
   :quotes-upload-chunks-per-session 20
   :quotes-export-jobs-per-profile 10
   :quotes-import-jobs-per-profile 10
   :upload-max-chunk-size (* 1024 1024 30) ; 30MiB

   ;; SSRF protection
   :ssrf-allowed-hosts #{}
   :ssrf-extra-blocked-cidrs #{}})

(def schema:tenant
  "Tenant identifier: hostname-label-style, lowercase (letters, digits
  and hyphens). The value is normalized to lowercase when the
  configuration is read, so an operator writing `PENPOT_TENANT=ACME` and
  one writing `acme` name the same tenant: the value is compared as an
  exact string in the keys and rows it lands in, and one uppercase
  letter would otherwise split one tenant into two.

  It is interpolated into Redis keys separated by dots (msgbus
  topics, rate-limit buckets, exporter job keys, which are also matched
  with a glob pattern), so `.` and whitespace are rejected at startup
  because one tenant would then be able to read or overwrite another's
  keys.

  `%`, `_` and `:` are rejected too, and the reason they were added is
  gone: the job queue used to be filtered with a LIKE over a
  `<tenant>:<queue>` prefix and now has a `tenant` column. They are kept
  because narrowing the rule is a startup contract change with no real
  tenant asking for it, and a tenant that has one would have to be
  renamed. Tenants using those characters must be renamed before
  upgrading."
  [:re #"^[a-z0-9-]+$"])

(defn- normalize-tenant
  "Lowercase the configured tenant before it is validated, so
  `PENPOT_TENANT=ACME` and `acme` mean the same tenant everywhere."
  [config]
  (cond-> config
    (string? (:tenant config)) (update :tenant str/lower)))

(def schema:config
  (do #_sm/optional-keys
   [:map {:title "config"}
    [:flags {:optional true} [::sm/set :string]]
    [:admins {:optional true} [::sm/set ::sm/email]]
    [:secret-key {:optional true} :string]
    [:secret-key-file {:optional true} :string]

    [:tenant {:optional false} schema:tenant]
    [:is-saas ::sm/boolean]
    [:public-uri {:optional false} ::sm/uri]
    [:host {:optional false} :string]

    [:http-server-port {:optional true} ::sm/int]
    [:http-server-host {:optional true} :string]
    [:http-server-max-body-size {:optional true} ::sm/int]
    [:http-server-io-threads {:optional true} ::sm/int]
    [:http-server-max-worker-threads {:optional true} ::sm/int]

    ;; How often a websocket subscription re-checks that its access still
    ;; holds. The default lives in `app.http.websocket`, not here.
    [:subscription-revalidation-interval {:optional true} ::ct/duration]

    ;; Explicit CORS allowlist used when the :cors flag is enabled.
    ;; Configured via PENPOT_ALLOWED_ORIGINS as a comma/whitespace
    ;; separated list of origins (e.g. "https://plugins.example.com").
    [:allowed-origins {:optional true} [::sm/set :string]]

    ;; Explicit allowlist of alternate origins the backend may use as the
    ;; public base for links generated while serving a request whose
    ;; `Origin` header matches. Configured via PENPOT_TRUSTED_ORIGINS as a
    ;; comma/whitespace separated list of bare origins
    ;; (e.g. "https://alt.example.com"). Fail-closed: origins not listed
    ;; keep using :public-uri.
    [:trusted-origins {:optional true} [::sm/set :string]]

    [:exporter-shared-key {:optional true} :string]
    [:admin-console-shared-key {:optional true} :string]
    [:nexus-shared-key {:optional true} :string]
    [:media-processor-shared-key {:optional true} :string]
    [:exporter-shared-key-file {:optional true} :string]
    [:admin-console-shared-key-file {:optional true} :string]
    [:nexus-shared-key-file {:optional true} :string]
    [:media-processor-shared-key-file {:optional true} :string]
    [:management-api-key {:optional true} :string]

    [:telemetry-uri {:optional true} :string]
    [:telemetry-with-taiga {:optional true} ::sm/boolean] ;; DELETE

    [:auto-file-snapshot-every {:optional true} ::sm/int]
    [:auto-file-snapshot-timeout {:optional true} ::ct/duration]

    [:media-max-file-size {:optional true} ::sm/int]
    [:font-max-file-size  {:optional true} ::sm/int]

    ;; Font processing resource limits (PENPOT_FONT_PROCESS_*)
    [:font-process-mem {:optional true} ::sm/int]
    [:font-process-cpu {:optional true} ::sm/int]
    [:font-process-timeout {:optional true} ::sm/int]

    ;; ImageMagick resource limits (PENPOT_IMAGEMAGICK_*)
    [:imagemagick-thread-limit {:optional true} :string]
    [:imagemagick-memory-limit {:optional true} :string]
    [:imagemagick-map-limit {:optional true} :string]
    [:imagemagick-area-limit {:optional true} :string]
    [:imagemagick-disk-limit {:optional true} :string]
    [:imagemagick-time-limit {:optional true} :string]
    [:imagemagick-width-limit {:optional true} :string]
    [:imagemagick-height-limit {:optional true} :string]

    [:media-processing-service-uri {:optional true} ::sm/uri]
    [:media-processing-service-timeout {:optional true} ::sm/int]

    ;; Binfile import limits (PENPOT_BINFILE_IMPORT_*)
    [:binfile-import-max-binary-entry-size {:optional true} ::sm/int]
    [:binfile-import-max-text-entry-size {:optional true} ::sm/int]
    [:binfile-import-max-text-total-size {:optional true} ::sm/int]
    [:binfile-import-max-zip-entries {:optional true} ::sm/int]

    ;; Max serialized size of profile props in bytes (default 2 MiB)
    [:profile-props-max-size {:optional true} ::sm/int]

    [:login-lockout-max-attempts {:optional true} ::sm/int]
    [:login-lockout-window {:optional true} ::ct/duration]

    [:deletion-delay {:optional true} ::ct/duration]
    [:file-clean-delay {:optional true} ::ct/duration]
    [:jobs-lease {:optional true} ::ct/duration]
    [:jobs-retention {:optional true} ::ct/duration]
    [:jobs-user-ttl {:optional true} ::ct/duration]
    [:jobs-request-timeout {:optional true} ::ct/duration]
    [:telemetry-enabled {:optional true} ::sm/boolean]
    [:default-blob-version {:optional true} ::sm/int]
    [:blob-buffer-pool {:optional true} :string]
    [:allow-demo-users {:optional true} ::sm/boolean]
    [:error-report-webhook {:optional true} :string]
    [:user-feedback-destination {:optional true} :string]
    [:mcp-feedback-email {:optional true} ::sm/email]

    [:default-rpc-rlimit {:optional true} [::sm/vec :string]]
    [:rpc-rlimit-config {:optional true} ::fs/path]
    [:rpc-climit-config {:optional true} ::fs/path]

    [:nexus-uri {:optional true} ::sm/uri]
    [:audit-log-http-handler-concurrency {:optional true} ::sm/int]

    [:default-executor-parallelism {:optional true} ::sm/int] ;; REVIEW
    [:worker-default-parallelism {:optional true} ::sm/int]
    [:worker-webhook-parallelism {:optional true} ::sm/int]
    [:worker-cron-parallelism {:optional true} ::sm/int]
    [:worker-binfile-parallelism {:optional true} ::sm/int]

    [:database-password {:optional true} [:maybe :string]]
    [:database-uri {:optional true} ::sm/uri]
    [:database-username {:optional true} [:maybe :string]]
    [:database-readonly {:optional true} ::sm/boolean]
    [:database-min-pool-size {:optional true} ::sm/int]
    [:database-max-pool-size {:optional true} ::sm/int]
    ;; pgjdbc prepared statement cache (see app.db). Size is in bytes and is
    ;; converted to the whole MiB the driver accepts. Absent keys mean the
    ;; driver defaults; see docs/technical-guide/configuration.md.
    [:database-prepared-statement-cache-threshold {:optional true} [::sm/int {:min -1}]]
    [:database-prepared-statement-cache-queries {:optional true} [::sm/int {:min 0}]]
    [:database-prepared-statement-cache-size {:optional true} [::sm/int {:min 0}]]

    [:quotes-teams-per-profile {:optional true} ::sm/int]
    [:quotes-access-tokens-per-profile {:optional true} ::sm/int]
    [:quotes-projects-per-team {:optional true} ::sm/int]
    [:quotes-invitations-per-team {:optional true} ::sm/int]
    [:quotes-profiles-per-team {:optional true} ::sm/int]
    [:quotes-files-per-project {:optional true} ::sm/int]
    [:quotes-files-per-team {:optional true} ::sm/int]
    [:quotes-font-variants-per-team {:optional true} ::sm/int]
    [:quotes-comment-threads-per-file {:optional true} ::sm/int]
    [:quotes-comments-per-file {:optional true} ::sm/int]
    [:quotes-export-jobs-per-profile {:optional true} ::sm/int]
    [:quotes-import-jobs-per-profile {:optional true} ::sm/int]
    [:quotes-snapshots-per-file {:optional true} ::sm/int]
    [:quotes-snapshots-per-team {:optional true} ::sm/int]
    [:quotes-team-access-requests-per-team {:optional true} ::sm/int]
    [:quotes-team-access-requests-per-requester {:optional true} ::sm/int]
    [:quotes-upload-sessions-per-profile {:optional true} ::sm/int]
    [:quotes-upload-chunks-per-session {:optional true} ::sm/int]
    [:upload-max-chunk-size {:optional true} ::sm/int]
    [:quotes-media-storage-bytes-per-team {:optional true} ::sm/int]

    [:auth-token-cookie-name {:optional true} :string]
    [:auth-token-cookie-max-age {:optional true} ::ct/duration]
    [:auth-token-cookie-max-age-absolute {:optional true} ::ct/duration]

    [:registration-domain-whitelist {:optional true} [::sm/set :string]]
    [:email-verify-threshold {:optional true} ::ct/duration]

    [:github-client-id {:optional true} :string]
    [:github-client-secret {:optional true} :string]
    [:gitlab-base-uri {:optional true} :string]
    [:gitlab-client-id {:optional true} :string]
    [:gitlab-client-secret {:optional true} :string]
    [:google-client-id {:optional true} :string]
    [:google-client-secret {:optional true} :string]
    [:oidc-client-id {:optional true} :string]
    [:oidc-user-info-source {:optional true} [:enum "auto" "userinfo" "token"]]
    [:oidc-client-secret {:optional true} :string]
    [:oidc-base-uri {:optional true} :string]
    [:oidc-token-uri {:optional true} :string]
    [:oidc-auth-uri {:optional true} :string]
    [:oidc-user-uri {:optional true} :string]
    [:oidc-jwks-uri {:optional true} :string]
    [:oidc-scopes {:optional true} [::sm/set :string]]
    [:oidc-roles {:optional true} [::sm/set :string]]
    [:oidc-roles-attr {:optional true} :string]
    [:oidc-email-attr {:optional true} :string]
    [:oidc-name-attr {:optional true} :string]

    [:ldap-attrs-email {:optional true} :string]
    [:ldap-attrs-fullname {:optional true} :string]
    [:ldap-attrs-username {:optional true} :string]
    [:ldap-base-dn {:optional true} :string]
    [:ldap-bind-dn {:optional true} :string]
    [:ldap-bind-password {:optional true} :string]
    [:ldap-host {:optional true} :string]
    [:ldap-port {:optional true} ::sm/int]
    [:ldap-ssl {:optional true} ::sm/boolean]
    [:ldap-starttls {:optional true} ::sm/boolean]
    [:ldap-user-query {:optional true} :string]

    [:profile-bounce-max-age {:optional true} ::ct/duration]
    [:profile-bounce-threshold {:optional true} ::sm/int]
    [:profile-complaint-max-age {:optional true} ::ct/duration]
    [:profile-complaint-threshold {:optional true} ::sm/int]

    [:redis-uri {:optional true} ::sm/uri]

    [:email-domain-blacklist {:optional true} ::fs/path]
    [:email-domain-whitelist {:optional true} ::fs/path]

    [:smtp-default-from {:optional true} :string]
    [:smtp-default-reply-to {:optional true} :string]
    [:smtp-host {:optional true} :string]
    [:smtp-password {:optional true} [:maybe :string]]
    [:smtp-port {:optional true} ::sm/int]
    [:smtp-ssl {:optional true} ::sm/boolean]
    [:smtp-tls {:optional true} ::sm/boolean]
    [:smtp-username {:optional true} [:maybe :string]]

    ;; SNS topics allowed to deliver bounce and complaint notifications
    ;; to the /webhooks/sns endpoint (PENPOT_AWS_SNS_TOPIC_ARNS).
    [:aws-sns-topic-arns {:optional true} [::sm/set :string]]

    [:urepl-host {:optional true} :string]
    [:urepl-port {:optional true} ::sm/int]
    [:prepl-host {:optional true} :string]
    [:prepl-port {:optional true} ::sm/int]
    [:nrepl-host {:optional true} :string]
    [:nrepl-port {:optional true} ::sm/int]

    [:file-data-backend {:optional true} [:enum "db" "legacy-db" "storage"]]

    [:media-directory {:optional true} :string] ;; REVIEW
    [:media-uri {:optional true} :string]
    [:assets-path {:optional true} :string]

    [:netty-io-threads {:optional true} ::sm/int]

    [:admin-console-uri {:optional true} ::sm/uri]

    ;; DEPRECATED
    [:assets-storage-backend {:optional true} :keyword]
    [:storage-assets-fs-directory {:optional true} :string]
    [:storage-assets-s3-bucket {:optional true} :string]
    [:storage-assets-s3-region {:optional true} :keyword]
    [:storage-assets-s3-endpoint {:optional true} ::sm/uri]

    [:objects-storage-backend {:optional true} :keyword]
    [:objects-storage-fs-directory {:optional true} :string]
    [:objects-storage-s3-bucket {:optional true} :string]
    [:objects-storage-s3-region {:optional true} :keyword]
    [:objects-storage-s3-endpoint {:optional true} ::sm/uri]

    ;; Write storage_object.metadata as plain JSON instead of
    ;; Transit-JSON. Unset by default (Phase 1: keep writing Transit).
    [:storage-metadata-as-json {:optional true} ::sm/boolean]

    ;; SSRF protection
    [:ssrf-allowed-hosts {:optional true} [::sm/set :string]]
    [:ssrf-extra-blocked-cidrs {:optional true} [::sm/set :string]]]))

(defn telemetry-excluded-host?
  "Returns true when the given host belongs to the official SaaS
  instances, where telemetry must be fully disabled."
  [host]
  (let [host (some-> host (str/lower) (str/trim))]
    (and (string? host)
         (not (str/blank? host))
         (or (= host "penpot.dev")
             (= host "penpot.app")
             (str/ends-with? host ".penpot.dev")
             (str/ends-with? host ".penpot.app")))))

(defn- parse-flags
  [config]
  (let [public-uri  (c/get config :public-uri)
        public-uri  (some-> public-uri (u/uri))
        extra-flags (cond-> #{}
                      ;; When public-uri is http (non-localhost), disable secure cookies
                      (and public-uri
                           (= (:scheme public-uri) "http")
                           (not= (:host public-uri) "localhost"))
                      (conj :disable-secure-session-cookies)

                      ;; When telemetry-enabled config is true, add :telemetry flag
                      (true? (c/get config :telemetry-enabled))
                      (conj :enable-telemetry))]
    ;; :audit-log is no longer configurable: persistence follows the
    ;; consumer flags, so a stale enable-audit-log in the environment is
    ;; dropped instead of lingering in the set as a misleading no-op.
    (-> (flags/parse flags/default extra-flags (:flags config))
        (disj :audit-log))))

(defn persist-audit-events?
  "True when at least one audit-log consumer is enabled. The result is
  computed once at boot into `audit-persist?`; event paths read that value
  instead of checking the flags on every event."
  [flags]
  (boolean (some #{:nexus :admin-console} flags)))

(defn read-env
  [prefix]
  (let [prefix (str prefix "-")
        len    (count prefix)]
    (reduce-kv
     (fn [acc k v]
       (cond-> acc
         (str/starts-with? (name k) prefix)
         (assoc (keyword (subs (name k) len)) v)))
     {}
     env)))

(def decode-config
  (sm/decoder schema:config sm/string-transformer))

(def validate-config
  (sm/validator schema:config))

(def explain-config
  (sm/explainer schema:config))

(defn- parse-origin
  [origin]
  (when (string? origin)
    (try
      (let [uri    (URI. (-> origin str/trim str/lower))
            scheme (.getScheme uri)
            host   (.getHost uri)
            port   (.getPort uri)]
        (when (and (#{"http" "https"} scheme)
                   (some? host)
                   (<= -1 port 65535)
                   (nil? (.getRawUserInfo uri))
                   (empty? (.getRawPath uri))
                   (nil? (.getRawQuery uri))
                   (nil? (.getRawFragment uri))
                   (not (str/ends-with? (.getRawAuthority uri) ":")))
          uri))
      (catch URISyntaxException _ nil))))

(defn- origin-string
  [^URI uri]
  (let [scheme (.getScheme uri)
        port   (.getPort uri)]
    (str scheme "://" (.getHost uri)
         (when (and (not= -1 port)
                    (not= port (if (= scheme "https") 443 80)))
           (str ":" port)))))

(defn- normalize-origin
  "Return the canonical string for a bare HTTP(S) origin, or nil."
  [origin]
  (some-> origin parse-origin origin-string))

(defn- prepare-trusted-origins
  [config]
  (if-some [origins (:trusted-origins config)]
    (let [parsed (mapv parse-origin origins)]
      (when (some nil? parsed)
        (l/wrn :hint "ignoring malformed entries in PENPOT_TRUSTED_ORIGINS (expected http(s)://host[:port])"))
      (when (some (fn [^URI uri]
                    (and (some? uri)
                         (= "http" (.getScheme uri))
                         (not= "localhost" (.getHost uri))))
                  parsed)
        (l/wrn :hint "unencrypted HTTP origins in PENPOT_TRUSTED_ORIGINS; use HTTPS outside localhost"))
      (assoc config :trusted-origins (into #{} (comp (remove nil?) (map origin-string)) parsed)))
    config))

(defn- normalize-file-data-backend
  "The file data moved to `file_data` (migration `0157-migrate-legacy-file-data`), so
  `file.data` and `file_change.data` are read-only leftovers and the `legacy-db`
  back end is read-only: a write against it fails on every save. Accepting it would
  start a healthy instance that cannot save a single file, so it reads as `db`,
  which serves the legacy rows too. Warn instead of aborting: the operator may
  still be halfway through the migration."
  [config]
  (if (= "legacy-db" (c/get config :file-data-backend))
    (do
      (l/warn :hint "file-data-backend=legacy-db is read-only, using db"
              :file-data-backend "legacy-db"
              :replacement "db")
      (assoc config :file-data-backend "db"))
    config))

(def ^:private key-file->key
  {:secret-key-file                 :secret-key
   :exporter-shared-key-file        :exporter-shared-key
   :admin-console-shared-key-file   :admin-console-shared-key
   :nexus-shared-key-file           :nexus-shared-key
   :media-processor-shared-key-file :media-processor-shared-key})

(def ^:private max-key-file-size 4096)

(defn- raise-key-file-error
  [variable path hint]
  (ex/raise :type :validation
            :code :invalid-key-file
            :hint hint
            :variable variable
            :path path))

(defn- get-key-file-value
  "Reads a secret from a regular file of at most `max-key-file-size` bytes.
  Unicode White_Space and BOM are removed so a wrapped base64 value works.
  An empty value is an error: it would silently disable the credential."
  [variable path]
  (let [file (io/file path)]
    (when-not (.isFile file)
      (raise-key-file-error variable path "configuration key file is missing or not a regular file"))
    (when (> (.length file) max-key-file-size)
      (raise-key-file-error variable path "configuration key file is too large"))
    (let [value (try
                  (str/replace (slurp file)
                               #"[\u0009-\u000D\u0020\u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000\uFEFF]+" "")
                  (catch Exception cause
                    (l/warn :hint "unable to read configuration key file"
                            :variable variable
                            :path path
                            :cause cause)
                    nil))]
      (when (empty? value)
        (raise-key-file-error variable path "configuration key file is missing or empty"))
      value)))

(defn- resolve-key-files
  [config prefix]
  (reduce-kv
   (fn [result file-key key]
     (if-let [path (c/get config file-key)]
       (if (contains? result key)
         result
         (let [variable (str/upper (str/snake (str prefix "_" (name file-key))))]
           (assoc result key (get-key-file-value variable path))))
       result))
   config
   key-file->key))

(def ^:private buffer-pool-max-file-size 4096)

(def ^:private buffer-pool-units
  {"b" 1
   "kib" 1024
   "mib" (* 1024 1024)
   "gib" (* 1024 1024 1024)})

(defn- raise-buffer-pool-error
  [hint]
  (ex/raise :type :validation
            :code :invalid-buffer-pool
            :hint hint))

(defn- read-buffer-pool-file
  [path]
  (let [file (io/file path)]
    (when-not (.isFile file)
      (raise-buffer-pool-error "buffer pool configuration file is missing or not a regular file"))
    (when (> (.length file) buffer-pool-max-file-size)
      (raise-buffer-pool-error "buffer pool configuration file is too large"))
    (try
      (str/trim (slurp file))
      (catch Exception cause
        (ex/raise :type :validation
                  :code :invalid-buffer-pool
                  :hint "unable to read buffer pool configuration file"
                  :cause cause)))))

(defn- parse-buffer-pool-long
  [value]
  (try
    (parse-long value)
    (catch NumberFormatException _
      (raise-buffer-pool-error "invalid buffer pool number"))))

(defn- parse-buffer-pool-capacity
  [value]
  (if-let [[_ amount unit] (re-matches #"(?i)^([0-9]+)(b|kib|mib|gib)?$" value)]
    (let [capacity (*' (parse-buffer-pool-long amount)
                       (c/get buffer-pool-units (str/lower (or unit "b"))))]
      (when (> capacity Integer/MAX_VALUE)
        (raise-buffer-pool-error "buffer pool slot capacity is too large"))
      capacity)
    (raise-buffer-pool-error "invalid buffer pool slot capacity")))

(defn- parse-buffer-pool-slots
  [value]
  (when-not (re-matches #"^[0-9]+$" value)
    (raise-buffer-pool-error "invalid buffer pool slot count"))
  (let [slots (parse-buffer-pool-long value)]
    (when-not (and (pos? slots) (<= slots Integer/MAX_VALUE))
      (raise-buffer-pool-error "invalid buffer pool slot count"))
    slots))

(defn read-buffer-pool
  "Parse the compact `PENPOT_BLOB_BUFFER_POOL` specification into the pool
  component config. The value is `<backend>:<capacity>:<slots>,...`; capacity
  accepts bytes or a KiB, MiB or GiB suffix. A value starting with `@` reads
  the same specification from a text file. Return nil when disabled."
  [value]
  (when (and (string? value) (not (str/blank? value)))
    (let [spec      (if (str/starts-with? value "@")
                      (read-buffer-pool-file (str/trim (subs value 1)))
                      value)
          separator (cstr/index-of spec ":")]
      (when-not separator
        (raise-buffer-pool-error "buffer pool specification is missing a backend"))
      (let [backend (subs spec 0 separator)
            entries (subs spec (inc separator))]
        (when-not (contains? #{"heap" "native"} backend)
          (raise-buffer-pool-error "invalid buffer pool backend"))
        (let [classes  (mapv (fn [entry]
                               (let [[capacity slots & extra] (cstr/split entry #":")]
                                 (when (or (nil? slots) (seq extra))
                                   (raise-buffer-pool-error "invalid buffer pool class"))
                                 {:capacity (parse-buffer-pool-capacity capacity)
                                  :slots    (parse-buffer-pool-slots slots)}))
                             (cstr/split entries #","))
              max-bytes (transduce (map (fn [{:keys [capacity slots]}]
                                          (*' capacity slots)))
                                   +' 0 classes)]
          (when (> max-bytes Long/MAX_VALUE)
            (raise-buffer-pool-error "buffer pool budget is too large"))
          {:backend   (keyword backend)
           :classes   classes
           :max-bytes max-bytes})))))

(defn read-config
  "Reads the configuration from environment variables and decodes all
  known values."
  [& {:keys [prefix default] :or {prefix "penpot"}}]
  (->> (read-env prefix)
       (merge default)
       (#(resolve-key-files % prefix))
       (normalize-tenant)
       (decode-config)
       (normalize-file-data-backend)
       (prepare-trusted-origins)))

(def version
  (v/parse (or (some-> (io/resource "version.txt")
                       (slurp)
                       (str/trim))
               "%version%")))

(defonce ^:dynamic config (read-config :default default))
(defonce ^:dynamic flags (parse-flags config))
(defonce ^:dynamic audit-persist? (persist-audit-events? flags))
(defonce ^:dynamic webhooks-enabled? (contains? flags :webhooks))
(defonce ^:dynamic telemetry-enabled? (contains? flags :telemetry))
(defonce ^:dynamic error-reporting-enabled? (contains? flags :error-reporting))

(defn validate!
  "Validate the currently loaded configuration data."
  [& {:keys [exit-on-error?] :or {exit-on-error? true}}]
  (if (validate-config config)
    true
    (let [explain (explain-config config)]
      (println "Error on validating configuration:")
      (sm/pretty-explain explain
                         :variant ::sm/schemaless-explain
                         :message "Configuration Validation Error")
      (flush)
      (if exit-on-error?
        (System/exit -1)
        (ex/raise :type :validation
                  :code :config-validaton
                  ::sm/explain explain)))))

(defn get-deletion-delay
  []
  (or (c/get config :deletion-delay)
      (ct/duration {:days 7})))

(defn get-file-clean-delay
  []
  (or (c/get config :file-clean-delay)
      (ct/duration {:days 2})))

(defn join-uri
  "Join path segments onto a base URI, preserving a potential subpath
  (same semantics as the frontend config). The base is normalized with
  a trailing slash; segments must not start with `/` (a leading slash
  would resolve against the host root and drop the subpath)."
  [base & segments]
  (assert (not (some #(str/starts-with? % "/") segments))
          "URI segments must be relative (no leading slash)")
  (str (apply u/join (u/ensure-path-slash base) segments)))

(defn get-public-uri
  "Canonical public URI builder: `join-uri` over the configured
  :public-uri. With no segments, returns the normalized base."
  [& segments]
  (apply join-uri (c/get config :public-uri) segments))

(defn get-jobs-lease
  "Max time a job can run without touching modified_at (heartbeat or
  progress) before the dispatcher marks it as `aborted` (system-side
  terminal, never retried, reported with an error log)."
  []
  (or (c/get config :jobs-lease)
      (ct/duration {:minutes 30})))

(defn get-jobs-request-timeout
  "Default timeout for the ephemeral request! calls (waiting for the
  reply-key blpop); can be overridden per call. Any override is applied
  by raising the pooled connection command timeout for the duration of
  the call, which the pool restores on return."
  []
  (or (c/get config :jobs-request-timeout)
      (ct/duration {:minutes 2})))

(defn get-jobs-retention
  "How long terminal (completed/failed/cancelled/aborted) internal job rows are
  kept before the jobs GC deletes them. The legacy `task` table is not
  touched by the jobs GC: while both versions run in parallel it is
  cleaned by the legacy `tasks-gc` of that version."
  []
  (or (c/get config :jobs-retention)
      (ct/duration {:days 7})))

(defn get-jobs-user-ttl
  "How long a user-facing job, and the artifact it owns, is kept before
  the jobs GC deletes the row and marks the object for the storage GC.
  Not the same as `:jobs-retention`, which only sweeps terminal internal
  rows."
  []
  (or (c/get config :jobs-user-ttl)
      (ct/duration {:days 7})))

(defn get-trusted-origin
  "Return the normalized origin if it is in the prepared allowlist."
  [origin]
  (when-let [origin (normalize-origin origin)]
    (when (contains? (:trusted-origins config) origin)
      origin)))

(defn with-public-origin
  "Apply a trusted origin to the public URI without replacing its path."
  [origin config]
  (if (some? origin)
    (let [{:keys [scheme host port]} (u/uri origin)]
      (update config :public-uri
              #(assoc (u/uri %) :scheme scheme :host host :port port)))
    config))

(defn with-public-uri
  "Replace the full :public-uri with an already resolved `base`, as used
  by export jobs. Leave `config` unchanged when `base` is nil. Use
  `with-public-origin` to change only the origin and keep the public path."
  [base config]
  (if (some? base)
    (assoc config :public-uri (u/uri base))
    config))

(defn get
  "A configuration getter. Helps code be more testable."
  ([key]
   (c/get config key))
  ([key default]
   (c/get config key default)))

(defn telemetry-excluded?
  "Returns true when telemetry must be fully disabled because the
  public-uri host points to an official instance (penpot.dev or
  penpot.app). When true, no telemetry data is collected or sent,
  not even the limited newsletter report."
  []
  (let [host (some-> (c/get config :public-uri) (u/uri) :host)]
    (telemetry-excluded-host? host)))

(defn logging-context
  []
  {:backend/version (:full version)})

;; Set value for all new threads bindings.
(alter-var-root #'*assert* (constantly (contains? flags :backend-asserts)))
