;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.tokens.remapping-modal-test
  (:require
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.types.tokens-lib :as ctob]
   [app.main.ui.workspace.tokens.remapping-modal :as wtrm]
   [cljs.test :as t :include-macros true]))

(t/use-fixtures :each
  {:before cthi/reset-idmap!})

(def ^:private remap-reach @#'wtrm/remap-reach)

(defn- tokens-lib
  "A set `core` and a set `dark`, whose `color.accent` refers to
  `color.primary` of `core`."
  []
  (-> (ctob/make-tokens-lib)
      (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :core) :name "core"))
      (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :dark) :name "dark"))
      (ctob/add-token (cthi/id :core) (ctob/make-token {:name "color.primary" :type :color :value "#ff0000"}))
      (ctob/add-token (cthi/id :core) (ctob/make-token {:name "color.secondary" :type :color :value "{color.primary}"}))
      (ctob/add-token (cthi/id :core) (ctob/make-token {:name "color.tertiary" :type :color :value "{color.secondary}"}))
      (ctob/add-token (cthi/id :dark) (ctob/make-token {:name "color.accent" :type :color :value "{color.primary}"}))))

(t/deftest remap-reach-test
  (let [lib   (tokens-lib)
        reach (fn [renames picked] (remap-reach lib (cthi/id :core) renames picked))]
    (t/testing "a token another set refers to: the user picks the sets"
      (t/is (= {:choice? true :scope :all} (reach {"color.primary" "color.main"} :all)))
      (t/is (= {:choice? true :scope :active} (reach {"color.primary" "color.main"} :active)))
      (t/is (= {:choice? true :scope :set} (reach {"color.primary" "color.main"} :set))))
    (t/testing "a token only its own set refers to: the remap stays in the set"
      (t/is (= {:choice? false :scope :set} (reach {"color.secondary" "color.second"} :all))))
    (t/testing "a group with one token another set refers to"
      (t/is (= {:choice? true :scope :all}
               (reach {"color.primary" "brand.primary" "color.secondary" "brand.secondary"} :all))))
    (t/testing "without the renamed tokens (the tokenscript flag off)"
      (t/is (= {:choice? false :scope :set} (reach nil :all))))))
