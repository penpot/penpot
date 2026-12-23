;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.logic.tokenscript
  "Resolves tokens with the tokenscript interpreter (`tokenscript.core`,
  from penpot/tokenscript-interpreter), for the workspace and for the
  readers of a file (viewer, exporter, thumbnails).

  `resolve-tokens` takes the usual map of token name to token and returns
  the same map with `:resolved-value` (a value ready for shape attributes:
  numbers in pixels, colors as hex strings, composites as maps),
  `:resolved-symbol` (the tokenscript value, see `tokenscript.symbols`)
  and `:errors` added to each token. Errors are data, maps with
  `:error/code` and the `:error/value` that caused them; the workspace
  adds the messages to show. `resolve-sets` takes ordered token sets
  instead of a merged map.

  Resolution is incremental: the interpreter state of the last calls is
  kept, and a call re-resolves and converts only the tokens that changed
  since the previous one and the tokens depending on them."
  (:require
   [app.common.data :as d]
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.common.types.token :as cto]
   [cuerdas.core :as str]
   [tokenscript.config :as tscfg]
   [tokenscript.core :as tsc]
   [tokenscript.errors :as tse]
   [tokenscript.processor :as tsp]
   [tokenscript.symbols :as sym]))

(defn- error
  "Error of the resolution of a token, with the `value` that caused it."
  ([code] {:error/code code})
  ([code value] {:error/code code :error/value value}))

;; Units ----------------------------------------------------------------------

(def ^:dynamic *base-font-size*
  "Pixels of one rem."
  16)

(def ^:private length-units
  "Lengths take pixels and rems, and a rem is `*base-font-size*` pixels
  (see `length->number`). A plain number is in pixels."
  {"px" "px" "rem" "px"})

(def ^:private token-units
  "The units each token type takes, and the unit each one converts to.
  Any other unit (`em`, `vw`, `pt`, `deg`) is an error. A percentage
  stays a percentage. Letter spacing takes none, since it would depend
  on the font size. Types left out, like rotation and opacity, take what
  the interpreter's own checks allow."
  (let [with-percent (assoc length-units "%" "%")]
    {"dimension"     with-percent
     "sizing"        with-percent
     "spacing"       with-percent
     "borderRadius"  with-percent
     "fontSizes"     with-percent
     "lineHeights"   with-percent
     "borderWidth"   length-units
     "letterSpacing" length-units
     "duration"      {"ms" "ms" "s" "ms"}}))

(def ^:private config
  (delay (tscfg/accept-units (tsc/default-config) token-units)))

;; Value conversion -----------------------------------------------------------

(defn- length->number
  "The number of a value with a unit, in the unit its type takes it as:
  a rem is `*base-font-size*` pixels, so `2rem` is 32 by default. Every
  length type converts the same way, so the value's type doesn't matter
  here."
  [v]
  (let [n (sym/value v)]
    (if (= "rem" (:unit v))
      (* n *base-font-size*)
      n)))

(defn- color->hex-string
  "Hex string of a color symbol (`#rrggbbaa` when it has alpha)."
  [color]
  (sym/to-string (tsc/color->hex color)))

(defn- symbol->value
  "Converts a resolved tokenscript value into the shape used by shape
  attributes and the token forms:

    - colors: hex strings (alpha as `#rrggbbaa`)
    - `rem` values: pixels (`*base-font-size*` per rem, see `token-units`)
    - other numbers with unit: the number (`120%` is 120; the types that
      take a fraction convert it with `fraction->value`)
    - structured tokens (typography, shadows): maps with keyword keys and
      vectors
    - null: nil"
  [v]
  (let [entries->map (fn [entries]
                       (into {} (map (fn [[k v]] [(keyword k) (symbol->value v)])) entries))]
    (cond
      (nil? v) nil
      (sym/null? v) nil
      (sym/token? v) (let [content (sym/value v)]
                       (if (map? content)
                         (entries->map content)
                         (mapv symbol->value content)))
      (sym/list? v) (mapv symbol->value (sym/value v))
      (sym/dictionary? v) (entries->map (sym/value v))
      (sym/color? v) (color->hex-string v)
      (sym/number-with-unit? v) (length->number v)
      (sym/symbol? v) (sym/value v)
      :else v)))

