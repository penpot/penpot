;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.variant-test
  (:require
   [app.common.types.variant :as ctv]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/deftest variant-component
  (t/is (not (ctv/variant-component? nil)))
  (t/is (not (ctv/variant-component? {})))
  (t/is (ctv/variant-component? {:variant-id (uuid/next)})))

(t/deftest variant-shape
  (t/is (not (ctv/variant-shape? nil)))
  (t/is (not (ctv/variant-shape? {})))
  (t/is (ctv/variant-shape? {:variant-id (uuid/next)})))

(t/deftest variant-container
  (t/is (not (ctv/variant-container? nil)))
  (t/is (not (ctv/variant-container? {})))
  (t/is (ctv/variant-container? {:is-variant-container true})))

(t/deftest properties-to-name-test
  (t/is (= "" (ctv/properties-to-name [])))
  (t/is (= "" (ctv/properties-to-name nil)))
  (t/is (= "Button, Primary" (ctv/properties-to-name [{:name "Property 1" :value "Button"}
                                                      {:name "Property 2" :value "Primary"}])))
  (t/is (= "Button" (ctv/properties-to-name [{:name "Property 1" :value "Button"}
                                             {:name "Property 2" :value ""}]))))

(t/deftest next-property-number-test
  (t/is (= 1 (ctv/next-property-number [])))
  (t/is (= 1 (ctv/next-property-number nil)))
  (t/is (= 2 (ctv/next-property-number [{:name "Property 1" :value "x"}])))
  (t/is (= 4 (ctv/next-property-number [{:name "Property 3" :value "x"}])))
  (t/is (= 3 (ctv/next-property-number [{:name "Property 1" :value "x"}
                                        {:name "Property 2" :value "y"}]))))

(t/deftest add-new-property-test
  (t/is (= [{:name "Property 1" :value "x"}]
           (ctv/add-new-property [] "x")))
  (t/is (= [{:name "Property 1" :value "x"}]
           (ctv/add-new-property nil "x")))
  (t/is (= [{:name "Property 1" :value "x"} {:name "Property 2" :value "y"}]
           (ctv/add-new-property [{:name "Property 1" :value "x"}] "y"))))

(t/deftest add-new-properties-test
  (t/is (= [{:name "Property 1" :value "a"} {:name "Property 2" :value "b"}]
           (ctv/add-new-properties [] ["a" "b"])))
  (t/is (= '({:name "Property 2" :value "b"} {:name "Property 1" :value "a"})
           (ctv/add-new-properties nil ["a" "b"])))
  (t/is (= [{:name "Property 1" :value "x"} {:name "Property 2" :value "a"} {:name "Property 3" :value "b"}]
           (ctv/add-new-properties [{:name "Property 1" :value "x"}] ["a" "b"]))))

(t/deftest path-to-properties-test
  (t/is (= [] (ctv/path-to-properties "" [])))
  (t/is (= [{:name "Property 1" :value "a"} {:name "Property 2" :value "b"}]
           (ctv/path-to-properties "a / b" nil)))
  (t/is (= [{:name "Property 1" :value "Button"}
            {:name "Property 2" :value "Primary"}
            {:name "Property 3" :value "Hover"}]
           (ctv/path-to-properties "Button / Primary / Hover" [])))
  (t/is (= [{:name "Property 1" :value "Button"}
            {:name "Property 2" :value "Primary"}
            {:name "Property 3" :value "Hover"}
            {:name "Property 4" :value ""}]
           (ctv/path-to-properties "Button / Primary / Hover" [] 4)))
  (t/is (= [{:name "Property 1" :value "Button"}
            {:name "Property 2" :value "Primary"}]
           (ctv/path-to-properties "Button / Primary" [{:name "Property 1" :value "old"}
                                                       {:name "Property 2" :value "old2"}]))))

