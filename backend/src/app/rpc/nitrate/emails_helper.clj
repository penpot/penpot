;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.nitrate.emails-helper
  "Helpers for organization SSO notification emails triggered by Nitrate integration."
  (:require
   [app.common.data :as d]
   [app.config :as cf]
   [app.db :as db]
   [app.email :as eml]
   [app.nitrate :as nitrate]
   [app.rpc.commands.teams :as teams]
   [app.rpc.nitrate.organization-helper :as neh]
   [cuerdas.core :as str]))

(def ^:private sql:get-profile-emails-by-ids
  "SELECT email
     FROM profile
    WHERE id = ANY(?)
      AND deleted_at IS NULL")

(def ^:private sql:get-profiles-by-emails
  "SELECT id, email, is_muted
     FROM profile
    WHERE email = ANY(?)
      AND deleted_at IS NULL")

(defn- organization-sso-active?
  "Return whether SSO is enabled for the organization."
  [cfg organization-id]
  (when (contains? cf/flags :admin-console)
    (true? (:active (nitrate/call cfg :get-organization-sso {:organization-id organization-id})))))

(def ^:private xf:map-email (map :email))

(defn- recipients-by-emails
  "Build `{:email :profile}` maps for a deduplicated email list."
  [conn emails]
  (let [profiles (if (seq emails)
                   (let [emails-array (db/create-array conn "text" emails)]
                     (db/exec! conn [sql:get-profiles-by-emails emails-array]))
                   [])
        profile-by-email (d/index-by (comp str/lower :email) profiles)]
    (map (fn [email]
           (let [profile (get profile-by-email (str/lower email))]
             {:email email
              :profile profile}))
         emails)))

(defn- send-organization-setup-sso-email!
  "Send the organization SSO setup email to a single recipient, when allowed."
  [{:keys [::db/conn] :as cfg} organization-name {:keys [email profile]}]
  (when (or (nil? profile)
            (eml/allow-send-emails? conn profile))
    (eml/send-template cfg {::eml/reuse-conn true
                            ::eml/template "organization-setup-sso"
                            :public-uri (cf/get :public-uri)
                            :to email
                            :organization-name organization-name})))

(defn- get-organization-sso-notify-recipients
  "Unique organization members and pending organization/team invitees for SSO activation emails."
  [conn cfg organization-id organization-summary]
  (let [member-ids    (nitrate/call cfg :get-organization-members {:organization-id organization-id})
        team-ids      (neh/get-organization-team-ids organization-summary)
        member-emails (if (seq member-ids)
                        (let [ids-array (db/create-array conn "uuid" member-ids)]
                          (into #{} (map :email (db/exec! conn [sql:get-profile-emails-by-ids ids-array]))))
                        #{})
        invite-emails (into #{} (map :email
                                     (neh/get-organization-invitations conn organization-id team-ids)))
        emails        (into #{} (concat member-emails invite-emails))]
    (recipients-by-emails conn emails)))

(defn- get-team-sso-notify-recipients
  "Team members who are not in `organization-member-ids`, plus pending team invitations."
  [conn team-id organization-member-ids]
  (let [team-members (->> (teams/get-team-members conn team-id)
                          (remove #(contains? organization-member-ids (:id %))))
        invitations  (neh/get-team-invitation-emails conn team-id)]
    (->> (sequence xf:map-email (concat team-members invitations))
         (recipients-by-emails conn))))

(defn- get-sso-exception-filter
  "Return a predicate that is true for a `{:email :profile}` recipient on the
  organization's SSO exceptions list: a listed member by profile id, or a
  listed pending invitee by email. They skip SSO, so the SSO email does not
  concern them."
  [cfg organization-id]
  (let [exceptions  (nitrate/call cfg :get-organization-sso-exceptions {:organization-id organization-id})
        profile-ids (set (:profile-ids exceptions))
        emails      (into #{} (map str/lower) (:emails exceptions))]
    (fn [{:keys [email profile]}]
      (or (contains? profile-ids (:id profile))
          (contains? emails (str/lower email))))))

(defn- send-organization-setup-sso-emails-to
  "Send the organization SSO email to the recipients `get-recipients` returns
  for a database connection, leaving out those `skip?` matches."
  [cfg organization-id get-recipients skip?]
  (let [organization-summary (nitrate/call cfg :get-organization-summary {:organization-id organization-id})]
    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as cfg}]
                  (doseq [recipient (get-recipients conn organization-summary)
                          :when (not (skip? recipient))]
                    (send-organization-setup-sso-email! cfg (:name organization-summary) recipient))))))

(defn send-organization-setup-sso-emails!
  "Notify all organization members and pending organization/team invitees that SSO is active,
  except the people on the organization's SSO exceptions list."
  [cfg organization-id]
  (send-organization-setup-sso-emails-to
   cfg organization-id
   (fn [conn organization-summary]
     (get-organization-sso-notify-recipients conn cfg organization-id organization-summary))
   (get-sso-exception-filter cfg organization-id)))

(defn send-organization-setup-sso-emails-for-team!
  "Notify team members who are not in `organization-member-ids-before` and pending team invitees,
  except the people on the organization's SSO exceptions list."
  [cfg organization-id team-id organization-member-ids-before]
  (when (organization-sso-active? cfg organization-id)
    (send-organization-setup-sso-emails-to
     cfg organization-id
     (fn [conn _]
       (get-team-sso-notify-recipients conn team-id organization-member-ids-before))
     (get-sso-exception-filter cfg organization-id))))

(defn send-organization-setup-sso-email-to-person
  "Notify one person that the organization uses SSO. Used when they leave the
  organization's SSO exceptions list, because SSO starts to apply to them then.
  Does nothing when the organization has no active SSO."
  [cfg organization-id email]
  (when (organization-sso-active? cfg organization-id)
    (send-organization-setup-sso-emails-to
     cfg organization-id
     (fn [conn _] (recipients-by-emails conn [email]))
     (constantly false))))
