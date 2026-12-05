;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.rpc-file-branch-derived-values-test
  "The backend cannot lay out a flex frame, so a merge, an apply, or an
  update that leaves a layout's children where one side placed them
  names the layout in its answer, for the editor to reflow. It cannot
  measure text either, so an update whose resolution gives a text the
  words of one side and the box of the other names the text, for the
  editor to measure again."
  (:require
   [app.common.features :as cfeat]
   [app.common.files.branch-merge :as bm]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.rpc :as-alias rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- update-file*
  [profile file-id changes]
  (let [f   (th/db-get :file {:id file-id})
        out (th/command! {::th/type :update-file
                          ::rpc/profile-id (:id profile)
                          :id file-id
                          :session-id (uuid/random)
                          :revn (:revn f)
                          :vern (:vern f)
                          :features cfeat/supported-features
                          :changes changes})]
    (t/is (nil? (:error out)))
    out))

(defn- add-child
  "The change adding a 30 px square at `x` to the flex frame `flex-id`."
  [page-id flex-id id x]
  {:type :add-obj :page-id page-id :id id :parent-id flex-id :frame-id flex-id
   :obj (cts/setup-shape {:id id :name (str "C" x) :type :rect
                          :x x :y 0 :width 30 :height 30
                          :parent-id flex-id :frame-id flex-id})})

(defn- setup*
  "A file holding a row flex frame with one child, and a branch of it."
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        page-id (-> (th/command! {::th/type :get-file
                                  ::rpc/profile-id (:id profile)
                                  :id (:id file)})
                    :result :data :pages first)
        flex-id (uuid/random)]
    (update-file* profile (:id file)
                  [{:type :add-obj :page-id page-id :id flex-id
                    :parent-id uuid/zero :frame-id uuid/zero
                    :obj (cts/setup-shape {:id flex-id :name "F" :type :frame
                                           :x 0 :y 0 :width 200 :height 50
                                           :layout :flex :layout-flex-dir :row
                                           :layout-gap {:row-gap 0 :column-gap 10}
                                           :parent-id uuid/zero :frame-id uuid/zero})}
                   (add-child page-id flex-id (uuid/random) 0)])
    (let [branch (:result (th/command! {::th/type :create-file-branch
                                        ::rpc/profile-id (:id profile)
                                        :file-id (:id file)
                                        :name "layout"}))]
      {:profile profile :file file :page-id page-id :flex-id flex-id
       :branch-id (:id branch) :branch-file-id (:branch-file-id branch)})))

(t/deftest an-update-names-the-layout-both-sides-added-children-to
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile file page-id flex-id branch-id branch-file-id]} (setup*)]
      (update-file* profile (:id file) [(add-child page-id flex-id (uuid/random) 40)])
      (update-file* profile branch-file-id [(add-child page-id flex-id (uuid/random) 40)])
      (let [out (th/command! {::th/type :update-file-branch-from-source
                              ::rpc/profile-id (:id profile)
                              :branch-id branch-id})]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status)))
        (t/is (= {page-id [flex-id]} (-> out :result :stale-layouts)))))))

(defn- two-children-one-left-out
  "The branch adds two children to the flex frame, and the exclusion set
  that leaves the first out."
  [{:keys [profile page-id flex-id branch-file-id]}]
  (let [left (uuid/random)]
    (update-file* profile branch-file-id [(add-child page-id flex-id left 40)
                                          (add-child page-id flex-id (uuid/random) 80)])
    #{(bm/change-key {:kind :shape :page-id page-id :id left})}))

(t/deftest a-merge-names-the-layout-an-exclusion-leaves-stale
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile page-id flex-id branch-id] :as setup} (setup*)
          excluded (two-children-one-left-out setup)
          out      (th/command! {::th/type :merge-file-branch
                                 ::rpc/profile-id (:id profile)
                                 :branch-id branch-id
                                 :excluded excluded})]
      (t/is (nil? (:error out)))
      (t/is (= :merged (-> out :result :status)))
      (t/is (= {page-id [flex-id]} (-> out :result :stale-layouts))))))

(t/deftest an-apply-names-the-layout-an-exclusion-leaves-stale
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile page-id flex-id branch-id] :as setup} (setup*)
          excluded (two-children-one-left-out setup)
          out      (th/command! {::th/type :apply-file-branch
                                 ::rpc/profile-id (:id profile)
                                 :branch-id branch-id
                                 :excluded excluded})]
      (t/is (nil? (:error out)))
      (t/is (= :applied (-> out :result :status)))
      (t/is (= {page-id [flex-id]} (-> out :result :stale-layouts))))))

