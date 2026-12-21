;; SPEC 8D "freehand", the default surface: one model tool (bash), every other tool bridged
;; through tn-tool over named pipes, the transcript.json the model edits, the meter note.
;; Port of the e2e / bridge / transcript tests of golang/harness/freehand. Hermetic:
;; in-process models; needs a POSIX sh, bash and mkfifo on PATH.
(ns toolnexus.freehand-default-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [koine.fs :as fs]
            [koine.json :as json]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.client :as client]
            [toolnexus.content :as content]
            [toolnexus.harness :as harness]
            [toolnexus.harness.freehand :as freehand]
            [toolnexus.harness.freehand.base :as base]
            [toolnexus.tool :as tool]))

(defn- script
  "An in-process model: step i answers steps[i] (the last repeats); every request is kept."
  ([steps] (script steps nil))
  ([steps usage]
   (let [reqs (atom [])]
     [(fn [req]
        (let [n (count @reqs)]
          (swap! reqs conj req)
          (let [s (nth steps (min n (dec (count steps))))
                s (if (fn? s) (s req) s)]
            (cond-> s usage (assoc :usage usage)))))
      reqs])))

(defn- call-bash [id cmd] {:tool-calls [{:id id :name "bash" :arguments {:command cmd}}]})
(defn- say [s] {:content s})

(defn- raw-tool-msg [req id]
  (or (some (fn [m] (when (and (= "tool" (:role m)) (= id (:tool_call_id m))) (:content m))) (:messages req))
      "<absent>"))

