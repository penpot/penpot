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
   [app.common.files.changes :as cpc]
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

(defmulti migrate-data
  "A reduce function that responsible to apply a migration identified by `id`."
  (fn [_data id] id))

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

(defn- normalize-file-page-flows
  [data normalize-page]
  (d/update-when data :pages-index
                 (fn [pages]
                   (reduce-kv (fn [result id page]
                                (let [updated (normalize-page page)]
                                  (if (identical? updated page)
                                    result
                                    (assoc result id updated))))
                              pages
                              pages))))

(defn migrate
  [{:keys [id] :as file} libs]

  (let [diff
        (set/difference available-migrations (:migrations file))

        recover-legacy-flows?
        (contains? diff "legacy-55")

        data (-> (:data file)
                 (assoc :libs libs))

        data
        (reduce (fn [data migration]
                  (if (and recover-legacy-flows? (= migration normalize-page-flows-id))
                    (normalize-file-page-flows data #(ctp/recover-page-flows % true))
                    (migrate-data data migration)))
                data
                diff)

        ;; Legacy-57 can remove pages before flow validation. If only the old
        ;; flow source is pending, recover it here without rerunning 0043.
        data
        (if (and recover-legacy-flows? (not (contains? diff normalize-page-flows-id)))
          (normalize-file-page-flows data
                                     (fn [page]
                                       (if (contains? page :flows)
                                         page
                                         (ctp/recover-page-flows page true))))
          data)

        data
        (-> data
            (assoc :id id)
            (dissoc :version)
            (dissoc :libs)
            (ctf/check-file-data))]

    (-> file
        (assoc :data data)
        ;; `:migrations` is an ordered set everywhere; keep it that way
        ;; even if a caller hands a plain set.
        (update :migrations #(into (d/ordered-set) (set/union % diff)))
        (vary-meta assoc ::migrated (not-empty diff)))))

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

(defmethod migrate-data "legacy-2"
  [data _]
  (letfn [(update-object [object]
            (d/update-when object :shapes
                           (fn [shapes]
                             (if (seq? shapes)
                               (into [] shapes)
                               shapes))))
          (update-page [page]
            (update page :objects d/update-vals update-object))]

    (update data :pages-index d/update-vals update-page)))

(defmethod migrate-data "legacy-3"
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

          (update-page [page]
            (update page :objects d/update-vals update-object))]

    (update data :pages-index d/update-vals update-page)))

;; Put the id of the local file in :component-file in instances of
;; local components
(defmethod migrate-data "legacy-5"
  [data _]
  (letfn [(update-object [object]
            (if (and (some? (:component-id object))
                     (nil? (:component-file object)))
              (assoc object :component-file (:id data))
              object))

          (update-page [page]
            (update page :objects d/update-vals update-object))]

    (update data :pages-index d/update-vals update-page)))

;; Fixes issues with selrect/points for shapes with width/height =
;; 0 (line-like paths)
(defmethod migrate-data "legacy-6"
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
              shape))

          (update-container [container]
            (d/update-when container :objects d/update-vals fix-line-paths))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

;; Remove interactions pointing to deleted frames
(defmethod migrate-data "legacy-7"
  [data _]
  (letfn [(update-object [page object]
            (d/update-when object :interactions
                           (fn [interactions]
                             (filterv #(get-in page [:objects (:destination %)]) interactions))))

          (update-page [page]
            (update page :objects d/update-vals (partial update-object page)))]

    (update data :pages-index d/update-vals update-page)))

;; Remove groups without any shape, both in pages and components
(defmethod migrate-data "legacy-8"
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
                      (d/without-nils))))))]

    (-> data
        (update :pages-index d/update-vals clean-container)
        (d/update-when :components d/update-vals clean-container))))

(defmethod migrate-data "legacy-9"
  [data _]
  (letfn [(find-empty-groups [objects]
            (->> (vals objects)
                 (filter (fn [shape]
                           (and (= :group (:type shape))
                                (or (empty? (:shapes shape))
                                    (every? (fn [child-id]
                                              (not (contains? objects child-id)))
                                            (:shapes shape))))))
                 (map :id)))

          (calculate-changes [[page-id page]]
            (let [objects (:objects page)
                  eids    (find-empty-groups objects)]

              (map (fn [id]
                     {:type :del-obj
                      :page-id page-id
                      :id id})
                   eids)))]

    (loop [data data]
      (let [changes (mapcat calculate-changes (:pages-index data))]
        (if (seq changes)
          (recur (cpc/process-changes data changes))
          data)))))

(defmethod migrate-data "legacy-10"
  [data _]
  (letfn [(update-page [page]
            (d/update-in-when page [:objects uuid/zero] dissoc :points :selrect))]
    (update data :pages-index d/update-vals update-page)))

(defmethod migrate-data "legacy-11"
  [data _]
  (letfn [(update-object [objects shape]
            (if (cfh/frame-shape? shape)
              (d/update-when shape :shapes (fn [shapes]
                                             (filterv (fn [id] (contains? objects id)) shapes)))
              shape))

          (update-page [page]
            (update page :objects (fn [objects]
                                    (update-vals objects (partial update-object objects)))))]

    (update data :pages-index d/update-vals update-page)))

