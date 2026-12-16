;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-product
  "Single-writer product screen. Run only in a dedicated isolated JVM."
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.migrations :as fmg]
   [app.common.files.validate :as val]
   [app.common.logic.shapes :as cls]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.metrics :as mtx]
   [app.rpc.commands.files-update :as save]
   [app.rpc.helpers :as rph]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [backend-tests.save-equivalence :as eq]
   [clojure.java.io :as io]
   [save-validation-experiment :as exp]
   [save-validation-report :as report])
  (:import
   io.prometheus.client.CollectorRegistry
   java.lang.management.GarbageCollectorMXBean
   java.lang.management.ManagementFactory
   java.lang.management.ThreadMXBean
   java.nio.ByteBuffer
   java.util.Random))

(def sizes [32 1024 16384])
(def order [:writer :control :control :writer])
(def ^:private seed 1201)
(def ^:private page-id (uuid/custom seed 0))
(def ^:private leaf-id (uuid/custom seed 2))

(defn parse-options
  [[first-input second-input out mode :as args]]
  (when-not (and (= 4 (count args)) (= "writer" mode) (= "-" first-input second-input)
                 (seq out) (not (.exists (io/file out))))
    (throw (ex-info "Expected writer mode, no inputs and a fresh output directory" {})))
  {:mode :writer :out out})

(defn get-flags
  [flags arm]
  (let [strict (conj (eq/strict-flags flags) :feature-fdata-pointer-map :feature-fdata-objects-map)]
    (case arm
      :control strict
      :writer (conj strict :file-page-encoding-v4))))

(defn make-page
  "Each block starts with a frame followed by up to 127 sibling leaves."
  [size]
  (let [random  (Random. seed)
        add     (fn [i]
                  (let [id     (uuid/custom seed i)
                        frame  (zero? (mod (dec i) 128))
                        parent (if frame uuid/zero (uuid/custom seed (- i (mod (dec i) 128))))
                        shape  (cts/setup-shape
                                {:id id :type (if frame :frame :rect)
                                 :name (str (if (zero? (mod i 4)) "Café λ " "Layer ") (.nextInt random 1000000))
                                 :x (.nextInt random 1024) :y (.nextInt random 1024)
                                 :width 10 :height 10 :opacity 1
                                 :frame-id parent :parent-id parent})]
                    {:type :add-obj :id id :obj shape :page-id page-id
                     :frame-id parent :parent-id parent}))
        changes (mapv add (range 1 size))
        data    (cpc/process-changes (ctf/make-file-data (uuid/custom seed) page-id) changes)]
    (get-in data [:pages-index page-id])))

