;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dashboard-deleted-test
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.modal :as modal]
   [app.main.store :as st]
   [app.main.ui.dashboard.deleted :as deleted]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- with-old-french-catalog
  [test-fn]
  (let [original (unchecked-get globals/global "penpotTranslations")]
    (try
      (unchecked-set
       globals/global "penpotTranslations"
       #js {:fr #js {"dashboard.restore-project-confirmation.description"
                     "Vous allez restaurer le projet %s et tous les fichiers qu'il contient."
                     "dashboard.restore-all-confirmation.description"
                     "Vous allez restaurer tous vos projets et fichiers. Cela peut prendre un certain temps."}
            :en #js {"dashboard.restore-project-confirmation.description-with-independent-deletions"
                     "You're going to restore the project %s. Files with their own deletion date may stay in the trash."
                     "dashboard.restore-all-confirmation.description-with-selection"
                     "Selected files: %s. Files with their own deletion date may stay in the trash. This may take a while."}})
      (binding [i18n/*current-locale* "fr"]
        (test-fn))
      (finally
        (unchecked-set globals/global "penpotTranslations" original)))))

(t/use-fixtures :each with-old-french-catalog)

(defn- capture-events
  [callback]
  (let [events (atom [])]
    (with-redefs [st/emit! (mock/stub (fn [event]
                                        (swap! events conj event)
                                        nil))]
      (callback))
    @events))

(defn- get-confirmation-message
  [events]
  (t/is (= [::modal/show-modal] (mapv ptk/type events)))
  (some-> (first events) (ptk/update {}) (get-in [::modal/modal :props :message])))

(t/deftest restore-project-falls-back-to-english-with-the-project-name
  (let [project {:id (uuid/next) :name "Atlas Archive"}
        events  (capture-events #(#'deleted/on-restore-project project))]
    (t/is (= "You're going to restore the project Atlas Archive. Files with their own deletion date may stay in the trash."
             (get-confirmation-message events)))))

(t/deftest restore-all-falls-back-to-english-with-one-selected-file
  (let [deleted-map {(uuid/next) {}}
        events      (capture-events #(#'deleted/on-restore-all (uuid/next) deleted-map))]
    (t/is (= "Selected files: 1. Files with their own deletion date may stay in the trash. This may take a while."
             (get-confirmation-message events)))))

(t/deftest restore-all-counts-all-selected-files-in-the-english-fallback
  (let [deleted-map (zipmap (repeatedly 3 uuid/next) (repeat {}))
        events      (capture-events #(#'deleted/on-restore-all (uuid/next) deleted-map))]
    (t/is (= "Selected files: 3. Files with their own deletion date may stay in the trash. This may take a while."
             (get-confirmation-message events)))))

(t/deftest restore-all-does-not-confirm-an-empty-selection
  (t/is (empty? (capture-events #(#'deleted/on-restore-all (uuid/next) {})))))
