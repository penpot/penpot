;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-file-tokens-objects-map-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.features :as cfeat]
   [app.common.files.tokens :as cfo]
   [app.common.transit :as tr]
   [app.common.types.objects-map :as omap]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.rpc :as-alias rpc]
   [app.srepl.procs.tokens-objects-map :as procs]
   [backend-tests.helpers :as th]
   [clojure.datafy :refer [datafy]]
   [clojure.test :as t])
  (:import
   app.common.types.tokens_lib.TokensLib))

(defn- with-tokens-objects-map
  [next]
  (with-redefs [cf/flags (conj cf/flags :feature-fdata-tokens-objects-map :file-schema-validation)]
    (next)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset with-tokens-objects-map)

(defn- stored-file
  [file-id]
  (bfc/get-file th/*system* file-id))

(defn- stored-tokens-lib
  [file-id]
  (cfo/get-tokens-lib (:data (stored-file file-id))))

(defn- stored-sets
  "The sets of the stored tokens library, as the library holds them."
  [file-id]
  (.-sets ^TokensLib (stored-tokens-lib file-id)))

(defn- stored-text
  "The text each set is stored as, by set id."
  [sets]
  (omap/get-data sets))

(defn- set-token-change
  [set-id token-name]
  {:type :set-token :set-id set-id :token-id (uuid/next)
   :attrs (into {} (ctob/make-token :name token-name :type :border-radius :value "4"))})

(defn- create-file-with-lib
  "A file whose tokens library has the sets `core` and `brand`, saved
  once (revn 1)."
  []
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        core-id  (uuid/next)
        brand-id (uuid/next)
        lib      (-> (ctob/make-tokens-lib)
                     (ctob/add-set (ctob/make-token-set :id core-id :name "core"))
                     (ctob/add-set (ctob/make-token-set :id brand-id :name "brand"))
                     (ctob/add-token core-id (ctob/make-token :name "color.primary" :type :color :value "#ff0000"))
                     (ctob/add-token brand-id (ctob/make-token :name "spacing.md" :type :spacing :value "16")))]

    (th/update-file! :profile-id (:id profile)
                     :file-id (:id file)
                     :revn 0
                     :changes [{:type :set-tokens-lib :tokens-lib lib}])

    {:profile-id (:id profile)
     :file-id    (:id file)
     :page-id    (-> file :data :pages first)
     :core-id    core-id
     :brand-id   brand-id}))

(t/deftest saves-keep-the-sets-they-do-not-change-as-text
  (let [{:keys [profile-id file-id page-id core-id brand-id]} (create-file-with-lib)
        sets (stored-sets file-id)
        text (stored-text sets)]

    (t/testing "the file stores each set of its library as text"
      (t/is (contains? (:features (stored-file file-id)) "fdata/tokens-objects-map"))
      (t/is (omap/objects-map? sets))
      (t/is (= #{core-id brand-id} (set (keys text))))
      (t/is (every? string? (vals text))))

    (t/testing "a shape save writes every set back as the text it was"
      (th/update-file! :profile-id profile-id
                       :file-id file-id
                       :revn 1
                       :changes [{:type :mod-obj :page-id page-id :id uuid/zero
                                  :operations [{:type :set :attr :name :val "Root"}]}])
      (t/is (= text (stored-text (stored-sets file-id)))))

    (t/testing "a token save rewrites only the set of the token"
      (th/update-file! :profile-id profile-id
                       :file-id file-id
                       :revn 2
                       :changes [(set-token-change core-id "radius.sm")])
      (let [sets' (stored-sets file-id)
            text' (stored-text sets')]
        (t/is (omap/objects-map? sets'))
        (t/is (= (get text brand-id) (get text' brand-id)))
        (t/is (not= (get text core-id) (get text' core-id)))
        (t/is (= #{"color.primary" "radius.sm"}
                 (into #{} (keys (ctob/get-tokens (stored-tokens-lib file-id) core-id)))))))))

(defn- break-stored-set!
  "Stores text in place of the set `set-id` that doesn't read as a set."
  [file-id set-id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (let [file (bfc/get-file cfg file-id)
                      lib  (cfo/get-tokens-lib (:data file))
                      text (tr/encode-str (ctob/map->token-set :id set-id
                                                               :name "brand"
                                                               :description ""
                                                               :modified-at "not a date"
                                                               :tokens (d/ordered-map)))
                      sets (-> (stored-text (.-sets ^TokensLib lib))
                               (assoc set-id text)
                               (omap/from-data))
                      lib' (TokensLib. (.-tree ^TokensLib lib) sets
                                       (.-themes ^TokensLib lib)
                                       (.-active-themes ^TokensLib lib))]
                  (bfc/update-file! cfg (assoc-in file [:data :tokens-lib] lib'))))))

(t/deftest a-stored-set-that-cant-be-read-fails-the-save
  (let [{:keys [profile-id file-id page-id brand-id]} (create-file-with-lib)
        _       (break-stored-set! file-id brand-id)
        commit1 {:commit-id (uuid/next)
                 :changes [{:type :mod-obj :page-id page-id :id uuid/zero
                            :operations [{:type :set :attr :name :val "Root"}]}]}
        commit2 {:commit-id (uuid/next)
                 :changes [(set-token-change brand-id "radius.sm")]}
        out     (th/command! {::th/type :update-file
                              ::rpc/profile-id profile-id
                              :id file-id
                              :session-id (uuid/next)
                              :revn 1
                              :vern 0
                              :features cfeat/supported-features
                              :changes-with-metadata [commit1 commit2]})]

    (t/testing "the save fails instead of rejecting the token change"
      (t/is (some? (:error out)))
      (t/is (nil? (-> out :result :rejected))))

    (t/testing "nothing is saved"
      (t/is (= 1 (:revn (th/db-get :file {:id file-id})))))))

(t/deftest a-file-without-the-feature-stores-its-library-as-before
  (let [{:keys [file-id]} (create-file-with-lib)
        lib (datafy (stored-tokens-lib file-id))]

    ;; As a file that absorbs the library of a file with the feature:
    ;; its library comes with the sets in an ObjectsMap.
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (bfc/get-file cfg file-id)]
                    (bfc/update-file! cfg (update file :features disj "fdata/tokens-objects-map")))))

    (t/is (not (contains? (:features (stored-file file-id)) "fdata/tokens-objects-map")))
    (t/is (not (omap/objects-map? (stored-sets file-id))))
    (t/is (= lib (datafy (stored-tokens-lib file-id))))))

(t/deftest disabling-the-feature-stores-the-library-as-before
  (let [{:keys [file-id]} (create-file-with-lib)
        lib (datafy (stored-tokens-lib file-id))]

    (db/tx-run! th/*system* (fn [cfg] (procs/disable cfg {:id file-id})))

    (t/is (not (contains? (:features (stored-file file-id)) "fdata/tokens-objects-map")))
    (t/is (not (omap/objects-map? (stored-sets file-id))))
    (t/is (= lib (datafy (stored-tokens-lib file-id))))))
