;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.plugins.plugin-data-test
  (:require
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as cths]
   [app.main.store :as st]
   [app.plugins.library :as library]
   [app.plugins.page :as page]
   [app.plugins.register :as r]
   [app.plugins.shape :as shape]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(def ^:private plugin-id "00000000-0000-0000-0000-000000000000")
(def ^:private private-ns (keyword "plugin" plugin-id))
(def ^:private shared-ns (keyword "shared" "old/ns"))
(def ^:private legacy-data {private-ns {"old/key" "private"}
                            shared-ns {"old/key" "shared"}})

(defn- fixture-file
  []
  (-> (cthf/sample-file :plugin-data-file :page-label :plugin-data-page)
      (cths/add-sample-shape :plugin-data-shape :type :frame)
      (cthc/make-component :plugin-data-component :plugin-data-shape)
      (cths/add-sample-library-color :plugin-data-color)
      (cths/add-sample-typography :plugin-data-typography)))

(defn- entity-path
  [kind page-id]
  (case kind
    :file [:data]
    :page [:data :pages-index page-id]
    :shape [:data :pages-index page-id :objects (thi/id :plugin-data-shape)]
    :color [:data :colors (thi/id :plugin-data-color)]
    :typography [:data :typographies (thi/id :plugin-data-typography)]
    :component [:data :components (thi/id :plugin-data-component)]))

(defn- make-proxy
  [kind file-id page-id]
  (case kind
    :file (library/library-proxy plugin-id file-id)
    :page (page/page-proxy plugin-id file-id page-id)
    :shape (shape/shape-proxy plugin-id file-id page-id (thi/id :plugin-data-shape))
    :color (library/lib-color-proxy plugin-id file-id (thi/id :plugin-data-color))
    :typography (library/lib-typography-proxy plugin-id file-id (thi/id :plugin-data-typography))
    :component (library/lib-component-proxy plugin-id file-id (thi/id :plugin-data-component))))

(defn- ^:async check-legacy-data
  [kind]
  (let [file     (fixture-file)
        file-id  (:id file)
        page-id  (cthf/current-page-id file)
        path     (conj (entity-path kind page-id) :plugin-data)
        file     (assoc-in file path legacy-data)
        store    (ths/setup-store file)
        data-at  (into [:files file-id] path)]
    (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
    (await
     (mock/with-mocks*
       {st/state           store
        st/emit!           (mock/stub (fn [& events] (apply ptk/emit! store events)))
        r/check-permission (constantly true)}
       (let [^js proxy (make-proxy kind file-id page-id)]
         (t/is (= "private" (.getPluginData proxy "old/key")))
         (t/is (= "shared" (.getSharedPluginData proxy "old/ns" "old/key")))
         (t/is (some #{"old/key"} (array-seq (.getPluginDataKeys proxy))))
         (t/is (some #{"old/key"} (array-seq (.getSharedPluginDataKeys proxy "old/ns"))))
         (t/is (thrown? js/Error (.setPluginData proxy "old/key" "overwrite")))
         (t/is (thrown? js/Error (.setSharedPluginData proxy "old/ns" "old/key" "overwrite")))
         (t/is (thrown? js/Error (.setPluginData proxy 42 nil)))
         (.setPluginData proxy "old/key" nil)
         (await (async/wait-for-store store #(nil? (get-in % (conj data-at private-ns "old/key")))
                                      "private legacy data deleted"))
         (.setSharedPluginData proxy "old/ns" "old/key" nil)
         (await (async/wait-for-store store #(nil? (get-in % (conj data-at shared-ns "old/key")))
                                      "shared legacy data deleted"))
         (t/is (nil? (.getPluginData proxy "old/key")))
         (t/is (nil? (.getSharedPluginData proxy "old/ns" "old/key"))))))))

(t/deftest ^:async page-legacy-data
  (await (check-legacy-data :page)))

(t/deftest ^:async shape-legacy-data
  (await (check-legacy-data :shape)))

(t/deftest ^:async library-legacy-data
  (await (check-legacy-data :file)))

(t/deftest ^:async color-legacy-data
  (await (check-legacy-data :color)))

(t/deftest ^:async typography-legacy-data
  (await (check-legacy-data :typography)))

(t/deftest ^:async component-legacy-data
  (await (check-legacy-data :component)))

(t/deftest ^:async shape-legacy-deletion-requires-active-page
  (let [file    (fixture-file)
        file-id (:id file)
        page-id (cthf/current-page-id file)
        store   (ths/setup-store file)
        events  (atom [])]
    (ptk/emit! store #(-> %
                          (assoc :current-page-id (random-uuid))
                          (assoc-in [:plugins :flags plugin-id :throw-validation-errors] true)))
    (await
     (mock/with-mocks*
       {st/state           store
        st/emit!           (mock/stub (fn [& emitted] (swap! events into emitted)))
        r/check-permission (constantly true)}
       (let [^js proxy (shape/shape-proxy plugin-id file-id page-id (thi/id :plugin-data-shape))]
         (t/is (thrown? js/Error (.setPluginData proxy "old/key" nil)))
         (t/is (thrown? js/Error (.setSharedPluginData proxy "old/ns" "old/key" nil)))
         (t/is (empty? @events)))))))

(t/deftest ^:async library-legacy-deletion-requires-local-library
  (let [library (fixture-file)
        file    (cthf/sample-file :consumer-file)
        store   (ths/setup-store file {:libraries [library]})
        events  (atom [])]
    (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
    (await
     (mock/with-mocks*
       {st/state           store
        st/emit!           (mock/stub (fn [& emitted] (swap! events into emitted)))
        r/check-permission (constantly true)}
       (let [^js proxy (library/lib-color-proxy plugin-id (:id library) (thi/id :plugin-data-color))]
         (t/is (thrown? js/Error (.setPluginData proxy "old/key" nil)))
         (t/is (thrown? js/Error (.setSharedPluginData proxy "old/ns" "old/key" nil)))
         (t/is (empty? @events)))))))
