;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.config-test
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.config :as cf]
   [app.setup.keys :as keys]
   [buddy.core.codecs :as bc]
   [clojure.core :as c]
   [clojure.test :as t]))

(t/deftest tenant-is-normalized-to-lowercase
  (t/testing "an uppercase tenant names the same tenant"
    (t/is (= "acme" (:tenant (#'cf/normalize-tenant {:tenant "ACME"}))))
    (t/is (= "acme" (:tenant (#'cf/normalize-tenant {:tenant "acme"})))))
  (t/testing "a config without a tenant is left untouched"
    (t/is (= {:x 1} (#'cf/normalize-tenant {:x 1}))))
  (t/testing "the validated form is lowercase-only"
    (t/is (not (sm/validate cf/schema:tenant "ACME")))
    (t/is (sm/validate cf/schema:tenant "acme"))))

(t/deftest get-public-uri-normalizes-base
  (t/testing "trailing slash is ensured with and without subpath"
    (doseq [[base expected] [["http://localhost:3449" "http://localhost:3449/"]
                             ["http://localhost:3449/" "http://localhost:3449/"]
                             ["https://example.com/penpot" "https://example.com/penpot/"]
                             ["https://example.com/penpot/" "https://example.com/penpot/"]]]
      (t/testing (str "base " base)
        (with-redefs [cf/config (assoc cf/config :public-uri base)]
          (t/is (= expected (cf/get-public-uri))))))))

(t/deftest get-public-uri-preserves-subpath
  (t/testing "joined segments keep the subpath"
    (with-redefs [cf/config (assoc cf/config :public-uri "https://example.com/penpot")]
      (t/is (= "https://example.com/penpot/assets/by-id/123"
               (cf/get-public-uri "assets/by-id/123")))
      (t/is (= "https://example.com/penpot/api/main/doc"
               (cf/get-public-uri "api/main/doc"))))))

(t/deftest join-uri-joins-arbitrary-base
  (t/testing "segments join onto any base with trailing slash normalization"
    (t/is (= "https://nitrate.example.com/api/teams/123"
             (cf/join-uri "https://nitrate.example.com" "api/teams/123")))
    (t/is (= "https://nitrate.example.com/api/teams/123"
             (cf/join-uri "https://nitrate.example.com/" "api/teams/123")))))

(t/deftest join-uri-rejects-leading-slash
  (t/testing "a leading slash would drop the subpath, so it fails fast"
    (t/is (thrown? AssertionError
                   (cf/join-uri "https://example.com/penpot" "/assets/by-id/123")))))

(t/deftest tenant-allows-only-alphanumeric
  (t/testing "default and plain alphanumeric tenants validate"
    (doseq [tenant ["default" "acme42" "my-company"]]
      (t/is (cf/validate-config (assoc cf/config :tenant tenant)))))
  (t/testing "LIKE wildcards and separators are rejected"
    (doseq [tenant ["my_tenant" "a%b" "a:b" "a b" "" "acme.example.com"]]
      (t/is (not (cf/validate-config (assoc cf/config :tenant tenant)))))))

(t/deftest worker-parallelism-decodes-canonical-queue-names
  (let [decoded (cf/decode-config
                 {:worker-queue-parallelism "application:2, webhook-delivery:0, binfile-processing:3, maintenance:5"})]
    (t/is (= {:application 2 :webhook-delivery 0 :binfile-processing 3 :maintenance 5}
             (:worker-queue-parallelism decoded)))
    (t/is (cf/validate-config (merge cf/config decoded)))))

(t/deftest worker-parallelism-accepts-a-blank-setting
  (t/is (= {} (:worker-queue-parallelism
               (cf/decode-config {:worker-queue-parallelism "  "})))))

(t/deftest worker-parallelism-rejects-legacy-queue-names
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (cf/decode-config {:worker-queue-parallelism "cron:2"}))))

(t/deftest worker-parallelism-rejects-restore
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (cf/decode-config {:worker-queue-parallelism "restore:1"}))))

(t/deftest worker-parallelism-rejects-external-queues
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (cf/decode-config {:worker-queue-parallelism "render-exports:2"}))))

(t/deftest worker-parallelism-rejects-duplicate-queues
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (cf/decode-config {:worker-queue-parallelism "maintenance:2,maintenance:3"}))))

(t/deftest worker-parallelism-rejects-negative-capacity
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (cf/decode-config {:worker-queue-parallelism "application:-1"}))))

(t/deftest worker-parallelism-rejects-overflow
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (cf/decode-config {:worker-queue-parallelism "application:2147483648"}))))

(t/deftest worker-parallelism-rejects-an-empty-entry
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (cf/decode-config {:worker-queue-parallelism "application:2,"}))))

