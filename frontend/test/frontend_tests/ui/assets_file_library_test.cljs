;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.assets-file-library-test
  (:require
   ["react-dom/server" :as rds]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.variants :as cthv]
   [app.common.uuid :as uuid]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.ui.context :as ctx]
   [app.main.ui.hooks :as hooks]
   [app.main.ui.workspace.sidebar.assets.common :as cmm]
   [app.main.ui.workspace.sidebar.assets.components :as components]
   [app.main.ui.workspace.sidebar.assets.file-library :as file-library]
   [app.main.ui.workspace.sidebar.options.menus.component :as menu]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [clojure.string :as cstr]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(defn- translate
  ([key]
   (if (= key "workspace.assets.open-library")
     "Open library file"
     key))
  ([key & args]
   (str/join "|" (into [key] args))))

(defn- library-state
  [file-id library-id team-id page-id color-id]
  {:router #{:workspace}
   :current-team-id team-id
   :current-file-id file-id
   :workspace-assets {:open-status {library-id {:library true :colors true}}}
   :files {file-id {:id file-id}
           library-id {:id library-id
                       :name "Shared library"
                       :data {:pages [page-id]
                              :colors {color-id {:id color-id
                                                 :name "Brand red"
                                                 :color "#ff0000"
                                                 :opacity 1}}}}}})

(defn- render-library
  [state team-id {:keys [file is-local filters]}]
  (let [previous @st/state]
    (try
      (reset! st/state state)
      (with-redefs [i18n/tr translate
                    hooks/use-portal-container (fn ([] nil) ([_] nil))]
        (rds/renderToStaticMarkup
         (mf/html [:> (mf/provider ctx/current-team-id) {:value team-id}
                   [:> (mf/provider cmm/assets-toggle-list-style) {:value identity}
                    [:> file-library/file-library* {:file file
                                                    :is-local is-local
                                                    :is-default-open true
                                                    :is-tokens-source false
                                                    :filters filters}]]])))
      (finally
        (reset! st/state previous)))))

(defn- render-props
  [file is-local]
  {:file file
   :is-local is-local
   :filters {:section "colors" :term "Brand red"}})

