;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.kitchen.runtime
  "Runtime of Kitchen overrides.

  In the woven tree, the weaver renames each core form an experiment
  overrides to `<name>--core` and defines a dispatcher under the
  original name that calls `call-override` (functions and events) or
  is made by `override-component` (components). Core never calls this
  namespace: it only exists for the woven tree.

  `overrides` is a vector of `[experiment-id replacement]` in registry
  order. The dispatcher uses the replacement of the first experiment
  the user turned on; it can hand over to the next one, down to core's
  form. With no experiment on, core's form runs.

  A function replacement is called as `(f {:next next :variant v} &
  args)`, where `next` takes the original arguments. A component
  replacement receives core's props unchanged; it renders `next*` to
  render the next version with them, and reads its variant with
  `use-variant`."
  (:require
   ["react" :as react]
   [app.common.data.macros :as dm]
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
   [app.main.store :as st]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(defn- get-user-experiments
  [state]
  (dm/get-in state [:profile :props :experiments]))

(defonce ^:private last-active
  ;; The installed list, the user's experiments and the active set
  ;; computed from them, so dispatchers recompute it only when one of
  ;; them changes.
  (volatile! [nil nil {}]))

(defn- resolve-active-experiments
  [user-experiments]
  (let [installed                 installed/experiments
        [installed* input output] @last-active]
    (if (and (identical? installed* installed)
             (identical? input user-experiments))
      output
      (let [output (kitchen/get-active-experiments installed {:user user-experiments})]
        (vreset! last-active [installed user-experiments output])
        output))))

(defn get-active-experiments
  "Returns the map from experiment id to variant id with the installed
  experiments the user turned on."
  []
  (resolve-active-experiments (get-user-experiments @st/state)))

(defn- get-active-key
  "Returns the `[id variant]` pairs of the active experiments among
  `overrides`, in registry order."
  [overrides active]
  (into []
        (keep (fn [[id]]
                (when-let [variant (get active id)]
                  [id variant])))
        overrides))

;; ---- Functions and events

(defn- chain-function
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
  "Calls the version of an overridden function or event the user's
  active experiments select, with `args`."
  [overrides core args]
  (let [active (get-active-experiments)]
    (if (empty? active)
      (apply core args)
      (apply (chain-function overrides core active) args))))

;; ---- Components

(def ^:private ^js override-context
  (mf/create-context nil))

(defn- make-level
  "Returns a component that renders `replacement` with core's props and
  tells it, through the context, its variant and what `next*` renders."
  [replacement variant next]
  (fn [props]
    (react/createElement (.-Provider override-context)
                         #js {:value #js {:props props :next next :variant variant}}
                         (react/createElement replacement props))))

(defn- chain-component
  [overrides core active]
  (reduce (fn [next [id replacement]]
            (if-let [variant (get active id)]
              (make-level replacement variant next)
              next))
          core
          (rseq overrides)))

(def ^:private user-experiments-ref
  (l/derived get-user-experiments st/state))

(defn override-component
  "Returns the dispatcher component of an overridden component: it
  renders the version the user's active experiments select, with the
  props it receives, unchanged."
  [display-name overrides core]
  (let [chains (atom {})
        get-version
        (fn [active]
          (let [key (get-active-key overrides active)]
            (if (empty? key)
              core
              (or (get @chains key)
                  (let [version (chain-component overrides core active)]
                    (swap! chains assoc key version)
                    version)))))

        dispatcher
        (fn [props]
          (let [active (resolve-active-experiments (mf/deref user-experiments-ref))]
            (react/createElement (get-version active) props)))]
    (set! (.-displayName dispatcher) display-name)
    dispatcher))

(mf/defc next*
  "Inside a component replacement, renders the next version of the
  component (another experiment's, or core's) with core's props. Props
  given to `next*` take the place of core's props with the same name."
  [props]
  (let [context (mf/use-ctx override-context)]
    (react/createElement (.-next ^js context)
                         (js/Object.assign #js {} (.-props ^js context) props))))

(defn use-variant
  "Inside a component replacement, returns the variant the user chose
  for its experiment."
  []
  (some-> ^js (mf/use-ctx override-context) .-variant))
