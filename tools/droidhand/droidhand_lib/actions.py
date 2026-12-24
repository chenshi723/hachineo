# SPDX-License-Identifier: Apache-2.0
"""Write/interaction CLI commands and shared target/option helpers for DroidHand."""

from __future__ import annotations

import base64
import json
import mimetypes
import os
import re
import sys
import time

from . import priv as dh_priv
from .client import (
    Client,
    capture_last_result,
    check_result,
    die,
    print_json,
    redact_secrets,
)
from .vscreen_state import display_size as vs_display_size
from .vscreen_state import vscreen_diagnosis


def add_wait(payload: dict, args) -> dict:
    seconds = float(getattr(args, "wait", 0) or 0)
    if seconds > 0:
        payload["wait_ms"] = int(seconds * 1000)
    return payload


def add_display_options(parser) -> None:
    # 用 None 区分“未指定”与显式 --display 0（主屏），保证显式值优先。
    parser.add_argument("--display", type=int, default=None,
                        help="目标显示，0=主屏（显式给出时优先于 --vscreen）")
    parser.add_argument("--vscreen", action="store_true",
                        help="自动使用当前虚拟屏的 display_id（显式 --display 优先）")


def add_write_action_options(parser, include_ref: bool = False, include_wait: bool = True) -> None:
    add_display_options(parser)
    parser.add_argument("--observe", choices=["auto", "diff", "full", "visual", "none"], default=None,
                        help="动作后单轮闭环观察模式")
    parser.add_argument("--policy", choices=["normal", "safe"], default=None,
                        help="安全策略（safe 对高危动作要求确认令牌）")
    parser.add_argument("--dry-run", action="store_true", help="仅预览目标区域并截图，不执行真实动作")
    parser.add_argument("--confirm-token", default="", help="30s 单次有效的 L2 高危确认令牌")
    if include_ref:
        parser.add_argument("--ref", default="", help="紧凑节点句柄（如 @e5）")
        parser.add_argument("--rev", type=int, default=None, help="期望快照版本号")
        parser.add_argument("--sig", default="", help="期望元素指纹 sig（防误触）")
    if include_wait:
        parser.add_argument("--wait", type=float, default=0,
                            help="动作后额外等待秒数（透传 wait_ms，服务端最多 3s）")


def apply_write_options(payload: dict, args, include_ref: bool = False) -> dict:
    observe = getattr(args, "observe", None)
    if observe:
        payload["observe"] = observe
    policy = getattr(args, "policy", None)
    if policy:
        payload["policy"] = policy
    if getattr(args, "dry_run", False):
        payload["dry_run"] = True
    confirm_token = getattr(args, "confirm_token", "") or ""
    if confirm_token:
        payload["confirm_token"] = confirm_token
    if include_ref:
        ref = getattr(args, "ref", "") or ""
        if ref:
            payload["ref"] = ref
        rev = getattr(args, "rev", None)
        if rev is not None:
            payload["rev"] = int(rev)
        sig = getattr(args, "sig", "") or ""
        if sig:
            payload["sig"] = sig
    add_wait(payload, args)
    return payload


def validate_norm_coords(values, axis_names=None) -> tuple:
    """在发起任何 HTTP 请求前校验 0-1000 归一化坐标范围。"""
    out = []
    for index, raw in enumerate(values):
        try:
            val = int(raw)
        except (TypeError, ValueError):
            die(f"--norm 坐标必须为整数（收到 {raw}）", code=2, error="invalid_arguments")
        axis = (axis_names[index] if axis_names and index < len(axis_names)
                else ("X" if index % 2 == 0 else "Y"))
        if val < 0 or val > 1000:
            die(f"--norm {axis} 坐标必须在 0-1000 之间（收到 {val}）",
                code=2, error="invalid_arguments")
        out.append(val)
    return tuple(out)


def norm_to_pixels(value: int, size: int, axis: str) -> int:
    """0-1000 归一化坐标换算成像素；1000 对应最后一行/列。"""
    if value < 0 or value > 1000:
        die(f"--norm {axis} 坐标必须在 0-1000 之间（收到 {value}）")
    return min(size - 1, max(0, round(value * (size - 1) / 1000)))


