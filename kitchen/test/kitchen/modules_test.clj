;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.modules-test
  (:require
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :as t]
   [kitchen.helpers :as h]
   [kitchen.modules :as modules]))

(defn- read-shadow
  [text]
  (edn/read-string {:readers {'shadow/env identity}} text))

(t/deftest core-modules-are-those-of-the-main-build
  (t/is (= ["shared" "main-workspace"] (modules/get-core-modules h/shadow-cljs))))

(t/deftest modules-are-added-to-the-main-build
  (let [text (modules/add-modules h/shadow-cljs [["motion" [{:name "export"
                                                             :entries ["exp.motion.export"]
                                                             :depends-on ["shared" "main-workspace"]}
                                                            {:name "encoders"
                                                             :entries ["exp.motion.encoders"]
                                                             :depends-on ["export"]}]]
                                                 ["tilt" [{:name "panel" :entries ["exp.tilt.panel"] :depends-on []}]]])
        data (read-shadow text)]
    (t/is (= {:entries '[exp.motion.export] :depends-on #{:shared :main-workspace}}
             (get-in data [:builds :main :modules :exp-motion-export])))
    (t/is (= {:entries '[exp.motion.encoders] :depends-on #{:exp-motion-export}}
             (get-in data [:builds :main :modules :exp-motion-encoders])))
    (t/is (= {:entries '[exp.tilt.panel] :depends-on #{:shared}}
             (get-in data [:builds :main :modules :exp-tilt-panel])))
    (t/is (= {:worker {:entries '[app.worker]}} (get-in data [:builds :worker :modules])))
    (t/is (str/includes? text "#shadow/env [\"HTTP_PORT\" :as :int :default 3448]"))
    (t/is (str/includes? text ";; the workspace\n"))))

(t/deftest without-modules-the-file-stays-as-written
  (t/is (= h/shadow-cljs (modules/add-modules h/shadow-cljs []))))

(t/deftest module-problems
  (let [problems (vec (modules/get-problems "motion"
                                            [{:name "export" :entries ["exp.motion.export" "app.main.ui"] :depends-on ["shared" "nowhere"]}
                                             {:name "loop" :entries ["exp.motion.missing"] :depends-on ["loop"]}
                                             {:name "empty" :entries [] :depends-on []}]
                                            ["shared" "main-workspace"]
                                            #{"exp.motion.export"}))]
    (t/is (= ["frontend.modules export: the entry app.main.ui must start with exp.motion."
              "frontend.modules export: it depends on nowhere, which is neither one of core's modules nor one of its own"
              "frontend.modules loop: the entry exp.motion.missing has no source file"
              "frontend.modules loop: it depends on itself"
              "frontend.modules empty: it needs at least one entry"]
             problems))))
