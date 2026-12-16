;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-equivalence-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.changes-builder :as pcb]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.files :as thf]
   [app.common.time :as ct]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.save.identity :as sid]
   [app.features.save.scope :as scope]
   [app.loggers.audit :as audit]
   [app.main :as main]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files-update :as fu]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [backend-tests.save-equivalence :as eq]
   [backend-tests.save-publication-test :as pub]
   [clojure.test :as t]))

(defn- init
  [run]
  ;; Build wrap-audit with telemetry enabled. Restore the real feature
  ;; resolver instead of letting init-config enable every supported feature.
  (let [resolve-features cfeat/get-enabled-features]
    (th/init-config
     [:enable-telemetry]
     #(with-redefs [cfeat/get-enabled-features resolve-features
                    main/system-config (assoc-in main/system-config [::rpc/methods ::sid/provider] pub/provider)]
        (th/init-system run)))))

(t/use-fixtures :once init)
(t/use-fixtures :each th/database-reset pub/with-probe)

(def ^:private page (th/mk-uuid "save-page"))
(def ^:private rect (th/mk-uuid "save-rect"))
(def ^:private other (th/mk-uuid "save-other"))
(def ^:private missing (th/mk-uuid "save-missing"))
(def ^:private objects-path [:data :pages-index page :objects])
(def ^:private name-path [:stored :data :pages-index page :objects rect :name])

(defn- edit
  [file id attr value]
  (let [objects (get-in file objects-path)
        changes (cls/generate-update-shapes (pcb/empty-changes nil page) [id]
                                            #(assoc % attr value) objects {})]
    (th/editor-commit (:redo-changes changes) (:revn file))))

(defn- break-frame
  [file]
  (edit file rect :frame-id missing))

(defn- damage
  [file {:keys [broken-frame invalid-page]}]
  (let [damaged (cond-> file
                  broken-frame
                  (thf/apply-changes {:redo-changes (:changes (break-frame file))} :validate? false)

                  ;; The change processor refuses non-string page names.
                  invalid-page
                  (assoc-in [:data :pages-index page :name] 42))]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fdata/with-tracked-pointers cfg
                    (bfc/update-file! cfg damaged))))))

