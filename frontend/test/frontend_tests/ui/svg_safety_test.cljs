;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.svg-safety-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   ["react-dom/server" :as rds]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.main.ui.shapes.export :as export]
   [app.main.ui.shapes.svg-defs :as svg-defs]
   [app.main.ui.shapes.svg-raw :as svg-raw]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(defn- base-shape
  [type extra]
  (cts/setup-shape
   (merge {:id (uuid/next)
           :type type
           :name "shape"
           :x 0 :y 0 :width 20 :height 20
           :parent-id uuid/zero
           :frame-id uuid/zero}
          extra)))

(t/deftest svg-defs-drops-unsafe-tags-and-filters-attributes
  (let [shape (base-shape :rect
                          {:svg-defs
                           {"good" {:tag :linearGradient
                                    :attrs {:id "good"}
                                    :content []}
                            "evil" {:tag :script
                                    :attrs {}
                                    :content ["alert(1)"]}
                            "link" {:tag :a
                                    :attrs {:href "javascript:alert(1)"
                                            :on-click "alert(2)"}
                                    :content ["link"]}}})
        markup (rds/renderToStaticMarkup
                (mf/element svg-defs/svg-defs* #js {:shape shape
                                                    :render-id "r"}))]
    (t/is (str/includes? markup "linearGradient"))
    (t/is (not (str/includes? markup "script")))
    (t/is (not (str/includes? markup "alert(1)")))
    (t/is (str/includes? markup "link"))
    (t/is (not (str/includes? markup "javascript:")))
    (t/is (not (str/includes? markup "alert(2)")))))

(t/deftest svg-raw-drops-unsafe-tags-and-filters-attributes
  (let [unsafe-shape (base-shape :svg-raw
                                 {:content {:tag :script
                                            :attrs {:on-click "alert(1)"}
                                            :content []}})
        safe-shape   (base-shape :svg-raw
                                 {:content {:tag :g
                                            :attrs {:on-click "alert(1)"}
                                            :content []}
                                  :svg-attrs {:href "javascript:alert(2)"}})
        unsafe-markup (rds/renderToStaticMarkup
                       (mf/element svg-raw/svg-element* #js {:shape unsafe-shape
                                                             :children nil}))
        unsafe-root-markup (rds/renderToStaticMarkup
                            (mf/element (svg-raw/svg-raw-shape (fn [props] (unchecked-get props "shape")))
                                        #js {:shape unsafe-shape
                                             :childs nil}))
        safe-markup   (rds/renderToStaticMarkup
                       (mf/element svg-raw/svg-element* #js {:shape safe-shape
                                                             :children nil}))]
    (t/is (not (str/includes? unsafe-markup "script")))
    (t/is (not (str/includes? unsafe-root-markup "script")))
    (t/is (str/includes? safe-markup "g"))
    (t/is (not (str/includes? safe-markup "javascript:")))
    (t/is (not (str/includes? safe-markup "alert(2)")))))

(t/deftest svg-raw-drops-style-elements
  (let [style-shape (base-shape :svg-raw
                                {:content {:tag :style
                                           :attrs {}
                                           :content ["} body { color: red }"]}})
        element-markup (rds/renderToStaticMarkup
                        (mf/element svg-raw/svg-element* #js {:shape style-shape
                                                              :children nil}))
        root-markup (rds/renderToStaticMarkup
                     (mf/element (svg-raw/svg-raw-shape (fn [props] (unchecked-get props "shape")))
                                 #js {:shape style-shape
                                      :childs nil}))]
    (t/is (= "" element-markup))
    (t/is (= "" root-markup))
    (t/is (not (str/includes? root-markup "style")))
    (t/is (not (str/includes? root-markup "body")))
    (t/is (not (str/includes? root-markup "}")))))

(t/deftest svg-defs-drops-style-defs-and-keeps-style-attributes
  (let [shape (base-shape
               :rect
               {:svg-defs
                {"good" {:tag :linearGradient
                         :attrs {:id "good" :style {:fill "red"}}
                         :content []}
                 "style" {:tag :style
                          :attrs {}
                          :content ["} body { color: red }"]}}})
        markup (rds/renderToStaticMarkup
                (mf/element svg-defs/svg-defs* #js {:shape shape
                                                    :render-id "r"}))]
    (t/is (str/includes? markup "linearGradient"))
    (t/is (str/includes? markup "red"))
    (t/is (not (str/includes? markup "body")))
    (t/is (not (str/includes? markup "}")))))

