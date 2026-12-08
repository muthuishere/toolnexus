;; SPEC 8D.1 - the harness seam: chain-hooks, registry, with-harness, overrides,
;; byte-identical default. Port of golang/harness tests. Hermetic: in-process models.
(ns toolnexus.harness-seam-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [koine.json :as json]
            [toolnexus.client :as client]
            [toolnexus.harness :as harness]
            [toolnexus.tool :as tool]))

(defn- ex-of [f] (try (f) nil (catch Throwable e e)))

(deftest chain-hooks-runs-in-order-and-skips-nils
  (is (nil? (harness/chain-hooks)))
  (is (nil? (harness/chain-hooks nil nil)))
  (let [a {:before-llm (fn [_] nil)}]
    (is (identical? a (harness/chain-hooks nil a nil)) "one live set is returned as is"))
  (let [log (atom [])
        host {:before-llm (fn [ev] (swap! log conj [:host (:messages ev)]) {:messages ["rewritten-by-host"]})
              :after-llm  (fn [_] (swap! log conj :host-after) nil)
              :after-round (fn [_] {:inject ["h"]})}
        mine {:before-llm (fn [ev] (swap! log conj [:mine (:messages ev)]) {:model "m2"})
              :after-llm  (fn [_] (swap! log conj :mine-after) nil)
              :after-round (fn [_] {:inject ["m1" "m2"]})}
        c    (harness/chain-hooks host nil mine)]
    (is (= {:messages ["rewritten-by-host"] :model "m2"} ((:before-llm c) {:messages ["orig"] :model "m"})))
    (is (= [[:host ["orig"]] [:mine ["rewritten-by-host"]]] @log) "host first; each hook sees the previous rewrite")
    (reset! log [])
    ((:after-llm c) {})
    (is (= [:host-after :mine-after] @log) "after-llm: all run, host first")
    (is (= {:inject ["h" "m1" "m2"]} ((:after-round c) {})) "after-round injections are concatenated")))

