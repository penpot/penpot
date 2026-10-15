;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.repair
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.comp-processors :as cfcp]
   [app.common.files.helpers :as cfh]
   [app.common.files.swap-slots :as cfss]
   [app.common.files.tokens :as cfo]
   [app.common.files.validate :as cfval]
   [app.common.files.variant :as cfv]
   [app.common.logging :as log]
   [app.common.logic.variant-properties :as clvp]
   [app.common.path-names :as cpn]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.page :as ctp]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.shape :as cts]
   [app.common.types.token-values :as cttv]
   [app.common.types.variant :as ctv]
   [app.common.uuid :as uuid]))

(defmulti repair-error
  (fn [code _error _file-data _libraries] code))

(defn- update-component-shapes
  "Update shapes stored inside a component `:objects` map.

   Emits one `:mod-obj` change per shape, scoped with `:component-id`, instead
   of rewriting the whole map through a `:mod-component` change. `:ignore-touched`
   keeps the value the caller computed: no touched group is merged on top."
  [component objects ids update-fn]
  (-> (pcb/empty-changes nil)
      ;; A made container, so `update-shapes` scopes the changes to the
      ;; component instead of to a page.
      (pcb/with-container {:id (:id component) :type :component})
      (pcb/with-objects objects)
      (pcb/update-shapes ids update-fn {:ignore-touched true})))

(defmethod repair-error :root-not-found
  [_ {:keys [page-id]} file-data _]
  ;; Add a new root that lists every top-level shape of the page
  (log/debug :hint "repairing page :root-not-found" :page-id page-id)
  (let [objects (dm/get-in file-data [:pages-index page-id :objects])
        root    (ctp/make-root-shape objects)]
    (-> (pcb/empty-changes nil page-id)
        (pcb/with-file-data file-data)
        (pcb/add-object root {:ignore-touched true}))))

(defn- shape-repairs
  "The changes that apply `repair-fn` to the shapes `ids` of the page of
  `error` (its shape, by default). A repair is not an override, so it
  touches nothing; a repair of the touched groups sets them itself."
  ([code error file-data repair-fn]
   (shape-repairs code error file-data [(:id (:shape error))] repair-fn))
  ([code {:keys [shape page-id]} file-data ids repair-fn]
   (log/debug :hint (str "repairing shape " code) :id (:id shape) :name (:name shape) :page-id page-id)
   (-> (pcb/empty-changes nil page-id)
       (pcb/with-file-data file-data)
       (pcb/update-shapes ids repair-fn {:ignore-touched true}))))

(defn- repair-component
  "The changes that apply `repair-fn` to the component `component-id`.
  The changes carry its `:objects` only with `objects?`, for a `repair-fn`
  that replaces or removes the whole map."
  ([code error file-data component-id repair-fn]
   (repair-component code error file-data component-id repair-fn false))
  ([code {:keys [shape page-id]} file-data component-id repair-fn objects?]
   (log/debug :hint (str "repairing component " code) :id (:id shape) :name (:name shape) :page-id page-id)
   (-> (pcb/empty-changes nil page-id)
       (pcb/with-library-data file-data)
       (pcb/update-component component-id repair-fn {:objects? objects?}))))

(defn- detach-shape
  [shape]
  (log/debug :hint "  -> detach shape" :shape-id (:id shape))
  (ctk/detach-shape shape))

(defn- set-frame-id
  "Set the frame of `shape` to the first frame among its parents."
  [page shape]
  (let [frame-id (or (:id (cfh/get-frame (:objects page) (:parent-id shape))) uuid/zero)]
    (log/debug :hint "  -> set to " :frame-id frame-id)
    (assoc shape :frame-id frame-id)))

(defn- cannot-repair
  [shape]
  ;; There is no solution that may recover it with confidence
  (log/warn :hint "  -> CANNOT REPAIR THIS AUTOMATICALLY.")
  shape)

(defmethod repair-error :invalid-geometry
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> reset geometry")
                   (-> shape
                       (assoc :x 0 :y 0 :width 0.01 :height 0.01)
                       (cts/setup-rect)))))

(defmethod repair-error :parent-not-found
  [_ {:keys [shape page-id] :as error} file-data _]
  ;; Move the shape to the root frame. `:mov-objects` adds it to the
  ;; root's children list when applied, so several repairs on the same
  ;; root do not overwrite each other
  (log/debug :hint "repairing shape :parent-not-found" :id (:id shape) :name (:name shape) :page-id page-id)
  (log/debug :hint "  -> set to " :parent-id uuid/zero)
  (-> (pcb/empty-changes nil page-id)
      (pcb/with-file-data file-data)
      (pcb/change-parent uuid/zero [shape] nil {:allow-altering-copies true})))

(defmethod repair-error :child-not-in-parent
  [_ {:keys [shape page-id] :as error} file-data _]
  ;; Add the shape to its parent's children list. `:mov-objects` adds it
  ;; when applied, so several repairs on the same parent do not
  ;; overwrite each other
  (log/debug :hint "repairing shape :child-not-in-parent" :id (:id shape) :name (:name shape) :page-id page-id)
  (log/debug :hint "  -> add children to" :parent-id (:parent-id shape))
  (-> (pcb/empty-changes nil page-id)
      (pcb/with-file-data file-data)
      (pcb/change-parent (:parent-id shape) [shape] nil {:allow-altering-copies true})))

