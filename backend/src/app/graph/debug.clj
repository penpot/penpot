;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.graph.debug
  "In-memory Ladybug sessions for the debug graph console."
  (:require
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.graph.ingest :as graph.ingest]
   [app.graph.ladybug :as ladybug]
   [app.graph.schema.nodes :as nodes]
   [app.graph.sync :as graph.sync]
   [app.msgbus :as mbus]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [promesa.exec.csp :as sp])
  (:import
   com.ladybugdb.Connection
   com.ladybugdb.Database
   org.apache.arrow.memory.BufferAllocator
   org.apache.arrow.memory.RootAllocator))

(set! *warn-on-reflection* true)

(def default-query
  "Default console query, written to be self-explanatory in the textarea.
  The `filter_*` columns carry node ids for the graph-view result filter;
  the results table hides them (see `hide-filter-columns` and the
  template's `renderQueryOutput`)."
  (str "MATCH (s)-[r]->(t)\n"
       "// WHERE some condition\n"
       "RETURN label(s) AS src, s.name,\n"
       "       label(r) AS rel,\n"
       "       t.name, label(t) AS tgt,\n"
       "\n"
       "// filter_* columns omitted from table; these needed for graph view\n"
       "s.id AS filter_src_id, t.id AS filter_tgt_id;"))

(defonce ^:private sessions
  (atom {}))

(defn- session-key
  [profile-id]
  (str profile-id))

(defn- get-active-session
  "A reader can have waited on the lock while the session was unloaded."
  [profile-id conn]
  (let [session (get @sessions (session-key profile-id))]
    (if (identical? conn (:conn session))
      session
      (ex/raise :type :not-found :code :graph-session-not-loaded))))

(defn- destroy-session!
  "Close a session's Ladybug resources.

  The Arrow allocator outlives the connection: Ladybug keeps the staged
  buffers until its tables are dropped, no later than connection close, so
  the allocator closes last — see `app.graph.arrow/with-allocator!`."
  [{:keys [conn db allocator sync-ch msgbus lock]}]
  (when sync-ch
    (sp/close! sync-ch)
    (when msgbus
      (mbus/purge! msgbus [sync-ch])))
  (locking lock
    (when conn
      (ex/ignoring (.close ^Connection conn)))
    (when db
      (ex/ignoring (.close ^Database db)))
    (when allocator
      (ex/ignoring (.close ^BufferAllocator allocator)))))

(defn- slim-ingest-meta
  "Keep the sync seed private and out of the console response."
  [meta]
  (update meta :projection #(select-keys % [:stats])))

(defn- format-cell
  [value]
  (cond
    (nil? value) "NULL"
    (string? value) value
    :else (str value)))

(defn- format-query-result
  [{:keys [columns rows truncated?]}]
  {:columns (mapv str columns)
   :rows    (mapv (fn [row]
                    (mapv format-cell row))
                  rows)
   :truncated? truncated?
   :row-count (count rows)})

(defn- stale
  [session revn reason]
  (assoc-in session [:meta :sync]
            {:stale true :error (name reason) :last-at (ct/now)
             :last-skipped [{:revn revn :reason reason}]}))

(defn- sync-message
  [{:keys [index conn] :as session}
   {:keys [type revn vern changes document-attrs]}]
  (cond
    (get-in session [:meta :sync :stale]) session
    (not (nat-int? revn)) (stale session revn :missing-revision)
    (<= revn (:revn index)) session
    (not= :file-change type) (stale session revn type)
    (not= vern (get-in index [:document :vern])) (stale session revn :different-epoch)
    (not= revn (inc (:revn index))) (stale session revn :revision-gap)
    :else
    (try
      (let [result (graph.sync/apply-changes! conn index changes revn document-attrs)]
        (-> session
            (assoc :index (:index result))
            (assoc-in [:meta :revn] revn)
            (assoc-in [:meta :sync] {:last-at (ct/now) :last-applied (:applied result)
                                     :last-skipped (:skipped result)})))
      (catch Throwable cause
        ;; Ladybug may already have executed part of the row. Only a
        ;; reload can establish a new base, even for a retry of this revn.
        (l/wrn :hint "graph sync failed" :file-id (str (:file-id session)) :cause cause)
        (stale session revn :incomplete-revision)))))

(defn- apply-file-change!
  [conn profile-id {:keys [file-id] :as message}]
  (let [k (session-key profile-id)]
    (when-let [lock (:lock (get @sessions k))]
      (locking lock
        (let [current (get @sessions k)]
          (when (and (identical? conn (:conn current))
                     (= file-id (:file-id current)))
            (let [next (sync-message current message)]
              ;; Replacement may have detached us while waiting for the
              ;; native operation. Never install results in its session.
              (swap! sessions #(if (identical? current (get % k)) (assoc % k next) %)))))))))

(defn- start-sync-loop!
  [{:keys [conn profile-id sync-ch]}]
  (when sync-ch
    (sp/go-loop []
      (when-let [message (sp/take! sync-ch)]
        (when (#{:file-change :file-invalidated :file-restored} (:type message))
          (apply-file-change! conn profile-id message))
        (recur)))))

(defn session-info
  "Return a public view of the current session for `profile-id`, if any."
  [profile-id]
  (when-let [{:keys [file-id meta loaded-at index]} (get @sessions (session-key profile-id))]
    {:file-id        file-id
     :name           (:name meta)
     :revn           (:revn meta)
     :graph-revn     (:revn index)
     :schema-version (:schema-version meta)
     :projection     (:projection meta)
     :sync           (:sync meta)
     :loaded-at      (ct/format-inst loaded-at :iso)}))

(defn sync-status
  "Return incremental sync status for the active session."
  [profile-id]
  (when-let [session (get @sessions (session-key profile-id))]
    (let [{:keys [file-id meta index loaded-at]} session]
      {:file-id    file-id
       :revn       (:revn meta)
       :graph-revn (:revn index)
       :sync       (:sync meta)
       :loaded-at  (ct/format-inst loaded-at :iso)})))

(defn unload-session!
  "Close and discard the in-memory graph for `profile-id`."
  [profile-id]
  (let [k          (session-key profile-id)
        [previous] (swap-vals! sessions dissoc k)]
    (when-let [session (get previous k)]
      (destroy-session! session))))

(defn load-session!
  "Ingest `file-id` into a new in-memory Ladybug database for `profile-id`.

  The session owns its Arrow allocator for its lifetime: the allocator stays
  open until the connection and database close, so it is created here, passed
  to ingest, and closed by `destroy-session!` — never inside ingest."
  [cfg profile-id file-id]
  (unload-session! profile-id)
  (let [^BufferAllocator allocator (RootAllocator.)
        ^Database db (Database.)
        ^Connection conn (Connection. db)
        msgbus     (::mbus/msgbus cfg)
        sync-ch    (when msgbus (sp/chan :buf (sp/dropping-buffer 64)))
        resources  {:db db :conn conn :allocator allocator :lock (Object.)
                    :sync-ch sync-ch :msgbus msgbus}]
    (try
      (.setQueryTimeout conn 0)
      (ladybug/ensure-extensions! conn)
      ;; Subscribe before reading the base. Changes already included in
      ;; that read are duplicates, not gaps.
      (when msgbus
        (let [ready (sp/chan :buf 1)]
          (mbus/subscribe-confirmed msgbus file-id sync-ch ready)
          (when-not (true? (sp/take! ready))
            (ex/raise :type :internal :code :graph-subscription-failed))))
      (let [meta       (graph.ingest/ingest-on-connection! cfg conn file-id
                                                           :db-path ":memory:"
                                                           :skip-stats? true
                                                           :skip-validation? true
                                                           :sync-index? true
                                                           :arrow-alloc allocator)
            index      (get-in meta [:projection :index])
            meta       (slim-ingest-meta meta)
            session    (assoc resources :file-id file-id :profile-id profile-id
                              :meta meta :index index :loaded-at (ct/now))
            k          (session-key profile-id)
            [previous] (swap-vals! sessions assoc k session)]
        (when-let [old (get previous k)]
          (destroy-session! old))
        (start-sync-loop! session)
        meta)
      (catch Throwable cause
        (swap! sessions #(if (identical? conn (:conn (get % (session-key profile-id))))
                           (dissoc % (session-key profile-id)) %))
        (destroy-session! resources)
        (throw cause)))))

(defn query-session!
  "Run a read-only `statement` against the in-memory graph for `profile-id`.

  The statement is bound against the live schema before it runs, so a query
  naming a table or a property that does not exist reports the binder's own
  message and executes nothing. The engine's read/write analysis then decides
  whether it may run at all: the console is an inspection surface, and a
  session graph is rebuilt from the file by Reload, so a mutation from here
  would produce a graph no rebuild reproduces."
  [profile-id statement]
  (when (str/blank? statement)
    (ex/raise :type :validation
              :code :missing-query
              :hint "cypher query is required"))
  (if-let [{:keys [conn lock]} (get @sessions (session-key profile-id))]
    (locking lock
      (get-active-session profile-id conn)
      (let [{:keys [ok? error read-only?]} (ladybug/validate-on-connection! conn statement)]
        (when-not ok?
          (ex/raise :type :validation
                    :code :graph-query-invalid
                    :hint error))
        (when-not read-only?
          (ex/raise :type :validation
                    :code :graph-query-not-read-only
                    :hint "the graph console runs read-only queries"))
        (-> (ladybug/query-on-connection! conn statement)
            format-query-result)))
    (ex/raise :type :not-found
              :code :graph-session-not-loaded
              :hint "load a file graph before running queries")))

(def ^:private export-max-rows
  "Row cap for graph-view export queries; far above expected per-file node
  and edge counts. `:truncated` in the export signals when it was hit."
  100000)

(defn- export-nodes
  [conn]
  (reduce
   (fn [acc {:keys [table]}]
     (let [stmt (str "MATCH (n:" (nodes/match-label table)
                     ") RETURN n.id AS id, n.name AS name;")
           {:keys [rows truncated?]}
           (ladybug/query-on-connection! conn stmt :max-rows export-max-rows)]
       (-> acc
           (update :nodes into
                   (map (fn [[id label]]
                          {:id (str id) :label (str label) :table table}))
                   rows)
           (update :truncated? #(or % truncated?)))))
   {:nodes [] :truncated? false}
   nodes/node-types))

(defn rel-tables
  "Every relationship table in the open database, with whether it carries a
  `position` property.

  Read from the catalog rather than listed here, so a newly ported transform's
  rel table appears in the graph view without the console being told about it."
  [conn]
  (for [[table] (:rows (ladybug/query-on-connection!
                        conn "CALL show_tables() WHERE type = 'REL' RETURN name;"
                        :max-rows 1000))
        :let [props (->> (ladybug/query-on-connection!
                          conn (str "CALL table_info('" table "') RETURN *;")
                          :max-rows 1000)
                         :rows
                         (into #{} (map (comp str second))))]]
    {:table table :position? (contains? props "position")}))

(defn- export-edges
  [conn]
  (reduce
   (fn [acc {:keys [table position?]}]
     (let [stmt (str "MATCH (a)-[r:`" table "`]->(b) "
                     "RETURN a.id AS source, b.id AS target, "
                     (if position? "r.position" "NULL") " AS position, "
                     "'" table "' AS rel;")
           {:keys [rows truncated?]}
           (ladybug/query-on-connection! conn stmt :max-rows export-max-rows)]
       (-> acc
           (update :edges into
                   (map (fn [[source target position rel]]
                          (cond-> {:source (str source)
                                   :target (str target)
                                   :rel    (str rel)}
                            (some? position) (assoc :position position))))
                   rows)
           (update :truncated? #(or % truncated?)))))
   {:edges [] :truncated? false}
   (rel-tables conn)))

(defn- bm-usage-bytes
  "Buffer-manager memory in use by this session's in-memory database
  (`CALL bm_info()` → [mem_limit mem_usage]); nil if the call fails."
  [conn]
  (ex/ignoring
   (-> (ladybug/query-on-connection! conn "CALL bm_info() RETURN *;" :max-rows 1)
       :rows first second)))

(defn export-graph-data!
  "Export the node/edge inventory of the in-memory graph for `profile-id`
  as plain data for the debug graph view. Returns nil when no session is
  loaded. Queries the Ladybug database (not the sync index) so the view
  reflects actual DB state, including drift."
  [profile-id]
  (when-let [{:keys [conn lock file-id]} (get @sessions (session-key profile-id))]
    (locking lock
      (let [index (:index (get-active-session profile-id conn))
            {:keys [nodes] nodes-truncated? :truncated?} (export-nodes conn)
            {:keys [edges] edges-truncated? :truncated?} (export-edges conn)]
        {:file-id   (str file-id)
         :revn      (:revn index)
         :truncated (boolean (or nodes-truncated? edges-truncated?))
         :bm-bytes  (bm-usage-bytes conn)
         :nodes     nodes
         :edges     edges}))))

(defn- delete-tree!
  [^java.io.File file]
  (when (.exists file)
    (doseq [f (reverse (file-seq file))]
      (.delete ^java.io.File f))))

(defn export-session-database!
  "Materialize the in-memory session graph of `profile-id` as a `.lbug` file.

  The console's graph is in-memory and live-synced, so it can differ from a
  fresh projection of the same file — which is exactly when someone wants to
  take it away and query it elsewhere. There is no \"save this database\"
  primitive, so the transfer goes through Ladybug's `EXPORT DATABASE` (Parquet
  per table) into a fresh on-disk database via `IMPORT DATABASE`.

  Note the round trip drops table comments. Nothing in the graph is addressed
  by a table comment: every table is resolved by name, so the loss costs
  nothing.

  Returns the path of the written database, or nil when no session is loaded.
  The caller owns the file and must delete it once streamed."
  [profile-id]
  (when-let [{:keys [conn lock file-id]} (get @sessions (session-key profile-id))]
    (let [stamp       (System/nanoTime)
          staging     (io/file (System/getProperty "java.io.tmpdir")
                               (str "penpot-graph-session-" file-id "-" stamp))
          db-path     (str (io/file (System/getProperty "java.io.tmpdir")
                                    (str file-id "-session-" stamp ".lbug")))]
      (try
        (locking lock
          (get-active-session profile-id conn)
          (ladybug/exec-on-connection!
           conn [(str "EXPORT DATABASE '" (.getAbsolutePath staging)
                      "' (format='parquet');")]))
        (ladybug/with-connection! db-path
          (fn [target]
            (ladybug/exec-on-connection!
             target [(str "IMPORT DATABASE '" (.getAbsolutePath staging) "';")
                     "CHECKPOINT;"])))
        db-path
        (finally
          (delete-tree! staging))))))

(defn- hide-filter-columns
  "Drop `filter_*` columns from a query result before HTML table render;
  they exist to feed node ids to the graph-view filter, not for reading.
  The JSON response path keeps the full result."
  [{:keys [columns rows] :as result}]
  (let [idxs (vec (keep-indexed
                   (fn [i c] (when-not (str/starts-with? (str c) "filter_") i))
                   columns))]
    (if (or (empty? idxs) (= (count idxs) (count columns)))
      result
      (assoc result
             :columns (mapv (vec columns) idxs)
             :rows    (mapv (fn [row] (mapv (vec row) idxs)) rows)))))

(defn console-context
  "Build template data for the graph debug console page."
  [profile-id & {:keys [query query-result error message]}]
  {:session       (session-info profile-id)
   :query         (or query default-query)
   :query-result  (some-> query-result hide-filter-columns)
   :error         error
   :message       message
   :default-query default-query})
