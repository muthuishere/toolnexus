;; OPT-IN client style modelled on Microsoft's FreeHand: a tiny prompt, one shell
;; tool, and a tool that lets the model prune its own history. Behaviour matches
;; golang/harness/freehand. Built only on the public toolnexus API; core is
;; untouched and nothing requires this namespace, so a user who never loads it
;; pulls in nothing.
;;
;;   (def fh (freehand/create-client {:client {:base-url ... :model ...}}))
;;   (freehand/run fh "do the thing")
;;
;; Trusted mode: automatic compaction and stop-recovery are off and the model
;; manages its own context. A one-time stderr warning says so unless
;; :acknowledge-trusted is true.
;;
;; TWO WAYS TO USE IT. The deprecated create-client/run below is the stand-alone
;; style kept for one release. The harness adapter (new-adapter / attach, further
;; down; SPEC 8D.2) layers freehand over YOUR client and toolkit instead: host
;; hooks and system prompt are chained, never replaced, bash is a normal gated tool
;; that stops when the turn is cancelled, and history drops results by call id.
(ns toolnexus.harness.freehand
  (:require [clojure.string :as str]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.client :as client]
            [toolnexus.harness :as harness]
            [toolnexus.sysproc :as sys]
            [toolnexus.tool :as tool]))

(def prompt
  "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with prune=true to replace it with a stub. Work until the task is done, then answer briefly.")

(def ^:private warned (atom false))

(def ^:private warning
  "toolnexus/freehand: trusted mode - automatic compaction and stop-recovery are off; the model manages its own context. Set :acknowledge-trusted to silence.")

(defn- warn-once! []
  (when (compare-and-set! warned false true)
    (binding [*out* *err*] (println warning))))

(defn- bash-tool [shell dir]
  (tool/tool
   {:name "bash"
    :description "Run a shell command; returns combined stdout/stderr."
    :input-schema {:type "object" :required ["command"]
                   :properties {:command {:type "string"} :timeout_seconds {:type "number"}}}
    :execute (fn [a]
               (let [v    (:timeout_seconds a)
                     secs (if (and (number? v) (pos? v)) v 120)
                     r    (proc/sh (conj (vec shell) (str (:command a)))
                                   (cond-> {:timeout-ms (long (* secs 1000))}
                                     dir (assoc :dir dir)))
                     out  (str (:out r) (:err r))]
                 (cond
                   (:timed-out? r) (tool/success (str out "\n[exit: signal: killed]"))
                   (not (zero? (long (:exit r)))) (tool/success (str out "\n[exit: exit status " (:exit r) "]"))
                   :else (tool/success out))))}))

(defn- prune-hook
  "The before-LLM hook: once the model has called history, every tool message
  except the last two messages becomes a stub. The prefix (system, tools) and
  the last turn are untouched, and tool_call_id stays, so no result is orphaned."
  [pruned]
  (fn [ev]
    (when @pruned
      (let [msgs (vec (:messages ev))
            n    (count msgs)]
        {:messages (vec (map-indexed
                         (fn [i m]
                           (if (and (map? m) (= "tool" (:role m)) (< i (- n 2)))
                             (assoc m :content "[pruned by model]")
                             m))
                         msgs))}))))

(defn create-client
  "opts: {:client <create-client opts> :shell [\"bash\" \"-lc\"] :dir \"/work\"
          :acknowledge-trusted bool}. Returns {:client c :toolkit tk}."
  [{:keys [client shell dir acknowledge-trusted]}]
  (when-not acknowledge-trusted (warn-once!))
  (let [pruned (atom false)
        hist   (tool/tool
                {:name "history"
                 :description "Prune stale tool output from your own context (prune=true)."
                 :input-schema {:type "object" :properties {:prune {:type "boolean"}}}
                 :execute (fn [_] (reset! pruned true)
                            (tool/success "ok: older tool output will be stubbed"))})
        tk     (tool/toolkit [(bash-tool (or (seq shell) ["bash" "-lc"]) dir) hist])
        c      (client/create-client
               (assoc client
                      :system-prompt prompt
                      :hooks {:before-llm (prune-hook pruned)}))]
    {:client c :toolkit tk}))

(defn run
  "Run one prompt; ctx is merged into the run context (e.g. :on-event)."
  ([fh p] (run fh p nil))
  ([{:keys [client toolkit]} p ctx]
   (client/run client p (assoc ctx :toolkit toolkit))))


;; ===========================================================================
;; SPEC 8D.2 - the harness ADAPTER (golang/harness/freehand)
;; ===========================================================================
;;
;; Layers freehand over the HOST's client and toolkit through the harness seam
;; (toolnexus.harness): bash and history are added to the host's toolkit, the
;; freehand prompt joins the host's, the prune hook and meter chain after the
;; host's hooks. bash REPLACES the builtin bash in place (keeping its :hints, so a
;; permission rule keyed on the name still applies) and is an ordinary tool, so
;; the host's permission rules, :before-tool/:after-tool and turn cancellation
;; all apply to it.
;;
;;   (def c (freehand/attach host-client {:acknowledge-trusted true}))
;;   (client/run c "do the thing" {:toolkit host-toolkit :cancel token})
;;   (client/close c)

