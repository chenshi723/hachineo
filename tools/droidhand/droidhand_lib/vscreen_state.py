# SPDX-License-Identifier: Apache-2.0
"""Virtual screen state file persistence, flock locking, core probing, and display resolution."""

from __future__ import annotations

import contextlib
import fcntl
import json
import os
import tempfile
import threading
import time
import urllib.request

from . import priv as dh_priv
from .client import LOCAL_HTTP, Client, is_read_only_bridge_request

VS_BOOTSTRAP_PREFIX = "DROIDHAND_VSCREEN_STARTED "
VS_ERROR_PREFIX = "DROIDHAND_VSCREEN_ERROR "
VS_CORE_HEADER = "X-DroidHand-Vscreen"
VS_MAX_DIMENSION = 2560
VS_MAX_PIXELS = 4_000_000

_VS_THREAD_LOCK = threading.RLock()
_VS_LOCK_LOCAL = threading.local()


def vscreen_tmp_dir(root_dir: str) -> str:
    return os.path.join(os.path.abspath(root_dir), "tmp")


def vscreen_state_file(root_dir: str) -> str:
    return os.path.join(vscreen_tmp_dir(root_dir), "vscreen-state.json")


def core_request(port, token, path, method: str = "GET", payload=None, timeout: float = 5.0):
    url = f"http://127.0.0.1:{int(port)}{path}"
    data = None
    headers = {VS_CORE_HEADER: token}
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    request = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with LOCAL_HTTP.open(request, timeout=timeout) as response:
            body = response.read()
            ctype = response.headers.get("Content-Type", "")
            if ctype.startswith("image/"):
                return body, ctype
            try:
                return json.loads(body.decode("utf-8")), ctype
            except Exception:
                return body, ctype
    except Exception:
        return None


@contextlib.contextmanager
def vscreen_state_lock(state_file: str):
    state_dir = os.path.dirname(os.path.abspath(state_file))
    os.makedirs(state_dir, exist_ok=True)
    lock_path = os.path.join(state_dir, "vscreen-state.lock")
    with _VS_THREAD_LOCK:
        depths = getattr(_VS_LOCK_LOCAL, "depths", None)
        if depths is None:
            depths = {}
            _VS_LOCK_LOCAL.depths = depths
        depth = depths.get(lock_path, 0)
        fd = None
        if depth == 0:
            fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
            try:
                os.chmod(lock_path, 0o600)
            except OSError:
                pass  # best-effort chmod on lock file
            try:
                fcntl.flock(fd, fcntl.LOCK_EX)
            except Exception:
                os.close(fd)
                raise
        depths[lock_path] = depth + 1
        try:
            yield
        finally:
            depths[lock_path] = depth
            if depth == 0:
                depths.pop(lock_path, None)
                try:
                    fcntl.flock(fd, fcntl.LOCK_UN)
                finally:
                    os.close(fd)


def load_vscreen_state(state_file: str):
    with vscreen_state_lock(state_file):
        try:
            with open(state_file, "r", encoding="utf-8") as handle:
                return json.load(handle)
        except Exception:
            return None


def save_vscreen_state(state, state_file: str) -> None:
    with vscreen_state_lock(state_file):
        state_dir = os.path.dirname(os.path.abspath(state_file))
        os.makedirs(state_dir, exist_ok=True)
        tmp_path = None
        try:
            with tempfile.NamedTemporaryFile(
                mode="w", encoding="utf-8", dir=state_dir,
                prefix=".vscreen-state.", suffix=".tmp", delete=False,
            ) as handle:
                tmp_path = handle.name
                os.chmod(tmp_path, 0o600)
                json.dump(state, handle, ensure_ascii=False, indent=2)
                handle.flush()
                os.fsync(handle.fileno())
            os.chmod(tmp_path, 0o600)
            os.replace(tmp_path, state_file)
            tmp_path = None
        finally:
            if tmp_path:
                try:
                    os.unlink(tmp_path)
                except OSError:
                    pass  # best-effort cleanup of temp vscreen state file


def clear_vscreen_state(state_file: str) -> None:
    with vscreen_state_lock(state_file):
        try:
            os.unlink(state_file)
        except FileNotFoundError:
            pass  # state file already absent


def core_gone(state, *, core_request_fn=None, core_process_gone_fn=None) -> bool:
    if not state:
        return True
    req_fn = core_request_fn or core_request
    proc_gone_fn = core_process_gone_fn or dh_priv.core_process_gone
    port = state.get("port")
    if port:
        ping = req_fn(port, state.get("token"), "/ping", timeout=0.6)
        if isinstance(ping, tuple):
            ping = ping[0]
        if (isinstance(ping, dict) and ping.get("ok")
                and ping.get("service") == "droidhand-vscreen"):
            expected_display = state.get("display_id")
            ping_display = ping.get("display_id")
            if expected_display is None or ping_display is None:
                return False
            try:
                if int(ping_display) == int(expected_display):
                    return False
            except (TypeError, ValueError):
                pass  # non-numeric display_id falls back to process check
    return proc_gone_fn(state.get("pid"))


