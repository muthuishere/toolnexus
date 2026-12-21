package freehand

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"strings"

	tn "github.com/muthuishere/toolnexus/golang"
)

// toMaps reads a []any / []map[string]any of objects.
func toMaps(v any) []map[string]any {
	switch x := v.(type) {
	case []map[string]any:
		return x
	case []any:
		out := make([]map[string]any, 0, len(x))
		for _, e := range x {
			if m, ok := e.(map[string]any); ok {
				out = append(out, m)
			}
		}
		return out
	}
	return nil
}

// contentParts reads a §1B part list in any of its in-memory shapes.
func contentParts(v any) ([]tn.ContentPart, bool) {
	switch x := v.(type) {
	case []tn.ContentPart:
		return x, true
	case []any:
		var out []tn.ContentPart
		for _, e := range x {
			switch p := e.(type) {
			case tn.ContentPart:
				out = append(out, p)
			case map[string]any:
				cp, ok := partFromMap(p)
				if !ok {
					return nil, false
				}
				out = append(out, cp)
			default:
				return nil, false
			}
		}
		return out, len(out) > 0
	}
	return nil, false
}

// partFromMap reads a §1B part (or an anthropic text/image block) from a map.
func partFromMap(m map[string]any) (tn.ContentPart, bool) {
	s := func(k string) string { v, _ := m[k].(string); return v }
	t := s("type")
	switch t {
	case tn.PartText:
		return tn.ContentPart{Type: t, Text: s("text")}, true
	case tn.PartImage, tn.PartFile, tn.PartAudio:
		cp := tn.ContentPart{Type: t, MimeType: s("mimeType"), Data: s("data"), URL: s("url"), Name: s("name")}
		if src, ok := m["source"].(map[string]any); ok { // anthropic image block
			cp.Data, _ = src["data"].(string)
			cp.MimeType, _ = src["media_type"].(string)
		}
		return cp, true
	}
	return tn.ContentPart{}, false
}

func hasToolResult(m map[string]any) bool {
	for _, b := range toMaps(m["content"]) {
		if b["type"] == "tool_result" {
			return true
		}
	}
	return false
}

// fromWire converts loop messages (openai or anthropic canonical shapes) to items,
// storing attachments as blobs. It also returns the user attachments it stored
// (for the context block). st.mu is held.
func (st *runState) fromWire(msgs []any) ([]Item, []Part) {
	var items []Item
	var attached []Part
	for _, raw := range msgs {
		m, _ := raw.(map[string]any)
		if m == nil {
			continue
		}
		role, _ := m["role"].(string)
		switch role {
		case "system":
		case "user":
			if hasToolResult(m) {
				var text []Part
				for _, b := range toMaps(m["content"]) {
					switch b["type"] {
					case "tool_result":
						id, _ := b["tool_use_id"].(string)
						items = append(items, Item{Role: "tool", Call: id, Parts: st.resultParts(b["content"], b["parts"])})
					case "text":
						t, _ := b["text"].(string)
						text = append(text, Part{Type: "text", Text: t})
					}
				}
				if len(text) > 0 {
					items = append(items, Item{Role: "user", Parts: text})
				}
				continue
			}
			parts := st.userParts(m["content"])
			for _, p := range parts {
				if p.Blob != "" {
					attached = append(attached, p)
				}
			}
			items = append(items, Item{Role: "user", Parts: parts})
		case "assistant", "model":
			items = append(items, st.assistantItem(m))
		case "tool":
			id, _ := m["tool_call_id"].(string)
			items = append(items, Item{Role: "tool", Call: id, Parts: st.resultParts(m["content"], m["parts"])})
		}
	}
	return items, attached
}

