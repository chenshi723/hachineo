# SPDX-License-Identifier: Apache-2.0
import json
from pathlib import Path
import re
import shutil
import socket
import subprocess
import tempfile
import time
import unittest

try:
    import support
except ImportError:
    from tests import support

ROOT = support.ROOT
CONTRACT_PATH = Path(__file__).resolve().parent / "contracts" / "protocol-v3.json"

VALID_RETRYABILITY = frozenset({"read_only", "idempotent", "non_idempotent"})
VALID_RESPONSE_TYPES = frozenset({"json", "image_or_json"})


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


def _extract_bridge_registry(java_src: str) -> tuple[list[str], dict[str, tuple[str, ...]], list[str], list[str]]:
    body = _extract_method_body(java_src, r"(?:private\s+)?BridgeRoutes\s+buildRoutes\s*\([^)]*\)")
    paths: list[str] = []
    methods_map: dict[str, tuple[str, ...]] = {}
    public_paths: list[str] = []
    stream_paths: list[str] = []
    for kind, path in _BRIDGE_REG_RE.findall(body):
        paths.append(path)
        if path in methods_map:
            raise AssertionError(f"duplicate BridgeRoutes registration: {path}")
        methods_map[path] = _BRIDGE_REG_METHODS[kind]
        if kind == "getPublic":
            public_paths.append(path)
        if kind == "getStream":
            stream_paths.append(path)
    return paths, methods_map, public_paths, stream_paths


def _extract_method_body(java_src: str, signature_regex: str) -> str:
    return support.extract_java_method(java_src, signature_regex)


def _extract_switch_cases(method_body: str, prefix: str = "/") -> list[str]:
    cases = re.findall(r'case\s+"([^"]+)"\s*:', method_body)
    return [c for c in cases if c.startswith(prefix)] if prefix else cases


def _extract_required_methods(java_src: str) -> dict[str, tuple[str, ...]]:
    body = _extract_method_body(java_src, r"(?:private\s+)?static\s+String\s+requiredMethod\s*\([^)]*\)")
    result: dict[str, tuple[str, ...]] = {}
    pending: list[str] = []
    for line in body.splitlines():
        cm = re.search(r'case\s+"(/[^"]+)"\s*:', line)
        if cm:
            path = cm.group(1)
            if path in result or path in pending:
                raise AssertionError(f"duplicate requiredMethod case: {path}")
            pending.append(path)
        rm = re.search(r'return\s+"([^"]+)"\s*;', line)
        if rm:
            methods = tuple(rm.group(1).split("_OR_"))
            for path in pending:
                result[path] = methods
            pending.clear()
    if pending:
        raise AssertionError(f"dangling requiredMethod cases without return: {pending}")
    return result


def _extract_send_not_found_routes(java_src: str) -> dict[str, tuple[str, ...]]:
    body = _extract_method_body(java_src, r"(?:private\s+)?static\s+void\s+sendNotFound\s*\([^)]*\)")
    entries = re.findall(r'\.put\("([A-Z|]+)\s+(/[^"]+)"\)', body)
    result: dict[str, tuple[str, ...]] = {}
    for raw_methods, path in entries:
        if path in result:
            raise AssertionError(f"duplicate sendNotFound route: {path}")
        result[path] = tuple(raw_methods.split("|"))
    return result


def _extract_status_for_response(java_src: str) -> dict[str, int]:
    body = _extract_method_body(java_src, r"static\s+int\s+statusForResponse\s*\([^)]*\)")
    result: dict[str, int] = {}
    pending: list[str] = []
    for line in body.splitlines():
        cm = re.search(r'case\s+"([^"]+)"\s*:', line)
        if cm:
            err_code = cm.group(1)
            if err_code in result or err_code in pending:
                raise AssertionError(f"duplicate statusForResponse case: {err_code}")
            pending.append(err_code)
        rm = re.search(r"return\s+(\d+)\s*;", line)
        if rm and pending:
            status = int(rm.group(1))
            for err_code in pending:
                result[err_code] = status
            pending.clear()
    return result


