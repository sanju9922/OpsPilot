# DemoCommerce: File-by-File Guide

DemoCommerce is the Java/Spring Boot event source in OpsPilot. It acts like a tiny commerce service and has routes that deliberately simulate normal requests and failures. It sends structured telemetry to the Python backend. It uses in-memory data and flags; it is not a production commerce system.

## How this service fits into OpsPilot

```text
Dashboard -> FastAPI demo proxy -> DemoCommerce scenario route
                                      |
                               TelemetryService
                          local JSON log + async POST
                                      |
                                      v
                                 FastAPI API
```

The service responds to the simulated business request independently of telemetry delivery. Forwarding is asynchronous and best effort, so a request can fail while OpsPilot receives only some or none of its logs.

## Java source files

### `src/main/java/com/opspilot/demo/DemoCommerceApplication.java` — application startup

- `@SpringBootApplication` combines Spring Boot configuration, auto-configuration, and component scanning. It lets Spring discover the controller and telemetry service and configures the embedded web server.
- Telemetry forwarding uses Java's `HttpClient.sendAsync()`, which is asynchronous without Spring's `@Async` support. The app does not need `@EnableAsync` for this client.
- `main()` invokes `SpringApplication.run`, which creates the Spring application context and starts the embedded HTTP server.

### `src/main/java/com/opspilot/demo/CommerceController.java` — business and simulation routes

`@RestController` tells Spring to treat this class as an HTTP controller whose returned values are written to the response (as JSON for these maps). `@GetMapping` binds a method to a read-style GET route; `@PostMapping` binds a method to a POST action. `@PathVariable` takes the `{id}` part of a URL and passes it to `getOrder()`.

Spring injects `TelemetryService` through the constructor. Constructor injection makes the dependency explicit and easier to replace in tests. `@Value` injects configuration values for the demo delay and timeout threshold; the values after `:` are defaults. The order map is a concurrent in-memory store. The scenario flags are `AtomicBoolean`s so reads and writes are safe across request threads; they reset when the process restarts.

**Normal routes**

- `GET /api/health` returns a basic health status.
- `POST /api/orders` creates an order and trace ID. If shared storage is degraded, it emits a storage-dependency error and returns 503. If the separate database-timeout scenario is active, it emits three connection timeout errors and returns 503. Otherwise, it stores a small order in memory, emits an `INFO` event, and returns the order.
- `GET /api/orders/{id}` returns the stored order or 404.
- `POST /api/payments` returns success and an `INFO` event normally. When payment failure is active, it emits two payment errors and returns 500.

**Existing scenarios**

- `POST /demo/scenarios/database-timeout` turns on a database failure flag and emits three `ConnectionTimeoutException` errors with the same trace ID.
- `POST /demo/scenarios/payment-failure` turns on a payment flag and invokes the payment failure behavior.
- `POST /demo/scenarios/downstream-slow` emits a start warning, sleeps for a configured delay capped at three seconds, and emits two timeout errors if the delay exceeds the threshold. It then returns 504 or success.

**Shared storage scenario**

- `POST /demo/scenarios/storage-degradation` turns on the storage flag and creates six synthetic operation records. Component labels cycle through `orders-api`, `inventory-api`, and `checkout-api`. These labels describe simulated callers in event attributes; they are not actual independent services.
- Each event includes the shared dependency name, component, operation number, latency, and `simulated=true` attribute. Each operation gets a separate trace ID because it represents a separate request.
- If latency is greater than the configured timeout threshold, it emits `ERROR` with `StorageDependencyException`. If latency is elevated but under threshold, it emits `WARN`; otherwise it emits `INFO`.
- Default latencies with a 1000 ms threshold are 900, 1450, 2300, 260, 1750, and 2100 ms. They intentionally yield a warning, a quick success, and four errors. The endpoint returns 503 to represent degraded service.
- `storageUnavailable()` handles order requests while the flag is active. It emits an error with the same service/scenario/exception grouping fields and returns 503.
- `POST /demo/scenarios/storage-recovered` clears the storage flag and emits an informational recovery event. The logs and incident are retained for review. There is no incident-close state in this MVP.
- `POST /demo/scenarios/reset` clears all failure flags, but does not delete orders, logs, or incidents.

