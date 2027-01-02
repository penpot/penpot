;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.workspace-libraries-test
  (:require
   ["react-dom/server" :as rds]
   [app.common.data :as d]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.context :as ctx]
   [app.main.ui.hooks :as hooks]
   [app.main.ui.workspace.libraries :as wl]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(defn- lib
  "A linked library; `connected-to` lists the ids of the files using it."
  [id indirect? connected-to]
  {:id id :name (name id) :is-indirect indirect? :connected-to connected-to})

(defn- summarize
  [libraries]
  (mapv (juxt :id :nested? :parent-name) libraries))

(t/deftest sort-linked-libraries-cycle-with-direct-root
  ;; file -> App, Foundations; App -> Foundations;
  ;; Foundations <-> Comments (cycle, as left by an import)
  (let [libraries [(lib :foundations false [:file :app :comments])
                   (lib :app false [:file])
                   (lib :comments true [:foundations])]
        result    (wl/sort-linked-libraries libraries)]
    (t/is (= [[:app false nil]
              [:foundations false nil]
              [:comments true "foundations"]]
             (summarize result)))
    (t/is (= (count libraries) (count result)))))

(t/deftest sort-linked-libraries-cycle-without-root
  ;; The direct flag is still unknown (nil) while the shared files load,
  ;; so both libraries are only reachable through the cycle. `:app` is
  ;; not a linked library, so it is ignored as a parent.
  (let [libraries [(lib :foundations nil [:app :comments])
                   (lib :comments nil [:foundations])]
        result    (wl/sort-linked-libraries libraries)]
    (t/is (= [[:comments false nil]
              [:foundations true "comments"]]
             (summarize result)))
    (t/is (= (count libraries) (count result)))))

(t/deftest sort-linked-libraries-cycle-of-three-without-root
  ;; a -> b -> c -> a, all indirect: no root, nothing is lost
  (let [libraries [(lib :c true [:b])
                   (lib :b true [:a])
                   (lib :a true [:c])]
        result    (wl/sort-linked-libraries libraries)]
    (t/is (= [[:a false nil]
              [:b true "a"]
              [:c true "b"]]
             (summarize result)))
    (t/is (= (count libraries) (count result)))))

(t/deftest sort-linked-libraries-deep-chain
  ;; file -> a -> b -> c
  (let [libraries [(lib :c true [:b])
                   (lib :b true [:a])
                   (lib :a false [:file])]]
    (t/is (= [[:a false nil]
              [:b true "a"]
              [:c true "b"]]
             (summarize (wl/sort-linked-libraries libraries))))))

(t/deftest sort-linked-libraries-diamond
  ;; a -> b, c; b -> d; c -> d: d is listed once, under its first parent
  (let [libraries [(lib :d true [:b :c])
                   (lib :c true [:a])
                   (lib :b true [:a])
                   (lib :a false [:file])]
        result    (wl/sort-linked-libraries libraries)]
    (t/is (= [[:a false nil]
              [:b true "a"]
              [:d true "b"]
              [:c true "a"]]
             (summarize result)))
    (t/is (= (count libraries) (count result)))))

(t/deftest sort-linked-libraries-self-dependency
  (let [libraries [(lib :a true [:a])]]
    (t/is (= [[:a false nil]]
             (summarize (wl/sort-linked-libraries libraries))))))

(t/deftest sort-linked-libraries-parent-not-linked
  ;; The only user of each library is not a linked library, so both are roots
  (let [libraries [(lib :b true [:other])
                   (lib :a true [:file])]]
    (t/is (= [[:a false nil]
              [:b false nil]]
             (summarize (wl/sort-linked-libraries libraries))))))

(t/deftest sort-linked-libraries-without-dependencies
  ;; Before get-team-shared-files answers, all libraries are flat
  (let [libraries [(lib :b true nil)
                   (lib :a false nil)]]
    (t/is (= [[:a false nil]
              [:b false nil]]
             (summarize (wl/sort-linked-libraries libraries))))))

