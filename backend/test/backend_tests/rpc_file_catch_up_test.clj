;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.rpc-file-catch-up-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.migrations :as fmg]
   [app.common.files.revision-replay :as replay]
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
   [app.storage :as sto]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [promesa.exec.csp :as sp])
  (:import
   java.util.Base64
   java.util.Random))

(defn- with-catch-up
  [next]
  (binding [cf/flags (conj cf/flags :file-catch-up)]
    (next)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset with-catch-up)

(defn- delete-boundary
  [file-id]
  (db/exec! th/*system*
            ["UPDATE file_data SET metadata = metadata - 'catch-up-boundary' WHERE file_id = ? AND id = ?"
             file-id file-id]))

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
    (t/is (= 1 (get-in out [:result :saved-revn])))))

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
    (t/is (= (inc revn) (get-in out [:result :saved-revn])))
    (-> out :result :written first :id)))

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

(defn- unexpected-content-read
  [& _]
  (throw (AssertionError. "Unexpected payload read")))

(t/deftest a-revision-with-scalar-metadata-requires-full-reload
  (let [{:keys [file-id] :as ctx} (create-file)
        row (repair-name ctx "Migrated")]
    (th/db-exec! ["UPDATE file_data SET metadata = '\"scalar\"'::jsonb WHERE file_id = ? AND id = ?"
                  file-id (:id row)])
    (t/is (= {:head 1 :vern 0 :reload true} (get-range ctx 0)))))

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
        _         (t/is (= {:head 1 :vern 0 :reload true} (get-range ctx 1)))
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
    (t/is (= {:head 2 :through 2 :vern 0
              :rows [{:id (:id stored) :revn 2 :origin :system :changes changes}]} out))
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
          range     (get-range ctx 1 :until 2 :confirm-revn 3 :confirm-id edit-id)]
      (t/is (= {:revn 2 :vern 0 :saved-revn 3 :edit-matches-request true
                :written [{:id edit-id :revn 3 :kind :edit}]
                :recovery {:mode :catch-up :since 1 :until 2 :required [{:revn 2 :id step-id}]}}
               saved))
      (t/is (= [[:file-change 2 [step-id] :system nil] [:file-change 3 [edit-id] nil session-id]]
               (mapv (juxt :type :revn :revision-ids :origin :session-id) @events)))
      (t/is (every? :catch-up-verified @events))
      (t/is (= {:set {:revn 2 :migrations (vec (:migrations after))}} (:document-attrs step)))
      (t/is (= {:set {:revn 3 :modified-at (:modified-at after) :has-media-trimmed false}}
               (:document-attrs own)))
      (t/is (= {:revn 3 :id edit-id} (:confirmed-row range)))
      (t/is (= 1 (count (:rows range))))
      (t/is (= [:patch-entry :patch-file-context] (mapv :type (:changes step))))
      (t/is (= (:changes step) (some-> (row 2) :changes blob/decode) (get-in range [:rows 0 :changes])))
      (t/is (= edit (:changes own) (blob/decode (:changes (row 3)))))
      (t/is (= [migration other last-id] (take-last 3 (:migrations after))))
      (t/is (= (vec (:migrations after)) (vec (:migrations replayed))))
      (t/is (patches/same-data? (:data after) (:data replayed)))
      (t/is (= (:rows range) (take 1 (:rows (get-json-range ctx 1))))))))

(t/deftest mixed-recovery-keeps-effects-and-confirms-only-the-adjacent-edit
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
          out    (get-range ctx 1 :until 3 :confirm-revn 4 :confirm-id own-id)
          reload {:head 4 :vern 0 :reload true}]
      (t/is (= {:mode :catch-up :since 1 :until 3 :required [{:id prior :revn 2} {:id (:id row) :revn 3}]}
               (get-in edit [:result :recovery])))
      (t/is (= {:head 4 :through 3 :vern 0 :confirmed-row {:id own-id :revn 4}
                :rows [{:id prior :revn 2 :session-id session-id :changes (rename-shape ctx "Before repair")}
                       {:id (:id row) :revn 3 :origin :system
                        :changes (:redo-changes row) :repaired true :library-change true}]} out))
      (t/is (patches/same-data? (:data after)
                                (:data (reduce #(cpc/process-file-changes %1 (:changes %2) :exact)
                                               base (:rows out)))))
      (t/is (= (:rows out) (take 2 (:rows (get-json-range ctx 1)))))
      (t/is (= reload (get-range ctx 1 :until 3 :confirm-revn 4 :confirm-id (uuid/next))))
      (t/is (= {:head 4 :through 3 :vern 0 :rows [] :confirmed-row {:id own-id :revn 4}}
               (get-range ctx 3 :until 3 :confirm-revn 4 :confirm-id own-id)))
      (t/is (= reload (get-range ctx 3 :until 3 :confirm-revn 4 :confirm-id (uuid/next))))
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
          through   (get-range ctx 0 :until 1 :confirm-id edit-id :confirm-revn 2)
          actual    (get-file ctx)
          apply-row (fn [file row]
                      (cpc/process-file-changes file (transit/decode-str (transit/encode-str (:changes row))) :exact))
          timestamp #(some-> % :data :tokens-lib tokens/get-sets first tokens/get-modified-at inst-ms)]
      (t/is (= [{:id edit-id :revn 2 :kind :edit}] (:written result)))
      (t/is (false? (:edit-matches-request result)))
      (t/is (= {:mode :catch-up :since 0 :until 1 :required [{:id step-id :revn 1}]} (:recovery result)))
      (t/is (= {:id edit-id :revn 2} (:confirmed-row through)))
      (t/is (= [:patch-data] (mapv :type (get-in result [:effective-row :changes]))))
      (t/is (int? (timestamp actual)))
      (when-let [effective (:effective-row result)]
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
        reload  {:head 1 :vern 0 :reload true}]
    (t/is (= "storage" (:backend payload)))
    (t/is (uuid? (:storage-object-id payload)))
    (with-redefs [fdata/resolve-file-data (fn [& _] (throw (AssertionError. "Unbounded payload read")))
                  sto/get-object-bytes (fn [& _] (throw (AssertionError. "Unbounded Storage read")))]
      (th/db-update! :file-change {:changes nil} where)
      (t/is (= (:redo-changes row) (-> (get-range ctx 0) :rows first :changes)
               (-> (get-json-range ctx 0) :rows first :changes)))
      (th/db-update! :storage-object {:deleted-at (ct/now)} {:id (:storage-object-id payload)})
      (t/is (= reload (get-range ctx 0))))))

(t/deftest system-repair-obeys-gates-and-boundary
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (repair-name ctx "Changed")
        reload {:head 1 :vern 0 :reload true}]
    (binding [cf/flags (disj cf/flags :file-catch-up)]
      (t/is (= reload (get-range ctx 0))))
    (t/is (= [1] (mapv :revn (:rows (get-json-range ctx 0)))))
    (t/is (= reload (get-range ctx 0 :vern 1)))
    (delete-boundary file-id)
    (t/is (= reload (get-range ctx 0)))))

(t/deftest system-origin-must-be-proven-before-redo-transfer
  (let [{:keys [file-id] :as ctx} (create-file)
        row    (repair-name ctx "Changed")
        where  {:file-id file-id :id (:id row)}
        reload {:head 1 :vern 0 :reload true}]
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
        reload {:head 1 :vern 0 :reload true}]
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
        reload {:head 2 :vern 0 :reload true}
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
    (t/is (= {:head 1 :vern 0 :reload true} (get-range ctx 0) (get-json-range ctx 0)))))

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
    (t/is (= {:head 1 :vern 0 :reload true} (get-range ctx 0)))))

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
        (t/is (= {:head 2 :vern 0 :reload true} (get-range ctx 1)))
        (do
          (let [out (save ctx 1 (rename-shape ctx "After expiry"))]
            (t/is (= {:mode :reload :since 1 :until 2 :required [{:id (:id row) :revn 2}]}
                     (get-in out [:result :recovery])))))))))

(t/deftest versioned-range-at-the-row-limit-includes-the-confirmation
  (let [ctx (create-file)]
    (add-shape ctx)
    (repair-name ctx "First")
    (dotimes [i 126]
      (save-rename ctx (+ i 2) (str "Edit " i)))
    (let [own   (save-rename ctx 128 "Own")
          valid (get-range ctx 1 :until 128 :confirm-revn 129 :confirm-id own)]
      (t/is (= 127 (count (:rows valid))))
      (t/is (= {:id own :revn 129} (:confirmed-row valid))))
    (let [own (save-rename ctx 129 "Next")]
      (t/is (= 128 (count (:rows (get-range ctx 1 :until 129)))))
      (t/is (= {:head 130 :vern 0 :reload true}
               (get-range ctx 1 :until 129 :confirm-revn 130 :confirm-id own))))))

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
        current {:head 0 :vern 0 :through 0 :rows []}]
    (t/is (= current (:result (catch-up ctx 0))))
    (t/is (= current (get-json-range ctx 0)))
    (t/is (th/ex-of-code? (:error (catch-up ctx 0 :changes-version 1)) :params-validation))
    (t/is (th/ex-of-type? (:error (catch-up other 0)) :not-found))))

(t/deftest legacy-marker-cannot-authorize-a-versioned-row-or-confirmation
  (let [{:keys [file-id page-id shape-id] :as ctx} (create-file)
        _       (add-shape ctx)
        _       (save-rename ctx 1 "First")
        id      (save-rename ctx 2 "Second")
        invalid (conj (rename-shape ctx "Second")
                      {:type :mod-obj :id shape-id :page-id page-id
                       :operations [{:type :patch-applied-tokens :remove [:fill]}]})
        reload  {:head 3 :vern 0 :reload true}]
    ;; Simulate inconsistent storage, not a new proof.
    (th/db-update! :file-data {:data (blob/encode {:commits [{:redo-changes invalid}]})}
                   {:file-id file-id :id id})
    (t/is (= reload (:result (catch-up ctx 1))))
    (t/is (= reload (:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id id))))
    (t/is (= reload (get-json-range ctx 1)))))

(t/deftest conflicting-reader-markers-prevent-legacy-transfer
  (let [{:keys [file-id] :as ctx} (create-file)
        _   (add-shape ctx)
        id  (save-rename ctx 1 "New name")]
    (th/db-exec! ["UPDATE file_data SET metadata = metadata || '{\"changes-version\":1}'::jsonb
                    WHERE file_id = ? AND id = ?" file-id id])
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (t/is (= {:head 2 :vern 0 :reload true} (:result (catch-up ctx 1)))))))

(t/deftest legacy-proof-cannot-cover-a-system-origin-or-a-second-epoch-marker
  (let [{:keys [file-id] :as ctx} (create-file)
        _  (add-shape ctx)
        id (save-rename ctx 1 "New name")]
    (th/db-exec! ["UPDATE file_data SET metadata = metadata || '{\"origin\":\"system\",\"replay-vern\":1}'::jsonb
                    WHERE file_id = ? AND id = ?" file-id id])
    (t/is (= {:head 2 :vern 0 :reload true} (:result (catch-up ctx 1))))
    (t/is (= {:mode :reload} (get-in (save ctx 1 (rename-shape ctx "Later")) [:result :recovery])))))

(t/deftest missing-reader-metadata-cannot-downgrade-a-versioned-predecessor
  (let [{:keys [file-id page-id shape-id] :as ctx} (create-file)
        _      (add-shape ctx)
        patch  {:type :mod-obj :page-id page-id :id shape-id
                :operations [{:type :patch-applied-tokens :set {:fill "brand.primary"}}]}
        saved  (save ctx 1 [patch])
        id     (get-in saved [:result :written 0 :id])]
    (t/is (uuid? id))
    (t/is (= {:head 2 :vern 0 :reload true} (get-range ctx 1)))
    (th/db-delete! :file-data {:file-id file-id :id id})
    (t/is (= {:mode :reload} (get-in (save ctx 1 (rename-shape ctx "Legacy")) [:result :recovery])))))

(t/deftest a-mixed-range-rejects-an-incompatible-ordinary-revision
  (let [{:keys [file-id] :as ctx} (create-file)
        _  (add-shape ctx)
        id (save-rename ctx 1 "Rename")]
    (repair-name ctx "Repair")
    (th/db-update! :file-change {:version (inc fmg/version)} {:file-id file-id :id id})
    (t/is (= {:head 3 :vern 0 :reload true} (get-range ctx 1)))))

(t/deftest replays-exactly-the-file-data-at-through
  (let [ctx   (create-file)
        _     (add-shape ctx)
        base  (get-file ctx)
        redo  (rename-shape ctx "Renamed")
        saved (save ctx 1 redo)
        after (get-file ctx)
        later (save ctx 2 (rename-shape ctx "Later"))
        out   (th/command-raw! (catch-up-params ctx 1 {:until 2}))]
    (t/is (= 3 (get-in later [:result :saved-revn])))
    (t/is (= {:head 3 :vern 0 :through 2
              :rows [{:id (-> saved :result :written first :id)
                      :revn 2 :session-id (:session-id ctx) :changes redo}]}
             out))
    (t/is (= (:data after)
             (reduce #(cpc/process-changes %1 (:changes %2)) (:data base) (:rows out))))
    (t/is (= "no-store" (get-in (meta out) [:app.http/headers "cache-control"])))))

(t/deftest confirms-only-the-exact-adjacent-row
  (let [ctx     (create-file)
        _       (add-shape ctx)
        _       (save ctx 1 (rename-shape ctx "Remote"))
        saved   (save ctx 2 (rename-shape ctx "Own"))
        own-id  (-> saved :result :written first :id)
        out     (:result (catch-up ctx "1" :until "2" :confirm-revn "3" :confirm-id (str own-id)))]
    (t/is (= [2] (mapv :revn (:rows out))))
    (t/is (= {:revn 3 :id own-id} (:confirmed-row out)))
    (t/is (= {:head 3 :vern 0 :reload true}
             (:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id (uuid/next)))))
    (t/is (= {:head 3 :vern 0 :reload true}
             (:result (catch-up ctx 1 :until 1 :confirm-revn 3 :confirm-id own-id))))
    (t/is (th/ex-of-code? (:error (catch-up ctx 1 :until 2 :confirm-revn 3))
                          :params-validation))))

(t/deftest disabled-endpoint-never-answers-up-to-date
  (let [ctx (create-file)
        out (binding [cf/flags (disj cf/flags :file-catch-up)]
              (th/command-raw! (catch-up-params ctx 0 {})))]
    (t/is (= {:head 0 :vern 0 :reload true} out))
    (t/is (= "no-store" (get-in (meta out) [:app.http/headers "cache-control"])))))

(t/deftest a-missing-row-beyond-the-recovery-window-requires-reload
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        saved  (save ctx 1 (rename-shape ctx "Older rename"))
        _      (save ctx 2 (rename-shape ctx "Newer rename"))
        row-id (-> saved :result :written first :id)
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
        (t/is (= {:head 3 :vern 0 :reload true} (:result (catch-up ctx 1))))))))

(t/deftest a-post-offer-can-expire-before-the-confirming-get
  (let [{:keys [file-id] :as ctx} (create-file)
        now    (ct/inst (inst-ms (ct/now)))
        cutoff (ct/minus now (ct/duration "24h"))]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (add-shape ctx)
      (let [remote-id (save-rename ctx 1 "Remote")]
        (th/db-update! :file-change {:created-at (ct/plus cutoff 1)}
                       {:file-id file-id :id remote-id})
        (let [out    (:result (save ctx 1 (rename-shape ctx "Own")))
              own-id (get-in out [:written 0 :id])]
          (t/is (= {:mode :catch-up :since 1 :until 2 :required [{:revn 2 :id remote-id}]}
                   (:recovery out)))
          (t/is (= {:revn 3 :id own-id}
                   (get-in (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id own-id)
                           [:result :confirmed-row])))
          (binding [ct/*clock* (ct/fixed-clock (ct/plus now 2))]
            (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                          sto/get-object-bytes-bounded unexpected-content-read]
              (t/is (= {:head 3 :vern 0 :reload true}
                       (:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id own-id)))))))))))

(t/deftest a-live-confirmation-is-proved-even-if-it-is-older-than-the-missing-deltas
  (let [{:keys [file-id] :as ctx} (create-file)
        now (ct/inst (inst-ms (ct/now)))
        old (ct/minus now (ct/duration "25h"))]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (add-shape ctx)
      (let [remote-id (save-rename ctx 1 "Remote")
            own-id    (save-rename ctx 2 "Own")
            where     {:file-id file-id :id own-id}
            confirmed {:revn 3 :id own-id}
            reload    {:head 3 :vern 0 :reload true}]
        (th/db-update! :file-change {:created-at old} where)
        (let [out (:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id own-id))]
          (t/is (= [remote-id] (mapv :id (:rows out))))
          (t/is (= confirmed (:confirmed-row out))))
        (t/is (= {:head 3 :vern 0 :through 2 :rows [] :confirmed-row confirmed}
                 (:result (catch-up ctx 2 :until 2 :confirm-revn 3 :confirm-id own-id))))
        (t/is (= reload (:result (catch-up ctx 2))))
        (t/is (= reload (:result (catch-up ctx 2 :until 2 :confirm-revn 3 :confirm-id (uuid/next)))))

        (th/db-update! :file-change {:deleted-at old} where)
        (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                      sto/get-object-bytes-bounded unexpected-content-read]
          (t/is (= reload (:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id own-id)))))))))

(t/deftest a-decode-failure-returns-reload-instead-of-a-partial-range
  (let [ctx (create-file)
        _   (add-shape ctx)
        _   (save-rename ctx 1 "First")
        _   (save-rename ctx 2 "Second")]
    (with-redefs [blob/decode-bounded
                  (let [calls (atom 0)
                        orig  blob/decode-bounded]
                    (fn [data limit]
                      (if (= 2 (swap! calls inc))
                        (throw (ex-info "blob too large" {:type :blob-too-large}))
                        (orig data limit))))]
      (t/is (= {:head 3 :vern 0 :reload true}
               (:result (catch-up ctx 1)))))))

(t/deftest a-confirmed-decode-failure-does-not-return-a-partial-range
  (let [ctx    (create-file)
        _      (add-shape ctx)
        _      (save-rename ctx 1 "First")
        own-id (save-rename ctx 2 "Second")]
    (with-redefs [blob/decode-bounded
                  (let [calls (atom 0)
                        orig  blob/decode-bounded]
                    (fn [data limit]
                      (if (= 2 (swap! calls inc))
                        (throw (ex-info "blob too large" {:type :blob-too-large}))
                        (orig data limit))))]
      (t/is (= {:head 3 :vern 0 :reload true}
               (:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id own-id)))))))

(t/deftest a-valid-empty-range-does-not-depend-on-the-age-of-the-file
  (let [{:keys [file-id] :as ctx} (create-file)
        old (ct/minus (ct/now) (ct/duration "48h"))]
    (th/db-update! :file {:created-at old :modified-at old} {:id file-id})
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (t/is (= {:head 0 :vern 0 :through 0 :rows []} (:result (catch-up ctx 0)))))))

(t/deftest zero-vern-without-proof-cannot-answer-up-to-date
  (let [ctx (create-file)]
    (t/is (= {:head 0 :vern 0 :through 0 :rows []} (:result (catch-up ctx 0))))
    (delete-boundary (:file-id ctx))
    (t/is (= {:head 0 :vern 0 :reload true} (:result (catch-up ctx 0))))))

(t/deftest genesis-can-start-at-a-nonzero-revision
  (let [ctx (create-file :revn 12)]
    (t/is (= {:head 12 :vern 0 :through 12 :rows []} (:result (catch-up ctx 12))))
    (t/is (= {:head 12 :vern 0 :reload true} (:result (catch-up ctx 11))))))

(t/deftest authenticated-outsiders-cannot-read-the-head
  (let [ctx (create-file)
        stranger (:id (th/create-profile* 2))
        out (catch-up (assoc ctx :profile-id stranger) 0)]
    (t/is (nil? (:result out)))
    (t/is (th/ex-of-type? (:error out) :not-found))))

(t/deftest does-not-replay-updates-that-notify-library-subscribers
  (let [ctx   (create-file :is-shared true)
        _     (add-shape ctx)
        saved (save ctx 1 (rename-shape ctx "Shared rename"))]
    (t/is (= 2 (get-in saved [:result :saved-revn])))
    (t/is (= {:head 2 :vern 0 :reload true}
             (:result (catch-up ctx 1))))))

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
    (t/is (= {:head 0 :vern 0 :reload true} (:result (catch-up ctx 1))))
    (t/is (= {:head 0 :vern 0 :reload true} (:result (catch-up ctx 0 :until 1))))
    (t/is (= {:head 0 :vern 0 :reload true} (:result (catch-up ctx 1 :until 0))))
    (t/is (= {:head 0 :vern 0 :reload true} (:result (catch-up ctx 0 :vern 1))))
    (t/is (th/ex-of-code? (:error (catch-up ctx -1)) :params-validation))))

(t/deftest a-restored-file-needs-a-durable-boundary-for-that-vern
  (let [{:keys [file-id profile-id] :as ctx} (create-file)
        _        (add-shape ctx)
        snapshot (th/command! {::th/type :create-file-snapshot
                               ::rpc/profile-id profile-id
                               :file-id file-id
                               :label "before-restore"})
        snap-id  (get-in snapshot [:result :id])
        _        (save-rename ctx 1 "After snapshot")
        _        (t/is (uuid? snap-id))
        restored (th/command! {::th/type :restore-file-snapshot
                               ::rpc/profile-id profile-id
                               :file-id file-id
                               :id snap-id})
        _        (t/is (nil? (:error restored)))
        file     (th/db-get :file {:id file-id})
        vern     (:vern file)
        revn     (:revn file)]
    (t/is (pos? vern))
    (t/is (= 3 revn))
    (t/is (= {:head 3 :vern vern :reload true} (:result (catch-up ctx 2 :vern vern))))
    (t/is (= {:head 3 :vern vern :reload true} (:result (catch-up ctx 3 :vern 0))))
    (t/is (= {:head 3 :vern vern :reload true} (:result (catch-up ctx 2 :until 2 :vern vern))))
    (t/is (= {:head 3 :vern vern :through 3 :rows []}
             (:result (catch-up ctx 3 :vern vern))))

    (save-rename (assoc ctx :vern vern) 3 "New epoch")
    (t/is (= [4] (mapv :revn (get-in (catch-up ctx 3 :vern vern) [:result :rows]))))))

(t/deftest a-pending-migration-needs-a-retained-revision-before-catch-up
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        _      (save-rename ctx 1 "Before migration")
        reload {:head 2 :vern 0 :reload true}]
    (th/db-delete! :file-migration {:file-id file-id :name (last fmg/available-migrations)})
    (t/is (= reload (:result (catch-up ctx 1))))
    (let [out       (save ctx 2 (rename-shape ctx "On top of migration"))
          migration (th/db-get :file-change {:file-id file-id :kind fchanges/revision-kind :revn 3})
          edit      (get-in out [:result :written 0 :id])
          result    (get-range ctx 2 :until 3 :confirm-id edit :confirm-revn 4)]
      (t/is (= 4 (get-in out [:result :saved-revn])))
      (t/is (= {:mode :catch-up :since 2 :until 3 :required [(select-keys migration [:id :revn])]}
               (get-in out [:result :recovery])))
      (t/is (= {:id edit :revn 4} (:confirmed-row result)))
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
      (t/is (= 2 (get-in out [:result :saved-revn])))
      (t/is (false? (get-in out [:result :edit-matches-request])))
      (t/is (= {:mode :none} (get-in out [:result :recovery])))
      (t/is (= (blob/decode (:changes row)) (get-in out [:result :effective-row :changes])))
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
          effect   (:effective-row result)
          after    (get-file ctx)]
      (t/is (= {:mode :wait :since 1 :until 2 :required [(select-keys previous [:id :revn])]}
               (:recovery result)))
      (t/is (false? (:edit-matches-request result)))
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
          effect (:effective-row result)
          event  (first @events)
          after  (read-stored-file ctx)]
      (t/is (th/success? out))
      (t/is (= revn (:revn result)))
      (t/is (= vern (:vern result) (:vern after)))
      (t/is (= (inc revn) (:saved-revn result) (:revn after)))
      (t/is (= [{:id id :revn (inc revn) :kind :edit}] (:written result)))
      (t/is (false? (:edit-matches-request result)))
      (t/is (= (transit/encode-str (:changes row))
               (transit/encode-str (get-in (get-json-range ctx revn) [:rows 0 :changes]))))
      (t/is (= {:id id :revn (inc revn) :session-id session-id}
               (dissoc row :changes :repaired :library-change)))
      (t/is (= [:file-change session-id [id] true] ((juxt :type :session-id :revision-ids :catch-up-verified) event)))
      (t/is (= {:id id :revn (inc revn) :vern vern} (dissoc effect :changes)))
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
    (t/is (= 1 (get-in (save ctx 0 [{:type :add-color :color color}]) [:result :saved-revn])))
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
    (t/is (= 1 (get-in (save ctx 0 [{:type :add-typography :typography style}]) [:result :saved-revn])))
    (let [saved (save-generated ctx date [{:type :mod-typography :typography (assoc style :font-size "24")}])]
      (t/is (= (ct/inst date) (get-in saved [:file :data :typographies id :modified-at]))))))

(defn- check-cleared-tokens-lib
  [changes]
  (let [{:keys [file-id] :as ctx} (create-file)
        base    (read-stored-file ctx)
        out     (save ctx 0 changes)
        result  (:result out)
        id      (get-in result [:written 0 :id])
        where   {:file-id file-id :id id}
        payload (some-> (th/db-get :file-data where) :data blob/decode)
        after   (read-stored-file ctx)]
    (t/is (th/success? out))
    (t/is (= 1 (:saved-revn result)))
    (t/is (not (contains? (:data base) :tokens-lib)))
    (t/is (not (contains? (:data after) :tokens-lib)))
    (when (some? payload)
      (t/is (= [] (get-in payload [:commits 0 :redo-changes])))
      (let [played (replay/apply-revision base payload)]
        (t/is (not (contains? (:data played) :tokens-lib)))
        (assert-same-file after played)))
    (t/is (nil? (:changes (th/db-get :file-change where))))
    (t/is (not (contains? result :effective-row)))))

(t/deftest clearing-an-absent-tokens-lib-records-the-normalized-effect
  (check-cleared-tokens-lib [{:type :set-tokens-lib :tokens-lib nil}]))

(t/deftest assigning-and-clearing-a-tokens-lib-records-the-normalized-effect
  (check-cleared-tokens-lib [{:type :set-tokens-lib :tokens-lib (tokens/make-tokens-lib)}
                             {:type :set-tokens-lib :tokens-lib nil}]))

(t/deftest partial-save-keeps-the-normalized-effect-of-the-accepted-prefix
  (let [{:keys [file-id page-id shape-id] :as ctx} (create-file)
        _       (add-shape ctx)
        base    (read-stored-file ctx)
        clear   {:type :set-tokens-lib :tokens-lib nil}
        bad     {:type :mod-obj :page-id page-id :id shape-id
                 :operations [{:type :set :attr :frame-id :val (uuid/next)}]}
        prefix  (th/editor-commit [clear] 1)
        suffix  (th/editor-commit [bad] 1)
        out     (binding [cf/flags (conj cf/flags :file-validation)]
                  (save-commits ctx 1 [prefix suffix]))
        result  (:result out)
        id      (get-in result [:written 0 :id])
        where   {:file-id file-id :id id}
        payload (some-> (th/db-get :file-data where) :data blob/decode)
        after   (read-stored-file ctx)]
    (t/is (th/success? out))
    (t/is (= 2 (:saved-revn result)))
    (t/is (= [(:commit-id suffix)] (get-in result [:rejected :commit-ids])))
    (t/is (= [(:commit-id prefix)] (mapv :id (:source-commits payload))))
    (t/is (= [] (get-in payload [:commits 0 :redo-changes])))
    (t/is (nil? (:changes (th/db-get :file-change where))))
    (when payload
      (assert-same-file after (replay/apply-revision base payload)))))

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
      (t/is (= 1 (get-in (save ctx 0 (component-creation ctx)) [:result :saved-revn]))))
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

(t/deftest cancelled-component-renames-retain-an-empty-effect-without-certifying-it
  (let [{:keys [ms component-id file-id] :as ctx} (create-component)
        base    (read-stored-file ctx)
        redo    [{:type :mod-component :id component-id :name "New"}
                 {:type :mod-component :id component-id :name "Button"}]
        result  (binding [ct/*clock* (ct/fixed-clock ms)]
                  (:result (save ctx 1 redo)))
        where   {:file-id file-id :id (get-in result [:written 0 :id])}
        payload (blob/decode (:data (th/db-get :file-data where)))]
    (t/is (= 2 (:saved-revn result)))
    (t/is (= {:mode :reload} (:recovery result)))
    (t/is (not (contains? result :effective-row)))
    (t/is (nil? (:changes (th/db-get :file-change where))))
    (t/is (= [] (get-in payload [:commits 0 :redo-changes])))
    (binding [ct/*clock* (ct/fixed-clock (inc ms))]
      (assert-same-file (read-stored-file ctx) (replay/apply-revision base payload)))))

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
    (t/is (true? (:edit-matches-request result)))
    (t/is (not (contains? result :effective-row)))
    (t/is (= ms (get-component-date (read-stored-file ctx) ctx)))))

(t/deftest an-explicit-component-date-equal-to-the-base-still-writes-the-reception-time
  (let [{:keys [ms component-id] :as ctx} (create-component)
        redo  [{:type :mod-component :id component-id :modified-at (ct/inst ms)}]
        saved (save-generated ctx (inc ms) redo)]
    (t/is (= (inc ms) (get-component-date (:file saved) ctx)))
    (t/is (= (ct/inst (inc ms)) (get-in saved [:effect :changes 0 :set :modified-at])))))

(t/deftest unchanged-child-name-does-not-resolve-an-empty-effect
  (let [{:keys [page-id shape-id] :as ctx} (create-component)
        name   (get-in (read-stored-file ctx) [:data :pages-index page-id :objects shape-id :name])
        result (binding [cf/flags (conj cf/flags :file-schema-validation)]
                 (:result (save ctx 1 (rename-shape ctx name))))]
    (t/is (= 2 (:saved-revn result)))
    (t/is (true? (:edit-matches-request result)))
    (t/is (not (contains? result :effective-row)))))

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

(t/deftest ordinary-rename-needs-neither-migration-nor-a-resolved-diff
  (let [ctx    (create-file :is-shared false)
        reject (fn [& _] (throw (ex-info "Unexpected full-file work" {})))]
    (add-shape ctx)
    (with-redefs [fmg/migrate-file reject
                  frev/resolve-edit reject]
      (let [result (:result (save ctx 1 (rename-shape ctx "Plain")))]
        (t/is (= 2 (:saved-revn result)))
        (t/is (true? (:edit-matches-request result)))
        (t/is (not (contains? result :effective-row)))))))

(defn- token-set-change
  [id name]
  {:type :set-token-set :id id :attrs {:id id :name name}})

(defn- theme-change
  [id name]
  {:type :set-token-theme :id id :attrs {:id id :name name :sets #{"Brand"}}})

(defn- check-legacy-generated
  [{:keys [file-id profile-id session-id] :as ctx} grouped? changes]
  (let [{:keys [revn vern] :as base} (read-stored-file ctx)
        commit-id (uuid/next)
        ms        (inst-ms (ct/now))
        out       (binding [ct/*clock* (ct/fixed-clock ms)]
                    (th/command! (cond-> {::th/type :update-file
                                          ::rpc/profile-id profile-id
                                          :id file-id :session-id session-id
                                          :revn revn :vern vern :features cfeat/supported-features}
                                   grouped? (assoc :changes-with-metadata [{:commit-id commit-id :changes changes}])
                                   (not grouped?) (assoc :changes changes))))
        result    (:result out)
        after     (read-stored-file ctx)
        row       (th/db-get :file-change {:file-id file-id :kind fchanges/revision-kind :revn (inc revn)})
        payload   (some-> (th/db-get :file-data {:file-id file-id :id (:id row)}) :data blob/decode)]
    (t/is (th/success? out))
    (t/is (= #{:revn :lagged :reload} (set (keys result))))
    (t/is (true? (:reload result)))
    (t/is (= (inc revn) (:revn after)))
    (t/is (nil? (:changes row)))
    (t/is (not-any? #(= (:id row) (:id %)) (:lagged result)))
    (t/is (seq (get-in payload [:commits 0 :redo-changes])))
    (when grouped?
      (t/is (= commit-id (get-in payload [:source-commits 0 :id]))))
    (when (some? payload)
      (binding [ct/*clock* (ct/fixed-clock (inc ms))]
        (with-redefs [uuid/next (constantly (uuid/custom 100))]
          (assert-same-file after (replay/apply-revision base payload)))))))

(t/deftest legacy-flat-component-creation-records-the-generated-date
  (let [ctx (component-context)]
    (check-legacy-generated ctx false (component-creation ctx))))

(t/deftest legacy-grouped-component-creation-records-the-generated-date
  (let [ctx (component-context)]
    (check-legacy-generated ctx true (component-creation ctx))))

(defn- check-legacy-generated-theme
  [grouped?]
  (let [ctx (create-file)]
    (t/is (= 1 (get-in (save ctx 0 [(token-set-change (uuid/next) "Brand")]) [:result :saved-revn])))
    (check-legacy-generated ctx grouped? [(theme-change (uuid/next) "Light")])))

(t/deftest legacy-flat-theme-creation-records-the-generated-values
  (check-legacy-generated-theme false))

(t/deftest legacy-grouped-theme-creation-records-the-generated-values
  (check-legacy-generated-theme true))

(t/deftest legacy-theme-update-keeps-the-new-date-despite-a-supplied-date
  (let [ctx   (create-file)
        id    (uuid/next)
        theme (update (theme-change id "Light") :attrs assoc
                      :external-id "light" :modified-at (ct/inst 1000))]
    (t/is (= 1 (get-in (save ctx 0 [(token-set-change (uuid/next) "Brand") theme]) [:result :saved-revn])))
    (check-legacy-generated ctx true [(assoc-in theme [:attrs :description] "Updated")])))

(t/deftest updating-a-fully-specified-theme-records-the-new-date
  (let [ctx   (create-file)
        id    (uuid/next)
        date  (inst-ms (ct/now))
        theme (update (theme-change id "Light") :attrs assoc
                      :external-id "light" :modified-at (ct/inst 1000))]
    (t/is (= 1 (get-in (save ctx 0 [(token-set-change (uuid/next) "Brand") theme]) [:result :saved-revn])))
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
    (t/is (= 1 (get-in opened [:result :saved-revn])))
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
    (t/is (= 1 (get-in opened [:result :saved-revn])))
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
      (t/is (true? (:edit-matches-request result)))
      (t/is (not (contains? result :effective-row))))))

(t/deftest replacing-the-library-with-supplied-values-keeps-editor-redo
  (let [ctx    (create-file)
        lib    (tokens/add-set (tokens/make-tokens-lib) (tokens/make-token-set :name "Brand"))
        result (:result (save ctx 0 [{:type :set-tokens-lib :tokens-lib lib} (active-sets)]))]
    (t/is (true? (:edit-matches-request result)))
    (t/is (not (contains? result :effective-row)))))

(t/deftest assigning-a-fully-specified-set-does-not-resolve-the-library
  (let [ctx    (create-file)
        id     (uuid/next)
        _      (save ctx 0 [(active-sets)])
        change (assoc-in (token-set-change id "Brand") [:attrs :modified-at] (ct/inst 1000))
        result (:result (save ctx 1 [change (active-sets id)]))]
    (t/is (true? (:edit-matches-request result)))
    (t/is (not (contains? result :effective-row)))))

(t/deftest assigning-a-fully-specified-new-theme-does-not-resolve-the-library
  (let [ctx    (create-file)
        _      (save ctx 0 [(token-set-change (uuid/next) "Brand")])
        change (update (theme-change (uuid/next) "Light") :attrs assoc
                       :external-id "external" :modified-at (ct/inst 1000))
        result (:result (save ctx 1 [change]))]
    (t/is (true? (:edit-matches-request result)))
    (t/is (not (contains? result :effective-row)))))

(t/deftest a-theme-with-a-supplied-date-still-needs-its-generated-external-id
  (let [ctx    (create-file)
        _      (save ctx 0 [(token-set-change (uuid/next) "Brand")])
        id     (uuid/next)
        change (assoc-in (theme-change id "Light") [:attrs :modified-at] (ct/inst 1000))
        saved  (save-generated ctx (inst-ms (ct/now)) [change])
        theme  (tokens/get-theme (get-in saved [:file :data :tokens-lib]) id)]
    (t/is (uuid? (uuid/parse* (:external-id theme))))
    (t/is (= 1000 (inst-ms (:modified-at theme))))))

(t/deftest mixed-token-and-main-instance-edit-invalidates-only-the-team
  (let [{:keys [file-id session-id ms] :as ctx} (component-context :is-shared true)
        set-id (uuid/next)]
    (binding [ct/*clock* (ct/fixed-clock (dec ms))]
      (save ctx 0 (component-creation ctx)))
    (let [redo   (conj (rename-shape ctx "Child") (token-set-change set-id "Brand"))
          saved  (save-generated ctx ms redo)
          events (:events saved)]
      (t/is (= ms (get-component-date (:file saved) ctx)))
      (t/is (= [:patch-data :patch-entry :patch-entry] (mapv :type (get-in saved [:effect :changes]))))
      (t/is (= [:file-change :file-invalidated] (mapv :type events)))
      (t/is (= {:type :file-invalidated :session-id session-id :file-id file-id
                :revn 2 :vern 0 :library-change true}
               (second events))))))

(t/deftest oversized-token-result-keeps-the-acknowledgement-and-exact-history
  (let [{:keys [file-id] :as ctx} (create-file)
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
    (t/is (= [{:id id :revn 1 :kind :edit}] (:written result)))
    (t/is (= 1 (:saved-revn result) (:revn after)))
    (t/is (= {:mode :reload} (:recovery result)))
    (t/is (= received-at (:received-at result) (get-in payload [:source-commits 0 :received-at])))
    (t/is (not (contains? result :effective-row)))
    (t/is (= [:file-invalidated] (mapv :type @events)))
    (binding [ct/*clock* (ct/fixed-clock (ct/plus received-at 1000))]
      (assert-same-file after (replay/apply-revision base payload)))
    (t/is (= (vec stored) (vec (:data (th/db-get :file-data where)))))))

(t/deftest gaps-and-unproved-rows-never-return-partial-deltas
  (let [{:keys [file-id] :as ctx} (create-file)
        _       (add-shape ctx)
        first   (save-rename ctx 1 "First")
        second  (binding [cf/flags (disj cf/flags :file-catch-up)]
                  (save-rename ctx 2 "Second"))
        reload  {:head 3 :vern 0 :reload true}]
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (t/is (= reload (:result (catch-up ctx 1))))
      (t/is (= reload (:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id second))))
      (th/db-delete! :file-change {:file-id file-id :id first})
      (t/is (= reload (:result (catch-up ctx 1)))))))

(t/deftest catch-up-uses-kind-to-exclude-even-unlabeled-snapshots
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        remote (save-rename ctx 1 "Remote")
        own-id (binding [cf/flags (disj cf/flags :auto-file-snapshot)]
                 (save-rename ctx 2 "Own"))]
    (th/db-insert! :file-change {:file-id file-id :revn 2 :kind fchanges/snapshot-kind})
    (th/db-insert! :file-change {:file-id file-id :revn 3 :kind fchanges/snapshot-kind :label "Snapshot"})
    (t/is (= {:revn 3 :id own-id}
             (get-in (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id own-id)
                     [:result :confirmed-row])))
    (t/is (= [[2 remote] [3 own-id]]
             (mapv (juxt :revn :id) (get-in (catch-up ctx 1) [:result :rows]))))
    (th/db-delete! :file-change {:file-id file-id :id remote})
    (with-redefs [fdata/get-inline-revision-bytes unexpected-content-read
                  sto/get-object-bytes-bounded unexpected-content-read]
      (t/is (= {:head 3 :vern 0 :reload true} (:result (catch-up ctx 1)))))))

(t/deftest row-expiry-and-payload-eligibility-are-checked-independently
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        row-id (save-rename ctx 1 "Renamed")
        where  {:file-id file-id :id row-id}
        reload {:head 2 :vern 0 :reload true}]
    (t/is (= [2] (mapv :revn (get-in (catch-up ctx 1) [:result :rows]))))

    (th/db-update! :file-change {:deleted-at (ct/minus (ct/now) (ct/duration "1h"))} where)
    (t/is (= reload (:result (catch-up ctx 1))))
    (th/db-update! :file-change {:deleted-at nil} where)

    (th/db-update! :file-data {:deleted-at (ct/minus (ct/now) (ct/duration "1h"))} where)
    (t/is (= reload (:result (catch-up ctx 1))))
    (th/db-update! :file-data {:deleted-at nil :type "snapshot"} where)
    (t/is (= reload (:result (catch-up ctx 1))))
    (th/db-delete! :file-data where)
    (t/is (= reload (:result (catch-up ctx 1))))))

(t/deftest an-eligible-revision-only-stores-the-vern-marker
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        row-id (save-rename ctx 1 "Renamed")
        row    (th/db-get :file-data {:file-id file-id :id row-id})]
    (t/is (= {:catch-up-vern 0} (fdata/decode-metadata (:metadata row))))
    (t/is (= [row-id] (mapv :id (get-in (catch-up ctx 1) [:result :rows]))))))

(t/deftest raw-redo-with-shape-validation-cannot-prove-catch-up
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        _        (add-shape ctx)
        prior-id (save-rename ctx 1 "Peer")
        changes  (conj (rename-shape ctx "Local")
                       {:type :validate-shapes :page-id page-id :shape-ids [] :context "test"})
        result   (:result (save ctx 1 changes))
        row-id   (get-in result [:written 0 :id])
        where    {:file-id file-id :id row-id}
        payload  (th/db-get :file-data where)
        reload   {:head 3 :vern 0 :reload true}]
    (t/is (= 3 (:saved-revn result)))
    (t/is (true? (:edit-matches-request result)))
    (t/is (= {:mode :wait :since 1 :until 2 :required [{:id prior-id :revn 2}]}
             (:recovery result)))
    (t/is (not (contains? (fdata/decode-metadata (:metadata payload)) :catch-up-vern)))
    (t/is (= reload (:result (catch-up ctx 2))))
    ;; A contradictory marker cannot override the decoded redo, even when
    ;; the row is only used for confirmation.
    (db/exec! th/*system*
              ["UPDATE file_data SET metadata = '{\"catch-up-vern\":0}' WHERE file_id = ? AND id = ?"
               file-id row-id])
    (t/is (= reload (:result (catch-up ctx 2))))
    (t/is (= reload (:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id row-id))))))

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

(t/deftest offloaded-confirmation-must-match-its-registered-size
  (let [{:keys [file-id] :as ctx} (create-file)
        _        (add-shape ctx)
        _        (save-rename ctx 1 "Missing")
        own-id   (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                   (save-rename ctx 2 "Own"))
        payload  (th/db-get :file-data {:file-id file-id :id own-id})
        where    {:id (:storage-object-id payload)}
        size     (:size (th/db-get :storage-object where))
        confirm  #(:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id own-id))
        reload   {:head 3 :vern 0 :reload true}]
    (t/is (= {:id own-id :revn 3} (:confirmed-row (confirm))))
    (th/db-update! :storage-object {:size (dec size)} where)
    (t/is (= reload (confirm)))
    (th/db-update! :storage-object {:size (inc size)} where)
    (t/is (= reload (confirm)))))

(t/deftest a-certified-raw-revision-uses-all-canonical-commits-in-order
  (let [{:keys [file-id] :as ctx} (create-file)
        _       (add-shape ctx)
        earlier (rename-shape ctx "First")
        later   (rename-shape ctx "Last")
        written (-> (save-commits ctx 1 [(th/editor-commit earlier 1) (th/editor-commit later 1)])
                    :result :written peek)
        where   {:file-id file-id :id (:id written)}]
    (th/db-update! :file-change {:changes nil} where)
    (t/is (= (into earlier later) (-> (catch-up ctx 1) :result :rows first :changes)))
    (th/db-delete! :file-data where)
    (th/db-update! :file-change {:changes (blob/encode (into earlier later))} where)
    (t/is (= {:head 2 :vern 0 :reload true} (:result (catch-up ctx 1))))))

(t/deftest concurrent-gc-does-not-change-the-snapshot-of-the-range
  (let [{:keys [file-id] :as ctx} (create-file)
        _            (add-shape ctx)
        row-id       (save-rename ctx 1 "Renamed")
        where        {:file-id file-id :id row-id}
        get-bytes    fdata/get-inline-revision-bytes]
    (with-redefs [fdata/get-inline-revision-bytes
                  (fn [& args]
                    ;; The reader already checked the candidates and is about
                    ;; to read their redo. Delete the row from another connection.
                    (th/db-delete! :file-change where)
                    (th/db-delete! :file-data where)
                    (apply get-bytes args))]
      (t/is (= [row-id] (mapv :id (get-in (catch-up ctx 1) [:result :rows])))))
    (t/is (= {:head 2 :vern 0 :reload true} (:result (catch-up ctx 1))))))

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

(t/deftest revision-budget-includes-the-confirmed-row
  (let [{:keys [file-id] :as ctx} (create-file)
        _        (add-shape ctx)
        _        (save-rename ctx 1 "Latest")
        original (th/db-get :file-change {:file-id file-id :revn 2} {::db/remove-deleted false})
        payload  (th/db-get :file-data {:file-id file-id :id (:id original)} {::db/remove-deleted false})
        last-id  (uuid/next)]
    (doseq [revn (range 3 131)]
      (let [id (if (= 130 revn) last-id (uuid/next))]
        (th/db-insert! :file-change (assoc original :id id :revn revn))
        (th/db-insert! :file-data (assoc payload :id id))))
    (th/db-update! :file {:revn 130} {:id file-id})
    (t/is (= [:inline]
             (record-content-reads
              #(t/is (= 128 (count (get-in (catch-up ctx 1 :until 129) [:result :rows])))))))
    (t/is (= {:head 130 :vern 0 :reload true}
             (:result (catch-up ctx 1 :until 129 :confirm-revn 130 :confirm-id last-id))))
    (t/is (= {:head 130 :vern 0 :reload true} (:result (catch-up ctx 1))))))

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

(defn- check-mixed-byte-limit
  [remote-name own-name compressed?]
  (let [{:keys [file-id page-id shape-id] :as ctx} (create-file)
        path   [:data :pages-index page-id :objects shape-id :name]
        reload {:head 3 :vern 0 :reload true}]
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
        (t/is (= (if compressed? [] [:inline :storage-metadata :storage])
                 (record-content-reads
                  #(t/is (true? (= reload (get-range ctx 1 :until 2 :confirm-revn 3 :confirm-id own)))))))))))

(t/deftest mixed-range-checks-encoded-limit-before-transfer
  (check-mixed-byte-limit (noisy-name 3) (noisy-name 4) true))

(t/deftest mixed-range-checks-decoded-limit-including-confirmation
  (let [size (* 9 1024 1024)]
    (check-mixed-byte-limit (.repeat "x" size) (.repeat "y" size) false)))

(t/deftest a-retained-editor-marker-counts-toward-the-decoded-budget
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        row     (repair-name ctx "Small effect")
        where   {:file-id file-id :id (:id row)}
        payload {:commits [{:redo-changes (into [{:type :validate-shapes :page-id page-id
                                                  :shape-ids [] :context (.repeat "x" (* 16 1024 1024))}]
                                                (:redo-changes row))}]}
        bytes   (blob/encode payload {:version 5})]
    (t/is (= (:redo-changes row) (-> (get-range ctx 0) :rows first :changes)))
    (t/is (< (alength ^bytes bytes) (* 4 1024 1024)))
    (th/db-update! :file-data {:data bytes} where)
    (t/is (= {:head 1 :vern 0 :reload true} (get-range ctx 0)))))

(defn- assert-single-rename
  [ctx revn id name]
  (t/testing (str "revision " revn " fits alone")
    (let [{:keys [rows] :as result} (:result (catch-up ctx (dec revn) :until revn))]
      (t/is (= {:head 3 :vern 0 :through revn} (dissoc result :rows)))
      (t/is (= [{:revn revn :id id :session-id (:session-id ctx)}]
               (mapv #(dissoc % :changes) rows)))
      ;; Avoid printing multi-MiB names on failure.
      (t/is (true? (= (rename-shape ctx name) (:changes (first rows))))))))

(t/deftest the-compressed-budget-applies-to-all-rows-before-loading-redo
  (let [{:keys [file-id] :as ctx} (create-file)
        remote-name (noisy-name 1)
        own-name    (noisy-name 2)
        reload      {:head 3 :vern 0 :reload true}
        [remote-id own-id]
        (binding [cf/config (assoc cf/config :default-blob-version 5)]
          (add-shape ctx)
          [(save-rename ctx 1 remote-name) (save-rename ctx 2 own-name)])]
    (t/is (< (* 4 1024 1024) (get-encoded-payload-size file-id remote-id own-id)))
    (assert-single-rename ctx 2 remote-id remote-name)
    (assert-single-rename ctx 3 own-id own-name)
    (t/is (empty? (record-content-reads
                   #(t/is (= reload (:result (catch-up ctx 1)))))))
    (t/testing "the confirmation counts even though its delta is not returned"
      (t/is (empty? (record-content-reads
                     #(t/is (= reload (:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id own-id))))))))))

(t/deftest v5-uncompressed-budget-is-cumulative
  (let [{:keys [file-id] :as ctx} (create-file)
        ;; Repetitive names fit the SQL budget but use more than 16 MiB
        ;; when both LZ4 frames are inflated.
        size        (* 9 1024 1024)
        remote-name (.repeat "a" size)
        own-name    (.repeat "b" size)
        reload      {:head 3 :vern 0 :reload true}
        [remote-id own-id]
        (binding [cf/config (assoc cf/config :default-blob-version 5)]
          (add-shape ctx)
          [(save-rename ctx 1 remote-name) (save-rename ctx 2 own-name)])]
    (t/is (<= (get-encoded-payload-size file-id remote-id own-id) (* 4 1024 1024)))
    (assert-single-rename ctx 2 remote-id remote-name)
    (assert-single-rename ctx 3 own-id own-name)
    (t/is (= reload (:result (catch-up ctx 1))))
    (t/testing "the confirmation counts even though its delta is not returned"
      (t/is (= reload (:result (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id own-id)))))))
