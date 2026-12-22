;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.worker.thumbnails-test
  "The file thumbnails show the page set to the values of its tokens."
  (:require
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.worker.thumbnails :as wth]
   [cljs.test :as t :include-macros true]))

(defn- thumbnail-data
  [page-attrs]
  {:page (merge (cthf/current-page (cthf/sample-file :file)) page-attrs)})

(t/deftest the-thumbnail-takes-the-background-of-its-token
  (let [data (thumbnail-data {:background "#ff0000" :background-token "canvas.bg"})
        data' (wth/correct-page data {"canvas.bg" {:name "canvas.bg" :resolved-value "#00ff00"}})]
    (t/is (= "#00ff00" (get-in data' [:page :background])))))

(t/deftest the-thumbnail-keeps-the-background-when-its-token-does-not-resolve
  (let [data (thumbnail-data {:background "#ff0000" :background-token "canvas.bg"})]
    (t/is (= "#ff0000" (get-in (wth/correct-page data {}) [:page :background])))))

(t/deftest the-thumbnail-keeps-the-background-without-token
  (let [data (thumbnail-data {:background "#ff0000"})]
    (t/is (= "#ff0000" (get-in (wth/correct-page data {"canvas.bg" {:name "canvas.bg" :resolved-value "#00ff00"}})
                               [:page :background])))))

(t/deftest the-thumbnail-keeps-the-position-data-its-texts-lose
  (cthi/reset-idmap!)
  (let [data    [{:x 0 :y 19 :width 42 :height 19 :text "Hello"}]
        file    (-> (cthf/sample-file :file)
                    (ctho/add-text :text "Hello" :text-params {:position-data data})
                    (cths/update-shape :text :applied-tokens {:font-size "size"})
                    (cths/update-shape :text :token-values {:font-size 16}))
        text-id (cthi/id :text)
        data'   (wth/correct-page {:page (cthf/current-page file)}
                                  {"size" {:name "size" :resolved-value 32}})]
    (t/is (nil? (get-in data' [:page :objects text-id :position-data])))
    (t/is (= {text-id data} (:stale-position-data data')))))
