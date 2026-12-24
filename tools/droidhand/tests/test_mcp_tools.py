# SPDX-License-Identifier: Apache-2.0
"""Unit tests for unified MCP tool descriptors, aliases, error isolation, and kill-switch bypass (R-144)."""

from __future__ import annotations

import base64
from http.server import BaseHTTPRequestHandler
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import threading
import unittest

try:
    import support
except ImportError:
    from tests import support

ROOT = support.ROOT
MCP_DIR = ROOT / "mcp"
TOOLS_MJS = MCP_DIR / "tools.mjs"
HANDLERS_MJS = MCP_DIR / "handlers.mjs"


def _run_node_module(js_body: str, timeout: float = 15.0) -> dict:
    proc = subprocess.run(
        ["node", "--input-type=module", "-e", js_body],
        capture_output=True,
        text=True,
        timeout=timeout,
        check=False,
    )
    if proc.returncode != 0:
        raise AssertionError(f"node failed ({proc.returncode}): {proc.stderr}\n{proc.stdout}")
    return json.loads(proc.stdout.strip().splitlines()[-1])


class McpToolsUnifiedDescriptorTests(unittest.TestCase):
    def test_single_source_descriptor_table_list_call_queue_and_no_reverse_imports(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        # 1. No reverse imports from mcp/*.mjs back to droidhand-mcp.mjs
        mjs_files = sorted(MCP_DIR.glob("*.mjs"))
        self.assertGreaterEqual(len(mjs_files), 3)
        for mjs in mjs_files:
            src = mjs.read_text(encoding="utf-8")
            self.assertIsNone(
                re.search(r"""from\s+['"][^'"]*droidhand-mcp\.mjs['"]""", src),
                f"{mjs.name} must not import droidhand-mcp.mjs",
            )

        # 2. Direct module contract checks: 4 tools, derived enums, queue policy, drift detection
        probe = _run_node_module(
            f"import {{ TOOL_DESCRIPTORS, ACT_ACTION_SPECS, ACT_ACTIONS, ACT_FORWARD_KEYS, BATCH_STEP_OPS, "
            f"MANAGE_OP_SPECS, MANAGE_OPS, listMcpTools, isQueuedRpcMessage, createToolDispatcher }} from {str(TOOLS_MJS)!r};\n"
            f"import {{ validateManageOpHandlers }} from {str(HANDLERS_MJS)!r};\n"
            "const listed = listMcpTools();\n"
            "const byName = Object.fromEntries(listed.map((t) => [t.name, t]));\n"
            "let missingToolErr = null;\n"
            "try { createToolDispatcher({ dh_observe: () => {}, dh_act: () => {}, dh_batch: () => {} }); } catch (e) { missingToolErr = e.message; }\n"
            "let extraToolErr = null;\n"
            "try { createToolDispatcher({ dh_observe: () => {}, dh_act: () => {}, dh_batch: () => {}, dh_manage: () => {}, dh_extra: () => {} }); } catch (e) { extraToolErr = e.message; }\n"
            "let missingOpErr = null;\n"
            "try { validateManageOpHandlers({ health: () => {} }); } catch (e) { missingOpErr = e.message; }\n"
            "let extraOpErr = null;\n"
            "const fullOps = Object.fromEntries(MANAGE_OPS.map((k) => [k, () => {}]));\n"
            "fullOps.rogue_op = () => {};\n"
            "try { validateManageOpHandlers(fullOps); } catch (e) { extraOpErr = e.message; }\n"
            "const queueMap = {\n"
            "  dh_observe: isQueuedRpcMessage({ method: 'tools/call', params: { name: 'dh_observe', arguments: {} } }),\n"
            "  dh_act: isQueuedRpcMessage({ method: 'tools/call', params: { name: 'dh_act', arguments: { action: 'tap' } } }),\n"
            "  dh_batch: isQueuedRpcMessage({ method: 'tools/call', params: { name: 'dh_batch', arguments: { steps: [] } } }),\n"
            "  unknown_tool: isQueuedRpcMessage({ method: 'tools/call', params: { name: 'dh_nope', arguments: {} } }),\n"
            "  manage_ops: Object.fromEntries(MANAGE_OPS.map((op) => [op, isQueuedRpcMessage({ method: 'tools/call', params: { name: 'dh_manage', arguments: { op } } })])),\n"
            "};\n"
            "console.log(JSON.stringify({\n"
            "  names: listed.map((t) => t.name),\n"
            "  actEnum: byName.dh_act.inputSchema.properties.action.enum,\n"
            "  actSpecKeys: Object.keys(ACT_ACTION_SPECS),\n"
            "  actForwardHasBlind: ACT_FORWARD_KEYS.includes('blind'),\n"
            "  actForwardHasQuery: ACT_FORWARD_KEYS.includes('query'),\n"
            "  batchEnum: byName.dh_batch.inputSchema.properties.steps.items.properties.op.enum,\n"
            "  batchOps: BATCH_STEP_OPS,\n"
            "  manageEnum: byName.dh_manage.inputSchema.properties.op.enum,\n"
            "  manageSpecKeys: Object.keys(MANAGE_OP_SPECS),\n"
            "  missingToolErr, extraToolErr, missingOpErr, extraOpErr, queueMap,\n"
            "}));\n"
        )

        self.assertEqual(probe["names"], ["dh_observe", "dh_act", "dh_batch", "dh_manage"])
        self.assertEqual(probe["actEnum"], probe["actSpecKeys"])
        self.assertEqual(len(probe["actEnum"]), 13)
        self.assertFalse(probe["actForwardHasBlind"])
        self.assertTrue(probe["actForwardHasQuery"])
        self.assertEqual(probe["batchEnum"], probe["batchOps"])
        self.assertNotEqual(set(probe["actEnum"]), set(probe["batchEnum"]))
        self.assertEqual(probe["manageEnum"], probe["manageSpecKeys"])
        self.assertEqual(len(probe["manageEnum"]), 13)

        # Drift prevention: missing or stray handlers fail loudly at assembly time
        self.assertIn("Missing MCP tool handler for dh_manage", probe["missingToolErr"])
        self.assertIn("Unexpected unregistered MCP tool handler: dh_extra", probe["extraToolErr"])
        self.assertIn("Missing dh_manage handler for op:", probe["missingOpErr"])
        self.assertIn("Unexpected unregistered dh_manage op handler: rogue_op", probe["extraOpErr"])

        # Queue classification derived from descriptor table
        qm = probe["queueMap"]
        self.assertTrue(qm["dh_observe"])
        self.assertTrue(qm["dh_act"])
        self.assertTrue(qm["dh_batch"])
        self.assertFalse(qm["unknown_tool"])
        expected_serial_manage = {
            "vscreen_create", "vscreen_clear", "vscreen_destroy", "notifications_reply", "memory_record",
        }
        for op, queued in qm["manage_ops"].items():
            self.assertEqual(queued, op in expected_serial_manage, op)
        self.assertFalse(qm["manage_ops"]["kill_switch"])

        # 3. Verify stdio tools/list matches listMcpTools() exactly
        with tempfile.TemporaryDirectory() as tmp:
            env = support.make_isolated_mcp_env(tmp, None, token="", include_config=False)
            proc, resps = support.run_mcp_rpc([
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
            ], env, timeout=10)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            stdio_tools = resps[2]["result"]["tools"]
            self.assertEqual([t["name"] for t in stdio_tools], ["dh_observe", "dh_act", "dh_batch", "dh_manage"])

    def test_parameter_aliases_and_image_text_separation_over_stdio(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        recorded = []
        sample_b64 = base64.b64encode(b"\xff\xd8\xff\xe0MOCKJPEG\xff\xd9").decode("ascii")

        class AliasBridgeHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
                recorded.append((self.path, body))
                payload = {"ok": True, "path": self.path, "echo": body}
                if self.path == "/screen/tap":
                    payload["observation"] = {
                        "package": "com.example.alias",
                        "compact_text": '@e1 btn "Go" (500,500)\n',
                        "image": {"mime": "image/jpeg", "base64": sample_b64},
                    }
                raw = json.dumps(payload).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        with tempfile.TemporaryDirectory() as tmp, support.loopback_http_server(AliasBridgeHandler, keep_alive=True) as srv:
            env = support.make_isolated_mcp_env(tmp, srv.server_port, token="alias-tok")
            reqs = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                    "name": "dh_act",
                    "arguments": {"action": "input", "blind": False, "ref": "@e1", "text": "hello"},
                }},
                {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {
                    "name": "dh_act",
                    "arguments": {"action": "input", "blind": True, "x": 100, "y": 200, "text": "world"},
                }},
                {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {
                    "name": "dh_act",
                    "arguments": {"action": "launch", "query": "Settings"},
                }},
                {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {
                    "name": "dh_batch",
                    "arguments": {"steps": [{"action": "tap", "ref": "@e2", "anchor": "left"}], "norm": True},
                }},
                {"jsonrpc": "2.0", "id": 6, "method": "tools/call", "params": {
                    "name": "dh_act",
                    "arguments": {"action": "tap", "ref": "@e1", "anchor": "a11y"},
                }},
            ]
            proc, resps = support.run_mcp_rpc(reqs, env, timeout=15)
            self.assertEqual(proc.returncode, 0, proc.stderr)

        for rid in (2, 3, 4, 5, 6):
            self.assertFalse(resps[rid]["result"]["isError"], resps[rid])

        self.assertEqual([p for p, _ in recorded], [
            "/screen/input", "/screen/blind_input", "/app/launch", "/screen/batch", "/screen/tap",
        ])
        # blind is consumed for routing and never forwarded in body
        self.assertNotIn("blind", recorded[0][1])
        self.assertNotIn("blind", recorded[1][1])
        # launch query -> name alias
        self.assertEqual(recorded[2][1]["query"], "Settings")
        self.assertEqual(recorded[2][1]["name"], "Settings")
        # batch action -> op alias
        self.assertEqual(recorded[3][1]["steps"][0]["op"], "tap")
        self.assertEqual(recorded[3][1]["steps"][0]["anchor"], "left")
        # image separated from text block
        tap_content = resps[6]["result"]["content"]
        self.assertEqual(len(tap_content), 2)
        self.assertEqual(tap_content[0]["type"], "text")
        self.assertNotIn(sample_b64, tap_content[0]["text"])
        self.assertEqual(tap_content[1], {"type": "image", "data": sample_b64, "mimeType": "image/jpeg"})

    def test_error_isolation_stdio_and_throwing_handler(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        # 1. Throwing handler inside createToolDispatcher is isolated and does not poison next calls
        unit = _run_node_module(
            f"import {{ createToolDispatcher }} from {str(TOOLS_MJS)!r};\n"
            "let calls = 0;\n"
            "const d = createToolDispatcher({\n"
            "  dh_observe: async () => { calls++; throw new Error('boom_observe'); },\n"
            "  dh_act: async () => { calls++; return { content: [{ type: 'text', text: JSON.stringify({ ok: true }) }], isError: false }; },\n"
            "  dh_batch: async () => ({ content: [{ type: 'text', text: '{}' }], isError: false }),\n"
            "  dh_manage: async () => ({ content: [{ type: 'text', text: '{}' }], isError: false }),\n"
            "});\n"
            "const r1 = await d.callTool('dh_observe', {});\n"
            "const r2 = await d.callTool('dh_act', { action: 'tap' });\n"
            "const r3 = await d.callTool('no_such_tool', {});\n"
            "console.log(JSON.stringify({ calls, r1, r2, r3 }));\n"
        )
        self.assertEqual(unit["calls"], 2)
        self.assertTrue(unit["r1"]["isError"])
        self.assertEqual(json.loads(unit["r1"]["content"][0]["text"])["error"], "tool_execution_error")
        self.assertIn("boom_observe", unit["r1"]["content"][0]["text"])
        self.assertFalse(unit["r2"]["isError"])
        self.assertTrue(unit["r3"]["isError"])
        self.assertEqual(json.loads(unit["r3"]["content"][0]["text"])["error"], "unknown_tool")

        # 2. Malformed JSON, unknown method/tool/action/op over stdio never crash server or block follow-up health
        class OkHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                raw = json.dumps({"ok": True, "service": "droidhand"}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        with tempfile.TemporaryDirectory() as tmp, support.loopback_http_server(OkHandler) as srv:
            env = support.make_isolated_mcp_env(tmp, srv.server_port, token="iso-tok")
            lines = [
                "{broken json",
                json.dumps({"jsonrpc": "2.0", "id": 1, "method": "no/such/method"}),
                json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"bad": True}}),
                json.dumps({"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "dh_unknown", "arguments": {}}}),
                json.dumps({"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {"name": "dh_act", "arguments": {"action": "teleport"}}}),
                json.dumps({"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": "dh_manage", "arguments": {"op": "nuke_all"}}}),
                json.dumps({"jsonrpc": "2.0", "id": 6, "method": "tools/call", "params": {"name": "dh_observe", "arguments": {"mode": "crop"}}}),
                json.dumps({"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": "dh_batch", "arguments": {"steps": []}}}),
                json.dumps({"jsonrpc": "2.0", "id": 8, "method": "tools/call", "params": {"name": "dh_manage", "arguments": {"op": "health"}}}),
            ]
            proc = subprocess.run(
                ["node", str(support.MCP_SCRIPT)],
                input="\n".join(lines) + "\n",
                env=env,
                capture_output=True,
                text=True,
                timeout=15,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            parsed = [json.loads(l) for l in proc.stdout.splitlines() if l.strip()]
            by_id = {m["id"]: m for m in parsed if m.get("id") is not None}
            parse_errs = [m for m in parsed if m.get("id") is None and m.get("error", {}).get("code") == -32700]
            self.assertEqual(len(parse_errs), 1)
            self.assertEqual(by_id[1]["error"]["code"], -32601)
            self.assertEqual(by_id[2]["error"]["code"], -32602)
            self.assertEqual(json.loads(by_id[3]["result"]["content"][0]["text"])["error"], "unknown_tool")
            self.assertEqual(json.loads(by_id[4]["result"]["content"][0]["text"])["error"], "unknown_action")
            self.assertEqual(json.loads(by_id[5]["result"]["content"][0]["text"])["error"], "unknown_op")
            self.assertEqual(json.loads(by_id[6]["result"]["content"][0]["text"])["error"], "missing_crop")
            self.assertEqual(json.loads(by_id[7]["result"]["content"][0]["text"])["error"], "missing_steps")
            self.assertFalse(by_id[8]["result"]["isError"])
            self.assertTrue(json.loads(by_id[8]["result"]["content"][0]["text"])["ok"])

    def test_serial_queue_and_kill_switch_bypass_during_long_task(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        kill_seen = threading.Event()
        health_seen = threading.Event()
        wait_started = threading.Event()
        order = []
        lock = threading.Lock()

        class ConcurrencyBridgeHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def _send(self, obj):
                raw = json.dumps(obj).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_GET(self):
                if self.path == "/health":
                    with lock:
                        order.append("health")
                    health_seen.set()
                    self._send({"ok": True, "service": "droidhand"})
                    return
                self._send({"ok": False, "error": "not_found"})

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
                if self.path == "/screen/wait":
                    wait_started.set()
                    got_ks = kill_seen.wait(timeout=4.0)
                    got_h = health_seen.wait(timeout=4.0)
                    with lock:
                        order.append("wait_done")
                    self._send({"ok": True, "got_ks": got_ks, "got_health": got_h})
                    return
                if self.path == "/kill_switch":
                    with lock:
                        order.append("kill_switch")
                    kill_seen.set()
                    self._send({"ok": True, "active": bool(body.get("active"))})
                    return
                if self.path == "/screen/tap":
                    with lock:
                        order.append("tap")
                    self._send({"ok": True, "tapped": True})
                    return
                self._send({"ok": False, "error": "not_found"})

        with tempfile.TemporaryDirectory() as tmp, \
             support.loopback_http_server(ConcurrencyBridgeHandler, threaded=True, keep_alive=True) as srv:
            env = support.make_isolated_mcp_env(tmp, srv.server_port, token="queue-tok")
            reqs = [
                {"jsonrpc": "2.0", "id": 10, "method": "tools/call", "params": {
                    "name": "dh_act", "arguments": {"action": "wait", "text": "Loading", "timeout_ms": 4000},
                }},
                {"jsonrpc": "2.0", "id": 11, "method": "tools/call", "params": {
                    "name": "dh_act", "arguments": {"action": "tap", "x": 100, "y": 200},
                }},
                {"jsonrpc": "2.0", "id": 12, "method": "tools/call", "params": {
                    "name": "dh_manage", "arguments": {"op": "kill_switch", "active": True},
                }},
                {"jsonrpc": "2.0", "id": 13, "method": "tools/call", "params": {
                    "name": "dh_manage", "arguments": {"op": "health"},
                }},
            ]
            proc, resps = support.run_mcp_rpc(reqs, env, timeout=15)
            self.assertEqual(proc.returncode, 0, proc.stderr)

        self.assertTrue(wait_started.is_set())
        # Both kill_switch & health bypassed the blocked wait; tap stayed serialized AFTER wait_done!
        self.assertEqual(set(order[:2]), {"kill_switch", "health"})
        self.assertEqual(order[2:], ["wait_done", "tap"])
        self.assertEqual(json.loads(resps[10]["result"]["content"][0]["text"])["got_ks"], True)
        self.assertEqual(json.loads(resps[10]["result"]["content"][0]["text"])["got_health"], True)
        self.assertEqual(json.loads(resps[11]["result"]["content"][0]["text"])["tapped"], True)
        self.assertEqual(json.loads(resps[12]["result"]["content"][0]["text"])["active"], True)
        self.assertEqual(json.loads(resps[13]["result"]["content"][0]["text"])["service"], "droidhand")


if __name__ == "__main__":
    unittest.main()
