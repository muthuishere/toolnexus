;; SPEC 8D.2 - the freehand harness ADAPTER. Port of golang/harness/freehand/adapter_test.go.
;; Hermetic: in-process models; the bash tests need a POSIX sh and bash on PATH.
(ns toolnexus.freehand-adapter-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [koine.fs :as fs]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.client :as client]
            [toolnexus.harness :as harness]
            [toolnexus.harness.freehand :as freehand]
            [toolnexus.harnesstest :as harnesstest]
            [toolnexus.tool :as tool]))

(defn- script
  "An in-process model: step i answers steps[i] (the last repeats); every request is kept.
  Returns [generate reqs]."
  ([steps] (script steps nil))
  ([steps usage]
   (let [reqs (atom [])]
     [(fn [req]
        (let [n (count @reqs)]
          (swap! reqs conj req)
          (cond-> (nth steps (min n (dec (count steps)))) usage (assoc :usage usage))))
      reqs])))

(defn- call-bash [id cmd] {:tool-calls [{:id id :name "bash" :arguments {:command cmd}}]})
(defn- call-history [id & drop] {:tool-calls [{:id id :name "history" :arguments {:drop (vec drop)}}]})
(defn- say [s] {:content s})

(defn- tool-msg [req id]
  (or (some (fn [m] (when (and (= "tool" (:role m)) (= id (:tool_call_id m))) (:content m))) (:messages req))
      "<absent>"))

(defn- hostc [gen & {:as extra}]
  (client/create-in-process-client (merge {:model "m" :generate gen} extra)))

(def ^:private ack {:acknowledge-trusted true})

(deftest kit
  (harnesstest/run-kit {:new (fn [] (freehand/new-adapter ack))
                        :cancel-tool "bash" :cancel-args {:command "sleep 30"}}))

(deftest keep-tools-host-tools-stay-model-tools-and-prompt-appends
  (let [[gen reqs] (script [(call-bash "c1" "echo hi-from-shell")
                            {:tool-calls [{:id "k1" :name "srv_ping" :arguments {}}]}
                            (say "the shell said hi")])
        c  (freehand/attach (hostc gen :system-prompt "HOST-PROMPT") (assoc ack :keep-tools true))
        tk (tool/toolkit [(tool/tool {:name "srv_ping" :source "mcp" :description "ping" :input-schema {:type "object"}
                                      :execute (fn [_] (tool/success "pong"))})])
        r  (client/run c "go" {:toolkit tk})
        sys (:content (first (:messages (first @reqs))))]
    (is (= "the shell said hi" (:text r)))
    (is (str/includes? (tool-msg (nth @reqs 1) "c1") "hi-from-shell") "bash output is fed back")
    (is (= "pong" (tool-msg (nth @reqs 2) "k1")) "the host's MCP-sourced tool stays callable")
    (is (str/starts-with? sys "HOST-PROMPT\n\n") "freehand prompt appends to the host's")
    (is (str/includes? sys "bash"))
    (is (= ["srv_ping"] (tool/tool-names tk)) "the host toolkit is not mutated")))