(t/deftest properties-map->formula-test
  (t/is (= "" (ctv/properties-map->formula [])))
  (t/is (= "" (ctv/properties-map->formula nil)))
  (t/is (= "Property 1=Button, Property 2=Primary"
           (ctv/properties-map->formula [{:name "Property 1" :value "Button"}
                                         {:name "Property 2" :value "Primary"}])))
  (t/is (= "Property 1=Button"
           (ctv/properties-map->formula [{:name "Property 1" :value "Button"}
                                         {:name "Property 2" :value ""}]))))

(t/deftest properties-formula->map-test
  (t/is (= [] (ctv/properties-formula->map "")))
  (t/is (= [] (ctv/properties-formula->map nil)))
  (t/is (= [{:name "Property 1" :value "Button"} {:name "Property 2" :value "Primary"}]
           (ctv/properties-formula->map "Property 1=Button, Property 2=Primary")))
  (t/is (= [{:name "Property 1" :value "Button"}]
           (ctv/properties-formula->map "Property 1=Button, Property 2="))))

(t/deftest valid-properties-formula?-test
  (t/is (= true (ctv/valid-properties-formula? "Property 1=Button, Property 2=Primary")))
  (t/is (= false (ctv/valid-properties-formula? "")))
  (t/is (= true (ctv/valid-properties-formula? nil)))
  (t/is (= false (ctv/valid-properties-formula? "Property 1=Button, Property 2"))))

(t/deftest find-properties-to-remove-test
  (t/is (= [] (ctv/find-properties-to-remove [] [])))
  (t/is (= [] (ctv/find-properties-to-remove nil nil)))
  (t/is (= [{:name "Property 3" :value "z"}]
           (ctv/find-properties-to-remove [{:name "Property 1" :value "x"}
                                           {:name "Property 2" :value "y"}
                                           {:name "Property 3" :value "z"}]
                                          [{:name "Property 1" :value "x"}
                                           {:name "Property 2" :value "y"}])))
  (t/is (= [{:name "Property 1" :value "x"} {:name "Property 2" :value "y"}]
           (ctv/find-properties-to-remove [{:name "Property 1" :value "x"}
                                           {:name "Property 2" :value "y"}]
                                          [{:name "Property 3" :value "z"}]))))

(t/deftest find-properties-to-update-test
  (t/is (= [] (ctv/find-properties-to-update [] [])))
  (t/is (= [] (ctv/find-properties-to-update nil nil)))
  (t/is (= [{:name "Property 1" :value "new-x"}]
           (ctv/find-properties-to-update [{:name "Property 1" :value "x"}
                                           {:name "Property 2" :value "y"}]
                                          [{:name "Property 1" :value "new-x"}
                                           {:name "Property 2" :value "y"}])))
  (t/is (= [{:name "Property 1" :value "new-x"} {:name "Property 2" :value "new-y"}]
           (ctv/find-properties-to-update [{:name "Property 1" :value "x"}
                                           {:name "Property 2" :value "y"}]
                                          [{:name "Property 1" :value "new-x"}
                                           {:name "Property 2" :value "new-y"}]))))

(t/deftest find-properties-to-add-test
  (t/is (= [] (ctv/find-properties-to-add [] [])))
  (t/is (= [] (ctv/find-properties-to-add nil nil)))
  (t/is (= [{:name "Property 3" :value "z"}]
           (ctv/find-properties-to-add [{:name "Property 1" :value "x"}
                                        {:name "Property 2" :value "y"}]
                                       [{:name "Property 1" :value "x"}
                                        {:name "Property 2" :value "y"}
                                        {:name "Property 3" :value "z"}])))
  (t/is (= [{:name "Property 2" :value "y"}]
           (ctv/find-properties-to-add [{:name "Property 1" :value "x"}]
                                       [{:name "Property 1" :value "x"}
                                        {:name "Property 2" :value "y"}]))))

