package freehand_test

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"testing"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

// pngBytes is enough of a PNG for the magic-byte check.
var pngBytes = []byte("\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDRfake-png-body")

// SPEC §8D attachments: on a style with no audio block (anthropic) the image is
// sent as an image block, the audio becomes the "[audio attached: …]" line, and
// both are stored once as blobs: transcript.json never holds base64.
func TestAttachments_ImageSentAudioPlaceholderOnAnthropic(t *testing.T) {
	var mu sync.Mutex
	var bodies []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		mu.Lock()
		bodies = append(bodies, string(b))
		mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, `{"id":"m1","type":"message","role":"assistant","content":[{"type":"text","text":"seen"}],"stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":2}}`)
	}))
	defer srv.Close()
	dir := t.TempDir()
	host := tn.CreateClient(tn.ClientOptions{BaseURL: srv.URL, Style: tn.StyleAnthropic, Model: "m", APIKey: "YOUR_KEY_HERE", MaxTurns: 4})
	c, err := freehand.Attach(host, freehand.Options{AcknowledgeTrusted: true, StateDir: dir})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	wav := []byte("RIFF\x24\x00\x00\x00WAVEfmt fake-wav")
	parts := []tn.ContentPart{
		{Type: tn.PartText, Text: "what is in these?"},
		{Type: tn.PartImage, MimeType: "image/png", Data: base64.StdEncoding.EncodeToString(pngBytes)},
		{Type: tn.PartAudio, MimeType: "audio/wav", Data: base64.StdEncoding.EncodeToString(wav)},
	}
	res, err := c.RunParts(context.Background(), parts, emptyToolkit(t))
	if err != nil || res.Text != "seen" {
		t.Fatalf("run: %v %+v", err, res)
	}
	if len(bodies) != 1 {
		t.Fatalf("want 1 request, got %d", len(bodies))
	}
	req := bodies[0]
	if !strings.Contains(req, `"type":"image"`) || !strings.Contains(req, base64.StdEncoding.EncodeToString(pngBytes)) {
		t.Fatalf("image block missing:\n%s", req)
	}
	if !regexp.MustCompile(`\[audio attached: blobs/[0-9a-f]{64}\.wav audio/wav \d+ bytes; open it from bash\]`).MatchString(req) {
		t.Fatalf("audio placeholder missing:\n%s", req)
	}
	raw, _ := os.ReadFile(filepath.Join(dir, "transcript.json"))
	if strings.Contains(string(raw), base64.StdEncoding.EncodeToString(pngBytes)) || strings.Contains(string(raw), base64.StdEncoding.EncodeToString(wav)) {
		t.Fatal("transcript.json must hold blob references, not base64")
	}
	blobs, _ := os.ReadDir(filepath.Join(dir, "blobs"))
	if len(blobs) != 2 {
		t.Fatalf("want 2 blobs, got %d", len(blobs))
	}
}

// SPEC §8D: the model adds an image by path in transcript.json; a real image is
// stored and sent, a text file named .png becomes "[image not attached: not an image]".
func TestAttachments_ModelAddsImageByPath(t *testing.T) {
	work, dir := t.TempDir(), t.TempDir()
	if err := os.WriteFile(filepath.Join(work, "shot.png"), pngBytes, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(work, "fake.png"), []byte("just text"), 0o644); err != nil {
		t.Fatal(err)
	}
	tf := filepath.Join(dir, "transcript.json")
	add := "python3 -c 'import json,sys; p=sys.argv[1]; d=json.load(open(p)); " +
		"u=[i for i in d[\"items\"] if i[\"role\"]==\"user\"][-1]; " +
		"u[\"parts\"]+= [{\"type\":\"image\",\"url\":\"file://" + filepath.Join(work, "shot.png") + "\"},{\"type\":\"image\",\"url\":\"fake.png\"}]; " +
		"json.dump(d,open(p,\"w\"))' " + tf
	s, _, _ := fhRun(t, freehand.Options{StateDir: dir, Dir: work}, nil, callBash("c1", add), say("done"))
	r2 := msgsJSON(s.reqs[1])
	if !strings.Contains(r2, base64.StdEncoding.EncodeToString(pngBytes)) {
		t.Fatalf("the added image is not sent:\n%s", r2)
	}
	if !strings.Contains(r2, "[image not attached: not an image]") {
		t.Fatalf("fake.png must be refused:\n%s", r2)
	}
	items := readTranscript(t, dir)
	var stored bool
	for _, it := range items {
		for _, p := range it.Parts {
			if p.Type == "image" && p.Blob != "" && p.URL == "" {
				stored = true
			}
		}
	}
	if !stored {
		t.Fatal("the added image must be stored as a blob in transcript.json")
	}
}

