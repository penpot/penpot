;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.rpc-file-catch-up-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.features :as cfeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.migrations :as fmg]
   [app.common.files.revision-replay :as replay]
   [app.common.schema :as sm]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as tokens]
   [app.common.types.tokens-status :as status]
   [app.common.types.typography :as typography]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-revisions :as frev]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files-update :as files-update]
   [app.srepl.helpers :as h]
   [app.srepl.procs.media-refs :as media-refs]
   [app.storage :as sto]
   [app.storage.impl :as-alias stimpl]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.datafy :refer [datafy]]
   [clojure.test :as t]
   [promesa.exec.csp :as sp])
  (:import
   java.util.Base64
   java.util.Random))

(defn- with-catch-up
  [next]
  (binding [cf/flags (conj cf/flags :file-catch-up)]
    (next)))

(defn- clear-branch-base
  [file-id]
  (th/db-update! :file-branch {:replay-base-revn nil :replay-base-vern nil}
                 {:file-id file-id :id uuid/zero}))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset with-catch-up)

(defn- create-file
  [& {:keys [custom-project] :as options}]
  (let [profile    (th/create-profile* 1)
        project-id (if custom-project
                     (:id (th/create-project* 1 {:profile-id (:id profile)
                                                 :team-id (:default-team-id profile)}))
                     (:default-project-id profile))
        file       (th/create-file* 1 (merge {:profile-id (:id profile) :project-id project-id}
                                             (dissoc options :custom-project)))]
    {:profile-id (:id profile)
     :project-id project-id
     :file-id (:id file)
     :page-id (first (get-in file [:data :pages]))
     :shape-id (uuid/next)
     :session-id (uuid/next)}))

(defn- save-commits
  [{:keys [file-id profile-id session-id vern response-request] :or {vern 0}} revn commits]
  (th/command! (with-meta {::th/type :update-file-v2
                           ::rpc/profile-id profile-id
                           :id file-id
                           :session-id session-id
                           :features cfeat/supported-features
                           :revn revn
                           :vern vern
                           :commits commits}
                 {:app.http/request response-request})))

(defn- save
  [ctx revn changes]
  (save-commits ctx revn [(th/editor-commit changes revn)]))

(defn- rename-shape
  [{:keys [page-id shape-id]} name]
  [{:type :mod-obj :page-id page-id :id shape-id
    :operations [{:type :set :attr :name :val name}]}])

(defn- add-shape
  [{:keys [shape-id page-id] :as ctx}]
  (let [out (save ctx 0 [(th/add-rect-change page-id shape-id)])]
    (t/is (= 1 (-> out :result :written peek :revn)))))

(defn- get-file
  [{:keys [file-id profile-id]}]
  (let [out (th/command! {::th/type :get-file
                          ::rpc/profile-id profile-id
                          :id file-id})]
    (t/is (nil? (:error out)))
    (:result out)))

(defn- catch-up-params
  [{:keys [file-id profile-id]} since options]
  (merge {::th/type :get-file-changes
          ::rpc/profile-id profile-id
          :file-id file-id
          :since since
          :vern 0}
         options))

(defn- catch-up
  [ctx since & {:as options}]
  (th/command! (catch-up-params ctx since options)))

(defn- save-rename
  [ctx revn name]
  (let [out (save ctx revn (rename-shape ctx name))]
    (t/is (= (inc revn) (-> out :result :written peek :revn)))
    (-> out :result :written first :id)))

(defn- write-historical-redo
  [file-id id submitted]
  (let [where   {:file-id file-id :id id}
        payload (-> (th/db-get :file-data where) :data blob/decode)]
    (th/db-update! :file-data {:data (blob/encode
                                      {:commits (mapv #(assoc %1 :redo-changes %2)
                                                      (:source-commits payload) submitted)})}
                   where)
    (th/db-exec! ["UPDATE file_data SET metadata = NULL WHERE file_id = ? AND id = ?" file-id id])))

(defn- save-raw-rename
  [{:keys [file-id] :as ctx} revn name]
  (let [id (save-rename ctx revn name)]
    (write-historical-redo file-id id [(rename-shape ctx name)])
    id))

(defn- save-marked-rename
  "Build a historical raw proof for reader compatibility tests."
  [{:keys [file-id vern] :or {vern 0} :as ctx} revn name]
  (let [id (save-raw-rename ctx revn name)]
    (th/mark-revision-for-catch-up file-id id vern)
    id))

(defn- rename-effect
  [{:keys [page-id shape-id]} name]
  [{:type :patch-entry :page-id page-id :id shape-id :op :modify :set {:name name}}])