(t/deftest update-number-in-repeated-item-test
  (t/is (= "Property" (ctv/update-number-in-repeated-item [] "Property")))
  (t/is (= "Property" (ctv/update-number-in-repeated-item nil "Property")))
  (t/is (= "Property (1)" (ctv/update-number-in-repeated-item ["Property"] "Property")))
  (t/is (= "Property (2)" (ctv/update-number-in-repeated-item ["Property" "Property (1)"] "Property")))
  (t/is (= "Property" (ctv/update-number-in-repeated-item ["Other"] "Property"))))

(t/deftest update-number-in-repeated-prop-names-test
  (t/is (= [] (ctv/update-number-in-repeated-prop-names [])))
  (t/is (= [] (ctv/update-number-in-repeated-prop-names nil)))
  (t/is (= [{:name "Property" :value "x"}]
           (ctv/update-number-in-repeated-prop-names [{:name "Property" :value "x"}])))
  (t/is (= [{:name "Property" :value "x"} {:name "Property (1)" :value "y"}]
           (ctv/update-number-in-repeated-prop-names [{:name "Property" :value "x"}
                                                      {:name "Property" :value "y"}])))
  (t/is (= [{:name "Property" :value "x"} {:name "Property (1)" :value "y"} {:name "Property (2)" :value "z"}]
           (ctv/update-number-in-repeated-prop-names [{:name "Property" :value "x"}
                                                      {:name "Property" :value "y"}
                                                      {:name "Property" :value "z"}]))))

(t/deftest find-index-for-property-name-test
  (t/is (= nil (ctv/find-index-for-property-name [] "Property 1")))
  (t/is (= nil (ctv/find-index-for-property-name nil "Property 1")))
  (t/is (= 0 (ctv/find-index-for-property-name [{:name "Property 1" :value "x"}] "Property 1")))
  (t/is (= 1 (ctv/find-index-for-property-name [{:name "Property 1" :value "x"}
                                                {:name "Property 2" :value "y"}] "Property 2")))
  (t/is (= nil (ctv/find-index-for-property-name [{:name "Property 1" :value "x"}] "Property 3"))))

(t/deftest remove-prefix-test
  (t/is (= "name" (ctv/remove-prefix "name" "")))
  (t/is (= "name" (ctv/remove-prefix "name" nil)))
  (t/is (= "Primary" (ctv/remove-prefix "Button / Primary" "Button")))
  (t/is (= "Primary" (ctv/remove-prefix "Button / Primary" "Button / ")))
  (t/is (= "Button / Primary" (ctv/remove-prefix "Button / Primary" "Other"))))

(t/deftest merge-properties-test
  (t/is (= [] (ctv/merge-properties [] [])))
  (t/is (= [] (ctv/merge-properties nil nil)))
  (t/is (= [{:name "Property 1" :value "x"} {:name "Property 2" :value "y"}]
           (ctv/merge-properties [{:name "Property 1" :value "a"}
                                  {:name "Property 2" :value "b"}]
                                 [{:name "Property 1" :value "x"}
                                  {:name "Property 2" :value "y"}])))
  (t/is (= [{:name "Property 1" :value "x"} {:name "Property 2" :value "y"} {:name "Property 3" :value "z"}]
           (ctv/merge-properties [{:name "Property 1" :value "a"}
                                  {:name "Property 2" :value "b"}]
                                 [{:name "Property 1" :value "x"}
                                  {:name "Property 2" :value "y"}
                                  {:name "Property 3" :value "z"}])))
  (t/is (= [{:name "Property 1" :value "a"} {:name "Property 2" :value "y"}]
           (ctv/merge-properties [{:name "Property 1" :value "a"}
                                  {:name "Property 2" :value "b"}]
                                 [{:name "Property 2" :value "y"}]))))

