package com.opspilot.demo;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Simulates commerce requests and controlled dependency failures for the OpsPilot demo.
 * Scenario state is intentionally in memory so each failure can be triggered and reset locally.
 */
@RestController
public class CommerceController {
    private static final int STORAGE_CELL_COUNT = 6;

    private final TelemetryService telemetry;
    private final long demoDelayMs;
    private final long timeoutThresholdMs;
    private final AtomicBoolean dbFailure = new AtomicBoolean();
    private final AtomicBoolean paymentFailure = new AtomicBoolean();
    // A count models remaining healthy capacity without creating six fake service instances.
    private final AtomicInteger unhealthyStorageCells = new AtomicInteger();
    private final Map<String, Map<String, Object>> orders = new ConcurrentHashMap<>();

    /** Spring injects the telemetry sender and runtime-configured simulation thresholds. */
    public CommerceController(
            TelemetryService telemetry,
            @Value("${opspilot.demo-delay-ms:1200}") long demoDelayMs,
            @Value("${opspilot.timeout-threshold-ms:1000}") long timeoutThresholdMs) {
        this.telemetry = telemetry;
        this.demoDelayMs = demoDelayMs;
        this.timeoutThresholdMs = timeoutThresholdMs;
    }

    /** Lets a local runner or container check that the demo service is responding. */
    @GetMapping("/api/health")
    public Map<String, String> health() {
        return Map.of("status", "UP", "service", "demo-commerce");
    }

    /** Creates an in-memory order unless all simulated storage cells are unhealthy. */
    @PostMapping("/api/orders")
    public ResponseEntity<?> createOrder() {
        String id = UUID.randomUUID().toString();
        String trace = UUID.randomUUID().toString();

        int unhealthyCells = unhealthyStorageCells.get();
        if (unhealthyCells == STORAGE_CELL_COUNT) {
            return storageUnavailable(trace, "unsafe-global-rollout");
        }
        if (unhealthyCells > 0) {
            telemetry.emit(
                    "WARN",
                    "Order served with reduced storage capacity",
                    trace,
                    "safe-progressive-rollout",
                    null,
                    Map.of(
                            "unhealthy_cells", unhealthyCells,
                            "healthy_cells", STORAGE_CELL_COUNT - unhealthyCells,
                            "simulated", true));
        }
        if (dbFailure.get()) {
            return dbTimeout(trace);
        }

        Map<String, Object> order = Map.of("id", id, "status", "CREATED");
        orders.put(id, order);
        telemetry.emit(
                "INFO", "Order created", trace, "normal", null, Map.of("order_id", id));
        return ResponseEntity.ok(order);
    }

    /** Returns a normal payment or a repeatable simulated provider decline. */
    @PostMapping("/api/payments")
    public ResponseEntity<?> payment() {
        String trace = UUID.randomUUID().toString();
        String transaction = UUID.randomUUID().toString();

        if (paymentFailure.get()) {
            for (int attempt = 1; attempt <= 2; attempt++) {
                telemetry.emit(
                        "ERROR",
                        "Payment processing failed for transaction",
                        trace,
                        "payment-failure",
                        "PaymentProcessingException",
                        Map.of(
                                "transaction_id", transaction,
                                "attempt", attempt,
                                "exception_message", "Simulated payment provider decline"));
            }
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(
                            Map.of(
                                    "error", "Payment processing failed",
                                    "transaction_id", transaction,
                                    "trace_id", trace));
        }

        telemetry.emit(
                "INFO",
                "Payment processed",
                trace,
                "normal",
                null,
                Map.of("transaction_id", transaction));
        return ResponseEntity.ok(Map.of("status", "PAID", "transaction_id", transaction));
    }

    /** Looks up an order created in this process; this is not a durable database read. */
    @GetMapping("/api/orders/{id}")
    public ResponseEntity<?> getOrder(@PathVariable String id) {
        if (orders.containsKey(id)) {
            return ResponseEntity.ok(orders.get(id));
        }
        return ResponseEntity.notFound().build();
    }

