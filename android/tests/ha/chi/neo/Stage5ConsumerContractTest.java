package ha.chi.neo;

import android.content.SharedPreferences;
import ha.chi.neo.ui.model.MiniJson;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * Stage 5 S0/P2-2: Real Java consumer & producer contract verification (Tier-2, compatible with agy & codex).
 * Exercises CodexFirstRunHelper, CodexGenerationStore, UpdateFreshness, UpdaterRepairGuard, DeviceTools, and A11y
 * directly against gateway/tests/fixtures/stage5-contracts/*.json and real synthesized artifacts.
 */
public final class Stage5ConsumerContractTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static final class MemPrefs implements SharedPreferences {
        final Map<String, Object> data = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String k, String d) { Object v = data.get(k); return v instanceof String s ? s : d; }
        @Override public Set<String> getStringSet(String k, Set<String> d) { return d; }
        @Override public int getInt(String k, int d) { Object v = data.get(k); return v instanceof Integer i ? i : d; }
        @Override public long getLong(String k, long d) { Object v = data.get(k); return v instanceof Long l ? l : d; }
        @Override public float getFloat(String k, float d) { Object v = data.get(k); return v instanceof Float f ? f : d; }
        @Override public boolean getBoolean(String k, boolean d) { Object v = data.get(k); return v instanceof Boolean b ? b : d; }
        @Override public boolean contains(String k) { return data.containsKey(k); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

        @Override
        public Editor edit() {
            return new Editor() {
                final Map<String, Object> staged = new HashMap<>();
                final Set<String> removed = new HashSet<>();
                boolean cleared = false;

                @Override public Editor putString(String k, String v) { staged.put(k, v); removed.remove(k); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { staged.put(k, v); removed.remove(k); return this; }
                @Override public Editor putInt(String k, int v) { staged.put(k, v); removed.remove(k); return this; }
                @Override public Editor putLong(String k, long v) { staged.put(k, v); removed.remove(k); return this; }
                @Override public Editor putFloat(String k, float v) { staged.put(k, v); removed.remove(k); return this; }
                @Override public Editor putBoolean(String k, boolean v) { staged.put(k, v); removed.remove(k); return this; }
                @Override public Editor remove(String k) { removed.add(k); staged.remove(k); return this; }
                @Override public Editor clear() { cleared = true; staged.clear(); removed.clear(); return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    if (cleared) data.clear();
                    for (String r : removed) data.remove(r);
                    data.putAll(staged);
                }
            };
        }
    }

    public static void main(String[] args) throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path fixturesDir = repoRoot.resolve("gateway/tests/fixtures/stage5-contracts");
        check(Files.isDirectory(fixturesDir), "stage5-contracts dir exists");

        verifyReleaseManifestConsumer(fixturesDir);
        verifyInstallGenerationAndRepairStateConsumers(fixturesDir);
        verifyUpdateCheckConsumer(fixturesDir);
        verifyDeviceHandshakeConsumer(fixturesDir);
        verifyOrgJsonConsumersInIsolatedLoader(fixturesDir);

        System.out.println("PASS Stage5ConsumerContractTest (" + passed + " assertions)");
    }

    private static Path resolveRepoRoot() {
        String prop = System.getProperty("repo.root", "");
        if (!prop.isEmpty()) return Path.of(prop);
        Path cwd = Path.of("").toAbsolutePath();
        if (Files.isDirectory(cwd.resolve("gateway/tests/fixtures/stage5-contracts"))) return cwd;
        throw new AssertionError("Cannot locate repo root (pass -Drepo.root=...)");
    }

    private static Map<String, Object> loadFixture(Path fixturesDir, String name) throws Exception {
        return MiniJson.asObj(MiniJson.parse(Files.readString(fixturesDir.resolve(name), StandardCharsets.UTF_8)));
    }

    private static Map<String, Object> findVector(Map<String, Object> doc, String id) {
        for (Object raw : MiniJson.asArr(doc.get("vectors"))) {
            Map<String, Object> v = MiniJson.asObj(raw);
            if (id.equals(MiniJson.str(v, "id", ""))) return v;
        }
        throw new AssertionError("Vector not found: " + id);
    }

    private static void verifyReleaseManifestConsumer(Path fixturesDir) throws Exception {
        Map<String, Object> rmDoc = loadFixture(fixturesDir, "release-manifest.json");
        Map<String, Object> igDoc = loadFixture(fixturesDir, "install-generation.json");
        byte[] pub32 = Base64.getDecoder().decode(MiniJson.str(rmDoc, "testPublicKeyBase64", ""));

        Map<String, Object> rmOk = MiniJson.asObj(findVector(rmDoc, "rm-01-success").get("input"));
        String rmOkJson = toJsonString(rmOk);
        CodexFirstRunHelper.RemoteManifest parsed = CodexFirstRunHelper.parseManifest(
            rmOkJson.getBytes(StandardCharsets.UTF_8), pub32);
        check("0.179.0".equals(parsed.version()), "parseManifest decoded version 0.179.0");
        check(MiniJson.str(rmOk, "sha256Bin", "").equals(parsed.sha256Bin()), "parseManifest decoded sha256Bin");
        check(MiniJson.str(rmOk, "built_at", "").equals(parsed.builtAt()), "parseManifest decoded built_at");

        String computedGenId = CodexGenerationStore.computeGenerationId(rmOk, MiniJson.str(rmOk, "sha256Bin", ""));
        String expectedGenId = MiniJson.str(MiniJson.asObj(findVector(igDoc, "ig-01-success").get("input")), "generationId", "");
        check(expectedGenId.equals(computedGenId), "Java computeGenerationId matches fixture generationId: " + computedGenId);

        // Bad sample rm-02-missing-sha256bin: stageAndCommitGeneration rejects missing sha256Bin
        Path tmp = Files.createTempDirectory("s5-consumer-rm-");
        try {
            byte[] elf = buildElf64(32768, 183, 16384L, 0L, 0L, (byte) 0x21);
            Map<String, Object> rmMissingSha = MiniJson.asObj(findVector(rmDoc, "rm-02-missing-sha256bin").get("input"));
            CodexGenerationStore.CommitResult missingRes = CodexGenerationStore.stageAndCommitGeneration(
                tmp.toFile(), "op-missing-sha", elf, toJsonString(rmMissingSha).getBytes(StandardCharsets.UTF_8),
                pub32, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            check(!missingRes.ok(), "stageAndCommitGeneration rejects rm-02 missing sha256Bin");

            // Malformed rm-04-corrupted-json: parseManifest throws IOException
            String rawBad = MiniJson.str(findVector(rmDoc, "rm-04-corrupted-json"), "input", "");
            boolean threw = false;
            try {
                CodexFirstRunHelper.parseManifest(rawBad.getBytes(StandardCharsets.UTF_8), pub32);
            } catch (IOException expected) {
                threw = true;
            }
            check(threw, "parseManifest rejects rm-04 truncated JSON");
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void verifyInstallGenerationAndRepairStateConsumers(Path fixturesDir) throws Exception {
        Map<String, Object> igDoc = loadFixture(fixturesDir, "install-generation.json");
        Map<String, Object> rsDoc = loadFixture(fixturesDir, "repair-state.json");
        Path tmp = Files.createTempDirectory("s5-consumer-ig-");
        try {
            File home = tmp.toFile();
            KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            byte[] spki = kp.getPublic().getEncoded();
            byte[] pub32 = Arrays.copyOfRange(spki, spki.length - 32, spki.length);

            byte[] elf = buildElf64(32768, 183, 16384L, 0L, 0L, (byte) 0x41);
            String shaBin = sha256Hex(elf);
            String unsigned = "{\"version\":\"rust-v0.179.0\",\"tag\":\"rust-v0.179.0\","
                + "\"codex_version\":\"codex-cli 0.179.0\",\"asset\":\"codex-aarch64-unknown-linux-musl.zst\","
                + "\"sha256Bin\":\"" + shaBin + "\",\"sha256Zst\":\"" + "a".repeat(64) + "\","
                + "\"sizeBin\":" + elf.length + ",\"sizeZst\":1024,\"built_at\":\"2026-12-20T00:00:00Z\"}";
            byte[] signedManifest = signManifest(kp, unsigned);

            CodexGenerationStore.CommitResult committed = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-ig", elf, signedManifest, pub32, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            check(committed.ok(), "stageAndCommitGeneration succeeds");

            CodexGenerationStore.ResolvedGeneration rg = CodexGenerationStore.resolveGeneration(home);
            CodexGenerationStore.VerificationResult vr = CodexGenerationStore.verifyInstallation(home, "full", true);
            check(rg.found() && "generation".equals(rg.source()), "resolveGeneration source=generation");
            check(vr.ok() && "full".equals(vr.level()) && "ok".equals(vr.state()) && "".equals(vr.reason()),
                "verifyInstallation full ok aligns with install-generation contract");
            check(!vr.hasFullFailureEvidence(), "healthy generation has no full failure evidence");
            check(UpdateFreshness.isLocalUsable(vr), "full verified ok satisfies UpdateFreshness.isLocalUsable");

            // Corrupt binary -> verifyInstallation emits damaged + sha256_mismatch + hasFullFailureEvidence
            byte[] corrupted = Arrays.copyOf(elf, elf.length);
            corrupted[corrupted.length - 1] ^= (byte) 0xff;
            Files.write(rg.binaryPath().toPath(), corrupted);

            CodexGenerationStore.VerificationResult vrBad = CodexGenerationStore.verifyInstallation(home, "full", true);
            check(!vrBad.ok() && "damaged".equals(vrBad.state()) && "sha256_mismatch".equals(vrBad.reason())
                && vrBad.hasFullFailureEvidence(),
                "tampered binary matches repair-state damaged/sha256_mismatch");
            check(!UpdateFreshness.isLocalUsable(vrBad), "damaged binary is NOT localUsable");

            // Quick check must preserve full failure evidence and cannot satisfy isLocalUsable
            CodexGenerationStore.VerificationResult vrQuick = CodexGenerationStore.verifyInstallation(home, "quick", false);
            check("quick".equals(vrQuick.level()) && vrQuick.hasFullFailureEvidence(),
                "quick check preserves full failure evidence (rs-05 invariant)");
            check(!UpdateFreshness.isLocalUsable(vrQuick), "quick check is NOT localUsable");

            // UpdaterRepairGuard parity with rs-01 / rs-02 / rs-05
            MemPrefs sp = new MemPrefs();
            Map<String, Object> rs2 = MiniJson.asObj(findVector(rsDoc, "rs-02-success-loop-blocked").get("input"));
            long now = MiniJson.numLong(rs2, "checkedAt", 1797728400000L);
            String bootId = "boot-s5";
            UpdaterRepairGuard.recordRepairAttempt(sp, shaBin, "rust-v0.179.0", false, now - 20_000L, 1000L, bootId);
            UpdaterRepairGuard.recordRepairAttempt(sp, shaBin, "rust-v0.179.0", false, now - 10_000L, 2000L, bootId);
            UpdaterRepairGuard.VerifyOutcome outBlocked = UpdaterRepairGuard.recordVerifyResult(
                sp, 1L, 1L, shaBin, "rust-v0.179.0", "t1", "t1", true, false, "sha256_mismatch", now, 3000L, bootId);
            check(outBlocked.autoRepairBlocked() && outBlocked.repairCount() == UpdaterRepairGuard.MAX_AUTO_REPAIRS_24H,
                "UpdaterRepairGuard reaches cap=2 -> autoRepairBlocked=true");
            check("error".equals(UpdaterRepairGuard.nextStateAfterVerify("damaged", true, true, false, true)),
                "nextStateAfterVerify matches rs-02 guardState=error");
            UpdaterRepairGuard.VerifyOutcome outQuick = UpdaterRepairGuard.recordVerifyResult(
                sp, 2L, 2L, shaBin, "rust-v0.179.0", "t2", "t2", false, true, "", now + 1000L, 4000L, bootId);
            check(outQuick.preservedFullFailure() && !outQuick.clearedGuard(),
                "UpdaterRepairGuard quick pass preserves full failure (rs-05)");

            // Bad pointer vectors ig-04 and ig-05 rejected by CodexGenerationStore
            File ptr = CodexGenerationStore.currentPathFile(home);
            for (String badId : List.of("ig-04-corrupted-absolute-path", "ig-05-corrupted-multiline-traversal")) {
                String badPtrVal = MiniJson.str(MiniJson.asObj(findVector(igDoc, badId).get("input")), "generationId", "");
                Files.writeString(ptr.toPath(), badPtrVal + "\n", StandardCharsets.UTF_8);
                check(CodexGenerationStore.readCurrentGenerationId(home) == null,
                    "readCurrentGenerationId rejects " + badId);
                CodexGenerationStore.VerificationResult badPtrVr = CodexGenerationStore.verifyInstallation(home, "full", true);
                check(!badPtrVr.ok() && "damaged".equals(badPtrVr.state())
                    && "corrupt_current_pointer".equals(badPtrVr.reason()),
                    "verifyInstallation rejects " + badId + " as corrupt_current_pointer");
            }
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void verifyUpdateCheckConsumer(Path fixturesDir) {
        Map<String, Object> ucDoc = loadFixtureSafe(fixturesDir, "update-check.json");

        Map<String, Object> uc1 = MiniJson.asObj(findVector(ucDoc, "uc-01-success-update-available").get("input"));
        UpdateFreshness f1 = UpdateFreshness.onRemoteVerified(
            MiniJson.str(uc1, "installed", ""), MiniJson.bool(uc1, "localUsable", false),
            MiniJson.str(uc1, "installedDigest", ""), MiniJson.str(uc1, "installedTag", ""),
            MiniJson.str(uc1, "latestVerified", ""), MiniJson.str(uc1, "latestDigest", ""),
            MiniJson.str(uc1, "latestTag", ""), MiniJson.numLong(uc1, "checkedAt", 0L));
        check("update_available".equals(f1.remoteStatus()) && !f1.sameVersionRebuild() && !f1.checkFailed(),
            "UpdateFreshness matches uc-01 update_available");

        Map<String, Object> uc2 = MiniJson.asObj(findVector(ucDoc, "uc-02-success-verified").get("input"));
        UpdateFreshness f2 = UpdateFreshness.onRemoteVerified(
            MiniJson.str(uc2, "installed", ""), MiniJson.bool(uc2, "localUsable", false),
            MiniJson.str(uc2, "installedDigest", ""), MiniJson.str(uc2, "installedTag", ""),
            MiniJson.str(uc2, "latestVerified", ""), MiniJson.str(uc2, "latestDigest", ""),
            MiniJson.str(uc2, "latestTag", ""), MiniJson.numLong(uc2, "checkedAt", 0L));
        check(UpdateFreshness.STATUS_VERIFIED.equals(f2.remoteStatus()) && !f2.checkFailed(),
            "UpdateFreshness matches uc-02 verified");

        Map<String, Object> uc3 = MiniJson.asObj(findVector(ucDoc, "uc-03-success-same-version-rebuild").get("input"));
        UpdateFreshness f3 = UpdateFreshness.onRemoteVerified(
            MiniJson.str(uc3, "installed", ""), MiniJson.bool(uc3, "localUsable", false),
            MiniJson.str(uc3, "installedDigest", ""), MiniJson.str(uc3, "installedTag", ""),
            MiniJson.str(uc3, "latestVerified", ""), MiniJson.str(uc3, "latestDigest", ""),
            MiniJson.str(uc3, "latestTag", ""), MiniJson.numLong(uc3, "checkedAt", 0L));
        check(UpdateFreshness.STATUS_UPDATE_AVAILABLE.equals(f3.remoteStatus()) && f3.sameVersionRebuild(),
            "UpdateFreshness matches uc-03 sameVersionRebuild=true");

        Map<String, Object> uc4 = MiniJson.asObj(findVector(ucDoc, "uc-04-success-local-usable-network-error").get("input"));
        UpdateFreshness prev = UpdateFreshness.onRemoteVerified(
            MiniJson.str(uc4, "installed", ""), true,
            MiniJson.str(uc4, "latestVerified", ""), false, MiniJson.numLong(uc4, "lastVerifiedAt", 0L));
        UpdateFreshness f4 = UpdateFreshness.onRemoteFailure(
            prev, MiniJson.str(uc4, "installed", ""), MiniJson.bool(uc4, "localUsable", false),
            MiniJson.str(uc4, "errorKind", ""), "connect refused", MiniJson.numLong(uc4, "checkedAt", 0L));
        check("network_error".equals(f4.remoteStatus())
            && f4.lastVerifiedAt() == MiniJson.numLong(uc4, "lastVerifiedAt", 0L)
            && f4.checkFailed()
            && f4.localUsable(),
            "UpdateFreshness matches uc-04 network_error without advancing lastVerifiedAt");

        Map<String, Object> uc5 = MiniJson.asObj(findVector(ucDoc, "uc-05-success-no-release").get("input"));
        UpdateFreshness f5 = UpdateFreshness.onNoRelease(
            UpdateFreshness.initial(MiniJson.str(uc5, "installed", ""), MiniJson.bool(uc5, "localUsable", false)),
            MiniJson.str(uc5, "installed", ""), MiniJson.bool(uc5, "localUsable", false),
            MiniJson.numLong(uc5, "checkedAt", 0L));
        check("no_release".equals(f5.remoteStatus()) && "".equals(f5.latestVerified())
            && f5.lastVerifiedAt() == 0L && f5.checkFailed(),
            "UpdateFreshness matches uc-05 no_release");
    }

    private static void verifyDeviceHandshakeConsumer(Path fixturesDir) {
        Map<String, Object> dhDoc = loadFixtureSafe(fixturesDir, "device-handshake.json");
        Map<String, Object> dhOk = MiniJson.asObj(findVector(dhDoc, "dh-01-success").get("input"));

        Map<String, Boolean> srv = new HashMap<>();
        Set<String> cli = new HashSet<>();
        for (Map.Entry<String, Object> e : MiniJson.asObj(dhOk.get("features")).entrySet()) {
            boolean enabled = Boolean.TRUE.equals(e.getValue());
            srv.put(e.getKey(), enabled);
            if (enabled) cli.add(e.getKey());
        }

        DeviceTools.HandshakeResult hr = DeviceTools.negotiateHandshake(
            MiniJson.numInt(dhOk, "protocolVersion", 0), cli, srv);
        check(hr.ok() && hr.protocolVersion() == 3 && DeviceTools.STATUS_SUCCEEDED.equals(hr.status()),
            "DeviceTools.negotiateHandshake accepts dh-01-success");
        check(Boolean.TRUE.equals(hr.features().get("screen_read"))
            && Boolean.TRUE.equals(hr.features().get("device_status")),
            "DeviceTools.negotiateHandshake enables owned features");

        for (Object rawHost : MiniJson.asArr(dhOk.get("protectedHosts"))) {
            String h = String.valueOf(rawHost);
            check(A11y.isProtectedHostOrAutomationPackage(h, "com.example.caller"),
                "A11y protects host package: " + h);
        }

        Map<String, Object> dhBadVer = MiniJson.asObj(findVector(dhDoc, "dh-03-unknown-protocol-version").get("input"));
        DeviceTools.HandshakeResult badHr = DeviceTools.negotiateHandshake(
            MiniJson.numInt(dhBadVer, "protocolVersion", 0), Set.of("screen_read"), srv);
        check(!badHr.ok() && DeviceTools.STATUS_UNSUPPORTED.equals(badHr.status()),
            "DeviceTools.negotiateHandshake rejects dh-03-unknown-protocol-version");
    }

    /**
     * android.jar 的 org.json.* 为 Stub!，故通过独立子优先类加载器注入纯 Java org.json 实作，
     * 直接实测 DeviceTools.handshake(JSONObject, Map) 与 UpdateFreshness.writeFieldsTo(JSONObject)。
     */
    private static void verifyOrgJsonConsumersInIsolatedLoader(Path fixturesDir) throws Exception {
        Path tmp = Files.createTempDirectory("s5-consumer-json-");
        try {
            Path stubSrc = tmp.resolve("src");
            Path stubOut = tmp.resolve("out");
            Files.createDirectories(stubOut);
            Path jsonEx = stubSrc.resolve("org/json/JSONException.java");
            Path jsonArr = stubSrc.resolve("org/json/JSONArray.java");
            Path jsonObj = stubSrc.resolve("org/json/JSONObject.java");
            Files.createDirectories(jsonObj.getParent());

            Files.writeString(jsonEx,
                "package org.json;\n"
                + "public class JSONException extends Exception { public JSONException(String m) { super(m); } }\n");
            Files.writeString(jsonArr,
                "package org.json;\n"
                + "import java.util.*;\n"
                + "public class JSONArray {\n"
                + "  final List<Object> xs = new ArrayList<>();\n"
                + "  public JSONArray() {}\n"
                + "  public JSONArray put(Object v) { xs.add(v); return this; }\n"
                + "  public int length() { return xs.size(); }\n"
                + "  public String getString(int i) throws JSONException { return String.valueOf(xs.get(i)); }\n"
                + "  public String optString(int i, String d) { return (i >= 0 && i < xs.size() && xs.get(i) != null) ? String.valueOf(xs.get(i)) : d; }\n"
                + "}\n");
            Files.writeString(jsonObj,
                "package org.json;\n"
                + "import java.util.*;\n"
                + "public class JSONObject {\n"
                + "  public static final Object NULL = new Object();\n"
                + "  private final Map<String, Object> m = new LinkedHashMap<>();\n"
                + "  public JSONObject() {}\n"
                + "  public JSONObject(Map<?, ?> map) {\n"
                + "    if (map != null) for (Map.Entry<?, ?> e : map.entrySet()) m.put(String.valueOf(e.getKey()), wrap(e.getValue()));\n"
                + "  }\n"
                + "  public JSONObject(String s) throws JSONException {\n"
                + "    Object p = ha.chi.neo.ui.model.MiniJson.parse(s);\n"
                + "    if (!(p instanceof Map<?, ?> mp)) throw new JSONException(\"not object\");\n"
                + "    for (Map.Entry<?, ?> e : mp.entrySet()) m.put(String.valueOf(e.getKey()), wrap(e.getValue()));\n"
                + "  }\n"
                + "  private static Object wrap(Object v) {\n"
                + "    if (v instanceof Map<?, ?> mp) return new JSONObject(mp);\n"
                + "    if (v instanceof List<?> ls) { JSONArray a = new JSONArray(); for (Object x : ls) a.put(wrap(x)); return a; }\n"
                + "    return v;\n"
                + "  }\n"
                + "  public boolean has(String k) { return m.containsKey(k); }\n"
                + "  public boolean isNull(String k) { return m.get(k) == null || m.get(k) == NULL; }\n"
                + "  public Object opt(String k) { return m.get(k); }\n"
                + "  public JSONObject put(String k, boolean v) throws JSONException { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, int v) throws JSONException { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, long v) throws JSONException { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, Object v) throws JSONException { m.put(k, v); return this; }\n"
                + "  public boolean optBoolean(String k, boolean d) { Object v = m.get(k); return v instanceof Boolean b ? b : d; }\n"
                + "  public int optInt(String k, int d) { Object v = m.get(k); return v instanceof Number n ? n.intValue() : d; }\n"
                + "  public long optLong(String k, long d) { Object v = m.get(k); return v instanceof Number n ? n.longValue() : d; }\n"
                + "  public String optString(String k, String d) { Object v = m.get(k); return v == null ? d : String.valueOf(v); }\n"
                + "  public JSONObject optJSONObject(String k) { Object v = m.get(k); return v instanceof JSONObject o ? o : null; }\n"
                + "  public JSONObject getJSONObject(String k) throws JSONException { Object v = m.get(k); if (v instanceof JSONObject o) return o; throw new JSONException(k); }\n"
                + "  public String getString(String k) throws JSONException { Object v = m.get(k); if (v == null) throw new JSONException(k); return String.valueOf(v); }\n"
                + "  public JSONArray names() { JSONArray a = new JSONArray(); for (String k : m.keySet()) a.put(k); return a; }\n"
                + "}\n");

            JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
            int rc = jc.run(null, null, null, "-cp", System.getProperty("java.class.path"), "-d", stubOut.toString(),
                jsonEx.toString(), jsonArr.toString(), jsonObj.toString());
            check(rc == 0, "org.json stub compile succeeded");

            URL outUrl = Stage5ConsumerContractTest.class.getProtectionDomain().getCodeSource().getLocation();
            try (URLClassLoader cl = new URLClassLoader(new URL[] { stubOut.toUri().toURL(), outUrl },
                    Stage5ConsumerContractTest.class.getClassLoader()) {
                @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null && (name.startsWith("org.json.") || name.startsWith("ha.chi.neo."))) {
                            try { c = findClass(name); } catch (ClassNotFoundException ignored) { /* 委派父类加载器 */ }
                        }
                        if (c == null) return super.loadClass(name, resolve);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                }
            }) {
                Class<?> jsonCls = cl.loadClass("org.json.JSONObject");
                Class<?> dtCls = cl.loadClass("ha.chi.neo.DeviceTools");
                Class<?> ufCls = cl.loadClass("ha.chi.neo.UpdateFreshness");
                Constructor<?> jsonCtor = jsonCls.getConstructor(String.class);

                // 1) DeviceTools.handshake(JSONObject, Map) on dh-01-success & bad samples
                Map<String, Object> dhDoc = loadFixture(fixturesDir, "device-handshake.json");
                Map<String, Object> dhOkMap = MiniJson.asObj(findVector(dhDoc, "dh-01-success").get("input"));
                Map<String, Boolean> srv = new HashMap<>();
                for (Map.Entry<String, Object> e : MiniJson.asObj(dhOkMap.get("features")).entrySet()) {
                    srv.put(e.getKey(), Boolean.TRUE.equals(e.getValue()));
                }
                Method hsM = dtCls.getDeclaredMethod("handshake", jsonCls, Map.class);
                hsM.setAccessible(true);
                Method optBool = jsonCls.getMethod("optBoolean", String.class, boolean.class);
                Method optInt = jsonCls.getMethod("optInt", String.class, int.class);
                Method optStr = jsonCls.getMethod("optString", String.class, String.class);

                Object dhOkJson = jsonCtor.newInstance(toJsonString(dhOkMap));
                Object hsRes = hsM.invoke(null, dhOkJson, srv);
                check(Boolean.TRUE.equals(optBool.invoke(hsRes, "ok", false)), "DeviceTools.handshake(JSONObject) accepts dh-01-success");
                check(Integer.valueOf(3).equals(optInt.invoke(hsRes, "protocolVersion", 0)), "DeviceTools.handshake protocolVersion=3");
                check("succeeded".equals(optStr.invoke(hsRes, "status", "")), "DeviceTools.handshake status=succeeded");

                for (String badId : List.of("dh-02-missing-build-id", "dh-03-unknown-protocol-version", "dh-07-corrupted-invalid-features-type")) {
                    Object badIn = jsonCtor.newInstance(toJsonString(MiniJson.asObj(findVector(dhDoc, badId).get("input"))));
                    Object badRes = hsM.invoke(null, badIn, srv);
                    check(Boolean.FALSE.equals(optBool.invoke(badRes, "ok", true)), "DeviceTools.handshake rejects " + badId);
                    check("unsupported".equals(optStr.invoke(badRes, "status", "")), "DeviceTools.handshake status=unsupported for " + badId);
                }

                // 2) UpdateFreshness.writeFieldsTo(JSONObject) matches update-check schema
                Method onRemoteVerified = ufCls.getDeclaredMethod(
                    "onRemoteVerified", String.class, boolean.class, String.class, String.class,
                    String.class, String.class, String.class, long.class);
                onRemoteVerified.setAccessible(true);
                Method writeFieldsTo = ufCls.getDeclaredMethod("writeFieldsTo", jsonCls);
                writeFieldsTo.setAccessible(true);
                Object uf = onRemoteVerified.invoke(null, "0.178.0", true, "a".repeat(64), "rust-v0.178.0",
                    "0.179.0", "b".repeat(64), "rust-v0.179.0", 1797728400000L);
                Object outObj = jsonCls.getConstructor().newInstance();
                writeFieldsTo.invoke(uf, outObj);
                check("update_available".equals(optStr.invoke(outObj, "remoteStatus", "")),
                    "UpdateFreshness.writeFieldsTo emits remoteStatus=update_available");
                check("0.179.0".equals(optStr.invoke(outObj, "latestVerified", "")),
                    "UpdateFreshness.writeFieldsTo emits latestVerified=0.179.0");
            }
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static Map<String, Object> loadFixtureSafe(Path fixturesDir, String name) {
        try {
            return loadFixture(fixturesDir, name);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String toJsonString(Map<String, Object> obj) {
        StringBuilder sb = new StringBuilder(256);
        writeJsonValue(sb, obj);
        return sb.toString();
    }

    private static void writeJsonValue(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Boolean b) {
            sb.append(b.booleanValue() ? "true" : "false");
        } else if (v instanceof Integer i) {
            sb.append(i.intValue());
        } else if (v instanceof Long l) {
            sb.append(l.longValue());
        } else if (v instanceof Number n) {
            sb.append(n);
        } else if (v instanceof String s) {
            sb.append(CodexGenerationIo.jsonStr(s));
        } else if (v instanceof List<?> list) {
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(',');
                writeJsonValue(sb, list.get(i));
            }
            sb.append(']');
        } else if (v instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(CodexGenerationIo.jsonStr(String.valueOf(e.getKey()))).append(':');
                writeJsonValue(sb, e.getValue());
            }
            sb.append('}');
        } else {
            sb.append(CodexGenerationIo.jsonStr(String.valueOf(v)));
        }
    }

    private static byte[] buildElf64(int size, int machine, long pAlign, long pOffset, long pVaddr, byte fill) {
        byte[] raw = new byte[Math.max(size, 256)];
        Arrays.fill(raw, fill);
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(0, (byte) 0x7f);
        buf.put(1, (byte) 'E');
        buf.put(2, (byte) 'L');
        buf.put(3, (byte) 'F');
        buf.put(4, (byte) 2);
        buf.put(5, (byte) 1);
        buf.put(6, (byte) 1);
        buf.putShort(16, (short) 2);
        buf.putShort(18, (short) machine);
        buf.putLong(32, 64L);
        buf.putShort(54, (short) 56);
        buf.putShort(56, (short) 1);
        buf.putInt(64, 1);
        buf.putInt(68, 5);
        buf.putLong(64 + 8, pOffset);
        buf.putLong(64 + 16, pVaddr);
        buf.putLong(64 + 24, pVaddr);
        buf.putLong(64 + 32, size);
        buf.putLong(64 + 40, size);
        buf.putLong(64 + 48, pAlign);
        return raw;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : d) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static byte[] signManifest(KeyPair kp, String unsignedJson) throws Exception {
        Map<String, Object> parsed = MiniJson.asObj(MiniJson.parse(unsignedJson));
        byte[] payload = CodexFirstRunHelper.canonicalManifestPayload(parsed);
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(kp.getPrivate());
        s.update(payload);
        String sigB64 = Base64.getEncoder().encodeToString(s.sign());
        int close = unsignedJson.lastIndexOf('}');
        return (unsignedJson.substring(0, close) + ",\"signature\":\"" + sigB64 + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (!Files.isSymbolicLink(f.toPath())) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }
}
