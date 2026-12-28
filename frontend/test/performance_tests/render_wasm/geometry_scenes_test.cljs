;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns performance-tests.render-wasm.geometry-scenes-test
  (:require
   ["node:child_process" :as child-process]
   ["node:crypto" :as crypto]
   ["node:path" :as node-path]
   [app.common.data :as d]
   [app.common.geom.rect :as grc]
   [app.common.types.path :as path]
   [app.common.uuid :as uuid]
   [benches.render-wasm.cases :as cases]
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.runtime.scene :as scene]
   ;; These 3 register the scenes, do not remove
   [benches.render-wasm.scenes.masks]
   [benches.render-wasm.scenes.paths]
   [benches.render-wasm.scenes.plus]
   [benches.render-wasm.snapshot :as snapshot]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]
   [performance-tests.render-wasm.test-helpers :as helpers]))

(t/deftest curved-paths-use-canonical-content-and-stable-order
  (let [params   {:count 12 :width 1920 :height 1080 :seed 42}
        build    (:build (decl/registered-scene :paths))
        scene    (build params)
        again    (build params)
        shapes   (helpers/children-of scene uuid/zero)
        first    (first shapes)
        content  (vec (:content first))]
    (t/is (= 12 (count shapes)))
    (t/is (= scene again) "same scene parameters and seed reproduce content and ids")
    (t/is (path/content? (:content first)))
    (t/is (= [:move-to :curve-to :line-to :close-path]
             (mapv :command content)))
    (t/is (pos? (:width (:selrect first))))
    (t/is (pos? (:height (:selrect first))))
    (t/is (= (mapv :id shapes) (mapv :id (rest (snapshot/upload-order scene)))))
    (t/is (= scene (snapshot/validate! scene)))))

(t/deftest plus-paths-have-two-crossing-open-lines
  (let [build    (:build (decl/registered-scene :plus))
        scene    (build {:count 8 :width 1920 :height 1080 :seed 42})
        first    (first (helpers/children-of scene uuid/zero))
        segments (vec (:content first))
        [a b c d] segments]
    (t/is (= 8 (count (helpers/children-of scene uuid/zero))))
    (t/is (= [:move-to :line-to :move-to :line-to]
             (mapv :command segments)))
    (t/is (= (get-in a [:params :y]) (get-in b [:params :y]))
          "the first line is horizontal")
    (t/is (< (get-in a [:params :x]) (get-in b [:params :x])))
    (t/is (= (get-in c [:params :x]) (get-in d [:params :x]))
          "the second line is vertical")
    (t/is (< (get-in c [:params :y]) (get-in d [:params :y])))
    (t/is (seq (:strokes first)))
    (t/is (= scene (snapshot/validate! scene)))))

