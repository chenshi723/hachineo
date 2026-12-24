# SPDX-License-Identifier: Apache-2.0
import importlib.util
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

try:
    import support
except ImportError:
    from tests import support

ROOT = support.ROOT
RES_DIR = support.RES_DIR
ANDROID_NS = support.ANDROID_NS

SPEC = importlib.util.spec_from_file_location("droidhand", ROOT / "droidhand.py")
cli = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(cli)

APP_MEMORY_SPEC = importlib.util.spec_from_file_location("app_memory", ROOT / "app_memory.py")
app_memory = importlib.util.module_from_spec(APP_MEMORY_SPEC)
APP_MEMORY_SPEC.loader.exec_module(app_memory)


def _extract_java_string_set(java_source: str, field_name: str) -> set[str]:
    pattern = re.compile(
        rf"\b{re.escape(field_name)}\b\s*=.*?Arrays\.asList\((.*?)\)\s*\)",
        re.DOTALL,
    )
    match = pattern.search(java_source)
    if not match:
        raise AssertionError(f"could not locate {field_name} Arrays.asList(...) block")
    block = re.sub(r"/\*.*?\*/", "", match.group(1), flags=re.DOTALL)
    block = re.sub(r"//[^\n]*", "", block)
    return set(re.findall(r'"([^"]+)"', block))


def _extract_js_string_set(js_source: str, const_name: str) -> set[str]:
    pattern = re.compile(
        rf"\b(?:const|let|var)\s+{re.escape(const_name)}\s*=\s*new\s+Set\s*\(\s*\[(.*?)\]\s*\)",
        re.DOTALL,
    )
    match = pattern.search(js_source)
    if not match:
        raise AssertionError(f"could not locate JS Set {const_name}")
    block = re.sub(r"/\*.*?\*/", "", match.group(1), flags=re.DOTALL)
    block = re.sub(r"//[^\n]*", "", block)
    return set(re.findall(r"""['"]([^'"]+)['"]""", block))


def _resolve_host_a11y_path(root: Path, env: dict[str, str] | None = None) -> Path | None:
    environ = os.environ if env is None else env
    explicit = (environ.get("DROIDHAND_HOST_A11Y") or "").strip()
    if explicit:
        candidate = Path(explicit)
        if not candidate.is_file():
            raise AssertionError(f"DROIDHAND_HOST_A11Y points to missing file: {candidate}")
        return candidate

    resolved_root = root.resolve()
    if (
        len(resolved_root.parents) >= 2
        and resolved_root.parent.name == "tools"
        and (resolved_root.parents[1] / "android").is_dir()
    ):
        candidate = resolved_root.parents[1] / "android" / "java" / "ha" / "chi" / "neo" / "A11y.java"
        if not candidate.is_file():
            raise AssertionError(
                f"Monorepo android/ directory detected, but host A11y.java is missing: {candidate}"
            )
        return candidate

    return None


def _assert_package_set_parity(named_sets: dict[str, set[str]], label: str) -> set[str]:
    if len(named_sets) < 2:
        raise AssertionError(f"{label}: expected at least 2 sources, got {len(named_sets)}")
    items = list(named_sets.items())
    ref_name, ref_set = items[0]
    if not ref_set:
        raise AssertionError(f"{label}: reference set {ref_name} is empty")
    for name, current in items[1:]:
        if current != ref_set:
            missing = sorted(ref_set - current)
            extra = sorted(current - ref_set)
            raise AssertionError(
                f"{label} mismatch between {ref_name} and {name}: "
                f"missing={missing}, extra={extra}"
            )
    return set(ref_set)


