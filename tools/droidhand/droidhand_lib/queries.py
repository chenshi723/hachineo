# SPDX-License-Identifier: Apache-2.0
"""Read/query, screenshot, notification, and kill-switch commands for DroidHand CLI."""

from __future__ import annotations

import base64
import sys
import time
import urllib.parse

from . import images as dh_images
from .actions import validate_norm_coords
from .client import (
    BridgeTransportError,
    Client,
    capture_last_result,
    check_result,
    die,
    header_int,
    header_str,
    print_json,
)
from .trace import is_sensitive_trace_data
from .vscreen_state import display_size as vs_display_size
from .vscreen_state import vscreen_diagnosis


def cmd_health(client: Client, args) -> int:
    result = capture_last_result(args, client.json("/health"))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result)
    screen = result.get("screen") or [0, 0]
    print("DroidHand 本地桥")
    print(f"  设备      {result.get('device', '?')}  (SDK {result.get('sdk', '?')})")
    print(f"  监听      http://127.0.0.1:{result.get('port', '?')}/")
    print(f"  无障碍    {'已连接' if result.get('accessibility') else '未连接'}")
    print(f"  屏幕      {screen[0]} x {screen[1]}")
    print(f"  版本      {result.get('version', '?')}")
    return 0


def cmd_apps(client: Client, args) -> int:
    query = f"?q={urllib.parse.quote(args.query)}" if args.query else ""
    if not args.all:
        query += ("&" if query else "?") + "launchable=1"
    result = capture_last_result(args, client.json("/apps" + query))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result)
    apps = result.get("apps") or []
    for app in apps:
        flags = [k for k in ("system", "launchable") if app.get(k)]
        print(f"{app.get('label', ''):<24} {app.get('package', ''):<45} {'/'.join(flags)}")
    print(f"共 {result.get('count', len(apps))} 个")
    return 0


def cmd_current(client: Client, args, *, diagnose_fn=None) -> int:
    display = getattr(args, "display", 0)
    path = "/screen/current" + (f"?display={display}" if display > 0 else "")
    result = capture_last_result(args, client.json(path))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result, client, display, diagnose_fn=diagnose_fn or vscreen_diagnosis)
    screen = result.get("screen") or [0, 0]
    display_out = result.get("display", 0)
    print(f"前台应用  {result.get('package', '?')}")
    print(f"窗口类    {result.get('activity', '')}")
    if display_out:
        print(f"显示      display {display_out} · {screen[0]} x {screen[1]}")
    else:
        print(f"屏幕      {screen[0]} x {screen[1]}")
    print(f"窗口数量  {result.get('windowCount', 0)}")
    print(f"输入焦点  {'是' if result.get('input_focused') else '否'}")
    return 0


def find_matches(client: Client, text: str, exact: bool = False, limit: int = 1,
                 package: str = "", raw: bool = False, display: int = 0) -> dict:
    path = f"/screen/find?text={urllib.parse.quote(text)}&exact={1 if exact else 0}&limit={max(1, limit)}"
    if display > 0:
        path += f"&display={display}"
    if package:
        path += "&package=" + urllib.parse.quote(package)
    if raw:
        path += "&raw=1"
    return client.json(path)


def cmd_find(client: Client, args, *, diagnose_fn=None) -> int:
    display = getattr(args, "display", 0)
    result = capture_last_result(
        args, find_matches(client, args.query, args.exact, args.limit, args.package, args.raw, display)
    )
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result, client, display, diagnose_fn=diagnose_fn or vscreen_diagnosis)
    for item in result.get("matches") or []:
        center = item.get("center") or ["?", "?"]
        text = item.get("text") or item.get("desc") or ""
        print(f"[{item.get('id')}] {text}  中心=({center[0]},{center[1]})  "
              f"{item.get('class', '')}  w{item.get('window', '-')} {item.get('package', '')}")
    print(f"共 {result.get('count', 0)} 个匹配")
    return 0


