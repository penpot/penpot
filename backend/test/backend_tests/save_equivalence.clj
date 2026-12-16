;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-equivalence
  "Observe one real update-file-v2 request on a freshly read file.
  The probes are process-wide: use them only in sequential tests."
  (:require
   [app.binfile.common :as bfc]
   [app.common.files.repair :as repair]
   [app.common.files.validate :as validate]
   [app.common.schema :as sm]
   [app.common.types.objects-map :as omap]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.loggers.audit :as audit]
   [app.msgbus :as mbus]
   [app.rpc.commands.files-update :as fu]
   [app.rpc.helpers :as rph]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.core.protocols :as cp]
   [clojure.test :as t]
   [clojure.walk :as walk])
  (:import
   java.io.IOException))

(defn strict-flags
  [flags]
  (-> flags
      (conj :file-validation :file-schema-validation)
      (disj :soft-file-validation :soft-file-schema-validation :auto-file-snapshot
            :file-catch-up :redis-cache :file-page-encoding-v4 :incremental-file-validation)))

(defn differences
  "Report differing observations without printing files or diagnostics."
  [control candidate]
  (into #{} (filter #(not= (find control %) (find candidate %)))
        (concat (keys control) (keys candidate))))

(defn comparable
  "Token types use identity equality. Keep the type as well as all fields."
  [value]
  (walk/prewalk (fn [v]
                  (if (or (ctob/tokens-lib? v) (ctos/tokens-status? v))
                    [(type v) (cp/datafy v)]
                    v))
                value))

(defn- get-pointers
  [data]
  (into {}
        (for [[section entries] (fdata/original-pointers data)
              [k pointer] entries]
          [[section k] {:id (pmap/get-id pointer) :file-id (:file-id (meta pointer))}])))

