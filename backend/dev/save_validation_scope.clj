;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-scope
  "Development-only dependency selection for strict saves."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.validate :as val]
   [app.common.types.component :as ctk]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid]
   [app.features.fdata :as fdata]
   [app.util.pointer-map :as pmap]
   [clojure.set :as set]
   [save-validation-d :as d]
   [save-validation-delta :as delta]
   [save-validation-extended :as ext]
   [save-validation-incremental :as incv]))

;; An inventory, not a substitute for the checks. A new code or branch
;; requires reviewing the readers in save-incremental-validation.md.
(def findings
  {:tree #{:root-not-found :parent-not-found :child-not-in-parent
           :duplicated-children :child-not-found :invalid-parent}
   :frame #{:frame-not-found :invalid-frame}
   :geometry #{:invalid-geometry}
   :touched #{:invalid-text-touched}
   :slots #{:component-duplicate-slot :duplicate-slot :misplaced-slot :missing-slot}
   :role #{:component-not-main :component-main-external :component-not-found
           :invalid-main-instance-id :invalid-main-instance-page :invalid-main-instance-name
           :invalid-main-instance :component-main :should-be-component-root
           :should-not-be-component-root :instance-head-not-frame :root-main-not-allowed
           :nested-main-not-allowed :root-copy-not-allowed :nested-copy-not-allowed
           :not-head-main-not-allowed :not-head-copy-not-allowed :not-component-not-allowed}
   :references #{:ref-shape-not-found :ref-shape-is-head :ref-shape-is-not-head
                 :shape-ref-in-main :component-id-mismatch :shape-ref-cycle}
   :components #{:component-nil-objects-not-allowed :non-deleted-component-cannot-have-objects
                 :component-main-not-found}
   :variants #{:main-instance-not-a-variant :variant-container-child-not-main
               :main-instance-invalid-variant-id :invalid-variant-properties :variant-not-main
               :parent-not-variant :variant-container-bad-name :variant-main-bad-name
               :variant-main-bad-variant-name :variant-component-bad-name
               :variant-component-bad-id :variant-main-outside-board}
   :full-file-only #{:missing-tokens-status}})

