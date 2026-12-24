# SPDX-License-Identifier: Apache-2.0
"""Shared test helpers for DroidHand protocol, loopback, MCP, and Java-domain tests."""

from __future__ import annotations

import contextlib
from http.server import HTTPServer, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import subprocess
import threading
import unittest

ROOT = Path(__file__).resolve().parents[1]
JAVA_DIR = ROOT / "app" / "src" / "main" / "java" / "com" / "local" / "droidhand"
RES_DIR = ROOT / "app" / "src" / "main" / "res"
MCP_SCRIPT = ROOT / "droidhand-mcp.mjs"
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

JAVA_DOMAINS: dict[str, tuple[str, ...]] = {
    "bridge": ("HttpServer", "BridgeRoutes", "BridgeParams", "ShotRoutes", "ScreenRoutes", "AppRoutes", "ManageRoutes", "ActionChecks", "WireFormat"),
    "vscore": ("VsCore", "SlotRegistry", "CoreFrames", "CoreInput", "CoreLaunch", "CoreProtocol", "CoreExec", "WireFormat"),
    "a11y": ("TreeCapture", "ObserveFlow", "TextInputFlow", "DroidAccessibilityService"),
    "vscreen_mgr": ("VscreenManager", "VscreenStatus", "CoreHttpTransport"),
    "batch": ("BatchExecutor", "ActionChecks"),
    "protected": ("ProtectedPackages",),
    "main_activity": ("MainActivity",),
    "grid": ("ScreenGrid",),
    "window": ("WindowCollector",),
    "tree": ("TreeWalker",),
    "snapshot": ("SnapshotCache",),
    "annotator": ("ScreenAnnotator",),
    "intent": ("IntentLauncher",),
    "file_provider": ("DroidFileProvider",),
    "input": ("InputController",),
    "safety": ("SafetyPolicy",),
    "ime": ("DroidHandImeService",),
    "notifications": ("DroidNotificationListener",),
    "app_index": ("AppIndex",),
    "clipboard": ("ClipboardHelper",),
    "bridge_service": ("HttpBridgeService",),
}


class _ReuseHTTPServer(HTTPServer):
    allow_reuse_address = True


class _ReuseThreadingHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True


@contextlib.contextmanager
def loopback_http_server(handler_cls, *, threaded: bool = False, keep_alive: bool = False):
    """Run a temporary 127.0.0.1 ephemeral HTTP server in a daemon thread."""
    effective_handler = handler_cls
    if keep_alive and getattr(handler_cls, "protocol_version", "HTTP/1.0") == "HTTP/1.0":
        class _KeepAliveHandler(handler_cls):
            protocol_version = "HTTP/1.1"
        effective_handler = _KeepAliveHandler

    server_cls = _ReuseThreadingHTTPServer if threaded else _ReuseHTTPServer
    server = server_cls(("127.0.0.1", 0), effective_handler)
    worker = threading.Thread(target=server.serve_forever, daemon=True)
    worker.start()
    try:
        yield server
    finally:
        server.shutdown()
        server.server_close()
        worker.join(timeout=2.0)


def make_isolated_mcp_env(
    tmp_dir: str | Path,
    bridge_port: int | None,
    token: str = "mcp-test-token",
    *,
    extra_env: dict[str, str | None] | None = None,
    include_config: bool = True,
) -> dict[str, str]:
    """Build an isolated subprocess env for droidhand-mcp.mjs without ambient URL/token leakage."""
    base_dir = Path(tmp_dir)
    cfg_path = base_dir / "config.json"
    mem_path = base_dir / "app_memory.json"

    if include_config and bridge_port is not None:
        cfg_data = {"url": f"http://127.0.0.1:{bridge_port}", "token": token}
    else:
        cfg_data = {"token": token} if token else {}
    cfg_path.write_text(json.dumps(cfg_data), encoding="utf-8")

    env = dict(os.environ)
    env.pop("DROIDHAND_URL", None)
    env.pop("DROIDHAND_TOKEN", None)
    env["DROIDHAND_CONFIG"] = str(cfg_path)
    env["DROIDHAND_APP_MEMORY"] = str(mem_path)
    if extra_env:
        for key, value in extra_env.items():
            if value is None:
                env.pop(key, None)
            else:
                env[key] = str(value)
    return env


