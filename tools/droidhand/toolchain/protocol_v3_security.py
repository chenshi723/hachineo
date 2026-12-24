#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Security blocklist, handshake, and revocation verifier for Protocol v3 single-source sync."""

from __future__ import annotations

import ast
from pathlib import Path
import re

JAVA_PKG_REL = Path("app/src/main/java/com/local/droidhand")


def _strip_c_comments(src: str) -> str:
    return re.sub(r"/\*[\s\S]*?\*/|//[^\n]*", "", src)


def _extract_java_string_set(src: str, field_name: str) -> list[str]:
    m = re.search(rf"\b{re.escape(field_name)}\b\s*=[\s\S]*?Arrays\.asList\(([\s\S]*?)\)\s*\)", src)
    if not m:
        return []
    return sorted(set(re.findall(r'"([^"]+)"', _strip_c_comments(m.group(1)))))


def _extract_js_string_set(src: str, const_name: str) -> list[str]:
    m = re.search(rf"\bexport\s+const\s+{re.escape(const_name)}\s*=\s*new\s+Set\(\[([\s\S]*?)\]\)", src)
    if not m:
        return []
    return sorted(set(re.findall(r'"([^"]+)"', _strip_c_comments(m.group(1)))))


def _extract_js_object_keys(src: str, const_name: str) -> list[str]:
    m = re.search(rf"\bexport\s+const\s+{re.escape(const_name)}\s*=\s*Object\.freeze\(\{{([\s\S]*?)\}}\)", src)
    if not m:
        return []
    return sorted(set(re.findall(r"\b([a-z][a-z0-9_]*)\s*:", _strip_c_comments(m.group(1)))))


def _extract_py_string_set(src: str, name: str) -> list[str]:
    tree = ast.parse(src)
    for node in tree.body:
        if isinstance(node, ast.Assign):
            for target in node.targets:
                if isinstance(target, ast.Name) and target.id == name:
                    return _eval_py_str_set(node.value)
    return []


def _eval_py_str_set(expr: ast.AST) -> list[str]:
    if isinstance(expr, ast.Call) and isinstance(expr.func, ast.Name) and expr.func.id in ("frozenset", "set"):
        if expr.args:
            return _eval_py_str_set(expr.args[0])
        return []
    if isinstance(expr, (ast.Set, ast.List, ast.Tuple)):
        vals = [elt.value for elt in expr.elts if isinstance(elt, ast.Constant) and isinstance(elt.value, str)]
        return sorted(set(vals))
    return []


