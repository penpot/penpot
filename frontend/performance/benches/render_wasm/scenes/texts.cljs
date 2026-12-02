;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.scenes.texts
  (:require
   [app.common.types.text :as txt]
   [benches.render-wasm.builder :as sb]
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.runtime.render :as render]))

(def ^:private base-view
  {:scale 1 :x 0 :y 0
   :viewport {:width 1024 :height 768 :dpr 1}})

(decl/defscene :texts
  {:description "Saved text in a fixed box"
   :params-schema [:map {:closed true}]}
  [params]
  (sb/scene {:seed (:seed params)
             :root {:x 0 :y 0 :width 1024 :height 768}}
            (sb/text :sample
                     {:x 32 :y 32 :width 960 :height 160
                      :grow-type :fixed
                      :content (txt/change-text nil
                                                "Saved text benchmark\nThe quick brown fox jumps."
                                                :font-size "48"
                                                :fills txt/default-text-fills)})))

(decl/defcase :texts/load
  {:description "Measures the first draw of the saved paragraphs."
   :params {} :view base-view :context :fresh
   :preparation {:render :none}}
  [rtx]
  (render/to-full* rtx))
