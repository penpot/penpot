;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.consumer-test
  "The export runner of the new tree: plan → render batch → settle,
  over a fake management http and a stub renderer. The beats paint the
  stage vocabulary in order and the settle carries the artifact; a
  failure or a cancel settles as fail-job and never leaks the beat."
  (:require
   ["generic-pool/lib/errors.js" :as gpe]
   ["node:fs/promises" :as fsp]
   ["node:os" :as os]
   ["node:path" :as path]
   ["undici" :as http]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.transit :as transit]
   [app.common.uri :as uri]
   [app.common.uuid :as uuid]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as cstr]
   [exporter.config :as cf]
   [exporter.consumer :as consumer]
   [exporter.consumer.api :as api]
   [exporter.jobs :as jobs]
   [exporter.renderer :as renderer]
   [exporter.resources :as rsc]
   [exporter.shell :as shell]))

;; ---- THE MANAGEMENT FAKE

(def ^:private calls
  "One entry per management call: [method, body]."
  (atom []))

(defn- method-of
  [uri]
  (last (cstr/split (str uri) "/")))

(defn- steps-of
  []
  (mapv first @calls))

(defn- call-of
  [method]
  (some (fn [[m body]]
          (when (= m method) body))
        @calls))

(defn- fake-fetch
  [respond]
  (reset! calls [])
  (let [original api/fetch]
    (set! api/fetch
          (fn [uri request]
            (let [method (method-of uri)
                  body   (if (instance? http/FormData (.-body request))
                           (.-body request)
                           (transit/decode-str (.-body request)))]
              (swap! calls conj [method body])
              (js/Promise.resolve #js {:status 200
                                       :text   (constantly
                                                (js/Promise.resolve
                                                 (transit/encode-str
                                                  (respond method body))))}))))
    (fn [] (set! api/fetch original))))

;; ---- THE RENDER STUB

(defn- stub-render
  "A render fn in place of the service: writes one file of `content`
  per export and calls back with it. When `captured` is an atom, it
  also keeps the last batch it received."
  ([content] (stub-render content nil))
  ([content captured]
   (fn [{:keys [exports on-object tmpdir] :as task}]
     (when (some? captured)
       (reset! captured task))
     (js/Promise.
      (fn [resolve reject]
        (let [writes (mapv (fn [export]
                             (let [path (shell/tempfile tmpdir :prefix "penpot.render."
                                                        :suffix ".png")]
                               (.then (fsp/writeFile path content)
                                      (fn [_]
                                        (on-object {:path     path
                                                    :filename (-> export :objects first :filename)})))))
                           exports)]
          (-> (js/Promise.all (clj->js writes))
              (.then (fn [_] (resolve nil)) reject))))))))

(defn- stub-render-fail
  []
  (fn [& _]
    (js/Promise.reject (ex-info "render boom" {}))))

;; ---- THE FIXTURE

(defn- export-params
  []
  {:exports [{:file-id   (uuid/next)
              :page-id   (uuid/next)
              :object-id (uuid/next)
              :type      :png
              :name      "test shape"
              :suffix    ""
              :scale     1}]
   :name    "the export"})

(defn- answer-with
  [sid stages]
  (fn [method body]
    (when (= method "report-job-progress")
      (vswap! stages conj (get-in body [:progress :stage])))
    (case method
      "create-job-session" {:session-id sid :session-token "session-token"}
      {:action :run})))

(t/deftest ^:async forced-stop-disarms-watchdog-without-cleaning-active-render
  (let [sid             (uuid/next)
        job-id          (uuid/next)
        restore-fetch   (fake-fetch (answer-with sid (volatile! [])))
        original-set    (.-setInterval js/globalThis)
        original-clear  (.-clearInterval js/globalThis)
        intervals       (atom {})
        next-id         (atom 0)
        force-callback  (atom nil)
        unregisters     (atom 0)
        reject-render   (atom nil)
        render-started  (atom nil)
        started         (js/Promise. (fn [resolve] (reset! render-started resolve)))
        rendering       (js/Promise. (fn [_ reject] (reset! reject-render reject)))
        job-dir         (atom nil)
        register-force  (fn [callback]
                          (reset! force-callback callback)
                          (fn [] (swap! unregisters inc)))
        render          (fn [{:keys [tmpdir]}]
                          (reset! job-dir tmpdir)
                          (@render-started nil)
                          rendering)]
    (set! (.-setInterval js/globalThis)
          (fn [callback _ms]
            (let [id (swap! next-id inc)]
              (swap! intervals assoc id callback)
              id)))
    (set! (.-clearInterval js/globalThis)
          (fn [id] (swap! intervals dissoc id)))
    (try
      (let [run (consumer/run-export render (os/tmpdir)
                                     {:job-id job-id :register-force register-force}
                                     (export-params))]
        (await started)
        (t/is (= 1 (count @intervals)))
        (@force-callback)
        (t/is (empty? @intervals))
        (t/is (jobs/cancelled? job-id))
        (t/is (some? (await (fsp/stat @job-dir))))
        (t/is (zero? @unregisters))
        (@reject-render (js/Error. "render finished after stop"))
        (await run)
        (t/is (= 1 @unregisters)))
      (finally
        (set! (.-setInterval js/globalThis) original-set)
        (set! (.-clearInterval js/globalThis) original-clear)
        (restore-fetch)))))