;; Value validation -----------------------------------------------------------
;;
;; Tokenscript resolves any expression; these are the Penpot level checks
;; on the resolved value of each token type (ranges, allowed keywords,
;; composite shapes) that decide whether a token can be applied.

(defn- words->string
  "Font weights are strings: values like `700 Italic` resolve to a list of
  words and `700` to a number."
  [v]
  (cond
    (sequential? v) (str/join " " (map str v))
    (number? v) (str v)
    :else v))

(defn- font-family->vector
  "Font families are always a flat vector of family names, also when the
  value is a single name or references a font family token."
  [v]
  (cond
    (string? v) [v]
    (sequential? v) (vec (flatten v))
    :else v))

(defn- keyword->value
  "Text case and text decoration are keywords in any letter case:
  `Capitalize` is `capitalize`. An unknown word is kept as written."
  [keywords v]
  (let [k (when (string? v) (str/lower (str/trim v)))]
    (if (contains? keywords k) k v)))

(def ^:private text-case->value
  (partial keyword->value cto/text-case-values))

(def ^:private text-decoration->value
  (partial keyword->value cto/text-decoration-values))

(defn- percent?
  [s]
  (and (sym/number-with-unit? s) (= "%" (:unit s))))

(defn- fraction->value
  "Opacities and line heights are fractions: `50%` is `0.5`. The other
  types take the number of a percentage, `120%` is a font size of 120.
  Unlike Style Dictionary, tokenscript computes a percentage multiplied
  or divided by a number as a factor: `50% * 3` is 1.5 in every type,
  not 150."
  [s]
  (if (percent? s)
    (/ (sym/value s) 100)
    (symbol->value s)))

(defn- duration->value
  "Durations are in milliseconds, also the ones without a unit. With the unit of
  another thing the result is a text, that is not valid."
  [s]
  (if (sym/number-with-unit? s)
    (case (:unit s)
      "ms" (sym/value s)
      "s"  (* 1000 (sym/value s))
      (str (sym/value s) (:unit s)))
    (symbol->value s)))

(defn- line-height->ratio
  "Line heights in pixels or rems are stored relative to the font size.
  Returns the ratio or an error when the font size is not available."
  [line-height font-size]
  (if (and (sym/number-with-unit? line-height) (contains? length-units (:unit line-height)))
    (if (number? font-size)
      {:value (/ (length->number line-height) font-size)}
      {:error (error :error.style-dictionary/composite-line-height-needs-font-size font-size)})
    {:value (fraction->value line-height)}))

(defn- typography->value
  "Converts a resolved typography composite, adjusting the fields the
  text attributes expect. With `line-height-ratio` a line height in
  pixels or rems is converted relative to the font size."
  [s line-height-ratio]
  (let [value (symbol->value s)]
    (if-not (map? value)
      {:value value}
      (let [value       (cond-> value
                          (contains? value :font-family) (update :font-family font-family->vector)
                          (contains? value :font-weight) (update :font-weight words->string)
                          (contains? value :text-case) (update :text-case text-case->value)
                          (contains? value :text-decoration) (update :text-decoration text-decoration->value))
            fields      (when (sym/token? s) (sym/value s))
            line-height (when-let [line-height (get fields "line-height")]
                          (if line-height-ratio
                            (line-height->ratio line-height (:font-size value))
                            {:value (fraction->value line-height)}))]
        (if-let [error (:error line-height)]
          {:error error}
          {:value (cond-> value
                    (some? line-height) (assoc :line-height (:value line-height)))})))))

(defn- convert-value
  "Converts the resolved symbol of a token to the value shape expected by
  its type. Returns `{:value v}` or `{:error e}`. Options:

    :line-height-ratio convert typography line heights in pixels to a
                       ratio of the font size (default true)"
  ([type s] (convert-value type s nil))
  ([type s {:keys [line-height-ratio] :or {line-height-ratio true}}]
   (case type
     :typography      (typography->value s line-height-ratio)
     :font-family     {:value (font-family->vector (symbol->value s))}
     :font-weight     {:value (words->string (symbol->value s))}
     :text-case       {:value (text-case->value (symbol->value s))}
     :text-decoration {:value (text-decoration->value (symbol->value s))}
     :opacity         {:value (fraction->value s)}
     :duration        {:value (duration->value s)}
     {:value (symbol->value s)})))

