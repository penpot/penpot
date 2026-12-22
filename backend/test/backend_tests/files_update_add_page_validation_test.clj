;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.files-update-add-page-validation-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.revision-replay :as replay]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.features.fdata :as fdata]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- page-with-dangling-parent
  "A page whose only shape points at a parent that is not in the page, and
  that the page tree cannot reach from the root. It passes the file schema
  (geometry is valid) but fails the referential check."
  [page-id]
  (let [shape (cts/setup-shape
               {:id (uuid/next)
                :name "rect"
                :type :rect
                :parent-id (uuid/next)
                :frame-id uuid/zero})]
    (-> (ctp/make-empty-page {:id page-id :name "Page 2"})
        (assoc-in [:objects (:id shape)] shape))))

(defn- add-page-forms
  "The forms of `:add-page` that carry a whole page: the editor sends the
  page with its id at the top level (duplicate page, undo of a page
  deletion), `files/builder.cljc` sends the page alone, and the change
  schema also admits a top-level id that differs from the page's."
  [page]
  {"editor form" {:type :add-page :id (:id page) :page page}
   "page-only form" {:type :add-page :page page}
   "differing ids" {:type :add-page :id (uuid/next) :page page}})

(defn- add-page!
  ([profile file change]
   (add-page! profile file change (uuid/next)))
  ([profile file change commit-id]
   (th/command! {::th/type :update-file-v2
                 ::rpc/profile-id (:id profile)
                 :id (:id file)
                 :session-id (uuid/next)
                 :revn 0
                 :vern 0
                 :features cfeat/supported-features
                 :commits [(assoc (th/editor-commit [change]) :commit-id commit-id)]})))

(defn- stored-page
  [profile file page-id]
  (-> (th/command! {::th/type :get-file
                    ::rpc/profile-id (:id profile)
                    :id (:id file)})
      (get-in [:result :data :pages-index page-id])))

(t/deftest update-file-checks-a-whole-page-add-page-as-the-flags-say
  ;; Referential validation may refuse a damaged page or log the
  ;; finding and leave certification for the revision writer.
  (doseq [[mode flags refused?]
          [["hard" (conj cf/flags :file-validation) true]
           ["soft" (-> cf/flags (disj :file-validation) (conj :soft-file-validation)) false]]
          [form change] (add-page-forms (page-with-dangling-parent (uuid/next)))]
    (t/testing (str mode ", " form)
      (th/database-reset
       (fn []
         (let [profile (th/create-profile* 1 {:is-active true})
               file    (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)})
               page-id (get-in change [:page :id])]
           (with-redefs [cf/flags flags]
             (let [out (add-page! profile file change)]
               (if refused?
                 (do
                   (t/is (= :referential-integrity (get-in out [:result :rejected :error :code])))
                   (t/is (nil? (stored-page profile file page-id))))
                 (do
                   (t/is (th/success? out))
                   (t/is (seq (get-in out [:result :written])))
                   (t/is (some? (stored-page profile file page-id)))))))))))))

(t/deftest soft-validation-preserves-exact-history-without-certifying-damaged-links
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-id (:id file)
        before  (bfc/get-file th/*system* file-id :realize? true)
        page-id (uuid/next)
        change  {:type :add-page :page (page-with-dangling-parent page-id)}
        events  (atom [])]
    (binding [cf/flags (-> cf/flags (disj :file-validation) (conj :soft-file-validation))]
      (let [out     (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
                      (add-page! profile file change))
            id      (get-in out [:result :written 0 :id])
            row     (th/db-get :file-data {:file-id file-id :id id})
            payload (some-> row :data blob/decode)
            after   (bfc/get-file th/*system* file-id :realize? true)
            range   (th/command-raw! {::th/type :get-file-changes
                                      ::rpc/profile-id (:id profile)
                                      :file-id file-id :vern 0 :since 0})]
        (t/is (th/success? out))
        (t/is (= 1 (:revn after)))
        (t/is (nil? (:replay-vern (fdata/decode-metadata (:metadata row)))))
        (t/is (patches/same-data? (:data after) (:data (replay/apply-revision before payload))))
        (t/is (= [:file-invalidated] (mapv :type @events)))
        (t/is (= {:status :unavailable :reason :history-unavailable :head 1 :vern 0} range))))))

(t/deftest soft-validation-still-aborts-an-incomplete-canonical-effect
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        revisions #(mapv :id (th/db-query :file-data {:file-id (:id file) :type "revision"}))
        before   (revisions)
        page-id  (uuid/next)
        change   {:type :add-page :page (page-with-dangling-parent page-id)}
        describe replay/describe-effect]
    (binding [cf/flags (-> cf/flags (disj :file-validation) (conj :soft-file-validation))]
      (let [out (with-redefs [replay/describe-effect (fn [before after]
                                                       (mapv (fn [{:keys [section id] :as item}]
                                                               (cond-> item
                                                                 (and (= :pages-index section) (= page-id id))
                                                                 (assoc-in [:value :name] "Wrong name")))
                                                             (describe before after)))]
                  (add-page! profile file change))]
        (t/is (= :invalid-revision (th/ex-code (:error out))))
        (t/is (nil? (stored-page profile file page-id)))
        (t/is (= 0 (:revn (th/db-get :file {:id (:id file)}))))
        (t/is (= before (revisions)))))))

(t/deftest update-file-rejects-the-commit-of-an-invalid-whole-page-add-page
  ;; A save that names its commits is not refused whole: the answer lists
  ;; the rejected commit and the page is not stored.
  (let [profile   (th/create-profile* 1 {:is-active true})
        file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
        page-id   (uuid/next)
        change    {:type :add-page :page (page-with-dangling-parent page-id)}
        commit-id (uuid/next)]
    (with-redefs [cf/flags (conj cf/flags :file-validation)]
      (let [out      (add-page! profile file change commit-id)
            rejected (get-in out [:result :rejected])]
        (t/is (nil? (:error out)))
        (t/is (= [commit-id] (:commit-ids rejected)))
        (t/is (= :referential-integrity (get-in rejected [:error :code])))
        (t/is (nil? (stored-page profile file page-id)))))))
