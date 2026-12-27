;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.color-tokens-scroll-test
  "The color tokens list shows the applied token in its middle when it
  opens, when the search is emptied and when the view switches between
  list and grid (#13370). The documents come from jsdom since the runner
  has no DOM; jsdom has no layout, so the boxes are stubbed."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.main.ui.workspace.colorpicker.color-tokens :as color-tokens]
   [app.util.globals :as globals]
   [cljs.test :as t :include-macros true]
   [rumext.v2 :as mf]))

(defn- stub-rect
  [node top height]
  (set! (.-getBoundingClientRect node)
        (fn [] #js {:top top :height height :bottom (+ top height)})))

(defn- make-list
  "A list 200px high at the top of the page, with 20 items of 30px. The
  item at `applied` is the applied token, when given."
  [applied]
  (let [document (.-document (.-window (JSDOM. "<!doctype html><div></div>")))
        list     (.querySelector document "div")]
    (stub-rect list 0 200)
    (js/Object.defineProperty list "scrollTop" #js {:value 0 :writable true})
    (doseq [i (range 20)]
      (let [item (.createElement document "button")]
        (when (= i applied)
          (.setAttribute item "aria-current" "true"))
        ;; Where the item is with the list scrolled to the top
        (let [top (* i 30)]
          (set! (.-getBoundingClientRect item)
                (fn []
                  (let [top (- top (.-scrollTop list))]
                    #js {:top top :height 30 :bottom (+ top 30)}))))
        (.appendChild list item)))
    list))

(t/deftest scrolls-the-applied-token-to-the-middle
  (let [list (make-list 12)]
    (color-tokens/scroll-to-applied-token list)
    ;; The item starts at 360px: 360 - (200 - 30) / 2 = 275
    (t/is (= 275 (.-scrollTop list)))))

(t/deftest keeps-the-list-at-the-top-without-an-applied-token
  (let [list (make-list nil)]
    (color-tokens/scroll-to-applied-token list)
    (t/is (= 0 (.-scrollTop list)))))

;; When the list centers its applied token

(def ^:private combined-tokens
  [{:group nil
    :sets [{:name "palette"}]
    :tokens (mapv (fn [i]
                    {:id (str "token-" i)
                     :name (str "blue." i)
                     :type :color
                     :resolved-value "#3366ff"})
                  (range 10 30))}])

(defn- react-props
  "The props React gave to the DOM `node`."
  [node]
  (let [key (->> (js/Object.keys node)
                 (filter #(.startsWith % "__reactProps$"))
                 (first))]
    (unchecked-get node key)))

(defn- next-immediate
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- ^:async centered-calls
  "Mounts the token section with `blue.20` applied, runs `f` with its
  container, and resolves to the number of times the list was centered.

  react-dom reads the global `window` and `document`, so the jsdom ones
  stay installed until the root is unmounted."
  [f]
  (let [calls     (volatile! 0)
        window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        document  (.-document window)
        container (.getElementById document "root")
        proto     (.. window -HTMLElement -prototype)
        _         (set! (.-attachEvent proto) (fn [_ _]))
        _         (set! (.-detachEvent proto) (fn [_ _]))
        ;; react-dom loaded without a document, so it uses its old IE
        ;; fallback for change events, which calls the two above on focus.
        root      (rdc/createRoot container)
        prev-win  (.-window js/globalThis)
        prev-doc  (.-document js/globalThis)]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (try
      (with-redefs [color-tokens/scroll-to-applied-token (fn [_] (vswap! calls inc))
                    ;; Read once when the namespace loads
                    globals/document document
                    globals/window   window]
        (rd/flushSync
         #(.render root (mf/element color-tokens/token-section*
                                    #js {:combinedTokens combined-tokens
                                         :colorOrigin :color-selection
                                         :appliedToken "blue.20"
                                         :onTokenChange (fn [_ _])})))
        (f container)
        (rd/flushSync #(.unmount root))
        (await (next-immediate))
        @calls)
      (finally
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)))))

(defn- search
  "Types `text` in the search input of `container`."
  [container text]
  (let [input (.querySelector container "input")]
    (set! (.-value input) text)
    (rd/flushSync #((.-onChange (react-props input)) #js {:target input}))))

(defn- switch-view
  "Clicks the list or grid switch of the set in `container`."
  [container]
  (let [button (-> (.querySelectorAll container "header button")
                   (array-seq)
                   (second))]
    (rd/flushSync #(.click button))))

(t/deftest ^:async centers-the-applied-token-when-the-list-opens
  (t/is (= 1 (await (centered-calls (fn [_]))))))

(t/deftest ^:async keeps-the-scroll-while-searching
  (t/is (= 1 (await (centered-calls #(search % "2"))))))

(t/deftest ^:async centers-the-applied-token-when-the-search-is-emptied
  (t/is (= 2 (await (centered-calls (fn [container]
                                      (search container "2")
                                      (search container "")))))))

(t/deftest ^:async centers-the-applied-token-when-the-view-switches
  (t/is (= 3 (await (centered-calls (fn [container]
                                      (switch-view container)
                                      (switch-view container)))))))
