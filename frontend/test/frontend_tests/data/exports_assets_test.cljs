;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.exports-assets-test
  "The assets export: one job per server run (its milestones into the
  widget, the artifact of the completed row as the download, the cancel
  from the widget) and the client-side WASM render that never leaves the
  browser."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.exports.assets :as de]
   [app.main.data.exports.wasm :as wasm.exports]
   [app.main.data.jobs :as dj]
   [app.main.data.persistence :as dwp]
   [app.main.errors :as errors]
   [app.main.repo :as repo]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.render-wasm.api :as wasm.api]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.events :as the]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private export {:id (uuid/next)
                       :object-id (uuid/next)
                       :type :png
                       :suffix ""
                       :scale 1})

(defn- export-with-name
  [name]
  (merge export {:name name}))

(defn- test-state
  ([] (test-state nil))
  ([export-state]
   (cond-> {:profile-id (:id export)
            :ws-conn nil}
     (some? export-state)
     (assoc :export export-state))))

(defn- wasm-state
  []
  (assoc (test-state) :features #{"render-wasm/v1"}))

(defn- export-store
  "A store for the export tests that records store errors in `store-errors`."
  [state store-errors]
  (ptk/store {:state state :on-error #(swap! store-errors conj %)}))

(defn- unsaved-state
  "Test state whose save queue still holds a change of `file-id`."
  [file-id]
  (let [commit-id (uuid/next)]
    (assoc (test-state)
           :persistence {:queue (conj #queue [] commit-id)
                         :index {commit-id {:id commit-id :file-id file-id}}})))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; THE JOB FLOW
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private fake-job
  "What the creation of the job answers: enough to follow it."
  {:id (uuid/next) :status "queued" :name "export-assets"})

(defn- milestone
  [stage current total counter-kind]
  {:kind :progress
   :payload {:stage stage
             :counters {counter-kind {:current current :total total}}}})

(defn- fake-watch
  "The channel of the job, as a stream of emissions the flow reads."
  [emissions]
  (apply rx/concat (map rx/of emissions)))

(defn- completed-emission
  [result]
  {:status "completed" :result result})

(t/deftest normalize-export-preserves-existing-name
  (t/is (= (export-with-name "Layer 1")
           (de/normalize-export (export-with-name "Layer 1")))))

(t/deftest normalize-export-replaces-nil-name-with-object-id
  (t/is (= (export-with-name (str (:object-id export)))
           (de/normalize-export (assoc export :name nil)))))

(t/deftest normalize-export-replaces-empty-name-with-object-id
  (t/is (= (export-with-name (str (:object-id export)))
           (de/normalize-export (assoc export :name "")))))

(t/deftest initialize-export-status-shows-a-fresh-job-as-queued
  ;; the creation answers the row status ("pending"): nobody works on
  ;; the job yet, so the widget names it queued until the first
  ;; milestone moves it to running
  (let [state (ptk/update (#'de/initialize-export-status
                           [export] nil {:id (uuid/next) :status "pending"})
                          {})]
    (t/is (= "queued" (get-in state [:export :status])))
    (t/is (true? (get-in state [:export :in-progress])))
    (t/is (= 0 (get-in state [:export :progress])))))

(t/deftest add-milestone-without-figures-keeps-the-figures
  ;; the first breath of the worker (:preparing) carries no counters:
  ;; it moves the widget to running without blanking the figures
  (let [before {:export {:in-progress true :status "queued"
                         :progress 2 :total 5}}
        after  (ptk/update (#'de/add-milestone {:stage :preparing :counters {}})
                           before)]
    (t/is (= "running" (get-in after [:export :status])))
    (t/is (= 2 (get-in after [:export :progress])))
    (t/is (= 5 (get-in after [:export :total])))))

(t/deftest add-milestone-while-cancelling-keeps-cancelling
  ;; A late beat that lands while the widget settles a cancel never
  ;; flips it back to running (cancelling -> running flicker).
  (let [before {:export {:in-progress true :status "cancelling"
                         :progress 1 :total 2}}
        after  (ptk/update (#'de/add-milestone {:stage :rendering
                                                :counters {:objects {:current 2
                                                                     :total 2}}})
                           before)]
    (t/is (= "cancelling" (get-in after [:export :status])))
    (t/is (= 1 (get-in after [:export :progress])))))

(t/deftest add-outcome-failed-without-error-after-cancel-settles-cancelled
  ;; The backend reports a cancelled job as "failed" with no error
  ;; (shared user-status): while the widget settles a cancel, that
  ;; outcome is the cancel landing, not an error.
  (let [before {:export {:in-progress true :status "cancelling"}}
        after  (ptk/update (#'de/add-outcome {:status "failed"}) before)]
    (t/is (= "cancelled" (get-in after [:export :status])))
    (t/is (false? (get-in after [:export :in-progress])))))

(t/deftest add-outcome-failed-with-error-stays-error
  (let [before {:export {:in-progress true :status "running"}}
        after  (ptk/update (#'de/add-outcome {:status "failed"
                                              :error {:hint "boom" :code :boom}})
                           before)]
    (t/is (= "error" (get-in after [:export :status])))
    (t/is (= "boom" (get-in after [:export :error])))))

(t/deftest request-simple-export-runs-one-assets-job
  (t/async done
    (let [export    (export-with-name "")
          observed  (atom nil)
          downloaded (atom nil)]
      (mock/with-mocks
        {repo/cmd! (mock/stub (fn [cmd params]
                                (reset! observed {:cmd cmd :params (:params params)})
                                (rx/of fake-job)))
         dj/watch-job (mock/stub (fn [_ _]
                                   (fake-watch
                                    [(milestone :rendering 1 1 :objects)
                                     (milestone :packaging 1 1 :objects)
                                     (completed-emission {:resource-uri "https://resources/uri"
                                                          :filename "export.png"
                                                          :mtype "image/png"})])))
         dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/of ::force-persisted)))
         dom/trigger-download-uri (mock/stub (fn [filename mtype uri]
                                               (when filename
                                                 (reset! downloaded
                                                         {:filename filename :mtype mtype :uri uri}))))
         st/ongoing-tasks (atom #{})}
        (fn [done']
          (let [completed (fn [state]
                            (t/testing "the creation froze the normalized export"
                              (t/is (= :create-export-assets-job (:cmd @observed)))
                              (t/is (= [(export-with-name (str (:object-id export)))]
                                       (get-in @observed [:params :exports]))))

                            (t/is (= 1 (get-in state [:export :progress])))

                            (t/testing "the widget settled the completed job"
                              (t/is (false? (get-in state [:export :in-progress])))
                              (t/is (= "ended" (get-in state [:export :status])))
                              (t/is (= 1 (get-in state [:export :total]))))

                            (t/testing "the artifact of the row is the download"
                              (t/is (= {:filename "export.png"
                                        :mtype "image/png"
                                        :uri "https://resources/uri"}
                                       @downloaded))))]
            (ptk/emit! (the/prepare-store (test-state) done' completed)
                       (de/request-simple-export {:export export})
                       :the/end)))
        done))))

(t/deftest request-simple-export-reads-the-pages-of-a-frame-export
  ;; A frame export is fully typed (`:type :pdf`, as the frames dialog
  ;; builds it), and its milestones count pages, not objects.
  (t/async done
    (let [frame        {:id (uuid/next)
                        :object-id (uuid/next)
                        :type :pdf
                        :suffix ""
                        :scale 1
                        :name "Frame 1"}
          downloaded  (atom nil)]
      (mock/with-mocks
        {repo/cmd! (mock/stub (fn [_ _] (rx/of fake-job)))
         dj/watch-job (mock/stub (fn [_ _]
                                   (fake-watch
                                    [(milestone :rendering 1 2 :pages)
                                     (milestone :packaging 2 2 :pages)
                                     (completed-emission {:resource-uri "https://resources/uri"
                                                          :filename "file.pdf"
                                                          :mtype "application/pdf"})])))
         dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/of ::force-persisted)))
         dom/trigger-download-uri (mock/stub (fn [filename _mtype _uri]
                                               (reset! downloaded filename)))
         st/ongoing-tasks (atom #{})}
        (fn [done']
          (let [completed (fn [state]
                            (t/is (= 2 (get-in state [:export :progress])))
                            (t/is (= 2 (get-in state [:export :total])))
                            (t/is (= "file.pdf" @downloaded)))]
            (ptk/emit! (the/prepare-store (test-state) done' completed)
                       (de/request-simple-export {:export frame})
                       :the/end)))
        done))))

(t/deftest request-multiple-export-freezes-the-run-of-many
  (t/async done
    (let [items    [(assoc export :name "" :enabled true)]
          observed (atom nil)]
      (mock/with-mocks
        {repo/cmd! (mock/stub (fn [cmd params]
                                (reset! observed {:cmd cmd :params (:params params)})
                                (rx/of fake-job)))
         dj/watch-job (mock/stub (fn [_ _]
                                   (fake-watch
                                    [(milestone :rendering 1 1 :objects)
                                     (completed-emission {:resource-uri "https://resources/uri"
                                                          :filename "export.zip"
                                                          :mtype "application/zip"})])))
         dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/of ::force-persisted)))
         dom/trigger-download-uri (mock/stub (fn [& _] nil))
         st/ongoing-tasks (atom #{})}
        (fn [done']
          (let [completed (fn [state]
                            (t/testing "the creation froze the multiple run"
                              (t/is (= true (get-in @observed [:params :force-multiple]))))
                            (t/testing "the widget followed the job"
                              (t/is (false? (get-in state [:export :in-progress])))
                              (t/is (= "ended" (get-in state [:export :status])))))]
            (ptk/emit! (the/prepare-store (test-state) done' completed)
                       (de/request-multiple-export {:exports items})
                       :the/end)))
        done))))

(t/deftest request-multiple-export-declares-the-frames-kind
  ;; A frames run names its kind up front: the dialog freezes fully
  ;; typed pages plus `:kind :frames`, so the worker joins them into
  ;; one pdf instead of inferring it from missing keys.
  (t/async done
    (let [items    [{:page-id   (uuid/next)
                     :file-id   (uuid/next)
                     :object-id (uuid/next)
                     :name      "page"
                     :type      :pdf
                     :scale     1
                     :suffix    ""}]
          observed (atom nil)]
      (mock/with-mocks
        {repo/cmd! (mock/stub (fn [cmd params]
                                (reset! observed {:cmd cmd :params (:params params)})
                                (rx/of fake-job)))
         dj/watch-job (mock/stub (fn [_ _]
                                   (fake-watch
                                    [(milestone :rendering 1 1 :pages)
                                     (completed-emission {:resource-uri "https://resources/uri"
                                                          :filename "file.pdf"
                                                          :mtype "application/pdf"})])))
         dom/trigger-download-uri (mock/stub (fn [& _] nil))
         st/ongoing-tasks (atom #{})}
        (fn [done']
          (let [completed (fn [state]
                            (t/testing "the creation declared the frames run"
                              (t/is (= :create-export-assets-job (:cmd @observed)))
                              (t/is (= :frames (get-in @observed [:params :kind])))
                              (t/is (= [{:page-id   (:page-id (first items))
                                         :file-id   (:file-id (first items))
                                         :object-id (:object-id (first items))
                                         :name      "page"
                                         :type      :pdf
                                         :scale     1
                                         :suffix    ""}]
                                       (get-in @observed [:params :exports]))))
                            (t/testing "the widget followed the job"
                              (t/is (false? (get-in state [:export :in-progress])))
                              (t/is (= "ended" (get-in state [:export :status])))))]
            (ptk/emit! (the/prepare-store (test-state) done' completed)
                       (de/request-multiple-export {:exports items
                                                    :cmd :export-frames
                                                    :name "the export"})
                       :the/end)))
        done))))

(t/deftest request-multiple-export-reports-the-saturation
  ;; The creation refused because the queue is full: an answer, not a
  ;; fault — the widget names it and offers the retry.
  (t/async done
    (let [items [(assoc export :name "" :enabled true)]]
      (mock/with-mocks
        {repo/cmd! (mock/stub (fn [_ _]
                                (rx/throw (ex-info "quote exceeded" {:code :max-quote-reached}))))
         dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/of ::force-persisted)))
         errors/flash (fn [& _] nil)
         st/ongoing-tasks (atom #{})}
        (fn [done']
          (let [completed (fn [state]
                            (t/testing "the widget names the exporter busy"
                              (t/is (false? (get-in state [:export :in-progress])))
                              (t/is (= :max-quote-reached (get-in state [:export :error-code])))))]
            (ptk/emit! (the/prepare-store (test-state) done' completed)
                       (de/request-multiple-export {:exports items})
                       :the/end)))
        done))))

(t/deftest cancel-export-asks-the-backend-and-settles
  (t/async done
    (let [job-id  (uuid/next)
          observed (atom nil)]
      (mock/with-mocks
        {repo/cmd! (mock/stub (fn [_ params]
                                (reset! observed params)
                                (rx/of nil)))}
        (fn [done']
          (let [completed (fn [state]
                            (t/testing "the cancel of the job the widget tracks"
                              (t/is (= {:id job-id} @observed)))
                            (t/testing "and the widget settles without waiting for the row"
                              (t/is (= "cancelled" (get-in state [:export :status])))
                              (t/is (false? (get-in state [:export :in-progress])))))]
            (ptk/emit! (the/prepare-store (test-state {:job-id job-id
                                                       :in-progress true
                                                       :status "running"})
                                          done' completed)
                       (de/cancel-export)
                       :the/end)))
        done))))

(t/deftest clear-export-state-only-clears-the-run-it-names
  ;; a delayed clear of a finished run must not wipe the next one: the
  ;; guard compares the job id the slot holds
  (let [old-id (uuid/next)
        new-id (uuid/next)
        state  {:export {:job-id old-id :in-progress false}}]
    (t/testing "a clear of the run in the slot removes it"
      (t/is (nil? (:export (ptk/update (de/clear-export-state old-id) state)))))
    (t/testing "a clear of another run leaves the slot alone"
      (let [state' (assoc-in state [:export :job-id] new-id)]
        (t/is (= new-id (get-in (ptk/update (de/clear-export-state old-id) state')
                                [:export :job-id])))))
    (t/testing "a clear of an old run leaves a pending run alone"
      (t/is (= {:export {:job-id nil}}
               (ptk/update (de/clear-export-state old-id)
                           {:export {:job-id nil}}))))))

(t/deftest ^:async server-late-events-and-finalize-do-not-affect-a-new-job
  (let [job-a      {:id (uuid/next) :status "pending"}
        job-b      {:id (uuid/next) :status "pending"}
        a          (rx/subject)
        b          (rx/subject)
        jobs       (atom [job-a job-b])
        watched    (atom [])
        downloads  (atom [])
        flashed    (atom [])
        tasks      (atom #{})
        store      (export-store (test-state) (atom []))]
    (await
     (mock/with-mocks*
       {repo/cmd! (mock/stub (fn [_ _]
                               (let [job (first @jobs)]
                                 (swap! jobs subvec 1)
                                 (rx/of job))))
        dj/watch-job (mock/stub (fn [_ id]
                                  (swap! watched conj id)
                                  (if (= id (:id job-a)) a b)))
        dj/cancel-job (mock/stub (fn [_] nil))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        dom/trigger-download-uri (mock/stub (fn [& args] (swap! downloads conj args) nil))
        errors/flash (fn [& args] (swap! flashed conj args))
        st/ongoing-tasks tasks}
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for-store store #(= (:id job-a) (get-in @store [:export :job-id])) "A starts"))
       (ptk/emit! store (de/cancel-export))
       (await (async/wait-for-store store #(= "cancelled" (get-in @store [:export :status])) "A cancels"))
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for-store store #(= (:id job-b) (get-in @store [:export :job-id])) "B starts"))
       (rx/push! a (milestone :rendering 99 100 :objects))
       (rx/push! a (completed-emission {:filename "old.png" :mtype "image/png" :resource-uri "old"}))
       (rx/push! a {:status "failed" :error {:hint "old error"}})
       (rx/push! a {:status "cancelled"})
       (rx/error! a (ex-info "old watcher failed" {:type :internal}))
       (await (async/settle))
       (t/is (= [(:id job-a) (:id job-b)] @watched))
       (t/is (= (:id job-b) (get-in @store [:export :job-id])))
       (t/is (= 0 (get-in @store [:export :progress])))
       (t/is (true? (get-in @store [:export :in-progress])))
       (t/is (contains? @tasks :export))
       (t/is (empty? @downloads))
       (t/is (empty? @flashed))
       (rx/push! b (milestone :rendering 1 1 :objects))
       (await (async/wait-for-store store #(= 1 (get-in @store [:export :progress])) "B progresses"))
       (rx/push! b (completed-emission {:filename "new.png" :mtype "image/png" :resource-uri "new"}))
       (rx/end! b)
       (await (async/wait-for #(seq @downloads) "B downloads"))
       (await (async/wait-for #(empty? @tasks) "B finishes"))
       (t/is (= [["new.png" "image/png" "new"]] @downloads))))))

(t/deftest ^:async local-late-events-and-finalize-do-not-affect-a-new-job
  (let [a         (rx/subject)
        b         (rx/subject)
        jobs      (atom [])
        downloads (atom [])
        cancels   (atom [])
        flashed   (atom [])
        tasks     (atom #{})
        store     (export-store (wasm-state) (atom []))]
    (await
     (mock/with-mocks*
       {wasm.api/export-target (mock/stub (constantly :client))
        de/collect-export-objects (mock/stub (fn [_ _] {}))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        mw/ask-many! (mock/stub (fn [msg]
                                  (swap! jobs conj (:job-id msg))
                                  (if (= 1 (count @jobs)) a b)))
        mw/emit! (mock/stub #(swap! cancels conj %))
        wapi/create-uri (mock/stub (constantly "blob:new"))
        dom/trigger-download-uri (mock/stub (fn [& args] (swap! downloads conj args) nil))
        errors/flash (fn [& args] (swap! flashed conj args))
        st/ongoing-tasks tasks}
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for #(= 1 (count @jobs)) "A starts"))
       (ptk/emit! store (de/cancel-export))
       (await (async/wait-for-store store #(= "cancelled" (get-in @store [:export :status])) "A cancels"))
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for #(= 2 (count @jobs)) "B starts"))
       (await (async/wait-for-store store #(= (second @jobs) (get-in @store [:export :job-id])) "B is active"))
       (rx/push! a {:type :progress :done 99 :total 100})
       (rx/push! a {:type :done :filename "old.png" :mtype "image/png" :blob (js/Blob.)})
       (rx/push! a {:type :error :hint "old error"})
       (rx/push! a {:type :cancelled})
       (rx/error! a (ex-info "old worker failed" {:type :internal}))
       (await (async/settle))
       (t/is (= (second @jobs) (get-in @store [:export :job-id])))
       (t/is (= 0 (get-in @store [:export :progress])))
       (t/is (contains? @tasks :export))
       (t/is (empty? @downloads))
       (t/is (empty? @flashed))
       (rx/push! b {:type :progress :done 1 :total 1})
       (await (async/wait-for-store store #(= 1 (get-in @store [:export :progress])) "B progresses"))
       (ptk/emit! store (de/cancel-export))
       (await (async/wait-for #(= 2 (count @cancels)) "B can still cancel"))
       (t/is (= (second @jobs) (:job-id (second @cancels))))
       (rx/end! b)))))

(t/deftest ^:async server-completion-before-old-watcher-error-keeps-the-new-result
  (let [job-a     {:id (uuid/next) :status "pending"}
        job-b     {:id (uuid/next) :status "pending"}
        a         (rx/subject)
        b         (rx/subject)
        jobs      (atom [job-a job-b])
        downloads (atom [])
        flashed   (atom [])
        tasks     (atom #{})
        store     (export-store (test-state) (atom []))]
    (await
     (mock/with-mocks*
       {repo/cmd! (mock/stub (fn [_ _]
                               (let [job (first @jobs)]
                                 (swap! jobs subvec 1)
                                 (rx/of job))))
        dj/watch-job (mock/stub (fn [_ id] (if (= id (:id job-a)) a b)))
        dj/cancel-job (mock/stub (fn [_] nil))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        dom/trigger-download-uri (mock/stub (fn [& args] (swap! downloads conj args) nil))
        errors/flash (fn [& args] (swap! flashed conj args))
        st/ongoing-tasks tasks}
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for-store store #(= (:id job-a) (get-in @store [:export :job-id])) "A starts"))
       (ptk/emit! store (de/cancel-export))
       (await (async/wait-for-store store #(= "cancelled" (get-in @store [:export :status])) "A cancels"))
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for-store store #(= (:id job-b) (get-in @store [:export :job-id])) "B starts"))
       (rx/push! b (completed-emission {:filename "new.png" :mtype "image/png" :resource-uri "new"}))
       (rx/end! b)
       (await (async/wait-for #(seq @downloads) "B downloads"))
       (await (async/wait-for #(empty? @tasks) "B finishes"))
       (rx/error! a (ex-info "old watcher failed" {:type :internal}))
       (await (async/settle))
       (t/is (= (:id job-b) (get-in @store [:export :job-id])))
       (t/is (= "ended" (get-in @store [:export :status])))
       (t/is (= [["new.png" "image/png" "new"]] @downloads))
       (t/is (empty? @flashed))))))

(t/deftest ^:async local-completion-before-old-worker-error-keeps-the-new-result
  (let [a         (rx/subject)
        b         (rx/subject)
        jobs      (atom [])
        downloads (atom [])
        flashed   (atom [])
        tasks     (atom #{})
        store     (export-store (wasm-state) (atom []))]
    (await
     (mock/with-mocks*
       {wasm.api/export-target (mock/stub (constantly :client))
        de/collect-export-objects (mock/stub (fn [_ _] {}))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        mw/ask-many! (mock/stub (fn [msg]
                                  (swap! jobs conj (:job-id msg))
                                  (if (= 1 (count @jobs)) a b)))
        mw/emit! (mock/stub (fn [_] nil))
        wapi/create-uri (mock/stub (constantly "blob:new"))
        dom/trigger-download-uri (mock/stub (fn [& args] (swap! downloads conj args) nil))
        errors/flash (fn [& args] (swap! flashed conj args))
        st/ongoing-tasks tasks}
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for #(= 1 (count @jobs)) "A starts"))
       (ptk/emit! store (de/cancel-export))
       (await (async/wait-for-store store #(= "cancelled" (get-in @store [:export :status])) "A cancels"))
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for-store store #(= (second @jobs) (get-in @store [:export :job-id])) "B starts"))
       (rx/push! b {:type :done :filename "new.png" :mtype "image/png" :blob (js/Blob.)})
       (await (async/wait-for #(seq @downloads) "B downloads"))
       (rx/error! a (ex-info "old worker failed" {:type :internal}))
       (await (async/settle))
       (t/is (= (second @jobs) (get-in @store [:export :job-id])))
       (t/is (= "ended" (get-in @store [:export :status])))
       (t/is (= [["new.png" "image/png" "blob:new"]] @downloads))
       (t/is (empty? @flashed))
       (t/is (contains? @tasks :export))
       (rx/end! b)
       (rx/dispose! store)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; FAILURES AND PERSISTENCE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Scenario: the creation of the job fails. Proves: the user gets a
;; toast and stays in the workspace; the failure is not raised to the
;; global error handler, which would replace the workspace with an error
;; page.
(t/deftest ^:async failed-simple-export-shows-a-toast-instead-of-raising
  (let [store-errors (atom [])
        flashed      (atom [])
        store        (export-store (test-state) store-errors)]
    (await
     (mock/with-mocks*
       {repo/cmd!                        (mock/stub (fn [_ _]
                                                      (rx/throw (ex-info "exporter failed"
                                                                         {:type :server-error
                                                                          :code :unhandled}))))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        errors/flash                     (fn [& {:keys [hint type]}]
                                           (swap! flashed conj [hint type]))
        i18n/tr                          (mock/stub #(str "translated:" %))}
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for #(seq @flashed) "the failure is shown"))
       (await (async/settle))
       (t/is (= [["translated:errors.export-failed" :unhandled]] @flashed)
             "an exporter defect reports as unhandled")
       (t/is (empty? @store-errors) "nothing reaches the global error handler")
       (t/is (false? (get-in @store [:export :in-progress]))
             "the widget settled instead of waiting forever")
       (t/is (= :unhandled (get-in @store [:export :error-code])))))))

;; Scenario: the creation of a multiple export fails. Proves: the user
;; gets a toast, and the leave-page warning the export turned on is
;; released even though no progress message will ever arrive.
(t/deftest ^:async failed-multiple-export-shows-a-toast-and-releases-the-leave-warning
  (let [store-errors (atom [])
        flashed      (atom [])
        tasks        (atom #{})
        store        (export-store (test-state) store-errors)]
    (await
     (mock/with-mocks*
       {repo/cmd!                        (mock/stub (fn [_ _]
                                                      (rx/throw (ex-info "exporter failed"
                                                                         {:type :server-error}))))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        st/ongoing-tasks                 tasks
        errors/flash                     (fn [& {:keys [hint]}] (swap! flashed conj hint))
        i18n/tr                          (mock/stub #(str "translated:" %))}
       (ptk/emit! store (de/request-multiple-export {:exports [(assoc export :enabled true)]}))
       (await (async/wait-for #(seq @flashed) "the failure is shown"))
       (await (async/wait-for #(not (contains? @tasks :export))
                              "the leave-page warning is released"))
       (t/is (= ["translated:errors.export-failed"] @flashed))
       (t/is (empty? @store-errors) "nothing reaches the global error handler")))))

(t/deftest ^:async workspace-creation-sso-delegates-and-cleans-up
  (let [organization-id (uuid/next)
        team-id         (uuid/next)
        cause           (ex-info "SSO required" {:type :authentication
                                                 :code :nitrate-sso-required
                                                 :organization-id organization-id
                                                 :team-id team-id})
        delegated       (atom [])
        flashed         (atom [])
        watched         (atom [])
        finalized       (atom false)
        tasks           (atom #{})
        store           (export-store (assoc-in (test-state) [:route :data :name] :workspace)
                                      (atom []))]
    (await
     (mock/with-mocks*
       {repo/cmd! (mock/stub (fn [_ _]
                               (->> (rx/throw cause)
                                    (rx/finalize #(reset! finalized true)))))
        dj/watch-job (mock/stub (fn [& args] (swap! watched conj args) (rx/empty)))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        errors/on-error (mock/stub #(swap! delegated conj %))
        errors/flash (fn [& args] (swap! flashed conj args))
        st/ongoing-tasks tasks}
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for #(seq @delegated) "SSO is delegated"))
       (await (async/wait-for #(and @finalized (empty? @tasks)) "the stream finishes"))
       (t/is (= [cause] @delegated))
       (t/is (= organization-id (:organization-id (ex-data (first @delegated)))))
       (t/is (= team-id (:team-id (ex-data (first @delegated)))))
       (t/is (empty? @watched))
       (t/is (empty? @flashed))
       (t/is (nil? (:export @store)))))))

(t/deftest ^:async saturated-creation-still-shows-a-toast
  (let [emitted   (atom [])
        store-errors (atom [])
        delegated (atom [])
        store     (export-store (assoc-in (test-state) [:route :data :name] :workspace)
                                store-errors)]
    (await
     (mock/with-mocks*
       {repo/cmd! (mock/stub (fn [_ _]
                               (rx/throw (ex-info "queue full"
                                                  {:type :restriction
                                                   :code :max-quote-reached}))))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        errors/on-error (mock/stub #(swap! delegated conj %))
        i18n/tr (mock/stub #(str "translated:" %))
        st/emit! (mock/stub (fn [event]
                              (when ((ptk/type? :app.main.data.notifications/show) event)
                                (swap! emitted conj event))))
        st/ongoing-tasks (atom #{})}
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for #(seq @emitted) "the saturation toast is emitted"))
       (when-let [event (first @emitted)]
         (let [notification (:notification (ptk/update event {}))]
           (t/is (= 1 (count @emitted)))
           (t/is (= :toast (:type notification)))
           (t/is (= :error (:level notification)))
           (t/is (= "translated:errors.export-failed" (:content notification)))))
       (t/is (empty? @delegated))
       (t/is (empty? @store-errors))
       (t/is (= :max-quote-reached (get-in @store [:export :error-code])))
       (t/is (false? (get-in @store [:export :in-progress])))))))

(t/deftest ^:async viewer-creation-sso-keeps-the-generic-failure
  (let [delegated (atom [])
        flashed   (atom [])
        watched   (atom [])
        finalized (atom false)
        tasks     (atom #{})
        store     (export-store (assoc-in (test-state) [:route :data :name] :viewer)
                                (atom []))]
    (await
     (mock/with-mocks*
       {repo/cmd! (mock/stub (fn [_ _]
                               (->> (rx/throw (ex-info "SSO required"
                                                       {:type :authentication
                                                        :code :nitrate-sso-required
                                                        :team-id (uuid/next)}))
                                    (rx/finalize #(reset! finalized true)))))
        dj/watch-job (mock/stub (fn [& args] (swap! watched conj args) (rx/empty)))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        errors/on-error (mock/stub #(swap! delegated conj %))
        errors/flash (fn [& args] (swap! flashed conj args))
        st/ongoing-tasks tasks}
       (ptk/emit! store (de/request-multiple-export {:exports [export]}))
       (await (async/wait-for #(seq @flashed) "the viewer shows the failure"))
       (await (async/wait-for #(and @finalized (empty? @tasks)) "the stream finishes"))
       (t/is (empty? @delegated))
       (t/is (empty? @watched))
       (t/is (= 1 (count @flashed)))
       (t/is (false? (get-in @store [:export :in-progress])))
       (t/is (= :nitrate-sso-required (get-in @store [:export :error-code])))))))

(t/deftest ^:async watcher-sso-error-does-not-trigger-creation-renewal
  (let [delegated (atom [])
        flashed   (atom [])
        watched   (atom [])
        finalized (atom #{})
        tasks     (atom #{})
        store     (export-store (assoc-in (test-state) [:route :data :name] :workspace)
                                (atom []))]
    (await
     (mock/with-mocks*
       {repo/cmd! (mock/stub (fn [_ _]
                               (->> (rx/of fake-job)
                                    (rx/finalize #(swap! finalized conj :creation)))))
        dj/watch-job (mock/stub (fn [_ id]
                                  (swap! watched conj id)
                                  (->> (rx/throw (ex-info "watch failed"
                                                          {:type :authentication
                                                           :code :nitrate-sso-required
                                                           :team-id (uuid/next)}))
                                       (rx/finalize #(swap! finalized conj :watcher)))))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        errors/on-error (mock/stub #(swap! delegated conj %))
        errors/flash (fn [& args] (swap! flashed conj args))
        st/ongoing-tasks tasks}
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for #(seq @flashed) "the watcher failure is shown"))
       (await (async/wait-for #(and (= #{:creation :watcher} @finalized) (empty? @tasks))
                              "both streams finish"))
       (t/is (= [(:id fake-job)] @watched))
       (t/is (empty? @delegated))
       (t/is (= 1 (count @flashed)))
       (t/is (= (:id fake-job) (get-in @store [:export :job-id])))
       (t/is (= "error" (get-in @store [:export :status])))
       (t/is (false? (get-in @store [:export :in-progress])))))))

(t/deftest ^:async render-route-does-not-start-interactive-sso
  (let [delegated (atom [])
        flashed   (atom [])
        store     (export-store (assoc-in (test-state) [:route :data :name] :render-sprite)
                                (atom []))]
    (await
     (mock/with-mocks*
       {repo/cmd! (mock/stub (fn [_ _]
                               (rx/throw (ex-info "SSO required"
                                                  {:type :authentication
                                                   :code :nitrate-sso-required
                                                   :team-id (uuid/next)}))))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        errors/on-error (mock/stub #(swap! delegated conj %))
        errors/flash (fn [& args] (swap! flashed conj args))
        st/ongoing-tasks (atom #{})}
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for #(seq @flashed) "the failure is shown"))
       (t/is (empty? @delegated))
       (t/is (false? (get-in @store [:export :in-progress])))))))

(t/deftest ^:async disposing-pending-creation-releases-streams
  (let [creation  (rx/subject)
        finalized (atom #{})
        tasks     (atom #{:export})
        watched   (atom [])]
    (await
     (mock/with-mocks*
       {repo/cmd! (mock/stub (fn [_ _]
                               (->> creation (rx/finalize #(swap! finalized conj :creation)))))
        dj/watch-job (mock/stub (fn [& args] (swap! watched conj args) (rx/empty)))
        st/ongoing-tasks tasks}
       (let [run-id (#'de/begin-export)
             stream (->> (#'de/export-stream nil [export] :export-shapes {:run-id run-id})
                         (rx/finalize #(swap! finalized conj :outer)))
             sub    (rx/subs! (fn [_] nil) stream)]
         (rx/dispose! sub)
         (t/is (= #{:creation :outer} @finalized))
         (t/is (empty? @watched))
         (t/is (empty? @tasks)))))))

(t/deftest ^:async disposing-pending-watcher-releases-streams
  (let [watcher   (rx/subject)
        finalized (atom #{})
        tasks     (atom #{:export})
        events    (atom [])]
    (await
     (mock/with-mocks*
       {repo/cmd! (mock/stub (fn [_ _]
                               (->> (rx/of fake-job)
                                    (rx/finalize #(swap! finalized conj :creation)))))
        dj/watch-job (mock/stub (fn [_ _]
                                  (->> watcher (rx/finalize #(swap! finalized conj :watcher)))))
        st/ongoing-tasks tasks}
       (let [run-id (#'de/begin-export)
             stream (->> (#'de/export-stream nil [export] :export-shapes {:run-id run-id})
                         (rx/finalize #(swap! finalized conj :outer)))
             sub    (rx/subs! #(swap! events conj %) stream)]
         (t/is (= 1 (count @events)))
         (rx/dispose! sub)
         (t/is (= #{:creation :watcher :outer} @finalized))
         (t/is (empty? @tasks)))))))

;; Scenario: an export starts while its file has a change not saved yet.
;; Proves: the user is warned that the export may miss it, and the export
;; runs anyway.
(t/deftest ^:async a-failed-persist-releases-the-export-flag
  ;; The persist runs before the job exists: if it fails, the flag must
  ;; not stay set, or the leave-page warning never turns off.
  (let [tasks        (atom #{})
        store-errors (atom [])
        store        (export-store (test-state) store-errors)]
    (await
     (mock/with-mocks*
       {dwp/force-persist-files-and-wait
        (mock/stub (fn [_ _] (rx/throw (ex-info "persist failed" {:type :internal}))))
        st/ongoing-tasks tasks}
       (ptk/emit! store (de/request-simple-export {:export export}))
       (await (async/wait-for #(not (contains? @tasks :export))
                              "the leave-page warning is released"))
       (t/is (empty? @tasks))))))

(t/deftest ^:async a-failed-persist-releases-the-export-flag-of-a-multiple-run
  (let [tasks        (atom #{})
        store-errors (atom [])
        store        (export-store (test-state) store-errors)]
    (await
     (mock/with-mocks*
       {dwp/force-persist-files-and-wait
        (mock/stub (fn [_ _] (rx/throw (ex-info "persist failed" {:type :internal}))))
        st/ongoing-tasks tasks}
       (ptk/emit! store (de/request-multiple-export
                         {:exports [(assoc export :enabled true)]}))
       (await (async/wait-for #(not (contains? @tasks :export))
                              "the leave-page warning is released"))
       (t/is (empty? @tasks))))))

(t/deftest ^:async export-warns-when-the-file-has-unsaved-changes
  (let [file-id    (uuid/next)
        downloaded (atom false)
        store      (export-store (unsaved-state file-id) (atom []))]
    (await
     (mock/with-mocks*
       {repo/cmd!                        (mock/stub (fn [_ _] (rx/of fake-job)))
        dj/watch-job                     (mock/stub
                                          (fn [_ _]
                                            (fake-watch
                                             [(completed-emission
                                               {:resource-uri "blob:export"
                                                :filename "export.png"
                                                :mtype "image/png"})])))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        dom/trigger-download-uri         (mock/stub (fn [& _] (reset! downloaded true)))
        i18n/tr                          (mock/stub #(str "translated:" %))}
       (ptk/emit! store (de/request-simple-export {:export (assoc export :file-id file-id)}))
       (await (async/wait-for #(true? @downloaded) "the export runs anyway"))
       (t/is (= "translated:workspace.export.unsaved-changes"
                (get-in @store [:notification :content])))
       (t/is (= :warning (get-in @store [:notification :level])))))))

;; Scenario: an export starts with every change of its file saved. Proves:
;; no warning is shown.
(t/deftest ^:async export-shows-no-warning-when-the-file-is-saved
  (let [downloaded (atom false)
        store      (export-store (test-state) (atom []))]
    (await
     (mock/with-mocks*
       {repo/cmd!                        (mock/stub (fn [_ _] (rx/of fake-job)))
        dj/watch-job                     (mock/stub
                                          (fn [_ _]
                                            (fake-watch
                                             [(completed-emission
                                               {:resource-uri "blob:export"
                                                :filename "export.png"
                                                :mtype "image/png"})])))
        dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        dom/trigger-download-uri         (mock/stub (fn [& _] (reset! downloaded true)))}
       (ptk/emit! store (de/request-simple-export {:export (assoc export :file-id (uuid/next))}))
       (await (async/wait-for #(true? @downloaded) "the export runs"))
       (await (async/settle))
       (t/is (nil? (:notification @store)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; THE CLIENT-SIDE WASM RENDER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest sanitize-filename-strips-reserved-chars-and-dedupes
  (t/is (= "a_b.png"
           (wasm.exports/sanitize-filename {:name "a/b" :suffix "" :type :png} #{})))
  (t/is (= "board-2.pdf"
           (wasm.exports/sanitize-filename {:name "board" :suffix "" :type :pdf}
                                           #{"board.pdf"}))))

;; Scenario: WASM is on and the user exports one shape. Proves: the worker
;; builds a single blob (no ZIP); the exporter is not called.
;; Stub `export-target`: without a module it is nil; routing still stays
;; local (never the server API under wasm).
(t/deftest ^:async wasm-simple-export-stays-local
  (let [cmd-calls   (atom [])
        worker-kind (atom nil)
        downloaded  (atom nil)
        store       (export-store (wasm-state) (atom []))
        page-id     (uuid/next)
        file-id     (uuid/next)
        one         (assoc export :enabled true :name "layer"
                           :page-id page-id :file-id file-id)]
    (await
     (mock/with-mocks*
       {repo/cmd!                 (mock/stub (fn [cmd params]
                                               (swap! cmd-calls conj [cmd params])
                                               (rx/throw (ex-info "exporter must not run" {}))))
        wasm.api/export-target    (mock/stub (constantly :client))
        de/collect-export-objects (mock/stub (fn [_ _] {}))
        mw/ask-many!              (mock/stub (fn [msg]
                                               (reset! worker-kind (:kind msg))
                                               (rx/of {:type :done
                                                       :filename "layer.png"
                                                       :mtype "image/png"
                                                       :blob (js/Blob.)})))
        wapi/create-uri           (mock/stub (constantly "blob:png"))
        dom/trigger-download-uri  (mock/stub (fn [filename mtype uri]
                                               (reset! downloaded [filename mtype uri])
                                               nil))
        st/ongoing-tasks          (atom #{})}
       (ptk/emit! store (de/request-simple-export {:export one}))
       (await (async/wait-for #(some? @downloaded) "the file downloads"))
       (t/is (empty? @cmd-calls) "no exporter RPC")
       (t/is (= :single @worker-kind))
       (t/is (= ["layer.png" "image/png" "blob:png"] @downloaded))))))

;; Scenario: WASM says the raster is too big for the GPU (legacy `:exporter`
;; code). Proves: still local worker download, no server RPC — CPU raster
;; runs inside the worker via `export-bytes`.
(t/deftest ^:async wasm-oversized-for-gpu-stays-local
  (let [cmd-calls   (atom [])
        worker-kind (atom nil)
        downloaded  (atom nil)
        store       (export-store (wasm-state) (atom []))
        one         (assoc export :enabled true :name "huge")]
    (await
     (mock/with-mocks*
       {repo/cmd!                 (mock/stub (fn [cmd params]
                                               (swap! cmd-calls conj [cmd params])
                                               (rx/throw (ex-info "exporter must not run" {}))))
        wasm.api/export-target    (mock/stub (constantly :exporter))
        de/collect-export-objects (mock/stub (fn [_ _] {}))
        mw/ask-many!              (mock/stub (fn [msg]
                                               (reset! worker-kind (:kind msg))
                                               (rx/of {:type :done
                                                       :filename "huge.png"
                                                       :mtype "image/png"
                                                       :blob (js/Blob.)})))
        wapi/create-uri           (mock/stub (constantly "blob:png"))
        dom/trigger-download-uri  (mock/stub (fn [filename mtype uri]
                                               (reset! downloaded [filename mtype uri])
                                               nil))
        st/ongoing-tasks          (atom #{})}
       (ptk/emit! store (de/request-simple-export {:export one}))
       (await (async/wait-for #(some? @downloaded) "the file downloads"))
       (t/is (empty? @cmd-calls) "no exporter RPC")
       (t/is (= :single @worker-kind))
       (t/is (= ["huge.png" "image/png" "blob:png"] @downloaded))))))

;; Scenario: WASM reports true `:too-large` (beyond raster limits). Proves:
;; toast and no RPC — the exporter would fail the same way.
(t/deftest ^:async wasm-true-too-large-shows-toast
  (let [cmd-calls (atom [])
        store     (export-store (wasm-state) (atom []))
        one       (assoc export :enabled true :name "impossible")]
    (await
     (mock/with-mocks*
       {repo/cmd!              (mock/stub (fn [cmd params]
                                            (swap! cmd-calls conj [cmd params])
                                            (rx/throw (ex-info "exporter must not run" {}))))
        wasm.api/export-target (mock/stub (constantly :too-large))
        i18n/tr                (mock/stub #(str "translated:" %))}
       (ptk/emit! store (de/request-simple-export {:export one}))
       (await (async/wait-for-store store #(some? (:notification @store)) "the toast shows"))
       (t/is (empty? @cmd-calls) "no exporter RPC")
       (t/is (= "translated:errors.export-too-large"
                (get-in @store [:notification :content])))
       (t/is (= :error (get-in @store [:notification :level])))))))

;; Scenario: WASM is on and the user exports several shapes. Proves: nothing
;; hits the exporter; the worker builds a ZIP and the client downloads it.
(t/deftest ^:async wasm-multiple-export-stays-local
  (let [cmd-calls  (atom [])
        worker-cmd (atom nil)
        downloaded (atom nil)
        store      (export-store (wasm-state) (atom []))
        page-id    (uuid/next)
        file-id    (uuid/next)
        exports    [(assoc export :enabled true :name "a" :page-id page-id :file-id file-id)
                    (assoc export :id (uuid/next)
                           :object-id (uuid/next)
                           :page-id page-id
                           :file-id file-id
                           :enabled true
                           :name "b")]]
    (await
     (mock/with-mocks*
       {repo/cmd!                (mock/stub (fn [cmd params]
                                              (swap! cmd-calls conj [cmd params])
                                              (rx/throw (ex-info "exporter must not run" {}))))
        de/collect-export-objects (mock/stub (fn [_ _] {}))
        mw/ask-many!             (mock/stub (fn [msg]
                                              (reset! worker-cmd (:cmd msg))
                                              (rx/of {:type :done
                                                      :filename "page.zip"
                                                      :mtype "application/zip"
                                                      :blob (js/Blob.)})))
        wapi/create-uri          (mock/stub (constantly "blob:zip"))
        dom/trigger-download-uri (mock/stub (fn [filename mtype uri]
                                              (reset! downloaded [filename mtype uri])
                                              nil))
        st/ongoing-tasks         (atom #{})}
       (ptk/emit! store (de/request-multiple-export {:exports exports :name "page"}))
       (await (async/wait-for #(some? @downloaded) "the zip downloads"))
       (t/is (empty? @cmd-calls) "no exporter RPC")
       (t/is (= :exports/run-local @worker-cmd))
       (t/is (= ["page.zip" "application/zip" "blob:zip"] @downloaded))))))

;; Scenario: WASM is on and the user exports boards as PDF. Proves: worker
;; multi-page PDF, no exporter call.
(t/deftest ^:async wasm-export-frames-stays-local
  (let [cmd-calls  (atom [])
        worker-kind (atom nil)
        downloaded (atom nil)
        store      (export-store (wasm-state) (atom []))
        page-id    (uuid/next)
        file-id    (uuid/next)
        exports    [(assoc export :enabled true :name "board-1"
                           :page-id page-id :file-id file-id)
                    (assoc export :id (uuid/next)
                           :object-id (uuid/next)
                           :page-id page-id
                           :file-id file-id
                           :enabled true
                           :name "board-2")]]
    (await
     (mock/with-mocks*
       {repo/cmd!                (mock/stub (fn [cmd params]
                                              (swap! cmd-calls conj [cmd params])
                                              (rx/throw (ex-info "exporter must not run" {}))))
        de/collect-export-objects (mock/stub (fn [_ _] {}))
        mw/ask-many!             (mock/stub (fn [msg]
                                              (reset! worker-kind (:kind msg))
                                              (rx/of {:type :progress :done 1 :total 2}
                                                     {:type :progress :done 2 :total 2}
                                                     {:type :done
                                                      :filename "page.pdf"
                                                      :mtype "application/pdf"
                                                      :blob (js/Blob.)})))
        wapi/create-uri          (mock/stub (constantly "blob:pdf"))
        dom/trigger-download-uri (mock/stub (fn [filename mtype uri]
                                              (reset! downloaded [filename mtype uri])
                                              nil))
        st/ongoing-tasks         (atom #{})}
       (ptk/emit! store (de/request-multiple-export {:exports exports
                                                     :cmd :export-frames
                                                     :name "page"}))
       (await (async/wait-for #(some? @downloaded) "the pdf downloads"))
       (t/is (empty? @cmd-calls) "no exporter RPC")
       (t/is (= :pdf-frames @worker-kind))
       (t/is (= ["page.pdf" "application/pdf" "blob:pdf"] @downloaded))))))

;; Scenario: the user cancels a local WASM multi-export. Proves: the widget
;; stays cancelled and late worker :progress/:done do not download or flip
;; status back to running.
(t/deftest ^:async wasm-local-cancel-ignores-late-worker-messages
  (let [downloaded  (atom nil)
        cancel-cmds (atom [])
        worker-bus  (rx/subject)
        store       (export-store (wasm-state) (atom []))
        page-id     (uuid/next)
        file-id     (uuid/next)
        exports     [(assoc export :enabled true :name "a"
                            :page-id page-id :file-id file-id)
                     (assoc export :id (uuid/next)
                            :object-id (uuid/next)
                            :page-id page-id
                            :file-id file-id
                            :enabled true
                            :name "b")]]
    (await
     (mock/with-mocks*
       {repo/cmd!                 (mock/stub (fn [_ _]
                                               (rx/throw (ex-info "exporter must not run" {}))))
        de/collect-export-objects (mock/stub (fn [_ _] {}))
        mw/ask-many!              (mock/stub (fn [_] worker-bus))
        mw/emit!                  (mock/stub (fn [msg]
                                               (swap! cancel-cmds conj msg)))
        wapi/create-uri           (mock/stub (constantly "blob:zip"))
        dom/trigger-download-uri  (mock/stub (fn [filename mtype uri]
                                               (reset! downloaded [filename mtype uri])))
        st/ongoing-tasks          (atom #{})}
       (ptk/emit! store (de/request-multiple-export {:exports exports :name "page"}))
       (await (async/wait-for-store store #(= "running" (get-in @store [:export :status]))
                                    "export is running"))
       (rx/push! worker-bus {:type :progress :done 1 :total 2})
       (await (async/wait-for-store store #(= 1 (get-in @store [:export :progress]))
                                    "first progress lands"))
       (ptk/emit! store (de/cancel-export))
       (await (async/wait-for-store store #(= "cancelled" (get-in @store [:export :status]))
                                    "export is cancelled"))
       (rx/push! worker-bus {:type :progress :done 2 :total 2})
       (rx/push! worker-bus {:type :done
                             :filename "page.zip"
                             :mtype "application/zip"
                             :blob (js/Blob.)})
       (await (async/settle))
       (t/is (= "cancelled" (get-in @store [:export :status])))
       (t/is (nil? @downloaded) "late :done does not download")
       (t/is (= :exports/cancel (:cmd (first @cancel-cmds))))
       (rx/end! worker-bus)))))

(t/deftest collect-export-objects-keeps-only-roots-and-descendants
  (let [page-id (uuid/next)
        file-id (uuid/next)
        root    (uuid/next)
        child   (uuid/next)
        other   (uuid/next)
        objects {root  {:id root :parent-id uuid/zero :shapes [child]}
                 child {:id child :parent-id root :shapes []}
                 other {:id other :parent-id uuid/zero :shapes []}}
        state   {:files {file-id {:id file-id
                                  :data {:pages-index
                                         {page-id {:id page-id
                                                   :objects objects}}}}}}
        exports [{:object-id root :page-id page-id :file-id file-id}]
        selected (de/collect-export-objects state exports)]
    (t/is (= #{root child} (set (keys selected))))
    (t/is (not (contains? selected other)))))

;; Scenario: a shape is drawn in the browser while its file has a change not
;; saved yet. Proves: the export waits for the save first, and the user is
;; told the export includes changes the server does not have.
(t/deftest ^:async client-export-waits-for-the-save-and-warns-of-unsaved-changes
  (let [file-id (uuid/next)
        calls   (atom [])
        store   (export-store (assoc (unsaved-state file-id) :features #{"render-wasm/v1"})
                              (atom []))]
    (await
     (mock/with-mocks*
       {dwp/force-persist-files-and-wait (mock/stub (fn [file-ids _]
                                                      (swap! calls conj [:wait file-ids])
                                                      (rx/empty)))
        wasm.api/export-target           (mock/stub (constantly :client))
        de/collect-export-objects        (mock/stub (fn [_ _] {}))
        mw/ask-many!                     (mock/stub (fn [_]
                                                      (swap! calls conj [:export])
                                                      (rx/empty)))
        i18n/tr                          (mock/stub #(str "translated:" %))
        st/ongoing-tasks                 (atom #{})}
       (ptk/emit! store (de/request-simple-export {:export (assoc export :file-id file-id)}))
       (await (async/wait-for #(= 2 (count @calls)) "the export runs"))
       (t/is (= [[:wait #{file-id}] [:export]] @calls)
             "the export starts once the save is done")
       (t/is (= "translated:workspace.export.unsaved-changes-included"
                (get-in @store [:notification :content])))))))

;; Scenario: a shape is drawn in the browser with every change saved.
;; Proves: no warning is shown.
(t/deftest ^:async client-export-shows-no-warning-when-the-file-is-saved
  (let [exported (atom false)
        store    (export-store (wasm-state) (atom []))]
    (await
     (mock/with-mocks*
       {dwp/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        wasm.api/export-target           (mock/stub (constantly :client))
        de/collect-export-objects        (mock/stub (fn [_ _] {}))
        mw/ask-many!                     (mock/stub (fn [_]
                                                      (reset! exported true)
                                                      (rx/empty)))
        st/ongoing-tasks                 (atom #{})}
       (ptk/emit! store (de/request-simple-export {:export (assoc export :file-id (uuid/next))}))
       (await (async/wait-for #(true? @exported) "the export runs"))
       (await (async/settle))
       (t/is (nil? (:notification @store)))))))
