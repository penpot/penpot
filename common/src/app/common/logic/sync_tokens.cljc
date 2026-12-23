;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.logic.sync-tokens
  "Helper functions to prepare the mains of a component sync as the file
  that receives it shows them.

  A main holds the values its tokens have in its own file. The file that
  uses it can have other themes and sets active, so the same tokens can
  have other values there. A sync reads the mains through this namespace,
  so the copies get the values of the destination file at once."
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.tokens-propagation :as cltp]
   [app.common.types.component :as ctk]
   [app.common.types.token :as cto]
   [app.common.uuid :as uuid]))

(defn make-resolved-tokens-ctx
  "What a sync needs to read the mains with the tokens of the destination
  file. `resolved-tokens` are its active tokens, by name, with their
  `:resolved-value`. Options:
  - `:fonts`: map of font id to font, for the font tokens.
  - `:record-values?`: whether the shapes of the destination file keep the
    values of their tokens (`app.common.types.token-values`).

  A resolved-tokens-ctx keeps the mains it has read, so use one for each operation.
  Nil when there are no tokens: the sync then takes the mains as they are."
  [resolved-tokens {:keys [fonts record-values?]}]
  (when (seq resolved-tokens)
    {:resolved-tokens resolved-tokens
     :fonts fonts
     :record-values? (boolean record-values?)
     :mains (volatile! {})}))

(defn- main-root-id
  "Id of the main instance that holds the shape `id`, or `id` when none does."
  [objects id]
  (or (->> (cfh/get-parent-ids-seq-with-self objects id)
           (filter #(ctk/main-instance? (get objects %)))
           (first))
      id))

(defn- restyled-text?
  "Whether the tokens changed the layout of the text `before` into `after`,
  so its size and position data are to be measured again."
  [before after]
  (and (cfh/text-shape? after)
       (nil? (:position-data after))
       (not= (:content before) (:content after))))

(defn- set-main-values
  "`{:objects :texts}`: `objects` with the main under `root-id` set to the
  tokens of `resolved-tokens-ctx`, and the ids of its texts to measure again."
  [{:keys [resolved-tokens fonts record-values?]} objects root-id]
  (let [ids     (cfh/get-children-ids-with-self objects root-id)
        targets (cltp/out-of-date-targets objects resolved-tokens :ids ids :unassigned? true)
        ;; the place of the main in its page is not synced
        targets (cond-> targets
                  (contains? targets root-id)
                  (update root-id #(reduce disj % cto/axis-keys)))
        changes (cltp/generate-token-propagation (pcb/empty-changes nil uuid/zero)
                                                 objects
                                                 resolved-tokens
                                                 targets
                                                 {:fonts fonts
                                                  :record-values? record-values?
                                                  :reset-position-data? true})]
    (if (empty? (:redo-changes changes))
      {:objects objects :texts #{}}
      (let [objects' (pcb/lookup-objects changes)]
        {:objects objects'
         :texts   (into #{}
                        (filter #(restyled-text? (get objects %) (get objects' %)))
                        ids)}))))

(defn- get-main-values
  "`set-main-values`, computed once for each main while it doesn't change."
  [{:keys [mains] :as resolved-tokens-ctx} container root-id]
  (let [key     [(:id container) root-id]
        objects (:objects container)
        cached  (get @mains key)]
    (if (and (some? cached) (identical? objects (:source cached)))
      cached
      (let [values (assoc (set-main-values resolved-tokens-ctx objects root-id) :source objects)]
        (vswap! mains assoc key values)
        values))))

(defn- take-measures
  "Returns the `objects`, of a main, with the measures of the copies in its `texts`.
  Only the renderer can measure a text, so a text whose tokens change its layout
  takes the size and the position data of a copy with the same content, as
  that one is already measured. `copies` are the shapes of the copy."
  [objects texts copies]
  (let [measured (into {}
                       (keep (fn [copy]
                               (when-let [main (when (contains? texts (:shape-ref copy))
                                                 (get objects (:shape-ref copy)))]
                                 (when (= (:content main) (:content copy))
                                   [(:id main) copy]))))
                       copies)
        objects  (cltp/resize-texts objects (update-vals measured #(select-keys (:selrect %) [:width :height])))]
    (reduce-kv (fn [objects id copy]
                 (let [delta (gpt/subtract (gpt/point (:selrect (get objects id)))
                                           (gpt/point (:selrect copy)))]
                   (assoc-in objects [id :position-data]
                             (some-> (:position-data copy) (gsh/move-position-data delta)))))
               objects
               measured)))

(defn resolve-main-shapes
  "Apply the resolved tokens in `resolved-tokens-ctx` to all the shapes of the main
   component inside `container`, under the root shape identified by `root-id`.
  `copies` are the shapes of the copy to sync, that give the measures of the texts
   (`take-measures`). Without `resolved-tokens-ctx` the container is returned as it is."
  [resolved-tokens-ctx container root-id copies]
  (if (or (nil? resolved-tokens-ctx) (nil? container) (nil? root-id))
    container
    (let [{:keys [objects texts]}
          (get-main-values resolved-tokens-ctx container (main-root-id (:objects container) root-id))]
      (assoc container :objects (cond-> objects
                                  (seq texts) (take-measures texts copies))))))