def _assert_service_contract(
    service_name: str,
    service_spec: dict,
    dispatch_cases: list[str],
    required_methods: dict[str, tuple[str, ...]],
    status_map: dict[str, int],
    not_found_routes: dict[str, tuple[str, ...]] | None = None,
) -> None:
    # 1. No duplicates in dispatch switch
    seen_dispatch: set[str] = set()
    dups = [p for p in dispatch_cases if p in seen_dispatch or seen_dispatch.add(p)]
    if dups:
        raise AssertionError(f"{service_name}: duplicate dispatch route(s): {dups}")

    # 2. Build contract route map & validate counts and per-route metadata
    contract_map: dict[str, tuple[str, ...]] = {}
    for entry in service_spec["routes"]:
        path = entry["path"]
        if path in contract_map:
            raise AssertionError(f"{service_name}: duplicate route in contract: {path}")
        methods = tuple(entry["methods"])
        if not methods or any(m not in ("GET", "POST") for m in methods):
            raise AssertionError(f"{service_name}: invalid methods for {path}: {methods}")
        if entry["retryability"] not in VALID_RETRYABILITY:
            raise AssertionError(f"{service_name}: invalid retryability for {path}: {entry['retryability']}")
        if entry["response_type"] not in VALID_RESPONSE_TYPES:
            raise AssertionError(f"{service_name}: invalid response_type for {path}: {entry['response_type']}")
        if not entry.get("clients") and not (entry.get("no_client_reason") or "").strip():
            raise AssertionError(f"{service_name}: route {path} has no clients and no no_client_reason")
        contract_map[path] = methods

    if len(contract_map) != service_spec["route_count"]:
        raise AssertionError(
            f"{service_name}: route_count mismatch ({len(contract_map)} != {service_spec['route_count']})"
        )
    pair_count = sum(len(ms) for ms in contract_map.values())
    if pair_count != service_spec["method_path_pair_count"]:
        raise AssertionError(
            f"{service_name}: method_path_pair_count mismatch ({pair_count} != {service_spec['method_path_pair_count']})"
        )

    # 3. Compare dispatch switch paths against contract
    if set(dispatch_cases) != set(contract_map.keys()):
        missing = sorted(set(contract_map.keys()) - set(dispatch_cases))
        extra = sorted(set(dispatch_cases) - set(contract_map.keys()))
        raise AssertionError(f"{service_name}: dispatch mismatch missing={missing}, extra={extra}")

    # 4. Compare requiredMethod paths and method sets against contract
    if set(required_methods.keys()) != set(contract_map.keys()):
        missing = sorted(set(contract_map.keys()) - set(required_methods.keys()))
        extra = sorted(set(required_methods.keys()) - set(contract_map.keys()))
        raise AssertionError(f"{service_name}: requiredMethod path mismatch missing={missing}, extra={extra}")
    for path, expected_methods in contract_map.items():
        if set(required_methods[path]) != set(expected_methods):
            raise AssertionError(
                f"{service_name}: requiredMethod mismatch for {path}: "
                f"actual={required_methods[path]}, expected={expected_methods}"
            )

    # 5. Compare sendNotFound table (bridge only) against contract
    if not_found_routes is not None:
        if set(not_found_routes.keys()) != set(contract_map.keys()):
            missing = sorted(set(contract_map.keys()) - set(not_found_routes.keys()))
            extra = sorted(set(not_found_routes.keys()) - set(contract_map.keys()))
            raise AssertionError(f"{service_name}: sendNotFound path mismatch missing={missing}, extra={extra}")
        for path, expected_methods in contract_map.items():
            if set(not_found_routes[path]) != set(expected_methods):
                raise AssertionError(
                    f"{service_name}: sendNotFound method mismatch for {path}: "
                    f"actual={not_found_routes[path]}, expected={expected_methods}"
                )

    # 6. Verify HTTP status mappings
    for err_code, expected_status in service_spec["status_codes"].items():
        if err_code not in status_map:
            raise AssertionError(f"{service_name}: missing statusForResponse mapping for {err_code}")
        if status_map[err_code] != expected_status:
            raise AssertionError(
                f"{service_name}: wrong status for {err_code}: "
                f"actual={status_map[err_code]}, expected={expected_status}"
            )