    /** Emits repeated timeout evidence so the backend's default incident threshold is met. */
    private ResponseEntity<?> dbTimeout(String trace) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            telemetry.emit(
                    "ERROR",
                    "Database connection acquisition timed out",
                    trace,
                    "database-timeout",
                    "ConnectionTimeoutException",
                    Map.of(
                            "service_name", "demo-commerce",
                            "attempt", attempt,
                            "exception_message", "Timed out waiting for a database connection"));
        }
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("error", "Database unavailable", "trace_id", trace));
    }

    /** Activates the database-failure flag and emits the first batch of timeout events. */
    @PostMapping("/demo/scenarios/database-timeout")
    public ResponseEntity<?> databaseTimeout() {
        dbFailure.set(true);
        return dbTimeout(UUID.randomUUID().toString());
    }

    /** Activates the payment flag and immediately demonstrates the resulting failure. */
    @PostMapping("/demo/scenarios/payment-failure")
    public ResponseEntity<?> triggerPaymentFailure() {
        paymentFailure.set(true);
        return payment();
    }

    /** Waits a bounded interval to model a slow dependency and emits latency/error telemetry. */
    @PostMapping("/demo/scenarios/downstream-slow")
    public ResponseEntity<?> downstreamSlow() throws InterruptedException {
        String trace = UUID.randomUUID().toString();
        long delay = demoDelayMs;
        long threshold = timeoutThresholdMs;

        telemetry.emit(
                "WARN",
                "Downstream request started",
                trace,
                "downstream-slow",
                null,
                Map.of("delay_ms", delay, "threshold_ms", threshold));
        Thread.sleep(Math.min(delay, 3000));

        if (delay > threshold) {
            for (int attempt = 1; attempt <= 2; attempt++) {
                telemetry.emit(
                        "ERROR",
                        "Downstream request exceeded timeout threshold",
                        trace,
                        "downstream-slow",
                        "DownstreamTimeoutException",
                        Map.of(
                                "attempt", attempt,
                                "delay_ms", delay,
                                "threshold_ms", threshold));
            }
            return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                    .body(Map.of("error", "Downstream timeout", "trace_id", trace));
        }

        return ResponseEntity.ok(Map.of("status", "OK"));
    }

    /** Updates every simulated storage cell at once, with no health gate between cells. */
    @PostMapping("/demo/scenarios/unsafe-global-rollout")
    public ResponseEntity<?> unsafeGlobalRollout() {
        return runStorageRollout("unsafe-global-rollout", false);
    }

    /** Updates one canary cell, checks health, and stops when its health checks fail. */
    @PostMapping("/demo/scenarios/safe-progressive-rollout")
    public ResponseEntity<?> safeProgressiveRollout() {
        return runStorageRollout("safe-progressive-rollout", true);
    }

    private ResponseEntity<?> runStorageRollout(String scenario, boolean progressive) {
        int cellsToUpdate = progressive ? 1 : STORAGE_CELL_COUNT;
        int failedCells = 0;

        for (int cell = 1; cell <= cellsToUpdate; cell++) {
            String trace = UUID.randomUUID().toString();

            // Two failed health checks make the synthetic defect observable to the incident rule.
            for (int check = 1; check <= 2; check++) {
                telemetry.emit(
                        "ERROR",
                        "Storage agent failed its post-update health check",
                        trace,
                        scenario,
                        "StorageAgentException",
                        Map.of(
                                "rollout_strategy", progressive ? "progressive" : "global",
                                "storage_cell", cell,
                                "health_check", check,
                                "simulated", true));
            }
            failedCells++;

            if (progressive) {
                telemetry.emit(
                        "WARN",
                        "Rollout halted after canary health checks failed",
                        trace,
                        scenario,
                        null,
                        Map.of(
                                "rollout_strategy", "progressive",
                                "updated_cells", cell,
                                "remaining_cells", STORAGE_CELL_COUNT - cell,
                                "simulated", true));
                break;
            }
        }

        unhealthyStorageCells.set(failedCells);
        int healthyCells = STORAGE_CELL_COUNT - failedCells;
        if (healthyCells == 0) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(
                            Map.of(
                                    "rollout_status", "completed_with_outage",
                                    "affected_cells", failedCells,
                                    "healthy_cells", healthyCells,
                                    "simulated", true));
        }

        return ResponseEntity.ok(
                Map.of(
                        "rollout_status", "halted_after_canary_failure",
                        "affected_cells", failedCells,
                        "healthy_cells", healthyCells,
                        "simulated", true));
    }

    /** Returns an order failure only when the simulated rollout leaves no healthy storage cells. */
    private ResponseEntity<?> storageUnavailable(String trace, String scenario) {
        telemetry.emit(
                "ERROR",
                "Order request failed because all storage cells are unhealthy",
                trace,
                scenario,
                "StorageAgentException",
                Map.of("healthy_cells", 0, "simulated", true));
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(
                        Map.of(
                                "error", "All storage cells unavailable",
                                "trace_id", trace,
                                "simulated", true));
    }

    /** Restores all simulated cells while preserving logs for later investigation. */
    @PostMapping("/demo/scenarios/storage-recovered")
    public Map<String, String> storageRecovered() {
        unhealthyStorageCells.set(0);
        telemetry.emit(
                "INFO",
                "Shared storage dependency restored in simulation",
                UUID.randomUUID().toString(),
                "storage-recovery",
                null,
                Map.of("dependency", "shared-storage", "simulated", true));
        return Map.of(
                "status", "storage simulation recovered",
                "note", "Historical logs and incidents remain available for investigation");
    }

    /** Clears all local scenario flags; it intentionally does not erase backend evidence. */
    @PostMapping("/demo/scenarios/reset")
    public Map<String, String> reset() {
        dbFailure.set(false);
        paymentFailure.set(false);
        unhealthyStorageCells.set(0);
        return Map.of("status", "reset");
    }
}
