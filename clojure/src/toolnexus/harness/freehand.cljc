;; The freehand harness (SPEC 8D "freehand"): a tiny prompt, ONE model tool (bash), and a
;; context the model keeps itself in a file. Built only on the public toolnexus API; core
;; is untouched and nothing requires this namespace, so a user who never loads it pulls in
;; nothing. Behaviour matches golang/harness/freehand byte for byte.
;;
;;   (def c (freehand/attach host-client {:acknowledge-trusted true}))
;;   (client/run c "do the thing" {:toolkit host-toolkit})
;;   (client/close c)
;;
;; THE DEFAULT SURFACE. The model sees exactly one tool, bash (plus history under
;; :keep-history-tool, plus any :model-tools). Every other host tool is BRIDGED: reachable
;; from bash as
;;
;;   tn-tool list [PREFIX] | tn-tool help NAME | tn-tool call NAME '<json>'
;;
;; over named pipes in a private 0700 directory (no network listener). Each bridged call
;; passes the hooks (:hooks, else the hooks of the client running the run) as a normal tool
;; call with id <bash call id>.<n> and :parent-id the bash call id. Built-in tools other than
;; bash are dropped. The model's context is the file transcript.json in the state directory:
;; it edits it with bash, the framework adopts, refuses or rolls back the edit.
;;
;; :keep-tools restores the exact 0.32 surface (every host tool a model tool, bash replacing
;; the built-in bash, history added, no bridge, no transcript file).
;;
;; THE DEPRECATED STAND-ALONE CLIENT (create-client / run) is kept one release as a thin
;; wrapper over the adapter, on an empty toolkit.
(ns toolnexus.harness.freehand
  (:require [clojure.string :as str]
            [koine.env :as env]
            [koine.fs :as fs]
            [koine.process :as proc]
            [koine.text :as text]
            [koine.time :as ktime]
            [toolnexus.client :as client]
            [toolnexus.harness :as harness]
            [toolnexus.harness.freehand.base :as base]
            [toolnexus.harness.freehand.bridge :as bridge]
            [toolnexus.harness.freehand.transcript :as tr]
            [toolnexus.sysproc :as sys]
            [toolnexus.tool :as tool]))

(def system-prompt
  "The pinned freehand system prompt ({transcript_path} is filled in per run)."
  base/system-prompt)

(def system-prompt-with-history base/system-prompt-with-history)
(def history-sentence base/history-sentence)
(def bash-description base/bash-description)
(def hooks-notice base/hooks-notice)

(def prompt
  "The :keep-tools text when :hide-other-builtins makes bash the model's only built-in tool."
  base/keep-tools-prompt)

(def one-tool-prompt
  "Alias of prompt (the 0.32 name)."
  base/keep-tools-prompt)

(def adapter-prompt
  "The :keep-tools text: it ADDS bash and history to whatever else the host provides."
  base/keep-tools-adapter-prompt)

(def ^:private adapter-warned (atom false))
(def ^:private hooks-warned (atom false))

(defn- warn-line! [s] (binding [*out* *err*] (println s)))

;; ---------------------------------------------------------------- the 0.32 bash tool

(defn- cancelled?
  "Is the run's cancel token set? (an atom holding a truthy value, or a 0-arg fn)"
  [token]
  (boolean (cond (nil? token) nil (fn? token) (token) :else @token)))