// userParts converts a user message's content.
func (st *runState) userParts(content any) []Part {
	if s, ok := content.(string); ok {
		return []Part{{Type: "text", Text: s}}
	}
	if cps, ok := contentParts(content); ok {
		out := make([]Part, 0, len(cps))
		for _, cp := range cps {
			out = append(out, st.storePart(cp))
		}
		return out
	}
	var out []Part
	for _, b := range toMaps(content) {
		if t, ok := b["text"].(string); ok {
			out = append(out, Part{Type: "text", Text: t})
		}
	}
	if len(out) == 0 {
		out = []Part{{Type: "text", Text: fmt.Sprint(content)}}
	}
	return out
}

// resultParts converts a tool result: its text, then its attachments.
func (st *runState) resultParts(content, parts any) []Part {
	var out []Part
	switch c := content.(type) {
	case string:
		out = append(out, Part{Type: "text", Text: c})
	default:
		if cps, ok := contentParts(c); ok {
			for _, cp := range cps {
				out = append(out, st.storePart(cp))
			}
		} else {
			for _, b := range toMaps(c) {
				if t, ok := b["text"].(string); ok {
					out = append(out, Part{Type: "text", Text: t})
				}
			}
		}
	}
	if cps, ok := contentParts(parts); ok {
		for _, cp := range cps {
			out = append(out, st.storePart(cp))
		}
	}
	if len(out) == 0 {
		out = []Part{{Type: "text", Text: ""}}
	}
	return out
}

// assistantItem converts an assistant message (openai content + tool_calls, or
// anthropic text/tool_use blocks).
func (st *runState) assistantItem(m map[string]any) Item {
	it := Item{Role: "assistant"}
	switch c := m["content"].(type) {
	case string:
		if c != "" {
			it.Parts = append(it.Parts, Part{Type: "text", Text: c})
		}
	default:
		for _, b := range toMaps(c) {
			switch b["type"] {
			case "text":
				if t, _ := b["text"].(string); t != "" {
					it.Parts = append(it.Parts, Part{Type: "text", Text: t})
				}
			case "tool_use":
				id, _ := b["id"].(string)
				name, _ := b["name"].(string)
				args, _ := b["input"].(map[string]any)
				if args == nil {
					args = map[string]any{}
				}
				it.Calls = append(it.Calls, Call{ID: id, Name: name, Args: args})
			}
		}
	}
	for _, tc := range toMaps(m["tool_calls"]) {
		id, _ := tc["id"].(string)
		fn, _ := tc["function"].(map[string]any)
		name, _ := fn["name"].(string)
		args := map[string]any{}
		switch a := fn["arguments"].(type) {
		case string:
			if strings.TrimSpace(a) != "" && json.Unmarshal([]byte(a), &args) != nil {
				args = map[string]any{"_raw": a}
			}
		case map[string]any:
			args = a
		}
		it.Calls = append(it.Calls, Call{ID: id, Name: name, Args: args})
	}
	return it
}

func joinText(parts []Part) string {
	var texts []string
	for _, p := range parts {
		if p.Type == "text" {
			texts = append(texts, p.Text)
		}
	}
	return strings.Join(texts, "\n")
}

