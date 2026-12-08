;; SPEC 8D - the code runtime host (toolnexus.coderuntime), its embedded driver and the
;; process ledger. Port of golang/coderuntime tests. Hermetic (no network, no LLM);
;; the engine tests need node and/or bun on PATH and skip an engine that is absent.
(ns toolnexus.coderuntime-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [koine.fs :as fs]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.classifier :as classifier]
            [toolnexus.coderuntime :as cr]
            [toolnexus.coderuntime.driver :as driver]
            [toolnexus.coderuntime.ledger :as ledger]
            [toolnexus.shared-examples-test :as te]
            [toolnexus.sysproc :as sys]))

;; ------------------------------------------------------------------ helpers

(defn- engines [f]
  (doseq [n ["node" "bun"]]
    (if (sys/which n)
      (try (f n)
           (catch Throwable e
             (if (cr/runtime-unavailable? e :too-old) nil (throw e))))
      (println "SKIP" n "not installed"))))

(defn- new-rt [name & [cfg]]
  (cr/create-runtime name (merge {:state-dir (fs/temp-dir! "cr-state")} cfg)))

(defn- std-ops [calls]
  [{:name "echo" :handler (fn [c a] (swap! calls conj c) a)}
   {:name "read" :handler (fn [c a] (swap! calls conj c) (str "content:" (:path a)))}
   {:name "slow" :handler (fn [c _] (swap! calls conj c)
                            (loop [i 0]
                              (cond ((:cancelled? c)) (throw (ex-info "cancelled" {}))
                                    (>= i 60) "late"
                                    :else (do (ktime/sleep! 20) (recur (inc i))))))}
   {:name "ask" :waiting true :handler (fn [c _] (swap! calls conj c) (ktime/sleep! 700) "answer")}
   {:name "fail" :handler (fn [c _] (swap! calls conj c) (throw (ex-info "boom" {})))}])

(defn- sh-pid [script]
  (parse-long (str/trim (:out (proc/sh ["sh" "-c" script])))))

(defn- orphan-sleep
  "A sleep reparented to init, like a child whose host died. Returns its pid."
  []
  (sh-pid "sleep 300 >/dev/null 2>&1 & echo $!"))

(defn- dead-pid [] (sh-pid "true & echo $!; wait"))

(defn- wait-dead [pid ms]
  (let [end (+ (ktime/mono-ms) ms)]
    (loop []
      (cond (not (sys/pid-alive? pid)) true
            (< (ktime/mono-ms) end) (do (ktime/sleep! 20) (recur))
            :else false))))

(defn- seed! [dir e]
  (let [started (or (:startedAt e) (ledger/rfc3339-now))
        sid (or (:sessionId e) (str "seed-" (:pid e)))]
    (ledger/write-entry! dir (assoc e :startedAt started :lastSeenAt (or (:lastSeenAt e) started) :sessionId sid))))

(defn- ago [ms] (ktime/iso-str (* 1000 (quot (- (ktime/now-ms) ms) 1000))))

;; ------------------------------------------------------------ availability

(deftest runtime-unavailable-is-typed-and-names-the-cause
  (let [missing (fn [_] nil)
        e1 (try (cr/create-runtime "bun" {:look-path missing}) (catch Throwable e e))]
    (is (cr/runtime-unavailable? e1 :missing))
    (is (= "bun" (:runtime (ex-data e1)))))
  (let [old {:look-path (fn [s] (str "/x/" s)) :exec (fn [_ _] "v16.20.0\n")}
        e (try (cr/create-runtime "node" old) (catch Throwable e e))]
    (is (cr/runtime-unavailable? e :too-old))
    (is (= ["16.20.0" "18.0.0"] [(:version (ex-data e)) (:min (ex-data e))]))
    (is (str/includes? (ex-message e) "below the minimum")))
  (let [e (try (cr/create-runtime "node" {:look-path (fn [s] (str "/x/" s)) :exec (fn [_ _] (throw (ex-info "segfault" {})))})
               (catch Throwable e e))]
    (is (cr/runtime-unavailable? e :broken)))
  (testing "auto falls through to bun when node is missing, and names both when neither works"
    (let [bun-only {:look-path (fn [s] (when (= s "bun") "/x/bun")) :exec (fn [_ _] "1.9.9\n")}
          rt (cr/create-runtime "auto" bun-only)]
      (is (= ["bun" "1.9.9"] [(:name rt) (:version rt)])))
    (let [e (try (cr/create-runtime "auto" {:look-path (fn [_] nil)}) (catch Throwable e e))]
      (is (cr/runtime-unavailable? e))
      (is (str/includes? (ex-message e) "node"))
      (is (str/includes? (ex-message e) "bun"))))
  (testing "unknown name; empty name is auto"
    (let [e (try (cr/create-runtime "deno" {}) (catch Throwable e e))]
      (is (str/includes? (ex-message e) "unknown runtime")))
    (let [e (try (cr/create-runtime "" {:look-path (fn [_] nil)}) (catch Throwable e e))]
      (is (= "auto" (:runtime (ex-data e)))))))

