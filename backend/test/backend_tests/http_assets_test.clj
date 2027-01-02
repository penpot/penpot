;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.http-assets-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.files.helpers :as cfh]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.http :as-alias http]
   [app.http.access-token :as actoken]
   [app.http.assets :as assets]
   [app.http.session :as session]
   [app.main :as main]
   [app.metrics :as mtx]
   [app.metrics.definition :as-alias mdef]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.access-token :as access-token]
   [app.rpc.commands.viewer :as viewer]
   [app.storage :as sto]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.fs :as fs]
   [integrant.core :as ig]
   [mockery.core :refer [with-mocks]]
   [yetti.response :as-alias yres])
  (:import
   io.prometheus.client.Counter
   io.prometheus.client.Counter$Child))

(t/use-fixtures :once (t/compose-fixtures
                       (partial th/init-config [:enable-access-tokens])
                       th/init-system))
(t/use-fixtures :each (th/serial
                       th/database-reset
                       th/clean-storage))

;; ----------------------------------------------------------------
;; Helpers
;; ----------------------------------------------------------------

(defn- configure-storage-backend
  "Given storage map, returns a storage configured with the
  appropriate backend for assets."
  [storage]
  (assoc storage ::sto/backend :fs))

(defn- create-storage-object!
  "Create a storage object with the given bucket and content.
   Optional opts map can include :profile-id to set the owner."
  ([storage bucket content]
   (create-storage-object! storage bucket content {}))
  ([storage bucket content {:keys [profile-id]}]
   (sto/put-object! storage (cond-> {::sto/content (sto/content content)
                                     :bucket bucket
                                     :content-type "text/plain"}
                              (some? profile-id)
                              (assoc :profile-id profile-id)

                              ;; file-data objects require file/id
                              ;; references for GC (has-file-data-refs?).
                              (= bucket "file-data")
                              (assoc :file-id (uuid/random)
                                     :id (uuid/random))

                              ;; organization objects require their owner id.
                              (= bucket "organization")
                              (assoc :organization-id (uuid/random))))))

(defn- make-metrics
  []
  (ig/init-key :app.metrics/metrics
               {:default (select-keys main/default-metrics
                                      [:storage-asset-requests])}))

(defn- make-handler-cfg
  "Build a minimal cfg map for the assets handlers. It carries a metrics
  instance because the handlers require one."
  [storage]
  {::sto/storage storage
   ::mtx/metrics (make-metrics)
   ::assets/path "/assets"})

(defn- make-metrics-cfg
  "Build a handler cfg map with an isolated metrics instance."
  [storage metrics]
  (assoc (make-handler-cfg storage) ::mtx/metrics metrics))

(defn- counter-value
  [metrics labels]
  (let [collector (mtx/get-collector metrics :storage-asset-requests)
        instance  (::mdef/instance collector)
        child     (.labels ^Counter instance (into-array String labels))]
    (.get ^Counter$Child child)))

;; ----------------------------------------------------------------
;; Tests: get-id
;; ----------------------------------------------------------------

(t/deftest get-id-with-valid-uuid
  (let [id      (uuid/next)
        request {:path-params {:id (str id)}}
        result  (assets/get-id request)]
    (t/is (= id result))))

(t/deftest get-id-with-invalid-uuid
  (let [request {:path-params {:id "not-a-uuid"}}]
    (try
      (assets/get-id request)
      (t/is false "should have thrown")
      (catch Exception e
        (t/is (= :not-found (:type (ex-data e))))))))

