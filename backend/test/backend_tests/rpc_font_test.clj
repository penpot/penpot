;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-font-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [app.http :as http]
   [app.jobs :as jobs]
   [app.media :as media]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.fonts :as fonts]
   [app.rpc.commands.media :as media-cmd]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.fs :as fs]
   [datoteka.io :as io]
   [mockery.core :refer [with-mocks]])
  (:import
   java.io.RandomAccessFile))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

;; -----------------------------------------------------------------------
;; Helpers for chunked-upload font tests
;; -----------------------------------------------------------------------

(defn- split-bytes-into-chunks
  "Splits `data` (byte array) into chunks of at most `chunk-size` bytes.
  Returns a vector of byte arrays."
  [^bytes data chunk-size]
  (let [length (alength data)]
    (loop [offset 0 chunks []]
      (if (>= offset length)
        chunks
        (let [remaining (- length offset)
              size      (min chunk-size remaining)
              buf       (byte-array size)]
          (System/arraycopy data offset buf 0 size)
          (recur (+ offset size) (conj chunks buf)))))))

(defn- make-chunk-mfile
  "Writes `data` (byte array) to a tempfile and returns a map
  compatible with the upload-chunk :content parameter."
  [^bytes data mtype]
  (let [tmp (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "test-font-chunk-")]
    (io/write* tmp data)
    {:filename "chunk"
     :path     tmp
     :mtype    mtype
     :size     (alength data)}))

(defn- create-upload-session!
  "Creates an upload session for `prof` with `total-chunks`. Returns the session-id UUID."
  [prof total-chunks]
  (let [out (th/command! {::th/type        :create-upload-session
                          ::rpc/profile-id (:id prof)
                          :total-chunks    total-chunks})]
    (let [session-id (:session-id (:result out))]
      (t/is (nil? (:error out))
            (str "create-upload-session failed: "
                 (some-> (:error out) ex-data)))
      (t/is (uuid? session-id)
            (str "create-upload-session returned an invalid session-id: " session-id))
      session-id)))

(defn- upload-font-chunked!
  "Splits `font-bytes` into chunks of `chunk-size` bytes, creates an upload
  session, uploads all chunks, and returns the session-id UUID."
  [prof ^bytes font-bytes mtype chunk-size]
  (let [chunks     (split-bytes-into-chunks font-bytes chunk-size)
        session-id (create-upload-session! prof (count chunks))]
    (when (uuid? session-id)
      (doseq [[idx chunk-data] (map-indexed vector chunks)]
        (let [mfile (make-chunk-mfile chunk-data mtype)
              out   (th/multipart-command! {::th/type        :upload-chunk
                                            ::rpc/profile-id (:id prof)
                                            :session-id      session-id
                                            :index           idx
                                            :content         mfile})]
          (t/is (nil? (:error out))))))
    session-id))

(defn- font-request
  [profile uploads]
  {::th/type :create-font-variant
   ::rpc/profile-id (:id profile)
   :team-id (:default-team-id profile)
   :font-id (uuid/next)
   :font-family "test font"
   :font-weight 400
   :font-style "normal"
   :uploads uploads})

(defn- stage-fonts
  [profile]
  (let [ttf (io/read* (io/resource "backend_tests/test_files/font-1.ttf"))
        otf (io/read* (io/resource "backend_tests/test_files/font-1.otf"))]
    {"font/ttf" (upload-font-chunked! profile ttf "font/ttf" (alength ^bytes ttf))
     "font/otf" (upload-font-chunked! profile otf "font/otf" (alength ^bytes otf))}))

(defn- await-font-step
  [pending]
  (let [value (deref pending 15000 ::timeout)]
    (when (= ::timeout value)
      (throw (ex-info "Timed out waiting for concurrent upload" {})))
    value))

