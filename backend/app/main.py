"""OpsPilot API: ingest application events, group errors, and investigate incidents."""

import json
import os
import sqlite3
import uuid
from concurrent.futures import ThreadPoolExecutor
from concurrent.futures import TimeoutError as ToolTimeout
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

from fastapi import Body, FastAPI, Header, HTTPException, Query
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field, field_validator

from .providers import get_provider

ROOT = Path(__file__).resolve().parent
# Keep runtime settings outside source so local, test, and container setups can differ.
DB_PATH = Path(os.getenv("OPSPILOT_DB_PATH", str(ROOT.parent / "opspilot.db")))
API_KEY = os.getenv("OPSPILOT_INGESTION_API_KEY", "")
ERROR_THRESHOLD = int(os.getenv("OPSPILOT_ERROR_THRESHOLD", "2"))
INCIDENT_WINDOW_MINUTES = int(os.getenv("OPSPILOT_INCIDENT_WINDOW_MINUTES", "10"))
TOOL_POOL = ThreadPoolExecutor(max_workers=4, thread_name_prefix="investigation-tool")


class LogEvent(BaseModel):
    """Validated telemetry contract shared by DemoCommerce and the ingestion API."""

    timestamp: datetime
    service_name: str = Field(min_length=1, max_length=100)
    severity: str = Field(min_length=1, max_length=20)
    message: str = Field(min_length=1, max_length=4000)
    trace_id: str = Field(min_length=1, max_length=100)
    scenario: str = Field(default="normal", max_length=100)
    exception_type: str | None = Field(default=None, max_length=200)
    attributes: dict[str, Any] = Field(default_factory=dict)

    @field_validator("severity")
    @classmethod
    def valid_severity(cls, value):
        # Normalize once at the boundary so detection and filters use consistent values.
        normalized = value.upper()
        if normalized not in {"DEBUG", "INFO", "WARN", "WARNING", "ERROR", "CRITICAL"}:
            raise ValueError("Unsupported severity")
        return normalized


@contextmanager
def connect():
    """Give each database operation its own connection and transaction boundary."""
    DB_PATH.parent.mkdir(parents=True, exist_ok=True)
    db = sqlite3.connect(DB_PATH, timeout=5)
    db.row_factory = sqlite3.Row
    try:
        yield db
        db.commit()
    except Exception:
        db.rollback()
        raise
    finally:
        db.close()


def init_db():
    """Create the MVP's tables and lookup indexes when the API starts."""
    with connect() as db:
        db.executescript(
            """
            CREATE TABLE IF NOT EXISTS log_events (
                id TEXT PRIMARY KEY,
                timestamp TEXT NOT NULL,
                service_name TEXT NOT NULL,
                severity TEXT NOT NULL,
                message TEXT NOT NULL,
                trace_id TEXT NOT NULL,
                scenario TEXT NOT NULL,
                exception_type TEXT,
                attributes TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS incidents (
                id TEXT PRIMARY KEY,
                service_name TEXT NOT NULL,
                title TEXT NOT NULL,
                severity TEXT NOT NULL,
                first_seen TEXT NOT NULL,
                last_seen TEXT NOT NULL,
                event_count INTEGER NOT NULL,
                status TEXT NOT NULL,
                related_trace_ids TEXT NOT NULL,
                exception_type TEXT
            );
            CREATE TABLE IF NOT EXISTS investigations (
                id TEXT PRIMARY KEY,
                incident_id TEXT NOT NULL,
                status TEXT NOT NULL,
                report TEXT,
                created_at TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS investigation_steps (
                id TEXT PRIMARY KEY,
                investigation_id TEXT NOT NULL,
                tool TEXT NOT NULL,
                detail TEXT NOT NULL,
                evidence TEXT NOT NULL,
                created_at TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS findings (
                id TEXT PRIMARY KEY,
                investigation_id TEXT NOT NULL,
                hypothesis TEXT NOT NULL,
                confidence REAL NOT NULL,
                evidence_ids TEXT NOT NULL,
                reasoning TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS ix_logs_timestamp ON log_events(timestamp);
            CREATE INDEX IF NOT EXISTS ix_logs_service ON log_events(service_name);
            CREATE INDEX IF NOT EXISTS ix_logs_severity ON log_events(severity);
            CREATE INDEX IF NOT EXISTS ix_logs_trace ON log_events(trace_id);
            CREATE INDEX IF NOT EXISTS ix_incidents_status ON incidents(status);
            CREATE INDEX IF NOT EXISTS ix_investigations_incident
                ON investigations(incident_id);
            CREATE INDEX IF NOT EXISTS ix_steps_investigation
                ON investigation_steps(investigation_id);
            """
        )


