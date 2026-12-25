;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-file-update-repair-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.changes :as cpc]
   [app.common.files.repair :as cfr]
   [app.common.files.validate :as cfv]
   [app.common.json :as json]
   [app.common.schema :as sm]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-snapshots :as fsnap]
   [app.http :as http]
   [app.http.content-negotiation :as cnegot]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.metrics :as mtx]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.files-update :as files-update]
   [app.srepl.procs.file-repair :as file-repair]
   [app.storage :as-alias sto]
   [app.storage.impl :as stimpl]
   [app.storage.s3 :as-alias s3]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [yetti.adapter :as yt])
  (:import
   io.prometheus.client.CollectorRegistry
   io.undertow.Undertow
   io.undertow.Undertow$ListenerInfo
   java.net.http.HttpClient
   java.net.http.HttpRequest
   java.net.http.HttpRequest$BodyPublishers
   java.net.http.HttpResponse$BodyHandlers
   java.net.InetSocketAddress
   java.net.URI
   java.time.Duration
   java.util.concurrent.CompletableFuture
   org.postgresql.util.PSQLException
   org.postgresql.util.PSQLState
   software.amazon.awssdk.core.async.AsyncResponseTransformer
   software.amazon.awssdk.core.ResponseBytes
   software.amazon.awssdk.services.s3.model.GetObjectRequest
   software.amazon.awssdk.services.s3.model.GetObjectResponse
   software.amazon.awssdk.services.s3.model.NoSuchKeyException
   software.amazon.awssdk.services.s3.model.S3Exception
   software.amazon.awssdk.services.s3.presigner.S3Presigner
   software.amazon.awssdk.services.s3.S3AsyncClient))

(t/use-fixtures :once (t/compose-fixtures
                       (partial th/init-config [:enable-telemetry])
                       th/init-system))
(t/use-fixtures :each th/database-reset)

(defn- with-repair-flags
  [f]
  (with-redefs [cf/flags (conj cf/flags :file-validation)]
    (f)))

(defn- with-full-repair-flags
  [f]
  (with-redefs [cf/flags (conj cf/flags :file-validation :file-schema-validation)]
    (f)))

