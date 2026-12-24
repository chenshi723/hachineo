# SPDX-License-Identifier: Apache-2.0
"""Virtual screen lifecycle commands and transactional create/destroy orchestration."""

from __future__ import annotations

import json
import sys

from . import priv as dh_priv
from .client import Client, capture_last_result, check_result, die, print_json, redact_secrets
from .vscreen_state import (
    OptimisticVscreenClient,
    StaleVscreenError,
    VS_BOOTSTRAP_PREFIX,
    VS_CORE_HEADER,
    VS_ERROR_PREFIX,
    VS_MAX_DIMENSION,
    VS_MAX_PIXELS,
    VscreenRuntime,
    clear_vscreen_state,
    core_gone,
    core_request,
    display_size,
    load_vscreen_state,
    resolve_display,
    save_vscreen_state,
    stop_state_core,
    vscreen_diagnosis,
    vscreen_state_file,
    vscreen_state_lock,
    vscreen_tmp_dir,
)

__all__ = [
    "OptimisticVscreenClient", "StaleVscreenError", "VS_BOOTSTRAP_PREFIX", "VS_CORE_HEADER",
    "VS_ERROR_PREFIX", "VS_MAX_DIMENSION", "VS_MAX_PIXELS", "VscreenRuntime",
    "clear_vscreen_state", "cmd_vscreen_clear", "cmd_vscreen_create", "cmd_vscreen_destroy",
    "cmd_vscreen_slots", "cmd_vscreen_status", "core_gone", "core_request", "display_size",
    "load_vscreen_state", "parse_bootstrap", "parse_core_error", "print_vscreen_status",
    "resolve_display", "save_vscreen_state", "stop_state_core", "vscreen_diagnosis",
    "vscreen_state_file", "vscreen_state_lock", "vscreen_tmp_dir",
]


def parse_bootstrap(output: str):
    for line in (output or "").splitlines():
        line = line.strip()
        if line.startswith(VS_BOOTSTRAP_PREFIX):
            try:
                return json.loads(line[len(VS_BOOTSTRAP_PREFIX):])
            except Exception:
                return None
    return None


def parse_core_error(output: str):
    for line in (output or "").splitlines():
        line = line.strip()
        if line.startswith(VS_ERROR_PREFIX):
            return line[len(VS_ERROR_PREFIX):]
    return None


def print_vscreen_status(status: dict) -> None:
    active, registered = bool(status.get("active")), bool(status.get("registered"))
    core = status.get("core") or {}
    if active:
        print("  状态      运行中")
        print(f"  display   {status.get('display_id')}")
        print(f"  分辨率    {status.get('width')} x {status.get('height')} @ {status.get('density')}")
        if status.get("package"):
            print(f"  前台      {status['package']}")
        if status.get("window_count") is not None:
            print(f"  窗口      {status.get('window_count')}")
        print(f"  核心      pid {core.get('pid', status.get('pid'))} · 127.0.0.1:{status.get('port')}")
        print(f"  帧        {core.get('frame_seq', status.get('frame_seq', '?'))}"
              f"{'（已有画面）' if core.get('has_frame') else '（尚未出帧）'}")
        state = core.get("display_state")
        if state:
            paused = state != "on" or core.get("interactive") is False
            print(f"  显示状态  {state}"
                  + ("（设备熄屏/休眠，副屏里的应用会被 Android 暂停）" if paused else ""))
        remaining = core.get("idle_remaining_s", status.get("idle_remaining_s"))
        if isinstance(remaining, (int, float)) and remaining >= 0:
            print(f"  闲置剩余  {int(remaining)} 秒后自动销毁（status 不续命）")
        if core.get("last_error"):
            print(f"  最近错误  {redact_secrets(str(core.get('last_error')))[:400]}")
    elif registered:
        if status.get("error") == "vscreen_token_mismatch" or core.get("error") == "unauthorized":
            print("  状态      Token 不匹配")
            print(f"  display   {status.get('display_id')}")
            print("  提示      运行 ./droidhand.py vscreen destroy 后 vscreen create --force 重建")
        else:
            print("  状态      核心离线（注册残留）")
            print(f"  display   {status.get('display_id')}")
            print("  提示      运行 ./droidhand.py vscreen create 重建，或 ./droidhand.py vscreen destroy 清理")
    else:
        print("  状态      未启动")
        print("  提示      运行 ./droidhand.py vscreen create")


