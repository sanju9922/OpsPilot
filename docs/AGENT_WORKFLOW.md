# Investigation workflow

One backend orchestrator understands a detected incident, collects its chronological evidence and deterministic error-frequency counts, and correlates one related trace. It records each tool name, description, and result in `investigation_steps`, with at most six tool results and a bounded evidence payload. The implemented investigation uses up to five tool executions per report; each is limited to two seconds. The full investigation is one bounded pass (within the two-iteration maximum); there is no autonomous code execution or infrastructure access.

Tools currently exposed internally are log search/filtering, error-frequency aggregation, incident timeline, trace correlation, plus service health and related-evidence data derived from the same stored records. Inputs are bounded by API validation and query limits. Incident counting and grouping remain deterministic.

Gemini, if configured, receives only the incident, retrieved logs, and tool results and returns constrained JSON. Returned evidence IDs are checked against retrieved event IDs. API/environment secrets are never included. If the key, SDK call, or response fails, the rule-based provider runs and records a limitation. Confidence is a heuristic, not calibrated. Fallback uses scenario and exception fields and cites retrieved event IDs.