(defn selection
  [changes]
  (let [{:keys [page-ids component-ids]} (#'val/extract-affected-ids changes)]
    {:pages page-ids :components component-ids :schema (#'val/touched-page-ids changes)}))

(defn visit-order
  [data {:keys [pages components]}]
  (letfn [(selected [entries ids]
            (reduce-kv (fn [acc id value]
                         (cond-> acc (and (ids id) (some? value)) (conj id)))
                       [] entries))]
    {:pages (selected (:pages-index data) pages)
     :components (if (seq components) (selected (:components data) components) [])}))

(defn- reader
  [attr]
  (case attr
    (:opacity :fills :strokes :shadow :blend-mode :hidden :blocked
              :content :position-data :token-values :rotation :transform
              :transform-inverse :flip-x :flip-y :svg-viewbox :applied-tokens
              :layout :layout-grid-dir :layout-grid-cells :layout-grid-rows
              :layout-grid-columns :layout-gap :layout-padding :layout-item-h-sizing
              :layout-item-v-sizing :layout-item-margin :plugin-data) :schema
    (:x :y :width :height :selrect :points) :geometry
    :name :name
    :touched :touched
    (:shapes :parent-id :frame-id) :tree
    (:id :type :component-id :component-file :main-instance :component-root
         :shape-ref :variant-id :variant-name :is-variant-container) :context
    :unknown))

(defn obligations
  "Seed the work for a single container. Only :schema is unconditional.
  The executor must cover every other reader or decline the entire batch."
  [modified]
  (reduce-kv (fn [work id attrs]
               (reduce (fn [work attr]
                         (update work (reader attr) (fnil conj #{}) id))
                       work attrs))
             {:schema (set (keys modified))} modified))

(defn bounded?
  [changes]
  (and (<= 1 (count changes) 1024)
       (every? #(or (not= :mod-obj (:type %))
                    (<= 1 (count (:operations %)) 32))
               changes)))

(defn- ordinary-name?
  [shape]
  (not-any? #(some? (get shape %))
            [:component-id :main-instance :variant-id :variant-name :is-variant-container]))

(defn- ordinary-path?
  [objects start seen]
  (loop [id start path #{}]
    (and (uuid? id) (< (count path) 64) (not (path id))
         (<= (count (vswap! seen conj id)) 1024)
         (let [shape (get objects id)]
           (and (= id (:id shape)) (ordinary-name? shape)
                (not-any? #(some? (get shape %)) [:component-file :component-root :shape-ref])
                (not-any? ctk/swap-slot? (:touched shape))
                (if (= id uuid/zero)
                  (and (= :frame (:type shape)) (= id (:parent-id shape) (:frame-id shape)))
                  (recur (:parent-id shape) (conj path id))))))))

(defn- child-ids
  [shape]
  (let [ids (:shapes shape)]
    (when (or (nil? ids) (and (vector? ids) (<= (count ids) 4096)))
      (let [children (set ids)]
        (when (= (count children) (count ids))
          children)))))

(defn- accounted?
  "Each lost or gained forward edge must have the matching backlink
  change. Conversely, each backlink change must edit the parent's list.
  Intact edges inherit reciprocity from the certified tree."
  [from to nodes id children next-children]
  (let [parent (:parent-id (get from id))]
    (and (every? (fn [child]
                   (and (nodes child)
                        (= id (:parent-id (get from child)))
                        (not= id (:parent-id (get to child)))))
                 (set/difference children next-children))
         (or (nil? parent)
             (= parent (:parent-id (get to id)))
             (and (nodes parent)
                  (some #{id} (:shapes (get from parent)))
                  (not (some #{id} (:shapes (get to parent)))))))))

(defn tree?
  [old objects nodes seen]
  (every?
   (fn [id]
     (let [a (get old id)
           b (get objects id)]
       (and (or a b)
            (or (not= id uuid/zero) (and a b))
            (or (nil? a) (ordinary-path? old id seen))
            (or (nil? b) (ordinary-path? objects id seen))
            (let [left  (child-ids a)
                  right (child-ids b)]
              (and left right
                   (accounted? old objects nodes id left right)
                   (accounted? objects old nodes id right left)
                   ;; A non-frame passes its frame to *all* its children.
                   ;; A child that did not move must not retain a stale ID.
                   (or (= :frame (:type b)) (= (:frame-id a) (:frame-id b))
                       (every? nodes right)))))))
   nodes))

(defn- conforms?
  [check value]
  (try
    (check value)
    true
    (catch clojure.lang.ExceptionInfo cause
      (if (= :data-validation (:code (ex-data cause))) false (throw cause)))))

(defn- valid-envelope?
  [id page]
  (and (uuid? id) (= id (:id page)) (omap/objects-map? (:objects page))
       (conforms? ctp/check-page (assoc (into {} page) :objects {}))))

(defn- valid-page?
  [before file page-id {:keys [modified added removed fields]} tree budget]
  (let [page    (get-in file [:data :pages-index page-id])
        objects (:objects page)
        work    (obligations modified)
        nodes   (into (into (set added) removed) (:tree work))
        seen    (volatile! #{})
        errors  (volatile! [])]
    (and (or (empty? fields) (valid-envelope? page-id page))
         (every? #{:schema :geometry :name :tree} (keys work))
         (or (empty? nodes)
             (and tree
                  (tree? (get-in before [:data :pages-index page-id :objects]) objects nodes seen)
                  (<= (vswap! budget + (count @seen)) 1024)))
         (every? #(ordinary-name? (get objects %)) (:name work))
         (with-bindings {#'val/*errors* errors}
           (doseq [id (into (set added) (:geometry work))]
             (#'val/check-geometry (get objects id) file page))
           (doseq [id (remove (set removed) nodes)]
             (#'val/check-frame (get objects id) file page))
           (empty? @errors))
         (#'incv/valid-local-schema? objects (into (:schema work) added)))))

(defn- covered?
  [before after {:keys [pages schema] :as scope}]
  (let [effect (delta/detect-batch (:data before) (:data after))
        budget (volatile! 0)]
    (and (= :delta (:mode effect))
         (= (inc (:revn before)) (:revn after))
         (= (dissoc before :data :revn) (dissoc after :data :revn))
         (= (visit-order (:data before) scope) (visit-order (:data after) scope))
         (empty? (:components effect))
         (every? #{:options :tokens-lib :tokens-status :own-tokens-status :tokens-source} (:file effect))
         (or (empty? (:file effect))
             (conforms? ctf/check-file-data (update (:data after) :pages-index select-keys #{})))
         (every? (fn [[id diff]]
                   (and (schema id) (valid-page? before after id diff (pages id) budget)))
                 (:pages effect)))))

(defn- get-stamp
  [cfg {:keys [id data features] :as file} {:keys [schema pages] :as scope}]
  (let [index (:pages-index data)]
    (when (and (= id (:id data)) (contains? features "components/v2")
               (seq schema) (set/subset? pages schema)
               (every? #(and (uuid? %) (pmap/pointer-map? (get index %))) schema))
      (when-let [storage (#'d/get-storage cfg file)]
        (merge (select-keys file [:id :revn :vern :version :features])
               storage
               {:scope scope :rules :incremental-scope-v1
                :fragments (into {} (map (fn [k] [k (pmap/get-id (get index k))])) schema)
                :order (visit-order data scope)})))))

(defn- get-base
  [cfg file scope]
  (when-let [digest (::ext/input-digest cfg)]
    (let [stamp (get-stamp cfg file scope)]
      (when (= digest (:main stamp)) stamp))))

(defn- decide
  [proof initial cfg before after libs]
  (fdata/with-untracked
    (let [scope (:scope initial)]
      (cond
        (not (and initial (= 1 (count libs)) (identical? before (get libs (:id before)))
                  (empty? (:media-refs @cpc/*state*))
                  (= initial (get-base cfg before scope)))) :ineligible
        (nil? proof) :new
        (not= initial (dissoc proof :tree)) :stale
        (not (true? (:tree proof))) :ineligible
        (covered? before after scope) :both
        :else :effect))))

(defn hooks
  [bindings proof issued path]
  (let [initial (volatile! nil)
        admit   (fn [cfg file changes _]
                  (when (and (bounded? changes) (not-any? pmap/loaded? (#'ext/get-pointers file)))
                    (let [scope (selection changes)]
                      (when (and (some? (:schema scope))
                                 (every? (:schema scope) (keep :page-id changes)))
                        (vreset! initial (get-base cfg file scope))))))
        defer?  #(and (true? (:tree proof)) (= @initial (dissoc proof :tree)))
        select  (fn [cfg before after libs _] (decide proof @initial cfg before after libs))
        renew   (fn [cfg file scope result]
                  (when (:written result)
                    (when-let [stamp (get-stamp cfg file scope)]
                      (when (and (#'ext/consistent-dependencies? @initial stamp file)
                                 (or (= :both @path)
                                     (every? #(#'ext/certified-tree? file %) (:pages scope))))
                        (assoc stamp :tree true)))))]
    (ext/guarded-hooks bindings issued path admit defer? select renew selection)))