def resolve_norm(client: Client, values, display: int = 0, *, display_size_fn=None) -> tuple:
    """把成对的归一化坐标 (x1,y1,x2,y2...) 换成真实像素（副屏用自身分辨率）。"""
    validate_norm_coords(values)
    size_fn = display_size_fn or vs_display_size
    width, height = size_fn(client, display)
    result = []
    for index, value in enumerate(values):
        result.append(norm_to_pixels(value, width, "X") if index % 2 == 0 else norm_to_pixels(value, height, "Y"))
    return tuple(result)


def print_observation(obs: dict) -> None:
    if not isinstance(obs, dict):
        return
    print(f"  [observe={obs.get('mode', '')} rev={obs.get('rev', '?')} "
          f"tier={obs.get('tier', 0)} pkg={obs.get('package', '')}]")
    if obs.get("compact_text"):
        for line in str(obs["compact_text"]).splitlines()[:20]:
            print(f"    {line}")
    elif obs.get("diff"):
        for item in (obs.get("diff") or [])[:15]:
            print(f"    {item}")


def _emit_write_result(client: Client, args, result: dict, display: int, ok_line: str, diagnose_fn=None) -> int:
    capture_last_result(args, result)
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result, client, display, diagnose_fn=diagnose_fn or vscreen_diagnosis)
    print(ok_line)
    if result.get("observation"):
        print_observation(result["observation"])
    return 0


def cmd_launch(client: Client, args, *, diagnose_fn=None) -> int:
    payload = {"name": args.query}
    display = getattr(args, "display", 0)
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = client.json("/app/launch", "POST", payload)
    suffix = f" · display {display}" if display > 0 else ""
    line = f"已打开 {result.get('label')} ({result.get('package')}){suffix}"
    return _emit_write_result(client, args, result, display, line, diagnose_fn=diagnose_fn)


def build_target_payload(client: Client, args) -> dict:
    payload = {"exact": bool(getattr(args, "exact", False)), "index": getattr(args, "index", 0)}
    display = getattr(args, "display", 0)
    if display > 0:
        payload["display"] = display
    if getattr(args, "package", None):
        payload["package"] = args.package
    if getattr(args, "raw", False):
        payload["raw"] = True
    xy = getattr(args, "xy", None)
    ref = getattr(args, "ref", "") or ""
    if xy:
        if len(xy) != 2:
            die("坐标必须成对给出：tap X Y")
        if getattr(args, "norm", False):
            x, y = validate_norm_coords(xy, ("X", "Y"))
            payload["x"], payload["y"], payload["norm"] = x, y, True
        else:
            payload["x"], payload["y"] = xy[0], xy[1]
    elif ref:
        payload["ref"] = ref
    elif getattr(args, "text", None):
        payload["text"] = args.text
    elif getattr(args, "desc", None):
        payload["desc"] = args.desc
    else:
        die("请给出坐标 X Y，或用 --ref / --text / --desc 指定目标")
    anchor = getattr(args, "anchor", "") or ""
    if anchor:
        payload["anchor"] = anchor
    apply_write_options(payload, args, include_ref=True)
    return payload


def cmd_tap(client: Client, args, *, diagnose_fn=None) -> int:
    endpoint = "/screen/longpress" if args.long else "/screen/tap"
    payload = build_target_payload(client, args)
    result = client.json(endpoint, "POST", payload)
    display = getattr(args, "display", 0)
    method = result.get("method", result.get("action", "tap"))
    target = result.get("text") or result.get("ref") or result.get("center") or ""
    suffix = f" · display {display}" if display > 0 else ""
    return _emit_write_result(client, args, result, display, f"OK {method} {target}{suffix}", diagnose_fn=diagnose_fn)


