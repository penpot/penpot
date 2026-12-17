;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-page-persistence-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.fressian :as fres]
   [app.common.types.objects-map :as omap]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.metrics :as mtx]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files-update :as fu]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [backend-tests.save-equivalence :as eq]
   [clojure.test :as t])
  (:import
   io.prometheus.client.CollectorRegistry
   java.io.IOException
   java.nio.ByteBuffer
   java.util.concurrent.CyclicBarrier
   java.util.concurrent.TimeUnit))

(defn- init
  [run]
  (let [resolve-features cfeat/get-enabled-features]
    (th/init-config
     #(with-redefs [cfeat/get-enabled-features resolve-features]
        (binding [cf/flags (conj (eq/strict-flags cf/flags)
                                 :feature-fdata-pointer-map :feature-fdata-objects-map)]
          (th/init-system run))))))

(t/use-fixtures :once init)
(t/use-fixtures :each th/database-reset)

(def ^:private page (th/mk-uuid "first-page"))
(def ^:private other (th/mk-uuid "second-page"))
(def ^:private rect (th/mk-uuid "rect"))
(def ^:private edit (th/add-rect-change page rect))
(def ^:private add-page {:type :add-page :id other :name "Other"})

(defn- create-file
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :page-id page})]
    {::th/type :update-file-v2
     ::rpc/profile-id (:id profile)
     :id (:id file) :revn (:revn file) :vern (:vern file)
     :session-id (uuid/next) :features cfeat/supported-features}))

