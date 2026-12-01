;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.page-registry-test
  "Geometry registry used to keep all visited pages in the WASM pool."
  (:require
   [app.common.uuid :as uuid]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]))

(defn- root-children
  [objects]
  (#'wasm.api/get-root-children-ids objects))

(defn- register!
  [page-id objects]
  (#'wasm.api/register-page-geometry page-id objects))

(defn- clear!
  []
  (#'wasm.api/clear-page-registry))

(defn- unloaded-ids
  [file-data]
  (#'wasm.api/get-unloaded-page-ids file-data))

(t/deftest root-children-ids-from-objects
  (let [a (random-uuid)
        b (random-uuid)
        objects {uuid/zero {:id uuid/zero :shapes [a b]}
                 a {:id a :type :frame}
                 b {:id b :type :frame}}]
    (t/is (= [a b] (root-children objects)))
    (t/is (= [] (root-children {})))
    (t/is (= [] (root-children {uuid/zero {:id uuid/zero}})))))

(t/deftest page-geometry-registry-roundtrip
  (let [page-a (random-uuid)
        page-b (random-uuid)
        frame  (random-uuid)
        objects {uuid/zero {:id uuid/zero :shapes [frame]}
                 frame {:id frame :type :frame}}]
    (clear!)
    (t/is (false? (wasm.api/page-geometry-loaded? page-a)))
    (register! page-a objects)
    (t/is (true? (wasm.api/page-geometry-loaded? page-a)))
    (t/is (false? (wasm.api/page-geometry-loaded? page-b)))
    (t/is (false? (#'wasm.api/page-media-loaded? page-a)))
    (t/is (= [frame]
             (:root-children (get @@#'wasm.api/page-registry* page-a))))
    (#'wasm.api/mark-page-media-loaded page-a)
    (t/is (true? (#'wasm.api/page-media-loaded? page-a)))
    (clear!)
    (t/is (false? (wasm.api/page-geometry-loaded? page-a)))))

(t/deftest unloaded-page-ids-skips-registered
  (let [page-a (random-uuid)
        page-b (random-uuid)
        page-c (random-uuid)
        frame  (random-uuid)
        objects {uuid/zero {:id uuid/zero :shapes [frame]}
                 frame {:id frame :type :frame}}]
    (clear!)
    (register! page-b objects)
    (t/is (= [page-a page-c]
             (unloaded-ids {:pages [page-a page-b page-c]})))
    (clear!)))

(t/deftest activate-page-tracks-active-id
  (let [page-a (random-uuid)
        page-b (random-uuid)
        frame  (random-uuid)
        objects {uuid/zero {:id uuid/zero :shapes [frame]}
                 frame {:id frame :type :frame}}]
    (clear!)
    (t/is (nil? (#'wasm.api/activate-page page-a)))
    (register! page-a objects)
    (register! page-b objects)
    (t/is (true? (#'wasm.api/activate-page page-a)))
    (t/is (= page-a @@#'wasm.api/active-page-id*))
    (t/is (true? (#'wasm.api/activate-page page-b)))
    (t/is (= page-b @@#'wasm.api/active-page-id*))
    (clear!)
    (t/is (nil? @@#'wasm.api/active-page-id*))))

(t/deftest arm-page-transition-end-noop-without-transition
  (let [ran (atom false)]
    (reset! wasm.api/page-transition? false)
    (wasm.api/arm-page-transition-end! #(reset! ran true))
    (t/is (false? @ran))
    (t/is (false? @wasm.api/page-transition?))))

(t/deftest file-geometry-ready-tracks-pending
  (reset! wasm.api/file-geometry-ready? true)
  (#'wasm.api/mark-file-geometry-pending)
  (t/is (false? @wasm.api/file-geometry-ready?))
  (#'wasm.api/mark-file-geometry-ready)
  (t/is (true? @wasm.api/file-geometry-ready?)))
