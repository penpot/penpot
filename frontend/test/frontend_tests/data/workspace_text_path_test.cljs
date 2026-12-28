;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns frontend-tests.data.workspace-text-path-test
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.geom.point :as gpt]
   [app.common.test-helpers.compositions :as cthc]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.types.text-path :as ctxp]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.path.state :as path.state]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.text-path :as dwtp]
   [app.main.data.workspace.texts :as dwt]
   [app.main.data.workspace.undo :as dwu]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [frontend-tests.logic.path-test-helpers :as pth]
   [frontend-tests.tokens.helpers.state :as tohs]
   [potok.v2.core :as ptk]))

(def ^:private arc
  [{:command :move-to :params {:x 10.0 :y 100.0}}
   {:command :curve-to :params {:c1x 40.0 :c1y 20.0 :c2x 160.0 :c2y 20.0 :x 190.0 :y 100.0}}])

(def ^:private closed-arc
  (conj arc {:command :close-path :params {}}))

(defn- shape
  [attrs]
  (cts/setup-shape (merge {:parent-id uuid/zero :frame-id uuid/zero} attrs)))

(defn- text [] (shape {:type :text :x 0 :y 0 :width 50 :height 20}))
(defn- curve [] (shape {:type :path :content (path/content arc)}))

(defn- objects-of
  [& shapes]
  (into {uuid/zero {:id uuid/zero :type :frame :shapes (mapv :id shapes)}}
        (map (juxt :id identity))
        shapes))

(t/deftest attach-pair-is-the-text-and-the-path
  (let [text  (text)
        curve (curve)]
    (t/is (= [text curve]
             (dwtp/get-attach-pair (objects-of text curve) [curve text])))))

(t/deftest attach-pair-accepts-a-rect
  (let [text (text)
        rect (shape {:type :rect :x 0 :y 0 :width 10 :height 10})]
    (t/is (some? (dwtp/get-attach-pair (objects-of text rect) [text rect])))))

(t/deftest attach-pair-rejects-a-board
  (let [text  (text)
        board (shape {:type :frame :x 0 :y 0 :width 10 :height 10})]
    (t/is (nil? (dwtp/get-attach-pair (objects-of text board) [text board])))))

(t/deftest attach-pair-rejects-two-texts
  (let [a (text)
        b (text)]
    (t/is (nil? (dwtp/get-attach-pair (objects-of a b) [a b])))))

(t/deftest attach-pair-rejects-three-shapes
  (let [text (text)
        a    (curve)
        b    (curve)]
    (t/is (nil? (dwtp/get-attach-pair (objects-of text a b) [text a b])))))

(t/deftest attach-pair-rejects-a-text-already-on-a-curve
  (let [text  (ctxp/attach (text) arc)
        curve (curve)]
    (t/is (nil? (dwtp/get-attach-pair (objects-of text curve) [text curve])))))

