# SPDX-License-Identifier: Apache-2.0
"""Argparse CLI definition, subcommand dispatch, persistent session, and selftest for DroidHand."""

from __future__ import annotations

import argparse
import contextlib
import io
import json
import sys
import urllib.error

from .actions import add_display_options, add_write_action_options
from .client import (
    BridgeTransportError,
    CliError,
    Client,
    capture_last_result,
    print_json,
    redact_secrets,
)


def _register_action_commands(sub, handlers: dict) -> None:
    p = sub.add_parser("launch", help="按包名或应用名打开应用（可指定虚拟屏）")
    p.add_argument("query")
    add_write_action_options(p)
    p.set_defaults(func=handlers["launch"])

    p = sub.add_parser("open", help="直接通过 DeepLink URI 或预设别名拉起页面")
    p.add_argument("target", help="URI（如 https://... / tel:...）或预设别名")
    p.add_argument("--package", default="", help="限定目标包名")
    p.add_argument("--action", default="", help="显式 Intent Action")
    add_write_action_options(p)
    p.set_defaults(func=handlers["open"])

    p = sub.add_parser("shortcuts", help="枚举或触发应用 App Shortcuts")
    p.add_argument("package", help="目标包名")
    p.add_argument("--launch", default="", help="直接触发指定 shortcut id")
    add_write_action_options(p)
    p.set_defaults(func=handlers["shortcuts"])

    p = sub.add_parser("share", help="通过内置 FileProvider 分享文件给目标应用")
    p.add_argument("file", help="要分享的本地文件路径")
    p.add_argument("--to", default="", help="目标应用包名")
    p.add_argument("--mime", default="", help="MIME 类型（默认按扩展名推断）")
    add_write_action_options(p)
    p.set_defaults(func=handlers["share"])

    for name, help_text in (("tap", "点击（坐标、@eN 句柄或文字）"), ("longpress", "长按（坐标、@eN 句柄或文字）")):
        p = sub.add_parser(name, help=help_text)
        p.add_argument("xy", nargs="*", type=int, help="坐标 X Y")
        p.add_argument("--text", help="要匹配的文字")
        p.add_argument("--desc", help="要匹配的内容描述")
        p.add_argument("--exact", action="store_true", help="精确匹配")
        p.add_argument("--index", type=int, default=0, help="多个匹配时选第几个")
        p.add_argument("--long", action="store_true", help="长按（tap 的别名）")
        p.add_argument("--package", default="", help="只在指定包名的窗口里找")
        p.add_argument("--raw", action="store_true", help="不过滤窗口（排查用）")
        p.add_argument("--norm", action="store_true", help="坐标按 0-1000 归一化，由服务端按目标显示分辨率换算")
        p.add_argument("--anchor", choices=["center", "left", "right", "top", "bottom", "a11y"], default="",
                       help="@eN 点击落点（默认 center；网页整行宽按钮用 left 或 a11y）")
        add_write_action_options(p, include_ref=True)
        p.set_defaults(func=handlers["tap"], long=(name == "longpress"))

    p = sub.add_parser("input", help="向输入框注入文字")
    p.add_argument("text")
    p.add_argument("--x", type=int)
    p.add_argument("--y", type=int)
    p.add_argument("--no-tap", action="store_true", help="给坐标时不先点击")
    p.add_argument("--package", default="", help="只在指定包名的窗口里找输入框")
    p.add_argument("--raw", action="store_true", help="不过滤窗口（排查用）")
    p.add_argument("--norm", action="store_true", help="--x/--y 按 0-1000 归一化，由服务端按目标显示分辨率换算")
    p.add_argument("--blind", action="store_true", help="0 节点页面盲贴：副屏走单轮 /screen/blind_input，主屏回退 priv")
    p.add_argument("--submit", action="store_true", help="输入后自动触发回车/搜索")
    p.add_argument("--restore-clipboard", action="store_true", help="剪贴板粘贴前后自动备份并异步恢复原内容")
    p.add_argument("--clear", action="store_true", help="输入前先清空原有内容")
    add_write_action_options(p, include_ref=True)
    p.set_defaults(func=handlers["input"])

    p = sub.add_parser("swipe", help="滑动（支持 --curve 贝塞尔弧线）")
    for axis in ("x1", "y1", "x2", "y2"):
        p.add_argument(axis, type=int)
    p.add_argument("--duration", type=int, default=300, help="毫秒")
    p.add_argument("--curve", type=float, default=None, help="中点垂直弧度偏移像素")
    p.add_argument("--norm", action="store_true", help="四个坐标都按 0-1000 归一化")
    add_write_action_options(p)
    p.set_defaults(func=handlers["swipe"])

    p = sub.add_parser("pinch", help="双指捏合/放大")
    p.add_argument("cx", type=int)
    p.add_argument("cy", type=int)
    p.add_argument("--scale", type=float, default=None, help="缩放倍率（>1 放大，<1 缩小）")
    p.add_argument("--start-dist", type=int, default=None)
    p.add_argument("--end-dist", type=int, default=None)
    p.add_argument("--angle", type=float, default=0.0, help="双指角度（度）")
    p.add_argument("--duration", type=int, default=300, help="毫秒")
    p.add_argument("--norm", action="store_true", help="中心点坐标按 0-1000 归一化")
    add_write_action_options(p)
    p.set_defaults(func=handlers["pinch"])

    p = sub.add_parser("drag", help="带起止停顿的拖拽手势（防惯性）")
    for axis in ("x1", "y1", "x2", "y2"):
        p.add_argument(axis, type=int)
    p.add_argument("--hold-start", type=int, default=300, help="起点按住毫秒")
    p.add_argument("--dwell-end", type=int, default=150, help="终点停顿毫秒")
    p.add_argument("--duration", type=int, default=500, help="移动耗时毫秒")
    p.add_argument("--norm", action="store_true", help="四个坐标按 0-1000 归一化")
    add_write_action_options(p)
    p.set_defaults(func=handlers["drag"])

    p = sub.add_parser("key", help="全局/系统按键与组合键：back/home/enter/delete/ctrl+a 等")
    p.add_argument("key")
    add_write_action_options(p)
    p.set_defaults(func=handlers["key"])

    p = sub.add_parser("batch", help="执行本地声明式批处理宏（JSON 字符串或文件路径）")
    p.add_argument("spec", help="JSON 字符串或 JSON 文件路径")
    p.add_argument("--norm", action="store_true", help="步骤坐标按 0-1000 归一化")
    add_write_action_options(p, include_wait=False)
    p.add_argument("--stop-on-error", action="store_true")
    p.add_argument("--continue-on-error", action="store_true")
    p.set_defaults(func=handlers["batch"])


