;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.report.compare
  "Offline comparisons of paired cases from two saved schema:run records.

  Matching case identifiers select default pairs; explicit pairs only select
  cases. Permissions acknowledge recorded differences without hiding them."
  (:require
   [benches.render-wasm.font-fixtures :as fixtures]
   [benches.render-wasm.report.analysis :as analysis]
   [benches.render-wasm.report.evidence :as evidence]
   [benches.render-wasm.report.summarize :as summary]
   [benches.render-wasm.result :as result]
   [clojure.set :as set]
   [clojure.string :as str]))

(defn resolve-case
  "Resolves an identifier or exact name only from the saved plan.
  Unknown or ambiguous selectors report the available names for that file."
  [run selector]
  (let [ids     (mapv :id (get-in run [:plan :cases]))
        matches (if (some #(= selector %) ids)
                  [selector]
                  (filterv #(= selector (result/case-name %)) ids))]
    (if (= 1 (count matches))
      (first matches)
      (throw (ex-info (str "cannot resolve saved case " (pr-str selector)
                           "; available cases: " (str/join ", " (map result/case-name ids)))
                      {:type ::unknown-case :selector selector :available (mapv result/case-name ids)})))))

(defn selector-pair
  "Resolves baseline and candidate selectors into an extensible pair list."
  [baseline candidate [baseline-selector candidate-selector]]
  [[(resolve-case baseline baseline-selector) (resolve-case candidate candidate-selector)]])

(defn- difference
  "Returns one compatibility difference when recorded values disagree."
  [field baseline candidate]
  (when (not= baseline candidate)
    {:field field :baseline baseline :candidate candidate :waived? false}))

(defn- get-preparation-facts
  "Collects distinct recorded fingerprints or graphics, independent of prep IDs."
  [case-data field]
  (into #{} (map field) (:preparations case-data)))

(defn- scene-settings
  "Selects scene identity and generation inputs, separate from execution."
  [definition]
  (select-keys definition [:scene :scene-seed :params]))

(defn- get-font-evidence
  [run definition]
  (let [digests (get-in run [:metadata :build :provenance :font-digests])]
    (into {}
          (map (fn [file]
                 (let [digest (get digests file)]
                   [file (when (fixtures/digest? digest) digest)])))
          (fixtures/get-filenames definition))))

(defn- scene-differences
  [baseline candidate bdef cdef]
  (let [bfonts   (get-font-evidence baseline bdef)
        cfonts   (get-font-evidence candidate cdef)
        missing  (into #{} (keep (fn [[file digest]] (when (nil? digest) file)))
                       (concat bfonts cfonts))
        settings (fn [definition fonts]
                   (let [digests (reduce dissoc fonts missing)]
                     (cond-> (scene-settings definition)
                       (seq digests) (assoc :font-digests digests))))]
    (keep identity
          [(difference :scene (settings bdef bfonts) (settings cdef cfonts))
           (when (seq missing)
             {:field [:font-digests :incomplete-evidence]
              :baseline bfonts :candidate cfonts :waived? false})])))

(defn- execution-settings
  "Selects view, context and preparation settings for execution compatibility."
  [definition]
  (select-keys definition [:view :context :preparation]))

(defn- evidence-differences
  "Checks cross-run equality plus missing or varying preparation evidence."
  [field baseline candidate]
  (concat
   (when-let [d (difference field baseline candidate)] [d])
   (when (or (not= 1 (count baseline)) (not= 1 (count candidate))
             (contains? baseline nil) (contains? candidate nil))
     [{:field [field :incomplete-or-varying-evidence]
       :baseline baseline :candidate candidate :waived? false}])))

(defn- feature-names?
  "Checks the vector-of-strings shape of recorded or expected feature names."
  [features]
  (and (vector? features) (every? string? features)))

(defn- get-effective-feature-evidence
  "Returns comparison values and eligibility for automatic feature acknowledgment.
  Missing, nil and explicitly empty features remain distinct. Collections compare
  as sets, but only saved vectors of strings qualify for automatic acknowledgment."
  [run]
  (let [features (get-in run [:metadata :build :functional :features] ::missing-features)]
    {:value (if (coll? features) (set features) features)
     :valid (feature-names? features)}))

(def ^:private browser-environment-keys [:browser-engine :browser :launch])

(defn- cross-browser?
  [baseline candidate]
  (let [left  (get-in baseline [:metadata :environment :browser-engine])
        right (get-in candidate [:metadata :environment :browser-engine])
        known #{:chromium :firefox}]
    (and (not= left right) (known left) (known right))))

(defn- get-runtime
  [run cross-browser]
  (let [environment (get-in run [:metadata :environment])]
    (if cross-browser
      (apply dissoc environment browser-environment-keys)
      environment)))

(defn- graphics-differences
  [baseline-case candidate-case cross-browser]
  (let [left  (get-preparation-facts baseline-case :effective-graphics)
        right (get-preparation-facts candidate-case :effective-graphics)]
    (if cross-browser
      (let [context #(when (boolean? (:software %)) (dissoc % :vendor :renderer))
            stack   #(select-keys % [:vendor :renderer])]
        (concat (evidence-differences :effective-graphics (into #{} (map context) left)
                                      (into #{} (map context) right))
                (when-let [d (difference :graphics-stack (into #{} (map stack) left)
                                         (into #{} (map stack) right))]
                  [d])))
      (evidence-differences :effective-graphics left right))))

(defn- get-quantity-units
  [{:keys [quantities]} metric]
  (if-let [description (evidence/get-quantity-description quantities metric)]
    #{(dissoc description :description)}
    #{}))

(defn- pair-differences
  "Checks saved inputs, graphics, environment, build, sampling and metric definitions."
  [baseline candidate baseline-case candidate-case shared]
  (let [bdef          (:definition baseline-case)
        cdef          (:definition candidate-case)
        cross-browser (cross-browser? baseline candidate)]
    (vec
     (concat
      (scene-differences baseline candidate bdef cdef)
      (keep identity
            [(difference :execution (execution-settings bdef) (execution-settings cdef))
             (difference :environment (get-runtime baseline cross-browser)
                         (get-runtime candidate cross-browser))
             (when cross-browser
               (difference :browser
                           (select-keys (get-in baseline [:metadata :environment]) browser-environment-keys)
                           (select-keys (get-in candidate [:metadata :environment]) browser-environment-keys)))
             (difference :effective-features (:value (get-effective-feature-evidence baseline))
                         (:value (get-effective-feature-evidence candidate)))
             (difference :functional-build (dissoc (get-in baseline [:metadata :build :functional]) :features)
                         (dissoc (get-in candidate [:metadata :build :functional]) :features))
             (difference :build-environment (get-in baseline [:metadata :build :environment])
                         (get-in candidate [:metadata :build :environment]))
             (difference :warmups (get-in baseline [:plan :warmups])
                         (get-in candidate [:plan :warmups]))
             (difference :memory (get-in baseline [:plan :memory])
                         (get-in candidate [:plan :memory]))
             (difference :timeout-policy (get-in baseline [:plan :timeout-policy])
                         (get-in candidate [:plan :timeout-policy]))
             (difference :scored? (get-in baseline [:metadata :scored?])
                         (get-in candidate [:metadata :scored?]))])
      (evidence-differences :fingerprint (get-preparation-facts baseline-case :fingerprint)
                            (get-preparation-facts candidate-case :fingerprint))
      (graphics-differences baseline-case candidate-case cross-browser)
      (mapcat (fn [[_phase _scope metric :as id]]
                (evidence-differences [:metric id]
                                      (get-quantity-units baseline-case metric)
                                      (get-quantity-units candidate-case metric)))
              shared)))))

(defn- feature-change-evidence?
  "Checks feature facts against saved effective features and requested selections.
  Both selections must record one off-to-on requested toggle with equal default
  policy. Effective transitive additions/removals remain unrestricted, but must
  match the supplied facts."
  [baseline candidate {:keys [feature baseline-features candidate-features added removed]}]
  (let [b         (get-effective-feature-evidence baseline)
        c         (get-effective-feature-evidence candidate)
        b-request (get-in baseline [:metadata :build :provenance :feature-selection])
        c-request (get-in candidate [:metadata :build :provenance :feature-selection])]
    (and (:valid b) (:valid c)
         (string? feature)
         (every? feature-names?
                 [baseline-features candidate-features added removed])
         (map? b-request) (map? c-request)
         (boolean? (:default-features? b-request))
         (boolean? (:default-features? c-request))
         (= (:default-features? b-request) (:default-features? c-request))
         (feature-names? (:features b-request))
         (feature-names? (:features c-request))
         (not (contains? (set (:features b-request)) feature))
         (= (conj (set (:features b-request)) feature) (set (:features c-request)))
         (= (:value b) (set baseline-features))
         (= (:value c) (set candidate-features))
         (= (set/difference (:value c) (:value b)) (set added))
         (= (set/difference (:value b) (:value c)) (set removed)))))

(defn- expected-feature-change?
  [baseline candidate expected]
  (and (feature-change-evidence? baseline candidate expected)
       (contains? (set (:added expected)) (:feature expected))))

(defn- acknowledge-difference
  "Retains a mismatch and records its applicable rule, if any.
  Automatic feature evidence and scoped permissions take precedence over all.
  Fingerprint content is scene data; incomplete/varying evidence is not."
  [{:keys [field] :as mismatch} permissions expected-feature-change?]
  (let [rule (cond
               (and (= :effective-features field) expected-feature-change?) :feature-toggle
               (and (:allow-build-differences permissions)
                    (contains? #{:effective-features :functional-build :build-environment} field)) :build
               (and (:allow-scene-differences permissions)
                    (contains? #{:scene :fingerprint} field)) :scene
               (and (:allow-browser-differences permissions)
                    (contains? #{:browser :graphics-stack} field)) :browser
               (:allow-all-differences permissions) :all)]
    (cond-> mismatch
      rule (assoc :waived? true :rule rule))))

(defn- get-metric-changes
  "Returns median changes from the selected observations when their definitions permit comparison."
  [before after id mismatches allow-all-differences analysis]
  (if (and (not allow-all-differences)
           (some #(contains? #{[:metric id] [[:metric id] :incomplete-or-varying-evidence]}
                             (:field %)) mismatches))
    {:absolute {:reason :inconsistent-metric-definitions}
     :percentage {:reason :inconsistent-metric-definitions}
     :absolute-ci {:reason :inconsistent-metric-definitions}
     :percentage-ci {:reason :inconsistent-metric-definitions}}
    (analysis/changes before after analysis)))

(defn- compare-metric
  [baseline-case candidate-case mismatches {:keys [analysis permissions]} id]
  (let [before (summary/get-observations baseline-case id)
        after  (summary/get-observations candidate-case id)]
    {:id id
     :baseline (summary/get-metric-report before analysis)
     :candidate (summary/get-metric-report after analysis)
     :change (get-metric-changes (:values before) (:values after) id mismatches
                                 (:allow-all-differences permissions) analysis)}))

(defn- get-metrics
  [comparisons field]
  (into {} (map (juxt :id field)) comparisons))

(defn- with-phase-elapsed
  "Adds changes for phases with elapsed samples in both runs."
  [pair baseline-case candidate-case analysis]
  (let [candidate-values (into {} (summary/get-phase-elapsed-values candidate-case))
        elapsed          (into {}
                               (keep (fn [[phase before]]
                                       (when-let [after (get candidate-values phase)]
                                         [phase {:baseline-n (count before)
                                                 :candidate-n (count after)
                                                 :change (analysis/changes before after analysis)}])))
                               (summary/get-phase-elapsed-values baseline-case))]
    (cond-> pair
      (seq elapsed) (assoc :phase-elapsed elapsed))))

(defn- compare-pair
  "Compares shared numeric observations after resolving the compatibility policy."
  [baseline candidate [baseline-selector candidate-selector]
   {:keys [explicit permissions expected-feature-toggle on-unallowed-difference analysis include-phase-elapsed]
    :as options}]
  (let [baseline-id    (resolve-case baseline baseline-selector)
        candidate-id   (resolve-case candidate candidate-selector)
        baseline-case  (evidence/get-case baseline baseline-id)
        candidate-case (evidence/get-case candidate candidate-id)
        candidate-ids  (set (summary/get-metric-ids candidate-case))
        shared         (filterv candidate-ids (summary/get-metric-ids baseline-case))
        mismatches     (mapv #(acknowledge-difference % permissions expected-feature-toggle)
                             (pair-differences baseline candidate baseline-case candidate-case shared))]
    (when (empty? shared)
      (throw (ex-info "selected cases have no shared metric identifiers"
                      {:type ::no-shared-metrics :baseline baseline-id :candidate candidate-id})))
    (when (and (not= :record on-unallowed-difference) (some #(not (:waived? %)) mismatches))
      (throw (ex-info "incompatible saved runs"
                      {:type ::incompatible :baseline baseline-id :candidate candidate-id :mismatches mismatches})))
    (let [comparisons (mapv (partial compare-metric baseline-case candidate-case mismatches options) shared)]
      (cond-> {:explicit? explicit
               :mismatches mismatches
               :baseline (summary/case-report baseline-case (get-metrics comparisons :baseline))
               :candidate (summary/case-report candidate-case (get-metrics comparisons :candidate))
               :metrics (get-metrics comparisons :change)}
        (and include-phase-elapsed (every? :waived? mismatches))
        (with-phase-elapsed baseline-case candidate-case analysis)))))

(defn- provenance
  "Retains run identity and facts without using Git/run/time as compatibility gates."
  [run]
  (select-keys run [:run-id :started-at :ended-at :metadata :termination]))

(defn compare-runs
  "Creates a schema:comparison from constructed or decoded schema:run records.

  Inputs must already satisfy schema:run. Encoding validates the returned
  comparison at the boundary.

  Default pairs use identical identifiers. Explicit pairs select cases without
  changing compatibility checks.

  - `:pairs` accepts an extensible vector of explicit [baseline candidate] pairs.
  - `:allow-build-differences` acknowledges build settings and effective features.
  - `:allow-scene-differences` acknowledges scene inputs and fingerprint content.
    It never acknowledges incomplete or varying evidence or execution settings.
  - `:allow-browser-differences` acknowledges the engine, version, launch
    settings and graphics identity of a Chromium and Firefox pair.
  - `:allow-all-differences` acknowledges any compatibility mismatch and permits
    mixed-definition statistics on valid raw observations, without conversions.
  Scoped permissions combine by union. Every mismatch retains its values,
  legacy `:waived?` field and, only when acknowledged, its `:rule`.
  - `:expected-feature-change` is planner evidence with string `:feature` and
    vectors `:baseline-features`, `:candidate-features`, `:added`, `:removed`.
    Automatic acknowledgment requires saved effective vectors of strings, exact
    sets/deltas with that feature added, and saved requested selections differing
    only by that toggle, with the same recorded default-feature policy.
  - `:edge` attaches checked feature-comparison context: `:from`, `:to`, and the five expected
    feature fields. When both options are supplied, their feature facts must agree.
    Compatible case pairs include elapsed changes for phases with samples in both
    runs. The encoding boundary validates the saved comparison.
  - Internal `:on-unallowed-difference :record` returns diagnostic reports instead
    of throwing for unacknowledged differences. It keeps strict statistics.
  - `:analysis` resolves from method defaults, independent of each run's defaults."
  ([baseline candidate] (compare-runs baseline candidate {}))
  ([baseline candidate {:keys [pairs allow-build-differences allow-scene-differences
                               allow-browser-differences allow-all-differences expected-feature-change edge
                               on-unallowed-difference analysis]}]
   (let [explicit      (some? pairs)
         candidate-ids (set (map :id (get-in candidate [:plan :cases])))
         pairs         (or pairs (->> (get-in baseline [:plan :cases])
                                      (map :id)
                                      (filter #(contains? candidate-ids %))
                                      (mapv #(vector % %))))
         analysis      (analysis/resolve-settings analysis)
         permissions   (cond-> {:allow-build-differences (boolean allow-build-differences)
                                :allow-scene-differences (boolean allow-scene-differences)
                                :allow-all-differences (boolean allow-all-differences)}
                         allow-browser-differences (assoc :allow-browser-differences true))
         options       {:explicit explicit
                        :permissions permissions
                        :analysis analysis
                        :expected-feature-toggle (expected-feature-change? baseline candidate expected-feature-change)
                        :on-unallowed-difference on-unallowed-difference
                        :include-phase-elapsed (some? edge)}]
     (when (and (some? edge) (not (feature-change-evidence? baseline candidate edge)))
       (throw (ex-info "edge context disagrees with saved run feature evidence"
                       {:type ::invalid-edge :edge edge})))
     (when (and (some? edge) (some? expected-feature-change)
                (not= expected-feature-change
                      (select-keys edge [:feature :baseline-features :candidate-features :added :removed])))
       (throw (ex-info "edge context disagrees with expected feature facts"
                       {:type ::invalid-edge :edge edge :expected-feature-change expected-feature-change})))
     (when (or (empty? pairs) (not (every? #(and (vector? %) (= 2 (count %))) pairs)))
       (throw (ex-info "comparison needs saved case pairs"
                       {:type ::invalid-pairs
                        :baseline (mapv (comp result/case-name :id) (get-in baseline [:plan :cases]))
                        :candidate (mapv (comp result/case-name :id) (get-in candidate [:plan :cases]))})))
     (cond-> {:type :comparison :analysis analysis
              :baseline (provenance baseline) :candidate (provenance candidate)
              :permissions permissions
              :source-coverage summary/source-coverage :interpretation summary/interpretation
              :pairs (mapv #(compare-pair baseline candidate % options) pairs)}
       (some? edge) (assoc :edge edge)))))
