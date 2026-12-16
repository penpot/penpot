;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.kitchen-media-refs-test
  (:require
   [app.common.data :as d]
   [app.common.files.helpers :as cfh]
   [app.common.kitchen.open :as open]
   [app.common.test-helpers.ids-map :as thi]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(def ^:private contributions
  (open/get-contributions
   [{:experiment :motion
     :data {:media-refs
            {:exp.motion/audio-clips
             {:collect (fn [data]
                         (for [page (vals (:pages-index data))
                               clip (vals (:exp.motion/clips page))]
                           (:audio-id clip)))
              :relink  (fn [data lookup-index]
                         (update data :pages-index d/update-vals
                                 (fn [page]
                                   (d/update-when page :exp.motion/clips d/update-vals
                                                  #(update % :audio-id lookup-index)))))}}}}]))

(def ^:private media-refs (open/get-media-refs contributions))

(defn- sample-data
  []
  {:pages-index {(thi/new-id! :page)
                 {:id (thi/id :page)
                  :objects {}
                  :exp.motion/clips {(thi/new-id! :clip) {:audio-id (thi/new-id! :sound)}}}}
   :media {(thi/new-id! :image) {:id (thi/id :image)}}})

;; Scenario: a page's experiment data plays an uploaded sound.
;; Proves: the file uses the sound, as it uses core's media, so export
;; carries it and the garbage collector keeps it.
(t/deftest used-media-includes-experiment-references
  (let [collect (open/extend-collect-used-media cfh/collect-used-media media-refs)
        data    (sample-data)]
    (t/is (= #{(thi/id :image) (thi/id :sound)} (collect data)))
    (t/is (= #{(thi/id :image)} (cfh/collect-used-media data)))))

;; Scenario: an import gives the media objects new ids.
;; Proves: the experiment's references follow them, as core's do, and
;; a single shape is left to core.
(t/deftest relinking-reaches-experiment-references
  (let [relink  (open/extend-relink-refs cfh/relink-refs media-refs)
        data    (sample-data)
        new-id  (thi/new-id! :new-sound)
        lookup  #(if (= % (thi/id :sound)) new-id %)
        data    (relink data lookup)]
    (t/is (= new-id (get-in data [:pages-index (thi/id :page) :exp.motion/clips (thi/id :clip) :audio-id])))
    (t/is (= {:type :image :metadata {:id new-id}}
             (relink {:type :image :metadata {:id (thi/id :sound)}} lookup)))))