(defn- prepare
  [profile seed opts]
  (let [file   (th/create-file* (uuid/next)
                                {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :features (conj (cfeat/get-enabled-features cf/flags)
                                                 "fdata/pointer-map" "fdata/objects-map")
                                 :name "Save control" :page-id page
                                 :is-shared (:shared opts false)})
        params {::th/type :update-file-v2
                ::rpc/profile-id (:id profile)
                :id (:id file) :revn (:revn file) :vern (:vern file)
                :features cfeat/supported-features
                :session-id (th/mk-uuid "save-session")}
        out    (th/command! (assoc params :commits [seed]))]
    (t/is (nil? (:error out)))
    (t/is (some? (get-in out [:result :saved-revn])))
    (when (or (:broken-frame opts) (:invalid-page opts))
      (damage (bfc/get-file th/*system* (:id file) :realize? true) opts))
    (assoc params :revn (get-in out [:result :saved-revn]))))

(defn- compare-saves
  [build & {:as opts}]
  (binding [ct/*clock* (ct/fixed-clock (ct/now))
            cf/flags   (eq/strict-flags cf/flags)]
    (let [profile   (th/create-profile* 1 {:is-active true})
          seed      (th/editor-commit [(th/add-rect-change page rect)
                                       (th/add-rect-change page other)])
          left      (prepare profile seed opts)
          right     (prepare profile seed opts)
          base      (bfc/get-file th/*system* (:id left) :realize? true)
          commits   (blob/encode (build base))
          run       #(eq/observe-save (assoc % :commits (blob/decode commits)) opts)
          control   (run left)
          candidate (run right)]
      (t/is (not= (:id left) (:id right)))
      (t/is (= #{} (eq/differences control candidate)))
      control)))

(defn- rename-rect
  [file]
  [(edit file rect :name "Saved")])

(defn- compare-reuse
  "Acquire through a real strict save on the candidate only. Compare cold
  independent saves, including all observables except the checks replaced
  by a proven hit. Record whether the selector actually ran."
  [build expected & {:keys [fault] :as opts}]
  (binding [ct/*clock* (ct/fixed-clock (ct/now))
            cf/flags   (conj (eq/strict-flags cf/flags) :feature-fdata-pointer-map :feature-fdata-objects-map)]
    (let [profile   (th/create-profile* 1 {:is-active true})
          seed      (th/editor-commit [(th/add-rect-change page rect) (th/add-rect-change page other)])
          left      (prepare profile seed opts)
          right     (prepare profile seed opts)
          warm      [(edit (bfc/get-file th/*system* (:id left) :realize? true) rect :name "Primed")]
          _         (t/is (= 2 (get-in (th/command! (assoc left :commits warm)) [:result :saved-revn])))
          _         (t/is (= 2 (:saved-revn (pub/save (assoc right :commits warm)))))
          _         (t/is (= 2 (:revn (pub/lookup (assoc right :commits warm)))))
          base      (bfc/get-file th/*system* (:id left) :realize? true)
          commits   (blob/encode (build base))
          select    scope/decide
          apply-fn  @#'fu/apply-redo-changes
          paths     (atom [])
          probes    (cond-> {#'scope/decide (fn [& args]
                                              (let [result (apply select args)]
                                                (swap! paths conj (:mode result))
                                                result))}
                      fault (assoc #'fu/apply-redo-changes
                                   (fn [& args] (apply apply-fn args) (throw fault))))
          run       (fn [file incremental]
                      (with-redefs-fn probes
                        #(eq/observe-save (assoc file :revn 2 :commits (blob/decode commits))
                                          (assoc opts :incremental incremental))))
          control   (run left false)
          _         (t/is (empty? @paths))
          candidate (run right true)]
      (t/is (= expected @paths))
      (if (= [:both] expected)
        (do
          (t/is (= [:referential :schema] (:checks control)))
          (t/is (empty? (:checks candidate)))
          (t/is (= #{:checks} (eq/differences control candidate))))
        (t/is (= #{} (eq/differences control candidate))))
      candidate)))

(t/deftest a-joint-hit-retains-history-snapshot-audit-and-notifications
  (let [result (compare-reuse rename-rect [:both] :shared true :snapshot true)]
    (t/is (= 3 (get-in result [:response :saved-revn])))
    (t/is (= [:file-change :library-change :audit] (:events result)))))

(t/deftest bisection-after-delegation-preserves-the-full-rejection
  (let [result (compare-reuse #(vector (edit % other :name "Prefix") (break-frame %)) [:ordinary])]
    (t/is (= :frame-not-found (get-in result [:response :rejected :error :details 0 :code])))
    (t/is (= "Prefix" (get-in (:stored result) (into objects-path [other :name]))))))

(t/deftest delegated-repeated-findings-match-the-control-in-order
  (let [result (compare-reuse #(vector (edit % uuid/zero :shapes [rect other missing missing])) [:ordinary])]
    (t/is (= [:duplicated-children :child-not-found :child-not-found]
             (mapv :code (get-in result [:failures 0 :details]))))))

(t/deftest a-shape-schema-failure-during-application-preserves-the-ordinary-diagnosis
  ;; The editor builder would reject the invalid shape before sending it.
  (let [invalid {:type :mod-obj :page-id page :id rect
                 :operations [{:type :set :attr :opacity :val "invalid"}]}
        result  (compare-reuse #(vector (th/editor-commit [invalid] (:revn %))) [])]
    (t/is (= :data-validation (get-in result [:response :rejected :error :code])))
    (t/is (empty? (:notifications result)))))

(t/deftest a-rollback-after-a-hit-does-not-publish-or-save-the-edit
  (let [result (compare-reuse rename-rect [:both] :rollback true)]
    (t/is (= 2 (get-in result [:stored :revn])))
    (t/is (= "Before commit" (get-in result [:error :message])))
    (t/is (empty? (:events result)))))

(defn- compare-application-failure
  [fault]
  (let [build  #(vector (edit % rect :name "First") (edit % other :name "Last"))
        result (compare-reuse build [] :fault fault)]
    (t/is (= (class fault) (get-in result [:error :class])))
    (t/is (empty? (:events result)))
    (t/is (= 2 (get-in result [:stored :revn])))))

(t/deftest sql-error-after-application-does-not-select-a-prefix
  (compare-application-failure (java.sql.SQLException. "Database error")))

(t/deftest io-error-after-application-does-not-select-a-prefix
  (compare-application-failure (java.io.IOException. "Read error")))

(t/deftest interruption-after-application-does-not-select-a-prefix
  (compare-application-failure (InterruptedException. "Interrupted")))

(t/deftest missing-fragment-after-application-does-not-select-a-prefix
  (compare-application-failure (ex-info "Missing fragment" {:type :internal :code :fragment-not-found})))

(t/deftest future-commit-base-fails-admission-before-validation
  (let [result (compare-saves #(update-in (rename-rect %) [0 :base-revn] inc))]
    (t/is (= :base-revn-conflict (get-in result [:error :code])))
    (t/is (empty? (:checks result)))
    (t/is (empty? (:events result)))
    (t/is (= 1 (count (:history result))))))

(t/deftest strict-controls-save-once-and-publish-in-order
  (let [{:keys [response checks audit notifications history stored] :as result}
        (compare-saves rename-rect :shared true)
        row      (peek history)
        fragment (get-in result [:pointers [:pages page] :id])]
    (t/is (= [:referential :schema] checks))
    (t/is (= "Saved" (get-in result name-path)))
    (t/is (true? (get-in result [:fragments fragment :objects-map])))
    (t/is (not= fragment (get-in result [:base :pointers [:pages page] :id])))
    (t/is (= 2 (count history)))
    (t/is (= 1 (:revn response)))
    (t/is (= 2 (:saved-revn response) (:revn stored) (:revn row)))
    (t/is (= [{:id (:id row) :kind :edit :revn 2}] (:written response)))
    (t/is (= {:mode :none} (:recovery response)))
    (t/is (true? (:edit-matches-request response)))
    (t/is (= "update-file" (::audit/name audit)))
    (t/is (= (:id row) (get-in audit [::audit/replace-props :file-change-id])))
    (t/is (= [:file-change :library-change] (mapv #(get-in % [:message :type]) notifications)))
    (t/is (= [(:id row)] (get-in notifications [0 :message :revision-ids])))
    (t/is (= [:file-change :library-change :audit] (:events result)))
    (t/is (= #{:stored} (eq/differences result (assoc-in result name-path "Lost"))))
    (t/is (= #{:notifications} (eq/differences result (update result :notifications reverse))))))

(t/deftest final-commit-corrects-an-invalid-intermediate-state
  (let [build  (fn [file]
                 (let [bad   (break-frame file)
                       dirty (thf/apply-changes file {:redo-changes (:changes bad)} :validate? false)]
                   [bad (edit dirty rect :frame-id uuid/zero)]))
        result (compare-saves build)
        path   [:history 1 :payload :commits]]
    (t/is (= [:referential :schema] (:checks result)))
    (t/is (= 2 (count (get-in result path))))
    (t/is (nil? (get-in result [:response :rejected])))
    (t/is (= #{:history} (eq/differences result (update-in result path reverse))))))

(t/deftest partial-rejection-keeps-the-prefix-by-position-not-id
  (let [build  (fn [file]
                 (let [good (assoc (edit file other :name "Accepted")
                                   :undo-group (uuid/next) :tags [:derived/reflow])]
                   [good (assoc (break-frame file) :commit-id (:commit-id good))
                    (edit file other :name "Lost")]))
        result (compare-saves build)
        suffix (get-in result [:response :rejected])
        row    (peek (:history result))
        [good] (get-in row [:payload :commits])]
    (t/is (= 2 (count (:commit-ids suffix))))
    (t/is (= (:id good) (:failed-commit-id suffix) (first (:commit-ids suffix))))
    (t/is (= 1 (count (get-in row [:payload :commits])) (:base-revn good)))
    (t/is (uuid? (:undo-group good)))
    (t/is (= [:derived/reflow] (:tags good)))
    (t/is (= "Accepted" (get-in (:stored result) (into objects-path [other :name]))))
    (t/is (= (:redo-changes good) (:changes row) (get-in result [:notifications 0 :message :changes])))))

(t/deftest total-rejection-preserves-internal-details-but-sanitizes-the-response
  (let [result  (compare-saves #(vector (break-frame %) (edit % other :name "Lost")))
        details (get-in result [:response :rejected :error :details])
        error   (get-in result [:failures 0 :details 0])]
    (t/is (= :frame-not-found (:code error)))
    (t/is (some? (:shape error)))
    (t/is (= [(select-keys error [:code :hint :file-id :page-id :shape-id])] details))
    (t/is (= [] (get-in result [:response :written]) (:notifications result)))
    (t/is (nil? (get-in result [:response :saved-revn])))
    (t/is (= 1 (count (:history result))))))

(t/deftest repeated-findings-keep-their-order-and-internal-arguments
  (let [result (compare-saves #(vector (edit % uuid/zero :shapes [rect other missing missing])))
        path   [:failures 0 :details]
        errors (get-in result path)]
    (t/is (= [:duplicated-children :child-not-found :child-not-found] (mapv :code errors)))
    (t/is (= {:parent-id uuid/zero :child-id missing} (:args (second errors))))
    (t/is (= #{:failures} (eq/differences result (update-in result path reverse))))
    (t/is (= #{:failures} (eq/differences result (update-in result path distinct))))
    (t/is (= #{:failures} (eq/differences result (update-in result (conj path 1) dissoc :args))))))

(t/deftest preexisting-schema-damage-is-not-a-new-edit-error
  (let [result (compare-saves rename-rect :invalid-page true)]
    (t/is (true? (get-in result [:response :rejected :preexisting-damage])))
    (t/is (= :data-validation (get-in result [:response :rejected :error :code])))
    (t/is (seq (get-in result [:failures 0 :schema-errors])))
    (t/is (empty? (:notifications result)))))

(defn- use-external-image
  [file]
  (let [id     (uuid/next)
        source (th/create-file* 3 {:project-id (:project-id file) :profile-id (th/mk-uuid "profile" 1)})
        _      (th/db-insert! :storage-object {:id id :size 100 :backend "test"})
        image  (th/create-file-media-object* {:file-id (:id source) :media-id id :mtype "image/jpeg"})
        fill   {:fill-opacity 1 :fill-image (select-keys image [:id :width :height :mtype])}]
    [(edit file other :fills [fill])]))

(t/deftest repair-precedes-the-edit-and-media-relink-follows-it
  (let [result (compare-saves use-external-image :broken-frame true)
        row    (peek (:history result))
        [fix :as commits] (get-in row [:payload :commits])]
    (t/is (= [[:derived/repair] [] [:derived/media-relink]] (mapv :tags commits)))
    (t/is (= {:position :before-edit :id (:id row) :revn (:revn row) :changes (:redo-changes fix)}
             (get-in result [:response :repair])))
    (t/is (seq (:repairs result)))
    (t/is (true? (get-in result [:response :media-relinked])))
    (t/is (= 1 (count (:media result))))
    (t/is (= (get-in result [:media 0 :id])
             (get-in (:stored result) (into objects-path [other :fills 0 :fill-image :id]))))
    (t/is (= uuid/zero (get-in (:stored result) (into objects-path [rect :frame-id]))))))

(t/deftest snapshot-shares-the-previous-revision-number-not-its-payload
  (let [{:keys [base history]} (compare-saves rename-rect :snapshot true)
        [revision snapshot edit] history]
    (t/is (= ["revision" "snapshot" "revision"] (mapv :type history)))
    (t/is (= 1 (:revn revision) (:revn snapshot)))
    (t/is (not= (:id revision) (:id snapshot)))
    (t/is (= (:pointers base) (:pointers snapshot)))
    (t/is (= (get-in base [:stored :data]) (:payload snapshot)))
    (t/is (= 2 (:revn edit)))))

(t/deftest rollback-discards-the-write-and-queued-notifications
  (let [result (compare-saves rename-rect :rollback true)]
    (t/is (= "Before commit" (get-in result [:error :message])))
    (t/is (= "rect" (get-in result name-path)))
    (t/is (= 1 (count (:history result))))
    (t/is (empty? (:events result)))))

(t/deftest audit-failure-does-not-undo-a-committed-save
  (let [result (compare-saves rename-rect :fail-audit true)]
    (t/is (= "After commit" (get-in result [:error :message])))
    (t/is (nil? (:response result)))
    (t/is (= "Saved" (get-in result name-path)))
    (t/is (= 2 (count (:history result))))
    (t/is (= [:file-change :audit] (:events result)))
    (t/is (= (get-in result [:history 1 :id]) (get-in result [:submitted :props :file-change-id])))))

(t/deftest token-values-keep-both-type-and-content
  (let [status (ctos/make-tokens-status :active-set-ids #{(uuid/next)})
        data   {:tokens-lib (ctob/make-tokens-lib) :tokens-status status :own-tokens-status status}
        read   #(eq/comparable (blob/decode (blob/encode %)))]
    (t/is (= (read data) (read data)))
    (t/is (not= (read data) (read (assoc data :tokens-lib {}))))
    (t/is (not= (read data) (read (assoc data :tokens-status (ctos/make-tokens-status)))))
    (t/is (not= (read data) (read (assoc data :own-tokens-status (ctos/make-tokens-status)))))))