def _register_query_commands(sub, handlers: dict) -> None:
    sub.add_parser("health", help="查看服务与无障碍状态").set_defaults(func=handlers["health"])

    p = sub.add_parser("apps", help="列出应用")
    p.add_argument("-q", "--query", default="", help="按名称或包名过滤")
    p.add_argument("--all", action="store_true", help="包含不可启动的应用")
    p.set_defaults(func=handlers["apps"])

    p = sub.add_parser("tree", help="读取当前屏幕结构（默认合并所有应用窗口）")
    p.add_argument("--limit", type=int, default=400)
    p.add_argument("--depth", type=int, default=60)
    p.add_argument("--package", default="", help="只读指定包名的窗口")
    p.add_argument("--raw", action="store_true", help="不过滤，返回原始节点（排查用）")
    p.add_argument("--fallback-uia", action="store_true", help="节点少于 5 个时用 uiautomator dump 兜底（仅主屏）")
    p.add_argument("--brief", action="store_true", help="精简输出：去掉区域等字段，只留文字/中心/动作标记")
    p.add_argument("--compact", action="store_true", help="输出折叠后的 @eN 紧凑语义树")
    p.add_argument("--important", action="store_true", help="按需包含非重要视图")
    p.add_argument("--diff-from", type=int, default=None, help="指定上一版本号 rev 返回增量 Diff")
    p.add_argument("--norm", action="store_true", help="将节点中心与区域换算为 0-1000 归一化坐标")
    p.add_argument("--actionable", action="store_true", help="只保留可交互节点（可点击/长按/输入/滚动/勾选）")
    add_display_options(p)
    p.set_defaults(func=handlers["tree"])

    p = sub.add_parser("find", help="按文字查找节点")
    p.add_argument("query")
    p.add_argument("--exact", action="store_true")
    p.add_argument("--limit", type=int, default=20)
    p.add_argument("--package", default="", help="只在指定包名的窗口里找")
    p.add_argument("--raw", action="store_true", help="不过滤窗口（排查用）")
    add_display_options(p)
    p.set_defaults(func=handlers["find"])

    p = sub.add_parser("wait", help="等待文字出现/消失、前台包名或界面稳定")
    p.add_argument("--text", default="", help="要等待的文字")
    p.add_argument("--desc", default="", help="要等待的 content-desc")
    p.add_argument("--gone", action="store_true", help="等待目标消失")
    p.add_argument("--stable", action="store_true", help="等待界面稳定")
    p.add_argument("--stable-ms", type=int, default=400, help="界面稳定静默阈值（毫秒）")
    p.add_argument("--any", default="", help="多条件或匹配，如 'A|B|C'")
    p.add_argument("--timeout", type=float, default=10.0, help="超时秒数，默认 10")
    p.add_argument("--interval", type=float, default=0.3, help="轮询间隔秒数，默认 0.3")
    p.add_argument("--exact", action="store_true", help="精确匹配")
    p.add_argument("--package", default="", help="只在指定包名的窗口里找/等待指定包名")
    p.add_argument("--observe", choices=["auto", "diff", "full", "visual", "none"], default=None)
    add_display_options(p)
    p.set_defaults(func=handlers["wait"])

    p = sub.add_parser("scroll-find", help="滚动查找：查找 → 滑动 → 再查找")
    p.add_argument("query", help="要查找的文字")
    p.add_argument("--max", type=int, default=5, help="最多滑动次数，默认 5")
    p.add_argument("--direction", choices=["down", "up"], default="down", help="down=向下浏览（手指上滑），up=向上浏览")
    p.add_argument("--exact", action="store_true", help="精确匹配")
    p.add_argument("--package", default="", help="只在指定包名的窗口里找")
    add_display_options(p)
    p.set_defaults(func=handlers["scroll-find"])

    p = sub.add_parser("shot", help="截屏并保存（默认 max=768 quality=65）")
    p.add_argument("file", nargs="?", help="保存路径，默认为脚本目录下的 tmp/shot.jpg")
    p.add_argument("--format", choices=["png", "jpg", "jpeg"], default="jpg")
    p.add_argument("--max", type=int, default=768, help="最长边缩放到该像素（默认 768）")
    p.add_argument("--quality", type=int, default=65, help="JPEG 质量 30-100（默认 65）")
    p.add_argument("--b64", action="store_true", help="输出 base64 到标准输出")
    p.add_argument("--grid", action="store_true", help="叠加 0-1000 半透明坐标网格（默认由服务端绘制）")
    p.add_argument("--client-grid", action="store_true", help="强制由本机 Pillow 绘制网格（兜底模式）")
    p.add_argument("--som", action="store_true", help="叠加与 @eN 句柄对齐的 Set-of-Marks 编号框")
    p.add_argument("--crop", default="", help="局部原生裁剪 X1,Y1,X2,Y2")
    p.add_argument("--norm", action="store_true", help="--crop 使用 0-1000 归一化坐标")
    add_display_options(p)
    p.set_defaults(func=handlers["shot"])

    p = sub.add_parser("current", help="当前前台应用")
    add_display_options(p)
    p.set_defaults(func=handlers["current"])

    p = sub.add_parser("notifications", help="读取、等待或直接回复通知")
    p.add_argument("--wait", action="store_true", help="长轮询等待新通知")
    p.add_argument("--package", default="", help="按包名过滤")
    p.add_argument("--limit", type=int, default=50)
    p.add_argument("--since-id", type=int, default=0)
    p.add_argument("--after-id", type=int, default=0)
    p.add_argument("--timeout", type=float, default=10.0)
    p.add_argument("--reply", nargs=2, metavar=("KEY_OR_ID", "TEXT"), help="通过 RemoteInput 后台回复指定通知")
    p.add_argument("--policy", choices=["normal", "safe"], default=None)
    p.add_argument("--confirm-token", default="")
    p.set_defaults(func=handlers["notifications"])

    p = sub.add_parser("kill-switch", help="查询或切换急停 AI 开关")
    kg = p.add_mutually_exclusive_group()
    kg.add_argument("--on", action="store_true", help="开启急停熔断")
    kg.add_argument("--off", action="store_true", help="关闭急停恢复")
    kg.add_argument("--toggle", action="store_true", help="切换急停状态")
    kg.add_argument("--status", action="store_true", help="查询当前状态（默认）")
    p.set_defaults(func=handlers["kill-switch"])

    sub.add_parser("session", help="常驻 NDJSON 标准输入/输出交互模式（复用连接）").set_defaults(func=handlers["session"])

    p = sub.add_parser("replay", help="生成/导出 --trace 轨迹回放 HTML 与可选 MP4")
    p.add_argument("trace_dir", help="轨迹目录")
    p.add_argument("--video", action="store_true", help="调用 ffmpeg 合成 replay.mp4")
    p.add_argument("--out", default="", help="视频输出路径")
    p.set_defaults(func=handlers["replay"])

    sub.add_parser("selftest", help="一键验收：健康/无障碍/应用/读屏").set_defaults(func=handlers["selftest"])


