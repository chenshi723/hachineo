#!/usr/bin/env python3
"""DroidHand 命令行工具：调用手机上 127.0.0.1:18765 的本地 HTTP 桥。

核心只依赖 Python 标准库；--grid 优先用本机 Pillow，缺失时走服务端 Canvas 网格。
默认地址 http://127.0.0.1:18765。将 Android 端生成的 Token 设为
DROIDHAND_TOKEN（或传 --token），端口改变时用 DROIDHAND_URL 或 --url。

常用：
  ./droidhand.py health
  ./droidhand.py apps -q 设置
  ./droidhand.py launch 设置            # 包名或应用名都可
  ./droidhand.py tree                   # 合并所有可见应用窗口后读屏
  ./droidhand.py tree --package com.android.settings
  ./droidhand.py tree --raw             # 不过滤，排查窗口/节点
  ./droidhand.py tree --fallback-uia     # 节点 <5 时用 uiautomator 兜底
  ./droidhand.py tap --text 搜索         # 按文字点击
  ./droidhand.py tap 500 400 --norm      # 0-1000 归一化坐标
  ./droidhand.py tap 1000 800           # 按坐标点击
  ./droidhand.py longpress --text 微信
  ./droidhand.py input 你好 --x 900 --y 500
  ./droidhand.py input 蓝牙设置 --x 550 --y 600 --norm --blind
  ./droidhand.py swipe 500 800 500 300 --norm --duration 400
  ./droidhand.py key back
  ./droidhand.py shot screen.jpg --format jpg --max 1200 --grid
  ./droidhand.py selftest               # 验收用：健康 + 应用 + 读屏

后台虚拟屏（V1.2，不抢占主屏）：
  ./droidhand.py vscreen create          # 通过 priv 启动 shell 核心，默认 1080x2340 @420
  ./droidhand.py launch 设置 --display 5
  ./droidhand.py tree --display 5
  ./droidhand.py shot vs.jpg --display 5 --grid --max 1200
  ./droidhand.py tap --text 蓝牙 --display 5
  ./droidhand.py tap 500 400 --display 5 --norm       # 按该副屏自身分辨率换算
  ./droidhand.py input 蓝牙设置 --x 500 --y 400 --display 5 --norm --blind
  ./droidhand.py vscreen status
  ./droidhand.py vscreen destroy

默认过滤状态栏、输入法、DroidHand 自身和 cc.fork.v4 浮窗；多窗口时输出带 [w<id>]。
微信等 0 节点页面：shot --grid 看网格 → tap --norm X Y → input "中文" --x X --y Y --norm --blind。
"""

import contextlib
import os
import shutil
import socket
import subprocess
import sys
import time
import urllib.error

_ROOT_DIR = os.path.dirname(os.path.abspath(__file__))
if _ROOT_DIR not in sys.path:
    sys.path.insert(0, _ROOT_DIR)

from droidhand_lib import (
    actions as _dh_actions, cli as _dh_cli, client as _dh_client, images as _dh_images,
    priv as _dh_priv, queries as _dh_queries, trace as _dh_trace, tree as _dh_tree, vscreen as _dh_vscreen,
)
from droidhand_lib.actions import (
    add_display_options, add_wait, add_write_action_options, apply_write_options,
    build_target_payload, cmd_batch, cmd_drag, cmd_key, cmd_launch, cmd_open,
    cmd_pinch, cmd_share, cmd_shortcuts, cmd_swipe, cmd_tap, norm_to_pixels,
    print_observation as _print_observation, validate_norm_coords,
)
from droidhand_lib.cli import cmd_selftest
from droidhand_lib.client import (
    BridgeTransportError, CliError, Client, NoRedirect, READ_ONLY_BRIDGE_POST_PATHS,
    UIA_BLOCKED_PACKAGES, UIA_HOST_PACKAGES, UIA_IME_HINTS, UIA_PROTECTED_PACKAGES,
    UIA_SYSTEM_BLOCKED_PACKAGES, capture_last_result as _capture_last_result, die,
    discover_bridge_url, header_int as _header_int, header_str as _header_str,
    is_host_package, is_protected_package, is_read_only_bridge_request, print_json, redact_secrets,
)
from droidhand_lib.images import (
    annotate_action_frame as _annotate_trace_frame, apply_grid, has_pillow, image_dimensions,
)
from droidhand_lib.priv import coerce_text as _coerce_text, priv_denied, priv_denied_hint
from droidhand_lib.queries import (
    cmd_apps, cmd_current, cmd_find, cmd_health, cmd_kill_switch, cmd_notifications,
    cmd_wait, fetch_shot, find_matches, parse_crop_arg as _parse_crop_arg,
)
from droidhand_lib.trace import (
    TraceRecorder, cmd_replay, generate_replay_html,
    is_sensitive_trace_data as _is_sensitive_trace_data,
    redact_trace_argv as _redact_trace_argv, sanitize_trace_result as _sanitize_trace_result,
)
from droidhand_lib.tree import (
    brief_tree_text, format_tree_node_line as _format_tree_node_line,
    is_actionable_node as _is_actionable_node, low_node_hint, parse_uia_bounds, px_to_norm as _px_to_norm,
)
from droidhand_lib.vscreen import (
    OptimisticVscreenClient as _OptimisticVscreenClient, StaleVscreenError as _StaleVscreenError,
    VS_BOOTSTRAP_PREFIX, VS_CORE_HEADER, VS_ERROR_PREFIX, VS_MAX_DIMENSION, VS_MAX_PIXELS,
    cmd_vscreen_slots, cmd_vscreen_status, core_request, parse_bootstrap, parse_core_error,
    print_vscreen_status, vscreen_diagnosis,
)

