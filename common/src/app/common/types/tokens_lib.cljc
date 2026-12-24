;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.tokens-lib
  (:require
   #?(:clj [app.common.fressian :as fres])
   #?(:clj [clojure.data.json :as c.json])
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.json :as json]
   [app.common.path-names :as cpn]
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.common.time :as ct]
   [app.common.transit :as t]
   [app.common.types.objects-map :as omap]
   [app.common.types.token :as cto]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [clojure.core.protocols :as cp]
   [clojure.datafy :refer [datafy]]
   [clojure.pprint :as pp]
   [clojure.set :as set]
   [clojure.walk :as walk]
   [cuerdas.core :as str]
   [tokenscript.document.dtcg :as tsd]
   [tokenscript.document.read :as tsr]
   [tokenscript.document.write :as tsw]
   [tokenscript.processor :as tsp]))

;; === Common

(defprotocol IValidation
  (valid? [_] "check if this data structure is valid, returns true or false")
  (check [_] "check if this data structure is valid, raises exception or self"))

(defprotocol INamedItem
  "Protocol for items that have an id, a name, a description and a modified date."
  (get-id [_] "Get the id of the item.")
  (get-name [_] "Get the name of the item.")
  (get-description [_] "Get the description of the item.")
  (get-modified-at [_] "Get the description of the item.")
  (rename [_ new-name] "Change the name of the item.")
  (reid [_ new-id] "Change the id of the item.")
  (set-description [_ new-description] "Set the description of the item."))

;; Provide an implementation for nil type, so it works when functions are
;; called with nil as argument.
(extend-type nil
  INamedItem
  (get-id [_] nil)
  (get-name [_] nil)
  (get-description [_] nil)
  (get-modified-at [_] nil)
  (rename [_ _] nil)
  (reid [_ _] nil)
  (set-description [_ _] nil))

;; === Token

(defrecord Token [id name type value description modified-at]
  cp/Datafiable
  (datafy [this] (into {} this))

  INamedItem
  (get-id [_]
    id)

  (get-name [_]
    name)

  (get-description [_]
    description)

  (get-modified-at [_]
    modified-at)

  (rename [this new-name]
    (assoc this
           :name new-name
           :modified-at (ct/now)))

  (reid [this new-id]
    (assoc this
           :id new-id
           :modified-at (ct/now)))

  (set-description [this new-description]
    (assoc this
           :description new-description
           :modified-at (ct/now))))

(defmethod pp/simple-dispatch Token
  [^Token obj]
  (.write *out* "#penpot/token ")
  (pp/pprint-newline :miser)
  (pp/pprint (datafy obj)))

#?(:clj
   (do
     (defmethod print-method Token
       [^Token this ^java.io.Writer w]
       (.write w "#penpot/token ")
       (print-method (datafy this) w))

     (defmethod print-dup Token
       [^Token this ^java.io.Writer w]
       (print-method this w)))

   :cljs
   (extend-type Token
     cljs.core/IPrintWithWriter
     (-pr-writer [this writer opts]
       (-write writer "#penpot/token ")
       (-pr-writer (datafy this) writer opts))

     cljs.core/IEncodeJS
     (-clj->js [this]
       (clj->js (datafy this)))))

(defn token?
  [o]
  (instance? Token o))

(declare make-token)

