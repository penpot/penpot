;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter.resources
  "The run's local resources: the artifact files the runner parks in
  the injected temp area until the settle moves them into the job's
  completion, zipped once a run packs more than one.

  Same operations as the legacy `app.handlers.resources`, adapted:
  the temp area arrives injected (no global), and the zip close is
  awaited instead of chained. The per-file deletion timers of the old
  shell are gone on purpose: the tmpdir registry owns every path and
  releases it on the settle."
  (:require
   ["archiver" :as arc]
   ["node:fs" :as fs]
   ["node:path" :as path]
   [app.common.exceptions :as ex]
   [app.common.uuid :as uuid]
   [cljs.core :as c]
   [cuerdas.core :as str]
   [exporter.util.mime :as mime]))

(defn- resource-path
  [tmpdir type id]
  (path/join tmpdir (str/concat "penpot.resource." (c/name type) "." id)))

(defn create
  "An ephemeral artifact descriptor of `type` named `name`, parked
  under the injected `tmpdir`."
  [tmpdir type name]
  (let [task-id (uuid/next)]
    {:path     (resource-path tmpdir type task-id)
     :mtype    (mime/get type)
     :name     name
     :filename (str/concat (str/replace name #"[\\/:*?\"<>|]" "_") (mime/get-extension type))
     :id       task-id}))

(defn create-zip
  [& {:keys [resource on-complete on-progress on-error]}]
  (let [^js zip  (new arc/ZipArchive)
        ^js out  (fs/createWriteStream (:path resource))
        on-complete (or on-complete (constantly nil))
        on-progress (or on-progress (constantly nil))
        on-error    (or on-error (constantly nil))
        progress (atom 0)]
    (.on zip "error" (fn [cause]
                       (unchecked-set zip "__failure" cause)
                       (on-error cause)))
    (.on out "error" (fn [cause]
                       (unchecked-set zip "__failure" cause)
                       (when-let [fail (unchecked-get zip "__fail")]
                         (fail cause))))
    (.on zip "end" on-complete)
    (.on zip "entry" (fn [data]
                       (let [name (unchecked-get data "name")
                             num  (swap! progress inc)]
                         (on-progress {:done num :filename name}))))
    (.pipe zip out)
    ;; The stream belongs to the archiver: `abort-zip` needs it to close
    ;; the descriptor of a run that never reaches the happy path.
    (unchecked-set zip "__out" out)
    zip))

(defn add-to-zip
  [zip path name]
  (.file ^js zip path #js {:name name}))

(declare abort-zip)

(defn close-zip
  ([zip] (close-zip zip nil))
  ([zip {:keys [timeout-ms] :or {timeout-ms 30000}}]
   (or (unchecked-get zip "__close-promise")
       (let [result
             (js/Promise.
              (fn [resolve reject]
                (let [^js out (unchecked-get zip "__out")
                      done-archive (atom false)
                      done-output (atom (true? (.-writableFinished out)))
                      closed-output (atom (true? (.-closed out)))
                      settled (atom false)
                      timer (atom nil)
                      cleanup (fn []
                                (js/clearTimeout @timer)
                                (unchecked-set zip "__fail" nil))
                      done (fn []
                             (when (and @done-archive @done-output @closed-output (not @settled))
                               (reset! settled true)
                               (cleanup)
                               (unchecked-set zip "__closed" true)
                               (resolve nil)))
                      fail (fn [cause]
                             (when-not @settled
                               (reset! settled true)
                               (cleanup)
                               (unchecked-set zip "__failure" cause)
                               (.then (abort-zip zip) (fn [] (reject cause)) reject)))]
                  (reset! timer (js/setTimeout
                                 (fn [] (fail (js/Error. "zip close timed out")))
                                 timeout-ms))
                  (unchecked-set zip "__fail" fail)
                  (.once ^js zip "error" fail)
                  (.once out "error" fail)
                  (.once out "finish" (fn [] (reset! done-output true) (done)))
                  (.once out "close" (fn []
                                       (reset! closed-output true)
                                       (if @done-output
                                         (done)
                                         (fail (js/Error. "zip destination closed before finish")))))
                  (cond
                    (unchecked-get zip "__failure")
                    (fail (unchecked-get zip "__failure"))

                    (unchecked-get zip "__closed")
                    (do (reset! done-archive true)
                        (reset! done-output true)
                        (reset! closed-output true)
                        (done))

                    :else
                    (try
                      (-> (js/Promise.resolve (.finalize ^js zip))
                          (.then (fn [] (reset! done-archive true) (done)) fail))
                      (catch :default cause
                        (fail cause)))))))]
         (unchecked-set zip "__close-promise" result)
         result))))

(defn abort-zip
  "Abort the archive and resolve only after the destination has closed.
  Callers must await this before removing the temporary path."
  [zip]
  (if (nil? zip)
    (js/Promise.resolve nil)
    (or (unchecked-get zip "__abort-promise")
        (if (unchecked-get zip "__closed")
          (js/Promise.resolve nil)
          (let [^js out (unchecked-get zip "__out")
                closed (if (or (nil? out) (.-closed out))
                         (js/Promise.resolve nil)
                         (js/Promise. (fn [resolve _reject]
                                        (.once out "close" (fn [] (resolve nil))))))]
            (unchecked-set zip "__abort-promise" closed)
            (unchecked-set zip "__closed" true)
            (when-not (unchecked-get zip "__failure")
              (unchecked-set zip "__failure" (js/Error. "zip aborted")))
            (when-let [fail (unchecked-get zip "__fail")]
              (fail (unchecked-get zip "__failure")))
            (ex/ignoring (.abort ^js zip))
            (ex/ignoring (.destroy ^js zip))
            (when out
              (ex/ignoring (.destroy out)))
            closed)))))
