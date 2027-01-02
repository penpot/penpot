;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.tokens.library-edit
  (:require
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.tokens :as cfo]
   [app.common.geom.point :as gpt]
   [app.common.logic.tokens :as clo]
   [app.common.path-names :as cpn]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.notifications :as ntf]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.util.i18n :refer [tr]]
   [app.util.storage :as storage]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

(declare set-selected-token-set-id)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TOKENS Getters
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn lookup-token-set
  ([state]
   (when-let [selected (dm/get-in state [:workspace-tokens :selected-token-set-id])]
     (lookup-token-set state selected)))
  ([state id]
   (some-> (dsh/lookup-tokens-lib state)
           (ctob/get-set id))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Helpers
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn editable-tokens-status?
  "True when file-id is the current file. Its activation status is editable
   even when its tokens come from an external source."
  [state file-id]
  (= file-id (:current-file-id state)))

(defn editable-tokens?
  "True when file-id is the current file and uses its own tokens source.
   Use this predicate when the file may be a connected library."
  [state file-id]
  (and (editable-tokens-status? state file-id)
       (cfo/editable-tokens? (dsh/lookup-file-data state file-id))))

(defn- check-editable-tokens!
  "Throws when the tokens of the current file come from an external library,
   so they can't be modified from this file."
  [state]
  (when-not (editable-tokens? state (:current-file-id state))
    (ex/raise :type :assertion
              :code :tokens-not-editable
              :hint "cannot modify the tokens of an external library")))

