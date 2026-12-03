;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns common-tests.files-branch-merge-translation-order-test
  "A side that moves a shape out of a container and then deletes the
  container keeps the shape: the merge's translation must not delete it
  with the container."
  (:require
   [app.common.files.branch-merge :as bm]
   [app.common.files.changes :as cfc]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private page-id (uuid/custom 7 1))

(defn- shape
  [id type name x y]
  (cts/setup-shape {:id id :type type :name name :x x :y y :width 40 :height 40}))

(defn- add
  [id parent type name]
  {:type :add-obj :page-id page-id :id id
   :parent-id parent :frame-id parent
   :obj (shape id type name 0 0)})

(defn- doc
  "File data with one page built by `changes`, through the production
  change pipeline."
  [changes]
  (cfc/process-changes (ctf/make-file-data (uuid/custom 7 2) nil)
                       (into [{:type :add-page :id page-id :name "Page 1"}] changes)))

(defn- edit
  [data & changes]
  (cfc/process-changes data (vec changes)))

(defn- mov
  [id parent & {:keys [index]}]
  {:type :mov-objects :page-id page-id :parent-id parent :shapes [id]
   :index index :ignore-touched true})

(defn- del
  [id]
  {:type :del-obj :page-id page-id :id id :ignore-touched true})

(defn- rename
  [id name]
  {:type :mod-obj :page-id page-id :id id
   :operations [{:type :set :attr :name :val name}]})

(defn- objects
  [data]
  (get-in data [:pages-index page-id :objects]))

(defn- merge-into
  "Merge `branch` into `source` and replay the translated changes on the
  source."
  [base source branch]
  (let [{:keys [conflicts]} (bm/compute-merge base source branch :branch->source)
        {:keys [changes unsupported]} (bm/compute-changes base source branch)]
    (t/is (empty? conflicts))
    (t/is (empty? unsupported))
    (cfc/process-changes source changes)))

(t/deftest a-shape-moved-out-of-a-deleted-board-survives
  ;; the branch moves C out of F1 to the page root, between A and F1, and
  ;; then deletes F1; the source is the base
  (let [a (uuid/custom 7 10) f1 (uuid/custom 7 11) b (uuid/custom 7 12)
        c (uuid/custom 7 13) d (uuid/custom 7 14)
        base   (doc [(add a uuid/zero :rect "A")
                     (add f1 uuid/zero :frame "F1")
                     (add b uuid/zero :rect "B")
                     (add c f1 :rect "C")
                     (add d f1 :rect "D")])
        branch (edit base (mov c uuid/zero :index 1) (del f1))
        merged (merge-into base base branch)
        mo     (objects merged)]
    (t/is (contains? mo c))
    (t/is (= uuid/zero (get-in mo [c :parent-id])))
    (t/is (= uuid/zero (get-in mo [c :frame-id])))
    (t/is (= [a c b] (get-in mo [uuid/zero :shapes])))
    (t/is (not (contains? mo f1)))
    (t/is (not (contains? mo d)))
    (t/is (= (objects branch) mo))))

;; The base of the merge-law harness: F1 > F3 > R2, F1 > R1, F2 > R3.
(def ^:private f1 (uuid/custom 7 21))
(def ^:private f2 (uuid/custom 7 22))
(def ^:private f3 (uuid/custom 7 23))
(def ^:private r1 (uuid/custom 7 24))
(def ^:private r2 (uuid/custom 7 25))
(def ^:private r3 (uuid/custom 7 26))

(defn- law-base
  []
  (doc [(add f1 uuid/zero :frame "F1")
        (add f2 uuid/zero :frame "F2")
        (add f3 f1 :frame "F3")
        (add r1 f1 :rect "R1")
        (add r2 f3 :rect "R2")
        (add r3 f2 :rect "R3")]))

(t/deftest empty-main-law-move-then-delete
  ;; main = base, so the merged document is the branch document. The
  ;; branch moves R3 out of F2 into F3 and then deletes F2
  (let [base   (law-base)
        branch (edit base (mov r3 f3) (del f2))
        merged (merge-into base base branch)]
    (t/is (contains? (objects merged) r3))
    (t/is (= f3 (get-in (objects merged) [r3 :parent-id])))
    (t/is (= (objects branch) (objects merged)))))

(t/deftest local-church-rosser-move-then-delete
  ;; main renames R1; the branch moves R3 out of F2 into F3 and deletes
  ;; F2. The footprints are disjoint, so merging the branch into main and
  ;; updating the branch from main give the same document
  (let [base     (law-base)
        main     (edit base (rename r1 "n1"))
        branch   (edit base (mov r3 f3) (del f2))
        merged   (merge-into base main branch)
        updated  (merge-into base branch main)]
    (t/is (contains? (objects merged) r3))
    (t/is (= (objects updated) (objects merged)))))