def row_event(row):
    item = dict(row)
    item["attributes"] = json.loads(item["attributes"])
    return item


def store_event(event: LogEvent):
    """Persist an event and update an incident when repeated-error rules are met."""
    data = event.model_dump()
    data["timestamp"] = data["timestamp"].astimezone(UTC).isoformat()
    data["severity"] = data["severity"].upper()
    eid = str(uuid.uuid4())
    with connect() as db:
        db.execute(
            "INSERT INTO log_events VALUES(?,?,?,?,?,?,?,?,?)",
            (
                eid,
                data["timestamp"],
                data["service_name"],
                data["severity"],
                data["message"],
                data["trace_id"],
                data["scenario"],
                data["exception_type"],
                json.dumps(data["attributes"]),
            ),
        )
        if data["severity"] == "ERROR":
            # Only errors participate in incident detection; other levels remain searchable.
            key = data["exception_type"] or "ApplicationError"
            cutoff = (
                datetime.now(UTC) - timedelta(minutes=INCIDENT_WINDOW_MINUTES)
            ).isoformat()
            rows = db.execute(
                """
                SELECT id, timestamp, trace_id
                FROM log_events
                WHERE service_name = ?
                  AND scenario = ?
                  AND severity = 'ERROR'
                  AND COALESCE(exception_type, 'ApplicationError') = ?
                  AND timestamp >= ?
                ORDER BY timestamp
                """,
                (data["service_name"], data["scenario"], key, cutoff),
            ).fetchall()
            if len(rows) >= ERROR_THRESHOLD:
                # Stable IDs turn repeated matching errors into one evolving incident record.
                iid = str(
                    uuid.uuid5(
                        uuid.NAMESPACE_URL,
                        f"{data['service_name']}:{data['scenario']}:{key}",
                    )
                )
                db.execute(
                    """
                    INSERT INTO incidents
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(id) DO UPDATE SET
                        last_seen = excluded.last_seen,
                        event_count = excluded.event_count,
                        related_trace_ids = excluded.related_trace_ids
                    """,
                    (
                        iid,
                        data["service_name"],
                        f"{key} repeated on {data['service_name']}",
                        "HIGH",
                        rows[0]["timestamp"],
                        rows[-1]["timestamp"],
                        len(rows),
                        "OPEN",
                        json.dumps(list(dict.fromkeys(r["trace_id"] for r in rows))),
                        key,
                    ),
                )
    return eid


def list_logs(
    service_name=None,
    severity=None,
    scenario=None,
    trace_id=None,
    start=None,
    end=None,
    keyword=None,
    limit=100,
):
    """Apply user filters through bound SQL values and cap the returned row count."""
    clauses, args = [], []
    for col, val in (
        ("service_name", service_name),
        ("severity", severity.upper() if severity else None),
        ("scenario", scenario),
        ("trace_id", trace_id),
    ):
        if val:
            clauses.append(f"{col}=?")
            args.append(val)
    if start:
        clauses.append("timestamp>=?")
        args.append(start.isoformat())
    if end:
        clauses.append("timestamp<=?")
        args.append(end.isoformat())
    if keyword:
        clauses.append("(message LIKE ? OR exception_type LIKE ?)")
        args.extend([f"%{keyword}%"] * 2)
    sql = (
        "SELECT * FROM log_events"
        + (" WHERE " + " AND ".join(clauses) if clauses else "")
        + " ORDER BY timestamp DESC LIMIT ?"
    )
    args.append(max(1, min(limit, 500)))
    with connect() as db:
        rows = db.execute(sql, args).fetchall()
    return [row_event(r) for r in rows]


