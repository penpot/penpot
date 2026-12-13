;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-incremental
  "Experimental first-attempt checks. No cross-request shape cache."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.validate :as val]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.features.fdata :as fdata]
   [save-validation-d :as d]
   [save-validation-delta :as delta]))

(defn- get-evidence
  [cfg file page-id]
  (when-let [stamp (d/get-evidence cfg file page-id false)]
    (assoc stamp :rules :incremental-leaf-v2)))

(defn- supported-change?
  [page-id multiple {:keys [id type operations] :as change}]
  (and (= :mod-obj type)
       (= #{:type :id :page-id :operations} (set (keys change)))
       (= page-id (:page-id change))
       (uuid? id) (not= uuid/zero id)
       (= 1 (count operations))
       (let [{:keys [attr val] :as op} (first operations)]
         (and (= :set (:type op))
              (contains? op :val)
              (every? #{:type :attr :val :ignore-touched :ignore-geometry} (keys op))
              (every? boolean? (vals (select-keys op [:ignore-touched :ignore-geometry])))
              (case attr
                :name (string? val)
                :opacity (and (not multiple) (or (nil? val) (number? val)))
                false)))))

(defn- get-objects
  [after page-id ids changes]
  (when (and (uuid? page-id)
             (= (count ids) (count changes))
             (empty? (:media-refs @cpc/*state*))
             (every? (partial supported-change? page-id (> (count changes) 1)) changes))
    (let [objects (get-in after [:data :pages-index page-id :objects])]
      (when (every? (fn [id]
                      (let [shape (get objects id)]
                        (and (= id (:id shape))
                             (or (nil? (:shapes shape)) (= [] (:shapes shape)))
                             (d/ordinary-leaf? objects shape))))
                    ids)
        objects))))

(defn- get-modified
  "Require a net effect on every requested ID and no other candidates."
  [before after page-id ids]
  (let [{:keys [mode added removed modified candidates]}
        (delta/detect (:data before) (:data after) page-id)]
    (and (= :delta mode)
         (empty? added) (empty? removed)
         (= candidates (count ids))
         (= ids (set (keys modified)))
         (= (inc (:revn before)) (:revn after))
         (= (dissoc before :data :revn) (dissoc after :data :revn))
         modified)))

(defn- opacity-effect?
  [old shape attrs value]
  ;; A nil setter removes the optional attribute. The processor clears
  ;; existing resolved values but must not introduce a new token map.
  (and (if (nil? value)
         (not (contains? shape :opacity))
         (= value (:opacity shape)))
       (if (contains? old :token-values)
         (and (= {} (:token-values shape))
              (= attrs (cond-> #{:opacity}
                         (seq (:token-values old)) (conj :token-values))))
         (and (not (contains? shape :token-values))
              (= attrs #{:opacity})))))

(defn- exact-effect?
  [before objects modified {:keys [id page-id operations]}]
  (let [{:keys [attr val]} (first operations)
        shape              (get objects id)
        attrs              (get modified id)]
    (case attr
      :name (and (= #{:name} attrs) (= val (:name shape)))
      :opacity (opacity-effect? (get-in before [:data :pages-index page-id :objects id]) shape attrs val))))

(defn- valid-local-schema?
  "The unchanged file and page fields inherit their checks from the base.
  schema:objects is a UUID-to-schema:shape map. Use the same predicate as
  check-shape without generating a different exception on failure."
  [objects ids]
  (every? (fn [id] (and (uuid? id) (cts/valid-shape? (get objects id)))) ids))

(defn- decide
  [proof mode cfg before after changes]
  (fdata/with-untracked
    (let [page-id  (:page-id (first changes))
          ids      (into #{} (map :id) changes)
          objects  (get-objects after page-id ids changes)
          modified (when objects (get-modified before after page-id ids))
          stamp    (when modified (get-evidence cfg before page-id))]
      (cond
        (not objects) :ineligible
        (not modified) :effect
        (nil? stamp) :unsupported
        (and (= :both mode) (= proof stamp) (not (valid-local-schema? objects ids))) :schema
        (not (every? (partial exact-effect? before objects modified) changes)) :effect
        (nil? proof) :new
        (not= proof stamp) :stale
        :else mode))))

(defn hooks
  "Select :ref to retain ordinary schema validation or :both to check the
  changed shapes locally. An unproven base must pass both ordinary checks."
  ([bindings proof issued path]
   (hooks bindings proof issued path :ref))
  ([bindings proof issued path mode]
   (when-not (#{:ref :both} mode)
     (throw (ex-info "Unknown incremental validation mode" {:mode mode})))
   (d/attempt-hooks bindings issued path 1024 (partial decide proof mode)
                    (fn [_ file _ changes _]
                      (when (= :ref mode)
                        (val/validate-file-schema-affected! file changes)))
                    (fn [cfg file page-id result]
                      (when (:written result)
                        (get-evidence cfg file page-id))))))
