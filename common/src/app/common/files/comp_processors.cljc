;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.comp-processors
  "Repair, migration or transformation utilities for components."
  (:require
   [app.common.files.change-patches :as patches]
   [app.common.files.changes-builder :as pcb]
   [app.common.logging :as log]
   [app.common.types.component :as ctk]
   [app.common.types.file :as ctf]))

(log/set-level! :warn)

(defn remove-unneeded-objects-in-components
  "Some components have an :objects attribute, despite not being deleted. This removes it.
   It also adds an empty :objects if it's deleted and does not have it."
  [file-data]
  (ctf/update-components
   file-data
   (fn [component]
     (if (:deleted component)
       (if (nil? (:objects component))
         (do
           (log/warn :hint "adding empty :objects to deleted component"
                     :component-id (str (:id component))
                     :component-name (:name component)
                     :file-id (str (:id file-data)))
           (assoc component :objects {}))
         component)
       (if (contains? component :objects)
         (do
           (log/warn :hint "removing :objects from non-deleted component"
                     :component-id (str (:id component))
                     :component-name (:name component)
                     :file-id (str (:id file-data)))
           (dissoc component :objects))
         component)))))

(defn- capture-container-effects
  [section containers]
  (keep (fn [[id container]]
          (cond
            (nil? container)
            (pcb/patch-entry {:section section :id id} {:op :replace :value {}})

            (contains? container :type)
            (pcb/patch-entry {:section section :id id} {:op :modify :remove [:type]})))
        containers))

(defn- run-shape-pass
  [file-data capture? update-shape]
  (if capture?
    (let [changes (volatile! [])
          data    (ctf/update-all-shapes
                   file-data
                   (fn [shape]
                     (let [{:keys [result updated-shape] :as update} (update-shape shape)]
                       (when (= result :update)
                         (let [fields (patches/diff-fields shape updated-shape)]
                           (when (seq fields)
                             (let [{:keys [id type]} (:container (meta shape))
                                   target             (case type :page :page-id :component :component-id)]
                               (vswap! changes conj
                                       (pcb/patch-entry {:id (:id shape) target id}
                                                        (assoc fields :op :modify)))))))
                       update)))]
      ;; A failed traversal discards both its candidate data and this buffer.
      ;; The container adapter also strips any stored :type used for traversal.
      [data (cond-> (-> @changes
                        (into (capture-container-effects :pages-index (:pages-index file-data)))
                        (into (capture-container-effects :components (:components file-data))))
              (and (not (contains? file-data :pages-index)) (contains? data :pages-index))
              (conj (pcb/patch-data {:sections {:pages-index :nil}})))])
    [(ctf/update-all-shapes file-data update-shape) []]))

(defn normalize-component-root
  "Some old files have shapes with an explicit :component-root false. This is semantically
   equivalent to the attribute being absent (instance-root? only treats true as root), but
   breaks the subcopy-head? predicate, which expects nil. Remove the explicit false so the
   downstream fixers can recognize these shapes as nested copy heads.
   The capture arity returns [file-data changes]."
  ([file-data]
   (first (normalize-component-root file-data false)))
  ([file-data capture?]
   (try
     (run-shape-pass
      file-data capture?
      (fn [shape]
        (if (false? (:component-root shape))
          (do
            (log/warn :hint "normalizing :component-root false on shape"
                      :shape-id (str (:id shape))
                      :shape-name (:name shape)
                      :file-id (str (:id file-data)))
            {:result :update :updated-shape (dissoc shape :component-root)})
          {:result :keep})))
     (catch #?(:clj Throwable :cljs :default) e
       (log/warn :hint "failed to normalize :component-root on shapes"
                 :file-id (str (:id file-data))
                 :cause e)
       [file-data []]))))

