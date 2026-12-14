;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-scope
  "Development-only dependency selection for strict saves."
  (:require
   [app.common.files.validate :as val]))

;; An inventory, not a substitute for the checks. A new code or branch
;; requires reviewing the readers in save-incremental-validation.md.
(def findings
  {:tree #{:root-not-found :parent-not-found :child-not-in-parent
           :duplicated-children :child-not-found :invalid-parent}
   :frame #{:frame-not-found :invalid-frame}
   :geometry #{:invalid-geometry}
   :touched #{:invalid-text-touched}
   :slots #{:component-duplicate-slot :duplicate-slot :misplaced-slot :missing-slot}
   :role #{:component-not-main :component-main-external :component-not-found
           :invalid-main-instance-id :invalid-main-instance-page :invalid-main-instance-name
           :invalid-main-instance :component-main :should-be-component-root
           :should-not-be-component-root :instance-head-not-frame :root-main-not-allowed
           :nested-main-not-allowed :root-copy-not-allowed :nested-copy-not-allowed
           :not-head-main-not-allowed :not-head-copy-not-allowed :not-component-not-allowed}
   :references #{:ref-shape-not-found :ref-shape-is-head :ref-shape-is-not-head
                 :shape-ref-in-main :component-id-mismatch :shape-ref-cycle}
   :components #{:component-nil-objects-not-allowed :non-deleted-component-cannot-have-objects
                 :component-main-not-found}
   :variants #{:main-instance-not-a-variant :variant-container-child-not-main
               :main-instance-invalid-variant-id :invalid-variant-properties :variant-not-main
               :parent-not-variant :variant-container-bad-name :variant-main-bad-name
               :variant-main-bad-variant-name :variant-component-bad-name
               :variant-component-bad-id :variant-main-outside-board}
   :full-file-only #{:missing-tokens-status}})

(defn selection
  [changes]
  (let [{:keys [page-ids component-ids]} (#'val/extract-affected-ids changes)]
    {:pages page-ids :components component-ids :schema (#'val/touched-page-ids changes)}))

(defn visit-order
  [data {:keys [pages components]}]
  (letfn [(selected [entries ids]
            (reduce-kv (fn [acc id value]
                         (cond-> acc (and (ids id) (some? value)) (conj id)))
                       [] entries))]
    {:pages (selected (:pages-index data) pages)
     :components (selected (:components data) components)}))

(defn- reader
  [attr]
  (case attr
    (:opacity :fills :strokes :shadow :blend-mode :hidden :blocked
              :content :position-data :token-values :rotation :transform
              :transform-inverse :flip-x :flip-y :svg-viewbox) :schema
    (:x :y :width :height :selrect :points) :geometry
    :name :name
    :touched :touched
    (:shapes :parent-id :frame-id) :tree
    (:id :type :component-id :component-file :main-instance :component-root
         :shape-ref :variant-id :variant-name :is-variant-container) :context
    :unknown))

(defn obligations
  "Seed the work for a single container. Only :schema is unconditional.
  The executor must cover every other reader or decline the entire batch."
  [modified]
  (reduce-kv (fn [work id attrs]
               (reduce (fn [work attr]
                         (update work (reader attr) (fnil conj #{}) id))
                       work attrs))
             {:schema (set (keys modified))} modified))

(defn bounded?
  [changes]
  (and (<= 1 (count changes) 1024)
       (every? #(or (not= :mod-obj (:type %))
                    (<= 1 (count (:operations %)) 32))
               changes)))
