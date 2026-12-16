;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-linked-screen
  "Isolated comparison with fragmented consumers and libraries."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.files.helpers :as cfh]
   [app.common.types.objects-map :as omap]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.rpc.commands.teams :as teams]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [save-validation-encoding :as encoding]
   [save-validation-experiment :as exp]
   [save-validation-extended :as ext]
   [save-validation-extended-screen :as screen]))

(def ^:private fixture-sha
  "087b4ca39dcda048a70f907a85bcaaa87b34c69527f2726e220134c109f1bc38")

(defn import-bundle
  [{:keys [id default-project-id]} input]
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :feature-fdata-objects-map)]
    (let [team (teams/get-team th/*system* :profile-id id :project-id default-project-id)
          cfg  (bfc/import-cfg th/*system* {:team team :profile-id id :project-id default-project-id
                                            :input input})]
      (set (:file-ids (v3/import-files! cfg))))))

(defn inspect-file
  "Read the stored representation before any save or read-time migration.
  Keep only counts, not the warmed pointers or the decoded file."
  [id]
  (fdata/with-pointers th/*system*
    (let [{:keys [data features]} (bfc/get-file th/*system* id :migrate? false)
          pages                   (:pages-index data)
          components              (:components data)
          owned?                  #(and (pmap/pointer-map? %) (= id (:file-id (meta %))))]
      (when-not (and (every? features ["fdata/pointer-map" "fdata/objects-map"])
                     (seq pages)
                     (every? owned? (vals pages))
                     (or (nil? components) (owned? components))
                     (every? #(omap/objects-map? (:objects %)) (vals pages)))
        (throw (ex-info "Expected fragmented pages, components and objects maps" {})))
      {:id id :pages (update-vals pages #(count (:objects %))) :components (count components)})))

(defn get-edit
  [page objects]
  (let [target (->> (cfh/get-children-ids objects uuid/zero)
                    (map #(get objects %))
                    (filter #(and (= :frame (:type %))
                                  (not= 0.376 (:opacity %))
                                  (empty? (cfh/collect-shape-media-refs %))
                                  (#'ext/plain-path? objects (:id %))))
                    first)]
    (when-not target
      (throw (ex-info "Missing ordinary opacity target" {})))
    (#'screen/get-edit page objects target #(assoc % :opacity 0.376))))

(defn- run-linked
  [writer profile ids mode]
  (let [layouts (mapv inspect-file ids)
        targets (for [{:keys [id pages]} layouts [page size] pages :when (= 18476 size)] [id page])
        links   (bfc/get-files-rels th/*system* ids)]
    (when-not (and (= 7 (count layouts)) (= 20 (count links)) (= 1 (count targets)))
      (throw (ex-info "Unexpected linked fixture" {})))
    (fdata/with-pointers th/*system*
      (let [[id page] (first targets)
            file      (bfc/get-file th/*system* id :migrate? false)
            objects   (get-in file [:data :pages-index page :objects])
            libs      (db/run! th/*system* #(bfc/get-resolved-file-libraries % file))
            foreign   (into #{} (comp (keep :component-file) (remove #{id})) (vals objects))
            edit      (get-edit page objects)
            head      (assoc (select-keys file [:id :revn :vern]) :profile-id (:id profile))]
        (when-not (and (= 4 (count libs)) (= 2 (count foreign)) (every? #(contains? libs %) foreign))
          (throw (ex-info "Unexpected target or resolved libraries" {})))
        (#'screen/run-case writer head page
                           {:page :linked :scope mode :new true :files (count layouts)
                            :pages (reduce + (map #(count (:pages %)) layouts))
                            :component-maps (count (filter #(pos? (:components %)) layouts))}
                           [:opacity edit])))))

(defn -main
  [path out mode]
  (let [input (io/file path)]
    (when-not (and (or (#{"scope" "scope-verify" "fragment-replay"} mode) (encoding/modes mode))
                   (= fixture-sha (#'exp/digest input)) (.mkdir (io/file out)))
      (throw (ex-info "Fixture mismatch or output directory unavailable" {})))
    (exp/with-system
      (fn []
        (let [profile (th/create-profile* 1)
              ids     (binding [cf/config (assoc cf/config :binfile-import-max-text-total-size (* 540 1024 1024))]
                        (import-bundle profile input))]
          (with-open [writer (io/writer (io/file out "samples.edn"))]
            (run-linked writer profile ids mode)))))))
