# SPDX-License-Identifier: Apache-2.0
"""Trace recording, secret/protected redaction, and HTML/MP4 replay generation."""

from __future__ import annotations

import base64
import html
import json
import os
import shutil
import subprocess
import tempfile
import time

from .client import (
    CliError,
    Client,
    die,
    header_int,
    is_host_package,
    is_protected_package,
    print_json,
    redact_secrets,
)
from .images import annotate_action_frame

_TRACE_SECRET_VALUE_FLAGS = frozenset({
    "--token", "--confirm-token", "--x-droidhand-token",
    "--x-droidhand-vscreen", "--core-id", "--password", "--passcode", "--secret",
})
_TRACE_GLOBAL_VALUE_FLAGS = frozenset({
    "--url", "--token", "--timeout", "--trace",
})
_TRACE_INPUT_VALUE_FLAGS = frozenset({
    "--x", "--y", "--package", "--display", "--observe",
    "--policy", "--confirm-token", "--ref", "--rev", "--sig", "--wait",
    "--text",
})


def is_sensitive_trace_data(obj, _depth: int = 0) -> bool:
    if _depth > 16:
        return False
    if isinstance(obj, dict):
        if obj.get("error") in ("protected_package_blocked", "password_field_refused"):
            return True
        if obj.get("password") is True:
            return True
        for key in ("package", "pkg"):
            pkg = obj.get(key)
            if isinstance(pkg, str) and (is_protected_package(pkg) or is_host_package(pkg)):
                return True
        for pkg in (obj.get("packages") or []):
            if isinstance(pkg, str) and (is_protected_package(pkg) or is_host_package(pkg)):
                return True
        for nested_key in ("match", "matches", "nodes", "observation", "results",
                           "notifications", "notification"):
            val = obj.get(nested_key)
            if val is not None and is_sensitive_trace_data(val, _depth + 1):
                return True
        return False
    if isinstance(obj, (list, tuple)):
        return any(is_sensitive_trace_data(item, _depth + 1) for item in obj)
    return False


def sanitize_trace_result(res):
    sensitive = is_sensitive_trace_data(res)
    cleaned = redact_secrets(res)
    if not isinstance(cleaned, dict):
        return cleaned, sensitive
    out = dict(cleaned)
    # 始终避免把大段 base64 图片塞进 trace.jsonl
    for key in ("base64", "preview_base64"):
        if key in out:
            out[key] = "<omitted>"
    if isinstance(out.get("observation"), dict):
        obs = dict(out["observation"])
        if isinstance(obs.get("image"), dict):
            img = dict(obs["image"])
            if "base64" in img:
                img["base64"] = "<omitted>"
            obs["image"] = img
        out["observation"] = obs
    if sensitive:
        for field in ("nodes", "text", "compact_text", "diff", "image", "match", "matches"):
            out.pop(field, None)
        if isinstance(out.get("observation"), dict):
            out["observation"] = {"mode": "blocked", "error": "protected_package_blocked"}
        out["redacted"] = True
        out["protected_stopped"] = True
    return out, sensitive


def redact_trace_argv(argv, command: str, sensitive: bool, args=None) -> list[str]:
    raw = [str(item) for item in (argv or [])]
    out: list[str] = []
    skip_next_secret = False
    for item in raw:
        if skip_next_secret:
            out.append("***")
            skip_next_secret = False
            continue
        low = item.lower()
        if low in _TRACE_SECRET_VALUE_FLAGS:
            out.append(item)
            skip_next_secret = True
            continue
        eq_idx = item.find("=")
        if eq_idx > 0 and low[:eq_idx] in _TRACE_SECRET_VALUE_FLAGS:
            out.append(item[:eq_idx + 1] + "***")
            continue
        out.append(redact_secrets(item))

    if sensitive and command == "input":
        # 找到真正的 input 子命令位置，脱敏其位置文本参数与 --text 参数（不假设位于索引 0）
        sub_idx = -1
        i = 0
        while i < len(out):
            tok = out[i]
            if tok in _TRACE_GLOBAL_VALUE_FLAGS:
                i += 2
                continue
            if "=" in tok and tok.split("=", 1)[0] in _TRACE_GLOBAL_VALUE_FLAGS:
                i += 1
                continue
            if tok.startswith("-"):
                i += 1
                continue
            if tok == "input":
                sub_idx = i
            break
        if sub_idx >= 0:
            j = sub_idx + 1
            while j < len(out):
                tok = out[j]
                if tok == "--text" and j + 1 < len(out):
                    out[j + 1] = "***"
                    j += 2
                    continue
                if tok.startswith("--text="):
                    out[j] = "--text=***"
                    j += 1
                    continue
                if tok in _TRACE_INPUT_VALUE_FLAGS:
                    j += 2
                    continue
                if "=" in tok and tok.split("=", 1)[0] in _TRACE_INPUT_VALUE_FLAGS:
                    j += 1
                    continue
                if tok.startswith("-"):
                    j += 1
                    continue
                out[j] = "***"
                j += 1
        raw_text = getattr(args, "text", None) if args is not None else None
        if isinstance(raw_text, str) and raw_text:
            for k in range(max(0, sub_idx + 1), len(out)):
                if out[k] == raw_text:
                    out[k] = "***"
    return out