CONFIG_PATH = _dh_client.default_config_path()


def load_config(path=None) -> dict:
    return _dh_client.load_config(path or CONFIG_PATH)


def save_config(data: dict, path=None) -> str:
    return _dh_client.save_config(data, path or CONFIG_PATH)


_CONFIG = load_config()
DEFAULT_URL = os.environ.get("DROIDHAND_URL") or _CONFIG.get("url") or "http://127.0.0.1:18765"
DEFAULT_TOKEN = os.environ.get("DROIDHAND_TOKEN") or _CONFIG.get("token") or ""
_URL_EXPLICIT = bool(os.environ.get("DROIDHAND_URL") or _CONFIG.get("url"))
VS_STATE_FILE = _dh_vscreen.vscreen_state_file(_ROOT_DIR)
VS_TMP_DIR = _dh_vscreen.vscreen_tmp_dir(_ROOT_DIR)
DEFAULT_SHOT_FILE = os.path.join(VS_TMP_DIR, "shot.jpg")
_DISPLAY_SIZE_CACHE = {}
_LOCAL_HTTP = _dh_client.LOCAL_HTTP


def check(result: dict, client: "Client" = None, display: int = 0, json_mode: bool = False) -> int:
    return _dh_client.check_result(
        result, client=client, display=display, json_mode=json_mode, diagnose_fn=vscreen_diagnosis
    )


def priv_binary():
    return _dh_priv.priv_binary(shutil.which)


def run_priv(argv, timeout=60.0):
    return _dh_priv.run_priv(argv, timeout=timeout, which_fn=lambda _: priv_binary(), run_fn=subprocess.run)


def apk_path_via_priv():
    return _dh_priv.apk_path_via_priv(run_priv_fn=run_priv)


def _proc_cmdline(pid) -> str:
    return _dh_priv.proc_cmdline(pid, run_priv_fn=run_priv)


def pid_is_vscore(pid) -> bool:
    return _dh_priv.pid_is_vscore(pid, run_priv_fn=run_priv)


def pid_alive(pid):
    return _dh_priv.pid_alive(pid, run_priv_fn=run_priv)


def core_process_gone(pid) -> bool:
    return _dh_priv.core_process_gone(pid, pid_alive_fn=pid_alive, pid_is_vscore_fn=pid_is_vscore)


def core_gone(state) -> bool:
    return _dh_vscreen.core_gone(state, core_request_fn=core_request, core_process_gone_fn=core_process_gone)


def _vscreen_runtime() -> _dh_vscreen.VscreenRuntime:
    return _dh_vscreen.VscreenRuntime(
        VS_STATE_FILE,
        priv_binary_fn=lambda: priv_binary(),
        run_priv_fn=lambda argv, timeout=60.0: run_priv(argv, timeout=timeout),
        apk_path_fn=lambda: apk_path_via_priv(),
        core_request_fn=lambda *a, **kw: core_request(*a, **kw),
        pid_alive_fn=lambda pid: pid_alive(pid),
        pid_is_vscore_fn=lambda pid: pid_is_vscore(pid),
        core_process_gone_fn=lambda pid: core_process_gone(pid),
        core_gone_fn=lambda st: core_gone(st),
        display_size_cache=_DISPLAY_SIZE_CACHE,
        sleep_fn=lambda sec: time.sleep(sec),
        time_fn=lambda: time.time(),
        monotonic_fn=lambda: time.monotonic(),
    )


def _vscreen_state_lock():
    return _dh_vscreen.vscreen_state_lock(VS_STATE_FILE)


def load_vscreen_state():
    return _dh_vscreen.load_vscreen_state(VS_STATE_FILE)