// render builds the request messages for the style from the transcript. st.mu
// is held.
func (st *runState) render() []any {
	out := make([]any, 0, len(st.items)+1)
	if st.sys != nil && st.style != tn.StyleAnthropic {
		out = append(out, st.sys)
	}
	names := map[string]string{}
	anthropic := st.style == tn.StyleAnthropic
	for i := 0; i < len(st.items); i++ {
		it := st.items[i]
		switch it.Role {
		case "user":
			out = append(out, map[string]any{"role": "user", "content": st.userContent(it.Parts)})
		case "note":
			lines := []string{it.Text}
			for i+1 < len(st.items) && st.items[i+1].Role == "note" {
				i++
				lines = append(lines, st.items[i].Text)
			}
			out = append(out, map[string]any{"role": "user", "content": strings.Join(lines, "\n")})
		case "assistant":
			for _, c := range it.Calls {
				names[c.ID] = c.Name
			}
			if anthropic {
				var blocks []any
				if t := joinText(it.Parts); t != "" {
					blocks = append(blocks, map[string]any{"type": "text", "text": t})
				}
				for _, c := range it.Calls {
					args := c.Args
					if args == nil {
						args = map[string]any{}
					}
					blocks = append(blocks, map[string]any{"type": "tool_use", "id": c.ID, "name": c.Name, "input": args})
				}
				if len(blocks) == 0 {
					continue
				}
				out = append(out, map[string]any{"role": "assistant", "content": blocks})
				continue
			}
			msg := map[string]any{"role": "assistant", "content": joinText(it.Parts)}
			if len(it.Calls) > 0 {
				calls := make([]any, 0, len(it.Calls))
				for _, c := range it.Calls {
					args := c.Args
					if args == nil {
						args = map[string]any{}
					}
					b, _ := json.Marshal(args)
					calls = append(calls, map[string]any{"id": c.ID, "type": "function",
						"function": map[string]any{"name": c.Name, "arguments": string(b)}})
				}
				msg["tool_calls"] = calls
			}
			out = append(out, msg)
		case "tool":
			if anthropic {
				var blocks []any
				for {
					t := st.items[i]
					text, atts := st.resultContent(t.Parts)
					b := map[string]any{"type": "tool_result", "tool_use_id": t.Call, "content": text}
					if len(atts) > 0 {
						b["parts"] = atts
					}
					blocks = append(blocks, b)
					if i+1 < len(st.items) && st.items[i+1].Role == "tool" {
						i++
						continue
					}
					break
				}
				out = append(out, map[string]any{"role": "user", "content": blocks})
				continue
			}
			text, atts := st.resultContent(it.Parts)
			msg := map[string]any{"role": "tool", "tool_call_id": it.Call, "content": text}
			if len(atts) > 0 {
				msg["parts"] = atts
				msg["name"] = names[it.Call]
			}
			out = append(out, msg)
		}
	}
	return out
}

// userContent is a plain string for one text part, else a §1B part list.
func (st *runState) userContent(parts []Part) any {
	if len(parts) == 1 && parts[0].Type == "text" {
		return parts[0].Text
	}
	out := make([]tn.ContentPart, 0, len(parts))
	for _, p := range parts {
		out = append(out, st.renderPart(p))
	}
	if len(out) == 0 {
		return ""
	}
	return out
}

// resultContent is a tool result's text and the attachments the style carries;
// the others become text.
func (st *runState) resultContent(parts []Part) (string, []tn.ContentPart) {
	var texts []string
	var atts []tn.ContentPart
	for _, p := range parts {
		cp := st.renderPart(p)
		if cp.Type == tn.PartText {
			texts = append(texts, cp.Text)
			continue
		}
		atts = append(atts, cp)
	}
	return strings.Join(texts, "\n"), atts
}

// renderPart turns a transcript part into a §1B part the style can carry, or a
// text note naming its file.
func (st *runState) renderPart(p Part) tn.ContentPart {
	switch {
	case p.Type == "text":
		return tn.Text(p.Text)
	case p.Blob != "":
		data, err := readBlob(st.dir, p.Blob)
		if err != nil {
			return tn.Text(fmt.Sprintf("[%s missing: blobs/%s]", p.Type, p.Blob))
		}
		cp := tn.ContentPart{Type: p.Type, MimeType: p.MimeType, Data: base64.StdEncoding.EncodeToString(data), Name: p.Name}
		if !tn.PartSupported(st.style, cp) {
			return tn.Text(fmt.Sprintf("[%s attached: blobs/%s %s %d bytes; open it from bash]", p.Type, p.Blob, p.MimeType, p.Bytes))
		}
		return cp
	case isRemoteURL(p.URL):
		cp := tn.ContentPart{Type: p.Type, MimeType: p.MimeType, URL: p.URL, Name: p.Name}
		if !tn.PartSupported(st.style, cp) {
			return tn.Text(fmt.Sprintf("[%s attached: %s]", p.Type, p.URL))
		}
		return cp
	case p.URL != "":
		return tn.Text("[image not attached: not loaded]")
	}
	return tn.Text("")
}