def extract_security_snapshot(root: Path) -> dict:
    """Extract security blocklists, handshake fields, and revocation hooks from all 3 in-repo surfaces."""
    jdir = root / JAVA_PKG_REL
    read = lambda p: p.read_text(encoding="utf-8") if p.is_file() else ""

    pp_src = read(jdir / "ProtectedPackages.java")
    http_src = read(jdir / "HttpServer.java")
    manage_src = read(jdir / "ManageRoutes.java")
    safety_src = read(jdir / "SafetyPolicy.java")
    a11y_src = read(jdir / "DroidAccessibilityService.java")
    bridge_svc_src = read(jdir / "HttpBridgeService.java")
    app_routes_src = read(jdir / "AppRoutes.java")

    privacy_src = read(root / "mcp" / "privacy.mjs")
    client_src = read(root / "droidhand_lib" / "client.py")
    mem_src = read(root / "app_memory.py")

    def grab(pattern: str, text: str) -> str:
        found = re.search(pattern, text)
        return found.group(1) if found else ""

    return {
        "java": {
            "protected_packages": _extract_java_string_set(pp_src, "PROTECTED_PACKAGES"),
            "host_packages": _extract_java_string_set(pp_src, "HOST_PACKAGES"),
            "system_blocked_packages": _extract_java_string_set(pp_src, "SYSTEM_BLOCKED_PACKAGES"),
            "keepass2android_prefix": grab(r'KEEPASS2ANDROID_PREFIX\s*=\s*"([^"]+)"', pp_src),
            "protects_current_caller": "currentCallerPkg" in pp_src,
            "build_id": grab(r'public\s+static\s+final\s+String\s+BUILD_ID\s*=\s*"([^"]+)"\s*;', http_src),
            "health_has_handshake": all(k in manage_src for k in ('"protocolVersion"', '"buildId"', '"features"')),
            "owned_features": _extract_java_string_set(safety_src, "OWNED_FEATURES"),
            "has_negotiate_handshake": "negotiateHandshake(" in safety_src,
            "has_revoke_all_tokens": "revokeAllConfirmTokens(" in safety_src,
            "a11y_revokes_on_disconnect": "SafetyPolicy.revokeAllConfirmTokens(" in a11y_src,
            "bridge_revokes_on_destroy": "SafetyPolicy.revokeAllConfirmTokens(" in bridge_svc_src,
            "intent_marks_prefilled": '"prefilled"' in app_routes_src and '"executed", false' in app_routes_src,
        },
        "mcp": {
            "present": bool(privacy_src),
            "protected_packages": _extract_js_string_set(privacy_src, "PROTECTED_PACKAGES"),
            "host_packages": _extract_js_string_set(privacy_src, "HOST_PACKAGES"),
            "companion_host_packages": _extract_js_string_set(privacy_src, "COMPANION_HOST_PACKAGES"),
            "system_blocked_packages": _extract_js_string_set(privacy_src, "SYSTEM_BLOCKED_PACKAGES"),
            "keepass2android_prefix": grab(r'KEEPASS2ANDROID_PREFIX\s*=\s*"([^"]+)"', privacy_src),
            "owned_features": _extract_js_object_keys(privacy_src, "OWNED_BRIDGE_FEATURES"),
            "has_negotiate_handshake": "export function negotiateBridgeHandshake(" in privacy_src,
        },
        "cli": {
            "present": bool(client_src),
            "protected_packages": _extract_py_string_set(client_src, "UIA_PROTECTED_PACKAGES"),
            "host_packages": _extract_py_string_set(client_src, "UIA_HOST_PACKAGES"),
            "companion_host_packages": _extract_py_string_set(client_src, "COMPANION_HOST_PACKAGES"),
            "system_blocked_packages": _extract_py_string_set(client_src, "UIA_SYSTEM_BLOCKED_PACKAGES"),
            "owned_features": _extract_py_string_set(client_src, "OWNED_BRIDGE_FEATURES"),
            "has_negotiate_handshake": "def negotiate_bridge_handshake(" in client_src,
        },
        "memory": {
            "present": bool(mem_src),
            "protected_packages": _extract_py_string_set(mem_src, "PROTECTED_PACKAGES"),
            "host_packages": _extract_py_string_set(mem_src, "HOST_PACKAGES"),
            "companion_host_packages": _extract_py_string_set(mem_src, "COMPANION_HOST_PACKAGES"),
            "system_blocked_packages": _extract_py_string_set(mem_src, "SYSTEM_BLOCKED_PACKAGES"),
        },
    }


def _diff_sorted_list(area: str, field: str, expected: list[str], actual: list[str]) -> list[dict]:
    exp_s, act_s = sorted(set(expected)), sorted(set(actual))
    if exp_s == act_s:
        return []
    return [{
        "area": area,
        "kind": f"{field}_mismatch",
        "missing": sorted(set(exp_s) - set(act_s)),
        "extra": sorted(set(act_s) - set(exp_s)),
    }]


