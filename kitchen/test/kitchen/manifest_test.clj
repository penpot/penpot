;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.manifest-test
  (:require
   [clojure.string :as str]
   [clojure.test :as t]
   [kitchen.manifest :as manifest]))

(def ^:private valid
  {:id "viewer-board-link"
   :name "Viewer board link"
   :description "Copy a link to the current board."
   :variants [{:id "default" :name "Default"}]
   :entries {:viewer "exp.viewer-board-link.viewer"}})

(defn- problems-mention?
  [manifest text]
  (some #(str/includes? % text) (manifest/get-problems manifest "viewer-board-link")))

(t/deftest parse-reads-every-field
  (t/is (= valid
           (manifest/parse (str "id: viewer-board-link\n"
                                "name: Viewer board link\n"
                                "description: Copy a link to the current board.\n"
                                "variants:\n"
                                "  - id: default\n"
                                "    name: Default\n"
                                "frontend:\n"
                                "  entries:\n"
                                "    viewer: exp.viewer-board-link.viewer\n")))))

(t/deftest valid-manifest-has-no-problems
  (t/is (empty? (manifest/get-problems valid "viewer-board-link"))))

(t/deftest id-must-be-hyphenated-lowercase
  (t/is (problems-mention? (assoc valid :id "Viewer_Board") "lowercase")))

(t/deftest id-must-match-the-registry
  (t/is (problems-mention? (assoc valid :id "other-id") "registry id")))

(t/deftest name-is-required
  (t/is (problems-mention? (dissoc valid :name) "name is missing")))

(t/deftest at-least-one-variant-is-required
  (t/is (problems-mention? (assoc valid :variants []) "at least one variant")))

(t/deftest variant-ids-are-unique
  (t/is (problems-mention? (assoc valid :variants [{:id "a" :name "A"} {:id "a" :name "B"}])
                           "unique")))

(t/deftest entries-use-known-areas
  (t/is (problems-mention? (assoc valid :entries {:render "exp.viewer-board-link.render"})
                           "areas")))

(t/deftest entry-namespaces-belong-to-the-experiment
  (t/is (problems-mention? (assoc valid :entries {:viewer "app.main.ui.viewer"})
                           "exp.viewer-board-link.")))

(t/deftest source-dir-replaces-hyphens
  (t/is (= "exp/viewer_board_link/" (manifest/get-source-dir "viewer-board-link"))))

(t/deftest namespace-paths-cover-cljs-and-cljc
  (t/is (= ["exp/viewer_board_link/viewer.cljs" "exp/viewer_board_link/viewer.cljc"]
           (manifest/get-namespace-paths "exp.viewer-board-link.viewer"))))
