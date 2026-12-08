;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-pages-test
  (:require
   [app.common.files.changes :as cpc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.common :as dcm]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.router :as rt]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.persistence :as thp]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before cthi/reset-idmap!})

(defn- make-three-pages
  []
  (-> (cthf/sample-file :file1 :page-label :page1)
      (cthf/add-sample-page :page2)
      (cthf/add-sample-page :page3)
      (cthf/switch-to-page :page1)))

(defn- get-watch-state
  [file]
  {:current-file-id (:id file)
   :current-page-id (cthf/current-page-id file)
   :permissions {:can-edit true}
   :files {(:id file) file}})

(defn- ^:async get-events
  [state event]
  (let [events (atom [])]
    (await (async/observe (ptk/watch event state (rx/empty))
                          :on-next #(swap! events conj %)))
    @events))

(defn- ^:async get-emitted-data
  [state events event-type data-type]
  (when-some [event (some #(when (= event-type (ptk/type %)) %) events)]
    (let [outputs (await (get-events state event))]
      (some #(when (= data-type (ptk/type %)) @%) outputs))))

(t/deftest ^:async relocate-page-ignores-a-drop-without-a-source-id
  (let [state  (get-watch-state (make-three-pages))
        target (cthi/id :page2)
        events (await (get-events state (dw/relocate-page nil target 1 1)))]
    (t/is (empty? events))))

(t/deftest ^:async relocate-page-ignores-a-source-deleted-by-a-peer
  (let [file   (make-three-pages)
        source (cthi/id :page3)
        target (cthi/id :page2)
        file   (update file :data cpc/process-changes [{:type :del-page :id source}])
        state  (get-watch-state file)
        events (await (get-events state (dw/relocate-page source target 1 1)))]
    (t/is (empty? events))))

(t/deftest ^:async relocate-page-ignores-a-target-deleted-by-a-peer
  (let [file   (make-three-pages)
        source (cthi/id :page1)
        target (cthi/id :page2)
        drop   (dw/relocate-page source target 1 2)
        file   (update file :data cpc/process-changes [{:type :del-page :id target}])
        events (await (get-events (get-watch-state file) drop))]
    (t/is (empty? events))))

(t/deftest ^:async relocate-page-ignores-a-target-moved-by-a-peer
  (let [file   (make-three-pages)
        source (cthi/id :page1)
        target (cthi/id :page2)
        drop   (dw/relocate-page source target 1 2)
        file   (update file :data cpc/process-changes [{:type :mov-page :id target :index 3}])
        events (await (get-events (get-watch-state file) drop))]
    (t/is (empty? events))))

(t/deftest ^:async relocate-page-ignores-an-order-with-a-hole
  (let [file   (make-three-pages)
        source (cthi/id :page2)
        target (cthi/id :page1)
        file   (update-in file [:data :pages] #(into [nil] %))
        state  (get-watch-state file)
        events (await (get-events state (dw/relocate-page source target 1 1)))]
    (t/is (empty? events))))

(t/deftest ^:async relocate-page-ignores-an-order-with-a-repeated-page
  (let [file   (make-three-pages)
        source (cthi/id :page2)
        target (cthi/id :page1)
        file   (update-in file [:data :pages] conj target)
        events (await (get-events (get-watch-state file) (dw/relocate-page source target 0 0)))]
    (t/is (empty? events))))

(defn- ^:async get-drop-events-at
  [index]
  (let [state  (get-watch-state (make-three-pages))
        source (cthi/id :page1)
        target (cthi/id :page2)]
    (await (get-events state (dw/relocate-page source target 1 index)))))

(t/deftest ^:async relocate-page-ignores-a-missing-insertion-index
  (t/is (empty? (await (get-drop-events-at nil)))))

(t/deftest ^:async relocate-page-ignores-a-negative-insertion-index
  (t/is (empty? (await (get-drop-events-at -1)))))

(t/deftest ^:async relocate-page-ignores-a-fractional-insertion-index
  (t/is (empty? (await (get-drop-events-at 1.5)))))

(t/deftest ^:async relocate-page-ignores-an-insertion-index-past-the-end
  (t/is (empty? (await (get-drop-events-at 4)))))

(t/deftest ^:async relocating-above-the-first-page-preserves-the-move-indices
  (let [file   (make-three-pages)
        page1  (cthi/id :page1)
        page2  (cthi/id :page2)
        page3  (cthi/id :page3)
        state  (get-watch-state file)
        events (await (get-events state (dw/relocate-page page3 page1 0 0)))
        commit (await (get-emitted-data state events ::dch/commit-changes ::dch/commit))
        after  (cpc/process-changes (:data file) (:redo-changes commit))]
    (t/is (= [{:type :mov-page :id page3 :index 0}] (:redo-changes commit)))
    (t/is (= [{:type :mov-page :id page3 :index 2}] (:undo-changes commit)))
    (t/is (= [page3 page1 page2] (:pages after)))))

(t/deftest ^:async relocating-below-the-last-page-preserves-the-move-indices
  (let [file   (make-three-pages)
        page1  (cthi/id :page1)
        page2  (cthi/id :page2)
        page3  (cthi/id :page3)
        state  (get-watch-state file)
        events (await (get-events state (dw/relocate-page page1 page3 2 3)))
        commit (await (get-emitted-data state events ::dch/commit-changes ::dch/commit))
        after  (cpc/process-changes (:data file) (:redo-changes commit))]
    (t/is (= [{:type :mov-page :id page1 :index 3}] (:redo-changes commit)))
    (t/is (= [{:type :mov-page :id page1 :index 0}] (:undo-changes commit)))
    (t/is (= [page2 page3 page1] (:pages after)))))

(t/deftest page-rows-skip-invalid-entries-without-renumbering-the-valid-rows
  (let [file   (make-three-pages)
        page1  (cthi/id :page1)
        page2  (cthi/id :page2)
        page3  (cthi/id :page3)
        absent (uuid/next)
        fdata  (-> (:data file)
                   (assoc :pages [page1 nil absent page2 page3 page1])
                   (assoc-in [:pages-index page2 :id] page3))]
    (t/is (= [[0 page1] [4 page3]] (dwpg/get-page-rows fdata)))))

(t/deftest ^:async delete-page-ignores-a-missing-page
  (let [file   (make-three-pages)
        state  (get-watch-state file)
        events (await (get-events state (dwpg/delete-page (uuid/next))))]
    (t/is (empty? events))))

(t/deftest ^:async delete-page-ignores-a-mismatched-id
  (let [file   (make-three-pages)
        page2  (cthi/id :page2)
        file   (assoc-in file [:data :pages-index page2 :id] (cthi/id :page3))
        state  (get-watch-state file)
        events (await (get-events state (dwpg/delete-page page2)))]
    (t/is (empty? events))))

(t/deftest ^:async delete-page-rechecks-the-last-valid-page-on-confirmation
  (let [file    (-> (cthf/sample-file :file1 :page-label :page1)
                    (ctho/add-minimal-component :component1 :main1)
                    (cthf/add-sample-page :page2)
                    (cthf/switch-to-page :page1)
                    (update-in [:data :pages] conj nil))
        page1   (cthi/id :page1)
        page2   (cthi/id :page2)
        confirm (dwpg/delete-page page1)
        file    (update file :data cpc/process-changes [{:type :del-page :id page2}])
        state   (get-watch-state file)
        events  (await (get-events state confirm))]
    (t/is (= [page1 nil] (get-in file [:data :pages])))
    (t/is (empty? events) "No commit, including component changes, or navigation is emitted")))

(t/deftest ^:async deleting-the-active-page-navigates-past-a-hole
  (let [file     (make-three-pages)
        page1    (cthi/id :page1)
        page2    (cthi/id :page2)
        file     (update-in file [:data :pages] #(into [nil] %))
        state    (get-watch-state file)
        events   (await (get-events state (dwpg/delete-page page1)))
        commit   (await (get-emitted-data state events ::dch/commit-changes ::dch/commit))
        nav      (await (get-emitted-data state events ::dcm/go-to-workspace ::rt/navigate))
        after    (cpc/process-changes (:data file) (:redo-changes commit))
        restored (cpc/process-changes after (:undo-changes commit))]
    (t/is (= [{:type :del-page :id page1}] (:redo-changes commit)))
    (t/is (= page2 (get-in nav [:params :page-id])))
    (t/is (= (get-in file [:data :pages]) (:pages restored)))))

(t/deftest ^:async delete-pages-ignores-a-page-deleted-after-selection
  (let [file   (make-three-pages)
        page1  (cthi/id :page1)
        page2  (cthi/id :page2)
        page3  (cthi/id :page3)
        delete (dwpg/delete-pages [page2 page3])
        file   (update file :data cpc/process-changes [{:type :del-page :id page3}])
        state  (get-watch-state file)
        events (await (get-events state delete))
        commit (await (get-emitted-data state events ::dch/commit-changes ::dch/commit))
        after  (cpc/process-changes (:data file) (:redo-changes commit))]
    (t/is (= [{:type :del-page :id page2}] (:redo-changes commit)))
    (t/is (= [page1] (:pages after)))))

(t/deftest ^:async delete-pages-across-a-hole-restores-the-original-order-on-undo
  (let [file     (make-three-pages)
        page1    (cthi/id :page1)
        page2    (cthi/id :page2)
        page3    (cthi/id :page3)
        file     (assoc-in file [:data :pages] [nil page1 page2 nil page3])
        state    (get-watch-state file)
        events   (await (get-events state (dwpg/delete-pages [page3 nil page1])))
        commit   (await (get-emitted-data state events ::dch/commit-changes ::dch/commit))
        nav      (await (get-emitted-data state events ::dcm/go-to-workspace ::rt/navigate))
        after    (cpc/process-changes (:data file) (:redo-changes commit))
        restored (cpc/process-changes after (:undo-changes commit))]
    (t/is (= [{:type :del-page :id page3} {:type :del-page :id page1}]
             (:redo-changes commit)))
    (t/is (= [nil page2 nil] (:pages after)))
    (t/is (= page2 (get-in nav [:params :page-id])))
    (t/is (= [nil page1 page2 nil page3] (:pages restored)))
    (t/is (= (get-in file [:data :pages-index]) (:pages-index restored)))))

(t/deftest ^:async delete-pages-keeps-the-first-valid-page
  (let [file   (make-three-pages)
        page1  (cthi/id :page1)
        page2  (cthi/id :page2)
        page3  (cthi/id :page3)
        file   (assoc-in file [:data :pages] [nil page1 page2 page3])
        state  (get-watch-state file)
        events (await (get-events state (dwpg/delete-pages [page3 page2 page1])))
        commit (await (get-emitted-data state events ::dch/commit-changes ::dch/commit))
        after  (cpc/process-changes (:data file) (:redo-changes commit))]
    (t/is (= [{:type :del-page :id page3} {:type :del-page :id page2}]
             (:redo-changes commit)))
    (t/is (= [nil page1] (:pages after)))))

(t/deftest ^:async delete-pages-ignores-a-selection-with-no-valid-pages
  (let [file   (make-three-pages)
        page2  (cthi/id :page2)
        file   (-> file
                   (update-in [:data :pages] conj nil)
                   (update-in [:data :pages-index page2] dissoc :id))
        events (await (get-events (get-watch-state file)
                                  (dwpg/delete-pages [page2 nil (uuid/next)])))]
    (t/is (empty? events))))

(t/deftest ^:async invalid-drop-does-not-join-the-batch-of-valid-edits
  (let [file     (make-three-pages)
        page1    (cthi/id :page1)
        page2    (cthi/id :page2)
        fdata    (update (:data file) :pages conj nil)
        expected [[{:type :mod-page :id page1 :name "First edit"}]
                  [{:type :mod-page :id page2 :name "Second edit"}]]]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests failures]}]
         (let [get-updates #(keep (fn [[cmd params]] (when (= :update-file cmd) params)) @requests)]
           (ptk/emit! store (thp/open-file file-id page1 fdata)
                      (dwpg/rename-page page1 "First edit")
                      (dw/relocate-page page2 page1 0 0)
                      (dwpg/rename-page page2 "Second edit"))
           (await (async/wait-for #(<= 2 (count (get-in @store [:persistence :buffer])))
                                  "both page edits to reach the persistence buffer"))
           (t/is (= expected (mapv :redo-changes (get-in @store [:persistence :buffer]))))
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for #(seq (get-updates)) "the buffer to reach update-file"))
           (await (async/wait-for #(and (= :saved (get-in @store [:persistence :status]))
                                        (empty? (get-in @store [:persistence :queue])))
                                  "the edit batch to be saved"))
           (t/is (= expected (into [] (comp (mapcat :changes-with-metadata) (map :changes))
                                   (get-updates))))
           (t/is (empty? @failures))))
       (fn [_ _] (->> (rx/of {:revn 1}) (rx/observe-on :async)))))))
