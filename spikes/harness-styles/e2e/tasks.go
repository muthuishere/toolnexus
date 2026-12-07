package main

import (
	"encoding/json"
	"fmt"
	"math/rand"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
)

// A task builds a fresh fixture for a seed (same seed => same fixture across
// styles and models, so runs are paired) and checks the outcome deterministically.
type task struct {
	Name   string
	Prompt string
	Setup  func(dir string, seed int64) any
	Check  func(dir string, state any, text string) (bool, string)
}

func tasks() []task { return []task{taskErrors, taskRefactor, taskParallel} }

func digitsOnly(s string) string { return strings.ReplaceAll(strings.ReplaceAll(s, ",", ""), "_", "") }

// ---- task 1: ERROR count ----
var taskErrors = task{
	Name:   "errors",
	Prompt: "In the current directory there are several .log files. Count the lines containing the word ERROR in each file, write the result as JSON {\"<filename>\": <count>, ...} to summary.json in the current directory, and tell me which file has the most ERROR lines.",
	Setup: func(dir string, seed int64) any {
		r := rand.New(rand.NewSource(seed))
		counts := []int{0, 2, 3, 5, 7}
		r.Shuffle(len(counts), func(i, j int) { counts[i], counts[j] = counts[j], counts[i] })
		want := map[string]int{}
		for i, n := range counts {
			name := fmt.Sprintf("svc%d.log", i)
			var b strings.Builder
			for j := 0; j < 200; j++ {
				b.WriteString(fmt.Sprintf("2026-12-07 INFO request %d ok\n", j))
			}
			for j := 0; j < n; j++ {
				b.WriteString(fmt.Sprintf("2026-12-07 ERROR failure %d\n", j))
			}
			os.WriteFile(filepath.Join(dir, name), []byte(b.String()), 0o644)
			want[name] = n
		}
		return want
	},
	Check: func(dir string, st any, text string) (bool, string) {
		want := st.(map[string]int)
		b, err := os.ReadFile(filepath.Join(dir, "summary.json"))
		if err != nil {
			return false, "summary.json missing"
		}
		got := map[string]int{}
		if err := json.Unmarshal(b, &got); err != nil {
			return false, "summary.json not JSON of ints"
		}
		best := ""
		for k, v := range want {
			if got[k] != v {
				return false, fmt.Sprintf("%s: got %d want %d", k, got[k], v)
			}
			if best == "" || v > want[best] {
				best = k
			}
		}
		if len(got) != len(want) {
			return false, "summary.json has extra keys"
		}
		if !strings.Contains(text, best) {
			return false, "answer does not name " + best
		}
		return true, "ok"
	},
}

// ---- task 2: multi-file rename (refactor-lite) ----
type refState struct{ Load, Cache, Pre int }