(t/deftest compare-properties-test
  (t/is (= [] (ctv/compare-properties [])))
  (t/is (= [] (ctv/compare-properties nil)))
  (t/is (= [{:name "Property 1" :value "x"} {:name "Property 2" :value "y"}]
           (ctv/compare-properties [[{:name "Property 1" :value "x"}
                                     {:name "Property 2" :value "y"}]])))
  (t/is (= [{:name "Property 1" :value "x"} {:name "Property 2" :value nil}]
           (ctv/compare-properties [[{:name "Property 1" :value "x"}
                                     {:name "Property 2" :value "y"}]
                                    [{:name "Property 1" :value "x"}
                                     {:name "Property 2" :value "z"}]])))
  (t/is (= [{:name "Property 1" :value "x"} {:name "Property 2" :value "*"}]
           (ctv/compare-properties [[{:name "Property 1" :value "x"}
                                     {:name "Property 2" :value "y"}]
                                    [{:name "Property 1" :value "x"}
                                     {:name "Property 2" :value "z"}]]
                                   "*"))))

(t/deftest variant-name-to-name-test
  (t/is (= "Button / Primary / Hover" (ctv/variant-name-to-name {:name "Button" :variant-name "Primary, Hover"})))
  (t/is (= "Button" (ctv/variant-name-to-name {:name "Button" :variant-name ""})))
  (t/is (= "Button" (ctv/variant-name-to-name {:name "Button" :variant-name nil})))
  (t/is (= "" (ctv/variant-name-to-name {:name "" :variant-name ""})))
  (t/is (= nil (ctv/variant-name-to-name {:name nil :variant-name nil}))))

(t/deftest find-boolean-pair-test
  (t/is (= {"on" true "off" false} (ctv/find-boolean-pair ["on" "off"])))
  (t/is (= {"yes" true "no" false} (ctv/find-boolean-pair ["yes" "no"])))
  (t/is (= {"true" true "false" false} (ctv/find-boolean-pair ["true" "false"])))
  (t/is (= {"on" true "off" false} (ctv/find-boolean-pair ["off" "on"])))
  (t/is (= {"ON" true "OFF" false} (ctv/find-boolean-pair ["ON" "OFF"])))
  (t/is (= nil (ctv/find-boolean-pair ["foo" "bar"])))
  (t/is (= nil (ctv/find-boolean-pair nil)))
  (t/is (= nil (ctv/find-boolean-pair ["on"]))))

(t/deftest same-variant?-test
  (t/is (= false (ctv/same-variant? [])))
  (t/is (= false (ctv/same-variant? nil)))
  (t/is (= true (ctv/same-variant? [{:variant-id "abc"}])))
  (t/is (= true (ctv/same-variant? [{:variant-id "abc"} {:variant-id "abc"}])))
  (t/is (= false (ctv/same-variant? [{:variant-id "abc"} {:variant-id "def"}])))
  (t/is (= false (ctv/same-variant? [{:variant-id ""} {:variant-id ""}]))))

(t/deftest properties-distance01
  ;;c1: primary, default, rounded, blue, dark
  ;;c2: primary, hover, squared, blue, dark
  ;;c3: primary, default, squared, blue, light

  ;; I have a copy of c1, and I change from rounded to squared
  ;; c2: 1 difference in pos 2
  ;; c3: 1 differences in pos 5
  ;; The min distance should be c3

  (let [target [{:name "type" :value "primary"}
                {:name "status" :value "default"}
                {:name "borders" :value "squared"}
                {:name "color" :value "blue"}
                {:name "theme" :value "dark"}]
        props2 [{:name "type" :value "primary"}
                {:name "status" :value "hover"}
                {:name "borders" :value "rounded"}
                {:name "color" :value "blue"}
                {:name "theme" :value "dark"}]
        props3 [{:name "type" :value "primary"}
                {:name "status" :value "default"}
                {:name "borders" :value "rounded"}
                {:name "color" :value "blue"}
                {:name "theme" :value "light"}]
        dist2 (ctv/properties-distance target props2)
        dist3 (ctv/properties-distance target props3)]
    (t/is (< dist3 dist2))))

