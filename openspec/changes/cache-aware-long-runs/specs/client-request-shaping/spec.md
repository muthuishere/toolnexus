## ADDED Requirements

### Requirement: Cache-aware compaction and minimal preset
Compaction SHALL leave the system prompt and tools prefix untouched and compact at a stable message boundary. Each turn SHALL report cache-hit share (cacheRead / total input). A documented `minimal` preset (short system prompt, shell tool only, no forced compaction) SHALL be opt-in; the default is unchanged.

#### Scenario: Prefix stable across compaction
- **WHEN** compaction runs
- **THEN** the serialized system and tools prefix is byte-identical before and after

#### Scenario: Minimal preset opt-in
- **WHEN** no preset is chosen
- **THEN** behaviour is unchanged