def cmd_wait(client: Client, args, *, sleep_fn=None, monotonic_fn=None) -> int:
    slp, mono = sleep_fn or time.sleep, monotonic_fn or time.monotonic
    display = getattr(args, "display", 0)
    text_q, desc_q = getattr(args, "text", "") or "", getattr(args, "desc", "") or ""
    gone, pkg_q = bool(getattr(args, "gone", False)), getattr(args, "package", "") or ""
    stable, stable_ms = bool(getattr(args, "stable", False)), int(getattr(args, "stable_ms", 400) or 400)
    any_q, exact, observe = getattr(args, "any", "") or "", bool(getattr(args, "exact", False)), getattr(args, "observe", None)

    if not (text_q or desc_q or pkg_q or stable or any_q):
        die("wait 需要至少指定一个条件：--text / --desc / --package / --stable / --any")
    if gone and not (text_q or desc_q or any_q):
        die("--gone 需要配合 --text / --desc / --any 使用")

    timeout, interval = max(0.0, float(args.timeout)), max(0.05, float(args.interval))
    started, attempts, last, server_wait_supported = mono(), 0, {}, True

    while True:
        attempts += 1
        elapsed = mono() - started
        remaining_ms = max(0, int((timeout - elapsed) * 1000))

        if server_wait_supported:
            chunk_ms = min(25000, max(1, remaining_ms)) if timeout > 0 else 1
            params = [f"timeout_ms={chunk_ms}"]
            if display > 0:
                params.append(f"display={display}")
            for key, val in (("text", text_q), ("desc", desc_q), ("package", pkg_q), ("any", any_q), ("observe", observe)):
                if val:
                    params.append(f"{key}=" + urllib.parse.quote(val))
            if gone:
                params.append("gone=1")
            if stable:
                params.extend(["stable=1", f"stable_ms={stable_ms}"])
            if exact:
                params.append("exact=1")
            try:
                result = client.json("/screen/wait?" + "&".join(params))
            except Exception as exc:
                result = {"ok": False, "error": "request_failed", "detail": str(exc)}
            last, err = result, result.get("error")
            if err == "not_found":
                server_wait_supported = False
                attempts -= 1
                continue
            if result.get("ok"):
                waited_ms = int(result.get("waited_ms", (mono() - started) * 1000))
                payload = dict(result)
                payload.setdefault("found", True)
                if text_q and "text" not in payload:
                    payload["text"] = text_q
                payload.setdefault("display", display)
                payload.update({"attempts": attempts, "waited_ms": waited_ms})
                capture_last_result(args, payload)
                if args.json:
                    print_json(payload)
                else:
                    cond = payload.get("matched_condition") or ("gone" if gone else "text")
                    val = payload.get("matched_value") or text_q or desc_q or pkg_q or any_q
                    print(f"OK 等待 {waited_ms / 1000:.1f}s 后满足 {cond}={val}（{attempts} 次）")
                return 0
            if err in ("unauthorized", "protected_package_blocked", "kill_switch_active"):
                break
            if (mono() - started) >= timeout:
                break
            if err != "wait_timeout":
                slp(min(interval, max(0.0, timeout - (mono() - started))))
            continue

        # 兼容旧服务端的客户端轮询兜底
        try:
            if pkg_q and not (text_q or desc_q or any_q):
                result = client.json("/screen/current" + (f"?display={display}" if display > 0 else ""))
                matched = bool(result.get("ok") and result.get("package") == pkg_q)
                match_item = result if matched else None
            else:
                q = text_q or desc_q or (any_q.split("|", 1)[0] if any_q else "")
                result = find_matches(client, q, exact, 1, pkg_q, False, display)
                matches = result.get("matches") or []
                matched = bool(result.get("ok") and (not matches if gone else bool(matches)))
                match_item = matches[0] if matches else None
            last = result
        except Exception as exc:
            result = last = {"ok": False, "error": "request_failed", "detail": str(exc)}
            matched, match_item = False, None

        if matched:
            waited_ms = int((mono() - started) * 1000)
            payload = {"ok": True, "found": not gone, "text": text_q, "display": display,
                       "attempts": attempts, "waited_ms": waited_ms}
            if match_item is not None:
                payload["match"] = match_item
            capture_last_result(args, payload)
            if args.json:
                print_json(payload)
            else:
                print(f"OK 等待 {waited_ms / 1000:.1f}s 后完成（{attempts} 次）")
            return 0
        if result.get("error") in ("unauthorized", "protected_package_blocked", "kill_switch_active"):
            break
        elapsed = mono() - started
        if elapsed >= timeout:
            break
        slp(min(interval, max(0.0, timeout - elapsed)))

    waited_ms = int((mono() - started) * 1000)
    last_error = last.get("error") or ("no_match" if last.get("ok") else "?")
    payload = {"ok": False, "error": "wait_timeout", "text": text_q, "display": display,
               "timeout": timeout, "attempts": attempts, "waited_ms": waited_ms, "last_error": last_error,
               "hint": "确认条件是否出现在当前页面；必要时先 scroll-find 或 tree --brief"}
    capture_last_result(args, payload)
    if args.json:
        print_json(payload)
    else:
        target_label = text_q or desc_q or pkg_q or any_q or ("stable" if stable else "")
        print(f"失败：wait_timeout（{timeout:.1f}s 内未满足“{target_label}”，{attempts} 次，last={last_error}）")
    return 1