(t/deftest properties-distance02
  ;;c1: primary, default, rounded, blue, dark
  ;;c2: primary, hover, squared, red, dark
  ;;c3: secondary, hover, rounded, blue, dark

  ;; I have a copy of c1, and I change from default to hover
  ;; c2: 2 differences in pos 3 and 4
  ;; c3: 1 differences in pos 1
  ;; The min distance should be c2

  (let [target [{:name "type" :value "primary"}
                {:name "status" :value "hover"}
                {:name "borders" :value "rounded"}
                {:name "color" :value "blue"}
                {:name "theme" :value "dark"}]
        props2 [{:name "type" :value "primary"}
                {:name "status" :value "hover"}
                {:name "borders" :value "squared"}
                {:name "color" :value "red"}
                {:name "theme" :value "dark"}]
        props3 [{:name "type" :value "secondary"}
                {:name "status" :value "hover"}
                {:name "borders" :value "rounded"}
                {:name "color" :value "blue"}
                {:name "theme" :value "dark"}]
        dist2 (ctv/properties-distance target props2)
        dist3 (ctv/properties-distance target props3)]
    (t/is (< dist2 dist3))))

(t/deftest properties-distance03
  ;;c1: primary, default, rounded, blue, dark
  ;;c2: secondary, default, rounded, blue, light
  ;;c3: secondary, hover, squared, blue, dark
  ;;c4: secondary, hover, rounded, blue, dark

  ;; I have a copy of c1, and I change from primary to secondary
  ;; c2: 1 difference in pos 4
  ;; c3: 2 differences in pos 1 and 2
  ;; c4: 1 difference in pos 1
  ;; The distances should be c2 < c4 < c3

  (let [target [{:name "type" :value "secondary"}
                {:name "status" :value "default"}
                {:name "borders" :value "rounded"}
                {:name "color" :value "blue"}
                {:name "theme" :value "dark"}]
        props2 [{:name "type" :value "secondary"}
                {:name "status" :value "default"}
                {:name "borders" :value "rounded"}
                {:name "color" :value "blue"}
                {:name "theme" :value "light"}]
        props3 [{:name "type" :value "secondary"}
                {:name "status" :value "hover"}
                {:name "borders" :value "squared"}
                {:name "color" :value "blue"}
                {:name "theme" :value "dark"}]
        props4 [{:name "type" :value "secondary"}
                {:name "status" :value "hover"}
                {:name "borders" :value "rounded"}
                {:name "color" :value "blue"}
                {:name "theme" :value "dark"}]
        dist2 (ctv/properties-distance target props2)
        dist3 (ctv/properties-distance target props3)
        dist4 (ctv/properties-distance target props4)]
    (t/is (< dist2 dist4))
    (t/is (< dist4 dist3))))

(t/deftest properties-distance04
  (t/is (= 0 (ctv/properties-distance [] [])))
  (t/is (= 0 (ctv/properties-distance nil nil)))
  (t/is (= 0 (ctv/properties-distance [{:name "a" :value "x"}] [{:name "a" :value "x"}])))
  (t/is (= 2.0 (ctv/properties-distance [{:name "a" :value "x"} {:name "b" :value "y"}] [{:name "a" :value "x"} {:name "b" :value "z"}]))))

(def ^:private long-text (apply str (repeat 60 "n")))

(defn- numbered-long-text
  [n]
  (let [suffix (str " (" n ")")]
    (str (subs long-text 0 (- 60 (count suffix))) suffix)))

(t/deftest clip-property-text
  (t/is (= "abc" (ctv/clip-property-text "abc" 5)))
  (t/is (= "abc" (ctv/clip-property-text "abcdef" 3))))

