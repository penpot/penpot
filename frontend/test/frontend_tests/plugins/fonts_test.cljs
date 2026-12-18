;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.plugins.fonts-test
  (:require
   [app.main.fonts :as fonts]
   [app.plugins.fonts :as plugins.fonts]
   [app.util.object :as obj]
   [cljs.test :as t :include-macros true]))

(def ^:private plugin-id "00000000-0000-0000-0000-000000000000")

(defn- font
  [id name]
  {:id id
   :family name
   :name name
   :variants [{:id "regular" :name "regular" :weight "400" :style "normal"}]})

;; Regression coverage for issue #13739.
;;
;; The catalog has longer names that contain shorter ones. An array map keeps
;; this order, so the longer name comes first and a first partial match picks
;; it, as it did for "Inter" on design.penpot.app.
(def ^:private catalog
  (array-map
   "gfont-inter-tight" (font "gfont-inter-tight" "Inter Tight")
   "gfont-inter"       (font "gfont-inter" "Inter")
   "gfont-roboto-mono" (font "gfont-roboto-mono" "Roboto Mono")))

(defn- found-name
  "The name of the font a lookup of the fonts subcontext returns, or nil."
  [lookup value]
  (with-redefs [fonts/fontsdb (atom catalog)]
    (some-> (obj/get (plugins.fonts/fonts-subcontext plugin-id) lookup)
            (.call nil value)
            (obj/get "name"))))

(t/deftest find-by-name-prefers-the-exact-name
  (t/is (= "Inter" (found-name "findByName" "Inter")))
  (t/is (= "Inter" (found-name "findByName" "inter")))
  (t/is (= "Inter" (found-name "findById" "gfont-inter"))))

(t/deftest find-by-name-falls-back-to-a-partial-match
  (t/is (= "Inter Tight" (found-name "findByName" "Tight")))
  (t/is (= "Roboto Mono" (found-name "findByName" "Roboto")))
  (t/is (= "Roboto Mono" (found-name "findById" "roboto")))
  (t/is (nil? (found-name "findByName" "No Such Font"))))
