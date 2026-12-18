;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.changes
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.files.change-patches :as patches]
   [app.common.files.helpers :as cfh]
   [app.common.files.tokens :as cfo]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.schema :as sm]
   [app.common.schema.desc-native :as smd]
   [app.common.schema.generators :as sg]
   [app.common.time :as ct]
   [app.common.types.color :as ctc]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.grid :as ctg]
   [app.common.types.library :as ctl]
   [app.common.types.page :as ctp]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.token :as cto]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.types.typographies-list :as ctyl]
   [app.common.types.typography :as ctt]
   [app.common.types.variant :as ctv]
   [app.common.uuid :as uuid]
   [clojure.set :as set]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SCHEMAS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- decode-type
  [v]
  (if (string? (:type v)) (update v :type keyword) v))

(def ^:private legacy-operations
  [:multi {:dispatch :type
           :title "Operation"
           :decode/json decode-type
           ::smd/simplified true}
   [:assign
    [:map {:title "AssignOperation"}
     [:type [:= :assign]]
     ;; NOTE: the full decoding is happening on the handler because it
     ;; needs a proper context of the current shape and its type
     [:value [:map-of :keyword ::sm/any]]
     [:ignore-touched {:optional true} :boolean]
     [:ignore-geometry {:optional true} :boolean]]]
   [:set
    [:map {:title "SetOperation"}
     [:type [:= :set]]
     [:attr :keyword]
     [:val ::sm/any]
     [:ignore-touched {:optional true} :boolean]
     [:ignore-geometry {:optional true} :boolean]]]
   [:set-token-values
    [:map {:title "SetTokenValuesOperation"}
     [:type [:= :set-token-values]]
     ;; Token attribute to value, nil to mark it stale
     [:values [:map-of :keyword ::sm/any]]]]
   [:set-touched
    [:map {:title "SetTouchedOperation"}
     [:type [:= :set-touched]]
     [:touched [:maybe [:set :keyword]]]]]
   [:set-remote-synced
    [:map {:title "SetRemoteSyncedOperation"}
     [:type [:= :set-remote-synced]]
     [:remote-synced {:optional true} [:maybe :boolean]]]]])

(def ^:private atomic-typography (disj cto/typography-keys :typography))

(defn- valid-token-patch?
  [{assigned :set removed :remove :as patch}]
  (and (patches/disjoint-keys? patch)
       (or (seq assigned) (seq removed))
       (not (and (contains? assigned :typography)
                 (some atomic-typography (keys assigned))))))

