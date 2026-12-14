;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-experiment
  "Single-writer comparisons for update-file-v2. Run only under scripts/run-isolated."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.data :as data]
   [app.common.features :as cfeat]
   [app.common.files.changes :as cpc]
   [app.common.files.helpers :as cfh]
   [app.common.files.validate :as val]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.rpc.commands.files-update :as save]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :as t]
   [save-validation-b :as b]
   [save-validation-d :as d]
   [save-validation-delta :as delta]
   [save-validation-equivalence :as eq]
   [save-validation-incremental :as incv]
   [save-validation-report :as report])
  (:import
   java.io.OutputStream
   java.lang.management.ManagementFactory
   java.nio.file.Files
   java.security.DigestInputStream
   java.security.MessageDigest
   java.util.HexFormat))

(def ^:private fixture-sha
  "492a1a847cad85ab068c73a1d81c456625c24d227aa6a2811db9656c73f41927")

(def ^:private margins
  ;; Full-precision A/A margins, frozen before the first comparison.
  {:s1 1.4957062382555089 :s2 2.060630457510185 :s3 2.2763042196784444
   :s4-one 1.3460433158994578 :s4-four 1.3449198663143906 :s5 2.805912225915805})

(defn- digest
  [source]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (with-open [stream (DigestInputStream. (io/input-stream source) md)]
      (.transferTo stream (OutputStream/nullOutputStream)))
    (.formatHex (HexFormat/of) (.digest md))))