def _register_vscreen_commands(sub, handlers: dict) -> None:
    p = sub.add_parser("vscreen", help="后台虚拟屏：create / status / clear / destroy / slots")
    vs = p.add_subparsers(dest="vscreen_command", required=True)
    vc = vs.add_parser("create", help="通过 priv 启动 shell 虚拟屏核心")
    for dim in ("--width", "--height", "--dpi"):
        vc.add_argument(dim, type=int, default=None)
    vc.add_argument("--preset", choices=["fast", "default"], default=None, help="fast=720x1560 @280")
    vc.add_argument("--independent-power", action="store_true", default=False, help="实验特性：尝试申请独立亮屏/解锁标志")
    vc.add_argument("--max-slots", type=int, default=None, help="核心最大虚拟屏槽位数 (1-3)")
    vc.add_argument("--idle-exit", type=int, default=600, help="闲置多少秒自动销毁（默认 600），0=不自动退出")
    vc.add_argument("--force", action="store_true", help="先销毁现有的虚拟屏")
    vc.set_defaults(func=handlers["vscreen_create"])

    vst = vs.add_parser("status", help="查看虚拟屏状态")
    vst.add_argument("--display", type=int, default=0)
    vst.set_defaults(func=handlers["vscreen_status"])

    vcl = vs.add_parser("clear", help="清掉虚拟屏残留弹窗/协议框并退回桌面（不碰主屏）")
    vcl.add_argument("--display", type=int, default=0, help="指定虚拟屏 display_id（默认自动查找当前活跃虚拟屏）")
    vcl.set_defaults(func=handlers["vscreen_clear"])

    vd = vs.add_parser("destroy", help="销毁虚拟屏并清理注册")
    vd.set_defaults(func=handlers["vscreen_destroy"])

    vsl = vs.add_parser("slots", help="查看或管理多虚拟屏槽位")
    vsl.add_argument("--create", action="store_true", help="在同一核心中新增槽位")
    vsl.add_argument("--preset", choices=["fast", "default"], default=None)
    for dim in ("--width", "--height", "--dpi"):
        vsl.add_argument(dim, type=int, default=None)
    vsl.add_argument("--destroy", type=int, default=None, help="销毁指定 display_id 槽位")
    vsl.add_argument("--idle", type=int, default=None, help="挂起指定 display_id Surface")
    vsl.add_argument("--resume", type=int, default=None, help="恢复指定 display_id Surface")
    vsl.set_defaults(func=handlers["vscreen_slots"])

    for sp in (vc, vst, vcl, vd, vsl):
        sp.add_argument("--json", action="store_true", default=argparse.SUPPRESS, help=argparse.SUPPRESS)