(deftest chain-before-tool-and-after-tool
  (let [seen (atom [])
        host {:before-tool (fn [ev] (swap! seen conj [:host (:args ev)]) {:args {:x 2}})
              :after-tool  (fn [ev] (swap! seen conj [:host-after (:result ev)]) {:result {:output "A"}})}
        mine {:before-tool (fn [ev] (swap! seen conj [:mine (:args ev)]) nil)
              :after-tool  (fn [ev] (swap! seen conj [:mine-after (:result ev)]) nil)}
        c    (harness/chain-hooks host mine)]
    (is (= {:args {:x 2}} ((:before-tool c) {:name "t" :args {:x 1}})))
    (is (= {:result {:output "A"}} ((:after-tool c) {:name "t" :args {:x 2} :result {:output "orig"}})))
    (is (= [[:host {:x 1}] [:mine {:x 2}] [:host-after {:output "orig"}] [:mine-after {:output "A"}]] @seen))
    (testing "a before-tool :result short-circuits the rest"
      (let [ran (atom false)
            gate {:before-tool (fn [_] {:result {:output "denied" :isError true}})}
            later {:before-tool (fn [_] (reset! ran true) nil)}]
        (is (= {:result {:output "denied" :isError true}}
               ((:before-tool (harness/chain-hooks gate later)) {:name "t" :args {}})))
        (is (false? @ran))))
    (testing "a throw aborts the chain"
      (let [boom {:before-tool (fn [_] (throw (ex-info "no" {})))}
            c2 (harness/chain-hooks boom mine)]
        (is (= "no" (ex-message (ex-of #((:before-tool c2) {:name "t" :args {}})))))))))

(deftest registry-and-api-version
  (let [name (str "seam-test-" (random-uuid))
        h    (harness/harness {:prompt (fn [b] (str b "+p"))})]
    (is (= 1 harness/harness-api))
    (is (nil? (harness/register-harness name harness/harness-api (fn [_] h))))
    (is (some #(= {:name name :api 1} %) (harness/harnesses)) "listed for doctor output")
    (is (= (map :name (harness/harnesses)) (sort (map :name (harness/harnesses)))) "sorted by name")
    (is (identical? h (harness/lookup-harness name nil)))
    (testing "unknown harness fails naming it"
      (let [e (ex-of #(harness/lookup-harness "nope" nil))]
        (is (str/includes? (ex-message e) "\"nope\""))
        (is (= :unknown-harness (:toolnexus/error (ex-data e))))))
    (testing "an adapter built for another harnessApi is refused"
      (let [e (ex-of #(harness/register-harness "future" 2 (fn [_] h)))]
        (is (= :harness-api (:toolnexus/error (ex-data e))))
        (is (not-any? #(= "future" (:name %)) (harness/harnesses)))))
    (testing "create-client resolves :harness-name and fails at creation when it is unknown"
      (let [base {:base-url "http://x.invalid" :model "m" :api-key "YOUR_KEY_HERE"}
            c    (client/create-client (assoc base :harness-name name))
            e    (ex-of #(client/create-client (assoc base :harness-name "nope")))]
        (is (= "+p" (subs (:system-prompt c) (- (count (:system-prompt c)) 2))))
        (is (str/includes? (ex-message e) "nope"))))))

(defn- scripted-client
  "An in-process client whose requests are recorded; extra opts merge in."
  [extra]
  (let [reqs (atom [])
        c (client/create-in-process-client
           (merge {:model "m" :generate (fn [req] (swap! reqs conj req) {:content "ok"})} extra))]
    [c reqs]))

(deftest no-harness-is-byte-identical
  (let [tk (tool/toolkit [(tool/tool {:name "t" :description "d" :input-schema {:type "object"}
                                      :execute (fn [_] (tool/success "x"))})])
        run (fn [extra] (let [[c reqs] (scripted-client (merge {:system-prompt "SYS"} extra))
                              r (client/run c "go" {:toolkit tk})]
                          [r (mapv #(json/write-str (:body %)) @reqs)]))
        [r1 b1] (run {})
        [r2 b2] (run {:harness nil})]
    (is (= b1 b2) "request bytes identical")
    (is (= (dissoc r1 :usage) (dissoc r2 :usage)))
    (is (identical? tk (harness/apply-tools {} tk)) "no harness => the toolkit is untouched")
    (is (nil? (harness/apply-tools {} nil)))
    (let [[c _] (scripted-client {})]
      (is (identical? c (client/with-harness c nil))))))

(deftest with-harness-projects-tools-prompt-and-hooks
  (let [events (atom [])
        h (harness/harness
           {:tools (fn [base] (tool/add-tools (tool/map-tools base identity)
                                              [(tool/tool {:name "mine" :description "m" :input-schema {:type "object"}
                                                           :execute (fn [_] (tool/success "m"))})]))
            :prompt (fn [base] (str base "|HARNESS"))
            :hooks (fn [] {:before-llm (fn [_] (swap! events conj :harness-before-llm) nil)})})
        [c reqs] (scripted-client {:system-prompt "HOST"
                                   :hooks {:before-llm (fn [_] (swap! events conj :host-before-llm) nil)}})
        c2 (client/with-harness c h)
        host-tk (tool/toolkit [])
        _  (client/run c2 "go" {:toolkit host-tk})
        req (first @reqs)]
    (is (= "HOST|HARNESS" (:content (first (:messages req)))))
    (is (= ["mine"] (map #(get-in % [:function :name]) (:tools req))))
    (is (= [:host-before-llm :harness-before-llm] @events) "host first, neither dropped")
    (is (empty? (:tools host-tk)) "the host toolkit is not mutated")
    (is (= "HOST" (:system-prompt c)) "the receiver client is not modified")
    (testing "layering applies in call order"
      (let [c3 (-> c (client/with-harness (harness/harness {:prompt #(str % "+a")}))
                   (client/with-harness (harness/harness {:prompt #(str % "+b")})))]
        (is (= "HOST+a+b" (:system-prompt c3)))))
    (testing "an in-process client takes :harness too"
      (let [[c4 reqs4] (scripted-client {:system-prompt "HOST" :harness h})]
        (client/run c4 "go" {:toolkit nil})
        (is (= "HOST|HARNESS" (:content (first (:messages (first @reqs4))))))
        (is (= ["mine"] (map #(get-in % [:function :name]) (:tools (first @reqs4)))))))))

(deftest client-overrides-merge-and-host-budgets-win
  (let [metrics (atom [])
        ov (fn [m] (harness/harness {:client-overrides (fn [] m)}))
        base {:base-url "http://x.invalid" :model "m" :api-key "YOUR_KEY_HERE"
              :compact-on-overflow (fn [_] nil) :stop-recovery true
              :on-metric (fn [ev] (swap! metrics conj [:host ev]))}]
    (testing "compaction and stop-recovery switched off; suggested max-turns used only when the host set none"
      (let [c (client/create-client (assoc base :harness (ov {:disable-compaction true :disable-stop-recovery true
                                                              :max-turns 50 :on-metric (fn [ev] (swap! metrics conj [:mine ev]))})))]
        (is (nil? (:compact-on-overflow c)))
        (is (false? (:stop-recovery c)))
        (is (= 50 (:max-turns c)))
        ((:on-metric c) {:event "x"})
        (is (= [[:host {:event "x"}] [:mine {:event "x"}]] @metrics) "on-metric chains, host first")))
    (testing "a host :max-turns always wins"
      (let [c (client/create-client (assoc base :max-turns 2 :harness (ov {:max-turns 50})))]
        (is (= 2 (:max-turns c)))))
    (testing "with-harness on a built client respects the same rule"
      (is (= 50 (:max-turns (client/with-harness (client/create-client base) (ov {:max-turns 50})))))
      (is (= 7 (:max-turns (client/with-harness (client/create-client (assoc base :max-turns 7)) (ov {:max-turns 50}))))))))

(deftest close-closes-every-layered-harness-and-rethrows-the-first-error
  (let [closed (atom [])
        mk (fn [id & [boom]] (harness/harness {:close (fn [] (swap! closed conj id) (when boom (throw (ex-info boom {}))))}))
        [c _] (scripted-client {})
        c2 (-> c (client/with-harness (mk :a "first")) (client/with-harness (mk :b)) (client/with-harness (mk :c "second")))
        e (ex-of #(client/close c2))]
    (is (= [:a :b :c] @closed) "every harness is closed even when one throws")
    (is (= "first" (ex-message e)))
    (is (nil? (client/close c)) "a client with no harness has nothing to close")))

(deftest map-tools-shares-keys-drops-and-never-mutates
  (let [mk (fn [n] (tool/tool {:name n :description n :input-schema {:type "object"} :execute (fn [_] (tool/success n))}))
        tk (assoc (tool/toolkit [(mk "a") (mk "b")]) :skills-prompt "SKILLS")
        out (tool/map-tools tk (fn [t] (when (= "a" (:name t)) (assoc t :description "A!"))))]
    (is (= ["a"] (tool/tool-names out)))
    (is (= "A!" (get-in out [:tools "a" :description])))
    (is (= "SKILLS" (:skills-prompt out)))
    (is (= ["a" "b"] (tool/tool-names tk)))
    (is (not= (tool/toolkit-id tk) (tool/toolkit-id out)) "a new identity")
    (is (= [] (tool/tool-names (tool/map-tools nil identity))) "nil maps to an empty toolkit")))
