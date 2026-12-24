# SPDX-License-Identifier: Apache-2.0
"""Unit tests for droidhand_lib.priv, droidhand_lib.vscreen, and droidhand_lib.tree (R-142)."""

from __future__ import annotations

import ast
import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import threading
import types
import unittest

try:
    import support
except ImportError:
    from tests import support

ROOT = support.ROOT
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from droidhand_lib import client as dh_client  # noqa: E402
from droidhand_lib import priv as dh_priv  # noqa: E402
from droidhand_lib import tree as dh_tree  # noqa: E402
from droidhand_lib import vscreen as dh_vscreen  # noqa: E402


def _make_bootstrap_line(**overrides) -> str:
    payload = {
        "ok": True,
        "service": "droidhand-vscreen",
        "active": True,
        "display_id": 15,
        "width": 720,
        "height": 1560,
        "density": 280,
        "port": 19234,
        "pid": 6789,
        "core_id": "core-tx-1",
        "started_at": 1700000000000,
        "token": "vs-tok-secret",
    }
    payload.update(overrides)
    return dh_vscreen.VS_BOOTSTRAP_PREFIX + json.dumps(payload) + "\n"


class CliVscreenTreeTests(unittest.TestCase):
    def test_module_dependency_direction_and_root_path_injection(self):
        lib_dir = ROOT / "droidhand_lib"
        for mod in ("priv.py", "vscreen_state.py", "vscreen.py", "tree.py"):
            tree = ast.parse((lib_dir / mod).read_text(encoding="utf-8"), filename=mod)
            imports: set[str] = set()
            for node in ast.walk(tree):
                if isinstance(node, ast.Import):
                    imports.update(a.name.split(".")[0] for a in node.names)
                elif isinstance(node, ast.ImportFrom) and node.module:
                    imports.add(node.module.split(".")[0])
            self.assertNotIn("droidhand", imports, f"{mod} must not reverse-import droidhand")

        with tempfile.TemporaryDirectory() as r1, tempfile.TemporaryDirectory() as r2:
            p1 = dh_vscreen.vscreen_state_file(r1)
            p2 = dh_vscreen.vscreen_state_file(r2)
            self.assertEqual(Path(p1).resolve(), Path(r1).resolve() / "tmp" / "vscreen-state.json")
            self.assertEqual(Path(p2).resolve(), Path(r2).resolve() / "tmp" / "vscreen-state.json")
            rt1 = dh_vscreen.VscreenRuntime(p1)
            rt2 = dh_vscreen.VscreenRuntime(p2)
            rt1.save_state({"display_id": 5, "token": "a"})
            rt2.save_state({"display_id": 9, "token": "b"})
            self.assertEqual(rt1.load_state()["display_id"], 5)
            self.assertEqual(rt2.load_state()["display_id"], 9)

    def test_explicit_display_selection_precedence_and_refresh(self):
        with tempfile.TemporaryDirectory() as tmp:
            state_path = dh_vscreen.vscreen_state_file(tmp)
            rt = dh_vscreen.VscreenRuntime(state_path)
            rt.save_state({"display_id": 5, "port": 19100, "token": "t"})

            calls = []

            class StatusClient:
                base = "http://127.0.0.1:18765"

                def json(self, path, method="GET", payload=None):
                    calls.append(path)
                    return {
                        "ok": True, "active": True, "display_id": 11,
                        "width": 720, "height": 1560, "density": 280, "port": 19111, "pid": 333,
                    }

            # Explicit display=0 without --vscreen -> 0, zero RPC
            args0 = types.SimpleNamespace(display=0, vscreen=False)
            self.assertEqual(dh_vscreen.resolve_display(StatusClient(), args0, rt), 0)
            self.assertEqual(calls, [])

            # Explicit display=8 with --vscreen -> 8 wins over saved 5, zero RPC
            args8 = types.SimpleNamespace(display=8, vscreen=True)
            self.assertEqual(dh_vscreen.resolve_display(StatusClient(), args8, rt), 8)
            self.assertEqual(calls, [])

            # --vscreen without explicit display -> optimistic hit from saved state (5), zero RPC
            args_opt = types.SimpleNamespace(display=0, vscreen=True)
            self.assertEqual(dh_vscreen.resolve_display(StatusClient(), args_opt, rt), 5)
            self.assertTrue(args_opt._vscreen_optimistic)
            self.assertEqual(calls, [])

            # force_refresh=True queries /vscreen/status?brief=1 and updates local state atomically
            args_ref = types.SimpleNamespace(display=0, vscreen=True)
            self.assertEqual(dh_vscreen.resolve_display(StatusClient(), args_ref, rt, force_refresh=True), 11)
            self.assertEqual(calls, ["/vscreen/status?brief=1"])
            self.assertEqual(rt.load_state()["display_id"], 11)

    def test_concurrent_save_atomicity_and_reentrant_lock(self):
        with tempfile.TemporaryDirectory() as tmp:
            state_path = dh_vscreen.vscreen_state_file(tmp)
            rt = dh_vscreen.VscreenRuntime(state_path)
            errors = []
            snapshots = []
            stop = threading.Event()

            # Reentrant lock on same thread must not deadlock
            with rt.lock():
                with rt.lock():
                    rt.save_state({"display_id": 1, "worker": -1, "seq": 0})

            def writer(wid: int):
                try:
                    for seq in range(12):
                        rt.save_state({"display_id": 20 + wid, "worker": wid, "seq": seq})
                except BaseException as exc:
                    errors.append(exc)

            def reader():
                try:
                    while not stop.is_set():
                        data = rt.load_state()
                        if data is not None:
                            snapshots.append(data)
                except BaseException as exc:
                    errors.append(exc)

            writers = [threading.Thread(target=writer, args=(i,)) for i in range(4)]
            readers = [threading.Thread(target=reader) for _ in range(2)]
            for t in writers + readers:
                t.start()
            for t in writers:
                t.join()
            stop.set()
            for t in readers:
                t.join()

            self.assertEqual(errors, [])
            self.assertGreater(len(snapshots), 0)
            for snap in snapshots:
                self.assertIn("display_id", snap)
                self.assertIn("worker", snap)
            self.assertEqual(Path(state_path).stat().st_mode & 0o777, 0o600)
            self.assertEqual([p for p in Path(state_path).parent.iterdir() if p.name.startswith(".vscreen-state.")], [])

    def test_vscreen_create_concurrent_no_duplicate_and_state_isolated(self):
        with tempfile.TemporaryDirectory() as tmp:
            state_path = dh_vscreen.vscreen_state_file(tmp)
            started_line = _make_bootstrap_line(display_id=17, port=19300, pid=7777)
            lock = threading.Lock()
            app_state = {"active": False, "display_id": 0}
            launch_count = [0]

            class SyncClient:
                base = "http://127.0.0.1:18765"

                def json(self, path, method="GET", payload=None):
                    with lock:
                        if path == "/vscreen/status":
                            if app_state["active"]:
                                return {"ok": True, "active": True, "display_id": app_state["display_id"]}
                            return {"ok": True, "active": False, "registered": False}
                        if path == "/vscreen/register":
                            app_state["active"] = True
                            app_state["display_id"] = payload["display_id"]
                            return {"ok": True}
                        if path == "/vscreen/status?brief=1":
                            return {
                                "ok": True, "active": True, "display_id": 17,
                                "core": {"has_frame": True, "frame_seq": 1, "display_state": "on"},
                            }
                        raise AssertionError(path)

            def fake_run_priv(argv, timeout=60.0):
                if argv[:2] == ["pm", "path"]:
                    return types.SimpleNamespace(returncode=0, stdout="package:/data/app/dh.apk\n", stderr="")
                launch_count[0] += 1
                return types.SimpleNamespace(returncode=0, stdout=started_line, stderr="")

            rt = dh_vscreen.VscreenRuntime(
                state_path,
                priv_binary_fn=lambda: "/bin/priv",
                run_priv_fn=fake_run_priv,
                core_gone_fn=lambda st: False,
                sleep_fn=lambda _: None,
            )
            rcs: list[int] = []
            errs: list[BaseException] = []
            out_buf = io.StringIO()

            def run_create():
                args = types.SimpleNamespace(
                    width=None, height=None, dpi=None, preset="fast",
                    independent_power=False, max_slots=None, idle_exit=600,
                    force=False, json=True,
                )
                try:
                    rcs.append(dh_vscreen.cmd_vscreen_create(SyncClient(), args, rt))
                except BaseException as exc:
                    errs.append(exc)

            with contextlib.redirect_stdout(out_buf):
                t1 = threading.Thread(target=run_create)
                t2 = threading.Thread(target=run_create)
                t1.start()
                t2.start()
                t1.join()
                t2.join()

            self.assertEqual(errs, [])
            self.assertEqual(rcs, [0, 0])
            self.assertEqual(launch_count[0], 1)
            decoder = json.JSONDecoder()
            text, idx, payloads = out_buf.getvalue().strip(), 0, []
            while idx < len(text):
                while idx < len(text) and text[idx].isspace():
                    idx += 1
                if idx >= len(text):
                    break
                obj, idx = decoder.raw_decode(text, idx)
                payloads.append(obj)
            self.assertEqual(len(payloads), 2)
            self.assertEqual(sorted(bool(p.get("created")) for p in payloads), [False, True])
            self.assertEqual(sorted(bool(p.get("reused")) for p in payloads), [False, True])
            self.assertEqual(rt.load_state()["display_id"], 17)

    def test_vscreen_create_rollback_on_register_or_save_failure(self):
        # 1. Register failure rolls back core without writing state or calling /vscreen/destroy
        with tempfile.TemporaryDirectory() as tmp:
            state_path = dh_vscreen.vscreen_state_file(tmp)
            core_calls = []
            app_calls = []

            class RejectRegisterClient:
                base = "http://127.0.0.1:18765"

                def json(self, path, method="GET", payload=None):
                    app_calls.append(path)
                    if path == "/vscreen/status":
                        return {"ok": True, "active": False, "registered": False}
                    if path == "/vscreen/register":
                        return {"ok": False, "error": "register_rejected"}
                    raise AssertionError(f"unexpected {path}")

            gone_seq = iter([False, True])
            rt = dh_vscreen.VscreenRuntime(
                state_path,
                priv_binary_fn=lambda: "/bin/priv",
                apk_path_fn=lambda: "/data/app/dh.apk",
                run_priv_fn=lambda argv, timeout=60.0: types.SimpleNamespace(returncode=0, stdout=_make_bootstrap_line(), stderr=""),
                core_request_fn=lambda port, tok, path, method="GET", payload=None, timeout=5.0: (
                    core_calls.append((port, tok, path, method)) or ({"ok": True}, "application/json")
                ),
                core_gone_fn=lambda st: next(gone_seq, True),
                sleep_fn=lambda _: None,
            )
            args = types.SimpleNamespace(
                width=720, height=1560, dpi=280, preset=None,
                independent_power=False, max_slots=None, idle_exit=600,
                force=False, json=True,
            )
            with self.assertRaises(dh_client.CliError) as ctx:
                dh_vscreen.cmd_vscreen_create(RejectRegisterClient(), args, rt)
            self.assertEqual(ctx.exception.error, "vscreen_register_failed")
            self.assertEqual(core_calls, [(19234, "vs-tok-secret", "/destroy", "POST")])
            self.assertNotIn("/vscreen/destroy", app_calls)
            self.assertFalse(Path(state_path).exists())

        # 2. State save failure after successful register rolls back both App registration and VsCore
        with tempfile.TemporaryDirectory() as tmp:
            state_path = dh_vscreen.vscreen_state_file(tmp)
            app_calls2 = []
            core_calls2 = []

            class OkRegisterClient:
                base = "http://127.0.0.1:18765"

                def json(self, path, method="GET", payload=None):
                    app_calls2.append(path)
                    if path == "/vscreen/status":
                        return {"ok": True, "active": False, "registered": False}
                    if path in ("/vscreen/register", "/vscreen/destroy"):
                        return {"ok": True}
                    raise AssertionError(path)

            gone_seq2 = iter([False, True])
            rt2 = dh_vscreen.VscreenRuntime(
                state_path,
                priv_binary_fn=lambda: "/bin/priv",
                apk_path_fn=lambda: "/data/app/dh.apk",
                run_priv_fn=lambda argv, timeout=60.0: types.SimpleNamespace(returncode=0, stdout=_make_bootstrap_line(), stderr=""),
                core_request_fn=lambda port, tok, path, method="GET", payload=None, timeout=5.0: (
                    core_calls2.append((port, path)) or ({"ok": True}, "application/json")
                ),
                core_gone_fn=lambda st: next(gone_seq2, True),
                sleep_fn=lambda _: None,
            )
            rt2.save_state = lambda _: (_ for _ in ()).throw(OSError("disk_full"))
            args2 = types.SimpleNamespace(
                width=720, height=1560, dpi=280, preset=None,
                independent_power=False, max_slots=None, idle_exit=600,
                force=False, json=True,
            )
            with self.assertRaises(OSError):
                dh_vscreen.cmd_vscreen_create(OkRegisterClient(), args2, rt2)
            self.assertIn("/vscreen/destroy", app_calls2)
            self.assertEqual(core_calls2, [(19234, "/destroy")])
            self.assertFalse(Path(state_path).exists())

    def test_fake_host_priv_denial_and_tree_uia_adapter(self):
        # 1. Host priv denial on launch produces priv_denied and performs no register/state write
        with tempfile.TemporaryDirectory() as tmp:
            state_path = dh_vscreen.vscreen_state_file(tmp)
            app_calls = []

            class IdleClient:
                base = "http://127.0.0.1:18765"

                def json(self, path, method="GET", payload=None):
                    app_calls.append(path)
                    return {"ok": True, "active": False, "registered": False}

            rt = dh_vscreen.VscreenRuntime(
                state_path,
                priv_binary_fn=lambda: "/fake/priv",
                apk_path_fn=lambda: "/data/app/dh.apk",
                run_priv_fn=lambda argv, timeout=60.0: types.SimpleNamespace(
                    returncode=126, stdout="", stderr="没有允许执行特权命令"
                ),
            )
            args = types.SimpleNamespace(
                width=720, height=1560, dpi=280, preset=None,
                independent_power=False, max_slots=None, idle_exit=600,
                force=False, json=True,
            )
            with self.assertRaises(dh_client.CliError) as ctx:
                dh_vscreen.cmd_vscreen_create(IdleClient(), args, rt)
            self.assertEqual(ctx.exception.error, "priv_denied")
            self.assertEqual(app_calls, ["/vscreen/status"])
            self.assertFalse(Path(state_path).exists())

        # 2. apk_path_via_priv also rejects denied host response
        with self.assertRaisesRegex(RuntimeError, "priv_denied"):
            dh_priv.apk_path_via_priv(
                run_priv_fn=lambda argv, timeout=20: types.SimpleNamespace(returncode=126, stdout="", stderr="")
            )

        # 3. tree.uia_tree reuses priv adapter, cleans up tmp xml on denial, and parses/filters valid XML
        rm_calls = []

        def denied_runner(argv, **kwargs):
            if argv[2:4] == ["uiautomator", "dump"]:
                return types.SimpleNamespace(returncode=126, stdout="没有允许", stderr="")
            if argv[2:4] == ["rm", "-f"]:
                rm_calls.append(argv[4])
                return types.SimpleNamespace(returncode=0, stdout=b"", stderr=b"")
            raise AssertionError(argv)

        res_denied = dh_tree.uia_tree(which_fn=lambda _: "/fake/priv", run_fn=denied_runner)
        self.assertFalse(res_denied["ok"])
        self.assertEqual(res_denied["error"], "priv_denied")
        self.assertEqual(len(rm_calls), 1)

        sample_xml = (
            b"<hierarchy>"
            b"<node package='ha.chi.neo' text='Host' bounds='[0,0][100,100]' clickable='true'/>"
            b"<node package='com.demo.app' text='Title' bounds='[0,0][1000,100]' clickable='false'/>"
            b"<node package='com.demo.app' text='Go' bounds='[200,400][800,600]' clickable='true'/>"
            b"</hierarchy>"
        )

        def ok_runner(argv, **kwargs):
            if argv[2:4] == ["uiautomator", "dump"]:
                return types.SimpleNamespace(returncode=0, stdout="dumped", stderr="")
            if argv[2] == "cat":
                return types.SimpleNamespace(returncode=0, stdout=sample_xml, stderr=b"")
            if argv[2:4] == ["rm", "-f"]:
                return types.SimpleNamespace(returncode=0, stdout=b"", stderr=b"")
            raise AssertionError(argv)

        res_ok = dh_tree.uia_tree(which_fn=lambda _: "/fake/priv", run_fn=ok_runner)
        self.assertTrue(res_ok["ok"])
        self.assertEqual(res_ok["packages"], ["com.demo.app"])
        self.assertEqual(res_ok["count"], 2)

        # Local tree transforms (--norm --actionable)
        class FakeSizeClient:
            def screen_size(self):
                return (1001, 1001)

        t_args = types.SimpleNamespace(norm=True, actionable=True)
        transformed = dh_tree.apply_tree_transforms(FakeSizeClient(), res_ok, t_args, display=0)
        self.assertEqual(transformed["count"], 1)
        self.assertEqual(transformed["nodes"][0]["text"], "Go")
        self.assertEqual(transformed["nodes"][0]["norm_center"], [500, 500])


if __name__ == "__main__":
    unittest.main()