var taskRefactor = task{
	Name: "refactor",
	Prompt: "Rename the Python function fetch_user to load_user everywhere in this directory tree: its definition, every call, every import, and mentions in comments and .md docs. " +
		"fetch_user_cache and prefetch_user are different identifiers and must NOT change. All .py files must still compile. Reply with the list of files you changed.",
	Setup: func(dir string, seed int64) any {
		r := rand.New(rand.NewSource(seed + 7))
		files := []string{"app/main.py", "app/users.py", "app/api.py", "lib/util.py", "tests/test_users.py", "README.md"}
		st := refState{}
		for _, f := range files {
			var b strings.Builder
			isPy := strings.HasSuffix(f, ".py")
			if f == "app/users.py" {
				b.WriteString("def fetch_user(uid):\n    return {'id': uid}\n\ndef fetch_user_cache(uid):\n    return fetch_user(uid)\n\ndef prefetch_user(uid):\n    return uid\n")
				st.Load += 2
				st.Cache++
				st.Pre++
			}
			n := 2 + r.Intn(4)
			for i := 0; i < n; i++ {
				switch r.Intn(4) {
				case 0:
					if isPy {
						b.WriteString(fmt.Sprintf("x%d = fetch_user(%d)\n", i, r.Intn(99)))
					} else {
						b.WriteString("Call `fetch_user(id)` to get a user.\n")
					}
					st.Load++
				case 1:
					if isPy {
						b.WriteString("# uses fetch_user for lookups\n")
					} else {
						b.WriteString("fetch_user is the lookup entry point.\n")
					}
					st.Load++
				case 2:
					if isPy {
						b.WriteString(fmt.Sprintf("y%d = fetch_user_cache(%d)\n", i, r.Intn(99)))
					} else {
						b.WriteString("fetch_user_cache is the cached variant.\n")
					}
					st.Cache++
				default:
					if isPy {
						b.WriteString(fmt.Sprintf("z%d = prefetch_user(%d)\n", i, r.Intn(99)))
					} else {
						b.WriteString("prefetch_user warms the cache.\n")
					}
					st.Pre++
				}
			}
			if isPy && f != "app/users.py" {
				b.WriteString("from app.users import fetch_user, fetch_user_cache\n")
				st.Load++
				st.Cache++
			}
			p := filepath.Join(dir, f)
			os.MkdirAll(filepath.Dir(p), 0o755)
			os.WriteFile(p, []byte(b.String()), 0o644)
		}
		return st
	},
	Check: func(dir string, s any, text string) (bool, string) {
		st := s.(refState)
		reOld := regexp.MustCompile(`\bfetch_user\b`)
		reNew := regexp.MustCompile(`\bload_user\b`)
		reCache := regexp.MustCompile(`\bfetch_user_cache\b`)
		rePre := regexp.MustCompile(`\bprefetch_user\b`)
		var old, nw, ca, pr int
		var pys []string
		filepath.Walk(dir, func(p string, i os.FileInfo, e error) error {
			if e != nil {
				return nil
			}
			if i.IsDir() {
				if i.Name() == "__pycache__" {
					return filepath.SkipDir // .pyc files embed identifiers; not source
				}
				return nil
			}
			if ext := filepath.Ext(p); ext != ".py" && ext != ".md" {
				return nil
			}
			b, _ := os.ReadFile(p)
			s := string(b)
			old += len(reOld.FindAllString(s, -1))
			nw += len(reNew.FindAllString(s, -1))
			ca += len(reCache.FindAllString(s, -1))
			pr += len(rePre.FindAllString(s, -1))
			if strings.HasSuffix(p, ".py") {
				pys = append(pys, p)
			}
			return nil
		})
		if old != 0 {
			return false, fmt.Sprintf("%d fetch_user left", old)
		}
		if nw != st.Load {
			return false, fmt.Sprintf("load_user count %d want %d", nw, st.Load)
		}
		if ca != st.Cache || pr != st.Pre {
			return false, fmt.Sprintf("collateral damage cache %d/%d pre %d/%d", ca, st.Cache, pr, st.Pre)
		}
		for _, p := range pys {
			c := exec.Command("python3", "-c", "import sys;compile(open(sys.argv[1]).read(),sys.argv[1],'exec')", p)
			if err := c.Run(); err != nil {
				return false, "does not compile: " + filepath.Base(p)
			}
		}
		return true, "ok"
	},
}

// ---- task 3: six independent lookups ----
type portState struct {
	Want map[string]int
	Sum  int
}

var taskParallel = task{
	Name: "parallel",
	Prompt: "The current directory has node1.cfg to node6.cfg. Each has exactly one active (uncommented) line of the form 'listen_port = <number>'; ignore commented lines and other keys such as admin_port. " +
		"Write ports.json as {\"<filename>\": <listen_port>, ...} in the current directory and tell me the sum of the six listen_port values.",
	Setup: func(dir string, seed int64) any {
		r := rand.New(rand.NewSource(seed + 13))
		st := portState{Want: map[string]int{}}
		for i := 1; i <= 6; i++ {
			name := fmt.Sprintf("node%d.cfg", i)
			port := 1000 + r.Intn(8999)
			var b strings.Builder
			pos := r.Intn(70)
			for j := 0; j < 80; j++ {
				switch {
				case j == pos:
					b.WriteString(fmt.Sprintf("listen_port = %d\n", port))
				case j == (pos+17)%80 && j != pos:
					b.WriteString(fmt.Sprintf("# listen_port = %d\n", 1000+r.Intn(8999)))
				case j == (pos+31)%80 && j != pos:
					b.WriteString(fmt.Sprintf("admin_port = %d\n", 1000+r.Intn(8999)))
				default:
					b.WriteString(fmt.Sprintf("opt_%d = %d\n", j, r.Intn(1000)))
				}
			}
			os.WriteFile(filepath.Join(dir, name), []byte(b.String()), 0o644)
			st.Want[name] = port
			st.Sum += port
		}
		return st
	},
	Check: func(dir string, s any, text string) (bool, string) {
		st := s.(portState)
		b, err := os.ReadFile(filepath.Join(dir, "ports.json"))
		if err != nil {
			return false, "ports.json missing"
		}
		got := map[string]int{}
		if err := json.Unmarshal(b, &got); err != nil {
			return false, "ports.json not JSON of ints"
		}
		if len(got) != len(st.Want) {
			return false, "ports.json wrong key count"
		}
		for k, v := range st.Want {
			if got[k] != v {
				return false, fmt.Sprintf("%s: got %d want %d", k, got[k], v)
			}
		}
		if !strings.Contains(digitsOnly(text), fmt.Sprint(st.Sum)) {
			return false, fmt.Sprintf("answer lacks sum %d", st.Sum)
		}
		return true, "ok"
	},
}
