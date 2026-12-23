;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.viewer-lost-hover-test
  (:require
   [app.common.uuid :as uuid]
   [app.main.ui.viewer.lost-hover :as lost-hover]
   [cljs.test :as t :include-macros true]))

(def ^:private home-id (uuid/custom 1 1))
(def ^:private hover-id (uuid/custom 1 2))
(def ^:private card-id (uuid/custom 2 1))
(def ^:private hover-card-id (uuid/custom 2 2))

(defn- navigate
  [event-type destination]
  {:event-type event-type
   :action-type :navigate
   :destination destination})

(defn- make-objects
  [enter-event]
  {home-id       {:id home-id :type :frame :shapes [card-id]}
   card-id       {:id card-id :type :rect
                  :interactions [(navigate enter-event hover-id)]}
   hover-id      {:id hover-id :type :frame :shapes [hover-card-id]}
   hover-card-id {:id hover-card-id :type :rect
                  :interactions [(navigate :mouse-leave home-id)]}})

(t/deftest entering-with-the-mouse-is-a-hover
  (t/is (true? (lost-hover/hover-navigation? (make-objects :mouse-enter) home-id hover-id))))

(t/deftest a-click-is-not-a-hover
  (t/is (false? (lost-hover/hover-navigation? (make-objects :click) home-id hover-id))))

(t/deftest going-back-is-not-a-hover
  (t/is (false? (lost-hover/hover-navigation? (make-objects :mouse-enter) hover-id home-id))))

(t/deftest the-layers-that-go-back-are-found
  (t/is (= [hover-card-id] (lost-hover/get-leave-ids (make-objects :mouse-enter) hover-id)))
  (t/is (= [] (lost-hover/get-leave-ids (make-objects :mouse-enter) home-id))))
