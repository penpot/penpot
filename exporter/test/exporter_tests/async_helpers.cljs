;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.async-helpers
  (:require
   [cljs.test :as t :include-macros true]
   [promesa.core :as p]))

(defn next-turn
  "Drain the promise continuations without settling any pending inputs."
  []
  (p/create (fn [resolve _] (js/setImmediate #(resolve nil)))))

(defn ^:async check-first-rejection
  "Trigger the first failure once the inputs have started. Keep the siblings
  pending until after the assertion, then drain the result on either path."
  [result started fail-first settle-siblings cause]
  (let [rejection (volatile! nil)
        finished  (p/handle result (fn [_ cause] (vreset! rejection cause) nil))]
    (try
      (await (p/timeout started 5000))
      (fail-first)
      ;; The doubles perform no I/O. Drain the promise callbacks without
      ;; releasing the later inputs or waiting an arbitrary time.
      (await (next-turn))
      (t/is (identical? cause @rejection))
      (finally
        (settle-siblings)
        (await (p/timeout finished 5000))))))
