;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.plugins.file-test
  (:require
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.plugins.file :as file]
   [app.plugins.register :as r]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]))

(def ^:private plugin-id "00000000-0000-0000-0000-000000000000")

(t/deftest file-version-created-at-returns-stored-date
  (let [created-at (js/Date.)
        version    (file/file-version-proxy
                    "00000000-0000-0000-0000-000000000000"
                    (random-uuid)
                    {}
                    {:id (random-uuid)
                     :label "Version"
                     :created-at created-at})]
    (t/is (identical? created-at (.-createdAt version)))))

(defn- make-version
  [file-id data]
  (file/file-version-proxy (str (uuid/next)) file-id {} data))

(defn- record-cmd!
  "Mock for `rp/cmd!` that records the calls and answers an observable with
  the shape each command expects: a list of team users, and `true` for the
  snapshot update (`update-file-snapshot` answers a boolean)."
  [calls]
  (fn [cmd params]
    (swap! calls conj [cmd params])
    (rx/of (if (= :get-team-users cmd) [] true))))

;; The snapshot RPC commands require the `file-id` (they use it to prune the
;; partitions of `file_change`); the plugin proxy is the other door to them and
;; sends it on rename, remove and pin.

(t/deftest ^:async renaming-a-version-sends-the-current-file-id
  (let [file-id    (uuid/next)
        version-id (uuid/next)
        calls      (atom [])]

    (await
     (mock/with-mocks*
       {r/check-permission (constantly true)
        rp/cmd!            (mock/stub (record-cmd! calls))}

       (let [version (make-version file-id
                                   {:id version-id
                                    :label "Version"
                                    :created-at (ct/now)
                                    :created-by "user"})]
         (aset version "label" "renamed")
         (let [[cmd params] (last @calls)]
           (t/is (= :update-file-snapshot cmd))
           (t/is (= version-id (:id params)))
           (t/is (= file-id (:file-id params)))
           (t/is (= "renamed" (:label params)))))))))

(t/deftest ^:async removing-a-version-sends-the-current-file-id
  (let [file-id    (uuid/next)
        version-id (uuid/next)
        calls      (atom [])]

    (await
     (mock/with-mocks*
       {r/check-permission (constantly true)
        rp/cmd!            (mock/stub (record-cmd! calls))}

       (let [version (make-version file-id
                                   {:id version-id
                                    :label "Version"
                                    :created-at (ct/now)
                                    :created-by "user"})]
         (await (.remove version))
         (let [[cmd params] (last @calls)]
           (t/is (= :delete-file-snapshot cmd))
           (t/is (= version-id (:id params)))
           (t/is (= file-id (:file-id params)))))))))

(t/deftest ^:async pinning-a-version-sends-the-current-file-id
  (let [file-id    (uuid/next)
        version-id (uuid/next)
        calls      (atom [])]

    (await
     (mock/with-mocks*
       {r/check-permission (constantly true)
        rp/cmd!            (mock/stub (record-cmd! calls))}

       (let [version (make-version file-id
                                   {:id version-id
                                    :label "Version"
                                    :created-at (ct/now)
                                    :created-by "system"})]
         (await (.pin version))
         (t/is (= [[:get-team-users file-id]
                   [:update-file-snapshot file-id]]
                  (mapv (fn [[cmd params]] [cmd (:file-id params)]) @calls))))))))

(t/deftest ^:async file-version-proxy-pin-resolves-the-pinned-version
  ;; `pin` answers with a proxy, not with the boolean the snapshot command
  ;; returns: the autosave becomes a user version with a new label.
  (let [file-id    (uuid/next)
        version-id (uuid/next)
        created-at (ct/now)
        calls      (atom [])]
    (await
     (mock/with-mocks*
       {r/check-permission (constantly true)
        rp/cmd!            (mock/stub (record-cmd! calls))}
       (let [version (make-version file-id
                                   {:id version-id
                                    :label "Version"
                                    :created-at created-at
                                    :created-by "system"})
             ^js pinned (await (.pin version))]
         (t/is (file/file-version-proxy? pinned))
         (t/is (= [[:get-team-users file-id]
                   [:update-file-snapshot file-id]]
                  (mapv (fn [[cmd params]] [cmd (:file-id params)]) @calls)))
         (t/is (= (ct/format-inst created-at :localized-date)
                  (.-label pinned)))
         (t/is (false? (.-isAutosave pinned)))
         (t/is (identical? created-at (.-createdAt pinned))))))))

