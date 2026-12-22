;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.file-changes
  "The kinds of the rows of the `file_change` table.

  A snapshot stores the state of a file at a point in time. Its payload
  lives in `file_data`. A revision can hold canonical redo, point to a
  history row that establishes a base, or do both when a save adopts a base."
  (:require
   [app.common.files.changes :as cpc]))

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
  "A resolved effect or token assignment needs a proven actor on the file channel."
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
