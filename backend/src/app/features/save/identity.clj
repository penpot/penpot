;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.save.identity
  "Server identity under the save lock. No provider is installed until
  all writers, restores and retained fragments share this guarantee."
  (:require
   [app.config :as cf]))

(defprotocol Provider
  "Return nil if unproven, otherwise {:identity token :context token
  :dependencies {fragment-id token}} for the exact local representation.
  Tokens are opaque UUIDs or short strings, never reused for different
  states. Context covers the versioned reader, not external libraries.
  Infrastructure failures must propagate."
  (identify-base [provider cfg input]
    "Identify the locked server input, never a revision supplied by a client.")
  (identify-write [provider cfg saved result]
    "Identify the actual write in its transaction, including retained rows."))

(defn get-provider
  [cfg]
  (when (contains? cf/flags :incremental-file-validation)
    (::provider cfg)))