def blind_input(client: Client, text: str, x: int, y: int, auto: bool = False,
                tap_first: bool = True, display: int = 0, *,
                priv_binary_fn=None, run_priv_fn=None, sleep_fn=None, monotonic_fn=None) -> dict:
    """0 节点页面的盲贴：点坐标 → 写剪贴板 → KEYCODE_PASTE(279)。"""
    pbin = priv_binary_fn or dh_priv.priv_binary
    rpriv = run_priv_fn or dh_priv.run_priv
    sleep = sleep_fn or time.sleep
    mono = monotonic_fn or time.monotonic

    started = mono()
    if display <= 0 and pbin() is None:
        return {"ok": False, "error": "priv_not_available", "stage": "precheck",
                "detail": "当前环境没有 priv（Shizuku）", "method": "blind_paste",
                "coords": [x, y], "display": display, "clipboard_cleared": False,
                "hint": "主屏盲贴需要 Shizuku（priv）注入 KEYCODE_PASTE；请在宿主设置里启用 Shizuku"}
    result = {"method": "blind_paste", "auto": auto, "coords": [x, y], "display": display}
    if tap_first:
        payload = {"x": x, "y": y}
        if display > 0:
            payload["display"] = display
        tapped = client.json("/screen/tap", "POST", payload)
        if not tapped.get("ok"):
            tapped.setdefault("stage", "tap")
            tapped.setdefault("method", "blind_paste")
            tapped.setdefault("display", display)
            return tapped
        result["tapped"] = True
        sleep(0.6)

    clipboard = client.json("/clipboard", "POST", {"text": text})
    if not clipboard.get("ok"):
        clipboard.setdefault("stage", "clipboard")
        clipboard.setdefault("method", "blind_paste")
        clipboard.setdefault("display", display)
        return clipboard
    result["clipboard_chars"] = clipboard.get("chars", len(text))

    success, paste_method, detail, fallback = False, "blind_paste", "", None
    if pbin() is None:
        if display > 0:
            fallback = client.json("/screen/key", "POST", {"key": "paste", "display": display})
            if fallback.get("ok"):
                success, paste_method = True, "blind_paste_core"
                sleep(0.35)
        if not success:
            detail = "当前环境没有 priv（Shizuku）"
    else:
        paste_argv = ["/system/bin/input"] + (["-d", str(display)] if display > 0 else []) + ["keyevent", "279"]
        pasted, paste_error = None, ""
        try:
            pasted = rpriv(paste_argv, timeout=10)
        except RuntimeError as exc:
            paste_error = str(exc)

        if pasted is not None and pasted.returncode == 0 and not dh_priv.priv_denied(pasted):
            success = True
            sleep(0.45)
        else:
            if display > 0:
                fallback = client.json("/screen/key", "POST", {"key": "paste", "display": display})
                if fallback.get("ok"):
                    success, paste_method = True, "blind_paste_core"
                    sleep(0.35)
            if not success:
                detail = paste_error
                if pasted is not None:
                    detail = redact_secrets(pasted.stderr or pasted.stdout or "").strip()[:300]
                    if dh_priv.priv_denied(pasted):
                        detail = dh_priv.priv_denied_hint()

    cleared = False
    try:
        cleared = bool(client.json("/clipboard", "POST", {"text": ""}).get("ok"))
    except Exception:
        cleared = False  # best-effort clipboard scrub after blind paste
    result["clipboard_cleared"] = cleared

    if success:
        result.update({"ok": True, "chars": len(text), "method": paste_method,
                       "took_ms": int((mono() - started) * 1000)})
        return result
    if fallback is not None and not fallback.get("ok"):
        detail = fallback.get("error") or detail
    error = "priv_not_available" if pbin() is None else "paste_key_failed"
    return {"ok": False, "error": error, "stage": "paste", "detail": detail,
            "method": "blind_paste", "coords": [x, y], "display": display,
            "clipboard_cleared": cleared, "hint": "确认 Shizuku 已授权；或手动长按输入框选择粘贴"}


def _build_blind_payload(text: str, x, y, display: int, tap: bool, norm_used: bool, args) -> dict:
    payload = {"text": text, "display": display, "tap": tap}
    if x is not None and y is not None:
        payload["x"], payload["y"] = x, y
    if norm_used:
        payload["norm"] = True
    if getattr(args, "submit", False):
        payload["submit"] = True
    if getattr(args, "restore_clipboard", False):
        payload["restore_clipboard"] = True
    return apply_write_options(payload, args, include_ref=True)