(defn- get-file
  [params]
  (bfc/get-file th/*system* (:id params) :migrate? false))

(defn- get-page
  [params id]
  (get-in (get-file params) [:data :pages-index id]))

(defn- get-fragments
  [params]
  (into #{} (map :id) (th/db-query :file-data {:file-id (:id params) :type "fragment"})))

(defn- command
  [params]
  (let [out (th/command! params)]
    (t/is (nil? (:error out)))
    (:result out)))

(defn- save
  [params changes]
  (let [result (command (assoc params :commits [(th/editor-commit changes (:revn params))]))]
    (t/is (= (inc (:revn params)) (:saved-revn result)))
    (assoc params :revn (:saved-revn result))))

(defn- get-encoding-count
  []
  (th/get-counter-total "penpot_rpc_update_file_page_encoding_v4_milliseconds_count"))

(defn- check-route
  [enabled expected run]
  (let [before (get-encoding-count)
        encode blob/encode
        pages  (atom [])]
    (binding [cf/flags (cond-> cf/flags enabled (conj :file-page-encoding-v4))]
      (with-redefs [blob/encode (fn
                                  ([data] (encode data nil))
                                  ([data opts]
                                   (when (:stream opts)
                                     (swap! pages conj (:id data)))
                                   (encode data opts)))]
        (let [result (run)]
          (t/is (= (frequencies expected) (frequencies @pages)))
          (t/is (== (count expected) (- (get-encoding-count) before)))
          result)))))

(defn- get-validation-count
  [step]
  (or (.getSampleValue ^CollectorRegistry (mtx/get-registry (mtx/instance th/*system*))
                       "penpot_rpc_update_file_validation_timing_count"
                       (into-array String ["step"]) (into-array String [step]))
      0.0))

(t/deftest default-writer-can-be-disabled-between-strict-saves
  (let [flags  (conj th/default-flags :enable-feature-fdata-pointer-map :disable-auto-file-snapshot
                     :enable-file-validation :enable-file-schema-validation)
        before (get-encoding-count)
        saved  (binding [cf/flags (#'cf/parse-flags {:flags flags})]
                 (save (create-file) [edit]))]
    (t/is (= (inc before) (get-encoding-count)))
    (binding [cf/flags (#'cf/parse-flags {:flags (conj flags :disable-file-page-encoding-v4)})]
      (save saved [{:type :mod-page :id page :name "Changed"}]))
    (t/is (= (inc before) (get-encoding-count)))))

(t/deftest strict-save-counts-only-page-encoding-not-the-automatic-snapshot
  (let [params  (create-file)
        counts  #(mapv get-validation-count ["validate-affected" "validate-schema"])
        checks  (counts)
        before  (get-encoding-count)
        timing  #(th/get-counter-total "penpot_rpc_update_file_page_encoding_v4_milliseconds_sum")
        elapsed (timing)
        result  (binding [cf/flags (conj cf/flags :file-page-encoding-v4 :auto-file-snapshot)]
                  (command (assoc params :commits [(th/editor-commit [edit])])))]
    (t/is (= (mapv inc checks) (counts)))
    (t/is (= (inc before) (get-encoding-count)))
    (t/is (< elapsed (timing)))
    (t/is (= {"main" 1 "fragment" 2 "revision" 1 "snapshot" 1}
             (frequencies (map :type (th/db-query :file-data {:file-id (:id params)})))))
    (t/is (= #{:revn :vern :written :saved-revn :recovery :edit-matches-request} (set (keys result))))))

(t/deftest request-cannot-enable-page-encoding
  (let [params (assoc (create-file) :commits [(th/editor-commit [edit])] :file-page-encoding-v4 true)
        out    (check-route false [] #(th/command! params))]
    (t/is (th/ex-of-code? (:error out) :params-validation))
    (t/is (zero? (:revn (get-file params))))))

(defn- get-stored-data
  [params id]
  (let [row         (first (th/db-query :file-data {:file-id (:id params) :id id}))
        lookup      (fres/overwrite-read-handlers
                     {:name "penpot/objects-map/v3" :rfn fres/read-object!})]
    (binding [fres/*read-handler-lookup* lookup]
      (db/run! th/*system*
               (fn [cfg]
                 (blob/decode (:data (fdata/resolve-file-data cfg row))))))))

(t/deftest ordinary-and-streamed-fragments-use-the-same-objects-map-tag
  (let [params (save (create-file) [edit add-page])
        other-pointer (pmap/get-id (get-page params other))
        saved (check-route true [page]
                           #(save params [{:type :mod-page :id page :name "Streamed"}]))
        other (pmap/get-id (get-page saved other))
        prior (pmap/get-id (get-page params page))
        next  (pmap/get-id (get-page saved page))]
    (t/is (bytes? (get-in (get-stored-data params prior) [:objects rect])))
    (t/is (bytes? (get-in (get-stored-data saved next) [:objects rect])))
    (t/is (= other-pointer other))
    (fdata/with-pointers th/*system*
      (t/is (= "Streamed" (:name @(get-page saved page)))))))

(t/deftest a-cold-storage-file-can-restore-byte-backed-objects
  (with-redefs [cf/config (assoc cf/config :file-data-backend "storage")]
    (let [params  (save (create-file) [edit add-page])
          request {::rpc/profile-id (::rpc/profile-id params) :file-id (:id params)}
          saved   (save params [{:type :mod-page :id page :name "Original bytes"}])
          before  (pmap/get-id (get-page saved page))]
      (let [snapshot (command (assoc request ::th/type :create-file-snapshot :label "Byte-backed objects"))]
        (save saved [{:type :mod-page :id page :name "Changed"}])
        (command (assoc request ::th/type :restore-file-snapshot :id (:id snapshot))))
      (t/is (= before (pmap/get-id (get-page saved page))))
      (t/is (bytes? (get-in (get-stored-data saved before) [:objects rect])))
      (let [loaded (bfc/get-file th/*system* (:id saved) :realize? true)]
        (t/is (= "Original bytes" (get-in loaded [:data :pages-index page :name])))))))

(defn- check-switch
  [enabled backend]
  (with-redefs [cf/config (assoc cf/config :file-data-backend backend)]
    (let [params   (check-route true [] create-file)
          file-id  (:id params)
          request  {::rpc/profile-id (::rpc/profile-id params) :file-id file-id}
          previous (:storage-object-id (get-file params))
          writes   (atom [])
          upsert   fdata/upsert!
          saved    (with-redefs [fdata/upsert! (fn [cfg row]
                                                 (swap! writes conj (select-keys row [:type :storage-object-id]))
                                                 (upsert cfg row))]
                     (check-route enabled (if enabled [page other] [])
                                  #(save params [edit add-page])))
          snapshot (check-route enabled []
                                #(command (assoc request ::th/type :create-file-snapshot :label "Before edit")))
          reload   #(get-in (bfc/get-file th/*system* file-id :realize? true) [:data :pages-index page])
          retained (pmap/get-id (get-page saved other))
          original (pmap/get-id (get-page saved page))
          rename   {:type :mod-page :id page :name "Changed"}]
      (t/is (= (= backend "storage") (uuid? previous)))
      (t/is (= [previous] (mapv :storage-object-id (filter #(= "main" (:type %)) @writes))))
      (t/is (every? (comp nil? :storage-object-id) (remove #(= "main" (:type %)) @writes)))
      (t/is (every? #(= backend (:backend %)) (th/db-query :file-data {:file-id file-id})))
      (check-route (not enabled) (if enabled [] [page])
                   (fn []
                     (t/is (= "rect" (get-in (reload) [:objects rect :name])))
                     (save saved [rename])
                     (t/is (= "Changed" (:name (reload))))
                     (t/is (= retained (pmap/get-id (get-page saved other))))
                     (t/is (not= original (pmap/get-id (get-page saved page))))
                     (command (assoc request ::th/type :restore-file-snapshot :id (:id snapshot)))
                     (t/is (= original (pmap/get-id (get-page saved page))))
                     (t/is (= "rect" (get-in (reload) [:objects rect :name]))))))))

(t/deftest ordinary-db-reader-edits-and-restores-streamed-pages
  (check-switch true "db"))

(t/deftest streamed-db-writer-edits-and-restores-ordinary-pages
  (check-switch false "db"))

(t/deftest ordinary-storage-reader-edits-and-restores-streamed-pages
  (check-switch true "storage"))

(t/deftest streamed-storage-writer-edits-and-restores-ordinary-pages
  (check-switch false "storage"))

(t/deftest legacy-rpc-keeps-the-ordinary-writer
  (let [params (create-file)]
    (check-route true [] #(command (assoc params ::th/type :update-file :changes [edit])))
    (t/is (= 1 (:revn (get-file params))))))

(t/deftest external-persistence-keeps-the-ordinary-writer
  (let [params (create-file)]
    (check-route true []
                 #(db/tx-run! th/*system*
                              (fn [cfg]
                                (fdata/with-tracked-pointers cfg
                                  (fu/persist-file! cfg (assoc-in (get-file params)
                                                                  [:data :pages-index page :name] "External"))))))
    (fdata/with-pointers th/*system*
      (t/is (= "External" (:name (get-page params page)))))))

(t/deftest inline-pages-keep-the-ordinary-writer
  (binding [cf/flags (disj cf/flags :feature-fdata-pointer-map)]
    (let [params (create-file)
          saved  (check-route true [] #(save params [edit]))
          data   (get-stored-data saved (:id saved))]
      (t/is (empty? (get-fragments saved)))
      (t/is (bytes? (get-in data [:pages-index page :objects rect])))
      (let [loaded (command (assoc saved ::th/type :get-file))]
        (t/is (= rect (get-in loaded [:data :pages-index page :objects rect :id])))))))

(t/deftest plain-objects-keep-the-ordinary-writer
  (binding [cf/flags (disj cf/flags :feature-fdata-objects-map)]
    (let [params (create-file)]
      (check-route true [] #(save params [edit]))
      (fdata/with-pointers th/*system*
        (t/is (not (omap/objects-map? (:objects (get-page params page)))))))))

(defn- check-version
  [version]
  (let [params (create-file)
        before (get-fragments params)]
    (with-redefs [cf/config (if version
                              (assoc cf/config :default-blob-version version)
                              (dissoc cf/config :default-blob-version))]
      (check-route true [] #(save params [edit]))
      (let [rows (th/db-query :file-data {:file-id (:id params) :type "fragment"})
            new  (remove (comp before :id) rows)]
        (t/is (= 1 (count new)))
        (t/is (= (or version 5) (.getShort (ByteBuffer/wrap (:data (first new))))))
        (t/is (= 4 (.getShort (ByteBuffer/wrap (blob/encode {} {:version 4})))))))))

(t/deftest blob-v1-keeps-the-ordinary-writer (check-version 1))
(t/deftest blob-v3-keeps-the-ordinary-writer (check-version 3))
(t/deftest blob-v5-keeps-the-ordinary-writer (check-version 5))
(t/deftest unset-blob-version-uses-the-ordinary-default (check-version nil))

(t/deftest matching-fragment-ids-do-not-prove-page-identity
  (let [params (create-file)]
    (fdata/with-tracked
      (let [tracked (pmap/wrap {:id page :name "Tracked" :objects (omap/create)})
            final   (fdata/with-untracked (assoc tracked :name "Other version"))
            cfg     (assoc th/*system* ::fdata/encode-page
                           (fn [_] (throw (AssertionError. "Streamed a different pointer"))))]
        (t/is (= (pmap/get-id tracked) (pmap/get-id final)))
        (fdata/persist-pointers! cfg (:id params) {page final})
        (t/is (= "Tracked" (:name (fdata/load-pointer cfg (:id params) (pmap/get-id tracked)))))))))

(t/deftest wrapping-a-loaded-legacy-page-does-not-load-its-neighbor
  (let [params  (binding [cf/flags (disj cf/flags :feature-fdata-objects-map)]
                  (save (create-file) [add-page]))
        before  (get-fragments params)
        cold    (pmap/get-id (get-page params other))
        persist fu/persist-file!
        third   (uuid/next)]
    (with-redefs [fu/persist-file!
                  (fn [cfg file]
                    (let [pages (get-in file [:data :pages-index])]
                      ;; Load only the first legacy page before wrapping.
                      (t/is (not (omap/objects-map? (:objects (get pages page)))))
                      (t/is (not (pmap/loaded? (get pages other))))
                      (let [result (persist cfg file)]
                        (t/is (not (pmap/loaded? (get pages other))))
                        result)))]
      (check-route true [page third] #(save params [(assoc add-page :id third)])))
    (t/is (= cold (pmap/get-id (get-page params other))))
    (t/is (= (conj before (pmap/get-id (get-page params page)) (pmap/get-id (get-page params third)))
             (get-fragments params)))
    (fdata/with-pointers th/*system*
      (t/is (omap/objects-map? (:objects (get-page params page))))
      (t/is (not (omap/objects-map? (:objects (get-page params other))))))))

(t/deftest repair-writes-the-extra-fragment-but-streams-only-the-final-page
  (let [params (save (create-file) [edit])
        path   [:data :pages-index page :objects rect :frame-id]]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fdata/with-tracked-pointers cfg
                    (bfc/update-file! cfg (assoc-in (get-file params) path (uuid/next))))))
    (let [before (get-fragments params)
          change (th/add-rect-change page (uuid/next))
          out    (check-route true [page] #(command (assoc params :commits [(th/editor-commit [change] 1)])))
          fresh  (remove before (get-fragments params))
          final  (pmap/get-id (get-page params page))
          extra  (first (remove #{final} fresh))]
      (t/is (= :before-edit (get-in out [:repair :position])))
      (t/is (= 2 (count fresh)))
      (t/is (some #{final} fresh))
      (when extra
        (let [data (fdata/load-pointer th/*system* (:id params) extra)]
          (t/is (= page (:id data)))
          (t/is (nil? (get-in data [:objects (:id change)])))))
      (fdata/with-pointers th/*system*
        (t/is (= uuid/zero (get-in (get-file params) path)))
        (t/is (= "rect" (get-in (get-page params page) [:objects (:id change) :name])))))))

(t/deftest storage-rollback-preserves-references-and-leaves-uploads-touched
  (with-redefs [cf/config (assoc cf/config :file-data-backend "storage")]
    (let [params   (create-file)
          where    {:file-id (:id params)}
          refs     #(into {} (map (juxt :id :storage-object-id)) (th/db-query :file-data where))
          before   (refs)
          attempts (get-encoding-count)
          messages (atom [])
          uploads  (atom [])
          encode   blob/encode
          upsert   fdata/upsert!
          out      (binding [cf/flags (conj cf/flags :file-page-encoding-v4)]
                     (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! messages conj message))
                                   fdata/upsert! (fn [cfg row]
                                                   (let [result (upsert cfg row)]
                                                     (swap! uploads conj [(:type row) (:storage-object-id result)])
                                                     result))
                                   blob/encode (fn
                                                 ([data] (encode data nil))
                                                 ([data opts]
                                                  (when (and (:stream opts) (= 2 (count @uploads)))
                                                    (throw (IOException. "Second page failed")))
                                                  (encode data opts)))]
                       (th/command! (assoc params :commits [(th/editor-commit [edit add-page])]))))]
      (t/is (= "Second page failed" (some-> out :error ex-message)))
      (t/is (== 2 (- (get-encoding-count) attempts)))
      (t/is (= ["revision" "fragment"] (mapv first @uploads)))
      (t/is (= before (refs)))
      (t/is (= 0 (:revn (get-file params))))
      (t/is (empty? (th/db-query :file-change where)))
      (t/is (empty? @messages))
      (doseq [[_ id] @uploads]
        (let [row (th/db-get :storage-object {:id id})]
          (t/is (= "valid" (:status row)))
          (t/is (some? (:touched-at row)))
          (t/is (empty? (th/db-query :file-data {:storage-object-id id}))))))))

(t/deftest four-page-encoders-keep-independent-streams
  (let [start (CyclicBarrier. 4)
        run   (fn [i]
                (future
                  (let [id   (uuid/custom i)
                        name (.repeat (str i) 64000)
                        data {:id id :objects (omap/wrap {id {:id id :name name}})}]
                    (.await start 10 TimeUnit/SECONDS)
                    (let [page (blob/decode (blob/encode data {:version 4 :stream true}))]
                      (and (= id (:id page)) (= name (get-in page [:objects id :name])))))))
        jobs  (mapv run (range 4))]
    (t/is (= [true true true true] (mapv deref jobs)))))