**Why use a controlled simulation?**

It makes the behavior repeatable for a demo without requiring a real cloud storage outage. It lets you show how observable application symptoms flow into incident detection. It does not reproduce Azure's host agent, storage cluster, multi-region behavior, or recovery procedure.

### `src/main/java/com/opspilot/demo/TelemetryService.java` — event creation and send

- `@Service` registers this class as a Spring-managed business service so Spring can inject it into the controller.
- Constructor parameters receive the JSON `ObjectMapper`, ingestion URL, and shared API key. The URL/key come from configuration, rather than being hard-coded.
- A Java `HttpClient` is configured with a one-second connection timeout.
- `emit()` creates an event map with timestamp, service name, severity, message, trace ID, scenario, exception type, and attributes.
- It writes the serialized event to the Java application's local logs at an appropriate severity.
- It calls `forward()` without waiting for delivery. The backend assigns the event ID used for SQLite storage and investigation evidence.
- `forward()` skips a blank URL, serializes JSON, sets the JSON content type and `X-Opspilot-Api-Key`, and sends the request with `sendAsync()` and a two-second request timeout.
- Completion callbacks log non-2xx responses or network errors. There is no retry policy, durable queue, or outbox, so delivery is best effort.

**Engineering tradeoff:** asynchronous sending avoids blocking the simulated business response on OpsPilot. The cost is that events can be lost during network/backend failures.

## Configuration and build files

### `src/main/resources/application.properties`

This maps environment variables to Spring settings. It configures port 8080, the backend ingestion URL, API key, demo delay, and timeout threshold. Defaults support a local run. In Docker Compose, the service URL and secret are passed through the container environment.

### `pom.xml`

This is the Maven project manifest. It identifies the group/artifact/version, imports Spring Boot parent configuration, sets the Java source compatibility to 17, and includes Spring Web, Actuator, and Spring Boot Test. The Spring Boot Maven plugin packages an executable JAR. The Docker build image uses Java 21, which can run the Java 17-targeted bytecode.

### `Dockerfile`

This uses a multi-stage build. The Maven/Temurin build stage compiles and packages the app. The final image contains only a Java runtime and the packaged JAR, rather than the full Maven toolchain. Port 8080 is exposed and the JAR is the container entry point.

### `src/test/java/com/opspilot/demo/CommerceControllerTest.java`

`@SpringBootTest` starts the Spring application context for the test. `@AutoConfigureMockMvc` supplies `MockMvc`, which sends in-process requests through Spring's routing and controller code without opening a real network port. `@Autowired` asks Spring to provide that test client; `@Test` marks each JUnit test method. The tests cover health, normal order creation, database timeout/reset, payment failure/reset, downstream timeout, and the shared-storage degradation → failed order → recovery → successful order sequence. Passing controller tests does not prove asynchronous forwarding to FastAPI or the Docker end-to-end flow.

## Endpoints at a glance

| Method | Route | Expected behavior |
|---|---|---|
| GET | `/api/health` | App health response |
| POST | `/api/orders` | Create an in-memory order, unless a database/storage failure flag is active |
| GET | `/api/orders/{id}` | Read an in-memory order |
| POST | `/api/payments` | Simulated payment success/failure |
| POST | `/demo/scenarios/database-timeout` | Activate connection timeout simulation |
| POST | `/demo/scenarios/payment-failure` | Activate payment failure simulation |
| POST | `/demo/scenarios/downstream-slow` | Simulate dependency latency |
| POST | `/demo/scenarios/storage-degradation` | Emit synthetic shared storage symptoms and activate order failure |
| POST | `/demo/scenarios/storage-recovered` | Restore simulated storage behavior |
| POST | `/demo/scenarios/reset` | Clear all scenario flags |

## Run locally

Start the backend first with the same ingestion key configured in both services. Then run from this directory:

```sh
mvn spring-boot:run
```

For the complete two-service setup and dashboard demo steps, see the repository [README](../README.md). For the backend's storage and incident rule, see [backend/README.md](../backend/README.md).
