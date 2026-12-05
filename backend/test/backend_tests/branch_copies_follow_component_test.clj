;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.branch-copies-follow-component-test
  "Copies follow their integrated component. When the source's changes
  are brought into a branch, the copies of a local component end up as
  Penpot's component sync leaves them after the integrated component: an
  attribute no side overrode by hand follows the component, an attribute
  one side overrode keeps that side's value, and only an attribute both
  sides overrode differently is a conflict. A merge or an apply takes a
  branch only when it is up to date with the source, so only the update
  meets both sides' edits; the apply tests at the end check what the
  source's copy sync leaves on the branch an apply keeps.

  Each test builds a source file with a local component (main `:mi-id`) and one
  copy of it (`:copy-id`), branches it, edits one side or both and integrates.
  A component edit writes the main and, as the workspace's sync does,
  the untouched copy with `:ignore-touched`; an override writes the copy
  alone, which marks it touched."
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.branch-merge :as bm]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.repair :as cfr]
   [app.common.files.validate :as cfv]
   [app.common.logic.libraries :as cll]
   [app.common.types.container :as ctn]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files-branch :as fbranch]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- save
  "Apply `changes` to `file-id` through the RPC, as the workspace does."
  [profile file-id changes]
  (let [file (th/db-get :file {:id file-id})
        out  (th/command! {::th/type :update-file
                           ::rpc/profile-id (:id profile)
                           :id file-id
                           :session-id (uuid/random)
                           :revn (:revn file)
                           :vern (:vern file)
                           :features cfeat/supported-features
                           :changes changes})]
    (t/is (nil? (:error out)))))

(defn- get-file
  [profile file-id]
  (:result (th/command! {::th/type :get-file
                         ::rpc/profile-id (:id profile)
                         :id file-id})))

(defn- component-frame
  [id attrs]
  (merge (cts/setup-shape {:id id :name "Button" :type :frame
                           :x 0 :y 0 :width 100 :height 100
                           :parent-id uuid/zero :frame-id uuid/zero})
         attrs))

(defn- add-root
  [page-id id obj]
  {:type :add-obj :page-id page-id :id id
   :parent-id uuid/zero :frame-id uuid/zero :obj obj})

(defn- fills
  [color]
  [{:fill-color color :fill-opacity 1}])

(defn- set-fill
  "A hand edit of the fill of `id`: on a copy it marks the fill
  overridden."
  [page-id id color]
  {:type :mod-obj :page-id page-id :id id
   :operations [{:type :set :attr :fills :val (fills color)}]})

(defn- sync-fill
  "The fill the workspace's component sync writes on an untouched copy."
  [page-id id color]
  {:type :mod-obj :page-id page-id :id id
   :operations [{:type :set :attr :fills :val (fills color) :ignore-touched true}]})

(defn- copy-of
  [page-id id component-id main-id component-file]
  (add-root page-id id (component-frame id {:component-root true
                                            :component-id component-id
                                            :component-file component-file
                                            :shape-ref main-id})))

(defn- edit-component
  "Paint the component's main `color` and sync the copy `copy-id`."
  [page-id mi-id copy-id color]
  [(set-fill page-id mi-id color)
   (sync-fill page-id copy-id color)])

(def ^:private token-colors
  "The colour tokens `setup` adds to the source, by name."
  {"green" "#00ff00" "blue" "#0000ff" "red" "#ff0000" "yellow" "#ffff00"})

(defn- apply-fill-token
  "Apply the colour token `token-name` to the fill of `id` by hand, as
  the workspace's token application does: the token goes into
  `:applied-tokens` (on a copy this marks the fill overridden) and its
  colour into the fill without marking anything."
  [page-id id token-name]
  {:type :mod-obj :page-id page-id :id id
   :operations [{:type :set :attr :applied-tokens :val {:fill token-name}}
                {:type :set :attr :fills :val (fills (get token-colors token-name))
                 :ignore-touched true}]})

(defn- sync-fill-token
  "The token and fill the workspace's component sync writes on an
  untouched copy."
  [page-id id token-name]
  {:type :mod-obj :page-id page-id :id id
   :operations [{:type :set :attr :applied-tokens :val {:fill token-name} :ignore-touched true}
                {:type :set :attr :fills :val (fills (get token-colors token-name))
                 :ignore-touched true}]})

(defn- tokenize-component
  "Apply the token `token-name` to the component's main fill and sync the
  copy `copy-id`."
  [page-id mi-id copy-id token-name]
  [(apply-fill-token page-id mi-id token-name)
   (sync-fill-token page-id copy-id token-name)])

