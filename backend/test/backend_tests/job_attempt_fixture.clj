;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.job-attempt-fixture
  (:require
   [app.config :as cf]
   [app.jobs :as jobs]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(defn submit-and-claim
  [job-name queue params]
  (let [id  (jobs/submit th/*system* {::jobs/name job-name
                                      ::jobs/queue queue
                                      ::jobs/params params})
        job (jobs/claim th/*system* {:tenant (cf/get :tenant)
                                     :queue queue
                                     :names [job-name]})]
    (assert (= id (:id job)) "expected to claim the submitted job")
    id))

(defn claim-with-expired-lease
  "Model a GC handler still running before the controller interrupts it."
  [job-name params]
  (let [id (submit-and-claim job-name :maintenance params)]
    (th/db-exec-one! ["UPDATE job SET lease_until = clock_timestamp() WHERE id = ?" id])
    id))

(defn interrupt-gc-after-first-batch
  [id params]
  (let [signal (InterruptedException.)]
    (t/is (identical? signal
                      (try
                        (th/run-claimed-handler th/*system* id params (fn [_] (throw signal)))
                        (catch InterruptedException cause cause))))))

(defn run-with-revocation
  "Run a handler that pauses at the supplied barrier until cancellation commits
  on another connection. Return the handler's exception, if any."
  [job-id handler]
  (let [entered (promise)
        resume  (promise)
        pause   (fn []
                  (deliver entered true)
                  (when-not (deref resume 5000 false)
                    (throw (ex-info "timed out waiting for cancellation" {}))))
        result  (future
                  (try
                    (handler pause)
                    nil
                    (catch Exception cause
                      cause)))]
    (try
      (when-not (deref entered 5000 false)
        (throw (ex-info "handler did not reach the cancellation barrier" {})))
      (t/is (= 1 (jobs/cancel th/*system* job-id)))
      (finally
        (deliver resume true)))
    (let [outcome (deref result 5000 ::timeout)]
      (when (= ::timeout outcome)
        (throw (ex-info "handler did not stop after cancellation" {})))
      outcome)))
