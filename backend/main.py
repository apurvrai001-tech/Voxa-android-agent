from collections import defaultdict, deque
import hmac
import os
import re
import shutil
import subprocess
import tempfile
import time
from typing import Deque, Dict
import uuid

from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, Response

from providers import MultiModelOrchestrator, _sanitize_text
from schemas import AskRequest, AskResponse, RefineRequest, TtsRequest

MAX_BODY_BYTES = 32 * 1024
_DEFAULT_CORS = "http://localhost,http://127.0.0.1,http://10.0.2.2"
_ALLOWED_ORIGINS = [
    o.strip()
    for o in os.getenv("VOXA_CORS_ORIGINS", _DEFAULT_CORS).split(",")
    if o.strip()
]
_RATE_BUCKETS: Dict[str, Deque[float]] = defaultdict(deque)

_IS_PROD = os.getenv("VOXA_ENV", "dev").strip().lower() == "production"
_REQ_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")

app = FastAPI(
    title="Voxa Open-Source GenUI Backend",
    version="0.1.0",
    description="Multi-model open-source orchestrator (Ollama, vLLM/llama.cpp, ensemble, rule fallback) emitting strict VoxaContract JSON.",
    docs_url=None if _IS_PROD else "/docs",
    redoc_url=None if _IS_PROD else "/redoc",
    openapi_url=None if _IS_PROD else "/openapi.json",
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=_ALLOWED_ORIGINS,
    allow_methods=["GET", "POST"],
    allow_headers=["Content-Type", "Authorization", "X-Voxa-Token"],
)


@app.middleware("http")
async def security_middleware(request: Request, call_next):
    content_len = request.headers.get("content-length")
    if content_len and content_len.isdigit() and int(content_len) > MAX_BODY_BYTES:
        return JSONResponse(status_code=413, content={"detail": "Request payload too large"})

    limit = int(os.getenv("VOXA_RATE_LIMIT_PER_MIN", "120"))
    if limit > 0:
        client_ip = request.client.host if request.client else "unknown"
        now = time.monotonic()
        bucket = _RATE_BUCKETS[client_ip]
        while bucket and (now - bucket[0]) > 60.0:
            bucket.popleft()
        if len(bucket) >= limit:
            return JSONResponse(status_code=429, content={"detail": "Rate limit exceeded"})
        bucket.append(now)

    raw_req_id = request.headers.get("x-request-id", "").strip()
    req_id = raw_req_id if _REQ_ID_RE.match(raw_req_id) else uuid.uuid4().hex

    response = await call_next(request)
    response.headers["X-Request-ID"] = req_id
    response.headers["X-Content-Type-Options"] = "nosniff"
    response.headers["X-Frame-Options"] = "DENY"
    response.headers["Cache-Control"] = "no-store"
    response.headers["Referrer-Policy"] = "no-referrer"
    response.headers["Content-Security-Policy"] = "default-src 'none'"
    return response


def require_api_token(
    authorization: str | None = Header(default=None),
    x_voxa_token: str | None = Header(default=None),
) -> None:
    expected = os.getenv("VOXA_API_TOKEN", "").strip()
    if not expected:
        return
    supplied = ""
    if authorization and authorization.lower().startswith("bearer "):
        supplied = authorization[7:].strip()
    elif x_voxa_token:
        supplied = x_voxa_token.strip()
    if not supplied or not hmac.compare_digest(supplied, expected):
        raise HTTPException(status_code=401, detail="Unauthorized")


orchestrator = MultiModelOrchestrator()


@app.get("/v1/health")
async def health():
    discovered = await orchestrator.discover()
    return {
        "status": "ok",
        "providers": {
            "ollama": len(discovered["ollama"]) > 0,
            "openai_compat": len(discovered["openai_compat"]) > 0,
            "rule_fallback": True,
        },
        "models": discovered,
    }


@app.get("/v1/models")
async def models():
    discovered = await orchestrator.discover()
    return {
        "modes": ["auto", "ensemble"],
        "recommended": [
            "qwen2.5:7b-instruct",
            "llama3.1:8b",
            "mistral:7b-instruct",
            "gemma2:9b",
        ],
        "discovered": discovered,
    }


@app.post("/v1/ask", response_model=AskResponse, dependencies=[Depends(require_api_token)])
async def ask(req: AskRequest):
    return await orchestrator.ask(req)


@app.post("/v1/refine", response_model=AskResponse, dependencies=[Depends(require_api_token)])
async def refine(req: RefineRequest):
    return await orchestrator.refine(req)


@app.post("/v1/tts", dependencies=[Depends(require_api_token)])
def tts_synthesize(req: TtsRequest):
    if not shutil.which("say"):
        raise HTTPException(status_code=501, detail="Local TTS synthesizer unavailable on this host")
    safe_text = _sanitize_text(req.text, 500).strip()
    if not safe_text:
        raise HTTPException(status_code=422, detail="Empty text")
    fd, tmp_path = tempfile.mkstemp(prefix="voxa_tts_", suffix=".wav")
    os.close(fd)
    voice = os.getenv("VOXA_TTS_VOICE", "Samantha").strip() or "Samantha"
    rate = os.getenv("VOXA_TTS_RATE", "172").strip() or "172"
    try:
        subprocess.run(
            ["say", "-v", voice, "-r", rate, "-o", tmp_path, "--data-format=LEI16@22050", "--", safe_text],
            check=True,
            timeout=10,
            shell=False,
        )
        with open(tmp_path, "rb") as f:
            wav_bytes = f.read()
        return Response(content=wav_bytes, media_type="audio/wav")
    except Exception:
        raise HTTPException(status_code=500, detail="TTS synthesis failed")
    finally:
        try:
            os.remove(tmp_path)
        except OSError:
            pass


@app.post("/v1/stt", dependencies=[Depends(require_api_token)])
async def stt_placeholder():
    raise HTTPException(
        status_code=501,
        detail="faster-whisper is optional and not installed in this environment. Install faster-whisper to enable local open-source STT.",
    )
