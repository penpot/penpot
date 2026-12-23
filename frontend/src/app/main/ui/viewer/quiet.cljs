;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.viewer.quiet
  "Leave the heavy work of the viewer for the moments when the user is not
  scrolling or moving the mouse, so it's never felt."
  (:require
   [app.util.globals :as globals]
   [goog.events :as events]))

(defn on-quiet
  "Call `on-ready` once, after `ms` milliseconds without scroll in `section` or
  mouse movements. Returns the function that cancels it."
  [section ms on-ready]
  (let [timer (volatile! nil)
        wait  (fn [_]
                (js/clearTimeout @timer)
                (vreset! timer (js/setTimeout on-ready ms)))
        keys  [(events/listen section "scroll" wait)
               (events/listen globals/window "mousemove" wait)]]
    (wait nil)
    (fn []
      (run! events/unlistenByKey keys)
      (js/clearTimeout @timer))))
