;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-extended
  "Strict, single-writer experiment on mixed pages. Separate from the v3 screen."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.helpers :as cfh]
   [app.common.files.validate :as val]
   [app.common.types.component :as ctk]
   [app.common.types.container :as ctn]
   [app.common.types.objects-map :as omap]
   [app.common.uuid :as uuid]
   [app.features.fdata :as fdata]
   [app.rpc.commands.files-update :as save]
   [app.util.pointer-map :as pmap]
   [clojure.core.protocols :as cp]
   [save-validation-d :as d]
   [save-validation-delta :as delta]
   [save-validation-experiment :as exp]
   [save-validation-incremental :as incv]))

(defn- certified-tree?
  "After both ordinary checks. Rule out aliases and disconnected cycles.
  A live component must not use an ordinary subtree as its lookup root."
  [{:keys [data]} page-id]
  (let [objects (get-in data [:pages-index page-id :objects])]
    (when (omap/objects-map? objects)
      (let [cache (:cache (cp/datafy objects))]
        (and (every? #(= % (:id (get cache %))) (keys (:data (cp/datafy objects))))
             ;; With matching keys, strict validation already proved unique
             ;; children and reciprocal links on the root traversal.
             (= (count objects) (count (cfh/get-children-ids-with-self cache uuid/zero)))
             (every? (fn [{:keys [deleted main-instance-page main-instance-id]}]
                       (or deleted (not= page-id main-instance-page)
                           (true? (:main-instance (get cache main-instance-id)))))
                     (vals (:components data))))))))

(defn- get-stamp
  [cfg file page-id]
  (when-let [stamp (d/get-evidence cfg file page-id false)]
    (assoc stamp :rules :incremental-v10)))

(defn- get-base-stamp
  [cfg file page-id]
  (when-let [digest (::input-digest cfg)]
    (let [stamp (get-stamp cfg file page-id)]
      (when (= digest (:main stamp))
        stamp))))

(defn- get-pointers
  [file]
  (let [{:keys [root pages]} (fdata/original-pointers (:data file))]
    (concat (vals root) (vals pages))))

(defn- get-initial-stamp
  "Start the observation window before the first fragment load."
  [cfg file page-id]
  (when-not (some pmap/loaded? (get-pointers file))
    (get-base-stamp cfg file page-id)))

(defn- consistent-dependencies?
  "Only newly written pointers may introduce new row versions. Do not
  certify an intervening write under an existing fragment ID."
  [initial final file]
  (let [prior (:dependencies initial)]
    (every? (fn [pointer]
              (let [id (pmap/get-id pointer)]
                (and (contains? (:dependencies final) id)
                     (if (pmap/modified? pointer)
                       (not (contains? prior id))
                       (= (get prior id) (get-in final [:dependencies id]))))))
            (get-pointers file))))

(def ^:private group-geometry
  #{:x :y :width :height :selrect :points :rotation :transform :transform-inverse
    :flip-x :flip-y :svg-viewbox})

(def ^:private setters
  (into group-geometry #{:fills :strokes :shadow :opacity :blend-mode :hidden :blocked :name
                         :content :position-data}))

