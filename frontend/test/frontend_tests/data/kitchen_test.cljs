;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.kitchen-test
  "Turning Kitchen experiments on and off writes the user's
  `:experiments` profile prop."
  (:require
   [app.common.data :as d]
   [app.common.kitchen.installed :as installed]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.kitchen :as dk]
   [app.main.data.profile :as du]
   [app.main.data.workspace.clipboard :as dwcp]
   [app.main.features :as features]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.kitchen :as kitchen]
   [potok.v2.core :as ptk]))

(defn- state-with-experiments
  [experiments]
  {:profile {:props {:experiments experiments}}})

(defn- ^:async apply-event
  "Runs `event` against `state` and returns the state after the props
  update it emits. The RPC call of that update is not run."
  [event state]
  (let [events (atom [])
        done   (async/observe (ptk/watch event state (rx/subject))
                              :on-next #(swap! events conj %))]
    (await done)
    (t/is (= [::du/update-profile-props] (map ptk/type @events)))
    (reduce #(ptk/update %2 %1) state @events)))

(defn- get-experiments
  [state]
  (get-in state [:profile :props :experiments]))

(t/deftest ^:async enable-experiment-adds-it-to-the-profile
  (let [state (await (kitchen/with-installed
                       #(apply-event (dk/enable-experiment :viewer-board-link)
                                     (state-with-experiments nil))))]
    (t/is (= {:viewer-board-link {}} (get-experiments state)))))

(t/deftest ^:async disable-experiment-removes-it-from-the-profile
  (let [state (await (apply-event (dk/disable-experiment :viewer-board-link)
                                  (state-with-experiments {:viewer-board-link {}
                                                           :font-change {}})))]
    (t/is (= {:font-change {}} (get-experiments state)))))

(t/deftest ^:async select-experiment-variant-stores-it-in-the-profile
  (let [state (await (kitchen/with-installed
                       #(apply-event (dk/select-experiment-variant :double-click-last-shape :last-size)
                                     (state-with-experiments nil))))]
    (t/is (= {:double-click-last-shape {:variant :last-size}} (get-experiments state)))))

(t/deftest ^:async enable-experiment-adds-what-it-requires
  (let [state (await (kitchen/with-installed
                       #(apply-event (dk/enable-experiment :notes-list)
                                     (state-with-experiments nil))))]
    (t/is (= {:notes-list {} :shape-notes {}} (get-experiments state)))))

(t/deftest ^:async disable-experiment-removes-what-requires-it
  (let [state (await (kitchen/with-installed
                       #(apply-event (dk/disable-experiment :shape-notes)
                                     (state-with-experiments {:notes-list {}
                                                              :shape-notes {}
                                                              :font-change {}}))))]
    (t/is (= {:font-change {}} (get-experiments state)))))

(t/deftest active-experiments-come-from-the-profile
  (kitchen/with-installed
    (fn []
      (t/is (= {:double-click-last-shape :last-size}
               (dk/get-active-experiments
                (state-with-experiments {:double-click-last-shape {:variant :last-size}
                                         :not-installed {}})))))))

(t/deftest no-experiment-is-active-when-none-is-installed
  (t/is (= {} (dk/get-active-experiments
               (state-with-experiments {:double-click-last-shape {:variant :last-size}})))))

(defn- state-with-file
  [experiments kitchen]
  (-> (state-with-experiments experiments)
      (assoc :current-file-id :file)
      (assoc-in [:files :file] {:id :file :kitchen kitchen})))

(t/deftest active-experiments-include-what-the-open-file-requires
  (kitchen/with-installed
    (fn []
      (t/is (= {:font-change :default
                :double-click-last-shape :default-size}
               (dk/get-active-experiments
                (state-with-file {:font-change {}}
                                 {:required {:double-click-last-shape {:variant :default-size}}})))))))

(t/deftest the-file-variant-wins-over-the-user-variant
  (kitchen/with-installed
    (fn []
      (t/is (= {:double-click-last-shape :default-size}
               (dk/get-active-experiments
                (state-with-file {:double-click-last-shape {:variant :last-size}}
                                 {:required {:double-click-last-shape {:variant :default-size}}})))))))

(t/deftest file-kitchen-changed-stores-the-new-data
  (let [kitchen {:required {:font-change {:variant :default}}}
        state   (ptk/update (dk/file-kitchen-changed :file kitchen)
                            (state-with-file nil nil))]
    (t/is (= kitchen (get-in state [:files :file :kitchen])))))

(t/deftest file-kitchen-changed-ignores-a-file-not-loaded
  (let [state (state-with-file nil nil)]
    (t/is (= state (ptk/update (dk/file-kitchen-changed :other {:required {}}) state)))))

;; ---- Instance status

(t/deftest a-disabled-experiment-is-not-active
  (kitchen/with-installed
    (fn []
      (t/is (= {:font-change :default}
               (dk/get-active-experiments
                (-> (state-with-file {:font-change {} :viewer-board-link {}}
                                     {:required {:double-click-last-shape {:variant :default-size}}})
                    (assoc-in [:kitchen :status] {:disabled #{:viewer-board-link
                                                              :double-click-last-shape}
                                                  :removed #{}}))))))))

(t/deftest status-fetched-stores-the-status
  (let [status {:disabled #{:font-change} :removed #{:gone}}]
    (t/is (= status (dk/get-status (ptk/update (dk/status-fetched status) {}))))))

(t/deftest ^:async the-stored-status-is-used-without-a-request
  (let [status {:disabled #{} :removed #{:gone}}
        values (atom [])]
    (await (async/observe (dk/get-status-s {:kitchen {:status status}})
                          :on-next #(swap! values conj %)))
    (t/is (= [status] @values))))

(t/deftest file-states-use-the-status
  (kitchen/with-installed
    (fn []
      (t/is (= [{:id :font-change :state :disabled}
                {:id :gone :state :removed}
                {:id :viewer-board-link :state :active}]
               (dk/get-file-states {:kitchen {:required {:font-change {:variant :default}
                                                         :gone {:variant :default}
                                                         :viewer-board-link {:variant :default}}}}
                                   {:disabled #{:font-change} :removed #{:gone}}))))))

;; ---- Keeping data out of a file

(defn- ^:async commit-of
  "Returns the commit `commit-changes` makes of `changes` in a file with
  the Kitchen data `kitchen`."
  [kitchen changes]
  (let [file-id (uuid/next)
        state   {:current-file-id file-id
                 :permissions {:can-edit true}
                 :files {file-id {:id file-id :revn 0 :vern 0 :kitchen kitchen}}}
        events  (atom [])]
    (await (async/observe (->> (ptk/watch (dch/commit-changes {:redo-changes changes :undo-changes []})
                                          state (rx/empty))
                               ;; the commit is applied locally first, and only then
                               ;; emitted: its wrapper's watch gives it
                               (rx/mapcat #(ptk/watch % state (rx/empty))))
                          :on-next #(swap! events conj %)))
    (deref (d/seek #(= ::dch/commit (ptk/type %)) @events))))

(defn- note-change
  []
  {:type :mod-obj
   :id (uuid/next)
   :page-id (uuid/next)
   :operations [{:type :set :attr :exp.font-change/note :val "a"}
                {:type :set :attr :name :val "b"}]})

(t/deftest ^:async a-commit-drops-data-of-an-excluded-experiment
  (let [commit (await (kitchen/with-installed
                        #(commit-of {:excluded #{:font-change}} [(note-change)])))]
    (t/is (= [{:type :set :attr :name :val "b"}]
             (-> commit :redo-changes first :operations)))))

(t/deftest ^:async a-commit-keeps-data-of-an-accepted-experiment
  (let [commit (await (kitchen/with-installed
                        #(commit-of nil [(note-change)])))]
    (t/is (= 2 (count (-> commit :redo-changes first :operations))))))

(def ^:private with-marker
  (conj kitchen/experiments
        {:id :round-joins
         :name "Round joins"
         :description "Test experiment that marks files and draws them."
         :variants [{:id :default :name "Default"}]
         :marker true
         :renders true}))

(defn- marks-of
  "Returns the changes a commit of `changes` sends in a file with the
  Kitchen data `kitchen`, for a user with `experiments`. Core's change
  schema has no mark types, only the woven one does, so this tests the
  marks without a commit."
  [kitchen experiments changes]
  (let [file-id (uuid/next)
        state   {:current-file-id file-id
                 :profile {:props {:experiments experiments}}
                 :files {file-id {:id file-id :kitchen kitchen}}}]
    (with-redefs [installed/experiments with-marker]
      (#'dch/add-marks state file-id changes))))

(t/deftest a-commit-marks-the-file-with-the-user-marker-experiment
  (t/is (= [:mod-obj :exp.round-joins/mark]
           (map :type (marks-of nil {:round-joins {}} [(note-change)])))))

(t/deftest a-file-that-requires-the-marker-gets-no-mark
  (t/is (= [:mod-obj]
           (map :type (marks-of {:required {:round-joins {:variant :default}}}
                                {:round-joins {}}
                                [(note-change)])))))

(t/deftest an-empty-commit-gets-no-mark
  (t/is (= [] (marks-of nil {:round-joins {}} []))))

(t/deftest a-rendering-experiment-forces-the-wasm-renderer
  (with-redefs [installed/experiments with-marker]
    (let [state (ptk/update (features/use-file-experiments {:required {:round-joins {:variant :default}}})
                            {:features #{"components/v2"}})]
      (t/is (= #{"components/v2" "render-wasm/v1" "text-editor-wasm/v1"} (:features state)))
      (t/testing "and outside the file the user's own choice is back"
        (t/is (= #{"components/v2"}
                 (:features (ptk/update (features/use-file-experiments nil) state))))))))

(t/deftest a-user-rendering-experiment-forces-the-wasm-renderer
  (with-redefs [installed/experiments with-marker]
    (t/is (contains? (:features (ptk/update (features/use-file-experiments nil)
                                            {:features #{}
                                             :profile {:props {:experiments {:round-joins {}}}}}))
                     "render-wasm/v1"))))

(t/deftest the-wasm-renderer-the-user-chose-stays-on
  (with-redefs [installed/experiments with-marker]
    (let [state (ptk/update (features/use-file-experiments nil)
                            {:features #{"render-wasm/v1" "text-editor-wasm/v1"}})]
      (t/is (contains? (:features state) "render-wasm/v1")))))

(t/deftest a-paste-drops-data-of-experiments-not-on
  (kitchen/with-installed
    (fn []
      (let [state (state-with-file {:font-change {}} nil)
            pdata {:type :copied-shapes
                   :objects {1 {:name "a"
                                :exp.font-change/note "kept"
                                :exp.viewer-board-link/link "dropped"}}}]
        (t/is (= {1 {:name "a" :exp.font-change/note "kept"}}
                 (:objects (#'dwcp/remove-inactive-data state pdata))))))))

(t/deftest a-paste-drops-shapes-of-an-experiment-type-not-on
  (kitchen/with-installed
    (fn []
      (let [state (state-with-file {} nil)
            top   (uuid/custom 1)
            star  (uuid/custom 2)
            child (uuid/custom 3)
            pdata {:type :copied-shapes
                   :selected #{top star}
                   :objects {top   {:id top :type :rect :parent-id uuid/zero}
                             star  {:id star :type :exp.font-change/star :parent-id uuid/zero
                                    :shapes [child]}
                             child {:id child :type :rect :parent-id star}}}
            pdata (#'dwcp/remove-inactive-data state pdata)]
        (t/is (= #{top child} (set (keys (:objects pdata)))))
        (t/is (= uuid/zero (get-in pdata [:objects child :parent-id])))
        (t/is (= #{top child} (:selected pdata)))))))

(t/deftest experiment-names-come-from-the-build
  (with-redefs [installed/left-out [{:id :layer-bookmarks :name "Layer bookmarks" :requires []}]]
    (kitchen/with-installed
      (fn []
        (t/testing "an installed experiment"
          (t/is (= "Notes list" (dk/get-experiment-name :notes-list))))
        (t/testing "an experiment the build left out"
          (t/is (= "Layer bookmarks" (dk/get-experiment-name :layer-bookmarks))))
        (t/testing "an experiment the build doesn't know"
          (t/is (= "imported" (dk/get-experiment-name :imported))))))))
