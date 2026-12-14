;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-incremental
  "Experimental first-attempt checks. No cross-request shape cache."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.helpers :as cfh]
   [app.common.files.validate :as val]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.features.fdata :as fdata]
   [clojure.core.protocols :as cp]
   [save-validation-d :as d]
   [save-validation-delta :as delta]))

(defn- get-evidence
  [cfg file page-id]
  (when-let [stamp (d/get-evidence cfg file page-id false)]
    (assoc stamp :rules :incremental-v3)))

(defn- ordinary-page?
  "Only at acquisition, inspect the cache populated by strict validation.
  build-children-sets uses internal IDs, not map keys. An alias can hide a
  second inbound edge even on a page that passed both checks."
  [objects]
  (when (omap/objects-map? objects)
    (let [{:keys [data cache]} (cp/datafy objects)]
      (reduce-kv (fn [_ id _]
                   (let [shape (get cache id)]
                     (if (and (uuid? id) (= id (:id shape))
                              (not-any? #(some? (get shape %))
                                        [:component-id :component-file :component-root :main-instance :shape-ref
                                         :variant-id :variant-name :is-variant-container]))
                       true
                       (reduced false))))
                 true data))))

(defn- supported-change?
  [page-id multiple {:keys [id type operations] :as change}]
  (and (= :mod-obj type)
       (= #{:type :id :page-id :operations} (set (keys change)))
       (= page-id (:page-id change))
       (uuid? id) (not= uuid/zero id)
       (= 1 (count operations))
       (let [{:keys [attr val] :as op} (first operations)]
         (and (= :set (:type op))
              (contains? op :val)
              (every? #{:type :attr :val :ignore-touched :ignore-geometry} (keys op))
              (every? boolean? (vals (select-keys op [:ignore-touched :ignore-geometry])))
              (case attr
                :name (string? val)
                :opacity (and (not multiple) (or (nil? val) (number? val)))
                false)))))

(defn- get-objects
  [after page-id ids changes]
  (when (and (uuid? page-id)
             (= (count ids) (count changes))
             (empty? (:media-refs @cpc/*state*))
             (every? (partial supported-change? page-id (> (count changes) 1)) changes))
    (let [objects (get-in after [:data :pages-index page-id :objects])]
      (when (every? (fn [id]
                      (let [shape (get objects id)]
                        (and (= id (:id shape))
                             (or (nil? (:shapes shape)) (= [] (:shapes shape)))
                             (d/ordinary-leaf? objects shape))))
                    ids)
        objects))))

(defn- get-modified
  "Require a net effect on every expected ID and no other candidates."
  [before after page-id ids]
  (let [{:keys [mode added removed modified candidates]}
        (delta/detect (:data before) (:data after) page-id)]
    (and (= :delta mode)
         (empty? added) (empty? removed)
         (= candidates (count ids))
         (= ids (set (keys modified)))
         (= (inc (:revn before)) (:revn after))
         (= (dissoc before :data :revn) (dissoc after :data :revn))
         modified)))

(defn- opacity-effect?
  [old shape attrs value]
  ;; A nil setter removes the optional attribute. The processor clears
  ;; existing resolved values but must not introduce a new token map.
  (and (if (nil? value)
         (not (contains? shape :opacity))
         (= value (:opacity shape)))
       (if (contains? old :token-values)
         (and (= {} (:token-values shape))
              (= attrs (cond-> #{:opacity}
                         (seq (:token-values old)) (conj :token-values))))
         (and (not (contains? shape :token-values))
              (= attrs #{:opacity})))))

(defn- exact-effect?
  [before objects modified {:keys [id page-id operations]}]
  (let [{:keys [attr val]} (first operations)
        shape              (get objects id)
        attrs              (get modified id)]
    (case attr
      :name (and (= #{:name} attrs) (= val (:name shape)))
      :opacity (opacity-effect? (get-in before [:data :pages-index page-id :objects id]) shape attrs val))))

(defn- get-child-id
  [ids i]
  (nth ids i))

(defn- bounded-children?
  [ids]
  (and (vector? ids) (<= (count ids) 4096)))

(defn- insertion?
  "The longer vector must contain exactly one extra ID, at the requested
  index if supplied. All other IDs retain their order and prior uniqueness."
  [shorter longer id index]
  (and (bounded-children? shorter)
       (bounded-children? longer)
       (= (inc (count shorter)) (count longer))
       (loop [i 0 found false]
         (if (= i (count longer))
           found
           (let [child (get-child-id longer i)]
             (if (= child id)
               (and (not found) (or (nil? index) (= i index))
                    (recur (inc i) true))
               (let [j (if found (dec i) i)]
                 (and (< j (count shorter))
                      (= child (get-child-id shorter j))
                      (recur (inc i) found)))))))))

(defn- ordinary-path?
  "The page certificate excludes component and variant context. Check the
  group or frame chain, including reciprocal links and effective frames."
  [objects start]
  (loop [id start seen #{}]
    (let [{:keys [parent-id frame-id type] :as node} (get objects id)]
      (and (< (count seen) 64)
           (not (contains? seen id))
           (= id (:id node))
           (#{:group :frame} type)
           (empty? (cfh/collect-shape-media-refs node))
           (if (= uuid/zero id)
             (and (= :frame type) (= uuid/zero parent-id frame-id))
             (let [parent (get objects parent-id)
                   ids    (:shapes parent)]
               (and (bounded-children? ids)
                    (= 1 (count (filter #(= id (get-child-id ids %)) (range (count ids)))))
                    (= frame-id (if (cfh/frame-shape? parent) parent-id (:frame-id parent)))
                    (recur parent-id (conj seen id)))))))))

(defn- get-move-ids
  [before {:keys [page-id shapes parent-id index] :as change}]
  (when (and (every? #{:type :page-id :shapes :parent-id :index} (keys change))
             (uuid? page-id) (vector? shapes) (= 1 (count shapes)) (uuid? (first shapes))
             (or (nil? index) (nat-int? index))
             (empty? (:media-refs @cpc/*state*)))
    (let [id     (first shapes)
          source (get-in before [:data :pages-index page-id :objects id :parent-id])
          ids    [id source parent-id]]
      (when (and (uuid? source) (uuid? parent-id) (not-any? #{uuid/zero} ids) (distinct? id source parent-id))
        (set ids)))))

(defn- move-effect?
  [before objects modified {:keys [page-id shapes parent-id index]}]
  (let [old    (get-in before [:data :pages-index page-id :objects])
        id     (first shapes)
        source (:parent-id (get old id))
        leaf   (get objects id)
        from   (get objects source)
        to     (get objects parent-id)
        prior  (:shapes (get old parent-id))]
    (and (= modified {id #{:parent-id} source #{:shapes} parent-id #{:shapes}})
         (= parent-id (:parent-id leaf))
         (= :rect (:type leaf)) (empty? (:shapes leaf))
         (empty? (cfh/collect-shape-media-refs leaf))
         (= :group (:type from) (:type to))
         (= (:frame-id leaf) (:frame-id from) (:frame-id to))
         (insertion? (:shapes from) (:shapes (get old source)) id nil)
         (vector? prior) (insertion? prior (:shapes to) id (or index (count prior)))
         ;; Only the leaf changed parent. Both groups' paths to the root
         ;; are identical before and after the two list edits.
         (ordinary-path? objects source)
         (ordinary-path? objects parent-id))))

(defn- valid-local-schema?
  "The unchanged file and page fields inherit their checks from the base.
  schema:objects is a UUID-to-schema:shape map. Use the same predicate as
  check-shape without generating a different exception on failure."
  [objects ids]
  (every? (fn [id] (and (uuid? id) (cts/valid-shape? (get objects id)))) ids))

(defn- decide
  [proof mode cfg before after _libs changes]
  (fdata/with-untracked
    (let [change   (first changes)
          page-id  (:page-id change)
          move     (and (= 1 (count changes)) (= :mov-objects (:type change)))
          ids      (if move (get-move-ids before change) (into #{} (map :id) changes))
          objects  (if move
                     (when ids (get-in after [:data :pages-index page-id :objects]))
                     (get-objects after page-id ids changes))
          modified (when objects (get-modified before after page-id ids))
          stamp    (when modified (get-evidence cfg before page-id))
          current  (= stamp (dissoc proof :ordinary-page))]
      (cond
        (not objects) :ineligible
        (not modified) :effect
        (nil? stamp) :unsupported
        (and move current (not (true? (:ordinary-page proof)))) :ineligible
        (and (= :both mode) current (not (valid-local-schema? objects ids))) :schema
        (not (if move
               (move-effect? before objects modified change)
               (every? (partial exact-effect? before objects modified) changes))) :effect
        (nil? proof) :new
        (not current) :stale
        :else mode))))

(defn hooks
  "Select :ref to retain ordinary schema validation or :both to check the
  changed shapes locally. An unproven base must pass both ordinary checks."
  ([bindings proof issued path]
   (hooks bindings proof issued path :ref))
  ([bindings proof issued path mode]
   (when-not (#{:ref :both} mode)
     (throw (ex-info "Unknown incremental validation mode" {:mode mode})))
   (d/attempt-hooks bindings issued path 1024 (partial decide proof mode)
                    (fn [_ file _ changes _]
                      (when (= :ref mode)
                        (val/validate-file-schema-affected! file changes)))
                    (fn [cfg file page-id result]
                      (when (:written result)
                        (when-let [stamp (get-evidence cfg file page-id)]
                          (assoc stamp :ordinary-page
                                 (if (#{:new :stale} @path)
                                   (ordinary-page? (get-in file [:data :pages-index page-id :objects]))
                                   (:ordinary-page proof)))))))))
