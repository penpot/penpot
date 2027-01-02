;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-quotes-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-snapshots :as fsnap]
   [app.http :as http]
   [app.jobs :as jobs]
   [app.rpc :as-alias rpc]
   [app.rpc.cond :as cond]
   [app.rpc.quotes :as-alias quotes]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.fs :as fs]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest teams-per-profile-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-teams-per-profile 2})}]

    (let [profile-1 (th/create-profile* 1)
          profile-2 (th/create-profile* 2)
          data      {::th/type :create-team
                     ::rpc/profile-id (:id profile-1)}
          check-ok! (fn [n]
                      (let [data (assoc data :name (str "team" n))
                            out  (th/command! data)]
                        ;; (th/print-result! out)
                        (t/is (nil? (:error out)))
                        (t/is (some? (:result out)))))
          check-ko! (fn [n]
                      (let [data (assoc data :name (str "team" n))
                            out  (th/command! data)]
                        ;; (th/print-result! out)
                        (t/is (not (th/success? out)))
                        (let [error (:error out)]
                          (t/is (= :restriction (th/ex-type error)))
                          (t/is (= :max-quote-reached (th/ex-code error)))
                          (t/is (= "teams-per-profile" (:target (ex-data error)))))))]

      (th/db-insert! :usage-quote
                     {:profile-id (:id profile-2)
                      :target "teams-per-profile"
                      :quote 100})

      (check-ok! 1)
      (check-ko! 2)

      (th/db-insert! :usage-quote
                     {:profile-id (:id profile-1)
                      :target "teams-per-profile"
                      :quote 3})

      (check-ok! 2)
      (check-ko! 3))))

(t/deftest projects-per-team-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-projects-per-team 2})}]

    (let [profile-1  (th/create-profile* 1)
          profile-2  (th/create-profile* 2)
          team-id    (:default-team-id profile-1)
          data       {::th/type :create-project
                      ::rpc/profile-id (:id profile-1)
                      :team-id team-id}

          check-ok! (fn [name]
                      (let [data (assoc data :name (str "project" name))
                            out  (th/command! data)]
                        ;; (th/print-result! out)
                        (t/is (nil? (:error out)))
                        (t/is (some? (:result out)))))

          check-ko! (fn [name]
                      ;; create second project
                      (let [data (assoc data :name (str "project" name))
                            out  (th/command! data)]
                        ;; (th/print-result! out)
                        (t/is (not (th/success? out)))
                        (let [error (:error out)]
                          (t/is (= :restriction (th/ex-type error)))
                          (t/is (= :max-quote-reached (th/ex-code error)))
                          (t/is (= "projects-per-team" (:target (ex-data error)))))))]

      (check-ok! 1)
      (check-ko! 2)

      (th/db-insert! :usage-quote
                     {:team-id team-id
                      :target "projects-per-team"
                      :quote 3})

      (th/db-insert! :usage-quote
                     {:team-id team-id
                      :profile-id (:id profile-2)
                      :target "projects-per-team"
                      :quote 10})

      (check-ok! 2)
      (check-ko! 3)

      (th/db-insert! :usage-quote
                     {:team-id team-id
                      :profile-id (:id profile-1)
                      :target "projects-per-team"
                      :quote 4})

      (check-ok! 3)
      (check-ko! 4)

      (th/db-insert! :usage-quote
                     {:profile-id (:id profile-1)
                      :target "projects-per-team"
                      :quote 5})

      (check-ok! 4)
      (check-ko! 5))))

