;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.router-test
  (:require
   [app.common.uri :as u]
   [app.config :as cf]
   [app.main.router :as rt]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]))

(def ^:private test-routes
  #{:auth-login :auth-register :dashboard-recent :viewer :workspace})

(t/deftest resolve-target-screen-wins-over-forwarded-params
  ;; Screens forward the current query params when navigating (e.g.
  ;; login passes its params to the register link); the stale screen
  ;; they carry must never override the destination.
  (t/is (= "?screen=auth-register&foo=1"
           (rt/resolve test-routes :auth-register {:screen "auth-login"
                                                   :foo "1"}))))

(t/deftest resolve-builds-screen-token
  (t/is (= "?screen=dashboard-recent&team-id=team-1"
           (rt/resolve test-routes :dashboard-recent {:team-id "team-1"})))
  (t/is (= "?screen=auth-login"
           (rt/resolve test-routes :auth-login)))
  (t/is (nil? (rt/resolve test-routes :unknown-screen {:team-id "team-1"}))))

(t/deftest resolve-uri-builds-absolute-url
  (let [uri (rt/resolve-uri test-routes :workspace {:file-id "file-1"})]
    (t/is (string? uri))
    (t/is (re-find #"\?screen=workspace&file-id=file-1$" uri))))

(t/deftest resolve-leads-with-section
  (let [token (rt/resolve test-routes :viewer {:screen "dashboard-recent"
                                               :file-id "file-1"
                                               :page-id "page-1"
                                               :section "interactions"})]
    (t/is (not (str/includes? token "&sect")))
    (t/is (str/starts-with? token "?section=interactions&screen=viewer&"))
    (t/is (= {:screen "viewer"
              :file-id "file-1"
              :page-id "page-1"
              :section "interactions"}
             (u/query-string->map (subs token 1))))))

(t/deftest resolve-encodes-section
  (let [token (rt/resolve test-routes :viewer {:section "in teractions"
                                               :file-id "file-1"})]
    (t/is (not (str/includes? token " ")))
    (t/is (str/starts-with? token "?section=in+teractions&"))
    (t/is (= "in teractions"
             (:section (u/query-string->map (subs token 1)))))))

(t/deftest match-resolves-screen-token
  (let [match (rt/match test-routes "?screen=workspace&team-id=team-1&file-id=file-1")]
    (t/is (= :workspace (get-in match [:data :name])))
    (t/is (= "team-1" (get-in match [:params :query :team-id])))
    (t/is (= "file-1" (get-in match [:query-params :file-id])))
    (t/is (= {} (get-in match [:params :path])))))

(t/deftest match-rejects-missing-or-unknown-screen
  (t/is (nil? (rt/match test-routes "")))
  (t/is (nil? (rt/match test-routes "?team-id=team-1")))
  (t/is (nil? (rt/match test-routes "?screen=nope&team-id=team-1"))))

(t/deftest token->query-string-drops-the-separator
  ;; The history token is `location.search`, so it carries the `?` that
  ;; separates it from the path; a query string does not carry it.
  (t/is (= "screen=workspace&team-id=t1"
           (rt/token->query-string "?screen=workspace&team-id=t1")))
  (t/is (= "" (rt/token->query-string "?")))
  ;; A value already without separator is not touched: no double strip.
  (t/is (= "screen=workspace" (rt/token->query-string "screen=workspace")))
  (t/is (= "" (rt/token->query-string "")))
  (t/is (= "" (rt/token->query-string nil))))

(t/deftest token->url-joins-the-token-to-the-public-uri
  (let [base (str cf/public-uri)]
    (t/is (= (str base "?screen=workspace")
             (rt/token->url "?screen=workspace")))
    (t/is (= (str base "?screen=workspace")
             (rt/token->url "screen=workspace")))
    (t/is (= base (rt/token->url "")))
    (t/is (= base (rt/token->url nil)))))

(t/deftest get-current-query-string-comes-from-the-current-token
  (with-redefs [rt/get-current-token (constantly "?screen=workspace&team-id=t1")]
    (t/is (= "screen=workspace&team-id=t1"
             (rt/get-current-query-string)))))