(defn- run-shell
  "Run command under shell (a vector, e.g. [\"bash\" \"-lc\"]) with stdout and stderr
  merged. Returns {:out :exit :timed-out? :cancelled?}. A cancelled or timed-out
  command is killed together with its descendants."
  [shell dir command secs cancel]
  (let [child (proc/spawn (into ["sh" "-c" "echo $$; exec 2>&1; exec \"$@\"" "sh"]
                                (conj (vec shell) command))
                          (cond-> {} dir (assoc :dir dir)))
        pid   (try (parse-long (str/trim (or (proc/read-line! child) ""))) (catch Throwable _ nil))
        out   (atom [])
        done  (atom false)
        _     (proc/run-async!
               (fn []
                 (loop []
                   (when-let [l (try (proc/read-line! child) (catch Throwable _ nil))]
                     (swap! out conj l)
                     (recur)))
                 (reset! done true)))
        deadline (+ (ktime/mono-ms) (long (* secs 1000)))
        stop!  (fn [] (sys/kill-tree! pid) (try (proc/kill! child) (catch Throwable _ nil)))
        text   (fn [] (apply str (map #(str % "\n") @out)))]
    (loop []
      (cond
        @done        {:out (text) :exit (proc/await-exit! child 2000)}
        (cancelled? cancel) (do (stop!) (ktime/sleep! 20) {:out (text) :cancelled? true})
        (>= (ktime/mono-ms) deadline) (do (stop!) (ktime/sleep! 20) {:out (text) :timed-out? true})
        :else        (do (ktime/sleep! 10) (recur))))))

(defn bash-adapter-tool
  "The cancellable bash tool: {:name \"bash\"} taking command and timeout_seconds
  (default 120). Cancelling the turn kills the command and ends the call with
  [cancelled]."
  [shell dir]
  (tool/tool
   {:name "bash"
    :description "Run a shell command; returns combined stdout/stderr."
    :input-schema {:type "object" :required ["command"]
                   :properties {:command {:type "string"} :timeout_seconds {:type "number"}}}
    :context? true
    :execute (fn bash
               ([a] (bash a nil))
               ([a ctx]
               (let [v    (:timeout_seconds a)
                     secs (if (and (number? v) (pos? v)) v 120)
                     r    (run-shell shell dir (str (:command a)) secs (:cancel ctx))]
                 (cond
                   (:cancelled? r) (tool/failure (str (:out r) "\n[cancelled]"))
                   (:timed-out? r) (tool/success (str (:out r) "\n[exit: signal: killed]"))
                   (not= 0 (:exit r)) (tool/success (str (:out r) "\n[exit: exit status " (:exit r) "]"))
                   :else (tool/success (:out r))))))}))


;; ---------------------------------------------------------------- the bash tool

(defn- shq [s] (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn- exclude-script
  "Unset the environment variables whose name matches a glob (path.Match on the name, e.g.
  \"*KEY*\"). koine cannot list or remove variables, so the shell wrapper does it."
  [patterns]
  (let [ps (keep (fn [p]
                   (let [p (str p)]
                     (when (and (not= "" p) (re-matches #"[A-Za-z0-9_*?\[\]!^-]+" p))
                       (str/replace p "[^" "[!"))))
                 patterns)]
    (if (empty? ps)
      ""
      (str "for n in $(env | sed -n 's/^\\([A-Za-z_][A-Za-z0-9_]*\\)=.*/\\1/p'); do case $n in "
           (str/join "|" ps) ") unset $n;; esac; done; "))))

(defn- posix-shell? [prog]
  (let [b (let [i (str/last-index-of (str prog) "/")] (if i (subs prog (inc i)) (str prog)))]
    (contains? #{"bash" "sh" "dash" "zsh" "ksh" "ash" "busybox"} b)))

(defn- run-command!
  "Run command under shell (a vector, e.g. [\"bash\" \"-lc\"]) with stdout and stderr merged
  into out-file (so the bytes are exact and the full output is already kept). Returns
  {:exit :elapsed-ms} | {:timed-out? :elapsed-ms} | {:cancelled? :elapsed-ms}. A cancelled or
  timed-out command is killed together with its descendants."
  [{:keys [shell dir command secs cancel out-file exclude-env exports]}]
  ;; sh stays as the parent rather than exec'ing: a shell ended by signal N then exits
  ;; 128+N on both hosts (cljgo alone reports a signalled child as -1). sh's own stderr is
  ;; /dev/null and the output redirect is made in the subshell (dash makes a plain command's
  ;; redirect in the parent), so sh's "Killed" notice never enters the output.
  (let [script (str "echo $$; exec </dev/null; exec 3>" (shq out-file) " 2>/dev/null; "
                    (exclude-script exclude-env)
                    (apply str (for [[k v] exports] (str "export " k "=" (shq v) "; ")))
                    "(exec \"$@\" >&3 2>&3 3>&-); exit $?")
        t0 (ktime/mono-ms)
        child (proc/spawn (into ["sh" "-c" script "sh"] (conj (vec shell) command))
                          (cond-> {} dir (assoc :dir dir)))
        pid (try (parse-long (str/trim (or (proc/read-line! child) ""))) (catch Throwable _ nil))
        deadline (+ t0 (long (* secs 1000)))
        stop! (fn [] (sys/kill-tree! pid) (try (proc/kill! child) (catch Throwable _ nil)))
        done (fn [m] (try (proc/close! child) (catch Throwable _ nil)) (assoc m :elapsed-ms (- (ktime/mono-ms) t0)))]
    (loop []
      (let [code (proc/await-exit! child 10)]
        (cond
          (some? code) (done {:exit code})
          (cancelled? cancel) (do (stop!) (ktime/sleep! 20) (done {:cancelled? true}))
          (>= (ktime/mono-ms) deadline) (do (stop!) (ktime/sleep! 20) (done {:timed-out? true}))
          :else (recur))))))

(defn- num-arg [args k]
  (let [v (get args k)]
    (cond (number? v) v
          (string? v) (try (let [x (parse-double (str/trim v))] x) (catch Throwable _ nil))
          :else nil)))

(defn bash-tool
  "The freehand bash tool (SPEC 8D): command and timeout_s (alias timeout_seconds), the
  output cut at the output cap, then a tail line [exit N, S.Ss] or [killed after Ts
  timeout]; the full output is kept in <state dir>/outputs/t<TTT>_c<K>.txt. With a bridge
  and a non-empty tool set every command gets the tn-tool directory on PATH (prepended in
  the command too, since a login shell's profile may reset PATH) and TOOLNEXUS_BRIDGE /
  _CALL_ID / _RUN in its environment."
  [ad br set]
  (let [o (:o ad) shell (:shell ad)]
    (tool/tool
     {:name "bash" :description base/bash-description :context? true
      :input-schema {:type "object" :required ["command"]
                     :properties {:command {:type "string" :description "the command line, run by bash -lc"}
                                  :timeout_s {:type "integer" :description "seconds before the command is killed (default 120)"}}}
      :execute
      (fn bash
        ([args] (bash args nil))
        ([args ctx]
         (let [secs (let [d (long (or (:default-timeout-s o) 0))
                          d (if (pos? d) d base/default-timeout-s)
                          v (num-arg args :timeout_s) v2 (num-arg args :timeout_seconds)]
                      (cond (and v (pos? v)) (long v) (and v2 (pos? v2)) (long v2) :else d))
               run (:run ctx)
               st (when run ((:run-for ad) run))
               cmd0 (let [c (get args :command)] (cond (string? c) c (nil? c) "<nil>" :else (str c)))
               alloc (when st (tr/alloc-output! st))
               tmp (when-not alloc (fs/temp-dir! "fh-out-"))
               out-file (or alloc (str tmp "/out.txt"))
               call-id (let [c (:call-id ctx)] (if (str/blank? (str c)) "bash" c))
               cancel (fn [] (boolean (or (cancelled? (:cancel ctx)) (some-> (:ended run) deref))))
               token (when (and br set)
                       (bridge/enter! br {:set set :parent call-id :cancel (:cancel ctx) :ended (:ended run) :info run
                                          :save (when st (fn [parts] (tr/save-tool-parts! st parts)))}))
               exports (when token
                         [["TOOLNEXUS_BRIDGE" (:dir br)] ["TOOLNEXUS_CALL_ID" call-id] ["TOOLNEXUS_RUN" token]
                          ["PATH" (str (:dir br) ":" (or (env/get-env "PATH") ""))]])
               command (if (and token (posix-shell? (first shell)))
                         (str "PATH=\"$TOOLNEXUS_BRIDGE:$PATH\"; export PATH; " cmd0)
                         cmd0)]
           (try
             (let [r (run-command! {:shell shell :dir (:dir o) :command command :secs secs :cancel cancel
                                    :out-file out-file :exclude-env (:exclude-env o) :exports exports})
                   out (or (try (when (fs/exists? out-file) (fs/read-file out-file)) (catch Throwable _ nil)) "")
                   shown-file (when alloc out-file)]
               (cond
                 (:cancelled? r) (tool/failure (str out "\n[cancelled]"))
                 :else (tool/success
                        (base/bash-result out (base/max-chars (:tool-output-max-chars o)) shown-file
                                          (boolean (:timed-out? r)) secs (or (:exit r) -1) (:elapsed-ms r)))))
             (finally
               (when token (bridge/leave! br token))
               (when tmp (try (fs/delete-tree! tmp) (catch Throwable _ nil))))))))})))

;; ---------------------------------------------------------------- history

(defn- stub-text [id] (str "[pruned by model: call " id "]"))

(defn new-history
  "The shared state of the history tool and its prune hook: the call ids the model
  asked to drop, queued until the next batch boundary, and the ids already
  stubbed (re-applied every turn so the prompt prefix stays stable). `every` is
  the batch size: queued drops are applied at most once per that many model
  calls (<=1 applies on the next call). `on-prune` (nil ok) is called with
  {:turn n :stubbed [ids]} when a batch applies."
  [every on-prune]
  (atom {:every (max 1 (long (or every 1))) :on-prune on-prune
         :pending [] :prune-all false :applied #{} :turn 0 :last-apply 0}))

(defn- tool-result-ids [msgs]
  (vec (keep (fn [m] (when (and (map? m) (= "tool" (:role m)) (seq (str (:tool_call_id m))))
                       (str (:tool_call_id m))))
             msgs)))

(defn- stub-messages
  "msgs with the results of ids (a set) replaced by stubs; [msgs n]. The input is not mutated."
  [msgs ids]
  (let [n (atom 0)
        out (mapv (fn [m]
                    (if (and (map? m) (= "tool" (:role m)) (contains? ids (str (:tool_call_id m))))
                      (do (swap! n inc) (assoc m :content (stub-text (str (:tool_call_id m)))))
                      m))
                  msgs)]
    [out @n]))

(defn history-tool
  "The model-facing history tool. {:drop [call ids]} queues those tool results to
  be replaced by stubs; the deprecated {:prune true} queues every tool result
  outside the last two messages. The result's :metadata :history carries the
  queued ids so a host's :after-tool hook (which also sees the call's own id) can
  audit what the model dropped."
  [state]
  (tool/tool
   {:name "history"
    :description "Drop stale tool output from your own context. Pass drop=[call ids] to replace those tool results with short stubs (applied in batches, not immediately)."
    :input-schema {:type "object"
                   :properties {:drop {:type "array" :items {:type "string"}
                                       :description "tool call ids whose results to stub"}
                                :prune {:type "boolean"
                                        :description "deprecated: stub every tool result except the last two messages"}}}
    :execute (fn [a]
               (let [ids   (vec (remove str/blank? (map (comp str/trim str) (:drop a))))
                     prune (true? (:prune a))]
                 (if (and (empty? ids) (not prune))
                   (tool/failure "nothing to drop: pass drop=[call ids]")
                   (do (swap! state (fn [s] (cond-> (update s :pending into ids) prune (assoc :prune-all true))))
                       (tool/success (str "ok: " (count ids) " tool result(s) queued to be stubbed")
                                     {:history {:drop (when (seq ids) ids) :pruneAll prune}})))))}))

(defn history-hook
  "The prune hook over state (the exported building block, for hosts that compose
  their own harness): a :before-llm hook that rewrites the messages so applied
  ids carry stubs. Queued ids are applied only when at least :every model calls
  have passed since the last batch, so the prefix changes rarely. Stubbing never
  removes a message, so no tool result is orphaned."
  [state]
  {:before-llm
   (fn [ev]
     (let [msgs (vec (:messages ev))
           [s0 s1 stubbed]
           (let [s @state
                 t (inc (:turn s))
                 s (assoc s :turn t)]
             (if (and (or (seq (:pending s)) (:prune-all s)) (>= (- t (:last-apply s)) (:every s)))
               (let [present (tool-result-ids msgs)
                     want    (cond-> (set (:pending s))
                               (:prune-all s) (into (tool-result-ids (subvec msgs 0 (max 0 (- (count msgs) 2))))))
                     new-ids (vec (sort (filter (fn [id] (and (want id) (not (contains? (:applied s) id)))) (distinct present))))
                     s2 (-> s (update :applied into new-ids)
                            (assoc :pending [] :prune-all false :last-apply t))]
                 [s s2 new-ids])
               [s s []]))]
       (reset! state s1)
       (when (seq (:applied s1))
         (let [[out n] (stub-messages msgs (:applied s1))]
           (when-let [f (:on-prune s1)]
             (when (seq stubbed) (f {:turn (:turn s1) :stubbed stubbed})))
           (when (pos? n) {:messages out})))))})

;; ------------------------------------------------------------------ meter

(defn- meter-observe [last-usage ev]
  (when (and (= "llm" (:event ev))
             (not= "error" (:status ev))
             (or (not (number? (:status ev))) (<= 200 (:status ev) 299)))
    (let [n    (fn [k] (long (or (get ev k) 0)))
          share (double (or (:cache_hit_share ev) 0.0))
          read (n :cache_read_tokens) write (n :cache_write_tokens)
          ctx  (if (and (pos? share) (pos? read))
                 (long (+ 0.5 (/ (double read) share)))
                 (+ (n :prompt_tokens) write))]
      (reset! last-usage {:model (:model ev) :context-tokens ctx :prompt-tokens (n :prompt_tokens)
                          :completion-tokens (n :completion_tokens) :cache-read-tokens read
                          :cache-write-tokens write :cache-hit-share share}))))

(defn- meter-line [last-usage cost]
  (when-let [u @last-usage]
    (let [cache (if (pos? (+ (:cache-read-tokens u) (:cache-write-tokens u)))
                  (str (base/fmt-fixed (* 100.0 (:cache-hit-share u)) 0) "%")
                  "n/a")
          usd   (when cost (try (cost u) (catch Throwable _ nil)))
          price (if (number? usd) (str "$" (base/fmt-fixed (double usd) 4)) "n/a")]
      (str "[meter] context " (base/human-tokens (:context-tokens u)) " tokens | cache hit " cache " | cost " price))))

(defn- meter-hook [last-usage cost]
  {:before-llm
   (fn [ev]
     (when-let [line (meter-line last-usage cost)]
       {:messages (conj (vec (:messages ev)) {:role "user" :content line})}))})


;; ---------------------------------------------------------------- the adapter

(defn- default-env-fn
  "The facts of the Environment line, read once per call from the machine."
  [work-dir shell]
  (fn []
    (let [out (fn [argv] (try (str/trim (str (:out (proc/sh argv {:timeout-ms 2000})))) (catch Throwable _ "")))
          os (str/lower-case (out ["uname" "-s"]))
          os (cond (= os "darwin") "darwin" (str/starts-with? os "linux") "linux" (= os "") "unknown" :else os)
          root (let [r (try (proc/sh ["git" "-C" work-dir "rev-parse" "--show-toplevel"] {:timeout-ms 2000}) (catch Throwable _ nil))]
                 (if (and r (zero? (or (:exit r) 1))) (str/trim (str (:out r))) ""))]
      {:cwd work-dir :os os :shell (first shell) :date (out ["date" "+%Y-%m-%d"]) :git-root root})))

(defn- work-dir-of [dir]
  (let [r (proc/sh ["sh" "-c" "cd \"$1\" 2>/dev/null && pwd" "sh" (or dir ".")] {:timeout-ms 5000})]
    (let [p (str/trim (str (:out r)))] (if (= "" p) (or dir ".") p))))

(defn- state-dir!
  "Pick (and create) the run's state directory."
  [a run]
  (let [o (:o a) base-dir (:state-dir o)
        private? (str/blank? (str base-dir))
        base-dir (if private?
                   (or @(:temp-root a)
                       (let [r (str (fs/temp-dir! "toolnexus-freehand-state-"))] (reset! (:temp-root a) r) r))
                   base-dir)
        conv (:conversation-id run)
        dir (cond
              (not (str/blank? (str conv))) (str base-dir "/" (base/safe-dir-name conv))
              (or private? (pos? (get @(:busy a) base-dir 0)))
              (str base-dir "/" (base/safe-dir-name (let [id (:id run)] (if (str/blank? (str id)) (str "run-" (ktime/now-ms)) id))))
              :else base-dir)]
    (tr/ensure-dir! dir)
    dir))

(defn- context-info [base set fell-back?]
  (if (or (nil? set) fell-back?)
    {}
    (let [tk-skills (get-in base [:skills :skills])
          skill-tool (get (:by-key set) "skill")]
      {:bridged (count (:names set))
       :servers (vec (text/sort-strings (remove #(= "builtin" %) (keys (:statuses base)))))
       :skills (if (and skill-tool (= "skill" (:source skill-tool)))
                 (base/skill-lines tk-skills)
                 [])})))

(defn- attach-run!
  "Open the run's state: its directory, the stored transcript of a resumed conversation, and
  the facts for the first-message context block."
  [a run base set fell-back?]
  (let [rid (or (:id run) "")]
    (or (get @(:runs a) rid)
        (try
          (let [dir (state-dir! a run)
                st (tr/new-state a dir (or (:style run) "openai"))]
            (swap! (:runs a) assoc rid st)
            (swap! (:busy a) update dir (fnil inc 0))
            (tr/load! st)
            (tr/s! st :info (context-info base set fell-back?))
            st)
          (catch Throwable e
            (when (compare-and-set! (:state-warned a) false true)
              (warn-line! (str "toolnexus/freehand: cannot create the state directory (" (or (ex-message e) (str e)) "); this run has no transcript.json")))
            nil)))))

(defn- end-run! [a run]
  (let [rid (or (:id run) "")]
    (when-let [st (get @(:runs a) rid)]
      (tr/flush! st)
      (swap! (:runs a) (fn [m] (if (identical? (get m rid) st) (dissoc m rid) m)))
      (swap! (:busy a) (fn [m] (let [n (dec (get m (:dir st) 1))] (if (pos? n) (assoc m (:dir st) n) (dissoc m (:dir st)))))))
    nil))

(defn- keep-model-tool? [o name]
  (and (not= name "bash") (not= name "history") (boolean (some #(= name %) (:model-tools o)))))

(defn- keep-tools-toolkit
  "The 0.32 mapping: base with bash replacing the built-in bash in place (keeping its hints)
  or added when absent, plus history."
  [a base]
  (let [o (:o a) replaced (atom false)
        bash (bash-adapter-tool (:shell a) (:dir o))
        out (tool/map-tools base
                            (fn [t]
                              (cond
                                (= "bash" (:name t)) (do (reset! replaced true)
                                                         (cond-> bash (:hints t) (assoc :hints (:hints t))))
                                (and (:hide-other-builtins o) (= "builtin" (:source t))) nil
                                :else t)))]
    (tool/add-tools out (cond-> [] (not @replaced) (conj bash) true (conj (history-tool (:history a)))))))

(defn- bridge-hooks
  "The hooks a tn-tool call of this bridge run passes: :hooks, else the host hooks of the
  client running the run (however the adapter was layered)."
  [a brun]
  (or (:hooks (:o a)) (:host-hooks (:info brun))))

(defn- ensure-bridge!
  "The adapter's bridge: {:bridge b} or {:error msg} (once it failed to start it stays failed)."
  [a]
  (or (when-let [b @(:bridge a)] {:bridge b})
      (when-let [e @(:bridge-err a)] {:error e})
      (try (let [b (bridge/start! (:seq a) (fn [brun] (bridge-hooks a brun)))]
             (if (compare-and-set! (:bridge a) nil b)
               {:bridge b}
               (do (bridge/close! b) {:bridge @(:bridge a)})))
           (catch Throwable e
             (reset! (:bridge-err a) (or (ex-message e) (str e)))
             {:error (or (ex-message e) (str e))}))))

(defn- fallback-toolkit [a base]
  (let [o (:o a) out (keep-tools-toolkit a base)
        core (base/core-text o)
        keep (if (str/blank? (str (:prompt o)))
               (if (:hide-other-builtins o) base/keep-tools-prompt base/keep-tools-adapter-prompt)
               (:prompt o))
        catalog (str (:skills-prompt base))
        mode (:prompt-mode o)]
    (assoc out :system-prompt-fn
           (fn [system]
             (let [system (base/swap-core (str system) core keep mode)]
               (cond (= "" catalog) system (= "" system) catalog :else (str system "\n\n" catalog)))))))

(defn- tools-for-run [a run base]
  (let [o (:o a)]
    (if (:keep-tools o)
      (keep-tools-toolkit a base)
      (let [bash-hints (atom nil) bridged (atom []) kept (atom [])]
        (doseq [t (vals (:tools base))]
          (cond
            (keep-model-tool? o (:name t)) (swap! kept conj t)
            (= "bash" (:name t)) (reset! bash-hints (:hints t))
            (= "relay" (:source t)) nil
            (= "builtin" (:source t)) nil
            :else (swap! bridged conj t)))
        (let [br+err (when (seq @bridged) (ensure-bridge! a))
              br (:bridge br+err)
              fell-back? (boolean (:error br+err))
              set (when (and br (not fell-back?)) (bridge/tool-set base @bridged))
              st (attach-run! a run base set fell-back?)]
          (when fell-back?
            (when (compare-and-set! (:fallback-warned a) false true)
              (warn-line! (str "toolnexus/freehand: " (:error br+err) "; offering the host tools as model tools (KeepTools) instead"))))
          (if fell-back?
            (fallback-toolkit a base)
            (let [out (-> (tool/map-tools base (fn [_] nil))
                          (tool/add-tools (cond-> [(cond-> (bash-tool a br set) @bash-hints (assoc :hints @bash-hints))]
                                            (:keep-history-tool o) (conj (history-tool (:history a)))
                                            true (into @kept))))
                  path (let [p (:transcript-path-in-shell o)]
                         (if (str/blank? (str p)) (when st (tr/transcript-path st)) p))]
              (assoc out :system-prompt-fn
                     (fn [system] (if (str/blank? (str path)) system (base/fill-path system path)))))))))))

(defn- transcript-hooks
  "The default surface's hooks: sync and render before every model call, the meter after it,
  sync at every round boundary."
  [a]
  (let [o (:o a)
        hist-apply (when (:keep-history-tool o)
                     (fn [send]
                       (let [r ((:before-llm (history-hook (:history a))) {:messages send})]
                         (or (:messages r) send))))]
    {:before-llm (fn [ev]
                   (when-let [st ((:run-for a) (:run ev))]
                     {:send (tr/before-call! st (:messages ev) hist-apply)}))
     :after-llm (fn [ev]
                  (when-let [st ((:run-for a) (:run ev))]
                    (tr/observe! st (:model ev) (:usage ev)))
                  nil)
     :after-round (fn [ev]
                    (when-let [st ((:run-for a) (:run ev))]
                      (tr/after-round! st (:messages ev)))
                    nil)}))

(defn- build-adapter
  "The adapter (no warnings printed). See new-adapter for the options."
  [o0]
  (let [shell (vec (or (seq (:shell o0)) ["bash" "-lc"]))]
    (when-not (sys/which (first shell))
      (throw (ex-info (str "toolnexus/freehand: shell " (pr-str (first shell)) " not found")
                      {:toolnexus/error :shell-missing :shell (first shell)})))
    (let [o (assoc o0 :prompt-mode (keyword (name (or (:prompt-mode o0) :append))))
          work-dir (work-dir-of (:dir o))
          runs (atom {})
          a0 {:o o :shell shell :work-dir work-dir :now (or (:now-fn o) ktime/now-ms)
              :env-fn (default-env-fn work-dir shell)
              :history (new-history (or (:prune-every-turns o) 4) (:on-prune o))
              :runs runs :busy (atom {}) :temp-root (atom nil) :bridge (atom nil) :bridge-err (atom nil)
              :seq (atom 0) :state-warned (atom false) :fallback-warned (atom false)
              :run-for (fn [run] (get @runs (or (:id run) "")))}
          last-usage (atom nil)
          a (assoc a0 :last-usage last-usage)
          keep? (:keep-tools o)
          hooks (if keep?
                  (harness/chain-hooks (history-hook (:history a))
                                       (when (:meter o) (meter-hook last-usage (get-in o [:meter :cost]))))
                  (transcript-hooks a))]
      (harness/harness
       {:tools (fn [base] (tools-for-run a nil base))
        :tools-for-run (fn [run base] (tools-for-run a run base))
        :end-run (fn [run] (end-run! a run))
        :prompt (fn [base] (base/compose-prompt o base))
        :hooks (fn [] hooks)
        :client-overrides
        (fn []
          (if keep?
            (cond-> {:disable-compaction (not (:keep-host-compaction o))
                     :disable-stop-recovery (not (:keep-host-compaction o))}
              (:max-turns o) (assoc :max-turns (:max-turns o))
              (:meter o) (assoc :on-metric (fn [ev] (meter-observe last-usage ev))))
            (cond-> {:disable-stop-recovery (not (:keep-host-compaction o))
                     :on-rejected (fn [ev]
                                    (when-let [st ((:run-for a) (:run ev))]
                                      (tr/on-rejected! st ev)))}
              (:max-turns o) (assoc :max-turns (:max-turns o)))))
        :close (fn []
                 (let [br @(:bridge a) root @(:temp-root a)]
                   (reset! (:bridge a) nil) (reset! (:temp-root a) nil)
                   (reset! runs {}) (reset! (:busy a) {})
                   (when br (try (bridge/close! br) (catch Throwable _ nil)))
                   (when root (try (fs/delete-tree! root) (catch Throwable _ nil)))
                   nil))}))))

(defn- warn-trusted! [o]
  (when (and (not (:acknowledge-trusted o)) (compare-and-set! adapter-warned false true))
    (warn-line! "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set :acknowledge-trusted to silence.")))

(defn new-adapter
  "Build the freehand harness (see toolnexus.harness). Throws ex-info
  {:toolnexus/error :shell-missing} when the configured shell is not installed. Calls made
  through tn-tool pass :hooks; use attach to gate them with the host client's hooks.
  Options:
    :dir                 working directory of bash (default: the process's)
    :shell               command prefix bash runs, default [\"bash\" \"-lc\"]; it may run commands
                         elsewhere ([\"docker\" \"exec\" \"-i\" \"c\" \"bash\" \"-lc\"]): then set
                         :transcript-path-in-shell
    :acknowledge-trusted silences the one-time warning; it does NOT bypass any gate
    :prompt              replaces the pinned system prompt (it may use {transcript_path});
                         :prompt-mode places it (:append default, :prepend, :replace)
    :keep-tools          restore the 0.32 surface: every host tool a model tool, bash replaces the
                         built-in bash, history added, no tn-tool bridge, no transcript file
    :keep-history-tool   add the history tool (drop=[call ids]) and its sentence to the one-tool surface
    :model-tools         names of host tools that stay model tools beside bash (not bridged)
    :hide-other-builtins drop the other built-in tools under :keep-tools (deprecated: the default
                         surface already drops them)
    :hooks               {:before-tool f :after-tool f}: gate for calls made through tn-tool; by default
                         the hooks of the client running the run
    :prune-every-turns   batch history drops: at most once per this many model calls (default 4)
    :on-prune            fn of {:turn :stubbed} when a batch applies
    :meter               {:cost f}: the :keep-tools (0.32) meter (deprecated; use :cost)
    :keep-host-compaction leave stop recovery on (and, under :keep-tools, the host's compaction)
    :max-turns           suggested when the host set none; a host :max-turns always wins
    :state-dir           holds transcript.json, blobs/ and outputs/. Absent: a private temp directory
                         per run, removed on close. Set: used as given (a subdirectory per
                         conversation id), kept on close, and a resumed conversation continues from it
    :default-timeout-s   bash's timeout when the model sets none (default 120)
    :tool-output-max-chars cut longer bash output in the middle (default 40000, negative = no cap)
    :image-max-bytes     caps an image the model adds by path (default 20 MiB)
    :no-meter            turn the meter note off
    :cost                (fn [usage]) -> usd or nil (unknown: the cost segment is omitted)
    :context-window      the model's window in tokens, for the meter
    :on-meter            receives each call's usage and meter line
    :on-transcript-edit  told of every adopted, refused or rolled-back edit
    :exclude-env         environment variable globs removed from bash's environment (e.g. \"*KEY*\")
    :transcript-path-in-shell the transcript path the prompt names, when :shell sees the state dir elsewhere"
  [o]
  (let [a (build-adapter o)]
    (warn-trusted! o)
    (when (and (not (:keep-tools o)) (nil? (:hooks o)) (compare-and-set! hooks-warned false true))
      (warn-line! base/hooks-notice))
    a))

(defn attach
  "new-adapter + with-harness: the host's client with freehand layered on. Calls made through
  tn-tool pass the client's hooks (:hooks overrides)."
  [c opts]
  (let [a (build-adapter opts)]
    (warn-trusted! opts)
    (client/with-harness c a)))

;; ---------------------------------------------------------------- the deprecated stand-alone client

(defn create-client
  "DEPRECATED: use attach (or client/with-harness over new-adapter). The old stand-alone
  client, kept one release as a thin wrapper over the adapter, on an empty toolkit.
  opts: {:client <create-client opts> :shell :dir :acknowledge-trusted ...the adapter options}.
  Returns {:client c :toolkit tk}."
  [opts]
  (let [a (new-adapter (assoc opts
                              :prune-every-turns 1     ; the old prune took effect on the next call
                              :keep-history-tool true))] ; the old client offered history
    {:client (client/with-harness (client/create-client (:client opts)) a)
     :toolkit (tool/toolkit [])}))

(defn run
  "Run one prompt; ctx is merged into the run context (e.g. :on-event)."
  ([fh p] (run fh p nil))
  ([{:keys [client toolkit]} p ctx]
   (client/run client p (assoc ctx :toolkit toolkit))))

(harness/register-harness "freehand" harness/harness-api (fn [cfg] (new-adapter (or cfg {}))))