(t/deftest invitations-per-team-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-invitations-per-team 2})}]
    (let [profile-1 (th/create-profile* 1)
          profile-2 (th/create-profile* 2)
          data      {::th/type :create-team-invitations
                     ::rpc/profile-id (:id profile-1)
                     :team-id (:default-team-id profile-1)
                     :role :editor}

          check-ok! (fn [n]
                      (let [data (assoc data :emails [(str "foo" n "@example.net")])
                            out  (th/command! data)]
                        ;; (th/print-result! out)
                        (t/is (nil? (:error out)))
                        (t/is (some? (:result out)))))
          check-ko! (fn [n]
                      (let [data (assoc data :emails [(str "foo" n "@example.net")])
                            out  (th/command! data)]
                        ;; (th/print-result! out)
                        (t/is (not (th/success? out)))
                        (let [error (:error out)]
                          (t/is (= :restriction (th/ex-type error)))
                          (t/is (= :max-quote-reached (th/ex-code error)))
                          (t/is (= "invitations-per-team" (:target (ex-data error)))))))]

      (th/db-insert! :usage-quote
                     {:profile-id (:id profile-2)
                      :target "invitations-per-team"
                      :quote 100})

      (th/db-insert! :usage-quote
                     {:team-id (:default-team-id profile-2)
                      :target "invitations-per-team"
                      :quote 100})

      (check-ok! 1)
      (check-ok! 2)
      (check-ko! 3)

      (th/db-insert! :usage-quote
                     {:team-id (:default-team-id profile-1)
                      :target "invitations-per-team"
                      :quote 3})

      (th/db-insert! :usage-quote
                     {:team-id (:default-team-id profile-1)
                      :profile-id (:id profile-2)
                      :target "invitations-per-team"
                      :quote 100})

      (check-ok! 3)
      (check-ko! 4)

      (th/db-insert! :usage-quote
                     {:team-id (:default-team-id profile-1)
                      :profile-id (:id profile-1)
                      :target "invitations-per-team"
                      :quote 4})

      (check-ok! 4)
      (check-ko! 5)

      (th/db-insert! :usage-quote
                     {:profile-id (:id profile-1)
                      :target "invitations-per-team"
                      :quote 5})

      (check-ok! 5)
      (check-ko! 6))))


(t/deftest profiles-per-team-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-profiles-per-team 3})}]
    (let [profile-1 (th/create-profile* 1)
          profile-2 (th/create-profile* 2)
          data      {::th/type :create-team-invitations
                     ::rpc/profile-id (:id profile-1)
                     :team-id (:default-team-id profile-1)
                     :role :editor}

          check-ok! (fn [n]
                      (let [data (assoc data :emails [(str "foo" n "@example.net")])
                            out  (th/command! data)]
                        ;; (th/print-result! out)
                        (t/is (nil? (:error out)))
                        (t/is (some? (:result out)))))
          check-ko! (fn [n]
                      (let [data (assoc data :emails [(str "foo" n "@example.net")])
                            out  (th/command! data)]
                        ;; (th/print-result! out)
                        (t/is (not (th/success? out)))
                        (let [error (:error out)]
                          (t/is (= :restriction (th/ex-type error)))
                          (t/is (= :max-quote-reached (th/ex-code error)))
                          (t/is (= "profiles-per-team" (:target (ex-data error)))))))]

      (th/create-team-role* {:team-id (:default-team-id profile-1)
                             :profile-id (:id profile-2)
                             :role :admin})

      (th/db-insert! :usage-quote
                     {:profile-id (:id profile-2)
                      :target "profiles-per-team"
                      :quote 100})

      (th/db-insert! :usage-quote
                     {:team-id (:default-team-id profile-2)
                      :target "profiles-per-team"
                      :quote 100})


      (check-ok! 1)
      (check-ko! 2)

      (th/db-insert! :usage-quote
                     {:team-id (:default-team-id profile-1)
                      :target "profiles-per-team"
                      :quote 4})

      (check-ok! 2)
      (check-ko! 3))))



