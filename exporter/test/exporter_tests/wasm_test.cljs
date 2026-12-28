;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at https://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns exporter-tests.wasm-test
  (:require
   ["node:fs" :as fs]
   [app.common.render-wasm.api.fonts :as font-api]
   [app.common.render-wasm.serializers :as sr]
   [app.common.render-wasm.text-content :as tc]
   [app.common.render-wasm.wasm :as wasm]
   [app.common.uuid :as uuid]
   [app.wasm :as wasm-io]
   [app.wasm.enums]
   [app.wasm.text :as text]
   [cljs.test :as t :include-macros true]
   [promesa.core :as p]))

(defn- text-module
  [events]
  (let [offset 64
        module #js {}]
    (doto module
      (unchecked-set "_alloc_bytes"
                     (fn [n]
                       (unchecked-set module "HEAPU8" (js/Uint8Array. (+ offset n)))
                       offset))
      (unchecked-set "_clear_shape_text" (fn [] (vswap! events conj :clear)))
      (unchecked-set "_set_shape_vertical_align"
                     (fn [alignment] (vswap! events conj [:align alignment])))
      (unchecked-set "_set_shape_text_content"
                     (fn []
                       (let [^js heap (unchecked-get module "HEAPU8")]
                         (vswap! events conj [:paragraph (vec (.subarray heap offset))]))))
      (unchecked-set "_update_shape_text_layout" (fn [] (vswap! events conj :layout))))))

(t/deftest saved-text-uploads-paragraphs-in-document-order
  (let [events    (volatile! [])
        module    (text-module events)
        text      {:type "paragraph"
                   :children [{:text "Café" :font-size "20"}
                              {:text ""}
                              {:text " menu" :fills [{:fill-color "#272727" :fill-opacity 1}]}]}
        blank     {:type "paragraph" :children [{:text ""}]}
        content   {:type "root"
                   :vertical-align :center
                   :children [{:type "paragraph-set"
                               :children [text {:type "paragraph" :children []} blank]}
                              {:type "paragraph-set"
                               :children [{:type "paragraph" :children [{:text "Ignored"}]}]}]}
        alignment (sr/translate-vertical-align :center)]
    (with-redefs [wasm/internal-module module]
      (tc/write-shape-text! (:children text) text "Café menu" {})
      (tc/write-shape-text! (:children blank) blank "" {})
      (let [[first-paragraph blank-paragraph] @events]
        (vreset! events [])
        (text/set-shape-text! content)
        (t/is (= [:clear [:align alignment] first-paragraph blank-paragraph :layout]
                 @events))))))

(t/deftest missing-text-content-keeps-the-exported-shape
  (let [events (volatile! [])]
    (with-redefs [wasm/internal-module (text-module events)]
      (text/set-shape-text! nil)
      (t/is (empty? @events)))))

(t/deftest supplied-font-registers-the-requested-face
  (t/async done
    (let [previous-module      wasm/internal-module
          previous-initialized wasm/context-initialized?]
      (-> (p/resolved nil)
          (p/then (fn [_] (wasm-io/init!)))
          (p/then
           (fn [_]
             (let [id    (uuid/get-u32 (uuid/next))
                   style (sr/translate-font-style "normal")
                   face  {:family-id id :weight 400 :style style}
                   bytes (fs/readFileSync "../frontend/resources/fonts/WorkSans-Regular.ttf")]
               (t/is (false? (font-api/registered? face)))
               (wasm-io/store-font! {:id id :weight 400 :style style} bytes)
               (t/is (true? (font-api/registered? face))))))
          (p/handle
           (fn [_ cause]
             (set! wasm/internal-module previous-module)
             (set! wasm/context-initialized? previous-initialized)
             (when cause
               (t/do-report {:type :error :message "Font registration failed" :actual cause}))
             (done)
             nil))))))
