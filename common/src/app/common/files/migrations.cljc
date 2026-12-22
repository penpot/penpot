;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.migrations
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.features :as cfeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.comp-processors :as cfcp]
   [app.common.files.defaults :as cfd]
   [app.common.files.helpers :as cfh]
   [app.common.files.swap-slots :as cfss]
   [app.common.files.tokens :as cfo]
   [app.common.files.variant :as cfv]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.text :as gsht]
   [app.common.logging :as l]
   [app.common.logic.collapsed-layout :as clc]
   [app.common.math :as mth]
   [app.common.path-names :as cpn]
   [app.common.schema :as sm]
   [app.common.svg :as csvg]
   [app.common.types.color :as types.color]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.fills :as types.fills]
   [app.common.types.page :as ctp]
   [app.common.types.path :as path]
   [app.common.types.path.segment :as path.segment]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctt]
   [app.common.types.shape.interactions :as ctsi]
   [app.common.types.shape.shadow :as ctss]
   [app.common.types.shape.text :as ctst]
   [app.common.types.text :as types.text]
   [app.common.types.token :as cto]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.variant :as ctv]
   [app.common.uuid :as uuid]
   [clojure.set :as set]
   [cuerdas.core :as str]))

#?(:cljs (l/set-level! :info))

(declare available-migrations)

(def version cfd/version)

(defmulti emit-migration
  "Return the ordered changes for a migration, or an empty vector for a no-op."
  (fn [_data id] id))

(defmethod emit-migration :default
  [_ id]
  (throw (ex-info "missing migration emitter" {:type :internal :code :missing-migration :id id})))

(defn- apply-emitted
  [data changes]
  ;; The next migration can repair links that are still damaged at this step.
  (cond-> (:data (cpc/process-file-changes {:data data} changes :file))
    (meta changes) (vary-meta merge (meta changes))))

(defn migrate-data
  "Apply the emitted Changes of one migration to file data."
  [data id]
  (apply-emitted data (emit-migration data id)))

(defn- emit-container-changes
  [data emit]
  (letfn [(container [key [id {:keys [objects]}]]
            (emit {key id} objects))]
    (-> (into [] (mapcat (partial container :page-id)) (:pages-index data))
        (into (mapcat (partial container :component-id)) (:components data)))))

(defn- install-entry
  [target entries id value]
  (pcb/patch-entry (assoc target :id id)
                   {:op (if (contains? entries id) :replace :create)
                    :value value}))

(defn- replace-objects
  [target objects put]
  (mapv (fn [[id value]] (install-entry target objects id value)) put))

(defn- shape-field-change
  [target id shape fields]
  (let [target (assoc target :id id)]
    (if (map? shape)
      (pcb/patch-entry target (assoc fields :op :modify))
      ;; This slot already exists, even when its historical value is nil.
      (let [value (cond-> (patches/apply-fields {} fields)
                    (:tokens fields) (patches/apply-tokens (:tokens fields)))]
        (pcb/patch-entry target {:op :replace :value value})))))

(defn- root-nil-cleanup
  [data]
  (let [keys (into [] (comp (filter (comp nil? val)) (map key)) data)]
    (when (seq keys)
      (pcb/patch-data {:remove-nil keys}))))

(defn- children-vectorized?
  [k before after]
  (and (= :shapes k) (patches/vectorized? before after)))

