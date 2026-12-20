;; The port's test entry point, for BOTH hosts.
;;
;; It runs the suite in-process and gates on the summary map that `run-tests`
;; returns — never on the exit code. On cljgo, exit 0 means nothing threw, not
;; that anything ran: a suite that collects zero tests still exits 0 and looks
;; green forever. The count gate is the only thing standing between us and that.
;;
;; It also lives under src/ rather than test/ for a measured reason: `cljgo run`
;; and `cljgo build` resolve requires relative to the ENTRY FILE's own root, so
;; an entry under src/ cannot require a namespace in test/. (`cljgo test` walks
;; both trees — that is a different mechanism. Measured 2026-07-31.)
(ns toolnexus.test-main
  (:require [clojure.test :as t]
            [toolnexus.shared-examples-test :as te]
            [koine.env :as env]
            [koine.json :as json]
            [koine.host :as host]
            [toolnexus.tool-test]
            [toolnexus.frontmatter-test]
            [toolnexus.mcp-test]
            [toolnexus.mcp-http-test]
            [toolnexus.skill-test]
            [toolnexus.adapter-test]
            [toolnexus.native-test]
            [toolnexus.http-test]
            [toolnexus.in-process-test]
            [toolnexus.builtin-test]
            [toolnexus.host-boundary-test]
            [toolnexus.content-test]
            [toolnexus.client-test]
            [toolnexus.classifier-test]
            [toolnexus.judge-test]
            [toolnexus.batteries-test]
            [toolnexus.translate-test]
            [toolnexus.a2a-test]
            [toolnexus.serve-test]
            [toolnexus.core-test]
            [toolnexus.agents.compaction-test]
            [toolnexus.agents.home-test]
            [toolnexus.agents.memory-hierarchy-test]
            [toolnexus.agents.loop-test]
            [toolnexus.agents.runtime-test]
            [toolnexus.agents.runtime-fixture-test]
            [toolnexus.acp-test :as acp-test]
            [toolnexus.host-engine-asks-test]
            [toolnexus.media-test]
            [toolnexus.mcp2026-test]
            [toolnexus.mcp-auth-test]
            [toolnexus.mcp-handler-test]
            [toolnexus.mcp-handler-conformance-test]
            [toolnexus.mcp-handler2026-test]
            [toolnexus.mock-llm-test]
            [toolnexus.stop-recovery-test]
            [toolnexus.reactive-compaction-test]
            [toolnexus.harness-styles-test]
            [toolnexus.harness-seam-test]
            [toolnexus.freehand-adapter-test]
            [toolnexus.freehand-conformance-test]
            [toolnexus.freehand-default-test]
            [toolnexus.coderuntime-test]
            [toolnexus.codemode-adapter-test]))

(def suites
  '[toolnexus.tool-test
    toolnexus.frontmatter-test
    toolnexus.mcp-test
    toolnexus.mcp-http-test
    toolnexus.skill-test
    toolnexus.adapter-test
    toolnexus.native-test
    toolnexus.http-test
    toolnexus.in-process-test
    toolnexus.builtin-test
    toolnexus.host-boundary-test
    toolnexus.content-test
    toolnexus.client-test
    toolnexus.classifier-test
    toolnexus.judge-test
    toolnexus.batteries-test
    toolnexus.translate-test
    toolnexus.a2a-test
    toolnexus.serve-test
    toolnexus.core-test
    toolnexus.agents.compaction-test
    toolnexus.agents.home-test
    toolnexus.agents.memory-hierarchy-test
    toolnexus.agents.loop-test
    toolnexus.agents.runtime-test
    toolnexus.agents.runtime-fixture-test
    toolnexus.acp-test
    toolnexus.host-engine-asks-test
    toolnexus.media-test
    toolnexus.mcp2026-test
    toolnexus.mcp-auth-test
    toolnexus.mcp-handler-test
    toolnexus.mcp-handler-conformance-test
    toolnexus.mcp-handler2026-test
    toolnexus.mock-llm-test
    toolnexus.stop-recovery-test
    toolnexus.reactive-compaction-test
    toolnexus.harness-styles-test
    toolnexus.harness-seam-test
    toolnexus.freehand-adapter-test
    toolnexus.freehand-conformance-test
    toolnexus.freehand-default-test
    toolnexus.coderuntime-test
    toolnexus.codemode-adapter-test])

;; A floor, not an exact count — it must fail on an EMPTY collection without
;; needing an edit every time a test is added. RAISED from 100 after an audit
;; removed the four largest suites from `suites` and this gate still reported OK:
;; 150 of 291 tests is 48% of the suite gone, and the floor could not see it.
(def minimum-tests 280)

;; The number of suites that MUST be registered. `suites` is a hand-kept
;; duplicate of the `:require` list above, and dropping an entry from it is the
;; exact bug that once hid 27 tests: the namespace still loads, so nothing errors,
;; and the count stays above any floor. Comparing `suites` against a constant is
;; the only check that can see the vector shrink, because every count derived
;; FROM the vector shrinks with it. Adding a suite is meant to be a two-line diff.
(def expected-suite-count 44)

