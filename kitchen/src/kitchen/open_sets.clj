;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.open-sets
  "Kitchen's own overrides: the core definitions that hold sets core
  keeps closed, which the weaver opens for the experiments' data
  contributions (see `app.common.kitchen.open`).

  They are woven only when an experiment in the build contributes data,
  so a build without such experiments keeps core's files as they are."
  (:require
   [kitchen.override :as override]))

(def ^:private open-namespace
  "app.common.kitchen.open")

(def files
  "Core files Kitchen extends: their definitions, where `%` in `extend`
  stands for the core value, and forms appended at the end."
  {"common/src/app/common/files/changes.cljc"
   {:definitions [{:name "schema:change"
                   :extend "app.common.kitchen.open/extend-change-schema %"}
                  {:name "token-values-kept-attrs"
                   :extend "app.common.kitchen.open/extend-token-kept-attrs %"}]
    :forms ["(defmethod process-change :default\n  [data change]\n  (app.common.kitchen.open/process-change data change))"]}

   "common/src/app/common/types/component.cljc"
   {:definitions [{:name "sync-attrs"
                   :extend "app.common.kitchen.open/extend-sync-attrs %"}]}

   "common/src/app/common/types/text.cljc"
   {:definitions [{:name "root-attrs"
                   :extend "app.common.kitchen.open/extend-text-attrs :root %"}
                  {:name "paragraph-attrs"
                   :extend "app.common.kitchen.open/extend-text-attrs :paragraph %"}
                  {:name "text-node-attrs"
                   :extend "app.common.kitchen.open/extend-text-attrs :span %"}]}})

(defn open
  "Returns the files of `core-files` (path to text) that Kitchen
  extends, rewritten. `core-files` holds the current text of each, which
  may already carry overrides. Throws when core no longer has one of
  the definitions."
  [core-files]
  (into {}
        (map (fn [[path {:keys [definitions forms]}]]
               [path (override/extend-definitions (get core-files path)
                                                  definitions
                                                  forms
                                                  [open-namespace])]))
        files))
