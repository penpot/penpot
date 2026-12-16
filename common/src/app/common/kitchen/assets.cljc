;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.kitchen.assets
  "The assets experiments add, as core handles its own: the check that a
  file needs to sync with a library, absorb, detach and the changes a
  library's users hear about. Each asset type is declared in a
  contribution (see `app.common.kitchen.open`).

  In the woven tree, the weaver extends core's functions with the ones
  here, when an experiment contributes data. Core never calls this
  namespace. It requires only low-level namespaces, because the core
  namespaces it extends load it; the sync lives in
  `app.common.kitchen.asset-sync`."
  (:require
   [app.common.data :as d]
   [app.common.kitchen.open :as open]))

(defn- get-containers
  "Returns the pages and components of the file data `data` that hold
  shapes."
  [data]
  (concat (vals (:pages-index data))
          (filter :objects (vals (:components data)))))

(defn- update-shapes
  "Returns the file data `data` with `f` applied to each of its shapes."
  [data f]
  (let [update-container #(d/update-when % :objects d/update-vals f)]
    (-> data
        (d/update-when :pages-index d/update-vals update-container)
        (d/update-when :components d/update-vals update-container))))

(defn- get-ms
  "Milliseconds of `date`, which can be one already."
  [date]
  (if (number? date) date (inst-ms date)))

(defn- get-shape-uses
  [data library-data asset-types]
  (for [container  (get-containers data)
        shape      (vals (:objects container))
        [key spec] asset-types
        :when (some? (:ref spec))
        :let [{:keys [id file-id]} (get shape (:ref spec))
              asset (when (= file-id (:id library-data))
                      (get-in library-data [key id]))]
        :when (some? asset)]
    [container shape key asset]))

(defn- get-page-uses
  [data library-data asset-types]
  (for [page       (vals (:pages-index data))
        [key spec] asset-types
        :let [uses (get-in spec [:page-refs :uses])]
        :when (some? uses)
        {:keys [asset-id file-id shape-id]} (uses page)
        :let [asset (when (= file-id (:id library-data))
                      (get-in library-data [key asset-id]))]
        :when (some? asset)]
    [page {:id shape-id} key asset]))

(defn get-used-assets
  "Returns `[container shape key asset]` for each use, in the file data
  `data`, of an asset of `library-data` of one of `asset-types`: by a
  shape's `:ref` attribute, or listed by the asset type's
  `[:page-refs :uses]` for a page, where the container is the page and
  the shape only has the `:id` the use gives."
  [data library-data asset-types]
  (concat (get-shape-uses data library-data asset-types)
          (get-page-uses data library-data asset-types)))

(defn- update-pages
  "Returns the file data `data` with `f` applied to each of its pages."
  [data f]
  (d/update-when data :pages-index d/update-vals f))

(defn extend-used-assets-changed-since
  "Extends `app.common.types.file/used-assets-changed-since`: adds the
  experiment assets the file uses that changed after `since-date`."
  ([core]
   (extend-used-assets-changed-since core (open/get-asset-types)))
  ([core asset-types]
   (fn [file-data library since-date]
     (concat (core file-data library since-date)
             (for [[container shape key asset] (get-used-assets file-data (:data library) asset-types)
                   :when (some-> (:modified-at asset) get-ms (> (get-ms since-date)))]
               {:shape-id (:id shape)
                :asset-id (:id asset)
                :asset-type key
                :container-id (:id container)})))))

(defn extend-absorb-assets
  "Extends `app.common.types.file/absorb-assets`: copies the experiment
  assets the file uses from the library into the file, and points the
  shapes that use them at the file."
  ([core]
   (extend-absorb-assets core (open/get-asset-types)))
  ([core asset-types]
   (fn [file-data library-data]
     (let [file-data (core file-data library-data)
           used      (get-used-assets file-data library-data asset-types)
           absorbed  (reduce (fn [data [_ _ key asset]]
                               (assoc-in data [key (:id asset)] asset))
                             file-data
                             used)
           refs      (into #{} (keep (fn [[_ _ key]] (get-in asset-types [key :ref]))) used)
           relinks   (for [[key ids] (update-vals (group-by #(nth % 2) used)
                                                  #(into #{} (map (comp :id last)) %))
                           :let [relink (get-in asset-types [key :page-refs :relink])]
                           :when (some? relink)]
                       [relink ids])]
       (-> absorbed
           (update-shapes
            (fn [shape]
              (reduce (fn [shape ref]
                        (if (= (:id library-data) (get-in shape [ref :file-id]))
                          (assoc-in shape [ref :file-id] (:id file-data))
                          shape))
                      shape
                      refs)))
           (update-pages
            (fn [page]
              (reduce (fn [page [relink ids]]
                        (relink page (:id library-data) (:id file-data) ids))
                      page
                      relinks))))))))

(defn extend-detach-external-references
  "Extends `app.common.types.file/detach-external-references`: drops the
  references to experiment assets of other files. The shapes keep the
  values the assets gave them."
  ([core]
   (extend-detach-external-references core (open/get-asset-types)))
  ([core asset-types]
   (let [refs    (into #{} (keep :ref) (vals asset-types))
         detachs (into [] (keep #(get-in % [:page-refs :detach])) (vals asset-types))]
     (fn [file file-id]
       (update (core file file-id) :data
               (fn [data]
                 (-> data
                     (update-shapes
                      (fn [shape]
                        (reduce (fn [shape ref]
                                  (let [file-ref (get-in shape [ref :file-id])]
                                    (if (and (some? file-ref) (not= file-id file-ref))
                                      (dissoc shape ref)
                                      shape)))
                                shape
                                refs)))
                     (update-pages
                      (fn [page]
                        (reduce (fn [page detach] (detach page file-id)) page detachs))))))))))

(defn extend-library-change
  "Extends the backend's check of the changes a library's users hear
  about: the experiments' changes to their assets count too, and so do
  their change types declared with `:library-change true`."
  ([core]
   (extend-library-change core (open/get-asset-types) (open/get-change-types)))
  ([core asset-types]
   (extend-library-change core asset-types {}))
  ([core asset-types change-types]
   (let [types (into (into #{} (mapcat :change-types) (vals asset-types))
                     (keep (fn [[type {:keys [library-change]}]]
                             (when (true? library-change) type)))
                     change-types)]
     (fn [change]
       (or (core change)
           (contains? types (:type change)))))))

(defn extend-asset-type-keys
  "Extends a set of the asset types core syncs with the experiments'."
  ([core]
   (extend-asset-type-keys core (open/get-asset-types)))
  ([core asset-types]
   (into core (keys asset-types))))
