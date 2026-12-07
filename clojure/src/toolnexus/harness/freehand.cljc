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
(ns toolnexus.harness.freehand
  (:require [clojure.string :as str]
            [koine.process :as proc]
            [toolnexus.client :as client]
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
