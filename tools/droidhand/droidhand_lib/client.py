# SPDX-License-Identifier: Apache-2.0
"""DroidHand CLI HTTP transport, config persistence, redaction, and error formatting."""

from __future__ import annotations

import contextlib
import http.client
import io
import json
import os
import re
import socket
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

from .auth_handshake import (
    ROUTE_CAPABILITIES,
    build_handshake_hello,
    prepare_auth_request,
    redact_secrets,
    resolve_handshake_response,
    route_capability,
)

READ_ONLY_BRIDGE_POST_PATHS = frozenset({"/screen/wait"})

COMPANION_HOST_PACKAGES = frozenset({"ha.chi.neo", "ha.chi.codnexture"})
UIA_HOST_PACKAGES = frozenset({"ha.chi.neo", "ha.chi.codnexture", "ha.chi.mia", "cc.codroid", "cc.fork.v4"})
UIA_SYSTEM_BLOCKED_PACKAGES = frozenset({"com.local.droidhand", "com.android.systemui"})
UIA_BLOCKED_PACKAGES = set(UIA_HOST_PACKAGES | UIA_SYSTEM_BLOCKED_PACKAGES)
UIA_PROTECTED_PACKAGES = frozenset({
    # 系统权限、安装包确认、凭据与 VPN 授权框
    "com.android.permissioncontroller", "com.google.android.permissioncontroller",
    "com.android.packageinstaller", "com.google.android.packageinstaller", "com.miui.packageinstaller",
    "com.miui.securitycenter", "com.oplus.appdetail", "com.vivo.permissionmanager", "com.huawei.systemmanager",
    "com.android.vpndialogs", "com.android.credentialmanager", "com.android.keychain",
    # 支付与数字钱包
    "com.eg.android.AlipayGphone", "com.unionpay", "com.paypal.android.p2pmobile",
    "com.google.android.apps.walletnfcrel", "com.mipay.wallet", "com.huawei.wallet",
    "com.finshell.wallet", "com.nearme.atlas", "com.vivo.wallet",
    # 手机银行与金融客户端
    "com.icbc", "com.chinamworld.main", "com.chinamworld.bocmbci", "com.android.bankabc",
    "com.bankcomm.Bankcomm", "cmb.pb", "com.yitong.mbank.psbc", "com.ecitic.bank.mobile",
    "cn.com.spdb.mobilebank.per", "cn.com.cmbc.newmbank", "com.cebbank.mobile.cemb",
    "com.pingan.paces.ccms", "com.cib.cibmb", "com.hxb.mobile.client",
    "com.webank.wemoney", "com.mybank.android.phone", "hk.com.hsbc.hsbchkmobilebanking", "com.chase.sig.android",
    # 2FA 动态口令与密码管理器
    "com.google.android.apps.authenticator2", "com.azure.authenticator", "com.duosecurity.duomobile",
    "com.authy.authy", "com.beemdevelopment.aegis", "org.fedorahosted.freeotp", "org.fedorahosted.freeotpplus",
    "me.jmh.authenticatorpro", "com.twofasapp",
    "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.dashlane", "com.lastpass.lpandroid",
    "proton.android.pass", "com.kunzisoft.keepass.free", "com.kunzisoft.keepass.libre",
})
UIA_IME_HINTS = ("inputmethod", "inputservice", ".ime", ".input")
OWNED_BRIDGE_FEATURES = frozenset({
    "screen_read", "screenshot", "screen_tap", "screen_swipe",
    "screen_input", "clipboard", "joint_action", "vscreen",
    "ime", "notifications", "intent_open", "intent_share",
})
_LEGACY_PROVEN_FEATURES = frozenset({
    "screen_read", "screenshot", "screen_tap", "screen_swipe",
    "screen_input", "clipboard", "intent_open", "intent_share",
})


def is_protected_package(pkg: str) -> bool:
    return bool(pkg and (pkg in UIA_PROTECTED_PACKAGES or pkg.startswith("keepass2android.")))


