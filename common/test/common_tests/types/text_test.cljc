;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.text-test
  (:require

   [app.common.types.shape :as cts]
   [app.common.types.text :as cttx]
   [clojure.test :as t :include-macros true]))

(def content-base
  (-> (cts/setup-shape {:type :text :x 0 :y 0 :grow-type :auto-width})
      (get :content)
      (cttx/change-text "hello world")))

;; Normal happy-path changes

(def content-changed-text
  (assoc-in content-base [:children 0 :children 0 :children 0 :text] "changed"))

(def content-changed-attr
  (assoc-in content-base [:children 0 :children 0 :children 0 :font-size] "32"))

(def content-changed-both
  (-> content-base
      (assoc-in [:children 0 :children 0 :children 0 :text] "changed")
      (assoc-in  [:children 0 :children 0 :children 0 :font-size] "32")))

(def line
  (get-in content-base [:children 0 :children 0 :children 0]))

(def content-changed-structure
  (update-in content-base [:children 0 :children 0 :children]
             #(conj % (assoc line :font-weight "700"))))

(def content-changed-structure-same-attrs
  (update-in content-base [:children 0 :children 0 :children] #(conj % line)))

;; Special cases

;; Numeric value (legacy): number 14 should normalize to string "14",
;; which equals the default value in content-base
(def content-numeric-font-size-default
  (assoc-in content-base [:children 0 :children 0 :children 0 :font-size] 14))

;; Numeric value (legacy): number 32 should normalize to string "32",
;; matching content-changed-attr (which uses string "32")
(def content-numeric-font-size-32
  (assoc-in content-base [:children 0 :children 0 :children 0 :font-size] 32))

;; Attribute set to nil (removed)
(def content-nil-font-size
  (assoc-in content-base [:children 0 :children 0 :children 0 :font-size] nil))

;; Attribute set to empty string
(def content-empty-string-font-size
  (assoc-in content-base [:children 0 :children 0 :children 0 :font-size] ""))

;; Attribute set to empty vector
(def content-empty-list-font-size
  (assoc-in content-base [:children 0 :children 0 :children 0 :font-size] []))

;; Attribute set to its default value (font-size default is "14")
(def content-default-font-size
  (assoc-in content-base [:children 0 :children 0 :children 0 :font-size] "14"))

;; Non-text-node-attr key change (grow-type is not in text-node-attrs)
(def content-non-text-node-attr
  (assoc-in content-base [:children 0 :children 0 :children 0 :grow-type] "auto-height"))

;; Other text-node-attr categories
(def content-changed-font-family
  (assoc-in content-base [:children 0 :children 0 :children 0 :font-family] "Arial"))

(def content-changed-line-height
  (assoc-in content-base [:children 0 :children 0 :line-height] "1.5"))

;; Token/WASM may store full float precision; editor round-trips often
;; truncate (e.g. CSS / f32). These must compare as equal.
(def content-line-height-full-precision
  (assoc-in content-base [:children 0 :children 0 :line-height] "1.3333333333333333"))

(def content-line-height-truncated
  (assoc-in content-base [:children 0 :children 0 :line-height] "1.33333"))

(def content-redundant-span-line-height
  (assoc-in content-base [:children 0 :children 0 :children 0 :line-height] "1.5"))

;; Token apply may store line-height on paragraph and spans; after a DOM
;; round-trip spans no longer carry it (paragraph-level in the editor).
(def content-token-like-line-height
  (-> content-base
      (assoc-in [:children 0 :children 0 :line-height] 1.4)
      (assoc-in [:children 0 :children 0 :children 0 :line-height] 1.4)))

(def content-after-editor-roundtrip
  (update-in content-token-like-line-height
             [:children 0 :children 0 :children 0]
             dissoc :line-height))

;; from_dom used to merge default nil typography refs on import.
(def content-explicit-nil-typography-refs
  (-> content-base
      (assoc-in [:children 0 :children 0 :typography-ref-id] nil)
      (assoc-in [:children 0 :children 0 :typography-ref-file] nil)
      (assoc-in [:children 0 :children 0 :children 0 :typography-ref-id] nil)
      (assoc-in [:children 0 :children 0 :children 0 :typography-ref-file] nil)))

(def content-changed-letter-spacing
  (assoc-in content-base [:children 0 :children 0 :children 0 :letter-spacing] "2"))

(def content-changed-text-decoration
  (assoc-in content-base [:children 0 :children 0 :children 0 :text-decoration] "underline"))

(def content-changed-text-transform
  (assoc-in content-base [:children 0 :children 0 :children 0 :text-transform] "uppercase"))

(def content-changed-typography-ref-id
  (assoc-in content-base [:children 0 :children 0 :children 0 :typography-ref-id] "new-typography-id"))

(def content-changed-fills
  (assoc-in content-base [:children 0 :children 0 :children 0 :fills]
            [{:fill-color "#ff0000" :fill-opacity 1}]))

;; The newer text editor duplicates typography attrs onto the paragraph
;; node (not just the leaf) once a non-default style is applied. That
;; pushes the paragraph map's key count from 4 to 9, crossing the
;; PersistentArrayMap/PersistentHashMap promotion threshold, which
;; changes its `type` even though it's still just a map. These fixtures
;; are built as raw content, matching real editor output exactly
;; (content-base's paragraph already carries every default attr, so it
;; can't reproduce the 4-key vs 9-key gap seen in practice).
(defn- leaf-text-node
  [font-weight font-variant-id]
  {:line-height "1.2"
   :font-style "normal"
   :typography-ref-id nil
   :text-transform "none"
   :font-id "sourcesanspro"
   :font-size "14"
   :font-weight font-weight
   :typography-ref-file nil
   :font-variant-id font-variant-id
   :text-decoration "none"
   :letter-spacing "0"
   :fills [{:fill-color "#000000" :fill-opacity 1}]
   :font-family "sourcesanspro"
   :text "hello world"})

(defn- text-content
  [paragraph-extra-attrs font-weight font-variant-id]
  {:type "root"
   :vertical-align "top"
   :children
   [{:type "paragraph-set"
     :children
     [(merge {:type "paragraph"
              :text-align "left"
              :text-direction "ltr"
              :children [(leaf-text-node font-weight font-variant-id)]}
             paragraph-extra-attrs)]}]})

;; A plain, unstyled paragraph: only paragraph-specific attrs, 4 keys.
(def content-plain-compact-paragraph
  (text-content {} "400" "regular"))

;; Same bold text/attrs, but the paragraph node also carries the
;; duplicated attrs (9 keys), like the newer text editor produces.
(def content-bold-duplicated-paragraph
  (text-content {:font-id "sourcesanspro"
                 :font-weight "700"
                 :font-variant-id "bold"
                 :font-family "sourcesanspro"
                 :font-style "normal"}
                "700" "bold"))


(t/deftest test-get-diff-type
  (let [diff-text                 (cttx/get-diff-type content-base content-changed-text)
        diff-attr                 (cttx/get-diff-type content-base content-changed-attr)
        diff-both                 (cttx/get-diff-type content-base content-changed-both)
        diff-structure            (cttx/get-diff-type content-base content-changed-structure)
        diff-structure-same-attrs (cttx/get-diff-type content-base content-changed-structure-same-attrs)

        ;; Numeric normalization: number 14 → string "14" → default → nil (same as base)
        diff-numeric-default      (cttx/get-diff-type content-base content-numeric-font-size-default)
        ;; Numeric normalization: number 32 → string "32" (different from base's "14")
        diff-numeric-different    (cttx/get-diff-type content-base content-numeric-font-size-32)
        ;; Numeric 32 vs string "32": should be equal after normalization
        diff-numeric-vs-string    (cttx/get-diff-type content-changed-attr content-numeric-font-size-32)

        ;; nil / empty-string / empty-list / default → all normalize to nil
        diff-nil-attr             (cttx/get-diff-type content-base content-nil-font-size)
        diff-empty-string         (cttx/get-diff-type content-base content-empty-string-font-size)
        diff-empty-list           (cttx/get-diff-type content-base content-empty-list-font-size)
        diff-default-value        (cttx/get-diff-type content-base content-default-font-size)

        ;; Non-text-node-attr key: should be ignored
        diff-non-text-node        (cttx/get-diff-type content-base content-non-text-node-attr)

        ;; Other text-node-attr categories
        diff-font-family          (cttx/get-diff-type content-base content-changed-font-family)
        diff-line-height          (cttx/get-diff-type content-base content-changed-line-height)
        diff-letter-spacing       (cttx/get-diff-type content-base content-changed-letter-spacing)
        diff-text-decoration      (cttx/get-diff-type content-base content-changed-text-decoration)
        diff-text-transform       (cttx/get-diff-type content-base content-changed-text-transform)
        diff-typography-ref       (cttx/get-diff-type content-base content-changed-typography-ref-id)
        diff-fills                (cttx/get-diff-type content-base content-changed-fills)]

    ;; Basic cases
    (t/is (= #{:text-content-text} diff-text))
    (t/is (= #{:text-content-attribute} diff-attr))
    (t/is (= #{:text-content-text :text-content-attribute} diff-both))
    (t/is (= #{:text-content-structure} diff-structure))
    (t/is (= #{:text-content-structure} diff-structure-same-attrs))

    ;; Numeric normalization
    (t/is (= #{} diff-numeric-default))
    (t/is (= #{:text-content-attribute} diff-numeric-different))
    (t/is (= #{} diff-numeric-vs-string))

    ;; nil / empty / default normalization (content-base has default font-size "14",
    ;; which normalizes to nil; nil also normalizes to nil → equal)
    (t/is (= #{} diff-nil-attr))
    (t/is (= #{} diff-empty-string))
    (t/is (= #{} diff-empty-list))
    (t/is (= #{} diff-default-value))

    ;; Non-text-node-attr key is ignored
    (t/is (= #{} diff-non-text-node))

    ;; Each text-node-attr category triggers attribute diff
    (t/is (= #{:text-content-attribute} diff-font-family))
    (t/is (= #{:text-content-attribute} diff-line-height))
    (t/is (= #{:text-content-attribute} diff-letter-spacing))
    (t/is (= #{:text-content-attribute} diff-text-decoration))
    (t/is (= #{:text-content-attribute} diff-text-transform))
    (t/is (= #{:text-content-attribute} diff-typography-ref))
    (t/is (= #{:text-content-attribute} diff-fills))))

(t/deftest test-get-diff-type-paragraph-key-count
  ;; A real attribute difference (400 vs 700), where only one side's
  ;; paragraph node has the duplicated keys (9, crossing the map
  ;; promotion threshold): must be reported as :text-content-attribute,
  ;; not misclassified as :text-content-structure.
  (t/is (= #{:text-content-attribute} (cttx/get-diff-type content-plain-compact-paragraph
                                                          content-bold-duplicated-paragraph))))


(t/deftest test-get-diff-attrs
  (let [attrs-text                 (cttx/get-diff-attrs content-base content-changed-text)
        attrs-attr                 (cttx/get-diff-attrs content-base content-changed-attr)
        attrs-both                 (cttx/get-diff-attrs content-base content-changed-both)
        attrs-structure            (cttx/get-diff-attrs content-base content-changed-structure)
        attrs-structure-same-attrs (cttx/get-diff-attrs content-base content-changed-structure-same-attrs)

        ;; Numeric normalization: number 14 → string "14" → default → nil (same as base)
        attrs-numeric-default      (cttx/get-diff-attrs content-base content-numeric-font-size-default)
        ;; Numeric normalization: number 32 → string "32" (different from base's "14")
        attrs-numeric-different    (cttx/get-diff-attrs content-base content-numeric-font-size-32)
        ;; Numeric 32 vs string "32": should be equal after normalization
        attrs-numeric-vs-string    (cttx/get-diff-attrs content-changed-attr content-numeric-font-size-32)

        ;; nil / empty-string / empty-list / default → all normalize to nil
        attrs-nil-attr             (cttx/get-diff-attrs content-base content-nil-font-size)
        attrs-empty-string         (cttx/get-diff-attrs content-base content-empty-string-font-size)
        attrs-empty-list           (cttx/get-diff-attrs content-base content-empty-list-font-size)
        attrs-default-value        (cttx/get-diff-attrs content-base content-default-font-size)

        ;; Non-text-node-attr key: should be ignored
        attrs-non-text-node        (cttx/get-diff-attrs content-base content-non-text-node-attr)

        ;; Other text-node-attr categories
        attrs-font-family          (cttx/get-diff-attrs content-base content-changed-font-family)
        attrs-line-height          (cttx/get-diff-attrs content-base content-changed-line-height)
        attrs-line-height-precision (cttx/get-diff-attrs content-line-height-full-precision
                                                         content-line-height-truncated)
        attrs-span-line-height     (cttx/get-diff-attrs content-base content-redundant-span-line-height)
        attrs-roundtrip-line-height (cttx/get-diff-attrs content-token-like-line-height
                                                         content-after-editor-roundtrip)
        attrs-nil-typography-refs  (cttx/get-diff-attrs content-base content-explicit-nil-typography-refs)
        attrs-letter-spacing       (cttx/get-diff-attrs content-base content-changed-letter-spacing)
        attrs-text-decoration      (cttx/get-diff-attrs content-base content-changed-text-decoration)
        attrs-text-transform       (cttx/get-diff-attrs content-base content-changed-text-transform)
        attrs-typography-ref       (cttx/get-diff-attrs content-base content-changed-typography-ref-id)
        attrs-fills                (cttx/get-diff-attrs content-base content-changed-fills)]

    ;; Basic cases
    (t/is (= #{} attrs-text))
    (t/is (= #{:font-size} attrs-attr))
    (t/is (= #{:font-size} attrs-both))
    (t/is (= #{} attrs-structure))
    (t/is (= #{} attrs-structure-same-attrs))

    ;; Numeric normalization
    (t/is (= #{} attrs-numeric-default))
    (t/is (= #{:font-size} attrs-numeric-different))
    (t/is (= #{} attrs-numeric-vs-string))

    ;; nil / empty / default normalization
    (t/is (= #{} attrs-nil-attr))
    (t/is (= #{} attrs-empty-string))
    (t/is (= #{} attrs-empty-list))
    (t/is (= #{} attrs-default-value))

    ;; Non-text-node-attr key is ignored
    (t/is (= #{} attrs-non-text-node))

    ;; Each text-node-attr category reports correct attr key
    (t/is (= #{:font-family} attrs-font-family))
    (t/is (= #{:line-height} attrs-line-height))
    (t/is (= #{} attrs-line-height-precision))
    (t/is (= #{} attrs-span-line-height))
    (t/is (= #{} attrs-roundtrip-line-height))
    (t/is (= #{} attrs-nil-typography-refs))
    (t/is (= #{:letter-spacing} attrs-letter-spacing))
    (t/is (= #{:text-decoration} attrs-text-decoration))
    (t/is (= #{:text-transform} attrs-text-transform))
    (t/is (= #{:typography-ref-id} attrs-typography-ref))
    (t/is (= #{:fills} attrs-fills))))


(t/deftest test-equal-structure
  (t/is (true? (cttx/equal-structure? content-base content-changed-text)))
  (t/is (true? (cttx/equal-structure? content-base content-changed-attr)))
  (t/is (true? (cttx/equal-structure? content-base content-changed-both)))
  (t/is (false? (cttx/equal-structure? content-base content-changed-structure))))


(t/deftest test-copy-text-keys
  (let [copy-base-to-changed-text (cttx/copy-text-keys content-base content-changed-text)
        copy-changed-text-to-base (cttx/copy-text-keys content-changed-text content-base)

        copy-base-to-changed-attr (cttx/copy-text-keys content-base content-changed-attr)

        copy-changes-text-to-changed-attr (cttx/copy-text-keys content-changed-text content-changed-attr)
        updates-text-in-changed-attr (assoc-in content-changed-attr [:children 0 :children 0 :children 0 :text] "changed")]

    ;; If we copy the text of the base to the content-changed-text, the result is equal than the base
    (t/is (= copy-base-to-changed-text content-base))

    ;; If we copy the text of the content-changed-text to the base, the result is equal than the content-changed-text
    (t/is (= copy-changed-text-to-base content-changed-text))

    ;; If we copy the text of the base to the content-changed-attr, it doesn't nothing because the text were equal
    (t/is (= copy-base-to-changed-attr content-changed-attr))

    ;; If we copy the text of the content-changed-text to the content-changed-attr, it keeps the changes on the attrs
    ;; and the changes on the texts
    (t/is (= copy-changes-text-to-changed-attr updates-text-in-changed-attr))))


(t/deftest test-copy-attrs-keys
  (let [attrs (-> (cttx/get-first-paragraph-text-attrs content-changed-structure-same-attrs)
                  (assoc :font-size "32"))
        updated (cttx/copy-attrs-keys content-changed-structure-same-attrs attrs)
        get-font-sizes (fn get-font-sizes [fonts item]
                         (let [font-size (:font-size item)
                               fonts (if font-size (conj fonts font-size) fonts)]
                           (if (seq (:children item))
                             (reduce get-font-sizes fonts (:children item))
                             fonts)))
        original-font-sizes (get-font-sizes [] content-changed-structure-same-attrs)
        updated-font-sizes (get-font-sizes [] updated)]

    (t/is (every? #(= % "14") original-font-sizes))
    (t/is (every? #(= % "32") updated-font-sizes))))

(t/deftest test-transform-nodes
  (let [content  (update-in content-base [:children 0 :children 0 :children]
                            #(conj % (assoc line :text " again")))
        visited  (atom [])
        result   (cttx/transform-nodes
                  (fn [node]
                    (swap! visited conj (or (:type node) (:text node)))
                    (cond-> node
                      (cttx/is-text-node? node) (assoc :font-size "20")))
                  content)
        texts    (cttx/node-seq cttx/is-text-node? result)]

    (t/testing "transforms every text node"
      (t/is (= ["20" "20"] (map :font-size texts)))
      (t/is (= ["hello world" " again"] (map :text texts))))

    (t/testing "visits children before their parent"
      (t/is (= ["hello world" " again" "paragraph" "paragraph-set" "root"] @visited)))

    (t/testing "keeps the nodes that do not match"
      (let [untouched (cttx/transform-nodes cttx/is-paragraph-node? identity content)]
        (t/is (identical? (get-in content [:children 0 :children 0 :children 0])
                          (get-in untouched [:children 0 :children 0 :children 0])))))

    (t/testing "accepts a vector of nodes"
      (t/is (= ["20"]
               (->> (cttx/transform-nodes #(assoc % :font-size "20") [line])
                    (map :font-size)))))))
(t/deftest test-list-paragraph
  (t/is (true? (cttx/list-paragraph? {:type "paragraph" :list-style-type "disc"})))
  (t/is (false? (cttx/list-paragraph? {:type "paragraph" :list-style-type "none"})))
  (t/is (false? (cttx/list-paragraph? {:type "paragraph"}))))

(t/deftest the-name-of-a-text-with-several-paragraphs
  (t/is (= "Hello world Ends Sunday" (cttx/generate-shape-name "Hello world\nEnds Sunday")))
  (t/is (= "One Two" (cttx/generate-shape-name "One \n\n Two")))
  (t/is (= 280 (count (cttx/generate-shape-name (apply str (repeat 300 "a")))))))

(t/deftest the-name-that-follows-a-text
  (let [long-text (str "One\n\nTwo " (apply str (repeat 300 "a")))]
    (t/testing "the name it gets"
      (t/is (cttx/named-after? "Hello world" "Hello\nworld"))
      (t/is (cttx/named-after? (cttx/generate-shape-name long-text) long-text)))
    (t/testing "a name with the line breaks of the text"
      (t/is (cttx/named-after? "Hello\nworld" "Hello\nworld"))
      (t/is (cttx/named-after? (subs long-text 0 280) long-text)))
    (t/testing "any other name, or a text with no letters"
      (t/is (not (cttx/named-after? "Title" "Hello\nworld")))
      (t/is (not (cttx/named-after? "" "")))
      (t/is (not (cttx/named-after? nil "Hello"))))))
