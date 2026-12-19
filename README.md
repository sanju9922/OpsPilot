# OpsPilot

OpsPilot is a local incident-investigation MVP. DemoCommerce (Spring Boot) emits structured application events and asynchronously forwards them to a separate FastAPI service. OpsPilot stores events in SQLite, groups repeated errors into incidents, retrieves evidence through bounded investigation tools, and returns a report from Gemini when configured or deterministic fallback otherwise. The dashboard is served by FastAPI.

## How the demo creates and detects incidents

DemoCommerce is a small simulated commerce application, not a production service connected to a real payment provider, database, or downstream system. Its order and payment endpoints return normal responses unless a demo scenario is triggered. The scenario routes deliberately generate failure-shaped behavior so the incident workflow can be demonstrated:

- **Database timeout** sets an in-memory failure flag and emits three `ERROR` events for a simulated connection-acquisition timeout. It returns HTTP 503. While the flag is set, later order creation also fails. Reset clears the flag.
- **Payment failure** sets a flag, emits two payment-processing `ERROR` events, and returns HTTP 500. Reset clears the flag.
- **Downstream slow** emits a warning, waits for the configured delay, then emits two timeout `ERROR` events and returns HTTP 504 when the delay exceeds the configured threshold.
- **Shared storage degradation** is an Azure-outage-inspired local simulation. It emits a mix of successful and slow/failed operations for labeled `orders-api`, `inventory-api`, and `checkout-api` components, all dependent on a simulated shared-storage service. The errors share a scenario and exception type so OpsPilot groups them into an incident. While degradation is active, new order requests fail. **Restore simulated storage** clears the failure flag and emits a recovery event; it leaves the logs and incident available for review.

The shared-storage scenario represents application-level symptoms such as intermittent dependency failures and increased latency. It does not connect to Azure, implement cloud storage, reproduce Azure's Host Agent behavior, or model a real multi-region outage. It is useful for demonstrating how application telemetry can surface dependency symptoms, not for claiming OpsPilot would have prevented or detected the real Azure incident earlier.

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

## Shared-storage outage-inspired demo

### The Microsoft outage that inspired the scenario

Microsoft's preliminary review describes an Azure Storage incident that began on **December 13, 2026** and was fully mitigated by **December 14**. A latent defect in the per-server Host Agent was triggered by an authorized internal security scan. When the agent stopped, the platform took affected servers offline as a data-protection measure, so some storage requests failed or became unavailable. Dependent Azure services were also affected. Microsoft reported no data durability risk. Its response included pausing deployments, validating a recovery procedure on a small set of servers, and then restoring affected servers in controlled batches. See [Microsoft's preliminary incident review](https://azure.status.microsoft/en-us/status/history/?trackingId=YG6T-SK8) for its timeline, impact, findings, and remediation actions.

The outage is the **inspiration and context**, not something OpsPilot ingests or reproduces. This project includes a local scenario for similar application-level symptoms: a shared dependency becomes slow or unavailable, and dependent operations emit errors. The demo does not connect to Azure or reproduce its Host Agent, security scan, storage clusters, regions, or recovery process.

### How the project relates to that outage

| Microsoft incident | OpsPilot demonstration |
|---|---|
| A storage infrastructure component stopped serving some requests. | DemoCommerce emits synthetic storage-operation events with latency, success, and failure outcomes. |
| Other services depending on the affected storage saw impact. | Events are labeled with simulated `orders-api`, `inventory-api`, and `checkout-api` components. These are attributes in one demo service, not three deployed services. |
| Microsoft monitoring raised alerts and responders used a validated recovery procedure. | OpsPilot groups repeated application errors and gathers logs for investigation. It does not page responders or perform infrastructure recovery. |
| Microsoft paused deployments, then restored servers in controlled batches. | The dashboard's recovery control clears a local in-memory failure flag. It does not perform a cloud recovery or close the stored incident. |

The demo demonstrates how application-level telemetry can help identify and investigate symptoms. It does **not** prove that OpsPilot would have detected the real Azure incident earlier or prevented it. The incident report says Microsoft's own monitoring alerted five minutes after reported customer impact began; OpsPilot only sees events that an application emits and successfully forwards.

### Run the demonstration

To showcase the flow:

1. Choose **Reset all scenarios**.
2. Choose **Trigger shared storage degradation**. DemoCommerce emits six synthetic storage operations across `orders-api`, `inventory-api`, and `checkout-api` component labels. At default settings, they generate one warning, one success, and four errors.
3. Choose **Try order during degradation**. The active in-memory failure flag makes the order request return 503 and emits another related error.
4. Refresh the incidents and investigate the shared-storage incident. Expand tool steps to review log evidence, component labels, latencies, and trace IDs.
5. Choose **Restore simulated storage**, then **Try order after recovery**. The order succeeds again; the earlier events and incident remain available for review.

The three component names are labels in synthetic telemetry, not separate running services. The scenario demonstrates application-level symptom detection and investigation; it does not prove OpsPilot would have prevented or detected the real Azure incident earlier.

Prerequisites: Docker Compose, or Java 17+, Maven, and Python 3.11+ for separate runs. Python 3.13 works with the included dependencies.

```sh
cp .env.example .env
# Set a private local ingestion key in .env before sharing the host.
docker compose up --build
```

Open http://localhost:8000 and follow the shared-storage demo sequence above. Events are forwarded asynchronously, so wait briefly before refreshing the incident and log lists. Demo routes are local simulation controls.

For independent processes, install `backend/requirements.txt`, run `uvicorn app.main:app --app-dir backend --port 8000` with `OPSPILOT_INGESTION_API_KEY`, then in `demo-commerce` run `mvn spring-boot:run` with the same API key and `OPSPILOT_INGESTION_URL=http://localhost:8000/api/v1/logs`.

Gemini is optional. Set `GEMINI_API_KEY` and `GEMINI_MODEL` on the backend only. Only incident fields and retrieved evidence are sent; credentials and environment variables are not. Without a key, deterministic mode identifies the scenario from stored evidence. Public dashboard access and demo controls are unauthenticated and intended for local demonstration only. The fallback estimates are heuristics, and no model output is a statistically calibrated probability.

## Limitations

This is a demonstrator, not a production monitoring platform. SQLite is a single-node store; the detector uses a simple configurable repeated-error threshold and 10-minute window. There is no user authentication, remediation, distributed tracing, or source-code inspection. Forwarding is best effort. The optional Gemini call is a final diagnosis over retrieved evidence; tool retrieval itself is controlled and bounded in the backend.
