;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.page-test
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(defn- top-level
  [id]
  {:id id :type :frame :parent-id uuid/zero :frame-id uuid/zero})

(t/deftest make-root-shape-test
  (t/testing "nil objects give a root without children"
    (let [root (ctp/make-root-shape nil)]
      (t/is (cfh/root? root))
      (t/is (= [] (:shapes root)))))

  (t/testing "unlisted top-level shapes come first, then the stub children"
    (let [a       (uuid/next)
          b       (uuid/next)
          c       (uuid/next)
          objects (array-map a (top-level a)
                             b (top-level b)
                             c (top-level c)
                             uuid/zero {:shapes [c]})
          root    (ctp/make-root-shape objects)]
      (t/is (cfh/root? root))
      (t/is (= [a b c] (:shapes root)))))

  (t/testing "the stub order is kept after the unlisted shapes"
    (let [a       (uuid/next)
          b       (uuid/next)
          c       (uuid/next)
          objects (array-map a (top-level a)
                             b (top-level b)
                             c (top-level c)
                             uuid/zero {:shapes [b a]})
          root    (ctp/make-root-shape objects)]
      (t/is (= [c b a] (:shapes root)))))

  (t/testing "stub ids that are not existing top-level shapes are dropped"
    (let [a       (uuid/next)
          nested  (uuid/next)
          missing (uuid/next)
          objects (array-map a (top-level a)
                             nested {:id nested :type :rect :parent-id a :frame-id a}
                             uuid/zero {:shapes [missing nested uuid/zero a a]})
          root    (ctp/make-root-shape objects)]
      (t/is (= [a] (:shapes root))))))

(t/deftest make-empty-page-test
  (t/testing "the empty page has a valid root without children"
    (let [page (ctp/make-empty-page {:name "Page"})
          root (get-in page [:objects uuid/zero])]
      (t/is (cfh/root? root))
      (t/is (= [] (:shapes root)))
      (t/is (= 1 (count (:objects page)))))))