class VscreenRuntime:
    """Explicit dependency bundle for virtual screen state & privileged operations."""

    def __init__(
        self,
        state_file: str,
        *,
        priv_binary_fn=None,
        run_priv_fn=None,
        apk_path_fn=None,
        core_request_fn=None,
        pid_alive_fn=None,
        pid_is_vscore_fn=None,
        core_process_gone_fn=None,
        core_gone_fn=None,
        display_size_cache: dict | None = None,
        sleep_fn=None,
        time_fn=None,
        monotonic_fn=None,
    ):
        self.state_file = state_file
        self.priv_binary = priv_binary_fn or dh_priv.priv_binary
        self.run_priv = run_priv_fn or dh_priv.run_priv
        self.apk_path_via_priv = apk_path_fn or (lambda: dh_priv.apk_path_via_priv(self.run_priv))
        self.core_request = core_request_fn or core_request
        self.pid_alive = pid_alive_fn or (lambda pid: dh_priv.pid_alive(pid, self.run_priv))
        self.pid_is_vscore = pid_is_vscore_fn or (lambda pid: dh_priv.pid_is_vscore(pid, self.run_priv))
        self.core_process_gone = core_process_gone_fn or (
            lambda pid: dh_priv.core_process_gone(
                pid, pid_alive_fn=self.pid_alive, pid_is_vscore_fn=self.pid_is_vscore
            )
        )
        self.core_gone = core_gone_fn or (
            lambda st: core_gone(
                st, core_request_fn=self.core_request, core_process_gone_fn=self.core_process_gone
            )
        )
        self.display_size_cache = {} if display_size_cache is None else display_size_cache
        self.sleep = sleep_fn or time.sleep
        self.now = time_fn or time.time
        self.monotonic = monotonic_fn or time.monotonic

    def lock(self):
        return vscreen_state_lock(self.state_file)

    def load_state(self):
        return load_vscreen_state(self.state_file)

    def save_state(self, state) -> None:
        save_vscreen_state(state, self.state_file)

    def clear_state(self) -> None:
        clear_vscreen_state(self.state_file)


class StaleVscreenError(Exception):
    def __init__(self, result: dict, is_write: bool = False):
        super().__init__(str(result.get("error") or "stale_vscreen"))
        self.result = result
        self.is_write = is_write


class OptimisticVscreenClient:
    """仅对首条请求生效；调用后立即解除武装，写请求仅允许预检查 display_mismatch。"""

    def __init__(self, client: Client):
        self._client = client
        self._armed = True

    def __getattr__(self, name):
        return getattr(self._client, name)

    def json(self, path: str, method: str = "GET", payload=None) -> dict:
        was_armed = self._armed
        self._armed = False
        res = self._client.json(path, method, payload)
        if was_armed and isinstance(res, dict) and not res.get("ok"):
            err = res.get("error")
            read_only = is_read_only_bridge_request(method, path)
            if (read_only and err in ("core_unreachable", "display_mismatch")) or (
                not read_only and err == "display_mismatch" and "registered_display" in res
            ):
                raise StaleVscreenError(res, is_write=not read_only)
        return res

    def raw(self, path: str, extra_headers=None):
        was_armed = self._armed
        self._armed = False
        res, ctype = (self._client.raw(path, extra_headers)
                      if extra_headers is not None else self._client.raw(path))
        if (was_armed and isinstance(res, dict) and not res.get("ok")
                and res.get("error") in ("core_unreachable", "display_mismatch")):
            raise StaleVscreenError(res, is_write=False)
        return res, ctype


