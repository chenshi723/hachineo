package ha.chi.neo;

import ha.chi.neo.ui.model.ToolBrowserPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Wave 4 Group 4C（M-20）Codex / Codnexture 安全隔离、双包共存与品牌解耦回归（Tier-2）。
 * 覆盖审计项：C4-P0-04, C5-04, C5-05, C4-P0-07, C4-P1-05, C4-P1-06, C5-10, RED-NEW-B06, C2-13, C5-09, C2-16, C5-12。
 */
public final class CodexIsolationSecurityTest {
    private static int fail = 0;

    private static void check(String name, boolean ok) {
        if (!ok) {
            fail++;
            System.out.println("FAIL " + name);
        }
    }

    private static void eq(String name, Object got, Object want) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (!ok) {
            fail++;
            System.out.println("FAIL " + name + ": got=" + got + " want=" + want);
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteRecursively(k);
        }
        f.delete();
    }

    private static byte[] makeValidElf64Aarch64(long pAlign) {
        byte[] buf = new byte[120];
        // ELF64 LE AArch64 header (64 bytes)
        buf[0] = 0x7f;
        buf[1] = 'E';
        buf[2] = 'L';
        buf[3] = 'F';
        buf[4] = 2; // ELFCLASS64
        buf[5] = 1; // ELFDATA2LSB
        buf[6] = 1; // EV_CURRENT
        // e_machine = EM_AARCH64 (183 = 0xB7) at offset 18
        buf[18] = (byte) 183;
        buf[19] = 0;
        // e_phoff = 64 at offset 32 (8 bytes LE)
        buf[32] = 64;
        // e_phentsize = 56 at offset 54 (2 bytes LE)
        buf[54] = 56;
        // e_phnum = 1 at offset 56 (2 bytes LE)
        buf[56] = 1;
        // Program header at offset 64: p_type = PT_LOAD (1) at offset 64
        buf[64] = 1;
        // p_align at offset 64 + 48 = 112 (8 bytes LE)
        long v = pAlign;
        for (int i = 0; i < 8; i++) {
            buf[112 + i] = (byte) (v & 0xffL);
            v >>>= 8;
        }
        return buf;
    }

    private static void testDocsCodexProtection() throws IOException {
        // 1. Sensitive directories and descendants
        check("Docs blocks .codex dir", Docs.sensitive(new File("/home/.codex")));
        check("Docs blocks .codex descendant", Docs.sensitive(new File("/home/.codex/config.toml")));
        check("Docs blocks .codex relative config.toml", Docs.sensitive(new File(".codex/config.toml")));
        check("Docs blocks .codnexture dir", Docs.sensitive(new File("/home/.codnexture")));
        check("Docs blocks .codnexture shard file", Docs.sensitive(new File("/home/.codnexture/shards/s1/state.json")));
        check("Docs blocks .agents dir", Docs.sensitive(new File("/home/.agents")));
        check("Docs blocks .agents skill file", Docs.sensitive(new File("/home/.agents/skills/a/SKILL.md")));
        check("Docs blocks /.local/share/hachineo/codex dir", Docs.sensitive(new File("/home/.local/share/hachineo/codex")));
        check("Docs blocks /.local/share/hachineo/codex descendant",
            Docs.sensitive(new File("/home/.local/share/hachineo/codex/current/codex")));

        // 2. Credential/config files anywhere (including copied into workspace or uppercase FUSE)
        check("Docs blocks standalone auth.json", Docs.sensitive(new File("/home/workspace/auth.json")));
        check("Docs blocks auth.json.bak", Docs.sensitive(new File("/home/workspace/auth.json.bak")));
        check("Docs blocks auth.json.tmp", Docs.sensitive(new File("/home/workspace/auth.json.tmp")));
        check("Docs blocks uppercase AUTH.JSON", Docs.sensitive(new File("/sdcard/codnexture/AUTH.JSON")));
        check("Docs blocks api-providers.json", Docs.sensitive(new File("/home/workspace/api-providers.json")));
        check("Docs blocks api-providers-backup.json", Docs.sensitive(new File("/home/workspace/api-providers-backup.json")));
        check("Docs blocks codex-install.json", Docs.sensitive(new File("/home/workspace/codex-install.json")));

        // 3. Ordinary files remain allowed
        check("Docs allows normal README.md", !Docs.sensitive(new File("/home/workspace/README.md")));
        check("Docs allows normal workspace config.toml", !Docs.sensitive(new File("/home/workspace/config.toml")));
        check("Docs allows normal package.json", !Docs.sensitive(new File("/home/workspace/package.json")));

        // 4. containsSensitive detects nested Codex secrets
        File tmp = Files.createTempDirectory("docs-codex-test").toFile();
        try {
            File proj = new File(tmp, "proj");
            File codexDir = new File(proj, ".codex");
            codexDir.mkdirs();
            Files.write(new File(codexDir, "config.toml").toPath(), "model = \"gpt-5\"\n".getBytes(StandardCharsets.UTF_8));
            check("Docs.containsSensitive catches nested .codex/config.toml", Docs.containsSensitive(proj));

            File clean = new File(tmp, "clean");
            clean.mkdirs();
            Files.write(new File(clean, "notes.txt").toPath(), "hello".getBytes(StandardCharsets.UTF_8));
            check("Docs.containsSensitive allows clean dir", !Docs.containsSensitive(clean));

            File sneaky = new File(tmp, "sneaky");
            sneaky.mkdirs();
            Files.write(new File(sneaky, "auth.json.tmp").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
            check("Docs.containsSensitive catches auth.json.tmp", Docs.containsSensitive(sneaky));
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testGatewayPortBlacklist9894() {
        // HostUrlPolicy: AGY (currentPort=9893) blocks Codnexture (9894) and 9893/9895
        check("HostUrlPolicy blocks 127.0.0.1:9894 under currentPort=9893",
            HostUrlPolicy.isGatewayUrl("http://127.0.0.1:9894/api/status", 9893));
        check("HostUrlPolicy blocks localhost:9894 under currentPort=9893",
            HostUrlPolicy.isGatewayUrl("http://localhost:9894/api/status", 9893));
        check("HostUrlPolicy blocks [::1]:9894 under currentPort=9893",
            HostUrlPolicy.isGatewayUrl("http://[::1]:9894/api/status", 9893));
        check("HostUrlPolicy blocks [::ffff:127.0.0.1]:9894 under currentPort=9893",
            HostUrlPolicy.isGatewayUrl("http://[::ffff:127.0.0.1]:9894/", 9893));
        check("HostUrlPolicy isForbiddenBrowserUrl blocks 127.0.0.1:9894",
            HostUrlPolicy.isForbiddenBrowserUrl("http://127.0.0.1:9894/", 9893));

        // Codex (currentPort=9894) blocks HachiNeo (9893), itself (9894), and 9895
        check("HostUrlPolicy blocks 127.0.0.1:9893 under currentPort=9894",
            HostUrlPolicy.isGatewayUrl("http://127.0.0.1:9893/api/status", 9894));
        check("HostUrlPolicy blocks 127.0.0.1:9895 under currentPort=9894",
            HostUrlPolicy.isGatewayUrl("http://127.0.0.1:9895/api/status", 9894));

        // Non-gateway ports and remote hosts remain allowed
        check("HostUrlPolicy allows 127.0.0.1:8080",
            !HostUrlPolicy.isGatewayUrl("http://127.0.0.1:8080/app", 9893));
        check("HostUrlPolicy allows remote host on 9894",
            !HostUrlPolicy.isGatewayUrl("https://api.openai.com:9894/v1", 9893));

        // ToolBrowserPolicy (pure JVM) blocks 9893, 9894, 9895 + dynamic gatewayPort
        check("ToolBrowserPolicy.allowed blocks 9894 when gw=9893",
            !ToolBrowserPolicy.allowed(URI.create("http://127.0.0.1:9894/x"), 9893));
        check("ToolBrowserPolicy.allowed blocks 9893 when gw=9894",
            !ToolBrowserPolicy.allowed(URI.create("http://localhost:9893/x"), 9894));
        check("ToolBrowserPolicy.allowed blocks 9895 when gw=9894",
            !ToolBrowserPolicy.allowed(URI.create("http://127.0.0.1:9895/x"), 9894));
        check("ToolBrowserPolicy.allowed allows 127.0.0.1:3000",
            ToolBrowserPolicy.allowed(URI.create("http://127.0.0.1:3000/"), 9894));
        check("ToolBrowserPolicy.isBlockedInternalUrl blocks 9894 when gw=9893",
            ToolBrowserPolicy.isBlockedInternalUrl("http://127.0.0.1:9894/api/status", 9893));
        check("ToolBrowserPolicy.isBlockedInternalUrl blocks leading-zero 09894",
            ToolBrowserPolicy.isBlockedInternalUrl("http://127.0.0.1:09894/api/status", 9893));
        check("ToolBrowserPolicy.isBlockedInternalUrl allows 127.0.0.1:3000",
            !ToolBrowserPolicy.isBlockedInternalUrl("http://127.0.0.1:3000/index.html", 9893));
    }

    private static void testShareGuardScrubAndCodexDiagnostics() throws IOException {
        // 1. Sensitive file guard (even copied into workspace / shared)
        check("Share.secret blocks workspace/auth.json",
            Share.secret(new File("/home/workspace/auth.json")));
        check("Share.secret blocks workspace/auth.json.bak",
            Share.secret(new File("/home/workspace/auth.json.bak")));
        check("Share.secret blocks shared/auth.json.tmp",
            Share.secret(new File("/sdcard/codnexture/auth.json.tmp")));
        check("Share.secret blocks any file in .codnexture/shards/**",
            Share.secret(new File("/home/.codnexture/shards/s1/session.jsonl")));
        check("Share.secret blocks nested file in .codnexture/shards/**",
            Share.secret(new File("/home/.codnexture/shards/s1/tmp/notes.txt")));
        check("Share.secret blocks standalone workspace/api-providers.json",
            Share.secret(new File("/home/workspace/api-providers.json")));
        check("Share.secret blocks standalone shared/api-providers-v2.json",
            Share.secret(new File("/sdcard/codnexture/api-providers-v2.json")));
        check("Share.secret blocks codex-install.json",
            Share.secret(new File("/home/workspace/codex-install.json")));
        check("Share.secret blocks .codex/config.toml",
            Share.secret(new File("/home/.codex/config.toml")));
        check("Share.secret allows ordinary workspace/README.md",
            !Share.secret(new File("/home/workspace/README.md")));
        check("Share.secret allows ordinary workspace/config.toml",
            !Share.secret(new File("/home/workspace/config.toml")));

        // 2. Scrubbing: Authorization Basic, URL credentials (preserving scheme+host), raw JWT
        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c-";
        String sample = "Authorization: Basic dXNlcjpzZWNyZXQ=\n"
            + "proxy-authorization: basic YWJjOmRlZjEyMw==\n"
            + "relay=https://alice:s3cr3t@api.openai.com/v1/responses\n"
            + "corp=https://bob@corp.com:p@ssw0rd@proxy.example.com:8443/v1\n"
            + "raw_jwt=" + jwt + " keep=alpha.beta.gamma\n";
        String scrubbed = Share.scrub(sample);
        check("Share.scrub removes Basic token", !scrubbed.contains("dXNlcjpzZWNyZXQ="));
        check("Share.scrub removes lowercase Proxy-Authorization Basic token", !scrubbed.contains("YWJjOmRlZjEyMw=="));
        check("Share.scrub removes URL user:pass", !scrubbed.contains("alice") && !scrubbed.contains("s3cr3t"));
        check("Share.scrub preserves URL scheme and host",
            scrubbed.contains("https://«已抹去»@api.openai.com/v1/responses"));
        check("Share.scrub handles @ inside URL user/pass and preserves host",
            !scrubbed.contains("p@ssw0rd") && scrubbed.contains("https://«已抹去»@proxy.example.com:8443/v1"));
        check("Share.scrub removes raw JWT", !scrubbed.contains("eyJhbGciOiJIUzI1NiJ9") && !scrubbed.contains("SflKxwRJSMe"));
        check("Share.scrub preserves non-JWT dotted text", scrubbed.contains("keep=alpha.beta.gamma"));

        // 3. Codex diagnostic helpers
        eq("ShareCodexHelper.logZipPrefix(codex)", ShareCodexHelper.logZipPrefix(true), "codnexture-logs-");
        eq("ShareCodexHelper.logZipPrefix(agy)", ShareCodexHelper.logZipPrefix(false), "hachineo-logs-");
        check("ShareCodexHelper.isOldLogZipName recognizes both slugs",
            ShareCodexHelper.isOldLogZipName("codnexture-logs-20261217.zip")
                && ShareCodexHelper.isOldLogZipName("hachineo-logs-20261217.zip")
                && !ShareCodexHelper.isOldLogZipName("other.zip"));
        String codexReadme = ShareCodexHelper.readmeHeader("Codnexture");
        check("ShareCodexHelper.readmeHeader uses Codnexture",
            codexReadme.contains("Codnexture") && !codexReadme.contains("HachiNeo"));
        String codexStatus = ShareCodexHelper.readyStatusLine(true, true, true, false, "0.178.0");
        check("ShareCodexHelper.readyStatusLine reports codexReady under Codex",
            codexStatus.contains("codexReady=true") && codexStatus.contains("0.178.0") && !codexStatus.contains("claude"));
        String agyStatus = ShareCodexHelper.readyStatusLine(true, false, false, true, "");
        check("ShareCodexHelper.readyStatusLine keeps claude line under AGY",
            agyStatus.contains("claude 就绪 true"));

        List<String> codexProbes = Arrays.asList(ShareCodexHelper.probeHosts(true));
        check("Codex probeHosts includes api.openai.com, chatgpt.com, github.com and excludes antigravity.google",
            codexProbes.contains("api.openai.com") && codexProbes.contains("chatgpt.com")
                && codexProbes.contains("github.com") && !codexProbes.contains("antigravity.google"));
        List<String> agyProbes = Arrays.asList(ShareCodexHelper.probeHosts(false));
        check("AGY probeHosts retains antigravity.google", agyProbes.contains("antigravity.google"));

        // 4. collectCodexLogs includes scrubbed ~/.codex/log/* and skips secret files
        File tmpHome = Files.createTempDirectory("share-codex-logs").toFile();
        try {
            File logDir = new File(tmpHome, ".codex/log");
            logDir.mkdirs();
            Files.write(new File(logDir, "codex-app.log").toPath(),
                ("Authorization: Basic dG9wU2VjcmV0\njwt=" + jwt + "\nhttps://u:p@api.openai.com/v1\nok-line\n")
                    .getBytes(StandardCharsets.UTF_8));
            Files.write(new File(logDir, "auth.json").toPath(),
                "{\"access_token\":\"must-not-pack\"}".getBytes(StandardCharsets.UTF_8));

            ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
            int count;
            try (ZipOutputStream zos = new ZipOutputStream(zipBytes)) {
                count = ShareCodexHelper.collectCodexLogs(tmpHome, zos, null);
            }
            eq("collectCodexLogs packs 1 non-secret log file", count, 1);

            Map<String, String> entries = new HashMap<>();
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes.toByteArray()))) {
                for (ZipEntry e = zis.getNextEntry(); e != null; e = zis.getNextEntry()) {
                    ByteArrayOutputStream eb = new ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    for (int n; (n = zis.read(chunk)) > 0; ) eb.write(chunk, 0, n);
                    entries.put(e.getName(), new String(eb.toByteArray(), StandardCharsets.UTF_8));
                }
            }
            check("collectCodexLogs writes codex-log/codex-app.log", entries.containsKey("codex-log/codex-app.log"));
            check("collectCodexLogs skips auth.json", !entries.containsKey("codex-log/auth.json"));
            String logText = entries.get("codex-log/codex-app.log");
            check("collectCodexLogs scrubs secrets in log",
                logText != null && logText.contains("ok-line")
                    && !logText.contains("dG9wU2VjcmV0")
                    && !logText.contains("eyJhbGciOiJIUzI1NiJ9")
                    && logText.contains("https://«已抹去»@api.openai.com/v1"));
        } finally {
            deleteRecursively(tmpHome);
        }
    }

    private static void testA11yProtectAndNormalization() {
        // 1. Automation protection covers Settings, Shizuku, both sibling packages, plus financial/2FA apps
        check("A11yProtect blocks com.android.settings",
            A11yProtect.isProtectedFromAutomation("com.android.settings"));
        check("A11yProtect blocks moe.shizuku.privileged.api",
            A11yProtect.isProtectedFromAutomation("moe.shizuku.privileged.api"));
        check("A11yProtect blocks rikka.shizuku",
            A11yProtect.isProtectedFromAutomation("rikka.shizuku"));
        check("A11yProtect blocks rikka.shizuku.manager",
            A11yProtect.isProtectedFromAutomation("rikka.shizuku.manager"));
        check("A11yProtect blocks ha.chi.neo",
            A11yProtect.isProtectedFromAutomation("ha.chi.neo"));
        check("A11yProtect blocks ha.chi.codnexture",
            A11yProtect.isProtectedFromAutomation("ha.chi.codnexture"));
        check("A11yProtect blocks Alipay",
            A11yProtect.isProtectedFromAutomation("com.eg.android.AlipayGphone"));
        check("A11yProtect allows Chrome",
            !A11yProtect.isProtectedFromAutomation("com.android.chrome"));
        eq("A11yProtect.firstProtectedFromAutomation catches sibling",
            A11yProtect.firstProtectedFromAutomation(Arrays.asList("com.android.chrome", "ha.chi.codnexture")),
            "ha.chi.codnexture");
        eq("A11yProtect.firstProtectedFromAutomation returns null on ordinary list",
            A11yProtect.firstProtectedFromAutomation(Arrays.asList("com.android.chrome", "org.mozilla.firefox")),
            null);

        // 2. Existing A11y.isProtectedPackage contract preserved for A11yProtectedPackageTest
        check("A11y.isProtectedPackage backward-compat ha.chi.neo=false", !A11y.isProtectedPackage("ha.chi.neo"));
        check("A11y.isProtectedPackage backward-compat settings=false", !A11y.isProtectedPackage("com.android.settings"));
        check("A11y.isProtectedPackage payment=true", A11y.isProtectedPackage("com.eg.android.AlipayGphone"));

        // 3. ComponentName normalization (short vs long forms)
        eq("normalize short neo/.A11y",
            A11yProtect.normalizeComponentName("ha.chi.neo/.A11y"),
            "ha.chi.neo/ha.chi.neo.A11y");
        eq("normalize long neo/ha.chi.neo.A11y",
            A11yProtect.normalizeComponentName("ha.chi.neo/ha.chi.neo.A11y"),
            "ha.chi.neo/ha.chi.neo.A11y");
        eq("normalize codnexture/ha.chi.neo.A11y",
            A11yProtect.normalizeComponentName("ha.chi.codnexture/ha.chi.neo.A11y"),
            "ha.chi.codnexture/ha.chi.neo.A11y");
        eq("normalize short codnexture/.A11y",
            A11yProtect.normalizeComponentName("ha.chi.codnexture/.A11y"),
            "ha.chi.codnexture/ha.chi.codnexture.A11y");
        check("componentMatches short & long neo",
            A11yProtect.componentMatches("ha.chi.neo/.A11y", "ha.chi.neo/ha.chi.neo.A11y"));
        check("componentMatches distinguishes neo vs codnexture",
            !A11yProtect.componentMatches("ha.chi.neo/ha.chi.neo.A11y", "ha.chi.codnexture/ha.chi.neo.A11y"));

        // 4. addEnabledService / removeEnabledService preserve sibling and deduplicate short/long forms
        eq("addEnabledService deduplicates existing short form",
            A11yProtect.addEnabledService("com.other/.Svc:ha.chi.neo/.A11y", "ha.chi.neo/ha.chi.neo.A11y"),
            "com.other/.Svc:ha.chi.neo/.A11y");
        eq("addEnabledService appends codnexture alongside neo",
            A11yProtect.addEnabledService("ha.chi.neo/.A11y", "ha.chi.codnexture/ha.chi.neo.A11y"),
            "ha.chi.neo/.A11y:ha.chi.codnexture/ha.chi.neo.A11y");
        eq("removeEnabledService removes short form when disabling long form and keeps codnexture",
            A11yProtect.removeEnabledService("ha.chi.neo/.A11y:ha.chi.codnexture/ha.chi.neo.A11y", "ha.chi.neo/ha.chi.neo.A11y"),
            "ha.chi.codnexture/ha.chi.neo.A11y");

        // 5. Dynamic brand label
        String msg = A11yProtect.notEnabledMessage("Codnexture");
        check("A11yProtect.notEnabledMessage uses Codnexture", msg.contains("Codnexture") && !msg.contains("HachiNeo"));
    }

    private static void testPrivRulesAndPrivIsolation() {
        // 1. PrivRules mutual sibling protection
        check("PrivRules.namesSelf protects codnexture when caller is neo",
            PrivRules.namesSelf("am force-stop ha.chi.codnexture", "ha.chi.neo"));
        check("PrivRules.touchesSelf protects codnexture when caller is neo",
            PrivRules.touchesSelf("pm clear ha.chi.cod'next'ure", "ha.chi.neo"));
        check("PrivRules.namesSelf protects neo when caller is codnexture",
            PrivRules.namesSelf("am force-stop ha.chi.neo", "ha.chi.codnexture"));
        check("PrivRules.touchesSelf protects neo when caller is codnexture",
            PrivRules.touchesSelf("pm clear ha.chi.n\"e\"o", "ha.chi.codnexture"));

        // 2. Priv session token validation & isolation (C4-P0-07)
        String tokA = "0123456789abcdef0123456789abcdef";
        String tokB = "fedcba9876543210fedcba9876543210";
        check("Priv.isValidSessionToken accepts 32-hex", Priv.isValidSessionToken(tokA));
        check("Priv.isValidSessionToken rejects null/empty/bad",
            !Priv.isValidSessionToken(null)
                && !Priv.isValidSessionToken("")
                && !Priv.isValidSessionToken("   ")
                && !Priv.isValidSessionToken("0123456789abcdef")
                && !Priv.isValidSessionToken("0123456789ABCDEF0123456789ABCDEF")
                && !Priv.isValidSessionToken("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"));

        Set<String> sessSet = new HashSet<>();
        check("recordSessionAllowed rejects empty token", !Priv.recordSessionAllowed(sessSet, ""));
        check("recordSessionAllowed rejects bad token", !Priv.recordSessionAllowed(sessSet, "not-a-token"));
        check("recordSessionAllowed stores tokA", Priv.recordSessionAllowed(sessSet, tokA));
        check("isSessionAllowed matches tokA", Priv.isSessionAllowed(sessSet, tokA));
        check("isSessionAllowed isolates tokB from tokA", !Priv.isSessionAllowed(sessSet, tokB));
        check("isSessionAllowed rejects empty token", !Priv.isSessionAllowed(sessSet, ""));

        // 3. Priv.verifyWitnessJson fail-closed on empty/untrusted/unattended/shared/mismatch/bad-MAC
        Priv.WitnessMacVerifier acceptOkMac = (n, a, t, tk, m) -> "valid-mac".equals(m) && a == 200 && t == 300;
        eq("verifyWitnessJson accepts valid MAC-verified witness",
            Priv.verifyWitnessJson("{\"tok\":\"" + tokA + "\",\"mac\":\"valid-mac\"}", "nonce1", 200, 300, acceptOkMac),
            tokA);
        eq("verifyWitnessJson rejects empty tok",
            Priv.verifyWitnessJson("{\"tok\":\"\",\"mac\":\"valid-mac\"}", "nonce1", 200, 300, acceptOkMac),
            null);
        eq("verifyWitnessJson rejects bad MAC",
            Priv.verifyWitnessJson("{\"tok\":\"" + tokA + "\",\"mac\":\"forged\"}", "nonce1", 200, 300, acceptOkMac),
            null);
        eq("verifyWitnessJson rejects unattended=true",
            Priv.verifyWitnessJson("{\"tok\":\"" + tokA + "\",\"mac\":\"valid-mac\",\"unattended\":true}", "nonce1", 200, 300, acceptOkMac),
            null);
        eq("verifyWitnessJson rejects shared=true",
            Priv.verifyWitnessJson("{\"tok\":\"" + tokA + "\",\"mac\":\"valid-mac\",\"shared\":true}", "nonce1", 200, 300, acceptOkMac),
            null);
        eq("verifyWitnessJson rejects pidMismatch=true",
            Priv.verifyWitnessJson("{\"tok\":\"" + tokA + "\",\"mac\":\"valid-mac\",\"pidMismatch\":true}", "nonce1", 200, 300, acceptOkMac),
            null);
        eq("verifyWitnessJson rejects isolated=false",
            Priv.verifyWitnessJson("{\"tok\":\"" + tokA + "\",\"mac\":\"valid-mac\",\"isolated\":false}", "nonce1", 200, 300, acceptOkMac),
            null);
        eq("verifyWitnessJson rejects malformed JSON",
            Priv.verifyWitnessJson("{not-json", "nonce1", 200, 300, acceptOkMac),
            null);
        eq("verifyWitnessJson rejects invalid pid <= 1",
            Priv.verifyWitnessJson("{\"tok\":\"" + tokA + "\",\"mac\":\"valid-mac\"}", "nonce1", 1, 300, acceptOkMac),
            null);

        // 4. chainTokenWith sanitizes witness return (empty / non-hex witness never leaks)
        java.util.function.IntUnaryOperator ppids = (p) -> p == 400 ? 300 : p == 300 ? 200 : p == 200 ? 100 : 1;
        eq("chainTokenWith drops empty witness token",
            Priv.chainTokenWith(400, 100, ppids, (p, f) -> p == 200 ? "" : "sh", (a, t) -> ""),
            null);
        eq("chainTokenWith drops non-hex witness token",
            Priv.chainTokenWith(400, 100, ppids, (p, f) -> p == 200 ? "" : "sh", (a, t) -> "invalid-session"),
            null);

        // 5. Coexistence-safe keepAlive(false)
        eq("Priv.siblingPackage(codex)", Priv.siblingPackage(true), "ha.chi.neo");
        eq("Priv.siblingPackage(agy)", Priv.siblingPackage(false), "ha.chi.codnexture");
        eq("Priv.keepAliveOffSteps(siblingInstalled=true) preserves global settings",
            Priv.keepAliveOffSteps(true).length, 0);
        eq("Priv.keepAliveOffSteps(siblingInstalled=false) restores both global settings",
            Priv.keepAliveOffSteps(false).length, 2);
    }

    private static void testPrivNoGuardBypassInHome() throws IOException {
        check("isNoGuardBypassInHome(null) -> false", !Priv.isNoGuardBypassInHome(null));
        check("isNoGuardBypass(null) -> false", !Priv.isNoGuardBypass(null));

        File home = Files.createTempDirectory("priv-noguard-test").toFile();
        try {
            File ng = new File(home, ".ccapp-noguard");
            File safe = new File(home, ".ccapp-safe-mode");
            File settings = new File(home, "ccapp-settings.json");

            // Missing .ccapp-noguard even with bypassPermissions -> false
            Files.write(settings.toPath(), "{\"permissionMode\":\"bypassPermissions\"}".getBytes(StandardCharsets.UTF_8));
            check("missing .ccapp-noguard -> false", !Priv.isNoGuardBypassInHome(home));

            // Directory named .ccapp-noguard (not a regular file) -> false
            ng.mkdir();
            check("directory .ccapp-noguard -> false", !Priv.isNoGuardBypassInHome(home));
            ng.delete();

            // .ccapp-noguard + bypassPermissions -> true
            Files.write(ng.toPath(), "1".getBytes(StandardCharsets.UTF_8));
            check(".ccapp-noguard + bypassPermissions -> true", Priv.isNoGuardBypassInHome(home));

            // .ccapp-noguard + .ccapp-safe-mode + bypassPermissions -> false
            Files.write(safe.toPath(), "1".getBytes(StandardCharsets.UTF_8));
            check(".ccapp-noguard + .ccapp-safe-mode -> false", !Priv.isNoGuardBypassInHome(home));
            safe.delete();
            check("after removing .ccapp-safe-mode -> true", Priv.isNoGuardBypassInHome(home));

            // .ccapp-noguard + permissionMode != bypassPermissions -> false
            Files.write(settings.toPath(), "{\"permissionMode\":\"default\"}".getBytes(StandardCharsets.UTF_8));
            check(".ccapp-noguard + permissionMode=default -> false", !Priv.isNoGuardBypassInHome(home));
            Files.write(settings.toPath(), "{\"permissionMode\":\"acceptEdits\"}".getBytes(StandardCharsets.UTF_8));
            check(".ccapp-noguard + permissionMode=acceptEdits -> false", !Priv.isNoGuardBypassInHome(home));

            // Malformed / non-object / wrong-type / missing ccapp-settings.json -> false (fail-closed)
            Files.write(settings.toPath(), "{malformed json".getBytes(StandardCharsets.UTF_8));
            check("malformed ccapp-settings.json -> false", !Priv.isNoGuardBypassInHome(home));
            Files.write(settings.toPath(), "[]".getBytes(StandardCharsets.UTF_8));
            check("array ccapp-settings.json -> false", !Priv.isNoGuardBypassInHome(home));
            Files.write(settings.toPath(), "{\"permissionMode\":true}".getBytes(StandardCharsets.UTF_8));
            check("non-string permissionMode -> false", !Priv.isNoGuardBypassInHome(home));
            settings.delete();
            check("missing ccapp-settings.json -> false", !Priv.isNoGuardBypassInHome(home));
        } finally {
            deleteRecursively(home);
        }
    }

    private static void testEnvDualAppAndCodexReady() throws Exception {
        // 1. Shared directory split
        eq("Env.sharedDir(codex)", Env.sharedDir(true).getPath(), "/sdcard/codnexture");
        eq("Env.sharedDir(agy)", Env.sharedDir(false).getPath(), "/sdcard/hachineo");

        // 2. Public codexReady() signature exists on Env
        Method m = Env.class.getMethod("codexReady");
        check("Env.codexReady is public boolean",
            Modifier.isPublic(m.getModifiers()) && m.getReturnType() == boolean.class);

        // 3. Uninstall flag isolation & Codex legacy fallback
        File tmp = Files.createTempDirectory("env-codex-test").toFile();
        try {
            File filesDir = new File(tmp, "files");
            filesDir.mkdirs();
            eq("Env.cliOffFlag(codex)", Env.cliOffFlag(filesDir, true).getName(), ".codex-uninstalled");
            eq("Env.cliOffFlag(agy)", Env.cliOffFlag(filesDir, false).getName(), ".agy-uninstalled");
            check("Env.isCliOff false when no flags",
                !Env.isCliOff(filesDir, true) && !Env.isCliOff(filesDir, false));

            // Only .codex-uninstalled present -> Codex off, AGY still on
            File codexFlag = Env.cliOffFlag(filesDir, true);
            Files.write(codexFlag.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
            check("Env.isCliOff(codex) true with .codex-uninstalled", Env.isCliOff(filesDir, true));
            check("Env.isCliOff(agy) false with only .codex-uninstalled", !Env.isCliOff(filesDir, false));
            codexFlag.delete();

            // Only legacy .agy-uninstalled present -> BOTH AGY and Codex recognize it
            File agyFlag = Env.cliOffFlag(filesDir, false);
            Files.write(agyFlag.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
            check("Env.isCliOff(codex) falls back to legacy .agy-uninstalled", Env.isCliOff(filesDir, true));
            check("Env.isCliOff(agy) true with .agy-uninstalled", Env.isCliOff(filesDir, false));

            // 4. codexReady binary check (missing, too small, non-exec, 4KB ELF, valid 16KB AArch64 ELF)
            File homeDir = new File(tmp, "home");
            File binDir = new File(homeDir, ".codnexture/bin");
            binDir.mkdirs();
            File bin = new File(binDir, "codex");
            check("codexReady false when missing", !Env.isCodexReadyAt(homeDir, false));

            Files.write(bin.toPath(), "too-short".getBytes(StandardCharsets.UTF_8));
            bin.setExecutable(true);
            check("codexReady false when < 64 bytes / non-ELF", !Env.isCodexReadyAt(homeDir, false));

            Files.write(bin.toPath(), makeValidElf64Aarch64(4096L));
            bin.setExecutable(true);
            check("codexReady false when ELF is 4KB aligned (< 16KB)", !Env.isCodexReadyAt(homeDir, false));

            Files.write(bin.toPath(), makeValidElf64Aarch64(16384L));
            bin.setExecutable(false);
            check("codexReady false when non-exec in direct mode", !Env.isCodexReadyAt(homeDir, false));
            check("codexReady true in loader mode even without +x", Env.isCodexReadyAt(homeDir, true));

            bin.setExecutable(true);
            check("codexReady true when valid 16KB AArch64 ELF and executable", Env.isCodexReadyAt(homeDir, false));

            // 5. Env.applyEngineAgyEnv: Codex 引擎不注入且剥离继承的 CCAPP_AGY / AGY_CLI_DISABLE_AUTO_UPDATE，AGY 引擎正常设置
            File agyBin = new File(homeDir, ".local/share/hachineo/agy/current/agy");
            Map<String, String> codexEnv = new HashMap<>();
            codexEnv.put("CCAPP_AGY", "/stale/agy");
            codexEnv.put("AGY_CLI_DISABLE_AUTO_UPDATE", "true");
            Env.applyEngineAgyEnv(codexEnv, agyBin, true);
            check("Env.applyEngineAgyEnv(codex) removes CCAPP_AGY and AGY_CLI_DISABLE_AUTO_UPDATE",
                !codexEnv.containsKey("CCAPP_AGY") && !codexEnv.containsKey("AGY_CLI_DISABLE_AUTO_UPDATE"));
            Map<String, String> agyEnv = new HashMap<>();
            Env.applyEngineAgyEnv(agyEnv, agyBin, false);
            eq("Env.applyEngineAgyEnv(agy) sets CCAPP_AGY", agyEnv.get("CCAPP_AGY"), agyBin.getPath());
            eq("Env.applyEngineAgyEnv(agy) sets AGY_CLI_DISABLE_AUTO_UPDATE=true", agyEnv.get("AGY_CLI_DISABLE_AUTO_UPDATE"), "true");
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testCodexA11yStringsXml() throws IOException {
        String root = System.getProperty("repo.root", ".");
        File enXml = new File(root, "android/res-codex/values/strings.xml");
        File zhXml = new File(root, "android/res-codex/values-zh/strings.xml");
        check("res-codex/values/strings.xml exists", enXml.isFile());
        check("res-codex/values-zh/strings.xml exists", zhXml.isFile());
        for (File xml : new File[] { enXml, zhXml }) {
            if (!xml.isFile()) continue;
            String body = new String(Files.readAllBytes(xml.toPath()), StandardCharsets.UTF_8);
            String label = xml.getParentFile().getName() + "/" + xml.getName();
            check(label + " defines a11y_label", body.contains("name=\"a11y_label\""));
            check(label + " defines a11y_summary", body.contains("name=\"a11y_summary\""));
            check(label + " defines a11y_desc", body.contains("name=\"a11y_desc\""));
            check(label + " mentions Codnexture and Codex", body.contains("Codnexture") && body.contains("Codex"));
            check(label + " has zero HachiNeo/Antigravity", !body.contains("HachiNeo") && !body.contains("Antigravity"));
        }
    }

    public static void main(String[] args) throws Exception {
        testDocsCodexProtection();
        testGatewayPortBlacklist9894();
        testShareGuardScrubAndCodexDiagnostics();
        testA11yProtectAndNormalization();
        testPrivRulesAndPrivIsolation();
        testPrivNoGuardBypassInHome();
        testEnvDualAppAndCodexReady();
        testCodexA11yStringsXml();
        if (fail > 0) {
            System.out.println("CodexIsolationSecurityTest: " + fail + " failed");
            System.exit(1);
        }
        System.out.println("CodexIsolationSecurityTest PASS");
    }
}
