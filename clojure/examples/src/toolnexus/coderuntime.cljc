;; The code runtime host (SPEC 8D, runtime protocol v1). Port of golang/coderuntime.
;;
;; A CODE RUNTIME executes model-written JavaScript in a long-lived child (node or
;; bun) over runtime protocol v1: JSON lines on the child's stdin/stdout, one shared
;; dependency-free driver (toolnexus.coderuntime.driver, byte-identical to
;; conformance/code-runtime/driver.mjs). A runtime opens SESSIONS over a set of
;; OPERATIONS (name, schema, handler); scripts reach them as ops.name(args).
;; Sessions keep top-level declarations between runs, support detached runs
;; collected with poll!, per-run cancellation, and a host-side watchdog (a
;; synchronous infinite loop cannot be interrupted inside the engine, so the host
;; kills the child and reports the session lost). node and bun are NOT sandboxes.
;;
;;   (def rt (coderuntime/create-runtime "auto" {}))           ; throws at once when missing / too old
;;   (def s  (coderuntime/open-session rt
;;             [{:name "read" :handler (fn [call args] (slurp (:path args)))}] {}))
  ;;   (coderuntime/execute! s "const a = await ops.read({path:'x'}); a.length" {})
;;   (coderuntime/close-session! s)
;;
;; An operation is {:name :description :schema :waiting :handler}; the handler is
;; (fn [call args]) with call = {:id :run :session :name :context :cancelled?},
;; returning a JSON value or throwing (the script's promise rejects with the
;; message). :waiting marks an operation that blocks on a human or other slow party:
;; the run's time limit is paused while a call to it is outstanding.
;;
;; Everything is plain data and closures (no protocol, record or java.*), so the file
;; loads the same on every host. Sessions and runtimes are maps of closures; use the
;; functions below rather than reaching into them.
(ns toolnexus.coderuntime
  (:require [clojure.string :as str]
            [koine.fs :as fs]
            [koine.json :as json]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.coderuntime.driver :as driver]
            [toolnexus.coderuntime.ledger :as ledger]
            [toolnexus.sysproc :as sys]))

(def protocol-version 1)

(def min-versions
  "The oldest engines the driver is supported on. node: the driver header requires
  >=18. bun: 1.3.14 is the oldest run against the 42 conformance cases."
  {"node" "18.0.0" "bun" "1.3.14"})

;; ----------------------------------------------------------------- errors

(defn- unavailable
  "The typed creation-time failure: {:toolnexus/error :runtime-unavailable
  :runtime :reason (:missing | :too-old | :broken) :version :min}."
  [runtime reason {:keys [version min cause]}]
  (ex-info (case reason
             :too-old (str "coderuntime: runtime " (pr-str runtime) " version " version " is below the minimum " min)
             :missing (str "coderuntime: runtime " (pr-str runtime) " not found on PATH: " cause)
             (str "coderuntime: runtime " (pr-str runtime) " unusable: " cause))
           {:toolnexus/error :runtime-unavailable :runtime runtime :reason reason
            :version version :min min}))

(defn runtime-unavailable?
  "True when e is a runtime-unavailable error (optionally of the given reason)."
  ([e] (= :runtime-unavailable (:toolnexus/error (ex-data e))))
  ([e reason] (and (runtime-unavailable? e) (= reason (:reason (ex-data e))))))

(defn session-lost?
  "True when e says the engine child died or was killed by the host watchdog."
  [e]
  (= :session-lost (:toolnexus/error (ex-data e))))

;; ----------------------------------------------------------------- config

(def ^:private default-config
  {:default-timeout-ms 120000 :watchdog-grace-ms 3000 :reply-timeout-ms 10000 :heartbeat-ms 30000})

(defn- with-defaults [cfg] (merge default-config (into {} (remove (comp nil? val) cfg))))

;; ----------------------------------------------------------------- engines

