# OpsPilot Project and Code Walkthrough

This guide explains the project in simple terms, then walks through the vocabulary, architecture, and code behavior. Read the vocabulary and end-to-end flow first. After that, use the file walkthroughs to connect each design choice to the code.

For the full per-file walkthroughs, see [backend/README.md](../backend/README.md) and [demo-commerce/README.md](../demo-commerce/README.md). The root [README](../README.md) is the demo runbook and project overview.

## 1. Terms to know first

| Term | Plain meaning | In OpsPilot |
|---|---|---|
| Service | A program that performs one job and can run separately | DemoCommerce creates telemetry; the FastAPI backend ingests and investigates it |
| API | A defined way for programs to communicate | Java sends HTTP requests to FastAPI; the dashboard also calls FastAPI |
| Endpoint / route | An HTTP URL plus a method that performs an action | `POST /api/v1/logs` ingests one event |
| HTTP status code | A number describing the result of an HTTP request | 200/201 means success; 503 means unavailable; 500/504 represent simulated failures |
| Telemetry | Data emitted by a running system about what it is doing | Structured log events from DemoCommerce |
| Structured log | A log represented as named fields rather than only a sentence | An event has `severity`, `trace_id`, `scenario`, and other fields |
| Severity | The importance level assigned to an event | `INFO`, `WARN`, and `ERROR` |
| Trace ID | An identifier used to connect events from one operation | Events emitted by one scenario request share a trace ID |
| Ingestion | Receiving data from another program | FastAPI receives DemoCommerce events at `/api/v1/logs` |
| Persistence | Saving data so it can be read later | SQLite stores events, incidents, investigations, steps, and findings |
| Schema / validation | Rules describing what data is accepted | Pydantic checks required event fields and allowed severity values |
| Incident | A grouped operational problem inferred from evidence | A repeated matching error group above the threshold |
| Detection rule | A deterministic condition used to flag a problem | At least two matching errors within the configured window by default |
| Correlation | Connecting related records using shared identifiers or attributes | Logs with the same trace ID can be inspected together |
| Orchestrator | Code that coordinates a sequence of operations | `investigate()` calls evidence retrieval tools and then a report provider |
| Evidence | Stored records that support a conclusion | Retrieved log events, identified by their event IDs |
| Provider / adapter | An implementation behind a common interface | Gemini and rule-based providers both produce investigation reports |
| Fallback | A simpler path used if an optional dependency is unavailable | Rule-based report generation when Gemini is absent or errors |
| Heuristic | A practical estimate or rule, not a proven statistical result | The fallback's confidence value is a heuristic |
| Timeout | A limit on how long an operation is allowed to wait | HTTP forwarding and investigation tools have short limits |
| Best effort | Try to complete an action, but don't make the primary action depend on it | Telemetry forwarding should not hold up the demo response |
| Idempotence | Repeating an operation does not create an unintended duplicate effect | Incident ID is stable for a service/scenario/exception tuple, so matching events update one record |
| Environment variable | Runtime configuration supplied outside the source code | API key, database path, Gemini key, and detection threshold |
| Container | An isolated packaged process with its dependencies | Docker runs the Java service and Python backend separately |
| Docker Compose | A tool to configure and run a group of containers | Starts both services, connects them, and mounts persistent database storage |
| Static analysis | Inspection of source code without running the program | OpsPilot does not use it to detect incidents |
| Runtime monitoring | Observing events produced while a program executes | This demo's incident signal comes from runtime telemetry |

## 2. The project in one minute

OpsPilot is a small incident-investigation demonstrator. DemoCommerce is a simulated Spring Boot commerce service. Its scenario endpoints deliberately create runtime failure behavior and emit structured telemetry. A separate FastAPI backend validates and stores those events in SQLite. When it receives enough matching errors within a time window, it creates or updates an incident. When asked to investigate, it retrieves related log evidence and returns a structured report. Gemini can write that report if configured; otherwise a deterministic rule-based provider uses the scenario and exception fields.

The important distinction: **the service simulates failures; the backend detects repeated errors from logs. There is no source-code scanner deciding that an issue exists.**

## 3. End-to-end request story

