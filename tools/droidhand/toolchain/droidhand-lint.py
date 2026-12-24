#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Static lint & shrink-only architectural guardrails for tools/droidhand."""

from __future__ import annotations

import argparse
import ast
import json
from pathlib import Path
import re
import subprocess
import sys

SKIP_DIRS = frozenset({".git", ".gradle", ".idea", "__pycache__", "build", "node_modules", "tmp"})
LENGTH_CHECK_EXTS = frozenset({".py", ".java", ".mjs", ".sh"})
PATH_SCAN_EXTS = frozenset({".py", ".java", ".mjs", ".js", ".sh", ".gradle", ".xml", ".json", ".properties", ".pro"})
DEFAULT_THRESHOLDS = {"file_warn_lines": 600, "file_fail_lines": 1000, "method_warn_lines": 150}
KEYWORDS_NON_METHOD = frozenset({
    "if", "for", "while", "switch", "catch", "synchronized", "try",
    "else", "do", "return", "throw", "new", "assert", "case", "default",
})
TYPE_KEYWORDS = frozenset({"class", "interface", "enum", "record"})
FORBIDDEN_CORE_REFS = frozenset({"DroidAccessibilityService", "HttpServer"})
NUMBERED_TEST_RE = re.compile(r"^test_(?:wave|bug).*\.py$")

PERSONAL_PATH_RE = re.compile(
    r"(?:"
    r"(?<![A-Za-z0-9_.-])/data/(?:user/\d+|data)/[A-Za-z0-9._-]+/"
    r"|(?<![A-Za-z0-9_.-])/Users/[A-Za-z0-9._-]+/"
    r"|(?<![A-Za-z0-9_.-])/home/[A-Za-z0-9._-]+/"
    r"|[A-Za-z]:\\Users\\[A-Za-z0-9._-]+\\"
    r")"
)
FIXTURE_PATH_MARKER = "droidhand-lint: allow-fixture-path"
ALLOWED_RUNTIME_FALLBACK_RE = re.compile(r"(?:/\.config/droidhand/(?:config|app_memory)\.json|/files/home[\"'])")


def _skip_quoted(src: str, i: int, quote: str, line: int) -> tuple[int, int]:
    n = len(src)
    while i < n and src[i] != quote:
        if src[i] == "\\" and i + 1 < n:
            if src[i + 1] == "\n":
                line += 1
            i += 2
            continue
        if src[i] == "\n":
            line += 1
        i += 1
    return (i + 1 if i < n else i), line


def lex_java(src: str) -> list[tuple[str, str, int]]:
    """Tokenize Java source while skipping comments, strings, text blocks, and chars."""
    tokens: list[tuple[str, str, int]] = []
    i, n, line = 0, len(src), 1
    while i < n:
        c = src[i]
        if c == "\n":
            line += 1
            i += 1
        elif c in " \t\r\f":
            i += 1
        elif c == "/" and i + 1 < n and src[i + 1] == "/":
            nl = src.find("\n", i + 2)
            i = n if nl < 0 else nl
        elif c == "/" and i + 1 < n and src[i + 1] == "*":
            end = src.find("*/", i + 2)
            chunk = src[i + 2:] if end < 0 else src[i + 2:end]
            line += chunk.count("\n")
            i = n if end < 0 else end + 2
        elif src.startswith('"""', i):
            start_line = line
            i += 3
            while i < n:
                if src[i] == "\\" and i + 1 < n:
                    line += 1 if src[i + 1] == "\n" else 0
                    i += 2
                elif src.startswith('"""', i):
                    i += 3
                    break
                else:
                    line += 1 if src[i] == "\n" else 0
                    i += 1
            tokens.append(("STRING", '"""', start_line))
        elif c == '"' or c == "'":
            start_line = line
            i, line = _skip_quoted(src, i + 1, c, line)
            tokens.append(("STRING" if c == '"' else "CHAR", c, start_line))
        elif c.isalpha() or c in "_$":
            j = i + 1
            while j < n and (src[j].isalnum() or src[j] in "_$"):
                j += 1
            tokens.append(("WORD", src[i:j], line))
            i = j
        elif c.isdigit():
            j = i + 1
            while j < n and (src[j].isalnum() or src[j] in "._"):
                j += 1
            tokens.append(("NUM", src[i:j], line))
            i = j
        elif c == "-" and i + 1 < n and src[i + 1] == ">":
            tokens.append(("OP", "->", line))
            i += 2
        else:
            tokens.append(("SYM", c, line))
            i += 1
    return tokens