(defmethod migrate-data "legacy-12"
  [data _]
  (letfn [(update-grid [grid]
            (cond-> grid
              (= :auto (:size grid))
              (assoc :size nil)))

          (update-page [page]
            (d/update-in-when page [:options :saved-grids] d/update-vals update-grid))]

    (update data :pages-index d/update-vals update-page)))

;; Add rx and ry to images
(defmethod migrate-data "legacy-13"
  [data _]
  (letfn [(fix-radius [shape]
            (if-not (or (contains? shape :rx) (contains? shape :r1))
              (-> shape
                  (assoc :rx 0)
                  (assoc :ry 0))
              shape))

          (update-object [object]
            (cond-> object
              (cfh/image-shape? object)
              (fix-radius)))

          (update-page [page]
            (update page :objects d/update-vals update-object))]

    (update data :pages-index d/update-vals update-page)))

(defmethod migrate-data "legacy-14"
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
                    (d/without-nils)))))]
    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-16"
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
              (assign-fills)))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-17"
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
                        (= 1 opacity-old opacity-new)))))

          (update-object [object]
            (cond-> object
              (affected-object? object)
              (assoc :fills [])))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

;; Remove position-data to solve a bug with the text positioning
(defmethod migrate-data "legacy-18"
  [data _]
  (letfn [(update-object [object]
            (cond-> object
              (cfh/text-shape? object)
              (dissoc :position-data)))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-19"
  [data _]
  (letfn [(update-object [object]
            (cond-> object
              (and (cfh/text-shape? object)
                   (d/not-empty? (:position-data object))
                   (not (gsht/overlaps-position-data? object (:position-data object))))
              (dissoc :position-data)))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-25"
  [data _]
  (some-> cfeat/*new* (swap! conj "fdata/shape-data-type"))
  (letfn [(update-object [object]
            (if (cfh/root? object)
              object
              (-> object
                  (update :selrect grc/make-rect)
                  (cts/create-shape))))
          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]
    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-26"
  [data _]
  (letfn [(update-object [object]
            (cond-> object
              (nil? (:transform object))
              (assoc :transform (gmt/matrix))

              (nil? (:transform-inverse object))
              (assoc :transform-inverse (gmt/matrix))))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-27"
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
                  (dissoc :saved-component-root?))))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-28"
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
              (assoc object :frame-id calculated-frame-id)))

          (update-container [container]
            (d/update-when container :objects #(update-vals % (partial update-object %))))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-29"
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
                (update :content #(types.text/transform-nodes invalid-node? fix-node %)))))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-31"
  [data _]
  (letfn [(update-object [object]
            (cond-> object
              (contains? object :use-for-thumbnail?)
              (-> (assoc :use-for-thumbnail (:use-for-thumbnail? object))
                  (dissoc :use-for-thumbnail?))))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]
    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-32"
  [data _]
  (some-> cfeat/*new* (swap! conj "fdata/shape-data-type"))
  (letfn [(update-object [object]
            (as-> object object
              (if (contains? object :svg-attrs)
                (update object :svg-attrs csvg/attrs->props)
                object)
              (if (contains? object :svg-viewbox)
                (update object :svg-viewbox grc/make-rect)
                object)))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-33"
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
              object))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]
    (-> data
        (update :pages-index d/update-vals update-container))))

(defmethod migrate-data "legacy-34"
  [data _]
  (letfn [(update-object [object]
            (if (or (cfh/path-shape? object)
                    (cfh/bool-shape? object))
              (dissoc object :x :y :width :height)
              object))
          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]
    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-37"
  [data _]
  (d/without-nils data))

(defmethod migrate-data "legacy-38"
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
                shape)))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-39"
  [data _]
  (letfn [(update-shape [shape]
            (cond
              (and (cfh/bool-shape? shape)
                   (not (contains? shape :bool-content)))
              (assoc shape :bool-content [])

              (and (cfh/path-shape? shape)
                   (not (contains? shape :content)))
              (assoc shape :content [])

              :else
              shape))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-40"
  [data _]
  (letfn [(update-shape [{:keys [content shapes] :as shape}]
            ;; Fix frame shape that in reallity is a path shape
            (if (and (cfh/frame-shape? shape)
                     (contains? shape :selrect)
                     (seq content)
                     (not (seq shapes))
                     (contains? (first content) :command))
              (-> shape
                  (assoc :type :path)
                  (assoc :x nil)
                  (assoc :y nil)
                  (assoc :width nil)
                  (assoc :height nil))
              shape))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-41"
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
              shape))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-42"
  [data _]
  (letfn [(update-object [object]
            (if (and (or (cfh/frame-shape? object)
                         (cfh/group-shape? object)
                         (cfh/bool-shape? object))
                     (not (:shapes object)))
              (assoc object :shapes [])
              object))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(def ^:private valid-fill?
  (sm/lazy-validator types.fills/schema:fill))

(defmethod migrate-data "legacy-43"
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

          (update-object [object]
            (if (cfh/text-shape? object)
              (update object :content #(types.text/transform-nodes types.text/is-content-node? update-text-node %))
              object))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-44"
  [data _]
  (letfn [(fix-shadow [shadow]
            (let [color (if (string? (:color shadow))
                          {:color (:color shadow)
                           :opacity 1}
                          (d/without-nils (:color shadow)))]
              (assoc shadow :color color)))

          (update-object [object]
            (let [xform (comp (map fix-shadow)
                              (filter ctss/valid-shadow?))]
              (d/update-when object :shadow #(into [] xform %))))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]
    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-45"
  [data _]
  (letfn [(fix-shape [shape]
            (let [frame-id  (or (:frame-id shape)
                                uuid/zero)
                  parent-id (or (:parent-id shape)
                                frame-id)]
              (assoc shape :frame-id frame-id
                     :parent-id parent-id)))

          (update-container [container]
            (d/update-when container :objects d/update-vals fix-shape))]
    (-> data
        (update :pages-index d/update-vals update-container))))

(defmethod migrate-data "legacy-46"
  [data _]
  (letfn [(update-object [object]
            (dissoc object :thumbnail))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]
    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-47"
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
                shape)))

          (update-page [page]
            (d/update-when page :objects d/update-vals (partial fix-shape page)))]
    (-> data
        (update :pages-index d/update-vals update-page))))

(defmethod migrate-data "legacy-48"
  [data _]
  (letfn [(fix-shape [shape]
            (let [swap-slot (cfss/get-swap-slot shape)]
              (if (and (some? swap-slot)
                       (not (ctk/subcopy-head? shape)))
                (cfss/remove-swap-slot shape)
                shape)))

          (update-page [page]
            (d/update-when page :objects d/update-vals fix-shape))]
    (-> data
        (update :pages-index d/update-vals update-page))))

;; Remove hide-in-viewer for shapes that are origin or destination of an interaction
(defmethod migrate-data "legacy-49"
  [data _]
  (letfn [(update-object [destinations object]
            (cond-> object
              (or (:interactions object)
                  (contains? destinations (:id object)))
              (dissoc object :hide-in-viewer)))

          (update-page [page]
            (let [destinations (->> page
                                    :objects
                                    (vals)
                                    (mapcat :interactions)
                                    (map :destination)
                                    (set))]
              (update page :objects d/update-vals (partial update-object destinations))))]

    (update data :pages-index d/update-vals update-page)))

;; This migration mainly fixes paths with curve-to segments
;; without :c1x :c1y :c2x :c2y properties. Additionally, we found a
;; case where the params instead to be plain hash-map, is a points
;; instance. This migration normalizes all params to plain map.

(defmethod migrate-data "legacy-50"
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

        update-shape
        (fn [shape]
          (if (cfh/path-shape? shape)
            (d/update-when shape :content (fn [content] (mapv update-segment content)))
            shape))

        update-container
        (fn [page]
          (d/update-when page :objects d/update-vals update-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-51"
  [data _]
  (let [update-colors
        (fn [colors]
          (into {} (filter #(-> % val types.color/valid-library-color?) colors)))]
    (d/update-when data :colors update-colors)))

(defmethod migrate-data "legacy-52"
  [data _]
  (letfn [(update-shape [shape]
            (if (= :no-wrap (:layout-wrap-type shape))
              (assoc shape :layout-wrap-type :nowrap)
              shape))

          (update-page [page]
            (d/update-when page :objects d/update-vals update-shape))]

    (update data :pages-index d/update-vals update-page)))

(defmethod migrate-data "legacy-53"
  [data _]
  (migrate-data data "legacy-26"))

;; Fixes shapes with invalid colors in shadow: it first tries a non
;; destructive fix, and if it is not possible, then, shadow is removed
(defmethod migrate-data "legacy-54"
  [data _]
  (letfn [(fix-shadow [shadow]
            (update shadow :color d/without-nils))

          (update-shape [shape]
            (let [xform (comp (map fix-shadow)
                              (filter ctss/valid-shadow?))]
              (d/update-when shape :shadow #(into [] xform %))))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

;; This migration moves page options to the page level
(defmethod migrate-data "legacy-55"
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

    (update data :pages-index d/update-vals update-page)))

(defmethod migrate-data "legacy-56"
  [data _]
  (letfn [(fix-fills [object]
            (d/update-when object :fills (partial filterv valid-fill?)))

          (update-object [object]
            (-> object
                (fix-fills)

                ;; If shape contains shape-ref but has a nil value, we
                ;; should remove it from shape object
                (cond-> (and (contains? object :shape-ref)
                             (nil? (get object :shape-ref)))
                  (dissoc :shape-ref))

                ;; The text shape also can has fills on the text
                ;; fragments so we need to fix fills there
                (cond-> (cfh/text-shape? object)
                  (update :content (partial types.text/transform-nodes types.text/is-content-node? fix-fills)))))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))


(defmethod migrate-data "legacy-57"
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

          (update-page [page]
            (d/update-when page :comment-thread-positions fix-thread-positions))]

    (-> data
        (update :pages (fn [pages] (into [] (remove nil?) pages)))
        (update :pages-index dissoc nil)
        (update :pages-index d/update-vals update-page))))

(defmethod migrate-data "legacy-59"
  [data _]
  (letfn [(fix-touched [elem]
            (cond-> elem (string? elem) keyword))

          (update-shape [shape]
            (d/update-when shape :touched #(into #{} (map fix-touched) %)))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-62"
  [data _]
  (let [xform-cycles-ids
        (comp (filter #(= (:id %) (:shape-ref %)))
              (map :id))

        remove-cycles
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

            (reduce-kv (fn [objects id shape]
                         (if (contains? to-detach id)
                           (assoc objects id (ctk/detach-shape shape))
                           objects))
                       objects
                       objects)))

        update-component
        (fn [component]
          ;; we only have encounter this on deleted components,
          ;; so the relevant objects are inside the component
          (d/update-when component :objects remove-cycles))]

    (d/update-when data :components d/update-vals update-component)))

(defmethod migrate-data "legacy-65"
  [data _]
  (let [update-object
        (fn [object]
          (d/update-when object :plugin-data d/without-nils))

        update-page
        (fn [page]
          (-> (update-object page)
              (update :objects d/update-vals update-object)))]

    (-> data
        (update-object)
        (update :pages-index d/update-vals update-page)
        (d/update-when :colors d/update-vals update-object)
        (d/update-when :typographies d/update-vals update-object)
        (d/update-when :components d/update-vals update-object))))

(defmethod migrate-data "legacy-66"
  [data _]
  (letfn [(update-object [object]
            (if (and (:rx object) (not (:r1 object)))
              (-> object
                  (assoc :r1 (:rx object))
                  (assoc :r2 (:rx object))
                  (assoc :r3 (:rx object))
                  (assoc :r4 (:rx object)))
              object))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "legacy-67"
  [data _]
  (letfn [(update-object [object]
            (d/update-when object :shadow #(into [] (reverse %))))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0001-remove-tokens-from-groups"
  [data _]
  (letfn [(update-object [object]
            (cond-> object
              (and (= :group (:type object))
                   (contains? (:applied-tokens object) :fill))
              (assoc :fills [])
              (and (= :group (:type object))
                   (contains? object :applied-tokens))
              (dissoc :applied-tokens)))

          (update-page [page]
            (d/update-when page :objects d/update-vals update-object))]

    (update data :pages-index d/update-vals update-page)))

(defmethod migrate-data "0002-clean-shape-interactions"
  [data _]
  (let [decode-fn   (sm/decoder ctsi/schema:interaction sm/json-transformer)
        validate-fn (sm/validator ctsi/schema:interaction)

        xform
        (comp
         (map decode-fn)
         (filter validate-fn))

        update-object
        (fn [object]
          (d/update-when object :interactions
                         (fn [interactions]
                           (into [] xform interactions))))

        update-container
        (fn [container]
          (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0002-normalize-bool-content-v2"
  [data _]
  (letfn [(update-object [object]
            (if (cfh/bool-shape? object)
              (if (contains? object :content)
                (dissoc object :bool-content)
                (let [content (:bool-content object)]
                  (-> object
                      (assoc :content content)
                      (dissoc :bool-content))))

              (dissoc object :bool-content :bool-type)))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0003-fix-root-shape"
  [data _]
  (letfn [(update-object [shape]
            (if (= (:id shape) uuid/zero)
              (-> shape
                  (assoc :parent-id uuid/zero)
                  (assoc :frame-id uuid/zero)
                  ;; We explicitly dissoc them and let the shape-setup
                  ;; to regenerate it with valid values.
                  (dissoc :selrect)
                  (dissoc :points)
                  (cts/setup-shape))
              shape))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container)
        (d/without-nils))))

(defmethod migrate-data "0003-convert-path-content-v2"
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
        (fn [object]
          (if (or (cfh/bool-shape? object)
                  (cfh/path-shape? object))
            (let [content (get object :content)
                  content (cond
                            (path/content? content)
                            content

                            (nil? content)
                            (path/content [])

                            :else
                            (->> content
                                 (decode-segments)
                                 (filterv valid-segment?)
                                 (path/content)))]
              (assoc object :content content))
            object))

        update-container
        (fn [container]
          (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0005-deprecate-image-type"
  [data _]
  (letfn [(update-object [object]
            (cts/convert-image-shape object))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0042-deprecate-image-type"
  [data _]
  (migrate-data data "0005-deprecate-image-type"))

(defmethod migrate-data "0006-fix-old-texts-fills"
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
              object))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0008-fix-library-colors-v4"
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

    (d/update-when data :colors d/update-vals clear-color)))

(defmethod migrate-data "0009-clean-library-colors"
  [data _]
  (d/update-when data :colors
                 (fn [colors]
                   (reduce-kv (fn [colors id color]
                                (if (types.color/valid-library-color? color)
                                  colors
                                  (dissoc colors id)))
                              colors
                              colors))))

(defmethod migrate-data "0009-add-partial-text-touched-flags"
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
              object))

          (update-page [page]
            (d/update-when page :objects d/update-vals (partial update-object page)))]

    (update data :pages-index d/update-vals update-page)))

(defmethod migrate-data "0010-fix-swap-slots-pointing-non-existent-shapes"
  [data _]
  (letfn [(fix-shape [page shape]
            (if (cfss/get-swap-slot shape)
              (let [libs (some-> (:libs data) deref)
                    ref-id (when libs (cfcp/find-ref-id-for-swapped shape page libs))]
                (if (nil? ref-id)
                  (cfss/remove-swap-slot shape)
                  shape))
              shape))

          (update-page [page]
            (d/update-when page :objects d/update-vals (partial fix-shape page)))]
    (-> data
        (update :pages-index d/update-vals update-page))))

(defmethod migrate-data "0011-fix-invalid-text-touched-flags"
  [data _]
  (letfn [(fix-shape [shape]
            (let [touched-groups (cfss/normal-touched-groups shape)
                  content-touched? (touched-groups :content-group)
                  text-touched?    (or (touched-groups :text-content-text)
                                       (touched-groups :text-content-attribute)
                                       (touched-groups :text-content-structure))]
              (if (and text-touched? (not content-touched?))
                (update shape :touched ctk/set-touched-group :content-group)
                shape)))

          (update-page [page]
            (d/update-when page :objects d/update-vals fix-shape))]
    (-> data
        (update :pages-index d/update-vals update-page))))

(defmethod migrate-data "0012-fix-position-data"
  [data _]
  (let [decode-fn
        (sm/decoder ctst/schema:position-data sm/json-transformer)

        update-object
        (fn [object]
          (if (cfh/text-shape? object)
            (d/update-when object :position-data decode-fn)
            object))

        update-container
        (fn [container]
          (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0013-fix-component-path"
  [data _]
  (let [update-component
        (fn [component]
          (update component :path #(d/nilv % "")))]
    (d/update-when data :components d/update-vals update-component)))

(def ^:private valid-stroke?
  (sm/lazy-validator cts/schema:stroke))

(defmethod migrate-data "0013-clear-invalid-strokes-and-fills"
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

          (update-container [container]
            (d/update-when container :objects d/update-vals update-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0014-fix-tokens-lib-duplicate-ids"
  [data _]
  (d/update-when data :tokens-lib ctob/fix-duplicate-token-set-ids))

(defmethod migrate-data "0014-clear-components-nil-objects"
  [data _]
  ;; Because of a bug in migrations, several files have migrations
  ;; applied in an incorrect order and because of other bug on old
  ;; migrations, some files have components with `:objects` with `nil`
  ;; as value; this migration fixes it.
  (d/update-when data :components d/update-vals d/without-nils))

(defmethod migrate-data "0015-fix-text-attrs-blank-strings"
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

          (update-shape [object]
            (if (cfh/text-shape? object)
              (-> object
                  (d/update-when :content fix-text-content)
                  (d/update-when :position-data fix-position-data))
              object))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0015-clean-shadow-color"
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
         (filter ctss/valid-shadow?))

        update-object
        (fn [object]
          (d/update-when object :shadow #(into [] clean-xform %)))

        update-container
        (fn [container]
          (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

;; Copy fills from position-data to text nodes when all text nodes lack fills,
;; all position-data have fills, and the counts match
(defmethod migrate-data "0016-copy-fills-from-position-data-to-text-node"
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
              object))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0017-fix-layout-flex-dir"
  [data _]
  (let [fix-layout-flex-dir
        (fn [value]
          (if (= value :reverse-row)
            :row-reverse
            value))

        update-object
        (fn [object]
          (d/update-when object :layout-flex-dir fix-layout-flex-dir))

        update-container
        (fn [container]
          (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0018-remove-unneeded-objects-from-components"
  [data _]
  (cfcp/remove-unneeded-objects-in-components data))

(defmethod migrate-data "0019-fix-missing-swap-slots"
  [data _]
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})]
    (cfcp/fix-missing-swap-slots data libraries)))

(defmethod migrate-data "0020-sync-component-id-with-near-main"
  [data _]
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})]
    (cfcp/sync-component-id-with-ref-shape data libraries)))

;; Re-run the 0019 and 0020 fixers after normalizing :component-root.
;; Migrations 0019 and 0020 missed shapes with an explicit :component-root
;; false because subcopy-head? expects nil. Normalize first, then re-run.
(defmethod migrate-data "0022-normalize-component-root-and-resync"
  [data _]
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})]
    (-> data
        (cfcp/normalize-component-root)
        (cfcp/fix-missing-swap-slots libraries)
        (cfcp/sync-component-id-with-ref-shape libraries))))

;; The second version of this migration runs on the files that already
;; applied "0023-repair-token-themes-with-inexistent-sets": a theme can
;; reference a set that the library does not have when the theme is
;; written with an outdated view of the library, and that reference makes
;; the tokens status carry a nil set id (issue 13627).
(defmethod migrate-data "0023-repair-token-themes-with-inexistent-sets-v2"
  [data _]
  (d/update-when data :tokens-lib ctob/fix-missing-sets-in-themes))

;; This will fix incorrectly created strokes from SVG imports
;; that have the stroke-cap at the shape level instead of at the stroke level
(defmethod migrate-data "0024b-fix-stroke-cap-placement"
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
                shape)))

          (update-container [container]
            (d/update-when container :objects d/update-vals fix-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0025-repair-empty-text-content"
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

        ;; Simplified gatekeeper - just check if it's a text shape
        fix-shape (fn [shape]
                    (if (cfh/text-shape? shape)
                      (update shape :content repair-content)
                      shape))

        update-container (fn [container]
                           (d/update-when container :objects d/update-vals fix-shape))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0026-fix-svg-raw-shapes-uuids"
  ;; Before the svg-raw schema declared :shapes as a vector of uuid,
  ;; the JSON decoder had no type information for those child ids and
  ;; left them as plain strings on any round trip, so they got
  ;; persisted as strings. Once the schema was tightened, such files
  ;; fail schema validation; this migration parses the strings back
  ;; into uuid instances.
  [data _]
  (letfn [(update-object [object]
            (cond-> object
              (cfh/svg-raw-shape? object)
              (d/update-when :shapes #(mapv uuid/coerce %))))

          (update-container [container]
            (d/update-when container :objects d/update-vals update-object))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0027-separate-tokens-status"
  [data _]
  (if-let [tokens-lib (:tokens-lib data)]
    (assoc data :tokens-status
           (cfo/make-tokens-status-from-lib tokens-lib))
    data))

(defmethod migrate-data "0028-normalize-constrained-values"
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

          (repair-container [container]
            (-> container
                (d/update-when :objects d/update-vals repair-shape)
                (d/update-when :variant-properties repair-vector repair-variant-property)))

          (repair-page [page]
            (-> page
                (repair-container)
                (d/update-when :default-grids repair-default-grids)))]

    (-> data
        (update :pages-index d/update-vals repair-page)
        (d/update-when :components d/update-vals repair-container))))

(defmethod migrate-data "0029-move-background-blur-out-of-blur"
  ;; Before background blur got its own attribute, `:blur` accepted a
  ;; `:background-blur` type, so the editor and the plugin API saved those maps
  ;; under `:blur`. Once the shape schema was tightened, such files fail
  ;; validation; move the map to the `:background-blur` attribute. When the
  ;; shape already has a `:background-blur`, keep it and drop the mis-typed one.
  [data _]
  (letfn [(repair-shape [shape]
            (if (= :background-blur (get-in shape [:blur :type]))
              (if (contains? shape :background-blur)
                (dissoc shape :blur)
                (-> shape
                    (dissoc :blur)
                    (assoc :background-blur (:blur shape))))
              shape))

          (repair-container [container]
            (d/update-when container :objects d/update-vals repair-shape))]

    (-> data
        (update :pages-index d/update-vals repair-container)
        (d/update-when :components d/update-vals repair-container))))

(defmethod migrate-data "0030-remove-stroke-per-side-attr"
  ;; Individual stroke widths shipped with a `:stroke-per-side` boolean on every
  ;; stroke, telling the renderer and the CSS generator whether the four side
  ;; widths were meaningful. Comparing the sides answers that on its own, so
  ;; the attribute was dropped from the closed stroke schema and the toggle
  ;; became ephemeral editor state. Files written while it was still persisted
  ;; fail validation with an `:malli.core/extra-key` error; drop the attribute
  ;; and keep the side widths, which hold the real design data.
  [data _]
  (letfn [(repair-shape [shape]
            (d/update-when shape :strokes d/update-vals #(dissoc % :stroke-per-side)))

          (repair-container [container]
            (d/update-when container :objects d/update-vals repair-shape))]

    (-> data
        (update :pages-index d/update-vals repair-container)
        (d/update-when :components d/update-vals repair-container))))

(defmethod migrate-data "0031-migrate-stroke-width-token-attr"
  ;; Stroke width tokens used to be applied to the single `:stroke-width` token
  ;; attribute, replaced by the four per-side attributes. The editor reads only
  ;; the new keys, so a file written before the change keeps the token on
  ;; `:stroke-width` and the token looks unapplied even though its value is
  ;; still set. Copy the legacy reference to every side (matching how applying
  ;; the token resolves all sides) and drop the old key. A side that already
  ;; carries a reference wins over the recycled global one.
  [data _]
  (letfn [(repair-shape [shape]
            (let [applied (:applied-tokens shape)
                  token   (:stroke-width applied)]
              (if (some? token)
                (update shape :applied-tokens
                        (fn [applied]
                          (-> (zipmap cto/per-side-stroke-width-keys (repeat token))
                              (merge applied)
                              (dissoc :stroke-width))))
                shape)))

          (repair-container [container]
            (d/update-when container :objects d/update-vals repair-shape))]

    (-> data
        (update :pages-index d/update-vals repair-container)
        (d/update-when :components d/update-vals repair-container))))

;; A shape can point to an existing parent that does not list it in its
;; `:shapes`. Such shapes are unreachable from the root, and operations
;; that walk the tree through `:shapes` miss them; e.g. deleting a variant
;; also deleted its container, which looked empty, and left the other
;; variants pointing to a deleted parent. Add them back to their parent.
(defmethod migrate-data "0032-fix-children-not-in-parent"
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

          (update-container [container]
            (d/update-when container :objects fix-objects))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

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

(defmethod migrate-data "0033-normalize-main-instance-names-v3"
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
                container)))]

    (-> data
        (update :pages-index d/update-vals (comp update-container repair-page-root))
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0034-fix-path-content-offset"
  [data _]
  ;; A path stores its geometry twice: the box (:selrect and :points) and the
  ;; drawing (:content), and the box is always derived from the drawing. Some
  ;; files have component copies whose drawing and box were moved apart, so
  ;; the drawing renders away from where the sidebar, the layouts and the
  ;; syncs place the shape. We move the content back onto the box. A path whose drawing
  ;; has another size than its box is not a displaced drawing, and is left as
  ;; it is.
  (let [tolerance 0.1]
    (letfn [(fix-path [shape]
              (when (and (cfh/path-shape? shape)
                         (some? (:selrect shape))
                         (some? (path.segment/content->selrect (:content shape))))
                (let [selrect  (:selrect shape)
                      derived  (:selrect (path/update-geometry shape))
                      offset   (gpt/subtract (grc/rect->center selrect)
                                             (grc/rect->center derived))]
                  (when (and (mth/close? (:width selrect) (:width derived) tolerance)
                             (mth/close? (:height selrect) (:height derived) tolerance)
                             (or (> (abs (:x offset)) tolerance)
                                 (> (abs (:y offset)) tolerance)))
                    (update shape :content path/move-content offset)))))

            (fix-objects [objects]
              (reduce-kv (fn [objects id shape]
                           (if-let [shape (fix-path shape)]
                             (assoc objects id shape)
                             objects))
                         objects
                         objects))

            (update-container [container]
              (d/update-when container :objects fix-objects))]

      (-> data
          (update :pages-index d/update-vals update-container)
          (d/update-when :components d/update-vals update-container)))))

(defmethod migrate-data "0035-fix-dangling-children"
  [data _]
  ;; A shape may list a child id that does not exist in the objects map of
  ;; the page or component that owns it (a dangling reference). Such a
  ;; reference is invalid: any operation that walks the shape tree through
  ;; the children lists trips on it, and the file cannot be migrated nor
  ;; opened. Here we remove the dangling ids from the children lists,
  ;; keeping every shape that really exists.
  (letfn [(fix-shape [container-id objects shape]
            (d/update-when shape :shapes
                           (fn [shapes]
                             (let [shapes' (filterv #(contains? objects %) shapes)]
                               (when (not= shapes shapes')
                                 (l/trc :hint "fix dangling children"
                                        :container (str container-id)
                                        :shape-id (str (:id shape))
                                        :removed (remove #(contains? objects %) shapes)))
                               shapes'))))

          (fix-objects [container-id objects]
            (d/update-vals objects (partial fix-shape container-id objects)))

          (update-container [container]
            (d/update-when container :objects #(fix-objects (:id container) %)))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data "0037-fix-shape-svg-attrs-and-defs-v2"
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
  (letfn [(migrate-container [container]
            (d/update-when container :objects d/update-vals csvg/normalize-shape))]

    (-> data
        (update :pages-index d/update-vals migrate-container)
        (d/update-when :components d/update-vals migrate-container))))

(defmethod migrate-data "0036-clear-nil-keys-in-objects"
  [data _]
  ;; Soft-delete can leave a nil key in `:objects` (gsh/move on a missing
  ;; main, then index-by :id). That fails the file schema on duplicate-file
  ;; (#12336). "legacy-36" did the same cleanup but its id was withdrawn
  ;; from `available-migrations` below: files that recorded it migrate
  ;; again through this one.
  (letfn [(update-container [container]
            (d/update-when container :objects
                           (fn [objects]
                             (if (contains? objects nil)
                               (do
                                 (l/trc :hint "clear nil key in objects"
                                        :container-id (:id container))
                                 (dissoc objects nil))
                               objects))))]
    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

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

(defmethod migrate-data "0038-sanitize-variant-property-text"
  [data _]
  (let [entries  (variant-container-entries data)
        used-ids (into #{}
                       (comp (mapcat (fn [{:keys [objects container]}]
                                       (cfv/qualifying-variant-members data objects container)))
                             (map :component-id))
                       entries)
        data     (reduce (fn [data {:keys [objects container]}]
                           (cfv/sanitize-variant-container data objects container))
                         data
                         entries)]
    (->> (vals (:components data))
         (filter ctk/is-variant?)
         (remove #(contains? used-ids (:id %)))
         (reduce cfv/sanitize-variant-component data))))

;; The board name and each main's layer name are already normalized.
;; The library entry could still carry the previous path. Point every
;; member of the board at that board name.
(defmethod migrate-data "0039-align-variant-component-names"
  [data _]
  (letfn [(align-container [data objects container]
            (let [board-name         (or (:name container) "")
                  [path item-name]   (cpn/split-group-name board-name)]
              (reduce (fn [data child-id]
                        (let [child     (get objects child-id)
                              component (when child
                                          (get-in data [:components (:component-id child)]))]
                          (if (and (ctk/is-variant? child)
                                   (= (:id container) (:variant-id child))
                                   (some? component)
                                   (= (:id container) (:variant-id component))
                                   (not= board-name
                                         (cpn/merge-path-item (:path component) (:name component))))
                            (update-in data [:components (:id component)]
                                       assoc :path path :name item-name)
                            data)))
                      data
                      (:shapes container))))

          (containers-in [objects]
            (filter ctk/is-variant-container? (vals objects)))]

    (reduce (fn [data objects]
              (reduce #(align-container %1 objects %2)
                      data
                      (containers-in objects)))
            data
            (concat (map :objects (vals (:pages-index data)))
                    (map :objects (vals (:components data)))))))

;; Layout children saved at the 0.01 px minimum (issue 13353) get back an
;; exact size: the sizing of their main, the stored layout of a text, or a
;; hug board whose content got one of those. The layout then sizes them.
;; Every other shape stays as it is.
(defmethod migrate-data "0040-repair-collapsed-layout-children"
  [data _]
  (let [file {:id (:id data) :data data}
        libs (some-> (:libs data) deref)]
    (update data :pages-index
            d/update-vals
            (fn [page]
              (let [{:keys [objects ids]} (clc/repair-page file page libs)]
                (cond-> page
                  (seq ids) (assoc :objects objects)))))))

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

(defmethod migrate-data "0041-reset-out-of-range-geometry"
  [data _]
  (letfn [(fix-objects [container-id objects]
            (reduce-kv (fn [result id shape]
                         (if (and (not (cfh/path-shape? shape))
                                  (not (cfh/bool-shape? shape))
                                  (out-of-range-geometry? shape))
                           (do
                             (l/trc :hint "reset out-of-range geometry"
                                    :container (str container-id)
                                    :shape-id (str id))
                             (assoc result id (reset-geometry objects shape)))
                           result))
                       objects
                       objects))

          (update-container [container]
            (d/update-when container :objects #(fix-objects (:id container) %)))]

    (-> data
        (update :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defmethod migrate-data normalize-page-flows-id
  [data _]
  (normalize-file-page-flows data ctp/recover-page-flows))

(defmethod migrate-data "0044-repair-stored-page-flows"
  [data _]
  (normalize-file-page-flows data ctp/recover-page-flows))

(defmethod migrate-data "0042-convert-swap-slots-to-swap-groups"
  [data _]
  (some-> cfeat/*new* (swap! conj "components/swap-group"))
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})]
    (cfcp/convert-swap-slots data libraries)))

(defmethod migrate-data "0043-recompute-text-overrides"
  [data _]
  (some-> cfeat/*new* (swap! conj "components/text-overrides"))
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})]
    (cfcp/convert-text-overrides data libraries)))

(defmethod migrate-data "0044-recompute-content-group-alone"
  [data _]
  ;; copy texts that older files mark with `:content-group` alone, which
  ;; 0042 left; it converts nothing else again
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})]
    (cfcp/convert-text-overrides data libraries)))

(defmethod migrate-data "0046-mark-swaps-without-slot"
  ;; swaps made before swap slots, which 0042 found no slot for
  [data _]
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})]
    (cfcp/convert-pre-slot-swaps data libraries)))

(defmethod migrate-data "0047-add-flip-overrides"
  ;; flips become an override apart from the geometry of a copy
  [data _]
  (let [libraries (if (:libs data)
                    (deref (:libs data))
                    {})]
    (cfcp/add-flip-overrides data libraries)))

(defmethod migrate-data "0045-repair-svg-attr-maps"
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
              shape))

          (migrate-container [container]
            (d/update-when container :objects d/update-vals migrate-shape))]

    (-> data
        (update :pages-index d/update-vals migrate-container)
        (d/update-when :components d/update-vals migrate-container))))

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
         "0042-convert-swap-slots-to-swap-groups"
         "0043-recompute-text-overrides"
         "0044-recompute-content-group-alone"
         "0045-repair-svg-attr-maps"
         "0046-mark-swaps-without-slot"
         "0047-add-flip-overrides"]))
