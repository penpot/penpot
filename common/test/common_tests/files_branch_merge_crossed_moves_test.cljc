;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns common-tests.files-branch-merge-crossed-moves-test
  "The source moves board A into board B (or into B's child B1) and the
  branch moves B into A. Taking both moves would put each board inside
  the other. The merge and the update report one conflict naming both
  boards, and either resolution replays into a file the validator
  accepts, with both boards where the chosen side put them."
  (:require
   [app.common.files.branch-merge :as bm]
   [app.common.files.changes :as cfc]
   [app.common.files.validate :as cfv]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private page-id (uuid/custom 7 2))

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

(defn- bare-id
  "A summary id without the page it may be scoped to."
  [id]
  (if (vector? id) (second id) id))

(defn- named-shapes
  "The shapes a conflict names: its own and the ones it decides for."
  [conflict]
  (into #{(bare-id (:id conflict))} (map (comp bare-id :id)) (:subtree-edits conflict)))

(defn- scenario
  "Base: boards A and B on the page root, B holding board B1. The source
  moves A into `into-key` (B or B1) and the branch moves B into A."
  [into-key]
  (let [a (uuid/next) b (uuid/next) b1 (uuid/next)
        base (tree-data [a nil :frame "A"] [b nil :frame "B"] [b1 b :frame "B1"])
        host (get {:b b :b1 b1} into-key)]
    {:a a :b b :b1 b1 :host host
     :base base
     :source (move base a host)
     :branch (move base b a)}))

(defn- placed?
  "True when `id` sits under `parent` in `objs`, on both ends of the link."
  [objs id parent]
  (and (= parent (get-in objs [id :parent-id]))
       (boolean (some #{id} (get-in objs [parent :shapes])))))

(defn- check-crossed-moves
  [kind into-key]
  (let [{:keys [a b b1 host base source branch]} (scenario into-key)
        {:keys [summary] :as unresolved} (integrate kind base source branch {})
        conflicts (:conflicts summary)
        conflict  (first conflicts)]

    (t/testing "one conflict names both boards"
      (t/is (= 1 (count conflicts)))
      (t/is (= #{a b} (named-shapes conflict)))
      (t/is (not-any? #(contains? #{a b} (bare-id (:id %))) (:changes summary))))

    (t/testing "the summary reports no clean change the vector leaves out"
      (t/is (= [] (uncarried-clean-changes unresolved))))

    (t/testing "keeping the source's moves puts A inside B and leaves B where the source has it"
      (let [{:keys [data unsupported]} (integrate kind base source branch {(:id conflict) :source})
            objs (objects data)]
        (t/is (bm/conflict-resolved? conflict :source))
        (t/is (empty? unsupported))
        (t/is (nil? (errors data)))
        (t/is (placed? objs a host))
        (t/is (placed? objs b uuid/zero))
        (t/is (placed? objs b1 b))))

    (t/testing "keeping the branch's moves puts B inside A and leaves A where the branch has it"
      (let [{:keys [data unsupported]} (integrate kind base source branch {(:id conflict) :branch})
            objs (objects data)]
        (t/is (bm/conflict-resolved? conflict :branch))
        (t/is (empty? unsupported))
        (t/is (nil? (errors data)))
        (t/is (placed? objs b a))
        (t/is (placed? objs a uuid/zero))
        (t/is (placed? objs b1 b))))))

(t/deftest merge-crossed-moves-conflict
  (check-crossed-moves :merge :b))

(t/deftest update-crossed-moves-conflict
  (check-crossed-moves :update :b))

(t/deftest merge-move-into-a-descendant-crosses
  (check-crossed-moves :merge :b1))

(t/deftest update-move-into-a-descendant-crosses
  (check-crossed-moves :update :b1))

(t/deftest chained-moves-stay-clean
  ;; the source moves A into B and the branch moves C into A: the moves
  ;; chain without closing a loop, so both directions apply both clean
  (let [a (uuid/next) b (uuid/next) c (uuid/next)
        base   (tree-data [a nil :frame "A"] [b nil :frame "B"] [c nil :frame "C"])
        source (move base a b)
        branch (move base c a)]
    (doseq [kind [:merge :update]]
      (t/testing (str kind)
        (let [{:keys [summary data] :as run} (integrate kind base source branch {})
              objs (objects data)]
          (t/is (= [] (:conflicts summary)))
          (t/is (= [] (uncarried-clean-changes run)))
          (t/is (nil? (errors data)))
          (t/is (placed? objs a b))
          (t/is (placed? objs c a)))))))

(defn- delete
  [data id]
  (update-in data [:pages-index page-id] ctst/delete-shape id true))

(defn- rename
  [data id name]
  (assoc-in data [:pages-index page-id :objects id :name] name))

(defn- check-crossed-move-with-other-edits
  ;; the side whose move the integration brings in also renames the
  ;; shape it moves: B in a merge, A in an update
  [kind]
  (let [a (uuid/next) b (uuid/next)
        base     (tree-data [a nil :frame "A"] [b nil :frame "B"])
        merge?   (= :merge kind)
        source   (cond-> (move base a b) (not merge?) (rename a "A2"))
        branch   (cond-> (move base b a) merge? (rename b "B2"))
        {:keys [summary]} (integrate kind base source branch {})
        entries  (concat (:changes summary) (:conflicts summary))
        conflict (first (:conflicts summary))]

    (t/testing "one entry per key, and one conflict naming both boards"
      (t/is (= (count entries) (count (into #{} (map :key) entries))))
      (t/is (= 1 (count (:conflicts summary))))
      (t/is (= #{a b} (named-shapes conflict)))
      (t/is (not-any? #(contains? #{a b} (bare-id (:id %))) (:changes summary))))

    (doseq [[side doc] [[:source source] [:branch branch]]]
      (t/testing (str "resolved to " side)
        (let [{:keys [data unsupported]} (integrate kind base source branch {(:id conflict) side})
              objs (objects data)]
          (t/is (bm/conflict-resolved? conflict side))
          (t/is (empty? unsupported))
          (t/is (nil? (errors data)))
          (if (= :source side)
            (do (t/is (placed? objs a b))
                (t/is (placed? objs b uuid/zero)))
            (do (t/is (placed? objs b a))
                (t/is (placed? objs a uuid/zero))))
          ;; the rename goes with the chosen side
          (t/is (= (get-in (objects doc) [a :name]) (get-in objs [a :name])))
          (t/is (= (get-in (objects doc) [b :name]) (get-in objs [b :name]))))))))

(t/deftest merge-crossed-move-with-a-rename
  (check-crossed-move-with-other-edits :merge))

(t/deftest update-crossed-move-with-a-rename
  (check-crossed-move-with-other-edits :update))

(defn- check-crossing-shape-loses-its-parent
  ;; base: board P holding board A, and board B on the root. The source
  ;; moves A into B and deletes P; the branch moves B into A
  [kind]
  (let [p (uuid/next) a (uuid/next) b (uuid/next)
        base      (tree-data [p nil :frame "P"] [a p :frame "A"] [b nil :frame "B"])
        source    (-> (move base a b) (delete p))
        branch    (move base b a)
        {:keys [summary]} (integrate kind base source branch {})
        conflicts (:conflicts summary)]

    ;; an update also reports the source's deletion of P, which the
    ;; branch edited inside, as a conflict of its own
    (t/testing "one conflict names both boards"
      (t/is (= 1 (count (filter #(= #{a b} (named-shapes %)) conflicts)))))

    (doseq [side [:source :branch]]
      (t/testing (str "resolved to " side)
        (let [res  (into {} (map (fn [c] [(:id c) side])) conflicts)
              {:keys [data unsupported] :as run} (integrate kind base source branch res)
              objs (objects data)]
          (t/is (empty? unsupported))
          (t/is (nil? (errors data)))
          (t/is (= [] (uncarried-clean-changes run)))
          (if (= :source side)
            (do (t/is (placed? objs a b))
                (t/is (placed? objs b uuid/zero)))
            (t/is (placed? objs b a))))))))

(t/deftest merge-crossing-shape-whose-parent-the-target-deleted
  (check-crossing-shape-loses-its-parent :merge))

(t/deftest update-crossing-shape-whose-parent-the-target-deleted
  (check-crossing-shape-loses-its-parent :update))
