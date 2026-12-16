;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.kitchen-plugins-test
  (:require
   [app.kitchen.plugins :as kp]
   [app.kitchen.runtime :as kr]
   [app.util.object :as obj]
   [cljs.test :as t :include-macros true]))

(def ^:private contributions
  [{:experiment :notes-in-plugins
    :plugin {:context (fn [plugin-id] #js {:plugin plugin-id})
             :shape (fn [plugin-id file-id page-id id]
                      #js {:ids #js [plugin-id file-id page-id id]})}}
   {:experiment :shape-only
    :plugin {:shape (fn [_ _ _ id] #js {:id id})}}])

(defn- with-active
  [active f]
  (kr/use-experiments active)
  (try
    (f)
    (finally
      (kr/use-experiments nil))))

(defn- create-context
  [plugin-id]
  #js {:plugin plugin-id})

(defn- shape-proxy
  [plugin-id file-id page-id id]
  #js {"$plugin" plugin-id "$file" file-id "$page" page-id "$id" id})

(t/deftest property-names-are-camel-case
  (t/is (= "notesInPlugins" (kp/get-property-name :notes-in-plugins))))

(t/deftest the-context-gets-the-active-experiments
  (with-active {:notes-in-plugins :default}
    (fn []
      (let [create (kp/extend-create-context create-context contributions)
            ^js experiments (obj/get (create "plugin-1") "experiments")]
        (t/is (= "plugin-1" (obj/get (obj/get experiments "notesInPlugins") "plugin")))
        (t/is (not (obj/contains? experiments "shapeOnly")))))))

(t/deftest an-inactive-experiment-throws
  (with-active {}
    (fn []
      (let [create (kp/extend-create-context create-context contributions)
            ^js experiments (obj/get (create "plugin-1") "experiments")]
        (t/is (thrown-with-msg? js/Error #"notes-in-plugins is not active"
                                (obj/get experiments "notesInPlugins")))))))

(t/deftest shapes-get-their-ids
  (with-active {:notes-in-plugins :default :shape-only :default}
    (fn []
      (let [proxy (kp/extend-shape-proxy shape-proxy contributions)
            ^js experiments (obj/get (proxy "p" "f" "pg" "s") "experiments")]
        (t/is (= ["p" "f" "pg" "s"]
                 (vec (obj/get (obj/get experiments "notesInPlugins") "ids"))))
        (t/is (= "s" (obj/get (obj/get experiments "shapeOnly") "id")))))))

(t/deftest a-proxy-extended-twice-keeps-one-member
  (with-active {:shape-only :default}
    (fn []
      (let [proxy  (kp/extend-shape-proxy shape-proxy contributions)
            proxy2 (kp/extend-shape-proxy (fn [& args] (apply proxy args)) contributions)]
        (t/is (= "s" (-> (proxy2 "p" "f" "pg" "s")
                         (obj/get "experiments")
                         (obj/get "shapeOnly")
                         (obj/get "id"))))))))

(t/deftest nothing-changes-without-contributions
  (t/is (identical? create-context (kp/extend-create-context create-context [])))
  (t/is (identical? shape-proxy (kp/extend-shape-proxy shape-proxy []))))
