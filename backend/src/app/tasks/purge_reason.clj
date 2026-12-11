;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-reason
  "Purge job payload contracts. A reason is not authorization to delete.
  Workers must revalidate the order, target and current path under locks."
  (:require
   [app.common.schema :as sm]))

(def schema:reason
  [:map {:closed true}
   [:version [:= 1]]
   [:root [:map {:closed true}
           [:type [:enum :profile :team :project :file :font-variant]]
           [:id ::sm/uuid]]]])

(def ^:private valid-reason? (sm/validator schema:reason))

(defn compatible?
  "Check a decoded reason against a target type and its payload path.
  This checks payload consistency only, not database membership or authority."
  [target {:keys [profile-id team-id project-id file-id font-variant-id reason]}]
  (let [{root-type :type root-id :id} (:root reason)]
    (and (valid-reason? reason)
         (case target
           :profile (and (= root-type :profile) (= root-id profile-id))
           :team (case root-type
                   :profile true
                   :team (= root-id team-id)
                   false)
           :project (case root-type
                      :profile (some? team-id)
                      :team (= root-id team-id)
                      :project (and (= root-id project-id) (nil? team-id))
                      false)
           :file (case root-type
                   :profile (and (some? team-id) (some? project-id))
                   :team (and (= root-id team-id) (some? project-id))
                   :project (and (= root-id project-id) (nil? team-id))
                   :file (and (= root-id file-id) (nil? project-id) (nil? team-id))
                   false)
           :font-variant (case root-type
                           :profile true
                           :team (= root-id team-id)
                           :font-variant (= root-id font-variant-id)
                           false)
           false))))

(defn- params-schema
  [target fields]
  [:or
   (into [:map {:closed true}] (concat fields [[:generation ::sm/uuid]]))
   [:and
    (into [:map {:closed true}] (concat fields [[:reason schema:reason]]))
    [:fn (fn [params] (compatible? target params))]]])

(defn- legacy-params
  [schema id-key]
  [:or schema [:map {:closed true} [id-key ::sm/uuid] [:legacy [:= true]]]])

(def schema:profile-params
  (legacy-params (params-schema :profile [[:profile-id ::sm/uuid]]) :profile-id))

(def schema:team-params
  (legacy-params (params-schema :team [[:team-id ::sm/uuid]]) :team-id))

(def schema:project-params
  (legacy-params (params-schema :project [[:project-id ::sm/uuid]
                                          [:team-id {:optional true} ::sm/uuid]])
                 :project-id))

(def schema:file-params
  (legacy-params (params-schema :file [[:file-id ::sm/uuid]
                                       [:project-id {:optional true} ::sm/uuid]
                                       [:team-id {:optional true} ::sm/uuid]])
                 :file-id))

(def schema:font-variant-params
  (params-schema :font-variant [[:team-id ::sm/uuid]
                                [:font-variant-id ::sm/uuid]]))