Take the database-timeout demo:

1. A user clicks the database-timeout control in the dashboard.
2. The dashboard calls the backend's demo proxy route.
3. The backend forwards the request to DemoCommerce.
4. DemoCommerce sets an in-memory failure flag and emits three `ERROR` events, all describing a simulated database connection timeout. These events share one trace ID.
5. For each event, `TelemetryService` logs JSON locally and asynchronously posts JSON to the backend with the ingestion key.
6. FastAPI validates each event, stores it in SQLite, and checks whether enough matching errors exist within the configured window.
7. Once the threshold is reached, the backend creates or updates one incident and stores its count, timestamps, exception type, and trace IDs.
8. The dashboard loads the incident. When the user requests investigation, the backend retrieves evidence, records investigation steps, asks the configured report provider for a diagnosis, and returns the report.

The scenario's HTTP 503 response is the simulated business failure. The incident is a separate backend record created from the received error events. If event forwarding fails, the demo response can still happen while OpsPilot misses some or all of the events; forwarding is best effort.

## 4. Recent Microsoft outage and its relationship to OpsPilot

Microsoft's [preliminary incident review for Azure Storage](https://azure.status.microsoft/en-us/status/history/?trackingId=YG6T-SK8) describes an incident that began on December 13, 2026, and was fully mitigated on December 14. Microsoft reported that an authorized internal security scan triggered a latent defect in the server Host Agent. When the agent stopped, affected servers were taken offline to protect customer data, which made some storage requests fail or become unavailable. Dependent Azure services were also affected; Microsoft reported no data durability risk.

Microsoft's response included pausing deployments, validating a recovery procedure on a small set of servers, and restoring affected servers in controlled batches. The review also describes progressive rollout of future scans, improved recovery automation, and a permanent Host Agent fix as follow-up actions.

OpsPilot uses the incident as context for a **synthetic application-level scenario**. DemoCommerce emits storage latency and error events for labeled application components. OpsPilot groups repeated errors and retrieves evidence. The project does not model the Host Agent defect, security scan, Azure regions or storage clusters, Microsoft's alerting, or its recovery procedure. The review says Microsoft's monitoring raised its first storage alert five minutes after reported customer impact began. This demo cannot claim earlier detection: OpsPilot only sees application events after they are emitted and successfully forwarded.

## 5. Why the project is split this way

- **DemoCommerce is the event source.** It makes the operational signal concrete and independent from the analysis code.
- **FastAPI is the ingestion and investigation service.** It owns validation, persistence, grouping, queries, and report orchestration.
- **SQLite keeps the demo self-contained.** It avoids requiring an external database, though it is not intended for high-scale multi-node production use.
- **The dashboard is a client.** It calls backend APIs and does not need the ingestion secret.
- **Detection is deterministic.** The grouping condition can be explained and reproduced without an LLM.
- **AI is an optional provider.** It is downstream of evidence retrieval, and a non-AI fallback keeps the core flow available offline.
- **Docker Compose makes the local environment repeatable.** It starts two services with known addresses and persistent SQLite storage.

## 6. Code walkthrough

### `demo-commerce/src/main/java/com/opspilot/demo/DemoCommerceApplication.java`

- `@SpringBootApplication` tells Spring Boot to configure the app and discover its components from this package.
- `@EnableAsync` enables Spring's asynchronous execution support. The telemetry sender itself uses Java's `HttpClient.sendAsync`, which also explicitly makes the forwarding request asynchronous.
- `main()` delegates startup to Spring Boot. This creates the application context and starts the embedded web server.

### `CommerceController.java`: the simulated application

