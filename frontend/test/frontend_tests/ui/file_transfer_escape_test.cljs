;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.file-transfer-escape-test
  (:require
   ["react-dom" :as rd]
   [app.main.data.exports.files :as exports]
   [app.main.data.imports :as imports]
   [app.main.data.jobs :as jobs]
   [app.main.data.modal :as modal]
   [app.main.data.uploads :as uploads]
   [app.main.repo :as repo]
   [app.main.store :as st]
   [app.main.ui.dashboard.import :as import-ui]
   [app.main.ui.exports.files :as export-ui]
   [app.main.ui.hooks :as hooks]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [app.util.webapi :as webapi]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.transfer-dialog :as fixture]
   [potok.v2.core :as ptk]))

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
  (let [hidden (atom 0)]
    (await
     (fixture/with-dom
       {:import import-ui/import-dialog ::exports/export-files export-ui/export-dialog}
       (^:async fn [{:keys [document app] :as context}]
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
            (await
             (fixture/with-mounted-dialog
               context type props
               (^:async fn [{:keys [container window]}]
                 (await (f container window hidden))))))))))))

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

(defn- get-export-file
  [name]
  {:id (random-uuid) :name name :project-id (random-uuid) :is-shared false})

(defn- ^:async with-export-dialog
  [files create watch calls f]
  (await
   (fixture/with-dom
     {::exports/export-files export-ui/export-dialog}
     (^:async fn [{:keys [document app] :as context}]
       (await
        (mock/with-mocks*
          {globals/document document
           dom/get-root (fn [] app)
           i18n/tr (fn ([key] key) ([key & _] key))
           st/emit! (fn
                      ([] nil)
                      ([event] (swap! calls conj (ptk/type event)))
                      ([event & events] (swap! calls into (map ptk/type (cons event events)))))
           repo/cmd! (mock/stub (fn [cmd params]
                                  (swap! calls conj [cmd params])
                                  (case cmd
                                    :create-export-binfile-job create
                                    :cancel-job (rx/of nil))))
           jobs/watch-job (fn [_ _] watch)}
          (await
           (fixture/with-mounted-dialog
             context ::exports/export-files #js {:files files}
             (^:async fn [{:keys [container window]}]
               (await (f container window)))))))))))