def build_parser(*, default_url: str, epilog: str, handlers: dict) -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="DroidHand 本地控制命令行（127.0.0.1:18765）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=epilog,
    )
    parser.add_argument("--url", default=None, help=f"服务地址，默认 {default_url}")
    parser.add_argument("--token", default=None, help="访问 Token（推荐用 DROIDHAND_TOKEN 环境变量）")
    parser.add_argument("--timeout", type=float, default=30.0, help="请求超时秒数")
    parser.add_argument("--json", action="store_true", help="输出原始 JSON")
    parser.add_argument("--trace", default=None, help="录制 JSONL + 轨迹标注关键帧 + replay.html 到指定目录")

    sub = parser.add_subparsers(dest="command", required=True)
    _register_query_commands(sub, handlers)
    _register_action_commands(sub, handlers)
    _register_vscreen_commands(sub, handlers)

    # 让 --json 和 --trace 放在子命令后面也生效（例如 tree --json）。
    # default=SUPPRESS 很关键：子命令未显式传时不能覆盖顶层值。
    for subparser in sub.choices.values():
        subparser.add_argument("--json", action="store_true", default=argparse.SUPPRESS, help=argparse.SUPPRESS)
        subparser.add_argument("--trace", default=argparse.SUPPRESS, help=argparse.SUPPRESS)
    return parser


