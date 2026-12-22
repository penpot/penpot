;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-branches-test
  (:require
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.common :as dcm]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dwp]
   [app.main.data.workspace.branch-reviews :as dwbr]
   [app.main.data.workspace.branches :as dwb]
   [app.main.data.workspace.compare :as dwcp]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.util.dom :as dom]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private conflict-revn
  "Main's revn in the conflict answer of the faked update command."
  7)

(defn- cmd-stub
  "Fake `rp/cmd!` that records every call into `calls`. The branch diff
  fetch never answers, so the diff stays loading. An update without
  resolutions answers with one conflict computed at `conflict-revn`; one
  with resolutions answers nothing."
  [calls conflict-id]
  (mock/stub (fn [cmd params]
               (swap! calls conj [cmd params])
               (cond
                 (= cmd :get-file-branch-diff) (rx/subject)
                 (seq (:resolutions params))   (rx/empty)
                 :else                         (rx/of {:status :conflicts
                                                       :conflicts [{:id conflict-id}]
                                                       :source-revn conflict-revn})))))

(defn- make-store
  []
  (ptk/store {:state {}
              :on-error (fn [cause] (t/is false (str cause)))}))

(defn- open-conflicts!
  "Ask for an update of `branch` from main and let the conflict answer
  seed the store, as the compare mode then fetches the diff in the
  direction it resolves (`app.main.data.workspace.compare/start-resolve`)."
  [store branch]
  (ptk/emit! store (dwb/update-branch-from-main branch))
  (ptk/emit! store (dwb/fetch-branch-diff (:id branch) :source->branch)))

(defn- apply-resolutions!
  "Resolve every conflict to main and apply, as the compare mode does."
  [store branch]
  (ptk/emit! store (dwb/set-conflict-resolutions
                    (into {}
                          (map (fn [conflict] [(:id conflict) :source]))
                          (get-in @store [:workspace-branch-conflicts :conflicts]))))
  (let [resolutions (get-in @store [:workspace-branch-diff :resolutions])]
    (ptk/emit! store (dwb/update-branch-from-main branch {:resolutions resolutions}))))