def _strip_java_annotations(hdr: list[tuple[str, str, int]]) -> list[tuple[str, str, int]]:
    out: list[tuple[str, str, int]] = []
    idx = 0
    while idx < len(hdr):
        k, v, _ = hdr[idx]
        if k == "SYM" and v == "@":
            idx += 1
            if idx < len(hdr) and hdr[idx][0] == "WORD":
                if hdr[idx][1] == "interface":
                    out.append(hdr[idx])
                    idx += 1
                    continue
                idx += 1
                while idx + 1 < len(hdr) and hdr[idx][1] == "." and hdr[idx + 1][0] == "WORD":
                    idx += 2
                if idx < len(hdr) and hdr[idx][1] == "(":
                    pd = 1
                    idx += 1
                    while idx < len(hdr) and pd > 0:
                        pd += 1 if hdr[idx][1] == "(" else (-1 if hdr[idx][1] == ")" else 0)
                        idx += 1
            continue
        out.append(hdr[idx])
        idx += 1
    return out


def _find_java_type_decl(hdr: list[tuple[str, str, int]]) -> str | None:
    pd = ad = 0
    for idx, (k, v, _) in enumerate(hdr):
        if v == "(":
            pd += 1
        elif v == ")":
            pd = max(0, pd - 1)
        elif v == "<":
            ad += 1
        elif v == ">":
            ad = max(0, ad - 1)
        elif pd == 0 and ad == 0 and k == "WORD" and v in TYPE_KEYWORDS:
            if idx > 0 and hdr[idx - 1][1] == ".":
                continue
            if idx + 1 < len(hdr) and hdr[idx + 1][0] == "WORD":
                return hdr[idx + 1][1]
    return None


def _has_top_level_assign_or_arrow(hdr: list[tuple[str, str, int]]) -> bool:
    pd = 0
    for k, v, _ in hdr:
        if v == "(":
            pd += 1
        elif v == ")":
            pd = max(0, pd - 1)
        elif pd == 0 and ((k == "SYM" and v == "=") or (k == "OP" and v == "->")):
            return True
    return False


def _find_java_method_decl(hdr: list[tuple[str, str, int]]) -> tuple[str, int] | None:
    clean = _strip_java_annotations(hdr)
    for idx, (k, v, _) in enumerate(clean):
        if k == "SYM" and v == "(":
            if idx == 0:
                return None
            pk, pv, _ = clean[idx - 1]
            if pk != "WORD" or pv in KEYWORDS_NON_METHOD:
                return None
            return (pv, clean[0][2])
    return None


