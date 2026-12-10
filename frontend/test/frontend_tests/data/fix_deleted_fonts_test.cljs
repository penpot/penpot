;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.fix-deleted-fonts-test
  (:require
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.main.data.changes :as dwc]
   [app.main.data.event :as ev]
   [app.main.data.fonts :as df]
   [app.main.data.modal :as modal]
   [app.main.data.workspace.fix-deleted-fonts :as fdf]
   [app.main.fonts :as fonts]
   [app.util.storage :as storage]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before cthi/reset-idmap!})

(def ^:private missing-font-id
  "custom-missing-font-id")

(defn- text-content-with-font
  [text font-id font-family]
  (-> (cts/setup-shape {:type :text :x 0 :y 0 :grow-type :auto-width})
      :content
      (txt/change-text text :font-id font-id :font-family font-family)))

(defn- file-with-text-shape
  [font-id font-family]
  (-> (cthf/sample-file :file1 :page-label :page1)
      (cths/add-sample-shape :text
                             {:type :text
                              :content (text-content-with-font "TEST"
                                                               font-id
                                                               font-family)})))

(defn- watch-events
  [file event]
  (let [events (atom [])
        store  (ths/setup-store file)
        state  @store]
    (when-let [result (ptk/watch event state (rx/empty))]
      (->> result (rx/subs! #(swap! events conj %))))
    @events))

(defn- with-team-font
  [font-id family f]
  (try
    (swap! fonts/fontsdb assoc font-id
           {:id font-id :family family :name family :backend :custom
            :variants [{:id "normal-400" :weight "400" :style "normal"}]})
    (f)
    (finally
      (swap! fonts/fontsdb dissoc font-id))))

(defn- commit-operations
  "The operations of the changes that `event`, a commit-changes, commits."
  [file event]
  (let [state  @(ths/setup-store file)
        result (atom nil)]
    (->> (ptk/watch event state (rx/empty))
         (rx/subs! #(reset! result %)))
    (->> (:redo-changes (deref @result))
         (mapcat :operations))))

(t/deftest check-missing-fonts-asks-for-unfixable-missing-font
  (let [file   (file-with-text-shape missing-font-id "Gibson")
        events (watch-events file (fdf/check-missing-fonts (:id file)))]
    (t/is (= 1 (count events)))
    (t/is (ptk/type? ::modal/show-modal (first events)))
    (t/is (= #{"Gibson"} (->> (ptk/update (first events) {})
                              ::modal/modal
                              :props
                              :fonts
                              (map :font-family)
                              (set))))))

(t/deftest check-missing-fonts-relinks-by-family
  (with-team-font
    "custom-gibson-replacement" "Gibson"
    (fn []
      (let [file   (file-with-text-shape missing-font-id "Gibson")
            events (watch-events file (fdf/check-missing-fonts (:id file)))]
        (t/is (= 1 (count events)))
        (t/is (ptk/type? ::dwc/commit-changes (first events)))
        (t/is (every? :ignore-touched (commit-operations file (first events)))
              "relinking a font must not mark the copies as overridden")))))

(t/deftest check-missing-fonts-skips-dismissed-fonts
  (let [file (file-with-text-shape missing-font-id "Gibson")]
    (try
      (df/dismiss-fonts! [(:id file)] [missing-font-id])
      (t/is (empty? (watch-events file (fdf/check-missing-fonts (:id file)))))
      (finally
        (swap! storage/user dissoc ::df/dismissed-fonts)))))

(t/deftest check-missing-fonts-does-nothing-without-missing-fonts
  (let [file (file-with-text-shape "sourcesanspro" "sourcesanspro")]
    (t/is (empty? (watch-events file (fdf/check-missing-fonts (:id file)))))))

(t/deftest check-missing-fonts-relinks-unavailable-fonts-of-other-providers
  (with-team-font
    "custom-gibson-replacement" "Gibson"
    (fn []
      (let [file   (file-with-text-shape "gfont-not-available" "Gibson")
            events (watch-events file (fdf/check-missing-fonts (:id file)))]
        (t/is (= 1 (count events)))
        (t/is (ptk/type? ::dwc/commit-changes (first events)))))))

(t/deftest check-missing-fonts-relinks-only-to-fonts-of-the-team
  ;; "sourcesanspro" is available, but not a font of the team
  (let [file   (file-with-text-shape missing-font-id "sourcesanspro")
        events (watch-events file (fdf/check-missing-fonts (:id file)))]
    (t/is (= 1 (count events)))
    (t/is (ptk/type? ::modal/show-modal (first events)))))

(t/deftest check-missing-fonts-sends-no-font-list-to-analytics
  (let [file   (file-with-text-shape missing-font-id "Gibson")
        events (watch-events file (fdf/check-missing-fonts (:id file)))]
    (t/is (= {:name :missing-fonts :num-fonts 1}
             (ev/-data (first events))))))

(t/deftest fix-missing-fonts-applies-the-chosen-font
  (let [file    (file-with-text-shape missing-font-id "Gibson")
        events  (watch-events file (fdf/fix-missing-fonts
                                    (:id file)
                                    [{:from-font-id missing-font-id
                                      :from-font-variant-id nil
                                      :font-id "sourcesanspro"
                                      :font-family "sourcesanspro"
                                      :font-variant-id "regular"
                                      :font-weight "400"
                                      :font-style "normal"}]))
        content (->> (first events)
                     (commit-operations file)
                     (filter #(= :content (:attr %)))
                     (first)
                     :val)]
    (t/is (= #{"sourcesanspro"} (->> (txt/node-seq txt/is-text-node? content)
                                     (map :font-id)
                                     (set))))))