def resolve_display(client: Client, args, runtime: VscreenRuntime, force_refresh: bool = False) -> int:
    """显式 --display 优先；--vscreen 默认乐观读取本地状态文件，失败时再向 /vscreen/status 刷新。"""
    display = int(getattr(args, "display", 0) or 0)
    if not getattr(args, "vscreen", False):
        return display
    if not force_refresh and display > 0:
        return display

    state = runtime.load_state()
    if not force_refresh and isinstance(state, dict):
        saved_display = int(state.get("display_id") or 0)
        if saved_display > 0:
            args._vscreen_optimistic = True
            return saved_display

    try:
        status = client.json("/vscreen/status?brief=1")
    except Exception as exc:
        display = int((state or {}).get("display_id") or 0)
        if display > 0 and not runtime.core_gone(state):
            return display
        if display > 0:
            raise RuntimeError("App 不可达，且状态文件里的虚拟屏核心已退出；"
                               "请先 vscreen create 或 vscreen destroy 清理") from exc
        raise RuntimeError(f"无法获取虚拟屏状态：{exc}") from exc

    if not status.get("ok"):
        raise RuntimeError("虚拟屏状态查询失败：" +
                           str(status.get("error") or status.get("hint") or "unknown"))
    core = status.get("core") or {}
    if status.get("error") == "vscreen_token_mismatch" or core.get("error") == "unauthorized":
        raise RuntimeError("虚拟屏 Token 不匹配；运行 vscreen destroy 后 create --force 重建")
    display = int(status.get("display_id") or 0)
    if status.get("active") and display > 0:
        updated = dict(state) if isinstance(state, dict) else {}
        changed = updated.get("display_id") != display
        for key in ("display_id", "width", "height", "density", "port", "pid"):
            if status.get(key) is not None:
                if updated.get(key) != status.get(key):
                    changed = True
                updated[key] = status.get(key)
        if changed and updated.get("display_id"):
            try:
                runtime.save_state(updated)
            except Exception:
                pass  # best-effort local state sync after live status refresh
        return display
    if status.get("registered"):
        raise RuntimeError("虚拟屏核心离线（注册残留）；先运行 ./droidhand.py vscreen status，"
                           "再 vscreen create 或 vscreen destroy")
    if isinstance(state, dict):
        try:
            runtime.clear_state()
        except Exception:
            pass  # best-effort stale state file cleanup
    raise RuntimeError("当前没有运行中的虚拟屏；先运行 ./droidhand.py vscreen create")


def vscreen_diagnosis(client: Client, display: int) -> list[str]:
    """副屏命令失败时补一条可执行的判断，区分离线/休眠/Token。"""
    if display <= 0:
        return []
    try:
        status = client.json(f"/vscreen/status?display={display}&brief=1")
    except Exception as exc:
        return [f"无法查询状态：{exc}"]
    core = status.get("core") or {}
    if status.get("error") == "vscreen_token_mismatch" or core.get("error") == "unauthorized":
        return ["Token 不匹配：运行 vscreen destroy 后 vscreen create --force 重建核心"]
    if not status.get("registered") and not status.get("active"):
        return ["副屏未启动：先运行 ./droidhand.py vscreen create"]
    if status.get("active"):
        state = core.get("display_state")
        if core.get("interactive") is False or state in ("off", "doze", "doze_suspend", "dim"):
            return [f"设备休眠/副屏冻结（display_state={state}）：点亮屏幕后运行 vscreen create --force"]
        return [f"核心在线（display_state={state or '?'}）：目标应用可能未打开，或副屏尚未出帧"]
    return ["核心离线：先 vscreen create；仍失败时看 vscreen status 的 last_error"]


def stop_state_core(client: Client, state, runtime: VscreenRuntime, request_app: bool = True) -> bool:
    """安全停掉状态文件记录的旧核心；只有确认退出才返回 True。"""
    if not state or runtime.core_gone(state):
        return True
    if request_app:
        try:
            client.json("/vscreen/destroy", "POST", {})
        except Exception:
            pass  # best-effort app-side destroy before direct core teardown
    direct = None
    if state.get("port"):
        direct = runtime.core_request(state.get("port"), state.get("token"), "/destroy", "POST", {}, 3)
        if isinstance(direct, tuple):
            direct = direct[0]
    if direct is not None:
        for _ in range(20):
            if runtime.core_gone(state):
                return True
            runtime.sleep(0.25)
    elif runtime.core_gone(state):
        return True
    pid = state.get("pid")
    if pid and runtime.pid_is_vscore(int(pid)):
        try:
            killed = runtime.run_priv(["/system/bin/kill", str(int(pid))], timeout=10)
            if killed.returncode == 0 and not dh_priv.priv_denied(killed):
                for _ in range(16):
                    if runtime.core_gone(state):
                        return True
                    runtime.sleep(0.25)
        except (RuntimeError, ValueError):
            pass  # caller inspects final core_gone(state)
    return runtime.core_gone(state)


def display_size(client: Client, display: int, cache: dict | None = None):
    """--norm 的换算基准：主屏取 /health，副屏取 /vscreen/status 的该显示尺寸。"""
    display = int(display)
    if display <= 0:
        return client.screen_size()
    key = (client.base, display)
    if cache is not None and key in cache:
        return cache[key]
    result = client.json(f"/vscreen/status?display={display}&brief=1")
    metrics = result.get("display") or {}
    width = int(metrics.get("width") or result.get("width") or 0)
    height = int(metrics.get("height") or result.get("height") or 0)
    if width <= 0 or height <= 0:
        raise RuntimeError(f"display_{display}_not_found")
    if cache is not None:
        cache[key] = (width, height)
    return width, height
