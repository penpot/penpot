;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.persistence-replay-test
  (:require
   [app.common.files.changes :as cpc]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.persistence.commits :as pcm]
   [app.main.data.persistence.replay :as replay]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.persistence :as thp]
   [potok.v2.core :as ptk]))

(def ^:private migration "0031-migrate-stroke-width-token-attr")

(defn- fixture
  []
  (let [page (uuid/next)
        id   (uuid/next)]
    {:file-id (uuid/next)
     :base (uuid/next)
     :target {:type :mod-obj :page-id page :id id}
     :file {:data (thp/file-data page id "Original"
                                 :applied-tokens {:stroke-width "old"}
                                 :fills [])}
     :changes [{:type :patch-entry :op :modify :page-id page :id id
                :tokens {:remove [:stroke-width]
                         :set {:stroke-width-top "old" :stroke-width-left "old"
                               :stroke-width-bottom "old" :stroke-width-right "old"}}}
               {:type :patch-file-context :migrations [migration]}]}))

(defn- edit
  [{:keys [file-id file base target] :as ctx} redo undo]
  (let [commit (dch/commit {:file-id file-id :file-vern 0
                            :redo-changes [(assoc target :operations redo)]
                            :undo-changes [(assoc target :operations undo)]})
        state  {:files {file-id file}
                :persistence {:file-order {file-id {:base-id base}}}}
        after  (ptk/update commit state)
        saved  (volatile! nil)]
    (->> (ptk/watch commit after (rx/empty))
         (rx/filter dch/commit?)
         (rx/subs! #(vreset! saved @%)))
    (assoc ctx :commit (assoc @saved :remote-seq 0) :file (get-in after [:files file-id]))))

(defn- rename
  [ctx from to]
  (edit ctx [{:type :set :attr :name :val to}]
        [{:type :set-touched :touched nil} {:type :set :attr :name :val from}]))

(defn- safe?
  [{:keys [commit changes file base]}]
  (replay/safe-resolved-pending? (:data file) [commit] changes [] base))

(t/deftest a-queued-rename-and-buffered-fill-survive-the-stroke-migration
  (let [{:keys [file-id changes base] :as ctx} (rename (fixture) "Original" "Local")
        entry   (pcm/queue-entry [(:commit ctx)])
        fill    (edit ctx [{:type :patch-applied-tokens :set {:fill "Paint"}}
                           {:type :set :attr :fills :val [{:fill-color "#123456"}]}]
                      [{:type :set-touched :touched nil}
                       {:type :set :attr :fills :val []}
                       {:type :patch-applied-tokens :remove [:fill]}])
        pstate  {:queue [(:id entry)] :index {(:id entry) entry} :buffer [(:commit fill)]}
        pending (pcm/pending-commits pstate file-id 0)
        data    (get-in fill [:file :data])
        updated (cpc/process-file-changes (:file fill) changes :exact)]
    (t/is (safe? ctx))
    (t/is (replay/safe-resolved-pending? data pending changes [] base))
    (t/is (not (replay/safe-pending? data pending changes [] base)))
    (t/is (replay/safe-optimistic-undo? (:data updated) pending [{:seq 1 :changes changes}] base))
    (t/is (= (cpc/process-file-changes
              (cpc/process-file-changes (:file ctx) (:undo-changes (:commit ctx))) changes)
             (reduce #(cpc/process-file-changes %1 (:undo-changes %2)) updated (reverse pending))))))

(t/deftest a-wrong-inverse-is-not-proved-by-redo-restoring-the-visible-value
  (let [{:keys [commit base file] :as ctx} (rename (fixture) "Not original" "Local")]
    (t/is (not (safe? ctx)))
    (t/is (not (replay/safe-optimistic-undo? (:data file) [commit] [] base)))))

(t/deftest captured-proof-does-not-cover-a-replaced-inverse
  (let [{:keys [commit base file]} (rename (fixture) "Original" "Local")
        edited (assoc-in commit [:undo-changes 0 :operations 1 :val] "Different")]
    (t/is (not (replay/safe-optimistic-undo? (:data file) [edited] [] base)))))

(t/deftest a-copy-or-a-whole-touched-restore-cannot-use-the-leaf-shortcut
  (let [{:keys [target] :as ctx} (fixture)
        path [:file :data :pages-index (:page-id target) :objects (:id target) :shape-ref]]
    (t/is (not (safe? (rename (assoc-in ctx path (uuid/next)) "Original" "Local"))))
    (t/is (not (safe? (edit ctx [{:type :set :attr :name :val "Local"}]
                            [{:type :set :attr :name :val "Original"}
                             {:type :set-touched :touched #{:stroke-group}}]))))))

(t/deftest a-concrete-fill-must-not-lose-cached-token-values
  (let [{:keys [target] :as ctx} (fixture)
        path [:file :data :pages-index (:page-id target) :objects (:id target) :token-values]]
    (t/is (not (safe? (edit (assoc-in ctx path {:fill "#123456"})
                            [{:type :set :attr :fills :val [{:fill-color "#abcdef"}]}]
                            [{:type :set :attr :fills :val []}]))))))

(t/deftest independent-assignment-does-not-authorize-a-whole-token-map
  (let [ctx (fixture)]
    (t/is (safe? (edit ctx [{:type :patch-applied-tokens :set {:r1 "radius"}}]
                       [{:type :patch-applied-tokens :remove [:r1]}])))
    (t/is (not (safe? (edit ctx [{:type :set :attr :applied-tokens :val {:r1 "radius"}}]
                            [{:type :set :attr :applied-tokens :val {:stroke-width "old"}}]))))))

(t/deftest a-different-key-in-the-stroke-group-is-not-independent
  (t/is (not (safe? (edit (fixture) [{:type :patch-applied-tokens :set {:stroke-color "Ink"}}]
                          [{:type :patch-applied-tokens :remove [:stroke-color]}])))))

(t/deftest the-context-must-only-append-the-known-migration
  (let [ctx (rename (assoc-in (fixture) [:file :migrations] ["previous"]) "Original" "Local")]
    (t/is (safe? (assoc-in ctx [:changes 1 :migrations] ["previous" migration])))
    (t/is (not (safe? ctx)))
    (t/is (not (safe? (assoc-in ctx [:changes 1 :migrations] ["unknown" migration]))))
    (t/is (not (safe? (assoc-in ctx [:changes 1] {:type :patch-file-context :version 10}))))))

(t/deftest pending-proof-excludes-structural-effects-and-changed-bases
  (let [{:keys [commit] :as ctx} (rename (fixture) "Original" "Local")]
    (t/is (not (safe? (assoc-in ctx [:changes 0 :set] {:parent-id (uuid/next)}))))
    (t/is (not (safe? (assoc ctx :base (uuid/next)))))
    (t/is (not (safe? (assoc ctx :commit (assoc commit :compensation true)))))
    (t/is (not (safe? (assoc ctx :commit (assoc commit :undo-uncertain true)))))
    (t/is (replay/safe-resolved-pending? nil [] (:changes ctx) [] nil))))

(t/deftest a-whole-page-replacement-cannot-borrow-a-leaf-proof
  (let [{:keys [target file] :as ctx} (rename (fixture) "Original" "Local")
        page-id (:page-id target)
        page    (get-in file [:data :pages-index page-id])]
    (t/is (not (safe? (assoc ctx :changes [{:type :patch-entry :op :replace :section :pages-index
                                            :id page-id :value page}]))))))

(t/deftest a-later-local-edit-cannot-hide-a-conflicting-remote-step
  (let [{:keys [commit target base changes] :as ctx} (rename (fixture) "Original" "Local")
        later   (rename ctx "Local" "Final")
        pending [commit (assoc (:commit later) :remote-seq 2)]
        history [{:seq 1 :changes [(assoc target :operations [{:type :set :attr :name :val "Peer"}])]}]
        data    (get-in later [:file :data])]
    (t/is (replay/safe-optimistic-undo? data pending [] base))
    (t/is (not (replay/safe-optimistic-undo? data [commit] [] base)))
    (t/is (not (replay/safe-optimistic-undo? data pending history base)))
    (t/is (not (replay/safe-resolved-pending? data pending changes history base)))
    (t/is (replay/safe-resolved-pending? data [(last pending)] changes history base))))

(t/deftest rejection-removes-only-the-suffix-after-two-installed-rows
  (let [{:keys [file-id changes base target] :as ctx} (rename (fixture) "Original" "Kept")
        bad     (rename ctx "Kept" "Rejected")
        later   (rename bad "Rejected" "Buffered")
        second  [(merge (select-keys target [:page-id :id])
                        {:type :patch-entry :op :modify :set {:opacity 0.5}})]
        install #(-> % (cpc/process-file-changes changes :exact)
                     (cpc/process-file-changes second :exact))
        files   {file-id (install (:file later))}
        head    (pcm/queue-entry [(:commit ctx) (:commit bad)])
        history [{:seq 1 :changes changes} {:seq 2 :changes second}]
        pstate  {:queue #queue [(:id head)] :index {(:id head) head}
                 :buffer [(:commit later)]
                 :file-order {file-id {:base-id base}}
                 :remote-changes {file-id history}}
        reject  {:commit-ids [(:id (:commit bad))] :files files}
        plan    (pcm/rollback-plan pstate head reject)
        local   (get-in plan [:files file-id])
        cleaned (pcm/without-rolled-back pstate head plan)
        result  (ptk/update (dch/rebase-commits file-id local) {:files files})]
    (t/is (empty? (:reconcile plan)))
    (t/is (= (mapv (comp :id :commit) [bad later]) (mapv :id (:undo local))))
    (t/is (= [] (:remote-steps local)))
    (t/is (= [] (:redo local)))
    (t/is (= (install (:file ctx)) (get-in result [:files file-id])))
    (t/is (= [(:id head)] (mapv :id (pcm/pending-commits cleaned file-id 0))))
    (t/is (= history (get-in cleaned [:remote-changes file-id])))
    (t/is (= #{file-id}
             (:reconcile (pcm/rollback-plan (assoc-in pstate [:file-order file-id :base-id] (uuid/next))
                                            head reject))))))
