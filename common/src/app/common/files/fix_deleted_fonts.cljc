;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.fix-deleted-fonts
  "Pure helpers that remap text/typography font-ids that are gone while
  the family still exists. Shared by the main thread (apply on current
  content) and the worker (scan shape ids after paint)."
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.types.text :as txt]))

(defn fonts-snapshot
  "Slim `{font-id {:id :family}}` map safe to postMessage to the worker."
  [fonts]
  (persistent!
   (reduce-kv (fn [m id font]
                (assoc! m id {:id id :family (:family font)}))
              (transient {})
              fonts)))

(defn- index-fonts-by-family
  [fonts]
  (reduce-kv (fn [index id font]
               (let [family (:family font)]
                 (if (contains? index family)
                   index
                   (assoc index family id))))
             {}
             fonts))

(defn- has-invalid-font-family?
  [fonts node]
  (and (some? (:font-family node))
       (nil? (get fonts (:font-id node)))))

(defn- fixable-font?
  [fonts families node]
  (and (has-invalid-font-family? fonts node)
       (contains? families (:font-family node))))

(defn- fix-deleted-font
  [families node]
  (assoc node :font-id (get families (:font-family node))))

(defn shape-needs-deleted-font-fix?
  "True when a text shape has at least one fixable font node."
  [fonts families shape]
  (let [content (:content shape)]
    (and (cfh/text-shape? shape)
         (some (partial has-invalid-font-family? fonts)
               (txt/node-seq txt/is-text-node? content))
         (some (partial fixable-font? fonts families)
               (txt/node-seq txt/is-node? content)))))

(defn find-page-shape-ids-needing-fix
  "Shape ids on `page` whose text content has a missing but fixable font."
  [{:keys [objects]} fonts]
  (let [families (index-fonts-by-family fonts)]
    (persistent!
     (reduce-kv (fn [ids shape-id shape]
                  (cond-> ids
                    (shape-needs-deleted-font-fix? fonts families shape)
                    (conj! shape-id)))
                (transient [])
                objects))))

(defn generate-page-changes-from-shape-ids
  "Build `:mod-obj` changes by remapping fonts on the *current* page
  content for the given shape ids. Skips shapes that are gone or no
  longer fixable (e.g. already remapped or deleted)."
  [{:keys [objects id]} shape-ids fonts]
  (let [families (index-fonts-by-family fonts)
        fixable? (partial fixable-font? fonts families)]
    (into []
          (keep
           (fn [shape-id]
             (let [shape   (get objects shape-id)
                   content (:content shape)]
               (when (shape-needs-deleted-font-fix? fonts families shape)
                 {:type :mod-obj
                  :id shape-id
                  :page-id id
                  :operations [{:type :set
                                :attr :content
                                :val (txt/transform-nodes
                                      fixable?
                                      (partial fix-deleted-font families)
                                      content)}
                               {:type :set
                                :attr :position-data
                                :val nil}]}))))
          shape-ids)))

(defn generate-library-changes
  "Same remap for local-library typographies."
  [fdata fonts]
  (let [families (index-fonts-by-family fonts)]
    (reduce-kv (fn [changes _ typography]
                 (if (fixable-font? fonts families typography)
                   (conj changes {:type :mod-typography
                                  :typography (fix-deleted-font families typography)})
                   changes))
               []
               (:typographies fdata))))
