package com.opspilot.demo;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
public class CommerceController {
    private final TelemetryService telemetry; private final long demoDelayMs, timeoutThresholdMs; private final AtomicBoolean dbFailure=new AtomicBoolean(), paymentFailure=new AtomicBoolean(), downstreamSlow=new AtomicBoolean(), storageDegraded=new AtomicBoolean();
    private final Map<String,Map<String,Object>> orders=new java.util.concurrent.ConcurrentHashMap<>();
    public CommerceController(TelemetryService telemetry, @Value("${opspilot.demo-delay-ms:1200}") long demoDelayMs, @Value("${opspilot.timeout-threshold-ms:1000}") long timeoutThresholdMs) { this.telemetry=telemetry;this.demoDelayMs=demoDelayMs;this.timeoutThresholdMs=timeoutThresholdMs; }
    @GetMapping("/api/health") public Map<String,String> health() { return Map.of("status","UP","service","demo-commerce"); }
    @PostMapping("/api/orders") public ResponseEntity<?> createOrder() { String id=UUID.randomUUID().toString(),trace=UUID.randomUUID().toString(); if(storageDegraded.get()) return storageUnavailable(trace,"orders-api"); if(dbFailure.get()) return dbTimeout(trace); Map<String,Object> order=Map.of("id",id,"status","CREATED");orders.put(id,order);telemetry.emit("INFO","Order created",trace,"normal",null,Map.of("order_id",id));return ResponseEntity.ok(order); }
    @PostMapping("/api/payments") public ResponseEntity<?> payment() { String trace=UUID.randomUUID().toString(),transaction=UUID.randomUUID().toString(); if(paymentFailure.get()){for(int attempt=1;attempt<=2;attempt++)telemetry.emit("ERROR","Payment processing failed for transaction",trace,"payment-failure","PaymentProcessingException",Map.of("transaction_id",transaction,"attempt",attempt,"exception_message","Simulated payment provider decline"));return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error","Payment processing failed","transaction_id",transaction,"trace_id",trace));} telemetry.emit("INFO","Payment processed",trace,"normal",null,Map.of("transaction_id",transaction));return ResponseEntity.ok(Map.of("status","PAID","transaction_id",transaction)); }
    @GetMapping("/api/orders/{id}") public ResponseEntity<?> getOrder(@PathVariable String id) { return orders.containsKey(id)?ResponseEntity.ok(orders.get(id)):ResponseEntity.notFound().build(); }
    private ResponseEntity<?> dbTimeout(String trace) { for(int i=0;i<3;i++) telemetry.emit("ERROR","Database connection acquisition timed out",trace,"database-timeout","ConnectionTimeoutException",Map.of("service_name","demo-commerce","attempt",i+1,"exception_message","Timed out waiting for a database connection"));return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error","Database unavailable","trace_id",trace)); }
    @PostMapping("/demo/scenarios/database-timeout") public ResponseEntity<?> databaseTimeout() { dbFailure.set(true);return dbTimeout(UUID.randomUUID().toString()); }
    @PostMapping("/demo/scenarios/payment-failure") public ResponseEntity<?> triggerPaymentFailure() { paymentFailure.set(true);return payment(); }
    @PostMapping("/demo/scenarios/downstream-slow") public ResponseEntity<?> downstreamSlow() throws InterruptedException { downstreamSlow.set(true);String trace=UUID.randomUUID().toString();long delay=demoDelayMs,threshold=timeoutThresholdMs;telemetry.emit("WARN","Downstream request started",trace,"downstream-slow",null,Map.of("delay_ms",delay,"threshold_ms",threshold));Thread.sleep(Math.min(delay,3000));if(delay>threshold){for(int attempt=1;attempt<=2;attempt++)telemetry.emit("ERROR","Downstream request exceeded timeout threshold",trace,"downstream-slow","DownstreamTimeoutException",Map.of("attempt",attempt,"delay_ms",delay,"threshold_ms",threshold));return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(Map.of("error","Downstream timeout","trace_id",trace));}return ResponseEntity.ok(Map.of("status","OK")); }
    @PostMapping("/demo/scenarios/storage-degradation") public ResponseEntity<?> storageDegradation() {
        storageDegraded.set(true);
        String scenario="shared-storage-degradation";
        String[] components={"orders-api","inventory-api","checkout-api","orders-api","inventory-api","checkout-api"};
        long warningLatencyMs=Math.max(1,timeoutThresholdMs*9/10);
        long[] latencyMs={warningLatencyMs,timeoutThresholdMs+450,timeoutThresholdMs+1300,260,timeoutThresholdMs+750,timeoutThresholdMs+1100};
        for(int i=0;i<components.length;i++) {
            String trace=UUID.randomUUID().toString();
            Map<String,Object> attributes=Map.of("dependency","shared-storage","component",components[i],"operation",i+1,"latency_ms",latencyMs[i],"simulated",true);
            if(latencyMs[i]>timeoutThresholdMs) {
                telemetry.emit("ERROR","Shared storage request failed or exceeded its timeout",trace,scenario,"StorageDependencyException",attributes);
            } else if(latencyMs[i]>timeoutThresholdMs*3/4) {
                telemetry.emit("WARN","Shared storage request completed with elevated latency",trace,scenario,null,attributes);
            } else {
                telemetry.emit("INFO","Shared storage request completed",trace,scenario,null,attributes);
            }
        }
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error","Shared storage dependency is degraded","mode","intermittent failures and elevated latency","simulated",true));
    }
    private ResponseEntity<?> storageUnavailable(String trace,String component) {
        telemetry.emit("ERROR","Order request failed because shared storage is degraded",trace,"shared-storage-degradation","StorageDependencyException",Map.of("dependency","shared-storage","component",component,"simulated",true));
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error","Order storage unavailable","trace_id",trace,"simulated",true));
    }
    @PostMapping("/demo/scenarios/storage-recovered") public Map<String,String> storageRecovered() {
        storageDegraded.set(false);
        telemetry.emit("INFO","Shared storage dependency restored in simulation",UUID.randomUUID().toString(),"shared-storage-degradation",null,Map.of("dependency","shared-storage","simulated",true));
        return Map.of("status","storage simulation recovered","note","Historical logs and incidents remain available for investigation");
    }
    @PostMapping("/demo/scenarios/reset") public Map<String,String> reset() { dbFailure.set(false);paymentFailure.set(false);downstreamSlow.set(false);storageDegraded.set(false);return Map.of("status","reset"); }
}
