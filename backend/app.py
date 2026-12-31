"""Companion Python AST-context & FIM completion server for CodeGhost."""

from __future__ import annotations

import ast
import hashlib
import os
import re
import threading
import time
from collections import OrderedDict
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from dataclasses import dataclass
from typing import Any

import httpx
from fastapi import FastAPI, Header, HTTPException
from pydantic import BaseModel, Field

_OPENING_FENCE_RE = re.compile(r"^\s*```[a-zA-Z0-9_-]*\r?\n")
_CLOSING_FENCE_RE = re.compile(r"\r?\n```\s*$")


@dataclass(frozen=True)
class ProxyConfig:
    """Environment-driven proxy configuration."""

    api_base: str
    default_model: str
    cache_size: int
    timeout_s: float
    temperature: float
    max_output_lines: int
    allow_offline_fallback: bool

    @classmethod
    def from_env(cls) -> ProxyConfig:
        return cls(
            api_base=os.getenv("CODEGHOST_API_BASE", "https://api.groq.com/openai/v1").rstrip("/"),
            default_model=os.getenv("CODEGHOST_MODEL", "llama-3.3-70b-versatile"),
            cache_size=max(16, int(os.getenv("CODEGHOST_CACHE_SIZE", "256"))),
            timeout_s=max(1.0, float(os.getenv("CODEGHOST_TIMEOUT_S", "10.0"))),
            temperature=min(1.0, max(0.0, float(os.getenv("CODEGHOST_TEMPERATURE", "0.1")))),
            max_output_lines=max(1, int(os.getenv("CODEGHOST_MAX_LINES", "14"))),
            allow_offline_fallback=os.getenv("CODEGHOST_OFFLINE_FALLBACK", "true").lower() in {"1", "true", "yes"},
        )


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
    model: str | None = None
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
            methods = [m.name for m in node.body if isinstance(m, (ast.FunctionDef, ast.AsyncFunctionDef))]
            lines.append(f"class {node.name}: methods={methods}")

    summary = "\n".join(lines)
    return (summary or source)[:max_chars]


def _brackets_balanced_after_strip(text: str, closing_char: str) -> bool:
    pairs = {")": ("(", ")"), "]": ("[", "]"), "}": ("{", "}")}
    if closing_char not in pairs:
        return text.count(closing_char) % 2 == 0
    open_ch, close_ch = pairs[closing_char]
    balance = 0
    for ch in text:
        if ch == open_ch:
            balance += 1
        elif ch == close_ch:
            balance -= 1
    return balance <= 0


def sanitize_completion(
    raw: str,
    prefix: str,
    suffix: str,
    *,
    single_line: bool = False,
    max_lines: int = 14,
) -> str:
    """Strip markdown fences, prefix echoes, and unsafe trailing suffix overlap."""
    if not raw or not raw.strip():
        return ""

    cleaned = raw.replace("\r\n", "\n").lstrip("\r")
    if _OPENING_FENCE_RE.search(cleaned):
        cleaned = _OPENING_FENCE_RE.sub("", cleaned, count=1)
    cleaned = _CLOSING_FENCE_RE.sub("", cleaned)
    middle_fence = cleaned.find("\n```")
    if middle_fence >= 0:
        cleaned = cleaned[:middle_fence]
    if not cleaned.strip():
        return ""

    last_line = prefix.rsplit("\n", 1)[-1]
    if last_line.strip() and cleaned.startswith(last_line):
        cleaned = cleaned[len(last_line) :]
    else:
        match = re.search(r"[A-Za-z0-9_.]{2,}$", last_line)
        if match and cleaned.startswith(match.group(0)):
            cleaned = cleaned[len(match.group(0)) :]

    if not cleaned.strip():
        return ""

    if single_line:
        newline_idx = cleaned.find("\n")
        if newline_idx >= 0:
            first_line = cleaned[:newline_idx]
            if first_line:
                cleaned = first_line
            else:
                lines = cleaned.splitlines()
                cleaned = f"\n{lines[1]}" if len(lines) > 1 else ""
    else:
        lines = cleaned.split("\n")
        if len(lines) > max_lines:
            cleaned = "\n".join(lines[:max_lines])

    suffix_line = next(iter(suffix.splitlines()), "").lstrip()
    if suffix_line:
        max_check = min(len(cleaned), len(suffix_line))
        for overlap in range(max_check, 0, -1):
            candidate = suffix_line[:overlap]
            if not cleaned.endswith(candidate):
                continue
            stripped = cleaned[: len(cleaned) - overlap]
            if (
                overlap == 1
                and candidate in {")", "]", "}", '"', "'"}
                and not _brackets_balanced_after_strip(stripped, candidate)
            ):
                continue
            cleaned = stripped
            break

    return "" if not cleaned.strip() else cleaned.rstrip()


