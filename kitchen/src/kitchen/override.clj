;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.override
  "Overrides: an experiment replaces a whole top-level form of core.

  In the woven copy of the core file, the form is renamed to
  `<name>--core` and a dispatcher takes its name. The dispatcher calls
  `app.kitchen.runtime`, which picks the version of the active
  experiments, chained in registry order, or core's.

      (declare header-options)

      (mf/defc header-options--core ...)        ; core's form, renamed

      (def ^:private header-options--overrides
        [[:viewer-board-link exp.viewer-board-link.viewer/header-options]])

      (def header-options
        (app.kitchen.runtime/override-component
         \"header-options\" header-options--overrides header-options--core))

  Functions and events (`defn`, `defn-`) get a function dispatcher;
  components (`mf/defc`) get a component one. A component name ending
  in `*` keeps it at the end (`header--core*`), since rumext decides
  the props style from it."
  (:require
   [clojure.string :as str]
   [rewrite-clj.node :as n]
   [rewrite-clj.parser :as p]
   [rewrite-clj.zip :as z])
  (:import
   java.security.MessageDigest))

(def ^:private kinds
  "Top-level forms an override can replace, by kind."
  {'defn    :function
   'defn-   :function
   'mf/defc :component})

(def ^:private other-definitions
  "Top-level definitions an override can't replace."
  #{'def 'defonce 'defmulti 'defmacro 'mf/fnc})

(defn get-kind
  "Returns the kind of override that can replace a top-level form whose
  head is the symbol `head`: `:function`, `:component`, or nil when
  none can."
  [head]
  (get kinds head))

(defn- get-head
  [zloc]
  (when (= :list (z/tag zloc))
    (when-let [head (z/down zloc)]
      (when (= :token (z/tag head))
        (let [value (z/sexpr head)]
          (when (symbol? value)
            value))))))

(defn- get-name-loc
  "Returns the location of the defined name in a definition form,
  looking inside its metadata, as in `(defn ^:private name ...)`."
  [zloc]
  (let [name-loc (-> zloc z/down z/right)]
    (if (= :meta (some-> name-loc z/tag))
      (-> name-loc z/down z/rightmost)
      name-loc)))

(defn- defines?
  [zloc var-name]
  (let [head (get-head zloc)]
    (and (or (contains? kinds head) (contains? other-definitions head))
         (some-> (get-name-loc zloc) z/sexpr str (= var-name)))))

(defn- find-form
  [zloc var-name]
  (->> (iterate z/right zloc)
       (take-while some?)
       (filter #(defines? % var-name))
       (first)))

(defn- sha-256
  [^String text]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes text "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) digest))))

(defn get-source-hash
  "Returns the hash an override records for a form whose source, as
  written, is `text`: its SHA-256, in hexadecimal. Rust items are
  hashed the same way."
  [text]
  (sha-256 text))

(defn inspect
  "Returns `{:kind :hash}` for the top-level form that defines
  `var-name` in `text`, or nil when there is none. `kind` is
  `:function`, `:component`, or nil for a definition overrides can't
  replace; `hash` is the SHA-256 of the form's source, as written."
  [text var-name]
  (when-let [zloc (find-form (z/of-string text) var-name)]
    {:kind (get kinds (get-head zloc))
     :hash (sha-256 (z/string zloc))}))

(defn get-source
  "Returns the source of the top-level form that defines `var-name` in
  `text`, as written, or nil when there is none. Any definition counts,
  `def` included."
  [text var-name]
  (some-> (find-form (z/of-string text) var-name) (z/string)))

(defn- get-base-name
  [var-name]
  (str/replace var-name #"\*$" ""))

(defn get-core-name
  "Returns the name core's form takes in the woven tree."
  [var-name]
  (str (get-base-name var-name) "--core" (when (str/ends-with? var-name "*") "*")))

(defn- get-overrides-name
  [var-name]
  (str (get-base-name var-name) "--overrides" (when (str/ends-with? var-name "*") "*")))

(defn- get-local-name
  "Returns the name of `replacement` when it is defined in `ns-name`, the
  core namespace itself, as a fragment's definitions are (see
  `kitchen.fragment`), or nil."
  [ns-name replacement]
  (let [sym (symbol replacement)]
    (when (= ns-name (namespace sym))
      (name sym))))

(defn- generate-overrides
  "A replacement in the core namespace itself is defined later in the
  file, so the vector holds its var, read when the dispatcher runs."
  [ns-name var-name overrides]
  (str "(def ^:private " (get-overrides-name var-name) "\n"
       "  [" (str/join "\n   " (map (fn [[id replacement]]
                                      (str "[" (keyword id) " "
                                           (if-let [local (get-local-name ns-name replacement)]
                                             (str "(var " local ")")
                                             replacement)
                                           "]"))
                                    overrides))
       "])"))

(def frontend-runtime
  "The runtime dispatchers in the frontend's `.cljs` files call: it
  handles components and functions."
  "app.kitchen.runtime")

(def common-runtime
  "The runtime every other dispatcher calls: functions only. Common's
  `.cljs` files load in the exporter too, which has no frontend
  runtime."
  "app.common.kitchen.runtime")

(defn get-runtime
  "Returns the runtime namespace for a core file at `path`."
  [path]
  (if (and (str/starts-with? path "frontend/") (str/ends-with? path ".cljs"))
    frontend-runtime
    common-runtime))

(defn- generate-dispatcher
  [var-name kind runtime]
  (case kind
    :function
    (str "(defn " var-name "\n"
         "  [& args]\n"
         "  (" runtime "/call-override " (get-overrides-name var-name)
         " " (get-core-name var-name) " args))")

    :component
    (str "(def " var-name "\n"
         "  (app.kitchen.runtime/override-component " (pr-str var-name)
         " " (get-overrides-name var-name) " " (get-core-name var-name) "))")))

(defn- parse-form
  [text]
  (p/parse-string text))

(declare find-ns-form)

(defn- get-ns-name
  [text]
  (some-> (find-ns-form (z/of-string text)) z/down z/right z/sexpr str))

(defn- rewrite-form
  [runtime text {:keys [name kind overrides]}]
  (let [ns-name  (get-ns-name text)
        declared (cons name (keep (fn [[_ replacement]] (get-local-name ns-name replacement)) overrides))
        zloc     (find-form (z/of-string text) name)
        zloc     (z/up (z/replace (get-name-loc zloc) (n/token-node (symbol (get-core-name name)))))
        zloc     (if (= :meta (z/tag zloc)) (z/up zloc) zloc)]
    (-> zloc
        (z/insert-left* (parse-form (str "(declare " (str/join " " declared) ")")))
        (z/insert-left* (n/newlines 2))
        (z/insert-right* (parse-form (generate-dispatcher name kind runtime)))
        (z/insert-right* (n/newlines 2))
        (z/insert-right* (parse-form (generate-overrides ns-name name overrides)))
        (z/insert-right* (n/newlines 2))
        (z/root-string))))

(defn- find-ns-form
  [zloc]
  (->> (iterate z/right zloc)
       (take-while some?)
       (filter #(= 'ns (get-head %)))
       (first)))

(defn- find-require
  [ns-loc]
  (->> (iterate z/right (z/down ns-loc))
       (take-while some?)
       (filter #(and (= :list (z/tag %))
                     (= :require (some-> % z/down z/sexpr))))
       (first)))

(defn- get-required-name
  "Returns the namespace a `:require` entry names, or nil for a string
  entry (a JS module), which sorts before every namespace."
  [loc]
  (let [entry (z/sexpr loc)
        name  (if (vector? entry) (first entry) entry)]
    (when (symbol? name)
      (str name))))

(defn- get-require-indent
  "Returns the column, from 0, of the first entry of the `:require` list
  at `req-loc`, or 3, the usual one, when it has none."
  [req-loc]
  (if-let [entry (z/right (z/down req-loc))]
    (dec (second (z/position entry)))
    3))

(defn insert-entry
  "Adds the node `entry`, which names `ns-name`, to the `ns` clause at
  `req-loc`, as `(:require ...)`, before the first entry that sorts
  after it, as core's linter and formatter expect, with the indentation
  of the clause's first entry."
  [req-loc entry ns-name]
  (let [indent (get-require-indent req-loc)]
    (loop [loc (z/right (z/down req-loc))]
      (cond
        (nil? loc)
        (-> req-loc
            (z/append-child* (n/newlines 1))
            (z/append-child* (n/spaces indent))
            (z/append-child* entry))

        (when-let [name (get-required-name loc)]
          (pos? (compare name ns-name)))
        (-> loc
            (z/insert-left* entry)
            (z/insert-left* (n/newlines 1))
            (z/insert-left* (n/spaces indent))
            (z/up))

        :else
        (recur (z/right loc))))))

(defn- insert-require
  [req-loc ns-name]
  (insert-entry req-loc (n/vector-node [(n/token-node (symbol ns-name))]) ns-name))

(defn add-requires
  "Returns `text`, a namespace's source, requiring `namespaces` too."
  [text namespaces]
  (let [ns-loc  (find-ns-form (z/of-string text {:track-position? true}))
        req-loc (or (find-require ns-loc)
                    (-> ns-loc
                        (z/append-child* (n/newlines 1))
                        (z/append-child* (n/spaces 2))
                        (z/append-child* (n/list-node [(n/keyword-node :require)]))
                        (z/down)
                        (z/rightmost)))]
    (z/root-string (reduce insert-require req-loc namespaces))))

(defn apply-overrides
  "Rewrites the source `text` of a core namespace so each of `targets`
  dispatches to its overrides, and requires `runtime` and the
  replacement namespaces. Each target is `{:name :kind :overrides}`,
  with `overrides` as `[experiment-id replacement]` pairs in registry
  order and `replacement` a qualified name. `runtime` is the namespace
  the dispatchers call (see `get-runtime`)."
  ([text targets]
   (apply-overrides text targets frontend-runtime))
  ([text targets runtime]
   (let [own        (get-ns-name text)
         namespaces (->> targets
                         (mapcat :overrides)
                         (map (fn [[_ replacement]] (namespace (symbol replacement))))
                         (remove #{own})
                         (distinct)
                         (cons runtime))]
     (add-requires (reduce (partial rewrite-form runtime) text targets) namespaces))))

;; ---- Definitions Kitchen extends

(defn- private-def?
  [zloc]
  (let [name-loc (-> zloc z/down z/right)]
    (and (= :meta (z/tag name-loc))
         (contains? #{:private {:private true}} (-> name-loc z/down z/sexpr)))))

(def ^:private extendable
  "Heads of the forms Kitchen can extend."
  #{'def 'defn 'defn-})

(defn- refers-to?
  "Whether the form at `zloc` holds the symbol `name`."
  [zloc name]
  (let [sym (symbol name)]
    (some #(and (= :token (n/tag %)) (= sym (n/sexpr %)))
          (tree-seq n/inner? n/children (z/node zloc)))))

(defn- get-base-extended-name
  "Returns the name the definition `name` an open set extends takes in
  `text`: its core name, or, when an experiment overrides it and its
  core name holds core's form already, `<name>--base`, the dispatcher."
  [text name]
  (let [core (get-core-name name)]
    (if (find-form (z/of-string text) core)
      (str (get-base-name name) "--base" (when (str/ends-with? name "*") "*"))
      core)))

(defn- extend-form
  "Renames the definition `name` of `text` (see `get-base-extended-name`)
  and defines `name` after it. A core function that calls itself by
  name, as a function of several arities does, gets `name` declared
  before it."
  [text {:keys [name extend]}]
  (let [core     (get-base-extended-name text name)
        zloc     (find-form (z/of-string text) name)
        head     (some-> zloc get-head)
        _        (when-not (contains? extendable head)
                   (throw (ex-info (str "core has no (def " name " ...) or (defn " name " ...) to extend")
                                   {:name name})))
        private  (or (= 'defn- head) (private-def? zloc))
        zloc     (z/up (z/replace (get-name-loc zloc) (n/token-node (symbol core))))
        zloc     (if (= :meta (z/tag zloc)) (z/up zloc) zloc)
        zloc     (cond-> zloc
                   (refers-to? zloc name)
                   (-> (z/insert-left* (parse-form (str "(declare " name ")")))
                       (z/insert-left* (n/newlines 2))))]
    (-> zloc
        (z/insert-right* (parse-form (str "(def " (when private "^:private ") name "\n"
                                          "  (" (str/replace extend "%" core) "))")))
        (z/insert-right* (n/newlines 2))
        (z/root-string))))

(defn- get-params-count
  "Returns how many arguments the vector at `zloc` names, or nil when it
  isn't a vector or takes any number of them."
  [zloc]
  (when (= :vector (some-> zloc z/tag))
    (let [params (z/sexpr zloc)]
      (when-not (some #{'&} params)
        (count params)))))

(defn- get-dispatch-arity
  "Returns how many arguments the dispatch function of `(defmulti name
  (fn [...] ...))` in `text` takes; nil when there is no such defmulti
  or its dispatch isn't a literal `fn` of fixed arity."
  [text name]
  (some->> (iterate z/right (z/of-string text))
           (take-while some?)
           (filter #(and (= 'defmulti (get-head %))
                         (= (symbol name) (some-> % z/down z/right z/sexpr))))
           (first)
           (z/down) (z/right) (z/right)
           ((fn [dispatch]
              (when (= 'fn (get-head dispatch))
                (-> dispatch z/down z/right get-params-count))))))

(defn- check-appended-form
  "Throws when `form`, a `(defmethod name dispatch-value [...] ...)` to
  append to `text`, takes a number of arguments other than its core
  defmulti dispatches on: core changed the multimethod Kitchen adds to."
  [text form]
  (let [zloc (z/of-string form)]
    (when (= 'defmethod (get-head zloc))
      (let [name   (-> zloc z/down z/right z/sexpr str)
            method (-> zloc z/down z/right z/right z/right get-params-count)
            core   (get-dispatch-arity text name)]
        (when (and method core (not= method core))
          (throw (ex-info (str "core's " name " dispatches on " core " arguments, but the "
                               "method Kitchen appends to it takes " method)
                          {:name name :core core :method method})))))))

(defn extend-definitions
  "Rewrites the source `text` of a core namespace so each `(def name
  ...)` or `(defn name ...)` in `definitions` becomes `name--core`, and
  `name` the value of its `extend` expression, where `%` stands for the
  core value or function. Appends
  the `forms` (source strings) at the end and requires `namespaces`.
  Throws when a definition is missing, or when an appended `defmethod`
  takes a number of arguments other than its core defmulti dispatches
  on: core changed what Kitchen extends."
  [text definitions forms namespaces]
  (run! #(check-appended-form text %) forms)
  (let [text (reduce extend-form text definitions)
        text (if (seq forms)
               (str (str/trimr text) "\n\n" (str/join "\n\n" forms) "\n")
               text)]
    (add-requires text namespaces)))
