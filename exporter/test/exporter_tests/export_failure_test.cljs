;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.export-failure-test
  (:require
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.handlers.export :as export]
   [app.handlers.resources :as rsc]
   [app.jobs :as jobs]
   [app.jobs.utils :as job.utils]
   [app.redis :as redis]
   [app.renderer.bitmap :as bitmap]
   [app.renderer.pdf :as pdf]
   [app.util.shell :as sh]
   [app.wasm.pool :as pool]
   [cljs.test :as t :include-macros true]
   [exporter-tests.async-helpers :refer [next-turn]]
   [promesa.core :as p]))

(defn- export-params
  [backend]
  (let [file-id (uuid/next)
        page-id (uuid/next)
        frame   (fn [name]
                  {:file-id file-id :page-id page-id :object-id (uuid/next) :name name})
        shape   (fn [scale]
                  (assoc (frame "Shape") :type :png :scale scale :suffix ""))]
    {:profile-id (uuid/next)
     :cmd (if (= :pdf backend) :export-frames :export-shapes)
     :is-wasm (= :wasm backend)
     :exports (case backend
                :pdf (mapv #(frame (str "Frame " %)) (range 51))
                :next [(assoc (shape 1) :name "Next")]
                [(shape 1) (shape 2)])}))

(defn- stub-render
  [{:keys [gates calls]} worker {:keys [name type scale objects]} on-object]
  (let [part (cond
               (= "Next" name) :next
               (= :pdf type) (if (= 50 (count objects)) :a :b)
               (= 1 scale) :a
               :else :b)]
    (swap! calls update :renders conj [part (count objects) worker])
    (p/then (get gates part)
            (fn [_]
              (doseq [{:keys [id] :as object} objects]
                (on-object (assoc object :path (str "/rendered/" id))))
              (swap! calls update :completed conj part)
              nil))))

(defn- install-stubs
  [{:keys [calls gates] :as env}]
  (let [config         cf/config
        redis-client   @redis/client
        worker-pool    @pool/pool
        release-job    jobs/release!
        track-path     job.utils/track!
        render-bitmap  bitmap/render
        render-pdf     pdf/render
        render-worker  pool/render-on
        schedule       sh/schedule-deletion
        tempfile       sh/tempfile
        run-cmd        sh/run-cmd!
        move-file      sh/move!
        stat           sh/stat
        create-zip     rsc/create-zip
        add-to-zip     rsc/add-to-zip
        close-zip      rsc/close-zip
        upload         rsc/upload-resource
        resolved-nil   (fn [& _] (p/resolved nil))
        render-browser (partial stub-render env nil)]
    (set! cf/config (assoc config
                           :exporter-max-concurrent-jobs 1
                           :exporter-max-jobs-per-profile 1
                           :exporter-queue-max 1
                           :wasm-worker-pool-max 1))
    (reset! redis/client
            #js {:hset resolved-nil
                 :expire resolved-nil
                 :publish (fn [_ payload]
                            (swap! calls update :updates conj (transit/decode-str payload))
                            (p/resolved nil))})
    (reset! pool/pool
            #js {:acquire (fn []
                            (swap! calls update :pool conj [:acquire ::worker])
                            (p/resolved ::worker))
                 :release (fn [worker]
                            (swap! calls update :pool conj [:release worker])
                            (p/resolved nil))
                 :destroy (fn [worker]
                            (swap! calls update :pool conj [:destroy worker])
                            (:discard gates))})
    (set! jobs/release! (fn [id]
                          (release-job id)
                          (swap! calls update :released conj id)))
    (set! job.utils/track! (fn [_ path] path))
    (set! bitmap/render render-browser)
    (set! pdf/render render-browser)
    (set! pool/render-on (fn [worker params on-object _opts]
                           (stub-render env worker params on-object)))
    (set! sh/schedule-deletion (fn
                                 ([path] path)
                                 ([path _] path)))
    (set! sh/tempfile (fn [& _] "/joined.pdf"))
    (set! sh/run-cmd! (fn [_ & _args] (p/resolved nil)))
    (set! sh/move! resolved-nil)
    (set! sh/stat (fn [_] (p/resolved {:size 100})))
    (set! rsc/create-zip (fn [& _] [::zip ::out]))
    (set! rsc/add-to-zip (constantly nil))
    (set! rsc/close-zip resolved-nil)
    (set! rsc/upload-resource (fn [_ resource]
                                (swap! calls update :uploads conj (:id resource))
                                (p/resolved (assoc resource :uri "https://example.test/export"))))
    (fn []
      (set! rsc/upload-resource upload)
      (set! rsc/close-zip close-zip)
      (set! rsc/add-to-zip add-to-zip)
      (set! rsc/create-zip create-zip)
      (set! sh/stat stat)
      (set! sh/move! move-file)
      (set! sh/run-cmd! run-cmd)
      (set! sh/tempfile tempfile)
      (set! sh/schedule-deletion schedule)
      (set! pool/render-on render-worker)
      (set! pdf/render render-pdf)
      (set! bitmap/render render-bitmap)
      (set! job.utils/track! track-path)
      (set! jobs/release! release-job)
      (reset! pool/pool worker-pool)
      (reset! redis/client redis-client)
      (set! cf/config config))))