(t/deftest detach-adds-the-curve-as-a-path-above-the-text
  (let [text    (ctxp/attach (text) arc)
        objects (objects-of text)
        changes (dwtp/generate-detach-changes (pcb/empty-changes nil uuid/zero) objects (:id text))
        added   (->> (:redo-changes changes) (filter #(= :add-obj (:type %))) first)
        updated (->> (:redo-changes changes) (filter #(= :mod-obj (:type %))) first)]
    (t/is (= :path (get-in added [:obj :type])))
    (t/is (= (path/content arc) (get-in added [:obj :content])))
    (t/is (= 1 (:index added)))
    (t/is (= (:id text) (:id updated)))))

(defn- text-on-path-file
  []
  (let [attrs (-> (text)
                  (update :content txt/change-text "Hello")
                  (ctxp/attach arc)
                  (dissoc :id :parent-id :frame-id))]
    (cths/add-sample-shape (cthf/sample-file :file1) :text1 attrs)))

(t/deftest edit-curve-opens-a-path-copy-of-the-curve
  (t/async
    done
    (let [file  (text-on-path-file)
          text  (cths/get-shape file :text1)
          store (ths/setup-store file)]
      (ths/run-store
       store done (pth/start-path-edition-events (:id text))
       (fn [state]
         (let [copy (get-in state [:workspace-drawing :object])]
           (t/is (= :path (:type copy)))
           (t/is (= (:id text) (:id copy)))
           (t/is (= (get-in text [:text-path :content]) (:content copy)))
           (t/is (empty? (:fills copy)))))))))

(t/deftest edited-curve-is-saved-in-the-text
  (t/async
    done
    (let [file  (text-on-path-file)
          text  (cths/get-shape file :text1)
          delta (gpt/point 10 5)
          store (ths/setup-store file)]
      (ths/run-store
       store done (into (pth/start-path-edition-events (:id text))
                        [(pth/move-drawing-content delta) :interrupt])
       (fn [state]
         (let [text' (cths/get-shape (ths/get-file-from-state state) :text1)]
           (t/is (= :text (:type text')))
           (t/is (= (path/move-content (get-in text [:text-path :content]) delta)
                    (get-in text' [:text-path :content])))
           (t/is (= (+ (:x text) 10) (:x text')))
           (t/is (= (+ (:y text) 5) (:y text')))
           (t/is (= (dissoc (:text-path text) :content)
                    (dissoc (:text-path text') :content)))
           (t/is (nil? (get-in state [:workspace-drawing :object])))))))))

(def ^:private edges
  [{:command :move-to :params {:x 10.0 :y 20.0}}
   {:command :line-to :params {:x 90.0 :y 20.0}}
   {:command :move-to :params {:x 10.0 :y 50.0}}
   {:command :line-to :params {:x 90.0 :y 50.0}}])

(t/deftest edit-leaving-an-envelope-one-edge-keeps-the-old-curve
  (t/async
    done
    (let [attrs (-> (text) (ctxp/attach edges :envelope) (dissoc :id :parent-id :frame-id))
          file  (cths/add-sample-shape (cthf/sample-file :file1) :text1 attrs)
          text  (cths/get-shape file :text1)
          store (ths/setup-store file)]
      (ths/run-store
       store done (into (pth/start-path-edition-events (:id text))
                        [#(path.state/set-content % (path/content (take 2 edges))) :interrupt])
       (fn [state]
         (t/is (= (:text-path text)
                  (:text-path (cths/get-shape (ths/get-file-from-state state) :text1)))))))))

(t/deftest unchanged-curve-leaves-the-text-alone
  (t/async
    done
    (let [file  (text-on-path-file)
          text  (cths/get-shape file :text1)
          store (ths/setup-store file)]
      (ths/run-store
       store done (conj (pth/start-path-edition-events (:id text)) :interrupt)
       (fn [state]
         (t/is (= text (cths/get-shape (ths/get-file-from-state state) :text1))))))))

(t/deftest font-change-refits-the-box-of-a-text-on-a-curve
  (t/async
    done
    (let [file        (text-on-path-file)
          text        (cths/get-shape file :text1)
          warp-bounds wasm.api/get-text-warp-bounds
          store       (ths/setup-store file)]
      (thw/setup-wasm-mocks!)
      (set! wasm.api/get-text-warp-bounds (constantly {:x -20 :y -40 :width 300 :height 120}))
      (ths/run-store
       store done [(dwt/update-attrs (:id text) {:font-size "40"})]
       (fn [state]
         (set! wasm.api/get-text-warp-bounds warp-bounds)
         (thw/teardown-wasm-mocks!)
         (let [text' (cths/get-shape (ths/get-file-from-state state) :text1)]
           (t/is (= 300 (get-in text' [:selrect :width])))
           (t/is (= 120 (get-in text' [:selrect :height])))))))))

(t/deftest put-text-on-line-lays-it-on-an-arc-and-edits-it
  (t/async
    done
    (let [file  (cths/add-sample-shape (cthf/sample-file :file1) :text1
                                       :type :text :x 10 :y 20 :width 80 :height 30)
          text  (cths/get-shape file :text1)
          store (ths/setup-store file)]
      (ths/run-store
       store done [(dwtp/put-text-on-line (:id text))]
       (fn [state]
         (let [text'   (cths/get-shape (ths/get-file-from-state state) :text1)
               content (vec (get-in text' [:text-path :content]))]
           (t/is (= [:move-to :curve-to] (mapv :command content)))
           (t/is (= {:x 10 :y 50} (select-keys (:params (first content)) [:x :y])))
           (t/is (= {:x 90 :y 50} (select-keys (get-in content [1 :params]) [:x :y])))
           (t/is (< (get-in content [1 :params :c1y]) 50) "the arc rises")
           (t/is (= (:id text) (get-in state [:workspace-local :edition])))
           (t/is (= :path (get-in state [:workspace-drawing :object :type])))))))))

(t/deftest toggle-text-path-guide-shows-and-hides-the-curve
  (let [id     (uuid/next)
        toggle #(ptk/update (dwtp/toggle-text-path-guide id) %)
        shown  (toggle {})
        hidden (toggle shown)]
    (t/is (= #{id} (get-in shown [:workspace-local :visible-text-paths])))
    (t/is (empty? (get-in hidden [:workspace-local :visible-text-paths])))))

(t/deftest fill-shape-with-text-makes-an-envelope-of-the-shape
  (t/async
    done
    (let [file   (-> (cthf/sample-file :file1)
                     (cths/add-sample-shape :text1 :type :text :x 10 :y 20 :width 80 :height 30)
                     (cths/add-sample-shape :shape1 :type :path :content (path/content closed-arc)))
          text   (cths/get-shape file :text1)
          target (cths/get-shape file :shape1)
          store  (ths/setup-store file)]
      (ths/run-store
       store done [(dws/select-shapes (d/ordered-set (:id text) (:id target)))
                   (dwtp/attach-text-to-path :envelope)]
       (fn [state]
         (let [file' (ths/get-file-from-state state)
               text' (cths/get-shape file' :text1)]
           (t/is (ctxp/envelope? text'))
           (t/is (= (:content target) (get-in text' [:text-path :content])))
           (t/is (nil? (cths/get-shape file' :shape1)))))))))

(t/deftest fill-shape-with-text-keeps-an-open-path
  (t/async
    done
    (let [file   (-> (cthf/sample-file :file1)
                     (cths/add-sample-shape :text1 :type :text :x 10 :y 20 :width 80 :height 30)
                     (cths/add-sample-shape :shape1 :type :path :content (path/content arc)))
          text   (cths/get-shape file :text1)
          target (cths/get-shape file :shape1)
          store  (ths/setup-store file)]
      (ths/run-store
       store done [(dws/select-shapes (d/ordered-set (:id text) (:id target)))
                   (dwtp/attach-text-to-path :envelope)]
       (fn [state]
         (let [file' (ths/get-file-from-state state)]
           (t/is (not (ctxp/has-text-path? (cths/get-shape file' :text1))))
           (t/is (some? (cths/get-shape file' :shape1)))))))))

(defn- attach-to
  "Attach text `:text1` of `file` to the shape labelled `target`, then
  check the resulting file with `check`."
  [file target check]
  (t/async
    done
    (let [store (ths/setup-store file)]
      (ths/run-store
       store done [(dws/select-shapes (d/ordered-set (cthi/id :text1) (cthi/id target)))
                   (dwtp/attach-text-to-path)]
       (fn [state]
         (check (ths/get-file-from-state state)))))))

(defn- add-text-and-curve
  "Add text `:text1` and a path labelled `label` with `attrs` to `file`."
  [file label & {:as attrs}]
  (-> file
      (cths/add-sample-shape :text1 :type :text :x 10 :y 20 :width 80 :height 30)
      (cths/add-sample-shape label (merge {:type :path :content (path/content arc)} attrs))))

(t/deftest attach-to-a-main-child-removes-it-from-the-copies
  (let [file (-> (cthf/sample-file :file1)
                 (cthc/add-simple-component-with-copy :component1 :main1 :main-child :copy1
                                                      :main-child-params {:type :path
                                                                          :content (path/content arc)})
                 (cths/add-sample-shape :text1 :type :text :x 10 :y 20 :width 80 :height 30))]
    (attach-to file :main-child
               (fn [file']
                 (t/is (nil? (cths/get-shape file' :main-child)))
                 (t/is (empty? (:shapes (cths/get-shape file' :copy1))))))))

(t/deftest attach-to-the-only-child-of-a-group-removes-the-group
  (let [file (-> (cthf/sample-file :file1)
                 (cthc/add-group :group1)
                 (add-text-and-curve :shape1 :parent-label :group1))]
    (attach-to file :shape1
               (fn [file']
                 (t/is (nil? (cths/get-shape file' :shape1)))
                 (t/is (nil? (cths/get-shape file' :group1)))))))

(defn- get-shape-in-store
  [store label]
  (cths/get-shape (ths/get-file-from-state @store) label))

(t/deftest ^:async undo-attach-to-a-bool-brings-back-its-children
  (let [file  (-> (cthf/sample-file :file1)
                  (cths/add-sample-shape :text1 :type :text :x 10 :y 20 :width 80 :height 30)
                  (cths/add-sample-shape :bool1 :type :bool :bool-type :union
                                         :content (path/content closed-arc))
                  (cths/add-sample-shape :rect1 :type :rect :parent-label :bool1)
                  (cths/add-sample-shape :rect2 :type :rect :parent-label :bool1))
        store (ths/setup-store file)]
    (ptk/emit! store (tohs/watch-undo-stack))
    (ptk/emit! store (dws/select-shapes (d/ordered-set (cthi/id :text1) (cthi/id :bool1))))
    (ptk/emit! store (dwtp/attach-text-to-path))
    (await (async/wait-for-store store #(nil? (get-shape-in-store store :bool1)) "attached"))
    (await (async/wait-for-store store #(empty? (get-in @store [:workspace-undo :transaction]))
                                 "attach undo step closed"))
    (ptk/emit! store dwu/undo)
    (await (async/wait-for-store store #(some? (get-shape-in-store store :bool1)) "undone"))
    (t/is (= [(cthi/id :rect1) (cthi/id :rect2)]
             (:shapes (get-shape-in-store store :bool1))))
    (t/is (some? (get-shape-in-store store :rect1)))
    (t/is (some? (get-shape-in-store store :rect2)))
    (rx/dispose! store)))

(t/deftest distort-stretches-the-text-between-its-box-edges
  (t/async
    done
    (let [file  (cths/add-sample-shape (cthf/sample-file :file1) :text1
                                       :type :text :x 10 :y 20 :width 80 :height 30)
          text  (cths/get-shape file :text1)
          store (ths/setup-store file)]
      (ths/run-store
       store done [(dwtp/distort-text (:id text))]
       (fn [state]
         (let [text'   (cths/get-shape (ths/get-file-from-state state) :text1)
               content (vec (get-in text' [:text-path :content]))]
           (t/is (ctxp/envelope? text'))
           (t/is (= [:move-to :line-to :move-to :line-to] (mapv :command content)))
           (t/is (= [[10 20] [90 20] [10 50] [90 50]]
                    (mapv (fn [{:keys [params]}] [(:x params) (:y params)]) content)))
           (t/is (= (:id text) (get-in state [:workspace-local :edition])))))))))

(t/deftest set-text-path-lays-text-on-a-curve-with-offset-and-flip
  (t/async
    done
    (let [file  (cths/add-sample-shape (cthf/sample-file :file1) :text1
                                       :type :text :x 10 :y 20 :width 80 :height 30)
          text  (cths/get-shape file :text1)
          store (ths/setup-store file)]
      (ths/run-store
       store done [(dwtp/set-text-path (:id text) {:content arc :start-offset 0.5 :flip true})]
       (fn [state]
         (let [text' (cths/get-shape (ths/get-file-from-state state) :text1)]
           (t/is (= {:content (path/content arc) :start-offset 0.5 :flip true}
                    (:text-path text')))))))))

(t/deftest set-text-path-to-nil-lays-text-flat-without-a-path-layer
  (t/async
    done
    (let [file  (text-on-path-file)
          text  (cths/get-shape file :text1)
          store (ths/setup-store file)]
      (ths/run-store
       store done [(dwtp/set-text-path (:id text) nil)]
       (fn [state]
         (let [file' (ths/get-file-from-state state)]
           (t/is (not (ctxp/has-text-path? (cths/get-shape file' :text1))))
           (t/is (not-any? #(= :path (:type %))
                           (vals (:objects (cthf/current-page file')))))))))))