(defmethod repair-error :duplicated-children
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> remove duplicated children")
                   (update shape :shapes distinct))))

(defmethod repair-error :child-not-found
  [code {:keys [args] :as error} file-data _]
  (shape-repairs code error file-data
                 (fn [parent-shape]
                   (log/debug :hint "  -> remove child" :child-id (:child-id args))
                   (update parent-shape :shapes (fn [shapes]
                                                  (d/removev #(= (:child-id args) %) shapes))))))

(defmethod repair-error :invalid-parent
  [_ {:keys [shape page-id args] :as error} file-data _]
  (log/debug :hint "repairing shape :invalid-parent" :id (:id shape) :name (:name shape) :page-id page-id)
  (-> (pcb/empty-changes nil page-id)
      (pcb/with-file-data file-data)
      (pcb/change-parent (:parent-id args) [shape] nil {:allow-altering-copies true})))

(defmethod repair-error :frame-not-found
  [code {:keys [page-id] :as error} file-data _]
  (shape-repairs code error file-data #(set-frame-id (ctpl/get-page file-data page-id) %)))

(defmethod repair-error :invalid-frame
  [code {:keys [page-id] :as error} file-data _]
  (shape-repairs code error file-data #(set-frame-id (ctpl/get-page file-data page-id) %)))

(defmethod repair-error :component-main-external
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> set :component-file to local file")
                   (assoc shape :component-file (:id file-data)))))

(defmethod repair-error :component-not-found
  [code {:keys [shape page-id] :as error} file-data _]
  (let [page (ctpl/get-page file-data page-id)]
    (shape-repairs code error file-data
                   (cfh/get-children-ids-with-self (:objects page) (:id shape))
                   detach-shape)))

(defmethod repair-error :invalid-main-instance-id
  [code {:keys [shape] :as error} file-data _]
  (let [component (ctkl/get-component file-data (:component-id shape))]
    (if (and (some? component) (not (:deleted component)))
      (repair-component code error file-data (:component-id shape)
                        (fn [component]
                          (log/debug :hint "  -> assign main-instance-id" :component-id (:id component))
                          (assoc component :main-instance-id (:id shape))))
      (shape-repairs code error file-data detach-shape))))

(defmethod repair-error :invalid-main-instance-page
  [code {:keys [shape page-id] :as error} file-data _]
  (repair-component code error file-data (:component-id shape)
                    (fn [component]
                      (log/debug :hint "  -> assign main-instance-page" :component-id (:id component))
                      (assoc component :main-instance-page page-id))))

(defmethod repair-error :invalid-main-instance-name
  [_ {:keys [shape page-id args] :as error} file-data _]
  (let [repair-shape
        (fn [shape]
          ;; Change the name to match the component
          (let [component-name (:component-name args)]
            (log/debug :hint (str "  -> rename shape " (:id shape) " to " component-name))
            (assoc shape :name component-name)))]

    (log/debug :hint "repairing shape :invalid-main-instance-name" :id (:id shape) :name (:name shape) :page-id page-id)
    (-> (pcb/empty-changes nil page-id)
        (pcb/with-file-data file-data)
        (pcb/update-shapes [(:id shape)] repair-shape))))

(defmethod repair-error :invalid-main-instance
  [code error file-data _]
  (shape-repairs code error file-data cannot-repair))

(defmethod repair-error :component-main
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> unset :main-instance")
                   (cond-> (dissoc shape :main-instance)
                     ;; only a head may name a component file
                     (not (ctk/instance-head? shape))
                     (dissoc :component-file)))))

(defmethod repair-error :should-not-be-component-root
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> unset :component-root")
                   (dissoc shape :component-root))))

(defn- find-lost-main
  "Return the main of the local copy root `root-shape` when its component's
  `:main-instance-id` points to a missing shape and the main is still on
  the component's page; nil otherwise."
  [file-data root-shape]
  (when (= (:component-file root-shape) (:id file-data))
    (let [component (ctkl/get-component file-data (:component-id root-shape))]
      (when (and (some? component)
                 (nil? (ctf/get-component-root file-data component)))
        (d/seek #(and (ctk/main-instance? %)
                      (= (:component-id %) (:id component))
                      (= (:component-file %) (:id file-data)))
                (ctn/shapes-seq (ctf/get-component-page file-data component)))))))

(defmethod repair-error :ref-shape-not-found
  [code {:keys [shape page-id] :as error} file-data libraries]
  (let [page           (ctpl/get-page file-data page-id)

        ;; An earlier repair of the same pass may have removed the shape, or
        ;; fixed the reference (e.g. pointed the component back to its main).
        current        (get (:objects page) (:id shape))

        ref-shape      (when (some? current)
                         (ctf/find-ref-shape {:id (:id file-data) :data file-data}
                                             page libraries current
                                             :include-deleted? true))

        lost-main      (when (and (some? current) (not (ctk/main-instance? current)))
                         (find-lost-main file-data (ctn/get-component-shape (:objects page) shape)))

        matching-shape (when (and (some? current) (not (ctk/main-instance? current)))
                         (let [root-shape        (ctn/get-component-shape (:objects page) shape)
                               component-file    (if (= (:component-file root-shape) (:id file-data))
                                                   file-data
                                                   (-> (get libraries (:component-file root-shape)) :data))
                               component         (when component-file
                                                   (ctkl/get-component component-file (:component-id root-shape) true))
                               component-shapes  (ctf/get-component-shapes component-file component)]

                           ;; Check if the shape points to the remote main. If so, reassign to the near main.
                           (if-let [near-shape-1 (d/seek #(= (:shape-ref %) (:shape-ref shape)) component-shapes)]
                             near-shape-1
                             ;; Check if it points to any random shape in the page. If so, try to find a matchng
                             ;; shape in the near main component.
                             (when-let [random-shape (some->> (:shape-ref shape) (ctn/get-shape page))]
                               (if-let [near-shape-2 (d/seek #(= (:id %) (:shape-ref random-shape)) component-shapes)]
                                 near-shape-2
                                 ;; If not, check if it's a fostered copy and find a direct main.
                                 (let [head-shape        (ctn/get-head-shape (:objects page) shape)
                                       component-file    (if (= (:component-file head-shape) (:id file-data))
                                                           file-data
                                                           (-> (get libraries (:component-file head-shape)) :data))
                                       component         (when component-file
                                                           (ctkl/get-component component-file (:component-id head-shape) true))
                                       component-shapes  (ctf/get-component-shapes component-file component)]
                                   (if-let [near-shape-3 (d/seek #(= (:id %) (:shape-ref random-shape)) component-shapes)]
                                     near-shape-3
                                     nil)))))))]

    ;; If the copy's component has lost track of its main, point it back to the main. Else, if
    ;; the shape still refers to the remote component, try to find the corresponding near one
    ;; and link to it. If not, detach the shape.
    (cond
      (or (nil? current) (some? ref-shape) (ctk/main-instance? current))
      (do
        (log/debug :hint "repairing shape :ref-shape-not-found" :id (:id shape) :name (:name shape) :page-id page-id)
        (log/debug :hint "  -> shape removed, ref shape found or shape is a main, nothing to repair")
        (pcb/empty-changes nil page-id))

      (some? lost-main)
      (repair-component code error file-data (:component-id lost-main)
                        (fn [component]
                          (log/debug :hint "  -> assign main-instance-id" :main-instance-id (:id lost-main))
                          (assoc component :main-instance-id (:id lost-main))))

      (some? matching-shape)
      (shape-repairs code error file-data
                     (fn [shape]
                       (log/debug :hint "  -> reassign shape-ref to" :shape-ref (:id matching-shape))
                       (assoc shape :shape-ref (:id matching-shape))))

      :else
      (shape-repairs code error file-data
                     (cfh/get-children-ids-with-self (:objects page) (:id shape))
                     detach-shape))))

(defmethod repair-error :ref-shape-is-not-head
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> unhead shape")
                   (ctk/unhead-shape shape))))

(defmethod repair-error :component-id-mismatch
  [code {:keys [args] :as error} file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint (str "  -> set component-id to " (:component-id args)))
                   (log/debug :hint (str "  -> set component-file to " (:component-file args)))
                   (cond-> shape
                     (some? (:component-id args))
                     (assoc :component-id (:component-id args))

                     (nil? (:component-id args))
                     (dissoc :component-id)

                     (some? (:component-file args))
                     (assoc :component-file (:component-file args))

                     (nil? (:component-file args))
                     (dissoc :component-file)))))

(defmethod repair-error :ref-shape-is-head
  [code {:keys [args] :as error} file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> reroot shape")
                   (ctk/rehead-shape shape (:component-file args) (:component-id args)))))

(defmethod repair-error :shape-ref-cycle
  [_ {:keys [shape args] :as error} _file-data _]
  (let [objects   (:objects shape)
        ;; we only have encounter this on deleted components,
        ;; so the relevant objects are inside the component
        to-detach (->> (:cycles-ids args)
                       (map #(get objects %))
                       (map #(ctn/get-head-shape objects %))
                       (map :id)
                       distinct
                       (mapcat #(ctn/get-children-in-instance objects %))
                       (map :id)
                       set)

        detach-shape
        (fn [shape]
          (log/debug :hint "  -> detach shape" :shape-id (:id shape))
          (ctk/detach-shape shape))]

    (log/debug :hint "repairing component :shape-ref-cycle" :id (:id shape) :name (:name shape))
    (update-component-shapes shape objects to-detach detach-shape)))

(defmethod repair-error :shape-ref-in-main
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> unset :shape-ref")
                   (dissoc shape :shape-ref))))

(defmethod repair-error :root-main-not-allowed
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   ;; Convert the shape in a nested main head.
                   (log/debug :hint "  -> unset :component-root")
                   (dissoc shape :component-root))))

(defmethod repair-error :nested-main-not-allowed
  [_ {:keys [shape page-id] :as error} file-data _]
  (let [objects      (-> (ctpl/get-page file-data page-id) :objects)
        current      (get objects (:id shape))
        inside-main? (some ctk/main-instance? (cfh/get-parents objects (:id shape)))

        repair-shape
        (fn [shape]
          ;; Convert the shape in a top main head. It moves to the page
          ;; root only when an ancestor is a main; otherwise it stays in place.
          (log/debug :hint "  -> set :component-root")
          (assoc shape :component-root true))]

    (log/debug :hint "repairing shape :nested-main-not-allowed" :id (:id shape) :name (:name shape) :page-id page-id)
    (if (nil? current)
      (do
        (log/debug :hint "  -> shape removed, nothing to repair")
        (pcb/empty-changes nil page-id))
      (cond-> (-> (pcb/empty-changes nil page-id)
                  (pcb/with-file-data file-data)
                  (pcb/update-shapes [(:id shape)] repair-shape))
        inside-main?
        (pcb/change-parent uuid/zero [current] nil {:allow-altering-copies true})))))

(defmethod repair-error :root-copy-not-allowed
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   ;; Convert the shape in a nested copy head.
                   (log/debug :hint "  -> unset :component-root")
                   (dissoc shape :component-root))))

(defmethod repair-error :nested-copy-not-allowed
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   ;; Convert the shape in a top copy root.
                   (log/debug :hint "  -> set :component-root")
                   (assoc shape :component-root true))))