(t/deftest binfile-import-limit-keys
  (let [values  {:binfile-import-max-text-entry-size "101"
                 :binfile-import-max-text-total-size "202"
                 :binfile-import-max-binary-entry-size "303"
                 :binfile-import-max-zip-entries "404"}
        decoded (cf/decode-config values)]
    (t/is (= {:binfile-import-max-text-entry-size 101
              :binfile-import-max-text-total-size 202
              :binfile-import-max-binary-entry-size 303
              :binfile-import-max-zip-entries 404}
             decoded))
    (t/is (cf/validate-config (merge cf/config decoded)))
    (doseq [key (keys values)]
      (t/testing (str "non-numeric value for " key)
        (let [invalid (cf/decode-config (assoc values key "invalid"))]
          (t/is (not (cf/validate-config (merge cf/config invalid)))))))))

(t/deftest prepared-statement-cache-keys
  (t/testing "negative sizes are rejected; the threshold takes -1 or non-negatives"
    (t/is (not (cf/validate-config (assoc cf/config :database-prepared-statement-cache-queries -1))))
    (t/is (not (cf/validate-config (assoc cf/config :database-prepared-statement-cache-size -1))))
    (t/is (not (cf/validate-config (assoc cf/config :database-prepared-statement-cache-threshold -2))))
    (t/is (cf/validate-config (assoc cf/config :database-prepared-statement-cache-threshold -1))))
  (t/testing "a -1 threshold survives the environment decoding and validation"
    (let [cfg (merge cf/config
                     (cf/decode-config {:database-prepared-statement-cache-threshold "-1"}))]
      (t/is (= -1 (:database-prepared-statement-cache-threshold cfg)))
      (t/is (cf/validate-config cfg))))
  (t/testing "a decoded -2 threshold fails validation"
    (let [cfg (merge cf/config
                     (cf/decode-config {:database-prepared-statement-cache-threshold "-2"}))]
      (t/is (= -2 (:database-prepared-statement-cache-threshold cfg)))
      (t/is (not (cf/validate-config cfg))))))

(t/deftest jobs-lease-defaults-to-thirty-minutes
  (binding [cf/config (dissoc cf/config :jobs-lease)]
    (t/is (cf/validate-config cf/config))
    (t/is (= (ct/duration "30m") (cf/get-jobs-lease)))))

(t/deftest jobs-lease-accepts-a-positive-duration
  (binding [cf/config (merge cf/config (cf/decode-config {:jobs-lease "15s"}))]
    (t/is (cf/validate-config cf/config))
    (t/is (= (ct/duration "15s") (cf/get-jobs-lease)))))

(t/deftest jobs-lease-accepts-one-millisecond
  (let [cfg (merge cf/config (cf/decode-config {:jobs-lease "0.001s"}))]
    (t/is (= (ct/duration 1) (:jobs-lease cfg)))
    (t/is (cf/validate-config cfg))))

(t/deftest jobs-lease-rejects-zero
  (let [cfg (merge cf/config (cf/decode-config {:jobs-lease "0s"}))]
    (t/is (= (ct/duration 0) (:jobs-lease cfg)))
    (t/is (not (cf/validate-config cfg)))))

