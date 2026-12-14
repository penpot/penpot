;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-extended-screen
  "Two opposite-order pairs per edit. Run only under scripts/run-isolated."
  (:require
   [app.binfile.common :as bfc]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.changes-merge :as mch]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes.common :as gco]
   [app.common.geom.shapes.transforms :as gst]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.container :as ctn]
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

(defn- get-reset
  [objects edits]
  (mapv (fn [{:keys [id] :as edit}]
          (update edit :operations
                  #(mapv (fn [op] (assoc op :val (get-in objects [id (:attr op)]))) %)))
        edits))

(defn- get-edit
  [page-id objects shape modify]
  (let [id      (:id shape)
        changes (-> (pcb/empty-changes nil page-id)
                    (pcb/with-objects objects)
                    (pcb/skip-local true)
                    (pcb/update-shapes [id] modify))
        edit    (first (:redo-changes changes))]
    (when-not (seq (:operations edit))
      (throw (ex-info "Missing shape edit" {})))
    {:ids [id] :forward [[edit]] :reset (get-reset objects [edit])}))

(def ^:private transforms
  [[:position #(gst/move % (gpt/point 3 5))]
   [:size #(gst/transform-shape % (ctm/change-size % (+ 3 (:width %)) (+ 4 (:height %))))]
   [:rotation #(gst/transform-shape % (ctm/rotation-modifiers % (gco/shape->center %) 15))]])

(defn- get-group-edit
  "Run the shared builder stages of workspace.shapes/update-shapes.
  Preserve the complete redo including every parent and derived setter."
  [page-id objects id [scenario modify]]
  (let [edits  (-> (pcb/empty-changes nil page-id)
                   (cls/generate-update-shapes [id] modify objects {:translation? (= :position scenario)})
                   (pcb/resize-parents [id])
                   :redo-changes
                   mch/merge-reg-objects)
        ids    (mapv :id edits)
        groups (count (filter #(= :group (get-in objects [% :type])) ids))]
    (when (pos? groups)
      [scenario {:ids ids :forward [edits] :reset (get-reset objects edits)
                 :groups groups :operations (reduce + (map #(count (:operations %)) edits))}])))

(defn- get-group-edits
  [page-id objects]
  (or (some (fn [id]
              (let [shape  (get objects id)
                    parent (:parent-id shape)]
                (when (and (= :rect (:type shape)) (#'ext/leaf? shape)
                           (nil? (:shape-ref shape)) (= :group (get-in objects [parent :type]))
                           (#'ext/plain-path? objects parent))
                  (let [edits (mapv (partial get-group-edit page-id objects id) transforms)]
                    (when (every? some? edits) edits)))))
            (cfh/get-children-ids-with-self objects uuid/zero))
      (throw (ex-info "No rectangle resized a group in all three transforms" {}))))

(defn- get-sync-changes
  [file page-id head-id]
  (let [container (cfh/make-container (get-in file [:data :pages-index page-id]) :page)]
    (-> (pcb/empty-changes nil page-id)
        (pcb/with-container container)
        (pcb/with-objects (:objects container))
        (cll/generate-sync-shape-direct file {(:id file) file} container head-id false)
        :redo-changes
        mch/merge-reg-objects)))

(defn- get-sync-edit
  "Simulate a stale copy without changing the main or setting an override.
  Only select a whole generated sync, never filter its redo."
  [file page-id objects id]
  (let [shape (get objects id)]
    (when (and (:shape-ref shape) (#'ext/leaf? shape))
      (let [head (ctn/get-head-shape objects shape)]
        (when (and (:component-root head) (= (:id file) (:component-file head)))
          (let [reset [{:type :mod-obj :id id :page-id page-id
                        :operations [{:type :set :attr :opacity :val 0.374 :ignore-touched true}]}]
                stale (update file :data cpc/process-changes reset)
                [edit reg :as redo]
                (get-sync-changes stale page-id (:id head))]
            (when (and (= 2 (count redo)) (= :mod-obj (:type edit)) (= id (:id edit))
                       (= [:opacity] (mapv :attr (:operations edit)))
                       (#'ext/registration? reg))
              (when-let [groups (#'ext/get-registered-groups objects [edit] reg)]
                [[:sync {:ids (into [id] (:shapes reg)) :forward [redo] :reset reset
                         :groups (count groups) :operations 1}]]))))))))

(defn- get-sync-edits
  [file page-id]
  (let [objects (get-in file [:data :pages-index page-id :objects])]
    (or (some (partial get-sync-edit file page-id objects)
              (cfh/get-children-ids-with-self objects uuid/zero))
        (throw (ex-info "No direct copy generated an isolated opacity sync" {})))))

(defn- get-main-edit
  "Keep the complete file-wide synchronization of the edited component,
  including any copies outside the selected page. Never trim its redo."
  [{:keys [id data] :as file} page-id leaf-id]
  (let [objects (get-in data [:pages-index page-id :objects])
        main    (ctn/get-component-shape objects (get objects leaf-id) {:allow-main? true})
        edit    (-> (pcb/empty-changes nil page-id)
                    (cls/generate-update-shapes [leaf-id] #(assoc % :opacity 0.374) objects {})
                    :redo-changes)
        edited  (update file :data cpc/process-changes edit)
        sync    (-> (pcb/empty-changes nil)
                    (cll/generate-sync-file-changes nil :components id (:component-id main) id {id edited} id)
                    :redo-changes
                    mch/merge-reg-objects)
        reg     (peek sync)
        updates (when (#'ext/registration? reg) (into edit (pop sync)))]
    (when (and (= 1 (count edit)) updates
               (#'ext/same-page? page-id sync) (#'ext/setters-only? updates)
               (#'ext/main-sync? updates))
      (when-let [groups (#'ext/get-registered-groups objects (pop sync) reg)]
        [:main-sync {:ids (into (mapv :id updates) (:shapes reg)) :forward [edit sync]
                     :reset (conj (get-reset objects updates) reg)
                     :groups (count groups) :operations (count updates)}]))))

(defn- get-main-edits
  [file page-id]
  (let [objects (get-in file [:data :pages-index page-id :objects])
        targets (for [id   (cfh/get-children-ids-with-self objects uuid/zero)
                      :let [copy (get objects id)
                            leaf (get objects (:shape-ref copy))]
                      :when (and (#'ext/leaf? copy) (#'ext/leaf? leaf) (nil? (:shape-ref leaf))
                                 (:main-instance (ctn/get-component-shape objects leaf {:allow-main? true})))]
                  (:id leaf))]
    (if-let [edit (some (partial get-main-edit file page-id) (distinct targets))]
      [edit]
      [])))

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
    (into (mapv (fn [[k f]] [k (edit rect f)]) transforms)
          [[:style (edit rect #(assoc % :fills [{:fill-color "#334455" :fill-opacity 0.8}]
                                      :opacity 0.65 :blocked true))]
           [:text (edit text #(-> % (update :content txt/change-text "Updated text") (dissoc :position-data)))]
           [:copy (edit copy #(assoc % :opacity 0.42))]
           [:four {:ids rects :forward (mapv (comp first :forward) renames)
                   :reset (into [] (mapcat :reset) renames)}]
           [:add {:ids [id uuid/zero] :forward [[add]] :reset [del]}]
           [:move {:ids [id uuid/zero frame] :setup [add] :cleanup [del] :forward [[move]]
                   :reset [(assoc move :parent-id uuid/zero)]}]
           [:delete {:ids [id uuid/zero] :setup [add] :cleanup [del] :forward [[del]] :reset [add]}]])))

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
  [writer head page row [scenario {:keys [ids setup forward reset cleanup] :as edit}]]
  (let [row  (merge row {:scenario scenario} (select-keys edit [:groups :operations]))
        head (if setup (ordinary head setup) head)
        ;; Normalize touched groups and stale token values before comparison.
        head (ordinary head (vec (mapcat identity forward)))
        head (prepare head reset)
        base (get-state head page ids)]
    (loop [head head expected nil variants (if (:verify-only row) [:verify] [:verify :both :original :original :both])]
      (if-let [variant (first variants)]
        (let [params (request head forward)
              ;; A main edit timestamps its component. Only verification
              ;; needs both applications to use the same serializable time.
              [control result]
              (if (= :verify variant)
                (binding [ct/*clock* (ct/fixed-clock (java.time.Instant/ofEpochMilli (inst-ms (ct/now))))]
                  [(#'exp/ordinary-result params page) (sample params (:proof head) variant)])
                [nil (sample params (:proof head) variant)])
              saved  (update head :revn inc)
              state  (get-state saved page ids)
              _      (when control (#'exp/check-persisted params page control))
              head   (prepare saved reset)]
          (when-not (and (not= base state) (or (nil? expected) (= state expected))
                         (= base (get-state head page ids)))
            (throw (ex-info "Edited endpoints or reset differed" row)))
          (#'exp/write-row writer (merge row result))
          (recur head state (next variants)))
        (if cleanup (ordinary head cleanup) head)))))

(defn- get-rect-page
  [id]
  (fdata/with-pointers th/*system*
    (let [file  (bfc/get-file th/*system* id :read-only? true)
          pages (filterv #(= 16929 (count (:objects %))) (vals (get-in file [:data :pages-index])))]
      (when-not (= 1 (count pages))
        (throw (ex-info "Expected a unique page with local rectangle copies" {})))
      (:id (first pages)))))

(defn -main
  [path out & [mode]]
  (when-not (and (or (nil? mode) (#{"verify" "groups" "sync" "main-sync" "rect-main"} mode))
                 (= @#'exp/fixture-sha (#'exp/digest (io/file path))) (.mkdir (io/file out)))
    (throw (ex-info "Fixture mismatch or output directory unavailable" {})))
  (exp/with-system
    (fn []
      (let [profile              (th/create-profile* 1)
            id                   (#'exp/import-file profile path)
            {:keys [head cases]} (#'exp/targets id)
            pages                (case mode
                                   "main-sync" [:s2 :rect-main]
                                   "rect-main" [:rect-main]
                                   [:s1 :s2])]
        (when-not (= @#'exp/target-signatures (update-vals cases :signature))
          (throw (ex-info "Unexpected fixture targets" {})))
        (with-open [writer (io/writer (io/file out "samples.edn"))]
          (reduce
           (fn [head k]
             (let [page  (if (= k :rect-main) (get-rect-page id) (:page-id (cases k)))
                   edits (fdata/with-pointers th/*system*
                           (let [file    (bfc/get-file th/*system* id :read-only? true)
                                 target  (get-in file [:data :pages-index page])
                                 objects (:objects target)]
                             (case mode
                               "groups" (get-group-edits page objects)
                               "sync" (get-sync-edits file page)
                               ("main-sync" "rect-main") (get-main-edits file page)
                               (get-edits page objects
                                          (if (= k :s1)
                                            (:ids (:s4-four cases))
                                            (get-in (#'exp/page-targets target 882 32) [:batch :ids]))))))]
               (when (empty? edits)
                 (#'exp/write-row writer {:page k :scenario :main-sync :variant :unsupported}))
               (reduce #(run-case writer %1 page {:page k :verify-only (= "verify" mode)} %2) head edits)))
           (assoc head :profile-id (:id profile)) pages))))))