(t/deftest export-render-xml-drops-unsafe-tags-and-attributes
  (let [unsafe-markup (rds/renderToStaticMarkup
                       (mf/element export/render-xml*
                                   #js {:xml {:tag :script
                                              :attrs {}
                                              :content ["alert(1)"]}}))
        style-markup  (rds/renderToStaticMarkup
                       (mf/element export/render-xml*
                                   #js {:xml {:tag :style
                                              :attrs {}
                                              :content ["} body { color: red }"]}}))
        safe-markup   (rds/renderToStaticMarkup
                       (mf/element export/render-xml*
                                   #js {:xml {:tag :a
                                              :attrs {:href "javascript:alert(2)"}
                                              :content ["link"]}}))]
    (t/is (not (str/includes? unsafe-markup "script")))
    (t/is (not (str/includes? unsafe-markup "alert(1)")))
    (t/is (= "" style-markup))
    (t/is (not (str/includes? style-markup "style")))
    (t/is (not (str/includes? style-markup "body")))
    (t/is (str/includes? safe-markup "link"))
    (t/is (not (str/includes? safe-markup "javascript:")))))

(t/deftest export-data-filters-unsafe-svg-metadata
  (let [attrs-shape (base-shape
                     :rect
                     {:svg-attrs {:href "javascript:alert(1)"
                                  :stroke-style "dotted"
                                  :style {:fill "red"}}
                      :svg-defs {"good" {:tag :linearGradient
                                         :attrs {:id "good"}
                                         :content []}
                                 "evil" {:tag :script
                                         :attrs {}
                                         :content ["alert(2)"]}
                                 "style" {:tag :style
                                          :attrs {}
                                          :content ["} body { color: red }"]}}})
        raw-shape   (base-shape
                     :svg-raw
                     {:svg-attrs {:fill "red"}
                      :content {:tag :g
                                :attrs {:on-click "alert(3)"
                                        :stroke-style "dotted"}
                                :content []}})
        root-shape  (base-shape
                     :svg-raw
                     {:svg-attrs {:fill "red"}
                      :content {:tag :script
                                :attrs {}
                                :content ["alert(4)"]}})
        style-shape (base-shape
                     :svg-raw
                     {:svg-attrs {:fill "red"}
                      :content {:tag :style
                                :attrs {}
                                :content ["} body { color: red }"]}})
        render-data (fn [shape]
                      (rds/renderToStaticMarkup
                       (mf/element export/export-data*
                                   #js {:shape shape})))
        attrs-markup (render-data attrs-shape)
        raw-markup   (render-data raw-shape)
        root-markup  (render-data root-shape)
        style-markup (render-data style-shape)]
    (t/is (str/includes? attrs-markup "penpot:svg-import"))
    (t/is (str/includes? attrs-markup "stroke-style"))
    (t/is (str/includes? attrs-markup "penpot:svg-style"))
    (t/is (str/includes? attrs-markup "fill:red"))
    (t/is (not (str/includes? attrs-markup "href")))
    (t/is (str/includes? attrs-markup "linearGradient"))
    (t/is (not (str/includes? attrs-markup "evil")))
    (t/is (not (str/includes? attrs-markup "javascript:")))
    (t/is (not (str/includes? attrs-markup "alert(2)")))
    (t/is (not (str/includes? attrs-markup "body")))
    (t/is (str/includes? raw-markup "penpot:svg-content"))
    (t/is (not (str/includes? raw-markup "alert(3)")))
    (t/is (not (str/includes? root-markup "penpot:svg-content")))
    (t/is (not (str/includes? root-markup "alert(4)")))
    (t/is (not (str/includes? style-markup "penpot:svg-content")))
    (t/is (not (str/includes? style-markup "body")))
    (t/is (not (str/includes? style-markup "color: red")))))

(defn- next-immediate
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- ^:async render-svg-elements
  [shapes]
  (let [errors    (atom [])
        on-error  (fn [error _info] (swap! errors conj error))
        window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        container (.getElementById (.-document window) "root")
        root      (rdc/createRoot container #js {:onUncaughtError on-error
                                                 :onCaughtError on-error
                                                 :onRecoverableError on-error})
        previous  (.-window js/globalThis)]
    (set! (.-window js/globalThis) window)
    (try
      (let [markups (atom [])]
        (doseq [shape shapes]
          (rd/flushSync
           (fn []
             (.render root (mf/element svg-raw/svg-element* #js {:shape shape
                                                                 :children nil}))))
          (swap! markups conj (.-innerHTML container)))
        (let [result {:errors @errors :markups @markups}]
          (rd/flushSync #(.unmount root))
          (await (next-immediate))
          result))
      (finally
        (set! (.-window js/globalThis) previous)))))

(t/deftest ^:async svg-element-keeps-hooks-when-tag-changes
  (let [safe-shape   (base-shape :svg-raw
                                 {:content {:tag :g
                                            :attrs {}
                                            :content []}})
        unsafe-shape (base-shape :svg-raw
                                 {:content {:tag :script
                                            :attrs {:on-click "alert(1)"}
                                            :content []}})
        {:keys [errors markups]} (await (render-svg-elements [safe-shape
                                                              unsafe-shape
                                                              safe-shape]))]
    (t/is (empty? (map #(.-message %) errors)))
    (t/is (str/includes? (first markups) "<g"))
    (t/is (= "" (second markups)))
    (t/is (str/includes? (nth markups 2) "<g"))
    (t/is (not (str/includes? (str/join "\n" markups) "alert(1)")))))
