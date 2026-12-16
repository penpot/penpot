;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.kitchen.asset-sync
  "Library sync of the assets experiments add (see
  `app.common.kitchen.assets`). In the woven tree, the weaver extends
  `app.common.logic.libraries/generate-sync-file-changes` with it."
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.kitchen.open :as open]
   [app.common.types.file :as ctf]))

(defn- sync-container
  "Adds to `changes` the sync of the shapes of `container` that use an
  asset of `library-data` of the type `key`, or only `asset-id` when
  given."
  [changes container key {:keys [ref sync]} asset-id library-data]
  (let [objects (:objects container)
        used    (for [shape (vals objects)
                      :let [{:keys [id file-id]} (get shape ref)
                            asset (when (and (= file-id (:id library-data))
                                             (or (nil? asset-id) (= asset-id id)))
                                    (get-in library-data [key id]))]
                      :when (some? asset)]
                  [(:id shape) asset])]
    (if (empty? used)
      changes
      (pcb/concat-changes
       changes
       (reduce (fn [changes [id asset]]
                 (pcb/update-shapes changes [id] #(sync % asset)))
               (-> (pcb/empty-changes nil)
                   (pcb/with-container container)
                   (pcb/with-objects objects))
               used)))))

(defn- sync-page
  "Adds to `changes` the sync, by the asset type's own
  `[:page-refs :sync]`, of the page's uses of assets of
  `library-data`, or only of `asset-id` when given."
  [changes page {:keys [page-refs]} asset-id library-data]
  (if-let [sync (:sync page-refs)]
    (sync changes page library-data asset-id)
    changes))

(defn extend-sync-file-changes
  "Extends `generate-sync-file-changes`: after core's assets, syncs the
  shapes of the file that use experiment assets of the library. An
  `asset-type` that is an experiment's asset type key syncs only those."
  ([core]
   (extend-sync-file-changes core (open/get-asset-types)))
  ([core asset-types]
   (fn sync-file-changes
     ([changes undo-group asset-type file-id asset-id library-id libraries current-file-id]
      (sync-file-changes changes undo-group asset-type file-id asset-id library-id libraries current-file-id false))
     ([changes undo-group asset-type file-id asset-id library-id libraries current-file-id early-return?]
      (let [changes      (core changes undo-group asset-type file-id asset-id library-id libraries
                               current-file-id early-return?)
            library-data (get-in libraries [library-id :data])
            containers   (->> (get-in libraries [file-id :data])
                              (ctf/object-containers-seq))
            pages        (vals (get-in libraries [file-id :data :pages-index]))
            done?        #(and early-return? (seq (:redo-changes %)))]
        (reduce (fn [changes [key spec]]
                  (if (or (done? changes)
                          (not (or (nil? asset-type) (= asset-type key))))
                    changes
                    (let [changes (if (:ref spec)
                                    (reduce #(sync-container %1 %2 key spec asset-id library-data)
                                            changes
                                            containers)
                                    changes)]
                      (reduce (fn [changes page]
                                (if (done? changes)
                                  changes
                                  (sync-page changes page spec asset-id library-data)))
                              changes
                              pages))))
                changes
                asset-types))))))
