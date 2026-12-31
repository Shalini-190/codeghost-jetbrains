"""Tests for the CodeGhost Python AST-context & FIM completion server."""

from __future__ import annotations

import sys
from pathlib import Path

from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app import app, cache, extract_python_signatures  # noqa: E402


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


def test_complete_offline_and_cache_hit(monkeypatch) -> None:
    for env_name in ("CODEGHOST_API_KEY", "GROQ_API_KEY", "OPENAI_API_KEY"):
        monkeypatch.delenv(env_name, raising=False)
    cache._store.clear()

    client = TestClient(app)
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


def test_health_endpoint() -> None:
    client = TestClient(app)
    resp = client.get("/health")
    assert resp.status_code == 200
    assert resp.json()["status"] == "ok"