(defn- setup
  "A source file holding a local component (main `:mi-id`) with one copy
  (`:copy-id`) and a token set with the colour tokens `token-colors`,
  branched once. `n` numbers the profile and the file, so one test can
  build more than one. With `:override`, the copy's fill is overridden
  to that colour before branching, so the base holds the override."
  [n & {:keys [override]}]
  (let [profile   (th/create-profile* n {:is-active true})
        file      (th/create-file* n {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)
                                      :is-shared false})
        source-id (:id file)
        page-id   (-> (get-file profile source-id) :data :pages first)
        comp-id   (uuid/random)
        mi-id     (uuid/random)
        copy-id   (uuid/random)
        set-id    (uuid/random)]
    (save profile source-id
          [(add-root page-id mi-id (component-frame mi-id {:component-root true
                                                           :main-instance true
                                                           :component-id comp-id
                                                           :component-file source-id}))
           {:type :add-component :id comp-id :name "Button" :path ""
            :main-instance-id mi-id :main-instance-page page-id}
           (copy-of page-id copy-id comp-id mi-id source-id)
           {:type :set-token-set :id set-id :attrs {:id set-id :name "core"}}])
    (save profile source-id
          (mapv (fn [[token-name color]]
                  (let [token-id (uuid/random)]
                    {:type :set-token :set-id set-id :token-id token-id
                     :attrs {:id token-id :name token-name :type :color :value color}}))
                token-colors))
    (when override
      (save profile source-id [(set-fill page-id copy-id override)]))
    (let [branch (:result (th/command! {::th/type :create-file-branch
                                        ::rpc/profile-id (:id profile)
                                        :file-id source-id
                                        :name "copies"}))]
      {:profile        profile
       :source-id      source-id
       :page-id        page-id
       :comp-id        comp-id
       :mi-id          mi-id
       :copy-id        copy-id
       :branch-id      (:id branch)
       :branch-file-id (:branch-file-id branch)})))

(defn- merge-branch
  [{:keys [profile branch-id]} & {:as params}]
  (th/command! (merge {::th/type :merge-file-branch
                       ::rpc/profile-id (:id profile)
                       :branch-id branch-id}
                      params)))

(defn- update-branch
  [{:keys [profile branch-id]} & {:as params}]
  (th/command! (merge {::th/type :update-file-branch-from-source
                       ::rpc/profile-id (:id profile)
                       :branch-id branch-id}
                      params)))

(defn- shape
  [file page-id id]
  (get-in file [:data :pages-index page-id :objects id]))

(defn- fill
  [file page-id id]
  (-> (shape file page-id id) :fills first :fill-color))