def _cmd_input_blind(client: Client, args, text: str, x, y, norm_used: bool, display: int,
                     *, blind_fn, priv_binary_fn, display_size_fn, sleep_fn, diagnose_fn) -> int:
    ref = getattr(args, "ref", "") or ""
    if (x is None or y is None) and not ref:
        die("--blind 需要同时给出 --x 和 --y（或 --ref；归一化坐标请再加 --norm）")
    payload = _build_blind_payload(text, x, y, display, not args.no_tap, norm_used, args)
    result = client.json("/screen/blind_input", "POST", payload)
    if display > 0:
        if not result.get("ok") and result.get("error") == "not_found" and x is not None and y is not None:
            px, py = resolve_norm(client, (x, y), display, display_size_fn=display_size_fn) if norm_used else (x, y)
            result = blind_fn(client, text, px, py, auto=False, tap_first=not args.no_tap, display=display)
    elif not result.get("ok") and result.get("error") in ("priv_required", "not_found"):
        if x is None or y is None:
            if not args.no_tap:
                result = {"ok": False, "error": "blind_input_requires_coordinates", "stage": "precheck",
                          "display": 0, "hint": "主屏盲贴需要 --x 和 --y 坐标（或启用内置输入法）"}
            else:
                result = blind_fn(client, text, 0, 0, auto=False, tap_first=False, display=0)
        elif priv_binary_fn() is None:
            result = blind_fn(client, text, x, y, auto=False, tap_first=not args.no_tap, display=0)
        else:
            px, py = resolve_norm(client, (x, y), 0, display_size_fn=display_size_fn) if norm_used else (x, y)
            result = blind_fn(client, text, px, py, auto=False, tap_first=not args.no_tap, display=0)

    result["norm"] = norm_used
    if result.get("ok"):
        result["norm_coords"] = [args.x, args.y] if norm_used else None
        if getattr(args, "wait", 0) and args.wait > 0 and "observation" not in result:
            sleep_fn(args.wait)
    where = f"display {display}" if display > 0 else "主屏"
    line = (f"OK 已盲贴 {result.get('chars', len(text))} 个字符"
            f"（{where} 坐标 {x},{y}，method={result.get('method', 'blind_paste')}）"
            + ("；剪贴板已清空" if result.get("clipboard_cleared") else ""))
    return _emit_write_result(client, args, result, display, line, diagnose_fn=diagnose_fn)


def cmd_input(client: Client, args, *, blind_fn=None, priv_binary_fn=None,
              display_size_fn=None, sleep_fn=None, diagnose_fn=None) -> int:
    text, x, y = args.text, args.x, args.y
    norm_used, display = bool(args.norm), getattr(args, "display", 0)
    bfn = blind_fn or blind_input
    pbin = priv_binary_fn or dh_priv.priv_binary
    slp = sleep_fn or time.sleep

    if args.norm:
        if x is None or y is None:
            if args.blind:
                die("--blind 与 --norm 需要同时给出 --x 和 --y")
            if x is not None or y is not None:
                die("--norm 需要同时给出 --x 和 --y")
        else:
            x, y = validate_norm_coords((x, y), ("X", "Y"))

    if args.blind:
        return _cmd_input_blind(
            client, args, text, x, y, norm_used, display,
            blind_fn=bfn, priv_binary_fn=pbin, display_size_fn=display_size_fn,
            sleep_fn=slp, diagnose_fn=diagnose_fn,
        )

    payload = {"text": text}
    if display > 0:
        payload["display"] = display
    if x is not None and y is not None:
        payload["x"], payload["y"], payload["tap"] = x, y, not args.no_tap
        if norm_used:
            payload["norm"] = True
    if args.package:
        payload["package"] = args.package
    if args.raw:
        payload["raw"] = True
    for flag in ("submit", "restore_clipboard", "clear"):
        if getattr(args, flag, False):
            payload[flag] = True
    apply_write_options(payload, args, include_ref=True)
    result = client.json("/screen/input", "POST", payload)
    result["norm"] = norm_used

    if not result.get("ok") and result.get("error") == "no_editable_field" and x is not None and y is not None:
        print("无障碍没有找到输入框，自动改用剪贴板盲贴…", file=sys.stderr)
        tap_first = (not args.no_tap) and not bool(result.get("tapped"))
        if display > 0:
            b_payload = _build_blind_payload(text, x, y, display, tap_first, norm_used, args)
            blind = client.json("/screen/blind_input", "POST", b_payload)
            if not blind.get("ok") and blind.get("error") == "not_found":
                px, py = resolve_norm(client, (x, y), display, display_size_fn=display_size_fn) if norm_used else (x, y)
                blind = bfn(client, text, px, py, auto=True, tap_first=tap_first, display=display)
        else:
            px, py = resolve_norm(client, (x, y), display, display_size_fn=display_size_fn) if norm_used else (x, y)
            blind = bfn(client, text, px, py, auto=True, tap_first=tap_first, display=display)
        blind["norm"] = norm_used
        blind["fallback_from"] = "no_editable_field"
        if blind.get("ok"):
            result = blind
            if getattr(args, "wait", 0) and args.wait > 0 and "observation" not in result:
                slp(args.wait)
        else:
            blind["original_error"] = result.get("error")
            result = blind

    where = f" · display {display}" if display > 0 else ""
    if result.get("method") in ("blind_paste", "blind_paste_core"):
        line = f"OK 已盲贴 {result.get('chars', len(text))} 个字符（坐标 {x},{y}，自动兜底{where}）"
    else:
        line = (f"OK 已输入 {result.get('chars', len(text))} 个字符"
                f"（{result.get('class', 'EditText')}，method={result.get('method', 'set_text')}{where}）")
    return _emit_write_result(client, args, result, display, line, diagnose_fn=diagnose_fn)


