# OpsPilot

OpsPilot is a local incident-investigation MVP. DemoCommerce (Spring Boot) emits structured application events and asynchronously forwards them to a separate FastAPI service. OpsPilot stores events in SQLite, groups repeated errors into incidents, retrieves evidence through bounded investigation tools, and returns a report from Gemini when configured or deterministic fallback otherwise. The dashboard is served by FastAPI.

## How the demo creates and detects incidents

DemoCommerce is a small simulated commerce application, not a production service connected to a real payment provider, database, or downstream system. Its order and payment endpoints return normal responses unless a demo scenario is triggered. The scenario routes deliberately generate failure-shaped behavior so the incident workflow can be demonstrated:

- **Database timeout** sets an in-memory failure flag and emits three `ERROR` events for a simulated connection-acquisition timeout. It returns HTTP 503. While the flag is set, later order creation also fails. Reset clears the flag.
- **Payment failure** sets a flag, emits two payment-processing `ERROR` events, and returns HTTP 500. Reset clears the flag.
- **Downstream slow** emits a warning, waits for the configured delay, then emits two timeout `ERROR` events and returns HTTP 504 when the delay exceeds the configured threshold.
- **Storage rollout comparison** simulates a bad storage-agent update. The unsafe strategy updates all six cells and makes orders unavailable. The safer strategy updates one canary cell, sees two failed health checks, and stops; the other five cells remain healthy and orders continue.

This is a deployment-control simulation, not a cloud integration. The six storage cells are a counter in one demo process, not six real services. It demonstrates how a canary and health gate can reduce blast radius; it does not prove this control would have prevented the real Azure incident.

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

For a full file-by-file explanation, start with the [backend code guide](backend/README.md) and [DemoCommerce code guide](demo-commerce/README.md). The [project and code walkthrough](docs/CODE_WALKTHROUGH.md) covers vocabulary, the end-to-end story, design rationale, limitations, and common project questions.

## Engineering decision demo: staged rollout and health gate

### The Microsoft outage that inspired the scenario

Microsoft's preliminary review describes an Azure Storage incident beginning on **December 13, 2026**. An authorized security scan triggered a latent defect in the server Host Agent. When the agent stopped, affected servers were taken offline to protect customer data. Storage requests failed and dependent services were affected. Microsoft reported no data durability risk. The review says Microsoft plans to roll out future scans progressively and follow safe deployment practices. See [Microsoft's preliminary incident review](https://azure.status.microsoft/en-us/status/history/?trackingId=YG6T-SK8).

The engineering decision to demonstrate is: **don't apply a risky change everywhere at once; apply it to a small canary, check health, and stop automatically when checks fail.** The demo models this decision. It does not connect to Azure, reproduce the Host Agent defect, or claim certainty about the counterfactual.

### How the project relates to that outage

| Microsoft incident | OpsPilot demonstration |
|---|---|
| A risky internal scan triggered a Host Agent defect that affected some storage servers. | A synthetic bad update makes a storage cell fail its health check. |
| The impact spread to services depending on affected storage. | The unsafe demo updates all six cells; the safe demo updates one canary and halts when its health checks fail. |
| Microsoft's review describes progressive rollout of future scans using safe deployment practices. | The demo shows the outcome of a canary gate: one simulated cell affected, five still healthy, order requests still succeeding. |

The safe path prevents a **system-wide outage in this simulation** by halting after the canary fails. In a real system, a canary only reduces risk if the failure is observable in the canary and the rollout gate responds before broader deployment. This is a plausible preventive control, not proof it would have prevented the Azure incident.

### Run the demonstration

To showcase the flow:

1. Choose **Reset all scenarios**.
2. Choose **Unsafe: update all six cells**. All six simulated storage cells fail their health checks; the action returns HTTP 503.
3. Choose **Try order after global update**. With no healthy cells left, order creation also returns 503.
4. Choose **Reset all scenarios** to restore a clean starting point.
5. Choose **Safer: canary with health gate**. One cell fails two health checks, the rollout halts, and the response reports one affected cell and five healthy cells.
6. Choose **Try order after canary**. The order succeeds using the remaining simulated capacity. Investigate the incident to see the failed canary checks and rollout-halted warning.

The number six represents a simple pool of equivalent storage cells. The shared `AtomicInteger` records how many are unhealthy. No cloud services or actual rollouts are created.

Prerequisites: Docker Compose, or Java 17+, Maven, and Python 3.11+ for separate runs. Python 3.13 works with the included dependencies.

```sh
cp .env.example .env
# Set a private local ingestion key in .env before sharing the host.
docker compose up --build
```

Open http://localhost:8000 and follow the staged-rollout comparison above. Events are forwarded asynchronously, so wait briefly before refreshing the incident and log lists. Demo routes are local simulation controls.

For independent processes, install `backend/requirements.txt`, run `uvicorn app.main:app --app-dir backend --port 8000` with `OPSPILOT_INGESTION_API_KEY`, then in `demo-commerce` run `mvn spring-boot:run` with the same API key and `OPSPILOT_INGESTION_URL=http://localhost:8000/api/v1/logs`.

Gemini is optional. Set `GEMINI_API_KEY` and `GEMINI_MODEL` on the backend only. Only incident fields and retrieved evidence are sent; credentials and environment variables are not. Without a key, deterministic mode identifies the scenario from stored evidence. Public dashboard access and demo controls are unauthenticated and intended for local demonstration only. The fallback estimates are heuristics, and no model output is a statistically calibrated probability.

## Limitations

This is a demonstrator, not a production monitoring platform. SQLite is a single-node store; the detector uses a simple configurable repeated-error threshold and 10-minute window. There is no user authentication, remediation, distributed tracing, or source-code inspection. Forwarding is best effort. The optional Gemini call is a final diagnosis over retrieved evidence; tool retrieval itself is controlled and bounded in the backend.
