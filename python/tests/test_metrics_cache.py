"""#261 item 1: per-call prompt-cache tokens on the "llm" metric event and the
Prometheus toolnexus_llm_tokens_total series. Mirrors golang/metrics_cache_test.go."""
from __future__ import annotations

import json

from toolnexus import create_client, create_toolkit

from test_observability import _start_server


def _body(style, usage):
    if style == "anthropic":
        return {"content": [{"type": "text", "text": "hi"}], "stop_reason": "end_turn", "usage": usage}
    return {"choices": [{"message": {"role": "assistant", "content": "hi"}, "finish_reason": "stop"}], "usage": usage}


async def _run(style, usage):
    srv, base_url = _start_server(lambda msg: ("application/json", json.dumps(_body(style, usage))))
    tk = await create_toolkit(builtins=False)
    events: list[dict] = []
    client = create_client(base_url=base_url, style=style, model="m", api_key="YOUR_KEY_HERE", on_metric=events.append)
    try:
        await client.run("x", tk)
        return next(e for e in events if e["event"] == "llm"), client.metrics()
    finally:
        await tk.close()
        srv.shutdown()


async def test_metric_cache_tokens_anthropic():
    ev, prom = await _run("anthropic", {"input_tokens": 10, "output_tokens": 3, "cache_read_input_tokens": 700, "cache_creation_input_tokens": 40})
    assert ev["prompt_tokens"] == 10  # anthropic: provider-reported, EXCLUDES cache tokens
    assert ev["cache_read_tokens"] == 700 and ev["cache_write_tokens"] == 40
    assert 'toolnexus_llm_tokens_total{type="cache_read"} 700' in prom
    assert 'toolnexus_llm_tokens_total{type="cache_write"} 40' in prom


async def test_metric_cache_tokens_openai():
    ev, prom = await _run("openai", {"prompt_tokens": 800, "completion_tokens": 3, "total_tokens": 803, "prompt_tokens_details": {"cached_tokens": 640}})
    assert ev["prompt_tokens"] == 800  # openai: INCLUDES the cached part
    assert ev["cache_read_tokens"] == 640 and ev["cache_write_tokens"] == 0
    assert 'toolnexus_llm_tokens_total{type="cache_read"} 640' in prom
    assert "cache_write" not in prom


async def test_metric_no_cache_data_is_unchanged():
    for style, usage in (("anthropic", {"input_tokens": 10, "output_tokens": 3}), ("openai", {"prompt_tokens": 10, "completion_tokens": 3, "total_tokens": 13})):
        ev, prom = await _run(style, usage)
        assert ev["cache_read_tokens"] == 0 and ev["cache_write_tokens"] == 0
        assert "cache_" not in prom