(t/deftest mask-child-order-and-descendants-are-reachable
  (let [build    (:build (decl/registered-scene :masks))
        scene     (build {:width 1920 :height 1080 :seed 42})
        groups    (helpers/children-of scene uuid/zero)
        group     (first groups)
        children  (helpers/children-of scene (:id group))
        mask      (first children)
        uploaded  (snapshot/upload-order scene)]
    (t/is (= 24 (count groups)))
    (t/is (= 241 (count (:objects scene))) "root, groups and their nine children")
    (t/is (= (:id group) (get-in scene [:refs [:mask 0]])))
    (t/is (true? (:masked-group group)))
    (t/is (= :circle (:type mask)) "the first child is the mask")
    (t/is (= 9 (count children)))
    (t/is (every? #(= (:id group) (:parent-id %)) children))
    (t/is (= (:selrect mask) (:selrect group)))
    (t/is (= uuid/zero (:id (first uploaded))))
    (t/is (= (:id group) (:id (second uploaded))))
    (t/is (= (:id mask) (:id (nth uploaded 2))))
    (t/is (= (count (:objects scene)) (count uploaded)))
    (t/is (= scene (snapshot/validate! scene)))))


(t/deftest large-board-replays-its-swatches
  (let [build        (:build (decl/registered-scene :large-board))
        get-swatches (fn [scene]
                       (filterv #(= :rect (:type %)) (snapshot/upload-order scene)))
        instance     (build {:seed 42})
        board        (get-in instance [:objects (snapshot/ref-id instance :board)])
        {:keys [x1 y1 x2 y2]} (:selrect board)
        swatches     (get-swatches instance)
        ids          (mapv :id swatches)
        capture      (str (str/join "\n" ids) "\n")]
    (t/testing "The swatches fit inside the board"
      (t/is (= 5000 (count swatches)))
      (t/is (every? (fn [{:keys [selrect]}]
                      (and (<= x1 (:x1 selrect) (:x2 selrect) x2)
                           (<= y1 (:y1 selrect) (:y2 selrect) y2)))
                    swatches)))
    (t/testing "The swatches replay the fixture in upload order across seeds"
      (t/is (= "190069237624276664fac4b6942af2e44107f52cf127be08aa7a728c7d95c47f"
               (crypto/hash "sha256" capture)))
      (t/is (every? #(and (uuid/user-provided? %)
                          (= \8 (nth (str %) 14)))
                    ids))
      (t/is (= ids (mapv :id (get-swatches (build {:seed 43}))))))))

(t/deftest large-board-uuid-generator-contract
  (let [script (str "const epoch = Date.UTC(2025, 0, 1);\n"
                    "let now = epoch, byte = 255;\n"
                    "Date.now = () => now;\n"
                    "crypto.getRandomValues = buffer => buffer.fill(byte);\n"
                    "const {next} = await import('./uuid.js');\n"
                    "for (const [ms, value] of [[0, 255], [0, 17], [0, 33], [1, 42], [1, 67]]) {\n"
                    "  now = epoch + ms;\n"
                    "  byte = value;\n"
                    "  console.log(String(next()));\n"
                    "}")
        output (child-process/execFileSync
                (.-execPath js/process)
                #js ["--input-type=module" "-e" script]
                #js {:cwd (node-path/dirname (aget js/process.argv 1))
                     :encoding "utf8"
                     :timeout 5000})]
    (t/is (= ["ffffffff-ffff-80ff-8005-830e78003fff"
              "ffffffff-ffff-80ff-8005-830e78000000"
              "ffffffff-ffff-80ff-8005-830e78000001"
              "ffffffff-ffff-80ff-8005-830e78006a2a"
              "ffffffff-ffff-80ff-8005-830e78006a2b"]
             (str/split-lines output))
          "Review the large-board UUID capture when uuid/next changes.")))

(defn- build-case
  [id]
  (let [descriptor (d/seek #(= id (:id %)) (cases/collect-cases {:master-seed 42}))
        recipe     (decl/registered-scene (:scene descriptor))]
    {:view (:view descriptor)
     :scene (scene/build recipe descriptor)}))

(t/deftest large-board-moves-start-from-the-same-scene-and-view
  (t/is (= (build-case :large-board/drag) (build-case :large-board/move))))

(defn- check-mosaic
  [instance label left side]
  (let [id       (snapshot/ref-id instance label)
        board    (get-in instance [:objects id])
        squares  (helpers/children-of instance id)
        colors   (group-by #(get-in % [:fills 0 :fill-color]) squares)
        covered? (fn [color x y]
                   (let [tiles (set (map helpers/selrect (get colors color)))]
                     (every? tiles (for [dx (range 0 192 side)
                                         dy (range 0 192 side)]
                                     [(+ x dx) (+ y dy) side side]))))]
    (t/is (= :frame (:type board)))
    (t/is (= uuid/zero (:parent-id board)))
    (t/is (false? (:show-content board)))
    (t/is (= [left 32 384 384] (helpers/selrect board)))
    (t/is (covered? "#496acc" left 32))
    (t/is (covered? "#368780" (+ left 192) 32))
    (t/is (covered? "#b14d65" left 224))
    (t/is (covered? "#a16624" (+ left 192) 224))))

(t/deftest mosaic-drags-start-with-the-same-four-quadrants
  (let [coarse   (build-case :mosaics/drag-coarse)
        fine     (build-case :mosaics/drag-fine)
        instance (:scene coarse)]
    (t/is (= coarse fine))
    (t/is (= {:scale 1 :x 0 :y 0 :viewport {:width 1008 :height 496 :dpr 1}}
             (:view coarse)))
    (t/is (= 2311 (count (:objects instance))))
    (check-mosaic instance :coarse 32 192)
    (check-mosaic instance :fine 544 8)))

(defn- get-visible-swatches
  [{:keys [scene view]}]
  (let [{:keys [x y viewport]} view
        bounds                (grc/make-rect x y (:width viewport) (:height viewport))]
    (for [{:keys [selrect fills]} (helpers/root-shapes scene)
          :when (grc/overlaps-rects? bounds selrect)]
      [(- (:x selrect) x) (- (:y selrect) y)
       (:width selrect) (:height selrect) fills])))

(t/deftest swatch-page-views-show-matching-patches
  (let [near     (build-case :swatch-page/open-near)
        far      (build-case :swatch-page/open-far)
        swatches (helpers/root-shapes (:scene near))
        visible  (get-visible-swatches near)
        strip    (grc/make-rect 544 24 445 442)]
    (t/is (= (:scene near) (:scene far)))
    (t/is (= {:scale 1 :x 0 :y 0 :viewport {:width 480 :height 480 :dpr 1}}
             (:view near)))
    (t/is (= (assoc (:view near) :x 2048) (:view far)))
    (t/is (= 2176 (count swatches)))
    (t/is (= 64 (count visible)))
    (t/is (= visible (get-visible-swatches far)))
    (t/is (= 2048 (count (filter #(grc/contains-rect? strip (:selrect %)) swatches))))))

(t/deftest camera-cases-share-each-scene-seed
  (doseq [scene-id [:paths :plus :masks]]
    (let [selected (->> (cases/collect-cases {:master-seed 42})
                        (filter #(= scene-id (:scene %)))
                        vec)]
      (t/is (= #{"load" "pan" "zoom"} (set (map (comp name :id) selected))))
      (t/is (= 1 (count (set (map :scene-seed selected)))))
      (t/is (every? #(not (contains? % :run!)) selected)))))