def incident_data(iid):
    with connect() as db:
        r = db.execute("SELECT * FROM incidents WHERE id=?", (iid,)).fetchone()
        if not r:
            return None
        inc = dict(r)
        inc["related_trace_ids"] = json.loads(inc["related_trace_ids"])
    traces = inc["related_trace_ids"]
    evidence = []
    if traces:
        placeholders = ",".join("?" for _ in traces)
        with connect() as db:
            evidence = [
                row_event(e)
                for e in db.execute(
                    f"SELECT * FROM log_events WHERE trace_id IN ({placeholders}) ORDER BY timestamp",
                    traces,
                )
            ]
    return {**inc, "incident_id": inc["id"], "evidence": evidence}


def tool_search_logs(**filters):
    return list_logs(**filters)


def tool_error_frequency():
    with connect() as db:
        rows = db.execute(
            """
            SELECT service_name, severity, exception_type, COUNT(*) AS n
            FROM log_events
            GROUP BY service_name, severity, exception_type
            """
        ).fetchall()
    return [dict(r) for r in rows]


def tool_trace(trace_id):
    return list_logs(trace_id=trace_id, limit=500)


def tool_service_health(service_name):
    rows = list_logs(service_name=service_name, limit=500)
    return {
        "service_name": service_name,
        "events_examined": len(rows),
        "errors": sum(x["severity"] == "ERROR" for x in rows),
        "warnings": sum(x["severity"] in ("WARN", "WARNING") for x in rows),
    }


def tool_related_evidence(incident):
    return list_logs(
        service_name=incident["service_name"],
        keyword=incident.get("exception_type"),
        limit=100,
    )


def execute_tool(name, operation, steps):
    try:
        return TOOL_POOL.submit(operation).result(timeout=2)
    except ToolTimeout:
        steps.append(
            {
                "tool": name,
                "detail": "Tool execution exceeded its 2 second limit",
                "evidence": [],
                "error": "timeout",
            }
        )
        return None
    # A tool failure should be visible in the report rather than aborting all investigation.
    except Exception as exc:  # noqa: BLE001
        steps.append(
            {
                "tool": name,
                "detail": f"Tool execution failed: {type(exc).__name__}",
                "evidence": [],
                "error": "failed",
            }
        )
        return None


