;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files.fonts-test
  (:require
   [app.common.files.fonts :as cff]
   [clojure.test :as t]))

(defn- font
  [family & variants]
  {:family family
   :variants (mapv (fn [[weight style]]
                     {:id (str style "-" weight) :weight weight :style style})
                   variants)})

(def ^:private team-fonts
  {"custom-team" (font "Marianne" ["400" "normal"])})

(defn- text-content
  ([font-id font-family]
   (text-content font-id font-family {}))
  ([font-id font-family attrs]
   (let [attrs (merge {:font-id font-id :font-family font-family} attrs)]
     {:type "root"
      :children [{:type "paragraph-set"
                  :children [(merge {:type "paragraph"
                                     :children [(merge {:text "hello"} attrs)]}
                                    attrs)]}]})))

(defn- file-data
  ([font-id font-family]
   (file-data font-id font-family {}))
  ([font-id font-family attrs]
   {:pages-index {:page1 {:objects {:text1 {:type :text
                                            :content (text-content font-id font-family attrs)}
                                    :rect1 {:type :rect}}}}
    :components {:deleted1 {:objects {:text2 {:type :text
                                              :content (text-content font-id font-family attrs)}}}
                 :component1 {:name "no objects"}}
    :typographies {:typography1 (merge {:font-id font-id :font-family font-family} attrs)}}))

(def ^:private regular
  {:font-variant-id "normal-400"})

(t/deftest relinks-missing-fonts-by-family
  (t/is (= (file-data "custom-team" "Marianne" regular)
           (cff/relink-fonts (file-data "custom-other" "Marianne") team-fonts))))

(t/deftest relinks-whatever-the-case-of-the-family
  (t/is (= (file-data "custom-team" "Marianne" regular)
           (cff/relink-fonts (file-data "custom-other" " marianne") team-fonts))))

(t/deftest relinks-texts-without-font-id
  (t/is (= (file-data "custom-team" "Marianne" regular)
           (cff/relink-fonts (file-data "" "Marianne") team-fonts))))

(t/deftest relinks-to-the-variant-of-the-font
  (let [fonts {"custom-team" (font "Marianne" ["400" "normal"] ["700" "italic"])}
        bold  {:font-variant-id "italic-700" :font-weight "700" :font-style "italic"}]
    (t/is (= (file-data "custom-team" "Marianne" bold)
             (cff/relink-fonts (file-data "custom-other" "Marianne" (assoc bold :font-variant-id "x"))
                               fonts)))))

(t/deftest keeps-missing-a-variant-the-team-does-not-have
  (let [data (file-data "custom-other" "Marianne" {:font-variant-id "normal-700" :font-weight "700"})]
    (t/is (= data (cff/relink-fonts data team-fonts)))))

(t/deftest keeps-fonts-of-the-team
  (let [fonts (assoc team-fonts "custom-a" (font "Marianne" ["400" "normal"]))
        data  (file-data "custom-team" "Marianne")]
    (t/is (= data (cff/relink-fonts data fonts)))))

(t/deftest keeps-fonts-of-other-providers
  (let [data (file-data "gfont-marianne" "Marianne")]
    (t/is (= data (cff/relink-fonts data team-fonts)))))

