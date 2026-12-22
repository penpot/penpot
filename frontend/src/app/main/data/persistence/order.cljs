;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.persistence.order
  "Track which server revisions a loaded file can account for. Used to order
  WebSocket deltas, check catch-up ranges, and settle save acknowledgements.

  :covered is the revision installed by a full read. :through is the last
  continuous revision proved from that base; :latest is the highest revision
  recorded, even when there is a gap. A revision number locates a delta, but
  only a row ID identifies it. Callers apply changes and check the file,
  version, and workspace opening."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.revision-replay :as replay]
   [app.common.transit :as transit]
   [app.main.data.persistence.replay :as pending]))

(def ^:private history-limit
  "Bound the row IDs remembered for ordering and repair notices, and the
  number of rows accepted in a proof."
  128)

(defn loaded
  "Start tracking from a fully loaded revision in `vern`. The read covers the
  past; there are no individually observed row IDs or repair notices yet."
  [vern revn]
  {:vern vern :covered revn :through revn :latest revn :seen {}
   :opened-revn revn :announced-repairs #{}})

(defn recovered
  "Replace the ordering proof with a fresh full read in the same `vern`. Keep
  the opening revision and repair notice history so a late notice can still
  be classified."
  [order revn]
  (merge (loaded (:vern order) revn)
         (select-keys order [:opened-revn :announced-repairs :repair-notice-floor])))

(defn recovered-repair?
  "True if a full read already covers this repair but the revision is newer
  than the initial opening. A late notice can still tell the user about it
  without replaying its delta."
  [{:keys [covered opened-revn]} [revn _]]
  (and (< opened-revn revn)
       (<= revn covered)))

(defn announced-repair?
  "Check whether this opening already announced or retired a repair. A legacy
  notice without an ID matches by revision."
  [{:keys [announced-repairs repair-notice-floor]} [revn id]]
  (or (and repair-notice-floor (<= revn repair-notice-floor))
      (if id
        (or (contains? announced-repairs [revn id])
            (contains? announced-repairs [revn nil]))
        (some #(= revn (first %)) announced-repairs))))

(defn announce-repairs
  "Remember announced repair identities. When the history grows beyond its
  limit, retire the oldest revisions so delayed notices do not reappear."
  [{:keys [announced-repairs] :as order} repairs]
  (let [announced (into announced-repairs repairs)
        excess    (- (count announced) history-limit)]
    (if (pos? excess)
      ;; Retire the evicted revisions so delayed duplicates cannot show again.
      (let [floor (first (nth (sort-by first announced) (dec excess)))]
        (assoc order :repair-notice-floor floor
               :announced-repairs (into #{} (filter #(> (first %) floor)) announced)))
      (assoc order :announced-repairs announced))))

(defn- message-base
  "Return the revision immediately before the delta. An older aggregate repair
  message names its base explicitly; a single-row message starts at the
  previous revision."
  [{:keys [revn repair-base-revn]}]
  (or repair-base-revn (dec revn)))

(defn- revision-rows
  "Pair a message's row IDs with their consecutive revisions, starting one
  past its base."
  [{:keys [revision-ids] :as message}]
  (map-indexed (fn [i id] [(+ (message-base message) 1 i) id]) revision-ids))

(defn- known?
  "Recognize a delta already covered by a full read or by exact matches for
  all its row IDs. Revision numbers alone do not identify previously applied
  deltas."
  [{:keys [covered seen]} {:keys [revn] :as message}]
  (or (<= revn covered)
      (and (seq (:revision-ids message))
           (every? (fn [[revn id]] (= id (get seen revn))) (revision-rows message)))))

(defn proven-base?
  "True when `revn` is the current end of a continuous revision proof, with no
  recorded gap or filtered delta."
  [{:keys [through gap filtered]} revn]
  (and (not (or gap filtered)) (= through revn)))

(defn- unique-position?
  [seen revn id]
  (not-any? (fn [[n other]] (and (= other id) (not= n revn))) seen))

(defn- valid-origin?
  [{:keys [origin session-id profile-id] :as row} socket?]
  (if (contains? row :origin)
    (and (= origin :system) (not (contains? row :session-id)) (not (contains? row :profile-id)))
    (and (uuid? session-id) (or (not socket?) (uuid? profile-id)))))

(defn exact-socket-row?
  "These messages describe one identifiable row, unlike v1 notifications
  and older aggregate repairs. Verification is not a kind of edit."
  [message]
  (or (contains? message :origin)
      (true? (:catch-up-verified message))
      (pending/needs-pending-proof? (:changes message))))

(defn valid-socket-identity?
  [{:keys [vern revision-ids] :as message}]
  (and (valid-origin? message true)
       (or (not (exact-socket-row? message))
           (and (int? vern) (vector? revision-ids) (= 1 (count revision-ids))
                (uuid? (first revision-ids))
                (not (contains? message :repair-base-revn))))))

(defn- readable-row?
  [{:keys [changes] :as row} socket?]
  (let [resolved? (or (contains? row :origin) (some cpc/resolved-change? changes))
        sensitive? (pending/needs-pending-proof? changes)]
    (and (every? #(or (not (contains? row %)) (boolean? (get row %)))
                 [:repaired :library-change :catch-up-verified])
         (if socket?
           (or (not (exact-socket-row? row)) (valid-socket-identity? row))
           (and (valid-origin? row false) (not (contains? row :repair-base-revn))))
         (cond
           resolved?
           (replay/valid-resolved-projection? changes)

           sensitive?
           (and socket? (not (:catch-up-verified row))
                (vector? changes) (seq changes) (every? cpc/valid-change? changes))

           socket?
           (or (not (:catch-up-verified row))
               (and (vector? changes) (seq changes) (every? cpc/valid-change? changes)))

           :else
           (and (not-any? #(contains? row %) [:repaired :library-change])
                (every? cpc/valid-change? changes))))))

(defn decision
  "Return :ignore for a known delta, :apply if it can follow the current state,
  or :reconcile if the caller needs a fresh base.

  The full file stream must be contiguous; a repair also requires a proved
  predecessor. A filtered library stream can skip revisions, but must not
  overwrite newer changes."
  [{:keys [latest] :as order}
   {:keys [revn repaired repair-base-revn revision-ids] :as message} library?]
  (cond
    (or (not (readable-row? message true))
        (not-every? (fn [[n id]] (unique-position? (:seen order) n id)) (revision-rows message)))
    :reconcile

    (known? order message)
    :ignore

    (and (pending/needs-pending-proof? (:changes message))
         (or (not= revn (inc latest))
             (and (not library?) (not (proven-base? order latest)))))
    :reconcile

    (some? repair-base-revn)
    (if (if library?
          (<= latest repair-base-revn)
          (and (= latest repair-base-revn)
               (proven-base? order repair-base-revn)
               (= 2 (- revn repair-base-revn)
                  (count (distinct revision-ids)))))
      :apply
      :reconcile)

    repaired
    ;; A legacy file message can lack a row ID. It can still apply on an
    ;; intact predecessor, but will not extend the proof of any later base.
    (if (if library?
          (< latest revn)
          (and (= (inc latest) revn)
               (proven-base? order latest)
               (<= (count revision-ids) 1)))
      :apply
      :reconcile)

    (or (<= revn latest)
        (and (not library?) (> revn (inc latest))))
    :reconcile

    :else
    :apply))

(defn applied
  "Record a delta after applying it, or record the row of a confirmed local
  edit. Advance :latest even for an unproved delta, but advance :through only
  when the predecessor and row count match. Keep incremental eligibility only
  for a verified delta."
  [{:keys [latest] :as order} {:keys [revn] :as message}]
  (let [base     (message-base message)
        ;; Even a legacy team projection can carry the complete row's ID.
        filtered (= :library-change (:type message))]
    (cond-> (assoc (update order :latest max revn)
                   :incremental-base (and (not filtered) (:incremental-base order) (:catch-up-verified message)))
      filtered (assoc :filtered true)

      (and (not filtered) (= base latest)
           (proven-base? order base)
           (= (- revn base) (count (:revision-ids message))))
      (assoc :through revn)

      (or (not= base latest)
          (not= (- revn base) (count (:revision-ids message))))
      (assoc :gap true)

      (seq (:revision-ids message))
      (update :seen (fn [seen]
                      (into {} (filter #(> (key %) (- revn history-limit)))
                            (into seen (revision-rows message))))))))

(defn get-catch-up-rows
  "Check a catch-up reply for the requested range and current `vern`. Verify
  exact row IDs for revisions applied while the request was in flight. Return
  the missing suffix (possibly empty), or nil if the reply cannot extend the
  current proof."
  [{:keys [vern through seen] :as order} since until response]
  (when (map? response)
    (let [{end :through :keys [head rows]} response]
      (when (and (= vern (:vern response))
                 (not (contains? response :status))
                 (proven-base? order (:latest order))
                 (int? head) (int? end)
                 (<= since through)
                 (<= since end head)
                 ;; Only an unbounded reconnect may finish behind WebSocket.
                 (or (nil? until) (<= through end))
                 (= end (or until head))
                 (vector? rows)
                 (<= (count rows) history-limit)
                 (= (- end since) (count rows))
                 (= (count rows) (count (into #{} (map :id) rows)))
                 (every? (fn [[n row]]
                           (let [revn (:revn row)
                                 id   (:id row)]
                             (and (= revn n) (uuid? id) (vector? (:changes row))
                                  (unique-position? seen revn id)
                                  (readable-row? row false)
                                  (or (> revn through) (= id (get seen revn))))))
                         (map vector (range (inc since) (inc end)) rows)))
        (into [] (filter #(> (:revn %) through)) rows)))))

(defn- rejected-suffix?
  "Check that a rejection names a nonempty suffix of the submitted commit
  vector. Its first ID identifies the failed commit."
  [commits {:keys [commit-ids error]}]
  (and (vector? commit-ids)
       (<= 1 (count commit-ids) (count commits))
       (= commit-ids (mapv :commit-id (subvec commits (- (count commits) (count commit-ids)))))
       (keyword? (:type error))))

(defn- written-rows?
  "Check that the written rows match the accepted prefix. Validate their count,
   identities, and consecutive revisions. Inline effects are separate proof."
  [commits {:keys [revn written rejected media-relinked accepted-no-effect] :as answer}]
  (when (and (vector? written) (<= (count written) 2))
    (let [accepted? (> (count commits) (count (:commit-ids rejected)))
          saved?    (and accepted? (not accepted-no-effect))]
      (and (or (not (contains? answer :accepted-no-effect))
               (and (true? accepted-no-effect) accepted? (empty? written)
                    (not (or (contains? answer :repair) (contains? answer :media-relinked)))))
           (= saved? (boolean (seq written)))
           (every? uuid? (map :id written))
           (= (count written) (count (into #{} (map :id) written)))
           (= (map :revn written) (range (inc revn) (+ revn 1 (count written))))
           (or (not (contains? answer :media-relinked)) (boolean? media-relinked))
           (or saved? (not media-relinked))
           (contains? #{[] [:edit] [:edit :repair] [:repair :edit]} (mapv :kind written))))))

(defn get-saved-revn
  "Read the last revision written by a validated save response."
  [{:keys [written]}]
  (:revn (peek written)))

(defn valid-save-response?
  "Check a save acknowledgement against the submitted POST, including its
   version, rejection suffix, and written rows. Missing or invalid recovery
   or inline effect evidence does not undo a confirmed write."
  [{sent :revn sent-vern :vern :keys [commits]} answer]
  (when (map? answer)
    (let [{:keys [revn vern rejected]} answer]
      (and (int? revn) (<= 0 sent revn)
           (int? vern) (= sent-vern vern)
           (or (not (contains? answer :rejected))
               (and (map? rejected) (rejected-suffix? commits rejected)))
           (written-rows? commits answer)))))

(defn- inline-repair-row?
  [{:keys [written repair]}]
  (and (vector? written) (map? repair)
       (= (select-keys repair [:id :revn]) (select-keys (peek written) [:id :revn]))
       (case (mapv :kind written)
         [:edit] (contains? #{:before-edit :after-edit :replace-edit} (:position repair))
         ;; Older replies could write a separate repair after the edit.
         [:edit :repair] (not (contains? repair :position))
         false)))

(defn get-repair-notice
  "Return the identity of an actual repair, even if its changes need a read."
  [{:keys [written repair] :as answer}]
  (or (when (and (inline-repair-row? answer)
                 (or (not= :replace-edit (:position repair)) (true? (:repaired repair))))
        [(:revn repair) (:id repair)])
      (some (fn [{:keys [id revn kind]}]
              (when (= :repair kind) [revn id]))
            written)))

(defn get-inline-repair
  "Validate optional effect evidence separately from the acknowledgement.
   Only a complete resolved edit may replace the optimistic prefix."
  [{:keys [repair vern] :as answer}]
  (when (inline-repair-row? answer)
    (try
      (let [{:keys [changes position repaired]} repair]
        (if (= :replace-edit position)
          (when (and (= repair (cond-> (select-keys repair [:id :revn :position :changes])
                                 (true? repaired) (assoc :repaired true)))
                     (replay/valid-resolved-projection? changes)
                     (<= (.-byteLength (.encode (js/TextEncoder.) (transit/encode-str changes)))
                         (* 16 1024 1024)))
            (assoc repair :vern vern))
          (when (and (vector? changes) (every? cpc/valid-change? changes))
            repair)))
      (catch :default _ nil))))

(defn replacement-current?
  "Check the resolved row's identity against the current version and proof."
  [{:keys [seen vern]} {:keys [revn id] :as row}]
  (and (= vern (:vern row))
       (= id (get seen revn id))
       (unique-position? seen revn id)))

(defn- get-required-revisions
  "Read the exact predecessor IDs between the sent cursor and the pre-save
  revision. Return an empty map if none are needed, or nil if the interval is
  unproved. A recovery mode alone does not prove the base."
  [sent {:keys [revn written recovery]}]
  (when (map? recovery)
    (let [{:keys [mode since until required]} recovery]
      (cond
        (and (= sent revn) (= {:mode :none} recovery))
        {}

        (and (contains? #{:wait :catch-up :reload} mode)
             (= sent since) (= revn until) (< sent revn)
             (vector? required)
             (= (- revn sent) (count required))
             (<= (count required) history-limit)
             (= (map :revn required) (range (inc sent) (inc revn)))
             (every? uuid? (map :id required))
             (= (+ (count required) (count written))
                (count (into #{} (map :id) (concat required written)))))
        (into {} (map (juxt :revn :id)) required)))))

(defn unwritten-base
  "Describe the predecessor proof for a save that wrote no edit. An accepted
  no-effect prefix can settle on a later contiguous base without undoing
  any installed revisions."
  [sent {:keys [revn accepted-no-effect] :as answer}]
  (when-let [required (get-required-revisions sent answer)]
    (cond-> {:target revn :required required}
      accepted-no-effect (assoc :allow-advanced true))))

(defn save-revisions
  "Describe the predecessor proof and row IDs needed to settle a confirmed
  edit, or return nil if the interval is unproved. An inline repair shares the
  edit row; an older repair row written before the edit counts as a
  predecessor."
  [sent {:keys [written] :as answer}]
  (when-let [required (and (seq written) (get-required-revisions sent answer))]
    (let [[first-row second-row] written
          repair-first (= :repair (:kind first-row))
          edit         (if repair-first second-row first-row)]
      (cond-> {:target (dec (:revn edit))
               :required (cond-> required repair-first (assoc (:revn first-row) (:id first-row)))
               :own (select-keys edit [:revn :id])
               :revision-ids (if repair-first [(:id edit)] (mapv :id written))}
        (= :repair (:kind second-row)) (assoc :repair-base-revn (:revn answer))))))

(defn save-decision
  "Return :apply once the required predecessor IDs match the proof, :wait
  while it can still reach the target, or :reconcile if a gap, filtered delta,
  or contradiction makes it unsafe to settle."
  [{:keys [latest through seen gap filtered] :as order} {:keys [target required allow-advanced]}]
  (cond
    (or gap filtered (and (> latest target) (not allow-advanced))
        (some (fn [[n id]] (and (<= n through) (not= id (get seen n)))) required))
    :reconcile

    (or (= target through)
        (and allow-advanced (> through target) (proven-base? order latest)))
    :apply

    :else
    :wait))
