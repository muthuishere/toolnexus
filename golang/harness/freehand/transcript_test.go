package freehand_test

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

// fhRun runs steps over a freehand-attached in-process client and returns the
// script (every request) and the result.
func fhRun(t *testing.T, o freehand.Options, tk *tn.Toolkit, steps ...tn.InProcessResponse) (*script, tn.RunResult, *tn.Client) {
	t.Helper()
	s := &script{steps: steps}
	c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, SystemPrompt: "HOST"})
	o.AcknowledgeTrusted = true
	fc, err := freehand.Attach(c, o)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { fc.Close() })
	if tk == nil {
		tk = emptyToolkit(t)
	}
	res, err := fc.Run(context.Background(), "go", tk)
	if err != nil {
		t.Fatalf("run: %v", err)
	}
	return s, res, fc
}

func msgsJSON(req tn.InProcessRequest) string {
	b, _ := json.Marshal(req.Messages)
	return string(b)
}

func readTranscript(t *testing.T, dir string) []freehand.Item {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(dir, "transcript.json"))
	if err != nil {
		t.Fatal(err)
	}
	var tf struct{ Items []freehand.Item }
	if err := json.Unmarshal(b, &tf); err != nil {
		t.Fatal(err)
	}
	return tf.Items
}

func TestTranscript_OneToolPromptAndContextBlock(t *testing.T) {
	dir := t.TempDir()
	tk := examplesKit(t, newProbe())
	tk.Register(tn.RelayTool("ask_host", "the host answers", tn.JSONSchema{"type": "object"}))
	s, res, _ := fhRun(t, freehand.Options{StateDir: dir}, tk, callBash("c1", "echo hi"), say("done"))
	if res.Text != "done" {
		t.Fatalf("text %q", res.Text)
	}
	for i, r := range s.reqs {
		if got := strings.Join(toolNames(r), ","); got != "bash,ask_host" {
			t.Fatalf("req %d tools = %s", i, got)
		}
	}
	want := "HOST\n\n" + strings.ReplaceAll(freehand.SystemPrompt, freehand.TranscriptPlaceholder, filepath.Join(dir, "transcript.json"))
	if got := systemOf(s.reqs[0]); got != want {
		t.Fatalf("system:\n%q\nwant\n%q", got, want)
	}
	first, _ := s.reqs[0].Messages[1].(map[string]any)
	block, _ := first["content"].(string)
	if !strings.HasPrefix(block, "Environment: cwd ") || !strings.Contains(block, freehand.SkillsHeader+"\n- hello-world: ") ||
		!strings.Contains(block, "/hello-world/SKILL.md)") || !strings.Contains(block, "7 more tools are reachable from bash") {
		t.Fatalf("context block:\n%s", block)
	}
	if u, _ := s.reqs[0].Messages[2].(map[string]any); u["content"] != "go" {
		t.Fatalf("user message = %v", s.reqs[0].Messages[2])
	}
	out := rawToolMsg(s.reqs[1], "c1")
	if !strings.HasPrefix(out, "hi\n\n[exit 0, ") || !strings.HasSuffix(out, "s]") {
		t.Fatalf("bash result %q", out)
	}
	if b, err := os.ReadFile(filepath.Join(dir, "outputs", "t001_c1.txt")); err != nil || string(b) != "hi\n" {
		t.Fatalf("output file %q %v", b, err)
	}
	items := readTranscript(t, dir)
	roles := []string{}
	for _, it := range items {
		roles = append(roles, it.Role)
	}
	if got := strings.Join(roles, ","); got != "user,user,assistant,tool,assistant" {
		t.Fatalf("transcript roles %s", got)
	}
	// the host's record (RunResult.Messages) has no context block
	if strings.Contains(fmt.Sprint(res.Messages), "Environment: cwd") {
		t.Fatal("context block leaked into the host's messages")
	}
}

func TestTranscript_ModelEditIsAdoptedAndRefused(t *testing.T) {
	dir := t.TempDir()
	tf := filepath.Join(dir, "transcript.json")
	// turn 1 prints a big marker; turn 2 rewrites the file without that result
	// (keeps items 0..1 = context block and the user message); turn 3 breaks it.
	prune := "python3 -c 'import json,sys; p=sys.argv[1]; d=json.load(open(p)); d[\"items\"]=d[\"items\"][:2]; json.dump(d,open(p,\"w\"))' " + tf
	var edits []freehand.TranscriptEdit
	s, _, _ := fhRun(t, freehand.Options{StateDir: dir, OnTranscriptEdit: func(e freehand.TranscriptEdit) { edits = append(edits, e) }}, nil,
		callBash("c1", "echo BIGMARKER"), callBash("c2", prune), callBash("c3", "echo '{\"items\": [' > "+tf), say("done"))
	if !strings.Contains(msgsJSON(s.reqs[1]), "BIGMARKER") {
		t.Fatal("turn 2 should still carry the marker")
	}
	r3 := msgsJSON(s.reqs[2])
	if strings.Contains(r3, "BIGMARKER") {
		t.Fatalf("the pruned result is still sent:\n%s", r3)
	}
	if !strings.Contains(r3, "[harness] loaded your edited transcript.json (") || !strings.Contains(r3, "items of the current turn were appended after them") {
		t.Fatalf("no adoption note:\n%s", r3)
	}
	r4 := msgsJSON(s.reqs[3])
	if !strings.Contains(r4, "[harness] transcript.json was edited but could not be loaded (not valid JSON") {
		t.Fatalf("no refusal note:\n%s", r4)
	}
	if len(edits) != 2 || edits[0].Result != "adopted" || edits[1].Result != "refused" {
		t.Fatalf("edits = %+v", edits)
	}
}

