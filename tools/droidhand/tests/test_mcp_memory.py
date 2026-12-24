# SPDX-License-Identifier: Apache-2.0
"""Unit tests for unified app_memory merge, shared sanitization parity, and fallback isolation (R-146)."""

from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest

try:
    import support
except ImportError:
    from tests import support

ROOT = support.ROOT
APP_MEMORY_PY = ROOT / "app_memory.py"
MEMORY_MJS = ROOT / "mcp" / "memory.mjs"
PRIVACY_MJS = ROOT / "mcp" / "privacy.mjs"
VECTORS_PATH = Path(__file__).resolve().parent / "fixtures" / "app_memory_sanitization_vectors.json"

MEM_SPEC = importlib.util.spec_from_file_location("app_memory_r146", APP_MEMORY_PY)
app_memory = importlib.util.module_from_spec(MEM_SPEC)
MEM_SPEC.loader.exec_module(app_memory)


def _run_node(js_body: str, timeout: float = 15.0) -> dict:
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


class AppMemoryUnifiedMergeTests(unittest.TestCase):
    def test_shared_sanitization_vectors_exact_parity_python_and_js(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        fixture = json.loads(VECTORS_PATH.read_text(encoding="utf-8"))
        vectors = fixture["vectors"]
        forbidden = fixture["forbidden_substrings"]
        self.assertGreaterEqual(len(vectors), 4)

        js_results = _run_node(
            f"import fs from 'node:fs';\n"
            f"import {{ sanitizeMemoryDoc }} from {str(PRIVACY_MJS)!r};\n"
            f"const fx = JSON.parse(fs.readFileSync({str(VECTORS_PATH)!r}, 'utf8'));\n"
            "const out = Object.fromEntries(fx.vectors.map((v) => [v.id, sanitizeMemoryDoc(v.input)]));\n"
            "console.log(JSON.stringify(out));\n"
        )

        for vec in vectors:
            vid = vec["id"]
            expected = vec["expected"]
            py_out = app_memory._sanitize_memory_doc(vec["input"])
            js_out = js_results[vid]
            with self.subTest(vector=vid):
                self.assertEqual(py_out, expected, f"Python mismatch on {vid}")
                self.assertEqual(js_out, expected, f"JS mismatch on {vid}")
                self.assertEqual(py_out, js_out, f"Python/JS parity drift on {vid}")
                serialized = json.dumps(py_out, ensure_ascii=False)
                for secret in forbidden:
                    self.assertNotIn(secret, serialized, f"Forbidden sample {secret!r} leaked in {vid}")

    def test_concurrent_merge_same_package_diff_fields_and_diff_packages(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        with tempfile.TemporaryDirectory() as tmp:
            mem_path = Path(tmp) / "app_memory.json"
            errors: list[BaseException] = []

            def run_mcp_record(pkg: str, payload_obj: dict | None = None, preset: str | None = None) -> None:
                try:
                    env = support.make_isolated_mcp_env(tmp, None, token="", include_config=False)
                    env["DROIDHAND_APP_MEMORY"] = str(mem_path)
                    args = {"op": "memory_record", "package": pkg}
                    if preset:
                        args["preset"] = preset
                    if payload_obj is not None:
                        args["text"] = json.dumps(payload_obj, ensure_ascii=False)
                    proc, resps = support.run_mcp_rpc([
                        {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {
                            "name": "dh_manage", "arguments": args,
                        }},
                    ], env, timeout=20)
                    if proc.returncode != 0:
                        raise AssertionError(f"mcp failed: {proc.stderr}")
                    res = resps[1]["result"]
                    if res["isError"]:
                        raise AssertionError(f"mcp returned error: {res}")
                except BaseException as exc:
                    errors.append(exc)

            def run_py_merge(pkg: str, delta: dict) -> None:
                try:
                    proc = subprocess.run(
                        [sys.executable, "-B", str(APP_MEMORY_PY), "merge"],
                        input=json.dumps({"target": str(mem_path), "pkg": pkg, "delta": delta}),
                        capture_output=True,
                        text=True,
                        timeout=20,
                        check=False,
                    )
                    if proc.returncode != 0:
                        raise AssertionError(f"py merge failed ({proc.returncode}): {proc.stdout} {proc.stderr}")
                    parsed = json.loads(proc.stdout)
                    if not parsed.get("ok"):
                        raise AssertionError(f"py merge not ok: {parsed}")
                except BaseException as exc:
                    errors.append(exc)

            # Concurrent writers targeting SAME package (distinct fields) + DISTINCT packages simultaneously
            threads = [
                threading.Thread(target=run_mcp_record, args=("com.example.shared", {"hints": ["mcp-hint-1"]}, "a11y_first")),
                threading.Thread(target=run_py_merge, args=("com.example.shared", {"version_code": 77, "skip_texts": ["跳过广告"]})),
                threading.Thread(target=run_mcp_record, args=("com.example.shared", {
                    "deeplinks": [{"label": "cart", "uri": "shared://cart"}, {"label": "bad", "uri": "file:///etc/passwd"}],
                    "recipes": {"task_a": {"version_code": 77, "steps": [{"op": "tap", "ref": "@e1"}]}},
                })),
                threading.Thread(target=run_py_merge, args=("com.example.shared", {
                    "hints": ["py-hint-2", "password=must_not_land"],
                    "recipes": {"task_b": {"version_code": 77, "steps": [{"action": "input", "ref": "@e2", "text": "secret_typed"}]}},
                })),
                threading.Thread(target=run_mcp_record, args=("com.example.pkg_mcp_1", {"hints": ["only-mcp-1"]})),
                threading.Thread(target=run_py_merge, args=("com.example.pkg_py_1", {"profile": "visual_first", "hints": ["only-py-1"]})),
                threading.Thread(target=run_mcp_record, args=("com.example.pkg_mcp_2", {"skip_texts": ["关闭"]})),
                threading.Thread(target=run_py_merge, args=("com.example.pkg_py_2", {"deeplinks": [{"label": "home", "uri": "py2://home"}]})),
            ]
            for t in threads:
                t.start()
            for t in threads:
                t.join()

            self.assertEqual(errors, [])
            self.assertEqual(mem_path.stat().st_mode & 0o777, 0o600)
            leftovers = [p for p in Path(tmp).iterdir() if p.name.startswith(".app_memory.")]
            self.assertEqual(leftovers, [])
            self.assertFalse(Path(f"{mem_path}.mjs.lock").exists())

            doc = app_memory.load_memory(path=str(mem_path))
            self.assertEqual(
                set(doc["apps"].keys()),
                {"com.example.shared", "com.example.pkg_mcp_1", "com.example.pkg_py_1", "com.example.pkg_mcp_2", "com.example.pkg_py_2"},
            )
            shared = doc["apps"]["com.example.shared"]
            self.assertEqual(shared["profile"], "a11y_first")
            self.assertEqual(shared["version_code"], 77)
            self.assertEqual(set(shared["hints"]), {"mcp-hint-1", "py-hint-2"})
            self.assertEqual(shared["skip_texts"], ["跳过广告"])
            self.assertEqual(shared["deeplinks"], [{"label": "cart", "uri": "shared://cart"}])
            self.assertEqual(set(shared["recipes"].keys()), {"task_a", "task_b"})
            self.assertEqual(shared["recipes"]["task_b"]["steps"], [{"action": "input", "ref": "@e2"}])

            raw_disk = mem_path.read_text(encoding="utf-8")
            for forbidden in ("must_not_land", "secret_typed", "file:///etc/passwd"):
                self.assertNotIn(forbidden, raw_disk)

    def test_python_merge_timeout_fails_loudly_without_js_fallback(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            mem_path = tmp_dir / "app_memory.json"
            slow_py = tmp_dir / "slow_python.sh"
            slow_py.write_text("#!/bin/sh\nsleep 5\n", encoding="utf-8")
            slow_py.chmod(0o755)

            env = support.make_isolated_mcp_env(tmp, None, token="", include_config=False, extra_env={
                "DROIDHAND_APP_MEMORY": str(mem_path),
                "DROIDHAND_PYTHON": str(slow_py),
                "DROIDHAND_MEMORY_MERGE_TIMEOUT_MS": "250",
            })
            proc, resps = support.run_mcp_rpc([
                {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.slow", "text": "safe hint"},
                }},
            ], env, timeout=15)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            res = resps[1]["result"]
            self.assertTrue(res["isError"], res)
            payload = json.loads(res["content"][0]["text"])
            self.assertEqual(payload["error"], "app_memory_merge_timeout")
            self.assertFalse(mem_path.exists(), "Timeout must NEVER fall back to JS and write file")
            self.assertFalse(Path(f"{mem_path}.mjs.lock").exists())

    def test_real_write_and_permission_failures_never_swallowed_into_fallback(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)

            # Case A: target path is an existing directory -> real OS write failure from app_memory.py
            dir_target = tmp_dir / "target_is_dir"
            dir_target.mkdir()
            env_a = support.make_isolated_mcp_env(tmp, None, token="", include_config=False, extra_env={
                "DROIDHAND_APP_MEMORY": str(dir_target),
            })
            proc_a, resps_a = support.run_mcp_rpc([
                {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.faildir", "text": "safe hint"},
                }},
            ], env_a, timeout=15)
            self.assertEqual(proc_a.returncode, 0, proc_a.stderr)
            res_a = resps_a[1]["result"]
            self.assertTrue(res_a["isError"], res_a)
            payload_a = json.loads(res_a["content"][0]["text"])
            self.assertEqual(payload_a["error"], "io_error")
            self.assertFalse(Path(f"{dir_target}.mjs.lock").exists())

            # Case B: Python subprocess exits non-zero (simulated disk full) -> never falls back
            mem_b = tmp_dir / "mem_b.json"
            fail_py = tmp_dir / "fail_python.sh"
            fail_py.write_text("#!/bin/sh\necho 'simulated_disk_full' >&2\nexit 1\n", encoding="utf-8")
            fail_py.chmod(0o755)
            env_b = support.make_isolated_mcp_env(tmp, None, token="", include_config=False, extra_env={
                "DROIDHAND_APP_MEMORY": str(mem_b),
                "DROIDHAND_PYTHON": str(fail_py),
            })
            proc_b, resps_b = support.run_mcp_rpc([
                {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.failpy", "text": "safe hint"},
                }},
            ], env_b, timeout=15)
            self.assertEqual(proc_b.returncode, 0, proc_b.stderr)
            res_b = resps_b[1]["result"]
            self.assertTrue(res_b["isError"], res_b)
            payload_b = json.loads(res_b["content"][0]["text"])
            self.assertEqual(payload_b["error"], "app_memory_merge_failed")
            self.assertIn("simulated_disk_full", payload_b["detail"])
            self.assertFalse(mem_b.exists())
            self.assertFalse(Path(f"{mem_b}.mjs.lock").exists())

            # Case C: Non-executable python binary (EACCES, not ENOENT) -> never falls back
            mem_c = tmp_dir / "mem_c.json"
            noexec_py = tmp_dir / "noexec_python"
            noexec_py.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            noexec_py.chmod(0o600)
            env_c = support.make_isolated_mcp_env(tmp, None, token="", include_config=False, extra_env={
                "DROIDHAND_APP_MEMORY": str(mem_c),
                "DROIDHAND_PYTHON": str(noexec_py),
            })
            proc_c, resps_c = support.run_mcp_rpc([
                {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.eacces", "text": "safe hint"},
                }},
            ], env_c, timeout=15)
            self.assertEqual(proc_c.returncode, 0, proc_c.stderr)
            res_c = resps_c[1]["result"]
            self.assertTrue(res_c["isError"], res_c)
            self.assertFalse(mem_c.exists())

    def test_no_python_interpreter_uses_js_fallback_and_blocks_sensitive_samples(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            mem_path = tmp_dir / "fallback_memory.json"
            missing_py = str(tmp_dir / "definitely_missing_python3_bin")

            # 1. End-to-end stdio ENOENT fallback merges fields and filters secrets
            env = support.make_isolated_mcp_env(tmp, None, token="", include_config=False, extra_env={
                "DROIDHAND_APP_MEMORY": str(mem_path),
                "DROIDHAND_PYTHON": missing_py,
            })
            proc, resps = support.run_mcp_rpc([
                {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.nopy", "preset": "a11y_first", "text": "first hint"},
                }},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {
                        "op": "memory_record",
                        "package": "com.example.nopy",
                        "text": json.dumps({
                            "version_code": 9,
                            "hints": ["second hint", "验证码 987654", "intent:#Intent;end"],
                            "deeplinks": [
                                {"label": "ok", "uri": "nopy://main"},
                                {"label": "bad", "uri": "file:///etc/shadow"},
                            ],
                            "recipes": {
                                "r1": {"steps": [
                                    {"action": "input", "ref": "@e1", "text": "typed_fallback_secret"},
                                    {"op": "tap", "ref": "@e2"},
                                ]},
                            },
                        }),
                    },
                }},
                {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.nopy", "text": "password=never_write_this"},
                }},
            ], env, timeout=15)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertFalse(resps[1]["result"]["isError"], resps[1])
            self.assertFalse(resps[2]["result"]["isError"], resps[2])
            self.assertTrue(resps[3]["result"]["isError"], resps[3])

            self.assertEqual(mem_path.stat().st_mode & 0o777, 0o600)
            self.assertFalse(Path(f"{mem_path}.mjs.lock").exists())
            leftovers = [p for p in tmp_dir.iterdir() if p.name.startswith(".app_memory.")]
            self.assertEqual(leftovers, [])

            raw_disk = mem_path.read_text(encoding="utf-8")
            for secret in ("987654", "intent:#Intent", "file:///etc/shadow", "typed_fallback_secret", "never_write_this"):
                self.assertNotIn(secret, raw_disk)

            loaded = json.loads(raw_disk)["apps"]["com.example.nopy"]
            self.assertEqual(loaded["profile"], "a11y_first")
            self.assertEqual(loaded["version_code"], 9)
            self.assertEqual(loaded["hints"], ["first hint", "second hint"])
            self.assertEqual(loaded["deeplinks"], [{"label": "ok", "uri": "nopy://main"}])
            self.assertEqual(loaded["recipes"]["r1"]["steps"], [{"action": "input", "ref": "@e1"}, {"op": "tap", "ref": "@e2"}])

            # 2. Direct unit test of createMemoryStore backend selection + concurrent JS fallback merges
            direct_mem = tmp_dir / "direct_fallback.json"
            probe = _run_node(
                f"import {{ createMemoryStore, mergeAndSaveAppMemoryFallback }} from {str(MEMORY_MJS)!r};\n"
                f"const store = createMemoryStore({{ entryDir: {str(ROOT)!r}, primaryPath: {str(direct_mem)!r}, candidatePaths: [{str(direct_mem)!r}], pythonBin: {missing_py!r} }});\n"
                f"const [a, b] = await Promise.all([\n"
                f"  store.mergeAndSave({str(direct_mem)!r}, 'com.example.cc', {{ profile: 'a11y_first', hints: ['h1'] }}),\n"
                f"  mergeAndSaveAppMemoryFallback({str(direct_mem)!r}, 'com.example.cc', {{ version_code: 5, skip_texts: ['跳过'] }}),\n"
                "]);\n"
                "const finalDoc = store.load();\n"
                "console.log(JSON.stringify({ backends: [a.backend, b.backend], entry: finalDoc.apps['com.example.cc'] }));\n"
            )
            self.assertEqual(probe["backends"], ["js_fallback", "js_fallback"])
            self.assertEqual(probe["entry"]["profile"], "a11y_first")
            self.assertEqual(probe["entry"]["version_code"], 5)
            self.assertEqual(probe["entry"]["hints"], ["h1"])
            self.assertEqual(probe["entry"]["skip_texts"], ["跳过"])

    def test_public_api_compat_fsync_and_no_inline_python_script(self):
        # 1. Public library API (S6-16) preserved & works cleanly
        with tempfile.TemporaryDirectory() as tmp:
            mem_path = Path(tmp) / "api_compat.json"
            saved_path = app_memory.save_memory(
                {"version": 1, "apps": {"com.example.pub": {"profile": "a11y_first", "hints": ["k1"]}}},
                path=str(mem_path),
            )
            self.assertEqual(Path(saved_path).resolve(), mem_path.resolve())
            merged = app_memory.merge_entry("com.example.pub", {"version_code": 12, "hints": ["k2"]}, path=str(mem_path))
            self.assertTrue(merged["ok"])
            self.assertEqual(merged["entry"]["hints"], ["k1", "k2"])
            self.assertEqual(merged["entry"]["version_code"], 12)
            # Blocked package refused by merge_entry
            blocked = app_memory.merge_entry("com.icbc", {"hints": ["nope"]}, path=str(mem_path))
            self.assertFalse(blocked["ok"])
            self.assertEqual(blocked["error"], "protected_package_blocked")

        # 2. Both Python and JS atomic writes call fsync, and inline PY_FLOCK_MERGE_SCRIPT is gone
        py_src = APP_MEMORY_PY.read_text(encoding="utf-8")
        mem_mjs_src = MEMORY_MJS.read_text(encoding="utf-8")
        entry_src = support.MCP_SCRIPT.read_text(encoding="utf-8")
        self.assertIn("os.fsync(", py_src)
        self.assertIn("fs.fsyncSync(", mem_mjs_src)
        self.assertNotIn("PY_FLOCK_MERGE_SCRIPT", entry_src)
        self.assertNotIn("PY_FLOCK_MERGE_SCRIPT", mem_mjs_src)
        self.assertLessEqual(len(entry_src.splitlines()), 300)


if __name__ == "__main__":
    unittest.main()
