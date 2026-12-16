;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-scope
  "Development-only dependency selection for strict saves."
  (:require
   [app.binfile.common :as bfc]
   [app.common.files.changes :as cpc]
   [app.common.files.validate :as val]
   [app.common.time :as ct]
   [app.common.types.component :as ctk]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid]
   [app.features.fdata :as fdata]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [clojure.core.protocols :as cp]
   [clojure.set :as set]
   [save-validation-d :as d]
   [save-validation-delta :as delta]
   [save-validation-experiment :as exp]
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

(defn- slot-free?
  [shape]
  (every? #(and (keyword? %) (not (ctk/swap-slot? %))) (:touched shape)))

(defn- flat?
  [objects children]
  (every? (fn [id]
            (let [shape (get objects id)]
              (and (= id (:id shape)) (empty? (:shapes shape)) (ordinary-name? shape))))
          children))

(defn- copy-order?
  "A top-level copy cannot itself be a lookup root on a certified tree.
  Bound both sides before check-shape can search the live main. No nested
  heads, fallback searches, variant state or deleted objects in this path."
  [file page old nodes modified budget]
  (when (= 1 (count nodes))
    (let [id        (first nodes)
          objects   (:objects page)
          head      (get objects id)
          component (get-in file [:data :components (:component-id head)])]
      (and (= #{:shapes} (get modified id))
           (ctk/instance-root? head) (:shape-ref head) (not (:main-instance head))
           (= uuid/zero (:parent-id head)) (= (:id file) (:component-file head))
           (not (ctk/is-variant? head)) (not (ctk/is-variant-container? head))
           (= (:id page) (:main-instance-page component)) (not (:deleted component))
           (let [main     (get objects (:main-instance-id component))
                 source   (child-ids main)
                 children (child-ids head)]
             (and (:main-instance main) source children
                  (= children (child-ids (get old id)))
                  (<= (vswap! budget + 3 (count children) (count source)) 1024)
                  (flat? objects children) (flat? objects source)))))))

(defn- preserves-order?
  "After tree? proves ordinary paths and reciprocal edges, only leaves
  may enter or leave a parent. All retained branches keep their order,
  so the same variant boards encounter the same per-pass state."
  [old objects nodes]
  (let [changed (into #{} (filter #(not= (:parent-id (get old %))
                                         (:parent-id (get objects %)))) nodes)
        retained (fn [index id] (remove changed (:shapes (get index id))))]
    (and (every? #(and (empty? (:shapes (get old %))) (empty? (:shapes (get objects %)))) changed)
         (every? #(= (retained old %) (retained objects %)) nodes))))

(defn- check-structure
  [file page libs old nodes {:keys [modified removed]} tree budget]
  (let [objects (:objects page)
        seen    (volatile! #{})]
    (cond
      (empty? nodes) true
      (nil? tree) false
      (tree? old objects nodes seen)
      (when (and (<= (vswap! budget + (count @seen)) 1024)
                 (or (= :ordinary tree) (preserves-order? old objects nodes)))
        (doseq [id (remove (set removed) nodes)]
          (#'val/check-frame (get objects id) file page))
        true)

      (and (= :ordinary tree) (copy-order? file page old nodes modified budget))
      (do (#'val/check-shape (first nodes) file page libs) true))))

(defn- valid-page?
  [before file libs page-id {:keys [modified added removed fields] :as diff} tree budget]
  (let [page    (get-in file [:data :pages-index page-id])
        objects (:objects page)
        old     (get-in before [:data :pages-index page-id :objects])
        work    (obligations modified)
        nodes   (into (into (set added) removed) (:tree work))
        errors  (volatile! [])]
    (and (or (empty? fields) (valid-envelope? page-id page))
         (every? #{:schema :geometry :name :tree :touched} (keys work))
         (#'incv/valid-local-schema? objects (into (:schema work) added))
         (every? #(ordinary-name? (get objects %)) (:name work))
         (every? #(and (slot-free? (get old %)) (slot-free? (get objects %))) (:touched work))
         (with-bindings {#'val/*errors* errors
                         #'val/*ref-shape-cache* (volatile! {})
                         #'val/*children-sets* nil}
           (doseq [id (:touched work)]
             (#'val/check-valid-touched (get objects id) file page))
           (doseq [id (into (set added) (:geometry work))]
             (#'val/check-geometry (get objects id) file page))
           (and (check-structure file page libs old nodes diff tree budget)
                (empty? @errors))))))

(defn- timestamps?
  [data components]
  (every? (fn [[id fields]]
            (and (every? #{:modified-at} fields)
                 (ct/inst? (get-in data [:components id :modified-at]))))
          components))

(defn- covered?
  [before after libs {:keys [pages schema components] :as scope} {:keys [variants library-reads]}]
  (let [effect (delta/detect-batch (:data before) (:data after))
        budget (volatile! 0)]
    (and (= :delta (:mode effect))
         (= (inc (:revn before)) (:revn after))
         (= (dissoc before :data :revn) (dissoc after :data :revn))
         (= (visit-order (:data before) scope) (visit-order (:data after) scope))
         (timestamps? (:data after) (:components effect))
         (every? #{:options :tokens-lib :tokens-status :own-tokens-status :tokens-source} (:file effect))
         (or (empty? (:file effect))
             (conforms? ctf/check-file-data (update (:data after) :pages-index select-keys #{})))
         (with-bindings {#'val/*checked-variant-component-ids* (volatile! #{})}
           (every? (fn [[id diff]]
                     ;; A selected record may consult page membership for
                     ;; a board held only in deleted component objects.
                     ;; Replaying library reads requires the same copy walk.
                     (let [tree (when (and (pages id) (empty? components) (empty? library-reads))
                                  (if variants :ordered :ordinary))]
                       (and (schema id) (valid-page? before after libs id diff tree budget))))
                   (:pages effect))))))

(defn- get-stamp
  [cfg {:keys [id data features] :as file} {:keys [schema pages] :as scope}]
  (let [index (:pages-index data)]
    (when (and (= id (:id data)) (contains? features "components/v2")
               (seq schema) (set/subset? pages schema)
               (every? #(and (uuid? %) (pmap/pointer-map? (get index %))) schema))
      (when-let [storage (d/get-local-storage cfg file)]
        (merge (select-keys file [:id :revn :vern :version :features])
               storage
               {:scope scope :rules :incremental-scope-v3
                :fragments (into {} (map (fn [k] [k (pmap/get-id (get index k))])) schema)
                :order (visit-order data scope)})))))

(defn- get-base
  [cfg file scope]
  (when-let [digest (::ext/input-digest cfg)]
    (let [stamp (get-stamp cfg file scope)]
      (when (= digest (:main stamp)) stamp))))

(def ^:private fact-keys [:tree :variants :absent-libraries :library-reads])

(defn- observe-reads
  "Hash the bytes delivered to the validator, not a later database
  snapshot. A nil fragment denotes the library's main row. Only replay
  needs the identity of the current byte array, never the proof."
  [consumer reads run & [fragment-bytes]]
  (let [resolve fdata/resolve-file-data
        thread  (Thread/currentThread)]
    (with-redefs [fdata/resolve-file-data
                  (fn [cfg row]
                    (let [{:keys [file-id id backend data] :as file} (resolve cfg row)
                          owner (or file-id id)]
                      (when (and (identical? thread (Thread/currentThread))
                                 (not= consumer owner) @reads)
                        (if (and (= "db" backend) (bytes? data) (< (count @reads) 64))
                          (do
                            (vswap! reads conj [owner (when file-id id) (#'exp/digest data)])
                            (when (and fragment-bytes file-id)
                              (vreset! fragment-bytes data)))
                          (vreset! reads nil)))
                      file))]
      (run))))

(defn- complete-reads?
  [reads active]
  ;; A cached main from outside this pass, a second lazy load, or a
  ;; fragment without its owning main cannot establish a single input.
  (and (vector? reads)
       (loop [rows (seq reads) seen #{}]
         (if-let [[owner fragment] (first rows)]
           (and (contains? active owner)
                (not (contains? seen [owner fragment]))
                (or (nil? fragment) (contains? seen [owner nil]))
                (recur (next rows) (conj seen [owner fragment])))
           (every? #(contains? seen [% nil]) active)))))

(def ^:dynamic *decode-fragments*
  "Replay the original v3 control in the isolated comparison."
  false)

(defn- check-fragment
  "Call the bound loader directly, never through a PointerMap. Its result
  is discarded, so a match cannot populate a pointer with a placeholder."
  [[owner fragment :as expected] reads fragment-bytes]
  (let [decode blob/decode
        thread (Thread/currentThread)]
    (vreset! fragment-bytes nil)
    (with-redefs [blob/decode
                  (fn [data & opts]
                    (if (and (identical? thread (Thread/currentThread))
                             (empty? opts) (some? data) (identical? data @fragment-bytes)
                             (= [expected] @reads))
                      true
                      (apply decode data opts)))]
      (pmap/*load-fn* owner fragment))))

(defn- confirm-reads
  [{:keys [id library-reads]} libs]
  (or (empty? library-reads)
      (fdata/with-untracked
        (let [reads          (volatile! [])
              fragment-bytes (when-not *decode-fragments* (volatile! nil))]
          (observe-reads
           id reads
           #(every? (fn [[owner fragment :as expected]]
                      ;; Stop on the first difference: the next fragment
                      ;; might no longer be reachable from this main.
                      (vreset! reads [])
                      (and (cond
                             (nil? fragment) (get libs owner)
                             fragment-bytes (check-fragment expected reads fragment-bytes)
                             :else (pmap/*load-fn* owner fragment))
                           (= [expected] @reads)))
                    library-reads)
           fragment-bytes)))))

(defn- matches?
  [stamp {:keys [absent-libraries library-reads] :as proof} libs]
  (and (true? (:tree proof)) (boolean? (:variants proof)) (some? libs)
       (= stamp (apply dissoc proof fact-keys))
       ;; Membership does not materialize lazy values. Do not enumerate libs.
       (set? absent-libraries) (not-any? #(contains? libs %) absent-libraries)
       (vector? library-reads) (every? #(contains? libs (first %)) library-reads)))

(defn- decide
  [proof initial cfg before after libs]
  (fdata/with-untracked
    (let [scope (:scope initial)]
      (cond
        (not (and initial (identical? before (get libs (:id before)))
                  (empty? (:media-refs @cpc/*state*))
                  (= initial (get-base cfg before scope)))) :ineligible
        (nil? proof) :new
        (not (matches? initial proof libs)) :stale
        (covered? before after libs scope proof) :both
        :else :effect))))

(defn- get-facts
  [file pages libs reads]
  (if-not (every? #(#'ext/certified-tree? file %) pages)
    {:reason :tree}
    (let [cached  (fn [id] (vals (:cache (cp/datafy (get-in file [:data :pages-index id :objects])))))
          foreign (into #{} (comp (mapcat cached) (keep :component-file) (remove #{(:id file)})) pages)
          active  (into #{} (filter #(contains? libs %)) foreign)]
      (if (and (some? libs) (complete-reads? reads active))
        {:tree true :absent-libraries (set/difference foreign active) :library-reads reads
         :variants (boolean (some #(or (ctk/is-variant? %) (ctk/is-variant-container? %))
                                  (mapcat cached pages)))}
        {:reason :external}))))

(defn hooks
  [bindings proof issued path]
  (let [initial (volatile! nil)
        libs    (volatile! nil)
        reads   (volatile! [])
        check   (get bindings #'val/validate-file-affected! val/validate-file-affected!)
        observe (fn [file libraries changes]
                  (if (#{:new :stale} @path)
                    (observe-reads (:id file) reads #(check file libraries changes))
                    (check file libraries changes)))
        resolve (get bindings #'bfc/get-resolved-file-libraries bfc/get-resolved-file-libraries)
        capture (fn [cfg file] (vreset! libs (resolve cfg file)))
        admit   (fn [cfg file changes _]
                  (when (and (bounded? changes) (not-any? pmap/loaded? (#'ext/get-pointers file)))
                    (let [scope (selection changes)]
                      (when (and (some? (:schema scope))
                                 (every? (:schema scope) (keep :page-id changes)))
                        (vreset! initial (get-base cfg file scope))))))
        defer?  #(matches? @initial proof @libs)
        select  (fn [cfg before after resolved _]
                  (vreset! libs resolved)
                  (decide proof @initial cfg before after resolved))
        renew   (fn [cfg file scope result]
                  (when (:written result)
                    (when-let [stamp (get-stamp cfg file scope)]
                      (when (#'ext/consistent-dependencies? @initial stamp file)
                        (let [facts (if (= :both @path)
                                      (select-keys proof fact-keys)
                                      (get-facts file (:pages scope) @libs @reads))]
                          (when (:tree facts)
                            (merge stamp facts)))))))]
    (ext/guarded-hooks (assoc bindings
                              #'bfc/get-resolved-file-libraries capture
                              #'val/validate-file-affected! observe)
                       issued path admit defer? select renew selection
                       #(confirm-reads proof %))))