def extract_java_methods(src: str) -> tuple[list[dict], list[str]]:
    """Extract Java methods/constructors with accurate start/end line counts."""
    methods: list[dict] = []
    brace_errors: list[str] = []
    scope_stack: list[tuple] = [("top", "")]
    header: list[tuple[str, str, int]] = []
    paren_depth = 0

    for tok in lex_java(src):
        k, v, ln = tok
        cur = scope_stack[-1]

        if cur[0] in ("method", "skip"):
            if k == "SYM" and v == "{":
                scope_stack.append(("skip", ""))
            elif k == "SYM" and v == "}":
                popped = scope_stack.pop()
                if popped[0] == "method":
                    _, mname, owner, start_line = popped
                    methods.append({"owner": owner, "name": mname, "start": start_line, "end": ln, "lines": ln - start_line + 1})
            continue

        if k == "SYM" and v == "(":
            paren_depth += 1
            header.append(tok)
        elif k == "SYM" and v == ")":
            paren_depth = max(0, paren_depth - 1)
            header.append(tok)
        elif k == "SYM" and v == ";" and paren_depth == 0:
            header.clear()
        elif k == "SYM" and v == "{":
            if paren_depth > 0:
                scope_stack.append(("skip", ""))
                continue
            type_name = _find_java_type_decl(header)
            if type_name and not _has_top_level_assign_or_arrow(header):
                full_name = f"{cur[1]}.{type_name}" if cur[1] else type_name
                scope_stack.append(("type", full_name))
                header.clear()
            elif cur[0] == "type" and not _has_top_level_assign_or_arrow(header):
                found = _find_java_method_decl(header)
                scope_stack.append(("method", found[0], cur[1], found[1]) if found else ("skip", ""))
                header.clear()
            else:
                scope_stack.append(("skip", ""))
        elif k == "SYM" and v == "}":
            header.clear()
            if len(scope_stack) <= 1:
                brace_errors.append(f"unexpected closing brace at line {ln}")
            else:
                scope_stack.pop()
        else:
            header.append(tok)

    if len(scope_stack) != 1:
        brace_errors.append(f"unclosed scope(s) at EOF: depth={len(scope_stack) - 1}")
    return methods, brace_errors


def extract_python_methods(src: str, filename: str) -> list[dict]:
    tree = ast.parse(src, filename=filename)
    methods: list[dict] = []

    def walk(node: ast.AST, prefix: str = "") -> None:
        for child in ast.iter_child_nodes(node):
            if isinstance(child, ast.ClassDef):
                walk(child, f"{prefix}{child.name}.")
            elif isinstance(child, (ast.FunctionDef, ast.AsyncFunctionDef)):
                qual = f"{prefix}{child.name}"
                end_line = child.end_lineno or child.lineno
                methods.append({"qualname": qual, "start": child.lineno, "end": end_line, "lines": end_line - child.lineno + 1})
                walk(child, f"{qual}.")

    walk(tree)
    return methods


def _iter_files(root: Path) -> list[tuple[Path, str]]:
    out: list[tuple[Path, str]] = []
    for path in sorted(root.rglob("*")):
        if path.is_file():
            rel_parts = path.relative_to(root).parts
            if not any(part in SKIP_DIRS for part in rel_parts):
                out.append((path, "/".join(rel_parts)))
    return out


def _load_baseline(root: Path, baseline_path: Path | None) -> dict:
    candidate = baseline_path
    if candidate is None:
        default = root / "toolchain" / "droidhand-lint-baseline.json"
        candidate = default if default.is_file() else None
    if candidate is None:
        return {"thresholds": dict(DEFAULT_THRESHOLDS), "files": {}, "methods": {}, "legacy_numbered_tests": [], "allowed_runtime_paths": {}}
    data = json.loads(candidate.read_text(encoding="utf-8"))
    thresholds = dict(DEFAULT_THRESHOLDS)
    thresholds.update(data.get("thresholds") or {})
    return {
        "thresholds": thresholds,
        "files": dict(data.get("files") or {}),
        "methods": dict(data.get("methods") or {}),
        "legacy_numbered_tests": list(data.get("legacy_numbered_tests") or []),
        "allowed_runtime_paths": dict(data.get("allowed_runtime_paths") or {}),
    }


def _check_file_length(rel: str, lines: int, baseline_files: dict, thresholds: dict,
                       errors: list[dict], warnings: list[dict]) -> None:
    if rel in baseline_files:
        entry = baseline_files[rel]
        max_lines, reason = entry.get("max_lines"), (entry.get("reason") or "").strip()
        if not isinstance(max_lines, int) or max_lines <= 0 or not reason:
            errors.append({"rule": "baseline_invalid", "file": rel, "message": "baseline file entry requires positive max_lines and reason"})
        elif lines > max_lines:
            errors.append({"rule": "file_baseline_growth", "file": rel, "lines": lines, "max_lines": max_lines,
                           "message": f"{rel}: {lines} lines exceeds shrink-only baseline {max_lines}"})
        return
    if lines > thresholds["file_fail_lines"]:
        errors.append({"rule": "file_too_long", "file": rel, "lines": lines, "limit": thresholds["file_fail_lines"],
                       "message": f"{rel}: {lines} lines exceeds limit {thresholds['file_fail_lines']}"})
    elif lines > thresholds["file_warn_lines"]:
        warnings.append({"rule": "file_long", "file": rel, "lines": lines, "limit": thresholds["file_warn_lines"],
                         "message": f"{rel}: {lines} lines exceeds warning threshold {thresholds['file_warn_lines']}"})