(t/deftest an-active-library-shows-its-assets-and-open-link
  (let [team-id    (uuid/next)
        file-id    (uuid/next)
        library-id (uuid/next)
        page-id    (uuid/next)
        color-id   (uuid/next)
        data       {:pages [page-id]
                    :colors {color-id {:id color-id
                                       :name "Brand red"
                                       :color "#ff0000"
                                       :opacity 1}}}
        file       {:id library-id
                    :name "Shared library"
                    :data data}
        state      (assoc-in (library-state file-id library-id team-id page-id color-id)
                             [:files library-id :data] data)
        expected   (rt/resolve-uri #{:workspace} :workspace
                                   {:team-id team-id
                                    :file-id library-id
                                    :page-id page-id})
        markup     (render-library state team-id (render-props file false))
        anchor     (re-find #"<a[^>]*aria-label=\"Open library file\"[^>]*>" markup)
        href       (some->> anchor (re-find #"href=\"([^\"]+)\"") second)]
    (t/is (str/includes? markup "Shared library"))
    (t/is (str/includes? markup "Brand red"))
    (t/is (some? anchor))
    (t/is (= expected (some-> href
                              (cstr/replace "&quot;" "\"")
                              (cstr/replace "&amp;" "&"))))))

(t/deftest a-marked-library-shows-its-assets-without-the-open-link
  (let [team-id    (uuid/next)
        file-id    (uuid/next)
        library-id (uuid/next)
        page-id    (uuid/next)
        color-id   (uuid/next)
        data       {:pages [page-id]
                    :colors {color-id {:id color-id
                                       :name "Brand red"
                                       :color "#ff0000"
                                       :opacity 1}}}
        file       {:id library-id
                    :name "Shared library"
                    :deleted-at (js/Date. 1000)
                    :data data}
        state      (-> (library-state file-id library-id team-id page-id color-id)
                       (assoc-in [:files library-id :deleted-at] (js/Date. 1000))
                       (assoc-in [:files library-id :data] data))
        markup     (render-library state team-id (render-props file false))]
    (t/is (str/includes? markup "Shared library"))
    (t/is (str/includes? markup "Brand red"))
    (t/is (not (str/includes? markup "Open library file")))
    (t/is (not (re-find #"<a\b" markup)))
    (t/is (not (re-find #"href=\"[^\"]*screen=workspace" markup)))))

(t/deftest a-local-library-keeps-its-assets-without-the-open-link
  (let [team-id    (uuid/next)
        file-id    (uuid/next)
        page-id    (uuid/next)
        color-id   (uuid/next)
        data       {:pages [page-id]
                    :colors {color-id {:id color-id
                                       :name "Brand red"
                                       :color "#ff0000"
                                       :opacity 1}}}
        file       {:id file-id
                    :name "Current file"
                    :data data}
        state      (assoc-in (library-state file-id file-id team-id page-id color-id)
                             [:files file-id :data] data)
        markup     (render-library state team-id (render-props file true))]
    (t/is (str/includes? markup "Brand red"))
    (t/is (not (str/includes? markup "Open library file")))
    (t/is (not (re-find #"<a\b" markup)))
    (t/is (not (re-find #"href=\"[^\"]*screen=workspace" markup)))))

(mf/defc component-actions*
  [{:keys [shapes]}]
  [:span (str/join " " (map :title (cmm/use-components-menu-entries shapes)))])

(defn- render-actions
  [file library shapes]
  (let [previous @st/state
        load-id  (uuid/next)
        library  (merge {:library-of (:id file) :library-link-id [load-id (uuid/next)]} library)]
    (try
      (reset! st/state {:current-file-id (:id file) :workspace-load-id load-id
                        :files {(:id file) file (:id library) library}})
      (with-redefs [i18n/tr translate]
        (rds/renderToStaticMarkup
         (mf/html [:> (mf/provider ctx/current-file-id) {:value (:id file)}
                   [:> (mf/provider ctx/current-page-id) {:value (cthf/current-page-id file)}
                    [:> component-actions* {:shapes shapes}]]])))
      (finally (reset! st/state previous)))))

(t/deftest marked-copy-keeps-reset-but-not-show-or-update-main
  (let [library (-> (cthf/sample-file :library :is-shared true)
                    (ctho/add-simple-component :lib-c :main :child))
        file    (-> (cthf/sample-file :file1)
                    (cthc/instantiate-component :lib-c :copy :library library)
                    (cths/update-shape :copy :touched #{:name-group}))
        copies  [(cths/get-shape file :copy)]
        active  (render-actions file library copies)
        marked  (render-actions file (assoc library :deleted-at (js/Date.)) copies)]
    (t/is (str/includes? active "show-main"))
    (t/is (str/includes? active "update-main"))
    (t/is (not (str/includes? marked "show-main")))
    (t/is (not (str/includes? marked "update-main")))
    (t/is (str/includes? marked "reset-overrides"))))

(t/deftest a-mixed-selection-requires-every-main-to-be-restorable
  (let [library (-> (cthf/sample-file :library :is-shared true)
                    (ctho/add-simple-component :lib-c :main :child))
        file    (-> (cthf/sample-file :file1)
                    (ctho/add-simple-component :local-c :local :local-child)
                    (cthc/instantiate-component :local-c :local-copy)
                    (cthc/instantiate-component :lib-c :copy :library library)
                    (cthc/update-component :local-c {:deleted true}))
        library (cthc/update-component library :lib-c {:deleted true})
        copies  [(cths/get-shape file :local-copy) (cths/get-shape file :copy)]
        marked  (assoc library :deleted-at (js/Date.))]
    (t/is (str/includes? (render-actions file library copies) "restore-main"))
    (t/is (str/includes? (render-actions file library [(second copies)]) "restore-main"))
    (doseq [unavailable [(dissoc library :data)
                         (assoc library :library-link-id [(uuid/next) (uuid/next)])
                         (assoc library :library-of (uuid/next))]]
      (t/is (not (str/includes? (render-actions file unavailable [(second copies)]) "restore-main")))
      (t/is (not (str/includes? (render-actions file unavailable copies) "restore-main")))
      (t/is (str/includes? (render-actions file unavailable [(first copies)]) "restore-main")))
    (t/is (str/includes? (render-actions file marked [(first copies)]) "restore-main"))
    (t/is (not (str/includes? (render-actions file marked copies) "restore-main")))))

(defn- render-variant-warning
  [library]
  (with-redefs [i18n/tr translate
                hooks/use-portal-container (fn ([] nil) ([_] nil))]
    (rds/renderToStaticMarkup
     (mf/html [:> menu/component-variant-copy*
               {:current-file-id (uuid/next)
                :component-file library
                :components [(get-in library [:data :components (cthi/id :c1)])]
                :shapes [{:component-file (:id library)}]}]))))

(t/deftest duplicated-variants-in-trash-keep-the-warning-without-navigation
  (let [library (-> (cthf/sample-file :library)
                    (cthv/add-variant :set :c1 :main1 :c2 :main2)
                    (cthc/update-component :c2 {:variant-properties [{:name "Property 1" :value "Value1"}]}))
        marked  (render-variant-warning (assoc library :deleted-at (js/Date.)))]
    (t/is (str/includes? (render-variant-warning library) "duplicated.copy.locate"))
    (t/is (str/includes? marked "duplicated.copy.title"))
    (t/is (not (str/includes? marked "duplicated.copy.locate")))))

(t/deftest malformed-variants-in-trash-keep-the-warning-without-navigation
  (let [library (-> (cthf/sample-file :library)
                    (cthv/add-variant :set :c1 :main1 :c2 :main2)
                    (cths/update-shape :main1 :variant-error true))
        marked  (render-variant-warning (assoc library :deleted-at (js/Date.)))]
    (t/is (str/includes? (render-variant-warning library) "malformed.locate"))
    (t/is (str/includes? marked "malformed.copy"))
    (t/is (not (str/includes? marked "malformed.locate")))))

(mf/defc asset-options*
  [{:keys [options]}]
  [:span (str/join " " (keep :id options))])

(defn- render-component-assets
  [file]
  (let [team-id   (uuid/next)
        state     {:router #{:workspace}
                   :current-team-id team-id
                   :current-file-id (uuid/next)
                   :files {(:id file) file}}
        item      components/components-item*
        handlers  (atom [])]
    (with-redefs [cmm/assets-context-menu* asset-options*
                  components/components-item*
                  (fn [props]
                    (let [^js element (item props)]
                      (swap! handlers conj (some? (.-onDoubleClick ^js (.-props element))))
                      nil))]
      (let [markup (render-library state team-id {:file file :is-local false
                                                  :filters {:section "components" :term "Button"}})]
        {:show-main (str/includes? markup "assets-show-main-component")
         :double-click @handlers}))))

(t/deftest assets-remove-both-navigation-actions-but-keep-the-component
  (let [file (-> (cthf/sample-file :library :is-shared true)
                 (ctho/add-simple-component :lib-c :main :child)
                 (cthc/update-component :lib-c {:name "Button"}))]
    (t/is (= {:show-main true :double-click [true]} (render-component-assets file)))
    (t/is (= {:show-main false :double-click [false]}
             (render-component-assets (assoc file :deleted-at (js/Date.)))))))
