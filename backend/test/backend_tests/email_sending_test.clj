;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.email-sending-test
  (:require
   [app.config :as cf]
   [app.db :as db]
   [app.email :as emails]
   [app.jobs :as jobs]
   [app.metrics :as-alias mtx]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [integrant.core :as ig]
   [lambdaisland.uri :as u]
   [promesa.core :as p]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest register-email-rendering
  (let [result (emails/render emails/register {:to "example@app.io" :name "foo"})]
    (t/is (map? result))
    (t/is (contains? result :subject))
    (t/is (contains? result :body))
    (t/is (contains? result :to))
    #_(t/is (contains? result :reply-to))
    (t/is (map? (:body result)))))

(def ^:private sso-notice-snippet
  "has set up single sign-on (SSO) in Penpot")

(defn- email-text-body
  [result]
  (get-in result [:body "text/plain"]))

(t/deftest password-recovery-renders-links-under-the-public-subpath
  (doseq [[public-uri expected-base]
          [["https://canonical.example.com/penpot"  "https://canonical.example.com/penpot"]
           ["https://canonical.example.com/penpot/" "https://canonical.example.com/penpot"]
           ["https://alternate.example.com/penpot"  "https://alternate.example.com/penpot"]
           ["https://alternate.example.com/penpot/" "https://alternate.example.com/penpot"]]]
    (t/testing public-uri
      (let [result (emails/render-template "password-recovery"
                                           {:to "member@example.com"
                                            :name "Member"
                                            :token "test-token"
                                            :public-uri public-uri})
            html   (get-in result [:body "text/html"])
            link   (str expected-base "/?screen=auth-recovery&token=test-token")]
        (t/is (str/includes? (email-text-body result) link))
        (t/is (str/includes? html (str "href=\"" link "\"")))
        (t/is (str/includes? html (str "src=\"" expected-base "/images/email/logo-penpot.svg\"")))))))

(defn- invite-email-params
  [organization]
  {:to "invitee@example.com"
   :public-uri (cf/get :public-uri)
   :invited-by "Owner User"
   :user-name "Invitee User"
   :token "test-token"
   :organization organization})

(t/deftest invite-to-organization-includes-sso-notice-when-active
  (let [result (emails/render emails/invite-to-organization
                              (invite-email-params {:name "Acme Inc"
                                                    :sso-active true}))]
    (t/is (str/includes? (email-text-body result) sso-notice-snippet))
    (t/is (str/includes? (get-in result [:body "text/html"]) sso-notice-snippet))))

(t/deftest invite-to-organization-omits-sso-notice-when-inactive
  (let [result (emails/render emails/invite-to-organization
                              (invite-email-params {:name "Acme Inc"
                                                    :sso-active false}))]
    (t/is (not (str/includes? (email-text-body result) sso-notice-snippet)))
    (t/is (not (str/includes? (get-in result [:body "text/html"]) sso-notice-snippet)))))

(def ^:private viewer-notice-snippet
  "as a Viewer. As a Viewer, you can view")

(t/deftest invite-to-organization-tells-a-viewer-what-they-can-do
  (let [result (emails/render emails/invite-to-organization
                              (assoc (invite-email-params {:name "Moringa"})
                                     :invited-as-viewer true))]
    (t/is (str/includes? (email-text-body result) viewer-notice-snippet))
    (t/is (str/includes? (get-in result [:body "text/html"]) viewer-notice-snippet))))

(t/deftest invite-to-organization-says-nothing-more-to-an-editor
  (doseq [params [(invite-email-params {:name "Moringa"})
                  (assoc (invite-email-params {:name "Moringa"}) :invited-as-viewer false)]]
    (let [result (emails/render emails/invite-to-organization params)]
      (t/is (not (str/includes? (email-text-body result) viewer-notice-snippet)))
      (t/is (not (str/includes? (get-in result [:body "text/html"]) viewer-notice-snippet))))))