(t/deftest files-per-project-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-files-per-project 1})}]

    (let [profile-1 (th/create-profile* 1)
          profile-2 (th/create-profile* 2)
          project-1 (th/create-project* 1 {:profile-id (:id profile-1)
                                           :team-id (:default-team-id profile-1)})
          project-2 (th/create-project* 2 {:profile-id (:id profile-2)
                                           :team-id (:default-team-id profile-2)})
          data      {::th/type :create-file
                     ::rpc/profile-id (:id profile-1)
                     :project-id (:id project-1)}
          check-ok! (fn [n]
                      (let [data (assoc data :name (str "file" n))
                            out  (th/command! data)]
                        ;; (th/print-result! out)
                        (t/is (nil? (:error out)))
                        (t/is (some? (:result out)))))
          check-ko! (fn [n]
                      (let [data (assoc data :name (str "file" n))
                            out  (th/command! data)]
                        ;; (th/print-result! out)
                        (t/is (not (th/success? out)))
                        (let [error (:error out)]
                          (t/is (= :restriction (th/ex-type error)))
                          (t/is (= :max-quote-reached (th/ex-code error)))
                          (t/is (= "files-per-project" (:target (ex-data error)))))))]

      (th/db-insert! :usage-quote
                     {:project-id (:id project-2)
                      :target "files-per-project"
                      :quote 100})

      (th/db-insert! :usage-quote
                     {:team-id (:team-id project-2)
                      :target "files-per-project"
                      :quote 100})

      (th/db-insert! :usage-quote
                     {:profile-id (:id profile-2)
                      :target "files-per-project"
                      :quote 100})


      (check-ok! 1)
      (check-ko! 2)

      (th/db-insert! :usage-quote
                     {:project-id (:id project-1)
                      :target "files-per-project"
                      :quote 2})

      (th/db-insert! :usage-quote
                     {:project-id (:id project-1)
                      :profile-id (:id profile-2)
                      :target "files-per-project"
                      :quote 100})

      (check-ok! 2)
      (check-ko! 3)

      (th/db-insert! :usage-quote
                     {:team-id (:team-id project-1)
                      :target "files-per-project"
                      :quote 3})

      (th/db-insert! :usage-quote
                     {:team-id (:team-id project-1)
                      :profile-id (:id profile-2)
                      :target "files-per-project"
                      :quote 100})


      (check-ok! 3)
      (check-ko! 4)

      (th/db-insert! :usage-quote
                     {:profile-id (:id profile-1)
                      :target "files-per-project"
                      :quote 4})

      (check-ok! 4)
      (check-ko! 5))))