(def schema:token
  [:and {:gen/gen (->> (sg/generator cto/schema:token-attrs)
                       (sg/fmap #(make-token %)))}
   (sm/required-keys cto/schema:token-attrs)
   [:fn token?]])

(def ^:private check-token-attrs
  (sm/check-fn cto/schema:token-attrs :hint "expected valid params for token"))

(def decode-token-attrs
  (sm/lazy-decoder cto/schema:token-attrs sm/json-transformer))

(def check-token
  (sm/check-fn schema:token :hint "expected valid token"))

(defn make-token
  [& {:as attrs}]
  (-> attrs
      (update :id #(or % (uuid/next)))
      (update :modified-at #(or % (ct/now)))
      (update :description d/nilv "")
      (check-token-attrs)
      (map->Token)))

(def token-separator
  "Separator used to split a token name into its path segments."
  ".")

(defn get-token-path
  [token]
  (cpn/split-path (:name token) :separator token-separator))

(defn group-by-type [tokens]
  (let [tokens' (if (or (map? tokens)
                        (d/ordered-map? tokens))
                  (vals tokens)
                  tokens)]
    (group-by :type tokens')))

(defn rename-path
  "Renames a node or token path segment with a new name.
   If token is provided, it renames a token path, otherwise it renames a node path."
  ([node new-name]
   (rename-path node nil new-name))
  ([node token new-name]
   (let [element (if token (:name token) (:path node))
         split-path (cpn/split-path element :separator token-separator)
         updated-split-element-name (assoc split-path (:depth node) new-name)
         new-element-path (cpn/join-path updated-split-element-name :separator token-separator :with-spaces? false)]
     new-element-path)))

;; === Token Set

(defprotocol ITokenSet
  ;; TODO: the tokens tree is planned to be moved to the TokensLib. So this protocol will be no
  ;; longer needed. For now, it's kept but it should only be used internally in the TokensLib.
  ;; The - suffix is to remind it.
  (add-token- [_ token] "add a token at the end of the list")
  (update-token- [_ id f] "update a token in the list")
  (delete-token- [_ id] "delete a token from the list")
  (get-token- [_ id] "get a token by its id")
  (get-token-by-name- [_ name] "get a token by its name")
  (get-tokens- [_] "return a map of tokens in the set, indexed by token-name"))

;; TODO: this structure is temporary. It's needed to be able to migrate TokensLib
;; from 1.2 to 1.3 when TokenSet datatype was changed to a deftype. This should
;; be removed after migrations are consolidated.
(defrecord TokenSetLegacy [id name description modified-at tokens])

(deftype TokenSet [id name description modified-at tokens]
  Object
  (equals [_ other]
    (and (instance? TokenSet other)
         (= id (.-id ^TokenSet other))
         (= name (.-name ^TokenSet other))
         (= description (.-description ^TokenSet other))
         (= modified-at (.-modified-at ^TokenSet other))
         (= tokens (.-tokens ^TokenSet other))))

  #?@(:cljs [cljs.core/IEquiv
             (-equiv [this other] (.equals ^TokenSet this other))])

  cp/Datafiable
  (datafy [_]
    {:id id
     :name name
     :description description
     :modified-at modified-at
     :tokens tokens})

  #?@(:clj
      [c.json/JSONWriter
       (-write [this writter options] (c.json/-write (datafy this) writter options))])

  INamedItem
  (get-id [_]
    id)

  (get-name [_]
    name)

  (get-description [_]
    description)

  (get-modified-at [_]
    modified-at)

  (rename [_ new-name]
    (TokenSet. id
               new-name
               description
               (ct/now)
               tokens))

  (reid [_ new-id]
    (TokenSet. new-id
               name
               description
               (ct/now)
               tokens))

  (set-description [_ new-description]
    (TokenSet. id
               name
               (d/nilv new-description "")
               (ct/now)
               tokens))

  ITokenSet
  (add-token- [_ token]
    (let [token (check-token token)]
      (TokenSet. id
                 name
                 description
                 (ct/now)
                 (assoc tokens (:name token) token))))

  (update-token- [this token-id f]
    (assert (uuid? token-id) "expected uuid for `token-id`")
    (if-let [token (get-token- this token-id)]
      (let [token' (f token)]
        (if (not= token token')
          (let [token' (assoc token' :modified-at (ct/now))]
            (TokenSet. id
                       name
                       description
                       (ct/now)
                       (if (= (:name token) (:name token'))
                         (assoc tokens (:name token') token')
                         (-> tokens
                             (d/oassoc-before (:name token) (:name token') token')
                             (dissoc (:name token))))))
          this))
      this))

  (delete-token- [this token-id]
    (assert (uuid? token-id) "expected uuid for `token-id`")
    (let [token (get-token- this token-id)]
      (TokenSet. id
                 name
                 description
                 (ct/now)
                 (dissoc tokens (:name token)))))

  (get-token- [_ token-id]
    (assert (uuid? token-id) "expected uuid for `token-id`")
    (some #(when (= (:id %) token-id) %) ;; TODO: this will be made in an efficient way when
          (vals tokens)))                ;;       we refactor the tokens lib internal structure

  (get-token-by-name- [_ name]
    (assert (string? name) "expected string for `name`")
    (get tokens name))

  (get-tokens- [_]
    tokens))

(defmethod pp/simple-dispatch TokenSet [^TokenSet obj]
  (.write *out* "#penpot/token-set ")
  (pp/pprint-newline :miser)
  (pp/pprint (datafy obj)))

#?(:clj
   (do
     (defmethod print-method TokenSet
       [^TokenSet this ^java.io.Writer w]
       (.write w "#penpot/token-set ")
       (print-method (datafy this) w))

     (defmethod print-dup TokenSet
       [^TokenSet this ^java.io.Writer w]
       (print-method this w)))

   :cljs
   (extend-type TokenSet
     cljs.core/IPrintWithWriter
     (-pr-writer [this writer opts]
       (-write writer "#penpot/token-set ")
       (-pr-writer (datafy this) writer opts))

     cljs.core/IEncodeJS
     (-clj->js [this]
       (clj->js (datafy this)))))

(def ^:private set-prefix "S-")

(def ^:private set-group-prefix "G-")

(def ^:private set-separator "/")

(defn get-set-path
  [token-set]
  (cpn/split-path (get-name token-set) :separator set-separator))

(defn split-set-name
  [name]
  (cpn/split-path name :separator set-separator))

(defn join-set-path [path]
  (cpn/join-path path :separator set-separator :with-spaces? false))

(defn normalize-set-name
  "Normalize a set name (ensure that there are no extra spaces, like ' group /  set' -> 'group/set').

  If `relative-to` is provided, the normalized name will preserve the same group prefix as reference name."
  ([name]
   (-> (split-set-name (str name))
       (cpn/join-path :separator set-separator :with-spaces? false)))
  ([name relative-to]
   (-> (concat (butlast (split-set-name relative-to))
               (split-set-name (str name)))
       (cpn/join-path :separator set-separator :with-spaces? false))))

(defn token-set?
  [o]
  (instance? TokenSet o))

(defn token-set-legacy?
  [o]
  (instance? TokenSetLegacy o))

(declare make-token-set)
(declare normalized-set-name?)

(def schema:token-set-name
  [:and
   :string
   [:fn #(normalized-set-name? %)]]) ;; The #() is necessary because the function is only declared, not defined

(def schema:token-set-attrs
  [:map {:title "TokenSet"}
   [:id ::sm/uuid]
   [:name schema:token-set-name]
   [:description {:optional true} :string]
   [:modified-at {:optional true} ::ct/inst]
   [:tokens {:optional true
             :gen/gen (->> (sg/map-of (sg/generator ::sm/text)
                                      (sg/generator schema:token))
                           (sg/fmap #(into (d/ordered-map) %)))}
    [:and
     [:map-of {:gen/max 5
               :decode/json (fn [v]
                              (cond
                                (d/ordered-map? v)
                                v

                                (map? v)
                                (into (d/ordered-map) v)

                                :else
                                v))}
      :string schema:token]
     [:fn d/ordered-map?]]]])

(def schema:token-set
  [:schema {:gen/gen (->> (sg/generator schema:token-set-attrs)
                          (sg/fmap #(make-token-set %)))}
   (sm/required-keys schema:token-set-attrs)])

(sm/register! ::token-set schema:token-set) ;; need to register for the recursive schema of token-sets

(def ^:private check-token-set-attrs
  (sm/check-fn schema:token-set-attrs :hint "expected valid params for token-set"))

(def check-token-set
  (sm/check-fn schema:token-set :hint "expected valid token set"))


(defn map->token-set
  [& {:as attrs}]
  (TokenSet. (:id attrs)
             (:name attrs)
             (:description attrs)
             (:modified-at attrs)
             (:tokens attrs)))

(defn make-token-set
  [& {:as attrs}]
  (-> attrs
      (update :id #(or % (uuid/next)))
      (update :modified-at #(or % (ct/now)))
      (update :tokens #(into (d/ordered-map) %))
      (update :description d/nilv "")
      (update :name normalize-set-name)
      (check-token-set-attrs)
      (map->token-set)))

(defn normalized-set-name?
  "Check if a set name is normalized (no extra spaces)."
  [name]
  (= name (normalize-set-name name)))

(defn replace-last-path-name
  "Replaces the last element in a `path` vector with `name`."
  [path name]
  (-> (into [] (drop-last path))
      (conj name)))

(defn make-child-name
  "Generate the name of a set child of `parent-set` adding the name `name`."
  [parent-set name]
  (if-let [parent-path (get-set-path parent-set)]
    (->> (concat parent-path (split-set-name name))
         (join-set-path))
    (normalize-set-name name)))

;; The following functions will be removed after refactoring the internal structure of TokensLib,
;; since we'll no longer need group prefixes to differentiate between sets and set-groups.

(defn- split-set-str-path-prefix
  "Split set-path

  E.g.: \"S-some-set\"   -> [\"S-\" \"some-set\"]
        \"G-some-group\" -> [\"G-\" \"some-group\"]"
  [path-str]
  (some->> path-str
           (re-matches #"^([SG]-)(.*)")
           (rest)))

(defn- add-set-path-prefix [set-name-str]
  (str set-prefix set-name-str))

(defn- add-set-path-group-prefix [group-path-str]
  (str set-group-prefix group-path-str))

(defn- set-full-path->set-prefixed-full-path
  "Returns token-set paths with prefixes to differentiate between sets and set-groups.

  Sets will be prefixed with `set-prefix` (S-).
  Set groups will be prefixed with `set-group-prefix` (G-)."
  [full-path]
  (let [set-path (mapv add-set-path-group-prefix (butlast full-path))
        set-name (add-set-path-prefix (last full-path))]
    (conj set-path set-name)))

(defn- set-group-path->set-group-prefixed-path
  "Adds `set-group-prefix` (G-) to the `path` vector elements."
  [path]
  (mapv add-set-path-group-prefix path))

(defn add-set-group-prefix [group-path]
  (str set-group-prefix group-path))

(defn- set-name->prefixed-full-path [name-str]
  (-> (split-set-name name-str)
      (set-full-path->set-prefixed-full-path)))

(defn- get-set-prefixed-path [token-set]
  (let [path (cpn/split-path (get-name token-set) :separator set-separator)]
    (set-full-path->set-prefixed-full-path path)))

(defn tokens-tree
  "Convert tokens into a nested tree with their name as the path.
  Optionally use `update-token-fn` option to transform the token."
  [tokens & {:keys [update-token-fn]
             :or {update-token-fn identity}}]
  (reduce-kv (fn [acc _ token]
               (let [path (get-token-path token)]
                 (assoc-in acc path (update-token-fn token))))
             {} tokens))

(defn backtrace-tokens-tree
  "Convert tokens into a nested tree with their name as the path.
  Uses the existing token :id to backtrace a token from an external source (StyleDictionary).
  The backtrace can't be the name as the name might not exist when the user is creating a token."
  [tokens]
  (reduce
   (fn [acc [_ token]]
     (let [path (get-token-path token)]
       (-> acc
           (assoc-in (concat [:tokens-tree] path) token)
           (assoc-in [:ids (:id token)] token))))
   {:tokens-tree {} :ids {}}
   tokens))

;; === TokenSets (collection)

(defprotocol ITokenSets
  "Collection of sets and set groups."
  (add-set [_ token-set]
    "Add a set to the library, at the end of the list")
  (update-set [_ id f]
    "Modify a set in the library")
  (delete-set [_ id]
    "Delete a set in the library and remove it from all themes")
  (move-set [_ from-path to-path before-path before-group?]
    "Move token set at `from-path` to `to-path` and order it before `before-path` with `before-group?`")
  (move-set-group [_ from-path to-path before-path before-group?]
    "Move token set group at `from-path` to `to-path` and order it before `before-path` with `before-group?`.")
  (rename-set-group [_ from-path-str to-path-str]
    "Renames set groups and all child set names from `from-path-str` to `to-path-str`")
  (set-count [_]
    "Get the total number if sets in the library")
  (get-set [_ id]
    "Get a set looking by id")
  (get-set-by-name [_ name]
    "Get a set looking by name")
  (get-sets [_]
    "Get an ordered sequence of all sets in the library")
  (get-set-ids [_]
    "The ids of all sets, in order, without reading the sets")
  (get-set-names [_]
    "Get an ordered sequence of all sets names in the library")
  (get-set-tree [_]
    "Get a nested tree of all sets in the library")
  (get-sets-at-path [_ path-vec]
    "Get an ordered sequence of sets under `path` in the library"))

(def ^:private schema:token-set-node
  [:schema {:registry {::node
                       [:or [:fn token-set?]
                        [:and
                         [:map-of {:gen/max 5} :string [:ref ::node]]
                         [:fn d/ordered-map?]]]}}
   [:ref ::node]])

(defn- not-repeated-ids
  [sets]
  ;; A library keeps its sets by id, so `make-tokens-lib` takes each id once.
  (let [ids  (->> (tree-seq d/ordered-map? vals sets)
                  (filter (partial instance? TokenSet))
                  (map get-id))
        ids' (set ids)]
    (= (count ids) (count ids'))))

(def ^:private schema:token-sets
  [:and {:title "TokenSets"}
   [:map-of :string  schema:token-set-node]
   [:fn d/ordered-map?]
   [:fn not-repeated-ids]])

;; === TokenTheme

(defprotocol ITokenTheme
  (set-sets [_ set-names] "set the active token sets")
  (enable-set [_ set-name] "enable one set in theme")
  (enable-sets [_ set-names] "enable several sets in theme")
  (disable-set [_ set-name] "disable one set in theme")
  (disable-sets [_ set-names] "disable several sets in theme")
  (toggle-set [_ set-name] "toggle a set enabled / disabled in the theme")
  (update-set-name [_ prev-set-name set-name] "update set-name when it exists")
  (theme-matches-group-name [_ group name] "if a theme matches the given group & name"))

(def hidden-theme-id
  uuid/zero)

(def hidden-theme-group
  "")

(def hidden-theme-name
  "__PENPOT__HIDDEN__TOKEN__THEME__")

(defrecord TokenTheme [id name group description is-source external-id modified-at sets]
  cp/Datafiable
  (datafy [this] (into {} this))

  INamedItem
  (get-id [_]
    id)

  (get-name [_]
    name)

  (get-description [_]
    description)

  (get-modified-at [_]
    modified-at)

  (rename [this new-name]
    (assoc this :name new-name))

  (reid [this new-id]
    (assoc this :id new-id))

  (set-description [this new-description]
    (assoc this :description new-description))

  ITokenTheme
  (set-sets [_ set-names]
    (TokenTheme. id
                 name
                 group
                 description
                 is-source
                 external-id
                 (ct/now)
                 (into #{} (filter some?) set-names)))

  (enable-set [this set-name]
    (set-sets this (conj sets set-name)))

  (enable-sets [this set-names]
    (set-sets this (set/union sets set-names)))

  (disable-set [this set-name]
    (set-sets this (disj sets set-name)))

  (disable-sets [this set-names]
    (set-sets this (or (set/difference sets set-names) #{})))

  (toggle-set [this set-name]
    (if (sets set-name)
      (disable-set this set-name)
      (enable-set this set-name)))

  (update-set-name [this prev-set-name set-name]
    (if (get sets prev-set-name)
      (let [sets (-> (disj sets prev-set-name)
                     (conj set-name))]
        (set-sets this sets))
      this))

  (theme-matches-group-name [this group name]
    (and (= (:group this) group)
         (= (:name this) name))))

(defn hidden-theme?
  "Check if a theme is the hidden temporary theme."
  [theme]
  (theme-matches-group-name theme hidden-theme-group hidden-theme-name))

(defmethod pp/simple-dispatch TokenTheme
  [^TokenTheme obj]
  (.write *out* "#penpot/token-theme ")
  (pp/pprint-newline :miser)
  (pp/pprint (datafy obj)))

#?(:clj
   (do
     (defmethod print-method TokenTheme
       [^TokenTheme this ^java.io.Writer w]
       (.write w "#penpot/token-theme ")
       (print-method (datafy this) w))

     (defmethod print-dup TokenTheme
       [^TokenTheme this ^java.io.Writer w]
       (print-method this w)))

   :cljs
   (extend-type TokenTheme
     cljs.core/IPrintWithWriter
     (-pr-writer [this writer opts]
       (-write writer "#penpot/token-theme ")
       (-pr-writer (datafy this) writer opts))

     cljs.core/IEncodeJS
     (-clj->js [this]
       (clj->js (datafy this)))))

(defn token-theme?
  [o]
  (instance? TokenTheme o))

(def schema:token-theme-attrs
  [:map {:title "TokenTheme"}
   [:id ::sm/uuid]
   [:name :string]
   [:group {:optional true} :string]
   [:description {:optional true} :string]
   [:is-source {:optional true} :boolean]
   [:external-id {:optional true} :string]
   [:modified-at {:optional true} ::ct/inst]
   [:sets {:optional true} [:set {:gen/max 5} :string]]])

(def schema:token-theme
  [:and
   (sm/required-keys schema:token-theme-attrs)
   [:fn token-theme?]])

(def ^:private check-token-theme-attrs
  (sm/check-fn schema:token-theme-attrs :hint "expected valid params for token-theme"))

(def check-token-theme
  (sm/check-fn schema:token-theme :hint "expected a valid token-theme"))

(def ^:private top-level-theme-group-name
  "Top level theme groups have an empty string as the theme group."
  "")

(defn top-level-theme-group? [group]
  (= group top-level-theme-group-name))

(defn make-token-theme
  [& {:as attrs}]
  (let [new-id (uuid/next)]
    (-> attrs
        (update :id (fn [id]
                      (-> (if (string? id)    ;; TODO: probably this may be deleted in some time, when we may be sure
                            (uuid/parse* id)  ;;       that no file exists that has not been correctly migrated to
                            id)               ;;       convert :id into :external-id
                          (d/nilv new-id))))
        (update :group d/nilv top-level-theme-group-name)
        (update :description d/nilv "")
        (update :is-source d/nilv false)
        (update :external-id #(or % (str new-id)))
        (update :modified-at #(or % (ct/now)))
        (update :sets #(into #{} (comp (filter some?)
                                       (map normalize-set-name)) %))
        (check-token-theme-attrs)
        (map->TokenTheme))))

(defn make-hidden-theme
  [& {:as attrs}]
  (-> attrs
      (assoc :id uuid/zero)
      (assoc :external-id "")
      (assoc :group hidden-theme-group)
      (assoc :name hidden-theme-name)
      (make-token-theme)))

(def ^:private theme-separator "/")

(defn- join-theme-path [group name with-spaces?]
  (let [path (if (and (str/empty? group) with-spaces?) [name] [group name])]
    (cpn/join-path path :separator theme-separator :with-spaces? with-spaces?)))

(defn get-theme-path
  ([theme]
   (get-theme-path theme false))
  ([theme with-spaces?]
   (join-theme-path (:group theme) (:name theme) with-spaces?)))

(defn split-theme-path [path]
  (cpn/split-group-name path
                        :separator theme-separator
                        :with-spaces? false))

(def hidden-theme-path
  (join-theme-path hidden-theme-group hidden-theme-name false))

;; === TokenThemes (collection)

(defprotocol ITokenThemes
  "Collection of themes in groups"
  (add-theme [_ token-theme] "add a theme to the library, at the end")
  (update-theme [_ id f] "modify a theme in the ilbrary")
  (delete-theme [_ id] "delete a theme in the library")
  (theme-count [_] "get the total number if themes in the library")
  (get-theme-tree [_] "get a nested tree of all themes in the library")
  (get-theme-tree-no-hidden [_] "get a nested tree of all themes in the library except the hidden theme")
  (get-themes [_] "get an ordered sequence of all themes in the library")
  (get-themes-no-hidden [_] "get an ordered sequence of all themes in the library except the hidden theme")
  (get-themes-in-group [_ group] "get an ordered sequence of the themes in the group")
  (get-theme [_ id] "get one theme looking for id")
  (get-theme-by-name [_ group name] "get one theme looking for group and name")
  (get-theme-groups [_] "get a sequence of group names by order"))

(def schema:token-themes
  [:and
   [:map-of {:title "TokenThemes"}
    :string [:and [:map-of :string schema:token-theme]
             [:fn d/ordered-map?]]]
   [:fn d/ordered-map?]])

(def ^:private schema:active-themes
  [:set :string])

(defn walk-sets-tree-seq
  "Walk sets tree as a flat list.

  Options:
    `:skip-children-pred`: predicate to skip iterating over a set groups children by checking the path of the set group
    `:new-editing-set-path`: append a an item with `:new?` at the given path"
  [nodes & {:keys [skip-children-pred new-editing-set-path]
            :or {skip-children-pred (constantly false)}}]
  (let [walk (fn walk [node {:keys [parent depth]
                             :or {parent []
                                  depth 0}
                             :as opts}]
               (lazy-seq
                (if (d/ordered-map? node)
                  (let [root (cond-> node
                               (= [] new-editing-set-path) (assoc :new? true))]
                    (mapcat #(walk % opts) root))
                  (let [[k v] node]
                    (cond
                      ;; New set
                      (= :new? k) [{:new? true
                                    :group? false
                                    :parent-path parent
                                    :depth depth}]

                      ;; Set
                      (and v (instance? TokenSet v))
                      [{:group? false
                        :path (split-set-name (get-name v))
                        :parent-path parent
                        :depth depth
                        :set v}]

                      ;; Set group
                      (and v (d/ordered-map? v))
                      (let [unprefixed-path (last (split-set-str-path-prefix k))
                            path (conj parent unprefixed-path)
                            item {:group? true
                                  :path path
                                  :parent-path parent
                                  :depth depth}]
                        (if (skip-children-pred path)
                          [item]
                          (let [v' (cond-> v
                                     (= path new-editing-set-path) (assoc :new? true))]
                            (cons item (mapcat #(walk % (assoc opts :parent path :depth (inc depth))) v'))))))))))]
    (walk (or nodes (d/ordered-map)) nil)))

(defn sets-tree-seq
  "Return a lazy sequence that walks through the tokens sets tree in a depth-first order. It returns a node for each
   group and set. The nodes contain:
    - is-group: true if the node is a group, false if it's a set.
    - path: vector with the path of the group or set (without prefixes).
    - depth: depth in the tree, starting from 0.
    - index: index in the sequence, starting from 0.
    - id: the uuid if it's a set, and the path string if it's a group.
    - token-set: the TokenSet instance if it's a set.

  Options:
    `:skip-children-pred`: predicate that is given a node path. If it returns true, the children of that node are skipped.
    `:new-at-path`: append at the given path a node with `:is-new true` and a newly created set."

  [tree & {:keys [skip-children-pred new-at-path]
           :or {skip-children-pred (constantly false)}}]
  (let [walk (fn walk [[k v :as node] parent-path depth]
               (lazy-seq
                (cond
                  ;; New set
                  (= :is-new k)
                  (let [token-set (make-token-set :name (if (empty? parent-path)
                                                          ""
                                                          (join-set-path parent-path)))]
                    [{:is-new true
                      :is-group false
                      :path (split-set-name (get-name token-set))
                      :depth depth
                      :id (get-id token-set)
                      :token-set token-set}])

                  ;; Set
                  (and v (instance? TokenSet v))
                  [{:is-group false
                    :path (split-set-name (get-name v))
                    :depth depth
                    :id (get-id v)
                    :token-set v}]

                  ;; Set group
                  (and v (d/ordered-map? v))
                  (let [unprefixed-path (last (split-set-str-path-prefix k))
                        path (conj parent-path unprefixed-path)
                        item {:is-group true
                              :path path
                              :depth depth
                              :id (join-set-path path)}]

                    (if (skip-children-pred path)
                      [item]
                      (let [v (cond-> v
                                (= path new-at-path)
                                (assoc :is-new true))]
                        (cons item
                              (mapcat #(walk % path (inc depth)) v))))))))

        tree (cond-> tree
               (= [] new-at-path)
               (assoc :is-new true))]
    (->> tree
         (mapcat #(walk % [] 0))
         (map-indexed (fn [index item]
                        (assoc item :index index))))))

;; === Tokens Lib

(declare make-tokens-lib)

(defprotocol ITokensLib
  "A library of tokens, sets and themes."
  (empty-lib? [_] "True if the lib does not contain any token, set or theme")
  (set-path-exists? [_ path] "if a set at `path` exists")
  (set-group-path-exists? [_ path] "if a set group at `path` exists")
  (add-token [_ set-id token] "add token to a set")
  (get-token [_ set-id token-id] "get token in a set")
  (get-token-by-name [_ set-name token-name] "get token in a set searching by set and token names")
  (update-token [_ set-id token-id f] "update a token in a set")
  (delete-token [_ set-id token-id] "delete a token from a set")
  (toggle-set-in-theme [_ theme-id set-name] "toggle a set used / not used in a theme")
  (get-all-tokens [_] "all tokens in the lib, as a sequence")
  (get-all-tokens-map [_] "all tokens in the lib, as a map name -> token")
  (get-tokens [_ set-id] "return a map of tokens in the set, indexed by token-name")
  (get-legacy-active-themes [_] "only for legacy compatibility; return active themes inside library"))

(declare parse-multi-set-dtcg-json)
(declare read-multi-set-dtcg)
(declare export-dtcg-json)

(defn- set-ids
  "The ids of the sets under a node of the set tree, in order."
  [node]
  (->> (tree-seq d/ordered-map? vals node)
       (filter uuid?)))

(defn- resolve-set-tree
  "The set tree with every set in the place of its id."
  [tree sets]
  (d/update-vals tree (fn [node]
                        (cond
                          (uuid? node) (get sets node)
                          (map? node)  (resolve-set-tree node sets)
                          :else        node))))

(defn- reid-repeated
  "Gives a set that repeats the id of another one an id of its own and
  leaves the rest of it as it is. The id is worked out from the set's
  id and name, skipping the ids `taken?` reports, so a stored library
  reads as the same sets every time, also before it is saved again."
  [token-set taken?]
  (let [high (bit-and (hash (str (get-id token-set))) 0x7fffffff)
        low  (bit-and (hash (get-name token-set)) 0x7fffffff)
        id   (->> (iterate inc low)
                  (map #(uuid/custom high %))
                  (remove taken?)
                  (first))]
    (map->token-set (assoc (datafy token-set) :id id))))

(defn- without-replaced
  "`sets` without the sets under `node`, a part of the set tree that is
  about to be replaced. The sets `moving` there stay."
  [sets node moving]
  (reduce dissoc sets (remove (set moving) (set-ids node))))

(defn- split-set-tree
  "Takes the sets out of the tree a library is built from and leaves
  their ids in their place. A set that repeats the id of an earlier one
  gets an id of its own."
  [tree]
  (let [sets  (volatile! {})
        split (fn split [node]
                (cond
                  (token-set? node)
                  (let [node (cond-> node
                               (contains? @sets (get-id node))
                               (reid-repeated #(contains? @sets %)))]
                    (vswap! sets assoc (get-id node) node)
                    (get-id node))

                  (map? node)
                  (d/update-vals node split)

                  :else
                  node))
        tree  (split tree)]
    [tree @sets]))

(def ^:private schema:set-tree
  [:schema {:registry {::tree-node
                       [:or ::sm/uuid
                        [:and
                         [:map-of :string [:ref ::tree-node]]
                         [:fn d/ordered-map?]]]}}
   [:and
    [:map-of :string [:ref ::tree-node]]
    [:fn d/ordered-map?]]])

(defn- sets-of-tree?
  "True if the set tree names each set of `sets` once and no other, and
  each set is kept under its own id. The sets of an ObjectsMap are not
  read to check them: they were valid when they were written."
  [{:keys [tree sets]}]
  (let [ids (set-ids tree)]
    (and (map? sets)
         (= (count ids) (count sets))
         (= (set ids) (set (keys sets)))
         (or (omap/objects-map? sets)
             (every? (fn [[id token-set]]
                       (and (token-set? token-set)
                            (= id (get-id token-set))))
                     sets)))))

(def ^:private schema:tokens-lib-internals
  "The data a TokensLib holds"
  [:and
   [:map {:title "TokensLib"}
    [:tree schema:set-tree]
    [:themes schema:token-themes]
    [:active-themes schema:active-themes]]
   [:fn sets-of-tree?]])

(def ^:private valid-tokens-lib-internals?
  (sm/lazy-validator schema:tokens-lib-internals))

(def ^:private check-tokens-lib-internals
  (sm/check-fn schema:tokens-lib-internals :hint "invalid tokens-lib sets or themes"))

;; The sets are kept by id, apart from the tree that orders and groups
;; them, which only has their ids. For a file with the
;; `fdata/tokens-objects-map` feature they are in an ObjectsMap, like the
;; objects of a page: each set stays the text it is stored and sent as
;; until it is read, and a set that was not changed is written back as
;; that text.
(deftype TokensLib [tree sets themes active-themes]
  ;; This is to convert the TokensLib to a plain map, for debugging or unit tests.
  cp/Datafiable
  (datafy [_]
    {:sets (resolve-set-tree tree sets)
     :themes themes
     :active-themes active-themes})

  #?@(:clj
      [c.json/JSONWriter
       (-write [this writter options] (c.json/-write (export-dtcg-json this) writter options))])

  ITokenSets
  ;;  Naming conventions:
  ;;  (TODO: this will disappear after refactoring the internal structure of TokensLib).
  ;;    Set name:                the complete name as a string, without prefix \"some-group/some-subgroup/some-set\".
  ;;    Set final name or fname: the last part of the name \"some-set\".
  ;;    Set path:                the groups part of the name, as a vector [\"some-group\" \"some-subgroup\"].
  ;;    Set path str:            the set path as a string \"some-group/some-subgroup\".
  ;;    Set full path:           the path including the fname, as a vector [\"some-group\", \"some-subgroup\", \"some-set\"].
  ;;    Set full path str:       the set full path as a string \"some-group/some-subgroup/some-set\".
   ;
  ;;    Set prefix:                        the two-characters prefix added to a full path item \"G-\" / \"S-\".
  ;;    Prefixed set path or ppath:        a path wit added prefixes [\"G-some-group\", \"G-some-subgroup\"].
  ;;    Prefixed set full path or pfpath:  a full path wit prefixes [\"G-some-group\", \"G-some-subgroup\", \"S-some-set\"].
  ;;    Prefixed set final name or pfname: a final name with prefix \"S-some-set\".
  (add-set [_ token-set]
    (assert (token-set? token-set) "expected valid token-set")
    (let [path      (get-set-prefixed-path token-set)
          prev      (get-in tree path)
          ;; Sets are kept by id: one that comes with the id of a set
          ;; at another path gets a new id instead of replacing it.
          token-set (cond-> token-set
                      (and (contains? sets (get-id token-set))
                           (not= prev (get-id token-set)))
                      (reid-repeated #(and (contains? sets %) (not= prev %))))
          id        (get-id token-set)]
      (TokensLib. (d/oassoc-in tree path id)
                  (-> (cond-> sets (uuid? prev) (dissoc prev))
                      (assoc id token-set))
                  themes
                  active-themes)))

  (update-set [this id f]
    (assert (uuid? id) "expected uuid for `id`")
    (let [set (get-set this id)
          name (get-name set)
          prefixed-full-path (set-name->prefixed-full-path name)]
      (if set
        (let [set' (f set)
              ;; The set stays under its own id, also when `f` changes it.
              set' (cond-> set'
                     (and (not= id (get-id set'))
                          (contains? sets (get-id set')))
                     (reid-repeated #(contains? sets %)))
              id'  (get-id set')
              name' (get-name set')
              prefixed-full-path' (get-set-prefixed-path set')]
          (if (= name name')
            (TokensLib. (cond-> tree
                          (not= id id') (d/oassoc-in prefixed-full-path id'))
                        (-> sets (dissoc id) (assoc id' set'))
                        themes
                        active-themes)
            (TokensLib. (-> tree
                            (d/oassoc-in-before prefixed-full-path prefixed-full-path' id')
                            (d/dissoc-in prefixed-full-path))
                        (-> sets
                            (without-replaced (get-in tree prefixed-full-path') [id])
                            (dissoc id)
                            (assoc id' set'))
                        (walk/postwalk
                         (fn [form]
                           (if (instance? TokenTheme form)
                             (update-set-name form name name')
                             form))
                         themes)
                        active-themes)))
        this)))

  (delete-set [this id]
    (assert (uuid? id) "expected uuid for `id`")
    (let [set           (get-set this id)
          set-name      (get-name set)
          prefixed-path (set-name->prefixed-full-path set-name)]
      (TokensLib. (d/dissoc-in tree prefixed-path)
                  (dissoc sets id)
                  (walk/postwalk
                   (fn [form]
                     (if (instance? TokenTheme form)
                       (disable-set form set-name)
                       form))
                   themes)
                  active-themes)))

  (move-set [_ from-path to-path before-path before-group?]
    (let [prefixed-from-path (set-full-path->set-prefixed-full-path from-path)
          id       (get-in tree prefixed-from-path)
          prev-set (when (uuid? id) (get sets id))]
      (if (instance? TokenSet prev-set)
        (let [prefixed-to-path
              (set-full-path->set-prefixed-full-path to-path)

              prefixed-before-path
              (when before-path
                (if before-group?
                  (mapv add-set-path-group-prefix before-path)
                  (set-full-path->set-prefixed-full-path before-path)))

              set
              (rename prev-set (join-set-path to-path))

              reorder?
              (= prefixed-from-path prefixed-to-path)

              tree'
              (if reorder?
                (d/oreorder-before tree
                                   (into [] (butlast prefixed-from-path))
                                   (last prefixed-from-path)
                                   id
                                   (last prefixed-before-path))
                (-> (if before-path
                      (d/oassoc-in-before tree prefixed-before-path prefixed-to-path id)
                      (d/oassoc-in tree prefixed-to-path id))
                    (d/dissoc-in prefixed-from-path)))]

          (TokensLib. tree'
                      (-> (cond-> sets
                            (not reorder?)
                            (without-replaced (get-in tree prefixed-to-path) [id]))
                          (assoc id set))
                      (if reorder?
                        themes
                        (walk/postwalk
                         (fn [form]
                           (if (instance? TokenTheme form)
                             (update-set-name form (get-name prev-set) (get-name set))
                             form))
                         themes))
                      active-themes))
        (TokensLib. tree sets themes active-themes))))

  (move-set-group [this from-path to-path before-path before-group?]
    (let [prefixed-from-path (set-group-path->set-group-prefixed-path from-path)
          prev-set-group (get-in tree prefixed-from-path)]
      (if prev-set-group
        (let [from-path-str (join-set-path from-path)
              to-path-str (join-set-path to-path)
              prefixed-to-path (set-group-path->set-group-prefixed-path to-path)
              prefixed-before-path (when before-path
                                     (if before-group?
                                       (set-group-path->set-group-prefixed-path before-path)
                                       (set-full-path->set-prefixed-full-path before-path)))
              reorder? (= prefixed-from-path prefixed-to-path)
              tree'
              (if reorder?
                (d/oreorder-before tree
                                   (into [] (butlast prefixed-from-path))
                                   (last prefixed-from-path)
                                   prev-set-group
                                   (last prefixed-before-path))
                (-> (if before-path
                      (d/oassoc-in-before tree prefixed-before-path prefixed-to-path prev-set-group)
                      (d/oassoc-in tree prefixed-to-path prev-set-group))
                    (d/dissoc-in prefixed-from-path)))
              sets'
              (if reorder?
                sets
                (reduce (fn [sets id]
                          (let [set (get sets id)]
                            (assoc sets id (rename set (str to-path-str (str/strip-prefix (get-name set) from-path-str))))))
                        (without-replaced sets
                                          (get-in tree prefixed-to-path)
                                          (set-ids prev-set-group))
                        (set-ids prev-set-group)))
              themes' (if reorder?
                        themes
                        (let [rename-sets-map (->> (get-sets-at-path this from-path)
                                                   (map (fn [set]
                                                          [(get-name set) (str to-path-str (str/strip-prefix (get-name set) from-path-str))]))
                                                   (into {}))]
                          (walk/postwalk
                           (fn [form]
                             (if (instance? TokenTheme form)
                               (update form :sets #(set (replace rename-sets-map %)))
                               form))
                           themes)))]
          (TokensLib. tree'
                      sets'
                      themes'
                      active-themes))
        (TokensLib. tree sets themes active-themes))))

  (get-set-tree [_]
    (resolve-set-tree tree sets))

  (get-sets [_]
    (map #(get sets %) (set-ids tree)))

  (get-set-ids [_]
    (set-ids tree))

  (get-sets-at-path [_ path-vec]
    (some->> (map add-set-path-group-prefix path-vec)
             (get-in tree)
             (set-ids)
             (map #(get sets %))))

  (rename-set-group [this path path-fname]
    (let [from-path-str (join-set-path path)
          to-path-str (-> (replace-last-path-name path path-fname)
                          (join-set-path))
          sets (get-sets-at-path this path)]
      (reduce
       (fn [lib set]
         (update-set lib (get-id set) (fn [set']
                                        (rename set' (str to-path-str (str/strip-prefix (get-name set') from-path-str))))))
       this sets)))

  (get-set-names [this]
    (map get-name (get-sets this)))

  (set-count [_]
    (count sets))

  (get-set [_ id]
    (assert (uuid? id) "expected uuid for `id`")
    (get sets id))

  (get-set-by-name [_ name]
    (assert (string? name) "expected string for `name`")
    (let [id (get-in tree (set-name->prefixed-full-path name))]
      (when (uuid? id)
        (get sets id))))

  ITokenThemes
  (add-theme [_ token-theme]
    (let [token-theme (check-token-theme token-theme)]
      (TokensLib. tree
                  sets
                  (update themes (:group token-theme) d/oassoc (:name token-theme) token-theme)
                  active-themes)))

  (update-theme [this id f]
    (if-let [theme (get-theme this id)]
      (let [group       (:group theme)
            name        (:name theme)
            theme'      (make-token-theme (f theme))]
        (if (= theme theme')
          this
          (let [theme'      (assoc theme' :modified-at (ct/now))
                group'      (:group theme')
                name'       (:name theme')
                same-group? (= group group')
                same-name?  (= name name')
                same-path?  (and same-group? same-name?)]
            (TokensLib. tree
                        sets
                        (if same-path?
                          (update themes group' assoc name' theme')
                          (-> themes
                              (d/oassoc-in-before [group name] [group' name'] theme')
                              (d/dissoc-in [group name])))
                        (if same-path?
                          active-themes
                          (disj active-themes (join-theme-path group name false)))))))
      this))

  (delete-theme [this id]
    (let [theme (get-theme this id)
          [group name] [(:group theme) (:name theme)]]
      (if theme
        (TokensLib. tree
                    sets
                    (d/dissoc-in themes [group name])
                    (disj active-themes (join-theme-path group name false)))
        this)))

  (get-theme-tree [_]
    themes)

  (get-theme-tree-no-hidden [_]
    (d/dissoc-in themes [hidden-theme-group hidden-theme-name]))

  (get-theme-groups [_]
    (into [] (comp
              (map key)
              (remove top-level-theme-group?))
          themes))

  (get-themes [_]
    (->> (tree-seq d/ordered-map? vals themes)
         (filter (partial instance? TokenTheme))))

  (get-themes-no-hidden [this]
    (->> (get-themes this)
         (remove #(hidden-theme? %))))

  (get-themes-in-group [_ group]
    (->> (get themes group)
         (map (comp get-id val))))

  (theme-count [this]
    (count (get-themes this)))

  (get-theme [this id]
    (->> (get-themes this)
         (d/seek #(= (:id %) id))))

  (get-theme-by-name [_ group name]
    (dm/get-in themes [group name]))

  ITokensLib
  (empty-lib? [this]
    (and (empty? tree)
         (or (empty? themes)
             (and (= (theme-count this) 1)
                  (get-theme this hidden-theme-id)))))

  (set-path-exists? [_ set-path]
    (some? (get-in tree (set-full-path->set-prefixed-full-path set-path))))

  (set-group-path-exists? [_ set-path]
    (some? (get-in tree (set-group-path->set-group-prefixed-path set-path))))

  (add-token [this set-id token]
    (update-set this set-id #(add-token- % token)))

  (get-token [this set-id token-id]
    (some-> this
            (get-set set-id)
            (get-token- token-id)))

  (get-token-by-name [this set-name token-name]
    (some-> this
            (get-set-by-name set-name)
            (get-token-by-name- token-name)))

  (update-token [this set-id token-id f]
    (update-set this set-id #(update-token- % token-id f)))

  (delete-token [this set-id token-id]
    (update-set this set-id #(delete-token- % token-id)))

  (toggle-set-in-theme [this theme-id set-name]
    (if-let [theme (get-theme this theme-id)]
      (TokensLib. tree
                  sets
                  (d/oupdate-in themes [(:group theme) (:name theme)]
                                #(toggle-set % set-name))
                  active-themes)
      this))

  (get-all-tokens [this]
    (mapcat #(vals (get-tokens- %))
            (get-sets this)))

  (get-all-tokens-map [this]
    (reduce
     (fn [tokens' set]
       (into tokens' (map (fn [x] [(:name x) x]) (vals (get-tokens- set)))))
     {}
     (get-sets this)))

  (get-tokens [this set-id]
    (some-> this
            (get-set set-id)
            (get-tokens-)))

  (get-legacy-active-themes [_]
    active-themes)

  IValidation
  (valid? [_]
    (valid-tokens-lib-internals? {:tree tree
                                  :sets sets
                                  :themes themes
                                  :active-themes active-themes}))

  (check [this]
    (check-tokens-lib-internals {:tree tree
                                 :sets sets
                                 :themes themes
                                 :active-themes active-themes})
    this))

(defmethod pp/simple-dispatch TokensLib
  [^TokensLib obj]
  (.write *out* "#penpot/tokens-lib ")
  (pp/pprint-newline :miser)
  (pp/pprint (export-dtcg-json obj)))

#?(:clj
   (do
     (defmethod print-method TokensLib
       [^TokensLib obj ^java.io.Writer w]
       (.write w "#penpot/tokens-lib ")
       (print-method (export-dtcg-json obj) w))

     (defmethod print-dup TokensLib
       [^TokensLib obj ^java.io.Writer w]
       (print-method obj w)))

   :cljs
   (extend-type TokensLib
     cljs.core/IPrintWithWriter
     (-pr-writer [this writer opts]
       (-write writer "#penpot/tokens-lib ")
       (-pr-writer (export-dtcg-json this) writer opts))

     cljs.core/IEncodeJS
     (-clj->js [this] (clj->js (datafy this)))))

(def ^:private schema:tokens-lib-map
  "What `make-tokens-lib` takes: the set tree with the sets in it"
  [:map {:title "TokensLib"}
   [:sets schema:token-sets]
   [:themes schema:token-themes]
   [:active-themes schema:active-themes]])

(def ^:private check-tokens-lib-map
  (sm/check-fn schema:tokens-lib-map :hint "invalid tokens-lib internal data structure"))

(defn tokens-lib?
  [o]
  (instance? TokensLib o))

(defn valid-tokens-lib?
  [o]
  (and (tokens-lib? o) (valid? o)))

(defn get-theme-by-path
  "Get a theme by its path string (e.g. \"/Theme Name\" or \"group/Theme Name\")."
  [tokens-lib path]
  (let [[group name] (split-theme-path path)]
    (get-theme-by-name tokens-lib group name)))

(defn get-set-ids-by-name
  "Get the ids of the sets of the library named in `set-names`.

   The names that the library does not have are ignored: a theme may
   reference a set that was deleted or renamed, and that reference does
   not resolve to any set."
  [tokens-lib set-names]
  (into #{}
        (keep #(some-> (get-set-by-name tokens-lib %) get-id))
        set-names))

(defn- ensure-hidden-theme
  "A helper that is responsible to ensure that the hidden theme always
  exists on the themes data structure"
  [themes]
  (update themes hidden-theme-group
          (fn [data]
            (if (contains? data hidden-theme-name)
              data
              (d/oassoc data hidden-theme-name (make-hidden-theme))))))

(defn map->tokens-lib
  "Make a new instance of TokensLib from a map, but skipping all
  validation; it is used for create new instances from trusted
  sources"
  [& {:keys [sets themes active-themes]}]
  (let [[tree sets] (split-set-tree sets)]
    (TokensLib. tree sets themes active-themes)))

(defn- wrapped-sets?
  [^TokensLib lib]
  (omap/objects-map? (.-sets lib)))

(defn wrap-sets
  "The library with its sets in an ObjectsMap, as a file with the
  `fdata/tokens-objects-map` feature stores it."
  [^TokensLib lib]
  (if (wrapped-sets? lib)
    lib
    (TokensLib. (.-tree lib) (omap/wrap (.-sets lib)) (.-themes lib) (.-active-themes lib))))

(defn unwrap-sets
  "The library with every set read out of its ObjectsMap, as a file
  without the `fdata/tokens-objects-map` feature stores it."
  [^TokensLib lib]
  (if (wrapped-sets? lib)
    (TokensLib. (.-tree lib) (into {} (.-sets lib)) (.-themes lib) (.-active-themes lib))
    lib))

(defn make-tokens-lib
  "Make a new instance of TokensLib from a map and validates the input"
  [& {:as params}]
  (-> params
      (update :sets #(or % (d/ordered-map)))
      (update :themes #(-> (or % (d/ordered-map))
                           (ensure-hidden-theme)))
      (update :active-themes #(or % #{hidden-theme-path}))
      (check-tokens-lib-map)
      (map->tokens-lib)))

(def schema:tokens-lib
  (sm/type-schema
   {:type ::tokens-lib
    :pred valid-tokens-lib?
    :type-properties
    ;; NOTE: we can't assign statically at eval time the value of a
    ;; function that is declared but not defined; so we need to pass
    ;; an anonymous function and delegate the resolution to runtime
    {:encode/json #(some-> % export-dtcg-json)
     :decode/json #(some-> % read-multi-set-dtcg)
     ;; FIXME: add better, more reallistic generator
     :gen/gen (->> (sg/small-int)
                   (sg/fmap (fn [_]
                              (make-tokens-lib))))}}))

(defn duplicate-set
  "Make a new set with a unique name, copying data from the given set in the lib."
  [set-id lib & {:keys [suffix]}]
  (let [sets      (get-sets lib)
        unames    (map get-name sets)
        set       (get-set lib set-id)
        copy-name (when set
                    (cfh/generate-unique-name (get-name set) unames :suffix suffix))]
    (when set
      (-> set
          (rename copy-name)
          (reid (uuid/next))))))

(defn- token-name->path-selector
  "Splits token-name into map with `:path` and `:selector` using `token-name->path`.

  `:selector` is the last item of the names path
  `:path` is everything leading up the the `:selector`."
  [token-name]
  (let [path-segments (get-token-path {:name token-name})
        last-idx (dec (count path-segments))
        [path [selector]] (split-at last-idx path-segments)]
    {:path (seq path)
     :selector selector}))

(defn token-name-path-exists?
  "Traverses the path from `token-name` down a `tokens-tree` and checks if a token at that path exists.

  It's not allowed to create a token inside a token. E.g.:
  Creating a token with

    {:name \"foo.bar\"}

  in the tokens tree:

    {\"foo\" {:name \"other\"}}"
  [token-name tokens-tree]
  (let [{:keys [path selector]} (token-name->path-selector token-name)
        path-target (reduce
                     (fn [acc cur]
                       (let [target (get acc cur)]
                         (cond
                           ;; Path segment doesn't exist yet
                           (nil? target) (reduced false)
                           ;; A token exists at this path
                           (:name target) (reduced true)
                           ;; Continue traversing the true
                           :else target)))
                     tokens-tree
                     path)]
    (cond
      (boolean? path-target) path-target
      (get path-target :name) true
      :else (-> (get path-target selector)
                (seq)
                (boolean)))))

(defn token-group-renames
  "The tokens of `type` in `tokens` (name to token) that renaming the
  group `node` to `new-name` moves, old name to new name. The names are
  worked out by path segment: renaming `primary` keeps the
  `primary-dark` in `primary.primary-dark`."
  [tokens type node new-name]
  (tsp/group-renames (keep (fn [[name token]] (when (= type (:type token)) name)) tokens)
                     (:path node)
                     (rename-path node new-name)))

(defn update-tokens-group
  "Updates the active tokens path when renaming a group node.
   - Filters tokens whose path matches the current path prefix
   - Replaces the token name with the new name
   - Updates the :path value in the token object

   active-tokens: map of token-name to token-object for all active tokens in the set
   current-path: the path of the group being renamed, e.g. \"foo.bar\"
   current-name: the current name of the group being renamed, e.g. \"bar\"
   new-name: the new name for the group being renamed, e.g. \"baz\"

   Returns a sequence of [name token] for each renamed token."
  [active-tokens current-path current-name new-name]
  (let [path-prefix (str/replace current-path current-name "")]
    (mapv (fn [[token-path token-obj]]
            (if (str/starts-with? token-path path-prefix)
              (let [new-token-path (str/replace token-path current-name new-name)
                    new-token-obj (-> token-obj
                                      (assoc :name new-token-path)
                                      (cond-> (:path token-obj)
                                        (assoc :path (str/replace (:path token-obj) current-name new-name))))]
                [new-token-path new-token-obj])
              [token-path token-obj]))
          active-tokens)))

;; === Import / Export from JSON format
;;
;; Token files are read and written by `tokenscript.document.read` and
;; `tokenscript.document.write`, which know the formats: DTCG (the 2022
;; drafts and the Format Module 2025.10), legacy and multi-set files.
;; This section maps its documents to a TokensLib and back: penpot's
;; token types, the keys of composite values, and the activation of
;; themes and sets.
;;
;; Small glossary:
;;  * decoded json: a json file decoded into a plain map with string keys
;;  * parse / import: build a TokensLib from decoded json
;;  * export: build decoded json from a TokensLib

(defn convert-dtcg-font-family
  "Convert font-family token value from DTCG format to internal format.
   - If value is a string, split it into a collection of font families
   - If value is already an array, keep it as is
   - Otherwise keep as is"
  [value]
  (cond
    (string? value) (cto/split-font-family value)
    (sequential? value) value
    :else value))

(defn convert-dtcg-typography-composite
  "Convert typography token value keys from DTCG format to internal format."
  [value]
  (if (map? value)
    (-> value
        (set/rename-keys cto/composite-dtcg-token-type->token-type)
        (select-keys cto/typography-keys)
        ;; Convert font-family values within typography composite tokens
        (d/update-when :font-family convert-dtcg-font-family))
    ;; Reference value
    value))

(def ^:private dtcg-shadow-keys
  {"offsetX" :offset-x
   "offsetY" :offset-y
   "blur" :blur
   "spread" :spread
   "color" :color
   "inset" :inset})

(def ^:private dtcg-shadow-keys-inverted
  (set/map-invert dtcg-shadow-keys))

(defn- shadow-with-dtcg-keys
  [shadow]
  (if (map? shadow)
    (set/rename-keys shadow dtcg-shadow-keys-inverted)
    shadow))

(defn- shadows-with-penpot-keys
  "Shadows read by `tokenscript.document.dtcg/read-shadow` with penpot's
  keys."
  [value]
  (if (sequential? value)
    (mapv (fn [shadow]
            (if (map? shadow)
              (-> (set/rename-keys shadow dtcg-shadow-keys)
                  (select-keys (vals dtcg-shadow-keys)))
              shadow))
          value)
    value))

(defn convert-dtcg-shadow-composite
  "Convert shadow token value from DTCG format to internal format. The
  value is read by `tokenscript.document.dtcg/read-shadow` first, which
  takes single shadows and the legacy `x`, `y` and `innerShadow`. A value
  already in the internal format, as plugins set it, is kept."
  [value]
  (shadows-with-penpot-keys
   (tsd/read-shadow (if (sequential? value)
                      (mapv shadow-with-dtcg-keys value)
                      (shadow-with-dtcg-keys value)))))

(defn- file-value->token-value
  "The token value of a value read from a file. The reader has already
  read shadows with `read-shadow`, so only their keys change."
  [token-type value]
  (case token-type
    :font-family (convert-dtcg-font-family value)
    :typography  (convert-dtcg-typography-composite value)
    :shadow      (shadows-with-penpot-keys value)
    value))

(defn- document-token
  "A penpot token from the token data of a document, or nil when penpot
  has no type for it."
  [token-name {:keys [type value description]}]
  (when-let [token-type (cto/dtcg-token-type->token-type type)]
    (make-token :name token-name
                :type token-type
                :value (file-value->token-value token-type value)
                :description description)))

(defn- document-token-path
  [{:keys [document]} set-name token-name]
  (if (= :multi-set document)
    (str set-name "." token-name)
    token-name))

(defn- dropped-properties
  "The properties of a token or group that penpot does not store; token
  descriptions are stored, group descriptions are not. The reader only
  keeps a token's `$extensions` when it is an object, so a malformed one
  goes unreported on a token, unlike on a group."
  [{:keys [description deprecated extensions properties]} group?]
  (cond-> (vec (keys properties))
    (and group? (some? description)) (conj "$description")
    (some? deprecated) (conj "$deprecated")
    (d/not-empty? extensions) (conj "$extensions")))

(defn- import-warnings
  "What penpot drops from a document: `:unknown-types` maps the tokens of
  types penpot does not have to their type, `:unsupported` lists the
  properties penpot does not store (`$extensions`, `$deprecated`, group
  descriptions, ...) and the tokens the reader dropped, as
  `{:property :path}`."
  [{:keys [sets issues] :as document}]
  (let [path (partial document-token-path document)]
    {:unknown-types
     (not-empty
      (into {}
            (for [{set-name :name :keys [tokens]} sets
                  [token-name {:keys [type]}] tokens
                  :when (nil? (cto/dtcg-token-type->token-type type))]
              [(path set-name token-name) type])))

     :unsupported
     (not-empty
      (vec (concat
            (for [{set-name :name :keys [tokens groups]} sets
                  [node-name data group?] (concat (map (fn [[k v]] [k v false]) tokens)
                                                  (map (fn [[k v]] [k v true]) groups))
                  property (dropped-properties data group?)]
              {:property property :path (path set-name node-name)})
            (for [{:keys [code data] :as issue} issues
                  :let [[property node-name]
                        (case code
                          (:dtcg/invalid-value :dtcg/invalid-node) ["$value" (:token-name data)]
                          :dtcg/missing-type ["$type" (:token-name data)]
                          :dtcg/invalid-name ["$root" (:token-name data)]
                          (:dtcg/invalid-extends :dtcg/circular-extends) ["$extends" (:group data)]
                          nil)]
                  :when property]
              {:property property :path (path (:set issue) node-name)}))))}))

(defn- activate-theme-path
  "Activates the theme at `theme-path` in `library`, deactivating the
  other themes of its group. The hidden theme, which holds the active
  sets of a file without themes, stays active."
  [library theme-path]
  (let [[group name] (split-theme-path theme-path)]
    (if-let [theme (get-theme-by-name library group name)]
      (let [group-paths (into #{}
                              (comp (filter #(= group (:group %)))
                                    (remove hidden-theme?)
                                    (map get-theme-path))
                              (get-themes library))]
        (TokensLib. (.-tree ^TokensLib library)
                    (.-sets ^TokensLib library)
                    (.-themes ^TokensLib library)
                    (-> (set/difference (.-active-themes ^TokensLib library) group-paths)
                        (conj (get-theme-path theme)))))
      library)))

(defn- document->tokens-lib
  "Builds a TokensLib from a document read by
  `tokenscript.document.read/read`. Sets a theme marks `:disabled` are
  not part of the theme."
  [{doc-sets :sets :keys [document themes active-themes active-sets]}]
  (let [xf-normalize-set-name (map normalize-set-name)

        sets
        (reduce (fn [sets {:keys [name tokens]}]
                  (assoc sets
                         (normalize-set-name name)
                         (into {}
                               (keep (fn [[token-name data]]
                                       (when-let [token (document-token token-name data)]
                                         [token-name token])))
                               tokens)))
                (d/ordered-map)
                doc-sets)

        themes
        (->> themes
             (map (fn [{:keys [id name group description is-source] theme-sets :sets}]
                    (make-token-theme
                     :id (or (uuid/parse* id) (uuid/next))
                     :name name
                     :group group
                     :description description
                     :is-source is-source
                     :external-id id
                     :sets (into #{}
                                 (comp (remove (comp #{:disabled} val))
                                       (map key)
                                       xf-normalize-set-name
                                       (filter #(contains? sets %)))
                                 theme-sets))))
             (not-empty))

        active-set-names
        (into #{} xf-normalize-set-name active-sets)

        active-theme-names
        (or (not-empty (vec (distinct active-themes)))
            [hidden-theme-path])]

    (when (if (= :single-set document)
            (every? empty? (vals sets))
            (and (empty? sets) (empty? themes)))
      (throw (ex-info "the file doesn't contain any tokens"
                      {:error/code :error.import/no-token-files-found})))

    (as-> (make-tokens-lib) library
      (reduce-kv (fn [library name tokens]
                   (add-set library (make-token-set :name name :tokens tokens)))
                 library
                 sets)
      (update-theme library hidden-theme-id #(assoc % :sets active-set-names))
      (reduce add-theme library themes)
      (reduce activate-theme-path library active-theme-names))))

(defn import-decoded-json
  "Reads a decoded token file into a TokensLib, guessing its format. The
  `file-name` is the set name when the file contains a single set.
  Returns `{:tokens-lib lib :unknown-types .. :unsupported ..}`, see
  `import-warnings`."
  [decoded-json file-name]
  (let [document (tsr/read decoded-json {:set-name file-name})]
    (assoc (import-warnings document)
           :tokens-lib (document->tokens-lib document))))

;; FIXME: remove `-json` suffix
(defn parse-decoded-json
  "Like `import-decoded-json`, the TokensLib only."
  [decoded-json file-name]
  (:tokens-lib (import-decoded-json decoded-json file-name)))

;; FIXME: remove `-json` suffix
(defn parse-multi-set-dtcg-json
  "Parse a decoded json file with multi sets into a TokensLib, also when
  it has no `$themes` and no `$metadata`."
  [decoded-json]
  (document->tokens-lib (tsr/read decoded-json {:multi-set? true})))

(defn read-multi-set-dtcg
  "Read penpot multi-set dctg tokens. Accepts string or JSON decoded
  data (without any case transformation). Used as schema decoder and
  in the SDK."
  [data]
  (if (tokens-lib? data)
    data
    (let [data (if (string? data)
                 (json/decode data :key-fn identity)
                 data)
          data #?(:cljs (if (object? data)
                          (json/->clj data :key-fn identity)
                          data)
                  :clj data)]
      (parse-multi-set-dtcg-json data))))

(defn- typography-token->dtcg-token
  [value]
  (if (map? value)
    (reduce-kv
     (fn [acc k v]
       (if (contains? cto/typography-keys k)
         (assoc acc (cto/composite-token-type->dtcg-token-type k) v)
         acc))
     {} value)
    value))

(defn- shadow-token->dtcg-token
  "Convert shadow token value from internal format to DTCG format."
  [value]
  (if (sequential? value)
    (mapv (fn [shadow]
            (if (map? shadow)
              (-> shadow
                  (set/rename-keys dtcg-shadow-keys-inverted)
                  (select-keys (keys dtcg-shadow-keys)))
              shadow))
          value)
    value))

(defn- token->document-token
  [token]
  {:value (cond-> (:value token)
            (= :typography (:type token)) typography-token->dtcg-token
            (= :shadow (:type token)) shadow-token->dtcg-token)
   :type (cto/token-type->dtcg-token-type (:type token))
   :description (:description token)})

(defn- token-theme->document-theme
  [token-theme]
  (d/without-nils
   {:id (:external-id token-theme)
    :name (:name token-theme)
    :group (:group token-theme)
    :description (:description token-theme)
    :is-source (:is-source token-theme)
    :sets (zipmap (:sets token-theme) (repeat :enabled))}))

(defn- legacy-activation
  "Active theme paths and set names from the lib's own active themes,
  for printing and serialization without a TokensStatus."
  [tokens-lib]
  (let [active-themes (get-legacy-active-themes tokens-lib)]
    [(disj active-themes hidden-theme-path)
     (into #{}
           (comp (filter #(contains? active-themes (get-theme-path %)))
                 (mapcat :sets))
           (get-themes tokens-lib))]))

(defn- status-activation
  "Active theme paths and set names from a TokensStatus."
  [tokens-lib tokens-status]
  (let [active-set-ids (ctos/get-active-set-ids tokens-status)]
    [(into #{}
           (comp (map #(get-theme tokens-lib %))
                 (filter some?)
                 (map get-theme-path)
                 (remove #(= % hidden-theme-path)))
           (ctos/get-active-theme-ids tokens-status))
     (into #{}
           (comp (filter #(contains? active-set-ids (get-id %)))
                 (map get-name))
           (get-sets tokens-lib))]))

(defn- tokens-lib->document
  [tokens-lib [active-themes active-sets]]
  {:sets (mapv (fn [token-set]
                 {:name (get-name token-set)
                  :tokens (d/update-vals (get-tokens- token-set) token->document-token)})
               (get-sets tokens-lib))
   :themes (into []
                 (comp (filter #(and (instance? TokenTheme %) (not (hidden-theme? %))))
                       (map token-theme->document-theme))
                 (tree-seq d/ordered-map? vals (get-theme-tree tokens-lib)))
   :active-themes active-themes
   :active-sets active-sets})

(defn export-dtcg-multi-file
  "Convert a TokensLib into a plain clojure map, suitable to be encoded
  as multiple json files, one per set plus `$themes.json` and
  `$metadata.json`. Options: `:profile`, `:default` or `:dtcg` for
  DTCG 2025.10 values and types, see `tokenscript.document.write/write`.
  A `:dtcg` file is not meant to import back unchanged: tokens come back
  with their DTCG type and value, a spacing token as a dimension, `4` as
  `4px` and `rgb(255, 0, 0)` as `#ff0000`."
  ([tokens-lib tokens-status]
   (export-dtcg-multi-file tokens-lib tokens-status nil))
  ([tokens-lib tokens-status opts]
   (tsw/write-files (tokens-lib->document tokens-lib (status-activation tokens-lib tokens-status))
                    opts)))

(defn export-dtcg-json
  "Convert a TokensLib into a plain clojure map, suitable to be encoded
  as a multi sets json string, or nil for an empty lib. Options as in
  `export-dtcg-multi-file`."
  ([tokens-lib]
   (when-not (empty-lib? tokens-lib)
     (tsw/write (tokens-lib->document tokens-lib (legacy-activation tokens-lib)))))
  ([tokens-lib tokens-status]
   (export-dtcg-json tokens-lib tokens-status nil))
  ([tokens-lib tokens-status opts]
   (when-not (empty-lib? tokens-lib)
     (tsw/write (tokens-lib->document tokens-lib (status-activation tokens-lib tokens-status))
                opts))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SERIALIZATION (TRANSIT)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Serialization used for communicate data in transit between backend
;; and the frontend

(defn- tokens-lib->transit
  "A library with its sets in an ObjectsMap is sent as it is held, so
  its sets travel as the text they are stored as. It goes under its own
  tag, `penpot/tokens-lib/v2`, so a client that only knows
  `penpot/tokens-lib` doesn't take it for the older form."
  [^TokensLib lib]
  (if (wrapped-sets? lib)
    {:tree (.-tree lib)
     :sets (.-sets lib)
     :themes (.-themes lib)
     :active-themes (.-active-themes lib)}
    (datafy lib)))

(defn- transit-v2->tokens-lib
  "The backend reads every set of a library a client sends and checks
  it; the frontend reads each set of a library from the backend when it
  is first used."
  [{:keys [tree sets themes active-themes]}]
  #?(:clj  (check (TokensLib. tree (into {} sets) themes active-themes))
     :cljs (TokensLib. tree sets themes active-themes)))

(t/add-handlers!
 {:id "penpot/tokens-lib"
  :class TokensLib
  :tfn #(if (wrapped-sets? %) "penpot/tokens-lib/v2" "penpot/tokens-lib")
  :wfn tokens-lib->transit
  :rfn #(make-tokens-lib %)}

 {:id "penpot/tokens-lib/v2"
  :rfn transit-v2->tokens-lib}

 {:id "penpot/token-set"
  :class TokenSet
  :wfn datafy
  :rfn #(make-token-set %)}

 {:id "penpot/token-theme"
  :class TokenTheme
  :wfn datafy
  :rfn #(map->TokenTheme %)}

 {:id "penpot/token"
  :class Token
  :wfn datafy
  :rfn #(map->Token %)})

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; MIGRATIONS HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn update-all-tokens
  "Walk through all tokens in the library and apply the given function to them.
   The function receives the library, the set and the token as arguments,
   and should return the updated token."
  [tokens-lib update-fn]
  (let [update-one-set
        (fn [lib set]
          (reduce (fn [lib' token]
                    (update-token lib'
                                  (get-id set)
                                  (get-id token)
                                  #(update-fn lib'
                                              (get-set lib' (get-id set))
                                              %)))
                  lib
                  (vals (get-tokens lib (get-id set)))))]
    (reduce (fn [lib set]
              (update-one-set lib set))
            tokens-lib
            (get-sets tokens-lib))))

(defn update-all-themes
  "Walk through all themes in the library and apply the given function to them.
   The function receives the library and the theme as arguments,
   and should return the updated theme."
  [tokens-lib update-fn]
  (reduce (fn [lib theme]
            (update-theme lib
                          (get-id theme)
                          #(update-fn lib %)))
          tokens-lib
          (get-themes tokens-lib)))

(defn fix-duplicate-token-set-ids
  "Given an instance of TokensLib fixes it internal sets data structure
  for ensure each set has unique id;

  Specific function for file data migrations"
  [tokens-lib]
  (let [seen-ids
        (volatile! #{})

        migrate-set-node
        (fn recurse [node]
          (if (token-set? node)
            (if (contains? @seen-ids (get-id node))
              (-> (datafy node)
                  (assoc :id (uuid/next))
                  (map->token-set))
              (do
                (vswap! seen-ids conj (get-id node))
                node))
            (d/update-vals node recurse)))]

    (some-> tokens-lib
            (-> (datafy)
                (update :sets d/update-vals migrate-set-node)
                (map->tokens-lib)
                (check)))))

(defn fix-missing-sets-in-themes
  [tokens-lib]
  (let [existing-set-names (into #{} (map get-name) (get-sets tokens-lib))
        fix-theme-sets
        (fn [_ theme]
          (let [current-sets (:sets theme)
                valid-sets   (clojure.set/intersection current-sets existing-set-names)]
            (if-not (= valid-sets current-sets)
              (assoc theme :sets valid-sets)
              theme)))]

    (update-all-themes tokens-lib fix-theme-sets)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SERIALIZATION (FRESIAN)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Serialization used for the internal storage on the file data, it
;; uses and, space and cpu efficient fresian serialization.

#?(:clj
   (defn- migrate-to-v1-2
     "Migrate the TokensLib data structure internals to v1.2 version; it
     expects input from v1.1 version"
     [{:keys [themes] :as params}]

     (let [;; Ensure we have at least a hidden theme
           themes
           (ensure-hidden-theme themes)

           ;; Ensure we add an :id field for each existing theme
           themes
           (reduce (fn [acc group-id]
                     (update acc group-id
                             (fn [themes]
                               (reduce (fn [themes theme-id]
                                         (update themes theme-id
                                                 (fn [theme]
                                                   (if (get theme :id)
                                                     theme
                                                     (assoc theme :id (str (uuid/next)))))))
                                       themes
                                       (keys themes)))))
                   themes
                   (keys themes))]
       (assoc params :themes themes))))

#?(:clj
   (defn- migrate-to-v1-3
     "Migrate the TokensLib data structure internals to v1.3 version; it
      expects input from v1.2 version"
     [{:keys [sets themes] :as params}]
     (let [migrate-token
           (fn [token]
             (assoc token :id (uuid/next)))

           migrate-set-node
           (fn recurse [node]
             (if (token-set-legacy? node)
               (make-token-set
                (assoc node
                       :id (uuid/next)
                       :tokens (d/update-vals (:tokens node) migrate-token)))
               (d/update-vals node recurse)))

           sets
           (d/update-vals sets migrate-set-node)

           migrate-theme
           (fn [theme]
             (if (get theme :external-id)
               theme
               (if (hidden-theme? theme)
                 (assoc theme
                        :id uuid/zero
                        :external-id "")
                 ;; Rename the :id field to :external-id, and add a
                 ;; new :id that is the same as the old if if this is an
                 ;; uuid, else a new uuid is generated.
                 (assoc theme
                        :id (or (uuid/parse* (:id theme))
                                (uuid/next))
                        :external-id (:id theme)))))

           migrate-theme-group
           (fn [group]
             (d/update-vals group migrate-theme))

           themes
           (d/update-vals themes migrate-theme-group)]

       (assoc params
              :themes themes
              :sets sets))))

#?(:clj
   (defn- migrate-to-v1-4
     "Migrate the TokensLib data structure internals to v1.4 version; it
      expects input from v1.3 version"
     [params]
     (let [migrate-set-node
           (fn recurse [node]
             (cond
               (token-set-legacy? node)
               (make-token-set node)

               (token-set? node)
               node

               :else
               (d/update-vals node recurse)))]

       (update params :sets d/update-vals migrate-set-node))))

#?(:clj
   (defn- read-tokens-lib-v1-1
     "Reads the tokens lib data structure and ensures that hidden
     theme exists and adds missing ID on themes"
     [r]
     (let [sets          (fres/read-object! r)
           themes        (fres/read-object! r)
           active-themes (fres/read-object! r)]

       (-> {:sets sets
            :themes themes
            :active-themes active-themes}
           (migrate-to-v1-2)
           (migrate-to-v1-3)
           (migrate-to-v1-4)
           (map->tokens-lib)))))

#?(:clj
   (defn- read-tokens-lib-v1-2
     "Reads the tokens lib data structure and add ids to tokens, sets and themes."
     [r]
     (let [sets          (fres/read-object! r)
           themes        (fres/read-object! r)
           active-themes (fres/read-object! r)]

       (-> {:sets sets
            :themes themes
            :active-themes active-themes}
           (migrate-to-v1-3)
           (migrate-to-v1-4)
           (map->tokens-lib)))))

#?(:clj
   (defn- read-tokens-lib-v1-3
     "Reads the tokens lib data structure and removes the TokenSetLegacy data type,
      needed for a temporary migration step."
     [r]
     (let [sets          (fres/read-object! r)
           themes        (fres/read-object! r)
           active-themes (fres/read-object! r)]

       (-> {:sets sets
            :themes themes
            :active-themes active-themes}
           (migrate-to-v1-4)
           (map->tokens-lib)))))

#?(:clj
   (defn- write-tokens-lib
     "A library with its sets in an ObjectsMap is written as it is held
     (v1.5), so the sets that were not read go out as the text they came
     in as. Any other library is written with the sets in the tree
     (v1.4), which a backend without the feature reads."
     [_ w ^TokensLib o]
     (if (wrapped-sets? o)
       (do
         (fres/write-tag! w "penpot/tokens-lib/v1.5" 4)
         (fres/write-object! w (.-tree o))
         (fres/write-object! w (.-sets o))
         (fres/write-object! w (.-themes o))
         (fres/write-object! w (.-active-themes o)))
       (do
         (fres/write-tag! w "penpot/tokens-lib/v1.4" 3)
         (fres/write-object! w (resolve-set-tree (.-tree o) (.-sets o)))
         (fres/write-object! w (.-themes o))
         (fres/write-object! w (.-active-themes o))))))

#?(:clj
   (defn- read-tokens-lib
     [r]
     (let [sets          (fres/read-object! r)
           themes        (fres/read-object! r)
           active-themes (fres/read-object! r)]
       (map->tokens-lib {:sets sets
                         :themes themes
                         :active-themes active-themes}))))

#?(:clj
   (defn- read-tokens-lib-v1-5
     [r]
     (let [tree          (fres/read-object! r)
           sets          (fres/read-object! r)
           themes        (fres/read-object! r)
           active-themes (fres/read-object! r)]
       (TokensLib. tree sets themes active-themes))))

#?(:clj
   (fres/add-handlers!
    {:name "penpot/token/v1"
     :class Token
     :wfn (fn [n w o]
            (fres/write-tag! w n 1)
            (fres/write-object! w (into {} o)))
     :rfn (fn [r]
            (let [obj (fres/read-object! r)]
              (make-token obj)))}

    {:name "penpot/token-set/v1"
     :rfn (fn [r]
            (let [obj (fres/read-object! r)]
              (map->TokenSetLegacy obj)))}

    {:name "penpot/token-set/v2"
     :class TokenSet
     :wfn (fn [n w o]
            (fres/write-tag! w n 1)
            (fres/write-object! w (datafy o)))
     :rfn (fn [r]
            (let [obj (fres/read-object! r)]
              (make-token-set obj)))}

    {:name "penpot/token-theme/v1"
     :class TokenTheme
     :wfn (fn [n w o]
            (fres/write-tag! w n 1)
            (fres/write-object! w (into {} o)))
     :rfn (fn [r]
            (let [obj (fres/read-object! r)]
              (make-token-theme obj)))}

    {:name "penpot/tokens-lib/v1.1"
     :rfn read-tokens-lib-v1-1}

    {:name "penpot/tokens-lib/v1.2"
     :rfn read-tokens-lib-v1-2}

    {:name "penpot/tokens-lib/v1.3"
     :rfn read-tokens-lib-v1-3}

    ;; CURRENT TOKENS LIB READERS & WRITTER
    {:name "penpot/tokens-lib/v1.4"
     :class TokensLib
     :wfn write-tokens-lib
     :rfn read-tokens-lib}

    {:name "penpot/tokens-lib/v1.5"
     :rfn read-tokens-lib-v1-5}))
