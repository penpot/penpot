;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-extended-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.changes-merge :as mch]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes.transforms :as gst]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.rpc.commands.files-update :as save]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :as t]
   [save-validation-d-test :as dt]
   [save-validation-equivalence :as eq]
   [save-validation-extended :as ext]
   [save-validation-extended-screen :as screen]
   [save-validation-incremental-test :as it]
   [save-validation-relations-test :as rt]))

(t/use-fixtures :each thi/test-fixture)

(def ^:private page @#'eq/page-id)
(def ^:private leaf @#'eq/rect-b)
(def ^:private path [:stored :data :pages-index page :objects])

(defn- attempt
  [params proof batches]
  (let [issued  (volatile! nil)
        route   (volatile! nil)
        events  (volatile! [])
        hooks   (ext/hooks (#'it/observe events) proof issued route)
        request (assoc params :commits (mapv #(th/editor-commit % (:revn params)) batches))
        reply   (with-redefs-fn hooks #(th/command! request))]
    (assoc reply :proof @issued :path @route :events @events)))

(defn- setup
  [& [prepare]]
  (let [profile (#'eq/create-profile)
        id      (#'eq/seed-file profile {})
        _       (when prepare (#'dt/replace-data id prepare))
        params  (#'dt/request profile id 0 "Strict")
        first   (attempt params nil [(get-in params [:commits 0 :changes])])]
    (t/is (= :new (:path first)))
    (t/is (= [:ref :schema] (#'it/checks first)))
    (t/is (true? (:tree (:proof first))))
    [(assoc params :revn 1) (:proof first)]))

(defn- check-hit
  [[params proof] batches]
  (let [id       (:id params)
        before   (:stored (#'eq/get-state id))
        changes  (vec (mapcat identity batches))
        expected (-> before (update :revn inc) (update :data cpc/process-changes changes))
        result   (attempt params proof batches)]
    (t/is (= :both (:path result)))
    (t/is (not-any? #{:ref :schema :index :preload :prefix} (:events result)))
    (t/is (= (:revn expected) (get-in result [:result :saved-revn]) (:revn (:proof result))))
    (t/is (= expected (:stored (#'eq/get-state id))))
    (t/is (= changes (:changes (last (#'eq/get-history id)))))
    [(update params :revn inc) (:proof result)]))

(t/deftest setters-can-revisit-the-same-leaf-in-separate-commits
  (check-hit (setup) [[(#'eq/set-attr page leaf :opacity 0.4)]
                      [(#'eq/set-attr page leaf :opacity 0.6)
                       (#'eq/set-attr page leaf :hidden true)]]))

(t/deftest changing-an-override-in-a-copy-preserves-its-reference
  (let [[params :as state] (setup #'rt/with-copy)
        child              (first (get-in (#'eq/get-state (:id params)) (into path [(thi/id :copy) :shapes])))]
    (check-hit state [[(#'eq/set-attr page child :opacity 0.25)]])
    (t/is (seq (get-in (#'eq/get-state (:id params)) (into path [child :touched]))))))

(t/deftest mixed-page-admits-an-ordinary-transfer
  (check-hit (setup #'rt/with-copy) [[@#'rt/move]]))

(t/deftest a-new-leaf-can-move-across-frames-and-be-removed
  (let [id (uuid/next)]
    (-> (setup #'rt/with-copy)
        (check-hit [[(th/add-rect-change page id)]])
        (check-hit [[{:type :mov-objects :page-id page :shapes [id] :parent-id @#'rt/frame}]])
        (check-hit [[{:type :del-obj :page-id page :id id}]]))))

(t/deftest deleting-the-main-keeps-ordinary-diagnostics
  (let [[params proof] (setup #'rt/with-copy)
        outcome        (attempt params proof [[{:type :del-obj :page-id page :id (thi/id :main)}]])]
    (t/is (some #{:ref} (:events outcome)))
    (t/is (some #(= :ref-shape-not-found (:code %)) (get-in outcome [:result :rejected :error :details])))
    (t/is (nil? (:proof outcome)))))

(t/deftest stale-evidence-does-not-suppress-multi-commit-preload
  (let [[params proof] (setup)
        result         (attempt params (dissoc proof :main)
                                [[(#'eq/set-attr page leaf :opacity 0.25)]
                                 [(#'eq/set-attr page leaf :hidden true)]])]
    (t/is (some #{:preload} (:events result)))
    (t/is (= [:ref :schema] (#'it/checks result)))))

(t/deftest invalid-suffix-retains-the-valid-prefix
  (let [[params proof] (setup)
        result         (attempt params proof [[(#'eq/set-attr page leaf :opacity 0.25)]
                                              [(#'eq/set-attr page leaf :width nil)]])]
    (t/is (some #{:preload} (:events result)))
    (t/is (some #{:prefix} (:events result)))
    (t/is (some? (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))
    (t/is (= 0.25 (get-in (#'eq/get-state (:id params)) (into path [leaf :opacity]))))))

(defn- get-case
  [scenario]
  (let [seed               (fn [data]
                             (let [file (with-meta {:id (:id data) :data (#'rt/with-copy data)}
                                          {:current-page-id page})]
                               (:data (tho/add-text file :text "Before"))))
        [params :as state] (setup seed)
        objects            (get-in (#'eq/get-state (:id params)) path)
        rects              [leaf @#'eq/rect-a (uuid/custom 11 0) (uuid/custom 11 1)]
        edits              (#'screen/get-edits page objects rects)]
    [state (get (into {} edits) scenario)]))

(defn- check-edit
  [scenario]
  (let [[state {:keys [forward reset]}] (get-case scenario)]
    (-> state (check-hit forward) (check-hit [reset]))))

(t/deftest movement-updates-points-and-selection-rectangle
  (check-edit :position))

(t/deftest changing-dimensions-keeps-transform-and-geometry
  (check-edit :size))

(t/deftest rotation-keeps-all-matrix-fields
  (check-edit :rotation))

(t/deftest style-can-combine-fill-opacity-and-locking
  (check-edit :style))

(t/deftest replacing-and-restoring-text
  (let [[state {:keys [forward reset]}] (get-case :text)
        [params :as edited]             (check-hit state forward)
        content                         (get-in (#'eq/get-state (:id params)) (into path [(thi/id :text) :content]))]
    (t/is (= "Updated text" (txt/content->text content)))
    (check-hit edited [reset])))

(t/deftest four-commits-skips-preload-only-on-the-proven-request
  (let [[[params proof] {:keys [forward]}] (get-case :four)
        request                            (assoc params :commits (mapv #(th/editor-commit % 1) forward))
        decoded                            (volatile! 0)
        decode                             transit/decode
        observe                            (fn [data & [opts]]
                                             (let [result (decode data opts)]
                                               (when (cts/shape? result) (vswap! decoded inc))
                                               result))
        sample                             (with-redefs [transit/decode observe]
                                             (#'screen/sample request proof :verify))]
    (t/is (pos? (:decodes sample)))
    (t/is (= @decoded (:decodes sample)))
    (t/is (nil? (get-in sample [:stages :preload])))
    (t/is (= 4 (count (get-in (last (#'eq/get-history (:id params))) [:payload :commits]))))))

(t/deftest a-copy-with-invalid-text-touched-still-gets-the-ordinary-error
  (let [[params proof] (setup #'rt/with-copy)
        child          (first (get-in (#'eq/get-state (:id params)) (into path [(thi/id :copy) :shapes])))
        apply-redo     @#'save/apply-redo-changes
        damaged        (fn [cfg file changes]
                         (assoc-in (apply-redo cfg file changes)
                                   [:data :pages-index page :objects child :touched] #{:text-content-text}))
        result         (with-redefs-fn {#'save/apply-redo-changes damaged}
                         #(attempt params proof [[(#'eq/set-attr page child :opacity 0.25)]]))]
    (t/is (some #{:ref} (:events result)))
    (t/is (some #(= :invalid-text-touched (:code %)) (get-in result [:result :rejected :error :details])))
    (t/is (nil? (:proof result)))))

(t/deftest adding-to-a-copy-keeps-ordinary-validation
  (let [[params proof] (setup #'rt/with-copy)
        change         (assoc (th/add-rect-change page (uuid/next))
                              :parent-id (thi/id :copy) :frame-id (thi/id :copy))
        result         (attempt params proof [[change]])]
    (t/is (some #{:ref} (:events result)))
    (t/is (nil? (:proof result)))))

(t/deftest a-transfer-with-the-wrong-frame-keeps-the-ordinary-error
  (let [[params proof] (setup #'rt/with-copy)
        apply-redo     @#'save/apply-redo-changes
        damaged        (fn [cfg file changes]
                         (assoc-in (apply-redo cfg file changes)
                                   [:data :pages-index page :objects leaf :frame-id] uuid/zero))
        result         (with-redefs-fn {#'save/apply-redo-changes damaged}
                         #(attempt params proof [[@#'rt/move]]))]
    (t/is (some #{:ref} (:events result)))
    (t/is (some #(= :invalid-frame (:code %)) (get-in result [:result :rejected :error :details])))
    (t/is (nil? (:proof result)))))

(t/deftest an-unexplained-final-write-restores-the-deferred-preload
  (let [[params proof] (setup)
        apply-redo     @#'save/apply-redo-changes
        damaged        (fn [cfg file changes]
                         (assoc-in (apply-redo cfg file changes)
                                   [:data :pages-index page :objects @#'eq/rect-a :opacity] "invalid"))
        result         (with-redefs-fn {#'save/apply-redo-changes damaged}
                         #(attempt params proof [[(#'eq/set-attr page leaf :opacity 0.25)]
                                                 [(#'eq/set-attr page leaf :hidden true)]]))]
    (t/is (= [:preload :ref :schema] (take 3 (filter #{:preload :ref :schema} (:events result)))))
    (t/is (some? (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))))

(defn- certified?
  [data]
  (let [data    (update-in data [:pages-index page :objects] omap/wrap)
        objects (get-in data [:pages-index page :objects])]
    (run! #(get objects %) (keys objects))
    (#'ext/certified-tree? {:data data} page)))

(t/deftest a-second-key-for-the-same-parent-disqualifies-the-page
  (let [[params] (setup #'rt/with-copy)
        data     (get-in (#'eq/get-state (:id params)) [:stored :data])
        alias    (uuid/next)
        base     (cpc/process-changes data [(#'rt/add :group alias @#'rt/frame)])]
    (t/is (certified? base))
    (t/is (not (certified? (update-in base [:pages-index page :objects alias]
                                      assoc :id @#'rt/source :shapes [leaf]))))))

(t/deftest a-disconnected-cycle-cannot-supply-a-tree-proof
  (let [[params] (setup)
        data     (get-in (#'eq/get-state (:id params)) [:stored :data])
        a        (uuid/next)
        b        (uuid/next)
        group    (fn [id parent]
                   (assoc (:obj (#'rt/add :group id parent)) :shapes [parent]))]
    (t/is (not (certified? (update-in data [:pages-index page :objects]
                                      assoc a (group a b) b (group b a)))))))

(t/deftest a-component-cannot-use-an-ordinary-subtree-as-its-main
  (let [[params] (setup #'rt/with-copy)
        data     (get-in (#'eq/get-state (:id params)) [:stored :data])]
    (t/is (certified? data))
    (t/is (not (certified? (assoc-in data [:components (thi/id :component) :main-instance-id]
                                     @#'rt/source))))))

(t/deftest a-registration-alongside-the-edit-keeps-ordinary-validation
  (let [[params proof] (setup #'rt/with-copy)
        result         (attempt params proof [[(#'eq/set-attr page leaf :opacity 0.25)
                                               {:type :reg-objects :page-id page :shapes [leaf]}]])]
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))))

(defn- count-decodes
  [width]
  (let [[params proof] (setup #(#'rt/prepare % width 2))
        commits        (mapv #(th/editor-commit [(#'eq/set-attr page leaf :opacity %)] 1) [0.25 0.5])]
    (:decodes (#'screen/sample (assoc params :commits commits) proof :verify))))

(t/deftest repeated-setters-do-not-decode-stationary-siblings
  (let [small (count-decodes 16)
        large (count-decodes 256)]
    (t/is (pos? small))
    (t/is (< small 16))
    (t/is (= small large))))

(t/deftest the-screen-checks-a-transfer-and-restores-the-original-tree
  (let [[[params] edit] (get-case :move)
        head            (assoc params :profile-id (:app.rpc/profile-id params))
        writer          (java.io.StringWriter.)
        before          (get-in (#'eq/get-state (:id head)) path)
        final           (#'screen/run-case writer head page {:page :fixture} [:move edit])
        rows            (map edn/read-string (str/split-lines (str writer)))]
    (t/is (= [:verify :both :original :original :both] (mapv :variant rows)))
    (t/is (= [:verify] (mapv :variant (filter :decodes rows))))
    (t/is (= before (get-in (#'eq/get-state (:id final)) path)))))

(t/deftest verification-alone-does-not-repeat-the-measurement
  (let [[[params] edit] (get-case :position)
        head            (assoc params :profile-id (:app.rpc/profile-id params))
        writer          (java.io.StringWriter.)]
    (#'screen/run-case writer head page {:page :fixture :verify-only true} [:position edit])
    (t/is (= [:verify] (mapv (comp :variant edn/read-string) (str/split-lines (str writer)))))))

(defn- get-group-move
  [params]
  (let [objects (get-in (#'eq/get-state (:id params)) path)]
    (-> (pcb/empty-changes nil page)
        (cls/generate-update-shapes [leaf] #(gst/move % (gpt/point 17 23)) objects {:translation? true})
        (pcb/resize-parents [leaf])
        :redo-changes
        mch/merge-reg-objects)))

(t/deftest a-translation-includes-the-resized-groups-in-the-same-commit
  (let [[params :as state] (setup #(#'rt/prepare % 2 2))
        changes            (get-group-move params)]
    (t/is (= 4 (count changes)))
    (t/is (every? #(= :mod-obj (:type %)) changes))
    (check-hit state [changes])))

(defn- get-group-decodes
  [width]
  (let [[params proof] (setup #(#'rt/prepare % width 2))
        changes        (get-group-move params)
        request        (assoc params :commits [(th/editor-commit changes 1)])]
    (t/is (= 4 (count changes)))
    (:decodes (#'screen/sample request proof :verify))))

(t/deftest checking-parent-geometry-does-not-decode-their-other-children
  (let [small (get-group-decodes 16)
        large (get-group-decodes 256)]
    (t/is (pos? small))
    (t/is (< small 16))
    (t/is (= small large))))

(t/deftest an-unexpected-parent-link-still-uses-ordinary-validation
  (let [[params proof] (setup #(#'rt/prepare % 2 2))
        changes        (get-group-move params)
        change         (#'eq/set-attr page @#'rt/source :frame-id uuid/zero)
        result         (attempt params proof [(conj changes change)])]
    (t/is (some #{:ref} (:events result)))
    (t/is (some #(= :invalid-frame (:code %)) (get-in result [:result :rejected :error :details])))
    (t/is (nil? (:proof result)))))

(defn- check-group-edit
  [scenario]
  (let [[params :as state] (setup #(#'rt/prepare % 2 2))
        objects            (get-in (#'eq/get-state (:id params)) path)
        edits              (into {} (#'screen/get-group-edits page objects))
        {:keys [groups operations forward reset]}
        (get edits scenario)]
    (t/is (pos? groups))
    (t/is (< groups operations))
    (-> state (check-hit forward) (check-hit [reset]))))

(t/deftest resizing-in-a-group-preserves-the-parent-edits
  (check-group-edit :size))

(t/deftest rotating-in-a-group-preserves-the-parent-edits
  (check-group-edit :rotation))

(t/deftest parent-setters-without-ignore-touched-take-the-ordinary-path
  (let [[params proof] (setup #(#'rt/prepare % 2 2))
        changes        (update-in (get-group-move params) [1 :operations 0] dissoc :ignore-touched)
        result         (attempt params proof [changes])]
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))))

(t/deftest an-unlink-after-library-resolution-cannot-authorize-a-shortcut
  (let [[params proof] (setup)
        library        (#'eq/seed-file (#'eq/create-profile) {})
        link           {:file-id (:id params) :library-file-id library}
        resolve-libs   bfc/get-resolved-file-libraries
        unlink         (fn [cfg file]
                         (let [libs (resolve-libs cfg file)]
                           (t/is (contains? libs library))
                           ;; A separate connection commits before the evidence query.
                           (th/db-delete! :file-library-rel link)
                           libs))]
    (th/db-insert! :file-library-rel link)
    (let [result (with-redefs [bfc/get-resolved-file-libraries unlink]
                   (attempt params proof [[(#'eq/set-attr page leaf :opacity 0.25)]]))]
      (t/is (= 2 (get-in result [:result :saved-revn])))
      (t/is (= [:ref :schema] (#'it/checks result)))
      (t/is (nil? (:proof result))))))

(t/deftest the-main-digest-must-match-the-bytes-the-save-actually-read
  (let [[params proof] (setup)
        get-file       save/get-file
        ;; Keep the revision and every fragment ID. Only the inline schema
        ;; differs from the main row the evidence query will read.
        other-input    (fn [cfg id]
                         (update (get-file cfg id) :data
                                 #(-> (blob/decode %)
                                      (assoc-in [:options :base-font-size] 42)
                                      blob/encode)))
        result         (with-redefs [save/get-file other-input]
                         (attempt params proof [[(#'eq/set-attr page leaf :opacity 0.25)]]))]
    (t/is (some #{:schema} (:events result)))
    (t/is (some? (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))
    (t/is (= 1 (get-in (#'eq/get-state (:id params)) [:stored :revn])))))

(defn- with-group-copy
  [data & [sibling]]
  (let [file (with-meta {:id (:id data) :data data} {:current-page-id page})]
    (:data (-> file
               (tho/add-frame :main)
               (tho/add-group :group :parent-label :main)
               (tho/add-rect :child :parent-label :group)
               (cond-> sibling (tho/add-rect :sibling :parent-label :group))
               (thc/make-component :component :main)
               (thc/instantiate-component :component :copy)))))

(defn- get-sync
  [params modify & labels]
  (let [id      (:id params)
        file    (assoc (:stored (#'eq/get-state id)) :id id)
        objects (get-in file [:data :pages-index page :objects])
        ids     (mapv thi/id (cons :child labels))
        changes (cls/generate-update-shapes (pcb/empty-changes nil page) ids modify objects {})
        edited  (update file :data cpc/process-changes (:redo-changes changes))]
    (#'screen/get-sync-changes edited page (thi/id :copy))))

(t/deftest the-sync-screen-preserves-the-registration-and-the-copy-reference
  (let [[params]     (setup with-group-copy)
        file         (assoc (:stored (#'eq/get-state (:id params))) :id (:id params))
        [edit]       (#'screen/get-sync-edits file page)
        head         (assoc params :profile-id (:app.rpc/profile-id params))
        writer       (java.io.StringWriter.)
        [change reg] (get-in edit [1 :forward 0])]
    (t/is (= :reg-objects (:type reg)))
    (t/is (= [:opacity] (mapv :attr (:operations change))))
    (#'screen/run-case writer head page {:page :fixture :verify-only true} edit)
    (t/is (= 1 (:groups (edn/read-string (str writer)))))
    (t/is (= (thi/id :child) (get-in (#'eq/get-state (:id params)) (into path [(:id change) :shape-ref]))))))

(t/deftest synchronizing-a-leaf-in-a-frame-registers-its-parents
  (let [[params :as state] (setup #'rt/with-copy)
        changes            (get-sync params #(assoc % :opacity 0.38))]
    (t/is (= [:mod-obj :reg-objects] (mapv :type changes)))
    (check-hit state [changes])))

(t/deftest synchronizing-a-moved-leaf-updates-the-copy-group
  (let [[params :as state] (setup with-group-copy)
        changes            (get-sync params #(gst/move % (gpt/point 20 30)))
        objects            #(get-in (#'eq/get-state (:id params)) path)
        group              (first (:shapes (get (objects) (thi/id :copy))))
        before             (:points (get (objects) group))]
    (t/is (= [:mod-obj :reg-objects] (mapv :type changes)))
    (check-hit state [changes])
    (t/is (not= before (:points (get (objects) group))))))

(t/deftest synchronizing-two-siblings-registers-their-group-once
  (let [[params :as state] (setup #(with-group-copy % true))
        changes            (get-sync params #(gst/move % (gpt/point 20 30)) :sibling)
        group              (first (get-in (#'eq/get-state (:id params)) (into path [(thi/id :copy) :shapes])))]
    (t/is (= [:mod-obj :mod-obj :reg-objects] (mapv :type changes)))
    (t/is (= 1 (count (filter #{group} (:shapes (peek changes))))))
    (check-hit state [changes])))

(t/deftest a-registration-in-a-separate-commit-keeps-the-ordinary-preload
  (let [[params proof] (setup with-group-copy)
        [edit reg]     (get-sync params #(assoc % :opacity 0.38))
        result         (attempt params proof [[edit] [reg]])]
    (t/is (= 2 (get-in result [:result :saved-revn])))
    (t/is (some #{:preload} (:events result)))
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))))

(t/deftest a-second-sync-can-rewrite-the-same-group-without-changing-it
  (let [[params :as state]           (setup with-group-copy)
        first-sync                   (get-sync params #(assoc % :opacity 0.38))
        [next-params :as next-state] (check-hit state [first-sync])
        second-sync                  (get-sync next-params #(assoc % :opacity 0.6))
        objects                      #(get-in (#'eq/get-state (:id params)) path)
        group                        (first (:shapes (get (objects) (thi/id :copy))))
        before                       (get (objects) group)]
    (check-hit next-state [second-sync])
    (t/is (= before (get (objects) group)))))

(t/deftest registering-an-unrelated-group-keeps-ordinary-validation
  (let [[params proof] (setup #'rt/with-copy)
        changes        (get-sync params #(assoc % :opacity 0.38))
        result         (attempt params proof [(update-in changes [1 :shapes] conj @#'rt/source)])]
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))))

(t/deftest registration-cannot-hide-a-derived-write-to-a-copy-link
  (let [[params proof] (setup with-group-copy)
        changes        (get-sync params #(assoc % :opacity 0.38))
        group          (first (get-in (#'eq/get-state (:id params)) (into path [(thi/id :copy) :shapes])))
        apply-redo     @#'save/apply-redo-changes
        damage         (fn [cfg file changes]
                         (assoc-in (apply-redo cfg file changes)
                                   [:data :pages-index page :objects group :frame-id] uuid/zero))
        result         (with-redefs-fn {#'save/apply-redo-changes damage}
                         #(attempt params proof [changes]))]
    (t/is (some #{:ref} (:events result)))
    (t/is (some #(= :invalid-frame (:code %)) (get-in result [:result :rejected :error :details])))
    (t/is (nil? (:proof result)))))

(defn- get-main-sync
  [params]
  (let [objects (get-in (#'eq/get-state (:id params)) path)
        update  #(assoc % :opacity 0.38)
        changes (cls/generate-update-shapes (pcb/empty-changes nil page) [(thi/id :child)] update objects {})]
    [(:redo-changes changes) (get-sync params update)]))

(t/deftest editing-a-main-and-syncing-the-copy-preserves-both-commits
  (let [[params :as state] (setup with-group-copy)
        batches            (get-main-sync params)
        now                (java.time.Instant/ofEpochMilli (inst-ms (ct/now)))]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (check-hit state batches))
    (t/is (= now (get-in (#'eq/get-state (:id params))
                         [:stored :data :components (thi/id :component) :modified-at])))
    (t/is (= batches (mapv :redo-changes (get-in (last (#'eq/get-history (:id params))) [:payload :commits]))))))

(t/deftest the-main-sync-screen-preserves-the-whole-file-sync
  (let [with-copies (fn [data]
                      (let [file (with-meta {:id (:id data) :data (with-group-copy data)} {:current-page-id page})]
                        (:data (thc/instantiate-component file :component :other-copy))))
        [params]    (setup with-copies)
        file        (assoc (:stored (#'eq/get-state (:id params))) :id (:id params))
        [edit]      (#'screen/get-main-edits file page)
        [main sync] (get-in edit [1 :forward])
        head        (assoc params :profile-id (:app.rpc/profile-id params))
        writer      (java.io.StringWriter.)]
    (t/is (= [(thi/id :child)] (mapv :id main)))
    (t/is (= [:mod-obj :mod-obj :reg-objects] (mapv :type sync)))
    (#'screen/run-case writer head page {:page :fixture :verify-only true} edit)
    (t/is (= 2 (:groups (edn/read-string (str writer)))))))

(t/deftest a-main-timestamp-cannot-hide-a-change-to-the-component
  (let [[params proof] (setup with-group-copy)
        batches        (get-main-sync params)
        apply-redo     @#'save/apply-redo-changes
        damage         (fn [cfg file changes]
                         (assoc-in (apply-redo cfg file changes)
                                   [:data :components (thi/id :component) :name] 42))
        result         (with-redefs-fn {#'save/apply-redo-changes damage}
                         #(attempt params proof batches))]
    (t/is (= [:preload :ref] (take 2 (filter #{:preload :ref :schema} (:events result)))))
    (t/is (some? (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))))

(t/deftest invalid-component-time-restores-both-checks
  (let [[params proof] (setup with-group-copy)
        batches        (get-main-sync params)
        apply-redo     @#'save/apply-redo-changes
        damage         (fn [cfg file changes]
                         (assoc-in (apply-redo cfg file changes)
                                   [:data :components (thi/id :component) :modified-at] "invalid"))
        result         (with-redefs-fn {#'save/apply-redo-changes damage}
                         #(attempt params proof batches))]
    (t/is (= [:preload :ref :schema] (take 3 (filter #{:preload :ref :schema} (:events result)))))
    (t/is (some? (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))))

(t/deftest a-failed-sync-keeps-only-the-main-commit
  (let [[params proof] (setup with-group-copy)
        batches        (get-main-sync params)
        child          (get-in batches [1 0 :id])
        apply-redo     @#'save/apply-redo-changes
        damage         (fn [cfg file changes]
                         (cond-> (apply-redo cfg file changes)
                           (some #(= child (:id %)) changes)
                           (assoc-in [:data :pages-index page :objects child :opacity] "invalid")))
        result         (with-redefs-fn {#'save/apply-redo-changes damage}
                         #(attempt params proof batches))]
    (t/is (= [:preload :ref :schema] (take 3 (filter #{:preload :ref :schema} (:events result)))))
    (t/is (some #{:prefix} (:events result)))
    (t/is (some? (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))
    (t/is (= (first batches) (:changes (last (#'eq/get-history (:id params))))))))

(def ^:private shadow
  [{:id nil :style :drop-shadow :offset-x 2 :offset-y 3 :spread 1 :blur 4
    :hidden false :color {:color "#334455" :opacity 0.6}}])

(t/deftest a-shadow-edit-on-a-rectangle-keeps-the-local-schema-check
  (let [state (setup)]
    (-> state
        (check-hit [[(#'eq/set-attr page leaf :shadow shadow)]])
        (check-hit [[(#'eq/set-attr page leaf :shadow nil)]]))))

(t/deftest a-negative-shadow-blur-cannot-pass-local-validation
  (let [[params proof] (setup)
        change         (#'eq/set-attr page leaf :shadow (assoc-in shadow [0 :blur] -1))
        result         (attempt params proof [[change]])]
    (t/is (some? (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))
    (t/is (= 1 (get-in (#'eq/get-state (:id params)) [:stored :revn])))))

(defn- with-stale-shadow
  [data]
  (let [file    (with-meta {:id (:id data) :data data} {:current-page-id page})
        data    (:data (-> file
                           (tho/add-simple-component :inner :source :nested :root-params {:shadow shadow})
                           (tho/add-frame :main)
                           (tho/add-rect :child :parent-label :main)
                           (thc/instantiate-component :inner :panel :parent-label :main)
                           (thc/make-component :component :main)
                           (thc/instantiate-component :component :copy)))
        objects (get-in data [:pages-index page :objects])
        panel   (first (filter #(= (thi/id :panel) (:shape-ref %)) (vals objects)))
        change  (#'eq/set-attr page (:id panel) :shadow (assoc-in shadow [0 :blur] 8))]
    (cpc/process-changes data [(assoc-in change [:operations 0 :ignore-touched] true)])))

(defn- get-shadow-change
  [batches]
  (first (filter #(= :shadow (get-in % [:operations 0 :attr])) (second batches))))

(t/deftest syncing-a-main-can-also-correct-a-stale-frame-shadow
  (let [[params :as state] (setup with-stale-shadow)
        batches            (get-main-sync params)
        sync               (second batches)
        frame              (:id (get-shadow-change batches))
        now                (java.time.Instant/ofEpochMilli (inst-ms (ct/now)))]
    (t/is (= #{:opacity :shadow} (set (map :attr (mapcat :operations sync)))))
    (t/is (= (thi/id :inner) (get-in (#'eq/get-state (:id params)) (into path [frame :component-id]))))
    (binding [ct/*clock* (ct/fixed-clock now)]
      (check-hit state batches))
    (t/is (= shadow (get-in (#'eq/get-state (:id params)) (into path [frame :shadow]))))))

(t/deftest a-different-frame-shadow-is-not-a-proven-sync
  (let [[params proof] (setup with-stale-shadow)
        batches        (get-main-sync params)
        change         (get-shadow-change batches)
        other          (assoc-in change [:operations 0 :val 0 :blur] 3)
        result         (attempt params proof (update batches 1 #(replace {change other} %)))]
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (= 2 (get-in result [:result :saved-revn])))
    (t/is (nil? (:proof result)))))

(t/deftest a-frame-shadow-cannot-mask-a-missing-child
  (let [[params proof] (setup with-stale-shadow)
        batches        (get-main-sync params)
        frame          (:id (get-shadow-change batches))
        apply-redo     @#'save/apply-redo-changes
        damage         (fn [cfg file changes]
                         (cond-> (apply-redo cfg file changes)
                           (some #(= frame (:id %)) changes)
                           (assoc-in [:data :pages-index page :objects frame :shapes] [])))
        result         (with-redefs-fn {#'save/apply-redo-changes damage}
                         #(attempt params proof batches))]
    (t/is (= [:preload :ref] (take 2 (filter #{:preload :ref :schema} (:events result)))))
    (t/is (some? (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))))

(t/deftest restoring-a-snapshot-invalidates-evidence-even-with-the-original-page-fragment
  (let [[params proof] (setup)
        id             (:id params)
        request        {:app.rpc/profile-id (:app.rpc/profile-id params) :file-id id}
        snapshot       (th/command! (assoc request ::th/type :create-file-snapshot :label "Before edit"))
        change         (#'eq/set-attr page leaf :opacity 0.25)
        edit           (attempt params proof [[change]])
        restore        (th/command! (assoc request ::th/type :restore-file-snapshot :id (get-in snapshot [:result :id])))
        file           (bfc/get-file th/*system* id :read-only? true)
        current        (merge params (select-keys file [:revn :vern]))
        result         (attempt current proof [[change]])]
    (t/is (th/success? snapshot))
    (t/is (= :both (:path edit)))
    (t/is (th/success? restore))
    (t/is (= 3 (:revn file)))
    (t/is (= (:fragment proof) (pmap/get-id (get-in file [:data :pages-index page]))))
    (t/is (= :stale (:path result)))
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (= 4 (get-in result [:proof :revn])))))

(t/deftest a-fragment-loaded-before-the-first-stamp-cannot-supply-evidence
  (let [[params proof] (setup)
        process        @#'save/update-file-data!
        early-load     (fn [cfg file update-fn & args]
                         (apply process cfg file
                                (fn [cfg file & args]
                                  (t/is (= page (get-in file [:data :pages-index page :id])))
                                  (apply update-fn cfg file args))
                                args))
        result         (with-redefs-fn {#'save/update-file-data! early-load}
                         #(attempt params proof [[(#'eq/set-attr page leaf :opacity 0.25)]]))]
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (= 2 (get-in result [:result :saved-revn])))
    (t/is (nil? (:proof result)))))

(defn- change-retained-fragment
  [proof]
  (let [file    (bfc/get-file th/*system* (:id proof) :read-only? true)
        id      (pmap/get-id (get-in file [:data :components]))
        key     {:file-id (:id proof) :id id :type "fragment"}
        row     (th/db-get :file-data key)
        data    (blob/decode (:data row))]
    (t/is (contains? (:dependencies proof) id))
    ;; Fault injection: a second connection violates fragment immutability.
    (fn []
      (th/db-update! :file-data {:data (blob/encode (assoc-in data [(thi/id :component) :name] 42))} key))))

(defn- persist-then-change
  [proof]
  (let [persist save/persist-file!
        change  (change-retained-fragment proof)]
    (fn [cfg file]
      (let [result (persist cfg file)]
        (change)
        result))))

(t/deftest an-interposed-writer-cannot-refresh-a-fragment-already-loaded-by-the-save
  (let [[params proof] (setup #'rt/with-copy)
        change         (change-retained-fragment proof)
        apply-redo     @#'save/apply-redo-changes
        interpose      (fn [cfg file changes]
                         (t/is (string? (get-in file [:data :components (thi/id :component) :name])))
                         (change)
                         (apply-redo cfg file changes))
        result         (with-redefs-fn {#'save/apply-redo-changes interpose}
                         #(attempt params proof [[(#'eq/set-attr page leaf :opacity 0.25)]]))]
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (= 2 (get-in result [:result :saved-revn])))
    (t/is (nil? (:proof result)))))

(t/deftest renewal-cannot-certify-a-retained-fragment-changed-after-validation
  (let [[params proof] (setup #'rt/with-copy)
        change         (#'eq/set-attr page leaf :opacity 0.25)
        result         (with-redefs [save/persist-file! (persist-then-change proof)]
                         (attempt params proof [[change]]))]
    (t/is (= :both (:path result)))
    (t/is (= 2 (get-in result [:result :saved-revn])))
    (t/is (nil? (:proof result)))))

(t/deftest acquisition-cannot-certify-a-retained-fragment-changed-after-validation
  (let [[params proof] (setup #'rt/with-copy)
        change         (#'eq/set-attr page leaf :opacity 0.25)
        result         (with-redefs [save/persist-file! (persist-then-change proof)]
                         (attempt params nil [[change]]))]
    (t/is (= :new (:path result)))
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))))

(defn- pending-migration
  []
  (let [other          (uuid/next)
        rect           (uuid/next)
        changes        [{:type :add-page :id other :name "Other page"}
                        (assoc-in (th/add-rect-change other rect) [:obj :applied-tokens] {:stroke-width "token"})]
        [params proof] (setup #(cpc/process-changes % changes))]
    ;; Reopen one migration in the disposable fixture after certification.
    (th/db-delete! :file-migration {:file-id (:id params) :name "0031-migrate-stroke-width-token-attr"})
    [params proof [:data :pages-index other :objects rect :applied-tokens]]))

(t/deftest a-read-migration-on-another-page-invalidates-the-same-revision
  (let [[params proof tokens] (pending-migration)
        file                  (bfc/get-file th/*system* (:id params) :realize? true)
        stored                (bfc/get-file th/*system* (:id params) :migrate? false)
        result                (attempt params proof [[(#'eq/set-attr page leaf :opacity 0.25)]])]
    (t/is (= "token" (:stroke-width-top (get-in file tokens))))
    (t/is (= (:revn proof) (:revn stored)))
    (t/is (= (:fragment proof) (pmap/get-id (get-in stored [:data :pages-index page]))))
    (t/is (= :stale (:path result)))
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (= 2 (get-in result [:proof :revn])))))

(t/deftest a-save-that-migrates-another-page-cannot-renew-evidence
  (let [[params proof tokens] (pending-migration)
        result                (attempt params proof [[(#'eq/set-attr page leaf :opacity 0.25)]])
        stored                (:stored (#'eq/get-state (:id params)))]
    (t/is (= :unsupported (:path result)))
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))
    (t/is (= 2 (:revn stored)))
    (t/is (= "token" (:stroke-width-top (get-in stored tokens))))))
