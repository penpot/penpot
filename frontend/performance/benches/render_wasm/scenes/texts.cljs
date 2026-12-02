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
   [benches.render-wasm.font-fixtures :as fixtures]
   [benches.render-wasm.runtime.render :as render]
   [clojure.string :as str]))

(def ^:private base-view
  {:scale 1 :x 0 :y 0
   :viewport {:width 1024 :height 768 :dpr 1}})

(def ^:private work-sans
  {:file "WorkSans-Regular.ttf"
   :family-id #uuid "852b51d2-8ea2-4719-8aa1-e75eb687c70b"
   :weight 400 :style :normal})

(defn- get-content
  [{:keys [file family-id weight style] :as fixture}]
  (let [attrs (cond-> {:font-size "48" :fills txt/default-text-fills}
                fixture
                (assoc :font-id (str "custom-" family-id)
                       :font-family (str/replace file #"\.ttf$" "")
                       :font-weight (str weight)
                       :font-style (name style)))]
    (txt/change-text nil "Saved text benchmark\nThe quick brown fox jumps." attrs)))

(decl/defscene :texts
  {:description "Saved text in a fixed box"
   :params-schema [:map {:closed true}
                   [:font-fixtures {:optional true} fixtures/schema:fixtures]]}
  [params]
  (sb/scene {:seed (:seed params)
             :root {:x 0 :y 0 :width 1024 :height 768}}
            (sb/text :sample
                     {:x 32 :y 32 :width 960 :height 160
                      :grow-type :fixed
                      :content (get-content (first (:font-fixtures params)))})))

(decl/defcase :texts/load
  {:description "Measures the first draw of the saved paragraphs."
   :params {} :view base-view :context :fresh
   :preparation {:render :none}}
  [rtx]
  (render/to-full* rtx))

(decl/defcase :texts/register-font
  {:description "Measures the first draw after registering the Work Sans font fixture."
   :params {:font-fixtures [work-sans]} :view base-view :context :fresh
   :preparation {:render :none}}
  [rtx]
  (render/to-full* rtx))