(defn check-isolation
  [tenant tmp]
  (when-not (and (re-matches #"test-[0-9a-f]{32}" (or tenant ""))
                 (re-matches #"/tmp/penpot/isolated-.+" (or tmp "")))
    (throw (ex-info "Use scripts/run-isolated" {}))))

(defn with-system
  [run]
  (check-isolation (System/getenv "PENPOT_TEST_TENANT") (System/getenv "PENPOT_TEST_TMP_DIR"))
  (th/state-init
   (fn []
     (binding [cf/flags (-> cf/flags
                            (conj :file-validation :file-schema-validation)
                            (disj :soft-file-validation :soft-file-schema-validation
                                  :auto-file-snapshot :file-catch-up :redis-cache))]
       (run)))))

(defn parse-options
  [[path candidate previous phase seed out :as args]]
  (when-not (and (= 6 (count args))
                 (contains? #{["aa" "original"] ["b" "original"] ["d" "b"]
                              ["incremental-aa" "original"] ["incremental" "b"]
                              ["screen" "original"]} [candidate previous])
                 (#{"verify" "diagnose" "measure"} phase)
                 (re-matches #"120[1-6]" seed)
                 (not (.exists (io/file out))))
    (throw (ex-info "Invalid fixture, comparison, phase, seed or output directory" {})))
  (cond-> {:path path :phase (keyword phase) :seed (parse-long seed) :out out
           :candidate (keyword candidate) :previous (keyword previous)}
    (report/incremental? (keyword candidate)) (assoc :variant-id :incremental-v3)
    (= candidate "d") (assoc :margins margins :variant-id :leaf-rename)
    (= candidate "b") (assoc :margins margins :variant-id :propagated)))

(defn- import-file
  [profile path]
  (let [result (v3/import-files!
                (assoc th/*system*
                       ::bfc/project-id (:default-project-id profile)
                       ::bfc/profile-id (:id profile)
                       ::bfc/team-id (:default-team-id profile)
                       ::bfc/input (io/file path)))
        ids    (:file-ids result)]
    (when-not (and (= 1 (count ids))
                   (empty? (th/db-query :file-library-rel {:file-id (first ids)})))
      (throw (ex-info "Expected one file without linked libraries" {})))
    (first ids)))

(defn- page-targets
  [page expected-refs expected-rects]
  (let [objects  (:objects page)
        ids      (cfh/get-children-ids-with-self objects uuid/zero)
        shapes   (mapv #(get objects %) ids)
        rects    (filterv #(= :rect (:type %)) shapes)
        leaves   (take 4 (filter #(d/ordinary-leaf? objects %) rects))
        copies   (filter #(and (:shape-ref %) (empty? (:shapes %))) rects)
        refs     (count (filter :shape-ref shapes))
        position (zipmap ids (range))
        target   (fn [selection]
                   (let [ids  (mapv :id selection)
                         path (mapv position ids)]
                     {:page-id (:id page) :ids ids
                      :signature (digest (.getBytes (pr-str [(count objects) refs path]) "UTF-8"))}))]
    (when-not (and (= (count ids) (count position) (count objects))
                   (= expected-refs refs)
                   (= expected-rects (count rects))
                   (= 4 (count leaves)) (seq copies))
      (throw (ex-info "Unexpected page population"
                      {:shapes (count objects) :visited (count ids) :refs refs
                       :rectangles (count rects) :leaves (count leaves) :copies (count copies)})))
    {:single (target (take 1 leaves))
     :batch (target leaves)
     :all (target rects)
     :copy (target (take 1 copies))}))

(defn- targets
  [file-id]
  (fdata/with-pointers th/*system*
    (let [file   (bfc/get-file th/*system* file-id)
          pages  (vals (get-in file [:data :pages-index]))
          large  (group-by #(count (:objects %)) pages)
          dense  (page-targets (first (get large 22879)) 21557 636)
          sparse (page-targets (first (get large 15955)) 882 32)]
      (when-not (and (= 69 (count pages)) (= 1 (count (get large 22879)) (count (get large 15955))))
        (throw (ex-info "Unexpected page selection" {})))
      {:head (select-keys file [:id :revn :vern])
       :cases {:s1 (:single dense) :s2 (:single sparse) :s3 (:all dense)
               :s4-one (:batch dense) :s4-four (:batch dense) :s5 (:copy dense)}})))

(defn schedule
  [seed phase rounds candidate]
  (let [cases (report/cases candidate)
        n     (count cases)]
    (for [round    (range rounds)
          scenario (take n (drop (mod (+ seed round) n) (cycle cases)))
          [position variant] (map-indexed vector (report/arm-order candidate seed round))]
      {:scenario scenario :variant variant :position position :phase phase :round round})))

(defn- move?
  [scenario]
  (contains? #{:s1-move :s2-move} scenario))

(defn- opacity?
  [scenario]
  (contains? #{:s1-opacity :s2-opacity} scenario))

(defn commits
  [{:keys [ids page-id]} scenario value revn]
  (let [attr    (if (opacity? scenario) :opacity :name)
        changes (if (move? scenario)
                  [{:type :mov-objects :page-id page-id :parent-id value :shapes ids}]
                  (mapv (fn [id]
                          {:type :mod-obj :page-id page-id :id id
                           :operations [{:type :set :attr attr :val value}]})
                        ids))]
    (mapv #(th/editor-commit % revn)
          (if (= scenario :s4-four) (partition 1 changes) [changes]))))

(defn check-result
  [{:keys [result error]} revn]
  (when-not (and (nil? error) (= revn (:revn result))
                 (= (inc revn) (:saved-revn result))
                 (= [:edit] (mapv :kind (:written result)))
                 (:edit-matches-request result)
                 (not-any? result [:repair :rejected :media-relinked]))
    (throw (ex-info "Expected one ordinary accepted revision" {:revn revn} error))))

(defn- elapsed
  [start]
  (/ (- (System/nanoTime) start) 1e6))

(defn probe
  [bindings f]
  (with-redefs-fn bindings f))

(defn- timed-functions
  [stage stats labels]
  (into {}
        (map (fn [[v label]]
               (let [original @v]
                 [v (fn [& args]
                      (let [parent @stage
                            start  (System/nanoTime)]
                        (vreset! stage label)
                        (try
                          (apply original args)
                          (finally
                            (vswap! stats update label (fnil + 0.0) (elapsed start))
                            (vreset! stage parent)))))])))
        labels))

(defn- timers
  [stage stats]
  (timed-functions
   stage stats
   {#'save/decode-objects :preload
    #'save/apply-redo-changes :apply
    #'val/validate-file-affected! :referential
    #'val/validate-file-schema-affected! :schema
    #'d/prove :proof
    #'d/get-evidence :evidence
    #'d/check-leaf :schema
    #'save/persist-file! :persist
    #'save/repair-before-edit :repair
    #'save/apply-commits :retry}))

(defn- diagnostic-hooks
  [stage work page-pointer hooks ^MessageDigest trace]
  (let [decode    transit/decode-str
        pointer   fdata/load-pointer
        original  ctn/get-parent-heads
        heads     (get hooks #'ctn/get-parent-heads original)
        lookup    ctf/find-ref-shape
        library   ctf/find-component-file
        reference ctf/get-ref-shape
        record    (fn [event] (.update trace (.getBytes (pr-str event) "UTF-8")))
        parents   cfh/get-parent-ids
        walking   (volatile! false)
        child     cfh/get-child
        index     @#'val/build-children-sets
        increment (fn [key n] (vswap! work update key (fnil + 0) n))]
    {#'transit/decode-str
     (fn [data & [opts]]
       (let [v (decode data opts)]
         (when (cts/shape? v)
           (vswap! work update-in [:decodes @stage] (fnil inc 0)))
         v))
     #'fdata/load-pointer
     (fn [cfg owner id]
       (let [start (System/nanoTime)
             data  (pointer cfg owner id)]
         (increment :load-ms (elapsed start))
         (increment :loads 1)
         (increment (if (= page-pointer [owner id]) :edited-loads :other-loads) 1)
         (vswap! work update :pointers conj [owner id])
         data))
     #'ctn/get-parent-heads
     (fn [objects shape]
       (vreset! walking true)
       (let [result (try
                      (heads objects shape)
                      (finally (vreset! walking false)))]
         ;; Exclude the control walk from both work counters and measurement.
         (when-not (= result (original objects shape))
           (throw (ex-info "Different component head path" {})))
         (record [:heads (:id shape) (mapv :id result)])
         result))
     #'ctf/find-component-file
     (fn [file libraries id]
       (let [result (library file libraries id)]
         (record [:library id (:id result)])
         result))
     #'ctf/get-ref-shape
     (fn [data component shape & opts]
       (let [result (apply reference data component shape opts)]
         (increment :ref-attempts 1)
         (record [:attempt (:id data) (:id component) (:id shape) (:id result)])
         result))
     #'ctf/find-ref-shape
     (fn [file page libraries shape & opts]
       (let [result (apply lookup file page libraries shape opts)]
         (increment :resolutions 1)
         (record [:target (:id page) (:id shape) (:shape-ref shape) (:id result)])
         result))
     #'cfh/get-parent-ids
     (fn [objects id]
       (let [ids (parents objects id)]
         (when @walking
           (increment :parent-walks 1)
           (increment :parent-visits (inc (count ids))))
         ids))
     #'cfh/get-child
     (fn [objects id target]
       (increment :child-visits 1)
       (child objects id target))
     #'val/build-children-sets
     (fn [objects]
       (let [sets (index objects)]
         (increment :sets (count sets))
         (increment :entries (reduce + (map count (vals sets))))
         sets))}))

(defn- resources
  []
  (let [thread (ManagementFactory/getThreadMXBean)
        gc     (ManagementFactory/getGarbageCollectorMXBeans)]
    (cond-> {:gc-count (reduce + (map #(.getCollectionCount %) gc))
             :gc-ms (reduce + (map #(.getCollectionTime %) gc))}
      (.isThreadCpuTimeEnabled thread)
      (assoc :cpu-ms (/ (.getCurrentThreadCpuTime thread) 1e6))
      (and (instance? com.sun.management.ThreadMXBean thread)
           (.isThreadAllocatedMemoryEnabled ^com.sun.management.ThreadMXBean thread))
      (assoc :allocated-bytes (.getCurrentThreadAllocatedBytes ^com.sun.management.ThreadMXBean thread)))))

(defn- heap-used
  []
  (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean))))

(defn get-request
  [{:keys [id revn vern profile-id]} commits]
  {::th/type :update-file-v2 :app.rpc/profile-id profile-id
   :id id :session-id (uuid/next) :revn revn :vern vern
   :features cfeat/supported-features :commits commits})

(defn- request
  [head target scenario value]
  (get-request head (commits target scenario value (:revn head))))

(defn- forward-validation
  [phase work]
  (let [original val/validate-file-affected]
    (if (= phase :diagnose)
      (fn [file libs changes]
        (vswap! work assoc :pass-through true)
        (original file libs changes))
      (fn [file libs changes]
        (original file libs changes)))))

(defn- heads?
  [variant]
  (or (#{:b :b-incremental-ref :b-incremental-both} variant)
      (some #(= variant (second %)) report/modes)))

(def ^:private incremental-modes
  {:incremental-ref :ref :incremental-both :both
   :b-incremental-ref :ref :b-incremental-both :both})

(defn run-tests
  [namespaces]
  (doseq [n namespaces]
    (require n)
    (when-not (some (comp :test meta) (vals (ns-publics n)))
      (throw (ex-info "Empty test namespace" {:ns n}))))
  (let [variants (into {:original {} :aa {#'val/validate-file-affected (forward-validation :verify nil)}
                        :b (b/hooks nil)}
                       (for [variant (concat (mapcat identity report/modes) (keys incremental-modes))
                             :let [base (if (heads? variant) (b/hooks nil) {})]]
                         [variant (if-let [mode (incremental-modes variant)]
                                    (incv/hooks base nil (volatile! nil) (volatile! nil) mode)
                                    (d/hooks base variant nil (volatile! nil) (volatile! nil) false))]))
        bindings {(requiring-resolve 'save-validation-equivalence/*variants*) variants}
        summary  (with-bindings bindings (apply t/run-tests namespaces))]
    (when-not (and (pos? (:test summary)) (t/successful? summary))
      (throw (ex-info "Experiment checks failed" summary)))))

(defn- incremental-hooks
  [hooks stage stats mode proof issued path]
  ;; incv/hooks captures decide in a partial at construction time, before
  ;; the RPC installs the other timers. Time the actual call, not setup.
  (let [labels {#'delta/detect :detector
                #'incv/move-effect? :relations
                #'incv/ordinary-page? :acquisition
                #'incv/valid-local-schema? :schema}
        hooks  (merge hooks (timed-functions stage stats labels))]
    (with-redefs-fn (timed-functions stage stats {#'incv/decide :selector})
      #(incv/hooks hooks proof issued path mode))))

(defn- incremental-diagnostics
  [hooks work]
  (let [detect (get hooks #'delta/detect)
        schema (get hooks #'incv/valid-local-schema?)
        child  @#'incv/get-child-id]
    {#'delta/detect
     (fn [& args]
       (let [{:keys [modified added removed] :as result} (apply detect args)]
         (vswap! work merge (select-keys result [:mode :reason :inspected :candidates])
                 {:modified (count modified) :added (count added) :removed (count removed)
                  :attrs (frequencies (mapcat identity (vals modified)))})
         result))
     #'incv/valid-local-schema?
     (fn [objects ids]
       (vswap! work assoc :checked (count ids))
       (schema objects ids))
     #'incv/get-child-id
     (fn [ids i]
       (vswap! work update :child-ids (fnil inc 0))
       (child ids i))}))

(def ^:private incremental-stages
  {:referential 0.0 :evidence 0.0 :acquisition 0.0 :selector 0.0 :relations 0.0
   :detector 0.0 :preload 0.0 :repair 0.0})

(defn- timed-save
  [params {:keys [variant phase scenario candidate]} pointer proof]
  (let [variant (if (= candidate :incremental-aa) :original variant)
        mode    (incremental-modes variant)
        stage   (volatile! :other)
        stats   (volatile! {})
        issued  (volatile! nil)
        path    (volatile! nil)
        expect  (report/expected-path candidate variant scenario)
        hit     (and (or mode (not= phase :verify)) (#{:both :ref} expect))
        trace   (when (= phase :diagnose) (MessageDigest/getInstance "SHA-256"))
        work    (volatile! {:pointers #{} :parent-walks 0 :parent-visits 0 :propagated 0 :fallbacks {}})
        hooks   (cond-> (timers stage stats)
                  (heads? variant) (merge (b/hooks (when trace work)))
                  mode (incremental-hooks stage stats mode proof issued path)
                  (and expect (not mode)) (d/hooks variant proof issued path (= phase :verify))
                  (= variant :aa) (assoc #'val/validate-file-affected (forward-validation phase work)))
        hooks   (cond-> hooks
                  trace (merge (diagnostic-hooks stage work pointer hooks trace))
                  (and trace mode) (merge (incremental-diagnostics hooks work)))
        heap    (heap-used)
        before  (resources)
        rpc-ms  (probe hooks
                       (fn []
                         (let [start (System/nanoTime)
                               reply (th/command! params)
                               ms    (elapsed start)]
                           (check-result reply (:revn params))
                           ms)))
        delta   (merge-with - (resources) before)]
    (when-not (and (= expect @path)
                   (= (boolean (#{:new :stale :ref :both} expect)) (some? @issued))
                   (or (nil? @issued)
                       (and (= (inc (:revn params)) (:revn @issued))
                            (not= (second pointer) (:fragment @issued)))))
      (throw (ex-info "Unexpected evidence path" {:expected expect :actual @path :issued (some? @issued)})))
    (when (and trace hit
               (or (:sets @work) (:resolutions @work) (:child-visits @work)
                   (not (pos? (:loads @work 0))) (not (seq (:decodes @work)))))
      (throw (ex-info "Unexpected selective work" (dissoc @work :pointers))))
    (when (and trace (not hit) (move? scenario)
               (not (and (:sets @work) (pos? (get-in @work [:decodes :referential] 0))
                         (nil? (:resolutions @work)))))
      (throw (ex-info "Missing ordinary synthetic traversal" {})))
    (when (and trace (not hit) (not (move? scenario))
               (not (and (= (= :aa variant) (boolean (:pass-through @work)))
                         (= (boolean (heads? variant)) (pos? (:propagated @work)))
                         (or (heads? variant) (pos? (:parent-visits @work)))
                         (every? @work [:loads :resolutions :ref-attempts :child-visits :sets])
                         (pos? (get-in @work [:decodes (if (= 4 (count (:commits params))) :preload :referential)] 0)))))
      (throw (ex-info "Inactive diagnostic hooks" (dissoc @work :pointers))))
    (when-not (and (every? @stats [:apply :schema :persist])
                   (= (not hit) (contains? @stats :referential))
                   (= (boolean (and expect (not= :batch expect)))
                      (contains? @stats (if mode :selector :proof)))
                   (or (not (and mode hit)) (contains? @stats :detector))
                   (= (boolean (and hit (move? scenario))) (contains? @stats :relations))
                   (= (some? @issued) (contains? @stats :evidence))
                   (= (contains? @stats :preload) (> (count (:commits params)) 1))
                   (not-any? @stats [:repair :retry]))
      (throw (ex-info "Unexpected save path" {:stages @stats})))
    {:rpc-ms rpc-ms :stages (merge (if (report/incremental? candidate)
                                     incremental-stages
                                     {:referential 0.0 :proof 0.0 :evidence 0.0}) @stats)
     :outcome :accepted :path @path :fallback-reason (when-not (#{:ref :both} @path) @path)
     :work (cond-> (assoc delta :max-observed-heap (max heap (heap-used)))
             (and trace (report/incremental? candidate))
             (assoc :rules (cond-> #{}
                             (:referential @stats) (conj :ordinary-referential)
                             hit (conj (if (move? scenario) :transfer :local))
                             (not (:checked @work)) (conj :ordinary-schema)
                             (:checked @work) (conj :final-shapes)
                             (:acquisition @stats) (conj :page-certificate)))
             (= phase :diagnose)
             (merge (dissoc @work :pointers)
                    {:distinct-loads (count (:pointers @work))
                     :resolution-trace (.formatHex (HexFormat/of) (.digest ^MessageDigest trace))}))}))

(defn- state
  "Read fresh data outside the timer. Retain hashes and pointer identity, not shapes."
  [{:keys [id revn]} {:keys [page-id ids]} expected]
  (fdata/with-pointers th/*system*
    (let [file    (bfc/get-file th/*system* id :read-only? true)
          page    (get-in file [:data :pages-index page-id])
          objects (:objects page)
          shapes  (mapv #(get objects %) ids)]
      (when-not (and (= revn (:revn file)) (contains? (:features file) "components/v2")
                     (pmap/pointer-map? page) (omap/objects-map? objects)
                     (every? #(= expected (:name %)) shapes))
        (throw (ex-info "Unexpected persisted target state"
                        {:revn revn :page-type (type page) :objects-type (type objects)
                         :names-match (every? #(= expected (:name %)) shapes)})))
      {:pointer [id (pmap/get-id page)]
       :fingerprint (hash (mapv #(dissoc % :name) shapes))})))

(defn- fragment-size
  [[owner id]]
  (:bytes (th/db-exec-one! ["SELECT octet_length(data) AS bytes FROM file_data WHERE file_id=? AND id=?"
                            owner id])))

(defn- write-row
  [writer row]
  (.write ^java.io.Writer writer (str (pr-str row) "\n"))
  (.flush ^java.io.Writer writer))

(def ^:private baseline "Calibration 00")
(def ^:private changed "Calibration 01")

(def ^:private target-signatures
  ;; Positions in the original export's traversal, not private shape IDs.
  {:s1 "d5cbed4831f309880f7696a6ba7511556128ac0f0e8421fab69e665d0d6efffe"
   :s2 "8125ee4c10b2618676face8c0b47d575760d359ebc07b8c57f97d67700b6e1e8"
   :s3 "a8513d471d22094aba9aac472e2da57c5b058ab1cf5afd5b771786ac855577d8"
   :s4-one "059de9081303aa833350efb9bf8228febb3118729f94dfc70219dd2fa6a5679e"
   :s4-four "059de9081303aa833350efb9bf8228febb3118729f94dfc70219dd2fa6a5679e"
   :s5 "859021dcfa655a8ecf6fb353a97ea24084460a5bb3496bd869ac84d5792ca5ba"})

(defn- fingerprint
  [value]
  (digest (.getBytes (pr-str value) "UTF-8")))

(defn- create-move-case
  "Use a separate file at each population. Both private pages have copies.
  Keep all children of the two groups in the same non-root frame."
  [profile population]
  (let [page    (uuid/next)
        id      (:id (th/create-file* (uuid/next)
                                      {:profile-id (:id profile) :project-id (:default-project-id profile)
                                       :page-id page :features (conj (cfeat/get-enabled-features cf/flags)
                                                                     "fdata/objects-map" "fdata/pointer-map")}))
        file    (bfc/get-file th/*system* id :realize? true)
        frame   (uuid/custom 1)
        source  (uuid/custom 2)
        dest    (uuid/custom 3)
        leaf    (uuid/custom 4)
        width   (min 128 (quot (- population 5) 2))
        add     (fn [type id parent]
                  (let [frame-id (if (= type :frame) uuid/zero frame)]
                    {:type :add-obj :id id :page-id page :parent-id parent :frame-id frame-id
                     :obj (cts/setup-shape {:id id :type type :name (name type)
                                            :x 0 :y 0 :width 10 :height 10
                                            :parent-id parent :frame-id frame-id})}))
        extras  (partition-all 129 (range (+ 5 (* 2 width)) population))
        changes (concat [(add :frame frame uuid/zero) (add :group source frame) (add :group dest frame)]
                        (map #(add :rect (uuid/custom 10 %) source) (range width))
                        (map #(add :rect (uuid/custom 11 %) dest) (range width))
                        [(add :rect leaf source)]
                        (mapcat (fn [[i & children]]
                                  (let [parent (uuid/custom 12 i)]
                                    (cons (add :group parent frame)
                                          (map #(add :rect (uuid/custom 12 %) parent) children))))
                                extras))
        seeded  (update file :data cpc/process-changes (vec changes))]
    (when-not (= population (count (get-in seeded [:data :pages-index page :objects])))
      (throw (ex-info "Wrong synthetic population" {:population population})))
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fdata/with-tracked-pointers cfg
                    (bfc/update-file! cfg seeded))))
    [(assoc (select-keys file [:id :revn :vern]) :profile-id (:id profile))
     {:page-id page :ids [leaf] :parents [source dest] :population population
      :signature (fingerprint [:synthetic population width (mapv count extras)])}]))

(defn- incremental-targets
  [profile {:keys [head cases]}]
  (when-not (= target-signatures (update-vals cases :signature))
    (throw (ex-info "Unexpected private target positions" {})))
  (let [[dense s1]  (create-move-case profile 22879)
        [sparse s2] (create-move-case profile 15955)]
    {:heads {:export (assoc head :profile-id (:id profile)) :s1-move dense :s2-move sparse}
     :cases (into {:s1-move s1 :s2-move s2}
                  (for [scenario (report/cases :incremental)
                        :when (not (move? scenario))]
                    [scenario (cases (report/base-case scenario))]))}))

(defn check-trace
  [expected work]
  (let [actual (select-keys work [:resolution-trace :resolutions :ref-attempts :child-visits])]
    (when (or (not (:resolution-trace actual)) (and expected (not= expected actual)))
      (throw (ex-info "Reference resolution changed" {})))
    actual))

(defn- prepare
  "A strict untimed save gives the next arm a real committed base. Never
  carry evidence from a measured arm into the next arm."
  [writer head target row value acquire]
  (let [issued (volatile! nil)
        path   (volatile! nil)
        hooks  (cond
                 (= :incremental acquire) (incv/hooks {} nil issued path)
                 acquire (d/hooks {} :guarded-ref nil issued path false)
                 :else {})
        params (request head target (:scenario row) value)
        start  (System/nanoTime)
        reply  (probe hooks #(th/command! params))]
    (check-result reply (:revn head))
    (when (and acquire (not (and (= :new @path) @issued)))
      (throw (ex-info "No strict baseline evidence" {:path @path})))
    (write-row writer (assoc row :outcome :accepted :rpc-ms (elapsed start)))
    (assoc (update head :revn inc) :current @issued :previous (:current head))))

(defn- get-proof
  [head {:keys [scenario variant]}]
  (let [stamp (case scenario
                (:s1 :s2) (:current head)
                (:s1-stale :s2-stale) (:previous head)
                nil)]
    (if (and stamp (d/assumed? variant))
      (assoc (dissoc stamp :main :dependencies) :assumed true)
      stamp)))

(defn- series-rows
  [seed phase candidate]
  (concat [{:scenario :s3 :variant :original :phase :initial}
           {:scenario :s2 :variant :original :phase :initial}]
          (if (= :measure phase)
            (if (= :screen candidate)
              (schedule seed phase 2 candidate)
              (concat (schedule seed :warmup 3 candidate)
                      (schedule seed phase 12 candidate)))
            (schedule seed phase 1 candidate))))

(defn- run-series
  [writer head cases {:keys [seed phase run candidate]}]
  (let [traces (volatile! {})]
    (reduce
     (fn [head {:keys [phase scenario] :as row}]
       (let [target  (get cases (report/base-case scenario))
             row     (assoc row :seed seed :run run :signature (:signature target))
             acquire (and (= :d candidate) (#{:s1 :s2 :s1-stale :s2-stale} scenario))]
         (try
           (if (= phase :initial)
             (do
               (write-row writer (merge row (timed-save (request head target scenario baseline) row nil nil)))
               (update head :revn inc))
             (let [setup  (assoc row :phase :setup)
                   head   (if (and acquire (zero? (:position row)))
                            (let [first-save (prepare writer head target setup "Calibration 02" true)]
                              (prepare writer first-save target setup baseline true))
                            head)
                   before (state head target baseline)
                   sample (timed-save (request head target scenario changed) row (:pointer before)
                                      (get-proof head row))
                   saved  (update head :revn inc)
                   after  (state saved target changed)]
               (when-not (= (:fingerprint before) (:fingerprint after))
                 (throw (ex-info "Rename changed additional attributes" {:scenario scenario})))
               (when (and (= :diagnose phase) (not (#{:ref :both} (:path sample))))
                 (vswap! traces update scenario check-trace (:work sample)))
               (write-row writer (cond-> (merge row sample)
                                   (= :diagnose phase)
                                   (assoc-in [:work :fragment-bytes] (fragment-size (:pointer after)))))
               ;; Every timed save sees the same names, even when S3 overlaps S1/S4/S5.
               (prepare writer saved target (assoc row :phase :reset) baseline acquire)))
           (catch Throwable cause
             (write-row writer (assoc row :outcome :failed))
             (throw cause)))))
     head (series-rows seed phase candidate))))

(defn- target-state
  "Reread only the edited endpoints outside measurement. Compare the
  complete reset, including token state and both ordered child lists."
  [{:keys [id revn]} {:keys [page-id ids parents population]} scenario value]
  (fdata/with-pointers th/*system*
    (let [file    (bfc/get-file th/*system* id :read-only? true)
          page    (get-in file [:data :pages-index page-id])
          objects (:objects page)
          attr    (cond (move? scenario) :parent-id (opacity? scenario) :opacity :else :name)
          shapes  (mapv #(get objects %) ids)]
      (when-not (and (= revn (:revn file)) (contains? (:features file) "components/v2")
                     (pmap/pointer-map? page) (omap/objects-map? objects)
                     (or (nil? population) (= population (count objects)))
                     (every? #(= value (get % attr)) shapes))
        (throw (ex-info "Unexpected incremental target state" {:scenario scenario :revn revn})))
      {:pointer [id (pmap/get-id page)]
       :fingerprint (digest (.getBytes (transit/encode-str (into shapes (map #(get objects %) parents)))
                                       "UTF-8"))})))

(defn- comparable-data
  [file page-id]
  (let [selected (if (set? page-id) page-id #{page-id})
        data     (-> (:data file)
                     (dissoc :pages-index)
                     (update-vals fdata/realize-entry)
                     (data/update-when :components update-vals fdata/realize-entry))
        pages    (get-in file [:data :pages-index])
        index    (reduce-kv (fn [result id page]
                              (assoc result id (cond
                                                 (selected id) (fdata/realize-entry page)
                                                 (pmap/pointer-map? page) (pmap/get-id page)
                                                 :else page)))
                            {} pages)]
    (assoc (:data (#'eq/comparable-file {:data data})) :pages-index index)))

(defn- ordinary-result
  "Verify only: apply and validate an independent read, never the map that
  the measured implementation will receive."
  [{:keys [id commits]} page-id]
  (fdata/with-pointers th/*system*
    (fdata/with-untracked
      (let [base    (bfc/get-file th/*system* id :read-only? true)
            changes (into [] (mapcat :changes) commits)
            edited  (-> base
                        (update :revn inc)
                        (update :data #(data/without-nils (cpc/process-changes % changes))))]
        (db/run! th/*system*
                 (fn [cfg]
                   (val/validate-file-affected! edited (bfc/get-resolved-file-libraries cfg base) changes)))
        (val/validate-file-schema-affected! edited changes)
        (comparable-data edited page-id)))))

(defn- check-persisted
  [{:keys [id revn commits]} page-id expected]
  (fdata/with-pointers th/*system*
    (let [file     (bfc/get-file th/*system* id :read-only? true)
          rows     (th/db-query :file-change {:file-id id :revn (inc revn)})
          payloads (th/db-query :file-data {:file-id id :type "revision" :id (:id (first rows))})]
      (when-not (and (= expected (comparable-data file page-id))
                     (= 1 (count rows) (count payloads))
                     (= (mapcat :changes commits) (blob/decode (:changes (first rows))))
                     (= {:commits (mapv #'eq/stored-commit commits)} (blob/decode (:data (first payloads)))))
        (throw (ex-info "Stored data or revision differs from control" {:revn revn}))))))

(defn- run-cell
  [writer head target candidate {:keys [scenario position phase] :as row}]
  (let [[base edit]       (cond
                            (move? scenario) (:parents target)
                            (opacity? scenario) [0.25 0.75]
                            :else [baseline changed])
        acquire           (when-not (#{:s3 :s4-four :s5} scenario) :incremental)
        setup             (assoc row :phase :setup :for-phase phase)
        head              (if (and acquire (zero? position))
                            (let [first-save (prepare writer head target (assoc setup :step 0) edit acquire)]
                              (prepare writer first-save target (assoc setup :step 1) base acquire))
                            head)
        before            (target-state head target scenario base)
        proof             (cond
                            (or (not acquire) (#{:s1-new :s2-new} scenario)) nil
                            (#{:s1-stale :s2-stale} scenario) (:previous head)
                            :else (:current head))
        params            (request head target scenario edit)
        ;; The S3 batch can touch component timestamps. Use the same
        ;; serializable instant for both applications in verification only.
        [expected sample] (binding [ct/*clock* (if (= :verify phase)
                                                 (ct/fixed-clock (java.time.Instant/ofEpochMilli (inst-ms (ct/now))))
                                                 ct/*clock*)]
                            [(when (= :verify phase) (ordinary-result params (:page-id target)))
                             (timed-save params (assoc row :candidate candidate) (:pointer before) proof)])
        saved             (update head :revn inc)
        after             (target-state saved target scenario edit)]
    (when expected (check-persisted params (:page-id target) expected))
    (when (= (:pointer before) (:pointer after))
      (throw (ex-info "Save did not replace the page fragment" row)))
    (write-row writer (cond-> (merge row sample)
                        (= :diagnose phase)
                        (assoc-in [:work :fragment-bytes] (fragment-size (:pointer after)))))
    (let [reset (prepare writer saved target (assoc row :phase :reset :for-phase phase) base acquire)
          state (target-state reset target scenario base)]
      (when-not (and (= (:fingerprint before) (:fingerprint state))
                     (or (not acquire) (= (get-in reset [:current :fragment]) (second (:pointer state)))))
        (throw (ex-info "Reset changed derived state or child order" row)))
      (if (and (= phase :diagnose) (not (#{:ref :both} (:path sample))))
        (update-in reset [:traces scenario] check-trace (:work sample))
        reset))))

(defn- run-incremental
  [writer {:keys [heads cases]} {:keys [seed phase run candidate]}]
  (let [series (series-rows seed phase candidate)]
    (reduce
     (fn [heads {:keys [scenario phase] :as row}]
       (let [target (get cases scenario)
             key    (if (move? scenario) scenario :export)
             head   (get heads key)
             row    (assoc row :seed seed :run run :signature (:signature target))]
         (try
           (assoc heads key
                  (if (= phase :initial)
                    (do
                      (write-row writer (merge row (timed-save (request head target scenario baseline) row nil nil)))
                      (update head :revn inc))
                    (run-cell writer head target candidate row)))
           (catch Throwable cause
             (write-row writer (assoc row :outcome :failed))
             (throw cause)))))
     heads series)))

(defn- manifest
  [options]
  (merge (dissoc options :path :out)
         {:fixture fixture-sha
          :runner (digest (io/resource "save_validation_experiment.clj"))
          :heads (digest (io/resource "save_validation_b.clj"))
          :leaf (digest (io/resource "save_validation_d.clj"))
          :report (digest (io/resource "save_validation_report.clj"))
          :java (System/getProperty "java.version")
          :processors (.availableProcessors (Runtime/getRuntime))
          :heap-limit (.maxMemory (Runtime/getRuntime))
          :blob (cf/get :default-blob-version)
          :flags (sort cf/flags)
          :postgres (:server-version (th/db-exec-one! ["SHOW server_version"]))}))

(defn- incremental-manifest
  [options cases]
  (let [inputs   ["app/rpc/commands/files_update.clj" "app/common/files/validate.cljc"
                  "app/common/files/changes.cljc" "app/common/types/objects_map.cljc"]
        ;; FileInputStream.available can fail on Linux virtual files.
        read-sys #(str/trim (Files/readString (.toPath (io/file %))))
        machine  [(System/getProperty "os.version") (System/getProperty "os.arch")
                  (re-find #"(?m)^model name.*" (read-sys "/proc/cpuinfo"))
                  (mapv #(read-sys (io/file "/sys/fs/cgroup" %))
                        ["cpu.max" "memory.max" "cpuset.cpus.effective"])]
        settings (assoc (manifest options)
                        :targets (update-vals cases :signature)
                        :machine (fingerprint machine)
                        :application (fingerprint (mapv #(digest (io/resource %)) inputs))
                        :incremental (digest (io/resource "save_validation_incremental.clj"))
                        :delta (digest (io/resource "save_validation_delta.clj"))
                        :relations (digest (io/resource "save_validation_relations_test.clj"))
                        :equivalence (digest (io/resource "save_validation_equivalence.clj")))]
    (if (= :incremental (:candidate options))
      (merge settings (report/calibration (System/getenv "PENPOT_INCREMENTAL_CALIBRATION") settings))
      settings)))

(defn -main
  [& args]
  (let [{:keys [out path phase candidate] :as options} (assoc (parse-options args) :run (str (uuid/next)))
        incremental                                    (report/incremental? candidate)]
    (when (and (= :incremental candidate) (str/blank? (System/getenv "PENPOT_INCREMENTAL_CALIBRATION")))
      (throw (ex-info "Missing PENPOT_INCREMENTAL_CALIBRATION" {})))
    (when-not (and (= fixture-sha (digest (io/file path))) (.mkdir (io/file out)))
      (throw (ex-info "Fixture mismatch or output directory unavailable" {})))
    (with-system
      (fn []
        (when (= :verify phase)
          (run-tests (cond-> ['save-validation-equivalence 'save-validation-d-test]
                       incremental (conj 'save-validation-incremental-test 'save-validation-relations-test))))
        (let [profile                     (th/create-profile* 1)
              file-id                     (import-file profile path)
              {:keys [head cases] :as all} (targets file-id)
              suite                       (when incremental (incremental-targets profile all))
              settings                    (if suite (incremental-manifest options (:cases suite)) (manifest options))]
          (spit (io/file out "manifest.edn") (pr-str settings))
          (with-open [writer (io/writer (io/file out "samples.edn"))]
            (if suite
              (run-incremental writer suite options)
              (run-series writer (assoc head :profile-id (:id profile)) cases options))))))))