(defmethod repair-error :not-head-main-not-allowed
  [code error file-data _]
  (shape-repairs code error file-data detach-shape))

(defmethod repair-error :not-head-copy-not-allowed
  [code error file-data _]
  (shape-repairs code error file-data detach-shape))

(defmethod repair-error :instance-head-not-frame
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> set :type :frame")
                   (assoc shape :type :frame
                          :fills []
                          :hide-in-viewer true
                          :r1 0
                          :r2 0
                          :r3 0
                          :r4 0))))

(defmethod repair-error :component-nil-objects-not-allowed
  [code {component :shape :as error} file-data _]   ; in this error the :shape argument is the component
  (repair-component code (dissoc error :page-id) file-data (:id component)
                    (fn [component]
                      ;; Remove the objects key, or set it to {} if the component is deleted
                      (if (:deleted component)
                        (do
                          (log/debug :hint "  -> set :objects {}")
                          (assoc component :objects {}))
                        (do
                          (log/debug :hint "  -> remove :objects")
                          (dissoc component :objects))))
                    true))

(defmethod repair-error :non-deleted-component-cannot-have-objects
  [code {component :shape :as error} file-data _]   ; in this error the :shape argument is the component
  (repair-component code (dissoc error :page-id) file-data (:id component)
                    (fn [component]
                      (if-not (:deleted component)
                        (do
                          (log/debug :hint "  -> remove :objects")
                          (dissoc component :objects))
                        component))
                    true))

