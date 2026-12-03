;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter.config
  "The process configuration, read from the environment.

  Same shape as the legacy `app.config` it replaces: `PENPOT_`-prefixed
  variables become kebab-case keys over the defaults, decoded and
  validated against the schema. The one deliberate split: `prepare`
  over an explicit env object is pure and throws on invalid input (so
  tests exercise it), while only the wiring entry `load-config!` reads
  the live environment and exits on it — the process never boots with
  a config it cannot derive its management key from."
  (:refer-clojure :exclude [get])
  (:require
   ["node:buffer" :as buffer]
   ["node:crypto" :as crypto]
   ["node:fs" :as fs]
   ["node:process" :as process]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.flags :as flags]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.version :as v]
   [cljs.core :as c]
   [cuerdas.core :as str]))

(l/set-level! :info)

(def ^:private defaults
  {:public-uri "http://localhost:3449"
   ;; :internal-uri nil ;; internal-uri cannot be nil
   :tenant "default"
   :tempdir "/tmp/penpot"
   :redis-uri "redis://redis/0"
   :exporter-job-ttl 3600
   ;; how many export jobs run at once: every poller owns one Redis
   ;; connection, and the pools size themselves to the same number
   :exporter-worker-concurrency 2
   :wasm-worker-pool-min 1
   :wasm-worker-idle-timeout 300
   :wasm-worker-image-cache-size (* 128 1024 1024)})