(deftest version-parse
  (is (= [26 7 0] (cr/parse-version "v26.7.0")))
  (is (= [1 4 3] (cr/parse-version "1.4.3")))
  (is (= [1 2 0] (cr/parse-version "bun 1.2 (abc)")))
  (is (nil? (cr/parse-version "garbage"))))

;; ------------------------------------------------------- the driver bytes

(deftest embedded-driver-matches-canonical
  (let [canon "../conformance/code-runtime/driver.mjs"
        canon (cond (fs/exists? canon) canon
                    (fs/exists? "conformance/code-runtime/driver.mjs") "conformance/code-runtime/driver.mjs")]
    (is (= driver/sha256 (classifier/sha256-hex driver/source)) "the recorded hash is the hash of the embedded source")
    (if canon
      (do (is (= (fs/read-file canon) driver/source) "embedded driver differs from conformance/code-runtime/driver.mjs; run clojure/sync-driver.sh")
          (let [r (proc/sh ["shasum" "-a" "256" canon])]
            (when (= 0 (:exit r))
              (is (= driver/sha256 (first (str/split (:out r) #"\s+"))) "sha256 equals the canonical file's"))))
      (println "SKIP canonical driver not in this checkout"))
    (let [dir (fs/temp-dir! "drv")
          p   (cr/ensure-driver! dir)]
      (is (str/ends-with? p (str "driver-" driver/sha256 ".mjs")))
      (is (= driver/source (fs/read-file p)))
      (is (= p (cr/ensure-driver! dir)) "idempotent"))))

(deftest shared-conformance-cases-replay-on-every-engine
  (let [run "../conformance/code-runtime/run.mjs"
        run (cond (fs/exists? run) run (fs/exists? "conformance/code-runtime/run.mjs") "conformance/code-runtime/run.mjs")]
    (if-not (and run (sys/which "node"))
      (println "SKIP conformance runner or node missing")
      (let [d (cr/ensure-driver! (fs/temp-dir! "drv"))]
        (engines (fn [n]
                   (let [r (proc/sh ["node" run n "--driver" d] {:timeout-ms 280000})
                         out (str (:out r) (:err r))]
                     (is (= 0 (:exit r)) (str "conformance on " n " failed:\n" out))
                     (is (str/includes? out "42 passed, 0 failed") (str n ": " (last (str/split-lines out)))))))))))

;; ------------------------------------------------------ sessions and runs

(deftest ledger-lifecycle-and-run
  (engines
   (fn [n]
     (let [dir (fs/temp-dir! "cr-state")
           rt (cr/create-runtime n {:state-dir dir})
           calls (atom [])
           s (cr/open-session rt (std-ops calls) {:id "sess-1"})
           procs (ledger/list-procs dir)
           e (first procs)]
       (try
         (is (= 1 (count procs)) "one ledger entry before the first script")
         (is (= ["sess-1" n true true] [(:sessionId e) (:runtime e) (:childAlive e) (:current e)]))
         (is (= (sys/host-pid) (:hostPid e)))
         (is (every? #(not (str/blank? (str (get e %)))) [:runtimeVersion :procStart :hostStartedAt :startedAt :lastSeenAt]))
         (is (re-matches #"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ" (:startedAt e)) "startedAt is UTC RFC 3339")
         (is (str/includes? (:out (proc/sh ["ps" "-o" "command=" "-p" (str (:pid e))])) "--toolnexus-proc=sess-1")
             "the child's argv is tagged")
         (is (fs/exists? (str dir "/driver-" driver/sha256 ".mjs")) "driver written by hash")
         (let [r (cr/execute! s "const a = 1\nlet b = {x: 2}\nfunction f(n){ return n*2 }\n[a, b.x, f(3)]" {})]
           (is (= ["done" [1 2 6]] [(:status r) (:value r)])))
         (let [r (cr/execute! s "const r = await ops.read({path:'/x'})\nprint('hi')\nr" {})]
           (is (= "content:/x" (:value r)))
           (is (= ["hi"] (:events r))))
         (let [ci (first (filter #(= "read" (:name %)) @calls))]
           (is (= ["sess-1" "read"] [(:session ci) (:name ci)]) "calls are attributed to the session")
           (is (seq (:run ci)) "... and to the run"))
         (is (= 23 (:value (cr/execute! s "a + b.x + f(10)" {}))) "the scope persists")
         (is (= "caught boom" (:value (cr/execute! s "let m = 'none'\ntry { await ops.fail({}) } catch (e) { m = 'caught ' + e.message }\nm" {})))
             "an operation error is catchable")
         (let [ds (cr/check s "await ops.raed({path:'x'})")]
           (is (= 1 (count ds)))
           (is (= ["read" 1] [(:hint (first ds)) (:line (first ds))])))
         (let [r (cr/execute! s "await ops.raed({})" {})]
           (is (= "check" (:status r)) "run refuses unknown operations")
           (is (= 1 (count (:diagnostics r)))))
         (is (>= (count (cr/vars s)) 3))
         (cr/reset-session! s)
         (is (not= "number" (:value (cr/execute! s "typeof a" {}))) "reset clears the scope")
         (let [pid (:pid e) t0 (ktime/mono-ms)]
           (cr/close-session! s)
           (is (< (- (ktime/mono-ms) t0) 2500) "a clean close is quick (stdin EOF ends the child)")
           (is (empty? (ledger/list-procs dir)) "the entry is gone after a clean close")
           (is (wait-dead pid 2000) "the child is gone after close")
           (is (nil? (cr/close-session! s)) "close is idempotent"))
         (finally (cr/close-runtime! rt)))))))

(deftest detach-poll-and-cancel-by-handle
  (engines
   (fn [n]
     (let [rt (new-rt n) s (cr/open-session rt (std-ops (atom [])) {})]
       (try
         (cr/execute! s "const keep = 41" {})
         (let [r (cr/execute! s "print('start')\nconst v = await ops.slow({})\nprint('end')\nv" {:detach true :detach-after-ms 50})]
           (is (and (:detached? r) (seq (:handle r))))
           (let [p (cr/poll! s (:handle r) 0)]
             (is (= [false "running" ["start"]] [(:done? p) (:status p) (:events p)])))
           (let [p (cr/poll! s (:handle r) 4000)]
             (is (= [true "late" "done" ["end"]] [(:done? p) (:value p) (:status p) (:events p)]))))
         (let [r (cr/execute! s "1+1" {:detach true :detach-after-ms 1000})]
           (is (not (:detached? r)) "a fast run is not detached")
           (is (= 2 (:value r))))
         (let [r (cr/execute! s "try { await ops.slow({}) } catch (e) { print('caught') }\nprint('after')" {:detach true})]
           (ktime/sleep! 150)
           (is (true? (cr/cancel! s (:handle r))))
           (let [p (cr/poll! s (:handle r) 1000)]
             (is (= ["cancelled" true] [(:status p) (:done? p)]))
             (is (not-any? #{"caught" "after"} (:events p)) "a cancel is uncatchable")))
         (is (= 42 (:value (cr/execute! s "keep + 1" {}))) "the session survives a cancel")
         (finally (cr/close-runtime! rt)))))))

(deftest turn-cancel-token-cancels-the-run-not-the-session
  (engines
   (fn [n]
     (let [rt (new-rt n) s (cr/open-session rt (std-ops (atom [])) {})
           token (atom nil)]
       (try
         (cr/execute! s "const keep = 1" {})
         (proc/run-async! (fn [] (ktime/sleep! 200) (reset! token true)))
         (let [t0 (ktime/mono-ms)
               r (cr/execute! s "await ops.slow({})\n'unreachable'" {:cancel token})]
           (is (= "cancelled" (:status r)))
           (is (true? (:turn-cancelled r)))
           (is (< (- (ktime/mono-ms) t0) 2500)))
         (is (= 1 (:value (cr/execute! s "keep" {}))) "the session survives the cancel")
         (finally (cr/close-runtime! rt)))))))

(deftest timeout-keeps-session-and-waiting-pauses-the-clock
  (engines
   (fn [n]
     (let [rt (new-rt n) s (cr/open-session rt (std-ops (atom [])) {})]
       (try
         (cr/execute! s "const keep = 5" {})
         (let [r (cr/execute! s "await ops.ask({})" {:timeout-ms 300})]
           (is (= ["done" "answer"] [(:status r) (:value r)]) "a waiting operation pauses the clock"))
         (is (= "timeout" (:status (cr/execute! s "await ops.slow({})" {:timeout-ms 300}))))
         (is (= 5 (:value (cr/execute! s "keep" {}))) "the session survives a timeout")
         (finally (cr/close-runtime! rt)))))))

(deftest host-watchdog-kills-a-synchronous-loop
  (engines
   (fn [n]
     (let [dir (fs/temp-dir! "cr-state")
           rt (cr/create-runtime n {:state-dir dir :watchdog-grace-ms 300 :reply-timeout-ms 1000})
           s (cr/open-session rt (std-ops (atom [])) {})
           pid (:pid (first (ledger/list-procs dir)))
           t0 (ktime/mono-ms)
           e (try (cr/execute! s "while(true){}" {:timeout-ms 300}) nil (catch Throwable e e))]
       (try
         (is (cr/session-lost? e))
         (is (true? (:timeout (ex-data e))))
         (is (< (- (ktime/mono-ms) t0) 5000) "the watchdog is quick")
         (is (wait-dead pid 2000) "the wedged child is gone")
         (is (empty? (ledger/list-procs dir)) "no ledger entry left behind")
         (is (cr/session-lost? (try (cr/execute! s "1" {}) (catch Throwable e e))) "a lost session stays lost")
         (cr/close-session! s)
         (let [s2 (cr/open-session rt nil {})]
           (is (= 4 (:value (cr/execute! s2 "2+2" {}))) "a fresh session on the same runtime works"))
         (finally (cr/close-runtime! rt)))))))

(deftest watchdog-pauses-while-waiting
  (engines
   (fn [n]
     ;; limit 200ms + grace 100ms, but a waiting call takes 700ms: must NOT be killed
     (let [rt (new-rt n {:watchdog-grace-ms 100}) s (cr/open-session rt (std-ops (atom [])) {})]
       (try (is (= "answer" (:value (cr/execute! s "await ops.ask({})" {:timeout-ms 200}))))
            (finally (cr/close-runtime! rt)))))))

(deftest set-operations-keeps-scope
  (engines
   (fn [n]
     (let [rt (new-rt n) s (cr/open-session rt nil {})]
       (try
         (cr/execute! s "const n = 7" {})
         (cr/set-operations! s [{:name "now" :handler (fn [_ _] 3)}])
         (is (= 10 (:value (cr/execute! s "n + await ops.now({})" {}))))
         (finally (cr/close-runtime! rt)))))))

(deftest handler-context-and-input-reach-the-script
  (engines
   (fn [n]
     (let [rt (new-rt n) seen (atom nil)
           s (cr/open-session rt [{:name "who" :handler (fn [c _] (reset! seen (:context c)) "ok")}] {})]
       (try
         (is (= "ok" (:value (cr/execute! s "await ops.who({})" {:context {:parent "r9"}}))))
         (is (= {:parent "r9"} @seen))
         (is (= 6 (:value (cr/execute! s "input.x * 2" {:input {:x 3}}))))
         (finally (cr/close-runtime! rt)))))))

;; ---------------------------------------------------------------- ledger

(deftest reap-kills-orphan-after-host-died
  (let [dir (fs/temp-dir! "ledger") pid (orphan-sleep)]
    (try
      (seed! dir {:pid pid :procStart (sys/proc-start-time pid) :hostPid (dead-pid)
                  :hostStartedAt "2020-01-01T00:00:00Z" :runtime "node"})
      (let [res (ledger/reap-stale dir nil true)]
        (is (= ["would-kill"] (map :action res)) "dry run")
        (is (sys/pid-alive? pid) "a dry run kills nothing")
        (is (= 1 (count (ledger/list-procs dir))) "a dry run removes nothing"))
      (let [res (ledger/reap-stale dir nil false)]
        (is (= ["killed"] (map :action res))))
      (is (wait-dead pid 4000) "the orphan did not survive reap-stale")
      (is (empty? (ledger/list-procs dir)) "the entry is deleted")
      (finally (sys/force-kill! pid)))))

(deftest reap-escalates-to-sigkill
  (let [dir (fs/temp-dir! "ledger")
        pid (sh-pid "(trap '' TERM; while :; do sleep 1; done) >/dev/null 2>&1 & echo $!")]
    (try
      (seed! dir {:pid pid :procStart (sys/proc-start-time pid) :hostPid (dead-pid)})
      (#'ledger/reap* dir nil false 400)
      (is (wait-dead pid 4000) "a SIGTERM-ignoring child is killed after the grace")
      (finally (sys/force-kill! pid)))))

(deftest reap-pid-reuse-kills-nothing
  (let [dir (fs/temp-dir! "ledger") pid (orphan-sleep)]
    (try
      ;; a live, unrelated process now owns the recorded pid
      (seed! dir {:pid pid :procStart "2001-01-01T00:00:00Z" :hostPid (dead-pid)})
      (let [res (ledger/reap-stale dir nil false)]
        (is (= ["removed"] (map :action res)))
        (is (true? (:pidReused (first res)))))
      (ktime/sleep! 300)
      (is (sys/pid-alive? pid) "killed a process whose start time did not match")
      (is (empty? (ledger/list-procs dir)) "the stale entry is dropped")
      (finally (sys/force-kill! pid)))))

(deftest reap-never-touches-current-host-or-live-fresh-hosts
  (let [dir (fs/temp-dir! "ledger") mine (orphan-sleep) other (orphan-sleep) host2 (orphan-sleep)]
    (try
      (seed! dir {:pid mine :procStart (sys/proc-start-time mine) :hostPid (sys/host-pid)
                  :hostStartedAt (ledger/host-started-at) :sessionId "mine" :lastSeenAt (ago (* 5 3600 1000))})
      (seed! dir {:pid other :procStart (sys/proc-start-time other) :hostPid host2
                  :hostStartedAt (sys/proc-start-time host2) :sessionId "live-fresh"})
      (is (empty? (ledger/reap-stale dir nil false)) "must skip the current host and live fresh hosts")
      (is (and (sys/pid-alive? mine) (sys/pid-alive? other)))
      (is (empty? (ledger/reap-stale dir 3600000 false)) "a fresh entry is not older than 1h")
      ;; a live host that stopped refreshing: reaped with older-than, still never the current host
      (seed! dir {:pid other :procStart (sys/proc-start-time other) :hostPid host2
                  :hostStartedAt (sys/proc-start-time host2) :sessionId "live-stale" :lastSeenAt (ago (* 3 3600 1000))})
      (let [res (ledger/reap-stale dir 3600000 false)]
        (is (= [["live-stale" "killed"]] (map (juxt :sessionId :action) res))))
      (is (wait-dead other 4000))
      (is (sys/pid-alive? mine) "the current host's child survives")
      (finally (doseq [p [mine other host2]] (sys/force-kill! p))))))

(deftest reap-host-pid-reuse
  ;; the host pid is alive (it is us) but its recorded start time is not ours: that host is dead
  (let [dir (fs/temp-dir! "ledger") pid (orphan-sleep)]
    (try
      (seed! dir {:pid pid :procStart (sys/proc-start-time pid) :hostPid (sys/host-pid)
                  :hostStartedAt "1999-01-01T00:00:00Z"})
      (is (= ["killed"] (map :action (ledger/reap-stale dir nil false))))
      (finally (sys/force-kill! pid)))))

(deftest quiet-sweep-at-creation
  (let [dir (fs/temp-dir! "ledger") pid (orphan-sleep)]
    (try
      (seed! dir {:pid pid :procStart (sys/proc-start-time pid) :hostPid (dead-pid)})
      (ledger/sweep-quiet! dir)
      (is (wait-dead pid 4000) "the quiet sweep left an orphan")
      (finally (sys/force-kill! pid)))))

(deftest entry-shape-and-procs-dir
  (let [dir (fs/temp-dir! "ledger")]
    (is (= (str dir "/procs") (ledger/procs-dir dir)))
    (seed! dir {:pid 4242 :hostPid 1 :sessionId "a/b c" :runtime "bun"})
    (let [p (first (ledger/list-procs dir))]
      (is (= "a/b c" (:sessionId p)) "the file name is sanitised, the session id is not")
      (is (= #{"pid" "startedAt" "hostPid" "sessionId" "runtime" "lastSeenAt"}
             (set (map name (keys (select-keys p [:pid :startedAt :hostPid :sessionId :runtime :lastSeenAt])))))))))

(deftest killed-host-child-exits-and-entry-is-reaped
  (engines
   (fn [n]
     (let [dir (fs/temp-dir! "ledger")
           project (if (fs/exists? "deps.edn") "." "clojure")
           code (str "(require 'toolnexus.coderuntime 'toolnexus.coderuntime.ledger) "
                     "(let [rt (toolnexus.coderuntime/create-runtime " (pr-str n) " {:state-dir " (pr-str dir) "})] "
                     "(toolnexus.coderuntime/open-session rt [] {:id \"fake-host-session\"}) "
                     "(println (pr-str (select-keys (first (toolnexus.coderuntime.ledger/list-procs " (pr-str dir) ")) [:pid :hostPid]))) "
                     "(flush) @(promise))")
           host (proc/spawn ["clojure" "-M" "-e" code] {:dir project})
           line (atom nil)]
       (proc/run-async! (fn [] (reset! line (proc/read-line! host))))
       (let [end (+ (ktime/mono-ms) 90000)]
         (loop [] (when (and (nil? @line) (< (ktime/mono-ms) end)) (ktime/sleep! 50) (recur))))
       (let [ids (try (read-string @line) (catch Throwable _ nil))
             pid (:pid ids) host-pid (:hostPid ids)]
         (try
           (is (and pid host-pid) (str "the fake host said " (pr-str @line)))
           (when pid
             (sys/force-kill! host-pid)                  ; SIGKILL: no clean close
             (is (wait-dead pid 8000) "the child outlived its SIGKILLed host (stdin EOF is the primary defence)")
             (let [l (ledger/list-procs dir)]
               (is (= 1 (count l)))
               (is (and (not (:hostAlive (first l))) (not (:childAlive (first l)))) "the entry is marked stale"))
             (is (= ["removed"] (map :action (ledger/reap-stale dir nil false))) "the backstop sweep drops it"))
           (finally (try (proc/kill! host) (catch Throwable _ nil)) (when pid (sys/force-kill! pid)))))))))

(deftest procs-cli-lists-and-reaps
  (let [dir (fs/temp-dir! "ledger") pid (orphan-sleep)]
    (try
      (seed! dir {:pid pid :procStart (sys/proc-start-time pid) :hostPid (dead-pid) :runtime "node" :sessionId "cli-1"})
      (let [listed (with-out-str (ledger/-main "list" "--state-dir" dir))
            dry (with-out-str (ledger/-main "reap" "--dry-run" "--state-dir" dir))
            json-out (with-out-str (ledger/-main "list" "--json" "--state-dir" dir))]
        (is (str/includes? listed "cli-1"))
        (is (str/includes? listed "host-dead"))
        (is (str/includes? dry "would-kill"))
        (is (str/includes? json-out "\"sessionId\":\"cli-1\""))
        (is (sys/pid-alive? pid) "dry run kills nothing")
        (is (str/includes? (with-out-str (ledger/-main "reap" "--state-dir" dir)) "killed"))
        (is (wait-dead pid 4000))
        (is (str/includes? (with-out-str (ledger/-main "reap" "--state-dir" dir)) "nothing to reap"))
        (is (str/includes? (with-out-str (ledger/-main "list" "--state-dir" dir)) "no tracked processes")))
      (finally (sys/force-kill! pid)))))
