;; The freehand transcript (SPEC 8D "freehand"): transcript.json, the sync that adopts or
;; refuses the model's edits of it, the rollback on a provider rejection, the meter note,
;; blobs for attachments, and the conversion between the client loop's canonical messages
;; and the file's items. Port of golang/harness/freehand/{transcript,wire,attach}.go.
;;
;; An item is {:id :role :parts :calls :call :text}; a part {:type :text :mimeType :name
;; :blob :bytes :url}; a call {:id :name :args}. Roles: user, assistant, tool, note. The
;; file never depends on the provider style; render and from-wire convert.
(ns toolnexus.harness.freehand.transcript
  (:require [clojure.string :as str]
            [koine.codec :as codec]
            [koine.env :as env]
            [koine.fs :as fs]
            [koine.json :as json]
            [koine.process :as proc]
            [koine.text :as text]
            [koine.time :as ktime]
            [toolnexus.content :as content]
            [toolnexus.harness.freehand.base :as base]))

(def note-refused "[harness] transcript.json was edited but could not be loaded (%s); the previous transcript is used.")
(def note-rollback "[harness] the provider rejected your edited transcript.json; restored the last accepted version.")

;; ---------------------------------------------------------------------------
;; the run state
;; ---------------------------------------------------------------------------

(defn new-state
  "One run's (or one conversation's) transcript state. ad: the adapter context
  {:o options :work-dir :now (fn [] ms) :env-fn (fn [] {:cwd :os :shell :date :git-root})}."
  [ad dir style]
  {:ad ad :dir dir :style (or style "openai") :lock (atom false)
   :start ((:now ad)) 
   :s (atom {:items [] :meta {:host-seen 0 :next-id 0 :calls 0 :in 0 :cached 0 :out 0 :cost 0.0 :cost-known true}
             :fresh true :last-text nil :size 0 :refused nil :sys nil :pending nil
             :bash-turn 0 :bash-k 0 :info {} :last-sent [] :last-accepted [] :since []
             :accepted false :edit-in-flight false :dirty false})})

(defn g [st k] (get @(:s st) k))
(defn s! [st k v] (swap! (:s st) assoc k v) nil)
(defn u! [st k f & args] (swap! (:s st) (fn [m] (apply update m k f args))) nil)
(defn meta! [st f & args] (swap! (:s st) (fn [m] (apply update m :meta f args))) nil)

(defn with-lock
  "Run f (a thunk) holding st's lock (a spin lock: no locking, no java.*). Not reentrant."
  [st f]
  (let [l (:lock st)]
    (loop [n 0]
      (if (compare-and-set! l false true)
        (try (f) (finally (reset! l false)))
        (do (ktime/sleep! (if (< n 50) 1 5)) (recur (inc n)))))))


(defn transcript-path [st] (str (:dir st) "/transcript.json"))
(defn meta-path [st] (str (:dir st) "/freehand.json"))
(defn opts [st] (:o (:ad st)))

;; ---------------------------------------------------------------------------
;; JSON, the way Go writes the file (indent 2, struct field order, no HTML escaping)
;; ---------------------------------------------------------------------------

(defn- kstr [k] (if (keyword? k) (subs (str k) 1) (str k)))

(defn- jstr [s]
  (-> (json/write-str (str s))
      (str/replace "\u2028" "\\u2028")
      (str/replace "\u2029" "\\u2029")))

(declare pp)

(defn- pp-pairs [pairs ind]
  (if (empty? pairs)
    "{}"
    (let [in2 (str ind "  ")]
      (str "{\n"
           (str/join ",\n" (for [[k v] pairs] (str in2 (jstr (kstr k)) ": " (pp v in2))))
           "\n" ind "}"))))

