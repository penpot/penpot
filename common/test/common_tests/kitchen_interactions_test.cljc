;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.kitchen-interactions-test
  (:require
   [app.common.kitchen.open :as open]
   [app.common.schema :as sm]
   [app.common.types.shape.interactions :as ctsi]
   [clojure.test :as t]))

(def ^:private contributions
  (open/get-contributions
   [{:experiment :motion
     :data {:interaction-actions
            {:exp.motion/play-to-marker
             {:schema [:map [:marker-id {:optional true} :uuid]
                       [:marker-step {:optional true} [:enum :next :previous]]]
              :init (fn [interaction]
                      (cond-> interaction
                        (nil? (:marker-id interaction))
                        (assoc :marker-step (get interaction :marker-step :next))))}
             :exp.motion/wobble {:animation? true}}
            :interaction-animations
            {:exp.motion/flip {:schema [:map [:duration :int] [:easing :keyword]]
                               :defaults {:duration 300 :easing :linear}
                               :actions #{:navigate}}}}}]))

(def ^:private actions (open/get-interaction-actions contributions))
(def ^:private animations (open/get-interaction-animations contributions))

(def ^:private interaction-schema
  (open/extend-interaction-schema ctsi/schema:interaction ctsi/event-types actions))

(def ^:private animation-schema
  (open/extend-animation-schema ctsi/schema:animation animations))

;; Scenario: an experiment adds a prototype action and an animation.
;; Proves: core's sets and schemas accept them, with the type entries
;; Kitchen adds, and core's own interactions stay valid.
(t/deftest sets-and-schemas-gain-the-experiment-types
  (t/is (contains? (open/extend-action-types ctsi/action-types actions) :exp.motion/play-to-marker))
  (t/is (contains? (open/extend-animation-types ctsi/animation-types animations) :exp.motion/flip))
  (t/is (sm/validate interaction-schema {:action-type :exp.motion/play-to-marker
                                         :event-type :click
                                         :marker-step :next}))
  (t/is (not (sm/validate interaction-schema {:action-type :exp.motion/play-to-marker
                                              :event-type :click
                                              :marker-step :sideways})))
  (t/is (not (sm/validate interaction-schema {:action-type :exp.motion/play-to-marker
                                              :event-type :wink})))
  (t/is (sm/validate interaction-schema {:action-type :navigate :event-type :click}))
  (t/is (sm/validate animation-schema {:animation-type :exp.motion/flip :duration 200 :easing :ease}))
  (t/is (not (sm/validate animation-schema {:animation-type :exp.motion/flip :duration "fast" :easing :ease})))
  (t/is (sm/validate animation-schema {:animation-type :push :duration 300 :easing :linear :direction :left})))

(t/deftest an-interaction-switches-to-an-experiment-action
  (let [allowed?   (open/extend-allowed-animation ctsi/allowed-animation? animations)
        set-action (open/extend-set-action-type (fn [_ _] :core) allowed? actions)
        navigate   {:action-type :navigate :event-type :click
                    :animation {:animation-type :dissolve :duration 300 :easing :linear}}]
    (t/is (= {:action-type :exp.motion/play-to-marker :event-type :click :marker-step :next}
             (set-action navigate :exp.motion/play-to-marker)))
    (t/is (= (:animation navigate) (:animation (set-action navigate :exp.motion/wobble))))
    (t/is (= :core (set-action navigate :open-url)))))

(t/deftest experiment-animations-are-allowed-where-they-say
  (let [allowed? (open/extend-allowed-animation ctsi/allowed-animation? animations)
        has?     (open/extend-has-animation ctsi/has-animation? actions)]
    (t/is (allowed? :navigate :exp.motion/flip))
    (t/is (not (allowed? :open-overlay :exp.motion/flip)))
    (t/is (not (allowed? :open-overlay :push)))
    (t/is (allowed? :open-overlay :dissolve))
    (t/is (has? {:action-type :exp.motion/wobble}))
    (t/is (not (has? {:action-type :exp.motion/play-to-marker})))
    (t/is (has? {:action-type :navigate}))))

(t/deftest an-animation-switches-to-an-experiment-type-with-its-defaults
  (let [set-animation (open/extend-set-animation-type (fn [_ _] :core) animations)
        navigate      {:action-type :navigate :event-type :click
                       :animation {:animation-type :dissolve :duration 500 :easing :ease}}]
    (t/is (= {:animation-type :exp.motion/flip :duration 500 :easing :ease}
             (:animation (set-animation navigate :exp.motion/flip))))
    (t/is (= {:animation-type :exp.motion/flip :duration 300 :easing :linear}
             (:animation (set-animation (dissoc navigate :animation) :exp.motion/flip))))
    (t/is (= :core (set-animation navigate :slide)))))
