(ns performance-tests.render-wasm.test-helpers
  "Provides fixtures and helpers for renderer benchmark tests."
  (:require
   ["fs" :as fs]
   ["path" :as path]
   [app.common.uuid :as uuid]
   [benches.render-wasm.builder :as builder]))

(defn failure-data
  "Returns the ex-data of the thrown failure, or nil when `f` passes."
  [f]
  (try
    (f)
    nil
    (catch :default cause
      (ex-data cause))))

(defn child-ids
  "Ids listed in the :shapes vector of `id`."
  [snapshot id]
  (get-in snapshot [:objects id :shapes]))

(defn children-of
  "Child shapes of `id` in order."
  [snapshot id]
  (mapv (:objects snapshot) (child-ids snapshot id)))

(defn root-shapes
  "Root children of a scene snapshot in creation order."
  [snapshot]
  (children-of snapshot uuid/zero))

(defn run-scope
  "Runs `f` inside a raw scope and returns the scope state, so tests can
  inspect partial builds without calling finish!."
  [params f]
  (let [state (builder/start params)]
    (binding [builder/*state* state
              builder/*defaults* {}]
      (f))
    state))

(defn selrect
  "Selrect of `shape` as an [x y width height] tuple."
  [shape]
  [(:x (:selrect shape)) (:y (:selrect shape))
   (:width (:selrect shape)) (:height (:selrect shape))])

(defn create-feature-project
  "Creates a frontend directory and a sibling Cargo package with features a
  and b under root. Returns the frontend directory."
  [root]
  (let [frontend (path/join root "frontend")
        renderer (path/join root "render-wasm")]
    (fs/mkdirSync frontend)
    (fs/mkdirSync renderer)
    (fs/writeFileSync (path/join renderer "Cargo.toml")
                      (str "[package]\nname = 'feature-plan-fixture'\nversion = '0.1.0'\nedition = '2021'\n"
                           "[lib]\npath = 'lib.rs'\n[features]\ndefault = []\na = []\nb = ['a']\n"))
    (fs/writeFileSync (path/join renderer "lib.rs") "")
    (fs/writeFileSync (path/join renderer "Cargo.lock")
                      "version = 4\n[[package]]\nname = 'feature-plan-fixture'\nversion = '0.1.0'\n")
    frontend))
