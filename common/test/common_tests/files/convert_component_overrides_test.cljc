;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files.convert-component-overrides-test
  "The conversion of the overrides of older files runs again on a file already
  converted, which an older version may have edited meanwhile."
  (:require
   [app.common.files.comp-processors :as cfcp]
   [app.common.files.migrations :as fmg]
   [app.common.files.validate :as cfv]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.test-helpers.texts :as thtx]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(def ^:private bold-red
  (thtx/content [[["Price: " {:color :red}] ["$10" {:weight 700 :color :red}]]]))

(defn- setup-swaps
  "Two copies of a card with a star; the star of `:copy` is swapped for a
  heart in the current form."
  []
  (-> (thf/sample-file :file1)
      (tho/add-simple-component :star :star-main :star-rect)
      (tho/add-simple-component :heart :heart-main :heart-rect)
      (tho/add-frame :card-main)
      (thc/instantiate-component :star :card-star :parent-label :card-main)
      (thc/make-component :card :card-main)
      (thc/instantiate-component :card :copy :children-labels [:copy-star])
      (thc/instantiate-component :card :other-copy :children-labels [:other-star])
      (tho/swap-component-in-shape :copy-star :heart)))

(defn- setup-text
  "A text component with a red copy that holds the touched groups `touched`."
  [touched]
  (-> (thf/sample-file :file1)
      (thtx/add-text-component-with-copy [[["Price: "] ["$10" {:weight 700}]]])
      (ths/update-shape :copy-child :content bold-red)
      (ths/update-shape :copy-child :touched touched)))

(defn- setup-flip
  "A component whose main is flipped, with a copy that holds the touched
  groups `touched` and has not taken the flip."
  [touched]
  (-> (thf/sample-file :file1)
      (tho/add-simple-component-with-copy :component1 :main-root :main-child :copy-root)
      (ths/update-shape :main-root :flip-x true)
      (ths/update-shape :copy-root :touched touched)))

(defn- run-again
  "Migrates the file as one that never ran the conversion."
  [file]
  (-> file
      (assoc :migrations (disj fmg/available-migrations "0045-convert-component-overrides"))
      (fmg/migrate-file (delay {}))))

(defn- objects
  [file]
  (:objects (thf/current-page file)))

(defn- override
  [file label]
  (select-keys (ths/get-shape file label) [:shape-ref :touched]))

(t/deftest a-converted-swap-stays-as-it-is
  (let [file (setup-swaps)]
    (t/is (= (objects file) (objects (run-again file))))))

(t/deftest a-converted-text-override-stays-as-it-is
  (let [file (setup-text #{:content-group :text-content-fills})]
    (t/is (= (objects file) (objects (run-again file))))))

(t/deftest a-converted-flip-stays-as-it-is
  (let [file (setup-flip #{:geometry-group :flip-group})]
    (t/is (= (objects file) (objects (run-again file))))))

(t/deftest a-swap-made-by-an-older-version-is-converted
  (let [file  (-> (setup-swaps)
                  (tho/swap-component-in-shape :other-star :heart :as-slot? true))
        file' (run-again file)]
    (t/is (= {:shape-ref (thi/id :card-star) :touched #{:swap-group}}
             (override file' :other-star)))
    (t/is (= (override file :copy-star) (override file' :copy-star)))
    (t/is (empty? (cfv/validate-file file' {})))))

(t/deftest a-style-edited-by-an-older-version-joins-the-converted-ones
  (let [file (-> (setup-text #{:content-group :text-content-text :text-content-attribute})
                 (ths/update-shape :copy-child :content
                                   (thtx/content [[["Cost: " {:color :red}] ["$10" {:weight 700 :color :red}]]])))]
    (t/is (= #{:content-group :text-content-text :text-content-fills}
             (:touched (ths/get-shape (run-again file) :copy-child))))))

;; The data of a copy not synced with its flipped main is that of a copy an
;; older version flipped, so it keeps the flips it shows.
(t/deftest a-copy-behind-its-flipped-main-keeps-the-flips-it-shows
  (let [file (run-again (setup-flip #{:geometry-group}))]
    (t/is (= #{:geometry-group :flip-group}
             (:touched (ths/get-shape file :copy-root))))
    (t/is (not (:flip-x (ths/get-shape file :copy-root))))))

(t/deftest the-migration-and-the-later-pass-run-the-same-conversion
  (let [file (-> (setup-swaps)
                 (tho/swap-component-in-shape :other-star :heart :as-slot? true))]
    (t/is (= (objects (run-again file))
             (objects (update file :data cfcp/convert-component-overrides {}))))))
