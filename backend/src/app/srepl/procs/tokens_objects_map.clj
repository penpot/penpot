;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.srepl.procs.tokens-objects-map
  (:require
   [app.common.logging :as l]
   [app.features.fdata :as fdata]
   [app.srepl.helpers :as h]))

(def ^:private sql:get-files-with-tokens-objects-map
  "SELECT id FROM file WHERE features @> '{fdata/tokens-objects-map}'")

(defn disable
  "Stores the tokens library of a file with the
  `fdata/tokens-objects-map` feature as before the feature, so a penpot
  from before it can open the file again. The versions of the file
  saved while it had the feature keep their form.

  Before running it, turn the `enable-feature-fdata-tokens-objects-map`
  flag off and remove the feature from the teams that have it
  (`disable-team-feature!`): otherwise the next save brings it back."
  {:query sql:get-files-with-tokens-objects-map}
  [cfg {:keys [id]} & {:as options}]
  (l/inf :hint "disabling tokens-objects-map" :file-id (str id))
  (h/process-file! cfg id fdata/disable-tokens-objects-map options))
