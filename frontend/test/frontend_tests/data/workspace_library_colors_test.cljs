;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-library-colors-test
  "A color picked from a library swatch carries the reference to that
  swatch (`:ref-id`, `:ref-file`). Saving it as a library color must drop
  the reference: a library color is the swatch itself."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.event :as ev]
   [app.main.data.workspace.libraries :as dwl]
   [cljs.test :as t :include-macros true]))

(defn- picked-swatch
  []
  {:color "#f3f4f6" :opacity 1 :ref-id (uuid/next) :ref-file (uuid/next)})

(t/deftest adding-a-picked-swatch-drops-its-reference
  (let [color (ev/-data (dwl/add-color (picked-swatch)))]
    (t/is (= "#f3f4f6" (:color color)))
    (t/is (not (contains? color :ref-id)))
    (t/is (not (contains? color :ref-file)))))

(t/deftest updating-with-a-picked-swatch-does-not-throw
  (let [color (assoc (picked-swatch) :id (uuid/next) :name "Brand / Line")]
    (t/is (some? (dwl/update-color color (uuid/next))))
    (t/is (some? (dwl/update-color-data color (uuid/next))))))
