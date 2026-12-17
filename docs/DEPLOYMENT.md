# Deployment

## Docker Compose

Copy `.env.example` to `.env`, set a non-default `OPSPILOT_INGESTION_API_KEY`, optionally set a Gemini key, then run `docker compose up --build`. DemoCommerce listens on 8080; the dashboard and API listen on 8000. SQLite persists in the `opspilot-data` named volume.

## Run separately

Backend: install `backend/requirements.txt`, set `OPSPILOT_INGESTION_API_KEY` and optional `OPSPILOT_DB_PATH`, then run `uvicorn app.main:app --app-dir backend --host 0.0.0.0 --port 8000`. DemoCommerce: run `mvn spring-boot:run` in `demo-commerce`, setting `OPSPILOT_INGESTION_URL` and the same key. Set `DEMO_COMMERCE_URL` in the backend for the dashboard proxy.

## Later cloud hosting

Deploy the apps independently and configure their URLs and matching ingestion key through private environment settings. Restrict the dashboard and demo routes before public exposure. For Render or another host, verify current plan limits, outbound networking, sleeping behavior, and persistent disk support first. Ephemeral disks lose SQLite records on restart; attach durable storage or migrate the repository to a managed database. Free hosting does not guarantee permanent uptime or persistent storage.