(t/deftest jobs-lease-rejects-negative-durations
  (let [cfg (merge cf/config (cf/decode-config {:jobs-lease "-1s"}))]
    (t/is (= (ct/duration -1000) (:jobs-lease cfg)))
    (t/is (not (cf/validate-config cfg)))))

(t/deftest jobs-lease-rejects-submillisecond-durations
  (t/is (not (cf/validate-config (assoc cf/config :jobs-lease (java.time.Duration/ofNanos 1))))))

(t/deftest jobs-lease-reports-invalid-duration-syntax
  (let [cfg (merge cf/config (cf/decode-config {:jobs-lease "invalid"}))]
    (t/is (not (cf/validate-config cfg)))
    (t/is (some? (cf/explain-config cfg)))))

(t/deftest jobs-user-ttl
  (t/testing "the env value is decoded as a duration"
    (let [decoded (cf/decode-config {:jobs-user-ttl "72h"})]
      (t/is (= (ct/duration {:days 3}) (:jobs-user-ttl decoded)))))

  (t/testing "the getter resolves the configured value"
    (with-redefs [cf/config (assoc cf/config :jobs-user-ttl (ct/duration {:days 1}))]
      (t/is (= (ct/duration {:days 1}) (cf/get-jobs-user-ttl)))))

  (t/testing "and falls back to a week"
    (with-redefs [cf/config (dissoc cf/config :jobs-user-ttl)]
      (t/is (= (ct/duration {:days 7}) (cf/get-jobs-user-ttl))))))

;; `legacy-db` is read-only: the file data moved to `file_data`, and
;; `file.data` / `file_change.data` are read-only leftovers. An instance
;; that keeps it starts healthy and then fails on every save. It is read
;; as `db` instead, which also serves the legacy rows.

(defn- read-config
  "`read-config` with the environment replaced by `env`."
  [env & {:keys [default] :or {default {}}}]
  (with-redefs [cf/read-env (constantly env)]
    (cf/read-config :default default)))

(t/deftest worker-parallelism-defaults
  (binding [cf/config (read-config {})]
    (t/is (= {:application 1 :webhook-delivery 1 :binfile-processing 1 :maintenance 4}
             (cf/get-worker-queue-parallelism)))))

(t/deftest worker-parallelism-preserves-defaults-for-omitted-queues
  (binding [cf/config (read-config {:worker-queue-parallelism "maintenance:6"})]
    (t/is (= {:application 1 :webhook-delivery 1 :binfile-processing 1 :maintenance 6}
             (cf/get-worker-queue-parallelism)))))

(t/deftest worker-parallelism-does-not-use-old-settings
  (binding [cf/config (read-config {:worker-default-parallelism "7"
                                    :worker-webhook-parallelism "7"
                                    :worker-binfile-parallelism "7"
                                    :worker-cron-parallelism "7"})]
    (t/is (= {:application 1 :webhook-delivery 1 :binfile-processing 1 :maintenance 4}
             (cf/get-worker-queue-parallelism)))))