- `@RestController` means methods map HTTP requests to Java methods and return response data as JSON.
- The controller receives `TelemetryService` through its constructor. This is constructor dependency injection: Spring supplies the service, which keeps telemetry logic out of endpoint methods.
- `demoDelayMs` and `timeoutThresholdMs` come from application configuration, with defaults of 1200 ms and 1000 ms.
- The three `AtomicBoolean` fields hold scenario flags in memory. Atomic booleans make reads and writes safe across request threads. They are not durable state and reset on process restart.
- `orders` is a concurrent in-memory map. It is a simple demo store, not a database.
- `GET /api/health` returns a small health response for DemoCommerce.
- `POST /api/orders` creates an order ID and trace ID. If the database-failure flag is set, it emits the database timeout errors and returns 503. Otherwise it puts a small order record in memory, emits an `INFO` event, and returns the order.
- `POST /api/payments` creates trace and transaction IDs. With the payment-failure flag set, it emits two matching `ERROR` events and returns 500. Without the flag it emits an `INFO` event and returns a successful payment response.
- `GET /api/orders/{id}` looks up an order in the in-memory map and returns either the order or 404.
- `dbTimeout()` emits three errors in a loop with one trace ID. Three events make it easy to cross the default detection threshold. The method then returns 503.
- `POST /demo/scenarios/database-timeout` sets the database failure flag and immediately invokes the timeout behavior.
- `POST /demo/scenarios/payment-failure` sets the payment flag and invokes the payment endpoint behavior.
- `POST /demo/scenarios/downstream-slow` emits a warning, sleeps for the configured delay (capped at three seconds), then compares delay to threshold. If the delay is too long, it emits two timeout errors and returns 504; otherwise it returns success.
- `POST /demo/scenarios/storage-degradation` activates the simulated shared-storage failure and emits six sample operations across component labels. Operations over the configured timeout threshold emit `StorageDependencyException` errors; faster operations emit success events. Since the error records share service, scenario, and exception fields, the existing deterministic detector groups them into an incident.
- While storage degradation is active, `POST /api/orders` returns 503 and emits another matching error. `POST /demo/scenarios/storage-recovered` clears the flag and emits an informational recovery event. It does not close the historical incident; this MVP has no incident resolution lifecycle.
- `POST /demo/scenarios/reset` clears the flags. It does not delete backend logs, incidents, or stored order data.

**Design reason:** the demo uses controlled failures instead of relying on unpredictable external outages. It can reliably demonstrate telemetry and incident grouping. The tradeoff is that it models a failure; it does not prove behavior against a real database or payment provider.

### `TelemetryService.java`: structured event creation and forwarding

- `@Service` registers this class as a Spring-managed component.
- `ObjectMapper` serializes the Java map into JSON.
- `ingestionUrl` and `apiKey` are injected from configuration, so deployment settings do not need to be hard-coded in Java.
- The `HttpClient` uses a one-second connection timeout.
- `emit()` creates a local event ID, then fills a map with timestamp, service name, severity, message, trace ID, scenario, exception, and attributes.
- It serializes the event for local application logging. Severity selects `log.error`, `log.warn`, or `log.info`.
- It then calls `forward(event)` and returns its event ID. The ID returned by the Java method is not included in the posted payload and is not the SQLite ID; the backend creates its own database ID.
- `forward()` skips sending if the URL is blank. Otherwise it serializes the event and builds a POST request with JSON content type and `X-Opspilot-Api-Key` header.
- `sendAsync()` avoids waiting for the backend response before returning to the business handler. Completion handlers log non-success status codes and network errors.
- The request has a two-second timeout. There is no retry queue or durable outbox, so a backend outage can lose telemetry.

**Design reason:** log forwarding should not add a long wait to the demo endpoint. The tradeoff is best-effort delivery instead of guaranteed delivery.

### `backend/app/main.py`: API, database, detection, and orchestration

#### Configuration and data validation

- Imports provide JSON serialization, environment settings, SQLite, UUIDs, time calculations, concurrency timeout handling, and FastAPI/Pydantic types.
- `ROOT` identifies the backend app directory. `DB_PATH` defaults to `backend/opspilot.db` and can be overridden.
- `API_KEY` is read from `OPSPILOT_INGESTION_API_KEY`. `ERROR_THRESHOLD` defaults to 2; `INCIDENT_WINDOW_MINUTES` defaults to 10.
- `TOOL_POOL` is a bounded four-worker thread pool for investigation operations.
- `LogEvent` defines the accepted incoming event shape. Required fields are timestamp, service, severity, message, and trace ID. Scenario, exception type, and attributes have defaults or can be absent.
- Field constraints cap lengths and reject empty required strings. `attributes` is a dictionary so scenario-specific metadata can vary.
- The severity validator uppercases values and accepts only the listed levels. Normalizing here makes later comparisons consistent.