(defn- persist-step
  "Exercise preparation in isolation without publication."
  [{:keys [file-id]} transform tag & opts]
  (db/tx-run! th/*system*
              (fn [cfg]
                (let [before (bfc/get-file cfg file-id :lock-for-update? true :migrate? false :realize? true)
                      step   (apply frev/prepare-transition before (transform before) tag opts)]
                  (fdata/with-tracked-pointers cfg
                    (bfc/update-file! cfg (:file step)))
                  (frev/insert-revision cfg (:row step))
                  (:row step)))))

(defn- repair-name
  [{:keys [page-id] :as ctx} value]
  (persist-step ctx #(assoc-in % [:data :pages-index page-id :name] value)
                :derived/repair))

(defn- get-range
  [ctx since & {:as options}]
  (th/command-raw! (catch-up-params ctx since options)))

(defn- unavailable
  [head vern reason]
  {:head head :vern vern :status :unavailable :reason reason})

(defn- available-range
  [{:keys [file-id]} head vern through rows]
  {:head head :vern vern :through through :rows rows
   :head-modified-at (:modified-at (th/db-get :file {:id file-id}))})

(defn- unexpected-content-read
  [& _]
  (throw (AssertionError. "Unexpected payload read")))

(defn- get-branch-base
  [{:keys [file-id]}]
  ((juxt :replay-base-revn :replay-base-vern)
   (th/db-get :file-branch {:file-id file-id :id uuid/zero})))

(defn- remove-initial-base
  [file-id]
  (th/delete-initial-file-base file-id)
  (clear-branch-base file-id))

(t/deftest first-certified-save-on-a-legacy-file-anchors-only-its-result
  (let [{:keys [file-id] :as ctx} (create-file)]
    (add-shape ctx)
    (remove-initial-base file-id)
    (t/is (= (unavailable 1 0 :base-mismatch) (get-range ctx 1)))
    (let [id       (save-rename ctx 1 "After opening")
          row      (th/db-get :file-change {:file-id file-id :id id})
          snapshot (th/db-get :file-change {:file-id file-id :id (:base-source-change-id row)})
          base     (get-file ctx)]
      (t/is (= [2 0] (get-branch-base ctx)))
      (t/is (= [fchanges/snapshot-kind 2] ((juxt :kind :revn) snapshot)))
      (t/is (= (unavailable 2 0 :base-mismatch) (get-range ctx 1)))
      (t/is (= (available-range ctx 2 0 2 []) (get-range ctx 2)))
      (let [next-id (save-rename ctx 2 "After adoption")
            [delta] (:rows (get-range ctx 2))]
        (t/is (= next-id (:id delta)))
        (t/is (= (:data (get-file ctx))
                 (:data (cpc/process-file-changes base (:changes delta) :exact))))))))

(t/deftest a-pure-no-op-does-not-anchor-a-legacy-opening
  (let [{:keys [file-id] :as ctx} (create-file)
        snapshot-ids #(into #{} (map :id) (th/db-query :file-change {:file-id file-id :kind fchanges/snapshot-kind}))]
    (add-shape ctx)
    (save-rename ctx 1 "Same name")
    (remove-initial-base file-id)
    (let [before (snapshot-ids)]
      (t/is (true? (get-in (save ctx 2 (rename-shape ctx "Same name"))
                           [:result :accepted-no-effect])))
      (t/is (= [nil nil] (get-branch-base ctx)))
      (t/is (= (unavailable 2 0 :base-mismatch) (get-range ctx 2)))
      (t/is (= before (snapshot-ids))))))

(t/deftest an-administrative-transition-replays-from-the-existing-branch-base
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        _    (add-shape ctx)
        base (get-file ctx)]
    (db/tx-run! th/*system* h/process-file! file-id
                (fn [file _] (assoc-in file [:data :pages-index page-id :name] "Renamed")))
    (let [range (get-range ctx (:revn base))]
      (t/is (= [0 0] (get-branch-base ctx)))
      (t/is (= [:system] (mapv :origin (:rows range))))
      (t/is (= (:data (get-file ctx))
               (:data (cpc/process-file-changes base (get-in range [:rows 0 :changes]) :exact)))))))

(t/deftest an-administrative-transition-without-a-base-does-not-create-one
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        _      (remove-initial-base file-id)
        before (get-file ctx)]
    (db/tx-run! th/*system* h/process-file! file-id
                (fn [file _] (assoc-in file [:data :pages-index page-id :name] "Renamed")))
    (let [row     (th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                           :revn 1 :kind fchanges/revision-kind})
          payload (-> (th/db-get :file-data {:file-id file-id :id (:id row)}) :data blob/decode)]
      (t/is (= (:data (get-file ctx)) (:data (replay/apply-revision before payload))))
      (t/is (= [nil nil] (get-branch-base ctx)))
      (t/is (empty? (th/db-query :file-change {:file-id file-id :kind fchanges/snapshot-kind})))
      (t/is (= (unavailable 1 0 :base-mismatch) (get-range ctx 0))))))

(t/deftest a-persisted-media-repair-receipt-is-delivered-with-later-editor-history
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        before (get-file ctx)
        _      (db/tx-run! th/*system* media-refs/fix-media-refs {:id file-id})
        row    (th/db-get :file-change {:file-id file-id :revn 2 :kind fchanges/revision-kind})
        stored (th/db-get :file-data {:file-id file-id :id (:id row)})
        base   (get-file ctx)
        patch  [{:type :patch-file-context :migrations (vec (:migrations base))}]
        redo   (get-in (blob/decode (:data stored)) [:commits 0 :redo-changes])]
    (t/is (= 2 (:revn base)))
    (t/is (contains? (:migrations base) "internal/procs/media-refs"))
    (t/is (= patch redo (some-> (:changes row) blob/decode)))
    (t/is (= {:origin "system" :replay-vern 0 :repaired true} (fdata/decode-metadata (:metadata stored))))
    (t/is (= [0 0] (get-branch-base ctx)))
    (let [first-read (get-range ctx 1)
          id         (save-rename ctx 2 "Edited after media repair")
          after      (get-file ctx)
          rows       (:rows (get-range ctx 1))
          played     #(reduce (fn [file row] (cpc/process-file-changes file (:changes row) :exact)) before %)
          fields     (juxt :data :version :features (comp vec :migrations))]
      (t/is (= {:head 2 :vern 0 :through 2 :head-modified-at (:modified-at base)
                :rows [{:id (:id row) :revn 2 :origin :system :repaired true :changes patch}]}
               first-read))
      (t/is (= [(:id row) id] (mapv :id rows)))
      (t/is (= (fields base) (fields (played (:rows first-read)))))
      (t/is (= (fields after) (fields (played rows)))))))

(t/deftest a-persisted-migration-leaves-adoption-to-the-next-effective-edit
  (let [{:keys [file-id page-id shape-id] :as ctx} (create-file)
        path [:data :pages-index page-id :objects shape-id :name]
        _    (add-shape ctx)
        _    (remove-initial-base file-id)
        _    (th/db-update! :file {:version (dec fmg/version)} {:id file-id})
        old  (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        base (get-file ctx)
        row  (th/db-get :file-change {:file-id file-id :revn 2 :kind fchanges/revision-kind})
        payload (-> (th/db-get :file-data {:file-id file-id :id (:id row)}) :data blob/decode)]
    (t/is (= 2 (:revn base)))
    (t/is (= (:version base) (:version (replay/apply-revision old payload))))
    (t/is (= [nil nil] (get-branch-base ctx)))
    (t/is (empty? (th/db-query :file-change {:file-id file-id :kind fchanges/snapshot-kind})))
    (t/is (= (unavailable 2 0 :base-mismatch) (get-range ctx 2)))
    (save-rename ctx 2 "After migration")
    (t/is (= [3 0] (get-branch-base ctx)))
    (t/is (= (unavailable 3 0 :base-mismatch) (get-range ctx 2)))
    (let [adopted (get-file ctx)
          _       (save-rename ctx 3 "After adoption")
          range   (get-range ctx 3)]
      (t/is (= [4] (mapv :revn (:rows range))))
      (t/is (= "After adoption"
               (get-in (cpc/process-file-changes adopted (get-in range [:rows 0 :changes]) :exact) path))))))

(t/deftest expected-next-revision-is-a-precondition-not-a-payload-read
  (let [{:keys [file-id] :as ctx} (create-file)
        _   (add-shape ctx)
        id  (save-rename ctx 1 "Adjacent")
        _   (save-rename ctx 2 "Later")
        head-time (:modified-at (th/db-get :file {:id file-id}))]
    (th/db-update! :file-data {:data (byte-array [0])} {:id id :file-id file-id})
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  fdata/get-offloaded-revision-bytes unexpected-content-read
                  frev/decode-public-projection unexpected-content-read]
      (t/is (= {:head 3 :vern 0 :through 1 :head-modified-at head-time :rows []}
               (get-range ctx 1 :until 1 :expected-next-revision-id id))))
    (t/is (= {:head 3 :vern 0 :status :unavailable :reason :head-behind}
             (get-range ctx 2 :until 3 :expected-next-revision-id id)))
    (t/is (= {:head 3 :vern 0 :status :unavailable :reason :base-mismatch}
             (get-range ctx 1 :until 1 :expected-next-revision-id (uuid/next))))))

(t/deftest a-revision-with-scalar-metadata-requires-full-reload
  (let [{:keys [file-id] :as ctx} (create-file)
        row (repair-name ctx "Migrated")]
    (th/db-exec! ["UPDATE file_data SET metadata = '\"scalar\"'::jsonb WHERE file_id = ? AND id = ?"
                  file-id (:id row)])
    (t/is (= (unavailable 1 0 :history-unavailable) (get-range ctx 0)))))

(defn- json-request
  []
  (assoc (th/make-dummy-request :headers {"accept" "application/transit+json"})
         :query-params {:_fmt "json"}))

(defn- get-json-range
  [ctx since]
  (th/command-raw! (with-meta (catch-up-params ctx since {}) {:app.http/request (json-request)})))

(defn- read-migrating-file
  [{:keys [file-id] :as ctx}]
  (let [bus    (::mbus/msgbus th/*system*)
        events (sp/chan :buf 4 :xf (filter #(= 2 (:revn %))))
        ack    (sp/chan :buf 1)]
    (try
      (mbus/subscribe-confirmed bus file-id events ack)
      (t/is (true? (first (sp/alts! [ack (sp/timeout-chan 2000)]))))
      (do
        (get-file ctx)
        (first (sp/alts! [events (sp/timeout-chan 2000)])))
      (finally
        (sp/close! events)
        (mbus/purge! bus [events])))))

(t/deftest recovers-a-migration-on-an-actual-pre-migration-opening
  (let [{:keys [file-id page-id shape-id] :as ctx} (create-file)
        migration "0031-migrate-stroke-width-token-attr"
        path      [:data :pages-index page-id :objects shape-id :applied-tokens]
        initial   {:stroke-width "small" :stroke-width-top "large"}
        _         (save ctx 0 [(assoc-in (th/add-rect-change page-id shape-id) [:obj :applied-tokens] initial)])
        other     "0032-fix-children-not-in-parent"
        _         (th/db-delete! :file-migration {:file-id file-id :name migration})
        _         (th/db-delete! :file-migration {:file-id file-id :name other})
        ;; The last existing registration sorts after the appended rows.
        ;; A registry union is not proof of the resulting database order.
        last-id   (last fmg/available-migrations)
        _         (th/db-update! :file-migration {:created-at (ct/in-future {:days 1})}
                                 {:file-id file-id :name last-id})
        base      (with-redefs [fmg/available-migrations (disj fmg/available-migrations migration other)]
                    (get-file ctx))
        _         (t/is (= (unavailable 1 0 :base-mismatch) (get-range ctx 1)))
        event     (read-migrating-file ctx)
        stored    (th/db-get :file-change {:file-id file-id :revn 2 :kind fchanges/revision-kind})
        payload   (th/db-get :file-data {:file-id file-id :id (:id stored)})
        after     (get-file ctx)
        out       (get-range ctx 1)
        changes   (:changes event)
        wire      (transit/decode-str (transit/encode-str (:rows out)))
        applied   (cpc/process-file-changes base (:changes (first wire)) :exact)
        replayed  (replay/apply-revision base (blob/decode (:data payload)))]
    (t/is (= 1 (:revn base)))
    (t/is (= initial (get-in base path)))
    (t/is (= 2 (:revn after)))
    (t/is (= {:stroke-width-top "large" :stroke-width-left "small"
              :stroke-width-right "small" :stroke-width-bottom "small"} (get-in after path)))
    (t/is (= [:patch-entry :patch-file-context] (mapv :type changes)))
    (t/is (= {:type :file-change :file-id file-id :topic file-id :revn 2 :vern 0
              :origin :system :revision-ids [(:id stored)]
              :catch-up-verified true :changes changes
              :document-attrs {:set {:revn 2 :migrations (vec (:migrations after))}}}
             event))
    (t/is (= changes (blob/decode (:changes stored))
             (get-in (blob/decode (:data payload)) [:commits 0 :redo-changes])))
    (t/is (= {:origin "system" :replay-vern 0}
             (fdata/decode-metadata (:metadata payload))))
    (t/is (nil? (:session-id stored)))
    (t/is (nil? (:profile-id stored)))
    (t/is (= (available-range ctx 2 0 2 [{:id (:id stored) :revn 2 :origin :system :changes changes}]) out))
    (t/is (= "no-store" (get-in (meta out) [:app.http/headers "cache-control"])))
    (t/is (patches/same-data? (:data after) (:data applied)))
    (t/is (patches/same-data? (:data after) (:data replayed)))
    (t/is (= (seq (:migrations after)) (seq (:migrations applied)) (seq (:migrations replayed))))
    (t/is (= [migration other last-id] (take-last 3 (:migrations after))))))

(t/deftest migration-on-read-persists-emitted-redo-without-a-file-diff
  (let [{:keys [file-id page-id shape-id] :as ctx} (create-file)
        migration "0031-migrate-stroke-width-token-attr"
        path      [:data :pages-index page-id :objects shape-id :applied-tokens]
        _         (save ctx 0 [(assoc-in (th/add-rect-change page-id shape-id)
                                         [:obj :applied-tokens] {:stroke-width "old"})])
        _         (th/db-delete! :file-migration {:file-id file-id :name migration})
        before    (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        no-diff   (fn [& _] (throw (ex-info "unexpected file diff" {})))
        after     (with-redefs [replay/derive-changes no-diff replay/derive-resolved no-diff]
                    (bfc/get-file th/*system* file-id :realize? true))
        row       (th/db-get :file-change {:file-id file-id :revn 2 :kind fchanges/revision-kind})
        payload   (blob/decode (:data (th/db-get :file-data {:file-id file-id :id (:id row)})))
        result    (replay/apply-revision before payload)]
    (t/is (= 2 (:revn after)))
    (t/is (= 1 (count (:commits payload))))
    (t/is (= [:patch-entry :patch-file-context] (mapv :type (get-in payload [:commits 0 :redo-changes]))))
    (t/is (= "old" (get-in after (conj path :stroke-width-top))))
    (t/is (= (:data after) (:data result)))
    (t/is (= (seq (:migrations after)) (seq (:migrations result))))))

(t/deftest offline-token-repair-keeps-the-ordered-library-and-untouched-fragments
  (do
    (let [{:keys [file-id] :as ctx} (create-file :is-shared true)
          get-ids #(fdata/get-used-pointer-ids (:data (bfc/get-file th/*system* file-id)))
          ids     (get-ids)
          base    (get-file ctx)
          ms      (inst-ms (ct/now))
          dark    (tokens/make-token-set :name "Dark" :modified-at (ct/inst ms))
          light   (tokens/make-token-set :name "Light" :modified-at (ct/inst (inc ms)))
          library (-> (tokens/make-tokens-lib) (tokens/add-set light) (tokens/add-set dark))
          fix     (fn [file _] (assoc-in file [:data :tokens-lib] library))]
      (t/is (seq ids))
      (db/tx-run! (dissoc th/*system* ::mbus/msgbus) h/process-file! file-id fix)
      (let [after  (get-file ctx)
            row    (first (:rows (get-range ctx 0)))
            wire   (transit/decode-str (transit/encode-str (:changes row)))
            stored (th/db-get :file-data {:file-id file-id :id (:id row)})
            replay (replay/apply-revision base (blob/decode (:data stored)))]
        (t/is (= ids (get-ids)))
        (t/is (= {:origin :system :library-change true :repaired true :revn 1}
                 (dissoc row :id :changes)))
        (t/is (= [:patch-data] (mapv :type wire)))
        (doseq [file [after replay (cpc/process-file-changes base wire :exact)]]
          (let [lib (get-in file [:data :tokens-lib])]
            (t/is (= ["Light" "Dark"] (tokens/get-set-names lib)))
            (t/is (= [(inc ms) ms] (mapv (comp inst-ms tokens/get-modified-at) (tokens/get-sets lib))))))))))

(t/deftest migrating-post-publishes-the-effective-registration-order-before-the-edit
  (do
    (let [{:keys [file-id page-id shape-id session-id] :as ctx} (create-file)
          migration "0031-migrate-stroke-width-token-attr"
          other     "0040-repair-collapsed-layout-children"
          last-id   (last fmg/available-migrations)
          _         (save ctx 0 [(assoc-in (th/add-rect-change page-id shape-id)
                                           [:obj :applied-tokens] {:stroke-width "old"})])
          _         (th/db-delete! :file-migration {:file-id file-id :name migration})
          _         (th/db-delete! :file-migration {:file-id file-id :name other})
          _         (th/db-update! :file-migration {:created-at (ct/in-future {:days 1})}
                                   {:file-id file-id :name last-id})
          _         (th/db-update! :file {:modified-at (ct/inst 1000) :has-media-trimmed true} {:id file-id})
          base      (with-redefs [fmg/available-migrations (disj fmg/available-migrations migration other)]
                      (fdata/realize-objects th/*system* (get-file ctx)))
          events    (atom [])
          edit      (rename-shape ctx "After")
          no-diff   (fn [& _] (throw (ex-info "unexpected file diff" {})))
          saved     (with-redefs [replay/derive-changes no-diff
                                  replay/derive-resolved no-diff
                                  mbus/pub! (fn [_ & {:keys [message]}]
                                              (swap! events conj (transit/decode-str (transit/encode-str message))))]
                      (:result (save ctx 1 edit)))
          [step own] @events
          after     (bfc/get-file th/*system* file-id :migrate? false :realize? true)
          row       (fn [n] (th/db-get :file-change {:file-id file-id :revn n :kind fchanges/revision-kind}))
          step-id   (:id (row 2))
          edit-id   (:id (row 3))
          history   (fn [id] (blob/decode (:data (th/db-get :file-data {:file-id file-id :id id}))))
          replayed  (reduce replay/apply-revision base (map history [step-id edit-id]))
          range     (get-range ctx 1 :until 2 :expected-next-revision-id edit-id)]
      (t/is (= {:revn 2 :vern 0
                :written [{:id edit-id :revn 3 :kind :edit}]
                :recovery {:mode :catch-up :since 1 :until 2 :required [{:revn 2 :id step-id}]}}
               saved))
      (t/is (= [[:file-change 2 [step-id] :system nil] [:file-change 3 [edit-id] nil session-id]]
               (mapv (juxt :type :revn :revision-ids :origin :session-id) @events)))
      (t/is (every? :catch-up-verified @events))
      (t/is (= {:set {:revn 2 :migrations (vec (:migrations after))}} (:document-attrs step)))
      (t/is (= {:set {:revn 3 :modified-at (:modified-at after) :has-media-trimmed false}}
               (:document-attrs own)))
      (t/is (= (available-range ctx 3 0 2 (:rows range)) range))
      (t/is (= 1 (count (:rows range))))
      (t/is (= [:patch-entry :patch-file-context] (mapv :type (:changes step))))
      (t/is (= (:changes step) (some-> (row 2) :changes blob/decode) (get-in range [:rows 0 :changes])))
      (t/is (= (rename-effect ctx "After") (:changes own) (blob/decode (:changes (row 3)))))
      (t/is (= [migration other last-id] (take-last 3 (:migrations after))))
      (t/is (= (vec (:migrations after)) (vec (:migrations replayed))))
      (t/is (patches/same-data? (:data after) (:data replayed)))
      (t/is (= (:rows range) (take 1 (:rows (get-json-range ctx 1))))))))

(t/deftest mixed-recovery-keeps-effects-without-returning-the-adjacent-edit
  (do
    (let [{:keys [session-id] :as ctx} (create-file)
          _      (add-shape ctx)
          base   (get-file ctx)
          prior  (save-rename ctx 1 "Before repair")
          row    (persist-step ctx #(assoc-in % [:data :options :base-font-size] "17")
                               :derived/repair :library-change true)
          after  (get-file ctx)
          edit   (save ctx 1 (rename-shape ctx "Own"))
          own-id (get-in edit [:result :written 0 :id])
          out    (get-range ctx 1 :until 3 :expected-next-revision-id own-id)
          mismatch (unavailable 4 0 :base-mismatch)]
      (t/is (= {:mode :catch-up :since 1 :until 3 :required [{:id prior :revn 2} {:id (:id row) :revn 3}]}
               (get-in edit [:result :recovery])))
      (t/is (= (available-range ctx 4 0 3
                                [{:id prior :revn 2 :session-id session-id :changes (rename-effect ctx "Before repair")}
                                 {:id (:id row) :revn 3 :origin :system
                                  :changes (:redo-changes row) :repaired true :library-change true}])
               out))
      (t/is (patches/same-data? (:data after)
                                (:data (reduce #(cpc/process-file-changes %1 (:changes %2) :exact)
                                               base (:rows out)))))
      (t/is (= (:rows out) (take 2 (:rows (get-json-range ctx 1)))))
      (t/is (= mismatch (get-range ctx 1 :until 3 :expected-next-revision-id (uuid/next))))
      (t/is (= (available-range ctx 4 0 3 [])
               (get-range ctx 3 :until 3 :expected-next-revision-id own-id)))
      (t/is (= mismatch (get-range ctx 3 :until 3 :expected-next-revision-id (uuid/next))))
      (t/is (= {:mode :catch-up :since 2 :until 4 :required [{:id (:id row) :revn 3} {:id own-id :revn 4}]}
               (get-in (save (assoc ctx :response-request (json-request)) 2 (rename-shape ctx "JSON client"))
                       [:result :recovery]))))))

(t/deftest exact-mixed-redo-can-certify-a-clock-independent-page-rename
  (let [{:keys [page-id] :as ctx} (create-file)
        before (get-file ctx)
        with-title {:type :mod-page :id page-id :name "Repaired title"}
        with-size  {:type :patch-data :set {:options (assoc (get-in before [:data :options]) :base-font-size "18")}}
        changes [with-title with-size]
        row     (persist-step ctx #(-> %
                                       (assoc-in [:data :pages-index page-id :name] (:name with-title))
                                       (assoc-in [:data :options :base-font-size] "18"))
                              :derived/repair :emitted-content changes)
        transit (get-range ctx 0)
        json    (get-json-range ctx 0)]
    (t/is (= 0 (:replay-vern row)))
    (t/is (= transit json))
    (t/is (= changes (get-in transit [:rows 0 :changes])))
    (t/is (= (:data (get-file ctx))
             (:data (cpc/process-file-changes before changes :exact))))))

(t/deftest migrating-post-captures-the-edit-generated-token-clock-once
  (do
    (let [{:keys [file-id] :as ctx} (create-file)
          migration (last fmg/available-migrations)
          _         (th/db-delete! :file-migration {:file-id file-id :name migration})
          base      (with-redefs [fmg/available-migrations (disj fmg/available-migrations migration)]
                      (get-file ctx))
          set-id    (uuid/next)
          redo      [{:type :set-token-set :id set-id :attrs {:id set-id :name "Brand"}}
                     {:type :set-tokens-status :set-ids #{set-id} :theme-ids #{}}]
          events    (atom [])
          result    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
                      (:result (save ctx 0 redo)))
          edit-id   (get-in result [:written 0 :id])
          step-id   (get-in @events [0 :revision-ids 0])
          through   (get-range ctx 0 :until 1 :expected-next-revision-id edit-id)
          actual    (get-file ctx)
          apply-row (fn [file row]
                      (cpc/process-file-changes file (transit/decode-str (transit/encode-str (:changes row))) :exact))
          timestamp #(some-> % :data :tokens-lib tokens/get-sets first tokens/get-modified-at inst-ms)]
      (t/is (= [{:id edit-id :revn 2 :kind :edit}] (:written result)))
      (t/is (= {:mode :catch-up :since 0 :until 1 :required [{:id step-id :revn 1}]} (:recovery result)))
      (t/is (= (available-range ctx 2 0 1 (:rows through)) through))
      (t/is (= :replace-edit (get-in result [:repair :position])))
      (t/is (= [:patch-data] (mapv :type (get-in result [:repair :changes]))))
      (t/is (int? (timestamp actual)))
      (when-let [effective (:repair result)]
        (let [payload (blob/decode (:data (th/db-get :file-data {:file-id file-id :id edit-id})))
              author  (reduce apply-row base (conj (:rows through) effective))
              peer    (reduce apply-row base @events)
              history (replay/apply-revision (apply-row base (first @events)) payload)]
          (t/is (= (transit/encode-str (:changes effective))
                   (transit/encode-str (get-in payload [:commits 0 :redo-changes]))))
          (t/is (= (timestamp actual) (timestamp author) (timestamp peer) (timestamp history)))
          (t/is (patches/same-data? (:data actual) (:data author)))
          (t/is (patches/same-data? (:data actual) (:data peer)))
          (t/is (patches/same-data? (:data actual) (:data history))))))))

(t/deftest offloaded-system-repair-fetches-the-live-payload-with-a-bound
  (let [{:keys [file-id] :as ctx} (create-file)
        row     (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                  (repair-name ctx "Outside PostgreSQL"))
        where   {:file-id file-id :id (:id row)}
        payload (th/db-get :file-data where)
        missing (unavailable 1 0 :history-unavailable)]
    (t/is (= "storage" (:backend payload)))
    (t/is (uuid? (:storage-object-id payload)))
    (with-redefs [fdata/resolve-file-data (fn [& _] (throw (AssertionError. "Unbounded payload read")))
                  sto/get-object-bytes (fn [& _] (throw (AssertionError. "Unbounded Storage read")))]
      (th/db-update! :file-change {:changes nil} where)
      (t/is (= (:redo-changes row) (-> (get-range ctx 0) :rows first :changes)
               (-> (get-json-range ctx 0) :rows first :changes)))
      (th/db-update! :storage-object {:deleted-at (ct/now)} {:id (:storage-object-id payload)})
      (t/is (= missing (get-range ctx 0))))))

(t/deftest system-repair-obeys-gates-and-boundary
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (repair-name ctx "Changed")
        mismatch (unavailable 1 0 :base-mismatch)]
    (binding [cf/flags (disj cf/flags :file-catch-up)]
      (t/is (= (unavailable 1 0 :disabled) (get-range ctx 0))))
    (t/is (= [1] (mapv :revn (:rows (get-json-range ctx 0)))))
    (t/is (= mismatch (get-range ctx 0 :vern 1)))
    (clear-branch-base file-id)
    (t/is (= mismatch (get-range ctx 0)))))

(t/deftest system-origin-must-be-proven-before-redo-transfer
  (let [{:keys [file-id] :as ctx} (create-file)
        row    (repair-name ctx "Changed")
        where  {:file-id file-id :id (:id row)}
        reload (unavailable 1 0 :history-unavailable)]
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (th/db-update! :file-change {:session-id (uuid/next)} where)
      (t/is (= reload (get-range ctx 0)))
      (th/db-update! :file-change {:session-id nil} where)
      (th/db-exec! ["UPDATE file_data SET metadata = metadata - 'origin' WHERE file_id = ? AND id = ?"
                    file-id (:id row)])
      (t/is (= reload (get-range ctx 0))))))

(t/deftest unproven-or-incompatible-rows-prevent-transfer
  (let [{:keys [file-id] :as ctx} (create-file)
        row    (repair-name ctx "Changed")
        where  {:file-id file-id :id (:id row)}
        reload (unavailable 1 0 :history-unavailable)]
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (th/db-update! :file-change {:version (inc fmg/version)} where)
      (t/is (= reload (get-range ctx 0)))
      (th/db-update! :file-change {:version fmg/version} where)
      (th/db-exec! ["UPDATE file_data SET metadata = metadata || '{\"replay-vern\":1}'::jsonb
                      WHERE file_id = ? AND id = ?" file-id (:id row)])
      (t/is (= reload (get-range ctx 0)))
      (th/db-exec! ["UPDATE file_data SET metadata = metadata - 'replay-vern' WHERE file_id = ? AND id = ?"
                    file-id (:id row)])
      (t/is (= reload (get-range ctx 0))))))

(t/deftest decode-and-validate-the-complete-versioned-vector
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (repair-name ctx "First")
        row    (repair-name ctx "Second")
        where  {:file-id file-id :id (:id row)}
        reload (unavailable 2 0 :history-unavailable)
        change (first (:redo-changes row))
        replace (fn [redo]
                  (th/db-update! :file-data
                                 {:data (blob/encode {:commits (assoc-in (:commits row) [0 :redo-changes] redo)})}
                                 where))]
    (t/is (= [1 2] (mapv :revn (:rows (get-range ctx 0)))))
    (th/db-update! :file-change {:changes (blob/encode [{:type :unknown}])} where)
    (t/is (= [1 2] (mapv :revn (:rows (get-range ctx 0)))))
    (replace [change {:type :unknown}])
    (t/is (= reload (get-range ctx 0)))
    (replace [change {:type :patch-file-context :version (inc fmg/version)}])
    (t/is (= reload (get-range ctx 0)))
    (replace [change {:type :add-color :color {:id (uuid/next) :name "Unproved clock" :color "#112233"}}])
    (t/is (= reload (get-range ctx 0) (get-json-range ctx 0)))
    (replace (rename-shape ctx "Not resolved"))
    (t/is (= reload (get-range ctx 0)))
    (th/db-update! :file-data {:data (byte-array [0 99 0 0 0 0])} where)
    (t/is (= reload (get-range ctx 0)))))

(t/deftest a-retired-format-marker-cannot-certify-a-revision
  (let [{:keys [file-id] :as ctx} (create-file)
        row (repair-name ctx "Historical")]
    (th/db-exec! ["UPDATE file_data SET metadata = metadata || '{\"changes-version\":1}'::jsonb
                   WHERE file_id = ? AND id = ?" file-id (:id row)])
    (t/is (= (unavailable 1 0 :history-unavailable) (get-range ctx 0) (get-json-range ctx 0)))))

(t/deftest an-exact-redo-does-not-publish-editor-validation-markers
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        row     (repair-name ctx "Resolved")
        where   {:file-id file-id :id (:id row)}
        changes (:redo-changes row)
        marker  {:type :validate-shapes :page-id page-id :shape-ids [] :context "test"}
        payload {:commits (update-in (:commits row) [0 :redo-changes] #(into [marker] %))}]
    (th/db-update! :file-data {:data (blob/encode payload)} where)
    (t/is (= changes (-> (get-range ctx 0) :rows first :changes)))))

(defn- check-nonpublic-payload
  [with-payload]
  (let [{:keys [file-id] :as ctx} (create-file)
        row     (repair-name ctx "Certified")
        payload (with-payload {:commits (:commits row)})]
    (th/db-update! :file-data {:data (blob/encode payload)} {:file-id file-id :id (:id row)})
    (t/is (= (unavailable 1 0 :history-unavailable) (get-range ctx 0)))))

(t/deftest an-empty-canonical-redo-does-not-certify-replay
  (check-nonpublic-payload #(assoc-in % [:commits 0 :redo-changes] [])))

(t/deftest a-retired-canonical-redo-does-not-certify-replay
  (check-nonpublic-payload #(assoc-in % [:commits 0 :redo-changes]
                                      [{:type :revision/context :version fmg/version}])))

(t/deftest a-replacement-does-not-prove-replay-even-with-certified-looking-commits
  (check-nonpublic-payload #(assoc % :replacement {:vern 0 :file-media-ids #{}})))

(t/deftest expired-system-predecessor-keeps-its-save-identity
  (let [{:keys [file-id] :as ctx} (create-file)
        now    (ct/inst (inst-ms (ct/now)))
        cutoff (ct/minus now (ct/duration "24h"))]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (add-shape ctx)
      (let [row   (repair-name ctx "Changed")
            where {:file-id file-id :id (:id row)}]
        (th/db-update! :file-change {:created-at cutoff} where)
        (t/is (= [(:id row)] (mapv :id (:rows (get-range ctx 1)))))
        (th/db-update! :file-change {:created-at (ct/minus cutoff 1)} where)
        (t/is (= (unavailable 2 0 :history-unavailable) (get-range ctx 1)))
        (do
          (let [out (save ctx 1 (rename-shape ctx "After expiry"))]
            (t/is (= {:mode :reload :since 1 :until 2 :required [{:id (:id row) :revn 2}]}
                     (get-in out [:result :recovery])))))))))

(t/deftest losing-access-blocks-versioned-recovery
  (let [{:keys [profile-id project-id] :as ctx} (create-file :custom-project true)
        _ (get-file ctx)
        _ (repair-name ctx "Private")]
    (t/is (= [1] (mapv :revn (:rows (get-range ctx 0)))))
    (t/is (th/success? (th/command! {::th/type :delete-project ::rpc/profile-id profile-id :id project-id})))
    (t/is (th/ex-of-type? (:error (catch-up ctx 0)) :not-found))))

(t/deftest both-formats-preserve-ordinary-reads-and-permissions
  (let [ctx     (create-file)
        other   (assoc ctx :profile-id (:id (th/create-profile* 2)))
        current (available-range ctx 0 0 0 [])]
    (t/is (= current (:result (catch-up ctx 0))))
    (t/is (= current (get-json-range ctx 0)))
    (t/is (th/ex-of-code? (:error (catch-up ctx 0 :changes-version 1)) :params-validation))
    (t/is (th/ex-of-type? (:error (catch-up other 0)) :not-found))))

(t/deftest invalid-historical-redo-is-not-readable-but-does-not-affect-adjacent-metadata
  (let [{:keys [file-id page-id shape-id] :as ctx} (create-file)
        _       (add-shape ctx)
        _       (save-marked-rename ctx 1 "First")
        id      (save-marked-rename ctx 2 "Second")
        invalid (conj (rename-shape ctx "Second")
                      {:type :mod-obj :id shape-id :page-id page-id
                       :operations [{:type :patch-applied-tokens :remove [:fill]}]})
        reload  (unavailable 3 0 :history-unavailable)
        where   {:file-id file-id :id id}
        payload (-> (th/db-get :file-data where) :data blob/decode)]
    ;; Simulate inconsistent storage, not a new proof.
    (th/db-update! :file-data {:data (blob/encode (assoc-in payload [:commits 0 :redo-changes] invalid))}
                   where)
    (t/is (= reload (:result (catch-up ctx 1))))
    (t/is (= [2] (mapv :revn (:rows (get-range ctx 1 :until 2 :expected-next-revision-id id)))))
    (t/is (= reload (get-json-range ctx 1)))))

(t/deftest conflicting-reader-markers-prevent-legacy-transfer
  (let [{:keys [file-id] :as ctx} (create-file)
        _   (add-shape ctx)
        id  (save-marked-rename ctx 1 "New name")]
    (th/db-exec! ["UPDATE file_data SET metadata = metadata || '{\"changes-version\":1}'::jsonb
                    WHERE file_id = ? AND id = ?" file-id id])
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (t/is (= (unavailable 2 0 :history-unavailable) (:result (catch-up ctx 1)))))))

(t/deftest legacy-proof-cannot-cover-a-system-origin-or-a-second-epoch-marker
  (let [{:keys [file-id] :as ctx} (create-file)
        _  (add-shape ctx)
        id (save-marked-rename ctx 1 "New name")]
    (th/db-exec! ["UPDATE file_data SET metadata = metadata || '{\"origin\":\"system\",\"replay-vern\":1}'::jsonb
                    WHERE file_id = ? AND id = ?" file-id id])
    (t/is (= (unavailable 2 0 :history-unavailable) (:result (catch-up ctx 1))))
    (t/is (= {:mode :reload} (get-in (save ctx 1 (rename-shape ctx "Later")) [:result :recovery])))))

(t/deftest missing-reader-metadata-cannot-downgrade-a-versioned-predecessor
  (let [{:keys [file-id page-id shape-id] :as ctx} (create-file)
        _      (add-shape ctx)
        patch  {:type :mod-obj :page-id page-id :id shape-id
                :operations [{:type :patch-applied-tokens :set {:fill "brand.primary"}}]}
        saved  (binding [cf/flags (disj cf/flags :file-catch-up)]
                 (save ctx 1 [patch]))
        id     (get-in saved [:result :written 0 :id])]
    (write-historical-redo file-id id [[patch]])
    (t/is (uuid? id))
    (t/is (= (unavailable 2 0 :history-unavailable) (get-range ctx 1)))
    (th/db-exec! ["UPDATE file_data SET type = 'legacy-revision', metadata = NULL, data = ?
                    WHERE file_id = ? AND id = ?" (blob/encode [patch]) file-id id])
    (t/is (= {:mode :reload} (get-in (save ctx 1 (rename-shape ctx "Legacy")) [:result :recovery])))))

(t/deftest a-mixed-range-rejects-an-incompatible-ordinary-revision
  (let [{:keys [file-id] :as ctx} (create-file)
        _  (add-shape ctx)
        id (save-rename ctx 1 "Rename")]
    (repair-name ctx "Repair")
    (th/db-update! :file-change {:version (inc fmg/version)} {:file-id file-id :id id})
    (t/is (= (unavailable 3 0 :history-unavailable) (get-range ctx 1)))))

(t/deftest a-replay-certificate-cannot-contradict-the-stored-vern
  (let [{:keys [file-id] :as ctx} (create-file)
        _  (add-shape ctx)
        id (save-rename ctx 1 "New name")]
    (t/is (= [id] (mapv :id (:rows (get-range ctx 1)))))
    (th/db-update! :file-change {:vern -1} {:file-id file-id :id id})
    (t/is (= (unavailable 2 0 :history-unavailable) (get-range ctx 1)))
    (t/is (= {:mode :reload} (get-in (save ctx 1 (rename-shape ctx "After mismatch"))
                                     [:result :recovery])))))

(t/deftest replays-exactly-the-file-data-at-through
  (let [ctx   (create-file)
        _     (add-shape ctx)
        base  (get-file ctx)
        redo  (rename-shape ctx "Renamed")
        id    (save-marked-rename ctx 1 "Renamed")
        after (get-file ctx)
        later (save ctx 2 (rename-shape ctx "Later"))
        out   (th/command-raw! (catch-up-params ctx 1 {:until 2}))]
    (t/is (= 3 (-> later :result :written peek :revn)))
    (t/is (= (available-range ctx 3 0 2 [{:id id :revn 2 :session-id (:session-id ctx) :changes redo}])
             out))
    (t/is (= (:data after)
             (reduce #(cpc/process-changes %1 (:changes %2)) (:data base) (:rows out))))
    (t/is (= "no-store" (get-in (meta out) [:app.http/headers "cache-control"])))))

(t/deftest checks-only-the-exact-adjacent-identity
  (let [ctx     (create-file)
        _       (add-shape ctx)
        _       (save-marked-rename ctx 1 "Remote")
        own-id  (save-marked-rename ctx 2 "Own")
        out     (:result (catch-up ctx "1" :until "2" :expected-next-revision-id (str own-id)))]
    (t/is (= (available-range ctx 3 0 2 (:rows out)) out))
    (t/is (= [2] (mapv :revn (:rows out))))
    (t/is (= (unavailable 3 0 :base-mismatch)
             (:result (catch-up ctx 1 :until 2 :expected-next-revision-id (uuid/next)))))
    (t/is (= (unavailable 3 0 :base-mismatch)
             (:result (catch-up ctx 1 :until 1 :expected-next-revision-id own-id))))
    (t/is (th/ex-of-code? (:error (catch-up ctx 1 :expected-next-revision-id own-id))
                          :params-validation))
    (t/is (th/ex-of-code? (:error (catch-up ctx 1 :until 2 :confirm-id own-id))
                          :params-validation))))

(t/deftest disabled-endpoint-never-answers-up-to-date
  (let [ctx (create-file)
        out (binding [cf/flags (disj cf/flags :file-catch-up)]
              (th/command-raw! (catch-up-params ctx 0 {})))]
    (t/is (= (unavailable 0 0 :disabled) out))
    (t/is (= "no-store" (get-in (meta out) [:app.http/headers "cache-control"])))))

(t/deftest a-missing-row-beyond-the-recovery-window-requires-reload
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        row-id (save-marked-rename ctx 1 "Older rename")
        _      (save-marked-rename ctx 2 "Newer rename")
        now    (ct/inst (inst-ms (ct/now)))
        cutoff (ct/minus now (ct/duration "24h"))
        where  {:file-id file-id :id row-id}]
    (with-redefs [ct/now (constantly now)]
      (th/db-update! :file-change {:created-at (ct/plus cutoff 1)} where)
      (t/is (= [2 3] (mapv :revn (get-in (catch-up ctx 1) [:result :rows]))))
      (th/db-update! :file-change {:created-at cutoff} where)
      (t/is (= [2 3] (mapv :revn (get-in (catch-up ctx 1) [:result :rows]))))
      (th/db-update! :file-change {:created-at (ct/minus cutoff 1)} where)
      (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                    sto/get-object-bytes-bounded unexpected-content-read]
        (t/is (= (unavailable 3 0 :history-unavailable) (:result (catch-up ctx 1))))))))

(t/deftest a-post-offer-can-expire-before-the-get
  (let [{:keys [file-id] :as ctx} (create-file)
        now    (ct/inst (inst-ms (ct/now)))
        cutoff (ct/minus now (ct/duration "24h"))]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (add-shape ctx)
      (let [remote-id (save-rename ctx 1 "Remote")]
        (th/db-update! :file-change {:created-at (ct/plus cutoff 1)}
                       {:file-id file-id :id remote-id})
        (let [out    (:result (save ctx 1 (rename-shape ctx "Own")))
              own-id (-> out :written peek :id)]
          (t/is (= {:mode :catch-up :since 1 :until 2 :required [{:revn 2 :id remote-id}]}
                   (:recovery out)))
          (t/is (= [remote-id] (mapv :id (:rows (get-range ctx 1 :until 2 :expected-next-revision-id own-id)))))
          (binding [ct/*clock* (ct/fixed-clock (ct/plus now 2))]
            (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                          sto/get-object-bytes-bounded unexpected-content-read]
              (t/is (= (unavailable 3 0 :history-unavailable)
                       (:result (catch-up ctx 1 :until 2 :expected-next-revision-id own-id)))))))))))

(t/deftest an-adjacent-precondition-ignores-age-but-not-expiry
  (let [{:keys [file-id] :as ctx} (create-file)
        now (ct/inst (inst-ms (ct/now)))
        old (ct/minus now (ct/duration "25h"))]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (add-shape ctx)
      (let [remote-id (save-marked-rename ctx 1 "Remote")
            own-id    (save-marked-rename ctx 2 "Own")
            where     {:file-id file-id :id own-id}
            mismatch  (unavailable 3 0 :base-mismatch)]
        (th/db-update! :file-change {:created-at old} where)
        (let [out (get-range ctx 1 :until 2 :expected-next-revision-id own-id)]
          (t/is (= [remote-id] (mapv :id (:rows out)))))
        (t/is (= (available-range ctx 3 0 2 [])
                 (get-range ctx 2 :until 2 :expected-next-revision-id own-id)))
        (t/is (= (unavailable 3 0 :history-unavailable) (get-range ctx 2)))
        (t/is (= mismatch (get-range ctx 2 :until 2 :expected-next-revision-id (uuid/next))))

        (th/db-update! :file-change {:deleted-at old} where)
        (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                      sto/get-object-bytes-bounded unexpected-content-read]
          (t/is (= mismatch (get-range ctx 1 :until 2 :expected-next-revision-id own-id))))))))

(t/deftest a-decode-failure-returns-reload-instead-of-a-partial-range
  (let [ctx    (create-file)
        _      (add-shape ctx)
        _      (save-marked-rename ctx 1 "First")
        _      (save-marked-rename ctx 2 "Second")
        calls  (atom 0)
        decode blob/decode-bounded]
    (with-redefs [blob/decode-bounded (fn [data limit]
                                        (if (= 2 (swap! calls inc))
                                          (throw (ex-info "blob too large" {:type :blob-too-large}))
                                          (decode data limit)))]
      (t/is (= (unavailable 3 0 :history-unavailable)
               (:result (catch-up ctx 1))))
      (t/is (= 2 @calls)))))

(t/deftest get-decodes-only-the-requested-row
  (let [ctx    (create-file)
        _      (add-shape ctx)
        _      (save-marked-rename ctx 1 "First")
        own-id (save-marked-rename ctx 2 "Second")
        calls  (atom 0)
        decode blob/decode-bounded]
    (with-redefs [blob/decode-bounded (fn [data limit]
                                        (if (= 2 (swap! calls inc))
                                          (throw (AssertionError. "Adjacent row must not be decoded"))
                                          (decode data limit)))]
      (t/is (= [2] (mapv :revn (:rows (get-range ctx 1 :until 2 :expected-next-revision-id own-id)))))
      (t/is (= 1 @calls)))))

(t/deftest a-valid-empty-range-does-not-depend-on-the-age-of-the-file
  (let [{:keys [file-id] :as ctx} (create-file)
        old (ct/minus (ct/now) (ct/duration "48h"))]
    (th/db-update! :file {:created-at old :modified-at old} {:id file-id})
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (t/is (= (available-range ctx 0 0 0 []) (:result (catch-up ctx 0)))))))

(t/deftest a-json-boundary-cannot-substitute-for-the-branch-base
  (let [{:keys [file-id] :as ctx} (create-file)]
    (th/db-update! :file-data
                   {:metadata (db/json {:catch-up-boundary {:kind "unrecognized" :revn 0 :vern 0 :extra true}})}
                   {:file-id file-id :id file-id})
    (t/is (= (available-range ctx 0 0 0 []) (:result (catch-up ctx 0))))
    (clear-branch-base file-id)
    (th/db-update! :file-data
                   {:metadata (db/json {:catch-up-boundary {:kind "genesis" :revn 0 :vern 0}})}
                   {:file-id file-id :id file-id})
    (t/is (= (unavailable 0 0 :base-mismatch) (:result (catch-up ctx 0))))))

(t/deftest a-branch-base-from-another-vern-cannot-answer-up-to-date
  (let [{:keys [file-id] :as ctx} (create-file)]
    (th/db-update! :file {:vern 11} {:id file-id})
    (t/is (= (unavailable 0 11 :base-mismatch) (:result (catch-up ctx 0 :vern 11))))))

(t/deftest genesis-starts-at-zero-even-with-an-inherited-revision
  (let [{:keys [file-id] :as ctx} (create-file :revn 12)
        base (th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                      :revn 0 :kind fchanges/revision-kind})
        snap (th/db-get :file-change {:file-id file-id :id (:base-source-change-id base)})]
    (t/is (= 0 (:revn (th/db-get :file {:id file-id}))))
    (t/is (= [0 0] (get-branch-base ctx)))
    (t/is (= [fchanges/snapshot-kind 0] ((juxt :kind :revn) snap)))
    (t/is (= (available-range ctx 0 0 0 []) (:result (catch-up ctx 0))))))

(t/deftest authenticated-outsiders-cannot-read-the-head
  (let [ctx (create-file)
        stranger (:id (th/create-profile* 2))
        out (catch-up (assoc ctx :profile-id stranger) 0)]
    (t/is (nil? (:result out)))
    (t/is (th/ex-of-type? (:error out) :not-found))))

(t/deftest a-share-link-is-not-a-full-file-permission
  (let [{:keys [file-id profile-id page-id] :as ctx} (create-file)
        stranger (:id (th/create-profile* 2))
        share    (th/command! {::th/type :create-share-link
                               ::rpc/profile-id profile-id
                               :file-id file-id
                               :pages #{page-id}
                               :who-comment "all"
                               :who-inspect "all"})
        share-id (get-in share [:result :id])
        ctx      (assoc ctx :profile-id stranger)]
    (t/is (uuid? share-id))
    (t/is (th/ex-of-type? (:error (catch-up ctx 0)) :not-found))
    (t/is (th/ex-of-code? (:error (catch-up ctx 0 :share-id share-id)) :params-validation))))

(t/deftest deleted-files-do-not-reveal-their-head
  (let [{:keys [file-id profile-id] :as ctx} (create-file)
        deleted (th/command! {::th/type :delete-file
                              ::rpc/profile-id profile-id
                              :id file-id})]
    (t/is (nil? (:error deleted)))
    (let [out (catch-up ctx 0)]
      (t/is (nil? (:result out)))
      (t/is (th/ex-of-type? (:error out) :not-found)))))

(t/deftest a-deleted-project-hides-the-head-before-the-cascade-runs
  (let [{:keys [file-id profile-id project-id] :as ctx} (create-file :custom-project true)
        deleted (th/command! {::th/type :delete-project
                              ::rpc/profile-id profile-id
                              :id project-id})]
    (t/is (nil? (:error deleted)))
    (t/is (some? (th/db-get :file {:id file-id})))
    (let [out (catch-up ctx 0)]
      (t/is (nil? (:result out)))
      (t/is (th/ex-of-type? (:error out) :not-found)))))

(t/deftest rejects-invalid-cursors-and-vern
  (let [ctx (create-file)]
    (t/is (= (unavailable 0 0 :head-behind) (:result (catch-up ctx 1))))
    (t/is (= (unavailable 0 0 :head-behind) (:result (catch-up ctx 0 :until 1))))
    (t/is (= (unavailable 0 0 :base-mismatch) (:result (catch-up ctx 1 :until 0))))
    (t/is (= (unavailable 0 0 :base-mismatch) (:result (catch-up ctx 0 :vern 1))))
    (t/is (th/ex-of-code? (:error (catch-up ctx -1)) :params-validation))))

(t/deftest restoring-equal-content-records-a-replacement-and-a-durable-boundary
  (let [{:keys [file-id profile-id] :as ctx} (create-file)
        _        (add-shape ctx)
        _        (save-rename ctx 1 "Unchanged by restore")
        before   (get-file ctx)
        snapshot (th/command! {::th/type :create-file-snapshot
                               ::rpc/profile-id profile-id
                               :file-id file-id
                               :label "before-restore"})
        snap-id  (get-in snapshot [:result :id])
        _        (t/is (uuid? snap-id))
        restored (th/command! {::th/type :restore-file-snapshot
                               ::rpc/profile-id profile-id
                               :file-id file-id
                               :id snap-id})
        _        (t/is (nil? (:error restored)))
        file     (th/db-get :file {:id file-id})
        vern     (:vern file)
        revn     (:revn file)
        row      (th/db-get :file-change {:file-id file-id :revn revn :kind fchanges/revision-kind})
        payload  (th/db-get :file-data {:file-id file-id :id (:id row)})
        fresh    (get-file ctx)]
    (t/is (nat-int? vern))
    (t/is (= 3 revn))
    (t/is (= (:data before) (:data fresh)))
    (t/is (= snap-id (:base-source-change-id row)))
    (t/is (= vern (:vern row)))
    (t/is (nil? (:metadata payload)))
    (t/is (nil? (:data payload)))
    (t/is (= (unavailable 3 vern :base-mismatch) (:result (catch-up ctx 2 :vern vern))))
    (t/is (= (unavailable 3 vern :base-mismatch) (:result (catch-up ctx 3 :vern (inc vern)))))
    (t/is (= (unavailable 3 vern :base-mismatch) (:result (catch-up ctx 2 :until 2 :vern vern))))
    (t/is (= (available-range ctx 3 vern 3 [])
             (:result (catch-up ctx 3 :vern vern))))

    (save-rename (assoc ctx :vern vern) 3 "New epoch")
    (let [{:keys [rows]} (get-range ctx 3 :vern vern)]
      (t/is (= [4] (mapv :revn rows)))
      (t/is (= (:data (get-file ctx))
               (:data (cpc/process-file-changes fresh (:changes (first rows)) :exact)))))
    (t/is (= [3 vern] (get-branch-base ctx)))))

(t/deftest recovery-cannot-cross-or-confirm-a-restore-with-the-same-vern
  (let [{:keys [file-id profile-id] :as ctx} (create-file)
        _          (add-shape ctx)
        snapshot   (th/command! {::th/type :create-file-snapshot
                                 ::rpc/profile-id profile-id
                                 :file-id file-id
                                 :label "Before restore"})
        edit-id    (save-marked-rename ctx 1 "Later edit")
        vern       sm/min-safe-int
        ;; Give the old delta the new marker so only the replay base can
        ;; reject a request ending before the restore revision.
        _          (th/mark-revision-for-catch-up file-id edit-id vern)
        _          (th/db-update! :file {:vern sm/max-safe-int} {:id file-id})
        restored   (th/command! {::th/type :restore-file-snapshot
                                 ::rpc/profile-id profile-id
                                 :file-id file-id
                                 :id (get-in snapshot [:result :id])})
        base       (th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                            :kind fchanges/revision-kind :revn 3})
        reload     (unavailable 3 vern :base-mismatch)]
    (t/is (th/success? restored))
    (t/is (= (get-in snapshot [:result :id]) (:base-source-change-id base)))
    (t/is (= reload (:result (catch-up ctx 1 :until 2 :vern vern))))
    (t/is (= reload (:result (catch-up ctx 2 :until 2 :vern vern :expected-next-revision-id (:id base)))))
    (t/is (= (available-range ctx 3 vern 3 []) (:result (catch-up ctx 3 :vern vern))))

    (let [out (save (assoc ctx :vern vern) 2 (rename-shape ctx "Edited after restore"))]
      (t/is (th/success? out))
      (t/is (= {:mode :reload} (get-in out [:result :recovery])))
      (t/is (= 4 (get-in out [:result :written 0 :revn]))))))

(t/deftest a-pending-migration-needs-a-retained-revision-before-catch-up
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        row-id (save-marked-rename ctx 1 "Before migration")
        reload (unavailable 2 0 :base-mismatch)]
    (t/is (= [row-id] (mapv :id (get-in (catch-up ctx 1) [:result :rows]))))
    (th/db-delete! :file-migration {:file-id file-id :name (last fmg/available-migrations)})
    (t/is (= reload (:result (catch-up ctx 1))))
    (let [out       (save ctx 2 (rename-shape ctx "On top of migration"))
          migration (th/db-get :file-change {:file-id file-id :kind fchanges/revision-kind :revn 3})
          edit      (get-in out [:result :written 0 :id])
          result    (get-range ctx 2 :until 3 :expected-next-revision-id edit)]
      (t/is (= 4 (-> out :result :written peek :revn)))
      (t/is (= {:mode :catch-up :since 2 :until 3 :required [(select-keys migration [:id :revn])]}
               (get-in out [:result :recovery])))
      (t/is (= (available-range ctx 4 0 3 (:rows result)) result))
      (t/is (= [[:system 3 (:id migration)]] (mapv (juxt :origin :revn :id) (:rows result))))
      (t/is (= (:rows result) (take 1 (:rows (get-json-range ctx 2))))))))


(t/deftest json-author-receives-the-rename-and-data-normalization-together
  (let [{:keys [file-id] :as ctx} (create-file)
        _     (add-shape ctx)
        where {:file-id file-id :id file-id}
        data  (-> (th/db-get :file-data where) :data blob/decode (assoc :plugin-data nil))]
    (th/db-update! :file-data {:data (blob/encode data)} where)
    (t/is (contains? (:data (get-file ctx)) :plugin-data))
    (let [out (save (assoc ctx :response-request (json-request)) 1 (rename-shape ctx "With normalization"))
          row (th/db-get :file-change {:file-id file-id :id (get-in out [:result :written 0 :id])})]
      (t/is (= 2 (-> out :result :written peek :revn)))
      (t/is (= {:mode :none} (get-in out [:result :recovery])))
      (t/is (= (blob/decode (:changes row)) (get-in out [:result :repair :changes])))
      (t/is (replay/valid-resolved-projection? (blob/decode (:changes row)))))
    (t/is (not (contains? (:data (get-file ctx)) :plugin-data)))
    (t/is (= (get-range ctx 1) (get-json-range ctx 1)))))

(t/deftest normalized-edit-can-wait-for-a-proven-predecessor-without-the-catch-up-endpoint
  (do
    (let [{:keys [file-id] :as ctx} (create-file)
          _        (add-shape ctx)
          where    {:file-id file-id :id file-id}
          data     (-> (th/db-get :file-data where) :data blob/decode (assoc :plugin-data nil))
          _        (th/db-update! :file-data {:data (blob/encode data)} where)
          base     (get-file ctx)
          previous (repair-name ctx "Predecessor")
          result   (binding [cf/flags (disj cf/flags :file-catch-up)]
                     (:result (save ctx 1 (rename-shape ctx "Edited"))))
          effect   (:repair result)
          after    (get-file ctx)]
      (t/is (= {:mode :wait :since 1 :until 2 :required [(select-keys previous [:id :revn])]}
               (:recovery result)))
      (t/is (= [:patch-data :patch-entry] (mapv :type (:changes effect))))
      (t/is (= (:data after)
               (:data (-> base
                          (cpc/process-file-changes (:redo-changes previous) :exact)
                          (cpc/process-file-changes (:changes effect) :exact)))))
      (t/is (not (contains? (:data after) :plugin-data))))))

(defn- read-stored-file
  [{:keys [file-id]}]
  (bfc/get-file th/*system* file-id :migrate? false :realize? true))

(defn- assert-same-file
  [expected actual]
  (t/is (patches/same-data? (:data expected) (:data actual)))
  (t/is (= (select-keys expected [:version :features]) (select-keys actual [:version :features])))
  (t/is (= (vec (:migrations expected)) (vec (:migrations actual)))))

(defn- save-generated
  "Check the accepted revision against PostgreSQL, not another run of the edit."
  [{:keys [file-id session-id] :as ctx} ms redo]
  (do
    (let [{:keys [revn vern] :as base} (read-stored-file ctx)
          commit (th/editor-commit redo revn)
          events (atom [])
          out    (binding [ct/*clock* (ct/fixed-clock ms)]
                   (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
                     (save-commits ctx revn [commit])))
          result (:result out)
          id     (get-in result [:written 0 :id])
          where  {:file-id file-id :id id}
          stored (th/db-get :file-data where)
          change (th/db-get :file-change where)
          row    (first (:rows (get-range ctx revn)))
          effect (:repair result)
          event  (first @events)
          after  (read-stored-file ctx)]
      (t/is (th/success? out))
      (t/is (= revn (:revn result)))
      (t/is (= vern (:vern result) (:vern after)))
      (t/is (= (inc revn) (-> result :written peek :revn) (:revn after)))
      (t/is (= [{:id id :revn (inc revn) :kind :edit}] (:written result)))
      (t/is (= (transit/encode-str (:changes row))
               (transit/encode-str (get-in (get-json-range ctx revn) [:rows 0 :changes]))))
      (t/is (= {:id id :revn (inc revn) :session-id session-id}
               (dissoc row :changes :repaired :library-change)))
      (t/is (= [:file-change session-id [id] true] ((juxt :type :session-id :revision-ids :catch-up-verified) event)))
      (t/is (= {:id id :revn (inc revn) :position :replace-edit} (dissoc effect :changes)))
      (let [payload (blob/decode (:data stored))
            changes (get-in payload [:commits 0 :redo-changes])
            wire    (transit/encode-str changes)]
        (t/is (= "revision" (:type stored)))
        (t/is (= fchanges/revision-kind (:kind change)))
        (t/is (= [{:id (:commit-id commit) :base-revn revn :undo-group (:undo-group commit)
                   :tags (:tags commit) :received-at (ct/inst ms)}]
                 (:source-commits payload)))
        (t/is (replay/valid-resolved-projection? changes))
        (t/is (= wire
                 (transit/encode-str (blob/decode (:changes change)))
                 (transit/encode-str (:changes row))
                 (transit/encode-str (:changes event))))
        (when effect
          (t/is (= wire (transit/encode-str (:changes effect)))))
        (binding [ct/*clock* (ct/fixed-clock (inc ms))]
          (with-redefs [uuid/next (constantly (uuid/custom 100))]
            (assert-same-file after (replay/apply-revision base payload))
            (when row
              (assert-same-file after (cpc/process-file-changes base (transit/decode-str wire) :exact))))))
      {:file after :effect effect :events @events})))

(defn- main-shapes
  [{:keys [file-id page-id shape-id main-id component-id]}]
  [{:type :add-obj :id main-id :page-id page-id :parent-id uuid/zero :frame-id uuid/zero
    :obj (cts/setup-shape {:id main-id :name "Button" :type :frame
                           :frame-id uuid/zero :parent-id uuid/zero :main-instance true
                           :component-root true :component-id component-id :component-file file-id})}
   (-> (th/add-rect-change page-id shape-id)
       (assoc :parent-id main-id :frame-id main-id)
       (update :obj assoc :parent-id main-id :frame-id main-id))])

(t/deftest adding-a-color-records-the-server-date
  (let [ctx   (create-file)
        id    (uuid/next)
        date  (inst-ms (ct/now))
        color {:id id :name "Ink" :color "#111111" :modified-at (ct/inst 1000)}
        saved (save-generated ctx date [{:type :add-color :color color}])]
    (t/is (= (ct/inst date) (get-in saved [:file :data :colors id :modified-at])))))

(t/deftest editing-a-color-records-the-server-date
  (let [ctx   (create-file)
        id    (uuid/next)
        date  (inst-ms (ct/now))
        color {:id id :name "Ink" :color "#111111" :modified-at (ct/inst 1000)}]
    (t/is (= 1 (-> (save ctx 0 [{:type :add-color :color color}]) :result :written peek :revn)))
    (let [saved (save-generated ctx date [{:type :mod-color :color (assoc color :name "Paint")}])]
      (t/is (= (ct/inst date) (get-in saved [:file :data :colors id :modified-at]))))))

(t/deftest adding-a-typography-records-the-server-date
  (let [ctx    (create-file)
        id     (uuid/next)
        date   (inst-ms (ct/now))
        style  (assoc (typography/make-typography {:id id}) :modified-at (ct/inst 1000))
        saved  (save-generated ctx date [{:type :add-typography :typography style}])]
    (t/is (= (ct/inst date) (get-in saved [:file :data :typographies id :modified-at])))))

(t/deftest editing-a-typography-records-the-server-date
  (let [ctx    (create-file)
        id     (uuid/next)
        date   (inst-ms (ct/now))
        style  (assoc (typography/make-typography {:id id}) :modified-at (ct/inst 1000))]
    (t/is (= 1 (-> (save ctx 0 [{:type :add-typography :typography style}]) :result :written peek :revn)))
    (let [saved (save-generated ctx date [{:type :mod-typography :typography (assoc style :font-size "24")}])]
      (t/is (= (ct/inst date) (get-in saved [:file :data :typographies id :modified-at]))))))

(defn- check-cleared-tokens-lib
  [changes]
  (let [{:keys [file-id] :as ctx} (create-file)
        genesis (th/db-get :file-change {:file-id file-id :branch-id uuid/zero :kind fchanges/revision-kind :revn 0})
        base  (read-stored-file ctx)
        out   (save ctx 0 changes)
        after (read-stored-file ctx)]
    (t/is (th/success? out))
    (t/is (= {:revn 0 :vern 0 :written [] :accepted-no-effect true :recovery {:mode :none}} (:result out)))
    (t/is (not (contains? (:data base) :tokens-lib)))
    (t/is (not (contains? (:data after) :tokens-lib)))
    (t/is (= [[(:id genesis) 0]]
             (mapv (juxt :id :revn) (th/db-query :file-change {:file-id file-id :kind fchanges/revision-kind}))))
    (t/is (= [(:id genesis)] (mapv :id (th/db-query :file-data {:file-id file-id :type "revision"}))))
    (assert-same-file base after)))

(t/deftest clearing-an-absent-tokens-lib-records-the-normalized-effect
  (check-cleared-tokens-lib [{:type :set-tokens-lib :tokens-lib nil}]))

(t/deftest assigning-and-clearing-a-tokens-lib-records-the-normalized-effect
  (check-cleared-tokens-lib [{:type :set-tokens-lib :tokens-lib (tokens/make-tokens-lib)}
                             {:type :set-tokens-lib :tokens-lib nil}]))

(t/deftest partial-save-acks-the-no-op-prefix-and-rejects-the-ordered-suffix
  (let [{:keys [file-id project-id page-id shape-id] :as ctx} (create-file)
        _       (add-shape ctx)
        base    (read-stored-file ctx)
        pending #(th/db-exec-one! ["SELECT * FROM project_modified_pending WHERE project_id = ?" project-id])
        signal  (pending)
        clear   {:type :set-tokens-lib :tokens-lib nil}
        bad     {:type :mod-obj :page-id page-id :id shape-id
                 :operations [{:type :set :attr :frame-id :val (uuid/next)}]}
        prefix  (th/editor-commit [clear] 1)
        suffix  (th/editor-commit [bad] 1)
        tail    (th/editor-commit (rename-shape ctx "Too late") 1)
        out     (binding [cf/flags (conj cf/flags :file-validation)]
                  (save-commits ctx 1 [prefix suffix tail]))
        result  (:result out)
        after   (read-stored-file ctx)]
    (t/is (th/success? out))
    (t/is (= {:revn 1 :vern 0 :written [] :accepted-no-effect true :recovery {:mode :none}}
             (dissoc result :rejected)))
    (t/is (= [(:commit-id suffix) (:commit-id tail)] (get-in result [:rejected :commit-ids])))
    (t/is (= [0 1] (sort (map :revn (th/db-query :file-change {:file-id file-id :kind fchanges/revision-kind})))))
    (t/is (= 2 (count (th/db-query :file-data {:file-id file-id :type "revision"}))))
    (t/is (= 1 (:revn after) (:revn (th/db-get :file-branch {:file-id file-id :id uuid/zero}))))
    (t/is (some? signal))
    (t/is (= signal (pending)))
    (assert-same-file base after)))

(defn- component-creation
  [{:keys [page-id main-id component-id] :as ctx}]
  (conj (main-shapes ctx)
        {:type :add-component :id component-id :name "Button" :path ""
         :main-instance-id main-id :main-instance-page page-id}))

(defn- component-context
  [& {:keys [is-shared] :or {is-shared false}}]
  (assoc (create-file :is-shared is-shared) :component-id (uuid/next) :main-id (uuid/next)
         :ms (inst-ms (ct/now))))

(defn- get-component-date
  [file {:keys [component-id]}]
  (some-> (get-in file [:data :components component-id :modified-at]) inst-ms))

(defn- create-component
  []
  (let [{:keys [ms] :as ctx} (component-context)]
    (binding [ct/*clock* (ct/fixed-clock ms)]
      (t/is (= 1 (-> (save ctx 0 (component-creation ctx)) :result :written peek :revn))))
    (t/is (= ms (get-component-date (read-stored-file ctx) ctx)))
    ctx))

(t/deftest component-creation-records-the-generated-date
  (let [{:keys [ms] :as ctx} (component-context)
        {:keys [file]}       (save-generated ctx ms (component-creation ctx))]
    (t/is (= ms (get-component-date file ctx)))))

(t/deftest component-path-change-records-the-new-date
  (let [{:keys [ms component-id] :as ctx} (create-component)
        redo  [{:type :mod-component :id component-id :path "UI"}]
        saved (save-generated ctx (inc ms) redo)]
    (t/is (= (inc ms) (get-component-date (:file saved) ctx)))))

(t/deftest component-rename-at-the-previous-instant-still-replaces-redo
  (let [{:keys [ms component-id] :as ctx} (create-component)
        redo  [{:type :mod-component :id component-id :name "New"}]
        saved (save-generated ctx ms redo)]
    (t/is (= ms (get-component-date (:file saved) ctx)))
    (t/is (= {:name "New"} (get-in saved [:effect :changes 0 :set])))))

(t/deftest main-instance-rename-with-an-identical-clock-still-replaces-redo
  ;; The JVM reuses Instant/EPOCH, so even assoc can return the same map.
  (let [ctx (component-context)]
    (binding [ct/*clock* (ct/fixed-clock 0)]
      (save ctx 0 (component-creation ctx))
      (let [saved (save-generated ctx 0 (rename-shape ctx "Renamed"))]
        (t/is (= 0 (get-component-date (:file saved) ctx)))
        (t/is (= [:patch-entry] (mapv :type (get-in saved [:effect :changes]))))))))

(t/deftest cancelled-component-renames-with-a-fixed-clock-do-not-write-a-revision
  (let [{:keys [ms component-id file-id] :as ctx} (create-component)
        base    (read-stored-file ctx)
        redo    [{:type :mod-component :id component-id :name "New"}
                 {:type :mod-component :id component-id :name "Button"}]
        result  (binding [ct/*clock* (ct/fixed-clock ms)]
                  (:result (save ctx 1 redo)))]
    (t/is (= {:revn 1 :vern 0 :written [] :accepted-no-effect true :recovery {:mode :none}} result))
    (t/is (= [0 1] (sort (map :revn (th/db-query :file-change {:file-id file-id :kind fchanges/revision-kind})))))
    (assert-same-file base (read-stored-file ctx))))

(t/deftest cancelled-component-renames-write-when-the-new-clock-survives
  (let [{:keys [ms component-id] :as ctx} (create-component)
        saved (save-generated ctx (inc ms) [{:type :mod-component :id component-id :name "Temporary"}
                                            {:type :mod-component :id component-id :name "Button"}])]
    (t/is (= {:modified-at (ct/inst (inc ms))} (get-in saved [:effect :changes 0 :set])))))

(t/deftest excludes-a-rename-that-updates-a-local-component-clock
  (let [{:keys [ms] :as ctx} (create-component)
        saved (save-generated (assoc ctx :response-request (json-request)) (inc ms) (rename-shape ctx "Renamed child in main"))]
    (t/is (= (inc ms) (get-component-date (:file saved) ctx)))))

(t/deftest component-annotation-alone-keeps-editor-redo
  (let [{:keys [ms component-id] :as ctx} (create-component)
        redo      (:redo-changes (-> (pcb/empty-changes nil)
                                     (pcb/with-library-data (:data (read-stored-file ctx)))
                                     (pcb/update-component component-id #(assoc % :annotation "Help"))))
        result    (binding [ct/*clock* (ct/fixed-clock (inc ms))]
                    (:result (save ctx 1 redo)))]
    (t/is (not (contains? (first redo) :modified-at)))
    (t/is (not (contains? result :repair)))
    (t/is (= ms (get-component-date (read-stored-file ctx) ctx)))))

(t/deftest an-explicit-component-date-equal-to-the-base-still-writes-the-reception-time
  (let [{:keys [ms component-id] :as ctx} (create-component)
        redo  [{:type :mod-component :id component-id :modified-at (ct/inst ms)}]
        saved (save-generated ctx (inc ms) redo)]
    (t/is (= (inc ms) (get-component-date (:file saved) ctx)))
    (t/is (= (ct/inst (inc ms)) (get-in saved [:effect :changes 0 :set :modified-at])))))

(t/deftest unchanged-child-name-acks-without-writing
  (let [{:keys [page-id shape-id] :as ctx} (create-component)
        name   (get-in (read-stored-file ctx) [:data :pages-index page-id :objects shape-id :name])
        result (binding [cf/flags (conj cf/flags :file-schema-validation)]
                 (:result (save ctx 1 (rename-shape ctx name))))]
    (t/is (= {:revn 1 :vern 0 :written [] :accepted-no-effect true :recovery {:mode :none}} result))))

(defn- delete-component
  [{:keys [component-id main-id page-id]}]
  [{:type :del-component :id component-id}
   {:type :del-obj :page-id page-id :id main-id}])

(t/deftest recoverable-component-deletion-records-the-new-date
  (let [{:keys [ms component-id] :as ctx} (create-component)
        saved (save-generated ctx (inc ms) (delete-component ctx))]
    (t/is (true? (get-in saved [:file :data :components component-id :deleted])))
    (t/is (= (inc ms) (get-component-date (:file saved) ctx)))))

(t/deftest reordering-stored-children-touches-the-component-without-a-shape-id
  (let [{:keys [component-id main-id shape-id ms] :as ctx} (create-component)
        other   (uuid/next)
        child   (peek (main-shapes (assoc ctx :shape-id other)))
        _       (binding [ct/*clock* (ct/fixed-clock ms)]
                  (save ctx 1 (into [child] (delete-component ctx))))
        path    [:data :components component-id :objects main-id :shapes]
        before  (get-in (read-stored-file ctx) path)
        redo    [{:type :reorder-children :component-id component-id :parent-id main-id
                  :shapes (vec (reverse before))}]
        saved   (save-generated ctx (inc ms) redo)]
    (t/is (= #{shape-id other} (set before)))
    (t/is (= (reverse before) (get-in (:file saved) path)))
    (t/is (= (inc ms) (get-component-date (:file saved) ctx)))))

(t/deftest component-restoration-records-the-new-date
  (let [{:keys [ms component-id page-id] :as ctx} (create-component)
        _     (save ctx 1 (delete-component ctx))
        redo  (conj (main-shapes ctx) {:type :restore-component :id component-id :page-id page-id})
        saved (save-generated ctx (+ ms 2) redo)]
    (t/is (nil? (get-in saved [:file :data :components component-id :deleted])))
    (t/is (= (+ ms 2) (get-component-date (:file saved) ctx)))))

(t/deftest ordinary-rename-keeps-the-same-optimistic-and-canonical-effect-with-either-flag
  (let [{:keys [file-id] :as ctx} (create-file :is-shared false)
        _       (add-shape ctx)
        change  (rename-shape ctx "Plain")
        persist (fn [n enabled?]
                  (let [base   (read-stored-file ctx)
                        result (binding [cf/flags (cond-> cf/flags (not enabled?) (disj :file-catch-up))]
                                 (:result (save ctx n change)))
                        id     (get-in result [:written 0 :id])
                        row    (th/db-get :file-data {:file-id file-id :id id})
                        stored (blob/decode (:data row))
                        after  (read-stored-file ctx)]
                    (t/is (= (inc n) (get-in result [:written 0 :revn])))
                    (t/is (not (contains? result :repair)))
                    (t/is (= {:replay-vern 0} (fdata/decode-metadata (:metadata row))))
                    (assert-same-file after (update base :data cpc/process-changes change))
                    (assert-same-file after (replay/apply-revision base stored))
                    (get-in stored [:commits 0 :redo-changes])))]
    (let [off (persist 1 false)]
      (save-rename ctx 2 "Reset")
      (t/is (= (rename-effect ctx "Plain") off (persist 3 true))))))

(defn- token-set-change
  [id name]
  {:type :set-token-set :id id :attrs {:id id :name name}})

(defn- theme-change
  [id name]
  {:type :set-token-theme :id id :attrs {:id id :name name :sets #{"Brand"}}})

(t/deftest updating-a-fully-specified-theme-records-the-new-date
  (let [ctx   (create-file)
        id    (uuid/next)
        date  (inst-ms (ct/now))
        theme (update (theme-change id "Light") :attrs assoc
                      :external-id "light" :modified-at (ct/inst 1000))]
    (t/is (= 1 (-> (save ctx 0 [(token-set-change (uuid/next) "Brand") theme]) :result :written peek :revn)))
    (let [saved (save-generated ctx date [(assoc-in theme [:attrs :description] "Updated")])
          value (tokens/get-theme (get-in saved [:file :data :tokens-lib]) id)]
      (t/is (= (ct/inst date) (:modified-at value))))))

(defn- active-sets
  [& ids]
  {:type :set-tokens-status :theme-ids #{} :set-ids (set ids)})

(t/deftest new-token-set-keeps-its-date-and-activation-without-a-migration
  (let [ctx       (create-file)
        id        (uuid/next)
        ms        (inst-ms (ct/now))
        redo      [(token-set-change id "Brand") (active-sets id)]
        saved     (save-generated ctx ms redo)
        data      (:data (:file saved))
        token-set (tokens/get-set (:tokens-lib data) id)]
    (t/is (= ms (inst-ms (tokens/get-modified-at token-set))))
    (t/is (= #{id} (status/get-active-set-ids (:tokens-status data))))
    (t/is (= [:patch-data] (mapv :type (get-in saved [:effect :changes]))))))

(t/deftest token-update-renews-both-the-token-and-set-dates
  (let [ctx      (create-file)
        set-id   (uuid/next)
        token-id (uuid/next)
        ms       (inst-ms (ct/now))
        token    {:type :set-token :set-id set-id :token-id token-id
                  :attrs {:id token-id :name "Paint" :type :color :value "#000000"}}]
    (binding [ct/*clock* (ct/fixed-clock (dec ms))]
      (save ctx 0 [(token-set-change set-id "Brand") token]))
    (let [saved (save-generated ctx ms [(assoc-in token [:attrs :value] "#ffffff")])
          lib   (get-in saved [:file :data :tokens-lib])]
      (t/is (= ms (inst-ms (tokens/get-modified-at (tokens/get-set lib set-id)))
               (inst-ms (:modified-at (tokens/get-token lib set-id token-id)))))
      (t/is (= "#ffffff" (:value (tokens/get-token lib set-id token-id)))))))

(t/deftest theme-creation-preserves-generated-and-supplied-external-ids
  (let [ctx      (create-file)
        set-id   (uuid/next)
        other-id (uuid/next)
        light-id (uuid/next)
        dark-id  (uuid/next)
        ms       (inst-ms (ct/now))
        _        (save ctx 0 [(token-set-change set-id "Brand") (token-set-change other-id "Other")])
        redo     [(theme-change light-id "Light")
                  (assoc-in (theme-change dark-id "Dark") [:attrs :external-id] "external")
                  (assoc (active-sets set-id) :theme-ids #{dark-id})]
        saved    (save-generated ctx ms redo)
        data     (:data (:file saved))
        lib      (:tokens-lib data)
        light    (tokens/get-theme lib light-id)
        dark     (tokens/get-theme lib dark-id)]
    (t/is (= ["Brand" "Other"] (tokens/get-set-names lib)))
    (t/is (= ["Light" "Dark"] (mapv :name (tokens/get-themes-no-hidden lib))))
    (t/is (uuid? (uuid/parse* (:external-id light))))
    (t/is (= "external" (:external-id dark)))
    (t/is (= ms (inst-ms (:modified-at light)) (inst-ms (:modified-at dark))))
    (t/is (= #{dark-id} (status/get-active-theme-ids (:tokens-status data))))))

(t/deftest moving-a-set-renews-the-set-and-theme-dates
  (let [ctx      (create-file)
        set-id   (uuid/next)
        theme-id (uuid/next)
        ms       (inst-ms (ct/now))
        _        (binding [ct/*clock* (ct/fixed-clock (dec ms))]
                   (save ctx 0 [(token-set-change set-id "Brand") (theme-change theme-id "Light")]))
        redo     [{:type :move-token-set :from-path ["Brand"] :to-path ["New" "Brand"]
                   :before-path nil :before-group nil}]
        saved    (save-generated ctx ms redo)
        lib      (get-in saved [:file :data :tokens-lib])
        theme    (tokens/get-theme lib theme-id)]
    (t/is (= #{"New/Brand"} (:sets theme)))
    (t/is (= ms (inst-ms (:modified-at theme)) (inst-ms (tokens/get-modified-at (tokens/get-set lib set-id)))))))

(t/deftest deleting-a-set-persists-dates-only-for-themes-that-used-it
  (let [ctx        (create-file)
        brand-id   (uuid/next)
        dark-id    (uuid/next)
        light-id   (uuid/next)
        ms         (inst-ms (ct/now))
        initial-ms (dec ms)
        setup      [(token-set-change (uuid/next) "Core")
                    (token-set-change brand-id "Brand")
                    (token-set-change (uuid/next) "Other/Brand")
                    (assoc-in (theme-change dark-id "Dark") [:attrs :sets] #{"Brand" "Core"})
                    (assoc-in (theme-change light-id "Light") [:attrs :sets] #{"Other/Brand"})]
        opened     (binding [ct/*clock* (ct/fixed-clock initial-ms)]
                     (save ctx 0 setup))
        base       (get-in (read-stored-file ctx) [:data :tokens-lib])
        saved      (save-generated ctx ms [{:type :set-token-set :id brand-id :attrs nil}])
        lib        (get-in saved [:file :data :tokens-lib])]
    (t/is (= 1 (-> opened :result :written peek :revn)))
    (t/is (= ["Core" "Brand" "Other/Brand"] (vec (tokens/get-set-names base))))
    (t/is (= [initial-ms initial-ms initial-ms]
             (mapv (comp inst-ms :modified-at) (tokens/get-themes base))))
    (t/is (= ["Core" "Other/Brand"] (vec (tokens/get-set-names lib))))
    (t/is (= [tokens/hidden-theme-id dark-id light-id] (mapv :id (tokens/get-themes lib))))
    (t/is (= [#{} #{"Core"} #{"Other/Brand"}] (mapv :sets (tokens/get-themes lib))))
    (t/is (= [initial-ms ms initial-ms] (mapv (comp inst-ms :modified-at) (tokens/get-themes lib))))
    (t/is (= [:patch-data] (mapv :type (get-in saved [:effect :changes]))))))

(t/deftest deleting-an-unreferenced-set-still-records-the-resolved-library
  (let [ctx      (create-file)
        brand-id (uuid/next)
        ms       (inst-ms (ct/now))
        opened   (binding [ct/*clock* (ct/fixed-clock (dec ms))]
                   (save ctx 0 [(token-set-change brand-id "Brand")]))
        saved    (save-generated ctx ms [{:type :set-token-set :id brand-id :attrs nil}])
        lib      (get-in saved [:file :data :tokens-lib])]
    (t/is (= 1 (-> opened :result :written peek :revn)))
    (t/is (empty? (tokens/get-sets lib)))
    (t/is (= (dec ms) (inst-ms (:modified-at (tokens/get-theme lib tokens/hidden-theme-id)))))
    (t/is (= [:patch-data] (mapv :type (get-in saved [:effect :changes]))))))

(t/deftest renaming-a-set-group-renews-member-dates
  (let [ctx    (create-file)
        id     (uuid/next)
        ms     (inst-ms (ct/now))
        _      (save ctx 0 [(token-set-change id "Old/Brand")])
        redo   [{:type :rename-token-set-group :set-group-path ["Old"] :set-group-fname "New"}]
        saved  (save-generated ctx ms redo)
        member (tokens/get-set (get-in saved [:file :data :tokens-lib]) id)]
    (t/is (= "New/Brand" (tokens/get-name member)))
    (t/is (= ms (inst-ms (tokens/get-modified-at member))))))

(t/deftest activating-an-empty-selection-creates-a-dated-hidden-theme
  (let [ctx  (create-file)
        data (:data (read-stored-file ctx))
        ms   (inst-ms (ct/now))]
    (t/is (nil? (:tokens-lib data)))
    (t/is (nil? (:tokens-source data)))
    (let [saved (save-generated ctx ms [(active-sets)])
          lib   (get-in saved [:file :data :tokens-lib])]
      (t/is (= ms (inst-ms (:modified-at (tokens/get-theme lib uuid/zero))))))))

(t/deftest activation-in-an-existing-library-keeps-editor-redo
  (let [ctx (create-file)
        id  (uuid/next)]
    (save ctx 0 [(token-set-change id "Brand")])
    (let [result (:result (save ctx 1 [(active-sets id)]))]
      (t/is (not (contains? result :repair))))))

(t/deftest replacing-the-library-with-supplied-values-keeps-editor-redo
  (let [ctx    (create-file)
        lib    (tokens/add-set (tokens/make-tokens-lib) (tokens/make-token-set :name "Brand"))
        result (:result (save ctx 0 [{:type :set-tokens-lib :tokens-lib lib} (active-sets)]))]
    (t/is (not (contains? result :repair)))))

(t/deftest a-token-library-order-change-is-preserved-in-storage-and-in-replay
  (let [{:keys [file-id] :as ctx} (create-file)
        [lib a b] (binding [ct/*change-instant* (ct/inst 1000)]
                    [(tokens/make-tokens-lib)
                     (tokens/make-token-set :name "A")
                     (tokens/make-token-set :name "B")])
        first-lib (-> lib (tokens/add-set a) (tokens/add-set b))
        next-lib  (-> lib (tokens/add-set b) (tokens/add-set a))
        _         (save ctx 0 [{:type :set-tokens-lib :tokens-lib first-lib}])
        base      (read-stored-file ctx)
        result    (:result (save ctx 1 [{:type :set-tokens-lib :tokens-lib next-lib}]))
        id        (get-in result [:written 0 :id])
        row       (th/db-get :file-data {:file-id file-id :id id})
        payload   (blob/decode (:data row))
        after     (read-stored-file ctx)
        replayed  (replay/apply-revision base payload)
        get-lib   #(get-in % [:data :tokens-lib])]
    (t/is (= ["A" "B"] (vec (tokens/get-set-names (get-lib base)))))
    (t/is (= 2 (get-in result [:written 0 :revn])))
    (t/is (not (contains? result :repair)))
    (t/is (d/ordered-map? (:sets (datafy (get-lib after)))))
    (t/is (d/ordered-map? (:sets (datafy (get-lib replayed)))))
    (t/is (= ["B" "A"] (vec (tokens/get-set-names (get-lib after)))
             (vec (tokens/get-set-names (get-lib replayed)))))))

(t/deftest assigning-a-fully-specified-set-does-not-resolve-the-library
  (let [ctx    (create-file)
        id     (uuid/next)
        _      (save ctx 0 [(active-sets)])
        change (assoc-in (token-set-change id "Brand") [:attrs :modified-at] (ct/inst 1000))
        result (:result (save ctx 1 [change (active-sets id)]))]
    (t/is (not (contains? result :repair)))))

(t/deftest assigning-a-fully-specified-new-theme-does-not-resolve-the-library
  (let [ctx    (create-file)
        _      (save ctx 0 [(token-set-change (uuid/next) "Brand")])
        change (update (theme-change (uuid/next) "Light") :attrs assoc
                       :external-id "external" :modified-at (ct/inst 1000))
        result (:result (save ctx 1 [change]))]
    (t/is (not (contains? result :repair)))))

(t/deftest a-theme-with-a-supplied-date-still-needs-its-generated-external-id
  (let [ctx    (create-file)
        _      (save ctx 0 [(token-set-change (uuid/next) "Brand")])
        id     (uuid/next)
        change (assoc-in (theme-change id "Light") [:attrs :modified-at] (ct/inst 1000))
        saved  (save-generated ctx (inst-ms (ct/now)) [change])
        theme  (tokens/get-theme (get-in saved [:file :data :tokens-lib]) id)]
    (t/is (uuid? (uuid/parse* (:external-id theme))))
    (t/is (= 1000 (inst-ms (:modified-at theme))))))

(t/deftest mixed-token-and-main-instance-edit-announces-the-complete-revision
  (let [{:keys [file-id session-id ms] :as ctx} (component-context :is-shared true)
        set-id (uuid/next)]
    (binding [ct/*clock* (ct/fixed-clock (dec ms))]
      (save ctx 0 (component-creation ctx)))
    (let [redo   (conj (rename-shape ctx "Child") (token-set-change set-id "Brand"))
          saved  (save-generated ctx ms redo)
          events (:events saved)]
      (t/is (= ms (get-component-date (:file saved) ctx)))
      (t/is (= [:patch-data :patch-entry :patch-entry] (mapv :type (get-in saved [:effect :changes]))))
      (t/is (= [:file-change :library-revision] (mapv :type events)))
      (t/is (= {:type :library-revision :session-id session-id :file-id file-id :revn 2 :vern 0}
               (second events))))))

(t/deftest oversized-token-result-announces-history-but-invalidates-the-file-channel
  (let [{:keys [file-id session-id] :as ctx} (create-file :is-shared true)
        _           (add-shape ctx)
        predecessor (save-rename ctx 1 "Already on the server")
        base        (read-stored-file ctx)
        redo        [(token-set-change (uuid/next) "Brand")]
        received-at (ct/truncate (ct/now) :millis)
        events      (atom [])
        out         (binding [ct/*clock* (ct/fixed-clock received-at)]
                      (with-redefs [files-update/catch-up-redo-limit 1
                                    mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
                        (save ctx 0 redo)))
        result      (:result out)
        id          (get-in result [:written 0 :id])
        where       {:file-id file-id :id id}
        stored      (:data (th/db-get :file-data where))
        payload     (blob/decode stored)
        after       (read-stored-file ctx)]
    (t/is (= [{:id id :revn 3 :kind :edit}] (:written result)))
    (t/is (= 3 (-> result :written peek :revn) (:revn after)))
    (t/is (= {:mode :reload :since 0 :until 2
              :required [(select-keys (th/db-get :file-change {:file-id file-id :revn 1 :kind fchanges/revision-kind})
                                      [:id :revn])
                         {:id predecessor :revn 2}]}
             (:recovery result)))
    (t/is (= received-at (:received-at result) (get-in payload [:source-commits 0 :received-at])))
    (t/is (not (contains? result :repair)))
    (t/is (= [{:type :file-invalidated :file-id file-id :revn 3 :vern 0 :session-id session-id}
              {:type :library-revision :file-id file-id :revn 3 :vern 0 :session-id session-id}]
             @events))
    (binding [ct/*clock* (ct/fixed-clock (ct/plus received-at 1000))]
      (assert-same-file after (replay/apply-revision base payload)))
    (t/is (= (vec stored) (vec (:data (th/db-get :file-data where)))))))

(t/deftest gaps-and-unproved-rows-never-return-partial-deltas
  (let [{:keys [file-id] :as ctx} (create-file)
        _       (add-shape ctx)
        first   (save-marked-rename ctx 1 "First")
        second  (save-raw-rename ctx 2 "Second")
        reload  (unavailable 3 0 :history-unavailable)]
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (t/is (= reload (:result (catch-up ctx 1))))
      (t/is (= (unavailable 3 0 :base-mismatch)
               (get-range ctx 1 :until 2 :expected-next-revision-id second))))
    (th/mark-revision-for-catch-up file-id second 0)
    (t/is (= [first second] (mapv :id (get-in (catch-up ctx 1) [:result :rows]))))
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (th/db-delete! :file-change {:file-id file-id :id first})
      (t/is (= reload (:result (catch-up ctx 1)))))))

(t/deftest catch-up-uses-kind-to-exclude-even-unlabeled-snapshots
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        remote (save-marked-rename ctx 1 "Remote")
        own-id (binding [cf/flags (disj cf/flags :auto-file-snapshot)]
                 (save-marked-rename ctx 2 "Own"))
        snapshot-id (uuid/next)]
    (th/insert-history {:file-id file-id :revn 2 :kind fchanges/snapshot-kind})
    (th/insert-history {:file-id file-id :id snapshot-id :revn 3 :kind fchanges/snapshot-kind :label "Snapshot"})
    (th/db-update! :file-change {:label "Named revision"} {:file-id file-id :id remote})
    (t/is (= [remote] (mapv :id (:rows (get-range ctx 1 :until 2 :expected-next-revision-id own-id)))))
    (t/is (= (unavailable 3 0 :base-mismatch)
             (get-range ctx 1 :until 2 :expected-next-revision-id snapshot-id)))
    (t/is (= [[2 remote] [3 own-id]]
             (mapv (juxt :revn :id) (get-in (catch-up ctx 1) [:result :rows]))))
    (th/db-delete! :file-change {:file-id file-id :id remote})
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (t/is (= (unavailable 3 0 :history-unavailable) (:result (catch-up ctx 1)))))))

(t/deftest catch-up-replays-only-default-branch-revisions
  (let [{:keys [file-id session-id] :as ctx} (create-file)
        _         (add-shape ctx)
        main-id   (save-marked-rename ctx 1 "Default branch")
        where     {:file-id file-id :id main-id}
        revision  (th/db-get :file-change where)
        payload   (th/db-get :file-data where)
        branch-id (uuid/next)
        other-id  (uuid/next)]
    (th/db-insert! :file-branch {:file-id file-id :id branch-id :name "Other" :revn 0 :vern 0})
    (th/insert-history (assoc revision :id other-id :branch-id branch-id) payload)
    (t/is (= (available-range ctx 2 0 2
                              [{:id main-id :revn 2 :session-id session-id
                                :changes (rename-shape ctx "Default branch")}])
             (:result (catch-up ctx 1))))))

(t/deftest catch-up-does-not-fill-a-default-branch-gap-with-another-branch
  (let [{:keys [file-id] :as ctx} (create-file)
        _         (add-shape ctx)
        id        (save-marked-rename ctx 1 "Other branch")
        branch-id (uuid/next)]
    (t/is (= [id] (mapv :id (get-in (catch-up ctx 1) [:result :rows]))))
    (th/db-insert! :file-branch {:file-id file-id :id branch-id :name "Other" :revn 0 :vern 0})
    (th/db-update! :file-change {:branch-id branch-id} {:file-id file-id :id id})
    (t/is (= (unavailable 2 0 :history-unavailable) (get-range ctx 1)))
    (t/is (= (unavailable 2 0 :base-mismatch)
             (get-range ctx 1 :until 1 :expected-next-revision-id id)))))

(t/deftest row-expiry-and-payload-eligibility-are-checked-independently
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        row-id (save-marked-rename ctx 1 "Renamed")
        where  {:file-id file-id :id row-id}
        reload (unavailable 2 0 :history-unavailable)]
    (t/is (= [2] (mapv :revn (get-in (catch-up ctx 1) [:result :rows]))))

    (th/db-update! :file-change {:deleted-at (ct/minus (ct/now) (ct/duration "1h"))} where)
    (t/is (= reload (:result (catch-up ctx 1))))
    (th/db-update! :file-change {:deleted-at nil} where)

    (th/db-update! :file-data {:deleted-at (ct/minus (ct/now) (ct/duration "1h"))} where)
    (t/is (= reload (:result (catch-up ctx 1))))
    ;; A marker cannot make a payload of the wrong type eligible.
    (th/db-update! :file-data {:deleted-at nil :type "snapshot"} where)
    (t/is (= reload (:result (catch-up ctx 1))))
    (th/db-update! :file-data {:type "revision" :data nil} where)
    (t/is (= reload (:result (catch-up ctx 1))))))

(t/deftest an-ordinary-rename-publishes-a-canonical-effect-with-the-flag-on
  (let [{:keys [file-id] :as ctx} (create-file)
        _        (add-shape ctx)
        row-id   (save-rename ctx 1 "Renamed")
        where    {:file-id file-id :id row-id}
        revision (th/db-get :file-change where)
        payload  (th/db-get :file-data where)]
    (t/is (= 0 (:vern revision)))
    (t/is (= "revision" (:type payload)))
    (t/is (= {:replay-vern 0} (fdata/decode-metadata (:metadata payload))))
    (t/is (= (rename-effect ctx "Renamed") (get-in (catch-up ctx 1) [:result :rows 0 :changes])))))

(t/deftest recovery-excludes-a-base-with-an-ordinary-revision-as-its-source
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        source (th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                        :kind fchanges/revision-kind :revn 1})
        id     (save-rename ctx 1 "Renamed")]
    (t/is (= [id] (mapv :id (get-in (catch-up ctx 1) [:result :rows]))))
    ;; Leave the redo and the branch's replay base intact to test the origin
    ;; filter independently of the other catch-up checks.
    (th/db-update! :file-change {:base-source-change-id (:id source)} {:file-id file-id :id id})
    (t/is (= (unavailable 2 0 :history-unavailable) (:result (catch-up ctx 1))))
    (t/is (= (unavailable 2 0 :base-mismatch)
             (:result (catch-up ctx 1 :until 1 :expected-next-revision-id id))))
    (let [out (save ctx 1 (rename-shape ctx "After base"))]
      (t/is (th/success? out))
      (t/is (= {:mode :reload} (get-in out [:result :recovery]))))))

(t/deftest raw-redo-with-shape-validation-cannot-prove-catch-up
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        _        (add-shape ctx)
        prior-id (save-rename ctx 1 "Peer")
        changes  (conj (rename-shape ctx "Local")
                       {:type :validate-shapes :page-id page-id :shape-ids [] :context "test"})
        result   (binding [cf/flags (disj cf/flags :file-catch-up)]
                   (:result (save ctx 1 changes)))
        row-id   (get-in result [:written 0 :id])
        where    {:file-id file-id :id row-id}
        payload  (th/db-get :file-data where)
        reload   (unavailable 3 0 :history-unavailable)]
    (t/is (= 3 (-> result :written peek :revn)))
    (t/is (= {:mode :wait :since 1 :until 2 :required [{:id prior-id :revn 2}]}
             (:recovery result)))
    (t/is (= {:replay-vern 0} (fdata/decode-metadata (:metadata payload))))
    (t/is (= (rename-effect ctx "Local") (-> (get-range ctx 2) :rows first :changes)
             (-> (:data payload) blob/decode :commits first :redo-changes)))
    (write-historical-redo file-id row-id [changes])
    (t/is (= reload (:result (catch-up ctx 2))))
    ;; A historical marker cannot override invalid redo in the requested range.
    (db/exec! th/*system*
              ["UPDATE file_data SET metadata = '{\"catch-up-vern\":0}' WHERE file_id = ? AND id = ?"
               file-id row-id])
    (t/is (= reload (:result (catch-up ctx 2))))
    (t/is (= [prior-id] (mapv :id (:rows (get-range ctx 1 :until 2 :expected-next-revision-id row-id)))))))

(t/deftest storage-backed-payload-proves-eligibility-without-loading-undo
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        row-id (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                 (save-rename ctx 1 "Stored outside the database"))
        row    (th/db-get :file-data {:file-id file-id :id row-id} {::db/remove-deleted false})]
    (t/is (= "storage" (:backend row)))
    (t/is (uuid? (:storage-object-id row)))
    (t/is (nil? (:data row)))
    (with-redefs [fdata/resolve-file-data (fn [& _] (throw (ex-info "Unexpected payload read" {})))]
      (t/is (= [row-id] (mapv :id (get-in (catch-up ctx 1) [:result :rows])))))))

(t/deftest an-offloaded-adjacent-row-does-not-need-a-storage-object-read
  (let [{:keys [file-id] :as ctx} (create-file)
        _        (add-shape ctx)
        _        (save-rename ctx 1 "Missing")
        own-id   (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                   (save-rename ctx 2 "Own"))
        payload  (th/db-get :file-data {:file-id file-id :id own-id})
        where    {:id (:storage-object-id payload)}
        size     (:size (th/db-get :storage-object where))
        adjacent #(get-range ctx 1 :until 2 :expected-next-revision-id own-id)]
    (with-redefs [sto/get-object unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (t/is (= [2] (mapv :revn (:rows (adjacent)))))
      (th/db-update! :storage-object {:size (dec size)} where)
      (t/is (= [2] (mapv :revn (:rows (adjacent)))))
      (th/db-update! :storage-object {:size (* 5 1024 1024)} where)
      (t/is (= [2] (mapv :revn (:rows (adjacent)))))
      (t/is (= (unavailable 3 0 :over-budget) (get-range ctx 2))))
    (th/db-update! :file-data {:deleted-at (ct/minus (ct/now) (ct/duration "1h"))} {:file-id file-id :id own-id})
    (t/is (= (unavailable 3 0 :base-mismatch) (adjacent)))))

(t/deftest a-system-row-cannot-satisfy-the-adjacent-precondition
  (let [ctx (create-file)
        row (repair-name ctx "System effect")]
    (t/is (= (unavailable 1 0 :base-mismatch)
             (get-range ctx 0 :until 0 :expected-next-revision-id (:id row))))
    (t/is (= [:system] (mapv :origin (:rows (get-range ctx 0)))))))

(t/deftest a-transient-storage-read-failure-is-not-missing-history
  (let [ctx (create-file)
        _   (binding [cf/config (assoc cf/config :file-data-backend "storage")]
              (repair-name ctx "Offloaded"))
        failure (java.sql.SQLTransientException. "Transient object lookup")]
    (with-redefs [sto/get-object-bytes-bounded (fn [& _] (throw failure))]
      (t/is (identical? failure (:error (catch-up ctx 0)))))))

(t/deftest confirmed-absent-storage-bytes-make-the-entire-range-unavailable
  (let [ctx (create-file)
        _   (repair-name ctx "Inline")
        _   (binding [cf/config (assoc cf/config :file-data-backend "storage")]
              (repair-name ctx "Offloaded"))]
    (with-redefs [sto/get-object-bytes-bounded
                  (fn [& _] (throw (ex-info "Missing object bytes" {:code ::stimpl/object-bytes-not-found})))]
      (t/is (= (unavailable 2 0 :history-unavailable) (get-range ctx 0))))))

(t/deftest a-missing-filesystem-root-fails-catch-up
  (let [ctx     (create-file)
        _       (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                  (repair-name ctx "Offloaded"))
        failure (java.nio.file.NoSuchFileException. "Missing storage root")]
    (with-redefs [sto/get-object-bytes-bounded (fn [& _] (throw failure))]
      (t/is (identical? failure (:error (catch-up ctx 0)))))))

(t/deftest a-certified-raw-revision-uses-all-canonical-commits-in-order
  (let [{:keys [file-id] :as ctx} (create-file)
        _       (add-shape ctx)
        earlier (rename-shape ctx "First")
        later   (rename-shape ctx "Last")
        written (-> (save-commits ctx 1 [(th/editor-commit earlier 1) (th/editor-commit later 1)])
                    :result :written peek)
        where   {:file-id file-id :id (:id written)}]
    (write-historical-redo file-id (:id written) [earlier later])
    (th/mark-revision-for-catch-up file-id (:id written) 0)
    (th/db-update! :file-change {:changes nil} where)
    (t/is (= (into earlier later) (-> (catch-up ctx 1) :result :rows first :changes)))
    (th/db-update! :file-data {:deleted-at (ct/minus (ct/now) (ct/duration "1h"))} where)
    (th/db-update! :file-change {:changes (blob/encode (into earlier later))} where)
    (t/is (= (unavailable 2 0 :history-unavailable) (:result (catch-up ctx 1))))))

(t/deftest concurrent-gc-does-not-change-the-snapshot-of-the-range
  (let [{:keys [file-id] :as ctx} (create-file)
        _            (add-shape ctx)
        row-id       (save-marked-rename ctx 1 "Renamed")
        where        {:file-id file-id :id row-id}
        original     (:modified-at (th/db-get :file {:id file-id}))
        later        (ct/plus original (ct/duration "1h"))
        get-bytes    fdata/get-inline-revision-bytes]
    (with-redefs [fdata/get-inline-revision-bytes
                  (fn [& args]
                    ;; The reader already checked the candidates and is about
                    ;; to read their redo. Delete the row from another connection.
                    (th/db-delete! :file-change where)
                    (th/db-delete! :file-data where)
                    (th/db-update! :file {:modified-at later} {:id file-id})
                    (apply get-bytes args))]
      (let [result (get-range ctx 1)]
        (t/is (= [row-id] (mapv :id (:rows result))))
        (t/is (= original (:head-modified-at result)))))
    (t/is (= (unavailable 2 0 :history-unavailable) (:result (catch-up ctx 1))))))

(defn- record-content-reads
  [run]
  (let [reads     (atom [])
        exec      db/exec!
        content   @#'fdata/sql:bounded-inline-revisions
        metadata  sto/get-object
        download  sto/get-object-bytes-bounded]
    (with-redefs [db/exec! (fn [cfg [sql :as query] & [opts]]
                             (when (= content sql) (swap! reads conj :inline))
                             (exec cfg query opts))
                  sto/get-object (fn [storage id & [opts]]
                                   (swap! reads conj :storage-metadata)
                                   (metadata storage id opts))
                  sto/get-object-bytes-bounded (fn [& args]
                                                 (swap! reads conj :storage)
                                                 (apply download args))]
      (run))
    @reads))

(t/deftest revision-budget-and-post-offer-only-count-the-requested-range
  (let [{:keys [file-id] :as ctx} (create-file)
        _        (add-shape ctx)
        row-id   (save-marked-rename ctx 1 "Latest")
        original (th/db-get :file-change {:file-id file-id :id row-id} {::db/remove-deleted false})
        payload  (th/db-get :file-data {:file-id file-id :id (:id original)} {::db/remove-deleted false})]
    (doseq [revn (range 3 130)]
      (th/insert-history (assoc original :id (uuid/next) :revn revn) payload))
    (th/db-update! :file {:revn 129} {:id file-id})
    (let [{:keys [written recovery]} (:result (save ctx 1 (rename-shape ctx "130")))]
      (t/is (= [:catch-up 1 129 128]
               ((juxt :mode :since :until (comp count :required)) recovery)))
      (t/is (= [:inline]
               (record-content-reads
                #(t/is (= 128 (count (:rows (get-range ctx 1 :until 129
                                                       :expected-next-revision-id (-> written peek :id))))))))))
    (t/is (= [:inline]
             (record-content-reads
              #(t/is (= 128 (count (get-in (catch-up ctx 1 :until 129) [:result :rows])))))))
    (t/is (= (unavailable 130 0 :over-budget) (get-range ctx 1)))))

(t/deftest mixed-range-reads-all-inline-payloads-once-and-keeps-revision-order
  (let [ctx (create-file)
        _   (add-shape ctx)
        a   (save-rename ctx 1 "Inline first")
        b   (binding [cf/config (assoc cf/config :file-data-backend "storage")]
              (save-rename ctx 2 "Offloaded"))
        c   (save-rename ctx 3 "Inline last")]
    (t/is (= [:inline :storage-metadata :storage]
             (record-content-reads
              #(let [rows (:rows (get-range ctx 1))]
                 (t/is (= [a b c] (mapv :id rows)))
                 (t/is (= [2 3 4] (mapv :revn rows)))))))
    (t/is (empty? (record-content-reads #(t/is (= [] (:rows (get-range ctx 4)))))))))

(t/deftest sql-transfers-no-inline-payloads-for-an-incomplete-or-oversized-batch
  (let [{:keys [file-id] :as ctx} (create-file)
        id-a  (:id (repair-name ctx "First"))
        id-b  (:id (repair-name ctx "Second"))
        rows  (mapv (fn [id]
                      {:id id :payload-size (alength ^bytes (:data (th/db-get :file-data {:file-id file-id :id id})))})
                    [id-a id-b])
        size  (reduce + (map :payload-size rows))
        exec  db/exec!
        sql   @#'fdata/sql:bounded-inline-revisions
        read  (fn [candidates limit]
                (db/tx-run! th/*system* #(fdata/get-inline-revision-bytes % file-id candidates limit)))]
    (t/is (= #{id-a id-b} (set (keys (read rows size)))))
    (with-redefs [db/exec! (fn [cfg [query :as params] & [opts]]
                             (let [result (exec cfg params opts)]
                               (when (= sql query)
                                 (t/is (empty? result) "JDBC received no payload bytes"))
                               result))]
      (t/testing "the aggregate limit is lower than the actual length"
        (t/is (nil? (read rows (dec size)))))
      (t/testing "one expected size does not match, so no row is sent"
        (t/is (nil? (read (update-in rows [1 :payload-size] inc) (inc size)))))
      (t/testing "a missing ID blocks the whole batch"
        (t/is (nil? (read (assoc-in rows [1 :id] (uuid/next)) size)))))))

(defn- noisy-name
  [seed]
  (let [data (byte-array (* 2 1024 1024))]
    (.nextBytes (Random. (long seed)) data)
    (.encodeToString (Base64/getEncoder) data)))

(defn- get-encoded-payload-size
  [file-id remote-id own-id]
  (:size (th/db-exec-one! ["SELECT sum(coalesce(octet_length(fd.data), so.size)) AS size
                             FROM file_data AS fd LEFT JOIN storage_object AS so ON so.id = fd.storage_object_id
                            WHERE fd.file_id = ? AND fd.id IN (?, ?)"
                           file-id remote-id own-id])))

(t/deftest an-oversized-optimistic-edit-does-not-block-the-post-recovery-offer
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        remote (save-rename ctx 1 "Remote")
        larger (subs (noisy-name 1) 0 8192)]
    (with-redefs [files-update/catch-up-redo-limit 1024]
      (let [out  (:result (save ctx 1 (rename-shape ctx larger)))
            own  (-> out :written peek :id)
            read (get-range ctx 1 :until 2 :expected-next-revision-id own)]
        (t/is (= 3 (-> out :written peek :revn)))
        (t/is (not (contains? out :repair)))
        (t/is (= {:mode :catch-up :since 1 :until 2 :required [{:id remote :revn 2}]}
                 (:recovery out)))
        (t/is (= [remote] (mapv :id (:rows read))))
        (t/is (> (get-encoded-payload-size file-id remote own) 1024))
        (t/is (= (unavailable 3 0 :over-budget) (get-range ctx 2)))))))

(defn- check-mixed-byte-limit
  [remote-name own-name compressed?]
  (let [{:keys [file-id page-id shape-id] :as ctx} (create-file)
        path [:data :pages-index page-id :objects shape-id :name]]
    (binding [cf/config (assoc cf/config :default-blob-version 5)]
      (add-shape ctx)
      (let [row (persist-step ctx #(assoc-in % path remote-name) :derived/repair)
            own (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                  (save-rename ctx 2 own-name))]
        (t/is (= compressed? (> (get-encoded-payload-size file-id (:id row) own) (* 4 1024 1024))))
        (t/is (= [:inline]
                 (record-content-reads #(t/is (= [2] (mapv :revn (:rows (get-range ctx 1 :until 2))))))))
        (t/is (= [:storage-metadata :storage]
                 (record-content-reads #(t/is (= [3] (mapv :revn (:rows (get-range ctx 2))))))))
        (t/is (= [:inline]
                 (record-content-reads
                  #(t/is (= [2] (mapv :revn (:rows (get-range ctx 1 :until 2 :expected-next-revision-id own))))))))
        (t/is (= (if compressed? [] [:inline :storage-metadata :storage])
                 (record-content-reads
                  #(t/is (= (unavailable 3 0 :over-budget) (get-range ctx 1))))))))))

(t/deftest mixed-range-checks-encoded-limit-before-transfer
  (check-mixed-byte-limit (noisy-name 3) (noisy-name 4) true))

(t/deftest mixed-range-checks-the-decoded-limit-of-the-requested-rows
  (let [size (* 9 1024 1024)]
    (check-mixed-byte-limit (.repeat "x" size) (.repeat "y" size) false)))

(t/deftest a-retained-editor-marker-counts-toward-the-decoded-budget
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        row     (repair-name ctx "Small effect")
        where   {:file-id file-id :id (:id row)}
        redo    (into [{:type :validate-shapes :page-id page-id
                        :shape-ids [] :context (.repeat "x" (* 16 1024 1024))}]
                      (:redo-changes row))
        payload (assoc-in {:commits (:commits row)} [:commits 0 :redo-changes] redo)
        bytes   (blob/encode payload {:version 5})]
    (t/is (= (:redo-changes row) (-> (get-range ctx 0) :rows first :changes)))
    (t/is (< (alength ^bytes bytes) (* 4 1024 1024)))
    (th/db-update! :file-data {:data bytes} where)
    (t/is (= (unavailable 1 0 :over-budget) (get-range ctx 0)))))

(defn- assert-single-rename
  [ctx revn id name]
  (t/testing (str "revision " revn " fits alone")
    (let [{:keys [rows] :as result} (:result (catch-up ctx (dec revn) :until revn))]
      (t/is (= (available-range ctx 3 0 revn rows) result))
      (t/is (= [{:revn revn :id id :session-id (:session-id ctx)}]
               (mapv #(dissoc % :changes) rows)))
      ;; Avoid printing multi-MiB names on failure.
      (t/is (true? (= (rename-effect ctx name) (:changes (first rows))))))))

(t/deftest the-compressed-budget-applies-to-all-rows-before-loading-redo
  (let [{:keys [file-id] :as ctx} (create-file)
        remote-name (noisy-name 1)
        own-name    (noisy-name 2)
        over-budget (unavailable 3 0 :over-budget)
        [remote-id own-id]
        (binding [cf/config (assoc cf/config :default-blob-version 5)]
          (add-shape ctx)
          [(save-rename ctx 1 remote-name) (save-rename ctx 2 own-name)])]
    (t/is (< (* 4 1024 1024) (get-encoded-payload-size file-id remote-id own-id)))
    (assert-single-rename ctx 2 remote-id remote-name)
    (assert-single-rename ctx 3 own-id own-name)
    (t/is (empty? (record-content-reads
                   #(t/is (= over-budget (get-range ctx 1))))))
    (t/is (= [:inline]
             (record-content-reads
              #(t/is (= [remote-id] (mapv :id (:rows (get-range ctx 1 :until 2
                                                                :expected-next-revision-id own-id))))))))))

(t/deftest v5-uncompressed-budget-is-cumulative
  (let [{:keys [file-id] :as ctx} (create-file)
        ;; Repetitive names fit the SQL budget but use more than 16 MiB
        ;; when both LZ4 frames are inflated.
        size        (* 9 1024 1024)
        remote-name (.repeat "a" size)
        own-name    (.repeat "b" size)
        over-budget (unavailable 3 0 :over-budget)
        [remote-id own-id]
        (binding [cf/config (assoc cf/config :default-blob-version 5)]
          (add-shape ctx)
          [(save-rename ctx 1 remote-name) (save-rename ctx 2 own-name)])]
    (t/is (<= (get-encoded-payload-size file-id remote-id own-id) (* 4 1024 1024)))
    (assert-single-rename ctx 2 remote-id remote-name)
    (assert-single-rename ctx 3 own-id own-name)
    (t/is (= over-budget (get-range ctx 1)))
    (t/is (= [remote-id] (mapv :id (:rows (get-range ctx 1 :until 2 :expected-next-revision-id own-id)))))))
