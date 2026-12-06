;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-file-tokens-objects-map-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.files.tokens :as cfo]
   [app.common.types.objects-map :as omap]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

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
  (.-sets ^app.common.types.tokens_lib.TokensLib (stored-tokens-lib file-id)))

(defn- stored-text
  "The text each set is stored as, by set id."
  [sets]
  (omap/get-data sets))

(t/deftest saves-keep-the-sets-they-do-not-change-as-text
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        page-id  (-> file :data :pages first)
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

    (let [sets (stored-sets (:id file))
          text (stored-text sets)]
      (t/testing "the file stores each set of its library as text"
        (t/is (contains? (:features (stored-file (:id file))) "fdata/tokens-objects-map"))
        (t/is (omap/objects-map? sets))
        (t/is (= #{core-id brand-id} (set (keys text))))
        (t/is (every? string? (vals text))))

      (t/testing "a shape save writes every set back as the text it was"
        (th/update-file! :profile-id (:id profile)
                         :file-id (:id file)
                         :revn 1
                         :changes [{:type :mod-obj :page-id page-id :id uuid/zero
                                    :operations [{:type :set :attr :name :val "Root"}]}])
        (t/is (= text (stored-text (stored-sets (:id file))))))

      (t/testing "a token save rewrites only the set of the token"
        (th/update-file! :profile-id (:id profile)
                         :file-id (:id file)
                         :revn 2
                         :changes [{:type :set-token :set-id core-id :token-id (uuid/next)
                                    :attrs (into {} (ctob/make-token :name "radius.sm" :type :border-radius :value "4"))}])
        (let [sets' (stored-sets (:id file))
              text' (stored-text sets')]
          (t/is (omap/objects-map? sets'))
          (t/is (= (get text brand-id) (get text' brand-id)))
          (t/is (not= (get text core-id) (get text' core-id)))
          (t/is (= #{"color.primary" "radius.sm"}
                   (into #{} (keys (ctob/get-tokens (stored-tokens-lib (:id file)) core-id))))))))))
