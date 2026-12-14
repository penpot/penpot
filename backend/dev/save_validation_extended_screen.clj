;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-extended-screen
  "Two opposite-order pairs per edit. Run only under scripts/run-isolated."
  (:require
   [app.binfile.common :as bfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes.common :as gco]
   [app.common.geom.shapes.transforms :as gst]
   [app.common.transit :as transit]
   [app.common.types.modifiers :as ctm]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.features.fdata :as fdata]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [save-validation-delta :as delta]
   [save-validation-experiment :as exp]
   [save-validation-extended :as ext]))

(defn- get-edit
  [page-id objects shape modify]
  (let [id      (:id shape)
        changes (-> (pcb/empty-changes nil page-id)
                    (pcb/with-objects objects)
                    (pcb/skip-local true)
                    (pcb/update-shapes [id] modify))
        edit    (first (:redo-changes changes))
        undo    (update edit :operations
                        #(mapv (fn [op] (assoc op :val (get shape (:attr op)))) %))]
    (when-not (seq (:operations edit))
      (throw (ex-info "Missing shape edit" {})))
    {:ids [id] :forward [[edit]] :reset [undo]}))

(defn- get-edits
  [page-id objects rects]
  (let [shapes  (map #(get objects %) (cfh/get-children-ids-with-self objects uuid/zero))
        plain?  #(and (empty? (cfh/collect-shape-media-refs %))
                      (#'ext/plain-path? objects (:parent-id %)))
        text    (first (filter #(and (= :text (:type %)) (plain? %) (#'ext/leaf? %)) shapes))
        copy    (first (filter #(and (= :rect (:type %)) (:shape-ref %) (#'ext/leaf? %)) shapes))
        rect    (get objects (first rects))
        edit    (partial get-edit page-id objects)
        renames (mapv #(edit (get objects %) (fn [shape] (assoc shape :name "Four commits"))) rects)
        id      (uuid/next)
        add     (th/add-rect-change page-id id)
        del     {:type :del-obj :page-id page-id :id id}
        frame   (:id (first (filter #(and (= :frame (:type %)) (not= uuid/zero (:id %))
                                          (seq (:shapes %)) (#'ext/plain-path? objects (:id %))) shapes)))
        move    {:type :mov-objects :page-id page-id :shapes [id] :parent-id frame}]
    (when-not (and text copy frame (= 4 (count rects)))
      (throw (ex-info "Missing mixed page targets" {})))
    [[:position (edit rect #(gst/move % (gpt/point 3 5)))]
     [:size (edit rect #(gst/transform-shape % (ctm/change-size % (+ 3 (:width %)) (+ 4 (:height %)))))]
     [:rotation (edit rect #(gst/transform-shape % (ctm/rotation-modifiers % (gco/shape->center %) 15)))]
     [:style (edit rect #(assoc % :fills [{:fill-color "#334455" :fill-opacity 0.8}]
                                :opacity 0.65 :blocked true))]
     [:text (edit text #(-> % (update :content txt/change-text "Updated text") (dissoc :position-data)))]
     [:copy (edit copy #(assoc % :opacity 0.42))]
     [:four {:ids rects :forward (mapv (comp first :forward) renames)
             :reset (into [] (mapcat :reset) renames)}]
     [:add {:ids [id uuid/zero] :forward [[add]] :reset [del]}]
     [:move {:ids [id uuid/zero frame] :setup [add] :cleanup [del] :forward [[move]]
             :reset [(assoc move :parent-id uuid/zero)]}]
     [:delete {:ids [id uuid/zero] :setup [add] :cleanup [del] :forward [[del]] :reset [add]}]]))

(defn- request
  [head batches]
  (exp/get-request head (mapv #(th/editor-commit % (:revn head)) batches)))

(defn- ordinary
  [head changes]
  (exp/check-result (th/command! (request head [changes])) (:revn head))
  (update head :revn inc))

(defn- prepare
  [head changes]
  (let [params (request head [changes])
        issued (volatile! nil)
        path   (volatile! nil)
        reply  (exp/probe (ext/hooks {} nil issued path) #(th/command! params))]
    (exp/check-result reply (:revn head))
    (when-not (and (= :new @path) (:tree @issued))
      (throw (ex-info "Missing strict acquisition" {:path @path :tree (:tree @issued)})))
    (assoc (update head :revn inc) :proof @issued)))

(defn- get-state
  [{:keys [id revn]} page-id ids]
  (fdata/with-pointers th/*system*
    (let [file    (bfc/get-file th/*system* id :read-only? true)
          objects (get-in file [:data :pages-index page-id :objects])]
      (when-not (= revn (:revn file))
        (throw (ex-info "Unexpected revision" {})))
      (#'exp/digest (.getBytes (transit/encode-str (mapv #(get objects %) ids)) "UTF-8")))))

(defn- sample
  [params proof variant]
  (let [path    (volatile! nil)
        issued  (volatile! nil)
        stats   (volatile! {})
        stage   (volatile! :other)
        decodes (volatile! 0)
        decode  transit/decode-str
        timers  (merge (#'exp/timers stage stats)
                       (#'exp/timed-functions stage stats {#'ext/decide :selector #'delta/detect :detector}))
        hooks   (cond-> timers
                  (not= :original variant) (ext/hooks proof issued path)
                  (= :verify variant)
                  (assoc #'transit/decode-str
                         (fn [data & [opts]]
                           ;; The one-argument arity calls the Var again.
                           (let [value (decode data opts)]
                             (when (cts/shape? value) (vswap! decodes inc))
                             value))))
        elapsed (exp/probe hooks
                           (fn []
                             (let [start (System/nanoTime)
                                   reply (th/command! params)
                                   ms    (#'exp/elapsed start)]
                               (exp/check-result reply (:revn params))
                               ms)))]
    (when-not (if (= :original variant)
                (and (:referential @stats) (:schema @stats)
                     (= (boolean (:preload @stats)) (> (count (:commits params)) 1)))
                (and (= :both @path) (:tree @issued) (:detector @stats)
                     (not-any? @stats [:referential :schema :preload :retry])))
      (throw (ex-info "Unexpected save route" {:path @path :variant variant :stats @stats})))
    (cond-> {:variant variant :rpc-ms elapsed :stages @stats}
      (= :verify variant) (assoc :decodes @decodes))))

(defn- run-case
  [writer head page row [scenario {:keys [ids setup forward reset cleanup]}]]
  (let [row  (assoc row :scenario scenario)
        head (if setup (ordinary head setup) head)
        ;; Normalize touched groups and stale token values before comparison.
        head (ordinary head (vec (mapcat identity forward)))
        head (prepare head reset)
        base (get-state head page ids)]
    (loop [head head expected nil variants (if (:verify-only row) [:verify] [:verify :both :original :original :both])]
      (if-let [variant (first variants)]
        (let [params  (request head forward)
              control (when (= :verify variant) (#'exp/ordinary-result params page))
              result  (sample params (:proof head) variant)
              saved   (update head :revn inc)
              state   (get-state saved page ids)
              _       (when control (#'exp/check-persisted params page control))
              head    (prepare saved reset)]
          (when-not (and (not= base state) (or (nil? expected) (= state expected))
                         (= base (get-state head page ids)))
            (throw (ex-info "Edited endpoints or reset differed" row)))
          (#'exp/write-row writer (merge row result))
          (recur head state (next variants)))
        (if cleanup (ordinary head cleanup) head)))))

(defn -main
  [path out & [mode]]
  (when-not (and (or (nil? mode) (= "verify" mode))
                 (= @#'exp/fixture-sha (#'exp/digest (io/file path))) (.mkdir (io/file out)))
    (throw (ex-info "Fixture mismatch or output directory unavailable" {})))
  (exp/with-system
    (fn []
      (let [profile              (th/create-profile* 1)
            id                   (#'exp/import-file profile path)
            {:keys [head cases]} (#'exp/targets id)]
        (when-not (= @#'exp/target-signatures (update-vals cases :signature))
          (throw (ex-info "Unexpected fixture targets" {})))
        (with-open [writer (io/writer (io/file out "samples.edn"))]
          (reduce
           (fn [head k]
             (let [page  (:page-id (cases k))
                   rects (if (= k :s1)
                           (:ids (:s4-four cases))
                           (fdata/with-pointers th/*system*
                             (let [file (bfc/get-file th/*system* id :read-only? true)]
                               (get-in (#'exp/page-targets (get-in file [:data :pages-index page]) 882 32)
                                       [:batch :ids]))))
                   edits (fdata/with-pointers th/*system*
                           (let [file (bfc/get-file th/*system* id :read-only? true)]
                             (get-edits page (get-in file [:data :pages-index page :objects]) rects)))]
               (reduce #(run-case writer %1 page {:page k :verify-only (= "verify" mode)} %2) head edits)))
           (assoc head :profile-id (:id profile)) [:s1 :s2]))))))
