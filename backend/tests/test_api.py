from datetime import UTC, datetime

from fastapi.testclient import TestClient


def client(tmp_path, monkeypatch):
    from app import main

    monkeypatch.setattr(main, "DB_PATH", tmp_path / "test.db")
    monkeypatch.setattr(main, "API_KEY", "test-secret")
    main.init_db()
    return main, TestClient(main.app)


def event(i, scenario="database-timeout", severity="ERROR", exception=None):
    exception = exception or {
        "database-timeout": "ConnectionTimeoutException",
        "payment-failure": "PaymentProcessingException",
        "downstream-slow": "DownstreamTimeoutException",
    }.get(scenario)
    return {
        "timestamp": datetime.now(UTC).isoformat(),
        "service_name": "demo-commerce",
        "severity": severity,
        "message": f"simulated {scenario} #{i}",
        "trace_id": f"trace-{i}",
        "scenario": scenario,
        "exception_type": exception,
        "attributes": {"index": i},
    }


def test_auth_and_invalid_event(tmp_path, monkeypatch):
    _, c = client(tmp_path, monkeypatch)
    assert c.post("/api/v1/logs", json=event(1)).status_code == 401
    assert (
        c.post(
            "/api/v1/logs", headers={"X-Opspilot-Api-Key": "test-secret"}, json={}
        ).status_code
        == 422
    )
    assert (
        c.post(
            "/api/v1/logs",
            headers={"X-Opspilot-Api-Key": "test-secret"},
            json=event(2, severity="LOUD"),
        ).status_code
        == 422
    )


def test_demo_proxy_reports_unavailable_service(tmp_path, monkeypatch):
    _, c = client(tmp_path, monkeypatch)
    monkeypatch.setenv("DEMO_COMMERCE_URL", "http://127.0.0.1:1")
    response = c.post("/api/v1/demo/database-timeout")
    assert (
        response.status_code == 503
        and "DemoCommerce unavailable" in response.json()["detail"]
    )


def test_ingestion_filter_detection_trace_and_fallback(tmp_path, monkeypatch):
    _main, c = client(tmp_path, monkeypatch)
    h = {"X-Opspilot-Api-Key": "test-secret"}
    scenarios = ["database-timeout", "payment-failure", "downstream-slow"]
    batch = [event(i, scenarios[i % 3]) for i in range(30)]
    assert c.post("/api/v1/logs/batch", headers=h, json=batch).status_code == 200
    assert (
        len(c.get("/api/v1/logs", params={"severity": "ERROR", "limit": 500}).json())
        == 30
    )
    assert len(c.get("/api/v1/logs", params={"trace_id": "trace-0"}).json()) == 1
    incidents = c.get("/api/v1/incidents").json()
    assert len(incidents) == 3 and all(i["event_count"] == 10 for i in incidents)
    expected = {
        "ConnectionTimeoutException": "Database",
        "PaymentProcessingException": "Payment",
        "DownstreamTimeoutException": "Downstream",
    }
    for incident in incidents:
        result = c.post(f"/api/v1/incidents/{incident['id']}/investigate").json()
        assert result["report"]["provider"] == "rule-based fallback"
        cause = result["report"]["probable_root_causes"][0]
        assert (
            expected[incident["exception_type"]] in cause["hypothesis"]
            and cause["evidence_ids"]
        )
        assert {
            "get_incident_timeline",
            "get_error_frequency",
            "correlate_trace",
            "get_service_health",
            "get_related_evidence",
        } <= {s["tool"] for s in result["steps"]}
        assert (
            c.get("/api/v1/investigations/" + result["investigation_id"]).json()[
                "status"
            ]
            == "COMPLETED"
        )


def test_severity_normalization_and_frequency(tmp_path, monkeypatch):
    main, c = client(tmp_path, monkeypatch)
    h = {"X-Opspilot-Api-Key": "test-secret"}
    e = event(1, severity="error")
    c.post("/api/v1/logs", headers=h, json=e)
    assert c.get("/api/v1/logs").json()[0]["severity"] == "ERROR"
    assert main.tool_error_frequency()[0]["n"] == 1