(def schema:operation
  (let [token-key [::sm/one-of cto/all-keys]]
    (conj legacy-operations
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

    [:multi {:decode/json #(update % :grid-type keyword)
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
                ;; It's optional because files don't need the id for type :file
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
                               (cond
                                 (= :file object-type)
                                 (-> change
                                     (dissoc :object-id)
                                     (dissoc :page-id))

                                 (= :shape object-type)
                                 change

                                 :else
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
     ;; All props are optional, background can be nil because is the
     ;; way to remove already set background
     [:background {:optional true} [:maybe ctc/schema:hex-color]]
     [:background-token {:optional true} [:maybe cto/schema:token-name]]
     [:name {:optional true} :string]
     ;; Pixel grid display controls — nil removes the per-page override
     ;; and falls back to the default hardcoded grid color/opacity.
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
     ;; Only used by external processes (like Penpot SDK)
     [:variant-id {:optional true} ::sm/uuid]
     [:variant-properties {:optional true} [:vector ctv/schema:variant-property]]]]

   [:mod-component
    [:map {:title "ModComponentChange"}
     [:type [:= :mod-component]]
     [:id ::sm/uuid]
     [:name {:optional true} :string]
     [:path {:optional true} :string]
     [:variant-id {:optional true} ::sm/uuid]
     [:variant-properties {:optional true} [:vector ctv/schema:variant-property]]]]

   [:del-component
    [:map {:title "DelComponentChange"}
     [:type [:= :del-component]]
     [:id ::sm/uuid]
     ;; when it is an undo of a cut-paste, we need to undo the movement
     ;; of the shapes so we need to move them delta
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

(def schema:legacy-editor-change (editor-schema legacy-operations))
(def schema:editor-change (editor-schema schema:operation))

(defn- valid-context?
  [{:keys [add-features remove-features nil-features migrations remove] :as change}]
  (let [unique? #(or (nil? %) (and (vector? %) (= (count %) (count (set %)))))]
    (and (every? unique? [add-features remove-features migrations remove])
         (not-any? #(contains? change %) remove)
         (not (and (or add-features remove-features) nil-features))
         (not (and (some #{:features} remove) (or add-features remove-features nil-features)))
         (not-any? (set add-features) remove-features))))

(def ^:private resolved-schemas
  [[:patch-obj patches/schema:object]
   [:patch-record patches/schema:record]
   [:patch-file-data patches/schema:file-data]
   [:patch-file-context
    [:and
     [:map {:title "PatchFileContext" :closed true}
      [:type [:= :patch-file-context]]
      [:version {:optional true} [:maybe :int]]
      [:remove {:optional true} [:vector [:enum :version :features :migrations]]]
      [:nil-features {:optional true} [:enum true]]
      [:add-features {:optional true} [:vector :string]]
      [:remove-features {:optional true} [:vector :string]]
      [:migrations {:optional true} [:maybe [:vector :string]]]]
     [:fn valid-context?]]]])

(def resolved-types
  (into #{} (map first) resolved-schemas))

(defn resolved-change?
  [item]
  (contains? resolved-types (:type item)))

(defn requires-transit?
  "Check whether this indivisible vector contains an operation reserved for Transit."
  [items]
  (boolean
   (some (fn [{:keys [type operations] :as item}]
           (or (resolved-change? item)
               (and (= type :mod-obj)
                    (some #(= :patch-applied-tokens (:type %)) operations))))
         items)))

(def schema:change
  (into schema:editor-change resolved-schemas))

(def schema:changes
  [:sequential {:gen/max 5 :gen/min 1} schema:change])

(def valid-change?
  (sm/lazy-validator schema:change))

(def valid-editor-change?
  (sm/lazy-validator schema:editor-change))

(def check-changes
  (sm/check-fn schema:changes))

(def file-level-change-types
  "Change types that leave every page as it was. Used by the file schema
  validation to pick the pages it must check."
  #{:del-page :mov-page :patch-file-context :patch-file-data
    :add-color :mod-color :del-color
    :add-media :mod-media :del-media
    :add-component :mod-component :del-component :restore-component :purge-component
    :add-typography :mod-typography :del-typography
    :set-tokens-lib :set-token :set-token-set :set-token-theme :set-tokens-status :set-own-tokens-status
    :rename-token-set-group :move-token-set :move-token-set-group
    :set-base-font-size :set-tokens-source
    :validate-shapes})

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Specific helpers
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- without-obj
  "Return a vector with all elements equal to `o` removed."
  [coll o]
  (into [] (filter #(not= % o)) coll))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Page Transformation Changes
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:dynamic *touched-changes*
  "Track changes that touch shapes for the deferred pass. Dated batches
  retain their operation order; historical batches keep the original set."
  nil)

(def ^:dynamic *state*
  "A general purpose state to signal some out of order operations
  to the processor backend."
  nil)

(def ^:dynamic *reject-invalid-moves*
  "When true, a `:mov-objects` change whose parent or moved shapes do not
  exist raises `:invalid-move` instead of being skipped. Other refused
  moves (see `valid-move?`) are still skipped. Bound by the backend save
  path."
  false)

(defmulti process-change (fn [_ change _] (:type change)))
(defmulti process-operation (fn [_ op] (:type op)))

;; Changes Processing Impl

#_:clj-kondo/ignore
(defn- validate-shape
  [{:keys [id] :as shape} page-id]
  (when-not (cts/valid-shape? shape)
    (ex/raise :type :assertion
              :code :data-validation
              :hint (str "invalid shape found '" id "'")
              :page-id page-id
              :shape-id id
              ::sm/explain (cts/explain-shape shape))))

(defn- get-touched-component
  [data {:keys [id page-id component-id]}]
  (let [objects (if page-id
                  (-> data :pages-index (get page-id) :objects)
                  (-> data :components (get component-id) :objects))
        shape   (get objects id)
        croot   (ctn/get-component-shape objects shape {:allow-main? true})]

    (if (and (some? croot) (ctk/main-instance? croot))
      (:component-id croot)
      component-id)))

(defn- apply-context
  [file {:keys [add-features remove-features migrations] :as change}]
  (cond-> (reduce dissoc file (:remove change))
    (contains? change :version) (assoc :version (:version change))
    (or add-features remove-features)
    (update :features #(into (reduce disj (or % #{}) remove-features) add-features))
    (:nil-features change) (assoc :features nil)
    (contains? change :migrations)
    (assoc :migrations (when migrations (into (d/ordered-set) migrations)))))

(defn- finish-effects
  [file direct-touches]
  (if (seq @*touched-changes*)
    (let [data (reduce (fn [data change]
                         (let [meta' (meta change)
                               id    (get-touched-component data change)]
                           (if (and id (or (nil? direct-touches)
                                           (> (::ordinal meta') (get @direct-touches id -1))))
                             (binding [ct/*change-instant* (::received-at meta')]
                               (ctkl/set-component-modified data id))
                             data)))
                       (:data file)
                       @*touched-changes*)]
      (vreset! *touched-changes* (if direct-touches [] #{}))
      (assoc file :data data))
    file))

(defn- apply-resolved
  [file change mode links]
  (when (and (= mode :exact) (not (patches/target-present? (:data file) change)))
    (ex/raise :type :validation :code :missing-revision-target))
  (if (= :patch-file-context (:type change))
    (if (= mode :data)
      (ex/raise :type :validation :code :file-context-required)
      (apply-context file change))
    (let [data (patches/apply-data (:data file) change)]
      (when (and links (= :patch-obj (:type change)))
        (vswap! links patches/collect-links (:data file) data change))
      (assoc file :data data))))

(defn flatten-commit-redo
  "Keep the server's reception time on each operation without adding it to
  the public change schema or splitting the batch's touched pass."
  [commits]
  (into []
        (mapcat (fn [{:keys [received-at redo-changes]}]
                  (if received-at
                    (map #(vary-meta % assoc ::received-at received-at) redo-changes)
                    redo-changes)))
        commits))

(defn- apply-items
  [file items mode valid-target? libraries prepare-change]
  (let [dated?         (some #(-> % meta ::received-at) items)
        direct-touches (when dated? (volatile! {}))
        ordinal        (when dated? (volatile! -1))]
    (binding [*touched-changes* (volatile! (if dated? [] #{}))]
      (let [links (when (= mode :exact) (volatile! {}))]
        (letfn [(finish-links [file]
                  (when (and links (seq @links))
                    (patches/check-links (:data file) @links)
                    (vreset! links {}))
                  file)
                (apply-item [file change]
                  (if (resolved-change? change)
                    (apply-resolved (finish-effects file direct-touches) change mode links)
                    (let [file    (finish-links file)
                          ordinal (when ordinal (vswap! ordinal inc))
                          change  (cond-> change (some? ordinal) (vary-meta assoc ::ordinal ordinal))]
                      (binding [ct/*change-instant* (::received-at (meta change))
                                ctkl/*on-touch* (when (some? ordinal)
                                                  (fn [id] (vswap! direct-touches assoc id ordinal)))]
                        (if-let [data (process-change (:data file) change libraries)]
                          (assoc file :data data)
                          file)))))
                (step [file change]
                  (if (and valid-target? (not (valid-target? (:data file) change)))
                    (reduced nil)
                    (apply-item (cond-> file prepare-change (update :data prepare-change change))
                                change)))]
          (some-> (reduce step file items)
                  (finish-links)
                  (finish-effects direct-touches)))))))

(defn process-file-changes
  "Apply a single batch to file data and versioned context. Resolved
  values close the preceding batch of editor effects. An optional
  `valid-target?` checks each change against the current candidate data;
  a refusal returns nil instead of a partially applied file. Supply
  `libraries` only when validating new local editor changes. The internal
  `prepare-change` hook can fill in candidate data before an accepted change
  without splitting or flushing the deferred effects."
  ([file items] (process-file-changes file items :file))
  ([file items mode] (process-file-changes file items mode nil))
  ([file items mode valid-target?]
   (process-file-changes file items mode valid-target? nil))
  ([file items mode valid-target? libraries]
   (check-changes items)
   (apply-items file items mode valid-target? libraries nil))
  ([file items mode valid-target? libraries prepare-change]
   (check-changes items)
   (apply-items file items mode valid-target? libraries prepare-change)))

(defn process-changes
  ([data items]
   (process-changes data items true nil))

  ([data items verify?]
   (process-changes data items verify? nil))

  ([data items verify? libraries]
   (when verify?
     (check-changes items))
   (:data (apply-items {:data data} items :data nil libraries nil))))

(defn- get-frame-descendant-ids
  "Ids below `id` whose `:frame-id` a move rewrites; the walk stops at
  boards, as `update-frame-id` in `:mov-objects` does."
  [objects id]
  (let [shape (get objects id)]
    (when-not (cfh/frame-shape? shape)
      (mapcat #(cons % (get-frame-descendant-ids objects %))
              (get shape :shapes)))))

(defn- get-change-candidate-ids
  [old-objects new-objects change]
  (case (:type change)
    :add-obj
    (let [parent-id (or (:parent-id change) (:frame-id change))]
      [(:id change)
       (if (contains? new-objects parent-id) parent-id uuid/zero)])

    (:mod-obj :patch-obj :fix-obj)
    [(:id change)]

    :patch-record
    (when (or (not= :modify (:op change)) (:objects-state change))
      (concat (keys old-objects) (keys new-objects)))

    :del-obj
    (let [id     (:id change)
          target (get old-objects id)]
      (when (some? target)
        (into [id (or (:parent-id target) (:frame-id target))]
              (cfh/get-children-ids old-objects id))))

    :mov-objects
    (let [shapes (:shapes change)]
      (-> [(:parent-id change)]
          (into shapes)
          (into (keep #(dm/get-in old-objects [% :parent-id])) shapes)
          (into (mapcat #(get-frame-descendant-ids new-objects %)) shapes)))

    :reg-objects
    (let [shapes (:shapes change)]
      (into (vec shapes) (mapcat #(cfh/get-parent-ids new-objects %)) shapes))

    :reorder-children
    [(:parent-id change)]

    nil))

(defn get-candidate-object-ids
  "Ids on `page-id` that `changes` may have added, edited or removed;
  it may hold unchanged ids but never misses a changed one."
  [old-objects new-objects page-id changes]
  (into #{}
        (comp (filter #(= page-id (if (and (= :patch-record (:type %))
                                           (= :pages-index (:section %)))
                                    (:id %)
                                    (:page-id %))))
              (mapcat #(get-change-candidate-ids old-objects new-objects %))
              (remove nil?))
        changes))

;; --- Comment Threads

(defmethod process-change :set-comment-thread-position
  [data {:keys [page-id comment-thread-id position frame-id]} _]
  (d/update-in-when data [:pages-index page-id]
                    (fn [page]
                      (if (and position frame-id)
                        (update page :comment-thread-positions assoc
                                comment-thread-id {:frame-id frame-id
                                                   :position position})
                        (update page :comment-thread-positions dissoc
                                comment-thread-id)))))

;; --- Guides

(defmethod process-change :set-guide
  [data {:keys [page-id id params]} _]
  (if (nil? params)
    (d/update-in-when data [:pages-index page-id]
                      (fn [page]
                        (let [guides (get page :guides)
                              guides (dissoc guides id)]
                          (if (empty? guides)
                            (dissoc page :guides)
                            (assoc page :guides guides)))))

    (let [params (assoc params :id id)]
      (d/update-in-when data [:pages-index page-id] update :guides assoc id params))))

;; --- Flows

(defmethod process-change :set-flow
  [data {:keys [page-id id params]} _]
  (if (nil? params)
    (d/update-in-when data [:pages-index page-id]
                      (fn [page]
                        (let [flows (get page :flows)
                              flows (dissoc flows id)]
                          (if (empty? flows)
                            (dissoc page :flows)
                            (assoc page :flows flows)))))

    (let [params (assoc params :id id)]
      (d/update-in-when data [:pages-index page-id] update :flows assoc id params))))

;; --- Grids

(defmethod process-change :set-default-grid
  [data {:keys [page-id grid-type params]} _]
  (if (nil? params)
    (d/update-in-when data [:pages-index page-id]
                      (fn [page]
                        (let [default-grids (get page :default-grids)
                              default-grids (dissoc default-grids grid-type)]
                          (if (empty? default-grids)
                            (dissoc page :default-grids)
                            (assoc page :default-grids default-grids)))))
    (d/update-in-when data [:pages-index page-id] update :default-grids assoc grid-type params)))

;; --- Shape / Obj

;; The main purpose of this is ensure that all created shapes has
;; valid media references; so for make sure of it, we analyze each
;; shape added via `:add-obj` change for media usage, and if shape has
;; media refs, we put that media refs on the check list (on the
;; *state*) which will subsequently be processed and all incorrect
;; references will be corrected.  The media ref is anything that can
;; be pointing to a file-media-object on the shape, per example we
;; have fill-image, stroke-image, etc.

(defn- collect-shape-media-refs
  [state obj page-id]
  (let [media-refs
        (-> (cfh/collect-shape-media-refs obj)
            (not-empty))

        xform
        (map (fn [id]
               {:page-id page-id
                :shape-id (:id obj)
                :id id}))]

    (update state :media-refs into xform media-refs)))

(def ^:private token-values-kept-attrs
  "Shape attributes whose writes keep the `:token-values` of the shape."
  #{:name :applied-tokens :token-values :touched :remote-synced :position-data
    :selrect :points :transform :transform-inverse})

(defn- mark-token-values-stale
  "Mark stale every token of `shape` that keeps `:token-values`: the
  editors that keep them recompute the shape."
  [shape]
  (cond-> shape
    (contains? shape :token-values)
    (assoc :token-values {})))

(defn- writes-token-attrs?
  "True when `operations` write a shape attribute that may not match the
  `:token-values` of the shape."
  [operations]
  (some (fn [{:keys [type attr value]}]
          (case type
            :set    (not (contains? token-values-kept-attrs attr))
            :assign (some #(not (contains? token-values-kept-attrs %)) (keys value))
            false))
        operations))

(defmethod process-change :add-obj
  [data {:keys [id obj page-id component-id frame-id parent-id index ignore-touched]} _]
  ;; NOTE: we only perform hard validation on backend
  #?(:clj (validate-shape obj page-id))

  (let [obj              (mark-token-values-stale obj)
        update-container #(ctst/add-shape id obj % frame-id parent-id index ignore-touched)]

    (when *state*
      (swap! *state* collect-shape-media-refs obj page-id))

    (if page-id
      (d/update-in-when data [:pages-index page-id] update-container)
      (d/update-in-when data [:components component-id] update-container))))

(defn- process-operations
  [objects {:keys [page-id id operations] :as change}]
  (if-let [shape (get objects id)]
    (let [shape    (cond-> (reduce process-operation shape operations)
                     (writes-token-attrs? operations)
                     (mark-token-values-stale))
          touched? (-> shape meta ::ctn/touched)]
      ;; NOTE: processing operation functions can assign
      ;; the ::ctn/touched metadata on shapes, in this case we
      ;; need to report them for to be used in the second
      ;; phase of changes procesing
      (when touched? (some-> *touched-changes* (vswap! conj change)))

      (when (and *state* page-id)
        (swap! *state* collect-shape-media-refs shape page-id))

      ;; NOTE: we only perform hard validation on backend
      #?(:clj (validate-shape shape page-id))

      (assoc objects id shape))

    objects))

(defmethod process-change :mod-obj
  [data {:keys [page-id component-id] :as change} _]
  (if page-id
    (d/update-in-when data [:pages-index page-id :objects] process-operations change)
    (d/update-in-when data [:components component-id :objects] process-operations change)))

(defn- process-children-reordering
  [objects {:keys [parent-id shapes allow-altering-copies] :as change}]
  (if-let [old-shapes (dm/get-in objects [parent-id :shapes])]
    ;; Component sync owns copy child ordering.
    ;; The worker replays this on trimmed shapes: see `app.worker.trim`.
    (if (and (not allow-altering-copies)
             (ctk/in-component-copy? (get objects parent-id)))
      objects
      (let [id->idx
            (update-vals
             (->> (d/enumerate shapes)
                  (group-by second))
             (comp first first))

            new-shapes
            (vec (sort-by #(d/nilv (id->idx %) -1) < old-shapes))]

        (if (not= old-shapes new-shapes)
          (do
            (some-> *touched-changes* (vswap! conj change))
            (update objects parent-id assoc :shapes new-shapes))
          objects)))

    objects))

(defmethod process-change :reorder-children
  [data {:keys [page-id component-id] :as change} _]
  (if page-id
    (d/update-in-when data [:pages-index page-id :objects] process-children-reordering change)
    (d/update-in-when data [:components component-id :objects] process-children-reordering change)))

(defmethod process-change :del-obj
  [data {:keys [page-id component-id id ignore-touched]} _]
  (if page-id
    (d/update-in-when data [:pages-index page-id] ctst/delete-shape id ignore-touched)
    (d/update-in-when data [:components component-id] ctst/delete-shape id ignore-touched)))

(defmethod process-change :fix-obj
  [data {:keys [page-id component-id id] :as params} _]
  (letfn [(fix-container [container]
            (case (:fix params :broken-children)
              :broken-children (ctst/fix-broken-children container id)
              (ex/raise :type :internal
                        :code :fix-not-implemented
                        :fix (:fix params))))]
    (if page-id
      (d/update-in-when data [:pages-index page-id] fix-container)
      (d/update-in-when data [:components component-id] fix-container))))

(defn get-reg-object-ids
  "Groups and booleans recalculated by a registration, children first."
  [objects shapes]
  (let [xform (comp (mapcat #(cons % (cfh/get-parent-ids objects %)))
                    (filter #(contains? #{:group :bool} (get-in objects [% :type])))
                    (distinct)
                    (map (fn [id] [id (count (cfh/get-parent-ids objects id))])))]
    ;; Shared parents must follow children from all changed branches.
    (->> (sequence xform shapes)
         (sort-by second >)
         (map first))))

(defmethod process-change :reg-objects
  [data {:keys [page-id component-id shapes]} _]
  (letfn [(reg-objects [objects]
            (reduce #(d/update-when %1 %2 update-group %1)
                    objects (get-reg-object-ids objects shapes)))

          (set-mask-selrect [group children]
            (let [mask (first children)]
              (-> group
                  (assoc :selrect (-> mask :selrect))
                  (assoc :points  (-> mask :points))
                  (assoc :x       (-> mask :selrect :x))
                  (assoc :y       (-> mask :selrect :y))
                  (assoc :width   (-> mask :selrect :width))
                  (assoc :height  (-> mask :selrect :height))
                  (assoc :flip-x  (-> mask :flip-x))
                  (assoc :flip-y  (-> mask :flip-y)))))

          (update-group [group objects]
            (let [lookup   (d/getf objects)
                  children (get group :shapes)
                  group    (cond
                             ;; If the group is empty we don't make any changes. Will be removed by a later process
                             (empty? children)
                             group

                             ;; The worker replays this on trimmed shapes: see `app.worker.trim`.
                             (= :bool (:type group))
                             (path/update-bool-shape group objects)

                             (:masked-group group)
                             (->> (map lookup children)
                                  (set-mask-selrect group))

                             :else
                             (->> (map lookup children)
                                  (gsh/update-group-selrect group)))]
              #?(:clj (validate-shape group page-id))
              group))]

    (if page-id
      (d/update-in-when data [:pages-index page-id :objects] reg-objects)
      (d/update-in-when data [:components component-id :objects] reg-objects))))

(defn- calculate-invalid-targets
  [objects shape-id]
  (let [reduce-fn #(into %1 (calculate-invalid-targets objects %2))]
    (->> (get-in objects [shape-id :shapes])
         (reduce reduce-fn #{shape-id}))))

(defn valid-move?
  "True when `shape-id` can be moved into `parent-id` in `objects`: both
  exist, the target is not the shape or one of its descendants, the move
  creates no component nesting loop and, unless `allow-altering-copies`
  (or the deprecated `syncing`) is set, neither the origin nor the target
  is inside a component copy. The worker replays this on trimmed shapes:
  see `app.worker.trim`."
  [objects parent-id shape-id & {:keys [allow-altering-copies syncing]}]
  (let [shape  (get objects shape-id)
        parent (get objects parent-id)]
    (and (some? shape)
         (some? parent)
         (not ((calculate-invalid-targets objects shape-id) parent-id))
         (not (cfh/components-nesting-loop? objects shape-id parent-id))
         (or
          ;; In some cases (like a component swap) it's allowed to
          ;; change the structure of a copy
          allow-altering-copies

          ;; DEPRECATED, remove once v2.12 released
          syncing

          (and
           ;; We don't want to change the structure of component copies
           (not (ctk/in-component-copy? (get objects (:parent-id shape))))
           ;; We need to check the origin and target frames
           (not (ctk/in-component-copy? parent)))))))

(defmethod process-change :mov-objects
  ;; FIXME: ignore-touched is no longer used, so we can consider it deprecated
  [data {:keys [parent-id shapes index page-id component-id #_ignore-touched after-shape allow-altering-copies syncing]} _]
  (letfn [(insert-items [prev-shapes index shapes]
            (let [prev-shapes (or prev-shapes [])]
              (if index
                (d/insert-at-index prev-shapes index shapes)
                (cfh/append-at-the-end prev-shapes shapes))))

          (add-to-parent [parent index shapes]
            (update parent :shapes
                    (fn [parent-shapes]
                      (-> parent-shapes
                          (insert-items index shapes)
                          ;; We need to ensure that no `nil` in the shapes list
                          ;; after adding all the incoming shapes to the parent.
                          (d/vec-without-nils)))))

          (remove-from-old-parent [old-objects objects shape-id]
            (let [prev-parent-id (dm/get-in old-objects [shape-id :parent-id])]
              ;; Do nothing if the parent id of the shape is the same as
              ;; the new destination target parent id.
              (if (= prev-parent-id parent-id)
                objects
                (d/update-in-when objects [prev-parent-id :shapes]
                                  (fn [shapes]
                                    (-> shapes
                                        (d/without-obj shape-id)
                                        (d/vec-without-nils)))))))

          (update-parent-id [objects id]
            (d/update-when objects id
                           (fn [shape]
                             (cond-> (assoc shape :parent-id parent-id)
                               (not= (:parent-id shape) parent-id)
                               (mark-token-values-stale)))))

          ;; Updates the frame-id references that might be outdated
          (update-frame-id [frame-id objects id]
            (let [obj (some-> (get objects id)
                              (assoc :frame-id frame-id))]
              (cond-> objects
                (some? obj)
                (assoc id obj)

                ;; If we moving a frame, we DO NOT NEED update
                ;; children because the children will point correctly
                ;; to the frame what we are currently moving
                (not (cfh/frame-shape? obj))
                (as-> $$ (reduce (partial update-frame-id frame-id) $$ (:shapes obj))))))

          (validate-shape [objects #_:clj-kondo/ignore shape-id]
            #?(:clj (when-let [shape (get objects shape-id)]
                      (validate-shape shape page-id)))
            objects)

          (invalid-shape-ids [objects]
            (into []
                  (remove #(valid-move? objects parent-id %
                                        :allow-altering-copies allow-altering-copies
                                        :syncing syncing))
                  shapes))

          (move-objects [objects]
            (let [parent      (get objects parent-id)
                  invalid-ids (when (seq shapes) (invalid-shape-ids objects))]
              ;; Do not proceed with the move if parent does not
              ;; exists; this can happen on a race condition when an
              ;; inflight move operations lands when parent is deleted
              (if (and (seq shapes) (empty? invalid-ids))
                (let [index    (or (some-> (d/index-of (:shapes parent) after-shape) inc) index)
                      frame-id (if (cfh/frame-shape? parent)
                                 (:id parent)
                                 (:frame-id parent))]
                  (as-> objects $
                    ;; Add the new shapes to the parent object.
                    (d/update-when $ parent-id #(add-to-parent % index shapes))

                    ;; Update each individual shape link to the new parent
                    (reduce update-parent-id $ shapes)

                    ;; Analyze the old parents and clear the old links
                    ;; only if the new parent is different form old
                    ;; parent.
                    (reduce (partial remove-from-old-parent objects) $ shapes)

                    ;; Ensure that all shapes of the new parent has a
                    ;; correct link to the topside frame.
                    (reduce (partial update-frame-id frame-id) $ shapes)

                    ;; Perform validation of the affected shapes
                    (reduce validate-shape $ shapes)))

                (do
                  (when (and *reject-invalid-moves* (seq shapes))
                    (let [missing (into [] (remove #(contains? objects %)) shapes)
                          reason  (cond
                                    (nil? parent)   :parent-not-found
                                    (seq missing)   :shape-not-found)]
                      (when reason
                        (ex/raise :type :validation
                                  :code :invalid-move
                                  :hint "move cannot be applied"
                                  :details [{:code :invalid-move
                                             :hint "move cannot be applied"
                                             :page-id page-id
                                             :component-id component-id
                                             :parent-id parent-id
                                             :shape-ids (if (= reason :parent-not-found) shapes missing)
                                             :reason reason}]))))
                  objects))))]

    (if page-id
      (d/update-in-when data [:pages-index page-id :objects] move-objects)
      (d/update-in-when data [:components component-id :objects] move-objects))))

(defmethod process-change :add-page
  [data {:keys [id name page]} _]
  (when (and id name page)
    (ex/raise :type :conflict
              :hint "id+name or page should be provided, never both"))

  ;; NOTE: we only perform hard validation on backend. The page arrives
  ;; whole (duplicate page, undo of a page deletion), as the client holds
  ;; it, so each of its shapes is validated as `:add-obj` validates one.
  #?(:clj (doseq [shape (vals (:objects page))]
            (validate-shape shape (:id page))))

  (let [page (if (and (string? name) (uuid? id))
               (ctp/make-empty-page {:id id :name name})
               page)]
    (ctpl/add-page data page)))

(defmethod process-change :mod-page
  [data {:keys [id] :as params} _]
  (d/update-in-when data [:pages-index id]
                    (fn [page]
                      (let [name       (get params :name)
                            bg         (get params :background :not-found)
                            bg-token   (get params :background-token :not-found)
                            grid-color (get params :pixel-grid-color :not-found)
                            grid-op    (get params :pixel-grid-opacity :not-found)]
                        (cond-> page
                          (string? name)
                          (assoc :name name)

                          (string? bg)
                          (assoc :background bg)

                          (nil? bg)
                          (dissoc :background)

                          (string? bg-token)
                          (assoc :background-token bg-token)

                          (and (not= bg-token :not-found) (nil? bg-token))
                          (dissoc :background-token)

                          (string? grid-color)
                          (assoc :pixel-grid-color grid-color)

                          (and (not= grid-color :not-found) (nil? grid-color))
                          (dissoc :pixel-grid-color)

                          (number? grid-op)
                          (assoc :pixel-grid-opacity grid-op)

                          (and (not= grid-op :not-found) (nil? grid-op))
                          (dissoc :pixel-grid-opacity))))))

(defmethod process-change :set-plugin-data
  [data {:keys [object-type object-id page-id namespace key value]} _]
  (letfn [(update-fn [data]
            (if (some? value)
              (assoc-in data [:plugin-data namespace key] value)
              (d/update-in-when data [:plugin-data namespace] dissoc key)))]

    (case object-type
      :file
      (update-fn data)

      :page
      (d/update-in-when data [:pages-index object-id] update-fn)

      :shape
      (d/update-in-when data [:pages-index page-id :objects object-id] update-fn)

      :color
      (d/update-in-when data [:colors object-id] update-fn)

      :typography
      (d/update-in-when data [:typographies object-id] update-fn)

      :component
      (d/update-in-when data [:components object-id] update-fn))))

(defmethod process-change :del-page
  [data {:keys [id]} _]
  (ctpl/delete-page data id))

(defmethod process-change :mov-page
  [data {:keys [id index]} _]
  (update data :pages d/insert-at-index index [id]))

(defmethod process-change :add-color
  [data {:keys [color]} _]
  (ctl/add-color data color))

(defmethod process-change :mod-color
  [data {:keys [color]} _]
  (ctl/set-color data color))

(defmethod process-change :del-color
  [data {:keys [id]} _]
  (ctl/delete-color data id))

;; -- Media

(defmethod process-change :add-media
  [data {:keys [object]} _]
  (update data :media assoc (:id object) object))

(defmethod process-change :mod-media
  [data {:keys [object]} _]
  (d/update-in-when data [:media (:id object)] merge object))

(defmethod process-change :del-media
  [data {:keys [id]} _]
  (d/update-when data :media dissoc id))

;; -- Components

(defmethod process-change :add-component
  [data params _]
  (ctkl/add-component data params))

(defmethod process-change :mod-component
  [data params _]
  (ctkl/mod-component data params))

(defmethod process-change :del-component
  [data {:keys [id skip-undelete? delta]} _]
  (ctf/delete-component data id skip-undelete? delta))

(defmethod process-change :restore-component
  [data {:keys [id page-id]} _]
  (ctf/restore-component data id page-id))

(defmethod process-change :purge-component
  [data {:keys [id]} _]
  (ctf/purge-component data id))

;; -- Typography

(defmethod process-change :add-typography
  [data {:keys [typography]} _]
  (ctyl/add-typography data typography))

(defmethod process-change :mod-typography
  [data {:keys [typography]} _]
  (ctyl/update-typography data (:id typography) merge typography))

(defmethod process-change :del-typography
  [data {:keys [id]} _]
  (ctyl/delete-typography data id))

;; -- Design Tokens

(defmethod process-change :set-tokens-lib
  [data {:keys [tokens-lib]} _]
  (assoc data :tokens-lib tokens-lib))

(defmethod process-change :set-token
  [data {:keys [set-id token-id attrs]} _]
  (-> (cfo/ensure-tokens-lib data)
      (cfo/update-tokens-lib
       (fn [lib']
         (cond
           (not attrs)
           (ctob/delete-token lib' set-id token-id)

           (not (ctob/get-token lib' set-id token-id))
           (ctob/add-token lib' set-id (ctob/make-token attrs))

           :else
           (ctob/update-token lib' set-id token-id
                              (fn [prev-token]
                                (ctob/make-token (merge prev-token attrs)))))))))

(defmethod process-change :set-token-set
  [data {:keys [id attrs]} _]
  (-> (cfo/ensure-tokens-lib data)
      (cfo/update-tokens-lib
       (fn [lib']
         (cond
           (not attrs)
           (ctob/delete-set lib' id)

           (not (ctob/get-set lib' id))
           (ctob/add-set lib' (ctob/make-token-set attrs))

           :else
           (ctob/update-set lib' id (fn [_] (ctob/make-token-set attrs))))))))

(defmethod process-change :set-token-theme
  [data {:keys [id attrs]} _]
  (-> (cfo/ensure-tokens-lib data)
      (cfo/update-tokens-lib
       (fn [lib']
         (cond
           (not attrs)
           (ctob/delete-theme lib' id)

           (not (ctob/get-theme lib' id))
           (ctob/add-theme lib' (ctob/make-token-theme attrs))

           :else
           (ctob/update-theme lib'
                              id
                              (fn [prev-token-theme]
                                (ctob/make-token-theme (merge prev-token-theme attrs)))))))))

(defmethod process-change :set-tokens-status
  [data {:keys [theme-ids set-ids]} _]
  (-> (cfo/ensure-tokens-lib data)
      (cfo/update-tokens-status ctos/set-tokens-status theme-ids set-ids)))

(defmethod process-change :set-own-tokens-status
  [data {:keys [theme-ids set-ids]} _]
  (cfo/set-own-tokens-status data
                             (when (or (some? theme-ids) (some? set-ids))
                               (ctos/make-tokens-status :active-theme-ids theme-ids
                                                        :active-set-ids set-ids))))

(defmethod process-change :rename-token-set-group
  [data {:keys [set-group-path set-group-fname]} _]
  (-> (cfo/ensure-tokens-lib data)
      (cfo/update-tokens-lib ctob/rename-set-group set-group-path set-group-fname)))

(defmethod process-change :move-token-set
  [data {:keys [from-path to-path before-path before-group] :as changes} _]
  (-> (cfo/ensure-tokens-lib data)
      (cfo/update-tokens-lib ctob/move-set from-path to-path before-path before-group)))

(defmethod process-change :move-token-set-group
  [data {:keys [from-path to-path before-path before-group]} _]
  (-> (cfo/ensure-tokens-lib data)
      (cfo/update-tokens-lib ctob/move-set-group from-path to-path before-path before-group)))

;; --- Design Tokens configuration

(defmethod process-change :set-base-font-size
  [data {:keys [base-font-size]} _]
  (ctf/set-base-font-size data base-font-size))

(defmethod process-change :set-tokens-source
  [data {:keys [library-id]} _]
  (cfo/set-tokens-source data library-id))

;; --- Validate Shapes

(defn skip-validate-changes
  "Remove the :validate-shapes changes, for data where the shapes can't
  be validated (e.g. without the full file or its libraries)."
  [changes]
  (remove #(= :validate-shapes (:type %)) changes))

;; The frontend method of this change lives in `app.common.files.validate`,
;; which extends the processor here. The backend ignores the change.
#?(:clj
   (defmethod process-change :validate-shapes
     [data _ _]
     data))

;; === Operations

(def decode-shape-attrs
  (sm/decoder cts/schema:shape-attrs sm/json-transformer))

(defmethod process-operation :assign
  [{:keys [type] :as shape} {:keys [value] :as op}]
  (let [modifications (assoc value :type type)
        modifications (decode-shape-attrs modifications)]
    (reduce-kv (fn [shape k v]
                 (if (not= v (get shape k))
                   (process-operation shape {:type :set
                                             :attr k
                                             :val v
                                             :ignore-touched (:ignore-touched op)
                                             :ignore-geometry (:ignore-geometry op)})
                   shape))
               shape
               (dissoc modifications :type))))

(defmethod process-operation :set
  [shape op]
  (ctn/set-shape-attr shape
                      (:attr op)
                      (:val op)
                      :ignore-touched (:ignore-touched op)
                      :ignore-geometry (:ignore-geometry op)))

(defn apply-token-intent
  "Typography exclusion is part of the intent, even if the conflicting
  assignment did not exist when the change was built."
  [shape {assigned :set :as op}]
  (let [remove-keys (cond
                      (contains? assigned :typography) atomic-typography
                      (some atomic-typography (keys assigned)) #{:typography})]
    (if (or (seq assigned) (some #(contains? (:applied-tokens shape) %) (:remove op)))
      (patches/apply-tokens shape (update op :remove into remove-keys))
      shape)))

(defmethod process-operation :patch-applied-tokens
  [shape {:keys [ignore-touched restore-touched] :as op}]
  (let [result (apply-token-intent shape op)
        tokens (:applied-tokens result)]
    (if (= result shape)
      shape
      (let [groups (when (and restore-touched (ctk/in-component-copy? shape))
                     (ctn/get-token-groups shape tokens))
            touched (when (seq groups)
                      (into (set/difference (or (:touched shape) #{}) groups)
                            (set/intersection groups restore-touched)))]
        (cond-> (ctn/set-shape-attr shape :applied-tokens tokens
                                    :ignore-touched (or ignore-touched (some? restore-touched)))
          (seq touched) (assoc :touched touched)
          ;; An inverse may restore :remote-synced before the patch. A
          ;; concurrent override still makes this copy locally modified.
          (seq touched) (dissoc :remote-synced)
          (and touched (empty? touched)) (dissoc :touched)
          (::ctn/touched (meta shape)) (vary-meta assoc ::ctn/touched true))))))

(defmethod process-operation :set-token-values
  [shape {:keys [values]}]
  (update shape :token-values
          (fn [token-values]
            (reduce-kv (fn [token-values attr value]
                         (if (nil? value)
                           (dissoc token-values attr)
                           (assoc token-values attr value)))
                       (or token-values {})
                       values))))

(defmethod process-operation :set-touched
  [shape op]
  (let [touched  (:touched op)
        in-copy? (ctk/in-component-copy? shape)]
    (if (or (not in-copy?) (nil? touched) (empty? touched))
      (dissoc shape :touched)
      (assoc shape :touched touched))))

(defmethod process-operation :set-remote-synced
  [shape op]
  (let [remote-synced (:remote-synced op)
        in-copy?      (ctk/in-component-copy? shape)]
    (if (or (not in-copy?) (not remote-synced))
      (dissoc shape :remote-synced)
      (assoc shape :remote-synced true))))

(defmethod process-operation :default
  [_ op]
  (ex/raise :type :not-implemented
            :code :operation-not-implemented
            :context {:type (:type op)}))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Component changes detection
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Analyze one change and checks if if modifies the main instance of
;; any component, so that it needs to be synced immediately to the
;; main component. Return the ids of the components that need sync.

(defmulti components-changed (fn [_ change] (:type change)))

(defn affected-components
  "Main components containing an object, independent of whether this
  change should trigger a new synchronization."
  [file-data {:keys [id page-id component-id]}]
  (if page-id
    (let [page   (ctpl/get-page file-data page-id)
          ids    (cons id (cfh/get-parent-ids (:objects page) id))
          shapes (map #(ctn/get-shape page %) ids)]
      (into #{} (comp (filter :main-instance) (keep :component-id)) shapes))
    (when component-id #{component-id})))

(defmethod components-changed :mod-obj
  [file-data {:keys [operations] :as change}]
  (let [need-sync? (fn [operation]
                     ; We need to trigger a sync if the shape has changed any
                     ; attribute that participates in components synchronization.
                     (or (= (:type operation) :patch-applied-tokens)
                         (and (= (:type operation) :set)
                              (ctk/component-attr? (:attr operation)))))
        any-sync? (some need-sync? operations)]
    (when any-sync?
      (affected-components file-data change))))

(defmethod components-changed :mov-objects
  [file-data {:keys [page-id _component-id parent-id shapes] :as change}]
  (when page-id
    (let [page  (ctpl/get-page file-data page-id)
          xform (comp (filter :main-instance)
                      (map :component-id))

          check-shape
          (fn [shape-id others]
            (let [all-parents (map (partial ctn/get-shape page)
                                   (concat others (cfh/get-parent-ids (:objects page) shape-id)))]
              (into #{} xform all-parents)))]

      (reduce #(set/union %1 (check-shape %2 []))
              (check-shape parent-id [parent-id])
              shapes))))

(defmethod components-changed :add-obj
  [file-data {:keys [parent-id page-id _component-id] :as change}]
  (when page-id
    (let [page (ctpl/get-page file-data page-id)
          parents (map (partial ctn/get-shape page)
                       (cons parent-id (cfh/get-parent-ids (:objects page) parent-id)))
          xform (comp (filter :main-instance)
                      (map :component-id))]
      (into #{} xform parents))))

(defmethod components-changed :del-obj
  [file-data {:keys [id page-id _component-id] :as change}]
  (when page-id
    (let [page (ctpl/get-page file-data page-id)
          shape-and-parents (map (partial ctn/get-shape page)
                                 (cons id (cfh/get-parent-ids (:objects page) id)))
          xform (comp (filter :main-instance)
                      (map :component-id))]
      (into #{} xform shape-and-parents))))

(defmethod components-changed :default
  [_ _]
  nil)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Copies changes detection
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Analyze one change and checks if if modifies any shape belonging to
;; frames. Return the ids of the frames affected

(defn- parents-frames
  "Go through the parents and get all of them that are a frame."
  [id objects]
  (->> (cfh/get-parents-with-self objects id)
       (filter cfh/frame-shape?)))

(defmulti frames-changed (fn [_ change] (:type change)))

(defmethod frames-changed :mod-obj
  [file-data {:keys [id page-id _component-id operations]}]
  (when page-id
    (let [page       (ctpl/get-page file-data page-id)
          need-sync? (fn [operation]
                       ; Check if the shape has changed any
                       ; attribute that participates in components synchronization.
                       (and (= (:type operation) :set)
                            (contains? ctk/sync-attrs (:attr operation))))]

      (when (some need-sync? operations)
        (parents-frames id (:objects page))))))

(defmethod frames-changed :mov-objects
  [file-data {:keys [page-id _component-id parent-id shapes] :as change}]
  (when page-id
    (let [page  (ctpl/get-page file-data page-id)]
      (concat
       (parents-frames parent-id (:objects page))
       (mapcat #(parents-frames (:parent-id %) (:objects page)) shapes)))))

(defmethod frames-changed :add-obj
  [file-data {:keys [parent-id page-id _component-id] :as change}]
  (when page-id
    (let [page (ctpl/get-page file-data page-id)]
      (parents-frames parent-id (:objects page)))))

(defmethod frames-changed :del-obj
  [file-data {:keys [id page-id _component-id] :as change}]
  (when page-id
    (let [page (ctpl/get-page file-data page-id)]
      (parents-frames id (:objects page)))))

(defmethod frames-changed :default
  [_ _]
  nil)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Design Tokens changes detection
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private tokens-lib-change-types
  "Set of change types that modify the tokens library."
  #{:set-tokens-lib
    :set-token
    :set-token-set
    :set-token-theme
    :rename-token-set-group
    :move-token-set
    :move-token-set-group})

(defn- resolved-token-library?
  [{:keys [type set remove]}]
  (and (= type :patch-file-data)
       (or (contains? set :tokens-lib) (some #{:tokens-lib} remove))))

(defn tokens-lib-changed?
  "Check if a commit contains changes that modify the tokens library."
  [changes]
  (some #(or (tokens-lib-change-types (:type %)) (resolved-token-library? %)) changes))

(def ^:private notifiable-token-change-types
  "Set of change types that modify the structure of the tokens library sets
  or themes (as opposed to `:set-token`, which only edits a token's value)."
  #{:set-token-set
    :set-token-theme
    :rename-token-set-group
    :move-token-set
    :move-token-set-group})

(defn- get-library-structure
  [lib]
  (when (ctob/tokens-lib? lib)
    [(mapv (juxt ctob/get-id ctob/get-name) (ctob/get-sets lib))
     (mapv #(select-keys % [:id :name :group :sets]) (ctob/get-themes lib))]))

(defn notifiable-token-change-occured?
  "Check if a commit contains changes that modify the tokens library sets or
  themes structure (renamed/added/removed sets, theme set-membership, etc.)."
  ([changes]
   (some #(notifiable-token-change-types (:type %)) changes))
  ([changes before after]
   (or (notifiable-token-change-occured? changes)
       (and (some resolved-token-library? changes)
            (not= (get-library-structure before) (get-library-structure after))))))
