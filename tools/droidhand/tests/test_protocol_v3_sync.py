# SPDX-License-Identifier: Apache-2.0
"""Single-source Protocol v3 sync verifier & read-only reference tests (R-149)."""

from __future__ import annotations

import copy
import importlib.util
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SYNC_SCRIPT = ROOT / "toolchain" / "protocol_v3_sync.py"
SEC_SCRIPT = ROOT / "toolchain" / "protocol_v3_security.py"
PROBE_SCRIPT = ROOT / "toolchain" / "mcp_protocol_probe.mjs"

SPEC = importlib.util.spec_from_file_location("protocol_v3_sync", SYNC_SCRIPT)
sync = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(sync)


def _run_sync_cli(*extra_args: str) -> subprocess.CompletedProcess:
    return subprocess.run(
        [sys.executable, "-B", str(SYNC_SCRIPT), *extra_args],
        capture_output=True,
        text=True,
        timeout=30,
        check=False,
    )


def _copy_static_tree(dst: Path) -> None:
    """Copy only the files needed for static Java/build/contract/doc verification into an isolated tempdir."""
    rel_files = [
        "tests/contracts/protocol-v3.json",
        "PROTOCOL-V3.md",
        "app/build.gradle",
        "build-apk.sh",
        "mcp/privacy.mjs",
        "droidhand_lib/client.py",
        "app_memory.py",
    ]
    java_dir = ROOT / sync.JAVA_PKG_REL
    for jf in sorted(java_dir.glob("*.java")):
        rel_files.append(str(jf.relative_to(ROOT)))
    for rel in rel_files:
        src = ROOT / rel
        target = dst / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, target)


