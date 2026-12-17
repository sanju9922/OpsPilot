package com.opspilot.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Service
public class TelemetryService {
    private static final Logger log = LoggerFactory.getLogger(TelemetryService.class);
    private final ObjectMapper mapper;
    private final String ingestionUrl;
    private final String apiKey;
    private final HttpClient client;

    public TelemetryService(ObjectMapper mapper,
            @Value("${opspilot.ingestion-url:http://localhost:8000/api/v1/logs}") String ingestionUrl,
            @Value("${opspilot.api-key:}") String apiKey) {
        this.mapper = mapper;
        this.ingestionUrl = ingestionUrl;
        this.apiKey = apiKey;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    }

    public String emit(String severity, String message, String traceId, String scenario, String exception, Map<String,Object> attributes) {
        String id = UUID.randomUUID().toString();
        Map<String,Object> event = new HashMap<>();
        event.put("timestamp", Instant.now().toString());
        event.put("service_name", "demo-commerce");
        event.put("severity", severity);
        event.put("message", message);
        event.put("trace_id", traceId);
        event.put("scenario", scenario);
        event.put("exception_type", exception);
        event.put("attributes", attributes);
        try {
            String json = mapper.writeValueAsString(event);
            if ("ERROR".equalsIgnoreCase(severity)) log.error("OPS_EVENT {}", json);
            else if ("WARN".equalsIgnoreCase(severity) || "WARNING".equalsIgnoreCase(severity)) log.warn("OPS_EVENT {}", json);
            else log.info("OPS_EVENT {}", json);
        } catch (Exception e) { log.warn("Unable to serialize telemetry event", e); }
        forward(event);
        return id;
    }

    private void forward(Map<String,Object> event) {
        if (ingestionUrl.isBlank()) return;
        try {
            String json = mapper.writeValueAsString(event);
            HttpRequest request = HttpRequest.newBuilder(URI.create(ingestionUrl))
                    .timeout(Duration.ofSeconds(2))
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .header("X-Opspilot-Api-Key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .thenAccept(response -> {
                        if (response.statusCode() < 200 || response.statusCode() >= 300)
                            log.warn("OpsPilot log forwarding failed with HTTP {}", response.statusCode());
                    })
                    .exceptionally(error -> {
                        log.warn("OpsPilot log forwarding failed: {}", error.getMessage());
                        return null;
                    });
        } catch (Exception error) {
            log.warn("OpsPilot log forwarding failed: {}", error.getMessage());
        }
    }
}