(defn- read-config-with-warning
  "Reads the configuration and collects the warnings it emits. Logging is
  emitted asynchronously, so the record is awaited (bounded)."
  [env]
  (let [records (atom [])]
    (add-watch l/log-record ::capture
               (fn [_ _ _ record] (swap! records conj record)))
    (try
      (let [config (read-config env)]
        [(loop [remaining 100]
           (let [warns (filter #(= :warn (::l/level %)) @records)]
             (cond
               (seq warns) warns
               (zero? remaining) warns
               :else (do (Thread/sleep 10) (recur (dec remaining))))))
         config])
      (finally
        (remove-watch l/log-record ::capture)))))

(t/deftest read-config-replaces-the-read-only-legacy-db
  (let [[warns config] (read-config-with-warning {:file-data-backend "legacy-db"})]
    (t/testing "the configuration writes through db"
      (t/is (= "db" (c/get config :file-data-backend))))
    (t/testing "the operator is warned"
      (t/is (contains? (into #{} (map #(c/get (::l/props %) :hint)) warns)
                       "file-data-backend=legacy-db is read-only, using db")))))

(t/deftest read-config-keeps-the-writable-back-ends
  (doseq [backend ["db" "storage"]]
    (t/testing backend
      (t/is (= backend (c/get (read-config {:file-data-backend backend})
                              :file-data-backend))))))

(t/deftest read-config-takes-the-default-back-end
  (t/is (= "db" (c/get (read-config {} :default cf/default)
                       :file-data-backend))))

(t/deftest read-config-resolves-automatic-snapshot-interval
  (t/testing "the backend defaults to twenty revisions"
    (t/is (= 20 (:auto-file-snapshot-every (read-config {} :default cf/default)))))

  (t/testing "an environment override still takes precedence"
    (t/is (= 5 (:auto-file-snapshot-every
                (read-config {:auto-file-snapshot-every "5"} :default cf/default))))))

(t/deftest audit-persistence-follows-consumer-flags
  (t/testing "a consumer flag enables persistence"
    (t/is (cf/persist-audit-events? #{:nexus}))
    (t/is (cf/persist-audit-events? #{:admin-console})))
  (t/testing "other sinks alone do not enable persistence"
    (doseq [flags [#{} #{:webhooks} #{:telemetry} #{:error-reporting}
                   #{:audit-log-logger}]]
      (t/is (not (cf/persist-audit-events? flags)) (str flags))))
  (t/testing "the boot value is derived from the loaded flags"
    (t/is (= (cf/persist-audit-events? cf/flags) cf/audit-persist?)))
  (t/testing "a stale enable-audit-log in the environment is dropped"
    (let [flags (#'cf/parse-flags {:flags #{"enable-audit-log" "enable-nexus"}})]
      (t/is (not (contains? flags :audit-log)))
      (t/is (contains? flags :nexus))
      (t/is (cf/persist-audit-events? flags)))))

(t/deftest trusted-origins-decodes-from-env-string
  (t/testing "comma and whitespace separated origins become a set"
    (let [config (cf/decode-config {:tenant "default"
                                    :host "localhost"
                                    :public-uri "http://localhost:3449"
                                    :trusted-origins "https://a.example.com, https://b.example.com https://c.example.com"})]
      (t/is (= #{"https://a.example.com" "https://b.example.com" "https://c.example.com"}
               (:trusted-origins config))))))

(t/deftest get-trusted-origin-checks-normalized-allowlist
  (with-redefs [cf/config (assoc cf/config :trusted-origins #{"https://alt.example.com"})]
    (t/testing "exact and normalized matches"
      (t/is (= "https://alt.example.com" (cf/get-trusted-origin "https://alt.example.com")))
      (t/is (= "https://alt.example.com" (cf/get-trusted-origin "  HTTPS://Alt.Example.com  "))))
    (t/testing "nil, blank, unlisted, subdomain and path variants are rejected"
      (t/is (nil? (cf/get-trusted-origin nil)))
      (t/is (nil? (cf/get-trusted-origin "")))
      (t/is (nil? (cf/get-trusted-origin "https://other.example.com")))
      (t/is (nil? (cf/get-trusted-origin "https://sub.alt.example.com")))
      (t/is (nil? (cf/get-trusted-origin "https://alt.example.com/penpot"))))))

(t/deftest read-config-prepares-trusted-origins
  (let [config (read-config
                {:trusted-origins
                 (str "null https://alt.example.com/penpot HTTPS://Alt.Example.com:443 "
                      "https://alt.example.com https://alt.example.com:8443 "
                      "http://localhost:80 http://internal.example.com:80 "
                      "https://*.example.com https://user@example.com "
                      "https://example.com:65536 https://example.com: ftp://example.com")})]
    (t/is (= #{"https://alt.example.com" "https://alt.example.com:8443"
               "http://localhost" "http://internal.example.com"}
             (:trusted-origins config)))
    (binding [cf/config config]
      (t/is (= "https://alt.example.com" (cf/get-trusted-origin "HTTPS://alt.example.com:443")))
      (t/is (= "http://internal.example.com" (cf/get-trusted-origin "http://internal.example.com:80")))
      (t/is (nil? (cf/get-trusted-origin "https://alt.example.com:9443"))))))

(t/deftest get-trusted-origin-without-configuration
  (with-redefs [cf/config (assoc cf/config :trusted-origins nil)]
    (t/is (nil? (cf/get-trusted-origin "https://alt.example.com")))))

(t/deftest with-public-uri-overrides-base
  (let [config     {:public-uri "http://localhost:3449" :host "localhost"}
        overridden (cf/with-public-uri "https://alt.example.com" config)]
    (t/testing "the base keeps the URI type used by the configuration"
      (t/is (u/uri? (:public-uri overridden)))
      (t/is (= "alt.example.com" (:host (:public-uri overridden)))))
    (t/testing "a nil base leaves the config unchanged"
      (t/is (= config (cf/with-public-uri nil config))))))

(t/deftest get-trusted-origin-checks-bare-origin-shape
  (binding [cf/config (read-config {:trusted-origins "https://alt.example.com https://[::1]:3449"})]
    (t/is (= "https://[::1]:3449" (cf/get-trusted-origin "https://[::1]:3449")))
    (doseq [origin ["alt.example.com" "localhost:3449" "https://alt.example.com/"
                    "https://alt.example.com?x=1" "https://alt.example.com#frag"]]
      (t/is (nil? (cf/get-trusted-origin origin)) origin))))

;; Key files are the delivery channel for the per-service shared keys written
;; by an external generator. A direct environment value still wins.

(defn- with-key-file
  [content f]
  (let [file (java.io.File/createTempFile "penpot-key" ".txt")]
    (spit file content)
    (try
      (f (.getAbsolutePath file))
      (finally (.delete file)))))

(defn- with-temp-dir
  [f]
  (let [dir (java.nio.file.Files/createTempDirectory
             "penpot-key"
             (into-array java.nio.file.attribute.FileAttribute []))]
    (try
      (f (str dir))
      (finally (java.nio.file.Files/deleteIfExists dir)))))

(defn- key-file-error
  [config]
  (try
    (read-config config)
    nil
    (catch Exception e e)))

(t/deftest read-config-reads-key-files
  (with-key-file "from-file\n"
    (fn [path]
      (let [cfg (read-config {:secret-key-file path
                              :exporter-shared-key-file path
                              :admin-console-shared-key-file path
                              :nexus-shared-key-file path
                              :media-processor-shared-key-file path})]
        (t/testing "all five key files are read and trimmed"
          (t/is (= "from-file" (:secret-key cfg)))
          (t/is (= "from-file" (:exporter-shared-key cfg)))
          (t/is (= "from-file" (:admin-console-shared-key cfg)))
          (t/is (= "from-file" (:nexus-shared-key cfg)))
          (t/is (= "from-file" (:media-processor-shared-key cfg))))))))

(t/deftest read-config-removes-internal-whitespace
  (with-key-file "from-\n file \tkey"
    (fn [path]
      (t/is (= "from-filekey" (:secret-key (read-config {:secret-key-file path})))))))

(def ^:private key-file-whitespace
  (concat (range 0x0009 0x000e) [0x0020 0x0085 0x00a0 0x1680]
          (range 0x2000 0x200b) [0x2028 0x2029 0x202f 0x205f 0x3000 0xfeff]))

(t/deftest read-config-normalizes-key-file-whitespace
  (doseq [codepoint key-file-whitespace]
    (t/testing (format "U+%04X at both edges and inside master and service keys" codepoint)
      (let [space (str (char codepoint))]
        (with-key-file (str space "mas" space "ter" space)
          (fn [path]
            (let [cfg (read-config {:secret-key-file path
                                    :exporter-shared-key-file path})]
              (t/is (= "master" (:secret-key cfg)))
              (t/is (= "master" (:exporter-shared-key cfg))))))))))

(t/deftest read-config-rejects-unicode-whitespace-only-key-files
  (with-key-file (apply str (map char key-file-whitespace))
    (fn [path]
      (doseq [key [:secret-key-file :media-processor-shared-key-file]]
        (t/testing (str key)
          (t/is (= :invalid-key-file (:code (ex-data (key-file-error {key path}))))))))))

(t/deftest read-config-preserves-other-key-file-characters
  (with-key-file "\u0000é\u200b中\u0000"
    (fn [path]
      (let [cfg (read-config {:secret-key-file path
                              :media-processor-shared-key-file path})]
        (t/is (= "\u0000é\u200b中\u0000" (:secret-key cfg)))
        (t/is (= "\u0000é\u200b中\u0000" (:media-processor-shared-key cfg)))))))

(t/deftest read-config-does-not-normalize-direct-keys
  (let [value "\u00a0mas\u00a0ter\ufeff"
        cfg   (read-config {:secret-key value :exporter-shared-key value})]
    (t/is (= value (:secret-key cfg)))
    (t/is (= value (:exporter-shared-key cfg)))))

(t/deftest read-config-checks-key-file-size-in-bytes-before-normalization
  (with-key-file (str "a" (apply str (repeat 2048 "\u00a0")))
    (fn [path]
      (t/is (= :invalid-key-file
               (:code (ex-data (key-file-error {:secret-key-file path}))))))))

(t/deftest read-config-derives-keys-from-normalized-master-file
  (with-key-file "\ufeffmas\u00a0ter\u0085"
    (fn [path]
      (let [master (:secret-key (read-config {:secret-key-file path}))]
        (t/is (= "GIFntVZnqcaOnDmD-Ii09n8wkajiOfVXI-RTJGyjKxg"
                 (bc/bytes->b64-str (keys/derive master :salt "exporter") true)))
        (t/is (= "xNYzcEWx3FaEOA0hM_-CqfYPHv_bjbDfncqkAE2wJzM"
                 (bc/bytes->b64-str (keys/derive master :salt "media-processor") true)))))))

(t/deftest read-config-prefers-direct-env-key-over-file
  (with-temp-dir
    (fn [dir]
      (let [cfg (read-config {:exporter-shared-key "direct"
                              :exporter-shared-key-file (str dir "/missing")})]
        (t/is (= "direct" (:exporter-shared-key cfg)))))))

(t/deftest read-config-rejects-a-missing-key-file
  (with-temp-dir
    (fn [dir]
      (let [path (str dir "/missing")
            err  (key-file-error {:secret-key-file path})]
        (t/is (some? err))
        (t/is (= "PENPOT_SECRET_KEY_FILE" (:variable (ex-data err))))
        (t/is (= path (:path (ex-data err))))))))

(t/deftest read-config-rejects-a-directory-as-key-file
  (with-temp-dir
    (fn [dir]
      (let [err (key-file-error {:secret-key-file dir})]
        (t/is (some? err))
        (t/is (= "PENPOT_SECRET_KEY_FILE" (:variable (ex-data err))))))))

(t/deftest read-config-rejects-an-empty-key-file
  (with-key-file "  \n\t"
    (fn [path]
      (let [err (key-file-error {:nexus-shared-key-file path})]
        (t/is (some? err))
        (t/is (= "PENPOT_NEXUS_SHARED_KEY_FILE" (:variable (ex-data err))))))))

(t/deftest read-config-rejects-an-oversized-key-file
  (with-key-file (apply str (repeat 5000 "a"))
    (fn [path]
      (let [err (key-file-error {:secret-key-file path})]
        (t/is (some? err))
        (t/is (= "PENPOT_SECRET_KEY_FILE" (:variable (ex-data err))))))))

(t/deftest read-config-without-key-files-is-unchanged
  (let [cfg (read-config {})]
    (t/is (nil? (:secret-key cfg)))
    (t/is (nil? (:exporter-shared-key cfg)))))

(t/deftest read-config-keeps-a-blank-direct-key
  (let [cfg (read-config {:exporter-shared-key ""})]
    (t/is (= "" (:exporter-shared-key cfg)))))
