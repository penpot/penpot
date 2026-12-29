;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.svg-test
  (:require
   [app.common.data :as d]
   [app.common.svg :as svg]
   [clojure.test :as t]
   [cuerdas.core :as str]))

(t/deftest clean-attrs-1
  (let [attrs  {:class "foobar"}
        result (svg/attrs->props attrs)]
    (t/is (= result {:className "foobar"}))))

(t/deftest clean-attrs-2
  (let [attrs  {:overline-position "top"
                :style {:fill "none"
                        :stroke-dashoffset 1}}
        result (svg/attrs->props attrs true)]
    (t/is (= result {:overlinePosition "top", :style {:fill "none", :strokeDashoffset 1}}))))

(t/deftest clean-attrs-3
  (let [attrs  {:overline-position "top"
                :style (str "fill:#00801b;fill-opacity:1;stroke:none;stroke-width:2749.72;"
                            "stroke-linecap:round;stroke-dasharray:none;stop-color:#000000")}
        result (svg/attrs->props attrs true)]
    (t/is (= result {:overlinePosition "top",
                     :style {:fill "#00801b",
                             :fillOpacity "1",
                             :stroke "none",
                             :strokeWidth "2749.72",
                             :strokeLinecap "round",
                             :strokeDasharray "none",
                             :stopColor "#000000"}}))))

(t/deftest extract-defs-keeps-fe-drop-shadow
  (let [[defs _] (svg/extract-defs {:tag :filter
                                    :attrs {:id "shadow"}
                                    :content [{:tag :feDropShadow}]})]
    (t/is (= [:feDropShadow] (mapv :tag (get-in defs ["shadow" :content]))))))

(t/deftest stored-attr-display-name-uses-spec-spelling
  ;; The svg-attrs menu shows these labels: kebab storage matches the
  ;; spec for most keys, but spec-camel keys show their source spelling.
  (t/is (= "class" (svg/stored-attr-display-name :class-name)))
  (t/is (= "viewBox" (svg/stored-attr-display-name :view-box)))
  (t/is (= "stroke-width" (svg/stored-attr-display-name :stroke-width)))
  (t/is (= "stdDeviation" (svg/stored-attr-display-name :std-deviation)))
  (t/is (= "fill-rule" (svg/stored-attr-display-name :fill-rule)))
  (t/is (= "data-foo" (svg/stored-attr-display-name :data-foo))
        "unknown keys fall back to their name"))

(t/deftest stored-attr-display-names-round-trip
  ;; Every whitelist source key maps back to its own spelling: guards
  ;; against two source keys sharing one stored key (last-wins would
  ;; silently mislabel one of them).
  (doseq [k (concat svg/svg-attrs
                    svg/svg-presentation-attrs
                    svg/penpot-extra-attrs)]
    (let [stored ((comp keyword str/kebab name) (svg/prop-key k))]
      (t/is (= (name k) (svg/stored-attr-display-name stored))
            (str "display round-trip for " k)))))

(t/deftest normalize-def-node-keywordizes-string-tags
  ;; Stored files can hold def node tags as strings; nested nodes too.
  (let [node (svg/normalize-def-node
              {:tag "mask"
               :attrs {:id "m1" :maskUnits "userSpaceOnUse"}
               :content [{:tag "clipPath"
                          :attrs {}
                          :content [{:tag "rect" :attrs {:width "10"} :content []}]}]})]
    (t/is (= :mask (:tag node)))
    (t/is (= :clipPath (get-in node [:content 0 :tag])) "source spelling is kept")
    (t/is (= :rect (get-in node [:content 0 :content 0 :tag])))
    (t/is (= "userSpaceOnUse" (get-in node [:attrs :mask-units])))))

(t/deftest kebabize-content-node-keywordizes-string-tags
  (let [node (svg/kebabize-content-node
              {:tag "text"
               :attrs {:fontSize "12"}
               :content ["Hi" {:tag "tspan" :attrs {} :content ["there"]}]})]
    (t/is (= :text (:tag node)))
    (t/is (= "12" (get-in node [:attrs :font-size])))
    (t/is (= "Hi" (get-in node [:content 0])) "text children are left as they are")
    (t/is (= :tspan (get-in node [:content 1 :tag])))))

(t/deftest normalize-def-node-keeps-keyword-tags
  (let [node {:tag :linearGradient :attrs {:id "g"} :content []}]
    (t/is (= node (svg/normalize-def-node node)))))

