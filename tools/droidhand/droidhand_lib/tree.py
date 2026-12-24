# SPDX-License-Identifier: Apache-2.0
"""UI tree fetching, uiautomator priv fallback, local transforms, and display formatting."""

from __future__ import annotations

import os
import secrets
import subprocess
import sys
import time
import urllib.parse
import xml.etree.ElementTree as ET

from . import priv as dh_priv
from .client import (
    UIA_BLOCKED_PACKAGES,
    UIA_IME_HINTS,
    Client,
    capture_last_result,
    check_result,
    is_host_package,
    is_protected_package,
    is_uia_blocked_package,
    print_json,
    redact_secrets,
)
from .vscreen import display_size as vs_display_size
from .vscreen import vscreen_diagnosis


def parse_uia_bounds(value: str) -> list[int]:
    """把 uiautomator 的 "[l,t][r,b]" 解析成 [l, t, r, b]。"""
    try:
        left_top, right_bottom = value.split("][")
        left, top = left_top.lstrip("[").split(",")
        right, bottom = right_bottom.rstrip("]").split(",")
        return [int(left), int(top), int(right), int(bottom)]
    except Exception:
        return [0, 0, 0, 0]


def _extract_uia_nodes(root, package_filter: str, raw: bool, limit: int):
    for element in root.iter("node"):
        pkg = element.get("package", "")
        if is_protected_package(pkg):
            return None, None, None, None, pkg

    nodes, lines, packages, all_packages = [], [], [], []
    for element in root.iter("node"):
        pkg = element.get("package", "")
        if pkg and pkg not in all_packages:
            all_packages.append(pkg)
        if is_host_package(pkg):
            continue
        if package_filter:
            if pkg != package_filter:
                continue
        elif not raw:
            if is_uia_blocked_package(pkg):
                continue
            if any(hint in pkg.lower() for hint in UIA_IME_HINTS):
                continue
        if pkg and pkg not in packages:
            packages.append(pkg)

        password = element.get("password") == "true"
        text = "" if password else element.get("text", "")
        desc = "" if password else element.get("content-desc", "")
        label = "[PASSWORD]" if password else (text or desc)
        class_name = element.get("class", "")
        short_class = class_name.rsplit(".", 1)[-1] if class_name else ""
        view = element.get("resource-id", "")
        view = view.rsplit("/", 1)[-1] if view else ""
        clickable = element.get("clickable") == "true"
        long_clickable = element.get("long-clickable") == "true"
        editable = "EditText" in class_name or "AutoCompleteTextView" in class_name
        scrollable = element.get("scrollable") == "true"
        checkable = element.get("checkable") == "true"
        checked = element.get("checked") == "true"
        selected = element.get("selected") == "true"
        enabled = element.get("enabled", "true") == "true"
        bounds = parse_uia_bounds(element.get("bounds", ""))
        width = max(0, bounds[2] - bounds[0])
        height = max(0, bounds[3] - bounds[1])
        actionable = clickable or long_clickable or editable or scrollable or checkable
        if not raw and not (label or actionable):
            continue

        center = [bounds[0] + width // 2, bounds[1] + height // 2]
        item = {"id": len(nodes) + 1, "window": 0, "pkg": pkg, "bounds": bounds, "center": center}
        if text:
            item["text"] = text
        if desc:
            item["desc"] = desc
        if short_class:
            item["class"] = short_class
        if view:
            item["view"] = view
        for flag_name, flag_val in (
            ("clickable", clickable), ("long_clickable", long_clickable),
            ("editable", editable), ("scrollable", scrollable),
        ):
            if flag_val:
                item[flag_name] = True
        if checkable:
            item["checkable"] = True
            item["checked"] = checked
        if selected:
            item["selected"] = True
        if not enabled:
            item["enabled"] = False
        if password:
            item["password"] = True
        nodes.append(item)
        lines.append(format_tree_node_line(item, multi=False, norm=False))
        if len(nodes) >= limit:
            break
    return nodes, lines, packages, all_packages, ""


def uia_tree(package_filter: str = "", raw: bool = False, limit: int = 400, *,
             which_fn=None, run_fn=None) -> dict:
    """用 priv + uiautomator dump 抓一份原始 XML，作为无障碍节点过少时的兜底。

    XML 只写到 /data/local/tmp 并通过 priv cat 读回，读完立即删除；不落地到共享目录。
    """
    if is_protected_package(package_filter):
        return {"ok": False, "error": "protected_package_blocked",
                "package": package_filter,
                "hint": "受保护应用窗口（支付/银行/2FA/密码/授权）禁止读取"}
    binary = dh_priv.priv_binary(which_fn)
    if binary is None:
        return {"ok": False, "error": "priv_not_available",
                "hint": "当前环境没有 priv（Shizuku）；请在 cccodroid 设置里启用 Shizuku"}
    xml_path = f"/data/local/tmp/droidhand-uia-{os.getpid()}-{secrets.token_hex(6)}.xml"
    started = time.monotonic()
    dump, cat = None, None
    try:
        try:
            dump = dh_priv.run_priv_raw(
                ["uiautomator", "dump", xml_path], timeout=30, text=True, binary=binary, run_fn=run_fn
            )
        except FileNotFoundError:
            return {"ok": False, "error": "priv_not_available"}
        except subprocess.TimeoutExpired:
            return {"ok": False, "error": "uiautomator_timeout",
                    "hint": "uiautomator dump 超过 30 秒；可稍后重试或改用 shot + 坐标 tap"}

        if dh_priv.priv_denied(dump):
            return {"ok": False, "error": "priv_denied", "detail": dh_priv.priv_denied_hint()}

        try:
            cat = dh_priv.run_priv_raw(
                ["cat", xml_path], timeout=20, text=False, binary=binary, run_fn=run_fn
            )
        except FileNotFoundError:
            return {"ok": False, "error": "priv_not_available"}
        except subprocess.TimeoutExpired:
            return {"ok": False, "error": "uiautomator_read_timeout",
                    "hint": "读取 dump 文件超时；可重试或改用 shot + 坐标 tap"}

        if dh_priv.priv_denied(cat):
            return {"ok": False, "error": "priv_denied", "detail": dh_priv.priv_denied_hint()}
    finally:
        try:
            dh_priv.run_priv_raw(["rm", "-f", xml_path], timeout=10, text=False, binary=binary, run_fn=run_fn)
        except Exception:
            pass  # best-effort cleanup of temp uiautomator XML in /data/local/tmp

    if dump.returncode != 0 or cat.returncode != 0 or not cat.stdout:
        detail = redact_secrets(dump.stderr or dump.stdout or "").strip()[:300]
        return {"ok": False, "error": "uiautomator_dump_failed", "detail": detail,
                "hint": "确认 Shizuku 已启动并授权；或改用 shot + 坐标 tap"}

    try:
        root = ET.fromstring(cat.stdout)
    except ET.ParseError as exc:
        return {"ok": False, "error": "uiautomator_xml_invalid", "detail": str(exc)}

    nodes, lines, packages, all_packages, blocked_pkg = _extract_uia_nodes(root, package_filter, raw, limit)
    if blocked_pkg:
        return {"ok": False, "error": "protected_package_blocked",
                "package": blocked_pkg,
                "hint": "受保护应用窗口（支付/银行/2FA/密码/授权）禁止读取"}

    took_ms = int((time.monotonic() - started) * 1000)
    if not nodes:
        only_own = all_packages and all(
            is_uia_blocked_package(p) or any(h in p.lower() for h in UIA_IME_HINTS)
            for p in all_packages
        )
        result = {"ok": False,
                  "error": "uiautomator_only_system_windows" if only_own else "uiautomator_empty",
                  "captured_packages": [p for p in all_packages if not is_protected_package(p)],
                  "detail": redact_secrets(dump.stdout or dump.stderr or "").strip()[:300]}
        result["hint"] = (
            "uiautomator 只抓到自身/系统浮窗；把宿主应用切到后台，或直接以无障碍 tree / shot + 坐标 tap 为准"
            if only_own else
            "检查屏幕是否亮着、是否有应用在前台；微信当前版本可能对无障碍隐藏节点，直接改用 shot + 坐标 tap"
        )
        return result
    return {
        "ok": True,
        "package": packages[0] if packages else (package_filter or ""),
        "packages": packages,
        "windowCount": 0,
        "windows": [],
        "raw": raw,
        "count": len(nodes),
        "truncated": len(nodes) >= limit,
        "nodes": nodes,
        "text": "\n".join(lines) + "\n",
        "source": "uiautomator",
        "took_ms": took_ms,
    }


def low_node_hint(count: int) -> None:
    if count >= 5:
        return
    print(f"提示：仅 {count} 个节点；可试 tree --raw / --fallback-uia，"
          "微信改 shot --grid + tap。", file=sys.stderr)


def brief_tree_text(text: str) -> str:
    """精简读屏输出：去掉区域，保留编号/文字/中心与动作标记。"""
    lines = []
    for line in (text or "").splitlines():
        cut = line.find(" 区域=(")
        if cut >= 0:
            line = line[:cut]
        lines.append(line)
    return "\n".join(lines) + ("\n" if lines else "")


def is_actionable_node(item: dict) -> bool:
    return bool(
        item.get("clickable")
        or item.get("long_clickable")
        or item.get("editable")
        or item.get("scrollable")
        or item.get("checkable")
    )


def px_to_norm(value: int, size: int) -> int:
    if size <= 1:
        return 0
    return min(1000, max(0, round(value * 1000 / (size - 1))))


def tree_screen_size(client: Client, result: dict, display: int, *, display_size_fn=None):
    screen = result.get("screen")
    if isinstance(screen, (list, tuple)) and len(screen) >= 2:
        try:
            w, h = int(screen[0]), int(screen[1])
            if w > 0 and h > 0:
                return w, h
        except (TypeError, ValueError):
            pass  # malformed screen tuple falls back to live display_size
    size_fn = display_size_fn or vs_display_size
    return size_fn(client, display)


def format_tree_node_line(item: dict, multi: bool = False, norm: bool = False) -> str:
    index = item.get("id", "?")
    line = f"[{index}]"
    if multi and item.get("window") is not None:
        line += f"[w{item['window']}]"
    label = item.get("text") or item.get("desc") or ""
    if item.get("password") and not label:
        label = "[PASSWORD]"
    if label:
        clean_label = str(label).replace("\n", " ").replace('"', "'")
        line += f' "{clean_label}"'
    agg = item.get("agg") or ""
    if agg:
        clean_agg = str(agg).replace("\n", " ").replace('"', "'")
        line += f' 子文本="{clean_agg}"'
    if item.get("clickable"):
        line += " 可点击"
    if item.get("long_clickable"):
        line += " 可长按"
    if item.get("editable"):
        line += " 可输入"
    if item.get("scrollable"):
        line += " 可滚动"
    if item.get("checkable"):
        line += " 已勾选" if item.get("checked") else " 未勾选"
    if item.get("selected"):
        line += " 已选中"
    if item.get("enabled") is False:
        line += " 已禁用"
    if item.get("visible") is False:
        line += " 不可见"
    if item.get("area") is False:
        line += " 无面积"
    if norm and item.get("norm_center") and item.get("norm_bounds"):
        center = item["norm_center"]
        bounds = item["norm_bounds"]
    else:
        center = item.get("center") or [0, 0]
        bounds = item.get("bounds") or [0, 0, 0, 0]
    line += (f" 中心=({center[0]},{center[1]})"
             f" 区域=({bounds[0]},{bounds[1]},{bounds[2]},{bounds[3]})")
    return line


def apply_tree_transforms(client: Client, result: dict, args, display: int, *,
                          display_size_fn=None) -> dict:
    if not result.get("ok"):
        return result
    want_norm = bool(getattr(args, "norm", False))
    want_actionable = bool(getattr(args, "actionable", False))
    nodes = result.get("nodes")
    if not isinstance(nodes, list):
        return result

    transformed = dict(result)
    already_actionable = bool(result.get("actionable_only"))
    if want_actionable and not already_actionable:
        nodes = [dict(n) for n in nodes if is_actionable_node(n)]
        transformed["nodes"] = nodes
        transformed["count"] = len(nodes)
        transformed["actionable_only"] = True
    else:
        nodes = [dict(n) for n in nodes]
        transformed["nodes"] = nodes
        if want_actionable:
            transformed["actionable_only"] = True

    need_local_norm = want_norm and any(
        not (isinstance(item.get("norm_center"), (list, tuple))
             and isinstance(item.get("norm_bounds"), (list, tuple)))
        for item in nodes
    )
    if want_norm:
        if need_local_norm:
            width, height = tree_screen_size(client, transformed, display, display_size_fn=display_size_fn)
            for item in nodes:
                center = item.get("center")
                if not isinstance(item.get("norm_center"), (list, tuple)) \
                        and isinstance(center, (list, tuple)) and len(center) >= 2:
                    item["norm_center"] = [px_to_norm(int(center[0]), width), px_to_norm(int(center[1]), height)]
                bounds = item.get("bounds")
                if not isinstance(item.get("norm_bounds"), (list, tuple)) \
                        and isinstance(bounds, (list, tuple)) and len(bounds) >= 4:
                    item["norm_bounds"] = [
                        px_to_norm(int(bounds[0]), width), px_to_norm(int(bounds[1]), height),
                        px_to_norm(int(bounds[2]), width), px_to_norm(int(bounds[3]), height),
                    ]
        transformed["norm"] = True

    if (want_actionable and not already_actionable) or need_local_norm or (
            (want_actionable or want_norm) and not transformed.get("text")):
        multi = bool(transformed.get("multiWindow"))
        lines = [format_tree_node_line(item, multi=multi, norm=want_norm) for item in nodes]
        transformed["text"] = ("\n".join(lines) + "\n") if lines else ""
    return transformed


def cmd_tree(client: Client, args, *, uia_tree_fn=None, display_size_fn=None, diagnose_fn=None) -> int:
    display = getattr(args, "display", 0)
    want_norm = bool(getattr(args, "norm", False))
    want_actionable = bool(getattr(args, "actionable", False))
    want_compact = bool(getattr(args, "compact", False))
    want_brief = bool(getattr(args, "brief", False))
    want_important = bool(getattr(args, "important", False))
    diff_from = getattr(args, "diff_from", None)
    params = [f"limit={args.limit}", f"depth={args.depth}"]
    if display > 0:
        params.append(f"display={display}")
    if args.package:
        params.append("package=" + urllib.parse.quote(args.package))
    if args.raw:
        params.append("raw=1")
    if want_norm:
        params.append("norm=1")
    if want_actionable:
        params.append("actionable=1")
    if want_brief:
        params.append("brief=1")
    if want_compact:
        params.append("compact=1")
    if want_important:
        params.append("important=1")
    if diff_from is not None:
        params.append(f"diff_from={int(diff_from)}")
    if not (args.json or want_norm or want_actionable or want_compact):
        # 非 JSON 且不需要 norm/actionable/compact 时，只需要 text；不再让服务端构造完整 nodes 数组。
        params.append("text_only=1")
    result = client.json("/screen/tree?" + "&".join(params))
    used_uia = False
    need_fallback = (display <= 0 and args.fallback_uia
                     and (not result.get("ok") or result.get("count", 0) < 5))
    if display > 0 and args.fallback_uia and not result.get("ok"):
        print("提示：uiautomator 不支持指定副屏；--fallback-uia 在 --display 下已跳过。",
              file=sys.stderr)
    if need_fallback:
        uia_fn = uia_tree_fn or uia_tree
        uia_res = uia_fn(args.package, args.raw, args.limit)
        if (uia_res.get("ok")
                or not result.get("ok")
                or uia_res.get("error") == "protected_package_blocked"):
            result = uia_res
            used_uia = bool(uia_res.get("ok"))
        else:
            result = dict(result)
            result["uia_fallback_error"] = uia_res.get("error", "uiautomator_failed")
            if uia_res.get("detail"):
                result["uia_fallback_detail"] = uia_res["detail"]
    result.setdefault("source", "accessibility")
    result = apply_tree_transforms(client, result, args, display, display_size_fn=display_size_fn)
    capture_last_result(args, result)

    if args.json:
        print_json(result)
        if not used_uia and result.get("ok"):
            low_node_hint(result.get("count", 0))
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result, client, display, diagnose_fn=diagnose_fn or vscreen_diagnosis)
    if want_compact and result.get("compact_text") is not None:
        text = result.get("compact_text", "")
    else:
        text = result.get("text", "")
        if want_brief:
            text = brief_tree_text(text)
    if text:
        print(text, end="" if text.endswith("\n") else "\n")
    else:
        print("（没有可读节点）")
    window_count = result.get("windowCount") or 0
    window_part = f" · {window_count} 个窗口" if window_count else ""
    source_part = " · uiautomator 兜底" if result.get("source") == "uiautomator" else ""
    display_part = f" · display {display}" if display > 0 else ""
    rev_part = f" · rev={result['rev']}" if result.get("rev") is not None else ""
    print(f"-- {result.get('package', '')} · {result.get('count', 0)} 个节点"
          f"{window_part}{source_part}{display_part}{rev_part} · {result.get('took_ms', '?')} ms"
          + (" · 已截断" if result.get("truncated") else ""))
    if not used_uia:
        low_node_hint(result.get("count", 0))
    return 0