func TestTranscript_MeterLine(t *testing.T) {
	dir := t.TempDir()
	s := &script{steps: []tn.InProcessResponse{callBash("c1", "true"), say("done")}, usage: &tn.InProcessUsage{PromptTokens: 1234, CompletionTokens: 56}}
	c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen})
	var meters []freehand.MeterUsage
	fc, err := freehand.Attach(c, freehand.Options{AcknowledgeTrusted: true, StateDir: dir, ContextWindow: 200000, OnMeter: func(u freehand.MeterUsage) { meters = append(meters, u) }})
	if err != nil {
		t.Fatal(err)
	}
	defer fc.Close()
	if _, err := fc.Run(context.Background(), "go", emptyToolkit(t)); err != nil {
		t.Fatal(err)
	}
	r := msgsJSON(s.reqs[1])
	if !strings.Contains(r, "[harness] turn 1 | context 1,234 / 200,000 tokens | total in 1,234 (cached 0) out 56 | ") || strings.Contains(r, "$") {
		t.Fatalf("meter line:\n%s", r)
	}
	if len(meters) != 2 || meters[1].Turn != 2 {
		t.Fatalf("meters %+v", meters)
	}
	items := readTranscript(t, dir)
	if last := items[len(items)-1]; last.Role != "note" || !strings.HasPrefix(last.Text, "[harness] turn 2 |") {
		t.Fatalf("last item %+v", last)
	}
}

func TestTranscript_OutputCapAndTimeout(t *testing.T) {
	dir := t.TempDir()
	s, _, _ := fhRun(t, freehand.Options{StateDir: dir, ToolOutputMaxChars: 100}, nil,
		callBash("c1", "head -c 1000 /dev/zero | tr '\\0' x"),
		tn.InProcessResponse{ToolCalls: []tn.InProcessToolCall{{ID: "c2", Name: "bash", Arguments: map[string]any{"command": "sleep 5", "timeout_s": 1}}}},
		say("done"))
	out := rawToolMsg(s.reqs[1], "c1")
	full := filepath.Join(dir, "outputs", "t001_c1.txt")
	want := strings.Repeat("x", 50) + "\n…[900 chars truncated; full output: " + full + "]…\n" + strings.Repeat("x", 50) + "\n[exit 0, "
	if !strings.HasPrefix(out, want) {
		t.Fatalf("capped:\n%q\nwant prefix\n%q", out, want)
	}
	if b, _ := os.ReadFile(full); len(b) != 1000 {
		t.Fatalf("full output %d bytes", len(b))
	}
	if got := rawToolMsg(s.reqs[2], "c2"); got != "[killed after 1s timeout]" {
		t.Fatalf("timeout result %q", got)
	}
}

func TestTranscript_KeepHistoryTool(t *testing.T) {
	s, _, _ := fhRun(t, freehand.Options{KeepHistoryTool: true}, nil, say("done"))
	if got := strings.Join(toolNames(s.reqs[0]), ","); got != "bash,history" {
		t.Fatalf("tools %s", got)
	}
	if !strings.Contains(systemOf(s.reqs[0]), freehand.HistorySentence) {
		t.Fatal("history sentence missing")
	}
}

func TestTranscript_ResumedConversationAndUneditedStore(t *testing.T) {
	dir := t.TempDir()
	s := &script{steps: []tn.InProcessResponse{callBash("c1", "echo one"), say("first"), say("second")}}
	c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen})
	fc, err := freehand.Attach(c, freehand.Options{AcknowledgeTrusted: true, StateDir: dir})
	if err != nil {
		t.Fatal(err)
	}
	defer fc.Close()
	tk := emptyToolkit(t)
	if _, err := fc.Ask(context.Background(), "q1", tk, "conv-1"); err != nil {
		t.Fatal(err)
	}
	if _, err := fc.Ask(context.Background(), "q2", tk, "conv-1"); err != nil {
		t.Fatal(err)
	}
	items := readTranscript(t, filepath.Join(dir, "conv-1"))
	var texts []string
	for _, it := range items {
		texts = append(texts, it.Role+":"+strings.SplitN(joinParts(it), "\n", 2)[0])
	}
	got := strings.Join(texts, " | ")
	for _, w := range []string{"user:q1", "assistant:first", "user:q2", "assistant:second"} {
		if !strings.Contains(got, w) {
			t.Fatalf("transcript %s lacks %s", got, w)
		}
	}
	if strings.Count(got, "user:Environment") != 1 {
		t.Fatalf("context block count: %s", got)
	}
	last := msgsJSON(s.reqs[len(s.reqs)-1])
	if !strings.Contains(last, "q1") || !strings.Contains(last, "first") {
		t.Fatalf("resumed request lacks history: %s", last)
	}
}

func joinParts(it freehand.Item) string {
	if it.Role == "note" {
		return it.Text
	}
	var s []string
	for _, p := range it.Parts {
		s = append(s, p.Text)
	}
	return strings.Join(s, "\n")
}
