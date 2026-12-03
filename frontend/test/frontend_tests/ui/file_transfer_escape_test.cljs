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

(defn- get-export-row
  [container name]
  (some (fn [element]
          (when (= name (.-textContent element))
            (some-> element .-parentElement .-parentElement .-parentElement)))
        (array-seq (.querySelectorAll container "span"))))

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

(defn- ^:async check-controls
  [type control]
  (let [create    (rx/subject)
        watch     (rx/subject)
        cancelled (atom [])
        downloads (atom [])
        job-id    (random-uuid)
        export?   (= type ::exports/export-files)
        files     [{:id (random-uuid) :name "First" :project-id (random-uuid) :is-shared false}]
        props     (if export?
                    #js {:files files}
                    #js {:project-id (random-uuid) :entries [(get-import-entry "first")]})
        label     (if export? "files-export-modal.cancel-export" "labels.cancel")
        mocks     (get-mocks create watch cancelled downloads)]
    (await
     (with-dialog
       type props mocks
       (^:async fn [container window hidden]
         (when-not export? (await (start-import container)))
         (await (async/wait-for #(and (some? (get-button container label))
                                      (= 1 (count @(:requests mocks))))
                                "creation starts"))
         (let [cancel (get-button container label)
               close  (.querySelector container "button[aria-labelledby]")]
           (t/is (.-disabled cancel))
           (t/is (.-disabled close))
           (.click cancel)
           (.click close)
           (press-escape window)
           (await (async/settle))
           (t/is (zero? @hidden))
           (t/is (empty? @cancelled))
           (t/is (= 1 (count @(:requests mocks)))))
         (rx/push! create {:id job-id})
         (await (async/wait-for #(not (.-disabled (get-button container label)))
                                "creation settles"))
         (let [button (if (= control :cancel)
                        (get-button container label)
                        (.querySelector container "button[aria-labelledby]"))]
           (t/is (not (.-disabled button)))
           (.click button))
         (await (async/wait-for #(= [job-id] @cancelled) "cancellation reaches server"))
         (if export?
           (do
             (await (async/wait-for #(some? (get-button container "files-export-modal.done"))
                                    "cancelled export remains open"))
             (t/is (zero? @hidden))
             (.click (.querySelector container "button[aria-labelledby]")))
           (t/is (= 1 @hidden)))
         (rx/push! watch {:status "completed" :result {:resource-uri "late" :size 10}})
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (= [job-id] @cancelled))
         (t/is (empty? @downloads))
         (t/is (= 1 (count @(:requests mocks)))))))))

(t/deftest ^:async export-cancel-control (await (check-controls ::exports/export-files :cancel)))
(t/deftest ^:async export-close-control (await (check-controls ::exports/export-files :close)))
(t/deftest ^:async import-cancel-control (await (check-controls :import :cancel)))
(t/deftest ^:async import-close-control (await (check-controls :import :close)))

(defn- ^:async check-pre-render-escape
  [type]
  (let [create    (rx/subject)
        watch     (rx/subject)
        cancelled (atom [])
        downloads (atom [])
        boundary  (atom [])
        job-id    (random-uuid)
        export?   (= type ::exports/export-files)
        props     (if export?
                    #js {:files [{:id (random-uuid) :name "First"
                                  :project-id (random-uuid) :is-shared false}]}
                    #js {:project-id (random-uuid) :entries [(get-import-entry "first")]})
        mocks     (get-mocks create watch cancelled downloads)
        window*   (atom nil)
        container* (atom nil)
        label     (if export? "files-export-modal.cancel-export" "labels.cancel")
        mocks     (assoc mocks :watch
                         (fn [_ id]
                           (swap! boundary conj [id (.-disabled (get-button @container* label))])
                           (press-escape @window*)
                           (rx/observe-on :async watch)))]
    (await
     (with-dialog
       type props mocks
       (^:async fn [container window hidden]
         (reset! window* window)
         (reset! container* container)
         (when-not export? (await (start-import container)))
         (await (async/wait-for #(and (= 1 (count @(:requests mocks)))
                                      (some? (get-button container label))
                                      (.-disabled (get-button container label)))
                                "creation pending"))
         (rx/push! create {:id job-id})
         (await (async/wait-for #(= [job-id] @cancelled) "pre-render cancellation"))
         (t/is (= [[job-id true]] @boundary))
         (if export?
           (do
             (await (async/wait-for #(some? (get-button container "files-export-modal.done"))
                                    "export terminal state"))
             (t/is (zero? @hidden))
             (.click (get-button container "files-export-modal.done")))
           (t/is (= 1 @hidden)))
         (rx/push! watch {:status "completed" :result {:resource-uri "late"}})
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (= [job-id] @cancelled))
         (t/is (empty? @downloads)))))))

(t/deftest ^:async export-escape-before-render (await (check-pre-render-escape ::exports/export-files)))
(t/deftest ^:async import-escape-before-render (await (check-pre-render-escape :import)))

