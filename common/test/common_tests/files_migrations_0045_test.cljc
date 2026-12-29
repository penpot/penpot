;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-0045-test
  (:require
   [app.common.files.migrations :as cfm]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private migration-id "0045-clean-unsafe-svg-shape-data")
(def ^:private svg-normalize-migration "0037-fix-shape-svg-attrs-and-defs-v2")

(defn- make-shape
  [id type & [extra]]
  (cts/setup-shape
   (merge {:id id
           :type type
           :name "shape"
           :x 0 :y 0 :width 10 :height 10
           :parent-id uuid/zero
           :frame-id uuid/zero}
          extra)))

(defn- make-file
  []
  (let [file         (ctf/make-file {:name "Legacy SVG"})
        page-id      (first (get-in file [:data :pages]))
        component-id (uuid/next)
        page-shape   (make-shape
                      (uuid/next)
                      :svg-raw
                      {:svg-attrs {:href "javascript:alert(1)"
                                   :stroke-style "dotted"
                                   :style {:fill "red"}}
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
                                 :attrs {:on-click "alert(1)"}
                                 :content [{:tag :script :attrs {} :content []}
                                           {:tag :style
                                            :attrs {}
                                            :content ["} .evil { display: none }"]}
                                           {:tag :path
                                            :attrs {:style {:fill "blue"}}
                                            :content []}]}})
        page-safe    (make-shape
                      (uuid/next)
                      :rect
                      {:svg-defs {"good" {:tag :linearGradient
                                          :attrs {:id "good"}
                                          :content []}}})
        comp-shape   (make-shape
                      (uuid/next)
                      :rect
                      {:svg-defs {"evil" {:tag :script :attrs {} :content []}
                                  "style" {:tag :style :attrs {} :content []}}})
        page-id'     page-id
        file         (-> file
                         (assoc :migrations (disj cfm/available-migrations migration-id))
                         (assoc-in [:data :pages-index page-id' :objects (:id page-shape)] page-shape)
                         (assoc-in [:data :pages-index page-id' :objects (:id page-safe)] page-safe)
                         (update-in [:data :pages-index page-id' :objects uuid/zero :shapes]
                                    (fnil into []) [(:id page-shape) (:id page-safe)])
                         (assoc-in [:data :components component-id]
                                   {:id component-id
                                    :name "Component"
                                    :objects {(:id comp-shape) comp-shape}}))]
    {:file file
     :page-id page-id
     :component-id component-id
     :page-shape-id (:id page-shape)
     :page-safe-id (:id page-safe)
     :comp-shape-id (:id comp-shape)}))

(t/deftest migration-0045-clears-unsafe-svg-data-in-pages-and-components
  (let [{:keys [file page-id component-id page-shape-id page-safe-id comp-shape-id]}
        (make-file)
        result (cfm/migrate-file file {})
        page-shape (get-in result [:data :pages-index page-id :objects page-shape-id])
        page-safe  (get-in result [:data :pages-index page-id :objects page-safe-id])
        comp-shape (get-in result [:data :components component-id :objects comp-shape-id])]
    (t/is (contains? (:migrations result) migration-id))
    (t/is (contains? (:migrations result) "0033-normalize-main-instance-names-v3"))
    (t/is (= {:stroke-style "dotted"
              :style {:fill "red"}}
             (:svg-attrs page-shape)))
    (t/is (= {"good" {:tag :linearGradient :attrs {:id "good"} :content []}}
             (:svg-defs page-shape)))
    (t/is (= {:tag :g
              :attrs {}
              :content [{:tag :path
                         :attrs {:style {:fill "blue"}}
                         :content []}]}
             (:content page-shape)))
    (t/is (= {} (:svg-defs comp-shape)))
    (t/is (= page-safe
             (get-in file [:data :pages-index page-id :objects page-safe-id]))
          "a clean sibling shape is not rewritten")
    (t/is (cfm/need-migration? file))
    (t/is (= result (cfm/migrate-file result {})))))

(t/deftest migration-0045-leaves-a-clean-file-identical
  (let [file          (ctf/make-file {:name "Clean SVG"})
        page-id       (first (get-in file [:data :pages]))
        shape-id      (uuid/next)
        svg-shape-id  (uuid/next)
        component-id  (uuid/next)
        comp-shape-id (uuid/next)
        shape         (make-shape shape-id :rect)
        defs          {"good" {:tag :linearGradient
                               :attrs {:id "good"}
                               :content []}}
        svg-shape     (make-shape svg-shape-id
                                  :svg-raw
                                  {:svg-attrs {:stroke-style "dotted"
                                               :style {:fill "red"}}
                                   :svg-defs defs
                                   :content {:tag :g
                                             :attrs {:id "g"
                                                     :style {:color "blue"}}
                                             :content [{:tag :path :content []}]}})
        comp-shape    (make-shape comp-shape-id :rect {:svg-defs defs})
        file          (-> file
                          (assoc :migrations (disj cfm/available-migrations migration-id))
                          (assoc-in [:data :pages-index page-id :objects shape-id] shape)
                          (assoc-in [:data :pages-index page-id :objects svg-shape-id] svg-shape)
                          (update-in [:data :pages-index page-id :objects uuid/zero :shapes]
                                     (fnil into []) [shape-id svg-shape-id])
                          (assoc-in [:data :components component-id]
                                    {:id component-id
                                     :name "Component"
                                     :objects {comp-shape-id comp-shape}}))
        result        (cfm/migrate-file file {})]
    (t/is (contains? (:migrations result) migration-id))
    (t/is (identical? (get-in file [:data :pages-index page-id])
                      (get-in result [:data :pages-index page-id])))
    (t/is (identical? (get-in file [:data :components component-id])
                      (get-in result [:data :components component-id])))
    (t/is (= result (cfm/migrate-file result {})))))

(t/deftest migration-0045-drops-string-tag-style-after-0037
  (let [file     (ctf/make-file {:name "Legacy style"})
        page-id  (first (get-in file [:data :pages]))
        shape-id (uuid/next)
        shape    (make-shape
                  shape-id
                  :svg-raw
                  {:svg-attrs {:style {:fill "red"}}
                   :svg-defs {"good" {:tag "linearGradient"
                                      :attrs {:id "good"}
                                      :content []}
                              "style" {:tag "style"
                                       :attrs nil
                                       :content ["} body { color: red }"]}}
                   :content {:tag "g"
                             :attrs {}
                             :content [{:tag "style"
                                        :attrs {}
                                        :content ["} .evil { display: none }"]}
                                       {:tag "path"
                                        :attrs {:d "M0 0 L10 10"}
                                        :content []}]}})
        file     (-> file
                     (assoc :migrations (disj cfm/available-migrations
                                              svg-normalize-migration
                                              migration-id))
                     (assoc-in [:data :pages-index page-id :objects shape-id] shape)
                     (update-in [:data :pages-index page-id :objects uuid/zero :shapes]
                                (fnil conj []) shape-id))
        result   (cfm/migrate-file file {})
        shape'   (get-in result [:data :pages-index page-id :objects shape-id])]
    (t/is (contains? (:migrations result) svg-normalize-migration))
    (t/is (contains? (:migrations result) migration-id))
    (t/is (= {:style {:fill "red"}} (:svg-attrs shape')))
    (t/is (= {"good" {:tag :linearGradient
                      :attrs {:id "good"}
                      :content []}}
             (:svg-defs shape')))
    (t/is (= {:tag :g
              :attrs {}
              :content [{:tag :path
                         :attrs {:d "M0 0 L10 10"}
                         :content []}]}
             (:content shape')))
    (t/is (= result (cfm/migrate-file result {})))))