def run_mcp_rpc(
    requests: list[dict],
    env: dict[str, str],
    *,
    timeout: float = 15,
    mcp_script: Path = MCP_SCRIPT,
) -> tuple[subprocess.CompletedProcess, dict]:
    """Run newline-delimited JSON-RPC requests against droidhand-mcp.mjs over stdio."""
    stdin_data = "\n".join(json.dumps(req) for req in requests) + "\n"
    proc = subprocess.run(
        ["node", str(mcp_script)],
        input=stdin_data,
        env=env,
        capture_output=True,
        text=True,
        timeout=timeout,
        check=False,
    )
    responses: dict = {}
    for line in proc.stdout.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
        except json.JSONDecodeError:
            continue
        if isinstance(obj, dict) and "id" in obj:
            responses[obj["id"]] = obj
    return proc, responses


def read_java_domain(domain: str) -> str:
    """Read and concatenate all existing Java source files belonging to a logical domain."""
    if domain not in JAVA_DOMAINS:
        raise KeyError(f"unknown Java domain: {domain!r}")
    parts: list[str] = []
    for cls_name in JAVA_DOMAINS[domain]:
        path = JAVA_DIR / f"{cls_name}.java"
        if path.is_file():
            parts.append(path.read_text(encoding="utf-8"))
    if not parts:
        raise FileNotFoundError(f"no Java files found for domain {domain!r} in {JAVA_DIR}")
    return "\n\n".join(parts)


def read_cli_sources() -> str:
    """Read droidhand.py plus any modularized droidhand_lib/**/*.py files."""
    parts = [(ROOT / "droidhand.py").read_text(encoding="utf-8")]
    lib_dir = ROOT / "droidhand_lib"
    if lib_dir.is_dir():
        for py_path in sorted(lib_dir.rglob("*.py")):
            parts.append(py_path.read_text(encoding="utf-8"))
    return "\n\n".join(parts)


def read_mcp_sources() -> str:
    """Read droidhand-mcp.mjs plus any modularized mcp/**/*.mjs files."""
    parts = [MCP_SCRIPT.read_text(encoding="utf-8")]
    mcp_dir = ROOT / "mcp"
    if mcp_dir.is_dir():
        for mjs_path in sorted(mcp_dir.rglob("*.mjs")):
            parts.append(mjs_path.read_text(encoding="utf-8"))
    return "\n\n".join(parts)


def _skip_quoted(src: str, idx: int, quote: str) -> int:
    n = len(src)
    while idx < n and src[idx] != quote:
        if src[idx] == "\\" and idx + 1 < n:
            idx += 2
            continue
        idx += 1
    return idx + 1 if idx < n else n


def _skip_text_block(src: str, idx: int) -> int:
    n = len(src)
    while idx < n:
        if src[idx] == "\\" and idx + 1 < n:
            idx += 2
            continue
        if src.startswith('"""', idx):
            return idx + 3
        idx += 1
    return n


def strip_java_comments(src: str) -> str:
    """Strip // and /* */ comments from Java source while preserving string and char literals."""
    out: list[str] = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        if c == "/" and i + 1 < n and src[i + 1] == "/":
            nl = src.find("\n", i + 2)
            i = n if nl < 0 else nl
            continue
        if c == "/" and i + 1 < n and src[i + 1] == "*":
            end = src.find("*/", i + 2)
            chunk = src[i + 2:] if end < 0 else src[i + 2:end]
            nl_count = chunk.count("\n")
            out.append("\n" * nl_count if nl_count else " ")
            i = n if end < 0 else end + 2
            continue
        if src.startswith('"""', i):
            end = _skip_text_block(src, i + 3)
            out.append(src[i:end])
            i = end
            continue
        if c in ('"', "'"):
            end = _skip_quoted(src, i + 1, c)
            out.append(src[i:end])
            i = end
            continue
        out.append(c)
        i += 1
    return "".join(out)


