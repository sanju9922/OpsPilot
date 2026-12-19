# OpsPilot

OpsPilot is a local incident-investigation MVP. DemoCommerce (Spring Boot) emits structured application events and asynchronously forwards them to a separate FastAPI service. OpsPilot stores events in SQLite, groups repeated errors into incidents, retrieves evidence through bounded investigation tools, and returns a report from Gemini when configured or deterministic fallback otherwise. The dashboard is served by FastAPI.

## How the demo creates and detects incidents

DemoCommerce is a small simulated commerce application, not a production service connected to a real payment provider, database, or downstream system. Its order and payment endpoints return normal responses unless a demo scenario is triggered. The scenario routes deliberately generate failure-shaped behavior so the incident workflow can be demonstrated:

- **Database timeout** sets an in-memory failure flag and emits three `ERROR` events for a simulated connection-acquisition timeout. It returns HTTP 503. While the flag is set, later order creation also fails. Reset clears the flag.
- **Payment failure** sets a flag, emits two payment-processing `ERROR` events, and returns HTTP 500. Reset clears the flag.
- **Downstream slow** emits a warning, waits for the configured delay, then emits two timeout `ERROR` events and returns HTTP 504 when the delay exceeds the configured threshold.

These routes simulate runtime incidents; OpsPilot is **not** analyzing source code or using a static analyzer to decide that an issue exists. The backend decides an incident exists from ingested log data: by default, when at least two `ERROR` events match the same service, scenario, and exception type within a rolling ten-minute window. The threshold and window can be configured with `OPSPILOT_ERROR_THRESHOLD` and `OPSPILOT_INCIDENT_WINDOW_MINUTES`. Repeated events update one incident record rather than creating a separate incident for each event. Trace IDs are retained to connect related events.

## How log analysis and investigation work

The log-analysis path has distinct stages:

1. **Emit structured events.** DemoCommerce's `TelemetryService` creates JSON events with a timestamp, service name, severity, message, trace ID, scenario, exception type, and attributes. It writes the event to the service's local application log and sends it asynchronously to the backend. Forwarding is best effort, with a short timeout; the demo app does not retry failed sends.
2. **Validate and store.** FastAPI validates the event fields and allowed severity values, checks the `X-Opspilot-Api-Key` ingestion header, normalizes severity to uppercase, and stores the event in SQLite. Log queries can filter on service, severity, scenario, trace ID, time range, and keyword.
3. **Group errors into incidents.** On each stored `ERROR`, the backend counts matching events in its configured time window. A match is defined by service, scenario, and exception type (using `ApplicationError` when the exception is absent). If the count reaches the threshold, the backend creates or updates the corresponding open incident with its event count, first/last timestamps, and related trace IDs.
4. **Retrieve evidence for an investigation.** When requested, the backend gathers the incident timeline, error-frequency counts, events for a related trace, recent service error statistics, and related same-service logs. Each retrieval runs with a two-second timeout. The backend records the tool name, details, and returned evidence so the report can be inspected later.
5. **Produce an evidence-linked report.** If configured, Gemini receives the incident and a bounded set of retrieved log evidence and tool results, then returns a schema-constrained JSON report. The backend filters cited event IDs to IDs actually retrieved. If Gemini is not configured or fails, a rule-based fallback uses the scenario, exception, and stored events. The fallback and any displayed confidence are heuristic, not calibrated probabilities.

In short: **the demo service deliberately produces representative runtime failures; OpsPilot detects repeated errors from structured logs, gathers related evidence, and summarizes that evidence.** The issue signal comes from runtime telemetry and a deterministic threshold rule, not static code analysis or autonomous monitoring of a real system.

## Architecture and run

See [architecture](docs/ARCHITECTURE.md), [agent workflow](docs/AGENT_WORKFLOW.md), [deployment](docs/DEPLOYMENT.md), and [testing](docs/TESTING.md).

Prerequisites: Docker Compose, or Java 17+, Maven, and Python 3.11+ for separate runs. Python 3.13 works with the included dependencies.

```sh
cp .env.example .env
# Set a private local ingestion key in .env before sharing the host.
docker compose up --build
```

Open http://localhost:8000. Trigger **database timeout**, wait briefly for forwarding, then investigate the detected incident. The demo endpoint responds 503 by design. Payment failure returns 500; downstream slow emits a warning and timeout. Reset clears scenario flags. Demo routes are local simulation controls.

For independent processes, install `backend/requirements.txt`, run `uvicorn app.main:app --app-dir backend --port 8000` with `OPSPILOT_INGESTION_API_KEY`, then in `demo-commerce` run `mvn spring-boot:run` with the same API key and `OPSPILOT_INGESTION_URL=http://localhost:8000/api/v1/logs`.

Gemini is optional. Set `GEMINI_API_KEY` and `GEMINI_MODEL` on the backend only. Only incident fields and retrieved evidence are sent; credentials and environment variables are not. Without a key, deterministic mode identifies the scenario from stored evidence. Public dashboard access and demo controls are unauthenticated and intended for local demonstration only. The fallback estimates are heuristics, and no model output is a statistically calibrated probability.

## Limitations

This is a demonstrator, not a production monitoring platform. SQLite is a single-node store; the detector uses a simple configurable repeated-error threshold and 10-minute window. There is no user authentication, remediation, distributed tracing, or source-code inspection. Forwarding is best effort. The optional Gemini call is a final diagnosis over retrieved evidence; tool retrieval itself is controlled and bounded in the backend.
