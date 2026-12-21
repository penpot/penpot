;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.loggers-audit-consumers-test
  "The consumers of the audit log buffer: their cursors, the snapshot
  cut that keeps an open transaction from being skipped, the transports
  and the GC of the buffer."
  (:require
   [app.common.json :as json]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http.client :as-alias http]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.loggers.audit.consumers :as consumer]
   [app.loggers.audit.consumers.admin-console :as consumer.admin-console]
   [app.loggers.audit.consumers.nexus :as consumer.nexus]
   [app.loggers.audit.consumers.telemetry :as consumer.telemetry]
   [app.loggers.audit.gc :as gc]
   [app.main :as main]
   [app.metrics :as mtx]
   [app.metrics.definition :as-alias mdef]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.audit :as cmd-audit]
   [app.setup :as-alias setup]
   [app.util.services :as-alias sv]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [integrant.core :as ig]
   [mockery.core :refer [with-mocks]]
   [promesa.exec :as px]
   [yetti.request])
  (:import
   io.prometheus.client.Counter
   io.prometheus.client.Counter$Child
   io.prometheus.client.Gauge
   io.prometheus.client.Gauge$Child
   java.io.EOFException
   java.net.http.HttpTimeoutException
   java.net.SocketException))

(t/use-fixtures :once th/state-init)

(def ^:private archive-uri "http://nexus.example/archive")
(def ^:private real-audit-submit audit/submit)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; FIXTURES AND HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- seed-cursors
  "Every cursor exists at (0, 0) before every test: the database reset
  deletes them, so seeding keeps the starting state deterministic, lets
  the GC delete without waiting for a first pass, and leaves the
  'no cursor' case to the tests that create it on purpose."
  [next]
  (doseq [consumer-id [consumer/telemetry
                       consumer/nexus
                       consumer/admin-console]]
    (th/db-exec! ["INSERT INTO audit_log_consumer_cursor (consumer, xid, seq)
                   VALUES (?::smallint, '0'::xid8, 0)"
                  consumer-id]))
  (next))

(t/use-fixtures :each th/database-reset seed-cursors)

(defn- cursor-of
  [consumer-id]
  (th/db-exec-one! ["SELECT xid::text AS xid, seq
                       FROM audit_log_consumer_cursor
                      WHERE consumer = ?::smallint"
                    consumer-id]))

(defn- unread-count
  "Rows after the cursor of a consumer, whatever their visibility."
  [consumer-id]
  (let [{:keys [xid seq]} (cursor-of consumer-id)]
    (:cnt (th/db-exec-one!
           ["SELECT count(*) AS cnt
               FROM audit_log a
              WHERE (a.xid, a.seq) > (?::xid8, ?::bigint)"
            xid seq]))))

(defn- insert-audit-row
  ([profile-id name]
   (insert-audit-row profile-id name {:team-id (uuid/next)}))
  ([profile-id name props]
   (insert-audit-row profile-id name props "backend"))
  ([profile-id name props source]
   (insert-audit-row profile-id name props source {}))
  ([profile-id name props source context]
   (th/db-insert! :audit-log
                  {:id         (uuid/next)
                   :name       name
                   :type       "action"
                   :source     source
                   :profile-id profile-id
                   :ip-addr    (db/inet "127.0.0.1")
                   :props      (db/tjson props)
                   :context    (db/tjson context)
                   :tracked-at (ct/now)
                   :created-at (ct/now)})))