(t/deftest normalize-nodes-turn-nil-attrs-into-empty-map
  (t/is (= {} (:attrs (svg/kebabize-content-node {:tag :style :attrs nil :content [".a{}"]}))))
  (t/is (= {} (:attrs (svg/normalize-def-node {:tag :g :attrs nil :content []}))))
  (t/is (not (contains? (svg/kebabize-content-node {:tag :g :content []}) :attrs))
        "absent attrs stay absent"))

(t/deftest normalize-shape-kebabizes-legacy-svg-data
  (let [shape  {:type :svg-raw
                :svg-attrs {:fill "none" :strokeLinejoin "round"}
                :svg-defs {"a" {:tag "linearGradient" :attrs {:gradientUnits "userSpaceOnUse"} :content []}}
                :content {:tag :path :attrs {:strokeWidth "2"} :content []}}
        result (svg/normalize-shape shape)]
    (t/is (= {:fill "none" :stroke-linejoin "round"} (:svg-attrs result)))
    (t/is (= {:gradient-units "userSpaceOnUse"} (get-in result [:svg-defs "a" :attrs])))
    (t/is (= :linearGradient (get-in result [:svg-defs "a" :tag])))
    (t/is (= {:stroke-width "2"} (get-in result [:content :attrs])))
    (t/is (= result (svg/normalize-shape result)) "normalized shapes pass through unchanged")))

(t/deftest safe-svg-tag-accepts-known-svg-tags
  (t/is (true? (svg/safe-svg-tag? :linearGradient)))
  (t/is (true? (svg/safe-svg-tag? :filter)))
  (t/is (true? (svg/safe-svg-tag? :feGaussianBlur)))
  (t/is (true? (svg/safe-svg-tag? :g)))
  (t/is (true? (svg/safe-svg-tag? :rect))))

(t/deftest safe-svg-tag-rejects-active-and-unknown-tags
  (t/is (false? (svg/safe-svg-tag? :script)))
  (t/is (false? (svg/safe-svg-tag? :style)))
  (t/is (false? (svg/safe-svg-tag? :foreignObject)))
  (t/is (false? (svg/safe-svg-tag? :set)))
  (t/is (false? (svg/safe-svg-tag? :animate)))
  (t/is (false? (svg/safe-svg-tag? :iframe)))
  (t/is (false? (svg/safe-svg-tag? :x:script)))
  (t/is (false? (svg/safe-svg-tag? "linearGradient"))))

(t/deftest safe-svg-attrs-accepts-safe-attributes
  (t/is (true? (svg/safe-svg-attrs? {:id "f1"
                                     :href "#gradient"
                                     :stroke-style "dotted"})))
  (t/is (true? (svg/safe-svg-attrs? {:href "https://example.com/a.png"})))
  (t/is (true? (svg/safe-svg-attrs? {:href "data:image/png;base64,AA=="})))
  (t/is (true? (svg/safe-svg-attrs? {:style {:fill "red"}}))))

(t/deftest safe-svg-attrs-rejects-event-handlers
  (t/is (false? (svg/safe-svg-attrs? {:onclick "alert(1)"})))
  (t/is (false? (svg/safe-svg-attrs? {:on-click "alert(1)"})))
  (t/is (false? (svg/safe-svg-attrs? {:x:onload "alert(1)"}))))

(t/deftest safe-svg-attrs-rejects-unsafe-urls
  (t/is (false? (svg/safe-svg-attrs? {:href "javascript:alert(1)"})))
  (t/is (false? (svg/safe-svg-attrs? {:xlink:href "javascript:alert(1)"})))
  (t/is (false? (svg/safe-svg-attrs? {:xlink-href "javascript:alert(1)"})))
  (t/is (false? (svg/safe-svg-attrs? {:href "vbscript:msgbox(1)"})))
  (t/is (false? (svg/safe-svg-attrs? {:href "file:///tmp/x"})))
  (t/is (false? (svg/safe-svg-attrs? {:href "data:text/html,<script>alert(1)</script>"})))
  (t/is (false? (svg/safe-svg-attrs? {:href "JavaScript\n:alert(1)"})))
  (t/is (false? (svg/safe-svg-attrs? {:href 1}))))

