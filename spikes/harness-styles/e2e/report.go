package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

// Wilson 95% score interval for k successes in n trials.
func wilson(k, n int) (float64, float64) {
	if n == 0 {
		return 0, 0
	}
	z := 1.959964
	p := float64(k) / float64(n)
	nn := float64(n)
	den := 1 + z*z/nn
	c := (p + z*z/(2*nn)) / den
	h := z * math.Sqrt(p*(1-p)/nn+z*z/(4*nn*nn)) / den
	return math.Max(0, c-h), math.Min(1, c+h)
}

type Agg struct {
	Model, Task, Style                   string
	N, Pass, Incomplete, Errors          int
	PassRate, WilsonLo, WilsonHi         float64
	Turns, ToolCalls, Prompt, Out, Cache float64
	Cost, CostPerPass, Seconds           float64
}

func aggregate(recs []Rec) Agg {
	a := Agg{N: len(recs)}
	for _, r := range recs {
		if r.Pass {
			a.Pass++
		}
		if r.Status == "incomplete" {
			a.Incomplete++
		}
		if r.Err != "" {
			a.Errors++
		}
		a.Turns += float64(r.Turns)
		a.ToolCalls += float64(r.ToolCalls)
		a.Prompt += float64(r.Prompt)
		a.Out += float64(r.Out)
		a.Cache += float64(r.Cache)
		a.Cost += r.Cost
		a.Seconds += r.Seconds
	}
	n := float64(a.N)
	if a.N > 0 {
		a.PassRate = float64(a.Pass) / n
		a.WilsonLo, a.WilsonHi = wilson(a.Pass, a.N)
		if a.Pass > 0 {
			a.CostPerPass = a.Cost / float64(a.Pass)
		}
		a.Turns /= n
		a.ToolCalls /= n
		a.Prompt /= n
		a.Out /= n
		a.Cache /= n
		a.Seconds /= n
	}
	return a
}

const marker = "<!-- NARRATIVE (hand-written, preserved by the report) -->"

func report(globs []string) {
	var recs []Rec
	for _, g := range globs {
		fs, _ := filepath.Glob(g)
		for _, f := range fs {
			fh, _ := os.Open(f)
			sc := bufio.NewScanner(fh)
			sc.Buffer(make([]byte, 1<<20), 1<<24)
			for sc.Scan() {
				var r Rec
				if json.Unmarshal(sc.Bytes(), &r) == nil {
					recs = append(recs, r)
				}
			}
			fh.Close()
		}
	}
	group := func(key func(Rec) string) map[string][]Rec {
		m := map[string][]Rec{}
		for _, r := range recs {
			m[key(r)] = append(m[key(r)], r)
		}
		return m
	}
	var aggs, overall []Agg
	for k, v := range group(func(r Rec) string { return r.Model + "|" + r.Task + "|" + r.Style }) {
		p := strings.Split(k, "|")
		a := aggregate(v)
		a.Model, a.Task, a.Style = p[0], p[1], p[2]
		aggs = append(aggs, a)
	}
	for k, v := range group(func(r Rec) string { return r.Model + "|all|" + r.Style }) {
		p := strings.Split(k, "|")
		a := aggregate(v)
		a.Model, a.Task, a.Style = p[0], p[1], p[2]
		overall = append(overall, a)
	}
	sortAggs := func(x []Agg) {
		sort.Slice(x, func(i, j int) bool {
			if x[i].Model != x[j].Model {
				return x[i].Model < x[j].Model
			}
			if x[i].Task != x[j].Task {
				return x[i].Task < x[j].Task
			}
			return x[i].Style < x[j].Style
		})
	}
	sortAggs(aggs)
	sortAggs(overall)
	var totalCost float64
	for _, r := range recs {
		totalCost += r.Cost
	}
	jb, _ := json.MarshalIndent(map[string]any{"runs": len(recs), "totalCostUSD": totalCost, "cells": aggs, "overall": overall}, "", "  ")
	os.WriteFile("e2e/RESULTS.json", jb, 0o644)

	var md strings.Builder
	md.WriteString("# Harness styles: statistical e2e results\n\n")
	md.WriteString(fmt.Sprintf("%d runs, token-estimated cost USD %.2f (list price, cached tokens billed in full, so an upper bound). Pass = deterministic check on the files the run produced AND status done. Interval = Wilson 95%%. Raw data: `RESULTS.json`; per-run records are in `out/*.jsonl`.\n\n", len(recs), totalCost))
	table := func(title string, x []Agg) {
		md.WriteString("## " + title + "\n\n| model | task | style | n | pass | rate [Wilson 95%] | turns | tool calls | prompt tok | compl tok | cache-read tok | cost USD/run | USD/pass | s/run | incomplete | err |\n|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|\n")
		for _, a := range x {
			cpp := "-"
			if a.Pass > 0 {
				cpp = fmt.Sprintf("%.4f", a.CostPerPass)
			}
			md.WriteString(fmt.Sprintf("| %s | %s | %s | %d | %d | %.0f%% [%.0f-%.0f] | %.1f | %.1f | %.0f | %.0f | %.0f | %.4f | %s | %.0f | %d | %d |\n",
				a.Model, a.Task, a.Style, a.N, a.Pass, a.PassRate*100, a.WilsonLo*100, a.WilsonHi*100, a.Turns, a.ToolCalls, a.Prompt, a.Out, a.Cache, a.Cost/math.Max(1, float64(a.N)), cpp, a.Seconds, a.Incomplete, a.Errors))
		}
		md.WriteString("\n")
	}
	table("Per model x task x style", aggs)
	table("Per model x style (all tasks pooled)", overall)
	// failures digest
	md.WriteString("## Failure reasons (count by note)\n\n| model | task | style | note | count |\n|---|---|---|---|---|\n")
	fm := map[string]int{}
	for _, r := range recs {
		if !r.Pass {
			n := r.Note
			if len(n) > 70 {
				n = n[:70]
			}
			fm[r.Model+"|"+r.Task+"|"+r.Style+"|"+strings.ReplaceAll(n, "|", "/")]++
		}
	}
	var ks []string
	for k := range fm {
		ks = append(ks, k)
	}
	sort.Strings(ks)
	for _, k := range ks {
		p := strings.SplitN(k, "|", 4)
		md.WriteString(fmt.Sprintf("| %s | %s | %s | %s | %d |\n", p[0], p[1], p[2], p[3], fm[k]))
	}
	md.WriteString("\n")
	old, _ := os.ReadFile("e2e/RESULTS.md")
	tail := marker + "\n"
	if i := strings.Index(string(old), marker); i >= 0 {
		tail = string(old)[i:]
	}
	os.WriteFile("e2e/RESULTS.md", []byte(md.String()+tail), 0o644)
	fmt.Println("wrote e2e/RESULTS.md, e2e/RESULTS.json;", len(recs), "runs, USD", fmt.Sprintf("%.2f", totalCost))
}
