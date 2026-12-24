# SPDX-License-Identifier: Apache-2.0
"""Cross-layer retry classification, budget, and wire-fault policy tests (R-49)."""

from __future__ import annotations

import contextlib
import importlib.util
import io
import json
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch

try:
    import support
except ImportError:
    from tests import support

ROOT = support.ROOT
CONTRACT_PATH = Path(__file__).resolve().parent / "contracts" / "protocol-v3.json"
CORE_TRANSPORT_JAVA = support.JAVA_DIR / "CoreHttpTransport.java"
BRIDGE_MJS = ROOT / "mcp" / "bridge.mjs"

SPEC = importlib.util.spec_from_file_location("droidhand", ROOT / "droidhand.py")
cli = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(cli)


def _unused_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def _read_http_req(conn: socket.socket) -> tuple[str, str] | None:
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = conn.recv(4096)
        if not chunk or len(buf) > 65536:
            return None
        buf += chunk
    head, rest = buf.split(b"\r\n\r\n", 1)
    lines = head.decode("iso-8859-1").split("\r\n")
    parts = lines[0].split(" ")
    if len(parts) < 2:
        return None
    clen = 0
    for line in lines[1:]:
        if ":" in line and line.split(":", 1)[0].strip().lower() == "content-length":
            clen = int(line.split(":", 1)[1].strip() or "0")
    while len(rest) < clen:
        chunk = conn.recv(min(4096, clen - len(rest)))
        if not chunk:
            break
        rest += chunk
    return parts[0].upper(), parts[1]


@contextlib.contextmanager
def _tcp_server(action_fn):
    """Raw loopback TCP HTTP/1.1 server supporting EOF, half-stream, keep-alive, and hangs."""
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(16)
    srv.settimeout(0.2)
    stop, lock = threading.Event(), threading.Lock()
    recorded: list[tuple[str, str]] = []
    counts, workers = [0, 0], []

    def serve_conn(conn: socket.socket, cid: int) -> None:
        conn.settimeout(2.0)
        lidx = 0
        with contextlib.suppress(OSError), conn:
            while not stop.is_set():
                parsed = _read_http_req(conn)
                if parsed is None:
                    return
                method, path = parsed
                lidx += 1
                with lock:
                    counts[1] += 1
                    tidx = counts[1]
                    recorded.append((method, path))
                kind, payload, keep = action_fn(method, path, cid, lidx, tidx)
                if kind == "eof":
                    return
                if kind == "hang":
                    stop.wait(float(payload))
                    return
                raw = payload if isinstance(payload, bytes) else json.dumps(payload).encode("utf-8")
                if kind == "half":
                    hdr = f"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {len(raw) + 64}\r\nConnection: close\r\n\r\n"
                    conn.sendall(hdr.encode("iso-8859-1") + raw)
                    return
                ctype = "image/jpeg" if kind == "image" else "application/json; charset=utf-8"
                hdr = f"HTTP/1.1 200 OK\r\nContent-Type: {ctype}\r\nContent-Length: {len(raw)}\r\nConnection: {'keep-alive' if keep else 'close'}\r\n\r\n"
                conn.sendall(hdr.encode("iso-8859-1") + raw)
                if not keep:
                    return

    def accept_loop() -> None:
        while not stop.is_set():
            try:
                conn, _ = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            with lock:
                counts[0] += 1
                cid = counts[0]
            t = threading.Thread(target=serve_conn, args=(conn, cid), daemon=True)
            t.start()
            workers.append(t)

    acceptor = threading.Thread(target=accept_loop, daemon=True)
    acceptor.start()
    try:
        yield srv.getsockname()[1], recorded
    finally:
        stop.set()
        srv.close()
        acceptor.join(timeout=2.0)
        for t in workers:
            t.join(timeout=1.0)