(t/deftest ^:async export-cancellation-preserves-completed-download
  (let [create-a  (rx/subject)
        create-b  (rx/subject)
        watch-a   (rx/subject)
        watch-b   (rx/subject)
        job-a     (random-uuid)
        job-b     (random-uuid)
        requests  (atom [])
        watches   (atom [])
        cancelled (atom [])
        downloads (atom [])
        files     (mapv (fn [name] {:id (random-uuid) :name name
                                    :project-id (random-uuid) :is-shared false})
                        ["First" "Second" "Third"])
        mocks     (assoc (get-mocks create-a watch-a cancelled downloads)
                         :cmd (mock/stub
                               (fn [command params]
                                 (case command
                                   :create-export-binfile-job
                                   (do
                                     (swap! requests conj (get-in params [:params :file-ids]))
                                     (rx/observe-on :async
                                                    (if (= 1 (count @requests)) create-a create-b)))
                                   :cancel-job
                                   (do (swap! cancelled conj (:id params)) (rx/of nil))
                                   (throw (ex-info "Unexpected RPC" {:command command})))))
                         :watch (fn [_ id]
                                  (swap! watches conj id)
                                  (rx/observe-on :async (if (= id job-a) watch-a watch-b))))]
    (await
     (with-dialog
       ::exports/export-files #js {:files files} mocks
       (^:async fn [container window hidden]
         (await (async/wait-for #(= 1 (count @requests)) "first creation"))
         (rx/push! create-a {:id job-a})
         (rx/end! create-a)
         (await (async/wait-for #(= [job-a] @watches) "first watch"))
         (rx/push! watch-a {:status "completed" :result {:resource-uri "first-uri" :size 10}})
         (rx/end! watch-a)
         (await (async/wait-for #(= [["First" "first-uri"]] @downloads) "first download"))
         (await (async/wait-for #(= 2 (count @requests)) "second creation"))
         (rx/push! create-b {:id job-b})
         (rx/end! create-b)
         (await (async/wait-for #(= [job-a job-b] @watches) "second watch"))
         (await (async/wait-for #(not (.-disabled (get-button container "files-export-modal.cancel-export")))
                                "second creation settles"))
         (press-escape window)
         (await (async/wait-for #(some? (get-button container "files-export-modal.done"))
                                "export cancelled"))
         (t/is (= [job-b] @cancelled))
         (t/is (zero? @hidden))
         (t/is (.includes (.-textContent (get-export-row container "First"))
                          "files-export-modal.status.exported"))
         (t/is (.includes (.-textContent (get-export-row container "Second"))
                          "jobs.export-cancelled"))
         (t/is (.includes (.-textContent (get-export-row container "Third"))
                          "jobs.export-cancelled"))
         (rx/push! watch-b {:status "completed" :result {:resource-uri "late" :size 10}})
         (rx/end! watch-b)
         (await (async/settle))
         (t/is (= (mapv (comp hash-set :id) (take 2 files)) @requests))
         (t/is (= [["First" "first-uri"]] @downloads))
         (.click (get-button container "files-export-modal.done"))
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (= [job-b] @cancelled))
         (t/is (= [["First" "first-uri"]] @downloads)))))))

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
         (.click (get-button container "labels.cancel"))
         (.click (.querySelector container "button[aria-labelledby]"))
         (press-escape window)
         (await (async/settle))
         (t/is (zero? @hidden))
         (t/is (empty? @cancelled))
         (t/is (= #{id-a} @(:creates-started mocks)))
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

(defn- ^:async check-import-multiple-jobs-control
  [control]
  (let [upload-a  (rx/subject)
        upload-b  (rx/subject)
        create-a  (rx/subject)
        create-b  (rx/subject)
        watch     (rx/subject)
        id-a      (random-uuid)
        id-b      (random-uuid)
        job-a     (random-uuid)
        job-b     (random-uuid)
        cancelled (atom [])
        mocks     (get-import-package-mocks {"a" upload-a "b" upload-b}
                                            {id-a create-a id-b create-b}
                                            watch cancelled)]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid)
                    :entries [(get-import-entry "a") (get-import-entry "b")]}
       mocks
       (^:async fn [container _ hidden]
         (await (start-import container))
         (await (async/wait-for #(= #{"a" "b"} @(:uploads-started mocks)) "uploads start"))
         (rx/push! upload-a {:session-id id-a})
         (rx/push! upload-b {:session-id id-b})
         (await (async/wait-for #(= #{id-a id-b} @(:creates-started mocks)) "creations start"))
         (rx/push! create-a {:id job-a})
         (rx/push! create-b {:id job-b})
         (await (async/wait-for #(and (= #{job-a job-b} @(:watches-started mocks))
                                      (not (.-disabled (get-button container "labels.cancel"))))
                                "jobs are cancellable"))
         (.click (if (= control :cancel)
                   (get-button container "labels.cancel")
                   (.querySelector container "button[aria-labelledby]")))
         (await (async/wait-for #(= 2 (count @cancelled)) "both jobs cancelled"))
         (t/is (= #{job-a job-b} (set @cancelled)))
         (t/is (= 1 @hidden))
         (rx/push! watch {:status "completed" :result {}})
         (await (async/settle))
         (t/is (= 2 (count @cancelled)))
         (t/is (= 1 @hidden)))))))

(t/deftest ^:async import-cancel-control-cancels-all-jobs
  (await (check-import-multiple-jobs-control :cancel)))

(t/deftest ^:async import-close-control-cancels-all-jobs
  (await (check-import-multiple-jobs-control :close)))
