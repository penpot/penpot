;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.exporter-resources-test
  "The run's local resources: the artifact files parked in the injected
  temp area until the settle uploads them, zipped once a run packs more
  than one."
  (:require
   ["node:child_process" :as child]
   ["node:events" :refer [EventEmitter]]
   ["node:fs" :as fs]
   ["node:fs/promises" :as fsp]
   ["node:os" :as os]
   ["node:path" :as path]
   ["node:stream" :as stream]
   [app.common.uuid :as uuid]
   [cljs.test :as t :include-macros true]
   [clojure.string :as cstr]
   [exporter.resources :as rsc]))

(defn- test-area
  []
  (let [dir (path/join (os/tmpdir) (str "penpot-resources-test." (uuid/next)))]
    dir))

(t/deftest create-parks-the-artifact-under-the-injected-tmpdir
  (let [dir      (test-area)
        resource (rsc/create dir :pdf "a/b:c")]
    (t/testing "the path lives in the injected area, named by type"
      (t/is (cstr/starts-with? (:path resource) dir))
      (t/is (cstr/includes? (:path resource) "penpot.resource.pdf.")))
    (t/testing "the descriptor names the upload"
      (t/is (= "application/pdf" (:mtype resource)))
      (t/is (= "a_b_c.pdf" (:filename resource)))
      (t/is (= "a/b:c" (:name resource))))
    (t/is (uuid? (:id resource)))))

