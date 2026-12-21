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
  `use-variant`.

  The root element carries a `kitchen-<id>` class for each active
  experiment: an experiment's stylesheets that change core's styles
  apply under it."
  (:require
   ["react" :as react]
   [app.common.data.macros :as dm]
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
   [app.common.kitchen.runtime :as common]
   [app.main.store :as st]
   [cuerdas.core :as str]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(defn- get-input
  "Returns what the active set comes from: the user's experiments, the
  Kitchen data of the open file and the experiments the kill switch
  turns off."
  [state]
  [(dm/get-in state [:profile :props :experiments])
   (dm/get-in state [:files (:current-file-id state) :kitchen])
   (dm/get-in state [:kitchen :status :disabled])])

(defonce ^:private last-active
  ;; The installed list, the input and the active set computed from
  ;; them, so dispatchers recompute it only when one of them changes.
  (volatile! [nil nil {}]))

(defn- resolve-active-experiments
  [input]
  (let [installed                 installed/experiments
        [installed* input* output] @last-active]
    (if (and (identical? installed* installed)
             (= input* input))
      output
      (let [[user file disabled] input
            output (kitchen/get-active-experiments installed {:user user
                                                              :file file
                                                              :disabled disabled})]
        (vreset! last-active [installed input output])
        output))))

(defn get-state-active-experiments
  "Returns the active set `state` gives: the user's experiments and
  those the open file requires."
  [state]
  (resolve-active-experiments (get-input state)))

(defonce ^:private fixed
  ;; The active set of a page or worker without a user, when set
  (volatile! nil))

(def ^:private root-class-prefix "kitchen-")

(defn get-root-classes
  "Returns the classes the root element carries for `active`, a map
  from experiment id to variant id: `kitchen-<id>` for each experiment
  in it."
  [active]
  (into #{} (map #(str root-class-prefix (name %))) (keys active)))

(defn update-root-classes
  "Makes the Kitchen classes of `element` those `active` gives (see
  `get-root-classes`), leaving its other classes alone."
  [^js element active]
  (let [classes (.-classList element)
        wanted  (get-root-classes active)]
    (doseq [class (vec (array-seq classes))
            :when (and (str/starts-with? class root-class-prefix)
                       (not (contains? wanted class)))]
      (.remove classes class))
    (doseq [class wanted]
      (.add classes class))))

(defonce ^:private last-root-active
  ;; The active set the root element's classes show
  (volatile! nil))

(defn- sync-root-classes
  "Gives the document's root element the classes of `active`. A worker
  has no document."
  [active]
  (when (and (exists? js/document)
             (not= active @last-root-active))
    (vreset! last-root-active active)
    (update-root-classes (.-documentElement js/document) active)))

(defn use-experiments
  "Makes `active`, a map from experiment id to variant id, the active
  set, in place of the one the state gives. For the render page and the
  thumbnail worker, which render a file without a user: the backend
  gives them the file's own set. With nil, the state gives it again."
  [active]
  (vreset! fixed active)
  (sync-root-classes (or active (resolve-active-experiments (get-input @st/state)))))

(when (exists? js/document)
  (add-watch st/state ::root-classes
             (fn [_ _ _ state]
               (sync-root-classes (or @fixed (resolve-active-experiments (get-input state)))))))

(defn get-active-experiments
  "Returns the map from experiment id to variant id with the installed
  experiments the user turned on and those the open file requires."
  []
  (or @fixed
      (resolve-active-experiments (get-input @st/state))))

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

;; Overrides of common functions dispatch through the common runtime;
;; in the frontend it reads the same active set.
(common/set-source get-active-experiments)

(defn call-override
  "Calls the version of an overridden function or event the user's
  active experiments select, with `args`."
  [overrides core args]
  (common/call-override overrides core args))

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
                         ;; a replacement in core's own namespace (a
                         ;; fragment's) comes as its var
                         (react/createElement (if (var? replacement) @replacement replacement) props))))

(defn- chain-component
  [overrides core active]
  (reduce (fn [next [id replacement]]
            (if-let [variant (get active id)]
              (make-level replacement variant next)
              next))
          core
          (rseq overrides)))

(def ^:private input-ref
  (l/derived get-input st/state =))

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
          (let [input  (mf/deref input-ref)
                active (or @fixed (resolve-active-experiments input))]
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
