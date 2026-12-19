package com.opspilot.demo;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final TelemetryService telemetry;
    private final long demoDelayMs;
    private final long timeoutThresholdMs;
    private final AtomicBoolean dbFailure = new AtomicBoolean();
    private final AtomicBoolean paymentFailure = new AtomicBoolean();
    private final AtomicBoolean storageDegraded = new AtomicBoolean();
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

    /** Creates an in-memory order unless one of the simulated storage failures is active. */
    @PostMapping("/api/orders")
    public ResponseEntity<?> createOrder() {
        String id = UUID.randomUUID().toString();
        String trace = UUID.randomUUID().toString();

        if (storageDegraded.get()) {
            return storageUnavailable(trace, "orders-api");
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

    /**
     * Activates shared-storage degradation and emits mixed outcomes across labeled app components.
     * The component labels are telemetry only; they are not separate deployed services.
     */
    @PostMapping("/demo/scenarios/storage-degradation")
    public ResponseEntity<?> storageDegradation() {
        storageDegraded.set(true);
        String scenario = "shared-storage-degradation";
        String[] components = {
            "orders-api", "inventory-api", "checkout-api",
            "orders-api", "inventory-api", "checkout-api"
        };
        long warningLatencyMs = Math.max(1, timeoutThresholdMs * 9 / 10);
        long[] latencyMs = {
            warningLatencyMs,
            timeoutThresholdMs + 450,
            timeoutThresholdMs + 1300,
            260,
            timeoutThresholdMs + 750,
            timeoutThresholdMs + 1100
        };

        for (int operation = 0; operation < components.length; operation++) {
            String trace = UUID.randomUUID().toString();
            Map<String, Object> attributes =
                    Map.of(
                            "dependency", "shared-storage",
                            "component", components[operation],
                            "operation", operation + 1,
                            "latency_ms", latencyMs[operation],
                            "simulated", true);

            if (latencyMs[operation] > timeoutThresholdMs) {
                telemetry.emit(
                        "ERROR",
                        "Shared storage request failed or exceeded its timeout",
                        trace,
                        scenario,
                        "StorageDependencyException",
                        attributes);
            } else if (latencyMs[operation] > timeoutThresholdMs * 3 / 4) {
                telemetry.emit(
                        "WARN",
                        "Shared storage request completed with elevated latency",
                        trace,
                        scenario,
                        null,
                        attributes);
            } else {
                telemetry.emit(
                        "INFO",
                        "Shared storage request completed",
                        trace,
                        scenario,
                        null,
                        attributes);
            }
        }

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(
                        Map.of(
                                "error", "Shared storage dependency is degraded",
                                "mode", "intermittent failures and elevated latency",
                                "simulated", true));
    }

    /** Applies the active storage failure to a real demo order request. */
    private ResponseEntity<?> storageUnavailable(String trace, String component) {
        telemetry.emit(
                "ERROR",
                "Order request failed because shared storage is degraded",
                trace,
                "shared-storage-degradation",
                "StorageDependencyException",
                Map.of("dependency", "shared-storage", "component", component, "simulated", true));
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(
                        Map.of(
                                "error", "Order storage unavailable",
                                "trace_id", trace,
                                "simulated", true));
    }

    /** Restores simulated order behavior while preserving logs for later investigation. */
    @PostMapping("/demo/scenarios/storage-recovered")
    public Map<String, String> storageRecovered() {
        storageDegraded.set(false);
        telemetry.emit(
                "INFO",
                "Shared storage dependency restored in simulation",
                UUID.randomUUID().toString(),
                "shared-storage-degradation",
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
        storageDegraded.set(false);
        return Map.of("status", "reset");
    }
}
