;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.runner
  "Adds the experiments' frontend tests to the frontend's test runner,
  which lists its namespaces: it requires each and names it in
  `test-namespaces`. Common's JVM runner finds tests by folder and needs
  nothing."
  (:require
   [clojure.string :as str]
   [kitchen.override :as override]
   [rewrite-clj.node :as n]
   [rewrite-clj.zip :as z]))

(def runner-path
  "frontend/test/frontend_tests/runner.cljs")

(def test-folder
  "The folder of the experiments' frontend tests in the woven tree."
  "frontend/test/exp/")

(defn get-test-namespace
  "The namespace of the test file at `path`, or nil when it isn't one of
  the experiments' frontend tests or their generated conformance
  suites."
  [path]
  (when-let [[_ base] (re-matches #"frontend/test/((?:exp|kitchen_conformance)/.+_test)\.clj[cs]" path)]
    (-> base (str/replace "/" ".") (str/replace "_" "-"))))

(defn- find-test-namespaces
  [zloc]
  (->> (iterate z/right zloc)
       (take-while some?)
       (filter #(and (= :list (z/tag %))
                     (= 'def (some-> % z/down z/sexpr))
                     (= 'test-namespaces (some-> % z/down z/right z/sexpr))))
       (first)))

(defn add-test-namespaces
  "Returns the runner's source `text` requiring `namespaces` and running
  them."
  [text namespaces]
  (let [text    (override/add-requires text namespaces)
        def-loc (find-test-namespaces (z/of-string text))
        _       (when-not def-loc
                  (throw (ex-info "the frontend test runner has no test-namespaces" {})))
        vec-loc (-> def-loc z/down z/right z/right)]
    (z/root-string
     (reduce (fn [loc ns-name]
               (-> loc
                   (z/append-child* (n/newlines 1))
                   (z/append-child* (n/spaces 3))
                   (z/append-child* (n/quote-node (n/token-node (symbol ns-name))))))
             vec-loc
             namespaces))))
