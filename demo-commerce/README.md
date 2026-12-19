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
- `POST /api/orders` creates an order and trace ID. If all simulated storage cells are unhealthy after a global rollout, it emits an error and returns 503. If only the canary cell is unhealthy, it emits a warning and serves the order using remaining capacity. The separate database-timeout scenario also returns 503. Otherwise, it stores the order in memory and emits an `INFO` event.
- `GET /api/orders/{id}` returns the stored order or 404.
- `POST /api/payments` returns success and an `INFO` event normally. When payment failure is active, it emits two payment errors and returns 500.

**Existing scenarios**

- `POST /demo/scenarios/database-timeout` turns on a database failure flag and emits three `ConnectionTimeoutException` errors with the same trace ID.
- `POST /demo/scenarios/payment-failure` turns on a payment flag and invokes the payment failure behavior.
- `POST /demo/scenarios/downstream-slow` emits a start warning, sleeps for a configured delay capped at three seconds, and emits two timeout errors if the delay exceeds the threshold. It then returns 504 or success.

**Rollout decision: global versus canary**

- `POST /demo/scenarios/unsafe-global-rollout` applies a simulated bad storage-agent update to all six cells. Each cell emits two failed health checks; all cells become unhealthy and orders return 503.
- `POST /demo/scenarios/safe-progressive-rollout` updates one canary cell. Its two health checks fail, so the rollout stops before updating the other five cells. Orders still work with reduced capacity.
- Both paths use one `AtomicInteger` to count unhealthy cells rather than six fake service objects. Their errors have matching scenario and exception values, so OpsPilot groups them into incidents.
- `POST /demo/scenarios/storage-recovered` resets the count and emits an informational event. Logs and incidents remain available for review.
- `POST /demo/scenarios/reset` clears all failure flags, but does not delete orders, logs, or incidents.

**Why use a controlled simulation?**

This makes the deployment decision repeatable without a real cloud system. The lesson is blast-radius control: a health gate stops the rollout after the canary fails. It does not reproduce Azure's host agent or prove that a real incident would have been prevented.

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

`@SpringBootTest` starts the Spring application context for the test. `@AutoConfigureMockMvc` supplies `MockMvc`, which sends in-process requests through Spring's routing and controller code without opening a real network port. `@Autowired` asks Spring to provide that test client; `@Test` marks each JUnit test method. The tests cover health, normal order creation, existing failure scenarios, global-rollout impact, and canary-gate recovery. Passing controller tests does not prove asynchronous forwarding to FastAPI or the Docker end-to-end flow.

## Endpoints at a glance

| Method | Route | Expected behavior |
|---|---|---|
| GET | `/api/health` | App health response |
| POST | `/api/orders` | Create an in-memory order, unless the database scenario is active or all storage cells are unhealthy |
| GET | `/api/orders/{id}` | Read an in-memory order |
| POST | `/api/payments` | Simulated payment success/failure |
| POST | `/demo/scenarios/database-timeout` | Activate connection timeout simulation |
| POST | `/demo/scenarios/payment-failure` | Activate payment failure simulation |
| POST | `/demo/scenarios/downstream-slow` | Simulate dependency latency |
| POST | `/demo/scenarios/unsafe-global-rollout` | Apply the simulated bad update to every cell |
| POST | `/demo/scenarios/safe-progressive-rollout` | Fail the canary health checks and halt the update |
| POST | `/demo/scenarios/storage-recovered` | Restore all simulated storage cells |
| POST | `/demo/scenarios/reset` | Clear all scenario flags |

## Run locally

Start the backend first with the same ingestion key configured in both services. Then run from this directory:

```sh
mvn spring-boot:run
```

For the complete two-service setup and dashboard demo steps, see the repository [README](../README.md). For the backend's storage and incident rule, see [backend/README.md](../backend/README.md).
