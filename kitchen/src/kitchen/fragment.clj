;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.fragment
  "Fragments: forms an experiment adds to a core namespace.

  An override in a namespace of its own can't reach its core
  namespace's private definitions, and can't require that namespace
  either, since the woven core namespace requires it. A fragment can:
  the experiment's `fragments/<core path>` starts with the core
  namespace's own `ns` form, holding the requires its forms need, and
  the weaver appends its forms to the woven core file, after merging
  those requires into core's `ns` form.

      ;; fragments/frontend/src/app/main/ui/viewer.cljs
      (ns app.main.ui.viewer
        (:require
         [exp.motion.main.ui.viewer.timeline :as timeline]))

      (mf/defc viewer-content--motion* ...)

  An override replaces a core form with one of the fragment's
  definitions by naming it in the core namespace, as
  `app.main.ui.viewer/viewer-content--motion*`. The fragment's
  definitions stay out of core's way: a name core's file already
  defines is refused. Only `:require`, `:require-macros` and `:import`
  may appear in the fragment's `ns` form.

  A renderer file can take a fragment too, `fragments/render-wasm/src/
  <file>.rs`, appended as it is: Rust items in the same module see its
  private fields and functions. An override's `with` names a function
  there by its module path, as `crate::render::render_shape_motion`."
  (:require
   [clojure.string :as str]
   [kitchen.override :as override]
   [rewrite-clj.node :as n]
   [rewrite-clj.zip :as z]))

(def prefix
  "The folder of an experiment's fragments, which mirrors core's tree."
  "fragments/")

