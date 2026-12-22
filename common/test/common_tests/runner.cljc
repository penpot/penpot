;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.runner
  (:require
   #?(:clj [common-tests.fressian-test])
   #?(:cljs ["node:fs" :as fs])
   #?(:cljs [app.common.logging :as l])
   #?(:cljs [clojure.string :as str])
   #?(:cljs [clojure.tools.cli :refer [parse-opts]])
   #?(:cljs [common-tests.fonts-test])
   #?(:cljs [common-tests.geom-modifiers-layout-test])
   #?(:cljs [common-tests.render-wasm.modifiers-test])
   #?(:cljs [goog.object :as gobj])
   [clojure.test :as t]
   [common-tests.attrs-test]
   [common-tests.buffer-test]
   [common-tests.colors-test]
   [common-tests.data-macros-test]
   [common-tests.data-test]
   [common-tests.data.object-diff-test]
   [common-tests.exceptions-test]
   [common-tests.features-test]
   [common-tests.files-builder-test]
   [common-tests.files-change-properties-test]
   [common-tests.files-changes-json-test]
   [common-tests.files-changes-test]
   [common-tests.files-migration-catalog-test]
   [common-tests.files-migrations-0023-test]
   [common-tests.files-migrations-0025-test]
   [common-tests.files-migrations-0026-test]
   [common-tests.files-migrations-0033-test]
   [common-tests.files-migrations-0034-test]
   [common-tests.files-migrations-0035-test]
   [common-tests.files-migrations-0036-test]
   [common-tests.files-migrations-0037-test]
   [common-tests.files-migrations-0038-test]
   [common-tests.files-migrations-0039-test]
   [common-tests.files-migrations-0040-test]
   [common-tests.files-migrations-0041-test]
   [common-tests.files-migrations-0043-test]
   [common-tests.files-migrations-0048-test]
   [common-tests.files-migrations-early-objects-test]
   [common-tests.files-migrations-legacy-catalog-test]
   [common-tests.files-migrations-middle-replay-test]
   [common-tests.files-migrations-named-catalog-test]
   [common-tests.files-migrations-test]
   [common-tests.files-page-chunks-test]
   [common-tests.files-revision-replay-test]
   [common-tests.files-shape-compact-test]
   [common-tests.files.changes-builder-test]
   [common-tests.files.comp-processors-test]
   [common-tests.files.convert-component-overrides-test]
   [common-tests.files.convert-swap-slots-test]
   [common-tests.files.convert-text-overrides-test]
   [common-tests.files.helpers-test]
   [common-tests.files.indices-test]
   [common-tests.files.page-diff-test]
   [common-tests.files.repair-components-test]
   [common-tests.files.repair-test]
   [common-tests.files.shapes-builder-test]
   [common-tests.files.tokens-test]
   [common-tests.files.validate-test]
   [common-tests.files.variant-test]
   [common-tests.flags-test]
   [common-tests.geom-align-test]
   [common-tests.geom-bounds-layout-nil-test]
   [common-tests.geom-bounds-map-test]
   [common-tests.geom-flex-layout-reflow-test]
   [common-tests.geom-flex-layout-test]
   [common-tests.geom-grid-layout-test]
   [common-tests.geom-grid-test]
   [common-tests.geom-image-bounds-resize-test]
   [common-tests.geom-image-crop-test]
   [common-tests.geom-line-test]
   [common-tests.geom-modif-tree-test]
   [common-tests.geom-modifiers-test]
   [common-tests.geom-point-test]
   [common-tests.geom-proportions-test]
   [common-tests.geom-rect-test]
   [common-tests.geom-shapes-common-test]
   [common-tests.geom-shapes-constraints-test]
   [common-tests.geom-shapes-corners-test]
   [common-tests.geom-shapes-effects-test]
   [common-tests.geom-shapes-intersect-test]
   [common-tests.geom-shapes-strokes-test]
   [common-tests.geom-shapes-test]
   [common-tests.geom-shapes-text-test]
   [common-tests.geom-shapes-tree-seq-test]
   [common-tests.geom-snap-test]
   [common-tests.geom-test]
   [common-tests.helpers-test]
   [common-tests.logging-test]
   [common-tests.logic.chained-propagation-test]
   [common-tests.logic.collapsed-layout-test]
   [common-tests.logic.comp-creation-test]
   [common-tests.logic.comp-detach-with-nested-test]
   [common-tests.logic.comp-expected-geometry-test]
   [common-tests.logic.comp-flex-interactions-test]
   [common-tests.logic.comp-main-edit-breaks-copy-slots-test]
   [common-tests.logic.comp-move-swapped-copies-test]
   [common-tests.logic.comp-remote-synced-test]
   [common-tests.logic.comp-reset-test]
   [common-tests.logic.comp-sync-layout-items-test]
   [common-tests.logic.comp-sync-test]
   [common-tests.logic.comp-touched-test]
   [common-tests.logic.composable-gen-test]
   [common-tests.logic.composable-oracle-test]
   [common-tests.logic.composable-runner-test]
   [common-tests.logic.composable-sync-test]
   [common-tests.logic.copying-and-duplicating-test]
   [common-tests.logic.duplicated-pages-test]
   [common-tests.logic.flip-override-test]
   [common-tests.logic.large-sync-undo-test]
   [common-tests.logic.library-asset-sync-test]
   [common-tests.logic.main-structure-propagation-test]
   [common-tests.logic.move-shapes-test]
   [common-tests.logic.multiple-nesting-levels-test]
   [common-tests.logic.override-scan-test]
   [common-tests.logic.placement-test]
   [common-tests.logic.relocate-invalid-move-test]
   [common-tests.logic.source-gen-test]
   [common-tests.logic.swap-and-reset-test]
   [common-tests.logic.swap-as-override-test]
   [common-tests.logic.swap-group-test]
   [common-tests.logic.swap-in-main-test]
   [common-tests.logic.swap-keeps-id-test]
   [common-tests.logic.swap-missing-library-test]
   [common-tests.logic.text-editor-output-test]
   [common-tests.logic.text-notation-test]
   [common-tests.logic.text-override-operations-test]
   [common-tests.logic.text-override-rule-test]
   [common-tests.logic.text-override-switch-test]
   [common-tests.logic.text-override-sync-test]
   [common-tests.logic.text-sync-test]
   [common-tests.logic.text-touched-test]
   [common-tests.logic.token-apply-test]
   [common-tests.logic.token-rename-test]
   [common-tests.logic.token-test]
   [common-tests.logic.token-values-test]
   [common-tests.logic.tokens-propagation-test]
   [common-tests.logic.variant-properties-test]
   [common-tests.logic.variants-paste-test]
   [common-tests.logic.variants-reparent-test]
   [common-tests.logic.variants-switch-target-test]
   [common-tests.logic.variants-switch-test]
   [common-tests.logic.variants-test]
   [common-tests.math-test]
   [common-tests.media-test]
   [common-tests.path-names-test]
   [common-tests.path-names-tree-test]
   [common-tests.record-test]
   [common-tests.schema-check-test]
   [common-tests.schema-test]
   [common-tests.spec-test]
   [common-tests.svg-path-test]
   [common-tests.svg-test]
   [common-tests.text-test]
   [common-tests.thumbnails-test]
   [common-tests.time-test]
   [common-tests.token-test]
   [common-tests.transit-test]
   [common-tests.types-shape-tree-test]
   [common-tests.types.absorb-assets-test]
   [common-tests.types.color-test]
   [common-tests.types.components-test]
   [common-tests.types.container-test]
   [common-tests.types.file-load-component-objects-test]
   [common-tests.types.file-test]
   [common-tests.types.file.revision-test]
   [common-tests.types.fill-test]
   [common-tests.types.font-test]
   [common-tests.types.modifiers-test]
   [common-tests.types.objects-map-test]
   [common-tests.types.organization-test]
   [common-tests.types.page-test]
   [common-tests.types.path-data-test]
   [common-tests.types.plugins-test]
   [common-tests.types.shape-decode-encode-test]
   [common-tests.types.shape-interactions-test]
   [common-tests.types.shape-layout-test]
   [common-tests.types.shape-test]
   [common-tests.types.stroke-test]
   [common-tests.types.team-test]
   [common-tests.types.text-letters-test]
   [common-tests.types.text-test]
   [common-tests.types.token-test]
   [common-tests.types.tokens-lib-test]
   [common-tests.types.tokens-migrations-test]
   [common-tests.types.tokens-status-test]
   [common-tests.types.variant-test]
   [common-tests.undo-stack-test]
   [common-tests.uri-test]
   [common-tests.uuid-test]
   [common-tests.variant-test]))

