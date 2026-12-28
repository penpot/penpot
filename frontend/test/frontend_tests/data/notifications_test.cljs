;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.notifications-test
  (:require
   [app.main.data.notifications :as ntf]
   [app.main.router :as rt]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private editor-state
  {:route {:data {:name :workspace} :query-params {:file-id "a"}}
   :workspace-load-id :opening-a})

(defn- toast
  [content & {:as options}]
  (ntf/show (assoc options :content content :type :toast)))

(defn- contents
  [state]
  (mapv :content (:editor-notifications state)))

(t/deftest different-editor-notices-remain-visible-together
  (let [store (ptk/store {:state editor-state})]
    (try
      (ptk/emit! store (toast "Retry" :tag :persistence-reconciliation-failed
                              :links [{:label "Retry" :callback identity}])
                 (toast "Library rejected" :tag :library-save-rejected))
      (t/is (= ["Retry" "Library rejected"] (contents @store)))
      (ptk/emit! store (ntf/hide :tag :library-save-rejected))
      (t/is (= ["Retry"] (contents @store)))
      (finally
        (rx/dispose! store)))))

(t/deftest the-fifth-notice-does-not-remove-an-active-retry
  (let [store (ptk/store {:state editor-state})]
    (try
      (ptk/emit! store (toast "Retry" :tag :persistence-reconciliation-failed
                              :links [{:label "Retry" :callback identity}])
                 (toast "First")
                 (toast "Second")
                 (toast "Third")
                 (toast "Fourth"))
      (t/is (= ["Retry" "Second" "Third" "Fourth"] (contents @store)))
      (finally
        (rx/dispose! store)))))

(t/deftest retry-can-enter-a-full-stack-of-report-links
  (let [links [{:label "Report" :callback identity}]
        store (ptk/store {:state editor-state})]
    (try
      (ptk/emit! store (toast "Report 1" :links links)
                 (toast "Report 2" :links links)
                 (toast "Report 3" :links links)
                 (toast "Report 4" :links links)
                 (toast "Retry" :priority :recovery :links [{:label "Retry" :callback identity}])
                 (toast "Library rejected"))
      (t/is (= ["Report 2" "Report 3" "Report 4" "Retry"] (contents @store)))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async an-expired-or-stale-instance-cannot-hide-its-replacement
  (let [timers (atom {})
        store  (ptk/store {:state editor-state})]
    (try
      (await
       (mock/with-mocks*
         {rx/timer (mock/stub (fn [ms]
                                (let [signal (rx/subject)]
                                  (swap! timers assoc ms signal)
                                  signal)))}
         (ptk/emit! store (toast "Original" :tag :same :timeout 1)
                    (toast "Other notice" :timeout 2))
         (let [old-id (::ntf/id (first (ntf/get-editor-notifications @store)))]
           (ptk/emit! store (toast "Replacement" :tag :same :timeout 3)
                      (ntf/hide :id old-id)
                      (ntf/hide :tag :unrelated))
           (rx/push! (get @timers 1) :tick)
           (t/is (= ["Other notice" "Replacement"] (contents @store)))
           (rx/push! (get @timers 2) :tick)
           (t/is (= ["Replacement"] (contents @store)))
           (rx/push! (get @timers 3) :tick)
           (t/is (empty? (contents @store))))))
      (finally
        (rx/dispose! store)))))

(t/deftest navigation-requests-and-page-changes-keep-the-current-retry
  (let [store (ptk/store {:state editor-state})]
    (try
      (ptk/emit! store (toast "Retry")
                 (ptk/data-event ::rt/navigate {:id :dashboard-recent})
                 (rt/navigated (assoc-in (:route editor-state) [:query-params :page-id] "other") false))
      (t/is (= ["Retry"] (contents @store)))
      (ptk/emit! store (rt/navigated (assoc-in (:route editor-state) [:query-params :file-id] "b") false)
                 (toast "New file"))
      (t/is (= ["New file"] (contents @store)))
      (finally
        (rx/dispose! store)))))

(t/deftest inline-notices-keep-their-own-slot-and-a-global-close-clears-both
  (let [store (ptk/store {:state editor-state})]
    (try
      (ptk/emit! store (toast "Retry")
                 (ntf/dialog :content "First dialog")
                 (ntf/dialog :content "Second dialog"))
      (t/is (= "Second dialog" (get-in @store [:notification :content])))
      (t/is (= ["Retry"] (contents @store)))
      (ptk/emit! store (ntf/hide))
      (t/is (empty? (ntf/get-notifications @store)))
      (finally
        (rx/dispose! store)))))

(t/deftest outside-the-editor-toasts-still-replace-one-another
  (let [store (ptk/store {:state {:route {:data {:name :dashboard-recent}}}})]
    (try
      (ptk/emit! store (toast "First") (toast "Second"))
      (t/is (= ["Second"] (mapv :content (ntf/get-notifications @store))))
      (t/is (empty? (contents @store)))
      (finally
        (rx/dispose! store)))))
