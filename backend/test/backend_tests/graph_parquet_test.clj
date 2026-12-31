;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.graph-parquet-test
  "The bytes `app.graph.parquet` writes, against files that other Parquet
  readers have read.

  No Parquet reader is on the classpath, so a change of the bytes fails here
  even when it is harmless. After a deliberate change, write the new files,
  read them with pyarrow (`pyarrow.parquet.read_table`), pandas
  (`read_parquet`) and polars (`read_parquet`), compare every value with
  `sample-rows`, and commit the new files."
  (:require
   [app.common.time :as ct]
   [app.graph.parquet :as parquet]
   [clojure.java.io :as jio]
   [clojure.test :as t])
  (:import
   java.util.Arrays))

(def sample-columns
  "Every scalar type, and every nesting a file export uses."
  [["id" :uuid]
   ["name" :string]
   ["hidden" :boolean]
   ["revision" :int64]
   ["opacity" :double]
   ["color" :uint32]
   ["created_at" :timestamp]
   ["content" :json]
   ["touched" [:list :string]]
   ["points" [:list [:list :double]]]
   ["applied_tokens" [:map :string :string]]
   ["plugin_data" [:map :string [:map :string :string]]]
   ["gap" [:struct [["row_gap" :double] ["column_gap" :double]]]]
   ["exports" [:list [:struct [["name" :string] ["scale" :int64]]]]]
   ["cells" [:map :uuid [:struct [["row" :int64] ["shapes" [:list :uuid]]]]]]])

(def sample-rows
  (into
   [{"id"             "a1b2c3d4-e5f6-8000-8000-0123456789ab"
     "name"           "Größe → 日本 😀\nline \"two\""
     "hidden"         false
     "revision"       9007199254740993
     "opacity"        0.0
     "color"          0xFF8800FF
     "created_at"     (ct/inst "2026-12-31T10:20:30.123456Z")
     "content"        "{\"type\":\"root\"}"
     "touched"        ["name-group" nil "fill-group"]
     "points"         [[1.0 2.5] [] nil [-3.0 nil]]
     "applied_tokens" (array-map "strokeWidth" "border.thin" "fill" nil)
     "plugin_data"    (array-map "one" {"k" "v"} "two" {} "three" nil)
     "gap"            {"row_gap" 8.0}
     "exports"        [{"name" "a" "scale" 2} nil {}]
     "cells"          (array-map "00000000-0000-0000-0000-000000000001"
                                 {"row" 1 "shapes" ["x" "y"]}
                                 "00000000-0000-0000-0000-000000000002"
                                 {"shapes" []})}
    ;; Present and empty, which is not the same as null.
    {"name"           ""
     "revision"       -1
     "touched"        []
     "applied_tokens" {}
     "gap"            {}
     "exports"        []}
    ;; Every column null.
    {}]
   ;; More than one byte of packed booleans, and level runs longer than one.
   (map (fn [n] {"id" (str "row-" n) "hidden" (even? n) "revision" n}))
   (range 9)))

(defn- get-golden-bytes
  ^bytes [name]
  (with-open [input (jio/input-stream (jio/resource (str "backend_tests/test_files/" name)))]
    (.readAllBytes input)))

(t/deftest encode-table-writes-the-verified-bytes
  (t/is (Arrays/equals (get-golden-bytes "graph-sample.parquet")
                       (parquet/encode-table sample-columns sample-rows
                                             {"schema_version" "sample"}))))

(t/deftest encode-table-writes-the-verified-bytes-without-rows
  (t/is (Arrays/equals (get-golden-bytes "graph-sample-empty.parquet")
                       (parquet/encode-table sample-columns [] {}))))
