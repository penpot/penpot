;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.serialization-test
  "Routing tests for `serialize-shape` and `serialize-shapes-batch`.

   A shared `tail-cases` table states, per shape, whether the
   svg-attrs/path/grids tail must fire. The pure `needs-shape-tail?`
   predicate is tested against the table with no stubs; the two thin routing
   tests drive both serializers from the same table with the FFI boundary
   stubbed. Guard drift between the single and batch paths fails loudly.
   These tests assert routing only; render output below the FFI line needs
   headed or exporter pixel runs."
  (:require
   [app.common.render-wasm.api.props :as props]
   [app.common.render-wasm.api.select :as wselect]
   [app.common.render-wasm.api.upload :as upload]
   [app.common.render-wasm.serialize-shape :as serialize-shape]
   [app.common.render-wasm.svg-derived :as svg-derived]
   [app.common.render-wasm.text-content :as text-content]
   [app.common.render-wasm.wasm :as wasm]
   [cljs.test :as t :include-macros true]))

(def ^:private empty-gradient
  {:type :linear :start-x 0 :start-y 0 :end-x 1 :end-y 1 :width 1 :stops []})

(t/deftest text-span-encodes-the-gradient-instead-of-the-solid-color
  (let [buffer (js/DataView. (js/ArrayBuffer. 2048))
        fill   {:fill-color "#0f6f6b"
                :fill-color-gradient
                {:type :linear :start-x 0 :start-y 0 :end-x 1 :end-y 1 :width 1
                 :stops [{:offset 0 :color "#17324d"}
                         {:offset 1 :color "#0f6f6b"}]}}]
    (#'text-content/write-span-fills 0 buffer [fill])
    ;; The fill record's first byte identifies a linear gradient.
    (t/is (= 1 (.getUint8 buffer 0)))))

(t/deftest text-span-encodes-the-solid-color-when-the-gradient-is-empty
  (let [buffer (js/DataView. (js/ArrayBuffer. 2048))
        fill   {:fill-color "#0f6f6b" :fill-color-gradient empty-gradient}]
    ;; Initialize to a non-solid tag to distinguish a write from no write.
    (.setUint8 buffer 0 255)
    (#'text-content/write-span-fills 0 buffer [fill])
    (t/is (= 0 (.getUint8 buffer 0)))))

(defn- with-upload-buffer
  [run]
  (let [allocated? (atom false)
        uploaded   (atom 0)
        free       (fn [] (reset! allocated? false))
        upload     (fn [] (swap! uploaded inc) (free))
        module     #js {"HEAPU8" (js/Uint8Array. 4096)
                        "_alloc_bytes" (fn [_]
                                         (when-not (compare-and-set! allocated? false true)
                                           (throw (js/Error. "Bytes already allocated")))
                                         32)
                        "_free_bytes" free
                        "_set_shape_text_content" upload
                        "_clear_shape_strokes" (fn [])
                        "_add_shape_center_stroke" (fn [& _])
                        "_add_shape_stroke_fill" upload}
        serializers #js {"text-align" #js {"left" 0} "text-direction" #js {"ltr" 0}
                         "text-decoration" #js {"none" 0} "text-transform" #js {"none" 0}
                         "list-style-type" #js {"none" 0}
                         "font-style" #js {"normal" 0}
                         "stroke-style" #js {"solid" 0} "stroke-cap" #js {"none" 0}}]
    (with-redefs [wasm/internal-module module
                  wasm/serializers serializers]
      (run uploaded))))

(t/deftest failed-text-gradient-write-releases-the-upload-buffer
  (with-upload-buffer
    (fn [uploaded]
      (let [write (fn [fill]
                    (text-content/write-shape-text!
                     [{:text "A" :fills [fill]}] {} "A" {}))]
        (t/is (thrown-with-msg? cljs.core/ExceptionInfo #"gradient requires at least one stop"
                                (write {:fill-color-gradient empty-gradient})))
        (write {:fill-color "#0f6f6b"})
        (t/is (= 1 @uploaded))))))

(t/deftest failed-stroke-gradient-write-releases-the-upload-buffer
  (with-upload-buffer
    (fn [uploaded]
      (let [write (fn [stroke] (props/write-shape-strokes! [(assoc stroke :stroke-width 1)]))]
        (t/is (thrown-with-msg? cljs.core/ExceptionInfo #"gradient requires at least one stop"
                                (write {:stroke-color-gradient empty-gradient})))
        (write {:stroke-color "#0f6f6b"})
        (t/is (= 1 @uploaded))))))

(defn- with-ffi-stubs*
  "Stubs the single-arity FFI boundary fns (`flush-shapes-batch!`,
  `use-shape`, `set-shape-svg-attrs`, `set-shape-path-content`,
  `set-shape-grids`).
  `set-shape-upload!` is deliberately left real: it is a trivial one-liner
  over the stubbed flush, so the single test exercises its actual delegation
  and default opts. A plain fn `set!` onto a multi-arity var breaks under
  the `:esm` test build (call sites dispatch via
  `cljs$core$IFn$_invoke$arity$N`; see `mock/stub`)."
  [stubs thunk]
  (let [orig-flush     upload/flush-shapes-batch!
        orig-select    wselect/use-shape
        orig-svg-attrs props/set-shape-svg-attrs
        orig-path      props/set-shape-path-content
        orig-grids     props/set-shape-grids]
    (set! upload/flush-shapes-batch! (:flush stubs))
    (set! wselect/use-shape (or (:select stubs) (fn [_] nil)))
    (set! props/set-shape-svg-attrs (:svg-attrs stubs))
    (set! props/set-shape-path-content (:path stubs))
    (set! props/set-shape-grids (:grids stubs))
    (try
      (thunk)
      (finally
        (set! upload/flush-shapes-batch! orig-flush)
        (set! wselect/use-shape orig-select)
        (set! props/set-shape-svg-attrs orig-svg-attrs)
        (set! props/set-shape-path-content orig-path)
        (set! props/set-shape-grids orig-grids)))))

(def ^:private shown-grid
  {:type :square :display true :params {:size 8 :color {:color "#ff0000" :opacity 1}}})

(def ^:private hidden-grid
  (assoc shown-grid :display false))

(def ^:private tail-cases
  "Shared spec for the svg-attrs/path/grids tail. Each entry states whether
  the tail must fire (`:tail?`) and which writes it must perform (`:svg?`,
  `:path?`, `:grids?`). Tests for single and batch serialization share this
  table."
  [{:shape {:id (random-uuid) :type :frame} :tail? false :svg? false :path? false}
   {:shape {:id (random-uuid) :type :rect} :tail? false :svg? false :path? false}
   {:shape {:id (random-uuid) :type :rect :svg-attrs {:fill "blue"}}
    :tail? true :svg? true :path? false}
   {:shape {:id (random-uuid) :type :group :svg-attrs {:fill "blue"}}
    :tail? true :svg? true :path? false}
   {:shape {:id (random-uuid) :type :text :svg-attrs {:fill "blue"}}
    :tail? true :svg? true :path? false}
   {:shape {:id (random-uuid) :type :path :content {:type :path-content}}
    :tail? true :svg? false :path? true}
   {:shape {:id (random-uuid) :type :path}
    :tail? false :svg? false :path? false}
   {:shape {:id (random-uuid) :type :path
            :content {:type :path-content} :svg-attrs {:fill "red"}}
    :tail? true :svg? true :path? true}
   {:shape {:id (random-uuid) :type :bool :content {:type :bool-content}}
    :tail? true :svg? false :path? true}
   {:shape {:id (random-uuid) :type :bool}
    :tail? false :svg? false :path? false}
   {:shape {:id (random-uuid) :type :text :content {:type :text-content}}
    :tail? false :svg? false :path? false}
   ;; svg-attrs fires the tail, but the inner type guard must still withhold
   ;; the path write from text content.
   {:shape {:id (random-uuid) :type :text
            :svg-attrs {:fill "blue"} :content {:type :text-content}}
    :tail? true :svg? true :path? false}
   ;; svg-attrs alone fires the tail for path shapes; the svg write must not
   ;; hide under the content check.
   {:shape {:id (random-uuid) :type :path :svg-attrs {:fill "red"}}
    :tail? true :svg? true :path? false}
   ;; A board with a displayed grid sends its grids: the upload resets them.
   {:shape {:id (random-uuid) :type :frame :grids [hidden-grid shown-grid]}
    :tail? true :svg? false :path? false :grids? true}
   ;; Hidden grids are not drawn, so nothing is sent.
   {:shape {:id (random-uuid) :type :frame :grids [hidden-grid]}
    :tail? false :svg? false :path? false :grids? false}
   {:shape {:id (random-uuid) :type :frame :grids []}
    :tail? false :svg? false :path? false :grids? false}
   ;; Only boards have grids.
   {:shape {:id (random-uuid) :type :rect :grids [shown-grid]}
    :tail? false :svg? false :path? false :grids? false}
   {:shape {:id (random-uuid) :type :frame :svg-attrs {:fill "blue"} :grids [shown-grid]}
    :tail? true :svg? true :path? false :grids? true}])

(defn- expected-events
  [cases]
  (into []
        (mapcat (fn [{:keys [shape tail? svg? path? grids?]}]
                  (let [id (:id shape)]
                    (cond-> []
                      tail?  (conj [:select id])
                      svg?   (conj [:svg-attrs id (:svg-attrs shape)])
                      path?  (conj [:path id (:content shape)])
                      grids? (conj [:grids id (:grids shape)])))))
        cases))

(t/deftest needs-shape-tail-matches-spec-table
  (doseq [{:keys [shape tail?]} tail-cases]
    (t/is (= tail? (serialize-shape/needs-shape-tail? shape))
          (str "predicate matches spec for " (:type shape)
               " svg? " (some? (:svg-attrs shape))
               " content? " (some? (:content shape))
               " grids? " (some? (:grids shape))))))

(t/deftest serialize-shapes-batch-routes-flush-and-tail
  (let [shapes (mapv :shape tail-cases)
        opts {:include-layout? true :include-fills-strokes? true}
        flush-calls (atom [])
        events (atom [])
        current (atom nil)
        stubs {:flush (fn [s o] (swap! flush-calls conj {:shapes s :opts o}) nil)
               :select (fn [id]
                         (reset! current id)
                         (swap! events conj [:select id]))
               :svg-attrs (fn [attrs] (swap! events conj [:svg-attrs @current attrs]) nil)
               :path (fn [content] (swap! events conj [:path @current content]) nil)
               :grids (fn [grids] (swap! events conj [:grids @current grids]) nil)}
        result (with-ffi-stubs* stubs
                 #(serialize-shape/serialize-shapes-batch shapes opts))
        flushed (first @flush-calls)]
    (t/is (= 1 (count @flush-calls)) "exactly one flush")
    (t/is (= opts (:opts flushed)) "flush carries passed opts")
    (t/is (= (count shapes) (count (:shapes flushed))) "flush covers all shapes")
    (t/is (= (mapv :id shapes) (mapv :id (:shapes flushed))) "order preserved")
    (t/is (= (expected-events tail-cases) @events)
          "select precedes each tail write, tails hit the right ids")
    (t/is (= (mapv :id shapes) (mapv :id result)) "returns prepared in order")))

(t/deftest serialize-shape-routes-single-upload-and-tail
  (doseq [{:keys [shape tail? svg? path? grids?]} tail-cases]
    (let [flush-calls (atom [])
          svg-applied (atom [])
          path-applied (atom [])
          grids-applied (atom [])
          stubs {:flush (fn [s o] (swap! flush-calls conj {:shapes s :opts o}) nil)
                 :svg-attrs (fn [attrs] (swap! svg-applied conj attrs) nil)
                 :path (fn [content] (swap! path-applied conj content) nil)
                 :grids (fn [grids] (swap! grids-applied conj grids) nil)}]
      (let [expected (svg-derived/apply-svg-derived shape)
            result (with-ffi-stubs* stubs #(serialize-shape/serialize-shape shape))]
        (t/is (= [{:shapes [expected] :opts {:include-layout? false}}] @flush-calls)
              (str "single upload carries derived shape without layout for " (:type shape)))
        (t/is (= expected result)
              (str "returns the derived shape for downstream host attrs for " (:type shape))))
      (t/is (= (if svg? [(:svg-attrs shape)] []) @svg-applied)
            (str "svg-attrs write iff spec for " (:type shape)))
      (t/is (= (if path? [(:content shape)] []) @path-applied)
            (str "path write iff spec for " (:type shape)))
      (t/is (= (if grids? [(:grids shape)] []) @grids-applied)
            (str "grids write iff spec for " (:type shape)))
      (t/is (= tail? (boolean (or (seq @svg-applied) (seq @path-applied) (seq @grids-applied))))
            (str "tail fires iff spec for " (:type shape))))))

(t/deftest serialize-shapes-batch-empty-batch-is-noop
  (let [opts {:include-layout? true :include-fills-strokes? true}
        flush-calls (atom [])
        selected (atom [])
        stubs {:flush (fn [s o] (swap! flush-calls conj {:shapes s :opts o}) nil)
               :select (fn [id] (swap! selected conj id))
               :svg-attrs (fn [_] (t/is false "no svg-attrs write on empty batch") nil)
               :path (fn [_] (t/is false "no path write on empty batch") nil)
               :grids (fn [_] (t/is false "no grids write on empty batch") nil)}
        result (with-ffi-stubs* stubs
                 #(serialize-shape/serialize-shapes-batch [] opts))]
    (t/is (= [] result) "returns empty prepared")
    (t/is (empty? @flush-calls) "no flush on empty batch")
    (t/is (empty? @selected) "no select on empty batch")))
