;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.storage.font-files
  (:require
   ["fs" :as fs]
   ["node:crypto" :as crypto]
   ["path" :as path]
   [benches.render-wasm.errors :as errors :refer [attempt]]
   [benches.render-wasm.font-fixtures :as fixtures]
   [clojure.string :as str]))

(defn- get-entry-names
  "Returns the set of filenames in directory."
  [directory]
  (try
    (set (array-seq (fs/readdirSync directory)))
    (catch :default cause
      (if (contains? #{"ENOENT" "ENOTDIR"} (.-code cause))
        #{}
        (throw cause)))))

(defn- get-source
  "Find `file` in `directories`, in order"
  [directories entries file]
  (when-not (fixtures/filename? file)
    (throw (ex-info "invalid font fixture filename" {:type ::invalid-filename :path file})))
  (or (some (fn [directory]
              (when (contains? (entries directory) file)
                (let [source (path/join directory file)]
                  (when (and (fs/existsSync source) (.isFile ^js (fs/statSync source)))
                    source))))
            directories)
      (throw (ex-info (str "font fixture " (pr-str file) " was not found in "
                           (str/join ", " directories))
                      {:type ::missing-fixture :path file :directories directories}))))

(defn get-assets
  "Reads one copy of each declared font fixture.
  Searches the frontend fonts directory, then the supplied directories in order."
  [root font-dirs definitions]
  (let [built-in    (path/resolve root "resources" "fonts")
        directories (into [built-in] (map #(path/resolve %)) font-dirs)
        entries     (memoize get-entry-names)
        filenames   (into (sorted-set) (mapcat fixtures/get-filenames) definitions)]
    (reduce (fn [assets file]
              (assoc-in assets [:fonts file]
                        (fs/readFileSync (get-source directories entries file))))
            {:fonts {}}
            filenames)))

(defn- sha-256
  [bytes]
  (-> (crypto/createHash "sha256") (.update bytes) (.digest "hex")))

(defn check-digest
  "Checks that the copied font file matches its recorded SHA-256 digest."
  [file expected]
  (let [actual (sha-256 (fs/readFileSync file))]
    (when-not (= expected actual)
      (throw (ex-info (str "font fixture digest does not match: " (path/basename file))
                      {:type ::digest-mismatch :path file :expected expected :actual actual})))))

(defn get-provenance
  "Returns SHA-256 digests of the resolved fonts."
  [{:keys [fonts]}]
  {:font-digests (update-vals fonts sha-256)})

(defn write-assets
  "Writes assets to a new fonts directory and returns the result of publish.
  If writing or publication fails, removes the files acquired by this operation."
  [dir {:keys [fonts]} publish]
  (when-not (every? fixtures/filename? (keys fonts))
    (throw (ex-info "invalid font asset filename" {:type ::invalid-filename})))
  (let [font-dir (path/join dir "fonts")
        acquired (volatile! [])]
    (fs/mkdirSync font-dir)
    (try
      (doseq [[file bytes] fonts]
        (let [output (path/join font-dir file)
              handle (fs/openSync output "wx")]
          (vswap! acquired conj output)
          (try
            (fs/writeFileSync handle bytes)
            (finally
              (fs/closeSync handle)))))
      (publish)
      (catch :default cause
        (throw
         (errors/combine
          (into [{:error (errors/as-failure cause)}]
                (map (fn [file]
                       {:operation :remove-font-copy :path file
                        :error (attempt :catch-fatal (fs/unlinkSync file) nil)}))
                @acquired)))))))

(defn get-output-paths
  "Returns paths to the build's recorded font fixtures."
  [dir {:keys [font-digests]}]
  (map #(path/join dir "fonts" %) (keys font-digests)))
