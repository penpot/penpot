;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.model
  "Tracks workspace runs and independent benchmark cards."
  (:require
   [benches.render-wasm.dashboard.measurements :as measurements]
   [benches.render-wasm.report.evidence :as evidence]
   [benches.render-wasm.result :as result]))

(def ^:private empty-card
  {:request-id 0
   :view {:timings :all
          :memory-view :trace
          :show-warmups true
          :color-calls true
          :log-scale false}})

(def initial-model
  {:workspace {:status :loading}
   :cards [empty-card]})

(defn loaded?
  "Reports whether the card has accepted a run."
  [card]
  (some? (:snapshot card)))

(defn current-read?
  "Reports whether the card awaits the identified request."
  [card request-id]
  (and (some? (:read card))
       (= request-id (:request-id card))))

(defn get-case-options
  "Returns the picker choices for the saved case identifiers."
  [{:keys [snapshot]}]
  (let [ids     (mapv :id (get-in snapshot [:run :plan :cases]))
        labels  (mapv result/case-name ids)
        unique? (= (count labels) (count (set labels)))
        values  (if unique? labels (map str (range (count ids))))]
    (mapv (fn [id label value] {:id id :label label :value value})
          ids labels values)))

(defn get-case-value
  "Returns the picker value for the selected case."
  [{:keys [case-id] :as card}]
  (some #(when (= case-id (:id %)) (:value %)) (get-case-options card)))

(defn- with-chart-rows
  [{:keys [case-evidence view] :as card}]
  (let [rows (try
               (when case-evidence
                 (measurements/get-case-rows case-evidence view))
               (catch :default _ nil))]
    (assoc card :chart-rows rows :chart-error (nil? rows))))

(defn- select-case
  [{:keys [snapshot] :as card} case-id]
  (let [case-data (when (some? case-id)
                    (try
                      (evidence/get-case (:run snapshot) case-id)
                      (catch :default _ nil)))]
    (-> card
        (assoc :case-id case-id :case-evidence case-data :download-error false)
        (with-chart-rows))))

(defn- accept-run
  [{:keys [case-id read] :as card} {:keys [run] :as snapshot}]
  (let [ids     (map :id (get-in run [:plan :cases]))
        case-id (if (contains? (set ids) case-id) case-id (first ids))]
    (-> card
        (assoc :snapshot (assoc snapshot :home (:home read)) :read nil)
        (select-case case-id))))

(defn- change-view
  [card setting value]
  (let [card (assoc-in card [:view setting] value)]
    (if (= :show-warmups setting)
      (with-chart-rows card)
      (assoc card :chart-error (nil? (:chart-rows card))))))

(defn- advance-request
  [card read]
  (-> card
      (update :request-id inc)
      (assoc :read read)))

(defn- clear-run
  [card]
  (-> card
      (dissoc :snapshot :case-id :case-evidence :chart-rows :chart-error :download-error :read)
      (assoc :read-error :invalid-data)))

(defn- update-card
  [card {:keys [type home request-id snapshot setting value]}]
  (case type
    :run/picker-opened (advance-request card nil)
    :run/read-started (advance-request (dissoc card :read-error) {:home home})
    :run/read-succeeded (if (current-read? card request-id) (accept-run card snapshot) card)
    :run/invalid-data (if (current-read? card request-id) (clear-run card) card)
    :run/read-failed (if (current-read? card request-id) (assoc card :read nil :read-error :read-failed) card)
    :case/selected (if-let [option (some #(when (= value (:value %)) %) (get-case-options card))]
                     (select-case card (:id option))
                     card)
    :view/changed (change-view card setting value)
    :chart/failed (assoc card :chart-error true)
    :download/started (assoc card :download-error false)
    :download/failed (assoc card :download-error true)))

(defn update-model
  "Returns the dashboard state after an event."
  [model {:keys [type card-index workspace] :as event}]
  (case type
    :workspace/loaded (assoc model :workspace (assoc workspace :status :loaded))
    :workspace/failed (assoc model :workspace {:status :failed})
    (let [before (get-in model [:cards card-index])
          after  (update-card before event)]
      (if (identical? before after)
        model
        (cond-> (assoc-in model [:cards card-index] after)
          (and (= (inc card-index) (count (:cards model)))
               (not (loaded? before))
               (loaded? after))
          (update :cards conj empty-card))))))