class ProtocolV3SyncTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.contract = sync.load_contract(ROOT)
        cls.java_snap = sync.extract_java_snapshot(ROOT)
        cls.cli_snap = sync.probe_cli_fake_requests(ROOT)
        cls.mcp_snap = sync.probe_mcp_list_and_call(ROOT)

    def _fresh_snaps(self):
        return (
            copy.deepcopy(self.contract),
            copy.deepcopy(self.java_snap),
            copy.deepcopy(self.cli_snap),
            copy.deepcopy(self.mcp_snap),
        )

    def test_real_tree_three_way_sync_and_cli_exit_zero(self):
        report = sync.run_full_check(ROOT)
        self.assertTrue(report["ok"], report["diffs"])
        self.assertEqual(report["diffs"], [])
        self.assertEqual(report["counts"]["bridge_routes"], 38)
        self.assertEqual(report["counts"]["bridge_pairs"], 40)
        self.assertEqual(report["counts"]["core_routes"], 18)
        self.assertEqual(report["counts"]["core_pairs"], 19)
        self.assertEqual(report["counts"]["cli_routes_verified"], 34)
        self.assertEqual(report["counts"]["mcp_routes_verified"], 29)
        self.assertTrue(report["doc"]["ok"])

        proc = _run_sync_cli("--check", "--json")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        cli_report = json.loads(proc.stdout)
        self.assertTrue(cli_report["ok"], cli_report["diffs"])
        self.assertEqual(cli_report["diffs"], [])

    def test_readonly_doc_version_matrix_and_no_out_of_repo_skill_access(self):
        doc_text = (ROOT / "PROTOCOL-V3.md").read_text(encoding="utf-8")
        self.assertEqual(doc_text, sync.render_protocol_doc(self.contract))
        for required_snippet in (
            "AUTO-GENERATED READ-ONLY REFERENCE",
            "APK 默认包版本", "`1.3.3` (`versionCode 11`)",
            "本地 HTTP 桥服务", "`1.3.3`",
            "MCP 服务", "MCP `2024-11-05`",
            "通信协议", "`v3` (`protocol: 3`)",
            "握手、能力协商与即时撤销策略",
            "三端受保护包与宿主包单一真源",
            "仓外技能交接说明", "严禁读写仓外文件",
        ):
            self.assertIn(required_snippet, doc_text)

        # Toolchain must never hardcode or touch external plugin/user skill directories.
        for script_path in (SYNC_SCRIPT, SEC_SCRIPT, PROBE_SCRIPT):
            src = script_path.read_text(encoding="utf-8")
            self.assertNotIn(".gemini", src)
            self.assertNotIn("plugins/droidhand", src)

    def test_negative_route_and_method_mutations_fail_loudly(self):
        # 1. Bridge missing route, extra route, wrong method, duplicate registration, public exception drift
        contract, jsnap, csnap, msnap = self._fresh_snaps()
        jsnap["bridge_routes"].pop("/apps")
        jsnap["bridge_routes"]["/backdoor"] = ["POST"]
        jsnap["bridge_routes"]["/screen/wait"] = ["GET"]
        jsnap["bridge_duplicates"] = ["/health"]
        jsnap["bridge_public"] = ["/health", "/apps"]
        rep = sync.verify_three_way_sync(contract, jsnap, csnap, msnap)
        self.assertFalse(rep["ok"])
        kinds = {(d["area"], d["kind"]) for d in rep["diffs"]}
        self.assertIn(("java.bridge", "missing_route"), kinds)
        self.assertIn(("java.bridge", "extra_route"), kinds)
        self.assertIn(("java.bridge", "method_mismatch"), kinds)
        self.assertIn(("java.bridge", "duplicate_route"), kinds)
        self.assertIn(("java.bridge", "public_exception_mismatch"), kinds)

        # 2. Core missing dispatch, wrong method, broken public ping
        contract, jsnap, csnap, msnap = self._fresh_snaps()
        jsnap["core_routes"]["/clipboard"] = ["POST"]
        jsnap["core_dispatch"].remove("/slot/idle")
        jsnap["core_public_ping"] = False
        rep = sync.verify_three_way_sync(contract, jsnap, csnap, msnap)
        self.assertFalse(rep["ok"])
        kinds = {(d["area"], d["kind"]) for d in rep["diffs"]}
        self.assertIn(("java.core.requiredMethod", "method_mismatch"), kinds)
        self.assertIn(("java.core.dispatch", "dispatch_mismatch"), kinds)
        self.assertIn(("java.core", "public_exception_mismatch"), kinds)

        # 3. CLI & MCP undeclared route, wrong method, unexercised declared route
        contract, jsnap, csnap, msnap = self._fresh_snaps()
        csnap["routes"]["/screen/tap"] = ["GET"]
        csnap["routes"]["/secret/cli"] = ["POST"]
        csnap["routes"].pop("/apps")
        msnap["called_routes"]["/screen/batch"] = ["GET"]
        msnap["called_routes"]["/secret/mcp"] = ["GET"]
        msnap["called_routes"].pop("/health")
        rep = sync.verify_three_way_sync(contract, jsnap, csnap, msnap)
        self.assertFalse(rep["ok"])
        kinds = {(d["area"], d["kind"]) for d in rep["diffs"]}
        for expected in (
            ("cli.requests", "method_mismatch"),
            ("cli.requests", "undeclared_route"),
            ("cli.requests", "unexercised_client_route"),
            ("mcp.call", "method_mismatch"),
            ("mcp.call", "undeclared_route"),
            ("mcp.call", "unexercised_client_route"),
        ):
            self.assertIn(expected, kinds)

    def test_negative_batch_limits_and_ops_drift_fail_loudly(self):
        contract, jsnap, csnap, msnap = self._fresh_snaps()
        jsnap["batch_max_steps"] = 20
        jsnap["batch_min_steps"] = 0
        jsnap["batch_ops"] = [op for op in jsnap["batch_ops"] if op != "assert"]
        msnap["batch_ops"] = [*msnap["batch_ops"], "bogus_op"]
        rep = sync.verify_three_way_sync(contract, jsnap, csnap, msnap)
        self.assertFalse(rep["ok"])
        kinds = {(d["area"], d["kind"]) for d in rep["diffs"]}
        self.assertIn(("java.batch", "max_steps_mismatch"), kinds)
        self.assertIn(("java.batch", "min_steps_mismatch"), kinds)
        self.assertIn(("java.batch", "batch_ops_mismatch"), kinds)
        self.assertIn(("mcp.list.batch_ops", "schema_mismatch"), kinds)

    def test_negative_wrong_or_missing_http_status_codes_fail_loudly(self):
        contract, jsnap, csnap, msnap = self._fresh_snaps()
        jsnap["bridge_statuses"]["confirmation_required"] = 400
        jsnap["bridge_statuses"].pop("kill_switch_active")
        jsnap["core_statuses"]["slot_limit_reached"] = 500
        jsnap["core_statuses"].pop("server_busy")
        rep = sync.verify_three_way_sync(contract, jsnap, csnap, msnap)
        self.assertFalse(rep["ok"])
        status_errs = {(d["area"], d["error"]) for d in rep["diffs"] if d["kind"] == "status_mismatch"}
        self.assertEqual(
            status_errs,
            {
                ("java.bridge.status", "confirmation_required"),
                ("java.bridge.status", "kill_switch_active"),
                ("java.core.status", "slot_limit_reached"),
                ("java.core.status", "server_busy"),
            },
        )

    def test_negative_alias_inconsistencies_fail_loudly(self):
        contract, jsnap, csnap, msnap = self._fresh_snaps()
        jsnap["batch_accepts_action_alias"] = False
        csnap["launch_sends_name"] = False
        csnap["batch_action_alias_to_op"] = False
        msnap["batch_has_action_prop"] = False
        msnap["batch_action_alias_to_op"] = False
        msnap["launch_query_alias_to_name"] = False
        msnap["input_blind_alias_routed"] = False
        rep = sync.verify_three_way_sync(contract, jsnap, csnap, msnap)
        self.assertFalse(rep["ok"])
        aliases = {(d["area"], d["alias"]) for d in rep["diffs"] if d["kind"] == "alias_mismatch"}
        self.assertEqual(
            aliases,
            {
                ("java.batch", "action->op"),
                ("cli.aliases", "launch query->name"),
                ("cli.aliases", "batch action->op"),
                ("mcp.aliases", "dh_batch action->op"),
                ("mcp.aliases", "dh_act launch query->name"),
                ("mcp.aliases", "dh_act input(blind=true)->/screen/blind_input"),
            },
        )

    def test_negative_version_matrix_safety_and_runtime_json_guard_fail_loudly(self):
        contract, jsnap, csnap, msnap = self._fresh_snaps()
        jsnap["gradle_version_name"] = "1.3.0"
        jsnap["script_version_code"] = 99
        jsnap["bridge_version"] = "1.3.1"
        jsnap["protocol_version"] = 2
        msnap["server_version"] = "1.2.9"
        msnap["mcp_protocol"] = "2024-01-01"
        jsnap["confirm_ttl_ms"] = 60000
        jsnap["dry_run_preview_only"] = False
        jsnap["java_loads_contract_json"] = ["HttpServer.java"]
        rep = sync.verify_three_way_sync(contract, jsnap, csnap, msnap)
        self.assertFalse(rep["ok"])
        kinds = {(d["area"], d["kind"]) for d in rep["diffs"]}
        for expected in (
            ("versions.apk.gradle", "version_mismatch"),
            ("versions.apk.build-apk.sh", "version_mismatch"),
            ("versions.bridge_service", "version_mismatch"),
            ("versions.protocol", "version_mismatch"),
            ("versions.mcp_server", "version_mismatch"),
            ("versions.mcp_protocol", "version_mismatch"),
            ("java.safety", "confirm_ttl_mismatch"),
            ("java.safety", "dry_run_preview_violation"),
            ("java.runtime", "runtime_loads_contract_json"),
        ):
            self.assertIn(expected, kinds)

    def test_negative_doc_drift_missing_and_runtime_json_load_in_isolated_tree(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "droidhand"
            _copy_static_tree(root)

            # 1. Missing read-only PROTOCOL-V3.md fails loudly
            doc_path = root / "PROTOCOL-V3.md"
            doc_path.unlink()
            proc = _run_sync_cli("--root", str(root), "--check-static", "--json")
            self.assertNotEqual(proc.returncode, 0)
            rep = json.loads(proc.stdout)
            self.assertIn(("doc.protocol_v3", "missing_doc"), {(d["area"], d["kind"]) for d in rep["diffs"]})

            # 2. --render-doc regenerates exact read-only doc and restores green check
            proc_render = _run_sync_cli("--root", str(root), "--render-doc")
            self.assertEqual(proc_render.returncode, 0, proc_render.stdout + proc_render.stderr)
            proc_ok = _run_sync_cli("--root", str(root), "--check-static", "--json")
            self.assertEqual(proc_ok.returncode, 0, proc_ok.stdout + proc_ok.stderr)
            self.assertTrue(json.loads(proc_ok.stdout)["ok"])

            # 3. Manual edit / drift in PROTOCOL-V3.md fails loudly
            doc_path.write_text(doc_path.read_text(encoding="utf-8") + "\n<!-- manual tamper -->\n", encoding="utf-8")
            proc_drift = _run_sync_cli("--root", str(root), "--check-static", "--json")
            self.assertNotEqual(proc_drift.returncode, 0)
            rep_drift = json.loads(proc_drift.stdout)
            self.assertIn(("doc.protocol_v3", "doc_drift"), {(d["area"], d["kind"]) for d in rep_drift["diffs"]})

            # 4. Loading protocol-v3.json in Java source (outside comments) fails loudly
            _run_sync_cli("--root", str(root), "--render-doc")
            http_java = root / sync.JAVA_PKG_REL / "HttpServer.java"
            bridge_ver = self.contract["versions"]["bridge_service"]["version"]
            http_java.write_text(
                http_java.read_text(encoding="utf-8").replace(
                    f'public static final String VERSION = "{bridge_ver}";',
                    f'public static final String VERSION = "{bridge_ver}";\n    private static final String BAD = "protocol-v3.json";',
                ),
                encoding="utf-8",
            )
            proc_rt = _run_sync_cli("--root", str(root), "--check-static", "--json")
            self.assertNotEqual(proc_rt.returncode, 0)
            rep_rt = json.loads(proc_rt.stdout)
            self.assertIn(("java.runtime", "runtime_loads_contract_json"), {(d["area"], d["kind"]) for d in rep_rt["diffs"]})

    def test_negative_security_blocklist_and_handshake_drift_fail_loudly(self):
        contract, jsnap, csnap, msnap = self._fresh_snaps()
        sec_snap = sync.extract_security_snapshot(ROOT)
        sec_snap["java"]["protected_packages"].remove("com.icbc")
        sec_snap["mcp"]["host_packages"].remove("ha.chi.codnexture")
        sec_snap["cli"]["owned_features"].append("rogue_unowned_feature")
        sec_snap["java"]["a11y_revokes_on_disconnect"] = False
        sec_snap["java"]["intent_marks_prefilled"] = False
        rep = sync.verify_three_way_sync(contract, jsnap, csnap, msnap, sec_snap)
        self.assertFalse(rep["ok"])
        kinds = {(d["area"], d["kind"]) for d in rep["diffs"]}
        for expected in (
            ("security.java", "protected_packages_mismatch"),
            ("security.mcp", "host_packages_mismatch"),
            ("handshake.cli", "owned_features_mismatch"),
            ("handshake.java", "missing_a11y_disconnect_revocation"),
            ("handshake.java", "missing_prefilled_outcome_marker"),
        ):
            self.assertIn(expected, kinds)


if __name__ == "__main__":
    unittest.main()