(deftest deny-rule-blocks-bash-and-cancel-kills-sleep
  (let [dir (fs/temp-dir! "fh")
        marker (str dir "/marker")
        seen (atom [])
        hooks {:before-tool (fn [ev]
                              (swap! seen conj (:name ev))
                              (when (and (= "bash" (:name ev)) (str/includes? (str (:command (:args ev))) "touch"))
                                {:result {:output "denied by policy" :isError true}}))}
        ;; the host toolkit already has its own bash; freehand's replaces it and the same name-keyed rule gates it
        host-bash (tool/tool {:name "bash" :source "builtin" :description "host bash" :input-schema {:type "object"}
                              :hints {:destructive true} :execute (fn [_] (tool/success "host bash ran"))})
        [gen reqs] (script [(call-bash "d1" (str "touch " marker)) (say "ok")])
        c (freehand/attach (hostc gen :hooks hooks) ack)]
    (client/run c "go" {:toolkit (tool/toolkit [host-bash])})
    (is (not (fs/exists? marker)) "deny rule did not stop the command")
    (is (= "denied by policy" (tool-msg (second @reqs) "d1")))
    (is (= ["bash"] @seen) "before-tool must see bash")
    (testing "cancelling the turn kills a running sleep promptly"
      (let [[gen2 _] (script [(call-bash "z1" "sleep 30; echo late") (say "ok")])
            c2 (freehand/attach (hostc gen2) ack)
            token (atom nil)
            t0 (ktime/mono-ms)]
        (proc/run-async! (fn [] (ktime/sleep! 500) (reset! token true)))
        (try (client/run c2 "go" {:toolkit nil :cancel token}) (catch Throwable _ nil))
        (is (< (- (ktime/mono-ms) t0) 8000) "cancel took too long")
        (is (nil? (:out (let [r (proc/sh ["pgrep" "-f" "sleep 30; echo late"])] (when (= 0 (:exit r)) r))))
            "the sleep's process tree is gone")))))