class ProtocolAndSafetyTests(unittest.TestCase):
    def test_protected_packages_parity_with_a11y_and_host_packages(self):
        pp_src = support.read_java_domain("protected")
        mcp_src = support.read_mcp_sources()

        protected_sets = {
            "ProtectedPackages.java": _extract_java_string_set(pp_src, "PROTECTED_PACKAGES"),
            "droidhand.py": set(cli.UIA_PROTECTED_PACKAGES),
            "droidhand-mcp.mjs": _extract_js_string_set(mcp_src, "PROTECTED_PACKAGES"),
            "app_memory.py": set(app_memory.PROTECTED_PACKAGES),
        }

        host_a11y = _resolve_host_a11y_path(ROOT)
        if host_a11y is not None:
            a11y_src = host_a11y.read_text(encoding="utf-8")
            protect_file = host_a11y.parent / "A11yProtect.java"
            if "PROTECTED_PACKAGES" in a11y_src:
                protected_sets["A11y.java"] = _extract_java_string_set(a11y_src, "PROTECTED_PACKAGES")
                self.assertIn('startsWith("keepass2android.")', a11y_src)
            elif protect_file.is_file():
                protect_src = protect_file.read_text(encoding="utf-8")
                protected_sets["A11yProtect.java"] = _extract_java_string_set(protect_src, "SENSITIVE_APP_PACKAGES")
                self.assertIn('startsWith("keepass2android.")', protect_src)
            else:
                protected_sets["A11y.java"] = _extract_java_string_set(a11y_src, "PROTECTED_PACKAGES")
            self.assertEqual(len(protected_sets), 5)
        else:
            self.assertEqual(len(protected_sets), 4)

        canonical_protected = _assert_package_set_parity(protected_sets, "protected packages")
        self.assertGreaterEqual(len(canonical_protected), 55)

        host_sets = {
            "ProtectedPackages.java": _extract_java_string_set(pp_src, "HOST_PACKAGES"),
            "droidhand.py": set(cli.UIA_HOST_PACKAGES),
            "droidhand-mcp.mjs": _extract_js_string_set(mcp_src, "HOST_PACKAGES"),
            "app_memory.py": set(app_memory.HOST_PACKAGES),
        }
        canonical_hosts = _assert_package_set_parity(host_sets, "host packages")
        self.assertEqual(
            canonical_hosts,
            {"ha.chi.neo", "ha.chi.codnexture", "ha.chi.mia", "cc.codroid", "cc.fork.v4"},
        )
        self.assertTrue(cli.is_host_package("ha.chi.codnexture"))
        self.assertTrue(app_memory.is_protected_or_host("ha.chi.codnexture"))
        # Companion host opt-in toggle only unblocks ha.chi.neo / ha.chi.codnexture, never other hosts
        with patch.dict(os.environ, {"DROIDHAND_ALLOW_COMPANION_HOSTS": "1"}):
            self.assertFalse(cli.is_host_package("ha.chi.neo"))
            self.assertFalse(cli.is_host_package("ha.chi.codnexture"))
            self.assertTrue(cli.is_host_package("ha.chi.mia"))
            self.assertTrue(cli.is_host_package("cc.codroid"))
            self.assertFalse(app_memory.is_protected_or_host("ha.chi.codnexture"))
            self.assertTrue(app_memory.is_protected_or_host("com.eg.android.AlipayGphone"))

        # Keepass2Android prefix must be enforced consistently across all runtimes
        self.assertIn('KEEPASS2ANDROID_PREFIX = "keepass2android."', pp_src)
        self.assertIn('KEEPASS2ANDROID_PREFIX = "keepass2android."', mcp_src)
        self.assertTrue(cli.is_protected_package("keepass2android.keepass2android"))
        self.assertTrue(app_memory.is_protected_or_host("keepass2android.keepass2android"))

        # Both Context-free and Context-aware overloads + key allowlist must exist
        for sig in (
            "static boolean isProtectedPackage(String pkg)",
            "static boolean isHostPackage(String pkg)",
            "static boolean isBlockedOrProtected(String pkg)",
            "static boolean isProtectedPackage(Context ctx, String pkg)",
            "static boolean isBlockedWindowPackage(Context ctx, String pkg)",
            "static boolean isBlockedOrProtected(Context ctx, String pkg)",
            "static boolean isKeyAllowedOnProtected(String key)",
        ):
            self.assertIn(sig, pp_src)

    def test_host_parity_negative_self_tests(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)

            # 1. Missing DROIDHAND_HOST_A11Y fails loudly
            missing_path = base / "nonexistent" / "A11y.java"
            with self.assertRaisesRegex(AssertionError, "DROIDHAND_HOST_A11Y"):
                _resolve_host_a11y_path(base, env={"DROIDHAND_HOST_A11Y": str(missing_path)})

            # 2. Explicit existing DROIDHAND_HOST_A11Y resolves directly
            custom_a11y = base / "custom" / "A11y.java"
            custom_a11y.parent.mkdir(parents=True)
            custom_a11y.write_text("// stub", encoding="utf-8")
            self.assertEqual(
                _resolve_host_a11y_path(base, env={"DROIDHAND_HOST_A11Y": str(custom_a11y)}),
                custom_a11y,
            )

            # 3. Monorepo android/ detected without A11y.java fails loudly
            mono_root = base / "repo" / "tools" / "droidhand"
            mono_root.mkdir(parents=True)
            (base / "repo" / "android").mkdir(parents=True)
            with self.assertRaisesRegex(AssertionError, "host A11y.java is missing"):
                _resolve_host_a11y_path(mono_root, env={})

            # 4. Standalone mirror mode (no env var, no monorepo android/) returns None cleanly
            standalone_root = base / "mirror" / "droidhand"
            standalone_root.mkdir(parents=True)
            self.assertIsNone(_resolve_host_a11y_path(standalone_root, env={}))

        # 5. 1-element mismatch in protected or host sets fails loudly
        base_set = {"com.example.a", "com.example.b"}
        with self.assertRaisesRegex(AssertionError, r"extra=\['com\.example\.extra'\]"):
            _assert_package_set_parity(
                {
                    "ProtectedPackages.java": set(base_set),
                    "droidhand-mcp.mjs": base_set | {"com.example.extra"},
                },
                "protected packages",
            )
        with self.assertRaisesRegex(AssertionError, r"missing=\['com\.example\.b'\]"):
            _assert_package_set_parity(
                {
                    "ProtectedPackages.java": set(base_set),
                    "app_memory.py": {"com.example.a"},
                },
                "host packages",
            )

    def test_accessibility_service_config_omits_window_content_changed(self):
        cfg_path = RES_DIR / "xml" / "accessibility_service_config.xml"
        root = ET.parse(cfg_path).getroot()
        event_types = root.attrib.get(f"{ANDROID_NS}accessibilityEventTypes", "")
        timeout = root.attrib.get(f"{ANDROID_NS}notificationTimeout", "")
        self.assertNotIn("typeWindowContentChanged", event_types)
        self.assertEqual(event_types, "typeWindowStateChanged")
        self.assertEqual(timeout, "1000")

    def test_manifest_and_network_security_config_restrict_cleartext_to_loopback(self):
        manifest_path = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
        manifest = ET.parse(manifest_path).getroot()
        app = manifest.find("application")
        self.assertIsNotNone(app)
        self.assertIsNone(app.attrib.get(f"{ANDROID_NS}usesCleartextTraffic"))
        self.assertEqual(
            app.attrib.get(f"{ANDROID_NS}networkSecurityConfig"),
            "@xml/network_security_config",
        )

        nsc_path = RES_DIR / "xml" / "network_security_config.xml"
        nsc = ET.parse(nsc_path).getroot()
        base_cfg = nsc.find("base-config")
        self.assertIsNotNone(base_cfg)
        self.assertEqual(base_cfg.attrib.get("cleartextTrafficPermitted"), "false")
        domain_cfgs = nsc.findall("domain-config")
        self.assertEqual(len(domain_cfgs), 1)
        self.assertEqual(domain_cfgs[0].attrib.get("cleartextTrafficPermitted"), "true")
        domains = domain_cfgs[0].findall("domain")
        self.assertEqual(len(domains), 1)
        self.assertEqual(domains[0].text.strip(), "127.0.0.1")
        self.assertEqual(domains[0].attrib.get("includeSubdomains"), "false")

    def test_build_apk_dry_run_env_detection_and_multidex_support(self):
        script_path = ROOT / "build-apk.sh"
        script_src = script_path.read_text(encoding="utf-8")
        self.assertIn("classes*.dex", script_src)
        self.assertIn("jmods/java.base.jmod", script_src)
        self.assertIn(".bldtools/android.jar", script_src)
        self.assertIn("toolchain/zipalign.py", script_src)

        res = subprocess.run(
            ["bash", str(script_path), "--dry-run"],
            cwd=str(ROOT),
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        kv = {}
        for line in res.stdout.splitlines():
            if "=" in line:
                k, v = line.split("=", 1)
                kv[k.strip()] = v.strip()
        self.assertTrue(Path(kv["ANDROID_JAR"]).is_file(), kv.get("ANDROID_JAR"))
        self.assertTrue(Path(kv["JAVA_HOME_DIR"]).is_dir(), kv.get("JAVA_HOME_DIR"))
        self.assertTrue(Path(kv["JDK_JMOD"]).is_file(), kv.get("JDK_JMOD"))
        self.assertEqual(kv["DEX_PATTERN"], "build/dex/classes*.dex")

    def test_http_server_main_activity_and_vscreen_manager_contracts(self):
        http_src = support.read_java_domain("bridge")
        self.assertNotIn("withGrid(", http_src)
        self.assertIn("ScreenGrid.draw", http_src)
        self.assertIn("MessageDigest.isEqual", http_src)
        self.assertIn("mainScreenshotLock", http_src)
        self.assertIn("vscreenScreenshotLock", http_src)
        self.assertIn("127.0.0.1", http_src)
        self.assertIn("transfer-encoding", http_src.lower())
        self.assertIn("sec-fetch-", http_src.lower())
        self.assertIn("statusForResponse", http_src)
        self.assertIn("clipboard_too_large", http_src)
        self.assertIn("checkActionSafety", http_src)
        self.assertIn("checkScreenshotSafety", http_src)

        main_src = support.read_java_domain("main_activity")
        self.assertIn("EXTRA_IS_SENSITIVE", main_src)
        self.assertIn("BridgeToken.reset", main_src)

        vsm_src = support.read_java_domain("vscreen_mgr")
        self.assertIn("BOOT_COUNT", vsm_src)
        self.assertIn("core_id", vsm_src)
        self.assertIn("self_port_forbidden", vsm_src)
        self.assertIn("/status", vsm_src)

    def test_vscore_security_display_and_frame_contracts(self):
        vs_src = support.read_java_domain("vscore")
        self.assertIn("MessageDigest.isEqual", vs_src)
        self.assertIn("transfer-encoding", vs_src.lower())
        self.assertIn("sec-fetch-", vs_src.lower())
        self.assertIn("ProtectedPackages.isBlockedOrProtected", vs_src)
        self.assertIn("FRAME_LOCK", vs_src)
        self.assertIn("inFlight", vs_src)
        self.assertIn("LocalServerSocket", vs_src)
        self.assertIn("Os.dup2", vs_src)

        # OWN_FOCUS must be guarded by trusted && SDK_INT >= 34, and fallback clears both
        self.assertRegex(
            vs_src,
            r"(?s)if\s*\(\s*trusted\s*\)\s*\{.*?Build\.VERSION\.SDK_INT\s*>=\s*34.*?VIRTUAL_DISPLAY_FLAG_OWN_FOCUS",
        )
        self.assertIn("flags &= ~(trustedFlag | ownFocusFlag)", vs_src)
        # mSystemThread must be set on the thread instance, not statically on activityThread
        self.assertNotIn('setStaticBoolean(activityThread, "mSystemThread"', vs_src)
        self.assertIn('"mSystemThread"', vs_src)
        # intArg / longArg must inspect the final arg (i < args.length)
        self.assertRegex(vs_src, r"for\s*\(\s*int\s+i\s*=\s*0\s*;\s*i\s*<\s*args\.length")

    def test_m0_m1_a11y_clipboard_and_app_index_contracts(self):
        clip_src = support.read_java_domain("clipboard")
        self.assertIn("EXTRA_IS_SENSITIVE", clip_src)
        self.assertIn("MAX_CLIPBOARD_CHARS = 65536", clip_src)
        self.assertIn("isTooLarge(", clip_src)
        self.assertIn("CLIPBOARD_SEQ", clip_src)

        app_index_src = support.read_java_domain("app_index")
        self.assertIn("RECEIVER_NOT_EXPORTED", app_index_src)
        for method in ("getCached(", "refresh(", "invalidate(", "registerReceiver(", "unregisterReceiver("):
            self.assertIn(method, app_index_src)

        input_src = support.read_java_domain("input")
        self.assertIn("GESTURE_LOCK", input_src)

        svc_src = support.read_java_domain("a11y")
        for method in ("checkActionSafety(", "checkScreenshotSafety(", "isPasswordAt("):
            self.assertIn(method, svc_src)
        self.assertIn("ProtectedPackages", svc_src)
        self.assertIn("abandoned", svc_src)
        self.assertIn("active", svc_src)

        wc_src = support.read_java_domain("window")
        self.assertIn("ProtectedPackages.isProtectedPackage", wc_src)
        self.assertIn("ProtectedPackages.isHostPackage", wc_src)

        tw_src = support.read_java_domain("tree")
        self.assertIn("TraversalGuard", tw_src)
        self.assertIn("long_clickable", tw_src)
        self.assertIn("selected", tw_src)

    def test_fail_closed_safety_and_line_too_long_regressions(self):
        svc_src = support.read_java_domain("a11y")
        self.assertIn("safetyFailure(Throwable t)", svc_src)
        for err in ('"a11y_busy"', '"a11y_timeout"', '"safety_check_failed"'):
            self.assertIn(err, svc_src)

        # checkActionSafety, checkScreenshotSafety, checkPasswordSafety must fail closed via safetyFailure(t)
        for method in ("checkActionSafety", "checkScreenshotSafety", "checkPasswordSafety"):
            body = support.extract_java_method(svc_src, rf"JSONObject\s+{method}\s*\([^)]*\)")
            self.assertIn("return safetyFailure(t);", body, method)

        # checkPasswordSafety returns safety_check_failed on null Boolean, and isPasswordAt delegates to it
        pw_body = support.extract_java_method(svc_src, r"JSONObject\s+checkPasswordSafety\s*\([^)]*\)")
        self.assertIn("if (isPassword == null)", pw_body)
        self.assertIn('Json.error("safety_check_failed")', pw_body)

        is_pw_body = support.extract_java_method(svc_src, r"boolean\s+isPasswordAt\s*\([^)]*\)")
        self.assertIn(
            "return checkPasswordSafety(display, x, y, packageFilter, raw) != null;",
            support.normalize_ws(is_pw_body),
        )

        # takeScreenshotBitmap propagates safety.optString("error", ...)
        shot_body = support.extract_java_method(svc_src, r"Bitmap\s+takeScreenshotBitmap\s*\(\s*\)")
        self.assertIn('safety.optString("error"', shot_body)

        # Bridge screenInput calls checkPasswordSafety (statusForResponse mappings are verified by test_protocol_v3.py)
        si_body = support.extract_java_method("bridge", r"JSONObject\s+screenInput\s*\([^)]*\)")
        self.assertIn("service.checkPasswordSafety(", si_body)

        # VsCore maps LineTooLongException on request line -> 400 and header line -> 431
        vs_src = support.read_java_domain("vscore")
        self.assertIn("class LineTooLongException", vs_src)
        self.assertRegex(
            vs_src,
            r'(?s)requestLine\s*=\s*readLine\(in\);\s*\}\s*catch\s*\(LineTooLongException\s+e\)\s*\{\s*sendJson\(out,\s*400,\s*error\("bad_request"\)\);',
        )
        self.assertRegex(
            vs_src,
            r'(?s)line\s*=\s*readLine\(in\);\s*\}\s*catch\s*\(LineTooLongException\s+e\)\s*\{\s*sendJson\(out,\s*431,\s*error\("headers_too_large"\)\);',
        )