def investigate(iid):
    """Run a fixed evidence-gathering pass and persist its report and audit steps."""
    inc = incident_data(iid)
    if not inc:
        raise HTTPException(404, "Incident not found")
    investigation_id = str(uuid.uuid4())
    steps = []

    def record(tool, detail, evidence):
        steps.append({"tool": tool, "detail": detail, "evidence": evidence})

    timeline = execute_tool("get_incident_timeline", lambda: inc["evidence"], steps)
    if timeline is not None:
        record(
            "get_incident_timeline",
            "Retrieved chronological incident evidence",
            timeline,
        )
    freq = execute_tool("get_error_frequency", tool_error_frequency, steps)
    if freq is not None:
        record("get_error_frequency", "Calculated deterministic event counts", freq)
    if inc["related_trace_ids"]:
        correlated = execute_tool(
            "correlate_trace", lambda: tool_trace(inc["related_trace_ids"][0]), steps
        )
        if correlated is not None:
            record(
                "correlate_trace",
                "Retrieved events sharing an incident trace",
                correlated,
            )
    service_health = execute_tool(
        "get_service_health", lambda: tool_service_health(inc["service_name"]), steps
    )
    if service_health is not None:
        record(
            "get_service_health",
            "Calculated recent service error statistics",
            service_health,
        )
    related = execute_tool(
        "get_related_evidence", lambda: tool_related_evidence(inc), steps
    )
    if related is not None:
        record(
            "get_related_evidence",
            "Searched same-service logs for the incident exception",
            related,
        )
    try:
        evidence = list({e["id"]: e for e in inc["evidence"] + related}.values())
        report = get_provider().investigate(inc, evidence, steps)
    # Provider or response errors use the deterministic report path as a graceful fallback.
    except Exception as exc:  # noqa: BLE001
        report = get_provider_fallback(inc, inc["evidence"])
        report["unknowns"].append(
            f"Gemini reasoning was unavailable: {type(exc).__name__}"
        )
    with connect() as db:
        db.execute(
            "INSERT INTO investigations VALUES(?,?,?,?,?)",
            (
                investigation_id,
                iid,
                "COMPLETED",
                json.dumps(report),
                datetime.now(UTC).isoformat(),
            ),
        )
        for s in steps:
            db.execute(
                "INSERT INTO investigation_steps VALUES(?,?,?,?,?,?)",
                (
                    str(uuid.uuid4()),
                    investigation_id,
                    s["tool"],
                    s["detail"],
                    json.dumps(s["evidence"]),
                    datetime.now(UTC).isoformat(),
                ),
            )
        for c in report["probable_root_causes"]:
            db.execute(
                "INSERT INTO findings VALUES(?,?,?,?,?,?)",
                (
                    str(uuid.uuid4()),
                    investigation_id,
                    c["hypothesis"],
                    c["confidence"],
                    json.dumps(c["evidence_ids"]),
                    c["reasoning"],
                ),
            )
    return {
        "investigation_id": investigation_id,
        "status": "COMPLETED",
        "report": report,
        "steps": steps,
    }


def get_provider_fallback(inc, evidence):
    from .providers import RuleBasedProvider

    return RuleBasedProvider().investigate(inc, evidence, [])


# FastAPI maps the decorated functions below to HTTP endpoints and validates typed inputs.
app = FastAPI(title="OpsPilot", version="0.1.0")
app.mount("/static", StaticFiles(directory=ROOT / "static"), name="static")


@app.on_event("startup")
def startup():
    """Prepare persistent tables before serving the first request."""
    init_db()


@app.get("/")
def dashboard():
    return FileResponse(ROOT / "static" / "index.html")


@app.get("/api/v1/health")
def health():
    return {"status": "ok", "ai_provider": get_provider().name}


@app.post("/api/v1/logs")
def ingest(event: LogEvent, x_opspilot_api_key: str | None = Header(default=None)):
    """Accept one authenticated application event from a telemetry producer."""
    if x_opspilot_api_key != API_KEY:
        raise HTTPException(401, "Invalid ingestion API key")
    return {"id": store_event(event), "status": "stored"}


@app.post("/api/v1/logs/batch")
def ingest_batch(
    events: list[LogEvent] = Body(max_length=100),  # noqa: B008 - FastAPI request validation marker
    x_opspilot_api_key: str | None = Header(default=None),
):
    """Accept a bounded batch to reduce producer request overhead."""
    if x_opspilot_api_key != API_KEY:
        raise HTTPException(401, "Invalid ingestion API key")
    return {"stored": [store_event(e) for e in events]}


@app.get("/api/v1/logs")
def logs(
    service_name: str | None = None,
    severity: str | None = None,
    scenario: str | None = None,
    trace_id: str | None = None,
    keyword: str | None = None,
    start: datetime | None = None,
    end: datetime | None = None,
    limit: int = Query(100, ge=1, le=500),
):
    """Expose searchable stored telemetry to the dashboard and investigators."""
    return list_logs(
        service_name, severity, scenario, trace_id, start, end, keyword, limit
    )