(defn- submit
  [{:keys [submitted]} backend]
  (let [created (-> (export/create-job! "test-token" (export-params backend))
                    (p/then (fn [{:keys [pending] :as export}]
                              (assoc export :outcome
                                     (p/hmap (fn [resource cause] {:resource resource :cause cause})
                                             pending)))))]
    (swap! submitted conj (p/handle created (fn [export _] (:outcome export))))
    created))

(defn- with-export-test
  [done run]
  (let [env     {:gates {:a (p/deferred)
                         :b (p/deferred)
                         :next (p/deferred)
                         :discard (p/deferred)}
                 :calls (atom {:updates [] :uploads [] :released [] :renders [] :completed [] :pool []})
                 :submitted (atom [])}
        restore (install-stubs env)]
    (-> (p/timeout (p/do (run env)) 5000)
        (p/handle (fn [_ cause]
                    (when cause
                      (t/is (nil? cause) (str cause)))
                    ;; Unblock queued work and stragglers before restoring global vars,
                    ;; including when the scenario exits before opening its gates.
                    (p/do
                      (doseq [gate (vals (:gates env))]
                        (p/resolve gate))
                      (p/timeout (p/all @(:submitted env)) 5000)
                      (next-turn))))
        (p/catch (fn [cause]
                   (t/is (nil? cause) (str "Exporter test cleanup: " cause))))
        (p/finally (fn [_ _]
                     (restore)
                     (done))))))

(defn- get-updates
  [calls export]
  (filter #(and (= :export-update (:type %))
                (= (get-in export [:job :id]) (:job-id %)))
          (:updates @calls)))

(defn- get-terminal-updates
  [calls export]
  (filter #(contains? #{"ended" "error" "cancelled"} (:status %))
          (get-updates calls export)))

