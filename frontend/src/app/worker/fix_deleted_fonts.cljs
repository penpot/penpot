;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.worker.fix-deleted-fonts
  "Pure scan that remaps text nodes whose font-id is gone but whose
  family still exists in the fonts snapshot. Invoked after the first
  page paint so the Window never realizes ObjectsMap for this pass."
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.types.text :as txt]
   [app.worker.impl :as impl]))

(defn fonts-snapshot
  "Slim `{font-id {:id :family}}` map for postMessage to the worker."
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

(defn generate-page-changes
  "Walk page objects and build `:mod-obj` changes for fixable text fonts.
  `fonts` is a snapshot map keyed by font-id."
  [{:keys [objects id]} fonts]
  (let [families (index-fonts-by-family fonts)
        fixable? (partial fixable-font? fonts families)]
    (reduce-kv (fn [changes shape-id shape]
                 (let [content (:content shape)]
                   (if (and (cfh/text-shape? shape)
                            (some (partial has-invalid-font-family? fonts)
                                  (txt/node-seq txt/is-text-node? content))
                            (some fixable? (txt/node-seq txt/is-node? content)))
                     (conj changes {:type :mod-obj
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
                                                  :val nil}]})
                     changes)))
               []
               objects)))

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

(defmethod impl/handler :fonts/fix-deleted-page
  [{:keys [page fonts]}]
  {:changes (generate-page-changes page fonts)})
