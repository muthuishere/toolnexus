;; Small OS-process helpers for the harness runtimes (SPEC 8D): finding a binary on
;; PATH, asking the OS about a pid, signalling it, and killing a process tree.
;;
;; Everything goes through koine.process / koine.env / koine.fs - there is no
;; java.* and no reader conditional here - so the same code loads on the JVM and on
;; cljgo. The price is POSIX tools (ps, kill, sh, date); Windows is not run.
(ns toolnexus.sysproc
  (:require [clojure.string :as str]
            [koine.env :as env]
            [koine.fs :as fs]
            [koine.process :as proc]
            [koine.time :as ktime]))

(defn which
  "The path of executable name on PATH (or name itself when it holds a slash and
  exists), else nil."
  [cmd]
  (let [file? (fn [p] (and (fs/exists? p) (not (fs/directory? p))))
        cmd   (str cmd)]
    (if (str/includes? cmd "/")
      (when (file? cmd) cmd)
      (some (fn [d] (let [p (str (if (str/blank? d) "." d) "/" cmd)] (when (file? p) p)))
            (str/split (or (env/get-env "PATH") "") #":")))))

(defn- sh-out
  "Run argv to completion; trimmed stdout (stderr dropped) when it exited 0, else nil."
  ([argv] (sh-out argv {}))
  ([argv opts]
   (let [r (try (proc/sh argv (assoc opts :timeout-ms (or (:timeout-ms opts) 10000)))
                (catch Throwable _ nil))]
     (when (and r (not (:timed-out? r)) (= 0 (:exit r)))
       (str/trim (str (:out r)))))))

(def ^:private host-pid-delay
  (delay (some-> (sh-out ["sh" "-c" "echo $PPID"]) (#(when (re-matches #"\d+" %) (parse-long %))))))

(defn host-pid
  "The pid of this process (the sh child's parent), or nil when it cannot be read."
  []
  @host-pid-delay)

(defn pid-alive?
  "True when a process with this pid exists (ps -p; permission is not required)."
  [pid]
  (boolean (and pid (pos? pid)
                (when-let [o (sh-out ["ps" "-p" (str pid) "-o" "pid="])] (not= "" o)))))

(def ^:private lstart->rfc3339
  ;; local start time as printed by ps -> UTC RFC 3339, BSD date first, then GNU date.
  (str "e=$(date -j -f '%a %b %e %H:%M:%S %Y' \"$1\" +%s 2>/dev/null || date -d \"$1\" +%s 2>/dev/null) || exit 1; "
       "date -u -r \"$e\" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -d \"@$e\" +%Y-%m-%dT%H:%M:%SZ"))

(defn proc-start-time
  "The OS start time of pid as RFC 3339 UTC (second resolution) from ps -o lstart=
  (LC_ALL=C), or the raw normalised ps text when it cannot be converted; nil when
  there is no such process. The same call records and verifies, so the two always
  compare like for like."
  [pid]
  (when (and pid (pos? pid))
    (when-let [raw (sh-out ["ps" "-o" "lstart=" "-p" (str pid)] {:env {"LC_ALL" "C" "LANG" "C"}})]
      (when-not (= "" raw)
        (let [norm (str/join " " (str/split raw #"\s+"))]
          (or (sh-out ["sh" "-c" lstart->rfc3339 "sh" norm] {:env {"LC_ALL" "C" "LANG" "C"}})
              norm))))))

(defn terminate! "SIGTERM." [pid] (when pid (sh-out ["kill" "-TERM" (str pid)])) nil)
(defn force-kill! "SIGKILL." [pid] (when pid (sh-out ["kill" "-KILL" (str pid)])) nil)

(defn kill-gracefully!
  "SIGTERM, wait up to grace-ms for the process to go, then SIGKILL."
  [pid grace-ms]
  (terminate! pid)
  (let [deadline (+ (ktime/mono-ms) grace-ms)]
    (loop []
      (cond (not (pid-alive? pid)) nil
            (< (ktime/mono-ms) deadline) (do (ktime/sleep! 25) (recur))
            :else (force-kill! pid)))))

(defn descendant-pids
  "All descendant pids of pid, deepest last (from one ps snapshot)."
  [pid]
  (let [rows (some-> (sh-out ["ps" "-A" "-o" "pid=,ppid="])
                     str/split-lines)
        kids (reduce (fn [m l]
                       (let [[a b] (str/split (str/trim l) #"\s+")]
                         (if (and a b (re-matches #"\d+" a) (re-matches #"\d+" b))
                           (update m (parse-long b) (fnil conj []) (parse-long a))
                           m)))
                     {} rows)]
    (loop [frontier [pid] out []]
      (if (empty? frontier)
        out
        (let [nxt (vec (mapcat #(get kids % []) frontier))]
          (recur nxt (into out nxt)))))))

(defn kill-tree!
  "SIGKILL pid and everything below it. Children are snapshotted first, so a shell
  that dies does not hide its descendants."
  [pid]
  (when pid
    (doseq [p (reverse (descendant-pids pid))] (force-kill! p))
    (force-kill! pid))
  nil)

(defn uname
  "uname -s (Darwin, Linux, ...) or nil."
  []
  (sh-out ["uname" "-s"]))
