;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.save.evidence
  "Bounded evidence for one joint validation pass, local to an RPC system."
  (:require
   [app.common.features :as cfeat]
   [app.common.files.migrations :as fmg]
   [app.common.files.validate :as val]
   [app.config :as cf]
   [app.features.fdata :as fdata]
   [app.features.save.delta :as delta]
   [app.features.save.identity :as sid]
   [app.setup :as-alias setup]
   [app.util.cache :as cache]
   [app.util.pointer-map :as pmap]
   [clojure.set :as set]))

(defn create-store
  []
  (cache/create :max-size 512 :expire "5m"))

(defn- token?
  [value]
  (or (uuid? value) (and (string? value) (<= 1 (count value) 64))))

(defn- fits?
  "Conservative entry estimate, not a heap limit. Reserve 4 KiB for
  headers, scalars and fixed facts, 256 bytes per fragment/token pair,
  128 per supported feature and 64 per UUID in the sets and visit order.
  Tree coverage shares the referential page set. Check before copying."
  [dependencies features {:keys [pages components schema]}]
  (<= (+ 4096
         (* 256 (count dependencies))
         (* 128 (count features))
         (* 64 (+ (count schema) (* 2 (+ (count pages) (count components))))))
      (* 64 1024)))

(defn- covered-pointers?
  [id data dependencies input?]
  ;; Check membership before collecting the actual IDs. An incomplete
  ;; stamp must not cause an unbounded set of missing IDs to be built.
  (let [pointers (concat (vals data) (vals (:pages-index data)))]
    (and (every? (fn [value]
                   (or (not (pmap/pointer-map? value))
                       (and (= id (:file-id (meta value)))
                            (contains? dependencies (pmap/get-id value))
                            (or (not input?) (not (pmap/modified? value))))))
                 pointers)
         (= (fdata/get-used-pointer-ids data) (set (keys dependencies))))))

(defn- available-scope?
  [data {:keys [pages schema components]}]
  (let [index (:pages-index data)
        rows  (:components data)]
    (and (map? index) (not (pmap/pointer-map? index))
         (or (empty? components) (not (pmap/pointer-map? rows)) (pmap/loaded? rows))
         ;; Two pointer passes plus the referential visit order.
         (<= (+ (* 2 (count data)) (* 3 (count index))
                (if (seq components) (count rows) 0))
             (:entries delta/limits))
         (set/subset? pages schema)
         (every? uuid? components)
         (every? #(and (uuid? %) (pmap/pointer-map? (get index %))) schema))))

(defn- eligible-file?
  [{:keys [id revn vern features data] :as file}]
  (and (uuid? id) (int? revn) (int? vern)
       (map? data) (not (pmap/pointer-map? data)) (= id (:id data))
       (not (fmg/migrated? file)) (not (fmg/need-migration? file))
       (contains? features "components/v2") (every? cfeat/supported-features features)))

(defn- get-key
  [cfg {:keys [id revn vern version features data] :as file}
   {:keys [pages components schema] :as scope} {:keys [identity context dependencies]} input?]
  (let [instance (get-in cfg [::setup/props :instance-id])
        tenant   (cf/get :tenant)]
    (when (and (uuid? instance) (string? tenant) (<= 1 (count tenant) 128)
               (token? identity) (token? context)
               (map? dependencies) (not (pmap/pointer-map? dependencies))
               (set? features) (set? schema) (seq schema) (set? pages) (set? components)
               (fits? dependencies features scope)
               (eligible-file? file)
               (available-scope? data scope)
               (every? (fn [[k v]] (and (uuid? k) (token? v))) dependencies)
               (covered-pointers? id data dependencies input?))
      ;; Do not retain metadata or backing collections from the request.
      {:instance-id instance :tenant tenant :identity identity :context context
       :dependencies (into {} dependencies)
       :id id :revn revn :vern vern :version version :features (into #{} features)
       :rules (:version val/affected-rules)
       :scope {:pages (into #{} pages) :components (into #{} components) :schema (into #{} schema)}
       :order (val/get-affected-order data scope)})))

(defn get-base-key
  "Capture the locked input before processing changes or loading fragments."
  [{:keys [::store] :as cfg} input scope]
  (when-let [provider (and store (sid/get-provider cfg))]
    (when-let [stamp (sid/identify-base provider cfg input)]
      (get-key cfg input scope stamp true))))

(defn get-evidence
  "Only a compatible server base can retrieve a proof. Never load on miss."
  ([cfg input scope]
   (when-let [key (get-base-key cfg input scope)]
     (get-evidence cfg key)))
  ([{:keys [::store]} key]
   (when-let [facts (cache/get store key)]
     (merge key facts))))

(defn- consistent-write?
  [base key written]
  (let [previous   (:dependencies base)
        current    (:dependencies key)
        old-tokens (set (vals previous))
        new-tokens (into #{} (map current) (keys written))
        context    [:instance-id :tenant :id :vern :version :features :rules :context :scope]]
    (and (= (select-keys base context) (select-keys key context))
         (= (inc (:revn base)) (:revn key))
         (not= (:identity base) (:identity key))
         (= (count written) (count new-tokens))
         (not (contains? new-tokens nil))
         (not-any? old-tokens new-tokens)
         (every? (fn [[id token]]
                   (if (contains? written id)
                     (not (contains? previous id))
                     (= token (get previous id))))
                 current))))

(defn- publication
  [store key variants]
  (let [facts {:tree (get-in key [:scope :pages]) :variants variants
               :absent-libraries #{} :library-reads []}]
    ;; A duplicate keeps both the original proof and its expiry.
    #(cache/get store key (constantly facts))))

(defn prepare-publication
  "Return a callback for the owning transaction's after-commit queue.
  The caller must prove the validated representation survived encoding.
  Only local facts are supported; never discard an external dependency."
  [{:keys [::store] :as cfg} saved result base written
   {:keys [tree variants absent-libraries library-reads]}]
  (when-let [provider (and base store (true? (:written result)) (sid/get-provider cfg))]
    (when (and (boolean? variants) (set? tree)
               (set? absent-libraries) (empty? absent-libraries)
               (vector? library-reads) (empty? library-reads))
      (when-let [stamp (sid/identify-write provider cfg saved result)]
        (when-let [key (get-key cfg saved (:scope base) stamp false)]
          (when (and (= tree (get-in key [:scope :pages]))
                     (consistent-write? base key written))
            (publication store key variants)))))))