#### Database helpers and schema

- `connect()` ensures the database parent directory exists, opens SQLite with a five-second lock wait, returns rows that can be accessed by column name, commits on success, rolls back on an exception, and always closes the connection.
- `init_db()` creates the tables if they do not exist. `log_events` stores telemetry. `incidents` stores grouped errors. `investigations` stores a report per run. `investigation_steps` stores each tool result. `findings` stores root-cause hypotheses.
- JSON-valued fields are stored as text because SQLite has no dedicated JSON column requirement in this implementation.
- Indexes on common lookup fields help time, service, severity, trace, incident status, and investigation queries.
- `row_event()` converts a SQLite row to a dictionary and decodes its attributes JSON before returning it through the API.

#### Ingestion and incident detection

- `store_event()` converts the validated Pydantic model to a dictionary, converts timestamp to UTC, normalizes severity, and assigns a backend event UUID.
- It inserts every event first. Non-error events stop there; only severity `ERROR` triggers incident counting.
- For an error, it chooses the exception name or `ApplicationError`, computes the rolling time cutoff, and queries events with matching service, scenario, severity, and exception since that cutoff.
- When the number of matching rows reaches the configured threshold, it creates a stable incident UUID from the service/scenario/exception tuple. The database upsert updates last-seen, event count, and related traces when that incident already exists.
- Related trace IDs are de-duplicated while preserving order. This lets incident details return all associated trace contexts.
- The incident ID is stable across time windows for a given tuple, while the count query is limited to the active time window. This means this MVP reuses an incident record for a recurring tuple rather than maintaining separate incident episodes.

**Design reason:** a simple deterministic grouping rule is easy to test and explain. It is not a sophisticated anomaly detector; it can group unrelated events that share the same tuple, and it does not apply a decay model or deduplication window beyond the query window.

#### Query functions

- `list_logs()` builds parameterized SQL filters for service, severity, scenario, trace, time bounds, and keyword. User values are supplied as SQL parameters, preventing them from being treated as SQL syntax.
- It clamps result count between 1 and 500 to bound responses.
- `incident_data()` loads one incident, decodes its trace list, then retrieves all events with those traces as evidence.
- `tool_search_logs()`, `tool_error_frequency()`, `tool_trace()`, `tool_service_health()`, and `tool_related_evidence()` are small retrieval/calculation functions used by the investigation workflow.
- `tool_error_frequency()` calculates counts grouped by service/severity/exception. `tool_service_health()` calculates counts from up to 500 recent matching service logs; it is a simple summary, not a full health monitor.
- `tool_related_evidence()` searches same-service logs using the incident exception as a keyword.

#### Investigation workflow

- `execute_tool()` submits one retrieval operation to the thread pool and waits at most two seconds. It records a timeout/failure step rather than crashing the whole investigation if an operation fails.
- A timeout on `.result()` does not forcibly stop the underlying Python thread. The timeout bounds how long the caller waits; the work may continue in the background.
- `investigate()` first loads incident details or returns 404 if no incident exists.
- It creates an investigation ID and collects timeline, error frequency, one related trace, service health, and related evidence. Each successful result is recorded with the tool name and description.
- It combines incident evidence and related logs, de-duplicating by event ID, then calls the provider.
- If provider execution raises, it calls the rule-based fallback and adds a note describing the failed Gemini reasoning path.
- Finally it persists the completed report, all steps, and each probable root cause as a finding, then returns them to the API caller.

**Design reason:** retrieval is separated into inspectable steps so the report can be traced back to evidence. The bounded pass prevents the model from freely calling arbitrary tools or running commands.

#### FastAPI routes