(defn- derive-container-objects
  [target before after normalized?]
  (let [changes (patches/derive-objects target before after normalized?)
        delete? #(= :delete (:op %))]
    (into (filterv delete? changes) (remove delete?) changes)))

(defn- container-effect
  [section id before after normalized?]
  (let [target     {:section section :id id}
        old        (:objects before)
        new        (:objects after)
        attributes (patches/diff-fields (dissoc before :objects) (dissoc after :objects))]
    (cond
      (and (map? old) (map? new) (every? keyword? (:remove attributes)))
      (let [object-target (if (= :pages-index section) {:page-id id} {:component-id id})]
        (cond-> (derive-container-objects object-target old new normalized?)
          (seq attributes) (conj (pcb/patch-entry target (assoc attributes :op :modify)))))

      (not= before after)
      [(pcb/patch-entry target {:op :replace :value after})]

      :else [])))

(defn- emit-shape-fields
  [data get-fields]
  (emit-container-changes
   data
   (fn [target objects]
     (keep (fn [[id shape]]
             (when-let [fields (get-fields shape)]
               (shape-field-change target id shape fields)))
           objects))))

(defn- emit-shape-transform
  [data transform]
  (emit-shape-fields data #(not-empty (patches/diff-fields % (transform %)))))

(defn- emit-page-shape-transform
  [data transform]
  (into []
        (mapcat (fn [[page-id page]]
                  (keep (fn [[id shape]]
                          (when-let [fields (not-empty (patches/diff-fields shape (transform page shape)))]
                            (shape-field-change {:page-id page-id} id shape fields)))
                        (:objects page))))
        (:pages-index data)))

(defn- emit-shadow-update
  [data xform]
  (emit-shape-fields data
                     (fn [{:keys [shadow] :as shape}]
                       (when (contains? shape :shadow)
                         (let [result (into [] xform shadow)]
                           (when (or (not (vector? shadow)) (not= result shadow))
                             {:set {:shadow result}}))))))

(defn get-emitted-changes
  "Read the ordered content redo of a migration batch, or nil if the
  runner was not invoked. An empty vector records a batch without content effects."
  [file]
  (::emitted-changes (meta file)))

(defn need-migration?
  [file]
  (or (nil? (:version file))
      (not= cfd/version (:version file))
      (boolean
       (->> (:migrations file #{})
            (set/difference available-migrations)
            (not-empty)))))

(def xf:map-name
  (map :name))

(def ^:private normalize-page-flows-id "0043-normalize-page-flows")

(defn- emit-page-flow-changes
  [data normalize-page]
  (into []
        (keep (fn [[id page]]
                (let [fields (patches/diff-fields (dissoc page :objects)
                                                  (dissoc (normalize-page page) :objects))]
                  (when (seq fields)
                    (pcb/patch-entry {:section :pages-index :id id} (assoc fields :op :modify))))))
        (:pages-index data)))

(defn migrate
  [{:keys [id] :as file} libs]
  (let [pending               (set/difference available-migrations (:migrations file))
        recover-legacy-flows? (contains? pending "legacy-55")
        input                 (cond-> (dissoc (:data file) :libs)
                                (some? libs) (assoc :libs libs))
        apply-step            (fn [[data emitted] changes]
                                [(apply-emitted data changes) (into emitted changes)])
        [data emitted]
        (reduce (fn [[data emitted] migration]
                  (apply-step [data emitted]
                              (if (and recover-legacy-flows? (= migration normalize-page-flows-id))
                                (emit-page-flow-changes data #(ctp/recover-page-flows % true))
                                (emit-migration data migration))))
                [input []]
                pending)
        ;; Legacy-57 can remove pages before flow validation. If only the
        ;; old source is pending, recover it without re-running 0043.
        [data emitted]
        (if (and recover-legacy-flows? (not (contains? pending normalize-page-flows-id)))
          (apply-step [data emitted]
                      (emit-page-flow-changes data
                                              #(if (contains? % :flows) % (ctp/recover-page-flows % true))))
          [data emitted])
        data (-> data
                 (assoc :id id)
                 (dissoc :version :libs)
                 (ctf/check-file-data))]

    (-> file
        (assoc :data data)
        ;; `:migrations` is an ordered set everywhere; keep it that way
        ;; even if a caller hands a plain set.
        (update :migrations #(into (d/ordered-set) (set/union % pending)))
        (vary-meta assoc ::migrated (not-empty pending) ::emitted-changes emitted))))

(defn generate-migrations-from-version
  "A function that generates new format migration from the old,
  version based migration system"
  [version]
  (let [xform  (comp
                (take-while #(<= % version))
                (map #(str "legacy-" %))
                (filter #(contains? available-migrations %)))
        result (transduce xform conj (d/ordered-set) (range 1 (inc cfd/version)))]
    result))

(defn- get-file-version
  [file]
  (or (:version file) (get-in file [:data :version])))

(defn legacy-page-flows-pending?
  "Whether the decoded file's migration history authorizes options.flows."
  [file]
  (if-let [migrations (not-empty (:migrations file))]
    (and (set? migrations) (not (contains? migrations "legacy-55")))
    (let [version (get-file-version file)]
      (and (int? version) (< version 55)))))

(defn migrate-file
  [file libs]
  (binding [cfeat/*new* (atom #{})]
    (let [version
          (get-file-version file)

          migrations
          (not-empty (get file :migrations))

          file
          (-> file
              (assoc :version cfd/version)
              (assoc :migrations
                     (if migrations
                       migrations
                       (generate-migrations-from-version version)))
              ;; NOTE: in some future we can consider to apply a
              ;; migration to the whole database and remove this code
              ;; from this function that executes on each file
              ;; migration operation
              (update :features cfeat/migrate-legacy-features)
              (migrate libs)
              (update :features (fnil into #{}) (deref cfeat/*new*)))]

      ;; NOTE: When we have no previous migrations, we report all
      ;; migrations as migrated in order to correctly persist them all
      ;; and not only the really applied migrations
      (if (not migrations)
        (vary-meta file assoc ::migrated (:migrations file))
        file))))

(defn migrated?
  [file]
  (boolean (-> file meta ::migrated)))

;; -- MIGRATIONS --

(defmethod emit-migration "legacy-2"
  [data _]
  (emit-shape-fields (dissoc data :components)
                     (fn [{:keys [shapes]}]
                       (when (seq? shapes)
                         {:set {:shapes (vec shapes)}}))))

(defmethod emit-migration "legacy-3"
  [data _]
  (letfn [(migrate-path [shape]
            (if-not (contains? shape :content)
              (let [content (path.segment/points->content (:segments shape) :close (:close? shape))
                    selrect (path.segment/content->selrect content)
                    points  (grc/rect->points selrect)]
                (-> shape
                    (dissoc :segments)
                    (dissoc :close?)
                    (assoc :content content)
                    (assoc :selrect selrect)
                    (assoc :points points)))
              ;; If the shape contains :content is already in the new format
              shape))

          (fix-frames-selrects [frame]
            (if (= (:id frame) uuid/zero)
              frame
              (let [selrect (gsh/shape->rect frame)]
                (-> frame
                    (assoc :selrect selrect)
                    (assoc :points (grc/rect->points selrect))))))

          (fix-empty-points [shape]
            (if (empty? (:points shape))
              (-> shape
                  (update :selrect (fn [selrect]
                                     (if (map? selrect)
                                       (grc/make-rect selrect)
                                       selrect)))
                  (cts/setup-shape))
              shape))

          (update-object [object]
            (cond-> object
              (= :curve (:type object))
              (assoc :type :path)

              (#{:curve :path} (:type object))
              (migrate-path)

              (cfh/frame-shape? object)
              (fix-frames-selrects)

              (and (empty? (:points object)) (not= (:id object) uuid/zero))
              (fix-empty-points)))

          (emit [target objects]
            (let [put (into {}
                            (keep (fn [[id before]]
                                    (let [after (update-object before)]
                                      (when (or (not= before after)
                                                (not= (cts/shape? before) (cts/shape? after)))
                                        [id after]))))
                            objects)]
              (replace-objects target objects put)))]

    ;; setup-shape can replace a legacy plain map with a Shape.
    (emit-container-changes (dissoc data :components) emit)))

;; Put the id of the local file in :component-file in instances of
;; local components
(defmethod emit-migration "legacy-5"
  [data _]
  (emit-shape-fields (dissoc data :components)
                     (fn [{:keys [component-id component-file]}]
                       (when (and (some? component-id) (nil? component-file))
                         {:set {:component-file (:id data)}}))))

;; Fixes issues with selrect/points for shapes with width/height =
;; 0 (line-like paths)
(defmethod emit-migration "legacy-6"
  [data _]
  (letfn [(fix-line-paths [shape]
            (if (= (:type shape) :path)
              ;; A path with missing or empty points has no rect; rebuild
              ;; its geometry from the content as for line-like paths.
              (let [{:keys [width height] :as rect} (grc/points->rect (:points shape))]
                (if (or (nil? rect) (mth/almost-zero? width) (mth/almost-zero? height))
                  ;; Content whose points are not numbers gives no rect
                  ;; either; fall back to the empty rect.
                  (let [selrect (or (path.segment/content->selrect (:content shape))
                                    (grc/make-rect))
                        points (grc/rect->points selrect)
                        transform (gmt/matrix)
                        transform-inv (gmt/matrix)]
                    (assoc shape
                           :selrect selrect
                           :points points
                           :transform transform
                           :transform-inverse transform-inv))
                  shape))
              shape))]

    (emit-shape-transform data fix-line-paths)))

;; Remove interactions pointing to deleted frames
(defmethod emit-migration "legacy-7"
  [data _]
  (emit-container-changes
   (dissoc data :components)
   (fn [target objects]
     (keep (fn [[id {:keys [interactions] :as shape}]]
             (when (contains? shape :interactions)
               (let [clean (filterv #(get objects (:destination %)) interactions)]
                 (when-not (and (vector? interactions) (= interactions clean))
                   (shape-field-change target id shape {:set {:interactions clean}})))))
           objects))))

;; Remove groups without any shape, both in pages and components
(defmethod emit-migration "legacy-8"
  [data _]
  (letfn [(clean-parents [obj deleted?]
            (d/update-when obj :shapes
                           (fn [shapes]
                             (into [] (remove deleted?) shapes))))

          (obj-is-empty? [obj]
            (and (= (:type obj) :group)
                 (or (empty? (:shapes obj))
                     (nil? (:selrect obj)))))

          (clean-objects [objects]
            (loop [entries (seq objects)
                   deleted #{}
                   result  objects]
              (let [[id obj :as entry] (first entries)]
                (if entry
                  (if (obj-is-empty? obj)
                    (recur (rest entries)
                           (conj deleted id)
                           (dissoc result id))
                    (recur (rest entries)
                           deleted
                           result))
                  [(count deleted)
                   (d/mapm #(clean-parents %2 deleted) result)]))))

          (clean-container [container]
            (loop [n       0
                   objects (:objects container)]
              (let [[deleted objects] (clean-objects objects)]
                (if (and (pos? deleted) (< n 1000))
                  (recur (inc n) objects)
                  (-> container
                      (assoc :objects objects)
                      (d/without-nils))))))

          (emit [section [id container]]
            (container-effect section id container (clean-container container) children-vectorized?))]
    (-> (into [] (mapcat (partial emit :pages-index)) (:pages-index data))
        (into (mapcat (partial emit :components)) (:components data)))))

(defmethod emit-migration "legacy-9"
  [data _]
  (letfn [(find-empty-groups [objects]
            (sequence (comp (filter (fn [[_ shape]]
                                      (and (= :group (:type shape))
                                           (or (empty? (:shapes shape))
                                               (every? #(not (contains? objects %)) (:shapes shape))))))
                            (map key))
                      objects))

          (clean-page [page]
            (loop [candidate page]
              (let [objects (:objects candidate)
                    ids     (seq (find-empty-groups objects))]
                (if ids
                  (recur (reduce ctt/delete-shape candidate ids))
                  objects))))

          (emit [[id {:keys [objects] :as page}]]
            (let [after (clean-page page)]
              (when (some #(not (contains? after %)) (keys objects))
                (derive-container-objects {:page-id id} objects after children-vectorized?))))]
    ;; Calculate the historical tree deletion once; replay only writes its effects.
    (into [] (mapcat emit) (:pages-index data))))

(defmethod emit-migration "legacy-10"
  [data _]
  (emit-container-changes
   (dissoc data :components)
   (fn [target objects]
     (let [before (get objects uuid/zero)
           after  (dissoc before :points :selrect)]
       (when-let [fields (not-empty (patches/diff-fields before after))]
         [(shape-field-change target uuid/zero before fields)])))))

(defmethod emit-migration "legacy-11"
  [data _]
  (into []
        (mapcat (fn [[page-id {:keys [objects] :as page}]]
                  (let [target {:section :pages-index :id page-id}]
                    (cond
                      (nil? page)
                      [(pcb/patch-entry target {:op :replace :value {:objects {}}})]

                      (nil? objects)
                      [(pcb/patch-entry target {:op :modify :objects-state :map})]

                      :else
                      (keep (fn [[id {:keys [shapes] :as shape}]]
                              (when (and (cfh/frame-shape? shape) (contains? shape :shapes))
                                (let [clean (filterv #(contains? objects %) shapes)]
                                  ;; A surviving child can still name another parent.
                                  (when-not (and (vector? shapes) (= shapes clean))
                                    (shape-field-change {:page-id page-id} id shape {:set {:shapes clean}})))))
                            objects)))))
        (:pages-index data)))

(defmethod emit-migration "legacy-12"
  [data _]
  (letfn [(update-grid [grid]
            (cond-> grid
              (= :auto (:size grid))
              (assoc :size nil)))]
    (into []
          (keep (fn [[id page]]
                  (let [before (:options page)
                        after  (d/update-when before :saved-grids d/update-vals update-grid)]
                    (when (not= before after)
                      (pcb/patch-entry {:section :pages-index :id id}
                                       {:op :modify :set {:options after}})))))
          (:pages-index data))))

;; Add rx and ry to images
(defmethod emit-migration "legacy-13"
  [data _]
  (emit-shape-fields
   (dissoc data :components)
   (fn [shape]
     (when (and (cfh/image-shape? shape)
                (not (contains? shape :rx))
                (not (contains? shape :r1)))
       {:set {:rx 0 :ry 0}}))))

(defmethod emit-migration "legacy-14"
  [data _]
  (letfn [(process-shape [shape]
            (let [fill-color   (str/upper (:fill-color shape))
                  fill-opacity (:fill-opacity shape)]
              (cond-> shape
                (and (= 1 fill-opacity)
                     (or (= "#B1B2B5" fill-color)
                         (= "#7B7D85" fill-color)))
                (dissoc :fill-color :fill-opacity))))

          (update-container [container]
            (loop [objects (:objects container)
                   shapes  (->> (vals objects)
                                (filter cfh/image-shape?))]
              (if-let [shape (first shapes)]
                (let [{:keys [id frame-id] :as shape'} (process-shape shape)]
                  (if (identical? shape shape')
                    (recur objects (rest shapes))
                    (recur (-> objects
                               (assoc id shape')
                               (d/update-when frame-id dissoc :thumbnail))
                           (rest shapes))))
                (-> container
                    (assoc :objects objects)
                    (d/without-nils)))))

          (emit [section [id container]]
            (container-effect section id container (update-container container) nil))]
    (-> (into [] (mapcat (partial emit :pages-index)) (:pages-index data))
        (into (mapcat (partial emit :components)) (:components data)))))

(defmethod emit-migration "legacy-16"
  [data _]
  (letfn [(assign-fills [shape]
            (let [attrs {:fill-color (:fill-color shape)
                         :fill-color-gradient (:fill-color-gradient shape)
                         :fill-color-ref-file (:fill-color-ref-file shape)
                         :fill-color-ref-id (:fill-color-ref-id shape)
                         :fill-opacity (:fill-opacity shape)}
                  clean-attrs (d/without-nils attrs)]
              (cond-> shape
                (d/not-empty? clean-attrs)
                (assoc :fills [clean-attrs]))))

          (assign-strokes [shape]
            (let [attrs {:stroke-style (:stroke-style shape)
                         :stroke-alignment (:stroke-alignment shape)
                         :stroke-width (:stroke-width shape)
                         :stroke-color (:stroke-color shape)
                         :stroke-color-ref-id (:stroke-color-ref-id shape)
                         :stroke-color-ref-file (:stroke-color-ref-file shape)
                         :stroke-opacity (:stroke-opacity shape)
                         :stroke-color-gradient (:stroke-color-gradient shape)
                         :stroke-cap-start (:stroke-cap-start shape)
                         :stroke-cap-end (:stroke-cap-end shape)}
                  clean-attrs (d/without-nils attrs)]
              (cond-> shape
                (d/not-empty? clean-attrs)
                (assoc :strokes [clean-attrs]))))

          (update-object [object]
            (cond-> object
              (and (not (cfh/text-shape? object))
                   (not (contains? object :strokes)))
              (assign-strokes)

              (and (not (cfh/text-shape? object))
                   (not (contains? object :fills)))
              (assign-fills)))]

    (emit-shape-transform data update-object)))

(defmethod emit-migration "legacy-17"
  [data _]
  (letfn [(affected-object? [object]
            (and (cfh/image-shape? object)
                 (some? (:fills object))
                 (= 1 (count (:fills object)))
                 (some? (:fill-color object))
                 (some? (:fill-opacity object))
                 (let [color-old   (str/upper (:fill-color object))
                       color-new   (str/upper (get-in object [:fills 0 :fill-color]))
                       opacity-old (:fill-opacity object)
                       opacity-new (get-in object [:fills 0 :fill-opacity])]
                   (and (= color-old color-new)
                        (or (= "#B1B2B5" color-old)
                            (= "#7B7D85" color-old))
                        (= 1 opacity-old opacity-new)))))]

    (emit-shape-fields data (fn [object]
                              (when (affected-object? object)
                                {:set {:fills []}})))))

;; Remove position-data to solve a bug with the text positioning
(defmethod emit-migration "legacy-18"
  [data _]
  (emit-shape-fields data (fn [object]
                            (when (and (cfh/text-shape? object) (contains? object :position-data))
                              {:remove [:position-data]}))))

(defmethod emit-migration "legacy-19"
  [data _]
  (emit-shape-fields
   data
   (fn [{:keys [position-data] :as object}]
     (when (and (cfh/text-shape? object)
                (seq position-data)
                (not (gsht/overlaps-position-data? object position-data)))
       {:remove [:position-data]}))))

(defmethod emit-migration "legacy-25"
  [data _]
  (some-> cfeat/*new* (swap! conj "fdata/shape-data-type"))
  (emit-container-changes
   data
   (fn [target objects]
     (into []
           (keep (fn [[id object]]
                   (when-not (cfh/root? object)
                     (let [shape (-> object (update :selrect grc/make-rect) (cts/create-shape))]
                       (when-not (and (cts/shape? object) (= object shape))
                         (pcb/patch-entry (assoc target :id id) {:op :replace :value shape}))))))
           objects))))

(defmethod emit-migration "legacy-26"
  [data _]
  (emit-shape-fields
   data
   (fn [{:keys [transform transform-inverse]}]
     (let [attrs (cond-> {}
                   (nil? transform) (assoc :transform (gmt/matrix))
                   (nil? transform-inverse) (assoc :transform-inverse (gmt/matrix)))]
       (when (seq attrs) {:set attrs})))))

(defmethod emit-migration "legacy-27"
  [data _]
  (letfn [(update-object [object]
            (cond-> object
              (contains? object :main-instance?)
              (-> (assoc :main-instance (:main-instance? object))
                  (dissoc :main-instance?))

              (contains? object :component-root?)
              (-> (assoc :component-root (:component-root? object))
                  (dissoc :component-root?))

              (contains? object :remote-synced?)
              (-> (assoc :remote-synced (:remote-synced? object))
                  (dissoc :remote-synced?))

              (contains? object :masked-group?)
              (-> (assoc :masked-group (:masked-group? object))
                  (dissoc :masked-group?))

              (contains? object :saved-component-root?)
              (-> (assoc :saved-component-root (:saved-component-root? object))
                  (dissoc :saved-component-root?))))]
    (emit-shape-transform data update-object)))

(defmethod emit-migration "legacy-28"
  [data _]
  (letfn [(update-object [objects object]
            (let [frame-id (:frame-id object)
                  calculated-frame-id
                  (or (->> (cfh/get-parent-ids objects (:id object))
                           (map (d/getf objects))
                           (d/seek cfh/frame-shape?)
                           :id)
                      ;; If we cannot find any we let the frame-id as it was before
                      frame-id)]
              (when (not= frame-id calculated-frame-id)
                (l/trc :hint "Fix wrong frame-id"
                       :shape (:name object)
                       :id (:id object)
                       :current (dm/get-in objects [frame-id :name])
                       :calculated (get-in objects [calculated-frame-id :name])))
              (assoc object :frame-id calculated-frame-id)))]
    (emit-container-changes
     data
     (fn [target objects]
       (keep (fn [[id before]]
               (let [after (update-object objects before)]
                 (when (not= before after)
                   (shape-field-change target id before {:set {:frame-id (:frame-id after)}}))))
             objects)))))

(defmethod emit-migration "legacy-29"
  [data _]
  (letfn [(valid-ref? [ref]
            (or (uuid? ref)
                (nil? ref)))

          (valid-node? [node]
            (and (valid-ref? (:typography-ref-file node))
                 (valid-ref? (:typography-ref-id node))
                 (valid-ref? (:fill-color-ref-file node))
                 (valid-ref? (:fill-color-ref-id node))))

          (fix-ref [ref]
            (if (valid-ref? ref) ref nil))

          (fix-node [node]
            (-> node
                (d/update-when :typography-ref-file fix-ref)
                (d/update-when :typography-ref-id fix-ref)
                (d/update-when :fill-color-ref-file fix-ref)
                (d/update-when :fill-color-ref-id fix-ref)))

          (update-object [object]
            (let [invalid-node? (complement valid-node?)]
              (cond-> object
                (cfh/text-shape? object)
                (update :content #(types.text/transform-nodes invalid-node? fix-node %)))))]
    (emit-shape-transform data update-object)))

(defmethod emit-migration "legacy-31"
  [data _]
  (emit-shape-fields data #(when (contains? % :use-for-thumbnail?)
                             {:set {:use-for-thumbnail (:use-for-thumbnail? %)}
                              :remove [:use-for-thumbnail?]})))

(defmethod emit-migration "legacy-32"
  [data _]
  (some-> cfeat/*new* (swap! conj "fdata/shape-data-type"))
  (emit-shape-fields
   data
   (fn [{:keys [svg-attrs svg-viewbox] :as shape}]
     (let [attrs (when (contains? shape :svg-attrs) (csvg/attrs->props svg-attrs))
           fields (cond-> {}
                    (not= attrs svg-attrs)
                    (assoc :svg-attrs attrs)

                    (and (contains? shape :svg-viewbox) (not (grc/rect? svg-viewbox)))
                    (assoc :svg-viewbox (grc/make-rect svg-viewbox)))]
       (when (seq fields) {:set fields})))))

(defmethod emit-migration "legacy-33"
  [data _]
  (letfn [(update-object [object]
            ;; Ensure all root objects are well formed shapes.
            (if (= (:id object) uuid/zero)
              (-> object
                  (assoc :parent-id uuid/zero)
                  (assoc :frame-id uuid/zero)
                  ;; We explicitly dissoc them and let the shape-setup
                  ;; to regenerate it with valid values.
                  (dissoc :selrect)
                  (dissoc :points)
                  (cts/setup-shape))
              object))]
    (emit-container-changes
     (dissoc data :components)
     (fn [target objects]
       (let [put (into {}
                       (keep (fn [[id before]]
                               (let [after (update-object before)]
                                 (when (or (not= before after)
                                           (not= (cts/shape? before) (cts/shape? after)))
                                   [id after]))))
                       objects)]
         (replace-objects target objects put))))))

(defmethod emit-migration "legacy-34"
  [data _]
  (emit-shape-transform data
                        #(if (or (cfh/path-shape? %) (cfh/bool-shape? %))
                           (dissoc % :x :y :width :height)
                           %)))

(defmethod emit-migration "legacy-37"
  [data _]
  (if-let [cleanup (root-nil-cleanup data)]
    [cleanup]
    []))

(defmethod emit-migration "legacy-38"
  [data _]
  (letfn [(fix-gradient [{:keys [type] :as gradient}]
            (if (string? type)
              (assoc gradient :type (keyword type))
              gradient))

          (update-fill [fill]
            (d/update-when fill :fill-color-gradient fix-gradient))

          (update-object [object]
            (d/update-when object :fills #(mapv update-fill %)))

          (update-shape [shape]
            (let [shape (update-object shape)]
              (if (cfh/text-shape? shape)
                (-> shape
                    (update :content (partial types.text/transform-nodes identity update-fill))
                    (d/update-when :position-data #(mapv update-object %)))
                shape)))]
    (emit-shape-fields
     data
     (fn [before]
       (let [after  (update-shape before)
             fields (cond-> (patches/diff-fields before after)
                      (and (vector? (:fills after)) (not (vector? (:fills before))))
                      (assoc-in [:set :fills] (:fills after))

                      (and (vector? (:position-data after)) (not (vector? (:position-data before))))
                      (assoc-in [:set :position-data] (:position-data after)))]
         (not-empty fields))))))

(defmethod emit-migration "legacy-39"
  [data _]
  (emit-shape-fields
   data
   (fn [shape]
     (cond
       (and (cfh/bool-shape? shape)
            (not (contains? shape :bool-content)))
       {:set {:bool-content []}}

       (and (cfh/path-shape? shape)
            (not (contains? shape :content)))
       {:set {:content []}}

       :else nil))))

(defmethod emit-migration "legacy-40"
  [data _]
  (emit-shape-fields
   data
   (fn [{:keys [content shapes] :as shape}]
     ;; Some paths were stored as frames.
     (when (and (cfh/frame-shape? shape)
                (contains? shape :selrect)
                (seq content)
                (not (seq shapes))
                (contains? (first content) :command))
       {:set {:type :path :x nil :y nil :width nil :height nil}}))))

(defmethod emit-migration "legacy-41"
  [data _]
  (letfn [(update-shape [shape]
            (cond
              (or (cfh/bool-shape? shape)
                  (cfh/path-shape? shape))
              shape

              ;; Fix all shapes that has geometry broken but still
              ;; preservers the selrect, so we recalculate the
              ;; geometry from selrect.
              (and (contains? shape :selrect)
                   (or (nil? (:x shape))
                       (nil? (:y shape))
                       (nil? (:width shape))
                       (nil? (:height shape))))
              (let [selrect (:selrect shape)]
                (-> shape
                    (assoc :x (:x selrect))
                    (assoc :y (:y selrect))
                    (assoc :width (:width selrect))
                    (assoc :height (:height selrect))))

              :else
              shape))]
    (emit-shape-transform data update-shape)))

(defmethod emit-migration "legacy-42"
  [data _]
  (emit-shape-fields data
                     (fn [shape]
                       (when (and (or (cfh/frame-shape? shape)
                                      (cfh/group-shape? shape)
                                      (cfh/bool-shape? shape))
                                  (not (:shapes shape)))
                         {:set {:shapes []}}))))

(def ^:private valid-fill?
  (sm/lazy-validator types.fills/schema:fill))

(defmethod emit-migration "legacy-43"
  [data _]
  (letfn [(number->string [v]
            (if (number? v)
              (str v)
              v))

          (update-text-node [node]
            (-> node
                (d/update-when :fills #(filterv valid-fill? %))
                (d/update-when :font-size number->string)
                (d/update-when :font-weight number->string)
                (d/without-nils)))

          (get-fields [{:keys [content] :as object}]
            (when (cfh/text-shape? object)
              ;; Lists and vectors can compare equal, but fills must be vectors.
              (let [materialized (volatile! false)
                    update-node  (fn [{:keys [fills] :as node}]
                                   (when (and (contains? node :fills) (not (vector? fills)))
                                     (vreset! materialized true))
                                   (update-text-node node))
                    result       (types.text/transform-nodes types.text/is-content-node? update-node content)]
                (when (or @materialized (not= content result) (not (contains? object :content)))
                  {:set {:content result}}))))]
    (emit-shape-fields data get-fields)))

(defmethod emit-migration "legacy-44"
  [data _]
  (letfn [(fix-shadow [shadow]
            (let [color (if (string? (:color shadow))
                          {:color (:color shadow)
                           :opacity 1}
                          (d/without-nils (:color shadow)))]
              (assoc shadow :color color)))]
    (emit-shadow-update data (comp (map fix-shadow) (filter ctss/valid-shadow?)))))

(defmethod emit-migration "legacy-45"
  [data _]
  (letfn [(fix-shape [shape]
            (let [frame-id  (or (:frame-id shape)
                                uuid/zero)
                  parent-id (or (:parent-id shape)
                                frame-id)]
              (assoc shape :frame-id frame-id
                     :parent-id parent-id)))]
    (emit-container-changes
     (dissoc data :components)
     (fn [target objects]
       (let [put (into {}
                       (keep (fn [[id before]]
                               (let [after (fix-shape before)]
                                 (when (not= before after) [id after]))))
                       objects)]
         ;; The default parent need not list this shape until a later step.
         (replace-objects target objects put))))))

(defmethod emit-migration "legacy-46"
  [data _]
  (emit-shape-fields data #(when (contains? % :thumbnail) {:remove [:thumbnail]})))

(defmethod emit-migration "legacy-47"
  [data _]
  (letfn [(fix-shape [page shape]
            (let [file {:id (:id data) :data data}
                  component-file (:component-file shape)
                  ;; On cloning a file, the component-file of the shapes point to the old file id
                  ;; this is a workaround to be able to found the components in that case
                  libraries {component-file {:id component-file :data data}}
                  ref-shape  (ctf/find-ref-shape file page libraries shape {:include-deleted? true :with-context? true})
                  ref-parent (get (:objects (:container (meta ref-shape))) (:parent-id ref-shape))
                  shape-swap-slot (cfss/get-swap-slot shape)
                  ref-swap-slot   (cfss/get-swap-slot ref-shape)]
              (if (and (some? shape-swap-slot)
                       (= shape-swap-slot ref-swap-slot)
                       (ctk/main-instance? ref-parent))
                (cfss/remove-swap-slot shape)
                shape)))]
    (emit-page-shape-transform data fix-shape)))

(defmethod emit-migration "legacy-48"
  [data _]
  (letfn [(fix-shape [shape]
            (let [swap-slot (cfss/get-swap-slot shape)]
              (if (and (some? swap-slot)
                       (not (ctk/subcopy-head? shape)))
                (cfss/remove-swap-slot shape)
                shape)))]
    (emit-shape-transform (dissoc data :components) fix-shape)))

;; Remove hide-in-viewer for shapes that are origin or destination of an interaction
(defmethod emit-migration "legacy-49"
  [data _]
  (emit-container-changes
   (dissoc data :components)
   (fn [target objects]
     (let [destinations (into #{} (comp (mapcat :interactions) (map :destination)) (vals objects))]
       (keep (fn [[id shape]]
               (when (and (contains? shape :hide-in-viewer)
                          (or (:interactions shape) (contains? destinations (:id shape))))
                 (shape-field-change target id shape {:remove [:hide-in-viewer]})))
             objects)))))

;; This migration mainly fixes paths with curve-to segments
;; without :c1x :c1y :c2x :c2y properties. Additionally, we found a
;; case where the params instead to be plain hash-map, is a points
;; instance. This migration normalizes all params to plain map.

(defmethod emit-migration "legacy-50"
  [data _]
  (let [update-segment
        (fn [{:keys [command params] :as segment}]
          (let [params (into {} params)
                params (cond
                         (= :curve-to command)
                         (let [x (get params :x)
                               y (get params :y)]

                           (cond-> params
                             (nil? (:c1x params))
                             (assoc :c1x x)

                             (nil? (:c1y params))
                             (assoc :c1y y)

                             (nil? (:c2x params))
                             (assoc :c2x x)

                             (nil? (:c2y params))
                             (assoc :c2y y)))

                         :else
                         params)]

            (assoc segment :params params)))

        get-fields
        (fn [{:keys [content] :as shape}]
          (when (and (cfh/path-shape? shape) (contains? shape :content))
            (let [result (mapv update-segment content)]
              (when (or (not (vector? content))
                        (not= content result)
                        (some #(gpt/point? (:params %)) content))
                {:set {:content result}}))))]
    (emit-shape-fields data get-fields)))

(defmethod emit-migration "legacy-51"
  [{:keys [colors] :as data} _]
  (if (and (contains? data :colors) (nil? colors))
    [(pcb/patch-data {:sections {:colors :map}})]
    (into []
          (keep (fn [[id color]]
                  (when-not (types.color/valid-library-color? color)
                    (pcb/patch-entry {:section :colors :id id} {:op :delete}))))
          colors)))

(defmethod emit-migration "legacy-52"
  [data _]
  (emit-shape-fields (dissoc data :components)
                     #(when (= :no-wrap (:layout-wrap-type %))
                        {:set {:layout-wrap-type :nowrap}})))

(defmethod emit-migration "legacy-53"
  [data _]
  (emit-migration data "legacy-26"))

;; Fixes shapes with invalid colors in shadow: it first tries a non
;; destructive fix, and if it is not possible, then, shadow is removed
(defmethod emit-migration "legacy-54"
  [data _]
  (letfn [(fix-shadow [shadow]
            (update shadow :color d/without-nils))]
    (emit-shadow-update data (comp (map fix-shadow) (filter ctss/valid-shadow?)))))


;; This migration moves page options to the page level
(defmethod emit-migration "legacy-55"
  [data _]
  (let [update-page
        (fn [{:keys [options] :as page}]
          (cond-> page
            (and (some? (:saved-grids options))
                 (not (contains? page :default-grids)))
            (assoc :default-grids (:saved-grids options))

            (and (some? (:background options))
                 (not (contains? page :background)))
            (assoc :background (:background options))

            (and (some? (:guides options))
                 (not (contains? page :guides)))
            (assoc :guides (:guides options))

            (and (some? (:comment-threads-position options))
                 (not (contains? page :comment-thread-positions)))
            (assoc :comment-thread-positions (:comment-threads-position options))))]

    (into []
          (keep (fn [[id page]]
                  (let [after  (update-page page)
                        fields (patches/diff-fields page after)]
                    (when (seq fields)
                      (pcb/patch-entry {:section :pages-index :id id} (assoc fields :op :modify))))))
          (:pages-index data))))

(defmethod emit-migration "legacy-56"
  [data _]
  (emit-shape-fields
   data
   (fn [{:keys [fills content] :as object}]
     (let [text?        (cfh/text-shape? object)
           fixed-fills  (when (contains? object :fills) (filterv valid-fill? fills))
           ;; Keep a content patch when the only change is list to vector.
           materialized (volatile! false)
           fix-node     (fn [{:keys [fills] :as node}]
                          (if (contains? node :fills)
                            (do
                              (when-not (vector? fills) (vreset! materialized true))
                              (assoc node :fills (filterv valid-fill? fills)))
                            node))
           fixed-text   (when text?
                          (types.text/transform-nodes types.text/is-content-node? fix-node content))
           fields       (cond-> {}
                          (and (contains? object :fills)
                               (or (not (vector? fills)) (not= fills fixed-fills)))
                          (assoc-in [:set :fills] fixed-fills)

                          (and (contains? object :shape-ref) (nil? (:shape-ref object)))
                          (assoc :remove [:shape-ref])

                          (and text?
                               (or @materialized (not= fixed-text content) (not (contains? object :content))))
                          (assoc-in [:set :content] fixed-text))]
       (not-empty fields)))))


(defmethod emit-migration "legacy-57"
  [data _]
  (letfn [(fix-thread-positions [positions]
            (reduce-kv (fn [result id {:keys [position] :as data}]
                         (let [data (cond
                                      (gpt/point? position)
                                      data

                                      (and (map? position)
                                           (gpt/valid-point-attrs? position))
                                      (assoc data :position (gpt/point position))

                                      :else
                                      (assoc data :position (gpt/point 0 0)))]
                           (assoc result id data)))
                       positions
                       positions))

          (emit [[id {:keys [comment-thread-positions]}]]
            (cond
              (nil? id)
              (pcb/patch-entry {:section :pages-index :id nil} {:op :delete})

              (some #(not (gpt/point? (:position %))) (vals comment-thread-positions))
              (pcb/patch-entry {:section :pages-index :id id}
                               {:op :modify :set {:comment-thread-positions (fix-thread-positions comment-thread-positions)}})))]
    (let [before (:pages data)
          after  (into [] (remove nil?) before)
          items  (cond-> []
                   (or (not (vector? before)) (not= before after))
                   (conj (pcb/patch-data {:set {:pages after}})))]
      (into items (keep emit) (:pages-index data)))))

(defmethod emit-migration "legacy-59"
  [data _]
  (emit-shape-fields data
                     (fn [{:keys [touched] :as shape}]
                       (when (contains? shape :touched)
                         (let [groups (into #{} (map #(if (string? %) (keyword %) %)) touched)]
                           (when (not= touched groups)
                             {:set {:touched groups}}))))))

(defmethod emit-migration "legacy-62"
  [data _]
  (let [xform-cycles-ids
        (comp (filter #(= (:id %) (:shape-ref %)))
              (map :id))

        get-replacements
        (fn [objects]
          (let [cycles-ids (into #{} xform-cycles-ids (vals objects))
                to-detach  (->> cycles-ids
                                (map #(get objects %))
                                (map #(ctn/get-head-shape objects %))
                                (map :id)
                                distinct
                                (mapcat #(ctn/get-children-in-instance objects %))
                                (map :id)
                                set)]

            (into {}
                  (keep (fn [[id shape]]
                          (when (contains? to-detach id)
                            (let [after (ctk/detach-shape shape)]
                              (when (not= shape after) [id after])))))
                  objects)))]
    ;; Only stored component trees are affected.
    (emit-container-changes
     (dissoc data :pages-index)
     (fn [target objects]
       (let [put (get-replacements objects)]
         (replace-objects target objects put))))))

(defmethod emit-migration "legacy-65"
  [data _]
  (letfn [(get-fields [{:keys [plugin-data]}]
            (let [clean (d/without-nils plugin-data)]
              (when (not= plugin-data clean)
                {:set {:plugin-data clean}})))

          (emit-records [items section]
            (into items
                  (keep (fn [[id object]]
                          (when-let [fields (get-fields object)]
                            (pcb/patch-entry {:section section :id id} (assoc fields :op :modify)))))
                  (get data section)))]
    (-> (if-let [fields (get-fields data)]
          [(pcb/patch-data fields)]
          [])
        (emit-records :pages-index)
        (into (emit-shape-fields (dissoc data :components) get-fields))
        (emit-records :colors)
        (emit-records :typographies)
        (emit-records :components))))

(defmethod emit-migration "legacy-66"
  [data _]
  (emit-shape-fields data
                     (fn [{:keys [rx r1]}]
                       (when (and rx (not r1))
                         {:set {:r1 rx :r2 rx :r3 rx :r4 rx}}))))

(defmethod emit-migration "legacy-67"
  [data _]
  (emit-shape-fields
   data
   (fn [{:keys [shadow] :as shape}]
     (when (contains? shape :shadow)
       (let [reversed (into [] (reverse shadow))]
         (when (or (not (vector? shadow)) (not= shadow reversed))
           {:set {:shadow reversed}}))))))

(defmethod emit-migration "0001-remove-tokens-from-groups"
  [data _]
  (emit-container-changes
   (dissoc data :components)
   (fn [target objects]
     (keep (fn [[id shape]]
             (when (and (= :group (:type shape)) (contains? shape :applied-tokens))
               (let [tokens      (:applied-tokens shape)
                     clear-fills (contains? tokens :fill)
                     after       (cond-> (dissoc shape :applied-tokens)
                                   clear-fills (assoc :fills []))]
                 (if (every? keyword? (keys tokens))
                   (shape-field-change target id shape
                                       (cond-> {:tokens (patches/diff-tokens shape after)}
                                         clear-fills (assoc :set {:fills []})))
                   ;; The token patch only accepts keyword assignment keys.
                   (install-entry target objects id after)))))
           objects))))

(defmethod emit-migration "0002-clean-shape-interactions"
  [data _]
  (let [decode-fn   (sm/decoder ctsi/schema:interaction sm/json-transformer)
        validate-fn (sm/validator ctsi/schema:interaction)

        xform
        (comp
         (map decode-fn)
         (filter validate-fn))

        update-object
        (fn [{:keys [interactions] :as shape}]
          (when (contains? shape :interactions)
            (let [kept (into [] xform interactions)]
              (when (or (not (vector? interactions)) (not= interactions kept))
                {:set {:interactions kept}}))))]

    (emit-shape-fields data update-object)))

(defmethod emit-migration "0002-normalize-bool-content-v2"
  [data _]
  (emit-shape-fields
   data
   (fn [shape]
     (if (cfh/bool-shape? shape)
       (not-empty
        (cond-> {}
          (not (contains? shape :content)) (assoc :set {:content (:bool-content shape)})
          (contains? shape :bool-content) (assoc :remove [:bool-content])))
       (let [removed (filterv #(contains? shape %) [:bool-content :bool-type])]
         (when (seq removed)
           {:remove removed}))))))

(defn- reset-root-geometry
  [shape]
  (-> shape
      (assoc :parent-id uuid/zero :frame-id uuid/zero)
      (dissoc :selrect :points)
      (cts/setup-shape)))

(defmethod emit-migration "0003-fix-root-shape"
  [data _]
  (let [redo (emit-container-changes
              data
              (fn [target objects]
                (keep (fn [[id shape]]
                        (when (= uuid/zero (:id shape))
                          (let [root (reset-root-geometry shape)]
                            (if-not (cts/shape? shape)
                              (install-entry target objects id root)
                              (when-let [fields (not-empty (patches/diff-fields shape root))]
                                (shape-field-change target id shape fields))))))
                      objects)))]
    (if-let [cleanup (root-nil-cleanup data)]
      (conj redo cleanup)
      redo)))

(defmethod emit-migration "0003-convert-path-content-v2"
  [data _]
  (some-> cfeat/*new* (swap! conj "fdata/path-data"))

  (let [decode-segments
        (sm/decoder path/schema:segments sm/json-transformer)

        ;; Old files may have segments with missing coordinates, which
        ;; the binary path data can not store; drop them.
        valid-segment?
        (fn [{:keys [command params]}]
          (case command
            :close-path true
            (:move-to :line-to) (and (number? (:x params)) (number? (:y params)))
            :curve-to (every? #(number? (get params %)) [:x :y :c1x :c1y :c2x :c2y])
            false))

        update-object
        (fn [{:keys [content] :as object}]
          (when (and (or (cfh/bool-shape? object) (cfh/path-shape? object))
                     (not (path/content? content)))
            {:set {:content (if (nil? content)
                              (path/content [])
                              (->> content (decode-segments) (filterv valid-segment?) (path/content)))}}))]
    (emit-shape-fields data update-object)))

(defmethod emit-migration "0005-deprecate-image-type"
  [data _]
  (emit-shape-transform data cts/convert-image-shape))

(defmethod emit-migration "0042-deprecate-image-type"
  [data _]
  (emit-migration data "0005-deprecate-image-type"))

(defmethod emit-migration "0006-fix-old-texts-fills"
  [data _]
  (letfn [(fix-fills [node]
            (let [;; In the old format refs were strings
                  sanitize-uuid
                  (fn [o]
                    (if (uuid? o)
                      o
                      (uuid/parse* o)))

                  fills
                  (if (and (not (seq (:fills node)))
                           (or (some? (:fill-color node))
                               (some? (:fill-opacity node))
                               (some? (:fill-color-gradient node))))
                    [(-> (select-keys node types.fills/fill-attrs)
                         (update :fill-color-ref-file sanitize-uuid)
                         (update :fill-color-ref-id sanitize-uuid)
                         (d/without-nils))]
                    (:fills node))]

              (reduce dissoc
                      (assoc node :fills fills)
                      types.fills/fill-attrs)))

          (update-object [object]
            (if (cfh/text-shape? object)
              (update object :content (partial types.text/transform-nodes types.text/is-content-node? fix-fills))
              object))]
    (emit-shape-transform data update-object)))

(defmethod emit-migration "0008-fix-library-colors-v4"
  [data _]
  (letfn [(clear-color-opacity [color]
            (if (and (contains? color :opacity)
                     (nil? (get color :opacity)))
              (assoc color :opacity 1)
              color))

          (clear-color [color]
            (-> color
                (select-keys types.color/library-color-attrs)
                (clear-color-opacity)
                (d/without-nils)))]

    (into []
          (keep (fn [[id color]]
                  (let [normalized (clear-color color)]
                    (if (nil? color)
                      (pcb/patch-entry {:section :colors :id id} {:op :replace :value normalized})
                      (when-let [fields (not-empty (patches/diff-fields color normalized))]
                        (pcb/patch-entry {:section :colors :id id} (assoc fields :op :modify)))))))
          (:colors data))))

(defmethod emit-migration "0009-clean-library-colors"
  [data _]
  (into []
        (keep (fn [[id color]]
                (when-not (types.color/valid-library-color? color)
                  (pcb/patch-entry {:section :colors :id id} {:op :delete}))))
        (:colors data)))

(defmethod emit-migration "0009-add-partial-text-touched-flags"
  [data _]
  (letfn [(update-object [page object]
            (if (and (cfh/text-shape? object)
                     (ctk/in-component-copy? object))
              (let [file            {:id (:id data) :data data}
                    libs            (when (:libs data)
                                      (deref (:libs data)))
                    ref-shape       (ctf/find-ref-shape file page libs object
                                                        {:include-deleted? true :with-context? true})
                    partial-touched (when ref-shape
                                      (types.text/get-diff-type (:content object) (:content ref-shape)))]
                (if (seq partial-touched)
                  (update object :touched (fn [touched]
                                            (reduce #(ctk/set-touched-group %1 %2)
                                                    touched
                                                    partial-touched)))
                  object))
              object))]
    (emit-page-shape-transform data update-object)))

(defmethod emit-migration "0010-fix-swap-slots-pointing-non-existent-shapes"
  [data _]
  (letfn [(fix-shape [page shape]
            (if (cfss/get-swap-slot shape)
              (let [libs (some-> (:libs data) deref)
                    ref-id (when libs (cfcp/find-ref-id-for-swapped shape page libs))]
                (if (nil? ref-id)
                  (cfss/remove-swap-slot shape)
                  shape))
              shape))]
    (emit-page-shape-transform data fix-shape)))

(defmethod emit-migration "0011-fix-invalid-text-touched-flags"
  [data _]
  (emit-shape-fields
   (dissoc data :components)
   (fn [shape]
     (let [touched (cfss/normal-touched-groups shape)]
       (when (and (not (touched :content-group))
                  (or (touched :text-content-text)
                      (touched :text-content-attribute)
                      (touched :text-content-structure)))
         {:set {:touched (ctk/set-touched-group (:touched shape) :content-group)}})))))

(defmethod emit-migration "0012-fix-position-data"
  [data _]
  (let [decode-fn
        (sm/decoder ctst/schema:position-data sm/json-transformer)

        update-object
        (fn [object]
          (if (cfh/text-shape? object)
            (d/update-when object :position-data decode-fn)
            object))]
    (emit-shape-transform data update-object)))

(defmethod emit-migration "0013-fix-component-path"
  [data _]
  (into []
        (keep (fn [[id component]]
                (when (nil? (:path component))
                  (pcb/patch-entry {:section :components :id id}
                                   (if (nil? component)
                                     {:op :replace :value {:path ""}}
                                     {:op :modify :set {:path ""}})))))
        (:components data)))

(def ^:private valid-stroke?
  (sm/lazy-validator cts/schema:stroke))

(defmethod emit-migration "0013-clear-invalid-strokes-and-fills"
  [data _]
  (letfn [(clear-color-image [image]
            (select-keys image types.color/image-attrs))

          (clear-color-gradient [gradient]
            (select-keys gradient types.color/gradient-attrs))

          (clear-stroke [stroke]
            (-> stroke
                (select-keys cts/stroke-attrs)
                (d/update-when :stroke-color-gradient clear-color-gradient)
                (d/update-when :stroke-image clear-color-image)
                (d/update-when :stroke-style #(if (#{:svg :none} %) :solid %))))

          (fix-strokes [strokes]
            (->> (map clear-stroke strokes)
                 (filterv valid-stroke?)))

          ;; Fixes shapes with nested :fills in the :fills attribute
          ;; introduced in a migration `0006-fix-old-texts-fills` when
          ;; types.text/transform-nodes with identity pred was broken
          (remove-nested-fills [[fill :as fills]]
            (if (and (= 1 (count fills))
                     (contains? fill :fills))
              (:fills fill)
              fills))

          (clear-fill [fill]
            (-> fill
                (select-keys types.fills/fill-attrs)
                (d/update-when :fill-image clear-color-image)
                (d/update-when :fill-color-gradient clear-color-gradient)))

          (fix-fills [fills]
            (->> fills
                 (remove-nested-fills)
                 (map clear-fill)
                 (filterv valid-fill?)))

          (fix-object [object]
            (-> object
                (d/update-when :strokes fix-strokes)
                (d/update-when :fills fix-fills)))

          (paints-vectorized? [before after]
            (or (patches/vectorized? (:strokes before) (:strokes after))
                (patches/vectorized? (:fills before) (:fills after))))

          (text-paints-vectorized? [before after]
            (cond
              (map? after)
              (or (and (types.text/is-content-node? after)
                       (paints-vectorized? before after))
                  (some (fn [[k v]] (text-paints-vectorized? (get before k) v)) after))

              (sequential? after)
              (some identity (map text-paints-vectorized? before after))))

          (fix-text-content [content]
            (->> content
                 (types.text/transform-nodes types.text/is-content-node? fix-object)
                 (types.text/transform-nodes types.text/is-paragraph-set-node? #(dissoc % :fills))))

          (update-shape [object]
            (-> object
                (fix-object)
                (d/update-when :position-data #(mapv fix-object %))

                ;; The text shape can also have strokes and fills on
                ;; the text fragments, so we need to fix them there.
                (cond-> (cfh/text-shape? object)
                  (update :content fix-text-content))))

          (get-fields [shape]
            (let [text?       (cfh/text-shape? shape)
                  normalized? (fn [k before after]
                                (case k
                                  (:strokes :fills) (patches/vectorized? before after)
                                  :position-data (or (patches/vectorized? before after)
                                                     (some true? (map paints-vectorized? before after)))
                                  :content (and text? (text-paints-vectorized? before after))
                                  false))]
              (not-empty (patches/diff-fields shape (update-shape shape) normalized?))))]
    (emit-shape-fields data get-fields)))

(defmethod emit-migration "0014-fix-tokens-lib-duplicate-ids"
  [data _]
  (let [before (select-keys data [:tokens-lib])
        after  (d/update-when before :tokens-lib ctob/fix-duplicate-token-set-ids)
        fields (patches/diff-fields before after)]
    (cond-> []
      (seq fields) (conj (pcb/patch-data fields)))))

(defmethod emit-migration "0014-clear-components-nil-objects"
  [data _]
  ;; Because of a bug in migrations, several files have migrations
  ;; applied in an incorrect order and because of other bug on old
  ;; migrations, some files have components with `:objects` with `nil`
  ;; as value; this migration fixes it.
  (into []
        (keep (fn [[id component]]
                (let [cleaned (d/without-nils component)
                      fields  (patches/diff-fields (dissoc component :objects) (dissoc cleaned :objects))
                      fields  (cond-> fields
                                (and (contains? component :objects) (not (contains? cleaned :objects)))
                                (assoc :objects-state :absent))]
                  (when (seq fields)
                    (if (every? keyword? (:remove fields))
                      (pcb/patch-entry {:section :components :id id} (assoc fields :op :modify))
                      (pcb/patch-entry {:section :components :id id} {:op :replace :value cleaned}))))))
        (:components data)))

(defmethod emit-migration "0015-fix-text-attrs-blank-strings"
  [data _]
  ;; After making text validation more restrictive (using ::sm/text
  ;; instead of :string), we need to fix text attributes that contain
  ;; empty or blank strings. These should be replaced with default
  ;; values from default-text-attrs.
  (letfn [(blank-or-empty? [v]
            (or (nil? v)
                (and (string? v)
                     (or (str/empty? v)
                         (str/blank? v)))))

          (get-default-value [attr]
            (let [defaults types.text/default-text-attrs]
              (case attr
                ;; direction in content maps to text-direction in defaults
                :direction (:text-direction defaults)
                ;; For other attrs, get directly from defaults
                (get defaults attr))))

          (fix-text-attrs [node]
            ;; These are the attributes that were changed to ::sm/text in the schema
            (let [text-attrs [:font-family :font-size :font-style :font-weight
                              :direction :text-decoration :text-transform]]
              (reduce
               (fn [node attr]
                 (if (and (contains? node attr)
                          (blank-or-empty? (get node attr)))
                   ;; Replace blank/empty value with default
                   (if-let [default-val (get-default-value attr)]
                     (assoc node attr default-val)
                     ;; If no default, remove the attribute
                     (dissoc node attr))
                   node))
               node
               text-attrs)))

          (fix-position-data [position-data]
            (mapv fix-text-attrs position-data))

          (fix-text-content [content]
            (types.text/transform-nodes types.text/is-content-node? fix-text-attrs content))

          (get-fields [shape]
            (when (cfh/text-shape? shape)
              (let [before (select-keys shape [:content :position-data])
                    after  (-> before
                               (d/update-when :content fix-text-content)
                               (d/update-when :position-data fix-position-data))
                    fields (patches/diff-fields before after)]
                (not-empty
                 (cond-> fields
                   (and (contains? before :position-data) (not (vector? (:position-data before))))
                   (assoc-in [:set :position-data] (:position-data after)))))))]
    (emit-shape-fields data get-fields)))

(defmethod emit-migration "0015-clean-shadow-color"
  [data _]
  (let [decode-shadow-color
        (sm/decoder ctss/schema:color sm/json-transformer)

        clean-shadow-color
        (fn [color]
          (let [ref-id   (get color :id)
                ref-file (get color :file-id)]
            (-> (d/without-qualified color)
                (select-keys ctss/color-attrs)
                (cond-> ref-id
                  (assoc :ref-id ref-id))
                (cond-> ref-file
                  (assoc :ref-file ref-file))
                (decode-shadow-color)
                (d/without-nils))))

        clean-shadow
        (fn [shadow]
          (update shadow :color clean-shadow-color))

        clean-xform
        (comp
         (keep clean-shadow)
         (filter ctss/valid-shadow?))]
    (emit-shape-fields
     data
     (fn [shape]
       (when (contains? shape :shadow)
         (let [before (:shadow shape)
               after  (into [] clean-xform before)]
           (when-not (and (vector? before) (= before after))
             {:set {:shadow after}})))))))

;; Copy fills from position-data to text nodes when all text nodes lack fills,
;; all position-data have fills, and the counts match
(defmethod emit-migration "0016-copy-fills-from-position-data-to-text-node"
  [data _]
  (letfn [(get-text-nodes [content]
            ;; Get all leaf text nodes from the content tree
            (when content
              (->> (types.text/node-seq types.text/is-text-node? content)
                   (seq))))

          (update-content [content fills-map]
            ;; Transform the content tree to update text nodes with their corresponding fills
            ;; fills-map is a map from text node to its fills
            (types.text/transform-nodes
             types.text/is-text-node?
             (fn [text-node]
               (if-let [fills (get fills-map text-node)]
                 (assoc text-node :fills fills)
                 text-node))
             content))

          (update-object [object]
            (if (cfh/text-shape? object)
              (let [content       (:content object)
                    position-data (:position-data object)
                    text-nodes    (get-text-nodes content)]

                ;; Check if conditions are met:
                ;; 1. Has at least one text node
                ;; 2. All text nodes have no fills or empty fills
                ;; 3. Has at least one position-data entry
                ;; 4. All position-data have fills
                ;; 5. The number of text nodes matches the number of position-data
                (if (and (seq text-nodes)
                         (seq position-data)
                         (= (count text-nodes) (count position-data))
                         (every? (fn [text-node]
                                   (let [fills (:fills text-node)]
                                     (or (nil? fills) (empty? fills))))
                                 text-nodes)
                         (every? (fn [pd]
                                   (let [fills (:fills pd)]
                                     (and (some? fills) (seq fills))))
                                 position-data))

                  ;; Apply the migration: create a map from each text node to its corresponding fills
                  (let [fills-map (zipmap text-nodes (map :fills position-data))]
                    (update object :content #(update-content % fills-map)))

                  ;; Don't modify if conditions aren't met
                  object))

              ;; Not a text shape, return as-is
              object))]
    (emit-shape-transform data update-object)))

(defmethod emit-migration "0017-fix-layout-flex-dir"
  [data _]
  (emit-shape-fields
   data
   (fn [shape]
     (when (= :reverse-row (:layout-flex-dir shape))
       {:set {:layout-flex-dir :row-reverse}}))))

(defmethod emit-migration "0018-remove-unneeded-objects-from-components"
  [data _]
  (let [before (:components data)
        after  (:components (cfcp/remove-unneeded-objects-in-components (select-keys data [:id :components])))]
    (into []
          (keep (fn [[id component]]
                  (let [old    (get before id)
                        fields (cond-> {}
                                 ;; The processor removes the temporary container type.
                                 (contains? old :type) (assoc :remove [:type])
                                 (not= (find old :objects) (find component :objects))
                                 (assoc :objects-state (if (contains? component :objects) :map :absent)))]
                    (cond
                      (nil? old) (install-entry {:section :components} before id component)
                      (seq fields) (pcb/patch-entry {:section :components :id id} (assoc fields :op :modify))))))
          after)))

(defmethod emit-migration "0019-fix-missing-swap-slots"
  [data _]
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})]
    (second (cfcp/fix-missing-swap-slots data libraries true))))

(defmethod emit-migration "0020-sync-component-id-with-near-main"
  [data _]
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})]
    (second (cfcp/sync-component-id-with-ref-shape data libraries true))))

;; Re-run the 0019 and 0020 fixers after normalizing :component-root.
;; Migrations 0019 and 0020 missed shapes with an explicit :component-root
;; false because subcopy-head? expects nil. Normalize first, then re-run.
(defmethod emit-migration "0022-normalize-component-root-and-resync"
  [data _]
  (let [libraries          (if (:libs data)
                             (deref (:libs data))
                             {})
        [data roots]       (cfcp/normalize-component-root data true)
        [data slots]       (cfcp/fix-missing-swap-slots data libraries true)
        [_ component-refs] (cfcp/sync-component-id-with-ref-shape data libraries true)]
    (into (into roots slots) component-refs)))

;; The second version of this migration runs on the files that already
;; applied "0023-repair-token-themes-with-inexistent-sets": a theme can
;; reference a set that the library does not have when the theme is
;; written with an outdated view of the library, and that reference makes
;; the tokens status carry a nil set id (issue 13627).
(defmethod emit-migration "0023-repair-token-themes-with-inexistent-sets-v2"
  [data _]
  (let [before (select-keys data [:tokens-lib])
        after  (d/update-when before :tokens-lib ctob/fix-missing-sets-in-themes)
        fields (patches/diff-fields before after)]
    (cond-> []
      (seq fields) (conj (pcb/patch-data fields)))))

;; This will fix incorrectly created strokes from SVG imports
;; that have the stroke-cap at the shape level instead of at the stroke level
(defmethod emit-migration "0024b-fix-stroke-cap-placement"
  [data _]
  (letfn [(check-strokes [strokes]
            (->> strokes
                 (mapv (fn [stroke]
                         (cond-> stroke
                           (string? (:stroke-cap-start stroke))
                           (update :stroke-cap-start keyword)
                           (string? (:stroke-cap-end stroke))
                           (update :stroke-cap-end keyword))))))

          (fix-shape [shape]
            (let [cap-start (keyword (get shape :stroke-cap-start))
                  cap-end   (keyword (get shape :stroke-cap-end))]
              (if (or (some? cap-start) (some? cap-end))
                (-> shape
                    (dissoc :stroke-cap-start :stroke-cap-end)

                    (cond-> (seq (:strokes shape))
                      (update :strokes check-strokes)

                      (and (some? cap-start) (seq (:strokes shape)))
                      (assoc-in [:strokes 0 :stroke-cap-start] cap-start)

                      (and (some? cap-end) (seq (:strokes shape)))
                      (assoc-in [:strokes 0 :stroke-cap-end] cap-end)))
                shape)))]
    (emit-shape-fields
     data
     (fn [shape]
       (let [after  (fix-shape shape)
             fields (patches/diff-fields shape after)]
         (not-empty
          (cond-> fields
            (and (vector? (:strokes after)) (not (vector? (:strokes shape))))
            (assoc-in [:set :strokes] (:strokes after)))))))))

(defmethod emit-migration "0025-repair-empty-text-content"
  ;; Repair text shapes whose :content tree has empty/missing :children
  ;; at any of the three levels:
  ;;   Level 1: root with no paragraph-set
  ;;   Level 2: paragraph-set with no paragraph
  ;;   Level 3: paragraph with no span
  ;; Such shapes fail the backend `validate-shape` schema and would also
  ;; break the v2 editor's `cljs->dom` roundtrip. Re-seed the canonical
  ;; root -> paragraph-set -> paragraph -> span tree, preserving the
  ;; original root-level attributes (e.g. :vertical-align) when present.
  ;; Idempotent on healthy content.
  [data _]
  (let [default-span {:text "" :fills types.text/default-text-fills}
        default-paragraph {:type "paragraph" :children [default-span]}
        default-paragraph-set {:type "paragraph-set" :children [default-paragraph]}

        ;; Level 3: repair paragraph with empty/missing children
        repair-span (fn [span]
                      (if (and (map? span)
                               (string? (:text span)))
                        span
                        default-span))

        repair-paragraph (fn [paragraph]
                           (if (and (map? paragraph)
                                    (= "paragraph" (:type paragraph)))
                             (cond
                               ;; Children is nil or empty vector - seed with default span
                               (or (nil? (:children paragraph))
                                   (and (vector? (:children paragraph))
                                        (empty? (:children paragraph))))
                               (assoc paragraph :children [default-span])

                               ;; Children is a vector - repair any invalid spans
                               (vector? (:children paragraph))
                               (update paragraph :children
                                       (fn [children]
                                         (mapv repair-span children)))

                               ;; Children is not a vector - replace with default
                               :else
                               (assoc paragraph :children [default-span]))
                             default-paragraph))

        ;; Level 2: repair paragraph-set with empty/missing children
        repair-paragraph-set (fn [paragraph-set]
                               (if (and (map? paragraph-set)
                                        (= "paragraph-set" (:type paragraph-set)))
                                 (cond
                                   ;; Children is nil or empty vector - seed with default paragraph
                                   (or (nil? (:children paragraph-set))
                                       (and (vector? (:children paragraph-set))
                                            (empty? (:children paragraph-set))))
                                   (assoc paragraph-set :children [default-paragraph])

                                   ;; Children is a vector - repair any invalid paragraphs
                                   (vector? (:children paragraph-set))
                                   (update paragraph-set :children
                                           (fn [children]
                                             (mapv repair-paragraph children)))

                                   ;; Children is not a vector - replace with default
                                   :else
                                   (assoc paragraph-set :children [default-paragraph]))
                                 default-paragraph-set))

        ;; Repair content at all levels, handling all edge cases
        repair-content (fn [content]
                         (cond
                           ;; Content is not a valid root map - create default
                           ;; Preserve root-level attrs if content is a map
                           (or (nil? content)
                               (not (map? content))
                               (not= "root" (:type content)))
                           (merge types.text/default-root-attrs
                                  {:type "root"
                                   :children [default-paragraph-set]}
                                  (when (map? content)
                                    (select-keys content types.text/root-attrs)))

                           ;; Content is a valid root - repair all levels
                           :else
                           (let [children (if (and (vector? (:children content))
                                                   (seq (:children content)))
                                            (:children content)
                                            [default-paragraph-set])]
                             (merge types.text/default-root-attrs
                                    {:type "root"}
                                    (select-keys content types.text/root-attrs)
                                    {:children (mapv repair-paragraph-set children)}))))

        vector-children? (fn vector-children? [node depth]
                           (or (zero? depth)
                               (and (vector? (:children node))
                                    (every? #(vector-children? % (dec depth)) (:children node)))))]
    (emit-shape-fields
     data
     (fn [shape]
       (when (cfh/text-shape? shape)
         (let [before (:content shape)
               after  (repair-content before)]
           (when-not (and (= before after) (vector-children? before 3))
             {:set {:content after}})))))))

(defmethod emit-migration "0026-fix-svg-raw-shapes-uuids"
  ;; Before the svg-raw schema declared :shapes as a vector of uuid,
  ;; the JSON decoder had no type information for those child ids and
  ;; left them as plain strings on any round trip, so they got
  ;; persisted as strings. Once the schema was tightened, such files
  ;; fail schema validation; this migration parses the strings back
  ;; into uuid instances.
  [data _]
  (emit-container-changes
   data
   (fn [target objects]
     (let [put (into {}
                     (keep (fn [[id shape]]
                             (when (and (cfh/svg-raw-shape? shape) (contains? shape :shapes))
                               (let [before (:shapes shape)
                                     after  (mapv uuid/coerce before)]
                                 (when-not (and (vector? before) (= before after))
                                   [id (assoc shape :shapes after)])))))
                     objects)]
       ;; Coerce the IDs without certifying parent/child links. Missing
       ;; or invalid targets can still be repaired by a later step.
       (replace-objects target objects put)))))

(defmethod emit-migration "0027-separate-tokens-status"
  [data _]
  (if-let [tokens-lib (:tokens-lib data)]
    (let [before (select-keys data [:tokens-status])
          after  {:tokens-status (cfo/make-tokens-status-from-lib tokens-lib)}
          fields (patches/diff-fields before after)]
      (cond-> []
        (seq fields) (conj (pcb/patch-data fields))))
    []))

(defmethod emit-migration "0028-normalize-constrained-values"
  ;; Existing files can contain values outside the limits now shared by the UI
  ;; and file schemas. Normalize them before checking the migrated file.
  [data _]
  (letfn [(clamp-minimum [value minimum]
            (if (number? value)
              (max value minimum)
              value))

          (positive-or-default [value default]
            (if (and (number? value) (not (pos? value)))
              default
              value))

          (clamp-attrs [value attrs]
            (reduce #(d/update-when %1 %2 clamp-minimum 0) value attrs))

          (repair-vector [value repair-item]
            (if (vector? value)
              (mapv repair-item value)
              value))

          (repair-grid-params [params type]
            (cond
              (= type :square)
              (d/update-when params :size clamp-minimum 0.01)

              (#{:row :column} type)
              (d/update-when params :size clamp-minimum 1)

              :else
              params))

          (repair-grid [grid]
            (d/update-when grid :params repair-grid-params (:type grid)))

          (repair-default-grids [grids]
            (-> grids
                (d/update-when :square repair-grid-params :square)
                (d/update-when :row repair-grid-params :row)
                (d/update-when :column repair-grid-params :column)))

          (repair-grid-track [track]
            (d/update-when track :value clamp-minimum 0))

          (repair-export [export]
            (d/update-when export :scale positive-or-default 1))

          (repair-stroke [stroke]
            (clamp-attrs stroke [:stroke-width
                                 :stroke-width-top
                                 :stroke-width-right
                                 :stroke-width-bottom
                                 :stroke-width-left]))

          (repair-shadow [shadow]
            (d/update-when shadow :blur clamp-minimum 0))

          (repair-blur [blur]
            (d/update-when blur :value clamp-minimum 0))

          (repair-shape [shape]
            (-> shape
                (clamp-attrs [:r1 :r2 :r3 :r4
                              :layout-item-min-w :layout-item-max-w
                              :layout-item-min-h :layout-item-max-h])
                (d/update-when :layout-gap clamp-attrs [:row-gap :column-gap])
                (d/update-when :layout-padding clamp-attrs [:p1 :p2 :p3 :p4])
                (d/update-when :layout-grid-rows repair-vector repair-grid-track)
                (d/update-when :layout-grid-columns repair-vector repair-grid-track)
                (d/update-when :strokes repair-vector repair-stroke)
                (d/update-when :shadow repair-vector repair-shadow)
                (d/update-when :blur repair-blur)
                (d/update-when :background-blur repair-blur)
                (d/update-when :exports repair-vector repair-export)
                (d/update-when :grids repair-vector repair-grid)))

          (truncate-property-text [value]
            (if (and (string? value)
                     (> (count value) ctv/property-max-length))
              (subs value 0 ctv/property-max-length)
              value))

          (repair-variant-property [property]
            (-> property
                (d/update-when :name truncate-property-text)
                (d/update-when :value truncate-property-text)))

          (repair-container-attrs [container]
            (d/update-when container :variant-properties repair-vector repair-variant-property))

          (repair-page-attrs [page]
            (-> page
                (repair-container-attrs)
                (d/update-when :default-grids repair-default-grids)))

          (derive-record-changes [section attrs repair]
            (keep (fn [[id container]]
                    (let [before (select-keys container attrs)
                          fields (patches/diff-fields before (repair before))]
                      (when (seq fields)
                        (pcb/patch-entry {:section section :id id} (assoc fields :op :modify)))))
                  (get data section)))]

    (-> (emit-shape-transform data repair-shape)
        (into (derive-record-changes :pages-index [:variant-properties :default-grids] repair-page-attrs))
        (into (derive-record-changes :components [:variant-properties] repair-container-attrs)))))

(defmethod emit-migration "0029-move-background-blur-out-of-blur"
  ;; Before background blur got its own attribute, `:blur` accepted a
  ;; `:background-blur` type, so the editor and the plugin API saved those maps
  ;; under `:blur`. Once the shape schema was tightened, such files fail
  ;; validation; move the map to the `:background-blur` attribute. When the
  ;; shape already has a `:background-blur`, keep it and drop the mis-typed one.
  [data _]
  (emit-shape-fields
   data
   (fn [{:keys [blur] :as shape}]
     (when (= :background-blur (:type blur))
       (cond-> {:remove [:blur]}
         (not (contains? shape :background-blur))
         (assoc :set {:background-blur blur}))))))

(defmethod emit-migration "0030-remove-stroke-per-side-attr"
  ;; Individual stroke widths shipped with a `:stroke-per-side` boolean on every
  ;; stroke, telling the renderer and the CSS generator whether the four side
  ;; widths were meaningful. Comparing the sides answers that on its own, so
  ;; the attribute was dropped from the closed stroke schema and the toggle
  ;; became ephemeral editor state. Files written while it was still persisted
  ;; fail validation with an `:malli.core/extra-key` error; drop the attribute
  ;; and keep the side widths, which hold the real design data.
  [data _]
  (emit-shape-fields
   data
   (fn [{:keys [strokes]}]
     (when (some #(contains? % :stroke-per-side) strokes)
       {:set {:strokes (d/update-vals strokes #(dissoc % :stroke-per-side))}}))))

(defmethod emit-migration "0031-migrate-stroke-width-token-attr"
  ;; Stroke width tokens used to be applied to the single `:stroke-width` token
  ;; attribute, replaced by the four per-side attributes. The editor reads only
  ;; the new keys, so a file written before the change keeps the token on
  ;; `:stroke-width` and the token looks unapplied even though its value is
  ;; still set. Copy the legacy reference to every side (matching how applying
  ;; the token resolves all sides) and drop the old key. A side that already
  ;; carries a reference wins over the recycled global one.
  [data _]
  (emit-shape-fields
   data
   (fn [{:keys [applied-tokens]}]
     (when-some [token (:stroke-width applied-tokens)]
       (let [missing (remove #(contains? applied-tokens %) cto/per-side-stroke-width-keys)]
         {:tokens (cond-> {:remove [:stroke-width]}
                    (seq missing) (assoc :set (zipmap missing (repeat token))))})))))

;; A shape can point to an existing parent that does not list it in its
;; `:shapes`. Such shapes are unreachable from the root, and operations
;; that walk the tree through `:shapes` miss them; e.g. deleting a variant
;; also deleted its container, which looked empty, and left the other
;; variants pointing to a deleted parent. Add them back to their parent.
(defn- emit-tree-repair
  [target before after]
  (into []
        (keep (fn [[id shape]]
                (let [old    (get before id)
                      keys   [:name :shapes]
                      fields (patches/diff-fields (select-keys old keys)
                                                  (select-keys shape keys)
                                                  children-vectorized?)]
                  (when (seq fields)
                    (shape-field-change target id old fields)))))
        after))

(defmethod emit-migration "0032-fix-children-not-in-parent"
  [data _]
  (letfn [(get-unlisted-children [objects]
            ;; Returns a {parent-id -> [child-id]} map
            (let [listed (reduce-kv (fn [result id shape]
                                      (if-let [shapes (not-empty (:shapes shape))]
                                        (assoc result id (set shapes))
                                        result))
                                    {}
                                    objects)]
              (reduce-kv (fn [result id shape]
                           (let [parent-id (:parent-id shape)]
                             (if (and (not (cfh/root? shape))
                                      (contains? objects parent-id)
                                      (not (contains? (get listed parent-id) id)))
                               (update result parent-id (fnil conj []) id)
                               result)))
                         {}
                         objects)))

          (fix-objects [objects]
            (reduce-kv (fn [objects parent-id child-ids]
                         (update-in objects [parent-id :shapes] (fnil into []) child-ids))
                       objects
                       (get-unlisted-children objects)))

          (emit [target objects]
            (when (map? objects)
              (emit-tree-repair target objects (fix-objects objects))))]
    (emit-container-changes data emit)))

(defn- repair-shape-children
  [objects shape]
  (if-let [shapes (:shapes shape)]
    (let [shapes' (into []
                        (comp (keep uuid/coerce)
                              (filter #(contains? objects %))
                              (distinct))
                        shapes)]
      (if (and (vector? shapes) (= shapes shapes'))
        shape
        (assoc shape :shapes shapes')))
    shape))

(defn- repair-container-children
  [container]
  (d/update-when container :objects
                 (fn [objects]
                   ;; Only assoc the shapes that change, so an ObjectsMap is
                   ;; not marked as modified when nothing is repaired.
                   (reduce-kv (fn [result id shape]
                                (let [shape' (repair-shape-children objects shape)]
                                  (if (identical? shape shape')
                                    result
                                    (assoc result id shape'))))
                              objects
                              objects))))

(defmethod emit-migration "0033-normalize-main-instance-names-v3"
  [data _]
  ;; In penpot shape names always have "/" characters normalized with one space between and after,
  ;; to form paths. But this is not enforced and may be places that still admit names like
  ;; "Group/Name" or "Group   /   Name". With normal shapes this is not a problem. But for main
  ;; instances, the name of the root shape must match exactly the path+name of the component.
  ;; Here we normalize the names of all main instances, and a new file integrity validation has
  ;; been added to enforce this from now on.
  ;; Main instances in variants are a special case because they need to match the variant name.
  ;; Old files may also list in :shapes child ids stored as strings, nil, or ids that point to no
  ;; shape. They fail the shape schema and the uuid assert of get-shape, so the container is
  ;; repaired first (see `repair-container-children`). That repair is the reason for the `-v2`:
  ;; files that already applied the original migration need to run it again to get it.
  ;; A container that lost its root can keep a stub of it with no `:id`; the walk then starts
  ;; from the children of the stub. That, and the cycle guard below, are the reason for the
  ;; `-v3`, so every file runs the walk again, including the ones that applied the `-v2`.
  ;; A shape listed inside its own subtree (a cycle in `:shapes`) made the walk recurse forever
  ;; and fail with a StackOverflowError, and the render, the validation repair and the thumbnail
  ;; worker fail on it too. So the walk removes the cycle: a shape that lists itself or one of
  ;; its ancestors loses that id from its `:shapes`. It also keeps the ids it has visited, so a
  ;; shape listed by two parents is walked once.
  ;; A page stub is replaced by a real root before the walk: the stub is not a shape, so the
  ;; file schema check at the end of `migrate` would reject the file. A component has no
  ;; `uuid/zero` root and its schema accepts the stub, so it is only walked.
  (letfn [(repair-page-root [page]
            (let [objects (:objects page)
                  root    (get objects uuid/zero)]
              (if (and (some? root) (not (uuid? (:id root))))
                (assoc-in page [:objects uuid/zero] (ctp/make-root-shape objects))
                page)))

          (update-shape [ancestors [container visited :as state] shape-id]
            (if (contains? visited shape-id)
              state
              (update-new-shape ancestors [container (conj visited shape-id)] shape-id)))

          (remove-cycles [shape ancestors]
            (let [shapes  (:shapes shape)
                  shapes' (when (some ancestors shapes)
                            (into [] (remove ancestors) shapes))]
              (if shapes'
                (assoc shape :shapes shapes')
                shape)))

          (update-new-shape [ancestors [container visited] shape-id]
            (let [ancestors (conj ancestors shape-id)
                  shape     (ctn/get-shape container shape-id)
                  shape'    (cond
                              ;; Variant container must have a normalized name
                              (ctk/is-variant-container? shape)
                              (let [name       (:name shape)
                                    clean-name (cpn/clean-path name)
                                    clean-name (if (str/blank? clean-name)
                                                 "(empty)" ;; this may occur if the name contains only separators
                                                 clean-name)]
                                (if (= name clean-name)
                                  shape
                                  (assoc shape :name clean-name)))

                              ;; Main instance inside a variant must have the same name as the container
                              (ctk/main-instance? shape)
                              (if (ctk/is-variant? shape)
                                (let [variant-container (ctn/get-shape container (:parent-id shape))]
                                  (if (or (= (:name shape) (:name variant-container))
                                          (nil? variant-container))
                                    shape
                                    (assoc shape :name (:name variant-container))))

                                ;; Other main instances must have the same name as the path+name of the component
                                (let [component     (ctkl/get-component data (:component-id shape) true)
                                      expected-name (when component
                                                      (cpn/merge-path-item (:path component) (:name component)))]
                                  (if (or (= expected-name (:name shape))
                                          (nil? expected-name))
                                    shape
                                    (assoc shape :name expected-name))))

                              ;; Any other shape does not need processing
                              :else shape)
                  shape'    (remove-cycles shape' ancestors)]

              ;; Only assoc the shape when the normalization changed it, so an
              ;; ObjectsMap is not marked as modified, and the page is not
              ;; rewritten, when there is nothing to normalize.
              (reduce (partial update-shape ancestors)
                      [(if (identical? shape shape')
                         container
                         (ctt/set-shape container shape'))
                       visited]
                      (:shapes shape'))))

          (update-container
            [container]
            (let [container (repair-container-children container)
                  root      (ctn/get-container-root container)]
              (cond
                (uuid? (:id root))
                (first (update-shape #{} [container #{}] (:id root)))

                ;; A container that lost its root can keep a stub of it
                ;; made only of `:shapes`, with no `:id`. The stub is not
                ;; a shape, but its children are, so walk them instead.
                (some? root)
                (first (reduce (partial update-shape #{}) [container #{}] (:shapes root)))

                :else
                container)))
          (emit [target objects]
            (when (map? objects)
              (let [container (if (contains? target :page-id)
                                (get-in data [:pages-index (:page-id target)])
                                (get-in data [:components (:component-id target)]))
                    prepared  (cond-> container (contains? target :page-id) repair-page-root)
                    after     (:objects (update-container prepared))
                    root      (get after uuid/zero)
                    repaired? (not (identical? container prepared))]
                (cond-> (emit-tree-repair target objects (cond-> after repaired? (dissoc uuid/zero)))
                  repaired? (conj (install-entry target objects uuid/zero root))))))]
    (emit-container-changes data emit)))

(defmethod emit-migration "0034-fix-path-content-offset"
  [data _]
  ;; A path stores its geometry twice: the box (:selrect and :points) and the
  ;; drawing (:content), and the box is always derived from the drawing. Some
  ;; files have component copies whose drawing and box were moved apart, so
  ;; the drawing renders away from where the sidebar, the layouts and the
  ;; syncs place the shape. We move the content back onto the box. A path whose drawing
  ;; has another size than its box is not a displaced drawing, and is left as
  ;; it is.
  (let [tolerance 0.1]
    (emit-shape-fields
     data
     (fn [{:keys [selrect content] :as shape}]
       (when (and (cfh/path-shape? shape)
                  (some? selrect)
                  (some? (path.segment/content->selrect content)))
         (let [derived (:selrect (path/update-geometry shape))
               offset  (gpt/subtract (grc/rect->center selrect)
                                     (grc/rect->center derived))]
           (when (and (mth/close? (:width selrect) (:width derived) tolerance)
                      (mth/close? (:height selrect) (:height derived) tolerance)
                      (or (> (abs (:x offset)) tolerance)
                          (> (abs (:y offset)) tolerance)))
             {:set {:content (path/move-content content offset)}})))))))

(defmethod emit-migration "0035-fix-dangling-children"
  [data _]
  ;; A shape may list a child id that does not exist in the objects map of
  ;; the page or component that owns it (a dangling reference). Such a
  ;; reference is invalid: any operation that walks the shape tree through
  ;; the children lists trips on it, and the file cannot be migrated nor
  ;; opened. Here we remove the dangling ids from the children lists,
  ;; keeping every shape that really exists.
  (emit-container-changes
   data
   (fn [target objects]
     (keep (fn [[id {:keys [shapes] :as shape}]]
             (when (contains? shape :shapes)
               (let [children (filterv #(contains? objects %) shapes)]
                 (when (or (not (vector? shapes)) (not= shapes children))
                   (l/trc :hint "fix dangling children"
                          :container (str (first (vals target)))
                          :shape-id (str id)
                          :removed (remove #(contains? objects %) shapes))
                   (shape-field-change target id shape {:set {:shapes children}})))))
           objects))))

(defmethod emit-migration "0037-fix-shape-svg-attrs-and-defs-v2"
  ;; Stored svg attribute keys are kebab-case (issue #11947): the v3 reader
  ;; already outputs kebab and birth normalizes any outside spelling, so
  ;; export/import converges to the same state. Old birth and the cleaner
  ;; era stored camelCase React prop names instead, which the reader
  ;; kebab-ized on import beyond repair. Convert with the same birth
  ;; transforms: `:svg-attrs` and `:svg-defs` node attrs go through
  ;; the whitelist+kebab transform (unknown attrs drop, same as birth),
  ;; while svg-raw `:content` attrs are kebab-ized spelling-only (unknown
  ;; keys kept: the sidebar reads keys outside the whitelist). Kebab
  ;; input passes through unchanged, so re-running is safe. This replaces
  ;; "0021-fix-shape-svg-attrs" and "0035-fix-shape-svg-attrs-and-defs"
  ;; (ids withdrawn from `available-migrations` below): files that
  ;; recorded either migrate again through this one. 0035 was withdrawn
  ;; because a client that loaded a file before 0035 ran could still save
  ;; camelCase keys into it afterwards (#13107).
  ;; Node tags in defs and svg-raw content are stored as keywords; files
  ;; that hold them as strings get them converted here, since the closed
  ;; node schemas reject strings. `:svg-transform` held as a plain map
  ;; becomes a matrix, because the svg defs renderer multiplies it as one.
  ;; Non-lowercase XML ids stay lossy: the reader lowercases them before
  ;; anything runs.
  ;; v2 replaces "0037-fix-shape-svg-attrs-and-defs" (withdrawn): that
  ;; version kept svg nodes the closed schema rejects, such as an uploaded
  ;; svg root stored as a def with its upload keys, and those files failed
  ;; to open in 2.20.0. `normalize-shape` now repairs or drops them; files
  ;; that recorded the old id run this one again, which is safe since
  ;; normalized shapes pass through unchanged.
  [data _]
  (some-> cfeat/*new* (swap! conj "fdata/shape-data-type"))
  (emit-shape-fields data #(not-empty (patches/diff-fields % (csvg/normalize-shape %)))))

(defmethod emit-migration "0036-clear-nil-keys-in-objects"
  [data _]
  ;; Soft-delete can leave a nil key in `:objects` (gsh/move on a missing
  ;; main, then index-by :id). That fails the file schema on duplicate-file
  ;; (#12336). "legacy-36" did the same cleanup but its id was withdrawn
  ;; from `available-migrations` below: files that recorded it migrate
  ;; again through this one.
  (emit-container-changes
   data
   (fn [target objects]
     (when (contains? objects nil)
       (l/trc :hint "clear nil key in objects" :container-id (first (vals target)))
       [(pcb/patch-entry (assoc target :id nil) {:op :delete})]))))

;; Property names and values used to accept `,` and `=`. The formula
;; editor treats those as separators, and a later edit strips them.
;; Files saved before that strip can also hold two identical names, two
;; identical value combinations, or a label that was not saved with the
;; values. Rewrite the text in place and refresh the label. On a clash,
;; the variant at the top of the layers panel keeps its values.
(defn- variant-container-entries
  [data]
  (concat
   (for [page  (vals (:pages-index data))
         shape (vals (:objects page))
         :when (ctk/is-variant-container? shape)]
     {:objects   (:objects page)
      :container shape})
   (for [component (vals (:components data))
         shape     (vals (:objects component))
         :when     (ctk/is-variant-container? shape)]
     {:objects   (:objects component)
      :container shape})))

(defmethod emit-migration "0038-sanitize-variant-property-text"
  [data _]
  (let [entries  (variant-container-entries data)
        used-ids (into #{}
                       (comp (mapcat (fn [{:keys [objects container]}]
                                       (cfv/qualifying-variant-members data objects container)))
                             (map :component-id))
                       entries)
        [candidate members]
        (reduce (fn [[candidate members] {:keys [objects container]}]
                  (let [items (cfv/get-variant-members-props candidate objects container ctv/sanitize-properties-set)]
                    [(reduce (fn [candidate {:keys [component props]}]
                               (cfv/update-variant-properties candidate component (constantly props)))
                             candidate
                             items)
                     (into members (map :component-id) items)]))
                [data #{}]
                entries)
        others (->> (vals (:components candidate))
                    (filter ctk/is-variant?)
                    (remove #(contains? used-ids (:id %))))
        result (reduce cfv/sanitize-variant-component candidate others)
        members (into members (map :id) others)]
    (into []
          (mapcat
           (fn [id]
             (let [component (get-in data [:components id])
                   shape     (cfv/get-variant-main-shape data component)
                   attrs     #(select-keys (get-in % [:components id]) [:variant-properties])
                   fields    (patches/diff-fields (attrs data) (attrs result))
                   updated   (cfv/get-variant-main-shape result component)
                   label     (patches/diff-fields (select-keys shape [:variant-name])
                                                  (select-keys updated [:variant-name]))]
               (cond-> []
                 (seq fields)
                 (conj (pcb/patch-entry {:section :components :id id} (assoc fields :op :modify)))

                 (seq label)
                 (conj (shape-field-change (if (:deleted component)
                                             {:component-id id}
                                             {:page-id (:main-instance-page component)})
                                           (:main-instance-id component) shape label))))))
          (sort members))))

;; The board name and each main's layer name are already normalized.
;; The library entry could still carry the previous path. Point every
;; member of the board at that board name.
(defmethod emit-migration "0039-align-variant-component-names"
  [data _]
  (let [components (:components data)
        align-container
        (fn [updates {:keys [objects container]}]
          (let [board-name       (or (:name container) "")
                [path item-name] (cpn/split-group-name board-name)]
            (reduce (fn [updates child-id]
                      (let [child     (get objects child-id)
                            id        (:component-id child)
                            component (get updates id (get components id))]
                        (if (and (ctk/is-variant? child)
                                 (= (:id container) (:variant-id child))
                                 (some? component)
                                 (= (:id container) (:variant-id component))
                                 (not= board-name
                                       (cpn/merge-path-item (:path component) (:name component))))
                          (let [id (:id component)]
                            (assoc updates id (assoc (get updates id (get components id))
                                                     :path path :name item-name)))
                          updates)))
                    updates
                    (:shapes container))))
        updates (reduce align-container {} (variant-container-entries data))]
    (into []
          (keep (fn [[id component]]
                  (if-let [before (get components id)]
                    (when-let [fields (not-empty (patches/diff-fields (select-keys before [:name :path])
                                                                      (select-keys component [:name :path])))]
                      (pcb/patch-entry {:section :components :id id} (assoc fields :op :modify)))
                    (install-entry {:section :components} components id component))))
          updates)))

;; Layout children saved at the 0.01 px minimum (issue 13353) get back an
;; exact size: the sizing of their main, the stored layout of a text, or a
;; hug board whose content got one of those. The layout then sizes them.
;; Every other shape stays as it is.
(defmethod emit-migration "0040-repair-collapsed-layout-children"
  [data _]
  (let [file {:id (:id data) :data data}
        libs (some-> (:libs data) deref)]
    (into []
          (mapcat (fn [[page-id page]]
                    (let [{:keys [objects ids]} (clc/repair-page file page libs)
                          before (:objects page)]
                      (when (and (seq ids) (not (identical? before objects)))
                        (patches/derive-objects {:page-id page-id} before objects)))))
          (:pages-index data))))

;; A transform that blew up could save a shape far outside the range the
;; file schema accepts (e.g. :x 1.0E13), and then the whole file fails to
;; load. Rebuild the box of such a shape: keep every valid value, move an
;; invalid x or y to its board origin (0 when the board is missing or
;; invalid too) and give an invalid width or height 100. Reset the
;; rotation and transform and drop the text layout, which the workspace
;; recalculates. Paths and bools take their box from their content, so
;; this reset cannot repair them: a path or bool with out-of-range
;; geometry still blocks the file.
(def ^:private default-repaired-size 100)

(defn- out-of-range?
  [v]
  (and (number? v) (not (sm/valid-safe-number? v))))

(defn- out-of-range-geometry?
  [{:keys [selrect points] :as shape}]
  (or (out-of-range? (:x shape))
      (out-of-range? (:y shape))
      (out-of-range? (:width shape))
      (out-of-range? (:height shape))
      (out-of-range? (:rotation shape))
      (some out-of-range? (vals selrect))
      (some (fn [{:keys [x y]}] (or (out-of-range? x) (out-of-range? y))) points)
      (some #(some out-of-range? ((juxt :a :b :c :d :e :f) %))
            [(:transform shape) (:transform-inverse shape)])
      (some #(some out-of-range? ((juxt :x :y :width :height) %))
            (:position-data shape))))

(defn- reset-geometry
  [objects {:keys [x y width height] :as shape}]
  (let [frame   (get objects (:frame-id shape))
        valid   (fn [v default] (if (sm/valid-safe-number? v) v default))
        x       (valid x (valid (:x frame) 0))
        y       (valid y (valid (:y frame) 0))
        width   (valid width default-repaired-size)
        height  (valid height default-repaired-size)
        selrect (grc/make-rect x y width height)]
    (-> shape
        (assoc :x x :y y :width width :height height)
        (assoc :selrect selrect)
        (assoc :points (grc/rect->points selrect))
        (assoc :rotation 0)
        (assoc :transform (gmt/matrix))
        (assoc :transform-inverse (gmt/matrix))
        (assoc :flip-x nil)
        (assoc :flip-y nil)
        (dissoc :position-data))))

(defmethod emit-migration "0041-reset-out-of-range-geometry"
  [data _]
  (emit-container-changes
   data
   (fn [target objects]
     (keep (fn [[id shape]]
             (when (and (not (cfh/path-shape? shape))
                        (not (cfh/bool-shape? shape))
                        (out-of-range-geometry? shape))
               (l/trc :hint "reset out-of-range geometry"
                      :container (str (first (vals target)))
                      :shape-id (str id))
               (shape-field-change target id shape (patches/diff-fields shape (reset-geometry objects shape)))))
           objects))))

(defmethod emit-migration normalize-page-flows-id
  [data _]
  (emit-page-flow-changes data ctp/recover-page-flows))

(defmethod emit-migration "0044-repair-stored-page-flows"
  [data _]
  (emit-page-flow-changes data ctp/recover-page-flows))

(defmethod emit-migration "0045-convert-component-overrides"
  ;; The swaps, text overrides and flips of copies in the form of older files.
  ;; It leaves the converted ones as they are, so it can run on a file again.
  ;; Keep this exact id: the previous version removes it from the files it
  ;; saves, so that they are converted again.
  [data _]
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})
        updated   (cfcp/convert-component-overrides data libraries)]
    ;; Deferred conversion is an import-time signal, not document redo.
    (with-meta (patches/derive-data data updated) (meta updated))))

(defmethod emit-migration "0048-repair-svg-attr-maps"
  ;; Some imported files hold an svg attribute other than `:style` as a map
  ;; an old reader split out of its text, as `{:url(#filter_2) nil}` for
  ;; `filter: url(#filter_2)`, which the attribute schema, taking only
  ;; scalars there, rejects. A reference to one of the shape's defs becomes
  ;; that reference again, to the defs id as stored, which 0037 may have
  ;; kebab-cased in the map; any other map value drops.
  [data _]
  (letfn [(id-key [id]
            (-> (str id) (str/replace #"^[#-]+" "") (str/replace "_" "-") (str/lower)))

          (def-reference [shape value]
            (when-let [[_ id] (re-find #"url\(#?([^)\s\"]+)\)" (pr-str value))]
              (when-let [def-id (some #(when (= (id-key %) (id-key id)) %) (keys (:svg-defs shape)))]
                (str "url(#" def-id ")"))))

          (repair-attrs [shape attrs]
            (reduce-kv (fn [attrs k v]
                         (if (and (map? v) (not= k :style))
                           (if-let [reference (def-reference shape v)]
                             (assoc attrs k reference)
                             (dissoc attrs k))
                           attrs))
                       attrs
                       attrs))

          (migrate-shape [shape]
            (if (map? (:svg-attrs shape))
              (update shape :svg-attrs #(repair-attrs shape %))
              shape))]
    (emit-shape-transform data migrate-shape)))

(def available-migrations
  (into (d/ordered-set)
        ["legacy-2"
         "legacy-3"
         "legacy-5"
         "legacy-6"
         "legacy-7"
         "legacy-8"
         "legacy-9"
         "legacy-10"
         "legacy-11"
         "legacy-12"
         "legacy-13"
         "legacy-14"
         "legacy-16"
         "legacy-17"
         "legacy-18"
         "legacy-19"
         "legacy-25"
         "legacy-26"
         "legacy-27"
         "legacy-28"
         "legacy-29"
         "legacy-31"
         "legacy-32"
         "legacy-33"
         "legacy-34"
         "legacy-37"
         "legacy-38"
         "legacy-39"
         "legacy-40"
         "legacy-41"
         "legacy-42"
         "legacy-43"
         "legacy-44"
         "legacy-45"
         "legacy-46"
         "legacy-47"
         "legacy-48"
         "legacy-49"
         "legacy-50"
         "legacy-51"
         "legacy-52"
         "legacy-53"
         "legacy-54"
         "legacy-55"
         "legacy-56"
         "legacy-57"
         "legacy-59"
         "legacy-62"
         "legacy-65"
         "legacy-66"
         "legacy-67"
         "0001-remove-tokens-from-groups"
         "0002-normalize-bool-content-v2"
         "0002-clean-shape-interactions"
         "0003-fix-root-shape"
         "0003-convert-path-content-v2"
         "0005-deprecate-image-type"
         "0006-fix-old-texts-fills"
         "0008-fix-library-colors-v4"
         "0009-clean-library-colors"
         "0009-add-partial-text-touched-flags"
         "0010-fix-swap-slots-pointing-non-existent-shapes"
         "0011-fix-invalid-text-touched-flags"
         "0012-fix-position-data"
         "0013-fix-component-path"
         "0013-clear-invalid-strokes-and-fills"
         "0014-fix-tokens-lib-duplicate-ids"
         "0014-clear-components-nil-objects"
         "0015-fix-text-attrs-blank-strings"
         "0015-clean-shadow-color"
         "0016-copy-fills-from-position-data-to-text-node"
         "0017-fix-layout-flex-dir"
         "0018-remove-unneeded-objects-from-components"
         "0019-fix-missing-swap-slots"
         "0020-sync-component-id-with-near-main"
         "0022-normalize-component-root-and-resync"
         "0023-repair-token-themes-with-inexistent-sets-v2"
         "0024b-fix-stroke-cap-placement"
         "0025-repair-empty-text-content"
         "0026-fix-svg-raw-shapes-uuids"
         "0027-separate-tokens-status"
         "0028-normalize-constrained-values"
         "0029-move-background-blur-out-of-blur"
         "0030-remove-stroke-per-side-attr"
         "0031-migrate-stroke-width-token-attr"
         "0032-fix-children-not-in-parent"
         "0033-normalize-main-instance-names-v3"
         "0034-fix-path-content-offset"
         "0035-fix-dangling-children"
         "0036-clear-nil-keys-in-objects"
         "0037-fix-shape-svg-attrs-and-defs-v2"
         "0038-sanitize-variant-property-text"
         "0039-align-variant-component-names"
         "0040-repair-collapsed-layout-children"
         "0041-reset-out-of-range-geometry"
         "0042-deprecate-image-type"
         normalize-page-flows-id
         "0044-repair-stored-page-flows"
         "0045-convert-component-overrides"
         "0048-repair-svg-attr-maps"]))