def _check_method_length(key: str, rel: str, start: int, lines: int, baseline_methods: dict,
                         thresholds: dict, errors: list[dict], warnings: list[dict]) -> None:
    if key in baseline_methods:
        entry = baseline_methods[key]
        max_lines, reason = entry.get("max_lines"), (entry.get("reason") or "").strip()
        if not isinstance(max_lines, int) or max_lines <= 0 or not reason:
            errors.append({"rule": "baseline_invalid", "file": rel, "method": key,
                           "message": f"baseline method entry {key} requires positive max_lines and reason"})
        elif lines > max_lines:
            errors.append({"rule": "method_baseline_growth", "file": rel, "line": start, "method": key,
                           "lines": lines, "max_lines": max_lines,
                           "message": f"{key} (L{start}): {lines} lines exceeds shrink-only baseline {max_lines}"})
        return
    if lines > thresholds["method_warn_lines"]:
        warnings.append({"rule": "method_long", "file": rel, "line": start, "method": key,
                         "lines": lines, "limit": thresholds["method_warn_lines"],
                         "message": f"{key} (L{start}): {lines} lines exceeds warning threshold {thresholds['method_warn_lines']}"})


def _check_personal_paths(rel: str, text: str, allowed_runtime_paths: dict, errors: list[dict]) -> None:
    if rel == "toolchain/droidhand-lint-baseline.json":
        return
    runtime_allow = allowed_runtime_paths.get(rel)
    runtime_matches = 0
    for lineno, line in enumerate(text.splitlines(), 1):
        match = PERSONAL_PATH_RE.search(line)
        if not match:
            continue
        if rel == "tests/test_droidhand_lint.py" and FIXTURE_PATH_MARKER in line:
            continue
        if runtime_allow is not None and "/workspace" not in line and ALLOWED_RUNTIME_FALLBACK_RE.search(line):
            runtime_matches += 1
            continue
        errors.append({"rule": "personal_absolute_path", "file": rel, "line": lineno, "match": match.group(0),
                       "message": f"{rel}:{lineno}: hardcoded personal absolute path {match.group(0)!r}"})
    if runtime_allow is not None and runtime_matches > runtime_allow.get("max_matches", 0):
        errors.append({"rule": "personal_absolute_path", "file": rel, "matches": runtime_matches,
                       "max_matches": runtime_allow.get("max_matches", 0),
                       "message": f"{rel}: {runtime_matches} runtime fallback paths exceed baseline {runtime_allow.get('max_matches', 0)}"})


def _check_mjs_syntax(path: Path, rel: str, errors: list[dict]) -> None:
    try:
        proc = subprocess.run(["node", "--check", str(path)], capture_output=True, text=True, check=False)
    except FileNotFoundError:
        errors.append({"rule": "node_not_found", "file": rel, "message": "node executable not found for --check"})
        return
    if proc.returncode != 0:
        detail = " | ".join((proc.stderr or proc.stdout).strip().splitlines()[:3])
        errors.append({"rule": "mjs_syntax_error", "file": rel, "message": f"{rel}: node --check failed: {detail}"})


def _check_core_reverse_deps(rel: str, text: str, errors: list[dict]) -> None:
    for kind, val, lineno in lex_java(text):
        if kind == "WORD" and val in FORBIDDEN_CORE_REFS:
            errors.append({"rule": "core_reverse_dependency", "file": rel, "line": lineno, "symbol": val,
                           "message": f"{rel}:{lineno}: VsCore must not import or reference {val}"})