def _allow_companion_hosts() -> bool:
    return os.environ.get("DROIDHAND_ALLOW_COMPANION_HOSTS", "").strip() == "1"


def _resolve_current_caller(current_caller: str | None = None) -> str:
    if isinstance(current_caller, str) and current_caller.strip():
        return current_caller.strip()
    return (os.environ.get("DROIDHAND_CALLER_PACKAGE") or os.environ.get("CCAPP_PACKAGE") or "").strip()


def is_host_package(pkg: str) -> bool:
    if not pkg or pkg not in UIA_HOST_PACKAGES:
        return False
    return not (_allow_companion_hosts() and pkg in COMPANION_HOST_PACKAGES)


def is_uia_blocked_package(pkg: str, current_caller: str | None = None) -> bool:
    cleaned = pkg.strip() if isinstance(pkg, str) else ""
    if not cleaned:
        return False
    caller = _resolve_current_caller(current_caller)
    return bool((caller and cleaned == caller) or is_host_package(cleaned) or cleaned in UIA_SYSTEM_BLOCKED_PACKAGES)


def negotiate_bridge_handshake(payload, client_features: dict | None = None) -> dict:
    """Negotiate Protocol v3 handshake ({protocolVersion, buildId, features})."""
    if not isinstance(payload, dict):
        return {"ok": False, "status": "unsupported", "error": "invalid_handshake"}
    raw_ver = payload.get("protocolVersion") if "protocolVersion" in payload else payload.get("protocol")
    if isinstance(raw_ver, bool) or not isinstance(raw_ver, int) or raw_ver <= 0 or raw_ver > 3:
        return {"ok": False, "status": "unsupported", "error": "unsupported_protocol"}
    build_id = payload.get("buildId").strip() if isinstance(payload.get("buildId"), str) else ""
    raw_features = payload.get("features")
    if "features" in payload and not isinstance(raw_features, dict):
        return {"ok": False, "status": "unsupported", "error": "invalid_features"}
    if raw_ver == 3 and "protocolVersion" in payload and not build_id:
        return {"ok": False, "status": "unsupported", "error": "missing_build_id"}
    legacy_peer = raw_ver < 3 or raw_features is None
    features = {
        name: bool(((name in _LEGACY_PROVEN_FEATURES) if legacy_peer else (raw_features.get(name) is True))
                   and ((client_features.get(name) is True) if isinstance(client_features, dict) else True))
        for name in sorted(OWNED_BRIDGE_FEATURES)
    }
    fallback_ver = payload.get("version") if isinstance(payload.get("version"), str) else ""
    return {
        "ok": True, "protocolVersion": raw_ver,
        "buildId": build_id or (f"legacy-{fallback_ver}" if fallback_ver else "legacy"),
        "legacyPeer": legacy_peer, "features": features,
    }


def default_config_path() -> str:
    return (
        os.environ.get("DROIDHAND_CONFIG")
        or os.path.join(os.path.expanduser("~"), ".config", "droidhand", "config.json")
    )


def load_config(path=None) -> dict:
    target = path or default_config_path()
    try:
        with open(target, "r", encoding="utf-8") as handle:
            data = json.load(handle)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def save_config(data: dict, path=None) -> str:
    target = path or default_config_path()
    directory = os.path.dirname(os.path.abspath(target))
    if directory:
        os.makedirs(directory, mode=0o700, exist_ok=True)
    tmp_path = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", dir=directory or ".",
            prefix=".config.", suffix=".tmp", delete=False,
        ) as handle:
            tmp_path = handle.name
            os.chmod(tmp_path, 0o600)
            json.dump(data, handle, ensure_ascii=False, indent=2)
            handle.flush()
            os.fsync(handle.fileno())
        os.chmod(tmp_path, 0o600)
        os.replace(tmp_path, target)
        tmp_path = None
        return target
    finally:
        if tmp_path:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass  # best-effort temp config cleanup


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


LOCAL_HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


