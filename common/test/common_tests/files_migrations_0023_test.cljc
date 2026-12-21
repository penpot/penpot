;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-0023-test
  (:require
   [app.common.files.migrations :as cfm]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.types.file :as ctf]
   [app.common.types.tokens-lib :as ctob]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

;; ======================================================================
;; 0023-repair-token-themes-with-inexistent-sets-v2
;; A theme can reference a set that the library does not have: the theme
;; was written with an outdated view of the library. That reference does
;; not resolve to any set, and the tokens status built from the theme
;; carries a nil set id, which the backend rejects (issue 13627).
;;
;; The second version of the migration reaches the files that already
;; applied the first one.
;; ======================================================================

(def ^:private migration-id
  "0023-repair-token-themes-with-inexistent-sets-v2")

(def ^:private previous-migration-id
  "0023-repair-token-themes-with-inexistent-sets")

(defn- tokens-lib
  "A library with a theme that references a set the library does not have."
  []
  (-> (ctob/make-tokens-lib)
      (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-a) :name "set-a"))
      (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :theme-1)
                                             :name "theme-1"
                                             :group ""
                                             :sets #{"set-a" "missing-set"}))))

(defn- file-with-tokens-lib
  [lib]
  (-> (ctf/make-file {:name "Tokens with a missing set"})
      (assoc-in [:data :tokens-lib] lib)))

(defn- theme-sets
  [file]
  (let [lib (get-in file [:data :tokens-lib])]
    (:sets (ctob/get-theme lib (thi/id :theme-1)))))

(t/deftest migration-0023-v2-removes-the-missing-set-from-the-theme
  (let [lib  (tokens-lib)
        file (file-with-tokens-lib lib)
        data' (cfm/migrate-data (:data file) migration-id)
        theme' (ctob/get-theme (:tokens-lib data') (thi/id :theme-1))]

    (t/is (= #{"set-a"} (:sets theme')))
    (t/is (= (ctob/get-id (ctob/get-set lib (thi/id :set-a)))
             (ctob/get-id (ctob/get-set (:tokens-lib data') (thi/id :set-a))))
          "the sets of the library are kept")))

(t/deftest migration-0023-v2-keeps-a-healthy-library-unchanged
  (let [lib  (-> (ctob/make-tokens-lib)
                 (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-a) :name "set-a"))
                 (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :theme-1)
                                                        :name "theme-1"
                                                        :group ""
                                                        :sets #{"set-a"})))
        file (file-with-tokens-lib lib)
        data' (cfm/migrate-data (:data file) migration-id)]

    (t/is (= (:tokens-lib (:data file)) (:tokens-lib data')))))

(t/deftest migration-0023-v2-runs-on-files-that-already-applied-the-first-version
  (let [lib  (tokens-lib)
        file (-> (file-with-tokens-lib lib)
                 (assoc :migrations (conj (disj cfm/available-migrations migration-id)
                                          previous-migration-id)))
        file' (cfm/migrate-file file {})]

    (t/is (cfm/need-migration? file) "the file needs the second version")
    (t/is (= #{"set-a"} (theme-sets file')) "the missing set is removed")
    (t/is (contains? (:migrations file') migration-id) "migration id persisted")))
