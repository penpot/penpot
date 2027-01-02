;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.plugins.library-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.component :as ctk]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.texts :as dwt]
   [app.main.data.workspace.variants :as dwv]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.plugins.library :as library]
   [app.plugins.register :as r]
   [app.plugins.shape :as shape]
   [app.plugins.text :as text]
   [app.plugins.utils :as u]
   [app.util.object :as obj]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(def ^:private plugin-id "00000000-0000-0000-0000-000000000000")

(defn- file-with-component
  []
  (-> (cthf/sample-file :restore-file :page-label :main-page)
      (cths/add-sample-shape :main :type :frame)
      (cths/add-sample-shape :child :parent-label :main)
      (cthc/make-component :restorable :main)
      (cthc/instantiate-component :restorable :copy)))

(defn- file-with-deleted-component
  []
  (let [file    (file-with-component)
        page    (cthf/current-page file)
        changes (-> (pcb/empty-changes nil (:id page))
                    (cls/generate-delete-shapes (:data file) page (:objects page) #{(thi/id :main)} {})
                    second)]
    (cthf/apply-changes file changes)))

(t/deftest ^:async component-restore-preserves-the-users-view
  (doseq [scenario [:same-page :other-page]]
    (let [file    (cond-> (file-with-deleted-component)
                    (= scenario :other-page) (cthf/add-sample-page :other-page))
          store   (ths/setup-store file {:renderer :svg})
          view    {:selected #{(thi/id :copy)}
                   :zoom 2
                   :vport {:x 100 :y 200 :width 800 :height 600}
                   :vbox {:x 50 :y 100 :width 400 :height 300}}
          view-of #(select-keys % [:current-file-id :current-page-id :workspace-local])]
      (ptk/emit! store #(assoc % :workspace-local view))
      (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
      (let [before (view-of @store)]
        (await
         (mock/with-mocks*
           {st/state                  store
            st/emit!                  (mock/stub (fn [& events] (apply ptk/emit! store events)))
            mw/ask!                   (mock/stub (fn [_] (rx/empty)))
            shape/lib-component-proxy library/lib-component-proxy}
           (let [copy      (shape/shape-proxy plugin-id (:id file) (thi/id :main-page) (thi/id :copy))
                 component (.component copy)]
             (t/is (true? (get-in @store [:files (:id file) :data :components (thi/id :restorable) :deleted])))
             (.restore component)
             (await (async/wait-for-store store #(not (get-in @store [:files (:id file) :data :components (thi/id :restorable) :deleted]))
                                          "component restored"))
             (.restore component)
             (await (async/settle))
             (t/is (= (thi/id :main)
                      (get-in @store [:files (:id file) :data :pages-index (thi/id :main-page) :objects (thi/id :main) :id])))
             (t/is (= (thi/id :child)
                      (get-in @store [:files (:id file) :data :pages-index (thi/id :main-page) :objects (thi/id :child) :id])))
             (t/is (= before (view-of @store)))
             (t/is (= [(str (thi/id :restorable))]
                      (mapv #(.-id %) (.-components (library/library-proxy plugin-id (:id file)))))))))))))

(t/deftest ^:async component-restore-checks-library-write-permission
  (let [file   (file-with-deleted-component)
        store  (ths/setup-store file {:renderer :svg})
        events (atom [])]
    (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
    (await
     (mock/with-mocks*
       {st/state           store
        st/emit!           (mock/stub (fn [& emitted] (swap! events into emitted)))
        r/check-permission (mock/stub (constantly false))}
       (let [component (library/lib-component-proxy plugin-id (:id file) (thi/id :restorable))]
         (t/is (thrown-with-msg? js/Error #"library:write" (.restore component)))
         (await (async/settle))
         (t/is (empty? @events))
         (t/is (true? (get-in @store [:files (:id file) :data :components (thi/id :restorable) :deleted]))))))))

(t/deftest ^:async component-restore-rejects-linked-libraries
  (let [library (file-with-deleted-component)
        file    (cthf/sample-file :consumer-file)
        store   (ths/setup-store file {:renderer :svg :libraries [library]})
        before  @store
        events  (atom [])]
    (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
    (await
     (mock/with-mocks*
       {st/state store
        st/emit! (mock/stub (fn [& emitted] (swap! events into emitted)))}
       (let [component (library/lib-component-proxy plugin-id (:id library) (thi/id :restorable))]
         (t/is (thrown-with-msg? js/Error #"current file" (.restore component)))
         (await (async/settle))
         (t/is (empty? @events))
         (t/is (= (:files before) (:files @store))))))))

(t/deftest ^:async component-restore-rejects-a-missing-component
  (let [file  (cthf/sample-file :restore-file)
        store (ths/setup-store file {:renderer :svg})]
    (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
    (await
     (mock/with-mocks*
       {st/state store}
       (let [component (library/lib-component-proxy plugin-id (:id file) (uuid/next))]
         (t/is (thrown-with-msg? js/Error #"Component does not exist" (.restore component))))))))

(def ^:private component-mutations
  [["remove" #(.remove %)]
   ["duplicate" #(.duplicate %)]
   ["annotation" (fn [^js component] (set! (.-annotation component) "Usage"))]])

(t/deftest ^:async component-mutations-check-library-write-permission
  (let [file   (file-with-component)
        store  (ths/setup-store file {:renderer :svg})
        before @store
        events (atom [])]
    (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
    (await
     (mock/with-mocks*
       {st/state           store
        st/emit!           (mock/stub (fn [& emitted] (swap! events into emitted)))
        r/check-permission (mock/stub (constantly false))}
       (let [component (library/lib-component-proxy plugin-id (:id file) (thi/id :restorable))]
         (doseq [[operation mutate] component-mutations]
           (t/testing operation
             (t/is (thrown-with-msg? js/Error #"library:write" (mutate component)))))
         (await (async/settle))
         (t/is (empty? @events))
         (t/is (= (:files before) (:files @store))))))))

(t/deftest ^:async component-mutations-reject-linked-libraries
  (let [library (file-with-component)
        file    (cthf/sample-file :consumer-file)
        store   (ths/setup-store file {:renderer :svg :libraries [library]})
        before  @store
        events  (atom [])]
    (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
    (await
     (mock/with-mocks*
       {st/state store
        st/emit! (mock/stub (fn [& emitted] (swap! events into emitted)))}
       (let [component (library/lib-component-proxy plugin-id (:id library) (thi/id :restorable))]
         (doseq [[operation mutate] component-mutations]
           (t/testing operation
             (t/is (thrown-with-msg? js/Error #"current file" (mutate component)))))
         (await (async/settle))
         (t/is (empty? @events))
         (t/is (= (:files before) (:files @store))))))))

(t/deftest ^:async component-mutations-reject-missing-components
  (let [file  (cthf/sample-file :restore-file)
        store (ths/setup-store file {:renderer :svg})]
    (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
    (await
     (mock/with-mocks*
       {st/state store}
       (let [component (library/lib-component-proxy plugin-id (:id file) (uuid/next))]
         (doseq [[operation mutate] component-mutations]
           (t/testing operation
             (t/is (thrown-with-msg? js/Error #"Component does not exist" (mutate component))))))))))

(t/deftest ^:async update-main-checks-content-and-library-write-permissions
  (doseq [denied ["content:write" "library:write"]]
    (let [file   (file-with-component)
          store  (ths/setup-store file {:renderer :svg})
          events (atom [])]
      (ptk/emit! store #(assoc-in % [:plugins :flags plugin-id :throw-validation-errors] true))
      (await
       (mock/with-mocks*
         {st/state           store
          st/emit!           (mock/stub (fn [& emitted] (swap! events into emitted)))
          r/check-permission (mock/stub (fn [_ permission] (not= permission denied)))}
         (let [copy (shape/shape-proxy plugin-id (:id file) (thi/id :main-page) (thi/id :copy))]
           (t/is (thrown-with-msg? js/Error (re-pattern denied) (.updateMain copy)))
           (await (async/settle))
           (t/is (empty? @events))))))))

(t/deftest ^:async main-instance-of-a-deleted-component-is-null
  (let [file  (file-with-deleted-component)
        store (ths/setup-store file {:renderer :svg})]
    (await
     (mock/with-mocks*
       {st/state                  store
        shape/lib-component-proxy library/lib-component-proxy}
       (let [copy      (shape/shape-proxy plugin-id (:id file) (thi/id :main-page) (thi/id :copy))
             ^js component (.component copy)]
         (t/is (some? component))
         (t/is (nil? (.mainInstance component))))))))

(t/deftest ^:async component-root-of-a-copy-on-another-page-than-its-main
  (let [file  (-> (cthf/sample-file :file :page-label :main-page)
                  (cths/add-sample-shape :main :type :frame)
                  (cths/add-sample-shape :child :parent-label :main)
                  (cthc/make-component :component :main)
                  (cthf/add-sample-page :other-page)
                  (cthc/instantiate-component :component :copy :children-labels [:copy-child]))
        store (ths/setup-store file {:renderer :svg})]
    (await
     (mock/with-mocks*
       {st/state store}
       (let [copy-child (shape/shape-proxy plugin-id (:id file) (thi/id :other-page) (thi/id :copy-child))
             root       (.componentRoot copy-child)]
         (t/is (= (str (thi/id :copy)) (.-id root)))
         (t/is (= (str (thi/id :copy)) (.-id (.componentHead copy-child)))))))))

(t/deftest ^:async component-of-a-copy-whose-library-is-missing-is-null
  (let [file  (-> (file-with-component)
                  (cths/update-shape :copy :component-file (uuid/next)))
        store (ths/setup-store file {:renderer :svg})]
    (await
     (mock/with-mocks*
       {st/state                  store
        shape/lib-component-proxy library/lib-component-proxy}
       (let [copy (shape/shape-proxy plugin-id (:id file) (thi/id :main-page) (thi/id :copy))]
         (t/is (nil? (.component copy)))
         (t/is (= (str (thi/id :copy)) (.-id (.componentRoot copy)))))))))

(t/deftest library-asset-proxies-expose-library-id
  (let [file-id (random-uuid)
        id      (random-uuid)]
    (t/is (= (str file-id) (.-libraryId (library/lib-color-proxy plugin-id file-id id))))
    (t/is (= (str file-id) (.-libraryId (library/lib-typography-proxy plugin-id file-id id))))
    (t/is (= (str file-id) (.-libraryId (library/lib-component-proxy plugin-id file-id id))))))

(t/deftest typography-apply-to-text-range-uses-hidden-range-bounds
  (let [file-id       (random-uuid)
        page-id       (random-uuid)
        shape-id      (random-uuid)
        typography-id (random-uuid)
        typography    (library/lib-typography-proxy plugin-id file-id typography-id)
        text-range    (text/text-range-proxy plugin-id file-id page-id shape-id 2 5)
        captured      (atom nil)]
    (with-redefs [r/check-permission (constantly true)
                  u/page-active? (constantly true)
                  u/locate-library-typography
                  (constantly {:id typography-id
                               :name "Body"
                               :font-size "14"})
                  dwt/update-text-range
                  (fn [shape-id start end attrs]
                    (reset! captured {:shape-id shape-id
                                      :start start
                                      :end end
                                      :attrs attrs})
                    :update-text-range)
                  st/emit! mock/noop]
      (.applyToTextRange typography text-range)
      (t/is (= shape-id (:shape-id @captured)))
      (t/is (= 2 (:start @captured)))
      (t/is (= 5 (:end @captured)))
      (t/is (= file-id (get-in @captured [:attrs :typography-ref-file])))
      (t/is (= typography-id (get-in @captured [:attrs :typography-ref-id]))))))

(t/deftest library-color-gradient-and-image-clear-exclusive-representations
  (let [file-id  (random-uuid)
        color-id (random-uuid)
        proxy    (library/lib-color-proxy plugin-id file-id color-id)
        captured (atom nil)
        base     {:id color-id
                  :name "Brand"
                  :color "#fabada"
                  :opacity 1
                  :gradient {:type :linear}
                  :image {:id (random-uuid) :width 1 :height 1}}]
    (with-redefs [r/check-permission (constantly true)
                  u/proxy->library-color (constantly base)
                  dwl/update-color-data (fn [color file-id]
                                          (reset! captured {:color color :file-id file-id})
                                          :update-color-data)
                  st/emit! mock/noop]
      (set! (.-gradient proxy)
            #js {:type "linear"
                 :startX 0
                 :startY 0
                 :endX 1
                 :endY 1
                 :width 1
                 :stops #js [#js {:color "#000000"
                                  :opacity 1
                                  :offset 0}]})
      (t/is (contains? (:color @captured) :gradient))
      (t/is (not (contains? (:color @captured) :color)))
      (t/is (not (contains? (:color @captured) :image)))

      (set! (.-image proxy)
            #js {:id (str (random-uuid))
                 :width 10
                 :height 20
                 :mtype "image/png"})
      (t/is (contains? (:color @captured) :image))
      (t/is (not (contains? (:color @captured) :color)))
      (t/is (not (contains? (:color @captured) :gradient))))))

;; ---------------------------------------------------------------------------
;; Permission checks (T9-F-02)
;; ---------------------------------------------------------------------------

(t/deftest variant-add-variant-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        id        (uuid/next)
        errors    (atom [])]
    (with-redefs [r/check-permission (constantly false)
                  u/not-valid        (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  st/emit!           mock/noop]
      (let [proxy (library/variant-proxy plugin-id file-id id)]
        (.addVariant proxy)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :addVariant "Plugin doesn't have 'library:write' permission"]
                 (first @errors)))))))

(t/deftest variant-add-property-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        id        (uuid/next)
        errors    (atom [])]
    (with-redefs [r/check-permission (constantly false)
                  u/not-valid        (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  st/emit!           mock/noop]
      (let [proxy (library/variant-proxy plugin-id file-id id)]
        (.addProperty proxy)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :addProperty "Plugin doesn't have 'library:write' permission"]
                 (first @errors)))))))

(t/deftest variant-remove-property-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        id        (uuid/next)
        errors    (atom [])]
    (with-redefs [r/check-permission     (constantly false)
                  u/not-valid            (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  library/get-variant-components (constantly [{:variant-properties [{:name "color" :value "red"}]}])
                  st/emit!               mock/noop]
      (let [proxy (library/variant-proxy plugin-id file-id id)]
        (.removeProperty proxy 0)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :removeProperty "Plugin doesn't have 'library:write' permission"]
                 (first @errors)))))))

(t/deftest variant-properties-keep-order-past-eight
  (let [names      (mapv #(str "Property " %) (range 1 12))
        values     (mapv #(str "Value " %) (range 1 12))
        components (mapv (fn [value]
                           {:variant-properties (mapv #(hash-map :name % :value value) names)})
                         values)]
    (with-redefs [library/get-variant-components (constantly components)]
      (let [proxy (library/variant-proxy plugin-id (uuid/next) (uuid/next))]
        (t/is (= names (vec (.-properties proxy))))
        (t/is (= values (vec (.currentValues proxy "Property 9"))))))))

(t/deftest variant-rename-property-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        id        (uuid/next)
        errors    (atom [])]
    (with-redefs [r/check-permission     (constantly false)
                  u/not-valid            (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  library/get-variant-components (constantly [{:variant-properties [{:name "color" :value "red"}]}])
                  st/emit!               mock/noop]
      (let [proxy (library/variant-proxy plugin-id file-id id)]
        (.renameProperty proxy 0 "newName")
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :renameProperty "Plugin doesn't have 'library:write' permission"]
                 (first @errors)))))))

(t/deftest component-transform-in-variant-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        id        (uuid/next)
        errors    (atom [])]
    (with-redefs [r/check-permission    (constantly false)
                  u/not-valid           (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  u/locate-library-component (constantly {:id id :main-instance-id id})
                  ctk/is-variant?       (constantly false)
                  st/emit!              mock/noop]
      (let [proxy (library/lib-component-proxy plugin-id file-id id)]
        (.transformInVariant proxy)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :transformInVariant "Plugin doesn't have 'library:write' permission"]
                 (first @errors)))))))

(t/deftest component-add-variant-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        id        (uuid/next)
        errors    (atom [])]
    (with-redefs [r/check-permission    (constantly false)
                  u/not-valid           (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  u/locate-library-component (constantly {:id id :main-instance-id id})
                  ctk/is-variant?       (constantly true)
                  st/emit!              mock/noop]
      (let [proxy (library/lib-component-proxy plugin-id file-id id)]
        (.addVariant proxy)
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :addVariant "Plugin doesn't have 'library:write' permission"]
                 (first @errors)))))))

(t/deftest component-set-variant-property-checks-permission
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        id        (uuid/next)
        errors    (atom [])]
    (with-redefs [r/check-permission    (constantly false)
                  u/not-valid           (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  u/locate-library-component (constantly {:id id :variant-properties [{:name "color"}]})
                  st/emit!              mock/noop]
      (let [proxy (library/lib-component-proxy plugin-id file-id id)]
        (.setVariantProperty proxy 0 "red")
        (t/is (= 1 (count @errors)))
        (t/is (= [plugin-id :setVariantProperty "Plugin doesn't have 'library:write' permission"]
                 (first @errors)))))))

(t/deftest variant-rename-property-sanitizes-name
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        id        (uuid/next)
        page-id   (uuid/next)
        renamed   (atom nil)
        errors    (atom [])]
    (with-redefs [r/check-permission (constantly true)
                  u/not-valid        (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  library/get-variant-components (constantly [{:main-instance-page page-id
                                                               :variant-properties [{:name "color" :value "red"}]}])
                  dwv/update-property-name (fn [vid pos name opts]
                                             (reset! renamed {:id vid :pos pos :name name :opts opts})
                                             ::rename-event)
                  st/state           (atom {:current-file-id file-id :current-page-id page-id})
                  st/emit!           mock/noop]
      (let [proxy (library/variant-proxy plugin-id file-id id)]
        (.renameProperty proxy 0 "a=b")
        (t/is (empty? @errors))
        (t/is (= "ab" (:name @renamed)))
        (.renameProperty proxy 0 "=,=")
        (t/is (= 1 (count @errors)))
        (t/is (= :name (second (first @errors))))))))

(t/deftest component-set-variant-property-sanitizes-value
  (let [plugin-id "test-plugin"
        file-id   (uuid/next)
        id        (uuid/next)
        page-id   (uuid/next)
        updated   (atom nil)
        errors    (atom [])]
    (with-redefs [r/check-permission (constantly true)
                  u/not-valid        (mock/stub (fn [pid prop msg] (swap! errors conj [pid prop msg])))
                  u/locate-library-component (constantly {:id id :main-instance-page page-id
                                                          :variant-properties [{:name "color"}]})
                  dwv/update-property-value (fn [cid pos value]
                                              (reset! updated {:id cid :pos pos :value value})
                                              ::value-event)
                  st/state           (atom {:current-file-id file-id :current-page-id page-id})
                  st/emit!           mock/noop]
      (let [proxy (library/lib-component-proxy plugin-id file-id id)]
        (.setVariantProperty proxy 0 "a=b")
        (t/is (empty? @errors))
        (t/is (= "ab" (:value @updated)))
        (.setVariantProperty proxy 0 "=,=")
        (t/is (empty? @errors))
        (t/is (= "" (:value @updated)))))))

(defn- variant-edit-errors
  "The errors and emitted events of `call` on a variant edit of the file
   `file-id`, with its main on the page `page-id`, while the workspace shows
   the current file `current-file` and page `current-page`."
  [{:keys [file-id page-id current-file current-page]} call]
  (let [errors  (atom [])
        emitted (atom [])]
    (with-redefs [r/check-permission              (constantly true)
                  u/not-valid                     (mock/stub (fn [_ prop msg] (swap! errors conj [prop msg])))
                  u/locate-library-component      (constantly {:variant-id (uuid/next)
                                                               :main-instance-page page-id
                                                               :variant-properties [{:name "color" :value "red"}
                                                                                    {:name "size" :value "s"}]})
                  library/get-variant-components  (constantly [{:main-instance-page page-id
                                                                :variant-properties [{:name "color" :value "red"}
                                                                                     {:name "size" :value "s"}]}])
                  st/state                        (atom {:current-file-id current-file :current-page-id current-page})
                  st/emit!                        (fn ([_] (swap! emitted conj :emitted))
                                                    ([_ & _] (swap! emitted conj :emitted)))]
      (call (library/variant-proxy "test-plugin" file-id (uuid/next))
            (library/lib-component-proxy "test-plugin" file-id (uuid/next))))
    {:errors @errors :emitted @emitted}))

(t/deftest variant-edits-by-page-and-file
  (let [file-id    (uuid/next)
        page-id    (uuid/next)
        edits      [["the variant set" :addVariant #(.addVariant ^js %1)]
                    ["the variant component" :addVariant #(.addVariant ^js %2)]
                    ["the variant set" :addProperty #(.addProperty ^js %1)]
                    ["the variant set" :removeProperty #(.removeProperty ^js %1 0)]
                    ["the variant set" :renameProperty #(.renameProperty ^js %1 0 "shade")]
                    ["the variant component" :setVariantProperty #(.setVariantProperty ^js %2 0 "blue")]]
        edit       (fn [call current-file current-page]
                     (variant-edit-errors {:file-id file-id :page-id page-id
                                           :current-file current-file :current-page current-page} call))
        accepted?  (fn [{:keys [errors emitted]}]
                     (and (empty? errors) (seq emitted)))
        refused    (fn [prop {:keys [errors emitted]}]
                     (t/is (= [prop] (map first errors)))
                     (t/is (empty? emitted)))]
    (doseq [[target prop call] edits]
      (t/testing (str (name prop) " of " target)
        (t/testing "with the variant on the current page"
          (t/is (accepted? (edit call file-id page-id))))
        (t/testing "with the variant on another page of the file"
          (let [result (edit call file-id (uuid/next))]
            ;; the new variant is a duplicate made on the page shown
            (if (= prop :addVariant)
              (refused prop result)
              (t/is (accepted? result)))))
        (t/testing "with the variant in another file"
          (refused prop (edit call (uuid/next) (uuid/next))))))))

;; ---------------------------------------------------------------------------
;; connectLibrary
;; ---------------------------------------------------------------------------

(defn- shared-files-cmd
  "Answers the publication check only."
  [shared-files]
  (mock/stub
   (fn [cmd params]
     (swap! mock/rpc-calls conj {:cmd cmd :params params})
     (t/is (= :get-team-shared-files cmd))
     (rx/observe-on :async (rx/of shared-files)))))

(defn- settled
  "Resolves with `{:resolved value}` or `{:rejected cause}` once `p` settles,
  or with `{:timeout true}` when it stays pending for 2 seconds."
  [p]
  (js/Promise.race
   #js [(.then p (fn [v] {:resolved v}) (fn [e] {:rejected e}))
        (js/Promise. (fn [resolve] (js/setTimeout #(resolve {:timeout true}) 2000)))]))

(defn- ^:async with-connections
  [test-fn & {:keys [unlinks] :or {unlinks 0}}]
  (let [file      (cthf/sample-file :consumer)
        library   (uuid/next)
        other     (uuid/next)
        opening   (uuid/next)
        errors    (atom [])
        expected  (atom [])
        store     (ths/setup-store file {:on-error #(swap! errors conj %)})
        stream    (ptk/input-stream store)
        requests  (atom [])
        terminals (atom [])
        listener  (->> stream
                       (rx/filter (ptk/type? ::dwl/link-file-to-library-finished))
                       (rx/subs! #(swap! terminals conj @%)))
        calls     (fn [cmd] (filterv #(= cmd (:cmd %)) @requests))
        request   (^:async fn [cmd index]
                    (await (async/wait-for #(get (calls cmd) index) (str cmd " " index)))
                    (:answer (get (calls cmd) index)))
        reply     (^:async fn [cmd index value]
                    (let [answer (await (request cmd index))]
                      (if (instance? js/Error value)
                        (do (when (and (or (#{:link-file-to-library :get-library-usage} cmd)
                                           (and (= :get-file-libraries cmd)
                                                (= :authentication (:type (ex-data value)))))
                                       (not= :circular-library-reference (:code (ex-data value))))
                              (swap! expected conj value))
                            (rx/error! answer value))
                        (rx/push! answer value))))
        context   (library/library-subcontext plugin-id)
        connect   (fn [id]
                    (let [promise (.connectLibrary context (str id))]
                      (settled promise)))
        publish   (^:async fn [index]
                    (await (reply :get-team-shared-files index [{:id library} {:id other}])))
        link      (^:async fn [index id]
                    (await (publish index))
                    (await (reply :link-file-to-library index []))
                    (await (reply :get-file-libraries (+ unlinks index) [{:id id :is-indirect false}])))
        finished  #(deref terminals)]
    (ptk/emit! store #(assoc % :workspace-load-id opening :current-team-id (uuid/next)
                             :shared-files {library {:library-summary {:tokens-count 1}}}))
    (try
      (await
       (mock/with-mocks*
         {st/state store
          st/stream stream
          st/emit! (mock/stub (fn [& events] (apply ptk/emit! store events)))
          rp/cmd! (mock/stub (fn [cmd params]
                               (let [answer (rx/subject)]
                                 (swap! requests conj {:cmd cmd :params params :answer answer})
                                 (rx/observe-on :async (rx/take 1 answer)))))}
         (await (test-fn {:store store :library library :other other :connect connect :link link
                          :publish publish :request request :reply reply :calls calls :finished finished}))
         (await (async/settle))
         (t/is (= @expected @errors))
         (t/is (= unlinks (count (calls :unlink-file-from-library))))
         (t/is (= (count (calls :link-file-to-library)) (count (finished))
                  (count (set (map :confirmation-id (finished))))))))
      (finally
        (rx/dispose! listener)
        (ptk/emit! store (ptk/data-event ::dw/finalize-workspace))
        (rx/dispose! store)))))

(defn- payload [id]
  {:id id :revn 1 :vern 0 :data {:name "Published"}})

(t/deftest ^:async connect-library-links-a-published-library
  (await
   (with-connections
     (^:async fn [{:keys [store library other connect publish reply request calls finished]}]
       (let [result (connect library)]
         (await (publish 0))
         (await (reply :link-file-to-library 0 [other]))
         (await (reply :get-file-libraries 0 [{:id library} {:id other :is-indirect true}]))
         (await (request :get-file 1))
         (await (request :get-library-usage 0))
         (await (request :get-file-object-thumbnails 0))
         (t/is (empty? (finished)))
         (let [index (if (= library (get-in (calls :get-file) [0 :params :id])) 0 1)]
           (await (reply :get-file index (payload library)))
           (let [{:keys [resolved]} (await result)]
             (t/is (= library (obj/get resolved "$id")))
             (t/is (= "Published" (get-in @store [:files library :data :name]))))
           (await (reply :get-file (- 1 index) (js/Error. "Other failed")))))))))

(t/deftest ^:async connect-library-rejects-before-publication-returns
  (await
   (with-connections
     (^:async fn [{:keys [store library connect request publish calls]}]
       (let [result (connect library)]
         (await (request :get-team-shared-files 0))
         (ptk/emit! store (ptk/data-event ::dw/finalize-workspace))
         (t/is (some? (:rejected (await result))))
         (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)))
         (await (publish 0))
         (await (async/settle))
         (t/is (empty? (calls :link-file-to-library))))))))

(t/deftest ^:async connect-library-rejects-an-unpublished-file
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        events     (atom [])]
    (await
     (mock/with-mocks*
       {st/state           (atom {:current-file-id file-id :current-team-id (uuid/next) :workspace-load-id (uuid/next)
                                  :permissions {:can-edit true}})
        st/emit!           (mock/stub (fn [& emitted] (swap! events into emitted)))
        rp/cmd!            (shared-files-cmd [{:id (uuid/next) :name "Other published"}])
        r/check-permission (mock/stub (constantly true))}
       (let [context            (library/library-subcontext plugin-id)
             {:keys [rejected]} (await (settled (.connectLibrary context (str library-id))))]
         (t/is (str/includes? (str rejected) "is not a published library"))
         (t/is (empty? @events)))))))

(t/deftest ^:async connect-library-rejects-the-current-file
  (let [file-id (uuid/next)
        events  (atom [])]
    (await
     (mock/with-mocks*
       {st/state           (atom {:current-file-id file-id :current-team-id (uuid/next) :workspace-load-id (uuid/next)
                                  :permissions {:can-edit true}})
        st/emit!           (mock/stub (fn [& emitted] (swap! events into emitted)))
        rp/cmd!            (shared-files-cmd [{:id file-id :name "Current file"}])
        r/check-permission (mock/stub (constantly true))}
       (let [context            (library/library-subcontext plugin-id)
             {:keys [rejected]} (await (settled (.connectLibrary context (str file-id))))]
         (t/is (str/includes? (str rejected) "is not a published library"))
         (t/is (empty? @events)))))))

(t/deftest ^:async connect-library-rejects-an-invalid-id
  (await
   (mock/with-mocks*
     {st/state           (atom {:current-file-id (uuid/next) :current-team-id (uuid/next) :workspace-load-id (uuid/next)})
      st/emit!           mock/noop
      rp/cmd!            (shared-files-cmd [])
      r/check-permission (mock/stub (constantly true))}
     (let [context            (library/library-subcontext plugin-id)
           {:keys [rejected]} (await (settled (.connectLibrary context "not-a-uuid")))]
       (t/is (str/includes? (str rejected) "not-a-uuid"))
       (t/is (empty? @mock/rpc-calls))))))

(t/deftest ^:async connect-library-checks-permission
  (await
   (mock/with-mocks*
     {st/state           (atom {:current-file-id (uuid/next) :current-team-id (uuid/next) :workspace-load-id (uuid/next)})
      st/emit!           mock/noop
      rp/cmd!            (shared-files-cmd [])
      r/check-permission (mock/stub (constantly false))}
     (let [context            (library/library-subcontext plugin-id)
           {:keys [rejected]} (await (settled (.connectLibrary context (str (uuid/next)))))]
       (t/is (str/includes? (str rejected) "Plugin doesn't have 'library:write' permission"))
       (t/is (empty? @mock/rpc-calls))))))

(t/deftest ^:async library-context-ignores-files-left-by-earlier-workspaces
  (let [file-id    (uuid/next)
        linked-id  (uuid/next)
        visited-id (uuid/next)
        other-id   (uuid/next)]
    (await
     (mock/with-mocks*
       {st/state           (atom {:current-file-id file-id
                                  :current-team-id (uuid/next) :workspace-load-id (uuid/next)
                                  :files {file-id    {:id file-id :data {}}
                                          linked-id  {:id linked-id :data {}}
                                          visited-id {:id visited-id}}})
        rp/cmd!            (shared-files-cmd [{:id linked-id :name "Linked"}
                                              {:id visited-id :name "Visited"}
                                              {:id other-id :name "Other"}])
        r/check-permission (mock/stub (constantly true))}
       (let [context (library/library-subcontext plugin-id)]
         (t/is (= #{file-id linked-id}
                  (into #{} (map #(obj/get % "$id")) (.-connected context))))
         (t/is (= #{(str visited-id) (str other-id)}
                  (into #{} (map #(.-id %)) (await (.availableLibraries context))))))))))

;; Scenario: a library is linked; while the list of published libraries
;; loads, a save fails and locks the workspace. Proves: the library is not
;; linked and the promise rejects with the read-only error.
(t/deftest ^:async connect-library-is-refused-when-a-save-fails-meanwhile
  (let [library-id (uuid/next)
        state      (atom {:current-file-id (uuid/next)
                          :current-team-id (uuid/next) :workspace-load-id (uuid/next)
                          :permissions {:can-edit true}})
        answer     (rx/subject)
        events     (atom [])]
    (await
     (mock/with-mocks*
       {st/state state
        st/emit! (mock/stub (fn [& emitted] (swap! events into emitted)))
        rp/cmd!  (mock/stub (fn [cmd params]
                              (swap! mock/rpc-calls conj {:cmd cmd :params params})
                              (->> answer (rx/take 1) (rx/observe-on :async))))}
       (let [context (library/library-subcontext plugin-id)
             result  (settled (.connectLibrary context (str library-id)))]
         (await (async/wait-for #(seq @mock/rpc-calls) "the published libraries are requested"))
         (swap! state assoc-in [:workspace-global :persistence-lock] {:read-only? false})
         (rx/push! answer [{:id library-id :name "Published"}])
         (let [{:keys [rejected]} (await result)]
           (t/is (str/includes? (ex-message rejected) "cannot be saved"))
           (t/is (empty? @events) "the library is not linked")))))))

(t/deftest ^:async connect-library-rejects-a-failed-write
  (await
   (with-connections
     (^:async fn [{:keys [store library connect publish reply calls]}]
       (let [result (connect library)]
         (await (publish 0))
         (await (reply :link-file-to-library 0 (ex-info "Write failed" {:type :service-unavailable})))
         (t/is (some? (:rejected (await result))))
         (t/is (empty? (calls :get-file-libraries)))
         (t/is (nil? (:notification @store))))))))

(t/deftest ^:async connect-library-rejects-a-cycle-and-keeps-the-notice
  (await
   (with-connections
     (^:async fn [{:keys [store library connect publish reply]}]
       (let [result (connect library)]
         (await (publish 0))
         (await (reply :link-file-to-library 0 (ex-info "Cycle" {:code :circular-library-reference})))
         (t/is (some? (:rejected (await result))))
         (t/is (= :error (get-in @store [:notification :level]))))))))

(defn- ^:async check-connection-inventory-error
  [cause]
  (await
   (with-connections
     (^:async fn [{:keys [store library connect publish reply calls finished]}]
       (let [result (connect library)]
         (await (publish 0))
         (await (reply :link-file-to-library 0 []))
         (await (reply :get-file-libraries 0 cause))
         (t/is (some? (:rejected (await result))))
         (t/is (= [false] (mapv :success (finished))))
         (t/is (= (:confirmation-id (first (finished)))
                  (get-in @store [:workspace-library-link-confirmations library])))
         (t/is (empty? (calls :get-file)))
         (t/is (= (when-not (= :authentication (:type (ex-data cause))) :warning)
                  (get-in @store [:notification :level]))))))))

(t/deftest ^:async connect-library-rejects-a-failed-inventory
  (await (check-connection-inventory-error (js/Error. "Inventory failed"))))

(t/deftest ^:async connect-library-rejects-an-inventory-timeout-locally
  (await (check-connection-inventory-error (ex-info "Timeout" {:type :server-error :code :statement-timeout}))))

(t/deftest ^:async connect-library-rejects-an-unavailable-inventory-locally
  (await (check-connection-inventory-error (ex-info "Unavailable" {:type :service-unavailable}))))

(t/deftest ^:async connect-library-propagates-inventory-authentication-errors
  (await (check-connection-inventory-error (ex-info "Expired" {:type :authentication}))))

(t/deftest ^:async connect-library-rejects-an-absent-target
  (await
   (with-connections
     (^:async fn [{:keys [library connect publish reply]}]
       (let [result (connect library)]
         (await (publish 0))
         (await (reply :link-file-to-library 0 []))
         (await (reply :get-file-libraries 0 []))
         (t/is (some? (:rejected (await result)))))))))

(t/deftest ^:async connect-library-requires-a-fresh-read-even-with-a-loaded-base
  (await
   (with-connections
     (^:async fn [{:keys [store library connect link request reply finished]}]
       (ptk/emit! store #(assoc-in % [:files library]
                                   (assoc (payload library) :library-of (:current-file-id %)
                                          :library-link-id [(:workspace-load-id %) library]
                                          :data {:name "Local"})))
       (let [result (connect library)]
         (await (link 0 library))
         (await (request :get-file 0))
         (t/is (empty? (finished)))
         (await (reply :get-file 0 (js/Error. "Failed read")))
         (t/is (some? (:rejected (await result))))
         (t/is (= "Local" (get-in @store [:files library :data :name]))))
       (let [result (connect library)]
         (await (link 1 library))
         (await (reply :get-file 1 (payload library)))
         (t/is (= library (obj/get (:resolved (await result)) "$id")))
         (t/is (= "Local" (get-in @store [:files library :data :name]))))))))

(t/deftest ^:async connect-library-correlates-reversed-reads
  (await
   (with-connections
     (^:async fn [{:keys [library other connect link request reply finished]}]
       (let [first-result (connect library)]
         (await (link 0 library))
         (await (request :get-file 0))
         (let [second-result (connect other)]
           (await (link 1 other))
           (await (reply :get-file 1 (payload other)))
           (t/is (= other (obj/get (:resolved (await second-result)) "$id")))
           (t/is (= [other] (mapv :library-id (finished))))
           (await (reply :get-file 0 (payload library)))
           (t/is (= library (obj/get (:resolved (await first-result)) "$id")))))))))

(defn- ^:async check-superseded-inventory
  [failed?]
  (await
   (with-connections
     (^:async fn [{:keys [store library connect publish link request reply finished]}]
       (let [first-result (connect library)]
         (await (publish 0))
         (await (reply :link-file-to-library 0 []))
         (await (request :get-file-libraries 0))
         (let [second-result (connect library)]
           (await (link 1 library))
           (t/is (some? (:rejected (await first-result))))
           (await (reply :get-file 0 (payload library)))
           (t/is (= library (obj/get (:resolved (await second-result)) "$id")))
           (await (reply :get-file-libraries 0 (if failed?
                                                 (ex-info "Unavailable" {:type :service-unavailable})
                                                 [{:id library}])))
           (await (async/settle))
           (t/is (= [false true] (mapv :success (finished))))
           (t/is (nil? (:notification @store)))))))))

(t/deftest ^:async connect-library-rejects-a-superseded-inventory
  (await (check-superseded-inventory false)))

(t/deftest ^:async a-superseded-inventory-error-does-not-warn-for-the-new-link
  (await (check-superseded-inventory true)))

(t/deftest ^:async connect-library-rejects-when-the-opening-is-replaced-after-confirmation
  (await
   (with-connections
     (^:async fn [{:keys [store library connect link request reply]}]
       (let [result (connect library)]
         (await (link 0 library))
         (await (request :get-file 0))
         (ptk/emit! store (ptk/data-event ::dw/initialize-workspace))
         (t/is (some? (:rejected (await result))))
         (await (reply :get-file 0 (payload library))))))))

(defn- ^:async check-connection-during-restore [outcome]
  (await
   (with-connections
     (^:async fn [{:keys [store library connect link request reply finished]}]
       (let [result   (connect library)
             settled? (atom false)
             restored (assoc (payload library) :revn 4 :vern 1)]
         (.then result #(reset! settled? true))
         (await (link 0 library))
         (await (request :get-file 0))
         (ptk/emit! store (dps/reconcile-restored-library {:file-id library :revn 4 :vern 1}))
         (await (reply :get-file 0 (payload library)))
         (await (request :get-file 1))
         (t/is (empty? (finished)))
         (t/is (false? @settled?))
         (case outcome
           :success
           (do (await (reply :get-file 1 restored))
               (t/is (= library (obj/get (:resolved (await result)) "$id")))
               (t/is (= 4 (get-in @store [:files library :revn]))))
           :failure
           (do (await (reply :get-file 1 (js/Error. "Restore failed")))
               (t/is (some? (:rejected (await result)))))
           :replacement
           (let [replacement (connect library)]
             (await (link 1 library))
             (t/is (some? (:rejected (await result))))
             (await (reply :get-file 2 restored))
             (t/is (= library (obj/get (:resolved (await replacement)) "$id")))
             (await (reply :get-file 1 restored)))))))))

(t/deftest ^:async connect-library-waits-for-the-covering-restore-read
  (await (check-connection-during-restore :success)))

(t/deftest ^:async connect-library-rejects-a-failed-restore-read
  (await (check-connection-during-restore :failure)))

(t/deftest ^:async connect-library-rejects-a-superseded-restore-read
  (await (check-connection-during-restore :replacement)))

(defn- ^:async check-connection-after-save
  [scenario & [save-failure]]
  (await
   (with-connections
     (^:async fn [{:keys [store library other connect link request reply calls finished]}]
       (let [consumer (:current-file-id @store)
             opening  (:workspace-load-id @store)
             target   (if (= scenario :other) other library)
             marked?  (contains? #{:marked :marked-stale} scenario)
             old-link [opening (uuid/next)]
             restored (assoc (payload library) :revn 4 :vern 1)
             save     #(case save-failure
                         :terminal (ex-info "Invalid changes" {:type :validation :code :params-validation})
                         :transient (ex-info "Unavailable" {:type :service-unavailable})
                         (thp/save-response (get-in (calls :update-file-v2) [0 :params :revn])))]
         (ptk/emit! store #(-> %
                               (assoc :session-id (uuid/next))
                               (assoc-in [:files target] (assoc (payload target) :library-of consumer
                                                                :library-link-id old-link)))
                    (dps/initialize-persistence)
                    (thp/local-commit target)
                    ::dps/force-persist)
         (await (request :update-file-v2 0))
         (t/is (= target (get-in (calls :update-file-v2) [0 :params :id])))
         (when (= target library)
           (ptk/emit! store (dwl/unlink-file-from-library consumer library))
           (await (reply :unlink-file-from-library 0 nil))
           (await (reply :get-file-libraries 0 [])))
         (let [result (connect library)]
           (await (link 0 library))
           (await (request :get-file 0))
           (let [link-id (get-in @store [:files library :library-link-id])]
             (t/is (not= old-link link-id))
             (ptk/emit! store (dps/reconcile-restored-library {:file-id library :revn 4 :vern 1}))
             (await (reply :get-file 0 (cond-> (payload library)
                                         marked? (assoc :deleted-at (js/Date. 1)))))
             (await (async/settle))
             (t/is (empty? (finished)))
             (when (= scenario :closed)
               (ptk/emit! store (ptk/data-event ::dw/finalize-workspace))
               (t/is (some? (:rejected (await result)))))
             (when (= scenario :newer)
               (ptk/emit! store (dps/reconcile-restored-library {:file-id library :revn 6 :vern 2})))
             (when (= target library)
               (t/is (= 1 (count (calls :get-file))))
               (t/is (empty? (calls :get-linked-library)))
               (await (reply :update-file-v2 0 (save)))
               (if save-failure
                 (do
                   (await (async/wait-for-store store #(contains? #{:retrying :error} (get-in @store [:persistence :status]))
                                                "the old save failure is classified"))
                   (if (= save-failure :transient)
                     (t/is (= [:retrying 1] ((juxt :status :attempts) (:persistence @store))))
                     (t/is (= :params-validation (get-in @store [:persistence :error :code]))))
                   (t/is (empty? (finished))))
                 (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue])) "POST retired"))))
             (when-not (or marked? (= :closed scenario))
               (await (request :get-file 1))
               (t/is (= library (get-in (calls :get-file) [1 :params :id])))
               (t/is (= "no-store" (::rp/cache (meta (get-in (calls :get-file) [1 :params])))))
               (t/is (empty? (finished))))
             (case scenario
               :closed (t/is (= [false] (mapv :success (finished))))
               (:marked :marked-stale)
               (do (await (request :get-linked-library 0))
                   (t/is (= {:file-id consumer :library-id library}
                            (select-keys (get-in (calls :get-linked-library) [0 :params]) [:file-id :library-id])))
                   (if (= :marked-stale scenario)
                     (do (await (reply :get-linked-library 0 (assoc restored :revn 3)))
                         (await (request :get-linked-library 1))
                         (t/is (empty? (finished)))
                         (await (reply :get-linked-library 1 (assoc restored :vern 0)))
                         (t/is (some? (:rejected (await result))))
                         (t/is (nil? (get-in @store [:files library :data]))))
                     (do (await (reply :get-linked-library 0 (assoc restored :deleted-at (js/Date. 1))))
                         (t/is (= library (obj/get (:resolved (await result)) "$id")))
                         (t/is (= [4 1] ((juxt :revn :vern) (get-in @store [:files library])))))))
               :replacement
               (let [next-result (connect library)]
                 (await (link 1 library))
                 (await (request :get-file 2))
                 (t/is (some? (:rejected (await result))))
                 (await (reply :get-file 1 restored))
                 (await (async/settle))
                 (t/is (nil? (get-in @store [:files library :data])))
                 (t/is (= [false] (mapv :success (finished))))
                 (await (reply :get-file 2 restored))
                 (t/is (= library (obj/get (:resolved (await next-result)) "$id")))
                 (t/is (= [false true] (mapv :success (finished)))))
               :newer
               (do (await (reply :get-file 1 restored))
                   (await (request :get-file 2))
                   (t/is (empty? (finished)))
                   (await (reply :get-file 2 (assoc restored :revn 6 :vern 2)))
                   (t/is (= library (obj/get (:resolved (await result)) "$id")))
                   (t/is (= [6 2] ((juxt :revn :vern) (get-in @store [:files library])))))
               :failure
               (do (await (reply :get-file 1 (js/Error. "Restore failed")))
                   (t/is (some? (:rejected (await result)))))
               :stale
               (do (await (reply :get-file 1 (assoc restored :revn 3)))
                   (await (request :get-file 2))
                   (t/is (empty? (finished)))
                   (await (reply :get-file 2 (assoc restored :vern 0)))
                   (t/is (some? (:rejected (await result))))
                   (t/is (nil? (get-in @store [:files library :data]))))
               (do (await (reply :get-file 1 restored))
                   (t/is (= library (obj/get (:resolved (await result)) "$id")))
                   (t/is (= [4 1] ((juxt :revn :vern) (get-in @store [:files library]))))))
             (when (= target other)
               (await (reply :update-file-v2 0 (save))))
             (await (async/settle))
             (t/is (= link-id (get-in @store [:files library :library-link-id])))
             (t/is (= 1 (count (calls :update-file-v2))))
             (t/is (= (case scenario :marked 1 :marked-stale 2 0) (count (calls :get-linked-library))))
             (t/is (= (case scenario (:closed :marked :marked-stale) 1 (:stale :replacement :newer) 3 2)
                      (count (calls :get-file))))))))
     :unlinks (if (= scenario :other) 0 1))))

(t/deftest ^:async connect-library-resumes-the-new-links-restore-after-the-old-save
  (await (check-connection-after-save :success)))

(t/deftest ^:async connect-library-does-not-wait-for-another-files-save
  (await (check-connection-after-save :other)))

(t/deftest ^:async connect-library-rejects-a-failed-read-after-save
  (await (check-connection-after-save :failure)))

(t/deftest ^:async connect-library-rejects-short-and-wrong-version-reads-after-save
  (await (check-connection-after-save :stale)))

(t/deftest ^:async connect-library-keeps-a-newer-restore-notice-while-saving
  (await (check-connection-after-save :newer)))

(t/deftest ^:async connect-library-ignores-a-replaced-confirmations-read-after-save
  (await (check-connection-after-save :replacement)))

(t/deftest ^:async connect-library-cancels-the-deferred-read-on-close
  (await (check-connection-after-save :closed)))

(t/deftest ^:async connect-library-keeps-the-scoped-restore-route-after-save
  (await (check-connection-after-save :marked)))

(t/deftest ^:async connect-library-keeps-the-scoped-restore-route-after-an-old-save-fails
  (await (check-connection-after-save :marked :terminal)))

(t/deftest ^:async connect-library-keeps-the-scoped-restore-route-during-backoff
  (await (check-connection-after-save :marked :transient)))

(t/deftest ^:async a-failed-save-does-not-relax-the-scoped-restore-revision-or-version
  (await (check-connection-after-save :marked-stale :terminal)))

(t/deftest ^:async a-failed-save-does-not-transfer-a-replaced-confirmations-read
  (await (check-connection-after-save :replacement :transient)))

(defn- ^:async check-unloaded-restore-after-save-failure
  [scenario]
  (await
   (with-connections
     (^:async fn [{:keys [store library connect link request reply calls finished]}]
       (let [consumer (:current-file-id @store)
             opening  (:workspace-load-id @store)
             backoff  (rx/subject)
             dropped? (contains? #{:absent :broken} scenario)
             save-idx (if dropped? 2 1)
             timer    rx/timer
             posts    #(mapv (comp :id :params) (calls :update-file-v2))
             failure  (ex-info "Unavailable" {:type :service-unavailable})
             fail     (^:async fn []
                        (await (reply :update-file-v2 0 failure))
                        (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                                     "the old POST enters backoff")))
             restored (assoc (payload library) :revn 4 :vern 1)
             edit     (thp/local-commit consumer)]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms] (if (= ms 2000) (rx/take 1 backoff) (timer ms))))}
            (ptk/emit! store #(-> %
                                  (assoc :session-id (uuid/next))
                                  (assoc-in [:files library] (assoc (payload library) :library-of consumer
                                                                    :library-link-id [opening (uuid/next)])))
                       (dps/initialize-persistence) (thp/local-commit library) ::dps/force-persist)
            (await (request :update-file-v2 0))
            (ptk/emit! store (dwl/unlink-file-from-library consumer library))
            (await (reply :unlink-file-from-library 0 nil))
            (await (reply :get-file-libraries 0 []))
            (let [result (connect library)]
              (await (link 0 library))
              (await (request :get-file 0))
              (ptk/emit! store (dps/reconcile-restored-library {:file-id library :revn 4 :vern 1}))
              (when-not (= scenario :post-last)
                (await (fail)))
              (when (= scenario :post-first)
                (let [demand (get-in @store [:persistence :library-restores library])]
                  (ptk/emit! store (dps/resume-unloaded-library-restore
                                    (assoc demand :library-link-id [opening (uuid/next)]) library))
                  (await (async/settle))
                  (t/is (= demand (get-in @store [:persistence :library-restores library])))))
              (t/is (= 1 (count (calls :get-file))))
              (if (= scenario :success)
                (do (await (reply :get-file 0 restored))
                    (t/is (= library (obj/get (:resolved (await result)) "$id"))))
                (do
                  (if (= scenario :empty)
                    (rx/end! (await (request :get-file 0)))
                    (do
                      (await (reply :get-file 0 (ex-info "Missing" {:type :not-found})))
                      (await (request :get-file-libraries 2))
                      (when (or dropped? (= scenario :expired))
                        (rx/push! backoff :tick)
                        (await (async/wait-for-store store #(get-in @store [:persistence :retry-after-read])
                                                     "backoff expires during the refresh"))
                        (t/is (nil? (dps/retry-after-file-read @store consumer))))
                      (t/is (= 1 (count (calls :get-file))))
                      (case scenario
                        :absent (await (reply :get-file-libraries 2 []))
                        :broken (do
                                  (await (reply :get-file-libraries 2 [{:id library}]))
                                  (await (reply :get-file 1 failure)))
                        :empty-refresh (rx/end! (await (request :get-file-libraries 2)))
                        :marked (do
                                  (await (reply :get-file-libraries 2 [{:id library :deleted-at (js/Date. 1)}]))
                                  (rx/end! (await (request :get-linked-library 0))))
                        (await (reply :get-file-libraries 2 failure)))))
                  (t/is (some? (:rejected (await result))))
                  (t/is (= (when-not dropped? consumer) (get-in @store [:files library :library-of])))
                  (when (= scenario :post-last)
                    (t/is (= 1 (count (calls :get-file))))
                    (await (fail)))
                  (if dropped?
                    (do
                      (await (async/settle))
                      (t/is (= [library library] (posts)))
                      (let [params (get-in (calls :update-file-v2) [1 :params])]
                        (t/is (= (:commits params) (get-in (calls :update-file-v2) [0 :params :commits])))
                        (await (reply :update-file-v2 1 (thp/save-response (:revn params) (:vern params))))))
                    (do
                      (rx/push! backoff :tick)
                      (await (async/settle))
                      (t/is (= [library] (posts)))
                      (if (= scenario :marked)
                        (await (reply :get-linked-library 1 (assoc restored :deleted-at (js/Date. 1))))
                        (await (reply :get-file 1 restored)))))))
              (await (async/settle))
              (t/is (= (case scenario :marked [1 2] (:absent :success) [1 0] [2 0])
                       (mapv #(count (calls %)) [:get-file :get-linked-library])))
              (t/is (= (= scenario :marked) (some? (get-in @store [:files library :deleted-at]))))
              (if dropped?
                (t/is (nil? (get-in @store [:files library])))
                (t/is (= [4 1] ((juxt :revn :vern) (get-in @store [:files library])))))
              (ptk/emit! store edit ::dps/force-persist)
              (await (async/settle))
              (t/is (= (if dropped? [library library consumer] [library consumer]) (posts)))
              (let [params (get-in (calls :update-file-v2) [save-idx :params])]
                (t/is (= (:id @edit) (get-in params [:commits 0 :commit-id])))
                (await (reply :update-file-v2 save-idx (thp/save-response (:revn params) (:vern params))))
                (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status])) "A saves")))
              (t/is (empty? (get-in @store [:persistence :queue])))
              (t/is (= [(= scenario :success)] (mapv :success (finished)))))))))
     :unlinks 1)))

(t/deftest ^:async restore-continues-when-the-old-save-fails-before-the-refresh
  (await (check-unloaded-restore-after-save-failure :post-first)))

(t/deftest ^:async restore-continues-when-the-old-save-fails-after-the-refresh
  (await (check-unloaded-restore-after-save-failure :post-last)))

(t/deftest ^:async restore-continues-when-backoff-expires-during-the-refresh
  (await (check-unloaded-restore-after-save-failure :expired)))

(t/deftest ^:async an-empty-inventory-releases-the-expired-retry
  (await (check-unloaded-restore-after-save-failure :absent)))

(t/deftest ^:async a-failed-content-read-releases-the-expired-retry
  (await (check-unloaded-restore-after-save-failure :broken)))

(t/deftest ^:async a-covering-initial-read-after-a-failed-save-needs-no-extra-read
  (await (check-unloaded-restore-after-save-failure :success)))

(t/deftest ^:async empty-loads-release-the-restore-through-the-current-route
  (await (check-unloaded-restore-after-save-failure :empty))
  (await (check-unloaded-restore-after-save-failure :empty-refresh))
  (await (check-unloaded-restore-after-save-failure :marked)))

(t/deftest ^:async connect-library-rejects-an-inventory-discarded-for-a-newer-route
  (await
   (with-connections
     (^:async fn [{:keys [library other connect publish request reply]}]
       (let [first-result (connect library)]
         (await (publish 0))
         (await (reply :link-file-to-library 0 []))
         (await (request :get-file-libraries 0))
         (let [second-result (connect other)]
           (await (publish 1))
           (await (reply :link-file-to-library 1 [library]))
           (await (request :get-file-libraries 1))
           (await (reply :get-file-libraries 0 [{:id library}]))
           (t/is (some? (:rejected (await first-result))))
           (await (reply :get-file-libraries 1 [{:id other}]))
           (await (reply :get-file 0 (payload other)))
           (t/is (= other (obj/get (:resolved (await second-result)) "$id")))))))))

(t/deftest ^:async connect-library-rejects-an-empty-read-without-waiting-for-thumbnails
  (await
   (with-connections
     (^:async fn [{:keys [library connect link request calls]}]
       (let [result (connect library)]
         (await (link 0 library))
         (rx/end! (await (request :get-file 0)))
         (t/is (some? (:rejected (await result))))
         (t/is (= 1 (count (calls :get-file)))))))))

(t/deftest ^:async connect-library-does-not-depend-on-usage-statistics
  (await
   (with-connections
     (^:async fn [{:keys [library connect link reply]}]
       (let [result (connect library)]
         (await (link 0 library))
         (await (reply :get-library-usage 0 (js/Error. "Statistics failed")))
         (await (reply :get-file 0 (payload library)))
         (t/is (= library (obj/get (:resolved (await result)) "$id"))))))))

(t/deftest ^:async connect-library-rejects-when-the-target-load-loses-admission
  (await
   (with-connections
     (^:async fn [{:keys [store library connect publish reply calls]}]
       (let [synced (js/Date.)
             result (connect library)]
         (ptk/emit! store #(assoc-in % [:files library]
                                     (assoc (payload library) :library-of (:current-file-id %)
                                            :library-link-id [(:workspace-load-id %) library])))
         ;; Advance inventory order between applying the metadata and admitting the load.
         (add-watch store ::advance-inventory
                    (fn [key _ _ state]
                      (when (= synced (get-in state [:files library :synced-at]))
                        (remove-watch store key)
                        (ptk/emit! store #(update-in % [::dwl/inventory-order :entries library] inc)))))
         (await (publish 0))
         (await (reply :link-file-to-library 0 []))
         (await (reply :get-file-libraries 0 [{:id library :synced-at synced}]))
         (t/is (some? (:rejected (await result))))
         (t/is (empty? (calls :get-file))))))))

(t/deftest ^:async connect-library-correlates-reversed-writes-to-the-same-target
  (await
   (with-connections
     (^:async fn [{:keys [library connect publish request reply finished]}]
       (let [first-result (connect library)]
         (await (publish 0))
         (await (request :link-file-to-library 0))
         (let [second-result (connect library)]
           (await (publish 1))
           (await (reply :link-file-to-library 1 []))
           (await (reply :get-file-libraries 0 [{:id library}]))
           (await (reply :get-file 0 (payload library)))
           (t/is (= library (obj/get (:resolved (await second-result)) "$id")))
           (t/is (= 1 (count (finished))))
           (await (reply :link-file-to-library 0 (js/Error. "First write failed")))
           (t/is (some? (:rejected (await first-result))))))))))

(t/deftest tokens-source-rejects-marked-and-stale-libraries-before-dispatch
  (let [id      (uuid/next)
        source  (uuid/next)
        load-id (uuid/next)
        tokens  (ctob/add-set (ctob/make-tokens-lib) (ctob/make-token-set :name "Brand"))
        state   (atom {:current-file-id id :workspace-load-id load-id
                       :permissions {:can-edit true}
                       :plugins {:flags {plugin-id {:throw-validation-errors true}}}
                       :files {id {:id id :data {:id id :tokens-source source}}
                               source {:id source :library-of id :deleted-at (js/Date.)
                                       :library-link-id [load-id (uuid/next)]
                                       :data {:id source :tokens-lib tokens}}}})
        events  (atom [])]
    (with-redefs [st/state state
                  st/emit! (mock/stub (fn [event] (swap! events conj (ptk/type event))))]
      (let [^js context (library/library-subcontext plugin-id)
            ^js proxy   (.-tokensSource context)]
        (t/is (= (str source) (.-id proxy)))
        (set! (.-tokensSource context) proxy)
        (swap! state assoc :workspace-load-id (uuid/next))
        (t/is (= (str source) (.. context -tokensSource -id)))
        (set! (.-tokensSource context) proxy)
        (t/is (empty? @events))
        (set! (.-tokensSource context) (.-local context))
        (t/is (= [:app.main.data.workspace.tokens.library-edit/set-tokens-source] @events))
        (swap! state update-in [:files id :data] dissoc :tokens-source)
        (reset! events [])
        (t/is (thrown-with-msg? js/Error #"Library is in the trash"
                                (set! (.-tokensSource context) proxy)))
        (t/is (empty? @events))
        (swap! state update-in [:files source] dissoc :deleted-at)
        (t/is (thrown-with-msg? js/Error #"Library is not connected"
                                (set! (.-tokensSource context) proxy)))
        (t/is (empty? @events))
        (swap! state assoc-in [:files source :library-link-id] [(:workspace-load-id @state) (uuid/next)])
        (set! (.-tokensSource context) proxy)
        (t/is (= [:app.main.data.workspace.tokens.library-edit/set-tokens-source] @events))))))