def _parse_create_dimensions(args) -> tuple[int, int, int]:
    preset = getattr(args, "preset", None)
    raw_w, raw_h, raw_d = getattr(args, "width", None), getattr(args, "height", None), getattr(args, "dpi", None)
    width = raw_w if raw_w is not None else (720 if preset == "fast" else 1080)
    height = raw_h if raw_h is not None else (1560 if preset == "fast" else 2340)
    dpi = raw_d if raw_d is not None else (280 if preset == "fast" else 420)
    if not (320 <= width <= VS_MAX_DIMENSION and 320 <= height <= VS_MAX_DIMENSION):
        die(f"--width/--height 必须在 320-{VS_MAX_DIMENSION} 之间", error="invalid_dimensions")
    if width * height > VS_MAX_PIXELS:
        die(f"虚拟屏总像素不能超过 {VS_MAX_PIXELS}（当前 {width * height}）", error="invalid_dimensions")
    if not (120 <= dpi <= 640):
        die("--dpi 必须在 120-640 之间", error="invalid_dpi")
    return width, height, dpi


def _try_reuse_or_prepare_locked(client: Client, args, runtime: VscreenRuntime) -> bool:
    status, app_error = {}, ""
    try:
        status = client.json("/vscreen/status")
    except Exception as exc:
        app_error = str(exc)
    if status.get("active") and not args.force:
        if args.json:
            print_json({"ok": True, "reused": True, "status": status})
        else:
            print("虚拟屏已在运行（复用现有核心）：")
            print_vscreen_status(status)
        return True

    state = runtime.load_state()
    state_display = int((state or {}).get("display_id") or 0)
    if state_display and state and not runtime.core_gone(state):
        if not args.force:
            try:
                registered = client.json("/vscreen/register", "POST", {
                    "port": state.get("port"), "token": state.get("token"),
                    "display_id": state_display, "width": state.get("width"),
                    "height": state.get("height"), "density": state.get("density"),
                    "pid": state.get("pid"), "core_id": state.get("core_id", ""),
                    "started_at": state.get("started_at", state.get("created_at", int(runtime.now() * 1000))),
                })
            except Exception as exc:
                registered = {"ok": False, "error": "app_unreachable", "detail": str(exc)}
            if registered.get("ok"):
                if args.json:
                    print_json({"ok": True, "reused": True, "recovered": True,
                                "display_id": state_display, "port": state.get("port"), "pid": state.get("pid")})
                else:
                    print("检测到旧虚拟屏核心仍存活，已重新注册并复用：")
                    print(f"  display_id  {state_display}")
                    print(f"  分辨率      {state.get('width')} x {state.get('height')} @ {state.get('density')}")
                    print(f"  核心        pid {state.get('pid')} · 127.0.0.1:{state.get('port')}")
                return True
            die(f"检测到旧虚拟屏核心仍存活（display {state_display}），但无法重新注册："
                f"{registered.get('error') or registered.get('detail') or 'unknown'}；"
                "请先运行 ./droidhand.py vscreen destroy，或加 --force 重建。",
                error="vscreen_register_failed")
        if not stop_state_core(client, state, runtime):
            die("旧虚拟屏核心仍存活且无法安全退出；请先运行 ./droidhand.py vscreen destroy。",
                error="vscreen_stop_failed")
        runtime.clear_state()

    if app_error and not status:
        die(f"DroidHand App 不可达，且没有可复用的旧核心：{app_error}", error="app_unreachable")

    if status.get("registered") or args.force:
        try:
            cleared = client.json("/vscreen/destroy", "POST", {})
        except Exception:
            cleared = {}
        if cleared.get("kept_registered"):
            die("旧虚拟屏核心可能仍存活，注册线索尚未清除；"
                "请先运行 ./droidhand.py vscreen destroy 确认清理后再 create。",
                error="vscreen_cleanup_required")
    return False


