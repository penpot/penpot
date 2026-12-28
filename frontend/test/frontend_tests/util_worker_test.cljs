;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util-worker-test
  (:require
   [app.util.worker :as uw]
   [app.worker.messages :as wm]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]))

(defn- make-worker
  "Returns a worker whose replies are pushed by hand, and an atom with the
  id of the last message sent to it."
  []
  (let [sent    (atom nil)
        stream  (rx/subject)
        posted  (fn [data _transfer]
                  (reset! sent (:sender-id (wm/decode data))))]
    [(uw/->Worker #js {:postMessage posted} stream) stream sent]))

(defn- run-ask
  [ask-fn reply-fn]
  (let [[worker stream sent] (make-worker)
        result               (atom {:values [] :completed false :failed false})]
    (rx/sub! (ask-fn worker {:cmd :test})
             #(swap! result update :values conj %)
             #(swap! result assoc :failed true)
             #(swap! result assoc :completed true))
    (doseq [reply (reply-fn @sent)]
      (rx/push! stream reply))
    @result))

(t/deftest ask-completes-when-the-worker-replies-with-an-error
  (t/is (= {:values [] :completed true :failed false}
           (run-ask uw/ask!
                    (fn [id]
                      [{:reply-to id
                        :error {:type :worker-error :code :unhandled-error}}])))
        "a failed reply ends the stream instead of leaving it open"))

(t/deftest ask-many-completes-when-the-worker-replies-with-an-error
  (t/is (= {:values [:first] :completed true :failed false}
           (run-ask uw/ask-many!
                    (fn [id]
                      [{:reply-to id :payload :first}
                       {:reply-to id
                        :error {:type :worker-error :code :unhandled-error}}])))
        "values before the error arrive, then the stream ends"))

(t/deftest ask-emits-the-payload-of-a-successful-reply
  (t/is (= {:values [:done] :completed true :failed false}
           (run-ask uw/ask!
                    (fn [id]
                      [{:reply-to id :payload :done}])))))

(defn- fake-worker-class
  "A `Worker` constructor that records its listeners and the last message
  posted to it."
  [listeners posted]
  (fn [_path]
    (this-as this
             (set! (.-addEventListener this)
                   (fn [type listener] (swap! listeners assoc type listener)))
             (set! (.-postMessage this)
                   (fn [data _transfer] (reset! posted (wm/decode data))))
             this)))

(t/deftest init-reports-an-error-reply-and-ends-the-ask
  (let [listeners (atom {})
        posted    (atom nil)
        reported  (atom [])
        result    (atom {:values [] :completed false :failed false})
        error     {:type "worker-error" :hint "boom"}
        original  (.-Worker js/globalThis)]
    (set! (.-Worker js/globalThis) (fake-worker-class listeners posted))
    (try
      (let [worker (uw/init "worker.js" #(swap! reported conj %))]
        (rx/sub! (uw/ask! worker {:cmd :test})
                 #(swap! result update :values conj %)
                 #(swap! result assoc :failed true)
                 #(swap! result assoc :completed true))
        ((get @listeners "message")
         #js {:data (wm/encode {:reply-to (:sender-id @posted) :error error})})
        (t/is (= [error] @reported) "the error is still reported")
        (t/is (= {:values [] :completed true :failed false} @result)
              "the caller's stream ends"))
      (finally
        (set! (.-Worker js/globalThis) original)))))