(t/deftest ^:async watch-failure-keeps-the-known-job-for-close
  (let [create (rx/subject) watch (rx/subject) calls (atom []) job-id (random-uuid)]
    (await
     (with-export-dialog
       [(get-export-file "Watch failure")] create watch calls
       (^:async fn [container window]
         (rx/push! create {:id job-id})
         (rx/error! watch (ex-info "Disconnected" {}))
         (await (async/wait-for #(some? (get-button container "files-export-modal.done")) "failed row"))
         (press-escape window)
         (await (async/settle))
         (t/is (some #{[:cancel-job {:id job-id}]} @calls)))))))

(t/deftest ^:async warning-must-render-before-close
  (let [create (rx/subject) calls (atom [])]
    (await
     (with-export-dialog
       [(get-export-file "Lost response")] create (rx/subject) calls
       (^:async fn [container window]
         (rx/error! create (ex-info "Lost response" {}))
         (press-escape window)
         (t/is (not-any? #{::modal/hide-modal} @calls))
         (await (async/wait-for #(.includes (.-textContent container) "jobs.creation-ambiguous-warning")
                                "warning is rendered"))
         (press-escape window)
         (await (async/settle))
         (t/is (some #{::modal/hide-modal} @calls)))))))

(t/deftest ^:async unresolved-creation-warns-before-allowing-close
  (let [create (rx/subject) calls (atom [])]
    (await
     (with-export-dialog
       [(get-export-file "Pending")] create (rx/subject) calls
       (^:async fn [container window]
         (press-escape window)
         (press-escape window)
         (t/is (not-any? #{::modal/hide-modal} @calls))
         (await (async/wait-for #(.includes (.-textContent container) "jobs.creation-ambiguous-warning")
                                "warning is rendered"))
         (press-escape window)
         (await (async/settle))
         (t/is (= 1 (count (filter #{::modal/hide-modal} @calls)))))))))

(t/deftest ^:async definitive-creation-rejection-does-not-show-a-warning
  (let [create (rx/subject) calls (atom [])]
    (await
     (with-export-dialog
       [(get-export-file "Rejected")] create (rx/subject) calls
       (^:async fn [container window]
         (rx/error! create (ex-info "Invalid" {:type :validation :code :params-validation}))
         (await (async/wait-for #(some? (get-button container "files-export-modal.done")) "rejection settles"))
         (t/is (not (.includes (.-textContent container) "jobs.creation-ambiguous-warning")))
         (press-escape window)
         (await (async/settle))
         (t/is (some #{::modal/hide-modal} @calls)))))))

(t/deftest ^:async unmount-cancels-a-known-job-and-ignores-late-outcomes
  (let [create (rx/subject) watch (rx/subject) calls (atom []) job-id (random-uuid)]
    (await
     (with-export-dialog
       [(get-export-file "Unmount")] create watch calls
       (^:async fn [container _]
         (rx/push! create {:id job-id})
         (await (async/settle))
         (.unmountDialog ^js container)
         (rx/push! watch {:status "completed" :result {:resource-uri "late"}})
         (await (async/settle))
         (t/is (= 1 (count (filter #{[:cancel-job {:id job-id}]} @calls))))
         (t/is (not-any? #{::modal/hide-modal} @calls)))))))

(t/deftest ^:async continue-cannot-start-the-same-export-twice
  (let [create (rx/subject) calls (atom [])]
    (await
     (with-export-dialog
       [(assoc (get-export-file "Libraries") :has-libraries true)] create (rx/subject) calls
       (^:async fn [container _]
         (let [button (get-button container "labels.continue")]
           (.click button)
           (.click button)
           (await (async/settle))
           (t/is (= 1 (count (filter #(and (vector? %) (= :create-export-binfile-job (first %)))
                                     @calls))))))))))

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
         (rx/push! create {:id job-id})
         (await (async/wait-for #(some? (get-button container "files-export-modal.cancel-export"))
                                "job creation settles"))
         (await (async/settle))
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

(t/deftest ^:async import-escape-cancels-during-upload
  (let [create    (rx/subject)
        upload    (rx/subject)
        watch     (rx/subject)
        cancelled (atom [])
        downloads (atom [])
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
         (t/is (not (.-disabled (get-button container "labels.cancel"))))
         (press-escape window)
         (await (async/settle))
         (t/is (= 1 @hidden))
         (rx/push! upload {:session-id (random-uuid)})
         (await (async/settle))
         (t/is (empty? @(:requests mocks)))
         (t/is (empty? @cancelled))
         (rx/push! watch {:status "completed" :result {}})
         (await (async/settle))
         (t/is (= 1 @hidden)))))))

(t/deftest ^:async import-unresolved-creation-warns-before-close
  (let [create (rx/subject)
        cancelled (atom [])
        mocks (get-mocks create (rx/subject) cancelled (atom []))
        entry {:file-id (random-uuid) :name "Example.penpot" :uri "blob:example"
               :blob #js {} :size 10 :type :binfile-v1 :status :success}]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid) :entries [entry]} mocks
       (^:async fn [container window hidden]
         (await (async/wait-for #(some? (get-button container "labels.continue"))
                                "analysis completes" {:max-ticks 1000}))
         (rd/flushSync #(.click (get-button container "labels.continue")))
         (await (async/wait-for #(= 1 (count @(:requests mocks))) "creation starts"))
         (press-escape window)
         (press-escape window)
         (t/is (zero? @hidden))
         (await (async/wait-for #(.includes (.-textContent container) "jobs.creation-ambiguous-warning")
                                "warning is rendered"))
         (press-escape window)
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (empty? @cancelled)))))))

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
         (rx/push! create {:id job-id})
         (await (async/settle))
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

(defn- ^:async check-pending-control
  [type control]
  (let [create (rx/subject)
        cancelled (atom [])
        export? (= type ::exports/export-files)
        props (if export?
                #js {:files [{:id (random-uuid) :name "Pending"
                              :project-id (random-uuid) :is-shared false}]}
                #js {:project-id (random-uuid) :entries [(get-import-entry "pending")]})
        label (if export? "files-export-modal.cancel-export" "labels.cancel")
        mocks (get-mocks create (rx/subject) cancelled (atom []))]
    (await
     (with-dialog
       type props mocks
       (^:async fn [container _ hidden]
         (when-not export? (await (start-import container)))
         (await (async/wait-for #(and (= 1 (count @(:requests mocks)))
                                      (some? (get-button container label)))
                                "creation starts"))
         (let [button (if (= control :cancel)
                        (get-button container label)
                        (.querySelector container "button[aria-labelledby]"))]
           (.click button)
           (.click button)
           (t/is (zero? @hidden))
           (await (async/wait-for #(.includes (.-textContent container) "jobs.creation-ambiguous-warning")
                                  "warning appears"))
           (.click button)
           (await (async/settle))
           (t/is (= 1 @hidden))
           (t/is (empty? @cancelled))))))))

(t/deftest ^:async export-pending-cancel (await (check-pending-control ::exports/export-files :cancel)))
(t/deftest ^:async export-pending-close (await (check-pending-control ::exports/export-files :close)))
(t/deftest ^:async import-pending-cancel (await (check-pending-control :import :cancel)))
(t/deftest ^:async import-pending-close (await (check-pending-control :import :close)))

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
                                      (some? (get-button container label)))
                                "creation pending"))
         (rx/push! create {:id job-id})
         (await (async/wait-for #(= [job-id] @cancelled) "pre-render cancellation"))
         (t/is (= [[job-id false]] @boundary))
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

(t/deftest ^:async import-cancels-known-job-while-another-package-uploads
  (let [upload-a (rx/subject)
        upload-b (rx/subject)
        create-a (rx/subject)
        create-b (rx/subject)
        watch    (rx/subject)
        id-a     (random-uuid)
        id-b     (random-uuid)
        job-a    (random-uuid)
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
         (await (async/wait-for #(not (.-disabled (get-button container "labels.cancel")))
                                "known job is cancellable"))
         (.click (get-button container "labels.cancel"))
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (= [job-a] @cancelled))
         (t/is (= #{id-a} @(:creates-started mocks)))
         (rx/push! upload-b {:session-id id-b})
         (await (async/settle))
         (t/is (= #{id-a} @(:creates-started mocks)))
         (t/is (= [job-a] @cancelled)))))))

(t/deftest ^:async import-error-does-not-enable-accept-while-another-job-runs
  (let [upload-a (rx/subject) upload-b (rx/subject)
        create-a (rx/subject) create-b (rx/subject)
        watch-a (rx/subject) watch-b (rx/subject)
        id-a (random-uuid) id-b (random-uuid)
        job-a (random-uuid) job-b (random-uuid)
        cancelled (atom [])
        mocks (assoc (get-import-package-mocks {"a" upload-a "b" upload-b}
                                               {id-a create-a id-b create-b}
                                               (rx/subject) cancelled)
                     :watch (fn [_ id] (rx/observe-on :async (if (= id job-a) watch-a watch-b))))]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid)
                    :entries [(get-import-entry "a") (get-import-entry "b")]} mocks
       (^:async fn [container _ hidden]
         (await (start-import container))
         (await (async/wait-for #(= #{"a" "b"} @(:uploads-started mocks)) "uploads start"))
         (rx/push! upload-a {:session-id id-a})
         (rx/push! upload-b {:session-id id-b})
         (await (async/wait-for #(= #{id-a id-b} @(:creates-started mocks)) "creations start"))
         (rx/push! create-a {:id job-a})
         (rx/push! create-b {:id job-b})
         (await (async/settle))
         (rx/push! watch-a {:status "failed" :error {:hint "Failed"}})
         (rx/end! watch-a)
         (await (async/settle))
         (t/is (.-disabled (get-button container "labels.accept")))
         (t/is (empty? @cancelled))
         (rx/push! watch-b {:status "completed" :result {}})
         (rx/end! watch-b)
         (await (async/wait-for #(not (.-disabled (get-button container "labels.accept"))) "both jobs finish"))
         (.click (get-button container "labels.accept"))
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (empty? @cancelled)))))))

(t/deftest ^:async import-error-keeps-controls-while-another-job-progresses
  (let [upload-a (rx/subject) upload-b (rx/subject)
        create-a (rx/subject) create-b (rx/subject)
        watch-a (rx/subject) watch-b (rx/subject)
        id-a (random-uuid) id-b (random-uuid)
        job-a (random-uuid) job-b (random-uuid)
        cancelled (atom [])
        mocks (get-import-package-mocks {"a" upload-a "b" upload-b}
                                        {id-a create-a id-b create-b}
                                        (rx/subject) cancelled)
        mocks (assoc mocks :watch
                     (fn [_ id]
                       (swap! (:watches-started mocks) conj id)
                       (rx/observe-on :async (if (= id job-a) watch-a watch-b))))]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid)
                    :entries [(get-import-entry "a") (get-import-entry "b")]} mocks
       (^:async fn [container _ hidden]
         (await (start-import container))
         (await (async/wait-for #(= #{"a" "b"} @(:uploads-started mocks)) "uploads start"))
         (rx/push! upload-a {:session-id id-a})
         (rx/push! upload-b {:session-id id-b})
         (await (async/wait-for #(= #{id-a id-b} @(:creates-started mocks)) "creations start"))
         (rx/push! create-a {:id job-a})
         (rx/push! create-b {:id job-b})
         (await (async/wait-for #(= #{job-a job-b} @(:watches-started mocks)) "watches start"))
         (rx/push! watch-b {:kind :progress
                            :payload {:stage :files :counters {:files {:current 1 :total 3}}}})
         (await (async/wait-for #(.includes (.-textContent container) "jobs.progress.stage.files 1/3")
                                "second job progresses"))
         (rx/push! watch-a {:status "failed" :error {:hint "Distinctive import failure"}})
         (rx/end! watch-a)
         (await (async/wait-for #(or (.includes (.-textContent container) "Distinctive import failure")
                                     (.includes (.-textContent container) "dashboard.import.import-error.disclaimer"))
                                "first failure renders"))
         (await (async/settle))
         (let [cancel (get-button container "labels.cancel")
               accept (get-button container "labels.accept")]
           (t/is (some? cancel))
           (t/is (and (some? cancel) (not (.-disabled cancel))))
           (t/is (some? accept))
           (t/is (and (some? accept) (.-disabled accept))))
         (t/is (zero? @hidden))
         (t/is (empty? @cancelled))
         (rx/push! watch-b {:status "completed" :result {}})
         (rx/end! watch-b)
         (await (async/wait-for #(not (.-disabled (get-button container "labels.accept"))) "both jobs finish"))
         (.click (get-button container "labels.accept"))
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (empty? @cancelled)))))))

(t/deftest ^:async import-definitive-creation-rejection-closes-without-warning
  (let [create (rx/subject)
        cancelled (atom [])
        mocks (get-mocks create (rx/subject) cancelled (atom []))]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid) :entries [(get-import-entry "rejected")]} mocks
       (^:async fn [container window hidden]
         (await (start-import container))
         (await (async/wait-for #(= 1 (count @(:requests mocks))) "creation starts"))
         (rx/error! create (ex-info "Rejected" {:type :validation :code :params-validation}))
         (await (async/wait-for #(.includes (.-textContent container) "dashboard.import.import-error.disclaimer")
                                "rejection settles"))
         (await (async/settle))
         (t/is (not (.includes (.-textContent container) "jobs.creation-ambiguous-warning")))
         (press-escape window)
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (empty? @cancelled)))))))

(t/deftest ^:async import-network-creation-error-warns-before-close
  (let [create (rx/subject)
        cancelled (atom [])
        mocks (get-mocks create (rx/subject) cancelled (atom []))]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid) :entries [(get-import-entry "network")]} mocks
       (^:async fn [container window hidden]
         (await (start-import container))
         (await (async/wait-for #(= 1 (count @(:requests mocks))) "creation starts"))
         (rx/error! create (ex-info "Network failure" {:type :network}))
         (await (async/wait-for #(.includes (.-textContent container) "jobs.creation-ambiguous-warning")
                                "ambiguous warning renders"))
         (press-escape window)
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (empty? @cancelled)))))))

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
         (press-escape window)
         (await (async/settle))
         (t/is (= 1 @hidden))
         (t/is (empty? @cancelled))
         (rx/push! create-b {:id job-b})
         (await (async/settle))
         (t/is (empty? @cancelled))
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

(defn- ^:async with-import-dialog
  [f & [activations]]
  (let [file-id   (random-uuid)
        entry     {:file-id file-id :name "file" :uri "blob:test" :type :binfile-v3}
        stream    (rx/subject)
        options   (atom nil)
        starts    (atom 0)
        disposed  (atom false)
        hidden    (atom [])
        cancelled (atom [])
        finished  (atom 0)]
    (await
     (fixture/with-dom
       {:import import-ui/import-dialog}
       (^:async fn [{:keys [app] :as context}]
         (await
          (mock/with-mocks*
            {dom/get-root (fn [] app)
             hooks/use-portal-container (mock/stub (fn [& _] app))
             imports/analyze (fn [_] (rx/of (assoc entry :status :success)))
             imports/import-files (fn [params]
                                    (swap! starts inc)
                                    (reset! options params)
                                    ((:on-package params) :pending)
                                    (->> stream (rx/finalize #(reset! disposed true))))
             jobs/cancel-job (fn [id] (swap! cancelled conj id))
             st/emit! (mock/stub (fn [& events] (swap! hidden into events)))}
            (await
             (fixture/with-mounted-dialog
               context :import #js {:entries [entry]
                                    :project-id (random-uuid)
                                    :on-finish-import (fn [] (swap! finished inc))}
               (^:async fn [{:keys [container document window]}]
                 (await (async/wait-for #(get-button container (i18n/tr "labels.continue"))
                                        "import ready" {:max-ticks 500}))
                 (let [button (get-button container (i18n/tr "labels.continue"))]
                   (rd/flushSync
                    #(dotimes [index (or activations 1)]
                       (when (pos? index)
                         (t/is (identical? button (get-button container (i18n/tr "labels.continue")))))
                       (.click ^js button))))
                 (await (async/wait-for #(some? @options) "import started"))
                 (reset! hidden [])
                 (await (f {:container container :document document :window window
                            :options options :stream stream :file-id file-id
                            :hidden hidden :cancelled cancelled :finished finished :disposed disposed
                            :starts starts}))))))))))))

(t/deftest ^:async repeated-continue-before-render-starts-only-one-import
  (await
   (with-import-dialog
     (^:async fn [{:keys [options starts cancelled document window]}]
       (let [job-id (random-uuid)]
         (t/is (= 1 @starts))
         ((:on-job @options) job-id)
         ((:on-package @options) :settled)
         (.dispatchEvent document (new (.-KeyboardEvent window) "keydown" #js {:key "Escape" :bubbles true}))
         (await (async/settle))
         (t/is (= [job-id] @cancelled))))
     2)))

(t/deftest ^:async accepting-a-watch-failure-cancels-the-known-job
  (await
   (with-import-dialog
     (^:async fn [{:keys [container options stream file-id hidden cancelled finished disposed]}]
       (let [job-id (random-uuid)]
         ((:on-job @options) job-id)
         ((:on-package @options) :settled)
         (rx/push! stream {:file-id file-id :status :error :error "watch failed"})
         (await (async/wait-for #(when-let [button (get-button container (i18n/tr "labels.accept"))]
                                   (not (.-disabled ^js button)))
                                "import error"))
         (rd/flushSync #(.click ^js (get-button container (i18n/tr "labels.accept"))))
         (await (async/settle))
         (t/is (= [job-id] @cancelled))
         (t/is @disposed)
         (t/is (= 1 @finished))
         (t/is (seq @hidden)))))))

(t/deftest ^:async unmount-stops-the-import-and-ignores-late-callbacks
  (await
   (with-import-dialog
     (^:async fn [{:keys [container options stream file-id cancelled disposed]}]
       (let [job-id (random-uuid)
             late-id (random-uuid)]
         ((:on-job @options) job-id)
         ((:on-package @options) :settled)
         (.unmountDialog ^js container)
         ((:on-job @options) late-id)
         (rx/push! stream {:file-id file-id :status :finish})
         (await (async/settle))
         (t/is @disposed)
         (t/is (= [job-id] @cancelled)))))))

(t/deftest ^:async ambiguous-creation-blocks-dismissal-until-the-warning-renders
  (await
   (with-import-dialog
     (^:async fn [{:keys [container document window options hidden cancelled]}]
       ((:on-package @options) :pending)
       ((:on-package @options) :ambiguous)
       (.dispatchEvent document (new (.-KeyboardEvent window) "keydown" #js {:key "Escape" :bubbles true}))
       (t/is (empty? @hidden))
       (await (async/wait-for #(str/includes? (.-textContent container)
                                              (i18n/tr "jobs.creation-ambiguous-warning"))
                              "ambiguous warning"))
       (t/is (not (.-disabled ^js (get-button container (i18n/tr "labels.cancel")))))
       (.dispatchEvent document (new (.-KeyboardEvent window) "keydown" #js {:key "Escape" :bubbles true}))
       (t/is (seq @hidden))
       (let [job-id (random-uuid)]
         ((:on-job @options) job-id)
         ((:on-package @options) :settled)
         (.dispatchEvent document (new (.-KeyboardEvent window) "keydown" #js {:key "Escape" :bubbles true}))
         (t/is (empty? @cancelled)))
       (await (async/settle))
       (t/is (seq @hidden))))))

(defn- ^:async import-with-a-broken-file
  "Import a valid file and one that fails its analysis, whose results
  arrive in the order of `results`, up to the outcome of the import."
  [results f]
  (let [job-id   (random-uuid)
        good     (get-import-entry "good")
        broken   {:name "broken.penpot" :uri "blob:broken" :size 10
                  :status :error :error "cannot be read"}
        analyzed (mapv {:good good :broken broken} results)
        dropped  [(select-keys good [:name :uri :blob :size])
                  (select-keys broken [:name :uri :size])]
        mocks    (assoc (get-mocks (rx/of {:id job-id})
                                   (rx/of {:status "completed" :result {}})
                                   (atom []) (atom []))
                        :analyze (fn [_] (rx/from analyzed)))]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid) :entries dropped} mocks
       (^:async fn [container _ _]
         (await (async/wait-for #(some? (get-button container "labels.continue"))
                                "the valid file can be imported" {:max-ticks 1000}))
         (t/is (.includes (.-textContent container) "cannot be read"))
         (t/is (.includes (.-textContent container) "dashboard.import.import-error.message2")
               "the dialog says that the broken file is left out")
         (t/is (nil? (.querySelector container "[aria-label='labels.delete']"))
               "the only file to import cannot be removed")
         (rd/flushSync #(.click (get-button container "labels.continue")))
         (await (async/wait-for #(.includes (.-textContent container) "dashboard.import.import-message")
                                "the import reaches its outcome" {:max-ticks 1000}))
         (f container mocks))))))

(t/deftest ^:async import-goes-on-when-the-broken-file-fails-first
  (await
   (import-with-a-broken-file
    [:broken :good]
    (fn [container mocks]
      (t/is (= 1 (count @(:requests mocks))))
      (t/is (.includes (.-textContent container) "cannot be read"))))))

(t/deftest ^:async import-goes-on-when-the-broken-file-fails-last
  (await
   (import-with-a-broken-file
    [:good :broken]
    (fn [container mocks]
      (t/is (= 1 (count @(:requests mocks))))
      (t/is (.includes (.-textContent container) "cannot be read"))))))

(t/deftest ^:async import-without-broken-files-shows-no-notice-about-them
  (let [entry (get-import-entry "good")
        mocks (assoc (get-mocks (rx/empty) (rx/empty) (atom []) (atom []))
                     :analyze (fn [_] (rx/of entry)))]
    (await
     (with-dialog
       :import #js {:project-id (random-uuid)
                    :entries [(select-keys entry [:name :uri :blob :size])]} mocks
       (^:async fn [container _ _]
         (await (async/wait-for #(some? (get-button container "labels.continue"))
                                "the file can be imported" {:max-ticks 1000}))
         (t/is (not (.includes (.-textContent container)
                               "dashboard.import.import-error.message2"))))))))
