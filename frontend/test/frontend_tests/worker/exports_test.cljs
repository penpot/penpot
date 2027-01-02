;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.worker.exports-test
  (:require
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.worker.exports :as wexports]
   [app.worker.wasm :as wwasm]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]))

;; Record order inside `work`: `submit` starts before any subscriber, so
;; tapping the returned bus can miss values. Plain Promise (not promesa):
;; `await` + promesa crashed the full suite in Node.
(t/deftest ^:async submit-runs-jobs-serially
  (let [order (atom [])]
    (await
     (js/Promise.
      (fn [resolve reject]
        (let [timer (js/setTimeout
                     #(reject (js/Error. "submit queue timed out"))
                     2000)]
          (wwasm/submit
           (fn []
             (swap! order conj :a-start)
             (rx/concat
              (rx/of :a-start)
              (->> (rx/of :a-end)
                   (rx/delay 20)
                   (rx/tap #(swap! order conj :a-end))))))
          (wwasm/submit
           (fn []
             (swap! order conj
                    {:b-sees-a-start (boolean (some #{:a-start} @order))
                     :b-sees-a-end (boolean (some #{:a-end} @order))})
             (swap! order conj :b-end)
             (->> (rx/of :b-end)
                  (rx/finalize
                   (fn []
                     (js/clearTimeout timer)
                     (resolve nil))))))))))
    (t/is (= [:a-start :a-end
              {:b-sees-a-start true :b-sees-a-end true}
              :b-end]
             @order)
          "job B starts only after job A has finished")))

(t/deftest ^:async submit-survives-a-job-that-throws
  (let [result (atom nil)]
    (await
     (js/Promise.
      (fn [resolve reject]
        (let [timer (js/setTimeout
                     #(reject (js/Error. "submit queue timed out"))
                     2000)]
          (rx/sub! (wwasm/submit #(throw (js/Error. "boom")))
                   (fn [_])
                   (fn [cause]
                     (swap! result assoc :failed (ex-message cause))))
          (wwasm/submit
           (fn []
             (swap! result assoc :next-ran true)
             (rx/finalize (fn []
                            (js/clearTimeout timer)
                            (resolve nil))
                          (rx/empty))))))))
    (t/is (= {:failed "boom" :next-ran true} @result)
          "the throwing job errors its own bus and the next job still runs")))

(defn- get-media-consumer
  []
  (some->> (cf/resolve-file-media {:id (uuid/next)})
           (re-find #"file-id=([^&]+)")
           second
           parse-uuid))

(t/deftest ^:async cancelling-the-listener-does-not-release-the-running-consumer
  (let [a        (uuid/next)
        c        (uuid/next)
        reading  (rx/subject)
        next-job (rx/subject)
        bus      (wwasm/submit (uuid/next) a (fn [] reading))
        listener (rx/sub! bus identity)
        pending  (wwasm/submit (uuid/next) c (fn [] next-job))
        after    (atom :waiting)
        last-bus (wwasm/submit (fn []
                                 (reset! after (get-media-consumer))
                                 (rx/empty)))]
    (rx/dispose! listener)
    (t/is (= a (get-media-consumer)))
    (rx/end! reading)
    (await (async/wait-for #(= c (get-media-consumer)) "the next job starts"))
    (t/is (= :waiting @after))
    (rx/end! next-job)
    (await (async/observe pending))
    (await (async/observe last-bus))
    (t/is (nil? @after))
    (t/is (nil? (get-media-consumer)))))

(defn- ^:async check-failed-job
  [work]
  (let [file-id (uuid/next)
        failure (atom nil)
        bus     (wwasm/submit (uuid/next) file-id
                              (fn []
                                (t/is (= file-id (get-media-consumer)))
                                (work)))]
    (await (async/observe bus :on-error #(reset! failure (ex-message %))))
    (t/is (= "failed" @failure))
    (t/is (nil? (get-media-consumer)))))

(t/deftest ^:async a-throw-while-building-the-job-clears-the-consumer
  (await (check-failed-job #(throw (js/Error. "failed")))))

(t/deftest ^:async an-async-error-clears-the-consumer
  (await (check-failed-job #(->> (rx/throw (js/Error. "failed"))
                                 (rx/observe-on :async)))))

(t/deftest single-export-filename-does-not-repeat-suffix
  (t/is (= "Ellipseabc.svg"
           (wexports/local-export-filename
            :single {:name "Ellipseabc" :suffix "abc" :type :svg} nil)))
  (t/is (= "Ellipse.png"
           (wexports/local-export-filename
            :single {:name "Ellipse" :suffix nil :type :png} nil))))

(t/deftest cancel-job-is-visible-to-cancelled
  (let [job-id (uuid/next)]
    (t/is (false? (wwasm/cancelled? job-id)))
    (wwasm/cancel-job job-id)
    (t/is (true? (wwasm/cancelled? job-id)))
    (wwasm/clear-cancel job-id)
    (t/is (false? (wwasm/cancelled? job-id)))))

;; After a macrotask yield (as between PDF pages), `cancelled?` still holds.
(t/deftest ^:async cancel-is-honored-after-async-yield
  (let [job-id (uuid/next)
        steps  (atom [])]
    (swap! steps conj :page-1)
    (wwasm/cancel-job job-id)
    (await (async/settle))
    (if (wwasm/cancelled? job-id)
      (swap! steps conj :stopped)
      (swap! steps conj :page-2))
    (t/is (= [:page-1 :stopped] @steps))
    (wwasm/clear-cancel job-id)))
