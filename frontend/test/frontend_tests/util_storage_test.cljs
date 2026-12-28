;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util-storage-test
  (:require
   [app.common.transit :as t]
   [app.util.functions :as fns]
   [app.util.storage :as storage]
   [cljs.test :as ct :include-macros true]
   [frontend-tests.helpers.mock :as mock]))

(defn- make-backend
  "The part of the Web Storage API that a storage uses, over `items`."
  [items]
  #js {:length     0
       :setItem    (fn [key val] (.set ^js items key val))
       :removeItem (fn [key] (.delete ^js items key))})

(ct/deftest ^:async a-delayed-write-keeps-a-newer-synchronous-one
  (let [items   (js/Map.)
        delayed (atom nil)
        saved   (fn [item] (some-> (.get items item) (t/decode-str)))]
    (await
     (mock/with-mocks*
       {fns/debounce (mock/stub
                      (fn [f _]
                        (fn [& args]
                          (reset! delayed #(apply f args)))))}
       (let [store (storage/create-storage (make-backend items) "test")]
         (swap! store assoc ::step 1 ::other :kept)
         (binding [storage/*sync* true]
           (swap! store assoc ::step 2))
         (ct/is (= 2 (saved "test:frontend-tests.util-storage-test/step")))

         (@delayed)
         (ct/is (= 2 (saved "test:frontend-tests.util-storage-test/step")))
         (ct/is (= :kept (saved "test:frontend-tests.util-storage-test/other"))))))))
