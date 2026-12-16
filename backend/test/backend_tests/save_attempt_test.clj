;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-attempt-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.files.validate :as val]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.features.fdata :as fdata]
   [app.features.save.scope :as scope]
   [app.features.save.tree :as tree]
   [app.rpc.commands.files-update :as fu]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [backend-tests.save-publication-test :as pub :refer [*probe* change page rect]]
   [clojure.test :as t]))

(t/use-fixtures :once pub/init)
(t/use-fixtures :each th/database-reset pub/with-probe)

(defn- batch
  [params & changes]
  (assoc params :commits (mapv #(th/editor-commit [%] (:revn params)) changes)))

(defn- trace-save
  "Observe the production first attempt, not just the returned revision.
  Check that fallback gets the exact derived file and resolved libraries."
  [params expected]
  (let [events   (atom [])
        derived  (atom nil)
        resolved (atom nil)
        base     (atom nil)
        changes  (into [] (mapcat :changes) (:commits params))
        preload  @#'fu/decode-objects
        apply-fn @#'fu/apply-redo-changes
        resolve  bfc/get-resolved-file-libraries
        validate @#'fu/validate-file
        select   scope/decide
        acquire  tree/get-facts
        probes   {#'bfc/get-resolved-file-libraries
                  (fn [cfg file]
                    (reset! base file)
                    (reset! resolved (resolve cfg file)))
                  #'fu/apply-redo-changes
                  (fn [cfg file redo]
                    (swap! events conj :apply)
                    (t/is (some? pmap/*tracked*))
                    (reset! derived (apply-fn cfg file redo)))
                  #'fu/decode-objects
                  (fn [file redo]
                    (swap! events conj :preload)
                    (t/is (identical? (:data @base) (:data file)))
                    (t/is (= (inc (:revn @base)) (:revn file)))
                    (t/is (= changes redo))
                    (preload file redo))
                  #'scope/decide
                  (fn [proof before after libs redo & args]
                    (t/is (nil? pmap/*tracked*))
                    (t/is (identical? @base before))
                    (t/is (identical? @derived after))
                    (t/is (identical? @resolved libs))
                    (t/is (= (inc (:revn before)) (:revn after)))
                    (t/is (= changes redo))
                    (let [result (apply select proof before after libs redo args)]
                      (swap! events conj (:mode result))
                      result))
                  #'fu/validate-file
                  (fn [cfg file libs redo skip]
                    (swap! events conj :control)
                    (t/is (identical? @derived file))
                    (t/is (identical? @resolved libs))
                    (validate cfg file libs redo skip))
                  #'tree/get-facts
                  (fn [file scope]
                    (swap! events conj :acquire)
                    (acquire file scope))}
        result   (with-redefs-fn probes #(pub/save params))]
    (t/is (= expected @events))
    (t/is (= (inc (:revn params)) (:saved-revn result)))
    (assoc params :revn (:saved-revn result))))

(defn- prime
  []
  (let [params (trace-save (pub/request) [:apply :control :acquire])]
    (pub/check-cold-proof params)
    params))

(t/deftest consecutive-joint-hits-delegation-and-fresh-acquisition
  (let [first-edit  (batch (pub/request) (change :name "One") (change :name "Saved"))
        acquired    (trace-save first-edit [:preload :apply :control :acquire])
        single      (trace-save (batch acquired (change :opacity 0.25)) [:apply :both])
        multiple    (batch single (change :opacity 0.5) (change :opacity 0.75))
        renewed     (trace-save multiple [:apply :both])
        unsupported (assoc (change :opacity 1) :operations
                           (vec (repeat 33 {:type :set :attr :opacity :val 1})))
        delegated   (trace-save (batch renewed unsupported (change :hidden true))
                                [:apply :ordinary :preload :control])]
    (t/is (nil? (pub/lookup delegated)))
    (pub/check-cold-proof
     (trace-save (batch delegated (change :hidden false)) [:apply :control :acquire]))))

(t/deftest a-new-server-identity-at-the-same-revision-restores-early-preload
  (let [params (prime)]
    (swap! *probe* assoc :identity (uuid/next))
    (pub/check-cold-proof
     (trace-save (batch params (change :opacity 0.25) (change :opacity 0.5))
                 [:preload :apply :control :acquire]))))

(t/deftest a-resolver-with-a-different-local-entry-cannot-reuse-the-proof
  (let [params (prime)]
    (with-redefs [bfc/get-resolved-file-libraries (fn [_ file] {(:id file) (into {} file)})]
      (trace-save (batch params (change :opacity 0.5) (change :name "Other")) [:preload :apply :control]))))

(t/deftest changing-the-selection-requires-a-new-pass-before-reuse
  (let [other    (uuid/next)
        params   (pub/request {:type :add-page :id other :name "Other"})
        first    (trace-save params [:apply :control :acquire])
        pages    (batch first (change :opacity 0.25) {:type :mod-page :id other :name "Two"})
        acquired (trace-save pages [:preload :apply :control :acquire])
        again    (batch acquired (change :opacity 0.5) {:type :mod-page :id other :name "Three"})
        renewed  (trace-save again [:apply :both])]
    (t/is (= #{page other} (:tree (pub/lookup renewed))))))

(t/deftest only-the-final-result-of-all-commits-needs-to-be-valid
  (let [invalid (change :frame-id (uuid/next))
        fixed   (change :frame-id uuid/zero)]
    (pub/check-cold-proof (trace-save (batch (prime) invalid fixed) [:apply :both]))))

(t/deftest a-hit-cannot-renew-if-compaction-changes-the-numeric-type
  (let [params (trace-save (batch (prime) (change :opacity (float 0.375))) [:apply :both])]
    (t/is (nil? (pub/lookup params)))
    (pub/check-cold-proof (trace-save (batch params (change :opacity 0.5)) [:apply :control :acquire]))))

(t/deftest a-hit-with-the-streaming-writer-keeps-the-new-cold-fragment
  (binding [cf/flags (conj cf/flags :file-page-encoding-v4)]
    (let [params (trace-save (batch (prime) (change :opacity 0.125)) [:apply :both])]
      (pub/check-cold-proof params)
      (fdata/with-pointers th/*system*
        (t/is (= 0.125 (get-in (pub/reload-file params) [:data :pages-index page :objects rect :opacity])))))))

(t/deftest collected-media-blocks-both-reuse-and-publication
  (let [params (prime)
        id     (uuid/next)
        _      (th/db-insert! :storage-object {:id id :size 100 :backend "test"})
        image  (th/create-file-media-object* {:file-id (:id params) :media-id id :mtype "image/jpeg"})
        fill   {:fill-opacity 1 :fill-image (select-keys image [:id :width :height :mtype])}
        next   (trace-save (batch params (change :fills [fill]) (change :opacity 0.5))
                           [:apply :preload :control])]
    (t/is (nil? (pub/lookup next)))))

(t/deftest only-the-full-batch-can-use-proof-even-when-the-prefix-would-pass
  (let [params (batch (prime) (change :name "Accepted") (change :frame-id (uuid/next)))
        calls  (atom [])
        wrap   (fn [event f] (fn [& args] (swap! calls conj event) (apply f args)))
        probes {#'scope/decide (wrap :select scope/decide)
                #'fu/decode-objects (wrap :preload @#'fu/decode-objects)
                #'fu/repair-or-reject (wrap :recover @#'fu/repair-or-reject)
                #'val/validate-file-affected! (wrap :ref val/validate-file-affected!)
                #'val/validate-file-schema-affected! (wrap :schema val/validate-file-schema-affected!)}
        result (with-redefs-fn probes #(pub/save params))]
    (t/is (= 3 (:saved-revn result)))
    (t/is (= :frame-not-found (get-in result [:rejected :error :details 0 :code])))
    (t/is (= [:select :preload :ref :recover] (take 4 @calls)))
    (t/is (= {:select 1 :preload 1 :recover 1} (select-keys (frequencies @calls) [:select :preload :recover])))
    (t/is (= [:ref :schema :ref :schema] (take-last 4 @calls)))
    (t/is (nil? (pub/lookup params)))
    (fdata/with-pointers th/*system*
      (t/is (= "Accepted" (get-in (pub/reload-file params) [:data :pages-index page :objects rect :name]))))))

(defn- failing-save
  [params probes cause]
  (binding [cf/flags (conj cf/flags :incremental-file-validation)]
    (let [result (with-redefs-fn probes #(th/command! params))]
      (t/is (identical? cause (:error result)))
      (t/is (= (:revn params) (:revn (pub/reload-file params)))))))

(t/deftest a-selector-exception-is-not-a-change-failure
  (let [params (batch (prime) (change :name "First") (change :name "Last"))
        cause  (ex-info "Selector failed" {:type :validation})]
    (failing-save params
                  {#'scope/decide (fn [& _] (throw cause))
                   #'fu/repair-or-reject (fn [& _] (throw (AssertionError. "Unexpected retry")))}
                  cause)))

(t/deftest deferred-preload-failure-takes-priority-over-an-application-error
  (let [params (batch (prime) (change :name "First") (change :name "Last"))
        cause  (ex-info "Preload failed" {:type :validation})
        calls  (atom [])]
    (failing-save params
                  {#'fu/apply-redo-changes (fn [& _] (swap! calls conj :apply) (throw (java.io.IOException.)))
                   #'fu/decode-objects (fn [& _] (swap! calls conj :preload) (throw cause))}
                  cause)
    (t/is (= [:apply :preload] @calls))))

(t/deftest application-failure-restores-preload-before-ordinary-bisection
  (let [params   (batch (prime) (change :name "First") (change :name "Last"))
        calls    (atom [])
        apply-fn @#'fu/apply-redo-changes
        preload  @#'fu/decode-objects
        recover  @#'fu/repair-or-reject
        probes   {#'fu/apply-redo-changes
                  (fn [cfg file changes]
                    (swap! calls conj :apply)
                    (let [result (apply-fn cfg file changes)]
                      (when (next changes)
                        (throw (ex-info "Failed second commit" {:type :validation})))
                      result))
                  #'fu/decode-objects (fn [& args] (swap! calls conj :preload) (apply preload args))
                  #'fu/repair-or-reject (fn [& args] (swap! calls conj :recover) (apply recover args))
                  #'scope/decide (fn [& _] (throw (AssertionError. "Cannot select a prefix")))}
        result   (with-redefs-fn probes #(pub/save params))]
    (t/is (= [:apply :preload :recover :apply] @calls))
    (t/is (= 3 (:saved-revn result)))
    (t/is (= (get-in params [:commits 1 :commit-id]) (get-in result [:rejected :failed-commit-id])))
    (t/is (nil? (pub/lookup params)))
    (fdata/with-pointers th/*system*
      (t/is (= "First" (get-in (pub/reload-file params) [:data :pages-index page :objects rect :name]))))))
