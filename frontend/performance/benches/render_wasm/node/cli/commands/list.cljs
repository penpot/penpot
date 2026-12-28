;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.cli.commands.list
  "Options for listing renderer benchmark cases."
  (:require
   [benches.render-wasm.node.cli.shared :as shared]))

(def schema:options
  [:map {:closed true}])

(def ^:const usage "runner list [options]")

(def ^:const description "List the scenes and cases declared in the current checkout.")

(defn resolve-options
  "Resolves the listing options."
  [options arguments]
  (shared/check-arguments arguments 0)
  options)
