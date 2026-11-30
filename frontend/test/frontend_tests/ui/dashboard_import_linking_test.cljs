;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dashboard-import-linking-test
  "The links the import wizard creates for a file of the package whose
  library the auto-link could not resolve. The resolution map comes from the
  job result, so the type of its keys is not something the wizard can rely
  on: the file id of a link must come from the entry and never from the key
  of the map."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.common.uuid :as uuid]
   [app.main.data.imports :as imp]
   [app.main.data.jobs :as jobs]
   [app.main.data.modal :as modal]
   [app.main.store :as st]
   [app.main.ui.dashboard.import :as import]
   [app.main.ui.hooks :as hooks]
   [app.main.ui.modal :as ui-modal]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(def ^:private pending-library-links
  @#'import/pending-library-links)

(defn- pending-entry
  "One library of the package the user has to resolve, with a candidate."
  [library-id]
  {:id         library-id
   :name       "Tokens"
   :candidates [{:id           (uuid/next)
                 :name         "Tokens"
                 :project-id   (uuid/next)
                 :project-name "Design system"}]})

(defn- file-resolution
  "One file of a resolution, with a single library pending resolution."
  [file-id library-id]
  {:id      file-id
   :name    "card.penpot"
   :done    []
   :pending [(pending-entry library-id)]})

(t/deftest the-file-id-of-a-link-comes-from-the-entry-and-not-from-the-key
  (let [file-id (uuid/next)
        old-lib (uuid/next)
        new-lib (uuid/next)
        ;; the shape a result without a declared schema has: the key of the
        ;; map is a keyword and the entry carries the same id as text
        resolution {(keyword (str file-id)) (file-resolution (str file-id) (str old-lib))}
        selection  {(str file-id) {(str old-lib) (str new-lib)}}]

    (t/is (= [{:file-id (str file-id) :library-id (str new-lib)}]
             (pending-library-links resolution selection)))))

(t/deftest the-links-are-the-same-with-a-typed-resolution
  (let [file-id (uuid/next)
        old-lib (uuid/next)
        new-lib (uuid/next)
        resolution {file-id (file-resolution file-id old-lib)}
        selection  {file-id {old-lib new-lib}}]

    (t/is (= [{:file-id file-id :library-id new-lib}]
             (pending-library-links resolution selection)))))

(t/deftest a-file-with-several-pending-libraries-creates-one-link-each
  (let [file-id (uuid/next)
        lib-a   (uuid/next)
        lib-b   (uuid/next)
        new-a   (uuid/next)
        new-b   (uuid/next)
        resolution {file-id {:id      file-id
                             :name    "card.penpot"
                             :done    []
                             :pending [(pending-entry lib-a)
                                       (pending-entry lib-b)]}}
        selection  {file-id {lib-a new-a
                             lib-b new-b}}]

    (t/testing "both entries the user resolved become a link"
      (t/is (= #{{:file-id file-id :library-id new-a}
                 {:file-id file-id :library-id new-b}}
               (set (pending-library-links resolution selection)))))))

(t/deftest a-partial-selection-creates-only-the-chosen-link
  (let [file-id (uuid/next)
        lib-a   (uuid/next)
        lib-b   (uuid/next)
        new-a   (uuid/next)
        resolution {file-id {:id      file-id
                             :name    "card.penpot"
                             :done    []
                             :pending [(pending-entry lib-a)
                                       (pending-entry lib-b)]}}
        selection  {file-id {lib-a new-a}}]

    (t/testing "the entry with no candidate chosen emits nothing"
      (t/is (= [{:file-id file-id :library-id new-a}]
               (pending-library-links resolution selection))))))

(t/deftest a-done-entry-creates-no-link
  (let [file-id (uuid/next)
        library (uuid/next)]

    (t/testing "a file whose libraries were auto-linked has nothing to emit"
      (t/is (= [] (pending-library-links
                   {file-id {:id      file-id
                             :name    "card.penpot"
                             :done    [{:id        library
                                        :name      "Tokens"
                                        :linked-to library}]
                             :pending []}}
                   {file-id {library (uuid/next)}}))))))

(t/deftest pending-entries-without-a-selection-create-no-link
  (let [file-id (uuid/next)
        old-lib (uuid/next)]

    (t/testing "an entry the user skipped creates nothing"
      (t/is (= [] (pending-library-links
                   {file-id (file-resolution file-id old-lib)}
                   {file-id {}}))))

    (t/testing "a file with nothing pending creates nothing"
      (t/is (= [] (pending-library-links
                   {file-id {:id      file-id
                             :name    "card.penpot"
                             :done    []
                             :pending []}}
                   {file-id {old-lib (uuid/next)}}))))

    (t/testing "an empty resolution creates nothing"
      (t/is (= [] (pending-library-links {} {}))))))

