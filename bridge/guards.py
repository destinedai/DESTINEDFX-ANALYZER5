"""Global bounded response/error boundary for the Bridge ASGI app."""
from __future__ import annotations
import asyncio
import logging
from fastapi.responses import JSONResponse
log = logging.getLogger("destinedfx.bridge.guards")
def install(application) -> None:
    """Install a five-second HTTP response deadline and JSON exception boundary."""
    @application.middleware("http")
    async def bounded_json_errors(request, call_next):
        try:
            return await asyncio.wait_for(call_next(request), timeout=5.0)
        except asyncio.TimeoutError:
            log.error("Bridge request deadline exceeded: %s %s", request.method, request.url.path)
            detail = {"code": "REQUEST_TIMEOUT", "message": "Reconnecting automatically... outcome may be unknown; reconcile before retrying."}
            return JSONResponse(status_code=504, content={"success": False, "error": detail, "detail": detail})
        except Exception:
            log.exception("Unhandled Bridge route failure: %s %s", request.method, request.url.path)
            detail = {"code": "INTERNAL_ERROR", "message": "Bridge request failed safely. Reconnecting automatically..."}
            return JSONResponse(status_code=500, content={"success": False, "error": detail, "detail": detail})
