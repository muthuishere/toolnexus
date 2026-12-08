;; The process ledger (SPEC 8D, openspec process-ledger). Port of
;; golang/coderuntime/{ledger,state}.go.
;;
;; Every code-runtime child (node or bun) gets one JSON file in the toolnexus state
;; directory, written atomically BEFORE the child runs its first script and removed
;; on a clean close. A file that outlives its host marks a child that may need
;; reaping. Entry keys are the camelCase wire names (pid, startedAt, procStart,
;; hostPid, hostStartedAt, runtime, runtimeVersion, sessionId, lastSeenAt), so a
;; ledger written by any port is readable by every other.
;;
;; The library API is list-procs / reap-stale / sweep-quiet!. The Clojure port has
;; no CLI binary, so the same two verbs are reachable as
;;
;;   clojure -M -m toolnexus.coderuntime.ledger list [--json] [--state-dir DIR]
;;   clojure -M -m toolnexus.coderuntime.ledger reap [--older-than 1h] [--dry-run] [--json] [--state-dir DIR]
(ns toolnexus.coderuntime.ledger
  (:require [clojure.string :as str]
            [koine.env :as env]
            [koine.fs :as fs]
            [koine.json :as json]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.sysproc :as sys]))

;; ---------------------------------------------------------------- state dir

(defn state-dir
  "The toolnexus state directory: TOOLNEXUS_STATE_DIR, else XDG_STATE_HOME/toolnexus,
  else ~/Library/Application Support/toolnexus (macOS), ~/.local/state/toolnexus."
  []
  (let [home (env/get-env "HOME")]
    (cond
      (not (str/blank? (env/get-env "TOOLNEXUS_STATE_DIR"))) (env/get-env "TOOLNEXUS_STATE_DIR")
      (not (str/blank? (env/get-env "XDG_STATE_HOME"))) (str (env/get-env "XDG_STATE_HOME") "/toolnexus")
      (str/blank? home) "/tmp/toolnexus"
      (= "Darwin" (sys/uname)) (str home "/Library/Application Support/toolnexus")
      :else (str home "/.local/state/toolnexus"))))

(defn procs-dir
  "Where the ledger keeps one JSON file per engine child."
  [dir]
  (str (if (str/blank? dir) (state-dir) dir) "/procs"))

(defn atomic-write!
  "Write content to path through a temp file in the same directory and a rename."
  [path content]
  (let [dir (subs path 0 (str/last-index-of path "/"))
        tmp (str dir "/.tmp-" (random-uuid))]
    (fs/write-file tmp content)
    (let [r (proc/sh ["mv" "-f" tmp path] {:timeout-ms 10000})]
      (when-not (= 0 (:exit r))
        (try (fs/delete! tmp) (catch Throwable _ nil))
        (throw (ex-info (str "toolnexus: renaming " tmp " to " path ": " (:err r)) {:path path}))))
    nil))

;; ------------------------------------------------------------------ entries

(def ^:private host-start-delay (delay (sys/proc-start-time (sys/host-pid))))

(defn host-started-at
  "This process's OS start time in the same format as procStart."
  []
  @host-start-delay)