def load_trace_events(trace_dir: str, *, strict: bool = False) -> tuple[list[dict], list[dict]]:
    """读取 trace.jsonl；strict=False 跳过损坏/非对象行并记录，strict=True 抛 CliError。"""
    jsonl_path = os.path.join(trace_dir, "trace.jsonl")
    events: list[dict] = []
    bad_lines: list[dict] = []
    if not os.path.isfile(jsonl_path):
        return events, bad_lines
    with open(jsonl_path, "r", encoding="utf-8", errors="replace") as handle:
        for lineno, raw_line in enumerate(handle, start=1):
            line = raw_line.strip()
            if not line:
                continue
            try:
                parsed = json.loads(line)
            except json.JSONDecodeError as exc:
                if strict:
                    raise CliError(
                        f"trace.jsonl 第 {lineno} 行 JSON 解析失败：{exc}",
                        error="invalid_trace_jsonl",
                        code=2,
                        extra={"line": lineno},
                    ) from exc
                bad_lines.append({"line": lineno, "error": str(exc)})
                continue
            if not isinstance(parsed, dict):
                if strict:
                    raise CliError(
                        f"trace.jsonl 第 {lineno} 行不是 JSON 对象",
                        error="invalid_trace_jsonl",
                        code=2,
                        extra={"line": lineno},
                    )
                bad_lines.append({"line": lineno, "error": "not_json_object"})
                continue
            events.append(parsed)
    return events, bad_lines


def generate_replay_html(trace_dir: str, *, strict: bool = False) -> str:
    events, _ = load_trace_events(trace_dir, strict=strict)

    cards = []
    for ev in events:
        step = html.escape(str(ev.get("step", "?")), quote=True)
        cmd = html.escape(str(ev.get("command", "")), quote=True)
        ts = html.escape(str(ev.get("ts", "")), quote=True)
        rc = html.escape(str(ev.get("rc", "")), quote=True)
        display = html.escape(str(ev.get("display", 0)), quote=True)
        argv_str = html.escape(" ".join(str(a) for a in (ev.get("argv") or [])), quote=True)
        stopped = bool(ev.get("protected_stopped"))
        badge = '<span class="badge warn">PROTECTED_REDACTED</span>' if stopped else ""
        frame_rel = ev.get("keyframe")
        img_html = ""
        if isinstance(frame_rel, str) and frame_rel and not stopped:
            safe_rel = html.escape(frame_rel, quote=True)
            img_html = f'<div class="frame"><img src="{safe_rel}" alt="step {step}"></div>'
        detail_json = html.escape(json.dumps(ev, ensure_ascii=False, indent=2), quote=True)
        cards.append(
            f'<section class="card">'
            f'<header><strong>#{step} {cmd}</strong> {badge} '
            f'<span class="meta">display={display} rc={rc} {ts}</span></header>'
            f'<div class="argv">{argv_str}</div>'
            f'{img_html}'
            f'<pre>{detail_json}</pre>'
            f'</section>'
        )

    doc = (
        "<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'>"
        "<title>DroidHand Trace Replay</title>"
        "<style>"
        "body{font-family:system-ui,-apple-system,sans-serif;background:#111;color:#eee;margin:20px;}"
        ".card{background:#1b1b1f;border:1px solid #333;border-radius:8px;padding:14px;margin-bottom:16px;}"
        ".meta{color:#aaa;font-size:12px;margin-left:8px;}"
        ".argv{font-family:monospace;font-size:12px;color:#80d8ff;margin:6px 0;word-break:break-all;}"
        ".badge.warn{background:#b71c1c;color:#fff;padding:2px 6px;border-radius:4px;font-size:11px;}"
        ".frame img{max-width:340px;border-radius:6px;border:1px solid #444;margin:8px 0;}"
        "pre{background:#0d0d10;padding:10px;border-radius:6px;overflow:auto;max-height:240px;font-size:12px;}"
        "</style></head><body>"
        "<h1>DroidHand 执行轨迹回放</h1>"
        + ("\n".join(cards) if cards else "<p>暂无轨迹记录。</p>")
        + "</body></html>"
    )
    out_path = os.path.join(trace_dir, "replay.html")
    with open(out_path, "w", encoding="utf-8") as handle:
        handle.write(doc)
    try:
        os.chmod(out_path, 0o600)
    except OSError:
        pass  # best-effort private permissions on filesystems without chmod support
    return out_path