def cmd_scroll_find(client: Client, args, *, display_size_fn=None, diagnose_fn=None, sleep_fn=None) -> int:
    display = getattr(args, "display", 0)
    size_fn = display_size_fn or vs_display_size
    diag_fn = diagnose_fn or vscreen_diagnosis
    slp = sleep_fn or time.sleep
    scrolls, last = 0, {}
    try:
        width, height = size_fn(client, display)
    except Exception as exc:
        err_obj = capture_last_result(args, {"ok": False, "error": "display_size_unavailable", "detail": str(exc)})
        return check_result(err_obj, client, display, json_mode=args.json, diagnose_fn=diag_fn)

    for attempt in range(args.max + 1):
        try:
            result = find_matches(client, args.query, args.exact, 1, args.package, False, display)
        except Exception as exc:
            result = {"ok": False, "error": "request_failed", "detail": str(exc)}
        last = result
        if result.get("ok") and result.get("matches"):
            item = result["matches"][0]
            payload = {"ok": True, "found": True, "text": args.query, "display": display,
                       "scrolls": scrolls, "attempts": attempt + 1, "match": item}
            capture_last_result(args, payload)
            if args.json:
                print_json(payload)
            else:
                center = item.get("center") or ["?", "?"]
                label = item.get("text") or item.get("desc") or args.query
                print(f"OK 滚动 {scrolls} 次后找到 {label} 中心=({center[0]},{center[1]})")
            return 0
        if scrolls >= args.max:
            break
        x = width // 2
        y1, y2 = (int(height * 0.72), int(height * 0.28)) if args.direction == "down" else (int(height * 0.28), int(height * 0.72))
        payload = {"x1": x, "y1": y1, "x2": x, "y2": y2, "duration": 400}
        if display > 0:
            payload["display"] = display
        try:
            swiped = client.json("/screen/swipe", "POST", payload)
        except BridgeTransportError as exc:
            err_obj = capture_last_result(args, exc.to_payload(client.base))
            return check_result(err_obj, client, display, json_mode=args.json, diagnose_fn=diag_fn)
        except Exception as exc:
            err_obj = capture_last_result(args, {"ok": False, "error": "swipe_failed", "detail": str(exc)})
            return check_result(err_obj, client, display, json_mode=args.json, diagnose_fn=diag_fn)
        if not swiped.get("ok"):
            swiped.setdefault("stage", "scroll")
            capture_last_result(args, swiped)
            return check_result(swiped, client, display, json_mode=args.json, diagnose_fn=diag_fn)
        scrolls += 1
        slp(0.35)

    last_error = last.get("error") or ("no_match" if last.get("ok") else "?")
    payload = {"ok": False, "error": "scroll_find_timeout", "text": args.query, "display": display,
               "scrolls": scrolls, "last_error": last_error,
               "hint": "已到 --max；可增大 --max、换 --direction，或先 tree --brief 看当前页面"}
    if isinstance(last, dict) and is_sensitive_trace_data(last):
        payload["error"] = last.get("error") or "protected_package_blocked"
        if last.get("package"):
            payload["package"] = last.get("package")
        payload["redacted"] = True
    capture_last_result(args, payload)
    if args.json:
        print_json(payload)
    else:
        print(f"失败：scroll_find_timeout（滚动 {scrolls} 次仍未找到“{args.query}”，last={last_error}）")
    return 1