class LruCompletionCache:
    """Bounded thread-safe LRU cache keyed on normalized FIM context and model."""

    def __init__(self, max_entries: int = 256) -> None:
        self._max = max_entries
        self._lock = threading.Lock()
        self._store: OrderedDict[str, str] = OrderedDict()

    @staticmethod
    def make_key(req: CompleteRequest, model: str) -> str:
        payload = (
            f"{req.file_path}|{req.language_id}|{model}|{req.single_line}|"
            f"{req.prefix[-512:]}|{req.suffix[:128]}"
        )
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

    def clear(self) -> None:
        with self._lock:
            self._store.clear()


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
    return ""


config = ProxyConfig.from_env()
cache = LruCompletionCache(max_entries=config.cache_size)


@asynccontextmanager
async def lifespan(application: FastAPI) -> AsyncIterator[None]:
    application.state.http_client = httpx.AsyncClient(timeout=config.timeout_s)
    try:
        yield
    finally:
        await application.state.http_client.aclose()


app = FastAPI(title="CodeGhost FIM Proxy", version="0.1.0", lifespan=lifespan)


def _get_http_client() -> httpx.AsyncClient:
    client = getattr(app.state, "http_client", None)
    if client is None or client.is_closed:
        client = httpx.AsyncClient(timeout=config.timeout_s)
        app.state.http_client = client
    return client


@app.get("/health")
def health() -> dict[str, Any]:
    live_cfg = ProxyConfig.from_env()
    return {
        "status": "ok",
        "api_base": live_cfg.api_base,
        "default_model": live_cfg.default_model,
        "live_api_configured": bool(resolve_api_key(None)),
    }


@app.post("/v1/complete", response_model=CompleteResponse)
async def complete(
    req: CompleteRequest,
    x_codeghost_api_key: str | None = Header(default=None),
) -> CompleteResponse:
    started = time.perf_counter()
    live_cfg = ProxyConfig.from_env()
    model = (req.model or "").strip() or live_cfg.default_model
    cache_key = LruCompletionCache.make_key(req, model)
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
        if not live_cfg.allow_offline_fallback:
            raise HTTPException(status_code=503, detail="No API key configured and offline fallback disabled.")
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

    endpoint = (
        live_cfg.api_base
        if live_cfg.api_base.endswith("/chat/completions")
        else f"{live_cfg.api_base}/chat/completions"
    )
    payload = {
        "model": model,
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
        "temperature": live_cfg.temperature,
        "max_tokens": req.max_tokens,
        "stop": ["<|file_sep|>", "<|fim_suffix|>", "\n\n\n"],
    }

    http_client = _get_http_client()
    try:
        resp = await http_client.post(
            endpoint,
            headers={"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"},
            json=payload,
        )
        resp.raise_for_status()
        data = resp.json()
    except httpx.HTTPStatusError as exc:
        raise HTTPException(
            status_code=502,
            detail=f"Upstream completion endpoint returned HTTP {exc.response.status_code}.",
        ) from exc
    except httpx.HTTPError as exc:
        raise HTTPException(status_code=502, detail=f"Upstream connection error: {exc}") from exc

    raw_completion = data.get("choices", [{}])[0].get("message", {}).get("content", "")
    cleaned = sanitize_completion(
        raw_completion,
        req.prefix,
        req.suffix,
        single_line=req.single_line,
        max_lines=live_cfg.max_output_lines,
    )
    if cleaned:
        cache.put(cache_key, cleaned)

    return CompleteResponse(
        completion=cleaned,
        backend_used=f"live_api:{model}",
        cache_hit=False,
        latency_ms=round((time.perf_counter() - started) * 1000, 2),
        compressed_context_chars=ctx_chars,
    )