// tn-tool list PREFIX filters; a bad prefix is a usage error.
func TestTnToolListPrefix(t *testing.T) {
	tk := examplesKit(t, newProbe())
	outs, _ := runBash(t, nil, tk, nil, `tn-tool list files_`, `tn-tool list 'a b' 2>&1; echo "rc=$?"`, `tn-tool list zzz_; echo "rc=$?"`)
	lines := strings.Split(strings.TrimSpace(outs[0]), "\n")
	if len(lines) < 2 {
		t.Fatalf("list files_: %q", outs[0])
	}
	for _, l := range lines {
		if !strings.HasPrefix(l, "files_") {
			t.Fatalf("list files_ returned %q", l)
		}
	}
	if !strings.HasSuffix(outs[1], "rc=2\n") {
		t.Fatalf("bad prefix: %q", outs[1])
	}
	if outs[2] != "rc=0\n" {
		t.Fatalf("no match: %q", outs[2])
	}
}

// ExcludeEnv drops matching variables from bash's environment.
func TestExcludeEnvDropsMatchingVariables(t *testing.T) {
	t.Setenv("TN_FH_TEST_SECRET_TOKEN", "x")
	run := func(o freehand.Options) string {
		s, _, _ := fhRun(t, o, nil, callBash("c1", `echo "${TN_FH_TEST_SECRET_TOKEN:-unset}"`), say("done"))
		return toolMsg(s.reqs[1], "c1")
	}
	if got := run(freehand.Options{}); got != "x\n" {
		t.Fatalf("without ExcludeEnv: %q", got)
	}
	if got := run(freehand.Options{ExcludeEnv: []string{"TN_FH_TEST_SECRET_*"}}); got != "unset\n" {
		t.Fatalf("with ExcludeEnv: %q", got)
	}
}

// Two runs at once on one adapter with one StateDir do not share a transcript:
// the second gets its own subdirectory.
func TestConcurrentRunsGetSeparateStateDirs(t *testing.T) {
	dir := t.TempDir()
	a := newHarness(t, freehand.Options{StateDir: dir})
	defer a.Close()
	pathRe := regexp.MustCompile(`Your context is the file (\S+transcript\.json),`)
	var wg sync.WaitGroup
	paths := make([]string, 2)
	for i := range paths {
		wg.Add(1)
		go func() {
			defer wg.Done()
			s := &script{steps: []tn.InProcessResponse{callBash("c1", "sleep 0.4; echo hi"), say("done")}}
			c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen}).WithHarness(a)
			if _, err := c.Run(context.Background(), "go", emptyToolkit(t)); err != nil {
				t.Error(err)
				return
			}
			if m := pathRe.FindStringSubmatch(msgsJSON(s.reqs[0])); m != nil {
				paths[i] = m[1]
			}
		}()
	}
	wg.Wait()
	if paths[0] == "" || paths[1] == "" || paths[0] == paths[1] {
		t.Fatalf("transcript paths %q", paths)
	}
	for _, p := range paths {
		if !strings.HasPrefix(p, dir) {
			t.Fatalf("%s is not under the StateDir %s", p, dir)
		}
		if _, err := os.Stat(p); err != nil {
			t.Fatal(err)
		}
	}
}

// SPEC §8D: a provider 400 right after the model's edit restores the last
// accepted transcript, adds the rollback note and retries once.
func TestTranscriptEditRolledBackOnProviderRejection(t *testing.T) {
	e := newEnv(t)
	dir := filepath.Join(e.work, "state")
	tf := filepath.Join(dir, "transcript.json")
	bad := "python3 -c 'import json,sys; p=sys.argv[1]; d=json.load(open(p)); d[\"items\"].append({\"id\":\"zz\",\"role\":\"note\",\"text\":\"BAD\"+\"EDIT\"}); json.dump(d,open(p,\"w\"))' " + tf
	l := newLLM(t, func(r *wreq) wstep {
		if r.nTool() == 0 {
			return do(bash("c1", bad))
		}
		return fsay("fin")
	})
	rejected := 0
	l.fail = func(r *wreq) (int, string) {
		if strings.Contains(string(r.Raw), "BADEDIT") {
			rejected++
			return 400, `{"error":{"message":"messages: invalid content"}}`
		}
		return 0, ""
	}
	var edits []freehand.TranscriptEdit
	c := attach(t, e, l.client(nil), freehand.Options{StateDir: dir, OnTranscriptEdit: func(ev freehand.TranscriptEdit) { edits = append(edits, ev) }})
	res := runTask(t, c, nil, "go")
	if res.Text != "fin" {
		t.Fatalf("status %q text %q", res.Status, res.Text)
	}
	if rejected != 1 {
		t.Fatalf("the edited transcript was sent %d times, want 1", rejected)
	}
	reqs := l.Reqs()
	last := string(reqs[len(reqs)-1].Raw)
	if strings.Contains(last, "BADEDIT") || !strings.Contains(last, "[harness] the provider rejected your edited transcript.json; restored the last accepted version.") {
		t.Fatalf("no rollback:\n%s", last)
	}
	if len(edits) != 2 || edits[0].Result != "adopted" || edits[1].Result != "rolled back" {
		t.Fatalf("edits = %+v", edits)
	}
	raw, _ := os.ReadFile(tf)
	if strings.Contains(string(raw), "BADEDIT") {
		t.Fatal("the rejected version must not stay on disk")
	}
	var tfile struct{ Items []json.RawMessage }
	if json.Unmarshal(raw, &tfile) != nil || len(tfile.Items) == 0 {
		t.Fatal("transcript.json must stay valid")
	}
}