def cmd_session(client: Client, args, *, dispatch_fn=None) -> int:
    """常驻 NDJSON 交互模式：复用单个 Keep-Alive Client 连续处理指令。"""
    for raw_line in sys.stdin:
        line = raw_line.strip()
        if not line:
            continue
        req_id = None
        try:
            req = json.loads(line)
        except json.JSONDecodeError as exc:
            sys.stdout.write(json.dumps({"ok": False, "error": "invalid_json", "detail": str(exc)}, ensure_ascii=False) + "\n")
            sys.stdout.flush()
            continue

        if not isinstance(req, dict):
            sys.stdout.write(json.dumps({"ok": False, "error": "invalid_request"}, ensure_ascii=False) + "\n")
            sys.stdout.flush()
            continue

        req_id = req.get("id")
        cmd_name = str(req.get("cmd") or req.get("command") or "").strip().lower()
        if cmd_name in ("quit", "exit"):
            resp = {"ok": True, "closed": True}
            if req_id is not None:
                resp["id"] = req_id
            sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
            sys.stdout.flush()
            return 0

        try:
            if "path" in req:
                method = str(req.get("method") or ("POST" if req.get("body") is not None else "GET")).upper()
                res = client.json(str(req["path"]), method, req.get("body"))
                out_obj = {"ok": bool(res.get("ok")), "result": res}
            else:
                if not callable(dispatch_fn):
                    raise CliError("session 缺少命令分派器", code=2, error="session_error")
                argv_list = req.get("argv")
                if not isinstance(argv_list, list):
                    cmd = req.get("cmd") or req.get("command")
                    extra_args = req.get("args") or []
                    if not cmd:
                        raise CliError("session 请求缺少 argv / cmd / path", code=2, error="invalid_arguments")
                    argv_list = [str(cmd)] + [str(a) for a in extra_args]
                else:
                    argv_list = [str(a) for a in argv_list]
                if "--json" not in argv_list:
                    argv_list = ["--json"] + argv_list

                buf, err_buf = io.StringIO(), io.StringIO()
                try:
                    with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(err_buf):
                        rc = dispatch_fn(argv_list, shared_client=client)
                    txt = buf.getvalue().strip()
                    try:
                        parsed = json.loads(txt) if txt else {"ok": rc == 0}
                    except Exception:
                        parsed = {"ok": rc == 0, "output": txt}
                    out_obj = {"ok": rc == 0 and bool(parsed.get("ok", True)), "rc": rc, "result": parsed}
                except SystemExit as exc:
                    exit_code = exc.code if isinstance(exc.code, int) else 2
                    err_msg = redact_secrets((err_buf.getvalue() or buf.getvalue() or "").strip())
                    if exit_code == 0:
                        out_obj = {"ok": True, "rc": 0, "result": {"ok": True, "output": err_msg}}
                    else:
                        out_obj = {
                            "ok": False, "rc": exit_code,
                            "result": {"ok": False, "error": "invalid_arguments",
                                       "detail": err_msg[:400] or f"exit {exit_code}"},
                        }
        except CliError as exc:
            out_obj = {"ok": False, "rc": exc.code,
                       "result": {"ok": False, "error": exc.error, "detail": redact_secrets(str(exc))}}
        except BridgeTransportError as exc:
            out_obj = {"ok": False, "rc": 1, "result": exc.to_payload(client.base)}
        except Exception as exc:
            out_obj = {"ok": False, "rc": 1,
                       "result": {"ok": False, "error": "session_error", "detail": redact_secrets(str(exc))}}

        if req_id is not None:
            out_obj["id"] = req_id
        sys.stdout.write(json.dumps(out_obj, ensure_ascii=False) + "\n")
        sys.stdout.flush()
    return 0