class CliError(RuntimeError):
    def __init__(self, message: str, error: str = "invalid_arguments",
                 code: int = 2, extra: dict | None = None):
        super().__init__(message)
        self.error = error
        self.code = code
        self.extra = dict(extra) if extra else {}


def die(message: str, code: int = 2, error: str = "invalid_arguments", **extra):
    raise CliError(message, error=error, code=code, extra=extra)


def print_json(value) -> None:
    print(json.dumps(value, ensure_ascii=False, indent=2))


def capture_last_result(args, result):
    if isinstance(result, dict):
        args._last_result = result
    return result


def header_str(headers, name: str):
    if not isinstance(headers, dict):
        return None
    target = name.lower()
    for key, value in headers.items():
        if isinstance(key, str) and key.lower() == target:
            text = str(value).strip()
            return text if text else None
    return None


def header_int(headers, name: str):
    val = header_str(headers, name)
    if val is None:
        return None
    try:
        parsed = int(val)
        return parsed if parsed > 0 else None
    except (TypeError, ValueError):
        return None


def discover_bridge_url(ports=range(18765, 18775), timeout: float = 0.5):
    for port in ports:
        url = f"http://127.0.0.1:{int(port)}"
        req = urllib.request.Request(url + "/health", method="GET")
        try:
            with LOCAL_HTTP.open(req, timeout=timeout) as resp:
                data = json.loads(resp.read().decode("utf-8"))
            if isinstance(data, dict) and data.get("ok") and data.get("service") == "droidhand":
                return url
        except Exception:
            continue
    return None


def is_read_only_bridge_request(method: str, path: str) -> bool:
    m = (method or "GET").strip().upper()
    if m == "GET":
        return True
    if m == "POST":
        return (path or "").split("?", 1)[0] in READ_ONLY_BRIDGE_POST_PATHS
    return False


class BridgeTransportError(urllib.error.URLError):
    def __init__(self, reason, *, error: str, outcome_unknown: bool = False,
                 cause: str = "", retried: bool = False):
        super().__init__(reason)
        self.error = error
        self.outcome_unknown = outcome_unknown
        self.cause = cause
        self.retried = retried

    def to_payload(self, url: str = "") -> dict:
        detail = redact_secrets(str(self.reason))
        if self.outcome_unknown:
            payload = {
                "ok": False, "error": "write_outcome_unknown", "outcome": "unknown",
                "recheck_required": True, "retried": False,
                "cause": self.cause or "bridge_unreachable", "detail": detail,
            }
        else:
            payload = {"ok": False, "error": self.error, "retried": self.retried, "detail": detail}
        if url:
            payload["url"] = url
        return payload


