package toolnexus

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func cacheServer(usage map[string]any, anthropic bool) *httptest.Server {
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.ReadAll(r.Body)
		if anthropic {
			json.NewEncoder(w).Encode(map[string]any{"content": []any{map[string]any{"type": "text", "text": "hi"}}, "stop_reason": "end_turn", "usage": usage})
			return
		}
		json.NewEncoder(w).Encode(map[string]any{"choices": []any{map[string]any{"message": map[string]any{"role": "assistant", "content": "hi"}, "finish_reason": "stop"}}, "usage": usage})
	}))
}

func runMetric(t *testing.T, style ClientStyle, srvURL string) (MetricEvent, string) {
	var llm MetricEvent
	c := CreateClient(ClientOptions{BaseURL: srvURL, Style: style, Model: "m", APIKey: "YOUR_KEY_HERE",
		OnMetric: func(ev MetricEvent) {
			if ev.Event == "llm" {
				llm = ev
			}
		}})
	tk, _ := CreateToolkit(context.Background(), Options{Builtins: false})
	if _, err := c.Run(context.Background(), "x", tk); err != nil {
		t.Fatal(err)
	}
	return llm, c.Metrics()
}

func TestMetricCacheTokensAnthropic(t *testing.T) {
	srv := cacheServer(map[string]any{"input_tokens": 100, "output_tokens": 5, "cache_read_input_tokens": 900, "cache_creation_input_tokens": 40}, true)
	defer srv.Close()
	ev, prom := runMetric(t, StyleAnthropic, srv.URL)
	if ev.PromptTokens != 100 || ev.CacheReadTokens != 900 || ev.CacheWriteTokens != 40 {
		t.Fatalf("event = %+v", ev)
	}
	for _, w := range []string{`type="cache_read"} 900`, `type="cache_write"} 40`} {
		if !strings.Contains(prom, w) {
			t.Fatalf("prometheus missing %s:\n%s", w, prom)
		}
	}
}

func TestMetricCacheTokensOpenAI(t *testing.T) {
	srv := cacheServer(map[string]any{"prompt_tokens": 1000, "completion_tokens": 5, "total_tokens": 1005,
		"prompt_tokens_details": map[string]any{"cached_tokens": 900}}, false)
	defer srv.Close()
	ev, _ := runMetric(t, StyleOpenAI, srv.URL)
	if ev.PromptTokens != 1000 || ev.CacheReadTokens != 900 || ev.CacheWriteTokens != 0 {
		t.Fatalf("event = %+v", ev)
	}
}

func TestMetricNoCacheDataUnchanged(t *testing.T) {
	srv := cacheServer(map[string]any{"prompt_tokens": 10, "completion_tokens": 2, "total_tokens": 12}, false)
	defer srv.Close()
	ev, prom := runMetric(t, StyleOpenAI, srv.URL)
	if ev.CacheReadTokens != 0 || ev.CacheWriteTokens != 0 || strings.Contains(prom, "cache_") {
		t.Fatalf("cache fields leaked: %+v\n%s", ev, prom)
	}
}
