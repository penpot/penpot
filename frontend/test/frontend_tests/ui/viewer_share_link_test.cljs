;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.viewer-share-link-test
  (:require
   [app.common.uri :as u]
   [app.main.ui.viewer.share-link :as share-link]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]))

(def ^:private link->url @#'share-link/link->url)

(def ^:private route-params
  {:screen "viewer"
   :file-id "file-1"
   :page-id "page-1"
   :frame-id "frame-1"
   :index "0"})

(def ^:private expected-params
  {:screen "viewer"
   :file-id "file-1"
   :page-id "page-1"
   :frame-id "frame-1"
   :index "0"
   :share-id "share-1"})

(def ^:private share-link-data
  {:id "share-1"
   :pages #{"page-1"}})

(t/deftest link->url-leads-with-section-and-keeps-params
  (let [route {:query-params (assoc route-params
                                    :section "interactions"
                                    :custom "keep-me")}
        url   (link->url #{:viewer} route ["page-1"] nil share-link-data)
        query (u/query-string->map (:query (u/uri url)))]
    (t/is (not (str/includes? url "&sect")))
    (t/is (= (assoc expected-params
                    :section "interactions"
                    :custom "keep-me")
             query))))

(t/deftest link->url-builds-viewer-url-without-section
  (let [route {:query-params route-params}
        url   (link->url #{:viewer} route ["page-1"] :fit share-link-data)
        query (u/query-string->map (:query (u/uri url)))]
    (t/is (not (str/includes? url "&sect")))
    (t/is (= (assoc expected-params :zoom "fit")
             query))))
