"""The http_server_requests uri label is the route template, not the raw path."""

from fastapi.testclient import TestClient

import main


def _uris() -> set[str]:
    uris = set()
    for metric in main._metrics_registry.collect():
        for sample in metric.samples:
            if "uri" in sample.labels:
                uris.add(sample.labels["uri"])
    return uris


def test_path_ids_do_not_become_label_values():
    client = TestClient(main.app)
    for incident in ("ops-incident-aaaa-1", "ops-incident-bbbb-2"):
        client.get(f"/api/v1/ops/incidents/{incident}")
    client.get("/no/such/route/123")
    uris = _uris()
    assert "/api/v1/ops/incidents/{incident_id}" in uris
    assert "UNKNOWN" in uris
    assert not any("ops-incident-" in u or "/no/such" in u for u in uris)