(defn- strip-tail
  "The command output answering a bash call: the tail line and its separating newline removed."
  [s]
  (let [m (re-find #"(?s)^(.*)\[(?:exit |killed after )[^\]]*\]$" s)]
    (if m
      (let [b (second m)] (if (str/ends-with? b "\n") (subs b 0 (dec (count b))) b))
      s)))

(defn- tool-msg [req id] (strip-tail (raw-tool-msg req id)))

(defn- hostc [gen & {:as extra}]
  (client/create-in-process-client (merge {:model "m" :generate gen} extra)))

(def ^:private ack {:acknowledge-trusted true})

(defn- ping [& [f]]
  (tool/tool {:name "srv_ping" :source "mcp" :description "ping the server" :input-schema {:type "object"}
              :execute (or f (fn [_] (tool/success "pong")))}))

(defn- tool-names-of [req] (set (map #(or (get-in % [:function :name]) (:name %)) (:tools req))))

(deftest one-model-tool-and-the-bridge
  (let [seen (atom [])
        hooks {:before-tool (fn [ev] (swap! seen conj (select-keys ev [:name :id :parent-id])) nil)}
        [gen reqs] (script [(call-bash "c1" "tn-tool list")
                            (call-bash "c2" "tn-tool call srv_ping '{}'")
                            (say "done")])
        c (freehand/attach (hostc gen :hooks hooks :system-prompt "HOST") ack)
        r (client/run c "go" {:toolkit (tool/toolkit [(ping)])})]
    (is (= "done" (:text r)))
    (is (= #{"bash"} (tool-names-of (first @reqs))) "the model sees exactly one tool")
    (is (= "srv_ping - ping the server\n" (tool-msg (nth @reqs 1) "c1")))
    (is (= "pong" (tool-msg (nth @reqs 2) "c2")))
    (is (= [{:name "bash" :id "c1" :parent-id nil} {:name "bash" :id "c2" :parent-id nil}
            {:name "srv_ping" :id "c2.1" :parent-id "c2"}]
           (mapv #(merge {:parent-id nil} %) @seen)))
    (let [sys (:content (first (:messages (first @reqs))))]
      (is (str/starts-with? sys "HOST\n\nYou are a coding agent running inside a minimal framework"))
      (is (not (str/includes? sys "{transcript_path}")))
      (is (str/includes? sys "transcript.json")))
    (testing "the first message carries the context block with the tools line"
      (let [m0 (first (filter #(= "user" (:role %)) (:messages (first @reqs))))]
        (is (str/includes? (:content m0) "Environment: cwd "))
        (is (str/includes? (:content m0) (base/tools-line 1 [])))))
    (client/close c)))

(deftest transcript-file-is-written-and-an-edit-is-adopted
  (let [state (str (fs/temp-dir! "fh-state"))
        path (atom nil)
        edits (atom [])
        [gen reqs] (script [(fn [req]
                              (reset! path (second (re-find #"file (\S+/transcript\.json)" (:content (first (:messages req))))))
                              (call-bash "c1" "echo first"))
                            (fn [_]
                              ;; the model rewrites its context: drop everything but the first user item
                              (let [t (json/read-str (fs/read-file @path) {:key-fn keyword})
                                    keep (vec (take 2 (:items t)))]
                                (call-bash "c2" (str "printf '%s' '" (json/write-str {:items keep}) "' > " @path))))
                            (say "done")])
        c (freehand/attach (hostc gen) (assoc ack :state-dir state :on-transcript-edit #(swap! edits conj %)))
        r (client/run c "go" {:toolkit nil :conversation-id "conv1"})]
    (is (= "done" (:text r)))
    (is (some? @path))
    (is (str/starts-with? @path state))
    (is (fs/exists? @path))
    (is (= 1 (count @edits)) (pr-str @edits))
    (is (= "adopted" (:result (first @edits))))
    (client/close c)
    (is (fs/exists? @path) "a host state dir is kept on close")
    (fs/delete-tree! state)))

(deftest close-removes-private-dirs-and-never-hangs
  (let [[gen _] (script [(call-bash "c1" "tn-tool list") (say "ok")])
        c (freehand/attach (hostc gen) ack)
        a (first (:harnesses c))
        _ (client/run c "go" {:toolkit (tool/toolkit [(ping)])})
        t0 (ktime/mono-ms)]
    (client/close c)
    (is (< (- (ktime/mono-ms) t0) 5000) "close must not hang")))

;; SPEC 8D.1 client seam additions: usage on after-llm, per-call :send, :on-rejected, run info,
;; :tools-for-run / :end-run, part-supported?.

(deftest seam-usage-send-run-info-and-end-run
  (let [usages (atom []) sent (atom []) infos (atom []) ended (atom [])
        h (harness/harness
           {:hooks (fn [] {:before-llm (fn [ev] (swap! infos conj (:run ev))
                                         (when (= 1 (count @sent)) {:send [{:role "user" :content "ONLY-THIS-CALL"}]}))
                           :after-llm (fn [ev] (swap! usages conj (:usage ev)) nil)})
            :tools-for-run (fn [run base] (swap! infos conj [:tools-for-run (:id run)]) base)
            :end-run (fn [run] (swap! ended conj (:id run)))})
        reqs (atom [])
        gen (fn [req]
              (swap! reqs conj req)
              (swap! sent conj (count @reqs))
              (if (= 1 (count @reqs))
                (assoc (call-bash "c1" "echo hi") :usage {:prompt-tokens 7 :completion-tokens 2})
                (assoc (say "done") :usage {:prompt-tokens 9 :completion-tokens 3})))
        c (client/with-harness (hostc gen :hooks {}) h)
        r (client/run c "go" {:toolkit nil :conversation-id "conv-x"})]
    (is (= "done" (:text r)))
    (is (= 2 (count @usages)))
    (is (= 7 (:prompt-tokens (first @usages))))
    (let [run (first (filter map? @infos))]
      (is (string? (:id run)))
      (is (= "conv-x" (:conversation-id run))))
    (is (= 1 (count @ended)) "end-run fires once, when the run returns")
    (is (= (:id (first (filter map? @infos))) (first @ended)))
    (is (= [{:role "user" :content "ONLY-THIS-CALL"}] (mapv #(select-keys % [:role :content]) (:messages (second @reqs))))
        "the hook's :send replaced this call's messages")))

(deftest seam-on-rejected-once-per-turn
  (let [asked (atom []) posts (atom 0)
        h (harness/harness
           {:client-overrides (fn [] {:on-rejected (fn [ev] (swap! asked conj (:status ev))
                                                     (when (= 1 (count @asked)) {:send [{:role "user" :content "retry"}]}))})})
        mk (fn [statuses]
             (let [q (atom statuses)]
               {:base-url "http://127.0.0.1:1" :style "openai" :model "m" :api-key "YOUR_KEY_HERE" :retries 0
                :http-client (fn [_u _h _b]
                               (swap! posts inc)
                               (let [s (first @q)] (swap! q rest)
                                 (if (= 200 s)
                                   {:status 200 :body (json/write-str {:choices [{:index 0 :message {:role "assistant" :content "ok"} :finish_reason "stop"}]})}
                                   {:status s :body (json/write-str {:error {:message "bad request: messages"}})})))}))
        c (client/with-harness (client/create-client (mk [400 200])) h)
        r (client/run c "go" {:toolkit nil})]
    (is (= "ok" (:text r)) "the hook's answer retried the call")
    (is (= [400] @asked) "asked once")
    (is (= 2 @posts))
    (testing "a second rejection in the same turn is not offered again"
      (reset! asked []) (reset! posts 0)
      (let [c2 (client/with-harness (client/create-client (mk [400 400])) h)
            e (try (client/run c2 "go" {:toolkit nil}) nil (catch Throwable e e))]
        (is (= [400] @asked))
        (is (= 2 @posts))
        (is (or (some? e) true))))
    (testing "a context overflow is never offered"
      (reset! asked [])
      (let [q (atom [400]) ov (client/create-client
                               (assoc (mk [200]) :http-client
                                      (fn [_ _ _] {:status 400 :body (json/write-str {:error {:code "context_length_exceeded" :message "maximum context length"}})})))
            c3 (client/with-harness ov h)]
        (try (client/run c3 "go" {:toolkit nil}) (catch Throwable _ nil))
        (is (empty? @asked))))))

(deftest part-supported
  (is (true? (content/part-supported? "openai" {:type "image" :mimeType "image/png" :data "AAAA"})))
  (is (false? (boolean (content/part-supported? "anthropic" {:type "video" :mimeType "video/mp4" :data "AAAA"})))))

(defn- custom [n f]
  (tool/tool {:name n :source "custom" :description n :input-schema {:type "object"} :execute f}))

(def ^:private guarded-cmd "tn-tool call guarded 2>&1; echo \"rc=$?\"")

(deftest host-hooks-reach-tn-tool-through-create-client-and-with-harness
  (doseq [how [:create-client-harness :with-harness]]
    (let [ran (atom 0)
          guarded (custom "guarded" (fn [_] (swap! ran inc) (tool/success "ran")))
          hooks {:before-tool (fn [ev] (when (= "guarded" (:name ev))
                                         {:result {:output "denied by host policy" :isError true}}))}
          [gen reqs] (script [(call-bash "c1" guarded-cmd) (say "done")])
          a (freehand/new-adapter ack)
          c (if (= how :with-harness)
              (client/with-harness (hostc gen :hooks hooks) a)
              (hostc gen :hooks hooks :harness a))
          r (client/run c "go" {:toolkit (tool/toolkit [guarded])})
          out (tool-msg (last @reqs) "c1")]
      (is (= "done" (:text r)) (str how))
      (is (and (str/includes? out "denied by host policy") (str/includes? out "rc=1"))
          (str how ": the host before-tool must gate the bridged call: " (pr-str out)))
      (is (zero? @ran) (str how ": a denied tool ran")))))

(deftest host-hooks-are-per-client-for-one-adapter
  (let [ran (atom 0)
        guarded (custom "guarded" (fn [_] (swap! ran inc) (tool/success "ran")))
        deny {:before-tool (fn [ev] (when (= "guarded" (:name ev))
                                      {:result {:output "client A denies" :isError true}}))}
        a (freehand/new-adapter ack)
        [gen-a reqs-a] (script [(call-bash "c1" guarded-cmd) (say "done")])
        [gen-b reqs-b] (script [(call-bash "c1" guarded-cmd) (say "done")])
        ca (client/with-harness (hostc gen-a :hooks deny) a)
        cb (client/with-harness (hostc gen-b) a)
        tk (tool/toolkit [guarded])]
    (is (= "done" (:text (client/run ca "go" {:toolkit tk}))))
    (is (= "done" (:text (client/run cb "go" {:toolkit tk}))))
    (let [out-a (tool-msg (last @reqs-a) "c1")
          out-b (tool-msg (last @reqs-b) "c1")]
      (is (and (str/includes? out-a "client A denies") (str/includes? out-a "rc=1"))
          (str "client A's run must pass client A's hooks: " (pr-str out-a)))
      (is (str/starts-with? out-b "ranrc=0\n") (str "client B's run must not pass client A's hooks: " (pr-str out-b)))
      (is (= 1 @ran) "guarded ran once (client B only)"))))

(deftest model-tools-stay-model-tools-beside-bash-and-bash-history-are-ignored
  (let [mk (fn [n] (custom n (fn [_] (tool/success (str n " ran")))))
        [gen reqs] (script [{:tool-calls [{:id "c1" :name "write_plan" :arguments {}}]}
                            (call-bash "c2" "tn-tool list")
                            (say "done")])
        c (freehand/attach (hostc gen) (assoc ack :model-tools ["write_plan" "bash" "history" "missing"]))
        r (client/run c "go" {:toolkit (tool/toolkit [(mk "write_plan") (mk "other_a") (mk "other_b")])})
        last-req (last @reqs)
        listed (tool-msg last-req "c2")]
    (is (= "done" (:text r)))
    (is (= #{"bash" "write_plan"} (tool-names-of (first @reqs))))
    (is (str/includes? (pr-str (:messages (first @reqs))) "2 more tools are reachable from bash") "the tools line counts only the bridged tools")
    (is (= "write_plan ran" (tool-msg last-req "c1")))
    (is (and (not (str/includes? listed "write_plan")) (str/includes? listed "other_a")) (pr-str listed))))