(def test-namespaces
  [#?(:cljs 'common-tests.runner)
   #?(:clj 'common-tests.fressian-test)
   'common-tests.attrs-test
   'common-tests.buffer-test
   'common-tests.colors-test
   'common-tests.data-macros-test
   'common-tests.data-test
   'common-tests.data.object-diff-test
   'common-tests.exceptions-test
   'common-tests.features-test
   'common-tests.files-builder-test
   #?(:cljs 'common-tests.fonts-test)
   #?(:cljs 'common-tests.render-wasm.modifiers-test)
   'common-tests.files-change-properties-test
   'common-tests.files-changes-json-test
   #?(:cljs 'common-tests.geom-modifiers-layout-test)
   'common-tests.files-changes-test
   'common-tests.files-migrations-0023-test
   'common-tests.files-migrations-0025-test
   'common-tests.files-migrations-0026-test
   'common-tests.files-migrations-0033-test
   'common-tests.files-migrations-0034-test
   'common-tests.files-migrations-0035-test
   'common-tests.files-migrations-0036-test
   'common-tests.files-migrations-0037-test
   'common-tests.files-migrations-0038-test
   'common-tests.files-migrations-0039-test
   'common-tests.files-migrations-0040-test
   'common-tests.files-migrations-0041-test
   'common-tests.files-migration-catalog-test
   'common-tests.files-migrations-early-objects-test
   'common-tests.files-migrations-legacy-catalog-test
   'common-tests.files-migrations-middle-replay-test
   'common-tests.files-migrations-named-catalog-test
   'common-tests.files-migrations-0043-test
   'common-tests.files-migrations-0048-test
   'common-tests.files-migrations-test
   'common-tests.files-revision-replay-test
   'common-tests.files.changes-builder-test
   'common-tests.files.comp-processors-test
   'common-tests.files.convert-component-overrides-test
   'common-tests.files.convert-swap-slots-test
   'common-tests.files.convert-text-overrides-test
   'common-tests.files.helpers-test
   'common-tests.files.indices-test
   'common-tests.files-page-chunks-test
   'common-tests.files-shape-compact-test
   'common-tests.files.page-diff-test
   'common-tests.files.repair-components-test
   'common-tests.files.repair-test
   'common-tests.files.shapes-builder-test
   'common-tests.files.tokens-test
   'common-tests.files.validate-test
   'common-tests.files.variant-test
   'common-tests.flags-test
   'common-tests.geom-align-test
   'common-tests.geom-bounds-layout-nil-test
   'common-tests.geom-bounds-map-test
   'common-tests.geom-flex-layout-test
   'common-tests.geom-flex-layout-reflow-test
   'common-tests.geom-grid-layout-test
   'common-tests.geom-grid-test
   'common-tests.geom-image-bounds-resize-test
   'common-tests.geom-image-crop-test
   'common-tests.geom-line-test
   'common-tests.geom-modif-tree-test
   'common-tests.geom-modifiers-test
   'common-tests.geom-point-test
   'common-tests.geom-proportions-test
   'common-tests.geom-rect-test
   'common-tests.geom-shapes-common-test
   'common-tests.geom-shapes-constraints-test
   'common-tests.geom-shapes-corners-test
   'common-tests.geom-shapes-effects-test
   'common-tests.geom-shapes-intersect-test
   'common-tests.geom-shapes-strokes-test
   'common-tests.geom-shapes-test
   'common-tests.geom-shapes-text-test
   'common-tests.geom-shapes-tree-seq-test
   'common-tests.geom-snap-test
   'common-tests.geom-test
   'common-tests.helpers-test
   'common-tests.logging-test
   'common-tests.logic.chained-propagation-test
   'common-tests.logic.collapsed-layout-test
   'common-tests.logic.comp-creation-test
   'common-tests.logic.comp-detach-with-nested-test
   'common-tests.logic.comp-expected-geometry-test
   'common-tests.logic.comp-flex-interactions-test
   'common-tests.logic.comp-main-edit-breaks-copy-slots-test
   'common-tests.logic.comp-move-swapped-copies-test
   'common-tests.logic.comp-remote-synced-test
   'common-tests.logic.comp-reset-test
   'common-tests.logic.comp-sync-layout-items-test
   'common-tests.logic.comp-sync-test
   'common-tests.logic.comp-touched-test
   'common-tests.logic.composable-gen-test
   'common-tests.logic.composable-oracle-test
   'common-tests.logic.composable-runner-test
   'common-tests.logic.composable-sync-test
   'common-tests.logic.copying-and-duplicating-test
   'common-tests.logic.duplicated-pages-test
   'common-tests.logic.flip-override-test
   'common-tests.logic.large-sync-undo-test
   'common-tests.logic.library-asset-sync-test
   'common-tests.logic.main-structure-propagation-test
   'common-tests.logic.move-shapes-test
   'common-tests.logic.multiple-nesting-levels-test
   'common-tests.logic.override-scan-test
   'common-tests.logic.placement-test
   'common-tests.logic.relocate-invalid-move-test
   'common-tests.logic.source-gen-test
   'common-tests.logic.swap-and-reset-test
   'common-tests.logic.swap-as-override-test
   'common-tests.logic.swap-group-test
   'common-tests.logic.swap-in-main-test
   'common-tests.logic.swap-keeps-id-test
   'common-tests.logic.swap-missing-library-test
   'common-tests.logic.text-editor-output-test
   'common-tests.logic.text-notation-test
   'common-tests.logic.text-override-operations-test
   'common-tests.logic.text-override-rule-test
   'common-tests.logic.text-override-switch-test
   'common-tests.logic.text-override-sync-test
   'common-tests.logic.text-sync-test
   'common-tests.logic.text-touched-test
   'common-tests.logic.token-apply-test
   'common-tests.logic.token-rename-test
   'common-tests.logic.token-test
   'common-tests.logic.token-values-test
   'common-tests.logic.tokens-propagation-test
   'common-tests.logic.variants-paste-test
   'common-tests.logic.variants-reparent-test
   'common-tests.logic.variant-properties-test
   'common-tests.logic.variants-switch-target-test
   'common-tests.logic.variants-switch-test
   'common-tests.logic.variants-test
   'common-tests.math-test
   'common-tests.types.variant-test
   'common-tests.media-test
   'common-tests.path-names-test
   'common-tests.path-names-tree-test
   'common-tests.record-test
   'common-tests.schema-test
   'common-tests.schema-check-test
   'common-tests.spec-test
   'common-tests.svg-path-test
   'common-tests.svg-test
   'common-tests.text-test
   'common-tests.thumbnails-test
   'common-tests.time-test
   'common-tests.token-test
   'common-tests.transit-test
   'common-tests.types-shape-tree-test
   'common-tests.types.absorb-assets-test
   'common-tests.types.color-test
   'common-tests.types.components-test
   'common-tests.types.container-test
   'common-tests.types.file-load-component-objects-test
   'common-tests.types.file-test
   'common-tests.types.file.revision-test
   'common-tests.types.fill-test
   'common-tests.types.font-test
   'common-tests.types.modifiers-test
   'common-tests.types.objects-map-test
   'common-tests.types.organization-test
   'common-tests.types.page-test
   'common-tests.types.path-data-test
   'common-tests.types.plugins-test
   'common-tests.types.shape-decode-encode-test
   'common-tests.types.shape-interactions-test
   'common-tests.types.shape-layout-test
   'common-tests.types.shape-test
   'common-tests.types.stroke-test
   'common-tests.types.team-test
   'common-tests.types.text-letters-test
   'common-tests.types.text-test
   'common-tests.types.token-test
   'common-tests.types.tokens-lib-test
   'common-tests.types.tokens-migrations-test
   'common-tests.types.tokens-status-test
   'common-tests.types.variant-test
   'common-tests.undo-stack-test
   'common-tests.uri-test
   'common-tests.uuid-test
   'common-tests.variant-test])

#?(:cljs
   (assert (every? find-ns-obj test-namespaces)
           "test-namespaces contains a namespace that isn't required in runner.cljc"))

#?(:cljs (enable-console-print!))

#?(:cljs
   (defmethod cljs.test/report [:cljs.test/default :end-run-tests] [m]
     (if (cljs.test/successful? m)
       (.exit js/process 0)
       (.exit js/process 1))))