(t/deftest get-id-with-missing-id
  (let [request {:path-params {}}]
    (try
      (assets/get-id request)
      (t/is false "should have thrown")
      (catch Exception e
        (t/is (= :not-found (:type (ex-data e))))))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — non-existent objects
;; ----------------------------------------------------------------

(t/deftest objects-handler-non-existent-object
  (let [storage (-> (:app.storage/storage th/*system*)
                    (configure-storage-backend))
        cfg     (make-handler-cfg storage)
        request {:path-params {:id (str (uuid/next))}}
        response (assets/objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

(t/deftest objects-handler-invalid-uuid
  (let [storage (-> (:app.storage/storage th/*system*)
                    (configure-storage-backend))
        cfg     (make-handler-cfg storage)
        request {:path-params {:id "not-a-uuid"}}]
    (try
      (assets/objects-handler cfg request)
      (t/is false "should have thrown")
      (catch Exception e
        (t/is (= :not-found (:type (ex-data e))))))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — public buckets (no auth required)
;; ----------------------------------------------------------------

(t/deftest objects-handler-public-bucket-no-auth
  ;; Objects in public buckets should be accessible without authentication.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)]

    (doseq [bucket ["file-media-object"
                    "file-object-thumbnail"
                    "team-font-variant"
                    "file-data-fragment"
                    "organization"]]
      (t/testing (str "bucket: " bucket)
        (let [object  (create-storage-object! storage bucket "public data")
              request {:path-params {:id (str (:id object))}}
              response (assets/objects-handler cfg request)]
          (t/is (not= 401 (::yres/status response))
                (str "bucket " bucket " should not require auth"))
          (t/is (not= 404 (::yres/status response))
                (str "bucket " bucket " object should exist")))))))

(t/deftest objects-handler-organization-logo-no-auth
  ;; Organization logos are embedded in unauthenticated contexts, such as
  ;; the invitation email image shown to a not-yet-registered invitee, so
  ;; they must be servable without a session or access token.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        object   (create-storage-object! storage "organization" "logo data")
        request  {:path-params {:id (str (:id object))}}
        response (assets/objects-handler cfg request)]
    (t/is (not= 401 (::yres/status response)))
    (t/is (not= 404 (::yres/status response)))))

(t/deftest objects-handler-public-bucket-with-auth
  ;; Objects in public buckets should also be accessible WITH authentication.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        object   (create-storage-object! storage "file-media-object" "public data")
        request  {:path-params {:id (str (:id object))}
                  ::session/profile-id (:id profile)}
        response (assets/objects-handler cfg request)]
    (t/is (not= 401 (::yres/status response)))
    (t/is (not= 404 (::yres/status response)))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — non-public buckets (auth required)
;; ----------------------------------------------------------------

(t/deftest objects-handler-file-thumbnail-bucket-link-preview-flag
  ;; Objects in the file-thumbnail bucket are public only when the
  ;; link-preview flag is enabled.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        object   (create-storage-object! storage "file-thumbnail" "thumbnail data")
        request  {:path-params {:id (str (:id object))}}]

    (t/testing "flag enabled"
      (with-redefs [cf/flags (conj cf/flags :link-preview)]
        (let [response (assets/objects-handler cfg request)]
          (t/is (not= 401 (::yres/status response)))
          (t/is (not= 404 (::yres/status response))))))

    (t/testing "flag disabled"
      (with-redefs [cf/flags (disj cf/flags :link-preview)]
        (let [response (assets/objects-handler cfg request)]
          (t/is (= 401 (::yres/status response))))))))

(t/deftest objects-handler-non-public-bucket-no-auth
  ;; Objects in non-public buckets should return 401 without authentication.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        object   (create-storage-object! storage "profile" "profile photo")
        request  {:path-params {:id (str (:id object))}}
        response (assets/objects-handler cfg request)]
    (t/is (= 401 (::yres/status response)))))

(t/deftest objects-handler-non-public-bucket-with-session-auth
  ;; Objects in non-public buckets should be accessible with session auth.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        object   (create-storage-object! storage "profile" "profile photo")
        request  {:path-params {:id (str (:id object))}
                  ::session/profile-id (:id profile)}
        response (assets/objects-handler cfg request)]
    (t/is (not= 401 (::yres/status response)))
    (t/is (not= 404 (::yres/status response)))))

(t/deftest objects-handler-non-public-bucket-with-access-token-auth
  ;; Objects in non-public buckets should be accessible with access token auth.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        object   (create-storage-object! storage "profile" "profile photo")
        request  {:path-params {:id (str (:id object))}
                  ::actoken/profile-id (:id profile)}
        response (assets/objects-handler cfg request)]
    (t/is (not= 401 (::yres/status response)))
    (t/is (not= 404 (::yres/status response)))))

(t/deftest objects-handler-non-public-bucket-with-both-auth
  ;; Objects should be accessible when both session and access token auth are present.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        object   (create-storage-object! storage "profile" "profile photo")
        request  {:path-params {:id (str (:id object))}
                  ::session/profile-id (:id profile)
                  ::actoken/profile-id (:id profile)}
        response (assets/objects-handler cfg request)]
    (t/is (not= 401 (::yres/status response)))
    (t/is (not= 404 (::yres/status response)))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — all non-public buckets
;; ----------------------------------------------------------------

(t/deftest objects-handler-all-non-public-buckets-require-auth
  ;; Verify that all buckets NOT in the public set require authentication.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)]

    ;; NOTE: file-thumbnail is not included here because it is public
    ;; when the link-preview flag is enabled; see
    ;; objects-handler-file-thumbnail-bucket-link-preview-flag.
    (doseq [bucket ["profile"
                    "tempfile"
                    "file-data"
                    "file-change"]]
      (t/testing (str "bucket: " bucket)
        (let [object   (create-storage-object! storage bucket "some data")
              request  {:path-params {:id (str (:id object))}}]

          ;; Without auth → 401
          (let [response (assets/objects-handler cfg request)]
            (t/is (= 401 (::yres/status response))
                  (str "bucket " bucket " should require auth")))

          ;; With session auth → not 401
          (let [response (assets/objects-handler cfg (assoc request ::session/profile-id (:id profile)))]
            (t/is (not= 401 (::yres/status response))
                  (str "bucket " bucket " should be accessible with session auth")))

          ;; With access token auth → not 401
          (let [response (assets/objects-handler cfg (assoc request ::actoken/profile-id (:id profile)))]
            (t/is (not= 401 (::yres/status response))
                  (str "bucket " bucket " should be accessible with access token auth"))))))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — serve-object response (FS backend)
;; ----------------------------------------------------------------

(t/deftest objects-handler-fs-backend-serves-object
  ;; Verify that the FS backend returns the correct response structure.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        object   (create-storage-object! storage "file-media-object" "file content")
        request  {:path-params {:id (str (:id object))}
                  ::session/profile-id (:id profile)}
        response (assets/objects-handler cfg request)]
    ;; FS backend returns 204 with x-accel-redirect header
    (t/is (= 204 (::yres/status response)))
    (t/is (some? (get (::yres/headers response) "x-accel-redirect")))
    (t/is (= "text/plain" (get (::yres/headers response) "content-type")))
    (t/is (some? (get (::yres/headers response) "cache-control")))))

(t/deftest objects-handler-fs-backend-accel-redirect-path
  ;; Verify that x-accel-redirect contains the object's relative path.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        object   (create-storage-object! storage "file-media-object" "file content")
        request  {:path-params {:id (str (:id object))}}
        response (assets/objects-handler cfg request)
        redirect (get (::yres/headers response) "x-accel-redirect")]
    ;; The redirect path should contain the object's relative path
    (t/is (string? redirect))
    (t/is (clojure.string/includes? redirect (sto/object->relative-path object)))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — content disposition
;; ----------------------------------------------------------------

(t/deftest objects-handler-non-public-bucket-served-as-attachment
  ;; A non-public bucket holds bytes the user uploaded and is reachable by
  ;; direct navigation, so the response marks it as an attachment.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)]

    (doseq [bucket ["profile"
                    "tempfile"
                    "file-data"
                    "file-thumbnail"
                    "file-change"]]
      (t/testing (str "bucket: " bucket)
        (let [object   (create-storage-object! storage bucket "some data")
              request  {:path-params {:id (str (:id object))}
                        ::session/profile-id (:id profile)}
              response (assets/objects-handler cfg request)]
          (t/is (= "attachment" (get (::yres/headers response) "content-disposition"))
                (str "bucket " bucket " should be served as an attachment")))))))

(t/deftest objects-handler-public-bucket-served-inline
  ;; Public buckets are embedded by the viewer and by outgoing mail, so they
  ;; keep being served without a disposition.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)]

    (doseq [bucket ["file-media-object"
                    "file-object-thumbnail"
                    "team-font-variant"
                    "file-data-fragment"
                    "organization"]]
      (t/testing (str "bucket: " bucket)
        (let [object   (create-storage-object! storage bucket "some data")
              request  {:path-params {:id (str (:id object))}}
              response (assets/objects-handler cfg request)]
          (t/is (nil? (get (::yres/headers response) "content-disposition"))
                (str "bucket " bucket " should stay inline")))))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — cache headers
;; ----------------------------------------------------------------

(t/deftest objects-handler-cache-control-header
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        object   (create-storage-object! storage "file-media-object" "content")
        request  {:path-params {:id (str (:id object))}}
        response (assets/objects-handler cfg request)
        cc       (get (::yres/headers response) "cache-control")]
    (t/is (string? cc))
    (t/is (clojure.string/starts-with? cc "max-age="))))

;; ----------------------------------------------------------------
;; Tests: middleware integration — session auth end-to-end
;; ----------------------------------------------------------------

(t/deftest session-auth-integration
  ;; Test the full session auth flow: create session → assign token →
  ;; authenticate request → access protected asset.
  (let [cfg     th/*system*
        manager (session/inmemory-manager (constantly true))
        profile (th/create-profile* 1)

        ;; Create a session and generate a token
        session (->> (session/create-session manager {:profile-id (:id profile)
                                                      :user-agent "test-agent"})
                     (#'session/assign-token cfg))

        ;; Create a storage object in a non-public bucket
        storage (-> (:app.storage/storage th/*system*)
                    (configure-storage-backend))
        object  (create-storage-object! storage "profile" "profile data")

        ;; Simulate what the middleware chain does:
        ;; 1. mw/auth extracts token from cookie and sets ::http/auth-data
        ;; 2. session/authz reads ::http/auth-data and sets ::session/profile-id
        request {::http/auth-data {:type :cookie
                                   :token (:token session)
                                   :claims {:sid (:id session)
                                            :uid (:id profile)}
                                   :metadata {:ver 1}}
                 :path-params {:id (str (:id object))}}

        ;; Apply session/authz middleware
        handler (#'session/wrap-authz
                 (fn [req]
                   ;; This is where the actual handler would be called
                   ;; We verify that ::session/profile-id is set
                   req)
                 {::session/manager manager})
        result  (handler request)]

    ;; Verify the session auth set the profile-id
    (t/is (= (:id profile) (::session/profile-id result)))
    (t/is (some? (::session/session result)))))

;; ----------------------------------------------------------------
;; Tests: middleware integration — access token auth end-to-end
;; ----------------------------------------------------------------

(t/deftest access-token-auth-integration
  ;; Test the full access token flow: create token → authenticate
  ;; request → access protected asset.
  (let [profile (th/create-profile* 1)

        ;; Create an access token in the database
        atoken  (db/tx-run! th/*system*
                            access-token/create-access-token
                            (:id profile) "test-token" nil nil)

        ;; Create a storage object in a non-public bucket
        storage (-> (:app.storage/storage th/*system*)
                    (configure-storage-backend))
        object  (create-storage-object! storage "profile" "profile data")

        ;; Simulate what the middleware chain does:
        ;; 1. mw/auth extracts token from Authorization header and sets ::http/auth-data
        ;; 2. actoken/authz reads ::http/auth-data and sets ::actoken/profile-id
        request {::http/auth-data {:type :token
                                   :token (:token atoken)
                                   :claims (actoken/decode-token th/*system* (:token atoken))}
                 :path-params {:id (str (:id object))}}

        ;; Apply actoken/authz middleware
        handler (#'actoken/wrap-authz
                 (fn [req]
                   ;; Verify that ::actoken/profile-id is set
                   req)
                 th/*system*)
        result  (handler request)]

    ;; Verify the access token auth set the profile-id
    (t/is (= (:id profile) (::actoken/profile-id result)))))

;; ----------------------------------------------------------------
;; Tests: middleware chain — combined session + access token
;; ----------------------------------------------------------------

(t/deftest combined-middleware-chain
  ;; Test that both session/authz and actoken/authz work together
  ;; in the middleware chain, matching the assets route configuration.
  (let [cfg     th/*system*
        manager (session/inmemory-manager (constantly true))
        profile (th/create-profile* 1)

        ;; Create a session
        session (->> (session/create-session manager {:profile-id (:id profile)
                                                      :user-agent "test-agent"})
                     (#'session/assign-token cfg))

        ;; Create an access token
        atoken  (db/tx-run! th/*system*
                            access-token/create-access-token
                            (:id profile) "test-token" nil nil)

        ;; Build the middleware chain like assets routes do:
        ;; session/authz → actoken/authz → handler
        inner-handler (fn [request] request)
        with-actoken  (#'actoken/wrap-authz inner-handler th/*system*)
        with-session  (#'session/wrap-authz with-actoken {::session/manager manager})]

    (t/testing "session cookie auth sets ::session/profile-id"
      (let [request  {::http/auth-data {:type :cookie
                                        :token (:token session)
                                        :claims {:sid (:id session)
                                                 :uid (:id profile)}
                                        :metadata {:ver 1}}}
            result   (with-session request)]
        (t/is (= (:id profile) (::session/profile-id result)))))

    (t/testing "access token auth sets ::actoken/profile-id"
      (let [request  {::http/auth-data {:type :token
                                        :token (:token atoken)
                                        :claims (actoken/decode-token th/*system* (:token atoken))}}
            result   (with-session request)]
        (t/is (= (:id profile) (::actoken/profile-id result)))))

    (t/testing "no auth sets neither profile-id"
      (let [request  {}
            result   (with-session request)]
        (t/is (nil? (::session/profile-id result)))
        (t/is (nil? (::actoken/profile-id result)))))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — edge cases
;; ----------------------------------------------------------------

(t/deftest objects-handler-nil-profile-id-in-session
  ;; When session auth is present but profile-id is nil (e.g. invalid session),
  ;; non-public objects should still be denied.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        object   (create-storage-object! storage "profile" "data")
        request  {:path-params {:id (str (:id object))}
                  ::session/profile-id nil}
        response (assets/objects-handler cfg request)]
    (t/is (= 401 (::yres/status response)))))

(t/deftest objects-handler-nil-profile-id-in-access-token
  ;; When access token auth is present but profile-id is nil,
  ;; non-public objects should still be denied.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        object   (create-storage-object! storage "profile" "data")
        request  {:path-params {:id (str (:id object))}
                  ::actoken/profile-id nil}
        response (assets/objects-handler cfg request)]
    (t/is (= 401 (::yres/status response)))))

(t/deftest objects-handler-empty-request
  ;; A request with no path-params should raise a not-found error.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        request  {}]
    (try
      (assets/objects-handler cfg request)
      (t/is false "should have thrown")
      (catch Exception e
        (t/is (= :not-found (:type (ex-data e))))))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — expired objects
;; ----------------------------------------------------------------

;; ----------------------------------------------------------------
;; Tests: file-objects-handler — authz required (T2-N1-01)
;; ----------------------------------------------------------------

(t/deftest file-objects-handler-unauthenticated-returns-404
  ;; Unauthenticated requests to file-media assets must return 404
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id profile)})
        project  (th/create-project* 1 {:profile-id (:id profile)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        request  {:path-params {:id (str (:id media-obj))}}
        response (assets/file-objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

(t/deftest file-objects-handler-no-file-perms-returns-404
  ;; Authenticated user without file read permissions must get 404
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        stranger (th/create-profile* 2)
        request  {:path-params {:id (str (:id media-obj))}
                  ::session/profile-id (:id stranger)}
        response (assets/file-objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

(t/deftest file-objects-handler-with-file-perms-succeeds
  ;; Authenticated user with file read permissions must get the object
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        request  {:path-params {:id (str (:id media-obj))}
                  ::session/profile-id (:id owner)}
        response (assets/file-objects-handler cfg request)]
    (t/is (= 204 (::yres/status response)))
    (t/is (= "no-store" (get-in response [::yres/headers "cache-control"])))))

(t/deftest file-objects-handler-s3-redirect-is-not-cached
  (let [storage (configure-storage-backend (:app.storage/storage th/*system*))
        cfg     (make-handler-cfg storage)
        owner   (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id owner)
                                    :project-id (:default-project-id owner)})
        id      (uuid/next)
        _       (db/insert! th/*pool* :storage-object
                            {:id id :size 9 :backend "s3" :status "valid"
                             :metadata (db/tjson {:bucket "file-media-object"
                                                  :content-type "text/plain"})})
        media   (th/create-file-media-object* {:file-id (:id file) :media-id id})
        request {:path-params {:id (str (:id media))}
                 ::session/profile-id (:id owner)}]
    (with-mocks [_mock {:target 'app.storage/get-object-url
                        :return (fn [_ _ & _] (u/uri "https://example.invalid/object"))}]
      (let [response (assets/file-objects-handler cfg request)]
        (t/is (= 307 (::yres/status response)))
        (t/is (= "no-store" (get-in response [::yres/headers "cache-control"])))))))

(t/deftest file-thumbnails-handler-unauthenticated-returns-404
  ;; Unauthenticated requests to file-thumbnail assets must return 404
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id profile)})
        project  (th/create-project* 1 {:profile-id (:id profile)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        request  {:path-params {:id (str (:id media-obj))}}
        response (assets/file-thumbnails-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

(t/deftest file-thumbnails-handler-with-file-perms-succeeds
  ;; Authenticated user with file read permissions must get the thumbnail
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        thumb-storage (create-storage-object! storage "file-object-thumbnail" "thumb data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id thumb-storage)})
        request  {:path-params {:id (str (:id media-obj))}
                  ::session/profile-id (:id owner)}
        response (assets/file-thumbnails-handler cfg request)]
    ;; Falls back to media-id since no thumbnail-id, but still serves
    (t/is (= 204 (::yres/status response)))
    (t/is (= "no-store" (get-in response [::yres/headers "cache-control"])))))

(t/deftest file-objects-handler-non-existent-media-returns-404
  ;; Request for non-existent file-media-object returns 404
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        request  {:path-params {:id (str (uuid/next))}
                  ::session/profile-id (:id profile)}
        response (assets/file-objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

(t/deftest file-objects-handler-nil-profile-id-returns-404
  ;; When profile-id is nil (invalid session), must return 404
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id profile)})
        project  (th/create-project* 1 {:profile-id (:id profile)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        request  {:path-params {:id (str (:id media-obj))}
                  ::session/profile-id nil}
        response (assets/file-objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

;; ----------------------------------------------------------------
;; Tests: file-objects-handler — share-link authz (issue #11338)
;; ----------------------------------------------------------------

(t/deftest file-objects-handler-share-with-no-pages-allows-media
  ;; A valid share link with no permitted pages still grants file-level media access.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        slink    (:result (th/command! {::th/type :create-share-link
                                        ::rpc/profile-id (:id owner)
                                        :file-id (:id file)
                                        :pages #{}
                                        :who-comment "team"
                                        :who-inspect "all"}))
        request  {:path-params {:id (str (:id media-obj))}
                  :query-params {:share-id (str (:id slink))}}
        response (assets/file-objects-handler cfg request)]
    (t/is (= 204 (::yres/status response)))))

(defn- linked-media-fixture
  []
  (let [storage (configure-storage-backend (:app.storage/storage th/*system*))
        cfg     (assoc (make-handler-cfg storage) ::db/pool th/*pool*)
        owner   (th/create-profile* 1)
        params  {:profile-id (:id owner) :project-id (:default-project-id owner)}
        source  (th/create-file* 1 params)
        library (th/create-file* 2 (assoc params :is-shared true))
        object  (create-storage-object! storage "file-media-object" "linked image")
        thumb   (create-storage-object! storage "file-object-thumbnail" "linked thumbnail")
        media   (th/create-file-media-object* {:file-id (:id library) :media-id (:id object)})
        file    (bfc/get-file th/*system* (:id library) :read-only? true :migrate? false)
        data    (assoc-in (:data file) [:media (:id media)] {:id (:id media)})]
    (th/db-update! :file-data {:data (blob/encode data)}
                   {:id (:id library) :file-id (:id library)})
    (th/db-update! :file-media-object {:thumbnail-id (:id thumb)} {:id (:id media)})
    (th/link-file-to-library* {:file-id (:id source) :library-id (:id library)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    {:cfg cfg :owner owner :source source :library library :media media :thumb thumb}))

(defn- linked-media-request
  [{:keys [owner source media]}]
  {:path-params {:id (str (:id media))}
   :query-params {:file-id (str (:id source))}
   ::session/profile-id (:id owner)})

(t/deftest deleted-linked-library-media-requires-current-authorized-consumer
  (let [{:keys [cfg source library] :as fixture} (linked-media-fixture)
        request (linked-media-request fixture)]
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg (dissoc request :query-params)))))
    (let [response (assets/file-objects-handler cfg request)]
      (t/is (= 204 (::yres/status response)))
      (t/is (= "no-store" (get-in response [::yres/headers "cache-control"]))))
    (th/db-delete! :file-library-rel {:file-id (:id source) :library-file-id (:id library)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest deleted-linked-library-thumbnail-is-scoped
  (let [{:keys [cfg thumb] :as fixture} (linked-media-fixture)
        response (assets/file-thumbnails-handler cfg (linked-media-request fixture))]
    (t/is (= 204 (::yres/status response)))
    (t/is (clojure.string/includes? (get-in response [::yres/headers "x-accel-redirect"])
                                    (sto/object->relative-path thumb)))
    (t/is (= "no-store" (get-in response [::yres/headers "cache-control"])))))

(t/deftest linked-library-media-is-not-cached-before-deletion
  (let [{:keys [cfg library] :as fixture} (linked-media-fixture)
        request (assoc-in (linked-media-request fixture) [:query-params :file-id] (str (uuid/next)))]
    (th/db-update! :file {:deleted-at nil} {:id (:id library)})
    (let [response (assets/file-objects-handler cfg request)]
      (t/is (= 204 (::yres/status response)))
      (t/is (= "no-store" (get-in response [::yres/headers "cache-control"]))))))

(t/deftest deleted-linked-library-denies-stranger-and-anonymous
  (let [{:keys [cfg] :as fixture} (linked-media-fixture)
        request  (linked-media-request fixture)
        stranger (th/create-profile* 2)]
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg (dissoc request ::session/profile-id)))))
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg (assoc request ::session/profile-id (:id stranger))))))))

(t/deftest deleted-linked-library-allows-unreferenced-media
  (let [{:keys [cfg library media] :as fixture} (linked-media-fixture)
        file (bfc/get-file th/*system* (:id library)
                           :include-deleted? true :read-only? true :migrate? false)
        data (update (:data file) :media dissoc (:id media))]
    (th/db-update! :file-data {:data (blob/encode data)}
                   {:id (:id library) :file-id (:id library)})
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg (linked-media-request fixture)))))))

(t/deftest deleted-linked-library-denies-unrelated-or-deleted-consumer
  (let [{:keys [cfg owner source] :as fixture} (linked-media-fixture)
        other (th/create-file* 3 {:profile-id (:id owner)
                                  :project-id (:default-project-id owner)})
        request (linked-media-request fixture)]
    (t/is (= 404 (::yres/status
                  (assets/file-objects-handler cfg
                                               (assoc-in request [:query-params :file-id] (str (:id other)))))))
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id source)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest deleted-linked-library-denies-revoked-membership
  (let [{:keys [cfg owner] :as fixture} (linked-media-fixture)
        request (linked-media-request fixture)]
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (th/db-delete! :team-profile-rel {:team-id (:default-team-id owner)
                                      :profile-id (:id owner)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest deleted-linked-library-denies-cross-team-path
  (let [{:keys [cfg owner source library] :as fixture} (linked-media-fixture)
        team (th/create-team* 2 {:profile-id (:id owner)})
        project (th/create-project* 2 {:profile-id (:id owner) :team-id (:id team)})
        bridge (th/create-file* 3 {:profile-id (:id owner) :project-id (:id project) :is-shared true})
        request (linked-media-request fixture)]
    (th/db-delete! :file-library-rel {:file-id (:id source) :library-file-id (:id library)})
    (th/db-insert! :file-library-rel {:file-id (:id source) :library-file-id (:id bridge)})
    (th/db-insert! :file-library-rel {:file-id (:id bridge) :library-file-id (:id library)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest deleted-linked-library-allows-transitive-same-team-path
  (let [{:keys [cfg owner source library] :as fixture} (linked-media-fixture)
        bridge (th/create-file* 3 {:profile-id (:id owner)
                                   :project-id (:default-project-id owner)
                                   :is-shared true})
        request (linked-media-request fixture)]
    (th/db-delete! :file-library-rel {:file-id (:id source) :library-file-id (:id library)})
    (th/link-file-to-library* {:file-id (:id source) :library-id (:id bridge)})
    (th/db-insert! :file-library-rel {:file-id (:id bridge) :library-file-id (:id library)})
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest linked-media-sql-returns-only-the-requested-library
  (let [{:keys [cfg owner source library] :as fixture} (linked-media-fixture)
        other   (th/create-file* 3 {:profile-id (:id owner)
                                    :project-id (:default-project-id owner)
                                    :is-shared true})
        request (linked-media-request fixture)
        results (atom [])
        execute db/exec!]
    (th/link-file-to-library* {:file-id (:id source) :library-id (:id other)})
    (with-redefs [db/exec!
                  (fn [conn [sql :as query] & [opts]]
                    (let [rows (execute conn query opts)]
                      (when (= sql @#'bfc/sql:get-library-dependencies)
                        (swap! results conj (mapv :id rows)))
                      rows))]
      (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
      (th/db-delete! :file-library-rel {:file-id (:id source) :library-file-id (:id library)})
      (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))
      (t/is (= [[(:id library)] []] @results)))))

(t/deftest linked-media-allows-organization-owner-through-live-consumer
  (let [{:keys [cfg owner] :as fixture} (linked-media-fixture)
        viewer  (th/create-profile* 2)
        request (assoc (linked-media-request fixture) ::session/profile-id (:id viewer))]
    (with-redefs [nitrate/organization-owner-of-team?
                  (fn [_ profile-id team-id]
                    (and (= profile-id (:id viewer)) (= team-id (:default-team-id owner))))]
      (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
      (th/db-update! :team {:deleted-at (ct/now)} {:id (:default-team-id owner)})
      (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request)))))))

(t/deftest linked-media-uses-the-library-project-mark-but-rejects-a-marked-consumer-project
  (let [{:keys [cfg owner library] :as fixture} (linked-media-fixture)
        project (th/create-project* 2 {:profile-id (:id owner) :team-id (:default-team-id owner)})
        request (linked-media-request fixture)]
    (th/db-update! :file {:project-id (:id project) :deleted-at nil} {:id (:id library)})
    (th/db-update! :project {:deleted-at (ct/now)} {:id (:id project)})
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (th/db-update! :project {:deleted-at (ct/now)} {:id (:default-project-id owner)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest deleted-linked-library-allows-consumer-share-link
  (let [{:keys [cfg owner source] :as fixture} (linked-media-fixture)
        slink (:result (th/command! {::th/type :create-share-link
                                     ::rpc/profile-id (:id owner)
                                     :file-id (:id source)
                                     :pages #{} :who-comment "team" :who-inspect "all"}))
        request (-> (linked-media-request fixture)
                    (dissoc ::session/profile-id)
                    (assoc-in [:query-params :share-id] (str (:id slink))))]
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))))

(defn- share-linked-media-fixture
  [allowed?]
  (let [{:keys [owner source media] :as fixture} (linked-media-fixture)
        file (bfc/get-file th/*system* (:id source) :read-only? true :migrate? false)
        page-id (first (get-in file [:data :pages]))
        other-id (uuid/next)
        shape-id (uuid/next)
        target-id (if allowed? page-id other-id)
        data (-> (:data file)
                 (assoc :pages [page-id other-id])
                 (assoc :pages-index {page-id {:id page-id :objects {}}
                                      other-id {:id other-id :objects {}}})
                 (assoc-in [:pages-index target-id :objects shape-id]
                           {:id shape-id :metadata {:id (:id media)}}))
        _ (th/db-update! :file-data {:data (blob/encode data)}
                         {:id (:id source) :file-id (:id source)})
        link (:result (th/command! {::th/type :create-share-link
                                    ::rpc/profile-id (:id owner)
                                    :file-id (:id source) :pages #{page-id}
                                    :who-comment "team" :who-inspect "all"}))
        request (-> (linked-media-request fixture)
                    (dissoc ::session/profile-id)
                    (assoc-in [:query-params :share-id] (str (:id link))))]
    (assoc fixture :request request :link link)))

(t/deftest media-authorization-does-not-load-documents
  (let [{:keys [cfg request source media] :as fixture} (share-linked-media-fixture true)
        member-request (linked-media-request fixture)]
    (with-redefs [bfc/get-file (fn [& _] (throw (ex-info "Unexpected document read" {})))]
      (t/is (= 204 (::yres/status (assets/file-objects-handler cfg member-request))))
      (t/is (= 204 (::yres/status (assets/file-thumbnails-handler cfg request))))
      (th/db-update! :file-media-object {:file-id (:id source)} {:id (:id media)})
      (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request)))))))

(t/deftest share-link-allows-own-media-on-permitted-page
  (let [{:keys [cfg request source media]} (share-linked-media-fixture true)
        request (update request :query-params dissoc :file-id)]
    (th/db-update! :file-media-object {:file-id (:id source)} {:id (:id media)})
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (t/is (= 204 (::yres/status (assets/file-thumbnails-handler cfg request))))))

(t/deftest root-only-profile-deletion-denies-owned-media-and-share-link
  (let [{:keys [cfg request source media owner]} (share-linked-media-fixture true)
        request (update request :query-params dissoc :file-id)
        member-request (-> request
                           (update :query-params dissoc :share-id)
                           (assoc ::session/profile-id (:id owner)))]
    (th/db-update! :file-media-object {:file-id (:id source)} {:id (:id media)})
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg member-request))))
    (t/is (th/success? (th/command! {::th/type :delete-profile
                                     ::rpc/profile-id (:id owner)})))
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))
    (t/is (= 404 (::yres/status (assets/file-thumbnails-handler cfg request))))
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg member-request))))))

(t/deftest root-only-profile-deletion-denies-linked-media-from-owned-consumer
  (let [{:keys [cfg request owner]} (share-linked-media-fixture true)]
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (t/is (th/success? (th/command! {::th/type :delete-profile
                                     ::rpc/profile-id (:id owner)})))
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))
    (t/is (= 404 (::yres/status (assets/file-thumbnails-handler cfg request))))))

(t/deftest shared-team-media-access-ends-at-sole-owner-expiry
  (let [{:keys [cfg owner source media]} (share-linked-media-fixture true)
        other (th/create-profile* 2)
        request {:path-params {:id (str (:id media))}
                 ::session/profile-id (:id other)}]
    (th/db-update! :file-media-object {:file-id (:id source)} {:id (:id media)})
    (th/create-team-role* {:team-id (:default-team-id owner)
                           :profile-id (:id other)
                           :role :editor})
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id (:id owner)})
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest share-link-allows-own-media-on-excluded-page
  (let [{:keys [cfg request source media]} (share-linked-media-fixture false)
        request (update request :query-params dissoc :file-id)]
    (th/db-update! :file-media-object {:file-id (:id source)} {:id (:id media)})
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (t/is (= 204 (::yres/status (assets/file-thumbnails-handler cfg request))))))

(t/deftest share-link-allows-visible-linked-media-and-thumbnail
  (let [{:keys [cfg request thumb]} (share-linked-media-fixture true)
        response (assets/file-objects-handler cfg request)
        thumbnail (assets/file-thumbnails-handler cfg request)]
    (t/is (= 204 (::yres/status response)))
    (t/is (= 204 (::yres/status thumbnail)))
    (t/is (clojure.string/includes? (get-in thumbnail [::yres/headers "x-accel-redirect"])
                                    (sto/object->relative-path thumb)))))

(t/deftest share-link-allows-visible-media-from-live-linked-library
  (let [{:keys [cfg request library]} (share-linked-media-fixture true)]
    (th/db-update! :file {:deleted-at nil} {:id (:id library)})
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest share-link-allows-visible-media-for-authenticated-nonmember
  (let [{:keys [cfg request]} (share-linked-media-fixture true)
        visitor (th/create-profile* 2)]
    (t/is (= 204 (::yres/status
                  (assets/file-objects-handler cfg (assoc request ::session/profile-id (:id visitor))))))))

(t/deftest share-link-allows-linked-media-on-excluded-page
  (let [{:keys [cfg request]} (share-linked-media-fixture false)]
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (t/is (= 204 (::yres/status (assets/file-thumbnails-handler cfg request))))))

(t/deftest share-link-allows-media-in-pointer-mapped-page
  (let [{:keys [cfg owner source media] :as fixture} (linked-media-fixture)
        file (bfc/get-file th/*system* (:id source) :read-only? true :migrate? false)
        page-id (first (get-in file [:data :pages]))
        fragment-id (first (fdata/get-used-pointer-ids (:data file)))
        fragment (th/db-get :file-data {:id fragment-id :file-id (:id source)})
        shape-id (uuid/next)
        page (assoc-in (blob/decode (:data fragment)) [:objects shape-id]
                       {:id shape-id :metadata {:id (:id media)}})
        _ (th/db-update! :file-data {:data (blob/encode page)}
                         {:id fragment-id :file-id (:id source)})
        link (:result (th/command! {::th/type :create-share-link
                                    ::rpc/profile-id (:id owner) :file-id (:id source)
                                    :pages #{page-id} :who-comment "team" :who-inspect "all"}))
        request (-> (linked-media-request fixture)
                    (dissoc ::session/profile-id)
                    (assoc-in [:query-params :share-id] (str (:id link))))]
    (t/is (some? fragment-id))
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest share-link-linked-media-revalidates-link-and-share
  (let [{:keys [cfg request source library link]} (share-linked-media-fixture true)]
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (th/db-delete! :share-link {:id (:id link)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))
    (th/db-delete! :file-library-rel {:file-id (:id source) :library-file-id (:id library)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest share-link-linked-media-revalidates-dependency
  (let [{:keys [cfg request source library]} (share-linked-media-fixture true)]
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (th/db-delete! :file-library-rel {:file-id (:id source) :library-file-id (:id library)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest share-link-linked-media-rejects-invalid-share-and-deleted-source
  (let [{:keys [cfg request source]} (share-linked-media-fixture true)]
    (t/is (= 404 (::yres/status
                  (assets/file-objects-handler cfg
                                               (assoc-in request [:query-params :share-id] (str (uuid/next)))))))
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id source)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest share-link-allows-unreferenced-media-from-linked-library
  (let [{:keys [cfg request library]} (share-linked-media-fixture true)
        storage (::sto/storage cfg)
        object (create-storage-object! storage "file-media-object" "unreferenced")
        media (th/create-file-media-object* {:file-id (:id library) :media-id (:id object)})]
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg
                                                             (assoc-in request [:path-params :id] (str (:id media)))))))))

(defn- nested-share-linked-media-fixture
  [deleted?]
  (let [{:keys [source library media] :as fixture} (share-linked-media-fixture true)
        source-file (bfc/get-file th/*system* (:id source) :read-only? true :migrate? false)
        library-file (bfc/get-file th/*system* (:id library)
                                   :include-deleted? true :read-only? true :migrate? false)
        page-id (first (get-in source-file [:data :pages]))
        library-page (uuid/next)
        component-a (uuid/next)
        component-b (uuid/next)
        root (uuid/next)
        nested (uuid/next)
        image (uuid/next)
        source-data (assoc-in (:data source-file) [:pages-index page-id :objects]
                              {root {:id root :component-id component-a :component-file (:id library)}})
        library-data (-> (:data library-file)
                         (assoc :pages [library-page])
                         (assoc :pages-index
                                {library-page {:id library-page
                                               :objects {root {:id root :shapes [nested]}
                                                         nested {:id nested :component-id component-b
                                                                 :component-file (:id library)}}}})
                         (assoc :components
                                {component-a {:id component-a :main-instance-id root
                                              :main-instance-page library-page}
                                 component-b {:id component-b :deleted deleted?
                                              :objects {image {:id image :metadata {:id (:id media)}}}}}))]
    (th/db-update! :file-data {:data (blob/encode source-data)}
                   {:id (:id source) :file-id (:id source)})
    (th/db-update! :file-data {:data (blob/encode library-data)}
                   {:id (:id library) :file-id (:id library)})
    fixture))

(t/deftest share-link-allows-media-in-referenced-nested-component
  (let [{:keys [cfg request]} (nested-share-linked-media-fixture false)]
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest share-link-allows-media-in-deleted-nested-component
  (let [{:keys [cfg request]} (nested-share-linked-media-fixture true)]
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest share-link-scope-excludes-deleted-components-in-live-libraries
  (let [{:keys [source library media]} (nested-share-linked-media-fixture true)
        file (bfc/get-file th/*system* (:id source) :read-only? true :migrate? false)
        lib (assoc (bfc/get-file th/*system* (:id library)
                                 :include-deleted? true :read-only? true :migrate? false)
                   :deleted-at nil)
        scope (viewer/get-share-link-scope th/*system* file [lib]
                                           #{(first (get-in file [:data :pages]))})]
    (t/is (not (contains? (cfh/collect-used-media (:data (first (:libraries scope))))
                          (:id media))))))

(t/deftest share-link-linked-media-uses-one-snapshot-during-revocation
  (let [{:keys [cfg request link]} (share-linked-media-fixture true)
        reached        (promise)
        resume         (promise)
        get-dependency bfc/get-file-library-dependency*]
    (with-redefs [bfc/get-file-library-dependency*
                  (fn [cfg source-id library-id]
                    (deliver reached true)
                    (deref resume 10000 nil)
                    (get-dependency cfg source-id library-id))]
      (let [response (future (assets/file-objects-handler cfg request))]
        (try
          (t/is (= true (deref reached 10000 nil)))
          (th/db-delete! :share-link {:id (:id link)})
          (finally (deliver resume true)))
        (t/is (= 204 (::yres/status (deref response 10000 nil))))))
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest linked-media-revocation-during-read-keeps-one-snapshot
  (let [{:keys [cfg source library] :as fixture} (linked-media-fixture)
        request        (linked-media-request fixture)
        reached        (promise)
        resume         (promise)
        get-dependency bfc/get-file-library-dependency*]
    (with-redefs [bfc/get-file-library-dependency*
                  (fn [cfg source-id library-id]
                    (deliver reached true)
                    (deref resume 10000 nil)
                    (get-dependency cfg source-id library-id))]
      (let [response (future (assets/file-objects-handler cfg request))]
        (try
          (t/is (= true (deref reached 10000 nil)))
          (th/db-delete! :file-library-rel {:file-id (:id source) :library-file-id (:id library)})
          (finally
            (deliver resume true)))
        (t/is (= 204 (::yres/status (deref response 10000 nil))))))
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))))

(t/deftest deleted-library-own-share-link-does-not-grant-media
  (let [{:keys [cfg owner source library media]} (linked-media-fixture)
        _ (th/db-update! :file {:deleted-at nil} {:id (:id library)})
        slink (:result (th/command! {::th/type :create-share-link
                                     ::rpc/profile-id (:id owner)
                                     :file-id (:id library)
                                     :pages #{} :who-comment "team" :who-inspect "all"}))
        _ (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
        request {:path-params {:id (str (:id media))}
                 :query-params {:share-id (str (:id slink))}}]
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))
    (t/is (= 404 (::yres/status (assets/file-thumbnails-handler cfg request))))
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg
                                                             (assoc request ::session/profile-id (:id owner))))))
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg
                                                             (assoc-in request [:query-params :file-id]
                                                                       (str (:id source)))))))))

(t/deftest deleted-library-project-own-share-link-does-not-grant-media
  (let [storage (configure-storage-backend (:app.storage/storage th/*system*))
        cfg     (make-handler-cfg storage)
        owner   (th/create-profile* 1)
        team    (th/create-team* 2 {:profile-id (:id owner)})
        project (th/create-project* 2 {:profile-id (:id owner) :team-id (:id team)})
        library (th/create-file* 2 {:profile-id (:id owner) :project-id (:id project) :is-shared true})
        object  (create-storage-object! storage "file-media-object" "library image")
        media   (th/create-file-media-object* {:file-id (:id library) :media-id (:id object)})
        file    (bfc/get-file th/*system* (:id library) :read-only? true :migrate? false)
        page-id (first (get-in file [:data :pages]))
        shape-id (uuid/next)
        data    (assoc-in (:data file) [:pages-index page-id]
                          {:id page-id :objects {shape-id {:id shape-id :metadata {:id (:id media)}}}})
        _       (th/db-update! :file-data {:data (blob/encode data)}
                               {:id (:id library) :file-id (:id library)})
        slink   (:result (th/command! {::th/type :create-share-link
                                       ::rpc/profile-id (:id owner)
                                       :file-id (:id library)
                                       :pages #{page-id} :who-comment "team" :who-inspect "all"}))
        request {:path-params {:id (str (:id media))}
                 :query-params {:share-id (str (:id slink))}}]
    (t/is (= 204 (::yres/status (assets/file-objects-handler cfg request))))
    (th/db-update! :project {:deleted-at (ct/now)} {:id (:id project)})
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg request))))
    (t/is (= 404 (::yres/status (assets/file-thumbnails-handler cfg request))))
    (t/is (= 404 (::yres/status (assets/file-objects-handler cfg
                                                             (assoc request ::session/profile-id (:id owner))))))))

(t/deftest file-objects-handler-anonymous-with-share-id-for-other-file-returns-404
  ;; A share-id from file A must not grant access to assets of file B.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file-a   (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        file-b   (th/create-file* 2 {:profile-id (:id owner)
                                     :project-id (:id project)})
        media-a  (create-storage-object! storage "file-media-object" "image A")
        media-obj-a (th/create-file-media-object* {:file-id (:id file-a)
                                                   :media-id (:id media-a)})
        media-b  (create-storage-object! storage "file-media-object" "image B")
        media-obj-b (th/create-file-media-object* {:file-id (:id file-b)
                                                   :media-id (:id media-b)})
        slink    (:result (th/command! {::th/type :create-share-link
                                        ::rpc/profile-id (:id owner)
                                        :file-id (:id file-a)
                                        :pages #{}
                                        :who-comment "team"
                                        :who-inspect "all"}))
        request  {:path-params {:id (str (:id media-obj-b))}
                  :query-params {:share-id (str (:id slink))}}
        response (assets/file-objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

(t/deftest file-objects-handler-anonymous-with-malformed-share-id-returns-404
  ;; Malformed share-id must not raise; it must short-circuit to 404.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id profile)})
        project  (th/create-project* 1 {:profile-id (:id profile)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        request  {:path-params {:id (str (:id media-obj))}
                  :query-params {:share-id "not-a-uuid"}}
        response (assets/file-objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

(t/deftest file-thumbnails-handler-share-with-no-pages-allows-media
  ;; A valid share link with no permitted pages still grants file-level thumbnail access.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        thumb-storage (create-storage-object! storage "file-object-thumbnail" "thumb data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id thumb-storage)})
        slink    (:result (th/command! {::th/type :create-share-link
                                        ::rpc/profile-id (:id owner)
                                        :file-id (:id file)
                                        :pages #{}
                                        :who-comment "team"
                                        :who-inspect "all"}))
        request  {:path-params {:id (str (:id media-obj))}
                  :query-params {:share-id (str (:id slink))}}
        response (assets/file-thumbnails-handler cfg request)]
    (t/is (= 204 (::yres/status response)))))

(t/deftest objects-handler-expired-object
  ;; Expired objects should return 404 (get-object filters them out).
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        profile  (th/create-profile* 1)
        object   (sto/put-object! storage {::sto/content (sto/content "expired")
                                           ::sto/expired-at (ct/now)
                                           :bucket "profile"
                                           :content-type "text/plain"})
        request  {:path-params {:id (str (:id object))}
                  ::session/profile-id (:id profile)}
        response (assets/objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — tempfile bucket ownership (T9-F-10)
;; ----------------------------------------------------------------

(t/deftest objects-handler-tempfile-owner-can-access
  ;; Owner of a tempfile should be able to access it via session auth.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        owner    (th/create-profile* 1)
        object   (create-storage-object! storage "tempfile" "temp data" {:profile-id (:id owner)})
        request  {:path-params {:id (str (:id object))}
                  ::session/profile-id (:id owner)}
        response (assets/objects-handler cfg request)]
    (t/is (= 204 (::yres/status response)))))

(t/deftest objects-handler-tempfile-non-owner-gets-404
  ;; Non-owner accessing a tempfile should get 404 (not 403, to avoid leaking existence).
  (let [storage   (-> (:app.storage/storage th/*system*)
                      (configure-storage-backend))
        cfg       (make-handler-cfg storage)
        owner     (th/create-profile* 1)
        stranger  (th/create-profile* 2)
        object    (create-storage-object! storage "tempfile" "temp data" {:profile-id (:id owner)})
        request   {:path-params {:id (str (:id object))}
                   ::session/profile-id (:id stranger)}
        response  (assets/objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

(t/deftest objects-handler-tempfile-access-token-owner-can-access
  ;; Owner of a tempfile should be able to access it via access token auth.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        owner    (th/create-profile* 1)
        object   (create-storage-object! storage "tempfile" "temp data" {:profile-id (:id owner)})
        request  {:path-params {:id (str (:id object))}
                  ::actoken/profile-id (:id owner)}
        response (assets/objects-handler cfg request)]
    (t/is (= 204 (::yres/status response)))))

(t/deftest objects-handler-tempfile-access-token-non-owner-gets-404
  ;; Non-owner accessing a tempfile via access token should get 404.
  (let [storage   (-> (:app.storage/storage th/*system*)
                      (configure-storage-backend))
        cfg       (make-handler-cfg storage)
        owner     (th/create-profile* 1)
        stranger  (th/create-profile* 2)
        object    (create-storage-object! storage "tempfile" "temp data" {:profile-id (:id owner)})
        request   {:path-params {:id (str (:id object))}
                   ::actoken/profile-id (:id stranger)}
        response  (assets/objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

(t/deftest objects-handler-tempfile-no-stored-profile-id-serves
  ;; Legacy tempfile objects without stored profile-id should be accessible
  ;; to any authenticated user (backward compatibility).
  (let [storage   (-> (:app.storage/storage th/*system*)
                      (configure-storage-backend))
        cfg       (make-handler-cfg storage)
        stranger  (th/create-profile* 1)
        object    (create-storage-object! storage "tempfile" "legacy temp data")
        request   {:path-params {:id (str (:id object))}
                   ::session/profile-id (:id stranger)}
        response  (assets/objects-handler cfg request)]
    (t/is (= 204 (::yres/status response)))))

;; ----------------------------------------------------------------
;; Tests: objects-handler — job-resource bucket ownership
;; ----------------------------------------------------------------

(t/deftest objects-handler-job-resource-owner-can-access
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        owner    (th/create-profile* 1)
        object   (create-storage-object! storage "job-resource" "artifact" {:profile-id (:id owner)})
        request  {:path-params {:id (str (:id object))}
                  ::session/profile-id (:id owner)}
        response (assets/objects-handler cfg request)]
    (t/is (= 204 (::yres/status response)))))

(t/deftest objects-handler-job-resource-non-owner-gets-404
  ;; The artifact of a job belongs to the profile that owns the job.
  (let [storage   (-> (:app.storage/storage th/*system*)
                      (configure-storage-backend))
        cfg       (make-handler-cfg storage)
        owner     (th/create-profile* 1)
        stranger  (th/create-profile* 2)
        object    (create-storage-object! storage "job-resource" "artifact" {:profile-id (:id owner)})
        request   {:path-params {:id (str (:id object))}
                   ::session/profile-id (:id stranger)}
        response  (assets/objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))))

(t/deftest objects-handler-job-resource-released-object-gets-404
  ;; Once the job is gone and the GC has reclaimed the artifact, the route
  ;; has nothing to serve.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        cfg      (make-handler-cfg storage)
        owner    (th/create-profile* 1)
        object   (create-storage-object! storage "job-resource" "artifact" {:profile-id (:id owner)})
        request  {:path-params {:id (str (:id object))}
                  ::session/profile-id (:id owner)}]
    (t/is (= 204 (::yres/status (assets/objects-handler cfg request))))
    (sto/del-object! storage (:id object))
    (t/is (= 404 (::yres/status (assets/objects-handler cfg request))))))

;; ----------------------------------------------------------------
;; Tests: asset request metrics
;; ----------------------------------------------------------------

(t/deftest objects-handler-emits-served-metric
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        object   (create-storage-object! storage "file-media-object" "file content")
        request  {:path-params {:id (str (:id object))}}
        response (assets/objects-handler cfg request)]
    (t/is (= 204 (::yres/status response)))
    (t/is (= 1.0 (counter-value metrics ["by-id" "fs" "file-media-object" "served"])))))

(t/deftest objects-handler-emits-not-found-metric
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        request  {:path-params {:id (str (uuid/next))}}
        response (assets/objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))
    (t/is (= 1.0 (counter-value metrics ["by-id" "unknown" "unknown" "not-found"])))))

(t/deftest objects-handler-emits-unauthorized-metric
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        object   (create-storage-object! storage "profile" "profile photo")
        request  {:path-params {:id (str (:id object))}}
        response (assets/objects-handler cfg request)]
    (t/is (= 401 (::yres/status response)))
    (t/is (= 1.0 (counter-value metrics ["by-id" "fs" "profile" "unauthorized"])))))

(t/deftest file-objects-handler-emits-route-metric
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        request  {:path-params {:id (str (:id media-obj))}
                  ::session/profile-id (:id owner)}
        response (assets/file-objects-handler cfg request)]
    (t/is (= 204 (::yres/status response)))
    (t/is (= 1.0 (counter-value metrics ["by-file-media-id" "fs" "file-media-object" "served"])))))

(t/deftest file-objects-handler-no-perms-emits-unauthorized-metric
  ;; Permission-denied file-media requests answer 404 but are counted as
  ;; unauthorized (no existence is leaked over HTTP).
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        stranger (th/create-profile* 2)
        request  {:path-params {:id (str (:id media-obj))}
                  ::session/profile-id (:id stranger)}
        response (assets/file-objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))
    (t/is (= 1.0 (counter-value metrics ["by-file-media-id" "unknown" "unknown" "unauthorized"])))
    (t/is (= 0.0 (counter-value metrics ["by-file-media-id" "unknown" "unknown" "not-found"])))))

(t/deftest asset-requests-default-metrics-definition
  (let [defs main/default-metrics]
    (t/is (= "penpot_storage_asset_requests_total" (::mdef/name (:storage-asset-requests defs))))
    (t/is (= ["route" "backend" "bucket" "result"] (::mdef/labels (:storage-asset-requests defs))))))

(t/deftest objects-handler-serve-failure-emits-error-and-rethrows
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        object   (create-storage-object! storage "file-media-object" "file content")
        request  {:path-params {:id (str (:id object))}}]
    (with-mocks [_mock {:target 'app.storage/object->relative-path
                        :throw (ex-info "boom" {})}]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (assets/objects-handler cfg request))))
    (t/is (= 1.0 (counter-value metrics ["by-id" "fs" "file-media-object" "error"])))
    (t/is (= 0.0 (counter-value metrics ["by-id" "fs" "file-media-object" "served"])))))

(t/deftest objects-handler-s3-backend-emits-served-metric
  ;; The S3 path is exercised without a real object store: the row is
  ;; inserted directly and the presigned URL is mocked.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        id       (uuid/next)]
    (db/insert! th/*pool* :storage-object
                {:id id
                 :size 9
                 :backend "s3"
                 :metadata (db/tjson {:bucket "file-media-object"
                                      :content-type "text/plain"})
                 :status "valid"})
    (with-mocks [_mock {:target 'app.storage/get-object-url
                        :return (fn [_ _ & _] (u/uri "https://example.invalid/object"))}]
      (let [response (assets/objects-handler cfg {:path-params {:id (str id)}})]
        (t/is (= 307 (::yres/status response)))))
    (t/is (= 1.0 (counter-value metrics ["by-id" "s3" "file-media-object" "served"])))))

(t/deftest objects-handler-unknown-backend-raises-and-emits-error
  ;; A row with an unexpected backend fails explicitly instead of
  ;; returning nil to the router; the failure is counted and rethrown.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        id       (uuid/next)]
    (db/insert! th/*pool* :storage-object
                {:id id
                 :size 9
                 :backend "bogus"
                 :metadata (db/tjson {:bucket "file-media-object"
                                      :content-type "text/plain"})
                 :status "valid"})
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (assets/objects-handler cfg {:path-params {:id (str id)}})))
    (t/is (= 1.0 (counter-value metrics ["by-id" "bogus" "file-media-object" "error"])))))

(t/deftest file-thumbnails-handler-emits-thumbnail-route-metric
  ;; Served through the real thumbnail-id path (not the media-id fallback).
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        thumb-storage (create-storage-object! storage "file-object-thumbnail" "thumb data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})]
    (th/db-update! :file-media-object
                   {:thumbnail-id (:id thumb-storage)}
                   {:id (:id media-obj)})
    (let [request  {:path-params {:id (str (:id media-obj))}
                    ::session/profile-id (:id owner)}
          response (assets/file-thumbnails-handler cfg request)]
      (t/is (= 204 (::yres/status response)))
      (t/is (= 1.0 (counter-value metrics ["thumbnail" "fs" "file-object-thumbnail" "served"]))))))

(t/deftest file-thumbnails-handler-fallback-emits-thumbnail-route-metric
  ;; Served through the media-id fallback (no thumbnail-id set).
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        request  {:path-params {:id (str (:id media-obj))}
                  ::session/profile-id (:id owner)}
        response (assets/file-thumbnails-handler cfg request)]
    (t/is (= 204 (::yres/status response)))
    (t/is (= 1.0 (counter-value metrics ["thumbnail" "fs" "file-media-object" "served"])))))

(t/deftest file-thumbnails-handler-missing-storage-emits-not-found-metric
  ;; Media row exists but the storage object is gone: 404 with unknown labels.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        request  {:path-params {:id (str (:id media-obj))}
                  ::session/profile-id (:id owner)}]
    (with-mocks [_mock {:target 'app.storage/get-object
                        :return (fn [_ _] nil)}]
      (let [response (assets/file-thumbnails-handler cfg request)]
        (t/is (= 404 (::yres/status response)))))
    (t/is (= 1.0 (counter-value metrics ["thumbnail" "unknown" "unknown" "not-found"])))))

(t/deftest objects-handler-tempfile-mismatch-emits-unauthorized-metric
  ;; The response stays 404 to avoid leaking existence, but the metric
  ;; records the internal auth outcome.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        owner    (th/create-profile* 1)
        stranger (th/create-profile* 2)
        object   (create-storage-object! storage "tempfile" "temp data" {:profile-id (:id owner)})
        request  {:path-params {:id (str (:id object))}
                  ::session/profile-id (:id stranger)}
        response (assets/objects-handler cfg request)]
    (t/is (= 404 (::yres/status response)))
    (t/is (= 1.0 (counter-value metrics ["by-id" "fs" "tempfile" "unauthorized"])))
    (t/is (= 0.0 (counter-value metrics ["by-id" "fs" "tempfile" "not-found"])))))

(t/deftest handlers-require-metrics
  ;; Metrics is no longer optional: a handler wired without it must fail
  ;; loudly instead of silently dropping the measurement.
  (let [storage   (-> (:app.storage/storage th/*system*)
                      (configure-storage-backend))
        cfg       (dissoc (make-handler-cfg storage) ::mtx/metrics)
        owner     (th/create-profile* 1)
        team      (th/create-team* 1 {:profile-id (:id owner)})
        project   (th/create-project* 1 {:profile-id (:id owner)
                                         :team-id (:id team)})
        file      (th/create-file* 1 {:profile-id (:id owner)
                                      :project-id (:id project)})
        object    (create-storage-object! storage "file-media-object" "file content")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id object)})]
    (t/is (thrown? Throwable
                   (assets/objects-handler
                    cfg {:path-params {:id (str (:id object))}})))
    (t/is (thrown? Throwable
                   (assets/file-objects-handler
                    cfg {:path-params {:id (str (:id media-obj))}
                         ::session/profile-id (:id owner)})))
    (t/is (thrown? Throwable
                   (assets/file-thumbnails-handler
                    cfg {:path-params {:id (str (:id media-obj))}
                         ::session/profile-id (:id owner)})))
    (t/is (thrown? Throwable
                   (assets/objects-handler
                    cfg {:path-params {:id (str (uuid/next))}})))))

(t/deftest malformed-uuid-emits-nothing
  ;; get-id raises before any metric emission point is reached.
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        request  {:path-params {:id "not-a-uuid"}}]
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (assets/objects-handler cfg request)))
    (t/is (= 0.0 (counter-value metrics ["by-id" "fs" "file-media-object" "served"])))
    (t/is (= 0.0 (counter-value metrics ["by-id" "unknown" "unknown" "not-found"])))
    (t/is (= 0.0 (counter-value metrics ["by-id" "unknown" "unknown" "error"])))))

(t/deftest assets-handler-survives-metrics-failure
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        object   (create-storage-object! storage "file-media-object" "file content")
        request  {:path-params {:id (str (:id object))}}]
    (with-mocks [_mock {:target 'app.metrics/run-collector!
                        :throw (ex-info "boom" {})}]
      (let [response (assets/objects-handler cfg request)]
        (t/is (= 204 (::yres/status response)))))))

(t/deftest file-objects-handler-serve-failure-emits-error-and-rethrows
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))
        metrics  (make-metrics)
        cfg      (make-metrics-cfg storage metrics)
        owner    (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})
        media-storage (create-storage-object! storage "file-media-object" "image data")
        media-obj (th/create-file-media-object* {:file-id (:id file)
                                                 :media-id (:id media-storage)})
        request  {:path-params {:id (str (:id media-obj))}
                  ::session/profile-id (:id owner)}]
    (with-mocks [_mock {:target 'app.storage/object->relative-path
                        :throw (ex-info "boom" {})}]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (assets/file-objects-handler cfg request))))
    (t/is (= 1.0 (counter-value metrics ["by-file-media-id" "fs" "file-media-object" "error"])))
    (t/is (= 0.0 (counter-value metrics ["by-file-media-id" "fs" "file-media-object" "served"])))))

(t/deftest result-label-mapping
  (t/are [status expected]
         (= expected (#'app.http.assets/result-label status))
    nil  "error"
    200  "served"
    204  "served"
    307  "served"
    401  "unauthorized"
    403  "unauthorized"
    404  "not-found"
    429  "error"
    500  "error"))