def _launch_and_register_locked(client: Client, args, width: int, height: int, dpi: int,
                                runtime: VscreenRuntime) -> dict:
    if runtime.priv_binary() is None:
        die("当前环境没有 priv（Shizuku）；虚拟屏核心必须以 shell 身份启动。", error="priv_not_available")
    try:
        apk = runtime.apk_path_via_priv()
    except RuntimeError as exc:
        die(f"读取 DroidHand APK 路径失败：{exc}", error="apk_path_failed")

    command = ["/system/bin/app_process", f"-Djava.class.path={apk}",
               "/system/bin", "com.local.droidhand.VsCore", "--launch",
               "--width", str(width), "--height", str(height), "--dpi", str(dpi)]
    preset = getattr(args, "preset", None)
    if preset:
        command += ["--preset", str(preset)]
    if getattr(args, "independent_power", False):
        command += ["--independent-power"]
    max_slots = getattr(args, "max_slots", None)
    if max_slots is not None and int(max_slots) > 0:
        command += ["--max-slots", str(int(max_slots))]
    if args.idle_exit and args.idle_exit > 0:
        command += ["--idle-exit", str(args.idle_exit)]

    try:
        result = runtime.run_priv(command, timeout=90)
    except RuntimeError as exc:
        die(f"启动虚拟屏核心失败：{exc}", error="vscreen_start_failed")
    output = (result.stdout or "") + "\n" + (result.stderr or "")
    if dh_priv.priv_denied(result):
        die(dh_priv.priv_denied_hint() + "\n原始输出：" + redact_secrets(output).strip()[:500],
            error="priv_denied")

    bootstrap = parse_bootstrap(output)
    if bootstrap is None:
        err = parse_core_error(output)
        die("虚拟屏核心启动失败：" + redact_secrets(err or output).strip()[:800], error="vscreen_start_failed")

    meta = {
        "port": int(bootstrap.get("port") or 0),
        "token": bootstrap.get("token") or "",
        "display_id": int(bootstrap.get("display_id") or 0),
        "width": int(bootstrap.get("width") or width),
        "height": int(bootstrap.get("height") or height),
        "density": int(bootstrap.get("density") or dpi),
        "pid": int(bootstrap.get("pid") or 0),
        "core_id": bootstrap.get("core_id") or "",
    }
    rollback_state = {k: meta[k] for k in ("port", "token", "display_id", "pid")}
    registered_ok = False
    try:
        if meta["port"] <= 0 or meta["display_id"] <= 0 or not meta["token"]:
            die("虚拟屏核心返回的 bootstrap 不完整：" + json.dumps(
                redact_secrets(bootstrap), ensure_ascii=False)[:400], error="invalid_bootstrap")
        registered = client.json("/vscreen/register", "POST", {
            "port": meta["port"], "token": meta["token"], "display_id": meta["display_id"],
            "width": meta["width"], "height": meta["height"], "density": meta["density"],
            "pid": meta["pid"], "core_id": meta["core_id"],
            "started_at": bootstrap.get("started_at", int(runtime.now() * 1000)),
        })
        if not registered.get("ok"):
            die("核心已启动，但注册到 DroidHand App 失败：" + json.dumps(
                redact_secrets(registered), ensure_ascii=False)[:500], error="vscreen_register_failed")
        registered_ok = True
        runtime.save_state({**meta, "apk": apk, "created_at": int(runtime.now() * 1000)})
    except BaseException:
        try:
            stop_state_core(client, rollback_state, runtime, request_app=registered_ok)
        except Exception:
            pass  # best-effort rollback on create/register/persist failure
        raise
    return meta