(defn- get-history
  [file-id rows]
  (let [changes  (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false})
        payloads (filter #(contains? #{"revision" "snapshot"} (:type %)) rows)
        by-key   (into {} (map (juxt (juxt :file-id :id :type) identity)) payloads)
        key-of   (fn [{:keys [file-id id kind]}]
                   [file-id id (condp = kind
                                 fchanges/revision-kind "revision"
                                 fchanges/snapshot-kind "snapshot")])]
    (t/is (= (frequencies (map key-of changes))
             (frequencies (map (juxt :file-id :id :type) payloads))))
    (mapv (fn [row]
            (let [{:keys [data type created-at deleted-at]} (by-key (key-of row))
                  payload (blob/decode data)
                  change  (assoc (select-keys row [:id :file-id :revn :kind :version :profile-id
                                                   :session-id :label :created-by :created-at :deleted-at])
                                 :type type)]
              (t/is (= [created-at deleted-at] [(:created-at row) (:deleted-at row)]))
              (if (= "revision" type)
                (let [redo (blob/decode (:changes row))]
                  (t/is (nil? deleted-at))
                  (t/is (= redo (into [] (mapcat :redo-changes) (:commits payload))))
                  (assoc change :changes redo :payload payload))
                (assoc change
                       :features (db/decode-pgarray (:features row) #{})
                       :migrations (db/decode-pgarray (:migrations row))
                       :pointers (get-pointers payload)
                       :payload (:data (fdata/realize th/*system* {:data payload}))))))
          (sort-by (juxt :revn #(= fchanges/snapshot-kind (:kind %))) changes))))

(defn- get-state
  [file-id]
  (let [file      (bfc/get-file th/*system* file-id :migrate? false)
        opts      {::db/remove-deleted false}
        rows      (th/db-query :file-data {:file-id file-id} opts)
        media     (th/db-query :file-media-object {:file-id file-id} opts)
        fragments (for [{:keys [id data type] :as row} rows :when (= type "fragment")]
                    (let [entry (blob/decode data)]
                      [id (assoc (select-keys row [:file-id :deleted-at :backend])
                                 :objects-map (omap/objects-map? (:objects entry))
                                 :value (fdata/realize-entry entry))]))]
    (comparable
     {:stored (select-keys (fdata/realize th/*system* file)
                           [:id :revn :vern :version :features :modified-at :data])
      :pointers (get-pointers (:data file))
      :fragments (into {} fragments)
      :history (get-history file-id rows)
      :media (mapv #(dissoc % :created-at :modified-at :updated-at) (sort-by :media-id media))})))

(defn- normalize
  "Name pointers by their first position, so replacing a retained pointer
  with a fresh one remains visible. Count unreferenced fragments by value."
  [before {:keys [stored history media pointers fragments] :as result}]
  (let [layouts (concat [[:before (:pointers before)]]
                        (map (juxt :revn :pointers) history)
                        [[:after pointers]])
        aliases (into {}
                      (for [[role layout] (reverse layouts)
                            [position pointer] layout]
                        [(:id pointer) [::fragment role position]]))
        extra   (remove (comp aliases key) fragments)
        aliases (into (assoc aliases (:id stored) ::file)
                      (concat
                       (for [{:keys [id type revn]} history] [id [type revn]])
                       (for [{:keys [payload revn]} history
                             {:keys [tags id]} (:commits payload)
                             :when (#{[:derived/repair] [:derived/media-relink]} tags)]
                         [id [::system revn tags]])
                       (map-indexed (fn [i row] [(:id row) [::media i]]) media)))]
    (walk/postwalk-replace
     aliases
     (assoc result
            :base (select-keys before [:stored :pointers])
            :fragments (apply dissoc fragments (map key extra))
            :unreferenced (frequencies (map val extra))))))

(defn- failure
  [cause]
  ;; Malli explanation trees include executable schemas. Keep the findings,
  ;; in order and with duplicates, without traversing those schemas.
  (let [data (ex-data cause)]
    (assoc (dissoc data ::sm/explain)
           :class (class cause) :message (ex-message cause)
           :schema-errors (mapv #(select-keys % [:path :in :type :value])
                                (get-in data [::sm/explain :errors])))))

(defn- trace-validation
  [trace stage f]
  (fn [& args]
    (vswap! trace update :checks conj stage)
    (try
      (apply f args)
      (catch Throwable cause
        (vswap! trace update :failures conj (assoc (failure cause) :stage stage))
        (throw cause)))))

(defn- observe-request
  [{:keys [id] :as params} {:keys [snapshot rollback fail-audit incremental]}]
  (let [trace   (volatile! {:checks [] :failures [] :repairs [] :notifications [] :events []})
        wrap    (partial trace-validation trace)
        check   @#'fu/validate-file
        repair  @#'repair/repair-file*
        publish mbus/pub!
        probes  {#'fu/validate-file (fn [cfg file libs changes skip-validate]
                                      (t/is (not skip-validate))
                                      (t/is (every? cf/flags [:file-validation :file-schema-validation]))
                                      (t/is (not-any? cf/flags [:soft-file-validation :soft-file-schema-validation]))
                                      (t/is (contains? (:features file) "components/v2"))
                                      (check cfg file libs changes skip-validate))
                 #'validate/validate-file-affected! (wrap :referential validate/validate-file-affected!)
                 #'validate/validate-file-schema-affected! (wrap :schema validate/validate-file-schema-affected!)
                 #'validate/validate-file-schema! (wrap :full-schema validate/validate-file-schema!)
                 #'repair/repair-file* (fn [file libs errors]
                                         (vswap! trace update :repairs conj errors)
                                         (repair file libs errors))
                 #'mbus/pub! (fn [bus & {:keys [message] :as args}]
                               (when (= id (:file-id message))
                                 (vswap! trace update :notifications conj args)
                                 (vswap! trace update :events conj (:type message)))
                               (apply publish bus (mapcat identity args)))
                 #'audit/submit (fn [_ event]
                                  (when (= id (get-in event [:props :id]))
                                    (vswap! trace update :events conj :audit)
                                    (vswap! trace assoc :submitted (select-keys event [:name :profile-id :props]))
                                    (when fail-audit
                                      (throw (IOException. "After commit")))))}
        probes  (cond-> probes
                  ;; This runs after db/after-commit has registered the notification.
                  rollback (assoc #'fu/get-update-file-v2-result
                                  (fn [& _] (throw (IOException. "Before commit")))))]
    (binding [cf/flags (cond-> (strict-flags cf/flags)
                         incremental (conj :incremental-file-validation)
                         snapshot (conj :auto-file-snapshot))]
      (with-redefs-fn
        probes
        (fn []
          (try
            (let [raw (th/command-raw! params)]
              (assoc @trace
                     :response (rph/unwrap raw)
                     :audit (select-keys (meta raw) [::audit/name ::audit/replace-props])))
            (catch Exception cause
              (assoc @trace :error (failure (th/handle-error cause))))))))))

(defn observe-save
  [{:keys [id] :as params} opts]
  (let [before (get-state id)
        rpc    (observe-request params opts)
        after  (get-state id)]
    (t/is (seq (:pointers before)))
    (t/is (every? #(= id (:file-id %)) (vals (:pointers after))))
    (t/is (= (:history before) (filterv (comp (set (map :id (:history before))) :id) (:history after))))
    (t/is (= (:fragments before) (select-keys (:fragments after) (keys (:fragments before)))))
    (when (= (get-in before [:stored :revn]) (get-in after [:stored :revn]))
      (t/is (= before after)))
    (normalize before (merge after (comparable rpc)))))
