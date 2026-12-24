# SPDX-License-Identifier: Apache-2.0
"""Protocol v3 handshake payload/session helpers and secret redaction for DroidHand CLI."""

from __future__ import annotations

import re
import urllib.parse

ROUTE_CAPABILITIES = {
    "/screen/tree": "screen_read", "/screen/current": "screen_read",
    "/screen/find": "screen_read", "/screen/wait": "screen_read",
    "/screen/shot": "screenshot", "/screen/tap": "screen_tap", "/screen/longpress": "screen_tap",
    "/screen/swipe": "screen_swipe", "/screen/pinch": "screen_swipe", "/screen/drag": "screen_swipe",
    "/screen/input": "screen_input", "/screen/blind_input": "screen_input", "/screen/key": "screen_input",
    "/clipboard": "clipboard", "/screen/batch": "joint_action",
    "/vscreen/create": "vscreen", "/vscreen/status": "vscreen", "/vscreen/register": "vscreen",
    "/vscreen/destroy": "vscreen", "/vscreen/clear": "vscreen", "/vscreen/slots": "vscreen",
    "/vscreen/slot/create": "vscreen", "/vscreen/slot/destroy": "vscreen", "/vscreen/slot/idle": "vscreen",
    "/ime/status": "ime", "/ime/restore": "ime",
    "/notifications": "notifications", "/notifications/wait": "notifications",
    "/notifications/reply": "notifications",
    "/app/launch": "intent_open", "/app/shortcut": "intent_open",
    "/intent/start": "intent_open", "/intent/share": "intent_share",
}

_SECRET_KEYS = frozenset({
    "token", "confirm_token", "lease_token", "core_id",
    "x-droidhand-token", "x-droidhand-vscreen", "x-droidhand-lease",
    "password", "passcode", "secret", "bearer",
})
_SECRET_JSON_RE = re.compile(
    r'("(?:token|confirm_token|lease_token|core_id|x-droidhand-token|x-droidhand-vscreen|x-droidhand-lease|password|passcode|secret|bearer)"\s*:\s*)"[^"\r\n]*(?:"|$)',
    re.IGNORECASE,
)
_SECRET_HEADER_RE = re.compile(
    r'((?:X-DroidHand-Token|X-DroidHand-Vscreen|X-DroidHand-Lease)\s*[:=]\s*)'
    r'(?:"[^"\r\n]*(?:"|$)|\'[^\'\r\n]*(?:\'|$)|[^\s"\'\r\n,;]+)',
    re.IGNORECASE,
)
_SECRET_KV_RE = re.compile(
    r'(\b(?:token|confirm_token|lease_token|core_id|password|passcode|secret)\s*[:=]\s*)'
    r'(?:"[^"\r\n]*(?:"|$)|\'[^\'\r\n]*(?:\'|$)|[^\s"\'\r\n,;&]+)',
    re.IGNORECASE,
)
_BEARER_RE = re.compile(r'(\bBearer\s+)[^\s"\'\r\n,;]+', re.IGNORECASE)


def route_capability(path: str) -> str | None:
    return ROUTE_CAPABILITIES.get((path or "").split("?", 1)[0])


def redact_secrets(value):
    """错误输出脱敏：bootstrap/日志/响应头/口令里的敏感值只保留占位符。"""
    if isinstance(value, dict):
        result = {}
        for key, item in value.items():
            if (isinstance(key, str) and key.lower() in _SECRET_KEYS
                    and item and not isinstance(item, bool)):
                result[key] = "***"
            else:
                result[key] = redact_secrets(item)
        return result
    if isinstance(value, list):
        return [redact_secrets(item) for item in value]
    if isinstance(value, tuple):
        return tuple(redact_secrets(item) for item in value)
    if isinstance(value, str):
        text = _SECRET_JSON_RE.sub(r'\1"***"', value)
        text = _SECRET_HEADER_RE.sub(r'\1***', text)
        text = _SECRET_KV_RE.sub(r'\1***', text)
        text = _BEARER_RE.sub(r'\1***', text)
        return text
    return value


def build_handshake_hello(connection_id: str, owned_features) -> dict:
    return {
        "protocolVersion": 3, "buildId": "droidhand-cli-v3",
        "connection_id": connection_id,
        "features": {k: True for k in sorted(owned_features)},
    }


def resolve_handshake_response(res: dict, default_conn_id: str, owned_features, negotiator) -> tuple[dict | None, dict]:
    if res.get("ok") is True and ("protocolVersion" in res or "protocol" in res):
        neg = negotiator(res, {k: True for k in owned_features})
        if not neg.get("ok"):
            err = neg.get("error", "unsupported_protocol")
            return {"active": False, "failed": True, "error": err, "features": {}}, {
                "ok": False, "status": "unsupported", "executed": False, "error": err,
            }
        state = {
            "active": True, "failed": False,
            "connectionId": str(res.get("connection_id") or default_conn_id),
            "epoch": int(res.get("revocation_epoch") or 0),
            "features": neg["features"],
        }
        return state, {**res, "features": neg["features"], "connection_id": state["connectionId"]}
    if res.get("ok") is False and res.get("error") not in (None, "not_found") and res.get("http") not in (404, 405, 501):
        return {"active": False, "failed": True, "error": res.get("error"), "features": {}}, res
    return None, res


def prepare_auth_request(state: dict | None, path: str, method: str, payload, owned_features, next_seq_fn):
    clean = (path or "").split("?", 1)[0]
    if clean in ("/health", "/handshake", "/kill_switch") or state is None:
        return None, path, payload
    if not state.get("active"):
        return {
            "ok": False, "status": "unsupported" if state.get("failed") else "cancelled",
            "executed": False, "error": state.get("error") or state.get("revoked_reason") or "session_revoked",
        }, path, payload
    cap = route_capability(clean)
    if cap and (cap not in owned_features or state["features"].get(cap) is not True):
        return {
            "ok": False, "status": "unsupported", "executed": False,
            "error": "capability_disabled", "capability": cap,
        }, path, payload
    req_id = f"{state['connectionId']}-{next_seq_fn()}"
    if (method or "GET").upper() == "POST":
        next_p = dict(payload) if isinstance(payload, dict) else {}
        next_p.setdefault("connection_id", state["connectionId"])
        next_p.setdefault("request_id", req_id)
        if state.get("epoch", 0) > 0:
            next_p.setdefault("revocation_epoch", state["epoch"])
        return None, path, next_p
    qs = urllib.parse.urlencode({k: v for k, v in (
        ("connection_id", state["connectionId"]),
        ("request_id", req_id),
        ("revocation_epoch", state.get("epoch") or ""),
    ) if v != ""})
    return None, f"{path}{'&' if '?' in path else '?'}{qs}", payload