(defn parse-version
  "[major minor patch] from \"v26.7.0\", \"1.4.3\" or \"bun 1.4.3 (x)\"; nil when none."
  [s]
  (when-let [[_ a b c] (re-find #"(\d+)\.(\d+)(?:\.(\d+))?" (str s))]
    [(parse-long a) (parse-long b) (if c (parse-long c) 0)]))

(defn- version-less? [a b] (neg? (compare a b)))

(defn- default-exec [path args]
  (let [r (proc/sh (into [path] args) {:timeout-ms 10000})]
    (if (and (not (:timed-out? r)) (= 0 (:exit r)))
      (str (:out r) (:err r))
      (throw (ex-info (str "exit " (:exit r) " " (str/trim (str (:err r)))) {})))))

(defn- resolve-engine
  "Find name on PATH (or :command) and check its version; throws the typed error."
  [name cfg]
  (let [cfg  (with-defaults cfg)
        bin  (or (:command cfg) name)
        look (or (:look-path cfg) sys/which)
        path (look bin)]
    (when-not path
      (throw (unavailable name :missing {:cause (str bin " not found")})))
    (let [out  (try ((or (:exec cfg) default-exec) path ["--version"])
                    (catch Throwable e
                      (throw (unavailable name :broken {:cause (str bin " --version: " (ex-message e))}))))
          text (str/trim (str out))
          v    (or (parse-version text)
                   (throw (unavailable name :broken {:cause (str bin " --version printed " (pr-str text))})))
          mn   (get min-versions name)]
      (when (and mn (version-less? v (parse-version mn)))
        (throw (unavailable name :too-old {:version (str/join "." v) :min mn})))
      {:name name :path path :version (str/join "." v)})))

;; ----------------------------------------------------------------- driver

(defn ensure-driver!
  "Write the embedded driver to <state-dir>/driver-<sha256>.mjs (atomically, once)
  and return its path. The engine is run by path so stdin stays free for the protocol."
  [state-dir]
  (let [dir  (if (str/blank? state-dir) (ledger/state-dir) state-dir)
        path (str dir "/driver-" driver/sha256 ".mjs")]
    (fs/mkdirs! dir)
    (when-not (and (fs/exists? path) (= driver/source (fs/read-file path)))
      (ledger/atomic-write! path driver/source))
    path))

;; ------------------------------------------------------------- the session

(defn- cancelled? [token]
  (boolean (cond (nil? token) nil (fn? token) (token) :else @token)))

(defn- tail-text [s]
  (let [t (str/join "\n" (take-last 20 (proc/stderr-lines (:child s))))]
    (when-not (str/blank? t) (subs t (max 0 (- (count t) 4096))))))

(defn- with-tail [s msg]
  (if-let [t (tail-text s)] (str msg " (engine stderr: " t ")") msg))

(defn- lost-error [s]
  (when-let [l @(:lost s)]
    (ex-info (str "coderuntime: session " (:id s) " lost: " (:reason l))
             {:toolnexus/error :session-lost :session (:id s) :reason (:reason l) :timeout (:timeout l)})))

(defn- closed-error [s]
  (or (lost-error s) (ex-info "coderuntime: session is closed" {:toolnexus/error :session-closed})))

(defn- lose!
  "Mark the session lost, kill the child and fail everything in flight. The first
  reason wins. Returns the typed error."
  [s reason timeout?]
  (when (and (nil? @(:lost s)) (not @(:closed s)))
    (compare-and-set! (:lost s) nil {:reason reason :timeout (boolean timeout?)}))
  (let [lost? (some? @(:lost s))]
    (when lost?
      (try (sys/kill-tree! (:pid s)) (catch Throwable _ nil))
      (try (proc/kill! (:child s)) (catch Throwable _ nil))
      (ledger/remove-entry! (:state-dir s) (:id s)))
    (let [ws (first (reset-vals! (:waits s) {}))]
      (doseq [[_ p] ws] (deliver p ::lost)))
    (doseq [[_ r] @(:runs s)] (reset! (:cancelled r) true))
    (reset! (:stop s) true)
    (if lost? (lost-error s) (closed-error s))))

(defn- write! [s msg]
  (try (locking (:wlock s) (proc/send-line! (:child s) (json/write-str msg)))
       (catch Throwable e
         (throw (ex-info (with-tail s (str "coderuntime: writing to engine: " (ex-message e)))
                         {:toolnexus/error :engine-write})))))

(defn- send-req! [s method params]
  (when (or @(:lost s) @(:closed s)) (throw (closed-error s)))
  (let [id (swap! (:next-id s) inc)
        p  (promise)]
    (swap! (:waits s) assoc id p)
    (try (write! s (cond-> {:id id :method method} params (assoc :params params)))
         (catch Throwable e (swap! (:waits s) dissoc id) (throw e)))
    [p id]))

(defn- await-reply
  "Poll promise p to a reply; a session that is lost or closed throws; silence
  past reply-ms means the child is wedged (the session is lost). cancel-fn, when
  given, is polled and its truthy value returns ::cancelled."
  [s [p id] method reply-ms cancel-fn]
  (let [deadline (+ (ktime/mono-ms) reply-ms)]
    (loop []
      (cond
        (realized? p) (let [v @p] (if (= ::lost v) (throw (closed-error s)) v))
        (and cancel-fn (cancel-fn)) ::cancelled
        (>= (ktime/mono-ms) deadline)
        (do (swap! (:waits s) dissoc id)
            (throw (lose! s (str "no reply to " (pr-str method) " within " reply-ms "ms (engine wedged)") true)))
        :else (do (ktime/sleep! 2) (recur))))))

(defn- request
  "Send one protocol request and wait for its reply map."
  ([s method params] (request s method params nil))
  ([s method params reply-ms]
   (await-reply s (send-req! s method params) method (or reply-ms (:reply-timeout-ms (:cfg s))) nil)))

(defn- must-ok [s method params]
  (let [m (request s method params)]
    (when-not (true? (:ok m))
      (throw (ex-info (str "coderuntime: " method ": " (:error m)) {:toolnexus/error :engine-error})))
    (:result m)))

(defn- ops-wire [ops]
  (mapv (fn [o] (cond-> {:name (:name o)}
                  (not (str/blank? (:description o))) (assoc :description (:description o))
                  (:schema o) (assoc :schema (:schema o))
                  (:waiting o) (assoc :waiting true)))
        ops))

(defn- set-ops! [s ops]
  (reset! (:ops s) (into {} (map (juxt :name identity)) ops)))

(defn- on-call [s c]
  (let [call-id (:id c)
        run-id  (str (:run c))
        nm      (str (:name c))
        args    (or (:args c) {})
        op      (get @(:ops s) nm)
        st      (let [r (get @(:runs s) run-id)] (when (and r (not @(:done r))) r))
        waiting (boolean (or (:waiting c) (:waiting op)))]
    (when (and st waiting) (swap! (:waiting st) inc))
    (let [reply (fn [ok? v]
                  (when (and st waiting) (swap! (:waiting st) dec))
                  (try (write! s {:callResult (if ok? {:id call-id :ok true :result v}
                                                  {:id call-id :ok false :error (str v)})})
                       (catch Throwable _ nil)))]
      (if (or (nil? st) (nil? op) (nil? (:handler op)))
        (proc/run-async! #(reply false (str "operation " (pr-str nm) " unavailable (run " (pr-str run-id) " finished or unknown)")))
        (proc/run-async!
         (fn []
           (let [r (try [true ((:handler op) {:id call-id :run run-id :session (:id s) :name nm
                                              :context (:context st)
                                              :cancelled? (fn [] @(:cancelled st))}
                               args)]
                        (catch Throwable e [false (or (ex-message e) (str e))]))]
             (reply (first r) (second r)))))))))

(defn- dispatch [s m]
  (cond
    (map? (:call m)) (on-call s (:call m))
    (string? (:log m)) (when-let [f (:on-log s)] (try (f (str (:run m)) (:log m)) (catch Throwable _ nil)))
    (number? (:id m)) (let [id (long (:id m))
                            p  (get @(:waits s) id)]
                        (swap! (:waits s) dissoc id)
                        (when p (deliver p m)))))

(defn- read-loop [s]
  (loop []
    (when-let [line (try (proc/read-line! (:child s)) (catch Throwable _ nil))]
      (when-let [m (try (json/read-str line) (catch Throwable _ nil))]
        (when (map? m) (try (dispatch s m) (catch Throwable _ nil))))
      (recur)))
  ;; EOF: the child is gone (or closing)
  (reset! (:exited s) true)
  (lose! s "engine process exited" false)
  (ledger/remove-entry! (:state-dir s) (:id s)))

(defn- heartbeat [s]
  (loop [slept 0]
    (cond
      (or @(:stop s) @(:exited s)) nil
      (>= slept (:heartbeat-ms (:cfg s)))
      (let [e (assoc @(:entry s) :lastSeenAt (ledger/rfc3339-now))]
        (when (try (ledger/write-entry-if-present! (:state-dir s) e) (catch Throwable _ nil))
          (recur 0)))
      :else (do (ktime/sleep! 50) (recur (+ slept 50))))))

;; --------------------------------------------------------------------- runs

(defn- new-run [s {:keys [timeout-ms context]}]
  (let [id    (str (swap! (:next-run s) inc))
        limit (if (and timeout-ms (pos? timeout-ms)) timeout-ms (:default-timeout-ms (:cfg s)))
        st    {:id id :limit limit :cancelled (atom false) :waiting (atom 0)
               :detached (atom false) :done (atom false) :context context}]
    (swap! (:runs s) assoc id st)
    st))

(defn- finish-run! [st]
  (reset! (:done st) true)
  (reset! (:cancelled st) true))

(defn- diag [d]
  (cond-> {:line (:line d) :col (:col d) :message (:message d)}
    (:hint d) (assoc :hint (:hint d))))

(defn diagnostic-string
  "A diagnostic as line:col message (did you mean hint?)."
  [d]
  (str (:line d) ":" (:col d) " " (:message d)
       (when (:hint d) (str " (did you mean " (:hint d) "?)"))))

(defn- parse-run [m]
  (if (true? (:detached m))
    {:status "running" :detached? true}
    (let [r (cond-> {:status (:status m) :error (:error m) :limit (:limit m)
                     :events (vec (filter string? (:events m)))}
              (sequential? (:diagnostics m)) (assoc :status "check" :diagnostics (mapv diag (:diagnostics m))))]
      (if (true? (:ok m))
        (assoc r :status "done" :done? true :value (:result m))
        (assoc r :status (or (:status r) "error") :done? true)))))

(defn- watch
  "The host-side watchdog for one run: limit plus a grace period (the engine's own
  timer fires first on a healthy child), the clock paused while a waiting call is
  outstanding. On expiry it probes with a poll: no reply means the child is wedged,
  so it is killed and the session marked lost; a reply means the engine is alive and
  its own timer is authoritative."
  [s st]
  (let [grace (:watchdog-grace-ms (:cfg s))
        limit (:limit st)]
    (loop [elapsed 0 last (ktime/mono-ms)]
      (ktime/sleep! 25)
      (cond
        (or @(:stop s) @(:exited s) @(:done st)) nil
        :else
        (let [now (ktime/mono-ms)
              elapsed (if (pos? @(:waiting st)) elapsed (+ elapsed (- now last)))]
          (if (< elapsed (+ limit grace))
            (recur elapsed now)
            (let [m (try (request s "poll" {:handle (:id st)} 2000) (catch Throwable _ ::gone))]
              (cond
                (= ::gone m) nil
                (and (map? (:result m)) (true? (:done (:result m)))) nil
                (and (not (map? (:result m))) (not (true? (:ok m)))) nil
                :else (recur limit (ktime/mono-ms))))))))))

(defn- run* [s src {:keys [input timeout-ms detach detach-after-ms limits cancel context] :as o}]
  (let [st (new-run s o)
        params (cond-> {:session (:id s) :run (:id st) :src src :timeout_ms (:limit st)}
                 (some? input) (assoc :input input)
                 (seq limits) (assoc :limits limits)
                 detach (assoc :detach_ms (or detach-after-ms 0)))
        req (try (send-req! s "run" params)
                 (catch Throwable e (finish-run! st) (throw e)))]
    (proc/run-async! #(watch s st))
    (let [wait-ms (+ (:limit st) (:watchdog-grace-ms (:cfg s)) 60000)
          first-r (try (await-reply s req "run" wait-ms #(cancelled? cancel))
                       (catch Throwable e (finish-run! st) (throw e)))
          turn-cancelled? (= ::cancelled first-r)
          m (if turn-cancelled?
              ;; the turn was cancelled: stop this run (not the session), then collect its final reply
              (do (try (request s "cancel" {:run (:id st)} 3000) (catch Throwable _ nil))
                  (try (await-reply s req "run" 3000 nil)
                       (catch Throwable e (finish-run! st) (throw e))))
              first-r)
          res (assoc (parse-run m) :handle (:id st))]
      (cond
        (:detached? res) (do (reset! (:detached st) true) res)
        :else (do (finish-run! st)
                  (cond-> res turn-cancelled? (assoc :turn-cancelled true)))))))

(defn- poll* [s handle wait-ms]
  (let [m (request s "poll" (cond-> {:handle handle} (and wait-ms (pos? wait-ms)) (assoc :wait_ms wait-ms))
                   (+ (or wait-ms 0) (:reply-timeout-ms (:cfg s))))]
    (when-not (true? (:ok m))
      (throw (ex-info (str "coderuntime: poll " handle ": " (:error m)) {:toolnexus/error :engine-error})))
    (let [v (:result m)
          r {:handle handle :status (:status v) :done? (true? (:done v)) :error (:error v)
             :value (:value v) :events (vec (filter string? (:events v)))}]
      (when (:done? r)
        (when-let [st (get @(:runs s) handle)] (finish-run! st)))
      r)))

(defn- close* [s]
  (when (compare-and-set! (:closed s) false true)
    (let [ws (first (reset-vals! (:waits s) {}))]
      (doseq [[_ p] ws] (deliver p ::lost)))
    (doseq [[_ r] @(:runs s)] (reset! (:cancelled r) true))
    (reset! (:stop s) true)
    ;; the polite shutdown: stdin EOF (the driver exits on it), a short wait, then kill
    (proc/run-async! (fn [] (try (proc/close! (:child s)) (catch Throwable _ nil))))
    (when (nil? (proc/await-exit! (:child s) 2000))
      (try (sys/kill-tree! (:pid s)) (catch Throwable _ nil))
      (try (proc/kill! (:child s)) (catch Throwable _ nil)))
    (ledger/remove-entry! (:state-dir s) (:id s))
    (when-let [f (:on-close s)] (f s)))
  nil)

(defn- open* [e cfg ops {:keys [id limits on-log]} on-close]
  (let [id     (or id (str "s" (sys/host-pid) "-" (ktime/now-ms) "-" (subs (str (random-uuid)) 0 6)))
        driver (or (:driver-path cfg) (ensure-driver! (:state-dir cfg)))
        child  (proc/spawn ["sh" "-c" "echo $$; exec \"$@\"" "sh" (:path e) driver (str "--toolnexus-proc=" id)]
                           {:env {"TOOLNEXUS_PROC" id}})
        pid    (try (parse-long (str/trim (or (proc/read-line! child) ""))) (catch Throwable _ nil))
        s      {:id id :cfg cfg :engine e :child child :pid pid :state-dir (:state-dir cfg)
                :wlock (atom nil) :waits (atom {}) :ops (atom {}) :runs (atom {})
                :lost (atom nil) :closed (atom false) :stop (atom false) :exited (atom false)
                :next-id (atom 0) :next-run (atom 0) :entry (atom nil)
                :on-log on-log :limits limits :on-close on-close}]
    (set-ops! s ops)
    (proc/run-async! #(read-loop s))
    (try
      ;; handshake: version, create, session.open
      (let [r (request s "version" nil)]
        (when-not (= protocol-version (get-in r [:result :protocol]))
          (throw (ex-info (str "coderuntime: engine driver speaks protocol " (pr-str (:result r))
                               ", host speaks " protocol-version) {}))))
      (must-ok s "create" (cond-> {:operations (ops-wire ops)} limits (assoc :limits limits)))
      (must-ok s "session.open" {:session id})
      (let [started (ledger/rfc3339-now)
            entry   {:pid pid :startedAt started :procStart (sys/proc-start-time pid)
                     :hostPid (sys/host-pid) :hostStartedAt (ledger/host-started-at)
                     :runtime (:name e) :runtimeVersion (:version e) :sessionId id :lastSeenAt started}]
        (reset! (:entry s) entry)
        (ledger/write-entry! (:state-dir cfg) entry))
      (catch Throwable ex
        (let [m (with-tail s (ex-message ex))]
          (reset! (:closed s) true)
          (try (sys/kill-tree! pid) (catch Throwable _ nil))
          (try (proc/kill! child) (catch Throwable _ nil))
          (throw (if (= m (ex-message ex)) ex (ex-info m (or (ex-data ex) {})))))))
    (proc/run-async! #(heartbeat s))
    {:id id
     :run (fn [src o] (run* s src o))
     :check (fn [src] (mapv diag (:diagnostics (must-ok s "check" {:src src}))))
     :poll (fn [handle wait-ms] (poll* s handle wait-ms))
     :cancel (fn [handle]
               (let [res (must-ok s "cancel" {:run handle})]
                 (when-let [st (get @(:runs s) handle)] (reset! (:cancelled st) true))
                 (true? (:cancelled res))))
     :vars (fn [] (vec (sort-by :name (:vars (must-ok s "session.vars" {:session id})))))
     :reset (fn [] (must-ok s "session.reset" {:session id}) nil)
     :set-operations (fn [new-ops]
                       (set-ops! s new-ops)
                       (must-ok s "create" (cond-> {:operations (ops-wire new-ops)} limits (assoc :limits limits)))
                       nil)
     :alive? (fn [] (and (not @(:closed s)) (nil? @(:lost s))))
     :pid pid
     :close (fn [] (close* s))}))

;; ---------------------------------------------------------- session API

(defn execute!
  "Execute src (an async function body; top-level declarations persist). opts:
  :input (the script's global input), :timeout-ms (default the runtime's; the
  clock pauses while a waiting operation call is outstanding), :detach and
  :detach-after-ms (hand back a handle when still running; collect with poll!),
  :limits {:max_calls :max_events}, :cancel (a cancel token - an atom or a 0-arg
  fn; when it fires the RUN is stopped, not the session, and the result carries
  :turn-cancelled true), :context (any value, handed to operation handlers).
  Returns {:status (done|error|cancelled|timeout|limit|check|running) :done? :detached?
  :handle :value :error :events :diagnostics :limit}. Throws a session-lost error
  (see session-lost?) when the child died or the watchdog killed it."
  [session src opts]
  ((:run session) src (or opts {})))

(defn check
  "Pre-flight: syntax errors and unknown operation names as [{:line :col :message :hint}]; runs nothing."
  [session src]
  ((:check session) src))

(defn poll!
  "Events since the last poll and, when :done?, the outcome of a detached run, waiting up to wait-ms."
  ([session handle] (poll! session handle 0))
  ([session handle wait-ms] ((:poll session) handle wait-ms)))

(defn cancel!
  "Stop a run by handle; the session keeps its scope. True when something was cancelled."
  [session handle]
  ((:cancel session) handle))

(defn vars "The session's persisted top-level bindings, sorted by name." [session] ((:vars session)))
(defn reset-session! "Clear the session scope (running runs are cancelled)." [session] ((:reset session)))
(defn set-operations!
  "Replace the operation set; the scope is kept."
  [session ops]
  ((:set-operations session) ops))
(defn session-alive? [session] ((:alive? session)))
(defn close-session! "End the session and its child. Idempotent." [session] ((:close session)))

;; -------------------------------------------------------------- runtimes

(defn- engine-runtime [e cfg]
  (let [cfg (with-defaults cfg)
        sessions (atom {})
        shut (atom false)]
    {:name (:name e) :version (:version e) :path (:path e)
     :open (fn [ops o]
             (when @shut (throw (ex-info "coderuntime: runtime is closed" {})))
             (let [s (open* e cfg ops (or o {}) (fn [sess] (swap! sessions dissoc (:id sess))))]
               (swap! sessions assoc (:id s) s)
               s))
     :close (fn []
              (reset! shut true)
              (doseq [[_ s] @sessions] (try ((:close s)) (catch Throwable _ nil)))
              nil)}))

(defonce ^:private registry (atom {}))

(defn register-runtime!
  "Register a runtime factory (fn [cfg]) -> runtime under name (replacing an earlier one).
  The factory MUST throw a runtime-unavailable error at once when its engine is unusable."
  [name factory]
  (swap! registry assoc (str name) factory)
  nil)

(defn runtime-names [] (vec (sort (keys @registry))))

(defn create-runtime
  "Resolve the runtime registered under name (node, bun, auto; nil/\"\" is auto) and
  check the engine NOW: missing, too old or broken throws a runtime-unavailable error
  before any script runs. cfg: :state-dir :default-timeout-ms (120000) :watchdog-grace-ms
  (3000) :reply-timeout-ms (10000) :heartbeat-ms (30000) :command (engine binary) :look-path
  and :exec (injectable, for tests) :driver-path (run this driver file instead)."
  [name cfg]
  (let [n (if (str/blank? (str name)) "auto" (str name))]
    (if-let [f (get @registry n)]
      (f (or cfg {}))
      (throw (ex-info (str "coderuntime: unknown runtime " (pr-str n) " (registered: "
                           (str/join ", " (runtime-names)) ")")
                      {:toolnexus/error :unknown-runtime :name n})))))

(defn open-session
  "Open one persistent script scope backed by one engine child, over ops. opts: :id
  (names the session; the ledger key), :limits {:max_calls :max_events}, :on-log
  (fn [run text]) for each print() line as it happens. The child is recorded in the
  process ledger before any script runs."
  [runtime ops opts]
  ((:open runtime) ops opts))

(defn close-runtime! "End every session this runtime opened. Idempotent." [runtime] ((:close runtime)))

(doseq [n ["node" "bun"]]
  (register-runtime! n (fn [cfg] (engine-runtime (resolve-engine n cfg) cfg))))

(register-runtime!
 "auto"
 (fn [cfg]
   (loop [names ["node" "bun"] errs []]
     (if-let [n (first names)]
       (let [r (try [:ok (resolve-engine n cfg)] (catch Throwable e [:err (ex-message e)]))]
         (if (= :ok (first r))
           (engine-runtime (second r) cfg)
           (recur (rest names) (conj errs (second r)))))
       (throw (unavailable "auto" :missing {:cause (str "no usable engine: " (str/join "; " errs))}))))))
