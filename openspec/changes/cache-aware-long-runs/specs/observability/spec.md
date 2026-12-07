## ADDED Requirements

### Requirement: Cache token metrics
The "llm" MetricEvent and the run-level event SHALL carry `cacheReadTokens` and `cacheWriteTokens` (default 0), and Prometheus output SHALL expose them as token counters with `type="cache_read"` / `type="cache_write"`. `promptTokens` SHALL keep the provider-reported value: anthropic excludes cache tokens, openai includes cached tokens.

#### Scenario: Anthropic cache hit
- **WHEN** a response reports `cache_read_input_tokens: 900` and `input_tokens: 100`
- **THEN** the llm event has promptTokens 100 and cacheReadTokens 900

#### Scenario: OpenAI cache hit
- **WHEN** a response reports `prompt_tokens: 1000` with `prompt_tokens_details.cached_tokens: 900`
- **THEN** the llm event has promptTokens 1000 and cacheReadTokens 900

#### Scenario: No cache data
- **WHEN** the provider reports no cache fields
- **THEN** both fields are 0 and existing outputs are unchanged
