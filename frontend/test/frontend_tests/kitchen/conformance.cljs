;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.kitchen.conformance
  "Conformance check of the plugin API of Kitchen experiments. The
  weaver generates, for each experiment with a plugin entry, a suite
  that calls it with the experiment's id.

  The experiment's property on `penpot.experiments`, and on
  `shape.experiments` when it gives one, holds an object while the
  experiment is active, and throws an error that names it while it
  isn't."
  (:require
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as cths]
   [app.kitchen.plugins :as kp]
   [app.kitchen.registry.plugins :as registry]
   [app.kitchen.runtime :as kr]
   [app.main.store :as st]
   [app.plugins.api :as api]
   [app.plugins.shape :as shape]
   [app.util.object :as obj]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(def ^:private plugin-id
  "00000000-0000-0000-0000-000000000000")

(defn- setup
  []
  (let [file  (-> (cthf/sample-file :conformance-file :page-label :conformance-page)
                  (cths/add-sample-shape :conformance-shape))
        store (ths/setup-store file)]
    (set! st/state store)
    (set! st/stream (ptk/input-stream store))
    file))

(defn- read-property
  "Returns the experiment's property of the `experiments` member of
  `target`, with `active` the active set, or the error it throws."
  [target property active]
  (kr/use-experiments active)
  (try
    (obj/get (obj/get target "experiments") property)
    (catch :default cause
      cause)
    (finally
      (kr/use-experiments nil))))

(defn- check-target
  [label target id property]
  (t/testing label
    (t/is (some? target) "has an experiments member")
    (let [value (read-property target property {id :default})]
      (t/is (and (some? value) (not (instance? js/Error value)))
            "holds an object while the experiment is active"))
    (let [value (read-property target property {})]
      (t/is (and (instance? js/Error value)
                 (.includes (.-message ^js value) (name id)))
            "throws an error that names the experiment while it isn't"))))

(defn check-plugin-api
  "Checks the plugin API of the experiment `id` (see the namespace doc)."
  ([id] (check-plugin-api registry/contributions id))
  ([contributions id]
   (let [contribution (some #(when (= id (:experiment %)) %) contributions)
         property     (kp/get-property-name id)
         create       (kp/extend-create-context api/create-context contributions)
         proxy        (kp/extend-shape-proxy shape/shape-proxy contributions)
         file         (setup)]
     (t/is (some? contribution) (str (name id) " has a plugin contribution"))
     (when (get-in contribution [:plugin :context])
       (check-target "penpot.experiments" (create plugin-id) id property))
     (when (get-in contribution [:plugin :shape])
       (check-target "shape.experiments"
                     (proxy plugin-id (:id file) (cthf/current-page-id file) (thi/id :conformance-shape))
                     id
                     property)))))
