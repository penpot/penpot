;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.kitchen
  "Kitchen on the backend: which experiments a file requires, kept up to
  date on save, and the checks that keep data of experiments a file
  can't take out of it."
  (:require
   [app.common.exceptions :as ex]
   [app.common.kitchen :as ckit]
   [app.common.kitchen.installed :as installed]
   [app.msgbus :as mbus]))

(defn get-disabled
  "Returns the set of experiment ids the kill switch turns off."
  [_cfg]
  #{})

(defn get-file-active-experiments
  "Returns the active set inside `file`: the experiments the file
  requires plus `client`, the client's active set (a map from id to
  variant). The client's set stands for the user's: a user can turn any
  installed experiment on, so trusting it opens nothing they couldn't."
  [cfg file client]
  (ckit/get-active-experiments installed/experiments
                               {:user (update-vals client (fn [variant] {:variant variant}))
                                :file (:kitchen file)
                                :disabled (get-disabled cfg)}))

(defn update-requirements
  "Returns the file's Kitchen data after a save with `changes`: it
  requires every experiment whose data the changes carry, with the
  variant `variants` (the client's active set) gives it. Raises a
  `:restriction` error when the changes carry data of an experiment the
  file can't take: not installed in this build, disabled, or excluded
  by the file."
  [cfg file changes variants]
  (let [ids (ckit/get-experiment-ids changes)]
    (if (empty? ids)
      (:kitchen file)
      (let [kitchen  (:kitchen file)
            problems (ckit/get-requirement-problems installed/experiments kitchen ids
                                                    (get-disabled cfg))]
        (when (seq problems)
          (ex/raise :type :restriction
                    :code :kitchen-experiment-not-allowed
                    :hint "the changes carry data of experiments the file can't take"
                    :file-id (:id file)
                    :experiments (mapv #(update % :id name) problems)))
        (ckit/add-requirements installed/experiments kitchen ids variants)))))

(defn send-kitchen-change
  "Tells the clients that have the file open that its Kitchen data
  changed, so they reload it with the experiments it now requires."
  [cfg {:keys [id kitchen]} session-id]
  (mbus/pub! (::mbus/msgbus cfg)
             :topic id
             :message {:type :file-kitchen-change
                       :file-id id
                       :session-id session-id
                       :kitchen kitchen}))