(t/deftest ^:async force-before-registration-disarms-watchdog-and-skips-render
  (let [job-id        (uuid/next)
        restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        original-set  (.-setInterval js/globalThis)
        original-clear (.-clearInterval js/globalThis)
        intervals     (atom #{})
        unregisters   (atom 0)
        rendered      (atom false)]
    (set! (.-setInterval js/globalThis)
          (fn [_ _] (swap! intervals conj :watchdog) :watchdog))
    (set! (.-clearInterval js/globalThis)
          (fn [id] (swap! intervals disj id)))
    (try
      (await (consumer/run-export (fn [_] (reset! rendered true))
                                  (os/tmpdir)
                                  {:job-id job-id
                                   :register-force (fn [callback]
                                                     (callback)
                                                     #(swap! unregisters inc))}
                                  (export-params)))
      (t/is (false? @rendered))
      (t/is (empty? @intervals))
      (t/is (= 1 @unregisters))
      (t/is (not-any? #{"create-job-session"} (steps-of)))
      (finally
        (set! (.-setInterval js/globalThis) original-set)
        (set! (.-clearInterval js/globalThis) original-clear)
        (restore-fetch)))))

(t/deftest ^:async run-exports-one-shape-to-a-multipart-settle
  (let [job-id         (uuid/next)
        sid            (uuid/next)
        stages         (volatile! [])
        restore-fetch  (fake-fetch
                        (fn [method body]
                          (when (= method "report-job-progress")
                            (vswap! stages conj (get-in body [:progress :stage])))
                          (case method
                            "create-job-session" {:session-id sid :session-token "session-token"}
                            {:action :run})))
        render         (stub-render "rendered!")]
    (try
      (await (consumer/run-export render (os/tmpdir) {:job-id job-id} (export-params)))
      (t/testing "the run went by first breath, session, beats, settle"
        (t/is (= ["report-job-progress" "create-job-session"
                  "report-job-progress" "report-job-progress"
                  "complete-job"]
                 (steps-of))))
      (t/testing "the settle carried the real artifact, named and typed"
        (let [fd (call-of "complete-job")]
          (t/is (instance? http/FormData fd))
          (t/is (= (str job-id) (.get fd "job-id")))
          (t/is (= (str sid) (.get fd "session-id")))
          (t/is (= "image/png" (.-type (.get fd "content"))))))
      (t/testing "the beats painted the vocabulary in order"
        (t/is (= [:preparing :rendering :packaging] @stages)))
      (t/testing "the local registry entry is gone with the settle"
        (t/is (false? (jobs/cancelled? job-id))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async run-hands-the-renderer-uuids-not-claim-strings
  (let [restore-fetch  (fake-fetch (answer-with (uuid/next) (volatile! [])))
        captured       (atom nil)
        render         (stub-render "rendered!" captured)
        job-id         (uuid/next)
        share-id       (uuid/next)]
    (try
      (await (consumer/run-export
              render (os/tmpdir)
              {:job-id job-id}
              {:exports [{:file-id   (str (uuid/next))
                          :page-id   (str (uuid/next))
                          :object-id (str (uuid/next))
                          :share-id  (str share-id)
                          :type      "png"
                          :name      "test shape"
                          :suffix    ""
                          :scale     1}]
               :name    "the export"}))
      (let [export (-> @captured :exports first)]
        (t/testing "every id arrived as a uuid object"
          (t/is (uuid? (:file-id export)))
          (t/is (uuid? (:page-id export)))
          (t/is (uuid? (:share-id export)))
          (t/is (= share-id (:share-id export)))
          (t/is (uuid? (-> export :objects first :id))))
        (t/testing "the job-id traveled with the render"
          (t/is (= job-id (:job-id export))))
        (t/testing "the task handed to the renderer satisfies the render contract"
          (t/is ((sm/validator renderer/schema:task) @captured)))
        (t/testing "the task carried both injections"
          (t/is (fn? (:on-object @captured)))
          (t/is (fn? (:check-cancelled @captured)))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async browser-pool-timeout-reaches-job-log-and-failure-report
  (let [restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        original-log  l/emit-log
        logged        (atom nil)
        job-id        (uuid/next)
        share-id      (uuid/next)
        params        (assoc-in (export-params) [:exports 0 :share-id] share-id)
        item          (first (:exports params))
        original      (gpe/TimeoutError. "ResourceRequest timed out")
        pool          #js {:acquire (fn [] (js/Promise.reject original))
                           :size 1 :available 0 :borrowed 1 :pending 0 :max 1
                           :__acquireTimeout 42}
        render        (renderer/render-fn {:exporter.browser/pool pool
                                           :base-uri (cf/get-internal-uri)
                                           :exporter/tmpdir (os/tmpdir)})]
    (try
      (set! l/emit-log
            (fn [props cause context logger level sync?]
              (when (and (= "exporter.consumer" logger) (= :error level))
                (reset! logged cause))
              (original-log props cause context logger level sync?)))
      (await (consumer/run-export render (os/tmpdir) {:job-id job-id} params))
      (let [data (ex-data @logged)
            report (:error (call-of "fail-job"))]
        (t/is (= :browser-pool-acquire (:operation data)))
        (t/is (= :internal (:type data)))
        (t/is (= :timeout (:code data)))
        (t/is (= job-id (:job-id data)))
        (t/is (= (:file-id item) (:file-id data)))
        (t/is (= (:page-id item) (:page-id data)))
        (t/is (= :png (:export-type data)))
        (t/is (= 42 (:timeout-ms data)))
        (t/is (identical? original (ex-cause @logged)))
        (t/is (= #{:type :code :hint} (set (keys report))))
        (t/is (= :timeout (:code report)))
        (t/is (not (contains? data :token)))
        (t/is (not (contains? data :share-id)))
        (t/is (not (cstr/includes? (pr-str data) "session-token")))
        (t/is (not (cstr/includes? (pr-str data) (str share-id))))
        (t/is (not (cstr/includes? (pr-str data) (str (cf/get-internal-uri))))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (set! l/emit-log original-log)
        (restore-fetch)))))

(t/deftest ^:async run-carries-is-wasm-to-single-and-multiple
  (let [mk-params (fn [n]
                    {:exports (mapv (fn [i]
                                      {:file-id   (uuid/next)
                                       :page-id   (uuid/next)
                                       :object-id (uuid/next)
                                       :type      :png
                                       :name      (str "shape-" i)
                                       :suffix    ""
                                       :scale     1})
                                    (range n))
                     :name    "the export"
                     :is-wasm true})]
    (doseq [n [1 2]]
      (let [restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
            captured      (atom nil)
            render        (stub-render "rendered!" captured)
            job-id        (uuid/next)]
        (try
          (await (consumer/run-export render (os/tmpdir) {:job-id job-id} (mk-params n)))
          (let [exports (:exports @captured)]
            (t/testing (str "every export of a batch of " n " carries :is-wasm true")
              (t/is (seq exports))
              (t/is (every? #(true? (:is-wasm %)) exports))))
          (catch :default cause
            (t/is false (str "unexpected failure: " (ex-message cause))))
          (finally
            (restore-fetch)))))))

(t/deftest ^:async run-carries-skip-children-to-multiple
  (let [mk-params (fn []
                    {:exports [{:file-id   (uuid/next)
                                :page-id   (uuid/next)
                                :object-id (uuid/next)
                                :type      :png
                                :name      "one"
                                :suffix    ""
                                :scale     1}
                               {:file-id   (uuid/next)
                                :page-id   (uuid/next)
                                :object-id (uuid/next)
                                :type      :png
                                :name      "two"
                                :suffix    ""
                                :scale     1}]
                     :name           "the export"
                     :public-uri     "https://example.test/nested/"
                     :skip-children  true})
        restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        captured      (atom nil)
        render        (stub-render "rendered!" captured)
        job-id        (uuid/next)]
    (try
      (await (consumer/run-export render (os/tmpdir) {:job-id job-id} (mk-params)))
      (let [exports (:exports @captured)]
        (t/is (seq exports))
        (t/is (= "https://example.test/nested/" (str (:public-uri @captured))))
        (t/is (string? (:tmpdir @captured)))
        (t/is (= 2 (reduce + 0 (map (comp count :objects) exports))))
        (t/is (every? #(true? (:skip-children %)) exports)))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)))))

(defn- one-shape
  [n]
  {:file-id   (uuid/next)
   :page-id   (uuid/next)
   :object-id (uuid/next)
   :type      :png
   :name      (str "shape-" n)
   :suffix    ""
   :scale     1})

(t/deftest ^:async run-leaves-no-tracked-files-behind
  ;; The artifact is tracked where make-plan creates it, so the settle
  ;; release wipes the job area on every path: without the track the
  ;; multi zip (and the frames pdf below) stays on disk.
  (let [restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        render        (stub-render "rendered!")
        check-empty   (^:async fn [label params]
                        (let [area   (path/join (os/tmpdir) (str "penpot-consumer-release-test." (uuid/next)))
                              _      (await (fsp/mkdir area #js {:recursive true}))
                              job-id (uuid/next)]
                          (try
                            (await (consumer/run-export render area {:job-id job-id} params))
                            (let [entries (await (fsp/readdir area))]
                              (t/testing (str "the job area is empty after a " label " run")
                                (t/is (empty? entries))))
                            (finally
                              (await (fsp/rm area #js {:recursive true :force true}))))))]
    (try
      (await (check-empty "single" {:exports [(one-shape "one")] :name "the export"}))
      (await (check-empty "multi" {:exports [(one-shape "one") (one-shape "two")] :name "the export"}))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async run-frames-leaves-no-tracked-files-behind
  (let [restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        render        (stub-render "page!")
        original-cmd  shell/run-cmd
        area          (path/join (os/tmpdir) (str "penpot-consumer-release-frames-test." (uuid/next)))
        job-id        (uuid/next)]
    (set! shell/run-cmd
          (^:async fn [_cmd & args]
            (let [dest (last args)]
              (await (shell/write-file dest "joined!"))
              nil)))
    (try
      (await (fsp/mkdir area #js {:recursive true}))
      (await (consumer/run-export render area {:job-id job-id}
                                  {:exports [(assoc (one-shape "page") :type :pdf)]
                                   :kind    :frames
                                   :name    "the export"}))
      (let [entries (await (fsp/readdir area))]
        (t/testing "the job area is empty after a frames run"
          (t/is (empty? entries))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)
        (set! shell/run-cmd original-cmd)
        (await (fsp/rm area #js {:recursive true :force true}))))))

(t/deftest ^:async run-packs-two-shapes-as-zip
  (let [restore-fetch  (fake-fetch (answer-with (uuid/next) (volatile! [])))
        render         (stub-render "rendered!")
        job-id         (uuid/next)]
    (try
      (await (consumer/run-export
              render (os/tmpdir)
              {:job-id job-id}
              {:exports [{:file-id   (uuid/next)
                          :page-id   (uuid/next)
                          :object-id (uuid/next)
                          :type      :png
                          :name      "one"
                          :suffix    ""
                          :scale     1}
                         {:file-id   (uuid/next)
                          :page-id   (uuid/next)
                          :object-id (uuid/next)
                          :type      :png
                          :name      "two"
                          :suffix    ""
                          :scale     1}]
               :name    "the export"}))
      (t/testing "the artifact is the zip of both objects"
        (let [fd (call-of "complete-job")]
          (t/is (instance? http/FormData fd))
          (t/is (= "application/zip" (.-type (.get fd "content"))))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async a-failed-run-settles-fail-job-and-stops-beating
  (let [restore-fetch  (fake-fetch (answer-with (uuid/next) (volatile! [])))
        render         (stub-render-fail)
        job-id         (uuid/next)]
    (try
      (await (consumer/run-export render (os/tmpdir) {:job-id job-id} (export-params)))
      (await (js/Promise. (fn [resolve] (js/setTimeout resolve 1400))))
      (t/testing "the settle was a fail, not a complete"
        (t/is (= "fail-job" (last (steps-of)))))
      (t/testing "the failure is the shape the backend stores"
        (let [fail (call-of "fail-job")]
          (t/is (= :internal (get-in fail [:error :type])))
          (t/is (= :export-failed (get-in fail [:error :code])))
          (t/is (= "render boom" (get-in fail [:error :hint])))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async a-failed-multi-run-aborts-the-zip
  ;; A render that fails after an object landed must destroy the write
  ;; stream: removing the temp path does not close the handle.
  (let [restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        original      rsc/abort-zip
        aborted       (atom 0)
        render        (fn [{:keys [on-object]}]
                        (let [path (shell/tempfile (os/tmpdir) :prefix "penpot.abort."
                                                   :suffix ".png")]
                          (-> (.then (fsp/writeFile path "rendered!")
                                     (fn [_] (on-object {:path path :filename "one.png"})))
                              (.then (fn [_] (js/Promise.reject (ex-info "render boom" {})))))))
        job-id        (uuid/next)]
    (set! rsc/abort-zip (fn [zip] (swap! aborted inc) (original zip)))
    (try
      (await (consumer/run-export render (os/tmpdir) {:job-id job-id}
                                  {:exports [(one-shape "one") (one-shape "two")]
                                   :name    "the export"}))
      (t/testing "the run settled as failed"
        (t/is (= "fail-job" (last (steps-of)))))
      (t/testing "the zip was aborted, not left open"
        (t/is (= 1 @aborted)))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (set! rsc/abort-zip original)
        (restore-fetch)))))

(t/deftest ^:async cancel-before-the-render-settles-cancelled
  (let [restore-fetch (fake-fetch
                       (fn [method _body]
                         (case method
                           "create-job-session" {:session-id (uuid/next)
                                                 :session-token "session-token"}
                           "report-job-progress" {:action :skip}
                           {:action :run})))
        render         (stub-render "should never render")
        job-id         (uuid/next)]
    (try
      (await (consumer/run-export render (os/tmpdir) {:job-id job-id} (export-params)))
      (t/testing "the settle of a cancelled job was a fail the backend answers skip"
        (t/is (= "fail-job" (last (steps-of))))
        (let [fail (call-of "fail-job")]
          (t/is (= :job-cancelled (get-in fail [:error :code])))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async run-reports-progress-in-order
  ;; The intermediate beats are awaited, so the counters land in the
  ;; order the objects do: the widget never paints a step backwards.
  (let [progresses    (volatile! [])
        restore-fetch (fake-fetch
                       (fn [method body]
                         (when (= method "report-job-progress")
                           (vswap! progresses conj (get-in body [:progress :counters])))
                         (case method
                           "create-job-session" {:session-id   (uuid/next)
                                                 :session-token "session-token"}
                           {:action :run})))
        render        (stub-render "rendered!")
        job-id        (uuid/next)]
    (try
      (await (consumer/run-export
              render (os/tmpdir)
              {:job-id job-id}
              {:exports [(one-shape "one") (one-shape "two")]
               :name    "the export"}))
      (let [currents (into [] (comp (map :objects) (map :current) (filter some?)) @progresses)]
        (t/is (= currents (sort currents))
              "counters never step backwards"))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async run-joins-frame-pages-as-pdf
  ;; the frames path end to end except pdfunite itself: the page
  ;; renders, the join runs in the injected temp area, the artifact
  ;; settles as pdf. Frames travel declared (`:kind`), not sniffed:
  ;; the items are fully typed pages, as the frozen job holds them.
  (let [tmpdir         (shell/ensure-dir (path/join (os/tmpdir) "penpot-consumer-frames-test"))
        restore-fetch  (fake-fetch
                        (fn [method _body]
                          (case method
                            "create-job-session" {:session-id   (uuid/next)
                                                  :session-token "session-token"}
                            {:action :run})))
        input          (atom nil)
        captured       (atom nil)
        render         (fn [{:keys [on-object] :as task}]
                         (reset! captured task)
                         ((stub-render "page!")
                          (assoc task :on-object
                                 (fn [object]
                                   (reset! input (:path object))
                                   (on-object object)))))
        joined         (atom nil)
        original-cmd   shell/run-cmd
        job-id         (uuid/next)]
    (set! shell/run-cmd
          (^:async fn [cmd & args]
            (let [dest (last args)]
              (reset! joined (into [cmd] args))
              (when (string? dest)
                (await (shell/write-file dest "joined!")))
              nil)))
    (try
      (await (consumer/run-export render tmpdir {:job-id job-id}
                                  {:exports [{:file-id   (uuid/next)
                                              :page-id   (uuid/next)
                                              :object-id (uuid/next)
                                              :type      :pdf
                                              :name      "page"
                                              :suffix    ""
                                              :scale     1}]
                                   :kind    :frames
                                   :name    "the export"
                                   :public-uri "https://frames.example/sub/"}))
      (t/testing "pdfunite joined inside the injected temp area"
        (t/is (= 3 (count @joined)))
        (t/is (= ["pdfunite" @input (last @joined)] @joined))
        (t/is (string? (last @joined)))
        (when (string? (last @joined))
          (t/is (cstr/starts-with? (last @joined) tmpdir))))
      (t/testing "the artifact settled as pdf"
        (t/is (= "https://frames.example/sub/" (str (:public-uri @captured))))
        (t/is (string? (:tmpdir @captured)))
        (let [fd (call-of "complete-job")]
          (t/is (instance? http/FormData fd))
          (t/is (= "application/pdf" (.-type (.get fd "content"))))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)
        (set! shell/run-cmd original-cmd)))))

(defn- page-pdf
  "Build a minimal ASCII PDF with one page containing `text`."
  [text]
  (let [stream  (str "BT /F1 18 Tf 20 100 Td (" text ") Tj ET\n")
        objects ["<< /Type /Catalog /Pages 2 0 R >>"
                 "<< /Type /Pages /Kids [3 0 R] /Count 1 >>"
                 "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>"
                 "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
                 (str "<< /Length " (count stream) " >>\nstream\n" stream "endstream")]
        body    (reduce (fn [{:keys [pdf offsets]} [idx object]]
                          {:pdf (str pdf (inc idx) " 0 obj\n" object "\nendobj\n")
                           :offsets (conj offsets (count pdf))})
                        {:pdf "%PDF-1.4\n" :offsets []}
                        (map-indexed vector objects))
        xref    (count (:pdf body))]
    (str (:pdf body) "xref\n0 6\n0000000000 65535 f \n"
         (apply str (map #(str (.padStart (str %) 10 "0") " 00000 n \n") (:offsets body)))
         "trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n" xref "\n%%EOF\n")))

(t/deftest ^:async run-frames-unites-real-pdfs-in-input-order
  (let [area          (await (fsp/mkdtemp (path/join (os/tmpdir) "penpot-pdf-integration-")))
        restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        original-cmd  shell/run-cmd
        original-complete api/complete-job-with-artifact
        command       (atom nil)
        inputs        (atom nil)
        callback-order (atom [])
        groups         (atom nil)
        render        (^:async fn [{:keys [exports on-object tmpdir]}]
                        (let [objects (mapcat :objects exports)
                              by-name (into {} (map (juxt :filename identity)) objects)
                              names   ["page.pdf" "page-2.pdf" "page-3.pdf"]
                              paths   (mapv #(path/join tmpdir %) names)]
                          (reset! groups (set (map #(mapv :filename (:objects %)) exports)))
                          (reset! inputs paths)
                          (await (fsp/writeFile (nth paths 0) (page-pdf "First page")))
                          (await (fsp/writeFile (nth paths 1) (page-pdf "Second page")))
                          (await (fsp/writeFile (nth paths 2) (page-pdf "Third page")))
                          (doseq [idx [2 1 0]]
                            (swap! callback-order conj (nth names idx))
                            (await (on-object (assoc (get by-name (nth names idx))
                                                     :path (nth paths idx)))))))
        repeated-id   (uuid/next)
        item          (assoc (one-shape "page") :type :pdf :name "page"
                             :object-id repeated-id)
        output        (path/join area "settled.pdf")]
    (set! shell/run-cmd
          (fn [cmd & args]
            (when (= cmd "pdfunite")
              (reset! command (into [cmd] args)))
            (apply original-cmd cmd args)))
    (set! api/complete-job-with-artifact
          (^:async fn [ctx artifact]
            (await (fsp/copyFile (:path artifact) output))
            (await (original-complete ctx artifact))))
    (try
      (await (consumer/run-export render area {:job-id (uuid/next)}
                                  {:exports [(assoc item :scale 1)
                                             (assoc item :scale 2)
                                             (assoc item :scale 1)]
                                   :kind :frames
                                   :name "the export"}))
      (t/is (= "complete-job" (last (steps-of))))
      (t/is (= #{["page.pdf" "page-3.pdf"] ["page-2.pdf"]} @groups))
      (t/is (= ["page-3.pdf" "page-2.pdf" "page.pdf"] @callback-order))
      (t/is (= 5 (count @command)))
      (t/is (= ["pdfunite" (first @inputs)
                (second @inputs) (nth @inputs 2) (last @command)]
               @command))
      (t/is (and (string? (last @command))
                 (cstr/starts-with? (last @command) area)))
      (when-let [form (call-of "complete-job")]
        (let [content (.get form "content")]
          (t/is (= "application/pdf" (.-type content)))
          (let [text (.toString (await (shell/run-cmd "pdftotext" output "-")) "utf8")
                pages (cstr/split text "\f")]
            (t/is (= 3 (count (filter #(not (cstr/blank? %)) pages))))
            (t/is (cstr/includes? (first pages) "First page"))
            (t/is (cstr/includes? (second pages) "Second page"))
            (t/is (cstr/includes? (nth pages 2) "Third page")))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)
        (set! shell/run-cmd original-cmd)
        (set! api/complete-job-with-artifact original-complete)
        (await (fsp/rm area #js {:recursive true :force true}))))))

(t/deftest ^:async run-frames-rejects-duplicate-render-results
  (let [restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        render (^:async fn [{:keys [exports on-object tmpdir]}]
                 (let [object (-> exports first :objects first)
                       result (assoc object :path (path/join tmpdir "page.pdf"))]
                   (await (on-object result))
                   (await (on-object result))))]
    (try
      (await (consumer/run-export render (os/tmpdir) {:job-id (uuid/next)}
                                  {:exports [(assoc (one-shape "page") :type :pdf)]
                                   :kind :frames}))
      (t/is (= "fail-job" (last (steps-of))))
      (t/is (= "unexpected frame render result" (get-in (call-of "fail-job") [:error :hint])))
      (t/is (nil? (call-of "complete-job")))
      (finally (restore-fetch)))))

(t/deftest ^:async run-frames-rejects-unknown-render-results
  (let [restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        render (^:async fn [{:keys [on-object tmpdir]}]
                 (await (on-object {:filename "unknown.pdf" :path (path/join tmpdir "unknown.pdf")})))]
    (try
      (await (consumer/run-export render (os/tmpdir) {:job-id (uuid/next)}
                                  {:exports [(assoc (one-shape "page") :type :pdf)]
                                   :kind :frames}))
      (t/is (= "fail-job" (last (steps-of))))
      (t/is (= "unexpected frame render result" (get-in (call-of "fail-job") [:error :hint])))
      (t/is (nil? (call-of "complete-job")))
      (finally (restore-fetch)))))

(t/deftest ^:async run-frames-rejects-missing-render-results
  (let [restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        render (^:async fn [_] nil)]
    (try
      (await (consumer/run-export render (os/tmpdir) {:job-id (uuid/next)}
                                  {:exports [(assoc (one-shape "page") :type :pdf)]
                                   :kind :frames}))
      (t/is (= "fail-job" (last (steps-of))))
      (t/is (= "missing frame render results" (get-in (call-of "fail-job") [:error :hint])))
      (t/is (nil? (call-of "complete-job")))
      (finally (restore-fetch)))))

;; ---- BOUNDED BEATS

(defn- deferred
  []
  (let [resolve (atom nil)
        promise (js/Promise. (fn [f] (reset! resolve f)))]
    {:promise promise :resolve @resolve}))

(t/deftest ^:async beats-replace-pending-milestones-and-resolve-all-waiters
  (let [first-report (deferred)
        last-report  (deferred)
        calls        (atom [])
        queue        (consumer/beat-queue
                      (fn [stage counters]
                        (swap! calls conj [stage counters])
                        (:promise (if (= stage :first) first-report last-report))))
        submit       (:submit queue)
        first-result (submit :first 1)
        replaced     (submit :old 2)
        repeated     (mapv #(submit :intermediate %) (range 1000))
        newest       (submit :new 3)]
    (await (js/Promise.resolve))
    (t/is (= [[:first 1]] @calls))
    (t/is (identical? replaced newest))
    (t/is (every? #(identical? replaced %) repeated))
    ((:resolve first-report) {:action :run})
    (t/is (= {:action :run} (await first-result)))
    (await (js/Promise.resolve))
    (t/is (= [[:first 1] [:new 3]] @calls))
    ((:resolve last-report) {:action :run :milestone :new})
    (t/is (= {:action :run :milestone :new} (await replaced)))
    (t/is (= {:action :run :milestone :new} (await newest)))
    (await ((:close queue)))))

(t/deftest ^:async beats-stop-and-resolve-pending-on-skip
  (let [held    (deferred)
        calls   (atom [])
        queue   (consumer/beat-queue
                 (fn [stage _] (swap! calls conj stage) (:promise held)))
        submit  (:submit queue)
        active  (submit :first nil)
        pending (submit :pending nil)]
    (await (js/Promise.resolve))
    ((:resolve held) {:action :skip})
    (t/is (= {:action :skip} (await active)))
    (t/is (= {:action :skip} (await pending)))
    (t/is (= {:action :skip} (await (submit :later nil))))
    (t/is (= {:action :skip} (await ((:close queue)))))
    (t/is (= [:first] @calls))))

(t/deftest ^:async closing-beats-discards-pending-and-waits-for-active
  (let [held    (deferred)
        calls   (atom [])
        queue   (consumer/beat-queue
                 (fn [stage _] (swap! calls conj stage) (:promise held)))
        submit  (:submit queue)
        close   (:close queue)
        active  (submit :first nil)
        pending (submit :pending nil)
        closed  (close)
        settled (atom false)]
    (.then closed (fn [_] (reset! settled true)))
    (t/is (= {:action :run :closed? true} (await pending)))
    (t/is (false? @settled))
    (t/is (= {:action :run :closed? true} (await (submit :later nil))))
    ((:resolve held) {:action :skip})
    (t/is (= {:action :skip} (await active)))
    (t/is (= {:action :skip} (await closed)))
    (t/is (= {:action :skip} (await (submit :after-skip nil))))
    (t/is (= [:first] @calls))))

(t/deftest ^:async failed-beat-does-not-block-the-latest-pending-report
  (let [held    (deferred)
        calls   (atom [])
        queue   (consumer/beat-queue
                 (fn [stage _]
                   (swap! calls conj stage)
                   (if (= stage :first)
                     (:promise held)
                     (js/Promise.resolve {:action :run}))))
        submit  (:submit queue)
        active  (submit :first nil)
        pending (submit :next nil)]
    (await (js/Promise.resolve))
    ((:resolve held) (js/Promise.reject (js/Error. "beat failed")))
    (t/is (= {:action :run} (await active)))
    (t/is (= {:action :run} (await pending)))
    (t/is (= [:first :next] @calls))
    (await ((:close queue)))))

(t/deftest ^:async a-watchdog-skip-during-close-prevents-success
  (let [restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        original-report api/report-job-progress
        original-interval js/setInterval
        original-clear js/clearInterval
        tick (atom nil)
        packaging (atom 0)
        started (deferred)
        held (deferred)]
    (set! js/setInterval (fn [f _] (reset! tick f) 1))
    (set! js/clearInterval (fn [_] nil))
    (set! api/report-job-progress
          (fn [_ {:keys [stage]}]
            (if (= stage :packaging)
              (if (= 1 (swap! packaging inc))
                (do (js/queueMicrotask (fn [] (@tick)))
                    (js/Promise.resolve {:action :run}))
                (do ((:resolve started) nil)
                    (:promise held)))
              (js/Promise.resolve {:action :run}))))
    (try
      (let [run (consumer/run-export (stub-render "rendered!") (os/tmpdir)
                                     {:job-id (uuid/next)} (export-params))]
        (await (:promise started))
        ((:resolve held) {:action :skip})
        (await run)
        (t/is (= 2 @packaging))
        (t/is (= "fail-job" (last (steps-of))))
        (t/is (nil? (call-of "complete-job")))
        (t/is (= :job-cancelled (get-in (call-of "fail-job") [:error :code]))))
      (finally
        (set! api/report-job-progress original-report)
        (set! js/setInterval original-interval)
        (set! js/clearInterval original-clear)
        (restore-fetch)))))

;; ---- JOB-SCOPED RENDER ENVIRONMENT

(defn- ^:async path-exists?
  [p]
  (try
    (await (fsp/access p))
    true
    (catch :default _ false)))

(t/deftest ^:async concurrent-jobs-isolate-tempdirs-and-public-uris
  (let [area          (await (fsp/mkdtemp (path/join (os/tmpdir) "penpot-job-isolation-")))
        restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        ready         (deferred)
        hold-a        (deferred)
        hold-b        (deferred)
        tasks         (atom {})
        render        (^:async fn [{:keys [exports on-object tmpdir] :as task}]
                        (let [name (:name (first exports))
                              file (path/join tmpdir "rendered.png")]
                          (await (fsp/writeFile file name))
                          (swap! tasks assoc name task)
                          (when (= 2 (count @tasks)) ((:resolve ready) nil))
                          (await (:promise (if (= name "alpha") hold-a hold-b)))
                          (await (on-object {:path file :filename "rendered.png"}))))
        params        (fn [name public-uri]
                        {:exports [(assoc (one-shape name) :name name)]
                         :name name :public-uri public-uri})]
    (try
      (let [run-a (consumer/run-export render area {:job-id (uuid/next)}
                                       (params "alpha" "https://one.example/sub/"))
            run-b (consumer/run-export render area {:job-id (uuid/next)}
                                       (params "beta" "https://two.example/path/"))]
        (await (:promise ready))
        (let [task-a (get @tasks "alpha")
              task-b (get @tasks "beta")
              dir-a  (:tmpdir task-a)
              dir-b  (:tmpdir task-b)]
          (t/is (not= dir-a dir-b))
          (t/is (= area (path/dirname dir-a)))
          (t/is (= area (path/dirname dir-b)))
          (t/is (uri/uri? (:public-uri task-a)))
          (t/is (uri/uri? (:public-uri task-b)))
          (t/is (= "https://one.example/sub/" (str (:public-uri task-a))))
          (t/is (= "https://two.example/path/" (str (:public-uri task-b))))
          (t/is ((sm/validator renderer/schema:task) task-a))
          (t/is ((sm/validator renderer/schema:task) task-b))
          ((:resolve hold-a) nil)
          (await run-a)
          (t/is (false? (await (path-exists? dir-a))))
          (t/is (true? (await (path-exists? (path/join dir-b "rendered.png")))))
          ((:resolve hold-b) nil)
          (await run-b)
          (t/is (false? (await (path-exists? dir-b))))))
      (finally
        ((:resolve hold-a) nil)
        ((:resolve hold-b) nil)
        (restore-fetch)
        (await (fsp/rm area #js {:recursive true :force true}))))))

(t/deftest ^:async legacy-job-omits-public-uri
  (let [restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        captured      (atom nil)]
    (try
      (await (consumer/run-export (stub-render "rendered!" captured)
                                  (os/tmpdir) {:job-id (uuid/next)} (export-params)))
      (t/is (not (contains? @captured :public-uri)))
      (t/is (string? (:tmpdir @captured)))
      (t/is ((sm/validator renderer/schema:task) @captured))
      (t/is (= "complete-job" (last (steps-of))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async job-tempdir-survives-until-upload-finishes
  (let [area          (await (fsp/mkdtemp (path/join (os/tmpdir) "penpot-job-upload-")))
        restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        original      api/complete-job-with-artifact
        entered       (deferred)
        hold          (deferred)
        captured      (atom nil)
        render        (^:async fn [{:keys [tmpdir on-object]}]
                        (await (fsp/writeFile (path/join tmpdir "intermediate") "intermediate"))
                        (let [file (path/join tmpdir "rendered.png")]
                          (await (fsp/writeFile file "rendered"))
                          (await (on-object {:path file :filename "rendered.png"}))))]
    (set! api/complete-job-with-artifact
          (^:async fn [_ artifact]
            (reset! captured artifact)
            ((:resolve entered) nil)
            (await (:promise hold))
            {:action :run}))
    (try
      (let [run (consumer/run-export render area {:job-id (uuid/next)} (export-params))]
        (await (:promise entered))
        (let [artifact (:path @captured)
              dir      (path/dirname artifact)]
          (t/is (= area (path/dirname dir)))
          (t/is (= "rendered" (.toString (await (fsp/readFile artifact)))))
          (t/is (true? (await (path-exists? (path/join dir "intermediate")))))
          ((:resolve hold) nil)
          (await run)
          (t/is (false? (await (path-exists? dir))))))
      (finally
        ((:resolve hold) nil)
        (set! api/complete-job-with-artifact original)
        (restore-fetch)
        (await (fsp/rm area #js {:recursive true :force true}))))))

(t/deftest ^:async failed-render-cleans-untracked-intermediates-after-drain
  (let [area          (await (fsp/mkdtemp (path/join (os/tmpdir) "penpot-job-drain-")))
        restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        entered       (deferred)
        hold          (deferred)
        directory     (atom nil)
        render        (^:async fn [{:keys [tmpdir]}]
                        (reset! directory tmpdir)
                        (await (fsp/writeFile (path/join tmpdir "intermediate") "work"))
                        ((:resolve entered) nil)
                        (await (:promise hold))
                        (throw (ex-info "render failed after drain" {})))]
    (try
      (let [run (consumer/run-export render area {:job-id (uuid/next)} (export-params))]
        (await (:promise entered))
        (t/is (true? (await (path-exists? (path/join @directory "intermediate")))))
        ((:resolve hold) nil)
        (await run)
        (t/is (= "fail-job" (last (steps-of))))
        (t/is (= "render failed after drain" (get-in (call-of "fail-job") [:error :hint])))
        (t/is (false? (await (path-exists? @directory)))))
      (finally
        ((:resolve hold) nil)
        (restore-fetch)
        (await (fsp/rm area #js {:recursive true :force true}))))))

(t/deftest ^:async cancelled-render-cleans-its-job-directory
  (let [area          (await (fsp/mkdtemp (path/join (os/tmpdir) "penpot-job-cancel-")))
        restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        entered       (deferred)
        hold          (deferred)
        directory     (atom nil)
        job-id        (uuid/next)
        render        (^:async fn [{:keys [tmpdir check-cancelled]}]
                        (reset! directory tmpdir)
                        (await (fsp/writeFile (path/join tmpdir "intermediate") "work"))
                        ((:resolve entered) nil)
                        (await (:promise hold))
                        (check-cancelled))]
    (try
      (let [run (consumer/run-export render area {:job-id job-id} (export-params))]
        (await (:promise entered))
        (jobs/mark-cancelled job-id)
        (t/is (true? (await (path-exists? @directory))))
        ((:resolve hold) nil)
        (await run)
        (t/is (= :job-cancelled (get-in (call-of "fail-job") [:error :code])))
        (t/is (nil? (call-of "complete-job")))
        (t/is (false? (await (path-exists? @directory)))))
      (finally
        ((:resolve hold) nil)
        (restore-fetch)
        (await (fsp/rm area #js {:recursive true :force true}))))))

(t/deftest ^:async failed-upload-cleans-the-job-directory
  (let [area          (await (fsp/mkdtemp (path/join (os/tmpdir) "penpot-job-upload-fail-")))
        restore-fetch (fake-fetch (answer-with (uuid/next) (volatile! [])))
        original      api/complete-job-with-artifact
        captured      (atom nil)]
    (set! api/complete-job-with-artifact
          (fn [_ artifact]
            (reset! captured (:path artifact))
            (js/Promise.reject (js/Error. "upload failed"))))
    (try
      (await (consumer/run-export (stub-render "rendered!") area
                                  {:job-id (uuid/next)} (export-params)))
      (t/is (string? @captured))
      (t/is (= "fail-job" (last (steps-of))))
      (t/is (= "upload failed" (get-in (call-of "fail-job") [:error :hint])))
      (when @captured
        (t/is (false? (await (path-exists? (path/dirname @captured))))))
      (finally
        (set! api/complete-job-with-artifact original)
        (restore-fetch)
        (await (fsp/rm area #js {:recursive true :force true}))))))