def _find_matching_brace(src: str, open_idx: int) -> int:
    depth = 0
    i, n = open_idx, len(src)
    while i < n:
        c = src[i]
        if c == "/" and i + 1 < n and src[i + 1] == "/":
            nl = src.find("\n", i + 2)
            i = n if nl < 0 else nl + 1
            continue
        if c == "/" and i + 1 < n and src[i + 1] == "*":
            end = src.find("*/", i + 2)
            i = n if end < 0 else end + 2
            continue
        if src.startswith('"""', i):
            i = _skip_text_block(src, i + 3)
            continue
        if c in ('"', "'"):
            i = _skip_quoted(src, i + 1, c)
            continue
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    raise AssertionError("unclosed Java brace block")


def _locate_open_brace(src: str, start_idx: int) -> int:
    """Scan forward from end of signature/anchor to '{', returning -1 if ';' comes first."""
    i, n = start_idx, len(src)
    while i < n:
        c = src[i]
        if c in " \t\r\n\f":
            i += 1
            continue
        if c == "/" and i + 1 < n and src[i + 1] == "/":
            nl = src.find("\n", i + 2)
            i = n if nl < 0 else nl + 1
            continue
        if c == "/" and i + 1 < n and src[i + 1] == "*":
            end = src.find("*/", i + 2)
            i = n if end < 0 else end + 2
            continue
        if c == "{":
            return i
        if c == ";":
            return -1
        if src.startswith('"""', i):
            i = _skip_text_block(src, i + 3)
            continue
        if c in ('"', "'"):
            i = _skip_quoted(src, i + 1, c)
            continue
        i += 1
    return -1


def extract_java_method(domain_or_src: str, sig_regex: str) -> str:
    """Extract a comment/string/char-aware brace-balanced Java method matching sig_regex."""
    raw = read_java_domain(domain_or_src) if domain_or_src in JAVA_DOMAINS else domain_or_src
    src = strip_java_comments(raw)
    pattern = re.compile(sig_regex)
    pos = 0
    while pos < len(src):
        match = pattern.search(src, pos)
        if not match:
            break
        if match.end() > match.start() and src[match.end() - 1] == "{":
            open_idx = match.end() - 1
        else:
            open_idx = _locate_open_brace(src, match.end())
        if open_idx >= 0:
            close_idx = _find_matching_brace(src, open_idx)
            return src[match.start() : close_idx + 1]
        pos = match.end()
    raise AssertionError(f"could not locate Java method matching {sig_regex}")


def extract_java_block(src: str, anchor_regex: str) -> str:
    """Extract a brace-balanced Java statement block starting at anchor_regex."""
    resolved = read_java_domain(src) if src in JAVA_DOMAINS else src
    return extract_java_method(resolved, anchor_regex)


def normalize_ws(src: str) -> str:
    """Collapse all whitespace runs to single spaces for layout-independent assertions."""
    return re.sub(r"\s+", " ", src).strip()


def assert_in_order(testcase: unittest.TestCase, haystack: str, *needles: str) -> None:
    """Assert that every needle appears in haystack strictly in the given order."""
    cursor = 0
    positions: list[tuple[str, int]] = []
    for needle in needles:
        pos = haystack.find(needle, cursor)
        if pos < 0:
            found_summary = ", ".join(f"{n!r}@{p}" for n, p in positions)
            testcase.fail(
                f"Expected {needle!r} after offset {cursor} "
                f"(previously matched: [{found_summary}])"
            )
        positions.append((needle, pos))
        cursor = pos + len(needle)


def find_android_jar() -> Path | None:
    """Locate android.jar via env vars or local .bldtools cache (never hardcodes personal paths)."""
    env_jar = (os.environ.get("ANDROID_JAR") or "").strip()
    if env_jar and Path(env_jar).is_file():
        return Path(env_jar)
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = (os.environ.get(var) or "").strip()
        if not sdk:
            continue
        for api in ("35", "34"):
            candidate = Path(sdk) / "platforms" / f"android-{api}" / "android.jar"
            if candidate.is_file():
                return candidate
    home_jar = Path.home() / ".bldtools" / "android.jar"
    return home_jar if home_jar.is_file() else None


