;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.team-test
  (:require
   [app.common.types.team :as ctt]
   [clojure.test :as t]))

(t/deftest read-only-owner-matches-only-the-exact-flags
  (t/is (true? (ctt/read-only-owner? {:is-owner true :is-admin false :can-edit false})))
  (t/is (false? (ctt/read-only-owner? {:is-owner true :is-admin true :can-edit true})))
  (t/is (false? (ctt/read-only-owner? {:is-owner true :is-admin false :can-edit true})))
  (t/is (false? (ctt/read-only-owner? {:is-owner false :is-admin false :can-edit false})))
  ;; Missing flags never match.
  (t/is (false? (ctt/read-only-owner? {:is-owner true :is-admin false})))
  (t/is (false? (ctt/read-only-owner? nil))))

(t/deftest derive-role-flags-for-a-single-row
  (doseq [[row expected]
          [[{:is-owner true :is-admin true :can-edit true}
            {:is-owner true :is-admin true :can-edit true}]
           [{:is-owner true :is-admin false :can-edit false}
            {:is-owner true :is-admin false :can-edit false}]
           [{:is-owner true :is-admin false :can-edit true}
            {:is-owner true :is-admin true :can-edit true}]
           [{:is-owner true :is-admin true :can-edit false}
            {:is-owner true :is-admin true :can-edit true}]
           [{:is-owner false :is-admin true :can-edit false}
            {:is-owner false :is-admin true :can-edit true}]
           [{:is-owner false :is-admin false :can-edit true}
            {:is-owner false :is-admin false :can-edit true}]
           [{:is-owner false :is-admin false :can-edit false}
            {:is-owner false :is-admin false :can-edit false}]
           ;; NULL columns are not a read-only owner: they keep the former
           ;; derivation.
           [{:is-owner nil :is-admin nil :can-edit true}
            {:is-owner false :is-admin false :can-edit true}]
           [{:is-owner true :is-admin nil :can-edit nil}
            {:is-owner true :is-admin true :can-edit true}]]]
    (t/is (= expected (ctt/derive-role-flags [row])) (str "row " row))))

(t/deftest derive-role-flags-adds-up-rows
  (t/is (= {:is-owner false :is-admin true :can-edit true}
           (ctt/derive-role-flags [{:is-owner false :is-admin false :can-edit true}
                                   {:is-owner false :is-admin true :can-edit false}])))
  ;; An owner row plus a viewer row is still an owner.
  (t/is (= {:is-owner true :is-admin true :can-edit true}
           (ctt/derive-role-flags [{:is-owner true :is-admin true :can-edit true}
                                   {:is-owner false :is-admin false :can-edit false}])))
  (t/is (= {:is-owner false :is-admin false :can-edit false}
           (ctt/derive-role-flags []))))

(t/deftest derive-role-flags-read-only-owner-row-decides-alone
  ;; The project and file rows Penpot gives their creator do not bring
  ;; edition back.
  (t/is (= {:is-owner true :is-admin false :can-edit false}
           (ctt/derive-role-flags [{:is-owner true :is-admin false :can-edit false}
                                   {:is-owner true :is-admin true :can-edit true}
                                   {:is-owner false :is-admin false :can-edit true}]))))
