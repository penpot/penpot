;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-file-update-repair-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-json :as changes-json]
   [app.common.files.migrations :as fmg]
   [app.common.files.repair :as cfr]
   [app.common.files.revision-replay :as replay]
   [app.common.files.validate :as cfv]
   [app.common.geom.rect :as grc]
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
   [app.features.file-changes :as fchanges]
   [app.features.file-revisions :as frev]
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
   [app.srepl.helpers :as h]
   [app.srepl.procs.file-repair :as file-repair]
   [app.srepl.procs.media-refs :as media-refs]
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
   java.nio.charset.StandardCharsets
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
  ;; Seed historical damage without asking the current editor writer to
  ;; certify a revision with broken links.
  (db/tx-run! th/*system*
              (fn [cfg]
                (fdata/with-tracked-pointers cfg
                  (let [file (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)
                        file (-> file (update :data cpc/process-changes changes) (update :revn inc))]
                    (t/is (= (inc revn) (:revn file)))
                    (bfc/update-file! cfg file)
                    (frev/insert-revision cfg {:id (uuid/next) :file-id file-id :revn (:revn file)
                                               :vern (:vern file) :version (:version file) :created-at (ct/now)
                                               :profile-id profile-id :session-id (uuid/next)
                                               :redo-changes changes
                                               :commits [{:id (uuid/next) :base-revn revn
                                                          :undo-group nil :tags [] :redo-changes changes}]}))))))

(defn- stored-file
  [file-id]
  (bfc/get-file th/*system* file-id :realize? true))

(defn- change-rows
  [file-id]
  (->> (th/db-query :file-change {:file-id file-id :kind fchanges/revision-kind}
                    {::db/remove-deleted false})
       (filter #(pos? (:revn %)))
       (sort-by :revn)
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
  [{:keys [profile file-id]} revn commits & {:keys [response-format] :as opts}]
  (th/command! (with-meta (merge {::th/type :update-file-v2
                                  ::rpc/profile-id (:id profile)
                                  :id file-id
                                  :session-id (uuid/next)
                                  :revn revn
                                  :vern 0
                                  :features cfeat/supported-features
                                  :commits commits}
                                 (dissoc opts :response-format))
                 (when (= :json response-format)
                   {:app.http/request (th/make-dummy-request :headers {"accept" "application/json"})}))))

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
  [{:keys [commit-id base-revn undo-group tags]}]
  {:id commit-id :base-revn base-revn :undo-group undo-group :tags tags})

(defn- assert-received-commits
  [submitted stored]
  (let [dates (mapv :received-at stored)]
    (t/is (= (mapv stored-commit submitted) (mapv #(dissoc % :received-at) stored)))
    (t/is (every? #(and (inst? %) (= % (ct/truncate % :millis))) dates))
    (t/is (and (seq dates) (apply = dates)))))

(defn- assert-system-commit
  [entry row tag]
  (t/is (uuid? (:id entry)))
  (t/is (not= (:id row) (:id entry)))
  (t/is (= {:id (:id entry) :base-revn (dec (:revn row)) :undo-group nil
            :tags [tag]}
           entry)))

(defn- exact-redo
  [payload]
  (t/is (= #{:commits :source-commits} (set (keys payload))))
  (t/is (= 1 (count (:commits payload))))
  (get-in payload [:commits 0 :redo-changes]))

(defn- create-image
  [file-id]
  (let [storage-id (uuid/next)]
    (th/db-insert! :storage-object {:id storage-id :size 100 :backend "test"})
    (th/create-file-media-object* {:file-id file-id :media-id storage-id :mtype "image/jpeg"})))

(defn- image-fills
  [image]
  [{:fill-opacity 1 :fill-image (select-keys image [:id :width :height :mtype])}])

(defn- intermediate-fill-redo
  [page-id shape-id image]
  [{:type :mod-obj :id shape-id :page-id page-id
    :operations [{:type :set :attr :fills :val (image-fills (assoc image :id "not-a-uuid"))}
                 {:type :set :attr :fills :val (image-fills image)}
                 {:type :set :attr :fills :val []}]}])

(t/deftest a-net-zero-fill-edit-does-not-create-a-revision
  (with-full-repair-flags
    (fn []
      (let [{:keys [file-id page-id shape-b revn] :as ctx} (setup-file)
            initial (update-file-v2 ctx revn [(th/editor-commit [(set-attr page-id shape-b :fills [])] revn)])
            revn    (:revn (stored-file file-id))
            image   (create-image file-id)
            before  (mapv :id (change-rows file-id))
            redo    (intermediate-fill-redo page-id shape-b image)
            out     (update-file-v2 ctx revn [(th/editor-commit redo revn)])
            result  (:result out)]
        (t/is (th/success? initial))
        (t/is (nil? (get-in initial [:result :rejected])))
        (t/is (th/success? out))
        (t/is (nil? (:rejected result)))
        (t/is (= {:revn revn :vern 0 :written [] :accepted-no-effect true :recovery {:mode :none}} result))
        (t/is (= before (mapv :id (change-rows file-id))))
        (t/is (= [] (get-in (stored-file file-id) [:data :pages-index page-id :objects shape-b :fills])))))))

(t/deftest negotiated-repair-certifies-the-whole-edit-but-keeps-page-values-off-the-team
  (with-redefs [cf/flags (conj cf/flags :file-validation :file-catch-up)]
    (let [{:keys [file-id profile page-id shape-b] :as ctx} (setup-file :is-shared true)
          before   (break-frame ctx)
          n        (:revn before)
          edit     (th/editor-commit [(set-attr page-id shape-b :name "Private")] n)
          session  (uuid/next)
          events   (atom [])
          audited  (atom nil)
          out      (with-redefs [audit/submit (fn [_ event] (reset! audited event))
                                 mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
                     (update-file-v2 ctx n [edit] :session-id session))
          result   (:result out)
          [event team] @events
          after    (stored-file file-id)
          row      (peek (change-rows file-id))
          payload  (get-payload row)
          changes  (blob/decode (:changes row))
          catch-up {::th/type :get-file-changes ::rpc/profile-id (:id profile)
                    :file-id file-id :vern 0 :since n}
          delta    (th/command-raw! catch-up)
          identity (select-keys row [:id :revn])]
      (t/is (th/success? out))
      (t/is (= (inc n) (-> result :written peek :revn) (:revn row) (:revn after)))
      (t/is (= [(assoc identity :kind :edit)] (:written result)))
      (t/is (= (:id row) (get-in @audited [:props :file-change-id])))
      (t/is (= (assoc identity :position :before-edit) (dissoc (:repair result) :changes)))
      (t/is (seq (get-in result [:repair :changes])))
      (t/is (= {:mode :none} (:recovery result)))
      (assert-received-commits [edit] [(get-in payload [:source-commits 1])])
      (t/is (replay/valid-resolved-projection? changes))
      (t/is (= changes (exact-redo payload) (:changes event)))
      (t/is (= (:data after) (:data (replay/apply-revision before payload))))
      (t/is (= 2 (count @events)))
      (t/is (= [(:id row)] (:revision-ids event)))
      (t/is (true? (:catch-up-verified event)))
      (t/is (= [(assoc identity :session-id session :changes changes
                       :repaired true :library-change true)] (:rows delta)))
      (t/is (= (assoc delta :through n :rows [])
               (th/command-raw! (assoc catch-up :until n :expected-next-revision-id (:id row)))))
      (t/is (= delta
               (th/command-raw! (with-meta catch-up
                                  {:app.http/request (th/make-dummy-request :headers {"accept" "application/json"})}))))
      (t/is (= {:type :library-revision :file-id file-id :revn (inc n) :vern 0
                :session-id session} team)))))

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
            fix         (first (:source-commits payload))
            [file-msg lib-msg]
            @messages]
        (t/is (th/success? out))
        (t/is (= n (:revn result)))
        (t/is (= {:mode :reload} (:recovery result)))
        (t/is (= 1 (count rows)))
        (t/is (= (inc n) (-> result :written peek :revn) (:revn saved)))
        (t/is (= vern (:vern saved) (:vern row)))
        (t/is (nil? (:base-source-change-id row)))
        (t/is (= {:id (:id row) :revn (inc n) :position :before-edit}
                 (dissoc (:repair result) :changes)))
        (t/is (seq (get-in result [:repair :changes])))
        (t/is (= [{:id (:id row) :revn (inc n) :kind :edit}]
                 (:written result)))
        (assert-received-commits [first-edit second-edit] (subvec (:source-commits payload) 1))
        (assert-system-commit fix row :derived/repair)
        (t/is (= (:id row) (get-in @audited [:props :file-change-id])))
        (t/is (= 2 (count @messages)))
        (t/is (= [:file-change :library-revision] (mapv :type @messages)))
        (t/is (= (exact-redo payload) (:changes file-msg) (blob/decode (:changes row))))
        (t/is (= (:data saved) (:data (replay/apply-revision broken payload))))
        (t/is (nil? (:changes lib-msg)))
        (t/is (= [(:id row)] (:revision-ids file-msg)))
        (t/is (= vern (:vern lib-msg)))
        (t/is (= {:revn (inc n) :repaired true :session-id session :vern vern}
                 (select-keys file-msg [:revn :repair-base-revn :repaired :session-id :vern])))))))

(t/deftest json-v2-author-receives-only-the-compatible-repair
  (with-full-repair-flags
    (fn []
      (let [{:keys [file-id page-id shape-b] :as ctx} (setup-file)
            n        (:revn (break-frame ctx))
            edit     (th/editor-commit [(set-attr page-id shape-b :name "edited")] n)
            patch    {:type :mod-obj :page-id page-id :id shape-b
                      :operations [{:type :patch-applied-tokens :remove [:fill]}]}
            repair   cfr/repair-file-until-valid
            messages (atom [])
            out      (with-redefs [;; Append an idempotent removal to a real repair.
                                   cfr/repair-file-until-valid
                                   (fn [& args] (update (apply repair args) :changes conj patch))
                                   mbus/pub! (fn [_ & {:keys [message]}] (swap! messages conj message))]
                       (update-file-v2 ctx n [edit] :response-format :json))
            result   (:result out)
            event    (first @messages)]
        (t/is (= (inc n) (-> result :written peek :revn)))
        (t/is (= :before-edit (get-in result [:repair :position])))
        (t/is (= {:mode :none} (:recovery result)))
        (t/is (true? (:catch-up-verified event)))
        (t/is (true? (:repaired event)))
        (t/is (replay/valid-resolved-projection? (:changes event)))
        (t/is (= patch (peek (get-in result [:repair :changes]))))
        (t/is (= (blob/decode (:changes (peek (change-rows file-id))))
                 (:changes event)))))))

(t/deftest pure-repair-keeps-inline-changes-when-canonical-redo-exceeds-the-budget
  (with-full-repair-flags
    (fn []
      (let [{:keys [file-id page-id shape-b] :as ctx} (setup-file)
            n      (:revn (break-frame ctx))
            edit   (th/editor-commit [(set-attr page-id shape-b :name "Edited")] n)
            out    (with-redefs [files-update/catch-up-redo-limit 1]
                     (update-file-v2 ctx n [edit]))
            row    (th/db-get :file-change {:file-id file-id :revn (inc n) :kind fchanges/revision-kind})
            result (:result out)]
        (t/is (th/success? out))
        (t/is (= [{:id (:id row) :revn (inc n) :kind :edit}] (:written result)))
        (t/is (= {:mode :none} (:recovery result)))
        (t/is (= {:id (:id row) :revn (inc n) :position :before-edit}
                 (dissoc (:repair result) :changes)))
        (t/is (seq (get-in result [:repair :changes])))))))

(t/deftest a-repaired-v2-save-keeps-the-resource-clock-chosen-under-the-lock
  (with-full-repair-flags
    (fn []
      (let [{:keys [file-id page-id shape-b] :as ctx} (setup-file)
            base      (break-frame ctx)
            n         (:revn base)
            receipt   (ct/truncate (ct/now) :millis)
            effective (ct/plus receipt 1000)
            later     (ct/plus effective 1000)
            clock     (atom receipt)
            lock      db/xact-lock!
            repair    cfr/repair-file-until-valid
            color-id  (uuid/next)
            edit      (th/editor-commit [(set-attr page-id shape-b :name "Edited after repair")
                                         {:type :add-color :color {:id color-id :name "Ink" :color "#111111"}}] n)
            out       (with-redefs [ct/now (fn [] @clock)
                                    db/xact-lock! (fn [conn id]
                                                    (let [result (lock conn id)]
                                                      (when (= file-id id)
                                                        (reset! clock effective))
                                                      result))
                                    cfr/repair-file-until-valid (fn [& args]
                                                                  (reset! clock later)
                                                                  (apply repair args))]
                        (update-file-v2 ctx n [edit] :response-format :json))
            row       (peek (change-rows file-id))
            payload   (get-payload row)
            saved     (stored-file file-id)]
        (t/is (th/success? out))
        (t/is (= later @clock) "the edit was reapplied after repair")
        (t/is (= (inc n) (-> out :result :written peek :revn)))
        (t/is (= {:mode :none} (get-in out [:result :recovery])))
        (t/is (= :replace-edit (get-in out [:result :repair :position]))
              "flat editor redo cannot prove the date")
        (t/is (true? (get-in out [:result :repair :repaired])))
        (t/is (= [:derived/repair] (get-in payload [:source-commits 0 :tags])))
        (t/is (= receipt (get-in payload [:source-commits 1 :received-at])))
        (t/is (= effective (:modified-at saved) (get-in saved [:data :colors color-id :modified-at])))
        (binding [ct/*clock* (ct/fixed-clock (ct/plus later 1000))]
          (t/is (= (:data saved)
                   (:data (replay/apply-revision base payload))
                   (:data (cpc/process-file-changes base (get-in out [:result :repair :changes]) :exact)))))))))

(t/deftest a-json-author-receives-a-complete-effect-for-repair-plus-normalization
  (with-repair-flags
    (fn []
      (do
        (let [{:keys [file-id page-id shape-b] :as ctx} (setup-file)
              n      (:revn (break-frame ctx))
              where  {:file-id file-id :id file-id}
              data   (-> (th/db-get :file-data where) :data blob/decode (assoc :plugin-data nil))
              _      (th/db-update! :file-data {:data (blob/encode data)} where)
              edit   (commit [(set-attr page-id shape-b :name "Renamed")])
              result (:result (update-file-v2 ctx n [edit] :response-format :json))
              row    (peek (change-rows file-id))]
          (t/is (= {:revn n :vern 0
                    :written [{:id (:id row) :revn (inc n) :kind :edit}]
                    :recovery {:mode :none}
                    :repair {:id (:id row) :revn (inc n) :position :replace-edit
                             :changes (blob/decode (:changes row)) :repaired true}}
                   result))
          (t/is (not (contains? (:data (stored-file file-id)) :plugin-data)))
          (t/is (= [:derived/repair] (get-in (get-payload row) [:source-commits 0 :tags])))
          (t/is (replay/valid-resolved-projection? (blob/decode (:changes row)))))))))

(t/deftest a-json-author-can-use-a-repaired-edit-as-an-adjacent-precondition
  (with-repair-flags
    (fn []
      (binding [cf/flags (conj cf/flags :file-catch-up)]
        (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file)
              n      (:revn (break-frame ctx))
              saved  (:result (update-file-v2 ctx n [(commit [(set-attr page-id shape-b :name "repaired")])]
                                              :response-format :json))
              next   (:result (update-file-v2 ctx (inc n) [(commit [(set-attr page-id shape-b :name "next")])]))
              head   (:modified-at (stored-file file-id))
              check  (fn [since saved]
                       (:result (th/command! (with-meta {::th/type :get-file-changes
                                                         ::rpc/profile-id (:id profile)
                                                         :file-id file-id :vern 0
                                                         :since since :until since
                                                         :expected-next-revision-id (-> saved :written first :id)}
                                               {:app.http/request (th/make-dummy-request :headers {"accept" "application/json"})}))))]
          (t/is (= (inc n) (-> saved :written peek :revn)))
          (t/is (= :before-edit (get-in saved [:repair :position])))
          (t/is (seq (get-in saved [:repair :changes])))
          (t/is (= {:head (+ n 2) :vern 0 :through n :rows [] :head-modified-at head}
                   (check n saved)))
          (t/is (= {:head (+ n 2) :vern 0 :through (inc n) :rows [] :head-modified-at head}
                   (check (inc n) next))))))))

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
              (t/is (= :replace-edit (get-in result [:repair :position])))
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

(t/deftest ordinary-versioned-save-neither-realizes-pages-nor-reruns-migrations
  (with-redefs [cf/flags (disj cf/flags :auto-file-snapshot)]
    (let [{:keys [profile file-id page-id shape-b revn] :as ctx} (setup-file)
          extra    (uuid/next)
          changes  (into [{:type :add-page :id extra :name "Untouched"}]
                         (repeatedly 32 #(add-rect extra (uuid/next))))
          _        (t/is (th/success? (update-file (:id profile) file-id revn changes)))
          page     (get-in (bfc/get-file th/*system* file-id) [:data :pages-index extra])
          load     fdata/load-pointer
          loads    (atom [])
          rename   (set-attr page-id shape-b :name "Renamed")
          editor   cpc/process-changes
          applied  (atom [])
          out      (with-redefs [fdata/load-pointer (fn [cfg file-id fragment-id]
                                                      (swap! loads conj fragment-id)
                                                      (load cfg file-id fragment-id))
                                 fdata/realize (fn [& _] (throw (ex-info "unexpected materialization" {})))
                                 fmg/migrate-file (fn [& _] (throw (ex-info "unexpected migration" {})))
                                 replay/derive-resolved (fn [& _] (throw (ex-info "unexpected diff" {})))
                                 cpc/process-changes (fn [data changes]
                                                       (swap! applied conj changes)
                                                       (editor data changes true nil nil))]
                     (update-file-v2 ctx (inc revn) [(commit [rename])]))]
      (t/is (th/success? out))
      (t/is (= [(+ revn 2)] (mapv :revn (get-in out [:result :written]))))
      (t/is (nil? (get-in out [:result :rejected])))
      (t/is (= [[rename]] @applied))
      (t/is (not (contains? (:result out) :repair)))
      (t/is (pmap/pointer-map? page))
      (t/is (not-any? #{(pmap/get-id page)} @loads))
      (t/is (= [{:type :patch-entry :op :modify :page-id page-id :id shape-b :set {:name "Renamed"}}]
               (blob/decode (:changes (peek (change-rows file-id)))))))))

(t/deftest an-edit-that-cannot-be-replayed-exactly-aborts-before-writing
  (let [{:keys [file-id page-id revn] :as ctx} (setup-file)
        base     (stored-file file-id)
        rows     (change-rows file-id)
        data-ids #(into #{} (map :id) (th/db-query :file-data {:file-id file-id}))
        before   (data-ids)
        edit     (th/editor-commit [(set-attr page-id uuid/zero :shapes [(uuid/next)])] revn)
        ;; The server can store a damaged link without certifying it for delivery,
        ;; but the stored effect still has to reproduce the actual result.
        wrong    [{:type :patch-entry :op :modify :page-id page-id :id uuid/zero
                   :set {:shapes [(uuid/next)]}}]
        events   (atom [])
        out      (with-redefs [mbus/pub! (fn [_ & args] (swap! events conj args))
                               replay/describe-effect (constantly wrong)]
                   (binding [cf/flags (disj cf/flags :file-validation :file-schema-validation)]
                     (update-file-v2 ctx revn [edit])))
        saved    (stored-file file-id)]
    (t/is (= :invalid-revision (th/ex-code (:error out))))
    (t/is (= (mapv :id rows) (mapv :id (change-rows file-id))))
    (t/is (= before (data-ids)))
    (t/is (= (select-keys base [:revn :modified-at :data])
             (select-keys saved [:revn :modified-at :data])))
    (t/is (empty? @events))))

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

(defn- http-file-request
  [origin token file-id command params & [body-format response-format query]]
  (let [query    (or query (str "id=" file-id))
        uri      (URI/create (str origin "/api/main/methods/" (name command) "?" query
                                  (when (= :json-query response-format) "&_fmt=json")))
        json?    (= :json body-format)
        encode   (if json? cnegot/json-encode-str transit/encode-str)
        decode   (if (#{:json :json-query} response-format)
                   #(json/decode % {:key-fn json/read-kebab-key})
                   transit/decode-str)
        accept   (if (= :json response-format) "application/json" "application/transit+json")
        request  (doto (HttpRequest/newBuilder uri)
                   (.timeout (Duration/ofSeconds 10))
                   (.header "Accept" accept)
                   (.header "Cookie" (str "auth-token=" token)))
        request  (cond-> request
                   params (.header "Content-Type" (if json? "application/json" "application/transit+json"))
                   params (.POST (HttpRequest$BodyPublishers/ofString (encode (assoc params :id file-id)))))]
    (with-open [client (HttpClient/newHttpClient)]
      (let [response    (.send client (.build request) (HttpResponse$BodyHandlers/ofByteArray))
            ^bytes body (.body response)]
        (t/is (= (if (= :json-query response-format) "application/json" accept)
                 (-> response .headers (.firstValue "content-type") (.orElse nil))))
        [(.statusCode response) (decode (String. body StandardCharsets/UTF_8)) (alength body)]))))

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
          [status body]
          (with-http-router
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
      (t/is (= expected [status body]))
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
                            (http-file-request origin token file-id command body format format query))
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
              [status ack] (with-redefs [cf/flags (conj cf/flags :file-catch-up)]
                             (request :update-file-v2 query (assoc edit :vern sm/min-safe-int)))
              row           (first (:written ack))
              row-id        (if (= format :json) (parse-uuid (:id row)) (:id row))
              changes-query (str "file-id=" file-id "&vern=" sm/min-safe-int "&since=")
              [status-reload reload] (with-redefs [cf/flags (disj cf/flags :file-catch-up)]
                                       (request :get-file-changes (str changes-query restored-revn) nil))]
          (t/is (= 200 status status-reload))
          (t/is (= [restored-revn sm/min-safe-int] ((juxt :revn :vern) ack)))
          (t/is (= [{:revn head :kind (code :edit)}] (mapv #(dissoc % :id) (:written ack))))
          (t/is (= head (:revn (th/db-get :file-change {:file-id file-id :id row-id}))))
          (t/is (= {:head head :vern sm/min-safe-int :status (code :unavailable)
                    :reason (code :disabled)}
                   reload))

          (with-redefs [cf/flags (conj cf/flags :file-catch-up)]
            (let [[status-cross cross] (request :get-file-changes (str changes-query revn) nil)
                  [status-covered covered] (request :get-file-changes (str changes-query restored-revn) nil)
                  [status-adjacent adjacent] (request :get-file-changes
                                                      (str changes-query restored-revn "&until=" restored-revn
                                                           "&expected-next-revision-id=" row-id)
                                                      nil)]
              (t/is (= 200 status-cross status-covered status-adjacent))
              (t/is (= (assoc reload :reason (code :base-mismatch)) cross))
              (t/is (= {:head head :vern sm/min-safe-int :through head}
                       (select-keys covered [:head :vern :through])))
              (t/is (= [head] (mapv :revn (:rows covered))))
              (t/is (= {:head head :vern sm/min-safe-int :through restored-revn :rows []
                        :head-modified-at (:head-modified-at covered)}
                       adjacent)))))))))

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

(defn- check-http-no-effect-ack
  [format]
  (with-http-router
    (fn [origin]
      (let [{:keys [profile file-id revn]} (setup-file)
            token   (make-session-token profile)
            before  (stored-file file-id)
            audited (atom [])
            params  {:session-id (uuid/next) :revn revn :vern 0 :features cfeat/supported-features
                     :commits [(th/editor-commit [{:type :set-tokens-lib :tokens-lib nil}] revn)]}
            [status result] (with-redefs [audit/submit (fn [_ event] (swap! audited conj event))]
                              (http-file-request origin token file-id :update-file-v2 params format format))
            props   (:props (first @audited))]
        (t/is (= 200 status))
        (t/is (= {:revn revn :vern 0 :written [] :accepted-no-effect true
                  :recovery {:mode (if (= :json format) "none" :none)}}
                 result))
        (t/is (= ["update-file"] (mapv :name @audited)))
        (t/is (= {:revn revn :modified-at (:modified-at before) :outcome "saved"}
                 (select-keys props [:revn :modified-at :outcome])))
        (t/is (not (contains? props :file-change-id)))))))

(t/deftest transit-v2-acks-an-accepted-no-op-without-a-revision
  (check-http-no-effect-ack :transit))

(t/deftest json-v2-acks-an-accepted-no-op-without-a-revision
  (check-http-no-effect-ack :json))

(defn- assert-clean-params-error
  [status error hint]
  (t/is (= 400 status))
  (t/is (= {:type :validation :code :params-validation :hint hint} error)))

(defn- assert-invalid-http-change
  [format change]
  (with-http-router
    (fn [origin]
      (let [{:keys [profile file-id page-id shape-a revn] :as ctx} (setup-file)
            token  (make-session-token profile)
            prefix (th/editor-commit [(set-attr page-id shape-a :name "private redo")] revn)
            groups [prefix (th/editor-commit [(change ctx)] revn)]
            params {:session-id (uuid/next) :revn revn :vern 0}
            rows   #(th/db-query :file-change {:file-id file-id})
            data   #(th/db-query :file-data {:file-id file-id :type "revision"})
            before [(into #{} (map :id) (rows)) (into #{} (map :id) (data))]
            events (atom [])
            publish mbus/pub!
            send   (fn [method body]
                     (with-redefs [mbus/pub! (fn [bus & {:keys [topic message] :as opts}]
                                               (when (= file-id topic)
                                                 (swap! events conj message))
                                               (apply publish bus (mapcat identity opts)))]
                       (http-file-request origin token file-id method (merge params body) format)))
            [status error]
            (send :update-file-v2 {:commits groups})
            [legacy-status legacy]
            (send :update-file {:changes-with-metadata groups})
            [flat-status flat-error]
            (send :update-file {:changes (into [] (mapcat :changes) groups)})]
        (t/is (= 400 status legacy-status flat-status))
        (t/is (= :params-validation (:code error)))
        (t/is (= :update-file-v2-required (:code legacy) (:code flat-error)))
        (t/is (= #{:type :code :hint} (set (keys error))))
        (t/is (not (re-find #"private" (str error))))
        (t/is (= before [(into #{} (map :id) (rows)) (into #{} (map :id) (data))]))
        (t/is (empty? @events))
        (t/is (= revn (:revn (stored-file file-id))))))))

(defn- invalid-operation
  [op]
  (fn [{:keys [page-id shape-a]}]
    {:type :mod-obj :id shape-a :page-id page-id :operations [op]}))

(t/deftest json-array-is-not-a-change
  (assert-invalid-http-change :json (constantly ["private"])))

(t/deftest json-scalar-is-not-a-change
  (assert-invalid-http-change :json (constantly 1)))

(t/deftest json-invalid-change-discriminant
  (assert-invalid-http-change :json (constantly {:type ["private"]})))

(t/deftest json-array-is-not-an-operation
  (assert-invalid-http-change :json (invalid-operation ["private"])))

(t/deftest json-scalar-is-not-an-operation
  (assert-invalid-http-change :json (invalid-operation "private")))

(t/deftest json-invalid-operation-discriminant
  (assert-invalid-http-change :json (invalid-operation {:type {"private" true}})))

(t/deftest transit-resolved-change-is-not-an-editor-operation
  (assert-invalid-http-change :transit (invalid-operation {:type :patch-file-context :version 9})))

(t/deftest json-resolved-change-is-not-an-editor-operation
  (assert-invalid-http-change :json (invalid-operation {:type "patch-file-context" :version 9})))

(defn- shape-replacement
  [{:keys [file-id page-id shape-a]}]
  {:type :patch-entry :op :replace :page-id page-id :id shape-a
   :value (get-in (stored-file file-id) [:data :pages-index page-id :objects shape-a])})

(t/deftest transit-typed-shape-replacement-is-not-an-editor-change
  (assert-invalid-http-change :transit shape-replacement))

(t/deftest json-typed-shape-replacement-is-not-an-editor-change
  (assert-invalid-http-change
   :json (fn [ctx] (first (changes-json/encode-changes [(shape-replacement ctx)])))))

(t/deftest retired-revision-type-is-not-an-editor-change
  (assert-invalid-http-change :transit (constantly {:type :revision/context :version fmg/version})))

(t/deftest http-token-edits-are-independent-of-the-response-format
  (do
    (with-http-router
      (fn [origin]
        (let [{:keys [profile file-id page-id shape-a revn]} (setup-file)
              token  (make-session-token profile)
              params {:session-id (uuid/next) :vern 0}
              save   (fn [n assigned body-format response-format]
                       (let [edit {:type :mod-obj :page-id page-id :id shape-a
                                   :operations [{:type :patch-applied-tokens :set assigned}]}]
                         (http-file-request origin token file-id :update-file-v2
                                            (assoc params :revn n :commits [(th/editor-commit [edit] n)])
                                            body-format response-format)))
              [first-status first-save] (save revn {:fill "primary"} :transit :json)
              [second-status second-save] (save (inc revn) {:stroke-width-top "small"} :json :json-query)
              [third-status third-save] (save (+ revn 2) {:fill "brand.primary"} :json :transit)
              [fourth-status fourth-save] (save (+ revn 3) {:stroke-width-bottom "large"} :transit :transit)]
          (t/is (= 200 first-status second-status third-status fourth-status))
          (t/is (= (inc revn) (-> first-save :written peek :revn)))
          (t/is (= (+ revn 2) (-> second-save :written peek :revn)))
          (t/is (= (+ revn 3) (-> third-save :written peek :revn)))
          (t/is (= (+ revn 4) (-> fourth-save :written peek :revn)))
          (t/is (= {:fill "brand.primary" :stroke-width-top "small" :stroke-width-bottom "large"}
                   (get-in (stored-file file-id) [:data :pages-index page-id :objects shape-a :applied-tokens]))))))))

(t/deftest legacy-25-typed-replacement-survives-storage-and-both-http-formats
  (with-redefs [cf/flags (conj cf/flags :file-catch-up)]
    (with-http-router
      (fn [origin]
        (let [{:keys [profile file-id page-id shape-a revn] :as ctx} (setup-file)
              token     (make-session-token profile)
              path      [:data :pages-index page-id :objects shape-a]
              migration "legacy-25"
              legacy    (fn [shape] (-> (into {} shape) (update :selrect #(into {} %))))
              _         (db/tx-run! th/*system*
                                    (fn [cfg]
                                      (let [file (bfc/get-file cfg file-id :lock-for-update? true
                                                               :migrate? false :realize? true)]
                                        (fdata/with-tracked-pointers cfg
                                          (bfc/update-file! cfg (update-in file path legacy)))
                                        (db/delete! cfg :file-migration {:file-id file-id :name migration}))))
              base      (bfc/get-file th/*system* file-id :migrate? false :realize? true)
              [open-status opened] (http-file-request origin token file-id :get-file nil)
              migration-row (th/db-get :file-change {:file-id file-id :revn (inc revn) :kind fchanges/revision-kind})
              payload   (get-payload migration-row)
              rename    (set-attr page-id shape-a :name "Edited after migration")
              save      (update-file-v2 ctx (inc revn) [(th/editor-commit [rename] (inc revn))])
              after     (stored-file file-id)
              query     (str "file-id=" file-id "&vern=0&since=" revn)
              [transit-status transit-result]
              (http-file-request origin token file-id :get-file-changes nil nil :transit query)
              [json-status json-result]
              (http-file-request origin token file-id :get-file-changes nil nil :json-query query)
              json-changes (mapv (comp changes-json/decode-changes :changes) (:rows json-result))
              transit-changes (mapv :changes (:rows transit-result))
              replayed (reduce #(cpc/process-file-changes %1 %2 :exact) base json-changes)
              persisted (replay/apply-revision base payload)]
          (t/is (= 200 open-status json-status transit-status))
          (t/is (th/success? save))
          (t/is (not (cts/shape? (get-in base path))))
          (t/is (not (grc/rect? (get-in base (conj path :selrect)))))
          (t/is (= [(inc revn) (+ revn 2)] (mapv :revn (:rows transit-result)) (mapv :revn (:rows json-result))))
          (t/is (= (mapv str (map :id (:rows transit-result))) (mapv :id (:rows json-result))))
          (t/is (= [:patch-entry :patch-file-context] (mapv :type (first transit-changes))))
          (t/is (= ["patch-entry" "patch-file-context"] (mapv :type (get-in json-result [:rows 0 :changes]))))
          (t/is (= :replace (get-in transit-changes [0 0 :op])))
          (t/is (= #{:commits} (set (keys payload))))
          (t/is (= 1 (count (:commits payload))))
          (t/is (= transit-changes json-changes))
          (t/is (= (get-in payload [:commits 0 :redo-changes]) (first transit-changes)))
          (t/is (= (:val (first (:operations rename))) (get-in transit-changes [1 0 :set :name])))
          (t/is (= (get-in (fdata/realize th/*system* opened) path) (get-in persisted path)))
          (t/is (every? cts/shape? [(get-in replayed path) (get-in persisted path)]))
          (t/is (every? grc/rect? [(get-in replayed (conj path :selrect)) (get-in persisted (conj path :selrect))]))
          (t/is (= (seq (:migrations after)) (seq (:migrations replayed))))
          (t/is (= (:data after) (:data replayed))))))))

(t/deftest library-history-replays-the-page-component-clock-and-mixed-edit-in-both-http-formats
  (with-redefs [cf/flags (conj cf/flags :file-catch-up)]
    (with-http-router
      (fn [origin]
        (let [{:keys [profile file-id revn]} (setup-file :is-shared true)
              token        (make-session-token profile)
              page-id      (uuid/next)
              shape-id     (uuid/next)
              component-id (uuid/next)
              main-id      (uuid/next)
              set-id       (uuid/next)
              now          (inst-ms (ct/now))
              [status raw] (http-file-request origin token file-id :get-file nil)
              base         (fdata/realize th/*system* raw)
              save         (fn [n ms changes]
                             (binding [ct/*clock* (ct/fixed-clock ms)]
                               (t/is (th/success? (update-file (:id profile) file-id n changes)))))
              component    {:type :add-obj :id main-id :page-id page-id :parent-id uuid/zero :frame-id uuid/zero
                            :obj (cts/setup-shape {:id main-id :name "Button" :type :frame
                                                   :frame-id uuid/zero :parent-id uuid/zero :main-instance true
                                                   :component-root true :component-id component-id
                                                   :component-file file-id})}
              replay-rows  (fn [file rows] (reduce #(cpc/process-file-changes %1 (:changes %2) :exact) file rows))
              query        (str "file-id=" file-id "&vern=0&since=" revn)
              until        (+ revn 2)
              head         (+ revn 4)
              head-time    (ct/inst (+ now 40))
              read         #(http-file-request origin token file-id :get-file-changes nil nil %1 %2)]
          (t/is (= 200 status))
          (save revn now [{:type :add-page :id page-id :name "Library shapes"} (add-rect page-id shape-id)])
          (save (inc revn) (+ now 1) [(set-attr page-id shape-id :name "Painted")])
          (let [prefix (stored-file file-id)]
            (save (+ revn 2) (+ now 2) [component
                                        {:type :add-component :id component-id :name "Button" :path ""
                                         :main-instance-id main-id :main-instance-page page-id}])
            (save (+ revn 3) (+ now 3) [(set-attr page-id shape-id :name "Final")
                                        {:type :mod-component :id component-id :name "Card"}
                                        {:type :set-token-set :id set-id :attrs {:id set-id :name "Brand"}}])
            ;; File modification time is not the timestamp of either history row.
            (th/db-update! :file {:modified-at head-time} {:id file-id})
            (let [adjacent (:id (th/db-get :file-change {:file-id file-id :revn (inc until)
                                                         :kind fchanges/revision-kind}))
                  bounded  (str query "&until=" until "&expected-next-revision-id=" adjacent)
                  [ts tp] (read :transit bounded)
                  [js jp] (read :json-query bounded)
                  [tf tr] (read :transit query)
                  [jf jr] (read :json query)
                  [te er] (read :transit (str query "&until=" revn))
                  [je ej] (read :json (str query "&until=" revn))
                  [open fresh] (http-file-request origin token file-id :get-file nil)
                  fresh (fdata/realize th/*system* fresh)
                  decode-rows (fn [result] (mapv #(update % :changes changes-json/decode-changes) (:rows result)))
                  replayed (replay-rows base (decode-rows jr))
                  date-path [:data :components component-id :modified-at]]
              (t/is (= 200 ts js tf jf te je open))
              (t/is (= (range (inc revn) (inc until)) (mapv :revn (:rows tp)) (mapv :revn (:rows jp))))
              (t/is (= (range (inc revn) (inc head)) (mapv :revn (:rows tr)) (mapv :revn (:rows jr))))
              (t/is (= head (:head tp) (:head jp) (:head er) (:head ej)))
              (t/is (= #{:head :vern :through :rows :head-modified-at} (set (keys tp)) (set (keys jp))))
              (t/is (= until (:through tp) (:through jp)))
              (t/is (= revn (:through er) (:through ej)))
              (t/is (= [] (:rows er) (:rows ej)))
              (t/is (= head-time (:head-modified-at tp) (:head-modified-at er) (:head-modified-at tr)))
              (t/is (= (str head-time) (:head-modified-at jp) (:head-modified-at ej) (:head-modified-at jr)))
              (t/is (patches/same-value? (mapv :changes (:rows tp)) (mapv :changes (decode-rows jp))))
              (t/is (patches/same-value? (mapv :changes (:rows tr)) (mapv :changes (decode-rows jr))))
              (t/is (patches/same-data? (:data prefix) (:data (replay-rows base (:rows tp)))))
              (t/is (= (ct/inst (+ now 2))
                       (get-in (replay-rows base (take 3 (:rows tr))) date-path)))
              (t/is (= (ct/inst (+ now 3)) (get-in fresh date-path) (get-in replayed date-path)))
              (t/is (patches/same-data? (:data fresh) (:data replayed)))
              (t/is (patches/same-data? (:data fresh) (:data (replay-rows base (:rows tr)))))
              (t/is (= (:version fresh) (:version replayed)))
              (t/is (= (:features fresh) (:features replayed)))
              (t/is (= (seq (:migrations fresh)) (seq (:migrations replayed)))))))))))

(t/deftest json-v2-confirms-materialized-values-after-the-response-is-encoded
  (with-full-repair-flags
    (partial
     with-http-router
     (fn [origin]
       (let [{:keys [profile file-id page-id shape-b] :as ctx} (setup-file)
             before   (break-frame ctx)
             revn     (:revn before)
             color-id (uuid/next)
             changes  [(set-attr page-id shape-b :name "Renamed")
                       {:type :add-color :color {:id color-id :name "Ink" :color "#111111"}}]
             params   {:session-id (uuid/next) :revn revn :vern 0
                       :commits [(th/editor-commit changes revn)]}
             [status result] (http-file-request origin (make-session-token profile) file-id
                                                :update-file-v2 params :transit :json)
             row      (peek (change-rows file-id))
             effect   (:repair result)
             redo     (changes-json/decode-changes (:changes effect))
             after    (stored-file file-id)
             replayed (cpc/process-file-changes before redo :exact)]
         (t/is (= 200 status))
         (t/is (= [{:id (str (:id row)) :revn (inc revn) :kind "edit"}] (:written result)))
         (t/is (= {:id (str (:id row)) :revn (inc revn) :position "replace-edit" :repaired true}
                  (dissoc effect :changes)))
         (t/is (= {:mode "none"} (:recovery result)))
         (t/is (= (blob/decode (:changes row)) (exact-redo (get-payload row)) redo))
         (t/is (= (:modified-at after) (get-in replayed [:data :colors color-id :modified-at])))
         (t/is (= (:data after) (:data replayed))))))))

(t/deftest catch-up-storage-budgets-do-not-limit-http-response-bytes
  (with-redefs [cf/flags (conj cf/flags :file-catch-up)]
    (with-http-router
      (fn [origin]
        (let [{:keys [profile file-id page-id shape-a revn]} (setup-file)
              path  [:data :pages-index page-id :objects shape-a :name]
              ;; Both encoders escape each control character as six bytes.
              label (.repeat "\u0001" (* 768 1024))
              token (make-session-token profile)
              query (str "file-id=" file-id "&vern=0&since=" revn)]
          (db/tx-run! th/*system* h/process-file! file-id
                      (fn [file _] (assoc-in file path label)))
          (let [row           (peek (change-rows file-id))
                stored        (:data (th/db-get :file-data {:file-id file-id :id (:id row)}))
                payload       (blob/decode stored)
                stored-limit  (* 4 1024 1024)
                [json-status json-result json-bytes]
                (http-file-request origin token file-id :get-file-changes nil nil :json query)
                [transit-status transit-result transit-bytes]
                (http-file-request origin token file-id :get-file-changes nil nil :transit query)
                changes       (get-in transit-result [:rows 0 :changes])]
            (t/is (= 200 json-status transit-status))
            (t/is (< (alength ^bytes stored) stored-limit (min json-bytes transit-bytes)))
            (t/is (= (inc revn) (:through json-result) (:through transit-result)))
            (t/is (= #{:commits} (set (keys payload))))
            (t/is (= 1 (count (:commits payload))))
            (t/is (= (get-in payload [:commits 0 :redo-changes])
                     (changes-json/decode-changes (get-in json-result [:rows 0 :changes]))
                     changes))
            (t/is (= (count label) (count (get-in changes [0 :set :name]))))))))))

(t/deftest a-json-encoding-failure-does-not-lose-a-committed-save-or-publish-a-partial-range
  (with-redefs [cf/flags (conj cf/flags :file-catch-up)]
    (with-http-router
      (fn [origin]
        (let [{:keys [profile file-id page-id shape-a revn] :as ctx} (setup-file)
              token      (make-session-token profile)
              color      {:id (uuid/next) :name "Ink" :color "#111111"}
              changes    [{:type :add-color :color color}]
              earlier    [(set-attr page-id shape-a :name "Before the dated edit")]
              first-edit (update-file-v2 ctx revn [(th/editor-commit earlier revn)])
              events     (atom [])
              publish    mbus/pub!
              encode     changes-json/encode-changes
              params     {:session-id (uuid/next) :revn (inc revn) :vern 0
                          :commits [(th/editor-commit changes (inc revn))]}
              query      (str "file-id=" file-id "&vern=0&since=" revn)]
          (t/is (th/success? first-edit))
          (with-redefs [changes-json/encode-changes
                        (fn [changes]
                          (if (some cpc/resolved-change? changes)
                            (throw (ex-info "Cannot represent this effect in JSON" {}))
                            (encode changes)))
                        mbus/pub! (fn [bus & {:keys [message] :as opts}]
                                    (when (and (= file-id (:file-id message)) (= :file-change (:type message)))
                                      (swap! events conj message))
                                    (apply publish bus (mapcat identity opts)))]
            (let [[save-status result] (http-file-request origin token file-id :update-file-v2 params :transit :json)
                  [read-status range]  (http-file-request origin token file-id :get-file-changes nil nil :json query)
                  row                  (peek (change-rows file-id))]
              (t/is (= 200 save-status read-status))
              (t/is (= (+ revn 2) (-> result :written peek :revn) (:revn (stored-file file-id))))
              (t/is (not (contains? result :repair)))
              (t/is (= {:mode "reload"} (:recovery result)))
              (t/is (string? (:received-at result)))
              (t/is (= {:head (+ revn 2) :vern 0 :status "unavailable" :reason "history-unavailable"} range))
              (t/is (= [(blob/decode (:changes row))] (mapv :changes @events))))))))))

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

(t/deftest ordinary-v2-relink-reaches-history-and-peers
  (let [{:keys [profile file-id page-id shape-b revn] :as ctx} (setup-file)
        before   (stored-file file-id)
        source   (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        image    (create-image (:id source))
        edit     (th/editor-commit [(set-attr page-id shape-b :fills (image-fills image))] revn)
        events   (atom [])
        out      (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                           (when (= :file-change (:type message))
                                             (swap! events conj message)))]
                   (update-file-v2 ctx revn [edit]))
        row      (peek (change-rows file-id))
        payload  (get-payload row)
        after    (stored-file file-id)
        redo     (blob/decode (:changes row))]
    (t/is (th/success? out))
    (t/is (true? (get-in out [:result :media-relinked])))
    (t/is (= (inc revn) (-> out :result :written peek :revn) (:revn row) (:revn after)))
    (t/is (= {:id (:id row) :revn (inc revn) :position :replace-edit :changes redo}
             (get-in out [:result :repair])))
    (t/is (= [:derived/media-relink] (get-in payload [:source-commits 1 :tags])))
    (t/is (= [[(:id row)]] (mapv :revision-ids @events)))
    (assert-received-commits [edit] (subvec (:source-commits payload) 0 1))
    (t/is (replay/valid-resolved-projection? redo))
    (t/is (= (exact-redo payload) redo (:changes (first @events))
             (get-in out [:result :repair :changes])))
    (t/is (not= (:id image) (get-in after [:data :pages-index page-id :objects shape-b :fills 0 :fill-image :id])))
    (t/is (= (:data after) (cpc/process-changes (:data before) redo)))))

(t/deftest deleted-shape-does-not-leave-a-media-clone
  (let [{:keys [profile file-id page-id revn] :as ctx} (setup-file)
        source   (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        image    (create-image (:id source))
        id       (uuid/next)
        add      (assoc-in (th/add-rect-change page-id id) [:obj :fills] (image-fills image))
        out      (update-file-v2 ctx revn [(th/editor-commit [add {:type :del-obj :page-id page-id :id id}])])]
    (t/is (= {:revn revn :vern 0 :written [] :accepted-no-effect true :recovery {:mode :none}}
             (:result out)))
    (t/is (empty? (th/db-query :file-media-object {:file-id file-id})))
    (t/is (= revn (:revn (stored-file file-id))))))

(t/deftest the-only-media-clone-comes-from-the-final-value-of-a-surviving-shape
  (let [{:keys [profile file-id page-id shape-b revn] :as ctx} (setup-file)
        base       (stored-file file-id)
        source     (th/create-file* 2 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)})
        discarded  (create-image (:id source))
        final      (create-image (:id source))
        operations [(set-attr page-id shape-b :fills (image-fills discarded))
                    (set-attr page-id shape-b :fills (image-fills final))]
        result     (:result (update-file-v2 ctx revn [(th/editor-commit operations revn)]))
        [clone :as clones] (th/db-query :file-media-object {:file-id file-id})
        after      (stored-file file-id)
        stored     (get-payload (peek (change-rows file-id)))
        replayed   (replay/apply-revision base stored)
        path       [:data :pages-index page-id :objects shape-b :fills 0 :fill-image :id]]
    (t/is (= 1 (count clones)))
    (t/is (true? (:media-relinked result)))
    (t/is (not= (:id discarded) (:id final) (:id clone)))
    (t/is (= (:media-id final) (:media-id clone)))
    (t/is (= (:id clone) (get-in after path) (get-in replayed path)))
    (t/is (= (:data after) (:data replayed)))))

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
             [status result] (do
                               (http-file-request origin token file-id :update-file-v2 params))
             [get-status recovered] (http-file-request origin token file-id :get-file nil)
             rows      (filterv #(> (:revn %) n) (change-rows file-id))
             row       (first rows)
             payload   (get-payload row)
             [fix stored-edit relink] (:source-commits payload)
             public-redo (blob/decode (:changes row))
             refs      (th/db-query :file-media-object {:file-id file-id})
             linked-id (:id (first refs))]
         (t/is (= 200 status get-status))
         (t/is (= {:revn n :vern 0 :media-relinked true :recovery {:mode :none}
                   :written [{:id (:id row) :revn (inc n) :kind :edit}]
                   :repair {:id (:id row) :revn (inc n) :position :replace-edit
                            :changes public-redo :repaired true}}
                  result))
         (t/is (= [(inc n)] (mapv :revn rows)))
         (t/is (= session (:session-id row)))
         (t/is (replay/valid-resolved-projection? public-redo))
         (t/is (= public-redo (exact-redo payload)))
         (assert-received-commits [edit] [stored-edit])
         (assert-system-commit fix row :derived/repair)
         (assert-system-commit relink row :derived/media-relink)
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
             payload  (get-payload edit)]
         (t/is (= 200 status))
         (t/is (= {:revn n :vern 0 :recovery {:mode :none}
                   :written [{:id (:id edit) :revn (inc n) :kind :edit}]
                   :repair {:id (:id edit) :revn (inc n) :position :before-edit}}
                  (update result :repair dissoc :changes)))
         (t/is (seq (get-in result [:repair :changes])))
         (assert-received-commits [commit] (subvec (:source-commits payload) 1))
         (t/is (= (exact-redo payload) (blob/decode (:changes edit))))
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
                   [:library-revision (inc n) (inc n)]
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
         (t/is (= [(inc revn)] (mapv :revn rows)))
         (t/is (= (blob/decode (:changes (first rows))) (exact-redo (get-payload (first rows)))))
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
             [status result] (do
                               (http-file-request origin token file-id :update-file-v2
                                                  params))
             [get-status recovered] (http-file-request origin token file-id :get-file nil)
             rows     (->> (change-rows file-id) (filter #(> (:revn %) n)) (sort-by :revn))
             row      (first rows)
             payload  (get-payload row)
             fix      (first (:source-commits payload))]
         (t/is (= 200 status get-status))
         (t/is (= [(inc n)] (mapv :revn rows)))
         (t/is (= (inc n) (-> result :written peek :revn) (:revn recovered)))
         (t/is (= (mapv :id rows) (mapv :id (:written result))))
         (t/is (= {:id (:id row) :revn (inc n) :position :before-edit}
                  (dissoc (:repair result) :changes)))
         (assert-received-commits [commit] (subvec (:source-commits payload) 1))
         (t/is (= (blob/decode (:changes row)) (exact-redo payload)))
         (assert-system-commit fix row :derived/repair)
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
             [status result] (do
                               (http-file-request origin token file-id :update-file-v2
                                                  {:session-id (uuid/next) :revn revn :vern 0
                                                   :features cfeat/supported-features
                                                   :commits [accepted rejected]}))
             [get-status recovered] (http-file-request origin token file-id :get-file nil)
             row     (last (change-rows file-id))]
         (t/is (= 200 status get-status))
         (t/is (= (inc revn) (-> result :written peek :revn) (:revn recovered)))
         (t/is (= :replace-edit (get-in result [:repair :position])))
         (t/is (not (contains? (:repair result) :repaired)))
         (t/is (= [(:commit-id rejected)] (get-in result [:rejected :commit-ids])))
         (t/is (= [{:code :frame-not-found
                    :hint (str "Frame " missing " not found")
                    :file-id file-id
                    :page-id page-id
                    :shape-id shape-b}]
                  (get-in result [:rejected :error :details])))
         (let [payload (get-payload row)]
           (assert-received-commits [accepted] (:source-commits payload))
           (t/is (= (blob/decode (:changes row)) (exact-redo payload))))
         (t/is (= (blob/decode (:changes row)) (get-in result [:repair :changes])))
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
         (t/is (= [] (:written result)))
         (t/is (= {:mode :none} (:recovery result)))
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
        (t/is (= {:replay-vern 0 :repaired true} (fdata/decode-metadata (:metadata payload))))
        (t/is (nil? (:deleted-at row)))
        (t/is (nil? (:deleted-at payload)))
        (t/is (= (blob/decode (:changes row))
                 (exact-redo (blob/decode (:data payload)))))))))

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
                 (:data (replay/apply-revision broken (get-payload (first new))))))
        (t/is (empty? repair))
        (t/is (= 1 (count msgs)))
        (t/is (true? (get-in (first msgs) [:message :repaired])))
        (t/is (= session (get-in (first msgs) [:message :session-id])))
        (t/is (= (inc n) (get-in (first msgs) [:message :revn])))))))

(t/deftest repair-library-notice-keeps-the-saver-session-only-on-the-bus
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
            library (filterv #(= (:default-team-id profile) (:topic %)) @calls)]
        (t/is (th/success? out))
        (t/is (= [{:type :library-revision
                   :file-id file-id
                   :revn (inc (:revn broken))
                   :vern (:vern broken)
                   :session-id session}]
                 (mapv :message library)))))))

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

(t/deftest srepl-repair-leaves-numbering-to-the-writer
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
    (t/is (= (:revn file) (:revn wrapped)))
    (t/is (nil? (cfv/validate-file wrapped {})))))

(t/deftest administrative-repairs-replay-and-skip-no-ops
  (let [{:keys [file-id] :as ctx} (setup-file)
        broken (break-frame ctx)
        repair (fn [cfg]
                 (db/tx-run! cfg h/process-file! file-id file-repair/repair-file
                             {::h/with-libraries? true}))
        check  (fn [before]
                 (let [after (stored-file file-id)
                       row   (th/db-get :file-change {:file-id file-id :revn (inc (:revn before))
                                                      :kind fchanges/revision-kind})
                       state #(select-keys % [:data :features :migrations :version])]
                   (t/is (some-> (:changes row) blob/decode replay/valid-resolved-projection?))
                   (t/is (= (inc (:revn before)) (:revn after)))
                   (t/is (= (state after) (state (replay/apply-revision before (get-payload row)))))
                   after))]
    (do
      (repair (assoc th/*system* ::db/rollback true))
      (t/is (= (:revn broken) (:revn (stored-file file-id))))
      (repair th/*system*)
      (let [fixed (check broken)]
        (repair th/*system*)
        (t/is (= (:revn fixed) (:revn (stored-file file-id))))
        (db/tx-run! th/*system* media-refs/fix-media-refs {:id file-id})
        (t/is (contains? (:migrations (check fixed)) "internal/procs/media-refs"))))))

(t/deftest ordinary-save-captures-document-attributes-inside-the-transaction
  (do
    (let [{:keys [file-id revn] :as ctx} (setup-file :is-shared true)
          events  (atom [])
          changes [{:type :set-base-font-size :base-font-size "17"}]
          _       (th/db-update! :file {:has-media-trimmed true :modified-at (ct/inst 1000)} {:id file-id})
          out     (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
                    (update-file-v2 ctx revn [(commit changes)]))
          after   (stored-file file-id)
          row     (peek (change-rows file-id))
          [event team] @events]
      (t/is (th/success? out))
      (t/is (= [:file-change :library-revision] (mapv :type @events)))
      (t/is (= [(:id row)] (:revision-ids event)))
      (t/is (= (:vern after) (:vern team)))
      (t/is (= {:set {:revn (inc revn) :modified-at (:modified-at after) :has-media-trimmed false
                      :options (get-in after [:data :options])}}
               (:document-attrs (transit/decode-str (transit/encode-str event)))))
      (t/is (= #{:type :file-id :revn :vern :session-id} (set (keys team))))
      (t/is (not (contains? (:result out) :document-attrs)))
      (t/is (= [{:type :patch-data :set {:options (get-in after [:data :options])}}]
               (blob/decode (:changes row)) (:changes event)))
      (t/is (= #{:commits :source-commits} (set (keys (get-payload row))))))))

(t/deftest system-repair-removes-options-without-leaking-plugin-data
  (do
    (let [{:keys [file-id revn]} (setup-file :is-shared true)
          events  (atom [])
          fix     (fn [file _]
                    (-> file
                        (update :data dissoc :options)
                        (assoc-in [:data :plugin-data] {:private {"key" "secret"}})))]
      (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
        (db/tx-run! th/*system* h/process-file! file-id fix))
      (let [[event team] @events]
        (t/is (= 2 (count @events)))
        (t/is (= {:set {:revn (inc revn)} :remove [:options]} (:document-attrs event)))
        (t/is (= "secret" (get-in event [:changes 0 :set :plugin-data :private "key"])))
        (t/is (= {:type :library-revision :file-id file-id :revn (inc revn) :vern 0} team))))))

(t/deftest administrative-repair-does-not-announce-a-library-in-a-marked-project
  (let [{:keys [file-id revn]} (setup-file :is-shared true)
        project-id (:project-id (stored-file file-id))
        events     (atom [])]
    (th/db-update! :project {:deleted-at (ct/now)} {:id project-id})
    (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}] (swap! events conj [topic message]))]
      (db/tx-run! th/*system* h/process-file! file-id
                  (fn [file _] (assoc-in file [:data :options :base-font-size] "17"))))
    (t/is (= [[file-id :file-change (inc revn)]]
             (mapv (fn [[topic message]] [topic (:type message) (:revn message)]) @events)))
    (t/is (= (inc revn) (:revn (stored-file file-id))))))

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