(defn- get-button
  [container label]
  (some #(when (= label (.-textContent ^js %)) %)
        (array-seq (.querySelectorAll container "button"))))

(defn- ^:async with-import-dialog
  [f & [activations]]
  (let [window    (.-window (JSDOM. "<!doctype html><div id=\"app\"><div id=\"root\"></div></div>"))
        document  (.-document window)
        app       (.getElementById document "app")
        container (.getElementById document "root")
        root      (rdc/createRoot container)
        prev-win  (.-window js/globalThis)
        prev-doc  (.-document js/globalThis)
        registry  @modal/components
        file-id   (uuid/next)
        entry     {:file-id file-id :name "file" :uri "blob:test" :type :binfile-v3}
        stream    (rx/subject)
        options   (atom nil)
        starts    (atom 0)
        disposed  (atom false)
        hidden    (atom [])
        cancelled (atom [])
        finished  (atom 0)]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (reset! modal/components {:import import/import-dialog})
    (try
      (await
       (mock/with-mocks*
         {dom/get-root (fn [] app)
          hooks/use-portal-container (mock/stub (fn [& _] app))
          imp/analyze (fn [_] (rx/of (assoc entry :status :success)))
          imp/import-files (fn [params]
                             (swap! starts inc)
                             (reset! options params)
                             ((:on-package params) :pending)
                             (->> stream (rx/finalize #(reset! disposed true))))
          jobs/cancel-job (fn [id] (swap! cancelled conj id))
          st/emit! (mock/stub (fn [& events] (swap! hidden into events)))}
         (try
           (rd/flushSync
            #(.render root (mf/element ui-modal/modal-wrapper*
                                       #js {:data {:type :import
                                                   :props #js {:entries [entry]
                                                               :project-id (uuid/next)
                                                               :on-finish-import (fn [] (swap! finished inc))}}})))
           (await (async/wait-for #(get-button container (tr "labels.continue"))
                                  "import ready" {:max-ticks 500}))
           (let [button (get-button container (tr "labels.continue"))]
             (rd/flushSync
              #(dotimes [index (or activations 1)]
                 (when (pos? index)
                   (t/is (identical? button (get-button container (tr "labels.continue")))))
                 (.click ^js button))))
           (await (async/wait-for #(some? @options) "import started"))
           (reset! hidden [])
           (await (f {:container container :document document :window window
                      :options options :stream stream :file-id file-id
                      :hidden hidden :cancelled cancelled :finished finished :disposed disposed
                      :starts starts}))
           (finally
             (rd/flushSync #(.unmount root))
             (await (async/settle))))))
      (finally
        (reset! modal/components registry)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)))))

(t/deftest ^:async repeated-continue-before-render-starts-only-one-import
  (await
   (with-import-dialog
     (^:async fn [{:keys [options starts cancelled document window]}]
       (let [job-id (uuid/next)]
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
       (let [job-id (uuid/next)]
         ((:on-job @options) job-id)
         ((:on-package @options) :settled)
         (rx/push! stream {:file-id file-id :status :error :error "watch failed"})
         (await (async/wait-for #(when-let [button (get-button container (tr "labels.accept"))]
                                   (not (.-disabled ^js button)))
                                "import error"))
         (rd/flushSync #(.click ^js (get-button container (tr "labels.accept"))))
         (await (async/settle))
         (t/is (= [job-id] @cancelled))
         (t/is @disposed)
         (t/is (= 1 @finished))
         (t/is (seq @hidden)))))))

(t/deftest ^:async ambiguous-creation-blocks-dismissal-until-the-warning-renders
  (await
   (with-import-dialog
     (^:async fn [{:keys [container document window options hidden cancelled]}]
       ((:on-package @options) :pending)
       ((:on-package @options) :ambiguous)
       (.dispatchEvent document (new (.-KeyboardEvent window) "keydown" #js {:key "Escape" :bubbles true}))
       (t/is (empty? @hidden))
       (await (async/wait-for #(str/includes? (.-textContent container)
                                              (tr "jobs.creation-ambiguous-warning"))
                              "ambiguous warning"))
       (t/is (.-disabled ^js (get-button container (tr "labels.cancel"))))
       (.dispatchEvent document (new (.-KeyboardEvent window) "keydown" #js {:key "Escape" :bubbles true}))
       (t/is (empty? @hidden))
       (let [job-id (uuid/next)]
         ((:on-job @options) job-id)
         ((:on-package @options) :settled)
         (.dispatchEvent document (new (.-KeyboardEvent window) "keydown" #js {:key "Escape" :bubbles true}))
         (t/is (= [job-id] @cancelled)))
       (await (async/settle))
       (t/is (seq @hidden))))))