def save_vscreen_state(state):
    return _dh_vscreen.save_vscreen_state(state, VS_STATE_FILE)


def clear_vscreen_state():
    return _dh_vscreen.clear_vscreen_state(VS_STATE_FILE)


def resolve_display(client: "Client", args, force_refresh: bool = False) -> int:
    return _dh_vscreen.resolve_display(client, args, _vscreen_runtime(), force_refresh=force_refresh)


def stop_state_core(client: "Client", state, request_app: bool = True) -> bool:
    return _dh_vscreen.stop_state_core(client, state, _vscreen_runtime(), request_app=request_app)


def display_size(client: "Client", display: int):
    return _dh_vscreen.display_size(client, display, cache=_DISPLAY_SIZE_CACHE)


def resolve_norm(client: Client, values, display: int = 0) -> tuple:
    return _dh_actions.resolve_norm(client, values, display, display_size_fn=display_size)


def uia_tree(package_filter: str = "", raw: bool = False, limit: int = 400) -> dict:
    return _dh_tree.uia_tree(
        package_filter=package_filter, raw=raw, limit=limit,
        which_fn=shutil.which, run_fn=subprocess.run,
    )


def _tree_screen_size(client: Client, result: dict, display: int):
    return _dh_tree.tree_screen_size(client, result, display, display_size_fn=display_size)


def _apply_tree_transforms(client: Client, result: dict, args, display: int) -> dict:
    return _dh_tree.apply_tree_transforms(client, result, args, display, display_size_fn=display_size)


def cmd_tree(client: Client, args) -> int:
    return _dh_tree.cmd_tree(
        client, args, uia_tree_fn=uia_tree, display_size_fn=display_size, diagnose_fn=vscreen_diagnosis
    )


def blind_input(client: Client, text: str, x: int, y: int, auto: bool = False,
                tap_first: bool = True, display: int = 0) -> dict:
    return _dh_actions.blind_input(
        client, text, x, y, auto=auto, tap_first=tap_first, display=display,
        priv_binary_fn=priv_binary, run_priv_fn=run_priv,
        sleep_fn=time.sleep, monotonic_fn=time.monotonic,
    )


def cmd_input(client: Client, args) -> int:
    return _dh_actions.cmd_input(
        client, args, blind_fn=blind_input, priv_binary_fn=priv_binary,
        display_size_fn=display_size, sleep_fn=time.sleep, diagnose_fn=vscreen_diagnosis,
    )


def _next_shot_path(ext: str) -> str:
    return _dh_images.next_shot_path(VS_TMP_DIR, ext)


def shot_meta(client: Client, args, out_size, stream=None) -> None:
    _dh_queries.shot_meta(client, args, out_size, stream=stream, display_size_fn=display_size)


def cmd_shot(client: Client, args) -> int:
    return _dh_queries.cmd_shot(
        client, args, has_pillow_fn=has_pillow, apply_grid_fn=apply_grid,
        next_shot_path_fn=_next_shot_path, display_size_fn=display_size, diagnose_fn=vscreen_diagnosis,
    )


def cmd_scroll_find(client: Client, args) -> int:
    return _dh_queries.cmd_scroll_find(
        client, args, display_size_fn=display_size, diagnose_fn=vscreen_diagnosis, sleep_fn=time.sleep
    )


def cmd_session(client: Client, args) -> int:
    return _dh_cli.cmd_session(
        client, args, dispatch_fn=lambda argv_list, shared_client: main(argv_list, _shared_client=shared_client)
    )


def cmd_vscreen_create(client: Client, args) -> int:
    return _dh_vscreen.cmd_vscreen_create(client, args, _vscreen_runtime())


def cmd_vscreen_clear(client: Client, args) -> int:
    return _dh_vscreen.cmd_vscreen_clear(client, args, _vscreen_runtime(), resolve_display_fn=resolve_display)


def cmd_vscreen_destroy(client: Client, args) -> int:
    return _dh_vscreen.cmd_vscreen_destroy(client, args, _vscreen_runtime())


def _emit_main_error(exc: Exception, args, client_base: str) -> int:
    return _dh_client.emit_main_error(exc, bool(getattr(args, "json", False)), client_base)