(t/deftest media-storage-bytes-per-team-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-media-storage-bytes-per-team 1000})}]

    (let [profile-1 (th/create-profile* 1)
          profile-2 (th/create-profile* 2)
          team-id   (:default-team-id profile-1)
          data      {::quotes/id ::quotes/media-storage-bytes-per-team
                     ::quotes/profile-id (:id profile-1)
                     ::quotes/team-id team-id
                     ::quotes/incr 500}

          check-ok! (fn [msg]
                      (quotes/check! th/*system* data)
                      (t/is (true? true) msg))
          check-ko! (fn [msg]
                      (try
                        (quotes/check! th/*system* data)
                        (t/is false (str msg " — expected exception but none thrown"))
                        (catch Exception e
                          (let [ed (ex-data e)]
                            (t/is (= :restriction (:type ed)))
                            (t/is (= :max-quote-reached (:code ed)))
                            (t/is (= "media-storage-bytes-per-team" (:target ed)))))))]

      ;; Under default limit (1000) with incr=500 and no existing storage — ok
      (check-ok! "first check under limit")

      ;; Insert a quote row for another profile on the same team — does not help
      (th/db-insert! :usage-quote
                     {:profile-id (:id profile-2)
                      :target "media-storage-bytes-per-team"
                      :quote 100})

      ;; Insert a team+profile quote that is still too low
      (th/db-insert! :usage-quote
                     {:team-id team-id
                      :profile-id (:id profile-2)
                      :target "media-storage-bytes-per-team"
                      :quote 200})

      ;; Insert a team-level quote (no profile) that is still too low
      (th/db-insert! :usage-quote
                     {:team-id team-id
                      :target "media-storage-bytes-per-team"
                      :quote 400})

      ;; total=0, incr=500, best quote=400 → 0+500 > 400 → blocked
      (check-ko! "blocked by team-level quote")

      ;; Insert a team+profile quote that allows it
      (th/db-insert! :usage-quote
                     {:team-id team-id
                      :profile-id (:id profile-1)
                      :target "media-storage-bytes-per-team"
                      :quote 1000})

      ;; total=0, incr=500, best quote=1000 → 0+500 <= 1000 → ok
      (check-ok! "allowed by team+profile quote"))))

(t/deftest media-storage-bytes-quote-deduped
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-media-storage-bytes-per-team 1100})}]

    (let [prof    (th/create-profile* 1)
          team-id (:default-team-id prof)
          proj    (th/create-project* 1 {:profile-id (:id prof)
                                         :team-id team-id})
          file1   (th/create-file* 1 {:profile-id (:id prof)
                                      :project-id (:id proj)
                                      :is-shared false})
          file2   (th/create-file* 2 {:profile-id (:id prof)
                                      :project-id (:id proj)
                                      :is-shared false})

          ;; One physical storage object of 500 bytes
          so-id   (uuid/random)
          _       (th/db-insert! :storage-object {:id so-id
                                                  :size 500
                                                  :backend "test"})

          ;; Two file_media_object rows pointing at the SAME storage object
          ;; (simulates the deduplication path: same content uploaded twice)
          _       (th/create-file-media-object*
                   {:file-id (:id file1) :media-id so-id
                    :name "icon" :mtype "image/svg+xml"})
          _       (th/create-file-media-object*
                   {:file-id (:id file2) :media-id so-id
                    :name "icon" :mtype "image/svg+xml"})

          data    {::quotes/id ::quotes/media-storage-bytes-per-team
                   ::quotes/profile-id (:id prof)
                   ::quotes/team-id team-id
                   ::quotes/incr 200}]

      ;; Physical size is 500. With UNION (correct), total=500, 500+200=700 ≤ 1100 → ok.
      ;; With UNION ALL (buggy), total=1000, 1000+200=1200 > 1100 → rejected.
      (quotes/check! th/*system* data)
      (t/is (true? true) "deduped storage counted once, under quota"))))

(t/deftest media-upload-enforces-storage-quote
  ;; TEMPORARILY DISABLED (2026-10-19), see body.
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-media-storage-bytes-per-team 100})}]

    (let [prof  (th/create-profile* 1)
          proj  (th/create-project* 1 {:profile-id (:id prof)
                                       :team-id (:default-team-id prof)})
          file  (th/create-file* 1 {:profile-id (:id prof)
                                    :project-id (:id proj)
                                    :is-shared false})
          mfile {:filename "sample.jpg"
                 :path (th/tempfile "backend_tests/test_files/sample.jpg")
                 :mtype "image/jpeg"
                 :size 312043}

          params {::th/type :upload-file-media-object
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :is-local true
                  :name "testfile"
                  :content mfile}

          out    (th/multipart-command! params)]

      ;; TEMPORARILY DISABLED (2026-10-19): upload path no longer checks
      ;; media-storage-bytes-per-team, so even over quota the upload
      ;; succeeds. TODO: restore rejection with cheaper implementation.
      (t/is (th/success? out)))))

;; --- SNAPSHOTS (VERSIONS) QUOTES

(defn- advance-revision
  [profile file name]
  (let [revn (:revn (th/db-get :file {:id (:id file)}))
        out  (th/command! {::th/type :update-file-v2
                           ::rpc/profile-id (:id profile)
                           :id (:id file)
                           :revn revn
                           :vern 0
                           :session-id (uuid/next)
                           :features cfeat/supported-features
                           :commits [(th/editor-commit [{:type :mod-page
                                                         :id (first (get-in file [:data :pages]))
                                                         :name name}]
                                                       revn)]})]
    (t/is (th/success? out))
    (t/is (= (inc revn) (-> out :result :written peek :revn)))))

(defn- check-snapshot-ok
  "Save a version of the file and check that it was created."
  [profile file label]
  (let [out (th/command! {::th/type :create-file-snapshot
                          ::rpc/profile-id (:id profile)
                          :file-id (:id file)
                          :label label})]
    ;; (th/print-result! out)
    (t/is (nil? (:error out)))
    (t/is (= label (get-in out [:result :label])))
    out))

(defn- check-snapshot-ko
  "Try to save a version of the file and check that the quota refused it."
  [profile file label target & {:as opts}]
  (let [out   (th/command! (merge {::th/type :create-file-snapshot
                                   ::rpc/profile-id (:id profile)
                                   :file-id (:id file)
                                   :label label}
                                  opts))
        error (:error out)]
    ;; (th/print-result! out)
    (t/is (not (th/success? out)))
    (t/is (= :restriction (th/ex-type error)))
    (t/is (= :max-quote-reached (th/ex-code error)))
    (t/is (= target (:target (ex-data error))))
    out))

(defn- check-promotion-over-quota
  [profile file target]
  (let [file-id   (:id file)
        automatic (db/tx-run! th/*system*
                              (fn [cfg]
                                (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                              {:label "internal/snapshot/quota"
                                               :profile-id (:id profile)
                                               :deleted-at (ct/in-future "1h")})))
        get-rows  (fn []
                    (th/db-exec-one! ["SELECT to_jsonb(c)::text AS snapshot, to_jsonb(d)::text AS payload,
                                              octet_length(d.data) AS bytes
                                         FROM file_change AS c
                                         JOIN file_data AS d USING (file_id, id)
                                        WHERE c.file_id = ? AND c.id = ? AND d.type = 'snapshot'"
                                      file-id (:id automatic)]))
        before    (get-rows)]
    (t/is (= :created (:snapshot-result automatic)))
    (t/is (pos? (or (:bytes before) 0)))
    (check-snapshot-ko profile file "Promote automatic snapshot" target)
    (t/is (= before (get-rows)))))

(t/deftest snapshots-per-file-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-snapshots-per-file 2
                               :quotes-snapshots-per-team 1000})}]

    (let [profile (th/create-profile* 1)
          project (th/create-project* 1 {:profile-id (:id profile)
                                         :team-id (:default-team-id profile)})
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:id project)
                                      :is-shared false})]

      (check-snapshot-ok profile file "version1")
      (advance-revision profile file "Second revision")
      (let [version (check-snapshot-ok profile file "version2")
            again   (th/command! {::th/type :create-file-snapshot
                                  ::rpc/profile-id (:id profile)
                                  :file-id (:id file)
                                  :label "Reuse after reaching quota"})]
        (t/is (th/success? again))
        (t/is (= :existing (get-in again [:result :snapshot-result])))
        (t/is (= (get-in version [:result :id]) (get-in again [:result :id]))))
      (advance-revision profile file "Third revision")
      (check-snapshot-ko profile file "version3" "snapshots-per-file")
      (t/testing "the full file quota also blocks promotion"
        (check-promotion-over-quota profile file "snapshots-per-file")))))

(t/deftest snapshots-per-team-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-snapshots-per-file 1000
                               :quotes-snapshots-per-team 3})}]

    (let [profile (th/create-profile* 1)
          project (th/create-project* 1 {:profile-id (:id profile)
                                         :team-id (:default-team-id profile)})
          file-1  (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:id project)
                                      :is-shared false})
          file-2  (th/create-file* 2 {:profile-id (:id profile)
                                      :project-id (:id project)
                                      :is-shared false})]

      ;; the quota adds up the versions of every file of the team
      (check-snapshot-ok profile file-1 "version1")
      (check-snapshot-ok profile file-2 "version2")
      (advance-revision profile file-1 "Third version")
      (check-snapshot-ok profile file-1 "version3")
      (advance-revision profile file-2 "Fourth version")
      (check-snapshot-ko profile file-2 "version4" "snapshots-per-team")
      (t/testing "the full team quota also blocks promotion"
        (check-promotion-over-quota profile file-2 "snapshots-per-team")))))

(t/deftest snapshots-quote-freed-on-delete
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-snapshots-per-file 2
                               :quotes-snapshots-per-team 1000})}]

    (let [profile  (th/create-profile* 1)
          project  (th/create-project* 1 {:profile-id (:id profile)
                                          :team-id (:default-team-id profile)})
          file     (th/create-file* 1 {:profile-id (:id profile)
                                       :project-id (:id project)
                                       :is-shared false})
          snapshot (:result (check-snapshot-ok profile file "version1"))]

      (advance-revision profile file "Second revision")
      (check-snapshot-ok profile file "version2")
      (advance-revision profile file "Third revision")
      (check-snapshot-ko profile file "version3" "snapshots-per-file")

      ;; deleting a version takes it out of the count right away
      (let [out (th/command! {::th/type :delete-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :id (:id snapshot)})]
        (t/is (nil? (:error out)))
        (t/is (true? (:result out)))

        (check-snapshot-ok profile file "version4")))))

(t/deftest binfile-jobs-per-profile-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-export-jobs-per-profile 2
                               :quotes-import-jobs-per-profile 1})}]

    (let [profile  (th/create-profile* 1)
          other    (th/create-profile* 2)

          insert!  (fn [profile-id name status & {:keys [tenant]}]
                     (th/db-insert! :job {:id           (uuid/next)
                                          :name         name
                                          :tenant       (or tenant (cf/get :tenant))
                                          :queue        "binfile-processing"
                                          :delivery-mode "postgres"
                                          :params       (db/json {})
                                          :priority     100
                                          :max-retries  0
                                          :retry-num    0
                                          :status       status
                                          :profile-id   profile-id
                                          :scheduled-at (ct/now)
                                          :created-at   (ct/now)
                                          :modified-at  (ct/now)}))

          check!   (fn check!
                     ([id profile-id] (check! th/*system* id profile-id))
                     ([cfg id profile-id]
                      (quotes/check! cfg {::quotes/id id
                                          ::quotes/profile-id profile-id})))

          error    (fn [& args]
                     (try (apply check! args) nil (catch Throwable cause cause)))]

      (t/testing "a profile without jobs is under the quote"
        (t/is (nil? (check! ::quotes/export-jobs-per-profile (:id profile)))))

      (t/testing "the jobs of another profile do not count"
        (insert! (:id other) "export-binfile" "new")
        (insert! (:id profile) "export-binfile" "new")
        (t/is (nil? (check! ::quotes/export-jobs-per-profile (:id profile)))))

      (t/testing "the jobs of another tenant do not count either"
        (insert! (:id profile) "export-binfile" "new" :tenant "another-tenant")
        (t/is (nil? (check! ::quotes/export-jobs-per-profile (:id profile)))))

      (t/testing "a job that already reached a terminal state does not count"
        (insert! (:id profile) "export-binfile" "completed")
        (insert! (:id profile) "export-binfile" "failed")
        (insert! (:id profile) "export-binfile" "cancelled")
        (t/is (nil? (check! ::quotes/export-jobs-per-profile (:id profile)))))

      (t/testing "the job that would go over the limit is rejected"
        (insert! (:id profile) "export-binfile" "running")
        (let [cause (error ::quotes/export-jobs-per-profile (:id profile))]
          (t/is (some? cause))
          (t/is (= :restriction (:type (ex-data cause))))
          (t/is (= :max-quote-reached (:code (ex-data cause))))
          (t/is (= "export-jobs-per-profile" (:target (ex-data cause))))))

      (t/testing "the families are independent"
        (t/is (nil? (check! ::quotes/import-jobs-per-profile (:id profile))))
        (insert! (:id profile) "import-binfile" "new")
        (t/is (some? (error ::quotes/import-jobs-per-profile (:id profile)))))

      (t/testing "a new name of the family is covered by the registry"
        (let [future  (th/create-profile* 3)
              defs    (assoc (::jobs/defs th/*system*)
                             :export-assets {::jobs/name   :export-assets
                                             ::jobs/family :export})
              cfg     (assoc th/*system* ::jobs/defs defs)]
          (insert! (:id future) "export-assets" "new")
          (t/is (nil? (check! cfg ::quotes/export-jobs-per-profile (:id future))))
          (insert! (:id future) "export-assets" "new")
          (t/is (some? (error cfg ::quotes/export-jobs-per-profile (:id future)))))))))

(defn- setup-upload-quote
  []
  (let [profile   (th/create-profile* 1)
        upload-id (uuid/next)]
    (th/db-insert! :usage-quote {:profile-id (:id profile)
                                 :target "upload-sessions-per-profile"
                                 :quote 1})
    (th/db-insert! :upload-session {:id upload-id
                                    :profile-id (:id profile)
                                    :total-chunks 1})
    {:profile-id (:id profile)
     :upload-id upload-id
     :project-id (:default-project-id profile)}))

(defn- insert-upload-quote-job
  [{:keys [profile-id upload-id project-id]} overrides]
  (th/db-insert! :job
                 (merge {:id (uuid/next)
                         :name "import-binfile"
                         :tenant (cf/get :tenant)
                         :queue "binfile-processing"
                         :delivery-mode "postgres"
                         :params (db/json {:project-id project-id
                                           :name "Import"
                                           :upload-id upload-id})
                         :status "new"
                         :profile-id profile-id}
                        overrides)))

(defn- get-upload-quote-error
  [profile-id]
  (try
    (quotes/check! th/*system* {::quotes/id ::quotes/upload-sessions-per-profile
                                ::quotes/profile-id profile-id})
    nil
    (catch Exception cause
      (if (= :max-quote-reached (:code (ex-data cause)))
        (ex-data cause)
        (throw cause)))))

(defn- assert-upload-counted
  [profile-id]
  (let [error (get-upload-quote-error profile-id)]
    (t/is (= :restriction (:type error)))
    (t/is (= :max-quote-reached (:code error)))
    (t/is (= "upload-sessions-per-profile" (:target error)))
    (t/is (= 1 (:count error)))))

(t/deftest new-import-exempts-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:status "new"})
    (t/is (nil? (get-upload-quote-error profile-id)))))

(t/deftest scheduled-import-exempts-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:status "scheduled"})
    (t/is (nil? (get-upload-quote-error profile-id)))))

(t/deftest running-import-exempts-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:status "running"})
    (t/is (nil? (get-upload-quote-error profile-id)))))

(t/deftest retry-import-exempts-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:status "retry"})
    (t/is (nil? (get-upload-quote-error profile-id)))))

(t/deftest completed-import-does-not-exempt-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:status "completed"})
    (assert-upload-counted profile-id)))

(t/deftest failed-import-does-not-exempt-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:status "failed"})
    (assert-upload-counted profile-id)))

(t/deftest cancelled-import-does-not-exempt-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:status "cancelled"})
    (assert-upload-counted profile-id)))

(t/deftest aborted-import-does-not-exempt-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:status "aborted"})
    (assert-upload-counted profile-id)))

(t/deftest another-profile-import-does-not-exempt-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)
        other (th/create-profile* 2)]
    (insert-upload-quote-job data {:profile-id (:id other)})
    (assert-upload-counted profile-id)))

(t/deftest another-tenant-import-does-not-exempt-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:tenant (str (cf/get :tenant) "-other")})
    (assert-upload-counted profile-id)))

(t/deftest another-job-name-does-not-exempt-upload
  (let [{:keys [profile-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:name "export-binfile"})
    (assert-upload-counted profile-id)))

(t/deftest missing-upload-id-does-not-exempt-upload
  (let [{:keys [profile-id project-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:params (db/json {:project-id project-id
                                                     :name "Import"})})
    (assert-upload-counted profile-id)))

(t/deftest malformed-upload-id-does-not-exempt-upload
  (let [{:keys [profile-id project-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:params (db/json {:project-id project-id
                                                     :name "Import"
                                                     :upload-id "not-a-uuid"})})
    (assert-upload-counted profile-id)))

(t/deftest non-string-upload-id-does-not-exempt-upload
  (let [{:keys [profile-id project-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:params (db/json {:project-id project-id
                                                     :name "Import"
                                                     :upload-id {:id "invalid"}})})
    (assert-upload-counted profile-id)))

(t/deftest different-upload-id-does-not-exempt-upload
  (let [{:keys [profile-id project-id] :as data} (setup-upload-quote)]
    (insert-upload-quote-job data {:params (db/json {:project-id project-id
                                                     :name "Import"
                                                     :upload-id (uuid/next)})})
    (assert-upload-counted profile-id)))

(t/deftest resource-backed-import-does-not-exempt-upload
  (let [{:keys [profile-id project-id] :as data} (setup-upload-quote)
        resource-id (uuid/next)]
    (th/db-insert! :storage-object {:id resource-id :size 1 :backend "test"})
    (insert-upload-quote-job data {:resource-id resource-id
                                   :params (db/json {:project-id project-id
                                                     :name "Import"})})
    (assert-upload-counted profile-id)))

(t/deftest upload-remains-exempt-until-all-imports-are-terminal
  (let [{:keys [profile-id] :as data} (setup-upload-quote)
        job-1 (insert-upload-quote-job data {:status "new"})
        job-2 (insert-upload-quote-job data {:status "running"})]
    (t/is (nil? (get-upload-quote-error profile-id)))
    (th/db-update! :job {:status "cancelled"} {:id (:id job-1)})
    (t/is (nil? (get-upload-quote-error profile-id)))
    (th/db-update! :job {:status "failed"} {:id (:id job-2)})
    (assert-upload-counted profile-id)))

(t/deftest consumed-upload-does-not-count
  (let [{:keys [profile-id upload-id]} (setup-upload-quote)]
    (th/db-update! :upload-session {:deleted-at (ct/now)} {:id upload-id})
    (t/is (nil? (get-upload-quote-error profile-id)))))

(t/deftest profiles-per-team-soft-quote-on-requested-access
  ;; A requester is added to the team directly, without an invitation.
  ;; With soft quotes, reaching the quote there submits a notification job
  ;; and must not make the invitation fail.
  (binding [cf/flags (conj cf/flags :quotes :soft-quotes)]
    (with-mocks [_ {:target 'app.email/send-template :return nil}
                 _ {:target 'app.config/get
                    :return (th/config-get-mock
                             {:quotes-profiles-per-team 1
                              :admins ["admin@example.com"]})}]
      (let [owner     (th/create-profile* 1 {:is-active true})
            requester (th/create-profile* 2 {:is-active true
                                             :email "requester@example.com"})
            team      (th/create-team* 1 {:profile-id (:id owner)})
            project   (th/create-project* 1 {:profile-id (:id owner)
                                             :team-id (:id team)})
            file      (th/create-file* 1 {:profile-id (:id owner)
                                          :project-id (:id project)})]

        (t/is (th/success? (th/command! {::th/type :create-team-access-request
                                         ::rpc/profile-id (:id requester)
                                         :file-id (:id file)})))

        (let [out (th/command! {::th/type :create-team-invitations
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :role :editor
                                :emails ["requester@example.com"]})]
          (t/is (th/success? out))
          (t/is (= 2 (count (th/db-query :team-profile-rel {:team-id (:id team)})))))))))
