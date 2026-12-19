# OpsPilot Backend: File-by-File Guide

This directory contains the Python/FastAPI side of OpsPilot. It receives telemetry from DemoCommerce, stores it, detects repeated errors, exposes APIs to the dashboard, and coordinates investigations.

## Backend request flow

```text
DemoCommerce --POST event + API key--> FastAPI --> SQLite
Dashboard   --GET/POST API request--> FastAPI --> SQLite
                                               --> evidence tools
                                               --> Gemini or rule fallback
```

The backend does not inspect DemoCommerce source code. It reasons over the structured event records it has received.

## Files

### `app/main.py` — API, storage, detection, investigation

This is the main backend file. It defines the request schema, SQLite access, event queries, incident rule, investigation tools, and HTTP endpoints.

**Configuration at module startup**

- `ROOT` finds the app directory; `DB_PATH` selects the SQLite file, with `OPSPILOT_DB_PATH` as an override.
- `API_KEY` reads the shared ingestion key. DemoCommerce sends the matching value in `X-Opspilot-Api-Key`.
- `ERROR_THRESHOLD` and `INCIDENT_WINDOW_MINUTES` default to two matching errors in ten minutes.
- `TOOL_POOL` is a four-worker executor used to bound investigation tool wait times.

**Event validation — `LogEvent`**

Pydantic validates incoming JSON before it reaches the database. Timestamp, service name, severity, message, and trace ID are required. Scenario defaults to `normal`, exception type is optional, and attributes is a flexible dictionary. Length constraints limit untrusted field sizes. The severity validator converts input to uppercase and rejects values outside the supported set.

The annotations have distinct jobs: `BaseModel` tells Pydantic that this class is a request/data model; `Field` declares defaults and constraints; `@field_validator` attaches validation to one field; and `@classmethod` lets the validator receive the class in the supported Pydantic style.

**Database — `connect()` and `init_db()`**

`connect()` creates the parent directory if needed, opens SQLite, returns named-column rows, commits when the block succeeds, rolls back on an exception, and always closes the connection. `init_db()` creates five tables if absent:

- `log_events`: the source telemetry records.
- `incidents`: grouped errors and their current count/timestamps/traces.
- `investigations`: one structured report for each investigation run.
- `investigation_steps`: the tool name, explanation, and evidence for each step.
- `findings`: root-cause hypotheses and the evidence IDs cited by each one.

JSON-like values are stored as JSON text. Indexes support common searches such as time, severity, service, trace, incident status, and investigation ID. `row_event()` decodes the attributes field when returning an event.

**Event storage and detection — `store_event()`**

1. Convert the validated model into a dictionary, normalize the timestamp to UTC, uppercase severity, and assign a backend UUID.
2. Insert every event into `log_events`.
3. If it is not an `ERROR`, finish without running incident detection.
4. For an error, count recent errors matching service name, scenario, and exception type. A missing exception is grouped as `ApplicationError`.
5. When the count reaches the threshold, create or update an incident. The incident ID is a stable UUID derived from the service/scenario/exception tuple, so repeated matching events update a record instead of creating one incident per log. Related trace IDs are deduplicated.

This is a deterministic threshold detector. It is not anomaly detection, a static analyzer, or an alerting system. A stable tuple ID also means separate recurrences of the same tuple can reuse the same incident record; the MVP does not model incident episodes or closure.

**Query and evidence functions**

- `list_logs()` builds optional filters for service, severity, scenario, trace ID, time bounds, and keyword. Values are parameterized rather than interpolated as SQL syntax. The result limit is clamped to 1–500.
- `incident_data()` reads an incident and retrieves logs whose trace IDs belong to it.
- `tool_error_frequency()` counts records grouped by service, severity, and exception.
- `tool_trace()` retrieves events with a requested trace ID.
- `tool_service_health()` summarizes recent event/error/warning counts from up to 500 events; it is a simple log summary, not a full health monitor.
- `tool_related_evidence()` searches same-service logs for the incident exception.

**Investigation — `execute_tool()` and `investigate()`**

`execute_tool()` runs a retrieval function in the thread pool and waits for at most two seconds. It records a timeout or failure as a step. A Python future timeout limits the caller's wait; it does not forcibly terminate a worker thread that is already running.

`investigate()` loads the incident or returns 404, then gathers the incident timeline, frequency counts, one trace, service summary, and related logs. It stores each tool result, combines evidence while deduplicating by event ID, and calls the selected provider. Finally, it persists the report, steps, and findings and returns them to the API caller. The workflow uses a fixed set of operations; the model cannot run arbitrary commands or select arbitrary tools.

**FastAPI routes**