(defn pp
  "v as Go's json.MarshalIndent (2 spaces) writes it: maps with sorted keys; a map
  {::obj [[k v] ...]} is an object with its fields in that order."
  [v ind]
  (cond
    (nil? v) "null"
    (string? v) (jstr v)
    (keyword? v) (jstr (kstr v))
    (boolean? v) (str v)
    (integer? v) (str v)
    (number? v) (let [d (double v)]
                  (if (and (== d (double (long d))) (< d 1e15) (> d -1e15)) (str (long d)) (json/write-str v)))
    (and (map? v) (contains? v ::obj)) (pp-pairs (::obj v) ind)
    (map? v) (pp-pairs (sort (fn [a b] (text/compare-strings (kstr (key a)) (kstr (key b)))) v) ind)
    (sequential? v) (if (empty? v)
                      "[]"
                      (let [in2 (str ind "  ")]
                        (str "[\n" (str/join ",\n" (map #(str in2 (pp % in2)) v)) "\n" ind "]")))
    :else (jstr (str v))))

(defn- present? [v]
  (cond (nil? v) false (string? v) (not= "" v) (number? v) (not (zero? v)) (sequential? v) (boolean (seq v)) :else true))

(defn- part-obj [p]
  {::obj (vec (for [k [:type :text :mimeType :name :blob :bytes :url]
                    :when (or (= k :type) (present? (get p k)))]
                [k (get p k)]))})

(defn- item-obj [it]
  {::obj (vec (concat
               [[:id (or (:id it) "")] [:role (or (:role it) "")]]
               (when (seq (:parts it)) [[:parts (mapv part-obj (:parts it))]])
               (when (seq (:calls it))
                 [[:calls (mapv (fn [c] {::obj [[:id (:id c)] [:name (:name c)] [:args (or (:args c) {})]]}) (:calls it))]])
               (when (present? (:call it)) [[:call (:call it)]])
               (when (present? (:text it)) [[:text (:text it)]])))})

(defn encode-transcript
  "transcript.json's text for items (Go: json.Encoder, indent 2, no HTML escape, trailing newline)."
  [items]
  (str (pp {::obj [[:items (mapv item-obj items)]]} "") "\n"))

(defn meta-json
  "freehand.json: the harness's own bookkeeping next to the transcript."
  [m]
  (json/write-str {:hostSeen (:host-seen m) :nextId (:next-id m) :calls (:calls m) :in (:in m)
                   :cached (:cached m) :out (:out m) :cost (:cost m) :costKnown (:cost-known m)}))

;; ---------------------------------------------------------------------------
;; reading a transcript.json
;; ---------------------------------------------------------------------------

(defn- bad! [msg] (throw (ex-info msg {::bad true})))

(defn- str-field [m k]
  (let [v (get m k)]
    (cond (nil? v) "" (string? v) v :else (bad! (str "json: cannot unmarshal into Go struct field of type string: " (kstr k))))))

(defn- coerce-part [p]
  (when-not (map? p) (bad! "json: cannot unmarshal into Go value of type freehand.Part"))
  (let [b (get p :bytes)]
    (cond-> {:type (str-field p :type)}
      (present? (str-field p :text)) (assoc :text (str-field p :text))
      (present? (str-field p :mimeType)) (assoc :mimeType (str-field p :mimeType))
      (present? (str-field p :name)) (assoc :name (str-field p :name))
      (present? (str-field p :blob)) (assoc :blob (str-field p :blob))
      (and (number? b) (pos? b)) (assoc :bytes (long b))
      (present? (str-field p :url)) (assoc :url (str-field p :url))
      (and (some? b) (not (number? b))) (bad! "json: cannot unmarshal into Go struct field Part.bytes of type int64"))))

(defn- coerce-call [c]
  (when-not (map? c) (bad! "json: cannot unmarshal into Go value of type freehand.Call"))
  (let [a (get c :args)]
    (when-not (or (nil? a) (map? a)) (bad! "json: cannot unmarshal into Go struct field Call.args of type map[string]interface {}"))
    {:id (str-field c :id) :name (str-field c :name) :args (or a {})}))

(defn- list-of [v f what]
  (cond (nil? v) nil
        (sequential? v) (mapv f v)
        :else (bad! (str "json: cannot unmarshal into Go struct field Item." what " of type slice"))))

(defn- coerce-item [it]
  (cond
    (nil? it) {:id "" :role ""}
    (not (map? it)) (bad! "json: cannot unmarshal into Go value of type freehand.Item")
    :else (cond-> {:id (str-field it :id) :role (str-field it :role)}
            (seq (list-of (:parts it) coerce-part "parts")) (assoc :parts (list-of (:parts it) coerce-part "parts"))
            (seq (list-of (:calls it) coerce-call "calls")) (assoc :calls (list-of (:calls it) coerce-call "calls"))
            (present? (str-field it :call)) (assoc :call (str-field it :call))
            (present? (str-field it :text)) (assoc :text (str-field it :text)))))

(defn validate-items
  "The shape SPEC 8D requires of the file: returns nil when valid, else the reason."
  [items]
  (if (empty? items)
    "no items"
    (if (not= "user" (:role (first items)))
      "the first item is not a user item"
      (loop [i 0 items items open #{} seen #{}]
        (if-let [it (first items)]
          (let [label (if (= "" (:id it)) (str "#" (inc i)) (:id it))]
            (case (:role it)
              ("user" "note") (recur (inc i) (rest items) open seen)
              "assistant"
              (if (seq open)
                (str "call " (first (text/sort-strings open)) " has no tool result")
                (let [r (reduce (fn [[open seen] c]
                                  (cond
                                    (or (= "" (:id c)) (= "" (:name c))) (reduced [:err (str "item " label " has a call without an id or name")])
                                    (contains? seen (:id c)) (reduced [:err (str "call id " (:id c) " is used twice")])
                                    :else [(conj open (:id c)) (conj seen (:id c))]))
                                [open seen] (:calls it))]
                  (if (= :err (first r))
                    (second r)
                    (recur (inc i) (rest items) (first r) (second r)))))
              "tool"
              (if-not (contains? open (:call it))
                (if (contains? seen (:call it))
                  (str "call " (:call it) " has more than one tool result, or its result does not follow the assistant item that made it")
                  (str "tool result " label " answers no call"))
                (recur (inc i) (rest items) (disj open (:call it)) seen))
              (str "item " label " has unknown role " (pr-str (:role it)))))
          (when (seq open)
            (str "call " (first (text/sort-strings open)) " has no tool result")))))))

(defn parse-transcript
  "Parse the text of a transcript.json: {:items [...]} or {:reason r :items-after n}."
  [s]
  (let [raw (try {:ok (json/read-str s {:key-fn keyword})} (catch Throwable e {:err (or (ex-message e) "invalid")}))]
    (cond
      (:err raw) {:reason (str "not valid JSON: " (:err raw))}
      (not (map? (:ok raw))) {:reason "not valid JSON: json: cannot unmarshal into Go value of type map[string]json.RawMessage"}
      (not (vector? (get (:ok raw) :items))) {:reason "no items array"}
      :else
      (let [its (try {:ok (mapv coerce-item (get (:ok raw) :items))}
                     (catch Throwable e (if (::bad (ex-data e)) {:err (ex-message e)} (throw e))))]
        (if (:err its)
          {:reason (str "an item is not a valid object: " (:err its)) :items-after (count (get (:ok raw) :items))}
          (if-let [why (validate-items (:ok its))]
            {:reason why :items-after (count (:ok its))}
            {:items (:ok its)}))))))

;; ---------------------------------------------------------------------------
;; files
;; ---------------------------------------------------------------------------

(defn- chmod700! [d] (try (proc/sh ["chmod" "700" d] {:timeout-ms 10000}) (catch Throwable _ nil)))

(defn ensure-dir!
  "mkdir -p d with mode 0700 for the directories it creates."
  [d]
  (when-not (fs/exists? d)
    (let [parent (let [i (str/last-index-of d "/")] (when (and i (pos? i)) (subs d 0 i)))]
      (when (and parent (not (fs/exists? parent))) (ensure-dir! parent)))
    (fs/mkdirs! d)
    (chmod700! d))
  d)

(defn- write-file! [path text] (fs/write-file path text))

(defn save!
  "Write transcript.json and freehand.json. The state lock is held."
  [st]
  (let [txt (encode-transcript (g st :items))]
    (try (write-file! (transcript-path st) txt)
         (s! st :last-text txt)
         (s! st :size (text/utf8-length txt))
         (catch Throwable _ nil))
    (try (write-file! (meta-path st) (meta-json (g st :meta))) (catch Throwable _ nil))
    (s! st :dirty false)))

(defn- read-text [path] (try (when (fs/exists? path) (fs/read-file path)) (catch Throwable _ nil)))

(defn load!
  "A stored transcript and its bookkeeping, when present."
  [st]
  (when-let [mt (read-text (meta-path st))]
    (try (let [m (json/read-str mt {:key-fn keyword})]
           (when (map? m)
             (u! st :meta merge {:host-seen (long (or (:hostSeen m) 0)) :next-id (long (or (:nextId m) 0))
                                 :calls (long (or (:calls m) 0)) :in (long (or (:in m) 0))
                                 :cached (long (or (:cached m) 0)) :out (long (or (:out m) 0))
                                 :cost (double (or (:cost m) 0.0)) :cost-known (if (contains? m :costKnown) (boolean (:costKnown m)) true)})))
         (catch Throwable _ nil)))
  (when-let [tt (read-text (transcript-path st))]
    (let [r (parse-transcript tt)]
      (when (:items r)
        (s! st :items (:items r))
        (s! st :last-text tt)
        (s! st :size (text/utf8-length tt))))))

;; ---------------------------------------------------------------------------
;; blobs
;; ---------------------------------------------------------------------------

(defn- valid-b64? [s]
  (and (string? s) (zero? (mod (count s) 4)) (boolean (re-matches #"[A-Za-z0-9+/]*={0,2}" s))))

(defn- b64-decode [s] (when (valid-b64? s) (try (codec/decode-bytes s) (catch Throwable _ nil))))

(defn- blob-part [kind mime name blob nbytes]
  (cond-> {:type kind}
    (present? mime) (assoc :mimeType mime)
    (present? name) (assoc :name name)
    :always (assoc :blob blob :bytes nbytes)))

(defn save-blob-bytes!
  "Store data (a byte array) under blobs/<sha256>.<ext> and return the stored part."
  [st kind mime name data]
  (let [dir (ensure-dir! (str (:dir st) "/blobs"))
        hex (base/sha256-hex-bytes data dir)
        blob (str hex "." (base/blob-ext mime))
        p (str dir "/" blob)]
    (when-not (fs/exists? p) (fs/write-bytes p data))
    (blob-part kind mime name blob (count data))))

(defn read-blob
  "A blob's bytes as base64, or nil when it is missing or its name is not a plain file name."
  [st blob]
  (when (and (string? blob) (not (str/includes? blob "/")) (not (str/starts-with? blob ".")) (not= "" blob))
    (let [p (str (:dir st) "/blobs/" blob)]
      (try (when (fs/exists? p) (codec/encode (fs/read-bytes p))) (catch Throwable _ nil)))))

(defn remote-url? [u]
  (let [l (str/lower-case (str u))] (or (str/starts-with? l "http://") (str/starts-with? l "https://"))))

(defn store-part!
  "A §1B part as a transcript part: text stays text, inline data becomes a blob, a remote URL is kept."
  [st cp]
  (let [t (:type cp)]
    (if (or (nil? t) (= "" t) (= "text" t))
      {:type "text" :text (or (:text cp) "")}
      (let [mime (or (:mimeType cp) "")]
        (cond
          (present? (:data cp))
          (if-let [bs (b64-decode (:data cp))]
            (try (save-blob-bytes! st t mime (:name cp) bs)
                 (catch Throwable e {:type "text" :text (str "[" t " not stored: " (or (ex-message e) "error") "]")}))
            {:type "text" :text (str "[" t " not stored: bad base64]")})

          (str/starts-with? (str (:url cp)) "data:")
          (let [rest* (subs (:url cp) 5)
                i (str/index-of rest* ",")
                meta* (if i (subs rest* 0 i) rest*)
                payload (if i (subs rest* (inc i)) "")
                m (let [j (str/index-of meta* ";")] (if j (subs meta* 0 j) meta*))
                mime (if (and (not= "" m) (= "" mime)) m mime)]
            (if-let [bs (b64-decode payload)]
              (try (save-blob-bytes! st t mime (:name cp) bs)
                   (catch Throwable e {:type "text" :text (str "[" t " not stored: " (or (ex-message e) "error") "]")}))
              {:type "text" :text (str "[" t " not stored: bad data URL]")}))

          :else (cond-> {:type t}
                  (present? mime) (assoc :mimeType mime)
                  (present? (:name cp)) (assoc :name (:name cp))
                  (present? (:url cp)) (assoc :url (:url cp))))))))

(defn save-tool-parts!
  "Store a bridged tool's non-text parts; one announcement line per part, for tn-tool's output."
  [st parts]
  (with-lock st
    (fn [] (vec (for [cp parts
               :when (not (or (nil? (:type cp)) (= "" (:type cp)) (= "text" (:type cp))))
               :let [p (store-part! st cp)]]
           (if (str/blank? (str (:blob p)))
             (if (present? (:url p))
               (str "[" (:type cp) " at " (:url p) " " (or (:mimeType cp) "") "]")
               (str (:text p)))
             (str "[" (:type p) " saved: " (:dir st) "/blobs/" (:blob p) " " (:mimeType p) " " (:bytes p)
                  " bytes; add it to transcript.json to view it]")))))))

;; images the model adds by path

(defn- allowed-roots [st]
  (vec (distinct (keep (fn [r] (when (and r (not= "" r)) (try (when (fs/exists? r) (fs/real-path r)) (catch Throwable _ nil))))
                       [(:work-dir (:ad st)) (:dir st) (or (env/get-env "TMPDIR") "/tmp") "/tmp"]))))

(defn- within? [p root]
  (let [root (if (str/ends-with? root "/") (subs root 0 (dec (count root))) root)]
    (or (= p root) (str/starts-with? p (str root "/")))))

(defn- file-size [p]
  (try (parse-long (str/trim (:out (proc/sh ["sh" "-c" "wc -c < \"$1\"" "sh" p] {:timeout-ms 10000}))))
       (catch Throwable _ nil)))

(defn load-image
  "Load an input-form image part: [part nil] or [nil reason]."
  [st url]
  (let [p0 (if (str/starts-with? url "file://") (subs url 7) url)
        p  (if (str/starts-with? p0 "/") p0 (str (:work-dir (:ad st)) "/" p0))
        real (try (when (fs/exists? p) (fs/real-path p)) (catch Throwable _ nil))]
    (cond
      (nil? real) [nil "not found"]
      (fs/directory? real) [nil "not a regular file"]
      (not (some #(within? real %) (allowed-roots st))) [nil "outside allowed folders"]
      :else
      (let [mx (let [m (long (or (:image-max-bytes (opts st)) 0))] (if (pos? m) m base/default-image-max-bytes))
            size (file-size real)]
        (cond
          (nil? size) [nil "not found"]
          (> size mx) [nil "too large"]
          :else
          (let [bs (try (fs/read-bytes real) (catch Throwable _ nil))]
            (if (nil? bs)
              [nil "not found"]
              (if-let [mime (base/image-mime (take 12 (seq bs)))]
                (let [dir (ensure-dir! (str (:dir st) "/blobs"))
                      hex (or (base/sha256-hex-file real) (base/sha256-hex-bytes bs dir))
                      blob (str hex "." (base/blob-ext mime))
                      bp (str dir "/" blob)]
                  (when-not (fs/exists? bp) (fs/write-bytes bp bs))
                  [(blob-part "image" mime (let [i (str/last-index-of real "/")] (if i (subs real (inc i)) real)) blob (count bs)) nil])
                [nil "not an image"]))))))))

(defn load-input-parts!
  "Rewrite every input-form image part of an edited transcript to the stored form, or to the
  text [image not attached: REASON]."
  [st items]
  (mapv (fn [it]
          (if-not (seq (:parts it))
            it
            (update it :parts
                    (fn [ps]
                      (mapv (fn [p]
                              (if (or (present? (:blob p)) (not (present? (:url p))) (remote-url? (:url p))
                                      (str/starts-with? (:url p) "data:"))
                                p
                                (if (not= "image" (:type p))
                                  {:type "text" :text (str "[" (:type p) " not attached: only images can be added by path]")}
                                  (let [[part why] (load-image st (:url p))]
                                    (if why {:type "text" :text (str "[image not attached: " why "]")} part)))))
                            ps)))))
        items))

;; ---------------------------------------------------------------------------
;; loop messages -> items
;; ---------------------------------------------------------------------------

(defn- maps-of [v] (if (sequential? v) (filterv map? v) []))

(defn- part-from-map [m]
  (let [t (:type m)
        s (fn [k] (let [v (get m k)] (if (string? v) v "")))]
    (case t
      "text" {:type "text" :text (s :text)}
      ("image" "file" "audio")
      (let [src (:source m)]
        (cond-> {:type t}
          (present? (s :mimeType)) (assoc :mimeType (s :mimeType))
          (present? (s :data)) (assoc :data (s :data))
          (present? (s :url)) (assoc :url (s :url))
          (present? (s :name)) (assoc :name (s :name))
          (map? src) (assoc :data (str (:data src)) :mimeType (str (:media_type src)))))
      nil)))

(defn- content-parts
  "A §1B part list in any of its in-memory shapes: [parts] or nil."
  [v]
  (when (and (sequential? v) (seq v))
    (let [ps (map (fn [e] (when (map? e) (part-from-map e))) v)]
      (when (every? some? ps) (vec ps)))))

(defn has-tool-result? [m]
  (boolean (some #(= "tool_result" (:type %)) (maps-of (:content m)))))

(defn- user-parts! [st content]
  (if (string? content)
    [{:type "text" :text content}]
    (if-let [cps (content-parts content)]
      (mapv #(store-part! st %) cps)
      (let [out (vec (keep (fn [b] (when (string? (:text b)) {:type "text" :text (:text b)})) (maps-of content)))]
        (if (empty? out) [{:type "text" :text (str content)}] out)))))

(defn- result-parts! [st content parts]
  (let [out (cond
              (string? content) [{:type "text" :text content}]
              :else (if-let [cps (content-parts content)]
                      (mapv #(store-part! st %) cps)
                      (vec (keep (fn [b] (when (string? (:text b)) {:type "text" :text (:text b)})) (maps-of content)))))
        out (into out (when-let [cps (content-parts parts)] (map #(store-part! st %) cps)))]
    (if (empty? out) [{:type "text" :text ""}] out)))

(defn- assistant-item [m]
  (let [c (:content m)
        base-parts (cond
                     (string? c) (if (not= "" c) [{:type "text" :text c}] [])
                     :else (vec (keep (fn [b] (when (and (= "text" (:type b)) (string? (:text b)) (not= "" (:text b)))
                                                {:type "text" :text (:text b)}))
                                      (maps-of c))))
        blocks (when-not (string? c)
                 (vec (keep (fn [b] (when (= "tool_use" (:type b))
                                      {:id (str (:id b)) :name (str (:name b))
                                       :args (if (map? (:input b)) (:input b) {})}))
                            (maps-of c))))
        calls (vec (for [tc (maps-of (:tool_calls m))
                         :let [f (:function tc) a (:arguments f)]]
                     {:id (str (:id tc)) :name (str (:name f))
                      :args (cond
                              (string? a) (if (str/blank? a)
                                            {}
                                            (let [v (try {:ok (json/read-str a {:key-fn keyword})} (catch Throwable _ nil))]
                                              (if (and v (map? (:ok v))) (:ok v) {:_raw a})))
                              (map? a) a
                              :else {})}))]
    (cond-> {:role "assistant"}
      (seq base-parts) (assoc :parts base-parts)
      (seq (into (or blocks []) calls)) (assoc :calls (into (or blocks []) calls)))))

(defn from-wire!
  "The loop's canonical messages as items (storing attachments as blobs); also the user
  attachments stored (for the context block). [items attached]"
  [st msgs]
  (let [items (atom []) attached (atom [])]
    (doseq [m msgs :when (map? m)]
      (case (:role m)
        "system" nil
        "user"
        (if (has-tool-result? m)
          (let [texts (atom [])]
            (doseq [b (maps-of (:content m))]
              (case (:type b)
                "tool_result" (swap! items conj {:role "tool" :call (str (:tool_use_id b))
                                                 :parts (result-parts! st (:content b) (:parts b))})
                "text" (swap! texts conj {:type "text" :text (str (:text b))})
                nil))
            (when (seq @texts) (swap! items conj {:role "user" :parts @texts})))
          (let [parts (user-parts! st (:content m))]
            (doseq [p parts :when (present? (:blob p))] (swap! attached conj p))
            (swap! items conj {:role "user" :parts parts})))
        ("assistant" "model") (swap! items conj (assistant-item m))
        "tool" (swap! items conj {:role "tool" :call (str (:tool_call_id m)) :parts (result-parts! st (:content m) (:parts m))})
        nil))
    [@items @attached]))

;; ---------------------------------------------------------------------------
;; items -> request messages
;; ---------------------------------------------------------------------------

(defn- join-text [parts]
  (str/join "\n" (keep (fn [p] (when (= "text" (:type p)) (:text p))) parts)))

(defn- render-part
  "A transcript part as a §1B part the style can carry, or a text note naming its file."
  [st p]
  (cond
    (= "text" (:type p)) {:type "text" :text (or (:text p) "")}
    (present? (:blob p))
    (if-let [data (read-blob st (:blob p))]
      (let [cp (cond-> {:type (:type p) :data data}
                 (present? (:mimeType p)) (assoc :mimeType (:mimeType p))
                 (present? (:name p)) (assoc :name (:name p)))]
        (if (content/part-supported? (:style st) cp)
          cp
          {:type "text" :text (str "[" (:type p) " attached: blobs/" (:blob p) " " (:mimeType p) " " (or (:bytes p) 0) " bytes; open it from bash]")}))
      {:type "text" :text (str "[" (:type p) " missing: blobs/" (:blob p) "]")})
    (remote-url? (:url p))
    (let [cp (cond-> {:type (:type p) :url (:url p)}
               (present? (:mimeType p)) (assoc :mimeType (:mimeType p))
               (present? (:name p)) (assoc :name (:name p)))]
      (if (content/part-supported? (:style st) cp)
        cp
        {:type "text" :text (str "[" (:type p) " attached: " (:url p) "]")}))
    (present? (:url p)) {:type "text" :text "[image not attached: not loaded]"}
    :else {:type "text" :text ""}))

(defn- user-content [st parts]
  (if (and (= 1 (count parts)) (= "text" (:type (first parts))))
    (or (:text (first parts)) "")
    (if (empty? parts) "" (mapv #(render-part st %) parts))))

(defn- result-content [st parts]
  (let [rendered (map #(render-part st %) parts)]
    [(str/join "\n" (keep (fn [cp] (when (= "text" (:type cp)) (:text cp))) rendered))
     (vec (remove #(= "text" (:type %)) rendered))]))

(defn render
  "The request messages for the style from the transcript (the state lock is held)."
  [st]
  (let [items (g st :items) n (count items)
        anthropic? (= "anthropic" (:style st))
        sys (g st :sys)
        out (atom (if (and sys (not anthropic?)) [sys] []))
        names (atom {})]
    (loop [i 0]
      (when (< i n)
        (let [it (nth items i)]
          (case (:role it)
            "user" (do (swap! out conj {:role "user" :content (user-content st (:parts it))}) (recur (inc i)))
            "note" (let [j (loop [j i] (if (and (< (inc j) n) (= "note" (:role (nth items (inc j))))) (recur (inc j)) j))]
                     (swap! out conj {:role "user" :content (str/join "\n" (map #(or (:text (nth items %)) "") (range i (inc j))))})
                     (recur (inc j)))
            "assistant"
            (do
              (doseq [c (:calls it)] (swap! names assoc (:id c) (:name c)))
              (if anthropic?
                (let [t (join-text (:parts it))
                      blocks (vec (concat (when (not= "" t) [{:type "text" :text t}])
                                          (for [c (:calls it)] {:type "tool_use" :id (:id c) :name (:name c) :input (or (:args c) {})})))]
                  (when (seq blocks) (swap! out conj {:role "assistant" :content blocks})))
                (swap! out conj
                       (cond-> {:role "assistant" :content (join-text (:parts it))}
                         (seq (:calls it))
                         (assoc :tool_calls (vec (for [c (:calls it)]
                                                   {:id (:id c) :type "function"
                                                    :function {:name (:name c) :arguments (base/go-json (or (:args c) {}))}}))))))
              (recur (inc i)))
            "tool"
            (if anthropic?
              (let [j (loop [j i] (if (and (< (inc j) n) (= "tool" (:role (nth items (inc j))))) (recur (inc j)) j))
                    blocks (vec (for [k (range i (inc j))
                                      :let [t (nth items k) [txt atts] (result-content st (:parts t))]]
                                  (cond-> {:type "tool_result" :tool_use_id (:call t) :content txt}
                                    (seq atts) (assoc :parts atts))))]
                (swap! out conj {:role "user" :content blocks})
                (recur (inc j)))
              (let [[txt atts] (result-content st (:parts it))]
                (swap! out conj (cond-> {:role "tool" :tool_call_id (:call it) :content txt}
                                  (seq atts) (assoc :parts atts :name (get @names (:call it)))))
                (recur (inc i))))
            (recur (inc i))))))
    @out))

;; ---------------------------------------------------------------------------
;; appending, syncing
;; ---------------------------------------------------------------------------

(defn append-item!
  "Add it with a fresh id (unless it has one); recorded for a rollback."
  [st it]
  (let [it (if (str/blank? (str (:id it)))
             (do (meta! st update :next-id inc)
                 (assoc it :id (str "i" (:next-id (g st :meta)))))
             it)]
    (u! st :items conj it)
    (when (g st :accepted) (u! st :since conj it))
    (s! st :dirty true)))

(defn note! [st t] (append-item! st {:role "note" :text t}))

(defn- system? [m] (and (map? m) (= "system" (:role m))))

(defn- keep-context-block [items] (vec (filter #(= "c0" (:id %)) items)))

(defn- trailing-turn [msgs]
  (loop [i (dec (count msgs))]
    (if (neg? i)
      msgs
      (let [m (nth msgs i)]
        (if (and (map? m) (or (contains? #{"assistant" "tool" "model"} (:role m)) (has-tool-result? m)))
          (subvec (vec msgs) (inc i))
          (recur (dec i)))))))

(defn- new-messages!
  "The loop messages not yet in the transcript."
  [st msgs]
  (let [msgs (vec msgs)
        m    (g st :meta)
        seen (:host-seen m)
        fresh (g st :fresh)
        has-items (seq (g st :items))
        out (cond
              (and fresh has-items (<= (count msgs) seen))
              (do (s! st :items (keep-context-block (g st :items))) msgs)

              (and fresh has-items)
              (if (and (pos? seen) (> (count msgs) seen) (not (system? (nth msgs seen))))
                (subvec msgs seen)
                (trailing-turn msgs))

              (>= (count msgs) seen) (subvec msgs seen)

              :else (do (s! st :items (keep-context-block (g st :items))) msgs))]
    (s! st :fresh false)
    (meta! st assoc :host-seen (count msgs))
    out))

(defn- fire-edit! [st ev]
  (when-let [f (:on-transcript-edit (opts st))]
    (try (f ev) (catch Throwable _ nil))))

(defn- check-edit!
  "Compare transcript.json with what the harness last wrote and adopt a valid edit (nil when
  there is none or it was refused)."
  [st when*]
  (let [txt (read-text (transcript-path st))
        last-text (g st :last-text)]
    (if (or (nil? txt) (nil? last-text) (= txt last-text) (= txt (g st :refused)))
      nil
      (let [r (parse-transcript txt)
            before (count (g st :items))
            ev {:when when* :items-before before :bytes-before (g st :size) :bytes-after (text/utf8-length txt)}]
        (if (:reason r)
          (do (s! st :refused txt)
              (note! st (str/replace note-refused "%s" (:reason r)))
              (fire-edit! st (assoc ev :turn (:calls (g st :meta)) :result "refused" :reason (:reason r)
                                    :items-after (or (:items-after r) 0)))
              nil)
          (let [items (load-input-parts! st (:items r))
                items (mapv (fn [it] (if (= "" (:id it))
                                       (do (meta! st update :next-id inc)
                                           (assoc it :id (str "i" (:next-id (g st :meta)))))
                                       it))
                            items)]
            (s! st :items items)
            (s! st :last-text txt)
            (s! st :size (text/utf8-length txt))
            (s! st :edit-in-flight true)
            (s! st :dirty true)
            (assoc ev :result "adopted" :items-after (count items))))))))

(defn context-block-for
  "The first-message context block for this state."
  [st attached]
  (let [ad (:ad st)
        e ((:env-fn ad))
        info (g st :info)]
    (base/context-block (assoc e :skills (:skills info) :bridged (:bridged info) :servers (:servers info))
                        (:dir st) attached)))

(defn sync!
  "Bring the transcript up to date at a turn boundary: adopt (or refuse) a model edit of
  the file, append the messages the loop added since the last sync, then the notes, and
  write the file. The state lock is held."
  [st msgs when*]
  (let [adopt (check-edit! st when*)
        before (count (g st :items))
        fresh (new-messages! st msgs)
        [new-items attached] (from-wire! st fresh)]
    (when (and (empty? (g st :items)) (nil? adopt))
      (let [block (context-block-for st attached)]
        (when (not= "" block)
          (s! st :items [{:id "c0" :role "user" :parts [{:type "text" :text block}]}])
          (s! st :dirty true))))
    (doseq [it new-items] (append-item! st it))
    (when adopt
      (let [t (- (count (g st :items)) before)]
        (note! st (str "[harness] loaded your edited transcript.json (" (:items-before adopt) " -> " (:items-after adopt) " items"
                       (when (pos? t) (str "; the " t " items of the current turn were appended after them")) ")."))))
    (when-let [p (g st :pending)]
      (when (and (not (:no-meter (opts st))) (not= "" (or (:line p) "")))
        (note! st (:line p)))
      (s! st :pending nil))
    (when (g st :dirty) (save! st))
    (when adopt
      (fire-edit! st (assoc adopt :turn (:calls (g st :meta)))))))

;; ---------------------------------------------------------------------------
;; the system message of a resumed conversation
;; ---------------------------------------------------------------------------

(defn current-system
  "A stored system message names the transcript path an earlier run filled in (often a
  private directory removed since), so the core text inside it is pointed at this run's file."
  [st sys]
  (if-not (and (map? sys) (string? (:content sys)))
    sys
    (let [o (opts st)
          path (let [p (:transcript-path-in-shell o)] (if (str/blank? (str p)) (transcript-path st) p))
          fixed (base/rerender-path (:content sys) (base/core-text o) path)]
      (if (= fixed (:content sys)) sys (assoc sys :content fixed)))))

;; ---------------------------------------------------------------------------
;; the meter
;; ---------------------------------------------------------------------------

(defn meter-line [st ctx-tokens]
  (let [m (g st :meta) o (opts st)
        w (long (or (:context-window o) 0))
        elapsed (- ((:now (:ad st))) (:start st))]
    (str "[harness] turn " (:calls m) " | context " (base/thousands ctx-tokens)
         (when (pos? w) (str " / " (base/thousands w)))
         " tokens | total in " (base/thousands (:in m)) " (cached " (base/thousands (:cached m)) ") out " (base/thousands (:out m))
         (when (:cost-known m) (str " | $" (base/fmt-fixed (:cost m) 2)))
         " | " (base/fmt-fixed (base/minutes-of-ms elapsed) 1) " min elapsed")))

(defn observe!
  "Record one model call: the meter's numbers, and that the request was accepted (the
  transcript it carried becomes the rollback point). u: this call's usage
  {:prompt-tokens :completion-tokens :cache-read-tokens :cache-write-tokens}."
  [st model u]
  (with-lock st
   (fn []
    (meta! st update :calls inc)
    (s! st :last-accepted (g st :last-sent))
    (s! st :since [])
    (s! st :accepted true)
    (s! st :edit-in-flight false)
    (s! st :dirty true)
    (let [n (fn [k] (long (or (get u k) 0)))
          p (n :prompt-tokens) c (n :completion-tokens) cr (n :cache-read-tokens) cw (n :cache-write-tokens)]
      (when (pos? (+ p c cr cw))
        (let [o (opts st)
              ctx-tokens (+ p cw (if (= "anthropic" (:style st)) cr 0))
              mu {:model model :context-tokens ctx-tokens :prompt-tokens p :completion-tokens c
                  :cache-read-tokens cr :cache-write-tokens cw
                  :cache-hit-share (if (pos? ctx-tokens) (/ (double cr) (double ctx-tokens)) 0.0)
                  :turn (:calls (g st :meta))}]
          (meta! st (fn [m] (-> m (update :in + ctx-tokens) (update :cached + cr) (update :out + c))))
          (let [cost (or (:cost o) (get-in o [:meter :cost]))]
            (if (nil? cost)
              (meta! st assoc :cost-known false)
              (let [usd (try (cost mu) (catch Throwable _ nil))]
                (if (and (number? usd) (:cost-known (g st :meta)))
                  (meta! st update :cost + (double usd))
                  (meta! st assoc :cost-known false)))))
          (let [mu (if (:no-meter o) mu (assoc mu :line (meter-line st ctx-tokens)))]
            (s! st :pending mu)
            (when-let [f (:on-meter o)] (try (f mu) (catch Throwable _ nil))))))))))

(defn- mentions-messages? [body]
  (let [b (str/lower-case (str body))] (or (str/includes? b "message") (str/includes? b "input"))))

(defn on-rejected!
  "Restore the last transcript the provider accepted when it refused a request that carried
  an adopted edit; the retry sends it. Returns {:send [...]} or nil."
  [st {:keys [status body]}]
  (with-lock st
   (fn []
    (when (and (g st :edit-in-flight) (g st :accepted)
               (or (= 400 status) (and (= 422 status) (mentions-messages? body))))
      (let [before (count (g st :items)) bytes-before (g st :size)
            restored (into (vec (g st :last-accepted)) (g st :since))]
        (s! st :items restored)
        (s! st :edit-in-flight false)
        (note! st note-rollback)
        (save! st)
        (fire-edit! st {:turn (:calls (g st :meta)) :when "rejected" :items-before before :items-after (count (g st :items))
                        :bytes-before bytes-before :bytes-after (g st :size) :result "rolled back"})
        (let [send (render st)]
          (s! st :last-sent (g st :items))
          {:send send}))))))

;; ---------------------------------------------------------------------------
;; outputs/
;; ---------------------------------------------------------------------------

(defn alloc-output!
  "The path outputs/t<TTT>_c<K>.txt for the next bash call of this turn (its directory made),
  or nil when it cannot be made."
  [st]
  (let [k (with-lock st
            (fn []
              (let [turn (:calls (g st :meta))]
                (when (not= (g st :bash-turn) turn) (s! st :bash-turn turn) (s! st :bash-k 0))
                (u! st :bash-k inc)
                [turn (g st :bash-k)])))
        dir (try (ensure-dir! (str (:dir st) "/outputs")) (catch Throwable _ nil))]
    (when dir
      (let [pad (fn [n w] (let [s (str n)] (str (apply str (repeat (max 0 (- w (count s))) "0")) s)))]
        (str dir "/t" (pad (first k) 3) "_c" (second k) ".txt")))))

(defn save-output!
  "Keep one output under outputs/; its path, or nil when it could not be written."
  [st out]
  (when-let [p (alloc-output! st)]
    (try (write-file! p out) p (catch Throwable _ nil))))

;; ---------------------------------------------------------------------------
;; the three turn-boundary entry points (the adapter's hooks call these)
;; ---------------------------------------------------------------------------

(defn before-call!
  "Before a model call: sync, then render the request messages. history-apply (nil or a fn
  of messages -> messages) is the history tool's prune applied to what is sent. Returns the messages to send."
  [st msgs history-apply]
  (with-lock st
    (fn []
      (s! st :sys (when (and (seq msgs) (system? (first msgs))) (current-system st (first msgs))))
      (sync! st msgs "before-call")
      (let [send (render st)]
        (s! st :last-sent (g st :items))
        (if history-apply (history-apply send) send)))))

(defn after-round!
  "At a round boundary (the tool results are in): sync."
  [st msgs]
  (with-lock st (fn [] (sync! st msgs "after-round"))))

(defn flush!
  "The run is over: write the transcript when something is unsaved."
  [st]
  (with-lock st (fn [] (when (g st :dirty) (save! st)))))