def cmd_swipe(client: Client, args, *, diagnose_fn=None) -> int:
    display = getattr(args, "display", 0)
    coords = validate_norm_coords((args.x1, args.y1, args.x2, args.y2), ("X1", "Y1", "X2", "Y2")) if args.norm else (args.x1, args.y1, args.x2, args.y2)
    payload = {"x1": coords[0], "y1": coords[1], "x2": coords[2], "y2": coords[3], "duration": args.duration}
    if args.norm:
        payload["norm"] = True
    if getattr(args, "curve", None) is not None:
        payload["curve"] = float(args.curve)
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = client.json("/screen/swipe", "POST", payload)
    suffix = f" · display {display}" if display > 0 else ""
    return _emit_write_result(client, args, result, display, f"OK 滑动 {args.duration} ms{suffix}", diagnose_fn=diagnose_fn)


def cmd_key(client: Client, args, *, diagnose_fn=None) -> int:
    display = getattr(args, "display", 0)
    payload = {"key": args.key}
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = client.json("/screen/key", "POST", payload)
    suffix = f" · display {display}" if display > 0 else ""
    return _emit_write_result(client, args, result, display, f"OK 按键 {result.get('key', args.key)}{suffix}", diagnose_fn=diagnose_fn)


def cmd_open(client: Client, args, *, diagnose_fn=None) -> int:
    display, target = getattr(args, "display", 0), args.target
    payload = {"uri": target} if ("://" in target or re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*:", target)) else {"alias": target}
    if getattr(args, "package", ""):
        payload["package"] = args.package
    if getattr(args, "action", ""):
        payload["action"] = args.action
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = client.json("/intent/start", "POST", payload)
    suffix = f" · display {display}" if display > 0 else ""
    return _emit_write_result(client, args, result, display, f"OK 已拉起 {result.get('package', target)}{suffix}", diagnose_fn=diagnose_fn)


def cmd_shortcuts(client: Client, args, *, diagnose_fn=None) -> int:
    display, launch_id = getattr(args, "display", 0), getattr(args, "launch", "") or ""
    if launch_id:
        payload = {"package": args.package, "id": launch_id}
        if display > 0:
            payload["display"] = display
        apply_write_options(payload, args)
        result = client.json("/app/shortcut", "POST", payload)
        return _emit_write_result(client, args, result, display, f"OK 已触发快捷方式 {args.package}/{launch_id}", diagnose_fn=diagnose_fn)

    import urllib.parse
    result = capture_last_result(args, client.json("/app/shortcuts?package=" + urllib.parse.quote(args.package)))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result)
    items = result.get("shortcuts") or []
    for item in items:
        mark = " [blocked]" if item.get("blocked") else ""
        print(f"  {item.get('id', '')}  {item.get('label', '')}{mark}")
    print(f"共 {len(items)} 个快捷方式")
    return 0


def cmd_share(client: Client, args, *, diagnose_fn=None) -> int:
    display = getattr(args, "display", 0)
    file_path = os.path.abspath(args.file)
    if os.path.islink(args.file) or not os.path.isfile(file_path):
        die(f"分享目标必须是存在的普通文件：{args.file}", code=2, error="invalid_file")
    if os.path.getsize(file_path) > 32 * 1024 * 1024:
        die("分享文件不能超过 32MB", code=2, error="file_too_large")
    mime = getattr(args, "mime", "") or mimetypes.guess_type(file_path)[0] or "application/octet-stream"
    with open(file_path, "rb") as handle:
        raw_bytes = handle.read()
    payload = {"base64": base64.b64encode(raw_bytes).decode("ascii"),
               "filename": os.path.basename(file_path), "mime": mime}
    if getattr(args, "to", ""):
        payload["package"] = args.to
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = client.json("/intent/share", "POST", payload)
    return _emit_write_result(client, args, result, display, f"OK 已分享 {os.path.basename(file_path)} ({mime})", diagnose_fn=diagnose_fn)


