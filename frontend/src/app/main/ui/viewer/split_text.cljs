;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.viewer.split-text
  "Divide a drawn text in words or letters that can move one by one.

  The pieces are only there while they move: they are copies of the nodes of the
  text, that is hidden behind them and is the one that the screen readers read."
  (:require
   [app.common.types.shape.motion :as ctsm]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [cuerdas.core :as str]))

(def ^:private max-pieces 400)

(def ^:private get-segmenter
  "It knows the letters that have more than one character, like the ones with
  accents or the emojis, and the words of the languages without spaces."
  (memoize
   (fn [by]
     (when-let [segmenter (some-> (unchecked-get globals/global "Intl")
                                  (unchecked-get "Segmenter"))]
       (new segmenter js/undefined #js {:granularity (if (= by :word) "word" "grapheme")})))))

(defn split-text
  "The pieces of a text, with the position of their first character. The spaces
  are in none of them, and the punctuation goes with the word that it touches."
  [text by]
  (when-let [segmenter (get-segmenter by)]
    (reduce (fn [result segment]
              (let [text     (unchecked-get segment "segment")
                    start    (unchecked-get segment "index")
                    word?    (or (= by :letter) (unchecked-get segment "isWordLike"))
                    previous (peek result)
                    joined?  (and (some? previous)
                                  (= start (+ (:start previous) (count (:text previous))))
                                  (or (not word?) (:open? previous)))]
                (cond
                  (str/blank? text)
                  result

                  joined?
                  (conj (pop result)
                        (-> previous
                            (update :text str text)
                            (assoc :open? (and (:open? previous) (not word?)))))

                  :else
                  ;; An opening mark waits for its word
                  (conj result {:text text :start start :open? (not word?)}))))
            []
            (js/Array.from (.segment ^js segmenter text)))))

(defn can-split?
  "The texts of the old files don't have the position of their lines. The ones
  that are written from the right, or have strokes, move in one piece too."
  [{:keys [type position-data strokes]}]
  (and (= :text type)
       (seq position-data)
       (empty? strokes)
       (not-any? #(= "rtl" (:direction %)) position-data)))

(defn- clone-piece
  "A node with only a piece of the text, in the same place."
  [node {:keys [text start]} by]
  (let [content (.-textContent ^js node)
        clone   (.cloneNode ^js node false)
        from    (.-x ^js (.getStartPositionOfChar ^js node start))
        to      (.-x ^js (.getEndPositionOfChar ^js node (+ start (count text) -1)))]
    (.setAttribute ^js clone "x" from)
    ;; The lines are adjusted to their width, and each piece to its part of it
    (when (.hasAttribute ^js clone "textLength")
      (if (> to from)
        (.setAttribute ^js clone "textLength" (- to from))
        (.removeAttribute ^js clone "textLength")))
    ;; Or each one of the letters would be the first of a word
    (when (and (= by :letter)
               (= "capitalize" (.. ^js clone -style -textTransform))
               (pos? start)
               (not (str/blank? (subs content (dec start) start))))
      (dom/set-style! clone "text-transform" "none"))
    (set! (.-textContent ^js clone) text)
    clone))

(defn- measurable?
  "Some transformations change the number of letters, and then their positions
  are not the ones of the text."
  [node]
  (= (.getNumberOfChars ^js node)
     (count (.-textContent ^js node))))

(defn make-pieces
  "Put the pieces of a text over it. Returns them, with the center of each one
  and the function that leaves everything as before, or nil if the text can't be
  divided."
  [parent shape {:keys [by]}]
  (let [containers (.querySelectorAll ^js parent ".text-container")
        container  (aget containers 0)]
    (when (and (can-split? shape)
               (= 1 (.-length ^js containers)))
      (let [nodes  (vec (js/Array.from (.querySelectorAll ^js container "text")))
            pieces (when (every? measurable? nodes)
                     (into []
                           (mapcat (fn [node]
                                     (map #(vector node %)
                                          (split-text (.-textContent ^js node) by))))
                           nodes))]
        (when (<= 2 (count pieces) max-pieces)
          (let [overlay (.cloneNode ^js container false)
                opacity (.. ^js container -style -opacity)
                clones  (mapv (fn [[node piece]]
                                (let [group (.createElementNS globals/document "http://www.w3.org/2000/svg" "g")]
                                  (.appendChild ^js group (clone-piece node piece by))
                                  group))
                              pieces)]
            (.setAttribute ^js overlay "aria-hidden" "true")
            (.setAttribute ^js overlay "data-motion" "pieces")
            (.setAttribute ^js overlay "class" "")
            (run! #(.appendChild ^js overlay %) clones)
            (.appendChild ^js parent overlay)
            (dom/set-style! container "opacity" "0")
            {:pieces (mapv (fn [node]
                             (let [box (.getBBox ^js node)]
                               {:node node
                                :selrect {:x (.-x ^js box)
                                          :y (.-y ^js box)
                                          :width (.-width ^js box)
                                          :height (.-height ^js box)}}))
                           clones)
             :remove (fn []
                       (.remove ^js overlay)
                       (dom/set-style! container "opacity" opacity))}))))))

(defn piece-delay
  [split index]
  (* index (:each split (:each ctsm/default-split))))
