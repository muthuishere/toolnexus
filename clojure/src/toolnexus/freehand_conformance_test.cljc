;; conformance/freehand/*.json: the freehand fixtures, run against the production code
;; byte for byte (SPEC 8D). Fixtures are found like the other conformance tests: the
;; TN_CONFORMANCE directory, else the repo's conformance/freehand.
(ns toolnexus.freehand-conformance-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [koine.env :as env]
            [koine.fs :as fs]
            [koine.json :as json]
            [koine.codec :as codec]
            [koine.process :as proc]
            [toolnexus.adapter :as adapter]
            [toolnexus.harness.freehand :as freehand]
            [toolnexus.harness.freehand.transcript :as tr]
            [toolnexus.harness.freehand.bridge :as bridge]
            [toolnexus.tool :as tool]
            [toolnexus.harness.freehand.base :as base]
            [toolnexus.shared-examples-test :as te]))

(defn- load-fixture [file]
  (json/read-str (fs/read-file (str (te/examples-dir) "/../conformance/freehand/" file)) {:key-fn str}))

(defn- g [m k] (get m (name k)))

(defn- cases-of
  "The cases of fixture FILE, parsed with KEY-FN (str or keyword). The fixtures are pretty-printed
  with one case per top-level block, so the cases are split textually and parsed one at a time:
  koine's JSON reader is superlinear on cljgo, and parsing the 639 KB transcript.json whole took
  minutes there. Falls back to a whole-file parse if the layout is not the expected one."
  [file key-fn]
  (let [text (fs/read-file (str (te/examples-dir) "/../conformance/freehand/" file))
        head "\n  \"cases\": [\n    {\n"
        tail "\n    }\n  ]\n}\n"
        i (str/index-of text head)]
    (if (and i (str/ends-with? text tail))
      (let [body (subs text (+ i (count head)) (- (count text) (count tail)))]
        (mapv (fn [chunk] (json/read-str (str "{\n" chunk "\n}") {:key-fn key-fn}))
              (str/split body #"\n    \},\n    \{\n")))
      (get (json/read-str text {:key-fn key-fn}) (if (= key-fn keyword) :cases "cases")))))

(defn- run-fixture
  "Run every case of fixture file name through (f case) -> actual; returns [passed total failures]."
  [file f]
  (let [cases (cases-of file str)
        fails (atom [])
        pass  (atom 0)]
    (doseq [c cases]
      (let [expected (g c :expected)
            actual   (try (f c) (catch Throwable e {:threw (ex-message e)}))]
        (if (= expected actual)
          (swap! pass inc)
          (swap! fails conj {:case (g c :name) :expected expected :actual actual}))))
    [@pass (count cases) @fails]))

(defn- opts [m]
  {:keep-tools (g m :keepTools) :hide-other-builtins (g m :hideOtherBuiltins)
   :keep-history-tool (g m :keepHistoryTool)
   :prompt (not-empty (g m :prompt)) :prompt-mode (or (not-empty (g m :promptMode)) "append")})

(def consts
  {"SystemPrompt" base/system-prompt "SystemPromptWithHistory" base/system-prompt-with-history
   "HistorySentence" base/history-sentence "KeepToolsPrompt" base/keep-tools-prompt
   "KeepToolsAdapterPrompt" base/keep-tools-adapter-prompt "BashDescription" base/bash-description
   "SkillsHeader" base/skills-header "AttachmentsHeader" base/attachments-header
   "TranscriptPlaceholder" base/transcript-placeholder "HooksNotice" base/hooks-notice
   "BashLegacyDescription" base/bash-legacy-description})

(defn prompts-case [c]
  (let [in (g c :input)]
    (case (g c :op)
      "const" (get consts (g in :name))
      "tools_line" (base/tools-line (g in :n) (g in :servers))
      "core_text" (base/core-text (opts in))
      "compose" (let [o (opts (g in :options))
                      s (base/compose-prompt o (g in :base))
                      p (g in :transcriptPath)]
                  (if (and (not (str/blank? (str p))) (not (:keep-tools o))) (base/fill-path s p) s))
      "swap_core" (base/swap-core (g in :system) (g in :core) (g in :repl) (g in :mode))
      ::skip)))

(deftest prompts-fixture
  (let [skipped (atom 0)
        [p n fails] (run-fixture "prompts.json"
                                 (fn [c] (let [r (prompts-case c)] (if (= r ::skip) (do (swap! skipped inc) (g c :expected)) r))))]
    (is (empty? fails) (pr-str (take 3 fails)))
    (is (= n p))))

(defn- date-of [s] (or (not-empty s) "2026-01-02"))

(defn context-case [c]
  (let [in (g c :input)
        skills (for [s (g in :skills)]
                 {:name (g s :name) :description (g s :description) :location (g s :location) :origin (g s :origin)})]
    (base/context-block {:cwd (g in :cwd) :os (g in :os) :shell (g in :shell) :date (date-of (g in :date))
                         :git-root (g in :gitRoot) :skills (base/skill-lines skills)
                         :bridged (g in :bridgedTools) :servers (g in :servers)}
                        (g in :stateDir)
                        (for [a (g in :attachments)]
                          {:blob (g a :blob) :mimeType (g a :mimeType) :name (g a :name) :bytes (g a :bytes)}))))

(deftest context-block-fixture
  (let [[p n fails] (run-fixture "context_block.json" context-case)]
    (is (empty? fails) (pr-str (take 3 fails)))
    (is (= n p))))

(defn bash-case [c]
  (let [in (g c :input)]
    (case (g c :op)
      "result" (let [out (if-let [r (g in :outputRepeat)]
                           (str (apply str (repeat (g r :count) (g r :text))) (g r :suffix))
                           (g in :output))]
                 (base/bash-result out (base/max-chars (g in :toolOutputMaxChars)) (g in :outputFile)
                                   (g in :timedOut) (g in :timeoutSeconds) (g in :exitCode) (g in :elapsedMs)))
      (g c :expected))))

(deftest bash-result-fixture
  (let [[p n fails] (run-fixture "bash_result.json" bash-case)]
    (is (empty? fails) (pr-str (take 3 fails)))
    (is (= n p))))

(defn script-run-case [c]
  (let [in  (g c :input)
        dir (fs/temp-dir! "fh-conf-sh-")]
    (try
      (fs/write-file (str dir "/tn-tool") base/tn-tool-script)
      (proc/sh ["chmod" "700" (str dir "/tn-tool")])
      (fs/mkdirs! (str dir "/bridge"))
      (case (g in :bridge)
        "fifo" (proc/sh ["mkfifo" (str dir "/bridge/req")])
        nil)
      (let [r (proc/sh (into ["sh" (str dir "/tn-tool")] (g in :args))
                       (cond-> {:timeout-ms 20000}
                         (contains? #{"fifo" "nofifo"} (g in :bridge)) (assoc :env {"TOOLNEXUS_BRIDGE" (str dir "/bridge")})))]
        {"exitCode" (:exit r) "stdout" (:out r) "stderr" (:err r)})
      (finally (fs/delete-tree! dir)))))

(defn tn-tool-case [c]
  (let [in (g c :input)]
    (case (g c :op)
      "script" base/tn-tool-script
      "usage" base/usage-line
      "list_desc" (base/list-desc (g in :description))
      "script_run" (script-run-case c)
      (g c :expected))))

(deftest tn-tool-fixture-static
  (let [cases (cases-of "tn_tool.json" str)
        static (filter #(contains? #{"script" "usage" "list_desc" "script_run"} (g % :op)) cases)
        bad (remove #(= (g % :expected) (try (tn-tool-case %) (catch Throwable e {:threw (ex-message e)}))) static)]
    (is (seq static))
    (is (empty? bad) (pr-str (map #(g % :name) bad)))))

;; ---------------------------------------------------------------------------
;; transcript.json / meter.json sessions
;; ---------------------------------------------------------------------------

(defn- subst-text [s pairs] (reduce (fn [s [a b]] (str/replace s a b)) s pairs))

(defn- norm-detail [s]
  (str/replace s #"(not valid JSON: |an item is not a valid object: |invalid JSON arguments: )[^\n)]*"
               (fn [[m p]] (if (str/ends-with? m "not a JSON object") m (str p "<DETAIL>")))))

(defn- norm [v]
  (cond (string? v) (norm-detail v)
        (map? v) (into {} (map (fn [[k x]] [k (norm x)]) v))
        (sequential? v) (mapv norm v)
        :else v))

(defn- jround [v] (json/read-str (json/write-str v) {:key-fn str}))

(defn- list-blobs [state]
  (let [d (str state "/blobs")]
    (if (fs/exists? d)
      (vec (for [p (sort (filter #(and (not (fs/directory? %)) (not (str/ends-with? % "/blobs"))) (fs/list-tree d)))]
             {"name" (subs p (inc (str/last-index-of p "/"))) "bytes" (count (fs/read-bytes p))}))
      [])))

(defn session-case
  "Run one session case (transcript.json / meter.json): returns the per-step results, or the
  meter lines for project lines."
  [c]
  (let [in0   (g c :input)
        cwd   (str (fs/temp-dir! "fh-conf-cwd-"))
        state (str (fs/temp-dir! "fh-conf-state-"))
        sub   (fn [v] (json/read-str (subst-text (json/write-str v) [["{CWD}" cwd] ["{STATE}" state]]) {:key-fn keyword}))
        unsub (fn [v] (json/read-str (subst-text (json/write-str v) [[cwd "{CWD}"] [state "{STATE}"]]) {:key-fn str}))
        in    (sub in0)]
    (try
      (doseq [[nm f] (:files in)]
        (fs/write-bytes (str cwd "/" (name nm)) (codec/decode-bytes (:base64 f))))
      (let [ov (:options in) ctx (:context in)
            style (or (not-empty (:style in)) "openai")
            now (atom 0) cur-cost (atom nil) edits (atom [])
            o {:state-dir state :dir cwd :no-meter (:noMeter ov) :context-window (:contextWindow ov)
               :image-max-bytes (:imageMaxBytes ov) :keep-history-tool (:keepHistoryTool ov)
               :on-transcript-edit (fn [e] (swap! edits conj {"turn" (:turn e) "when" (or (:when e) "") "itemsBefore" (:items-before e)
                                                               "itemsAfter" (:items-after e) "result" (:result e) "reason" (or (:reason e) "")}))
               :cost (when (:cost ov) (fn [_] @cur-cost))}
            ad {:o o :work-dir cwd :now (fn [] @now)
                :env-fn (fn [] {:cwd cwd :os (:os ctx) :shell (or (not-empty (:shell ctx)) "bash")
                                :date (or (not-empty (:date ctx)) "2026-01-02") :git-root (:gitRoot ctx)})}
            skills (for [s (:skills ctx)] {:name (:name s) :description (:description s) :location (:location s) :origin (:origin s)})
            info {:skills (base/skill-lines skills) :bridged (or (:bridgedTools ctx) 0) :servers (:servers ctx)}
            attach (fn [] (let [st (tr/new-state ad state style)] (tr/load! st) (tr/s! st :info info) st))
            st (atom (attach))
            results (atom []) lines (atom [])]
        (doseq [step (:steps in)]
          (reset! edits [])
          (reset! now (long (or (:elapsedMs step) 0)))
          (let [res (atom {})]
            (case (:do step)
              "sync" (if (= "after-round" (:when step))
                       (tr/after-round! @st (:messages step))
                       (swap! res assoc "send" (tr/before-call! @st (:messages step) nil)))
              "usage" (let [u (:usage step)]
                        (reset! cur-cost (:cost step))
                        (tr/observe! @st "m" {:prompt-tokens (:prompt u) :completion-tokens (:completion u)
                                              :cache-read-tokens (:cacheRead u) :cache-write-tokens (:cacheWrite u)})
                        (let [line (or (:line (tr/g @st :pending)) "")]
                          (swap! res assoc "line" line)
                          (swap! lines conj line)))
              "edit" (fs/write-file (str state "/transcript.json")
                                    (if (string? (:file step)) (:file step) (tr/pp (:file step) "")))
              "rejected" (let [r (tr/on-rejected! @st {:status (:status step) :body (:body step)})]
                           (swap! res assoc "retried" (some? r))
                           (when r (swap! res assoc "send" (:send r))))
              "newrun" (do (tr/flush! @st) (reset! st (attach))))
            (let [txt (when (fs/exists? (str state "/transcript.json")) (fs/read-file (str state "/transcript.json")))]
              (when txt
                (swap! res assoc "items" (try (get (json/read-str txt {:key-fn str}) "items") (catch Throwable _ "<not JSON>")))))
            (let [bl (list-blobs state)] (when (seq bl) (swap! res assoc "blobs" bl)))
            (when (seq @edits) (swap! res assoc "edits" @edits))
            (swap! results conj (norm (unsub (jround @res))))))
        (if (= "lines" (:project in)) @lines @results))
      (finally (fs/delete-tree! cwd) (fs/delete-tree! state)))))

(defn- run-session-fixture [file]
  (let [cases (cases-of file str)
        kw (cases-of file keyword)
        fails (atom []) pass (atom 0)]
    (doseq [[c ckw] (map vector cases kw)]
      (when (contains? #{"session_lines" nil} (g c :op)) nil)
      (let [expected (g c :expected)
            actual (try (session-case (assoc c :input (:input ckw))) (catch Throwable e {:threw (str e)}))]
        (if (= expected (jround actual)) (swap! pass inc) (swap! fails conj {:case (g c :name) :expected expected :actual actual}))))
    [@pass (count cases) @fails]))

(deftest transcript-fixture
  (let [[p n fails] (run-session-fixture "transcript.json")]
    (is (empty? fails) (pr-str (map #(select-keys % [:case]) fails)))
    (is (= n p))))

(deftest meter-session-fixture
  (let [cases (filter #(= "session_lines" (g % :op)) (cases-of "meter.json" str))
        kw (filter #(= "session_lines" (:op %)) (cases-of "meter.json" keyword))
        bad (remove (fn [[c ckw]] (= (g c :expected) (jround (session-case (assoc c :input (:input ckw))))))
                    (map vector cases kw))]
    (is (= 20 (count cases)))
    (is (empty? bad) (pr-str (map #(g (first %) :name) bad)))))

;; tn_tool.json dispatch

(defn- conf-tool [m]
  (let [res (:result m)
        run (fn [args ctx]
              (cond
                (:panic res) (throw (ex-info "boom" {}))
                (:pending res) {:output "" :isError true :metadata {:pending {:id "req-1" :kind "approval" :prompt "Need approval"}}}
                :else
                (cond-> {:output (cond (:echoArgs res) (base/compact-json args)
                                       (:echoCallId res) (:call-id ctx)
                                       :else (or (:output res) ""))
                         :isError (boolean (:isError res))}
                  (seq (:parts res)) (assoc :parts (vec (for [p (:parts res)]
                                                           {:type (:type p) :mimeType (:mimeType p) :data (:dataBase64 p) :name (:name p)}))))))
        t (tool/tool {:name (:name m) :description (:description m) :input-schema (:inputSchema m)
                      :source (or (not-empty (:source m)) "custom") :context? true :execute run})]
    (if (nil? (:inputSchema m)) (dissoc t :input-schema) t)))

(defn- conf-hooks [h]
  (when h
    (cond-> {}
      (:beforeTool h)
      (assoc :before-tool
             (fn [ev]
               (let [bt (:beforeTool h)]
                 (cond
                   (:error bt) (throw (ex-info (:error bt) {}))
                   (:describe bt) {:result (tool/success (str "BeforeTool name=" (:name ev) " id=" (:id ev) " parent=" (:parent-id ev)
                                                              " args=" (base/compact-json (:args ev))))}
                   (:result bt) {:result {:output (:output (:result bt)) :isError (boolean (:isError (:result bt)))}}
                   (:args bt) {:args (:args bt)}
                   :else nil))))
      (:afterTool h)
      (assoc :after-tool
             (fn [_]
               (let [at (:afterTool h)]
                 (cond
                   (:error at) (throw (ex-info (:error at) {}))
                   (not (str/blank? (str (:output at)))) {:result (tool/success (:output at))}
                   :else nil)))))))

(defn dispatch-case [c ckw]
  (let [in (:input ckw)
        tools (mapv conf-tool (:tools in))
        tk (tool/toolkit tools)
        state (str (fs/temp-dir! "fh-conf-state-"))]
    (try
      (let [ad {:o {} :work-dir state :now (fn [] 0) :env-fn (fn [] {})}
            st (tr/new-state ad state "openai")
            closed (atom (boolean (:bridgeClosed in)))
            b {:dir state :closed closed :runs (atom {"abcdef01" {:set (bridge/tool-set tk tools) :parent (:parent in)
                                                                :save (fn [parts] (tr/save-tool-parts! st parts))}})
               :seq (atom 0) :hooks-fn (fn [_] (conf-hooks (:hooks in)))}
            body (or (not-empty (:bodyRaw in))
                     (let [req (:request in) run (or (not-empty (:run req)) "abcdef01")]
                       (str "{\"op\":\"" (:op req) "\",\"parent\":\"" (:parent in) "\",\"run\":\"" run "\""
                            ",\"name\":\"" (:name req) "\""
                            (when (string? (:args req)) (str ",\"args\":" (:args req)))
                            "}")))
            [_ status out] (bridge/dispatch b body)
            code (cond (= status "ok") 0 (= status "err") 1 (str/starts-with? status "exit ") (parse-long (subs status 5)) :else 0)
            stream (if (str/starts-with? status "exit ") "stderr" "stdout")]
        (norm {"status" status "exitCode" code "stream" stream "output" (str/replace out state "{STATE}")}))
      (finally (fs/delete-tree! state)))))

(deftest tn-tool-dispatch-fixture
  (let [cases (filter #(= "dispatch" (g % :op)) (cases-of "tn_tool.json" str))
        kw (filter #(= "dispatch" (:op %)) (cases-of "tn_tool.json" keyword))
        bad (remove (fn [[c ckw]] (= (g c :expected) (jround (try (dispatch-case c ckw) (catch Throwable e {"threw" (str e)})))))
                    (map vector cases kw))]
    (is (= 39 (count cases)))
    (is (empty? bad) (pr-str (map #(g (first %) :name) bad)))))

;; prompts.json tool_definition / history_tool / history_stub

(defn- tool-def-case [c]
  (let [in (g c :input)
        t (case (g in :name)
            "bash" (freehand/bash-tool {:o {} :shell ["bash" "-lc"]} nil nil)
            "history" (freehand/history-tool (freehand/new-history 4 nil))
            "bash_keeptools" (freehand/bash-adapter-tool ["bash" "-lc"] nil))]
    {"name" (:name t) "description" (:description t) "inputSchema" (:input-schema t)
     "openai" (first (adapter/to-openai [t])) "anthropic" (first (adapter/to-anthropic [t]))}))

(defn- history-case [c]
  (let [t (freehand/history-tool (freehand/new-history 4 nil))
        r ((:execute t) (get (g c :input) :args))]
    {"output" (:output r) "isError" (boolean (:isError r)) "metadata" (:metadata r)}))

(deftest prompts-fixture-tools
  (let [cases (cases-of "prompts.json" str)
        kw (cases-of "prompts.json" keyword)
        run (fn [c ckw]
              (case (g c :op)
                "tool_definition" (jround (tool-def-case c))
                "history_tool" (jround (history-case (assoc c "input" {:args (:args (:input ckw))})))
                "history_stub" (str "[pruned by model: call " (:id (:input ckw)) "]")
                ::skip))
        bad (remove (fn [[c ckw]] (let [r (try (run c ckw) (catch Throwable e {"threw" (str e)}))]
                                    (or (= r ::skip) (= (g c :expected) r))))
                    (map vector cases kw))]
    (is (empty? bad) (pr-str (map #(g (first %) :name) bad)))))

;; bash_result.json output_file and run

(deftest bash-result-fixture-files-and-run
  (let [cases (cases-of "bash_result.json" str)
        kw (cases-of "bash_result.json" keyword)
        elapsed #"\[exit (-?\d+), \d+\.\ds\]$"
        run (fn [c ckw]
              (let [in (:input ckw)]
                (case (g c :op)
                  "output_file"
                  (let [dir (str (fs/temp-dir! "fh-conf-out-"))
                        st (tr/new-state {:o {} :now (fn [] 0) :work-dir dir :env-fn (fn [] {})} dir "openai")]
                    (try (vec (for [turn (:turns in)]
                                (do (tr/meta! st assoc :calls turn)
                                    (subs (tr/save-output! st "x") (inc (count dir))))))
                         (finally (fs/delete-tree! dir))))
                  "run"
                  (let [t (freehand/bash-tool {:o {:tool-output-max-chars (:toolOutputMaxChars in) :default-timeout-s (:defaultTimeoutS in)}
                                               :shell ["sh" "-c"]} nil nil)
                        r ((:execute t) (:args in) nil)]
                    {"output" (str/replace (:output r) elapsed (fn [[_ code]] (str "[exit " code ", <S>s]")))
                     "isError" (boolean (:isError r))})
                  ::skip)))
        res (map (fn [c ckw] [c (try (jround (let [r (run c ckw)] (if (= r ::skip) (g c :expected) r))) (catch Throwable e {"threw" (str e)}))])
                 cases kw)
        bad (remove (fn [[c r]] (= (g c :expected) r)) res)]
    (is (seq (filter #(= "run" (g % :op)) cases)))
    (is (empty? bad) (pr-str (map #(g (first %) :name) bad)))))

;; meter.json keeptools_line

(deftest meter-keeptools-line-fixture
  (let [cases (filter #(= "keeptools_line" (g % :op)) (cases-of "meter.json" str))
        kw (filter #(= "keeptools_line" (:op %)) (cases-of "meter.json" keyword))
        line (fn [in]
               (let [last-usage (atom nil)
                     cost (cond (number? (:cost in)) (fn [_] (:cost in)) (:costUnknown in) (fn [_] nil) :else nil)]
                 (when-let [ev (:event in)]
                   (@#'freehand/meter-observe last-usage {:event "llm" :status "ok" :prompt_tokens (:prompt ev) :completion_tokens (:completion ev)
                                                          :cache_read_tokens (:cacheRead ev) :cache_write_tokens (:cacheWrite ev)
                                                          :cache_hit_share (:cacheHitShare ev)}))
                 (or (@#'freehand/meter-line last-usage cost) "")))
        bad (remove (fn [[c ckw]] (= (g c :expected) (line (:input ckw)))) (map vector cases kw))]
    (is (= 9 (count cases)))
    (is (empty? bad) (pr-str (map #(g (first %) :name) bad)))))
