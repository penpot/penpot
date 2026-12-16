;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.survey
  "Compares two commits of a branch made on core, to see what porting
  it to an experiment takes.

  It lists the files the branch adds, deletes and changes. In each
  changed Clojure file it compares the top-level forms, and in each
  changed Rust file of the renderer the items, by name. Every changed
  definition gets a verdict:

  - `:override`: an override can replace it (`defn`, `defn-`,
    `mf/defc`, a Rust function or method);
  - `:not-overridable`: it changed, but no override can replace it
    (a `def`, a `defmulti`, a struct, a macro call...);
  - `:requires`: the `ns` form changed. An override brings its own
    requires, so this only matters for what the branch adds to the file;
  - `:added` and `:removed`: the branch adds it to, or takes it from, a
    core file.

  Forms that aren't definitions are named by their head and their
  second element when it is a symbol or a keyword, as in
  `(sm/register! ::x ...)` or `(dm/export cfh/get-parent)`, and by their
  place among the file's forms with that head otherwise, as in
  `comment#2`. A `defmethod` is named by its multimethod and dispatch
  value."
  (:require
   [clojure.string :as str]
   [kitchen.override :as override]
   [kitchen.rust :as rust]
   [kitchen.source :as source]
   [rewrite-clj.zip :as z]))

(def small-change
  "The most changed lines a change counts as small."
  5)