// anthropicLLM is a scripted Anthropic Messages endpoint: replies[i] answers
// request i; it records every request body.
type anthropicLLM struct {
	mu      sync.Mutex
	bodies  []map[string]any
	replies []string
	srv     *httptest.Server
}

func newAnthropicLLM(t *testing.T, replies ...string) *anthropicLLM {
	a := &anthropicLLM{replies: replies}
	a.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		a.mu.Lock()
		i := len(a.bodies)
		a.bodies = append(a.bodies, body)
		a.mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		if i >= len(a.replies) {
			i = len(a.replies) - 1
		}
		_, _ = io.WriteString(w, a.replies[i])
	}))
	t.Cleanup(a.srv.Close)
	return a
}

// SPEC §8D on the anthropic style over several turns: the tool_result block
// directly follows its tool_use, and the meter note comes after the results.
func TestAnthropicMultiTurnToolUseAndMeter(t *testing.T) {
	a := newAnthropicLLM(t,
		`{"id":"m1","type":"message","role":"assistant","content":[{"type":"text","text":"running"},{"type":"tool_use","id":"tu1","name":"bash","input":{"command":"echo hi"}}],"stop_reason":"tool_use","usage":{"input_tokens":100,"output_tokens":5,"cache_read_input_tokens":40}}`,
		`{"id":"m2","type":"message","role":"assistant","content":[{"type":"text","text":"done"}],"stop_reason":"end_turn","usage":{"input_tokens":120,"output_tokens":3}}`)
	host := tn.CreateClient(tn.ClientOptions{BaseURL: a.srv.URL, Style: tn.StyleAnthropic, Model: "m", APIKey: "YOUR_KEY_HERE", MaxTurns: 4})
	c, err := freehand.Attach(host, freehand.Options{AcknowledgeTrusted: true, StateDir: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	res, err := c.Run(context.Background(), "go", emptyToolkit(t))
	if err != nil || res.Text != "done" {
		t.Fatalf("run: %v %+v", err, res)
	}
	if len(a.bodies) != 2 {
		t.Fatalf("want 2 requests, got %d", len(a.bodies))
	}
	if tools, _ := a.bodies[1]["tools"].([]any); len(tools) != 1 {
		t.Fatalf("anthropic tools = %v", a.bodies[1]["tools"])
	}
	msgs, _ := a.bodies[1]["messages"].([]any)
	raw, _ := json.Marshal(msgs)
	at := -1
	for i, m := range msgs {
		mm, _ := m.(map[string]any)
		if mm["role"] != "assistant" {
			continue
		}
		blocks, _ := mm["content"].([]any)
		for _, b := range blocks {
			if bb, _ := b.(map[string]any); bb["type"] == "tool_use" && bb["id"] == "tu1" {
				at = i
			}
		}
	}
	if at < 0 || at+1 >= len(msgs) {
		t.Fatalf("no tool_use tu1 followed by a message:\n%s", raw)
	}
	next, _ := msgs[at+1].(map[string]any)
	blocks, _ := next["content"].([]any)
	first, _ := blocks[0].(map[string]any)
	if next["role"] != "user" || first["type"] != "tool_result" || first["tool_use_id"] != "tu1" {
		t.Fatalf("tool_result must directly follow tool_use:\n%s", raw)
	}
	if !strings.Contains(string(raw), "hi\\n\\n[exit 0, ") {
		t.Fatalf("bash result missing:\n%s", raw)
	}
	// anthropic: context and "total in" = input + cache read + cache write ("cached"
	// is part of "in", as with openai's prompt_tokens)
	if !strings.Contains(string(raw), "[harness] turn 1 | context 140 tokens | total in 140 (cached 40) out 5") {
		t.Fatalf("meter note missing or wrong:\n%s", raw)
	}
	if strings.Index(string(raw), "tool_result") > strings.Index(string(raw), "[harness] turn 1") {
		t.Fatalf("the meter note must come after the tool results:\n%s", raw)
	}
}

// The rollback (Send + OnRejected) also works in the streaming loop.
func TestTranscriptEditRolledBackWhileStreaming(t *testing.T) {
	e := newEnv(t)
	dir := filepath.Join(e.work, "state")
	tf := filepath.Join(dir, "transcript.json")
	bad := "python3 -c 'import json,sys; p=sys.argv[1]; d=json.load(open(p)); d[\"items\"].append({\"id\":\"zz\",\"role\":\"note\",\"text\":\"BAD\"+\"EDIT\"}); json.dump(d,open(p,\"w\"))' " + tf
	l := newLLM(t, func(r *wreq) wstep {
		if r.nTool() == 0 {
			return do(bash("c1", bad))
		}
		return fsay("streamed fin")
	})
	rejected := 0
	l.fail = func(r *wreq) (int, string) {
		if strings.Contains(string(r.Raw), "BADEDIT") {
			rejected++
			return 400, `{"error":{"message":"messages: invalid content"}}`
		}
		return 0, ""
	}
	c := attach(t, e, l.client(nil), freehand.Options{StateDir: dir})
	ch, err := c.Stream(context.Background(), "go", nil)
	if err != nil {
		t.Fatal(err)
	}
	var done *tn.RunResult
	for ev := range ch {
		if ev.Type == "error" {
			t.Fatalf("stream error: %v", ev.Err)
		}
		if ev.Type == "done" {
			done = ev.Result
		}
	}
	if done == nil || done.Text != "streamed fin" || rejected != 1 {
		t.Fatalf("done %+v rejected %d", done, rejected)
	}
	reqs := l.Reqs()
	if last := string(reqs[len(reqs)-1].Raw); !reqs[len(reqs)-1].Stream || !strings.Contains(last, "restored the last accepted version") {
		t.Fatalf("no streamed rollback:\n%s", last)
	}
}

// A bridged tool's non-text parts are saved to blobs/ and announced.
func TestBridgedToolPartsSavedAsBlobs(t *testing.T) {
	dir := t.TempDir()
	tk := emptyToolkit(t)
	tk.Register(tn.Tool{Name: "snap", Source: tn.SourceCustom, Description: "Take a screenshot.",
		Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
			return tn.ToolResult{Output: "took it", Parts: []tn.ContentPart{{Type: tn.PartImage, MimeType: "image/png", Data: base64.StdEncoding.EncodeToString(pngBytes)}}}, nil
		}})
	s, _, _ := fhRun(t, freehand.Options{StateDir: dir}, tk, callBash("c1", "tn-tool call snap"), say("done"))
	out := toolMsg(s.reqs[1], "c1")
	m := regexp.MustCompile(`^took it\n\[image saved: (\S+) image/png (\d+) bytes; add it to transcript\.json to view it\]\n$`).FindStringSubmatch(out)
	if m == nil {
		t.Fatalf("bridged parts announcement: %q", out)
	}
	p := m[1]
	if !filepath.IsAbs(p) {
		p = filepath.Join(dir, p)
	}
	if b, err := os.ReadFile(p); err != nil || string(b) != string(pngBytes) {
		t.Fatalf("saved blob %s: %v", p, err)
	}
}

// Sequential runs on one adapter with a host StateDir and no conversation id
// both use the StateDir itself: the first run's end released it.
func TestSequentialRunsReuseHostStateDir(t *testing.T) {
	dir := t.TempDir()
	a := newHarness(t, freehand.Options{StateDir: dir})
	defer a.Close()
	pathRe := regexp.MustCompile(`Your context is the file (\S+transcript\.json),`)
	for i, prompt := range []string{"first task", "second task"} {
		s := &script{steps: []tn.InProcessResponse{callBash("c1", "echo hi"), say("done")}}
		c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen}).WithHarness(a)
		if _, err := c.Run(context.Background(), prompt, emptyToolkit(t)); err != nil {
			t.Fatal(err)
		}
		m := pathRe.FindStringSubmatch(msgsJSON(s.reqs[0]))
		if m == nil || m[1] != filepath.Join(dir, "transcript.json") {
			t.Fatalf("run %d transcript path %v, want %s", i+1, m, filepath.Join(dir, "transcript.json"))
		}
		if !strings.Contains(msgsJSON(s.reqs[0]), prompt) {
			t.Fatalf("run %d request lacks its prompt", i+1)
		}
	}
}
