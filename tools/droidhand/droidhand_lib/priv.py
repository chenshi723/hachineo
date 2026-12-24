# SPDX-License-Identifier: Apache-2.0
"""Host privileged channel (`priv` / Shizuku) adapter for DroidHand CLI."""

from __future__ import annotations

import shutil
import subprocess

from .client import redact_secrets


def priv_binary(which_fn=None):
    resolver = which_fn or shutil.which
    return resolver("priv")


def run_priv_raw(argv, timeout: float = 60.0, *, text: bool = True,
                 binary=None, which_fn=None, run_fn=None):
    """Run a `priv -- <argv>` command without swallowing TimeoutExpired/FileNotFoundError."""
    resolved = priv_binary(which_fn) if binary is None else binary
    if resolved is None:
        raise FileNotFoundError("priv_not_available")
    runner = run_fn or subprocess.run
    return runner([resolved, "--"] + list(argv), capture_output=True, text=text, timeout=timeout)


def run_priv(argv, timeout: float = 60.0, *, binary=None, which_fn=None, run_fn=None):
    """同步执行一条 priv 命令；不使用 shell，避免 & / 引号被宿主拦截。"""
    resolved = priv_binary(which_fn) if binary is None else binary
    if resolved is None:
        raise RuntimeError("priv_not_available")
    runner = run_fn or subprocess.run
    try:
        return runner([resolved, "--"] + list(argv), capture_output=True,
                      text=True, timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        detail = (exc.stdout or "") if isinstance(exc.stdout, str) else ""
        raise RuntimeError(
            "priv_timeout" + (f": {redact_secrets(detail).strip()[:200]}" if detail else "")
        ) from exc


def coerce_text(value) -> str:
    if value is None:
        return ""
    if isinstance(value, (bytes, bytearray)):
        return bytes(value).decode("utf-8", "replace")
    return str(value)


def priv_denied(result) -> bool:
    if result is None:
        return False
    text = coerce_text(result.stdout) + coerce_text(result.stderr)
    return result.returncode == 126 or "没有允许" in text or "没有执行" in text


def priv_denied_hint() -> str:
    return ("priv 命令没有获批：请在 cccodroid 的确认提示里点“允许”，"
            "或在 设置 → 设备与权限 打开“特权命令不再逐条确认”。")


def apk_path_via_priv(run_priv_fn=None) -> str:
    runner = run_priv_fn or run_priv
    result = runner(["pm", "path", "com.local.droidhand"], timeout=20)
    if priv_denied(result):
        raise RuntimeError("priv_denied: " + priv_denied_hint())
    output = (result.stdout or "") + (result.stderr or "")
    for line in output.splitlines():
        line = line.strip()
        if line.startswith("package:"):
            return line[len("package:"):]
    raise RuntimeError("pm_path_failed: " + redact_secrets(output).strip()[:200])


def proc_cmdline(pid, run_priv_fn=None) -> str:
    """读取 /proc/<pid>/cmdline；读不到（已退出/无权限）返回空串。"""
    runner = run_priv_fn or run_priv
    try:
        result = runner(["/system/bin/cat", f"/proc/{int(pid)}/cmdline"], timeout=5)
    except (RuntimeError, ValueError):
        return ""
    if result.returncode != 0 or priv_denied(result):
        return ""
    return ((result.stdout or "") + (result.stderr or "")).replace("\x00", " ")


def pid_is_vscore(pid, run_priv_fn=None) -> bool:
    text = proc_cmdline(pid, run_priv_fn=run_priv_fn)
    return bool(text and "app_process" in text and "VsCore" in text)


def pid_alive(pid, run_priv_fn=None):
    """True/False，无法确认时返回 None（调用方按“仍存活”保守处理）。"""
    runner = run_priv_fn or run_priv
    try:
        result = runner(["/system/bin/kill", "-0", str(int(pid))], timeout=5)
    except (RuntimeError, ValueError):
        return None
    if priv_denied(result):
        return None
    if result.returncode == 0:
        return True
    output = ((result.stderr or "") + (result.stdout or "")).lower()
    if "no such process" in output or "esrch" in output:
        return False
    return None


def core_process_gone(pid, *, pid_alive_fn=None, pid_is_vscore_fn=None) -> bool:
    if not pid:
        return True
    alive_fn = pid_alive_fn or pid_alive
    vscore_fn = pid_is_vscore_fn or pid_is_vscore
    alive = alive_fn(pid)
    if alive is False:
        return True
    if alive is True:
        # PID 已被复用给其他进程时，原 VsCore 也已经退出。
        return not vscore_fn(pid)
    return False
