(ns save-sparse-experiment
  "Measure sparse validation of one ordinary leaf rename. Not a production path."
  (:require
   [app.common.features :as cfeat]
   [app.common.files.validate :as val]
   [app.common.transit :as transit]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.features.fdata :as fdata]
   [app.rpc.commands.files-update :as save]
   [backend-tests.helpers :as th]
   [save-overlap-experiment :as overlap]))

(defn- ordinary-leaf?
  [objects id]
  (let [shape (get objects id)]
    (and (= :rect (:type shape))
         (empty? (:shapes shape))
         (string? (:name shape))
         (not (cts/has-images? shape))
         (#'save/ordinary-shape? objects id)
         (loop [shape shape]
           (and (not-any? #(some? (get shape %)) [:variant-id :variant-name :is-variant-container])
                (or (= uuid/zero (:id shape))
                    (recur (get objects (:parent-id shape)))))))))

(defn- get-target
  [file-id]
  (let [{:keys [file page-id shape-count]} (#'overlap/get-target file-id)]
    (fdata/with-pointers th/*system*
      (let [objects (get-in file [:data :pages-index page-id :objects])
            id      (first (filter #(ordinary-leaf? objects %) (keys objects)))]
        (when-not id
          (throw (ex-info "No ordinary rectangle leaf on the target page" {})))
        {:head (select-keys file [:id :revn :vern :version])
         :page-id page-id :shape-id id :shape-count shape-count}))))

(defn- eligible?
  "Match the caller's proof of the exact base in this single-writer experiment."
  [proof cfg file changes expected]
  (let [{:keys [revn vern version]} proof
        {:keys [id page-id]} expected]
    (and (= (:id proof) (:id file))
         (= (some-> revn inc) (:revn file))
         (= vern (:vern file))
         (= version (:version file))
         (not (:app.rpc.commands.files-update/file-migrated cfg))
         (= changes [expected])
         (ordinary-leaf? (get-in file [:data :pages-index page-id :objects]) id))))

(defn- run-save
  [mode proof profile-id {:keys [id revn vern]} page-id shape-id sample shadow?]
  (let [name      (format "Experiment %05d" (inc revn))
        change    {:type :mod-obj :page-id page-id :id shape-id
                   :operations [{:type :set :attr :name :val name}]}
        stats     (atom {})
        phase     (volatile! :other)
        counts    (volatile! {})
        fast      (volatile! false)
        transit   transit/decode-str
        apply-redo @#'save/apply-redo-changes
        affected  val/validate-file-affected!
        schema    val/validate-file-schema-affected!
        persist   save/persist-file!
        stage     (fn [label f]
                    (let [f (#'overlap/timed stats label f)]
                      (fn [& args]
                        (let [previous @phase]
                          (vreset! phase label)
                          (try
                            (apply f args)
                            (finally (vreset! phase previous)))))))
        decode    (fn [data opts]
                    (let [v (transit data opts)]
                      (when (cts/shape? v)
                        (vswap! counts update @phase (fnil inc 0)))
                      v))
        hooks     {#'transit/decode-str
                   (fn
                     ([data] (decode data nil))
                     ([data opts] (decode data opts)))
                   #'save/apply-redo-changes
                   (stage :apply
                          (fn [cfg file changes]
                            (vreset! fast
                                     (and (not= mode :serial)
                                          (eligible? proof cfg file changes change)))
                            (let [result (apply-redo cfg file changes)]
                              (when (and shadow? @fast)
                                (let [expected (fdata/with-untracked
                                                 (#'save/get-expected-rename (:data file) change))]
                                  (when-not (#'save/same-data? expected (:data result))
                                    (throw (ex-info "Rename changed more than the expected field" {})))))
                              result)))
                   #'val/validate-file-affected!
                   (stage :referential
                          (fn [& args]
                            (when (or shadow? (not @fast))
                              (apply affected args))))
                   #'val/validate-file-schema-affected!
                   (stage :schema
                          (fn [file changes]
                            (when (and @fast (= :leaf-both mode))
                              (cts/check-shape (get-in file [:data :pages-index page-id :objects shape-id])))
                            (if (and @fast (= :leaf-both mode) (not shadow?))
                              file
                              (schema file changes))))
                   #'save/persist-file! (stage :persist persist)}
        started   (System/nanoTime)
        result    (with-redefs-fn
                    hooks
                    #(th/command! {::th/type :update-file-v2
                                   :app.rpc/profile-id profile-id
                                   :id id
                                   :session-id (uuid/next)
                                   :revn revn
                                   :vern vern
                                   :features cfeat/supported-features
                                   :commits [(th/editor-commit [change] revn)]}))
        rpc       (#'overlap/elapsed-ms started)
        saved     (get-in result [:result :saved-revn])]
    (when-not (and (= saved (inc revn))
                   (nil? (get-in result [:result :rejected]))
                   (nil? (get-in result [:result :repair]))
                   (nil? (get-in result [:result :media-relinked])))
      (throw (ex-info "Unexpected save outcome" {:mode mode} (:error result))))
    (when-not (= @fast (and (not= mode :serial) (some? proof)))
      (throw (ex-info "Unexpected choice of validation path" {:mode mode :fast @fast})))
    (println (pr-str {:phase (cond shadow? :shadow (neg? sample) :warmup (nil? proof) :fallback :else :save)
                      :mode mode :sample sample :rpc rpc :stages @stats :shape-decodes @counts}))
    (flush)
    saved))

(defn -main
  [path & [sample-count]]
  (when-not (and (re-matches #"test-[0-9a-f]{32}" (or (System/getenv "PENPOT_TEST_TENANT") ""))
                 (re-matches #"/tmp/penpot/isolated-.+" (or (System/getenv "PENPOT_TEST_TMP_DIR") "")))
    (throw (ex-info "Run this experiment under scripts/run-isolated" {})))
  (th/state-init
   (fn []
     (binding [cf/flags (-> cf/flags
                            (conj :file-validation :file-schema-validation)
                            (disj :soft-file-validation :soft-file-schema-validation
                                  :auto-file-snapshot :file-catch-up :redis-cache))]
       (let [profile (th/create-profile* 1)
             file-id (#'overlap/import-file profile path)
             {:keys [head page-id shape-id shape-count]} (get-target file-id)
             samples (parse-long (or sample-count "12"))
             modes   [:serial :leaf-referential :leaf-both]
             schedule (concat [[-2 :serial] [-1 :serial]]
                              (for [sample (range samples)
                                    mode   (take (count modes) (drop sample (cycle modes)))]
                                [sample mode]))]
         (when (seq (th/db-query :file-library-rel {:file-id file-id}))
           (throw (ex-info "The proof assumes there are no linked libraries" {})))
         (println (pr-str {:phase :target :shapes shape-count}))
         (let [run (fn [mode proof head sample shadow?]
                     (assoc head :revn (run-save mode proof (:id profile) head
                                                 page-id shape-id sample shadow?)))
               final (reduce (fn [head [sample mode]]
                               (run mode (when-not (neg? sample) head) head sample false))
                             head schedule)
               checked (run :leaf-both final final samples true)]
           (run :leaf-both nil checked (inc samples) false)))))))