def cmd_pinch(client: Client, args, *, diagnose_fn=None) -> int:
    display = getattr(args, "display", 0)
    coords = validate_norm_coords((args.cx, args.cy), ("CX", "CY")) if args.norm else (args.cx, args.cy)
    payload = {"cx": coords[0], "cy": coords[1], "duration": args.duration,
               "angle": float(getattr(args, "angle", 0.0) or 0.0)}
    if args.norm:
        payload["norm"] = True
    if getattr(args, "scale", None) is not None:
        payload["scale"] = float(args.scale)
    if getattr(args, "start_dist", None) is not None:
        payload["start_dist"] = int(args.start_dist)
    if getattr(args, "end_dist", None) is not None:
        payload["end_dist"] = int(args.end_dist)
    if "scale" not in payload and ("start_dist" not in payload or "end_dist" not in payload):
        die("pinch 需要指定 --scale F 或成对的 --start-dist / --end-dist")
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = client.json("/screen/pinch", "POST", payload)
    return _emit_write_result(client, args, result, display, f"OK 双指缩放 ({coords[0]},{coords[1]}) {args.duration} ms", diagnose_fn=diagnose_fn)


def cmd_drag(client: Client, args, *, diagnose_fn=None) -> int:
    display = getattr(args, "display", 0)
    coords = validate_norm_coords((args.x1, args.y1, args.x2, args.y2), ("X1", "Y1", "X2", "Y2")) if args.norm else (args.x1, args.y1, args.x2, args.y2)
    payload = {"x1": coords[0], "y1": coords[1], "x2": coords[2], "y2": coords[3],
               "hold_start": int(args.hold_start), "dwell_end": int(args.dwell_end), "duration": int(args.duration)}
    if args.norm:
        payload["norm"] = True
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = client.json("/screen/drag", "POST", payload)
    return _emit_write_result(client, args, result, display,
                              f"OK 拖拽 ({coords[0]},{coords[1]}) -> ({coords[2]},{coords[3]}) {args.duration} ms",
                              diagnose_fn=diagnose_fn)


def cmd_batch(client: Client, args, *, diagnose_fn=None) -> int:
    display = getattr(args, "display", 0)
    raw_spec = args.spec.strip()
    if raw_spec.startswith("{") or raw_spec.startswith("["):
        text = raw_spec
    else:
        try:
            with open(args.spec, "r", encoding="utf-8") as handle:
                text = handle.read()
        except OSError as exc:
            die(f"无法读取 batch 文件 {args.spec}（{exc}）", code=2, error="invalid_file")
    try:
        parsed = json.loads(text)
    except json.JSONDecodeError as exc:
        die(f"batch JSON 解析失败：{exc}", code=2, error="invalid_json")
    if isinstance(parsed, list):
        payload = {"steps": parsed}
    elif isinstance(parsed, dict):
        payload = dict(parsed)
    else:
        die("batch 必须是 JSON 对象或 steps 数组", code=2, error="invalid_json")

    if isinstance(payload.get("steps"), list):
        normalized_steps = []
        for raw_step in payload["steps"]:
            if isinstance(raw_step, dict):
                step = dict(raw_step)
                if not step.get("op") and step.get("action"):
                    step["op"] = step["action"]
                normalized_steps.append(step)
            else:
                normalized_steps.append(raw_step)
        payload["steps"] = normalized_steps

    if display > 0 and "display" not in payload:
        payload["display"] = display
    for flag in ("norm", "dry_run"):
        if getattr(args, flag, False):
            payload[flag] = True
    for attr in ("observe", "policy", "confirm_token"):
        val = getattr(args, attr, None)
        if val:
            payload[attr] = val
    if getattr(args, "continue_on_error", False):
        payload["stop_on_error"] = False
    elif getattr(args, "stop_on_error", False):
        payload["stop_on_error"] = True

    result = client.json("/screen/batch", "POST", payload)
    completed = result.get("completed", len(result.get("results") or []))
    return _emit_write_result(client, args, result, display, f"OK batch 完成 {completed} 步", diagnose_fn=diagnose_fn)
