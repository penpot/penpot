;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

;; Discovery loads each scene and its transitive requires, including any
;; colocated operation functions.
;; Keep this entire import subgraph safe for Node.

(ns benches.render-wasm.cases
  "Case collection for the renderer benchmarks.

  Loading this namespace registers the scene namespaces listed here. The require
  list is the discovery manifest for case collection.

  NOTE: Nothing here should import browser or renderer code, so the Node runner
  and offline reports load scenes without requiring a browser.

  Usage:

    (cases/collect-cases {:master-seed 42})
    ;; =>
    [{:id :rects/load
      :scene :rects
      :scene-description \"Seeded rectangles with translucent fills and centered strokes\"
      :scene-seed 2602546180
      :params {:count 1000 :width 1920 :height 1080 :min-size 20 :max-size 100}
      :view {:scale 1 :x 0 :y 0}
      :context :fresh
      :preparation {:render :none}}
     {:id :rects/pan ...}
     {:id :rects/zoom ...}]"
  (:require
   [app.common.data :as d]
   [app.common.schema :as sm]
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.random :as random]
   benches.render-wasm.scenes.flex
   benches.render-wasm.scenes.groups
   benches.render-wasm.scenes.large-board
   benches.render-wasm.scenes.masks
   benches.render-wasm.scenes.mosaics
   benches.render-wasm.scenes.paths
   benches.render-wasm.scenes.plus
   benches.render-wasm.scenes.rects
   benches.render-wasm.scenes.swatch-page
   benches.render-wasm.scenes.texts
   [clojure.string :as str]))

(defn- check-master-seed!
  "Collection requires an integer master seed in [0, 2^32)."
  [seed]
  (when-not (random/seed? seed)
    (throw (ex-info "case collection requires an integer master seed in [0, 2^32)"
                    {:type ::invalid-master-seed
                     :seed seed}))))

(defn- as-invalid-case!
  "Runs `thunk`, translating core case-validation failures into this
  namespace's ::invalid-case so `collect-cases` has a single error
  contract. Duplicate declarations, unknown scenes and invalid scenes have
  their own types."
  [thunk]
  (try
    (thunk)
    (catch :default cause
      (let [data (ex-data cause)]
        (if (contains? #{::decl/invalid-case ::decl/non-serializable-case} (:type data))
          (throw (ex-info (ex-message cause)
                          (assoc data :type ::invalid-case)
                          cause))
          (throw cause))))))

(defn- check-params!
  "Validates case params against the scene's closed schema."
  [case-id scene-id schema params]
  (when-not (sm/validate schema params)
    (throw (ex-info (str "invalid params for case " case-id)
                    {:type ::invalid-case
                     :id case-id
                     :scene scene-id
                     ::sm/explain (sm/explain schema params)}))))

(defn- validate-case!
  "Validates a registered case entry against its scene: unknown scene,
  case-namespace mismatch, declaration schema and closed params."
  [{:keys [id scene params] :as registered} scene-by-id]
  (let [entry (get scene-by-id scene)]
    (when (nil? entry)
      (throw (ex-info (str "case " id " names an unknown scene: " scene)
                      {:type ::unknown-scene
                       :id id
                       :scene scene})))
    (when-not (= (name scene) (namespace id))
      (throw (ex-info (str "case id " id " is not namespaced by its scene: " scene)
                      {:type ::invalid-case
                       :id id
                       :scene scene})))
    (as-invalid-case! #(decl/check-registered-case! registered))
    (check-params! id scene (:params-schema entry) params)
    registered))

(defn- describe-case
  "Projects a validated case to its collected descriptor: scene description
  and seed attached, internal keys stripped, transit wire checked."
  [master-seed registered scene-entry]
  (let [projected (-> (decl/project-case registered)
                      (assoc :scene-description (:description scene-entry)
                             :scene-seed (decl/derive-seed master-seed
                                                           (:scene registered)
                                                           (:params registered))))]
    (as-invalid-case! #(decl/check-collected-case projected))))

(defn- format-location
  [{:keys [ns] :as entry}]
  (let [{:keys [file line column]} (:source (meta entry))]
    (str (or file ns)
         (when line (str ":" line))
         (when column (str ":" column)))))

(defn- check-duplicates
  [entries kind error-type]
  (let [groups (group-by :id entries)]
    (when-let [duplicates (some (fn [{:keys [id]}]
                                  (let [group (get groups id)]
                                    (when (< 1 (count group)) group)))
                                entries)]
      (let [id        (:id (first duplicates))
            locations (mapv format-location duplicates)]
        (throw (ex-info (str "duplicate " kind " id: " id)
                        {:type error-type :id id :locations locations}))))))

(defn- select-cases
  [cases {:keys [filter case-ids]}]
  (cond
    (seq case-ids)
    (let [by-id (d/index-by :id cases)]
      (mapv (fn [id]
              (or (get by-id (keyword id))
                  (throw (ex-info (str "Unknown benchmark case: " id)
                                  {:type ::unknown-case :case-id id}))))
            case-ids))

    (str/blank? filter) cases
    :else (filterv #(str/includes? (str (:id %)) filter) cases)))

(defn- collect
  [{:keys [master-seed] :as options}]
  (check-master-seed! master-seed)
  (let [scenes        (decl/scenes)
        registrations (decl/cases)]
    (check-duplicates scenes "scene" ::decl/duplicate-scene)
    (check-duplicates registrations "case" ::decl/duplicate-case)
    (doseq [scene scenes]
      (decl/check-registered-scene! scene))
    (let [scene-by-id (d/index-by :id scenes)
          cases       (mapv #(validate-case! % scene-by-id) registrations)]
      {:scenes scenes
       :cases  (mapv (fn [{:keys [description scene] :as entry}]
                       {:descriptor (describe-case master-seed entry (get scene-by-id scene))
                        :description description})
                     (select-cases cases options))})))

(defn collect-cases
  "Selected benchmark cases as plain data.
  Validates all declarations, then selects by substring (`:filter`) or
  exact IDs in request order (`:case-ids`). An empty selection throws ::no-cases."
  [{:keys [filter] :as options}]
  (let [cases (:cases (collect options))]
    (when (empty? cases)
      (throw (ex-info "no benchmark cases match the selection"
                      {:type ::no-cases :filter filter})))
    (mapv :descriptor cases)))

(defn collect-catalog
  "Returns all registered scenes and their cases with descriptions.
  Validates declarations and their descriptors using the supplied master seed."
  [options]
  (let [{:keys [scenes cases]} (collect (select-keys options [:master-seed]))
        by-scene (group-by #(get-in % [:descriptor :scene]) cases)]
    (mapv (fn [{:keys [id description]}]
            {:id id
             :description description
             :cases (mapv (fn [{:keys [descriptor description]}]
                            {:id (:id descriptor) :description description})
                          (get by-scene id))})
          scenes)))
