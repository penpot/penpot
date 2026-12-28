;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.file.change
  (:require
   [app.common.geom.point :as gpt]
   [app.common.schema :as sm]
   [app.common.schema.desc-native :as smd]
   [app.common.schema.generators :as sg]
   [app.common.types.color :as ctc]
   [app.common.types.file :as ctf]
   [app.common.types.grid :as ctg]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.token :as cto]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.typography :as ctt]
   [app.common.types.variant :as ctv]
   [app.common.uuid :as uuid]))

(def record-sections #{:pages-index :components :colors :typographies :media})
(def ^:private object-sections #{:pages-index :components})
(def data-fields
  #{:id :version :pages :options :plugin-data :tokens-lib
    :tokens-status :own-tokens-status :tokens-source})

(defn disjoint-keys?
  [{assigned :set removed :remove}]
  (and (or (nil? assigned) (map? assigned))
       (or (nil? removed) (vector? removed))
       (= (count removed) (count (set removed)))
       (not-any? #(contains? assigned %) removed)))

(def ^:private schema:tokens
  [:and
   [:map {:closed true}
    [:set {:optional true} [:map-of :keyword :any]]
    [:remove {:optional true} [:vector :keyword]]
    [:empty {:optional true} [:enum :map :nil :absent]]]
   [:fn disjoint-keys?]])

(defn object-entry?
  [change]
  (and (= :patch-entry (:type change))
       (or (contains? change :page-id) (contains? change :component-id))))

(defn- valid-entry?
  [{:keys [section op value] :as change}]
  (let [record?   (contains? change :section)
        objects?  (contains? object-sections section)
        fields    (concat (keys (:set change)) (:remove change))
        complete? (contains? change :value)
        partial?  (some #(contains? change %) [:set :remove :tokens :objects-state])]
    (and (= 1 (count (filter #(contains? change %) [:section :page-id :component-id])))
         (disjoint-keys? change)
         (case op
           (:create :replace)
           (and complete? (not partial?)
                (or objects? (not (contains? value :objects))))

           :modify
           (and (not complete?)
                (if record?
                  (and (not (some #{:objects} fields))
                       (not (contains? change :tokens))
                       (or objects? (not (contains? change :objects-state))))
                  (and (not (some #{:applied-tokens} fields))
                       (not (contains? change :objects-state)))))

           :delete
           (not (or complete? partial?))

           false))))

(def schema:patch-entry
  [:and
   ;; Generate valid examples without sampling mutually exclusive fields.
   {:gen/elements [{:type :patch-entry
                    :section :pages-index
                    :id #uuid "d3221466-db87-4422-89be-0a3c1497e737"
                    :op :modify
                    :set {:name "Cover"}}]}
   [:map {:title "PatchEntry" :closed true}
    [:type [:= :patch-entry]]
    [:section {:optional true} [::sm/one-of record-sections]]
    [:page-id {:optional true} [:maybe ::sm/uuid]]
    [:component-id {:optional true} [:maybe ::sm/uuid]]
    [:id [:maybe ::sm/uuid]]
    [:op [:enum :create :modify :replace :delete]]
    [:value {:optional true} :map]
    [:set {:optional true} [:map-of :keyword :any]]
    [:remove {:optional true} [:vector :keyword]]
    [:tokens {:optional true} schema:tokens]
    [:objects-state {:optional true} [:enum :map :nil :absent]]]
   [:fn valid-entry?]])

(def schema:patch-data
  (let [field [::sm/one-of data-fields]]
    [:and
     {:gen/elements [{:type :patch-data :set {:options {}}}]}
     [:map {:title "PatchData" :closed true}
      [:type [:= :patch-data]]
      [:set {:optional true} [:map-of field :any]]
      [:remove {:optional true} [:vector field]]
      [:sections {:optional true} [:map-of [::sm/one-of record-sections] [:enum :map :nil :absent]]]
      [:remove-nil {:optional true} [:vector [:maybe [:or :keyword :string]]]]]
     [:fn (fn [{:keys [sections remove-nil] :as patch}]
            (and (disjoint-keys? patch)
                 (= (count remove-nil) (count (set remove-nil)))
                 (not-any? (into (set (:remove patch))
                                 (concat (keys (:set patch)) (keys sections)))
                           remove-nil)))]]))

(defn- valid-context?
  [{:keys [add-features remove-features nil-features migrations remove] :as change}]
  (let [unique? #(or (nil? %) (and (vector? %) (= (count %) (count (set %)))))]
    (and (every? unique? [add-features remove-features migrations remove])
         (not-any? #(contains? change %) remove)
         (not (and (or add-features remove-features) nil-features))
         (not (and (some #{:features} remove) (or add-features remove-features nil-features)))
         (not-any? (set add-features) remove-features))))

(def schema:patch-context
  [:and
   {:gen/elements [{:type :patch-file-context :version 67}]}
   [:map {:title "PatchFileContext" :closed true}
    [:type [:= :patch-file-context]]
    [:version {:optional true} [:maybe :int]]
    [:remove {:optional true} [:vector [:enum :version :features :migrations]]]
    [:nil-features {:optional true} [:enum true]]
    [:add-features {:optional true} [:vector :string]]
    [:remove-features {:optional true} [:vector :string]]
    [:migrations {:optional true} [:maybe [:vector :string]]]]
   [:fn valid-context?]])

(defn- decode-type
  [value]
  (if (string? (:type value)) (update value :type keyword) value))

(def ^:private schema:legacy-operation
  [:multi {:dispatch :type
           :title "Operation"
           :decode/json decode-type
           ::smd/simplified true}
   [:assign
    [:map {:title "AssignOperation"}
     [:type [:= :assign]]
     ;; The editor's legacy wire data needs the target shape for coercion.
     [:value [:map-of :keyword ::sm/any]]
     [:ignore-touched {:optional true} :boolean]
     [:ignore-geometry {:optional true} :boolean]]]
   [:set
    [:map {:title "SetOperation"}
     [:type [:= :set]]
     [:attr :keyword]
     [:val ::sm/any]
     [:ignore-touched {:optional true} :boolean]
     [:ignore-geometry {:optional true} :boolean]
     [:derived {:optional true} :boolean]]]
   [:set-token-values
    [:map {:title "SetTokenValuesOperation"}
     [:type [:= :set-token-values]]
     [:values [:map-of :keyword ::sm/any]]]]
   [:set-touched
    [:map {:title "SetTouchedOperation"}
     [:type [:= :set-touched]]
     [:touched [:maybe [:set :keyword]]]]]
   [:set-remote-synced
    [:map {:title "SetRemoteSyncedOperation"}
     [:type [:= :set-remote-synced]]
     [:remote-synced {:optional true} [:maybe :boolean]]]]])

(def atomic-typography (disj cto/typography-keys :typography))

(defn- valid-token-patch?
  [{assigned :set removed :remove :as patch}]
  (and (disjoint-keys? patch)
       (or (seq assigned) (seq removed))
       (not (and (contains? assigned :typography)
                 (some atomic-typography (keys assigned))))))

(def schema:operation
  (let [token-key [::sm/one-of cto/all-keys]]
    (conj schema:legacy-operation
          [:patch-applied-tokens
           [:and
            [:map {:title "PatchAppliedTokens" :closed true}
             [:type [:= :patch-applied-tokens]]
             [:set {:optional true} [:map-of token-key cto/schema:token-name]]
             [:remove {:optional true} [:vector token-key]]
             [:empty {:optional true} [:enum :absent :map]]
             [:ignore-touched {:optional true} :boolean]
             [:restore-touched {:optional true} [:set :keyword]]]
            [:fn valid-token-patch?]]])))

(def schema:set-default-grid-change
  (let [gen (->> (sg/elements #{:square :column :row})
                 (sg/mcat (fn [grid-type]
                            (sg/fmap (fn [params]
                                       {:page-id (uuid/next)
                                        :type :set-default-grid
                                        :grid-type grid-type
                                        :params params})
                                     (case grid-type
                                       :square (sg/generator ctg/schema:square-params)
                                       :column (sg/generator ctg/schema:column-params)
                                       :row    (sg/generator ctg/schema:column-params))))))]
    [:multi {:decode/json (fn [value]
                            (cond-> value (string? (:grid-type value)) (update :grid-type keyword)))
             :gen/gen gen
             :title "SetDefaultGridChange"
             :dispatch :grid-type
             ::smd/simplified true}
     [:square
      [:map {:title "SetDefautSquareGridAttrs"}
       [:type [:= :set-default-grid]]
       [:page-id ::sm/uuid]
       [:grid-type [:= :square]]
       [:params [:maybe ctg/schema:square-params]]]]
     [:column
      [:map {:title "SetDefaultColumnGridAttrs"}
       [:type [:= :set-default-grid]]
       [:page-id ::sm/uuid]
       [:grid-type [:= :column]]
       [:params [:maybe ctg/schema:column-params]]]]
     [:row
      [:map {:title "SetDefaultRowGridAttrs"}
       [:type [:= :set-default-grid]]
       [:page-id ::sm/uuid]
       [:grid-type [:= :row]]
       [:params [:maybe ctg/schema:column-params]]]]]))

(def schema:set-guide-change
  (let [schema [:map {:title "SetGuideChange"}
                [:type [:= :set-guide]]
                [:page-id ::sm/uuid]
                [:id ::sm/uuid]
                [:params [:maybe ctp/schema:guide]]]
        gen    (->> (sg/generator schema)
                    (sg/fmap (fn [change]
                               (if (some? (:params change))
                                 (update change :params assoc :id (:id change))
                                 change))))]
    (sm/update-properties schema assoc :gen/gen gen)))

(def schema:set-flow-change
  (let [schema [:map {:title "SetFlowChange"}
                [:type [:= :set-flow]]
                [:page-id ::sm/uuid]
                [:id ::sm/uuid]
                [:params [:maybe ctp/schema:flow]]]
        gen    (->> (sg/generator schema)
                    (sg/fmap (fn [change]
                               (if (some? (:params change))
                                 (update change :params assoc :id (:id change))
                                 change))))]
    (sm/update-properties schema assoc :gen/gen gen)))

(def schema:set-plugin-data-change
  (let [types  #{:file :page :shape :color :typography :component}
        schema [:map {:title "SetPagePluginData"}
                [:type [:= :set-plugin-data]]
                [:object-type [::sm/one-of types]]
                [:object-id {:optional true} ::sm/uuid]
                [:page-id {:optional true} ::sm/uuid]
                [:namespace {:gen/gen (sg/word-keyword)} :keyword]
                [:key {:gen/gen (sg/word-string)} :string]
                [:value [:maybe [:string {:gen/gen (sg/word-string)}]]]]

        check1 [:fn {:error/path [:page-id]
                     :error/message "missing page-id"}
                (fn [{:keys [object-type] :as change}]
                  (if (= :shape object-type)
                    (uuid? (:page-id change))
                    true))]

        gen    (->> (sg/generator schema)
                    (sg/filter :object-id)
                    (sg/filter :page-id)
                    (sg/fmap (fn [{:keys [object-type] :as change}]
                               (case object-type
                                 :file (dissoc change :object-id :page-id)
                                 :shape change
                                 (dissoc change :page-id)))))]
    [:and (sm/update-properties schema assoc :gen/gen gen) check1]))

(defn- editor-schema
  [operations]
  [:multi {:dispatch :type
           :title "Change"
           :decode/json decode-type
           ::smd/simplified true}

   [:set-comment-thread-position
    [:map {:title "SetCommentThreadPositionChange"}
     [:comment-thread-id ::sm/uuid]
     [:page-id ::sm/uuid]
     [:frame-id [:maybe ::sm/uuid]]
     [:position [:maybe ::gpt/point]]]]

   [:add-obj
    [:map {:title "AddObjChange"}
     [:type [:= :add-obj]]
     [:id ::sm/uuid]
     [:obj cts/schema:shape]
     [:page-id {:optional true} ::sm/uuid]
     [:component-id {:optional true} ::sm/uuid]
     [:frame-id ::sm/uuid]
     [:parent-id {:optional true} [:maybe ::sm/uuid]]
     [:index {:optional true} [:maybe :int]]
     [:ignore-touched {:optional true} :boolean]]]

   [:mod-obj
    [:map {:title "ModObjChange"}
     [:type [:= :mod-obj]]
     [:id ::sm/uuid]
     [:page-id {:optional true} ::sm/uuid]
     [:component-id {:optional true} ::sm/uuid]
     [:ignore-component-modified {:optional true} :boolean]
     [:operations [:vector {:gen/max 5} operations]]]]

   [:del-obj
    [:map {:title "DelObjChange"}
     [:type [:= :del-obj]]
     [:id ::sm/uuid]
     [:page-id {:optional true} ::sm/uuid]
     [:component-id {:optional true} ::sm/uuid]
     [:ignore-touched {:optional true} :boolean]]]

   [:set-guide schema:set-guide-change]
   [:set-flow schema:set-flow-change]
   [:set-default-grid schema:set-default-grid-change]

   [:fix-obj
    [:map {:title "FixObjChange"}
     [:type [:= :fix-obj]]
     [:id ::sm/uuid]
     [:fix {:optional true} :keyword]
     [:page-id {:optional true} ::sm/uuid]
     [:component-id {:optional true} ::sm/uuid]]]

   [:mov-objects
    [:map {:title "MovObjectsChange"}
     [:type [:= :mov-objects]]
     [:page-id {:optional true} ::sm/uuid]
     [:component-id {:optional true} ::sm/uuid]
     [:ignore-touched {:optional true} :boolean]
     [:parent-id ::sm/uuid]
     [:shapes ::sm/any]
     [:index {:optional true} [:maybe :int]]
     [:after-shape {:optional true} ::sm/any]
     [:restore-component-nesting {:optional true} :boolean]
     [:allow-altering-copies {:optional true} :boolean]]]

   [:reorder-children
    [:map {:title "ReorderChildrenChange"}
     [:type [:= :reorder-children]]
     [:page-id {:optional true} ::sm/uuid]
     [:component-id {:optional true} ::sm/uuid]
     [:ignore-touched {:optional true} :boolean]
     [:allow-altering-copies {:optional true} :boolean]
     [:parent-id ::sm/uuid]
     [:shapes ::sm/any]]]

   [:add-page
    [:map {:title "AddPageChange"}
     [:type [:= :add-page]]
     [:id {:optional true} ::sm/uuid]
     [:name {:optional true} :string]
     [:page {:optional true} ::sm/any]]]

   [:mod-page
    [:map {:title "ModPageChange"}
     [:type [:= :mod-page]]
     [:id ::sm/uuid]
     ;; A nil background or pixel grid override removes the override.
     [:background {:optional true} [:maybe ctc/schema:hex-color]]
     [:background-token {:optional true} [:maybe cto/schema:token-name]]
     [:name {:optional true} :string]
     [:pixel-grid-color {:optional true} [:maybe ctc/schema:hex-color]]
     [:pixel-grid-opacity {:optional true} [:maybe ::sm/safe-number]]]]

   [:set-plugin-data schema:set-plugin-data-change]

   [:del-page
    [:map {:title "DelPageChange"}
     [:type [:= :del-page]]
     [:id ::sm/uuid]]]

   [:mov-page
    [:map {:title "MovPageChange"}
     [:type [:= :mov-page]]
     [:id ::sm/uuid]
     [:index :int]]]

   [:reg-objects
    [:map {:title "RegObjectsChange"}
     [:type [:= :reg-objects]]
     [:page-id {:optional true} ::sm/uuid]
     [:component-id {:optional true} ::sm/uuid]
     [:shapes [:vector {:gen/max 5} ::sm/uuid]]]]

   [:add-color
    [:map {:title "AddColorChange"}
     [:type [:= :add-color]]
     [:color ctc/schema:library-color]]]

   [:mod-color
    [:map {:title "ModColorChange"}
     [:type [:= :mod-color]]
     [:color ctc/schema:library-color]]]

   [:del-color
    [:map {:title "DelColorChange"}
     [:type [:= :del-color]]
     [:id ::sm/uuid]]]

   [:add-media
    [:map {:title "AddMediaChange"}
     [:type [:= :add-media]]
     [:object ctf/schema:media]]]

   [:mod-media
    [:map {:title "ModMediaChange"}
     [:type [:= :mod-media]]
     [:object ctf/schema:media]]]

   [:del-media
    [:map {:title "DelMediaChange"}
     [:type [:= :del-media]]
     [:id ::sm/uuid]]]

   [:add-component
    [:map {:title "AddComponentChange"}
     [:type [:= :add-component]]
     [:id ::sm/uuid]
     [:name :string]
     [:path :string]
     [:main-instance-id ::sm/uuid]
     [:main-instance-page ::sm/uuid]
     ;; The SDK supplies variant identity on creation.
     [:variant-id {:optional true} ::sm/uuid]
     [:variant-properties {:optional true} [:vector ctv/schema:variant-property]]]]

   [:mod-component
    [:map {:title "ModComponentChange"}
     [:type [:= :mod-component]]
     [:id ::sm/uuid]
     [:name {:optional true} :string]
     [:path {:optional true} :string]
     [:variant-id {:optional true} ::sm/uuid]
     [:variant-properties {:optional true} [:vector ctv/schema:variant-property]]
     [:removed-attrs {:optional true} [:vector [:enum :annotation :variant-id :variant-properties]]]
     [:only-modified-at {:optional true} :boolean]]]

   [:del-component
    [:map {:title "DelComponentChange"}
     [:type [:= :del-component]]
     [:id ::sm/uuid]
     ;; Undo of a cut-paste also moves the shapes by this delta.
     [:delta {:optional true} ::gpt/point]
     [:skip-undelete? {:optional true} :boolean]]]

   [:restore-component
    [:map {:title "RestoreComponentChange"}
     [:type [:= :restore-component]]
     [:id ::sm/uuid]
     [:page-id ::sm/uuid]]]

   [:purge-component
    [:map {:title "PurgeComponentChange"}
     [:type [:= :purge-component]]
     [:id ::sm/uuid]]]

   [:add-typography
    [:map {:title "AddTypogrphyChange"}
     [:type [:= :add-typography]]
     [:typography ctt/schema:typography]]]

   [:mod-typography
    [:map {:title "ModTypogrphyChange"}
     [:type [:= :mod-typography]]
     [:typography ctt/schema:typography]]]

   [:del-typography
    [:map {:title "DelTypogrphyChange"}
     [:type [:= :del-typography]]
     [:id ::sm/uuid]]]

   [:set-tokens-lib
    [:map {:title "SetTokensLib"}
     [:type [:= :set-tokens-lib]]
     [:tokens-lib [:maybe ctob/schema:tokens-lib]]]]

   [:set-token
    [:map {:title "SetTokenChange"}
     [:type [:= :set-token]]
     [:set-id ::sm/uuid]
     [:token-id ::sm/uuid]
     [:attrs [:maybe cto/schema:token-attrs]]]]

   [:set-token-set
    [:map {:title "SetTokenSetChange"}
     [:type [:= :set-token-set]]
     [:id ::sm/uuid]
     [:attrs [:maybe ctob/schema:token-set-attrs]]]]

   [:set-token-theme
    [:map {:title "SetTokenThemeChange"}
     [:type [:= :set-token-theme]]
     [:id ::sm/uuid]
     [:attrs [:maybe ctob/schema:token-theme-attrs]]]]

   [:set-tokens-status
    [:map {:title "SetTokensStatus"}
     [:type [:= :set-tokens-status]]
     [:theme-ids [:set ::sm/uuid]]
     [:set-ids [:set ::sm/uuid]]]]

   [:set-own-tokens-status
    [:map {:title "SetOwnTokensStatus"}
     [:type [:= :set-own-tokens-status]]
     [:theme-ids [:maybe [:set ::sm/uuid]]]
     [:set-ids [:maybe [:set ::sm/uuid]]]]]

   [:rename-token-set-group
    [:map {:title "RenameTokenSetGroup"}
     [:type [:= :rename-token-set-group]]
     [:set-group-path [:vector :string]]
     [:set-group-fname :string]]]

   [:move-token-set
    [:map {:title "MoveTokenSet"}
     [:type [:= :move-token-set]]
     [:from-path [:vector :string]]
     [:to-path [:vector :string]]
     [:before-path [:maybe [:vector :string]]]
     [:before-group [:maybe :boolean]]]]

   [:move-token-set-group
    [:map {:title "MoveTokenSetGroup"}
     [:type [:= :move-token-set-group]]
     [:from-path [:vector :string]]
     [:to-path [:vector :string]]
     [:before-path [:maybe [:vector :string]]]
     [:before-group [:maybe :boolean]]]]

   [:set-base-font-size
    [:map {:title "ModBaseFontSize"}
     [:type [:= :set-base-font-size]]
     [:base-font-size :string]]]

   [:set-tokens-source
    [:map {:title "SetTokensSource"}
     [:type [:= :set-tokens-source]]
     [:file-id ::sm/uuid]
     [:library-id [:maybe ::sm/uuid]]]]

   [:validate-shapes
    [:map {:title "ValidateShapesChange"}
     [:type [:= :validate-shapes]]
     [:page-id ::sm/uuid]
     [:shape-ids [:vector ::sm/uuid]]
     [:context :string]]]])

(def schema:legacy-editor-change (editor-schema schema:legacy-operation))
(def schema:editor-change (editor-schema schema:operation))

(def ^:private resolved-schemas
  [[:patch-entry schema:patch-entry]
   [:patch-data schema:patch-data]
   [:patch-file-context schema:patch-context]])

(def schema:change (into schema:editor-change resolved-schemas))
(def schema:changes [:sequential {:gen/max 5 :gen/min 1} schema:change])
(def valid-change? (sm/lazy-validator schema:change))
(def valid-editor-change? (sm/lazy-validator schema:editor-change))
(def check-changes (sm/check-fn schema:changes))

(def resolved-types (into #{} (map first) resolved-schemas))

(defn resolved-change?
  [change]
  (contains? resolved-types (:type change)))

(defn patch-entry
  "Construct an entry patch from its explicit destination and effect."
  [target effect]
  (assoc (merge target effect) :type :patch-entry))

(defn patch-data
  [effect]
  (assoc effect :type :patch-data))

(defn patch-context
  [effect]
  (assoc effect :type :patch-file-context))
