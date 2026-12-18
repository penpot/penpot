;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.notifications
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.schema :as sm]
   [app.common.uuid :as uuid]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(declare hide)
(declare show)

(def default-timeout 7000)
(def ^:private editor-limit 4)

(def ^:private schema:notification
  [:map {:title "Notification"}
   [:level {:optional true} [::sm/one-of #{:success :error :info :warning}]]
   [:status {:optional true}
    [::sm/one-of #{:visible :hide}]]
   [:position {:optional true}
    [::sm/one-of #{:fixed :floating :inline}]]
   [:type {:optional true}
    [::sm/one-of #{:inline :context :toast}]]
   [:controls {:optional true}
    [::sm/one-of #{:none :close :inline-actions :bottom-actions}]]
   [:tag {:optional true}
    [:or :string :keyword]]
   [:group {:optional true} :keyword]
   [:priority {:optional true} [:enum :recovery]]
   [:timeout {:optional true}
    [:maybe :int]]
   [:accept {:optional true}
    [:map
     [:label :string]
     [:callback ::sm/fn]]]
   [:cancel {:optional true}
    [:map
     [:label :string]
     [:callback ::sm/fn]]]
   [:actions {:optional true}
    [:vector
     [:map
      [:label :string]
      [:callback ::sm/fn]]]]
   [:links {:optional true}
    [:vector
     [:map
      [:label :string]
      [:callback ::sm/fn]]]]])

(def ^:private check-notification
  (sm/check-fn schema:notification))

(defn renderer
  "Preserve the precedence between explicit toasts, inline and context notices."
  [{:keys [type position timeout actions]}]
  (cond
    (or (= :toast type) (some? timeout)) :toast
    (or (= :inline type) (= :floating position)) :inline
    (nil? actions) :context
    :else :toast))

(defn- editor-route
  [route]
  (when (= :workspace (dm/get-in route [:data :name]))
    (select-keys (:query-params route) [:file-id :team-id])))

(defn- editor-scope
  [{:keys [route workspace-load-id]}]
  (when-let [route (editor-route route)]
    [route workspace-load-id]))

(defn get-editor-notifications
  [{:keys [editor-notifications] :as state}]
  (let [scope (editor-scope state)]
    (filterv #(= scope (::scope %)) editor-notifications)))

(defn get-notifications
  [state]
  (cond-> (get-editor-notifications state)
    (:notification state) (conj (:notification state))))

(defn- priority
  [notice]
  (cond
    (= :recovery (:priority notice)) 2
    (or (seq (:links notice)) (seq (:actions notice)) (:accept notice) (:cancel notice)) 1
    :else 0))

(defn- same-notice?
  [{:keys [tag group]} previous]
  (or (and tag (= tag (:tag previous)))
      (and group (= group (:group previous)))))

(defn- append-editor-notice
  [notices notice]
  (let [current (filterv (complement (partial same-notice? notice)) notices)]
    (if (< (count current) editor-limit)
      (conj current notice)
      (let [lowest (reduce min (map priority current))
            victim (some #(when (= lowest (priority %)) (::id %)) current)]
        (if (or (zero? lowest) (< lowest (priority notice)))
          (conj (filterv #(not= victim (::id %)) current) notice)
          notices)))))

(defn- record-removals
  [state next-state removed]
  (let [before (concat [(:notification state)] (:editor-notifications state))
        after  (concat [(:notification next-state)] (:editor-notifications next-state))
        ids    (into #{} (keep ::id) after)]
    (vreset! removed (into #{} (comp (keep ::id) (remove ids)) before))
    next-state))

(defn- dismissed
  [id stream]
  (->> stream
       (rx/filter #(or (ptk/type? ::show %) (ptk/type? ::hide %)))
       (rx/filter #(contains? @% id))))

(defn- leaves-editor-scope?
  [event route]
  (or (ptk/type? :app.main.data.workspace/initialize-workspace event)
      (ptk/type? :app.main.data.workspace/finalize-workspace event)
      (and (ptk/type? :app.main.router/navigated event)
           (not= route (editor-route @event)))))

(defn show
  [data]
  (assert (check-notification data) "expected valid notification map")
  (let [id      (uuid/next)
        removed (volatile! #{})
        added   (volatile! false)]
    (ptk/reify ::show
      IDeref
      (-deref [_] @removed)

      ptk/UpdateEvent
      (update [_ state]
        (let [scope  (editor-scope state)
              notice (assoc data ::id id :status :visible)
              _      (vreset! added false)
              next   (if (and scope (= :toast (renderer notice)))
                       (let [notices (append-editor-notice (get-editor-notifications state)
                                                           (assoc notice ::scope scope))]
                         (when (some #(= id (::id %)) notices)
                           (vreset! added true))
                         (assoc state :editor-notifications notices))
                       (do (vreset! added true)
                           (assoc state :notification notice)))]
          (record-removals state next removed)))

      ptk/WatchEvent
      (watch [_ state stream]
        (when @added
          (let [stacked  (not= id (get-in state [:notification ::id]))
                route-id (dm/get-in state [:route :data :name])
                route    (editor-route (:route state))
                leaves?  (if stacked
                           #(leaves-editor-scope? % route)
                           #(and (ptk/type? :app.main.router/navigate %)
                                 (not= route-id (:id @%))))
                expiry   (if-let [timeout (:timeout data)] (rx/timer timeout) (rx/empty))]
            (->> (rx/merge expiry (rx/filter leaves? stream))
                 (rx/take 1)
                 (rx/map (fn [_] (hide :id id)))
                 (rx/take-until (dismissed id stream)))))))))

(defn hide
  [& {:keys [id tag legacy]}]
  (let [removed (volatile! #{})
        matches (cond
                  id #(= id (::id %))
                  tag #(= tag (:tag %))
                  :else (constantly true))]
    (ptk/reify ::hide
      IDeref
      (-deref [_] @removed)

      ptk/UpdateEvent
      (update [_ state]
        (record-removals
         state
         (cond-> state
           (matches (:notification state)) (dissoc :notification)
           (and (not legacy) (contains? state :editor-notifications))
           (update :editor-notifications #(filterv (complement matches) %)))
         removed)))))

(defn error
  ([content] (error content {}))
  ([content {:keys [timeout]}]
   (show (d/without-nils
          {:content content
           :level :error
           :type :toast
           :position :fixed
           :timeout timeout}))))

(defn info
  ([content] (info content {}))
  ([content {:keys [timeout] :or {timeout default-timeout}}]
   (show {:content content
          :level :info
          :type :toast
          :position :fixed
          :timeout timeout})))

(defn success
  ([content] (success content {}))
  ([content {:keys [timeout] :or {timeout default-timeout}}]
   (show {:content content
          :level :success
          :type :toast
          :position :fixed
          :timeout timeout})))

(defn warn
  ([content] (warn content {}))
  ([content {:keys [timeout] :or {timeout default-timeout}}]
   (show {:content content
          :level :warning
          :type :toast
          :position :fixed
          :timeout timeout})))

(defn dialog
  [& {:keys [content accept cancel tag links]}]
  (show (d/without-nils
         {:content content
          :type :inline
          :accept accept
          :cancel cancel
          :links links
          :tag tag})))
