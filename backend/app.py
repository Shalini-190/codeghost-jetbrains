"""Companion Python AST-context & FIM completion server for CodeGhost."""

from __future__ import annotations

import ast
import hashlib
import os
import threading
import time
from collections import OrderedDict
from typing import Any

import httpx
from fastapi import FastAPI, Header
from pydantic import BaseModel, Field


class CrossFileSnippetIn(BaseModel):
    path: str
    snippet: str
    relevance_score: float = 0.0


class CompleteRequest(BaseModel):
    file_path: str
    language_id: str = "python"
    prefix: str
    suffix: str = ""
    cross_file_snippets: list[CrossFileSnippetIn] = Field(default_factory=list)
    model: str = "llama-3.3-70b-versatile"
    max_tokens: int = Field(default=160, ge=16, le=512)
    single_line: bool = False


class CompleteResponse(BaseModel):
    completion: str
    backend_used: str
    cache_hit: bool
    latency_ms: float
    compressed_context_chars: int


def extract_python_signatures(source: str, max_chars: int = 700) -> str:
    """Compress Python source into class/def signatures using AST parsing."""
    if not source.strip():
        return ""
    try:
        tree = ast.parse(source)
    except SyntaxError:
        return source[:max_chars]

    lines: list[str] = []
    for node in tree.body:
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            prefix = "async def" if isinstance(node, ast.AsyncFunctionDef) else "def"
            args = [arg.arg for arg in node.args.args]
            ret = f" -> {ast.unparse(node.returns)}" if node.returns else ""
            lines.append(f"{prefix} {node.name}({', '.join(args)}){ret}: ...")
        elif isinstance(node, ast.ClassDef):
            methods = [
                m.name
                for m in node.body
                if isinstance(m, (ast.FunctionDef, ast.AsyncFunctionDef))
            ]
            lines.append(f"class {node.name}: methods={methods}")

    summary = "\n".join(lines)
    if not summary:
        return source[:max_chars]
    return summary[:max_chars]


class LruCompletionCache:
    """Bounded thread-safe LRU cache keyed on normalized FIM context."""

    def __init__(self, max_entries: int = 256) -> None:
        self._max = max_entries
        self._lock = threading.Lock()
        self._store: OrderedDict[str, str] = OrderedDict()

    @staticmethod
    def make_key(req: CompleteRequest) -> str:
        payload = f"{req.file_path}|{req.language_id}|{req.single_line}|{req.prefix[-512:]}|{req.suffix[:128]}"
        return hashlib.sha256(payload.encode("utf-8")).hexdigest()

    def get(self, key: str) -> str | None:
        with self._lock:
            val = self._store.get(key)
            if val is not None:
                self._store.move_to_end(key)
            return val

    def put(self, key: str, value: str) -> None:
        if not value:
            return
        with self._lock:
            self._store[key] = value
            self._store.move_to_end(key)
            if len(self._store) > self._max:
                self._store.popitem(last=False)


def build_prompt(req: CompleteRequest) -> tuple[str, int]:
    context_blocks: list[str] = []
    for item in req.cross_file_snippets:
        snippet = item.snippet
        if item.path.endswith(".py") or req.language_id == "python":
            snippet = extract_python_signatures(snippet)
        context_blocks.append(f"<|file_sep|>{item.path}\n{snippet}")
    header = "\n\n".join(context_blocks)
    prompt = (
        (f"{header}\n\n" if header else "")
        + f"<|file_sep|>{req.file_path}\n<|fim_prefix|>{req.prefix}<|fim_suffix|>{req.suffix}<|fim_middle|>"
    )
    return prompt, len(prompt)


def resolve_api_key(header_key: str | None) -> str:
    if header_key and header_key.strip():
        return header_key.strip()
    for env_name in ("CODEGHOST_API_KEY", "GROQ_API_KEY", "OPENAI_API_KEY"):
        val = os.getenv(env_name, "").strip()
        if val:
            return val
    return ""


def offline_fim_fallback(prefix: str, language_id: str) -> str:
    """Deterministic structural completion used only when no live API key is configured."""
    last_line = prefix.splitlines()[-1] if prefix else ""
    stripped = last_line.strip()
    if language_id == "python":
        if stripped.startswith("def ") and stripped.endswith(":"):
            return "\n    raise NotImplementedError"
        if stripped == "return" or stripped.endswith(" return"):
            return "result"
    if stripped == "return" or stripped.endswith(" return"):
        return "a + b"
    if stripped.endswith("."):
        return "toString()"
    return ""


app = FastAPI(title="CodeGhost FIM Proxy", version="0.1.0")
cache = LruCompletionCache(max_entries=256)


@app.get("/health")
def health() -> dict[str, Any]:
    api_base = os.getenv("CODEGHOST_API_BASE", "https://api.groq.com/openai/v1")
    has_key = bool(resolve_api_key(None))
    return {"status": "ok", "api_base": api_base, "live_api_configured": has_key}


@app.post("/v1/complete", response_model=CompleteResponse)
async def complete(
    req: CompleteRequest,
    x_codeghost_api_key: str | None = Header(default=None),
) -> CompleteResponse:
    started = time.perf_counter()
    cache_key = LruCompletionCache.make_key(req)
    prompt, ctx_chars = build_prompt(req)

    cached = cache.get(cache_key)
    if cached is not None:
        return CompleteResponse(
            completion=cached,
            backend_used="lru_cache",
            cache_hit=True,
            latency_ms=round((time.perf_counter() - started) * 1000, 2),
            compressed_context_chars=ctx_chars,
        )

    api_key = resolve_api_key(x_codeghost_api_key)
    if not api_key:
        fallback = offline_fim_fallback(req.prefix, req.language_id)
        if fallback:
            cache.put(cache_key, fallback)
        return CompleteResponse(
            completion=fallback,
            backend_used="offline_heuristic",
            cache_hit=False,
            latency_ms=round((time.perf_counter() - started) * 1000, 2),
            compressed_context_chars=ctx_chars,
        )

    api_base = os.getenv("CODEGHOST_API_BASE", "https://api.groq.com/openai/v1").rstrip("/")
    endpoint = api_base if api_base.endswith("/chat/completions") else f"{api_base}/chat/completions"

    payload = {
        "model": req.model,
        "messages": [
            {
                "role": "system",
                "content": (
                    f"You are an inline code completion engine for {req.language_id}. "
                    "Return ONLY the raw code inserted between <|fim_prefix|> and <|fim_suffix|>."
                ),
            },
            {"role": "user", "content": prompt},
        ],
        "temperature": 0.1,
        "max_tokens": req.max_tokens,
        "stop": ["<|file_sep|>", "<|fim_suffix|>", "\n\n\n"],
    }

    async with httpx.AsyncClient(timeout=10.0) as client:
        resp = await client.post(
            endpoint,
            headers={"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"},
            json=payload,
        )
        resp.raise_for_status()
        data = resp.json()

    completion = (
        data.get("choices", [{}])[0]
        .get("message", {})
        .get("content", "")
    )
    if req.single_line and "\n" in completion:
        completion = completion.split("\n", 1)[0]

    if completion:
        cache.put(cache_key, completion)

    return CompleteResponse(
        completion=completion,
        backend_used=f"live_api:{req.model}",
        cache_hit=False,
        latency_ms=round((time.perf_counter() - started) * 1000, 2),
        compressed_context_chars=ctx_chars,
    )
