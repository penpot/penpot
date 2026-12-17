;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.prepare
  "Generic preparation phase for RPC methods.

  Preparation resolves the resources a request reaches, checks that the
  profile can reach them, completes params, and builds the server-only
  context and prepared SSO references. A method can declare `::rpc/prepare`
  returning `{:params ... :context ... :sso-refs ...}`; otherwise the
  default preparation derives direct references from the declared params
  schema. A prepared SSO reference is a map with `:type`, `:id`, and for
  resource references `:team-id`; references are already reachable, so the
  SSO gate only decides policy and session grants."
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.rpc.permissions :as perms]))

(defn get-context
  "Returns the server-only prepared context attached to `params`, or nil."
  [params]
  (::rpc/context (meta params)))

(def ^:private sso-ref-types
  #{:team :project :file :organization})

(def ^:private sso-resource-types
  #{:team :project :file})

(def ^:private sso-resource-params
  [[:team-id :team]
   [:project-id :project]
   [:file-id :file]])

(def ^:private constraint-schema-types
  "The types of the schemas that constrain the params of a method in an
  :and without declaring keys."
  #{:fn ::sm/contains-any})

(defn get-schema-keys
  "Returns the top-level keys that the params schema `schema` declares.
  Raises for a schema whose keys cannot be read, so a method never loses
  its direct SSO references without notice."
  [schema]
  (let [schema (sm/schema schema)]
    (case (sm/type schema)
      :map
      (into #{} (map first) (sm/entries schema))

      (:and :or :merge)
      (into #{}
            (comp (remove (comp constraint-schema-types sm/type))
                  (mapcat get-schema-keys))
            (sm/children schema))

      (if (sm/ref? schema)
        (get-schema-keys (sm/deref schema))
        (ex/raise :type :internal
                  :code :unknown-params-schema
                  :hint (str "cannot read the keys of a params schema of type "
                             (sm/type schema)))))))

(defn- sso-active?
  [mdata]
  (and (contains? cf/flags :admin-console)
       (::rpc/auth mdata true)
       (::nitrate/sso mdata true)))

(defn- get-direct-params
  [mdata declared]
  (let [id-type (::rpc/id-type mdata)]
    (cond-> (filterv (comp declared first) sso-resource-params)
      (contains? sso-resource-types id-type)
      (conj [:id id-type]))))

(defn- resource-readable?
  [cfg profile-id [type id] team-id share-id]
  (case type
    :team
    (some? (perms/get-team-read-permissions cfg profile-id id))

    :project
    (or (some? (perms/get-project-read-permissions cfg profile-id id))
        (some? (perms/get-team-read-permissions cfg profile-id team-id)))

    :file
    (or (some? (if (some? share-id)
                 (perms/get-file-read-permissions cfg profile-id id share-id)
                 (perms/get-file-read-permissions cfg profile-id id)))
        (some? (perms/get-team-read-permissions cfg profile-id team-id)))))

(defn- get-direct-resource-refs
  [cfg profile-id refs share-id]
  (reduce
   (fn [{:keys [reachable skipped] :as acc} [type id :as ref]]
     (if-let [team-id (perms/get-team-id-for-resource cfg ref :include-deleted? true)]
       (let [access (fn [access-cfg]
                      (resource-readable? access-cfg profile-id ref team-id share-id))]
         (if (access cfg)
           (update acc :reachable conj {:type    type
                                        :id      id
                                        :team-id team-id})
           (update acc :skipped conj {:ref ref
                                      :team-id team-id
                                      :access access})))
       acc))
   {:reachable [] :skipped []}
   refs))

(defn- normalize-custom-ref
  [ref]
  (when-not (and (map? ref)
                 (contains? sso-ref-types (:type ref))
                 (uuid? (:id ref))
                 (if (= :organization (:type ref))
                   (or (nil? (:team-id ref)) (uuid? (:team-id ref)))
                   (uuid? (:team-id ref))))
    (ex/raise :type :internal
              :code :invalid-prepare-ref
              :hint "prepare returned an invalid SSO reference"))
  (select-keys ref [:type :id :team-id]))

(defn- normalize-custom-result
  [result]
  (when-not (and (map? result)
                 (contains? result :sso-refs)
                 (sequential? (:sso-refs result)))
    (ex/raise :type :internal
              :code :invalid-prepare-result
              :hint "prepare must return a map with :sso-refs"))
  (when (and (contains? result :params) (not (map? (:params result))))
    (ex/raise :type :internal
              :code :invalid-prepare-result
              :hint "prepare returned invalid :params"))
  (update result :sso-refs #(mapv normalize-custom-ref %)))

(defn- get-organization-candidate
  [cfg profile-id params declared custom-org-ids]
  (when (contains? declared :organization-id)
    (when-let [organization-id (uuid/coerce (:organization-id params))]
      (when-not (contains? custom-org-ids organization-id)
        (let [access (fn [access-cfg]
                       (nitrate/organization-access? access-cfg profile-id organization-id))]
          {:id organization-id
           :access access
           :accessible? (access cfg)})))))

(defn- merge-prepared-refs
  [cfg mdata profile-id params custom-refs]
  (let [declared        (if-let [schema (::sm/params mdata)]
                          (get-schema-keys schema)
                          #{})
        share-id        (when (contains? declared :share-id)
                          (uuid/coerce (:share-id params)))
        custom-orgs     (filterv #(= :organization (:type %)) custom-refs)
        custom-res      (remove #(= :organization (:type %)) custom-refs)
        custom-org-ids  (into #{} (map :id) custom-orgs)
        custom-res-ids  (into #{} (map (juxt :type :id)) custom-res)
        direct-refs     (->> (get-direct-params mdata declared)
                             (keep (fn [[param type]]
                                     (when-let [id (uuid/coerce (get params param))]
                                       [type id])))
                             distinct
                             (remove (fn [ref]
                                       (contains? custom-res-ids ref))))
        direct          (get-direct-resource-refs cfg profile-id direct-refs share-id)
        org-candidate   (get-organization-candidate cfg profile-id params declared custom-org-ids)
        direct-refs     (remove (fn [{:keys [type id]}]
                                  (contains? custom-res-ids [type id]))
                                (:reachable direct))
        skipped         (remove (fn [{:keys [ref]}]
                                  (contains? custom-res-ids ref))
                                (:skipped direct))
        custom-non-file (filterv #(not= :file (:type %)) custom-res)
        custom-files    (filterv #(= :file (:type %)) custom-res)
        resource-refs   (->> (concat direct-refs custom-non-file custom-files)
                             (reduce (fn [acc ref]
                                       (if (some #(and (= (:type %) (:type ref))
                                                       (= (:id %) (:id ref)))
                                                 acc)
                                         acc
                                         (conj acc ref)))
                                     [])
                             vec)
        first-team      (some :team-id resource-refs)
        default-org     (when (and org-candidate
                                   (:accessible? org-candidate)
                                   (not (contains? custom-org-ids (:id org-candidate))))
                          {:type    :organization
                           :id      (:id org-candidate)
                           :team-id nil})
        org-refs        (->> (concat (when default-org [default-org]) custom-orgs)
                             (map (fn [ref]
                                    (assoc ref :team-id (or (:team-id ref) first-team))))
                             vec)
        initial-teams   (into #{} (keep :team-id) resource-refs)
        skipped         (remove (fn [{:keys [team-id]}]
                                  (contains? initial-teams team-id))
                                skipped)
        recheck         (fn [access-cfg]
                          (let [gained-res (->> skipped
                                                (keep (fn [{:keys [ref team-id access]}]
                                                        (when (access access-cfg)
                                                          {:type    (first ref)
                                                           :id      (second ref)
                                                           :team-id team-id})))
                                                vec)
                                all-teams  (concat (map :team-id resource-refs)
                                                   (map :team-id gained-res))
                                gained-org (when (and org-candidate
                                                      (not (:accessible? org-candidate))
                                                      (not (contains? custom-org-ids (:id org-candidate)))
                                                      ((:access org-candidate) access-cfg))
                                             {:type    :organization
                                              :id      (:id org-candidate)
                                              :team-id (first all-teams)})]
                            (if (some? gained-org)
                              (into [gained-org] gained-res)
                              gained-res)))]
    {:sso-refs (into org-refs resource-refs)
     :recheck  recheck}))

(defn- wrap-prepared-params
  [params result refs-result budget-cfg]
  (let [completed-params (merge params (:params result))
        prepared-meta    (merge (meta (:params result))
                                (meta params)
                                {::rpc/prepared     true
                                 ::rpc/context      (:context result)
                                 ::rpc/sso-refs     (:sso-refs refs-result)
                                 ::rpc/recheck      (:recheck refs-result)
                                 ::nitrate/deadline (::nitrate/deadline budget-cfg)})]
    (with-meta completed-params prepared-meta)))

(defn wrap-prepare
  "Run the preparation phase of an RPC method.

  Legacy methods that still declare `::nitrate/sso-refs` or
  `::nitrate/sso-params` pass through to the legacy SSO gate. Methods with
  a custom `::rpc/prepare` always run it so the handler receives its
  prepared params and context, even with `:admin-console` off. Default
  preparation runs only when the SSO gate can be active and the request
  has a profile. Preparation and the SSO gate share one Nitrate budget;
  the handler receives the original `cfg`."
  [_ f mdata]
  (let [custom  (::rpc/prepare mdata)
        legacy? (or (some? (::nitrate/sso-refs mdata))
                    (some? (::nitrate/sso-params mdata)))
        active? (sso-active? mdata)]
    (when (and custom legacy?)
      (ex/raise :type :internal
                :code :conflicting-sso-hooks
                :hint "a method cannot declare both ::rpc/prepare and legacy SSO hooks"))
    (if (or (and (nil? custom) legacy?)
            (and (nil? custom) (not active?)))
      f
      (fn [cfg params]
        (let [profile-id (::rpc/profile-id params)]
          (if (and (nil? custom) (not (uuid? profile-id)))
            (f cfg params)
            (let [budget-cfg (nitrate/with-request-budget cfg)
                  result     (if custom
                               (normalize-custom-result (custom budget-cfg params))
                               {:params params
                                :context nil
                                :sso-refs []})
                  refs-result (if (and active? (uuid? profile-id))
                                (merge-prepared-refs budget-cfg mdata profile-id
                                                     (merge params (:params result))
                                                     (:sso-refs result))
                                {:sso-refs (:sso-refs result)
                                 :recheck  (constantly [])})
                  params'    (wrap-prepared-params params result refs-result budget-cfg)]
              (f cfg params'))))))))