(def one-tool-prompt
  "The text used when :hide-other-builtins makes bash the model's only built-in tool (true FreeHand)."
  "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.")

(def adapter-prompt
  "The default text: it ADDS bash and history to whatever else the host provides, so it does not claim bash is the only tool."
  "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly.")

(def ^:private adapter-warned (atom false))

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
                                     {:history {:drop ids :pruneAll prune}})))))}))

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

(defn- human-tokens [n]
  (if (>= n 1000)
    (str (str/replace (format "%.1f" (/ (double n) 1000.0)) #"\.0$" "") "k")
    (str n)))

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
                  (str (long (+ 0.5 (* 100.0 (:cache-hit-share u)))) "%")
                  "n/a")
          usd   (when cost (try (cost u) (catch Throwable _ nil)))
          price (if (number? usd) (format "$%.4f" (double usd)) "n/a")]
      (str "[meter] context " (human-tokens (:context-tokens u)) " tokens | cache hit " cache " | cost " price))))

(defn- meter-hook [last-usage cost]
  {:before-llm
   (fn [ev]
     (when-let [line (meter-line last-usage cost)]
       {:messages (conj (vec (:messages ev)) {:role "user" :content line})}))})

;; ---------------------------------------------------------------- adapter

(defn new-adapter
  "Build the freehand harness (see toolnexus.harness). Throws ex-info
  {:toolnexus/error :shell-missing} when the configured shell is not installed.
  Options:
    :dir                 working directory of bash (default: the process's)
    :shell               command prefix bash runs, default [\"bash\" \"-lc\"] (Windows unverified)
    :acknowledge-trusted silences the one-time warning; it does NOT bypass any gate
    :prompt              overrides the freehand prompt text; :prompt-mode places it
                         (:append default, :prepend, :replace - replace only on explicit opt-in)
    :hide-other-builtins drop the toolkit's other builtin tools (true FreeHand: one tool);
                         MCP tools, skills and custom tools are kept
    :prune-every-turns   batch history drops: at most once per this many model calls (default 4)
    :on-prune            fn of {:turn :stubbed} when a batch applies
    :meter               {:cost (fn [usage] usd-or-nil)} - one line per turn built from the
                         previous call's llm metric event; nil cost prints n/a, never 0
    :keep-host-compaction leave the host's :compact-on-overflow and :stop-recovery on
    :max-turns           suggested when the host set none; a host :max-turns always wins"
  [{:keys [dir shell acknowledge-trusted prompt prompt-mode hide-other-builtins
           prune-every-turns on-prune meter keep-host-compaction max-turns]}]
  (let [shell (vec (or (seq shell) ["bash" "-lc"]))]
    (when-not (sys/which (first shell))
      (throw (ex-info (str "toolnexus/freehand: shell " (pr-str (first shell)) " not found")
                      {:toolnexus/error :shell-missing :shell (first shell)})))
    (when (and (not acknowledge-trusted) (compare-and-set! adapter-warned false true))
      (binding [*out* *err*]
        (println "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set :acknowledge-trusted to silence.")))
    (let [history   (new-history (or prune-every-turns 4) on-prune)
          last-usage (atom nil)
          hooks     (harness/chain-hooks (history-hook history)
                                         (when meter (meter-hook last-usage (:cost meter))))
          mode      (keyword (name (or prompt-mode :append)))]
      (harness/harness
       {:tools
        (fn [base]
          (let [bash    (bash-adapter-tool shell dir)
                replaced (atom false)
                out     (tool/map-tools
                         base
                         (fn [t]
                           (cond
                             (= "bash" (:name t)) (do (reset! replaced true)
                                                      (cond-> bash (:hints t) (assoc :hints (:hints t))))
                             (and hide-other-builtins (= "builtin" (:source t))) nil
                             :else t)))]
            (tool/add-tools out (cond-> [] (not @replaced) (conj bash)
                                  true (conj (history-tool history))))))
        :prompt
        (fn [base]
          (let [p (or prompt (if hide-other-builtins one-tool-prompt adapter-prompt))]
            (cond
              (or (= :replace mode) (= "" (or base ""))) p
              (= :prepend mode) (str p "\n\n" base)
              :else (str base "\n\n" p))))
        :hooks (fn [] hooks)
        :client-overrides
        (fn []
          (cond-> {:disable-compaction (not keep-host-compaction)
                   :disable-stop-recovery (not keep-host-compaction)}
            max-turns (assoc :max-turns max-turns)
            meter (assoc :on-metric (fn [ev] (meter-observe last-usage ev)))))
        :close (fn [] nil)}))))

(defn attach
  "new-adapter + with-harness: the host's client with freehand layered on."
  [c opts]
  (client/with-harness c (new-adapter opts)))

(harness/register-harness "freehand" harness/harness-api (fn [cfg] (new-adapter (or cfg {}))))