(defn- repair-count
  [outcome]
  (or (.getSampleValue ^CollectorRegistry
       (mtx/get-registry (::mtx/metrics th/*system*))
                       "penpot_rpc_update_file_repair_total"
                       (into-array String ["outcome"])
                       (into-array String [(name outcome)]))
      0.0))

(defn- add-rect
  [page-id shape-id]
  {:type :add-obj
   :page-id page-id
   :id shape-id
   :parent-id uuid/zero
   :frame-id uuid/zero
   :components-v2 true
   :obj (cts/setup-shape
         {:id shape-id
          :name "rect"
          :frame-id uuid/zero
          :parent-id uuid/zero
          :type :rect})})

(defn- set-attr
  [page-id shape-id attr val]
  {:type :mod-obj
   :id shape-id
   :page-id page-id
   :operations [{:type :set :attr attr :val val}]})

(defn- update-file
  [profile-id file-id revn changes & {:keys [session-id] :or {session-id (uuid/random)}}]
  (th/command! {::th/type :update-file-v2
                ::rpc/profile-id profile-id
                :id file-id
                :session-id session-id
                :revn revn
                :vern 0
                :features cfeat/supported-features
                :commits [(th/editor-commit changes revn)]}))

(defn- seed-damage
  [profile-id file-id revn changes]
  (binding [cf/flags (disj cf/flags :file-validation :file-schema-validation)]
    (let [out (update-file profile-id file-id revn changes)]
      (t/is (th/success? out))
      (t/is (seq (get-in out [:result :written]))))))

(defn- stored-file
  [file-id]
  (bfc/get-file th/*system* file-id :realize? true))

(defn- change-rows
  [file-id]
  (->> (th/db-query :file-change {:file-id file-id :kind 2} {::db/remove-deleted false})
       (filter #(some? (:changes %)))
       (sort-by :created-at)
       (vec)))

(defn- label-rows
  [file-id]
  (->> (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false})
       (filter :label)
       (vec)))

(defn- setup-file
  [& {:keys [is-shared] :or {is-shared false}}]
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared is-shared})
        page-id  (first (get-in file [:data :pages]))
        shape-a  (uuid/next)
        shape-b  (uuid/next)
        out      (update-file (:id profile) (:id file) 0
                              [(add-rect page-id shape-a)
                               (add-rect page-id shape-b)])]
    (t/is (th/success? out))
    {:profile profile
     :file-id (:id file)
     :page-id page-id
     :shape-a shape-a
     :shape-b shape-b
     :revn (:revn (stored-file (:id file)))}))

(defn- break-frame
  [{:keys [profile file-id page-id shape-a revn]}]
  (seed-damage (:id profile) file-id revn
               [(set-attr page-id shape-a :frame-id (uuid/next))])
  (stored-file file-id))

(defn- update-file-v2
  [{:keys [profile file-id]} revn commits & {:as opts}]
  (th/command! (merge {::th/type :update-file-v2
                       ::rpc/profile-id (:id profile)
                       :id file-id
                       :session-id (uuid/next)
                       :revn revn
                       :vern 0
                       :features cfeat/supported-features
                       :commits commits}
                      opts)))

(defn- commit
  [changes]
  (th/editor-commit changes))

(defn- get-payload
  [{:keys [file-id id deleted-at created-at]}]
  (let [row (th/db-get :file-data {:file-id file-id :id id :type "revision"}
                       {::db/remove-deleted false})]
    (t/is (= deleted-at (:deleted-at row)))
    (t/is (= created-at (:created-at row)))
    (blob/decode (:data row))))

(defn- stored-commit
  [{:keys [commit-id base-revn undo-group tags changes]}]
  {:id commit-id :base-revn base-revn :undo-group undo-group :tags tags :redo-changes changes})

(defn- assert-system-commit
  [entry row tag changes]
  (t/is (uuid? (:id entry)))
  (t/is (not= (:id row) (:id entry)))
  (t/is (= {:id (:id entry) :base-revn (dec (:revn row)) :undo-group nil
            :tags [tag] :redo-changes changes}
           entry)))

(defn- flatten-payload
  [payload]
  (into [] (mapcat :redo-changes) (:commits payload)))

(defn- create-image
  [file-id]
  (let [storage-id (uuid/next)]
    (th/db-insert! :storage-object {:id storage-id :size 100 :backend "test"})
    (th/create-file-media-object* {:file-id file-id :media-id storage-id :mtype "image/jpeg"})))

(defn- image-fills
  [image]
  [{:fill-opacity 1 :fill-image (select-keys image [:id :width :height :mtype])}])

(t/deftest v2-repair-stores-one-replayable-revision
  (with-full-repair-flags
    (fn []
      (let [{:keys [file-id page-id shape-b] :as ctx} (setup-file :is-shared true)
            broken      (break-frame ctx)
            n           (:revn broken)
            vern        1
            _           (th/db-update! :file {:vern vern} {:id file-id})
            rename      (set-attr page-id shape-b :name "edited")
            first-edit  (th/editor-commit [{:type :mod-page :id page-id :name "edited page"}] (dec n))
            second-edit (assoc (th/editor-commit [rename] n)
                               :tags [:derived/reflow] :undo-group (uuid/next))
            redo        (into (:changes first-edit) (:changes second-edit))
            predecessor (peek (change-rows file-id))
            messages    (atom [])
            audited     (atom nil)
            session     (uuid/next)
            out         (with-redefs [audit/submit (fn [_ event] (reset! audited event))
                                      mbus/pub! (fn [_ & {:keys [message]}]
                                                  (swap! messages conj message))]
                          (binding [cf/flags (conj cf/flags :file-catch-up)]
                            (update-file-v2 ctx (dec n) [first-edit second-edit] :session-id session :vern vern)))
            result      (:result out)
            saved       (stored-file file-id)
            rows        (filterv #(> (:revn %) n) (change-rows file-id))
            row         (first rows)
            payload     (get-payload row)
            fix         (first (:commits payload))
            repair-redo (:redo-changes fix)
            [file-msg lib-msg]
            @messages]
        (t/is (th/success? out))
        (t/is (= n (:revn result)))
        (t/is (= {:mode :wait :since (dec n) :until n
                  :required [(select-keys predecessor [:id :revn])]}
                 (:recovery result)))
        (t/is (= 1 (count rows)))
        (t/is (= (inc n) (-> result :written peek :revn) (:revn saved)))
        (t/is (= vern (:vern saved) (:vern row)))
        (t/is (nil? (:base-source-change-id row)))
        (t/is (= {:id (:id row) :revn (inc n) :changes repair-redo :position :before-edit}
                 (:repair result)))
        (t/is (= [{:id (:id row) :revn (inc n) :kind :edit}]
                 (:written result)))
        (t/is (= {:commits [fix (stored-commit first-edit) (stored-commit second-edit)]} payload))
        (assert-system-commit fix row :derived/repair repair-redo)
        (t/is (= (:id row) (get-in @audited [:props :file-change-id])))
        (t/is (= 2 (count @messages)))
        (t/is (= [:file-change :library-change] (mapv :type @messages)))
        (t/is (= (into repair-redo redo) (:changes file-msg) (blob/decode (:changes row))))
        (t/is (= (conj repair-redo rename) (:changes lib-msg)))
        (t/is (= [(:id row)] (:revision-ids file-msg)))
        (doseq [msg [file-msg lib-msg]]
          (t/is (= {:revn (inc n) :repaired true :session-id session :vern vern}
                   (select-keys msg [:revn :repair-base-revn :repaired :session-id :vern]))))))))

(t/deftest a-confirmed-repair-is-not-eligible-for-catch-up
  (with-repair-flags
    (fn []
      (binding [cf/flags (conj cf/flags :file-catch-up)]
        (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file)
              n      (:revn (break-frame ctx))
              saved  (:result (update-file-v2 ctx n [(commit [(set-attr page-id shape-b :name "repaired")])]))
              next   (:result (update-file-v2 ctx (inc n) [(commit [(set-attr page-id shape-b :name "next")])]))
              row    (-> next :written first (select-keys [:id :revn]))
              check  (fn [since saved]
                       (:result (th/command! {::th/type :get-file-changes
                                              ::rpc/profile-id (:id profile)
                                              :file-id file-id :vern 0
                                              :since since :until since
                                              :confirm-id (-> saved :written peek :id)})))]
          (t/is (= (inc n) (-> saved :written peek :revn)))
          (th/mark-revision-for-catch-up file-id (:id row) 0)
          (t/is (= {:head (+ n 2) :vern 0 :reload true} (check n saved)))
          (t/is (= row (:confirmed-row (check (inc n) next)))))))))

(t/deftest failed-transaction-does-not-publish-or-keep-a-repair
  (with-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file)
            source   (th/create-file* 2 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)})
            image    (create-image (:id source))
            broken   (break-frame ctx)
            history  #(into #{} (map (juxt :id :label))
                            (th/db-query :file-change {:file-id file-id}
                                         {::db/remove-deleted false}))
            before   (history)
            payloads #(set (map (juxt :id :type)
                                (th/db-query :file-data {:file-id file-id}
                                             {::db/remove-deleted false})))
            data-ids (payloads)
            revision-count (count (filter (fn [[_ type]] (= "revision" type)) data-ids))
            messages (atom [])
            prepared (atom nil)
            after    db/after-commit
            fault    (ex-info "failure after notification registration" {})
            out      (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                               (swap! messages conj message))
                                   db/after-commit (fn [callback]
                                                     (after callback)
                                                     (let [conn db/*after-commit-conn*]
                                                       (reset! prepared
                                                               [(:revn (db/get conn :file {:id file-id}))
                                                                (count (db/query conn :file-change
                                                                                 {:file-id file-id}
                                                                                 {::db/remove-deleted false}))
                                                                (count (db/query conn :file-data
                                                                                 {:file-id file-id :type "revision"}
                                                                                 {::db/remove-deleted false}))]))
                                                     (throw fault))]
                       (update-file-v2 ctx (:revn broken)
                                       [(commit [(set-attr page-id shape-b :fills (image-fills image))])]))]
        (t/is (identical? fault (:error out)))
        (t/is (= [(inc (:revn broken)) (+ 2 (count before)) (inc revision-count)]
                 @prepared))
        (t/is (empty? @messages))
        (t/is (= (select-keys broken [:revn :data])
                 (select-keys (stored-file file-id) [:revn :data])))
        (t/is (= before (history)))
        (t/is (= data-ids (payloads)))
        (t/is (empty? (th/db-query :file-media-object {:file-id file-id})))))))

(t/deftest repair-does-not-hide-infrastructure-failures
  (with-repair-flags
    (fn []
      (let [{:keys [file-id page-id shape-b] :as ctx} (setup-file)
            broken   (break-frame ctx)
            n        (:revn broken)
            edit     (commit [(set-attr page-id shape-b :name "edited")])
            messages (atom [])]
        (doseq [fault [(java.sql.SQLTransientException. "database unavailable")
                       (java.io.IOException. "fragment stream interrupted")
                       (InterruptedException. "interrupted")
                       (ex-info "fragment not found" {:type :internal :code :fragment-not-found})
                       (ex-info "fragment not found" {:type :not-found :code :object-not-found})]]
          (let [out (with-redefs [cfr/repair-file-until-valid (fn [& _] (throw fault))
                                  mbus/pub! (fn [_ & {:keys [message]}]
                                              (swap! messages conj message))]
                      (update-file-v2 ctx n [edit]))]
            (t/is (identical? fault (:error out)))
            (t/is (nil? (:result out)))))
        (t/is (empty? @messages))
        (t/is (empty? (filter #(> (:revn %) n) (change-rows file-id))))
        (t/is (not-any? #(= (str "internal/repair/" n) (:label %)) (label-rows file-id)))
        (t/is (= n (:revn (stored-file file-id))))))))

(t/deftest missing-storage-bytes-do-not-reject-a-commit
  (binding [cf/flags (disj cf/flags :auto-file-snapshot :file-schema-validation)]
    (let [{:keys [file-id page-id shape-b revn] :as ctx} (setup-file :is-shared true)
          pointer    (get-in (bfc/get-file th/*system* file-id) [:data :pages-index page-id])
          fragment-id (pmap/get-id pointer)
          object-id  (db/tx-run! th/*system*
                                 (fn [cfg]
                                   (let [fragment (db/get cfg :file-data {:id fragment-id :file-id file-id})]
                                     (:storage-object-id
                                      (fdata/upsert! cfg {:id fragment-id
                                                          :file-id file-id
                                                          :type "fragment"
                                                          :backend "storage"
                                                          :storage-object-id (:storage-object-id fragment)
                                                          :data (:data fragment)})))))
          revisions  (fn []
                       (into #{} (map (juxt :id :revn))
                             (th/db-query :file-change {:file-id file-id})))
          payloads   (fn []
                       (into #{} (map :id)
                             (th/db-query :file-data {:file-id file-id :type "revision"})))
          before     [(revisions) (payloads)]
          published  (atom [])
          reads      (atom [])
          missing    (ex-info "Storage object bytes are missing"
                              {:type :internal :code ::stimpl/object-bytes-not-found})
          fault      (ex-info "Unable to read the fragment" {} missing)
          get-bytes  stimpl/get-object-bytes
          out        (with-redefs [stimpl/get-object-bytes
                                   (fn [backend object]
                                     (if (= object-id (:id object))
                                       (do (swap! reads conj object-id)
                                           (throw fault))
                                       (get-bytes backend object)))
                                   mbus/pub! (fn [_ & {:keys [message]}]
                                               (swap! published conj message))]
                       (update-file-v2 ctx revn [(commit [(set-attr page-id shape-b :name "edited")])]))]
      (t/is (uuid? object-id))
      (t/is (some #{object-id} @reads))
      (t/is (identical? fault (:error out)))
      (t/is (nil? (:result out)))
      (t/is (= revn (:revn (th/db-get :file {:id file-id}))))
      (t/is (= before [(revisions) (payloads)]))
      (t/is (empty? @published)))))

(t/deftest does-not-repair-new-damage-next-to-preexisting-damage
  (with-repair-flags
    (fn []
      (let [{:keys [file-id page-id shape-a shape-b] :as ctx} (setup-file)
            broken   (break-frame ctx)
            n        (:revn broken)
            bad-edit (commit [(set-attr page-id shape-b :frame-id (uuid/next))])
            page-2   (uuid/next)
            good     (commit [{:type :add-page :id page-2 :name "valid prefix"}])
            messages (atom [])]
        (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                  (swap! messages conj message))]
          (t/testing "a rejected first commit leaves the preexisting damage and writes nothing"
            (let [result (:result (update-file-v2 ctx n [bad-edit]))]
              (t/is (= [(:commit-id bad-edit)] (get-in result [:rejected :commit-ids])))
              (t/is (= {:revn n :vern 0 :written [] :recovery {:mode :none}}
                       (dissoc result :rejected)))
              (t/is (empty? @messages))
              (t/is (empty? (filter #(> (:revn %) n) (change-rows file-id))))
              (t/is (not-any? #(= (str "internal/repair/" n) (:label %)) (label-rows file-id)))))
          (t/testing "only the valid prefix on another page is saved"
            (let [result (:result (update-file-v2 ctx n [good bad-edit]))
                  stored (stored-file file-id)
                  row    (last (change-rows file-id))]
              (t/is (= [(:commit-id bad-edit)] (get-in result [:rejected :commit-ids])))
              (t/is (= (inc n) (-> result :written peek :revn)))
              (t/is (not (contains? result :repair)))
              (t/is (= [{:id (:id row) :revn (inc n) :kind :edit}]
                       (:written result)))
              (t/is (= [[(:id row)]] (mapv :revision-ids @messages)))
              (t/is (= "valid prefix" (get-in stored [:data :pages-index page-2 :name])))
              (t/is (= [shape-a] (mapv :shape-id (cfv/validate-file stored {})))))))))))

(t/deftest repairs-a-damaged-copy-before-moving-its-child
  (thi/reset-idmap!)
  (with-repair-flags
    (fn []
      (let [{:keys [file-id page-id] :as ctx} (setup-file)
            broken   (-> (with-meta (stored-file file-id) {:current-page-id page-id})
                         (tho/add-simple-component :component :main :child)
                         (thc/instantiate-component :component :copy)
                         (ths/update-shape :copy :component-id (uuid/next)))
            copy-id  (thi/id :copy)
            child-id (first (get-in broken [:data :pages-index page-id :objects copy-id :shapes]))
            move     {:type :mov-objects :page-id page-id :parent-id uuid/zero :shapes [child-id]}
            messages (atom [])]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (fdata/with-tracked-pointers cfg
                        (bfc/update-file! cfg broken))))
        (t/is (some? child-id))
        (t/is (= copy-id (get-in (cpc/process-changes (:data broken) [move])
                                 [:pages-index page-id :objects child-id :parent-id])))
        (let [broken (stored-file file-id)
              n      (:revn broken)
              session (uuid/next)
              orders (atom 0)
              repair cfr/repair-file-until-valid
              out    (with-redefs [cfr/repair-file-until-valid (fn [& args]
                                                                 (swap! orders inc)
                                                                 (apply repair args))
                                   mbus/pub! (fn [_ & {:keys [message]}]
                                               (swap! messages conj message))]
                       (update-file-v2 ctx n [(commit [move])] :session-id session))
              result (:result out)
              stored (stored-file file-id)]
          (t/is (th/success? out))
          (t/is (= 1 @orders) "only the original data is repaired")
          (t/is (= (inc n) (-> result :written peek :revn)))
          (t/is (= :before-edit (get-in result [:repair :position])))
          (t/is (= [[:edit (inc n)]]
                   (mapv (juxt :kind :revn) (:written result))))
          (t/is (= (mapv (comp vector :id) (:written result)) (mapv :revision-ids @messages)))
          (t/is (= [true] (mapv :repaired @messages)))
          (t/is (= session (:session-id (first @messages))))
          (t/is (= uuid/zero (get-in stored [:data :pages-index page-id :objects child-id :parent-id])))
          (let [fix (get-in result [:repair :changes])]
            (t/is (= (:data stored)
                     (reduce cpc/process-changes (:data broken) [fix [move]])
                     (cpc/process-changes (:data broken) (:changes (first @messages))))))
          (t/is (nil? (cfv/validate-file stored {}))))))))

(t/deftest v2-repair-does-not-load-unaffected-pages
  (with-redefs [cf/flags (-> cf/flags (conj :file-validation) (disj :auto-file-snapshot))]
    (let [{:keys [profile file-id page-id shape-b revn] :as ctx} (setup-file)
          unaffected (uuid/next)
          _          (t/is (th/success? (update-file (:id profile) file-id revn
                                                     [{:type :add-page :id unaffected :name "untouched"}])))
          broken     (break-frame (update ctx :revn inc))
          pages      (-> (bfc/get-file th/*system* file-id) :data :pages-index)
          pointer    (get pages unaffected)
          loads      (atom [])
          load       fdata/load-pointer
          out        (with-redefs [fdata/load-pointer (fn [cfg file-id fragment-id]
                                                        (swap! loads conj fragment-id)
                                                        (load cfg file-id fragment-id))]
                       (update-file-v2 ctx (:revn broken) [(commit [(set-attr page-id shape-b :name "edited")])]))]
      (t/is (pmap/pointer-map? pointer))
      (t/is (some? (get-in out [:result :repair])))
      (t/is (some #{(pmap/get-id (get pages page-id))} @loads))
      (t/is (not-any? #{(pmap/get-id pointer)} @loads)))))

(defn- make-session-token
  [profile]
  (let [cfg th/*system*]
    (->> (session/create-session (::session/manager cfg) {:profile-id (:id profile)})
         (#'session/assign-token cfg)
         :token)))

(defn- with-http-router
  [f]
  ;; DummyRequest has no Undertow query parser. Use a loopback listener
  ;; so both the real GET query and the real Transit POST are decoded.
  (let [handler (#'http/router-handler (::http/router th/*system*))
        ^Undertow server (yt/start! (yt/server handler {:http/host "127.0.0.1" :http/port 0 :xnio/io-threads 1}))]
    (try
      (let [^Undertow$ListenerInfo listener (first (.getListenerInfo server))
            ^InetSocketAddress addr (.getAddress listener)]
        (f (str "http://127.0.0.1:" (.getPort addr))))
      (finally
        (yt/stop! server)))))

(defn- http-request
  [origin token command query params format]
  (let [json?    (= format :json)
        mime     (if json? "application/json" "application/transit+json")
        encode   (if json? cnegot/json-encode-str transit/encode-str)
        uri      (URI/create (str origin "/api/main/methods/" (name command) "?" query))
        request  (doto (HttpRequest/newBuilder uri)
                   (.timeout (Duration/ofSeconds 10))
                   (.header "Accept" mime)
                   (.header "Cookie" (str "auth-token=" token)))
        request  (cond-> request
                   params (.header "Content-Type" mime)
                   params (.POST (HttpRequest$BodyPublishers/ofString (encode params))))]
    (with-open [client (HttpClient/newHttpClient)]
      (let [response (.send client (.build request) (HttpResponse$BodyHandlers/ofString))]
        (t/is (= mime (-> response .headers (.firstValue "content-type") (.orElse nil))))
        [(.statusCode response)
         (if json?
           (json/decode (.body response) :key-fn json/read-kebab-key)
           (transit/decode-str (.body response)))]))))

(defn- http-file-request
  [origin token file-id command params]
  (http-request origin token command (str "id=" file-id)
                (some-> params (assoc :id file-id)) :transit))

(defn- assert-save-with-s3-fragment-failure
  [sdk-result expected]
  ;; Exercise the lazy read in the applier, not schema validation's
  ;; eager decode of all touched pages.
  (with-redefs [cf/flags (disj cf/flags :auto-file-snapshot :file-schema-validation
                               :soft-file-schema-validation)]
    (let [{:keys [profile file-id page-id shape-b revn]} (setup-file :is-shared true)
          pointer    (get-in (bfc/get-file th/*system* file-id) [:data :pages-index page-id])
          object-id  (:storage-object-id (th/store-file-data-in-storage file-id (pmap/get-id pointer)))
          prefix-id  (uuid/next)
          commits    [(th/editor-commit [{:type :add-page :id prefix-id :name "Valid prefix"}] revn)
                      (th/editor-commit [(set-attr page-id shape-b :name "Edited shape")] revn)]
          params     {:revn revn :vern 0 :session-id (uuid/next)
                      :features cfeat/supported-features :commits commits}
          history    #(into #{} (map (juxt :id :revn)) (th/db-query :file-change {:file-id file-id}))
          payloads   #(into #{} (map :id) (th/db-query :file-data {:file-id file-id :type "revision"}))
          before     [(history) (payloads)]
          published  (atom [])
          reads      (atom [])
          backend    {::sto/type :s3
                      ::s3/client (reify S3AsyncClient
                                    (^CompletableFuture getObject [_ ^GetObjectRequest request
                                                                   ^AsyncResponseTransformer _transformer]
                                      (swap! reads conj (.key request))
                                      sdk-result))
                      ::s3/presigner (reify S3Presigner)}
          get-bytes  stimpl/get-object-bytes
          token      (make-session-token profile)
          response   (with-http-router
                       (fn [origin]
                         (with-redefs [stimpl/get-object-bytes (fn [configured object]
                                                                 (get-bytes (if (= object-id (:id object))
                                                                              backend
                                                                              configured)
                                                                            object))
                                       mbus/pub! (fn [_ & {:keys [message]}]
                                                   (swap! published conj message))]
                           (http-file-request origin token file-id :update-file-v2 params))))
          after      (stored-file file-id)]
      (t/is (uuid? object-id))
      (t/is (= [(stimpl/id->path object-id)] @reads))
      (t/is (= expected response))
      (t/is (= revn (:revn after)))
      (t/is (not (contains? (get-in after [:data :pages-index]) prefix-id)))
      (t/is (= before [(history) (payloads)]))
      (t/is (empty? @published)))))

(defn- s3-error
  [status]
  (CompletableFuture/failedFuture (-> (S3Exception/builder)
                                      (.statusCode status)
                                      (.message "private provider endpoint and request details")
                                      (.build))))

(t/deftest s3-unavailable-reading-a-fragment-fails-the-save-without-writing
  (assert-save-with-s3-fragment-failure
   (s3-error 503) [503 {:type :server-error :code :storage-unavailable
                        :hint "File storage is not available right now"}]))

(t/deftest s3-denied-reading-a-fragment-is-not-retryable
  (assert-save-with-s3-fragment-failure
   (s3-error 403) [500 {:type :server-error :code :file-data-unreadable}]))

(t/deftest s3-missing-fragment-bytes-are-not-retryable
  (assert-save-with-s3-fragment-failure
   (CompletableFuture/failedFuture (-> (NoSuchKeyException/builder) (.build)))
   [500 {:type :server-error :code ::stimpl/object-bytes-not-found
         :hint "storage object bytes are missing"}]))

(t/deftest undecodable-fragment-bytes-are-not-retryable
  (assert-save-with-s3-fragment-failure
   (CompletableFuture/completedFuture
    (ResponseBytes/fromByteArray (-> (GetObjectResponse/builder) (.build))
                                 (byte-array [0 99 0 0 0 0])))
   [500 {:type :server-error :code :file-data-unreadable}]))

(defn- check-wrapped-restore-over-http
  [format]
  (with-http-router
    (fn [origin]
      (let [{:keys [profile file-id page-id revn]} (setup-file)
            token         (make-session-token profile)
            params        {::rpc/profile-id (:id profile) :file-id file-id}
            snapshot      (th/command! (assoc params ::th/type :create-file-snapshot :label "Before restore"))
            snapshot-id   (get-in snapshot [:result :id])
            restored-revn (inc revn)
            request       (fn [command query body]
                            (http-request origin token command query body format))
            query         (str "id=" file-id)
            edit          {:id file-id :session-id (uuid/next) :revn restored-revn
                           :commits [(th/editor-commit [{:type :mod-page :id page-id :name "After restore"}]
                                                       restored-revn)]}
            code          #(if (= format :json) (name %) %)]
        (t/is (th/success? snapshot))
        (th/db-update! :file {:vern sm/max-safe-int} {:id file-id})
        (t/is (th/success? (th/command! (assoc params ::th/type :restore-file-snapshot :id snapshot-id))))

        (let [[status file] (request :get-file query nil)]
          (t/is (= 200 status))
          (t/is (= [restored-revn sm/min-safe-int] ((juxt :revn :vern) file)))
          (when (= format :transit)
            (t/is (sm/validate files/schema:file-with-permissions file))))

        (when (= format :transit)
          (let [[status snapshot] (request :create-file-snapshot query {:file-id file-id
                                                                        :label "After restore"})]
            (t/is (= 200 status))
            (t/is (= {:revn restored-revn :snapshot-result :created}
                     (select-keys snapshot [:revn :snapshot-result])))))

        (let [history   #(set (map :id (th/db-query :file-change {:file-id file-id})))
              before    (history)
              published (atom [])]
          (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! published conj message))]
            (let [[status error] (request :update-file-v2 query (assoc edit :vern sm/max-safe-int))]
              (t/is (= 409 status))
              (t/is (= (code :vern-conflict) (:code error))))
            (doseq [vern [(dec sm/min-safe-int) (inc sm/max-safe-int) -0.5]]
              (let [[status error] (request :update-file-v2 query (assoc edit :vern vern))]
                (t/is (= 400 status))
                (t/is (= (code :params-validation) (:code error))))))
          (t/is (= restored-revn (:revn (stored-file file-id))))
          (t/is (= before (history)))
          (t/is (empty? @published)))

        (let [head          (inc restored-revn)
              [status ack] (request :update-file-v2 query (assoc edit :vern sm/min-safe-int))
              row           (first (:written ack))
              row-id        (if (= format :json) (parse-uuid (:id row)) (:id row))
              changes-query (str "file-id=" file-id "&vern=" sm/min-safe-int "&since=")
              [status-reload reload] (request :get-file-changes (str changes-query restored-revn) nil)]
          (t/is (= 200 status status-reload))
          (t/is (= [restored-revn sm/min-safe-int] ((juxt :revn :vern) ack)))
          (t/is (= [{:revn head :kind (code :edit)}] (mapv #(dissoc % :id) (:written ack))))
          (t/is (= head (:revn (th/db-get :file-change {:file-id file-id :id row-id}))))
          (t/is (= {:head head :vern sm/min-safe-int :reload true} reload))

          ;; Only the fixture certifies the persisted edit for the dormant reader.
          (th/mark-revision-for-catch-up file-id row-id sm/min-safe-int)
          (with-redefs [cf/flags (conj cf/flags :file-catch-up)]
            (let [[status-cross cross] (request :get-file-changes (str changes-query revn) nil)
                  [status-covered covered] (request :get-file-changes (str changes-query restored-revn) nil)
                  [status-confirm confirm] (request :get-file-changes
                                                    (str changes-query restored-revn
                                                         "&until=" restored-revn "&confirm-id=" row-id)
                                                    nil)]
              (t/is (= 200 status-cross status-covered status-confirm))
              (t/is (= reload cross))
              (t/is (= {:head head :vern sm/min-safe-int :through head}
                       (select-keys covered [:head :vern :through])))
              (t/is (= [head] (mapv :revn (:rows covered))))
              (t/is (= {:head head :vern sm/min-safe-int :through restored-revn :rows []
                        :confirmed-row (select-keys row [:id :revn])}
                       confirm)))))))))

(t/deftest transit-preserves-the-vern-from-a-wrapped-restore
  (check-wrapped-restore-over-http :transit))

(t/deftest json-preserves-the-vern-from-a-wrapped-restore
  (check-wrapped-restore-over-http :json))

(t/deftest transit-v2-reports-the-written-revision-without-saved-revn
  (with-http-router
    (fn [origin]
      (let [{:keys [profile file-id page-id revn]} (setup-file)
            token   (make-session-token profile)
            entry   (th/editor-commit [{:type :mod-page :id page-id :name "Renamed page"}] revn)
            params  {:session-id (uuid/next) :revn revn :vern 0 :features cfeat/supported-features
                     :commits [entry]}
            [status result] (http-file-request origin token file-id :update-file-v2 params)]
        (t/is (= 200 status))
        (t/is (= revn (:revn result)))
        (t/is (= (inc revn) (-> result :written peek :revn)))
        (t/is (not (contains? result :saved-revn)))))))

(defn- assert-clean-params-error
  [status error hint]
  (t/is (= 400 status))
  (t/is (= {:type :validation :code :params-validation :hint hint} error)))

(t/deftest transit-v2-invalid-tag-returns-only-a-schema-field-hint
  (with-http-router
    (fn [origin]
      (let [{:keys [profile file-id page-id revn]} (setup-file)
            token  (make-session-token profile)
            entry  (th/editor-commit [{:type :mod-page :id page-id :name "private redo marker"}] revn)
            params {:session-id (uuid/next) :revn revn :vern 0 :features cfeat/supported-features}
            [status error] (http-file-request origin token file-id :update-file-v2
                                              (assoc params :commits [(assoc entry :tags [:private/tag-marker])]))
            [saved result] (http-file-request origin token file-id :update-file-v2
                                              (assoc params :commits [entry]))]
        (assert-clean-params-error status error "invalid params for update-file-v2 (tags)")
        (t/is (= 200 saved))
        (t/is (= (inc revn) (-> result :written peek :revn)))))))

(t/deftest transit-v2-does-not-echo-unknown-keys-in-the-hint
  (with-http-router
    (fn [origin]
      (let [{:keys [profile file-id page-id revn]} (setup-file)
            token  (make-session-token profile)
            entry  (th/editor-commit [{:type :mod-page :id page-id :name "private redo marker"}] revn)
            params {:session-id (uuid/next) :revn revn :vern 0 :features cfeat/supported-features
                    :commits [entry]}
            [status error] (http-file-request origin token file-id :update-file-v2
                                              (assoc params :private/top-level-marker true))
            [nested-status nested-error] (http-file-request origin token file-id :update-file-v2
                                                            (assoc-in params [:commits 0 :private/nested-marker] true))]
        (assert-clean-params-error status error "invalid params for update-file-v2")
        (assert-clean-params-error nested-status nested-error "invalid params for update-file-v2 (commits)")
        (t/is (= revn (:revn (stored-file file-id))))))))

(defn- check-v2-rejects-validation-override
  [value]
  (with-http-router
    (fn [origin]
      (let [{:keys [profile file-id page-id revn]} (setup-file)
            token       (make-session-token profile)
            entry       (th/editor-commit [{:type :mod-page :id page-id :name "Renamed page"}] revn)
            params      {:session-id (uuid/next) :revn revn :vern 0 :features cfeat/supported-features
                         :commits [entry]}
            history     (mapv :id (change-rows file-id))
            [status error] (http-file-request origin token file-id :update-file-v2
                                              (assoc params :skip-validate value))]
        (assert-clean-params-error status error "invalid params for update-file-v2")
        (t/is (= revn (:revn (stored-file file-id))))
        (t/is (= history (mapv :id (change-rows file-id))))
        (let [[saved result] (http-file-request origin token file-id :update-file-v2 params)]
          (t/is (= 200 saved))
          (t/is (= (inc revn) (-> result :written peek :revn)))
          (t/is (= "Renamed page" (get-in (stored-file file-id) [:data :pages-index page-id :name]))))))))

(t/deftest transit-v2-rejects-enabling-the-validation-override
  (check-v2-rejects-validation-override true))

(t/deftest transit-v2-rejects-even-a-disabled-validation-override
  (check-v2-rejects-validation-override false))

(t/deftest transit-v1-requires-v2-without-writing-or-publishing
  (with-http-router
    (fn [origin]
      (let [{:keys [profile file-id page-id revn]} (setup-file :is-shared true)
            token    (make-session-token profile)
            before   (stored-file file-id)
            rows     (mapv :id (change-rows file-id))
            payloads (set (map :id (th/db-query :file-data {:file-id file-id})))
            messages (atom [])
            params   {:session-id (uuid/next) :revn revn :vern 0
                      :features cfeat/supported-features
                      :changes [(th/add-rect-change page-id (uuid/next))]}
            [status error]
            (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                                      (swap! messages conj [topic message]))]
              (http-file-request origin token file-id :update-file params))]
        (t/is (= 400 status))
        (t/is (= {:type :validation :code :update-file-v2-required}
                 (select-keys error [:type :code])))
        (t/is (= (select-keys before [:data :revn :vern :modified-at])
                 (select-keys (stored-file file-id) [:data :revn :vern :modified-at])))
        (t/is (= rows (mapv :id (change-rows file-id))))
        (t/is (= payloads (set (map :id (th/db-query :file-data {:file-id file-id})))))
        (t/is (empty? @messages))))))

(t/deftest transit-v1-requires-v2-before-validating-legacy-params
  (with-http-router
    (fn [origin]
      (let [{:keys [profile file-id]} (setup-file)
            [status error] (http-file-request origin (make-session-token profile) file-id
                                              :update-file {:changes :invalid})]
        (t/is (= 400 status))
        (t/is (= {:type :validation :code :update-file-v2-required}
                 (select-keys error [:type :code])))
        (t/is (not (contains? error :explain)))))))

(t/deftest snapshot-reuse-is-the-default-for-all-clients
  (with-http-router
    (fn [origin]
      (let [{:keys [profile file-id]} (setup-file)
            token (make-session-token profile)
            args  {:file-id file-id :label "Named version"}
            [created saved] (http-file-request origin token file-id :create-file-snapshot args)
            fields [:id :label :revn :kind :created-by :profile-id :deleted-at :updated-at]
            before (mapv #(select-keys % fields) (label-rows file-id))
            [reused existing] (http-file-request origin token file-id :create-file-snapshot
                                                 (assoc args :label "Another label"))
            [legacy-status legacy] (http-file-request origin token file-id :create-file-snapshot
                                                      (assoc args :reuse-existing true))
            after (mapv #(select-keys % fields) (label-rows file-id))]
        (t/is (= 200 created))
        (t/is (= 200 reused legacy-status))
        (t/is (= existing legacy))
        (t/is (= {:id (:id saved) :label "Named version" :snapshot-result :existing}
                 (select-keys existing [:id :label :snapshot-result])))
        (t/is (= before after))))))

(t/deftest transit-v2-fallback-replays-relinked-media-without-touching-components
  (thi/reset-idmap!)
  (with-full-repair-flags
    (partial
     with-http-router
     (fn [origin]
       (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file)
             source    (th/create-file* 2 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)})
             image     (create-image (:id source))
             fills     (image-fills image)
             component (-> (with-meta (stored-file file-id) {:current-page-id page-id})
                           (tho/add-simple-component-with-copy :component :main :main-child :copy
                                                               :main-child-params {:fills fills}))
             main      (thi/id :main-child)
             copy      (first (get-in component [:data :pages-index page-id :objects (thi/id :copy) :shapes]))
             get-shape (fn [file id] (get-in file [:data :pages-index page-id :objects id]))
             fill-id   (fn [file id] (get-in (get-shape file id) [:fills 0 :fill-image :id]))
             _         (db/tx-run! th/*system*
                                   (fn [cfg]
                                     (fdata/with-tracked-pointers cfg
                                       (bfc/update-file! cfg component))))
             broken    (break-frame ctx)
             n         (:revn broken)
             redo      [(set-attr page-id shape-b :fills fills)
                        (set-attr page-id copy :name "renamed copy")
                        (set-attr page-id main :name (:name (get-shape broken main)))]
             edit      (assoc (th/editor-commit redo n) :tags [:derived/component-sync])
             token     (make-session-token profile)
             session   (uuid/next)
             params    {:session-id session :revn n :vern 0 :features cfeat/supported-features
                        :commits [edit]}
             [status result] (http-file-request origin token file-id :update-file-v2 params)
             [get-status recovered] (http-file-request origin token file-id :get-file nil)
             rows      (filterv #(> (:revn %) n) (change-rows file-id))
             row       (first rows)
             payload   (get-payload row)
             [fix stored-edit relink] (:commits payload)
             repair-redo (:redo-changes fix)
             public-redo (blob/decode (:changes row))
             refs      (th/db-query :file-media-object {:file-id file-id})
             linked-id (:id (first refs))]
         (t/is (= 200 status get-status))
         (t/is (= {:revn n :vern 0 :media-relinked true :recovery {:mode :none}
                   :written [{:id (:id row) :revn (inc n) :kind :edit}]
                   :repair {:id (:id row) :revn (inc n) :position :before-edit :changes repair-redo}}
                  result))
         (t/is (= [(inc n)] (mapv :revn rows)))
         (t/is (= session (:session-id row)))
         (t/is (= public-redo (flatten-payload payload)))
         (t/is (= {:commits [fix stored-edit relink]} payload))
         (t/is (= (stored-commit edit) stored-edit))
         (assert-system-commit fix row :derived/repair repair-redo)
         (assert-system-commit relink row :derived/media-relink (:redo-changes relink))
         (t/is (= #{shape-b copy main} (into #{} (map :id) (:redo-changes relink))))
         (t/is (= (:data (fdata/realize-objects th/*system* recovered))
                  (cpc/process-changes (:data (fdata/realize-objects th/*system* broken)) public-redo)))
         (t/is (= 1 (count refs)))
         (t/is (not= (:id image) linked-id))
         (t/is (= (:id image) (fill-id broken copy) (fill-id broken main)))
         (t/is (= linked-id (fill-id recovered shape-b) (fill-id recovered copy) (fill-id recovered main)))
         (t/is (= #{:name-group} (:touched (get-shape recovered copy))))
         (t/is (= (get-in broken [:data :components]) (get-in recovered [:data :components]))))))))

(t/deftest transit-v2-fallback-omits-media-marker-for-a-local-reference
  (with-full-repair-flags
    (partial
     with-http-router
     (fn [origin]
       (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file)
             image  (create-image file-id)
             broken (break-frame ctx)
             n      (:revn broken)
             redo   [(set-attr page-id shape-b :fills (image-fills image))]
             commit (th/editor-commit redo n)
             [status result] (http-file-request origin (make-session-token profile) file-id :update-file-v2
                                                {:session-id (uuid/next) :revn n :vern 0
                                                 :features cfeat/supported-features
                                                 :commits [commit]})
             edit     (last (change-rows file-id))
             [fix :as commits] (:commits (get-payload edit))]
         (t/is (= 200 status))
         (t/is (= {:revn n :vern 0 :recovery {:mode :none}
                   :written [{:id (:id edit) :revn (inc n) :kind :edit}]
                   :repair {:id (:id edit) :revn (inc n) :position :before-edit :changes (:redo-changes fix)}}
                  result))
         (t/is (= [fix (stored-commit commit)] commits))
         (t/is (= (into (:redo-changes fix) redo) (blob/decode (:changes edit))))
         (t/is (= [(:id image)] (mapv :id (th/db-query :file-media-object {:file-id file-id})))))))))

(t/deftest transit-audit-timeout-returns-504-after-saving-and-publishing
  (with-repair-flags
    (partial
     with-http-router
     (fn [origin]
       (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file :is-shared true)
             broken  (break-frame ctx)
             n       (:revn broken)
             token   (make-session-token profile)
             redo    [(set-attr page-id shape-b :name "saved before timeout")]
             events  (atom [])
             cfg     th/*system*
             publish mbus/pub!
             params  {:session-id (uuid/next) :revn n :vern 0 :features cfeat/supported-features
                      :commits [(commit redo)]}
             [status result]
             (with-redefs [audit/submit (fn [_ event]
                                          (swap! events conj [:audit (get-in event [:props :revn])])
                                          (throw (PSQLException. "audit query cancelled" PSQLState/QUERY_CANCELED)))
                           mbus/pub! (fn [bus & {:keys [message] :as args}]
                                       (apply publish bus (mapcat identity args))
                                       (when (= file-id (:file-id message))
                                         (swap! events conj [(:type message) (:revn message)
                                                             (:revn (bfc/get-file cfg file-id))])))]
               (http-file-request origin token file-id :update-file-v2 params))
             [get-status recovered] (http-file-request origin token file-id :get-file nil)]
         (t/is (= 504 status))
         (t/is (= {:type :server-error :code :statement-timeout}
                  (select-keys result [:type :code])))
         (t/is (= 200 get-status))
         (t/is (= (inc n) (:revn recovered)))
         (t/is (= "saved before timeout" (get-in recovered [:data :pages-index page-id :objects shape-b :name])))
         (t/is (= [(inc n)] (mapv :revn (filter #(> (:revn %) n) (change-rows file-id)))))
         (t/is (= [[:file-change (inc n) (inc n)]
                   [:library-change (inc n) (inc n)]
                   [:audit (inc n)]]
                  @events)))))))

(t/deftest transit-audit-timeout-preserves-the-committed-partial-save-and-its-metrics
  (with-full-repair-flags
    (partial
     with-http-router
     (fn [origin]
       (let [{:keys [profile file-id page-id shape-a shape-b revn]} (setup-file)
             token          (make-session-token profile)
             redo           [(set-attr page-id shape-a :name "Accepted")]
             rejected       (commit [(set-attr page-id shape-b :frame-id (uuid/next))])
             params         {:session-id (uuid/next) :revn revn :vern 0
                             :features cfeat/supported-features
                             :commits [(commit redo) rejected]}
             cfg            th/*system*
             seen           (atom [])
             submit         audit/submit
             ^CollectorRegistry registry (mtx/get-registry (::mtx/metrics cfg))
             refused        "penpot_rpc_update_file_refused_total"
             rejected-count "penpot_rpc_update_file_rejected_commits_total"
             sample         (fn [^String name labels values]
                              (or (.getSampleValue registry name
                                                   (into-array String labels)
                                                   (into-array String values))
                                  0.0))
             counts         #(vector (sample refused ["stage" "code" "outcome"]
                                             ["referential" "referential-integrity" "partial"])
                                     (sample rejected-count ["code"] ["referential-integrity"])
                                     (th/get-counter-total refused)
                                     (th/get-counter-total rejected-count))
             before         (counts)
             [status result]
             (with-redefs [audit/submit
                           (fn [audit-cfg event]
                             (if (and (= "update-file" (:name event))
                                      (= file-id (get-in event [:props :id])))
                               (do
                                 (swap! seen conj [(get-in event [:props :outcome])
                                                   (:revn (bfc/get-file cfg file-id))])
                                 (throw (PSQLException. "audit query cancelled" PSQLState/QUERY_CANCELED)))
                               (submit audit-cfg event)))]
               (http-file-request origin token file-id :update-file-v2 params))
             after          (counts)
             [get-status recovered] (http-file-request origin token file-id :get-file nil)
             objects   (get-in recovered [:data :pages-index page-id :objects])
             rows      (filterv #(> (:revn %) revn) (change-rows file-id))]
         (t/is (= 504 status))
         (t/is (= {:type :server-error :code :statement-timeout}
                  (select-keys result [:type :code])))
         (t/is (= [["partial" (inc revn)]] @seen))
         (t/is (= 200 get-status))
         (t/is (= (inc revn) (:revn recovered)))
         (t/is (= "Accepted" (get-in objects [shape-a :name])))
         (t/is (= uuid/zero (get-in objects [shape-b :frame-id])))
         (t/is (= [[(inc revn) redo]]
                  (mapv (fn [{:keys [revn changes]}] [revn (blob/decode changes)]) rows)))
         (t/is (= (mapv inc before) after)))))))

(t/deftest transit-v2-repair-replays-a-structural-save-with-several-repairs
  (with-full-repair-flags
    (partial
     with-http-router
     (fn [origin]
       (let [{:keys [profile file-id page-id shape-b revn]} (setup-file)
             frame-id (uuid/next)
             damaged  (uuid/next)
             board    (fn [id]
                        (assoc (add-rect page-id id)
                               :obj (cts/setup-shape {:id id :name "board" :type :frame
                                                      :frame-id uuid/zero :parent-id uuid/zero})))
             missing  [(uuid/next) (uuid/next) (uuid/next)]
             _        (seed-damage (:id profile) file-id revn
                                   [(board frame-id) (board damaged)
                                    (set-attr page-id damaged :shapes missing)])
             broken   (stored-file file-id)
             n        (:revn broken)
             move     {:type :mov-objects :page-id page-id :parent-id frame-id :shapes [shape-b]}
             redo     [move]
             commit   (th/editor-commit redo n)
             token    (make-session-token profile)
             params   {:session-id (uuid/next) :revn n :vern 0
                       :features cfeat/supported-features
                       :commits [commit]}
             [status result] (http-file-request origin token file-id :update-file-v2 params)
             [get-status recovered] (http-file-request origin token file-id :get-file nil)
             rows     (->> (change-rows file-id) (filter #(> (:revn %) n)) (sort-by :revn))
             row      (first rows)
             payload  (get-payload row)
             fix      (first (:commits payload))
             repair-redo (:redo-changes fix)]
         (t/is (= 200 status get-status))
         (t/is (= [(inc n)] (mapv :revn rows)))
         (t/is (= (inc n) (-> result :written peek :revn) (:revn recovered)))
         (t/is (= (mapv :id rows) (mapv :id (:written result))))
         (t/is (= {:id (:id row) :revn (inc n) :position :before-edit :changes repair-redo}
                  (:repair result)))
         (t/is (= {:commits [fix (stored-commit commit)]} payload))
         (assert-system-commit fix row :derived/repair repair-redo)
         (t/is (= (count missing) (count (get-in result [:repair :changes]))))
         (t/is (= [] (get-in recovered [:data :pages-index page-id :objects damaged :shapes])))
         (t/is (= frame-id (get-in recovered [:data :pages-index page-id :objects shape-b :parent-id])))
         (t/is (= (:data (fdata/realize-objects th/*system* recovered))
                  (cpc/process-changes (:data (fdata/realize-objects th/*system* broken))
                                       (blob/decode (:changes row))))))))))

(t/deftest transit-v2-reports-only-the-accepted-prefix
  (with-full-repair-flags
    (partial
     with-http-router
     (fn [origin]
       (let [{:keys [profile file-id page-id shape-a shape-b revn]} (setup-file)
             token    (make-session-token profile)
             accepted (commit [(set-attr page-id shape-a :name "accepted")])
             missing  (uuid/next)
             rejected (commit [(set-attr page-id shape-b :frame-id missing)])
             [status result] (http-file-request origin token file-id :update-file-v2
                                                {:session-id (uuid/next) :revn revn :vern 0
                                                 :features cfeat/supported-features
                                                 :commits [accepted rejected]})
             [get-status recovered] (http-file-request origin token file-id :get-file nil)
             row     (last (change-rows file-id))]
         (t/is (= 200 status get-status))
         (t/is (= (inc revn) (-> result :written peek :revn) (:revn recovered)))
         (t/is (not (contains? result :repair)))
         (t/is (not (contains? result :media-relinked)))
         (t/is (= [(:commit-id rejected)] (get-in result [:rejected :commit-ids])))
         (t/is (= [{:code :frame-not-found
                    :hint (str "Frame " missing " not found")
                    :file-id file-id
                    :page-id page-id
                    :shape-id shape-b}]
                  (get-in result [:rejected :error :details])))
         (t/is (= {:commits [(stored-commit accepted)]} (get-payload row)))
         (t/is (= "accepted" (get-in recovered [:data :pages-index page-id :objects shape-a :name])))
         (t/is (= uuid/zero (get-in recovered [:data :pages-index page-id :objects shape-b :frame-id]))))))))

(t/deftest transit-v2-rejection-returns-public-validation-details
  (with-full-repair-flags
    (partial
     with-http-router
     (fn [origin]
       (let [{:keys [profile file-id page-id revn]} (setup-file)
             missing (uuid/next)
             children (get-in (stored-file file-id) [:data :pages-index page-id :objects uuid/zero :shapes])
             rejected (th/editor-commit [(set-attr page-id uuid/zero :shapes (conj children missing))] revn)
             params {:session-id (uuid/next) :revn revn :vern 0
                     :features cfeat/supported-features
                     :commits [rejected]}
             [status result] (http-file-request origin (make-session-token profile) file-id :update-file-v2 params)]
         (t/is (= 200 status))
         (t/is (= [(:commit-id rejected)] (get-in result [:rejected :commit-ids])))
         (t/is (= [{:code :child-not-found
                    :hint (str "Child " missing " not found in parent " uuid/zero)
                    :file-id file-id
                    :page-id page-id
                    :shape-id uuid/zero}]
                  (get-in result [:rejected :error :details]))))))))

(t/deftest repairs-preexisting-frame-not-found
  (with-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-a shape-b] :as ctx} (setup-file)
            broken (break-frame ctx)
            before (repair-count :repaired)
            out    (update-file (:id profile) file-id (:revn broken)
                                [(set-attr page-id shape-b :name "renamed")])
            stored (stored-file file-id)
            shape  (get-in stored [:data :pages-index page-id :objects shape-a])
            frame  (get-in stored [:data :pages-index page-id :objects (:frame-id shape)])]
        (t/is (th/success? out))
        (t/is (nil? (cfv/validate-file stored {})))
        (t/is (some? frame))
        (t/is (= "renamed"
                 (get-in stored [:data :pages-index page-id :objects shape-b :name])))
        (t/is (= 1.0 (- (repair-count :repaired) before)))))))

(t/deftest a-repaired-save-retains-its-revision-and-payload
  (with-repair-flags
    (fn []
      (let [{:keys [file-id page-id shape-b] :as ctx} (setup-file)
            broken       (break-frame ctx)
            redo-changes [(set-attr page-id shape-b :name "renamed")]
            out          (update-file-v2 ctx (:revn broken) [(commit redo-changes)])
            rows         (filterv #(> (:revn %) (:revn broken))
                                  (change-rows file-id))
            row          (first rows)
            payload      (th/db-get :file-data {:file-id file-id :id (:id row) :type "revision"}
                                    {::db/remove-deleted false})]
        (t/is (th/success? out))
        (t/is (= 1 (count rows)))
        (t/is (not-any? #(= (str "internal/repair/" (:revn broken)) (:label %))
                        (label-rows file-id)))
        (t/is (some? payload))
        (t/is (nil? (fdata/decode-metadata (:metadata payload))))
        (t/is (nil? (:deleted-at row)))
        (t/is (nil? (:deleted-at payload)))
        (t/is (= (blob/decode (:changes row))
                 (flatten-payload (blob/decode (:data payload)))))))))

(t/deftest repairs-preexisting-frame-not-found-with-schema-validation
  (with-full-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-a shape-b] :as ctx} (setup-file)
            broken           (break-frame ctx)
            n                (:revn broken)
            before-repaired  (repair-count :repaired)
            before-unrepaired (repair-count :unrepaired)
            out              (update-file (:id profile) file-id n
                                          [(set-attr page-id shape-b :name "renamed")])
            stored           (stored-file file-id)
            shape            (get-in stored [:data :pages-index page-id :objects shape-a])
            frame            (get-in stored [:data :pages-index page-id :objects (:frame-id shape)])
            labels           (label-rows file-id)
            repair           (filter #(= (str "internal/repair/" n) (:label %)) labels)]
        (t/is (th/success? out))
        (t/is (nil? (cfv/validate-file stored {})))
        (t/is (some? frame))
        (t/is (= "renamed"
                 (get-in stored [:data :pages-index page-id :objects shape-b :name])))
        (t/is (= (inc n) (:revn stored)))
        (t/is (empty? repair))
        (t/is (= 1.0 (- (repair-count :repaired) before-repaired)))
        (t/is (= 0.0 (- (repair-count :unrepaired) before-unrepaired)))))))

(t/deftest rejects-client-caused-break
  (with-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-a revn]} (setup-file)
            before (stored-file file-id)
            out    (update-file (:id profile) file-id revn
                                [(set-attr page-id shape-a :frame-id (uuid/next))])
            after  (stored-file file-id)]
        (t/is (th/success? out))
        (t/is (= :referential-integrity (get-in out [:result :rejected :error :code])))
        (t/is (= (:revn before) (:revn after)))))))

(t/deftest rejects-deleting-the-page-root
  ;; A client that deletes the root shape of a page would empty the page
  ;; and leave it unusable: the save is rejected and nothing is stored
  (with-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-a shape-b revn]} (setup-file)
            out     (update-file (:id profile) file-id revn
                                 [{:type :del-obj :page-id page-id :id uuid/zero}])
            stored  (stored-file file-id)
            objects (get-in stored [:data :pages-index page-id :objects])]
        (t/is (th/success? out))
        (t/is (= :referential-integrity (get-in out [:result :rejected :error :code])))
        (t/is (= revn (:revn stored)))
        (t/is (= [shape-a shape-b] (get-in objects [uuid/zero :shapes])))))))

(t/deftest damage-on-untouched-page-is-left
  (with-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-a revn]} (setup-file)
            page-2 (uuid/next)
            shape-c (uuid/next)
            _      (t/is (th/success?
                          (update-file (:id profile) file-id revn
                                       [{:type :add-page :id page-2 :name "page-2"}
                                        (add-rect page-2 shape-c)])))
            file   (stored-file file-id)
            _      (seed-damage (:id profile) file-id (:revn file)
                                [(set-attr page-2 shape-c :frame-id (uuid/next))])
            file   (stored-file file-id)
            out    (update-file (:id profile) file-id (:revn file)
                                [(set-attr page-id shape-a :name "on-page-1")])
            stored (stored-file file-id)
            shape  (get-in stored [:data :pages-index page-2 :objects shape-c])]
        (t/is (th/success? out))
        (t/is (nil? (get-in stored [:data :pages-index page-2 :objects (:frame-id shape)])))))))

(t/deftest growing-scope-repairs-component-touched-by-repair
  (thi/reset-idmap!)
  (with-repair-flags
    (fn []
      (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                        (assoc :revn 0)
                        (tho/add-simple-component :component1 :root1 :child1)
                        (ths/add-sample-shape :other)
                        (update-in [:data :components (thi/id :component1)]
                                   assoc :main-instance-id (uuid/next)
                                   :objects {(uuid/next) {:id (uuid/next)}}))
            page-id (thi/id :page1)
            changes [(set-attr page-id (thi/id :other) :name "renamed")]
            cfg     {::files-update/validation-timings (atom {})}
            result  (binding [pmap/*tracked* (pmap/create-tracked)]
                      (with-redefs [bfc/get-resolved-file-libraries (fn [_ _] {})]
                        (@#'files-update/process-changes-and-validate cfg file changes nil nil)))
            stored  result]
        (t/is (some? (::files-update/repair stored)))
        (t/is (nil? (cfv/validate-file stored {})))
        (t/is (nil? (get-in stored [:data :components (thi/id :component1) :objects])))))))

(t/deftest repair-on-copy-page-keeps-copy-of-lost-main
  (thi/reset-idmap!)
  (with-repair-flags
    (fn []
      (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                        (assoc :revn 0)
                        (tho/add-simple-component :component1 :root1 :child1)
                        (thf/add-sample-page :page2)
                        (thc/instantiate-component :component1 :copy1)
                        (thc/update-component :component1 :main-instance-id (uuid/next)))
            page-id (thi/id :page2)
            changes [(set-attr page-id (thi/id :copy1) :name "renamed")]
            cfg     {::files-update/validation-timings (atom {})}
            stored  (binding [pmap/*tracked* (pmap/create-tracked)]
                      (with-redefs [bfc/get-resolved-file-libraries (fn [_ _] {})]
                        (@#'files-update/process-changes-and-validate cfg file changes nil nil)))
            copy1   (get-in stored [:data :pages-index page-id :objects (thi/id :copy1)])]
        (t/is (some? (::files-update/repair stored)))
        (t/is (nil? (cfv/validate-file stored {})))
        (t/is (= (thi/id :root1)
                 (get-in stored [:data :components (thi/id :component1) :main-instance-id])))
        (t/is (= "renamed" (:name copy1)))
        (t/is (= (thi/id :root1) (:shape-ref copy1)))
        (t/is (= (thi/id :component1) (:component-id copy1)))))))

(t/deftest repair-records-timings-with-schema-validation
  (thi/reset-idmap!)
  (with-full-repair-flags
    (fn []
      (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                        (assoc :revn 0)
                        (ths/add-sample-shape :shape1)
                        (ths/update-shape :shape1 :frame-id (uuid/next)))
            changes [(set-attr (thi/id :page1) (thi/id :shape1) :name "renamed")]
            timings (atom {})
            cfg     {::files-update/validation-timings timings}
            result  (binding [pmap/*tracked* (pmap/create-tracked)]
                      (with-redefs [bfc/get-resolved-file-libraries (fn [_ _] {})]
                        (@#'files-update/process-changes-and-validate cfg file changes nil nil)))]
        (t/is (some? (::files-update/repair result)))
        (t/is (number? (:repair-ms @timings)))
        (t/is (number? (:reprocess-changes-ms @timings)))
        (t/is (number? (:validate-schema-ms @timings)))))))

(t/deftest unrepairable-rejects-and-calls-repair-once
  (with-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file)
            broken (break-frame ctx)
            calls  (atom 0)
            before (repair-count :unrepaired)
            out    (with-redefs [cfr/repair-error (fn [_ _ _ _]
                                                    (swap! calls inc)
                                                    {:redo-changes []})]
                     (update-file (:id profile) file-id (:revn broken)
                                  [(set-attr page-id shape-b :name "renamed")]))]
        (t/is (th/success? out))
        (t/is (= :referential-integrity (get-in out [:result :rejected :error :code])))
        ;; `calls` counts repairs, one per error; `break-frame` yields a
        ;; single error, so one call means one pass.
        (t/is (= 1 @calls))
        (t/is (= 1.0 (- (repair-count :unrepaired) before)))))))

(t/deftest repair-stores-and-publishes-one-ordered-revision
  (with-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file)
            broken  (break-frame ctx)
            before  (count (change-rows file-id))
            session (uuid/next)
            calls   (atom [])
            n       (:revn broken)
            out     (with-redefs [mbus/pub! (fn [_cfg & {:keys [topic message]}]
                                              (swap! calls conj {:topic topic :message message}))]
                      (update-file (:id profile) file-id n
                                   [(set-attr page-id shape-b :name "renamed")]
                                   :session-id session))
            rows    (change-rows file-id)
            new     (subvec rows before)
            labels  (label-rows file-id)
            repair  (filter #(= (str "internal/repair/" n) (:label %)) labels)
            msgs    (filter #(= :file-change (:type (:message %))) @calls)
            stored  (stored-file file-id)]
        (t/is (th/success? out))
        (t/is (= "renamed"
                 (get-in stored [:data :pages-index page-id :objects shape-b :name])))
        (t/is (= 1 (count new)))
        (t/is (= (inc n) (:revn (first new))))
        (t/is (= session (:session-id (first new))))
        (t/is (= 2 (:kind (first new))))
        (t/is (nil? (:features (first new))))
        (t/is (some? (:changes (first new))))
        (t/is (nil? (:deleted-at (first new))))
        (t/is (= (:created-at (first new)) (:updated-at (first new))))
        (t/is (= (:data stored)
                 (cpc/process-changes (:data broken) (blob/decode (:changes (first new))))))
        (t/is (empty? repair))
        (t/is (= 1 (count msgs)))
        (t/is (true? (get-in (first msgs) [:message :repaired])))
        (t/is (= session (get-in (first msgs) [:message :session-id])))
        (t/is (= (inc n) (get-in (first msgs) [:message :revn])))))))

(t/deftest repair-library-change-keeps-saver-session
  (with-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file :is-shared true)
            broken  (break-frame ctx)
            session (uuid/next)
            calls   (atom [])
            out     (with-redefs [mbus/pub! (fn [_cfg & {:keys [topic message]}]
                                              (swap! calls conj {:topic topic :message message}))]
                      (update-file (:id profile) file-id (:revn broken)
                                   [(set-attr page-id shape-b :name "renamed")]
                                   :session-id session))
            lib-msgs (filter #(= :library-change (:type (:message %))) @calls)]
        (t/is (th/success? out))
        (t/is (seq lib-msgs))
        (doseq [msg lib-msgs]
          (t/is (= session (get-in msg [:message :session-id]))))))))

(t/deftest repair-does-not-write-a-snapshot-when-periodic-snapshots-are-disabled
  (with-redefs [cf/flags (-> cf/flags
                             (conj :file-validation)
                             (disj :auto-file-snapshot))]
    (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file)
          broken (break-frame ctx)
          n      (:revn broken)
          out    (update-file (:id profile) file-id n
                              [(set-attr page-id shape-b :name "renamed")])
          labels (label-rows file-id)
          snaps  (filter #(= n (:revn %)) labels)]
      (t/is (th/success? out))
      (t/is (empty? snaps)))))

(t/deftest v2-repair-keeps-the-periodic-snapshot-of-the-original-state
  (with-redefs [cf/flags (conj cf/flags :file-validation :auto-file-snapshot)]
    (let [{:keys [file-id page-id shape-b] :as ctx} (setup-file)
          broken (break-frame ctx)
          n      (:revn broken)
          _      (th/db-update! :file {:modified-at (ct/in-past {:days 1})} {:id file-id})
          out    (update-file-v2 ctx n [(commit [(set-attr page-id shape-b :name "renamed")])])
          rows   (filter #(= n (:revn %)) (label-rows file-id))
          snap   (fsnap/get-snapshot th/*system* file-id (:id (first rows)))]
      (t/is (th/success? out))
      (t/is (= (inc n) (-> out :result :written peek :revn)))
      (t/is (= [(str "internal/snapshot/" n)] (mapv :label rows)))
      (t/is (= (:data broken)
               (:data (fdata/realize th/*system* (assoc snap :id file-id))))))))

(t/deftest srepl-repair-grows-revn-by-iterations
  (thi/reset-idmap!)
  (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                    (assoc :revn 3)
                    (ths/add-sample-shape :shape1)
                    (ths/update-shape :shape1 :frame-id (uuid/next)))
        loop    (cfr/repair-file-until-valid
                 file {}
                 (fn [file _] (cfv/validate-file file {})))
        wrapped (file-repair/repair-file file {})]
    (t/is (pos? (:iterations loop)))
    (t/is (= (+ (:revn file) (:iterations loop)) (:revn wrapped)))
    (t/is (nil? (cfv/validate-file wrapped {})))))

(t/deftest healthy-save-writes-one-change-row
  (with-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-b revn]} (setup-file)
            before (count (change-rows file-id))
            out    (update-file (:id profile) file-id revn
                                [(set-attr page-id shape-b :name "ok")])
            labels (label-rows file-id)]
        (t/is (th/success? out))
        (t/is (= 1 (- (count (change-rows file-id)) before)))
        (t/is (empty? (filter #(re-find #"^internal/repair/" (str (:label %))) labels)))))))

(t/deftest repairs-several-missing-children-on-root
  (with-full-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-a shape-b revn]} (setup-file)
            r1     (uuid/next)
            r2     (uuid/next)
            r3     (uuid/next)
            _      (seed-damage (:id profile) file-id revn
                                [(set-attr page-id uuid/zero :shapes
                                           [shape-a shape-b r1 r2 r3])])
            broken (stored-file file-id)
            errors (cfv/validate-file broken {})
            out    (update-file (:id profile) file-id (:revn broken)
                                [(set-attr page-id shape-b :name "renamed")])
            stored (stored-file file-id)
            root   (get-in stored [:data :pages-index page-id :objects uuid/zero])]
        (t/is (= [:child-not-found :child-not-found :child-not-found]
                 (mapv :code errors)))
        (t/is (= #{uuid/zero} (into #{} (map :shape-id) errors)))
        (t/is (th/success? out))
        (t/is (= [shape-a shape-b] (:shapes root)))
        (t/is (nil? (cfv/validate-file stored {})))
        (t/is (= "renamed"
                 (get-in stored [:data :pages-index page-id :objects shape-b :name])))))))

(defn- damage-page-objects
  "Apply `f` to the objects of the stored page, bypassing the change
  pipeline: no change can build a page without a valid root."
  [file-id page-id f]
  (db/tx-run! th/*system*
              (fn [cfg]
                (fdata/with-tracked-pointers cfg
                  (bfc/update-file! cfg
                                    (-> (bfc/get-file cfg file-id)
                                        (update-in [:data :pages-index page-id :objects] f)))))))

(defn- check-repairs-damaged-root
  [damage-objects]
  (with-full-repair-flags
    (fn []
      (let [{:keys [profile file-id page-id shape-a shape-b]} (setup-file)
            _      (damage-page-objects file-id page-id damage-objects)
            broken (stored-file file-id)
            before (repair-count :repaired)
            out    (update-file (:id profile) file-id (:revn broken)
                                [(set-attr page-id shape-b :name "renamed")])
            stored (stored-file file-id)
            root   (get-in stored [:data :pages-index page-id :objects uuid/zero])]
        (t/is (= [:root-not-found] (mapv :code (cfv/validate-file broken {}))))
        (t/is (th/success? out))
        (t/is (nil? (cfv/validate-file stored {})))
        (t/is (= #{shape-a shape-b} (set (:shapes root))))
        (t/is (= "renamed"
                 (get-in stored [:data :pages-index page-id :objects shape-b :name])))
        (t/is (= 1.0 (- (repair-count :repaired) before)))))))

(t/deftest repairs-page-without-root
  (check-repairs-damaged-root #(dissoc % uuid/zero)))

(t/deftest repairs-page-with-stub-root
  (check-repairs-damaged-root
   (fn [objects]
     (assoc objects uuid/zero {:shapes [(last (:shapes (get objects uuid/zero)))]}))))
