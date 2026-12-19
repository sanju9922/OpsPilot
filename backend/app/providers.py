import json
import os
import re


class LLMProvider:
    """Common report interface so deterministic and model-backed reasoning are swappable."""

    name = "abstract"

    def investigate(self, incident, evidence, steps):
        raise NotImplementedError


class RuleBasedProvider(LLMProvider):
    name = "rule-based fallback"

    def investigate(self, incident, evidence, steps):
        """Produce a predictable explanation from fields already stored in the incident."""
        scenario = evidence[-1]["scenario"] if evidence else "unknown"
        cause = {
            "database-timeout": "Database connection acquisition timed out",
            "payment-failure": "Payment processing failed",
            "downstream-slow": "Downstream dependency exceeded its latency threshold",
            "unsafe-global-rollout": (
                "The simulated storage-agent defect affected every cell "
                "after the global rollout"
            ),
            "safe-progressive-rollout": (
                "Canary health checks found the storage-agent failure and "
                "the rollout was halted"
            ),
        }.get(scenario, f"Repeated {incident['exception_type']} errors were observed")
        ids = [e["id"] for e in evidence if e["severity"] == "ERROR"]
        return {
            "provider": self.name,
            "summary": f"{incident['event_count']} related error events were recorded for {incident['service_name']}.",
            "probable_root_causes": [
                {
                    "hypothesis": cause,
                    "confidence": 0.75 if ids else 0.25,
                    "confidence_label": "heuristic",
                    "evidence_ids": ids,
                    "reasoning": (
                        "The retrieved scenario, exception type, and repeated "
                        "error records support this hypothesis."
                    ),
                }
            ],
            "impact": (
                f"The affected service is {incident['service_name']}; logs "
                f"indicate {incident['event_count']} errors."
            ),
            "recommended_actions": [
                "Check the affected dependency and its timeout or availability settings.",
                "Review the correlated trace and surrounding application events.",
            ],
            "unknowns": [
                "Gemini reasoning was unavailable; deterministic rule-based fallback was used.",
                "Fallback does not inspect application source code or infrastructure.",
            ],
            "investigation_complete": True,
        }


class GeminiProvider(LLMProvider):
    name = "Gemini"

    def __init__(self):
        """Create the optional client only when a Gemini API key is configured."""
        from google import genai

        self.client = genai.Client(api_key=os.environ["GEMINI_API_KEY"])
        self.model = os.getenv("GEMINI_MODEL", "gemini-3.8-flash")

    def investigate(self, incident, evidence, steps):
        """Ask the model to summarize retrieved evidence, then verify its cited event IDs."""
        schema = {
            "type": "OBJECT",
            "properties": {
                "summary": {"type": "STRING"},
                "probable_root_causes": {
                    "type": "ARRAY",
                    "items": {
                        "type": "OBJECT",
                        "properties": {
                            "hypothesis": {"type": "STRING"},
                            "confidence": {"type": "NUMBER"},
                            "evidence_ids": {
                                "type": "ARRAY",
                                "items": {"type": "STRING"},
                            },
                            "reasoning": {"type": "STRING"},
                        },
                        "required": [
                            "hypothesis",
                            "confidence",
                            "evidence_ids",
                            "reasoning",
                        ],
                    },
                },
                "impact": {"type": "STRING"},
                "recommended_actions": {"type": "ARRAY", "items": {"type": "STRING"}},
                "unknowns": {"type": "ARRAY", "items": {"type": "STRING"}},
                "investigation_complete": {"type": "BOOLEAN"},
            },
            "required": [
                "summary",
                "probable_root_causes",
                "impact",
                "recommended_actions",
                "unknowns",
                "investigation_complete",
            ],
        }
        # Only retrieved log records, incident fields, and tool results are sent; no env or secrets.
        tool_summary = [
            {
                "tool": s["tool"],
                "detail": s["detail"],
                "evidence_count": len(s.get("evidence", [])),
                "evidence": s.get("evidence", [])[:5],
            }
            for s in steps
        ]
        prompt = (
            "Analyze this incident using only the retrieved evidence. Every cause must cite evidence IDs found below. Say when evidence is insufficient. Do not infer code or infrastructure details.\n"
            + json.dumps(
                {
                    "incident": incident,
                    "evidence": evidence[:40],
                    "tool_results": tool_summary,
                },
                default=str,
            )[:24000]
        )
        # Defense in depth only: telemetry producers should never put secrets in log fields.
        safe_prompt = re.sub(
            r"(?i)([\"']?(?:api[_-]?key|password|secret|access[_-]?token)[\"']?\s*:\s*[\"']?)[^\"',}\s]+",
            r"\1[REDACTED]",
            prompt,
        )
        interaction = self.client.interactions.create(
            model=self.model,
            input=safe_prompt,
            response_format={
                "type": "text",
                "mime_type": "application/json",
                "schema": schema,
            },
            generation_config={"temperature": 0, "max_output_tokens": 1200},
            timeout=10,
        )
        report = json.loads(interaction.output_text)
        valid_ids = {e["id"] for e in evidence}
        for cause in report.get("probable_root_causes", []):
            cause["evidence_ids"] = [
                eid for eid in cause.get("evidence_ids", []) if eid in valid_ids
            ]
            cause["confidence"] = max(0, min(1, float(cause.get("confidence", 0))))
            cause["confidence_label"] = "heuristic"
        report["provider"] = self.name
        return report


def get_provider():
    """Prefer Gemini when available; keep the core demo usable without external AI."""
    if os.getenv("GEMINI_API_KEY"):
        try:
            return GeminiProvider()
        # SDK/client setup is optional; keep the deterministic path available if it fails.
        except Exception:  # noqa: BLE001, S110
            pass
    return RuleBasedProvider()
