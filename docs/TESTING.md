# Tests and expected behavior

Backend tests cover API-key rejection, schema validation, ingestion of 30 deterministic database-timeout events, severity normalization, filtering, repeated-error grouping, trace correlation, persisted investigation structure, and evidence-backed fallback diagnosis. DemoCommerce tests cover health, normal order creation, timeout and payment simulations, reset, and unsafe global rollout versus safe canary health-gate outcomes.

Run backend tests from `backend` with `python -m pytest -q`. Run Java tests from `demo-commerce` with `mvn test`. For a manual end-to-end check, start Compose, open the dashboard, trigger database timeout, refresh after a short delay, and investigate. Expected: three ERROR events sharing a trace, one incident, a report citing stored event IDs, and a recorded fallback provider when no Gemini key is set.
