;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-params-test
  (:require
   [app.render :as render]
   [cljs.test :as t :include-macros true]))

(def ^:private file-id "a2a0bcd2-8b64-80f6-8007-3fd6e2bdc8b1")
(def ^:private page-id "a2a0bcd2-8b64-80f6-8007-3fd6e2bdc8b2")
(def ^:private object-id "a2a0bcd2-8b64-80f6-8007-3fd6e2bdc8b3")

(defn- get-query-params
  "The params the render page reads from the given query string."
  [query]
  (#'render/parse-params #js {:href (str "http://localhost/render.html?" query)}))

(defn- get-objects-params
  [query]
  (#'render/coerce-render-objects-params (get-query-params query)))

(defn- get-components-params
  [query]
  (#'render/coerce-render-components-params (get-query-params query)))

(t/deftest objects-route-decodes-true-flags-from-the-query-string
  (let [params (get-objects-params
                (str "route=objects&file-id=" file-id "&page-id=" page-id
                     "&object-id=" object-id "&embed=true&skip-children=true"))]
    (t/is (true? (:embed params)))
    (t/is (true? (:skip-children params)))))

(t/deftest objects-route-decodes-false-flags-from-the-query-string
  (let [params (get-objects-params
                (str "route=objects&file-id=" file-id "&page-id=" page-id
                     "&object-id=" object-id "&embed=false&skip-children=false"))]
    (t/is (false? (:embed params)))
    (t/is (false? (:skip-children params)))))

(t/deftest components-route-decodes-embed-from-the-query-string
  (let [params (get-components-params
                (str "route=components&file-id=" file-id "&embed=true"))]
    (t/is (true? (:embed params)))))