(defn- sanitize [s]
  (str/replace (str s) #"[^a-zA-Z0-9_.-]" "_"))

(defn entry-path [dir session-id]
  (str (procs-dir dir) "/" (sanitize session-id) ".json"))

(defn rfc3339-now
  "Now as RFC 3339 UTC at second resolution (the ledger's date format)."
  []
  (ktime/iso-str (* 1000 (quot (ktime/now-ms) 1000))))

(defn write-entry!
  "Write (atomically) the ledger entry map e; creates the procs dir."
  [dir e]
  (fs/mkdirs! (procs-dir dir))
  (atomic-write! (entry-path dir (:sessionId e)) (json/write-str e)))

(defn write-entry-if-present!
  "Rewrite e only when its file still exists (the heartbeat must not resurrect a removed entry)."
  [dir e]
  (when (fs/exists? (entry-path dir (:sessionId e)))
    (write-entry! dir e)
    true))

(defn remove-entry! [dir session-id]
  (try (fs/delete! (entry-path dir session-id)) (catch Throwable _ nil))
  nil)

(defn- read-entry [path]
  (try (let [e (json/read-str (fs/read-file path))]
         (when (and (map? e) (number? (:pid e)) (pos? (:pid e))) e))
       (catch Throwable _ nil)))

(defn- host-alive? [e]
  (let [hp (:hostPid e)]
    (and (number? hp) (sys/pid-alive? hp)
         (or (str/blank? (:hostStartedAt e))
             (let [cur (sys/proc-start-time hp)] (or (nil? cur) (= cur (:hostStartedAt e))))))))

(defn- info [path e]
  (let [cur?     (and (= (sys/host-pid) (:hostPid e))
                      (or (str/blank? (:hostStartedAt e)) (str/blank? (host-started-at))
                          (= (:hostStartedAt e) (host-started-at))))
        alive    (sys/pid-alive? (:pid e))
        cur-start (when alive (sys/proc-start-time (:pid e)))
        ;; the child counts as ours only when its live start time matches; an
        ;; unreadable start time cannot be verified, so it is never killed
        child-ok (and alive cur-start (not (str/blank? (:procStart e))) (= cur-start (:procStart e)))]
    (assoc e
           :path path
           :current (boolean cur?)
           :hostAlive (boolean (host-alive? e))
           :childAlive (boolean child-ok)
           :pidReused (boolean (and alive (not child-ok) (some? cur-start))))))

(defn list-procs
  "The ledger under dir (nil = state-dir), oldest start first, each entry plus what
  is true of it right now: :current (a child of this very host process), :hostAlive,
  :childAlive (live AND its start time matches), :pidReused (pid live, start time
  differs)."
  ([] (list-procs nil))
  ([dir]
   (let [d (procs-dir dir)]
     (if-not (fs/directory? d)
       []
       (->> (fs/list-tree d)
            (filter #(and (str/ends-with? % ".json") (not (fs/directory? %))
                          (not (str/includes? (subs % (inc (str/last-index-of % "/"))) ".tmp-"))))
            sort
            (keep (fn [p] (when-let [e (read-entry p)] (info p e))))
            (sort-by :startedAt)
            vec)))))

(defn- reap* [dir older-than-ms dry-run? grace-ms]
  (vec
   (for [p (list-procs dir)
         :when (not (:current p))
         :let [stale-reason
               (cond
                 (not (:hostAlive p)) "host is dead"
                 (and older-than-ms (pos? older-than-ms)
                      (let [seen (try (ktime/parse-iso (:lastSeenAt p)) (catch Throwable _ nil))]
                        (or (nil? seen) (> (- (ktime/now-ms) seen) older-than-ms))))
                 (str "not seen for over " older-than-ms "ms"))]
         :when stale-reason]
     (let [kill?  (and (not (:pidReused p)) (:childAlive p))
           reason (cond
                    (:pidReused p) (str stale-reason "; pid now belongs to another process (start time differs), nothing killed")
                    (not (:childAlive p)) (str stale-reason "; child already gone or not verifiable")
                    :else stale-reason)
           action (cond (and kill? dry-run?) "would-kill"
                        kill? "killed"
                        dry-run? "would-remove"
                        :else "removed")]
       (when (and kill? (not dry-run?)) (sys/kill-gracefully! (:pid p) grace-ms))
       (when-not dry-run? (try (fs/delete! (:path p)) (catch Throwable _ nil)))
       (assoc p :action action :reason reason)))))

(defn reap-stale
  "Kill children whose host is dead, or whose entry has not been refreshed for
  longer than older-than-ms (nil/0 = only dead hosts). Never touches this host's
  own children. A child is killed only when the live process's start time equals
  the recorded procStart; on mismatch (pid reuse) or when the process is gone, the
  entry is just removed. Kill is SIGTERM, then SIGKILL after a 2s grace. Returns
  the entries with :action (killed | would-kill | removed | would-remove) and :reason."
  ([] (reap-stale nil nil false))
  ([dir older-than-ms dry-run?] (reap* dir older-than-ms dry-run? 2000)))

(defn sweep-quiet!
  "The sweep run at client creation: dead hosts only, errors ignored."
  [dir]
  (try (reap* dir nil false 2000) (catch Throwable _ nil))
  nil)

;; ---------------------------------------------------------------------- CLI

(defn- parse-duration-ms [s]
  (when-let [[_ n u] (re-matches #"(\d+)(ms|s|m|h)" (str s))]
    (* (parse-long n) (case u "ms" 1 "s" 1000 "m" 60000 "h" 3600000))))

(defn- opt [args k] (second (drop-while #(not= k %) args)))

(defn -main
  "toolnexus procs: list | reap [--older-than 1h] [--dry-run] [--json] [--state-dir DIR]."
  [& args]
  (let [verb (first args)
        dir  (opt args "--state-dir")
        json? (some #{"--json"} args)]
    (case verb
      "list" (let [ps (list-procs dir)]
               (cond
                 json? (println (json/write-str (mapv #(dissoc % :path) ps)))
                 (empty? ps) (println "no tracked processes")
                 :else (doseq [p ps]
                         (println (:pid p) (:runtime p)
                                  (cond (:current p) "this-host" (:hostAlive p) "host-alive" :else "host-dead")
                                  (if (:childAlive p) "child-alive" "child-gone")
                                  (:startedAt p) (:sessionId p)))))
      "reap" (let [older (some-> (opt args "--older-than") parse-duration-ms)
                   rs    (reap-stale dir older (boolean (some #{"--dry-run"} args)))]
               (cond
                 json? (println (json/write-str (mapv #(dissoc % :path) rs)))
                 (empty? rs) (println "nothing to reap")
                 :else (doseq [r rs] (println (:action r) "pid" (:pid r) (:runtime r) (:sessionId r) (str "(" (:reason r) ")")))))
      (do (binding [*out* *err*]
            (println "toolnexus procs - the code-runtime process ledger\n\nUsage:\n  list [--json] [--state-dir DIR]\n  reap [--older-than 1h] [--dry-run] [--json] [--state-dir DIR]"))
          nil))))
