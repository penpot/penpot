;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.imports-test
  "Reading a penpot package and importing it as a job."
  (:require
   [app.common.json :as json]
   [app.common.logging :as log]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.imports :as imp]
   [app.main.data.jobs :as dj]
   [app.main.data.uploads :as uploads]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.util.http :as http]
   [app.util.i18n :refer [tr]]
   [app.util.websocket :as ws]
   [app.util.zip :as uz]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as hva]
   [frontend-tests.helpers.mock :as mock]
   [promesa.core :as p]))

(def ^:private project-id
  (uuid/next))

(def ^:private uri
  "blob:package")

(def ^:private zip-magic
  (js/Uint8Array. #js [0x50 0x4b 0x03 0x04]))

(def ^:private v1-magic
  (js/Uint8Array. #js [1 11 26 134]))

(defn- entry
  "An entry of the wizard, as the analysis leaves it."
  [& {:keys [id name type]
      :or   {type :binfile-v3}}]
  {:file-id (or id (uuid/next))
   :uri     uri
   :name    (or name "My file")
   :type    type})

(defn- job
  [job-id status & {:as extra}]
  (merge {:id job-id :status status :name "import-binfile"} extra))

(defn- event
  [job-id kind payload]
  {:type   :job-event
   :job-id job-id
   :kind   kind
   :payload payload})

(defn- message
  [payload]
  {:type :message :payload payload})

(def ^:private import-commands
  #{:cancel-job
    :create-import-binfile-job
    :create-upload-session
    :get-job
    :upload-chunk})

(defn- import-command?
  "True for RPC commands the import flow and its uploads can send. A
  background flow left by another test can reach the process-wide
  `rp/cmd!` mock with unrelated commands."
  [command]
  (contains? import-commands command))

(defn- capture-import-warnings
  "A `log/emit-log` stub collecting only the warning the import reference
  reader emits; background flows left by other tests can log through the
  same process-wide logger while a test runs."
  [warnings]
  (mock/stub (fn [props _ _ _ level _]
               (let [props @props]
                 (when (and (= :warn level)
                            (= "cannot read a reference of the package"
                               (:msg props)))
                   (swap! warnings conj props))))))

(defn- slurp-stub
  "The transport of a request that answers with `body`."
  [body]
  (mock/stub (fn [_] (rx/of {:body body}))))

(defn- upload-stub
  "The chunked upload of a package. It is variadic, so it is a plain fn."
  [session-id]
  (fn [_ & _] (rx/of {:session-id session-id})))

(defn- upload-with-progress-stub
  "The chunked upload of a package that reports two chunks before
  emitting the session, so the test sees the upload phase. It is
  variadic, so it is a plain fn."
  [session-id]
  (fn [_ & {:keys [on-progress]}]
    (when (fn? on-progress)
      (on-progress {:current 1 :total 2})
      (on-progress {:current 2 :total 2}))
    (rx/of {:session-id session-id})))

(defn- ws-stub
  [stream]
  (mock/stub (fn [_] stream)))

(defn- fake-server
  "The backend of the import: the creation answers with a fresh job the
  test drives, and the read answers the row of that job."
  [calls rows create-row]
  (mock/stub
   (fn [id params]
     (case id
       :create-import-binfile-job
       (let [job-id (uuid/next)]
         (swap! calls conj {:cmd id :params params :job-id job-id})
         (swap! rows assoc job-id (create-row job-id))
         (rx/of {:id job-id}))

       :get-job
       (do
         (swap! calls conj {:cmd id :params params})
         (rx/of (get @rows (:id params))))

       (rx/of nil)))))

(defn- manifest
  [& files]
  (json/encode {:type  "penpot/export-files"
                :version 1
                :files (mapv (fn [[id name]] {:id id :name name}) files)}))

(defn- ^:async analyze-entries
  [version files entries reads]
  (let [seen (atom [])]
    (await
     (mock/with-mocks*
       {http/send! (slurp-stub zip-magic)
        uz/get-entry (mock/stub (fn [_ _]
                                  (p/resolved #js {:content (json/encode {:type "penpot/export-files"
                                                                          :version version
                                                                          :files (mapv (fn [id] {:id id :name "File"}) files)})})))
        uz/get-entries (mock/stub (fn [_] (p/resolved (clj->js entries))))
        uz/read-as-text (mock/stub (fn [entry]
                                     (swap! reads conj (.-filename entry))
                                     (p/resolved (.-content entry))))
        uz/close (mock/stub (fn [_] nil))}
       (await (hva/observe (imp/analyze [{:uri uri :name "package.penpot"}])
                           {:on-next #(swap! seen conj %)}))))
    @seen))

(t/deftest ^:async analyze-rejects-v1-package-when-flag-is-off
  (let [seen  (atom [])
        calls (atom [])]
    (await
     (mock/with-mocks*
       {cf/flags      (disj cf/flags :binfile-v1)
        http/send!    (slurp-stub v1-magic)
        rp/cmd!       (mock/stub (fn [id _]
                                   (when (import-command? id)
                                     (swap! calls conj id))
                                   (rx/empty)))
        uploads/upload-blob-chunked (mock/stub (fn [& _] (rx/empty)))}
       (await (hva/observe (imp/analyze [{:uri uri :name "legacy.penpot" :size 10}])
                           {:on-next #(swap! seen conj %)}))))
    (t/is (= 1 (count @seen)))
    (t/is (= :error (:status (first @seen))))
    (t/is (= :unknown (:type (first @seen))))
    (t/is (= (tr "dashboard.import.analyze-error") (:error (first @seen))))
    (t/is (empty? @calls))))

(t/deftest ^:async analyze-accepts-v1-package-when-flag-is-on
  (let [seen (atom [])]
    (await
     (mock/with-mocks*
       {cf/flags   (conj cf/flags :binfile-v1)
        http/send! (slurp-stub v1-magic)}
       (await (hva/observe (imp/analyze [{:uri uri :name "legacy.penpot" :size 10}])
                           {:on-next #(swap! seen conj %)}))))
    (t/is (= 1 (count @seen)))
    (t/is (= :success (:status (first @seen))))
    (t/is (= :binfile-v1 (:type (first @seen))))
    (t/is (= 10 (:container-size (first @seen))))))

(t/deftest ^:async compact-chunks-count-distinct-referenced-objects
  (let [file-id (uuid/next)
        media-id (str (uuid/next))
        thumb-id (str (uuid/next))
        base (str "files/" file-id)
        entries [{:filename (str base ".json") :compressedSize 100}
                 {:filename (str base "/media.json") :compressedSize 2 :content "{\"chunks\":2}"}
                 {:filename (str base "/media/chunks/0.json") :compressedSize 3
                  :content (str "[\"one\",{\"mediaId\":\"" media-id "\"}]\n")}
                 {:filename (str base "/media/chunks/1.json") :compressedSize 4
                  :content (str "[\"two\",{\"mediaId\":\"" media-id "\",\"thumbnailId\":\"" thumb-id "\"}]\n")}
                 {:filename (str base "/thumbnails.json") :compressedSize 5 :content "{\"chunks\":1}"}
                 {:filename (str base "/thumbnails/chunks/0.json") :compressedSize 6
                  :content (str "[\"three\",{\"mediaId\":\"" thumb-id "\"}]\n")}
                 {:filename "objects.json" :compressedSize 999}
                 {:filename "objects/chunks/0.json" :compressedSize 999}
                 {:filename (str "objects/" media-id ".json") :compressedSize 10}
                 {:filename (str "objects/" media-id ".png") :compressedSize 1000}
                 {:filename (str "objects/" thumb-id ".png") :compressedSize 200}]
        seen (await (analyze-entries 2 [file-id] entries (atom [])))]
    (t/is (= [1330] (mapv :size seen)))))

(t/deftest ^:async compact-plain-map-and-individual-references-are-sized
  (let [file-id (uuid/next)
        media-id (str (uuid/next))
        thumb-id (str (uuid/next))
        base (str "files/" file-id)
        entries [{:filename (str base ".json") :compressedSize 100}
                 {:filename (str base "/media.json") :compressedSize 10
                  :content (str "{\"one\":{\"mediaId\":\"" media-id "\"}}")}
                 {:filename (str base "/thumbnails/one.json") :compressedSize 20
                  :content (str "{\"thumbnailId\":\"" thumb-id "\"}")}
                 {:filename (str "objects/" media-id ".png") :compressedSize 1000}
                 {:filename (str "objects/" thumb-id ".json") :compressedSize 5}
                 {:filename (str "objects/" thumb-id ".png") :compressedSize 50}]
        seen (await (analyze-entries 2 [file-id] entries (atom [])))]
    (t/is (= [1185] (mapv :size seen)))))

(t/deftest ^:async orphan-compact-chunks-do-not-attribute-objects
  (let [file-id (uuid/next)
        media-id (str (uuid/next))
        thumb-id (str (uuid/next))
        base (str "files/" file-id)
        media-path (str base "/media/chunks/0.json")
        thumb-path (str base "/thumbnails/chunks/0.json")
        reads (atom [])
        entries [{:filename (str base ".json") :compressedSize 100}
                 {:filename media-path :compressedSize 3
                  :content (str "[\"one\",{\"mediaId\":\"" media-id "\"}]\n")}
                 {:filename thumb-path :compressedSize 4
                  :content (str "[\"one\",{\"thumbnailId\":\"" thumb-id "\"}]\n")}
                 {:filename (str "objects/" media-id ".png") :compressedSize 1000}
                 {:filename (str "objects/" thumb-id ".png") :compressedSize 200}]
        seen (await (analyze-entries 2 [file-id] entries reads))]
    (t/is (= [107] (mapv :size seen)))
    (t/is (not-any? #{media-path thumb-path} @reads))))

(t/deftest ^:async unreadable-orphan-chunks-are-not-read
  (let [file-id (uuid/next)
        base (str "files/" file-id)
        media-path (str base "/media/chunks/0.json")
        thumb-path (str base "/thumbnails/chunks/0.json")
        reads (atom [])
        warnings (atom [])
        entries [{:filename (str base ".json") :compressedSize 100}
                 {:filename media-path :compressedSize 3 :content "[bad]\n"}
                 {:filename thumb-path :compressedSize 4 :content "[bad]\n"}]
        seen (await
              (mock/with-mocks*
                {log/emit-log (capture-import-warnings warnings)}
                (await (analyze-entries 2 [file-id] entries reads))))]
    (t/is (= [107] (mapv :size seen)))
    (t/is (not-any? #{media-path thumb-path} @reads))
    (t/is (empty? @warnings))))

(t/deftest ^:async compact-chunk-family-presence-is-scoped-and-order-independent
  (let [first-id (uuid/next)
        second-id (uuid/next)
        object-id (str (uuid/next))
        first-base (str "files/" first-id)
        second-base (str "files/" second-id)
        valid-path (str first-base "/media/chunks/0.json")
        other-family (str first-base "/thumbnails/chunks/0.json")
        other-file (str second-base "/media/chunks/0.json")
        reads (atom [])
        entries [{:filename (str first-base ".json") :compressedSize 100}
                 {:filename (str second-base ".json") :compressedSize 200}
                 {:filename valid-path :compressedSize 3
                  :content (str "[\"one\",{\"mediaId\":\"" object-id "\"}]\n")}
                 {:filename other-family :compressedSize 4 :content "[bad]\n"}
                 {:filename other-file :compressedSize 5 :content "[bad]\n"}
                 {:filename (str first-base "/media.json") :compressedSize 2 :content "{\"chunks\":1}"}
                 {:filename (str second-base "/thumbnails.json") :compressedSize 6 :content "{}"}
                 {:filename (str "objects/" object-id ".png") :compressedSize 1000}]
        seen (await (analyze-entries 2 [first-id second-id] entries reads))]
    (t/is (= [1109 211] (mapv :size seen)))
    (t/is (some #{valid-path} @reads))
    (t/is (not-any? #{other-family other-file} @reads))))

(t/deftest ^:async invalid-family-header-is-not-absent
  (let [file-id (uuid/next)
        base (str "files/" file-id)
        chunk-path (str base "/media/chunks/0.json")
        reads (atom [])
        entries [{:filename (str base ".json") :compressedSize 100}
                 {:filename chunk-path :compressedSize 3 :content "[bad]\n"}
                 {:filename (str base "/media.json") :compressedSize 2 :content "invalid"}]
        seen (await (analyze-entries 2 [file-id] entries reads))]
    (t/is (= [nil] (mapv :size seen)))
    (t/is (some #{chunk-path} @reads))))

(t/deftest ^:async compressed-family-header-is-present-only-for-its-file-and-family
  (let [first-id (uuid/next)
        second-id (uuid/next)
        first-base (str "files/" first-id)
        second-base (str "files/" second-id)
        header (str first-base "/media.json.zstd")
        chunk (str first-base "/media/chunks/0.json")
        other-family (str first-base "/thumbnails/chunks/0.json")
        other-file (str second-base "/media/chunks/0.json")
        reads (atom [])
        warnings (atom [])
        entries [{:filename (str first-base ".json") :compressedSize 100}
                 {:filename (str second-base ".json") :compressedSize 200}
                 {:filename chunk :compressedSize 3 :content "[\"one\",{}]\n"}
                 {:filename other-family :compressedSize 4 :content "[bad]\n"}
                 {:filename other-file :compressedSize 5 :content "[bad]\n"}
                 {:filename header :compressedSize 2}]
        seen (await
              (mock/with-mocks*
                {log/emit-log (capture-import-warnings warnings)}
                (await (analyze-entries 2 [first-id second-id] entries reads))))]
    (t/is (= [nil 205] (mapv :size seen)))
    (t/is (some #{chunk} @reads))
    (t/is (not-any? #{header other-family other-file} @reads))
    (t/is (empty? @warnings))))

(t/deftest ^:async compressed-chunk-requires-its-own-family-header
  (let [first-id (uuid/next)
        second-id (uuid/next)
        first-base (str "files/" first-id)
        second-base (str "files/" second-id)
        chunk (str first-base "/thumbnails/chunks/0.json.zstd")
        orphan (str second-base "/thumbnails/chunks/0.json.zstd")
        reads (atom [])
        warnings (atom [])
        entries [{:filename (str first-base ".json") :compressedSize 100}
                 {:filename (str second-base ".json") :compressedSize 200}
                 {:filename chunk :compressedSize 3}
                 {:filename orphan :compressedSize 4}
                 {:filename (str first-base "/thumbnails.json") :compressedSize 2 :content "{\"chunks\":1}"}]
        seen (await
              (mock/with-mocks*
                {log/emit-log (capture-import-warnings warnings)}
                (await (analyze-entries 2 [first-id second-id] entries reads))))]
    (t/is (= [nil 204] (mapv :size seen)))
    (t/is (not-any? #{chunk orphan} @reads))
    (t/is (empty? @warnings))))

(t/deftest ^:async unknown-codec-header-is-not-treated-as-absent
  (let [file-id (uuid/next)
        base (str "files/" file-id)
        chunk (str base "/media/chunks/0.json")
        header (str base "/media.json.unknown")
        reads (atom [])
        entries [{:filename (str base ".json") :compressedSize 100}
                 {:filename chunk :compressedSize 3 :content "[\"one\",{}]\n"}
                 {:filename header :compressedSize 2}]
        seen (await (analyze-entries 2 [file-id] entries reads))]
    (t/is (= [nil] (mapv :size seen)))
    (t/is (some #{chunk} @reads))
    (t/is (not (some #{header} @reads)))))

(t/deftest ^:async compressed-individual-reference-leaves-size-unknown
  (let [file-id (uuid/next)
        path (str "files/" file-id "/media/one.json.zstd")
        reads (atom [])
        entries [{:filename (str "files/" file-id ".json") :compressedSize 100}
                 {:filename path :compressedSize 3}]
        seen (await (analyze-entries 2 [file-id] entries reads))]
    (t/is (= [nil] (mapv :size seen)))
    (t/is (not (some #{path} @reads)))))

(t/deftest ^:async malformed-compact-line-only-hides-its-file-size
  (let [good (uuid/next)
        bad (uuid/next)
        entries [{:filename (str "files/" good ".json") :compressedSize 100}
                 {:filename (str "files/" bad ".json") :compressedSize 200}
                 {:filename (str "files/" bad "/media.json") :compressedSize 1 :content "{\"chunks\":1}"}
                 {:filename (str "files/" bad "/media/chunks/0.json") :compressedSize 2 :content "[bad]\n"}]
        seen (await (analyze-entries 2 [good bad] entries (atom [])))]
    (t/is (= [:success :success] (mapv :status seen)))
    (t/is (= [100 nil] (mapv :size seen)))))

(t/deftest ^:async binary-compact-references-are-not-read
  (let [file-id (uuid/next)
        path (str "files/" file-id "/media/chunks/0.json.zst")
        reads (atom [])
        entries [{:filename (str "files/" file-id ".json") :compressedSize 100}
                 {:filename path :compressedSize 10 :content "not JSON"}]
        seen (await (analyze-entries 3 [file-id] entries reads))]
    (t/is (= [nil] (mapv :size seen)))
    (t/is (not (some #{path} @reads)))))

(t/deftest definitive-creation-errors-are-scoped-to-proven-rejections
  (t/is (dj/definitive-creation-error? :import (ex-info "invalid" {:type :validation :code :params-validation})))
  (t/is (dj/definitive-creation-error? :export (ex-info "auth" {:type :authentication :code :authentication-required})))
  (t/is (dj/definitive-creation-error? :import (ex-info "quota" {:type :restriction :code :max-quote-reached
                                                                 :target "import-jobs-per-profile"})))
  (t/is (not (dj/definitive-creation-error? :export (ex-info "quota" {:type :restriction :code :max-quote-reached
                                                                      :target "import-jobs-per-profile"}))))
  (t/is (not (dj/definitive-creation-error? :import (ex-info "server" {:type :server-error :code :params-validation}))))
  (t/is (not (dj/definitive-creation-error? :import (ex-info "rate limit" {:type :rate-limit})))))

(t/deftest unknown-family-with-missing-quota-target-is-ambiguous
  (t/is (false? (dj/definitive-creation-error? :other
                  (ex-info "quota" {:type :restriction
                                    :code :max-quote-reached})))))

(t/deftest known-family-with-missing-quota-target-is-ambiguous
  (t/is (false? (dj/definitive-creation-error? :import
                  (ex-info "quota" {:type :restriction
                                    :code :max-quote-reached})))))

(t/deftest unknown-family-validation-is-ambiguous
  (t/is (false? (dj/definitive-creation-error? :other
                  (ex-info "invalid" {:type :validation
                                      :code :params-validation})))))

(t/deftest unknown-family-authentication-is-ambiguous
  (t/is (false? (dj/definitive-creation-error? :other
                  (ex-info "auth" {:type :authentication
                                   :code :authentication-required})))))

(t/deftest ^:async package-creation-reports-pending-and-ambiguous-failure
  (let [upload (rx/subject)
        create (rx/subject)
        phases (atom [])]
    (await
     (mock/with-mocks*
       {uploads/upload-blob-chunked (fn [_ & _] upload)
        rp/cmd! (mock/stub (fn [_ _] create))}
       (let [stream (imp/import-files {:project-id project-id
                                       :entries [(assoc (entry) :blob #js {})]
                                       :on-package #(swap! phases conj %)})
             sub (rx/subs! (constantly nil) stream)]
         (t/is (= [] @phases))
         (rx/push! upload {:session-id (uuid/next)})
         (await (hva/settle))
         (t/is (= [:pending] @phases))
         (.error ^js create (ex-info "lost response" {}))
         (await (hva/settle))
         (t/is (= [:pending :ambiguous] @phases))
         (rx/dispose! sub))))))

(t/deftest ^:async disposing-an-upload-aborts-the-active-fetch
  (let [signal (atom nil)
        calls (atom [])
        original-fetch (.-fetch js/globalThis)]
    (try
      (set! (.-fetch js/globalThis)
            (fn [_ options]
              (reset! signal (.-signal options))
              (js/Promise. (fn [_ _]))))
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _]
                     (when (import-command? command)
                       (swap! calls conj command))
                     (case command
                       :create-upload-session (rx/of {:session-id (uuid/next)})
                       :upload-chunk (http/send! {:method :post :uri "http://example.test/chunk"})
                       (rx/empty))))}
         (let [sub (rx/subs! (constantly nil)
                             (imp/import-files {:project-id project-id
                                                :entries [(assoc (entry) :blob (js/Blob. #js ["data"]))]}))]
           (await (hva/wait-for #(some? @signal) "upload fetch starts"))
           (rx/dispose! sub)
           (await (hva/settle))
           (t/is (.-aborted ^js @signal))
           (t/is (= [:create-upload-session :upload-chunk] @calls)))))
      (finally
        (set! (.-fetch js/globalThis) original-fetch)))))

(t/deftest ^:async failed-upload-never-starts-creation-accounting
  (let [upload (rx/subject)
        phases (atom [])
        commands (atom [])]
    (await
     (mock/with-mocks*
       {uploads/upload-blob-chunked (fn [_ & _] (rx/observe-on :async upload))
        rp/cmd! (mock/stub (fn [command _]
                             (when (import-command? command)
                               (swap! commands conj command))
                             (rx/empty)))}
       (let [done (hva/observe (imp/import-files {:project-id project-id
                                                  :entries [(assoc (entry) :blob #js {})]
                                                  :on-package #(swap! phases conj %)})
                               {:on-next (constantly nil)})]
         (rx/error! upload (ex-info "Upload failed" {}))
         (await done)
         (t/is (empty? @phases))
         (t/is (empty? @commands)))))))

(t/deftest ^:async a-stopped-import-does-not-create-a-job-after-upload
  (let [upload (rx/subject) commands (atom []) phases (atom [])]
    (await
     (mock/with-mocks*
       {uploads/upload-blob-chunked (fn [_ & _] (rx/observe-on :async upload))
        rp/cmd! (mock/stub (fn [command _]
                             (when (import-command? command)
                               (swap! commands conj command))
                             (rx/empty)))}
       (let [sub (rx/subs! (constantly nil)
                           (imp/import-files {:project-id project-id
                                              :entries [(assoc (entry) :blob #js {})]
                                              :can-start (constantly false)
                                              :on-package #(swap! phases conj %)}))]
         (rx/push! upload {:session-id (uuid/next)})
         (await (hva/settle))
         (t/is (empty? @commands))
         (t/is (empty? @phases))
         (rx/dispose! sub))))))

(t/deftest ^:async multiple-packages-remain-pending-until-each-creation-settles
  (let [upload-a (rx/subject)
        upload-b (rx/subject)
        create-a (rx/subject)
        create-b (rx/subject)
        watch (rx/subject)
        blob-a (js/Blob. #js ["a"])
        blob-b (js/Blob. #js ["b"])
        session-a (uuid/next)
        session-b (uuid/next)
        job-id (uuid/next)
        phases (atom [])
        jobs (atom [])]
    (await
     (mock/with-mocks*
       {uploads/upload-blob-chunked (fn [blob & _] (if (identical? blob blob-a) upload-a upload-b))
        rp/cmd! (mock/stub (fn [_ params]
                             (if (= session-a (:upload-id params)) create-a create-b)))
        dj/watch-job (mock/stub (fn [_ _] watch))}
       (let [stream (imp/import-files {:project-id project-id
                                       :entries [(assoc (entry) :blob blob-a :uri "a")
                                                 (assoc (entry) :blob blob-b :uri "b")]
                                       :on-job #(swap! jobs conj %)
                                       :on-package #(swap! phases conj %)})
             sub (rx/subs! (constantly nil) stream)]
         (t/is (= [] @phases))
         (rx/push! upload-a {:session-id session-a})
         (rx/push! upload-b {:session-id session-b})
         (await (hva/settle))
         (.error ^js create-a (ex-info "lost response" {}))
         (await (hva/settle))
         (t/is (= [:pending :pending :ambiguous] @phases))
         (rx/push! create-b {:id job-id})
         (await (hva/settle))
         (t/is (= [job-id] @jobs))
         (t/is (= [:pending :pending :ambiguous :settled] @phases))
         (rx/dispose! sub))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; READING A PACKAGE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest ^:async a-package-without-a-manifest-is-rejected
  (let [seen (atom [])]

    (await
     (mock/with-mocks*
       {http/send! (slurp-stub zip-magic)
        uz/get-entry (mock/stub (fn [_ _] (p/resolved nil)))
        uz/close (mock/stub (fn [_] nil))}

       (await (hva/observe (imp/analyze [{:uri uri :name "broken.penpot"}])
                           {:on-next #(swap! seen conj %)}))

       (t/testing "the entry carries the error of the reader"
         (t/is (= 1 (count @seen)))
         (t/is (= :error (:status (first @seen))))
         (t/is (string? (:error (first @seen)))))))))

(t/deftest ^:async a-version-3-package-answers-one-entry-per-file
  (let [first-id  (uuid/next)
        second-id (uuid/next)
        seen      (atom [])]

    (await
     (mock/with-mocks*
       {http/send! (slurp-stub zip-magic)
        uz/get-entry (mock/stub (fn [_ _] (p/resolved ::entry)))
        uz/get-entries (mock/stub (fn [_] (p/resolved #js [])))
        uz/read-as-text (mock/stub (fn [_] (p/resolved (manifest [first-id "First"]
                                                                 [second-id "Second"]))))
        uz/close (mock/stub (fn [_] nil))}

       (await (hva/observe (imp/analyze [{:uri uri :name "package.penpot"}])
                           {:on-next #(swap! seen conj %)}))

       (t/testing "every file of the manifest is an entry of the wizard"
         (t/is (= [first-id second-id] (mapv :file-id @seen)))
         (t/is (= ["First" "Second"] (mapv :name @seen)))
         (t/is (every? #(= :binfile-v3 (:type %)) @seen))
         (t/is (every? #(= :success (:status %)) @seen)))

       (t/testing "all of them share the upload of the file that was dropped"
         (t/is (every? #(= uri (:uri %)) @seen)))))))

(t/deftest ^:async a-version-3-package-sizes-every-file-with-what-it-occupies
  (let [first-id   (uuid/next)
        second-id  (uuid/next)
        unknown-id (uuid/next)
        object-id  (str (uuid/next))
        seen       (atom [])
        ;; the entries of a container: every file keeps its own under
        ;; `files/<id>`, the binaries of its media shared under `objects/`,
        ;; and the manifest belongs to the container itself
        entries
        #js [#js {:filename "manifest.json"
                  :compressedSize 100}
             #js {:filename (str "files/" first-id ".json")
                  :compressedSize 200}
             #js {:filename (str "files/" first-id "/pages/one.json")
                  :compressedSize 300}
             #js {:filename (str "files/" first-id "/media/one.json")
                  :compressedSize 10
                  :content (str "{\"mediaId\": \"" object-id "\"}")}
             #js {:filename (str "objects/" object-id ".json")
                  :compressedSize 20}
             #js {:filename (str "objects/" object-id ".png")
                  :compressedSize 1000}
             #js {:filename (str "files/" second-id ".json")
                  :compressedSize 400}]]

    (await
     (mock/with-mocks*
       {http/send! (slurp-stub zip-magic)
        ;; the manifest is read through the same reader as the rest of the
        ;; entries, so the fake carries its text and the mock answers what
        ;; every entry holds
        uz/get-entry (mock/stub (fn [_ _]
                                  (p/resolved #js {:content (manifest [first-id "First"]
                                                                      [second-id "Second"]
                                                                      [unknown-id "Unknown"])})))
        uz/get-entries (mock/stub (fn [_] (p/resolved entries)))
        uz/read-as-text (mock/stub (fn [entry] (p/resolved (.-content entry))))
        uz/close (mock/stub (fn [_] nil))}

       (await (hva/observe (imp/analyze [{:uri uri :name "package.penpot" :size 10000}])
                           {:on-next #(swap! seen conj %)}))))

    (t/testing "a file occupies its own entries and the objects it references"
      ;; 200 + 300 + 10 of its own, and 20 + 1000 of the object its media
      ;; points at; the 100 of the manifest belong to the container
      (t/is (= [1530 400 nil] (mapv :size @seen))))

    (t/testing "a file the container does not hold has no size"
      ;; the manifest lists it, but no entry of the zip belongs to it: the
      ;; row says nothing rather than borrowing what the package weighs
      (t/is (nil? (:size (first (filter #(= unknown-id (:file-id %)) @seen))))))

    (t/testing "what the container occupies is kept apart"
      (t/is (= [10000 10000 10000] (mapv :container-size @seen))))))

(t/deftest ^:async the-references-of-a-container-are-read-one-at-a-time
  (let [file-id   (uuid/next)
        media-id  (str (uuid/next))
        thumb-id  (str (uuid/next))
        seen      (atom [])
        in-flight (atom 0)
        peak      (atom 0)
        entries
        #js [#js {:filename "manifest.json"
                  :compressedSize 100}
             #js {:filename (str "files/" file-id ".json")
                  :compressedSize 200}
             #js {:filename (str "files/" file-id "/media/one.json")
                  :compressedSize 10
                  :content (str "{\"mediaId\": \"" media-id "\"}")}
             #js {:filename (str "files/" file-id "/thumbnails/t/p/f.json")
                  :compressedSize 10
                  :content (str "{\"thumbnailId\": \"" thumb-id "\"}")}
             #js {:filename (str "objects/" media-id ".json")
                  :compressedSize 20}
             #js {:filename (str "objects/" media-id ".png")
                  :compressedSize 1000}
             #js {:filename (str "objects/" thumb-id ".json")
                  :compressedSize 5}
             #js {:filename (str "objects/" thumb-id ".png")
                  :compressedSize 40}]]

    (await
     (mock/with-mocks*
       {http/send! (slurp-stub zip-magic)
        uz/get-entry (mock/stub (fn [_ _]
                                  (p/resolved #js {:content (json/encode {:type "penpot/export-files"
                                                                          :version 2
                                                                          :files [{:id file-id :name "One"}]})})))
        uz/get-entries (mock/stub (fn [_] (p/resolved entries)))
        ;; every read counts how many are open at the same time
        uz/read-as-text
        (mock/stub (fn [entry]
                     (swap! in-flight inc)
                     (swap! peak max @in-flight)
                     (->> (p/resolved (.-content entry))
                          (p/fmap (fn [content]
                                    (swap! in-flight dec)
                                    content)))))
        uz/close (mock/stub (fn [_] nil))}

       (await (hva/observe (imp/analyze [{:uri uri :name "package.penpot" :size 10000}])
                           {:on-next #(swap! seen conj %)}))))

    (t/testing "a container of many references never opens more than one read"
      ;; a container of a big file holds thousands of references, and every
      ;; read opens its own decompression stream: reading them all at once
      ;; is what breaks the analysis in the browser
      (t/is (= 1 @peak)))

    (t/testing "every reference is still counted"
      ;; 200 + 10 + 10 of its own, and 20 + 1000 and 5 + 40 of the two
      ;; objects its media and its thumbnail point at
      (t/is (= [1285] (mapv :size @seen))))))

(t/deftest ^:async a-reference-that-cannot-be-read-leaves-its-file-without-size
  (let [readable-id (uuid/next)
        broken-id   (uuid/next)
        object-id   (str (uuid/next))
        broken-path (str "files/" broken-id "/media/two.json")
        seen        (atom [])
        entries
        #js [#js {:filename "manifest.json"
                  :compressedSize 100}
             #js {:filename (str "files/" readable-id ".json")
                  :compressedSize 200}
             #js {:filename (str "files/" readable-id "/media/one.json")
                  :compressedSize 10
                  :content (str "{\"mediaId\": \"" object-id "\"}")}
             #js {:filename (str "objects/" object-id ".json")
                  :compressedSize 20}
             #js {:filename (str "objects/" object-id ".png")
                  :compressedSize 1000}
             #js {:filename (str "files/" broken-id ".json")
                  :compressedSize 400}
             #js {:filename broken-path
                  :compressedSize 10}]]

    (await
     (mock/with-mocks*
       {http/send! (slurp-stub zip-magic)
        uz/get-entry (mock/stub (fn [_ _]
                                  (p/resolved #js {:content (manifest [readable-id "Readable"]
                                                                      [broken-id "Broken"])})))
        uz/get-entries (mock/stub (fn [_] (p/resolved entries)))
        uz/read-as-text
        (mock/stub (fn [entry]
                     (if (= broken-path (.-filename entry))
                       (p/rejected (ex-info "cannot read the entry" {:path broken-path}))
                       (p/resolved (.-content entry)))))
        uz/close (mock/stub (fn [_] nil))}

       (await (hva/observe (imp/analyze [{:uri uri :name "package.penpot" :size 10000}])
                           {:on-next #(swap! seen conj %)}))))

    (t/testing "one unreadable reference does not fail the package"
      (t/is (= [readable-id broken-id] (mapv :file-id @seen)))
      (t/is (every? #(= :success (:status %)) @seen)))

    (t/testing "the file whose reference could not be read has no size"
      ;; a number that misses one of its objects is worse than no number
      (t/is (= [1230 nil] (mapv :size @seen))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; IMPORTING A PACKAGE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest ^:async a-package-is-imported-as-its-own-job
  (let [ws-stream  (rx/subject)
        calls      (atom [])
        rows       (atom {})
        seen       (atom [])
        uploaded   (atom [])
        fetched    (atom [])
        session-id (uuid/next)
        resolution {:done [{:id (str (uuid/next)) :name "Published"}]}
        blob       (js/Blob. #js ["package"])
        one        (assoc (entry :name "First") :blob blob)
        other      (assoc (entry :name "Second") :blob blob)]

    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn ws-stream})
        http/send! (mock/stub
                    (fn [request]
                      (swap! fetched conj request)
                      (rx/of {:body ::blob})))
        uploads/upload-blob-chunked (fn [body & _]
                                      (swap! uploaded conj body)
                                      (rx/of {:session-id session-id}))
        rp/cmd! (fake-server calls rows (fn [job-id] (job job-id "running")))
        ws/get-rcv-stream (ws-stub ws-stream)}

       (let [done   (hva/observe (imp/import-files {:project-id project-id
                                                    :entries    [one other]})
                                 {:on-next #(swap! seen conj %)})
             job-id (:job-id (first @calls))]

         (t/testing "the package is uploaded and imported as one job"
           (t/is (= [blob] @uploaded))
           (t/is (empty? @fetched))
           (t/is (= :create-import-binfile-job (:cmd (first @calls))))
           (t/is (= {:project-id project-id :name "First" :version 3}
                    (:params (:params (first @calls)))))
           (t/is (= session-id (:upload-id (:params (first @calls))))))

         (t/testing "the milestone of the job reaches every entry of the package"
           (rx/push! ws-stream
                     (message (event job-id :progress
                                     {:stage    :pages
                                      :counters {:files {:current 1 :total 2}
                                                 :pages {:current 1 :total 8}}})))
           (await (hva/wait-for #(= 2 (count (filter (comp #{:progress} :status) @seen)))
                                "the milestone"))

           (t/is (= #{(:file-id one) (:file-id other)}
                    (into #{} (comp (filter (comp #{:progress} :status)) (map :file-id)) @seen)))

           (t/is (every? (fn [message]
                           (= {:stage    :pages
                               :counters {:files {:current 1 :total 2}
                                          :pages {:current 1 :total 8}}}
                              (:progress message)))
                         (filter (comp #{:progress} :status) @seen))))

         (t/testing "the entries finish with the resolution of the package"
           (swap! rows assoc job-id
                  (job job-id "completed"
                       :result {:file-ids   (mapv (comp str :file-id) [one other])
                                :resolution resolution
                                :name       "First"
                                :version    3}))
           (rx/push! ws-stream (message (event job-id :end {:outcome "completed"})))
           (await done)

           (t/is (= #{(:file-id one) (:file-id other)}
                    (into #{} (comp (filter (comp #{:finish} :status)) (map :file-id)) @seen)))

           (t/is (= {:libraries-resolution resolution} (last @seen)))))))))

(t/deftest ^:async the-job-reports-queued-then-started-before-progress
  (let [ws-stream  (rx/subject)
        calls      (atom [])
        rows       (atom {})
        seen       (atom [])
        session-id (uuid/next)
        one        (entry :name "First")
        other      (entry :name "Second")]

    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn ws-stream})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub session-id)
        rp/cmd! (fake-server calls rows (fn [job-id] (job job-id "running")))
        ws/get-rcv-stream (ws-stub ws-stream)}

       (let [done   (hva/observe (imp/import-files {:project-id project-id
                                                    :entries    [one other]})
                                 {:on-next #(swap! seen conj %)})
             job-id (:job-id (first @calls))]

         (t/testing "every entry is queued while the job waits for a worker"
           (await (hva/wait-for #(= 2 (count (filter (comp #{:queued} :status) @seen)))
                                "the queued messages"))
           (t/is (= #{(:file-id one) (:file-id other)}
                    (into #{} (comp (filter (comp #{:queued} :status)) (map :file-id)) @seen))))

         (t/testing "a started job moves the entries to progress without a milestone"
           (rx/push! ws-stream (message (event job-id :start {:attempt 1})))
           (await (hva/wait-for #(= 2 (count (filter (comp #{:started} :status) @seen)))
                                "the started messages"))
           (t/is (= #{(:file-id one) (:file-id other)}
                    (into #{} (comp (filter (comp #{:started} :status)) (map :file-id)) @seen))))

         (t/testing "the milestone still arrives on top"
           (rx/push! ws-stream
                     (message (event job-id :progress
                                     {:stage    :pages
                                      :counters {:pages {:current 1 :total 8}}})))
           (await (hva/wait-for #(some :progress (filter (comp #{:progress} :status) @seen))
                                "the milestone"))
           (swap! rows assoc job-id
                  (job job-id "completed"
                       :result {:file-ids   (mapv (comp str :file-id) [one other])
                                :resolution {}
                                :name       "First"
                                :version    3}))
           (rx/push! ws-stream (message (event job-id :end {:outcome "completed"})))
           (await done)))))))

(t/deftest ^:async a-failed-job-fails-its-entries
  (let [ws-stream (rx/subject)
        calls     (atom [])
        rows      (atom {})
        seen      (atom [])
        target    (entry :name "Only")]

    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn ws-stream})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (fake-server calls rows (fn [job-id] (job job-id "running")))
        ws/get-rcv-stream (ws-stub ws-stream)}

       (let [done   (hva/observe (imp/import-files {:project-id project-id
                                                    :entries    [target]})
                                 {:on-next #(swap! seen conj %)})
             job-id (:job-id (first @calls))]

         (swap! rows assoc job-id
                (job job-id "failed" :error {:type :internal
                                             :code :boom
                                             :hint "The package is broken"}))
         (rx/push! ws-stream (message (event job-id :end {:outcome "failed"})))
         (await done)

         (t/testing "the entry fails with the message of the job"
           (t/is (= [{:status  :queued
                      :file-id (:file-id target)}
                     {:status  :error
                      :file-id (:file-id target)
                      :error   "The package is broken"}
                     {:libraries-resolution {}}]
                    @seen))))))))

(t/deftest ^:async a-components-v1-file-fails-with-its-own-message
  (let [ws-stream (rx/subject)
        calls     (atom [])
        rows      (atom {})
        seen      (atom [])
        target    (entry :name "Old")]

    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn ws-stream})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (fake-server calls rows (fn [job-id] (job job-id "running")))
        ws/get-rcv-stream (ws-stub ws-stream)}

       (let [done   (hva/observe (imp/import-files {:project-id project-id
                                                    :entries    [target]})
                                 {:on-next #(swap! seen conj %)})
             job-id (:job-id (first @calls))]

         (swap! rows assoc job-id
                (job job-id "failed" :error {:type :restriction
                                             :code :file-in-components-v1
                                             :hint "components v1 is deprecated"}))
         (rx/push! ws-stream (message (event job-id :end {:outcome "failed"})))
         (await done)

         (t/testing "the entry explains that the file is too old to import"
           (t/is (= {:status  :error
                     :file-id (:file-id target)
                     :error   (tr "dashboard.import.components-v1-error")}
                    (second @seen)))))))))

(t/deftest ^:async a-package-that-cannot-be-created-fails-its-entries
  (let [ws-stream (rx/subject)
        seen      (atom [])
        target    (entry :name "Only")]

    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn ws-stream})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (mock/stub (fn [_ _]
                             (rx/throw (ex-info "cannot create the job"
                                                {:type :validation
                                                 :code :boom
                                                 :hint "Not now"}))))
        ws/get-rcv-stream (ws-stub ws-stream)}

       (await (hva/observe (imp/import-files {:project-id project-id
                                              :entries    [target]})
                           {:on-next #(swap! seen conj %)}))

       (t/testing "the failure reaches every entry of the package"
         (t/is (= [{:status  :error
                    :file-id (:file-id target)
                    :error   "Not now"}
                   {:libraries-resolution {}}]
                  @seen)))))))

(defn- limit-rpc-stub
  "A `rp/cmd!` that fails with the error in `scenario` when its source is
  `:rpc` (job creation), and creates the job otherwise."
  [scenario]
  (mock/stub (fn [_ _]
               (let [{:keys [source error]} @scenario]
                 (if (= source :rpc)
                   (rx/throw (ex-info "server error" error))
                   (rx/of {:id (uuid/next)}))))))

(defn- limit-job-stub
  "A `dj/watch-job` whose job fails with the error in `scenario`."
  [scenario]
  (mock/stub (fn [_ _]
               (->> (rx/of {:status "failed" :error (:error @scenario)})
                    (rx/observe-on :async)))))

(defn- ^:async import-errors
  "The error messages the entries of an import end with."
  [targets]
  (let [seen (atom [])]
    (await (hva/observe (imp/import-files {:project-id project-id :entries targets})
                        {:on-next #(swap! seen conj %)}))
    (->> @seen
         (filter #(= :error (:status %)))
         (mapv :error))))

(t/deftest ^:async import-limit-errors-name-the-limit-and-the-administrator
  (let [scenario (atom nil)
        targets  [(entry :name "First") (entry :name "Second")]
        admin    (tr "dashboard.import.limit-admin")
        cases    [[:binfile-text-entry-too-large 20971520
                   (tr "dashboard.import.limit-text-entry" "20MB")]
                  [:binfile-text-total-too-large 524288000
                   (tr "dashboard.import.limit-text-total" "500MB")]
                  [:binfile-binary-entry-too-large 104857600
                   (tr "dashboard.import.limit-binary-entry" "100MB")]
                  [:too-many-zip-entries 500000
                   (tr "dashboard.import.limit-entries" (.toLocaleString 500000))]
                  [:max-file-size-reached nil
                   (tr "dashboard.import.limit-size")]]]
    (await
     (mock/with-mocks*
       {cf/flags (disj cf/flags :subscriptions)
        st/state (atom {})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (limit-rpc-stub scenario)
        dj/watch-job (limit-job-stub scenario)}
       (doseq [source [:job :rpc]
               [code limit text] cases]
         (reset! scenario {:source source
                           :error  (cond-> {:type :validation :code code
                                            :hint "technical hint" :path "private/path"}
                                     limit (assoc :max limit))})
         (let [errors (await (import-errors targets))]
           (t/is (= [(str text " " admin) (str text " " admin)] errors)
                 (str source " " code))))))))

(t/deftest ^:async import-limit-errors-without-a-limit-use-the-generic-message
  (let [scenario (atom nil)
        target   (entry)]
    (await
     (mock/with-mocks*
       {cf/flags (disj cf/flags :subscriptions)
        st/state (atom {})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (limit-rpc-stub scenario)
        dj/watch-job (limit-job-stub scenario)}
       (doseq [source [:job :rpc]]
         (reset! scenario {:source source
                           :error  {:type :validation :code :binfile-text-entry-too-large
                                    :hint "technical hint"}})
         (let [errors (await (import-errors [target]))]
           (t/is (= [(str (tr "dashboard.import.limit-size") " "
                          (tr "dashboard.import.limit-admin"))]
                    errors)
                 (str source))))))))

(t/deftest ^:async import-limit-errors-on-saas-do-not-mention-an-administrator
  (let [scenario (atom {:source :job
                        :error  {:type :validation :code :binfile-binary-entry-too-large
                                 :hint "technical hint" :max 104857600}})
        target   (entry)]
    (await
     (mock/with-mocks*
       {cf/flags (conj cf/flags :subscriptions)
        st/state (atom {})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (limit-rpc-stub scenario)
        dj/watch-job (limit-job-stub scenario)}
       (let [errors (await (import-errors [target]))]
         (t/is (= [(tr "dashboard.import.limit-binary-entry" "100MB")] errors)))))))

(t/deftest ^:async a-file-over-the-chunks-of-an-upload-names-the-size-limit
  (let [target (entry)
        fail   (fn [error] (fn [_ & _] (rx/throw (ex-info "server error" error))))
        quota  {:type :restriction :code :max-quote-reached :quote 20 :count 21}]
    (await
     (mock/with-mocks*
       {cf/flags (disj cf/flags :subscriptions)
        st/state (atom {})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (fail (assoc quota :target "upload-chunks-per-session"))
        rp/cmd! (mock/stub (fn [_ _] (rx/of {:id (uuid/next)})))}
       (let [errors (await (import-errors [target]))]
         (t/is (= [(str (tr "dashboard.import.limit-file-size"
                            (imp/format-file-size (* 20 cf/upload-chunk-size)))
                        " " (tr "dashboard.import.limit-admin"))]
                  errors)))))
    (await
     (mock/with-mocks*
       {cf/flags (disj cf/flags :subscriptions)
        st/state (atom {})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (fail (assoc quota :target "upload-sessions-per-profile"))
        rp/cmd! (mock/stub (fn [_ _] (rx/of {:id (uuid/next)})))}
       (let [errors (await (import-errors [target]))]
         (t/testing "another quote keeps its fallback"
           (t/is (= ["server error"] errors))))))))

(t/deftest ^:async import-limit-errors-are-marked-so-the-wizard-shows-them
  (let [scenario (atom nil)
        target   (entry)]
    (await
     (mock/with-mocks*
       {cf/flags (disj cf/flags :subscriptions)
        st/state (atom {})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (limit-rpc-stub scenario)
        dj/watch-job (limit-job-stub scenario)}
       (doseq [source [:job :rpc]
               [error expected] [[{:type :validation :code :binfile-text-entry-too-large
                                   :hint "technical hint" :max 1024}
                                  [:limit]]
                                 [{:type :validation :code :unknown :hint "technical hint"}
                                  [nil]]]]
         (reset! scenario {:source source :error error})
         (let [seen (atom [])]
           (await (hva/observe (imp/import-files {:project-id project-id :entries [target]})
                               {:on-next #(swap! seen conj %)}))
           (t/is (= expected
                    (->> @seen
                         (filter #(= :error (:status %)))
                         (mapv :error-kind)))
                 (str source " " (:code error)))))))))

(t/deftest ^:async import-unknown-errors-keep-their-fallbacks
  (let [scenario (atom nil)
        target   (entry)]
    (await
     (mock/with-mocks*
       {st/state (atom {})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (mock/stub (fn [_ _]
                             (case @scenario
                               :rpc (rx/throw (ex-info "network unavailable" {}))
                               (rx/of {:id (uuid/next)}))))
        dj/watch-job (mock/stub (fn [_ _]
                                  (->> (rx/of {:status "failed" :error {:code :unknown}})
                                       (rx/observe-on :async))))}
       (doseq [[source expected] [[:job (tr "labels.error")]
                                  [:rpc "network unavailable"]]]
         (reset! scenario source)
         (let [seen (atom [])]
           (await (hva/observe (imp/import-files {:project-id project-id :entries [target]})
                               {:on-next #(swap! seen conj %)}))
           (t/is (= expected (:error (first (filter #(= :error (:status %)) @seen)))))))))))

(t/deftest ^:async a-job-that-already-ended-does-not-leave-the-entries-spinning
  (let [ws-stream (rx/subject)
        calls     (atom [])
        rows      (atom {})
        seen      (atom [])
        target    (entry :name "Only")]

    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn ws-stream})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        ;; the job is over before the client reads it for the first time
        rp/cmd! (fake-server calls rows
                             (fn [job-id] (job job-id "completed" :result {:resolution {}})))
        ws/get-rcv-stream (ws-stub ws-stream)}

       (await (hva/observe (imp/import-files {:project-id project-id
                                              :entries    [target]})
                           {:on-next #(swap! seen conj %)}))

       (t/testing "the entry finishes without waiting for an event"
         (t/is (= [{:status  :queued
                    :file-id (:file-id target)}
                   {:status  :finish
                    :file-id (:file-id target)}
                   {:libraries-resolution {}}]
                  @seen)))))))

(t/deftest ^:async the-upload-reports-chunks-before-the-job-runs
  (let [ws-stream  (rx/subject)
        calls      (atom [])
        rows       (atom {})
        seen       (atom [])
        session-id (uuid/next)
        target     (entry :name "Only")]

    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn ws-stream})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-with-progress-stub session-id)
        rp/cmd! (fake-server calls rows (fn [job-id] (job job-id "running")))
        ws/get-rcv-stream (ws-stub ws-stream)}

       (let [done   (hva/observe (imp/import-files {:project-id project-id
                                                    :entries    [target]})
                                 {:on-next #(swap! seen conj %)})
             job-id (:job-id (first @calls))]

         (await (hva/wait-for #(>= (count (filter (comp #{:progress} :status) @seen)) 2)
                              "the upload progress"))

         (t/testing "every uploaded chunk reaches the entry as an upload milestone"
           (t/is (= [{:status   :progress
                      :file-id  (:file-id target)
                      :progress {:stage    :upload
                                 :counters {:upload {:current 1 :total 2}}}}
                     {:status   :progress
                      :file-id  (:file-id target)
                      :progress {:stage    :upload
                                 :counters {:upload {:current 2 :total 2}}}}]
                    (filterv (comp #{:progress} :status) @seen))))

         (t/testing "the entry still finishes with the job"
           (swap! rows assoc job-id (job job-id "completed" :result {:resolution {}}))
           (rx/push! ws-stream (message (event job-id :end {:outcome "completed"})))
           (await done)

           (t/is (= {:libraries-resolution {}} (last @seen)))
           (t/is (= :finish (:status (nth @seen 3))))))))))

(t/deftest ^:async a-cancelled-job-closes-its-entries-as-cancelled
  (let [ws-stream (rx/subject)
        calls     (atom [])
        rows      (atom {})
        seen      (atom [])
        target    (entry :name "Only")]

    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn ws-stream})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (fake-server calls rows (fn [job-id] (job job-id "running")))
        ws/get-rcv-stream (ws-stub ws-stream)}

       (let [done   (hva/observe (imp/import-files {:project-id project-id
                                                    :entries    [target]})
                                 {:on-next #(swap! seen conj %)})
             job-id (:job-id (first @calls))]

         (t/testing "the cancelled ending terminates the stream"
           (swap! rows assoc job-id (job job-id "cancelled"))
           (rx/push! ws-stream (message (event job-id :end {:outcome "cancelled"})))
           (await done)

           (t/testing "the cancelled ending closes the entries and terminates the stream"
             (t/is (= [{:status  :queued
                        :file-id (:file-id target)}
                       {:status  :error
                        :file-id (:file-id target)
                        :error   (tr "jobs.import-cancelled")}
                       {:libraries-resolution {}}]
                      @seen)))))))))

(t/deftest ^:async a-cancelled-job-closes-in-progress-entries-as-cancelled
  (let [ws-stream (rx/subject)
        calls     (atom [])
        rows      (atom {})
        seen      (atom [])
        target    (entry :name "Only")]

    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn ws-stream})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (fake-server calls rows (fn [job-id] (job job-id "running")))
        ws/get-rcv-stream (ws-stub ws-stream)}

       (let [done   (hva/observe (imp/import-files {:project-id project-id
                                                    :entries    [target]})
                                 {:on-next #(swap! seen conj %)})
             job-id (:job-id (first @calls))]

         ;; drive the entries to progress first, so the cancel
         ;; interrupts a run in course instead of a queued job
         (rx/push! ws-stream (message (event job-id :progress {:stage :manifest})))
         (await (hva/wait-for #(some (fn [message] (= :progress (:status message))) @seen)
                              "the progress"))

         (t/testing "an external cancel closes every entry as cancelled"
           (swap! rows assoc job-id (job job-id "cancelled"))
           (rx/push! ws-stream (message (event job-id :end {:outcome "cancelled"})))
           (await done)
           (t/is (= [{:status  :queued
                      :file-id (:file-id target)}
                     {:status   :progress
                      :file-id  (:file-id target)
                      :progress {:stage :manifest}}
                     {:status  :error
                      :file-id (:file-id target)
                      :error   (tr "jobs.import-cancelled")}
                     {:libraries-resolution {}}]
                    @seen))))))))

(t/deftest ^:async the-created-job-id-reaches-the-caller
  (let [ws-stream (rx/subject)
        calls     (atom [])
        rows      (atom {})
        seen-jobs (atom [])
        ended-jobs (atom [])
        target    (entry :name "Only")]

    (await
     (mock/with-mocks*
       {st/state (atom {:ws-conn ws-stream})
        http/send! (slurp-stub ::blob)
        uploads/upload-blob-chunked (upload-stub (uuid/next))
        rp/cmd! (fake-server calls rows (fn [job-id] (job job-id "running")))
        ws/get-rcv-stream (ws-stub ws-stream)}

       (let [done   (hva/observe (imp/import-files {:project-id project-id
                                                    :entries    [target]
                                                    :on-job     #(swap! seen-jobs conj %)
                                                    :on-job-end #(swap! ended-jobs conj %)})
                                 {:on-next (constantly nil)})
             job-id (:job-id (first @calls))]

         (t/testing "the caller learns the id of the package job"
           (t/is (= [job-id] @seen-jobs)))

         (swap! rows assoc job-id (job job-id "completed" :result {:resolution {}}))
         (rx/push! ws-stream (message (event job-id :end {:outcome "completed"})))
         (await done)
         (t/is (= [job-id] @ended-jobs)))))))

(t/deftest format-file-size-writes-human-sizes
  (t/testing "unknown sizes show nothing"
    (t/is (nil? (imp/format-file-size nil)))
    (t/is (nil? (imp/format-file-size -1))))

  (t/testing "bytes, kilobytes, megabytes and gigabytes"
    (t/is (= "0B" (imp/format-file-size 0)))
    (t/is (= "512B" (imp/format-file-size 512)))
    (t/is (= "1KB" (imp/format-file-size 1024)))
    (t/is (= "1.5KB" (imp/format-file-size 1536)))
    (t/is (= "512KB" (imp/format-file-size (* 512 1024))))
    (t/is (= "234MB" (imp/format-file-size (* 234 1024 1024))))
    (t/is (= "1.2GB" (imp/format-file-size (* 1.2 1024 1024 1024))))))

(defn- uploading
  "A file of the wizard while the container it came in is uploaded: the
  chunks sent out of the chunks the container has."
  [uri size current total]
  {:file-id        (uuid/next)
   :uri            uri
   :size           (* 1024 1024)
   :container-size size
   :type           :binfile-v3
   :status         :import-progress
   :progress       {:stage :upload :counters {:upload {:current current :total total}}}})

(t/deftest upload-pct-weighs-every-container-by-its-size
  (let [small (* 100 1024 1024)
        big   (* 300 1024 1024)]

    (t/testing "the bytes sent of every container over the bytes of all of them"
      ;; 100MB of 100MB and half of 300MB: 250 of 400, not the average of
      ;; 100% and 50%
      (t/is (= 63 (imp/upload-pct [(uploading "a" small 4 4)
                                   (uploading "b" big 1 2)]))))

    (t/testing "a container that has not started counts as nothing sent"
      (t/is (= 25 (imp/upload-pct [(uploading "a" small 4 4)
                                   {:uri "b" :container-size big :type :binfile-v3
                                    :status :import-ready}]))))

    (t/testing "the files of one container are one container"
      (t/is (= 100 (imp/upload-pct [(uploading "a" big 1 1)
                                    (uploading "a" big 1 1)]))))

    (t/testing "a container with no size leaves the bar indeterminate"
      (t/is (nil? (imp/upload-pct [])))
      (t/is (nil? (imp/upload-pct [{:uri "a" :type :binfile-v3 :status :import-ready}]))))))

(t/deftest a-container-past-the-upload-counts-whole
  ;; the job of a container is created with its upload as its input, so the
  ;; moment the entries leave the upload stage the container is sent
  (t/is (= 100 (imp/upload-pct [{:uri "a" :name "a.penpot" :container-size (* 100 1024 1024)
                                 :type :binfile-v1 :status :import-queued}
                                {:uri "b" :name "b.penpot" :container-size (* 300 1024 1024)
                                 :type :binfile-v1 :status :import-success}]))))

(t/deftest upload-done?-tells-when-the-chunks-of-a-container-are-sent
  (t/testing "the last chunk closes the upload"
    (t/is (true? (imp/upload-done? (uploading "a" 100 3 3))))
    (t/is (false? (imp/upload-done? (uploading "a" 100 2 3)))))

  (t/testing "a file that is not uploading yet is not done"
    (t/is (false? (imp/upload-done? {:status :import-ready})))
    (t/is (false? (imp/upload-done? {})))))

(t/deftest imported-count-counts-the-files-the-job-left-behind
  (let [file (fn [uri status progress]
               (cond-> {:uri uri :type :binfile-v3 :status status}
                 (some? progress) (assoc :progress progress)))]

    (t/testing "a container that finished counts all of its files"
      (t/is (= 2 (imp/imported-count [(file "a" :import-success nil)
                                      (file "a" :import-success nil)]))))

    (t/testing "a running container counts the files it left behind"
      ;; its milestone says it is working on the second file of three
      (t/is (= 1 (imp/imported-count [(file "a" :import-progress
                                            {:stage    :pages
                                             :counters {:files {:current 2 :total 3}
                                                        :pages {:current 1 :total 5}}})]))))

    (t/testing "a container that has not started has nothing done"
      (t/is (= 0 (imp/imported-count [(file "a" :import-queued nil)])))
      (t/is (= 0 (imp/imported-count [(file "a" :import-progress
                                            {:stage :pages :counters {}})]))))

    (t/testing "the files of every container add up"
      (t/is (= 3 (imp/imported-count [(file "a" :import-success nil)
                                      (file "a" :import-success nil)
                                      (file "b" :import-progress
                                            {:stage    :pages
                                             :counters {:files {:current 2 :total 4}}})]))))

    (t/testing "no files, nothing done"
      (t/is (= 0 (imp/imported-count []))))))

(t/deftest waiting-slot?-is-true-until-a-worker-picks-the-jobs-up
  (t/testing "every file queued is a wizard waiting for a slot"
    (t/is (true? (imp/waiting-slot? [{:status :import-queued}
                                     {:status :import-queued}]))))

  (t/testing "a job in course leaves the wait behind"
    (t/is (false? (imp/waiting-slot? [{:status :import-queued}
                                      {:status :import-progress}]))))

  (t/testing "a file already imported is not waiting either"
    (t/is (false? (imp/waiting-slot? [{:status :import-success}]))))

  (t/testing "no files, no wait"
    (t/is (false? (imp/waiting-slot? [])))))

(t/deftest awaiting-analysis-hides-the-rows-while-checking
  (t/testing "only a clean analysis shows the placeholder"
    (t/is (true? (imp/awaiting-analysis? :analyze false)))
    (t/is (false? (imp/awaiting-analysis? :analyze true))))
  (t/testing "any later stage shows the rows"
    (t/is (false? (imp/awaiting-analysis? :import-ready false)))
    (t/is (false? (imp/awaiting-analysis? :import-progress false)))
    (t/is (false? (imp/awaiting-analysis? :import-success false)))))

(t/deftest ready-to-import?-waits-for-the-whole-analysis
  (t/testing "every file found and ready, with the analysis over"
    (t/is (true? (imp/ready-to-import? [{:status :import-ready}
                                        {:status :import-ready}]
                                       true))))

  (t/testing "a file that has not arrived keeps the wizard checking"
    ;; the files of a container are only known once its manifest is read, so
    ;; offering the import step here would leave the missing one behind
    (t/is (false? (imp/ready-to-import? [{:status :import-ready}] false))))

  (t/testing "a file that failed its analysis does not hold the others back"
    (t/is (true? (imp/ready-to-import? [{:status :import-ready}
                                        {:status :analyze-error}]
                                       true))))

  (t/testing "nothing to import when every file failed its analysis"
    (t/is (false? (imp/ready-to-import? [{:status :analyze-error}
                                         {:status :analyze-error}]
                                        true))))

  (t/testing "no files at all is not ready"
    (t/is (false? (imp/ready-to-import? [] true)))))

(t/deftest import-outcome-leaves-out-the-files-that-failed-their-analysis
  (t/is (= :import-success (imp/import-outcome [{:status :analyze-error}
                                                {:status :import-success}])))
  (t/is (= :import-error (imp/import-outcome [{:status :analyze-error}
                                              {:status :import-success}
                                              {:status :import-error}])))
  (t/is (nil? (imp/import-outcome [{:status :analyze-error}]))))

(t/deftest import-outcome-waits-for-every-file
  (t/is (nil? (imp/import-outcome [{:status :import-success}
                                   {:status :import-progress}])))
  (t/is (nil? (imp/import-outcome [{:status :import-error}
                                   {:status :import-queued}])))
  (t/is (nil? (imp/import-outcome []))))

(t/deftest import-step-follows-the-wizard-status
  (t/testing "analysis paints the check step"
    (t/is (= :check (imp/import-step :analyze [])))
    (t/is (= :check (imp/import-step :import-ready []))))

  (t/testing "an upload milestone paints the upload step"
    (let [entries [{:file-id (uuid/next)
                    :status :import-progress
                    :progress {:stage :upload :counters {:upload {:current 1 :total 2}}}}]]
      (t/is (= :upload (imp/import-step :import-progress entries)))))

  (t/testing "a file that has not reported anything yet is still uploading"
    ;; the wizard is uploading from the click, before the first chunk arrives
    (let [entries [{:file-id (uuid/next) :status :import-ready}
                   {:file-id (uuid/next)
                    :status :import-progress
                    :progress {:stage :upload :counters {:upload {:current 1 :total 2}}}}]]
      (t/is (= :upload (imp/import-step :import-progress entries)))))

  (t/testing "a finished upload with its job still to come is uploading"
    (let [entries [{:file-id (uuid/next)
                    :status :import-progress
                    :progress {:stage :upload :counters {:upload {:current 2 :total 2}}}}
                   {:file-id (uuid/next)
                    :status :import-progress
                    :progress {:stage :upload :counters {:upload {:current 1 :total 4}}}}]]
      (t/is (= :upload (imp/import-step :import-progress entries)))))

  (t/testing "queued or job milestones paint the import step"
    (let [queued  [{:file-id (uuid/next) :status :import-queued}]
          started [{:file-id (uuid/next) :status :import-progress}]
          pages   [{:file-id (uuid/next)
                    :status :import-progress
                    :progress {:stage :pages :counters {:pages {:current 1 :total 8}}}}]]
      (t/is (= :import (imp/import-step :import-progress queued)))
      (t/is (= :import (imp/import-step :import-progress started)))
      (t/is (= :import (imp/import-step :import-progress pages)))))

  (t/testing "terminal and resolution stages paint the import step"
    (t/is (= :import (imp/import-step :import-success [])))
    (t/is (= :import (imp/import-step :import-error [])))
    (t/is (= :import (imp/import-step :library-resolution [])))
    (t/is (= :import (imp/import-step :library-summary [])))))

(t/deftest ^:async cancel-job-asks-the-server-and-ignores-failures
  (let [calls  (atom [])
        job-id (uuid/next)]

    (t/testing "the cancel command reaches the server"
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub (fn [id params]
                               (when (import-command? id)
                                 (swap! calls conj {:cmd id :params params}))
                               (rx/of {:id job-id :status "cancelled"})))}
         (dj/cancel-job job-id)
         (await (hva/settle))
         (t/is (= [{:cmd :cancel-job :params {:id job-id}}] @calls)))))

    (t/testing "a failure is swallowed: the job may have just finished"
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub (fn [_ _]
                               (rx/throw (ex-info "gone" {}))))}
         (dj/cancel-job job-id)
         (await (hva/settle)))))))