(t/deftest ^:async zip-packs-added-files
  (let [dir      (test-area)
        _        (await (fsp/mkdir dir #js {:recursive true}))
        resource (rsc/create dir :zip "the export")
        member   (path/join dir "member.txt")
        second   (path/join dir "second.txt")]
    (try
      (await (fsp/writeFile member "member!"))
      (await (fsp/writeFile second "other bytes"))
      (let [entries (atom [])
            zip     (rsc/create-zip :resource resource
                                    :on-progress (fn [e] (swap! entries conj e)))]
        (rsc/add-to-zip zip member "member.txt")
        (rsc/add-to-zip zip second "nested/second.txt")
        (await (rsc/close-zip zip))
        (t/testing "the ZIP contains exactly the expected entries and bytes"
          (t/is (= "member.txt\nnested/second.txt\n"
                   (.toString (child/execFileSync "unzip" #js ["-Z1" (:path resource)]))))
          (t/is (= "member!" (.toString (child/execFileSync "unzip" #js ["-p" (:path resource) "member.txt"]))))
          (t/is (= "other bytes" (.toString (child/execFileSync "unzip" #js ["-p" (:path resource) "nested/second.txt"])))))
        (t/testing "one entry traveled with its name"
          (t/is (= [{:done 1 :filename "member.txt"}
                    {:done 2 :filename "nested/second.txt"}] @entries))))
      (finally
        (await (fsp/rm dir #js {:recursive true :force true}))))))

(t/deftest ^:async abort-zip-destroys-the-write-stream
  (let [dir      (test-area)
        _        (await (fsp/mkdir dir #js {:recursive true}))
        resource (rsc/create dir :zip "the export")
        zip      (rsc/create-zip :resource resource)
        ^js out  (unchecked-get zip "__out")]
    (try
      (t/testing "the stream is open before the abort"
        (t/is (false? (.-destroyed out))))
      (await (rsc/abort-zip zip))
      (t/testing "the abort releases the descriptor"
        (t/is (true? (.-destroyed out))))
      (t/testing "a second abort is harmless"
        (t/is (nil? (await (rsc/abort-zip zip))))
        (t/is (true? (.-destroyed out))))
      (finally
        (await (fsp/rm dir #js {:recursive true :force true}))))))

(t/deftest ^:async abort-zip-after-close-is-a-no-op
  (let [dir      (test-area)
        _        (await (fsp/mkdir dir #js {:recursive true}))
        resource (rsc/create dir :zip "the export")
        member   (path/join dir "member.txt")
        _        (await (fsp/writeFile member "member!"))
        zip      (rsc/create-zip :resource resource)]
    (try
      (rsc/add-to-zip zip member "member.txt")
      (await (rsc/close-zip zip {:timeout-ms 1000}))
      (t/testing "an abort after the close does not disturb the artifact"
        (t/is (nil? (await (rsc/abort-zip zip))))
        (t/is (pos? (.-size (await (fsp/stat (:path resource)))))))
      (finally
        (await (fsp/rm dir #js {:recursive true :force true}))))))

(defn- fake-zip
  "An event-emitter stand-in for `close-zip`: records its listeners and
  runs `on-finalize` with them once finalized."
  [on-finalize]
  (let [fake (EventEmitter.)
        out  (EventEmitter.)]
    (unchecked-set out "destroy" (fn []
                                   (unchecked-set out "destroyed" true)
                                   (unchecked-set out "closed" true)
                                   (.emit out "close")))
    (unchecked-set fake "__out" out)
    (unchecked-set fake "abort" (fn [] (unchecked-set fake "aborted" true)))
    (unchecked-set fake "destroy" (fn [] (unchecked-set fake "destroyed" true)))
    (unchecked-set fake "finalize" (fn [] (on-finalize fake out)))
    fake))

(t/deftest ^:async close-zip-rejects-on-archiver-error
  (let [zip (fake-zip (fn [^js zip _out]
                        (.emit zip "error" (js/Error. "boom"))))]
    (try
      (await (rsc/close-zip zip {:timeout-ms 1000}))
      (t/is false "an archiver error must reject, not hang the poller slot")
      (catch :default cause
        (t/is (= "boom" (ex-message cause)))))))

(t/deftest ^:async close-zip-rejects-when-the-close-never-lands
  (let [zip (fake-zip (fn [_zip _out] nil))]
    (try
      (await (rsc/close-zip zip {:timeout-ms 10}))
      (t/is false "a missing close must reject through the timeout")
      (catch :default cause
        (t/is (= "zip close timed out" (ex-message cause)))
        (t/is (true? (unchecked-get zip "destroyed")))
        (t/is (true? (unchecked-get (unchecked-get zip "__out") "destroyed")))))))

(t/deftest ^:async close-zip-waits-for-destination-finish
  (let [zip     (fake-zip (fn [^js zip _out] (.emit zip "close")))
        ^js out (unchecked-get zip "__out")
        settled (atom false)
        result  (rsc/close-zip zip {:timeout-ms 1000})]
    (.then result (fn [] (reset! settled true)))
    (await (js/Promise.resolve))
    (t/is (false? @settled))
    (.emit out "finish")
    (.emit out "close")
    (await result)
    (t/is (true? @settled))))

(t/deftest ^:async close-zip-waits-for-a-slow-writable
  (let [dir      (test-area)
        _        (await (fsp/mkdir dir #js {:recursive true}))
        resource (rsc/create dir :zip "slow")
        member   (path/join dir "member.txt")
        _        (await (fsp/writeFile member "content"))
        zip      (rsc/create-zip :resource resource)
        original (unchecked-get zip "__out")
        release  (atom nil)
        reached  (atom nil)
        ready    (js/Promise. (fn [resolve _] (reset! reached resolve)))
        out      (stream/Writable.
                  #js {:write (fn [_chunk _encoding callback] (callback))
                       :final (fn [callback]
                                (reset! release callback)
                                (@reached))})
        settled  (atom false)]
    (try
      (.unpipe zip original)
      (.destroy original)
      (unchecked-set zip "__out" out)
      (.pipe zip out)
      (rsc/add-to-zip zip member "member.txt")
      (let [result (rsc/close-zip zip {:timeout-ms 1000})]
        (.then result (fn [] (reset! settled true)))
        (await ready)
        (t/is (false? @settled))
        (@release)
        (await result)
        (t/is (true? @settled)))
      (finally
        (await (rsc/abort-zip zip))
        (await (fsp/rm dir #js {:recursive true :force true}))))))

(t/deftest ^:async close-zip-rejects-destination-error
  (let [zip (fake-zip (fn [_zip ^js out] (.emit out "error" (js/Error. "disk failed"))))
        out (unchecked-get zip "__out")]
    (try
      (await (rsc/close-zip zip {:timeout-ms 1000}))
      (t/is false "a destination error must reject")
      (catch :default cause
        (t/is (= "disk failed" (ex-message cause)))
        (t/is (true? (unchecked-get zip "destroyed")))
        (t/is (true? (unchecked-get out "destroyed")))))))

(t/deftest ^:async close-zip-rejects-a-writable-write-error
  (let [dir      (test-area)
        _        (await (fsp/mkdir dir #js {:recursive true}))
        resource (rsc/create dir :zip "error")
        member   (path/join dir "member.txt")
        _        (await (fsp/writeFile member "content"))
        zip      (rsc/create-zip :resource resource)
        original (unchecked-get zip "__out")
        out      (stream/Writable.
                  #js {:write (fn [_chunk _encoding callback]
                                (callback (js/Error. "write failed")))})]
    (try
      (.unpipe zip original)
      (.destroy original)
      (unchecked-set zip "__out" out)
      (.pipe zip out)
      (rsc/add-to-zip zip member "member.txt")
      (try
        (await (rsc/close-zip zip {:timeout-ms 1000}))
        (t/is false "a write error must reject")
        (catch :default cause
          (t/is (= "write failed" (ex-message cause)))
          (t/is (true? (.-destroyed out)))
          (t/is (true? (.-destroyed zip)))))
      (finally
        (await (rsc/abort-zip zip))
        (await (fsp/rm dir #js {:recursive true :force true}))))))

(t/deftest ^:async abort-during-close-rejects-and-destroys-both-streams
  (let [zip    (fake-zip (fn [_zip _out] nil))
        out    (unchecked-get zip "__out")
        result (rsc/close-zip zip {:timeout-ms 1000})]
    (rsc/abort-zip zip)
    (rsc/abort-zip zip)
    (try
      (await result)
      (t/is false "abort must reject the pending close")
      (catch :default cause
        (t/is (= "zip aborted" (ex-message cause)))
        (t/is (true? (unchecked-get zip "destroyed")))
        (t/is (true? (unchecked-get out "destroyed")))))))

(t/deftest ^:async concurrent-close-shares-one-finalization
  (let [calls   (atom 0)
        zip     (fake-zip (fn [_zip _out] (swap! calls inc)))
        ^js out (unchecked-get zip "__out")
        first   (rsc/close-zip zip {:timeout-ms 1000})
        other   (rsc/close-zip zip {:timeout-ms 1000})]
    (t/is (identical? first other))
    (t/is (= 1 @calls))
    (.emit out "finish")
    (.emit out "close")
    (await first)
    (await other)
    (t/is (= 1 @calls))))

(t/deftest ^:async abort-waits-for-a-pending-file-open-and-close
  (let [dir     (test-area)
        _       (await (fsp/mkdir dir #js {:recursive true}))
        file    (path/join dir "pending.zip")
        release (atom nil)
        opened  (atom nil)
        ready   (js/Promise. (fn [resolve _] (reset! opened resolve)))
        ops     #js {:open (fn [path flags mode callback]
                             (fs/open path flags mode
                                      (fn [error fd]
                                        (reset! release (fn [] (callback error fd)))
                                        (@opened))))
                     :write (.-write fs)
                     :close (.-close fs)}
        out     (fs/createWriteStream file #js {:fs ops})
        zip     (fake-zip (fn [_zip _out] nil))
        done    (atom false)]
    (unchecked-set zip "__out" out)
    (try
      (let [result (rsc/abort-zip zip)]
        (.then result (fn [] (reset! done true)))
        (await ready)
        (t/is (false? @done))
        (t/is (some? @release))
        (@release)
        (await result)
        (t/is (true? (.-closed out)))
        (t/is (nil? (.-fd out)))
        (t/is (true? @done)))
      (finally
        (await (rsc/abort-zip zip))
        (await (fsp/rm dir #js {:recursive true :force true}))))))
