;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.wasm-render-test
  "The headless render sets the exported shapes to the values of their
  tokens as the workspace that asks for the export does."
  (:require
   [app.common.fonts :as fonts]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.shape.images :as images]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.wasm :as wasm]
   [app.wasm.render :as render]
   [app.wasm.serialize :as serialize]
   [cljs.test :as t :include-macros true]
   [exporter-tests.async-helpers :as ah]
   [promesa.core :as p]))

(def ^:private font-id (uuid/next))

(def ^:private variants
  "Team font variants as `get-font-variants` returns them."
  [{:id (uuid/next) :font-id font-id :font-family "QA Brand"
    :font-weight 700 :font-style "normal"}
   {:id (uuid/next) :font-id font-id :font-family "QA Brand"
    :font-weight 400 :font-style "normal"}])

(t/deftest team-fonts-find-the-fonts-of-the-font-tokens
  (let [font (get (render/reader-fonts variants) (str "custom-" font-id))]
    (t/is (= "QA Brand" (:family font)))
    (t/is (= ["400" "700"] (mapv :weight (:variants font))) "sorted by weight")
    (t/is (= "normal-400" (:id (first (:variants font)))))
    (t/is (some? (get (render/reader-fonts []) "sourcesanspro")) "the builtin fonts stay")))

(t/deftest the-tokenscript-choice-comes-with-the-request
  (t/is (true? (render/tokenscript? {:tokenscript true})))
  (t/is (false? (render/tokenscript? {:tokenscript false})))
  (t/is (= (contains? cf/flags :tokenscript) (render/tokenscript? {}))
        "without a choice, the flag of the exporter"))

(defn- brand-text-page
  "Page with a text whose font family token resolves to the team font."
  []
  (-> (thf/sample-file :file1)
      (tho/add-text :text1 "Hello")
      (ths/update-shape :text1 :applied-tokens {:font-family "brand.font"})
      (ths/update-shape :text1 :token-values {:font-family "Old Font"})
      (thf/current-page)
      (assoc :tokens {"brand.font" {:name "brand.font" :type :font-family :value "QA Brand"}})))

(t/deftest a-font-family-token-finds-a-team-font
  (t/async
    done
    (let [page    (brand-text-page)
          text-id (thi/id :text1)]
      (->> (render/reader-page-objects page {:tokenscript false}
                                       (render/reader-fonts variants) #{text-id})
           (p/fmap (fn [objects]
                     (let [nodes (txt/node-seq txt/is-text-node? (get-in objects [text-id :content]))]
                       (t/is (seq nodes))
                       (t/is (every? #(= (str "custom-" font-id) (:font-id %)) nodes))
                       (t/is (every? #(= "QA Brand" (:font-family %)) nodes)))))
           (p/merr (fn [cause] (t/is (nil? cause)) (p/resolved nil)))
           (p/fnly (fn [_ _] (done)))))))

(t/deftest ^:async an-image-store-failure-ends-rendering-with-other-assets-pending
  (let [first-id      (uuid/next)
        later-id      (uuid/next)
        first-image   (p/deferred)
        later-image   (p/deferred)
        fallback-font (p/deferred)
        started       (p/deferred)
        downloads     (atom 0)
        mark-started  (fn []
                        (when (= 2 (swap! downloads inc))
                          (p/resolve started)))
        cause         (ex-info "First image could not be stored" {})]
    (with-redefs [render/module* (atom (p/resolved nil))
                  render/fetch-font-variants (constantly (p/resolved []))
                  render/fetch-objects (constantly (p/resolved {}))
                  serialize/serialize-scene! (constantly nil)
                  wasm/clear-fonts! (constantly nil)
                  images/scene-image-ids (constantly [first-id later-id])
                  wasm/image-cached? (constantly false)
                  wasm/store-image-url! (constantly nil)
                  wasm/store-image! (fn [_ _] (throw cause))
                  render/fetch-file-media-bytes (fn [id _]
                                                  (if (= first-id id)
                                                    first-image
                                                    (do (mark-started) later-image)))
                  render/scene-fallback-fonts (constantly [{:font-id "fallback"}])
                  fonts/gfont-id->uuid (constantly font-id)
                  render/fetch-fallback-font-bytes (fn [_] (mark-started) fallback-font)]
      (let [result (render/render {:type :png :objects []} (constantly nil))]
        (await (ah/check-first-rejection result started
                                         #(p/resolve first-image (js/ArrayBuffer. 1))
                                         (fn []
                                           (p/resolve first-image)
                                           (p/resolve later-image)
                                           (p/resolve fallback-font))
                                         cause))))))

(t/deftest ^:async fallback-font-provisioning-reports-the-first-store-failure
  (let [first-font (p/deferred)
        later-font (p/deferred)
        started    (p/deferred)
        cause      (ex-info "First fallback font could not be stored" {})]
    (with-redefs [render/scene-fallback-fonts (constantly [{:font-id "first"} {:font-id "later"}])
                  fonts/gfont-id->uuid (constantly font-id)
                  render/fetch-fallback-font-bytes (fn [{:keys [font-id]}]
                                                     (if (= "first" font-id)
                                                       first-font
                                                       (do (p/resolve started)
                                                           later-font)))
                  wasm/store-font! (fn [_ _] (throw cause))]
      ;; Keep the indirect var call synchronous so the async test can inspect
      ;; the aggregate without awaiting it before opening the input gates.
      (let [start  (fn [] (#'render/provision-fallback-fonts! {}))
            result (start)]
        (await (ah/check-first-rejection result started
                                         #(p/resolve first-font (js/ArrayBuffer. 1))
                                         (fn []
                                           (p/resolve first-font)
                                           (p/resolve later-font))
                                         cause))))))

(t/deftest ^:async font-provisioning-reports-the-first-store-failure
  (let [first-font (p/deferred)
        later-font (p/deferred)
        started    (p/deferred)
        cause      (ex-info "First font could not be stored" {})
        download   (fn [family]
                     (if (= :first family)
                       first-font
                       (do (p/resolve started) later-font)))]
    (with-redefs [wasm/fonts-for-shapes (constantly [:first :later])
                  wasm/store-font! (fn [_ _] (throw cause))]
      (let [result (wasm/provision-fonts! [] download)]
        (await (ah/check-first-rejection result started
                                         #(p/resolve first-font (js/ArrayBuffer. 1))
                                         (fn []
                                           (p/resolve first-font)
                                           (p/resolve later-font))
                                         cause))))))
