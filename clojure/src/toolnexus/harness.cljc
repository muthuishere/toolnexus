;; The harness seam (SPEC §8D.1). Port of golang/harness.go.
;;
;; A HARNESS is a "style" (a small prompt plus a particular tool surface, such as
;; freehand's bash or codemode's REPL) that composes with the host instead of
;; replacing anything of its own: it adds to the host's toolkit, appends to the
;; host's system prompt and chains after the host's hooks. A client with no
;; harness is byte-identical to one built before this seam existed.
;;
;; A harness is a plain map of closures (no protocol, no record — this file loads
;; the same on every host), built with `harness`:
;;
;;   :tools            (fn [base-toolkit]) -> toolkit   (base may be nil; must not mutate it)
;;   :prompt           (fn [base-prompt])  -> string    (base is "" when the host set none)
;;   :hooks            (fn [])             -> hooks map or nil, chained AFTER the host's
;;   :client-overrides (fn [])             -> {:disable-compaction :disable-stop-recovery
;;                                             :max-turns :on-metric :on-rejected} or nil
;;   :close            (fn [])             releases what it holds; MUST be idempotent
;;
;; Optional keys (SPEC §8D.1, the freehand transcript needs them; each is inert
;; when no harness sets it, so a plain client stays byte-identical):
;;
;;   :tools-for-run    (fn [run base-toolkit]) -> toolkit   called by the loop in place
;;                     of :tools, with the run's info map (see `run-info` below)
;;   :end-run          (fn [run])   called synchronously, before the run returns to its
;;                     caller (the run's :ended atom is already true)
;;
;; The run info is a plain map {:id :conversation-id :style :host-hooks :ended}. The
;; loop puts it under :run on every hook event and on the ToolContext of a tool built
;; with :context? true: :id is unique per run, :conversation-id is the ask/run id when
;; there is one, :host-hooks are the host's OWN hooks before any harness's were
;; chained on (nil when none; a harness that runs tool calls for the model gates them
;; with these), and :ended is an atom that holds true once the run has returned.
;;
;; :on-rejected (a client override) is (fn [{:turn :status :body :messages :run}]) ->
;; nil | {:messages? :send?}: offered a provider error that is not a context
;; overflow, at most once per turn, before reactive compaction; a map with :messages
;; or :send retries the call with it. Harnesses chain: the first non-nil answer wins.
;;
;; Use it with `with-harness` on a client, or pass `:harness` (or `:harness-name` +
;; `:harness-config`) to `toolnexus.client/create-client` /
;; `create-in-process-client`.
(ns toolnexus.harness
  (:require [clojure.string :as str]
            [toolnexus.tool :as tool]))

(def harness-api
  "The version of the harness interface. A harness built for another value is
  refused at registration (`register-harness`)."
  1)

(defn harness
  "Build a harness map from the closures you have; the rest default to nothing (identity tools and prompt, no hooks, no overrides, no-op close). :tools-for-run and :end-run are optional and stay absent unless given."
  [{:keys [tools prompt hooks client-overrides close tools-for-run end-run]}]
  (cond-> {:tools            (or tools identity)
           :prompt           (or prompt identity)
           :hooks            (or hooks (constantly nil))
           :client-overrides (or client-overrides (constantly nil))
           :close            (or close (constantly nil))}
    tools-for-run (assoc :tools-for-run tools-for-run)
    end-run       (assoc :end-run end-run)))

;; ---------------------------------------------------------------------------
;; registry
;; ---------------------------------------------------------------------------

(defonce ^:private registry (atom {}))

(defn- registered-names [] (vec (sort (keys @registry))))

(defn register-harness
  "Register a harness style under `name`. `api` is the harness-api the adapter
  was built for; any other value is refused (ex-info, :toolnexus/error
  :harness-api). `factory` is (fn [config]) -> harness. Registering a name
  twice replaces the earlier factory."
  [name api factory]
  (when (or (str/blank? (str name)) (not (fn? factory)))
    (throw (ex-info "toolnexus: register-harness needs a name and a factory" {})))
  (when (not= api harness-api)
    (throw (ex-info (str "toolnexus: harness " (pr-str (str name)) " targets harnessApi " api
                         ", this build is " harness-api)
                    {:toolnexus/error :harness-api :name (str name) :got api :want harness-api})))
  (swap! registry assoc (str name) {:api api :factory factory})
  nil)

(defn lookup-harness
  "Build the harness registered under `name` with `config`. An unknown name
  throws ex-info naming it (:toolnexus/error :unknown-harness)."
  [name config]
  (if-let [e (get @registry (str name))]
    ((:factory e) config)
    (throw (ex-info (str "toolnexus: unknown harness " (pr-str (str name))
                         " (registered: " (str/join " " (registered-names)) ")")
                    {:toolnexus/error :unknown-harness :name (str name)
                     :registered (registered-names)}))))

(defn harnesses
  "The registered harnesses as [{:name :api}], sorted by name, for doctor-style
  listings. Empty means only the default loop is available."
  []
  (vec (for [n (registered-names)] {:name n :api (:api (get @registry n))})))

;; ---------------------------------------------------------------------------
;; ChainHooks
;; ---------------------------------------------------------------------------

(defn- non-empty-string? [x] (and (string? x) (not= "" x)))

(defn chain-hooks
  "Compose hook maps in argument order (put the host first): :before-llm,
  :before-tool and :after-tool run in sequence, each seeing the previous one's
  rewrite (a :before-tool :result short-circuits the rest); :after-llm all run;
  :after-round injections are concatenated. A throw aborts, as for a single
  hook. nil maps and absent keys are skipped; the result is nil when nothing is
  set. With one live map it is returned as is."
  [& hs]
  (let [live (vec (remove nil? hs))]
    (case (count live)
      0 nil
      1 (first live)
      (let [fs (fn [k] (vec (keep k live)))
            bl (fs :before-llm) al (fs :after-llm) bt (fs :before-tool)
            at (fs :after-tool) ar (fs :after-round)]
        (cond-> {}
          (seq bl)
          (assoc :before-llm
                 (fn [ev]
                   (second
                    (reduce (fn [[ev merged] f]
                              (let [ov (f ev)]
                                (if (nil? ov)
                                  [ev merged]
                                  (let [pick (cond-> {}
                                               (some? (:messages ov)) (assoc :messages (:messages ov))
                                               ;; :send is this call's messages only, never kept (a later hook wins)
                                               (some? (:send ov))     (assoc :send (:send ov))
                                               (some? (:tools ov))    (assoc :tools (:tools ov))
                                               (non-empty-string? (:model ov)) (assoc :model (:model ov)))]
                                    [(merge ev pick) (merge (or merged {}) pick)]))))
                            [ev nil] bl))))
          (seq al)
          (assoc :after-llm (fn [ev] (doseq [f al] (f ev)) nil))

          (seq bt)
          (assoc :before-tool
                 (fn [ev]
                   (second
                    (reduce (fn [[ev merged] f]
                              (let [ov (f ev)]
                                (cond
                                  (nil? ov)      [ev merged]
                                  (:result ov)   (reduced [ev (assoc (or merged {}) :result (:result ov))])
                                  (:args ov)     [(assoc ev :args (:args ov)) (assoc (or merged {}) :args (:args ov))]
                                  :else          [ev (or merged {})])))
                            [ev nil] bt))))
          (seq at)
          (assoc :after-tool
                 (fn [ev]
                   (second
                    (reduce (fn [[ev merged] f]
                              (let [ov (f ev)]
                                (if (nil? ov)
                                  [ev merged]
                                  (let [pick (cond-> {}
                                               (:result ov) (assoc :result (:result ov))
                                               (:args ov)   (assoc :args (:args ov)))]
                                    [(merge ev pick) (merge (or merged {}) pick)]))))
                            [ev nil] at))))
          (seq ar)
          (assoc :after-round
                 (fn [ev]
                   (let [outs (keep (fn [f] (f ev)) ar)]
                     (when (seq outs)
                       {:inject (vec (mapcat :inject outs))})))))))))

;; ---------------------------------------------------------------------------
;; layering a harness on a client
;; ---------------------------------------------------------------------------

(defn- apply-overrides [client ov]
  (cond-> client
    (:disable-compaction ov)    (dissoc :compact-on-overflow)
    (:disable-stop-recovery ov) (assoc :stop-recovery false)
    ;; a suggestion: used ONLY when the host left :max-turns unset
    (and (pos? (long (or (:max-turns ov) 0))) (false? (::max-turns-host client)))
    (assoc :max-turns (:max-turns ov) ::max-turns-host true)
    (:on-metric ov)
    (assoc :on-metric (let [host (:on-metric client) mine (:on-metric ov)]
                        (fn [ev] (when host (host ev)) (mine ev))))
    ;; layered harnesses are asked in order; the first non-nil answer wins
    (:on-rejected ov)
    (assoc :on-rejected (let [prev (:on-rejected client) mine (:on-rejected ov)]
                          (if prev
                            (fn [ev] (or (prev ev) (mine ev)))
                            mine)))))

(defn with-harness
  "A client that runs `h` over this one: same transport, store and metrics, host
  options intact, h's hooks chained after the host's, its prompt applied and its
  tools added. The argument client is not modified (it is a value). Layering
  several harnesses applies them in call order. A nil `h` returns the client."
  [client h]
  (if (nil? h)
    client
    (let [hooks (chain-hooks (:hooks client) ((:hooks h)))
          p0    (or (:system-prompt client) "")
          p1    ((:prompt h) p0)]
      (-> client
          ;; the host's OWN hooks, remembered before the first harness chains on (SPEC
          ;; §8D.1 RunInfo.HostHooks); later layers keep the first value
          (cond-> (empty? (:harnesses client)) (assoc ::host-hooks (:hooks client)))
          (cond-> hooks (assoc :hooks hooks))
          (cond-> (not (and (nil? (:system-prompt client)) (= "" p1))) (assoc :system-prompt p1))
          (apply-overrides ((:client-overrides h)))
          (update :harnesses (fnil conj []) h)))))

