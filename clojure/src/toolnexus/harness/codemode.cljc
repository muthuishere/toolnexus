;; OPT-IN client style: the model sees only REPL and Poll. Inside REPL every tool
;; of the wrapped toolkit is tools.<name>(args), an RPC over the node child's
;; stdio ("@@" + JSON line out, JSON line back). Behaviour matches
;; golang/harness/codemode. Built only on the public toolnexus API; core is
;; untouched and nothing requires this namespace.
;;
;; THIS FILE HAS TWO SHAPES. create-client/run (below, deprecated, kept one release)
;; is the stand-alone style over a node -e child per call. The harness ADAPTER
;; (new-adapter / attach, at the end; SPEC 8D.2) layers codemode over YOUR client
;; and toolkit through the harness seam, over a persistent node or bun session
;; (toolnexus.coderuntime, protocol v1): scripts call ops.name(args), declarations
;; persist between REPL calls, inner calls pass :before-tool/:after-tool when
;; :inner-hooks is set, and cancelling the turn stops the run.
;;
;; Inner calls deliberately skip hooks and permission gating - that is the point
;; of the style; only the outer REPL call passes them. A one-time stderr warning
;; says so unless :acknowledge-trusted is true.
(ns toolnexus.harness.codemode
  (:require [clojure.string :as str]
            [koine.env :as env]
            [koine.fs :as fs]
            [koine.json :as json]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.client :as client]
            [toolnexus.coderuntime :as coderuntime]
            [toolnexus.coderuntime.ledger :as ledger]
            [toolnexus.harness :as harness]
            [toolnexus.tool :as tool]))

(def prompt
  "You have two tools. REPL runs JavaScript (Node): every available capability is a function tools.<name>(args) returning a string; use await, Promise.all for parallel calls, log(...) to print. Set detach=true to run long work in the background, then call Poll to collect the output. Only what you log is returned to you. Available tools: ")