(t/deftest unique-property-text
  (t/testing "free text is kept"
    (t/is (= "Size" (ctv/unique-property-text [] "Size")))
    (t/is (= "A (1)" (ctv/unique-property-text ["A"] "A (1)"))))

  (t/testing "taken text gets a number"
    (t/is (= "Size (1)" (ctv/unique-property-text ["Size"] "Size")))
    (t/is (= "A (2)" (ctv/unique-property-text ["A" "A (1)"] "A (1)"))))

  (t/testing "empty text is numbered without a leading space"
    (t/is (= "(1)" (ctv/unique-property-text [""] "")))
    (t/is (= "(2)" (ctv/unique-property-text ["" "(1)"] ""))))

  (t/testing "long text is clipped"
    (t/is (= long-text (ctv/unique-property-text [] (str long-text "n")))))

  (t/testing "the base leaves room for the suffix"
    (t/is (= (numbered-long-text 1) (ctv/unique-property-text [long-text] long-text)))
    (let [taken  (into [long-text] (map numbered-long-text) (range 1 11))
          result (ctv/unique-property-text taken long-text)]
      (t/is (= (str (apply str (repeat 55 "n")) " (11)") result))
      (t/is (= 60 (count result)))
      (t/is (= result (ctv/unique-property-text taken result)))
      (t/is (= result (ctv/unique-property-text (remove #{result} taken) result)))))

  (t/testing "a numbered text over the limit keeps its suffix"
    (let [over-1  (str (subs long-text 0 57) " (1)")
          over-12 (str (subs long-text 0 58) " (12)")]
      (t/is (= (numbered-long-text 1) (ctv/unique-property-text [] over-1)))
      (t/is (= (numbered-long-text 12) (ctv/unique-property-text [] over-12)))
      (t/is (= (numbered-long-text 1)
               (ctv/unique-property-text [] (numbered-long-text 1))))
      (t/is (= (numbered-long-text 2)
               (ctv/unique-property-text [(numbered-long-text 1)] over-1))))))

(t/deftest sanitize-property-name
  (t/is (= "SizeBig" (ctv/sanitize-property-name "Size=Big" [])))
  (t/is (= "Size (1)" (ctv/sanitize-property-name "Size" ["Size"])))
  (t/is (= "Property 1" (ctv/sanitize-property-name "=,=" [])))
  (t/is (= "Property 2" (ctv/sanitize-property-name "=,=" ["Color"])))
  (t/is (= "Property 1" (ctv/sanitize-property-name 5 []))))

(t/deftest sanitize-property-value
  (t/is (= "ab" (ctv/sanitize-property-value "a=b,")))
  (t/is (= "x" (ctv/sanitize-property-value " x ")))
  (t/is (= "" (ctv/sanitize-property-value 5)))
  (t/is (= "" (ctv/sanitize-property-value nil)))
  (t/is (= long-text (ctv/sanitize-property-value (str long-text "n")))))

(t/deftest sanitize-properties
  (t/testing "other keys are kept"
    (t/is (= [{:name "SizeBig" :value "ab" :hidden true}]
             (ctv/sanitize-properties [{:name "Size=Big" :value "a=b," :hidden true}]))))

  (t/testing "names are unique"
    (t/is (= ["SizeBig" "SizeBig (1)"]
             (mapv :name (ctv/sanitize-properties [{:name "Size=Big" :value "one"}
                                                   {:name "SizeBig" :value "two"}])))))

  (t/testing "long names stay distinct and keep their values"
    (t/is (= [{:name long-text :value "x"}
              {:name (numbered-long-text 1) :value "y"}]
             (ctv/sanitize-properties [{:name long-text :value "x"}
                                       {:name long-text :value "y"}]))))

  (t/testing "a name numbered past the limit keeps its suffix"
    (let [base (subs long-text 0 57)]
      (t/is (= [base (numbered-long-text 1)]
               (mapv :name (ctv/sanitize-properties [{:name base :value "x"}
                                                     {:name (str base " (1)") :value "y"}])))))))

(t/deftest properties-names
  (t/is (= ["A" "B" "C"]
           (ctv/properties-names [[{:name "A"} {:name "B"}]
                                  [{:name "B"} {:name "C"}]]))))

(t/deftest align-properties
  (t/is (= [{:name "A" :value ""} {:name "B" :value "b" :hidden true}]
           (ctv/align-properties [{:name "B" :value "b" :hidden true}] ["A" "B"]))))

(t/deftest unique-values-tuple
  (t/testing "no clash"
    (t/is (= [{:name "S" :value "a"}]
             (ctv/unique-values-tuple [{:name "S" :value "a"}] [["b"]])))
    (t/is (= [] (ctv/unique-values-tuple [] [[]]))))

  (t/testing "the last non-blank value is numbered"
    (t/is (= [{:name "S" :value "a (1)"}]
             (ctv/unique-values-tuple [{:name "S" :value "a"}] [["a"]])))
    (t/is (= [{:name "S" :value "x"} {:name "C" :value "red (2)"} {:name "D" :value ""}]
             (ctv/unique-values-tuple [{:name "S" :value "x"} {:name "C" :value "red"} {:name "D" :value ""}]
                                      [["x" "red" ""] ["y" "red (1)" ""]]))))

  (t/testing "all values blank"
    (t/is (= [{:name "S" :value "(1)"}]
             (ctv/unique-values-tuple [{:name "S" :value ""}] [[""]])))))

(t/deftest align-properties-set
  (t/testing "text is cleaned and every vector gets the same names"
    (t/is (= [[{:name "SizeBig" :value "one"} {:name "Color" :value ""}]
              [{:name "SizeBig" :value ""} {:name "Color" :value "red"}]]
             (ctv/align-properties-set [[{:name "Size=Big" :value "one"}]
                                        [{:name "Color" :value "red"}]]))))

  (t/testing "a repeated value tuple is kept"
    (let [props-seq [[{:name "Size" :value "big"}]
                     [{:name "Size" :value "big"}]]]
      (t/is (= props-seq (ctv/align-properties-set props-seq)))))

  (t/testing "a second run changes nothing"
    (let [once (ctv/align-properties-set [[{:name "a=b" :value long-text} {:name "a=b" :value ""}]
                                          [{:name "ab" :value long-text}]
                                          [{:name "=" :value 5}]])]
      (t/is (= once (ctv/align-properties-set once))))))

(t/deftest sanitize-properties-set
  (t/testing "a colliding value tuple is numbered"
    (t/is (= [[{:name "Size" :value "ab"}]
              [{:name "Size" :value "ab (1)"}]]
             (ctv/sanitize-properties-set [[{:name "Size" :value "a=b"}]
                                           [{:name "Size" :value "a=b"}]]))))

  (t/testing "every vector gets the same names"
    (t/is (= [[{:name "SizeBig" :value "one"} {:name "SizeBig (1)" :value "two"}]
              [{:name "SizeBig" :value "only"} {:name "SizeBig (1)" :value ""}]]
             (ctv/sanitize-properties-set [[{:name "Size=Big" :value "one"}
                                            {:name "SizeBig" :value "two"}]
                                           [{:name "Size=Big" :value "only"}]]))))

  (t/testing "a clean set is unchanged and a second run changes nothing"
    (let [props-seq [[{:name "Size" :value "big"} {:name "Color" :value "red"}]
                     [{:name "Size" :value "small"} {:name "Color" :value "red"}]]
          dirty     [[{:name "a=b" :value long-text} {:name "a=b" :value ""}]
                     [{:name "ab" :value long-text}]
                     [{:name "=" :value 5}]]
          once      (ctv/sanitize-properties-set dirty)]
      (t/is (= props-seq (ctv/sanitize-properties-set props-seq)))
      (t/is (= once (ctv/sanitize-properties-set once))))))