(defn- last-params
  "Params of the last update call recorded in `calls`."
  [calls]
  (->> @calls
       (filter #(= :update-file-branch-from-source (first %)))
       (last)
       (second)))

(t/deftest resolutions-applied-before-the-diff-loads-send-the-conflict-revn
  (t/async done
    (let [calls       (atom [])
          conflict-id (uuid/next)]
      (mock/with-mocks
        {rp/cmd! (cmd-stub calls conflict-id)}
        (fn [done']
          (let [branch {:id (uuid/next)}
                store  (make-store)]
            (open-conflicts! store branch)
            (t/is (= :loading (get-in @store [:workspace-branch-diff :status]))
                  "the diff fetch has not answered")
            (apply-resolutions! store branch)
            (let [params (last-params calls)]
              (t/is (= {conflict-id :source} (:resolutions params)))
              (t/is (= conflict-revn (:expected-source-revn params))
                    "the resolutions carry the revn of the conflict answer"))
            (rx/dispose! store))
          (done'))
        done))))

(t/deftest the-loaded-diff-revn-wins-over-the-conflict-revn
  (t/async done
    (let [calls       (atom [])
          conflict-id (uuid/next)]
      (mock/with-mocks
        {rp/cmd! (cmd-stub calls conflict-id)}
        (fn [done']
          (let [branch {:id (uuid/next)}
                store  (make-store)]
            (open-conflicts! store branch)
            ;; the diff fetch answers, computed at a newer main
            (ptk/emit! store (dwb/update-branch-diff {:status :loaded
                                                      :diff {:meta {:source-revn 9}}}))
            (apply-resolutions! store branch)
            (t/is (= 9 (:expected-source-revn (last-params calls))))
            (rx/dispose! store))
          (done'))
        done))))

(t/deftest no-resolutions-without-a-loaded-diff-send-no-revn
  (t/async done
    (let [calls       (atom [])
          conflict-id (uuid/next)]
      (mock/with-mocks
        {rp/cmd! (cmd-stub calls conflict-id)}
        (fn [done']
          (let [branch {:id (uuid/next)}
                store  (make-store)]
            (open-conflicts! store branch)
            (t/is (not (contains? (last-params calls) :expected-source-revn))
                  "the first request has neither resolutions nor a diff")
            ;; ask again while the diff is loading, with the conflict
            ;; answer's revn already stored
            (ptk/emit! store (dwb/update-branch-from-main branch))
            (let [params (last-params calls)]
              (t/is (= 2 (count (filter #(= :update-file-branch-from-source (first %)) @calls))))
              (t/is (not (contains? params :resolutions)))
              (t/is (not (contains? params :expected-source-revn))
                    "the stored revn only travels with resolutions"))
            (rx/dispose! store))
          (done'))
        done))))

;;; --- Selective merge: the per-change selection ---

(defn- excluded
  "The per-change selection of the direction the diff of `store` shows."
  [store]
  (dwb/diff-excluded (:workspace-branch-diff @store)))

(t/deftest the-per-change-selection-toggles-and-clears
  (let [store (make-store)
        k1 "color//aaaaaaaa/1"
        k2 "color//aaaaaaaa/2"]
    (t/testing "a row flips on its own"
      (ptk/emit! store (dwb/toggle-diff-excluded #{k1}))
      (t/is (= #{k1} (excluded store)))
      (ptk/emit! store (dwb/toggle-diff-excluded #{k1}))
      (t/is (= #{} (excluded store))))

    (t/testing "a group sets every key of it to one side"
      (ptk/emit! store (dwb/toggle-diff-excluded #{k1 k2} false))
      (t/is (= #{k1 k2} (excluded store)))
      (ptk/emit! store (dwb/toggle-diff-excluded #{k1} false))
      (t/is (= #{k1 k2} (excluded store)))
      (ptk/emit! store (dwb/toggle-diff-excluded #{k1 k2} true))
      (t/is (= #{} (excluded store))))

    (rx/dispose! store)))

(t/deftest the-selection-of-a-branch-is-found-after-its-diff-is-gone
  (t/async done
    (let [calls     (atom [])
          branch-id (uuid/next)
          other-id  (uuid/next)
          k1        "color//aaaaaaaa/1"
          k2        "color//aaaaaaaa/2"]
      (mock/with-mocks
        {rp/cmd! (cmd-stub calls (uuid/next))}
        (fn [done']
          (let [store (make-store)]
            (ptk/emit! store (dwb/fetch-branch-diff branch-id))
            (ptk/emit! store (dwb/toggle-diff-excluded #{k1 k2}))
            (ptk/emit! store (dwb/toggle-diff-excluded #{k2}))
            (t/is (= #{k1} (dwb/get-left-out branch-id :branch->source)))
            (t/is (= #{} (dwb/get-left-out branch-id :source->branch))
                  "the other direction left nothing out")
            (t/is (= #{} (dwb/get-left-out other-id :branch->source))
                  "another branch left nothing out")
            (rx/dispose! store))
          ;; a store without the diff, as after a reload of the window or
          ;; a visit to another file
          (let [store (make-store)]
            (ptk/emit! store (dwb/fetch-branch-diff branch-id))
            (t/is (= #{k1} (excluded store)))
            (rx/dispose! store))
          (done'))
        done))))

;; --- Main moving on

(t/deftest ^:async an-open-branch-asks-now-and-then-how-it-stands
  (let [asked   (atom 0)
        visible (atom true)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd _]
                             (when (= :get-file-branch-info cmd) (swap! asked inc))
                             (rx/of {:id (uuid/next) :behind 0})))}
       (let [store (ptk/store {:state {:current-file-id (uuid/next)}
                               :on-error (fn [cause] (t/is false (str cause)))})
             pause #(js/Promise. (fn [resolve] (js/setTimeout resolve 60)))]
         (ptk/emit! store (dwb/watch-source 10 #(deref visible)))
         (await (async/wait-for #(>= @asked 2) "it asks twice"))
         (reset! visible false)
         (let [seen @asked]
           (await (pause))
           (t/is (<= (- @asked seen) 1) "a window out of sight does not ask"))
         (reset! visible true)
         (ptk/emit! store (dwb/stop-watching-source))
         (let [seen @asked]
           (await (pause))
           (t/is (= seen @asked) "once stopped it asks no more"))
         (rx/dispose! store))))))

;; --- The choices made on the conflicts

(defn- conflict-of
  "A conflict on the opacity of a layer, as the diff lists it."
  [id main branch]
  {:id id
   :kind :shape
   :status :conflict
   :reason :modify-modify
   :base {:opacity 1}
   :source {:opacity main}
   :branch {:opacity branch}
   :changed-attrs {:opacity {:source main :branch branch}}})

(defn- load-conflicts
  "A store with the diff of `branch-id` loaded in the direction conflicts
  are resolved in, listing `conflicts`. A store of its own stands for the
  window after a reload."
  [branch-id conflicts]
  (let [store (make-store)]
    (with-redefs [rp/cmd! (mock/stub (fn [cmd _]
                                       (if (= :get-file-branch-diff cmd)
                                         (rx/of {:changes [] :conflicts conflicts})
                                         (rx/of []))))]
      (ptk/emit! store (dwb/fetch-branch-diff branch-id :source->branch)))
    store))

(defn- choices
  [store]
  (select-keys (:workspace-branch-diff @store) [:resolutions :by-hand]))

(t/deftest the-choices-on-the-conflicts-outlive-the-window
  (let [branch-id (uuid/next)
        [a b]     [(uuid/next) (uuid/next)]
        conflicts [(conflict-of a 0.5 0.2) (conflict-of b 0.5 0.2)]
        store     (load-conflicts branch-id conflicts)]
    (ptk/emit! store (dwb/set-conflict-resolutions {a {:opacity :branch}} {a {:opacity :branch}}))
    (ptk/emit! store (dwb/set-conflict-resolutions {b {:opacity :source}}))
    (rx/dispose! store)
    (let [store (load-conflicts branch-id conflicts)]
      (t/is (= {:resolutions {a {:opacity :branch} b {:opacity :source}}
                :by-hand {a {:opacity :branch}}}
               (choices store))
            "and so does which one was picked by hand")
      (rx/dispose! store))
    (let [store (load-conflicts (uuid/next) conflicts)]
      (t/is (= {:resolutions {} :by-hand {}} (choices store)) "another branch has none")
      (rx/dispose! store))))

(t/deftest a-conflict-that-changed-asks-again
  (let [branch-id (uuid/next)
        [a b]     [(uuid/next) (uuid/next)]
        store     (load-conflicts branch-id [(conflict-of a 0.5 0.2) (conflict-of b 0.5 0.2)])]
    (ptk/emit! store (dwb/set-conflict-resolutions {a {:opacity :branch} b {:opacity :branch}}))
    (rx/dispose! store)
    (let [store (load-conflicts branch-id [(conflict-of a 0.6 0.2) (conflict-of b 0.5 0.2)])]
      (t/is (= {b {:opacity :branch}} (:resolutions (choices store)))
            "main has another value for the first one")
      (rx/dispose! store))))

(t/deftest what-the-editor-works-out-by-itself-does-not-change-a-conflict
  (let [conflict (conflict-of (uuid/next) 0.5 0.2)
        gone     (assoc conflict :source nil :changed-attrs {})]
    (t/is (= (dwb/conflict-fingerprint conflict)
             (dwb/conflict-fingerprint
              (assoc-in conflict [:changed-attrs :position-data] {:source [] :branch [{:x 1}]}))))
    (t/is (= (dwb/conflict-fingerprint gone)
             (dwb/conflict-fingerprint (assoc-in gone [:branch :position-data] [{:x 1}]))))
    (t/is (not= (dwb/conflict-fingerprint gone)
                (dwb/conflict-fingerprint (assoc-in gone [:branch :opacity] 0.3)))
          "the side that stays was edited again")))

(t/deftest ^:async an-update-that-went-in-forgets-the-choices
  (let [branch-id   (uuid/next)
        conflict-id (uuid/next)
        conflicts   [(conflict-of conflict-id 0.5 0.2)]
        updated     (atom false)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd _]
                             (case cmd
                               :get-file-branch-diff (rx/of {:changes [] :conflicts conflicts})
                               :update-file-branch-from-source (do (reset! updated true)
                                                                   (rx/of {:status :updated}))
                               (rx/empty))))}
       (let [store (make-store)
             fetch #(ptk/emit! store (dwb/fetch-branch-diff branch-id :source->branch))]
         (fetch)
         (ptk/emit! store (dwb/set-conflict-resolutions {conflict-id :branch} {conflict-id :branch}))
         (ptk/emit! store (dwb/update-branch-from-main {:id branch-id :branch-file-id (uuid/next)}
                                                       {:resolutions {conflict-id :branch}}))
         (await (async/wait-for #(and @updated (empty? (:resolutions (choices store))))
                                "the choices are gone"))
         (fetch)
         (t/is (= {:resolutions {} :by-hand {}} (choices store)))
         (rx/dispose! store))))))

(t/deftest a-forgotten-selection-leaves-the-other-direction-alone
  (t/async done
    (let [calls     (atom [])
          branch-id (uuid/next)
          k1        "color//aaaaaaaa/1"
          k2        "color//aaaaaaaa/2"]
      (mock/with-mocks
        {rp/cmd! (cmd-stub calls (uuid/next))}
        (fn [done']
          (let [store (make-store)]
            (ptk/emit! store (dwb/fetch-branch-diff branch-id :source->branch))
            (ptk/emit! store (dwb/toggle-diff-excluded #{k2}))
            (ptk/emit! store (dwb/fetch-branch-diff branch-id))
            (ptk/emit! store (dwb/toggle-diff-excluded #{k1}))
            (ptk/emit! store (dwb/forget-left-out branch-id :branch->source))
            (t/is (= #{} (excluded store)))
            (t/is (= #{} (dwb/get-left-out branch-id :branch->source)))
            (t/is (= #{k2} (dwb/get-left-out branch-id :source->branch)))
            (rx/dispose! store))
          (done'))
        done))))

(t/deftest each-direction-keeps-its-own-selection
  (t/async done
    (let [calls  (atom [])
          branch {:id (uuid/next)}
          k1     "color//aaaaaaaa/1"
          k2     "color//aaaaaaaa/2"]
      (mock/with-mocks
        {rp/cmd! (cmd-stub calls (uuid/next))}
        (fn [done']
          (let [store (make-store)]
            (ptk/emit! store (dwb/fetch-branch-diff (:id branch)))
            (ptk/emit! store (dwb/toggle-diff-excluded #{k1}))
            (t/testing "the same branch and direction refetches over the selection"
              (ptk/emit! store (dwb/fetch-branch-diff (:id branch)))
              (t/is (= #{k1} (excluded store))))
            (t/testing "the other direction has a selection of its own"
              (ptk/emit! store (dwb/fetch-branch-diff (:id branch) :source->branch))
              (t/is (= #{} (excluded store)))
              (ptk/emit! store (dwb/toggle-diff-excluded #{k2}))
              (t/is (= #{k2} (excluded store))))
            (t/testing "going back finds the first one as it was left"
              (ptk/emit! store (dwb/fetch-branch-diff (:id branch)))
              (t/is (= #{k1} (excluded store))))
            (t/testing "another branch starts over"
              (ptk/emit! store (dwb/fetch-branch-diff (uuid/next)))
              (t/is (= #{} (excluded store))))
            (rx/dispose! store))
          (done'))
        done))))

(t/deftest the-selection-travels-with-the-update-call
  (t/async done
    (let [calls       (atom [])
          conflict-id (uuid/next)]
      (mock/with-mocks
        {rp/cmd! (cmd-stub calls conflict-id)}
        (fn [done']
          (let [branch   {:id (uuid/next)}
                store    (make-store)
                excluded #{"color//aaaaaaaa/1"}]
            (ptk/emit! store (dwb/update-branch-from-main branch {:excluded excluded}))
            (t/is (= excluded (:excluded (last-params calls))))
            (t/testing "an empty selection sends no `:excluded` at all"
              (ptk/emit! store (dwb/update-branch-from-main branch))
              (t/is (not (contains? (last-params calls) :excluded))))
            (rx/dispose! store))
          (done'))
        done))))

;;; --- Review marks: kept for the profile, dropped when the change moves ---

(def ^:private title
  {:kind :shape :status :modified :id (uuid/next) :key "shape/p/title"
   :changed-attrs {:opacity {:source 1 :branch 0.5}}})

(def ^:private logo
  {:kind :shape :status :modified :id (uuid/next) :key "shape/p/logo"
   :changed-attrs {:rx {:source 0 :branch 8}}})

(defn- review-stub
  "Fake `rp/cmd!` for a comparison that lists `title` and `logo`: the diff
  answers at once, the marks answer with `marks`, and keeping a mark
  fails when `fail-set?` holds. Every call is recorded into `calls`."
  [calls marks fail-set?]
  (mock/stub (fn [cmd params]
               (swap! calls conj [cmd params])
               (case cmd
                 :get-file-branch-diff    (rx/of {:changes [title logo] :conflicts []})
                 :get-branch-change-marks (rx/of @marks)
                 :set-branch-change-mark  (if fail-set?
                                            (rx/throw (ex-info "refused" {}))
                                            (rx/of nil))
                 (rx/empty)))))

(defn- last-call
  "Params of the last call of `cmd` recorded in `calls`."
  [calls cmd]
  (->> @calls (filter #(= cmd (first %))) (last) (second)))

(defn- viewed
  [store]
  (get-in @store [:workspace-branch-diff :viewed]))

(t/deftest ^:async a-mark-counts-while-its-change-is-what-it-was
  (let [calls  (atom [])
        branch {:id (uuid/next)}
        marks  (atom [{:change-key (:key title) :fingerprint (dwb/change-fingerprint title)}
                      ;; the logo changed again after it was marked
                      {:change-key (:key logo) :fingerprint "what-it-was-before"}
                      ;; a change the comparison no longer lists
                      {:change-key "shape/p/gone" :fingerprint "x"}])]
    (await
     (mock/with-mocks* {rp/cmd! (review-stub calls marks false)}
       (let [store (make-store)]
         (ptk/emit! store (dwb/fetch-branch-diff (:id branch)))
         (await (async/wait-for-store store #(seq (viewed store)) "the marks load"))
         (t/is (= #{(:key title)} (viewed store)))
         (t/is (= {:branch-id (:id branch) :direction :branch->source}
                  (last-call calls :get-branch-change-marks))
               "the marks are the ones of the direction compared")
         (rx/dispose! store))))))

(t/deftest ^:async marking-a-change-keeps-it-with-its-fingerprint
  (let [calls  (atom [])
        branch {:id (uuid/next)}
        marks  (atom [])]
    (await
     (mock/with-mocks* {rp/cmd! (review-stub calls marks false)}
       (let [store (make-store)]
         (ptk/emit! store (dwb/fetch-branch-diff (:id branch)))
         (await (async/wait-for #(some? (last-call calls :get-branch-change-marks))
                                "the marks are asked for"))
         (ptk/emit! store (dwb/toggle-diff-viewed (:key logo) true))
         (t/is (= #{(:key logo)} (viewed store)) "the mark shows at once")
         (await (async/wait-for #(some? (last-call calls :set-branch-change-mark))
                                "the mark is kept"))
         (t/is (= {:branch-id (:id branch)
                   :direction :branch->source
                   :change-key (:key logo)
                   :fingerprint (dwb/change-fingerprint logo)
                   :viewed true}
                  (last-call calls :set-branch-change-mark)))
         (ptk/emit! store (dwb/toggle-diff-viewed (:key logo)))
         (t/is (= #{} (viewed store)) "without a side it flips")
         (await (async/wait-for #(false? (:viewed (last-call calls :set-branch-change-mark)))
                                "the mark is cleared"))
         (rx/dispose! store))))))

(t/deftest ^:async a-mark-that-cannot-be-kept-does-not-stay
  (let [calls  (atom [])
        branch {:id (uuid/next)}
        marks  (atom [])]
    (await
     (mock/with-mocks* {rp/cmd! (review-stub calls marks true)}
       (let [store (make-store)]
         (ptk/emit! store (dwb/fetch-branch-diff (:id branch)))
         (await (async/wait-for #(some? (last-call calls :get-branch-change-marks))
                                "the marks are asked for"))
         (ptk/emit! store (dwb/toggle-diff-viewed (:key title) true))
         (await (async/wait-for-store store #(empty? (viewed store))
                                      "the marks are read again"))
         (t/is (= #{} (viewed store)))
         (rx/dispose! store))))))

(t/deftest the-fingerprint-follows-what-the-change-is
  (t/is (= (dwb/change-fingerprint title) (dwb/change-fingerprint (assoc title :label "Title"))))
  (t/is (not= (dwb/change-fingerprint title)
              (dwb/change-fingerprint (assoc-in title [:changed-attrs :opacity :branch] 0.6))))
  (t/is (not= (dwb/change-fingerprint title)
              (dwb/change-fingerprint (assoc title :status :deleted)))))

;;; --- Branch switcher: the entry point of the menu and the shortcut ---

(defn- make-store-with
  [state]
  (ptk/store {:state state
              :on-error (fn [cause] (t/is false (str cause)))}))

(def ^:private file-id (uuid/next))

(def ^:private main-without-branches
  {:current-file-id file-id
   :files {file-id {:id file-id :name "Checkout"}}
   :workspace-branch-count {:file-id file-id :count 0}
   :workspace-branch-context {:file-id file-id :loaded? true :info nil}})

(def ^:private main-with-branches
  (assoc main-without-branches :workspace-branch-count {:file-id file-id :count 1}))

(def ^:private on-a-branch
  (assoc main-without-branches :workspace-branch-context
         {:file-id file-id :loaded? true :info {:id (uuid/next) :name "feature-login"}}))

(t/deftest the-switcher-only-exists-once-the-file-has-branches
  (t/is (false? (dwb/has-branches? main-without-branches)))
  (t/is (true? (dwb/has-branches? main-with-branches)))
  (t/is (true? (dwb/has-branches? on-a-branch))
        "a branch counts even before the count loads"))

(t/deftest the-listing-never-decides-whether-the-switcher-exists
  (t/is (true? (dwb/has-branches? (assoc main-with-branches :workspace-branches {:status :error})))
        "a failed listing keeps the switcher")
  (t/is (true? (dwb/has-branches? (assoc main-with-branches :workspace-branches {:status :loading})))
        "a loading listing keeps the switcher")
  (t/is (false? (dwb/has-branches? (assoc main-without-branches :workspace-branches
                                          {:status :loaded :data [{:id (uuid/next)}]})))
        "the count decides, not a listing left over from another file"))

(t/deftest ^:async a-failed-listing-is-an-error-not-an-empty-list
  (await (mock/with-mocks*
           {rp/cmd! (mock/stub (fn [_ _] (rx/throw (ex-info "network" {}))))}
           (let [store (make-store-with main-with-branches)]
             (ptk/emit! store (dwb/init-branches-state))
             (await (async/wait-for #(not= :loading (get-in @store [:workspace-branches :status]))
                                    "the listing settles"))
             (t/is (= :error (get-in @store [:workspace-branches :status])))
             (t/is (nil? (get-in @store [:workspace-branches :data])))
             (t/is (true? (dwb/has-branches? @store)) "the switcher stays")
             (rx/dispose! store)))))

(t/deftest ^:async the-count-loads-without-the-listing
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd params]
                                   (swap! calls conj [cmd params])
                                   (rx/of {:count 3})))}
             (let [store (make-store-with (dissoc main-without-branches :workspace-branch-count))]
               (ptk/emit! store (dwb/fetch-branch-count))
               (await (async/wait-for #(some? (:workspace-branch-count @store)) "the count lands"))
               (t/is (= {:file-id file-id :count 3} (:workspace-branch-count @store)))
               (t/is (= [[:get-file-branch-count {:file-id file-id}]] @calls)
                     "only the count is asked, never the listing")
               (t/is (true? (dwb/has-branches? @store)))
               (rx/dispose! store))))))

(t/deftest ^:async the-count-of-another-file-is-dropped-at-once
  (let [other (uuid/next)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [_ _] (rx/subject)))}
             (let [store (make-store-with (assoc main-with-branches :workspace-branch-count
                                                 {:file-id other :count 4}))]
               (ptk/emit! store (dwb/fetch-branch-count))
               (t/is (nil? (:workspace-branch-count @store)))
               (t/is (false? (dwb/has-branches? @store)))
               (rx/dispose! store))))))

(t/deftest ^:async a-failed-count-shows-the-switcher-with-an-error
  (await (mock/with-mocks*
           {cf/flags (conj cf/flags :branching)
            rp/cmd!  (mock/stub (fn [_ _] (rx/throw (ex-info "network" {}))))}
           (let [store (make-store-with (dissoc main-without-branches :workspace-branch-count))]
             (ptk/emit! store (dwb/fetch-branch-count))
             (await (async/wait-for #(some? (:workspace-branch-count @store)) "the count settles"))
             (t/is (= {:file-id file-id :status :error} (:workspace-branch-count @store)))
             (t/is (true? (dwb/branch-count-failed? @store)))
             (t/is (true? (dwb/has-branches? @store))
                   "a count that failed never hides the switcher")
             (ptk/emit! store (dwb/show-branches))
             (await (async/wait-for #(some? (::modal/modal @store))
                                    "the shortcut opens the branches dialog, which retries"))
             (t/is (= :branches-list (get-in @store [::modal/modal :type]))
                   "no create dialog on an unknown count")
             (rx/dispose! store)))))

(t/deftest ^:async a-listing-after-a-failed-count-settles-it
  (await (mock/with-mocks*
           {rp/cmd! (mock/stub (fn [cmd _]
                                 (case cmd
                                   :get-file-branch-info  (rx/of nil)
                                   :get-file-branches     (rx/of [{:id (uuid/next) :status "open"}])
                                   :get-file-branch-count (rx/of {:count 1})
                                   (rx/empty))))}
           (let [store (make-store-with (assoc main-without-branches :workspace-branch-count
                                               {:file-id file-id :status :error}))]
             (ptk/emit! store (dwb/init-branches-state))
             (await (async/wait-for #(some? (get-in @store [:workspace-branch-count :count]))
                                    "the listing reloads the count"))
             (t/is (= {:file-id file-id :count 1} (:workspace-branch-count @store)))
             (t/is (false? (dwb/branch-count-failed? @store)))
             (rx/dispose! store)))))

(t/deftest ^:async a-listing-refreshes-the-count
  (await (mock/with-mocks*
           {rp/cmd! (mock/stub (fn [cmd _]
                                 (case cmd
                                   :get-file-branch-info  (rx/of nil)
                                   :get-file-branches     (rx/of [])
                                   :get-file-branch-count (rx/of {:count 0})
                                   (rx/empty))))}
           (let [store (make-store-with main-with-branches)]
             (ptk/emit! store (dwb/fetch-branches))
             (await (async/wait-for #(= 0 (get-in @store [:workspace-branch-count :count]))
                                    "the listing reloads the count"))
             (t/is (= 0 (get-in @store [:workspace-branch-count :count]))
                   "deleting the last branch from the listing hides the switcher")
             (t/is (false? (dwb/has-branches? @store)))
             (rx/dispose! store)))))

(t/deftest ^:async a-branch-review-from-the-open-branch-saves-first-without-the-listing
  (let [waits     (atom 0)
        branch-id (uuid/next)]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error (mock/stub (fn [& _] (swap! waits inc) (rx/of :saved)))
              rp/cmd!                     (mock/stub (fn [_ _] (rx/empty)))}
             ;; the bottom banner opens the dialog with the branch context;
             ;; the listing only loads with the switcher, so it is absent
             (let [store (make-store-with
                          (assoc main-without-branches :workspace-branch-context
                                 {:file-id file-id
                                  :loaded? true
                                  :info {:id branch-id :branch-file-id file-id}}))]
               (ptk/emit! store (dwbr/create-branch-review branch-id {:title "Review me"}))
               (await (async/wait-for #(pos? @waits) "the pending edits are saved first"))
               (rx/dispose! store))))))

(t/deftest the-switcher-toggles-and-can-be-forced
  (let [store (make-store-with main-with-branches)]
    (ptk/emit! store (dwb/toggle-branch-switcher))
    (t/is (true? (:workspace-branch-switcher @store)))
    (ptk/emit! store (dwb/toggle-branch-switcher))
    (t/is (false? (:workspace-branch-switcher @store)))
    (ptk/emit! store (dwb/toggle-branch-switcher true))
    (ptk/emit! store (dwb/toggle-branch-switcher true))
    (t/is (true? (:workspace-branch-switcher @store)) "forcing it open twice keeps it open")
    (rx/dispose! store)))

(t/deftest ^:async show-branches-opens-the-branches-dialog-when-there-are-branches
  (await (mock/with-mocks*
           {cf/flags (conj cf/flags :branching)}
           (let [store (make-store-with (assoc main-with-branches :workspace-branch-switcher true))]
             (ptk/emit! store (dwb/show-branches))
             (await (async/wait-for #(some? (::modal/modal @store))
                                    "the branches dialog opens"))
             (t/is (= :branches-list (get-in @store [::modal/modal :type])))
             (t/is (false? (:workspace-branch-switcher @store)) "the switcher closes")
             (rx/dispose! store)))))

(t/deftest ^:async show-branches-asks-for-the-first-branch-when-there-are-none
  (await (mock/with-mocks*
           {cf/flags (conj cf/flags :branching)}
           (let [store (make-store-with main-without-branches)]
             (ptk/emit! store (dwb/show-branches))
             (await (async/wait-for #(some? (::modal/modal @store))
                                    "the create dialog opens"))
             (t/is (= :create-branch (get-in @store [::modal/modal :type])))
             (t/is (not (:workspace-branch-switcher @store)))
             (rx/dispose! store)))))

(t/deftest ^:async show-branches-does-nothing-without-the-flag
  (await (mock/with-mocks*
           {cf/flags (disj cf/flags :branching)}
           (let [store (make-store-with main-without-branches)]
             (ptk/emit! store (dwb/show-branches))
             (await (async/settle))
             (t/is (nil? (::modal/modal @store)))
             (t/is (nil? (:workspace-branch-switcher @store)))
             (rx/dispose! store)))))

(t/deftest ^:async opening-a-branch-closes-the-switcher-and-navigates
  (let [navigations (atom [])
        branch-id   (uuid/next)]
    (await (mock/with-mocks*
             {dcm/go-to-workspace
              (fn [& {:as params}]
                (swap! navigations conj params)
                (ptk/data-event ::navigated params))}
             (let [store (make-store-with (assoc main-with-branches :workspace-branch-switcher true))]
               (ptk/emit! store (dwb/open-branch branch-id))
               (await (async/wait-for #(seq @navigations) "it navigates"))
               (t/is (false? (:workspace-branch-switcher @store)))
               (t/is (= {:file-id branch-id} (first @navigations)))
               (rx/dispose! store))))))

;;; --- Creating a branch: one path, from the open file ---

(t/deftest ^:async creating-a-branch-branches-the-open-file
  (let [calls       (atom [])
        branch-id   (uuid/next)
        navigations (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd params]
                                   (swap! calls conj [cmd params])
                                   (rx/of {:branch-file-id branch-id})))
              dcm/go-to-workspace
              (fn [& {:as params}]
                (swap! navigations conj params)
                (ptk/data-event ::navigated params))}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/create-branch "feature-login" "from the workspace"))
               (await (async/wait-for #(seq @navigations) "it lands in the new branch"))
               (t/is (= [[:create-file-branch
                          {:file-id file-id
                           :name "feature-login"
                           :description "from the workspace"}]]
                        @calls)
                     "it creates the branch from the open file, once")
               (t/is (= [{:file-id branch-id}] @navigations)
                     "it opens the branch that was created")
               (rx/dispose! store))))))

;;; --- Reviews dialog: the merges into main ---

(t/deftest ^:async the-merges-load-for-the-open-file
  (let [calls  (atom [])
        merges [{:id (uuid/next) :branch-name "header" :comment "Ships it"}]]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd params]
                                   (swap! calls conj [cmd params])
                                   (rx/of merges)))}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/fetch-branch-merges))
               (await (async/wait-for #(= :loaded (get-in @store [:workspace-branch-merges :status]))
                                      "the merges land"))
               (t/is (= merges (get-in @store [:workspace-branch-merges :data])))
               (t/is (= [[:get-file-branch-merges {:file-id file-id}]] @calls)
                     "the open file is asked as is: the command resolves a branch to main")
               (rx/dispose! store))))))

(t/deftest ^:async a-failed-merges-load-is-an-error-not-an-empty-list
  (await (mock/with-mocks*
           {rp/cmd! (mock/stub (fn [_ _] (rx/throw (ex-info "network" {}))))}
           (let [store (make-store-with main-without-branches)]
             (ptk/emit! store (dwb/fetch-branch-merges))
             (await (async/wait-for #(= :error (get-in @store [:workspace-branch-merges :status]))
                                    "the failure lands"))
             (t/is (nil? (get-in @store [:workspace-branch-merges :data])))
             (rx/dispose! store)))))

;;; --- Apply a branch to main and keep it open

(def ^:private applied-branch-id (uuid/next))
(def ^:private applied-branch-file-id (uuid/next))
(def ^:private applied-main-id (uuid/next))

(def ^:private applied-branch
  {:id applied-branch-id
   :branch-file-id applied-branch-file-id
   :name "feature-login"})

(defn- on-the-applied-branch
  "The open file is the branch at `revn`."
  [revn]
  {:current-file-id applied-branch-file-id
   :files {applied-branch-file-id {:id applied-branch-file-id :revn revn}}
   :workspace-branch-context {:file-id applied-branch-file-id
                              :loaded? true
                              :info {:id applied-branch-id :behind 0 :ahead 1}}})

(defn- reload-stub
  "Fake `dom/reload-current-window` that counts the reloads into
  `reloads`. Multi-arity like the original, which callers invoke through
  its arity directly."
  [reloads]
  (fn
    ([] (swap! reloads inc))
    ([_] (swap! reloads inc))))

(defn- apply-stub
  "Fake `rp/cmd!` for an apply answered with `answer`. Every call is
  recorded into `calls`."
  [calls answer]
  (mock/stub (fn [cmd params]
               (swap! calls conj [cmd params])
               (case cmd
                 :apply-file-branch    answer
                 :get-file-branch-info (rx/of {:id applied-branch-id :ahead 0 :behind 0})
                 (rx/empty)))))

(t/deftest ^:async the-apply-sends-the-selection-the-comment-and-the-diff-revn
  (let [calls    (atom [])
        excluded #{"color//aaaaaaaa/1"}]
    (await (mock/with-mocks*
             {rp/cmd! (apply-stub calls (rx/empty))}
             (let [store (make-store-with
                          {:workspace-branch-diff {:branch-id applied-branch-id
                                                   :diff {:meta {:source-revn 5}}}})]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch
                                                          {:excluded excluded
                                                           :comment "  First drop  "}))
               (await (async/wait-for #(seq @calls) "the apply is asked"))
               (t/is (= [[:apply-file-branch {:branch-id applied-branch-id
                                              :excluded excluded
                                              :comment "First drop"
                                              :expected-source-revn 5}]]
                        @calls))
               (rx/dispose! store))))))

(t/deftest ^:async an-apply-that-left-the-branch-as-it-was-keeps-the-user-on-it
  (let [calls   (atom [])
        reloads (atom 0)]
    (await (mock/with-mocks*
             {rp/cmd! (apply-stub calls (rx/of {:status :applied
                                                :source-file-id applied-main-id
                                                :branch-revn 3}))
              dom/reload-current-window (reload-stub reloads)}
             (let [store (make-store-with
                          (assoc (on-the-applied-branch 3)
                                 :workspace-branch-diff {:branch-id applied-branch-id
                                                         :status :loaded
                                                         :diff {:meta {:source-revn 5}}}))]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
               (await (async/wait-for #(some (comp #{:get-file-branch-info} first) @calls)
                                      "the branch context is asked again"))
               (await (async/wait-for #(= 0 (get-in @store [:workspace-branch-context :info :ahead]))
                                      "the fresh counts land"))
               (await (async/wait-for #(some (comp #{:get-file-branch-diff} first) @calls)
                                      "the diff, which still counts what went in, is asked again"))
               (t/is (= 0 @reloads) "the branch did not move, so it is not reloaded")
               (rx/dispose! store))))))

(t/deftest ^:async an-apply-that-moved-the-branch-reloads-it
  (let [calls   (atom [])
        reloads (atom 0)]
    (await (mock/with-mocks*
             {rp/cmd! (apply-stub calls (rx/of {:status :applied
                                                :source-file-id applied-main-id
                                                :branch-revn 4}))
              dom/reload-current-window (reload-stub reloads)}
             (let [store (make-store-with (on-the-applied-branch 3))]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
               (await (async/wait-for #(pos? @reloads) "the branch reloads"))
               (t/is (= 1 @reloads))
               (rx/dispose! store))))))

(defn- leave-out!
  "Leave the change `k` out of the applied branch, from a store that
  compares it, as the user does before leaving the comparison."
  [k direction]
  (let [store (make-store-with {:workspace-branch-diff {:branch-id applied-branch-id
                                                        :direction direction}})]
    (ptk/emit! store (dwb/toggle-diff-excluded #{k} false))
    (rx/dispose! store)))

(t/deftest ^:async an-apply-that-went-in-forgets-what-was-left-out
  (leave-out! "color//a/1" :branch->source)
  (let [calls   (atom [])
        reloads (atom 0)]
    (await (mock/with-mocks*
             {rp/cmd! (apply-stub calls (rx/of {:status :applied
                                                :source-file-id applied-main-id
                                                :branch-revn 4}))
              dom/reload-current-window (reload-stub reloads)}
             (let [store (make-store-with (on-the-applied-branch 3))]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch {:excluded #{"color//a/1"}}))
               (await (async/wait-for #(pos? @reloads) "the branch reloads"))
               (t/is (= #{} (dwb/get-left-out applied-branch-id :branch->source))
                     "what stayed on the branch is its work again, offered whole")
               (rx/dispose! store))))))

(t/deftest ^:async a-refused-apply-keeps-what-was-left-out
  (leave-out! "color//a/1" :branch->source)
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (apply-stub calls (rx/throw (ex-info "behind" {:type :validation
                                                                     :code :branch-behind-source})))}
             (let [store (make-store-with (on-the-applied-branch 3))]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch {:excluded #{"color//a/1"}}))
               (await (async/wait-for #(some? (:notification @store)) "a notification shows"))
               (t/is (= #{"color//a/1"} (dwb/get-left-out applied-branch-id :branch->source)))
               (ptk/emit! store (dwb/forget-left-out applied-branch-id :branch->source))
               (rx/dispose! store))))))

(t/deftest ^:async an-update-forgets-the-selection-of-main-s-changes-alone
  (leave-out! "color//a/1" :branch->source)
  (leave-out! "color//a/2" :source->branch)
  (let [reloads (atom 0)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd _]
                                   (if (= :update-file-branch-from-source cmd)
                                     (rx/of {:status :updated})
                                     (rx/empty))))
              dom/reload-current-window (reload-stub reloads)}
             (let [store (make-store-with {:current-file-id applied-branch-file-id})]
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (await (async/wait-for #(pos? @reloads) "the branch reloads"))
               (t/is (= #{} (dwb/get-left-out applied-branch-id :source->branch)))
               (t/is (= #{"color//a/1"} (dwb/get-left-out applied-branch-id :branch->source))
                     "the branch's own change is still out of the next apply")
               (ptk/emit! store (dwb/forget-left-out applied-branch-id :branch->source))
               (rx/dispose! store))))))

(t/deftest ^:async an-apply-with-main-open-reloads-main
  (let [calls   (atom [])
        reloads (atom 0)]
    (await (mock/with-mocks*
             {rp/cmd! (apply-stub calls (rx/of {:status :applied
                                                :source-file-id applied-main-id
                                                :branch-revn 3}))
              dom/reload-current-window (reload-stub reloads)}
             (let [store (make-store-with {:current-file-id applied-main-id
                                           :files {applied-main-id {:id applied-main-id :revn 9}}})]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
               (await (async/wait-for #(pos? @reloads) "main reloads"))
               (t/is (= 1 @reloads))
               (rx/dispose! store))))))

(t/deftest ^:async an-apply-of-a-branch-behind-its-source-says-so
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (apply-stub calls (rx/throw (ex-info "behind" {:type :validation
                                                                     :code :branch-behind-source})))}
             (let [store (make-store-with (on-the-applied-branch 3))]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
               (await (async/wait-for #(some? (:notification @store)) "a notification shows"))
               (t/is (= :warning (get-in @store [:notification :level])))
               (rx/dispose! store))))))

;;; --- An apply of another branch leaves the open branch as it is

(def ^:private sibling-branch-id (uuid/next))
(def ^:private sibling-branch-file-id (uuid/next))

(def ^:private sibling-branch
  {:id sibling-branch-id
   :branch-file-id sibling-branch-file-id
   :name "feature-signup"})

(defn- on-the-sibling-branch
  "The open file is a branch other than the applied one, with its diff
  loaded and one change left out of it."
  []
  {:current-file-id sibling-branch-file-id
   :files {sibling-branch-file-id {:id sibling-branch-file-id :revn 2}}
   :workspace-branch-context {:file-id sibling-branch-file-id
                              :loaded? true
                              :info {:id sibling-branch-id :behind 0 :ahead 1}}
   :workspace-branch-diff {:branch-id sibling-branch-id
                           :status :loaded
                           :direction :branch->source
                           :excluded {:branch->source #{"color//b/1"}}
                           :diff {:meta {:source-revn 5}}}})

(defn- sibling-stub
  "Fake `rp/cmd!` for an apply of `applied-branch` answered as applied,
  with the sibling branch open. Main moved, so the sibling's context comes
  back one revision behind. Every call is recorded into `calls`."
  [calls]
  (mock/stub (fn [cmd params]
               (swap! calls conj [cmd params])
               (case cmd
                 :apply-file-branch    (rx/of {:status :applied
                                               :source-file-id applied-main-id
                                               :branch-revn 3})
                 :get-file-branch-info (rx/of {:id sibling-branch-id :behind 1 :ahead 1})
                 (rx/empty)))))

(defn- ^:async apply-from-the-sibling!
  "Apply `applied-branch` from the store open on the sibling branch, and
  wait until the apply has run its course: the sibling's context reloaded."
  [store]
  (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
  (await (async/wait-for-store store
                               #(= 1 (get-in @store [:workspace-branch-context :info :behind]))
                               "the sibling's context reloads"))
  (await (async/settle)))

(t/deftest ^:async an-apply-of-another-branch-keeps-the-sibling-review-preview
  (let [calls   (atom [])
        navs    (atom [])
        reloads (atom 0)
        pr-id   (uuid/next)]
    (await (mock/with-mocks*
             {rp/cmd! (sibling-stub calls)
              rt/nav  (mock/stub (fn [& args]
                                   (swap! navs conj args)
                                   (ptk/data-event ::nav args)))
              dom/reload-current-window (reload-stub reloads)}
             (let [store (make-store-with
                          (assoc (on-the-sibling-branch)
                                 :workspace-pr-preview {:pr-id pr-id :status :loaded}))]
               (await (apply-from-the-sibling! store))
               (t/is (= 0 @reloads) "neither main nor the applied branch is open")
               (t/is (= pr-id (get-in @store [:workspace-pr-preview :pr-id]))
                     "the preview of the sibling's review stays")
               (t/is (empty? @navs) "the url keeps the review")
               (rx/dispose! store))))))

(t/deftest ^:async an-apply-of-another-branch-keeps-the-sibling-compare-mode
  (let [calls   (atom [])
        stopper (rx/subject)]
    (await (mock/with-mocks*
             {rp/cmd! (sibling-stub calls)}
             (let [store (make-store-with
                          (assoc (on-the-sibling-branch)
                                 :workspace-compare {:branch sibling-branch :phase :compare}))]
               (ptk/emit! store (dwcp/watch-events stopper))
               (await (apply-from-the-sibling! store))
               (t/is (dwcp/comparing? @store) "the sibling's compare mode stays")
               (t/is (= #{"color//b/1"} (dwb/diff-excluded (:workspace-branch-diff @store)))
                     "the sibling's per-change selection stays")
               (t/is (= sibling-branch-id (get-in @store [:workspace-branch-diff :branch-id]))
                     "the sibling's diff stays loaded")
               (t/is (not-any? (comp #{:get-file-branch-diff} first) @calls)
                     "the sibling's diff is not asked again")
               (rx/push! stopper nil)
               (rx/dispose! store))))))

(t/deftest ^:async the-marker-of-another-branch-applied-keeps-the-compare-mode
  (let [stopper (rx/subject)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [_ _] (rx/empty)))}
             (let [store (make-store-with
                          (assoc (on-the-sibling-branch)
                                 :workspace-compare {:branch sibling-branch :phase :compare}))]
               (ptk/emit! store (dwcp/watch-events stopper))
               (ptk/emit! store (dwb/branch-applied applied-branch-id))
               (await (async/settle))
               (t/is (dwcp/comparing? @store)
                     "only the marker of the compared branch leaves the mode")
               (ptk/emit! store (dwb/branch-applied sibling-branch-id))
               (await (async/wait-for-store store #(not (dwcp/comparing? @store))
                                            "the marker of the compared branch leaves it"))
               (rx/push! stopper nil)
               (rx/dispose! store))))))

;;; --- Main, where branches are created

(def ^:private known-main
  {:current-file-id file-id
   :workspace-branch-context {:file-id file-id :loaded? true :info nil}})

(t/deftest a-file-that-is-no-branch-is-main
  (t/is (true? (dwb/on-main? known-main))))

(t/deftest main-is-main-with-branches-too
  (t/is (true? (dwb/on-main? (assoc known-main :workspace-branch-count {:file-id file-id :count 3})))))

(t/deftest a-branch-is-not-main
  (t/is (false? (dwb/on-main? (assoc-in known-main [:workspace-branch-context :info] {:id (uuid/next)})))))

(t/deftest nothing-is-main-while-the-context-loads
  (t/is (false? (dwb/on-main? (dissoc known-main :workspace-branch-context)))))

(t/deftest a-failed-context-does-not-make-a-file-main
  (t/is (false? (dwb/on-main? (assoc known-main :workspace-branch-context {:file-id file-id :loaded? false})))))

(t/deftest the-context-of-another-file-does-not-make-this-one-main
  (t/is (false? (dwb/on-main? (assoc-in known-main [:workspace-branch-context :file-id] (uuid/next))))))

;;; --- The name of a branch tells it apart

(def ^:private named-rows
  [{:id :one :name "new-checkout" :status "open"}
   {:id :two :name "old-checkout" :status "archived"}])

(defn- holder
  "The id of the branch that has `name`, nil when it is free."
  [name & [own-id]]
  (:id (dwb/get-branch-by-name named-rows name own-id)))

(t/deftest an-open-branch-keeps-its-name-for-itself
  (t/is (= :one (holder "new-checkout"))))

(t/deftest an-archived-branch-keeps-its-name-too
  (t/is (= :two (holder "old-checkout"))
        "restoring it would leave two open branches with one name"))

(t/deftest case-and-spaces-do-not-make-another-name
  (t/is (= :one (holder "  New-Checkout "))))

(t/deftest a-branch-being-renamed-can-keep-its-own-name
  (t/is (nil? (holder "New-checkout" :one)))
  (t/is (= :one (holder "new-checkout" :two)) "another branch cannot take it"))

(t/deftest a-new-name-is-free
  (t/is (nil? (holder "checkout")))
  (t/is (nil? (dwb/get-branch-by-name nil "checkout")) "a file without branches"))

;;; --- The toast of a command that opens a file or reloads the window

(defn- toast
  [store]
  (select-keys (:notification @store) [:level :content]))

(defn- toast-after-loading
  "What the user reads once `file-id` is on screen, in a store of its own
  as a reload of the window or a visit to another file leaves it."
  [file-id]
  (let [store (make-store-with {:current-file-id file-id})]
    (ptk/emit! store (dwb/show-kept-toast file-id))
    (let [result (toast store)]
      (rx/dispose! store)
      result)))

(t/deftest ^:async a-branch-created-says-so-once-it-is-open
  (let [navs      (atom [])
        branch-id (uuid/next)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [_ _] (rx/of {:branch-file-id branch-id})))
              dwb/open-branch (fn [file-id]
                                (swap! navs conj file-id)
                                (ptk/data-event ::opened))}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/create-branch "feature-login" ""))
               (await (async/wait-for #(seq @navs) "the branch opens"))
               (t/is (= :success (:level (toast-after-loading branch-id))))
               (t/is (= {} (toast-after-loading branch-id)) "once")
               (rx/dispose! store))))))

(t/deftest ^:async ending-the-open-branch-says-so-in-main
  (let [navs (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd _]
                                   (if (= :end-file-branch cmd)
                                     (rx/of {:status :deleted})
                                     (rx/empty))))
              dwb/open-branch (fn [file-id]
                                (swap! navs conj file-id)
                                (ptk/data-event ::opened))}
             (let [store (make-store-with (on-the-applied-branch 3))]
               (ptk/emit! store (dwb/end-branch applied-branch {:land-on applied-main-id}))
               (await (async/wait-for #(seq @navs) "main opens"))
               (t/is (= :warning (:level (toast-after-loading applied-main-id)))
                     "a branch deleted with its changes is a warning")
               (rx/dispose! store))))))

(t/deftest ^:async an-update-that-reloads-says-so-after-the-reload
  (let [reloads (atom 0)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd _]
                                   (if (= :update-file-branch-from-source cmd)
                                     (rx/of {:status :updated})
                                     (rx/empty))))
              dom/reload-current-window (reload-stub reloads)}
             (let [store (make-store-with {:current-file-id applied-branch-file-id})]
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (await (async/wait-for #(pos? @reloads) "the branch reloads"))
               (let [shown (toast store)]
                 (t/is (= :success (:level shown)))
                 (t/is (= shown (toast-after-loading applied-branch-file-id))
                       "the same toast the reload took away"))
               (rx/dispose! store))))))

(t/deftest ^:async a-toast-kept-for-another-file-is-dropped
  (let [reloads (atom 0)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd _]
                                   (if (= :update-file-branch-from-source cmd)
                                     (rx/of {:status :updated})
                                     (rx/empty))))
              dom/reload-current-window (reload-stub reloads)}
             (let [store (make-store-with {:current-file-id applied-branch-file-id})]
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (await (async/wait-for #(pos? @reloads) "the branch reloads"))
               (t/is (= {} (toast-after-loading applied-main-id)))
               (t/is (= {} (toast-after-loading applied-branch-file-id))
                     "it does not come up later")
               (rx/dispose! store))))))

;;; --- Branch info: the description the user saves

(def ^:private described-branch-id (uuid/next))

(t/deftest ^:async a-saved-description-reports-the-saved-text
  (let [saved (atom nil)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd params]
                                   (if (= cmd :update-file-branch-info)
                                     (rx/of (select-keys params [:description]))
                                     (rx/empty))))}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/set-branch-description
                                 described-branch-id "New copy"
                                 {:on-success #(reset! saved %)}))
               (await (async/wait-for #(some? @saved) "the save answers"))
               (t/is (= "New copy" @saved)
                     "the dialog gets the text the server stored")
               (rx/dispose! store))))))

(t/deftest ^:async a-failed-description-save-reports-the-failure
  (let [failed (atom false)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [_ _] (rx/throw (ex-info "network" {}))))}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/set-branch-description
                                 described-branch-id "New copy"
                                 {:on-error #(reset! failed true)}))
               (await (async/wait-for #(true? @failed) "the failure answers"))
               (t/is (true? @failed)
                     "the dialog stays in edit mode with the text")
               (rx/dispose! store))))))

;;; --- Create a branch review: the dialog waits for the server

(def ^:private reviewed-branch-id (uuid/next))

(t/deftest ^:async a-created-review-reports-success
  (let [created (atom false)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd _]
                                   (if (= cmd :create-branch-review)
                                     (rx/of {:id (uuid/next)})
                                     (rx/empty))))}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwbr/create-branch-review
                                 reviewed-branch-id {:title "Review me"}
                                 {:on-success #(reset! created true)}))
               (await (async/wait-for #(true? @created) "the creation answers"))
               (t/is (true? @created) "the dialog may close now")
               (rx/dispose! store))))))

(t/deftest ^:async a-refused-review-reports-what-went-wrong
  (let [code (atom nil)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [_ _]
                                   (rx/throw (ex-info "refused" {:code :branch-review-already-exists}))))}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwbr/create-branch-review
                                 reviewed-branch-id {:title "Review me"}
                                 {:on-error #(reset! code (:code (ex-data %)))}))
               (await (async/wait-for #(some? @code) "the refusal answers"))
               (t/is (= :branch-review-already-exists @code)
                     "the dialog stays open and names the refusal")
               (rx/dispose! store))))))

(t/deftest ^:async a-successful-apply-reports-its-answer
  (let [calls  (atom [])
        answer (atom nil)]
    (await (mock/with-mocks*
             {rp/cmd! (apply-stub calls (rx/of {:status :applied
                                                :source-file-id applied-main-id
                                                :branch-revn 3}))
              dom/reload-current-window (reload-stub (atom 0))}
             (let [store (make-store-with (on-the-applied-branch 3))]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch
                                                          {:on-success #(reset! answer %)}))
               (await (async/wait-for #(some? @answer) "the apply answers"))
               (t/is (= :applied (:status @answer))
                     "the dialog learns the apply went in")
               (rx/dispose! store))))))

;;; --- End a branch as its state decides

(defn- end-stub
  "Fake `rp/cmd!` for an end answered with `answer`, and an apply that
  went in. Every call is recorded into `calls`."
  [calls answer]
  (mock/stub (fn [cmd params]
               (swap! calls conj [cmd params])
               (case cmd
                 :end-file-branch      (rx/of answer)
                 :apply-file-branch    (rx/of {:status :applied
                                               :source-file-id applied-main-id
                                               :branch-revn 3})
                 :get-file-branch-info (rx/of {:id applied-branch-id :ahead 0 :behind 0})
                 (rx/empty)))))

(t/deftest ^:async ending-a-branch-sends-its-id-and-the-notify-choice
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (end-stub calls {:status :merged :moved-task-ids []})}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/end-branch applied-branch {:notify-assignees false}))
               (await (async/wait-for #(some (fn [[cmd]] (= cmd :end-file-branch)) @calls)
                                      "the end is asked"))
               (t/is (= [:end-file-branch {:branch-id applied-branch-id :notify-assignees false}]
                        (first (filter #(= :end-file-branch (first %)) @calls))))
               (rx/dispose! store))))))

(t/deftest ^:async ending-the-open-branch-lands-on-the-file-it-comes-from
  (let [calls  (atom [])
        opened (atom nil)]
    (await (mock/with-mocks*
             {rp/cmd!          (end-stub calls {:status :merged :moved-task-ids []})
              dwb/open-branch  (fn [file-id] (reset! opened file-id) (ptk/data-event ::opened))}
             (let [store (make-store-with (on-the-applied-branch 3))]
               (ptk/emit! store (dwb/end-branch applied-branch {:land-on applied-main-id}))
               (await (async/wait-for #(some? @opened) "the user lands on main"))
               (t/is (= applied-main-id @opened))
               (rx/dispose! store))))))

(t/deftest ^:async an-apply-that-ends-the-branch-ends-it-after-the-apply
  (let [calls  (atom [])]
    (await (mock/with-mocks*
             {rp/cmd!                   (end-stub calls {:status :merged :moved-task-ids []})
              dom/reload-current-window (reload-stub (atom 0))
              dwb/open-branch           (fn [_] (ptk/data-event ::opened))}
             (let [store (make-store-with (on-the-applied-branch 3))]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch {:end true}))
               (await (async/wait-for #(some (fn [[cmd]] (= cmd :end-file-branch)) @calls)
                                      "the end follows the apply"))
               (t/is (= [:apply-file-branch :end-file-branch]
                        (->> @calls (map first) (filter #{:apply-file-branch :end-file-branch}))))
               (rx/dispose! store))))))

(t/deftest ^:async an-apply-that-ends-the-branch-tells-the-assignees-as-asked
  (let [calls  (atom [])]
    (await (mock/with-mocks*
             {rp/cmd!                   (end-stub calls {:status :merged :moved-task-ids []})
              dom/reload-current-window (reload-stub (atom 0))
              dwb/open-branch           (fn [_] (ptk/data-event ::opened))}
             (let [store (make-store-with (on-the-applied-branch 3))]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch {:end true :notify false}))
               (await (async/wait-for #(some (fn [[cmd]] (= cmd :end-file-branch)) @calls)
                                      "the end follows the apply"))
               (t/is (false? (:notify-assignees (last-call calls :end-file-branch)))
                     "nobody is told when the user said not to")
               (rx/dispose! store))))))

(t/deftest ^:async an-end-sends-applied-only-when-asked
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (end-stub calls {:status :kept :changes [] :open-tasks []})}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/end-branch applied-branch {:applied-only true}))
               (await (async/wait-for #(some (fn [[cmd]] (= cmd :end-file-branch)) @calls)
                                      "the end is asked"))
               (t/is (= [:end-file-branch {:branch-id applied-branch-id :applied-only true}]
                        (first (filter #(= :end-file-branch (first %)) @calls))))
               (rx/dispose! store))))))

(t/deftest ^:async a-kept-end-stays-on-the-branch-and-says-so
  (let [calls  (atom [])
        opened (atom nil)]
    (await (mock/with-mocks*
             {rp/cmd!         (end-stub calls {:status :kept
                                               :changes [{:id (uuid/next)}]
                                               :open-tasks []})
              dwb/open-branch (fn [file-id] (reset! opened file-id) (ptk/data-event ::opened))}
             (let [store (make-store-with (on-the-applied-branch 3))]
               (ptk/emit! store (dwb/end-branch applied-branch {:applied-only true
                                                                :land-on applied-main-id}))
               (await (async/wait-for #(some (comp #{:get-file-branches} first) @calls)
                                      "the listing is asked again"))
               ;; once by the listing, once by the context of the open branch
               (await (async/wait-for #(= 2 (count (filter (comp #{:get-file-branch-info} first) @calls)))
                                      "the branch context is asked again"))
               (await (async/settle))
               (t/is (nil? @opened) "the user stays on the branch")
               (t/is (= :warning (get-in @store [:notification :level])))
               (t/is (= "workspace.branches.end.kept" (get-in @store [:notification :content])))
               (rx/dispose! store))))))

;;; --- Branch commands save the open file first, and run one at a time

(def ^:private saved-stub
  "Fake `dwp/wait-persisted-or-error` for an open file with nothing left
  to save."
  (mock/stub (fn [& _] (rx/of nil))))

(defn- failed-save-stub
  "Fake `dwp/wait-persisted-or-error` for a save of the open file that
  fails with `cause`."
  [cause]
  (mock/stub (fn [& _] (rx/throw cause))))

(defn- save-failure
  []
  (ex-info "x" {:type :persistence :code :save-failed}))

(defn- logged-save-stub
  "Fake `dwp/wait-persisted-or-error` that logs `:wait` into `log`."
  [log]
  (mock/stub (fn [& _] (swap! log conj :wait) (rx/of nil))))

(defn- logged-cmd-stub
  "Fake `rp/cmd!` that logs each command into `log` and answers nothing."
  [log]
  (mock/stub (fn [cmd _] (swap! log conj cmd) (rx/empty))))

(defn- recording-cmd-stub
  "Fake `rp/cmd!` that records every call into `calls` and answers
  nothing."
  [calls]
  (mock/stub (fn [cmd params] (swap! calls conj [cmd params]) (rx/empty))))

(defn- pending-stub
  "Fake `rp/cmd!` that records every call into `calls` and answers each
  with a subject of its own, kept in `answers` for the test to settle."
  [calls answers]
  (mock/stub (fn [cmd params]
               (swap! calls conj [cmd params])
               (let [answer (rx/subject)]
                 (swap! answers conj answer)
                 answer))))

(defn- count-calls
  [calls cmd]
  (count (filter #(= cmd (first %)) @calls)))

(defn- record-notifications
  "Records the content of every notification shown on `store`. Answers
  the subscription and the atom."
  [store]
  (let [shown (atom [])
        sub   (->> (ptk/input-stream store)
                   (rx/filter (ptk/type? ::ntf/show))
                   (rx/subs! (fn [_] (swap! shown conj (get-in @store [:notification :content])))))]
    [sub shown]))

(t/deftest ^:async an-apply-saves-the-open-file-first
  (let [log (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error (logged-save-stub log)
              rp/cmd!                     (logged-cmd-stub log)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
               (await (async/wait-for #(some #{:apply-file-branch} @log) "the apply is asked"))
               (t/is (= [:wait :apply-file-branch] @log))
               (rx/dispose! store))))))

(t/deftest ^:async an-update-saves-the-open-file-first
  (let [log (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error (logged-save-stub log)
              rp/cmd!                     (logged-cmd-stub log)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (await (async/wait-for #(some #{:update-file-branch-from-source} @log)
                                      "the update is asked"))
               (t/is (= [:wait :update-file-branch-from-source] @log))
               (rx/dispose! store))))))

(t/deftest ^:async an-end-saves-the-open-file-first
  (let [log (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error (logged-save-stub log)
              rp/cmd!                     (logged-cmd-stub log)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/end-branch applied-branch))
               (await (async/wait-for #(some #{:end-file-branch} @log) "the end is asked"))
               (t/is (= [:wait :end-file-branch] @log))
               (rx/dispose! store))))))

(t/deftest ^:async an-apply-whose-save-fails-is-not-sent
  (let [calls (atom [])
        error (atom nil)
        cause (save-failure)]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error (failed-save-stub cause)
              rp/cmd!                     (recording-cmd-stub calls)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch {:on-error #(reset! error %)}))
               (await (async/wait-for-store store #(some? (:notification @store)) "the failure shows"))
               (t/is (empty? @calls) "nothing is sent")
               (t/is (= cause @error) "the dialog learns why")
               (t/is (nil? (:workspace-branch-integration @store)) "a second press goes through")
               (rx/dispose! store))))))

(t/deftest ^:async an-update-whose-save-fails-is-not-sent
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error (failed-save-stub (save-failure))
              rp/cmd!                     (recording-cmd-stub calls)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (await (async/wait-for-store store #(some? (:notification @store)) "the failure shows"))
               (t/is (empty? @calls) "nothing is sent")
               (t/is (nil? (:workspace-branch-integration @store)) "a second press goes through")
               (rx/dispose! store))))))

(t/deftest ^:async a-branch-whose-save-fails-is-not-created
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error (failed-save-stub (save-failure))
              rp/cmd!                     (recording-cmd-stub calls)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/create-branch "feature-login" nil))
               (await (async/wait-for-store store #(some? (:notification @store)) "the failure shows"))
               (t/is (empty? @calls) "nothing is sent")
               (rx/dispose! store))))))

(t/deftest ^:async an-end-whose-save-fails-is-not-sent
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error (failed-save-stub (save-failure))
              rp/cmd!                     (recording-cmd-stub calls)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/end-branch applied-branch))
               (await (async/wait-for-store store #(some? (:notification @store)) "the failure shows"))
               (t/is (empty? @calls) "nothing is sent")
               (rx/dispose! store))))))

(t/deftest ^:async a-second-update-in-flight-is-not-sent
  (let [calls   (atom [])
        answers (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error saved-stub
              rp/cmd!                     (pending-stub calls answers)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (await (async/settle))
               (t/is (= 1 (count-calls calls :update-file-branch-from-source)))
               (t/is (= {:branch-id applied-branch-id :op :update}
                        (:workspace-branch-integration @store)))
               (rx/dispose! store))))))

(t/deftest ^:async a-second-apply-in-flight-is-not-sent
  (let [calls   (atom [])
        answers (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error saved-stub
              rp/cmd!                     (pending-stub calls answers)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
               (await (async/settle))
               (t/is (= 1 (count-calls calls :apply-file-branch)))
               (t/is (= {:branch-id applied-branch-id :op :apply}
                        (:workspace-branch-integration @store)))
               (rx/dispose! store))))))

(t/deftest ^:async an-integration-runs-again-once-answered
  (let [calls   (atom [])
        answers (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error saved-stub
              rp/cmd!                     (pending-stub calls answers)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (t/is (= 1 (count-calls calls :update-file-branch-from-source))
                     "the second press is dropped while the first is in flight")
               (let [answer (first @answers)]
                 (rx/push! answer {:status :unsupported})
                 (rx/end! answer))
               (await (async/wait-for-store store #(nil? (:workspace-branch-integration @store))
                                            "the update is over"))
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (await (async/settle))
               (t/is (= 2 (count-calls calls :update-file-branch-from-source))
                     "a press after the answer is sent")
               (rx/dispose! store))))))

(t/deftest ^:async an-integration-runs-again-once-refused
  (let [calls   (atom [])
        answers (atom [])]
    (await (mock/with-mocks*
             {dwp/wait-persisted-or-error saved-stub
              rp/cmd!                     (pending-stub calls answers)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
               (t/is (= 1 (count-calls calls :apply-file-branch))
                     "the second press is dropped while the first is in flight")
               (rx/error! (first @answers) (ex-info "behind" {:type :validation
                                                              :code :branch-behind-source}))
               (await (async/wait-for-store store #(nil? (:workspace-branch-integration @store))
                                            "the apply is over"))
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch))
               (await (async/settle))
               (t/is (= 2 (count-calls calls :apply-file-branch))
                     "a press after the refusal is sent")
               (rx/dispose! store))))))

(t/deftest ^:async an-update-of-a-branch-that-is-not-open-does-not-reload
  (let [calls   (atom [])
        reloads (atom 0)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd params]
                                   (swap! calls conj [cmd params])
                                   (case cmd
                                     :update-file-branch-from-source (rx/of {:status :updated})
                                     :get-file-branch-info           (rx/of nil)
                                     (rx/empty))))
              dom/reload-current-window (reload-stub reloads)}
             (let [store (make-store-with main-without-branches)]
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (await (async/wait-for #(some (comp #{:get-file-branches} first) @calls)
                                      "the listing is asked again"))
               (await (async/settle))
               (t/is (= 0 @reloads) "the open file did not change")
               (t/is (= "workspace.branches.update.success"
                        (get-in @store [:notification :content])))
               (rx/dispose! store))))))

(t/deftest ^:async an-update-outside-a-comparison-sends-no-diff-revn
  (let [calls   (atom [])
        diff-st {:branch-id applied-branch-id
                 :status :loaded
                 :direction :source->branch
                 :diff {:meta {:source-revn 5}}}]
    (await (mock/with-mocks*
             {rp/cmd! (recording-cmd-stub calls)}
             (let [store (make-store-with (assoc main-without-branches :workspace-branch-diff diff-st))]
               (ptk/emit! store (dwb/update-branch-from-main applied-branch))
               (await (async/wait-for #(seq @calls) "the update is asked"))
               (t/is (= [[:update-file-branch-from-source {:branch-id applied-branch-id}]] @calls)
                     "a diff left loaded is not what the user looks at")
               (rx/dispose! store))
             (t/testing "the comparison of the branch sends the revn of the diff it shows"
               (reset! calls [])
               (let [store (make-store-with (assoc main-without-branches
                                                   :workspace-branch-diff diff-st
                                                   :workspace-compare {:branch applied-branch
                                                                       :phase :compare}))]
                 (ptk/emit! store (dwb/update-branch-from-main applied-branch))
                 (await (async/wait-for #(seq @calls) "the update is asked"))
                 (t/is (= 5 (:expected-source-revn (last-params calls))))
                 (rx/dispose! store)))))))

(defn- apply-and-end-stub
  "Fake `rp/cmd!` for an apply that went in and moved the open branch,
  followed by an end answered by `end-answer`, an observable. Every call
  is recorded into `calls`."
  [calls end-answer]
  (mock/stub (fn [cmd params]
               (swap! calls conj [cmd params])
               (case cmd
                 :apply-file-branch    (rx/of {:status :applied
                                               :source-file-id applied-main-id
                                               :branch-revn 4})
                 :end-file-branch      end-answer
                 :get-file-branch-info (rx/of {:id applied-branch-id :ahead 0 :behind 0})
                 (rx/empty)))))

(t/deftest ^:async an-apply-whose-end-keeps-the-branch-still-shows-the-apply
  (let [calls   (atom [])
        reloads (atom 0)
        opened  (atom nil)]
    (await (mock/with-mocks*
             {rp/cmd!                   (apply-and-end-stub calls (rx/of {:status :kept
                                                                          :changes [{:id (uuid/next)}]
                                                                          :open-tasks []}))
              dom/reload-current-window (reload-stub reloads)
              dwb/open-branch           (fn [file-id] (reset! opened file-id) (ptk/data-event ::opened))}
             (let [store       (make-store-with (on-the-applied-branch 3))
                   [sub shown] (record-notifications store)]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch {:end true}))
               (await (async/wait-for #(pos? @reloads)
                                      "the branch the apply moved reloads"))
               (t/is (nil? @opened) "the user stays on the branch")
               (t/is (= ["workspace.branches.apply.success" "workspace.branches.end.kept"] @shown)
                     "the apply is reported before the end that did not happen")
               (rx/dispose! sub)
               (rx/dispose! store))))))

(t/deftest ^:async an-apply-whose-end-is-refused-still-shows-the-apply
  (let [calls   (atom [])
        reloads (atom 0)
        opened  (atom nil)]
    (await (mock/with-mocks*
             {rp/cmd!                   (apply-and-end-stub calls (rx/throw (ex-info "stale" {:type :validation
                                                                                              :code :branch-merged})))
              dom/reload-current-window (reload-stub reloads)
              dwb/open-branch           (fn [file-id] (reset! opened file-id) (ptk/data-event ::opened))}
             (let [store       (make-store-with (on-the-applied-branch 3))
                   [sub shown] (record-notifications store)]
               (ptk/emit! store (dwb/apply-branch-to-main applied-branch {:end true}))
               (await (async/wait-for #(pos? @reloads)
                                      "the branch the apply moved reloads"))
               (t/is (nil? @opened) "the user stays on the branch")
               (t/is (= ["workspace.branches.apply.success" "workspace.branches.limits.refuse-stale"] @shown)
                     "the apply is reported before the refusal of the end")
               (rx/dispose! sub)
               (rx/dispose! store))))))

;;; --- Branch context: the banner survives a network error

(def ^:private context-row
  {:id applied-branch-id :source-file-id applied-main-id :behind 0 :ahead 1})

(def ^:private on-a-loaded-branch
  {:current-file-id applied-branch-file-id
   :workspace-branch-context {:file-id applied-branch-file-id
                              :loaded? true
                              :info context-row}})

(defn- context-stub
  "Fake `rp/cmd!` whose n-th branch info call answers the n-th
  observable of `answers`; any other command answers nothing. Every call
  is recorded into `calls`."
  [calls answers]
  (mock/stub (fn [cmd params]
               (swap! calls conj [cmd params])
               (if (= cmd :get-file-branch-info)
                 (nth answers (dec (count-calls calls :get-file-branch-info)))
                 (rx/empty)))))

(defn- context-info
  [store]
  (get-in @store [:workspace-branch-context :info]))

(t/deftest ^:async a-failed-context-fetch-does-not-mark-the-file-as-not-a-branch
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (context-stub calls [(rx/throw (ex-info "network" {}))
                                           (rx/of context-row)])}
             (let [store (make-store-with {:current-file-id applied-branch-file-id})]
               (ptk/emit! store (dwb/fetch-branch-context))
               (await (async/wait-for-store store #(some? (:workspace-branch-context @store))
                                            "the failure lands"))
               (t/is (= {:file-id applied-branch-file-id :loaded? false}
                        (:workspace-branch-context @store))
                     "the file is not cached as not a branch")
               (ptk/emit! store (dwb/fetch-branch-context))
               (await (async/wait-for-store store #(some? (context-info store))
                                            "the next fetch lands"))
               (t/is (= 2 (count-calls calls :get-file-branch-info)))
               (t/is (= context-row (context-info store)))
               (rx/dispose! store))))))

(t/deftest ^:async a-failed-refetch-keeps-the-branch-context
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (context-stub calls [(rx/throw (ex-info "network" {}))])}
             (let [store (make-store-with on-a-loaded-branch)]
               (ptk/emit! store (dwb/fetch-branch-context))
               (await (async/wait-for #(= 1 (count-calls calls :get-file-branch-info))
                                      "the context is asked again"))
               (await (async/settle))
               (t/is (= (:workspace-branch-context on-a-loaded-branch)
                        (:workspace-branch-context @store))
                     "the banner stays as it was")
               (rx/dispose! store))))))

(t/deftest ^:async the-first-sight-of-a-behind-branch-does-not-toast
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (context-stub calls [(rx/of (assoc context-row :behind 3))])}
             (let [store (make-store-with {:current-file-id applied-branch-file-id})]
               (ptk/emit! store (dwb/fetch-branch-context))
               (await (async/wait-for-store store #(some? (context-info store))
                                            "the context lands"))
               (await (async/settle))
               (t/is (= 3 (:behind (context-info store))))
               (t/is (nil? (:notification @store)) "the first fetch only sets the baseline")
               (rx/dispose! store))))))

(t/deftest ^:async a-growing-behind-count-toasts-once
  (let [calls (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (context-stub calls [(rx/of (assoc context-row :behind 1))
                                           (rx/of (assoc context-row :behind 2))
                                           (rx/of (assoc context-row :behind 2))])}
             (let [store       (make-store-with {:current-file-id applied-branch-file-id})
                   [sub shown] (record-notifications store)]
               (ptk/emit! store (dwb/fetch-branch-context))
               (await (async/wait-for-store store #(= 1 (:behind (context-info store)))
                                            "the baseline lands"))
               (ptk/emit! store (dwb/fetch-branch-context))
               (await (async/wait-for-store store #(= 2 (:behind (context-info store)))
                                            "main advanced"))
               (ptk/emit! store (dwb/fetch-branch-context))
               (await (async/wait-for #(= 3 (count-calls calls :get-file-branch-info))
                                      "the context is asked a third time"))
               (await (async/settle))
               (t/is (= ["workspace.branches.main-advanced"] @shown)
                     "only the growth from 1 to 2 is told")
               (rx/dispose! sub)
               (rx/dispose! store))))))

(t/deftest ^:async a-superseded-context-answer-is-dropped
  (let [calls   (atom [])
        answers (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (pending-stub calls answers)}
             (let [store (make-store-with {:current-file-id applied-branch-file-id})]
               (ptk/emit! store (dwb/fetch-branch-context))
               (ptk/emit! store (dwb/fetch-branch-context))
               (let [[late fresh] @answers]
                 (rx/push! late (assoc context-row :behind 5))
                 (rx/end! late)
                 (await (async/settle))
                 (t/is (nil? (:workspace-branch-context @store))
                       "the answer of the first fetch never lands")
                 (rx/push! fresh context-row)
                 (rx/end! fresh)
                 (await (async/wait-for-store store #(some? (context-info store))
                                              "the answer of the last fetch lands"))
                 (t/is (= context-row (context-info store))))
               (rx/dispose! store))))))

(t/deftest ^:async deleting-the-open-branch-without-a-file-lands-on-its-source
  (let [calls  (atom [])
        opened (atom nil)]
    (await (mock/with-mocks*
             {rp/cmd!         (mock/stub (fn [cmd params]
                                           (swap! calls conj [cmd params])
                                           (if (= cmd :delete-file-branch)
                                             (rx/of nil)
                                             (rx/empty))))
              dwb/open-branch (fn [file-id] (reset! opened file-id) (ptk/data-event ::opened))}
             (let [store (make-store-with on-a-loaded-branch)]
               (t/testing "deleting another branch stays where the user is"
                 (ptk/emit! store (dwb/delete-branch (uuid/next)))
                 (await (async/wait-for #(= 1 (count-calls calls :delete-file-branch))
                                        "the other branch is deleted"))
                 (await (async/settle))
                 (t/is (nil? @opened)))
               (ptk/emit! store (dwb/delete-branch applied-branch-id))
               (await (async/wait-for #(some? @opened) "the user lands on main"))
               (t/is (= applied-main-id @opened))
               (rx/dispose! store))))))

(t/deftest ^:async a-late-branch-list-of-another-file-is-dropped
  (let [calls   (atom [])
        answers (atom [])
        file-a  (uuid/next)
        file-b  (uuid/next)
        rows-b  [{:id (uuid/next) :name "feature-b"}]]
    (await (mock/with-mocks*
             {rp/cmd! (pending-stub calls answers)}
             (let [store (make-store-with {})]
               ;; two cards: the second popover opens before the first list answers
               (ptk/emit! store (dwb/load-file-branches file-a))
               (ptk/emit! store (dwb/load-file-branches file-b))
               (let [[late fresh] @answers]
                 (rx/push! late [{:id (uuid/next) :name "feature-a"}])
                 (rx/end! late)
                 (await (async/settle))
                 (t/is (= {:file-id file-b :data []} (:dashboard-branches @store))
                       "the list of the first card does not land on the second")
                 (rx/push! fresh rows-b)
                 (rx/end! fresh)
                 (await (async/wait-for-store store #(seq (get-in @store [:dashboard-branches :data]))
                                              "the list of the second card lands"))
                 (t/is (= {:file-id file-b :data rows-b} (:dashboard-branches @store))))
               (rx/dispose! store))))))

;;; --- Going back to a branch that ended

(defn- ^:async check-ended
  "Check the ended branch file `file-id` with the server answering
  `answer`, and tell where the user lands and whether the file opens."
  [file-id answer]
  (let [landings (atom [])
        opened   (atom false)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [_ _] answer))
        dcm/go-to-workspace (fn [& {:as params}]
                              (swap! landings conj params)
                              (ptk/data-event ::landed))}
       (let [store (make-store)]
         (ptk/emit! store (dwb/check-ended-branch file-id #(reset! opened true)))
         (await (async/wait-for #(or (seq @landings) @opened) "the server answers"))
         (rx/dispose! store))))
    {:landings @landings :opened @opened}))

(t/deftest ^:async a-branch-that-ended-leads-to-the-file-it-came-from
  (let [gone (uuid/next)
        main (uuid/next)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd _]
                                   (if (= :end-file-branch cmd)
                                     (rx/of {:status :merged})
                                     (rx/empty))))
              dwb/open-branch (fn [_] (ptk/data-event ::opened))}
             (let [store (make-store-with {:current-file-id gone})]
               (ptk/emit! store (dwb/end-branch {:id (uuid/next) :branch-file-id gone} {:land-on main}))
               (await (async/wait-for #(some? (dwb/get-ended-source gone)) "the end is remembered"))
               (rx/dispose! store))))
    (t/is (= {:landings [{:file-id main ::rt/replace true}] :opened false}
             (await (check-ended gone (rx/throw (ex-info "gone" {:type :not-found})))))
          "in the place it had in the history")
    (t/is (= {:landings [] :opened true}
             (await (check-ended gone (rx/of {:id gone}))))
          "a file that is back opens")
    (t/is (= {:landings [] :opened true}
             (await (check-ended gone (rx/throw (ex-info "offline" {:type :network})))))
          "any other error is the workspace's to tell")))

(t/deftest ^:async a-branch-that-was-kept-is-not-taken-for-gone
  (let [kept (uuid/next)]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd _]
                                   (if (= :end-file-branch cmd)
                                     (rx/of {:status :kept})
                                     (rx/empty))))}
             (let [store (make-store-with {:current-file-id kept})]
               (ptk/emit! store (dwb/end-branch {:id (uuid/next) :branch-file-id kept}
                                                {:land-on (uuid/next) :applied-only true}))
               (await (async/wait-for #(some? (:notification @store)) "the user is told"))
               (t/is (nil? (dwb/get-ended-source kept)))
               (rx/dispose! store))))))