(defn- nexus-cfg
  ([uri] (nexus-cfg uri (:app.metrics/metrics th/*system*)))
  ([uri metrics]
   (cond-> {::db/pool           (:app.db/pool th/*system*)
            ::setup/shared-keys {:admin-console "ac-key" :nexus "nexus-key"}
            ::http/client       (:app.http.client/client th/*system*)
            ::mtx/metrics       metrics}
     uri (assoc ::consumer.nexus/uri (u/uri uri)))))

(defn- run-nexus
  ([] (run-nexus {}))
  ([params]
   (consumer/run-pass
    (nexus-cfg (:uri params))
    consumer.nexus/consumer)))

(defn- admin-console-cfg
  [metrics]
  {::db/pool           (:app.db/pool th/*system*)
   :app.nitrate/client (:app.nitrate/client th/*system*)
   ::consumer.admin-console/host "admin-console.example"
   ::mtx/metrics       metrics})

(defn- run-admin-console
  []
  (consumer/run-pass
   (admin-console-cfg (:app.metrics/metrics th/*system*))
   consumer.admin-console/consumer))

(def ^:private telemetry-uri "http://telemetry.example/")

(defn- telemetry-cfg
  ([uri] (telemetry-cfg uri (:app.metrics/metrics th/*system*)))
  ([uri metrics]
   (cond-> {::db/pool     (:app.db/pool th/*system*)
            ::http/client (:app.http.client/client th/*system*)
            ::setup/props {:instance-id (uuid/next)}
            ::mtx/metrics metrics}
     uri (assoc ::consumer.telemetry/uri (u/uri uri)))))

(defn- run-telemetry
  ([] (run-telemetry {}))
  ([params]
   (consumer/run-pass
    (telemetry-cfg (:uri params))
    consumer.telemetry/consumer)))

(defn- insert-shadow-row
  "Insert one anonymized copy, the row the telemetry consumer sends, at an
  explicit `created-at` so the retention tests can age it."
  ([profile-id name] (insert-shadow-row profile-id name (ct/now)))
  ([profile-id name created-at]
   (th/db-insert! :audit-log
                  {:id         (uuid/next)
                   :name       name
                   :type       "action"
                   :source     "telemetry:backend"
                   :profile-id profile-id
                   :ip-addr    (db/inet "0.0.0.0")
                   :props      (db/tjson {})
                   :context    (db/tjson {})
                   :tracked-at created-at
                   :created-at created-at})))

(defn- run-gc
  []
  (th/run-task! :audit-log-gc {}))

(t/deftest telemetry-only-gc-cleans-shadows-and-keeps-pending-full-rows
  (th/db-exec! ["DELETE FROM audit_log_consumer_cursor"])
  (with-redefs [cf/flags #{:telemetry}]
    (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
      (insert-audit-row uuid/zero "pending-full")
      (insert-shadow-row uuid/zero "confirmed")
      (run-telemetry {:uri telemetry-uri})
      (insert-shadow-row uuid/zero "expired"
                         (ct/minus (ct/now) (ct/duration {:days 8})))
      (t/is (= 2 (run-gc)))
      (t/is (= ["pending-full"]
               (mapv :name (th/db-exec! ["SELECT name FROM audit_log"])))))))

(defn- admin-console-event
  [admin-console-mock]
  (let [[_ _ params] (:call-args @admin-console-mock)]
    (first (:events params))))

(defn- admin-console-event-props
  [admin-console-mock]
  (:props (admin-console-event admin-console-mock)))

(defn- insert-rows-in-one-transaction
  "Insert `n` rows from a raw connection, in a transaction the caller
  commits or rolls back. Returns the connection."
  [conn prefix n]
  (db/exec! conn ["BEGIN"])
  (db/exec! conn ["INSERT INTO audit_log (name, type, profile_id, created_at, tracked_at,
                                          source, ip_addr, props, context)
                   SELECT ? || g, 'action', ?, now(), now(),
                          'backend', '127.0.0.1', ?, ?
                     FROM generate_series(1, ?) AS g"
                  prefix uuid/zero (db/tjson {}) (db/tjson {}) n])
  conn)

(defn- xid-pair-across-a-decimal-boundary
  "Two xid values below the snapshot cut whose numeric order is the
  opposite of their text order (1000 sorts before 999 as text), so a
  text sort cannot produce the right answer by accident."
  []
  (let [xmin (Long/parseLong
              (:xmin (th/db-exec-one!
                      ["SELECT pg_snapshot_xmin(pg_current_snapshot())::text AS xmin"])))
        p    (long (Math/pow 10 (Math/floor (Math/log10 (double xmin)))))]
    (if (< p xmin)
      [(dec p) p]
      [(dec (quot p 10)) (quot p 10)])))

(defn- insert-audit-row-at
  "Insert one audit row at an explicit `(xid, seq)` position: the tests
  that pin the numeric order of the cursor place rows across a decimal
  boundary, as a real stream does when the transaction counter grows."
  [xid seq]
  (let [id (uuid/next)]
    (th/db-exec! ["INSERT INTO audit_log (id, name, type, source, profile_id,
                                          ip_addr, props, context, tracked_at,
                                          created_at, xid, seq)
                   VALUES (?, 'create-project', 'action', 'backend', ?,
                           '127.0.0.1', ?, ?, now(), now(), ?::xid8, ?::bigint)"
                  id uuid/zero (db/tjson {}) (db/tjson {}) (str xid) seq])
    id))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; NEXUS: THE WHOLE STREAM FROM ITS CURSOR
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest consumer-nexus-drains-from-its-cursor
  (let [prof (th/create-profile* 1 {:is-active true})]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (insert-audit-row (:id prof) "create-file")
        (t/is (= 2 (unread-count consumer/nexus)))
        (run-nexus {:uri archive-uri})
        (t/is (:called? @http-mock))
        (t/is (= 1 (:call-count @http-mock)))
        (let [events (-> @http-mock :call-args second :body transit/decode :events)]
          (t/is (= ["create-project" "create-file"] (mapv :name events))))
        ;; The cursor advanced; the rows stay until the GC removes them.
        (t/is (= 0 (unread-count consumer/nexus)))
        (t/is (= 2 (count (th/db-exec! ["SELECT * FROM audit_log"]))))
        ;; Nobody else moved: each consumer has its own position.
        (t/is (= 2 (unread-count consumer/admin-console)))))))

(t/deftest consumer-nexus-sends-in-insertion-order
  (let [prof  (th/create-profile* 2 {:is-active true})
        names (mapv #(str "event-" %) (range 130))]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (doseq [name names]
          (insert-audit-row (:id prof) name))
        (run-nexus {:uri archive-uri})
        (let [bodies  (map #(transit/decode (:body (second %))) (:call-args-list @http-mock))
              events  (mapcat :events bodies)]
          (t/is (= 2 (count bodies)))
          (t/is (= names (mapv :name events)))
          (t/is (= 0 (unread-count consumer/nexus))))))))

(t/deftest consumer-nexus-chunks-by-the-configured-chunk-size
  ;; `chunk-size` is a var so a test can shrink it: the loop must honour
  ;; it and still send every event, in order, however many chunks it takes.
  (let [prof  (th/create-profile* 4 {:is-active true})
        names (mapv #(str "small-" %) (range 1 8))]
    (with-redefs [cf/flags #{:nexus}
                  consumer/chunk-size 3]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (doseq [name names]
          (insert-audit-row (:id prof) name))
        (run-nexus {:uri archive-uri})
        (let [bodies (map #(transit/decode (:body (second %))) (:call-args-list @http-mock))
              events (mapcat :events bodies)]
          (t/is (= [3 3 1] (mapv #(count (:events %)) bodies)))
          (t/is (= names (mapv :name events))))
        (t/is (= 0 (unread-count consumer/nexus)))))))

(t/deftest consumer-nexus-skips-the-telemetry-shadows
  ;; The anonymized copy belongs to the telemetry consumer: Nexus must not
  ;; archive the same event twice, so the shadow counts as skipped and the
  ;; cursor passes over it.
  (let [prof (th/create-profile* 5 {:is-active true})]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (insert-shadow-row (:id prof) "create-project")
        (run-nexus {:uri archive-uri})
        (let [events (-> @http-mock :call-args second :body transit/decode :events)]
          (t/is (= ["create-project"] (mapv :name events)))
          (t/is (= ["backend"] (mapv :source events))))
        ;; The cursor passed both rows: the shadow was skipped, not sent.
        (t/is (= 0 (unread-count consumer/nexus)))
        (t/is (= 2 (count (th/db-exec! ["SELECT * FROM audit_log"]))))))))

(t/deftest consumer-nexus-does-not-post-a-chunk-with-only-shadows
  (let [prof (th/create-profile* 6 {:is-active true})]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-shadow-row (:id prof) "create-project")
        (insert-shadow-row (:id prof) "navigate")
        (run-nexus {:uri archive-uri})
        (t/is (not (:called? @http-mock)))
        (t/is (= 0 (unread-count consumer/nexus)))
        (t/is (= 2 (count (th/db-exec! ["SELECT * FROM audit_log"]))))))))

(t/deftest consumer-nexus-default-uri-appends-api-audit
  (let [prof (th/create-profile* 3 {:is-active true})
        uris (atom [])]
    (with-redefs [cf/flags  #{:nexus}
                  cf/config (assoc cf/config :nexus-uri (u/uri "http://nexus.example"))]
      (with-mocks [http-mock {:target 'app.http.client/req
                              :return (fn [_ params & _]
                                        (swap! uris conj (str (:uri params)))
                                        {:status 204})}]
        (insert-audit-row (:id prof) "create-project")
        (consumer/run-pass ((:prepare consumer.nexus/consumer) (nexus-cfg nil))
                           consumer.nexus/consumer)
        (t/is (= ["http://nexus.example/api/audit"] @uris))))))

(t/deftest consumer-nexus-component-requires-uri-when-flag-set
  (with-redefs [cf/flags #{:nexus}
                cf/config (dissoc cf/config :nexus-uri)]
    (let [data (ex-data (try
                          (ig/init-key :app.loggers.audit.consumers.nexus/consumer
                                       (nexus-cfg nil))
                          (catch Throwable cause
                            cause)))]
      (t/is (= :task-not-configured (:code data))))))

(t/deftest consumer-nexus-component-does-not-start-with-the-flag-off
  (with-redefs [cf/flags #{}]
    (t/is (nil? (ig/init-key :app.loggers.audit.consumers.nexus/consumer
                             (nexus-cfg archive-uri))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; ADMIN CONSOLE: ITS ALLOWLIST, ITS OWN FILTER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest consumer-admin-console-component-requires-uri-when-flag-set
  ;; Without a destination the consumer can never advance its cursor, and
  ;; the GC waits for it: fail at boot instead of growing the buffer.
  (with-redefs [cf/flags #{:admin-console}
                cf/config (dissoc cf/config :admin-console-uri)]
    (let [data (ex-data (try
                          (ig/init-key :app.loggers.audit.consumers.admin-console/consumer
                                       (admin-console-cfg nil))
                          (catch Throwable cause
                            cause)))]
      (t/is (= :task-not-configured (:code data))))))

(t/deftest consumer-admin-console-filters-allowlist-and-shadows
  (let [prof (th/create-profile* 10 {:is-active true})]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}
                   http-mock    {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (insert-audit-row (:id prof) "unrelated-event")
        (insert-audit-row (:id prof) "create-file" {:team-id (uuid/next)} "telemetry:backend")
        (insert-audit-row (:id prof) "create-file" {:team-id (uuid/next)} "backend")
        (run-admin-console)
        (t/is (:called? @admin-console-mock))
        (t/is (false? (:called? @http-mock)))
        (let [[_ _ params] (:call-args @admin-console-mock)]
          (t/is (= ["create-project" "create-file"]
                   (mapv :name (:events params)))))
        ;; Every row was passed over: the skipped ones and the ones sent.
        (t/is (= 0 (unread-count consumer/admin-console)))))))

(t/deftest consumer-admin-console-keeps-historical-exception-events-but-strips-operation-exemptions
  (let [prof (th/create-profile* 11 {:is-active true})
        org  (uuid/next)]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "organization-sso-exception-access" {:organization-id org} "backend")
        (insert-audit-row (:id prof) "create-file"
                          {:organization-id org
                           :sso-exemptions [{:organization-id (uuid/next)}]} "backend")
        (run-admin-console)
        (let [[_ _ params] (:call-args @admin-console-mock)
              events       (:events params)]
          (t/is (= ["organization-sso-exception-access" "create-file"] (mapv :name events)))
          (t/is (= org (get-in (first events) [:props :organization-id])))
          (t/is (not (contains? (:props (second events)) :sso-exemptions))))))))

(t/deftest consumer-admin-console-move-delivery-requires-explicit-opt-in
  (let [prof (th/create-profile* 11 {:is-active true})
        scope {:source {:team-id (uuid/next) :organization-id (uuid/next) :status "known"}
               :destination {:team-id (uuid/next) :organization-id nil :status "unknown"}}
        props {:move-audit-scope scope
               :sso-exemptions [{:organization-id (get-in scope [:source :organization-id])}]}
        forged (merge props {:moveAuditScope "forged"
                             "move-audit-scope" "forged"
                             "moveAuditScope" "forged"
                             :ssoExemptions "forged"
                             "sso-exemptions" "forged"
                             "ssoExemptions" "forged"})
        get-config cf/get]
    (with-redefs [cf/flags #{:admin-console}
                  cf/get (fn [key] (if (= key :admin-console-move-audit-enabled)
                                     false
                                     (get-config key)))]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "move-files" {} "frontend")
        (run-admin-console)
        (t/is (= 0 (unread-count consumer/admin-console)))
        (insert-audit-row (:id prof) "create-file")
        (insert-audit-row (:id prof) "move-files" forged "backend"
                          {:initiator "app" :move-audit-provenance "rpc-v1"})
        (insert-audit-row (:id prof) "move-files" {})
        (insert-audit-row (:id prof) "create-project")
        (let [cursor (cursor-of consumer/admin-console)
              data   (ex-data (try (run-admin-console)
                                   (catch Throwable cause cause)))]
          (t/is (= :admin-console-move-audit-disabled (:code data)))
          (t/is (= cursor (cursor-of consumer/admin-console)))
          (t/is (= 4 (unread-count consumer/admin-console)))
          (t/is (empty? (:call-args-list @admin-console-mock))))))
    (with-redefs [cf/flags #{:admin-console}
                  cf/get (fn [key] (if (= key :admin-console-move-audit-enabled)
                                     true
                                     (get-config key)))]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (run-admin-console)
        (let [[_ _ params] (:call-args @admin-console-mock)
              events       (:events params)]
          (t/is (= ["create-file" "move-files" "move-files" "create-project"] (mapv :name events)))
          (t/is (= props (:props (second events))))
          (let [wire (json/decode (json/encode (second events) :key-fn json/write-camel-key)
                                  :key-fn json/read-kebab-key)]
            (t/is (= "known" (get-in wire [:props :move-audit-scope :source :status])))
            (t/is (= (str (get-in scope [:source :organization-id]))
                     (get-in wire [:props :sso-exemptions 0 :organization-id]))))
          (t/is (= {} (:props (nth events 2))))
          (t/is (= 0 (unread-count consumer/admin-console))))))))

(t/deftest consumer-admin-console-ordinary-exemptions-require-opt-in
  (let [prof       (th/create-profile* 11 {:is-active true})
        exemptions [{:organization-id (uuid/next)}]
        context    {:initiator "app" :sso-audit-provenance "rpc-v1"}
        get-config cf/get]
    (with-redefs [cf/flags #{:admin-console}
                  cf/get (fn [key] (if (= key :admin-console-move-audit-enabled)
                                     false
                                     (get-config key)))]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "create-project" {:business true} "backend")
        (insert-audit-row (:id prof) "create-file" {:sso-exemptions exemptions} "backend" context)
        (insert-audit-row (:id prof) "create-project" {:business false} "backend")
        (let [cursor (cursor-of consumer/admin-console)
              data   (ex-data (try (run-admin-console)
                                   (catch Throwable cause cause)))]
          (t/is (= :admin-console-move-audit-disabled (:code data)))
          (t/is (= cursor (cursor-of consumer/admin-console)))
          (t/is (= 3 (unread-count consumer/admin-console)))
          (t/is (empty? (:call-args-list @admin-console-mock))))))
    (with-redefs [cf/flags #{:admin-console}
                  cf/get (fn [key] (if (= key :admin-console-move-audit-enabled)
                                     true
                                     (get-config key)))]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (run-admin-console)
        (let [[_ _ params] (:call-args @admin-console-mock)]
          (t/is (= [{:business true} {:sso-exemptions exemptions} {:business false}]
                   (mapv :props (:events params))))
          (t/is (= 0 (unread-count consumer/admin-console))))))))

(t/deftest consumer-admin-console-untrusted-exemptions-do-not-block-opt-out
  (let [prof       (th/create-profile* 12 {:is-active true})
        exemptions [{:organization-id (uuid/next)}]
        props      {:sso-exemptions exemptions}
        marker     {:initiator "app" :sso-audit-provenance "rpc-v1"}
        get-config cf/get]
    (with-redefs [cf/flags #{:admin-console}
                  cf/get (fn [key] (if (= key :admin-console-move-audit-enabled)
                                     false
                                     (get-config key)))]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "create-file" props "backend" {:initiator "app"})
        (insert-audit-row (:id prof) "create-file" props "backend"
                          {:initiator "admin-console" :sso-audit-provenance "rpc-v1"})
        (insert-audit-row (:id prof) "create-file" props "frontend" marker)
        (insert-audit-row (:id prof) "create-file" {:sso-exemptions []} "backend" marker)
        (insert-audit-row (:id prof) "create-file" {} "backend" marker)
        (run-admin-console)
        (let [[_ _ params] (:call-args @admin-console-mock)]
          (t/is (= [{} {} {} {}] (mapv :props (:events params))))
          (t/is (= 0 (unread-count consumer/admin-console))))))))

(t/deftest consumer-admin-console-ordinary-exemptions-require-trusted-provenance
  (let [prof       (th/create-profile* 12 {:is-active true})
        exemptions [{:organization-id (uuid/next)}]
        props      {:sso-exemptions exemptions}
        marker     {:initiator "app" :sso-audit-provenance "rpc-v1"}
        get-config cf/get]
    (with-redefs [cf/flags #{:admin-console}
                  cf/get (fn [key] (if (= key :admin-console-move-audit-enabled)
                                     true
                                     (get-config key)))]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "create-file" props "backend" marker)
        (insert-audit-row (:id prof) "create-file" props "backend" {:initiator "app"})
        (insert-audit-row (:id prof) "create-file" props "backend"
                          {:initiator "admin-console" :sso-audit-provenance "rpc-v1"})
        (insert-audit-row (:id prof) "create-file" props "frontend" marker)
        (run-admin-console)
        (let [[_ _ params] (:call-args @admin-console-mock)]
          (t/is (= [props {} {}] (mapv :props (:events params))))
          (t/is (= 0 (unread-count consumer/admin-console))))))))

(t/deftest consumer-admin-console-rejects-unproven-move-scope
  (let [prof       (th/create-profile* 12 {:is-active true})
        forged     {:move-audit-scope {:source {:organization-id (uuid/next)}}
                    :sso-exemptions [{:organization-id (uuid/next)}]}
        get-config cf/get]
    (with-redefs [cf/flags #{:admin-console}
                  cf/get (fn [key] (if (= key :admin-console-move-audit-enabled)
                                     true
                                     (get-config key)))]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "move-files" forged "backend" {:initiator "app"})
        ;; The authenticated management ingest accepts context but fixes
        ;; initiator to the shared-key identity, not "app".
        (insert-audit-row (:id prof) "move-files" forged "backend"
                          {:initiator "admin-console" :move-audit-provenance "rpc-v1"})
        (insert-audit-row (:id prof) "move-files" forged "frontend"
                          {:initiator "app" :move-audit-provenance "rpc-v1"})
        (run-admin-console)
        (let [[_ _ params] (:call-args @admin-console-mock)]
          (t/is (= 2 (count (:events params))))
          (t/is (= [{} {}] (mapv :props (:events params))))
          (t/is (= 0 (unread-count consumer/admin-console))))))))

(t/deftest transit-forged-symbols-cannot-spoof-move-json
  (let [prof    (th/create-profile* 13 {:is-active true})
        source  (uuid/next)
        dest    (uuid/next)
        org     (uuid/next)
        request (reify yetti.request/IRequest
                  (get-header [_ _] nil)
                  (remote-addr [_] "127.0.0.1"))
        wire    (transit/encode-str {:source-team-id (uuid/next)
                                     :dest-team-id (uuid/next)
                                     :sourceTeamId (uuid/next)
                                     :destTeamId (uuid/next)
                                     "sourceTeamId" (uuid/next)
                                     "source-team-id" (uuid/next)
                                     "destTeamId" (uuid/next)
                                     "dest-team-id" (uuid/next)
                                     'sourceTeamId (uuid/next)
                                     'source-team-id (uuid/next)
                                     'destTeamId (uuid/next)
                                     'dest-team-id (uuid/next)
                                     'moveAuditScope "forged"
                                     'move-audit-scope "forged"
                                     'ssoExemptions "forged"
                                     'sso-exemptions "forged"})
        params  (with-meta (assoc (transit/decode-str wire)
                                  ::rpc/profile-id (:id prof)
                                  ::rpc/request-at (ct/now))
                  {:app.http/request request})]
    (with-redefs [audit/submit real-audit-submit
                  cf/flags #{:admin-console}
                  cf/audit-persist? true
                  cf/telemetry-enabled? false
                  cf/webhooks-enabled? false
                  cf/config (assoc cf/config
                                   :admin-console-move-audit-enabled true
                                   :admin-console-uri "http://ac.example/admin-console/"
                                   :admin-console-shared-key "ac-key"
                                   :nexus-shared-key "nexus-key")]
      (let [bodies (atom [])
            client (ig/init-key :app.nitrate/client
                                {::http/client (Object.)
                                 ::setup/shared-keys {:admin-console "ac-key" :nexus "nexus-key"}})
            cfg    {::db/pool (:app.db/pool th/*system*)
                    ::mtx/metrics (th/metrics-stub)
                    :app.nitrate/client client}
            result (with-meta {} {::audit/props {:source-team-id source :dest-team-id dest}})
            event  (audit/prepare-rpc-event {::rpc/module "main" ::rpc/type "action"}
                                            {::sv/name "move-files"}
                                            params result [{:organization-id org}] {source org})]
        (with-mocks [http-mock {:target 'app.http.client/req
                                :return (fn [_ req & _]
                                          (swap! bodies conj (:body req))
                                          {:status 204})}]
          (audit/submit cfg event)
          (consumer/run-pass cfg consumer.admin-console/consumer)
          (t/is (= 1 (count @bodies)))
          (when-let [body (first @bodies)]
            (let [decoded (json/decode body :key-fn json/read-kebab-key)
                  props   (:props (first (:events decoded)))]
              (t/is (= 1 (count (re-seq #"\"sourceTeamId\"\s*:" body))))
              (t/is (= 1 (count (re-seq #"\"destTeamId\"\s*:" body))))
              (t/is (= (str source) (:source-team-id props)))
              (t/is (= (str dest) (:dest-team-id props)))
              (t/is (= (str org) (get-in props [:move-audit-scope :source :organization-id])))
              (t/is (= [{:organization-id (str org)}] (:sso-exemptions props)))
              (t/is (= 1 (count (re-seq #"\"ssoExemptions\"\s*:" body))))))
          (t/is (= 0 (unread-count consumer/admin-console))))))))

(t/deftest transit-forged-symbols-cannot-spoof-ordinary-exemption-json
  (let [prof    (th/create-profile* 13 {:is-active true})
        org     (uuid/next)
        request (reify yetti.request/IRequest
                  (get-header [_ _] nil)
                  (remote-addr [_] "127.0.0.1"))
        wire    (transit/encode-str {:sso-exemptions "forged"
                                     :ssoExemptions "forged"
                                     "sso-exemptions" "forged"
                                     "ssoExemptions" "forged"
                                     'sso-exemptions "forged"
                                     'ssoExemptions "forged"})
        params  (with-meta (assoc (transit/decode-str wire)
                                  ::rpc/profile-id (:id prof)
                                  ::rpc/request-at (ct/now))
                  {:app.http/request request})]
    (with-redefs [audit/submit real-audit-submit
                  cf/flags #{:admin-console}
                  cf/audit-persist? true
                  cf/telemetry-enabled? false
                  cf/webhooks-enabled? false
                  cf/config (assoc cf/config
                                   :admin-console-move-audit-enabled true
                                   :admin-console-uri "http://ac.example/admin-console/"
                                   :admin-console-shared-key "ac-key"
                                   :nexus-shared-key "nexus-key")]
      (let [bodies (atom [])
            client (ig/init-key :app.nitrate/client
                                {::http/client (Object.)
                                 ::setup/shared-keys {:admin-console "ac-key" :nexus "nexus-key"}})
            cfg    {::db/pool (:app.db/pool th/*system*)
                    ::mtx/metrics (th/metrics-stub)
                    :app.nitrate/client client}
            event  (audit/prepare-rpc-event {::rpc/module "main" ::rpc/type "action"}
                                            {::sv/name "create-file"}
                                            params {} [{:organization-id org}])]
        (with-mocks [http-mock {:target 'app.http.client/req
                                :return (fn [_ req & _]
                                          (swap! bodies conj (:body req))
                                          {:status 204})}]
          (audit/submit cfg event)
          (consumer/run-pass cfg consumer.admin-console/consumer)
          (t/is (= 1 (count @bodies)))
          (when-let [body (first @bodies)]
            (let [decoded (json/decode body :key-fn json/read-kebab-key)
                  event   (first (:events decoded))]
              (t/is (= 1 (count (re-seq #"\"ssoExemptions\"\s*:" body))))
              (t/is (= [{:organization-id (str org)}] (get-in event [:props :sso-exemptions])))
              (t/is (= "rpc-v1" (get-in event [:context :sso-audit-provenance])))))
          (t/is (= 0 (unread-count consumer/admin-console))))))))

(t/deftest consumer-admin-console-forwards-organization-attribute-events
  ;; The allowlist dropped these two names during the rebase (upstream
  ;; #12861 and #12932 added them): an event outside it counts as skipped
  ;; and the GC deletes the row, so the admin console never sees the
  ;; attribute change.
  (let [prof (th/create-profile* 13 {:is-active true})]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "create-organization-attribute")
        (insert-audit-row (:id prof) "delete-organization-attribute")
        (insert-audit-row (:id prof) "update-organization-attribute")
        (insert-audit-row (:id prof) "unrelated-event")
        (run-admin-console)
        (t/is (:called? @admin-console-mock))
        (let [[_ _ params] (:call-args @admin-console-mock)]
          (t/is (= ["create-organization-attribute"
                    "delete-organization-attribute"
                    "update-organization-attribute"]
                   (mapv :name (:events params)))))
        (t/is (= 0 (unread-count consumer/admin-console)))))))

(t/deftest consumer-admin-console-forwards-organization-role-events
  ;; The rework of the consumers (#12701) dropped these two names that
  ;; #13163 had added: the admin console lost every org role change and
  ;; every team that passed to the organization owner.
  (let [prof (th/create-profile* 14 {:is-active true})]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "update-organization-member-role")
        (insert-audit-row (:id prof) "transfer-team-ownership")
        (insert-audit-row (:id prof) "unrelated-event")
        (run-admin-console)
        (t/is (:called? @admin-console-mock))
        (let [[_ _ params] (:call-args @admin-console-mock)]
          (t/is (= ["update-organization-member-role"
                    "transfer-team-ownership"]
                   (mapv :name (:events params)))))
        (t/is (= 0 (unread-count consumer/admin-console)))))))

(t/deftest consumer-admin-console-names-the-member-of-an-org-role-change
  ;; The org role entry names its member (#873). Nitrate sends the id; the
  ;; name is filled here, where the profile is loaded anyway, so the role
  ;; change never waits on a lookup. Only that event gets the name.
  (let [actor  (th/create-profile* 15 {:is-active true :fullname "Org Owner"})
        member (th/create-profile* 16 {:is-active true :fullname "Bea Ortiz"})
        other  (th/create-profile* 17 {:is-active true :fullname "Ana Ruiz"})]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id actor) "update-organization-member-role"
                          {:member-id (str (:id member))
                           :previous-value "viewer"
                           :new-value "editor"})
        (insert-audit-row (:id actor) "update-organization-member-role"
                          {:member-id (str (:id member))
                           :member-name "Already named"})
        ;; Its email already set, this member is loaded for the name alone.
        (insert-audit-row (:id actor) "update-organization-member-role"
                          {:member-id (str (:id other))
                           :member-email "kept@example.com"})
        (insert-audit-row (:id actor) "create-organization-invitation"
                          {:member-id (str (:id member))})
        (run-admin-console)
        (let [[_ _ params]                     (:call-args @admin-console-mock)
              [named kept with-email invite] (mapv :props (:events params))]
          (t/is (= "Bea Ortiz" (:member-name named)))
          (t/is (= (:email member) (:member-email named)))
          (t/is (= "Already named" (:member-name kept)))
          (t/is (= "Ana Ruiz" (:member-name with-email)))
          (t/is (= "kept@example.com" (:member-email with-email)))
          (t/is (not (contains? invite :member-name))))))))

(t/deftest consumer-admin-console-advances-over-non-matching-rows
  ;; A selective consumer that finds nothing must still move: otherwise
  ;; the GC would wait for it forever and the buffer would grow.
  (let [prof (th/create-profile* 11 {:is-active true})]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (dotimes [i 200]
          (insert-audit-row (:id prof) (str "unrelated-" i)))
        (run-admin-console)
        (t/is (false? (:called? @admin-console-mock)))
        (t/is (= 0 (unread-count consumer/admin-console)))))))

(def ^:private browser-request
  (reify
    yetti.request/IRequest
    (get-header [_ name]
      (case name
        "x-forwarded-for" "127.0.0.44"
        "x-real-ip" "127.0.0.43"
        nil))))

(t/deftest consumer-admin-console-skips-allowlisted-names-from-the-browser
  ;; Any signed-in profile can call the browser endpoint and name any
  ;; organization in the props. Only the backend records what really
  ;; happened, so a browser row never reaches an organization's log: it
  ;; counts as skipped and the cursor passes it.
  (let [prof  (th/create-profile* 14 {:is-active true})
        props {:organization-id (str (uuid/next))
               :member-id (str (uuid/next))}]
    (th/with-audit-config #{:admin-console}
      (let [out (th/command!
                 (with-meta {::th/type :push-audit-events
                             ::rpc/profile-id (:id prof)
                             :events [{:name "delete-organization-member"
                                       :type "action"
                                       :timestamp (ct/now)
                                       :props props}]}
                   {:app.http/request browser-request}))]
        (t/is (nil? (:error out))))
      ;; The browser row is really in the buffer: what follows skips it,
      ;; it is not missing.
      (t/is (= ["frontend"]
               (mapv :source (th/db-exec! ["SELECT source FROM audit_log
                                             WHERE name = 'delete-organization-member'"]))))
      (insert-audit-row (:id prof) "delete-organization-member" props "backend")
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (run-admin-console)
        (t/is (:called? @admin-console-mock))
        (let [[_ _ params] (:call-args @admin-console-mock)]
          (t/is (= [["delete-organization-member" "backend"]]
                   (mapv (juxt :name :source) (:events params)))))
        (t/is (= 0 (unread-count consumer/admin-console)))))))

(t/deftest consumer-admin-console-error-still-lets-nexus-drain
  (let [prof (th/create-profile* 12 {:is-active true})]
    (with-redefs [cf/flags #{:nexus :admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call
                                       :throw (ex-info "nitrate down" {})}
                   http-mock    {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (run-nexus {:uri archive-uri})
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (run-admin-console)))
        (t/is (= 0 (unread-count consumer/nexus)))
        (t/is (= 1 (unread-count consumer/admin-console)))))))

(t/deftest consumer-admin-console-component-does-not-start-with-the-flag-off
  (with-redefs [cf/flags #{}]
    (t/is (nil? (ig/init-key :app.loggers.audit.consumers.admin-console/consumer
                             (admin-console-cfg (:app.metrics/metrics th/*system*)))))))

(t/deftest consumer-admin-console-encodes-db-rows-for-admin-console
  (let [prof (th/create-profile* 13 {:is-active true})]
    (with-redefs [cf/flags  #{:admin-console}
                  cf/config (assoc cf/config
                                   :admin-console-uri "http://ac.example/admin-console/"
                                   :admin-console-shared-key "ac-key"
                                   :nexus-shared-key "nexus-key")]
      (let [admin-console-bodies (atom [])
            shared-keys    {:admin-console "ac-key" :nexus "nexus-key"}
            client         (ig/init-key :app.nitrate/client
                                        {::http/client       (Object.)
                                         ::setup/shared-keys shared-keys})
            consumer-cfg   {::db/pool           (:app.db/pool th/*system*)
                            ::mtx/metrics       (th/metrics-stub)
                            :app.nitrate/client client}]
        (with-mocks [http-mock {:target 'app.http.client/req
                                :return
                                (fn [_ req & _]
                                  (when (str/includes? (str (:uri req)) "api/audit-log")
                                    (swap! admin-console-bodies conj (:body req)))
                                  {:status 204})}]
          (let [team-id (uuid/next)
                row     (insert-audit-row (:id prof) "create-project"
                                          {:team-id team-id
                                           :sso-exemptions "private"
                                           :ssoExemptions "forged"
                                           "sso-exemptions" "forged"
                                           "ssoExemptions" "forged"
                                           :move-audit-scope "private"
                                           :moveAuditScope "forged"
                                           "move-audit-scope" "forged"
                                           "moveAuditScope" "forged"})]
            (consumer/run-pass consumer-cfg consumer.admin-console/consumer)
            (t/is (= 1 (count @admin-console-bodies)))
            (let [body  (json/decode (first @admin-console-bodies) :key-fn json/read-kebab-key)
                  event (first (:events body))]
              (t/is (= 1 (count (:events body))))
              (t/is (= (str (:id row)) (str (:id event))))
              (t/is (= "create-project" (:name event)))
              (t/is (= "127.0.0.1" (:ip-addr event)))
              (t/is (string? (:created-at event)))
              (t/is (string? (:tracked-at event)))
              (t/is (not (contains? (:props event) :sso-exemptions)))
              (t/is (not (contains? (:props event) :move-audit-scope)))
              (t/is (= (str team-id) (str (get-in event [:props :team-id])))))
            (t/is (= 0 (unread-count consumer/admin-console)))))))))

(t/deftest consumer-admin-console-accepts-a-2xx-response
  ;; The ingest endpoint answers 204 by contract, but a proxy may normalize
  ;; it to another 2xx. Any 2xx is success: the chunk commits and the cursor
  ;; advances instead of freezing on a :malli.core/invalid-schema.
  (let [prof (th/create-profile* 75 {:is-active true})]
    (with-redefs [cf/flags  #{:admin-console}
                  cf/config (assoc cf/config
                                   :admin-console-uri "http://ac.example/admin-console/"
                                   :admin-console-shared-key "ac-key"
                                   :nexus-shared-key "nexus-key")]
      (let [shared-keys  {:admin-console "ac-key" :nexus "nexus-key"}
            client       (ig/init-key :app.nitrate/client
                                      {::http/client       (Object.)
                                       ::setup/shared-keys shared-keys})
            consumer-cfg {::db/pool           (:app.db/pool th/*system*)
                          ::mtx/metrics       (th/metrics-stub)
                          :app.nitrate/client client}]
        (with-mocks [http-mock {:target 'app.http.client/req
                                :return {:status 200 :body "{}"}}]
          (insert-audit-row (:id prof) "create-project")
          (consumer/run-pass consumer-cfg consumer.admin-console/consumer)
          (t/is (= 1 (:call-count @http-mock)))
          (t/is (= 0 (unread-count consumer/admin-console))))))))

(t/deftest consumer-admin-console-enriches-team-name-and-emails
  (let [actor  (th/create-profile* 14 {:is-active true})
        member (th/create-profile* 15 {:is-active true})
        team   (th/create-team* 14 {:profile-id (:id actor)})]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id actor) "create-project"
                          {:team-id   (:id team)
                           :profile-id (:id actor)
                           :user-id   (:id member)
                           :member-id (:id member)
                           ;; Producers store this as a string UUID.
                           :user-who-send-invitation (str (:id actor))})
        (run-admin-console)
        (let [event (admin-console-event admin-console-mock)
              props (:props event)]
          (t/is (= (:name team) (:team-name props)))
          (t/is (= (:email actor) (:profile-email props)))
          (t/is (= (:email member) (:user-email props)))
          (t/is (= (:email member) (:member-email props)))
          (t/is (= (:email actor) (:user-who-send-invitation-email props)))
          ;; Top-level actor fields (event :profile-id), distinct from props.
          (t/is (= (:email actor) (:profile-email event)))
          (t/is (= (:fullname actor) (:profile-name event))))))))

(t/deftest consumer-admin-console-enriches-soft-deleted-team-and-profile
  (let [actor (th/create-profile* 16 {:is-active true})
        other (th/create-profile* 17 {:is-active true})
        team  (th/create-team* 16 {:profile-id (:id actor)})]
    (th/db-update! :team {:deleted-at (ct/now)} {:id (:id team)})
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id other)})
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id actor) "create-project"
                          {:team-id    (:id team)
                           :profile-id (:id other)})
        (run-admin-console)
        (let [event (admin-console-event admin-console-mock)
              props (:props event)]
          (t/is (= (:name team) (:team-name props)))
          (t/is (= (:email other) (:profile-email props)))
          (t/is (= (:email actor) (:profile-email event)))
          (t/is (= (:fullname actor) (:profile-name event))))))))

(t/deftest consumer-admin-console-enriches-soft-deleted-actor-profile
  (let [actor (th/create-profile* 70 {:is-active true})
        team  (th/create-team* 70 {:profile-id (:id actor)})]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id actor)})
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id actor) "create-project"
                          {:team-id (:id team)})
        (run-admin-console)
        (let [event (admin-console-event admin-console-mock)]
          (t/is (= (:email actor) (:profile-email event)))
          (t/is (= (:fullname actor) (:profile-name event))))))))

(t/deftest consumer-admin-console-omits-actor-profile-when-no-usable-id
  (let [actor (th/create-profile* 71 {:is-active true})
        team  (th/create-team* 71 {:profile-id (:id actor)})
        missing (uuid/next)]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row uuid/zero "create-project" {:team-id (:id team)})
        (insert-audit-row missing "create-team" {:team-id (:id team)})
        (run-admin-console)
        (t/is (:called? @admin-console-mock))
        (let [[_ _ params] (:call-args @admin-console-mock)
              events       (:events params)
              by-name      (into {} (map (juxt :name identity) events))
              zero-evt     (get by-name "create-project")
              missing-evt  (get by-name "create-team")]
          (t/is (not (contains? zero-evt :profile-email)))
          (t/is (not (contains? zero-evt :profile-name)))
          (t/is (not (contains? missing-evt :profile-email)))
          (t/is (not (contains? missing-evt :profile-name))))))))

(t/deftest consumer-admin-console-does-not-overwrite-existing-enrich-props
  (let [actor (th/create-profile* 18 {:is-active true})
        team  (th/create-team* 18 {:profile-id (:id actor)})]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id actor) "create-project"
                          {:team-id       (:id team)
                           :team-name     "already-set-name"
                           :profile-id    (:id actor)
                           :profile-email "already-set@example.com"
                           :user-id       (:id actor)
                           :user-email    "already-user@example.com"
                           :member-id     (:id actor)
                           :member-email  "already-member@example.com"
                           :user-who-send-invitation (str (:id actor))
                           :user-who-send-invitation-email "already-inviter@example.com"})
        (run-admin-console)
        (let [props (admin-console-event-props admin-console-mock)]
          (t/is (= "already-set-name" (:team-name props)))
          (t/is (= "already-set@example.com" (:profile-email props)))
          (t/is (= "already-user@example.com" (:user-email props)))
          (t/is (= "already-member@example.com" (:member-email props)))
          (t/is (= "already-inviter@example.com"
                   (:user-who-send-invitation-email props))))))))

(t/deftest consumer-admin-console-does-not-overwrite-existing-actor-profile-fields
  ;; Top-level :profile-email / :profile-name are not stored on the row;
  ;; exercise fill-only via the enrich helper directly.
  (let [actor (th/create-profile* 72 {:is-active true})
        event {:profile-id    (:id actor)
               :profile-email "preset@example.com"
               :profile-name  "Preset Name"
               :props         {}}]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [enriched (first (#'consumer.admin-console/enrich-events
                                         cfg [event]))]
                    (t/is (= "preset@example.com" (:profile-email enriched)))
                    (t/is (= "Preset Name" (:profile-name enriched))))))))

(t/deftest consumer-admin-console-fills-missing-actor-profile-field-independently
  ;; Each top-level key fills on its own; guards an or→and regression in
  ;; collect-actor-ids-needing-profile.
  (let [actor (th/create-profile* 73 {:is-active true})]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [email-only (first (#'consumer.admin-console/enrich-events
                                           cfg [{:profile-id    (:id actor)
                                                 :profile-email "preset@example.com"
                                                 :props         {}}]))
                        name-only  (first (#'consumer.admin-console/enrich-events
                                           cfg [{:profile-id   (:id actor)
                                                 :profile-name "Preset Name"
                                                 :props        {}}]))]
                    (t/is (= "preset@example.com" (:profile-email email-only)))
                    (t/is (= (:fullname actor) (:profile-name email-only)))
                    (t/is (= (:email actor) (:profile-email name-only)))
                    (t/is (= "Preset Name" (:profile-name name-only))))))))

(t/deftest consumer-admin-console-omits-empty-actor-profile-name
  ;; profile.fullname is NOT NULL DEFAULT ''; empty must not become
  ;; :profile-name "".
  (let [actor (th/create-profile* 74 {:is-active true})
        team  (th/create-team* 74 {:profile-id (:id actor)})]
    (th/db-update! :profile {:fullname ""} {:id (:id actor)})
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id actor) "create-project" {:team-id (:id team)})
        (run-admin-console)
        (let [event (admin-console-event admin-console-mock)]
          (t/is (= (:email actor) (:profile-email event)))
          (t/is (not (contains? event :profile-name))))))))

(t/deftest consumer-admin-console-enrich-skips-missing-and-non-uuid-ids
  (let [actor (th/create-profile* 19 {:is-active true})]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id actor) "create-project"
                          {:team-id    (uuid/next)
                           :profile-id (uuid/next)
                           :user-id    "not-a-uuid"
                           :member-id  42})
        (run-admin-console)
        (let [props (admin-console-event-props admin-console-mock)]
          (t/is (nil? (:team-name props)))
          (t/is (nil? (:profile-email props)))
          (t/is (nil? (:user-email props)))
          (t/is (nil? (:member-email props)))
          (t/is (= "not-a-uuid" (:user-id props)))
          (t/is (= 42 (:member-id props))))))))

(t/deftest consumer-admin-console-forwards-export-job-not-legacy-export
  (let [actor (th/create-profile* 20 {:is-active true})
        team  (th/create-team* 20 {:profile-id (:id actor)})]
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id actor) "create-export-binfile-job"
                          {:team-id (:id team)
                           :job-id (uuid/next)
                           :files 1
                           :export-type "detach-libraries"})
        (insert-audit-row (:id actor) "export-binfile"
                          {:file-id (uuid/next)})
        (run-admin-console)
        (let [[_ _ params] (:call-args @admin-console-mock)
              events       (:events params)
              props        (:props (first events))]
          (t/is (= ["create-export-binfile-job"] (mapv :name events)))
          (t/is (= (:id team) (:team-id props)))
          (t/is (= (:name team) (:team-name props))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TELEMETRY: THE ANONYMIZED COPIES
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest consumer-telemetry-sends-only-the-anonymized-copies
  (let [prof (th/create-profile* 70 {:is-active true})]
    (with-redefs [cf/flags #{:telemetry}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
        (insert-audit-row (:id prof) "create-project")
        (insert-shadow-row (:id prof) "create-project")
        (insert-shadow-row (:id prof) "navigate")
        (t/is (= 3 (unread-count consumer/telemetry)))
        (run-telemetry {:uri telemetry-uri})
        (t/is (= 1 (:call-count @http-mock)))
        (let [body (json/decode (-> @http-mock :call-args second :body)
                                :key-fn json/read-kebab-key)]
          (t/is (= "telemetry-events" (name (:type body))))
          (t/is (= (:full cf/version) (:version body)))
          (t/is (some? (:instance-id body)))
          (t/is (= ["create-project" "navigate"] (mapv :name (:events body))))
          (t/is (= #{"telemetry:backend"} (into #{} (map :source) (:events body)))))
        ;; The cursor passed the full row too: it was skipped, not sent.
        (t/is (= 0 (unread-count consumer/telemetry)))
        (t/is (= 1 (count (th/db-exec! ["SELECT * FROM audit_log
                                           WHERE source NOT LIKE 'telemetry:%'"]))))))))

(t/deftest consumer-telemetry-payload-keeps-the-shape-of-the-legacy-cron
  (let [prof (th/create-profile* 71 {:is-active true})]
    (with-redefs [cf/flags #{:telemetry}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
        (insert-shadow-row (:id prof) "navigate")
        (run-telemetry {:uri telemetry-uri})
        (let [body   (json/decode (-> @http-mock :call-args second :body)
                                  :key-fn json/read-kebab-key)
              event  (first (:events body))]
          (t/is (= #{:name :type :source :tracked-at :profile-id :props :context}
                   (set (keys event))))
          (t/is (string? (:tracked-at event)))
          (t/is (= {} (:props event)))
          (t/is (= {} (:context event)))
          (t/is (not (contains? event :id)))
          (t/is (not (contains? event :created-at)))
          (t/is (not (contains? event :ip-addr))))))))

(t/deftest consumer-telemetry-refused-chunk-keeps-the-cursor
  (let [prof (th/create-profile* 72 {:is-active true})]
    (with-redefs [cf/flags #{:telemetry}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 500}}]
        (insert-shadow-row (:id prof) "create-project")
        (let [data (ex-data (try
                              (run-telemetry {:uri telemetry-uri})
                              (catch Throwable cause
                                cause)))]
          (t/is (= :consumer-chunk-refused (:code data)))
          (t/is (= 1 (:events data))))
        (t/is (= 1 (unread-count consumer/telemetry)))
        (t/is (= 1 (count (th/db-exec! ["SELECT * FROM audit_log"]))))))))

(t/deftest consumer-telemetry-pass-with-its-flag-off-sends-nothing
  (with-redefs [cf/flags #{}]
    (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
      (insert-shadow-row uuid/zero "create-project")
      (t/is (= :app.loggers.audit.consumers/disabled
               (consumer/run-pass (telemetry-cfg telemetry-uri)
                                  consumer.telemetry/consumer)))
      (t/is (not (:called? @http-mock))))))

(t/deftest consumer-telemetry-chunks-by-its-own-size
  ;; The catalog declares 10000 rows per chunk for telemetry. Shrinking the
  ;; shared var (as the nexus test does) must not shrink it: the whole chunk
  ;; travels in one request.
  (let [prof  (th/create-profile* 73 {:is-active true})
        names (mapv #(str "telemetry-" %) (range 1 6))]
    (with-redefs [cf/flags #{:telemetry}
                  consumer/chunk-size 3]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
        (doseq [name names]
          (insert-shadow-row (:id prof) name))
        (run-telemetry {:uri telemetry-uri})
        (t/is (= 1 (:call-count @http-mock)))
        (let [body (json/decode (-> @http-mock :call-args second :body)
                                :key-fn json/read-kebab-key)]
          (t/is (= names (mapv :name (:events body)))))))))

(t/deftest consumer-telemetry-component-requires-uri-when-flag-set
  (with-redefs [cf/flags #{:telemetry}
                cf/config (dissoc cf/config :telemetry-uri)]
    (let [data (ex-data (try
                          (ig/init-key :app.loggers.audit.consumers.telemetry/consumer
                                       (telemetry-cfg nil))
                          (catch Throwable cause
                            cause)))]
      (t/is (= :task-not-configured (:code data))))))

(t/deftest consumer-telemetry-component-does-not-start-with-the-flag-off
  (with-redefs [cf/flags #{}]
    (t/is (nil? (ig/init-key :app.loggers.audit.consumers.telemetry/consumer
                             (telemetry-cfg telemetry-uri))))))

(t/deftest consumer-loop-uses-the-pause-of-the-consumer
  ;; Each consumer declares its cadence: telemetry keeps the three hours of
  ;; the legacy cron, and the archives pause for one minute. The
  ;; test wraps the real pause (never replaces it) so halting still has to
  ;; interrupt the thread for real.
  (let [real-sleep px/sleep]
    (doseq [[definition expected] [[consumer.telemetry/consumer 10800000]
                                   [consumer.nexus/consumer 60000]
                                   [consumer.admin-console/consumer 60000]]]
      (let [entered (promise)
            paused  (atom nil)]
        (with-redefs [px/sleep (fn [ms]
                                 (reset! paused ms)
                                 (deliver entered true)
                                 (real-sleep ms))
                      consumer/run-pass (fn [_cfg _consumer] nil)]
          (let [thread (consumer/start-loop {} definition)]
            (t/is (true? (deref entered 5000 false)))
            (consumer/halt thread)
            (t/is (not (.isAlive ^Thread thread)))
            (t/is (= expected @paused))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; THE SNAPSHOT CUT: A ROW OF AN OPEN TRANSACTION IS NEVER SKIPPED
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest cursor-does-not-pass-an-open-transaction
  (let [prof (th/create-profile* 30 {:is-active true})]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (with-open [conn (db/open th/*system*)]
          ;; A inserts and keeps the transaction open.
          (db/exec! conn ["BEGIN"])
          (db/exec! conn ["INSERT INTO audit_log (name, type, profile_id, created_at, tracked_at,
                                                  source, ip_addr, props, context)
                           VALUES ('tx-A', 'action', ?, now(), now(),
                                   'backend', '127.0.0.1', ?, ?)"
                          (:id prof) (db/tjson {}) (db/tjson {})])
          ;; B inserts and commits after A, with a higher xid.
          (insert-audit-row (:id prof) "tx-B")
          (run-nexus {:uri archive-uri})
          ;; A is the oldest live transaction: the cut leaves out B too.
          (t/is (false? (:called? @http-mock)))
          (t/is (= 0 (:seq (cursor-of consumer/nexus))))
          (db/exec! conn ["COMMIT"]))
        ;; A is committed: both rows are visible, in xid order.
        (run-nexus {:uri archive-uri})
        (let [events (-> @http-mock :call-args second :body transit/decode :events)]
          (t/is (= ["tx-A" "tx-B"] (mapv :name events))))
        (t/is (= 0 (unread-count consumer/nexus)))))))

(t/deftest cursor-processes-a-large-transaction-in-chunks-without-loss
  (let [prof  (th/create-profile* 31 {:is-active true})
        names (mapv #(str "lote-" %) (range 1 301))]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (with-open [conn (db/open th/*system*)]
          (insert-rows-in-one-transaction conn "lote-" 300)
          ;; While the transaction is open nothing is visible.
          (run-nexus {:uri archive-uri})
          (t/is (false? (:called? @http-mock)))
          (t/is (= 0 (:seq (cursor-of consumer/nexus))))
          (db/exec! conn ["COMMIT"]))
        ;; After the commit the 300 rows are read in 128-row chunks,
        ;; and the seq within the transaction keeps their order.
        (run-nexus {:uri archive-uri})
        (let [bodies (map #(transit/decode (:body (second %)))
                          (:call-args-list @http-mock))
              events (mapcat :events bodies)]
          (t/is (= [128 128 44] (mapv #(count (:events %)) bodies)))
          (t/is (= names (mapv :name events))))
        (t/is (= 0 (unread-count consumer/nexus)))))))

(t/deftest cursor-lock-serializes-two-runs-of-the-same-consumer
  (let [prof (th/create-profile* 32 {:is-active true})]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (with-open [conn (db/open th/*system*)]
          (db/exec! conn ["BEGIN"])
          (db/exec! conn ["SELECT consumer FROM audit_log_consumer_cursor
                            WHERE consumer = ?::smallint FOR UPDATE"
                          consumer/nexus])
          (let [system th/*system*
                job    (future (binding [th/*system* system]
                                 (run-nexus {:uri archive-uri})))]
            (Thread/sleep 500)
            ;; The run is blocked on the cursor: it never sent.
            (t/is (false? (:called? @http-mock)))
            (db/exec! conn ["COMMIT"])
            (t/is (not= :timeout (deref job 10000 :timeout))))
          (t/is (:called? @http-mock))
          (t/is (= 0 (unread-count consumer/nexus))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; THE TICK: ONE PASS ACROSS INSTANCES, WITH A FRONTIER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- sent-event-names
  "The event names of every batch the http mock received, in order."
  [http-mock]
  (->> (:call-args-list @http-mock)
       (mapcat (comp :events transit/decode :body second))
       (mapv :name)))

(defn- hold-tick
  "Take the tick lock of a consumer on a connection, as another instance
  would, answering the [classid objid] pair the caller releases with."
  [conn consumer-id]
  (let [[classid objid] (#'consumer/tick-lock-key consumer-id)]
    (assert (true? (db/session-try-lock conn classid objid)))
    [classid objid]))

(defn- release-tick
  [conn [classid objid]]
  (db/session-unlock conn classid objid))

(t/deftest consumer-tick-skips-when-another-instance-holds-it
  (let [prof (th/create-profile* 33 {:is-active true})]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (with-open [conn (db/open th/*system*)]
          (let [tick (hold-tick conn consumer/nexus)]
            ;; Another instance is draining: this pass does nothing.
            (t/is (= ::consumer/busy (run-nexus {:uri archive-uri})))
            (t/is (false? (:called? @http-mock)))
            (t/is (= 0 (:seq (cursor-of consumer/nexus))))
            (t/is (true? (release-tick conn tick)))))
        ;; With the tick free, the same pass drains.
        (run-nexus {:uri archive-uri})
        (t/is (:called? @http-mock))
        (t/is (= 0 (unread-count consumer/nexus)))))))

(t/deftest consumer-tick-busy-records-only-the-pass-counter
  (let [prof     (th/create-profile* 34 {:is-active true})
        recorded (atom [])]
    (with-redefs [cf/flags #{:nexus}
                  consumer/record-count (fn [_ id labels amount]
                                          (swap! recorded conj [id labels amount]))]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (with-open [conn (db/open th/*system*)]
          (let [tick (hold-tick conn consumer/nexus)]
            (t/is (= ::consumer/busy (run-nexus {:uri archive-uri})))
            (release-tick conn tick)))
        (t/is (= [[:audit-consumer-passes ["nexus" "busy"] 1]] @recorded))
        (t/is (false? (:called? @http-mock)))))))

(t/deftest consumer-tick-never-collides-with-a-file-lock
  ;; `update-file` takes a one-key advisory lock from the hash of the file
  ;; id; the consumers take a two-key one, a different lock space, so a
  ;; file lock with the same numbers cannot block a pass.
  (let [prof (th/create-profile* 36 {:is-active true})
        [classid objid] (#'consumer/tick-lock-key consumer/nexus)
        bigint-key (+ (* (long classid) 4294967296) objid)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (with-open [conn (db/open th/*system*)]
          (t/is (true? (:lock (db/exec-one! conn
                                            ["select pg_try_advisory_lock(?::bigint) as lock"
                                             bigint-key]))))
          (t/is (not= ::consumer/busy (run-nexus {:uri archive-uri})))
          (t/is (:called? @http-mock))
          (db/exec-one! conn ["select pg_advisory_unlock(?::bigint)" bigint-key]))))))

(defn- make-pool
  "A dedicated pool, to pin how many connections a pass needs."
  ([max-size] (make-pool max-size {}))
  ([max-size extra]
   (ig/init-key :app.db/pool
                (merge {::db/uri      (:database-uri th/config)
                        ::db/username (:database-username th/config)
                        ::db/password (:database-password th/config)
                        ::db/max-size max-size
                        ::db/name     :test-consumers
                        ::mtx/metrics (ig/init-key :app.metrics/metrics {:default {}})}
                       extra))))

(defn- run-nexus-on
  "Run one nexus pass merging `overrides` over the test cfg."
  [overrides]
  (consumer/run-pass
   (merge (nexus-cfg archive-uri) overrides)
   consumer.nexus/consumer))

(t/deftest consumer-pass-needs-one-connection
  ;; The frontier, every chunk transaction and the lag gauge run on the
  ;; connection that holds the tick: a pool of one is enough.
  (let [prof (th/create-profile* 37 {:is-active true})
        pool (make-pool 1)]
    (try
      (with-redefs [cf/flags #{:nexus}]
        (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
          (with-open [conn (db/open th/*system*)]
            (insert-rows-in-one-transaction conn "lote-" 300)
            (db/exec! conn ["COMMIT"]))
          (run-nexus-on {::db/pool pool})
          (let [bodies (map #(transit/decode (:body (second %)))
                            (:call-args-list @http-mock))]
            (t/is (= [128 128 44] (mapv #(count (:events %)) bodies))))
          (t/is (= 0 (unread-count consumer/nexus)))))
      (finally
        (ig/halt-key! :app.db/pool pool)))))

(t/deftest consumer-pass-clears-a-stale-tick-on-the-borrowed-connection
  ;; A pass that could not release the tick leaves it on its pooled
  ;; connection; the next pass borrows that connection, clears whatever it
  ;; carries and drains.
  (let [prof (th/create-profile* 38 {:is-active true})
        pool (make-pool 1)]
    (try
      (with-redefs [cf/flags #{:nexus}]
        (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
          (insert-audit-row (:id prof) "create-project")
          (with-open [conn (db/open pool)]
            (let [[classid objid] (#'consumer/tick-lock-key consumer/nexus)]
              (t/is (true? (db/session-try-lock conn classid objid)))))
          (run-nexus-on {::db/pool pool})
          (t/is (:called? @http-mock))
          (t/is (= 0 (unread-count consumer/nexus)))))
      (finally
        (ig/halt-key! :app.db/pool pool)))))

(t/deftest consumer-without-a-cursor-starts-at-the-beginning
  ;; The migration does not seed cursors: a consumer with no row creates
  ;; one at (0, 0), so its first pass processes the buffer that is already
  ;; there instead of skipping the history.
  (let [prof (th/create-profile* 45 {:is-active true})]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (insert-audit-row (:id prof) "create-file")
        (th/db-exec! ["DELETE FROM audit_log_consumer_cursor
                        WHERE consumer = ?::smallint"
                      consumer/nexus])
        (run-nexus {:uri archive-uri})
        (t/is (:called? @http-mock))
        (t/is (some? (cursor-of consumer/nexus)))
        (t/is (= 0 (unread-count consumer/nexus)))))))

(t/deftest consumer-pass-with-its-flag-off-sends-nothing
  ;; `run-pass` is public and its docstring invites direct calls. The loop
  ;; is gated at boot, so the pass checks the flag too: with it off nothing
  ;; is sent and the cursor is neither created nor advanced.
  (let [prof (th/create-profile* 46 {:is-active true})]
    (with-redefs [cf/flags #{}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (th/db-exec! ["DELETE FROM audit_log_consumer_cursor
                        WHERE consumer = ?::smallint"
                      consumer/nexus])
        (t/is (= ::consumer/disabled (run-nexus {:uri archive-uri})))
        (t/is (false? (:called? @http-mock)))
        (t/is (nil? (cursor-of consumer/nexus)))))))

(t/deftest admin-console-pass-with-its-flag-off-sends-nothing
  ;; `nitrate/call` returns nil when `:admin-console` is off, so without the
  ;; gate the pass would count the nil as success and advance the cursor
  ;; over events that never reached the destination.
  (let [prof (th/create-profile* 47 {:is-active true})]
    (th/with-audit-config #{:nexus}
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (th/db-exec! ["DELETE FROM audit_log_consumer_cursor
                        WHERE consumer = ?::smallint"
                      consumer/admin-console])
        (t/is (= ::consumer/disabled (run-admin-console)))
        (t/is (false? (:called? @http-mock)))
        (t/is (nil? (cursor-of consumer/admin-console)))))))

(t/deftest consumer-pass-stops-at-the-watermark
  ;; A pass drains up to the newest row that existed when it started: a
  ;; row committed while the pass runs is left for the next one, so the
  ;; pass ends instead of chasing a tail of tiny chunks for ever.
  (let [prof    (th/create-profile* 35 {:is-active true})
        arrived (atom 0)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req
                              :return (fn [_ _ & _]
                                        (when (= 1 (swap! arrived inc))
                                          (insert-audit-row (:id prof) "mid-pass"))
                                        {:status 204})}]
        (insert-audit-row (:id prof) "before-1")
        (insert-audit-row (:id prof) "before-2")
        (run-nexus {:uri archive-uri})
        (t/is (= 1 (:call-count @http-mock)))
        (t/is (= ["before-1" "before-2"] (sent-event-names http-mock)))
        ;; The row of the pass in course waits for the next one.
        (t/is (= 1 (unread-count consumer/nexus)))
        (run-nexus {:uri archive-uri})
        (t/is (= 2 (:call-count @http-mock)))
        (t/is (= ["before-1" "before-2" "mid-pass"] (sent-event-names http-mock)))
        (t/is (= 0 (unread-count consumer/nexus)))))))

(t/deftest consumer-loop-runs-passes-until-interrupted
  (let [passes (atom 0)]
    (with-redefs [consumer/sleep-ms 10
                  consumer/run-pass (fn [_cfg _consumer] (swap! passes inc))]
      (do
        (let [thread (consumer/start-loop {} (assoc consumer.nexus/consumer :options {:pause-ms 10}))]
          (try
            (loop [i 0]
              (when (and (< @passes 3) (< i 300))
                (Thread/sleep 5)
                (recur (inc i))))
            (t/is (<= 3 @passes))
            (finally
              (px/interrupt! thread)))
          (.join ^Thread thread 5000)
          (t/is (false? (.isAlive ^Thread thread))))))))

(t/deftest consumer-loop-survives-a-failing-pass
  (let [passes (atom 0)]
    (with-redefs [consumer/sleep-ms 10
                  consumer/run-pass (fn [_cfg _consumer]
                                      (swap! passes inc)
                                      (throw (ex-info "boom" {})))]
      (do
        (let [thread (consumer/start-loop {} (assoc consumer.nexus/consumer :options {:pause-ms 10}))]
          (try
            (loop [i 0]
              (when (and (< @passes 3) (< i 300))
                (Thread/sleep 5)
                (recur (inc i))))
            (t/is (<= 3 @passes))
            (finally
              (px/interrupt! thread)))
          (.join ^Thread thread 5000)
          (t/is (false? (.isAlive ^Thread thread))))))))

(t/deftest consumer-component-starts-a-loop-that-halt-stops
  ;; The component is the only door to the loop: it starts a pass, keeps
  ;; running it and `halt` stops the thread. The pass is a fake
  ;; on purpose: a real drain here would keep the shared database busy in
  ;; the background while the rest of the namespace runs, which is what
  ;; made this suite alternate. The drain itself is covered by the
  ;; `run-pass` tests.
  (let [passes (atom 0)
        cfg    {::db/pool (:app.db/pool th/*system*)}]
    (with-redefs [cf/flags            #{:nexus}
                  consumer/sleep-ms   10
                  consumer/run-pass   (fn [_cfg _consumer] (swap! passes inc))]
      (let [thread (consumer/init cfg
                                  (assoc consumer.nexus/consumer
                                         :prepare identity
                                         :options {:pause-ms 10}))]
        (try
          (t/is (th/wait-for #(<= 3 @passes)))
          (finally
            (consumer/halt thread)))
        (t/is (false? (.isAlive ^Thread thread)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; METRICS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; The pass cfg of these tests carries an isolated metrics registry
;; (pattern from `jobs-metrics-test`), so assertions read exact values
;; instead of the shared test-system registry. `th/run-task!` would use
;; the latter and its counts would leak across tests.
(def ^:private consumer-metric-ids
  [:audit-consumer-events :audit-consumer-discarded :audit-consumer-lag
   :audit-consumer-passes])

(defn- make-consumer-metrics
  []
  (ig/init-key :app.metrics/metrics
               {:default (select-keys main/default-metrics consumer-metric-ids)}))

(defn- invoke-nexus
  "Run one nexus pass with an isolated metrics registry, so assertions
  read exact values instead of the shared test-system registry."
  [metrics params]
  (consumer/run-pass
   (nexus-cfg (:uri params) metrics)
   consumer.nexus/consumer))

(defn- invoke-admin-console
  "Run one admin-console pass with an isolated metrics registry."
  [metrics]
  (consumer/run-pass
   (admin-console-cfg metrics)
   consumer.admin-console/consumer))

(defn- invoke-both
  "Invoke both consumer handlers sharing one isolated metrics
  registry, Nexus first (the historical single-run order)."
  [metrics params]
  (invoke-nexus metrics params)
  (invoke-admin-console metrics))

(defn- counter-value
  [metrics id labels]
  (let [collector (mtx/get-collector metrics id)
        instance  (::mdef/instance collector)
        child     (.labels ^Counter instance (into-array String labels))]
    (.get ^Counter$Child child)))

(t/deftest telemetry-sends-old-shadows-still-in-the-buffer
  (with-redefs [cf/flags #{:telemetry}]
    (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
      (insert-audit-row uuid/zero "full")
      (insert-shadow-row uuid/zero "old"
                         (ct/minus (ct/now) (ct/duration {:days 8})))
      (insert-shadow-row uuid/zero "recent")
      (insert-audit-row uuid/zero "last-full")
      (let [metrics (make-consumer-metrics)
            process (:process consumer.telemetry/consumer)
            chunks  (atom [])]
        (consumer/run-pass
         (telemetry-cfg telemetry-uri metrics)
         (assoc consumer.telemetry/consumer
                :process (fn [cfg rows]
                           (swap! chunks into rows)
                           (process cfg rows))))
        (let [body (json/decode (-> @http-mock :call-args second :body)
                                :key-fn json/read-kebab-key)
              full (remove #(= "telemetry:backend" (:source %)) @chunks)]
          (t/is (= ["old" "recent"] (mapv :name (:events body))))
          (t/is (= ["full" "last-full"] (mapv :name full)))
          (t/is (every? #(and (nil? (:props %)) (nil? (:context %))) full))
          (t/is (= 0 (unread-count consumer/telemetry)))
          (t/is (= 2.0 (counter-value metrics :audit-consumer-events ["telemetry" "processed"])))
          (t/is (= 2.0 (counter-value metrics :audit-consumer-events ["telemetry" "skipped"]))))))))

(defn- gauge-value
  [metrics id labels]
  (let [collector (mtx/get-collector metrics id)
        instance  (::mdef/instance collector)
        child     (.labels ^Gauge instance (into-array String labels))]
    (.get ^Gauge$Child child)))

(t/deftest consumer-admin-console-rejects-a-3xx-response
  ;; A redirect is a configuration error, not a success: the chunk rolls
  ;; back, the cursor does not advance and the pass counts failed. The test
  ;; pins the typed error: without the 3xx branch the pass also fails, but
  ;; with :malli.core/invalid-schema.
  (let [prof    (th/create-profile* 76 {:is-active true})
        metrics (make-consumer-metrics)]
    (with-redefs [cf/flags  #{:admin-console}
                  cf/config (assoc cf/config
                                   :admin-console-uri "http://ac.example/admin-console/"
                                   :admin-console-shared-key "ac-key"
                                   :nexus-shared-key "nexus-key")]
      (let [shared-keys  {:admin-console "ac-key" :nexus "nexus-key"}
            client       (ig/init-key :app.nitrate/client
                                      {::http/client       (Object.)
                                       ::setup/shared-keys shared-keys})
            consumer-cfg {::db/pool           (:app.db/pool th/*system*)
                          ::mtx/metrics       metrics
                          :app.nitrate/client client}]
        (with-mocks [http-mock {:target 'app.http.client/req
                                :return {:status 302
                                         :headers {"location" "http://ac.example/admin-console/api/audit-log"}
                                         :body ""}}]
          (insert-audit-row (:id prof) "create-project")
          (let [err (try
                      (consumer/run-pass consumer-cfg consumer.admin-console/consumer)
                      nil
                      (catch clojure.lang.ExceptionInfo e e))]
            (t/is (= :admin-console-send-failed (:code (ex-data err))))
            (t/is (= :nitrate-http-error (:type (ex-data (ex-cause err)))))
            (t/is (= 302 (:status (ex-data (ex-cause err))))))
          (t/is (= 1 (unread-count consumer/admin-console)))
          (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["admin-console" "failed"]))))))))

(t/deftest consumer-empty-pass-records-lag-zero
  (let [metrics (make-consumer-metrics)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        ;; No rows: the pass finds no frontier and sends nothing.
        (invoke-nexus metrics {:uri archive-uri})
        (t/is (false? (:called? @http-mock)))
        (t/is (zero? (gauge-value metrics :audit-consumer-lag ["nexus"])))))))

(t/deftest consumer-records-metrics-on-success
  (let [prof    (th/create-profile* 40 {:is-active true})
        metrics (make-consumer-metrics)]
    (with-redefs [cf/flags #{:nexus :admin-console}]
      (with-mocks [admin-console-mock {:target 'app.nitrate/call :return nil}
                   http-mock    {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (insert-audit-row (:id prof) "unrelated-event")
        (invoke-both metrics {:uri archive-uri})
        (t/is (= 2.0 (counter-value metrics :audit-consumer-events ["nexus" "processed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["admin-console" "processed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["admin-console" "skipped"])))
        (t/is (= 0 (unread-count consumer/nexus)))
        (t/is (= 0 (unread-count consumer/admin-console)))))))

(t/deftest consumer-records-the-lag-gauge
  (let [prof    (th/create-profile* 41 {:is-active true})
        metrics (make-consumer-metrics)]
    (insert-audit-row (:id prof) "create-project")
    (insert-audit-row (:id prof) "create-file")
    ;; The cursor is still at zero: two confirmed events behind.
    (with-open [conn (db/open th/*system*)]
      (#'consumer/record-lag conn metrics consumer.nexus/consumer))
    (t/is (= 2.0 (gauge-value metrics :audit-consumer-lag ["nexus"])))))

(t/deftest consumer-pass-counter-records-ok-and-busy
  (let [prof    (th/create-profile* 39 {:is-active true})
        metrics (make-consumer-metrics)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (invoke-nexus metrics {:uri archive-uri})
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "ok"])))

        (insert-audit-row (:id prof) "create-file")
        (with-open [conn (db/open th/*system*)]
          (let [tick (hold-tick conn consumer/nexus)]
            (t/is (= ::consumer/busy (invoke-nexus metrics {:uri archive-uri})))
            (release-tick conn tick)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "busy"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "ok"])))))))

(t/deftest consumer-pass-counter-records-a-failure-and-releases-the-tick
  (let [prof    (th/create-profile* 40 {:is-active true})
        metrics (make-consumer-metrics)
        calls   (atom 0)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req
                              :return (fn [_ _ & _]
                                        (if (= 1 (swap! calls inc))
                                          (throw (ex-info "timeout" {}))
                                          {:status 204}))}]
        (insert-audit-row (:id prof) "create-project")
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (invoke-nexus metrics {:uri archive-uri})))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "failed"])))
        ;; The tick was released: the next pass drains and counts ok.
        (invoke-nexus metrics {:uri archive-uri})
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "ok"])))
        (t/is (= 0 (unread-count consumer/nexus)))))))

(t/deftest consumer-pass-counter-counts-a-frontier-failure-as-failed
  ;; The counter covers the whole pass, not only the chunk send: a read
  ;; that fails before the first chunk is a failed pass too.
  (let [metrics (make-consumer-metrics)]
    (with-redefs [cf/flags #{:nexus}
                  consumer/sql:last-visible "SELECT 1/0 AS xid_text, 0::bigint AS seq"]
      (t/is (thrown? Exception (invoke-nexus metrics {:uri archive-uri})))
      (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "failed"])))
      (t/is (zero? (counter-value metrics :audit-consumer-passes ["nexus" "ok"]))))))

(t/deftest consumer-pass-survives-an-unlock-failure
  ;; A release that fails is logged and swallowed: it must not replace the
  ;; result of the pass. The real unlock still runs, so the test leaves no
  ;; session lock behind on a pooled connection.
  (let [prof        (th/create-profile* 46 {:is-active true})
        metrics     (make-consumer-metrics)
        real-unlock db/session-unlock]
    (with-redefs [cf/flags           #{:nexus}
                  db/session-unlock (fn [& args]
                                      (apply real-unlock args)
                                      (throw (ex-info "gone" {})))]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (t/is (nil? (invoke-nexus metrics {:uri archive-uri})))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "ok"])))
        (t/is (= 0 (unread-count consumer/nexus)))))
    ;; No advisory lock of the tick stays in the database: the mock released
    ;; it for real before throwing. Read pg_locks (all sessions), because a
    ;; session that already holds a lock can re-acquire it and answer true.
    (let [[classid objid] (#'consumer/tick-lock-key consumer/nexus)]
      (t/is (zero? (:cnt (th/db-exec-one!
                          ["SELECT count(*) AS cnt
                              FROM pg_locks
                             WHERE locktype = 'advisory'
                               AND classid = ?::int
                               AND objid = ?::int
                               AND objsubid = 2"
                           classid objid])))))))

(t/deftest consumer-pass-reports-the-chunks-that-committed-before-a-failure
  ;; A refusal on the second chunk must not hide the 128 events of the
  ;; first: its transaction committed and the cursor moved past it.
  (let [prof    (th/create-profile* 43 {:is-active true})
        metrics (make-consumer-metrics)
        calls   (atom 0)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req
                              :return (fn [_ _ & _]
                                        (if (= 2 (swap! calls inc))
                                          (throw (ex-info "timeout" {}))
                                          {:status 204}))}]
        (with-open [conn (db/open th/*system*)]
          (insert-rows-in-one-transaction conn "lote-" 300)
          (db/exec! conn ["COMMIT"]))
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (invoke-nexus metrics {:uri archive-uri})))
        ;; The first chunk committed and the cursor moved past it.
        (t/is (= 172 (unread-count consumer/nexus)))
        (t/is (= 128.0 (counter-value metrics :audit-consumer-events ["nexus" "processed"])))
        (t/is (= 128.0 (counter-value metrics :audit-consumer-events ["nexus" "failed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "failed"])))))))

(t/deftest consumer-busy-does-not-sample-the-lag
  (let [prof    (th/create-profile* 41 {:is-active true})
        metrics (make-consumer-metrics)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (invoke-nexus metrics {:uri archive-uri})
        (t/is (zero? (gauge-value metrics :audit-consumer-lag ["nexus"])))

        (insert-audit-row (:id prof) "create-file")
        (with-open [conn (db/open th/*system*)]
          (let [tick (hold-tick conn consumer/nexus)]
            (t/is (= ::consumer/busy (invoke-nexus metrics {:uri archive-uri})))
            (release-tick conn tick)))
        ;; Still the sample of the first pass, not the row behind.
        (t/is (zero? (gauge-value metrics :audit-consumer-lag ["nexus"])))))))

(t/deftest consumer-pass-sends-full-chunks-under-continuous-traffic
  (let [prof    (th/create-profile* 42 {:is-active true})
        arrived (atom 0)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req
                              :return (fn [_ _ & _]
                                        (swap! arrived inc)
                                        (insert-audit-row (:id prof) (str "during-" @arrived))
                                        {:status 204})}]
        (with-open [conn (db/open th/*system*)]
          (insert-rows-in-one-transaction conn "lote-" 300)
          (db/exec! conn ["COMMIT"]))
        (run-nexus {:uri archive-uri})
        (let [bodies (map #(transit/decode (:body (second %)))
                          (:call-args-list @http-mock))]
          (t/is (= [128 128 44] (mapv #(count (:events %)) bodies))))
        ;; The rows that arrived during the pass wait for the next one.
        (t/is (= 3 (unread-count consumer/nexus)))))))

(t/deftest consumer-component-does-not-start-on-a-read-only-database
  (let [pool (make-pool 1 {::db/read-only true})]
    (try
      (with-redefs [cf/flags #{:nexus}]
        (t/is (nil? (ig/init-key :app.loggers.audit.consumers.nexus/consumer
                                 (merge (nexus-cfg archive-uri) {::db/pool pool})))))
      (finally
        (ig/halt-key! :app.db/pool pool)))))

(t/deftest consumer-lag-gauge-is-capped
  ;; The gauge counts behind the cursor once per pass; past 10000 it
  ;; saturates, so a long backlog does not turn every pass into an
  ;; O(backlog) count. Remove the LIMIT and this test fails.
  (let [prof    (th/create-profile* 44 {:is-active true})
        metrics (make-consumer-metrics)]
    (with-open [conn (db/open th/*system*)]
      (insert-rows-in-one-transaction conn "lote-" 10001)
      (db/exec! conn ["COMMIT"]))
    (with-open [conn (db/open th/*system*)]
      (#'consumer/record-lag conn metrics consumer.nexus/consumer))
    (t/is (= 10000.0 (gauge-value metrics :audit-consumer-lag ["nexus"])))))

(t/deftest consumer-nexus-transport-failure-records-failed
  (let [prof    (th/create-profile* 42 {:is-active true})
        metrics (make-consumer-metrics)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req
                              :throw (ex-info "timeout" {})}]
        (insert-audit-row (:id prof) "create-project")
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (invoke-nexus metrics {:uri archive-uri})))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "failed"])))
        ;; The chunk rolled back: the cursor did not move.
        (t/is (= 1 (unread-count consumer/nexus)))))))

(t/deftest consumer-nexus-timeout-retries-without-advancing-cursor
  (let [prof    (th/create-profile* 42 {:is-active true})
        metrics (make-consumer-metrics)
        timeout (HttpTimeoutException. "request timed out")]
    (with-redefs [cf/flags #{:nexus}]
      (insert-audit-row (:id prof) "create-project")
      (let [cursor (cursor-of consumer/nexus)]
        (with-mocks [_http-mock {:target 'app.http.client/req :throw timeout}]
          (let [err (try
                      (invoke-nexus metrics {:uri archive-uri})
                      nil
                      (catch clojure.lang.ExceptionInfo cause cause))]
            (t/is (= ::consumer/retry (:type (ex-data err))))
            (t/is (= :nexus-send-failed (:code (ex-data err))))
            (t/is (= 1 (:events (ex-data err))))
            (t/is (identical? timeout (ex-cause err)))))
        (t/is (= cursor (cursor-of consumer/nexus)))
        (t/is (= 1 (unread-count consumer/nexus)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "failed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "failed"])))
        (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
          (invoke-nexus metrics {:uri archive-uri})
          (t/is (= ["create-project"] (sent-event-names http-mock))))
        (t/is (= 0 (unread-count consumer/nexus)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "processed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "ok"])))))))

(t/deftest consumer-nexus-eof-retries-without-advancing-cursor
  (let [prof    (th/create-profile* 42 {:is-active true})
        metrics (make-consumer-metrics)
        eof     (EOFException. "EOF reached while reading")]
    (with-redefs [cf/flags #{:nexus}]
      (insert-audit-row (:id prof) "create-project")
      (let [cursor (cursor-of consumer/nexus)]
        (with-mocks [_http-mock {:target 'app.http.client/req :throw eof}]
          (let [err (try
                      (invoke-nexus metrics {:uri archive-uri})
                      nil
                      (catch clojure.lang.ExceptionInfo cause cause))]
            (t/is (= ::consumer/retry (:type (ex-data err))))
            (t/is (= :nexus-send-failed (:code (ex-data err))))
            (t/is (= 1 (:events (ex-data err))))
            (t/is (identical? eof (ex-cause err)))))
        (t/is (= cursor (cursor-of consumer/nexus)))
        (t/is (= 1 (unread-count consumer/nexus)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "failed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "failed"])))
        (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
          (invoke-nexus metrics {:uri archive-uri})
          (t/is (= ["create-project"] (sent-event-names http-mock))))
        (t/is (= 0 (unread-count consumer/nexus)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "processed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "ok"])))))))

(t/deftest consumer-nexus-socket-error-retries-without-advancing-cursor
  (let [prof    (th/create-profile* 42 {:is-active true})
        metrics (make-consumer-metrics)
        socket  (SocketException. "Connection reset")]
    (with-redefs [cf/flags #{:nexus}]
      (insert-audit-row (:id prof) "create-project")
      (let [cursor (cursor-of consumer/nexus)]
        (with-mocks [_http-mock {:target 'app.http.client/req :throw socket}]
          (let [err (try
                      (invoke-nexus metrics {:uri archive-uri})
                      nil
                      (catch clojure.lang.ExceptionInfo cause cause))]
            (t/is (= ::consumer/retry (:type (ex-data err))))
            (t/is (= :nexus-send-failed (:code (ex-data err))))
            (t/is (= 1 (:events (ex-data err))))
            (t/is (identical? socket (ex-cause err)))))
        (t/is (= cursor (cursor-of consumer/nexus)))
        (t/is (= 1 (unread-count consumer/nexus)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "failed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "failed"])))
        (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
          (invoke-nexus metrics {:uri archive-uri})
          (t/is (= ["create-project"] (sent-event-names http-mock))))
        (t/is (= 0 (unread-count consumer/nexus)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "processed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "ok"])))))))

(t/deftest consumer-nexus-5xx-refusal-retries-without-advancing-cursor
  (let [prof    (th/create-profile* 42 {:is-active true})
        metrics (make-consumer-metrics)
        body    "upstream unavailable"]
    (with-redefs [cf/flags #{:nexus}]
      (insert-audit-row (:id prof) "create-project")
      (let [cursor (cursor-of consumer/nexus)]
        (with-mocks [_http-mock {:target 'app.http.client/req :return {:status 500 :body body}}]
          (let [err (try
                      (invoke-nexus metrics {:uri archive-uri})
                      nil
                      (catch clojure.lang.ExceptionInfo cause cause))]
            (t/is (= ::consumer/retry (:type (ex-data err))))
            (t/is (= :consumer-chunk-refused (:code (ex-data err))))
            (t/is (= 500 (:resp-status (ex-data err))))
            (t/is (= body (:resp-body (ex-data err))))))
        (t/is (= cursor (cursor-of consumer/nexus)))
        (t/is (= 1 (unread-count consumer/nexus)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "failed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "failed"])))
        (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
          (invoke-nexus metrics {:uri archive-uri})
          (t/is (= ["create-project"] (sent-event-names http-mock))))
        (t/is (= 0 (unread-count consumer/nexus)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "processed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "ok"])))))))

(t/deftest consumer-nexus-429-refusal-retries-without-advancing-cursor
  (let [prof    (th/create-profile* 42 {:is-active true})
        metrics (make-consumer-metrics)
        body    "upstream unavailable"]
    (with-redefs [cf/flags #{:nexus}]
      (insert-audit-row (:id prof) "create-project")
      (let [cursor (cursor-of consumer/nexus)]
        (with-mocks [_http-mock {:target 'app.http.client/req :return {:status 429 :body body}}]
          (let [err (try
                      (invoke-nexus metrics {:uri archive-uri})
                      nil
                      (catch clojure.lang.ExceptionInfo cause cause))]
            (t/is (= ::consumer/retry (:type (ex-data err))))
            (t/is (= :consumer-chunk-refused (:code (ex-data err))))
            (t/is (= 429 (:resp-status (ex-data err))))
            (t/is (= body (:resp-body (ex-data err))))))
        (t/is (= cursor (cursor-of consumer/nexus)))
        (t/is (= 1 (unread-count consumer/nexus)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "failed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "failed"])))
        (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
          (invoke-nexus metrics {:uri archive-uri})
          (t/is (= ["create-project"] (sent-event-names http-mock))))
        (t/is (= 0 (unread-count consumer/nexus)))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "processed"])))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-passes ["nexus" "ok"])))))))

(t/deftest consumer-nexus-4xx-refusal-remains-an-error
  (let [prof    (th/create-profile* 43 {:is-active true})
        metrics (make-consumer-metrics)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 400}}]
        (insert-audit-row (:id prof) "create-project")
        (let [err (try
                    (invoke-nexus metrics {:uri archive-uri})
                    nil
                    (catch clojure.lang.ExceptionInfo cause cause))]
          (t/is (= :internal (:type (ex-data err))))
          (t/is (= :consumer-chunk-refused (:code (ex-data err)))))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "failed"])))
        (t/is (= 1 (unread-count consumer/nexus)))))))

(t/deftest consumer-nexus-accepts-only-204-as-success
  (let [prof    (th/create-profile* 43 {:is-active true})
        metrics (make-consumer-metrics)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
        (insert-audit-row (:id prof) "create-project")
        (let [err (try
                    (invoke-nexus metrics {:uri archive-uri})
                    nil
                    (catch clojure.lang.ExceptionInfo cause cause))]
          (t/is (= :internal (:type (ex-data err))))
          (t/is (= :consumer-chunk-refused (:code (ex-data err)))))
        (t/is (= 1.0 (counter-value metrics :audit-consumer-events ["nexus" "failed"])))
        (t/is (= 1 (unread-count consumer/nexus)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PRODUCER: ONE ROW, NO QUEUE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- full-event
  "A complete event for submit*, which (unlike submit) assumes every
  required field is filled."
  [profile-id]
  {:name "create-file" :type "action" :source "backend"
   :profile-id profile-id :ip-addr "127.0.0.1"
   :props {} :context {}
   :created-at (ct/now) :tracked-at (ct/now)})

(t/deftest producer-inserts-one-row-and-no-queue
  (let [prof (th/create-profile* 50 {:is-active true})]
    (th/with-audit-config #{:nexus :admin-console}
      (audit/submit* {::db/pool (:app.db/pool th/*system*)}
                     (full-event (:id prof)))
      (t/is (= 1 (count (th/db-exec! ["SELECT * FROM audit_log"]))))
      ;; The producer never fills the pending queue: the row exists, the
      ;; queue stays empty (or absent, on an installation that predates it).
      (let [{:keys [pending]} (th/db-exec-one!
                               ["SELECT to_regclass('public.audit_log_pending') AS pending"])]
        (t/is (or (nil? pending)
                  (zero? (:cnt (th/db-exec-one!
                                ["SELECT count(*) AS cnt FROM audit_log_pending"]))))))
      ;; The cursors did not move: the row waits for the next drain.
      (t/is (= 1 (unread-count consumer/nexus)))
      (t/is (= 1 (unread-count consumer/admin-console))))))

(t/deftest producer-rollback-leaves-no-row
  (let [prof (th/create-profile* 51 {:is-active true})]
    (th/with-audit-config #{:nexus :admin-console}
      (db/tx-run! {::db/pool    (:app.db/pool th/*system*)
                   ::db/rollback true}
                  (fn [cfg]
                    (audit/submit* cfg (full-event (:id prof)))
                    (t/is (= 1 (count (db/exec! cfg ["SELECT * FROM audit_log"]))))))
      (t/is (= 0 (count (th/db-exec! ["SELECT * FROM audit_log"])))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; GC: DELETE BELOW THE OLDEST CURSOR
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest gc-deletes-only-what-every-enabled-consumer-passed
  (let [prof (th/create-profile* 60 {:is-active true})]
    (with-redefs [cf/flags #{:nexus :admin-console}]
      (with-mocks [http-mock    {:target 'app.http.client/req :return {:status 204}}
                   admin-mock   {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "create-project")
        (run-nexus {:uri archive-uri})
        ;; Nexus passed it, the admin console has not: nothing to delete.
        (t/is (= 0 (run-gc)))
        (t/is (= 1 (count (th/db-exec! ["SELECT * FROM audit_log"]))))
        (run-admin-console)
        (t/is (= 1 (run-gc)))
        (t/is (= 0 (count (th/db-exec! ["SELECT * FROM audit_log"]))))
        (t/is (:called? @http-mock))
        (t/is (:called? @admin-mock))))))

(t/deftest gc-waits-for-a-disabled-consumer
  (let [prof (th/create-profile* 61 {:is-active true})]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row (:id prof) "create-project")
        (run-nexus {:uri archive-uri})
        ;; The admin console is off: its frozen cursor at (0, 0) still
        ;; holds the row. A temporary disable must not let the GC delete
        ;; events that consumer has not read.
        (t/is (= 0 (run-gc)))
        (t/is (= 1 (count (th/db-exec! ["SELECT * FROM audit_log"]))))))))

(t/deftest gc-deletes-the-shadow-what-the-telemetry-consumer-passed
  (let [prof (th/create-profile* 62 {:is-active true})]
    (with-redefs [cf/flags #{:telemetry}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
        (insert-shadow-row (:id prof) "create-project")
        (run-telemetry {:uri telemetry-uri})
        ;; The telemetry path deletes the copy: the count is the rows
        ;; removed by cursor, both paths together.
        (t/is (= 1 (run-gc)))
        (t/is (= 0 (count (th/db-exec! ["SELECT * FROM audit_log"]))))))))

(t/deftest gc-keeps-the-shadow-past-the-telemetry-cursor
  (let [prof (th/create-profile* 62 {:is-active true})]
    ;; The telemetry cursor stays at (0, 0): the copy is after it.
    (with-redefs [cf/flags #{:telemetry}]
      (insert-shadow-row (:id prof) "create-project")
      (t/is (= 0 (run-gc)))
      (t/is (= 1 (count (th/db-exec! ["SELECT * FROM audit_log"])))))))

(t/deftest gc-telemetry-lag-does-not-hold-the-full-rows
  ;; A telemetry pass every three hours must not retain the events Nexus and
  ;; the admin console already archived: each path has its own position.
  (let [prof (th/create-profile* 62 {:is-active true})]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (th/db-exec! ["DELETE FROM audit_log_consumer_cursor
                        WHERE consumer = ?::smallint" consumer/admin-console])
        (insert-audit-row (:id prof) "create-project")
        (run-nexus {:uri archive-uri})
        (insert-shadow-row (:id prof) "navigate")
        (t/is (= 1 (run-gc)))
        (let [rows (th/db-exec! ["SELECT source FROM audit_log"])]
          (t/is (= ["telemetry:backend"] (mapv :source rows))))))))

(t/deftest gc-retention-deletes-the-expired-shadow-without-a-cursor
  ;; The retention window is the guarantee, not the cursors: with no cursor
  ;; at all (nothing has ever run) an eight-day-old copy is still deleted.
  ;; The run counts it with the rest of the rows it removed.
  (th/db-exec! ["DELETE FROM audit_log_consumer_cursor"])
  (insert-shadow-row uuid/zero "create-project"
                     (ct/minus (ct/now) (ct/duration {:days 8})))
  (t/is (= 1 (run-gc)))
  (t/is (= 0 (count (th/db-exec! ["SELECT * FROM audit_log"])))))

(t/deftest gc-retention-keeps-the-young-shadow
  (th/db-exec! ["DELETE FROM audit_log_consumer_cursor"])
  (insert-shadow-row uuid/zero "create-project")
  (t/is (= 0 (run-gc)))
  (t/is (= 1 (count (th/db-exec! ["SELECT * FROM audit_log"])))))

(t/deftest gc-retention-runs-with-telemetry-off
  ;; The flag only decides who ships; retention is about age, so a copy left
  ;; behind by an earlier deployment is deleted with telemetry off.
  (with-redefs [cf/flags #{:nexus}]
    (insert-shadow-row uuid/zero "create-project"
                       (ct/minus (ct/now) (ct/duration {:days 8})))
    (run-gc)
    (t/is (= 0 (count (th/db-exec! ["SELECT * FROM audit_log"]))))))

(t/deftest gc-retention-does-not-delete-the-full-rows
  ;; The window applies to the anonymized copies only: an old full row waits
  ;; for its consumers, however old it is.
  (th/db-exec! ["DELETE FROM audit_log_consumer_cursor"])
  (insert-audit-row uuid/zero "create-project")
  (th/db-exec! ["UPDATE audit_log SET created_at = now() - interval '30 days'"])
  (t/is (= 0 (run-gc)))
  (t/is (= 1 (count (th/db-exec! ["SELECT * FROM audit_log"])))))

(t/deftest gc-records-the-discarded-metric
  (let [prof    (th/create-profile* 63 {:is-active true})
        metrics (make-consumer-metrics)
        job-def (ig/init-key :app.loggers.audit.gc/job-def
                             {::db/pool      (:app.db/pool th/*system*)
                              ::mtx/metrics  metrics})]
    (with-redefs [cf/flags #{:nexus :admin-console}]
      (with-mocks [http-mock  {:target 'app.http.client/req :return {:status 204}}
                   admin-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "create-project")
        (insert-audit-row (:id prof) "create-file")
        ;; An expired copy: the retention window removes it and the run
        ;; counts it too.
        (insert-shadow-row (:id prof) "navigate"
                           (ct/minus (ct/now) (ct/duration {:days 8})))
        (run-nexus {:uri archive-uri})
        (run-admin-console)
        (t/is (= 3 ((::jobs/handler job-def) nil {})))
        (t/is (= 3.0 (counter-value metrics :audit-consumer-discarded ["gc"])))))))

(t/deftest gc-deletes-in-batches
  (let [prof (th/create-profile* 64 {:is-active true})]
    (with-redefs [cf/flags #{:nexus :admin-console}]
      (with-mocks [http-mock  {:target 'app.http.client/req :return {:status 204}}
                   admin-mock {:target 'app.nitrate/call :return nil}]
        (dotimes [i 5]
          (insert-audit-row (:id prof) (str "event-" i)))
        (run-nexus {:uri archive-uri})
        (run-admin-console)
        (with-bindings {#'gc/batch-size 2}
          (t/is (= 5 (run-gc))))
        (t/is (= 0 (count (th/db-exec! ["SELECT * FROM audit_log"]))))))))

(t/deftest init-registers-the-cursor-when-enabled
  ;; The GC waits for the cursor table, so an enabled consumer must have
  ;; its (0, 0) row before its first pass. A disabled consumer leaves no
  ;; row behind. `start-loop` is replaced so the test leaves no live
  ;; thread behind; the loop itself has its own test.
  (th/db-exec! ["DELETE FROM audit_log_consumer_cursor"])
  (with-redefs [cf/flags            #{:nexus}
                consumer/start-loop (fn [_cfg _consumer] nil)]
    (consumer/init
     {::db/pool     (:app.db/pool th/*system*)
      ::mtx/metrics (:app.metrics/metrics th/*system*)}
     (assoc consumer.nexus/consumer :prepare identity))
    (t/is (= 0 (:seq (cursor-of consumer/nexus))))
    (t/is (nil? (cursor-of consumer/admin-console)))))

(t/deftest init-prepares-the-transport-uri
  ;; `prepare` is the single resolution point. The loop and every batch use
  ;; the normalized URI stored in their cfg.
  (doseq [[definition cfg config-key base-uri expected-uri uri-key]
          [[consumer.nexus/consumer
            (nexus-cfg nil)
            :nexus-uri
            "http://nexus.example"
            "http://nexus.example/api/audit"
            ::consumer.nexus/uri]
           [consumer.telemetry/consumer
            (telemetry-cfg nil)
            :telemetry-uri
            telemetry-uri
            telemetry-uri
            ::consumer.telemetry/uri]]]
    (let [started (atom nil)]
      (with-redefs [cf/flags           #{(:flag definition)}
                    cf/config          (assoc cf/config config-key (u/uri base-uri))
                    consumer/start-loop (fn [cfg _consumer]
                                          (reset! started cfg))]
        (consumer/init (assoc cfg uri-key (u/uri "http://stale.example")) definition)
        (t/is (= (u/uri expected-uri) (get @started uri-key)))))))

(t/deftest gc-stops-at-its-time-budget
  ;; A pass has a wall-clock budget: a stream that keeps feeding rows cannot
  ;; hold the job alive forever, and whatever is left waits for the next run.
  (let [prof (th/create-profile* 68 {:is-active true})]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (th/db-exec! ["DELETE FROM audit_log_consumer_cursor
                        WHERE consumer = ?::smallint" consumer/admin-console])
        (dotimes [i 3]
          (insert-audit-row (:id prof) (str "event-" i)))
        (run-nexus {:uri archive-uri})
        (with-bindings {#'gc/run-budget (ct/duration {:seconds 0})}
          (t/is (= 0 (run-gc))))
        (t/is (= 3 (count (th/db-exec! ["SELECT * FROM audit_log"]))))
        ;; The next run has the budget again and drains what was left.
        (t/is (= 3 (run-gc)))
        (t/is (= 0 (count (th/db-exec! ["SELECT * FROM audit_log"]))))))))

(t/deftest gc-a-failing-path-does-not-stop-the-others
  ;; Each path is self-sufficient: a failure logs its path and answers 0, and
  ;; the others still delete and are counted.
  (let [prof (th/create-profile* 69 {:is-active true})]
    ;; One expired copy: the retention path removes it. One fresh copy: its
    ;; cursor has not passed it, so it stays.
    (insert-shadow-row (:id prof) "navigate"
                       (ct/minus (ct/now) (ct/duration {:days 8})))
    (insert-shadow-row (:id prof) "create-project")
    (t/is (= 1 (with-redefs-fn {#'gc/delete-batch
                                (fn [& _] (throw (ex-info "boom" {})))}
                 #(run-gc))))
    (let [rows (th/db-exec! ["SELECT source FROM audit_log"])]
      (t/is (= ["telemetry:backend"] (mapv :source rows))))))

(t/deftest gc-counts-confirmed-batches-before-a-path-fails
  (let [metrics (make-consumer-metrics)
        cfg     {::db/pool (:app.db/pool th/*system*) ::mtx/metrics metrics}
        delete  @#'gc/delete-batch
        calls   (atom 0)]
    (th/db-exec! ["DELETE FROM audit_log_consumer_cursor"])
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row uuid/zero "first")
        (insert-audit-row uuid/zero "second")
        (insert-shadow-row uuid/zero "expired"
                           (ct/minus (ct/now) (ct/duration {:days 8})))
        (run-nexus {:uri archive-uri})
        (with-bindings {#'gc/batch-size 1}
          (t/is (= 2 (with-redefs-fn
                       {#'gc/delete-batch
                        (fn [cfg cursor sql]
                          (if (and (= sql @#'gc/sql:delete-full-batch)
                                   (= 2 (swap! calls inc)))
                            (throw (ex-info "Second batch failed" {}))
                            (delete cfg cursor sql)))}
                       #(gc/delete-consumed cfg)))))
        (t/is (= ["second"] (mapv :name (th/db-exec! ["SELECT name FROM audit_log"]))))
        (t/is (= 2.0 (counter-value metrics :audit-consumer-discarded ["gc"])))))))

(t/deftest gc-does-not-start-another-batch-after-budget-expires
  (let [metrics (make-consumer-metrics)
        cfg     {::mtx/metrics metrics}
        expired (atom false)]
    (with-redefs-fn
      {#'gc/budget-spent? (fn [_] @expired)}
      #(t/is (= 1 (@#'gc/run-path cfg "full"
                                  (fn []
                                    (if (compare-and-set! expired false true)
                                      1
                                      (throw (AssertionError. "Started a late batch"))))))))
    (t/is (= 1.0 (counter-value metrics :audit-consumer-discarded ["gc"])))))

(t/deftest gc-interruption-counts-the-completed-batch-without-starting-another
  (let [metrics (make-consumer-metrics)
        cfg     {::db/pool (:app.db/pool th/*system*) ::mtx/metrics metrics}
        entered (promise)
        release (promise)
        result  (promise)
        batches (atom [])
        thread  (Thread.
                 (fn []
                   (try
                     (deliver result (gc/delete-consumed cfg))
                     (catch Throwable cause
                       (deliver result cause)))))]
    (with-redefs-fn
      {#'gc/delete-batch
       (fn [_ _ sql]
         (swap! batches conj sql)
         (deliver entered true)
         (while (not (realized? release))
           (Thread/onSpinWait))
         1)}
      (fn []
        (.start thread)
        (try
          (t/is (= true (deref entered 5000 ::timeout)))
          (.interrupt thread)
          (deliver release true)
          (t/is (instance? InterruptedException (deref result 5000 ::timeout)))
          (t/is (= [@#'gc/sql:delete-full-batch] @batches))
          (t/is (= 1.0 (counter-value metrics :audit-consumer-discarded ["gc"])))
          (finally
            (deliver release true)
            (.join thread 5000)))))))

(t/deftest gc-waits-for-a-consumer-that-has-not-drained-yet
  ;; A consumer that has just started registers its cursor at (0, 0)
  ;; before its first pass. The GC treats that position as the oldest and
  ;; deletes nothing until the consumer drains the history and advances.
  (let [prof (th/create-profile* 65 {:is-active true})]
    (with-redefs [cf/flags #{:nexus :admin-console}]
      (with-mocks [http-mock          {:target 'app.http.client/req :return {:status 204}}
                   admin-console-mock {:target 'app.nitrate/call :return nil}]
        (insert-audit-row (:id prof) "create-project")
        (run-nexus {:uri archive-uri})
        ;; The admin console registered at (0, 0) but has not drained yet.
        (t/is (= 0 (run-gc)))
        (t/is (= 1 (count (th/db-exec! ["SELECT * FROM audit_log"]))))
        ;; Its first drain processes the history and advances, so the
        ;; next GC can delete.
        (run-admin-console)
        (t/is (:called? @admin-console-mock))
        (t/is (some? (cursor-of consumer/admin-console)))
        (t/is (= 1 (run-gc)))
        (t/is (= 0 (count (th/db-exec! ["SELECT * FROM audit_log"]))))))))

(t/deftest gc-min-cursor-orders-xid8-numerically
  ;; The oldest cursor is chosen by the xid8 value, not by its text form:
  ;; '1000' sorts before '999' as text, and the GC would take the consumer
  ;; that is ahead and delete rows it has not read.
  (let [[low high] (xid-pair-across-a-decimal-boundary)]
    (th/db-exec! ["UPDATE audit_log_consumer_cursor
                      SET xid = ?::xid8, seq = 7 WHERE consumer = ?::smallint"
                  (str low) consumer/nexus])
    (th/db-exec! ["UPDATE audit_log_consumer_cursor
                      SET xid = ?::xid8, seq = 3 WHERE consumer = ?::smallint"
                  (str high) consumer/admin-console])
    (let [cursor (@#'gc/get-oldest-full-cursor {::db/pool th/*pool*})]
      (t/is (= (str low) (:xid-text cursor)))
      (t/is (= 7 (:seq cursor))))))

(t/deftest gc-re-reads-the-cursor-between-batches
  ;; A consumer registered between two batches must be seen by the next
  ;; batch: `delete-batch` re-reads the position on every batch, so it does
  ;; not delete rows the new consumer has not read.
  (let [prof (th/create-profile* 66 {:is-active true})
        cfg  {::db/pool     (:app.db/pool th/*system*)
              ::mtx/metrics (:app.metrics/metrics th/*system*)}]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (dotimes [i 4]
          (insert-audit-row (:id prof) (str "event-" i)))
        (run-nexus {:uri archive-uri})
        ;; The admin console has not registered yet: its cursor is absent.
        (th/db-exec! ["DELETE FROM audit_log_consumer_cursor
                        WHERE consumer = ?::smallint"
                      consumer/admin-console])
        (with-bindings {#'gc/batch-size 1}
          (t/is (= 1 (@#'gc/delete-batch cfg
                                         @#'gc/get-oldest-full-cursor
                                         @#'gc/sql:delete-full-batch)))
          ;; A new consumer registers at (0, 0) between the batches.
          (consumer/ensure-cursor cfg consumer/admin-console)
          (t/is (= 0 (@#'gc/delete-batch cfg
                                         @#'gc/get-oldest-full-cursor
                                         @#'gc/sql:delete-full-batch)))
          (t/is (= 3 (count (th/db-exec! ["SELECT * FROM audit_log"])))))))))

(t/deftest gc-bounds-the-telemetry-shadow-batch
  ;; A delete must not expand past its limit while joining the selected ids
  ;; back to the table.
  (let [prof (th/create-profile* 67 {:is-active true})
        cfg  {::db/pool     (:app.db/pool th/*system*)
              ::mtx/metrics (:app.metrics/metrics th/*system*)}]
    (with-redefs [cf/flags #{:telemetry}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
        (dotimes [i 4]
          (insert-shadow-row (:id prof) (str "event-" i)))
        (run-telemetry {:uri telemetry-uri})
        (with-bindings {#'gc/batch-size 1}
          (t/is (= 1 (@#'gc/delete-batch cfg
                                         @#'gc/get-telemetry-cursor
                                         @#'gc/sql:delete-shadow-batch)))
          (t/is (= 3 (count (th/db-exec! ["SELECT * FROM audit_log"])))))))))

(t/deftest gc-does-not-delete-past-an-unread-cursor
  ;; Two enabled consumers across a decimal boundary: the GC deletes up to
  ;; the oldest one. Sorting by text would pick the consumer that is ahead
  ;; and remove a row it has not read.
  (let [[low high] (xid-pair-across-a-decimal-boundary)]
    (th/db-exec! ["UPDATE audit_log_consumer_cursor
                      SET xid = ?::xid8, seq = 10 WHERE consumer = ?::smallint"
                  (str low) consumer/nexus])
    (th/db-exec! ["UPDATE audit_log_consumer_cursor
                      SET xid = ?::xid8, seq = 10 WHERE consumer = ?::smallint"
                  (str high) consumer/admin-console])
    (insert-audit-row-at high 1)
    ;; The local flags name only nexus; the admin-console cursor still
    ;; holds the position, so the GC must not delete past it.
    (with-redefs [cf/flags #{:nexus}]
      (t/is (= 0 (run-gc)))
      (t/is (= 1 (count (th/db-exec! ["SELECT * FROM audit_log"])))))))

(t/deftest gc-deletes-nothing-with-no-cursor
  ;; The cursor table is the registry. With no cursor (the consumers have
  ;; not run yet) the GC cannot know a position and deletes nothing: a
  ;; drain here would remove events a consumer that is starting would miss.
  (th/db-exec! ["DELETE FROM audit_log_consumer_cursor"])
  (insert-audit-row uuid/zero "create-project")
  (insert-audit-row uuid/zero "create-file")
  (insert-audit-row uuid/zero "create-project" {} "telemetry:backend")
  (t/is (= 0 (run-gc)))
  (t/is (= 3 (count (th/db-exec! ["SELECT * FROM audit_log"])))))

(t/deftest consumer-frontier-uses-the-numeric-max
  ;; The frontier is the newest visible row, compared as xid8 and not as
  ;; its text form: '999' sorts above '1000' as text, so a text ORDER BY
  ;; stops the pass one row early and leaves the newest row invisible.
  (let [[low high] (xid-pair-across-a-decimal-boundary)]
    (with-redefs [cf/flags #{:nexus}]
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 204}}]
        (insert-audit-row-at low 1)
        (insert-audit-row-at high 1)
        (run-nexus {:uri archive-uri})
        (t/is (= 2 (count (sent-event-names http-mock))))
        (t/is (= (str high) (:xid (cursor-of consumer/nexus))))))))