(defn apply-tools
  "The toolkit the loop runs for this turn: `toolkit` passed through every
  harness layered on `client`, in order. With no harness it is `toolkit`
  unchanged (and may be nil). With a `run` info map (SPEC §8D.1) a harness that
  has :tools-for-run is called with it, in place of :tools."
  ([client toolkit] (apply-tools client toolkit nil))
  ([client toolkit run]
   (if-let [hs (seq (:harnesses client))]
     (reduce (fn [tk h] (or (if-let [f (:tools-for-run h)] (f run tk) ((:tools h) tk)) tk)) toolkit hs)
     toolkit)))

(defn end-run!
  "SPEC §8D.1 EndRun: tell every harness with :end-run that the run described by
  `run` has returned. Synchronous, in order; a throw from one is swallowed so it can
  never replace the run's own result or error."
  [client run]
  (doseq [h (:harnesses client)]
    (when-let [f (:end-run h)]
      (try (f run) (catch Throwable _ nil))))
  nil)

(defn close!
  "Close every harness layered on this client (idempotent harnesses make this
  idempotent). Toolkits are not closed. Every harness is closed even when one
  throws; the first throw is rethrown after."
  [client]
  (let [errs (atom [])]
    (doseq [h (:harnesses client)]
      (try ((:close h)) (catch Throwable e (swap! errs conj e))))
    (when-let [e (first @errs)] (throw e))
    nil))

(defn resolve-harness
  "create-client helper: the harness in `opts` (:harness, or :harness-name looked
  up with :harness-config), or nil."
  [opts]
  (let [h (or (:harness opts)
              (when-let [n (:harness-name opts)] (lookup-harness n (:harness-config opts))))]
    h))
