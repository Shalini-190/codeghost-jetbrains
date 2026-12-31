"""Tests for the CodeGhost Python AST-context & FIM completion server."""

from __future__ import annotations

import sys
from pathlib import Path

import httpx
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app import (  # noqa: E402
    app,
    cache,
    extract_python_signatures,
    sanitize_completion,
)


def test_extract_python_signatures_compresses_body() -> None:
    source = (
        "class InvoiceCalculator:\n"
        "    def compute_total(self, items):\n"
        "        total = 0\n"
        "        return total\n\n"
        "def helper(x: int) -> int:\n"
        "    return x * 2\n"
    )
    summary = extract_python_signatures(source)
    assert "class InvoiceCalculator" in summary
    assert "def helper(x) -> int: ..." in summary
    assert "total = 0" not in summary


def test_sanitize_completion_strips_fences_and_preserves_balanced_delimiters() -> None:
    raw = "```python\ncalculate(a + b))\n```"
    assert sanitize_completion(raw, "res = ", ")\n}") == "calculate(a + b)"

    # Closing `)` belongs to `calculate(a + b)` — must not be stripped even though suffix starts with `)`.
    balanced = sanitize_completion("calculate(a + b)", "print(", ")")
    assert balanced == "calculate(a + b)"


def test_complete_offline_and_cache_hit(monkeypatch) -> None:
    for env_name in ("CODEGHOST_API_KEY", "GROQ_API_KEY", "OPENAI_API_KEY"):
        monkeypatch.delenv(env_name, raising=False)
    cache.clear()

    with TestClient(app) as client:
        payload = {
            "file_path": "main.py",
            "language_id": "python",
            "prefix": "def compute():\n    return ",
            "suffix": "\n",
            "cross_file_snippets": [
                {"path": "helpers.py", "snippet": "def load_data(path: str) -> list:\n    return []"}
            ],
        }

        first = client.post("/v1/complete", json=payload)
        assert first.status_code == 200
        body1 = first.json()
        assert body1["backend_used"] == "offline_heuristic"
        assert body1["cache_hit"] is False
        assert body1["completion"] == "result"

        second = client.post("/v1/complete", json=payload)
        assert second.status_code == 200
        body2 = second.json()
        assert body2["backend_used"] == "lru_cache"
        assert body2["cache_hit"] is True
        assert body2["completion"] == "result"


def test_complete_live_mocked_upstream_sanitizes_response(monkeypatch) -> None:
    cache.clear()
    monkeypatch.setenv("CODEGHOST_API_KEY", "test-key")
    monkeypatch.setenv("CODEGHOST_API_BASE", "https://mock.local/v1")

    transport = httpx.MockTransport(
        lambda request: httpx.Response(
            200,
            json={"choices": [{"message": {"content": "```python\nx * 2\n```"}}]},
        )
    )
    with TestClient(app) as client:
        app.state.http_client = httpx.AsyncClient(transport=transport)
        resp = client.post(
            "/v1/complete",
            json={
                "file_path": "calc.py",
                "language_id": "python",
                "prefix": "def double(x):\n    return ",
                "suffix": "\n",
                "model": "test-model",
            },
        )
        assert resp.status_code == 200
        data = resp.json()
        assert data["backend_used"] == "live_api:test-model"
        assert data["completion"] == "x * 2"


def test_complete_upstream_http_error_returns_clean_502(monkeypatch) -> None:
    cache.clear()
    monkeypatch.setenv("CODEGHOST_API_KEY", "test-key")
    transport = httpx.MockTransport(lambda request: httpx.Response(429, text="rate limited"))
    with TestClient(app) as client:
        app.state.http_client = httpx.AsyncClient(transport=transport)
        resp = client.post(
            "/v1/complete",
            json={"file_path": "a.py", "prefix": "x = ", "suffix": ""},
        )
        assert resp.status_code == 502
        assert "HTTP 429" in resp.json()["detail"]


def test_health_endpoint() -> None:
    with TestClient(app) as client:
        resp = client.get("/health")
        assert resp.status_code == 200
        assert resp.json()["status"] == "ok"
