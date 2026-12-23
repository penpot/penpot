;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-library-tokens-test
  "A file that takes its tokens from a library, with another theme active:
   the syncs of its copies use the values of its own theme, and a library
   change that it does not show offers no update."
  (:require
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.composable.core :as tm]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.tokens :as ctht]
   [app.common.types.file :as ctf]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.main.data.workspace.undo :as dwu]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.composable-tests.interpreter :as ftm]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each ftm/fixture)

(def ^:private mobile-red "#f37575")
(def ^:private desktop-red "#ec1c1c")
(def ^:private override "#abcdef")

(defn- add-sets
  "The sets of the library: `red` is `desktop-red` when both are active and
   `mobile-red` with only :mobile."
  [tokens-lib]
  (-> tokens-lib
      (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :mobile) :name "Mobile"))
      (ctob/add-token (cthi/id :mobile)
                      (ctob/make-token :id (cthi/new-id! :red-mobile) :name "red" :type :color :value mobile-red))
      (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :desktop) :name "Desktop"))
      (ctob/add-token (cthi/id :desktop)
                      (ctob/make-token :id (cthi/new-id! :red-desktop) :name "red" :type :color :value desktop-red))))

(defn- fills
  [color]
  (cths/sample-fills-color :fill-color color))

(defn- library-and-file
  "The library shows `library-color` in its main child and changed after the
   last sync; the file, with both sets active, shows `copy-color` in the copy."
  [library-color copy-color]
  (let [library (-> (ctht/sample-file-with-tokens :file-id :library
                                                  :is-shared true
                                                  :lib-fn add-sets
                                                  :status-fn #(ctos/set-tokens-status % #{} #{(cthi/id :mobile)}))
                    (ctho/add-simple-component :c1 :main :main-child :child-params {:fills (fills copy-color)})
                    (cths/update-shape :main-child :applied-tokens {:fill "red"}))
        file    (-> (ctht/sample-file-with-tokens
                     :file-id :file1
                     :status-fn #(ctos/set-tokens-status % #{} #{(cthi/id :mobile) (cthi/id :desktop)}))
                    (ctf/update-file-data #(assoc % :tokens-source (:id library)))
                    (cthc/instantiate-component :c1 :copy :library library :children-labels [:copy-child]))]
    [(-> library
         (cths/update-shape :main-child :fills (fills library-color))
         (ctf/update-file-data
          #(assoc-in % [:components (cthi/id :c1) :modified-at] (js/Date. 2000)))
         (assoc :synced-at (js/Date. 1000) :modified-at (js/Date. 3000)))
     file]))

(defn- install!
  [library-color copy-color]
  (let [[library file] (library-and-file library-color copy-color)]
    (ftm/install! (-> (tm/make-situation file)
                      (tm/with-aux-files {(:id library) library})))
    library))

(defn- copy-fill
  []
  (-> (cths/get-shape (ftm/current-file) :copy-child) :fills first :fill-color))

(defn- main-fill
  []
  (-> (cths/get-shape (get-in @st/state [:files (cthi/id :library)]) :main-child) :fills first :fill-color))

(defn- undo-entries
  []
  (count (get-in @st/state [:workspace-undo :items])))

(defn- sync-dialog-shown?
  []
  (= :sync-dialog (:tag (:notification @st/state))))

(defn- sleep
  [ms]
  (js/Promise. (fn [resolve] (js/setTimeout resolve ms))))

(defn- with-server
  "Run `f`, that returns a promise, with every request answered."
  [f]
  (mock/with-mocks*
    {rp/cmd!  (mock/stub (fn [& _] (rx/of nil)))
     rx/timer mock/timer-mock}
    (await (f))))

(t/deftest ^:async a-theme-change-of-the-library-offers-no-update
  ;; https://github.com/penpot/penpot/issues/13654
  (install! mobile-red desktop-red)
  (st/emit! (dwl/notify-sync-file))
  (await (sleep 200))
  (t/is (not (sync-dialog-shown?))))

(t/deftest ^:async a-change-that-the-file-shows-offers-an-update
  (install! mobile-red "#123456")
  (t/is (= :settled (await (ftm/await-step [(dwl/notify-sync-file)] 1000 sync-dialog-shown?)))))

(t/deftest ^:async a-library-update-sets-the-values-of-the-file-at-once
  (await
   (with-server
     (^:async fn []
       (let [library (install! mobile-red "#123456")
             shown   (atom [])
             events  (atom #{})
             sub     (rx/sub! st/stream #(swap! events conj (ptk/type %)))
             before  (undo-entries)]
         (add-watch st/state ::shown (fn [_ _ _ _] (swap! shown conj (copy-fill))))
         (t/is (= :settled (await (ftm/await-step [(dwl/update-libraries (:id (ftm/current-file)) [(:id library)])]))))
         (remove-watch st/state ::shown)
         (rx/dispose! sub)
         (t/is (= desktop-red (copy-fill)))
         (t/is (not-any? #{mobile-red} @shown) "the copy never shows the value of the library")
         (t/is (not (contains? @events ::dwtp/propagate-workspace-tokens)))
         (t/is (= (inc before) (undo-entries)))
         (await (ftm/await-step [dwu/undo]))
         (t/is (= "#123456" (copy-fill))))))))

(t/deftest ^:async a-direct-sync-resolves-the-tokens-of-the-file
  (await
   (with-server
     (^:async fn []
       (let [library (install! mobile-red "#123456")]
         (t/is (= :settled (await (ftm/await-step [(dwl/sync-file (:id (ftm/current-file)) (:id library))]))))
         (t/is (= desktop-red (copy-fill))))))))

(t/deftest ^:async a-reset-sets-the-values-of-the-file
  (install! mobile-red desktop-red)
  (await (ftm/await-step [(ftm/fill-commit :copy-child override {})]))
  (t/is (= override (copy-fill)))
  (let [before (undo-entries)]
    (t/is (= :settled (await (ftm/await-step [(dwl/reset-components [(cthi/id :copy)])]))))
    (t/is (= desktop-red (copy-fill)))
    (t/is (= (inc before) (undo-entries)))
    (await (ftm/await-step [dwu/undo]))
    (t/is (= override (copy-fill)))))

(t/deftest ^:async an-update-of-the-library-main-is-one-undo-entry
  (await
   (with-server
     (^:async fn []
       (let [library (install! mobile-red desktop-red)]
         (await (ftm/await-step [(ftm/fill-commit :copy-child override {})]))
         (let [before (undo-entries)]
           (t/is (= :settled (await (ftm/await-step [(dwl/update-component-sync (cthi/id :copy) (:id library))]))))
           (t/is (= override (main-fill)))
           (t/is (= (inc before) (undo-entries)))
           (await (ftm/await-step [dwu/undo]))
           (t/is (= mobile-red (main-fill)))
           (t/is (= override (copy-fill)))))))))