(defn- convert-token-value
  "`convert-value` for a token: a failing conversion (e.g. a color that
  cannot be written as hex) is an error of that token, not of the whole
  resolution."
  [{:keys [type value]} s]
  (try
    (convert-value type s)
    (catch :default _
      {:error (error :error.style-dictionary/invalid-token-value value)})))

(defn plugin-value
  "Resolved value of a token as exposed by the plugin API: like
  `:resolved-value` but with typography line heights left as resolved."
  [{:keys [type resolved-symbol]}]
  (when (some? resolved-symbol)
    (:value (convert-value type resolved-symbol {:line-height-ratio false}))))

(defn- validate-value
  "Returns a Penpot error for the resolved `value` of `token`, or nil when
  it is acceptable. The interpreter validates the kind of value of each
  type; these are the Penpot specific limits on top."
  [{:keys [type]} value]
  (if (and (number? value) (cto/number-out-of-bounds? value))
    (error :error.token/number-too-large value)
    (case type
      :text-decoration
      (when-not (and (string? value) (cto/valid-text-decoration value))
        (error :error.style-dictionary/invalid-token-value-text-decoration value))

      :duration
      (when-not (and (number? value) (<= 0 value))
        (error :error.style-dictionary/invalid-token-value value))

      :cubic-bezier
      (when-not (cto/valid-cubic-bezier? value)
        (error :error.style-dictionary/invalid-token-value (if (sequential? value) (str/join ", " value) value)))

      :font-weight
      (when-not (cto/valid-font-weight-variant (str value))
        (error :error.style-dictionary/invalid-token-value-font-weight value))

      :font-family
      (when-not (or (string? value) (and (sequential? value) (every? string? value)))
        (error :error.style-dictionary/invalid-token-value-font-family value))

      nil)))

;; Errors ---------------------------------------------------------------------