(defn- declared-tests
  "How many deftests a namespace actually holds, read off its interns rather than
  off the run. A suite that is registered but collected NOTHING — a load that
  half-failed, a namespace whose tests were all renamed — is invisible in an
  aggregate that only sums what ran."
  [ns-sym]
  (count (filter (fn [v] (:test (meta v))) (vals (ns-interns ns-sym)))))

(defn- describe-throwable
  "clojure.test prints a caught throwable with `pr`, which on cljgo renders an
  ExceptionInfo as a bare `#object[*lang.ExceptionInfo]` — no message, no ex-data.
  Three intermittent failures in this suite were each reported that way and were
  undiagnosable from the log alone.

  So print what the object actually says. Costs nothing on a green run."
  [e]
  (let [msg  (try (ex-message e) (catch Throwable _ nil))
        data (try (ex-data e) (catch Throwable _ nil))
        cause (try (ex-cause e) (catch Throwable _ nil))]
    (str (or msg (pr-str e))
         (when data (str " | ex-data: " (pr-str data)))
         (when cause (str " | cause: " (or (try (ex-message cause) (catch Throwable _ nil))
                                           (pr-str cause)))))))

(defmethod t/report :error [m]
  ;; Same shape clojure.test uses, plus the message/ex-data it drops on the floor.
  (t/with-test-out
    (t/inc-report-counter :error)
    (println "\nERROR in" (t/testing-vars-str m))
    (when (seq t/*testing-contexts*) (println (t/testing-contexts-str)))
    (when-let [message (:message m)] (println message))
    (println "expected:" (pr-str (:expected m)))
    (print "  actual: ")
    (let [actual (:actual m)]
      (println (if (instance? Throwable actual)
                 (describe-throwable actual)
                 (pr-str actual))))))

(defn run []
  (let [s          (apply t/run-tests suites)
        assertions (+ (:pass s 0) (:fail s 0) (:error s 0))
        empty-ns   (vec (filter (fn [n] (zero? (declared-tests n))) suites))
        declared   (reduce + (map declared-tests suites))]
    {:host       (name host/id)
     :suites     (count suites)
     :tests      (:test s 0)
     :assertions assertions
     :fail       (:fail s 0)
     :error      (:error s 0)
     :gate       (cond
                   (zero? (:test s 0))            "FAILED: zero tests collected"
                   (not= (count suites) expected-suite-count)
                   (str "FAILED: " (count suites) " suites registered, expected "
                        expected-suite-count " — a suite was dropped from `suites`, "
                        "or one was added without updating `expected-suite-count`")
                   (seq empty-ns)
                   (str "FAILED: registered but holding zero tests: " (pr-str empty-ns))
                   (not= declared (:test s 0))
                   (str "FAILED: " declared " tests are declared across the registered "
                        "namespaces but " (:test s 0) " ran")
                   (< (:test s 0) minimum-tests)  (str "FAILED: only " (:test s 0)
                                                       " tests, expected >= " minimum-tests)
                   (pos? (+ (:fail s 0) (:error s 0))) "FAILED: assertions failed"
                   :else "OK")}))

(defn -main [& _]
  ;; ACP_FAKE_SERVER, checked FIRST, before the TN_EXAMPLES gate below: this
  ;; exact entry point (`clojure -M -m toolnexus.test-main` on the JVM,
  ;; `cljgo run src/run_tests.cljc` -> this -main on cljgo) is how
  ;; toolnexus.acp-test re-invokes ITSELF as a hermetic fake ACP agent
  ;; subprocess — the same "re-invoke the test binary" trick
  ;; golang/acp_test.go uses (GO_WANT_ACP_HELPER), generalised to this port's
  ;; two hosts because neither has a lighter-weight standalone entry point
  ;; that all five all-modes-check.sh legs already prove works. See
  ;; toolnexus.acp-test/fake-server-command and run-fake-server!.
  (if (= "1" (env/get-env "ACP_FAKE_SERVER"))
    (acp-test/run-fake-server!)
    (do
      ;; Several suites read the shared fixture tree via toolnexus.shared-examples-test:
      ;; TN_EXAMPLES when set, else the repo's examples/ found from the working
      ;; directory. Found nowhere, every fixture read fails with a path that names
      ;; nothing — so say it once, before anything runs.
      (when-not (te/examples-dir)
        (throw (ex-info (str "shared examples/ not found: set TN_EXAMPLES to the repo's "
                             "examples/ directory, or run from clojure/ or the repo root.")
                        {:gate "FAILED: shared examples/ not found"})))
      (let [r (run)]
        (println (json/write-str r))
        ;; The suite uses `future` for parallel tool calls. On the JVM the agent
        ;; pool's non-daemon threads keep the process alive for their 60s keepalive
        ;; after the last assertion, so a 7s suite takes 67s of wall clock. Present
        ;; on BOTH hosts — checked with (resolve 'clojure.core/shutdown-agents) —
        ;; so it needs no reader conditional and is a no-op where there is no pool.
        (shutdown-agents)
        (when-not (= "OK" (:gate r))
          (throw (ex-info (:gate r) r)))))))