- `app = FastAPI(...)` creates the HTTP application and identifies it in API documentation.
- Static files are mounted at `/static`, and the root route returns the dashboard HTML.
- The startup hook initializes the SQLite schema.
- `GET /api/v1/health` reports API status and selected provider name.
- `POST /api/v1/logs` and `/api/v1/logs/batch` require the ingestion key, validate payloads, and store events. Batch input is capped at 100 items.
- `GET /api/v1/logs` exposes query filters with bounded limit validation.
- `GET /api/v1/incidents` lists incidents; `GET /api/v1/incidents/{id}` returns one incident and its evidence.
- `POST /api/v1/incidents/{id}/investigate` starts a synchronous investigation request.
- `GET /api/v1/investigations/{id}` returns the stored report and steps.
- `GET /api/v1/demo/{scenario}` is a proxy for one of the allowed scenario names. It translates a DemoCommerce HTTP error into a JSON response and returns 503 when that service cannot be reached.
- `GET /api/v1/overview` returns aggregate counts for the dashboard.

### `backend/app/providers.py`: optional report implementations

- `LLMProvider` is a small interface: implementations provide a name and an `investigate()` method.
- `RuleBasedProvider.investigate()` chooses a likely cause from the scenario field, collects IDs of error events, and returns a report-shaped dictionary. The confidence values are hand-set heuristics.
- `GeminiProvider.__init__()` creates the Google Gen AI client from the environment key and reads a configurable model name.
- `GeminiProvider.investigate()` defines a JSON response schema, limits evidence and prompt size, instructs the model to use only retrieved evidence, and requests a low-temperature response.
- A regex attempts to redact credential-like key/value fields in the prompt. This is defense in depth, not a guarantee that arbitrary sensitive text in log messages is removed. Avoid putting secrets in logs.
- After parsing the response, the code removes evidence IDs that are not in the retrieved set and clamps confidence to 0–1.
- `get_provider()` selects Gemini when a key is present and client construction succeeds; otherwise it returns the rule-based implementation.

**Design reason:** the shared provider shape keeps report generation swappable, and the fallback avoids requiring an external model for the core demo. The report should be presented as assistance based on logs, not a proven root cause.

### Dashboard, configuration, and packaging

- `backend/app/static/index.html` is the dashboard served by FastAPI. It displays backend data and scenario controls; it is a lightweight static client rather than a separate frontend build system.
- `application.properties` supplies defaults and maps environment variables into Spring configuration, including port, ingestion URL/key, demo delay, and timeout threshold.
- `pom.xml` defines the Java project, Spring Boot web and actuator dependencies, and test dependency. Maven handles compilation and packaging.
- `backend/requirements.txt` lists Python runtime and test dependencies. FastAPI provides the HTTP layer, Uvicorn runs it, Pydantic performs validation, and the Google Gen AI SDK supports the optional provider.
- The backend Dockerfile installs Python dependencies, copies the app, and starts Uvicorn listening on all container interfaces.
- The DemoCommerce Dockerfile uses a build stage with Maven, then copies the packaged JAR into a smaller Java runtime image. This is a multi-stage build: the final image need not contain Maven build tools.
- `docker-compose.yml` starts both containers, configures the backend URL for the demo proxy and the ingestion URL for the Java sender, shares the ingestion key, and mounts a named volume for SQLite data.

### Tests and what they demonstrate

- Backend tests check rejected/malformed events, valid ingestion, severity normalization, filtering, incident grouping, trace lookup, fallback report shape, evidence IDs, and persisted investigation retrieval.
- Java tests exercise the commerce endpoints and simulation behavior.
- Tests provide repeatability for the behavior they cover. They do not automatically prove the full Docker-to-dashboard network flow, Gemini invocation, production reliability, or guaranteed event delivery.

## 7. Engineering principles you can honestly claim

- **Separation of concerns:** scenario behavior, telemetry sending, API/storage, and report providers are separate modules.
- **Dependency injection:** Spring supplies `TelemetryService` and configuration to the controller.
- **Input validation:** Pydantic checks incoming event shape and severity; API limits bound batch and query sizes.
- **Parameterized queries:** SQL values are passed separately from SQL syntax.
- **Configuration outside code:** keys, URLs, database path, thresholds, and model are environment-configurable.
- **Failure isolation:** asynchronous best-effort forwarding prevents a telemetry call from holding the response open; report fallback handles missing/failed Gemini.
- **Bounded work:** payload counts, query limits, evidence limits, request timeouts, and tool timeouts constrain work.
- **Traceability:** trace IDs and evidence event IDs connect the diagnosis to source records.
- **Persistence:** SQLite records events and the steps/report used to investigate them.
- **Repeatability:** controlled scenarios and tests make the demo behavior easier to reproduce.
- **Containerization:** Compose gives the two services a repeatable local runtime and persistent data volume.