class TraceRecorder:
    def __init__(self, trace_dir: str, *, annotate_fn=annotate_action_frame):
        self.trace_dir = os.path.abspath(trace_dir)
        self.frames_dir = os.path.join(self.trace_dir, "frames")
        self._annotate_fn = annotate_fn
        os.makedirs(self.trace_dir, mode=0o700, exist_ok=True)
        os.makedirs(self.frames_dir, mode=0o700, exist_ok=True)
        self.jsonl_path = os.path.join(self.trace_dir, "trace.jsonl")

    def _next_step(self) -> int:
        if not os.path.isfile(self.jsonl_path):
            return 1
        try:
            with open(self.jsonl_path, "r", encoding="utf-8") as handle:
                return sum(1 for line in handle if line.strip()) + 1
        except OSError:
            return 1

    def _extract_embedded_frame(self, raw_result, command: str):
        frame_bytes = None
        screen_dims = None
        if not isinstance(raw_result, dict):
            return frame_bytes, screen_dims
        obs = raw_result.get("observation")
        if isinstance(obs, dict):
            screen_dims = obs.get("screen")
            img_obj = obs.get("image")
            if isinstance(img_obj, dict) and img_obj.get("base64"):
                try:
                    frame_bytes = base64.b64decode(img_obj["base64"])
                except Exception:
                    frame_bytes = None
        if frame_bytes is None and raw_result.get("preview_base64"):
            try:
                frame_bytes = base64.b64decode(raw_result["preview_base64"])
            except Exception:
                frame_bytes = None
        if frame_bytes is None and command == "shot" and raw_result.get("file"):
            try:
                with open(raw_result["file"], "rb") as handle:
                    frame_bytes = handle.read()
                screen_dims = raw_result.get("screen")
            except OSError:
                frame_bytes = None
        return frame_bytes, screen_dims

    def record_step(self, client: Client, args, rc: int, argv) -> None:
        step = self._next_step()
        display = int(getattr(args, "display", 0) or 0)
        command = getattr(args, "command", "")
        raw_result = getattr(args, "_last_result", None)
        sanitized_res, sensitive = sanitize_trace_result(raw_result)

        keyframe_rel = None
        if not sensitive and command not in ("session", "replay", "kill-switch", "health", "apps"):
            frame_bytes, screen_dims = self._extract_embedded_frame(raw_result, command)

            if frame_bytes is None and command != "shot":
                try:
                    q = "format=jpg&quality=65&max=768" + (f"&display={display}" if display > 0 else "")
                    shot_data, shot_ctype = client.raw("/screen/shot?" + q)
                    if isinstance(shot_data, dict):
                        if is_sensitive_trace_data(shot_data):
                            sensitive = True
                            if isinstance(sanitized_res, dict):
                                for field in ("nodes", "text", "compact_text", "diff", "image", "match", "matches"):
                                    sanitized_res.pop(field, None)
                                sanitized_res["protected_stopped"] = True
                                sanitized_res["redacted"] = True
                    elif isinstance(shot_ctype, str) and shot_ctype.lower().startswith("image/"):
                        frame_bytes = shot_data
                        hdrs = getattr(client, "last_headers", None)
                        if isinstance(hdrs, dict):
                            sw = header_int(hdrs, "X-DroidHand-Screen-Width")
                            sh = header_int(hdrs, "X-DroidHand-Screen-Height")
                            if sw and sh:
                                screen_dims = [sw, sh]
                except Exception:
                    frame_bytes = None  # best-effort keyframe capture; keep recording JSONL

            if frame_bytes and not sensitive:
                annotated = self._annotate_fn(frame_bytes, command, args, screen_dims)
                rel = os.path.join("frames", f"step-{step:04d}.jpg")
                abs_frame = os.path.join(self.trace_dir, rel)
                with open(abs_frame, "wb") as handle:
                    handle.write(annotated)
                try:
                    os.chmod(abs_frame, 0o600)
                except OSError:
                    pass  # best-effort private permissions on keyframe file
                keyframe_rel = rel

        safe_argv = redact_trace_argv(argv, command, sensitive, args=args)

        event = {
            "step": step,
            "ts": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "command": command,
            "display": display,
            "rc": rc,
            "argv": safe_argv,
            "protected_stopped": bool(sensitive),
            "result": sanitized_res,
        }
        if keyframe_rel:
            event["keyframe"] = keyframe_rel
        with open(self.jsonl_path, "a", encoding="utf-8") as handle:
            handle.write(json.dumps(event, ensure_ascii=False) + "\n")
        try:
            os.chmod(self.jsonl_path, 0o600)
        except OSError:
            pass  # best-effort private permissions on trace.jsonl
        generate_replay_html(self.trace_dir)


