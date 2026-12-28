;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.page
  (:refer-clojure :exclude [empty?])
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.geom.point :as-alias gpt]
   [app.common.json :as json]
   [app.common.schema :as sm]
   [app.common.types.color :as ctc]
   [app.common.types.grid :as ctg]
   [app.common.types.plugins :as ctpg]
   [app.common.types.shape :as cts]
   [app.common.types.token :as cto]
   [app.common.uuid :as uuid]
   [cuerdas.core :as str]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SCHEMAS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def schema:flow
  [:map {:title "Flow"}
   [:id ::sm/uuid]
   [:name :string]
   [:starting-frame ::sm/uuid]])

(def schema:flows
  [:map-of {:gen/max 2} ::sm/uuid schema:flow])

(defn- compare-flow-names
  [a b]
  (loop [left  (re-seq #"[0-9]+|[^0-9]+" a)
         right (re-seq #"[0-9]+|[^0-9]+" b)]
    (cond
      (nil? left)  (if (nil? right) 0 -1)
      (nil? right) 1
      :else
      (let [x      (first left)
            y      (first right)
            number? (fn [s] (boolean (re-matches #"[0-9]+" s)))
            result (if (and (number? x) (number? y))
                     (let [x      (str/replace x #"^0+" "")
                           y      (str/replace y #"^0+" "")
                           length (compare (count x) (count y))]
                       (if (zero? length) (compare x y) length))
                     (compare x y))]
        (if (zero? result)
          (recur (next left) (next right))
          result)))))

(defn get-ordered-flows
  "Return flows in natural name order, with ties broken by map-key UUID."
  [flows]
  (sort (fn [[id-a a] [id-b b]]
          (let [result (compare-flow-names (or (:name a) "") (or (:name b) ""))]
            (if (zero? result)
              (compare (str id-a) (str id-b))
              result)))
        flows))

(def schema:guide
  [:map {:title "Guide"}
   [:id ::sm/uuid]
   [:axis [::sm/one-of #{:x :y}]]
   [:position ::sm/safe-number]
   [:frame-id {:optional true} [:maybe ::sm/uuid]]
   [:color {:optional true} [:maybe ctc/schema:hex-color]]])

(def schema:guides
  [:map-of {:gen/max 2} ::sm/uuid schema:guide])

(def schema:objects
  [:map-of {:gen/max 5} ::sm/uuid cts/schema:shape])

(def schema:comment-thread-position
  [:map {:title "CommentThreadPosition"}
   [:frame-id ::sm/uuid]
   [:position ::gpt/point]])

(def schema:page
  [:map {:title "FilePage"}
   [:id ::sm/uuid]
   [:name :string]
   [:index {:optional true} ::sm/int]
   [:objects schema:objects]
   [:default-grids {:optional true} ctg/schema:default-grids]
   [:flows {:optional true} schema:flows]
   [:guides {:optional true} schema:guides]
   [:plugin-data {:optional true} ctpg/schema:plugin-data]
   [:background {:optional true} ctc/schema:hex-color]
   ;; Name of the color token applied to the background, if any.
   [:background-token {:optional true} [:maybe cto/schema:token-name]]
   ;; Per-page pixel grid color. Falls back to a hardcoded default when
   ;; unset so existing files render identically to before.
   [:pixel-grid-color {:optional true} ctc/schema:hex-color]
   [:pixel-grid-opacity {:optional true} ::sm/safe-number]

   [:comment-thread-positions {:optional true}
    [:map-of ::sm/uuid schema:comment-thread-position]]])

(def valid-guide?
  (sm/lazy-validator schema:guide))

(def check-page
  (sm/check-fn schema:page))

(def ^:private decode-flow
  (sm/decoder schema:flow sm/json-transformer))

(def ^:private valid-flow?
  (sm/validator schema:flow))

(defn- invalid-flows
  [reason & {:as details}]
  (ex/raise :type :assertion
            :code :data-validation
            :hint "invalid file data"
            :field :flows
            :reason reason
            ::ex/data details))

(defn check-flow-keys
  "Reject distinct JSON field names that would become the same key on decode."
  [keys]
  (when-not (= (count keys) (count (into #{} (map json/read-kebab-key) keys)))
    (invalid-flows :ambiguous-flow-keys)))

(defn- lowercase-uuid-string
  [value]
  (if (string? value) (str/lower value) value))

(defn- decode-valid-flow
  [flow]
  (when-not (map? flow)
    (invalid-flows :invalid-flow))
  (let [flow (-> flow
                 (d/update-when :id lowercase-uuid-string)
                 (d/update-when :starting-frame lowercase-uuid-string)
                 (decode-flow))]
    (when-not (valid-flow? flow)
      (invalid-flows :invalid-flow))
    flow))

(defn- add-indexed-flow
  [flows {:keys [id] :as flow}]
  (when (contains? flows id)
    (invalid-flows :duplicate-flow-id :flow-id id))
  (assoc flows id flow))

(defn decode-flow-map
  "Decode the entries of a canonical flow map before UUID keys can collapse."
  [entries]
  (reduce (fn [flows [key value]]
            (let [id   (if (uuid? key) key (uuid/parse* (lowercase-uuid-string key)))
                  flow (decode-valid-flow value)]
              (when-not (= id (:id flow))
                (invalid-flows :invalid-flow-map-key :flow-id (:id flow)))
              (add-indexed-flow flows flow)))
          (d/ordered-map)
          entries))

(defn- check-starting-frames
  [{:keys [objects] :as page} flows]
  (reduce (fn [seen {:keys [id starting-frame]}]
            (let [board (get objects starting-frame)]
              (when-not (and (= :frame (:type board))
                             (= starting-frame (:id board))
                             (not= uuid/zero starting-frame))
                (invalid-flows :invalid-starting-frame :flow-id id :page-id (:id page)))
              (when (contains? seen starting-frame)
                (invalid-flows :duplicate-starting-frame :flow-id id :page-id (:id page)))
              (conj seen starting-frame)))
          #{}
          flows))

(defn check-flow-destinations
  "Check that each flow on the page starts on a distinct board of that page."
  [page]
  (check-starting-frames page (vals (:flows page)))
  page)

(defn- on-board?
  "True when `flow` starts on a board of `objects`."
  [objects {:keys [starting-frame]}]
  (let [board (get objects starting-frame)]
    (and (not= uuid/zero starting-frame)
         (= :frame (:type board))
         (= starting-frame (:id board)))))

(defn remove-flows-without-board
  "Drop the flows of the page that don't start on one of its boards, keeping
  the order of the others."
  [{:keys [objects] :as page}]
  (d/update-when page :flows
                 #(into (d/ordered-map)
                        (filter (fn [[_ flow]] (on-board? objects flow)))
                        %)))

(defn check-object-identities
  "Check that every object key and shape ID are UUIDs that match. Return the page."
  [page & {:keys [file-id]}]
  (doseq [[entry-id {:keys [id]}] (:objects page)]
    (when-let [reason (cond
                        (not (uuid? entry-id)) :invalid-entry-id
                        (not (uuid? id)) :invalid-shape-id
                        (not= entry-id id) :shape-id-mismatch)]
      (let [page-id (:id page)
            hint    (case reason
                      :invalid-entry-id "Corrupt file: invalid page shape entry ID."
                      :invalid-shape-id "Corrupt file: invalid page shape ID."
                      :shape-id-mismatch "Corrupt file: page shape ID does not match its entry ID.")]
        (ex/raise :type :validation
                  :code :binfile-invalid-shape-identity
                  :reason reason
                  :hint hint
                  ::ex/data (cond-> {}
                              (uuid? file-id) (assoc :file-id file-id)
                              (uuid? page-id) (assoc :page-id page-id))))))
  page)

(defn- convert-flow-list
  [page flows]
  (when-not (vector? flows)
    (invalid-flows :invalid-flow-list :page-id (:id page)))
  (let [flows (mapv decode-valid-flow flows)]
    (when-not (= (count flows) (count (into #{} (map :id) flows)))
      (invalid-flows :duplicate-flow-id :page-id (:id page)))
    (check-starting-frames page flows)
    (assoc page :flows (into (d/ordered-map) (map (juxt :id identity)) flows))))

(defn normalize-page-flows
  "Normalize canonical flows or recover a list from options before legacy-55."
  ([page]
   (normalize-page-flows page false))
  ([page recover-legacy?]
   (if-not (map? page)
     page
     (let [options    (:options page)
           legacy?    (and (map? options) (contains? options :flows))
           canonical? (contains? page :flows)
           page       (cond
                        canonical?
                        (if (map? (:flows page))
                          page
                          (convert-flow-list page (:flows page)))

                        (and recover-legacy? legacy?)
                        (convert-flow-list page (:flows options))

                        :else
                        page)]
       (if (and legacy? (or canonical? recover-legacy?))
         (let [options (dissoc options :flows)]
           (if (seq options)
             (assoc page :options options)
             (dissoc page :options)))
         page)))))

(defn- decode-recoverable-flow
  [flow]
  (try
    (when (map? flow)
      (let [flow (-> flow
                     (d/update-when :id lowercase-uuid-string)
                     (d/update-when :starting-frame lowercase-uuid-string)
                     (decode-flow))]
        (when (valid-flow? flow) flow)))
    (catch #?(:clj Exception :cljs :default) _
      nil)))

(defn- get-recovery-id
  [page-id index used]
  (let [page-id (str page-id)
        prefix  (str (subs page-id 0 14) "4" (subs page-id 15 19)
                     "8" (subs page-id 20 28))]
    (loop [counter index]
      (when (>= counter 4294967296)
        (invalid-flows :recovery-id-space-exhausted))
      (let [hex    #?(:clj  (Long/toHexString (long counter))
                      :cljs (.toString counter 16))
            padded (str "00000000" hex)
            id     (uuid/parse (str prefix (subs padded (- (count padded) 8))))]
        (if (contains? used id)
          (recur (inc counter))
          id)))))

(defn- recover-flow-entries
  [{:keys [id objects]} flows]
  (let [map-input? (map? flows)
        entries    (if map-input?
                     (sort-by (fn [[key _]] [(str key) (if (uuid? key) 0 1)]) flows)
                     (map-indexed vector flows))
        entries    (into []
                         (keep (fn [[key value]]
                                 (let [flow (decode-recoverable-flow value)
                                       id   (if map-input?
                                              (if (uuid? key) key (uuid/parse* (lowercase-uuid-string key)))
                                              (:id flow))]
                                   (when (and flow id (on-board? objects flow))
                                     (assoc flow :id id)))))
                         entries)
        reserved   (into #{} (map :id) entries)]
    (:flows
     (reduce (fn [{:keys [flows used] :as state} [index flow]]
               (let [id (if (contains? flows (:id flow))
                          (get-recovery-id id index used)
                          (:id flow))]
                 (-> state
                     (assoc-in [:flows id] (assoc flow :id id))
                     (update :used conj id))))
             {:flows (d/ordered-map) :used reserved}
             (map-indexed vector entries)))))

(defn recover-page-flows
  "Repair stored page flows without changing the policy for imported data."
  ([page]
   (recover-page-flows page false))
  ([page recover-legacy?]
   (if-not (map? page)
     page
     (let [options    (:options page)
           legacy?    (and (map? options) (contains? options :flows))
           canonical? (contains? page :flows)
           selected?  (or canonical? (and recover-legacy? legacy?))
           flows      (if canonical? (:flows page) (:flows options))
           updated    (cond-> page
                        (and selected? (or (map? flows) (vector? flows)))
                        (assoc :flows (recover-flow-entries page flows))
                        (and selected? (not (or (map? flows) (vector? flows))))
                        (dissoc :flows))
           updated    (if (and legacy? (or canonical? recover-legacy?))
                        (let [options (dissoc options :flows)]
                          (if (seq options)
                            (assoc updated :options options)
                            (dissoc updated :options)))
                        updated)]
       (if (= page updated) page updated)))))

(defn normalize-page-name
  [name]
  (some-> name str/trim))

(defn valid-page-name?
  [name]
  (let [name (normalize-page-name name)]
    (and (string? name) (not (str/blank? name)))))

(defn valid-flow-starting-frame?
  [page frame-id flow-id]
  (let [frame (get-in page [:objects frame-id])]
    (and (= :frame (:type frame))
         (not-any? (fn [[id flow]]
                     (and (not= id flow-id)
                          (= frame-id (:starting-frame flow))))
                   (:flows page)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; INIT & HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; --- Initialization

(def root uuid/zero)

(defn make-root-shape
  "Return a root frame for `objects`, listing every shape whose parent is
  the root that the current root does not list, then the ones it lists."
  [objects]
  (let [listed     (into []
                         (comp (distinct)
                               (filter #(and (not= root %)
                                             (= root (:parent-id (get objects %))))))
                         (:shapes (get objects root)))
        listed-set (set listed)
        unlisted   (into []
                         (comp (filter #(= root (:parent-id %)))
                               (map :id)
                               (remove #(or (= root %) (contains? listed-set %))))
                         (vals objects))]
    (cts/setup-shape {:id root
                      :type :frame
                      :parent-id root
                      :frame-id root
                      :name "Root Frame"
                      :shapes (into unlisted listed)})))

(def empty-page-data
  {:objects {root (make-root-shape {})}})

(defn make-empty-page
  [{:keys [id name background]}]
  (-> empty-page-data
      (assoc :id (or id (uuid/next)))
      (assoc :name (d/nilv name "Page 1"))
      (cond-> background
        (assoc :background background))))

(defn get-frame-flow
  [flows frame-id]
  (d/seek #(= (:starting-frame %) frame-id) (vals flows)))

(defn is-empty?
  "Check if page is empty or contains shapes"
  [page]
  (= 1 (count (:objects page))))
