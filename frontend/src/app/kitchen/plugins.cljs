;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.kitchen.plugins
  "The plugin API of Kitchen experiments: the `experiments` member of the
  plugin context, which `penpot.experiments` forwards, and of shape
  proxies. Each holds one property per installed experiment with a
  plugin contribution, named by its id in camel case
  (`notes-in-plugins` gives `notesInPlugins`).

  A plugin contribution is a map with `:context`, a function from the
  plugin id to the experiment's object on the context, and `:shape`, a
  function from the plugin, file, page and shape ids to its object on a
  shape. Reading an experiment's property while the experiment isn't
  active for the open file throws.

  In woven builds the weaver extends `app.plugins.api/create-context`
  and `app.plugins.shape/shape-proxy` with these functions. Core
  doesn't load this namespace."
  (:require
   [app.kitchen.runtime :as kr]
   [app.util.object :as obj]
   [cuerdas.core :as str]))

(defn get-property-name
  "Returns the name of the experiment's property: its id in camel case."
  [experiment]
  (str/camel (name experiment)))

(defn- check-active
  [experiment]
  (when-not (contains? (kr/get-active-experiments) experiment)
    (throw (js/Error. (str "Experiment " (name experiment) " is not active for this file")))))

(defn make-experiments
  "Returns the object that holds, for each of `contributions` with `key`
  in its plugin section, a property whose value is the result of
  calling that function with `args`. Reading a property checks that its
  experiment is active."
  [contributions key args]
  (let [result #js {}]
    (doseq [{:keys [experiment plugin]} contributions
            :let [make (get plugin key)]
            :when (some? make)]
      (js/Object.defineProperty
       result
       (get-property-name experiment)
       #js {:enumerable true
            :get (fn []
                   (check-active experiment)
                   (apply make args))}))
    result))

(defn- add-experiments
  "Adds the `experiments` member to `target`, unless it has it: core's
  shorter `shape-proxy` arities call the longer one by name, which is
  the extended version too."
  [^js target contributions key args]
  (when-not (.hasOwnProperty target "experiments")
    (obj/add-properties!
     target
     {:name "experiments"
      :enumerable true
      :get (fn [] (make-experiments contributions key args))}))
  target)

(defn extend-create-context
  "Returns `create-context` with an `experiments` member on the context
  it builds, when an experiment in `contributions` has a context API."
  [create-context contributions]
  (if (some #(get-in % [:plugin :context]) contributions)
    (fn [plugin-id]
      (add-experiments (create-context plugin-id) contributions :context [plugin-id]))
    create-context))

(defn extend-shape-proxy
  "Returns `shape-proxy` with an `experiments` member on each proxy it
  builds, when an experiment in `contributions` has a shape API."
  [shape-proxy contributions]
  (if (some #(get-in % [:plugin :shape]) contributions)
    (fn [& args]
      (let [^js proxy (apply shape-proxy args)]
        (add-experiments proxy contributions :shape
                         [(obj/get proxy "$plugin")
                          (obj/get proxy "$file")
                          (obj/get proxy "$page")
                          (obj/get proxy "$id")])))
    shape-proxy))
