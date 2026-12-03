;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns frontend-tests.data.workspace-text-path-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.text-path :as ctxp]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.text-path :as dwtp]
   [cljs.test :as t :include-macros true]))

(def ^:private arc
  [{:command :move-to :params {:x 10.0 :y 100.0}}
   {:command :curve-to :params {:c1x 40.0 :c1y 20.0 :c2x 160.0 :c2y 20.0 :x 190.0 :y 100.0}}])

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
