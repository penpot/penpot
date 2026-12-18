;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.file-changes
  "The kinds of the rows of the `file_change` table.

  A snapshot is the state of a file at a point: it has a label and its
  data lives in `file_data` (old `legacy-db` payloads live in
  `file_change.data`). A revision is the delta of a save: it has
  no label and it holds the changes."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.types.tokens-lib :as tokens]))

(def snapshot-kind
  "The kind of a snapshot row."
  1)

(def revision-kind
  "The kind of a revision row."
  2)

(def ^:private library-sections #{:colors :typographies :media :components})
(def ^:private library-fields #{:tokens-lib :options})

(defn- token-assignment?
  [{:keys [type operations]}]
  (and (= :mod-obj type)
       (some #(= :patch-applied-tokens (:type %)) operations)))

(defn indivisible-effect?
  "A resolved effect or a token assignment cannot use a filtered library delta."
  [changes]
  (some (fn [change] (or (cpc/resolved-change? change) (token-assignment? change)))
        changes))

(defn library-effect?
  "Page objects can be part of a main instance. A page title or a
  file plugin value alone does not change library assets."
  [{:keys [type section sections remove op] assigned :set :as change}]
  (case type
    :mod-obj (token-assignment? change)
    :patch-file-context true
    :patch-entry (or (not (contains? change :section))
                     (contains? library-sections section)
                     (and (= :pages-index section)
                          (or (not= :modify op) (contains? change :objects-state))))
    :patch-data (or (some (conj library-sections :pages-index) (keys sections))
                    (some library-fields (concat (keys assigned) remove)))
    false))

(defn- public-fields?
  [allowed {:keys [value remove] assigned :set}]
  (and (or (nil? assigned) (map? assigned))
       (every? allowed (concat (keys value) (keys assigned) remove))
       (not-any? coll? (concat (vals value) (vals assigned)))))

(defn library-safe?
  "Allow only self-contained asset results. Do not send a page, plugin
  data, context, or an incomplete subset of a coupled correction."
  [{:keys [type section sections component-id op remove] assigned :set :as change}]
  (case type
    :patch-entry
    (if (contains? change :section)
      (and (library-sections section)
           (not (contains? change :objects-state))
           (public-fields? #{:id :name :path :modified-at :color :opacity :deleted
                             :main-instance-id :main-instance-page} change))
      (and component-id (not (contains? change :page-id)) (= :modify op)
           (public-fields? #{:name :modified-at} change)
           (every? string? (vals (get-in change [:tokens :set])))))

    :patch-data
    (and (every? #{:type :sections :set :remove} (keys change))
         (every? library-sections (keys sections))
         (every? library-fields (concat (keys assigned) remove))
         (or (nil? (:tokens-lib assigned)) (tokens/tokens-lib? (:tokens-lib assigned)))
         (public-fields? #{:components-v2 :base-font-size} {:set (:options assigned)}))

    false))
