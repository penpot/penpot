;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.shape.text
  (:require
   [app.common.schema :as sm]
   [app.common.types.fills :refer [schema:fills]]
   [app.common.types.text.cjk-layout :as cjk]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SCHEMA
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def node-types #{"root" "paragraph-set" "paragraph"})

;; Values of a CJK layout enum attr; paragraphs set the orientation
;; of the whole shape and spans carry a copy.
(defn- schema:cjk-enum
  [attr]
  (into [:enum] (get cjk/enum-values attr)))

;; BCP 47 shaped language tag of a paragraph, as the HTML `lang` attribute.
(def schema:text-language
  [:re {:gen/elements ["ja" "zh-Hans" "zh-Hant-TW" "ko" "en-GB"]}
   #"^(?:[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8})*|[xXiI](?:-[A-Za-z0-9]{1,8})+)$"])

(def schema:content
  [:map
   [:type [:= "root"]]
   [:key {:optional true} :string]
   [:line-adjustment {:optional true} (schema:cjk-enum :line-adjustment)]
   [:children
    [:vector {:min 1 :gen/max 2 :gen/min 1}
     [:map
      [:type [:= "paragraph-set"]]
      [:key {:optional true} :string]
      [:children
       [:vector {:min 1 :gen/max 2 :gen/min 1}
        [:map
         [:type [:= "paragraph"]]
         [:key {:optional true} :string]
         [:fills {:optional true}
          [:maybe schema:fills]]
         [:font-family {:optional true} ::sm/text]
         [:font-size {:optional true} ::sm/text]
         [:font-style {:optional true} ::sm/text]
         [:font-weight {:optional true} ::sm/text]
         [:direction {:optional true} ::sm/text]
         ;; Paragraph language selects typography; it never follows the UI locale.
         [:text-language {:optional true} schema:text-language]
         ;; Word mode keeps punctuation rules; retain the old POC value on reload.
         [:korean-wrap {:optional true} (schema:cjk-enum :korean-wrap)]
         [:writing-mode {:optional true} (schema:cjk-enum :writing-mode)]
         [:text-orientation {:optional true} (schema:cjk-enum :text-orientation)]
         [:text-decoration {:optional true} ::sm/text]
         [:text-transform {:optional true} ::sm/text]
         [:typography-ref-id {:optional true} [:maybe ::sm/uuid]]
         [:typography-ref-file {:optional true} [:maybe ::sm/uuid]]
         [:children
          [:vector {:min 1 :gen/max 2 :gen/min 1}
           [:map
            [:text :string]
            [:key {:optional true} :string]
            [:fills {:optional true}
             [:maybe schema:fills]]
            [:font-family {:optional true} ::sm/text]
            [:font-size {:optional true} ::sm/text]
            [:font-style {:optional true} ::sm/text]
            [:font-weight {:optional true} ::sm/text]
            [:direction {:optional true} ::sm/text]
            [:text-combine-upright {:optional true} (schema:cjk-enum :text-combine-upright)]
            [:text-emphasis {:optional true} (schema:cjk-enum :text-emphasis)]
            [:text-emphasis-position {:optional true} (schema:cjk-enum :text-emphasis-position)]
            [:text-underline-position {:optional true} (schema:cjk-enum :text-underline-position)]
            [:ruby {:optional true} :string]
            [:ruby-group {:optional true} :string]
            [:ruby-hidden {:optional true} :boolean]
            [:ruby-zhuyin {:optional true} :boolean]
            [:ruby-size {:optional true} (schema:cjk-enum :ruby-size)]
            [:ruby-size-percent {:optional true} ::sm/safe-number]
            [:ruby-letter-spacing {:optional true} ::sm/safe-number]
            [:ruby-offset {:optional true} ::sm/safe-number]
            [:ruby-align {:optional true} (schema:cjk-enum :ruby-align)]
            [:ruby-overhang {:optional true} (schema:cjk-enum :ruby-overhang)]
            [:ruby-side {:optional true} (schema:cjk-enum :ruby-side)]
            [:warichu {:optional true} (schema:cjk-enum :warichu)]
            [:font-features {:optional true} (schema:cjk-enum :font-features)]
            [:annotation-clearance {:optional true} (schema:cjk-enum :annotation-clearance)]
            [:text-orientation {:optional true} (schema:cjk-enum :text-orientation)]
            [:text-decoration {:optional true} ::sm/text]
            [:text-transform {:optional true} ::sm/text]
            [:typography-ref-id {:optional true} [:maybe ::sm/uuid]]
            [:typography-ref-file {:optional true} [:maybe ::sm/uuid]]]]]]]]]]]])

(def valid-content?
  (sm/lazy-validator schema:content))

(def schema:position-data
  [:vector {:min 0 :gen/max 2}
   [:map
    [:x ::sm/safe-number]
    [:y ::sm/safe-number]
    [:width ::sm/safe-number]
    [:height ::sm/safe-number]
    [:fills schema:fills]
    [:font-family {:optional true} ::sm/text]
    [:font-size {:optional true} ::sm/text]
    [:font-style {:optional true} ::sm/text]
    [:font-weight {:optional true} ::sm/text]
    [:rtl {:optional true} :boolean]
    [:writing-mode {:optional true} ::sm/text]
    [:text-orientation {:optional true} ::sm/text]
    [:text-combine-upright {:optional true} ::sm/text]
    [:emphasis-mark {:optional true} :boolean]
    [:zhuyin-glyph {:optional true} :boolean]
    [:ruby {:optional true} :string]
    ;; A horizontal reading over several strips of its base spans them all.
    [:ruby-x {:optional true} ::sm/safe-number]
    [:ruby-width {:optional true} ::sm/safe-number]
    [:ruby-size {:optional true} ::sm/text]
    [:ruby-size-percent {:optional true} ::sm/safe-number]
    [:ruby-letter-spacing {:optional true} ::sm/safe-number]
    [:ruby-offset {:optional true} ::sm/safe-number]
    [:ruby-align {:optional true} ::sm/text]
    [:ruby-overhang {:optional true} ::sm/text]
    [:ruby-side {:optional true} ::sm/text]
    [:warichu {:optional true} ::sm/text]
    [:font-features {:optional true} ::sm/text]
    [:text {:optional true} :string]
    [:text-decoration {:optional true} ::sm/text]
    [:text-transform {:optional true} ::sm/text]]])
