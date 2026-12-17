# Architecture

Two independently runnable apps communicate over HTTP. DemoCommerce exposes its business and scenario routes on port 8080, logs JSON telemetry locally, and posts each event asynchronously with a short request timeout/best-effort behavior to OpsPilot. OpsPilot on port 8000 validates an ingestion key, stores events in SQLite, detects repeated errors, and serves the dashboard and REST API. The dashboard calls only the OpsPilot backend; it never receives the ingestion key.

SQLite contains `log_events`, `incidents`, `investigations`, `investigation_steps`, and `findings`. Event attributes, incident traces, reports, and step evidence use JSON text. Indexes cover event time, service, severity, trace ID, incident status, and investigation steps. Set `OPSPILOT_DB_PATH` to move the database.

The path is scenario control → Spring structured telemetry → asynchronous HTTP ingestion → SQLite → deterministic incident candidate → evidence tools → optional Gemini or rule-based report → dashboard. See `docker-compose.yml` for container wiring.