(defn- release-count
  [calls export]
  (count (filter #{(get-in export [:job :id])} (:released @calls))))

(defn- upload-count
  [calls export]
  (count (filter #{(get-in export [:resource :id])} (:uploads @calls))))

(defn- assert-running
  [calls export]
  (t/is (p/pending? (:pending export)))
  (t/is (empty? (get-terminal-updates calls export)))
  (t/is (zero? (release-count calls export)))
  (t/is (zero? (upload-count calls export))))

(defn- assert-error
  [calls export cause]
  (t/is (= [{:status "error" :cause (ex-message cause)}]
           (mapv #(select-keys % [:status :cause]) (get-terminal-updates calls export))))
  (t/is (identical? cause (:cause (p/extract (:outcome export)))))
  (t/is (= 1 (release-count calls export)))
  (t/is (zero? (upload-count calls export))))

(defn- assert-parallel-renders
  [calls backend]
  (t/is (= [[:a (if (= :pdf backend) 50 1) nil] [:b 1 nil]]
           (:renders @calls))))

(defn- first-render-fails
  [{:keys [gates calls] :as env} backend]
  (let [cause (js/Error. "Render A failed")]
    (p/let [export (submit env backend)
            next   (submit env :next)
            _      (next-turn)]
      (assert-parallel-renders calls backend)
      (t/is (empty? (get-updates calls next)) "The next job is queued")
      (p/reject (:a gates) cause)
      (p/let [_ (next-turn)]
        (t/is (p/pending? (:b gates)))
        (t/is (= ["running"] (mapv :status (get-updates calls next)))
              "The next job has the slot before render B settles")
        (t/is (= [:next 1 nil] (last (:renders @calls))))
        (assert-error calls export cause)

        (p/resolve (:b gates))
        (p/let [_ (next-turn)]
          (t/is (= [:b] (:completed @calls)))
          (assert-error calls export cause)
          (t/is (= ["running"] (mapv :status (get-updates calls next)))))))))

(defn- second-render-fails
  [{:keys [gates calls] :as env} backend first-failure]
  (let [second-failure (js/Error. "Render B failed")]
    (p/let [export (submit env backend)
            _      (next-turn)]
      (assert-parallel-renders calls backend)
      (p/reject (:b gates) second-failure)
      (p/let [_ (next-turn)]
        (t/is (p/rejected? (:b gates)))
        (t/is (p/pending? (:a gates)))
        (assert-running calls export)
        (if first-failure
          (p/reject (:a gates) first-failure)
          (p/resolve (:a gates)))
        (p/let [_ (next-turn)]
          (assert-error calls export (or first-failure second-failure)))))))

(defn- both-renders-succeed
  [{:keys [gates calls] :as env} backend]
  (p/let [export (submit env backend)
          _      (next-turn)]
    (if (= :wasm backend)
      (t/is (= [[:a 1 ::worker]] (:renders @calls)))
      (assert-parallel-renders calls backend))
    (p/resolve (:a gates))
    (p/let [_ (next-turn)]
      (when (= :wasm backend)
        (t/is (= [[:a 1 ::worker] [:b 1 ::worker]] (:renders @calls)))
        (t/is (= [[:acquire ::worker]] (:pool @calls))))
      (assert-running calls export)
      (p/resolve (:b gates))
      (p/let [_ (next-turn)]
        (t/is (= 1 (upload-count calls export)))
        (t/is (= ["ended"] (mapv :status (get-terminal-updates calls export))))
        (t/is (= (get-in export [:resource :id])
                 (get-in (p/extract (:outcome export)) [:resource :id])))
        (t/is (= 1 (release-count calls export)))
        (when (= :wasm backend)
          (t/is (= [[:acquire ::worker] [:release ::worker]] (:pool @calls))))))))

(t/deftest browser-shapes-release-the-slot-on-the-first-render-failure
  (t/async done
    (with-export-test done #(first-render-fails % :shapes))))

(t/deftest browser-pdf-releases-the-slot-on-the-first-partition-failure
  (t/async done
    (with-export-test done #(first-render-fails % :pdf))))

(t/deftest browser-shapes-report-the-first-error-in-input-order
  (t/async done
    (with-export-test done #(second-render-fails % :shapes (js/Error. "Render A failed")))))

(t/deftest browser-pdf-reports-the-first-error-in-input-order
  (t/async done
    (with-export-test done #(second-render-fails % :pdf (js/Error. "Render A failed")))))

(t/deftest browser-shapes-report-the-second-error-if-the-first-render-succeeds
  (t/async done
    (with-export-test done #(second-render-fails % :shapes nil))))

(t/deftest browser-pdf-reports-the-second-error-if-the-first-partition-succeeds
  (t/async done
    (with-export-test done #(second-render-fails % :pdf nil))))

(t/deftest browser-shapes-upload-once-after-both-renders-succeed
  (t/async done
    (with-export-test done #(both-renders-succeed % :shapes))))

(t/deftest browser-pdf-uploads-once-after-both-partitions-succeed
  (t/async done
    (with-export-test done #(both-renders-succeed % :pdf))))

(t/deftest wasm-shapes-upload-once-after-both-renders-succeed
  (t/async done
    (with-export-test done #(both-renders-succeed % :wasm))))

(t/deftest wasm-shapes-discard-the-worker-before-releasing-the-job-slot
  (t/async done
    (with-export-test
      done
      (fn [{:keys [gates calls] :as env}]
        (let [cause (js/Error. "Render A failed")]
          (p/let [export (submit env :wasm)
                  next   (submit env :next)
                  _      (next-turn)]
            (t/is (= [[:a 1 ::worker]] (:renders @calls)) "The serializer has not started B")
            (t/is (empty? (get-updates calls next)))
            (p/reject (:a gates) cause)
            (p/let [_ (next-turn)]
              (t/is (= [[:acquire ::worker] [:destroy ::worker]] (:pool @calls)))
              (t/is (p/pending? (:discard gates)))
              (t/is (empty? (get-updates calls next)) "The next job still has no slot")
              (assert-running calls export)

              (p/resolve (:discard gates))
              (p/let [_ (next-turn)]
                (t/is (= [[:acquire ::worker] [:destroy ::worker]] (:pool @calls)))
                (t/is (= ["running"] (mapv :status (get-updates calls next))))
                (t/is (= [:next 1 nil] (last (:renders @calls))))
                (assert-error calls export cause)))))))))
