;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.weaver
  "Builds the woven tree in memory: core's files plus every installed
  experiment that passes its checks, core's files rewritten for their
  overrides, the generated Kitchen namespaces and the merged
  translations.

  An experiment that fails a check is left out and reported; the
  others are woven as if it were not in the registry."
  (:require
   [clojure.string :as str]
   [kitchen.codegen :as codegen]
   [kitchen.manifest :as manifest]
   [kitchen.override :as override]
   [kitchen.po :as po]))

(def core-paths
  "Folders of the core repository that go into the woven tree."
  ["frontend" "common"])

(def ^:private manifest-path
  "experiment.yaml")

(defn- to-text
  [^bytes data]
  (String. data "UTF-8"))

(defn- to-bytes
  [^String text]
  (.getBytes text "UTF-8"))

(defn- get-source-prefix
  [id]
  (str "frontend/src/" (manifest/get-source-dir id)))

(defn- translation?
  [path]
  (some? (re-matches #"frontend/translations/[A-Za-z_-]+\.po" path)))

(defn- get-file-problems
  [id files core-files]
  (let [source-prefix (get-source-prefix id)]
    (reduce-kv (fn [problems path _]
                 (cond
                   (not (str/starts-with? path "frontend/"))
                   problems

                   (str/starts-with? path source-prefix)
                   problems

                   (translation? path)
                   (if (contains? core-files path)
                     problems
                     (conj problems (str path " has no core catalog to join")))

                   :else
                   (conj problems (str path " is outside " source-prefix))))
               []
               files)))

(defn- get-translation-problems
  [id files]
  (let [prefix (manifest/get-translation-prefix id)]
    (for [[path data] files
          :when (translation? path)
          key   (po/get-keys (to-text data))
          :when (not (str/starts-with? key prefix))]
      (str path ": key " (pr-str key) " must start with " prefix))))

(defn- get-entry-problems
  [{:keys [entries]} files]
  (for [[area ns-name] entries
        :when (not-any? #(contains? files (str "frontend/src/" %))
                        (manifest/get-namespace-paths ns-name))]
    (str "the " (name area) " entry namespace " ns-name " has no source file")))

(defn- get-target-path
  [target]
  (let [{ns-name :ns} (manifest/parse-qualified-name target)]
    (str "frontend/src/" (first (manifest/get-namespace-paths ns-name)))))

(defn- get-override-problem
  [files core-files hashes {:keys [target with hash]}]
  (let [path      (get-target-path target)
        core-text (some-> (get core-files path) to-text)
        found     (some-> core-text (override/inspect (:name (manifest/parse-qualified-name target))))
        with-ns   (:ns (manifest/parse-qualified-name with))]
    (cond
      (nil? core-text)
      (str "override target " target ": core has no " path)

      (nil? found)
      (str "override target " target " is not defined in core")

      (nil? (:kind found))
      (str "override target " target " is not a defn, defn- or mf/defc")

      (and (= hashes :strict) (not= hash (:hash found)))
      (str "override target " target " changed in core; its hash is now " (:hash found))

      (not-any? #(contains? files (str "frontend/src/" %)) (manifest/get-namespace-paths with-ns))
      (str "override of " target ": namespace " with-ns " has no source file"))))

(defn- get-override-problems
  [{:keys [overrides]} files core-files hashes]
  (keep #(get-override-problem files core-files hashes %) overrides))

(defn- get-stale-hash-warnings
  [{:keys [overrides]} core-files]
  (for [{:keys [target hash]} overrides
        :let [found (some-> (get core-files (get-target-path target))
                            (to-text)
                            (override/inspect (:name (manifest/parse-qualified-name target))))]
        :when (not= hash (:hash found))]
    (str "override target " target " changed in core; its hash is now " (:hash found))))

(defn- parse-manifest
  [files]
  (when-let [data (get files manifest-path)]
    (try
      (manifest/parse (to-text data))
      (catch Exception cause
        {::error (ex-message cause)}))))

(defn- check-experiment
  "Adds `:manifest`, `:problems` and `:warnings` to the experiment; any
  problem keeps it out of the build."
  [{:keys [id files problems] :as experiment} core-files included-ids hashes]
  (let [parsed  (parse-manifest files)
        checked (assoc experiment
                       :manifest parsed
                       :problems
                       (cond
                         (seq problems)                problems
                         (not (manifest/valid-id? id)) [(str "registry id " (pr-str id) " must be lowercase words separated by hyphens")]
                         (contains? included-ids id)   [(str "registry id " id " is listed twice")]
                         (nil? parsed)                 [(str manifest-path " is missing")]
                         (::error parsed)              [(str manifest-path " can't be read: " (::error parsed))]
                         :else
                         (let [manifest-problems (manifest/get-problems parsed id)]
                           (if (seq manifest-problems)
                             manifest-problems
                             (vec (concat (get-file-problems id files core-files)
                                          (get-translation-problems id files)
                                          (get-entry-problems parsed files)
                                          (get-override-problems parsed files core-files hashes)))))))]
    (cond-> checked
      (and (= hashes :warn) (empty? (:problems checked)))
      (assoc :warnings (vec (get-stale-hash-warnings parsed core-files))))))

(defn- leave-out-unmet-requires
  "Leaves out every experiment that requires one that is not in the
  build, until none is left to leave out."
  [checked]
  (let [included-ids (into #{} (comp (filter (comp empty? :problems)) (map :id)) checked)
        next         (mapv (fn [{:keys [problems manifest] :as experiment}]
                             (let [missing (remove included-ids (:requires manifest))]
                               (if (or (seq problems) (empty? missing))
                                 experiment
                                 (assoc experiment :problems
                                        (mapv #(str "it requires " % ", which is not in the build") missing)))))
                           checked)]
    (if (= next checked)
      checked
      (recur next))))

(defn- check-experiments
  [experiments core-files hashes]
  (->> experiments
       (reduce (fn [checked experiment]
                 (let [included-ids (into #{} (comp (filter (comp empty? :problems)) (map :id)) checked)]
                   (conj checked (check-experiment experiment core-files included-ids hashes))))
               [])
       (leave-out-unmet-requires)))

(defn- get-translations
  [core-files experiments]
  (let [paths (into (sorted-set)
                    (comp (mapcat (comp keys :files)) (filter translation?))
                    experiments)]
    (into {}
          (map (fn [path]
                 [path (->> experiments
                            (keep #(get-in % [:files path]))
                            (map to-text)
                            (reduce po/append-entries (to-text (get core-files path)))
                            (to-bytes))]))
          paths)))

(defn- get-overridden
  "Returns core's files rewritten for the overrides of the `included`
  experiments, chained in registry order."
  [core-files included]
  (let [targets (reduce (fn [targets {:keys [id manifest]}]
                          (reduce (fn [targets {:keys [target with]}]
                                    (update-in targets
                                               [(get-target-path target)
                                                (:name (manifest/parse-qualified-name target))]
                                               (fnil conj [])
                                               [id with]))
                                  targets
                                  (:overrides manifest)))
                        {}
                        included)]
    (into {}
          (map (fn [[path by-name]]
                 (let [text (to-text (get core-files path))]
                   [path (->> (sort-by key by-name)
                              (mapv (fn [[var-name overrides]]
                                      {:name      var-name
                                       :kind      (:kind (override/inspect text var-name))
                                       :overrides overrides}))
                              (override/apply-overrides text)
                              (to-bytes))])))
          targets)))

(defn- get-generated
  [manifests]
  (into {codegen/installed-path (to-bytes (codegen/generate-installed manifests))}
        (map (fn [area]
               [(codegen/get-registry-path area)
                (to-bytes (codegen/generate-registry area manifests))]))
        manifest/areas))

(defn- weave*
  [core-files experiments hashes]
  (let [checked   (check-experiments experiments core-files hashes)
        included  (filterv (comp empty? :problems) checked)
        excluded  (filterv (comp seq :problems) checked)
        sources   (for [{:keys [files]} included
                        [path data]     files
                        :when (str/starts-with? path "frontend/src/")]
                    [path data])]
    {:files    (-> (into (sorted-map) core-files)
                   (into sources)
                   (merge (get-overridden core-files included)
                          (get-translations core-files included)
                          (get-generated (mapv :manifest included))))
     :included (mapv :id included)
     :excluded (mapv #(select-keys % [:id :problems]) excluded)
     :warnings (into []
                     (keep (fn [{:keys [id warnings]}]
                             (when (seq warnings)
                               {:id id :warnings warnings})))
                     included)}))

(defn weave
  "Returns the woven tree as `{:files :included :excluded :warnings}`.

  `core-files` maps core's paths under `core-paths` to their content;
  `experiments` are `{:id :files}` maps in registry order, with paths
  relative to each experiment's repository, and may carry `:problems`
  found while reading them. `:files` is a sorted map of the woven
  files, `:included` the ids woven in, and `:excluded` the
  `{:id :problems}` of those left out.

  With `:hashes :warn` in `options`, an override whose core form
  changed is still woven and reported in `:warnings` as
  `{:id :warnings}`: the developer tool uses it so editing core doesn't
  drop the experiments being developed. Builds keep `:strict`, the
  default."
  ([core-files experiments]
   (weave core-files experiments {}))
  ([core-files experiments {:keys [hashes] :or {hashes :strict}}]
   (weave* core-files experiments hashes)))