(defn- clojure-file?
  [path]
  (some? (re-find #"\.clj[cs]?$" path)))

(defn- rust-file?
  [path]
  (and (str/starts-with? path rust/src-root) (str/ends-with? path ".rs")))

;; ---- Clojure forms

(defn- get-symbol
  "Returns the symbol at `zloc`, looking inside metadata, or nil."
  [zloc]
  (let [zloc (if (= :meta (some-> zloc z/tag)) (z/rightmost (z/down zloc)) zloc)]
    (when (= :token (some-> zloc z/tag))
      (let [value (z/sexpr zloc)]
        (when (symbol? value) value)))))

(defn- get-head
  [zloc]
  (when (= :list (z/tag zloc))
    (get-symbol (z/down zloc))))

(defn- definition-head?
  [head]
  (let [base (name head)]
    (or (str/starts-with? base "def") (= head 'mf/fnc))))

(defn- get-base-name
  "Returns the name a form gets before telling apart repeated ones."
  [zloc]
  (let [head   (get-head zloc)
        second (some-> zloc z/down z/right)]
    (cond
      (nil? head)
      (str (name (z/tag zloc)))

      (= head 'ns)
      "ns"

      (= head 'defmethod)
      (str (some-> second z/string) " " (some-> second z/right z/string))

      (and (definition-head? head) (some? (get-symbol second)))
      (str (get-symbol second))

      (and (not= head 'comment) (= :token (some-> second z/tag)))
      (str head " " (z/string second))

      :else
      (str head))))

(defn get-forms
  "Returns the top-level forms of a Clojure source `text`, in file
  order: maps with `:name`, `:head` (a symbol, or nil), `:kind` (what
  override can replace it, or nil), `:start` and `:end` lines and
  `:source`. Forms that aren't definitions, and repeated names, get
  `#2`, `#3`... after their name in file order; the first keeps it,
  except for forms that aren't definitions, which all count from `#1`."
  [text]
  (loop [zloc   (z/of-string text {:track-position? true})
         counts {}
         forms  []]
    (if (or (nil? zloc) (z/end? zloc) (nil? (z/node zloc)))
      forms
      (let [head       (get-head zloc)
            base       (get-base-name zloc)
            definition (or (= base "ns")
                           (and (some? head)
                                (or (definition-head? head)
                                    (str/includes? base " "))))
            count      (inc (get counts base 0))
            form-name  (cond
                         (not definition) (str base "#" count)
                         (= count 1)      base
                         :else            (str base "#" count))
            [[start] [end]] (z/position-span zloc)
            form       {:name   form-name
                        :head   head
                        :kind   (override/get-kind head)
                        :start  start
                        :end    end
                        :source (z/string zloc)}]
        (recur (z/right zloc) (assoc counts base count) (conj forms form))))))

;; ---- Comparing

(defn count-changed-lines
  "Returns how many lines a line diff of `before` and `after` adds and
  deletes, together."
  [before after]
  (let [a (str/split-lines before)
        b (str/split-lines after)
        n (count a)
        m (count b)
        ;; lengths of the longest common subsequence, row by row
        prev (int-array (inc m))
        curr (int-array (inc m))]
    (loop [i 1 prev prev curr curr]
      (if (> i n)
        (- (+ n m) (* 2 (aget ^ints prev m)))
        (do
          (dotimes [k (inc m)] (aset ^ints curr k 0))
          (loop [j 1]
            (when (<= j m)
              (aset ^ints curr j
                    (int (if (= (nth a (dec i)) (nth b (dec j)))
                           (inc (aget ^ints prev (dec j)))
                           (max (aget ^ints prev j) (aget ^ints curr (dec j))))))
              (recur (inc j))))
          (recur (inc i) curr prev))))))

(defn- get-verdict
  [{:keys [name overridable]} status]
  (cond
    (not= :changed status) status
    (= "ns" name)          :requires
    overridable            :override
    :else                  :not-overridable))

(defn compare-definitions
  "Compares two lists of definitions, each a map with `:name`,
  `:source` and `:overridable` (whether an override can replace it),
  matched by name. Returns the ones added, removed or changed, in the
  order of `after` and then the removed ones, as maps with `:name`,
  `:status` (`:added`, `:removed` or `:changed`), `:verdict`,
  `:changed-lines` and `:lines` (its length after the change, or
  before it when removed), plus `:kind` as given."
  [before after]
  (let [old     (into {} (map (juxt :name identity)) before)
        names   (set (map :name after))
        entry   (fn [{:keys [source] :as definition} status changed]
                  {:name          (:name definition)
                   :kind          (:kind definition)
                   :status        status
                   :verdict       (get-verdict definition status)
                   :changed-lines changed
                   :lines         (count (str/split-lines source))})
        changed (keep (fn [{:keys [name source] :as definition}]
                        (if-let [previous (get old name)]
                          (when (not= source (:source previous))
                            (entry definition :changed
                                   (count-changed-lines (:source previous) source)))
                          (entry definition :added
                                 (count (str/split-lines source)))))
                      after)
        removed (keep (fn [{:keys [name source] :as definition}]
                        (when-not (contains? names name)
                          (entry definition :removed
                                 (count (str/split-lines source)))))
                      before)]
    (vec (concat changed removed))))

(defn- clojure-definitions
  [text]
  (mapv (fn [{:keys [head kind] :as form}]
          (assoc form
                 :kind (cond
                         (some? kind) (name kind)
                         (some? head) (str head)
                         :else        "other")
                 :overridable (some? kind)))
        (get-forms text)))

(def ^:private overridable-items
  #{"fn" "method" "trait-method"})

(defn- rust-definitions
  [items]
  (mapv (fn [{:keys [item kind] :as entry}]
          (assoc entry :name item :overridable (contains? overridable-items kind)))
        items))

;; ---- Git

(defn- get-changes
  "Returns the files that differ between `from` and `to`, as maps with
  `:path`, `:status` (`:added`, `:deleted` or `:modified`), `:added`
  and `:deleted` lines (nil for binary files)."
  [dir from to]
  (let [statuses (->> (source/run-git dir "diff" "--no-renames" "--name-status" from to)
                      (str/split-lines)
                      (remove str/blank?)
                      (map #(str/split % #"\t"))
                      (into {} (map (fn [[status path]] [path status]))))
        numbers  (->> (source/run-git dir "diff" "--no-renames" "--numstat" from to)
                      (str/split-lines)
                      (remove str/blank?)
                      (map #(str/split % #"\t"))
                      (into {} (map (fn [[added deleted path]]
                                      [path [(parse-long added) (parse-long deleted)]]))))]
    (->> statuses
         (map (fn [[path status]]
                (let [[added deleted] (get numbers path)]
                  {:path    path
                   :status  (case (subs status 0 1)
                              "A" :added
                              "D" :deleted
                              :modified)
                   :added   added
                   :deleted deleted})))
         (sort-by :path)
         (vec))))

(defn- read-texts
  [dir commit paths]
  (if (empty? paths)
    {}
    (into {}
          (map (fn [[path data]]
                 [path (if (bytes? data) (String. ^bytes data "UTF-8") "")]))
          (source/get-files dir commit paths))))

;; ---- Survey

(defn- survey-clojure
  [path before after]
  (try
    {:definitions (compare-definitions (clojure-definitions before)
                                       (clojure-definitions after))}
    (catch Exception error
      {:problem (str path " doesn't parse: " (ex-message error))})))

(defn- survey-rust
  [modified before after]
  (let [strip   #(subs % (count rust/src-root))
        sources (fn [texts]
                  (into {} (map (fn [path] [(strip path) (get texts path)])) modified))
        old     (rust/get-items (sources before))
        new     (rust/get-items (sources after))]
    (into {}
          (map (fn [path]
                 (let [a (get old (strip path))
                       b (get new (strip path))]
                   [path (if-let [problem (or (:problem a) (:problem b))]
                           {:problem problem}
                           {:definitions (compare-definitions
                                          (rust-definitions (:items a))
                                          (rust-definitions (:items b)))})])))
          modified)))

(defn survey
  "Compares the commits `from` and `to` of the repository at `dir`.
  Returns `{:from :to :files}`, where each file is a map as
  `get-changes` returns, plus, for modified Clojure and renderer Rust
  files, `:definitions` (see `compare-definitions`) or `:problem`."
  [dir from to]
  (let [changes  (get-changes dir from to)
        modified (->> changes
                      (filter #(= :modified (:status %)))
                      (map :path)
                      (filter #(or (clojure-file? %) (rust-file? %))))
        before   (read-texts dir from modified)
        after    (read-texts dir to modified)
        rust     (survey-rust (filter rust-file? modified) before after)
        surveyed (into rust
                       (map (fn [path]
                              [path (survey-clojure path (get before path) (get after path))]))
                       (filter clojure-file? modified))]
    {:from  from
     :to    to
     :files (mapv #(merge % (get surveyed (:path %))) changes)}))

;; ---- Report

(defn- get-area
  "Returns the first two folders of a path, as in `frontend/src`."
  [path]
  (let [parts (str/split path #"/")]
    (if (> (count parts) 2)
      (str (first parts) "/" (second parts))
      (first parts))))

(defn- count-by
  [f coll]
  (into (sorted-map) (map (fn [[k v]] [k (count v)])) (group-by f coll)))

(defn get-totals
  "Returns the counts a report starts with: files by status, and
  changed definitions by verdict and size."
  [{:keys [files]}]
  (let [definitions (mapcat :definitions files)
        changed     (filter #(#{:override :not-overridable} (:verdict %)) definitions)]
    {:files       (count-by :status files)
     :definitions (count-by :verdict definitions)
     :small       (count (filter #(<= (:changed-lines %) small-change) changed))
     :large       (count (filter #(> (:changed-lines %) small-change) changed))
     :problems    (count (filter :problem files))}))

(defn- escape
  [text]
  (str/replace (str text) "|" "\\|"))

(defn- format-totals
  [result]
  (let [{:keys [files definitions small large problems]} (get-totals result)]
    (cond-> [(str "- Files: " (get files :added 0) " added, "
                  (get files :modified 0) " modified, "
                  (get files :deleted 0) " deleted.")
             (str "- Changed core definitions: "
                  (get definitions :override 0) " an override can replace, "
                  (get definitions :not-overridable 0) " no override can replace, "
                  (get definitions :requires 0) " `ns` forms; "
                  small " of them small (" small-change " lines or fewer), "
                  large " large.")
             (str "- Definitions added to core files: " (get definitions :added 0)
                  "; removed from them: " (get definitions :removed 0) ".")]
      (pos? problems)
      (conj (str "- Files that don't parse: " problems ".")))))

(defn- format-areas
  [files]
  (into ["| Area | Added | Modified | Deleted | Lines added | Lines deleted |"
         "|---|---|---|---|---|---|"]
        (map (fn [[area entries]]
               (let [statuses (count-by :status entries)]
                 (str "| " area
                      " | " (get statuses :added 0)
                      " | " (get statuses :modified 0)
                      " | " (get statuses :deleted 0)
                      " | " (reduce + (keep :added entries))
                      " | " (reduce + (keep :deleted entries)) " |"))))
        (sort-by key (group-by (comp get-area :path) files))))

(defn- format-file
  [{:keys [path added deleted definitions problem]}]
  (into ["" (str "### " path " (+" added " −" deleted ")") ""]
        (if problem
          [(str "Not surveyed: " problem)]
          (into ["| Definition | Kind | Status | Lines changed | Lines | Verdict |"
                 "|---|---|---|---|---|---|"]
                (map (fn [{:keys [kind status verdict changed-lines lines] :as definition}]
                       (str "| `" (escape (:name definition)) "` | " (escape kind)
                            " | " (name status) " | " changed-lines
                            " | " lines " | " (name verdict) " |")))
                definitions))))

(defn format-report
  "Returns a Markdown report of a survey."
  [{:keys [from to files] :as result}]
  (str/join "\n"
            (concat [(str "# Survey of " from ".." to) ""]
                    (format-totals result)
                    ["" "## Files by area" ""]
                    (format-areas files)
                    ["" "## Changed core files"]
                    (mapcat format-file (filter #(or (seq (:definitions %)) (:problem %)) files))
                    ["" "## Added files" ""]
                    (map (fn [{:keys [path added]}]
                           (str "- `" path "`" (when added (str " (" added ")"))))
                         (filter #(= :added (:status %)) files))
                    [""])))
