package freehand_test

import (
	"context"
	"encoding/json"
	"os"
	"regexp"
	"strings"
	"testing"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

var transcriptPathRe = regexp.MustCompile(`(/\S+/transcript\.json)`)

// A host with a conversation store and no StateDir resumes in a new process: the
// stored system message names the first run's private transcript path (removed
// on Close). The system message sent must name this run's transcript.json.
func TestResumeWithoutStateDirPointsAtCurrentTranscript(t *testing.T) {
	store := tn.NewInMemoryConversationStore()
	tk := emptyToolkit(t)
	var paths []string
	var existed []bool
	gen := func(steps ...tn.InProcessResponse) *script { return &script{steps: steps} }
	for i := 0; i < 2; i++ {
		s := gen(say("ok"))
		inner := s.gen
		probe := func(req tn.InProcessRequest) (tn.InProcessResponse, error) {
			p := transcriptPathRe.FindString(systemOf(req))
			paths = append(paths, p)
			_, err := os.Stat(p)
			existed = append(existed, err == nil)
			return inner(req)
		}
		c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: probe, SystemPrompt: "HOST", Store: store})
		fc, err := freehand.Attach(c, freehand.Options{AcknowledgeTrusted: true})
		if err != nil {
			t.Fatal(err)
		}
		if _, err := fc.Ask(context.Background(), "turn", tk, "conv-1"); err != nil {
			t.Fatal(err)
		}
		fc.Close() // the private state directory goes with the "process"
	}
	if len(paths) != 2 || paths[0] == "" || paths[1] == "" {
		t.Fatalf("paths %v", paths)
	}
	if paths[0] == paths[1] {
		t.Fatalf("the resumed run must name its own transcript, got the old one: %s", paths[1])
	}
	if !existed[1] {
		t.Fatalf("the resumed run names a transcript that does not exist: %s", paths[1])
	}
}

// With a StateDir, a host that rewinds its history (drops turns) between runs
// gets a transcript rebuilt from its history, not the file's stale turns.
func TestResumeAfterHostRewindRebuildsTranscript(t *testing.T) {
	store := tn.NewInMemoryConversationStore()
	dir := t.TempDir()
	tk := emptyToolkit(t)
	ask := func(prompt, reply string) *script {
		s := &script{steps: []tn.InProcessResponse{say(reply)}}
		c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, SystemPrompt: "HOST", Store: store})
		fc, err := freehand.Attach(c, freehand.Options{AcknowledgeTrusted: true, StateDir: dir})
		if err != nil {
			t.Fatal(err)
		}
		defer fc.Close()
		if _, err := fc.Ask(context.Background(), prompt, tk, "conv-r"); err != nil {
			t.Fatal(err)
		}
		return s
	}
	ask("FIRST-QUESTION", "first answer")
	ask("SECOND-QUESTION", "second answer")
	msgs, _ := store.Get("conv-r")
	// rewind: drop the second exchange (its user turn and the answer)
	cut := -1
	for i, m := range msgs {
		if mm, _ := m.(map[string]any); mm != nil && strings.Contains(textOf(mm["content"]), "SECOND-QUESTION") {
			cut = i
		}
	}
	if cut < 0 {
		t.Fatalf("second question not stored: %v", msgs)
	}
	if err := store.Save("conv-r", msgs[:cut]); err != nil {
		t.Fatal(err)
	}
	s := ask("THIRD-QUESTION", "third answer")
	sent := msgsJSON(s.reqs[0])
	if strings.Contains(sent, "SECOND-QUESTION") || strings.Contains(sent, "second answer") {
		t.Fatalf("a rewound turn must not come back from transcript.json: %s", sent)
	}
	if !strings.Contains(sent, "FIRST-QUESTION") || !strings.Contains(sent, "THIRD-QUESTION") {
		t.Fatalf("the kept history and the new turn must be sent: %s", sent)
	}
}

func textOf(c any) string {
	switch v := c.(type) {
	case string:
		return v
	default:
		b, _ := json.Marshal(v)
		return string(b)
	}
}