(defn- supported-setter?
  [{:keys [type attr] :as op}]
  (and (= :set type) (setters attr) (contains? op :val)
       (every? #{:type :attr :val :ignore-touched :ignore-geometry} (keys op))
       (every? boolean? (vals (select-keys op [:ignore-touched :ignore-geometry])))))

(defn- setters-only?
  [changes]
  (every? (fn [{:keys [id type operations] :as change}]
            (and (= :mod-obj type) (uuid? id) (not= id uuid/zero)
                 (= #{:type :page-id :id :operations} (set (keys change)))
                 (<= 1 (count operations) 32)
                 (every? supported-setter? operations)))
          changes))

(defn- leaf?
  [shape]
  (and (#{:rect :text} (:type shape)) (empty? (:shapes shape))
       (not-any? #(some? (get shape %))
                 [:component-id :component-file :main-instance :component-root
                  :variant-id :variant-name :is-variant-container])
       (not-any? ctk/swap-slot? (:touched shape))
       (empty? (cfh/collect-shape-media-refs shape))))

(defn- copy-frame?
  [shape]
  (and (= :frame (:type shape)) (:shape-ref shape)
       (not-any? #(some? (get shape %))
                 [:main-instance :component-root :variant-id :variant-name :is-variant-container])
       (empty? (cfh/collect-shape-media-refs shape))))

(defn- valid-local?
  "Use the actual predicates. Never return speculative findings to repair."
  [file page shape]
  (let [errors (volatile! [])]
    (with-bindings {#'val/*errors* errors}
      (#'val/check-geometry shape file page)
      (when (:shape-ref shape)
        (#'val/check-valid-touched shape file page)))
    (empty? @errors)))

(defn- plain-path?
  [objects parent]
  (and (#'incv/ordinary-path? objects parent)
       (#'save/ordinary-shape? objects parent)
       (not-any? #(or (:variant-id %) (:variant-name %) (:is-variant-container %))
                 (cfh/get-parents-with-self objects parent))))

(defn- supported-target?
  "Parent geometry does not change traversal, the effective frame or copy
  context. Do not infer this from ignore-touched: check the actual keys too."
  [objects prior shape ops]
  (if (= :group (:type shape))
    (and (= :group (:type prior))
         (every? #(and (true? (:ignore-touched %)) (group-geometry (:attr %))) ops)
         (plain-path? objects (:id shape)))
    (and (leaf? prior) (leaf? shape)
         (not-any? #(= :svg-viewbox (:attr %)) ops)
         (or (= :text (:type shape)) (not-any? #(#{:content :position-data} (:attr %)) ops)))))

(defn- matches-setter?
  [shape [attr value]]
  ;; Removing a nullable base field of the Shape record leaves it present
  ;; with a nil value. Extension keys must actually disappear.
  (if (and (nil? value) (not (#{:flip-x :flip-y :rotation} attr)))
    (not (contains? shape attr))
    (= value (get shape attr))))

(defn- registration?
  [{:keys [type shapes] :as change}]
  (and (= :reg-objects type)
       (= #{:type :page-id :shapes} (set (keys change)))
       (vector? shapes) (<= 1 (count shapes) 1024)
       (= (count shapes) (count (set shapes)))))

(defn- get-registered-groups
  "The sync builder registers the union of the edited copies' ancestors.
  Use the certified old tree, never parent links taken from the result."
  [old changes {:keys [shapes]}]
  (when (every? (fn [{:keys [id operations]}]
                  (let [shape (get old id)]
                    (and (:shape-ref shape) (or (leaf? shape) (copy-frame? shape))
                         (every? #(true? (:ignore-touched %)) operations)
                         (#'incv/ordinary-path? old (:parent-id shape)))))
                changes)
    (let [parents (into #{} (mapcat #(cfh/get-parent-ids old (:id %))) changes)]
      (when (= parents (set shapes))
        (into #{} (filter #(= :group (:type (get old %)))) parents)))))

(defn- supported-effect?
  [shape values attrs]
  ;; A nested head can own a swap slot and a subtree. Its touched
  ;; groups, links and child order must not change.
  (let [override (and (:shape-ref shape) (not= :frame (:type shape)))]
    (every? (fn [k]
              (or (contains? values k)
                  (case k
                    :token-values (= {} (:token-values shape))
                    :remote-synced (and override (not (contains? shape k)))
                    :touched override
                    false)))
            attrs)))

(defn- setters-effect?
  [file page old changes groups main {:keys [added removed modified unchanged candidates]}]
  (let [by-id  (group-by :id changes)
        ids    (into groups (keys by-id))]
    (and (empty? added) (empty? removed)
         (= candidates (count ids))
         (= ids (into (set (keys modified)) unchanged))
         (every? modified (keys by-id))
         (every? (fn [id]
                   (and (every? group-geometry (get modified id))
                        (valid-local? file page (get (:objects page) id))))
                 groups)
         (every?
          (fn [[id edits]]
            (let [shape  (get (:objects page) id)
                  attrs  (get modified id)
                  ops    (mapcat :operations edits)
                  values (into {} (map (juxt :attr :val)) ops)]
              (and (if (= :frame (:type shape))
                     (and main (copy-frame? shape) (= #{:shadow} (set (keys values))) (attrs :shadow))
                     (supported-target? (:objects page) (get old id) shape ops))
                   (every? (partial matches-setter? shape) values)
                   (supported-effect? shape values attrs)
                   (valid-local? file page shape))))
          by-id))))

(defn- tree-effect?
  "Exactly one leaf insertion, removal or transfer. Neither path can
  enter a component, so no main subtree or copy child list changes."
  [file page old {:keys [type id shapes parent-id index frame-id] :as change}
   {:keys [modified removed added candidates]}]
  (let [objects (:objects page)
        add     (= :add-obj type)
        del     (= :del-obj type)
        move    (= :mov-objects type)
        id      (if move (first shapes) id)
        prior   (get old id)
        shape   (get objects id)
        source  (:parent-id prior)
        from    (:shapes (get old source))
        to      (:shapes (get old parent-id))
        frame   (if (cfh/frame-shape? (get objects parent-id))
                  parent-id
                  (:frame-id (get objects parent-id)))]
    (and (case type
           :add-obj (and (every? #{:type :page-id :id :obj :parent-id :frame-id :index} (keys change))
                         (= frame frame-id) (= id (:id (:obj change))))
           :del-obj (= #{:type :page-id :id} (set (keys change)))
           :mov-objects (and (every? #{:type :page-id :shapes :parent-id :index} (keys change))
                             (= [id] shapes) (not= source parent-id))
           false)
         (uuid? id) (not= uuid/zero id) (or (nil? index) (nat-int? index))
         (= candidates (if move 3 2))
         (= added (if add #{id} #{})) (= removed (if del #{id} #{}))
         (= modified (cond-> {}
                       (not add) (assoc source #{:shapes})
                       (not del) (assoc parent-id #{:shapes})
                       move (assoc id (cond-> #{:parent-id}
                                        (not= frame (:frame-id prior)) (conj :frame-id)))))
         (or add
             (and (leaf? prior) (nil? (:shape-ref prior))
                  (plain-path? objects source)
                  (#'incv/insertion? (:shapes (get objects source)) from id nil)))
         (or del
             (and (leaf? shape) (nil? (:shape-ref shape))
                  (= parent-id (:parent-id shape)) (= frame (:frame-id shape))
                  (plain-path? objects parent-id)
                  (#'incv/insertion? to (:shapes (get objects parent-id)) id (or index (count to)))
                  (valid-local? file page shape))))))

(defn- same-page?
  [page-id changes]
  (and (uuid? page-id) (every? #(= page-id (:page-id %)) changes)))

(defn- main-sync?
  [[edit & copies]]
  (let [[op] (:operations edit)]
    (and (= 1 (count (:operations edit)))
         (not (:ignore-touched op)) (= :opacity (:attr op))
         (some #(= :opacity (:attr (first (:operations %)))) copies)
         (every? (fn [{:keys [operations]}]
                   (let [[setter] operations]
                     (and (= 1 (count operations))
                          (true? (:ignore-touched setter))
                          (case (:attr setter)
                            :opacity (= (:val op) (:val setter))
                            :shadow true
                            false))))
                 copies))))

(defn- main-touch?
  [before after old page-id [edit & copies]]
  (let [leaf (get old (:id edit))]
    (and (leaf? leaf) (nil? (:shape-ref leaf))
         (#'incv/ordinary-path? old (:parent-id leaf))
         (let [main (ctn/get-component-shape old leaf {:allow-main? true})]
           (and (:main-instance main) (= (:id before) (:component-file main))
                (every? (fn [{:keys [id operations]}]
                          (let [copy (get old id)
                                [op] operations]
                            (if (= :shadow (:attr op))
                              (let [source (get old (:shape-ref copy))]
                                (and (copy-frame? copy) (= :frame (:type source))
                                     (= (:val op) (:shadow source))
                                     (ctk/instance-of? (ctn/get-component-shape old copy)
                                                       (:id before) (:component-id main))))
                              (= (:id leaf) (:shape-ref copy)))))
                        copies)
                (delta/component-touch? before after page-id (:id main) (:component-id main)))))))

(defn- decide
  [proof initial cfg before after libs changes]
  (fdata/with-untracked
    (let [page-id (:page-id (first changes))
          reg     (when (registration? (peek changes)) (peek changes))
          updates (if reg (pop changes) changes)
          edits   (and (seq updates) (setters-only? updates))
          ;; An unlink can commit between library resolution and get-stamp.
          ;; Check the validator's actual input without loading its libraries.
          scope   (and (= 1 (count libs)) (identical? before (get libs (:id before)))
                       (same-page? page-id changes)
                       (or edits (and (= 1 (count changes))
                                      (#{:add-obj :del-obj :mov-objects} (:type (first changes)))))
                       (not-any? #(contains? % :component-id) changes)
                       (empty? (:media-refs @cpc/*state*)))
          stamp   (when (and scope initial) (get-base-stamp cfg before page-id))]
      (cond
        (or (nil? stamp) (not= initial stamp)) :ineligible
        (nil? proof) :new
        (not= stamp (dissoc proof :tree)) :stale
        (not (true? (:tree proof))) :ineligible
        :else
        (let [page   (get-in after [:data :pages-index page-id])
              old    (get-in before [:data :pages-index page-id :objects])
              main   (and reg (main-sync? updates))
              ;; Compare before reading ancestors into the old ObjectsMap
              ;; cache. Check the excluded component branch separately below.
              data   (cond-> (:data after) main (assoc :components (get-in before [:data :components])))
              result (delta/detect (:data before) data page-id)
              ids    (into (:added result) (keys (:modified result)))
              groups (if reg (get-registered-groups old (if main (next updates) updates) reg) #{})]
          (cond
            (not (and (= :delta (:mode result))
                      (some? groups)
                      (or (not main) (main-touch? (:data before) (:data after) old page-id updates))
                      (= (inc (:revn before)) (:revn after))
                      (= (dissoc before :data :revn) (dissoc after :data :revn)))) :effect
            (not (#'incv/valid-local-schema? (:objects page) ids)) :schema
            (if edits
              (setters-effect? after page old updates groups main result)
              (tree-effect? after page old (first changes) result)) :both
            :else :effect))))))

(defn guarded-hooks
  "Separate admission from optional preloading. Selector failures are
  experiment failures, never evidence of a bad client commit."
  [bindings issued path admit defer? decide renew & [publication confirm]]
  (let [process (get bindings #'save/update-file-data! @#'save/update-file-data!)
        preload (get bindings #'save/decode-objects @#'save/decode-objects)
        pending (volatile! nil)
        failure (volatile! nil)
        guard   (fn [run]
                  (try
                    (run)
                    (catch Throwable cause
                      (vreset! failure cause)
                      (throw cause))))
        resume  (fn []
                  (when-let [args @pending]
                    (vreset! pending nil)
                    (apply preload args)))
        select  (fn [cfg before after libs changes]
                  (let [reason (guard #(decide cfg before after libs changes))
                        ;; Library reads belong to validation. Their failures
                        ;; must follow the RPC's ordinary exception handling.
                        reason (if (and (= :both reason) confirm (not (confirm libs)))
                                 :external
                                 reason)]
                    (if (= :both reason) (vreset! pending nil) (guard resume))
                    reason))
        hooks   (d/attempt-hooks bindings issued path 1024 select (constantly nil) renew admit publication)
        recover (get hooks #'save/repair-or-reject)]
    (assoc hooks
           ;; Bind the proof to the actual bytes before decoding. Renewal
           ;; compares against the new persisted state, not this old digest.
           #'save/update-file-data!
           (fn [cfg {:keys [backend data] :as file} & args]
             (let [digest (when (and (= "db" backend) (bytes? data))
                            (#'exp/digest data))]
               (apply process (assoc cfg ::input-digest digest) file args)))
           ;; Defer only the cache warmer on a proven base. Restore it before
           ;; ordinary validation or bisection, even if application itself fails.
           #'save/decode-objects
           (fn [file changes]
             (if (and (nil? @path) (defer?))
               (vreset! pending [file changes])
               (preload file changes)))
           #'save/repair-or-reject
           (fn [& args]
             (when-let [cause @failure] (throw cause))
             (resume)
             (apply recover args)))))

(defn hooks
  [bindings proof issued path]
  (let [initial (volatile! nil)
        admit   (fn [cfg file changes commits]
                  (let [page-id (:page-id (first changes))]
                    (vreset! initial (when (same-page? page-id changes)
                                       (get-initial-stamp cfg file page-id)))
                    (or (= 1 (count commits))
                        (and (true? (:tree proof))
                             (= (dissoc proof :tree) @initial)
                             (or (setters-only? changes)
                                 (and (= 2 (count commits))
                                      (= 1 (count (:redo-changes (first commits))))
                                      (registration? (peek changes))
                                      (setters-only? (pop changes))
                                      (main-sync? (pop changes))))))))
        select  (fn [cfg before after libs changes]
                  (decide proof @initial cfg before after libs changes))
        renew   (fn [cfg file page-id result]
                  (when (:written result)
                    (when-let [stamp (get-stamp cfg file page-id)]
                      (when (consistent-dependencies? @initial stamp file)
                        (assoc stamp :tree (or (= :both @path) (certified-tree? file page-id)))))))]
    (guarded-hooks bindings issued path admit (constantly true) select renew)))