def _query_mcp_initialize_and_tools() -> tuple[dict, list[dict]]:
    requests = [
        {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
        {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
    ]
    with tempfile.TemporaryDirectory() as tmp:
        env = support.make_isolated_mcp_env(tmp, None, token="", include_config=False)
        proc, responses = support.run_mcp_rpc(requests, env, timeout=10)
    if proc.returncode != 0:
        raise AssertionError(f"droidhand-mcp.mjs failed ({proc.returncode}): {proc.stderr}")
    return responses[1]["result"], responses[2]["result"]["tools"]


class ProtocolV3ContractTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.contract = json.loads(CONTRACT_PATH.read_text(encoding="utf-8"))
        cls.http_src = support.read_java_domain("bridge")
        cls.vs_src = support.read_java_domain("vscore")
        cls.batch_src = support.read_java_domain("batch")
        cls.safety_src = support.read_java_domain("safety")
        cls.cli_src = support.read_cli_sources()
        cls.mcp_src = support.read_mcp_sources()

    def test_bridge_routes_required_method_send_not_found_and_statuses(self):
        bridge_spec = self.contract["services"]["bridge"]
        self.assertEqual(bridge_spec["route_count"], 38)
        self.assertEqual(bridge_spec["method_path_pair_count"], 40)

        dispatch_paths, reg_methods, reg_public, reg_stream = _extract_bridge_registry(self.http_src)
        status_map = _extract_status_for_response(self.http_src)

        _assert_service_contract(
            "bridge", bridge_spec, dispatch_paths, reg_methods, status_map, reg_methods
        )
        self.assertEqual(dispatch_paths, [r["path"] for r in bridge_spec["routes"]])

        # Single-source registry: HttpServer derives auth public exception, 404, 405 & dispatch from BridgeRoutes
        server_src = (support.JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        self.assertIn("routes.isPublic(method, path)", server_src)
        self.assertIn("routes.match(path)", server_src)
        self.assertIn("routes.buildNotFoundBody(path)", server_src)
        self.assertIn("routes.dispatch(req, responder)", server_src)
        self.assertNotIn("private static String requiredMethod(", server_src)
        self.assertNotIn("private static void sendNotFound(", server_src)

        # Public auth exception & stream route match contract
        public_paths = [r["path"] for r in bridge_spec["routes"] if r["public"]]
        self.assertEqual(public_paths, ["/health"])
        self.assertEqual(reg_public, ["/health"])
        stream_expected = [r["path"] for r in bridge_spec["routes"] if r["response_type"] == "image_or_json"]
        self.assertEqual(reg_stream, stream_expected)

        # Client coverage in contract matches actual CLI/MCP references
        for entry in bridge_spec["routes"]:
            path = entry["path"]
            clients = set(entry["clients"])
            if "cli" in clients:
                self.assertRegex(self.cli_src, rf"""['"]{re.escape(path)}(?:['"\?]|$)""", path)
            if "mcp" in clients:
                self.assertRegex(self.mcp_src, rf"""['"`]{re.escape(path)}(?:['"`\?\$]|$)""", path)
            if not clients:
                self.assertIn(path, ("/ime/status", "/ime/restore"))
                self.assertTrue(entry.get("no_client_reason"))

    def test_bridge_routes_params_and_http_server_jvm_runtime(self):
        javac, java = shutil.which("javac"), shutil.which("java")
        if not (javac and java):
            self.skipTest("javac/java not available")
        spec_routes = self.contract["services"]["bridge"]["routes"]
        route_args = [
            f"{'|'.join(r['methods'])}:{r['path']}:{int(r['public'])}:{int(r['response_type'] == 'image_or_json')}"
            for r in spec_routes
        ]
        expected_404 = [f"{'|'.join(r['methods'])} {r['path']}" for r in spec_routes]
        with tempfile.TemporaryDirectory() as tmp:
            run_cp, has_android = support.compile_jvm_probe(
                Path(tmp), "BridgeRoutingProbe", _BRIDGE_PROBE_JAVA, javac=javac
            )
            mode = "full" if has_android else "routes_only"
            if mode != "full":
                run = subprocess.run(
                    [java, "-cp", run_cp, "com.local.droidhand.BridgeRoutingProbe", mode, *route_args],
                    capture_output=True, text=True, timeout=30, check=False,
                )
                self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
                self.assertIn("BRIDGE_ROUTING_OK", run.stdout)
                return

            proc = subprocess.Popen(
                [java, "-cp", run_cp, "com.local.droidhand.BridgeRoutingProbe", mode, *route_args],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
            )
            try:
                ready = proc.stdout.readline().strip()
                if not ready.startswith("PORT="):
                    self.fail(f"BridgeRoutingProbe failed to start: ready={ready!r} err={proc.stderr.read()}")
                port = int(ready.split("=", 1)[1])
                self._verify_live_http_server(port, expected_404)
                proc.stdin.write("quit\n")
                proc.stdin.flush()
                out_rest, err_rest = proc.communicate(timeout=10)
                self.assertEqual(proc.returncode, 0, out_rest + err_rest)
                self.assertIn("BRIDGE_ROUTING_OK", out_rest)
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=5)

    def _verify_live_http_server(self, port: int, expected_404: list[str]) -> None:
        def raw_req(payload: bytes, slow_split: float = 0.0) -> str:
            with socket.create_connection(("127.0.0.1", port), timeout=3.0) as s:
                s.settimeout(3.0)
                if slow_split > 0:
                    s.sendall(payload[:10])
                    time.sleep(slow_split)
                else:
                    s.sendall(payload)
                chunks = []
                while True:
                    try:
                        chunk = s.recv(4096)
                    except socket.timeout:
                        break
                    if not chunk:
                        break
                    chunks.append(chunk)
                return b"".join(chunks).decode("utf-8", errors="replace")

        no_tok = f"Host: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n"
        hdr = f"Host: 127.0.0.1:{port}\r\nX-DroidHand-Token: tok-secret\r\nConnection: close\r\n\r\n"
        # Auth before 405/404; only GET /health is public
        self.assertTrue(raw_req(f"GET /health HTTP/1.1\r\n{no_tok}".encode()).startswith("HTTP/1.1 200 OK"))
        for bad_unauth in ("POST /health", "PUT /screen/tap", "GET /unknown"):
            self.assertTrue(raw_req(f"{bad_unauth} HTTP/1.1\r\n{no_tok}".encode()).startswith("HTTP/1.1 401 "), bad_unauth)
        # 404 exact 37-route order
        r404 = raw_req(f"GET /unknown HTTP/1.1\r\n{hdr}".encode())
        self.assertTrue(r404.startswith("HTTP/1.1 404 "))
        self.assertEqual(json.loads(r404.split("\r\n\r\n", 1)[1])["routes"], expected_404)
        # Dual-method & 405 allowed header
        self.assertEqual(json.loads(raw_req(f"GET /screen/wait HTTP/1.1\r\n{hdr}".encode()).split("\r\n\r\n", 1)[1])["method"], "GET")
        self.assertEqual(json.loads(raw_req(f"POST /screen/wait HTTP/1.1\r\n{hdr}".encode()).split("\r\n\r\n", 1)[1])["method"], "POST")
        r405 = raw_req(f"PUT /screen/wait HTTP/1.1\r\n{hdr}".encode())
        self.assertTrue(r405.startswith("HTTP/1.1 405 ") and json.loads(r405.split("\r\n\r\n", 1)[1])["allowed"] == "GET, POST")
        r405_tap = raw_req(f"GET /screen/tap HTTP/1.1\r\n{hdr}".encode())
        self.assertTrue(r405_tap.startswith("HTTP/1.1 405 ") and json.loads(r405_tap.split("\r\n\r\n", 1)[1])["allowed"] == "POST")
        # Independent /intent/share 48MB limit vs 2MB default
        self.assertTrue(raw_req(f"POST /screen/tap HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nX-DroidHand-Token: tok-secret\r\nContent-Length: 2097153\r\nConnection: close\r\n\r\n".encode()).startswith("HTTP/1.1 413 "))
        self.assertTrue(raw_req(f"POST /intent/share HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nX-DroidHand-Token: tok-secret\r\nContent-Length: 50331649\r\nConnection: close\r\n\r\n".encode()).startswith("HTTP/1.1 413 "))
        big_body = b'{"p":"' + b"a" * 2100000 + b'"}'
        self.assertTrue(raw_req(f"POST /intent/share HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nX-DroidHand-Token: tok-secret\r\nContent-Length: {len(big_body)}\r\nConnection: close\r\n\r\n".encode() + big_body).startswith("HTTP/1.1 200 OK"))
        # Single-commit on InvalidParameterException, pre-commit exception, post-stream exception, and 408 timeout
        r_bad = raw_req(f"GET /apps?anchor=bad HTTP/1.1\r\n{hdr}".encode())
        self.assertEqual((r_bad.startswith("HTTP/1.1 400 "), r_bad.count("HTTP/1.1 "), json.loads(r_bad.split("\r\n\r\n", 1)[1])["parameter"]), (True, 1, "anchor"))
        r_boom = raw_req(f"GET /apps?err=boom HTTP/1.1\r\n{hdr}".encode())
        self.assertEqual((r_boom.startswith("HTTP/1.1 500 "), r_boom.count("HTTP/1.1 "), json.loads(r_boom.split("\r\n\r\n", 1)[1])["error"]), (True, 1, "internal_error"))
        r_half = raw_req(f"GET /screen/shot?mode=partial_throw HTTP/1.1\r\n{hdr}".encode())
        self.assertTrue(r_half.startswith("HTTP/1.1 200 OK") and r_half.endswith("PARTIAL") and r_half.count("HTTP/1.1 ") == 1)
        r_408 = raw_req(f"GET /health HTTP/1.1\r\n{no_tok}".encode(), slow_split=0.32)
        self.assertEqual((r_408.startswith("HTTP/1.1 408 "), r_408.count("HTTP/1.1 "), json.loads(r_408.split("\r\n\r\n", 1)[1])["error"]), (True, 1, "request_timeout"))
        # Keep-Alive idle close on reqCount > 0 sends NO 408
        r_ka = raw_req(f"GET /health HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: keep-alive\r\n\r\n".encode())
        self.assertTrue(r_ka.startswith("HTTP/1.1 200 OK") and r_ka.count("HTTP/1.1 ") == 1 and "request_timeout" not in r_ka)

    def test_core_routes_required_method_and_statuses(self):
        core_spec = self.contract["services"]["core"]
        self.assertEqual(core_spec["route_count"], 18)
        self.assertEqual(core_spec["method_path_pair_count"], 19)

        route_body = _extract_method_body(self.vs_src, r"(?:private\s+)?static\s+boolean\s+route\s*\([^)]*\)")
        dispatch_cases = _extract_switch_cases(route_body)
        required_methods = _extract_required_methods(self.vs_src)
        status_map = _extract_status_for_response(self.vs_src)

        _assert_service_contract("core", core_spec, dispatch_cases, required_methods, status_map)

        # Public auth exception: GET /ping only
        public_paths = [r["path"] for r in core_spec["routes"] if r["public"]]
        self.assertEqual(public_paths, ["/ping"])
        self.assertIn('boolean isPublicPing = "/ping".equals(path) && "GET".equals(method);', self.vs_src)

    def test_mcp_tools_list_batch_executor_safety_and_versions_align(self):
        init_res, tools = _query_mcp_initialize_and_tools()
        versions = self.contract["versions"]

        # Versions matrix matches actual production declarations without altering them
        self.assertEqual(init_res["serverInfo"]["version"], versions["mcp_server"]["version"])
        self.assertEqual(init_res["protocolVersion"], versions["mcp_server"]["mcp_protocol"])
        self.assertIn(f'public static final String VERSION = "{versions["bridge_service"]["version"]}";', self.http_src)
        self.assertIn(f'result.put("protocol", {versions["protocol"]});', self.http_src)

        gradle_src = (ROOT / "app" / "build.gradle").read_text(encoding="utf-8")
        apk_sh = (ROOT / "build-apk.sh").read_text(encoding="utf-8")
        self.assertIn(f"versionName '{versions['apk_default']['version_name']}'", gradle_src)
        self.assertIn(f"versionCode {versions['apk_default']['version_code']}", gradle_src)
        self.assertIn(f'VERSION_NAME="${{VERSION_NAME:-{versions["apk_default"]["version_name"]}}}"', apk_sh)
        self.assertIn(f'VERSION_CODE="${{VERSION_CODE:-{versions["apk_default"]["version_code"]}}}"', apk_sh)

        # MCP tools/list schemas align with protocol-v3.json
        self.assertEqual([t["name"] for t in tools], self.contract["mcp"]["tools"])
        by_name = {t["name"]: t["inputSchema"] for t in tools}

        self.assertEqual(
            by_name["dh_observe"]["properties"]["mode"]["enum"],
            self.contract["mcp"]["observe_modes"],
        )
        self.assertEqual(
            by_name["dh_act"]["properties"]["action"]["enum"],
            self.contract["actions"]["single"]["items"],
        )
        self.assertEqual(len(self.contract["actions"]["single"]["items"]), 13)
        self.assertEqual(
            by_name["dh_act"]["properties"]["anchor"]["enum"],
            self.contract["actions"]["single"]["anchors"],
        )
        self.assertEqual(
            by_name["dh_act"]["properties"]["observe"]["enum"],
            self.contract["actions"]["single"]["observe_modes"],
        )

        batch_step_props = by_name["dh_batch"]["properties"]["steps"]["items"]["properties"]
        self.assertEqual(batch_step_props["op"]["enum"], self.contract["actions"]["batch"]["items"])
        self.assertEqual(len(self.contract["actions"]["batch"]["items"]), 13)
        self.assertIn("action", batch_step_props)
        self.assertEqual(batch_step_props["anchor"]["enum"], self.contract["actions"]["batch"]["anchors"])
        self.assertEqual(
            by_name["dh_manage"]["properties"]["op"]["enum"],
            self.contract["mcp"]["manage_ops"],
        )

        # BatchExecutor.java step switch, max_steps=50, and action->op alias match contract
        self.assertIn(f"MAX_BATCH_STEPS = {self.contract['actions']['batch']['max_steps']};", self.batch_src)
        self.assertIn('step.optString("action", "")', self.batch_src)
        step_body = _extract_method_body(self.batch_src, r"(?:private\s+)?static\s+JSONObject\s+executeSingleStep\s*\([^)]*\)")
        batch_cases = _extract_switch_cases(step_body, prefix="")
        self.assertEqual(set(batch_cases), set(self.contract["actions"]["batch"]["items"]))
        self.assertEqual(len(batch_cases), 13)

        # SafetyPolicy.java: dry_run is preview-only (never issues confirm_token)
        safety_spec = self.contract["safety"]
        self.assertTrue(safety_spec["dry_run_preview_only"])
        self.assertFalse(safety_spec["dry_run_issues_confirm_token"])
        check_body = _extract_method_body(
            self.safety_src,
            r"static\s+JSONObject\s+checkOrCreateConfirmation\s*\(\s*Bitmap\s+previewSource,\s*Rect\s+targetBounds,\s*int\s+screenW",
        )
        dry_block = support.extract_java_block(check_body, r"if\s*\(\s*dryRun\s*\)")
        self.assertIn(f'Json.error("{safety_spec["dry_run_error_code"]}")', dry_block)
        self.assertNotIn("confirm_token", dry_block)
        self.assertNotIn("issueToken", dry_block)
        self.assertIn(f'Json.error("{safety_spec["l2_confirmation_error_code"]}")', check_body)
        self.assertIn("CONFIRM_TOKEN_TTL_MS = 30_000L", self.safety_src)

    def test_contract_validator_negative_self_tests(self):
        mini_spec = {
            "route_count": 2,
            "method_path_pair_count": 3,
            "status_codes": {"confirmation_required": 428},
            "routes": [
                {"path": "/health", "methods": ["GET"], "public": True, "response_type": "json", "retryability": "read_only", "clients": ["cli"]},
                {"path": "/kill_switch", "methods": ["GET", "POST"], "public": False, "response_type": "json", "retryability": "idempotent", "clients": ["cli"]},
            ],
        }
        good_dispatch = ["/health", "/kill_switch"]
        good_req = {"/health": ("GET",), "/kill_switch": ("GET", "POST")}
        good_nf = {"/health": ("GET",), "/kill_switch": ("GET", "POST")}
        good_status = {"confirmation_required": 428}

        # Baseline valid check passes
        _assert_service_contract("mini", mini_spec, good_dispatch, good_req, good_status, good_nf)

        # 1. Duplicate dispatch route fails
        with self.assertRaisesRegex(AssertionError, "duplicate dispatch"):
            _assert_service_contract("mini", mini_spec, ["/health", "/kill_switch", "/health"], good_req, good_status, good_nf)

        # 2. Missing method fails
        with self.assertRaisesRegex(AssertionError, "requiredMethod mismatch"):
            _assert_service_contract("mini", mini_spec, good_dispatch, {"/health": ("GET",), "/kill_switch": ("GET",)}, good_status, good_nf)

        # 3. Wrong HTTP status fails
        with self.assertRaisesRegex(AssertionError, "wrong status"):
            _assert_service_contract("mini", mini_spec, good_dispatch, good_req, {"confirmation_required": 400}, good_nf)

        # 4. Undeclared extra route fails
        with self.assertRaisesRegex(AssertionError, "dispatch mismatch"):
            _assert_service_contract("mini", mini_spec, ["/health", "/kill_switch", "/secret/backdoor"], good_req, good_status, good_nf)

        # 5. Missing route in sendNotFound fails
        with self.assertRaisesRegex(AssertionError, "sendNotFound path mismatch"):
            _assert_service_contract("mini", mini_spec, good_dispatch, good_req, good_status, {"/health": ("GET",)})

        # 6. Duplicate route in Java extractor fails loudly
        dup_req_java = '''
        private static String requiredMethod(String path) {
            switch (path) {
                case "/health":
                case "/health":
                    return "GET";
                default: return null;
            }
        }
        '''
        with self.assertRaisesRegex(AssertionError, "duplicate requiredMethod"):
            _extract_required_methods(dup_req_java)

        dup_nf_java = '''
        private static void sendNotFound(OutputStream out) {
            arr.put("GET /health").put("GET /health");
        }
        '''
        with self.assertRaisesRegex(AssertionError, "duplicate sendNotFound"):
            _extract_send_not_found_routes(dup_nf_java)

        dup_reg_java = '''
        private BridgeRoutes buildRoutes() {
            BridgeRoutes r = new BridgeRoutes();
            r.getPublic("/health", req -> null);
            r.post("/health", req -> null);
            return r;
        }
        '''
        with self.assertRaisesRegex(AssertionError, "duplicate BridgeRoutes"):
            _extract_bridge_registry(dup_reg_java)


_BRIDGE_PROBE_JAVA = r"""package com.local.droidhand;
import org.json.*; import java.io.*; import java.net.*; import java.nio.charset.StandardCharsets; import java.util.*; import java.util.concurrent.*; import java.util.concurrent.atomic.AtomicInteger;
public final class BridgeRoutingProbe {
    private static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }
    public static void main(String[] args) throws Exception {
        BridgeRoutes routes = new BridgeRoutes(); List<String> expected404 = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String[] p = args[i].split(":"); String ms = p[0], path = p[1]; expected404.add(ms + " " + path);
            if ("1".equals(p[2])) routes.getPublic(path, req -> Json.ok().put("route", req.path));
            else if ("1".equals(p[3])) routes.getStream(path, (req, res) -> {
                if ("partial_throw".equals(req.query.get("mode"))) {
                    OutputStream ro = res.beginRawStream(200, "image/jpeg", 100L, null, false);
                    ro.write("PARTIAL".getBytes(StandardCharsets.ISO_8859_1)); ro.flush(); throw new IOException("drop");
                }
                return res.sendJson(200, Json.ok().put("stream", true));
            });
            else if ("/intent/share".equals(path)) routes.postWithBodyLimit(path, BridgeRoutes.SHARE_MAX_BODY, req -> Json.ok());
            else if (ms.contains("|")) routes.getOrPost(path, req -> Json.ok().put("method", req.method));
            else if ("GET".equals(ms)) routes.get(path, req -> {
                if ("bad".equals(req.query.get("anchor"))) throw new BridgeParams.InvalidParameterException("anchor");
                if ("boom".equals(req.query.get("err"))) throw new RuntimeException("boom");
                return Json.ok().put("route", req.path);
            });
            else routes.post(path, req -> Json.ok().put("route", req.path));
        }
        check(routes.routeCount() == 38 && routes.methodPathPairCount() == 40 && routes.notFoundRouteLabels().equals(expected404), "registry");
        check(routes.isPublic("GET", "/health") && !routes.isPublic("POST", "/health") && !routes.isPublic("GET", "/apps"), "public");
        check(routes.maxBodyBytes("/intent/share") == BridgeRoutes.SHARE_MAX_BODY && routes.maxBodyBytes("/screen/tap") == BridgeRoutes.DEFAULT_MAX_BODY, "limits");
        check("GET_OR_POST".equals(routes.requiredMethod("/screen/wait")) && "GET_OR_POST".equals(routes.requiredMethod("/kill_switch")) && routes.requiredMethod("/nope") == null, "methods");
        boolean dup = false; try { routes.get("/health", req -> Json.ok()); } catch (IllegalArgumentException e) { dup = true; } check(dup, "dup");
        BridgeParams.Query q = BridgeParams.Query.parse("http://127.0.0.1:18765/screen/find?text=a+b%2Bc&text=2&limit=15&empty=#frag");
        check("/screen/find".equals(q.path()) && "a b+c".equals(q.get("text")) && q.has("empty") && "".equals(q.get("empty")), "query");
        JSONObject b = new JSONObject("{\"limit\":9,\"nullKey\":null,\"emptyKey\":\"\",\"badBool\":true,\"badObj\":{}}");
        BridgeParams.Query q2 = BridgeParams.Query.parse("/x?nullKey=42&emptyKey=99");
        check(BridgeParams.intParam(b, q, "limit", 0) == 9 && BridgeParams.intParam(b, q2, "nullKey", 0) == 42 && BridgeParams.intParam(b, q2, "emptyKey", 7) == 7, "prec");
        for (String bad : new String[]{"badBool", "badObj"}) { boolean t = false; try { BridgeParams.intParam(b, q2, bad, 0); } catch (BridgeParams.InvalidParameterException e) { t = bad.equals(e.parameter); } check(t, bad); }
        boolean rt = false; try { BridgeParams.intParam(b, q2, "limit", 0, 10, 20); } catch (BridgeParams.InvalidParameterException e) { rt = true; } check(rt, "range");
        if ("full".equals(args[0])) {
            ServerSocket srv = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")); int port = srv.getLocalPort();
            ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 8, 5, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
            AtomicInteger scopeBal = new AtomicInteger(0);
            HttpServer server = new HttpServer("tok-secret", routes, port, pool, null, scopeBal::incrementAndGet, scopeBal::decrementAndGet, 180L, 180L, 1500L, 150L);
            Thread acc = new Thread(() -> { while (!srv.isClosed()) { try { Socket c = srv.accept(); pool.execute(() -> server.handle(c)); } catch (IOException ignored) { break; } } });
            acc.setDaemon(true); acc.start();
            System.out.println("PORT=" + port); System.out.flush();
            new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
            srv.close(); pool.shutdown(); pool.awaitTermination(3, TimeUnit.SECONDS);
            check(scopeBal.get() == 0, "scope balance=" + scopeBal.get());
        }
        System.out.println("BRIDGE_ROUTING_OK");
    }
}"""