def cmd_vscreen_create(client: Client, args, runtime: VscreenRuntime) -> int:
    width, height, dpi = _parse_create_dimensions(args)
    with runtime.lock():
        if _try_reuse_or_prepare_locked(client, args, runtime):
            return 0
        meta = _launch_and_register_locked(client, args, width, height, dpi, runtime)

    after, frame_ready, frame_seq = {}, False, -1
    deadline = runtime.monotonic() + 2.0
    while True:
        try:
            after = client.json("/vscreen/status?brief=1")
            core = after.get("core") or {}
            try:
                frame_seq = int(core.get("frame_seq", after.get("frame_seq", -1)))
            except (TypeError, ValueError):
                frame_seq = -1
            if core.get("has_frame"):
                frame_ready = True
        except Exception:
            pass  # best-effort first-frame readiness poll
        if frame_ready or runtime.monotonic() >= deadline:
            break
        runtime.sleep(0.2)

    core = after.get("core") or {}
    if core.get("interactive") is False or core.get("display_state") not in (None, "on"):
        print("注意：设备当前熄屏/休眠，Android 会暂停副屏里的应用。"
              "请先点亮屏幕，再运行 ./droidhand.py vscreen create --force。", file=sys.stderr)

    if args.json:
        print_json({"ok": True, "created": True, "display_id": meta["display_id"],
                    "width": meta["width"], "height": meta["height"], "density": meta["density"],
                    "port": meta["port"], "pid": meta["pid"], "core_id": meta["core_id"],
                    "has_frame": frame_ready, "frame_seq": frame_seq})
    else:
        print("虚拟屏已创建")
        print(f"  display_id  {meta['display_id']}")
        print(f"  分辨率      {meta['width']} x {meta['height']} @ {meta['density']}")
        print(f"  核心        pid {meta['pid']} · 127.0.0.1:{meta['port']}")
        print(f"  首帧        {'已就绪' if frame_ready else '2 秒内未就绪（shot 会自动重试）'}")
        if args.idle_exit and args.idle_exit > 0:
            print(f"  闲置销毁    {args.idle_exit} 秒无操作后自动退出（status 不续命）")
        else:
            print("  闲置销毁    已关闭")
        print("  自动沿用    ./droidhand.py launch 设置 --vscreen")
        print(f"  显式指定    ./droidhand.py tree --display {meta['display_id']} / "
              f"shot --display {meta['display_id']} --grid")
    return 0


def cmd_vscreen_status(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    path = "/vscreen/status" + (f"?display={display}" if display > 0 else "")
    status = capture_last_result(args, client.json(path))
    if args.json:
        print_json(status)
        return 0 if status.get("ok") else 1
    if not status.get("ok"):
        return check_result(status)
    print("DroidHand 虚拟屏")
    print_vscreen_status(status)
    metrics = status.get("display") or {}
    if metrics:
        print(f"  显示信息  display {metrics.get('id')} · "
              f"{metrics.get('width')} x {metrics.get('height')} @ {metrics.get('density')}")
    return 0


def cmd_vscreen_clear(client: Client, args, runtime: VscreenRuntime, resolve_display_fn=None) -> int:
    display = int(getattr(args, "display", 0) or 0)
    resolver = resolve_display_fn or (
        lambda c, a, force_refresh=False: resolve_display(c, a, runtime, force_refresh=force_refresh)
    )
    if display <= 0:
        args.vscreen = True
        try:
            display = resolver(client, args, force_refresh=True)
        except RuntimeError as exc:
            err = capture_last_result(args, {"ok": False, "error": "vscreen_only", "hint": str(exc)})
            return check_result(err, json_mode=bool(args.json))
    if display <= 0:
        err = capture_last_result(args, {
            "ok": False, "error": "vscreen_only",
            "hint": "vscreen clear 仅允许用于后台虚拟屏（display > 0），不会触碰主屏",
        })
        return check_result(err, json_mode=bool(args.json))
    result = capture_last_result(args, client.json("/vscreen/clear", "POST", {"display": display}))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result, client, display, diagnose_fn=vscreen_diagnosis)
    print(f"OK vscreen clear display {display}")
    return 0