| Route | Purpose |
|---|---|
| `GET /` | Serve the static dashboard. |
| `GET /api/v1/health` | Report backend status and provider name. |
| `POST /api/v1/logs` | Validate, authenticate, and store one event. |
| `POST /api/v1/logs/batch` | Store up to 100 events with the ingestion key. |
| `GET /api/v1/logs` | Search logs with bounded query parameters. |
| `GET /api/v1/incidents` | List grouped incidents. |
| `GET /api/v1/incidents/{id}` | Return an incident and trace-related evidence. |
| `POST /api/v1/incidents/{id}/investigate` | Run and persist an investigation. |
| `GET /api/v1/investigations/{id}` | Return a saved report and investigation steps. |
| `POST /api/v1/demo/{scenario}` | Proxy an allowlisted local scenario/order action to DemoCommerce. |
| `GET /api/v1/overview` | Return dashboard summary counts. |

The demo proxy uses an explicit mapping from accepted names to known DemoCommerce paths; it does not accept an arbitrary URL from the caller. It translates a DemoCommerce HTTP error into a normal JSON response containing the original status code. The dashboard calls it with POST because scenario controls change state; POST communicates that side effect more accurately than GET.

FastAPI's `@app.get()` and `@app.post()` decorators register functions as routes and select the HTTP method. The method matters: GET is for reading; POST is used for ingestion, investigation creation, and state-changing demo controls. `Header` binds a request header to the ingestion-key parameter, `Query` applies bounds to a query parameter, and `Body(max_length=100)` caps batch size. FastAPI uses these declarations for validation and generated API documentation. The startup decorator initializes the database before requests are handled.

### `app/providers.py` — report strategies

`LLMProvider` defines the shared `investigate()` contract. `RuleBasedProvider` maps known scenario values to a likely cause and cites IDs of retrieved error events. `GeminiProvider` builds a schema-constrained JSON request from incident data, retrieved events, and tool summaries. It bounds evidence/prompt size, asks the model to use the evidence, filters returned evidence IDs to known event IDs, and clamps confidence into the 0–1 range. `get_provider()` selects Gemini if its key and client setup are available, otherwise the rule-based provider.

The Gemini prompt has a regex that attempts to redact credential-like fields, but this is not comprehensive secret detection. Do not put secrets in telemetry. The fallback's confidence is a heuristic, not a calibrated probability.

### `app/static/index.html` — dashboard client

This file combines HTML structure, CSS styling, and browser JavaScript. The page displays overview counts, incident rows, log filters, demo controls, and investigation reports.

- `api()` performs a fetch and turns non-success responses into errors.
- `load()` requests overview, incidents, and health in parallel, then refreshes logs.
- `loadLogs()` sends service/severity filters and renders returned rows.
- `trigger()` calls the backend demo proxy and displays the downstream status.
- `investigate()` posts to the incident investigation route and renders the report and tool steps.
- `esc()` HTML-escapes interpolated strings before inserting API data into the page, reducing markup/script injection risk in the rendered content.
- `evidenceItems()` normalizes evidence values so the renderer can handle arrays and single values.

The storage scenario's message explicitly says it is local and does not connect to Azure. Dashboard and demo routes are unauthenticated, so keep this demonstration local unless access controls are added.

### `app/__init__.py` — package marker

This file is intentionally empty. It marks `app` as a Python package so modules can be imported as `app.main` and `app.providers`.

### `tests/test_api.py` — backend behavior checks

The helper creates a temporary SQLite database and configures a test API key. The tests cover API-key rejection, malformed/severity validation, unavailable DemoCommerce proxy handling, batch ingestion, filtering, incident grouping, trace lookup, fallback report evidence, investigation persistence, and severity normalization. The tests are a specification of covered behavior, but do not by themselves prove Docker end-to-end delivery, Gemini operation, or production reliability.

### `requirements.txt` — Python dependencies

FastAPI provides HTTP routes and validation integration; Uvicorn runs the API; pytest and HTTPX support the test suite; `google-genai` supports the optional Gemini provider. SQLite and the Python standard library are used directly without an additional ORM.

### `Dockerfile` — backend image

The image starts from Python 3.13 slim, installs the requirements, copies the app, sets a default database path, exposes port 8000, and runs Uvicorn bound to `0.0.0.0` so other containers can reach it. Docker Compose mounts persistent storage at `/data`.

## Shared-storage demo: what is actually simulated?

`storage-degradation` emits six synthetic events with operation latency fields. At the default one-second threshold, the latencies result in one warning, one success, and four errors. The errors use `shared-storage-degradation` and `StorageDependencyException`, so the existing incident rule groups them. The `component` attribute labels order/inventory/checkout activity; those are not separate servers or independently deployed services. The state flag makes later order creation return 503 until the recovery action clears it. Recovery emits an `INFO` event but does not close the historical incident.

This illustrates application-level symptoms inspired by a public cloud incident. It does not reproduce cloud host agents, regions, storage replication, or Azure's recovery process, and does not show that OpsPilot would have detected the real provider incident earlier.

## Run

From the repository root, configure `.env` from `.env.example`, set a private non-default ingestion key, and run:

```sh
docker compose up --build
```

Open `http://localhost:8000`, reset scenarios, trigger shared storage degradation, try an order while degraded, investigate, restore the simulation, and try an order again. See the root [README](../README.md) for the full demo sequence and the [project/code walkthrough](../docs/CODE_WALKTHROUGH.md) for the architecture, terminology, and explanation of the end-to-end flow.
