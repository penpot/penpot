;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns common-tests.files-branch-merge-move-into-deleted-test
  "One side moves an existing shape into a container the other side
  deleted. The merge and the update report one conflict naming the
  deleted container and the moved shape, and either resolution replays
  into a file the validator accepts."
  (:require
   [app.common.files.branch-merge :as bm]
   [app.common.files.changes :as cfc]
   [app.common.files.validate :as cfv]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private page-id (uuid/custom 7 1))

(defn- add-tree-shape
  [page id parent type name]
  (let [parent   (or parent uuid/zero)
        pobj     (get-in page [:objects parent])
        frame-id (if (= :frame (:type pobj)) parent (:frame-id pobj))
        shape    (cts/setup-shape {:id id :type type :name name
                                   :x 0 :y 0 :width 10 :height 10})]
    (ctst/add-shape id shape page frame-id parent nil true)))

(defn- tree-data
  "File data with one page built from `specs`, each `[id parent type
  name]`, parents first."
  [& specs]
  (let [page (reduce (fn [page [id parent type name]]
                       (add-tree-shape page id parent type name))
                     (ctp/make-empty-page {:id page-id :name "Page 1"})
                     specs)]
    {:pages [page-id] :pages-index {page-id page}
     :colors {} :typographies {} :components {} :media {}}))

(defn- objects [data] (get-in data [:pages-index page-id :objects]))

(defn- move
  "`data` with `id` moved into `parent` through the production change
  pipeline."
  [data id parent]
  (cfc/process-changes data [{:type :mov-objects :page-id page-id :parent-id parent
                              :index 0 :shapes [id] :ignore-touched true}]))

(defn- delete
  [data id]
  (update-in data [:pages-index page-id] ctst/delete-shape id true))

(defn- errors
  [data]
  (cfv/validate-file {:id (uuid/next) :data data :features #{"components/v2"}} {}))

(defn- integrate
  "Run the integration as the backend does. `:merge` applies the branch
  to the source, `:update` the source to the branch. `resolutions` are
  keyed by document, as the compare panel sends them. Returns the
  summary, the change vector, and the replayed target."
  [kind base source branch resolutions]
  (if (= :merge kind)
    (let [summary (bm/compute-merge base source branch :branch->source)
          {:keys [changes unsupported]} (bm/compute-changes base source branch resolutions summary)]
      {:summary summary :changes changes :unsupported unsupported
       :ours branch :data (cfc/process-changes source changes)})
    (let [summary  (bm/compute-merge base source branch :source->branch)
          flip     {:source :branch :branch :source}
          inverted (update-vals resolutions flip)
          {:keys [changes unsupported]} (bm/compute-changes base branch source inverted summary)]
      {:summary summary :changes changes :unsupported unsupported
       :ours source :data (cfc/process-changes branch changes)})))

(defn- uncarried-clean-changes
  "The clean shape changes of `summary` the replayed target does not
  hold: an added or modified shape away from the parent the changing
  side gave it, or a deleted shape still present."
  [{:keys [summary ours data]}]
  (let [result (objects data)
        mine   (objects ours)]
    (into []
          (remove (fn [{:keys [id status]}]
                    (case status
                      :deleted (not (contains? result id))
                      (= (:parent-id (get mine id)) (:parent-id (get result id))))))
          (filter #(= :shape (:kind %)) (:changes summary)))))

(defn- scenario
  "Base: frame F1 holding frame G, and rectangle F2 on the page root.
  One document deletes F1 and the other moves F2 into `target` (F1 or
  G). `kind` `:merge` gives the move to the branch, `:update` to the
  source."
  [kind target-key]
  (let [f1 (uuid/next) g (uuid/next) f2 (uuid/next)
        base   (tree-data [f1 nil :frame "F1"] [g f1 :frame "G"] [f2 nil :rect "F2"])
        target (get {:f1 f1 :g g} target-key)
        moved  (move base f2 target)
        gone   (delete base f1)
        [source branch] (if (= :merge kind) [gone moved] [moved gone])]
    {:f1 f1 :g g :f2 f2 :target target
     :base base :source source :branch branch
     ;; the document whose side wins under each resolution
     :mover   (if (= :merge kind) :branch :source)
     :deleter (if (= :merge kind) :source :branch)}))

(defn- check-move-into-deleted
  [kind target-key]
  (let [{:keys [f1 g f2 target base source branch mover deleter]} (scenario kind target-key)
        {:keys [summary] :as unresolved} (integrate kind base source branch {})
        conflicts (:conflicts summary)
        conflict  (first conflicts)]

    (t/testing "one conflict names the deleted container and the moved shape"
      (t/is (= [f1] (mapv :id conflicts)))
      (t/is (= [f2] (mapv :id (:subtree-edits conflict))))
      (t/is (not-any? #(= f2 (:id %)) (:changes summary))))

    (t/testing "the summary reports no clean change the vector leaves out"
      (t/is (= [] (uncarried-clean-changes unresolved))))

    (t/testing "keeping the move restores the container around the moved shape"
      (let [res {f1 mover}
            {:keys [data unsupported] :as run} (integrate kind base source branch res)
            objs (objects data)]
        (t/is (bm/conflict-resolved? conflict mover))
        (t/is (empty? unsupported))
        (t/is (nil? (errors data)))
        (t/is (= [] (uncarried-clean-changes run)))
        (t/is (contains? objs f1))
        (t/is (contains? objs g))
        (t/is (= target (get-in objs [f2 :parent-id])))
        (t/is (some #{f2} (get-in objs [target :shapes])))))

    (t/testing "keeping the deletion leaves the moved shape where the deleting side has it"
      (let [res {f1 deleter}
            {:keys [data unsupported] :as run} (integrate kind base source branch res)
            objs (objects data)]
        (t/is (empty? unsupported))
        (t/is (nil? (errors data)))
        (t/is (= [] (uncarried-clean-changes run)))
        (t/is (not (contains? objs f1)))
        (t/is (not (contains? objs g)))
        (t/is (= uuid/zero (get-in objs [f2 :parent-id])))
        (t/is (some #{f2} (get-in objs [uuid/zero :shapes])))))))

(t/deftest merge-move-into-deleted-parent-conflicts
  (check-move-into-deleted :merge :f1))

(t/deftest merge-move-into-deleted-descendant-conflicts
  (check-move-into-deleted :merge :g))

(t/deftest update-move-into-deleted-parent-conflicts
  (check-move-into-deleted :update :f1))

(t/deftest update-move-into-deleted-descendant-conflicts
  (check-move-into-deleted :update :g))

(t/deftest a-moved-shape-keeps-its-other-edits-clean
  ;; the branch moves group H, with its child K, into F1 and renames H;
  ;; the source deletes F1. The conflict decides the move only: the
  ;; rename stays a clean change and lands under either resolution, and
  ;; K, which changes only by travelling with H, reports nothing
  (let [f1 (uuid/next) h (uuid/next) k (uuid/next)
        base   (tree-data [f1 nil :frame "F1"] [h nil :group "H"] [k h :rect "K"])
        source (delete base f1)
        branch (-> (move base h f1)
                   (assoc-in [:pages-index page-id :objects h :name] "H renamed"))
        {:keys [summary]} (integrate :merge base source branch {})]
    (t/is (= [f1] (mapv :id (:conflicts summary))))
    (t/is (= [h] (mapv :id (:subtree-edits (first (:conflicts summary))))))
    (t/is (= [[h #{:name}]]
             (mapv (juxt :id (comp set keys :changed-attrs)) (:changes summary))))
    (doseq [[side parent] [[:branch f1] [:source uuid/zero]]]
      (let [{:keys [data]} (integrate :merge base source branch {f1 side})
            objs (objects data)]
        (t/testing (str "resolved to " side)
          (t/is (nil? (errors data)))
          (t/is (= parent (get-in objs [h :parent-id])))
          (t/is (= "H renamed" (get-in objs [h :name])))
          (t/is (= h (get-in objs [k :parent-id]))))))))
