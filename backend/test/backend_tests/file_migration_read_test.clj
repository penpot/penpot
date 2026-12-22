;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-migration-read-test
  "Persisting the migrations applied on read is an optimization of the read:
  the read already returns migrated data, so the write must never overwrite a
  row written after that read, and it must keep a single decoded copy of the
  file in the heap."
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.features :as cfeat]
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.migrations :as fmg]
   [app.common.files.revision-replay :as replay]
   [app.common.geom.rect :as grc]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.files :as thf]
   [app.common.time :as ct]
   [app.common.types.page :as ctp]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-migrations :as fmigr]
   [app.features.file-revisions :as frev]
   [app.features.file-snapshots :as fsnap]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.cond :as cond]
   [app.srepl.helpers :as h]
   [app.util.blob :as blob]
   [app.util.objects-map :as omap]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private migration-name
  "0031-migrate-stroke-width-token-attr")

(defn- create-file!
  []
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})]
    {:profile-id (:id profile)
     :file-id    (:id file)
     :page-id    (first (:pages (:data (bfc/get-file th/*system* (:id file)))))}))

(defn- force-migration!
  "Make the next read see a pending migration, the way the snapshot tests do:
  the version matches, so only a missing row triggers the migration."
  [file-id]
  (th/db-delete! :file-migration
                 {:file-id file-id
                  :name migration-name}))

(def ^:private flow-migration "0043-normalize-page-flows")

(defn- page-with-flow-list
  [page n]
  (let [ids     (vec (repeatedly n uuid/next))
        boards  (into {} (map (fn [id]
                                [id (cts/setup-shape {:id id :type :frame
                                                      :parent-id uuid/zero :frame-id uuid/zero})]))
                      ids)
        flows   (mapv (fn [index board-id]
                        {:id (uuid/next) :name (str "Flow " index) :starting-frame board-id})
                      (range n)
                      ids)]
    (-> page
        (update :objects merge boards)
        (assoc-in [:objects uuid/zero :shapes] ids)
        (assoc :flows flows))))

(defn- prepare-file-with-legacy-flows
  [invalid-second-page?]
  (let [{:keys [file-id page-id]} (create-file!)
        path      [:data :pages-index]
        second-id (uuid/next)
        file      (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        first-page (page-with-flow-list (get-in file (conj path page-id)) 9)
        second-page (cond-> (ctp/make-empty-page {:id second-id})
                      invalid-second-page?
                      (assoc :flows [{:id (uuid/next) :name "Missing board" :starting-frame (uuid/next)}]))
        file      (-> file
                      (update :features conj "fdata/pointer-map")
                      (update-in [:data :pages] conj second-id)
                      (assoc-in (conj path page-id) first-page)
                      (assoc-in (conj path second-id) second-page))]
    (db/tx-run! th/*system* #(bfc/update-file! % file))
    (th/db-delete! :file-migration {:file-id file-id :name flow-migration})
    {:id file-id :page-id page-id :second-id second-id}))

(defn- fragment-ids
  [file]
  (update-vals (get-in file [:data :pages-index]) pmap/get-id))

(t/deftest page-flow-migration-persists-order-and-keeps-the-healthy-fragment
  (let [{:keys [id page-id second-id]} (prepare-file-with-legacy-flows false)
        before     (bfc/get-file th/*system* id :migrate? false)
        original   (bfc/get-file th/*system* id :migrate? false :realize? true)
        flows-path [:data :pages-index page-id :flows]
        original-flows (get-in original flows-path)
        ids-before (fragment-ids before)
        _          (bfc/get-file th/*system* id)
        after      (bfc/get-file th/*system* id :migrate? false)
        persisted  (bfc/get-file th/*system* id :migrate? false :realize? true)
        ids-after  (fragment-ids after)]
    (t/is (not (contains? (:migrations before) flow-migration)))
    (t/is (contains? (:migrations after) flow-migration))
    (t/is (= original-flows (vec (vals (get-in persisted flows-path)))))
    (t/is (not= (get ids-before page-id) (get ids-after page-id)))
    (t/is (uuid? (get ids-before second-id)))
    (t/is (= (get ids-before second-id) (get ids-after second-id)))))

(t/deftest page-flow-migration-removes-invalid-flows-and-persists-valid-ones
  (let [{:keys [id page-id second-id]} (prepare-file-with-legacy-flows true)
        before (bfc/get-file th/*system* id :migrate? false)
        original (bfc/get-file th/*system* id :migrate? false :realize? true)
        _ (bfc/get-file th/*system* id)
        after (bfc/get-file th/*system* id :migrate? false)
        persisted (bfc/get-file th/*system* id :migrate? false :realize? true)
        path [:data :pages-index]]
    (t/is (not (contains? (:migrations before) flow-migration)))
    (t/is (contains? (:migrations after) flow-migration))
    (t/is (= (get-in original (conj path page-id :flows))
             (vec (vals (get-in persisted (conj path page-id :flows))))))
    (t/is (= {} (get-in persisted (conj path second-id :flows))))))

(defn- migrate-after-flow-deletion
  [delete-board?]
  (let [{:keys [file-id page-id]} (create-file!)
        path    [:data :pages-index page-id]
        file    (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        page    (page-with-flow-list (get-in file path) 1)
        [flow]  (:flows page)
        flow-id (:id flow)
        board   (:starting-frame flow)
        page    (-> page
                    (assoc :flows {flow-id flow})
                    (assoc-in [:options :flows] [flow]))
        file    (assoc-in file path page)
        changes (pcb/empty-changes nil page-id)
        changes (if delete-board?
                  (second (cls/generate-delete-shapes changes (:data file) page (:objects page) #{board} {}))
                  (-> changes (pcb/with-page page) (pcb/set-flow flow-id nil)))
        updated (thf/apply-changes file changes)]
    (db/tx-run! th/*system* #(bfc/update-file! % updated))
    (let [before (bfc/get-file th/*system* file-id :migrate? false :realize? true)
          page   (get-in before path)]
      (t/is (contains? (:migrations before) "legacy-55"))
      (t/is (contains? (:migrations before) flow-migration))
      (t/is (some? page))
      (t/is (not (contains? page :flows)))
      (t/is (= [flow] (get-in page [:options :flows])))
      (t/is (= (not delete-board?) (contains? (:objects page) board)))
      (th/db-delete! :file-migration {:file-id file-id :name flow-migration})
      (bfc/get-file th/*system* file-id)
      (let [persisted (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
        (t/is (= page (get-in persisted path)))
        (t/is (contains? (:migrations persisted) flow-migration))
        (t/is (contains? (:migrations persisted) "legacy-55"))))))

(t/deftest page-flow-migration-does-not-restore-the-last-deleted-flow
  (migrate-after-flow-deletion false))

(t/deftest page-flow-migration-does-not-block-open-after-the-flow-board-was-deleted
  (migrate-after-flow-deletion true))

(defn- file-data-row
  [file-id]
  (th/db-get :file-data {:file-id file-id :id file-id}))

(defn- prepare-stroke-token
  [{:keys [file-id page-id]}]
  (let [shape-id (uuid/next)
        path     [:data :pages-index page-id :objects]
        shape    (assoc (:obj (th/add-rect-change page-id shape-id))
                        :applied-tokens {:stroke-width "stroke.sizing"})]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (bfc/get-file cfg file-id :lock-for-update? true :realize? true)]
                    (bfc/update-file! cfg (-> file
                                              (assoc-in (conj path shape-id) shape)
                                              (update-in (conj path uuid/zero :shapes) conj shape-id))))))
    shape-id))

(def ^:private clear-paints "0013-clear-invalid-strokes-and-fills")

(defn- create-file-with-historical-paint
  [type path paint-attrs]
  (let [{:keys [file-id page-id] :as ids} (create-file!)
        other-id   (uuid/next)
        shape-id   (uuid/next)
        shape-path [:data :pages-index page-id :objects shape-id]
        shape      (cts/setup-shape {:type type :id shape-id :name "Paint"
                                     :parent-id uuid/zero :frame-id uuid/zero})
        changes    [{:type :add-page :id other-id :name "Untouched"}
                    (assoc (th/add-rect-change page-id shape-id) :obj shape)]]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (-> (bfc/get-file cfg file-id :lock-for-update? true :realize? true)
                                 (update :data cfc/process-changes changes)
                                 (update-in shape-path into paint-attrs)
                                 (update :features conj "fdata/pointer-map")
                                 (update :migrations disj clear-paints))]
                    (bfc/update-file! cfg file ::bfc/reset-migrations? true))))
    (let [stored     (bfc/get-file th/*system* file-id :migrate? false)
          before     (bfc/get-file th/*system* file-id :migrate? false :realize? true)
          paint-path (into shape-path path)
          historical (get-in before paint-path)]
      (t/is (= #{clear-paints} (set/difference fmg/available-migrations (:migrations before))))
      (t/is (sequential? historical))
      (t/is (not (vector? historical)))
      (t/is (every? pmap/pointer-map? (vals (get-in stored [:data :pages-index]))))
      (assoc ids :other-id other-id :shape-id shape-id :paint-path paint-path
             :before before :stored stored))))

(defn- get-page-fragment-id
  [file page-id]
  (pmap/get-id (get-in file [:data :pages-index page-id])))

(defn- get-revision-payloads
  [file-id expected-revns]
  (let [rows (->> (th/db-query :file-change {:file-id file-id :kind fchanges/revision-kind})
                  (filter #(pos? (:revn %)))
                  (sort-by :revn))]
    (t/is (= expected-revns (mapv :revn rows)))
    (mapv (fn [{:keys [id]}]
            (blob/decode (:data (th/db-get :file-data {:file-id file-id :id id :type "revision"}))))
          rows)))

(defn- assert-vectorized-fragment
  [{:keys [file-id page-id other-id paint-path before stored]} replayed expected]
  (let [main  (bfc/get-file th/*system* file-id :migrate? false)
        saved (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
    (t/is (= expected (get-in replayed paint-path) (get-in saved paint-path)))
    (t/is (vector? (get-in replayed paint-path)))
    (t/is (vector? (get-in saved paint-path)))
    (t/is (= (:data saved) (:data replayed)))
    (t/is (not (fmg/need-migration? saved)))
    (t/is (not= (get-page-fragment-id stored page-id) (get-page-fragment-id main page-id)))
    (t/is (= (get-page-fragment-id stored other-id) (get-page-fragment-id main other-id)))
    (let [original (fdata/realize th/*system* stored)]
      (t/is (not (vector? (get-in original paint-path))))
      (t/is (= (get-in before paint-path) (get-in original paint-path))))
    main))

(t/deftest reading-a-migration-persists-a-representation-only-stroke-repair
  (let [stroke {:stroke-color "#113355" :stroke-style :solid :stroke-width 2}
        {:keys [file-id before] :as fixture}
        (create-file-with-historical-paint :rect [:strokes] {:strokes (list stroke)})]
    (bfc/get-file th/*system* file-id)
    (let [[migration] (get-revision-payloads file-id [1])]
      (assert-vectorized-fragment fixture (replay/apply-revision before migration) [stroke]))))

(defn- create-file-with-historical-text-fill
  [fill]
  (create-file-with-historical-paint
   :text [:position-data 0 :fills]
   {:content {:type "root"
              :children [{:type "paragraph-set"
                          :children [{:type "paragraph" :children [{:text "Paint"}]}]}]}
    :position-data [{:text "Paint" :x 0 :y 0 :width 42 :height 12 :fills (list fill)}]}))

(defn- save-migrating-file
  [{:keys [profile-id file-id before]} changes]
  (binding [cf/flags (conj cf/flags :file-validation :file-schema-validation :auto-file-snapshot)]
    (th/command! {::th/type :update-file-v2
                  ::rpc/profile-id profile-id
                  :id file-id
                  :revn (:revn before)
                  :vern (:vern before)
                  :session-id (uuid/next)
                  :features cfeat/supported-features
                  :commits [(th/editor-commit changes (:revn before))]})))

(defn- get-fragment-ids
  [file-id]
  (into #{} (map :id) (th/db-query :file-data {:file-id file-id :type "fragment"})))

(t/deftest saving-a-migration-persists-a-representation-only-nested-fill-repair
  (let [fill     {:fill-color "#224466"}
        initial  (create-file-with-historical-text-fill fill)
        _        (th/db-update! :file {:revn 20} {:id (:file-id initial)})
        {:keys [file-id before stored paint-path] :as fixture}
        (update initial :before assoc :revn 20)
        fragments (get-fragment-ids file-id)
        new-page  (uuid/next)
        out       (save-migrating-file fixture [{:type :add-page :id new-page :name "Added"}])]
    (t/is (th/success? out))
    (t/is (nil? (get-in out [:result :rejected])))
    (t/is (= [22] (mapv :revn (get-in out [:result :written]))))
    (let [[migration edit] (get-revision-payloads file-id [21 22])
          migrated         (replay/apply-revision before migration)
          edited           (replay/apply-revision migrated edit)
          main             (assert-vectorized-fragment fixture edited [fill])
          snapshot-row     (th/db-get :file-change {:file-id file-id :revn 20 :kind fchanges/snapshot-kind}
                                      {::db/remove-deleted false})
          snapshot         (fsnap/get-snapshot th/*system* file-id (:id snapshot-row))
          snapshot-ids     (fdata/get-used-pointer-ids (:data snapshot))
          snapshot-paint   (get-in (fdata/realize th/*system* snapshot) paint-path)
          references       (into snapshot-ids (fdata/get-used-pointer-ids (:data main)))]
      (t/is (vector? (get-in migrated paint-path)))
      (t/is (some #{new-page} (get-in edited [:data :pages])))
      (t/is (= (fdata/get-used-pointer-ids (:data stored)) snapshot-ids))
      (t/is (= (get-in before paint-path) snapshot-paint))
      (t/is (not (vector? snapshot-paint)))
      (t/is (= (set/difference (get-fragment-ids file-id) fragments)
               (set/difference references fragments))))))

(t/deftest rejecting-a-migrating-save-does-not-write-fragments
  (let [{:keys [file-id page-id shape-id before stored paint-path] :as fixture}
        (create-file-with-historical-text-fill {:fill-color "#224466"})
        fragments (get-fragment-ids file-id)
        out       (save-migrating-file fixture [{:type :mov-objects :page-id page-id
                                                 :parent-id (uuid/next) :shapes [shape-id]}])
        main      (bfc/get-file th/*system* file-id :migrate? false)
        saved     (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
    (t/is (th/success? out))
    (t/is (= :invalid-move (get-in out [:result :rejected :error :code])))
    (t/is (empty? (get-in out [:result :written])))
    (t/is (= [0 0] (mapv :revn (th/db-query :file-change {:file-id file-id}))))
    (t/is (= fragments (get-fragment-ids file-id)))
    (t/is (= (fdata/get-used-pointer-ids (:data stored)) (fdata/get-used-pointer-ids (:data main))))
    (t/is (= (:revn before) (:revn saved)))
    (t/is (= (:data before) (:data saved)))
    (t/is (not (vector? (get-in saved paint-path))))
    (t/is (fmg/need-migration? saved))))

(defn- get-reattached-positions
  [file changes]
  (let [original (fdata/original-pointers
                  (:data (fdata/enable-pointer-map (assoc file :features #{}))))
        migrated (replay/apply-revision file {:commits [{:redo-changes changes}]})]
    (fdata/original-pointers (:data (fdata/reattach-after-migration original changes migrated)))))

(t/deftest a-component-object-write-excludes-only-the-components-fragment
  (let [page-id      (uuid/next)
        component-id (uuid/next)
        shape-id     (uuid/next)
        stroke       {:stroke-color "#113355" :stroke-style :solid :stroke-width 2}
        file         {:data {:pages-index {page-id {:objects {}}}
                             :components {component-id {:objects {shape-id {:strokes (list stroke)}}}}}}
        positions    (get-reattached-positions file [{:type :patch-entry :op :modify
                                                      :component-id component-id :id shape-id
                                                      :set {:strokes [stroke]}}])]
    (t/is (= #{page-id} (set (keys (:pages positions)))))
    (t/is (empty? (:root positions)))))

(t/deftest an-entry-replacement-excludes-only-its-page-fragment
  (let [page-id   (uuid/next)
        other-id  (uuid/next)
        shape-id  (uuid/next)
        file      {:data {:pages-index {page-id {:objects {shape-id {:shadow (list {})}}}
                                        other-id {:objects {}}}
                          :components {}}}
        changes   [{:type :patch-entry :page-id page-id :id shape-id :op :replace
                    :value {:shadow [{}]}}]
        positions (get-reattached-positions file changes)]
    (t/is (= #{other-id} (set (keys (:pages positions)))))
    (t/is (= #{:components} (set (keys (:root positions)))))))

(t/deftest replacing-a-section-excludes-all-its-prior-page-fragments
  (let [page-id   (uuid/next)
        other-id  (uuid/next)
        pages     {page-id {:objects {} :samples (list 1)} other-id {:objects {}}}
        file      {:data {:pages-index pages :components {}}}
        changes   [{:type :patch-data :sections {:pages-index :absent}}
                   {:type :patch-data :sections {:pages-index :map}}
                   {:type :patch-entry :section :pages-index :op :create :id page-id
                    :value (assoc (get pages page-id) :samples [1])}
                   {:type :patch-entry :section :pages-index :op :create :id other-id
                    :value (get pages other-id)}]
        positions (get-reattached-positions file changes)]
    (t/is (empty? (:pages positions)))
    (t/is (= #{:components} (set (keys (:root positions)))))))

(t/deftest changing-context-and-page-order-keeps-all-fragment-positions
  (let [page-a (uuid/next)
        page-b (uuid/next)
        file   {:data {:pages-index {page-a {:objects {}} page-b {:objects {}}}
                       :pages [page-a page-b] :components {}}}
        edits  [{:type :patch-data :set {:pages [page-b page-a]}
                 :sections {:pages-index :map :components :map}}
                {:type :patch-file-context :add-features ["fdata/pointer-map"]}]
        before (get-reattached-positions file [])
        after  (get-reattached-positions file edits)]
    (t/is (= #{page-a page-b} (set (keys (:pages before))) (set (keys (:pages after)))))
    (t/is (= #{:components} (set (keys (:root before))) (set (keys (:root after)))))))

(t/deftest numeric-era-shapes-replay-without-deriving-a-file-diff
  (let [{:keys [file-id page-id]} (create-file!)
        shape-id (uuid/next)
        path     [:data :pages-index page-id :objects shape-id]]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (bfc/get-file cfg file-id :lock-for-update? true :realize? true)
                        file (-> file
                                 (update :data cfc/process-changes [(th/add-rect-change page-id shape-id)])
                                 (update-in path #(-> (into {} %)
                                                      (update :selrect (partial into {}))
                                                      (dissoc :transform :transform-inverse)))
                                 (update :migrations disj "legacy-25" "legacy-26"))]
                    (bfc/update-file! cfg file ::bfc/reset-migrations? true))))
    (let [before  (bfc/get-file th/*system* file-id :migrate? false :realize? true)
          no-diff (fn [& _] (throw (ex-info "unexpected file diff" {})))
          after   (with-redefs [replay/derive-resolved no-diff replay/derive-changes no-diff]
                    (bfc/get-file th/*system* file-id :realize? true))
          row     (th/db-get :file-change {:file-id file-id :revn 1 :kind fchanges/revision-kind})
          payload (blob/decode (:data (th/db-get :file-data {:file-id file-id :id (:id row)})))
          result  (replay/apply-revision before payload)]
      (t/is (not (cts/shape? (get-in before path))))
      (t/is (cts/shape? (get-in result path)))
      (t/is (grc/rect? (get-in result (conj path :selrect))))
      (t/is (= [:patch-entry :patch-entry :patch-file-context]
               (mapv :type (get-in payload [:commits 0 :redo-changes]))))
      (t/is (= (:data after) (:data result)))
      (t/is (= (seq (:migrations after)) (seq (:migrations result)))))))

(t/deftest nil-object-tree-migration-persists-and-projects-the-complete-effect
  (let [{:keys [file-id page-id]} (create-file!)
        dangling "0035-fix-dangling-children"
        nil-key  "0036-clear-nil-keys-in-objects"
        path     [:data :pages-index page-id :objects]
        shape-id (uuid/next)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (-> (bfc/get-file cfg file-id :lock-for-update? true :realize? true)
                                 (update :data cfc/process-changes [(th/add-rect-change page-id shape-id)])
                                 (assoc-in (conj path nil) {:shapes [(uuid/next)]})
                                 (update :migrations disj dangling nil-key))]
                    (bfc/update-file! cfg file ::bfc/reset-migrations? true))))
    (let [before   (bfc/get-file th/*system* file-id :migrate? false :realize? true)
          after    (bfc/get-file th/*system* file-id :realize? true)
          row      (th/db-get :file-change {:file-id file-id :revn 1 :kind fchanges/revision-kind})
          blob-row (th/db-get :file-data {:file-id file-id :id (:id row)})
          bytes    (:data blob-row)
          metadata (db/decode-json-pgobject (:metadata blob-row))
          payload  (blob/decode bytes)
          redo     (get-in payload [:commits 0 :redo-changes])
          replayed (replay/apply-revision before payload)]
      (t/is (contains? (get-in before path) nil))
      (t/is (= [:patch-entry :patch-entry :patch-file-context] (mapv :type redo)))
      (t/is (nil? (:id (first redo))))
      (t/is (= [] (get-in (first redo) [(if (= :replace (:op (first redo))) :value :set) :shapes])))
      (t/is (= (:data after) (:data replayed) (:data (update-in before path dissoc nil))))
      (t/is (= (:vern before) (:replay-vern metadata)))
      (t/is (= redo (:changes (frev/decode-public-projection metadata bytes 1048576))))
      (t/is (nil? (frev/decode-public-projection {} bytes 1048576))))))

(t/deftest administrative-reset-after-migration-announces-both-effective-steps
  (let [{:keys [file-id page-id]} (create-file!)
        events    (atom [])
        _         (force-migration! file-id)
        before    (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        fix       (fn [file _]
                    (-> file
                        (update :migrations #(into (d/ordered-set) (reverse %)))
                        (assoc-in [:data :pages-index page-id :name] "Fixed")))
        apply-fix (fn [cfg]
                    (h/process-file! cfg file-id fix ::h/snapshot-label "Before repair")
                    (t/is (empty? @events)))]
    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
      (bfc/get-file th/*system* file-id :read-only? true)
      (t/is (empty? @events))
      (db/tx-run! th/*system* apply-fix)
      (db/tx-run! th/*system* h/process-file! file-id (fn [file _] file))
      (let [[migration repair] @events
            after      (bfc/get-file th/*system* file-id :migrate? false :realize? true)
            first-step (replay/apply-changes before (:changes migration))
            final-step (replay/apply-changes first-step (:changes repair))
            snapshot   (th/db-get :file-change {:file-id file-id :label "Before repair"}
                                  {::db/remove-deleted false})]
        (t/is (= [1 2] (mapv :revn @events)))
        (t/is (= 1 (:revn snapshot)))
        (t/is (true? (:repaired repair)))
        (t/is (= (:modified-at before) (:modified-at after)))
        (t/is (= (:data after) (:data final-step)))
        (t/is (= (seq (:migrations after)) (seq (:migrations final-step))
                 (reverse (:migrations first-step))))
        (doseq [[event step] [[migration first-step] [repair final-step]]]
          (let [row (th/db-get :file-change {:file-id file-id :revn (:revn event)
                                             :kind fchanges/revision-kind})]
            (t/is (= :file-change (:type event)))
            (t/is (= [(:id row)] (:revision-ids event)))
            (t/is (= (:changes event) (blob/decode (:changes row))))
            (t/is (= {:set {:revn (:revn event) :migrations (vec (:migrations step))}}
                     (:document-attrs event)))))))))

(t/deftest failed-administrative-repair-rolls-back-the-migration-and-its-announcement
  (let [{:keys [file-id]} (create-file!)
        events (atom [])]
    (force-migration! file-id)
    (with-redefs [mbus/pub! (fn [_ & args] (swap! events conj args))]
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"abort repair"
                              (db/tx-run! th/*system* h/process-file! file-id
                                          (fn [file _]
                                            (t/is (= 1 (:revn file)))
                                            (throw (ex-info "abort repair" {}))))))
      (t/is (empty? @events))
      (t/is (= [0 0] (mapv :revn (th/db-query :file-change {:file-id file-id}))))
      (t/is (= 0 (:revn (bfc/get-file th/*system* file-id :migrate? false)))))))

(t/deftest conditional-read-identifies-the-migrated-head
  (let [{:keys [profile-id file-id]} (create-file!)
        params {::th/type :get-file ::rpc/profile-id profile-id
                :id file-id :features cfeat/supported-features}
        etag   #(get-in (meta %) [:app.http/headers "etag"])]
    (binding [cond/*enabled* true]
      (let [old (with-redefs [fmg/available-migrations (disj fmg/available-migrations migration-name)]
                  (etag (:result (th/command! params))))]
        (force-migration! file-id)
        (let [file (:result (th/command! (assoc params ::cond/key old)))
              next (:result (th/command! (assoc params ::cond/key (etag file))))]
          (t/is (string? old))
          (t/is (not= old (etag file)))
          (t/is (= 1 (:revn file)))
          (t/is (not (contains? file :storage-object-id)))
          (t/is (= 304 (:yetti.response/status (next nil)))))))))

(t/deftest get-file-reads-content-and-migrations-from-the-same-state
  (let [{:keys [profile-id file-id page-id]} (create-file!)
        migration "0041-reset-out-of-range-geometry"
        shape-id  (uuid/random)
        path      [:data :pages-index page-id :objects shape-id]
        broken-x  1.0035795478641488E13
        params    {::th/type :get-file ::rpc/profile-id profile-id
                   :id file-id :features (disj cfeat/supported-features "fdata/pointer-map")}
        etag      #(get-in (meta %) [:app.http/headers "etag"])
        committed (atom nil)
        upserts   (atom 0)
        started?  (atom false)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (bfc/get-file cfg file-id :lock-for-update? true :realize? true)
                        file (-> file
                                 (update :data cfc/process-changes [(th/add-rect-change page-id shape-id)])
                                 (assoc-in (conj path :x) broken-x)
                                 (update :migrations disj migration))]
                    (bfc/update-file! cfg file ::bfc/reset-migrations? true))))

    (let [before (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
      (t/is (= broken-x (get-in before (conj path :x))))
      (t/is (not (contains? (:migrations before) migration)))

      (binding [cond/*enabled* true]
        (let [get-row db/get-with-sql
              upsert  fmigr/upsert-migrations!
              out     (with-redefs [db/get-with-sql
                                    (fn [conn [sql id :as query] & opts]
                                      (let [row (apply get-row conn query opts)]
                                        ;; The first SELECT has fetched its actual result.
                                        ;; Commit a migration on another connection before
                                        ;; the caller can use that result.
                                        (when (and (= id file-id)
                                                   (str/includes? sql "JOIN file_data")
                                                   (compare-and-set! started? false true))
                                          (reset! committed
                                                  (db/tx-run! th/*system*
                                                              (fn [{writer ::db/conn :as cfg}]
                                                                (t/is (not (identical? conn writer)))
                                                                (db/exec! writer ["SET LOCAL lock_timeout = '3s'"])
                                                                (bfc/get-file cfg file-id :realize? true)))))
                                        row))
                                    fmigr/upsert-migrations!
                                    (fn [cfg file]
                                      (swap! upserts inc)
                                      (upsert cfg file))]
                        (th/command! params))
              result  (:result out)
              fresh   (:result (th/command! params))]
          (t/is (nil? (:error out)))
          (t/is (= 0 (get-in @committed (conj path :x))) "the migration repaired the fixture")
          (t/is (= (:version before) (:version @committed)) "the migration is not a numeric version bump")
          (t/is (= (inc (:revn before)) (:revn @committed) (:revn result) (:revn fresh)))
          (t/is (= (get-in @committed (conj path :x))
                   (get-in result (conj path :x))
                   (get-in fresh (conj path :x))))
          (t/is (= (get-in fresh path) (get-in result path)))
          (t/is (d/ordered-set? (:migrations result)))
          (t/is (= (conj (vec (:migrations before)) migration)
                   (vec (:migrations @committed))
                   (vec (:migrations result))))
          (t/is (= [(:revn @committed)]
                   (->> (th/db-query :file-change {:file-id file-id :kind fchanges/revision-kind})
                        (keep #(when (pos? (:revn %)) (:revn %)))
                        vec)))
          (t/is (= 1 @upserts))
          (t/is (string? (etag result)))
          (t/is (= (etag fresh) (etag result)))
          (let [next (:result (th/command! (assoc params ::cond/key (etag result))))]
            (t/is (fn? next))
            (when (fn? next)
              (t/is (= 304 (:yetti.response/status (next nil)))))))))))

(t/deftest migration-of-a-shared-file-cannot-publish-a-partial-team-effect
  (let [{:keys [file-id]} (create-file!)
        events (atom [])]
    (force-migration! file-id)
    (th/db-update! :file {:is-shared true} {:id file-id})
    (with-redefs [mbus/pub! (fn [_ & {:keys [message topic]}]
                              (swap! events conj [topic message]))]
      (let [file      (bfc/get-file th/*system* file-id)
            [own lib] @events]
        (t/is (uuid? (:team-id file)))
        (t/is (= file-id (first own)))
        (t/is (replay/valid-resolved-projection? (:changes (second own))))
        (t/is (= [(:team-id file) {:type :library-revision :file-id file-id :revn 1 :vern 0}]
                 lib))))))

(t/deftest migration-publishes-only-its-committed-head
  (let [{:keys [file-id]} (create-file!)
        events (atom [])
        write  (fn [cfg]
                 (let [file (bfc/get-file cfg file-id)]
                   (t/is (empty? @events))
                   (t/is (= 1 (:revn file)))))]
    (force-migration! file-id)
    (with-redefs [mbus/pub! (fn [_ & {:keys [message topic]}]
                              (swap! events conj [topic message]))]
      (db/tx-run! (assoc th/*system* ::db/rollback true) write)
      (t/is (empty? @events))
      (t/is (= [0 0] (mapv :revn (th/db-query :file-change {:file-id file-id}))))
      (t/is (= 1 (count (th/db-query :file-data {:file-id file-id :type "revision"}))))
      (db/tx-run! th/*system* write)
      (bfc/get-file th/*system* file-id)
      (t/is (= [[file-id {:type :file-change :file-id file-id :revn 1 :vern 0
                          :origin :system :catch-up-verified true}]]
               (mapv (fn [[id event]] [id (dissoc event :revision-ids :changes :document-attrs)]) @events)))
      (t/is (replay/valid-resolved-projection? (get-in @events [0 1 :changes])))
      (get-revision-payloads file-id [1]))))

(defn- storage-object
  [id]
  (th/db-get :storage-object {:id id} {::db/remove-deleted false}))

(defn- save!
  "Run a real save request so the test exercises the same write path a client
  takes, not a hand-built row."
  [profile-id file-id revn changes]
  (th/command! {::th/type :update-file-v2
                ::rpc/profile-id profile-id
                :id file-id
                :session-id (uuid/random)
                :revn revn
                :vern 0
                :features (cfeat/get-enabled-features cf/flags)
                :commits [(th/editor-commit changes revn)]}))

(t/deftest migrate-on-read-does-not-overwrite-a-concurrent-save
  ;; A save commits after the read that saw the pending migration. The read
  ;; must decide again on the map it takes under the `file` row lock, so it
  ;; writes nothing: the save survives, `revn` never goes back (a client whose
  ;; revn is higher than the stored one cannot save again) and the object the
  ;; save left stays referenced instead of becoming a frozen orphan.
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [profile-id file-id page-id]} (create-file!)
          shape-id   (uuid/random)
          fired?     (atom false)
          replaced   (atom nil)
          saved-at   (atom nil)
          saved-revn (atom nil)
          lock       db/xact-lock!
          pending?   fmg/need-migration?]

      (force-migration! file-id)

      (with-redefs [db/xact-lock!
                    (fn [conn id]
                      ;; Fail promptly if the reader locked the row before probing it.
                      (when (= id file-id)
                        (db/exec! conn ["SET LOCAL lock_timeout = '3s'"]))
                      (lock conn id))

                    fmg/need-migration?
                    (fn [file]
                      (let [pending (pending? file)]
                        (when (and pending (= file-id (:id file))
                                   (compare-and-set! fired? false true))
                          ;; The reader has the stale row but no row lock.
                          ;; Commit a real save on another connection before the locked reread.
                          (let [out (save! profile-id file-id 0
                                           [(th/add-rect-change page-id shape-id)])]
                            (when-let [cause (:error out)]
                              (throw cause))
                            (t/is (= [2] (mapv :revn (get-in out [:result :written])))))

                          (let [row (th/db-get :file {:id file-id})]
                            (reset! replaced (:storage-object-id (file-data-row file-id)))
                            (reset! saved-revn (:revn row))
                            (reset! saved-at (:modified-at row)))

                          ;; Simulate Storage GC clearing the touch on a referenced object.
                          (th/db-update! :storage-object {:touched-at nil} {:id @replaced}))
                        pending))]

        (let [returned  (db/tx-run! th/*system*
                                    (fn [cfg] (bfc/get-file cfg file-id)))
              row       (th/db-get :file {:id file-id})
              persisted (db/tx-run! th/*system*
                                    (fn [cfg] (bfc/get-file cfg file-id
                                                            :migrate? false
                                                            :realize? true)))]

          (t/testing "the save survives the read"
            (t/is (= @saved-revn (:revn returned)))
            (t/is (= @saved-revn (:revn row)))
            (t/is (= @saved-at (:modified-at row)))
            (t/is (some? (get-in persisted [:data :pages-index page-id :objects shape-id]))))

          (t/testing "the read writes nothing and the file ends migrated"
            (t/is (not (fmg/need-migration? returned)))
            (t/is (uuid? @replaced))
            (t/is (= @replaced (:storage-object-id (file-data-row file-id))))
            (t/is (nil? (:touched-at (storage-object @replaced))))
            (t/is (seq (th/db-query :file-migration
                                    {:file-id file-id
                                     :name migration-name}))))

          (t/testing "the next save of the same client does not conflict"
            (let [out (save! profile-id file-id @saved-revn
                             [(th/add-rect-change page-id (uuid/random))])]
              (t/is (nil? (:error out))))))))))

(t/deftest migration-already-applied-by-another-reader-is-not-persisted
  ;; Two readers see the migration pending; the first to get the lock migrates
  ;; and persists. The second must re-check on its locked read and write
  ;; nothing (a second write would create another object for the same data).
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [file-id]} (create-file!)
          fired?  (atom false)
          pointer (atom nil)]

      (force-migration! file-id)

      (with-redefs [fmg/need-migration?
                    (let [orig fmg/need-migration?]
                      (fn [file]
                        (let [result (orig file)]
                          (when (and result (compare-and-set! fired? false true))
                            ;; The other reader wins the lock, migrates and
                            ;; persists before this one gets it.
                            (db/tx-run! th/*system*
                                        (fn [cfg] (bfc/get-file cfg file-id)))
                            (reset! pointer (:storage-object-id (file-data-row file-id))))
                          result)))]

        (db/tx-run! th/*system*
                    (fn [cfg] (bfc/get-file cfg file-id)))

        (t/testing "the reader that lost the race does not write"
          (t/is (uuid? @pointer))
          (t/is (= @pointer (:storage-object-id (file-data-row file-id)))))

        (t/testing "the file ends migrated"
          (t/is (seq (th/db-query :file-migration
                                  {:file-id file-id
                                   :name migration-name}))))))))

(t/deftest migration-read-loads-the-file-data-once
  ;; The probe decides with a row read without data, so the migration path
  ;; keeps a single decoded copy of the file in the heap (a large file can be
  ;; hundreds of MB and a second copy can exhaust it).
  (let [{:keys [file-id]} (create-file!)
        reads (atom 0)]

    (force-migration! file-id)

    (with-redefs [fdata/resolve-file-data
                  (let [orig fdata/resolve-file-data]
                    (fn [cfg file]
                      (when (= file-id (:id file))
                        (swap! reads inc))
                      (orig cfg file)))]

      (db/tx-run! th/*system*
                  (fn [cfg] (bfc/get-file cfg file-id)))

      (t/is (= 1 @reads)))))

(t/deftest realize-runs-once-per-read-path
  ;; `fdata/realize` is a full walk of the decoded data. The read owns it once
  ;; per path; the migration path pays it twice on purpose, once inside
  ;; `migrate-file` (the chain needs plain data) and once on its result.
  (let [{:keys [file-id]} (create-file!)
        calls (atom 0)
        read! (fn [opts]
                (reset! calls 0)
                (with-redefs [fdata/realize
                              (let [orig fdata/realize]
                                (fn [cfg file]
                                  (swap! calls inc)
                                  (orig cfg file)))]
                  (db/tx-run! th/*system*
                              (fn [cfg] (bfc/get-file cfg file-id opts)))))]
    (t/testing "a plain read realizes once"
      (read! {:realize? true})
      (t/is (= 1 @calls)))

    (t/testing "a read-only read realizes once"
      (read! {:realize? true :read-only? true})
      (t/is (= 1 @calls)))

    (t/testing "the migration path realizes twice"
      (force-migration! file-id)
      (read! {:realize? true})
      (t/is (= 2 @calls)))))

(t/deftest row-only-read-resolves-the-applied-migrations-on-demand
  ;; A row-only read resolves the applied migrations by default, because the
  ;; row can be completed later and the caller may need them; the explicit
  ;; opt-out leaves them out.
  (let [{:keys [file-id]} (create-file!)
        [with-migrations loaded-sql] (th/read-recording-sql
                                      #(bfc/get-file th/*system* file-id :load-data? false))
        [without skipped-sql]        (th/read-recording-sql
                                      #(bfc/get-file th/*system* file-id
                                                     :load-data? false :load-migrations? false))]
    (t/is (= [bfc/sql:get-file-without-data] loaded-sql))
    (t/is (= [bfc/sql:get-file-without-data] skipped-sql))
    (t/is (d/ordered-set? (:migrations with-migrations)))
    (t/is (not (contains? without :migrations)))))

(t/deftest loaded-empty-migration-registry-is-nil
  (let [{:keys [file-id]} (create-file!)]
    (th/db-delete! :file-migration {:file-id file-id})
    (let [file (bfc/get-file th/*system* file-id :load-data? false)]
      (t/is (contains? file :migrations))
      (t/is (nil? (:migrations file))))))

(t/deftest migrating-read-returns-the-pointer-it-persisted
  ;; The map a migrating read returns must carry the pointer of the row it
  ;; left: a caller that writes with it touches that object instead of the
  ;; replaced one. The storage GC freezes a referenced object, so a write
  ;; that misses it leaks the blob forever.
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [file-id]} (create-file!)]
      (force-migration! file-id)
      (let [file (db/tx-run! th/*system*
                             (fn [cfg] (bfc/get-file cfg file-id)))
            left (:storage-object-id (file-data-row file-id))]

        (t/testing "the read reports the pointer of the persisted row"
          (t/is (uuid? left))
          (t/is (= left (:storage-object-id file))))

        ;; Freeze the object while the row still references it, as the storage
        ;; GC does; the later write must touch it (see the concurrent-save
        ;; test for the same technique).
        (th/db-update! :storage-object {:touched-at nil} {:id left})

        (db/tx-run! th/*system*
                    (fn [cfg] (bfc/update-file! cfg file)))

        (let [row (file-data-row file-id)]
          (t/testing "the write replaces the row and touches the object it left"
            (t/is (not= left (:storage-object-id row)))
            (t/is (some? (:touched-at (storage-object left))))))))))

(t/deftest read-completes-with-a-single-row-read
  ;; The common read takes no row lock and decodes the data from that
  ;; statement without fetching it again.
  (let [{:keys [file-id page-id]} (create-file!)
        resolve-data              fdata/resolve-file-data
        resolutions               (atom 0)
        [file sqls]               (th/read-recording-sql
                                   #(with-redefs [fdata/resolve-file-data
                                                  (fn [cfg file]
                                                    (swap! resolutions inc)
                                                    (resolve-data cfg file))]
                                      (bfc/get-file th/*system* file-id)))]
    (t/is (= [bfc/sql:get-file] sqls))
    (t/is (= 1 @resolutions))
    (t/is (some? (get-in file [:data :pages-index page-id])))))

(t/deftest read-fetches-migrations-separately-only-after-writing
  (let [{:keys [file-id]} (create-file!)
        calls (atom 0)
        read! (fn []
                (reset! calls 0)
                (with-redefs [fmigr/resolve-applied-migrations
                              (let [orig fmigr/resolve-applied-migrations]
                                (fn [cfg file]
                                  (swap! calls inc)
                                  (orig cfg file)))]
                  (db/tx-run! th/*system*
                              (fn [cfg] (bfc/get-file cfg file-id)))))]

    (read!)
    (t/is (zero? @calls))

    (force-migration! file-id)
    (read!)
    (t/is (= 1 @calls))))

(t/deftest payload-read-can-omit-migration-ids
  (let [{:keys [file-id]} (create-file!)
        [file sqls] (th/read-recording-sql
                     #(bfc/get-file th/*system* file-id
                                    :migrate? false :load-migrations? false))]
    (t/is (some? (:data file)))
    (t/is (not (contains? file :migrations)))
    (t/is (= [(str bfc/sql:files-with-data " WHERE f.id = ?")] sqls))))

(t/deftest payload-read-preserves-the-applied-migration-order
  (let [{:keys [file-id]} (create-file!)]
    (th/db-delete! :file-migration {:file-id file-id})
    (th/db-insert! :file-migration {:file-id file-id :name "z" :created-at (ct/in-past "2h")})
    (th/db-insert! :file-migration {:file-id file-id :name "a" :created-at (ct/in-past "1h")})
    (let [file (bfc/get-file th/*system* file-id :migrate? false)]
      (t/is (set? (:migrations file)))
      (t/is (= ["z" "a"] (vec (:migrations file)))))))

(t/deftest payload-read-with-no-applied-migrations-returns-nil-migrations
  (let [{:keys [file-id]} (create-file!)]
    (th/db-delete! :file-migration {:file-id file-id})
    (let [file (bfc/get-file th/*system* file-id :migrate? false)]
      (t/is (contains? file :migrations))
      (t/is (nil? (:migrations file))))))

(t/deftest migration-read-rereads-the-row-under-lock
  ;; The first read decides; only when a migration is pending the row is read
  ;; again, and that second read takes the `file` row lock.
  (let [{:keys [file-id]} (create-file!)]
    (force-migration! file-id)
    (let [[_ sqls] (th/read-recording-sql
                    #(db/tx-run! th/*system*
                                 (fn [cfg] (bfc/get-file cfg file-id))))]
      (t/is (= [bfc/sql:get-file
                (str bfc/sql:get-minimal-file " FOR UPDATE of f")
                bfc/sql:get-file]
               sqls)))))

(defn- get-backend-pid
  [cfg]
  (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))

(t/deftest locked-read-gets-the-payload-committed-by-the-lock-holder
  ;; With READ COMMITTED, a SELECT that joins file_data and locks only file
  ;; can return the updated file row with the old payload from its snapshot.
  ;; Wait for PostgreSQL to confirm the reader is blocked before committing.
  (let [{:keys [file-id page-id]} (create-file!)
        reader-pid (promise)
        page-path  [:data :pages-index page-id :name]
        page-name  "Page from the committed writer"
        reader
        (db/tx-run!
         th/*system*
         (fn [cfg]
           (let [writer-pid (get-backend-pid cfg)
                 file       (bfc/get-file cfg file-id :lock-for-update? true :realize? true)]
             (bfc/update-file! cfg (assoc-in file page-path page-name) :revn 1)
             (let [reader (future
                            (db/tx-run! th/*system*
                                        (fn [cfg]
                                          (deliver reader-pid (get-backend-pid cfg))
                                          (bfc/get-file cfg file-id
                                                        :lock-for-update? true
                                                        :realize? true))))
                   pid    (deref reader-pid 10000 ::timeout)]
               (t/is (integer? pid))
               (when (integer? pid)
                 (let [deadline (+ (System/nanoTime) 10000000000)]
                   (t/is (loop []
                           (cond
                             (:blocked (db/exec-one! cfg
                                                     ["SELECT ?::integer = ANY(pg_blocking_pids(?::integer)) AS blocked"
                                                      writer-pid pid]))
                             true

                             (or (realized? reader) (> (System/nanoTime) deadline))
                             false

                             :else
                             (recur))))))
               reader))))
        file (deref reader 10000 ::timeout)]
    (t/is (= 1 (:revn file)))
    (t/is (= page-name (get-in file page-path)))))

(t/deftest locked-read-skips-the-payload-when-the-file-is-locked
  (let [{:keys [file-id]} (create-file!)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (bfc/get-file cfg file-id :lock-for-update? true)
                  (let [[file sqls] (th/read-recording-sql
                                     #(bfc/get-file th/*system* file-id
                                                    :lock-for-update? true
                                                    :skip-locked? true
                                                    :load-migrations? false))]
                    (t/is (nil? file))
                    (t/is (= [(str bfc/sql:get-minimal-file " FOR UPDATE of f SKIP LOCKED")]
                             sqls)))))))

(t/deftest already-locked-migration-does-not-reread-the-payload
  (let [{:keys [file-id]} (create-file!)]
    (force-migration! file-id)
    (let [[file sqls] (th/read-recording-sql
                       #(bfc/get-file th/*system* file-id :lock-for-update? true))]
      (t/is (contains? (:migrations file) migration-name))
      (t/is (= [(str bfc/sql:get-minimal-file " FOR UPDATE of f")
                bfc/sql:get-file]
               sqls)))))

(t/deftest an-unlocked-read-pairs-the-payload-with-its-applied-migrations
  (let [{:keys [file-id page-id] :as file} (create-file!)
        shape-id  (prepare-stroke-token file)
        path      [:data :pages-index page-id :objects shape-id :applied-tokens]
        get-row   db/get-with-sql
        fetched   (promise)
        committed (promise)]
    (force-migration! file-id)
    (let [before (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
      (t/is (= {:stroke-width "stroke.sizing"} (get-in before path)))
      (t/is (not (contains? (:migrations before) migration-name)))
      (with-redefs [db/get-with-sql
                    (fn [conn [sql id :as query] & opts]
                      (let [row (apply get-row conn query opts)]
                        (when (and (= sql bfc/sql:get-file)
                                   (= id file-id)
                                   (db/read-only? conn))
                          (deliver fetched true)
                          (when-not (deref committed 10000 nil)
                            (throw (ex-info "test did not commit the migration" {}))))
                        row))]
        (let [reader (future (bfc/get-file (assoc th/*system* ::db/read-only true)
                                           file-id :migrate? false :realize? true))
              writer (try
                       (t/is (true? (deref fetched 10000 nil)))
                       (bfc/get-file th/*system* file-id :realize? true)
                       (finally (deliver committed true)))
              result (deref reader 10000 ::timeout)]
          (t/is (= "stroke.sizing" (get-in writer (conj path :stroke-width-top))))
          (t/is (contains? (:migrations writer) migration-name))
          (t/is (= (:version before) (:version writer)))
          (t/is (= (inc (:revn before)) (:revn writer)))
          (t/is (= (:revn before) (:revn result)))
          (t/is (= (get-in before path) (get-in result path)))
          (t/is (= (:migrations before) (:migrations result))))))))

(t/deftest locked-payload-read-requires-an-active-transaction
  (let [{:keys [file-id]} (create-file!)]
    (t/is (thrown-with-msg? IllegalArgumentException #"active transaction"
                            (bfc/get-file th/*system* file-id
                                          :read-only? true
                                          :lock-for-update? true)))))

(t/deftest read-only-migration-never-writes
  ;; A read-only context migrates in memory: no lock, no row write and no
  ;; storage write. The pending migration stays pending.
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [file-id page-id]} (create-file!)
          pointer (:storage-object-id (file-data-row file-id))]

      (force-migration! file-id)

      (let [returned (db/tx-run! th/*system*
                                 (fn [cfg] (bfc/get-file cfg file-id :read-only? true)))]

        (t/testing "the read returns migrated, realized data"
          (t/is (not (pmap/pointer-map? (get-in returned [:data :pages-index page-id])))))

        (t/testing "nothing is persisted"
          (t/is (= pointer (:storage-object-id (file-data-row file-id))))
          (t/is (empty? (th/db-query :file-migration
                                     {:file-id file-id
                                      :name migration-name}))))))))

(t/deftest read-only-cfg-migration-never-writes
  ;; A cfg marked `::db/read-only` migrates in memory too: `db/tx-run!` opens
  ;; the transaction read-only, `get-file*` sees the connection read-only and
  ;; takes the no-persist branch. The config flag that fills this key is
  ;; legacy, but the key is set by hand (GC jobs, the REPL), so the read
  ;; must keep working under it.
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [file-id page-id]} (create-file!)
          pointer (:storage-object-id (file-data-row file-id))]

      (force-migration! file-id)

      (let [returned (db/tx-run! (assoc th/*system* ::db/read-only true)
                                 (fn [cfg] (bfc/get-file cfg file-id)))]

        (t/testing "the read returns migrated data"
          (t/is (not (pmap/pointer-map? (get-in returned [:data :pages-index page-id])))))

        (t/testing "nothing is persisted"
          (t/is (= pointer (:storage-object-id (file-data-row file-id))))
          (t/is (empty? (th/db-query :file-migration
                                     {:file-id file-id
                                      :name migration-name}))))))))

(t/deftest read-only-read-does-not-open-a-transaction
  ;; A read-only read takes no lock and writes nothing, so `get-file` runs it
  ;; on a plain connection instead of opening a transaction of its own. The
  ;; redefinition proves both directions: the same call without the option
  ;; does open one.
  (let [{:keys [file-id]} (create-file!)]
    (with-redefs [db/tx-run! (fn [& _]
                               (throw (ex-info "opened a transaction" {})))]
      (t/is (some? (bfc/get-file th/*system* file-id :read-only? true)))
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (bfc/get-file th/*system* file-id))))))