(t/deftest relinks-unknown-fonts-of-other-providers-when-asked
  (t/is (= (file-data "custom-team" "Marianne" regular)
           (cff/relink-fonts (file-data "gfont-marianne" "Marianne") team-fonts
                             :known-font? #{"custom-team"}))))

(t/deftest keeps-missing-fonts-of-an-unknown-family
  (let [data (file-data "custom-other" "Spectral")]
    (t/is (= data (cff/relink-fonts data team-fonts)))))

(t/deftest keeps-everything-when-the-team-has-no-font
  (let [data (file-data "custom-other" "Marianne")]
    (t/is (= data (cff/relink-fonts data {})))))

(t/deftest chooses-the-same-font-when-several-share-the-family
  (t/is (= (file-data "custom-a" "Marianne" regular)
           (cff/relink-fonts (file-data "custom-other" "Marianne")
                             {"custom-b" (font "Marianne" ["400" "normal"])
                              "custom-a" (font "Marianne" ["400" "normal"])}))))

(t/deftest chooses-the-font-of-the-family-with-the-variant
  (t/is (= (file-data "custom-b" "Marianne" {:font-variant-id "normal-700" :font-weight "700"})
           (cff/relink-fonts (file-data "custom-other" "Marianne" {:font-variant-id "normal-700" :font-weight "700"})
                             {"custom-a" (font "Marianne" ["400" "normal"])
                              "custom-b" (font "Marianne" ["700" "normal"])}))))

(t/deftest builds-the-fonts-of-a-team
  (t/is (= {"custom-1" (font "Marianne" ["400" "normal"] ["700" "italic"])}
           (cff/team-fonts [{:font-id 1 :font-family "Marianne" :font-weight 400 :font-style "normal"}
                            {:font-id 1 :font-family "Marianne" :font-weight 700 :font-style "italic"}]))))

(t/deftest lists-the-custom-fonts-of-a-text
  (t/is (= #{{:font-id "custom-other" :font-family "Marianne"}}
           (cff/get-custom-fonts {:type :text :content (text-content "custom-other" "Marianne")}))))

(t/deftest lists-the-custom-font-of-a-typography
  (t/is (= #{{:font-id "custom-other" :font-family "Marianne"}}
           (cff/get-custom-fonts {:font-id "custom-other" :font-family "Marianne" :name "Title"}))))

(t/deftest lists-no-font-of-other-providers
  (t/is (= #{} (cff/get-custom-fonts {:type :text :content (text-content "gfont-roboto" "Roboto")}))))

(t/deftest lists-fonts-as-strings
  (t/is (= #{{:font-id "custom-other" :font-family "Marianne" :font-variant-id "7" :font-weight "700" :font-style "italic"}}
           (cff/get-fonts {:font-id "custom-other" :font-family "Marianne"
                           :font-variant-id 7 :font-weight 700 :font-style :italic}))))

(t/deftest lists-the-missing-fonts-per-variant
  (let [data (-> (file-data "custom-other" "Spectral" {:font-weight "700"})
                 (assoc-in [:typographies :typography1 :font-weight] "400"))]
    (t/is (= #{{:font-id "custom-other" :font-family "Spectral" :font-weight "700"}
               {:font-id "custom-other" :font-family "Spectral" :font-weight "400"}}
             (cff/get-missing-fonts data team-fonts)))))

(t/deftest lists-a-missing-variant-of-a-family-of-the-team
  (let [data (file-data "custom-other" "Marianne" {:font-weight "700"})]
    (t/is (= #{{:font-id "custom-other" :font-family "Marianne" :font-weight "700"}}
             (cff/get-missing-fonts data team-fonts)))))

(t/deftest lists-no-font-that-can-be-relinked
  (t/is (= #{} (cff/get-missing-fonts (file-data "custom-other" "Marianne") team-fonts))))

(t/deftest lists-no-font-of-the-team-or-other-providers
  (t/is (= #{} (cff/get-missing-fonts (file-data "custom-team" "Spectral") team-fonts)))
  (t/is (= #{} (cff/get-missing-fonts (file-data "gfont-roboto" "Roboto") team-fonts))))

(t/deftest lists-unknown-fonts-of-other-providers-when-asked
  (t/is (= #{{:font-id "gfont-roboto" :font-family "Roboto"}}
           (cff/get-missing-fonts (file-data "gfont-roboto" "Roboto") team-fonts
                                  :known-font? #{"custom-team"}))))

(def ^:private replacement
  {:from-font-id "custom-other"
   :from-font-variant-id nil
   :font-id "gfont-roboto"
   :font-family "Roboto"
   :font-variant-id "regular"
   :font-weight "400"
   :font-style "normal"})

(defn- with-variant
  [data]
  (let [attrs {:font-variant-id "regular" :font-weight "400" :font-style "normal"}
        node  #(merge % attrs)]
    (-> data
        (update-in [:pages-index :page1 :objects :text1 :content :children 0 :children 0] node)
        (update-in [:pages-index :page1 :objects :text1 :content :children 0 :children 0 :children 0] node)
        (update-in [:components :deleted1 :objects :text2 :content :children 0 :children 0] node)
        (update-in [:components :deleted1 :objects :text2 :content :children 0 :children 0 :children 0] node)
        (update-in [:typographies :typography1] node))))

(t/deftest replaces-missing-fonts-by-the-chosen-ones
  (t/is (= (with-variant (file-data "gfont-roboto" "Roboto"))
           (cff/replace-fonts (file-data "custom-other" "Marianne") [replacement]))))

(t/deftest replaces-each-variant-by-its-own-choice
  (let [bold (assoc replacement
                    :from-font-variant-id "normal-700"
                    :font-variant-id "700"
                    :font-weight "700")
        data (-> (file-data "custom-other" "Marianne")
                 (assoc-in [:typographies :typography1 :font-variant-id] "normal-700"))]
    (t/is (= "700"
             (get-in (cff/replace-fonts data [replacement bold])
                     [:typographies :typography1 :font-variant-id])))))

(t/deftest keeps-the-fonts-not-replaced
  (let [data (file-data "custom-another" "Spectral")]
    (t/is (= data (cff/replace-fonts data [replacement])))))
