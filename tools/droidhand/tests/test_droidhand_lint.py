# SPDX-License-Identifier: Apache-2.0
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
LINT_SCRIPT = ROOT / "toolchain" / "droidhand-lint.py"
HTTP_SERVER_JAVA = ROOT / "app" / "src" / "main" / "java" / "com" / "local" / "droidhand" / "HttpServer.java"

SPEC = importlib.util.spec_from_file_location("droidhand_lint", LINT_SCRIPT)
lint = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(lint)


def _run_lint_cli(*extra_args: str) -> subprocess.CompletedProcess:
    return subprocess.run(
        [sys.executable, "-B", str(LINT_SCRIPT), "--check", *extra_args],
        capture_output=True,
        text=True,
        check=False,
    )


class DroidHandLintTests(unittest.TestCase):
    def test_real_droidhand_subtree_passes_with_zero_errors(self):
        proc = _run_lint_cli("--root", str(ROOT))
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("droidhand-lint: OK", proc.stdout)

        report = lint.lint_root(ROOT)
        self.assertTrue(report["ok"], report["errors"])
        self.assertEqual(report["errors"], [])
        self.assertGreater(report["stats"]["java_methods"], 500)
        self.assertGreater(report["stats"]["python_methods"], 200)
        self.assertGreaterEqual(report["stats"]["mjs_checked"], 1)

    def test_http_server_handle_line_count_is_accurate_not_eof(self):
        src = HTTP_SERVER_JAVA.read_text(encoding="utf-8")
        total_lines = len(src.splitlines())
        methods, brace_errors = lint.extract_java_methods(src)
        self.assertEqual(brace_errors, [])
        handles = [m for m in methods if m["owner"] == "HttpServer" and m["name"] == "handle"]
        self.assertEqual(len(handles), 1)
        handle = handles[0]
        self.assertLessEqual(handle["lines"], 150)
        self.assertLess(handle["end"], total_lines - 50)

        # readJsonBody() contains startsWith("{") which breaks naive brace counters (extending to EOF).
        body_readers = [m for m in methods if m["owner"] == "HttpServer" and m["name"] == "readJsonBody"]
        self.assertEqual(len(body_readers), 1)
        self.assertLessEqual(body_readers[0]["lines"], 80)
        self.assertLess(body_readers[0]["end"], total_lines - 50)

    def test_java_parser_handles_nested_braces_in_strings_chars_comments_and_text_blocks(self):
        java_src = """package com.example;

public class BraceTorture {
    private static final String JSON_OPEN = "{{{ not a block";
    private static final char OPEN_CHAR = '{';

    public int alpha(String s) {
        // { { { line comment braces
        /* } } { block comment braces */
        String a = "nested { \\"{ }\\" {";
        String tb = \"\"\"
            {
              "unclosed": "{{{"
            \"\"\";
        if (s.startsWith("{") || s.indexOf('}') >= 0) {
            return a.length() + tb.length();
        }
        return 0;
    }

    public int beta() {
        return 42;
    }
}
"""
        methods, brace_errors = lint.extract_java_methods(java_src)
        self.assertEqual(brace_errors, [])
        by_name = {m["name"]: m for m in methods}
        self.assertEqual(set(by_name.keys()), {"alpha", "beta"})
        self.assertEqual(by_name["alpha"]["lines"], 13)
        self.assertEqual(by_name["beta"]["lines"], 3)

        # Unbalanced real brace outside strings/comments must fail loudly
        bad_java = "public class Broken { void f() { if (true) { }\n"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "Broken.java").write_text(bad_java, encoding="utf-8")
            report = lint.lint_root(root)
            self.assertFalse(report["ok"])
            self.assertIn("java_unbalanced_braces", {e["rule"] for e in report["errors"]})

    def test_negative_hardcoded_personal_absolute_paths_fail_loudly(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            android_sample = "/data/user/0/ha.chi.neo/files/home/workspace/secret.txt"  # droidhand-lint: allow-fixture-path
            (root / "bad_path.py").write_text(f'P = "{android_sample}"\n', encoding="utf-8")

            proc = _run_lint_cli("--root", str(root), "--json")
            self.assertNotEqual(proc.returncode, 0)
            report = json.loads(proc.stdout)
            self.assertFalse(report["ok"])
            self.assertIn("personal_absolute_path", {e["rule"] for e in report["errors"]})

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            mac_sample = "/Users/dev/project/file.txt"  # droidhand-lint: allow-fixture-path
            (root / "mac_path.py").write_text(f'P = "{mac_sample}"\n', encoding="utf-8")
            report = lint.lint_root(root)
            self.assertFalse(report["ok"])
            self.assertIn("personal_absolute_path", {e["rule"] for e in report["errors"]})

    def test_negative_new_giant_file_and_baseline_shrink_only_growth(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # >600 lines warns; >1000 lines fails
            (root / "medium_file.py").write_text("x = 1\n" * 650, encoding="utf-8")
            (root / "giant_file.py").write_text("x = 1\n" * 1005, encoding="utf-8")

            proc = _run_lint_cli("--root", str(root), "--json")
            self.assertNotEqual(proc.returncode, 0)
            report = json.loads(proc.stdout)
            self.assertIn("file_long", {w["rule"] for w in report["warnings"]})
            self.assertIn("file_too_long", {e["rule"] for e in report["errors"]})

        # Shrink-only baseline regression for file and method
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            body = "\n".join("    x += 1" for _ in range(160))
            (root / "legacy.py").write_text(f"def big():\n    x = 0\n{body}\n    return x\n", encoding="utf-8")
            baseline = {
                "files": {"legacy.py": {"max_lines": 100, "reason": "test shrink-only"}},
                "methods": {"legacy.py:big": {"max_lines": 155, "reason": "test shrink-only"}},
            }
            bl_path = root / "baseline.json"
            bl_path.write_text(json.dumps(baseline), encoding="utf-8")

            report = lint.lint_root(root, baseline_path=bl_path)
            rules = {e["rule"] for e in report["errors"]}
            self.assertIn("file_baseline_growth", rules)
            self.assertIn("method_baseline_growth", rules)

    def test_negative_new_wave_or_bug_numbered_test_files_fail_loudly(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tests_dir = root / "tests"
            tests_dir.mkdir()
            (tests_dir / "test_wave99.py").write_text("import unittest\n", encoding="utf-8")
            (tests_dir / "test_bug7.py").write_text("import unittest\n", encoding="utf-8")
            (tests_dir / "test_domain_contract.py").write_text("import unittest\n", encoding="utf-8")

            proc = _run_lint_cli("--root", str(root), "--json")
            self.assertNotEqual(proc.returncode, 0)
            report = json.loads(proc.stdout)
            bad_files = {
                e["file"] for e in report["errors"] if e["rule"] == "disallowed_numbered_test_file"
            }
            self.assertEqual(bad_files, {"tests/test_wave99.py", "tests/test_bug7.py"})

    def test_negative_core_to_service_reverse_dependency_fails_loudly(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            java_dir = root / "app" / "src" / "main" / "java" / "com" / "local" / "droidhand"
            java_dir.mkdir(parents=True)
            (java_dir / "VsCore.java").write_text(
                "package com.local.droidhand;\n"
                "public class VsCore {\n"
                "    boolean bad() { return DroidAccessibilityService.isConnected(); }\n"
                "    String bad2() { return HttpServer.VERSION; }\n"
                "}\n",
                encoding="utf-8",
            )

            proc = _run_lint_cli("--root", str(root), "--json")
            self.assertNotEqual(proc.returncode, 0)
            report = json.loads(proc.stdout)
            symbols = {
                e["symbol"] for e in report["errors"] if e["rule"] == "core_reverse_dependency"
            }
            self.assertEqual(symbols, {"DroidAccessibilityService", "HttpServer"})

        # Comment mentioning HttpServer in VsCore.java must NOT false-positive
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "VsCore.java").write_text(
                "package com.local.droidhand;\n"
                "// Pure core: must not call HttpServer or DroidAccessibilityService\n"
                "public class VsCore { void ok() {} }\n",
                encoding="utf-8",
            )
            report = lint.lint_root(root)
            self.assertTrue(report["ok"], report["errors"])

    def test_negative_mjs_syntax_error_fails_loudly(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "broken.mjs").write_text("export function oops( { return 1; }\n", encoding="utf-8")
            report = lint.lint_root(root)
            self.assertFalse(report["ok"])
            self.assertIn("mjs_syntax_error", {e["rule"] for e in report["errors"]})