(t/deftest invite-to-team-includes-sso-notice-when-active
  (let [result (emails/render emails/invite-to-team
                              {:to "invitee@example.com"
                               :public-uri (cf/get :public-uri)
                               :invited-by "Owner User"
                               :team "Design Team"
                               :token "test-token"
                               :organization {:name "Acme Inc"
                                              :sso-active true}})]
    (t/is (str/includes? (email-text-body result) sso-notice-snippet))
    (t/is (str/includes? (get-in result [:body "text/html"]) sso-notice-snippet))))

(t/deftest invite-to-team-omits-sso-notice-when-inactive
  (let [result (emails/render emails/invite-to-team
                              {:to "invitee@example.com"
                               :public-uri (cf/get :public-uri)
                               :invited-by "Owner User"
                               :team "Design Team"
                               :token "test-token"
                               :organization {:name "Acme Inc"
                                              :sso-active false}})]
    (t/is (not (str/includes? (email-text-body result) sso-notice-snippet)))
    (t/is (not (str/includes? (get-in result [:body "text/html"]) sso-notice-snippet)))))

(t/deftest invite-to-team-omits-sso-notice-without-organization
  (let [result (emails/render emails/invite-to-team
                              {:to "invitee@example.com"
                               :public-uri (cf/get :public-uri)
                               :invited-by "Owner User"
                               :team "Design Team"
                               :token "test-token"})]
    (t/is (not (str/includes? (email-text-body result) sso-notice-snippet)))
    (t/is (not (str/includes? (get-in result [:body "text/html"]) sso-notice-snippet)))))

(defn- renewal-notice-params
  [user-name]
  {:to "billing@example.com"
   :public-uri (cf/get :public-uri)
   :user-name user-name
   :renewal-date "2026-01-01"
   :estimated-amount "$42.00"
   :organizations [{:name "Acme"
                    :initials "AC"}]})

(t/deftest renewal-notice-greets-by-name-when-user-name-present
  (let [result (emails/render emails/renewal-notice (renewal-notice-params "Acme Org"))]
    (t/is (str/includes? (email-text-body result) "Hi Acme Org,"))
    (t/is (str/includes? (get-in result [:body "text/html"]) "Hi Acme Org,"))))

(t/deftest renewal-notice-omits-space-before-comma-when-user-name-is-empty
  (let [result (emails/render emails/renewal-notice (renewal-notice-params ""))]
    (t/is (str/includes? (email-text-body result) "Hi,"))
    (t/is (not (str/includes? (email-text-body result) "Hi ,")))
    (t/is (str/includes? (get-in result [:body "text/html"]) "Hi,"))
    (t/is (not (str/includes? (get-in result [:body "text/html"]) "Hi ,")))))

(t/deftest renewal-notice-omits-space-before-comma-when-user-name-is-nil
  (let [result (emails/render emails/renewal-notice (renewal-notice-params nil))]
    (t/is (str/includes? (email-text-body result) "Hi,"))
    (t/is (not (str/includes? (email-text-body result) "Hi ,")))
    (t/is (str/includes? (get-in result [:body "text/html"]) "Hi,"))
    (t/is (not (str/includes? (get-in result [:body "text/html"]) "Hi ,")))))

(t/deftest send-with-reuse-conn-and-no-conn-raises
  (t/testing "reuse-conn without a caller connection fails fast"
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"reuse-conn"
                            (emails/send {}
                                         {::emails/reuse-conn true
                                          ::emails/factory (fn [_] {:to "a@example.com"})})))))