def build_parser():
    handlers = {
        "health": cmd_health, "apps": cmd_apps, "launch": cmd_launch, "open": cmd_open,
        "shortcuts": cmd_shortcuts, "share": cmd_share, "tree": cmd_tree, "find": cmd_find,
        "wait": cmd_wait, "scroll-find": cmd_scroll_find, "tap": cmd_tap, "input": cmd_input,
        "swipe": cmd_swipe, "pinch": cmd_pinch, "drag": cmd_drag, "key": cmd_key,
        "shot": cmd_shot, "current": cmd_current, "batch": cmd_batch,
        "notifications": cmd_notifications, "kill-switch": cmd_kill_switch,
        "session": cmd_session, "replay": cmd_replay, "selftest": cmd_selftest,
        "vscreen_create": cmd_vscreen_create, "vscreen_status": cmd_vscreen_status,
        "vscreen_clear": cmd_vscreen_clear, "vscreen_destroy": cmd_vscreen_destroy,
        "vscreen_slots": cmd_vscreen_slots,
    }
    return _dh_cli.build_parser(
        default_url=DEFAULT_URL, epilog=(__doc__ or "").split("常用：", 1)[-1], handlers=handlers
    )


def main(argv=None, _shared_client=None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    raw_display = getattr(args, "display", None)
    if raw_display is None:
        args.display = 0
    resolved_url = args.url if args.url is not None else (getattr(_shared_client, "base", None) or DEFAULT_URL)
    resolved_token = args.token if args.token is not None else (getattr(_shared_client, "token", None) or DEFAULT_TOKEN)
    can_autodiscover = (
        _shared_client is None and args.url is None
        and not _URL_EXPLICIT and DEFAULT_URL == "http://127.0.0.1:18765"
    )
    client_base = resolved_url
    command_completed_requests = 0
    command_transmitted_write = False

    def _run_once(target_url: str, autodiscover_pending: bool, allow_retry: bool = True) -> int:
        nonlocal client_base, command_completed_requests, command_transmitted_write
        own_client = _shared_client is None
        client = _shared_client if not own_client else Client(target_url, resolved_token, args.timeout)
        if not allow_retry:
            with contextlib.suppress(Exception):
                client._allow_retry = False
        raw_start = getattr(client, "completed_requests", 0)
        start_completed = raw_start if isinstance(raw_start, int) and not isinstance(raw_start, bool) else 0
        start_wrote = getattr(client, "transmitted_write", False) is True
        try:
            client_base = getattr(client, "base", target_url)
            if args.command not in ("health", "replay") and not resolved_token:
                raise CliError("请在 DroidHand 首页复制本机 Token 并设置 DROIDHAND_TOKEN",
                               error="missing_token", code=2)
            args._autodiscover_pending = autodiscover_pending
            args._vscreen_optimistic = False
            if getattr(args, "vscreen", False) and raw_display is None:
                args.display = resolve_display(client, args)

            if getattr(args, "_vscreen_optimistic", False) and args.command != "session":
                stale_display = args.display
                try:
                    rc = args.func(_OptimisticVscreenClient(client), args)
                except _StaleVscreenError as stale_exc:
                    args._vscreen_optimistic = False
                    refreshed = resolve_display(client, args, force_refresh=True)
                    if stale_exc.is_write and refreshed == stale_display:
                        _capture_last_result(args, stale_exc.result)
                        rc = check(stale_exc.result, client, refreshed, json_mode=getattr(args, "json", False))
                    else:
                        args.display = refreshed
                        rc = args.func(client, args)
            else:
                rc = args.func(client, args)

            trace_dir = getattr(args, "trace", None)
            if trace_dir and args.command not in ("session", "replay"):
                try:
                    trace_argv = list(sys.argv[1:]) if argv is None else list(argv)
                    TraceRecorder(trace_dir).record_step(client, args, rc, trace_argv)
                except Exception as exc:
                    print(f"提示：--trace 写入失败（{redact_secrets(str(exc))}）", file=sys.stderr)
            return rc
        finally:
            raw_end = getattr(client, "completed_requests", 0)
            if isinstance(raw_end, int) and not isinstance(raw_end, bool):
                command_completed_requests += max(0, raw_end - start_completed)
            if getattr(client, "transmitted_write", False) is True and not start_wrote:
                command_transmitted_write = True
            if own_client and callable(getattr(client, "close", None)):
                with contextlib.suppress(Exception):
                    client.close()

    try:
        try:
            return _run_once(resolved_url, can_autodiscover)
        except urllib.error.URLError as exc:
            outcome_unknown = bool(getattr(exc, "outcome_unknown", False))
            if (can_autodiscover
                    and isinstance(exc.reason, ConnectionRefusedError)
                    and not outcome_unknown
                    and command_completed_requests == 0
                    and not command_transmitted_write):
                discovered = discover_bridge_url()
                if discovered and discovered != resolved_url:
                    return _run_once(discovered, False, allow_retry=False)
            raise
    except KeyboardInterrupt:
        return 130
    except (CliError, urllib.error.HTTPError, TimeoutError, socket.timeout,
            urllib.error.URLError, RuntimeError) as exc:
        return _emit_main_error(exc, args, client_base)


if __name__ == "__main__":
    sys.exit(main())