;; TODO HYMA: Copied over from workspace.cljs
(defn update-shape
  [id attrs]
  (assert (uuid? id) "expected valid uuid for `id`")

  (let [attrs (cts/check-shape-attrs attrs)]
    (ptk/reify ::update-shape
      ptk/WatchEvent
      (watch [_ _ _]
        (rx/of (dwsh/update-shapes [id] #(merge % attrs)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TOKENS TREE - Type folders
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Helper functions for localStorage persistence
(defn- get-unfolded-token-types-from-storage
  [file-id set-id]
  (get-in storage/user [:app.main.ui.workspace.tokens/unfolded-token-types file-id set-id] #{}))

(defn- save-unfolded-token-types-in-storage
  [file-id set-id types]
  (swap! storage/user update :app.main.ui.workspace.tokens/unfolded-token-types
         assoc-in [file-id set-id] (vec types)))

;; Helper functions for app state persistence
(defn- make-unfolded-token-types-state
  [file-id set-id types]
  {:file-id file-id
   :set-id set-id
   :types (set (or types #{}))})

(defn- get-unfolded-token-types-from-state
  [state]
  (let [value (get-in state [:workspace-tokens :unfolded-token-types])]
    (or (:types value) #{})))

(defn restore-unfolded-token-types
  "Loads unfolded token types from localStorage for the current file and set"
  []
  (ptk/reify ::restore-unfolded-token-types
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id (:current-file-id state)
            set-id  (get-in state [:workspace-tokens :selected-token-set-id])
            stored  (get-unfolded-token-types-from-storage file-id set-id)]
        (assoc-in state
                  [:workspace-tokens :unfolded-token-types]
                  (make-unfolded-token-types-state file-id set-id stored))))))

(defn open-token-type
  ([types type]
   (conj (or types #{}) type))
  ([type]
   (ptk/reify ::open-token-type
     ptk/UpdateEvent
     (update [_ state]
       (let [file-id   (:current-file-id state)
             set-id    (get-in state [:workspace-tokens :selected-token-set-id])
             types     (get-unfolded-token-types-from-state state)
             new-types (open-token-type types type)
             new-state (assoc-in state
                                 [:workspace-tokens :unfolded-token-types]
                                 (make-unfolded-token-types-state file-id set-id new-types))]
         (save-unfolded-token-types-in-storage file-id set-id
                                               new-types)
         new-state)))))

(defn close-token-type
  ([types type]
   (disj (or types #{}) type))
  ([type]
   (ptk/reify ::close-token-type
     ptk/UpdateEvent
     (update [_ state]
       (let [file-id   (:current-file-id state)
             set-id    (get-in state [:workspace-tokens :selected-token-set-id])
             types     (get-unfolded-token-types-from-state state)
             new-types (close-token-type types type)
             new-state (assoc-in state
                                 [:workspace-tokens :unfolded-token-types]
                                 (make-unfolded-token-types-state file-id set-id new-types))]
         (save-unfolded-token-types-in-storage file-id set-id
                                               new-types)
         new-state)))))

(defn
  toggle-token-type
  [type]
  (ptk/reify ::toggle-token-type
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id   (:current-file-id state)
            set-id    (get-in state [:workspace-tokens :selected-token-set-id])
            types     (get-unfolded-token-types-from-state state)
            new-types (if (contains? types type)
                        (close-token-type types type)
                        (open-token-type types type))
            new-state (assoc-in state
                                [:workspace-tokens :unfolded-token-types]
                                (make-unfolded-token-types-state file-id set-id new-types))]
        (save-unfolded-token-types-in-storage file-id set-id
                                              new-types)
        new-state))))

(defn clear-tokens-types
  []
  (ptk/reify ::clear-tokens-types
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id (:current-file-id state)
            set-id  (get-in state [:workspace-tokens :selected-token-set-id])]
        (save-unfolded-token-types-in-storage file-id set-id #{})
        (assoc-in state
                  [:workspace-tokens :unfolded-token-types]
                  (make-unfolded-token-types-state file-id set-id #{}))))))

(defn- get-token-types-by-set
  "Returns a map of set id to the token types present on that set of `lib`."
  [lib]
  (reduce (fn [result token-set]
            (let [set-id (ctob/get-id token-set)
                  types  (into #{} (map :type) (vals (ctob/get-tokens lib set-id)))]
              (cond-> result
                (seq types) (assoc set-id types))))
          {}
          (ctob/get-sets lib)))

(defn- unfold-token-types-in-storage
  [file-id types-by-set]
  (swap! storage/user update :app.main.ui.workspace.tokens/unfolded-token-types
         (fn [stored]
           (reduce-kv (fn [stored set-id types]
                        (update-in stored [file-id set-id]
                                   #(-> (set %) (into types) (vec))))
                      stored
                      types-by-set))))

(defn unfold-token-types
  "Unfolds all the token types present on every set of `lib`, keeping the ones
  already unfolded. The token sections restore their fold state from the storage
  on mount and on set selection, so it also needs to be persisted there."
  [lib]
  (ptk/reify ::unfold-token-types
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id  (:current-file-id state)
            selected (get-in state [:workspace-tokens :selected-token-set-id])
            ;; The panel keeps the selected set if it is part of the imported
            ;; library, and falls back to its first set otherwise.
            set-id   (or (some->> selected (ctob/get-set lib) (ctob/get-id))
                         (some->> (ctob/get-sets lib) (first) (ctob/get-id)))]
        (unfold-token-types-in-storage file-id (get-token-types-by-set lib))
        (cond-> state
          (some? set-id)
          (assoc-in [:workspace-tokens :unfolded-token-types]
                    (make-unfolded-token-types-state
                     file-id set-id
                     (get-unfolded-token-types-from-storage file-id set-id))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TOKENS TREE - Toggle tree nodes
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- remove-path
  [path paths]
  (->> paths
       (remove #(= % path))
       vec))

(defn add-path
  [path paths]
  (vec (conj paths path)))

(defn clear-tokens-paths
  []
  (ptk/reify ::clear-tokens-paths
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-tokens :folded-token-paths] []))))

(defn toggle-token-path
  [path]
  (ptk/reify ::toggle-token-path
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:workspace-tokens :folded-token-paths]
                 (fn [paths]
                   (let [paths (or paths [])]
                     (if (some #(= % path) paths)
                       (remove-path path paths)
                       (add-path path paths))))))))

(defn toggle-nested-token-path
  [token-type new-name]
  (ptk/reify ::toggle-nested-token-path
    ptk/UpdateEvent
    (update [_ state]
      (let [type-str (name token-type)
            segments (str/split new-name ".")
            n-groups (dec (count segments))]
        (if (pos? n-groups)
          (update-in state [:workspace-tokens :folded-token-paths]
                     (fn [paths]
                       (reduce (fn [ps i]
                                 (remove-path (str type-str "." (str/join "." (take i segments))) ps))
                               (or paths [])
                               (range 1 (inc n-groups)))))
          state)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TOKENS Actions
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn create-token-theme
  [token-theme]
  (let [new-token-theme token-theme]
    (ptk/reify ::create-token-theme
      ptk/WatchEvent
      (watch [it state _]
        (check-editable-tokens! state)
        (let [data       (dsh/lookup-file-data state)
              tokens-lib (dsh/lookup-tokens-lib state)]
          (if (and tokens-lib (ctob/get-theme tokens-lib (ctob/get-id token-theme)))
            (rx/of (ntf/show {:content (tr "errors.token-theme-already-exists")
                              :type :toast
                              :level :error
                              :timeout 9000}))
            (let [changes (-> (pcb/empty-changes it)
                              (pcb/with-library-data data)
                              (pcb/set-token-theme (ctob/get-id new-token-theme)
                                                   new-token-theme))]
              (rx/of (dch/commit-changes changes)))))))))

(defn update-token-theme
  [id token-theme]
  (ptk/reify ::update-token-theme
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [data       (dsh/lookup-file-data state)
            tokens-lib (dsh/lookup-tokens-lib state)]
        (if (and (not= id (ctob/get-id token-theme))
                 (ctob/get-theme tokens-lib (ctob/get-id token-theme)))
          (rx/of (ntf/show {:content (tr "errors.token-theme-already-exists")
                            :type :toast
                            :level :error
                            :timeout 9000}))
          (let [changes (-> (pcb/empty-changes it)
                            (pcb/with-library-data data)
                            (clo/generate-update-token-theme token-theme))]
            (rx/of (dwtp/commit-token-changes changes))))))))

(defn set-token-theme-active
  [id active?]
  (assert (uuid? id) "expected a uuid for `id`")
  (assert (boolean? active?) "expected a boolean for `active?`")
  (ptk/reify ::set-token-theme-active
    ptk/WatchEvent
    (watch [_ state _]
      (let [data          (dsh/lookup-file-data state)
            tokens-status (dsh/lookup-tokens-status state)
            tokens-lib    (dsh/lookup-tokens-lib state)
            changes       (-> (pcb/empty-changes)
                              (pcb/with-library-data data)
                              (clo/generate-set-theme-status tokens-status tokens-lib id active?))]

        (rx/of (dwtp/commit-token-changes changes))))))

(defn toggle-token-theme-active
  [id]
  (assert (uuid? id) "expected a uuid for `id`")
  (ptk/reify ::toggle-token-theme-active
    ptk/WatchEvent
    (watch [it state _]
      (let [data          (dsh/lookup-file-data state)
            tokens-status (dsh/lookup-tokens-status state)
            tokens-lib    (dsh/lookup-tokens-lib state)
            changes       (-> (pcb/empty-changes it)
                              (pcb/with-library-data data)
                              (clo/generate-toggle-theme tokens-status tokens-lib id))]
        (rx/of
         (dwtp/commit-token-changes changes))))))

(defn delete-token-theme
  [id]
  (assert (uuid? id) "expected a uuid for `id`")
  (ptk/reify ::delete-token-theme
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [data    (dsh/lookup-file-data state)
            changes (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (pcb/set-token-theme id nil))]
        (rx/of
         (dwtp/commit-token-changes changes))))))

(defn create-token-set
  [token-set]
  (assert (ctob/token-set? token-set) "a token set is required") ;; TODO should check token-set-schema?
  (ptk/reify ::create-token-set
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [data    (dsh/lookup-file-data state)
            changes (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (pcb/set-token-set (ctob/get-id token-set) token-set))]
        (rx/of (set-selected-token-set-id (ctob/get-id token-set))
               (dch/commit-changes changes))))))

(defn rename-token-set
  [token-set new-name]
  (assert (ctob/token-set? token-set) "a token set is required") ;; TODO should check token-set-schema after renaming?
  (assert (string? new-name) "a new name is required") ;; TODO should assert normalized-set-name?
  (ptk/reify ::update-token-set
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [data    (dsh/lookup-file-data state)
            changes (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (pcb/rename-token-set (ctob/get-id token-set) new-name))]
        (rx/of (set-selected-token-set-id (ctob/get-id token-set))
               (dwtp/commit-token-changes changes))))))

(defn rename-token-set-group
  [set-group-path set-group-fname]
  (ptk/reify ::rename-token-set-group
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [changes (-> (pcb/empty-changes it)
                        (pcb/rename-token-set-group set-group-path set-group-fname))]
        (rx/of
         (dwtp/commit-token-changes changes))))))

(defn duplicate-token-set
  ([id]
   (duplicate-token-set id nil))
  ([id {:keys [id-ref]}]
   (ptk/reify ::duplicate-token-set
     ptk/WatchEvent
     (watch [it state _]
       (check-editable-tokens! state)
       (let [data       (dsh/lookup-file-data state)
             tokens-lib (dsh/lookup-tokens-lib state)
             suffix     (tr "workspace.tokens.duplicate-suffix")]

         (when-let [token-set (when tokens-lib
                                (ctob/duplicate-set id tokens-lib {:suffix suffix}))]
           (when id-ref (reset! id-ref (ctob/get-id token-set)))
           (let [changes (-> (pcb/empty-changes it)
                             (pcb/with-library-data data)
                             (pcb/set-token-set (ctob/get-id token-set) token-set))]
             (rx/of (set-selected-token-set-id (ctob/get-id token-set))
                    (dch/commit-changes changes)))))))))

(defn set-enabled-token-set
  [id enabled?]
  (assert (uuid? id) "expected a uuid for `id`")
  (assert (boolean? enabled?) "expected a boolean for `enabled?`")
  (ptk/reify ::set-enabled-token-set
    ptk/WatchEvent
    (watch [_ state _]
      (let [data          (dsh/lookup-file-data state)
            tokens-lib    (dsh/lookup-tokens-lib state)
            tokens-status (dsh/lookup-tokens-status state)
            changes       (-> (pcb/empty-changes)
                              (pcb/with-library-data data)
                              (clo/generate-set-enabled-token-set tokens-status tokens-lib id enabled?))]

        (rx/of (dwtp/commit-token-changes changes))))))

(defn toggle-token-set
  [id]
  (assert (uuid? id) "expected a uuid for `id`")
  (ptk/reify ::toggle-token-set
    ptk/WatchEvent
    (watch [_ state _]
      (let [data          (dsh/lookup-file-data state)
            tokens-lib    (dsh/lookup-tokens-lib state)
            tokens-status (dsh/lookup-tokens-status state)
            changes       (-> (pcb/empty-changes)
                              (pcb/with-library-data data)
                              (clo/generate-toggle-token-set tokens-status tokens-lib id))]

        (rx/of
         (dwtp/commit-token-changes changes))))))

(defn toggle-token-set-group
  [group-path]
  (ptk/reify ::toggle-token-set-group
    ptk/WatchEvent
    (watch [_ state _]
      (let [data          (dsh/lookup-file-data state)
            tokens-lib    (dsh/lookup-tokens-lib state)
            tokens-status (dsh/lookup-tokens-status state)
            changes       (-> (pcb/empty-changes)
                              (pcb/with-library-data data)
                              (clo/generate-toggle-token-set-group tokens-status tokens-lib group-path))]

        (rx/of
         (dwtp/commit-token-changes changes))))))

(defn import-tokens-lib
  [lib]
  (ptk/reify ::import-tokens-lib
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [data    (dsh/lookup-file-data state)
            status  (cfo/make-tokens-status-from-lib lib)
            changes (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (pcb/set-tokens-lib lib)
                        (pcb/set-tokens-status status))]
        (rx/of (dwtp/commit-token-changes changes)
               (unfold-token-types lib))))))

(defn set-tokens-source
  [library-id]
  (ptk/reify ::set-tokens-source
    ptk/WatchEvent
    (watch [it state _]
      (let [library (dsh/lookup-file state library-id)]
        (if (or (nil? library-id)
                (= library-id (:current-file-id state))
                (and (dsh/installed-library? state library) (nil? (:deleted-at library))))
          (let [changes (-> (pcb/empty-changes it)
                            (pcb/with-library-data (dsh/lookup-file-data state))
                            (clo/generate-set-tokens-source library)
                            (pcb/set-tokens-source library-id))]
            (rx/of (dwtp/commit-token-changes changes)))
          (rx/empty))))))

(defn delete-token-set
  [id]
  (ptk/reify ::delete-token-set
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [data    (dsh/lookup-file-data state)
            changes (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (pcb/set-token-set id nil))]
        (rx/of (dwtp/commit-token-changes changes))))))

(defn delete-token-set-group
  [path]
  (ptk/reify ::delete-token-set-group
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [data    (dsh/lookup-file-data state)
            changes (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (clo/generate-delete-token-set-group (dsh/lookup-tokens-lib state) path))]
        (rx/of (dwtp/commit-token-changes changes))))))

(defn drop-error
  [{:keys [error to-path]}]
  (ptk/reify ::drop-error
    ptk/WatchEvent
    (watch [_ _ _]
      (let [content (case error
                      :path-exists (tr "errors.token-set-exists-on-drop" to-path)
                      :parent-to-child (tr "errors.drop-token-set-parent-to-child")
                      nil)]
        (when content
          (rx/of
           (ntf/show {:content content
                      :type :toast
                      :level :error
                      :timeout 9000})))))))

;; FIXME: add schema for params

(defn drop-token-set-group
  [drop-opts]
  (ptk/reify ::drop-token-set-group
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (try
        (when-let [changes (clo/generate-move-token-set-group (pcb/empty-changes it) (dsh/lookup-tokens-lib state) drop-opts)]
          (rx/of
           (dwtp/commit-token-changes changes)))
        (catch :default e
          (rx/of
           (drop-error (ex-data e))))))))

;; FIXME: add schema for params

(defn drop-token-set
  [params]
  (ptk/reify ::drop-token-set
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (try
        (let [tokens-lib (dsh/lookup-tokens-lib state)
              changes    (-> (pcb/empty-changes it)
                             (clo/generate-move-token-set tokens-lib params))]
          (rx/of (dwtp/commit-token-changes changes)))
        (catch :default cause
          (rx/of (drop-error (ex-data cause))))))))

(defn- create-token-with-set
  "A special case when a first token is created and no set exists"
  [token]
  (ptk/reify ::create-token-and-set
    ptk/WatchEvent
    (watch [_ state _]
      (check-editable-tokens! state)
      (let [data
            (dsh/lookup-file-data state)

            set-name
            "Global"

            token-set
            (ctob/make-token-set :name set-name)

            hidden-theme                     ;; For legacy compatibility only
            (-> (ctob/make-hidden-theme)
                (ctob/enable-set set-name))

            token-status
            (ctos/make-tokens-status :active-theme-ids #{}
                                     :active-set-ids #{(ctob/get-id token-set)})

            changes
            (-> (pcb/empty-changes)
                (pcb/with-library-data data)
                (pcb/set-token-set (ctob/get-id token-set) token-set)
                (pcb/set-token (ctob/get-id token-set) (:id token) token)
                (pcb/set-token-theme (ctob/get-id hidden-theme)
                                     hidden-theme)
                (pcb/set-tokens-status token-status))]

        (rx/of (dwtp/commit-token-changes changes)
               (set-selected-token-set-id (ctob/get-id token-set)))))))

(defn create-token
  ([token] (create-token nil token))
  ([set-id token]
   (ptk/reify ::create-token
     ptk/WatchEvent
     (watch [it state _]
       (check-editable-tokens! state)
       (if-let [token-set (if set-id
                            (lookup-token-set state set-id)
                            (lookup-token-set state))]
         (let [data    (dsh/lookup-file-data state)
               token-type (:type token)
               changes (-> (pcb/empty-changes it)
                           (pcb/with-library-data data)
                           (pcb/set-token (ctob/get-id token-set)
                                          (:id token)
                                          token))]

           (rx/of (dwtp/commit-token-changes changes)
                  (ev/event (-> {::ev/name "create-token" :type token-type}
                                (merge (meta it))))))

         (rx/of (create-token-with-set token)))))))

(defn bulk-create-tokens
  [set-id token-ids type node new-node-name]
  (assert (uuid? set-id) "expected uuid for `set-id`")
  (assert (every? uuid? token-ids) "expected a collection of uuids for `token-ids`")
  (assert (keyword? type) "expected keyword for `type`")
  (assert (string? new-node-name) "expected string for `new-node-name`")

  (ptk/reify ::bulk-create-tokens
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [token-set (lookup-token-set state set-id)
            data    (dsh/lookup-file-data state)
            changes (reduce (fn [changes token-id]
                              (let [token     (-> (dsh/lookup-tokens-lib state)
                                                  (ctob/get-token (ctob/get-id token-set) token-id))
                                    new-name (->
                                              (cpn/split-path (:name token) :separator ".")
                                              (assoc (:depth node) new-node-name)
                                              (cpn/join-path :separator "." :with-spaces? false))
                                    token'    (->> (merge token {:name new-name
                                                                 :id (cthi/new-id! (:name new-name))})
                                                   (into {})
                                                   (ctob/make-token))]
                                (pcb/set-token changes (ctob/get-id token-set) (:id token') token')))
                            (-> (pcb/empty-changes it)
                                (pcb/with-library-data data))
                            token-ids)]
        (rx/of
         (dwtp/commit-token-changes changes)
         (ptk/data-event ::ev/event {::ev/name "bulk-create-tokens" :type type}))))))

(defn update-token
  "Change the token `id` of the set `set-id` (the selected one when nil)
  with `params`. Its commits take `undo-group` when given."
  ([id params] (update-token nil id params))
  ([set-id id params & {:keys [undo-group]}]
   (assert (uuid? id) "expected uuid for `id`")

   (ptk/reify ::update-token
     ptk/WatchEvent
     (watch [it state _]
       (check-editable-tokens! state)
       (let [token-set (if set-id
                         (lookup-token-set state set-id)
                         (lookup-token-set state))
             data      (dsh/lookup-file-data state)
             tokens-lib (dsh/lookup-tokens-lib state)]
         (when (and tokens-lib token-set)
           (let [token     (ctob/get-token tokens-lib (ctob/get-id token-set) id)
                 token'    (->> (merge token params)
                                (into {})
                                (ctob/make-token))
                 token-type (:type token)
                 changes   (-> (pcb/empty-changes it)
                               (pcb/with-library-data data)
                               (pcb/set-token (ctob/get-id token-set)
                                              id
                                              token')
                               (cond-> (some? undo-group) (assoc :undo-group undo-group)))]
             (toggle-token-path (str (name token-type) "." (:name token)))
             (rx/of (dwtp/commit-token-changes changes)
                    (ev/event (-> {::ev/name "edit-token" :type token-type}
                                  (merge (meta it))))))))))))

(defn bulk-update-tokens
  [set-id token-ids type old-path new-path & {:keys [undo-group]}]
  (dm/assert! (uuid? set-id))
  (dm/assert! (every? uuid? token-ids))
  (ptk/reify ::bulk-update-tokens
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [token-set (if set-id
                        (lookup-token-set state set-id)
                        (lookup-token-set state))
            data    (dsh/lookup-file-data state)
            changes (reduce (fn [changes token-id]
                              (let [token     (-> (dsh/lookup-tokens-lib state)
                                                  (ctob/get-token (ctob/get-id token-set) token-id))
                                    new-name (str/replace (:name token) old-path new-path)
                                    token'    (->> (merge token {:name new-name})
                                                   (into {})
                                                   (ctob/make-token))]
                                (pcb/set-token changes (ctob/get-id token-set) token-id token')))
                            (-> (pcb/empty-changes it)
                                (pcb/with-library-data data))

                            token-ids)

            changes (cond-> changes (some? undo-group) (assoc :undo-group undo-group))]
        (toggle-token-path (str (name type) "." old-path))
        (toggle-token-path (str (name type) "." new-path))
        (rx/of (dwtp/commit-token-changes changes)
               (ptk/data-event ::ev/event {::ev/name "bulk-update-tokens" :type type}))))))

(defn rename-token-group
  "Renames the group `node` of tokens of `type` in the set to `new-name`.
  With `update-references`, the shapes that use the tokens follow, and
  the tokens of the sets of `scope` (see `cfo/rename-scope`)."
  [set-id type node new-name & {:keys [update-references scope]}]
  (dm/assert! (uuid? set-id))
  (ptk/reify ::rename-token-group
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [data    (dsh/lookup-file-data state)
            tokens  (ctob/get-tokens (dsh/lookup-tokens-lib state) set-id)
            renames (ctob/token-group-renames tokens type node new-name)
            changes (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (clo/generate-rename-tokens set-id renames {:update-references update-references
                                                                    :scope scope}))]
        (rx/of (dwtp/commit-token-changes changes)
               (ptk/data-event ::ev/event {::ev/name "bulk-update-tokens" :type type}))))))

(defn delete-token
  [set-id token-id]
  (dm/assert! (uuid? set-id))
  (dm/assert! (uuid? token-id))
  (ptk/reify ::delete-token
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [data    (dsh/lookup-file-data state)
            tokens-lib (dsh/lookup-tokens-lib state)
            token-set (if set-id
                        (lookup-token-set state set-id)
                        (lookup-token-set state))]
        (when (and tokens-lib token-set)
          (let [token     (ctob/get-token tokens-lib (ctob/get-id token-set) token-id)
                token-type (:type token)

                changes (-> (pcb/empty-changes it)
                            (pcb/with-library-data data)
                            (pcb/set-token set-id token-id nil))]
            (rx/of (dwtp/commit-token-changes changes)
                   (ev/event (-> {::ev/name "delete-token" :type token-type}
                                 (merge (meta it)))))))))))

