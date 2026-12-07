;; OPT-IN client style: the model sees only REPL and Poll. Inside REPL every tool
;; of the wrapped toolkit is tools.<name>(args), an RPC over the node child's
;; stdio ("@@" + JSON line out, JSON line back). Behaviour matches
;; golang/harness/codemode. Built only on the public toolnexus API; core is
;; untouched and nothing requires this namespace.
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