(def ^:private schema:config
  [:map {:title "config"}
   [:secret-key {:optional true} :string]
   [:secret-key-file {:optional true} :string]
   [:public-uri {:optional true} ::sm/uri]
   [:internal-uri {:optional true} ::sm/uri]
   [:exporter-shared-key {:optional true} :string]
   [:exporter-shared-key-file {:optional true} :string]
   [:tenant {:optional true} [:re #"^[a-z0-9-]+$"]]
   [:flags {:optional true} [::sm/set :keyword]]
   [:redis-uri {:optional true} :string]
   [:tempdir {:optional true} :string]
   [:exporter-job-ttl {:optional true} ::sm/int]
   [:exporter-worker-concurrency {:optional true} ::sm/int]
   [:wasm-worker-pool-min {:optional true} ::sm/int]
   [:wasm-worker-idle-timeout {:optional true} ::sm/int]
   [:wasm-worker-image-cache-size {:optional true} ::sm/int]])

(def ^:private decode-config
  (sm/decoder schema:config sm/string-transformer))

(def ^:private explain-config
  (sm/explainer schema:config))

(def ^:private valid-config?
  (sm/validator schema:config))

(defn- parse-flags
  [config]
  (flags/parse (:flags config)))

(defn- normalize-tenant
  "Lowercase the configured tenant before it is validated, so `ACME` and
  `acme` name the same tenant: the key derivation, the key id and the
  queue key all compare it as an exact string, and the backend
  normalizes its side too."
  [config]
  (cond-> config
    (string? (:tenant config)) (update :tenant str/lower)))

(defn read-env
  "The `PENPOT_`-prefixed variables of `env` as kebab-case keys, the
  rest ignored. Takes the env object explicitly so tests pass a fake."
  [env]
  (let [prefix "penpot_"
        len    (count prefix)
        kwd    (fn [s] (-> (str/kebab s) (str/keyword)))]
    (reduce (fn [res key]
              (let [val (unchecked-get env key)
                    key (str/lower key)]
                (cond-> res
                  (str/starts-with? key prefix)
                  (assoc (kwd (subs key len)) val))))
            {}
            (js/Object.keys env))))

(defn- present?
  [value]
  (and (string? value) (not (str/blank? value))))

(defn- has-key-source?
  [config]
  (or (present? (c/get config :exporter-shared-key))
      (present? (c/get config :secret-key))))

(def ^:private max-key-file-size 4096)

(defn- get-key-file-value
  [variable path]
  (let [info (try
               (fs/statSync path)
               (catch :default cause
                 (l/warn :hint "unable to read configuration key file"
                         :variable variable
                         :path path
                         :cause cause)
                 nil))]
    (when (or (nil? info) (not (.isFile info)))
      (l/warn :hint "configuration key file is not a regular file"
              :variable variable
              :path path)
      (throw (js/Error. (str variable " key file is missing or empty: " path))))
    (when (> (.-size info) max-key-file-size)
      (throw (js/Error. (str variable " key file is too large: " path))))
    (let [value (try
                  (some-> (fs/readFileSync path "utf8")
                          (str/replace #"[\u0009-\u000d\u0020\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]+" ""))
                  (catch :default cause
                    (l/warn :hint "unable to read configuration key file"
                            :variable variable
                            :path path
                            :cause cause)
                    nil))]
      (when (or (nil? value) (empty? value))
        (throw (js/Error. (str variable " key file is missing or empty: " path))))
      value)))

(defn- prepare-env
  "The `PENPOT_`-prefixed variables of `env`, with selected key files read.
  A CLJS map is accepted as-is so tests pass explicit values; a JS env
  object goes through `read-env`. A blank explicit service key fails here:
  it never falls back to a file or to the master key."
  [env]
  (let [env (if (map? env) env (read-env env))
        env (d/without-nils env)]
    (when (and (contains? env :exporter-shared-key)
               (not (present? (c/get env :exporter-shared-key))))
      (throw (js/Error. "Either PENPOT_EXPORTER_SHARED_KEY or PENPOT_SECRET_KEY is required; blank PENPOT_EXPORTER_SHARED_KEY disables the exporter")))
    (let [env (if (and (present? (c/get env :exporter-shared-key-file))
                       (not (contains? env :exporter-shared-key)))
                (assoc env :exporter-shared-key
                       (get-key-file-value "PENPOT_EXPORTER_SHARED_KEY_FILE"
                                           (c/get env :exporter-shared-key-file)))
                env)]
      (if (and (not (contains? env :exporter-shared-key))
               (not (contains? env :secret-key))
               (or (= "" (c/get env :secret-key-file))
                   (present? (c/get env :secret-key-file))))
        (assoc env :secret-key
               (get-key-file-value "PENPOT_SECRET_KEY_FILE"
                                   (c/get env :secret-key-file)))
        env))))

(defn prepare-config
  "Defaults plus `env`, decoded and validated. Throws on invalid input
  instead of exiting: only the wiring entry exits, on the live
  environment."
  [env]
  (let [data (-> (merge defaults (prepare-env env))
                 (normalize-tenant)
                 (decode-config))]
    (when-not (valid-config? data)
      (throw (ex/error :type :internal
                       :code :invalid-config
                       :hint (sm/humanize-explain (explain-config data)))))
    (when-not (has-key-source? data)
      (throw (ex/error :type :internal
                       :code :invalid-config
                       :hint "Either PENPOT_EXPORTER_SHARED_KEY or PENPOT_SECRET_KEY is required")))
    data))

(defn load-config!
  "The live environment as validated config. Exits the process on
  invalid input: without a secret there is no management key to derive,
  so there is nothing to boot."
  []
  (try
    (prepare-config (unchecked-get process "env"))
    (catch :default cause
      (println (ex-message cause))
      (process/exit -1))))

(def config
  (load-config!))

(def version
  (v/parse "%version%"))

(def flags
  (parse-flags config))

(defn get
  "A configuration getter."
  ([key]
   (c/get config key))
  ([key default]
   (c/get config key default)))

(defn get-internal-uri
  "Returns internal-uri if set, otherwise falls back to public-uri."
  []
  (or (c/get config :internal-uri)
      (c/get config :public-uri)))

(defn derive-management-key
  "The management key for `secret` and `tenant`: HKDF blake2b512 over
  \"exporter:<tenant>\", 32 bytes, base64url. Pure so tests pin the
  formula the backend derives on its side. The tenant rides in the
  salt (and in the key id the client sends), so a key only ever opens
  its own tenant's jobs."
  [secret tenant]
  (-> (.from buffer/Buffer (crypto/hkdfSync "blake2b512" secret (str "exporter:" tenant) "" 32))
      (.toString "base64url")))

(defn get-management-key
  [config]
  (let [explicit   (c/get config :exporter-shared-key)
        secret-key (c/get config :secret-key)]
    (cond
      (present? explicit) explicit
      (contains? config :exporter-shared-key)
      (throw (js/Error. "Blank PENPOT_EXPORTER_SHARED_KEY disables the exporter"))
      (present? secret-key)
      (let [derived-key (crypto/hkdfSync "blake2b512" secret-key "exporter" "" 32)]
        (-> (.from buffer/Buffer derived-key)
            (.toString "base64url")))
      :else
      (throw (js/Error. "Either PENPOT_EXPORTER_SHARED_KEY or PENPOT_SECRET_KEY is required")))))

(def management-key
  (let [key (if (present? (c/get config :exporter-shared-key))
              (get-management-key config)
              (derive-management-key (c/get config :secret-key)
                                     (c/get config :tenant)))]
    (l/inf :hint "exporter key initialized" :key (d/obfuscate-string key))
    key))