@app.get("/api/v1/incidents")
def incidents():
    with connect() as db:
        return [
            {
                **dict(r),
                "incident_id": r["id"],
                "related_trace_ids": json.loads(r["related_trace_ids"]),
            }
            for r in db.execute("SELECT * FROM incidents ORDER BY last_seen DESC")
        ]


@app.get("/api/v1/incidents/{incident_id}")
def get_incident(incident_id: str):
    data = incident_data(incident_id)
    if not data:
        raise HTTPException(404, "Incident not found")
    return data


@app.post("/api/v1/incidents/{incident_id}/investigate")
def start_investigation(incident_id: str):
    """Start an investigation only when a user requests one for an incident."""
    return investigate(incident_id)


@app.get("/api/v1/investigations/{investigation_id}")
def get_investigation(investigation_id: str):
    with connect() as db:
        r = db.execute(
            "SELECT * FROM investigations WHERE id=?", (investigation_id,)
        ).fetchone()
        if not r:
            raise HTTPException(404, "Investigation not found")
        steps = db.execute(
            "SELECT tool,detail,evidence FROM investigation_steps WHERE investigation_id=?",
            (investigation_id,),
        ).fetchall()
    return {
        "investigation_id": r["id"],
        "incident_id": r["incident_id"],
        "status": r["status"],
        "report": json.loads(r["report"]),
        "steps": [{**dict(s), "evidence": json.loads(s["evidence"])} for s in steps],
    }


@app.post("/api/v1/demo/{scenario}")
def demo_proxy(scenario: str):
    """Forward an allowlisted state-changing demo action to DemoCommerce."""
    import urllib.error
    import urllib.request

    target = os.getenv("DEMO_COMMERCE_URL", "http://localhost:8080")
    # Only expose known local actions; never accept a caller-provided target URL.
    demo_routes = {
        "database-timeout": "/demo/scenarios/database-timeout",
        "payment-failure": "/demo/scenarios/payment-failure",
        "downstream-slow": "/demo/scenarios/downstream-slow",
        "unsafe-global-rollout": "/demo/scenarios/unsafe-global-rollout",
        "safe-progressive-rollout": "/demo/scenarios/safe-progressive-rollout",
        "storage-recovered": "/demo/scenarios/storage-recovered",
        "reset": "/demo/scenarios/reset",
        "order-attempt": "/api/orders",
    }
    route = demo_routes.get(scenario)
    if not route:
        raise HTTPException(404, "Unknown demo scenario")
    try:
        req = urllib.request.Request(f"{target}{route}", method="POST")
        with urllib.request.urlopen(req, timeout=5) as response:
            return {
                "status_code": response.status,
                "response": json.loads(response.read() or b"{}"),
            }
    except urllib.error.HTTPError as response:
        try:
            body = json.loads(response.read() or b"{}")
        except (json.JSONDecodeError, UnicodeDecodeError):
            body = {"message": "DemoCommerce returned an error"}
        return {"status_code": response.code, "response": body}
    except (urllib.error.URLError, TimeoutError, OSError, ValueError) as exc:
        raise HTTPException(503, f"DemoCommerce unavailable: {exc}")


@app.get("/api/v1/overview")
def overview():
    with connect() as db:
        counts = {
            r["severity"].lower(): r["n"]
            for r in db.execute(
                "SELECT severity,COUNT(*) n FROM log_events GROUP BY severity"
            )
        }
        return {
            "total_logs": sum(counts.values()),
            "errors": counts.get("error", 0),
            "warnings": counts.get("warn", 0) + counts.get("warning", 0),
            "active_incidents": db.execute(
                "SELECT COUNT(*) FROM incidents WHERE status='OPEN'"
            ).fetchone()[0],
            "investigations": db.execute(
                "SELECT COUNT(*) FROM investigations"
            ).fetchone()[0],
        }
