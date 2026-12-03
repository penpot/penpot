;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY LTD

(ns frontend-tests.data.exports-contract-test
  "The payload of `create-export-assets-job` must match the shared
  contract (`app.common.export/schema:params`, closed): the backend
  rejects anything else with a params-validation error the user only
  sees as a failed export. These tests validate the items the callers
  build, so a UI flag cannot slip into the wire again."
  (:require
   [app.common.export :as export]
   [app.common.schema :as sm]
   [app.common.uuid :as uuid]
   [app.main.data.exports.assets :as de]
   [app.main.data.exports.wasm :as wasm-exports]
   [app.main.data.helpers :as helpers]
   [app.main.data.jobs :as jobs]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as persistence]
   [app.main.data.workspace.clipboard :as clipboard]
   [app.main.features :as features]
   [app.main.repo :as repo]
   [app.util.clipboard :as cb]
   [app.util.http :as http]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- valid?
  [params]
  (sm/validate export/schema:params params))

(defn- ids
  []
  [(uuid/next) (uuid/next) (uuid/next)])

(t/deftest image-export-matches-the-contract
  (let [[file-id page-id object-id] (ids)
        item (clipboard/image-export file-id page-id object-id)]
    (t/is (valid? {:exports [item]}))
    (t/testing "the name is filled from the object id, never left blank"
      (t/is (= (str object-id) (:name item))))
    (t/testing "and the clipboard flow sends exactly this item"
      (t/is (= :png (:type item)))
      (t/is (= 2 (:scale item))))))

(t/deftest a-ui-flag-is-not-part-of-the-contract
  (let [[file-id page-id object-id] (ids)
        item (assoc (clipboard/image-export file-id page-id object-id)
                    :enabled true)]
    (t/testing "the closed schema refuses the flag the dialog keeps"
      (t/is (not (valid? {:exports [item]}))))))

(t/deftest frames-items-match-the-contract
  (let [[file-id page-id object-id] (ids)
        item (de/normalize-export {:file-id   file-id
                                   :page-id   page-id
                                   :object-id object-id
                                   :type      :pdf
                                   :suffix    ""
                                   :scale     1
                                   :name      "Frame 1"})]
    (t/is (valid? {:exports [item] :kind :frames}))))

(defn- ^:async check-clipboard-response
  [local? response expected-success?]
  (let [file-id (uuid/next)
        page-id (uuid/next)
        object-id (uuid/next)
        job-id (uuid/next)
        blob (js/Blob. #js ["image"])
        failure (ex-info "Job request failed" {:code response})
        calls (atom [])
        write (atom nil)
        state {:current-file-id file-id :current-page-id page-id :ws-conn :socket}]
    (await
     (mock/with-mocks*
       {helpers/lookup-selected (mock/stub (fn [_] [object-id]))
        features/active-feature? (fn [_ _] local?)
        wasm-exports/export-image-uri (fn [_] "/local")
        ntf/info (mock/stub (fn [& _] :info))
        ntf/success (mock/stub (fn [& _] :success))
        ntf/error (mock/stub (fn [& _] :error))
        persistence/force-persist-and-wait (mock/stub (fn [_] (rx/empty)))
        cb/to-clipboard-promise (fn [mime deferred]
                                  (swap! calls conj [:write mime])
                                  (reset! write (js/Promise.
                                                 (fn [resolve _]
                                                   (.then deferred
                                                          (fn [value] (resolve {:value value}))
                                                          (fn [error] (resolve {:error error}))))))
                                  (.then deferred identity (fn [_] nil)))
        repo/cmd! (mock/stub (fn [cmd params]
                               (swap! calls conj [:create cmd params])
                               (if (= response :create-failed)
                                 (rx/throw failure)
                                 (rx/of {:id job-id}))))
        jobs/watch-job (fn [socket id]
                         (swap! calls conj [:watch socket id])
                         (case response
                           :watch-failed (rx/throw failure)
                           :job-failed (rx/of {:status "failed" :error {:code :job-failed}})
                           (rx/of {:status "completed" :result {:resource-uri "/artifact"}})))
        http/send! (fn [request]
                     (swap! calls conj [:fetch request])
                     (if (= response :network)
                       (rx/throw (js/Error. "network"))
                       (rx/of {:status response :body blob})))}
       (let [stream (ptk/watch (clipboard/copy-as-image) state nil)
             events (atom [])]
         (t/is (= [:write "image/png"] (first @calls)) "write is registered in the gesture")
         (await (async/observe stream :on-next #(swap! events conj %)))
         (let [result (await @write)]
           (t/is (= expected-success? (identical? blob (:value result))))
           (when-not expected-success?
             (t/is (some? (:error result)))
             (when (number? response)
               (t/is (= response (:status (ex-data (:error result))))))
             (when (contains? #{:create-failed :watch-failed :job-failed} response)
               (t/is (= response (:code (ex-data (:error result))))))))
         (t/is (= [:info (if expected-success? :success :error)] @events))
         (t/is (= (cond
                    local? [:write :fetch]
                    (= response :create-failed) [:write :create]
                    (contains? #{:watch-failed :job-failed} response) [:write :create :watch]
                    :else [:write :create :watch :fetch])
                  (mapv first @calls)))
         (when-not local?
           (t/is (= :create-export-assets-job (second (second @calls))))
           (when-not (= response :create-failed)
             (t/is (= [:watch :socket job-id] (nth @calls 2)))))
         (when (= :fetch (first (last @calls)))
           (t/is (= (if local? "/local" "/artifact") (:uri (second (last @calls)))))))))))

(t/deftest ^:async clipboard-export-success
  (await (check-clipboard-response false 200 true)))

(t/deftest ^:async clipboard-export-client-error
  (await (check-clipboard-response false 404 false)))

(t/deftest ^:async clipboard-export-server-error
  (await (check-clipboard-response false 500 false)))

(t/deftest ^:async clipboard-export-network-error
  (await (check-clipboard-response false :network false)))

(t/deftest ^:async clipboard-export-creation-error
  (await (check-clipboard-response false :create-failed false)))

(t/deftest ^:async clipboard-export-watch-error
  (await (check-clipboard-response false :watch-failed false)))

(t/deftest ^:async clipboard-export-failed-job
  (await (check-clipboard-response false :job-failed false)))

(t/deftest ^:async clipboard-local-success
  (await (check-clipboard-response true 200 true)))

(t/deftest ^:async clipboard-local-http-error
  (await (check-clipboard-response true 500 false)))