(defn fix-missing-swap-slots
  "Locate shapes that have been swapped (see `ctf/swapped-subhead?`) but don't have a swap slot.
   In this case, add one pointing to the near match.
   The capture arity returns [file-data changes]."
  ([file-data libraries]
   (first (fix-missing-swap-slots file-data libraries false)))
  ([file-data libraries capture?]
   (try
     (run-shape-pass
      file-data capture?
      (fn [shape]
        (if (ctk/subcopy-head? shape)
          (let [container  (:container (meta shape))
                file       {:id (:id file-data) :data file-data}
                swapped?   (ctf/swapped-subhead?
                            shape container
                            #(ctf/find-ref-shape file container libraries % :include-deleted? true))
                near-match (when swapped?
                             (ctf/find-near-match file container libraries shape :include-deleted? true :with-context? false))]
            (if (and (some? near-match)
                     (not= (:shape-ref shape) (:id near-match))
                     (nil? (ctk/get-swap-slot shape)))
              (let [updated-shape (ctk/set-swap-slot shape (:id near-match))]
                (log/warn :hint "adding missing swap slot to shape"
                          :shape-id (str (:id shape))
                          :shape-name (:name shape)
                          :swap-slot (str (:id near-match))
                          :file-id (str (:id file))
                          :container-id (str (:id container))
                          :container-type (:type container))
                {:result :update :updated-shape updated-shape})
              {:result :keep}))
          {:result :keep})))
     (catch #?(:clj Throwable :cljs :default) e
       (log/warn :hint "failed to fix missing swap slots on shapes"
                 :file-id (str (:id file-data))
                 :cause e)
       [file-data []]))))

(defn sync-component-id-with-ref-shape
  "Ensure that all copies heads have the same component id and file as the referenced shape.
   There may be bugs that cause them to get out of sync.
   The capture arity returns [file-data changes] in iteration order."
  ([file-data libraries]
   (first (sync-component-id-with-ref-shape file-data libraries false)))
  ([file-data libraries capture?]
   (letfn [(sync-one-iteration
             [file-data]
             (try
               (run-shape-pass
                file-data capture?
                (fn [shape]
                  (if (and (ctk/subcopy-head? shape) (nil? (ctk/get-swap-slot shape)))
                    (let [container (:container (meta shape))
                          file      {:id (:id file-data) :data file-data}
                          ref-shape (ctf/find-ref-shape file container libraries shape {:include-deleted? true :with-context? true})]
                      (if (and (some? ref-shape)
                               (or (not= (:component-id shape) (:component-id ref-shape))
                                   (not= (:component-file shape) (:component-file ref-shape))))
                        (let [shape' (cond-> shape
                                       (some? (:component-id ref-shape))
                                       (assoc :component-id (:component-id ref-shape))

                                       (nil? (:component-id ref-shape))
                                       (dissoc :component-id)

                                       (some? (:component-file ref-shape))
                                       (assoc :component-file (:component-file ref-shape))

                                       (nil? (:component-file ref-shape))
                                       (dissoc :component-file))]
                          (log/warn :hint "syncing component id and file with ref shape"
                                    :shape-id (str (:id shape))
                                    :shape-name (:name shape)
                                    :component-id (str (:component-id shape'))
                                    :component-file (str (:component-file shape'))
                                    :ref-shape-id (str (:id ref-shape))
                                    :file-id (str (:id file))
                                    :container-id (str (:id container))
                                    :container-type (:type container))
                          {:result :update :updated-shape shape'})
                        {:result :keep}))
                    {:result :keep})))
               (catch #?(:clj Throwable :cljs :default) e
                 (log/warn :hint "failed to sync component id and file with ref shape"
                           :file-id (str (:id file-data))
                           :cause e)
                 [file-data []])))]
     ;; If a copy inside a main is updated, we need to repeat the process for the change to be
     ;; propagated to all copies.
     (loop [current-data file-data
            changes      []
            iteration    0]
       (let [[next-data pass-changes] (sync-one-iteration current-data)
             changes                  (into changes pass-changes)]
         (if (or (= current-data next-data)
                 (> iteration 20))     ;; safety bound
           [next-data changes]
           (recur next-data changes (inc iteration))))))))