Be clear about the limits of each claim. For example, best-effort forwarding is not reliable delivery, and a timeout on a thread-pool future does not cancel its work.

## 8. Limitations and improvements to discuss

These are useful interview discussion points because they show engineering judgment:

- **Delivery:** add a durable outbox, retries with backoff, and duplicate-event handling if telemetry must not be lost.
- **Authentication:** protect the dashboard and demo routes; rotate ingestion credentials; fail startup when a production key is absent.
- **Storage/concurrency:** move to a server database and migrations for multi-instance use; SQLite is suitable for this local MVP.
- **Incident lifecycle:** define episode windows, resolve/close behavior, alerting, and grouping keys that avoid merging separate recurrences.
- **Investigation:** explicitly cancel or isolate timed-out work, cap total wall-clock time, and preserve stronger data provenance.
- **AI safety/quality:** redact sensitive fields before sending, validate all report fields more strictly, record model/version, and evaluate outputs against labeled cases. The current regex redaction is limited.
- **Operations:** add structured backend logs, metrics, tracing, health/readiness distinction, and deployment secrets management.
- **Testing:** add end-to-end Compose checks and test behavior under network failures, duplicate delivery, malformed provider responses, and concurrent ingestion.
- **UI/API security:** the demo dashboard and scenario routes are unauthenticated, so keep the application local and do not expose it publicly as-is.

## 9. Common project questions

**Is OpsPilot a static analyzer?**  
No. DemoCommerce runs scenario endpoints that emit runtime events. The backend detects repeated errors in those received events. It does not inspect source code.

**How does an event become an incident?**  
The backend stores every validated event. For `ERROR` events it counts recent events matching service, scenario, and exception. When that count meets the configured threshold, it creates or updates the incident record.

**Why use an LLM?**  
It can turn retrieved evidence into a readable hypothesis and recommended next steps. It is optional; deterministic grouping and the fallback still work without it. Its output is a hypothesis, not ground truth.

**How do you keep the investigation controlled?**  
The backend chooses a fixed set of retrieval operations, limits result sizes, uses per-tool timeouts, records the evidence, and validates cited IDs against retrieved events.

**What happens if the backend is down?**  
DemoCommerce logs a forwarding warning when the asynchronous request fails, but it does not retry or persist a send queue. The simulated business endpoint can still respond. This is an explicit MVP reliability limitation.

**What would you improve first for production?**  
I would start with authentication and secret management, durable telemetry delivery, a production database and migrations, and end-to-end tests. Then I would strengthen incident lifecycle and observability.

## 10. Short project explanation

> “I built OpsPilot as a local incident-investigation MVP with two services. DemoCommerce is a Spring Boot application that simulates a few controlled runtime failures and emits structured logs with trace IDs. The FastAPI backend authenticates and validates those events, stores them in SQLite, and groups repeated errors by service, scenario, and exception within a configurable time window. When I investigate an incident, the backend gathers a fixed set of related evidence and records each step. It then returns an evidence-linked report using Gemini if configured, or a rule-based fallback. I kept detection deterministic and AI optional so the incident signal is inspectable and the demo can run offline. The main production gaps are guaranteed event delivery, user authentication, and a more scalable persistent store.”

## 11. How to read the code

1. Memorize the one-minute explanation and the incident request story.
2. Learn the terms in section 1, especially telemetry, trace ID, ingestion, incident rule, evidence, fallback, and best effort.
3. Read `CommerceController.java` and `TelemetryService.java` to understand where events originate.
4. Read `LogEvent`, `store_event()`, and the API routes in `backend/app/main.py` to understand validation, persistence, and detection.
5. Read `investigate()` and `providers.py` to explain evidence and optional AI.
6. Review the limitations and improvement answers. Being precise about tradeoffs is stronger than claiming production readiness.
