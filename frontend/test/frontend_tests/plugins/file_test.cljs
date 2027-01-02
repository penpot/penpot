;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.plugins.file-test
  (:require
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.shapes :as cths]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.plugins :as dp]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.plugins.file :as file]
   [app.plugins.register :as r]
   [app.plugins.utils :as u]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]))

(def ^:private plugin-id "00000000-0000-0000-0000-000000000000")

(t/deftest ^:async legacy-plugin-data-remains-readable-and-deletable
  (let [file    (-> (cthf/sample-file :file)
                    (assoc-in [:data :plugin-data (keyword "plugin" plugin-id) "old/key"] "private")
                    (assoc-in [:data :plugin-data (keyword "shared" "old/ns") "old/key"] "shared"))
        store   (ths/setup-store file)
        changes (atom [])]
    (await
     (mock/with-mocks*
       {st/state                store
        r/check-file-permission (constantly true)
        dp/set-plugin-data      (mock/stub (fn [& args] (swap! changes conj args)))
        st/emit!                mock/noop}
       (let [proxy (file/file-proxy plugin-id (:id file))]
         (t/is (= "private" (.getPluginData proxy "old/key")))
         (t/is (= "shared" (.getSharedPluginData proxy "old/ns" "old/key")))
         (t/is (some #{"old/key"} (array-seq (.getPluginDataKeys proxy))))
         (t/is (some #{"old/key"} (array-seq (.getSharedPluginDataKeys proxy "old/ns"))))
         (.setPluginData proxy "old/key" nil)
         (.setSharedPluginData proxy "old/ns" "old/key" nil)
         (t/is (= [[(:id file) :file (keyword "plugin" plugin-id) "old/key" nil]
                   [(:id file) :file (keyword "shared" "old/ns") "old/key" nil]]
                  (mapv vec @changes))))))))

(t/deftest ^:async legacy-plugin-data-deletion-requires-write-permission
  (let [file    (cthf/sample-file :file)
        store   (ths/setup-store file)
        changes (atom [])
        errors  (atom [])]
    (await
     (mock/with-mocks*
       {st/state                store
        r/check-file-permission (constantly false)
        u/not-valid             (mock/stub (fn [_ code _] (swap! errors conj code)))
        dp/set-plugin-data      (mock/stub (fn [& args] (swap! changes conj args)))
        st/emit!                mock/noop}
       (let [proxy (file/file-proxy plugin-id (:id file))]
         (.setPluginData proxy "old/key" nil)
         (.setSharedPluginData proxy "old/ns" "old/key" nil)
         (t/is (= [:setPluginData :setSharedPluginData] @errors))
         (t/is (empty? @changes)))))))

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
       {r/check-file-permission (constantly true)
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
       {r/check-file-permission (constantly true)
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
       {r/check-file-permission (constantly true)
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
       {r/check-file-permission (constantly true)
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
  [file entry]
  (let [files {(:id file) file (:id entry) entry}]
    (mock/with-mocks*
      {st/state (atom {:current-file-id (:id file) :files files})}
      (mapv #(.-code ^js %) (.validate (file/file-proxy plugin-id (:id file)))))))

(t/deftest ^:async file-validate-ignores-data-less-library-entries
  ;; A dashboard stub of a library that is not linked to the file has no
  ;; `:data` and no `:library-of`; its copies must not be reported.
  (let [library (library-with-component)
        file    (consumer-with-copy library)
        stub    {:id (:id library) :name "Library"}]
    (t/is (= [] (await (validation-codes file stub))))))

(t/deftest ^:async file-validate-checks-linked-libraries
  (let [library (library-with-component)
        file    (consumer-with-copy library)
        linked  (-> library
                    (assoc :library-of (:id file))
                    (assoc-in [:data :components] {}))]
    (t/is (contains? (set (await (validation-codes file linked))) "component-not-found"))))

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

(t/deftest ^:async file-export-always-uses-binfile-v3-for-penpot-format
  (let [file    (cthf/sample-file :file)
        store   (ths/setup-store file)
        asked   (atom [])
        outcome (await
                 (mock/with-mocks*
                   {st/state     store
                    cf/flags     #{}
                    mw/ask-many! (mock/stub (fn [params]
                                              (swap! asked conj params)
                                              (rx/empty)))}
                   (-> (.export (file/file-proxy plugin-id (:id file)) "zip" "all")
                       (.then (constantly :resolved) (constantly :rejected)))))]
    (t/is (= :rejected outcome))
    (t/is (= [:binfile-v3] (mapv :format @asked)))
    (t/is (= [:include-libraries] (mapv :type @asked)))
    (t/is (= [nil] (mapv :variant @asked)))))

(t/deftest ^:async file-export-accepts-an-options-map-with-variant
  (let [file    (cthf/sample-file :file)
        store   (ths/setup-store file)
        asked   (atom [])
        outcome (await
                 (mock/with-mocks*
                   {st/state     store
                    mw/ask-many! (mock/stub (fn [params]
                                              (swap! asked conj params)
                                              (rx/empty)))}
                   (-> (.export (file/file-proxy plugin-id (:id file))
                                #js {:format "zip"
                                     :exportType "merge-libraries"
                                     :variant "verbose"})
                       (.then (constantly :resolved) (constantly :rejected)))))]
    (t/is (= :rejected outcome))
    (t/is (= :binfile-v3 (:format (first @asked))))
    (t/is (= :merge-libraries (:type (first @asked))))
    (t/is (= :verbose (:variant (first @asked))))))

(t/deftest ^:async file-export-options-map-keeps-positional-aliases
  (let [file    (cthf/sample-file :file)
        store   (ths/setup-store file)
        asked   (atom [])]
    (await
     (mock/with-mocks*
       {st/state     store
        mw/ask-many! (mock/stub (fn [params]
                                  (swap! asked conj params)
                                  (rx/empty)))}
       (-> (.export (file/file-proxy plugin-id (:id file))
                    #js {:libraryExportType "detach"})
           (.then (constantly :resolved) (constantly :rejected)))))
    (t/is (= :binfile-v3 (:format (first @asked))))
    (t/is (= :detach-libraries (:type (first @asked))))
    (t/is (nil? (:variant (first @asked))))))

(t/deftest ^:async file-export-rejects-an-unknown-variant
  (let [file    (cthf/sample-file :file)
        store   (ths/setup-store file)
        asked   (atom [])
        outcome (await
                 (mock/with-mocks*
                   {st/state     store
                    mw/ask-many! (mock/stub (fn [params]
                                              (swap! asked conj params)
                                              (rx/empty)))}
                   (-> (.export (file/file-proxy plugin-id (:id file))
                                #js {:variant "bogus"})
                       (.then (constantly :resolved) (constantly :rejected)))))]
    (t/is (= :rejected outcome))
    (t/is (empty? @asked))))
