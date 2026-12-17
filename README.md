# OpsPilot

OpsPilot is a local incident-investigation MVP. DemoCommerce (Spring Boot) emits structured application events and asynchronously forwards them to a separate FastAPI service. OpsPilot stores events in SQLite, groups repeated errors into incidents, retrieves evidence through bounded investigation tools, and returns a report from Gemini when configured or deterministic fallback otherwise. The dashboard is served by FastAPI.

## Architecture and run

See [architecture](docs/ARCHITECTURE.md), [agent workflow](docs/AGENT_WORKFLOW.md), [deployment](docs/DEPLOYMENT.md), and [testing](docs/TESTING.md).

Prerequisites: Docker Compose, or Java 17+, Maven, and Python 3.11+ for separate runs. Python 3.13 works with the included dependencies.

```sh
cp .env.example .env
# Set a private local ingestion key in .env before sharing the host.
docker compose up --build
```

Open http://localhost:8000. Trigger **database timeout**, wait briefly for forwarding, then investigate the detected incident. The demo endpoint responds 503 by design. Payment failure returns 500; downstream slow emits a warning and timeout. Reset clears scenario flags. Demo routes are local simulation controls.

For independent processes, install `backend/requirements.txt`, run `uvicorn app.main:app --app-dir backend --port 8000` with `OPSPILOT_INGESTION_API_KEY`, then in `demo-commerce` run `mvn spring-boot:run` with the same API key and `OPSPILOT_INGESTION_URL=http://localhost:8000/api/v1/logs`.

Gemini is optional. Set `GEMINI_API_KEY` and `GEMINI_MODEL` on the backend only. Only incident fields and retrieved evidence are sent; credentials and environment variables are not. Without a key, deterministic mode identifies the scenario from stored evidence. Public dashboard access and demo controls are unauthenticated and intended for local demonstration only. The fallback estimates are heuristics, and no model output is a statistically calibrated probability.

## Limitations

This is a demonstrator, not a production monitoring platform. SQLite is a single-node store; the detector uses a simple configurable repeated-error threshold and 10-minute window. There is no user authentication, remediation, distributed tracing, or source-code inspection. Forwarding is best effort. The optional Gemini call is a final diagnosis over retrieved evidence; tool retrieval itself is controlled and bounded in the backend.