_JVM_RUNTIME_SHIMS: dict[str, str] = {
    "shim/org/json/JSONException.java": """package org.json;
public class JSONException extends Exception {
    public JSONException(String message) { super(message); }
}
""",
    "shim/android/util/Log.java": """package android.util;
public final class Log {
    public static int d(String tag, String msg) { return 0; }
    public static int i(String tag, String msg) { return 0; }
    public static int w(String tag, String msg) { return 0; }
    public static int w(String tag, String msg, Throwable tr) { return 0; }
    public static int e(String tag, String msg, Throwable tr) { return 0; }
}
""",
    "shim/android/graphics/Rect.java": """package android.graphics;
public class Rect {
    public int left, top, right, bottom;
    public Rect() {}
    public Rect(int l, int t, int r, int b) { this.left = l; this.top = t; this.right = r; this.bottom = b; }
    public Rect(Rect r) { if (r != null) { left = r.left; top = r.top; right = r.right; bottom = r.bottom; } }
    public final int width() { return right - left; }
    public final int height() { return bottom - top; }
    public final int centerX() { return (left + right) >> 1; }
    public final int centerY() { return (top + bottom) >> 1; }
    public final boolean isEmpty() { return left >= right || top >= bottom; }
    public boolean contains(int x, int y) { return left < right && top < bottom && x >= left && x < right && y >= top && y < bottom; }
    public boolean contains(Rect r) { return left < right && top < bottom && left <= r.left && top <= r.top && right >= r.right && bottom >= r.bottom; }
    public static boolean intersects(Rect a, Rect b) { return a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom; }
    public void offset(int dx, int dy) { left += dx; right += dx; top += dy; bottom += dy; }
    public boolean equals(Object o) { if (this == o) return true; if (!(o instanceof Rect)) return false; Rect r = (Rect) o; return left == r.left && top == r.top && right == r.right && bottom == r.bottom; }
    public int hashCode() { return 31 * (31 * (31 * left + top) + right) + bottom; }
    public boolean intersect(Rect r) {
        if (left < r.right && r.left < right && top < r.bottom && r.top < bottom) {
            if (left < r.left) left = r.left; if (top < r.top) top = r.top;
            if (right > r.right) right = r.right; if (bottom > r.bottom) bottom = r.bottom;
            return true;
        }
        return false;
    }
}
""",
    "shim/android/os/SystemClock.java": """package android.os;
public final class SystemClock {
    public static long elapsedRealtime() { return System.nanoTime() / 1_000_000L; }
}
""",
    "shim/org/json/JSONArray.java": """package org.json;
import java.util.ArrayList;
import java.util.List;
public class JSONArray {
    final List<Object> items = new ArrayList<>();
    public JSONArray put(Object v) { items.add(v); return this; }
    public JSONArray put(int v) { items.add(v); return this; }
    public int length() { return items.size(); }
    public Object opt(int i) { return (i >= 0 && i < items.size()) ? items.get(i) : null; }
    public int optInt(int i) { Object o = opt(i); return o instanceof Number ? ((Number) o).intValue() : 0; }
    public String optString(int i) { return optString(i, ""); }
    public String optString(int i, String d) { Object o = opt(i); return o == null ? d : String.valueOf(o); }
    public JSONObject optJSONObject(int i) { Object o = opt(i); return o instanceof JSONObject ? (JSONObject) o : null; }
    public String toString() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(JSONObject.encodeValue(items.get(i)));
        }
        return sb.append(']').toString();
    }
}
""",
    "shim/org/json/JSONObject.java": r"""package org.json;
import java.util.LinkedHashMap;
import java.util.Map;
public class JSONObject {
    public static final Object NULL = new Object();
    final Map<String, Object> map = new LinkedHashMap<>();
    public JSONObject() {}
    public JSONObject(String s) throws JSONException {
        int[] p = new int[]{0};
        Object v = parseVal(s == null ? "" : s, p);
        skipWs(s, p);
        if (!(v instanceof JSONObject) || p[0] != s.length()) throw new JSONException("bad json");
        map.putAll(((JSONObject) v).map);
    }
    public JSONObject put(String k, Object v) throws JSONException { map.put(k, v == null ? NULL : v); return this; }
    public JSONObject put(String k, boolean v) throws JSONException { map.put(k, v); return this; }
    public JSONObject put(String k, int v) throws JSONException { map.put(k, v); return this; }
    public JSONObject put(String k, long v) throws JSONException { map.put(k, v); return this; }
    public JSONObject put(String k, double v) throws JSONException { map.put(k, v); return this; }
    public boolean has(String k) { return map.containsKey(k); }
    public boolean isNull(String k) { Object v = map.get(k); return v == null || v == NULL; }
    public Object opt(String k) { Object v = map.get(k); return v == NULL ? null : v; }
    public boolean optBoolean(String k) { return optBoolean(k, false); }
    public boolean optBoolean(String k, boolean d) { Object v = opt(k); return v instanceof Boolean ? (Boolean) v : d; }
    public int optInt(String k, int d) { Object v = opt(k); return v instanceof Number ? ((Number) v).intValue() : d; }
    public long optLong(String k, long d) { Object v = opt(k); return v instanceof Number ? ((Number) v).longValue() : d; }
    public double optDouble(String k, double d) { Object v = opt(k); return v instanceof Number ? ((Number) v).doubleValue() : d; }
    public String optString(String k) { return optString(k, ""); }
    public String optString(String k, String d) { Object v = opt(k); return v == null ? d : String.valueOf(v); }
    public JSONObject optJSONObject(String k) { Object v = opt(k); return v instanceof JSONObject ? (JSONObject) v : null; }
    public JSONArray optJSONArray(String k) { Object v = opt(k); return v instanceof JSONArray ? (JSONArray) v : null; }
    public JSONArray names() {
        if (map.isEmpty()) return null;
        JSONArray a = new JSONArray(); for (String k : map.keySet()) a.put(k); return a;
    }
    public String toString() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(quote(e.getKey())).append(':').append(encodeValue(e.getValue()));
        }
        return sb.append('}').toString();
    }
    public static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }
    static String encodeValue(Object v) {
        return (v == null || v == NULL) ? "null" : (v instanceof String ? quote((String) v) : String.valueOf(v));
    }
    private static void skipWs(String s, int[] p) {
        while (p[0] < s.length() && s.charAt(p[0]) <= ' ') p[0]++;
    }
    private static String parseStr(String s, int[] p) throws JSONException {
        p[0]++;
        StringBuilder sb = new StringBuilder();
        while (p[0] < s.length()) {
            char c = s.charAt(p[0]++);
            if (c == '"') return sb.toString();
            if (c == '\\' && p[0] < s.length()) {
                char n = s.charAt(p[0]++);
                sb.append(n == 'n' ? '\n' : n == 'r' ? '\r' : n == 't' ? '\t' : n);
            } else {
                sb.append(c);
            }
        }
        throw new JSONException("unterminated string");
    }
    private static Object parseVal(String s, int[] p) throws JSONException {
        skipWs(s, p);
        if (p[0] >= s.length()) throw new JSONException("eof");
        char c = s.charAt(p[0]);
        if (c == '"') return parseStr(s, p);
        if (c == '{') {
            p[0]++; JSONObject o = new JSONObject(); skipWs(s, p);
            if (p[0] < s.length() && s.charAt(p[0]) == '}') { p[0]++; return o; }
            for (;;) {
                skipWs(s, p);
                if (p[0] >= s.length() || s.charAt(p[0]) != '"') throw new JSONException("key");
                String k = parseStr(s, p); skipWs(s, p);
                if (p[0] >= s.length() || s.charAt(p[0]) != ':') throw new JSONException(":");
                p[0]++; o.map.put(k, parseVal(s, p)); skipWs(s, p);
                if (p[0] < s.length() && s.charAt(p[0]) == ',') { p[0]++; continue; }
                if (p[0] < s.length() && s.charAt(p[0]) == '}') { p[0]++; return o; }
                throw new JSONException("obj");
            }
        }
        if (c == '[') {
            p[0]++; JSONArray a = new JSONArray(); skipWs(s, p);
            if (p[0] < s.length() && s.charAt(p[0]) == ']') { p[0]++; return a; }
            for (;;) {
                a.put(parseVal(s, p)); skipWs(s, p);
                if (p[0] < s.length() && s.charAt(p[0]) == ',') { p[0]++; continue; }
                if (p[0] < s.length() && s.charAt(p[0]) == ']') { p[0]++; return a; }
                throw new JSONException("arr");
            }
        }
        if (s.startsWith("true", p[0])) { p[0] += 4; return Boolean.TRUE; }
        if (s.startsWith("false", p[0])) { p[0] += 5; return Boolean.FALSE; }
        if (s.startsWith("null", p[0])) { p[0] += 4; return NULL; }
        int st = p[0];
        while (p[0] < s.length() && "0123456789+-eE.".indexOf(s.charAt(p[0])) >= 0) p[0]++;
        if (p[0] == st) throw new JSONException("token");
        String num = s.substring(st, p[0]);
        return num.indexOf('.') >= 0 ? (Object) Double.parseDouble(num) : Long.parseLong(num);
    }
}
""",
    "stub/com/local/droidhand/R.java": """package com.local.droidhand;
final class R { static final class drawable { static final int ic_notification = 1; } }
""",
    "stub/com/local/droidhand/MainActivity.java": """package com.local.droidhand;
public final class MainActivity {
    static final String PREFS = "droidhand";
    static final String KEY_SERVER_ON = "server_on";
    static final String KEY_TOKEN = "token";
    static final String KEY_PORT = "port";
    static final int DEFAULT_PORT = 18765;
}
""",
}


