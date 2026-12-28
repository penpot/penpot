;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.persistence-commits-test
  "Tests for the pure commit bookkeeping of persistence
  (`app.main.data.persistence.commits`)."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.persistence.commits :as pcm]
   [cljs.test :as t :include-macros true]))

(defn- commit
  [file-id undo-group]
  {:id (uuid/next)
   :file-id file-id
   :file-revn 0
   :base-revn 0
   :file-vern 0
   :features #{}
   :source :local
   :undo-group undo-group
   :redo-changes [{:type :mod-page :id (uuid/next) :name "redo"}]
   :undo-changes [{:type :mod-page :id (uuid/next) :name "undo"}]
   :remote-seq 0})

(defn- queued
  "Persistence state with `entries` queued, in order."
  [& entries]
  {:queue (into #queue [] (map :id) entries)
   :index (into {} (map (juxt :id identity)) entries)})

(t/deftest a-queue-entry-keeps-only-what-a-save-needs
  (let [file-id (uuid/next)
        c1      (commit file-id (uuid/next))
        c2      (commit file-id (uuid/next))
        entry   (pcm/queue-entry [c1 c2])]
    (t/is (= (:id c1) (:id entry)))
    (t/is (= file-id (:file-id entry)))
    (t/is (not (contains? entry :redo-changes)))
    (t/is (= [(:id c1) (:id c2)] (mapv :id (:commits entry))))
    (t/is (not (contains? (first (:commits entry)) :source)))))

(t/deftest a-queue-entry-drops-commits-without-redo-changes
  (let [file-id (uuid/next)
        empty-c (assoc (commit file-id nil) :redo-changes [])
        c2      (commit file-id nil)
        entry   (pcm/queue-entry [empty-c c2])]
    (t/is (= (:id c2) (:id entry)))
    (t/is (= [(:id c2)] (mapv :id (:commits entry))))))

(t/deftest a-compensation-without-forward-changes-has-nothing-to-send
  (let [file-id (uuid/next)
        c       {:id (uuid/next)
                 :file-id file-id
                 :file-vern 0
                 :compensation true
                 :redo-changes []}
        entry   (pcm/queue-entry [c])]
    (t/is (= [] (:commits entry)))
    (t/is (= (:id c) (:id entry)))))

(t/deftest pending-commits-are-the-queued-then-the-buffered-of-one-file
  (let [file-id  (uuid/next)
        other-id (uuid/next)
        c1       (commit file-id nil)
        c2       (commit other-id nil)
        c3       (commit file-id nil)
        pstate   (assoc (queued (pcm/queue-entry [c1]) (pcm/queue-entry [c2]))
                        :buffer [c3])]
    (t/is (= [(:id c1) (:id c3)] (mapv :id (pcm/pending-commits pstate file-id))))))

(t/deftest a-rollback-plan-reverts-whole-undo-groups-across-files
  (let [file-id (uuid/next)
        lib-id  (uuid/next)
        group   (uuid/next)
        kept    (commit file-id (uuid/next))
        bad     (commit file-id (uuid/next))
        lib-1   (commit lib-id (uuid/next))
        lib-2   (commit lib-id (uuid/next))
        linked  (commit lib-id group)
        later   (commit file-id group)
        saved   (assoc (commit lib-id group) :file-id lib-id)
        head    (pcm/queue-entry [kept bad])
        pstate  (-> (queued head (pcm/queue-entry [lib-1 linked lib-2]))
                    (assoc :buffer [later]
                           :saved [saved]))
        plan    (pcm/rollback-plan pstate head {:commit-ids [(:id bad)]})]
    (t/testing "this file reverts from the rejected commit on"
      (t/is (= [(:id bad) (:id later)]
               (mapv :id (get-in plan [:files file-id :reverted])))))
    (t/testing "the library reverts from the commit that shares a group on"
      (t/is (= [(:id linked) (:id lib-2)]
               (mapv :id (get-in plan [:files lib-id :reverted]))))
      (t/is (= [(:id lib-1)] (mapv :id (get-in plan [:files lib-id :redo])))))
    (t/testing "saved commits of a reverted group are compensated"
      (t/is (= [(:id saved)] (mapv :id (:compensate plan)))))
    (t/is (= {:reverted 5 :files 2} (pcm/rollback-summary plan)))

    (t/testing "the rolled back commits leave the queue and the buffer"
      (let [pstate' (pcm/without-rolled-back pstate head plan)]
        (t/is (= [(:id kept)] (mapv :id (get-in pstate' [:index (:id head) :commits]))))
        (t/is (= [(:id lib-1)]
                 (mapv :id (get-in pstate' [:index (:id lib-1) :commits]))))
        (t/is (empty? (:buffer pstate')))
        (t/is (empty? (:saved pstate')))))))

(t/deftest rollback-keeps-ordinary-remote-rows-separate
  (let [fid    (uuid/next)
        page   (uuid/next)
        id     (uuid/next)
        change (fn [name] {:type :mod-obj :page-id page :id id
                           :operations [{:type :set :attr :name :val name}]})
        kept   (assoc (commit fid nil) :remote-seq 1)
        bad    (assoc (commit fid nil) :remote-seq 1)
        head   (pcm/queue-entry [kept bad])
        pstate (assoc (queued head) :remote-changes
                      {fid [{:seq 1 :changes [(change "Old")]}
                            {:seq 2 :changes [(change "First")]}
                            {:seq 3 :changes [(change "Second")]}]})
        plan   (pcm/rollback-plan pstate head {:commit-ids [(:id bad)]})
        file   (get-in plan [:files fid])]
    (t/is (empty? (:reconcile plan)))
    (t/is (:separate-steps file))
    (t/is (= [[(change "First")] [(change "Second")]] (:remote-steps file)))
    (t/is (= [(:id kept)] (mapv :id (:redo file))))))

(t/deftest rollback-never-replays-an-installed-creation-or-its-later-modification
  (let [fid    (uuid/next)
        lib    (uuid/next)
        group  (uuid/next)
        bad    (commit fid group)
        linked (commit lib group)
        saved  (commit lib group)
        head   (pcm/queue-entry [bad])
        target {:type :patch-entry :page-id (uuid/next) :id (uuid/next)}
        pstate (assoc (queued head)
                      :buffer [linked]
                      :saved [saved]
                      :remote-changes
                      {lib [{:seq 1 :changes [(assoc target :op :create :value {:name "First"})]}
                            {:seq 2 :changes [(assoc target :op :modify :set {:name "Later"})]}]})
        plan   (pcm/rollback-plan pstate head {:commit-ids [(:id bad)]})]
    (t/is (= #{lib} (:reconcile plan)))
    (t/is (= [saved] (:kept-saved plan)))
    (t/is (empty? (:compensate plan)))
    (t/is (empty? (get-in plan [:files lib :remote-steps])))
    (t/is (= #{fid lib} (:file-ids (pcm/rollback-targets plan))))))

(t/deftest an-entry-left-without-commits-leaves-the-queue
  (let [file-id (uuid/next)
        lib-id  (uuid/next)
        group   (uuid/next)
        bad     (commit file-id group)
        linked  (commit lib-id group)
        head    (pcm/queue-entry [bad])
        lib     (pcm/queue-entry [linked])
        pstate  (queued head lib)
        plan    (pcm/rollback-plan pstate head {:commit-ids [(:id bad)]})
        pstate' (pcm/without-rolled-back pstate head plan)]
    (t/is (= [(:id head)] (vec (:queue pstate'))) "the in-flight entry stays until it is discarded")
    (t/is (not (contains? (:index pstate') (:id lib))))))

(t/deftest a-rollback-keeps-saved-edits-in-a-file-being-previewed
  (let [file-id (uuid/next)
        lib-id  (uuid/next)
        group   (uuid/next)
        saved   (commit file-id group)
        bad     (commit lib-id group)
        head    (pcm/queue-entry [bad])
        pstate  (assoc (queued head) :saved [saved])
        plan    (pcm/rollback-plan pstate head {:commit-ids [(:id bad)]
                                                :preview-file-id file-id})]
    (t/is (= #{file-id} (:reconcile plan)))
    (t/is (= [saved] (:kept-saved plan)))
    (t/is (empty? (:compensate plan)))))

(t/deftest compensation-undoes-newest-first
  (let [c1 {:redo-changes [:r1] :undo-changes [:u1]}
        c2 {:redo-changes [:r2] :undo-changes [:u2]}]
    (t/is (= {:redo-changes [:u2 :u1] :undo-changes [:r1 :r2]}
             (pcm/compensation-changes [c1 c2])))))

(t/deftest a-rollback-plan-names-the-index-before-the-oldest-reverted-undo
  (let [file-id (uuid/next)
        bad     (commit file-id (uuid/next))
        undo-1  (assoc (commit file-id (uuid/next)) :undo-index 4)
        undo-2  (assoc (commit file-id (uuid/next)) :undo-index 3)
        head    (pcm/queue-entry [bad undo-1])
        pstate  (assoc (queued head) :buffer [undo-2])]
    (t/is (= 4 (:undo-index (pcm/rollback-plan pstate head {:commit-ids [(:id bad) (:id undo-1)]}))))
    (t/is (nil? (:undo-index (pcm/rollback-plan (queued (pcm/queue-entry [bad]))
                                                (pcm/queue-entry [bad])
                                                {:commit-ids [(:id bad)]}))))))

(t/deftest saved-commits-are-kept-from-the-first-one-a-pending-commit-shares-a-group-with
  (let [file-id   (uuid/next)
        other-id  (uuid/next)
        group     (uuid/next)
        shared    (assoc (commit file-id group)
                         :base-revn 4 :file-revn 4
                         :revision-tags #{:derived/reflow} :revision-undo-group nil)
        alone     (assoc (commit file-id (uuid/next)) :base-revn 5 :file-revn 5)
        pending   (commit file-id group)
        old       (commit file-id (uuid/next))
        elsewhere (commit other-id (uuid/next))
        entry     (pcm/queue-entry [shared alone])
        pstate    (pcm/keep-saved-commits {:queue #queue [] :index {} :buffer [pending]
                                           :saved [old elsewhere]}
                                          entry)]
    (t/is (= [(:id shared) (:id alone)] (mapv :id (:saved pstate)))
          "later commits of the file stay, earlier ones and other files go")
    (t/is (= file-id (:file-id (first (:saved pstate))))
          "a saved commit carries the file it was saved to")
    (t/is (= {:file-revn 4 :base-revn 4 :undo-group group
              :revision-tags #{:derived/reflow} :revision-undo-group nil}
             (select-keys (first (:saved pstate))
                          [:file-revn :base-revn :undo-group :revision-tags :revision-undo-group]))
          "the saved commit keeps its own provenance and the entry's send context")))

(t/deftest saved-commits-are-kept-through-the-groups-of-the-kept-ones
  (let [file-id (uuid/next)
        lib-id  (uuid/next)
        g       (uuid/next)
        h       (uuid/next)
        h1      (commit file-id h)
        a       (commit file-id g)
        b       (commit file-id h)
        x       (commit lib-id h)
        pending (commit file-id g)
        saved   (commit file-id (uuid/next))
        entry   (pcm/queue-entry [saved])]
    (t/testing "another file"
      (let [pstate (pcm/keep-saved-commits {:queue #queue [] :index {} :buffer [pending]
                                            :saved [a b x]}
                                           entry)]
        (t/is (= [(:id a) (:id b) (:id x) (:id saved)] (mapv :id (:saved pstate))))))
    (t/testing "the same file, saved earlier"
      (let [pstate (pcm/keep-saved-commits {:queue #queue [] :index {} :buffer [pending]
                                            :saved [h1 a b]}
                                           entry)]
        (t/is (= [(:id h1) (:id a) (:id b) (:id saved)] (mapv :id (:saved pstate))))))))

(t/deftest a-rollback-plan-compensates-the-saved-commits-of-the-groups-it-reaches
  (let [file-id (uuid/next)
        lib-id  (uuid/next)
        g       (uuid/next)
        h       (uuid/next)
        a       (commit file-id g)
        b       (commit file-id h)
        x       (commit lib-id h)
        bad     (commit file-id g)
        head    (pcm/queue-entry [bad])
        plan    (pcm/rollback-plan (assoc (queued head) :saved [a b x])
                                   head {:commit-ids [(:id bad)]})]
    (t/is (= [(:id a) (:id b) (:id x)] (mapv :id (:compensate plan))))))

(t/deftest a-rollback-plan-compensates-the-later-saved-commits-of-the-file
  (let [file-id  (uuid/next)
        other-id (uuid/next)
        group    (uuid/next)
        early    (assoc (commit file-id (uuid/next)) :file-id file-id)
        first-g  (assoc (commit file-id group) :file-id file-id)
        later    (assoc (commit file-id (uuid/next)) :file-id file-id)
        other-1  (assoc (commit other-id (uuid/next)) :file-id other-id)
        other-g  (assoc (commit other-id group) :file-id other-id)
        other-2  (assoc (commit other-id (uuid/next)) :file-id other-id)
        bad      (commit file-id group)
        head     (pcm/queue-entry [bad])
        pstate   (assoc (queued head) :saved [early first-g other-1 later other-g other-2])
        plan     (pcm/rollback-plan pstate head {:commit-ids [(:id bad)]})]
    (t/is (= [(:id first-g) (:id later) (:id other-g) (:id other-2)]
             (mapv :id (:compensate plan)))
          "a later commit of another group goes, one before the first does not")
    (t/is (not-any? #{(:id other-1)} (map :id (:compensate plan)))
          "another file is cut by group only")))

(t/deftest the-groups-of-the-extra-compensated-commits-revert-their-pending-commits
  (let [file-id  (uuid/next)
        lib-id   (uuid/next)
        group    (uuid/next)
        extra    (uuid/next)
        first-g  (assoc (commit file-id group) :file-id file-id)
        later    (assoc (commit file-id extra) :file-id file-id)
        bad      (commit file-id group)
        lib-1    (commit lib-id (uuid/next))
        linked   (commit lib-id extra)
        head     (pcm/queue-entry [bad])
        pstate   (assoc (queued head (pcm/queue-entry [lib-1 linked]))
                        :saved [first-g later])
        plan     (pcm/rollback-plan pstate head {:commit-ids [(:id bad)]})]
    (t/is (= [(:id first-g) (:id later)] (mapv :id (:compensate plan))))
    (t/is (= #{group extra} (:groups plan)))
    (t/is (= [(:id linked)] (mapv :id (get-in plan [:files lib-id :reverted]))))))

(t/deftest a-later-saved-commit-with-uncertain-undo-prevents-compensation
  (let [file-id (uuid/next)
        group   (uuid/next)
        first-g (commit file-id group)
        later   (assoc (commit file-id nil) :undo-uncertain true)
        bad     (commit file-id group)
        head    (pcm/queue-entry [bad])
        pstate  (assoc (queued head) :saved [first-g later])
        plan    (pcm/rollback-plan pstate head {:commit-ids [(:id bad)]})]
    (t/is (empty? (:compensate plan)))
    (t/is (= #{(:id first-g) (:id later)} (into #{} (map :id) (:kept-saved plan))))
    (t/is (= #{file-id} (:reconcile plan)))))

(t/deftest remote-changes-older-than-the-oldest-pending-commit-are-forgotten
  (let [file-id (uuid/next)
        pending (assoc (commit file-id nil) :remote-seq 2)
        pstate  {:queue #queue [] :index {} :buffer [pending]
                 :remote-changes {file-id [{:seq 1 :changes [:old]} {:seq 3 :changes [:new]}]}}]
    (t/is (= [{:seq 3 :changes [:new]}]
             (get-in (pcm/prune-remote-changes pstate file-id) [:remote-changes file-id])))
    (t/is (not (contains? (:remote-changes (pcm/prune-remote-changes (dissoc pstate :buffer) file-id))
                          file-id))
          "a file with nothing pending keeps no remote changes")))

(t/deftest a-release-plan-reverts-every-pending-commit-of-the-file-and-its-groups
  (let [file-id (uuid/next)
        lib-id  (uuid/next)
        group   (uuid/next)
        edit    (commit file-id (uuid/next))
        linked  (commit file-id group)
        lib     (commit lib-id group)
        pstate  (assoc (queued (pcm/queue-entry [edit linked]))
                       :buffer [lib])
        plan    (pcm/release-plan pstate file-id)]
    (t/is (= [(:id edit) (:id linked)] (mapv :id (get-in plan [:files file-id :reverted]))))
    (t/is (empty? (get-in plan [:files file-id :redo])))
    (t/is (= [(:id lib)] (mapv :id (get-in plan [:files lib-id :reverted])))
          "the rest of the undo group goes too")))

(t/deftest a-release-plan-compensates-the-later-saved-commits-of-other-groups
  (let [file-id (uuid/next)
        group   (uuid/next)
        saved-a (commit file-id group)
        saved-b (commit file-id (uuid/next))
        pending (commit file-id group)
        pstate  (assoc (queued (pcm/queue-entry [pending])) :saved [saved-a saved-b])
        plan    (pcm/release-plan pstate file-id)]
    (t/is (= [(:id saved-a) (:id saved-b)] (mapv :id (:compensate plan)))
          "a later saved commit of another group goes too")
    (t/is (= #{group (:undo-group saved-b)} (:groups plan)))))

(t/deftest a-release-plan-keeps-the-saved-commits-older-than-its-first-group
  (let [file-id (uuid/next)
        group   (uuid/next)
        older   (commit file-id (uuid/next))
        saved-a (commit file-id group)
        pending (commit file-id group)
        pstate  (assoc (queued (pcm/queue-entry [pending])) :saved [older saved-a])
        plan    (pcm/release-plan pstate file-id)]
    (t/is (= [(:id saved-a)] (mapv :id (:compensate plan))))
    (t/is (= #{group} (:groups plan)))))

(t/deftest rollback-targets-name-the-files-pages-and-page-shapes-of-the-reverted-changes
  (let [[f1 f2 p1 p2 p3 s1 s2 s3 s4 s5 c1 group] (repeatedly 12 uuid/next)
        plan {:files      {f1 {:reverted [{:undo-group group
                                           :redo-changes [{:type :add-obj :page-id p1 :id s1}
                                                          {:type :mov-objects :page-id p1 :shapes [s2 s3]}
                                                          {:type :mod-obj :component-id (uuid/next) :id s4}
                                                          {:type :mod-page :id p2}
                                                          {:type :set-comment-thread-position :page-id p1
                                                           :comment-thread-id c1}]}]}}
              :compensate [{:file-id f2 :redo-changes [{:type :del-obj :page-id p3 :id s5}]}]}]
    (t/is (= {:file-ids           #{f1 f2}
              :undo-groups        #{group}
              :page-ids           #{p1 p2 p3}
              :shape-ids          #{s1 s2 s3 s5}
              :comment-thread-ids #{c1}}
             (pcm/rollback-targets plan)))))
