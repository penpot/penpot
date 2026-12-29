;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.svg
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.math :as mth]
   [app.common.uuid :as uuid]
   [cuerdas.core :as str]))

;; Regex for XML ids per Spec
;; https://www.w3.org/TR/2008/REC-xml-20081126/#sec-common-syn
(def xml-id-regex #"#([:A-Z_a-z\xC0-\xD6\xD8-\xF6\xF8-\u02FF\u0370-\u037D\u037F-\u1FFF\u200C-\u200D\u2070-\u218F\u2C00-\u2FEF\u3001-\uD7FF\uF900-\uFDCF\uFDF0-\uFFFD\u10000-\uEFFFF][\.\-\:0-9\xB7A-Z_a-z\xC0-\xD6\xD8-\xF6\xF8-\u02FF\u0300-\u036F\u0370-\u037D\u037F-\u1FFF\u200C-\u200D\u203F-\u2040\u2070-\u218F\u2C00-\u2FEF\u3001-\uD7FF\uF900-\uFDCF\uFDF0-\uFFFD\u10000-\uEFFFF]*)")

(def matrices-regex #"(matrix|translate|scale|rotate|skewX|skewY)\(([^\)]*)\)")
(def number-regex #"[+-]?\d*(\.\d+)?([eE][+-]?\d+)?")

(def tags-to-remove #{:linearGradient :radialGradient :metadata :mask :clipPath :filter :title})

(defn- camelize
  [s]
  (when (string? s)
    (let [vendor? (str/starts-with? s "-")
          result  #?(:cljs (js* "~{}.replace(\":\", \"-\").replace(/-./g, x=>x[1].toUpperCase())", s)
                     :clj  (str/camel s))]
      (if ^boolean vendor?
        (str/capital result)
        result))))

;; https://www.w3.org/TR/SVG11/eltindex.html
(def svg-tags
  #{:a
    :altGlyph
    :altGlyphDef
    :altGlyphItem
    :animate
    :animateColor
    :animateMotion
    :animateTransform
    :circle
    :clipPath
    :color-profile
    :cursor
    :defs
    :desc
    :ellipse
    :feBlend
    :feColorMatrix
    :feComponentTransfer
    :feComposite
    :feConvolveMatrix
    :feDiffuseLighting
    :feDisplacementMap
    :feDistantLight
    :feDropShadow
    :feFlood
    :feFuncA
    :feFuncB
    :feFuncG
    :feFuncR
    :feGaussianBlur
    :feImage
    :feMerge
    :feMergeNode
    :feMorphology
    :feOffset
    :fePointLight
    :feSpecularLighting
    :feSpotLight
    :feTile
    :feTurbulence
    :filter
    :font
    :font-face
    :font-face-format
    :font-face-name
    :font-face-src
    :font-face-uri
    :foreignObject
    :g
    :glyph
    :glyphRef
    :hkern
    :image
    :line
    :linearGradient
    :marker
    :mask
    :metadata
    :missing-glyph
    :mpath
    :path
    :pattern
    :polygon
    :polyline
    :radialGradient
    :rect
    :set
    :stop
    :style
    :svg
    :switch
    :symbol
    :text
    :textPath
    :title
    :tref
    :tspan
    :use
    :view
    :vkern})

(def safe-svg-tags
  "SVG element tags that may be stored and rendered from shape data.
  Active elements and `:style` elements are excluded even when they are
  valid SVG."
  (disj svg-tags
        :style
        :foreignObject
        :set
        :animate
        :animateColor
        :animateMotion
        :animateTransform))

(defn safe-svg-tag?
  [tag]
  (and (keyword? tag)
       (contains? safe-svg-tags tag)))

(def ^:private url-ignored-chars
  #"[\u0000-\u0020\u007f]")

(defn- attr-local-name
  [k]
  (when (or (keyword? k) (string? k))
    (-> (name k)
        str/lower
        (str/replace #"^.*[:/]" ""))))

(defn- safe-attr-name?
  [k]
  (when-let [local (attr-local-name k)]
    (let [compact (str/replace local #"[-_]" "")]
      (not (str/starts-with? compact "on")))))

(defn- url-attr?
  [k]
  (when-let [local (attr-local-name k)]
    (str/ends-with? (str/replace local #"[-_]" "") "href")))

(defn- safe-url-value?
  [v]
  (and (string? v)
       (let [v (-> v
                   (str/replace url-ignored-chars "")
                   str/lower)]
         (if (re-find #"^[a-z][a-z0-9+.-]*:" v)
           (or (str/starts-with? v "http:")
               (str/starts-with? v "https:")
               (str/starts-with? v "data:image/"))
           true))))

(defn- safe-svg-attr-entry?
  [[k v]]
  (and (safe-attr-name? k)
       (or (not (url-attr? k))
           (safe-url-value? v))))

(defn safe-svg-attrs?
  [attrs]
  (and (map? attrs)
       (every? safe-svg-attr-entry? attrs)))

(defn filter-safe-svg-attrs
  "Return only the safe entries of an svg attribute map."
  [attrs]
  (if (map? attrs)
    (into {} (filter safe-svg-attr-entry?) attrs)
    {}))

(defn- prohibited-svg-attr-entry?
  [[k v]]
  (let [local   (attr-local-name k)
        compact (some-> local (str/replace #"[-_]" ""))]
    (or (and (some? compact) (str/starts-with? compact "on"))
        (and (url-attr? k)
             (string? v)
             (not (safe-url-value? v))))))

(defn- sanitize-svg-attrs
  [attrs]
  (if (map? attrs)
    (into {} (remove prohibited-svg-attr-entry?) attrs)
    attrs))

;; https://www.w3.org/TR/SVG11/attindex.html
(def svg-attrs
  #{:accent-height
    :accumulate
    :additive
    :alphabetic
    :amplitude
    :arabic-form
    :ascent
    :attributeName
    :attributeType
    :azimuth
    :baseFrequency
    :baseProfile
    :bbox
    :begin
    :bias
    :by
    :calcMode
    :cap-height
    :class
    :clipPathUnits
    :contentScriptType
    :contentStyleType
    :cx
    :cy
    :d
    :descent
    :diffuseConstant
    :divisor
    :dur
    :dx
    :dy
    :edgeMode
    :elevation
    :end
    :exponent
    :externalResourcesRequired
    :fill
    :filterRes
    :filterUnits
    :font-family
    :font-size
    :font-stretch
    :font-style
    :font-variant
    :font-weight
    :format
    :from
    :fx
    :fy
    :g1
    :g2
    :glyph-name
    :glyphRef
    :gradientTransform
    :gradientUnits
    :hanging
    :height
    :horiz-adv-x
    :horiz-origin-x
    :horiz-origin-y
    :href
    :id
    :ideographic
    :in
    :in2
    :intercept
    :k
    :k1
    :k2
    :k3
    :k4
    :kernelMatrix
    :kernelUnitLength
    :keyPoints
    :keySplines
    :keyTimes
    :lang
    :lengthAdjust
    :limitingConeAngle
    :local
    :markerHeight
    :markerUnits
    :markerWidth
    :maskContentUnits
    :maskUnits
    :mathematical
    :max
    :media
    :method
    :min
    :mode
    :name
    :numOctaves
    :offset
    :operator
    :order
    :orient
    :orientation
    :origin
    :overline-position
    :overline-thickness
    :panose-1
    :path
    :pathLength
    :patternContentUnits
    :patternTransform
    :patternUnits
    :points
    :pointsAtX
    :pointsAtY
    :pointsAtZ
    :preserveAlpha
    :preserveAspectRatio
    :primitiveUnits
    :r
    :radius
    :refX
    :refY
    :rendering-intent
    :repeatCount
    :repeatDur
    :requiredExtensions
    :requiredFeatures
    :restart
    :result
    :rotate
    :rx
    :ry
    :scale
    :seed
    :slope
    :spacing
    :specularConstant
    :specularExponent
    :spreadMethod
    :startOffset
    :stdDeviation
    :stemh
    :stemv
    :stitchTiles
    :strikethrough-position
    :strikethrough-thickness
    :string
    :style
    :surfaceScale
    :systemLanguage
    :tableValues
    :target
    :targetX
    :targetY
    :textLength
    :title
    :to
    :transform
    :type
    :u1
    :u2
    :underline-position
    :underline-thickness
    :unicode
    :unicode-range
    :units-per-em
    :v-alphabetic
    :v-hanging
    :v-ideographic
    :v-mathematical
    :values
    :version
    :vert-adv-y
    :vert-origin-x
    :vert-origin-y
    :viewBox
    :viewTarget
    :width
    :widths
    :x
    :x-height
    :x1
    :x2
    :xChannelSelector
    :xmlns:xlink
    :xlink:actuate
    :xlink:arcrole
    :xlink:href
    :xlink:role
    :xlink:show
    :xlink:title
    :xlink:type
    :xml:base
    :xml:lang
    :xml:space
    :y
    :y1
    :y2
    :yChannelSelector
    :z
    :zoomAndPan})

(def svg-presentation-attrs
  "A set of presentation SVG attributes as per SVG spec."
  #{:alignment-baseline
    :baseline-shift
    :clip-path
    :clip-rule
    :clip
    :color-interpolation-filters
    :color-interpolation
    :color-profile
    :color-rendering
    :color
    :cursor
    :direction
    :display
    :dominant-baseline
    :enable-background
    :fill-opacity
    :fill-rule
    :fill
    :filter
    :flood-color
    :flood-opacity
    :font-family
    :font-size-adjust
    :font-size
    :font-stretch
    :font-style
    :font-variant
    :font-weight
    :glyph-orientation-horizontal
    :glyph-orientation-vertical
    :image-rendering
    :kerning
    :letter-spacing
    :lighting-color
    :marker-end
    :marker-mid
    :marker-start
    :mask
    :opacity
    :overflow
    :pointer-events
    :shape-rendering
    :stop-color
    :stop-opacity
    :stroke-dasharray
    :stroke-dashoffset
    :stroke-linecap
    :stroke-linejoin
    :stroke-miterlimit
    :stroke-opacity
    :stroke-width
    :stroke
    :text-anchor
    :text-decoration
    :text-rendering
    :unicode-bidi
    :visibility
    :word-spacing
    :writing-mode
    :mask-type})

(def penpot-extra-attrs
  "Non-spec attrs Penpot deliberately keeps because exporters emit them
  and Penpot readers need them. Seeded with `:stroke-style`, read by the
  svg-raw sidebar. Only add an entry with a reader that needs it plus a
  test; this set is not a catch-all for unknown attrs."
  #{:stroke-style})

(def inheritable-props
  #{:style
    :clip-rule
    :color
    :color-interpolation
    :color-interpolation-filters
    :color-profile
    :color-rendering
    :cursor
    :direction
    :dominant-baseline
    :fill
    :fill-opacity
    :fill-rule
    :font
    :font-family
    :font-size
    :font-size-adjust
    :font-stretch
    :font-style
    :font-variant
    :font-weight
    :glyph-orientation-horizontal
    :glyph-orientation-vertical
    :image-rendering
    :letter-spacing
    :marker
    :marker-end
    :marker-mid
    :marker-start
    :paint-order
    :pointer-events
    :shape-rendering
    :stroke
    :stroke-dasharray
    :stroke-dashoffset
    :stroke-linecap
    :stroke-linejoin
    :stroke-miterlimit
    :stroke-opacity
    :stroke-width
    :text-anchor
    :text-rendering
    :transform
    :visibility
    :word-spacing
    :writing-mode})

(def gradient-tags
  #{:linearGradient
    :radialGradient})

(def filter-tags
  #{:filter
    :feBlend
    :feColorMatrix
    :feComponentTransfer
    :feComposite
    :feConvolveMatrix
    :feDiffuseLighting
    :feDisplacementMap
    :feDropShadow
    :feFlood
    :feGaussianBlur
    :feImage
    :feMerge
    :feMorphology
    :feOffset
    :feSpecularLighting
    :feTile
    :feTurbulence})

(def parent-tags
  #{:g
    :svg
    :text
    :tspan})

;; By spec: https://www.w3.org/TR/SVG11/single-page.html#struct-GElement
(def svg-group-safe-tags
  #{:animate
    :animateColor
    :animateMotion
    :animateTransform
    :set
    :desc
    :metadata
    :title
    :circle
    :ellipse
    :line
    :path
    :polygon
    :polyline
    :rect
    :defs
    :g
    :svg
    :symbol
    :use
    :linearGradient
    :radialGradient
    :a
    :altGlyphDef
    :clipPath
    :color-profile
    :cursor
    :filter
    :font
    :font-face
    :foreignObject
    :image
    :marker
    :mask
    :pattern
    :style
    :switch
    :text
    :view})

(defn prop-key
  "Convert an attr key to a react compatible prop key. Returns nil if key is empty or invalid"
  [k]
  (let [kn (cond
             (string? k)  k
             (keyword? k) (name k))]
    (case kn
      ("" nil) nil
      "class"  :className
      "for"    :htmlFor
      (let [kn1 (subs kn 0 1)]
        (if (= kn1 (str/upper kn1))
          (-> kn camelize str/capital keyword)
          (-> kn camelize keyword))))))

(def svg-props
  "A set of all attrs (including the presentation) converted to
  camelCase for make it React compatible."
  (let [xf (map prop-key)]
    (-> #{}
        (into xf svg-attrs)
        (into xf svg-presentation-attrs)
        (into xf penpot-extra-attrs))))

(def penpot-extra-prop-keys
  "Camel render key -> source spelling for `penpot-extra-attrs`.
  `attrs->props` keeps these keys in source spelling (instead of
  camelizing them) so React passes them to the DOM silently, with no
  unknown-prop warning, and export writes them back as emitted."
  (into {} (map (fn [k] [(prop-key k) k])) penpot-extra-attrs))

(def svg-stored-attr-keys
  "Kebab-case keys storable in `:svg-attrs` and `:svg-defs` node
  `:attrs`: every `svg-props` whitelist key in stored spelling, sorted
  for stable schema derivation. Birth (`attrs->kebab-props`) can only
  produce these keys, so the shape schema derived from them cannot
  drift from birth."
  (sort-by name (map (comp keyword str/kebab name) svg-props)))

(def stored-attr-display-names
  "Stored kebab key -> spec/source spelling, for user-facing labels
  (the svg-attrs menu shows these). Kebab storage matches the spec for
  most keys (`:stroke-width` shows `stroke-width`), but spec-camel keys
  do not (`:class-name` shows `class`, `:view-box` shows `viewBox`)."
  (into {}
        (map (fn [k] [(keyword (str/kebab (name (prop-key k)))) (name k)]))
        (concat svg-attrs svg-presentation-attrs penpot-extra-attrs)))

(defn stored-attr-display-name
  "User-facing label for a stored kebab attr key. Unknown keys fall
  back to their name."
  [k]
  (get stored-attr-display-names k (name k)))

;; Defaults for some tags per spec https://www.w3.org/TR/SVG11/single-page.html
;; they are basically the defaults that can be percents and we need to replace because
;; otherwise won't work as expected in the workspace
;; NOTE: camelCase keys on purpose. These defaults run on the raw
;; parser output before birth normalizes stored keys to kebab-case;
;; do not "fix" them to kebab.
(def svg-tag-defaults
  (let [filter-default {:units :filterUnits
                        :default "objectBoundingBox"
                        "objectBoundingBox" {}
                        "userSpaceOnUse" {:x "-10%" :y "-10%" :width "120%" :height "120%"}}
        filter-values (->> filter-tags
                           (reduce #(merge %1 (hash-map %2 filter-default)) {}))]

    (merge {:linearGradient {:units :gradientUnits
                             :default "objectBoundingBox"
                             "objectBoundingBox" {}
                             "userSpaceOnUse"    {:x1 "0%" :y1 "0%" :x2 "100%" :y2 "0%"}}
            :radialGradient {:units :gradientUnits
                             :default "objectBoundingBox"
                             "objectBoundingBox" {}
                             "userSpaceOnUse"    {:cx "50%" :cy "50%" :r "50%"}}
            :mask {:units :maskUnits
                   :default "userSpaceOnUse"
                   "objectBoundingBox" {}
                   "userSpaceOnUse"    {:x "-10%" :y "-10%" :width "120%" :height "120%"}}}
           filter-values)))

(defn extract-ids [val]
  ;; Extract referenced ids from string values like "url(#myId)".
  ;; Non-string values (maps, numbers, nil, etc.) return an empty seq
  ;; to avoid re-seq type errors when attributes carry nested structures.
  (cond
    (string? val)
    (->> (re-seq xml-id-regex val)
         (mapv second))

    (sequential? val)
    (mapcat extract-ids val)

    :else
    []))

(defn fix-dot-number
  "Fixes decimal numbers starting in dot but without leading 0"
  [num-str]
  (cond
    (str/starts-with? num-str ".")
    (dm/str "0" num-str)

    (str/starts-with? num-str "-.")
    (dm/str "-0" (subs num-str 1))

    :else
    num-str))

(defn parse-style
  [style]
  (reduce (fn [res item]
            (let [[k v] (-> (str/trim item) (str/split ":" 2))
                  k     (keyword k)]
              (if (contains? res k)
                res
                (assoc res (keyword k) v))))
          {}
          (str/split style ";")))

;; FIXME: rename to `format-style` or directly use parse-style on code...
(defn format-styles
  "Transform string based styles found on attrs map to key-value map."
  [attrs]
  (if (contains? attrs :style)
    (update attrs :style
            (fn [style]
              (if (string? style)
                (parse-style style)
                style)))
    attrs))

(defn attrs->props
  "Transforms and cleans svg attributes to react compatible props"
  ([attrs]
   (attrs->props attrs true))

  ([attrs whitelist?]
   (reduce-kv (fn [res k v]
                (let [ck (prop-key k)]
                  (cond
                    (nil? ck)
                    res

                    (nil? v)
                    res

                    (= ck :style)
                    (let [v (if (string? v) (parse-style v) v)
                          v (not-empty (attrs->props v false))]
                      (if v
                        (assoc res ck v)
                        res))

                    :else
                    (if (or (not whitelist?) (contains? svg-props ck))
                      (let [v (if (string? v) (str/trim v) v)
                            ;; Extra attrs keep their source spelling so
                            ;; React passes them to the DOM silently.
                            out-k (get penpot-extra-prop-keys ck ck)]
                        (assoc res out-k v))
                      res))))
              {}
              attrs)))

(defn- drop-non-scalar-values
  "Removes the entries whose value is not a string, a number or a
  boolean: the stored schema admits nothing else."
  [attrs]
  (reduce-kv (fn [res k v]
               (if (or (string? v) (number? v) (boolean? v))
                 res
                 (dissoc res k)))
             attrs
             attrs))

(defn attrs->kebab-props
  "Like `attrs->props` (same whitelist, trim and `:style` parsing) but
  with kebab-case keys, the stored convention for `:svg-attrs` and
  `:svg-defs` node attrs. Values that are not scalars, at the top level
  or inside `:style`, are dropped: files written by old versions hold
  maps there, which no renderer can use and the closed schema rejects.
  Kebab is a fixed point: running it twice returns the same map."
  [attrs]
  (let [props (attrs->props attrs)
        style (some-> (:style props) (drop-non-scalar-values) (not-empty))]
    (-> props
        (dissoc :style)
        (drop-non-scalar-values)
        (cond-> (some? style) (assoc :style style))
        (d/kebab-keys))))

(defn- get-node-tag
  "The tag of a svg `node` as a keyword, or nil when it has none."
  [node]
  (let [tag (:tag node)]
    (cond
      (keyword? tag) tag
      (and (string? tag) (not (str/blank? tag))) (keyword tag))))

(defn- normalize-node-tree
  "Brings a svg node tree to the stored node shape: a keyword `:tag`
  in its source spelling (`:clipPath`), an `:attrs` map passed through
  `attrs-fn` and, when present, a `:content` vector of text strings and
  nodes. Stored files can hold string tags, which become keywords, and
  a nil `:attrs`, which becomes an empty map.

  Files written before 2.20 can also hold what the stored schema
  rejects and no renderer draws: nodes without a tag, and `nil` or
  numbers among the children. Those return nil and are dropped from
  their parent's `:content`, so the file stays loadable. With
  `closed?` (the def node schema), keys other than `:tag`, `:attrs`
  and `:content` are removed, and a missing `:attrs` becomes an empty
  map, since that schema requires it."
  [attrs-fn closed? node]
  (cond
    (string? node)
    node

    (map? node)
    (when-let [tag (get-node-tag node)]
      (let [attrs   (:attrs node)
            content (:content node)
            attrs?  (or closed? (contains? node :attrs))
            node    (cond-> node closed? (select-keys [:content]))]
        (cond-> (assoc node :tag tag)
          attrs?
          (assoc :attrs (attrs-fn (if (map? attrs) attrs {})))

          (contains? node :content)
          (assoc :content
                 (into []
                       (keep (partial normalize-node-tree attrs-fn closed?))
                       (if (sequential? content) content [content]))))))))

(defn normalize-def-node
  "Normalizes a `:svg-defs` node to the stored convention: keyword tags,
  and `:attrs` through `attrs->kebab-props` (whitelist + kebab),
  recursively through nested `:content`. Ids and values are left
  untouched. Returns nil for a node without a tag."
  [node]
  (normalize-node-tree attrs->kebab-props true node))

(defn kebabize-content-node
  "Normalizes an svg-raw `:content` tree: keyword tags, and `:attrs` keys
  kebab-ized in spelling only. Unknown keys are kept because the sidebar
  reads keys outside the whitelist (e.g. `:stroke-style`). Returns nil
  for a node without a tag."
  [node]
  (normalize-node-tree d/kebab-keys false node))

(defn normalize-defs
  "Normalizes every node of a `:svg-defs` map, dropping the entries
  whose id is not a string or a keyword or whose node has no tag."
  [defs]
  (reduce-kv (fn [res id node]
               (let [node (when (or (string? id) (keyword? id))
                            (normalize-def-node node))]
                 (if node
                   (assoc res id node)
                   res)))
             {}
             defs))

(defn normalize-shape
  "Brings the svg data of `shape` to the stored convention: `:svg-attrs`
  and `:svg-defs` through the whitelist + kebab transform, `:svg-viewbox`
  as a rect, `:svg-transform` as a matrix and svg-raw `:content` with
  kebab keys. Shapes written by versions before 2.20 hold camelCase keys
  that the closed schema rejects, and can hold svg nodes it rejects too
  (see `normalize-node-tree`): those nodes are dropped, and an svg-raw
  left without a content node loses its `:content`. Already normalized
  shapes pass through unchanged."
  [shape]
  (let [raw?    (= :svg-raw (:type shape))
        content (when raw?
                  (some-> (:content shape) kebabize-content-node))]
    (-> shape
        (d/update-when :svg-attrs
                       (fn [attrs]
                         (if (map? attrs)
                           (attrs->kebab-props attrs)
                           attrs)))
        (d/update-when :svg-defs
                       (fn [defs]
                         (if (map? defs)
                           (normalize-defs defs)
                           defs)))
        (d/update-when :svg-viewbox grc/make-rect)
        (d/update-when :svg-transform gmt/coerce)
        (cond->
         (and raw? (some? content))  (assoc :content content)
         (and raw? (nil? content))   (dissoc :content)))))

(defn- safe-svg-node?
  [node]
  (cond
    (string? node) true
    (not (map? node)) true
    :else
    (let [tag     (get-node-tag node)
          attrs   (:attrs node)
          content (:content node)]
      (and (or (nil? tag) (safe-svg-tag? tag))
           (or (not (contains? node :attrs))
               (nil? attrs)
               (and (map? attrs) (safe-svg-attrs? attrs)))
           (or (not (contains? node :content))
               (nil? content)
               (if (sequential? content)
                 (every? safe-svg-node? content)
                 (safe-svg-node? content)))))))

(defn safe-shape-svg-data?
  "Return true when a shape's optional SVG fields pass the safety policy.
  Tolerant of legacy node forms that `normalize-shape` repairs."
  [shape]
  (and (map? shape)
       (let [attrs (:svg-attrs shape)
             defs  (:svg-defs shape)]
         (and (or (not (contains? shape :svg-attrs))
                  (and (map? attrs) (safe-svg-attrs? attrs)))
              (or (not (contains? shape :svg-defs))
                  (and (map? defs)
                       (every? (fn [[_ node]]
                                 (safe-svg-node? node))
                               defs)))
              (or (not= :svg-raw (:type shape))
                  (not (contains? shape :content))
                  (nil? (:content shape))
                  (safe-svg-node? (:content shape)))))))

(def ^:private dropped-svg-node
  #?(:clj (Object.) :cljs (js-obj)))

(defn- sanitize-svg-node*
  [node]
  (cond
    (string? node)
    node

    (map? node)
    (let [tag (get-node-tag node)]
      (cond
        (nil? tag)
        node

        (not (safe-svg-tag? tag))
        dropped-svg-node

        :else
        (let [content (:content node)
              node    (cond-> (assoc node :tag tag)
                        (contains? node :attrs)
                        (assoc :attrs (sanitize-svg-attrs (:attrs node))))]
          (cond-> node
            (and (contains? node :content)
                 (vector? content))
            (assoc :content
                   (->> content
                        (map sanitize-svg-node*)
                        (remove #(identical? % dropped-svg-node))
                        vec))))))

    :else
    node))

(defn sanitize-svg-node
  "Return the node without unsafe SVG data, dropping unsafe nodes and
  their subtrees. Safe strings and malformed values pass through
  unchanged."
  [node]
  (let [result (sanitize-svg-node* node)]
    (when-not (identical? result dropped-svg-node)
      result)))

(defn- sanitize-svg-defs
  [defs]
  (if (map? defs)
    (reduce-kv (fn [result id node]
                 (let [node' (sanitize-svg-node* node)]
                   (if (identical? node' dropped-svg-node)
                     result
                     (assoc result id node'))))
               {}
               defs)
    defs))

(defn- sanitize-raw-content
  [shape]
  (if (and (= :svg-raw (:type shape))
           (contains? shape :content))
    (let [content (sanitize-svg-node* (:content shape))]
      (if (identical? content dropped-svg-node)
        (dissoc shape :content)
        (assoc shape :content content)))
    shape))

(defn sanitize-shape-svg-data
  "Remove unsafe SVG tags and attributes from a shape's SVG fields.
  Other shape data and malformed SVG fields are left untouched."
  [shape]
  (if-not (map? shape)
    shape
    (-> shape
        (d/update-when :svg-attrs sanitize-svg-attrs)
        (d/update-when :svg-defs sanitize-svg-defs)
        (sanitize-raw-content))))

(defn update-attr-ids
  "Replaces the ids inside a property"
  [attrs replace-fn]
  (letfn [(update-ids [key val]
            (cond
              (map? val)
              (d/mapm update-ids val)

              (= key :id)
              (replace-fn val)

              :else
              (let [replace-id
                    (fn [result it]
                      (let [to-replace (replace-fn it)]
                        (str/replace result (str "#" it) (str "#" to-replace))))]
                (reduce replace-id val (extract-ids val)))))]

    (d/mapm update-ids attrs)))

(defn replace-attrs-ids
  "Replaces the ids inside a property"
  [attrs ids-mapping]
  (if (empty? ids-mapping)
    attrs
    (update-attr-ids attrs (fn [id] (get ids-mapping id id)))))

(defn generate-id-mapping
  [content]
  (letfn [(visit-node [result node]
            (let [element-id (dm/get-in node [:attrs :id])
                  result     (if (some? element-id)
                               (assoc result element-id (dm/str (uuid/next)))
                               result)]
              (reduce visit-node result (:content node))))]
    (visit-node {} content)))

(defn extract-defs
  [{:keys [attrs] :as node}]
  (if-not (map? node)
    [{} node]

    (let [remove-node? (fn [{:keys [tag]}] (and (some? tag)
                                                (or (contains? tags-to-remove tag)
                                                    (not (contains? svg-tags tag)))))
          rec-result (->> (:content node) (map extract-defs))
          node (assoc node :content (->> rec-result (map second) (filterv (comp not remove-node?))))

          current-node-defs (if (contains? attrs :id)
                              (hash-map (:id attrs) node)
                              (hash-map))

          node-defs (->> rec-result (map first) (reduce merge current-node-defs))]

      [node-defs node])))

(defn find-attr-references
  [attrs]
  (->> attrs
       (mapcat (fn [[_ attr-value]]
                 (if (string? attr-value)
                   (extract-ids attr-value)
                   (find-attr-references attr-value))))))

(defn find-node-references
  [node]
  (let [current (->> (find-attr-references (:attrs node)) (into #{}))
        children (->> (:content node) (map find-node-references) (flatten) (into #{}))]
    (vec (into current children))))

(defn find-def-references
  [defs references]
  (loop [result (into #{} references)
         checked? #{}
         to-check (first references)
         pending (rest references)]

    (cond
      (nil? to-check)
      result

      (checked? to-check)
      (recur result
             checked?
             (first pending)
             (rest pending))

      :else
      (let [node (get defs to-check)
            new-refs (find-node-references node)
            pending (concat pending new-refs)]
        (recur (into result new-refs)
               (conj checked? to-check)
               (first pending)
               (rest pending))))))

(defn svg-transform-matrix
  [shape]
  (if (:svg-viewbox shape)
    (let [{svg-x :x
           svg-y :y
           svg-width :width
           svg-height :height} (:svg-viewbox shape)
          {:keys [x y width height]} (:selrect shape)

          scale-x (/ width svg-width)
          scale-y (/ height svg-height)]

      (gmt/multiply
       (gmt/matrix)

       ;; Paths doesn't have transform so we have to transform its gradients
       (if (or (= :path (:type shape))
               (= :group (:type shape)))
         (gsh/transform-matrix shape)
         (gmt/matrix))

       (gmt/translate-matrix (gpt/point (- x (* scale-x svg-x)) (- y (* scale-y svg-y))))
       (gmt/scale-matrix (gpt/point scale-x scale-y))))

    ;; :else
    (gmt/matrix)))

;; Parse transform attributes to native matrix format so we can transform paths instead of
;; relying in SVG transformation. This is necessary to import SVG's and not to break path tooling
;;
;; Transforms spec:
;; https://www.w3.org/TR/SVG11/single-page.html#coords-TransformAttribute

(defn- format-translate-params
  [params]
  (assert (or (= (count params) 1) (= (count params) 2)))
  (if (= (count params) 1)
    [(gpt/point (nth params 0) 0)]
    [(gpt/point (nth params 0) (nth params 1))]))

(defn- format-scale-params
  [params]
  (assert (or (= (count params) 1) (= (count params) 2)))
  (if (= (count params) 1)
    [(gpt/point (nth params 0))]
    [(gpt/point (nth params 0) (nth params 1))]))

(defn- format-rotate-params
  [params]
  (assert (or (= (count params) 1) (= (count params) 3)) (str "??" (count params)))
  (if (= (count params) 1)
    [(nth params 0) (gpt/point 0 0)]
    [(nth params 0) (gpt/point (nth params 1) (nth params 2))]))

(defn- format-skew-x-params
  [params]
  (assert (= (count params) 1))
  [(nth params 0) 0])

(defn- format-skew-y-params
  [params]
  (assert (= (count params) 1))
  [0 (nth params 0)])

(defn- to-matrix
  [type params]
  (case type
    "matrix"    (apply gmt/matrix params)
    "translate" (apply gmt/translate-matrix (format-translate-params params))
    "scale"     (apply gmt/scale-matrix (format-scale-params params))
    "rotate"    (apply gmt/rotate-matrix (format-rotate-params params))
    "skewX"     (apply gmt/skew-matrix (format-skew-x-params params))
    "skewY"     (apply gmt/skew-matrix (format-skew-y-params params))))

(def ^:private
  xf-parse-numbers
  (comp
   (map first)
   (keep not-empty)
   (map d/parse-double)))

(defn parse-numbers
  [data]
  (->> (re-seq number-regex data)
       (into [] xf-parse-numbers)))

(defn parse-transform
  [transform]
  (if (string? transform)
    (->> (re-seq matrices-regex transform)
         (map (fn [[_ type params]]
                (let [params (parse-numbers params)]
                  (to-matrix type params))))
         (reduce gmt/multiply (gmt/matrix)))

    (gmt/matrix)))

(defn format-move [[x y]] (str "M" x " " y))
(defn format-line [[x y]] (str "L" x " " y))

(defn points->path
  [points-str]
  (let [points (->> points-str
                    (re-seq number-regex)
                    (filter (comp not empty? first))
                    (mapv (comp d/parse-double first))
                    (partition 2))

        head (first points)
        other (rest points)]

    (str (format-move head)
         (->> other (map format-line) (str/join " ")))))

(defn polyline->path [{:keys [attrs] :as node}]
  (let [tag :path
        attrs (-> attrs
                  (dissoc :points)
                  (assoc :d (points->path (:points attrs))))]

    (assoc node :attrs attrs :tag tag)))

(defn polygon->path [{:keys [attrs] :as node}]
  (let [tag :path
        attrs (-> attrs
                  (dissoc :points)
                  (assoc :d (str (points->path (:points attrs)) "Z")))]
    (assoc node :attrs attrs :tag tag)))

(defn line->path [{:keys [attrs] :as node}]
  (let [tag :path
        {:keys [x1 y1 x2 y2]} attrs
        x1 (or x1 0)
        y1 (or y1 0)
        x2 (or x2 0)
        y2 (or y2 0)
        attrs (-> attrs
                  (dissoc :x1 :x2 :y1 :y2)
                  (assoc :d (str "M" x1 "," y1 " L" x2 "," y2)))]

    (assoc node :attrs attrs :tag tag)))

(defn add-transform [attrs transform]
  (letfn [(append-transform [old-transform]
            (if (or (nil? old-transform) (empty? old-transform))
              transform
              (str transform " " old-transform)))]

    (cond-> attrs
      transform
      (update :transform append-transform))))

(defn inherit-attributes
  [group-attrs {:keys [attrs] :as node}]
  (if (map? node)
    (let [attrs             (-> (format-styles attrs)
                                (add-transform (:transform group-attrs)))
          group-attrs       (format-styles group-attrs)

          ;; Don't inherit a property that is already in the style attribute
          inherit-style     (-> (:style group-attrs) (d/without-keys (keys attrs)))
          inheritable-props (->> inheritable-props (remove #(contains? (:style attrs) %)))
          group-attrs       (-> group-attrs (assoc :style inherit-style))

          attrs             (-> (select-keys group-attrs inheritable-props)
                                (d/deep-merge attrs)
                                (d/without-nils))]
      (assoc node :attrs attrs))
    node))

(defn map-nodes [mapfn node]
  (let [update-content
        (fn [content]
          (cond->> content
            (vector? content)
            (mapv (partial map-nodes mapfn))))]

    (cond-> node
      (map? node)
      (-> (mapfn)
          (d/update-when :content update-content)))))

(defn reduce-nodes [redfn value node]
  (let [reduce-content
        (fn [value content]
          (loop [current (first content)
                 content (rest content)
                 value value]
            (if (nil? current)
              value
              (recur (first content)
                     (rest content)
                     (reduce-nodes redfn value current)))))]

    (if (map? node)
      (-> (redfn value node)
          (reduce-content (:content node)))
      value)))

(defn fix-default-values
  "Gives values to some SVG elements which defaults won't work when
  imported into the platform.

  NOTE: reads raw parser keys (camelCase). Runs before birth
  normalization; do not switch to kebab."
  [svg-data]
  (let [add-defaults
        (fn [{:keys [tag attrs] :as node}]
          (let [prop (get-in svg-tag-defaults [tag :units])
                default-units (get-in svg-tag-defaults [tag :default])
                units (get attrs prop default-units)
                tag-default (get-in svg-tag-defaults [tag units])]
            (d/update-when node :attrs #(merge tag-default %))))

        fix-node-defaults
        (fn [node]
          (cond-> node
            (contains? svg-tag-defaults (:tag node))
            (add-defaults)))]

    (->> svg-data (map-nodes fix-node-defaults))))

(defn calculate-ratio
  ;;  sqrt((actual-width)**2 + (actual-height)**2)/sqrt(2).
  [width height]
  (/ (mth/hypot width height)
     (mth/sqrt 2)))

(defn fix-percents
  "Changes percents to a value according to the size of the svg imported.

  NOTE: reads raw parser keys (camelCase). Runs before birth
  normalization; do not switch to kebab."
  [svg-data]
  ;; https://www.w3.org/TR/SVG11/single-page.html#coords-Units
  (let [viewbox {:x (:offset-x svg-data)
                 :y (:offset-y svg-data)
                 :width (:width svg-data)
                 :height (:height svg-data)
                 :ratio (calculate-ratio (:width svg-data) (:height svg-data))}]
    (letfn [(fix-length [prop-length val]
              (* (get viewbox prop-length) (/ val 100.)))

            (fix-coord [prop-coord prop-length val]
              (+ (get viewbox prop-coord)
                 (fix-length prop-length val)))

            (fix-percent-attr-viewbox [attr-key attr-val]
              (let [is-percent? (str/ends-with? attr-val "%")
                    is-x? #{:x :x1 :x2 :cx}
                    is-y? #{:y :y1 :y2 :cy}
                    is-width? #{:width}
                    is-height? #{:height}
                    is-other? #{:r :stroke-width}]

                (if is-percent?
                  (let [attr-num (d/parse-double (str/rtrim attr-val "%"))]
                    (str (cond
                           (is-x? attr-key)      (fix-coord  :x :width attr-num)
                           (is-y? attr-key)      (fix-coord  :y :height attr-num)
                           (is-width? attr-key)  (fix-length :width attr-num)
                           (is-height? attr-key) (fix-length :height attr-num)
                           (is-other? attr-key)  (fix-length :ratio attr-num)
                           :else attr-val)))
                  attr-val)))

            (fix-percent-attrs-viewbox [attrs]
              (d/mapm fix-percent-attr-viewbox attrs))

            (fix-percent-attr-numeric-val [val]
              (let [val (d/parse-double (str/rtrim val "%"))]
                (str (/ val 100))))

            (fix-percent-attr-numeric [attrs key val]
              (cond
                (= key :style)
                attrs

                (= key :unicode)
                attrs

                (str/starts-with? (d/name key) "data-")
                attrs

                (str/ends-with? val "%")
                (assoc attrs key (fix-percent-attr-numeric-val val))

                :else
                attrs))

            (fix-percent-values [node]
              (let [units (or (get-in node [:attrs :filterUnits])
                              (get-in node [:attrs :gradientUnits])
                              (get-in node [:attrs :patternUnits])
                              (get-in node [:attrs :clipUnits]))]

                (cond-> node
                  (or (= "objectBoundingBox" units) (nil? units))
                  (update :attrs #(reduce-kv fix-percent-attr-numeric % %))

                  (not= "objectBoundingBox" units)
                  (update :attrs fix-percent-attrs-viewbox))))]

      (map-nodes fix-percent-values svg-data))))

(defn collect-images
  "NOTE: reads raw parser keys (`:xlink:href` with colon). Runs before
  birth normalization; do not switch to kebab."
  [svg-data]
  (let [redfn (fn [acc {:keys [tag attrs]}]
                (cond-> acc
                  (= :image tag)
                  (conj {:href (or (:href attrs) (:xlink:href attrs))
                         :width (d/parse-integer (:width attrs) 0)
                         :height (d/parse-integer (:height attrs) 0)})))]
    (reduce-nodes redfn [] svg-data)))