def shot_meta(client: Client, args, out_size, stream=None, *, display_size_fn=None) -> None:
    display = getattr(args, "display", 0)
    size_fn = display_size_fn or vs_display_size
    try:
        screen_w, screen_h = size_fn(client, display)
    except Exception:
        screen_w, screen_h = 0, 0
    out_w, out_h = out_size or (0, 0)
    grid = " · 网格 0-1000（配合 --norm）" if args.grid else ""
    prefix = f"虚拟屏 display {display}" if display > 0 else "真实屏幕"
    print(f"-- {prefix} {screen_w}x{screen_h} · 输出图片 {out_w}x{out_h}{grid}", file=stream or sys.stdout)


def fetch_shot(client: Client, params, b64: bool = False, attempts: int = 4, *, sleep_fn=None):
    """截图请求；frame_not_ready 时短重试（1 次初始 + 3 次重试）。"""
    slp = sleep_fn or time.sleep
    last = None
    for index in range(attempts):
        if b64:
            result = client.json("/screen/shot?" + "&".join(params) + "&b64=1")
            if result.get("ok"):
                return result, None
        else:
            result, ctype = client.raw("/screen/shot?" + "&".join(params))
            if not isinstance(result, dict):
                return result, ctype
        last = result
        if result.get("error") != "frame_not_ready" or index >= attempts - 1:
            break
        slp(0.3 + 0.2 * index)
    return last, None


def parse_crop_arg(crop_str: str, norm: bool):
    if not crop_str:
        return None
    parts = [p.strip() for p in crop_str.split(",")]
    if len(parts) != 4:
        die("--crop 格式必须为 X1,Y1,X2,Y2", code=2, error="invalid_arguments")
    try:
        coords = tuple(int(p) for p in parts)
    except ValueError:
        die("--crop 坐标必须为整数：X1,Y1,X2,Y2", code=2, error="invalid_arguments")
    if norm:
        coords = validate_norm_coords(coords, ("X1", "Y1", "X2", "Y2"))
    x1, y1, x2, y2 = coords
    if x1 < 0 or y1 < 0 or x2 <= x1 or y2 <= y1:
        die("--crop 坐标需满足 0 <= X1 < X2 且 0 <= Y1 < Y2", code=2, error="invalid_arguments")
    return coords


