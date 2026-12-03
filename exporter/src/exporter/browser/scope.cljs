;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter.browser.scope
  "One batch through browsers: every export gets its own checkout,
  one at a time per job. Separate jobs share the pool concurrently.
  Task keys ride in
  `cfg` under `:exporter.renderer/*`, set by whoever built the batch."
  (:require
   [exporter.renderer.browser :as driver]))

(defn ^:async run
  "Renders every export through its own browser checkout. Rejects on
  the first failure; progress and cancel flow per export through the
  task's own callbacks."
  [cfg exports]
  (let [on-object       (:exporter.renderer/on-object cfg)
        check-cancelled (:exporter.renderer/check-cancelled cfg)]
    (doseq [params exports]
      (await (driver/render cfg params on-object check-cancelled)))))
