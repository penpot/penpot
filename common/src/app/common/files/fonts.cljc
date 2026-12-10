;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.fonts
  "Custom fonts belong to a team, and each team gives them its own ids. These
  helpers find and replace the ids of fonts that a team does not have.

  The fonts of a team are a map of the id of each font, as files use it, to
  its `:family` and its `:variants`, each one with its `:id`, `:weight` and
  `:style`, as `team-fonts` builds it."
  (:require
   [app.common.data :as d]
   [app.common.files.helpers :as cfh]
   [app.common.types.text :as txt]
   [cuerdas.core :as str]))

(def max-files-per-fix
  "The most files whose fonts the backend fixes in one request: the
  frontend sends more in batches of this size."
  100)

(def ^:private custom-prefix "custom-")

(defn- custom-font-id?
  [font-id]
  (str/starts-with? font-id custom-prefix))

(defn team-fonts
  "The fonts of a team from its rows of `team-font-variant`."
  [variants]
  (reduce (fn [result {:keys [font-id font-family font-weight font-style]}]
            (let [id (str custom-prefix font-id)]
              (-> result
                  (assoc-in [id :family] font-family)
                  (update-in [id :variants] (fnil conj [])
                             {:id (str font-style "-" font-weight)
                              :weight (str font-weight)
                              :style font-style}))))
          {}
          variants))

(defn- family-key
  [family]
  (some-> family d/name str/trim str/lower))

(defn- variant-key
  "The weight and style of `node`, a text node, a typography or a font
  variant, with the defaults of a text."
  [{:keys [font-weight font-style weight style]}]
  (let [weight (some-> (or font-weight weight) d/name str/trim)
        style  (some-> (or font-style style) d/name str/trim)]
    [(if (str/blank? weight) "400" weight)
     (if (str/blank? style) "normal" style)]))

(defn- known-custom-font-fn
  "Only custom fonts can be missing: those of other providers are the same
  for every team."
  [fonts]
  (fn [font-id]
    (or (not (custom-font-id? font-id))
        (contains? fonts font-id))))

(defn missing-font?
  "Whether `node`, a text node or a typography, uses a font that
  `known-font?`, a predicate on font ids, does not know."
  [known-font? {:keys [font-id font-family]}]
  (and (string? font-id)
       (string? font-family)
       (not (str/blank? font-family))
       (or (str/blank? font-id)
           (not (known-font? font-id)))))

(defn- index-families
  "The fonts by family, case and spaces apart. Sorted to always choose the
  same font when several share their family."
  [fonts]
  (reduce (fn [index [id font]]
            (update index (family-key (:family font)) (fnil conj []) (assoc font :id id)))
          {}
          (sort-by key fonts)))

(defn- find-font
  "The font of `families` with the family and the variant of `node`, and
  that variant, if any."
  [families node]
  (let [variant (variant-key node)]
    (some (fn [font]
            (when-let [match (d/seek #(= variant (variant-key %)) (:variants font))]
              [font match]))
          (get families (family-key (:font-family node))))))

(defn- update-object-fonts
  [update-font shape]
  (cond-> shape
    (and (cfh/text-shape? shape) (some? (:content shape)))
    (update :content #(txt/transform-nodes update-font %))))

(defn- update-container-fonts
  [container update-font]
  (d/update-when container :objects d/update-vals (partial update-object-fonts update-font)))

(defn- update-fonts
  [data update-font]
  (-> data
      (d/update-when :pages-index d/update-vals #(update-container-fonts % update-font))
      (d/update-when :components d/update-vals #(update-container-fonts % update-font))
      (d/update-when :typographies d/update-vals update-font)))

(defn relink-fonts
  "Make the texts and typographies of `data` (a file data) that use a missing
  font use the font of the team with the same family and variant. A variant
  that no font of the family has stays missing. By default only custom fonts
  can be missing; `:known-font?` tells which font ids are available instead."
  [data fonts & {:keys [known-font?]}]
  (let [known-font? (or known-font? (known-custom-font-fn fonts))
        families    (index-families fonts)
        update-font (fn [node]
                      (if-let [[font variant] (when (missing-font? known-font? node)
                                                (find-font families node))]
                        (assoc node
                               :font-id (:id font)
                               :font-family (:family font)
                               :font-variant-id (:id variant))
                        node))]
    (if (empty? fonts)
      data
      (update-fonts data update-font))))

(def ^:private font-attrs
  [:font-id :font-family :font-variant-id :font-weight :font-style])

(defn- font-of
  "The `font-attrs` of `node`, as strings: older files may keep some of them
  as other values."
  [node]
  (reduce (fn [font attr]
            (d/update-when font attr d/name))
          (select-keys node font-attrs)
          font-attrs))

(defn get-fonts
  "The fonts that `object`, a shape or a typography, uses: one map of
  `font-attrs` per variant."
  [object]
  (let [nodes (if (cfh/text-shape? object)
                (some->> (:content object) (txt/node-seq))
                [object])]
    (into #{}
          (comp (filter #(and (string? (:font-id %))
                              (some? (:font-family %))
                              (not (str/blank? (str (:font-family %))))))
                (map font-of))
          nodes)))

(defn get-custom-fonts
  "The custom fonts that `object`, a shape or a typography, uses, as
  `get-fonts` answers them."
  [object]
  (into #{} (filter #(custom-font-id? (:font-id %))) (get-fonts object)))

(defn get-missing-fonts
  "The fonts of `data` (a file data) that the team does not have and that
  `relink-fonts` cannot relink, one map of `font-attrs` per variant. Takes
  the same arguments as `relink-fonts`."
  [data fonts & {:keys [known-font?]}]
  (let [known-font? (or known-font? (known-custom-font-fn fonts))
        families    (index-families fonts)
        objects     (for [container (concat (vals (:pages-index data))
                                            (vals (:components data)))
                          object    (vals (:objects container))]
                      object)]
    (into #{}
          (comp (mapcat get-fonts)
                (filter #(missing-font? known-font? %))
                (remove #(find-font families %)))
          (concat objects (vals (:typographies data))))))

(defn replace-fonts
  "Make the texts and typographies of `data` (a file data) use the fonts the
  user chose in place of missing ones. Each of `replacements` names the
  missing font in `:from-font-id` and `:from-font-variant-id`, and the font
  to use in `font-attrs`. The missing font is known by its id only: should
  two families share it, the last choice applies to both."
  [data replacements]
  (let [index       (reduce (fn [index {:keys [from-font-id from-font-variant-id] :as replacement}]
                              (let [target (select-keys replacement font-attrs)]
                                (-> index
                                    (assoc [from-font-id from-font-variant-id] target)
                                    ;; for a variant nobody chose, any of the same font
                                    (update [from-font-id nil] #(or % target)))))
                            {}
                            replacements)
        update-font (fn [{:keys [font-id font-variant-id] :as node}]
                      (if-let [target (or (get index [font-id font-variant-id])
                                          (get index [font-id nil]))]
                        (merge node target)
                        node))]
    (if (empty? replacements)
      data
      (update-fonts data update-font))))