class Client:
    KEEPALIVE_IDLE_TTL_S = 1.8

    def __init__(self, base_url: str, token: str, timeout: float = 30.0):
        try:
            parsed = urllib.parse.urlsplit(base_url)
            port = parsed.port
        except ValueError as exc:
            raise RuntimeError("无效的 DroidHand 本机地址") from exc
        if (parsed.scheme != "http" or parsed.hostname != "127.0.0.1"
                or parsed.netloc != f"127.0.0.1:{port}" or port is None or port < 1
                or parsed.path not in ("", "/") or parsed.query or parsed.fragment):
            raise RuntimeError("DroidHand 地址应为 http://127.0.0.1:<端口>，不能使用远端地址")
        self.base = f"http://127.0.0.1:{port}"
        self.token = token
        self.timeout = timeout
        self._port = port
        self._conn = None
        self._conn_last_used = 0.0
        self._conn_lock = threading.RLock()
        self._allow_retry = True
        self.last_headers: dict[str, str] = {}
        self.completed_requests = 0
        self.transmitted_write = False
        self.handshake_state = None
        self._connection_id = f"py-{os.getpid()}-{id(self):x}"
        self._req_seq = 0

    def close(self) -> None:
        self.revoke_local_session("closed")
        with self._conn_lock:
            self._close_connection()

    def revoke_local_session(self, reason: str = "revoked") -> None:
        if isinstance(self.handshake_state, dict):
            self.handshake_state = {**self.handshake_state, "active": False, "revoked_reason": reason}

    def handshake(self, client_hello: dict | None = None) -> dict:
        hello = client_hello if isinstance(client_hello, dict) else build_handshake_hello(self._connection_id, OWNED_BRIDGE_FEATURES)
        res = self.json("/handshake", "POST", hello)
        next_state, out = resolve_handshake_response(res, self._connection_id, OWNED_BRIDGE_FEATURES, negotiate_bridge_handshake)
        if next_state is not None:
            self.handshake_state = next_state
        return out

    def _next_seq(self) -> int:
        self._req_seq += 1
        return self._req_seq

    def _prepare_auth_request(self, path: str, method: str, payload):
        return prepare_auth_request(self.handshake_state, path, method, payload, OWNED_BRIDGE_FEATURES, self._next_seq)

    def _close_connection(self) -> None:
        conn = self._conn
        self._conn, self._conn_last_used = None, 0.0
        if conn is not None:
            with contextlib.suppress(Exception):
                conn.close()

    def _get_connection(self):
        if self._conn is not None and (
            (time.monotonic() - self._conn_last_used) > self.KEEPALIVE_IDLE_TTL_S or self._conn.sock is None
        ):
            self._close_connection()
        if self._conn is None:
            conn = http.client.HTTPConnection("127.0.0.1", self._port, timeout=self.timeout)
            conn.connect()
            if conn.sock is not None:
                with contextlib.suppress(OSError):
                    conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self._conn, self._conn_last_used = conn, time.monotonic()
            return conn, False
        self._conn.timeout = self.timeout
        if self._conn.sock is not None:
            with contextlib.suppress(OSError):
                self._conn.sock.settimeout(self.timeout)
        return self._conn, True

    @staticmethod
    def _classify_transport_exc(exc, read_only: bool, response_started: bool, retried: bool = False):
        if isinstance(exc, (TimeoutError, socket.timeout)):
            cause, read_err = "request_timeout", "request_timeout"
        elif response_started:
            cause, read_err = "incomplete_response", "incomplete_response"
        else:
            cause, read_err = "bridge_unreachable", "connection_failed"
        if not read_only:
            return BridgeTransportError(exc, error="write_outcome_unknown", outcome_unknown=True, cause=cause)
        return BridgeTransportError(exc, error=read_err, cause=cause, retried=retried)

    def _request(self, path: str, method: str = "GET", payload=None, extra_headers=None, allow_retry=None):
        url = self.base + path
        data = None
        headers = {"Host": f"127.0.0.1:{self._port}", "Connection": "keep-alive"}
        if self.token:
            headers["X-DroidHand-Token"] = self.token
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
            headers["Content-Length"] = str(len(data))
        if extra_headers:
            headers.update(extra_headers)

        read_only = is_read_only_bridge_request(method, path)
        can_retry = self._allow_retry if allow_retry is None else bool(allow_retry)
        max_attempts = 2 if (read_only and can_retry) else 1

        with self._conn_lock:
            for attempt in range(max_attempts):
                try:
                    conn, _ = self._get_connection()
                except (OSError, http.client.HTTPException) as exc:
                    self._close_connection()
                    is_to = isinstance(exc, (TimeoutError, socket.timeout))
                    err = "request_timeout" if is_to else "connection_failed"
                    cause = "request_timeout" if is_to else (
                        "connection_refused" if isinstance(exc, ConnectionRefusedError) else "bridge_unreachable"
                    )
                    raise BridgeTransportError(exc, error=err, cause=cause) from exc

                if not read_only:
                    self.transmitted_write = True
                try:
                    conn.request(method, path, body=data, headers=headers)
                    resp = conn.getresponse()
                except (http.client.RemoteDisconnected, http.client.BadStatusLine,
                        ConnectionResetError, BrokenPipeError, ConnectionAbortedError, EOFError) as exc:
                    self._close_connection()
                    if read_only and can_retry and attempt == 0:
                        continue
                    raise self._classify_transport_exc(exc, read_only, False, retried=(attempt > 0)) from exc
                except (TimeoutError, socket.timeout, OSError, http.client.HTTPException) as exc:
                    self._close_connection()
                    raise self._classify_transport_exc(exc, read_only, False) from exc

                hdrs_dict = {k.lower(): v for k, v in resp.getheaders()}
                self.last_headers = hdrs_dict
                ctype = hdrs_dict.get("content-type", "")
                conn_hdr = hdrs_dict.get("connection", "").lower()

                try:
                    if resp.status in (204, 304) or method.upper() == "HEAD":
                        body = b""
                        resp.close()
                    else:
                        body = resp.read()
                        if resp.length is not None and resp.length > 0:
                            raise http.client.IncompleteRead(body, resp.length)
                except (TimeoutError, socket.timeout, OSError, http.client.HTTPException, EOFError) as exc:
                    self._close_connection()
                    raise self._classify_transport_exc(exc, read_only, True) from exc

                self.completed_requests += 1
                if resp.will_close or conn_hdr == "close" or resp.status >= 400:
                    self._close_connection()
                else:
                    self._conn_last_used = time.monotonic()

                if resp.status >= 300:
                    raise urllib.error.HTTPError(
                        url, resp.status, resp.reason, resp.headers, io.BytesIO(body)
                    )
                if ctype.startswith("image/"):
                    return body, ctype
                try:
                    return json.loads(body.decode("utf-8")), ctype
                except Exception:
                    return body, ctype

    @staticmethod
    def _http_error_json(exc: urllib.error.HTTPError):
        if exc.code < 400:
            return None, ""
        raw_body = b""
        try:
            raw_body = exc.read()
        except Exception:
            raw_body = b""
        exc._cached_body = raw_body
        ctype = exc.headers.get("Content-Type", "") if exc.headers else ""
        try:
            parsed = json.loads(raw_body.decode("utf-8"))
        except Exception:
            return None, ctype
        if isinstance(parsed, dict):
            parsed["ok"] = False
            parsed["http"] = exc.code
            with contextlib.suppress(Exception):
                exc.close()
            return parsed, ctype
        return None, ctype

    def json(self, path: str, method: str = "GET", payload=None) -> dict:
        blocked, req_path, req_payload = self._prepare_auth_request(path, method, payload)
        if blocked is not None:
            return blocked
        try:
            result, _ = self._request(req_path, method, req_payload)
        except urllib.error.HTTPError as exc:
            parsed, _ = self._http_error_json(exc)
            if parsed is not None:
                if parsed.get("error") in ("session_revoked", "revoked_or_mismatched_epoch", "kill_switch_active"):
                    self.revoke_local_session(str(parsed.get("error")))
                return parsed
            raise
        if isinstance(result, dict):
            if result.get("error") in ("session_revoked", "revoked_or_mismatched_epoch", "kill_switch_active"):
                self.revoke_local_session(str(result.get("error")))
            return result
        return {"ok": False, "error": "non_json_response"}

    def raw(self, path: str, extra_headers=None):
        blocked, req_path, _ = self._prepare_auth_request(path, "GET", None)
        if blocked is not None:
            return blocked, "application/json"
        try:
            return self._request(req_path, extra_headers=extra_headers) if extra_headers is not None else self._request(req_path)
        except urllib.error.HTTPError as exc:
            parsed, ctype = self._http_error_json(exc)
            if parsed is not None:
                if parsed.get("error") in ("session_revoked", "revoked_or_mismatched_epoch", "kill_switch_active"):
                    self.revoke_local_session(str(parsed.get("error")))
                return parsed, ctype
            raise

    def screen_size(self):
        """从 /health 取当前真实屏幕像素，用于 --norm 换算。"""
        health = self.json("/health")
        if not health.get("ok"):
            raise RuntimeError(f"health_failed: {health.get('error', 'unknown')}")
        screen = health.get("screen") or []
        try:
            width, height = int(screen[0]), int(screen[1])
        except (IndexError, TypeError, ValueError):
            raise RuntimeError("screen_size_unavailable")
        if width <= 0 or height <= 0:
            raise RuntimeError("screen_size_unavailable")
        return width, height