(defn- disconnect-hints
  "The disconnect hint of every library, by id, once sorted as the
  Libraries modal shows them."
  [libraries]
  (let [sorted (wl/sort-linked-libraries libraries)
        by-id  (d/index-by :id sorted)]
    (into {} (map (juxt :id #(wl/library-disconnect-hint % by-id))) sorted)))

(t/deftest library-disconnect-hint-none-when-no-linked-library-uses-it
  ;; Only the file uses it, so the user can disconnect it
  (t/is (= {:a nil}
           (disconnect-hints [(lib :a false [:file])]))))

(t/deftest library-disconnect-hint-nested-library-is-inherited-from-its-parent
  ;; file -> a -> b: b stays while a is connected
  (t/is (= {:a nil
            :b {:reason :inherited :library-name "a" :removable ["a"]}}
           (disconnect-hints [(lib :a false [:file])
                              (lib :b true [:a])]))))

(t/deftest library-disconnect-hint-direct-library-is-used-by-another-one
  ;; file -> a, b; a -> b: b is linked directly but a needs it
  (t/is (= {:a nil
            :b {:reason :used-by :library-name "a" :removable ["a"]}}
           (disconnect-hints [(lib :a false [:file])
                              (lib :b false [:file :a])]))))

(t/deftest library-disconnect-hint-names-the-first-user-by-name
  (t/is (= {:c {:reason :used-by :library-name "a" :removable ["a" "b"]}
            :a nil
            :b nil}
           (disconnect-hints [(lib :c false [:file :b :a])
                              (lib :b false [:file])
                              (lib :a false [:file])]))))

(t/deftest library-disconnect-hint-ignores-users-that-are-not-linked
  ;; `other` uses a, but it is not one of the file's libraries
  (t/is (= {:a nil}
           (disconnect-hints [(lib :a false [:file :other])]))))

(t/deftest library-disconnect-hint-shared-dependency-lists-every-removable-parent
  ;; file -> a, b; a -> c; b -> c: disconnecting a alone leaves c linked
  ;; through b, so both have to go
  (t/is (= {:a nil
            :b nil
            :c {:reason :inherited :library-name "a" :removable ["a" "b"]}}
           (disconnect-hints [(lib :a false [:file])
                              (lib :b false [:file])
                              (lib :c true [:a :b])]))))

(t/deftest library-disconnect-hint-deep-chain-points-to-the-removable-library
  ;; file -> a -> b -> c: b is nested too and has no button, so the
  ;; removal step names a, the only library the user can disconnect
  (t/is (= {:a nil
            :b {:reason :inherited :library-name "a" :removable ["a"]}
            :c {:reason :inherited :library-name "b" :removable ["a"]}}
           (disconnect-hints [(lib :c true [:b])
                              (lib :b true [:a])
                              (lib :a false [:file])]))))

(t/deftest library-disconnect-hint-lists-a-directly-linked-intermediate-library
  ;; file -> a, b; a -> b -> c: disconnecting a leaves the direct link to b,
  ;; which keeps c, so b has to go as well. b only becomes removable once a is gone.
  (t/is (= {:a nil
            :b {:reason :used-by :library-name "a" :removable ["a"]}
            :c {:reason :inherited :library-name "b" :removable ["a" "b"]}}
           (disconnect-hints [(lib :a false [:file])
                              (lib :b false [:file :a])
                              (lib :c true [:b])]))))

(t/deftest library-disconnect-hint-cycle-falls-back-to-the-parent
  ;; a <-> b, nothing removable: name the parent rather than nothing
  (t/is (= {:a {:reason :used-by :library-name "b" :removable ["b"]}
            :b {:reason :inherited :library-name "a" :removable ["a"]}}
           (disconnect-hints [(lib :a true [:b])
                              (lib :b true [:a])]))))

(t/deftest disconnect-hint-segments-highlight-every-library-name
  (t/is (= [[:text "Connected through "]
            [:name "App"]
            [:text ". To remove it, disconnect "]
            [:name "App"]
            [:text ", "]
            [:name "Brand"]
            [:text "."]]
           (wl/disconnect-hint-segments
            "Connected through %s. To remove it, disconnect %s."
            "App"
            ["App" "Brand"]))))

(t/deftest disconnect-hint-segments-keep-the-text-after-the-last-name
  (t/is (= [[:text "Used by "]
            [:name "a"]
            [:text ". To remove it, disconnect "]
            [:name "b"]
            [:text " first."]]
           (wl/disconnect-hint-segments
            "Used by %s. To remove it, disconnect %s first."
            "a"
            ["b"]))))

(defn- render-token-sources
  [data library]
  (let [previous @st/state
        load-id  (uuid/next)
        library  (merge {:library-of (:id data) :library-link-id [load-id (uuid/next)]} library)]
    (try
      (reset! st/state {:current-file-id (:id data) :workspace-load-id load-id})
      (with-redefs [cf/flags #{:token-lib-sync}
                    refs/workspace-data (atom data)
                    hooks/use-portal-container (fn ([] nil) ([_] nil))
                    i18n/tr (mock/stub (fn [key & _] key))]
        (rds/renderToStaticMarkup
         (mf/html [:> (mf/provider ctx/current-file-id) {:value (:id data)}
                   [:> @#'wl/file-tab* {:linked-libraries {(:id library) library}
                                        :shared-libraries {}}]])))
      (finally (reset! st/state previous)))))

(t/deftest marked-and-stale-sources-keep-the-label-and-local-switch-only
  (let [id      (uuid/next)
        local   {:id (uuid/next)}
        tokens  (ctob/add-set (ctob/make-tokens-lib) (ctob/make-token-set :name "Brand"))
        library {:id id :name "Library" :data {:id id :tokens-lib tokens}}
        action  "workspace.libraries.set-as-tokens-source"]
    (t/is (str/includes? (render-token-sources local library) action))
    (doseq [unavailable [(assoc library :deleted-at (js/Date.))
                         (assoc library :library-link-id [(uuid/next) (uuid/next)])]]
      (let [configured (render-token-sources (assoc local :tokens-source id) unavailable)]
        (t/is (not (str/includes? (render-token-sources local unavailable) action)))
        (t/is (str/includes? configured "workspace.libraries.tokens-source"))
        (t/is (str/includes? configured action))))))
