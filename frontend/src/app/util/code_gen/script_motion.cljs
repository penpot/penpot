;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.util.code-gen.script-motion
  "The script of the motions that the css can't play. It doesn't need any library,
  and it only has the parts that the exported layers use."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.geom.rect :as grc]
   [app.common.math :as mth]
   [app.common.types.shape.motion :as ctsm]
   [app.util.code-gen.motion :as cgm]
   [cuerdas.core :as str]))

;; --- Runtime

(def ^:private area-part
  "// The place of an element in the page. It doesn't move with it
const addArea = (element) => {
  const area = document.createElement('i');
  const place = () => {
    area.style.left = `${element.offsetLeft}px`;
    area.style.top = `${element.offsetTop}px`;
    area.style.width = `${element.offsetWidth}px`;
    area.style.height = `${element.offsetHeight}px`;
  };
  area.ariaHidden = 'true';
  area.style.cssText = 'position: absolute; visibility: hidden; pointer-events: none;';
  place();
  addEventListener('resize', place);
  (element.offsetParent || document.body).append(area);
  return area;
};")

(def ^:private marquee-part
  "// Marquee: the content of a board going around with its copies
motions.marquee.forEach(({ selector, horizontal, start, length, distance, options, hoverSpeed }) => {
  all(selector).forEach((board) => {
    const { offsetWidth: width, offsetHeight: height } = board;
    const size = horizontal ? width : height;
    const first = Math.min(0, Math.floor((-start - length) / distance) + 1);
    const last = Math.max(1, Math.ceil((size - start) / distance));
    const mover = document.createElement('div');
    const track = board.cloneNode(false);

    board.style.height = `${height}px`;
    if (getComputedStyle(board).position === 'static') board.style.position = 'relative';
    mover.style.cssText = `position: absolute; left: ${-board.clientLeft}px; top: ${-board.clientTop}px;`;
    // It has the layout of the board, but it's not painted
    track.style.cssText = `position: absolute; left: 0; top: 0; margin: 0;
      width: ${width}px; height: ${height}px; opacity: 1; overflow: visible;
      background: none; border-color: transparent; border-image: none; box-shadow: none;
      filter: none; backdrop-filter: none; transform: none; translate: none; rotate: none;
      scale: none; transition: none; animation: none;`;
    track.append(...board.childNodes);
    for (let index = first; index <= last; index += 1) {
      const copy = index === 0 ? track : track.cloneNode(true);
      copy.style[horizontal ? 'left' : 'top'] = `${index * distance}px`;
      if (index !== 0) copy.ariaHidden = 'true';
      mover.append(copy);
    }
    board.append(mover);

    const end = horizontal ? `${-distance}px 0px` : `0px ${-distance}px`;
    const animation = mover.animate([{ translate: '0px 0px' }, { translate: end }], {
      ...options,
      iterations: Infinity,
    });
    new IntersectionObserver((entries) => {
      if (entries.at(-1).isIntersecting) animation.play();
      else animation.pause();
    }).observe(board);
    board.addEventListener('pointerenter', ({ pointerType }) => {
      if (pointerType !== 'touch') animation.updatePlaybackRate(hoverSpeed);
    });
    board.addEventListener('pointerleave', () => animation.updatePlaybackRate(1));
  });
});")

(def ^:private split-part
  "// Divide a text in words or letters. Returns them and how to leave it as before
const splitText = (element, by) => {
  const segmenter = new Intl.Segmenter(undefined, {
    granularity: by === 'word' ? 'word' : 'grapheme',
  });
  const nodes = [...element.querySelectorAll('.text-node')];
  const texts = nodes.map((node) => node.textContent);
  const pieces = [];

  nodes.forEach((node, position) => {
    const parts = [];
    for (const { segment, isWordLike } of segmenter.segment(texts[position])) {
      const word = by === 'letter' || isWordLike;
      const previous = parts.at(-1);
      if (!segment.trim()) {
        parts.push({ text: segment, space: true });
      } else if (previous && !previous.space && (!word || previous.open)) {
        // The punctuation goes with its word
        previous.text += segment;
        previous.open = previous.open && !word;
      } else {
        parts.push({ text: segment, open: !word });
      }
    }

    const capitalize = getComputedStyle(node).textTransform === 'capitalize';
    let word = null;
    node.replaceChildren();
    parts.forEach(({ text, space }) => {
      if (space) {
        word = null;
        node.append(text);
        return;
      }
      const piece = document.createElement('span');
      piece.style.display = 'inline-block';
      piece.textContent = text;
      pieces.push(piece);
      if (by === 'word') {
        node.append(piece);
        return;
      }
      if (word && capitalize) piece.style.textTransform = 'none';
      if (!word) {
        // The lines don't break in the middle of a word
        word = document.createElement('span');
        word.style.cssText = 'display: inline-block; white-space: nowrap;';
        node.append(word);
      }
      word.append(piece);
    });
  });

  return {
    pieces,
    restore: () => nodes.forEach((node, position) => {
      node.textContent = texts[position];
    }),
  };
};")

(def ^:private play-part
  "// Returns the functions that play the motion of an element, and that take it back
const prepare = (element, { frames, options, still }) => {
  const animation = element.animate(frames, { ...options, fill: 'both' });
  animation.pause();
  // The css can move it again after it
  animation.onfinish = () => still && animation.cancel();
  return {
    play: () => animation.play(),
    cancel: () => animation.cancel(),
    reset: () => {
      animation.pause();
      animation.currentTime = 0;
    },
  };
};")

(def ^:private play-pieces-part
  "// Like the other one, but the pieces of the text go one after the other
const prepareText = (element, target) => {
  const whole = prepare(element, target);
  const { frames, options, split } = target;
  let shown = false;
  let restore = null;
  return {
    play: async () => {
      shown = true;
      await document.fonts.ready;
      if (!shown || restore) return;
      const text = splitText(element, split.by);
      if (text.pieces.length < 2 || text.pieces.length > 400) {
        text.restore();
        whole.play();
        return;
      }
      restore = text.restore;
      const animations = text.pieces.map((piece, index) => piece.animate(frames, {
        ...options,
        delay: options.delay + index * split.each,
        fill: 'both',
      }));
      whole.cancel();
      animations.at(-1).onfinish = () => {
        restore?.();
        restore = null;
      };
    },
    reset: () => {
      shown = false;
      restore?.();
      restore = null;
      whole.reset();
    },
  };
};")

(defn- appear-part
  [split?]
  (dm/str
   "// The layers that wait to be in the screen
motions.appear.forEach(({ owner, amount, again, targets }) => {
  const [trigger] = all(owner);
  if (!trigger) return;
  const layers = targets.flatMap((target) => all(target.selector).map((element) => (
    " (if split? "target.split ? prepareText(element, target) : prepare(element, target)" "prepare(element, target)") "
  )));
  const area = addArea(trigger);
  // The ones that are bigger than the screen can't show more than what fits in it
  const fit = (screen, size) => (size > 0 ? Math.min(1, screen / size) : 1);
  const threshold = amount
    * fit(innerWidth, area.offsetWidth)
    * fit(innerHeight, area.offsetHeight);
  let shown = false;
  const observer = new IntersectionObserver((entries) => {
    const { isIntersecting, intersectionRatio } = entries.at(-1);
    if (!isIntersecting) {
      if (shown) layers.forEach(({ reset }) => reset());
      shown = false;
    } else if (!shown && intersectionRatio >= threshold - 0.001) {
      shown = true;
      layers.forEach(({ play }) => play());
      if (!again) observer.disconnect();
    }
  }, { threshold: [0, threshold] });
  observer.observe(area);
});"))

(def ^:private scroll-part
  "// The layers that go with the scroll, all in the same frame
const layers = new Map();
motions.scroll.forEach(({ owner, range: [start, end], targets }) => {
  const [trigger] = all(owner);
  if (!trigger) return;
  const area = addArea(trigger);
  targets.forEach(({ selector, frames, easing }) => all(selector).forEach((element) => {
    const animation = element.animate(frames, { duration: 1000, easing, fill: 'both' });
    animation.pause();
    layers.set(element, [...(layers.get(element) || []), { animation, area, start, end }]);
  }));
});
const getProgress = ({ area, start, end }) => {
  const { top, height } = area.getBoundingClientRect();
  const progress = (innerHeight - top) / (innerHeight + height);
  return Math.min(1, Math.max(0, (progress - start) / (end - start)));
};
let pending = false;
const move = () => {
  pending = false;
  const places = [...layers.values()].map((tracks) => (
    tracks.map((track) => ({ ...track, progress: getProgress(track) }))
  ));
  places.forEach((tracks) => {
    // With more than one, it's the last that started
    const current = tracks.filter(({ progress }) => progress > 0).at(-1) || tracks[0];
    tracks.forEach((track) => {
      if (track !== current) {
        track.animation.cancel();
        return;
      }
      if (track.animation.playState !== 'paused') track.animation.pause();
      track.animation.currentTime = track.progress * 1000;
    });
  });
};
const onScroll = () => {
  if (!pending) requestAnimationFrame(move);
  pending = true;
};
addEventListener('scroll', onScroll, { passive: true });
addEventListener('resize', onScroll);
move();")

(def ^:private state-part
  "// The layers that move when the pointer is over another one
motions.state.forEach(({ owner, selector, name, press }) => {
  const set = (active) => () => all(selector).forEach((element) => (
    element.classList.toggle(name, active)
  ));
  all(owner).forEach((element) => {
    const listen = (events, action) => events.forEach((event) => (
      element.addEventListener(event, action)
    ));
    if (press) {
      listen(['pointerdown'], set(true));
      listen(['pointerup', 'pointerleave', 'pointercancel'], set(false));
      return;
    }
    listen(['pointerenter'], ({ pointerType }) => pointerType !== 'touch' && set(true)());
    listen(['focus'], () => element.matches(':focus-visible') && set(true)());
    listen(['pointerleave', 'blur'], set(false));
  });
});")

;; --- Data

(defn- get-frames
  [steps base]
  (let [steps   (ctsm/complete-steps steps)
        changed (cgm/changed-values steps)]
    (mapv #(into {:offset (:at %)} (cgm/values->properties base changed %)) steps)))

(defn- gradient-text?
  "It's painted behind the letters, so they can't go away from it."
  [shape]
  (->> (tree-seq :children :children (:content shape))
       (some #(some :fill-color-gradient (:fills %)))
       (boolean)))

(defn- get-split
  [{:keys [target shape]}]
  (when (and (some? (:split target))
             (cfh/text-shape? shape)
             (not (gradient-text? shape)))
    (merge ctsm/default-split (:split target))))

(defn- group-motions
  "One element for each motion, with all its targets."
  [tracks f]
  (->> (group-by (juxt #(-> % :owner :id) #(-> % :motion :id)) tracks)
       (vals)
       (mapv f)))

(defn- get-appear
  [objects tracks]
  (let [{:keys [owner motion]} (first tracks)]
    {:owner (cgm/selector objects owner)
     :amount (get motion :amount ctsm/default-amount)
     :again (= :every-time (:repeat motion))
     :targets (mapv (fn [{:keys [target shape index] :as track}]
                      (let [split (get-split track)
                            end   (peek (ctsm/complete-steps (:steps target)))]
                        (cond-> {:selector (cgm/selector objects shape)
                                 :frames (get-frames (:steps target)
                                                     ;; The pieces are inside of the layer
                                                     (if split 1 (cgm/base-opacity objects shape)))
                                 :options {:duration (:duration motion)
                                           :delay (ctsm/target-delay motion index)
                                           :easing (ctsm/easing->css (:easing motion))}
                                 :still (empty? (cgm/changed-values [end]))}
                          (some? split)
                          (assoc :split split))))
                    tracks)}))

(defn- get-scroll
  [objects tracks]
  (let [{:keys [owner motion]} (first tracks)]
    {:owner (cgm/selector objects owner)
     :range (get motion :range ctsm/default-range)
     :targets (mapv (fn [{:keys [target shape]}]
                      {:selector (cgm/selector objects shape)
                       :frames (get-frames (:steps target) (cgm/base-opacity objects shape))
                       :easing (ctsm/easing->css (:easing motion))})
                    tracks)}))

(defn- get-marquee
  [objects {:keys [motion shape]}]
  (when-let [content (->> (map #(get objects %) (:shapes shape))
                          (remove :hidden)
                          (keep (comp grc/points->rect :points))
                          (seq)
                          (grc/join-rects))]
    (let [{:keys [direction speed hover-speed] :as marquee} (:marquee motion)
          selrect            (:selrect shape)
          {:keys [distance]} (ctsm/marquee-layout marquee selrect content)
          horizontal?        (contains? #{:left :right} direction)
          [start size]       (if horizontal? [:x :width] [:y :height])]
      {:selector (cgm/selector objects shape)
       :horizontal horizontal?
       :start (mth/precision (- (get content start) (get selrect start)) 2)
       :length (mth/precision (get content size) 2)
       :distance (mth/precision distance 2)
       :options {:duration (mth/precision (* 1000 (/ distance speed)) 0)
                 :direction (if (contains? #{:left :up} direction) "normal" "reverse")}
       :hoverSpeed hover-speed})))

(defn- get-state
  [objects {:keys [owner motion shape] :as track}]
  {:owner (cgm/selector objects owner)
   :selector (cgm/selector objects shape)
   :name (cgm/state-class track)
   :press (= :press (:trigger motion))})

(defn- indent
  [text]
  (->> (str/split text #"\n")
       (map #(if (str/blank? %) % (dm/str "  " %)))
       (str/join "\n")))

(defn generate-script
  "The script of all the motions that need it, or nil if there is none."
  [objects shapes]
  (let [tracks  (group-by #(cgm/script-kind objects %) (cgm/get-tracks objects shapes))
        motions (d/without-nils
                 {:marquee (not-empty (into [] (keep #(get-marquee objects %)) (:marquee tracks)))
                  :appear  (not-empty (group-motions (:appear tracks) #(get-appear objects %)))
                  :scroll  (not-empty (group-motions (:scroll tracks) #(get-scroll objects %)))
                  :state   (not-empty (mapv #(get-state objects %) (:state tracks)))})
        split?  (boolean (some :split (mapcat :targets (:appear motions))))]
    (when (seq motions)
      (dm/str
       "(() => {\n"
       (->> ["// Without them everything is already in its place
if (matchMedia('(prefers-reduced-motion: reduce)').matches) return;"
             (dm/str "const motions = " (js/JSON.stringify (clj->js motions) nil 2) ";")
             "const all = (selector) => [...document.querySelectorAll(selector)];"
             (when (or (:appear motions) (:scroll motions)) area-part)
             ;; It goes first, so the others find the copies
             (when (:marquee motions) marquee-part)
             (when split? split-part)
             (when (:appear motions) play-part)
             (when split? play-pieces-part)
             (when (:appear motions) (appear-part split?))
             (when (:scroll motions) scroll-part)
             (when (:state motions) state-part)]
            (remove nil?)
            (map indent)
            (str/join "\n\n"))
       "\n})();\n"))))