def cmd_vscreen_destroy(client: Client, args, runtime: VscreenRuntime) -> int:
    with runtime.lock():
        state = runtime.load_state()
        display_id = (state or {}).get("display_id")
        app_error = ""
        try:
            result = client.json("/vscreen/destroy", "POST", {})
        except Exception as exc:
            app_error = str(exc)
            result = {"ok": False, "error": "app_unreachable"}
        if result.get("display_id"):
            display_id = result.get("display_id")
        destroy_requested = bool(result.get("destroyed"))

        if not destroy_requested and state and state.get("port"):
            direct = runtime.core_request(state.get("port"), state.get("token"), "/destroy", "POST", {}, 3)
            if isinstance(direct, tuple):
                direct = direct[0]
            if isinstance(direct, dict) and direct.get("ok"):
                destroy_requested = True

        gone, noop = False, False
        if state:
            for _ in range(16):
                if runtime.core_gone(state):
                    gone = True
                    break
                runtime.sleep(0.25)
        elif destroy_requested or (
                not result.get("registered") and result.get("core_unreachable")
                and not result.get("core_alive") and not result.get("pid_alive")):
            gone = True
        elif (not state and result.get("ok") and not result.get("registered")
              and not result.get("core_unreachable")):
            gone, noop = True, True

        if not gone and state and state.get("pid"):
            pid = int(state["pid"])
            if runtime.pid_is_vscore(pid):
                try:
                    killed = runtime.run_priv(["/system/bin/kill", str(pid)], timeout=10)
                    if killed.returncode == 0 and not dh_priv.priv_denied(killed):
                        for _ in range(16):
                            if runtime.core_gone(state):
                                gone = True
                                break
                            runtime.sleep(0.25)
                except RuntimeError:
                    pass  # retain state file when kill fails so destroy remains retryable

        destroyed, state_cleared = gone, False
        if gone:
            runtime.clear_state()
            state_cleared = True
            try:
                client.json("/vscreen/destroy", "POST", {})
            except Exception:
                pass  # best-effort cleanup of app registration after core exit

    if args.json:
        payload = dict(result)
        payload.update({"ok": bool(destroyed), "destroyed": destroyed,
                        "display_id": display_id, "state_cleared": state_cleared})
        if noop:
            payload["noop"] = True
        if app_error:
            payload["app_error"] = app_error
        capture_last_result(args, payload)
        print_json(payload)
        return 0 if destroyed else 1
    capture_last_result(args, {"ok": bool(destroyed), "destroyed": destroyed,
                               "display_id": display_id, "state_cleared": state_cleared})
    if destroyed:
        print("虚拟屏未运行（无需销毁）" if noop else "虚拟屏已销毁")
        if display_id:
            print(f"  display_id  {display_id}")
        if state_cleared and not noop:
            print("  核心与状态文件已确认清理")
        return 0
    print("失败：无法确认虚拟屏核心已退出（状态文件已保留，可重试）")
    if app_error:
        print(f"  App 错误：{app_error}")
    if result.get("hint"):
        print(f"  提示：{result.get('hint')}")
    print("  可手动检查：priv dumpsys display | grep 'Display Id='")
    return 1


def cmd_vscreen_slots(client: Client, args) -> int:
    destroy_id, idle_id, resume_id = getattr(args, "destroy", None), getattr(args, "idle", None), getattr(args, "resume", None)
    if destroy_id is not None:
        result = capture_last_result(args, client.json("/vscreen/slot/destroy", "POST", {"display_id": int(destroy_id)}))
    elif idle_id is not None:
        result = capture_last_result(args, client.json("/vscreen/slot/idle", "POST", {"display_id": int(idle_id), "idle": True}))
    elif resume_id is not None:
        result = capture_last_result(args, client.json("/vscreen/slot/idle", "POST", {"display_id": int(resume_id), "idle": False}))
    elif getattr(args, "create", False):
        preset = getattr(args, "preset", None)
        payload = {}
        if preset == "fast":
            payload.update({
                "width": getattr(args, "width", None) or 720,
                "height": getattr(args, "height", None) or 1560,
                "dpi": getattr(args, "dpi", None) or 280,
                "preset": "fast",
            })
        else:
            for field in ("width", "height", "dpi"):
                if getattr(args, field, None):
                    payload[field] = getattr(args, field)
        result = capture_last_result(args, client.json("/vscreen/slot/create", "POST", payload))
    else:
        result = capture_last_result(args, client.json("/vscreen/slots"))

    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check_result(result)
    if "slots" in result:
        slots = result.get("slots") or []
        print(f"虚拟屏槽位（共 {len(slots)} 个）")
        for slot in slots:
            flags = [k for k, cond in (("idle", slot.get("idle_surface")), ("paused", slot.get("paused"))) if cond]
            flag_str = f" [{'/'.join(flags)}]" if flags else ""
            print(f"  display {slot.get('display_id', '?')}: {slot.get('width', '?')}x{slot.get('height', '?')} "
                  f"@{slot.get('density', '?')} · frame={slot.get('frame_seq', '?')}{flag_str}")
    else:
        print(f"OK slot display_id={result.get('display_id', '?')}")
    return 0