def _node_bridge(js_body: str, timeout: float = 15.0) -> dict:
    script = f"import {{ BridgeClient, isReadOnlyBridgeRequest }} from {str(BRIDGE_MJS)!r};\n{js_body}\n"
    proc = subprocess.run(["node", "--input-type=module", "-e", script], capture_output=True, text=True, timeout=timeout, check=False)
    if proc.returncode != 0:
        raise AssertionError(f"node failed ({proc.returncode}): {proc.stderr}\n{proc.stdout}")
    return json.loads(proc.stdout.strip().splitlines()[-1])


class RetryPolicyTests(unittest.TestCase):
    _jvm_dir: tempfile.TemporaryDirectory | None = None
    _jvm_cp: Path | None = None

    @classmethod
    def setUpClass(cls):
        cls.contract = json.loads(CONTRACT_PATH.read_text(encoding="utf-8"))
        javac, java = shutil.which("javac"), shutil.which("java")
        if javac and java:
            cls._jvm_dir = tempfile.TemporaryDirectory()
            cp = Path(cls._jvm_dir.name)
            probe_src = cp / "CoreHttpTransportProbe.java"
            probe_src.write_text(_JVM_PROBE_JAVA, encoding="utf-8")
            comp = subprocess.run([javac, "--release", "8", "-d", str(cp), str(CORE_TRANSPORT_JAVA), str(probe_src)],
                                  capture_output=True, text=True, timeout=30, check=False)
            if comp.returncode != 0:
                raise AssertionError(f"CoreHttpTransport javac --release 8 failed:\n{comp.stderr}")
            cls._jvm_cp = cp

    @classmethod
    def tearDownClass(cls):
        if cls._jvm_dir is not None:
            cls._jvm_dir.cleanup()

    def _jvm(self, *args: str) -> dict:
        if self._jvm_cp is None:
            self.skipTest("javac/java not available")
        proc = subprocess.run(["java", "-cp", str(self._jvm_cp), "com.local.droidhand.CoreHttpTransportProbe", *args],
                              capture_output=True, text=True, timeout=20, check=False)
        self.assertEqual(proc.returncode, 0, f"stdout={proc.stdout}\nstderr={proc.stderr}")
        return json.loads(proc.stdout.strip().splitlines()[-1])

    def _cli(self, argv: list[str]) -> tuple[int, dict]:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(io.StringIO()):
            rc = cli.main(argv)
        return rc, json.loads(buf.getvalue())

    def _mcp(self, port: int, calls: list[dict], extra_env: dict | None = None) -> list[dict]:
        with tempfile.TemporaryDirectory() as tmp:
            env = support.make_isolated_mcp_env(tmp, port, token="mcp-retry-tok", extra_env=extra_env)
            reqs = [{"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}}]
            for idx, call in enumerate(calls, start=2):
                reqs.append({"jsonrpc": "2.0", "id": idx, "method": "tools/call", "params": call})
            proc, resps = support.run_mcp_rpc(reqs, env, timeout=15)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            return [json.loads(resps[i]["result"]["content"][0]["text"].splitlines()[0]) for i in range(2, 2 + len(calls))]

    def _assert_unknown_write(self, payload: dict, cause: str) -> None:
        self.assertFalse(payload["ok"])
        self.assertEqual(payload["error"], "write_outcome_unknown")
        self.assertEqual(payload["outcome"], "unknown")
        self.assertIs(payload["recheck_required"], True)
        self.assertIs(payload["retried"], False)
        self.assertEqual(payload["cause"], cause)

    # 1. Cross-layer classification parity vs protocol-v3.json
    def test_retry_classification_parity_python_node_and_jvm(self):
        def pairs_for(svc: str):
            out = []
            for route in self.contract["services"][svc]["routes"]:
                by_m = route.get("retryability_by_method") or {}
                for m in route["methods"]:
                    out.append((m, route["path"], by_m.get(m, route["retryability"]) == "read_only"))
            return out

        bridge_pairs = pairs_for("bridge")
        self.assertEqual((len(bridge_pairs), sum(r for _, _, r in bridge_pairs)), (40, 15))
        for m, p, ro in bridge_pairs:
            self.assertEqual((cli.is_read_only_bridge_request(m, p), cli.is_read_only_bridge_request(m, p + "?display=5")), (ro, ro), (m, p))

        if shutil.which("node"):
            js_pairs = json.dumps([[m, p] for m, p, _ in bridge_pairs])
            node_out = _node_bridge(
                f"const r = {js_pairs}.map(([m,p])=>[isReadOnlyBridgeRequest(m,p),isReadOnlyBridgeRequest(m,p+'?display=5')]);"
                "console.log(JSON.stringify({r}));"
            )["r"]
            for i, (m, p, ro) in enumerate(bridge_pairs):
                self.assertEqual(node_out[i], [ro, ro], (m, p))

        core_pairs = pairs_for("core")
        self.assertEqual((len(core_pairs), sum(r for _, _, r in core_pairs)), (19, 8))
        if self._jvm_cp is not None:
            jvm_out = self._jvm("parity", *(f"{m}:{p}" for m, p, _ in core_pairs))["results"]
            for i, (m, p, ro) in enumerate(core_pairs):
                self.assertEqual(jvm_out[i], [ro, ro], (m, p))

    # 2. CLI: received-without-response & half-stream
    def test_cli_received_without_response_and_half_stream(self):
        with _tcp_server(lambda *a: ("eof", None, False)) as (port, rec):
            rc, payload = self._cli(["--url", f"http://127.0.0.1:{port}", "--token", "t", "--json", "tap", "10", "20"])
        self.assertEqual((rc, len(rec)), (1, 1))
        self._assert_unknown_write(payload, "bridge_unreachable")

        warmed = lambda m, p, *_: ("ok", {"ok": True, "service": "droidhand"}, True) if m == "GET" else ("eof", None, False)
        with _tcp_server(warmed) as (port, rec):
            client = cli.Client(f"http://127.0.0.1:{port}", "t", timeout=2.0)
            try:
                self.assertTrue(client.json("/health")["ok"])
                with self.assertRaises(cli.BridgeTransportError) as ctx:
                    client.json("/screen/tap", "POST", {"x": 10, "y": 20})
            finally:
                client.close()
        self.assertEqual(sum(1 for m, p in rec if m == "POST" and p == "/screen/tap"), 1)
        self._assert_unknown_write(ctx.exception.to_payload(), "bridge_unreachable")

        with _tcp_server(lambda *a: ("hang", 2.0, False)) as (port, rec):
            rc, payload = self._cli(["--url", f"http://127.0.0.1:{port}", "--token", "t", "--timeout", "0.2", "--json", "tap", "10", "20"])
        self.assertEqual((rc, len(rec)), (1, 1))
        self._assert_unknown_write(payload, "request_timeout")

        with _tcp_server(lambda *a: ("half", b'{"ok":true', False)) as (port, rec):
            rc, payload = self._cli(["--url", f"http://127.0.0.1:{port}", "--token", "t", "--json", "current"])
        self.assertEqual((rc, len(rec), payload["error"], payload["retried"]), (1, 1, "incomplete_response", False))

        with _tcp_server(lambda *a: ("half", b'{"ok":true', False)) as (port, rec):
            rc, payload = self._cli(["--url", f"http://127.0.0.1:{port}", "--token", "t", "--json", "tap", "10", "20"])
        self.assertEqual((rc, len(rec)), (1, 1))
        self._assert_unknown_write(payload, "incomplete_response")

    # 3. CLI: earlier-step-succeeded
    def test_cli_earlier_step_succeeded(self):
        with tempfile.TemporaryDirectory() as tmp:
            state_path = Path(tmp) / "vscreen-state.json"
            with patch.object(cli, "VS_STATE_FILE", str(state_path)), patch.object(cli, "_DISPLAY_SIZE_CACHE", {}):
                cli.save_vscreen_state({"display_id": 7, "port": 19100, "token": "t"})
                calls = []

                class CompoundClient:
                    base = "http://127.0.0.1:18765"

                    def json(self, path, method="GET", payload=None):
                        calls.append((method, path))
                        if path.startswith("/vscreen/status?display=7"):
                            return {"ok": True, "display": {"width": 720, "height": 1560}}
                        if path.startswith("/screen/find"):
                            return {"ok": True, "matches": []}
                        return {"ok": False, "error": "display_mismatch", "registered_display": 9}

                with patch.object(cli, "Client", return_value=CompoundClient()):
                    rc, payload = self._cli(["--url", "http://127.0.0.1:18765", "--token", "t", "--json", "scroll-find", "Target", "--vscreen"])
                self.assertEqual((rc, payload["error"], len(calls)), (1, "display_mismatch", 3))
                self.assertEqual([c[1].split("?")[0] for c in calls], ["/vscreen/status", "/screen/find", "/screen/swipe"])

                # Positive contrast: pre-exec display_mismatch WITH registered_display refreshes once
                pos_calls = []

                class PreExecClient:
                    base = "http://127.0.0.1:18765"

                    def json(self, path, method="GET", payload=None):
                        pos_calls.append((path, payload))
                        if path == "/screen/tap" and payload.get("display") == 7:
                            return {"ok": False, "error": "display_mismatch", "registered_display": 9}
                        if path == "/vscreen/status?brief=1":
                            return {"ok": True, "active": True, "display_id": 9}
                        return {"ok": True, "display": 9}

                with patch.object(cli, "Client", return_value=PreExecClient()):
                    rc_pos, p_pos = self._cli(["--url", "http://127.0.0.1:18765", "--token", "t", "--json", "tap", "500", "500", "--vscreen"])
                self.assertEqual((rc_pos, p_pos["ok"], [c[0] for c in pos_calls]), (0, True, ["/screen/tap", "/vscreen/status?brief=1", "/screen/tap"]))

                # Negative contrast: core_unreachable or display_mismatch w/o registered_display -> 0 retries
                cli.save_vscreen_state({"display_id": 7, "port": 19100, "token": "t"})
                for err_resp in ({"ok": False, "error": "core_unreachable"}, {"ok": False, "error": "display_mismatch"}):
                    neg_calls = []

                    class NegClient:
                        base = "http://127.0.0.1:18765"

                        def json(self, path, method="GET", payload=None):
                            neg_calls.append(path)
                            return err_resp

                    with patch.object(cli, "Client", return_value=NegClient()):
                        rc_neg, _ = self._cli(["--url", "http://127.0.0.1:18765", "--token", "t", "--json", "tap", "500", "500", "--vscreen"])
                    self.assertEqual((rc_neg, neg_calls), (1, ["/screen/tap"]))

        # Compound autodiscover blocked when step 1 already completed
        with _tcp_server(lambda *a: ("ok", {"ok": True, "active": True, "display_id": 15}, False)) as (p_init, _):
            orig = cli.Client

            class Step2Refused(orig):
                def _get_connection(self):
                    if self.completed_requests >= 1:
                        raise ConnectionRefusedError("stopped after step 1")
                    return super()._get_connection()

            with patch.object(cli, "DEFAULT_URL", "http://127.0.0.1:18765"), \
                 patch.object(cli, "_URL_EXPLICIT", False), \
                 patch.object(cli, "VS_STATE_FILE", str(Path(tempfile.gettempdir()) / "nonexistent-vs.json")), \
                 patch.object(cli, "Client", side_effect=lambda u, t, to=30.0: Step2Refused(f"http://127.0.0.1:{p_init}", t, to)), \
                 patch.object(cli, "discover_bridge_url", return_value="http://127.0.0.1:18766") as mock_disc:
                rc, payload = self._cli(["--token", "t", "--json", "vscreen", "clear"])
            self.assertEqual((rc, payload["error"]), (2, "connection_failed"))
            mock_disc.assert_not_called()

    # 4. CLI: read-only disconnect & autodiscover budget
    def test_cli_read_only_disconnect(self):
        def stale_once(m, p, cid, lidx, tidx):
            return ("ok", {"ok": True}, True) if tidx == 1 else (("eof", None, False) if tidx == 2 else ("ok", {"ok": True, "recovered": True}, False))

        for method, path in (("GET", "/screen/current"), ("POST", "/screen/wait")):
            with _tcp_server(stale_once) as (port, rec):
                client = cli.Client(f"http://127.0.0.1:{port}", "t", timeout=2.0)
                try:
                    self.assertTrue(client.json("/health")["ok"])
                    res = client.json(path, method, {"text": "x"} if method == "POST" else None)
                finally:
                    client.close()
            self.assertTrue(res["recovered"])
            self.assertEqual(sum(1 for m, p in rec if m == method and p == path), 2)

        with _tcp_server(lambda *a: ("eof", None, False)) as (port, rec):
            rc, _ = self._cli(["--url", f"http://127.0.0.1:{port}", "--token", "t", "--json", "current"])
        self.assertEqual((rc, len(rec)), (2, 2))

        closed_port = _unused_port()
        for kind, expected_rc in (("ok", 0), ("eof", 2)):
            fn = (lambda *a: ("ok", {"ok": True, "service": "droidhand"}, False)) if kind == "ok" else (lambda *a: ("eof", None, False))
            with _tcp_server(fn) as (live_port, rec):
                orig = cli.Client
                with patch.object(cli, "DEFAULT_URL", "http://127.0.0.1:18765"), \
                     patch.object(cli, "_URL_EXPLICIT", False), \
                     patch.object(cli, "discover_bridge_url", return_value=f"http://127.0.0.1:{live_port}"), \
                     patch.object(cli, "Client", side_effect=lambda u, t, to=30.0: orig(
                         f"http://127.0.0.1:{closed_port}" if u.endswith(":18765") else u, t, to
                     )):
                    rc, _ = self._cli(["--json", "health"])
            self.assertEqual((rc, len(rec)), (expected_rc, 1))

    # 5. MCP: received-without-response & half-stream
    def test_mcp_received_without_response_and_half_stream(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        with _tcp_server(lambda *a: ("eof", None, False)) as (port, rec):
            [p_fresh] = self._mcp(port, [{"name": "dh_act", "arguments": {"action": "tap", "x": 10, "y": 20}}])
        self.assertEqual(len(rec), 1)
        self._assert_unknown_write(p_fresh, "bridge_unreachable")

        seen_cids = []

        def warmed(m, p, cid, lidx, tidx):
            seen_cids.append((m, p.split("?")[0], cid))
            if p.startswith("/screen/tree"):
                return ("ok", {"ok": True, "package": "com.warm", "compact_text": '@e1 btn "ok" (1,1)\n'}, True)
            return ("eof", None, False)

        with _tcp_server(warmed) as (port, rec):
            [p_obs, p_tap] = self._mcp(port, [
                {"name": "dh_observe", "arguments": {"mode": "tree"}},
                {"name": "dh_act", "arguments": {"action": "tap", "x": 10, "y": 20}},
            ])
        self.assertEqual(p_obs["package"], "com.warm")
        self.assertEqual(sum(1 for _, p in rec if p == "/screen/tap"), 1)
        self.assertEqual(len({cid for _, _, cid in seen_cids}), 1, seen_cids)
        self._assert_unknown_write(p_tap, "bridge_unreachable")

        with _tcp_server(lambda *a: ("hang", 2.0, False)) as (port, rec):
            p_to = _node_bridge(
                f"const c = new BridgeClient({{ url: 'http://127.0.0.1:{port}', token: 't', defaultTimeoutMs: 200 }});"
                "const r = await c.json('/screen/tap', 'POST', { x: 1, y: 2 }, 200); c.close(); console.log(JSON.stringify(r));"
            )
        self.assertEqual(len(rec), 1)
        self._assert_unknown_write(p_to, "request_timeout")

        with _tcp_server(lambda *a: ("half", b'{"ok":true', False)) as (port, rec):
            [p_get, p_post] = self._mcp(port, [
                {"name": "dh_observe", "arguments": {"mode": "tree"}},
                {"name": "dh_act", "arguments": {"action": "tap", "x": 1, "y": 2}},
            ])
        self.assertEqual((sum(1 for _, p in rec if p.startswith("/screen/tree")), sum(1 for _, p in rec if p == "/screen/tap")), (1, 1))
        self.assertEqual((p_get["error"], p_get["retried"]), ("incomplete_response", False))
        self._assert_unknown_write(p_post, "incomplete_response")

    # 6. MCP: earlier-step-succeeded & read-only disconnect
    def test_mcp_earlier_step_succeeded_and_read_only_disconnect(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        def observe_drop_shot(m, p, *a):
            return ("ok", {"ok": True, "package": "com.demo", "compact_text": '@e1 btn "ok" (1,1)\n'}, True) if p.startswith("/screen/tree") else ("half", b"\xff\xd8\xff\xe0", False)

        with _tcp_server(observe_drop_shot) as (port, rec):
            [p_both] = self._mcp(port, [{"name": "dh_observe", "arguments": {"mode": "both"}}])
        self.assertEqual((sum(1 for _, p in rec if p.startswith("/screen/tree")), sum(1 for _, p in rec if p.startswith("/screen/shot"))), (1, 1))
        self.assertEqual(p_both["error"], "incomplete_response")

        with tempfile.TemporaryDirectory() as tmp:
            marker = Path(tmp) / "cli_spawned.txt"
            fake_cli = Path(tmp) / "fake_cli.py"
            fake_cli.write_text(f"open({str(marker)!r}, 'w').write('spawned')\n", encoding="utf-8")
            with _tcp_server(lambda *a: ("eof", None, False)) as (port, rec):
                [p_batch, p_vc] = self._mcp(port, [
                    {"name": "dh_batch", "arguments": {"steps": [{"op": "tap", "x": 1, "y": 2}]}},
                    {"name": "dh_manage", "arguments": {"op": "vscreen_create"}},
                ], extra_env={"DROIDHAND_CLI": str(fake_cli)})
            self.assertEqual((sum(1 for _, p in rec if p == "/screen/batch"), sum(1 for _, p in rec if p == "/vscreen/create")), (1, 1))
            self._assert_unknown_write(p_batch, "bridge_unreachable")
            self._assert_unknown_write(p_vc, "bridge_unreachable")
            self.assertFalse(marker.exists())

        def mcp_stale_once(m, p, cid, lidx, tidx):
            if tidx == 1:
                return ("ok", {"ok": True, "package": "com.warm", "compact_text": '@e1 btn "ok" (1,1)\n'}, True)
            if tidx == 2:
                return ("eof", None, False)
            return ("ok", {"ok": True, "package": "com.recovered", "compact_text": '@e1 btn "ok" (1,1)\n'}, False)

        with _tcp_server(mcp_stale_once) as (port, rec):
            [p_warm, p_tree] = self._mcp(port, [
                {"name": "dh_observe", "arguments": {"mode": "tree"}},
                {"name": "dh_observe", "arguments": {"mode": "tree"}},
            ])
        self.assertEqual(p_warm["package"], "com.warm")
        self.assertEqual((sum(1 for _, p in rec if p.startswith("/screen/tree")), p_tree["package"]), (3, "com.recovered"))

        with _tcp_server(lambda *a: ("eof", None, False)) as (port, rec):
            [p_drop2] = self._mcp(port, [{"name": "dh_observe", "arguments": {"mode": "tree"}}])
        self.assertEqual((len(rec), p_drop2["error"]), (2, "bridge_unreachable"))

        closed_port = _unused_port()
        for live_mode, expect_ok in (("ok", True), ("eof", False)):
            def disc_fn(m, p, *a, _mode=live_mode):
                if p == "/health":
                    return ("ok", {"ok": True, "service": "droidhand"}, False)
                return ("ok", {"ok": True, "package": "com.disc"}, False) if _mode == "ok" else ("eof", None, False)

            with _tcp_server(disc_fn) as (live_port, rec_live):
                p_disc = _node_bridge(
                    f"const c = new BridgeClient({{ token: 't', discoveryPorts: [{closed_port}, {live_port}] }});"
                    f"c.explicitUrl = false; c.endpoint = {{ baseUrl: 'http://127.0.0.1:{closed_port}', host: '127.0.0.1', port: {closed_port} }};"
                    "const r = await c.json('/screen/current', 'GET'); c.close(); console.log(JSON.stringify(r));"
                )
            self.assertEqual((p_disc["ok"], sum(1 for _, p in rec_live if p == "/screen/current")), (expect_ok, 1))

    # 7. JVM CoreHttpTransport: all 4 required traces
    def test_jvm_core_http_transport_all_four_traces(self):
        with _tcp_server(lambda *a: ("eof", None, False)) as (port, rec):
            r = self._jvm("single", str(port), "POST", "/input", "1500")
        self.assertEqual((len(rec), r["outcomeUnknown"], r["failureCause"]), (1, True, "core_response_lost"))

        warmed = lambda m, p, *_: ("ok", {"ok": True}, True) if m == "GET" else ("eof", None, False)
        with _tcp_server(warmed) as (port, rec):
            r = self._jvm("pair", str(port), "GET", "/ping", "POST", "/input", "1500")
        self.assertEqual((sum(1 for m, p in rec if p == "/input"), r["second"]["outcomeUnknown"]), (1, True))

        with _tcp_server(lambda *a: ("hang", 2.0, False)) as (port, rec):
            r = self._jvm("single", str(port), "POST", "/input", "200")
        self.assertEqual((len(rec), r["outcomeUnknown"], r["failureCause"]), (1, True, "core_timeout"))

        with _tcp_server(lambda *a: ("half", b'{"ok":true', False)) as (port, rec):
            rg = self._jvm("single", str(port), "GET", "/status", "1500")
        self.assertEqual((len(rec), rg["incompleteRead"]), (1, True))

        with _tcp_server(lambda *a: ("half", b'{"ok":true', False)) as (port, rec):
            rp = self._jvm("single", str(port), "POST", "/input", "1500")
        self.assertEqual((len(rec), rp["outcomeUnknown"], rp["failureCause"]), (1, True, "incomplete_response"))

        with _tcp_server(lambda *a: ("half", b"\xff\xd8\xff\xe0", False)) as (port, rec):
            rs = self._jvm("stream", str(port), "/snapshot", "1500")
        self.assertEqual((len(rec), rs["threwIOException"]), (1, True))

        step2_eof = lambda m, p, *_: ("ok", {"ok": True}, True) if p == "/input" else ("eof", None, False)
        with _tcp_server(step2_eof) as (port, rec):
            r = self._jvm("pair", str(port), "POST", "/input", "POST", "/launch", "1500")
        self.assertEqual((sum(1 for _, p in rec if p == "/input"), sum(1 for _, p in rec if p == "/launch")), (1, 1))
        self.assertEqual((r["first"]["code"], r["second"]["outcomeUnknown"]), (200, True))

        stale = lambda m, p, cid, lidx, tidx: ("ok", {"ok": True}, True) if tidx == 1 else (("eof", None, False) if tidx == 2 else ("ok", {"ok": True}, False))
        with _tcp_server(stale) as (port, rec):
            r = self._jvm("pair", str(port), "GET", "/ping", "GET", "/status", "1500")
        self.assertEqual((sum(1 for _, p in rec if p == "/status"), r["second"]["code"]), (2, 200))

        drop2 = lambda m, p, cid, lidx, tidx: ("ok", {"ok": True}, True) if tidx == 1 else ("eof", None, False)
        with _tcp_server(drop2) as (port, rec):
            r = self._jvm("pair", str(port), "GET", "/ping", "GET", "/status", "1500")
        self.assertEqual((sum(1 for _, p in rec if p == "/status"), r["second"]["isNull"]), (2, True))

        self.assertTrue(self._jvm("single", str(_unused_port()), "POST", "/input", "1000")["isNull"])


_JVM_PROBE_JAVA = r"""package com.local.droidhand;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;

public final class CoreHttpTransportProbe {
    private static String toJson(CoreHttpTransport.Response r) {
        if (r == null) return "{\"isNull\":true}";
        return "{\"isNull\":false,\"code\":" + r.code + ",\"outcomeUnknown\":" + r.outcomeUnknown
                + ",\"incompleteRead\":" + r.incompleteRead + ",\"failureCause\":\"" + r.failureCause + "\"}";
    }
    public static void main(String[] args) throws Exception {
        CoreHttpTransport.closeAllPooledConnections();
        String mode = args[0];
        if ("parity".equals(mode)) {
            StringBuilder sb = new StringBuilder("{\"results\":[");
            for (int i = 1; i < args.length; i++) {
                if (i > 1) sb.append(',');
                int sep = args[i].indexOf(':');
                String m = args[i].substring(0, sep), p = args[i].substring(sep + 1);
                sb.append('[').append(CoreHttpTransport.isReadOnly(m, p)).append(',')
                  .append(CoreHttpTransport.isReadOnly(m, p + "?display_id=5")).append(']');
            }
            System.out.println(sb.append("]}").toString());
        } else if ("single".equals(mode)) {
            byte[] body = "POST".equals(args[2]) ? "{}".getBytes(StandardCharsets.UTF_8) : null;
            System.out.println(toJson(CoreHttpTransport.execute(
                    Integer.parseInt(args[1]), "tok-1234567890123456", args[2], args[3], null, body, null, Integer.parseInt(args[4]))));
        } else if ("pair".equals(mode)) {
            int port = Integer.parseInt(args[1]), timeout = Integer.parseInt(args[6]);
            byte[] b1 = "POST".equals(args[2]) ? "{}".getBytes(StandardCharsets.UTF_8) : null;
            byte[] b2 = "POST".equals(args[4]) ? "{}".getBytes(StandardCharsets.UTF_8) : null;
            CoreHttpTransport.Response r1 = CoreHttpTransport.execute(port, "tok-1234567890123456", args[2], args[3], null, b1, null, timeout);
            CoreHttpTransport.Response r2 = CoreHttpTransport.execute(port, "tok-1234567890123456", args[4], args[5], null, b2, null, timeout);
            System.out.println("{\"first\":" + toJson(r1) + ",\"second\":" + toJson(r2) + "}");
        } else if ("stream".equals(mode)) {
            final ByteArrayOutputStream sink = new ByteArrayOutputStream();
            boolean threw = false;
            try {
                CoreHttpTransport.execute(Integer.parseInt(args[1]), "tok-1234567890123456", "GET", args[2], null, null,
                        new CoreHttpTransport.StreamConsumer() {
                            @Override public OutputStream onHeaders(int c, String ct, long l, Map<String, String> h) { return sink; }
                        }, Integer.parseInt(args[3]));
            } catch (IOException ioe) { threw = true; }
            System.out.println("{\"threwIOException\":" + threw + ",\"streamedBytes\":" + sink.size() + "}");
        }
    }
}
"""

if __name__ == "__main__":
    unittest.main()