(defn- validation-codes
  [file]
  (let [libs (db/run! th/*system* #(bfc/get-resolved-file-libraries % file))]
    (into #{} (map :code) (cfv/validate-file file libs))))

(defn- conflict-ids
  [out]
  (into #{} (map :id) (-> out :result :conflicts)))

;; --- a: one side edits the component, the other adds a copy

(t/deftest update-syncs-a-copy-the-branch-added-to-the-source-component
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id comp-id mi-id copy-id] :as ctx} (setup 1)
          new-copy (uuid/random)]
      (save profile source-id (edit-component page-id mi-id copy-id "#0000ff"))
      (save profile branch-file-id [(copy-of page-id new-copy comp-id mi-id branch-file-id)])

      (let [out (update-branch ctx)]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status))))

      (let [branch (get-file profile branch-file-id)]
        (t/is (= "#0000ff" (fill branch page-id mi-id)))
        (t/is (= "#0000ff" (fill branch page-id new-copy)))
        (t/is (= "#0000ff" (fill branch page-id copy-id)))
        (t/is (empty? (:touched (shape branch page-id copy-id))))
        (t/is (empty? (validation-codes branch)))))))

;; --- b: both sides edit the component, each syncs its copy

(defn- both-edit-component
  [{:keys [profile source-id branch-file-id page-id mi-id copy-id]}]
  (save profile branch-file-id (edit-component page-id mi-id copy-id "#00ff00"))
  (save profile source-id (edit-component page-id mi-id copy-id "#0000ff")))

(t/deftest update-of-a-component-both-sides-edited-conflicts-on-the-component-only
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (doseq [[side color] [[:branch "#00ff00"] [:source "#0000ff"]]]
      (t/testing (str "resolved to " side)
        (let [{:keys [profile branch-file-id page-id mi-id copy-id] :as ctx} (setup (if (= :branch side) 1 2))]
          (both-edit-component ctx)

          (let [out (update-branch ctx)]
            (t/is (= :conflicts (-> out :result :status)))
            (t/is (= #{mi-id} (conflict-ids out)))
            (t/is (= [[mi-id 1]] (mapv (juxt :id :copies-affected) (-> out :result :conflicts))))
            (t/is (= [#{copy-id}] (mapv #(into #{} (map :id) (:copies %)) (-> out :result :copies)))))

          (let [out (update-branch ctx :resolutions {mi-id side})]
            (t/is (nil? (:error out)))
            (t/is (= :updated (-> out :result :status))))

          (let [branch (get-file profile branch-file-id)]
            (t/is (= color (fill branch page-id mi-id)))
            (t/is (= color (fill branch page-id copy-id)))
            (t/is (empty? (:touched (shape branch page-id copy-id))))
            (t/is (empty? (validation-codes branch)))))))))

(t/deftest the-diff-shows-a-copy-the-rule-settled
  ;; both sides synced the copy from their own edit of the component:
  ;; the compare summary shows the copy as settled, following the
  ;; component, and lists it among the component's copies
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile branch-id comp-id mi-id copy-id] :as ctx} (setup 1)]
      (both-edit-component ctx)
      (let [out   (th/command! {::th/type :get-file-branch-diff
                                ::rpc/profile-id (:id profile)
                                :branch-id branch-id})
            diff  (:result out)
            entry (first (filter #(= copy-id (:id %)) (:changes diff)))]
        (t/is (nil? (:error out)))
        (t/is (= :settled (:status entry)))
        (t/is (= {:side :source :reason :follows-component} (get-in entry [:settled :attrs :fills])))
        (t/is (= [[mi-id 1]] (mapv (juxt :id :copies-affected) (:conflicts diff))))
        (t/is (= [[comp-id mi-id #{copy-id}]]
                 (mapv (juxt :component-id :main-id #(into #{} (map :id) (:copies %)))
                       (:copies diff))))))))

;; --- c: one side overrides the copy, the other edits the component

(t/deftest update-keeps-the-source-override-of-a-copy
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id mi-id copy-id] :as ctx} (setup 1)]
      (save profile source-id [(set-fill page-id copy-id "#ff0000")])
      (save profile branch-file-id (edit-component page-id mi-id copy-id "#00ff00"))

      (let [out (update-branch ctx)]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status))))

      (let [branch (get-file profile branch-file-id)]
        (t/is (= "#00ff00" (fill branch page-id mi-id)))
        (t/is (= "#ff0000" (fill branch page-id copy-id)))
        (t/is (contains? (:touched (shape branch page-id copy-id)) :fill-group))
        (t/is (empty? (validation-codes branch)))))))

;; --- d: both sides override the copy differently

(t/deftest update-of-a-copy-both-sides-overrode-is-a-conflict
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id copy-id] :as ctx} (setup 1)]
      (save profile branch-file-id [(set-fill page-id copy-id "#ff0000")])
      (save profile source-id [(set-fill page-id copy-id "#ffff00")])

      (let [out (update-branch ctx)]
        (t/is (= :conflicts (-> out :result :status)))
        (t/is (= #{copy-id} (conflict-ids out)))))))

;; --- e: one side resets an override the base holds, the other leaves
;; the copy alone

(defn- reset-copy
  "Reset the overrides of the copy `copy-id` in `file-id`, as the
  workspace's \"reset overrides\" does (`cll/generate-reset-component`)."
  [profile file-id page-id copy-id]
  (let [file    (get-file profile file-id)
        page    (ctn/make-container (get-in file [:data :pages-index page-id]) :page)
        changes (cll/generate-reset-component (pcb/empty-changes) file {file-id file} page copy-id)]
    (save profile file-id (:redo-changes changes))))

(defn- follows-component?
  "True when an edit of the component's fill on `file-id` reaches the
  copy through the component sync the workspace runs after the edit
  (`cll/generate-sync-file-changes`)."
  [profile file-id page-id comp-id mi-id copy-id]
  (save profile file-id [(set-fill page-id mi-id "#123456")])
  (let [file    (get-file profile file-id)
        changes (cll/generate-sync-file-changes (pcb/empty-changes) nil :components file-id
                                                comp-id file-id {file-id file} file-id)]
    (save profile file-id (:redo-changes changes))
    (= "#123456" (fill (get-file profile file-id) page-id copy-id))))

(t/deftest merge-keeps-a-reset-of-an-override-the-base-holds
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id comp-id mi-id copy-id] :as ctx}
          (setup 1 :override "#ff0000")]
      (reset-copy profile branch-file-id page-id copy-id)
      (t/testing "the reset clears the override on the branch"
        (let [branch (get-file profile branch-file-id)]
          (t/is (not (contains? (:touched (shape branch page-id copy-id)) :fill-group)))
          (t/is (= (fill branch page-id mi-id) (fill branch page-id copy-id)))))

      (let [out (merge-branch ctx)]
        (t/is (nil? (:error out)))
        (t/is (= :merged (-> out :result :status))))

      (let [source (get-file profile source-id)]
        (t/is (not (contains? (:touched (shape source page-id copy-id)) :fill-group)))
        (t/is (= (fill source page-id mi-id) (fill source page-id copy-id)))
        (t/is (empty? (validation-codes source))))
      (t/is (follows-component? profile source-id page-id comp-id mi-id copy-id)))))

(t/deftest update-keeps-a-reset-of-an-override-the-base-holds
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id comp-id mi-id copy-id] :as ctx}
          (setup 1 :override "#ff0000")]
      (reset-copy profile source-id page-id copy-id)
      (t/testing "the reset clears the override on the source"
        (let [source (get-file profile source-id)]
          (t/is (not (contains? (:touched (shape source page-id copy-id)) :fill-group)))
          (t/is (= (fill source page-id mi-id) (fill source page-id copy-id)))))

      (let [out (update-branch ctx)]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status))))

      (let [branch (get-file profile branch-file-id)]
        (t/is (not (contains? (:touched (shape branch page-id copy-id)) :fill-group)))
        (t/is (= (fill branch page-id mi-id) (fill branch page-id copy-id)))
        (t/is (empty? (validation-codes branch))))
      (t/is (follows-component? profile branch-file-id page-id comp-id mi-id copy-id)))))

;; --- tokens: the rule per applied-token slot

(defn- fill-token
  [file page-id id]
  (get-in (shape file page-id id) [:applied-tokens :fill]))

(t/deftest a-token-both-sides-applied-to-the-component-conflicts-on-it-only
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (doseq [[n side token] [[1 :branch "green"] [2 :source "blue"]]]
      (t/testing (str "resolved to " side)
        (let [{:keys [profile source-id branch-file-id page-id mi-id copy-id] :as ctx} (setup n)]
          (save profile branch-file-id (tokenize-component page-id mi-id copy-id "green"))
          (save profile source-id (tokenize-component page-id mi-id copy-id "blue"))

          (let [out (update-branch ctx)]
            (t/is (= :conflicts (-> out :result :status)))
            (t/is (= #{mi-id} (conflict-ids out))))

          (let [out  (update-branch ctx :resolutions {mi-id side})
                file (get-file profile branch-file-id)]
            (t/is (nil? (:error out)))
            (t/is (= :updated (-> out :result :status)))
            (t/is (= token (fill-token file page-id mi-id)))
            (t/is (= token (fill-token file page-id copy-id)))
            (t/is (= (get token-colors token) (fill file page-id copy-id)))
            (t/is (empty? (:touched (shape file page-id copy-id))))
            (t/is (empty? (validation-codes file)))))))))

(t/deftest a-token-one-side-applied-to-a-copy-by-hand-stays
  ;; the source overrides the copy, the branch edits the component
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id mi-id copy-id] :as ctx} (setup 1)]
      (save profile source-id [(apply-fill-token page-id copy-id "red")])
      (save profile branch-file-id (tokenize-component page-id mi-id copy-id "blue"))

      (let [out  (update-branch ctx)
            file (get-file profile branch-file-id)]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status)))
        (t/is (= "blue" (fill-token file page-id mi-id)))
        (t/is (= "red" (fill-token file page-id copy-id)))
        (t/is (= "#ff0000" (fill file page-id copy-id)))
        (t/is (contains? (:touched (shape file page-id copy-id)) :fill-group))
        (t/is (empty? (validation-codes file)))))))

(t/deftest a-token-both-sides-applied-to-a-copy-by-hand-is-a-conflict
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id copy-id] :as ctx} (setup 1)]
      (save profile branch-file-id [(apply-fill-token page-id copy-id "red")])
      (save profile source-id [(apply-fill-token page-id copy-id "yellow")])

      (let [out (update-branch ctx)]
        (t/is (= :conflicts (-> out :result :status)))
        (t/is (= #{copy-id} (conflict-ids out)))))))

(t/deftest a-token-applied-to-the-component-reaches-a-copy-the-other-side-added
  ;; the source tokenizes the component, the branch adds a copy
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id comp-id mi-id copy-id] :as ctx} (setup 1)
          new-copy (uuid/random)]
      (save profile source-id (tokenize-component page-id mi-id copy-id "green"))
      (save profile branch-file-id [(copy-of page-id new-copy comp-id mi-id branch-file-id)])

      (let [out  (update-branch ctx)
            file (get-file profile branch-file-id)]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status)))
        (t/is (= "green" (fill-token file page-id new-copy)))
        (t/is (= "#00ff00" (fill file page-id new-copy)))
        (t/is (empty? (:touched (shape file page-id new-copy))))
        (t/is (empty? (validation-codes file)))))))

;; --- f: the source deletes the component, the branch adds a copy

(t/deftest update-keeps-the-deleted-component-a-branch-copy-refers-to
  ;; the source deletes the component and purges it while the branch adds
  ;; a copy of it: the updated branch keeps the component deleted, with
  ;; the shapes a restore needs, as the workspace keeps a deleted
  ;; component one of its copies still refers to
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id comp-id mi-id copy-id] :as ctx} (setup 1)
          new-copy (uuid/random)]
      (save profile branch-file-id [(copy-of page-id new-copy comp-id mi-id branch-file-id)])
      (save profile source-id [{:type :del-obj :page-id page-id :id copy-id}
                               {:type :del-obj :page-id page-id :id mi-id}
                               {:type :del-component :id comp-id}
                               {:type :purge-component :id comp-id}])

      (let [out (update-branch ctx)]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status))))

      (let [branch    (get-file profile branch-file-id)
            component (get-in branch [:data :components comp-id])]
        (t/is (some? (shape branch page-id new-copy)))
        (t/is (nil? (shape branch page-id mi-id)))
        (t/is (true? (:deleted component)))
        (t/is (contains? (:objects component) mi-id))
        (t/is (empty? (validation-codes branch)))))))

(t/deftest update-keeps-a-component-the-branch-renamed-and-the-source-deleted
  ;; the source deletes the component while the branch renames it, and
  ;; the designer keeps the branch's component: the updated branch holds
  ;; it live under its new name, not deleted under a live main instance
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id comp-id mi-id] :as ctx} (setup 1)]
      (save profile branch-file-id [{:type :mod-component :id comp-id :name "Primary"}
                                    {:type :mod-obj :page-id page-id :id mi-id
                                     :operations [{:type :set :attr :name :val "Primary"}]}])
      (save profile source-id [{:type :del-component :id comp-id}
                               {:type :del-obj :page-id page-id :id mi-id}])

      (let [out (update-branch ctx)]
        (t/is (= :conflicts (-> out :result :status)))
        (t/is (= #{comp-id mi-id} (conflict-ids out))))

      (let [out (update-branch ctx :resolutions {comp-id :branch mi-id :branch})]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status))))

      (let [branch    (get-file profile branch-file-id)
            component (get-in branch [:data :components comp-id])]
        (t/is (= "Primary" (:name (shape branch page-id mi-id))))
        (t/is (= "Primary" (:name component)))
        (t/is (not (:deleted component)))
        (t/is (nil? (:objects component)))
        (t/is (empty? (validation-codes branch)))))))

;; --- apply: the source syncs its copies, the branch keeps its overrides

(defn- apply-branch
  [{:keys [profile branch-id]} & {:as params}]
  (th/command! (merge {::th/type :apply-file-branch
                       ::rpc/profile-id (:id profile)
                       :branch-id branch-id}
                      params)))

(defn- branch-row
  [{:keys [profile source-id branch-id]}]
  (->> (th/command! {::th/type :get-file-branches
                     ::rpc/profile-id (:id profile)
                     :file-id source-id})
       :result
       (filter #(= branch-id (:id %)))
       (first)))

(defn- with-source-sync
  "Run `f` with every apply recording, in the atom it receives, the copy
  sync changes the write into the source added on top of the branch's
  changes (the `:sync` of `integrate-into-source`)."
  [f]
  (let [seen      (atom [])
        integrate @#'fbranch/integrate-into-source]
    (with-redefs [fbranch/integrate-into-source
                  (fn [cfg params]
                    (let [result (integrate cfg params)]
                      (swap! seen conj (:sync result))
                      result))]
      (f seen))))

(defn- touches?
  "True when one of `changes` modifies the shape `id`."
  [changes id]
  (some #(and (= :mod-obj (:type %)) (= id (:id %))) changes))

(t/deftest apply-leaving-out-a-copy-override-keeps-it-on-the-branch
  ;; the branch edits the component and overrides its copy; the apply
  ;; takes the component and leaves the override out. The source's sync
  ;; makes its copy follow the component, and the branch keeps the
  ;; override as work still to apply
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id mi-id copy-id] :as ctx} (setup 1)]
      (save profile branch-file-id [(set-fill page-id mi-id "#00ff00")])
      (save profile branch-file-id [(set-fill page-id copy-id "#ff0000")])

      (with-source-sync
        (fn [seen]
          (let [out (apply-branch ctx :excluded #{(bm/change-key {:kind :shape :page-id page-id :id copy-id})})]
            (t/is (nil? (:error out)))
            (t/is (= :applied (-> out :result :status))))
          (t/testing "the source's write synced the copy on top of the branch's changes"
            (t/is (= 1 (count @seen)))
            (t/is (touches? (first @seen) copy-id)))))

      (t/testing "the source's copy follows the component"
        (let [source (get-file profile source-id)]
          (t/is (= "#00ff00" (fill source page-id mi-id)))
          (t/is (= "#00ff00" (fill source page-id copy-id)))
          (t/is (empty? (:touched (shape source page-id copy-id))))
          (t/is (empty? (validation-codes source)))))

      (t/testing "the branch keeps the override it left out"
        (let [branch (get-file profile branch-file-id)]
          (t/is (= "#00ff00" (fill branch page-id mi-id)))
          (t/is (= "#ff0000" (fill branch page-id copy-id)))
          (t/is (contains? (:touched (shape branch page-id copy-id)) :fill-group))
          (t/is (empty? (validation-codes branch))))
        (let [row (branch-row ctx)]
          (t/is (= 1 (:ahead row)))
          (t/is (= 0 (:behind row)))))

      (t/testing "a later apply takes the override"
        (let [out (apply-branch ctx)]
          (t/is (nil? (:error out)))
          (t/is (= :applied (-> out :result :status))))
        (let [source (get-file profile source-id)]
          (t/is (= "#ff0000" (fill source page-id copy-id)))
          (t/is (contains? (:touched (shape source page-id copy-id)) :fill-group)))))))

(t/deftest apply-of-everything-leaves-the-branch-equal-to-the-source
  ;; the branch edits the component without syncing its copy, as a save
  ;; outside the workspace leaves it: the source's write syncs the copy,
  ;; and the branch ends with the same copy as the source
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id mi-id copy-id] :as ctx} (setup 1)]
      (save profile branch-file-id [(set-fill page-id mi-id "#00ff00")])

      (with-source-sync
        (fn [seen]
          (let [out (apply-branch ctx)]
            (t/is (nil? (:error out)))
            (t/is (= :applied (-> out :result :status))))
          (t/testing "the source's write synced the copy on top of the branch's changes"
            (t/is (= 1 (count @seen)))
            (t/is (touches? (first @seen) copy-id)))))

      (let [source (get-file profile source-id)
            branch (get-file profile branch-file-id)
            ;; the branch names itself where the source names the source
            same   #(dissoc (shape %1 page-id %2) :component-file)]
        (t/is (= "#00ff00" (fill source page-id copy-id)))
        (t/is (= (same source mi-id) (same branch mi-id)))
        (t/is (= (same source copy-id) (same branch copy-id)))
        (t/is (empty? (validation-codes branch))))
      (let [row (branch-row ctx)]
        (t/is (= 0 (:ahead row)))
        (t/is (= 0 (:behind row)))))))

(defn- with-source-repair
  "Run `f` with every apply recording, in the atom it receives, the
  repair changes the write into the source added on top of the branch's
  changes (the `:repair` of `integrate-into-source`)."
  [f]
  (let [seen      (atom [])
        integrate @#'fbranch/integrate-into-source]
    (with-redefs [fbranch/integrate-into-source
                  (fn [cfg params]
                    (let [result (integrate cfg params)]
                      (swap! seen conj (:repair result))
                      result))]
      (f seen))))

(t/deftest apply-leaving-out-a-new-component-keeps-it-on-the-branch
  ;; the branch adds a component with a copy; the apply leaves the
  ;; component's entry out and takes its main shape and its copy. The
  ;; source repairs the shapes that name a component it lacks, and the
  ;; branch keeps its component, its main and its copy as work still to
  ;; apply
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id branch-file-id page-id] :as ctx} (setup 1)
          comp-id (uuid/random)
          main-id (uuid/random)
          copy-id (uuid/random)]
      (save profile branch-file-id
            [(add-root page-id main-id (component-frame main-id {:component-root true
                                                                 :main-instance true
                                                                 :component-id comp-id
                                                                 :component-file branch-file-id}))
             {:type :add-component :id comp-id :name "Card" :path ""
              :main-instance-id main-id :main-instance-page page-id}
             (copy-of page-id copy-id comp-id main-id branch-file-id)])

      (with-source-repair
        (fn [seen]
          (let [out (apply-branch ctx :excluded #{(bm/change-key {:kind :component :id comp-id})})]
            (t/is (nil? (:error out)))
            (t/is (= :applied (-> out :result :status))))
          (t/testing "the source's write repaired the shapes on top of the branch's changes"
            (t/is (= 1 (count @seen)))
            (t/is (seq (first @seen))))))

      (t/testing "the source keeps the shapes, detached from the component it lacks"
        (let [source (get-file profile source-id)]
          (t/is (not (contains? (get-in source [:data :components]) comp-id)))
          (t/is (some? (shape source page-id main-id)))
          (t/is (some? (shape source page-id copy-id)))
          (t/is (nil? (:component-id (shape source page-id main-id))))
          (t/is (nil? (:component-id (shape source page-id copy-id))))
          (t/is (empty? (validation-codes source)))))

      (t/testing "the branch keeps the component, its main and its copy"
        (let [branch (get-file profile branch-file-id)]
          (t/is (contains? (get-in branch [:data :components]) comp-id))
          (t/is (= comp-id (:component-id (shape branch page-id main-id))))
          (t/is (true? (:main-instance (shape branch page-id main-id))))
          (t/is (= comp-id (:component-id (shape branch page-id copy-id))))
          (t/is (= main-id (:shape-ref (shape branch page-id copy-id))))
          (t/is (empty? (validation-codes branch))))
        (t/is (pos? (:ahead (branch-row ctx))))))))

;; --- a merge or an apply that repaired its result says so

(defn- repaired-of
  "The repair report of an answer, as `{shape-id #{code ...}}`."
  [out]
  (reduce (fn [acc {:keys [shape-id code]}]
            (update acc shape-id (fnil conj #{}) code))
          {}
          (-> out :result :repaired)))

(t/deftest an-update-reports-what-its-repair-fixed
  ;; the validator finds the copy broken once and the repair renames it,
  ;; so the update says which shape it repaired and why
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile source-id page-id mi-id copy-id] :as ctx} (setup 1)
          calls (atom 0)
          copy  {:id copy-id :name "Button"}]
      (save profile source-id [(set-fill page-id mi-id "#00ff00")])
      (with-redefs [cfv/validate-file
                    (fn [file _libs]
                      (when (= 1 (swap! calls inc))
                        [{:code :component-not-found
                          :hint "the component of the copy is gone"
                          :file-id (:id file)
                          :page-id page-id
                          :shape-id copy-id
                          :shape copy}]))
                    cfr/repair-file
                    (fn [_file _libs _errors]
                      [{:type :mod-obj :page-id page-id :id copy-id
                        :operations [{:type :set :attr :name :val "Button (detached)"}]}])]
        (let [out (update-branch ctx)]
          (t/is (nil? (:error out)))
          (t/is (= :updated (-> out :result :status)))
          (t/is (= [{:code :component-not-found
                     :page-id page-id
                     :shape-id copy-id
                     :shape-name "Button"}]
                   (-> out :result :repaired))))))))

(t/deftest a-merge-reports-the-shapes-its-repair-detached
  ;; the merge leaves a new component's entry out, so the source's write
  ;; repairs its main and its copy
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile branch-file-id page-id] :as ctx} (setup 1)
          comp-id (uuid/random)
          main-id (uuid/random)
          copy-id (uuid/random)]
      (save profile branch-file-id
            [(add-root page-id main-id (component-frame main-id {:component-root true
                                                                 :main-instance true
                                                                 :component-id comp-id
                                                                 :component-file branch-file-id}))
             {:type :add-component :id comp-id :name "Card" :path ""
              :main-instance-id main-id :main-instance-page page-id}
             (copy-of page-id copy-id comp-id main-id branch-file-id)])

      (let [out      (merge-branch ctx :excluded #{(bm/change-key {:kind :component :id comp-id})})
            repaired (repaired-of out)]
        (t/is (nil? (:error out)))
        (t/is (= :merged (-> out :result :status)))
        (t/is (= #{main-id copy-id} (set (keys repaired))))
        (t/is (contains? (get repaired copy-id) :component-not-found))))))

(t/deftest an-apply-reports-the-shapes-its-repair-detached
  ;; the apply leaves a new component's entry out, so the source's write
  ;; repairs its main and its copy
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile branch-file-id page-id] :as ctx} (setup 1)
          comp-id (uuid/random)
          main-id (uuid/random)
          copy-id (uuid/random)]
      (save profile branch-file-id
            [(add-root page-id main-id (component-frame main-id {:component-root true
                                                                 :main-instance true
                                                                 :component-id comp-id
                                                                 :component-file branch-file-id}))
             {:type :add-component :id comp-id :name "Card" :path ""
              :main-instance-id main-id :main-instance-page page-id}
             (copy-of page-id copy-id comp-id main-id branch-file-id)])

      (let [out      (apply-branch ctx :excluded #{(bm/change-key {:kind :component :id comp-id})})
            repaired (repaired-of out)]
        (t/is (nil? (:error out)))
        (t/is (= :applied (-> out :result :status)))
        (t/is (= #{main-id copy-id} (set (keys repaired))))
        (t/is (contains? (get repaired copy-id) :component-not-found))
        (t/is (= #{"Button"} (into #{} (map :shape-name) (-> out :result :repaired))))))))

(t/deftest a-merge-that-repaired-nothing-says-so
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile branch-file-id page-id mi-id] :as ctx} (setup 1)]
      (save profile branch-file-id [(set-fill page-id mi-id "#00ff00")])
      (let [out (merge-branch ctx)]
        (t/is (nil? (:error out)))
        (t/is (= [] (-> out :result :repaired)))))))

;; --- a detach says what the validator still refuses

(defn- detach-branch
  [{:keys [profile branch-id]}]
  (th/command! {::th/type :detach-file-branch
                ::rpc/profile-id (:id profile)
                :branch-id branch-id}))

(defn- broken
  "A validation error of the shape `id`, named `name`, on `page-id`."
  [file page-id code id name]
  {:code code
   :hint "broken for the test"
   :file-id (:id file)
   :page-id page-id
   :shape-id id
   :shape {:id id :name name}})

(t/deftest a-detach-names-the-error-its-repair-could-not-fix
  ;; the validator keeps refusing the copy and the repair changes
  ;; nothing: the file is detached anyway, and the answer names the copy
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [page-id copy-id] :as ctx} (setup 1)]
      (with-redefs [cfv/validate-file
                    (fn [file _libs]
                      [(broken file page-id :ref-shape-not-found copy-id "Button")])
                    cfr/repair-file (fn [_file _libs _errors] [])]
        (let [out (detach-branch ctx)]
          (t/is (nil? (:error out)))
          (t/is (= :detached (-> out :result :status)))
          (t/is (= [] (-> out :result :repaired)))
          (t/is (= [{:code :ref-shape-not-found
                     :page-id page-id
                     :shape-id copy-id
                     :shape-name "Button"}]
                   (-> out :result :unrepaired))))))))

(t/deftest a-detach-tells-what-it-repaired-from-what-it-could-not
  ;; two shapes are broken and the repair fixes the main only
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [page-id mi-id copy-id] :as ctx} (setup 1)
          calls (atom 0)]
      (with-redefs [cfv/validate-file
                    (fn [file _libs]
                      (if (= 1 (swap! calls inc))
                        [(broken file page-id :invalid-main-instance mi-id "Button")
                         (broken file page-id :ref-shape-not-found copy-id "Button")]
                        [(broken file page-id :ref-shape-not-found copy-id "Button")]))
                    cfr/repair-file (fn [_file _libs _errors] [])]
        (let [out (detach-branch ctx)]
          (t/is (nil? (:error out)))
          (t/is (= [mi-id] (mapv :shape-id (-> out :result :repaired))))
          (t/is (= [copy-id] (mapv :shape-id (-> out :result :unrepaired)))))))))