(defn get-core-path
  "Returns the core file a fragment at `path` adds to, or nil when the
  path is no fragment."
  [path]
  (when (and (str/starts-with? path prefix)
             (or (re-find #"\.clj[sc]?$" path)
                 (re-find #"^render-wasm/src/.*\.rs$" (subs path (count prefix)))))
    (subs path (count prefix))))

(defn rust?
  "Whether the fragment for the core file at `path` is Rust."
  [path]
  (str/ends-with? path ".rs"))

(def ^:private clause-keys
  #{:require :require-macros :import})

(defn- find-ns-loc
  [text]
  (->> (iterate z/right (z/of-string text {:track-position? true}))
       (take-while some?)
       (filter #(and (= :list (z/tag %))
                     (= 'ns (some-> % z/down z/sexpr))))
       (first)))

(defn- get-clauses
  "Returns the clauses of the `ns` form at `ns-loc`, as locations."
  [ns-loc]
  (->> (iterate z/right (z/down ns-loc))
       (take-while some?)
       (filter #(and (= :list (z/tag %)) (keyword? (some-> % z/down z/sexpr))))))

(defn- get-entries
  "Returns the entries of a clause location, as nodes."
  [clause-loc]
  (->> (iterate z/right (z/right (z/down clause-loc)))
       (take-while some?)
       (map z/node)))

(defn- get-entry-name
  [node]
  (let [entry (n/sexpr node)]
    (str (if (sequential? entry) (first entry) entry))))

(defn- get-alias
  [node]
  (let [entry (n/sexpr node)]
    (when (vector? entry)
      (second (drop-while #(not= :as %) entry)))))

(defn get-name
  "Returns the namespace the `ns` form of `text` names, as a string."
  [text]
  (some-> (find-ns-loc text) z/down z/right z/sexpr str))

(defn get-body
  "Returns the text that follows the `ns` form of `text`."
  [text]
  (let [[_ [row col]] (z/position-span (find-ns-loc text))
        line-start     (reduce (fn [offset _] (inc (str/index-of text "\n" offset)))
                               0
                               (range (dec row)))]
    (str/triml (subs text (+ line-start (dec col))))))

(def ^:private definition-pattern
  "Heads of the forms that define a name: `def`, `defn`, `mf/defc`..."
  #"^(?:[\w.-]+/)?def[\w-]*$")

(defn get-defined-names
  "Returns the names the top-level forms of `text` define, but for
  `defmethod`, which names a multimethod defined elsewhere."
  [text]
  (into #{}
        (keep (fn [zloc]
                (when (= :list (z/tag zloc))
                  (let [head (some-> zloc z/down)]
                    (when (and head (= :token (z/tag head)))
                      (let [head (z/sexpr head)]
                        (when (and (symbol? head)
                                   (re-matches definition-pattern (str head))
                                   (not= 'defmethod head))
                          (let [name-loc (z/right (z/down zloc))
                                name-loc (if (= :meta (some-> name-loc z/tag))
                                           (z/rightmost (z/down name-loc))
                                           name-loc)
                                value    (some-> name-loc z/sexpr)]
                            (when (symbol? value)
                              (str value))))))))))
        (take-while some? (iterate z/right (z/of-string text)))))

(defn- get-aliases
  [ns-loc]
  (into {}
        (for [clause (get-clauses ns-loc)
              :when (= :require (z/sexpr (z/down clause)))
              entry (get-entries clause)
              :let  [alias (get-alias entry)]
              :when (some? alias)]
          [(str alias) (get-entry-name entry)])))

(defn get-problems
  "Returns the problems of adding the fragment `fragment` to the core
  namespace whose source is `core`, found at `path`."
  [path core fragment]
  (let [core-ns  (get-name core)
        frag-loc (find-ns-loc fragment)
        frag-ns  (some-> frag-loc z/down z/right z/sexpr str)]
    (cond
      (nil? frag-ns)
      [(str prefix path " has no ns form")]

      (not= frag-ns core-ns)
      [(str prefix path " names " frag-ns ", but " path " is " core-ns)]

      :else
      (let [core-loc     (find-ns-loc core)
            core-aliases (get-aliases core-loc)
            core-names   (get-defined-names core)]
        (concat
         (for [clause (get-clauses frag-loc)
               :let  [key (z/sexpr (z/down clause))]
               :when (not (contains? clause-keys key))]
           (str prefix path ": its ns form can't hold " key))
         (for [[alias ns-name] (get-aliases frag-loc)
               :let  [core-ns-name (get core-aliases alias)]
               :when (and (some? core-ns-name) (not= core-ns-name ns-name))]
           (str prefix path ": alias " alias " is " ns-name ", but " core-ns-name " in core"))
         (for [name (sort (get-defined-names (get-body fragment)))
               :when (contains? core-names name)]
           (str prefix path " defines " name ", which core defines")))))))

(defn- find-clause
  [ns-loc key]
  (first (filter #(= key (z/sexpr (z/down %))) (get-clauses ns-loc))))

(defn- add-clause
  "Adds the entries of `key` in `fragment` that core lacks to core's
  `ns` form."
  [core key entries]
  (let [ns-loc     (find-ns-loc core)
        existing   (set (some->> (find-clause ns-loc key) get-entries (map n/sexpr)))
        missing    (remove #(contains? existing (n/sexpr %)) entries)]
    (if (empty? missing)
      core
      (let [clause-loc (or (find-clause ns-loc key)
                           (-> ns-loc
                               (z/append-child* (n/newlines 1))
                               (z/append-child* (n/spaces 2))
                               (z/append-child* (n/list-node [(n/keyword-node key)]))
                               (z/down)
                               (z/rightmost)))]
        (z/root-string
         (reduce (fn [clause-loc node]
                   (override/insert-entry clause-loc node (get-entry-name node)))
                 clause-loc
                 missing))))))

(defn- apply-clojure-fragment
  [core fragment id]
  (let [frag-loc (find-ns-loc fragment)
        merged   (reduce (fn [core clause]
                           (add-clause core (z/sexpr (z/down clause)) (get-entries clause)))
                         core
                         (get-clauses frag-loc))]
    (str (str/trimr merged) "\n\n"
         ";; ---- Added by the experiment " id "\n\n"
         (get-body fragment)
         (when-not (str/ends-with? fragment "\n") "\n"))))

(defn- apply-rust-fragment
  [core fragment id]
  (str (str/trimr core) "\n\n"
       "// ---- Added by the experiment " id "\n\n"
       (str/trim fragment) "\n"))

(defn apply-fragment
  "Returns the core file `core`, at `path`, with the fragment `fragment`
  of the experiment `id`: a namespace gets its requires merged into
  core's `ns` form and its forms appended; a Rust file, its text
  appended."
  [path core fragment id]
  (if (rust? path)
    (apply-rust-fragment core fragment id)
    (apply-clojure-fragment core fragment id)))

(defn get-fragments
  "Returns an experiment's fragments: core path to text."
  [files]
  (into (sorted-map)
        (keep (fn [[path data]]
                (when-let [core-path (get-core-path path)]
                  [core-path (if (bytes? data) (String. ^bytes data "UTF-8") data)])))
        files))

(defn defines?
  "Whether one of the `fragments` of an experiment, for the core
  namespace `ns-name`, defines `var-name`."
  [fragments ns-name var-name]
  (some (fn [[path text]]
          (and (not (rust? path))
               (= ns-name (get-name text))
               (contains? (get-defined-names (get-body text)) var-name)))
        fragments))