def cmd_shot(client: Client, args, *, has_pillow_fn=None, apply_grid_fn=None,
             next_shot_path_fn=None, display_size_fn=None, diagnose_fn=None) -> int:
    display = getattr(args, "display", 0)
    json_mode, use_norm = bool(getattr(args, "json", False)), bool(getattr(args, "norm", False))
    crop_coords = parse_crop_arg(getattr(args, "crop", "") or "", use_norm)
    want_client_grid = bool(getattr(args, "client_grid", False))
    want_grid = bool(getattr(args, "grid", False) or want_client_grid)
    want_som = bool(getattr(args, "som", False))
    pil_fn = has_pillow_fn or dh_images.has_pillow
    grid_fn = apply_grid_fn or dh_images.apply_grid
    diag_fn = diagnose_fn or vscreen_diagnosis
    server_grid = bool(want_grid and (not want_client_grid or not pil_fn()))

    params = [f"format={args.format}", f"quality={args.quality}"]
    if display > 0:
        params.append(f"display={display}")
    if args.max > 0:
        params.append(f"max={args.max}")
    if server_grid:
        params.append("grid=1")
    if want_som:
        params.append("som=1")
    if crop_coords is not None:
        params.append(f"crop={crop_coords[0]},{crop_coords[1]},{crop_coords[2]},{crop_coords[3]}")
        if use_norm:
            params.append("norm_crop=1")

    if args.b64:
        result, _ = fetch_shot(client, params, b64=True)
        if not result.get("ok"):
            capture_last_result(args, result)
            return check_result(result, client, display, json_mode=json_mode, diagnose_fn=diag_fn)
        data = base64.b64decode(result.get("base64", ""))
        if want_grid and not server_grid:
            gridded = grid_fn(data, args.format, args.quality)
            if gridded is None:
                print("Pillow 网格失败，改用服务端网格…", file=sys.stderr)
                result, _ = fetch_shot(client, [p for p in params if p != "grid=1"] + ["grid=1"], b64=True)
                if not result.get("ok"):
                    capture_last_result(args, result)
                    return check_result(result, client, display, json_mode=json_mode, diagnose_fn=diag_fn)
                data = base64.b64decode(result.get("base64", ""))
            else:
                data = gridded
                result["base64"] = base64.b64encode(data).decode("ascii")
        capture_last_result(args, result)
        if json_mode:
            print_json(result)
            return 0
        print(result.get("base64", ""))
        dims = (result.get("width"), result.get("height"))
        if not (dims[0] and dims[1]):
            dims = dh_images.image_dimensions(data)
        shot_meta(client, args, dims, stream=sys.stderr, display_size_fn=display_size_fn)
        return 0

    result, ctype = fetch_shot(client, params, b64=False)
    if isinstance(result, dict):
        capture_last_result(args, result)
        return check_result(result, client, display, json_mode=json_mode, diagnose_fn=diag_fn)
    if not isinstance(ctype, str) or not ctype.lower().startswith("image/"):
        err_obj = capture_last_result(args, {"ok": False, "error": "invalid_content_type",
                                             "content_type": ctype or "",
                                             "detail": f"期望 image/* 响应，收到 {ctype or 'empty'}"})
        return check_result(err_obj, client, display, json_mode=json_mode, diagnose_fn=diag_fn)
    data = result
    raw_headers = getattr(client, "last_headers", None)
    headers = raw_headers if isinstance(raw_headers, dict) else {}

    if want_grid and not server_grid:
        gridded = grid_fn(data, args.format, args.quality)
        if gridded is None:
            print("Pillow 网格失败，改用服务端网格…", file=sys.stderr)
            result2, ctype2 = fetch_shot(client, [p for p in params if p != "grid=1"] + ["grid=1"], b64=False)
            if isinstance(result2, dict):
                capture_last_result(args, result2)
                return check_result(result2, client, display, json_mode=json_mode, diagnose_fn=diag_fn)
            if not isinstance(ctype2, str) or not ctype2.lower().startswith("image/"):
                err_obj2 = capture_last_result(args, {"ok": False, "error": "invalid_content_type",
                                                      "content_type": ctype2 or "",
                                                      "detail": f"期望 image/* 响应，收到 {ctype2 or 'empty'}"})
                return check_result(err_obj2, client, display, json_mode=json_mode, diagnose_fn=diag_fn)
            data, ctype = result2, ctype2
            raw_headers = getattr(client, "last_headers", None)
            headers = raw_headers if isinstance(raw_headers, dict) else {}
        else:
            data = gridded

    filename = args.file
    if not filename:
        ext = "jpg" if args.format in ("jpg", "jpeg") else "png"
        filename = next_shot_path_fn(ext) if callable(next_shot_path_fn) else dh_images.next_shot_path(".", ext)
    dh_images.write_shot_atomic(filename, data)

    hdr_w, hdr_h = header_int(headers, "X-DroidHand-Width"), header_int(headers, "X-DroidHand-Height")
    dims = (hdr_w, hdr_h) if (hdr_w and hdr_h) else dh_images.image_dimensions(data)
    dhash, frame_seq = header_str(headers, "X-DroidHand-DHash"), header_int(headers, "X-Frame-Seq")
    scr_w, scr_h = header_int(headers, "X-DroidHand-Screen-Width"), header_int(headers, "X-DroidHand-Screen-Height")
    out_payload = {"ok": True, "file": filename, "bytes": len(data), "content_type": ctype,
                   "width": dims[0] if dims else None, "height": dims[1] if dims else None,
                   "display": display, "grid": want_grid}
    if want_som:
        out_payload["som"] = True
    if dhash:
        out_payload["dhash"] = dhash
    if frame_seq is not None:
        out_payload["frame_seq"] = frame_seq
    if scr_w and scr_h:
        out_payload["screen"] = [scr_w, scr_h]
    capture_last_result(args, out_payload)
    if json_mode:
        print_json(out_payload)
        return 0
    print(f"已保存 {filename}（{len(data)} 字节，{ctype}）")
    shot_meta(client, args, dims, display_size_fn=display_size_fn)
    return 0