(t/deftest safe-svg-attrs-is-total
  (t/is (false? (svg/safe-svg-attrs? nil)))
  (t/is (false? (svg/safe-svg-attrs? [])))
  (t/is (= {} (svg/filter-safe-svg-attrs nil)))
  (t/is (= {:id "safe"}
           (svg/filter-safe-svg-attrs {:id "safe"
                                       :on-click "alert(1)"
                                       :href "javascript:alert(1)"}))))

(t/deftest sanitize-shape-svg-data-drops-unsafe-svg-data
  (let [shape  {:type :svg-raw
                :svg-attrs {:stroke-style "dotted"
                            :style {:fill "red"}
                            :on-click "alert(1)"}
                :svg-defs {"good" {:tag :linearGradient
                                   :attrs {:id "good"}
                                   :content []}
                           "evil" {:tag :script
                                   :attrs {}
                                   :content ["alert(1)"]}
                           "style" {:tag :style
                                    :attrs {}
                                    :content ["} body { color: red }"]}}
                :content {:tag :g
                          :attrs {:id "g" :on-click "alert(1)"}
                          :content [{:tag :script :attrs {} :content []}
                                    {:tag :style
                                     :attrs {}
                                     :content ["} .evil { display: none }"]}
                                    {:tag :path :content []}]}}
        result (svg/sanitize-shape-svg-data shape)]
    (t/is (= {:stroke-style "dotted"
              :style {:fill "red"}}
             (:svg-attrs result)))
    (t/is (= {"good" {:tag :linearGradient
                      :attrs {:id "good"}
                      :content []}}
             (:svg-defs result)))
    (t/is (= {:tag :g
              :attrs {:id "g"}
              :content [{:tag :path :content []}]}
             (:content result)))
    (t/is (= result (svg/sanitize-shape-svg-data result)))))

(t/deftest sanitize-shape-svg-data-preserves-malformed-svg-fields
  (let [shape  {:type :svg-raw
                :svg-attrs "junk"
                :svg-defs {"bad" 42
                           "nil" nil
                           "style" {:tag :style
                                    :attrs {}
                                    :content ["} body { color: red }"]}
                           "good" {:tag :linearGradient
                                   :attrs {:id "good"}
                                   :content []}}
                :content {:tag :g
                          :attrs "junk"
                          :content [42
                                    {:tag :path
                                     :attrs "junk"
                                     :content []}]}}
        result (svg/sanitize-shape-svg-data shape)]
    (t/is (= "junk" (:svg-attrs result)))
    (t/is (= 42 (get (:svg-defs result) "bad")))
    (t/is (contains? (:svg-defs result) "nil"))
    (t/is (not (contains? (:svg-defs result) "style")))
    (t/is (= {:tag :linearGradient
              :attrs {:id "good"}
              :content []}
             (get (:svg-defs result) "good")))
    (t/is (= "junk" (get-in result [:content :attrs])))
    (t/is (= 42 (first (get-in result [:content :content]))))
    (t/is (= {:tag :path
              :attrs "junk"
              :content []}
             (second (get-in result [:content :content]))))
    (t/is (= result (svg/sanitize-shape-svg-data result)))))

(t/deftest sanitize-shape-svg-data-preserves-malformed-attrs-and-non-vector-content
  (let [attrs-shape  {:type :svg-raw
                      :svg-attrs {:href 1
                                  :on-click "alert(1)"
                                  42 "kept"
                                  :fill "red"}}
        node-shape   {:type :svg-raw
                      :content {:tag :g
                                :attrs {}
                                :content "text"}}
        nested-shape {:type :svg-raw
                      :content {:tag :g
                                :attrs {}
                                :content {:tag :script
                                          :attrs {}
                                          :content []}}}
        attrs-result (svg/sanitize-shape-svg-data attrs-shape)
        node-result  (svg/sanitize-shape-svg-data node-shape)
        nested-result (svg/sanitize-shape-svg-data nested-shape)]
    (t/is (= {:href 1
              42 "kept"
              :fill "red"}
             (:svg-attrs attrs-result)))
    (t/is (= node-shape node-result))
    (t/is (= nested-shape nested-result))
    (t/is (= "text" (get-in node-result [:content :content])))
    (t/is (= {:tag :script :attrs {} :content []}
             (get-in nested-result [:content :content])))
    (t/is (= attrs-result (svg/sanitize-shape-svg-data attrs-result)))
    (t/is (= node-result (svg/sanitize-shape-svg-data node-result)))
    (t/is (= nested-result (svg/sanitize-shape-svg-data nested-result)))))