(defn- create-base
  [profile page]
  (let [file (th/create-file* (uuid/next) {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)
                                           :page-id page-id})
        file (bfc/get-file th/*system* (:id file) :migrate? false)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fdata/with-tracked-pointers cfg
                    (bfc/update-file! cfg (assoc-in file [:data :pages-index page-id] page)))))
    (assoc (select-keys file [:id :revn :vern :features]) :profile-id (:id profile))))

(defn- inspect
  [{:keys [id revn features vern]} size opacity]
  (fdata/with-pointers th/*system*
    (let [file    (bfc/get-file th/*system* id :migrate? false)
          page    (get-in file [:data :pages-index page-id])
          objects (:objects page)]
      (when-not (and (= revn (:revn file)) (= vern (:vern file))
                     (= features (:features file)) (not (fmg/need-migration? file))
                     (every? features ["components/v2" "fdata/pointer-map" "fdata/objects-map"])
                     (pmap/pointer-map? page) (= id (:file-id (meta page)))
                     (omap/objects-map? objects) (= size (count objects))
                     (= opacity (:opacity (get objects leaf-id))))
        (throw (ex-info "Unexpected stored page, revision or feature context" {})))
      (let [fragment (pmap/get-id page)
            row      (th/db-get :file-data {:file-id id :type "fragment" :id fragment})
            header   (ByteBuffer/wrap (:data row))]
        (when-not (and (= "db" (:backend row)) (= 4 (.getShort header)))
          (throw (ex-info "Expected a local v4 page" {})))
        {:fragment fragment :raw-bytes (.getInt header) :page-bytes (alength ^bytes (:data row))}))))

(defn- get-total-bytes
  [id fragment revision]
  ;; Count encoded payloads, not PostgreSQL tuple, index or WAL overhead.
  (:bytes (th/db-exec-one!
           ["SELECT SUM(octet_length(data)) +
                    (SELECT octet_length(changes) FROM file_change WHERE file_id=? AND id=?) AS bytes
               FROM file_data WHERE file_id=? AND (type='main' OR id IN (?, ?))
             HAVING count(data)=3"
            id revision id fragment revision])))

(defn- get-metrics
  []
  (let [registry (mtx/get-registry (mtx/instance th/*system*))
        sample   (fn [metric step]
                   (or (if step
                         (.getSampleValue ^CollectorRegistry registry metric
                                          (into-array String ["step"]) (into-array String [step]))
                         (.getSampleValue ^CollectorRegistry registry metric))
                       0.0))
        timings  "penpot_rpc_update_file_validation_timing"
        encoding "penpot_rpc_update_file_page_encoding_v4_milliseconds"
        step     (fn [label suffix] (sample (str timings suffix) label))]
    {:writer-count (sample (str encoding "_count") nil)
     :page-ms (sample (str encoding "_sum") nil)
     :apply-count (step "process-changes" "_count")
     :apply-ms (step "process-changes" "_sum")
     :libraries-count (step "resolve-libs" "_count")
     :libraries-ms (step "resolve-libs" "_sum")
     :referential-count (step "validate-affected" "_count")
     :referential-ms (step "validate-affected" "_sum")
     :schema-count (step "validate-schema" "_count")
     :schema-ms (step "validate-schema" "_sum")}))

(def ^:private ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))
(def ^:private collectors (ManagementFactory/getGarbageCollectorMXBeans))

(defn- get-work
  []
  (let [total (fn [f]
                (let [values (mapv f collectors)]
                  (when (and (seq values) (every? nat-int? values)) (reduce + values))))]
    {:gc-count (total #(.getCollectionCount ^GarbageCollectorMXBean %))
     :gc-ms (total #(.getCollectionTime ^GarbageCollectorMXBean %))
     :cpu-ms (when (and (.isCurrentThreadCpuTimeSupported thread-bean) (.isThreadCpuTimeEnabled thread-bean))
               (let [ns (.getCurrentThreadCpuTime thread-bean)]
                 (when (nat-int? ns) (/ ns 1e6))))
     :allocated-bytes (when (and (instance? com.sun.management.ThreadMXBean thread-bean)
                                 (.isThreadAllocatedMemorySupported ^com.sun.management.ThreadMXBean thread-bean)
                                 (.isThreadAllocatedMemoryEnabled ^com.sun.management.ThreadMXBean thread-bean))
                        (let [n (.getCurrentThreadAllocatedBytes ^com.sun.management.ThreadMXBean thread-bean)]
                          (when (nat-int? n) n)))}))

(defn- measure
  "Time only the registered method. A passive timer surrounds persist-file!
  on this sequential screen, never the validators or either encoder."
  [method params]
  (let [times  (volatile! {})
        timers (#'exp/timed-functions (volatile! :other) times {#'save/persist-file! :persist-ms})]
    (exp/probe timers
               (fn []
                 (let [before (get-work)
                       start  (System/nanoTime)
                       result (method params)
                       ms     (#'exp/elapsed start)
                       delta  (merge-with #(when (and %1 %2) (- %1 %2)) (get-work) before)]
                   [result (merge delta @times {:rpc-ms ms})])))))

(defn- expected-route?
  [arm counts]
  (and (every? #(= 1.0 (some-> (get counts %) double))
               [:apply-count :libraries-count :referential-count :schema-count])
       (= (if (= arm :writer) 1.0 0.0) (some-> counts :writer-count double))))

(defn- invoke
  [req arm timed]
  (binding [cf/flags (get-flags cf/flags arm)]
    (let [[_ method]    (get-in th/*system* [:app.rpc/methods :update-file-v2])
          params        (#'th/prepare-rpc-params req)
          before        (get-metrics)
          [raw timings] (if timed (measure method params) [(method params) nil])
          delta         (merge-with - (get-metrics) before)
          result        (rph/unwrap raw)
          writer        (= arm :writer)]
      (exp/check-result {:result result} (:revn req))
      (when-not (expected-route? arm delta)
        (throw (ex-info "Unexpected validation or encoding route" {:arm arm})))
      [(get-in result [:written 0 :id])
       (if timed
         (merge timings (assoc delta :page-ms (when writer (:page-ms delta))))
         (select-keys delta [:writer-count]))])))

(defn- request
  [head changes]
  (exp/get-request head [(th/editor-commit changes (:revn head))]))

(defn- get-data
  [head validate-base]
  (fdata/with-pointers th/*system*
    (let [file (bfc/get-file th/*system* (:id head) :migrate? false)]
      (when validate-base
        (val/validate-file! file {})
        (val/validate-file-schema! file))
      (#'exp/comparable-data file page-id))))

(defn- observe
  [{:keys [profile size page changes base expected]} arm timed]
  (let [head              (create-base profile page)
        before            (inspect head size 1)
        original          (assoc base :id (:id head))
        _                 (when-not (= original (get-data head false))
                            (throw (ex-info "Different starting data" {})))
        forward           (request head (:redo-changes changes))
        [revision sample] (invoke forward arm timed)
        saved             (update head :revn inc)
        after             (inspect saved size 0.65)
        total             (get-total-bytes (:id head) (:fragment after) revision)
        reset             (request saved (:undo-changes changes))]
    (when-not (and (not= (:fragment before) (:fragment after))
                   (number? total) (> total (:page-bytes after)))
      (throw (ex-info "Expected a fresh page fragment and complete payloads" {})))
    (#'exp/check-persisted forward page-id (assoc expected :id (:id head)))
    (invoke reset :control false)
    (inspect (update saved :revn inc) size 1)
    (#'exp/check-persisted reset page-id original)
    (merge {:size size :arm arm :verified true :total-bytes total}
           (dissoc after :fragment) sample)))

(defn- finite?
  [v]
  (and (number? v) (Double/isFinite (double v)) (not (neg? v))))

(defn- valid-row?
  [{:keys [arm verified page-ms rpc-ms] :as row}]
  (and (true? verified)
       (every? #(and (finite? (get row %)) (pos? (get row %)))
               [:raw-bytes :page-bytes :total-bytes :persist-ms :rpc-ms])
       (every? #(finite? (get row %)) [:apply-ms :libraries-ms :referential-ms :schema-ms])
       (every? #(and (contains? row %) (or (nil? (get row %)) (finite? (get row %))))
               [:cpu-ms :allocated-bytes :gc-count :gc-ms])
       (< (:page-bytes row) (:total-bytes row))
       (<= (:persist-ms row) rpc-ms)
       (expected-route? arm row)
       (if (= arm :writer)
         (and (finite? page-ms) (pos? page-ms))
         (and (contains? row :page-ms) (nil? page-ms)))))

(defn rpc-gains
  [size rows]
  (when-not (and (= order (mapv :arm rows)) (= (range 4) (map :position rows))
                 (every? #(= size (:size %)) rows) (every? valid-row? rows)
                 (apply = (map :raw-bytes rows)))
    (throw (ex-info "Invalid or incomplete writer series" {:size size})))
  (let [[a b c d] (mapv :rpc-ms rows)]
    [(#'report/gain-pct [b a]) (#'report/gain-pct [c d])]))

(defn- get-style-edit
  [page]
  (let [changes (cls/generate-update-shapes (pcb/empty-changes nil page-id) [leaf-id]
                                            #(assoc % :opacity 0.65) (:objects page) {})
        redo    (:redo-changes changes)
        edit    (first redo)]
    (when-not (and (= 1 (count redo))
                   (= [:mod-obj page-id leaf-id] ((juxt :type :page-id :id) edit))
                   (= [[:set :opacity 0.65]] (mapv (juxt :type :attr :val) (:operations edit))))
      (throw (ex-info "Unexpected style edit" {})))
    changes))

(defn run-case
  "Verify both arms before timing. With no output, only verify."
  [profile size output]
  (let [page    (make-page size)
        changes (get-style-edit page)
        head    (create-base profile page)
        run     (partial observe {:profile profile :size size :page page :changes changes
                                  :base (get-data head true)
                                  :expected (#'exp/ordinary-result (request head (:redo-changes changes)) page-id)})
        checks  (mapv #(run % false) [:writer :control])]
    (when-not (apply = (map :raw-bytes checks))
      (throw (ex-info "Different raw page sizes" {:size size})))
    (if-not output
      checks
      (let [rows (mapv (fn [position arm]
                         (let [cell {:position position :arm arm :size size}]
                           (try
                             (let [row (merge cell (run arm true))]
                               (#'exp/write-row output row)
                               row)
                             (catch Exception cause
                               (#'exp/write-row output (assoc cell :verified false))
                               (throw cause)))))
                       (range) order)]
        {:size size :rpc-gains (rpc-gains size rows)}))))

(defn- get-jar-name
  [^Class cls]
  (-> cls .getProtectionDomain .getCodeSource .getLocation .toURI io/file .getName))

(defn- get-manifest
  []
  (let [sources ["save_validation_product.clj" "save_validation_experiment.clj"
                 "save_validation_report.clj" "backend_tests/helpers.clj" "backend_tests/save_equivalence.clj"
                 "app/rpc.clj" "app/rpc/commands/files_update.clj" "app/binfile/common.clj"
                 "app/features/fdata.clj" "app/features/save/page_writer.clj" "app/util/blob.clj"
                 "app/common/files/changes.cljc" "app/common/files/changes_builder.cljc"
                 "app/common/logic/shapes.cljc" "app/common/files/validate.cljc"
                 "app/common/types/objects_map.cljc" "app/common/fressian.clj"]]
    {:series :writer :seed seed :sizes sizes :order order
     :generator {:block 128 :unicode-every 4 :opacity [1 0.65]}
     :java (System/getProperty "java.runtime.version") :clojure (clojure-version)
     :processors (.availableProcessors (Runtime/getRuntime))
     :heap-limit (.maxMemory (Runtime/getRuntime))
     :gc (mapv #(.getName %) collectors)
     :fressian (get-jar-name org.fressian.FressianWriter)
     :zstd (get-jar-name com.github.luben.zstd.Zstd)
     :postgres (:server-version (th/db-exec-one! ["SHOW server_version"]))
     :topology :isolated-single-writer :storage (cf/get :file-data-backend)
     :blob (blob/get-encoding-version) :climit (some? (:app.rpc/climit th/*system*))
     :features (sort (cfeat/get-enabled-features cf/flags))
     :flags (into {} (map (fn [arm] [arm (sort (get-flags cf/flags arm))])) [:control :writer])
     :sources (into {} (map (fn [path] [path (#'exp/digest (io/resource path))])) sources)}))

(defn -main
  [& args]
  (let [{:keys [out]}    (parse-options args)
        resolve-features cfeat/get-enabled-features]
    (exp/check-isolation (System/getenv "PENPOT_TEST_TENANT") (System/getenv "PENPOT_TEST_TMP_DIR"))
    (when-not (.mkdir (io/file out))
      (throw (ex-info "Cannot create output directory" {})))
    (exp/with-system
      (fn []
        ;; Undo init-config's all-features stub for the entire sequential run.
        (with-redefs [cfeat/get-enabled-features resolve-features]
          (binding [cf/flags (get-flags cf/flags :control)]
            (let [manifest (get-manifest)]
              (spit (io/file out "manifest.edn") (pr-str manifest))
              (when-not (and (= 4 (:blob manifest)) (= "db" (:storage manifest)))
                (throw (ex-info "Expected local v4 storage" {})))
              (with-open [output (io/writer (io/file out "samples.edn"))]
                (let [profile (th/create-profile* (uuid/next))
                      results (mapv #(run-case profile % output) sizes)]
                  (spit (io/file out "results.edn") (pr-str results)))))))))))
