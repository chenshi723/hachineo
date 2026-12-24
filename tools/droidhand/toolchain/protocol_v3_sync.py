#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Single-source Protocol v3 verifier, diff reporter, and read-only Markdown generator (R-149).

Drives all three DroidHand surfaces strictly from tests/contracts/protocol-v3.json
without loading a second route table on Android runtime and without accessing out-of-repo files.
"""

from __future__ import annotations

import argparse
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

_SEC_SPEC = importlib.util.spec_from_file_location(
    "protocol_v3_security", Path(__file__).resolve().parent / "protocol_v3_security.py"
)
_sec = importlib.util.module_from_spec(_SEC_SPEC)
_SEC_SPEC.loader.exec_module(_sec)
extract_security_snapshot = _sec.extract_security_snapshot
verify_security_and_handshake = _sec.verify_security_and_handshake
render_security_and_handshake_doc = _sec.render_security_and_handshake_doc

CONTRACT_REL = Path("tests/contracts/protocol-v3.json")
DOC_REL = Path("PROTOCOL-V3.md")
JAVA_PKG_REL = Path("app/src/main/java/com/local/droidhand")
_JAVA_COMMENT_OR_STR_RE = re.compile(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/')
_BRIDGE_REG_RE = re.compile(
    r'\b(?:r|routes)\.(getPublic|getStream|getOrPost|postWithBodyLimit|get|post)\s*\(\s*"(/[^"]+)"'
)
_BRIDGE_REG_METHODS = {
    "get": ("GET",),
    "getPublic": ("GET",),
    "getStream": ("GET",),
    "post": ("POST",),
    "postWithBodyLimit": ("POST",),
    "getOrPost": ("GET", "POST"),
}


def load_contract(root: Path, contract_path: Path | None = None) -> dict:
    path = contract_path if contract_path is not None else (root / CONTRACT_REL)
    return json.loads(path.read_text(encoding="utf-8"))


def _strip_java_comments(src: str) -> str:
    return _JAVA_COMMENT_OR_STR_RE.sub(lambda m: m.group(0) if m.group(0)[0] in "\"'" else "", src)


def _extract_brace_body(src: str, signature_re: str) -> str:
    clean = _strip_java_comments(src)
    match = re.search(signature_re, clean)
    if not match:
        raise ValueError(f"cannot locate signature: {signature_re}")
    idx = clean.find("{", match.end())
    if idx < 0:
        raise ValueError(f"missing opening brace for: {signature_re}")
    depth, in_str, i, n = 0, None, idx, len(clean)
    while i < n:
        ch = clean[i]
        if in_str:
            if ch == "\\":
                i += 2
                continue
            if ch == in_str:
                in_str = None
        elif ch in ('"', "'"):
            in_str = ch
        elif ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return clean[idx + 1:i]
        i += 1
    raise ValueError(f"unterminated brace block for: {signature_re}")


def _extract_switch_cases(body: str, prefix: str = "/") -> list[str]:
    cases = re.findall(r'case\s+"([^"]+)"\s*:', body)
    return [c for c in cases if c.startswith(prefix)] if prefix else cases


def _extract_switch_return_map(java_src: str, sig_re: str, case_re: str, ret_re: str, transform) -> dict:
    body = _extract_brace_body(java_src, sig_re)
    result, pending = {}, []
    for line in body.splitlines():
        cm = re.search(case_re, line)
        if cm:
            pending.append(cm.group(1))
        rm = re.search(ret_re, line)
        if rm and pending:
            val = transform(rm.group(1))
            for key in pending:
                result[key] = val
            pending.clear()
    return result


def _extract_status_map(java_src: str) -> dict[str, int]:
    return _extract_switch_return_map(
        java_src, r"static\s+int\s+statusForResponse\s*\([^)]*\)", r'case\s+"([^"]+)"\s*:', r"return\s+(\d+)\s*;", int
    )


def extract_java_snapshot(root: Path) -> dict:
    jdir = root / JAVA_PKG_REL
    read = lambda p: p.read_text(encoding="utf-8")
    http_src, bridge_routes_src = read(jdir / "HttpServer.java"), read(jdir / "BridgeRoutes.java")
    manage_src, core_src = read(jdir / "ManageRoutes.java"), read(jdir / "CoreProtocol.java")
    batch_src, safety_src = read(jdir / "BatchExecutor.java"), read(jdir / "SafetyPolicy.java")
    gradle_src, apk_sh = read(root / "app" / "build.gradle"), read(root / "build-apk.sh")

    reg_body = _extract_brace_body(http_src, r"(?:private\s+)?BridgeRoutes\s+buildRoutes\s*\([^)]*\)")
    bridge_routes: dict[str, list[str]] = {}
    bridge_order, bridge_dups, bridge_public, bridge_stream = [], [], [], []
    for kind, path in _BRIDGE_REG_RE.findall(reg_body):
        bridge_order.append(path)
        if path in bridge_routes:
            bridge_dups.append(path)
        bridge_routes[path] = list(_BRIDGE_REG_METHODS[kind])
        if kind == "getPublic":
            bridge_public.append(path)
        if kind == "getStream":
            bridge_stream.append(path)

    core_dispatch = _extract_switch_cases(_extract_brace_body(core_src, r"(?:private\s+)?static\s+boolean\s+route\s*\([^)]*\)"))
    batch_ops = _extract_switch_cases(
        _extract_brace_body(batch_src, r"(?:private\s+)?static\s+JSONObject\s+executeSingleStep\s*\([^)]*\)"), prefix=""
    )
    validate_body = _extract_brace_body(batch_src, r"static\s+JSONObject\s+validateSteps\s*\([^)]*\)")
    dry_body = _extract_brace_body(safety_src, r"if\s*\(\s*dryRun\s*\)")
    java_refs_contract = [p.name for p in sorted(jdir.glob("*.java")) if "protocol-v3.json" in _strip_java_comments(read(p))]

    def grab(pattern: str, text: str) -> str:
        found = re.search(pattern, text)
        return found.group(1) if found else ""

    ttl_raw = grab(r"CONFIRM_TOKEN_TTL_MS\s*=\s*([0-9_]+)L", safety_src)
    return {
        "bridge_order": bridge_order,
        "bridge_duplicates": bridge_dups,
        "bridge_routes": bridge_routes,
        "bridge_public": bridge_public,
        "bridge_stream": bridge_stream,
        "bridge_statuses": _extract_status_map(bridge_routes_src),
        "core_dispatch": core_dispatch,
        "core_routes": _extract_switch_return_map(
            core_src, r"(?:private\s+)?static\s+String\s+requiredMethod\s*\([^)]*\)",
            r'case\s+"(/[^"]+)"\s*:', r'return\s+"([^"]+)"\s*;', lambda s: s.split("_OR_"),
        ),
        "core_public_ping": '"/ping".equals(path) && "GET".equals(method)' in core_src,
        "core_statuses": _extract_status_map(core_src),
        "batch_ops": batch_ops,
        "batch_min_steps": 1 if "steps.length() == 0" in validate_body else -1,
        "batch_max_steps": int(grab(r"\bMAX_BATCH_STEPS\s*=\s*(\d+)\s*;", batch_src) or -1),
        "batch_accepts_action_alias": 'step.optString("action", "")' in batch_src,
        "bridge_version": grab(r'public\s+static\s+final\s+String\s+VERSION\s*=\s*"([^"]+)"\s*;', http_src),
        "protocol_version": int(grab(r'result\.put\(\s*"protocol"\s*,\s*(\d+)\s*\)', manage_src + "\n" + http_src) or -1),
        "gradle_version_name": grab(r"versionName\s+'([^']+)'", gradle_src),
        "gradle_version_code": int(grab(r"versionCode\s+(\d+)", gradle_src) or -1),
        "script_version_name": grab(r'VERSION_NAME="\$\{VERSION_NAME:-([^}]+)\}"', apk_sh),
        "script_version_code": int(grab(r'VERSION_CODE="\$\{VERSION_CODE:-(\d+)\}"', apk_sh) or -1),
        "confirm_ttl_ms": int(ttl_raw.replace("_", "")) if ttl_raw else -1,
        "dry_run_preview_only": (
            'Json.error("dry_run_preview")' in dry_body
            and "confirm_token" not in dry_body
            and "issueToken" not in dry_body
        ),
        "java_loads_contract_json": java_refs_contract,
    }


_CLI_COMMANDS = (
    ("health",), ("apps",), ("launch", "com.example.demo"), ("shortcuts", "com.example.demo"),
    ("shortcuts", "com.example.demo", "--launch", "sc1"), ("open", "https://example.invalid"),
    ("tree", "--compact"), ("current",), ("find", "Hello"), ("wait", "--text", "Hello", "--timeout", "1"),
    ("shot", "--b64"), ("tap", "100", "200"), ("longpress", "100", "200"), ("input", "hello", "--x", "100", "--y", "200"),
    ("input", "hello", "--x", "100", "--y", "200", "--display", "5", "--blind"), ("swipe", "10", "20", "30", "40"),
    ("pinch", "500", "500", "--scale", "1.5"), ("drag", "10", "20", "30", "40"), ("key", "back"),
    ("batch", '[{"action":"tap","x":10,"y":20}]'), ("kill-switch", "--status"), ("kill-switch", "--on"),
    ("notifications",), ("notifications", "--wait", "--timeout", "1"), ("notifications", "--reply", "k1", "ok"),
    ("vscreen", "status"), ("vscreen", "clear", "--display", "5"), ("vscreen", "destroy"),
    ("vscreen", "slots"), ("vscreen", "slots", "--create"), ("vscreen", "slots", "--destroy", "5"), ("vscreen", "slots", "--idle", "5"),
)


def probe_cli_fake_requests(root: Path) -> dict:
    """Invoke real droidhand.py / droidhand_lib handlers against an in-memory recording fake Client."""
    root_str = str(root.resolve())
    if root_str not in sys.path:
        sys.path.insert(0, root_str)
    import droidhand as dh
    from droidhand_lib import actions as dh_actions, vscreen as dh_vscreen

    recorded: list[tuple[str, str, dict | None]] = []
    presets = {
        "/health": {"ok": True, "service": "droidhand", "version": "1.3.3", "protocol": 3,
                    "protocolVersion": 3, "buildId": "droidhand-bridge-1.3.3-p3", "features": {}, "screen": [1080, 2340]},
        "/apps": {"ok": True, "count": 1, "apps": [{"package": "com.example.demo", "label": "Demo"}]},
        "/vscreen/status": {"ok": True, "active": False, "registered": False, "core": {"has_frame": True, "frame_seq": 1}},
        "/screen/shot": {"ok": True, "base64": "AAAA", "mime": "image/jpeg", "width": 720, "height": 1560},
        "/screen/find": {"ok": True, "count": 1, "matches": [{"text": "Hello", "center": [100, 200]}]},
        "/kill_switch": {"ok": True, "active": False},
        "/vscreen/destroy": {"ok": True, "destroyed": True, "registered": False},
    }

    class RecordingClient:
        base, token = "http://127.0.0.1:18765", "fake-sync-token"

        def json(self, path: str, method: str = "GET", body=None, timeout=None):
            clean = path.split("?", 1)[0]
            recorded.append((method.upper(), clean, body if isinstance(body, dict) else None))
            return presets.get(clean, {"ok": True, "display_id": 5, "count": 0, "nodes": [], "items": [], "slots": []})

        def raw(self, path: str, timeout=None):
            recorded.append(("GET", path.split("?", 1)[0], None))
            return b"\xff\xd8\xff\xd9", "image/jpeg"

    client, failed_cmds = RecordingClient(), []
    with tempfile.TemporaryDirectory() as tmp:
        share_file = Path(tmp) / "sample.txt"
        share_file.write_text("hello", encoding="utf-8")
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
            for cmd in [*_CLI_COMMANDS, ("share", str(share_file), "--to", "com.example.demo")]:
                argv = ["--json", *cmd]
                rc = dh.main(argv, _shared_client=client)
                if rc != 0:
                    failed_cmds.append((argv, rc))
            ok_priv = lambda *a, **kw: type("R", (), {"returncode": 0, "stdout": "", "stderr": ""})()
            if not dh_actions.blind_input(
                client, "hello", 100, 200, display=0, tap_first=False,
                priv_binary_fn=lambda: "/fake/priv", run_priv_fn=ok_priv, sleep_fn=lambda _: None,
            ).get("ok"):
                failed_cmds.append((["blind_input"], 1))
            boot = json.dumps({"port": 19999, "token": "tok", "display_id": 5, "width": 720, "height": 1560, "density": 280, "pid": 1234, "core_id": "c1"})
            rt = dh_vscreen.VscreenRuntime(
                str(Path(tmp) / "vs.json"), priv_binary_fn=lambda: "/fake/priv", apk_path_fn=lambda: "/fake/droidhand.apk",
                run_priv_fn=lambda *a, **kw: type("R", (), {"returncode": 0, "stdout": dh_vscreen.VS_BOOTSTRAP_PREFIX + boot, "stderr": ""})(),
                core_request_fn=lambda *a, **kw: {"ok": True, "display_id": 5, "width": 720, "height": 1560, "dpi": 280},
                core_gone_fn=lambda *a, **kw: True, sleep_fn=lambda _: None,
            )
            args_ns = type("A", (), {"json": True, "force": False, "width": None, "height": None, "dpi": None, "preset": "fast", "independent_power": False, "max_slots": None, "idle_exit": 600})()
            if dh_vscreen.cmd_vscreen_create(client, args_ns, rt) != 0:
                failed_cmds.append((["vscreen", "create"], 1))

    pairs, launch_payload, batch_payload = {}, None, None
    for method, path, body in recorded:
        pairs.setdefault(path, set()).add(method)
        if path == "/app/launch" and body:
            launch_payload = body
        if path == "/screen/batch" and body:
            batch_payload = body
    steps = batch_payload.get("steps") if isinstance(batch_payload, dict) else None
    return {
        "routes": {k: sorted(v) for k, v in sorted(pairs.items())},
        "failed_commands": failed_cmds,
        "launch_sends_name": bool(launch_payload and launch_payload.get("name") == "com.example.demo"),
        "batch_action_alias_to_op": bool(steps and isinstance(steps[0], dict) and steps[0].get("op") == "tap"),
    }


_MCP_PROBE_SCRIPT = Path(__file__).resolve().parent / "mcp_protocol_probe.mjs"


def probe_mcp_list_and_call(root: Path) -> dict:
    """Query real MCP tools/list via droidhand-mcp.mjs AND execute synthetic-bridge tools/call."""
    resolved = root.resolve()
    with tempfile.TemporaryDirectory() as tmp:
        init_reqs = "\n".join(
            json.dumps({"jsonrpc": "2.0", "id": i, "method": m, "params": {}})
            for i, m in ((1, "initialize"), (2, "tools/list"))
        ) + "\n"
        env = {k: v for k, v in os.environ.items() if k not in ("DROIDHAND_URL", "DROIDHAND_TOKEN")}
        env.update({"HOME": tmp, "DROIDHAND_CONFIG": str(Path(tmp) / "config.json"), "DROIDHAND_APP_MEMORY": str(Path(tmp) / "app_memory.json")})
        p_stdio = subprocess.run(["node", str(resolved / "droidhand-mcp.mjs")], input=init_reqs, capture_output=True, text=True, timeout=15, env=env, check=False)
        if p_stdio.returncode != 0:
            raise RuntimeError(f"droidhand-mcp.mjs stdio failed: {p_stdio.stderr}")
        resps = {json.loads(ln)["id"]: json.loads(ln)["result"] for ln in p_stdio.stdout.splitlines() if ln.strip()}
        p_call = subprocess.run(["node", str(_MCP_PROBE_SCRIPT), str(resolved)], cwd=str(resolved), env=env, capture_output=True, text=True, timeout=15, check=False)
        if p_call.returncode != 0:
            raise RuntimeError(f"MCP synthetic tools/call probe failed: {p_call.stderr}\n{p_call.stdout}")
        call_res = json.loads(p_call.stdout.strip().splitlines()[-1])

    tools = resps[2]["tools"]
    by_name = {t["name"]: t["inputSchema"] for t in tools}
    batch_props = by_name["dh_batch"]["properties"]["steps"]["items"]["properties"]
    return {
        "server_version": resps[1]["serverInfo"]["version"], "mcp_protocol": resps[1]["protocolVersion"],
        "tool_names": [t["name"] for t in tools], "observe_modes": by_name["dh_observe"]["properties"]["mode"]["enum"],
        "single_actions": by_name["dh_act"]["properties"]["action"]["enum"],
        "single_anchors": by_name["dh_act"]["properties"]["anchor"]["enum"],
        "single_observe_modes": by_name["dh_act"]["properties"]["observe"]["enum"],
        "batch_ops": batch_props["op"]["enum"], "batch_has_action_prop": "action" in batch_props,
        "batch_anchors": batch_props["anchor"]["enum"], "manage_ops": by_name["dh_manage"]["properties"]["op"]["enum"],
        "called_routes": call_res["routes"], "call_errors": call_res["errors"],
        "launch_query_alias_to_name": call_res["launchQueryAliasToName"],
        "batch_action_alias_to_op": call_res["batchActionAliasToOp"],
        "input_blind_alias_routed": call_res["inputBlindAliasRouted"],
    }


def _diff_route_maps(label: str, expected: dict[str, list[str]], actual: dict[str, list[str]]) -> list[dict]:
    diffs: list[dict] = []
    for missing in sorted(set(expected) - set(actual)):
        diffs.append({"area": label, "kind": "missing_route", "path": missing, "expected": expected[missing]})
    for extra in sorted(set(actual) - set(expected)):
        diffs.append({"area": label, "kind": "extra_route", "path": extra, "actual": actual[extra]})
    for path in sorted(set(expected) & set(actual)):
        if sorted(expected[path]) != sorted(actual[path]):
            diffs.append({"area": label, "kind": "method_mismatch", "path": path,
                          "expected": sorted(expected[path]), "actual": sorted(actual[path])})
    return diffs


def _validate_contract_self(contract: dict) -> list[dict]:
    diffs: list[dict] = []
    if contract["versions"]["protocol"] != contract["protocol_version"]:
        diffs.append({"area": "contract.versions", "kind": "protocol_mismatch"})
    for svc_name in ("bridge", "core"):
        svc = contract["services"][svc_name]
        paths = [r["path"] for r in svc["routes"]]
        if len(paths) != len(set(paths)):
            diffs.append({"area": f"contract.{svc_name}", "kind": "duplicate_route"})
        if len(paths) != svc["route_count"]:
            diffs.append({"area": f"contract.{svc_name}", "kind": "route_count_mismatch"})
        if sum(len(r["methods"]) for r in svc["routes"]) != svc["method_path_pair_count"]:
            diffs.append({"area": f"contract.{svc_name}", "kind": "pair_count_mismatch"})
        if sorted(r["path"] for r in svc["routes"] if r["public"]) != sorted(e["path"] for e in svc["public_exceptions"]):
            diffs.append({"area": f"contract.{svc_name}", "kind": "public_exception_mismatch"})
        for r in svc["routes"]:
            if not r["clients"] and not (r.get("no_client_reason") or "").strip():
                diffs.append({"area": f"contract.{svc_name}", "kind": "missing_no_client_reason", "path": r["path"]})
    for kind in ("single", "batch"):
        if len(contract["actions"][kind]["items"]) != contract["actions"][kind]["count"]:
            diffs.append({"area": f"contract.actions.{kind}", "kind": "count_mismatch"})
    return diffs


def _verify_java_against_contract(contract: dict, java_snap: dict) -> list[dict]:
    diffs: list[dict] = []
    bridge_spec, core_spec = contract["services"]["bridge"], contract["services"]["core"]
    exp_bridge = {r["path"]: sorted(r["methods"]) for r in bridge_spec["routes"]}
    exp_core = {r["path"]: sorted(r["methods"]) for r in core_spec["routes"]}

    if java_snap.get("bridge_duplicates"):
        diffs.append({"area": "java.bridge", "kind": "duplicate_route", "paths": java_snap["bridge_duplicates"]})
    diffs.extend(_diff_route_maps("java.bridge", exp_bridge, java_snap["bridge_routes"]))
    if java_snap["bridge_order"] != [r["path"] for r in bridge_spec["routes"]]:
        diffs.append({"area": "java.bridge", "kind": "route_order_mismatch"})
    if java_snap["bridge_public"] != [r["path"] for r in bridge_spec["routes"] if r["public"]]:
        diffs.append({"area": "java.bridge", "kind": "public_exception_mismatch", "actual": java_snap["bridge_public"]})
    if java_snap.get("bridge_stream", []) != [r["path"] for r in bridge_spec["routes"] if r["response_type"] == "image_or_json"]:
        diffs.append({"area": "java.bridge", "kind": "stream_route_mismatch", "actual": java_snap.get("bridge_stream")})

    diffs.extend(_diff_route_maps("java.core.requiredMethod", exp_core, java_snap["core_routes"]))
    if sorted(java_snap["core_dispatch"]) != sorted(exp_core.keys()):
        diffs.append({"area": "java.core.dispatch", "kind": "dispatch_mismatch",
                      "missing": sorted(set(exp_core) - set(java_snap["core_dispatch"])),
                      "extra": sorted(set(java_snap["core_dispatch"]) - set(exp_core))})
    if not java_snap.get("core_public_ping"):
        diffs.append({"area": "java.core", "kind": "public_exception_mismatch", "expected": "GET /ping"})

    for area, want_map, got_map in (
        ("java.bridge.status", bridge_spec["status_codes"], java_snap["bridge_statuses"]),
        ("java.core.status", core_spec["status_codes"], java_snap["core_statuses"]),
    ):
        for err, want in want_map.items():
            if got_map.get(err) != want:
                diffs.append({"area": area, "kind": "status_mismatch", "error": err, "expected": want, "actual": got_map.get(err)})

    batch_spec = contract["actions"]["batch"]
    if java_snap.get("batch_min_steps", 1) != batch_spec["min_steps"]:
        diffs.append({"area": "java.batch", "kind": "min_steps_mismatch", "expected": batch_spec["min_steps"], "actual": java_snap.get("batch_min_steps")})
    if java_snap["batch_max_steps"] != batch_spec["max_steps"]:
        diffs.append({"area": "java.batch", "kind": "max_steps_mismatch", "expected": batch_spec["max_steps"], "actual": java_snap["batch_max_steps"]})
    if sorted(java_snap["batch_ops"]) != sorted(batch_spec["items"]):
        diffs.append({"area": "java.batch", "kind": "batch_ops_mismatch", "expected": sorted(batch_spec["items"]), "actual": sorted(java_snap["batch_ops"])})
    if not java_snap["batch_accepts_action_alias"]:
        diffs.append({"area": "java.batch", "kind": "alias_mismatch", "alias": "action->op"})

    versions, apk_v = contract["versions"], contract["versions"]["apk_default"]
    for area, want, got in (
        ("versions.apk.gradle", f"{apk_v['version_name']}/{apk_v['version_code']}", f"{java_snap['gradle_version_name']}/{java_snap['gradle_version_code']}"),
        ("versions.apk.build-apk.sh", f"{apk_v['version_name']}/{apk_v['version_code']}", f"{java_snap['script_version_name']}/{java_snap['script_version_code']}"),
        ("versions.bridge_service", versions["bridge_service"]["version"], java_snap["bridge_version"]),
        ("versions.protocol", versions["protocol"], java_snap["protocol_version"]),
    ):
        if got != want:
            diffs.append({"area": area, "kind": "version_mismatch", "expected": want, "actual": got})

    if java_snap["confirm_ttl_ms"] != contract["safety"]["l2_confirm_token_ttl_ms"]:
        diffs.append({"area": "java.safety", "kind": "confirm_ttl_mismatch", "expected": contract["safety"]["l2_confirm_token_ttl_ms"], "actual": java_snap["confirm_ttl_ms"]})
    if contract["safety"]["dry_run_preview_only"] and not java_snap.get("dry_run_preview_only", True):
        diffs.append({"area": "java.safety", "kind": "dry_run_preview_violation"})
    if java_snap.get("java_loads_contract_json"):
        diffs.append({"area": "java.runtime", "kind": "runtime_loads_contract_json", "files": java_snap["java_loads_contract_json"]})
    return diffs


def _verify_client_routes(label: str, exp_bridge: dict[str, list[str]], exp_client: dict[str, list[str]],
                          actual_routes: dict[str, list[str]]) -> list[dict]:
    diffs: list[dict] = []
    for path, methods in actual_routes.items():
        if path not in exp_bridge:
            diffs.append({"area": label, "kind": "undeclared_route", "path": path, "actual": methods})
        else:
            if any(m not in exp_bridge[path] for m in methods):
                diffs.append({"area": label, "kind": "method_mismatch", "path": path, "expected": exp_bridge[path], "actual": methods})
            if path not in exp_client:
                diffs.append({"area": label, "kind": "unclaimed_client_route", "path": path})
    for missing in sorted(set(exp_client) - set(actual_routes)):
        diffs.append({"area": label, "kind": "unexercised_client_route", "path": missing})
    return diffs


def verify_three_way_sync(contract: dict, java_snap: dict, cli_snap: dict | None = None,
                          mcp_snap: dict | None = None, sec_snap: dict | None = None) -> dict:
    diffs = _validate_contract_self(contract)
    diffs.extend(_verify_java_against_contract(contract, java_snap))
    if sec_snap is not None:
        diffs.extend(verify_security_and_handshake(contract, sec_snap))
    bridge_routes, core_routes = contract["services"]["bridge"]["routes"], contract["services"]["core"]["routes"]
    exp_bridge = {r["path"]: sorted(r["methods"]) for r in bridge_routes}

    if cli_snap is not None:
        exp_cli = {r["path"]: sorted(r["methods"]) for r in bridge_routes if "cli" in r["clients"]}
        diffs.extend(_verify_client_routes("cli.requests", exp_bridge, exp_cli, cli_snap["routes"]))
        if cli_snap.get("failed_commands"):
            diffs.append({"area": "cli.requests", "kind": "command_failed", "commands": cli_snap["failed_commands"]})
        if not cli_snap.get("launch_sends_name"):
            diffs.append({"area": "cli.aliases", "kind": "alias_mismatch", "alias": "launch query->name"})
        if not cli_snap.get("batch_action_alias_to_op"):
            diffs.append({"area": "cli.aliases", "kind": "alias_mismatch", "alias": "batch action->op"})

    if mcp_snap is not None:
        versions = contract["versions"]
        for area, want, got in (
            ("versions.mcp_server", versions["mcp_server"]["version"], mcp_snap["server_version"]),
            ("versions.mcp_protocol", versions["mcp_server"]["mcp_protocol"], mcp_snap["mcp_protocol"]),
        ):
            if got != want:
                diffs.append({"area": area, "kind": "version_mismatch", "expected": want, "actual": got})
        for field, want in (
            ("tool_names", contract["mcp"]["tools"]), ("observe_modes", contract["mcp"]["observe_modes"]),
            ("single_actions", contract["actions"]["single"]["items"]), ("single_anchors", contract["actions"]["single"]["anchors"]),
            ("single_observe_modes", contract["actions"]["single"]["observe_modes"]),
            ("batch_ops", contract["actions"]["batch"]["items"]), ("batch_anchors", contract["actions"]["batch"]["anchors"]),
            ("manage_ops", contract["mcp"]["manage_ops"]),
        ):
            if mcp_snap[field] != want:
                diffs.append({"area": f"mcp.list.{field}", "kind": "schema_mismatch", "expected": want, "actual": mcp_snap[field]})
        if mcp_snap.get("call_errors"):
            diffs.append({"area": "mcp.call", "kind": "tool_call_error", "errors": mcp_snap["call_errors"]})
        for flag, alias in (
            (mcp_snap.get("batch_has_action_prop") and mcp_snap.get("batch_action_alias_to_op"), "dh_batch action->op"),
            (mcp_snap.get("launch_query_alias_to_name"), "dh_act launch query->name"),
            (mcp_snap.get("input_blind_alias_routed"), "dh_act input(blind=true)->/screen/blind_input"),
        ):
            if not flag:
                diffs.append({"area": "mcp.aliases", "kind": "alias_mismatch", "alias": alias})
        exp_mcp = {r["path"]: sorted(r["methods"]) for r in bridge_routes if "mcp" in r["clients"]}
        diffs.extend(_verify_client_routes("mcp.call", exp_bridge, exp_mcp, mcp_snap["called_routes"]))

    return {
        "ok": len(diffs) == 0, "protocol_version": contract["protocol_version"], "diffs": diffs,
        "counts": {
            "bridge_routes": len(bridge_routes), "bridge_pairs": sum(len(r["methods"]) for r in bridge_routes),
            "core_routes": len(core_routes), "core_pairs": sum(len(r["methods"]) for r in core_routes),
            "cli_routes_verified": len(cli_snap["routes"]) if cli_snap else 0,
            "mcp_routes_verified": len(mcp_snap["called_routes"]) if mcp_snap else 0,
        },
    }


def _render_route_section(title: str, svc: dict, client_col: str, public_label: str) -> list[str]:
    out = [
        f"## {title}（{svc['route_count']} 路 / {svc['method_path_pair_count']} 方法路径对）", "",
        f"- 传输：`{svc['transport']}` · 鉴权头：`{svc['auth_header']}` · 公开例外：`{public_label}`", "",
        f"| 路径 | 方法 | 公开 | 响应类型 | 重试性 | {client_col} |", "| --- | --- | --- | --- | --- | --- |",
    ]
    for r in svc["routes"]:
        clients = ", ".join(r["clients"]) if r["clients"] else "*(loopback/test only)*"
        out.append(f"| `{r['path']}` | `{' / '.join(r['methods'])}` | {'yes' if r['public'] else 'no'} | `{r['response_type']}` | `{r['retryability']}` | {clients} |")
    return out


def render_protocol_doc(contract: dict) -> str:
    """Render deterministic, read-only Markdown protocol reference solely from protocol-v3.json."""
    v, bridge, core = contract["versions"], contract["services"]["bridge"], contract["services"]["core"]
    single, batch, mcp, safety = contract["actions"]["single"], contract["actions"]["batch"], contract["mcp"], contract["safety"]
    launch_alias = (single.get("aliases") or {}).get("launch", {"query": "name"})
    batch_alias = batch.get("aliases") or {"action": "op"}

    lines = [
        "<!-- AUTO-GENERATED READ-ONLY REFERENCE FROM tests/contracts/protocol-v3.json -->",
        "<!-- Do not edit manually. Regenerate via: python3 -B toolchain/protocol_v3_sync.py --render-doc -->", "",
        f"# DroidHand Protocol v{contract['protocol_version']} Reference (Read-Only)", "",
        "单一协议来源：[`tests/contracts/protocol-v3.json`](tests/contracts/protocol-v3.json)。",
        "Android/DroidHand 运行时**不加载**第二套 JSON 路由总表；本文件仅作为只读说明并由 `toolchain/protocol_v3_sync.py` 双向核验。", "",
        "## 版本矩阵（显式区分包版本、服务版本与协议版本）", "",
        "| 维度 | 当前值 | 声明位置 | 说明 |", "| --- | --- | --- | --- |",
        f"| APK 默认包版本 | `{v['apk_default']['version_name']}` (`versionCode {v['apk_default']['version_code']}`) | `{'`, `'.join(v['apk_default']['sources'])}` | 独立辅助 APK 构建默认值，不等同于已装设备版本 |",
        f"| 本地 HTTP 桥服务 | `{v['bridge_service']['version']}` | `{v['bridge_service']['source']}` | `/health` 返回的桥服务版本号 |",
        f"| MCP 服务 | `{v['mcp_server']['version']}` (MCP `{v['mcp_server']['mcp_protocol']}`) | `{v['mcp_server']['source']}` | `initialize` 返回的 `serverInfo.version` 与 `protocolVersion` |",
        f"| 通信协议 | `v{v['protocol']}` (`protocol: {v['protocol']}`) | `tests/contracts/protocol-v3.json` | 桥接、CLI、MCP 三端共享协议代际 |", "",
        "## 仓外技能交接说明", "",
        "- 本仓库工具链（`protocol_v3_sync.py`、`droidhand-lint.py`、测试套件）**严禁读写仓外文件**（包括用户目录或插件目录下的外部 `SKILL.md`）。",
        "- 若调整了 `tests/contracts/protocol-v3.json` 中的路由、动作、别名、状态码或版本矩阵：先在本仓完成三端代码修改、重生成本文件并通过 `protocol_v3_sync.py --check`，再按版本变更说明向仓外技能包另行交接更新。", "",
        *_render_route_section("桥接服务路由", bridge, "客户端", "GET /health"), "",
        *_render_route_section("虚拟屏核心路由", core, "调用方", "GET /ping"), "",
        "## 动作、批处理上限与参数别名", "",
        f"- 单步动作（{single['count']} 项）：`{'`, `'.join(single['items'])}`",
        f"- 单步锚点：`{'`, `'.join(single['anchors'])}` · 动作后观察：`{'`, `'.join(single['observe_modes'])}`",
        f"- 批处理动作（{batch['count']} 项，上限 `{batch['min_steps']}..{batch['max_steps']}` 步，推荐 `{batch['recommended_steps']}` 步）：`{'`, `'.join(batch['items'])}`",
        f"- 参数别名：批处理步骤 {', '.join(f'`{k}` → `{val}`' for k, val in batch_alias.items())}；MCP `dh_act(action=\"launch\")` 与 CLI `launch` 将 {', '.join(f'`{k}` → `{val}`' for k, val in launch_alias.items())}；MCP `dh_act(action=\"input\", blind=true)` 路由至 `/screen/blind_input`",
        f"- MCP 工具（{len(mcp['tools'])} 项）：`{'`, `'.join(mcp['tools'])}` · `dh_observe` 模式：`{'`, `'.join(mcp['observe_modes'])}`",
        f"- `dh_manage` 操作（{len(mcp['manage_ops'])} 项）：`{'`, `'.join(mcp['manage_ops'])}`", "",
        "## 错误状态码与安全护栏", "",
        f"- L2 确认：`{safety['l2_confirmation_error_code']}` (HTTP `{safety['l2_confirmation_http_status']}`, TTL `{safety['l2_confirm_token_ttl_ms']} ms`)",
        f"- 只读预览：`{safety['dry_run_error_code']}`（`dry_run_preview_only={str(safety['dry_run_preview_only']).lower()}`, `dry_run_issues_confirm_token={str(safety['dry_run_issues_confirm_token']).lower()}`）",
        f"- 急停熔断：`{safety['kill_switch_error_code']}` (HTTP `{safety['kill_switch_http_status']}`)", "",
        "| 服务 | 错误码 → HTTP 状态码 |", "| --- | --- |",
        "| Bridge | " + ", ".join(f"`{k}`={code}" for k, code in bridge["status_codes"].items()) + " |",
        "| Core | " + ", ".join(f"`{k}`={code}" for k, code in core["status_codes"].items()) + " |", "",
        *render_security_and_handshake_doc(contract),
    ]
    return "\n".join(lines)


def check_doc_sync(root: Path, contract: dict | None = None) -> dict:
    spec = contract if contract is not None else load_contract(root)
    doc_path = root / DOC_REL
    if not doc_path.is_file():
        return {"ok": False, "reason": "missing_doc", "doc_path": str(doc_path)}
    if doc_path.read_text(encoding="utf-8") != render_protocol_doc(spec):
        return {"ok": False, "reason": "doc_drift", "doc_path": str(doc_path)}
    return {"ok": True, "reason": "in_sync", "doc_path": str(doc_path)}


def run_full_check(root: Path, *, include_cli: bool = True, include_mcp: bool = True, check_doc: bool = True) -> dict:
    contract = load_contract(root)
    java_snap = extract_java_snapshot(root)
    sec_snap = extract_security_snapshot(root)
    cli_snap = probe_cli_fake_requests(root) if include_cli else None
    mcp_snap = probe_mcp_list_and_call(root) if include_mcp else None
    report = verify_three_way_sync(contract, java_snap, cli_snap, mcp_snap, sec_snap)
    if check_doc:
        doc_res = check_doc_sync(root, contract)
        report["doc"] = doc_res
        if not doc_res["ok"]:
            report["ok"] = False
            report["diffs"].append({"area": "doc.protocol_v3", "kind": doc_res["reason"], "path": str(DOC_REL)})
    return report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="DroidHand Protocol v3 single-source sync verifier & doc generator")
    parser.add_argument("--root", type=Path, default=None, help="DroidHand subtree root directory")
    parser.add_argument("--check", action="store_true", help="Verify 3-way sync (Java + fake CLI + MCP + doc)")
    parser.add_argument("--check-static", action="store_true", help="Verify Java registries, versions, and read-only doc only")
    parser.add_argument("--render-doc", action="store_true", help="Regenerate read-only PROTOCOL-V3.md from protocol-v3.json")
    parser.add_argument("--json", action="store_true", help="Emit JSON diff report")
    args = parser.parse_args(argv)

    root = args.root.resolve() if args.root is not None else Path(__file__).resolve().parents[1]
    if args.render_doc:
        doc_path = root / DOC_REL
        doc_path.write_text(render_protocol_doc(load_contract(root)), encoding="utf-8")
        print(f"protocol-v3-sync: rendered {doc_path}")
        return 0

    static_only = bool(args.check_static and not args.check)
    report = run_full_check(root, include_cli=not static_only, include_mcp=not static_only, check_doc=True)
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        for diff in report["diffs"]:
            print(f"DIFF [{diff['area']}] {diff['kind']}: {json.dumps(diff, ensure_ascii=False)}")
        c = report["counts"]
        status = "OK" if report["ok"] else "FAILED"
        print(f"protocol-v3-sync: {status} (v{report['protocol_version']} · bridge={c['bridge_routes']}/{c['bridge_pairs']} · core={c['core_routes']}/{c['core_pairs']} · cli={c['cli_routes_verified']} · mcp={c['mcp_routes_verified']} · diffs={len(report['diffs'])})")
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