(t/deftest open-file-features-add-the-session-features
  (let [file-id (uuid/next)
        state   {:current-file-id file-id
                 :features #{"render-wasm/v1" "components/v2"}
                 :files {file-id {:id file-id
                                  :features #{"variants/v1" "components/v2"}}}}]
    (t/is (= ["components/v2" "render-wasm/v1" "variants/v1"]
             (file/get-file-features state file-id)))))

(t/deftest open-file-features-take-the-renderer-from-the-session
  (let [file-id (uuid/next)
        state   {:current-file-id file-id
                 :features #{"components/v2"}
                 :files {file-id {:id file-id
                                  :features #{"render-wasm/v1" "components/v2"}}}}]
    (t/is (= ["components/v2"]
             (file/get-file-features state file-id)))))

(t/deftest other-file-features-are-nil
  (let [file-id  (uuid/next)
        other-id (uuid/next)
        state    {:current-file-id file-id
                  :features #{"render-wasm/v1"}
                  :files {other-id {:id other-id
                                    :features #{"variants/v1" "components/v2"}}}}]
    (t/is (nil? (file/get-file-features state other-id)))))

(defn- library-with-component
  []
  (-> (cthf/sample-file :library-file :page-label :library-page)
      (cths/add-sample-shape :main :type :frame)
      (cthc/make-component :comp :main)))

(defn- consumer-with-copy
  [library]
  (-> (cthf/sample-file :consumer-file :page-label :consumer-page)
      (cthc/instantiate-component :comp :copy :library library)))

(defn- validation-codes
  [file libraries]
  (let [store (ths/setup-store file {:libraries libraries})]
    (mock/with-mocks*
      {st/state store}
      (mapv #(.-code ^js %) (.validate (file/file-proxy plugin-id (:id file)))))))

(t/deftest ^:async file-validate-ignores-data-less-library-entries
  ;; A dashboard stub of a library that is not linked to the file has no
  ;; `:data` and no `:library-of`; its copies must not be reported.
  (let [library (library-with-component)
        file    (consumer-with-copy library)
        stub    {:id (:id library) :name "Library"}]
    (t/is (= [] (await (validation-codes file [stub]))))))

(t/deftest ^:async file-validate-checks-linked-libraries
  (let [library (library-with-component)
        file    (-> (consumer-with-copy library)
                    (cths/update-shape :copy :shape-ref (cthi/new-id! :unknown)))
        linked  (assoc library :library-of (:id file))]
    (t/is (contains? (set (await (validation-codes file [linked]))) "ref-shape-not-found"))))

(t/deftest ^:async file-validate-ignores-components-missing-from-libraries
  ;; The linked library may be another one, or another version of it, so its
  ;; copies keep their reference.
  (let [library (library-with-component)
        file    (consumer-with-copy library)
        linked  (-> library
                    (assoc :library-of (:id file))
                    (assoc-in [:data :components] {}))]
    (t/is (= [] (await (validation-codes file [linked]))))))

(t/deftest ^:async file-export-rejects-when-the-worker-ends-without-a-result
  ;; A worker error reply ends the export stream with no message.
  (let [file    (cthf/sample-file :file)
        store   (ths/setup-store file)
        outcome (await
                 (mock/with-mocks*
                   {st/state     store
                    mw/ask-many! (mock/stub (fn [_] (rx/empty)))}
                   (-> (.export (file/file-proxy plugin-id (:id file)) "penpot" "all")
                       (.then (constantly :resolved) (constantly :rejected)))))]
    (t/is (= :rejected outcome))))