(t/deftest send-with-reuse-conn-joins-caller-transaction
  (let [job-def (ig/init-key ::emails/job-def
                             {::emails/sendmail (fn [_] nil)})
        defs    {:sendmail job-def}
        email   {:to "a@example.com" :subject "hi" :body "hello"}
        job-id  (db/tx-run! {::db/pool th/*pool*}
                            (fn [cfg]
                              (emails/send (assoc cfg
                                                  ::jobs/defs defs
                                                  ::mtx/metrics (get th/*system* :app.metrics/metrics))
                                           (assoc email ::emails/reuse-conn true))))]
    (t/testing "the email job is submitted through the caller conn"
      (t/is (= "sendmail" (:name (th/db-get :job {:id job-id})))))))

(defn- templated-job-def
  [sendmail]
  (ig/init-key ::emails/templated-job-def
               {::emails/sendmail sendmail}))

(defn- submit-templated
  [job-def params]
  (db/tx-run! {::db/pool th/*pool*}
              (fn [cfg]
                (emails/send-template (assoc cfg
                                             ::jobs/defs {:send-templated-mail job-def}
                                             ::mtx/metrics (get th/*system* :app.metrics/metrics))
                                      (assoc params ::emails/reuse-conn true)))))

(def ^:private invite-to-team-recipe
  {:to "invitee@example.com"
   :public-uri (cf/get :public-uri)
   :invited-by "Owner User"
   :team "Design Team"
   :token "test-token"
   :organization {:name "Acme Inc"
                  :sso-active false}})

(defn- assert-send-is-not-replayed
  [submit name]
  (let [sends   (atom 0)
        pending (atom nil)
        smtp    (fn [_ _]
                  (swap! sends inc)
                  ;; SMTP accepted it, but the worker lost its lease before
                  ;; writing the result.
                  (db/exec-one! th/*system*
                                ["UPDATE job SET lease_until = now() - interval '1 second'
                                  WHERE id = ?" @pending]))
        cfg     (assoc th/*system* ::jobs/defs
                       {name (if (= name :sendmail)
                               (ig/init-key ::emails/job-def {::emails/sendmail smtp})
                               (templated-job-def smtp))})
        scope   {:tenant (cf/get :tenant) :queue :default}
        id      (submit cfg)
        job     (jobs/claim-next cfg scope)]
    (reset! pending id)
    (t/is (= id (:id job)))
    (t/is (false? (:replay-safe job)))
    (#'runner/run-job cfg job)
    (jobs/reconcile-expired cfg (:tenant scope))
    (t/is (= 1 @sends))
    (t/is (= "aborted" (:status (jobs/get-job cfg id))))
    (t/is (nil? (jobs/claim-next cfg scope)))))

(t/deftest raw-email-with-uncertain-result-is-not-sent-again
  (assert-send-is-not-replayed
   #(emails/send % {:to "a@example.com" :subject "hello" :body "message"})
   :sendmail))

(t/deftest templated-email-with-uncertain-result-is-not-sent-again
  (assert-send-is-not-replayed
   #(emails/send-template % (assoc invite-to-team-recipe ::emails/template "invite-to-team"))
   :send-templated-mail))

(t/deftest templated-registry-covers-all-factories
  (t/is (= #{"feedback" "register" "password-recovery" "password-changed"
             "change-email" "invite-to-team" "invite-to-organization"
             "organization-setup-sso" "renewal-notice" "join-team"
             "request-file-access" "request-file-access-yourpenpot"
             "request-file-access-yourpenpot-view" "request-team-access"
             "comment-mention" "comment-thread" "comment-notification"}
           (set (keys emails/templates)))))

(t/deftest send-template-validation
  (t/testing "missing template fails fast"
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"template"
                            (emails/send-template {} {:to "a@example.com"}))))
  (t/testing "unknown template fails fast"
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown email template"
                            (emails/send-template {} {:to "a@example.com"
                                                      ::emails/template "nope"}))))
  (t/testing "template ids are strings, never keywords"
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown email template"
                            (emails/send-template {} {:to "a@example.com"
                                                      ::emails/template :app.email/register}))))
  (t/testing "reuse-conn without a caller connection fails fast"
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"reuse-conn"
                            (emails/send-template {} {:to "a@example.com"
                                                      ::emails/reuse-conn true
                                                      ::emails/template "register"})))))

(t/deftest send-template-stores-recipe-not-rendered-mail
  (let [job-def  (templated-job-def (fn [_] nil))
        job-id   (submit-templated job-def (assoc invite-to-team-recipe
                                                  ::emails/template "invite-to-team"))
        row      (th/db-get :job {:id job-id})
        params   (jobs/decode-params job-def (:params row))
        rendered (emails/render emails/invite-to-team invite-to-team-recipe)]
    (t/testing "the job lands on the new queue"
      (t/is (= "send-templated-mail" (:name row))))
    (t/testing "stored params carry the template id and no rendered content"
      (t/is (= "invite-to-team" (:template params)))
      (t/is (not (contains? params :subject)))
      (t/is (not (contains? params :body))))
    (t/testing "stored params are smaller than the rendered html alone"
      (let [stored-size   (count (str (:params row)))
            rendered-html (count (get-in rendered [:body "text/html"]))]
        (t/is (< stored-size rendered-html))))
    (t/testing "the worker renders the same mail from the stored recipe"
      (t/is (= rendered (emails/render-template (:template params)
                                                (dissoc params :template)))))))

(defn- decode-template-data
  [params]
  (let [decode (get-in emails/templates [(:template params) ::emails/decode])]
    (decode (dissoc params :template))))

(t/deftest send-template-roundtrips-uuids-and-profile
  (let [sent     (atom nil)
        job-def  (templated-job-def (fn [_ email] (reset! sent email)))
        team-id  (random-uuid)
        recipe   {:to "member@example.com"
                  :public-uri (cf/get :public-uri)
                  :invited-by "Owner User"
                  :team "Design Team"
                  :team-id team-id}
        job-id   (submit-templated job-def (assoc recipe
                                                  ::emails/template "join-team"))
        params   (jobs/decode-params job-def (:params (th/db-get :job {:id job-id})))]
    (t/testing "uuids survive the plain-JSON queue roundtrip typed"
      (let [data (decode-template-data params)]
        (t/is (uuid? (:team-id data)))
        (t/is (= team-id (:team-id data)))))
    (t/testing "the handler renders and delivers the mail"
      ((::jobs/handler job-def) nil params)
      (t/is (= (:subject (emails/render emails/join-team recipe))
               (:subject @sent)))
      (t/is (= "member@example.com" (:to @sent)))))
  (let [sent     (atom nil)
        job-def  (templated-job-def (fn [_ email] (reset! sent email)))
        recipe   {:to "dest@example.com"
                  :reply-to "user@example.com"
                  :email "user@example.com"
                  :attachments {"error-report.txt" "trace"}
                  :feedback-subject "subj"
                  :feedback-type "bug"
                  :feedback-content "content"
                  :profile {:id (random-uuid) :fullname "User" :email "user@example.com"}}
        job-id   (submit-templated job-def (assoc recipe
                                                  ::emails/template "feedback"))
        params   (jobs/decode-params job-def (:params (th/db-get :job {:id job-id})))]
    (t/testing "nested profile id survives the roundtrip typed"
      (t/is (uuid? (get-in (decode-template-data params) [:profile :id]))))
    (t/testing "the handler renders the feedback mail"
      ((::jobs/handler job-def) nil params)
      (t/is (= (:subject (emails/render emails/user-feedback recipe))
               (:subject @sent))))))

(def ^:private organization-with-uris
  {:id (random-uuid)
   :name "Acme Inc"
   :initials "AI"
   :logo (u/uri "https://example.com/assets/by-id/logo")
   :avatar-bg-url (u/uri "https://example.com/images/avatar-bg.jpg")
   :sso-active false})

(t/deftest send-template-roundtrips-organization-uris
  (doseq [[template factory recipe]
          [["invite-to-team" emails/invite-to-team
            {:to "invitee@example.com"
             :public-uri (cf/get :public-uri)
             :invited-by "Owner User"
             :team "Design Team"
             :organization organization-with-uris
             :token "test-token"}]
           ["invite-to-organization" emails/invite-to-organization
            {:to "invitee@example.com"
             :public-uri (cf/get :public-uri)
             :invited-by "Owner User"
             :user-name "Invitee"
             :organization organization-with-uris
             :token "test-token"}]
           ["renewal-notice" emails/renewal-notice
            {:to "billing@example.com"
             :public-uri (cf/get :public-uri)
             :user-name "Billing"
             :renewal-date "2026-12-01"
             :estimated-amount "$10.00"
             :organizations [organization-with-uris]}]]]
    (t/testing template
      (let [sent    (atom nil)
            job-def (templated-job-def (fn [_ email] (reset! sent email)))
            job-id  (submit-templated job-def (assoc recipe ::emails/template template))
            params  (jobs/decode-params job-def (:params (th/db-get :job {:id job-id})))]
        ((::jobs/handler job-def) nil params)
        (t/is (= (emails/render factory recipe) @sent))))))

;; `send-template` drops nil values before enqueuing, so a nil
;; `:user-name` (e.g. inviting an unregistered email) must still render.
(t/deftest send-template-renders-with-nil-user-name
  (doseq [[template factory recipe]
          [["invite-to-organization" emails/invite-to-organization
            {:to "invitee@example.com"
             :public-uri (cf/get :public-uri)
             :invited-by "Owner User"
             :user-name nil
             :organization {:name "Acme Inc"}
             :token "test-token"}]
           ["renewal-notice" emails/renewal-notice
            {:to "billing@example.com"
             :public-uri (cf/get :public-uri)
             :user-name nil
             :renewal-date "2026-12-01"
             :estimated-amount "$10.00"
             :organizations [{:name "Acme"}]}]]]
    (t/testing template
      (let [sent    (atom nil)
            job-def (templated-job-def (fn [_ email] (reset! sent email)))
            job-id  (submit-templated job-def (assoc recipe ::emails/template template))
            params  (jobs/decode-params job-def (:params (th/db-get :job {:id job-id})))]
        ((::jobs/handler job-def) nil params)
        (t/is (= (emails/render factory recipe) @sent))))))

(t/deftest send-templated-mail-handler-rejects-unknown-template
  (let [job-def (templated-job-def (fn [_] nil))
        code    (try
                  ((::jobs/handler job-def) nil {:template "nope"
                                                 :to "a@example.com"})
                  nil
                  (catch clojure.lang.ExceptionInfo e
                    (-> e ex-data :code)))]
    (t/is (= :unknown-email-template code))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TEMPLATE COVERAGE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private comment-params
  {:name "Member"
   :source-user "Other User"
   :comment-reference "comment-1"
   :comment-content "A comment"
   :comment-url "https://example.com/comment/1"})

(def ^:private file-access-params
  {:requested-by "Requester"
   :requested-by-email "requester@example.com"
   :team-name "Design Team"
   :team-id (random-uuid)
   :file-name "design.penpot"
   :file-id (random-uuid)
   :page-id (random-uuid)})

(def ^:private template-recipes
  {"feedback"                            {:feedback-subject "Subject"
                                          :feedback-type "bug"
                                          :feedback-content "Content"
                                          :profile {:id (random-uuid)
                                                    :fullname "User"
                                                    :email "user@example.com"}}
   "register"                            {:name "User"}
   "password-recovery"                   {:name "User" :token "token"}
   "password-changed"                    {:name "User"}
   "change-email"                        {:name "User"
                                          :pending-email "new@example.com"
                                          :token "token"}
   "invite-to-team"                      {:invited-by "Owner"
                                          :team "Design Team"
                                          :token "token"}
   "invite-to-organization"              {:invited-by "Owner"
                                          :token "token"
                                          :organization {:name "Acme Inc"}}
   "organization-setup-sso"              {:organization-name "Acme Inc"}
   "renewal-notice"                      {:user-name "Billing"
                                          :renewal-date "2026-12-01"
                                          :estimated-amount "$10.00"
                                          :organizations [{:name "Acme Inc"}]}
   "join-team"                           {:invited-by "Owner"
                                          :team "Design Team"
                                          :team-id (random-uuid)}
   "request-file-access"                 file-access-params
   "request-file-access-yourpenpot"      file-access-params
   "request-file-access-yourpenpot-view" file-access-params
   "request-team-access"                 (dissoc file-access-params
                                                 :file-name :file-id :page-id)
   "comment-mention"                     comment-params
   "comment-thread"                      comment-params
   "comment-notification"                comment-params})

(t/deftest all-templates-render
  (t/is (= (set (keys emails/templates))
           (set (keys template-recipes)))
        "every registered template has example params")
  (doseq [[template-id entry] emails/templates]
    (t/testing template-id
      (let [encode (::emails/encode entry)
            params (-> (get template-recipes template-id)
                       (assoc :to "user@example.com"
                              :public-uri (str (cf/get :public-uri))))
            email  (emails/render-template template-id (encode params))]
        (t/is (and (string? (:subject email))
                   (not (str/blank? (:subject email)))))
        (t/is (string? (get-in email [:body "text/plain"])))
        (t/is (string? (get-in email [:body "text/html"])))
        (t/is (= "user@example.com" (:to email)))))))

(t/deftest render-with-unavailable-language-raises
  (let [code (try
               (emails/render emails/register {:to "user@example.com"
                                               :name "User"
                                               :lang "xx"})
               nil
               (catch clojure.lang.ExceptionInfo e
                 (-> e ex-data :code)))]
    (t/is (= :missing-email-templates code))))

(t/deftest render-with-invalid-params-raises
  (let [code (try
               (emails/render emails/register {:to "user@example.com"})
               nil
               (catch clojure.lang.ExceptionInfo e
                 (-> e ex-data :code)))]
    (t/is (= :data-validation code))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SEND AND SEND-TEMPLATE COVERAGE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- plain-job-def
  []
  (ig/init-key ::emails/job-def
               {::emails/sendmail (fn [_] nil)}))

(defn- submit-plain
  [job-def params]
  (emails/send {::db/pool th/*pool*
                ::jobs/defs {:sendmail job-def}
                ::mtx/metrics (get th/*system* :app.metrics/metrics)}
               params))

(t/deftest send-submits-job-without-reuse-conn
  (let [job-def (plain-job-def)
        job-id  (submit-plain job-def {:to "a@example.com"
                                       :subject "hi"
                                       :body "hello"})
        params  (jobs/decode-params job-def
                                    (:params (th/db-get :job {:id job-id})))]
    (t/testing "the job is submitted through the pool"
      (t/is (= "sendmail" (:name (th/db-get :job {:id job-id})))))
    (t/testing "the rendered mail travels in the job params"
      (t/is (= "hi" (:subject params)))
      (t/is (= "hello" (:body params)))
      (t/is (= "a@example.com" (:to params))))))

(defn- validation-code
  [params]
  (try
    (emails/send {} params)
    nil
    (catch clojure.lang.ExceptionInfo e
      (-> e ex-data :code))))

(t/deftest send-rejects-invalid-params
  (t/testing "an invalid address fails validation"
    (t/is (= :data-validation
             (validation-code {:to "not-an-email" :subject "s" :body "b"}))))
  (t/testing "an invalid body fails validation"
    (t/is (= :data-validation
             (validation-code {:to "a@example.com" :subject "s" :body 42})))))

(t/deftest send-renders-with-factory
  (let [job-def (plain-job-def)
        job-id  (submit-plain job-def
                              {::emails/factory (fn [params]
                                                  {:to (:to params)
                                                   :subject "rendered"
                                                   :body "body"})
                               :to "a@example.com"})
        params  (jobs/decode-params job-def
                                    (:params (th/db-get :job {:id job-id})))]
    (t/is (= "rendered" (:subject params)))
    (t/is (= "body" (:body params)))))

(t/deftest send-template-keeps-envelope-extras
  (let [sent    (atom nil)
        job-def (templated-job-def (fn [_ email] (reset! sent email)))
        recipe  (assoc invite-to-team-recipe
                       :extra-data "penpot-token"
                       :attachments {"error.txt" "trace"})
        job-id  (submit-templated job-def (assoc recipe
                                                 ::emails/template "invite-to-team"))
        params  (jobs/decode-params job-def
                                    (:params (th/db-get :job {:id job-id})))]
    (t/testing "extras survive the JSON roundtrip"
      (t/is (= "penpot-token" (:extra-data params)))
      (t/is (= {"error.txt" "trace"} (:attachments params)))
      (t/is (string? (:public-uri params))))
    (t/testing "the worker receives the same envelope"
      ((::jobs/handler job-def) nil params)
      (t/is (= "penpot-token" (:extra-data @sent)))
      (t/is (= {"error.txt" "trace"} (:attachments @sent))))))
