#!/usr/bin/env python3
"""Count tokens of every captured request body with a real tokenizer and write them
into results.json. Run: uv run --with tiktoken python tokens.py
Counts are tokens of the raw JSON request body under tiktoken's o200k_base encoding.
That is a proxy (a provider's own tokenizer and its chat-template overhead differ),
good for comparing the three styles with each other, not for a bill."""
import json, os, sys
import tiktoken

here = os.path.dirname(os.path.abspath(__file__))
enc = tiktoken.get_encoding("o200k_base")
res = json.load(open(os.path.join(here, "results.json")))
for sc in res["scenarios"]:
    for v in sc["variants"]:
        for r in v["requests"]:
            p = os.path.join(here, "bodies", sc["id"], v["id"], "req-%02d.json" % r["n"])
            r["tokens"] = len(enc.encode(open(p, encoding="utf-8").read()))
        v["totalTokens"] = sum(r["tokens"] for r in v["requests"])
        v["maxTokens"] = max(r["tokens"] for r in v["requests"])
res["tokenizer"] = {"name": "tiktoken", "version": __import__("importlib.metadata").metadata.version("tiktoken"), "encoding": "o200k_base", "of": "raw JSON request body"}
json.dump(res, open(os.path.join(here, "results.json"), "w"), indent=2)
open(os.path.join(here, "results.json"), "a").write("\n")
print("tokens written for", sum(len(v["requests"]) for s in res["scenarios"] for v in s["variants"]), "requests")
