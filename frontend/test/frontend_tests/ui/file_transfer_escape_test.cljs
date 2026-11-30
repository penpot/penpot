;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.file-transfer-escape-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.main.data.exports.files :as exports]
   [app.main.data.imports :as imports]
   [app.main.data.jobs :as jobs]
   [app.main.data.modal :as modal]
   [app.main.data.uploads :as uploads]
   [app.main.repo :as repo]
   [app.main.store :as st]
   [app.main.ui.dashboard.import :as import-ui]
   [app.main.ui.exports.files :as export-ui]
   [app.main.ui.modal :as ui]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n]
   [app.util.webapi :as webapi]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(defn- press-escape
  [window]
  (.dispatchEvent (.-document window)
                  (new (.-KeyboardEvent window) "keydown"
                       #js {:key "Escape" :bubbles true :cancelable true})))

(defn- get-button
  [container label]
  (some (fn [button]
          (when (= label (.-textContent button)) button))
        (array-seq (.querySelectorAll container "button"))))

(defn- ^:async with-dialog
  [type props mocks f]
  (let [window    (.-window (JSDOM. "<!doctype html><div id=\"app\"><div id=\"root\"></div></div>"))
        document  (.-document window)
        app       (.getElementById document "app")
        container (.getElementById document "root")
        root      (rdc/createRoot container)
        prev-win  (.-window js/globalThis)
        prev-doc  (.-document js/globalThis)
        registry  @modal/components
        hidden    (atom 0)]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (reset! modal/components {:import import-ui/import-dialog
                              ::exports/export-files export-ui/export-dialog})
    (try
      (await
       (mock/with-mocks*
         {dom/get-root (fn [] app)
          dom/get-body (fn [] (.-body document))
          dom/create-element (fn
                               ([tag] (.createElement document tag))
                               ([ns tag] (.createElementNS document ns tag))
                               ([doc ns tag] (.createElementNS doc ns tag)))
          i18n/tr (fn ([key] key) ([key & _] key))
          webapi/revoke-uri (fn [_])
          st/emit! (mock/stub (fn [& events]
                                (doseq [event events]
                                  (when (= ::modal/hide-modal (ptk/type event))
                                    (swap! hidden inc)))))
          repo/cmd! (:cmd mocks)
          jobs/watch-job (:watch mocks)
          imports/analyze (:analyze mocks)
          uploads/upload-blob-chunked (:upload mocks)
          dom/trigger-download-uri (:download mocks)}
         (try
           (rd/flushSync
            #(.render root (mf/element ui/modal-wrapper*
                                       #js {:data {:type type :props props}})))
           (await (f container window hidden))
           (finally
             (rd/flushSync #(.unmount root))
             (await (async/settle))))))
      (finally
        (reset! modal/components registry)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)))))

(defn- get-mocks
  [create watch cancelled downloads]
  (let [requests (atom [])]
    {:requests requests
     :cmd (mock/stub
           (fn [command params]
             (case command
               (:create-export-binfile-job :create-import-binfile-job)
               (do
                 (swap! requests conj params)
                 (rx/observe-on :async create))
               :cancel-job (do (swap! cancelled conj (:id params)) (rx/of nil))
               (throw (ex-info "Unexpected RPC" {:command command})))))
     :watch (fn [_ _] (rx/observe-on :async watch))
     :analyze (fn [entries] (rx/from (map #(assoc % :status :success) entries)))
     :upload (fn [& _] (rx/of {:session-id (random-uuid)}))
     :download (fn [filename _ uri] (swap! downloads conj [filename uri]))}))

(t/deftest ^:async export-escape-waits-for-job-then-cancels-and-closes
  (let [create    (rx/subject)
        watch     (rx/subject)
        cancelled (atom [])
        downloads (atom [])
        job-id    (random-uuid)
        files     [{:id (random-uuid) :name "First" :project-id (random-uuid) :is-shared false}
                   {:id (random-uuid) :name "Second" :project-id (random-uuid) :is-shared false}]
        mocks     (get-mocks create watch cancelled downloads)]
    (await
     (with-dialog
       ::exports/export-files #js {:files files} mocks
       (^:async fn [container window hidden]
         (await (async/wait-for #(some? (get-button container "files-export-modal.cancel-export"))
                                "export starts"))
         (t/is (.-disabled (get-button container "files-export-modal.cancel-export")))
         (t/is (.-disabled (.querySelector container "button[aria-labelledby]")))
         (press-escape window)
         (await (async/settle))
         (t/is (empty? @cancelled))
         (t/is (zero? @hidden))
         (rx/push! create {:id job-id})
         (await (async/wait-for #(not (.-disabled (get-button container "files-export-modal.cancel-export")))
                                "job creation settles"))
         (press-escape window)
         (await (async/wait-for #(= [job-id] @cancelled) "server receives cancellation"))
         (await (async/wait-for #(some? (get-button container "files-export-modal.done"))
                                "cancelled export remains open"))
         (t/is (zero? @hidden))
         (t/is (= 2 (.-length (.querySelectorAll container "[role='status']"))))
         (rx/push! watch {:status "completed" :result {:resource-uri "late" :size 10}})
         (await (async/settle))
         (t/is (empty? @downloads))
         (t/is (= 1 (count @(:requests mocks))))
         (press-escape window)
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (= [job-id] @cancelled)))))))

(t/deftest ^:async export-warns-when-creation-response-is-lost
  (let [create    (rx/subject)
        watch     (rx/subject)
        cancelled (atom [])
        downloads (atom [])
        files     [{:id (random-uuid) :name "Example" :project-id (random-uuid) :is-shared false}]
        mocks     (get-mocks create watch cancelled downloads)]
    (await
     (with-dialog
       ::exports/export-files #js {:files files} mocks
       (^:async fn [container window hidden]
         (await (async/wait-for #(some? (get-button container "files-export-modal.cancel-export"))
                                "export starts"))
         (rx/error! create (ex-info "Response lost after server creation" {}))
         (await (async/wait-for #(some? (get-button container "files-export-modal.done"))
                                "creation failure settles"))
         (t/is (.includes (.-textContent container) "jobs.creation-ambiguous-warning"))
         (press-escape window)
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (empty? @cancelled)))))))

(t/deftest ^:async import-escape-waits-for-upload-and-job-then-cancels
  (let [create    (rx/subject)
        upload    (rx/subject)
        watch     (rx/subject)
        cancelled (atom [])
        downloads (atom [])
        job-id    (random-uuid)
        entry     {:file-id (random-uuid) :name "Example.penpot" :uri "blob:example"
                   :blob #js {} :size 10 :type :binfile-v1 :status :success}
        mocks     (assoc (get-mocks create watch cancelled downloads)
                         :upload (fn [& _] (rx/observe-on :async upload)))]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid) :entries [entry]} mocks
       (^:async fn [container window hidden]
         (await (async/wait-for #(some? (get-button container "labels.continue"))
                                "analysis completes" {:max-ticks 1000}))
         (rd/flushSync #(.click (get-button container "labels.continue")))
         (await (async/wait-for #(some? (get-button container "labels.accept"))
                                "import starts"))
         (t/is (.-disabled (get-button container "labels.cancel")))
         (t/is (.-disabled (.querySelector container "button[aria-labelledby]")))
         (press-escape window)
         (await (async/settle))
         (t/is (zero? @hidden))
         (rx/push! upload {:session-id (random-uuid)})
         (await (async/settle))
         (press-escape window)
         (await (async/settle))
         (t/is (zero? @hidden))
         (t/is (empty? @cancelled))
         (rx/push! create {:id job-id})
         (await (async/wait-for #(not (.-disabled (get-button container "labels.cancel")))
                                "import creation settles"))
         (press-escape window)
         (await (async/wait-for #(= [job-id] @cancelled) "server receives cancellation"))
         (t/is (= 1 @hidden))
         (rx/push! watch {:status "completed" :result {}})
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (= [job-id] @cancelled)))))))

(defn- get-import-package-mocks
  [uploads-by-tag creates-by-id watch cancelled]
  (let [uploads-started (atom #{})
        creates-started (atom #{})
        watches-started (atom #{})]
    {:uploads-started uploads-started
     :creates-started creates-started
     :watches-started watches-started
     :cmd (mock/stub
           (fn [command params]
             (case command
               :create-import-binfile-job
               (let [upload-id (:upload-id params)]
                 (swap! creates-started conj upload-id)
                 (rx/observe-on :async (get creates-by-id upload-id)))
               :cancel-job
               (do (swap! cancelled conj (:id params)) (rx/of nil))
               (throw (ex-info "Unexpected RPC" {:command command})))))
     :watch (fn [_ job-id]
              (swap! watches-started conj job-id)
              (rx/observe-on :async watch))
     :analyze (fn [entries] (rx/from (map #(assoc % :status :success) entries)))
     :upload (fn [blob & _]
               (let [tag (.-tag blob)]
                 (swap! uploads-started conj tag)
                 (rx/observe-on :async (get uploads-by-tag tag))))
     :download (fn [& _])}))

(defn- get-import-entry
  [tag]
  {:file-id (random-uuid)
   :name (str tag ".penpot")
   :uri (str "blob:" tag)
   :blob #js {:tag tag}
   :size 10
   :type :binfile-v1
   :status :success})

(defn- ^:async start-import
  [container]
  (await (async/wait-for #(some? (get-button container "labels.continue"))
                         "analysis completes" {:max-ticks 1000}))
  (rd/flushSync #(.click (get-button container "labels.continue")))
  (await (async/wait-for #(some? (get-button container "labels.accept"))
                         "import starts")))

(t/deftest ^:async import-keeps-cancellation-blocked-while-another-package-uploads
  (let [upload-a (rx/subject)
        upload-b (rx/subject)
        create-a (rx/subject)
        create-b (rx/subject)
        watch    (rx/subject)
        id-a     (random-uuid)
        id-b     (random-uuid)
        job-a    (random-uuid)
        job-b    (random-uuid)
        cancelled (atom [])
        mocks    (get-import-package-mocks {"a" upload-a "b" upload-b}
                                           {id-a create-a id-b create-b}
                                           watch cancelled)]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid)
                    :entries [(get-import-entry "a") (get-import-entry "b")]}
       mocks
       (^:async fn [container window hidden]
         (await (start-import container))
         (await (async/wait-for #(= #{"a" "b"} @(:uploads-started mocks))
                                "both uploads start"))
         (rx/push! upload-a {:session-id id-a})
         (await (async/wait-for #(contains? @(:creates-started mocks) id-a)
                                "first creation starts"))
         (rx/push! create-a {:id job-a})
         (await (async/wait-for #(contains? @(:watches-started mocks) job-a)
                                "first job is tracked"))
         (t/is (.-disabled (get-button container "labels.cancel")))
         (t/is (.-disabled (.querySelector container "button[aria-labelledby]")))
         (press-escape window)
         (await (async/settle))
         (t/is (zero? @hidden))
         (t/is (empty? @cancelled))
         (rx/push! upload-b {:session-id id-b})
         (await (async/wait-for #(contains? @(:creates-started mocks) id-b)
                                "second creation starts"))
         (press-escape window)
         (await (async/settle))
         (t/is (zero? @hidden))
         (t/is (empty? @cancelled))
         (rx/push! create-b {:id job-b})
         (await (async/wait-for #(not (.-disabled (get-button container "labels.cancel")))
                                "both creations settle"))
         (press-escape window)
         (await (async/wait-for #(= #{job-a job-b} (set @cancelled))
                                "both server jobs receive cancellation"))
         (t/is (= 1 @hidden))
         (t/is (= 2 (count @cancelled))))))))

(t/deftest ^:async import-warns-but-stays-open-while-another-creation-is-pending
  (let [upload-a (rx/subject)
        upload-b (rx/subject)
        create-a (rx/subject)
        create-b (rx/subject)
        watch    (rx/subject)
        id-a     (random-uuid)
        id-b     (random-uuid)
        job-b    (random-uuid)
        cancelled (atom [])
        mocks    (get-import-package-mocks {"a" upload-a "b" upload-b}
                                           {id-a create-a id-b create-b}
                                           watch cancelled)]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid)
                    :entries [(get-import-entry "a") (get-import-entry "b")]}
       mocks
       (^:async fn [container window hidden]
         (await (start-import container))
         (await (async/wait-for #(= #{"a" "b"} @(:uploads-started mocks))
                                "both uploads start"))
         (rx/push! upload-a {:session-id id-a})
         (rx/push! upload-b {:session-id id-b})
         (await (async/wait-for #(= #{id-a id-b} @(:creates-started mocks))
                                "both creations start"))
         (rx/error! create-a (ex-info "Response lost after server creation" {}))
         (await (async/wait-for #(.includes (.-textContent container) "jobs.creation-ambiguous-warning")
                                "ambiguous creation warning appears"))
         (t/is (.-disabled (get-button container "labels.cancel")))
         (t/is (.-disabled (.querySelector container "button[aria-labelledby]")))
         (press-escape window)
         (await (async/settle))
         (t/is (zero? @hidden))
         (t/is (empty? @cancelled))
         (rx/push! create-b {:id job-b})
         (await (async/wait-for #(not (.-disabled (get-button container "labels.cancel")))
                                "remaining creation settles"))
         (t/is (.includes (.-textContent container) "jobs.creation-ambiguous-warning"))
         (press-escape window)
         (await (async/wait-for #(= [job-b] @cancelled)
                                "known job receives cancellation"))
         (t/is (= 1 @hidden)))))))