def verify_security_and_handshake(contract: dict, sec_snap: dict) -> list[dict]:
    """Verify single-source protected/host package sets, handshake features, and revocation hooks."""
    diffs: list[dict] = []
    sec = contract.get("security") or {}
    hs = contract.get("handshake") or {}
    exp_protected = sorted(sec.get("protected_packages") or [])
    exp_hosts = sorted(sec.get("host_packages") or [])
    exp_companions = sorted(sec.get("companion_host_packages") or [])
    exp_sys = sorted(sec.get("system_blocked_packages") or [])
    exp_prefix = sec.get("keepass2android_prefix", "")
    exp_features = sorted((hs.get("features") or {}).keys())
    exp_build_id = (contract.get("versions") or {}).get("bridge_service", {}).get("build_id", "")

    if not exp_protected or not exp_hosts or not exp_features:
        diffs.append({"area": "contract.security", "kind": "missing_security_or_handshake_spec"})
        return diffs

    j = sec_snap["java"]
    diffs.extend(_diff_sorted_list("security.java", "protected_packages", exp_protected, j["protected_packages"]))
    diffs.extend(_diff_sorted_list("security.java", "host_packages", exp_hosts, j["host_packages"]))
    diffs.extend(_diff_sorted_list("security.java", "system_blocked_packages", exp_sys, j["system_blocked_packages"]))
    diffs.extend(_diff_sorted_list("handshake.java", "owned_features", exp_features, j["owned_features"]))
    if j["keepass2android_prefix"] != exp_prefix:
        diffs.append({"area": "security.java", "kind": "prefix_mismatch", "expected": exp_prefix, "actual": j["keepass2android_prefix"]})
    if j["build_id"] != exp_build_id:
        diffs.append({"area": "versions.bridge_build_id", "kind": "version_mismatch", "expected": exp_build_id, "actual": j["build_id"]})
    for flag_key, kind in (
        ("protects_current_caller", "missing_current_caller_guard"),
        ("health_has_handshake", "missing_health_handshake_fields"),
        ("has_negotiate_handshake", "missing_handshake_negotiator"),
        ("has_revoke_all_tokens", "missing_token_revocation"),
        ("a11y_revokes_on_disconnect", "missing_a11y_disconnect_revocation"),
        ("bridge_revokes_on_destroy", "missing_bridge_destroy_revocation"),
        ("intent_marks_prefilled", "missing_prefilled_outcome_marker"),
    ):
        if not j.get(flag_key):
            diffs.append({"area": "handshake.java", "kind": kind})

    for surface in ("mcp", "cli", "memory"):
        s = sec_snap.get(surface) or {}
        if not s.get("present"):
            continue
        diffs.extend(_diff_sorted_list(f"security.{surface}", "protected_packages", exp_protected, s["protected_packages"]))
        diffs.extend(_diff_sorted_list(f"security.{surface}", "host_packages", exp_hosts, s["host_packages"]))
        diffs.extend(_diff_sorted_list(f"security.{surface}", "companion_host_packages", exp_companions, s["companion_host_packages"]))
        diffs.extend(_diff_sorted_list(f"security.{surface}", "system_blocked_packages", exp_sys, s["system_blocked_packages"]))
        if surface == "mcp" and s.get("keepass2android_prefix") != exp_prefix:
            diffs.append({"area": "security.mcp", "kind": "prefix_mismatch", "expected": exp_prefix, "actual": s.get("keepass2android_prefix")})
        if surface in ("mcp", "cli"):
            diffs.extend(_diff_sorted_list(f"handshake.{surface}", "owned_features", exp_features, s["owned_features"]))
            if not s.get("has_negotiate_handshake"):
                diffs.append({"area": f"handshake.{surface}", "kind": "missing_handshake_negotiator"})
    return diffs


def render_security_and_handshake_doc(contract: dict) -> list[str]:
    """Render deterministic Markdown sections for handshake, revocation, outcomes, and protected packages."""
    sec = contract.get("security") or {}
    hs = contract.get("handshake") or {}
    safety = contract.get("safety") or {}
    features = hs.get("features") or {}
    out = [
        "## 握手、能力协商与即时撤销策略", "",
        f"- 握手字段：`{'`, `'.join(hs.get('required_fields') or [])}`（兼容旧客户端字段：`{'`, `'.join(hs.get('legacy_compat_fields') or [])}`）",
        f"- 无归属能力默认状态：`{sec.get('unowned_capability_default', 'disabled')}`（仅开启双方已证明且有明确归属的能力）",
        f"- 确认语义：逐范围单次确认（`single_consent_extends_session={str(safety.get('single_consent_extends_session', False)).lower()}`），重连不恢复旧许可（`restore_on_reconnect={str(safety.get('restore_on_reconnect', False)).lower()}`）",
        f"- 即时撤销触发事件：`{'`, `'.join(safety.get('revoke_on_events') or [])}`",
        f"- 显式执行结果状态：`{'`, `'.join(safety.get('outcomes') or [])}`（打开预填/通知永不记为 `succeeded`）", "",
        "| 能力名 | 归属模块 | 授权范围 |", "| --- | --- | --- |",
    ]
    for feat in sorted(features.keys()):
        meta = features[feat]
        out.append(f"| `{feat}` | `{meta.get('owner', '')}` | `{meta.get('scope', '')}` |")
    out.extend([
        "",
        "## 三端受保护包与宿主包单一真源", "",
        f"- 宿主包（{len(sec.get('host_packages') or [])} 项）：`{'`, `'.join(sec.get('host_packages') or [])}`",
        f"- 伴生宿主包（{len(sec.get('companion_host_packages') or [])} 项）：`{'`, `'.join(sec.get('companion_host_packages') or [])}`",
        f"- 系统屏蔽包（{len(sec.get('system_blocked_packages') or [])} 项）：`{'`, `'.join(sec.get('system_blocked_packages') or [])}`",
        f"- 受保护包（{len(sec.get('protected_packages') or [])} 项）+ 前缀 `{sec.get('keepass2android_prefix', '')}*` + 当前调用方自身包名默认受保护。", "",
    ])
    return out