def compile_jvm_probe(
    base_dir: Path,
    probe_name: str,
    probe_source: str,
    *,
    javac: str,
    full_android: bool = True,
    pure_java_files: tuple[str, ...] = ("Json.java", "BridgeParams.java", "BridgeRoutes.java"),
) -> tuple[str, bool]:
    """Compile DroidHand Java sources + probe for JDK 8 JVM execution; returns (classpath, has_android)."""
    shim_cls, prod_cls = base_dir / "shim_cls", base_dir / "prod_cls"
    shim_cls.mkdir(exist_ok=True)
    prod_cls.mkdir(exist_ok=True)
    for rel, text in _JVM_RUNTIME_SHIMS.items():
        dest = base_dir / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text(text, encoding="utf-8")
    probe_file = base_dir / f"{probe_name}.java"
    probe_file.write_text(probe_source, encoding="utf-8")

    c_shim = subprocess.run(
        [javac, "--release", "8", "-d", str(shim_cls),
         *[str(p) for p in sorted((base_dir / "shim").rglob("*.java"))]],
        capture_output=True, text=True, timeout=30, check=False,
    )
    if c_shim.returncode != 0:
        raise AssertionError(f"JVM shim compile failed:\n{c_shim.stderr}")

    android_jar = find_android_jar() if full_android else None
    if android_jar is not None:
        prod_srcs = [str(p) for p in sorted(JAVA_DIR.glob("*.java")) if p.name != "MainActivity.java"]
        prod_srcs += [str(p) for p in sorted((base_dir / "stub").rglob("*.java"))]
        comp_cp = str(android_jar)
        run_cp = f"{shim_cls}{os.pathsep}{prod_cls}{os.pathsep}{android_jar}"
    else:
        prod_srcs = [str(JAVA_DIR / f) for f in pure_java_files]
        comp_cp = str(shim_cls)
        run_cp = f"{shim_cls}{os.pathsep}{prod_cls}"

    c_prod = subprocess.run(
        [javac, "--release", "8", "-cp", comp_cp, "-d", str(prod_cls), *prod_srcs, str(probe_file)],
        capture_output=True, text=True, timeout=45, check=False,
    )
    if c_prod.returncode != 0:
        raise AssertionError(f"Java probe compile failed:\n{c_prod.stderr}")
    return run_cp, (android_jar is not None)