def lint_root(root: Path, baseline_path: Path | None = None) -> dict:
    """Run all static checks on a DroidHand tree and return structured results."""
    resolved_root = root.resolve()
    baseline = _load_baseline(resolved_root, baseline_path)
    thresholds = baseline["thresholds"]
    baseline_files, baseline_methods = baseline["files"], baseline["methods"]
    legacy_numbered = set(baseline["legacy_numbered_tests"])
    allowed_runtime_paths = baseline["allowed_runtime_paths"]

    errors: list[dict] = []
    warnings: list[dict] = []
    stats = {"files_checked": 0, "python_methods": 0, "java_methods": 0, "mjs_checked": 0}

    for path, rel in _iter_files(resolved_root):
        suffix = path.suffix.lower()
        stats["files_checked"] += 1

        if rel.startswith("tests/") and NUMBERED_TEST_RE.match(path.name) and rel not in legacy_numbered:
            errors.append({"rule": "disallowed_numbered_test_file", "file": rel,
                           "message": f"{rel}: new wave/bug-numbered test file is forbidden (use domain-named tests)"})

        if suffix not in LENGTH_CHECK_EXTS and suffix not in PATH_SCAN_EXTS:
            continue
        try:
            text = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue

        if suffix in PATH_SCAN_EXTS:
            _check_personal_paths(rel, text, allowed_runtime_paths, errors)
        if suffix in LENGTH_CHECK_EXTS:
            _check_file_length(rel, len(text.splitlines()), baseline_files, thresholds, errors, warnings)

        if suffix == ".py":
            try:
                py_methods = extract_python_methods(text, rel)
            except SyntaxError as exc:
                errors.append({"rule": "python_syntax_error", "file": rel, "line": exc.lineno or 0,
                               "message": f"{rel}:{exc.lineno}: Python SyntaxError: {exc.msg}"})
                continue
            stats["python_methods"] += len(py_methods)
            for item in py_methods:
                _check_method_length(f"{rel}:{item['qualname']}", rel, item["start"], item["lines"],
                                     baseline_methods, thresholds, errors, warnings)
        elif suffix == ".java":
            java_methods, brace_errors = extract_java_methods(text)
            for berr in brace_errors:
                errors.append({"rule": "java_unbalanced_braces", "file": rel, "message": f"{rel}: {berr}"})
            stats["java_methods"] += len(java_methods)
            for item in java_methods:
                _check_method_length(f"{rel}:{item['owner']}.{item['name']}", rel, item["start"], item["lines"],
                                     baseline_methods, thresholds, errors, warnings)
            if path.name == "VsCore.java":
                _check_core_reverse_deps(rel, text, errors)
        elif suffix == ".mjs":
            stats["mjs_checked"] += 1
            _check_mjs_syntax(path, rel, errors)

    return {"ok": len(errors) == 0, "root": str(resolved_root), "stats": stats, "errors": errors, "warnings": warnings}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="DroidHand static lint & shrink-only guardrails")
    parser.add_argument("--check", action="store_true", help="Check mode (exit non-zero on errors)")
    parser.add_argument("--root", type=Path, default=None, help="DroidHand root directory to inspect")
    parser.add_argument("--baseline", type=Path, default=None, help="Explicit baseline JSON path")
    parser.add_argument("--json", action="store_true", help="Emit JSON report")
    args = parser.parse_args(argv)

    root = args.root if args.root is not None else Path(__file__).resolve().parents[1]
    report = lint_root(root, baseline_path=args.baseline)

    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        for warn in report["warnings"]:
            print(f"WARN  [{warn['rule']}] {warn['message']}")
        for err in report["errors"]:
            print(f"ERROR [{err['rule']}] {err['message']}")
        st = report["stats"]
        status = "OK" if report["ok"] else "FAILED"
        print(
            f"droidhand-lint: {status} "
            f"(files={st['files_checked']}, py_methods={st['python_methods']}, "
            f"java_methods={st['java_methods']}, mjs={st['mjs_checked']}, "
            f"warnings={len(report['warnings'])}, errors={len(report['errors'])})"
        )
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
