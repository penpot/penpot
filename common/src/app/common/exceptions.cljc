;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.exceptions
  "A helpers for work with exceptions."
  #?(:cljs (:require-macros [app.common.exceptions]))
  (:refer-clojure :exclude [instance?])
  (:require
   #?(:clj [clojure.stacktrace :as strace])
   [app.common.data :refer [obfuscate-string]]
   [app.common.pprint :as pp]
   [app.common.schema :as sm]
   [clojure.core :as c]
   [clojure.spec.alpha :as s]
   [cuerdas.core :as str])
  #?(:clj
     (:import
      clojure.lang.IPersistentMap)))

(def ^:private sensitive-fields
  "Keys whose values must be obfuscated in validation explains."
  #{:password :old-password :token :invitation-token})

#?(:clj (set! *warn-on-reflection* true))

(def ^:dynamic *data-length* 8)
(def ^:dynamic *data-level* 8)

(def max-message-length
  "Upper bound, in characters, for an exception message surfaced as a hint or
  embedded in a formatted stack trace. A message can carry a whole payload (a
  serialized file, for instance) and grow to megabytes; only the head helps to
  identify the failure, and the rest is noise that bloats reports and the audit
  events built from them."
  1000)

(defn- truncate
  "Truncates a string to at most `n` characters, appending an ellipsis when it
  had to cut. Values that are not strings pass through unchanged."
  [s n]
  (if (and (string? s) (> (count s) n))
    (str (subs s 0 n) "...")
    s))

(defmacro error
  [& {:keys [type hint] :as params}]
  `(ex-info ~(or hint (name type))
            (merge
             ~(dissoc params :cause ::data)
             ~(::data params))
            ~(:cause params)))

(defmacro raise
  [& params]
  `(throw (error ~@params)))

;; http://clj-me.cgrand.net/2013/09/11/macros-closures-and-unexpected-object-retention/
;; Explains the use of ^:once metadata

(defmacro ignoring
  [& exprs]
  (if (:ns &env)
    `(try ~@exprs (catch :default e# nil))
    `(try ~@exprs (catch Throwable e# nil))))

(defmacro try!
  [expr & {:keys [reraise-with on-exception]}]
  (let [ex-sym
        (gensym "exc")

        generate-catch
        (fn []
          (cond
            (map? reraise-with)
            `(ex/raise ~@(mapcat identity reraise-with) :cause ~ex-sym)

            on-exception
            `(let [handler# ~on-exception]
               (handler# ~ex-sym))

            :else
            ex-sym))]

    (if (:ns &env)
      `(try ~expr (catch :default ~ex-sym ~(generate-catch)))
      `(try ~expr (catch Throwable ~ex-sym ~(generate-catch))))))

(defn ex-info?
  [v]
  (c/instance? #?(:clj clojure.lang.IExceptionInfo :cljs cljs.core.ExceptionInfo) v))

(defn error?
  [v]
  (c/instance? #?(:clj clojure.lang.IExceptionInfo :cljs cljs.core.ExceptionInfo) v))

(defn exception?
  [v]
  (c/instance? #?(:clj java.lang.Throwable :cljs js/Error) v))

#?(:clj
   (defn runtime-exception?
     [v]
     (c/instance? RuntimeException v)))

#?(:clj
   (defn instance?
     [class cause]
     (loop [cause cause]
       (if (c/instance? class cause)
         cause
         (when-let [cause (ex-cause cause)]
           (recur cause))))))

#?(:clj
   (defn rethrow-interruption
     [cause]
     (when-let [interrupted (instance? InterruptedException cause)]
       (throw interrupted))))

#?(:cljs
   (defonce ^:private handled-causes (js/WeakSet.)))

#?(:cljs
   (defn mark-handled!
     "Marks `cause` as handled by the code that caught it, so the global
     error handlers do not report it again when the same error also
     reaches them as an uncaught exception or rejection."
     [cause]
     ;; Not `object?`: that is true only for plain objects, not errors.
     (when (c/instance? js/Object cause)
       (.add ^js handled-causes cause))
     cause))

#?(:cljs
   (defn handled?
     "True when `cause` was marked with `mark-handled!`."
     [cause]
     (and (some? cause)
          (.has ^js handled-causes cause))))

;; NOTE: idea for a macro for error handling
;; (pu/try-let [cause (p/await (get-object-data backend object))]
;;   (ex/instance? NoSuchKeyException cause)
;;   (ex/raise :type :not-found
;;             :code :object-not-found
;;             :hint "s3 object not found"
;;             :cause cause))

(defn explain
  [data & {:as opts}]
  (cond
    ;; NOTE: a special case for spec validation errors on integrant
    (and (= (:reason data) :integrant.core/build-failed-spec)
         (contains? data :explain))
    (explain (:explain data) opts)

    (contains? data ::sm/explain)
    (let [exp (::sm/explain data)
          sanitize-map (fn sanitize-map [m]
                         (reduce-kv
                          (fn [acc k v]
                            (let [k* (if (string? k) (keyword k) k)]
                              (cond
                                (contains? sensitive-fields k*)
                                (assoc acc k (if (map? v)
                                               (sanitize-map v)
                                               (obfuscate-string v true)))

                                (map? v) (assoc acc k (sanitize-map v))
                                :else (assoc acc k v))))
                          {}
                          m))
          sanitize-explain (fn [exp]
                             (cond-> exp
                               (:value exp) (update :value sanitize-map)))]
      (sm/humanize-explain (sanitize-explain exp) opts))))

#?(:clj
   (defn format-throwable
     [^Throwable cause & {:keys [summary? detail? header? data? explain? chain? data-level data-length trace-length]
                          :or {summary? true
                               detail? true
                               header? true
                               data? true
                               explain? true
                               chain? true
                               data-length *data-length*
                               data-level *data-level*}}]

     (letfn [(print-trace-element [^StackTraceElement e]
               (let [class (.getClassName e)
                     method (.getMethodName e)]
                 (let [match (re-matches #"^([A-Za-z0-9_.-]+)\$(\w+)__\d+$" (str class))]
                   (if (and match (= "invoke" method))
                     (apply printf "%s/%s" (rest match))
                     (printf "%s.%s" class method))))
               (printf "(%s:%d)" (or (.getFileName e) "") (.getLineNumber e)))

             (print-explain [explain]
               (print "    xp: ")
               (let [[line & lines] (str/lines explain)]
                 (print line)
                 (newline)
                 (doseq [line lines]
                   (println "       " line))))

             (print-data [data]
               (when (seq data)
                 (print "    dt: ")
                 (let [[line & lines] (str/lines (pp/pprint-str data :level data-level :length data-length))]
                   (print line)
                   (newline)
                   (doseq [line lines]
                     (println "       " line)))))

             (print-trace-title [^Throwable cause]
               (print   " →  ")
               (printf "%s: %s" (.getName (class cause))
                       (-> (ex-message cause)
                           (str/lines)
                           (first)
                           (str/prune 130)))

               (when-let [^StackTraceElement e (first (.getStackTrace ^Throwable cause))]
                 (printf " (%s:%d)" (or (.getFileName e) "") (.getLineNumber e)))

               (newline))

             (print-summary [^Throwable cause]
               (let [causes (loop [cause (ex-cause cause)
                                   result []]
                              (if cause
                                (recur (ex-cause cause)
                                       (conj result cause))
                                result))]
                 (when header?
                   (println "SUMMARY:"))
                 (print-trace-title cause)
                 (doseq [cause causes]
                   (print-trace-title cause))))

             (print-trace [^Throwable cause]
               (print-trace-title cause)
               (let [st (.getStackTrace cause)]
                 (print "    at: ")
                 (if-let [e (first st)]
                   (print-trace-element e)
                   (print "[empty stack trace]"))
                 (newline)

                 (doseq [e (if (nil? trace-length) (rest st) (take (dec trace-length) (rest st)))]
                   (print "        ")
                   (print-trace-element e)
                   (newline))))

             (print-detail [^Throwable cause]
               (print-trace cause)
               (when-let [data (ex-data cause)]
                 (when data?
                   (print-data (dissoc data ::s/problems ::s/spec ::s/value ::sm/explain)))
                 (when explain?
                   (if-let [explain (explain data {:length data-length :level data-level})]
                     (print-explain explain)))))

             (print-all [^Throwable cause]
               (when summary?
                 (print-summary cause))

               (when detail?
                 (when header?
                   (println "DETAIL:"))

                 (print-detail cause)
                 (when chain?
                   (loop [cause cause]
                     (when-let [cause (ex-cause cause)]
                       (newline)
                       (print-detail cause)
                       (recur cause))))))]

       (with-out-str
         (print-all cause))))

   :cljs
   (defn format-throwable
     [cause & {:keys [trace-length]}]
     (with-out-str
       (when-let [exdata (ex-data cause)]
         (when-let [hint (or (get exdata :hint)
                             (ex-message cause))]
           (when (str/index-of hint "\n")
             (println "Hint:")
             (println "--------------------")
             (println (truncate hint max-message-length))
             (println)))

         (when-let [explain (get exdata ::sm/explain)]
           (println "Explain:")
           (println "--------------------")

           (println (sm/humanize-explain explain))
           (println))

         (when-let [explain (get exdata :explain)]
           (println "Server Explain:")
           (println "--------------------")
           (println explain))

         (println "Data:")
         (println "--------------------")
         (pp/pprint (dissoc exdata ::sm/explain :explain))
         (println))

       (when-let [trace (.-stack cause)]
         (let [lines (str/lines trace)
               head  (truncate (first lines) max-message-length)
               tail  (rest lines)]
           (println "Trace:")
           (println "--------------------")
           (when head
             (println head))
           (doseq [line (if trace-length (take trace-length tail) tail)]
             (println line))))

       ;; The cause holds the original failure, e.g. the WASM trap behind a
       ;; `:wasm-error` (`RuntimeError: unreachable`, `Aborted(OOM)`). Its
       ;; message is printed on its own: only V8 starts `.stack` with it.
       (when-let [inner (ex-cause cause)]
         (let [message (if (ex-data inner) (ex-message inner) (str inner))]
           (println)
           (println "Caused by:")
           (println "--------------------")
           (println (truncate message max-message-length))
           (when (or (ex-data inner) (.-stack inner))
             (println)
             (print (format-throwable inner :trace-length trace-length))))))))

(defn first-line
  [s]
  (let [break-index (str/index-of s "\n")]
    (if (and (some? break-index) (pos? break-index))
      (subs s 0 break-index)
      s)))

(defn print-throwable
  [cause & {:as opts}]
  #?(:clj
     (println (format-throwable cause opts))
     :cljs
     (let [prefix (get opts :prefix)
           data   (ex-data cause)
           title  (cond->> (or (some-> (:hint data) first-line)
                               (ex-message cause))
                    (string? prefix)
                    (str prefix ": "))]

       (js/console.group title)
       (try
         (js/console.log (format-throwable cause))
         (loop [cause (ex-cause cause)]
           (when cause
             (js/console.log "\nCaused by:")
             (js/console.log (format-throwable cause))
             (recur (ex-cause cause))))
         (finally
           (js/console.groupEnd))))))

(defn get-hint
  [cause]
  (truncate (or (some-> (ex-data cause) (get :hint) first-line)
                (some-> (ex-message cause) first-line))
            max-message-length))