def cmd_notifications(client: Client, args) -> int:
    reply_args = getattr(args, "reply", None)
    if reply_args:
        target_id_or_key, reply_text = reply_args[0], reply_args[1]
        payload = {"text": reply_text, ("id" if target_id_or_key.isdigit() else "key"): (int(target_id_or_key) if target_id_or_key.isdigit() else target_id_or_key)}
        for attr in ("policy", "confirm_token"):
            if getattr(args, attr, None):
                payload[attr] = getattr(args, attr)
        result = capture_last_result(args, client.json("/notifications/reply", "POST", payload))
        if args.json:
            print_json(result)
            return 0 if result.get("ok") else 1
        if not result.get("ok"):
            return check_result(result)
        print(f"OK 已回复通知 {result.get('package', '')} (id={result.get('id', '?')})")
        return 0

    if getattr(args, "wait", False):
        timeout_ms = max(1, min(25000, int(float(getattr(args, "timeout", 10.0) or 10.0) * 1000)))
        params = [f"timeout_ms={timeout_ms}", f"after_id={int(getattr(args, 'after_id', 0) or 0)}"]
        if getattr(args, "package", ""):
            params.append("package=" + urllib.parse.quote(args.package))
        result = capture_last_result(args, client.json("/notifications/wait?" + "&".join(params)))
        if args.json:
            print_json(result)
            return 0 if result.get("ok") else 1
        if not result.get("ok"):
            return check_result(result)
        n = result.get("notification") or {}
        print(f"[{n.get('id')}] {n.get('package', '')} | {n.get('title', '')}: {n.get('text', '')}")
        return 0

    params = [f"limit={int(getattr(args, 'limit', 50) or 50)}", f"since_id={int(getattr(args, 'since_id', 0) or 0)}"]
    if getattr(args, "package", ""):
        params.append("package=" + urllib.parse.quote(args.package))
    result = capture_last_result(args, client.json("/notifications?" + "&".join(params)))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result)
    items = result.get("notifications") or []
    for item in items:
        reply_tag = " [可回复]" if item.get("can_reply") else ""
        redacted_tag = " [已脱敏]" if item.get("redacted") else ""
        print(f"[{item.get('id')}] {item.get('package', '')} | "
              f"{item.get('title', '')}: {item.get('text', '')}{reply_tag}{redacted_tag}")
    print(f"共 {len(items)} 条通知（connected={result.get('connected', False)}）")
    return 0


def cmd_kill_switch(client: Client, args) -> int:
    if getattr(args, "on", False):
        result = client.json("/kill_switch", "POST", {"active": True})
    elif getattr(args, "off", False):
        result = client.json("/kill_switch", "POST", {"active": False})
    elif getattr(args, "toggle", False):
        cur = client.json("/kill_switch")
        result = cur if not cur.get("ok") else client.json("/kill_switch", "POST", {"active": not bool(cur.get("active"))})
    else:
        result = client.json("/kill_switch")
    capture_last_result(args, result)
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result)
    state = "已开启（所有 AI 写操作已熔断）" if result.get("active") else "已关闭（恢复正常）"
    print(f"急停开关：{state}")
    return 0
