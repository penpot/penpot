;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.runtime.memory
  (:require
   [benches.render-wasm.runtime.commands :as commands]))

(defn ^:async sample
  "Records a tagged WASM memory snapshot when memory collection is enabled.

  Args:
    rtx: Active command context or its Promise.
    tag: Keyword identifying the checkpoint.

  Returns:
    A Promise of the same context."
  [rtx tag]
  (let [rtx (await rtx)]
    (when-not (keyword? tag)
      (throw (ex-info "memory checkpoint tag must be a keyword"
                      {:type ::invalid-tag :tag tag})))
    (commands/record-memory-sample rtx tag)
    rtx))
