;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.conformance-test
  (:require
   [clojure.edn :as edn]
   [clojure.test :as t]
   [kitchen.conformance :as conformance]))

(defn- manifest
  [id & {:keys [data requires targets]}]
  {:id id
   :data data
   :requires (vec requires)
   :overrides (mapv (fn [target] {:target target :with (str "exp." id ".x/y") :hash "0"}) targets)})

(def ^:private manifests
  [(manifest "notes" :data "exp.notes.data")
   (manifest "list" :requires ["notes"] :targets ["app.a/panel*"])
   (manifest "marks" :targets ["app.a/panel*" "app.b/menu*"])
   (manifest "alone" :data "exp.alone.data" :targets ["app.c/other*"])])

(defn- read-forms
  [source]
  (let [reader (java.io.PushbackReader. (java.io.StringReader. source))]
    (->> (repeatedly #(edn/read {:eof ::eof} reader))
         (take-while #(not= ::eof %))
         (vec))))

(t/deftest only-experiments-with-data-get-a-suite
  (t/is (= ["common/test/kitchen_conformance/alone_test.cljc"
            "common/test/kitchen_conformance/notes_test.cljc"]
           (keys (conformance/generate-tests manifests)))))

(t/deftest a-suite-calls-every-check-with-its-experiment
  (let [[ns-form fixture & tests] (read-forms (conformance/generate-test {:id "shape-notes"}))]
    (t/is (= 'kitchen-conformance.shape-notes-test (second ns-form)))
    (t/is (= '(t/use-fixtures :each thi/test-fixture) fixture))
    (t/is (= '[(t/deftest shape-attrs (conformance/check-shape-attrs :shape-notes))
               (t/deftest page-attrs (conformance/check-page-attrs :shape-notes))
               (t/deftest change-types (conformance/check-change-types :shape-notes))
               (t/deftest text-attrs (conformance/check-text-attrs :shape-notes))
               (t/deftest fill-attrs (conformance/check-fill-attrs :shape-notes))
               (t/deftest shape-types (conformance/check-shape-types :shape-notes))
               (t/deftest asset-types (conformance/check-asset-types :shape-notes))
               (t/deftest other-users (conformance/check-other-users :shape-notes))]
             tests))))

(t/deftest only-experiments-with-commands-or-migrations-get-a-backend-suite
  (let [labels    {:id "comment-labels" :backend-entries ["exp.comment-labels.rpc"]}
        reactions {:id "reactions" :backend-entries [] :migrations "backend/src/exp/reactions/migrations"}
        plain     {:id "plain" :backend-entries []}]
    (t/is (= ["backend/test/kitchen_conformance/comment_labels_backend_test.clj"
              "backend/test/kitchen_conformance/reactions_backend_test.clj"]
             (keys (conformance/generate-backend-tests [labels reactions plain]))))))

(t/deftest a-backend-suite-calls-every-backend-check
  (let [forms (read-forms (conformance/generate-backend-test {:id "comment-labels"}))]
    (t/is (= 'kitchen-conformance.comment-labels-backend-test (second (first forms))))
    (t/is (= '[(t/deftest commands (conformance/check-commands :comment-labels))
               (t/deftest params (conformance/check-params :comment-labels))
               (t/deftest migrations (conformance/check-migrations :comment-labels))]
             (filterv #(= 't/deftest (first %)) forms)))))

(t/deftest experiments-with-a-plugin-entry-get-a-plugin-suite
  (t/is (= ["frontend/test/kitchen_conformance/notes_in_plugins_plugin_test.cljs"]
           (keys (conformance/generate-plugin-tests [{:id "notes-in-plugins" :plugin-entry "exp.notes-in-plugins.plugin"}
                                                     {:id "plain"}]))))
  (let [forms (read-forms (conformance/generate-plugin-test {:id "notes-in-plugins"}))]
    (t/is (= 'kitchen-conformance.notes-in-plugins-plugin-test (second (first forms))))
    (t/is (= '(t/deftest plugin-api (conformance/check-plugin-api :notes-in-plugins))
             (last forms)))))

(t/deftest a-suite-path-uses-underscores
  (t/is (= "common/test/kitchen_conformance/layer_bookmarks_test.cljc"
           (conformance/get-test-path "layer-bookmarks"))))

(t/deftest closure-adds-requirements-in-registry-order
  (t/is (= ["notes" "list" "marks"]
           (conformance/get-closure manifests ["marks" "list"])))
  (t/is (= ["alone"] (conformance/get-closure manifests ["alone"]))))

(t/deftest pairs-share-a-target-or-a-requirement
  (t/is (= [{:ids ["notes" "list"]
             :closure ["notes" "list"]
             :reasons ["list requires notes"]}
            {:ids ["list" "marks"]
             :closure ["notes" "list" "marks"]
             :reasons ["both override app.a/panel*"]}]
           (conformance/get-pairs manifests))))

(t/deftest pairs-print-a-line-each
  (t/is (= (str "notes list\tnotes list\tlist requires notes\n"
                "list marks\tnotes list marks\tboth override app.a/panel*\n")
           (conformance/format-pairs (conformance/get-pairs manifests)))))
