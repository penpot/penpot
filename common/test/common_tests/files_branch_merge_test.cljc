;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns common-tests.files-branch-merge-test
  (:require
   [app.common.files.branch-merge :as bm]
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.tokens :as cfo]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(defn- mkdata
  [objects & {:keys [colors]}]
  {:pages-index  {:p1 {:id :p1 :name "Page 1" :objects objects}}
   :colors       (or colors {})
   :typographies {}
   :components   {}
   :media        {}})

(defn- pages-data
  [pages-index pages & {:keys [components]}]
  {:pages-index pages-index
   :pages pages
   :colors {} :typographies {} :media {}
   :components (or components {})})

(t/deftest identity-no-changes
  (let [base (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        r    (bm/compute-merge base base base :branch->source)]
    (t/is (= [] (:changes r)))
    (t/is (= [] (:conflicts r)))
    (t/is (= {:added 0 :modified 0 :deleted 0 :conflicts 0} (:stats r)))))

(t/deftest added-in-branch
  (let [base   (mkdata {:s1 {:id :s1 :name "A"}})
        branch (mkdata {:s1 {:id :s1 :name "A"}
                        :s2 {:id :s2 :name "B"}})
        r      (bm/compute-merge base base branch :branch->source)
        c      (first (filter #(= :added (:status %)) (:changes r)))]
    (t/is (= 1 (-> r :stats :added)))
    (t/is (= 0 (-> r :stats :conflicts)))
    (t/is (= :shape (:kind c)))
    (t/is (= :s2 (:id c)))
    (t/is (= :p1 (:page-id c)))
    (t/is (= "B" (:label c)))))

(t/deftest modified-in-branch
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"}})
        r      (bm/compute-merge base base branch :branch->source)
        c      (first (:changes r))]
    (t/is (= 1 (-> r :stats :modified)))
    (t/is (= :modified (:status c)))
    (t/is (= {:source "red" :branch "blue"} (get-in c [:changed-attrs :fill])))))

(t/deftest root-frame-and-shapes-churn-hidden
  ;; adding a top-level shape mutates the root frame's `:shapes`; that churn
  ;; (and the root frame itself) must NOT show up as a change — only the new shape.
  (let [base   (mkdata {uuid/zero {:id uuid/zero :name "Root Frame" :shapes [:s1]}
                        :s1 {:id :s1 :name "A"}})
        branch (mkdata {uuid/zero {:id uuid/zero :name "Root Frame" :shapes [:s1 :s2]}
                        :s1 {:id :s1 :name "A"}
                        :s2 {:id :s2 :name "B"}})
        r      (bm/compute-merge base base branch :branch->source)]
    (t/is (= #{:s2} (set (map :id (:changes r)))))
    (t/is (= 1 (-> r :stats :added)))
    (t/is (= 0 (-> r :stats :modified)))))

(t/deftest shape-with-only-structural-change-hidden
  ;; under `:same-parent-reorder :ignore` a shape whose ONLY diff is a
  ;; children reorder is not reported, and the merge emits nothing for it
  ;; (the reorder is lost; see the `same-parent-reorder-*` tests for the
  ;; other alternatives)
  (binding [bm/*policies* (assoc bm/default-policies :same-parent-reorder :ignore)]
    (let [base   (mkdata {:s1 {:id :s1 :name "A" :shapes [:c1 :c2]}})
          branch (mkdata {:s1 {:id :s1 :name "A" :shapes [:c2 :c1]}})
          r      (bm/compute-merge base base branch :branch->source)]
      (t/is (= [] (:changes r)))
      (t/is (= 0 (-> r :stats :modified)))
      (t/is (= [] (:changes (bm/compute-changes base base branch)))))))

(t/deftest derived-attrs-stripped-containment-kept-and-merged
  ;; SUMMARY strips only derived/cache attrs (:shapes/:selrect/:points), so
  ;; meaningful attrs incl. reparenting (:parent-id/:frame-id) stay visible.
  ;; MERGE applies scalar attrs via :set, but containment via :mov-objects
  ;; (never :set parent-id/frame-id — that would corrupt the tree).
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"
                             :parent-id :old :frame-id :old
                             :selrect {:x 0} :points [1 2] :shapes [:c1]}})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"
                             :parent-id :new :frame-id :new
                             :selrect {:x 9} :points [3 4] :shapes [:c1 :c2]}})
        r      (bm/compute-merge base base branch :branch->source)
        c      (first (:changes r))
        chg    (bm/compute-changes base base branch)
        ops    (->> (:changes chg)
                    (filter #(= :mod-obj (:type %)))
                    first :operations (map :attr) set)
        movs   (filter #(= :mov-objects (:type %)) (:changes chg))]
    (t/is (= 1 (-> r :stats :modified)))
    ;; summary: meaningful attrs (incl. containment) survive; caches stripped
    (t/is (= #{:fill :parent-id :frame-id} (set (keys (:changed-attrs c)))))
    ;; merge: scalar attrs are :set; containment is NOT a :set op
    (t/is (contains? ops :fill))
    (t/is (not (contains? ops :parent-id)))
    (t/is (not (contains? ops :frame-id)))
    (t/is (not (contains? ops :shapes)))
    ;; merge: reparenting is applied via mov-objects to the branch parent
    (t/is (= 1 (count movs)))
    (t/is (= :new (:parent-id (first movs))))
    (t/is (= [:s1] (:shapes (first movs))))))

(t/deftest move-existing-layer-into-board-is-shown
  ;; reparenting an existing layer into a new board must surface as a change
  ;; on that layer (the user's "I moved the text into the board" action).
  (let [base   (mkdata {:t1 {:id :t1 :name "Text" :type :text
                             :parent-id uuid/zero :frame-id uuid/zero}})
        branch (mkdata {:t1 {:id :t1 :name "Text" :type :text
                             :parent-id :board :frame-id :board}
                        :board {:id :board :name "Board" :type :frame :shapes [:t1]}})
        r      (bm/compute-merge base base branch :branch->source)
        moved  (first (filter #(and (= :modified (:status %)) (= :t1 (:id %))) (:changes r)))]
    (t/is (some? moved))
    (t/is (contains? (:changed-attrs moved) :frame-id))))

(t/deftest shape-entries-carry-type-metadata
  ;; diff entries expose the shape type / component nature so the compare
  ;; view can pick a type-accurate icon and label.
  (let [base   (mkdata {})
        branch (mkdata {:t1 {:id :t1 :name "Title" :type :text}
                        :r1 {:id :r1 :name "Box" :type :rect}
                        :c1 {:id :c1 :name "Btn" :type :frame
                             :component-id (uuid/random) :main-instance true}})
        r      (bm/compute-merge base base branch :branch->source)
        by-id  (into {} (map (juxt :id identity)) (:changes r))]
    (t/is (= :text (get-in by-id [:t1 :shape-type])))
    (t/is (= :rect (get-in by-id [:r1 :shape-type])))
    (t/is (true? (get-in by-id [:c1 :component?])))))

(t/deftest deleted-in-branch
  (let [base   (mkdata {:s1 {:id :s1 :name "A"} :s2 {:id :s2 :name "B"}})
        branch (mkdata {:s1 {:id :s1 :name "A"}})
        r      (bm/compute-merge base base branch :branch->source)
        c      (first (:changes r))]
    (t/is (= 1 (-> r :stats :deleted)))
    (t/is (= :deleted (:status c)))
    (t/is (= :s2 (:id c)))))

(t/deftest added-and-deleted-carry-the-shape
  ;; the open file lacks the shape on one side, so the entry carries it
  ;; whole, as the document that holds it has it, in both directions
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :selrect {:x 1}}
                        :s2 {:id :s2 :name "B" :selrect {:x 2}}})
        branch (mkdata {:s1 {:id :s1 :name "A" :selrect {:x 1}}
                        :s3 {:id :s3 :name "C" :selrect {:x 3}}})
        merge  (into {} (map (juxt :id identity))
                     (:changes (bm/compute-merge base base branch :branch->source)))
        update (into {} (map (juxt :id identity))
                     (:changes (bm/compute-merge base branch base :source->branch)))]
    (t/is (= {:id :s2 :name "B" :selrect {:x 2}} (get-in merge [:s2 :shape])))
    (t/is (= {:id :s3 :name "C" :selrect {:x 3}} (get-in merge [:s3 :shape])))
    (t/is (= {:id :s2 :name "B" :selrect {:x 2}} (get-in update [:s2 :shape])))
    (t/is (= {:id :s3 :name "C" :selrect {:x 3}} (get-in update [:s3 :shape])))))

(t/deftest a-deleted-flow-carries-the-board-it-starts-on
  (let [flow   {:id :f1 :name "Onboarding" :starting-frame :b1}
        base   (assoc-in (mkdata {:b1 {:id :b1 :name "Home"}})
                         [:pages-index :p1 :flows] {:f1 flow})
        branch (assoc-in base [:pages-index :p1 :flows] {})
        merge  (first (filter #(= :page-flow (:kind %))
                              (:changes (bm/compute-merge base base branch :branch->source))))
        update (first (filter #(= :page-flow (:kind %))
                              (:changes (bm/compute-merge base branch base :source->branch))))]
    (t/is (= :deleted (:status merge)))
    (t/is (= flow (:flow merge)))
    (t/is (= :deleted (:status update)))
    (t/is (= flow (:flow update)))))

(t/deftest modified-carries-no-shape
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"}})
        r      (bm/compute-merge base base branch :branch->source)]
    (t/is (not (contains? (first (:changes r)) :shape)))))

(t/deftest fast-forward-source-untouched
  ;; source == base; branch changed -> all branch changes apply cleanly
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"}})
        r      (bm/compute-merge base base branch :branch->source)]
    (t/is (= 0 (-> r :stats :conflicts)))
    (t/is (= 1 (-> r :stats :modified)))))

(t/deftest source-only-change-not-reported
  ;; branch == base; source changed -> branch contributes nothing
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        source (mkdata {:s1 {:id :s1 :name "A" :fill "green"}})
        r      (bm/compute-merge base source base :branch->source)]
    (t/is (= [] (:changes r)))
    (t/is (= 0 (-> r :stats :conflicts)))))

(t/deftest modify-modify-conflict
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        source (mkdata {:s1 {:id :s1 :name "A" :fill "green"}})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"}})
        r      (bm/compute-merge base source branch :branch->source)
        cf     (first (:conflicts r))]
    (t/is (= 1 (-> r :stats :conflicts)))
    (t/is (= :modify-modify (:reason cf)))
    (t/is (= "green" (get-in cf [:changed-attrs :fill :source])))
    (t/is (= "blue" (get-in cf [:changed-attrs :fill :branch])))))

(t/deftest delete-modify-conflict
  ;; deleted in branch, modified in source
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        source (mkdata {:s1 {:id :s1 :name "A" :fill "green"}})
        branch (mkdata {})
        r      (bm/compute-merge base source branch :branch->source)
        cf     (first (:conflicts r))]
    (t/is (= 1 (-> r :stats :conflicts)))
    (t/is (= :delete-modify (:reason cf)))))

(t/deftest color-added-in-branch
  (let [base   (mkdata {} :colors {})
        branch (mkdata {} :colors {:c1 {:id :c1 :name "Primary"}})
        r      (bm/compute-merge base base branch :branch->source)
        c      (first (filter #(= :color (:kind %)) (:changes r)))]
    (t/is (= :added (:status c)))
    (t/is (= "Primary" (:label c)))))

;; --- component :modified-at noise (bookkeeping timestamp)

(defn- comp-data
  [components]
  {:pages-index  {:p1 {:id :p1 :name "Page 1" :objects {}}}
   :colors {} :typographies {} :media {}
   :components components})

(t/deftest component-modified-at-only-change-is-ignored
  ;; editing a component bumps its `:modified-at`; if that timestamp is the
  ;; ONLY difference it must not surface as a change or conflict, and must not
  ;; emit a spurious :mod-component.
  (let [cid    (uuid/random)
        base   (comp-data {cid {:id cid :name "Button" :path "" :modified-at "t0"}})
        branch (comp-data {cid {:id cid :name "Button" :path "" :modified-at "t1"}})
        r      (bm/compute-merge base base branch :branch->source)
        {:keys [changes unsupported]} (bm/compute-changes base base branch)]
    (t/is (= [] (:changes r)))
    (t/is (= [] (:conflicts r)))
    (t/is (= 0 (-> r :stats :modified)))
    (t/is (empty? (filter #(= :mod-component (:type %)) changes)))
    (t/is (empty? unsupported))))

(t/deftest component-modified-at-no-spurious-conflict
  ;; both sides edited the component (different timestamps) but nothing else;
  ;; the differing :modified-at must NOT create a modify-modify conflict.
  (let [cid    (uuid/random)
        base   (comp-data {cid {:id cid :name "Button" :path "" :modified-at "t0"}})
        source (comp-data {cid {:id cid :name "Button" :path "" :modified-at "t1"}})
        branch (comp-data {cid {:id cid :name "Button" :path "" :modified-at "t2"}})
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (= [] (:conflicts r)))
    (t/is (= 0 (-> r :stats :conflicts)))))

(t/deftest component-real-change-excludes-modified-at
  ;; a genuine metadata change (rename) is reported, but the timestamp churn
  ;; is stripped from the property changes shown to the user.
  (let [cid    (uuid/random)
        base   (comp-data {cid {:id cid :name "Button" :path "" :modified-at "t0"}})
        branch (comp-data {cid {:id cid :name "Primary Button" :path "" :modified-at "t1"}})
        r      (bm/compute-merge base base branch :branch->source)
        c      (first (filter #(= :component (:kind %)) (:changes r)))]
    (t/is (= :modified (:status c)))
    (t/is (= {:source "Button" :branch "Primary Button"} (get-in c [:changed-attrs :name])))
    (t/is (not (contains? (:changed-attrs c) :modified-at)))))

;; --- compute-changes (merge -> change maps)

(t/deftest compute-changes-colors
  (let [base   (mkdata {} :colors {:c1 {:id :c1 :name "A"}})
        branch (mkdata {} :colors {:c1 {:id :c1 :name "A2"}
                                   :c2 {:id :c2 :name "B"}})
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        by-type (group-by :type changes)]
    (t/is (empty? unsupported))
    (t/is (= :c2 (-> by-type :add-color first :color :id)))
    (t/is (= "A2" (-> by-type :mod-color first :color :name)))))

(t/deftest remap-refs-remaps-local-only
  ;; only ids present in the map are re-pointed; external-library refs and
  ;; shapes with no refs are left untouched. Covers component, library
  ;; color/typography and media references plus the :media/:colors indexes.
  (let [branch-id (uuid/next)
        source-id (uuid/next)
        ext-lib   (uuid/next)
        media-old (uuid/next)
        media-new (uuid/next)
        data (-> (mkdata {:s1 {:id :s1 :component-file branch-id}
                          :s2 {:id :s2 :component-file ext-lib}
                          :s3 {:id :s3}
                          :s4 {:id :s4 :fill-color-ref-file branch-id
                               :content {:type "root"
                                         :children [{:type "paragraph-set"
                                                     :children [{:type "paragraph"
                                                                 :typography-ref-file branch-id
                                                                 :children [{:text "x"
                                                                             :typography-ref-file branch-id}]}]}]}}
                          :s5 {:id :s5 :type :image :metadata {:id media-old}
                               :fill-image {:id media-old}}})
                 (assoc :media {media-old {:id media-old :name "img"}})
                 (assoc :colors {:c1 {:id :c1 :image {:id media-old}}}))
        data' (bm/remap-refs data {branch-id source-id
                                   media-old media-new})
        objs  (get-in data' [:pages-index :p1 :objects])]
    (t/is (= source-id (get-in objs [:s1 :component-file])))
    (t/is (= ext-lib (get-in objs [:s2 :component-file])))
    (t/is (not (contains? (get objs :s3) :component-file)))
    (t/is (= source-id (get-in objs [:s4 :fill-color-ref-file])))
    (t/is (= source-id (get-in objs [:s4 :content :children 0 :children 0 :typography-ref-file])))
    (t/is (= source-id (get-in objs [:s4 :content :children 0 :children 0 :children 0 :typography-ref-file])))
    (t/is (= media-new (get-in objs [:s5 :metadata :id])))
    (t/is (= media-new (get-in objs [:s5 :fill-image :id])))
    (t/is (= {media-new {:id media-new :name "img"}} (:media data')))
    (t/is (= media-new (get-in data' [:colors :c1 :image :id])))))

(t/deftest remap-refs-remaps-document-id-and-tokens-source
  (let [branch-id (uuid/next)
        source-id (uuid/next)
        ext-lib   (uuid/next)
        media-old (uuid/next)]
    (t/testing "the file id map moves the document and its self-named source"
      (let [data' (bm/remap-refs (assoc (mkdata {}) :id branch-id :tokens-source branch-id)
                                 {branch-id source-id})]
        (t/is (= source-id (:id data')))
        (t/is (= source-id (:tokens-source data')))
        (t/is (cfo/effective-tokens-source? data' source-id))))
    (t/testing "a library tokens source outside the map stays"
      (let [data' (bm/remap-refs (assoc (mkdata {}) :id branch-id :tokens-source ext-lib)
                                 {branch-id source-id})]
        (t/is (= source-id (:id data')))
        (t/is (= ext-lib (:tokens-source data')))))
    (t/testing "a media-only map leaves the document id alone"
      (let [data' (bm/remap-refs (assoc (mkdata {}) :id branch-id) {media-old (uuid/next)})]
        (t/is (= branch-id (:id data')))
        (t/is (not (contains? data' :tokens-source)))))
    (t/testing "remap-changes maps a set-tokens-source change"
      (t/is (= [{:type :set-tokens-source :file-id branch-id :library-id branch-id}]
               (bm/remap-changes [{:type :set-tokens-source :file-id source-id :library-id source-id}]
                                 {source-id branch-id})))
      (t/is (= [{:type :set-tokens-source :file-id branch-id :library-id nil}]
               (bm/remap-changes [{:type :set-tokens-source :file-id source-id :library-id nil}]
                                 {source-id branch-id}))))))

(t/deftest merge-component-keeps-head-and-remaps-file
  ;; a component created on a branch must merge into the source as a VALID
  ;; head: its main instance keeps component-id/main-instance and its
  ;; component-file is re-pointed from the branch id to the source's id (else the source
  ;; can't resolve the component and repair detaches it).
  (let [comp-id   :c1
        mi-id     :mi
        branch-id (uuid/next)
        source-id (uuid/next)
        base    (mkdata {uuid/zero {:id uuid/zero :type :frame :shapes []}})
        branch  (-> (mkdata {uuid/zero {:id uuid/zero :type :frame :shapes [mi-id]}
                             mi-id {:id mi-id :type :frame :name "Comp" :shapes []
                                    :parent-id uuid/zero :frame-id uuid/zero
                                    :component-root true :main-instance true
                                    :component-id comp-id :component-file branch-id}})
                    (assoc :components {comp-id {:id comp-id :name "Comp" :path ""
                                                 :main-instance-id mi-id :main-instance-page :p1}}))
        ;; emulate the RPC: canonicalize the branch's local file id to the source's
        branch'  (bm/remap-refs branch {branch-id source-id})
        {:keys [changes unsupported]} (bm/compute-changes base base branch')
        add-mi   (first (filter #(and (= :add-obj (:type %)) (= mi-id (:id %))) changes))
        add-comp (first (filter #(= :add-component (:type %)) changes))]
    (t/is (empty? unsupported))
    ;; registry row merged
    (t/is (= comp-id (:id add-comp)))
    (t/is (= mi-id (:main-instance-id add-comp)))
    ;; the merged main instance is still a head, re-pointed to the source's id
    (t/is (= source-id (get-in add-mi [:obj :component-file])))
    (t/is (= comp-id (get-in add-mi [:obj :component-id])))
    (t/is (true? (get-in add-mi [:obj :main-instance])))
    (t/is (true? (get-in add-mi [:obj :component-root])))))

(t/deftest compute-changes-shape-mod-del
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}
                        :s2 {:id :s2 :name "B"}})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"}})
        {:keys [changes]} (bm/compute-changes base base branch)
        by-type (group-by :type changes)]
    (t/is (= {:type :set :attr :fill :val "blue"}
             (-> by-type :mod-obj first :operations first)))
    (t/is (= :p1 (-> by-type :mod-obj first :page-id)))
    (t/is (= :s2 (-> by-type :del-obj first :id)))))

(t/deftest compute-changes-shape-add-topological
  (let [objs   {:root {:id :root :name "Root" :shapes []}}
        base   (mkdata objs)
        branch (mkdata {:root {:id :root :name "Root" :shapes [:f1]}
                        :f1   {:id :f1 :name "Frame" :parent-id :root :frame-id :root :shapes [:c1]}
                        :c1   {:id :c1 :name "Child" :parent-id :f1 :frame-id :f1}})
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        adds   (filterv #(= :add-obj (:type %)) changes)]
    (t/is (empty? unsupported))
    ;; parent added before child
    (t/is (= [:f1 :c1] (mapv :id adds)))
    (t/is (= :root (:parent-id (first adds))))
    (t/is (= 0 (:index (first adds))))
    ;; container shapes keep `:shapes` (reset to []), not dropped — frames
    ;; require the key and would otherwise fail schema validation on apply
    (t/is (= [] (get-in (first adds) [:obj :shapes])))
    (t/is (contains? (:obj (first adds)) :shapes))
    ;; leaf shapes that never had `:shapes` don't get the key added
    (t/is (not (contains? (:obj (second adds)) :shapes)))
    ;; children membership is not re-set via :shapes ops
    (t/is (empty? (filter #(and (= :mod-obj (:type %)) (= :root (:id %))) changes)))))

(t/deftest compute-changes-reparent-existing-shape
  ;; source: rect R loose at root. branch: R moved into a new group G.
  ;; the merge must MOVE R into G (mov-objects), not :set its parent-id —
  ;; otherwise R is left loose at root and duplicated by file repair.
  (let [base   (mkdata {uuid/zero {:id uuid/zero :type :frame :shapes [:r]}
                        :r {:id :r :name "Rect" :type :rect
                            :parent-id uuid/zero :frame-id uuid/zero}})
        branch (mkdata {uuid/zero {:id uuid/zero :type :frame :shapes [:g]}
                        :g {:id :g :name "Group" :type :group :shapes [:r]
                            :parent-id uuid/zero :frame-id uuid/zero}
                        :r {:id :r :name "Rect" :type :rect
                            :parent-id :g :frame-id uuid/zero}})
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        adds   (filterv #(= :add-obj (:type %)) changes)
        movs   (filterv #(= :mov-objects (:type %)) changes)
        r-mod  (first (filter #(and (= :mod-obj (:type %)) (= :r (:id %))) changes))]
    (t/is (empty? unsupported))
    ;; G is added empty
    (t/is (= [:g] (mapv :id adds)))
    (t/is (= [] (get-in (first adds) [:obj :shapes])))
    ;; R is MOVED into G at the right index (not re-added)
    (t/is (= 1 (count movs)))
    (t/is (= :g (:parent-id (first movs))))
    (t/is (= [:r] (:shapes (first movs))))
    (t/is (= 0 (:index (first movs))))
    ;; the reparent is NOT emitted as a plain :set op on R
    (let [set-attrs (set (map :attr (:operations r-mod)))]
      (t/is (not (contains? set-attrs :parent-id)))
      (t/is (not (contains? set-attrs :frame-id))))))


(t/deftest compute-changes-resolve-shape-conflict
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        source (mkdata {:s1 {:id :s1 :name "A" :fill "green"}})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"}})]
    ;; resolved to branch -> sets the branch value
    (let [{:keys [changes]} (bm/compute-changes base source branch {:s1 :branch})
          op (-> (group-by :type changes) :mod-obj first :operations first)]
      (t/is (= {:type :set :attr :fill :val "blue"} op)))
    ;; resolved to the source -> nothing emitted
    (let [{:keys [changes]} (bm/compute-changes base source branch {:s1 :source})]
      (t/is (empty? (filterv #(= :mod-obj (:type %)) changes))))
    ;; unresolved -> nothing emitted (caller refuses the merge)
    (let [{:keys [changes]} (bm/compute-changes base source branch {})]
      (t/is (empty? (filterv #(= :mod-obj (:type %)) changes))))))

(t/deftest compute-changes-resolve-color-conflict
  (let [base   (mkdata {} :colors {:c1 {:id :c1 :name "A"}})
        source (mkdata {} :colors {:c1 {:id :c1 :name "Source"}})
        branch (mkdata {} :colors {:c1 {:id :c1 :name "Branch"}})
        {:keys [changes]} (bm/compute-changes base source branch {:c1 :branch})]
    (t/is (= "Branch" (-> (group-by :type changes) :mod-color first :color :name)))))

;; --- per-property (per-attr) conflict resolution

(t/deftest conflict-resolved?-predicate
  (let [cf {:changed-attrs {:fill {:source "g" :branch "b"}
                            :rx   {:source 0 :branch 8}}}]
    ;; whole-entity keyword always resolves
    (t/is (true? (bm/conflict-resolved? cf :source)))
    (t/is (true? (bm/conflict-resolved? cf :branch)))
    ;; a full per-attr map resolves
    (t/is (true? (bm/conflict-resolved? cf {:fill :branch :rx :source})))
    ;; a partial map does not
    (t/is (false? (bm/conflict-resolved? cf {:fill :branch})))
    ;; nil / empty map do not
    (t/is (false? (bm/conflict-resolved? cf nil)))
    (t/is (false? (bm/conflict-resolved? cf {})))
    ;; a map for a conflict without changed-attrs does not resolve
    (t/is (false? (bm/conflict-resolved? {} {:fill :branch})))))

(t/deftest compute-changes-resolve-shape-per-attr
  ;; both fill and rx conflict; keep branch fill, keep the source's rx -> only
  ;; the fill set op is emitted (rx resolved to the source is a no-op against it)
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"   :rx 0}})
        source (mkdata {:s1 {:id :s1 :name "A" :fill "green" :rx 4}})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"  :rx 8}})
        {:keys [changes]} (bm/compute-changes base source branch {:s1 {:fill :branch :rx :source}})
        ops (-> (group-by :type changes) :mod-obj first :operations)]
    (t/is (= [{:type :set :attr :fill :val "blue"}] ops))))

(t/deftest compute-changes-resolve-shape-per-attr-both-branch
  ;; per-attr map selecting branch for every attr equals the whole `:branch`
  ;; resolution
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"   :rx 0}})
        source (mkdata {:s1 {:id :s1 :name "A" :fill "green" :rx 4}})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"  :rx 8}})
        per    (-> (bm/compute-changes base source branch {:s1 {:fill :branch :rx :branch}})
                   :changes (->> (group-by :type)) :mod-obj first :operations set)
        whole  (-> (bm/compute-changes base source branch {:s1 :branch})
                   :changes (->> (group-by :type)) :mod-obj first :operations set)]
    (t/is (= whole per))
    (t/is (= #{{:type :set :attr :fill :val "blue"}
               {:type :set :attr :rx :val 8}} per))))

(t/deftest compute-changes-resolve-color-per-attr
  ;; color conflict on two attrs; take branch name, keep the source's description ->
  ;; merged color carries branch name + the source's description
  (let [base   (mkdata {} :colors {:c1 {:id :c1 :name "A"    :opacity 1}})
        source (mkdata {} :colors {:c1 {:id :c1 :name "Srce" :opacity 1}})
        branch (mkdata {} :colors {:c1 {:id :c1 :name "Brnc" :opacity 0.5}})
        {:keys [changes]} (bm/compute-changes base source branch {:c1 {:name :branch :opacity :source}})
        color (-> (group-by :type changes) :mod-color first :color)]
    (t/is (= "Brnc" (:name color)))
    (t/is (= 1 (:opacity color)))))

;; --- tokens

(defn- token-lib
  [set-id token-id value]
  (-> (ctob/make-tokens-lib)
      (ctob/add-set (ctob/make-token-set {:id set-id :name "core"}))
      (ctob/add-token set-id (ctob/make-token {:id token-id
                                               :name "color.primary"
                                               :type :color
                                               :value value}))))

(defn- with-tokens
  [lib]
  (assoc (mkdata {}) :tokens-lib lib))

(defn- with-status
  "`with-tokens`, carrying the tokens status `f` builds from an empty one."
  [lib f]
  (assoc (with-tokens lib) :tokens-status (f (ctos/make-tokens-status))))

(t/deftest compute-changes-token-value-roundtrip
  (let [sid (uuid/next)
        tid (uuid/next)
        base-lib   (token-lib sid tid "#ff0000")
        branch-lib (ctob/update-token base-lib sid tid
                                      (fn [t] (ctob/make-token (assoc (into {} t) :value "#0000ff"))))
        base   (with-tokens base-lib)
        source (with-tokens base-lib)
        branch (with-tokens branch-lib)

        {:keys [changes unsupported]} (bm/compute-changes base source branch)
        set-token-change (first (filter #(= :set-token (:type %)) changes))]

    (t/is (empty? unsupported))
    (t/is (= sid (:set-id set-token-change)))
    (t/is (= tid (:token-id set-token-change)))
    (t/is (= "#0000ff" (-> set-token-change :attrs :value)))

    ;; round-trip: apply the change to the source's tokens-lib and read the value back
    (let [data' (cfc/process-changes {:tokens-lib base-lib} changes)
          tok   (ctob/get-token (:tokens-lib data') sid tid)]
      (t/is (= "#0000ff" (:value tok))))))

(t/deftest compute-changes-token-set-add
  (let [sid  (uuid/next)
        tid  (uuid/next)
        sid2 (uuid/next)
        tid2 (uuid/next)
        base-lib   (token-lib sid tid "#ff0000")
        branch-lib (-> base-lib
                       (ctob/add-set (ctob/make-token-set {:id sid2 :name "extra"}))
                       (ctob/add-token sid2 (ctob/make-token {:id tid2
                                                              :name "color.secondary"
                                                              :type :color
                                                              :value "#00ff00"})))
        {:keys [changes unsupported]} (bm/compute-changes (with-tokens base-lib)
                                                          (with-tokens base-lib)
                                                          (with-tokens branch-lib))
        by-type (group-by :type changes)]
    (t/is (empty? unsupported))
    (t/is (some #(= sid2 (:id %)) (:set-token-set by-type)))
    (t/is (some #(= tid2 (:token-id %)) (:set-token by-type)))
    ;; round-trip: the new set and its token exist in the source afterwards
    (let [data' (cfc/process-changes {:tokens-lib base-lib} changes)]
      (t/is (some? (ctob/get-set (:tokens-lib data') sid2)))
      (t/is (some? (ctob/get-token (:tokens-lib data') sid2 tid2))))))

(t/deftest compute-changes-token-set-delete
  (let [sid  (uuid/next)
        tid  (uuid/next)
        sid2 (uuid/next)
        tid2 (uuid/next)
        base-lib   (-> (token-lib sid tid "#ff0000")
                       (ctob/add-set (ctob/make-token-set {:id sid2 :name "extra"}))
                       (ctob/add-token sid2 (ctob/make-token {:id tid2 :name "color.x"
                                                              :type :color :value "#00ff00"})))
        branch-lib (ctob/delete-set base-lib sid2)
        {:keys [changes unsupported]} (bm/compute-changes (with-tokens base-lib)
                                                          (with-tokens base-lib)
                                                          (with-tokens branch-lib))
        del (filter #(and (= :set-token-set (:type %)) (nil? (:attrs %))) changes)]
    (t/is (empty? unsupported))
    (t/is (= sid2 (:id (first del))))
    (let [data' (cfc/process-changes {:tokens-lib base-lib} changes)]
      (t/is (nil? (ctob/get-set (:tokens-lib data') sid2))))))

(t/deftest compute-changes-token-theme-add
  (let [sid  (uuid/next)
        tid  (uuid/next)
        thid (uuid/next)
        base-lib   (token-lib sid tid "#ff0000")
        branch-lib (ctob/add-theme base-lib (ctob/make-token-theme {:id thid :name "Dark" :group ""}))
        {:keys [changes unsupported]} (bm/compute-changes (with-tokens base-lib)
                                                          (with-tokens base-lib)
                                                          (with-tokens branch-lib))
        thm (filter #(= :set-token-theme (:type %)) changes)]
    (t/is (empty? unsupported))
    (t/is (= thid (:id (first thm))))
    (let [data' (cfc/process-changes {:tokens-lib base-lib} changes)]
      (t/is (some? (ctob/get-theme (:tokens-lib data') thid))))))

;; --- pages

(t/deftest compute-changes-page-add
  (let [p1 {:id :p1 :name "Page 1" :objects {}}
        p2 {:id :p2 :name "Page 2" :objects {:s1 {:id :s1 :name "A"}}}
        base   (pages-data {:p1 p1} [:p1])
        branch (pages-data {:p1 p1 :p2 p2} [:p1 :p2])
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        add (first (filter #(= :add-page (:type %)) changes))]
    (t/is (empty? unsupported))
    (t/is (= :p2 (-> add :page :id)))
    (t/is (contains? (-> add :page :objects) :s1))))

(t/deftest compute-changes-page-delete
  (let [p1 {:id :p1 :name "Page 1" :objects {}}
        p2 {:id :p2 :name "Page 2" :objects {}}
        base   (pages-data {:p1 p1 :p2 p2} [:p1 :p2])
        branch (pages-data {:p1 p1} [:p1])
        {:keys [changes]} (bm/compute-changes base base branch)
        del (first (filter #(= :del-page (:type %)) changes))]
    (t/is (= :p2 (:id del)))))

(t/deftest compute-changes-page-rename
  (let [base   (pages-data {:p1 {:id :p1 :name "Page 1" :objects {}}} [:p1])
        branch (assoc-in base [:pages-index :p1 :name] "Renamed")
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        mod (first (filter #(= :mod-page (:type %)) changes))]
    (t/is (empty? unsupported))
    (t/is (= :p1 (:id mod)))
    (t/is (= "Renamed" (:name mod)))))

(t/deftest compute-changes-page-order
  (let [p1 (uuid/next) p2 (uuid/next) p3 (uuid/next)
        pi {p1 {:id p1 :name "P1" :objects {}}
            p2 {:id p2 :name "P2" :objects {}}
            p3 {:id p3 :name "P3" :objects {}}}
        base   (pages-data pi [p1 p2 p3])
        branch (pages-data pi [p3 p1 p2])
        {:keys [changes unsupported]} (bm/compute-changes base base branch)]
    (t/is (empty? unsupported))
    (t/is (seq (filter #(= :mov-page (:type %)) changes)))
    ;; round-trip: the source ends up in branch's page order
    (let [data' (cfc/process-changes base changes)]
      (t/is (= [p3 p1 p2] (:pages data'))))))

(t/deftest compute-changes-page-guide
  (let [pid   (uuid/next)
        gid   (uuid/next)
        guide {:id gid :axis :x :position 100}
        base   (pages-data {pid {:id pid :name "P" :objects {} :guides {}}} [pid])
        branch (assoc-in base [:pages-index pid :guides gid] guide)
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        ch (first (filter #(= :set-guide (:type %)) changes))]
    (t/is (empty? unsupported))
    (t/is (= gid (:id ch)))
    (t/is (= pid (:page-id ch)))
    ;; round-trip: the guide is present on the source afterwards
    (let [data' (cfc/process-changes base changes)]
      (t/is (contains? (get-in data' [:pages-index pid :guides]) gid)))))

(t/deftest compute-changes-page-attrs-unsupported
  ;; an unknown/unhandled residual page attr must be refused, never dropped
  (let [base   (pages-data {:p1 {:id :p1 :name "Page 1" :objects {}}} [:p1])
        branch (assoc-in base [:pages-index :p1 :some-future-attr] {:x 1})
        {:keys [unsupported]} (bm/compute-changes base base branch)]
    (t/is (contains? unsupported :page-attrs))))

(t/deftest compute-changes-page-default-grid
  (let [pid    (uuid/next)
        grid   {:size 16 :color {:color "#cccccc" :opacity 0.5}}
        base   (pages-data {pid {:id pid :name "P" :objects {} :default-grids {}}} [pid])
        branch (assoc-in base [:pages-index pid :default-grids :square] grid)
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        ch (first (filter #(= :set-default-grid (:type %)) changes))]
    (t/is (empty? unsupported))
    (t/is (= pid (:page-id ch)))
    (t/is (= :square (:grid-type ch)))
    (t/is (= grid (:params ch)))
    ;; round-trip: the grid is present on the source afterwards
    (let [data' (cfc/process-changes base changes)]
      (t/is (= grid (get-in data' [:pages-index pid :default-grids :square]))))))

(t/deftest compute-changes-page-default-grid-delete
  (let [pid    (uuid/next)
        grid   {:size 16 :color {:color "#cccccc" :opacity 0.5}}
        base   (pages-data {pid {:id pid :name "P" :objects {} :default-grids {:square grid}}} [pid])
        branch (assoc-in base [:pages-index pid :default-grids] {})
        {:keys [changes]} (bm/compute-changes base base branch)
        ch (first (filter #(= :set-default-grid (:type %)) changes))]
    (t/is (= :square (:grid-type ch)))
    (t/is (nil? (:params ch)))
    (let [data' (cfc/process-changes base changes)]
      (t/is (not (contains? (get-in data' [:pages-index pid :default-grids]) :square))))))

(t/deftest compute-changes-page-plugin-data
  (let [pid    (uuid/next)
        base   (pages-data {pid {:id pid :name "P" :objects {} :plugin-data {}}} [pid])
        branch (assoc-in base [:pages-index pid :plugin-data :my-plugin] {"foo" "bar"})
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        ch (first (filter #(= :set-plugin-data (:type %)) changes))]
    (t/is (empty? unsupported))
    (t/is (= :page (:object-type ch)))
    (t/is (= pid (:object-id ch)))
    (t/is (= :my-plugin (:namespace ch)))
    (t/is (= "foo" (:key ch)))
    (t/is (= "bar" (:value ch)))
    ;; round-trip
    (let [data' (cfc/process-changes base changes)]
      (t/is (= "bar" (get-in data' [:pages-index pid :plugin-data :my-plugin "foo"]))))))

;; --- file-level plugin data and options

(defn- file-level-data
  [& {:keys [plugin-data base-font-size]}]
  (let [pid (uuid/custom 0 1)]
    (cond-> (pages-data {pid {:id pid :name "P" :objects {}}} [pid])
      (some? plugin-data)    (assoc :plugin-data plugin-data)
      (some? base-font-size) (assoc-in [:options :base-font-size] base-font-size))))

(t/deftest compute-merge-file-plugin-data
  (let [base   (file-level-data)
        branch (file-level-data :plugin-data {:my-plugin {"foo" "bar"}})
        r      (bm/compute-merge base base branch :branch->source)
        c      (first (:changes r))]
    (t/is (= {:added 1 :modified 0 :deleted 0 :conflicts 0} (:stats r)))
    (t/is (= :file-plugin (:kind c)))
    (t/is (= [:my-plugin "foo"] (:id c)))))

(t/deftest compute-merge-file-base-font-size
  (let [base   (file-level-data :base-font-size "16px")
        branch (file-level-data :base-font-size "20px")
        r      (bm/compute-merge base base branch :branch->source)
        c      (first (:changes r))]
    (t/is (= {:added 0 :modified 1 :deleted 0 :conflicts 0} (:stats r)))
    (t/is (= :file-option (:kind c)))
    (t/is (= :base-font-size (:id c)))))

(t/deftest compute-merge-file-base-font-size-absent-is-the-default
  (let [base   (file-level-data)
        branch (file-level-data :base-font-size "16px")]
    (t/is (empty? (:changes (bm/compute-merge base base branch :branch->source))))))

(t/deftest compute-merge-file-level-conflicts
  (let [base   (file-level-data :plugin-data {:my-plugin {"foo" "a"}} :base-font-size "16px")
        source (file-level-data :plugin-data {:my-plugin {"foo" "b"}} :base-font-size "18px")
        branch (file-level-data :plugin-data {:my-plugin {"foo" "c"}} :base-font-size "20px")
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (= 2 (-> r :stats :conflicts)))
    (t/is (= #{:file-plugin :file-option} (set (map :kind (:conflicts r)))))
    (t/is (every? #(= :modify-modify (:reason %)) (:conflicts r)))
    (t/is (= #{["b" "c"] ["18px" "20px"]}
             (set (map (juxt :source :branch) (:conflicts r)))))))

(t/deftest compute-changes-file-plugin-data
  (let [base   (file-level-data :plugin-data {:my-plugin {"gone" "x"}})
        branch (file-level-data :plugin-data {:my-plugin {"foo" "bar"}})
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        sets   (filter #(= :set-plugin-data (:type %)) changes)]
    (t/is (empty? unsupported))
    (t/is (= #{{:type :set-plugin-data :object-type :file
                :namespace :my-plugin :key "foo" :value "bar"}
               {:type :set-plugin-data :object-type :file
                :namespace :my-plugin :key "gone" :value nil}}
             (set sets)))
    (let [data' (cfc/process-changes base changes)]
      (t/is (= {"foo" "bar"} (get-in data' [:plugin-data :my-plugin]))))))

(t/deftest compute-changes-file-base-font-size
  (let [base   (file-level-data :base-font-size "16px")
        branch (file-level-data :base-font-size "20px")
        {:keys [changes unsupported]} (bm/compute-changes base base branch)]
    (t/is (empty? unsupported))
    (t/is (= [{:type :set-base-font-size :base-font-size "20px"}] changes))
    (let [data' (cfc/process-changes base changes)]
      (t/is (= "20px" (get-in data' [:options :base-font-size]))))))

(t/deftest compute-changes-file-level-conflict-resolutions
  (let [base   (file-level-data :plugin-data {:my-plugin {"foo" "a"}} :base-font-size "16px")
        source (file-level-data :plugin-data {:my-plugin {"foo" "b"}} :base-font-size "18px")
        branch (file-level-data :plugin-data {:my-plugin {"foo" "c"}} :base-font-size "20px")
        apply* (fn [resolutions]
                 (cfc/process-changes source (:changes (bm/compute-changes base source branch resolutions))))]
    (t/testing "unresolved: the source keeps its values"
      (let [data' (apply* {})]
        (t/is (= "b" (get-in data' [:plugin-data :my-plugin "foo"])))
        (t/is (= "18px" (get-in data' [:options :base-font-size])))))
    (t/testing "resolved to the branch: the branch values land"
      (let [data' (apply* {[:my-plugin "foo"] :branch :base-font-size :branch})]
        (t/is (= "c" (get-in data' [:plugin-data :my-plugin "foo"])))
        (t/is (= "20px" (get-in data' [:options :base-font-size])))))))

(t/deftest compute-changes-file-level-update-from-source
  (let [base   (file-level-data)
        source (file-level-data :plugin-data {:my-plugin {"foo" "bar"}} :base-font-size "20px")
        r      (bm/compute-merge base source base :source->branch)
        data'  (cfc/process-changes base (:changes (bm/compute-changes base base source {} r)))]
    (t/is (= 2 (count (:changes r))))
    (t/is (= "bar" (get-in data' [:plugin-data :my-plugin "foo"])))
    (t/is (= "20px" (get-in data' [:options :base-font-size])))))

;; --- tokens source

(def ^:private source-file-id (uuid/custom 0 100))
(def ^:private lib-a (uuid/custom 0 101))
(def ^:private lib-b (uuid/custom 0 102))

(defn- source-data
  "File-level data of the source file whose tokens source is `source` (nil =
  the file itself)."
  [source]
  (cond-> (assoc (file-level-data) :id source-file-id)
    (some? source) (assoc :tokens-source source)))

(t/deftest compute-merge-tokens-source-one-side
  (let [base   (source-data nil)
        branch (source-data lib-a)
        r      (bm/compute-merge base base branch :branch->source)
        c      (first (:changes r))]
    (t/is (= {:added 0 :modified 1 :deleted 0 :conflicts 0} (:stats r)))
    (t/is (= :tokens-source (:kind c)))
    (t/is (= :tokens-source (:id c)))
    (t/is (= "tokens-source//tokens-source" (:key c)))))

(t/deftest compute-changes-tokens-source-one-side
  (t/testing "the branch points the file at a library"
    (let [base   (source-data nil)
          branch (source-data lib-a)
          {:keys [changes unsupported]} (bm/compute-changes base base branch)]
      (t/is (empty? unsupported))
      (t/is (= [{:type :set-tokens-source :file-id source-file-id :library-id lib-a}] changes))
      (t/is (= lib-a (:tokens-source (cfc/process-changes base changes))))))
  (t/testing "the branch points the file back at itself"
    (let [base   (source-data lib-a)
          branch (source-data nil)
          {:keys [changes]} (bm/compute-changes base base branch)]
      (t/is (= [{:type :set-tokens-source :file-id source-file-id :library-id nil}] changes))
      (t/is (not (contains? (cfc/process-changes base changes) :tokens-source)))))
  (t/testing "the source file's change stays when the branch leaves the tokens source alone"
    (let [base   (source-data nil)
          source (source-data lib-a)]
      (t/is (empty? (:changes (bm/compute-merge base source base :branch->source))))
      (t/is (empty? (:changes (bm/compute-changes base source base)))))))

(t/deftest compute-merge-tokens-source-self-id-reads-as-self
  ;; a source naming the file itself is the same as no source
  (let [base   (source-data nil)
        branch (source-data source-file-id)]
    (t/is (empty? (:changes (bm/compute-merge base base branch :branch->source))))
    (t/is (empty? (:changes (bm/compute-changes base base branch))))))

(t/deftest tokens-source-merges-after-branch-remap
  ;; a branch that named its own file id merges into the source as "self"
  (let [branch-id (uuid/custom 0 103)
        base      (source-data lib-a)
        branch    (-> (source-data nil)
                      (assoc :id branch-id :tokens-source branch-id)
                      (bm/remap-refs {branch-id source-file-id}))
        {:keys [changes]} (bm/compute-changes base base branch)]
    (t/is (= [{:type :set-tokens-source :file-id source-file-id :library-id nil}] changes))
    (t/is (not (contains? (cfc/process-changes base changes) :tokens-source)))))

(t/deftest compute-merge-tokens-source-conflict
  (let [base   (source-data nil)
        source (source-data lib-a)
        branch (source-data lib-b)
        r      (bm/compute-merge base source branch :branch->source)
        c      (first (:conflicts r))
        apply* (fn [resolutions]
                 (:tokens-source
                  (cfc/process-changes source (:changes (bm/compute-changes base source branch resolutions)))))]
    (t/is (= 1 (-> r :stats :conflicts)))
    (t/is (= {:kind :tokens-source :id :tokens-source :reason :modify-modify
              :base nil :source lib-a :branch lib-b}
             (select-keys c [:kind :id :reason :base :source :branch])))
    (t/is (bm/conflict-resolved? c :branch))
    (t/testing "unresolved: the source file keeps its tokens source"
      (t/is (= lib-a (apply* {}))))
    (t/testing "resolved to the branch: the branch's source lands"
      (t/is (= lib-b (apply* {:tokens-source :branch}))))))

(t/deftest compute-changes-tokens-source-update-from-source
  (let [base   (source-data nil)
        source (source-data lib-a)
        r      (bm/compute-merge base source base :source->branch)
        {:keys [changes unsupported]} (bm/compute-changes base base source {} r)]
    (t/is (= [:tokens-source] (map :kind (:changes r))))
    (t/is (empty? unsupported))
    (t/is (= lib-a (:tokens-source (cfc/process-changes base changes))))))

;; --- components

(t/deftest compute-changes-component-add
  (let [pid (uuid/next)
        mi  (uuid/next)
        cid (uuid/next)
        base   (pages-data {pid {:id pid :name "Page 1" :objects {}}} [pid])
        cmp    {:id cid :name "Button" :path "" :main-instance-id mi :main-instance-page pid}
        branch (assoc base :components {cid cmp})
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        add (first (filter #(= :add-component (:type %)) changes))]
    (t/is (empty? unsupported))
    (t/is (= cid (:id add)))
    (t/is (= "Button" (:name add)))
    ;; round-trip: the component row exists in the source afterwards
    (let [data' (cfc/process-changes {:components {}} changes)]
      (t/is (contains? (:components data') cid)))))

(t/deftest compute-changes-component-delete
  (let [cmp    {:id :c1 :name "Button" :path "" :main-instance-id :mi :main-instance-page :p1}
        base   (pages-data {:p1 {:id :p1 :name "Page 1" :objects {}}} [:p1] :components {:c1 cmp})
        branch (assoc base :components {})
        {:keys [changes]} (bm/compute-changes base base branch)
        del (first (filter #(= :del-component (:type %)) changes))]
    (t/is (= :c1 (:id del)))))

(t/deftest compute-changes-component-soft-delete
  (let [cmp    {:id :c1 :name "Button" :path "" :main-instance-id :mi :main-instance-page :p1}
        base   (pages-data {:p1 {:id :p1 :name "Page 1" :objects {}}} [:p1] :components {:c1 cmp})
        ;; soft-delete keeps the row but marks it deleted
        branch (assoc-in base [:components :c1 :deleted] true)
        {:keys [changes]} (bm/compute-changes base base branch)
        del (first (filter #(= :del-component (:type %)) changes))]
    ;; surfaced as a real delete, not a no-op mod
    (t/is (= :c1 (:id del)))
    (t/is (empty? (filter #(= :mod-component (:type %)) changes)))))

(t/deftest compute-changes-carries-a-deleted-component-the-target-lacks
  ;; the branch holds a component deleted, with the shapes a restore
  ;; needs, and the target does not hold it at all (an update's squash
  ;; after the source purged a component a branch copy refers to): the
  ;; changes rebuild the row deleted and with its shapes, not as a live
  ;; component whose main instance is on no page
  (let [page-id (uuid/random)
        cid     (uuid/random)
        mi-id   (uuid/random)
        main    (cts/setup-shape {:id mi-id :name "Button" :type :frame
                                  :x 0 :y 0 :width 100 :height 100
                                  :parent-id uuid/zero :frame-id uuid/zero
                                  :component-root true :main-instance true
                                  :component-id cid})
        cmp     {:id cid :name "Button" :path ""
                 :main-instance-id mi-id :main-instance-page page-id
                 :deleted true :objects {mi-id main}}
        base    (pages-data {page-id {:id page-id :name "Page 1" :objects {}}} [page-id])
        branch  (assoc base :components {cid cmp})
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        out     (cfc/process-changes base changes)]
    (t/is (empty? unsupported))
    (t/is (= cmp (dissoc (get-in out [:components cid]) :modified-at)))))

(t/deftest compute-changes-restores-a-component-the-target-holds-deleted
  ;; the target holds a component deleted and the branch restored it,
  ;; main instance back on its page: the changes undelete the row and
  ;; drop the shapes it kept for the restore
  (let [page-id  (uuid/random)
        cid      (uuid/random)
        mi-id    (uuid/random)
        main     (cts/setup-shape {:id mi-id :name "Button" :type :frame
                                   :x 0 :y 0 :width 100 :height 100
                                   :parent-id uuid/zero :frame-id uuid/zero
                                   :component-root true :main-instance true
                                   :component-id cid})
        live     {:id cid :name "Button" :path ""
                  :main-instance-id mi-id :main-instance-page page-id}
        target   (pages-data {page-id (ctp/make-empty-page {:id page-id :name "Page 1"})} [page-id]
                             :components {cid (assoc live :deleted true :objects {mi-id main})})
        restored (-> target
                     (assoc-in [:components cid] live)
                     (update-in [:pages-index page-id] #(ctst/add-shape mi-id main % uuid/zero uuid/zero nil false)))
        {:keys [changes unsupported]} (bm/compute-changes target target restored)
        out      (cfc/process-changes target changes)]
    (t/is (empty? unsupported))
    (t/is (= live (dissoc (get-in out [:components cid]) :modified-at)))
    (t/is (some? (get-in out [:pages-index page-id :objects mi-id])))))

(t/deftest compute-changes-component-variant-add
  (let [cmp    {:id :c1 :name "Button" :path "" :main-instance-id :mi :main-instance-page :p1
                :variant-id :v1 :variant-properties [{:name "size" :value "lg"}]}
        base   (pages-data {:p1 {:id :p1 :name "Page 1" :objects {}}} [:p1])
        branch (assoc base :components {:c1 cmp})
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        add (first (filter #(= :add-component (:type %)) changes))]
    (t/is (empty? unsupported))
    ;; variant metadata is carried into the add-component change
    (t/is (= :v1 (:variant-id add)))
    (t/is (= [{:name "size" :value "lg"}] (:variant-properties add)))))

(t/deftest compute-changes-token-set-rename
  (let [sid  (uuid/next)
        tid  (uuid/next)
        base-lib   (token-lib sid tid "#ff0000")
        ;; rename the set but keep its token
        branch-lib (ctob/update-set base-lib sid
                                    (fn [s] (ctob/make-token-set {:id (ctob/get-id s)
                                                                  :name "renamed"
                                                                  :tokens (ctob/get-tokens base-lib sid)})))
        {:keys [changes unsupported]} (bm/compute-changes (with-tokens base-lib)
                                                          (with-tokens base-lib)
                                                          (with-tokens branch-lib))
        ch (first (filter #(= :set-token-set (:type %)) changes))]
    (t/is (empty? unsupported))
    (t/is (= "renamed" (-> ch :attrs :name)))
    ;; round-trip: set renamed AND its token preserved
    (let [data' (cfc/process-changes {:tokens-lib base-lib} changes)]
      (t/is (= "renamed" (ctob/get-name (ctob/get-set (:tokens-lib data') sid))))
      (t/is (some? (ctob/get-token (:tokens-lib data') sid tid))))))

(t/deftest compute-changes-token-set-order
  (let [a (uuid/next) b (uuid/next) c (uuid/next)
        base-lib   (-> (ctob/make-tokens-lib)
                       (ctob/add-set (ctob/make-token-set {:id a :name "a"}))
                       (ctob/add-set (ctob/make-token-set {:id b :name "b"}))
                       (ctob/add-set (ctob/make-token-set {:id c :name "c"})))
        ;; branch reorders to c, a, b
        branch-lib (ctob/move-set base-lib ["c"] ["c"] ["a"] false)
        {:keys [changes unsupported]} (bm/compute-changes (with-tokens base-lib)
                                                          (with-tokens base-lib)
                                                          (with-tokens branch-lib))]
    (t/is (empty? unsupported))
    (t/is (seq (filter #(= :move-token-set (:type %)) changes)))
    ;; round-trip: the source ends up in branch's set order
    (let [data' (cfc/process-changes {:tokens-lib base-lib} changes)
          order (mapv ctob/get-name (ctob/get-sets (:tokens-lib data')))]
      (t/is (= ["c" "a" "b"] order)))))

(t/deftest compute-changes-token-active-sets
  (let [sid    (uuid/next)
        tid    (uuid/next)
        lib    (token-lib sid tid "#ff0000")
        base   (with-status lib identity)
        ;; branch activates the "core" set directly
        branch (with-status lib #(cfo/activate-set % lib sid))
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        ch (first (filter #(= :set-tokens-status (:type %)) changes))]
    (t/is (empty? unsupported))
    (t/is (= #{sid} (:set-ids ch)))
    ;; round-trip: the source's active sets match the branch
    (let [data' (cfc/process-changes base changes)]
      (t/is (= #{sid} (ctos/get-active-set-ids (:tokens-status data')))))))

(t/deftest compute-changes-token-active-themes
  (let [sid    (uuid/next)
        tid    (uuid/next)
        thid   (uuid/next)
        lib    (-> (token-lib sid tid "#ff0000")
                   (ctob/add-theme (ctob/make-token-theme {:id thid :name "Dark" :group "" :sets #{"core"}})))
        base   (with-status lib identity)
        branch (with-status lib #(cfo/activate-theme % lib thid))
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        ch (first (filter #(= :set-tokens-status (:type %)) changes))]
    (t/is (empty? unsupported))
    (t/is (= #{thid} (:theme-ids ch)))
    (t/is (= #{sid} (:set-ids ch)) "activating a theme activates its sets")
    ;; round-trip: the source's tokens status matches the branch
    (let [status (:tokens-status (cfc/process-changes base changes))]
      (t/is (= #{thid} (ctos/get-active-theme-ids status)))
      (t/is (= #{sid} (ctos/get-active-set-ids status))))))

(t/deftest token-activation-conflict-settles-by-resolution
  ;; Both sides activate a different theme of one group, so both halves of
  ;; the status diverge. The source's status stands until a resolution takes the
  ;; branch's.
  (let [sid-a  (uuid/next)
        sid-b  (uuid/next)
        th-a   (uuid/next)
        th-b   (uuid/next)
        lib    (-> (ctob/make-tokens-lib)
                   (ctob/add-set (ctob/make-token-set {:id sid-a :name "a"}))
                   (ctob/add-set (ctob/make-token-set {:id sid-b :name "b"}))
                   (ctob/add-theme (ctob/make-token-theme {:id th-a :name "A" :group "" :sets #{"a"}}))
                   (ctob/add-theme (ctob/make-token-theme {:id th-b :name "B" :group "" :sets #{"b"}})))
        base   (with-status lib identity)
        source (with-status lib #(cfo/activate-theme % lib th-a))
        branch (with-status lib #(cfo/activate-theme % lib th-b))
        status-changes (fn [resolutions]
                         (filterv #(= :set-tokens-status (:type %))
                                  (:changes (bm/compute-changes base source branch resolutions))))]
    (t/is (= #{:token-active-themes :token-active-sets}
             (set (map :kind (:conflicts (bm/compute-merge base source branch :branch->source))))))
    (t/is (= [] (status-changes {})) "an unresolved conflict keeps the source's status")
    (t/is (= [{:type :set-tokens-status :theme-ids #{th-b} :set-ids #{sid-b}}]
             (status-changes {:active-themes :branch :active-sets :branch})))))

;;; --- Regression tests: classification on stripped shapes ---

(t/deftest no-false-conflict-when-both-add-children-to-same-frame
  ;; both sides adding a child to the same frame only diverge on the
  ;; frame's :shapes (derived) — that must NOT be a conflict on the frame.
  (let [base   (mkdata {:f1 {:id :f1 :name "Frame" :type :frame :shapes [:a]}
                        :a  {:id :a :name "A"}})
        source (mkdata {:f1 {:id :f1 :name "Frame" :type :frame :shapes [:a :m]}
                        :a  {:id :a :name "A"}
                        :m  {:id :m :name "M" :parent-id :f1 :frame-id :f1}})
        branch (mkdata {:f1 {:id :f1 :name "Frame" :type :frame :shapes [:a :b]}
                        :a  {:id :a :name "A"}
                        :b  {:id :b :name "B" :parent-id :f1 :frame-id :f1}})
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (= [] (:conflicts r)))
    (t/is (= #{:b} (set (map :id (:changes r)))))))

(t/deftest no-delete-conflict-on-touched-only-source-change
  ;; branch deletes a shape; the source only flipped its :touched (library sync,
  ;; not a user change) — that must stay a CLEAN delete, not a conflict.
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :touched nil}})
        source (mkdata {:s1 {:id :s1 :name "A" :touched #{:fill-group}}})
        branch (mkdata {})
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (= [] (:conflicts r)))
    (t/is (= [:deleted] (mapv :status (:changes r))))))

(t/deftest compute-changes-restores-shape-on-modify-delete-branch
  ;; the source deleted a frame the branch modified; resolving :branch must
  ;; re-add the frame AND its surviving child (the source's delete was recursive).
  (let [base   (mkdata {:f1 {:id :f1 :name "Frame" :type :frame :shapes [:c1]
                             :parent-id uuid/zero :frame-id uuid/zero}
                        :c1 {:id :c1 :name "Child" :parent-id :f1 :frame-id :f1}})
        source (mkdata {})
        branch (mkdata {:f1 {:id :f1 :name "Frame RENAMED" :type :frame :shapes [:c1]
                             :parent-id uuid/zero :frame-id uuid/zero}
                        :c1 {:id :c1 :name "Child" :parent-id :f1 :frame-id :f1}})
        {:keys [conflicts]} (bm/compute-merge base source branch :branch->source)
        {:keys [changes]}   (bm/compute-changes base source branch {:f1 :branch})
        adds (into {} (comp (filter #(= :add-obj (:type %)))
                            (map (juxt :id identity)))
                   changes)]
    (t/is (= [:modify-delete] (mapv :reason conflicts)))
    ;; both the frame and its child come back, parent before child
    (t/is (contains? adds :f1))
    (t/is (contains? adds :c1))
    (let [add-order (mapv :id (filter #(= :add-obj (:type %)) changes))
          idx       (fn [id] (first (keep-indexed (fn [i v] (when (= v id) i)) add-order)))]
      (t/is (< (idx :f1) (idx :c1))))
    (t/is (= "Frame RENAMED" (get-in adds [:f1 :obj :name])))))

(t/deftest compute-changes-modify-delete-resolved-source-drops-shape
  ;; same conflict resolved to :source -> nothing is re-added
  (let [base   (mkdata {:s1 {:id :s1 :name "A"}})
        source (mkdata {})
        branch (mkdata {:s1 {:id :s1 :name "A2"}})
        {:keys [changes]} (bm/compute-changes base source branch {:s1 :source})]
    (t/is (= [] (filterv #(= :add-obj (:type %)) changes)))))

;;; --- Regression tests: order resolution ids ---

(t/deftest page-order-conflict-id-and-resolution
  ;; both sides reordered pages differently: the conflict id must be
  ;; :page-order (not :order) and resolving it to :branch must apply
  (let [p1 (uuid/next) p2 (uuid/next) p3 (uuid/next)
        pi {p1 {:id p1 :name "P1" :objects {}}
            p2 {:id p2 :name "P2" :objects {}}
            p3 {:id p3 :name "P3" :objects {}}}
        base   (pages-data pi [p1 p2 p3])
        source (pages-data pi [p2 p1 p3])
        branch (pages-data pi [p3 p1 p2])
        {:keys [conflicts]} (bm/compute-merge base source branch :branch->source)
        conflict (first (filter #(= :page-order (:kind %)) conflicts))
        {:keys [changes]} (bm/compute-changes base source branch {:page-order :branch})]
    (t/is (= :page-order (:id conflict)))
    (t/is (seq (filter #(= :mov-page (:type %)) changes)))
    (let [data' (cfc/process-changes (pages-data pi [p2 p1 p3]) changes)]
      (t/is (= [p3 p1 p2] (:pages data'))))))

;;; --- Regression tests: page delete-vs-modify ---

(t/deftest page-deleted-in-branch-edited-in-source-conflicts
  (let [p1 (uuid/next) p2 (uuid/next) s1 (uuid/next)
        mk (fn [p2-page]
             {:pages-index (cond-> {p1 {:id p1 :name "P1" :objects {}}}
                             p2-page (assoc p2 p2-page))
              :pages (if p2-page [p1 p2] [p1])
              :colors {} :typographies {} :media {} :components {}})
        base   (mk {:id p2 :name "P2" :objects {}})
        source (mk {:id p2 :name "P2" :objects {s1 {:id s1 :name "New"}}})
        branch (mk nil)
        {:keys [conflicts]} (bm/compute-merge base source branch :branch->source)
        conflict (first (filter #(= :page (:kind %)) conflicts))]
    (t/is (some? conflict))
    (t/is (= :delete-modify (:reason conflict)))
    (t/is (= p2 (:id conflict)))
    ;; resolved to :branch -> the page is deleted
    (let [{:keys [changes]} (bm/compute-changes base source branch {p2 :branch})]
      (t/is (= [p2] (mapv :id (filter #(= :del-page (:type %)) changes)))))
    ;; resolved to :source -> the page is kept, nothing emitted for it
    (let [{:keys [changes]} (bm/compute-changes base source branch {p2 :source})]
      (t/is (= [] (filterv #(= :del-page (:type %)) changes))))))

(t/deftest page-deleted-in-source-edited-in-branch-restores
  (let [p1 (uuid/next) p2 (uuid/next) s1 (uuid/next)
        pi-with (fn [objects]
                  {p1 {:id p1 :name "P1" :objects {}}
                   p2 {:id p2 :name "P2" :objects objects}})
        base   (pages-data (pi-with {}) [p1 p2])
        source (pages-data {p1 {:id p1 :name "P1" :objects {}}} [p1])
        branch (pages-data (pi-with {s1 {:id s1 :name "New"}}) [p1 p2])
        {:keys [conflicts]} (bm/compute-merge base source branch :branch->source)
        conflict (first (filter #(= :page (:kind %)) conflicts))]
    (t/is (= :modify-delete (:reason conflict)))
    ;; resolved to :branch -> the full branch page is re-added
    (let [{:keys [changes]} (bm/compute-changes base source branch {p2 :branch})
          add (first (filter #(= :add-page (:type %)) changes))]
      (t/is (= p2 (get-in add [:page :id])))
      (t/is (contains? (get-in add [:page :objects]) s1)))))

(t/deftest page-clean-delete-still-clean
  ;; branch deletes a page the source did not touch -> clean delete, no conflict
  (let [p1 (uuid/next) p2 (uuid/next)
        pi {p1 {:id p1 :name "P1" :objects {}}
            p2 {:id p2 :name "P2" :objects {}}}
        base   (pages-data pi [p1 p2])
        branch (pages-data {p1 {:id p1 :name "P1" :objects {}}} [p1])
        {:keys [conflicts]} (bm/compute-merge base base branch :branch->source)
        {:keys [changes]}   (bm/compute-changes base base branch)]
    (t/is (= [] conflicts))
    (t/is (= [p2] (mapv :id (filter #(= :del-page (:type %)) changes))))))

;;; --- Regression tests: token-set delete-vs-modify ---

(t/deftest token-set-deleted-in-branch-edited-in-source-conflicts
  (let [sid (uuid/next) tid (uuid/next)
        base-lib   (token-lib sid tid "#ff0000")
        ;; the source edits a token inside the set the branch deletes
        source-lib (ctob/update-token base-lib sid tid
                                      (fn [t] (ctob/make-token (assoc (into {} t) :value "#00ff00"))))
        branch-lib (ctob/delete-set base-lib sid)
        base   (with-tokens base-lib)
        source (with-tokens source-lib)
        branch (with-tokens branch-lib)
        {:keys [conflicts]} (bm/compute-merge base source branch :branch->source)
        conflict (first (filter #(= :token-set (:kind %)) conflicts))]
    (t/is (some? conflict))
    (t/is (= :delete-modify (:reason conflict)))
    ;; no redundant token-level conflicts for the deleted set
    (t/is (= [] (filterv #(= :token (:kind %)) conflicts)))
    ;; resolved to :branch -> set deleted; to :source -> set (and token) kept
    (let [{:keys [changes]} (bm/compute-changes base source branch {sid :branch})]
      (t/is (some #(and (= :set-token-set (:type %)) (nil? (:attrs %))) changes)))
    (let [{:keys [changes]} (bm/compute-changes base source branch {sid :source})]
      (t/is (= [] (filterv #(= :set-token-set (:type %)) changes)))
      (t/is (= [] (filterv #(= :set-token (:type %)) changes))))))

(t/deftest token-set-deleted-in-source-edited-in-branch-restores
  (let [sid (uuid/next) tid (uuid/next)
        base-lib   (token-lib sid tid "#ff0000")
        source-lib (ctob/delete-set base-lib sid)
        branch-lib (ctob/update-token base-lib sid tid
                                      (fn [t] (ctob/make-token (assoc (into {} t) :value "#0000ff"))))
        base   (with-tokens base-lib)
        source (with-tokens source-lib)
        branch (with-tokens branch-lib)
        {:keys [conflicts]} (bm/compute-merge base source branch :branch->source)
        conflict (first (filter #(= :token-set (:kind %)) conflicts))]
    (t/is (= :modify-delete (:reason conflict)))
    ;; resolved to :branch -> the set is re-created WITH its tokens
    (let [{:keys [changes]} (bm/compute-changes base source branch {sid :branch})
          restore (first (filter #(and (= :set-token-set (:type %)) (some? (:attrs %))) changes))
          data'   (cfc/process-changes (with-tokens source-lib) changes)]
      (t/is (some? restore))
      (t/is (seq (get-in restore [:attrs :tokens])))
      (t/is (= "#0000ff" (:value (ctob/get-token (:tokens-lib data') sid tid)))))))

(t/deftest per-attr-geometry-resolution-carries-caches
  ;; a modify-modify conflict where :x is resolved to :branch must also
  ;; bring the branch's :selrect/:points so geometry stays consistent
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :x 0
                             :selrect {:x 0} :points [{:x 0}]}})
        source (mkdata {:s1 {:id :s1 :name "SOURCE" :x 0
                             :selrect {:x 0} :points [{:x 0}]}})
        branch (mkdata {:s1 {:id :s1 :name "A" :x 100
                             :selrect {:x 100} :points [{:x 100}]}})
        {:keys [changes]} (bm/compute-changes base source branch
                                              {:s1 {:x :branch :name :source}})
        ops (->> changes
                 (filter #(= :mod-obj (:type %)))
                 first :operations
                 (map (juxt :attr :val))
                 (into {}))]
    (t/is (= 100 (get ops :x)))
    (t/is (= {:x 100} (get ops :selrect)))
    (t/is (not (contains? ops :name)))))

(t/deftest shape-conflicts-carry-full-shapes
  ;; classification runs on STRIPPED shapes, but the conflict payload must
  ;; carry the FULL sides: the resolution UI renders real shape previews
  ;; that need :selrect/:points (frame-clip-def asserts (rect? selrect))
  (let [selrect {:x 0 :y 0 :width 10 :height 10 :x1 0 :y1 0 :x2 10 :y2 10}
        mk      (fn [name] {:id :s1 :name name :type :frame
                            :selrect selrect :points [{:x 0 :y 0}] :shapes []})
        base    (mkdata {:s1 (mk "A")})
        source  (mkdata {:s1 (mk "SOURCE")})
        branch  (mkdata {:s1 (mk "BRANCH")})
        {:keys [conflicts]} (bm/compute-merge base source branch :branch->source)
        c       (first conflicts)]
    (t/is (= :modify-modify (:reason c)))
    ;; changed-attrs stay noise-free (no derived attrs)
    (t/is (= #{:name} (set (keys (:changed-attrs c)))))
    ;; but every side carries the full shape, caches included
    (t/is (= selrect (get-in c [:base :selrect])))
    (t/is (= selrect (get-in c [:source :selrect])))
    (t/is (= selrect (get-in c [:branch :selrect])))
    (t/is (= "SOURCE" (get-in c [:source :name])))
    (t/is (= "BRANCH" (get-in c [:branch :name])))))

(t/deftest source->branch-conflict-sides-name-the-documents
  ;; A conflict descriptor names the DOCUMENTS in both directions: `:source`
  ;; is the source's value and `:branch` the branch's, the `:changed-attrs`
  ;; pairs included.
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        source (mkdata {:s1 {:id :s1 :name "A" :fill "green"}})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"}})
        r      (bm/compute-merge base source branch :source->branch)
        c      (first (:conflicts r))]
    (t/is (= 1 (-> r :stats :conflicts)))
    (t/is (= :modify-modify (:reason c)))
    (t/is (= "green" (get-in c [:source :fill])))
    (t/is (= "blue" (get-in c [:branch :fill])))
    (t/is (= {:source "green" :branch "blue"} (get-in c [:changed-attrs :fill])))))

(t/deftest delete-reasons-name-the-same-side-in-both-directions
  ;; `:delete-modify` names the branch's deletion against the source's
  ;; modification, `:modify-delete` the branch's modification against
  ;; the source's deletion — the same meaning in both directions.
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        source (mkdata {:s1 {:id :s1 :name "A" :fill "green"}})
        branch (mkdata {})
        r      (bm/compute-merge base source branch :source->branch)
        c      (first (:conflicts r))]
    (t/is (= 1 (-> r :stats :conflicts)))
    (t/is (= :delete-modify (:reason c)))
    (t/is (= "green" (get-in c [:source :fill])))
    (t/is (nil? (:branch c))))
  (let [base   (mkdata {:s1 {:id :s1 :name "A" :fill "red"}})
        source (mkdata {})
        branch (mkdata {:s1 {:id :s1 :name "A" :fill "blue"}})
        r      (bm/compute-merge base source branch :source->branch)
        c      (first (:conflicts r))]
    (t/is (= 1 (-> r :stats :conflicts)))
    (t/is (= :modify-delete (:reason c)))
    (t/is (nil? (:source c)))
    (t/is (= "blue" (get-in c [:branch :fill])))))

(t/deftest remap-changes-rewrites-a-del-media-id
  ;; the id map carries the two file ids and the media ids (`media-pairs`
  ;; plus the fresh ids of the copied rows). Of the change types
  ;; `compute-changes` emits with a top-level `:id`, only `:del-media`'s
  ;; names a media object, a reference through that map; its `:id` is the
  ;; whole payload and no shape relink can see it. The others name
  ;; entities the two files share by id (colour, typography, component,
  ;; shape, page), never a media row, so they must come out untouched —
  ;; re-pointing one through a media-pair map would corrupt it.
  (let [media-old (uuid/next)
        media-new (uuid/next)
        color-id  (uuid/next)
        typo-id   (uuid/next)
        comp-id   (uuid/next)
        shape-id  (uuid/next)
        page-id   (uuid/next)
        changes   [{:type :del-media :id media-old}
                   {:type :add-media :object {:id media-old :media-id media-old
                                              :name "img" :width 1 :height 1
                                              :mtype "image/png"}}
                   {:type :mod-media :object {:id media-old :name "renamed"}}
                   {:type :del-color :id color-id}
                   {:type :del-typography :id typo-id}
                   {:type :del-component :id comp-id}
                   {:type :del-obj :page-id page-id :id shape-id
                    :ignore-touched true}]
        out       (bm/remap-changes changes {media-old media-new})]
    (t/is (= media-new (:id (nth out 0))))
    (t/is (= media-new (get-in (nth out 1) [:object :id])))
    (t/is (= media-new (get-in (nth out 2) [:object :id])))
    (t/is (= color-id (:id (nth out 3))))
    (t/is (= typo-id (:id (nth out 4))))
    (t/is (= comp-id (:id (nth out 5))))
    (t/is (= shape-id (:id (nth out 6))))))

;;; --- Tree-shape policies (`bm/*policies*`) ---

(defn- add-tree-shape
  "Add a real shape (`cts/setup-shape`) under `parent` (nil = page root)
  at `index` (nil = on top)."
  [page id parent type name index]
  (let [parent   (or parent uuid/zero)
        pobj     (get-in page [:objects parent])
        frame-id (if (= :frame (:type pobj)) parent (:frame-id pobj))
        shape    (cts/setup-shape {:id id :type type :name name
                                   :x 0 :y 0 :width 10 :height 10})]
    (ctst/add-shape id shape page frame-id parent index true)))

(defn- tree-data
  "File data with one page built from `specs`, each `[id parent type
  name]`, parents first. The shapes are real, so `cfc/process-changes`
  validates the merged tree."
  [& specs]
  (let [pid  (uuid/custom 7 1)
        page (reduce (fn [page [id parent type name]]
                       (add-tree-shape page id parent type name nil))
                     (ctp/make-empty-page {:id pid :name "Page 1"})
                     specs)]
    {:pages [pid] :pages-index {pid page}
     :colors {} :typographies {} :components {} :media {}}))

(defn- tree-page-id [data] (first (:pages data)))
(defn- tree-objects [data] (get-in data [:pages-index (tree-page-id data) :objects]))
(defn- tree-children [data id] (get-in (tree-objects data) [id :shapes]))

(defn- tree-edit
  [data f & args]
  (apply update-in data [:pages-index (tree-page-id data) :objects] f args))

(defn- tree-add
  [data id parent type name & {:keys [index]}]
  (update-in data [:pages-index (tree-page-id data)] add-tree-shape id parent type name index))

(defn- tree-delete
  [data id]
  (update-in data [:pages-index (tree-page-id data)] ctst/delete-shape id true))

(defn- merged
  "Merge `branch` into `source` under `resolutions` and apply the changes
  to the source through the production change pipeline."
  [base source branch resolutions]
  (let [{:keys [changes unsupported]} (bm/compute-changes base source branch resolutions)]
    {:unsupported unsupported
     :changes     changes
     :data        (cfc/process-changes source changes)}))

(defn- policies
  [k v]
  (assoc bm/default-policies k v))

(t/deftest same-parent-reorder-merge-is-shown-and-applied
  ;; ws1: base and the source hold [A B] in F and the branch [B A]. Under the
  ;; default `:merge` the reorder is a modification of F and lands.
  (let [f (uuid/next) a (uuid/next) b (uuid/next) m (uuid/next)
        base   (tree-data [f nil :frame "F"] [a f :rect "A"] [b f :rect "B"])
        branch (tree-edit base assoc-in [f :shapes] [b a])
        r      (bm/compute-merge base base branch :branch->source)
        entry  (first (:changes r))
        {:keys [data unsupported]} (merged base base branch {})]
    (t/is (= 1 (-> r :stats :modified)))
    (t/is (= [f] (mapv :id (:changes r))))
    (t/is (= {:source [a b] :branch [b a]} (get-in entry [:changed-attrs :shapes])))
    (t/is (empty? unsupported))
    (t/is (= [b a] (tree-children data f)))

    (t/testing "the source adding a child to F is not a conflict and keeps its slot"
      (let [source (tree-add base m f :rect "M")
            r      (bm/compute-merge base source branch :branch->source)]
        (t/is (= [] (:conflicts r)))
        (t/is (= [b a m] (tree-children (:data (merged base source branch {})) f)))))

    (t/testing "update from the source reports and applies the source's reorder"
      (let [source (tree-edit base assoc-in [f :shapes] [b a])
            r      (bm/compute-merge base source base :source->branch)]
        (t/is (= {:source [b a] :branch [a b]}
                 (get-in (first (:changes r)) [:changed-attrs :shapes])))
        (t/is (= [b a] (tree-children (:data (merged base base source {})) f)))))))

(t/deftest same-parent-reorder-merge-both-sides-conflict
  ;; both sides reorder F differently: a conflict on F whose resolution
  ;; picks the order
  (let [f (uuid/next) a (uuid/next) b (uuid/next) c (uuid/next)
        base   (tree-data [f nil :frame "F"] [a f :rect "A"] [b f :rect "B"] [c f :rect "C"])
        source (tree-edit base assoc-in [f :shapes] [c a b])
        branch (tree-edit base assoc-in [f :shapes] [b a c])
        {:keys [conflicts]} (bm/compute-merge base source branch :branch->source)
        cf     (first conflicts)]
    (t/is (= [[f :modify-modify]] (mapv (juxt :id :reason) conflicts)))
    (t/is (= {:source [c a b] :branch [b a c]} (get-in cf [:changed-attrs :shapes])))
    (t/is (= [b a c] (tree-children (:data (merged base source branch {f :branch})) f)))
    (t/is (= [c a b] (tree-children (:data (merged base source branch {f :source})) f)))
    (t/is (= [b a c] (tree-children (:data (merged base source branch {f {:shapes :branch}})) f)))))

(t/deftest same-parent-reorder-refuse
  ;; `:refuse`: the reorder is an `:unsupported` entry naming F, so the
  ;; merge refuses
  (binding [bm/*policies* (policies :same-parent-reorder :refuse)]
    (let [f (uuid/next) a (uuid/next) b (uuid/next)
          base   (tree-data [f nil :frame "F"] [a f :rect "A"] [b f :rect "B"])
          branch (tree-edit base assoc-in [f :shapes] [b a])
          r      (bm/compute-merge base base branch :branch->source)]
      ;; every summary entry carries its `change-key` as well (the compare
      ;; panel selects by it); the refusal content is what this asserts
      (t/is (= [{:kind :shape-order :status :unsupported :id f :page-id (tree-page-id base)
                 :label "F" :policy :same-parent-reorder}]
               (mapv #(dissoc % :key) (:changes r))))
      (t/is (= #{:shape-order} (bm/unsupported-kinds (:changes r))))
      (t/is (= #{:shape-order} (:unsupported (bm/compute-changes base base branch {})))))))

(t/deftest same-parent-reorder-ignore
  ;; `:ignore`: the reorder is invisible and the merge loses it
  (binding [bm/*policies* (policies :same-parent-reorder :ignore)]
    (let [f (uuid/next) a (uuid/next) b (uuid/next)
          base   (tree-data [f nil :frame "F"] [a f :rect "A"] [b f :rect "B"])
          branch (tree-edit base assoc-in [f :shapes] [b a])
          r      (bm/compute-merge base base branch :branch->source)]
      (t/is (= {:added 0 :modified 0 :deleted 0 :conflicts 0} (:stats r)))
      (t/is (= [a b] (tree-children (:data (merged base base branch {})) f))))))

(t/deftest added-siblings-keep-the-branch-order
  ;; ws1: the source adds Z at index 0 of F, the branch adds siblings to F. The
  ;; merged F holds the branch's siblings in the branch's order.
  (let [f   (uuid/custom 9 100)
        z   (uuid/custom 9 200)
        ss  (mapv #(uuid/custom 9 %) (range 1 9))
        base   (tree-data [f nil :frame "F"])
        source (tree-add base z f :rect "Z" :index 0)
        branch (reduce (fn [d [i s]] (tree-add d s f :rect (str "S" i)))
                       base (map-indexed vector ss))
        out    (tree-children (:data (merged base source branch {})) f)]
    (t/is (= ss (filterv (set ss) out)))
    (t/is (= (inc (count ss)) (count out)))))

(t/deftest addition-under-deleted-parent-conflict
  ;; ws1: the source deletes frame P, the branch adds M inside P. Default
  ;; `:conflict`: a `:modify-delete` conflict on P; `:branch` restores P as
  ;; the branch has it, `:source` drops M.
  (let [p (uuid/next) c (uuid/next) m (uuid/next)
        base   (tree-data [p nil :frame "P"] [c p :rect "C"])
        source (tree-delete base p)
        branch (tree-add base m p :rect "M")
        r      (bm/compute-merge base source branch :branch->source)
        cf     (first (:conflicts r))]
    (t/is (= [[p :modify-delete]] (mapv (juxt :id :reason) (:conflicts r))))
    (t/is (= [{:id m :label "M"}] (:subtree-edits cf)))
    (t/is (= "P" (get-in cf [:branch :name])))
    (t/is (not-any? #(= m (:id %)) (:changes r)))
    (let [objs (tree-objects (:data (merged base source branch {p :branch})))]
      (t/is (= [p] (get-in objs [uuid/zero :shapes])))
      (t/is (= [c m] (get-in objs [p :shapes])))
      (t/is (= p (get-in objs [m :parent-id]))))
    (let [objs (tree-objects (:data (merged base source branch {p :source})))]
      (t/is (= #{uuid/zero} (set (keys objs)))))))

(t/deftest addition-under-deleted-parent-conflict-lifts-restores
  ;; ws1: the source deletes frame P, the branch renames its child C. The
  ;; conflict sits on P, and `:branch` restores P around C instead of
  ;; putting C on the page root.
  (let [p (uuid/next) c (uuid/next)
        base   (tree-data [p nil :frame "P"] [c p :rect "C"])
        source (tree-delete base p)
        branch (tree-edit base assoc-in [c :name] "C renamed")
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (= [[p :modify-delete]] (mapv (juxt :id :reason) (:conflicts r))))
    (t/is (= [{:id c :label "C renamed"}] (:subtree-edits (first (:conflicts r)))))
    (let [objs (tree-objects (:data (merged base source branch {p :branch})))]
      (t/is (= [p] (get-in objs [uuid/zero :shapes])))
      (t/is (= p (get-in objs [c :parent-id])))
      (t/is (= "C renamed" (get-in objs [c :name]))))))

(t/deftest addition-under-deleted-parent-refuse
  ;; `:refuse`: the addition is an `:unsupported` entry naming P, and so
  ;; is a restore that would lose its parent
  (binding [bm/*policies* (policies :addition-under-deleted-parent :refuse)]
    (let [p (uuid/next) c (uuid/next) m (uuid/next)
          base   (tree-data [p nil :frame "P"] [c p :rect "C"])
          source (tree-delete base p)
          branch (tree-add base m p :rect "M")
          r      (bm/compute-merge base source branch :branch->source)]
      ;; every summary entry carries its `change-key` as well (the compare
      ;; panel selects by it); the refusal content is what this asserts
      (t/is (= [{:kind :shape-orphan :status :unsupported :id p :page-id (tree-page-id base)
                 :label "P" :policy :addition-under-deleted-parent :shapes [m]}]
               (mapv #(dissoc % :key)
                     (filterv #(= :unsupported (:status %)) (:changes r)))))
      (t/is (= #{:shape-orphan} (:unsupported (bm/compute-changes base source branch {}))))
      (let [branch (tree-edit base assoc-in [c :name] "C renamed")]
        (t/is (= [[c :modify-delete]]
                 (mapv (juxt :id :reason) (:conflicts (bm/compute-merge base source branch :branch->source)))))
        (t/is (= #{:shape-orphan} (:unsupported (bm/compute-changes base source branch {c :branch}))))
        (t/is (empty? (:unsupported (bm/compute-changes base source branch {c :source}))))))))

(t/deftest addition-under-deleted-parent-reparent-to-ancestor
  ;; `:reparent-to-ancestor`: the source deletes P inside board G; the branch's
  ;; addition M and a restored C land under G, where P was
  (binding [bm/*policies* (policies :addition-under-deleted-parent :reparent-to-ancestor)]
    (let [g (uuid/next) h (uuid/next) p (uuid/next) c (uuid/next) m (uuid/next)
          base   (tree-data [g nil :frame "G"] [h g :rect "H"] [p g :frame "P"] [c p :rect "C"])
          source (tree-delete base p)
          branch (tree-add base m p :rect "M")
          r      (bm/compute-merge base source branch :branch->source)
          {:keys [data unsupported]} (merged base source branch {})
          objs   (tree-objects data)]
      (t/is (= [] (:conflicts r)))
      (t/is (empty? unsupported))
      (t/is (= [h m] (get-in objs [g :shapes])))
      (t/is (= g (get-in objs [m :parent-id])))
      (t/is (= g (get-in objs [m :frame-id])))
      (let [branch (tree-edit base assoc-in [c :name] "C renamed")
            objs   (tree-objects (:data (merged base source branch {c :branch})))]
        (t/is (= [h c] (get-in objs [g :shapes])))
        (t/is (= g (get-in objs [c :frame-id])))))))

(t/deftest addition-under-deleted-parent-page-root
  ;; `:page-root`: the addition falls back to the page root
  (binding [bm/*policies* (policies :addition-under-deleted-parent :page-root)]
    (let [p (uuid/next) c (uuid/next) m (uuid/next)
          base   (tree-data [p nil :frame "P"] [c p :rect "C"])
          source (tree-delete base p)
          branch (tree-add base m p :rect "M")
          objs   (tree-objects (:data (merged base source branch {})))]
      (t/is (= [] (:conflicts (bm/compute-merge base source branch :branch->source))))
      (t/is (= [m] (get-in objs [uuid/zero :shapes])))
      (t/is (= uuid/zero (get-in objs [m :parent-id]))))))

(defn- container-delete-case
  "ws1: the branch deletes frame F, the source recolours its child C and adds N
  inside it; D is an untouched child of F and K a sibling of F."
  []
  (let [f (uuid/next) c (uuid/next) d (uuid/next) n (uuid/next) k (uuid/next)
        base   (tree-data [k nil :rect "K"] [f nil :frame "F"] [c f :rect "C"] [d f :rect "D"])
        source (-> base
                   (tree-edit assoc-in [c :fills] [{:fill-color "#FF0000" :fill-opacity 1}])
                   (tree-add n f :rect "N"))
        branch (tree-delete base f)]
    {:f f :c c :d d :n n :k k :base base :source source :branch branch}))

(t/deftest container-delete-over-target-edits-conflict
  ;; default `:conflict`: one `:delete-modify` conflict on F. `:source` keeps
  ;; F and its subtree as the source has them, `:branch` deletes it all.
  (let [{:keys [f c d n k base source branch]} (container-delete-case)
        r (bm/compute-merge base source branch :branch->source)]
    (t/is (= [[f :delete-modify]] (mapv (juxt :id :reason) (:conflicts r))))
    (t/is (= #{c n} (set (map :id (:subtree-edits (first (:conflicts r)))))))
    (t/is (= [] (:changes r)))
    (let [objs (tree-objects (:data (merged base source branch {f :source})))]
      (t/is (= [k f] (get-in objs [uuid/zero :shapes])))
      (t/is (= [c d n] (get-in objs [f :shapes])))
      (t/is (= "#FF0000" (get-in objs [c :fills 0 :fill-color]))))
    (let [objs (tree-objects (:data (merged base source branch {f :branch})))]
      (t/is (= #{uuid/zero k} (set (keys objs)))))))

(t/deftest container-delete-over-target-edits-expand
  ;; `:expand`: only what the branch deleted goes; the source's addition N, and
  ;; C when its conflict is resolved to `:source`, move to F's parent where
  ;; F was
  (binding [bm/*policies* (policies :container-delete-over-target-edits :expand)]
    (let [{:keys [f c d n k base source branch]} (container-delete-case)
          r (bm/compute-merge base source branch :branch->source)]
      (t/is (= [[c :delete-modify]] (mapv (juxt :id :reason) (:conflicts r))))
      (t/is (= #{f d} (set (map :id (:changes r)))))
      (let [objs (tree-objects (:data (merged base source branch {c :source})))]
        (t/is (= [k c n] (get-in objs [uuid/zero :shapes])))
        (t/is (= #{uuid/zero k c n} (set (keys objs))))
        (t/is (= uuid/zero (get-in objs [n :frame-id])))
        (t/is (= "#FF0000" (get-in objs [c :fills 0 :fill-color]))))
      (let [objs (tree-objects (:data (merged base source branch {c :branch})))]
        (t/is (= [k n] (get-in objs [uuid/zero :shapes])))))))

(t/deftest container-delete-over-target-edits-cascade
  ;; `:cascade`: F goes with its whole subtree, the source's edits included
  (binding [bm/*policies* (policies :container-delete-over-target-edits :cascade)]
    (let [{:keys [f c d k base source branch]} (container-delete-case)
          r (bm/compute-merge base source branch :branch->source)]
      (t/is (= [[c :delete-modify]] (mapv (juxt :id :reason) (:conflicts r))))
      (t/is (= #{f d} (set (map :id (filter #(= :deleted (:status %)) (:changes r))))))
      (let [objs (tree-objects (:data (merged base source branch {c :source})))]
        (t/is (= #{uuid/zero k} (set (keys objs))))))))

;;; --- Regression tests: mov-page indexes ---

(t/deftest compute-changes-page-order-counts-full-pages
  ;; `:mov-page :index` counts the FULL :pages vector as it is when the op
  ;; runs: a page the source added keeps its slot while the common pages reorder
  ;; to branch's order around it. Counting the common-pages order instead
  ;; pushed such a page out of its slot (to the end).
  (let [p1 (uuid/next) p2 (uuid/next) p3 (uuid/next) x (uuid/next)
        page (fn [id n] {:id id :name n :objects {}})
        pages3 {p1 (page p1 "P1") p2 (page p2 "P2") p3 (page p3 "P3")}
        pages4 (assoc pages3 x (page x "X"))
        order (fn [source-pages]
                (let [base   (pages-data pages3 [p1 p2 p3])
                      source (pages-data pages4 source-pages)
                      branch (pages-data pages3 [p1 p3 p2])
                      {:keys [changes]} (bm/compute-changes base source branch)]
                  (:pages (cfc/process-changes source changes))))]
    ;; the source's extra page at the end: the reorder comes out right
    (t/is (= [p1 p3 p2 x] (order [p1 p2 p3 x])))
    ;; the source's extra page interleaved: it keeps its slot
    (t/is (= [p1 x p3 p2] (order [p1 x p2 p3])))
    (t/is (= [x p1 p3 p2] (order [x p1 p2 p3])))))

;;; --- Regression tests: cleared page meta ---

(t/deftest compute-changes-page-meta-clear-carries-nil
  ;; a branch that renames a page and clears its background must REMOVE the
  ;; background: `mod-page` removes only on an explicit nil, so the change
  ;; carries it — an absent key would leave the source's background in place
  (let [pid (uuid/next)
        base   (pages-data {pid {:id pid :name "P" :objects {} :background "#ff0000"}} [pid])
        branch (assoc-in base [:pages-index pid] {:id pid :name "Renamed" :objects {}})
        {:keys [changes unsupported]} (bm/compute-changes base base branch)
        mod    (first (filter #(= :mod-page (:type %)) changes))
        data'  (cfc/process-changes base changes)]
    (t/is (empty? unsupported))
    (t/is (= "Renamed" (:name mod)))
    (t/is (contains? mod :background))
    (t/is (nil? (:background mod)))
    (t/is (= "Renamed" (get-in data' [:pages-index pid :name])))
    (t/is (not (contains? (get-in data' [:pages-index pid]) :background)))))

;;; --- Regression tests: per-attr resolution on flat collections ---

(t/deftest compute-changes-per-attr-removes-missing-attr
  ;; the source added an :opacity the branch does not carry; resolving that attr
  ;; to :branch takes branch's state, where the attr is ABSENT — the shape
  ;; `schema:library-color` expresses removal with (closed map: optional
  ;; keys, never nil values)
  (let [cid    (uuid/next)
        base   (mkdata {} :colors {cid {:id cid :name "A" :color "#ff0000"}})
        source (mkdata {} :colors {cid {:id cid :name "A" :color "#ff0000" :opacity 0.5}})
        branch (mkdata {} :colors {cid {:id cid :name "Brnc" :color "#ff0000"}})
        {:keys [changes]} (bm/compute-changes base source branch {cid {:name :branch :opacity :branch}})
        color  (-> (group-by :type changes) :mod-color first :color)]
    (t/is (= "Brnc" (:name color)))
    (t/is (not (contains? color :opacity)))
    ;; round-trip: the applied color carries no :opacity either
    (let [data' (cfc/process-changes source changes)]
      (t/is (not (contains? (get-in data' [:colors cid]) :opacity))))))

;;; --- Regression tests: token-set order vs renames ---

(t/deftest compute-changes-token-set-order-after-rename
  ;; the source renamed alpha to ALPHA while the branch reordered to [beta alpha]:
  ;; the moves must address the sets by the names they carry AFTER the
  ;; emitted renames settle (the source's rename stands), else `move-set` finds no
  ;; set at the stale name and the reorder silently drops
  (let [a (uuid/next) b (uuid/next)
        base-lib   (-> (ctob/make-tokens-lib)
                       (ctob/add-set (ctob/make-token-set {:id a :name "alpha"}))
                       (ctob/add-set (ctob/make-token-set {:id b :name "beta"})))
        source-lib (ctob/update-set base-lib a
                                    (fn [s] (ctob/make-token-set {:id (ctob/get-id s)
                                                                  :name "ALPHA"
                                                                  :tokens (ctob/get-tokens base-lib a)})))
        branch-lib (ctob/move-set base-lib ["beta"] ["beta"] ["alpha"] false)
        {:keys [changes unsupported]} (bm/compute-changes (with-tokens base-lib)
                                                          (with-tokens source-lib)
                                                          (with-tokens branch-lib))
        data' (cfc/process-changes {:tokens-lib source-lib} changes)]
    (t/is (empty? unsupported))
    (t/is (seq (filter #(= :move-token-set (:type %)) changes)))
    ;; the reorder survives the source's rename
    (t/is (= ["beta" "ALPHA"] (mapv ctob/get-name (ctob/get-sets (:tokens-lib data')))))))

;;; --- Regression tests: shape-pass refusals ---

(t/deftest compute-changes-shape-pass-refusals-surface
  ;; a `:refuse` policy reports its refusals from the shape pass; they must
  ;; reach the caller's `:unsupported` even when the merge summary handed
  ;; to the 5-arity carries none of them — dropping the pass's
  ;; `:unsupported` would silently turn a refused merge into a clean one
  (binding [bm/*policies* (policies :addition-under-deleted-parent :refuse)]
    (let [p (uuid/next) c (uuid/next) m (uuid/next)
          base   (tree-data [p nil :frame "P"] [c p :rect "C"])
          source (tree-delete base p)
          branch (tree-add base m p :rect "M")
          {:keys [unsupported]} (bm/compute-changes base source branch {} {:changes [] :conflicts []})]
      (t/is (= #{:shape-orphan} unsupported)))))

;;; --- Selective merge: the exclusion set (`bm/change-key`) ---

(defn- orphan-parents
  "Parent ids a change creates or moves a shape under that nothing the
  merge emits provides: absent from `source` and never created by the
  change list. A non-empty result is an orphan the translation let
  through."
  [source changes]
  (let [created (into #{} (comp (filter #(= :add-obj (:type %))) (map :id)) changes)
        kept    (into created (keys (tree-objects source)))]
    (into #{}
          (comp (filter #(contains? #{:add-obj :mov-objects} (:type %)))
                (map :parent-id)
                (remove kept))
          changes)))

(t/deftest change-key-is-stable-and-shape-scoped
  (let [pid (uuid/next) id (uuid/next)]
    (t/is (= (str "shape/" pid "/" id) (bm/change-key {:kind :shape :page-id pid :id id})))
    (t/is (= "color//" (bm/change-key {:kind :color :id nil})))
    (t/is (= "page-order//page-order" (bm/change-key {:kind :page-order :id :page-order})))
    (t/is (= (str "token/" pid "/" id) (bm/change-key {:kind :token :set-id pid :id id})))
    (t/is (= (bm/change-key {:kind :shape :page-id :p1 :id id})
             (:key (first (filter #(= id (:id %))
                                  (:changes (bm/compute-merge
                                             (mkdata {})
                                             (mkdata {})
                                             (mkdata {id {:id id :name "A"}})
                                             :branch->source)))))))))

(t/deftest excluded-clean-change-is-not-emitted
  (let [a (uuid/next) b (uuid/next)
        pid    (uuid/custom 7 1)
        base   (tree-data [a nil :rect "A"])
        branch (-> base
                   (tree-edit assoc-in [a :name] "A2")
                   (tree-add b nil :rect "B"))
        ka     (bm/change-key {:kind :shape :page-id pid :id a})
        kb     (bm/change-key {:kind :shape :page-id pid :id b})
        all    (:changes (bm/compute-changes base base branch {} nil #{}))
        kept   (:changes (bm/compute-changes base base branch {} nil #{ka}))
        none   (:changes (bm/compute-changes base base branch {} nil #{ka kb}))]
    (t/is (= 2 (count all)))
    (t/testing "the excluded modification stays out, the rest travels"
      (t/is (= [b] (mapv :id (filter #(= :add-obj (:type %)) kept))))
      (t/is (empty? (filter #(and (= :mod-obj (:type %)) (= a (:id %))) kept))))
    (t/testing "every change excluded leaves nothing to apply"
      (t/is (empty? none)))))

(t/deftest nothing-to-merge?-reads-the-whole-selection
  (let [a (uuid/next)
        base   (tree-data [a nil :rect "A"])
        branch (tree-edit base assoc-in [a :name] "A2")
        summary (bm/compute-merge base base branch :branch->source)
        ka      (bm/change-key {:kind :shape :page-id (uuid/custom 7 1) :id a})]
    (t/is (seq (:changes summary)))
    (t/is (bm/nothing-to-merge? summary #{ka}))
    (t/is (not (bm/nothing-to-merge? summary #{})))
    (t/is (not (bm/nothing-to-merge? summary #{(str ka "-stale")})))
    (t/testing "a summary with no entries is not a refusal: the merge closes the branch"
      (t/is (not (bm/nothing-to-merge? (bm/compute-merge base base base :branch->source) #{}))))))

(t/deftest excluded-conflict-resolves-to-the-target
  (let [a (uuid/next)
        pid    (uuid/custom 7 1)
        base   (tree-data [a nil :rect "A"])
        source (tree-edit base assoc-in [a :name] "source")
        branch (tree-edit base assoc-in [a :name] "branch")
        ka     (bm/change-key {:kind :shape :page-id pid :id a})]
    (t/is (= 1 (count (:conflicts (bm/compute-merge base source branch :branch->source)))))
    (t/testing "a :branch resolution still applies while the change is included"
      (t/is (= 1 (count (:changes (bm/compute-changes base source branch {a :branch} nil #{}))))))
    (t/testing "the exclusion is the recorded choice: the target keeps its value"
      (let [{:keys [changes]} (bm/compute-changes base source branch {a :branch} nil #{ka})
            data (cfc/process-changes source changes)]
        (t/is (empty? changes))
        (t/is (= "source" (get-in (tree-objects data) [a :name])))))))

(t/deftest excluding-an-addition-leaves-its-child-shapes-out
  (let [g (uuid/next) c1 (uuid/next) c2 (uuid/next) m (uuid/next)
        pid    (uuid/custom 7 1)
        base   (tree-data [m nil :rect "M"])
        branch (-> base
                   (tree-add g nil :frame "G")
                   (tree-add c1 g :rect "C1")
                   (tree-add c2 g :rect "C2")
                   (cfc/process-changes [{:type :mov-objects :page-id pid :parent-id g
                                          :index 0 :shapes [m] :ignore-touched true}]))
        kg  (bm/change-key {:kind :shape :page-id pid :id g})
        kc1 (bm/change-key {:kind :shape :page-id pid :id c1})]
    (t/testing "without exclusions the additions and the move all travel"
      (let [{:keys [changes]} (bm/compute-changes base base branch {} nil #{})]
        (t/is (= #{g c1 c2} (into #{} (comp (filter #(= :add-obj (:type %))) (map :id)) changes)))
        (t/is (empty? (orphan-parents base changes)))))

    (t/testing "excluding the addition drops the whole added subtree and the move under it"
      (let [{:keys [changes]} (bm/compute-changes base base branch {} nil #{kg})]
        (t/is (empty? (filter #(= :add-obj (:type %)) changes)))
        (t/is (empty? (filter #(and (= :mov-objects (:type %)) (= g (:parent-id %))) changes)))
        (t/is (empty? (filter #(= m (:id %)) changes)))
        (t/is (empty? (orphan-parents base changes)))))

    (t/testing "excluding one descendant drops it alone and keeps the tree sound"
      (let [{:keys [changes]} (bm/compute-changes base base branch {} nil #{kc1})]
        (t/is (= #{g c2} (into #{} (comp (filter #(= :add-obj (:type %))) (map :id)) changes)))
        (t/is (empty? (orphan-parents base changes)))))))

(t/deftest excluded-deletion-takes-no-relocation-with-it
  ;; under `:container-delete-over-target-edits :expand` the target's shapes
  ;; move out of a container the source deleted before it goes; excluding
  ;; that deletion keeps the container and takes no relocation with it
  (binding [bm/*policies* (policies :container-delete-over-target-edits :expand)]
    (let [f (uuid/next) x (uuid/next)
          pid  (uuid/custom 7 1)
          base (tree-data [f nil :frame "F"] [x f :rect "X"])
          ;; the source deletes F whole while the target renamed X
          branch (tree-delete base f)
          source (tree-edit base assoc-in [x :name] "X renamed")
          kf (bm/change-key {:kind :shape :page-id pid :id f})]
      (t/testing "without the exclusion the delete lands with its relocation"
        (let [{:keys [changes]} (bm/compute-changes base source branch {} nil #{})]
          (t/is (= [f] (mapv :id (filter #(= :del-obj (:type %)) changes))))
          (t/is (= 1 (count (filter #(= :mov-objects (:type %)) changes))))
          (t/is (empty? (orphan-parents source changes)))))

      (t/testing "the excluded container survives and nothing relocates out of it"
        (let [{:keys [changes]} (bm/compute-changes base source branch {} nil #{kf})]
          (t/is (empty? (filter #(= :del-obj (:type %)) changes)))
          (t/is (empty? (filter #(= :mov-objects (:type %)) changes)))
          (t/is (empty? (orphan-parents source changes))))))))

(t/deftest squashed-net-replays-the-updated-branch
  ;; the update-from-source invariant: whatever the exclusion keeps out of
  ;; the branch becomes a branch-side delta of the squashed net, so the
  ;; branch state still replays from its repositioned base
  (let [a (uuid/next) b (uuid/next) c (uuid/next)
        base   (tree-data [a nil :rect "A"] [b nil :rect "B"])
        source (-> (tree-edit base assoc-in [a :name] "A-source")
                   (tree-edit assoc-in [b :name] "B-source"))
        branch (tree-add base c nil :rect "C")
        kb     (bm/change-key {:kind :shape :page-id (uuid/custom 7 1) :id b})
        ;; compute-changes' source = the branch, its branch = the source file (the update direction)
        {incoming :changes} (bm/compute-changes base branch source {} nil #{kb})
        updated  (cfc/process-changes branch incoming)
        ;; the repositioned base is the source's own state
        new-base source
        {net :changes unsupported :unsupported} (bm/compute-changes new-base new-base updated {})]
    (t/is (empty? unsupported))
    (t/is (empty? (filter #(and (= :mod-obj (:type %)) (= b (:id %))) incoming)))
    (t/is (= 1 (count incoming)))
    (t/testing "the excluded source work stays in the net as a branch-side delta"
      (t/is (some #(and (= :mod-obj (:type %)) (= b (:id %))) net))
      (t/is (some #(and (= :add-obj (:type %)) (= c (:id %))) net)))
    (t/testing "replaying the squashed net over the new base reproduces the branch"
      (t/is (= (tree-objects updated)
               (tree-objects (cfc/process-changes new-base net)))))))

;; --- copies follow their component (the copy rule) ---

(defn- copy-shape
  "A copy rect of the main `:m`: `fill` and an optional `:touched` set."
  [fill & {:keys [touched opacity]}]
  (cond-> {:id :k :name "K" :type :rect :shape-ref :m :fills [{:fill-color fill}]}
    (some? touched) (assoc :touched touched)
    (some? opacity) (assoc :opacity opacity)))

(defn- copy-ops
  "The operations `compute-changes` writes on the copy `:k`."
  [changes]
  (->> changes
       (filter #(and (= :mod-obj (:type %)) (= :k (:id %))))
       (mapcat :operations)
       (vec)))

(t/deftest copy-attr-no-side-overrode-follows-the-component
  ;; both sides synced K from their own edit of the component: the attr
  ;; follows the merged component, so the target keeps its value until
  ;; the sync after the merge sets it
  (let [base   (mkdata {:k (copy-shape "red")})
        source (mkdata {:k (copy-shape "blue")})
        branch (mkdata {:k (copy-shape "green")})
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (empty? (:conflicts r)))
    (t/is (= [[:k :settled {:attrs {:fills {:side :source :reason :follows-component}}
                            :token-slots {} :open-attrs #{} :open-token-slots #{}}]]
             (mapv (juxt :id :status :settled) (:changes r))))
    (t/is (= {:added 0 :modified 0 :deleted 0 :conflicts 0} (:stats r)))
    (t/is (empty? (copy-ops (:changes (bm/compute-changes base source branch {} r)))))))

(t/deftest copy-attr-the-source-overrode-wins
  (let [base   (mkdata {:k (copy-shape "red")})
        source (mkdata {:k (copy-shape "blue")})
        branch (mkdata {:k (copy-shape "green" :touched #{:fill-group})})
        r      (bm/compute-merge base source branch :branch->source)
        ops    (copy-ops (:changes (bm/compute-changes base source branch {} r)))]
    (t/is (empty? (:conflicts r)))
    (t/testing "the summary reports the override as a change the merge applies"
      (t/is (= [[:k :modified #{:fills}]]
               (mapv (juxt :id :status (comp set keys :changed-attrs)) (:changes r)))))
    (t/testing "the copy takes the value and the override mark"
      (t/is (= [{:type :set :attr :fills :val [{:fill-color "green"}] :ignore-touched true}
                {:type :set-touched :touched #{:fill-group}}]
               ops)))))

(t/deftest copy-attr-the-target-overrode-stays
  (let [base   (mkdata {:k (copy-shape "red")})
        source (mkdata {:k (copy-shape "blue" :touched #{:fill-group})})
        branch (mkdata {:k (copy-shape "green")})
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (empty? (:conflicts r)))
    (t/is (= [[:k :settled {:fills {:side :source :reason :override-source}}]]
             (mapv (juxt :id :status (comp :attrs :settled)) (:changes r))))
    (t/is (empty? (copy-ops (:changes (bm/compute-changes base source branch {} r)))))))

(t/deftest copy-attr-both-sides-overrode-is-a-conflict
  (let [base   (mkdata {:k (copy-shape "red")})
        source (mkdata {:k (copy-shape "blue" :touched #{:fill-group})})
        branch (mkdata {:k (copy-shape "green" :touched #{:fill-group})})
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (= [:k] (mapv :id (:conflicts r))))
    (t/is (= #{:fills} (set (keys (:changed-attrs (first (:conflicts r)))))))
    (t/testing "resolved to the branch, the copy takes its value and override"
      (t/is (= [{:type :set :attr :fills :val [{:fill-color "green"}] :ignore-touched true}]
               (copy-ops (:changes (bm/compute-changes base source branch {:k :branch} r))))))))

(t/deftest copy-conflict-narrows-to-the-attrs-both-sides-overrode
  ;; both overrode the fill; only the branch overrode the opacity: the
  ;; conflict asks about the fill, and the opacity comes from the branch
  ;; whatever the user picks
  (let [base   (mkdata {:k (copy-shape "red" :opacity 1)})
        source (mkdata {:k (copy-shape "blue" :opacity 1 :touched #{:fill-group})})
        branch (mkdata {:k (copy-shape "green" :opacity 0.5
                                       :touched #{:fill-group :layer-effects-group})})
        r      (bm/compute-merge base source branch :branch->source)
        ops    (copy-ops (:changes (bm/compute-changes base source branch {:k :source} r)))]
    (t/is (= #{:fills} (set (keys (:changed-attrs (first (:conflicts r)))))))
    (t/is (= [{:type :set :attr :opacity :val 0.5 :ignore-touched true}
              {:type :set-touched :touched #{:fill-group :layer-effects-group}}]
             ops))))

(t/deftest copy-rule-holds-updating-from-source
  ;; the update direction: the source file is the incoming side, the branch the target
  (let [base   (mkdata {:k (copy-shape "red")})
        source (mkdata {:k (copy-shape "blue" :touched #{:fill-group})})
        branch (mkdata {:k (copy-shape "green")})
        r      (bm/compute-merge base source branch :source->branch)
        ops    (copy-ops (:changes (bm/compute-changes base branch source {} r)))]
    (t/is (empty? (:conflicts r)))
    (t/is (= [{:type :set :attr :fills :val [{:fill-color "blue"}] :ignore-touched true}
              {:type :set-touched :touched #{:fill-group}}]
             ops))))

(t/deftest reset-of-a-base-override-clears-it-on-the-target
  ;; the base holds K's fill override; the branch reset it (the
  ;; component's value, no `:fill-group`), the source left K alone: the merge
  ;; writes the value and clears the override, in that order, whatever
  ;; order the attr diff yields
  (let [base   (mkdata {:k (copy-shape "red" :touched #{:fill-group})})
        branch (mkdata {:k (copy-shape "white")})]
    (t/is (= [{:type :set :attr :fills :val [{:fill-color "white"}] :ignore-touched true}
              {:type :set-touched :touched nil}]
             (copy-ops (:changes (bm/compute-changes base base branch)))))
    (t/testing "updating from the source, the same reset on the source reaches the branch"
      (t/is (= [{:type :set :attr :fills :val [{:fill-color "white"}] :ignore-touched true}
                {:type :set-touched :touched nil}]
               (copy-ops (:changes (bm/compute-changes base base branch {}
                                                       (bm/compute-merge base branch base :source->branch)))))))))

(t/deftest clean-copy-change-marks-no-override
  ;; the branch synced K from its component and the source left K alone: the
  ;; merge writes the value without marking it overridden
  (let [base   (mkdata {:k (copy-shape "red")})
        branch (mkdata {:k (copy-shape "green")})]
    (t/is (= [{:type :set :attr :fills :val [{:fill-color "green"}] :ignore-touched true}]
             (copy-ops (:changes (bm/compute-changes base base branch)))))))

;; --- the copy rule per applied-token slot ---

(defn- tokens-copy
  "A copy rect of the main `:m` with `applied-tokens`, an optional
  `:touched` set, and the fill a token on `:fill` resolves to."
  [applied-tokens & {:keys [touched]}]
  (cond-> {:id :k :name "K" :type :rect :shape-ref :m
           :fills [{:fill-color (get applied-tokens :fill "none")}]}
    (seq applied-tokens) (assoc :applied-tokens applied-tokens)
    (some? touched)      (assoc :touched touched)))

(t/deftest copy-token-no-side-overrode-follows-the-component
  (let [base   (mkdata {:k (tokens-copy {})})
        source (mkdata {:k (tokens-copy {:fill "blue"})})
        branch (mkdata {:k (tokens-copy {:fill "green"})})
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (empty? (:conflicts r)))
    (t/is (= [[:k :settled {:fill {:side :source :reason :follows-component}}]]
             (mapv (juxt :id :status (comp :token-slots :settled)) (:changes r))))
    (t/is (empty? (copy-ops (:changes (bm/compute-changes base source branch {} r)))))))

(t/deftest copy-token-slots-settle-one-at-a-time
  ;; the source applied a fill token by hand, the branch a radius token by hand:
  ;; each side's slot wins, and the copy carries both
  (let [base   (mkdata {:k (tokens-copy {})})
        source (mkdata {:k (tokens-copy {:fill "yellow"} :touched #{:fill-group})})
        branch (mkdata {:k (tokens-copy {:r1 "round"} :touched #{:radius-group})})
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (empty? (:conflicts r)))
    (t/is (= [[:k :modified #{:applied-tokens}]]
             (mapv (juxt :id :status (comp set keys :changed-attrs)) (:changes r))))
    (t/is (= [{:type :set :attr :applied-tokens :val {:fill "yellow" :r1 "round"} :ignore-touched true}
              {:type :set-touched :touched #{:fill-group :radius-group}}]
             (copy-ops (:changes (bm/compute-changes base source branch {} r)))))))

(t/deftest copy-token-slot-both-sides-overrode-is-a-conflict
  ;; both applied a fill token by hand; only the branch a radius token:
  ;; the conflict asks about `:applied-tokens`, and the user's side
  ;; decides the fill slot only
  (let [base   (mkdata {:k (tokens-copy {})})
        source (mkdata {:k (tokens-copy {:fill "yellow"} :touched #{:fill-group})})
        branch (mkdata {:k (tokens-copy {:fill "red" :r1 "round"}
                                        :touched #{:fill-group :radius-group})})
        r      (bm/compute-merge base source branch :branch->source)]
    (t/is (= [:k] (mapv :id (:conflicts r))))
    (t/is (contains? (:changed-attrs (first (:conflicts r))) :applied-tokens))
    (t/testing "resolved to the source, the radius slot still comes from the branch"
      (t/is (= {:fill "yellow" :r1 "round"}
               (->> (copy-ops (:changes (bm/compute-changes base source branch
                                                            {:k {:applied-tokens :source :fills :source}}
                                                            r)))
                    (filter #(= :applied-tokens (:attr %)))
                    first :val))))
    (t/testing "resolved to the branch, both slots come from it"
      (t/is (= {:fill "red" :r1 "round"}
               (->> (copy-ops (:changes (bm/compute-changes base source branch {:k :branch} r)))
                    (filter #(= :applied-tokens (:attr %)))
                    first :val))))))

(t/deftest copy-token-rule-holds-updating-from-source
  ;; the source (the incoming side) applied a fill token to the copy by hand; the
  ;; branch synced its own component edit
  (let [base   (mkdata {:k (tokens-copy {})})
        source (mkdata {:k (tokens-copy {:fill "red"} :touched #{:fill-group})})
        branch (mkdata {:k (tokens-copy {:fill "green"})})
        r      (bm/compute-merge base source branch :source->branch)]
    (t/is (empty? (:conflicts r)))
    (t/is (= {:fill "red"}
             (->> (copy-ops (:changes (bm/compute-changes base branch source {} r)))
                  (filter #(= :applied-tokens (:attr %)))
                  first :val)))))

(t/deftest sync-copies-follows-nested-components
  ;; a change to component1's main syncs its nested copy inside
  ;; component2's main, which in turn syncs component2's copy
  (thi/test-fixture
   (fn []
     (let [file    (-> (thf/sample-file :file1)
                       (tho/add-nested-component-with-copy :component1 :main1-root :main1-child
                                                           :component2 :main2-root :nested2-head
                                                           :copy2-root))
           page    (thf/current-page file)
           changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                               #{(:id (ths/get-shape file :main1-child))}
                                               #(assoc % :fills (ths/sample-fills-color :fill-color "#fabada"))
                                               (:objects page)
                                               {})
           edited  (thf/apply-changes file changes)
           scope   (bm/changed-components (:data file) (:redo-changes changes))
           {:keys [data]} (bm/sync-copies (:id edited) (:data edited) scope)
           synced  (assoc edited :data data)]
       (t/is (= #{(thi/id :component1)} scope))
       (t/is (= "#fabada" (tho/bottom-fill-color synced :nested2-head)))
       (t/is (= "#fabada" (tho/bottom-fill-color synced :copy2-root)))))))

;; --- the summary shows what the copy rule decides ---

(defn- component-with-copy
  []
  (-> (thf/sample-file :file1)
      (tho/add-simple-component-with-copy :c1 :main-root :main-child :copy1)))

(defn- copies-of
  "The copies the summary `r` lists for its one component, by id."
  [r]
  (into {}
        (map (fn [copy] [(:id copy) (select-keys copy [:follows :keeps :token-slots])]))
        (:copies (first (:copies r)))))

(defn- merge-copies
  "`bm/compute-merge` with the copies summary."
  [base source branch dir]
  (bm/compute-merge base source branch dir {:copies? true}))

(t/deftest copies-list-a-copy-the-other-side-added-as-following
  ;; the branch edits the component, the source adds a second copy: both
  ;; copies follow the merged component's fill
  (thi/test-fixture
   (fn []
     (let [file   (component-with-copy)
           branch (tho/update-color file :main-child "#00ff00")
           source (thc/instantiate-component file :c1 :copy2)
           r      (merge-copies (:data file) (:data source) (:data branch) :branch->source)]
       (t/is (= [{:component-id (thi/id :c1) :main-id (thi/id :main-root)}]
                (mapv #(select-keys % [:component-id :main-id]) (:copies r))))
       (t/is (= {(thi/id :copy1) {:follows #{:fill-group} :keeps {} :token-slots {}}
                 (thi/id :copy2) {:follows #{:fill-group} :keeps {} :token-slots {}}}
                (copies-of r)))
       (t/testing "without `:copies? true` the summary carries no copies"
         (t/is (not (contains? (bm/compute-merge (:data file) (:data source) (:data branch) :branch->source)
                               :copies))))))))

(t/deftest copies-show-the-override-one-side-keeps
  (thi/test-fixture
   (fn []
     (let [file     (component-with-copy)
           edited   (tho/update-color file :main-child "#00ff00")
           override (tho/update-bottom-color file :copy1 "#ff0000")]
       (t/testing "merging: the branch edits the component, the source overrides the copy"
         (let [r (merge-copies (:data file) (:data override) (:data edited) :branch->source)]
           (t/is (= {(thi/id :copy1) {:follows #{} :keeps {:fill-group :source} :token-slots {}}}
                    (copies-of r)))))
       (t/testing "updating: the source edits the component, the branch overrides the copy"
         (let [r (merge-copies (:data file) (:data edited) (:data override) :source->branch)]
           (t/is (= {(thi/id :copy1) {:follows #{} :keeps {:fill-group :branch} :token-slots {}}}
                    (copies-of r)))))))))

(t/deftest a-conflict-on-a-main-counts-the-copies-it-affects
  (thi/test-fixture
   (fn []
     (let [file (component-with-copy)]
       (doseq [label [:main-root :main-child]]
         (t/testing (name label)
           (let [source (tho/update-color file label "#0000ff")
                 branch (tho/update-color file label "#00ff00")
                 r      (merge-copies (:data file) (:data source) (:data branch) :branch->source)]
             (t/is (= [[(thi/id label) 1]]
                      (mapv (juxt :id :copies-affected) (:conflicts r)))))))
       (t/testing "a copy keeping its override of the conflict's group is not affected"
         ;; the source overrides copy1's child fill; copy2 follows everything
         (let [base (thc/instantiate-component file :c1 :copy2)]
           (doseq [[label affected] [[:main-child 1] [:main-root 2]]]
             (t/testing (name label)
               (let [source (-> base
                                (tho/update-bottom-color :copy1 "#ff0000")
                                (tho/update-color label "#0000ff"))
                     branch (tho/update-color base label "#00ff00")
                     r      (merge-copies (:data base) (:data source) (:data branch) :branch->source)]
                 (t/is (= [[(thi/id label) affected]]
                          (mapv (juxt :id :copies-affected) (:conflicts r)))))))))
       (t/testing "no copy follows the conflict's group: none is affected"
         (let [source (-> file
                          (tho/update-bottom-color :copy1 "#ff0000")
                          (tho/update-color :main-child "#0000ff"))
               branch (tho/update-color file :main-child "#00ff00")
               r      (merge-copies (:data file) (:data source) (:data branch) :branch->source)]
           (t/is (= [[(thi/id :main-child) 0]]
                    (mapv (juxt :id :copies-affected) (:conflicts r))))))))))

(t/deftest copies-list-the-cascade-through-a-nested-copy
  ;; the branch edits component1's main; component2's main holds a copy
  ;; of component1, so the sync reaches component2's copy through it
  (thi/test-fixture
   (fn []
     (let [file    (-> (thf/sample-file :file1)
                       (tho/add-nested-component-with-copy :component1 :main1-root :main1-child
                                                           :component2 :main2-root :nested2-head
                                                           :copy2-root))
           page    (thf/current-page file)
           changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                               #{(:id (ths/get-shape file :main1-child))}
                                               #(assoc % :fills (ths/sample-fills-color :fill-color "#fabada"))
                                               (:objects page)
                                               {})
           edited  (thf/apply-changes file changes)
           synced  (assoc edited :data (:data (bm/sync-copies (:id edited) (:data edited)
                                                              #{(thi/id :component1)})))
           summary (fn [branch]
                     (into #{}
                           (map (juxt :component-id :via #(into #{} (map :id) (:copies %))))
                           (:copies (merge-copies (:data file) (:data file) (:data branch)
                                                  :branch->source))))
           expected #{[(thi/id :component1) nil #{(thi/id :nested2-head)}]
                      [(thi/id :component2) (thi/id :component1) #{(thi/id :copy2-root)}]}]
       (t/testing "the branch left its copies unsynced"
         (t/is (= expected (summary edited))))
       (t/testing "the branch synced its copies, as the workspace does"
         (t/is (= expected (summary synced))))
       (t/testing "component2's copy follows the fill"
         (t/is (= #{:fill-group}
                  (->> (:copies (merge-copies (:data file) (:data file) (:data edited) :branch->source))
                       (filter #(= (thi/id :component2) (:component-id %)))
                       first :copies first :follows))))))))

(t/deftest a-settled-copy-shows-and-applies-nothing
  ;; both sides synced K from their own edit of the component, and the
  ;; branch edited S
  (let [base     (mkdata {:k (copy-shape "red") :s {:id :s :name "S" :fill "red"}})
        source   (mkdata {:k (copy-shape "blue") :s {:id :s :name "S" :fill "red"}})
        branch   (mkdata {:k (copy-shape "green") :s {:id :s :name "S" :fill "blue"}})
        r        (bm/compute-merge base source branch :branch->source)
        settled  (filterv bm/settled? (:changes r))
        k-key    (:key (first settled))
        s-key    (:key (first (remove bm/settled? (:changes r))))
        unshown  (update r :changes #(filterv (complement bm/settled?) %))
        changes  (:changes (bm/compute-changes base source branch {} r))]
    (t/is (= [[:k :settled]] (mapv (juxt :id :status) settled)))
    (t/is (= {:added 0 :modified 1 :deleted 0 :conflicts 0} (:stats r)))
    (t/testing "compute-changes ignores it, excluded or not"
      (t/is (= changes (:changes (bm/compute-changes base source branch {} unshown))))
      (t/is (= changes (:changes (bm/compute-changes base source branch {} r #{k-key})))))
    (t/testing "nothing-to-merge? ignores it"
      (t/is (not (bm/nothing-to-merge? r #{k-key})))
      (t/is (true? (bm/nothing-to-merge? r #{s-key}))))))

(t/deftest a-partly-settled-copy-conflict-names-what-stays-open
  (t/testing "attrs: both override the fill, only the branch the opacity"
    (let [base   (mkdata {:k (copy-shape "red" :opacity 1)})
          source (mkdata {:k (copy-shape "blue" :opacity 1 :touched #{:fill-group})})
          branch (mkdata {:k (copy-shape "green" :opacity 0.5
                                         :touched #{:fill-group :layer-effects-group})})
          r      (bm/compute-merge base source branch :branch->source)]
      (t/is (= {:attrs            {:opacity {:side :branch :reason :override-branch}}
                :token-slots      {}
                :open-attrs       #{:fills}
                :open-token-slots #{}}
               (:settled (first (:conflicts r)))))))
  (t/testing "token slots: both apply a fill token, only the branch a radius one"
    (let [base   (mkdata {:k (tokens-copy {})})
          source (mkdata {:k (tokens-copy {:fill "yellow"} :touched #{:fill-group})})
          branch (mkdata {:k (tokens-copy {:fill "red" :r1 "round"}
                                          :touched #{:fill-group :radius-group})})
          r      (bm/compute-merge base source branch :branch->source)]
      (t/is (= {:attrs            {}
                :token-slots      {:r1 {:side :branch :reason :override-branch}}
                :open-attrs       #{:applied-tokens :fills}
                :open-token-slots #{:fill}}
               (:settled (first (:conflicts r)))))))
  (t/testing "updating from the source, the sides name the documents"
    (let [base   (mkdata {:k (tokens-copy {})})
          source (mkdata {:k (tokens-copy {:fill "red"} :touched #{:fill-group})})
          branch (mkdata {:k (tokens-copy {:fill "green"})})
          r      (bm/compute-merge base source branch :source->branch)]
      (t/is (= [[:k :modified {:attrs            {:fills {:side :source :reason :override-source}}
                               :token-slots      {:fill {:side :source :reason :override-source}}
                               :open-attrs       #{}
                               :open-token-slots #{}}]]
               (mapv (juxt :id :status :settled) (:changes r)))))))
