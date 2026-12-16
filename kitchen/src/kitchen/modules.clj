;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.modules
  "Lazy frontend modules of an experiment's own (`frontend.modules`).

  Each becomes a module of the frontend's `main` build, named
  `exp-<id>-<name>`, so its code loads only when the experiment asks for
  it, through `app.util.modules/load`. The woven `shadow-cljs.edn` gets
  the modules added to the build's `:modules` map; the rest of the file,
  with its reader tags and comments, stays as written."
  (:require
   [clojure.string :as str]
   [rewrite-clj.node :as n]
   [rewrite-clj.parser :as p]
   [rewrite-clj.zip :as z]))

(def shadow-path
  "frontend/shadow-cljs.edn")

(defn get-module-name
  "Returns the name of the shadow-cljs module `module-name` of the
  experiment `id`."
  [id module-name]
  (str "exp-" id "-" module-name))

(defn- find-key
  "Moves to the value of `k` in the map at `zloc`, or nil."
  [zloc k]
  (loop [child (z/down zloc)]
    (cond
      (nil? child)              nil
      (= k (z/sexpr child))     (z/right child)
      :else                     (recur (some-> child z/right z/right)))))

(defn- find-modules
  "Moves to the `:modules` map of the `main` build of the
  `shadow-cljs.edn` text, or nil."
  [text]
  (some-> (z/of-node (p/parse-string-all text))
          (z/find z/next z/map?)
          (find-key :builds)
          (find-key :main)
          (find-key :modules)))

(defn get-core-modules
  "Returns the names of the modules of the `main` build of the
  `shadow-cljs.edn` text, as strings."
  [text]
  (if-let [modules (find-modules text)]
    (loop [child (z/down modules) names []]
      (if (nil? child)
        names
        (recur (some-> child z/right z/right) (conj names (name (z/sexpr child))))))
    []))

(defn- get-depends-on
  [id core-modules own {:keys [depends-on]}]
  (if (empty? depends-on)
    #{:shared}
    (into (sorted-set)
          (map (fn [module]
                 (keyword (if (and (contains? own module) (not (contains? core-modules module)))
                            (get-module-name id module)
                            module))))
          depends-on)))

(defn get-problems
  "Returns the problems of the `modules` of the experiment `id`:
  `core-modules` are the names of core's modules, and `has-namespace`
  tells whether the experiment has a source file for a namespace."
  [id modules core-modules has-namespace]
  (let [names  (map :name modules)
        own    (set names)
        prefix (str "exp." id ".")
        core   (set core-modules)]
    (concat
     (when (not= (count names) (count (distinct names)))
       ["frontend.modules names must be unique"])
     (for [{:keys [name entries depends-on]} modules
           problem (concat
                    (when (empty? entries)
                      [(str "frontend.modules " name ": it needs at least one entry")])
                    (for [entry entries
                          :when (not (str/starts-with? entry prefix))]
                      (str "frontend.modules " name ": the entry " entry " must start with " prefix))
                    (for [entry entries
                          :when (and (str/starts-with? entry prefix) (not (has-namespace entry)))]
                      (str "frontend.modules " name ": the entry " entry " has no source file"))
                    (for [module depends-on
                          :when (not (or (contains? core module) (contains? own module)))]
                      (str "frontend.modules " name ": it depends on " module ", which is neither one of core's modules nor one of its own"))
                    (when (contains? (set depends-on) name)
                      [(str "frontend.modules " name ": it depends on itself")]))]
       problem))))

(defn- get-module-node
  [id core-modules own module]
  (n/coerce {:entries    (mapv symbol (:entries module))
             :depends-on (get-depends-on id core-modules own module)}))

(defn add-modules
  "Returns the `shadow-cljs.edn` text with the `modules` of each
  `[id modules]` pair in `experiments` added to the `main` build."
  [text experiments]
  (let [core-modules (set (get-core-modules text))
        additions    (for [[id modules] experiments
                           :let [own (set (map :name modules))]
                           module modules]
                       [(keyword (get-module-name id (:name module)))
                        (get-module-node id core-modules own module)])]
    (if (empty? additions)
      text
      (-> (reduce (fn [zloc [k node]]
                    (-> zloc
                        (z/append-child* (n/newlines 1))
                        (z/append-child* (n/spaces 4))
                        (z/append-child k)
                        (z/append-child* (n/newlines 1))
                        (z/append-child* (n/spaces 4))
                        (z/append-child node)))
                  (find-modules text)
                  additions)
          (z/root-string)))))