(defn- missing-reference-of
  "Missing token name behind an issue, if the root cause is a missing
  token or a token without a value."
  [{:keys [code data]}]
  (case code
    :processor/token-not-found (:token-name data)
    :interpreter/unknown-reference (:reference data)
    :processor/dependency-error (let [cause (:cause data)]
                                  (when (contains? #{:processor/token-not-found :penpot/empty-value} (:code cause))
                                    (get-in cause [:data :token-name])))
    nil))

(defn- circular?
  [{:keys [code data]}]
  (or (= :processor/circular-dependency code)
      (= :processor/circular-dependency (get-in data [:cause :code]))))

(defn- infinite-value
  "Infinite number behind an issue, if the root cause is a value that
  resolves to infinity."
  [{:keys [code data] :as issue}]
  (let [root (if (= :processor/dependency-error code)
               (:cause data)
               issue)]
    (when (= :symbols/non-finite-number (:code root))
      (case (get-in root [:data :value])
        :infinity ##Inf
        :-infinity ##-Inf
        nil))))

(defn- issue->error
  "Maps a tokenscript issue to a Penpot token error. The interpreter only
  reports codes and data; the messages are Penpot's. Codes without a
  message of their own are an invalid value."
  [{:keys [code data] :as issue} value]
  (cond
    (= :penpot/empty-value code)
    (error :error.token/empty-input)

    (circular? issue)
    (error :error.token/circular-reference nil)

    (missing-reference-of issue)
    (error :error.style-dictionary/missing-reference [(missing-reference-of issue)])

    (infinite-value issue)
    (error :error.token/number-too-large (infinite-value issue))

    :else
    (case code
      (:operations/division-by-zero :functions/division-by-zero)
      (error :error.token/division-by-zero nil)

      :operations/cannot-mix-units
      (error :error.token/incompatible-units (:units data))

      :operations/cannot-compare-units
      (error :error.token/incompatible-units [(:unit-a data) (:unit-b data)])

      :interpreter/unknown-function
      (error :error.token/unknown-function (:function-name data))

      :processor/token-name-collision
      (error :error.token/name-collision (:token-name data))

      (:functions/argument-out-of-range :functions/invalid-base)
      (error :error.token/function-argument-out-of-range (:function-name data))

      (error :error.style-dictionary/invalid-token-value value))))

(defn- unit-error
  "A unit the token's type doesn't take (see `token-units`). Typography
  and shadow tokens keep the message of their type, except for a
  percentage, which is not allowed anywhere it fails."
  [{:keys [code data]} {:keys [type value]}]
  (when (= "INVALID_UNIT" code)
    (cond
      (= "%" (:unit data))
      (error :error.style-dictionary/value-with-percent value)

      (not (contains? #{:typography :shadow} type))
      (error :error.style-dictionary/invalid-token-value value))))

(defn- validation-error
  "Maps a failed token type validation of the interpreter (an issue with
  an `INVALID_<TYPE>_<REASON>` code) to the Penpot error of the token's
  type."
  [{:keys [code] :as issue} {:keys [type value] :as token}]
  (or
   (unit-error issue token)
   (case type
     :opacity (error :error.style-dictionary/invalid-token-value-opacity value)
     :stroke-width (error :error.style-dictionary/invalid-token-value-stroke-width value)
     :text-case (error :error.style-dictionary/invalid-token-value-text-case value)
     :text-decoration (error :error.style-dictionary/invalid-token-value-text-decoration value)
     :font-weight (error :error.style-dictionary/invalid-token-value-font-weight value)
     :font-family (error :error.style-dictionary/invalid-token-value-font-family value)
     :typography (error :error.style-dictionary/invalid-token-value-typography value)
     :shadow (error :error.style-dictionary/invalid-token-value-shadow value)
     (if (= "INVALID_NUMBER_UNIT" code)
       (error :error.style-dictionary/value-with-units value)
       (error :error.style-dictionary/invalid-token-value value)))))

(defn- token-errors
  [issues token]
  (->> issues
       (keep (fn [issue]
               (cond
                 (tse/error-map? issue) (issue->error issue (:value token))
                 (= :tokenscript/issue (:type issue)) (validation-error issue token))))
       (seq)))

;; Resolution -----------------------------------------------------------------

(defn- quote-font-family
  "Quotes a font family name so tokenscript reads it as one string instead
  of parsing its words (`Red` would become a color, `2P` a number and a
  word). Entries with a token reference or already quoted are kept."
  [family]
  (cond
    (or (not (string? family))
        (seq (cto/find-token-value-references family))
        (re-matches #"^(['\"]).*\1$" family))
    family

    (not (str/includes? family "\""))
    (str "\"" family "\"")

    (not (str/includes? family "'"))
    (str "'" family "'")

    :else
    family))

(defn- quote-font-families
  "Quotes each family of `value`, a list of families or a string of them
  separated by commas."
  [value]
  (cond
    (string? value) (mapv quote-font-family (cto/split-font-family value))
    (sequential? value) (mapv quote-font-family value)
    :else value))

(defn- quote-font-weight
  "Quotes a font weight name so tokenscript reads it as text: `black` is
  also a color name, on its own or in `Extra black italic`. Numbers and
  references are kept."
  [value]
  (if (and (string? value)
           (contains? cto/font-weight-map (:variant (cto/parse-font-weight value))))
    (str "\"" value "\"")
    value))

(defn- read-token
  "Token reader for the interpreter: the value and the type of a Penpot
  token. Types are passed by their DTCG names, which the interpreter's
  bundled token types validate. A token without a value fails with
  `:penpot/empty-value`, so the tokens referencing it fail too."
  [{:keys [type value] token-name :name}]
  (if (nil? value)
    (tse/error-map :penpot/empty-value {:data {:token-name token-name}})
    (cond-> {:value (case type
                      :font-family (quote-font-families value)
                      :font-weight (quote-font-weight value)
                      :typography (cond-> value
                                    (map? value) (-> (d/update-when :font-family quote-font-families)
                                                     (d/update-when :font-weight quote-font-weight)))
                      value)}
      (some? type) (assoc :type (get cto/token-type->dtcg-token-type type (name type))))))

(defn- write-token
  "Token writer for the interpreter: `token` with `:resolved-value` and
  `:resolved-symbol`, or `:errors`, from its resolved symbol `s` and its
  `issues`. The interpreter keeps these in `:output` and runs the writer
  only for the tokens an operation changed."
  [token s issues]
  (if-let [errors (token-errors issues token)]
    (assoc token :errors (vec errors))
    (let [{:keys [value error]} (convert-token-value token s)]
      (if-let [error (or error (validate-value token value))]
        (assoc token :errors [error])
        (assoc token
               :resolved-value value
               :resolved-symbol s)))))

(defn- resolve-sets*
  "Resolves `sets` starting from `prev`, the previous resolution (nil for
  the first). The sets go to the interpreter as they are, with
  `read-token` and `write-token`; it merges them, and from `prev` it
  looks only into the sets that are not the same objects, re-resolves
  only what changed and writes only those tokens into its `:output`."
  [sets prev]
  (let [tpoint (ct/tpoint-ms)
        result (if prev
                 (tsp/set-sets (:state prev) sets)
                 (tsc/build sets {:config @config :token-reader read-token :token-writer write-token}))]
    (l/dbg :hint "tokenscript/resolve-sets" :elapsed (tpoint) :changed (count (:changed result)))
    {:sets sets
     :base-font-size *base-font-size*
     :state (:state result)
     :output (:output result)}))

(def ^:private cache-size
  "Resolutions kept with their interpreter state (see `resolve-sets`): the
  sidebar, the forms and the propagation resolve the same sets. Entries are
  values, and only the ones with the current `*base-font-size*` are used."
  8)

(defonce ^:private cache (volatile! []))

(defn- same-sets?
  "Whether `a` and `b` hold the same set keys and the same tokens maps by
  identity, the common case of a repeated call."
  [a b]
  (or (identical? a b)
      (and (= (count a) (count b))
           (every? true? (map (fn [[ka ta] [kb tb]] (and (= ka kb) (identical? ta tb))) a b)))))

(defn- current-entries
  "Cached entries resolved with the current `*base-font-size*`."
  []
  (filter #(= *base-font-size* (:base-font-size %)) @cache))

(defn- cached-entry
  [sets]
  (some #(when (same-sets? (:sets %) sets) %) (current-entries)))

(defn- remember
  "Puts `entry` first, dropping the oldest beyond `cache-size`."
  [entry]
  (vswap! cache (fn [entries]
                  (into [entry]
                        (comp (remove #(identical? % entry)) (take (dec cache-size)))
                        entries)))
  entry)

(defn- base-entry
  "Entry to resolve `sets` from: the most recent one with the same set ids
  in the same order, so that only the changed sets are looked into, else
  the most recent one sharing a set id. Nil when none does: resolving
  from an unrelated state costs more than building from scratch."
  [sets]
  (let [entries (current-entries)
        ids (mapv first sets)
        id-set (set ids)]
    (or (some #(when (= ids (mapv first (:sets %))) %) entries)
        (some #(when (some (fn [[k]] (contains? id-set k)) (:sets %)) %) entries))))

(defn resolve-sets
  "Resolves the ordered token `sets`, `[[set-id tokens] ..]`, where `tokens`
  maps token names to tokens and a name defined by several sets is taken
  from the last one (see `cfo/get-active-token-sets`). Returns a map of the
  names to their tokens with `:resolved-value` and `:resolved-symbol`, or
  `:errors`, added.

  Resolutions are incremental: the interpreter state of the last few
  calls is kept. A call looks only into the sets that are not the same
  objects as before, re-resolves the tokens in them that are not the same
  objects and the tokens referencing them, and converts only those. Every
  other entry of the output is the previous object."
  [sets]
  (:output (remember (or (cached-entry sets)
                         (resolve-sets* sets (base-entry sets))))))

(defn resolve-tokens
  "Resolves `tokens` (a map of token name to token), as one set. Returns
  the tokens with `:resolved-value` or `:errors` added. See `resolve-sets`."
  [tokens]
  (if (empty? tokens)
    {}
    (resolve-sets [[nil tokens]])))

;; The last draft, apart from `cache` so typing doesn't push it out
(defonce ^:private draft-cache (volatile! nil))

(defn resolve-draft
  "Resolves `draft`, a token being edited in a form, on top of `sets` (see
  `cfo/get-token-sets-for-edit`): it goes in a set of its own after them.
  Called on every keystroke with the same `sets`, it re-resolves only the
  draft and the tokens referencing it. Returns the resolved draft."
  [sets draft]
  (let [sets  (conj (vec sets) [::draft {(:name draft) draft}])
        prev  @draft-cache
        prev  (when (= *base-font-size* (:base-font-size prev)) prev)
        entry (cond
                (and prev (same-sets? (:sets prev) sets))
                prev

                (and prev (= (mapv first (:sets prev)) (mapv first sets)))
                (resolve-sets* sets prev)

                :else
                (resolve-sets* sets (or (cached-entry (pop sets)) (base-entry sets))))]
    (vreset! draft-cache entry)
    (get (:output entry) (:name draft))))
