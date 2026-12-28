;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.load-failure-test
  "Renderer module load failures: classification of the load error,
  the route origin and the render-wasm-load-failed event (#13980)."
  (:require
   [app.main.data.event :as ev]
   [app.main.store :as st]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.api.webgl :as webgl]
   [cljs.test :as t :include-macros true]))

(t/deftest classify-simd-unsupported
  (t/testing "Chrome and Edge (V8), as Emscripten aborts with it"
    (t/is (= :simd-unsupported
             (wasm.api/classify-load-failure
              (str "Aborted(CompileError: WebAssembly.instantiate(): Compiling "
                   "function #13480:\"<uuid::Uuid>::is_nil\" failed: Wasm SIMD "
                   "unsupported @+3004255)")))))
  (t/testing "Safari"
    (t/is (= :simd-unsupported
             (wasm.api/classify-load-failure
              "Aborted(CompileError: WebAssembly.Module doesn't parse at byte 12: unrecognized opcode: fd)"))))
  (t/testing "Firefox"
    (t/is (= :simd-unsupported
             (wasm.api/classify-load-failure
              "Aborted(CompileError: wasm validation error: at offset 12: wasm-simd is not enabled)")))))

(t/deftest classify-out-of-memory
  (t/is (= :out-of-memory
           (wasm.api/classify-load-failure
            "Aborted(RangeError: WebAssembly.instantiate(): Out of memory: Cannot allocate Wasm memory for new instance)")))
  (t/is (= :out-of-memory
           (wasm.api/classify-load-failure
            "Aborted(RangeError: Failed to allocate memory)")))
  (t/is (= :out-of-memory
           (wasm.api/classify-load-failure "Aborted(RangeError: out of memory)"))))

(t/deftest classify-download-failed
  (t/testing "the .wasm file"
    (t/is (= :download-failed
             (wasm.api/classify-load-failure
              "Aborted(both async and sync fetching of the wasm failed)"))))
  (t/testing "the .js module, per browser"
    (t/is (= :download-failed
             (wasm.api/classify-load-failure
              "Failed to fetch dynamically imported module: https://design.penpot.app/js/render-wasm.js")))
    (t/is (= :download-failed
             (wasm.api/classify-load-failure
              "error loading dynamically imported module: https://design.penpot.app/js/render-wasm.js")))
    (t/is (= :download-failed
             (wasm.api/classify-load-failure "Importing a module script failed.")))))

(t/deftest classify-unknown
  (t/is (= :unknown (wasm.api/classify-load-failure "Aborted(something else)")))
  (t/is (= :unknown (wasm.api/classify-load-failure ""))))

(t/deftest route-origin
  (t/is (= "app" (wasm.api/get-route-origin nil)))
  (t/is (= "dashboard" (wasm.api/get-route-origin :dashboard-recent)))
  (t/is (= "dashboard" (wasm.api/get-route-origin :dashboard-libraries)))
  (t/is (= "workspace" (wasm.api/get-route-origin :workspace)))
  (t/is (= "viewer" (wasm.api/get-route-origin :viewer))))

(t/deftest record-load-failure-keeps-reason-and-sends-one-event
  (let [events (atom [])]
    (with-redefs [st/state              (atom {:route {:data {:name :dashboard-recent}}})
                  ;; Multi-arity like st/emit!, so its direct arity-1 call
                  ;; reaches the stub.
                  st/emit!              (fn
                                          ([ev] (swap! events conj ev) nil)
                                          ([ev & evs] (swap! events into (cons ev evs)) nil))
                  webgl/get-environment (constantly {:cpu-cores 4})]
      (wasm.api/record-load-failure :simd-unsupported "Wasm SIMD unsupported"))
    (t/is (= {:reason :simd-unsupported :hint "Wasm SIMD unsupported"}
             (wasm.api/get-module-load-failure)))
    (t/is (= 1 (count @events)))
    (let [data (deref (first @events))]
      (t/is (= "render-wasm-load-failed" (::ev/name data)))
      (t/is (= "dashboard" (::ev/origin data)))
      (t/is (= "simd-unsupported" (:reason data)))
      (t/is (= "Wasm SIMD unsupported" (:hint data)))
      (t/is (= 4 (:cpu-cores data))))))