#?(:cljs
   (defmethod t/report [:cljs.test/default :begin-test-var] [m]
     (let [v (:var m)]
       (println (str "  ▸ " (:ns (meta v)) "/" (:name (meta v)))))))

#?(:cljs
   (do
     ;; This runner intentionally mirrors frontend-tests.runner. Both runners need
     ;; forwarded CLI args, focused namespace/var execution, fixture preservation,
     ;; and app log-level setup. A shared helper could own those mechanics, but we
     ;; keep the logic local while there are only two test targets because sharing
     ;; it would add cross-module test classpath coupling.
     (def ^:private log-levels
       #{:trace :debug :info :warn :error})

     (def cli-options
       [["-f" "--focus FOCUS" "Run one test namespace or one test var, e.g. common-tests.logic.comp-sync-test/test-sync-when-changing-attribute"]
        ["-g" "--generative" "Run only the generative tests (generated component programs), which the default run leaves out"]
        ["-l" "--log-level LEVEL" "Set app logger level: trace|debug|info|warn|error"
         :parse-fn keyword
         :validate [log-levels "must be one of trace, debug, info, warn, error"]]
        ["-h" "--help"]])

     (defn- argv
       []
       (let [args (->> (.-argv js/process)
                       (array-seq)
                       (drop 2))]
         (cond-> args
           (= "--" (first args)) rest)))

     (defn- usage
       [summary]
       (str "Usage: pnpm run test -- [options]\n\n"
            "Options:\n"
            summary "\n\n"
            "Focus examples:\n"
            "  pnpm run test -- --focus common-tests.logic.comp-sync-test\n"
            "  pnpm run test -- --focus common-tests.logic.comp-sync-test/test-sync-when-changing-attribute\n\n"
            "Generative tests (left out of the default run):\n"
            "  pnpm run test:generative:js\n\n"
            "Log level example (quiets app logging during the run):\n"
            "  pnpm run test -- --focus common-tests.logic.comp-sync-test --log-level warn"))

     (t/deftest runner-usage-uses-existing-package-scripts
       (let [package (js/JSON.parse (.readFileSync fs "package.json" "utf8"))
             scripts (.-scripts package)
             commands (re-seq #"pnpm run ([\w:-]+)" (usage ""))]
         (t/is (seq commands))
         (doseq [[_ command] commands]
           (t/is (some? (gobj/get scripts command))
                 (str "Unknown package script in runner help: " command)))))

     (defn- fail!
       [message]
       (js/console.error message)
       (.exit js/process 1))

     (defn- parse-focus
       [focus]
       (let [[ns-name test-name & extra] (str/split focus #"/")]
         (cond
           (or (str/blank? ns-name) (seq extra))
           (fail! (str "Invalid --focus value: " focus))

           (some? test-name)
           {:ns (symbol ns-name) :test test-name}

           :else
           {:ns (symbol ns-name)})))

     (defn- fixture-value
       [ns-obj fixture-name]
       (let [value (gobj/get ns-obj (munge fixture-name))]
         (when-not (undefined? value)
           value)))

     (defn- ns-test-vars
       [ns-sym]
       (when-let [ns-obj (find-ns-obj ns-sym)]
         (->> (js-keys ns-obj)
              (keep (fn [key]
                      (some-> (gobj/get ns-obj key)
                              (.-cljs$lang$var))))
              (filter (comp :test meta))
              (sort-by (comp :line meta)))))

     (defn- ns-fixtures
       [ns-sym vars]
       (when-let [ns-obj (find-ns-obj ns-sym)]
         (let [ns-key        (or (some-> vars first meta :ns) ns-sym)
               once-fixtures (fixture-value ns-obj "cljs-test-once-fixtures")
               each-fixtures (fixture-value ns-obj "cljs-test-each-fixtures")]
           {:once (when once-fixtures {ns-key once-fixtures})
            :each (when each-fixtures {ns-key each-fixtures})})))

     (defn- selected-tests
       [{:keys [ns test]}]
       (when-not (some #{ns} test-namespaces)
         (fail! (str "Unknown test namespace: " ns)))
       (let [vars (vec (ns-test-vars ns))]
         (when (empty? vars)
           (fail! (str "No tests found in namespace: " ns)))
         (if test
           (let [test-sym (symbol test)
                 test-var (some #(when (= test-sym (:name (meta %))) %) vars)]
             (if test-var
               {:vars [test-var]
                :fixtures (ns-fixtures ns [test-var])}
               (fail! (str "Unknown test var: " ns "/" test))))
           {:vars vars
            :fixtures (ns-fixtures ns vars)})))

     (defn- merge-fixtures
       [fixtures]
       {:once (apply merge (keep :once fixtures))
        :each (apply merge (keep :each fixtures))})

     (defn- run-test-vars!
       [tests]
       (let [vars     (vec (mapcat :vars tests))
             fixtures (merge-fixtures (map :fixtures tests))
             env      (assoc (t/empty-env)
                             :once-fixtures (:once fixtures)
                             :each-fixtures (:each fixtures))
             summary  (volatile! {:test 0 :pass 0 :fail 0 :error 0 :type :summary})]

         (t/set-env! env)

         (t/run-block
          (concat (t/test-vars-block vars)
                  [(fn []
                     (vswap! summary
                             (partial merge-with +)
                             (:report-counters (t/get-and-clear-env!))))
                   (fn []
                     (t/set-env! env)
                     (t/report @summary)
                     (t/report (assoc @summary :type :end-run-tests))
                     (t/clear-env!))]))))

     (defn- run-focused-test!
       [focus]
       (run-test-vars! [(selected-tests (parse-focus focus))]))

     (defn- select-vars
       "Keep in each of `tests` only the vars `pred` accepts, dropping the
       namespaces left without any."
       [pred tests]
       (->> tests
            (map #(update % :vars (partial filterv pred)))
            (filter (comp seq :vars))))

     (defn- generative?
       [test-var]
       (true? (:generative (meta test-var))))

     (defn- run-all-tests!
       "Run every test but the generative ones, or only those with
       `generative-only?`."
       [generative-only?]
       (run-test-vars!
        (select-vars (if generative-only? generative? (complement generative?))
                     (map #(selected-tests {:ns %}) test-namespaces))))))

(defn -main
  [& _args]
  #?(:cljs
     (let [{:keys [options errors summary]} (parse-opts (argv) cli-options)]
       (cond
         (seq errors)
         (fail! (str/join "\n" errors))

         (:help options)
         (do
           (println (usage summary))
           (.exit js/process 0))

         :else
         (do
           (when-let [level (:log-level options)]
             (l/setup! {:app level}))
           (if (:focus options)
             (run-focused-test! (:focus options))
             (run-all-tests! (:generative options))))))
     :clj
     (apply t/run-tests test-namespaces)))