(t/deftest a-merge-that-leaves-no-layout-stale-answers-without-the-key
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile page-id flex-id branch-id branch-file-id]} (setup*)]
      (update-file* profile branch-file-id [(add-child page-id flex-id (uuid/random) 40)])
      (let [out (th/command! {::th/type :merge-file-branch
                              ::rpc/profile-id (:id profile)
                              :branch-id branch-id})]
        (t/is (= :merged (-> out :result :status)))
        (t/is (not (contains? (:result out) :stale-layouts)))))))

;; --- a text whose words and geometry come from different sides

(defn- content
  [text]
  {:type "root"
   :children [{:type "paragraph-set"
               :children [{:type "paragraph"
                           :children [{:text text :font-size "14"}]}]}]})

(defn- position-data
  [text]
  [{:x 0 :y 0 :width (* 7 (count text)) :height 17 :text text :fills []}])

(defn- text-setup*
  "A file holding a text, and a branch of it."
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        page-id (-> (th/command! {::th/type :get-file
                                  ::rpc/profile-id (:id profile)
                                  :id (:id file)})
                    :result :data :pages first)
        text-id (uuid/random)]
    (update-file* profile (:id file)
                  [{:type :add-obj :page-id page-id :id text-id
                    :parent-id uuid/zero :frame-id uuid/zero
                    :obj (cts/setup-shape {:id text-id :name "T" :type :text
                                           :x 0 :y 0 :width 100 :height 20
                                           :content (content "Hello")
                                           :position-data (position-data "Hello")
                                           :parent-id uuid/zero :frame-id uuid/zero})}])
    (let [branch (:result (th/command! {::th/type :create-file-branch
                                        ::rpc/profile-id (:id profile)
                                        :file-id (:id file)
                                        :name "text"}))]
      {:profile profile :file file :page-id page-id :text-id text-id
       :branch-id (:id branch) :branch-file-id (:branch-file-id branch)})))

(defn- resize
  "The change giving the text `text-id` the width `width`, with the
  geometry caches the editor writes along."
  [page-id text-id width]
  (let [shape (cts/setup-shape {:id text-id :type :text :x 0 :y 0 :width width :height 20})]
    {:type :mod-obj :page-id page-id :id text-id
     :operations [{:type :set :attr :width :val width}
                  {:type :set :attr :selrect :val (:selrect shape)}
                  {:type :set :attr :points :val (:points shape)}
                  {:type :set :attr :proportion :val (:proportion shape)}]}))

(t/deftest an-update-names-the-text-a-split-resolution-leaves-stale
  ;; main rewrites the text, the branch makes it narrower, and the
  ;; designer keeps main's words in the branch's box: the words were
  ;; measured for main's box, so the editor has to measure them again
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile file page-id text-id branch-id branch-file-id]} (text-setup*)]
      (update-file* profile (:id file)
                    [{:type :mod-obj :page-id page-id :id text-id
                      :operations [{:type :set :attr :content :val (content "Hello world")}
                                   {:type :set :attr :position-data :val (position-data "Hello world")}]}])
      (update-file* profile branch-file-id [(resize page-id text-id 40)])
      (let [out      (th/command! {::th/type :update-file-branch-from-source
                                   ::rpc/profile-id (:id profile)
                                   :branch-id branch-id})
            conflict (first (-> out :result :conflicts))
            ;; main's words, the branch's geometry
            split    (into {}
                           (map (fn [k] [k (if (= :content k) :source :branch)]))
                           (keys (:changed-attrs conflict)))
            _        (t/is (= :conflicts (-> out :result :status)))
            _        (t/is (contains? split :content))
            out      (th/command! {::th/type :update-file-branch-from-source
                                   ::rpc/profile-id (:id profile)
                                   :branch-id branch-id
                                   :resolutions {text-id split}})]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status)))
        (t/is (= {page-id [text-id]} (-> out :result :stale-texts)))))))

(t/deftest an-update-that-keeps-a-text-whole-answers-without-the-key
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile file page-id text-id branch-id branch-file-id]} (text-setup*)]
      (update-file* profile (:id file)
                    [{:type :mod-obj :page-id page-id :id text-id
                      :operations [{:type :set :attr :content :val (content "Hello world")}
                                   {:type :set :attr :position-data :val (position-data "Hello world")}]}])
      (update-file* profile branch-file-id [(resize page-id text-id 40)])
      (let [out (th/command! {::th/type :update-file-branch-from-source
                              ::rpc/profile-id (:id profile)
                              :branch-id branch-id
                              :resolutions {text-id :source}})]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status)))
        (t/is (not (contains? (:result out) :stale-texts)))))))
