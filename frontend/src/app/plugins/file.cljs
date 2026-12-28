;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.plugins.file
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.validate :as cfv]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.main.data.exports.files :as exports.files]
   [app.main.data.helpers :as dsh]
   [app.main.data.plugins :as dp]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.versions :as dwv]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.plugins.format :as format]
   [app.plugins.page :as page]
   [app.plugins.parser :as parser]
   [app.plugins.register :as r]
   [app.plugins.system-events :as se]
   [app.plugins.user :as user]
   [app.plugins.utils :as u]
   [app.util.http :as http]
   [app.util.object :as obj]
   [beicon.v2.core :as rx]
   [clojure.set :as set]))

(defn file-version-proxy?
  [proxy]
  (obj/type-of? proxy "FileVersionProxy"))

(defn file-version-proxy
  [plugin-id file-id users data]
  (let [data (atom data)]
    (obj/reify {:name "FileVersionProxy"}
      :$plugin {:enumerable false :get (fn [] plugin-id)}
      :$file   {:enumerable false :get (fn [] file-id)}

      :label
      {:get #(:label @data)
       :set
       (fn [value]
         (cond
           (not (r/check-file-permission plugin-id "content:write" file-id))
           (u/not-valid plugin-id :label "Plugin doesn't have 'content:write' permission")

           (or (not (string? value)) (empty? value))
           (u/not-valid plugin-id :label value)

           :else
           (do (swap! data assoc :label value :created-by "user")
               (->> (rp/cmd! :update-file-snapshot {:id (:id @data) :file-id file-id :label value})
                    (rx/take 1)
                    (rx/subs! #(st/emit! (se/event plugin-id "rename-version" :file-id file-id)))))))}

      :createdBy
      {:get
       (fn []
         (when (r/check-permission plugin-id "user:read")
           (when-let [user-data (get users (:profile-id @data))]
             (user/user-proxy plugin-id user-data))))}

      :createdAt
      {:get #(:created-at @data)}

      :isAutosave
      {:get #(= "system" (:created-by @data))}

      :restore
      (fn []
        (js/Promise.
         (fn [resolve reject]
           (cond
             (not (r/check-version-restore-permission plugin-id))
             (u/reject-not-valid reject :restore "Plugin doesn't have 'content:write' permission")

             :else
             (let [version-id (get @data :id)]
               (st/emit!
                (dwv/restore-version-from-plugin file-id version-id resolve reject)
                (se/event plugin-id "restore-version" :file-id file-id)))))))

      :remove
      (fn []
        (js/Promise.
         (fn [resolve reject]
           (cond
             (not (r/check-file-permission plugin-id "content:write" file-id))
             (u/reject-not-valid reject :remove "Plugin doesn't have 'content:write' permission")

             :else
             (let [version-id (:id @data)]
               (->> (rp/cmd! :delete-file-snapshot {:id version-id :file-id file-id})
                    (rx/map (constantly nil))
                    (rx/subs! resolve reject)))))))

      :pin
      (fn []
        (js/Promise.
         (fn [resolve reject]
           (cond
             (not (r/check-file-permission plugin-id "content:write" file-id))
             (u/reject-not-valid reject :pin "Plugin doesn't have 'content:write' permission")

             (not= "system" (:created-by @data))
             (u/reject-not-valid reject :pin "Only auto-saved versions can be pinned")

             :else
             (let [params  {:id      (:id @data)
                            :file-id file-id
                            :label   (ct/format-inst (:created-at @data) :localized-date)}]
               (->> (rx/zip (rp/cmd! :get-team-users {:file-id file-id})
                            (rp/cmd! :update-file-snapshot params))
                    (rx/subs!
                     (fn [[users _]]
                       (let [users (d/index-by :id users)]
                         (st/emit! (se/event plugin-id "pin-version" :file-id file-id))
                         ;; the command answers `true`: the pinned row is the
                         ;; current one with the new label, as a user version
                         (resolve (file-version-proxy plugin-id file-id users
                                                      (assoc @data
                                                             :label (:label params)
                                                             :created-by "user"
                                                             :deleted-at nil)))))
                     reject))))))))))

(defn get-file-features
  "Sorted features of the open file `file-id`: its stored features plus
  the features active in the session. `render-wasm/v1` comes from the
  session alone, so it is present only when the WebGL renderer draws the
  file. Returns nil when `file-id` is not the open file."
  [state file-id]
  (when (= file-id (:current-file-id state))
    (let [file (dsh/lookup-file state file-id)]
      (-> (set (:features file))
          (disj "render-wasm/v1")
          (set/union (:features state))
          (sort)))))

(defn file-proxy? [p]
  (obj/type-of? p "FileProxy"))

(defn file-proxy
  [plugin-id id]

  (obj/reify {:name "FileProxy"}
    :$plugin {:enumerable false :get (fn [] plugin-id)}
    :$id {:enumerable false :get (fn [] id)}

    :id
    {:get #(format/format-id id)}

    :name
    {:get #(-> (u/locate-file id) :name)}

    :revn
    {:get #(-> (u/locate-file id) :revn)}

    :features
    {:get #(some->> (get-file-features @st/state id) (apply array))}

    :pages
    {:this true
     :get #(.getPages ^js %)}

    :getPages
    (fn []
      (let [file (u/locate-file id)]
        (apply array (sequence (map #(page/page-proxy plugin-id id %)) (dm/get-in file [:data :pages])))))

    ;; Run referential-integrity validation on the file and return the errors
    ;; found (an empty array means the file is valid). Each error carries the
    ;; validation `code`, a `hint`, and the offending `shapeId`/`pageId`.
    :validate
    (fn []
      (let [file      (u/locate-file id)
            libraries (refs/select-libraries (:files @st/state) id)]
        (try
          (->> (cfv/validate-file file libraries)
               (map (fn [{:keys [code hint shape-id page-id]}]
                      #js {:code    (name code)
                           :hint    hint
                           :shapeId (some-> shape-id str)
                           :pageId  (some-> page-id str)}))
               (apply array))
          (catch :default cause
            #js [#js {:code "validation-error"
                      :hint (ex-message cause)
                      :shapeId nil
                      :pageId nil}]))))

    ;; Plugin data
    :getPluginData
    (fn [key]
      (cond
        (not (string? key))
        (u/not-valid plugin-id :getPluginData-key key)

        :else
        (let [file (u/locate-file id)]
          (dm/get-in file [:data :plugin-data (keyword "plugin" (str plugin-id)) key]))))

    :setPluginData
    (fn [key value]
      (cond
        (not (u/valid-plugin-data-name? key value))
        (u/not-valid plugin-id :setPluginData-key key)

        (not (or (string? value) (identical? value nil)))
        (u/not-valid plugin-id :setPluginData-value value)

        (not (r/check-file-permission plugin-id "content:write" id))
        (u/not-valid plugin-id :setPluginData "Plugin doesn't have 'content:write' permission")

        :else
        (st/emit! (dp/set-plugin-data id :file (keyword "plugin" (str plugin-id)) key value))))

    :getPluginDataKeys
    (fn []
      (let [file (u/locate-file id)]
        (apply array (keys (dm/get-in file [:data :plugin-data (keyword "plugin" (dm/str plugin-id))])))))

    :getSharedPluginData
    (fn [namespace key]
      (cond
        (not (string? namespace))
        (u/not-valid plugin-id :getSharedPluginData-namespace namespace)

        (not (string? key))
        (u/not-valid plugin-id :getSharedPluginData-key key)

        :else
        (let [file (u/locate-file id)]
          (dm/get-in file [:data :plugin-data (keyword "shared" namespace) key]))))

    :setSharedPluginData
    (fn [namespace key value]
      (cond
        (not (u/valid-plugin-data-name? namespace value))
        (u/not-valid plugin-id :setSharedPluginData-namespace namespace)

        (not (u/valid-plugin-data-name? key value))
        (u/not-valid plugin-id :setSharedPluginData-key key)

        (not (or (string? value) (identical? value nil)))
        (u/not-valid plugin-id :setSharedPluginData-value value)

        (not (r/check-file-permission plugin-id "content:write" id))
        (u/not-valid plugin-id :setSharedPluginData "Plugin doesn't have 'content:write' permission")

        :else
        (st/emit! (dp/set-plugin-data id :file (keyword "shared" namespace) key value))))

    :getSharedPluginDataKeys
    (fn [namespace]
      (cond
        (not (string? namespace))
        (u/not-valid plugin-id :getSharedPluginDataKeys namespace)

        :else
        (let [file (u/locate-file id)]
          (apply array (keys (dm/get-in file [:data :plugin-data (keyword "shared" namespace)]))))))

    :createPage
    (fn []
      (cond
        (not (r/check-permission plugin-id "content:write"))
        (u/not-valid plugin-id :createPage "Plugin doesn't have 'content:write' permission")

        :else
        (let [page-id (uuid/next)]
          (st/emit! (-> (dw/create-page {:page-id page-id :file-id id})
                        (se/add-event plugin-id)))
          (page/page-proxy plugin-id id page-id))))

    :export
    (fn [& args]
      (js/Promise.
       (fn [resolve reject]
         (let [first-arg   (first args)
               options?    (and (some? first-arg) (not (string? first-arg)))
               options     (when options? first-arg)
               raw-format  (if options?
                             (obj/get options "format" "penpot")
                             first-arg)
               raw-type    (if options?
                             (or (obj/get options "exportType")
                                 (obj/get options "libraryExportType"))
                             (second args))
               raw-variant (when options? (obj/get options "variant"))
               type        (or (parser/parse-keyword raw-type) :all)
               ;; Backward compatibility: convert old values to new
               type        (case type
                             :all :include-libraries
                             :merge :merge-libraries
                             :detach :detach-libraries
                             type)
               variant     (when (some? raw-variant)
                             (parser/parse-keyword raw-variant))]
           (cond
             (and (some? raw-format)
                  (not (contains? #{"penpot" "zip"} raw-format)))
             (u/reject-not-valid reject :format (dm/str "Invalid format: " raw-format))

             (not (contains? (set exports.files/valid-types) type))
             (u/reject-not-valid reject :format (dm/str "Invalid type: " type))

             (and (some? variant)
                  (not (contains? exports.files/valid-variants variant)))
             (u/reject-not-valid reject :variant (dm/str "Invalid variant: " variant))

             :else
             (let [file       (u/locate-file id)
                   features   (:features @st/state)
                   team-id    (:current-team-id @st/state)]
               (->> (mw/ask-many!
                     {:cmd :export-files
                      :format :binfile-v3
                      :type type
                      :variant variant
                      :team-id team-id
                      :features features
                      :files [file]})
                    (rx/mapcat
                     (fn [msg]
                       (.log js/console msg)
                       (case (:type msg)
                         :error
                         (rx/throw (ex-info "cannot export file" {:type :export-file}))

                         :progress
                         (rx/empty)

                         :finish
                         (http/send! {:method :get
                                      :uri (:uri msg)
                                      :mode :no-cors
                                      :response-type :buffer}))))
                    (rx/take 1)
                    (rx/map #(js/Uint8Array. (:body %)))
                    (rx/tap #(st/emit! (cond-> (se/event plugin-id "export-binary-files"
                                                         :format :binfile-v3 :type type)
                                         (some? variant) (assoc :variant variant))))
                    ;; A worker error reply completes with no value; a
                    ;; settled promise ignores the late reject.
                    (rx/subs! resolve reject
                              #(reject (ex-info "cannot export file"
                                                {:type :export-file}))))))))))
    :findVersions
    (fn [criteria]
      (let [user (obj/get criteria "createdBy" nil)]
        (js/Promise.
         (fn [resolve reject]
           (cond
             (not (r/check-permission plugin-id "content:read"))
             (u/reject-not-valid reject :findVersions "Plugin doesn't have 'content:read' permission")

             (and (some? user) (not (user/user-proxy? user)))
             (u/reject-not-valid reject :findVersions-user "Created by user is not a valid user object")

             :else
             (->> (rx/zip (rp/cmd! :get-team-users {:file-id id})
                          (rp/cmd! :get-file-snapshots {:file-id id}))
                  (rx/take 1)
                  (rx/subs!
                   (fn [[users snapshots]]
                     (let [users (d/index-by :id users)]
                       (->> snapshots
                            (filter #(or (not (obj/get user "id"))
                                         (= (dm/str (:profile-id %))
                                            (obj/get user "id"))))
                            (map #(file-version-proxy plugin-id id users %))
                            (sequence)
                            (apply array)
                            (resolve))))
                   reject)))))))

    :saveVersion
    (fn [label]
      (let [users-promise
            (js/Promise.
             (fn [resolve reject]
               (->> (rp/cmd! :get-team-users {:file-id id})
                    (rx/subs! resolve reject))))

            create-version-promise
            (js/Promise.
             (fn [resolve reject]
               (cond
                 (not (r/check-file-permission plugin-id "content:write" id))
                 (u/reject-not-valid reject :saveVersion "Plugin doesn't have 'content:write' permission")

                 :else
                 (st/emit!
                  (dwv/create-version-from-plugins id label #(r/check-writable id) resolve reject)
                  (se/event plugin-id "create-version" :file-id id)))))]
        (-> (js/Promise.all #js [users-promise create-version-promise])
            (.then
             (fn [[users data]]
               (let [users (d/index-by :id users)]
                 (file-version-proxy plugin-id id users data)))))))))
