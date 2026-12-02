;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.runtime.text
  (:require
   [benches.render-wasm.runtime.commands :refer [defcommand]]))

(defcommand layout
  "Updates layout for the given text shape ids. Unchanged text can reuse its
  cached layout. Returns a Promise of the command context."
  [rtx ids]
  {:pre [(sequential? ids) (every? uuid? ids)]}
  (let [layout-for (get-in rtx [:hooks :layout-text-for])]
    (doseq [id ids]
      (layout-for id)))
  rtx)