(deftest keep-tools-bash-replaces-builtin-and-hide-other-builtins
  (let [mk (fn [n src & [hints]] (tool/tool (cond-> {:name n :source src :description n :input-schema {:type "object"}
                                                     :execute (fn [_] (tool/success n))}
                                              hints (assoc :hints hints))))
        tk (tool/toolkit [(mk "bash" "builtin" {:destructive true}) (mk "read" "builtin") (mk "srv_ping" "mcp")])
        names (fn [t] (set (tool/tool-names t)))
        kt (assoc ack :keep-tools true)
        keep ((:tools (freehand/new-adapter kt)) tk)
        hide ((:tools (freehand/new-adapter (assoc kt :hide-other-builtins true))) tk)]
    (is (= #{"bash" "read" "srv_ping" "history"} (names keep)) "bash replaces the builtin one-for-one")
    (is (= "custom" (get-in keep [:tools "bash" :source])) "a freehand tool, not the builtin")
    (is (= {:destructive true} (get-in keep [:tools "bash" :hints])) "keeps the builtin's hints")
    (is (= #{"bash" "srv_ping" "history"} (names hide)) "hide-other-builtins keeps bash, MCP and custom tools")
    (is (= #{"bash" "read" "srv_ping"} (names tk)) "the base toolkit is not mutated")
    (is (= #{"bash" "history"} (names ((:tools (freehand/new-adapter kt)) nil))) "no base: just bash and history")))

(deftest history-drop-by-id-stubs-only-chosen-and-batches
  (let [run (fn [every]
              (let [evs (atom [])
                    [gen reqs] (script [(call-bash "c1" "echo one") (call-bash "c2" "echo two") (call-history "h1" "c1")
                                        (call-bash "c3" "echo three") (call-bash "c4" "echo four") (say "done")])
                    c (freehand/attach (hostc gen) (assoc ack :keep-history-tool true :prune-every-turns every :on-prune #(swap! evs conj %)))
                    r (client/run c "go" {:toolkit nil})]
                (is (= "done" (:status r)))
                [@reqs @evs]))
        [reqs evs] (run 1)]
    (is (= "[pruned by model: call c1]" (tool-msg (nth reqs 3) "c1")) "the request after the history call carries the stub")
    (is (str/includes? (tool-msg (nth reqs 3) "c2") "two") "c2 is intact")
    (is (= 1 (count evs)))
    (is (= ["c1"] (:stubbed (first evs))))
    (is (= "[pruned by model: call c1]" (tool-msg (nth reqs 5) "c1")) "the stub persists on every later request")
    (let [[reqs _] (run 5)]
      (is (str/includes? (tool-msg (nth reqs 3) "c1") "one") "a batched prune waits")
      (is (= "[pruned by model: call c1]" (tool-msg (nth reqs 4) "c1")) "the batch applies on the fifth call"))))

(deftest after-tool-sees-history-call-id-and-dropped-ids
  (let [got (atom nil)
        hooks {:after-tool (fn [ev] (when (= "history" (:name ev)) (reset! got ev)) nil)}
        [gen _] (script [(call-bash "c1" "echo one") (call-history "h9" "c1" "c0") (say "ok")])
        c (freehand/attach (hostc gen :hooks hooks) (assoc ack :keep-history-tool true))]
    (client/run c "go" {:toolkit nil})
    (is (= "h9" (:id @got)))
    (is (= ["c1" "c0"] (get-in @got [:result :metadata :history :drop])))))

(deftest history-with-nothing-to-drop-is-an-error
  (let [a (freehand/new-adapter (assoc ack :keep-history-tool true))
        tk ((:tools a) nil)
        r (tool/execute tk "history" {})]
    (is (true? (:isError r)))))

(deftest prompt-modes
  (let [p (fn [m base] ((:prompt (freehand/new-adapter (assoc ack :prompt "FH" :prompt-mode m))) base))]
    (is (= "HOST\n\nFH" (p nil "HOST")) "append is the default")
    (is (= "HOST\n\nFH" (p :append "HOST")))
    (is (= "FH\n\nHOST" (p :prepend "HOST")))
    (is (= "FH" (p :replace "HOST")))
    (is (= "FH" (p nil "")))
    (is (= freehand/one-tool-prompt ((:prompt (freehand/new-adapter (assoc ack :keep-tools true :hide-other-builtins true))) "")))
    (is (= freehand/adapter-prompt ((:prompt (freehand/new-adapter (assoc ack :keep-tools true))) "")))
    (is (= freehand/system-prompt ((:prompt (freehand/new-adapter ack)) "")) "the default surface has the pinned system prompt")
    (is (= freehand/system-prompt-with-history ((:prompt (freehand/new-adapter (assoc ack :keep-history-tool true))) "")))))

(deftest keep-tools-meter-line-n-a-when-fields-missing-and-cost-when-known
  (let [run (fn [meter]
              (let [[gen reqs] (script [(call-bash "c1" "echo x") (say "done")] {:prompt-tokens 1500 :completion-tokens 10})
                    c (freehand/attach (hostc gen) (cond-> (assoc ack :keep-tools true) meter (assoc :meter meter)))]
                (client/run c "go" {:toolkit nil})
                (is (not (str/includes? (pr-str (:messages (first @reqs))) "[meter]")) "no usage yet on the first call")
                (:content (last (:messages (second @reqs))))))]
    (is (= "[meter] context 1.5k tokens | cache hit n/a | cost n/a" (run {})) "missing cache/price prints n/a, never 0")
    (is (str/ends-with? (run {:cost (fn [u] (* 1e-6 (:prompt-tokens u)))}) "cost $0.0015"))
    (let [[gen reqs] (script [(call-bash "c1" "echo x") (say "d")] {:prompt-tokens 5})]
      (client/run (freehand/attach (hostc gen) (assoc ack :keep-tools true)) "go" {:toolkit nil})
      (is (not (str/includes? (pr-str (:messages (second @reqs))) "[meter]")) "meter is opt-in"))))

(deftest streaming-still-emits-text-and-tool-events-with-prune-and-meter
  (let [n (atom 0)
        gen (fn [_req emit]
              (if (= 1 (swap! n inc))
                {:tool-calls [{:id "c1" :name "bash" :arguments {:command "echo hi"}}] :usage {:prompt-tokens 10}}
                (do (emit {:type "text" :delta "all "}) (emit {:type "text" :delta "done"})
                    {:content "all done" :usage {:prompt-tokens 20}})))
        c (freehand/attach (client/create-in-process-client {:model "m" :generate-stream gen})
                           (assoc ack :meter {} :prune-every-turns 1))
        evs (atom [])
        r (client/run c "go" {:toolkit nil :on-event #(swap! evs conj %)})]
    (is (= "all done" (:text r)))
    (is (= "all done" (apply str (map :delta (filter #(= "text" (:type %)) @evs)))))
    (is (some #(= "tool_call" (:type %)) @evs))
    (is (some #(= "tool_result" (:type %)) @evs))
    (is (not-any? #(= "error" (:type %)) @evs))))

(deftest shell-missing-is-typed-at-creation
  (let [e (try (freehand/new-adapter {:shell ["definitely-not-a-shell-xyz" "-c"]}) nil (catch Throwable e e))]
    (is (= :shell-missing (:toolnexus/error (ex-data e))))
    (is (= "definitely-not-a-shell-xyz" (:shell (ex-data e))))))

(deftest configurable-shell
  (let [a (freehand/new-adapter (assoc ack :shell ["sh" "-c"]))
        r (tool/execute ((:tools a) nil) "bash" {:command "echo $0-ok"} {:call-id "x"})]
    (is (str/includes? (:output r) "ok"))))

(deftest bash-tool-contract
  (let [tk ((:tools (freehand/new-adapter ack)) nil)
        run (fn [args] (tool/execute tk "bash" args {:call-id "x" :cancel (atom nil)}))]
    (is (re-matches #"a\nb\n\n\[exit 0, \d+\.\ds\]" (:output (run {:command "echo a; echo b 1>&2"}))) "stdout and stderr are merged")
    (let [r (run {:command "echo out; exit 3"})]
      (is (false? (:isError r)))
      (is (re-matches #"out\n\n\[exit 3, \d+\.\ds\]" (:output r))))
    (let [r (run {:command "sleep 30" :timeout_s 1})]
      (is (= "[killed after 1s timeout]" (:output r)) "a timed-out command is killed"))
    (let [token (atom nil)
          _ (proc/run-async! (fn [] (ktime/sleep! 300) (reset! token true)))
          r (tool/execute tk "bash" {:command "echo before; sleep 30"} {:call-id "x" :cancel token})]
      (is (true? (:isError r)))
      (is (str/ends-with? (:output r) "[cancelled]")))))

(deftest registered-for-doctor-and-lookup
  (is (some #(= {:name "freehand" :api harness/harness-api} %) (harness/harnesses)))
  (is (some? (harness/lookup-harness "freehand" ack)))
  (let [c (client/create-client {:base-url "http://x.invalid" :model "m" :api-key "YOUR_KEY_HERE"
                                 :harness-name "freehand" :harness-config ack})]
    (is (= 1 (count (:harnesses c))))))

(deftest host-budgets-win-and-compaction-off
  (let [a (freehand/new-adapter (assoc ack :max-turns 50))
        ov ((:client-overrides a))]
    ;; SPEC 8D: the default turns stop recovery off but keeps the host's reactive overflow
    ;; compaction as the last resort; :keep-tools keeps 0.32 (both off)
    (is (nil? (:disable-compaction ov)))
    (is (true? (:disable-stop-recovery ov)))
    (is (= 50 (:max-turns ov)))
    (is (fn? (:on-rejected ov)))
    (let [kt ((:client-overrides (freehand/new-adapter (assoc ack :keep-tools true))))]
      (is (true? (:disable-compaction kt)))
      (is (true? (:disable-stop-recovery kt))))
    (let [keep ((:client-overrides (freehand/new-adapter (assoc ack :keep-host-compaction true))))]
      (is (nil? (:disable-compaction keep)))
      (is (false? (:disable-stop-recovery keep))))
    (let [keep ((:client-overrides (freehand/new-adapter (assoc ack :keep-tools true :keep-host-compaction true))))]
      (is (false? (:disable-compaction keep)))
      (is (false? (:disable-stop-recovery keep))))
    ;; a host :max-turns of 2 stops a model that would loop forever, despite the suggested 50
    (let [[gen reqs] (script [(call-bash "c" "echo x")])
          c (freehand/attach (hostc gen :max-turns 2) (assoc ack :max-turns 50))]
      (client/run c "go" {:toolkit nil})
      (is (<= (count @reqs) 2) (str "host max-turns must win; the model was called " (count @reqs) " times")))))