def cmd_replay(client, args, *, which_fn=None, run_fn=None) -> int:
    trace_dir = os.path.abspath(args.trace_dir)
    if not os.path.isdir(trace_dir):
        die(f"轨迹目录不存在：{args.trace_dir}", code=2, error="trace_not_found")
    html_path = generate_replay_html(trace_dir)
    out = {"ok": True, "trace_dir": trace_dir, "replay_html": html_path}
    resolve_bin = which_fn or shutil.which
    exec_proc = run_fn or subprocess.run

    if getattr(args, "video", False):
        ffmpeg = resolve_bin("ffmpeg")
        if not ffmpeg:
            out.update({"ok": False, "error": "ffmpeg_not_available",
                        "hint": "需要安装 ffmpeg 才能合成 MP4 视频"})
            if args.json:
                print_json(out)
            else:
                print("失败：未找到 ffmpeg（已生成 replay.html）")
            return 1
        frames_dir = os.path.join(trace_dir, "frames")
        frames = sorted(
            f for f in (os.listdir(frames_dir) if os.path.isdir(frames_dir) else [])
            if f.lower().endswith((".jpg", ".jpeg", ".png"))
        )
        if not frames:
            out.update({"ok": False, "error": "no_keyframes",
                        "hint": "轨迹目录中没有可用关键帧图片"})
            if args.json:
                print_json(out)
            else:
                print("失败：轨迹目录中没有关键帧图片")
            return 1
        out_mp4 = os.path.abspath(args.out) if getattr(args, "out", "") else os.path.join(trace_dir, "replay.mp4")
        concat_path = None
        try:
            with tempfile.NamedTemporaryFile(
                mode="w", encoding="utf-8", dir=trace_dir, prefix=".concat.", suffix=".txt", delete=False
            ) as cf:
                concat_path = cf.name
                for name in frames:
                    abs_f = os.path.join(frames_dir, name).replace("'", "'\\''")
                    cf.write(f"file '{abs_f}'\nduration 0.6\n")
                abs_last = os.path.join(frames_dir, frames[-1]).replace("'", "'\\''")
                cf.write(f"file '{abs_last}'\n")
            proc = exec_proc(
                [ffmpeg, "-y", "-f", "concat", "-safe", "0", "-i", concat_path,
                 "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2", "-c:v", "libx264",
                 "-pix_fmt", "yuv420p", out_mp4],
                capture_output=True, text=True, timeout=60,
            )
            if proc.returncode != 0:
                out.update({"ok": False, "error": "ffmpeg_failed",
                            "detail": redact_secrets(proc.stderr or proc.stdout or "")[:300]})
                if args.json:
                    print_json(out)
                else:
                    print(f"失败：ffmpeg 合成失败 {out['detail']}")
                return 1
            out["video"] = out_mp4
        finally:
            if concat_path:
                try:
                    os.unlink(concat_path)
                except OSError:
                    pass  # best-effort concat manifest cleanup

    if args.json:
        print_json(out)
    else:
        print(f"已生成回放：{html_path}" + (f" · 视频：{out['video']}" if out.get("video") else ""))
    return 0