(def ^:private prelude
  "const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a||{}}))})});
const log=(...a)=>console.log(a.map(x=>typeof x==='string'?x:JSON.stringify(x)).join(' '));")

(def ^:private warned (atom false))

(def ^:private warning
  "toolnexus/codemode: trusted mode - calls made inside REPL scripts do not pass :before-tool/:after-tool or permission gating; only the outer REPL call does. Set :acknowledge-trusted to silence.")

(defn- warn-once! []
  (when (compare-and-set! warned false true)
    (binding [*out* *err*] (println warning))))

(defn- on-path? [cmd]
  (let [file? (fn [p] (and (fs/exists? p) (not (fs/directory? p))))]
    (if (str/includes? cmd "/")
      (file? cmd)
      (some (fn [d] (file? (str (if (str/blank? d) "." d) "/" cmd)))
            (str/split (or (env/get-env "PATH") "") #":")))))

(defn- rpc-answer [tk line]
  (let [m    (json/read-str (subs line 2))
        r    (tool/execute tk (str (:name m)) (or (:args m) {}))]
    (json/write-str {:id (:id m) :result (str (:output r))})))

(defn- run-script
  "Run JS in a node child; service RPC lines concurrently so Promise.all really
  fans out. A script past limit-ms has its child killed. Returns trimmed output."
  [tk node limit-ms code]
  (let [script (str prelude "(async()=>{" code
                    "\n})().then(()=>process.exit(0)).catch(e=>{console.log('error: '+(e&&e.message||e));process.exit(1)})")
        child  (try (proc/spawn ["sh" "-c" "exec \"$@\" 2>&1" "sh" node "-e" script])
                    (catch Throwable e e))]
    (if (instance? Throwable child)
      (str "error: " (ex-message child))
      (let [lock      (atom nil)
            done      (atom false)
            timed-out (atom false)
            out       (atom [])
            deadline  (+ (ktime/mono-ms) limit-ms)]
        (proc/run-async!
         (fn []
           (loop []
             (cond
               @done nil
               (>= (ktime/mono-ms) deadline)
               (do (reset! timed-out true)
                   (try (proc/kill! child) (catch Throwable _ nil)))
               :else (do (ktime/sleep! 20) (recur))))))
        (loop []
          (when-let [l (try (proc/read-line! child) (catch Throwable _ nil))]
            (if (str/starts-with? l "@@")
              (proc/run-async!
               (fn []
                 (let [ans (try (rpc-answer tk l)
                                (catch Throwable e
                                  (json/write-str {:id (:id (try (json/read-str (subs l 2)) (catch Throwable _ nil)))
                                                   :result (str "error: " (ex-message e))})))]
                   (locking lock
                     (try (proc/send-line! child ans) (catch Throwable _ nil))))))
              (swap! out conj l))
            (recur)))
        (let [code* (proc/await-exit! child 2000)]
          (reset! done true)
          (when (proc/alive? child) (try (proc/kill! child) (catch Throwable _ nil)))
          (let [o (str/join "" (map #(str % "\n") @out))
                o (cond
                    @timed-out (str o "error: script timed out\n")
                    (and (some? code*) (not (zero? code*)) (= "" o)) (str "error: exit status " code* "\n")
                    :else o)]
            (str/trim o)))))))

(defn create-client
  "opts: {:client <create-client opts> :tools <toolkit exposed inside REPL>
          :node \"node\" :script-timeout-ms 120000 :acknowledge-trusted bool}.
  Throws if the runtime is not found. Returns {:client c :toolkit front}."
  [{:keys [client tools node script-timeout-ms acknowledge-trusted]}]
  (when-not acknowledge-trusted (warn-once!))
  (let [node (or node "node")
        _    (when-not (on-path? node)
               (throw (ex-info (str "codemode: runtime " (pr-str node) " not found")
                               {:runtime node})))
        limit (or script-timeout-ms 120000)
        next-id (atom 0)
        events  (atom [])
        pending (atom [])
        repl (tool/tool
              {:name "REPL"
               :description "Run JavaScript. Every capability is tools.<name>(args). detach=true runs in the background; collect with Poll."
               :input-schema {:type "object" :required ["code"]
                              :properties {:code {:type "string"} :detach {:type "boolean"}}}
               :execute (fn [a]
                          (let [code (str (:code a))]
                            (if (true? (:detach a))
                              (let [id (swap! next-id inc)
                                    p  (promise)]
                                (swap! pending conj p)
                                (proc/run-async!
                                 (fn []
                                   (let [o (run-script tools node limit code)]
                                     (swap! events conj {:id id :out o})
                                     (deliver p true))))
                                (tool/success (str "script " id " detached; call Poll")))
                              (tool/success (run-script tools node limit code)))))})
        poll (tool/tool
              {:name "Poll"
               :description "Wait for detached scripts to finish and return their output."
               :input-schema {:type "object" :properties {}}
               :execute (fn [_]
                          (doseq [p @pending] @p)
                          (reset! pending [])
                          (let [evs (first (reset-vals! events []))]
                            (if (empty? evs)
                              (tool/success "(no pending events)")
                              (tool/success (str/join "\n" (map #(str "script " (:id %) ": " (:out %)) evs))))))})
        front (tool/toolkit [repl poll])]
    {:client (client/create-client
              (assoc client :system-prompt (str prompt (str/join ", " (tool/tool-names tools)))))
     :toolkit front}))

(defn run
  "Run one prompt; ctx is merged into the run context (e.g. :on-event)."
  ([cm p] (run cm p nil))
  ([{:keys [client toolkit]} p ctx]
   (client/run client p (assoc ctx :toolkit toolkit))))


;; ===========================================================================
;; SPEC 8D.2 - the harness ADAPTER (golang/harness/codemode)
;; ===========================================================================
;;
;;   (def c (codemode/attach host-client {:runtime "auto" :inner-hooks true
;;                                        :hooks host-hooks :acknowledge-trusted true}))
;;   (client/run c "..." {:toolkit host-toolkit :cancel token})
;;   (client/close c)          ; kills the engine children
;;
;; The model sees only REPL and Poll. Inside REPL every tool of the host's toolkit is
;; an async function ops.name(args); scripts keep their top-level declarations
;; between calls, can fan out with Promise.all and can be detached and collected
;; with Poll. It never replaces the host's hooks or system prompt. Scripts run with
;; the engine's full authority (node and bun are not sandboxes).

(def adapter-prompt
  "You have two tools: REPL and Poll. REPL runs JavaScript (node or bun). Every capability is an async function ops.<name>(args) that returns a string; use await, and Promise.all to run calls in parallel. Top-level const, let and function declarations persist between REPL calls. print(...) prints a line; the value of the last expression is returned too. Set detach=true to run long work in the background, then call Poll to collect its output. A run that throws returns \"error: <message>\".")

(def ^:private adapter-warned (atom false))

(defn- signature [t]
  (let [props (:properties (:input-schema t))
        req   (set (map name (:required (:input-schema t))))
        ks    (sort (map name (keys props)))
        parts (concat (filter req ks) (map #(str % "?") (remove req ks)))
        d     (let [l (str/trim (first (str/split-lines (str/trim (str (:description t)))) ))
                    l (or l "")]
                (if (> (count l) 100) (str (subs l 0 100) "...") l))]
    (str (:name t) "({" (str/join ", " parts) "})" (when-not (str/blank? d) (str " - " d)))))

(defn- op-list [tools]
  (str/join "\n" (map #(str "- ops." (signature %)) (sort-by :name (vals tools)))))

(defn- fmt
  "A run (or poll) result as the text the model sees."
  [r]
  (let [events (vec (:events r))
        tail   (case (:status r)
                 "done" (when (some? (:value r))
                          [(if (string? (:value r)) (:value r) (json/write-str (:value r)))])
                 "check" (into ["error: check failed"] (map coderuntime/diagnostic-string (:diagnostics r)))
                 "timeout" ["error: script timed out"]
                 "cancelled" ["error: cancelled"]
                 [(str "error: " (if (str/blank? (:error r)) (:status r) (:error r)))])
        out    (str/trim (str/join "\n" (concat events tail)))]
    (if (= "" out) "(no output)" out)))

(defn- cancelled? [token]
  (boolean (cond (nil? token) nil (fn? token) (token) :else @token)))

(defn- via-hooks
  "One inner call through the host's :before-tool/:after-tool (and so its permission
  gate), the REPL call as :parent-id."
  [hooks base t name args parent counter]
  (let [parent (if (str/blank? (str parent)) "repl" parent)
        id     (str parent "." (swap! counter inc))
        before (:before-tool hooks)
        after  (:after-tool hooks)
        ov     (when before
                 (before (cond-> {:name name :args args :id id :parent-id parent}
                           (:hints t) (assoc :hints (:hints t)))))]
    (if (:result ov)
      (:result ov)        ; denied or answered by the gate; :after-tool does not run
      (let [args (or (:args ov) args)
            res  (tool/execute base name args)
            ov2  (when after (after {:name name :args args :result res :id id :parent-id parent}))]
        (or (:result ov2) res)))))

(defn new-adapter
  "Build the codemode harness (see toolnexus.harness). The engine is resolved and
  version-checked HERE, so a missing or too-old node/bun fails now with a
  runtime-unavailable error (coderuntime/runtime-unavailable?), not on the model's
  first call. The child itself is spawned on the first REPL call. A quiet sweep
  kills children left by dead hosts. Options:
    :runtime            \"node\", \"bun\" or \"auto\" (node, then bun; default)
    :script-timeout-ms  caps one script (default 120000); the clock pauses while a waiting
                        operation is outstanding; a host watchdog enforces it even on a
                        synchronous infinite loop by killing the engine child
    :acknowledge-trusted silences the one-time warning
    :inner-hooks        route every inner ops call through :hooks :before-tool/:after-tool
                        (and so the host's permission gate), the REPL call as :parent-id.
                        Off by default: inner calls run the toolkit directly
    :hooks              the host's hooks map, used for inner calls when :inner-hooks is on
                        (a harness is not handed the host's hooks, so pass the same map you
                        gave the client)
    :tools              a toolkit; lets the system prompt list the operations (otherwise the
                        list is in the REPL tool description, built from the toolkit the loop hands over)
    :max-turns          suggested when the host set none
    :state-dir          overrides the toolnexus state directory (driver copy, process ledger)
    :code-runtime       an injected ready runtime (tests, custom engines); :runtime is ignored
    :runtime-config     extra coderuntime config (:watchdog-grace-ms :reply-timeout-ms :command ...)"
  [{:keys [runtime script-timeout-ms acknowledge-trusted inner-hooks hooks tools max-turns
           state-dir code-runtime runtime-config]}]
  (when (and (not acknowledge-trusted) (compare-and-set! adapter-warned false true))
    (binding [*out* *err*]
      (println (str "toolnexus/codemode: trusted mode - scripts run in node/bun with full authority"
                    (if inner-hooks
                      "; inner ops calls pass :before-tool/:after-tool (:inner-hooks)"
                      "; calls made inside REPL scripts do not pass :before-tool/:after-tool or permission gating, only the outer REPL call does (set :inner-hooks to route them)")
                    ". Set :acknowledge-trusted to silence."))))
  (let [own? (nil? code-runtime)
        rt   (or code-runtime
                 (coderuntime/create-runtime (or runtime "auto")
                                             (cond-> (merge {:state-dir state-dir} runtime-config)
                                               script-timeout-ms (assoc :default-timeout-ms script-timeout-ms))))
        _    (when own? (ledger/sweep-quiet! state-dir))
        timeout-ms (or script-timeout-ms 120000)
        base    (atom nil)
        tmap    (atom {})
        op-key  (atom nil)
        sess    (atom nil)
        pending (atom [])
        finished (atom {})
        inner   (atom 0)
        closed  (atom false)
        lock    (atom nil)
        set-base! (fn [tk]
                    (reset! base tk)
                    (reset! tmap (into {} (comp (remove #(#{"REPL" "Poll"} (:name %))) (map (juxt :name identity)))
                                       (vals (:tools tk)))))
        handler (fn [nm]
                  (fn [call args]
                    (let [tk @base t (get @tmap nm)]
                      (when-not tk (throw (ex-info (str "operation " (pr-str nm) ": no toolkit") {})))
                      (let [res (if (and inner-hooks hooks)
                                  (via-hooks hooks tk t nm args (:parent (:context call)) inner)
                                  (tool/execute tk nm args))]
                        (when (:isError res) (throw (ex-info (str (:output res)) {})))
                        (:output res)))))
        ops     (fn []
                  (mapv (fn [nm] (let [t (get @tmap nm)]
                                   {:name nm :description (:description t) :schema (:input-schema t)
                                    :handler (handler nm)}))
                        (sort (keys @tmap))))
        session (fn []
                  (locking lock
                    (when @closed (throw (ex-info "codemode: harness is closed" {})))
                    (let [key (str/join "\u0000" (sort (keys @tmap)))]
                      (cond
                        (nil? @sess) (let [s (coderuntime/open-session rt (ops) {})]
                                       (reset! sess s) (reset! op-key key) s)
                        (not= key @op-key) (do (coderuntime/set-operations! @sess (ops)) (reset! op-key key) @sess)
                        :else @sess))))
        drop-session (fn [lost]
                       (locking lock
                         (when (identical? @sess lost) (reset! sess nil) (reset! pending [])))
                       (when lost (try (coderuntime/close-session! lost) (catch Throwable _ nil))))
        forget  (fn [h] (swap! pending (fn [p] (vec (remove #{h} p)))))
        lost-text (fn [e] (let [d (ex-data e)]
                            (if (:timeout d)
                              (str "error: script timed out (" (:reason d) "); the session state was lost")
                              (str "error: " (:reason d) "; the session state was lost"))))
        exec-repl
        (fn repl
         ([a] (repl a nil))
         ([a ctx]
          (let [code   (str (:code a))
                detach (true? (:detach a))
                s      (try (session) (catch Throwable e e))]
            (if (instance? Throwable s)
              (tool/failure (str "error: " (ex-message s)))
              (try
                (let [res (coderuntime/execute! s code {:timeout-ms timeout-ms :detach detach
                                                        :cancel (:cancel ctx)
                                                        :context {:parent (:call-id ctx)}})]
                  (cond
                    (:turn-cancelled res) (tool/failure "[cancelled]")
                    detach (do (swap! pending conj (:handle res))
                               (when-not (:detached? res) (swap! finished assoc (:handle res) (fmt res)))
                               (tool/success (str "script " (:handle res) " detached; call Poll")))
                    :else (let [o (fmt res)] (if (= "done" (:status res)) (tool/success o) (tool/failure o)))))
                (catch Throwable e
                  (cond
                    (coderuntime/session-lost? e) (do (drop-session s) (tool/failure (lost-text e)))
                    (cancelled? (:cancel ctx)) (tool/failure "[cancelled]")
                    :else (tool/failure (str "error: " (ex-message e))))))))))
        exec-poll
        (fn poll
         ([a] (poll a nil))
         ([a ctx]
          (let [s       @sess
                handles (if (not (str/blank? (str (:handle a)))) [(str (:handle a))] @pending)
                wait?   (if (contains? a :wait) (not (false? (:wait a))) true)]
            (if (empty? handles)
              (tool/success "(no pending events)")
              (loop [hs handles lines []]
                (if-let [h (first hs)]
                  (let [fin (get @finished h)]
                    (cond
                      (some? fin) (do (swap! finished dissoc h) (forget h)
                                      (recur (rest hs) (conj lines (str "script " h ": " fin))))
                      (nil? s) (do (forget h) (recur (rest hs) lines))
                      :else
                      (let [r (loop []
                                (let [r (try (coderuntime/poll! s h (if wait? 500 0))
                                             (catch Throwable e e))]
                                  (cond
                                    (instance? Throwable r) r
                                    (or (:done? r) (not wait?)) r
                                    (cancelled? (:cancel ctx)) ::cancelled
                                    :else (recur))))]
                        (cond
                          (and (instance? Throwable r) (coderuntime/session-lost? r))
                          (do (drop-session s) (tool/failure (str "error: " (:reason (ex-data r)) "; the session state was lost")))
                          (= ::cancelled r) (tool/failure "[cancelled]")
                          (and (instance? Throwable r) (cancelled? (:cancel ctx))) (tool/failure "[cancelled]")
                          (instance? Throwable r)
                          (do (forget h) (recur (rest hs) (conj lines (str "script " h ": error: " (ex-message r)))))
                          (not (:done? r))
                          (recur (rest hs) (cond-> lines (seq (:events r)) (conj (str "script " h " (running): " (str/join "\n" (:events r))))))
                          :else (do (forget h)
                                    (recur (rest hs)
                                           (conj lines (str "script " h ": "
                                                            (fmt (cond-> (assoc r :done? true)
                                                                   (and (not= "done" (:status r)) (str/blank? (:error r)))
                                                                   (assoc :error (:status r)))))))))))) 
                  (tool/success (if (empty? lines) "(no pending events)" (str/join "\n" lines)))))))))
        repl-tool (fn []
                    (tool/tool
                     {:name "REPL"
                      :description (str "Run JavaScript. Every capability is ops.<name>(args); declarations persist between calls. detach=true runs in the background; collect with Poll."
                                        (when (and (nil? tools) (seq @tmap)) (str " Operations:\n" (op-list @tmap))))
                      :input-schema {:type "object" :required ["code"]
                                     :properties {:code {:type "string"} :detach {:type "boolean"}}}
                      :context? true
                      :execute exec-repl}))
        poll-tool (tool/tool
                   {:name "Poll"
                    :description "Wait for detached scripts to finish and return their output."
                    :input-schema {:type "object"
                                   :properties {:handle {:type "string" :description "one script (default: all detached scripts)"}
                                                :wait {:type "boolean" :description "wait for completion (default true); false returns what is available now"}}}
                    :context? true
                    :execute exec-poll})]
    (when tools (set-base! tools))
    (assoc
     (harness/harness
      {:tools (fn [b]
                (when b (set-base! b))
                (tool/add-tools (tool/map-tools b (fn [_] nil)) [(repl-tool) poll-tool]))
       :prompt (fn [b]
                 (let [p (cond-> adapter-prompt tools (str "\n\nOperations:\n" (op-list @tmap)))]
                   (if (str/blank? b) p (str b "\n\n" p))))
       :client-overrides (fn [] (when max-turns {:max-turns max-turns}))
       :close (fn []
                (let [s (locking lock
                          (when-not @closed (reset! closed true) (let [s @sess] (reset! sess nil) (or s ::none))))]
                  (when s
                    (when (not= ::none s) (try (coderuntime/close-session! s) (catch Throwable _ nil)))
                    (when own? (try (coderuntime/close-runtime! rt) (catch Throwable _ nil))))
                  nil))})
     :runtime rt)))

(defn attach
  "new-adapter + with-harness: the host's client with codemode layered on."
  [c opts]
  (client/with-harness c (new-adapter opts)))

(harness/register-harness "codemode" harness/harness-api (fn [cfg] (new-adapter (or cfg {}))))
