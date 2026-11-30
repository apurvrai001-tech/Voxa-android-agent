from collections import defaultdict, deque
import hmac
import io
import os
from pathlib import Path
import re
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

_MODELS_DIR = Path(__file__).resolve().parent / "models"
_KOKORO_MODEL = _MODELS_DIR / "kokoro-v1.0.int8.onnx"
_KOKORO_VOICES = _MODELS_DIR / "voices-v1.0.bin"
_KOKORO_ALLOWED_VOICES = {"af_heart", "af_bella", "af_sarah", "af_nicole", "af_sky", "am_adam"}
_kokoro_instance = None


def _get_kokoro():
    global _kokoro_instance
    if _kokoro_instance is not None:
        return _kokoro_instance
    if not (_KOKORO_MODEL.exists() and _KOKORO_VOICES.exists()):
        return None
    try:
        from kokoro_onnx import Kokoro
        _kokoro_instance = Kokoro(str(_KOKORO_MODEL), str(_KOKORO_VOICES))
        return _kokoro_instance
    except Exception:
        return None


@app.get("/v1/health")
async def health():
    discovered = await orchestrator.discover()
    return {
        "status": "ok",
        "providers": {
            "ollama": len(discovered["ollama"]) > 0,
            "openai_compat": len(discovered["openai_compat"]) > 0,
            "kokoro_tts": _KOKORO_MODEL.exists() and _KOKORO_VOICES.exists(),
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
    kokoro = _get_kokoro()
    if kokoro is None:
        raise HTTPException(status_code=501, detail="Kokoro TTS model files not installed")
    safe_text = _sanitize_text(req.text, 500).strip()
    if not safe_text:
        raise HTTPException(status_code=422, detail="Empty text")
    voice = req.voice if req.voice in _KOKORO_ALLOWED_VOICES else "af_heart"
    try:
        import soundfile as sf
        samples, sr = kokoro.create(safe_text, voice=voice, speed=0.98, lang="en-us")
        buf = io.BytesIO()
        sf.write(buf, samples, sr, format="WAV", subtype="PCM_16")
        return Response(content=buf.getvalue(), media_type="audio/wav")
    except Exception:
        raise HTTPException(status_code=500, detail="Kokoro TTS synthesis failed")


@app.post("/v1/stt", dependencies=[Depends(require_api_token)])
async def stt_placeholder():
    raise HTTPException(
        status_code=501,
        detail="faster-whisper is optional and not installed in this environment. Install faster-whisper to enable local open-source STT.",
    )
