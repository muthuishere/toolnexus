package freehand

import (
	"context"
	"fmt"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
)

// SkillsHeader opens the skills lines of the first-message context block.
const SkillsHeader = "Skills (read a skill's SKILL.md when a task matches):"

// AttachmentsHeader opens the attachment lines of the context block.
const AttachmentsHeader = "Attachments (files on disk, open them from bash):"

// ToolsLine is the context-block line naming the n bridged tools and the MCP
// servers they come from (SPEC §8D).
func ToolsLine(n int, servers []string) string {
	s := ""
	if len(servers) > 0 {
		s = " (" + strings.Join(servers, ", ") + ")"
	}
	return fmt.Sprintf("%d more tools are reachable from bash%s: tn-tool list [PREFIX] to see them, tn-tool help NAME for one's input, tn-tool call NAME '<json>' to call one.", n, s)
}

// ctxInfo is what the context block needs from the run's toolkit.
type ctxInfo struct {
	skills  []string // "- NAME: DESCRIPTION (PATH)" lines
	bridged int
	servers []string
}

// osName is the OS name of the Environment line (tests pin it).
var osName = runtime.GOOS

// skillLines are the context block's skill lines for skills, in name order
// (byte-wise = code points); a skill without a description is left out.
func skillLines(skills []tn.SkillInfo) []string {
	skills = append([]tn.SkillInfo(nil), skills...)
	sort.SliceStable(skills, func(i, j int) bool { return skills[i].Name < skills[j].Name })
	var out []string
	for _, s := range skills {
		if s.Description == "" {
			continue
		}
		where := s.Location
		if s.Origin == "logical" || where == "" {
			where = "tn-tool call skill '{\"name\":\"" + s.Name + "\"}'"
		}
		out = append(out, "- "+s.Name+": "+s.Description+" ("+where+")")
	}
	return out
}

func (a *Adapter) contextInfo(base *tn.Toolkit, set *toolSet, fellBack bool) ctxInfo {
	var ci ctxInfo
	if set == nil || fellBack {
		return ci
	}
	ci.bridged = len(set.names)
	for name := range base.McpStatus() {
		ci.servers = append(ci.servers, name)
	}
	sort.Strings(ci.servers)
	if t, ok := set.byKey["skill"]; ok && t.Source == tn.SourceSkill {
		ci.skills = skillLines(base.Skills())
	}
	return ci
}

// gitRootFunc finds the repository root of dir ("" outside one; tests pin it).
var gitRootFunc = func(dir string) string {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "git", "-C", dir, "rev-parse", "--show-toplevel").Output()
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(out))
}

// environmentLine is the context block's first line.
func (a *Adapter) environmentLine() string {
	cwd := a.workDir()
	line := fmt.Sprintf("Environment: cwd %s | OS %s | shell %s | date %s", cwd, osName, filepath.Base(a.shell[0]), nowFunc().Format("2006-01-02"))
	if root := gitRootFunc(cwd); root != "" {
		line += " | git root " + root
	}
	return line
}

// contextBlock is the text of the leading user item of a new transcript.
func (st *runState) contextBlock(attached []Part) string {
	var lines []string
	if env := st.a.environmentLine(); env != "" {
		lines = append(lines, env)
	}
	if len(st.info.skills) > 0 {
		lines = append(lines, SkillsHeader)
		lines = append(lines, st.info.skills...)
	}
	if st.info.bridged > 0 {
		lines = append(lines, ToolsLine(st.info.bridged, st.info.servers))
	}
	if len(attached) > 0 {
		lines = append(lines, AttachmentsHeader)
		for _, p := range attached {
			lines = append(lines, fmt.Sprintf("- %s  %s  %s  %d bytes", filepath.Join(st.dir, "blobs", p.Blob), p.MimeType, p.Name, p.Bytes))
		}
	}
	return strings.Join(lines, "\n")
}