(defn bulk-delete-tokens
  [set-id token-ids]
  (dm/assert! (uuid? set-id))
  (dm/assert! (every? uuid? token-ids))
  (ptk/reify ::bulk-delete-tokens
    ptk/WatchEvent
    (watch [it state _]
      (check-editable-tokens! state)
      (let [data    (dsh/lookup-file-data state)
            changes (reduce (fn [changes token-id]
                              (pcb/set-token changes set-id token-id nil))
                            (-> (pcb/empty-changes it)
                                (pcb/with-library-data data))
                            token-ids)]
        (rx/of (dwtp/commit-token-changes changes)
               (ev/event {::ev/name "delete-token-node"}))))))

(defn duplicate-token
  [token-id]
  (dm/assert! (uuid? token-id))
  (ptk/reify ::duplicate-token
    ptk/WatchEvent
    (watch [_ state _]
      (check-editable-tokens! state)
      (when-let [token-set (lookup-token-set state)]
        (when-let [tokens-lib (dsh/lookup-tokens-lib state)]
          (when-let [token (ctob/get-token tokens-lib
                                           (ctob/get-id token-set)
                                           token-id)]
            (let [tokens (vals (ctob/get-tokens tokens-lib (ctob/get-id token-set)))
                  unames (map :name tokens)     ;; TODO: add function duplicate-token in tokens-lib
                  ;; "copy" is intentionally not translated here. Token names are validated
                  ;; against a restricted set of allowed characters (currently English-compatible),
                  ;; so translating this suffix could introduce invalid characters and break
                  ;; token name validation.
                  suffix "copy"
                  copy-name (cfh/generate-unique-name (:name token) unames :suffix suffix)
                  new-token (-> token
                                (ctob/reid (uuid/next))
                                (ctob/rename copy-name))]
              (rx/of (create-token new-token)))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TOKEN UI OPS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;



(defn assign-token-context-menu
  [{:keys [position] :as params}]

  (when params
    (assert (gpt/point? position) "expected a point instance for `position` param"))

  (ptk/reify ::show-token-context-menu
    ptk/UpdateEvent
    (update [_ state]
      (if params
        (update state :workspace-tokens assoc :token-context-menu params)
        (update state :workspace-tokens dissoc :token-context-menu)))))

(defn assign-token-node-context-menu
  [{:keys [position] :as params}]

  (when params
    (assert (gpt/point? position) "expected a point instance for `position` param"))

  (ptk/reify ::show-token-node-context-menu
    ptk/UpdateEvent
    (update [_ state]
      (if params
        (update state :workspace-tokens assoc :token-node-context-menu params)
        (update state :workspace-tokens dissoc :token-node-context-menu)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TOKEN-SET UI OPS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn assign-token-set-context-menu
  [{:keys [position] :as params}]
  (when params
    (assert (gpt/point? position) "expected valid point for `position` param"))

  (ptk/reify ::assign-token-set-context-menu
    ptk/UpdateEvent
    (update [_ state]
      (if params
        (update state :workspace-tokens assoc :token-set-context-menu params)
        (update state :workspace-tokens dissoc :token-set-context-menu)))))

(defn set-selected-token-set-id
  [id]
  (ptk/reify ::set-selected-token-set-id
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id (:current-file-id state)
            stored  (get-unfolded-token-types-from-storage file-id id)]
        (-> state
            (update :workspace-tokens assoc :selected-token-set-id id)
            (assoc-in [:workspace-tokens :unfolded-token-types]
                      (make-unfolded-token-types-state file-id id stored)))))))

(defn start-token-set-edition
  [edition-id]
  ;; Path string for edition of a group, UUID for edition of a set.
  (assert (or (string? edition-id) (uuid? edition-id)) "expected a string or uuid for `edition-id`")

  (ptk/reify ::start-token-set-edition
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-tokens assoc :token-set-edition-id edition-id))))

(defn start-token-set-creation
  [path]
  (assert (vector? path) "expected a vector for `path`")

  (ptk/reify ::start-token-set-creation
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-tokens assoc :token-set-new-path path))))

(defn clear-token-set-edition
  []
  (ptk/reify ::clear-token-set-edition
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-tokens dissoc :token-set-edition-id))))

(defn clear-token-set-creation
  []
  (ptk/reify ::clear-token-set-creation
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-tokens dissoc :token-set-new-path))))
