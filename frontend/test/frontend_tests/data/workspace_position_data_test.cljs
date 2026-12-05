;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-position-data-test
  "Position data for texts edited in local commits, left unset while a page
  is still loading into WASM."
  (:require
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.main.data.workspace :as dw]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as tha]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before cthi/reset-idmap!})

(def ^:private text-id (random-uuid))
(def ^:private rect-id (random-uuid))
(def ^:private deleted-text-id (random-uuid))

(def ^:private objects
  {text-id         {:id text-id :type :text}
   rect-id         {:id rect-id :type :rect}
   deleted-text-id {:id deleted-text-id :type :text}})

(def ^:private commits
  [{:redo-changes [{:type :mod-obj :id text-id}
                   {:type :mod-obj :id rect-id}
                   {:type :del-obj :id deleted-text-id}]}])

(def ^:private position-data
  [{:x 0 :y 0 :width 80 :height 16 :text "hello"}])

(defn- get-with-loading
  "Runs `get-text-position-data` with the WASM loading flag set to `loading`,
  counting calls to `calculate-position-data`."
  [loading]
  (let [calls (atom 0)]
    (reset! wasm.api/shapes-loading? loading)
    (try
      (with-redefs [wasm.api/calculate-position-data
                    (fn [_shape]
                      (swap! calls inc)
                      position-data)]
        {:result (vec (dw/get-text-position-data commits objects))
         :calls  @calls})
      (finally
        (reset! wasm.api/shapes-loading? false)))))

(t/deftest computes-position-data-for-edited-texts
  (let [{:keys [result calls]} (get-with-loading false)]
    (t/is (= [[text-id position-data]] result))
    (t/is (= 1 calls))))

(t/deftest leaves-position-data-unset-while-shapes-load
  (let [{:keys [result calls]} (get-with-loading true)]
    (t/is (= [[text-id nil]] result))
    (t/is (zero? calls))))

(t/deftest ^:async schedule-page-position-data-waits-for-wasm-paint
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        store   (ths/setup-store file {:renderer :wasm})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        events  (atom [])
        stream  (rx/subject)]
    (let [watch (ptk/watch (dw/schedule-page-position-data file-id page-id)
                           @store
                           stream)
          done  (tha/observe watch
                             :on-next #(swap! events conj %)
                             :timeout-ms 2000)]
      (await (tha/settle))
      (t/is (empty? @events)
            "must not fill position-data before page-painted")
      (rx/push! stream (ptk/data-event ::wasm.api/page-painted page-id))
      (await done)
      (t/is (= [::dw/update-page-position-data]
               (mapv ptk/type @events))))))

(t/deftest ^:async schedule-page-position-data-misses-paint-emitted-first
  ;; Vern reload must subscribe the schedule watch before emit-page-painted:
  ;; the store stream is hot, so a paint that already fired is not replayed.
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        store   (ths/setup-store file {:renderer :wasm})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        events  (atom [])
        stream  (rx/subject)]
    (rx/push! stream (ptk/data-event ::wasm.api/page-painted page-id))
    (let [sub (->> (ptk/watch (dw/schedule-page-position-data file-id page-id)
                              @store
                              stream)
                   (rx/subs! #(swap! events conj %)))]
      (try
        (await (tha/settle))
        (t/is (empty? @events)
              "a paint emitted before the watch must not start the fill")
        (finally
          (rx/dispose! sub))))))

(t/deftest ^:async schedule-page-position-data-runs-immediately-without-wasm
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        store   (ths/setup-store file {:renderer :svg})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        events  (atom [])]
    (await (tha/observe
            (ptk/watch (dw/schedule-page-position-data file-id page-id)
                       @store
                       (rx/empty))
            :on-next #(swap! events conj %)))
    (t/is (= [::dw/update-page-position-data]
             (mapv ptk/type @events)))))

(defn- file-with-texts-missing-position-data
  [n]
  (reduce
   (fn [file i]
     (ctho/add-text file (keyword (str "text" i)) (str "t" i)))
   (cthf/sample-file :file1 :page-label :page1)
   (range n)))

(t/deftest ^:async update-page-position-data-commits-in-chunks
  (let [;; One past the chunk size forces two commits with async yields.
        n        17
        file     (file-with-texts-missing-position-data n)
        store    (ths/setup-store file {:renderer :wasm})
        commits  (atom [])
        sub      (->> (ptk/input-stream store)
                      (rx/filter (ptk/type? :app.main.data.changes/commit-changes))
                      (rx/subs! #(swap! commits conj %)))]
    (await
     (mock/with-mocks*
       {wasm.api/calculate-position-data (mock/stub (fn [_] position-data))}
       (ptk/emit! store (dw/update-page-position-data))
       (await (tha/wait-for #(= 2 (count @commits)) "two chunk commits"))))
    (rx/dispose! sub)
    (t/is (= 2 (count @commits)))))
