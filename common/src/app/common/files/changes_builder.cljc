;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.changes-builder
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as cfc]
   [app.common.files.helpers :as cfh]
   [app.common.files.tokens :as cfo]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.file.change :as ctfc]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.token-values :as cttv]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [clojure.datafy :refer [datafy]]))

;; Auxiliary functions to help create a set of changes (undo + redo)
;; TODO: this is a duplicate schema
(def schema:changes
  (sm/register!
   ^{::sm/type ::changes}
   [:map {:title "changes"}
    [:redo-changes vector?]
    [:undo-changes seq?]
    [:origin {:optional true} ::sm/any]
    [:save-undo? {:optional true} boolean?]
    [:stack-undo? {:optional true} boolean?]
    [:undo-group {:optional true} ::sm/any]]))

(def check-changes
  (sm/check-fn schema:changes))

(defn patch-entry
  "Build an exact entry change from a destination and an already computed effect."
  [target effect]
  (ctfc/patch-entry target effect))

(defn patch-data
  "Build a change to direct data fields or section states."
  [effect]
  (ctfc/patch-data effect))

(defn patch-context
  "Build a change to the versioned file context."
  [effect]
  (ctfc/patch-context effect))

(defn empty-changes
  ([origin page-id]
   (let [changes (empty-changes origin)]
     (with-meta changes
       {::page-id page-id})))
  ([]
   {:redo-changes []     ;; redo-changes is a vector so that conj adds things at the end, in order of execution
    :undo-changes '()})  ;; undo-changes is a list to conj things at the beginning, so they execute in the reverse order when undoing several changes
  ([origin]
   {:redo-changes []
    :undo-changes '()
    :origin origin}))

(defn empty-changes?
  [changes]
  (empty? (:redo-changes changes)))

(defn set-save-undo?
  [changes save-undo?]
  (assoc changes :save-undo? save-undo?))

(defn set-stack-undo?
  [changes stack-undo?]
  (assoc changes :stack-undo? stack-undo?))

(defn set-undo-group
  [changes undo-group]
  (cond-> changes
    (some? undo-group)
    (assoc :undo-group undo-group)))

(defn set-translation?
  [changes translation?]
  (cond-> changes
    translation?
    (assoc :translation? true)))

(defn set-skip-component-sync?
  [changes skip-component-sync?]
  (cond-> changes
    skip-component-sync?
    (assoc :skip-component-sync? true)))

(defn with-page
  [changes page]
  (vary-meta changes assoc
             ::page page
             ::page-id (:id page)))

(defn with-page-id
  [changes page-id]
  (vary-meta changes assoc
             ::page-id page-id))

(defn with-container
  [changes container]
  (if (cfh/page? container)
    (vary-meta changes assoc ::page-id (:id container))
    (vary-meta changes assoc ::component-id (:id container))))

(defn with-objects
  [changes objects]
  (let [fdata (ctf/make-file-data (uuid/next) uuid/zero)
        fdata (assoc-in fdata [:pages-index uuid/zero :objects] objects)]
    (vary-meta changes assoc
               ::file-data fdata
               ::applied-changes-count 0)))

(defn with-file-data
  [changes fdata]
  (let [page-id (::page-id (meta changes))
        fdata (assoc-in fdata [:pages-index uuid/zero]
                        (get-in fdata [:pages-index page-id]))]
    (vary-meta changes assoc
               ::file-data fdata
               ::applied-changes-count 0)))

(defn with-library-data
  [changes data]
  (vary-meta changes assoc
             ::library-data data))

(defn amend-last-change
  "Modify the last redo-changes added with an update function."
  [changes f]
  (update changes :redo-changes
          #(conj (pop %) (f (peek %)))))

(defn amend-changes
  "Modify all redo-changes with an update function."
  [changes f]
  (update changes :redo-changes #(mapv f %)))

;; redo-changes is a vector and :undo-changes is a list
(defn concat-changes
  "`changes1` followed by `changes2`: the redo changes of the second after
  those of the first, its undo changes before. The undo list is built at
  once, so joining many changes nests no lazy sequences."
  [changes1 changes2]
  (-> changes1
      (update :redo-changes d/concat-vec (:redo-changes changes2))
      (update :undo-changes #(reduce conj (or % '()) (reverse (:undo-changes changes2))))))

; TODO: remove this when not needed
(defn- assert-page-id!
  [changes]
  (assert
   (contains? (meta changes) ::page-id)
   "Give a page-id or call (with-page) before using this function"))

(defn- assert-page!
  [changes]
  (assert
   (contains? (meta changes) ::page)
   "Give a page or call (with-page) before using this function"))

(defn- assert-container-id!
  [changes]
  (assert
   (or (contains? (meta changes) ::page-id)
       (contains? (meta changes) ::component-id))
   "Give a page-id or call (with-container) before using this function"))

(defn- assert-objects!
  [changes]
  (assert
   (contains? (meta changes) ::file-data)
   "Call (with-objects) before using this function"))

(defn- assert-library!
  [changes]
  (assert
   (contains? (meta changes) ::library-data)
   "Call (with-library-data) before using this function"))

(defn- assert-file-data!
  [changes]
  (assert
   (contains? (meta changes) ::file-data)
   "Call (with-file-data) before using this function"))

(defn lookup-objects
  [changes]
  (let [data (::file-data (meta changes))]
    (dm/get-in data [:pages-index uuid/zero :objects])))

(defn apply-changes-local
  [changes & {:keys [apply-to-library?]}]
  (assert (check-changes changes)
          "expected valid changes")

  (if-let [file-data (and (not (::skip-local? (meta changes)))
                          (::file-data (meta changes)))]
    (let [library-data  (::library-data (meta changes))
          index         (::applied-changes-count (meta changes))
          redo-changes  (:redo-changes changes)
          new-changes   (if (< index (count redo-changes))
                          (->> (subvec (:redo-changes changes) index)
                               ;; Validation only makes sense on the real file data
                               (cfc/skip-validate-changes)
                               (map #(-> %
                                         (assoc :page-id uuid/zero)
                                         (dissoc :component-id))))
                          [])
          new-file-data (cfc/process-changes file-data new-changes)
          new-library-data (if apply-to-library?
                             (cfc/process-changes library-data new-changes)
                             library-data)]
      (vary-meta changes assoc ::file-data new-file-data
                 ::library-data new-library-data
                 ::applied-changes-count (count redo-changes)))
    changes))

(defn add-changes
  "Add the changes `redo` and their inverse `undo`, on the objects of
  `container` (a page or a component), and apply them locally. Each list is
  added in order, as one `conj` after another."
  [changes container redo undo]
  (let [in-container (if (cfh/page? container)
                       #(assoc % :page-id (:id container))
                       #(assoc % :component-id (:id container)))]
    (-> changes
        (update :redo-changes into (map in-container) redo)
        (update :undo-changes into (map in-container) undo)
        (apply-changes-local))))

(defn skip-local
  "Stop applying changes to the builder objects."
  [changes skip?]
  (vary-meta changes assoc ::skip-local? skip?))

(defn- without-changes-local
  "Append changes through `f` without applying them to the mounted page's
  working state."
  [changes f]
  (if (contains? (meta changes) ::file-data)
    (let [changes (-> changes (apply-changes-local) (f))]
      (vary-meta changes assoc ::applied-changes-count (count (:redo-changes changes))))
    (f changes)))

(defn concat-changes-without-local
  "Append `other` without applying it to the mounted page's working state."
  [changes other]
  (without-changes-local changes #(concat-changes % other)))

;; Page changes

(defn add-empty-page
  [changes id name]
  (-> changes
      (update :redo-changes conj {:type :add-page :id id :name name})
      (update :undo-changes conj {:type :del-page :id id})
      (apply-changes-local)))

(defn add-page
  [changes {:keys [id] :as page}]
  (-> changes
      (update :redo-changes conj {:type :add-page :id id :page page})
      (update :undo-changes conj {:type :del-page :id id})
      (apply-changes-local)))

(defn mod-page
  ([changes options]
   (assert-page! changes)
   (let [page (::page (meta changes))]
     (mod-page changes page options)))

  ([changes page {:keys [name background pixel-grid-color pixel-grid-opacity] :as options}]
   (let [change {:type :mod-page :id (:id page)}
         redo   (cond-> change
                  (some? name)
                  (assoc :name name)

                  (some? background)
                  (assoc :background background)

                  (contains? options :background-token)
                  (assoc :background-token (:background-token options))

                  (some? pixel-grid-color)
                  (assoc :pixel-grid-color pixel-grid-color)

                  (some? pixel-grid-opacity)
                  (assoc :pixel-grid-opacity pixel-grid-opacity))

         undo   (cond-> change
                  (some? name)
                  (assoc :name (:name page))

                  (some? background)
                  (assoc :background (:background page))

                  (contains? options :background-token)
                  (assoc :background-token (:background-token page))

                  (some? pixel-grid-color)
                  (assoc :pixel-grid-color (:pixel-grid-color page))

                  (some? pixel-grid-opacity)
                  (assoc :pixel-grid-opacity (:pixel-grid-opacity page)))]

     (-> changes
         (update :redo-changes conj redo)
         (update :undo-changes conj undo)
         (apply-changes-local)))))

(defn set-plugin-data
  ([changes namespace key value]
   (set-plugin-data changes :file nil nil namespace key value))
  ([changes type id namespace key value]
   (set-plugin-data changes type id nil namespace key value))
  ([changes type id page-id namespace key value]
   (assert-file-data! changes)
   (let [data (::file-data (meta changes))
         old-val
         (case type
           :file
           (dm/get-in data [:plugin-data namespace key])

           :page
           (dm/get-in data [:pages-index id :options :plugin-data namespace key])

           :shape
           (dm/get-in data [:pages-index page-id :objects id :plugin-data namespace key])

           :color
           (dm/get-in data [:colors id :plugin-data namespace key])

           :typography
           (dm/get-in data [:typographies id :plugin-data namespace key])

           :component
           (dm/get-in data [:components id :plugin-data namespace key]))

         redo-change
         (cond-> {:type :set-plugin-data
                  :object-type type
                  :namespace namespace
                  :key key
                  :value value}
           (uuid? id)
           (assoc :object-id id)

           (uuid? page-id)
           (assoc :page-id page-id))

         undo-change
         (cond-> {:type :set-plugin-data
                  :object-type type
                  :namespace namespace
                  :key key
                  :value old-val}
           (uuid? id)
           (assoc :object-id id)

           (uuid? page-id)
           (assoc :page-id page-id))]

     (-> changes
         (update :redo-changes conj redo-change)
         (update :undo-changes conj undo-change)
         (apply-changes-local)))))

(defn del-page
  [changes page]
  (let [page-id (:id page)]
    (assert (some? page-id) "page must have a valid :id")
    (-> changes
        (update :redo-changes conj {:type :del-page :id page-id})
        (update :undo-changes conj {:type :add-page :id page-id :page page})
        (apply-changes-local))))

(defn move-page
  [changes page-id index prev-index]
  (-> changes
      (update :redo-changes conj {:type :mov-page :id page-id :index index})
      (update :undo-changes conj {:type :mov-page :id page-id :index prev-index})
      (apply-changes-local)))

(defn set-guide
  [changes id guide]
  (assert-page-id! changes)
  (assert-page! changes)
  (let [page-id (::page-id (meta changes))
        page    (::page (meta changes))
        old-val (dm/get-in page [:guides id])]

    (-> changes
        (update :redo-changes conj {:type :set-guide
                                    :page-id page-id
                                    :id id
                                    :params guide})
        (update :undo-changes conj {:type :set-guide
                                    :page-id page-id
                                    :id id
                                    :params old-val}))))

(defn set-flow
  [changes id flow]
  (assert-page-id! changes)
  (assert-page! changes)
  (let [page-id (::page-id (meta changes))
        page    (::page (meta changes))
        old-val (dm/get-in page [:flows id])

        changes (-> changes
                    (update :redo-changes conj {:type :set-flow
                                                :page-id page-id
                                                :id id
                                                :params flow})
                    (update :undo-changes conj {:type :set-flow
                                                :page-id page-id
                                                :id id
                                                :params old-val}))]
    ;; FIXME: not sure if we need this
    (apply-changes-local changes)))

(defn set-comment-thread-position
  [changes {:keys [id frame-id position] :as thread}]
  (assert-page-id! changes)
  (assert-page! changes)
  (let [page-id (::page-id (meta changes))
        page    (::page (meta changes))

        old-val (dm/get-in page [:comment-thread-positions id])

        changes (-> changes
                    (update :redo-changes conj {:type :set-comment-thread-position
                                                :comment-thread-id id
                                                :page-id page-id
                                                :frame-id frame-id
                                                :position position})
                    (update :undo-changes conj {:type :set-comment-thread-position
                                                :page-id page-id
                                                :comment-thread-id id
                                                :frame-id (:frame-id old-val)
                                                :position (:position old-val)}))]
    ;; FIXME: not sure if we need this
    (apply-changes-local changes)))

(defn set-default-grid
  [changes type params]
  (assert-page-id! changes)
  (assert-page! changes)
  (let [page-id (::page-id (meta changes))
        page    (::page (meta changes))
        old-val (dm/get-in page [:grids type])

        changes (update changes :redo-changes conj {:type :set-default-grid
                                                    :page-id page-id
                                                    :grid-type type
                                                    :params params})
        changes (update changes :undo-changes conj {:type :set-default-grid
                                                    :page-id page-id
                                                    :grid-type type
                                                    :params old-val})]
    ;; FIXME: not sure if we need this
    (apply-changes-local changes)))

;; Shape tree changes

(defn- restore-parent-state-change
  [page-id parent]
  {:type :mod-obj
   :page-id page-id
   :id (:id parent)
   :operations (cond-> [{:type :set-touched :touched (:touched parent)}]
                 (:remote-synced parent)
                 (conj {:type :set-remote-synced :remote-synced true}))})

(defn add-object
  ([changes obj]
   (add-object changes obj nil))

  ([changes obj {:keys [index ignore-touched] :or {index ::undefined ignore-touched false}}]
   (assert-page-id! changes)
   (assert-objects! changes)
   (let [obj (cond-> (cts/check-shape obj)
               (not= index ::undefined)
               (assoc ::index index))

         objects (lookup-objects changes)
         parent  (get objects (:parent-id obj))

         add-change
         {:type           :add-obj
          :id             (:id obj)
          :page-id        (::page-id (meta changes))
          :parent-id      (:parent-id obj)
          :frame-id       (:frame-id obj)
          :index          (::index obj)
          :ignore-touched ignore-touched
          :obj            (dissoc obj ::index)}

         del-change
         {:type :del-obj
          :id (:id obj)
          :page-id (::page-id (meta changes))
          :ignore-touched true}

         restore-touched-change
         (restore-parent-state-change (::page-id (meta changes)) parent)]

     (-> changes
         (update :redo-changes conj add-change)
         (cond->
          (and (ctk/in-component-copy? parent) (not ignore-touched))
           (update :undo-changes conj restore-touched-change))
         (update :undo-changes conj del-change)
         (apply-changes-local)))))

(defn add-objects
  ([changes objects]
   (add-objects changes objects nil))

  ([changes objects params]
   (reduce #(add-object %1 %2 params)
           changes
           objects)))

(defn change-parent
  ([changes parent-id shapes]
   (change-parent changes parent-id shapes nil {}))

  ([changes parent-id shapes index]
   (change-parent changes parent-id shapes index {}))

  ([changes parent-id shapes index options]
   (assert-page-id! changes)
   (assert-objects! changes)
   (let [objects (lookup-objects changes)
         parent  (get objects parent-id)

         set-parent-change
         (cond-> {:type :mov-objects
                  :parent-id parent-id
                  :page-id (::page-id (meta changes))
                  :shapes (->> shapes reverse (mapv :id))}

           (some? index)
           (assoc :index index)
           (:allow-altering-copies options)
           (assoc :allow-altering-copies true)
           (:ignore-touched options)
           (assoc :ignore-touched true))

         mk-undo-change
         (fn [undo-changes shape]
           ;; Use the shape as it is in the objects, as the sibling lookup
           ;; does: the given map may predate earlier moves in these changes
           (let [shape        (get objects (:id shape) shape)
                 prev-sibling (cfh/get-prev-sibling objects (:id shape))]
             (conj undo-changes
                   (cond-> {:type :mov-objects
                            :page-id (::page-id (meta changes))
                            :parent-id (:parent-id shape)
                            :shapes [(:id shape)]
                            :after-shape prev-sibling
                            :index 0} ; index is used in case there is no after-shape (moving bottom shapes)
                     (cfh/components-nesting-loop? objects (:id shape) (:parent-id shape))
                     (assoc :restore-component-nesting true)
                     (:allow-altering-copies options)
                     (assoc :allow-altering-copies true)))))

         restore-touched-change
         (restore-parent-state-change (::page-id (meta changes)) parent)]

     (-> changes
         (update :redo-changes conj set-parent-change)
         (cond->
          (ctk/in-component-copy? parent)
           (update :undo-changes conj restore-touched-change))
         (update :undo-changes #(reduce mk-undo-change % shapes))
         (apply-changes-local)))))

(defn changed-attrs
  "Returns the list of attributes that will change when `update-fn` is applied"
  [object objects update-fn {:keys [attrs with-objects?]}]
  (let [changed?
        (fn [old new attr]
          (let [old-val (get old attr)
                new-val (get new attr)]
            (not= old-val new-val)))

        new-obj
        (if with-objects?
          (update-fn object objects)
          (update-fn object))]

    (when-not (= object new-obj)
      (let [attrs (or attrs (d/concat-set (keys object) (keys new-obj)))]
        (filter (partial changed? object new-obj) attrs)))))

(defn- changed-keys
  "Keys of `new` whose value is not the same object as in `old`, and keys of
  `old` that `new` lacks: the attributes that may have changed."
  [old new]
  (let [changed (reduce-kv (fn [acc k v]
                             (if (identical? v (get old k ::none))
                               acc
                               (conj acc k)))
                           []
                           new)]
    (reduce-kv (fn [acc k _]
                 (if (contains? new k) acc (conj acc k)))
               changed
               old)))

(defn- token-patch
  [before after]
  (let [patch (patches/diff-tokens before after)]
    ;; Empty and absent maps can be restored after the last removal,
    ;; but changing only the representation is not an assignment.
    (when (or (:set patch) (:remove patch))
      (cond-> (assoc patch :type :patch-applied-tokens)
        (= :nil (:empty patch)) (assoc :empty :absent)))))

(def ^:private valid-token-operation?
  (sm/lazy-validator cfc/schema:operation))

(defn token-operations
  "Build the forward and inverse assignment operations and their override
  groups. Keep the whole-map operation for assignments outside the patch schema."
  [before after ignore-touched]
  (let [redo (token-patch before after)
        undo (token-patch after before)]
    (cond
      (and redo (valid-token-operation? redo) (valid-token-operation? undo))
      (let [groups (when (and (not ignore-touched) (ctk/in-component-copy? before))
                     (ctn/get-token-groups before (:applied-tokens after)))]
        [(assoc redo :ignore-touched ignore-touched)
         (cond-> (assoc undo :ignore-touched true)
           (seq groups) (assoc :restore-touched (into #{} (filter groups) (:touched before))))
         groups])

      (not= (:applied-tokens before) (:applied-tokens after))
      [{:type :set :attr :applied-tokens :val (:applied-tokens after) :ignore-touched ignore-touched}
       {:type :set :attr :applied-tokens :val (:applied-tokens before) :ignore-touched true}
       nil])))

(defn- derived-override?
  "An updater using set-shape-attr may already have applied the copy
  effects. Never serialize those effects as absolute attribute writes."
  [old new groups attr]
  (and (seq groups)
       (case attr
         :remote-synced (nil? (:remote-synced new))
         :touched (= (:touched new) (into groups (:touched old)))
         false)))

(defn- restore-shape-overrides
  [old groups rops uops]
  ;; A direct edit can unapply a token in the same operation. Its
  ;; inverse patch already restores that concrete attribute's group.
  (let [other? (fn [{:keys [attr ignore-touched]}]
                 (or (= attr :shape-ref)
                     (and (not ignore-touched)
                          (when-let [group (ctk/resolve-sync-group (:type old) attr)]
                            (not (contains? groups group))))))]
    (cond-> uops
      (or (nil? groups) (some other? rops) (some #(= :set-touched (:type %)) rops))
      (conj {:type :set-touched :touched (:touched old)})

      (:remote-synced old)
      (conj {:type :set-remote-synced :remote-synced true}))))

(defn update-shapes
  "Calculate the changes and undos to be done when a function is applied to a
  single object. `ignore-touched` is a boolean, or the set of attributes whose
  change on a copy is derived and touches nothing."
  ([changes ids update-fn]
   (update-shapes changes ids update-fn nil))

  ([changes ids update-fn {:keys [attrs ignore-geometry? ignore-touched with-objects? derived?]
                           :or {ignore-geometry? false ignore-touched false with-objects? false
                                derived? false}}]
   (assert-container-id! changes)
   (assert-objects! changes)
   (let [page-id      (::page-id (meta changes))
         component-id (::component-id (meta changes))
         objects      (lookup-objects changes)

         generate-operations
         (fn [attrs old new groups]
           (loop [rops  []
                  uops  '()
                  attrs (seq attrs)]
             (if-let [attr (first attrs)]
               (let [old-val (get old attr)
                     new-val (get new attr)
                     changed? (not= old-val new-val)]
                 (cond
                   (or (not changed?)
                       (= attr :applied-tokens)
                       (derived-override? old new groups attr))
                   (recur rops uops (rest attrs))

                   ;; The token values are set one by one, so concurrent
                   ;; changes of different attributes don't overwrite them
                   (= attr :token-values)
                   (recur (conj rops {:type :set-token-values
                                      :values (cttv/values-diff old-val new-val)})
                          (conj uops {:type :set-token-values
                                      :values (cttv/values-diff new-val old-val)})
                          (rest attrs))

                   ;; the touched groups are written whole, with the
                   ;; operation of their own
                   (= attr :touched)
                   (recur (conj rops {:type :set-touched :touched new-val})
                          uops
                          (rest attrs))

                   :else
                   (recur (conj rops (cond-> {:type :set :attr attr :val new-val
                                              :ignore-geometry ignore-geometry?
                                              :ignore-touched (if (set? ignore-touched)
                                                                (contains? ignore-touched attr)
                                                                ignore-touched)}
                                       derived? (assoc :derived true)))
                          (conj uops (cond-> {:type :set :attr attr :val old-val
                                              :ignore-touched true}
                                       derived? (assoc :derived true)))
                          (rest attrs))))
               [rops uops])))

         ;; Apply :set operations without touched flags to the objects directly
         direct? #?(:clj false
                    :cljs (and (true? ignore-touched)
                               (= (::applied-changes-count (meta changes))
                                  (count (:redo-changes changes)))))

         apply-operations
         (fn [shape operations]
           (cttv/update-after-operations
            shape
            (if (every? #(= :set (:type %)) operations)
              (cts/set-attrs shape (map (juxt :attr :val) operations))
              (reduce (fn [shape {:keys [type attr val values touched] :as op}]
                        (cond
                          (= type :patch-applied-tokens) (cfc/apply-token-intent shape op)
                          (= type :set-token-values) (cttv/set-values shape values)
                          (= type :set-touched)      (if (and (seq touched) (ctk/in-component-copy? shape))
                                                       (assoc shape :touched touched)
                                                       (dissoc shape :touched))
                          (nil? val) (dissoc shape attr)
                          :else (assoc shape attr val)))
                      shape
                      operations))
            operations))

         update-shape
         (fn [[changes local-objects] id]
           (let [old-obj (get objects id)
                 new-obj (if with-objects? (update-fn old-obj objects) (update-fn old-obj))]
             (if (= old-obj new-obj)
               [changes local-objects]
               (let [attrs       (or attrs (changed-keys old-obj new-obj))
                     ;; the touched groups the update sets go first, so the
                     ;; attributes it changes touch on top of them
                     attrs       (if (some #{:touched} attrs)
                                   (cons :touched (remove #{:touched} attrs))
                                   attrs)
                     [redo undo groups]
                     (when (some #{:applied-tokens} attrs)
                       (token-operations old-obj new-obj
                                         (if (set? ignore-touched)
                                           (contains? ignore-touched :applied-tokens)
                                           ignore-touched)))
                     [rops uops] (generate-operations attrs old-obj new-obj groups)
                     rops        (cond-> rops redo (conj redo))
                     overrides?  (and (ctk/in-component-copy? old-obj)
                                      (some (fn [{:keys [type attr ignore-touched]}]
                                              (case type
                                                :set-touched true
                                                :set (or (= attr :shape-ref) (not ignore-touched))
                                                :patch-applied-tokens (not ignore-touched)
                                                false))
                                            rops))

                     ;; Restore links before their copy-only state. Detach
                     ;; removes shape-ref, so set-touched must run last.
                     ;; A scoped token inverse must run after restoring the
                     ;; old remote flag so it can keep concurrent overrides.
                     uops        (cond-> (vec uops)
                                   overrides?
                                   (->> (restore-shape-overrides old-obj groups rops))
                                   undo (conj undo))

                     change      (cond-> {:type :mod-obj :id id}
                                   (some? page-id)
                                   (assoc :page-id page-id)

                                   (some? component-id)
                                   (assoc :component-id component-id))]

                 [(cond-> changes
                    (seq rops)
                    (update :redo-changes conj (assoc change :operations rops))

                    (seq uops)
                    (update :undo-changes conj (assoc change :operations (vec uops))))

                  (cond-> local-objects
                    ;; Applying the changes skips a missing shape too
                    (and direct? (some? old-obj) (seq rops))
                    (assoc id (apply-operations old-obj rops)))]))))

         [changes local-objects] (reduce update-shape [changes objects] ids)]

     (if direct?
       (vary-meta changes
                  #(-> %
                       (assoc-in [::file-data :pages-index uuid/zero :objects] local-objects)
                       (assoc ::applied-changes-count (count (:redo-changes changes)))))
       (apply-changes-local changes)))))

(defn- add-remove-objects-changes
  [changes page-id objects ids {:keys [ignore-touched allow-altering-copies]
                                :or {ignore-touched false
                                     allow-altering-copies false}}]
  (let [add-redo-change
        (fn [change-set id]
          (conj change-set
                (cond-> {:type :del-obj
                         :page-id page-id
                         :id id}
                  ignore-touched
                  (assoc :ignore-touched true))))

        add-undo-change-shape
        (fn [change-set id]
          (let [shape (get objects id)]
            (cond-> change-set
              (some? shape)
              (conj {:type :add-obj
                     :id id
                     :ignore-touched true
                     :page-id page-id
                     :parent-id (:parent-id shape)
                     :frame-id (:frame-id shape)
                     :index (cfh/get-position-on-parent objects id)
                     :obj (cond-> shape
                            (contains? shape :shapes)
                            (assoc :shapes []))}))))

        add-undo-change-parent
        (fn [change-set id]
          (let [shape (get objects id)
                prev-sibling (cfh/get-prev-sibling objects (:id shape))]
            (cond-> change-set
              (some? shape)
              (conj (cond-> {:type :mov-objects
                             :page-id page-id
                             :parent-id (:parent-id shape)
                             :shapes [id]
                             :after-shape prev-sibling
                             :index 0
                             :ignore-touched true}
                      allow-altering-copies
                      (assoc :allow-altering-copies true))))))]

    (-> changes
        (update :redo-changes #(reduce add-redo-change % ids))
        (update :undo-changes #(as-> % $
                                 (reduce (fn [undo parent-id]
                                           (let [parent (get objects parent-id)]
                                             (cond-> undo
                                               (and (not ignore-touched) (:shape-ref parent)
                                                    (:remote-synced parent))
                                               (conj (restore-parent-state-change page-id parent)))))
                                         $ (distinct (keep (fn [id] (:parent-id (get objects id))) ids)))
                                 ;; Moves undo in sibling order: each preceding
                                 ;; sibling must be in place before its follower.
                                 (reduce add-undo-change-parent $
                                         (reverse (sort-by (partial cfh/get-position-on-parent objects) (seq ids))))
                                 (reduce add-undo-change-shape $ ids))))))

(defn remove-objects
  ([changes ids] (remove-objects changes ids nil))
  ([changes ids options]
   (assert-page-id! changes)
   (assert-objects! changes)
   (-> changes
       (add-remove-objects-changes (::page-id (meta changes))
                                   (lookup-objects changes)
                                   ids
                                   options)
       (apply-changes-local))))

;; FIXME: PERFORMANCE
(defn- ids-with-parents
  "`ids` and all their parents, each one once. The walk up from an id stops
  at the first parent already found."
  [objects ids]
  (persistent!
   (reduce (fn [found id]
             (loop [found found id id]
               (if (or (nil? id) (contains? found id))
                 found
                 (let [parent-id (cfh/get-parent-id objects id)]
                   (recur (conj! found id)
                          (when (not= parent-id id) parent-id))))))
           (transient #{})
           ids)))

(defn- add-resize-parents-changes
  [changes page-id objects ids moved-bool-ids]
  (let [;; Deepest first, so each parent is resized after the parents inside it
        all-parents (->> (ids-with-parents objects ids)
                         (keep (fn [id]
                                 (let [shape (get objects id)]
                                   (when (contains? #{:group :bool} (:type shape))
                                     [(count (cfh/get-parent-ids objects id)) shape]))))
                         (sort-by first >)
                         (map second))

        generate-operation
        (fn [operations attr old new]
          (let [old-val (get old attr)
                new-val (get new attr)

                equal?  (cond
                          (and (number? old-val) (number? new-val))
                          (mth/close? old-val new-val)

                          (and (gmt/matrix? old-val) (gmt/matrix? new-val))
                          (gmt/close? old-val new-val)

                          (= attr :points)
                          (every? #(apply gpt/close? %) (d/zip old-val new-val))

                          (= attr :selrect)
                          (grc/close-rect? old-val new-val)

                          :else
                          (= old-val new-val))]
            (if equal?
              operations
              (-> operations
                  (update :rops conj {:type :set :attr attr :val new-val :ignore-touched true :derived true})
                  (update :uops conj {:type :set :attr attr :val old-val :ignore-touched true :derived true})))))

        resize-parent
        (fn [[changes objects] parent]
          (let [children (->> parent :shapes (map (d/getf objects)))
                resized-parent (cond
                                 (empty? children) ;; a parent with no children will be deleted,
                                 nil               ;; so it does not need resize

                                 ;; Its content already moved with its children
                                 (contains? moved-bool-ids (:id parent))
                                 nil

                                 (cfh/bool-shape? parent)
                                 (path/update-bool-shape parent objects)

                                 (cfh/group-shape? parent)
                                 ;; FIXME: this functions should be
                                 ;; normalized in the same way as
                                 ;; update-bool in order to make all
                                 ;; this code consistent
                                 (if (:masked-group parent)
                                   (gsh/update-mask-selrect parent children)
                                   (gsh/update-group-selrect parent children)))]
            (if resized-parent
              (let [{rops :rops uops :uops}
                    (reduce #(generate-operation %1 %2 parent resized-parent)
                            {:rops [] :uops []}
                            (keys parent))

                    change {:type :mod-obj
                            :page-id page-id
                            :id (:id parent)}]

                (if (seq rops)
                  [(-> changes
                       (update :redo-changes conj (assoc change :operations rops))
                       (update :undo-changes conj (assoc change :operations uops)))
                   (assoc objects (:id parent) resized-parent)]
                  [changes objects]))
              [changes objects])))]

    (first (reduce resize-parent [changes objects] all-parents))))

(defn resize-parents
  "Resize the groups and booleans that hold `ids` to their children. The
  booleans in `moved-bool-ids` moved together with all their children, so
  their content is kept as it is."
  ([changes ids]
   (resize-parents changes ids nil))
  ([changes ids moved-bool-ids]
   (assert-page-id! changes)
   (assert-objects! changes)
   (-> changes
       (add-resize-parents-changes (::page-id (meta changes))
                                   (lookup-objects changes)
                                   ids
                                   (or moved-bool-ids #{}))
       (apply-changes-local))))

;; Library changes

(defn add-color
  [changes color]
  (-> changes
      (update :redo-changes conj {:type :add-color :color color})
      (update :undo-changes conj {:type :del-color :id (:id color)})
      (apply-changes-local)))

(defn update-color
  [changes color]
  (assert-library! changes)
  (let [library-data (::library-data (meta changes))
        prev-color (get-in library-data [:colors (:id color)])]
    (-> changes
        (update :redo-changes conj {:type :mod-color :color color})
        (update :undo-changes conj {:type :mod-color :color prev-color})
        (apply-changes-local))))

(defn delete-color
  [changes color-id]
  (assert-library! changes)
  (let [library-data (::library-data (meta changes))
        prev-color (get-in library-data [:colors color-id])]
    (-> changes
        (update :redo-changes conj {:type :del-color :id color-id})
        (update :undo-changes conj {:type :add-color :color prev-color})
        (apply-changes-local))))

(defn add-typography
  [changes typography]
  (-> changes
      (update :redo-changes conj {:type :add-typography :typography typography})
      (update :undo-changes conj {:type :del-typography :id (:id typography)})
      (apply-changes-local)))

(defn update-typography
  [changes typography]
  (assert-library! changes)
  (let [library-data (::library-data (meta changes))
        prev-typography (get-in library-data [:typographies (:id typography)])]
    (-> changes
        (update :redo-changes conj {:type :mod-typography :typography typography})
        (update :undo-changes conj {:type :mod-typography :typography prev-typography})
        (apply-changes-local))))

(defn delete-typography
  [changes typography-id]
  (assert-library! changes)
  (let [library-data (::library-data (meta changes))
        prev-typography (get-in library-data [:typographies typography-id])]
    (-> changes
        (update :redo-changes conj {:type :del-typography :id typography-id})
        (update :undo-changes conj {:type :add-typography :typography prev-typography})
        (apply-changes-local))))

(defn add-component
  ([changes id path name updated-shapes main-instance-id main-instance-page]
   (add-component changes id path name updated-shapes main-instance-id main-instance-page nil nil nil))
  ([changes id path name updated-shapes main-instance-id main-instance-page annotation]
   (add-component changes id path name updated-shapes main-instance-id main-instance-page annotation nil nil))
  ([changes id path name updated-shapes main-instance-id main-instance-page annotation variant-id variant-properties & {:keys [apply-changes-local-library?]}]
   (assert-page-id! changes)
   (assert-objects! changes)
   (let [page-id (::page-id (meta changes))
         objects (lookup-objects changes)
         lookupf (d/getf objects)

         mk-change (fn [shape]
                     {:type :mod-obj
                      :page-id page-id
                      :id (:id shape)
                      :operations [{:type :set
                                    :attr :component-id
                                    :val (:component-id shape)}
                                   {:type :set
                                    :attr :component-file
                                    :val (:component-file shape)}
                                   {:type :set
                                    :attr :component-root
                                    :val (:component-root shape)}
                                   {:type :set
                                    :attr :main-instance
                                    :val (:main-instance shape)}
                                   {:type :set
                                    :attr :shape-ref
                                    :val (:shape-ref shape)}
                                   {:type :set-touched
                                    :touched (:touched shape)}]})]
     (-> changes
         (update :redo-changes
                 (fn [redo-changes]
                   (-> redo-changes
                       (conj (cond-> {:type :add-component
                                      :id id
                                      :path path
                                      :name name
                                      :main-instance-id main-instance-id
                                      :main-instance-page main-instance-page
                                      :annotation annotation}
                               (some? variant-id)
                               (assoc :variant-id variant-id)
                               (seq variant-properties)
                               (assoc :variant-properties variant-properties)))
                       (into (map mk-change) updated-shapes))))
         (update :undo-changes
                 (fn [undo-changes]
                   (-> undo-changes
                       (into (comp (map :id)
                                   (map lookupf)
                                   (map mk-change))
                             updated-shapes)
                       ;; marked deleted, keeping its main's shapes, so a
                       ;; copy another file made of it still finds it; it runs
                       ;; first, while they are still a component
                       (conj {:type :del-component
                              :id id}))))

         (apply-changes-local {:apply-to-library? apply-changes-local-library?})))))

(defn- optional-fields-change
  "The `:annotation`, `:variant-id`, `:variant-properties` and `:removed-attrs`
   entries of a `:mod-component` change that takes `from` to `to`. A field is
   present when `to` has a value for it. `:removed-attrs` names the fields that
   only `from` has, and is empty when nothing is removed."
  [from to]
  (let [field (fn [component k]
                (cond-> (get component k)
                  (= k :variant-properties) not-empty))]
    (reduce (fn [result k]
              (let [value (field to k)]
                (cond
                  (some? value)          (assoc result k value)
                  (some? (field from k)) (update result :removed-attrs conj k)
                  :else                  result)))
            {:removed-attrs []}
            ctkl/removable-attrs)))

(defn update-component
  "Update a component record.

   By default the change carries only component metadata. Shapes stored inside
   the component (deleted components keep them in `:objects`) travel as
   `:mod-obj` changes scoped with `:component-id`, which is what the component
   sync emits. Pass `:objects? true` to put the whole `:objects` map in the
   change: it replaces the stored shapes, or drops them when the map is nil.
   Redo carries a date only when the update supplies a different, non-nil
   :modified-at. Undo never restores the previous date."
  [changes id update-fn & {:keys [apply-changes-local-library? objects?]}]
  (assert-library! changes)
  (let [library-data   (::library-data (meta changes))
        prev-component (get-in library-data [:components id])
        new-component  (update-fn prev-component)
        modified-at    (:modified-at new-component)]
    (if prev-component
      (-> changes
          (update :redo-changes conj (cond-> {:type :mod-component
                                              :id id
                                              :name (:name new-component)
                                              :path (:path new-component)
                                              :main-instance-id (:main-instance-id new-component)
                                              :main-instance-page (:main-instance-page new-component)}

                                       (and (some? modified-at) (not= (:modified-at prev-component) modified-at))
                                       (assoc :modified-at modified-at)

                                       objects? (assoc :objects (:objects new-component))

                                       :always
                                       (into (optional-fields-change prev-component new-component))))
          (update :undo-changes conj (cond-> {:type :mod-component
                                              :id id
                                              :name (:name prev-component)
                                              :path (:path prev-component)
                                              :main-instance-id (:main-instance-id prev-component)
                                              :main-instance-page (:main-instance-page prev-component)}

                                       objects? (assoc :objects (:objects prev-component))

                                       :always
                                       (into (optional-fields-change new-component prev-component))))
          (cond-> apply-changes-local-library?
            (apply-changes-local {:apply-to-library? true})))
      changes)))

(defn touch-component
  "Set the `:modified-at` of a component. `:only-modified-at` makes the change
   apply nothing else, so a stale copy of the component cannot overwrite data
   that another session changed. The change still carries the annotation and
   variant data of the component, because a client or server that does not know
   `:only-modified-at` removes the ones that are absent.
   It emits nothing when the library data has no such component."
  [changes id modified-at]
  (assert-library! changes)
  (let [library-data (::library-data (meta changes))]
    (if-let [component (get-in library-data [:components id])]
      (update changes :redo-changes conj
              (into {:type :mod-component
                     :id id
                     :modified-at modified-at
                     :only-modified-at true}
                    (optional-fields-change component component)))
      changes)))

(defn delete-component
  [changes id page-id]
  (assert-library! changes)
  (-> changes
      (update :redo-changes conj {:type :del-component
                                  :id id})
      (update :undo-changes conj {:type :restore-component
                                  :id id
                                  :page-id page-id})))

(defn restore-component
  [changes id page-id delta]
  (assert-library! changes)
  (-> changes
      (update :redo-changes conj {:type :restore-component
                                  :id id
                                  :page-id page-id})
      (update :undo-changes conj {:type :del-component
                                  :id id
                                  :delta delta})))

;; Design Tokens changes

(defn set-tokens-lib
  [changes tokens-lib]
  (assert-library! changes)
  (let [library-data (::library-data (meta changes))
        prev-tokens-lib (cfo/get-tokens-lib library-data)]
    (-> changes
        (update :redo-changes conj {:type :set-tokens-lib :tokens-lib tokens-lib})
        (update :undo-changes conj {:type :set-tokens-lib :tokens-lib prev-tokens-lib})
        (apply-changes-local))))

(defn set-token [changes set-id token-id token]
  (assert-library! changes)
  (let [library-data (::library-data (meta changes))
        prev-token (some-> (cfo/get-tokens-lib library-data)
                           (ctob/get-token set-id token-id))]
    (-> changes
        (update :redo-changes conj {:type :set-token
                                    :set-id set-id
                                    :token-id token-id
                                    :attrs (datafy token)})
        (update :undo-changes conj {:type :set-token
                                    :set-id set-id
                                    :token-id token-id
                                    :attrs (datafy prev-token)})
        (apply-changes-local))))

(defn set-token-set
  [changes id token-set]
  (assert-library! changes)
  (let [library-data   (::library-data (meta changes))
        prev-token-set (some-> (cfo/get-tokens-lib library-data)
                               (ctob/get-set id))]
    (-> changes
        (update :redo-changes conj {:type :set-token-set
                                    :id id
                                    :attrs (datafy token-set)})
        (update :undo-changes conj {:type :set-token-set
                                    :id id
                                    :attrs (datafy prev-token-set)})
        (apply-changes-local))))

(defn rename-token-set
  [changes id new-name]
  (assert-library! changes)
  (let [library-data   (::library-data (meta changes))
        prev-token-set (some-> (cfo/get-tokens-lib library-data)
                               (ctob/get-set id))]
    (-> changes
        (update :redo-changes conj {:type :set-token-set
                                    :id id
                                    :attrs (datafy (ctob/rename prev-token-set new-name))})
        (update :undo-changes conj {:type :set-token-set
                                    :id id
                                    :attrs (datafy prev-token-set)})
        (apply-changes-local))))

(defn set-token-theme [changes id theme]
  (assert-library! changes)
  (let [library-data (::library-data (meta changes))
        prev-theme (some-> (cfo/get-tokens-lib library-data)
                           (ctob/get-theme id))]
    (-> changes
        (update :redo-changes conj {:type :set-token-theme
                                    :id id
                                    :attrs (datafy theme)})
        (update :undo-changes conj {:type :set-token-theme
                                    :id id
                                    :attrs (datafy prev-theme)})
        (apply-changes-local))))

(defn set-tokens-status
  ([changes tokens-status]
   (assert-library! changes)
   (assert (or (ctos/tokens-status? tokens-status)
               (nil? tokens-status)))
   (let [theme-ids (if tokens-status (ctos/get-active-theme-ids tokens-status) #{})
         set-ids (if tokens-status (ctos/get-active-set-ids tokens-status) #{})
         library-data (::library-data (meta changes))
         prev-tokens-status (cfo/get-tokens-status library-data)
         prev-theme-ids (if prev-tokens-status (ctos/get-active-theme-ids prev-tokens-status) #{})
         prev-set-ids (if prev-tokens-status (ctos/get-active-set-ids prev-tokens-status) #{})]
     (-> changes
         (update :redo-changes conj {:type :set-tokens-status :theme-ids theme-ids :set-ids set-ids})
         (update :undo-changes conj {:type :set-tokens-status :theme-ids prev-theme-ids :set-ids prev-set-ids})
         (apply-changes-local)))))

(defn set-own-tokens-status
  "Keep aside the tokens status of the file's own tokens-lib, or remove it
   when `tokens-status` is nil."
  [changes tokens-status]
  (assert-library! changes)
  (assert (or (ctos/tokens-status? tokens-status)
              (nil? tokens-status)))
  (let [library-data       (::library-data (meta changes))
        prev-tokens-status (cfo/get-own-tokens-status library-data)
        ->change           (fn [tokens-status]
                             {:type :set-own-tokens-status
                              :theme-ids (some-> tokens-status ctos/get-active-theme-ids)
                              :set-ids (some-> tokens-status ctos/get-active-set-ids)})]
    (-> changes
        (update :redo-changes conj (->change tokens-status))
        (update :undo-changes conj (->change prev-tokens-status))
        (apply-changes-local))))

(defn rename-token-set-group
  [changes set-group-path set-group-fname]
  (let [undo-path (ctob/replace-last-path-name set-group-path set-group-fname)
        undo-fname (last set-group-path)]
    (-> changes
        (update :redo-changes conj {:type :rename-token-set-group :set-group-path set-group-path :set-group-fname set-group-fname})
        (update :undo-changes conj {:type :rename-token-set-group :set-group-path undo-path :set-group-fname undo-fname})
        (apply-changes-local))))

(defn move-token-set
  [changes {:keys [from-path to-path before-path before-group? prev-before-path prev-before-group?] :as opts}]
  (-> changes
      (update :redo-changes conj {:type :move-token-set
                                  :from-path from-path
                                  :to-path to-path
                                  :before-path before-path
                                  :before-group before-group?})
      (update :undo-changes conj {:type :move-token-set
                                  :from-path to-path
                                  :to-path from-path
                                  :before-path prev-before-path
                                  :before-group prev-before-group?})
      (apply-changes-local)))

(defn move-token-set-group
  [changes {:keys [from-path to-path before-path before-group? prev-before-path prev-before-group?]}]
  (-> changes
      (update :redo-changes conj {:type :move-token-set-group
                                  :from-path from-path
                                  :to-path to-path
                                  :before-path before-path
                                  :before-group before-group?})
      (update :undo-changes conj {:type :move-token-set-group
                                  :from-path to-path
                                  :to-path from-path
                                  :before-path prev-before-path
                                  :before-group prev-before-group?})
      (apply-changes-local)))

(defn set-base-font-size
  [changes new-base-font-size]
  (assert-file-data! changes)
  (let [file-data  (::file-data (meta changes))
        previous-font-size (ctf/get-base-font-size file-data)]
    (-> changes
        (update :redo-changes conj {:type :set-base-font-size
                                    :base-font-size new-base-font-size})

        (update :undo-changes conj {:type :set-base-font-size
                                    :base-font-size previous-font-size})
        (apply-changes-local))))

(defn set-tokens-source
  [changes library-id]
  (assert-library! changes)
  (let [library-data (::library-data (meta changes))
        file-id      (:id library-data)
        prev-val     (cfo/get-tokens-source library-data)]
    (-> changes
        (update :redo-changes conj {:type :set-tokens-source
                                    :file-id file-id
                                    :library-id library-id})
        (update :undo-changes conj {:type :set-tokens-source
                                    :file-id file-id
                                    :library-id prev-val})
        (apply-changes-local))))

;; Misc changes

(defn reorder-children
  [changes id children]
  (assert-page-id! changes)
  (assert-objects! changes)

  (let [page-id (::page-id (meta changes))
        objects (lookup-objects changes)
        shape (get objects id)
        old-children (:shapes shape)

        redo-change
        {:type :reorder-children
         :parent-id (:id shape)
         :page-id page-id
         :shapes children}

        undo-change
        {:type :reorder-children
         :parent-id (:id shape)
         :page-id page-id
         :shapes old-children}]

    (-> changes
        (update :redo-changes conj redo-change)
        (update :undo-changes conj undo-change)
        (apply-changes-local))))

(defn reorder-grid-children
  [changes ids]
  (assert-page-id! changes)
  (assert-objects! changes)

  (let [page-id (::page-id (meta changes))
        objects (lookup-objects changes)

        reorder-grid
        (fn [changes grid]
          (let [old-shapes (:shapes grid)
                grid       (ctl/reorder-grid-children grid)
                new-shapes (->> (:shapes grid)
                                (filterv #(contains? objects %)))

                ;; a copy with its own cells orders its children itself
                copy?       (ctk/in-component-copy? grid)

                redo-change
                (cond-> {:type :reorder-children
                         :parent-id (:id grid)
                         :page-id page-id
                         :shapes new-shapes}
                  copy? (assoc :allow-altering-copies true))

                undo-change
                (cond-> {:type :reorder-children
                         :parent-id (:id grid)
                         :page-id page-id
                         :shapes old-shapes}
                  copy? (assoc :allow-altering-copies true))]
            (-> changes
                (update :redo-changes conj redo-change)
                (update :undo-changes conj undo-change)
                (apply-changes-local))))

        changes
        (->> ids
             (map (d/getf objects))
             (filter ctl/grid-layout?)
             ;; Component sync orders a copy that takes its main's cells; a
             ;; copy with its own cells follows their flow.
             (remove #(and (ctk/in-component-copy? %)
                           (not (ctk/touched-group? % :layout-grid-cells))))
             (reduce reorder-grid changes))]

    changes))

(defn get-library-data
  [changes]
  (assert-library! changes)
  (::library-data (meta changes)))

(defn get-objects
  [changes]
  (assert-objects! changes)
  (dm/get-in (::file-data (meta changes)) [:pages-index uuid/zero :objects]))

(defn get-page
  [changes]
  (assert-page! changes)
  (::page (meta changes)))

(defn get-page-id
  [changes]
  (assert-page-id! changes)
  (::page-id (meta changes)))

;; The getters above assert that their context has been given. Use these
;; predicates when a caller has a fallback for a missing context.

(defn has-library-data?
  [changes]
  (contains? (meta changes) ::library-data))

(defn has-objects?
  [changes]
  (contains? (meta changes) ::file-data))

(defn has-page?
  [changes]
  (contains? (meta changes) ::page))

(defn has-page-id?
  [changes]
  (contains? (meta changes) ::page-id))

(defn set-text-content
  [changes id content prev-content]
  (assert-page-id! changes)
  (let [page-id (::page-id (meta changes))

        redo-change
        {:type :mod-obj
         :page-id page-id
         :id id
         :operations [{:type :set :attr :content :val content}]}

        undo-change
        {:type :mod-obj
         :page-id page-id
         :id id
         :operations [{:type :set :attr :content :val prev-content}]}]

    (-> changes
        (update :redo-changes conj redo-change)
        (update :undo-changes conj undo-change))))

;; Validate Shapes

(defn validate-shapes
  [changes page-id shape-ids context]
  (update changes :redo-changes conj {:type :validate-shapes
                                      :page-id page-id
                                      :shape-ids (vec shape-ids)
                                      :context context}))