def cmd_selftest(client: Client, args) -> int:
    json_mode = bool(getattr(args, "json", False))
    failures = 0
    try:
        health = client.json("/health")
    except urllib.error.URLError as exc:
        if (getattr(args, "_autodiscover_pending", False)
                and isinstance(exc.reason, ConnectionRefusedError)
                and not getattr(exc, "outcome_unknown", False)):
            raise
        if json_mode:
            print_json({"ok": False, "error": "bridge_unreachable", "detail": redact_secrets(str(exc)),
                        "hint": "请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。"})
        else:
            print(f"FAIL  连接本地桥：{redact_secrets(str(exc))}")
            print("      请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。")
        return 2
    except Exception as exc:
        if json_mode:
            print_json({"ok": False, "error": "bridge_unreachable", "detail": redact_secrets(str(exc)),
                        "hint": "请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。"})
        else:
            print(f"FAIL  连接本地桥：{redact_secrets(str(exc))}")
            print("      请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。")
        return 2

    ok = bool(health.get("ok") and health.get("service") == "droidhand")
    failures += 0 if ok else 1
    accessible = bool(health.get("accessibility"))
    failures += 0 if accessible else 1

    apps = client.json("/apps?launchable=1")
    app_count = apps.get("count", 0)
    apps_ok = bool(apps.get("ok") and app_count > 0)
    failures += 0 if apps_ok else 1

    tree = client.json("/screen/tree?limit=120")
    tree_count, skipped = tree.get("count", 0), 0
    if not tree.get("ok") and tree.get("error") == "no_active_window":
        skipped, tree_ok = 1, True
    else:
        tree_ok = bool(tree.get("ok") and tree_count > 0)
        failures += 0 if tree_ok else 1

    current = client.json("/screen/current")
    current_ok = bool(current.get("ok"))
    failures += 0 if current_ok else 1

    summary_payload = {
        "ok": failures == 0, "failures": failures, "skipped": skipped,
        "checks": {
            "health": {"ok": ok, "error": health.get("error")},
            "accessibility": {"ok": accessible},
            "apps": {"ok": apps_ok, "count": app_count, "error": apps.get("error")},
            "tree": {"ok": tree_ok, "skipped": skipped > 0, "count": tree_count,
                     "windowCount": tree.get("windowCount", 0), "package": tree.get("package", ""),
                     "error": tree.get("error")},
            "current": {"ok": current_ok, "package": current.get("package", ""), "error": current.get("error")},
        },
    }
    capture_last_result(args, summary_payload)
    if json_mode:
        print_json(summary_payload)
        return 0 if failures == 0 else 1

    print(("PASS" if ok else "FAIL") + "  /health")
    print(("PASS" if accessible else "FAIL") + "  无障碍服务已连接")
    print(("PASS" if apps_ok else "FAIL") + f"  应用列表（{app_count} 个可启动应用）")
    if skipped:
        print("SKIP  读屏（当前只有 DroidHand/系统窗口；打开任意应用后再跑）")
    else:
        print(("PASS" if tree_ok else "FAIL")
              + f"  读屏（{tree_count} 个节点，{tree.get('windowCount', 0)} 个窗口，"
                f"{tree.get('took_ms', '?')} ms，当前 {tree.get('package', '?')}）")
    print(("PASS" if current_ok else "FAIL") + f"  /screen/current（{current.get('package', '?')}）")
    if failures == 0:
        print(f"\n无失败（{skipped} 项跳过）。" if skipped else "\n全部通过。")
        return 0
    print(f"\n{failures} 项未通过。")
    return 1