(defn- find-claiming-main
  "Return `[page main]` for a shape, on any page of the file, that is a main
  of `component`; nil if there is none."
  [file-data component]
  (some (fn [page]
          (when-let [main (d/seek #(and (ctk/main-instance? %)
                                        (= (:component-id %) (:id component))
                                        (= (:component-file %) (:id file-data)))
                                  (ctn/shapes-seq page))]
            [page main]))
        (ctpl/pages-seq file-data)))

(defn- detach-copies
  "Return `changes` with every copy of `component` detached on every page of
  the file, so none points to the removed component.

  A copy nested in a copy of another component links to the main of that
  other component, which still exists: it only loses its head, and keeps its
  `:shape-ref`s. Any other copy links to the missing main, so it becomes plain
  shapes with all its subtree. The copies of other components nested in it
  lose their links too: they point to shapes of the missing main, so there is
  nothing to advance them to."
  [changes file-data component]
  (reduce
   (fn [changes page]
     (let [objects    (:objects page)
           heads      (filter #(ctk/instance-of? % (:id file-data) (:id component))
                              (ctn/shapes-seq page))
           in-copy?   (fn [head]
                        (let [parent-head (ctn/get-head-shape objects (get objects (:parent-id head)))]
                          (and (ctk/subinstance-head? head)
                               (not (ctk/swapped? head))
                               (some? parent-head)
                               (not (ctk/main-instance? parent-head)))))
           nested-ids (into [] (comp (filter in-copy?) (map :id)) heads)
           flat-ids   (into [] (comp (remove in-copy?)
                                     (mapcat #(cfh/get-children-ids-with-self objects (:id %))))
                            heads)]
       (if (empty? heads)
         changes
         (let [detach (-> (pcb/empty-changes nil (:id page))
                          (pcb/with-file-data file-data)
                          (pcb/update-shapes nested-ids ctk/unhead-shape)
                          (pcb/update-shapes flat-ids ctk/detach-shape))]
           (-> changes
               (update :redo-changes into (:redo-changes detach))
               (update :undo-changes #(concat (:undo-changes detach) %)))))))
   changes
   (ctpl/pages-seq file-data)))

(defmethod repair-error :component-main-not-found
  [_ {component :shape} file-data _]   ; in this error the :shape argument is the component
  ;; An earlier repair of the same pass may have fixed the component, so read
  ;; it again from the current data.
  (let [component  (ctkl/get-component file-data (:id component))
        fixed?     (or (nil? component)
                       (some? (ctf/get-component-root file-data component)))
        [page main] (when-not fixed?
                      (find-claiming-main file-data component))]

    (log/debug :hint "repairing component :component-main-not-found" :id (:id component) :name (:name component))
    (cond
      fixed?
      (pcb/empty-changes nil)

      (some? main)
      (do
        (log/debug :hint "  -> relink main" :main-instance-id (:id main) :main-instance-page (:id page))
        (-> (pcb/empty-changes nil)
            (pcb/with-library-data file-data)
            (pcb/update-component (:id component)
                                  #(assoc % :main-instance-id (:id main) :main-instance-page (:id page)))))

      :else
      (do
        (log/debug :hint "  -> remove component without main")
        (-> (detach-copies (pcb/empty-changes nil) file-data component)
            (update :redo-changes conj {:type :del-component
                                        :id (:id component)
                                        :skip-undelete? true}))))))

(defmethod repair-error :invalid-text-touched
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> add :content-group to :touched-groups")
                   (update shape :touched ctk/set-touched-group :content-group))))

(defmethod repair-error :token-values-mismatch
  [_ {:keys [shape page-id] :as error} file-data _]
  (let [repair-shape
        (fn [shape]
          (log/debug :hint "  -> remove the values without a token")
          (update shape :token-values #(apply dissoc % (cttv/orphan-attrs shape))))]

    (log/debug :hint "repairing shape :token-values-mismatch" :id (:id shape) :name (:name shape) :page-id page-id)
    (-> (pcb/empty-changes nil page-id)
        (pcb/with-file-data file-data)
        (pcb/update-shapes [(:id shape)] repair-shape))))

(defmethod repair-error :missing-touched-groups
  [_ {:keys [shape page-id args] :as error} file-data _]
  (let [groups (:groups args)

        repair-shape
        (fn [shape]
          ;; Add the sync groups of the attributes that differ from the main
          (log/debug :hint "  -> add groups to :touched" :groups groups)
          (update shape :touched (fnil into #{}) groups))]

    (log/debug :hint "repairing shape :missing-touched-groups" :id (:id shape) :name (:name shape) :page-id page-id)
    (-> (pcb/empty-changes nil page-id)
        (pcb/with-file-data file-data)
        (pcb/update-shapes [(:id shape)] repair-shape))))

(defmethod repair-error :legacy-text-touched
  [code {:keys [shape page-id] :as error} file-data libraries]
  (let [page (ctpl/get-page file-data page-id)
        file {:id (:id file-data) :data file-data}
        ref  (when (ctk/in-component-copy? shape)
               (ctf/find-ref-shape file (ctn/make-container page :page) libraries shape
                                   :include-deleted? true))]
    (shape-repairs code error file-data
                   #(assoc % :touched (cfcp/recompute-text-touched % ref)))))

(defmethod repair-error :misplaced-slot
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> remove swap-slot")
                   (cfss/remove-swap-slot shape))))

(defmethod repair-error :misplaced-swap-group
  [code error file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> remove :swap-group")
                   (ctk/remove-swap-group shape))))

(defmethod repair-error :ref-not-in-near-main
  [code {:keys [shape page-id] :as error} file-data libraries]
  (let [page     (ctpl/get-page file-data page-id)
        file     {:id (:id file-data) :data file-data}
        objects  (:objects page)
        replaced (cfcp/find-replaced-shape file (ctn/make-container page :page) libraries shape)
        ids      (cfh/get-children-ids-with-self objects (:id shape))]
    (if (some? replaced)
      (do (log/debug :hint "  -> take the position of" :shape-ref (:id replaced))
          (shape-repairs code error file-data ids
                         (ctf/take-position file libraries objects shape (:id replaced) replaced)))
      ;; no position to take: the copy keeps its content, detached
      (shape-repairs code error file-data ids ctk/detach-shape))))

(defmethod repair-error :duplicate-ref
  [_ {:keys [shape page-id] :as error} file-data _]
  (let [page    (ctpl/get-page file-data page-id)
        objects (:objects page)
        ;; sync pairs the first child that refers to a main shape; the
        ;; others have no position to take
        extra   (->> (:shapes shape)
                     (map #(get objects %))
                     (reduce (fn [[seen extra] child]
                               (let [ref (:shape-ref child)]
                                 (if (and (some? ref) (contains? seen ref))
                                   [seen (conj extra (:id child))]
                                   [(cond-> seen (some? ref) (conj ref)) extra])))
                             [#{} []])
                     (second))
        ids     (mapcat #(cfh/get-children-ids-with-self objects %) extra)]
    (log/debug :hint "repairing shape :duplicate-ref" :id (:id shape) :name (:name shape) :page-id page-id)
    (log/debug :hint "  -> delete shapes" :shape-ids ids)
    (-> (pcb/empty-changes nil page-id)
        (pcb/with-file-data file-data)
        (pcb/remove-objects ids))))

(defn- set-variant-id
  [variant-id shape]
  (log/debug :hint (str "  -> set variant-id to " variant-id))
  (assoc shape :variant-id variant-id))

(defmethod repair-error :main-instance-not-a-variant
  [_ {:keys [shape page-id args]} file-data _]
  (let [variant-id (:variant-id args)
        component  (get-in file-data [:components (:component-id args)])
        repair-shape
        (fn [shape]
          ;; Set the desired variant-id
          (log/debug :hint (str "  -> set variant-id to " variant-id))
          (assoc shape :variant-id variant-id))]

    (log/debug :hint "repairing shape :main-instance-not-a-variant" :id (:id shape) :name (:name shape) :page-id page-id)
    (if (:deleted component)
      ;; The main of a deleted component lives in the component's objects
      (-> (pcb/empty-changes nil)
          (pcb/with-library-data file-data)
          (pcb/update-component (:id component)
                                #(update-in % [:objects (:id shape)] repair-shape)
                                {:objects? true}))
      (-> (pcb/empty-changes nil page-id)
          (pcb/with-file-data file-data)
          (pcb/update-shapes [(:id shape)] repair-shape)))))

(defmethod repair-error :variant-container-child-not-main
  [_ {:keys [shape page-id args]} file-data _]
  (let [objects   (:objects (ctpl/get-page file-data page-id))
        board-id  (:variant-id args)
        parent-id (dm/get-in objects [board-id :parent-id])
        parent-shapes (:shapes (get objects parent-id))
        index         (or (some-> (cfh/get-position-on-parent objects board-id) inc)
                          (count parent-shapes))]
    (log/debug :hint "repairing shape :variant-container-child-not-main" :id (:id shape) :name (:name shape) :page-id page-id)
    (log/debug :hint "  -> move shape out of the variant container" :parent-id parent-id :index index)
    (-> (pcb/empty-changes nil page-id)
        (pcb/with-file-data file-data)
        (pcb/change-parent parent-id [shape] index {:allow-altering-copies true}))))

(defmethod repair-error :main-instance-invalid-variant-id
  [code {:keys [args] :as error} file-data _]
  (shape-repairs code error file-data #(set-variant-id (:variant-id args) %)))

(defn- repair-variant-member-changes
  [file-data member]
  (let [component      (:component member)
        props          (:props member)
        variant-name   (ctv/properties-to-name props)
        changed?       (cfv/variant-props-changed? component props)
        main-id        (:main-instance-id component)
        page-id        (:main-instance-page component)
        deleted?       (:deleted component)
        shape          (cfv/get-variant-main-shape file-data component)
        label-differs? (cfv/variant-main-label-changed? file-data component props)
        comp-changes
        (when (or changed?
                  (and deleted? label-differs?))
          (log/debug :hint "  -> write variant properties"
                     :component-id (:id component)
                     :changed changed?
                     :label-differs label-differs?)
          (-> (pcb/empty-changes nil)
              (pcb/with-library-data file-data)
              (pcb/update-component
               (:id component)
               (fn [component]
                 (cond-> component
                   changed?
                   (assoc :variant-properties props)

                   (and (not deleted?) changed?)
                   (dissoc :objects)

                   (and deleted? (nil? (:objects component)))
                   (assoc :objects {})

                   (and deleted?
                        label-differs?
                        (map? (get-in component [:objects main-id])))
                   (assoc-in [:objects main-id :variant-name] variant-name)))
               ;; The repair rewrites the stored shapes: it drops them from
               ;; a live component and fixes the label in a deleted one
               {:objects? true})))
        shape-changes
        (when (and (not deleted?) label-differs? (map? shape))
          (log/debug :hint "  -> set variant-name" :variant-name variant-name :page-id page-id)
          (-> (pcb/empty-changes nil page-id)
              (pcb/with-file-data file-data)
              (pcb/update-shapes [main-id]
                                 (fn [shape]
                                   (assoc shape :variant-name variant-name)))))]
    (cond-> (or comp-changes (pcb/empty-changes nil))
      shape-changes (pcb/concat-changes shape-changes))))

(defn- repair-variant-property-set
  [file-data shape page-id owner-id]
  (let [objects  (if (some? owner-id)
                   (get-in file-data [:components owner-id :objects])
                   (get-in file-data [:pages-index page-id :objects]))
        ;; An earlier repair of this pass may have changed the board
        board    (get objects (:id shape) shape)
        members  (cfv/get-variant-members-props file-data objects board ctv/align-properties-set)]
    (reduce (fn [changes member]
              (pcb/concat-changes changes
                                  (repair-variant-member-changes file-data member)))
            (pcb/empty-changes nil)
            members)))

(defn- repair-solo-variant-properties
  [file-data component]
  (repair-variant-member-changes
   file-data
   {:component component
    :props     (ctv/sanitize-properties (or (:variant-properties component) []))}))

(defmethod repair-error :invalid-variant-properties
  [_ {:keys [shape page-id args]} file-data _]
  (log/debug :hint "repairing :invalid-variant-properties" :id (:id shape) :page-id page-id)
  (if (ctk/is-variant-container? shape)
    (repair-variant-property-set file-data shape page-id (:component-id args))
    (repair-solo-variant-properties file-data
                                    (get-in file-data [:components (:id shape)]))))

(defmethod repair-error :variant-main-outside-board
  [_ {:keys [args]} file-data _]
  ;; Detach the variant, as the editor does when a variant leaves its board.
  ;; The error comes from the main shape or from its component.
  (let [component     (get-in file-data [:components (:component-id args)])
        page-id       (:main-instance-page component)
        main          (cfv/get-variant-main-shape file-data component)
        props         (ctv/sanitize-properties (or (:variant-properties component) []))
        new-name      (ctv/variant-name-to-name
                       (assoc main :variant-name (ctv/properties-to-name props)))]
    (log/debug :hint "repairing component :variant-main-outside-board" :id (:id component) :page-id page-id)
    (-> (pcb/empty-changes nil page-id)
        (pcb/with-file-data file-data)
        (pcb/with-library-data file-data)
        (clvp/generate-detach-variant main new-name))))

(defmethod repair-error :variant-not-main
  [_ {:keys [shape page-id]} file-data _]
  (let [page      (ctpl/get-page file-data page-id)
        current   (get (:objects page) (:id shape))
        component (ctkl/get-component file-data (:component-id shape))
        ;; A stale :main-instance-page is fixed by the
        ;; :invalid-main-instance-page repair once the shape is a main again.
        claimed?  (and (some? component)
                       (= (:component-file shape) (:id file-data))
                       (= (:main-instance-id component) (:id shape)))]
    (log/debug :hint "repairing shape :variant-not-main" :id (:id shape) :name (:name shape) :page-id page-id)
    (cond
      (nil? current)
      (do
        (log/debug :hint "  -> shape removed, nothing to repair")
        (pcb/empty-changes nil page-id))

      claimed?
      (do
        (log/debug :hint "  -> set :main-instance")
        (-> (pcb/empty-changes nil page-id)
            (pcb/with-file-data file-data)
            (pcb/update-shapes [(:id shape)] #(assoc % :main-instance true))))

      :else
      (let [shape-ids (cfh/get-children-ids-with-self (:objects page) (:id shape))]
        (log/debug :hint "  -> delete shapes" :shape-ids shape-ids)
        (-> (pcb/empty-changes nil page-id)
            (pcb/with-file-data file-data)
            (pcb/remove-objects shape-ids))))))

(defmethod repair-error :parent-not-variant
  [code {:keys [shape] :as error} file-data _]
  (shape-repairs code error file-data [(:parent-id shape)]
                 (fn [parent]
                   (log/debug :hint "  -> set :is-variant-container true")
                   (assoc parent :is-variant-container true))))

(defmethod repair-error :variant-container-bad-name
  [_ {:keys [shape page-id args]} file-data _]
  (let [clean-name (:clean-name args)

        repair-shape
        (fn [shape]
          (log/debug :hint "  -> set :name of shape" :id (:id shape) :name clean-name)
          (assoc shape :name clean-name))

        repair-component
        (fn [component]
          (let [[path name] (cpn/split-group-name clean-name)]
            (log/debug :hint "  -> set :path and :name of component" :id (:id component) :path path :name name)
            (assoc component :path path :name name)))

        all-shape-ids
        (cons (:id shape) (:shapes shape))

        objects
        (dm/get-in file-data [:pages-index page-id :objects])

        all-main-instances
        (map (d/getf objects) (:shapes shape))

        all-component-ids
        (map :component-id all-main-instances)]

    (log/debug :hint "repairing shape :variant-container-bad-name" :id (:id shape) :name (:name shape) :page-id page-id)
    (as-> (pcb/empty-changes nil page-id) $
      (pcb/with-file-data $ file-data)
      (pcb/with-library-data $ file-data)
      (pcb/update-shapes $ all-shape-ids repair-shape)
      (reduce #(pcb/update-component %1 %2 repair-component)
              $
              all-component-ids))))

(defmethod repair-error :variant-main-bad-name
  [code {:keys [args] :as error} file-data _]
  (shape-repairs code error file-data
                 (fn [shape]
                   (log/debug :hint "  -> set :name" :name (:variant-name args))
                   (assoc shape :name (:variant-name args)))))

(defn- get-rewritten-variant-props
  "Props the property repair would store for this main. On its board,
   the props of its member in the board's set, or nil when it is not a
   qualifying member, so the caller keeps the stored vector. Elsewhere,
   its own cleaned props. Reads the main as earlier repairs of this pass
   left it."
  [file-data shape component page-id]
  (let [objects (get-in file-data [:pages-index page-id :objects])
        shape   (get objects (:id shape) shape)
        parent  (get objects (:parent-id shape))]
    (if (and (ctk/is-variant-container? parent)
             (= (:variant-id shape) (:id parent)))
      (some (fn [member]
              (when (= (:id component) (:component-id member))
                (:props member)))
            (cfv/get-variant-members-props file-data objects parent ctv/align-properties-set))
      (ctv/sanitize-properties (or (:variant-properties component) [])))))

(defmethod repair-error :variant-main-bad-variant-name
  [_ {:keys [shape page-id]} file-data _]
  (let [component    (get-in file-data [:components (:component-id shape)])
        props        (get-rewritten-variant-props file-data shape component page-id)
        variant-name (ctv/properties-to-name (or props (:variant-properties component)))
        repair-fn
        (fn [shape]
          (log/debug :hint "  -> set :variant-name" :variant-name variant-name)
          (assoc shape :variant-name variant-name))]
    (log/dbg :hint "repairing shape :variant-main-bad-variant-name" :id (:id shape) :name (:name shape) :page-id page-id)
    (-> (pcb/empty-changes nil page-id)
        (pcb/with-file-data file-data)
        (pcb/update-shapes [(:id shape)] repair-fn))))

(defmethod repair-error :variant-component-bad-name
  [code {:keys [shape args] :as error} file-data _]
  (let [[path name] (cpn/split-group-name (:variant-container-name args))]
    (repair-component code error file-data (:component-id shape)
                      (fn [component]
                        (log/debug :hint "  -> set :path and :name" :path path :name name)
                        (assoc component :path path :name name)))))

(defmethod repair-error :variant-component-bad-id
  [code {:keys [shape args] :as error} file-data _]
  (let [repair-fn #(set-variant-id (:variant-id args) %)]
    (pcb/concat-changes
     (shape-repairs code error file-data repair-fn)
     (repair-component code error file-data (:component-id shape) repair-fn))))

(defmethod repair-error :missing-tokens-status
  [_ _ file-data _]
  (let [tokens-lib (cfo/get-tokens-lib file-data)
        tokens-status (cfo/make-tokens-status-from-lib tokens-lib)]
    (log/debug :hint "repairing shape :tokens-status-missing")
    (log/debug :hint "  -> add a tokens-status generated from the library")
    (-> (pcb/empty-changes nil)
        (pcb/with-library-data file-data)
        (pcb/set-tokens-status tokens-status))))

(defmethod repair-error :default
  [_ error file _]
  (log/error :hint "Unknown error code, don't know how to repair" :code (:code error))
  file)

(def ^:private main-instance-codes
  "Errors in the pointer from a component to its main instance. Until
  they are repaired, the copies of the component find no near main."
  #{:invalid-main-instance-id :invalid-main-instance-page :invalid-main-instance})

(defn- repairable-now
  "The errors to repair in this pass: a copy shape whose main is not found
  waits for a later pass while some component's main instance is being
  repaired, as the main may be found then."
  [errors]
  (if (some (comp main-instance-codes :code) errors)
    (remove #(= :ref-shape-not-found (:code %)) errors)
    errors))

(defn- repair-file*
  "Repair `errors` in `file`. Return `{:data data' :changes redo-changes}`.

  Each repair is built on the data left by the previous ones, so two
  repairs that write the same component or shape attribute do not undo
  each other. The `:shape` of each error is still the one taken by the
  validation."
  [{:keys [data id]} libraries errors]
  (log/debug :hint "repairing file" :id (str id) :errors (count errors))
  (reduce (fn [{:keys [data] :as result} error]
            (let [{:keys [redo-changes]} (repair-error (:code error) error data libraries)]
              (cond-> result
                (seq redo-changes)
                (-> (assoc :data (cfc/process-changes data redo-changes))
                    (update :changes into redo-changes)))))
          {:data data :changes []}
          (repairable-now errors)))

(defn repair-file
  "Return the redo changes that repair `errors` in `file`. Applied in
  order to the file data, they give the repaired data."
  [file libraries errors]
  (:changes (repair-file* file libraries errors)))

(defn- error-fingerprint
  [errors]
  (frequencies (map #(dissoc % :shape) errors)))

(defn repair-file-until-valid
  "Repeatedly validate and repair `file` until `errors-fn` returns nil,
  a repair pass leaves `:data` unchanged, or the error fingerprint
  (errors without `:shape`) is unchanged from the previous pass.

  `errors-fn` is `(fn [file applied-changes] errors-or-nil)`. Never
  changes `:revn`.

  Returns `{:file file' :changes [...] :iterations n :errors remaining}`."
  [file libraries errors-fn & {:keys [max-iterations initial-errors]
                               :or {max-iterations 10}}]
  (loop [file        file
         applied     []
         iteration   0
         prev-fp     nil
         seed-errors initial-errors]
    (if (>= iteration max-iterations)
      {:file       file
       :changes    applied
       :iterations iteration
       :errors     (not-empty (errors-fn file applied))}
      (let [errors (if (and (zero? iteration) (some? seed-errors))
                     seed-errors
                     (errors-fn file applied))]
        (if (empty? errors)
          {:file       file
           :changes    applied
           :iterations iteration
           :errors     nil}
          (let [fp (error-fingerprint errors)]
            (cond
              (= fp prev-fp)
              {:file       file
               :changes    applied
               :iterations (inc iteration)
               :errors     (not-empty errors)}

              :else
              (let [{data' :data batch :changes} (repair-file* file libraries errors)]
                (if (= data' (:data file))
                  {:file       file
                   :changes    applied
                   :iterations (inc iteration)
                   :errors     (not-empty errors)}
                  (recur (assoc file :data data')
                         (into applied batch)
                         (inc iteration)
                         fp
                         nil))))))))))

(defn repair-shapes
  "Return the redo changes that repair the shapes `shape-ids`, and their
  children, on page `page-id` of `file`. The result holds redo changes
  only, and is empty when the shapes are valid. The check runs from the
  outermost component root above each id, so a shape inside a component
  sees its context, but only errors on the given shapes and their
  children are repaired. Libraries without `:data` are ignored: a copy
  of one of their components is not reported as broken."
  [file page-id shape-ids libraries]
  (let [libraries (into {} (filter (comp :data val)) libraries)
        errors-fn
        (fn [file _]
          (let [page    (ctpl/get-page (:data file) page-id)
                objects (:objects page)
                scope   (into #{} (mapcat #(cfh/get-children-ids-with-self objects %))
                              shape-ids)
                top-ids (into #{}
                              (map #(or (->> (cfh/get-parents-with-self objects %)
                                             (filter ctk/instance-root?)
                                             last
                                             :id)
                                        %))
                              shape-ids)]
            (not-empty
             (into []
                   (comp (mapcat #(cfval/validate-shape % file page libraries))
                         (filter #(contains? scope (:id (:shape %)))))
                   top-ids))))]
    (:changes (repair-file-until-valid file libraries errors-fn))))
