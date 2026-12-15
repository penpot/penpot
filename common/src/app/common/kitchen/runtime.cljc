;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.kitchen.runtime
  "Runtime of Kitchen function overrides, for every runtime.

  In the woven tree, the weaver renames each core function an
  experiment overrides to `<name>--core` and defines a dispatcher under
  the original name that calls `call-override`. Core never calls this
  namespace: it only exists for the woven tree.

  The active set comes from a source function the host sets: the
  frontend sets one that reads its state. Without a source, the active
  set is `*active*`, which the backend binds for each request.")

(def ^:dynamic *active*
  "Map from experiment id to variant id with the experiments that are
  on, where no source is set."
  nil)

(defonce ^:private source
  (volatile! nil))

(defn set-source
  "Sets the function, without arguments, that returns the active set."
  [f]
  (vreset! source f))

(defn get-active-experiments
  "Returns the map from experiment id to variant id with the
  experiments that are on."
  []
  (if-let [f @source]
    (f)
    *active*))

(defn chain-function
  "Returns the version of a function that the `active` set selects:
  each active experiment's replacement, in registry order, receives
  `{:next :variant}` and the arguments, where `next` is the next version
  down to `core`."
  [overrides core active]
  (reduce (fn [next [id replacement]]
            (if-let [variant (get active id)]
              (let [options {:next next :variant variant}]
                (fn [& args]
                  (apply replacement options args)))
              next))
          core
          (rseq overrides)))

(defn call-override
  "Calls the version of an overridden function the active experiments
  select, with `args`. `overrides` is a vector of `[experiment-id
  replacement]` in registry order."
  [overrides core args]
  (let [active (get-active-experiments)]
    (if (empty? active)
      (apply core args)
      (apply (chain-function overrides core active) args))))
