;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-branch-reviews-test
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.persistence :as dwp]
   [app.main.data.workspace.branch-reviews :as dwbr]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private file-id (uuid/next))

(defn- make-store
  [state]
  (ptk/store {:state (merge {:current-file-id file-id} state)
              :on-error (fn [cause] (t/is false (str cause)))}))

(defn- open-review
  "A branch review row of the open file, as `:get-branch-review` answers."
  [id]
  {:id id :source-file-id file-id :status "open" :title "Login form"})

(defn- nav-stub
  []
  (mock/stub (fn [& args] (ptk/data-event ::nav args))))

(defn- refusing-cmd
  "Fake `rp/cmd!` that refuses every command with `code`."
  [code]
  (mock/stub (fn [_ _]
               (rx/throw (ex-info "refused" {:type :validation :code code})))))

;;; --- The review context only takes answers about itself ---

(t/deftest ^:async a-preview-answer-after-leaving-the-file-is-dropped
  (let [pr-id  (uuid/next)
        answer (rx/subject)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [_ _] answer))
              rt/nav  (nav-stub)}
             (let [store (make-store {})]
               (ptk/emit! store (dwbr/initialize-branch-review-preview pr-id))
               (await (async/wait-for-store
                       store #(= :loading (get-in @store [:workspace-pr-preview :status]))
                       "the review context starts loading"))
               (ptk/emit! store (dwbr/exit-branch-review-preview))
               (await (async/wait-for-store
                       store #(nil? (:workspace-pr-preview @store))
                       "leaving drops the review context"))
               (rx/push! answer (open-review pr-id))
               (rx/end! answer)
               (await (async/settle))
               (t/is (nil? (:workspace-pr-preview @store))
                     "the answer does not bring back a review the user left")
               (rx/dispose! store))))))

(t/deftest ^:async a-refresh-answer-for-another-review-is-dropped
  (let [shown-id (uuid/next)
        other-id (uuid/next)
        answers  {shown-id (rx/subject)
                  other-id (rx/subject)}]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [_ params] (get answers (:id params))))}
             (let [store (make-store {:workspace-pr-preview {:pr-id shown-id
                                                             :status :loaded
                                                             :info (open-review shown-id)}})]
               (ptk/emit! store (dwbr/refresh-branch-review-preview-info shown-id))
               ;; another review of the same file opens before the refresh answers
               (ptk/emit! store (dwbr/initialize-branch-review-preview other-id))
               (await (async/wait-for-store
                       store #(= other-id (get-in @store [:workspace-pr-preview :pr-id]))
                       "the other review is shown"))
               (rx/push! (get answers shown-id) (assoc (open-review shown-id) :title "Stale"))
               (rx/end! (get answers shown-id))
               (await (async/settle))
               (t/is (= {:pr-id other-id :status :loading} (:workspace-pr-preview @store))
                     "the answer about the first review does not land on the second")
               (rx/dispose! store))))))

;;; --- Refusals say why ---

(t/deftest ^:async closing-a-review-closed-meanwhile-says-so
  (await (mock/with-mocks*
           {rp/cmd! (refusing-cmd :branch-review-not-open)}
           (let [store (make-store {})]
             (ptk/emit! store (dwbr/close-branch-review (uuid/next)))
             (await (async/wait-for-store
                     store #(some? (:notification @store)) "the refusal is shown"))
             (t/is (= :warning (get-in @store [:notification :level])))
             (t/is (= "workspace.branch-review.preview.unavailable"
                      (get-in @store [:notification :content])))
             (rx/dispose! store)))))

(t/deftest ^:async editing-a-review-of-a-gone-branch-says-so
  (await (mock/with-mocks*
           {rp/cmd! (refusing-cmd :branch-not-found)}
           (let [store (make-store {})]
             (ptk/emit! store (dwbr/update-branch-review (uuid/next) {:title "Renamed"}))
             (await (async/wait-for-store
                     store #(some? (:notification @store)) "the refusal is shown"))
             (t/is (= :warning (get-in @store [:notification :level])))
             (t/is (= "workspace.branch-review.lifecycle.branch-gone"
                      (get-in @store [:notification :content])))
             (rx/dispose! store)))))

(t/deftest ^:async an-unknown-refusal-keeps-the-generic-message
  (await (mock/with-mocks*
           {rp/cmd! (refusing-cmd :reviewer-not-team-member)}
           (let [store (make-store {})]
             (ptk/emit! store (dwbr/submit-review (uuid/next) "approved" nil))
             (await (async/wait-for-store
                     store #(some? (:notification @store)) "the refusal is shown"))
             (t/is (= :error (get-in @store [:notification :level])))
             (t/is (= "workspace.branch-review.lifecycle.error"
                      (get-in @store [:notification :content])))
             (rx/dispose! store)))))

;;; --- A review of the open branch starts from its saved changes ---

(t/deftest ^:async a-review-whose-save-fails-reports-it
  (let [branch-id (uuid/next)
        commands  (atom [])
        causes    (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error
              (mock/stub (fn [& _]
                           (rx/throw (ex-info "Changes could not be saved"
                                              {:type :persistence :code :save-failed}))))
              rp/cmd!
              (mock/stub (fn [cmd _]
                           (swap! commands conj cmd)
                           (rx/of {})))}
             (let [store (make-store {:workspace-branch-context
                                      {:file-id file-id
                                       :loaded? true
                                       :info {:id branch-id :branch-file-id file-id}}})]
               (ptk/emit! store (dwbr/create-branch-review
                                 branch-id
                                 {:title "Review me"}
                                 {:on-success (fn [] (t/is false "no review is created"))
                                  :on-error   #(swap! causes conj %)}))
               (await (async/wait-for #(seq @causes) "the dialog learns the save failed"))
               (t/is (= :persistence (:type (ex-data (first @causes)))))
               (t/is (not-any? #{:create-branch-review} @commands)
                     "a review of the branch without its unsaved changes is never asked for")
               (rx/dispose! store))))))

(t/deftest ^:async the-dashboard-asks-now-and-then-for-the-reviews-that-wait
  (let [asked   (atom 0)
        visible (atom true)]
    (await
     (mock/with-mocks*
       {dwbr/enabled? (constantly true)
        rp/cmd!       (mock/stub (fn [cmd _]
                                   (when (= :get-profile-review-requests cmd) (swap! asked inc))
                                   (rx/of [])))}
       (let [store (make-store {})
             pause #(js/Promise. (fn [resolve] (js/setTimeout resolve 60)))]
         (ptk/emit! store (dwbr/watch-pending-reviews (uuid/next) 10 #(deref visible)))
         (await (async/wait-for #(>= @asked 3) "it asks at once, then again"))
         (reset! visible false)
         (let [seen @asked]
           (await (pause))
           (t/is (<= (- @asked seen) 1) "a window out of sight does not ask"))
         (reset! visible true)
         (ptk/emit! store (dwbr/stop-watching-pending-reviews))
         (let [seen @asked]
           (await (pause))
           (t/is (= seen @asked) "once stopped it asks no more"))
         (rx/dispose! store))))))
