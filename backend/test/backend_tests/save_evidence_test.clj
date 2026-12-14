;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-evidence-test
  (:require
   [app.common.files.migrations :as fmg]
   [app.common.files.validate :as val]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.features.save.evidence :as evidence]
   [app.features.save.identity :as sid]
   [app.rpc :as rpc]
   [app.setup :as-alias setup]
   [app.util.cache :as cache]
   [app.util.pointer-map :as pmap]
   [clojure.test :as t]
   [integrant.core :as ig]))

(defn- with-validation
  [run]
  (binding [cf/flags (conj cf/flags :incremental-file-validation)]
    (run)))

(t/use-fixtures :each with-validation)

(defn- provider
  [stamp]
  (reify sid/Provider
    (identify-base [_ _ _] stamp)
    (identify-write [_ _ _ _] stamp)))

(defn- methods-config
  [cfg]
  ;; Inspect the internal config at the point where methods capture it.
  (with-redefs-fn {#'rpc/resolve-methods identity}
    #(ig/init-key ::rpc/methods cfg)))

(defn- sample
  ([] (sample 3))
  ([n]
   (let [id        (uuid/next)
         owner     {:file-id id}
         a         (uuid/next)
         b         (uuid/next)
         fragments (repeatedly n uuid/next)
         pages     (into (array-map a (pmap/create (first fragments) owner)
                                    b (pmap/create (second fragments) owner))
                         (map (fn [fragment] [(uuid/next) (pmap/create fragment owner)]))
                         (drop 3 fragments))
         stamp     {:identity (uuid/next) :context (uuid/next)
                    :dependencies (into {} (map #(vector % (uuid/next))) fragments)}]
     {:file  {:id id :revn 4 :vern 0 :version fmg/version :migrations fmg/available-migrations
              :features #{"components/v2" "fdata/objects-map" "fdata/pointer-map"}
              :data {:id id :pages-index pages :components (pmap/create (nth fragments 2) owner)}}
      :scope {:pages #{a b} :schema #{a b} :components #{}}
      :facts {:tree #{a b} :variants false :absent-libraries #{} :library-reads []}
      :stamp stamp
      :cfg   (methods-config {::setup/props {:instance-id (uuid/next)}
                              ::sid/provider (provider stamp)})})))

(defn- with-stamp
  [state stamp]
  (-> state
      (assoc :stamp stamp)
      (assoc-in [:cfg ::sid/provider] (provider stamp))))

(defn- prepare
  ([state] (prepare state {:written true}))
  ([{:keys [cfg file stamp scope facts]} result]
   ;; Model a write that retains all the input fragments.
   (let [input (assoc cfg ::sid/provider (provider (assoc stamp :identity (uuid/next))))
         base  (evidence/get-base-key input (update file :revn dec) scope)]
     (evidence/prepare-publication cfg file result base {} facts))))

(defn- lookup
  [{:keys [cfg file scope]}]
  (evidence/get-evidence cfg file scope))

(defn- published
  [state]
  ((prepare state))
  state)

(t/deftest an-absent-provider-never-trusts-identities-in-the-input
  (let [state (published (sample))
        stamp (:stamp state)
        state (-> state
                  (update :cfg dissoc ::sid/provider)
                  (update :file assoc :identity stamp ::sid/provider (provider stamp)))]
    (t/is (nil? (lookup state)))
    (t/is (nil? (prepare state)))))

(t/deftest unknown-identity-is-not-a-cache-key
  (let [state (with-stamp (published (sample)) nil)]
    (t/is (nil? (lookup state)))
    (t/is (nil? (prepare state)))))

(t/deftest an-opaque-token-must-be-bounded-and-immutable
  (let [{:keys [stamp] :as state} (sample)]
    (t/is (nil? (prepare (with-stamp state (assoc stamp :identity (byte-array 32))))))
    (t/is (nil? (prepare (with-stamp state (assoc stamp :context (apply str (repeat 65 "a")))))))))

(t/deftest a-provider-failure-is-not-a-miss
  (let [broken (reify sid/Provider
                 (identify-base [_ _ _] (throw (java.sql.SQLException. "read failed")))
                 (identify-write [_ _ _ _] (throw (java.sql.SQLException. "write failed"))))
        state  (assoc-in (sample) [:cfg ::sid/provider] broken)]
    (t/is (thrown? java.sql.SQLException (lookup state)))
    (t/is (thrown? java.sql.SQLException (prepare state)))))

(t/deftest disabled-validation-skips-the-provider-and-the-store
  (let [fail  #(throw (AssertionError. "Unexpected identity lookup"))
        state (assoc-in (sample) [:cfg ::sid/provider]
                        (reify sid/Provider
                          (identify-base [_ _ _] (fail))
                          (identify-write [_ _ _ _] (fail))))]
    (binding [cf/flags (disj cf/flags :incremental-file-validation)]
      (t/is (nil? (lookup state)))
      (t/is (nil? (prepare state)))
      (t/is (zero? (:req-count (cache/stats (get-in state [:cfg ::evidence/store]))))))))

(t/deftest a-write-certifies-its-output-and-not-its-input
  (let [state  (sample)
        stamp  (:stamp state)
        output (assoc stamp :identity (uuid/next))
        source (reify sid/Provider
                 (identify-base [_ _ _] stamp)
                 (identify-write [_ _ saved result]
                   (t/is (identical? (:file state) saved))
                   (t/is (true? (:written result)))
                   output))
        target (with-stamp state output)
        commit (prepare (assoc-in state [:cfg ::sid/provider] source))]
    (t/is (nil? (lookup target)))
    (commit)
    (t/is (nil? (lookup state)))
    (t/is (= (:scope state) (:scope (lookup target))))))

(t/deftest a-restore-cannot-reuse-the-same-fragments
  (let [state (published (sample))]
    (t/is (nil? (lookup (update-in state [:file :vern] inc))))))

(t/deftest changing-the-read-context-invalidates-a-proof
  (let [{:keys [stamp] :as state} (published (sample))]
    (t/is (nil? (lookup (with-stamp state (assoc stamp :context (uuid/next))))))))

(t/deftest rules-have-their-own-version
  (let [state (published (sample))]
    (with-redefs [val/affected-rules (update val/affected-rules :version inc)]
      (t/is (nil? (lookup state))))))

(t/deftest changing-effective-features-invalidates-a-proof
  (let [state (published (sample))]
    (t/is (nil? (lookup (update-in state [:file :features] conj "layout/grid"))))))

(t/deftest pending-migrations-are-not-covered
  (let [state (assoc-in (published (sample)) [:file :migrations] #{})]
    (t/is (nil? (lookup state)))
    (t/is (nil? (prepare state)))))

(t/deftest a-migrated-result-cannot-be-certified
  (let [state (update (sample) :file vary-meta assoc ::fmg/migrated fmg/available-migrations)]
    (t/is (nil? (prepare state)))))

(t/deftest no-publication-without-a-confirmed-write
  (let [state (sample)]
    (t/is (nil? (prepare state {:written false})))
    (t/is (nil? (prepare state {:written []})))))

(t/deftest a-local-proof-cannot-drop-external-dependencies
  (let [state (sample)]
    (t/is (nil? (prepare (assoc-in state [:facts :absent-libraries] #{(uuid/next)}))))
    (t/is (nil? (prepare (assoc-in state [:facts :library-reads] [[(uuid/next) nil "digest"]]))))
    (t/is (nil? (prepare (update state :facts dissoc :library-reads))))))

(t/deftest page-visit-order-must-match
  (let [state (published (sample))
        path  [:file :data :pages-index]
        pages (get-in state path)]
    (t/is (= (vec (keys pages)) (get-in (lookup state) [:order :pages])))
    (t/is (nil? (lookup (assoc-in state path (into (array-map) (reverse pages))))))))

(t/deftest schema-selection-cannot-stand-in-for-referential-coverage
  (let [state (published (sample))]
    (t/is (nil? (lookup (assoc-in state [:scope :pages] #{}))))
    (t/is (nil? (prepare (assoc-in state [:facts :tree] #{}))))
    (t/is (nil? (prepare (assoc-in state [:scope :schema] nil))))))

(t/deftest component-selection-never-warms-a-cold-index
  (let [state (assoc-in (sample) [:scope :components] #{(uuid/next)})]
    (t/is (nil? (lookup state)))
    (t/is (nil? (prepare state)))
    (t/is (not (pmap/loaded? (get-in state [:file :data :components]))))))

(t/deftest the-order-of-selected-components-matters
  (let [state (sample)
        path  [:file :data :components]
        id    (pmap/get-id (get-in state path))
        a     (uuid/next)
        b     (uuid/next)
        state (-> state
                  (with-stamp (update (:stamp state) :dependencies dissoc id))
                  (assoc-in path (array-map a {:id a} b {:id b}))
                  (assoc-in [:scope :components] #{a b})
                  (published))]
    (t/is (= [a b] (get-in (lookup state) [:order :components])))
    (t/is (nil? (lookup (update-in state path #(into (array-map) (reverse %))))))))

(t/deftest even-an-empty-component-selection-depends-on-the-index
  (let [state   (published (sample))
        stamp   (:stamp state)
        id      (pmap/get-id (get-in state [:file :data :components]))
        missing (with-stamp state (update stamp :dependencies dissoc id))
        changed (with-stamp state (assoc-in stamp [:dependencies id] (uuid/next)))]
    (t/is (nil? (lookup missing)))
    (t/is (nil? (prepare missing)))
    (t/is (nil? (lookup changed)))))

(t/deftest instance-id-partitions-the-same-store
  (let [state (published (sample))]
    (t/is (nil? (lookup (assoc-in state [:cfg ::setup/props :instance-id] (uuid/next)))))))

(t/deftest wrong-fragment-owner-cannot-use-an-existing-proof
  (let [state   (published (sample))
        id      (pmap/get-id (get-in state [:file :data :components]))
        foreign (pmap/create id {:file-id (uuid/next)})]
    (t/is (nil? (lookup (assoc-in state [:file :data :components] foreign))))))

(t/deftest restarting-rpc-methods-does-not-share-a-store
  (let [state (published (sample))
        other (update state :cfg methods-config)]
    (t/is (nil? (lookup other)))
    (t/is (some? (lookup state)))))

(t/deftest a-late-callback-cannot-publish-for-a-later-base
  (let [old    (sample)
        newer  (-> old
                   (with-stamp (assoc (:stamp old) :identity (uuid/next)))
                   (assoc-in [:facts :variants] true))
        commit (prepare old)]
    (published newer)
    (commit)
    (t/is (true? (:variants (lookup newer))))
    (t/is (false? (:variants (lookup old))))))

(t/deftest duplicate-publication-keeps-the-first-proof
  (let [state (published (sample))]
    (published (assoc-in state [:facts :variants] true))
    (t/is (false? (:variants (lookup state))))))

(defn- controlled-store
  [now]
  (let [entries (atom {})]
    (reify cache/ICache
      (get [_ k]
        (let [[expiry value] (get @entries k)]
          (when (and expiry (< @now expiry)) value)))
      (get [this k load-fn]
        (or (cache/get this k)
            (let [value (load-fn k)]
              (swap! entries assoc k [(+ @now 300) value])
              value))))))

(t/deftest neither-a-hit-nor-a-duplicate-renews-the-original-expiry
  (let [now   (atom 0)
        state (published (assoc-in (sample) [:cfg ::evidence/store] (controlled-store now)))]
    (reset! now 299)
    (t/is (some? (lookup state)))
    (published state)
    (reset! now 300)
    (t/is (nil? (lookup state)))
    (t/is (nil? (lookup state)))))

(t/deftest a-publication-retains-only-compact-values
  (let [state (sample)
        extra {:request (fn [] (throw (AssertionError. "Unexpected request access")))}
        state (-> state
                  (with-stamp (update (:stamp state) :dependencies with-meta extra))
                  (update-in [:file :features] with-meta extra)
                  (update-in [:scope :pages] with-meta extra)
                  (update :facts merge extra)
                  (published))
        proof (lookup state)]
    (t/is (= #{:instance-id :tenant :identity :context :dependencies :id :revn :vern :version
               :features :rules :scope :order :tree :variants :absent-libraries :library-reads}
             (set (keys proof))))
    (t/is (not-any? meta (tree-seq coll? seq proof)))))

(t/deftest immediate-expiry-does-not-require-a-sleep
  (let [state (assoc-in (sample) [:cfg ::evidence/store] (cache/create :expire 0))]
    (t/is (nil? (lookup (published state))))))

(t/deftest eviction-does-not-assume-which-key-survives
  (let [direct (reify java.util.concurrent.Executor
                 (execute [_ task] (.run ^Runnable task)))
        first  (assoc-in (sample) [:cfg ::evidence/store] (cache/create :executor direct :max-size 1))
        second (with-stamp first (assoc (:stamp first) :identity (uuid/next)))]
    (published first)
    (published second)
    (t/is (= 1 (count (keep lookup [first second]))))))

(t/deftest a-key-and-facts-at-the-size-limit-fit
  ;; 4096 fixed + 3 features * 128 + 6 scope/order IDs * 64 + 237 * 256.
  (t/is (some? (lookup (published (sample 237))))))

(t/deftest one-more-dependency-exceeds-the-size-limit
  (let [state (sample 238)]
    (t/is (nil? (prepare state)))
    (t/is (nil? (lookup state)))))
