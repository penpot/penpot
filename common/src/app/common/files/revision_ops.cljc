;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.revision-ops
  "Internal materialized operations shared by producers and revision replay."
  (:require
   [app.common.data :as d]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as changes]
   [app.common.schema :as sm]
   [app.common.transit :as transit]))

(def ^:private schema:records
  (into [:enum] patches/record-sections))

(def ^:private schema:section
  (into [:enum :id :version :pages :options :plugin-data :tokens-lib
         :tokens-status :own-tokens-status :tokens-source]
        patches/record-sections))

;; Check the operation envelopes, not today's file schema. A repair can
;; start from invalid data and historical records can predate that schema.
(def ^:private schema:change
  [:multi {:dispatch :type}
   [:revision/context
    [:map {:closed true}
     [:type [:= :revision/context]]
     [:version {:optional true} :int]
     [:features {:optional true} [:set :string]]
     [:migrations {:optional true} [:set :string]]]]
   [:revision/set-section
    [:map {:closed true}
     [:type [:= :revision/set-section]]
     [:section schema:section]
     [:value :any]]]
   [:revision/remove-section
    [:map {:closed true}
     [:type [:= :revision/remove-section]]
     [:section schema:section]]]
   [:revision/remove-nil-data-entries
    [:map {:closed true}
     [:type [:= :revision/remove-nil-data-entries]]]]
   [:revision/put-record
    [:map {:closed true}
     [:type [:= :revision/put-record]]
     [:section schema:records]
     [:id [:maybe ::sm/uuid]]
     [:value :map]]]
   [:revision/remove-record
    [:map {:closed true}
     [:type [:= :revision/remove-record]]
     [:section schema:records]
     [:id [:maybe ::sm/uuid]]]]
   [:revision/patch-container
    [:map {:closed true}
     [:type [:= :revision/patch-container]]
     [:section [:enum :pages-index :components]]
     [:id [:maybe ::sm/uuid]]
     [:attributes {:optional true} :map]
     [:put [:map-of [:maybe ::sm/uuid] :map]]
     [:remove [:vector [:maybe ::sm/uuid]]]]]])

(def ^:private check-changes
  (sm/check-fn [:vector schema:change]))

(defn invalid-revision
  [hint]
  (throw (ex-info hint {:type :validation :code :invalid-revision})))

(defn- patch-container
  [container {:keys [attributes put remove]}]
  (when-not (map? (:objects container))
    (invalid-revision "missing container objects"))
  (assoc (or attributes container) :objects
         (into (reduce dissoc (:objects container) remove) put)))

(defn- apply-change
  [file {:keys [type section id value] :as change}]
  (case type
    :revision/context                 (into file (dissoc change :type))
    :revision/set-section             (assoc-in file [:data section] value)
    :revision/remove-section          (update file :data dissoc section)
    :revision/remove-nil-data-entries (update file :data d/without-nils)
    :revision/put-record              (assoc-in file [:data section id] value)
    :revision/remove-record           (update-in file [:data section] dissoc id)
    :revision/patch-container          (update-in file [:data section id] patch-container change)))

(defn apply-internal
  [file items]
  (when (some transit/pointer? (tree-seq coll? seq items))
    (invalid-revision "unresolved pointer in revision"))
  (check-changes items)
  (reduce apply-change file items))

(defn- internal?
  [change]
  (= "revision" (some-> (:type change) namespace)))

(defn- apply-batch
  [file items]
  (if (internal? (first items))
    (apply-internal file (vec items))
    (changes/process-file-changes file items :exact)))

(defn apply-operations
  "Apply a redo in order, keeping continuous editor operations together."
  [file items]
  (reduce apply-batch file (partition-by internal? items)))