def check_result(result: dict, client: Client | None = None, display: int = 0,
                 json_mode: bool = False, diagnose_fn=None) -> int:
    if result.get("ok"):
        return 0
    if json_mode:
        print_json(result)
        return 1
    error = result.get("error", "unknown_error")
    print(f"失败：{error}")
    for key in ("hint", "detail", "query", "package", "launchable_apps", "stage",
                "original_error", "coords"):
        if key in result:
            print(f"  {key}: {result[key]}")
    candidates = result.get("candidates")
    if candidates:
        print("  候选：")
        for item in candidates:
            print(f"    {item.get('label', '')}  {item.get('package', '')}")
    if client is not None and display > 0 and callable(diagnose_fn):
        for line in diagnose_fn(client, display):
            print(f"  副屏：{line}")
    return 1


def emit_main_error(exc: Exception, json_mode: bool, client_base: str) -> int:
    def _out(payload: dict, text: str, rc: int, stream=sys.stderr) -> int:
        if json_mode:
            print_json(payload)
        else:
            print(text, file=stream)
        return rc

    if isinstance(exc, CliError):
        payload = {"ok": False, "error": exc.error, "detail": redact_secrets(str(exc))}
        if exc.extra: payload.update(redact_secrets(exc.extra))
        return _out(payload, f"失败：{payload['detail']}", exc.code)
    if isinstance(exc, urllib.error.HTTPError):
        raw_body = getattr(exc, "_cached_body", None)
        if raw_body is None:
            try: raw_body = exc.read()
            except Exception: raw_body = b""
        body = raw_body.decode("utf-8", "replace") if isinstance(raw_body, bytes) else str(raw_body)
        try:
            cand = json.loads(body)
            parsed = redact_secrets(cand) if isinstance(cand, dict) else None
        except Exception: parsed = None
        if parsed is not None:
            parsed["ok"], parsed["http"] = False, exc.code
            payload = parsed
        else:
            payload = {"ok": False, "error": "unauthorized" if exc.code == 401 else f"http_{exc.code}",
                       "http": exc.code, "detail": redact_secrets(body)[:300]}
        msg = ("失败：Token 不对（HTTP 401）。用 --token 或 DROIDHAND_TOKEN 指定。"
               if exc.code == 401 else f"失败：HTTP {exc.code} {redact_secrets(body)[:300]}")
        return _out(payload, msg, 1, stream=sys.stdout)
    if isinstance(exc, (TimeoutError, socket.timeout)):
        detail = redact_secrets(str(exc))
        return _out({"ok": False, "error": "request_timeout", "detail": detail}, f"失败：请求超时（{detail}）", 1)
    if isinstance(exc, urllib.error.URLError):
        reason_text = redact_secrets(str(exc.reason))
        if isinstance(exc, BridgeTransportError) and (exc.outcome_unknown or exc.error == "incomplete_response"):
            label = f"写操作结果未知（{exc.cause}）" if exc.outcome_unknown else "响应不完整"
            return _out(exc.to_payload(client_base), f"失败：{label}（{reason_text}）", 1)
        if isinstance(exc.reason, (TimeoutError, socket.timeout)):
            return _out({"ok": False, "error": "request_timeout", "detail": reason_text}, f"失败：请求超时（{reason_text}）", 1)
        hint = "请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。"
        return _out({"ok": False, "error": "connection_failed", "url": client_base, "detail": reason_text, "hint": hint},
                    f"失败：连不上 {client_base}（{reason_text}）\n      {hint}", 2, stream=sys.stdout)
    if isinstance(exc, RuntimeError):
        detail = redact_secrets(str(exc))
        return _out({"ok": False, "error": "runtime_error", "detail": detail}, f"失败：{detail}", 2)
    raise exc