(t/deftest concurrent-font-uploads-lock-sessions-in-a-stable-order
  (let [profile        (th/create-profile* 1 {:is-active true})
        uploads        (stage-fonts profile)
        request        (font-request profile uploads)
        expected       (first (sort (vals uploads)))
        first-locked   (promise)
        second-started (promise)
        release        (promise)
        first-thread   (promise)
        validate       media-cmd/validate-upload-session
        get-bytes      sto/get-object-bytes
        readers        (atom [])]
    (with-redefs [media-cmd/validate-upload-session
                  (fn [cfg owner id]
                    (if (identical? (Thread/currentThread) (await-font-step first-thread))
                      (let [chunks (validate cfg owner id)]
                        (when (deliver first-locked id)
                          (await-font-step release))
                        chunks)
                      (do
                        (deliver second-started id)
                        (validate cfg owner id))))
                  sto/get-object-bytes
                  (fn [storage object]
                    (swap! readers conj (Thread/currentThread))
                    (get-bytes storage object nil))]
      (let [first-run (future
                        (deliver first-thread (Thread/currentThread))
                        (th/command! request))]
        (try
          (t/is (= expected (await-font-step first-locked)))
          (let [second-run (future (th/command! (assoc request :uploads (into (array-map) (reverse uploads)))))]
            (try
              (t/is (= expected (await-font-step second-started)))
              (finally
                (deliver release true)
                (t/is (th/ex-of-type? (:error (await-font-step second-run)) :not-found)))))
          (finally
            (deliver release true)
            (t/is (th/success? (await-font-step first-run)))))))
    (t/is (= [@first-thread @first-thread] @readers))
    (let [variants (th/db-query :team-font-variant {:font-id (:font-id request)})
          storage  (sto/resolve th/*system*)
          stored   #(sto/get-object-bytes storage (sto/get-object storage %))]
      (t/is (= 1 (count variants)))
      (t/is (java.util.Arrays/equals ^bytes (io/read* (io/resource "backend_tests/test_files/font-1.ttf"))
                                     ^bytes (stored (:ttf-file-id (first variants)))))
      (t/is (java.util.Arrays/equals ^bytes (io/read* (io/resource "backend_tests/test_files/font-1.otf"))
                                     ^bytes (stored (:otf-file-id (first variants))))))))

(t/deftest all-font-sessions-commit-before-the-first-download
  (let [profile (th/create-profile* 1)
        uploads (stage-fonts profile)]
    (th/check-upload-admission (font-request profile uploads) (vals uploads) (constantly nil))))

(defn- check-rejected-font-batch
  [request code]
  (let [reads (atom 0)
        out   (with-redefs [sto/get-object-bytes (fn [& _] (swap! reads inc))]
                (th/command! request))]
    (t/is (= code (th/ex-code (:error out))))
    (t/is (zero? @reads))
    (doseq [id (vals (:uploads request))]
      (t/is (some? (th/db-get :upload-session {:id id}))))
    (t/is (empty? (th/db-query :team-font-variant {:font-id (:font-id request)})))))

(t/deftest duplicate-session-for-two-font-formats-is-not-consumed
  (let [profile (th/create-profile* 1)
        id      (th/stage-chunked-upload (:id profile) (.getBytes "font"))]
    (check-rejected-font-batch (font-request profile {"font/ttf" id "font/otf" id}) :duplicate-upload-session)))

(t/deftest incomplete-font-batch-does-not-consume-the-complete-session
  (let [profile (th/create-profile* 1)
        uploads (stage-fonts profile)]
    (th/db-update! :upload-session {:total-chunks 2} {:id (last (sort (vals uploads)))})
    (check-rejected-font-batch (font-request profile uploads) :missing-chunks)))

(t/deftest another-tenants-import-reserves-one-format-and-rejects-the-whole-batch
  (let [profile (th/create-profile* 1)
        uploads (stage-fonts profile)
        id      (last (sort (vals uploads)))
        job     (th/create-job* :import-binfile {:profile-id (:id profile)})]
    (th/db-update! :job {:tenant "other" :params (db/json {:upload-id id})} {:id job})
    (check-rejected-font-batch (font-request profile uploads) :object-not-found)))

(t/deftest font-variant-quota-denial-keeps-sessions-available
  (let [profile (th/create-profile* 1)
        uploads (stage-fonts profile)]
    (binding [cf/config (assoc cf/config :quotes-font-variants-per-team 0)]
      (check-rejected-font-batch (font-request profile uploads) :max-quote-reached))))

(defn- check-failed-font-upload
  [target fail expected-files]
  (let [profile  (th/create-profile* 1)
        uploads  (stage-fonts profile)
        request  (font-request profile uploads)
        paths    (atom [])
        reached  (atom false)
        tempfile tmp/tempfile
        out      (with-redefs-fn
                   {target (fn [& args]
                             (reset! reached true)
                             (apply fail args))
                    #'tmp/tempfile (fn [& {:keys [prefix] :as options}]
                                     (let [path (tempfile options)]
                                       (when (= "penpot.chunked-upload." prefix)
                                         (swap! paths conj path))
                                       path))}
                   #(th/command! request))]
    (t/is (some? (:error out)))
    (t/is @reached)
    (t/is (= expected-files (count @paths)))
    (t/is (not-any? fs/exists? @paths))
    (doseq [id (vals uploads)]
      (t/is (some? (:deleted-at (th/db-get :upload-session {:id id} {::db/remove-deleted false})))))
    (t/is (empty? (th/db-query :team-font-variant {:font-id (:font-id request)})))))

(t/deftest first-read-failure-consumes-both-font-sessions
  (check-failed-font-upload #'sto/get-object-bytes (fn [& _] (throw (java.io.IOException. "read failed"))) 1))

(t/deftest second-format-failure-removes-both-local-copies
  (let [get-bytes sto/get-object-bytes
        reads     (atom 0)]
    (check-failed-font-upload #'sto/get-object-bytes
                              (fn [storage object]
                                (when (= 2 (swap! reads inc))
                                  (throw (java.io.IOException. "read failed")))
                                (get-bytes storage object nil)) 2)))

(t/deftest conversion-failure-does-not-return-font-sessions
  (check-failed-font-upload #'media/run (fn [& _] (throw (ex-info "conversion failed" {}))) 2))

(t/deftest storage-failure-does-not-return-font-sessions
  (check-failed-font-upload #'sto/put-object! (fn [& _] (throw (java.io.IOException. "write failed"))) 2))

(t/deftest attachment-failure-removes-completed-font-copies
  (check-failed-font-upload #'lifecycle/lock-live-team (fn [& _] (throw (java.sql.SQLException. "lock failed"))) 2))

(defn- assert-font-variant-result
  "Checks that a successful create-font-variant result has valid UUIDs and
  the expected scalar fields matching `params`."
  [params result]
  (t/is (uuid? (:id result)))
  (t/is (uuid? (:ttf-file-id result)))
  (t/is (uuid? (:otf-file-id result)))
  (t/is (uuid? (:woff1-file-id result)))
  (t/are [k] (= (get params k) (get result k))
    :team-id
    :font-id
    :font-family
    :font-weight
    :font-style))

(defn- expire-font-variants
  [team-id font-id]
  (let [variants (th/db-query :team-font-variant {:team-id team-id :font-id font-id}
                              {::db/remove-deleted false})
        deleted  (filterv :deleted-at variants)]
    (doseq [{:keys [id]} deleted]
      (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id id}))
    (set (map :id deleted))))

(defn- run-font-purge-jobs
  [team-id ids]
  (let [job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font)
        queued  (th/db-query :job {:name "purge-team-font" :status "new"})
        params  (mapv #(jobs/decode-params job-def (:params %)) queued)]
    (t/is (= ids (set (map :font-variant-id params))))
    (t/is (= (count ids) (count queued)))
    (doseq [[job {:keys [font-variant-id] :as params}] (map vector queued params)]
      (t/is (= {:team-id team-id :font-variant-id font-variant-id
                :deletion-source {:type :font-variant :id font-variant-id}}
               params))
      ;; Discovery ran with a future application clock; claims use database time.
      (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id job)])
      (t/is (= {:deleted true} (:result (th/execute-job th/*system* job))))
      (t/is (nil? (th/db-get :team-font-variant {:id font-variant-id}
                             {::db/remove-deleted false}))))))

(t/deftest font-deletion-1
  (let [prof    (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id prof)
        proj-id (:default-project-id prof)
        font-id (uuid/custom 10 1)

        data1   (-> (io/resource "backend_tests/test_files/font-1.woff")
                    (io/read*))

        data2   (-> (io/resource "backend_tests/test_files/font-2.woff")
                    (io/read*))]

    ;; Create font variant
    (let [session-id (upload-font-chunked! prof data1 "font/woff" (* 4 1024 1024))
          params  {::th/type :create-font-variant
                   ::rpc/profile-id (:id prof)
                   :team-id team-id
                   :font-id font-id
                   :font-family "somefont"
                   :font-weight 400
                   :font-style "normal"
                   :uploads {"font/woff" session-id}}
          out     (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out))))

    (let [session-id (upload-font-chunked! prof data2 "font/woff" (* 4 1024 1024))
          params  {::th/type :create-font-variant
                   ::rpc/profile-id (:id prof)
                   :team-id team-id
                   :font-id font-id
                   :font-family "somefont"
                   :font-weight 500
                   :font-style "normal"
                   :uploads {"font/woff" session-id}}
          out     (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out))))

    (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                (th/run-task! :storage-gc-touched {}))]
      (t/is (= 8 (:freeze res))))

    (let [params {::th/type :delete-font
                  ::rpc/profile-id (:id prof)
                  :team-id team-id
                  :id font-id}
          out    (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                (th/run-task! :storage-gc-touched {}))]
      (t/is (= 0 (:freeze res)))
      (t/is (= 0 (:delete res))))

    (let [ids (expire-font-variants team-id font-id)]
      (t/is (= 2 (count ids)))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8}))]
        (t/is (= {:processed 2} (th/run-task! :upload-sessions-gc)))
        (t/is (= {:admitted 2} (th/run-task! :purge-team-font-scheduler)))
        (run-font-purge-jobs team-id ids)))

    (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8 :hours 3}))]
      (let [res (th/run-task! :storage-gc-touched {})]
        (t/is (= 0 (:freeze res)))
        ;; deleted = 8: the 6 font objects plus the 2 chunk objects touched
        ;; by upload-sessions-gc when purging the consumed sessions
        (t/is (= 8 (:delete res)))))))

(t/deftest font-deletion-2
  (let [prof    (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id prof)
        proj-id (:default-project-id prof)
        font-id (uuid/custom 10 1)

        data1   (-> (io/resource "backend_tests/test_files/font-1.woff")
                    (io/read*))

        data2   (-> (io/resource "backend_tests/test_files/font-2.woff")
                    (io/read*))]

    ;; Create font variant
    (let [session-id (upload-font-chunked! prof data1 "font/woff" (* 4 1024 1024))
          params  {::th/type :create-font-variant
                   ::rpc/profile-id (:id prof)
                   :team-id team-id
                   :font-id font-id
                   :font-family "somefont"
                   :font-weight 400
                   :font-style "normal"
                   :uploads {"font/woff" session-id}}
          out     (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out))))

    (let [session-id (upload-font-chunked! prof data2 "font/woff" (* 4 1024 1024))
          params  {::th/type :create-font-variant
                   ::rpc/profile-id (:id prof)
                   :team-id team-id
                   :font-id (uuid/custom 10 2)
                   :font-family "somefont"
                   :font-weight 400
                   :font-style "normal"
                   :uploads {"font/woff" session-id}}
          out     (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out))))

    (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                (th/run-task! :storage-gc-touched {}))]
      (t/is (= 8 (:freeze res))))

    (let [params {::th/type :delete-font
                  ::rpc/profile-id (:id prof)
                  :team-id team-id
                  :id font-id}
          out    (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                (th/run-task! :storage-gc-touched {}))]
      (t/is (= 0 (:freeze res)))
      (t/is (= 0 (:delete res))))

    (let [ids (expire-font-variants team-id font-id)]
      (t/is (= 1 (count ids)))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8}))]
        (t/is (= {:processed 2} (th/run-task! :upload-sessions-gc)))
        (t/is (= {:admitted 1} (th/run-task! :purge-team-font-scheduler)))
        (run-font-purge-jobs team-id ids))
      (t/is (= 1 (count (th/db-query :team-font-variant
                                     {:team-id team-id :font-id (uuid/custom 10 2)})))))

    (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8 :hours 3}))]
      (let [res (th/run-task! :storage-gc-touched {})]
        (t/is (= 0 (:freeze res)))
        ;; deleted = 5: the 3 font objects plus the 2 chunk objects touched
        ;; by upload-sessions-gc when purging the consumed sessions
        (t/is (= 5 (:delete res)))))))

(t/deftest font-deletion-3
  (let [prof    (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id prof)
        proj-id (:default-project-id prof)
        font-id (uuid/custom 10 1)
        data1   (-> (io/resource "backend_tests/test_files/font-1.woff") (io/read*))
        data2   (-> (io/resource "backend_tests/test_files/font-2.woff") (io/read*))
        sid1    (upload-font-chunked! prof data1 "font/woff" (* 4 1024 1024))
        sid2    (upload-font-chunked! prof data2 "font/woff" (* 4 1024 1024))
        params1 {::th/type :create-font-variant ::rpc/profile-id (:id prof)
                 :team-id team-id :font-id font-id :font-family "somefont"
                 :font-weight 400 :font-style "normal" :uploads {"font/woff" sid1}}
        params2 {::th/type :create-font-variant ::rpc/profile-id (:id prof)
                 :team-id team-id :font-id font-id :font-family "somefont"
                 :font-weight 500 :font-style "normal" :uploads {"font/woff" sid2}}
        out1    (th/command! params1)
        out2    (th/command! params2)]
    (t/is (nil? (:error out1)))
    (t/is (nil? (:error out2)))

    ;; freeze with hours 3 clock
    (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                (th/run-task! :storage-gc-touched {}))]
      (t/is (= 8 (:freeze res))))

    (let [params {::th/type :delete-font-variant ::rpc/profile-id (:id prof)
                  :team-id team-id :id (-> out1 :result :id)}
          out    (th/command! params)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; no-op with hours 3 clock (nothing touched yet)
    (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                (th/run-task! :storage-gc-touched {}))]
      (t/is (= 0 (:freeze res)))
      (t/is (= 0 (:delete res))))

    ;; Purge references at day 8, then run storage-gc-touched three hours later.
    (let [ids (expire-font-variants team-id font-id)]
      (t/is (= #{(-> out1 :result :id)} ids))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8}))]
        (t/is (= {:processed 2} (th/run-task! :upload-sessions-gc)))
        (t/is (= {:admitted 1} (th/run-task! :purge-team-font-scheduler)))
        (run-font-purge-jobs team-id ids))
      (t/is (some? (th/db-get :team-font-variant {:id (-> out2 :result :id)}))))

    (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8 :hours 3}))]
      (let [res (th/run-task! :storage-gc-touched {})]
        (t/is (= 0 (:freeze res)))
        ;; deleted = 5: the 3 font objects plus the 2 chunk objects touched
        ;; by upload-sessions-gc when purging the consumed sessions
        (t/is (= 5 (:delete res)))))))

(t/deftest input-sanitization-1
  (with-mocks [mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof    (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id prof)
          proj-id (:default-project-id prof)
          font-id (uuid/custom 10 1)

          ttfdata (-> (io/resource "backend_tests/test_files/font-1.ttf")
                      (io/read*))

          session-id (upload-font-chunked! prof ttfdata "font/ttf" (* 4 1024 1024))
          params  {::th/type :create-font-variant
                   ::rpc/profile-id (:id prof)
                   :team-id team-id
                   :font-id font-id
                   :font-family "somefont"
                   :font-weight 400
                   :font-style "normal"
                   :uploads {"font/ttf" session-id}}
          out     (th/command! params)]

      ;; (th/print-result! out)
      (t/is (nil? (:error out))))))

;; -----------------------------------------------------------------------
;; Chunked upload (:uploads map)
;; -----------------------------------------------------------------------

(t/deftest create-font-variant-rejects-a-team-deleted-during-upload
  (let [profile    (th/create-profile* 1 {:is-active true})
        team-id    (:default-team-id profile)
        font-bytes (io/read* (io/resource "backend_tests/test_files/font-1.ttf"))
        session-id (upload-font-chunked! profile font-bytes "font/ttf" (* 4 1024 1024))
        request    {::th/type :create-font-variant
                    ::rpc/profile-id (:id profile)
                    :team-id team-id
                    :font-id (uuid/next)
                    :font-family "late font"
                    :font-weight 400
                    :font-style "normal"
                    :uploads {"font/ttf" session-id}}
        put-object sto/put-object!
        assets     (atom [])
        out        (with-redefs [sto/put-object! (fn [& args]
                                                   (let [object (apply put-object args)]
                                                     (when (= 1 (count (swap! assets conj (:id object))))
                                                       (db/tx-run! th/*system*
                                                                   (fn [cfg]
                                                                     (db/exec-one! cfg ["SET LOCAL lock_timeout = '3s'"])
                                                                     (db/update! cfg :team {:deleted-at (ct/now)} {:id team-id}))))
                                                     object))]
                     (th/command! request))]
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (empty? (th/db-query :team-font-variant {:team-id team-id})))
    (t/is (some? (:deleted-at (th/db-get :upload-session {:id session-id} {::db/remove-deleted false}))))
    (t/is (seq @assets))
    (t/is (every? #(some? (:touched-at (th/db-get :storage-object {:id %}))) @assets))))

(t/deftest create-font-variant-chunked-upload-ttf
  "Upload a TTF via the new :uploads path (chunked-upload API)."
  (with-mocks [mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof       (th/create-profile* 1 {:is-active true})
          team-id    (:default-team-id prof)
          font-id    (uuid/custom 10 30)
          font-bytes (-> (io/resource "backend_tests/test_files/font-1.ttf") (io/read*))
          session-id (upload-font-chunked! prof font-bytes "font/ttf" (* 4 1024 1024))
          params     {::th/type    :create-font-variant
                      ::rpc/profile-id (:id prof)
                      :team-id     team-id
                      :font-id     font-id
                      :font-family "new-chunked"
                      :font-weight 400
                      :font-style  "normal"
                      :uploads     {"font/ttf" session-id}}
          out        (th/command! params)]
      ;; quotes/check! is called at least once (for the font-variant quota) plus
      ;; once during session creation — assert it fired at least once.
      (t/is (>= (:call-count @mock) 1))
      (t/is (nil? (:error out)))
      (assert-font-variant-result params (:result out)))))

(t/deftest create-font-variant-chunked-upload-otf
  "Upload an OTF via the new :uploads path."
  (with-mocks [mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof       (th/create-profile* 1 {:is-active true})
          team-id    (:default-team-id prof)
          font-id    (uuid/custom 10 31)
          font-bytes (-> (io/resource "backend_tests/test_files/font-1.otf") (io/read*))
          session-id (upload-font-chunked! prof font-bytes "font/otf" (* 4 1024 1024))
          params     {::th/type    :create-font-variant
                      ::rpc/profile-id (:id prof)
                      :team-id     team-id
                      :font-id     font-id
                      :font-family "new-chunked-otf"
                      :font-weight 400
                      :font-style  "normal"
                      :uploads     {"font/otf" session-id}}
          out        (th/command! params)]
      (t/is (>= (:call-count @mock) 1))
      (t/is (nil? (:error out)))
      (assert-font-variant-result params (:result out)))))

(t/deftest create-font-variant-chunked-upload-woff
  "Upload a WOFF via the new :uploads path."
  (with-mocks [mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof       (th/create-profile* 1 {:is-active true})
          team-id    (:default-team-id prof)
          font-id    (uuid/custom 10 32)
          font-bytes (-> (io/resource "backend_tests/test_files/font-1.woff") (io/read*))
          session-id (upload-font-chunked! prof font-bytes "font/woff" (* 4 1024 1024))
          params     {::th/type    :create-font-variant
                      ::rpc/profile-id (:id prof)
                      :team-id     team-id
                      :font-id     font-id
                      :font-family "new-chunked-woff"
                      :font-weight 400
                      :font-style  "normal"
                      :uploads     {"font/woff" session-id}}
          out        (th/command! params)]
      (t/is (>= (:call-count @mock) 1))
      (t/is (nil? (:error out)))
      (assert-font-variant-result params (:result out)))))

(t/deftest create-font-variant-chunked-upload-multi-chunk
  "Upload a WOFF split into many small chunks to exercise multi-chunk assembly."
  (with-mocks [mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof       (th/create-profile* 1 {:is-active true})
          team-id    (:default-team-id prof)
          font-id    (uuid/custom 10 33)
          font-bytes (-> (io/resource "backend_tests/test_files/font-1.woff") (io/read*))
          ;; Use a chunk-size smaller than 4 MiB to force multiple chunks while
          ;; staying within the 20-chunk-per-session quota limit (29836 / 2000 = ~15 chunks).
          session-id (upload-font-chunked! prof font-bytes "font/woff" 2000)
          params     {::th/type    :create-font-variant
                      ::rpc/profile-id (:id prof)
                      :team-id     team-id
                      :font-id     font-id
                      :font-family "multi-chunk-woff"
                      :font-weight 400
                      :font-style  "normal"
                      :uploads     {"font/woff" session-id}}
          out        (th/command! params)]
      (t/is (>= (:call-count @mock) 1))
      (t/is (nil? (:error out)))
      (assert-font-variant-result params (:result out)))))

(t/deftest create-font-variant-persists-variant-name
  "The optional :variant-name is stored and returned by get-font-variants."
  (with-mocks [_mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof       (th/create-profile* 1 {:is-active true})
          team-id    (:default-team-id prof)
          font-id    (uuid/custom 10 34)
          font-bytes (-> (io/resource "backend_tests/test_files/font-1.ttf") (io/read*))
          session-id (upload-font-chunked! prof font-bytes "font/ttf" (* 4 1024 1024))
          out        (th/command! {::th/type        :create-font-variant
                                   ::rpc/profile-id (:id prof)
                                   :team-id         team-id
                                   :font-id         font-id
                                   :font-family     "variant-name-font"
                                   :font-weight     600
                                   :font-style      "normal"
                                   :variant-name    "SemiBold"
                                   :uploads         {"font/ttf" session-id}})]
      (t/is (th/success? out))
      (t/is (= "SemiBold" (-> out :result :variant-name)))

      (let [variants (-> (th/command! {::th/type        :get-font-variants
                                       ::rpc/profile-id (:id prof)
                                       :team-id         team-id})
                         :result)
            variant  (first (filter #(= font-id (:font-id %)) variants))]
        (t/is (= "SemiBold" (:variant-name variant)))))

    ;; An explicit nil must be accepted (the param is optional).
    (let [prof       (th/create-profile* 2 {:is-active true})
          team-id    (:default-team-id prof)
          font-id    (uuid/custom 10 35)
          font-bytes (-> (io/resource "backend_tests/test_files/font-1.ttf") (io/read*))
          session-id (upload-font-chunked! prof font-bytes "font/ttf" (* 4 1024 1024))
          out        (th/command! {::th/type        :create-font-variant
                                   ::rpc/profile-id (:id prof)
                                   :team-id         team-id
                                   :font-id         font-id
                                   :font-family     "variant-name-nil"
                                   :font-weight     400
                                   :font-style      "normal"
                                   :variant-name    nil
                                   :uploads         {"font/ttf" session-id}})]
      (t/is (th/success? out))
      (t/is (nil? (-> out :result :variant-name))))))

;; -----------------------------------------------------------------------
;; Error cases
;; -----------------------------------------------------------------------

(t/deftest create-font-variant-missing-uploads
  "Missing :uploads — schema validation must reject it."
  (let [prof    (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id prof)
        font-id (uuid/custom 10 40)
        params  {::th/type    :create-font-variant
                 ::rpc/profile-id (:id prof)
                 :team-id     team-id
                 :font-id     font-id
                 :font-family "bad"
                 :font-weight 400
                 :font-style  "normal"}
        out     (th/command! params)]
    (t/is (some? (:error out)))
    (t/is (= :validation (-> out :error ex-data :type)))))

(t/deftest create-font-variant-chunked-upload-missing-chunks
  "When only some chunks are uploaded the assembly step must fail."
  (with-mocks [_mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof       (th/create-profile* 1 {:is-active true})
          team-id    (:default-team-id prof)
          font-id    (uuid/custom 10 41)
          font-bytes (-> (io/resource "backend_tests/test_files/font-1.ttf") (io/read*))
          ;; 5000-byte chunks → 68640/5000 = 14 chunks; declare 15 but only upload 13
          chunks     (split-bytes-into-chunks font-bytes 5000)
          ;; Declare one extra chunk so assembly will fail (not all chunks present)
          session-id (create-upload-session! prof (inc (count chunks)))]

      ;; Upload all real chunks except the last one (omit it so the session is incomplete)
      (doseq [[idx chunk-data] (map-indexed vector (butlast chunks))]
        (let [mfile (make-chunk-mfile chunk-data "font/ttf")
              out   (th/multipart-command! {::th/type        :upload-chunk
                                            ::rpc/profile-id (:id prof)
                                            :session-id      session-id
                                            :index           idx
                                            :content         mfile})]
          (t/is (nil? (:error out)))))

      (let [out (th/command! {::th/type    :create-font-variant
                              ::rpc/profile-id (:id prof)
                              :team-id     team-id
                              :font-id     font-id
                              :font-family "missing-chunks"
                              :font-weight 400
                              :font-style  "normal"
                              :uploads     {"font/ttf" session-id}})]
        (t/is (some? (:error out)))))))

(t/deftest create-font-variant-chunked-upload-invalid-session
  "Passing a non-existent session-id must fail at assembly time."
  (with-mocks [_mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof    (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id prof)
          font-id (uuid/custom 10 42)
          out     (th/command! {::th/type    :create-font-variant
                                ::rpc/profile-id (:id prof)
                                :team-id     team-id
                                :font-id     font-id
                                :font-family "bad-session"
                                :font-weight 400
                                :font-style  "normal"
                                :uploads     {"font/ttf" (uuid/next)}})]
      (t/is (some? (:error out))))))

;; -----------------------------------------------------------------------
;; Font size validation tests
;; -----------------------------------------------------------------------

(t/deftest create-font-variant-size-exceeded-chunked-upload
  "New :uploads path exceeding font-max-file-size must be rejected after assembly."
  (with-mocks [_mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof       (th/create-profile* 1 {:is-active true})
          team-id    (:default-team-id prof)
          font-id    (uuid/custom 10 52)
          font-bytes (-> (io/resource "backend_tests/test_files/font-1.ttf") (io/read*))
          session-id (upload-font-chunked! prof font-bytes "font/ttf" (* 4 1024 1024))]
      (with-redefs [app.config/config (assoc app.config/config :font-max-file-size 1)]
        (let [out (th/command! {::th/type    :create-font-variant
                                ::rpc/profile-id (:id prof)
                                :team-id     team-id
                                :font-id     font-id
                                :font-family "size-exceeded-chunked"
                                :font-weight 400
                                :font-style  "normal"
                                :uploads     {"font/ttf" session-id}})]
          (t/is (some? (:error out)))
          (t/is (= :restriction (-> out :error ex-data :type)))
          (t/is (= :font-max-file-size-reached (-> out :error ex-data :code))))))))

;; -----------------------------------------------------------------------
;; Font media-type validation
;; -----------------------------------------------------------------------

(t/deftest create-font-variant-invalid-type-chunked-upload
  "New :uploads path with a disallowed mtype must be rejected after assembly."
  (with-mocks [_mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof       (th/create-profile* 1 {:is-active true})
          team-id    (:default-team-id prof)
          font-id    (uuid/custom 10 62)
          font-bytes (-> (io/resource "backend_tests/test_files/font-1.ttf") (io/read*))
          ;; Upload the bytes under a valid session but lie about the mtype
          ;; when calling create-font-variant.
          session-id (upload-font-chunked! prof font-bytes "font/ttf" (* 4 1024 1024))
          out        (th/command! {::th/type    :create-font-variant
                                   ::rpc/profile-id (:id prof)
                                   :team-id     team-id
                                   :font-id     font-id
                                   :font-family "invalid-type-chunked"
                                   :font-weight 400
                                   :font-style  "normal"
                                   :uploads     {"image/jpeg" session-id}})]
      (t/is (some? (:error out)))
      (t/is (= :validation (-> out :error ex-data :type)))
      (t/is (= :media-type-not-allowed (-> out :error ex-data :code))))))

(t/deftest create-font-variant-png-bytes-chunked-upload
  "PNG bytes uploaded in chunks but declared as font/ttf are rejected."
  (with-mocks [_mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof       (th/create-profile* 1 {:is-active true})
          team-id    (:default-team-id prof)
          font-id    (uuid/custom 10 63)
          png-bytes  (-> (io/resource "backend_tests/test_files/sample.png") (io/read*))
          session-id (upload-font-chunked! prof png-bytes "font/ttf" (* 4 1024 1024))
          out        (th/command! {::th/type    :create-font-variant
                                   ::rpc/profile-id (:id prof)
                                   :team-id     team-id
                                   :font-id     font-id
                                   :font-family "png-as-font"
                                   :font-weight 400
                                   :font-style  "normal"
                                   :uploads     {"font/ttf" session-id}})]
      (t/is (some? (:error out)))
      (t/is (= :validation (-> out :error ex-data :type)))
      (t/is (= :media-type-mismatch (-> out :error ex-data :code))))))

;; --- Font family name validation / XSS prevention

(t/deftest create-font-variant-with-invalid-family
  (with-mocks [mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof    (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id prof)
          font-id (uuid/custom 10 100)
          data    (-> (io/resource "backend_tests/test_files/font-1.ttf") (io/read*))]

      ;; name with < should fail
      (let [session-id (upload-font-chunked! prof data "font/ttf" (* 4 1024 1024))
            params {::th/type :create-font-variant
                    ::rpc/profile-id (:id prof)
                    :team-id team-id :font-id font-id
                    :font-family "evil<script>alert(1)</script>"
                    :font-weight 400 :font-style "normal"
                    :uploads {"font/ttf" session-id}}
            out    (th/command! params)]
        (t/is (not (th/success? out)))
        (t/is (th/ex-of-type? (:error out) :validation))
        (t/is (th/ex-of-code? (:error out) :params-validation)))

      ;; name with " should fail
      (let [session-id (upload-font-chunked! prof data "font/ttf" (* 4 1024 1024))
            params {::th/type :create-font-variant
                    ::rpc/profile-id (:id prof)
                    :team-id team-id :font-id font-id
                    :font-family "evil\"name"
                    :font-weight 400 :font-style "normal"
                    :uploads {"font/ttf" session-id}}
            out    (th/command! params)]
        (t/is (not (th/success? out)))
        (t/is (th/ex-of-type? (:error out) :validation)))

      ;; name with } should fail
      (let [session-id (upload-font-chunked! prof data "font/ttf" (* 4 1024 1024))
            params {::th/type :create-font-variant
                    ::rpc/profile-id (:id prof)
                    :team-id team-id :font-id font-id
                    :font-family "evil}name"
                    :font-weight 400 :font-style "normal"
                    :uploads {"font/ttf" session-id}}
            out    (th/command! params)]
        (t/is (not (th/success? out)))
        (t/is (th/ex-of-type? (:error out) :validation)))

      ;; valid name should succeed
      (let [session-id (upload-font-chunked! prof data "font/ttf" (* 4 1024 1024))
            params {::th/type :create-font-variant
                    ::rpc/profile-id (:id prof)
                    :team-id team-id :font-id (uuid/custom 10 101)
                    :font-family "Source Sans Pro"
                    :font-weight 400 :font-style "normal"
                    :uploads {"font/ttf" session-id}}
            out    (th/command! params)]
        (t/is (th/success? out)))

      ;; name with an apostrophe should succeed
      (let [session-id (upload-font-chunked! prof data "font/ttf" (* 4 1024 1024))
            params {::th/type :create-font-variant
                    ::rpc/profile-id (:id prof)
                    :team-id team-id :font-id (uuid/custom 10 103)
                    :font-family "Suisse Int'l"
                    :font-weight 400 :font-style "normal"
                    :uploads {"font/ttf" session-id}}
            out    (th/command! params)]
        (t/is (th/success? out))))))

(t/deftest update-font-with-invalid-family
  (with-mocks [mock {:target 'app.rpc.quotes/check! :return nil}]
    (let [prof    (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id prof)
          font-id (uuid/custom 10 102)
          data    (-> (io/resource "backend_tests/test_files/font-1.ttf") (io/read*))]

      ;; Create a valid font first
      (let [session-id (upload-font-chunked! prof data "font/ttf" (* 4 1024 1024))
            params {::th/type :create-font-variant
                    ::rpc/profile-id (:id prof)
                    :team-id team-id :font-id font-id
                    :font-family "ValidFont"
                    :font-weight 400 :font-style "normal"
                    :uploads {"font/ttf" session-id}}
            out    (th/command! params)]
        (t/is (th/success? out)))

      ;; rename with < should fail
      (let [params {::th/type :update-font
                    ::rpc/profile-id (:id prof)
                    :team-id team-id :id font-id
                    :name "evil<script>x</script>"}
            out    (th/command! params)]
        (t/is (not (th/success? out)))
        (t/is (th/ex-of-type? (:error out) :validation))
        (t/is (th/ex-of-code? (:error out) :params-validation)))

      ;; rename with " should fail
      (let [params {::th/type :update-font
                    ::rpc/profile-id (:id prof)
                    :team-id team-id :id font-id
                    :name "evil\"name"}
            out    (th/command! params)]
        (t/is (not (th/success? out)))
        (t/is (th/ex-of-type? (:error out) :validation)))

      ;; valid rename should succeed
      (let [params {::th/type :update-font
                    ::rpc/profile-id (:id prof)
                    :team-id team-id :id font-id
                    :name "Valid Font Name"}
            out    (th/command! params)]
        (t/is (th/success? out)))

      ;; rename with an apostrophe should succeed
      (let [params {::th/type :update-font
                    ::rpc/profile-id (:id prof)
                    :team-id team-id :id font-id
                    :name "Suisse Int'l"}
            out    (th/command! params)]
        (t/is (th/success? out))))))

(t/deftest create-font-variant-rejects-foreign-font-id
  ;; N2-07: A user with edit permissions on their own team must not be
  ;; able to create a font variant using a font-id that already belongs
  ;; to another team (BOLA / CWE-639).
  (let [prof1   (th/create-profile* 1 {:is-active true})
        prof2   (th/create-profile* 2 {:is-active true})
        team1   (:default-team-id prof1)
        team2   (:default-team-id prof2)
        font-id (uuid/custom 10 999)
        data    (-> (io/resource "backend_tests/test_files/font-1.ttf")
                    (io/read*))]

    ;; prof1 creates a font variant in team1 with font-id
    (let [session-id (upload-font-chunked! prof1 data "font/ttf" (* 4 1024 1024))
          params {::th/type :create-font-variant
                  ::rpc/profile-id (:id prof1)
                  :team-id     team1
                  :font-id     font-id
                  :font-family "SharedFont"
                  :font-weight 400
                  :font-style  "normal"
                  :uploads     {"font/ttf" session-id}}
          out    (th/command! params)]
      (t/is (nil? (:error out))))

    ;; prof2 tries to create a variant using the same font-id but
    ;; in team2, which must be rejected because font-id belongs to team1
    (let [session-id (upload-font-chunked! prof2 data "font/ttf" (* 4 1024 1024))
          params {::th/type :create-font-variant
                  ::rpc/profile-id (:id prof2)
                  :team-id     team2
                  :font-id     font-id
                  :font-family "SharedFont"
                  :font-weight 700
                  :font-style  "normal"
                  :uploads     {"font/ttf" session-id}}
          out    (th/command! params)]
      (t/is (some? (th/db-get :upload-session {:id session-id})))
      (t/is (some? (:error out)))
      (t/is (= :not-found (-> out :error ex-data :type)))
      (t/is (= :object-not-found (-> out :error ex-data :code))))))

(t/deftest get-font-variants-nonexistent-file
  (let [prof (th/create-profile* 1 {:is-active true})
        out  (th/command! {::th/type :get-font-variants
                           ::rpc/profile-id (:id prof)
                           :file-id (uuid/random)})
        err  (:error out)]
    (t/is (th/ex-info? err))
    (t/is (th/ex-of-type? err :not-found))))

(t/deftest get-font-variants-no-permission
  (let [owner (th/create-profile* 1 {:is-active true})
        other (th/create-profile* 2 {:is-active true})
        file  (th/create-file* 1 {:profile-id (:id owner)
                                  :project-id (:default-project-id owner)})
        out   (th/command! {::th/type :get-font-variants
                            ::rpc/profile-id (:id other)
                            :file-id (:id file)})
        err   (:error out)]
    (t/is (th/ex-info? err))
    (t/is (th/ex-of-type? err :not-found))))
