(ns asset-release)

(defn validate-environment
  [env]
  (when-not (= "true" (get env "PENPOT_VERSIONED_ASSETS"))
    (throw (ex-info "Release requires PENPOT_VERSIONED_ASSETS=true" {})))
  (let [id (get env "VERSION_TAG")]
    (when-not (and (string? id)
                   (not= "worker" id)
                   (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" id))
      (throw (ex-info "Release requires a safe VERSION_TAG" {})))
    (let [root (str "resources/public/js/" id)
          expected {"PENPOT_MAIN_OUTPUT_DIR" root
                    "PENPOT_WORKER_OUTPUT_DIR" (str root "/worker")
                    "PENPOT_WORKER_ASSET_PATH" (str "/js/" id "/worker")}]
      (doseq [[key value] expected]
        (when-not (= value (get env key))
          (throw (ex-info (str "Release requires " key "=" value) {:variable key}))))))
  nil)

(defn get-environment
  []
  (System/getenv))

(defn validate-build-state
  [state env]
  (let [build-id (:build-id state)
        options  (:build-options state)
        defines  (get-in state [:compiler-options :closure-defines])
        output   (case build-id
                   :main (get env "PENPOT_MAIN_OUTPUT_DIR")
                   :worker (get env "PENPOT_WORKER_OUTPUT_DIR")
                   (throw (ex-info "Unexpected release build" {:build-id build-id})))]
    (when-not (= (java.io.File. output) (:output-dir options))
      (throw (ex-info "Release output-dir does not match the build identifier" {:build-id build-id})))
    (when (and (= :worker build-id)
               (not= (get env "PENPOT_WORKER_ASSET_PATH") (:asset-path options)))
      (throw (ex-info "Release worker asset-path does not match the build identifier" {})))
    (when-not (= true (get defines 'app.config/versioned-assets))
      (throw (ex-info "Release requires app.config/versioned-assets=true" {})))
    (when (and (= :main build-id)
               (not= (get env "VERSION_TAG") (get defines 'app.config/compiled-version-tag)))
      (throw (ex-info "Release compiled-version-tag does not match VERSION_TAG" {})))))

(defn validate-release
  {:shadow.build/stage :configure}
  [state]
  (let [env (get-environment)]
    (validate-environment env)
    (validate-build-state state env)
    state))
