;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.persistence.handoff
  "Wire contract for the compatibility editor's one-way update-file-v2 drain.")

(defn v2-required?
  [{:keys [status type code]}]
  (and (= 400 status) (= :validation type) (= :update-file-v2-required code)))

(defn get-params
  [session-id cursor {:keys [file-id file-vern features commits]}]
  (cond-> {:id file-id
           :session-id session-id
           :revn (transduce (map :file-revn) max cursor commits)
           :vern file-vern
           :commits (mapv (fn [{:keys [id file-revn undo-group redo-changes]}]
                            {:commit-id id :base-revn file-revn :undo-group undo-group
                             :tags [] :changes (vec redo-changes)})
                          commits)}
    (some? features) (assoc :features features)))

(defn- rejected-suffix?
  [commits {:keys [commit-ids error] :as rejected}]
  (and (map? rejected)
       (vector? commit-ids)
       (<= 1 (count commit-ids) (count commits))
       (= commit-ids (mapv :commit-id (subvec commits (- (count commits) (count commit-ids)))))
       (map? error)
       (keyword? (:type error))))

(defn- valid-recovery?
  [sent revn written {:keys [mode since until required] :as recovery}]
  (or (if (= sent revn)
        (= {:mode :none} recovery)
        (= {:mode :reload} recovery))
      (and (map? recovery)
           (= #{:mode :since :until :required} (set (keys recovery)))
           (contains? #{:wait :reload} mode)
           (= sent since) (= revn until) (< sent revn)
           (vector? required)
           (= (- revn sent) (count required))
           (<= (count required) 128)
           (= (map :revn required) (range (inc sent) (inc revn)))
           (every? #(and (map? %) (= #{:id :revn} (set (keys %))) (uuid? (:id %))) required)
           (apply distinct? (map :id (into required written))))))

(defn valid-receipt?
  "Checks the receipt against the POST. A written row has a server-generated
  ID, not a client commit ID. Rejection must name the exact submitted suffix,
  and an inline repair must identify the same row as the edit."
  [{sent :revn sent-vern :vern :keys [commits]} answer]
  (when (map? answer)
    (let [{:keys [revn vern written recovery rejected repair media-relinked]} answer
          row (when (vector? written) (peek written))]
      (and (int? revn) (<= 0 sent revn)
           (int? vern) (= sent-vern vern)
           (every? #{:revn :vern :written :recovery :rejected :repair :media-relinked} (keys answer))
           (or (not (contains? answer :rejected)) (rejected-suffix? commits rejected))
           (vector? written)
           (if (= (count commits) (count (:commit-ids rejected)))
             (empty? written)
             (and (= 1 (count written))
                  (map? row) (= #{:id :revn :kind} (set (keys row)))
                  (= :edit (:kind row))
                  (uuid? (:id row))
                  (= (inc revn) (:revn row))))
           (or (not (contains? answer :media-relinked))
               (and row (boolean? media-relinked)))
           (or (not (contains? answer :repair))
               (and row (map? repair)
                    (= #{:id :revn :position :changes} (set (keys repair)))
                    (= (:id row) (:id repair))
                    (= (:revn row) (:revn repair))
                    (= :before-edit (:position repair))
                    (vector? (:changes repair))))
           (valid-recovery? sent revn written recovery)))))
