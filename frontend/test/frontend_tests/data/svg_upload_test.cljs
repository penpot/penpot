;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.svg-upload-test
  "Tests for the media upload triggered from an SVG import."
  (:require
   [app.common.transit :as tr]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.media :as media]
   [app.main.data.workspace.svg-upload :as svg]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as a]
   [frontend-tests.helpers.http :as http]
   [frontend-tests.helpers.mock :as mock]))

(defn- image-node
  [href]
  {:tag :image
   :attrs {:href href :width "10" :height "20"}
   :content []})

(t/deftest upload-images-drops-svg-only-attrs
  (t/testing "media upload params do not carry svg-only attrs"
    (t/async done
      (let [file-id (uuid/next)
            bodies  (atom [])

            fetch-mock
            (fn [url opts]
              (swap! bodies conj {:cmd  (http/url->cmd url)
                                  :body (.-body opts)})
              (js/Promise.resolve
               (http/make-transit-response
                {:id      (uuid/next)
                 :file-id file-id
                 :name    "pic"
                 :mtype   "image/png"
                 :width   10
                 :height  20})))

            orig     (http/install-fetch-mock! fetch-mock)
            svg-data {:tag :svg
                      :attrs {}
                      :content [(image-node "https://example.com/pic.png")]}]

        (->> (svg/upload-images svg-data file-id)
             (rx/subs!
              (fn [_] nil)
              (fn [err]
                (http/restore-fetch! orig)
                (t/is false (str "unexpected error: " (ex-message err)))
                (done))
              (fn []
                (http/restore-fetch! orig)
                (let [{:keys [cmd body]} (first @bodies)
                      params (tr/decode-str body)]
                  (t/is (= :create-file-media-object-from-url cmd))
                  (t/is (= "https://example.com/pic.png" (:url params)))
                  (t/is (not (contains? params :href)))
                  (t/is (not (contains? params :width)))
                  (t/is (not (contains? params :height))))
                (done))))))))

(t/deftest ^:async malformed-svg-image-url-is-not-uploaded
  (let [requests (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! requests conj [cmd params])
                             (rx/of :uploaded)))}
       (let [href "https://tile.openstreetmap.org/17/76512 / 36485.png"
             result (atom nil)
             data {:tag :svg :attrs {} :content [(image-node href)]}
             stream (svg/upload-images data (uuid/next))]
         (await (a/observe stream :on-next #(reset! result %)))
         (t/is (= {} @result))
         (t/is (empty? @requests)))))))

(t/deftest ^:async malformed-plugin-media-url-rejects
  (let [requests (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! requests conj [cmd params])
                             (rx/of :uploaded)))}
       (let [error (atom nil)
             stream (media/upload-media-url "image" (uuid/next)
                                            "https://tile.openstreetmap.org/17/76512 / 36485.png")]
         (await (a/observe stream :on-error #(reset! error %)))
         (t/is (= :invalid-url (:code (ex-data @error))))
         (t/is (empty? @requests)))))))

(t/deftest encoded-media-url-is-valid
  (t/is (svg/valid-media-url? "https://example.com/a%20b.png?x=1&y=2")))

(t/deftest invalid-percent-escape-is-rejected
  (t/is (not (svg/valid-media-url? "https://example.com/a%2.png"))))

(t/deftest invalid-host-is-rejected
  (t/is (not (svg/valid-media-url? "https://[invalid]/image.png"))))

(t/deftest non-http-media-url-is-rejected
  (t/is (not (svg/valid-media-url? "file:///tmp/image.png"))))

(t/deftest incomplete-http-url-is-rejected
  (t/is (not (svg/valid-media-url? "https:example.com/image.png"))))
