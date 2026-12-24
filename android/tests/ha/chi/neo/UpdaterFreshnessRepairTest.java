package ha.chi.neo;

import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * S2.1 修复环防绕过（F07）与更新新鲜度（F08）Java 侧回归测试：
 *   1. F07：full 失败 -> quick 成功 -> full 失败 绝不清除失败证据与修复次数；
 *   2. F07：旧 vGen / 错 taskId / 错代或空摘要回包被拒写；
 *   3. F07：同工件 24h 内最多自动修复 2 次，触顶后阻断自动修复并提供显式手工入口；
 *   4. F07：时钟回拨（同次开机与跨重启）、进程重启、设备重启均绝不赠送新修复次数；
 *   5. F07：仅同代同摘要 full 校验通过才清零失败证据与次数；
 *   6. F08：UpdateFeed 精确区分 network/timeout/rate_limit/invalid_manifest/http_error；
 *   7. F08：UpdateFreshness 区分 installed / remoteStatus / latestVerified / checkedAt / lastVerifiedAt / errorKind，
 *      断网/超时/无效清单/无发布均显示「本地可用，更新检查失败」并保留 lastVerifiedAt，绝不假报本地为最新，AGY 与 Codex 分开缓存。
 */
public final class UpdaterFreshnessRepairTest {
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
                final java.util.Set<String> removed = new java.util.HashSet<>();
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

        MemPrefs snapshotRestart() {
            MemPrefs copy = new MemPrefs();
            copy.data.putAll(this.data);
            return copy;
        }
    }

    public static void main(String[] args) throws Exception {
        testF07RepairLoopQuickFullAndCap();
        testF07ClockRollbackAndRestartResistance();
        testF07StaleVGenAndIdentityFence();
        testF08UpdateFreshnessContract();
        testF08UpdateFeedErrorKindClassification();
        testB2SameVersionRebuildAndFullLocalUsable();
        testB5UpdaterStaleVerifyCallbackZeroPrefsSideEffects();
        System.out.println("PASS UpdaterFreshnessRepairTest (" + passed + " assertions)");
    }

    private static void testF07RepairLoopQuickFullAndCap() {
        MemPrefs sp = new MemPrefs();
        String sha = "a".repeat(64);
        String tag = "devkit-2026.12.20";
        String boot1 = "boot-uuid-1";
        long wall0 = 1_800_000_000_000L;
        long mono0 = 100_000L;

        // 1. 首次 full 校验失败 -> 允许第 1 次自动修复
        UpdaterRepairGuard.VerifyOutcome f1 = UpdaterRepairGuard.recordVerifyResult(
            sp, 1L, 1L, sha, tag, "task-1", "task-1", true, false, "sha256_mismatch", wall0, mono0, boot1);
        check(f1.accepted() && !f1.autoRepairBlocked(), "first full fail accepted and auto repair allowed");
        check(UpdaterRepairGuard.canAutoRepair(sp, sha, tag, wall0 + 1000L, mono0 + 1000L, boot1), "auto repair #1 allowed");

        // 执行第 1 次自动修复完成
        UpdaterRepairGuard.recordRepairAttempt(sp, sha, tag, false, wall0 + 2000L, mono0 + 2000L, boot1);
        check(UpdaterRepairGuard.repairCountInWindow(sp, sha, tag, wall0 + 3000L, mono0 + 3000L, boot1) == 1,
            "repairCount == 1 after attempt #1");

        // full 失败 -> quick 正常 -> full 失败：quick 正常绝不能清零失败状态或修复次数！
        UpdaterRepairGuard.recordVerifyResult(
            sp, 2L, 2L, sha, tag, "task-2", "task-2", true, false, "sha256_mismatch", wall0 + 4000L, mono0 + 4000L, boot1);
        UpdaterRepairGuard.VerifyOutcome quickOk = UpdaterRepairGuard.recordVerifyResult(
            sp, 3L, 3L, sha, tag, "task-3", "task-3", false, true, "", wall0 + 5000L, mono0 + 5000L, boot1);
        check(quickOk.accepted() && quickOk.preservedFullFailure(), "quick pass must preserve prior full failure evidence");
        check(UpdaterRepairGuard.repairCountInWindow(sp, sha, tag, wall0 + 5000L, mono0 + 5000L, boot1) == 1,
            "quick pass must NOT clear repairCount");
        check("damaged".equals(UpdaterRepairGuard.nextStateAfterVerify("damaged", false, true, true, false)),
            "quick pass must NOT overwrite damaged state back to uptodate");

        // 允许第 2 次自动修复（上限 = 2）
        check(UpdaterRepairGuard.canAutoRepair(sp, sha, tag, wall0 + 6000L, mono0 + 6000L, boot1), "auto repair #2 allowed");
        UpdaterRepairGuard.recordRepairAttempt(sp, sha, tag, false, wall0 + 7000L, mono0 + 7000L, boot1);
        check(UpdaterRepairGuard.repairCountInWindow(sp, sha, tag, wall0 + 8000L, mono0 + 8000L, boot1) == 2,
            "repairCount == 2 after attempt #2");

        // 第 2 次修复后 full 依然失败 -> 触顶（2/2），自动修复被阻断，显式手工入口可用
        UpdaterRepairGuard.VerifyOutcome f3 = UpdaterRepairGuard.recordVerifyResult(
            sp, 4L, 4L, sha, tag, "task-4", "task-4", true, false, "sha256_mismatch", wall0 + 9000L, mono0 + 9000L, boot1);
        check(f3.autoRepairBlocked() && f3.manualRepairAvailable(), "after 2 auto repairs in 24h, auto blocked & manual available");
        check(!UpdaterRepairGuard.canAutoRepair(sp, sha, tag, wall0 + 10_000L, mono0 + 10_000L, boot1),
            "3rd auto repair within 24h must be blocked");

        // 2. 只有同代同摘要 full 校验通过才清零计数与失败证据
        UpdaterRepairGuard.VerifyOutcome wrongShaFullOk = UpdaterRepairGuard.recordVerifyResult(
            sp, 5L, 5L, "", tag, "task-5", "task-5", true, true, "", wall0 + 11_000L, mono0 + 11_000L, boot1);
        check(!wrongShaFullOk.clearedGuard(), "missing digest must NOT clear guard for artifact with known sha");
        check(!UpdaterRepairGuard.canAutoRepair(sp, sha, tag, wall0 + 12_000L, mono0 + 12_000L, boot1),
            "guard still active after missing-digest verify");

        UpdaterRepairGuard.VerifyOutcome realFullOk = UpdaterRepairGuard.recordVerifyResult(
            sp, 6L, 6L, sha, tag, "task-6", "task-6", true, true, "", wall0 + 13_000L, mono0 + 13_000L, boot1);
        check(realFullOk.clearedGuard(), "matching full verify pass clears repair guard");
        check(UpdaterRepairGuard.repairCountInWindow(sp, sha, tag, wall0 + 14_000L, mono0 + 14_000L, boot1) == 0,
            "repairCount reset to 0 only after matching full verify pass");
    }

    private static void testF07ClockRollbackAndRestartResistance() {
        MemPrefs sp = new MemPrefs();
        String sha = "b".repeat(64);
        String tag = "devkit-2026.12.20";
        String boot1 = "boot-uuid-A";
        long wall0 = 1_800_000_000_000L;
        long mono0 = 50_000L;

        // 消耗 2 次自动修复上限
        UpdaterRepairGuard.recordRepairAttempt(sp, sha, tag, false, wall0, mono0, boot1);
        UpdaterRepairGuard.recordRepairAttempt(sp, sha, tag, false, wall0 + 5_000L, mono0 + 5_000L, boot1);
        UpdaterRepairGuard.recordVerifyResult(sp, 1L, 1L, sha, tag, "t1", "t1", true, false, "damaged", wall0 + 6_000L, mono0 + 6_000L, boot1);
        check(!UpdaterRepairGuard.canAutoRepair(sp, sha, tag, wall0 + 7_000L, mono0 + 7_000L, boot1), "cap reached initially");

        // 1. 同次开机内系统时钟往回拨 48 小时 -> 绝不赠送新次数！
        long rolledBackWall = wall0 - 48L * 3600_000L;
        check(!UpdaterRepairGuard.canAutoRepair(sp, sha, tag, rolledBackWall, mono0 + 10_000L, boot1),
            "clock rollback within same boot must NOT grant new repair attempts");

        // 2. 进程重启（重新载入持久化 prefs）-> 绝不赠送新次数！
        MemPrefs restarted = sp.snapshotRestart();
        check(!UpdaterRepairGuard.canAutoRepair(restarted, sha, tag, wall0 + 30_000L, mono0 + 30_000L, boot1),
            "process restart must NOT grant new repair attempts");

        // 3. 设备重启（新 bootId + 单调时钟归零）且时间仅过 1 小时 -> 绝不赠送新次数！
        check(!UpdaterRepairGuard.canAutoRepair(restarted, sha, tag, wall0 + 3600_000L, 10_000L, "boot-uuid-B"),
            "device reboot within 24h must NOT grant new repair attempts");

        // 4. 设备重启 + 时钟同时回拨 10 年 -> 绝不赠送新次数！
        check(!UpdaterRepairGuard.canAutoRepair(restarted, sha, tag, wall0 - 10L * 365L * 86400_000L, 10_000L, "boot-uuid-C"),
            "device reboot + clock rollback must NOT grant new repair attempts");

        // 5. 真正自然流逝超过 24 小时后才重新开放窗口
        long after24h = wall0 + UpdaterRepairGuard.REPAIR_LOOP_GUARD_MS + 60_000L;
        check(UpdaterRepairGuard.canAutoRepair(restarted, sha, tag, after24h, mono0 + UpdaterRepairGuard.REPAIR_LOOP_GUARD_MS + 60_000L, boot1),
            "real >24h elapsed allows new window");
    }

    private static void testF07StaleVGenAndIdentityFence() {
        MemPrefs sp = new MemPrefs();
        String sha = "c".repeat(64);
        String tag = "devkit-2026.12.20";
        long now = 1_800_000_000_000L;

        UpdaterRepairGuard.recordRepairAttempt(sp, sha, tag, false, now, 1000L, "b1");
        UpdaterRepairGuard.recordRepairAttempt(sp, sha, tag, false, now + 1000L, 2000L, "b1");
        UpdaterRepairGuard.recordVerifyResult(sp, 5L, 5L, sha, tag, "t5", "t5", true, false, "bad", now + 2000L, 3000L, "b1");

        // 旧 vGen (4 < 5) 的 full 通过回包 -> 必须拒收，不可清零守卫！
        UpdaterRepairGuard.VerifyOutcome staleGen = UpdaterRepairGuard.recordVerifyResult(
            sp, 5L, 4L, sha, tag, "t4", "t5", true, true, "", now + 3000L, 4000L, "b1");
        check(!staleGen.accepted() && !staleGen.clearedGuard(), "stale vGen rejected");
        check(!UpdaterRepairGuard.canAutoRepair(sp, sha, tag, now + 4000L, 5000L, "b1"), "stale vGen cannot unlock cap");

        // 错 taskId 回包 -> 必须拒收！
        UpdaterRepairGuard.VerifyOutcome staleTask = UpdaterRepairGuard.recordVerifyResult(
            sp, 5L, 5L, sha, tag, "old-task", "cur-task", true, true, "", now + 4000L, 5000L, "b1");
        check(!staleTask.accepted() && !staleTask.clearedGuard(), "mismatched taskId rejected");
    }

    private static void testF08UpdateFreshnessContract() {
        long t1 = 1_800_000_000_000L;
        long t2 = t1 + 60_000L;
        long t3 = t2 + 60_000L;

        // 1. 首次成功核对（本地 0.178.0 == 远端 0.178.0）
        UpdateFreshness s1 = UpdateFreshness.onRemoteVerified("0.178.0", true, "0.178.0", false, t1);
        check("0.178.0".equals(s1.installed()) && "verified".equals(s1.remoteStatus())
            && "0.178.0".equals(s1.latestVerified()) && s1.checkedAt() == t1 && s1.lastVerifiedAt() == t1
            && s1.errorKind().isEmpty(),
            "initial verified freshness snapshot");

        // 2. 断网失败：保留 lastVerifiedAt=t1，推进 checkedAt=t2，本地可用但明确更新检查失败，绝不假报最新
        UpdateFreshness sOff = UpdateFreshness.onRemoteFailure(s1, "0.178.0", true, "network", "connection refused", t2);
        check("network_error".equals(sOff.remoteStatus()) && "network".equals(sOff.errorKind()), "network errorKind mapped");
        check(sOff.lastVerifiedAt() == t1 && sOff.checkedAt() == t2, "network failure preserves lastVerifiedAt");
        check(sOff.localUsable() && sOff.statusText().contains("本地可用，更新检查失败"),
            "network failure displays local-usable + check-failed");

        // 3. 从未验证过时的断网 / 无版本：latestVerified 必须为空，绝不把 installed 塞进 latestVerified！
        UpdateFreshness neverVerified = UpdateFreshness.initial("0.178.0", true);
        UpdateFreshness noRel = UpdateFreshness.onNoRelease(neverVerified, "0.178.0", true, t2);
        check("no_release".equals(noRel.remoteStatus()) && noRel.latestVerified().isEmpty() && noRel.lastVerifiedAt() == 0L,
            "no_release never fakes installed version as latestVerified");

        // 4. 超时与无效清单
        UpdateFreshness sTimeout = UpdateFreshness.onRemoteFailure(s1, "0.178.0", true, "timeout", "read timed out", t2);
        check("timeout".equals(sTimeout.remoteStatus()) && "timeout".equals(sTimeout.errorKind()) && sTimeout.lastVerifiedAt() == t1,
            "timeout keeps lastVerifiedAt");
        UpdateFreshness sBadMan = UpdateFreshness.onRemoteFailure(s1, "0.178.0", true, "invalid_manifest", "bad sig", t2);
        check("invalid_manifest".equals(sBadMan.remoteStatus()) && sBadMan.lastVerifiedAt() == t1,
            "invalid_manifest keeps lastVerifiedAt");

        // 5. 恢复并发现更新 0.179.0 -> 刷新 lastVerifiedAt=t3，状态 update_available
        UpdateFreshness sRec = UpdateFreshness.onRemoteVerified("0.178.0", true, "0.179.0", true, t3);
        check("update_available".equals(sRec.remoteStatus()) && "0.179.0".equals(sRec.latestVerified())
            && sRec.lastVerifiedAt() == t3 && sRec.errorKind().isEmpty(),
            "recovery updates latestVerified and lastVerifiedAt");

        // 6. AGY 与 Codex 分开缓存键且不缓存错误结果
        check(!UpdateFreshness.cacheKey("agy").equals(UpdateFreshness.cacheKey("codex")),
            "AGY and Codex use separate cache keys");
        check(!sOff.isCacheable() && !sTimeout.isCacheable() && !sBadMan.isCacheable(),
            "error freshness results are never cacheable");
        check(sRec.isCacheable(), "verified freshness result is cacheable");

        // 7. 缺少可用版本（empty latestSeenVersion）时不应该把本地当 latest 报 uptodate
        check(!UpdaterCodexHelper.hasVerifiedRemoteRelease("", false),
            "empty latestSeenVersion without found release is NOT a verified remote release");
    }

    private static void testF08UpdateFeedErrorKindClassification() throws Exception {
        File tmpDir = Files.createTempDirectory("feed-errkind-").toFile();
        ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        volatileHolder = true;
        Thread srv = new Thread(() -> {
            while (volatileHolder) {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(3000);
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                    String line = br.readLine();
                    if (line == null) continue;
                    String p = line.split(" ")[1];
                    for (String h; (h = br.readLine()) != null && !h.isEmpty(); ) {}
                    OutputStream out = s.getOutputStream();
                    if ("/bad-json".equals(p)) {
                        byte[] b = "{broken".getBytes(StandardCharsets.UTF_8);
                        out.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " + b.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.write(b);
                    } else if ("/timeout".equals(p)) {
                        try { Thread.sleep(600); } catch (InterruptedException ignored) {}
                    } else if ("/rl429".equals(p)) {
                        byte[] b = "rate limited".getBytes(StandardCharsets.UTF_8);
                        out.write(("HTTP/1.1 429 Too Many Requests\r\nRetry-After: 60\r\nConnection: close\r\nContent-Length: " + b.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.write(b);
                    } else {
                        byte[] b = "err".getBytes(StandardCharsets.UTF_8);
                        out.write(("HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\nContent-Length: " + b.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.write(b);
                    }
                    out.flush();
                } catch (IOException ignored) {
                    if (!volatileHolder) return;
                }
            }
        }, "feed-errkind-srv");
        srv.setDaemon(true);
        srv.start();
        try {
            String base = "http://127.0.0.1:" + ss.getLocalPort();
            UpdateFeed.RawFetchResult rBadJson = UpdateFeed.fetchGitHubRaw(base + "/bad-json", null, "chenshi723/hachineo", new File(tmpDir, "c1"), 2000, null, 1_800_000_000L);
            check("invalid_manifest".equals(rBadJson.errorKind), "corrupt JSON classified as invalid_manifest, got " + rBadJson.errorKind);

            UpdateFeed.RawFetchResult rTimeout = UpdateFeed.fetchGitHubRaw(base + "/timeout", null, "chenshi723/hachineo", new File(tmpDir, "c2"), 120, null, 1_800_000_000L);
            check("timeout".equals(rTimeout.errorKind), "socket timeout classified as timeout, got " + rTimeout.errorKind);

            UpdateFeed.RawFetchResult rRl = UpdateFeed.fetchGitHubRaw(base + "/rl429", null, "chenshi723/hachineo", new File(tmpDir, "c3"), 2000, null, 1_800_000_000L);
            check("rate_limit".equals(rRl.errorKind), "HTTP 429 classified as rate_limit, got " + rRl.errorKind);

            UpdateFeed.RawFetchResult rNet = UpdateFeed.fetchGitHubRaw("http://127.0.0.1:1/unreachable", null, "chenshi723/hachineo", new File(tmpDir, "c4"), 1000, null, 1_800_000_000L);
            check("network".equals(rNet.errorKind), "connection refused classified as network, got " + rNet.errorKind);
        } finally {
            volatileHolder = false;
            ss.close();
            deleteTree(tmpDir);
        }
    }

    private static volatile boolean volatileHolder;

    private static void testB2SameVersionRebuildAndFullLocalUsable() {
        long t1 = 1_800_000_100_000L;
        String shaA = "1".repeat(64);
        String shaB = "2".repeat(64);

        // 1. 同版本号不同 sha256 重建 -> update_available + sameVersionRebuild=true
        UpdateFreshness rebuild = UpdateFreshness.onRemoteVerified(
            "0.178.0", true, shaA, "rust-v0.178.0", "0.178.0", shaB, "rust-v0.178.0", t1);
        check(UpdateFreshness.STATUS_UPDATE_AVAILABLE.equals(rebuild.remoteStatus()),
            "B2 same version different sha256 reports update_available");
        check(rebuild.sameVersionRebuild(), "B2 sameVersionRebuild flag is true");
        check(shaA.equals(rebuild.installedDigest()) && shaB.equals(rebuild.latestDigest()),
            "B2 preserves installedDigest and latestDigest");

        // 2. 同版本号同 sha256 -> verified + sameVersionRebuild=false
        UpdateFreshness same = UpdateFreshness.onRemoteVerified(
            "0.178.0", true, shaB, "rust-v0.178.0", "0.178.0", shaB, "rust-v0.178.0", t1);
        check(UpdateFreshness.STATUS_VERIFIED.equals(same.remoteStatus()) && !same.sameVersionRebuild(),
            "B2 matching digest reports verified and sameVersionRebuild=false");

        // 3. 缺摘要时不同 tag 重建 -> update_available + sameVersionRebuild=true
        UpdateFreshness tagRebuild = UpdateFreshness.onRemoteVerified(
            "0.178.0", true, "", "rust-v0.178.0", "0.178.0", "", "rust-v0.178.0-r2", t1);
        check(UpdateFreshness.STATUS_UPDATE_AVAILABLE.equals(tagRebuild.remoteStatus()) && tagRebuild.sameVersionRebuild(),
            "B2 different tag without digest reports update_available + sameVersionRebuild=true");

        // 4. localUsable 仅在 full 完整性校验通过时为 true（quick / failed 均为 false）
        CodexGenerationStore.VerificationResult quickOk = new CodexGenerationStore.VerificationResult(
            true, "a".repeat(64), shaA, "", "quick", "ok", "", t1, 2, false, "");
        CodexGenerationStore.VerificationResult fullBad = new CodexGenerationStore.VerificationResult(
            false, "a".repeat(64), shaA, shaB, "full", "damaged", "sha256_mismatch", t1, 2, true, "sha256_mismatch");
        CodexGenerationStore.VerificationResult fullOk = new CodexGenerationStore.VerificationResult(
            true, "a".repeat(64), shaA, shaA, "full", "ok", "", t1, 2, false, "");
        check(!UpdateFreshness.isLocalUsable(null), "B2 null verify result -> localUsable=false");
        check(!UpdateFreshness.isLocalUsable(quickOk), "B2 quick verify result -> localUsable=false");
        check(!UpdateFreshness.isLocalUsable(fullBad), "B2 failed full verify result -> localUsable=false");
        check(UpdateFreshness.isLocalUsable(fullOk), "B2 passing full verify result -> localUsable=true");
    }

    private static void testB5UpdaterStaleVerifyCallbackZeroPrefsSideEffects() throws Exception {
        Path tmp = Files.createTempDirectory("upd-b5-fence-");
        try {
            Path stubSrc = tmp.resolve("src");
            Path stubOut = tmp.resolve("stubs");
            Path homeDir = Files.createDirectories(tmp.resolve("home"));
            Path usrDir = Files.createDirectories(tmp.resolve("usr"));
            Path filesDir = Files.createDirectories(tmp.resolve("files"));
            Files.createDirectories(new File(usrDir.toFile(), "bin").toPath());
            Files.writeString(new File(usrDir.toFile(), ".devkit-ok").toPath(),
                "{\"base\":\"https://example.invalid/devkit-2026.12.20\",\"sha256\":\"" + "d".repeat(64) + "\"}\n");
            File nodeBin = new File(usrDir.toFile(), "bin/node");
            Files.writeString(nodeBin.toPath(), "#!/bin/sh\n");
            nodeBin.setExecutable(true, false);
            Files.createDirectories(stubOut);

            Path logJava = stubSrc.resolve("android/util/Log.java");
            Path jsonObjJava = stubSrc.resolve("org/json/JSONObject.java");
            Path jsonArrJava = stubSrc.resolve("org/json/JSONArray.java");
            Path jsonExJava = stubSrc.resolve("org/json/JSONException.java");
            Path instJava = stubSrc.resolve("ha/chi/neo/Installer.java");
            Path ctxJava = stubSrc.resolve("ha/chi/neo/TestVerifyContext.java");
            Files.createDirectories(logJava.getParent());
            Files.createDirectories(jsonObjJava.getParent());
            Files.createDirectories(instJava.getParent());

            Files.writeString(logJava,
                "package android.util;\n"
                + "public final class Log {\n"
                + "  public static int i(String t, String m) { return 0; }\n"
                + "  public static int w(String t, String m) { return 0; }\n"
                + "  public static int e(String t, String m) { return 0; }\n"
                + "}\n");
            Files.writeString(jsonExJava,
                "package org.json;\n"
                + "public class JSONException extends Exception { public JSONException(String m) { super(m); } }\n");
            Files.writeString(jsonArrJava,
                "package org.json;\n"
                + "import java.util.*;\n"
                + "public class JSONArray {\n"
                + "  private final List<Object> xs = new ArrayList<>();\n"
                + "  public JSONArray() {}\n"
                + "  public JSONArray put(Object v) { xs.add(v); return this; }\n"
                + "  public int length() { return xs.size(); }\n"
                + "  public String toString() { return xs.toString(); }\n"
                + "}\n");
            Files.writeString(jsonObjJava,
                "package org.json;\n"
                + "import java.util.*;\n"
                + "public class JSONObject {\n"
                + "  public static final Object NULL = new Object();\n"
                + "  private final Map<String, Object> m = new HashMap<>();\n"
                + "  public JSONObject() {}\n"
                + "  public JSONObject(String s) {}\n"
                + "  public JSONObject put(String k, boolean v) throws JSONException { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, int v) throws JSONException { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, long v) throws JSONException { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, Object v) throws JSONException { m.put(k, v); return this; }\n"
                + "  public boolean optBoolean(String k) { return optBoolean(k, false); }\n"
                + "  public boolean optBoolean(String k, boolean d) { Object v = m.get(k); return v instanceof Boolean b ? b : d; }\n"
                + "  public int optInt(String k) { Object v = m.get(k); return v instanceof Number n ? n.intValue() : 0; }\n"
                + "  public String optString(String k) { return optString(k, \"\"); }\n"
                + "  public String optString(String k, String d) { Object v = m.get(k); return v == null ? d : String.valueOf(v); }\n"
                + "  public JSONArray optJSONArray(String k) { Object v = m.get(k); return v instanceof JSONArray a ? a : null; }\n"
                + "  public String toString() { return m.toString(); }\n"
                + "}\n");
            Files.writeString(instJava,
                "package ha.chi.neo;\n"
                + "import java.util.concurrent.*;\n"
                + "import org.json.JSONObject;\n"
                + "final class Installer {\n"
                + "  static final String DEVKIT_MIRROR = null;\n"
                + "  interface Progress { void step(String m); void bytes(long d, long t); }\n"
                + "  interface Source { java.io.InputStream open() throws java.io.IOException; }\n"
                + "  static volatile CountDownLatch ENTERED = new CountDownLatch(1);\n"
                + "  static volatile CountDownLatch RELEASE = new CountDownLatch(1);\n"
                + "  static volatile int NEXT_MISSING = 0;\n"
                + "  static volatile int NEXT_CHANGED = 0;\n"
                + "  String lastHost;\n"
                + "  Installer(Env env, Progress p) {}\n"
                + "  JSONObject verifyDevkit(boolean full) throws Exception {\n"
                + "    CountDownLatch e = ENTERED; if (e != null) e.countDown();\n"
                + "    CountDownLatch r = RELEASE; if (r != null) r.await(5, TimeUnit.SECONDS);\n"
                + "    return new JSONObject().put(\"manifest\", true).put(\"total\", 10)\n"
                + "      .put(\"missing\", NEXT_MISSING).put(\"changed\", NEXT_CHANGED);\n"
                + "  }\n"
                + "}\n");
            Files.writeString(ctxJava,
                "package ha.chi.neo;\n"
                + "import android.content.*;\n"
                + "import java.util.*;\n"
                + "import java.util.concurrent.atomic.AtomicInteger;\n"
                + "public final class TestVerifyContext extends ContextWrapper {\n"
                + "  public Map<String, Object> prefs;\n"
                + "  public AtomicInteger writeCount;\n"
                + "  private SharedPreferences sp;\n"
                + "  public TestVerifyContext() { super(null); }\n"
                + "  public void initState() {\n"
                + "    if (prefs == null) prefs = new HashMap<>();\n"
                + "    if (writeCount == null) writeCount = new AtomicInteger();\n"
                + "    if (sp != null) return;\n"
                + "    sp = new SharedPreferences() {\n"
                + "    @Override public Map<String, ?> getAll() { return new HashMap<>(prefs); }\n"
                + "    @Override public String getString(String k, String d) { Object v = prefs.get(k); return v instanceof String s ? s : d; }\n"
                + "    @Override public Set<String> getStringSet(String k, Set<String> d) { return d; }\n"
                + "    @Override public int getInt(String k, int d) { Object v = prefs.get(k); return v instanceof Integer i ? i : d; }\n"
                + "    @Override public long getLong(String k, long d) { Object v = prefs.get(k); return v instanceof Long l ? l : d; }\n"
                + "    @Override public float getFloat(String k, float d) { Object v = prefs.get(k); return v instanceof Float f ? f : d; }\n"
                + "    @Override public boolean getBoolean(String k, boolean d) { Object v = prefs.get(k); return v instanceof Boolean b ? b : d; }\n"
                + "    @Override public boolean contains(String k) { return prefs.containsKey(k); }\n"
                + "    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}\n"
                + "    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}\n"
                + "    @Override public Editor edit() {\n"
                + "      return new Editor() {\n"
                + "        final Map<String, Object> staged = new HashMap<>();\n"
                + "        final Set<String> removed = new HashSet<>();\n"
                + "        boolean cleared = false;\n"
                + "        @Override public Editor putString(String k, String v) { staged.put(k, v); removed.remove(k); return this; }\n"
                + "        @Override public Editor putStringSet(String k, Set<String> v) { return this; }\n"
                + "        @Override public Editor putInt(String k, int v) { staged.put(k, v); removed.remove(k); return this; }\n"
                + "        @Override public Editor putLong(String k, long v) { staged.put(k, v); removed.remove(k); return this; }\n"
                + "        @Override public Editor putFloat(String k, float v) { staged.put(k, v); removed.remove(k); return this; }\n"
                + "        @Override public Editor putBoolean(String k, boolean v) { staged.put(k, v); removed.remove(k); return this; }\n"
                + "        @Override public Editor remove(String k) { removed.add(k); staged.remove(k); return this; }\n"
                + "        @Override public Editor clear() { cleared = true; staged.clear(); removed.clear(); return this; }\n"
                + "        @Override public boolean commit() { apply(); return true; }\n"
                + "        @Override public void apply() {\n"
                + "          writeCount.incrementAndGet();\n"
                + "          if (cleared) prefs.clear();\n"
                + "          for (String r : removed) prefs.remove(r);\n"
                + "          prefs.putAll(staged);\n"
                + "        }\n"
                + "      };\n"
                + "    }\n"
                + "  };\n"
                + "  }\n"
                + "  @Override public SharedPreferences getSharedPreferences(String name, int mode) { initState(); return sp; }\n"
                + "  @Override public Object getSystemService(String name) { return null; }\n"
                + "}\n");

            JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
            int rc = jc.run(null, null, null, "-cp", System.getProperty("java.class.path"), "-d", stubOut.toString(),
                logJava.toString(), jsonExJava.toString(), jsonArrJava.toString(), jsonObjJava.toString(),
                instJava.toString(), ctxJava.toString());
            check(rc == 0, "B5 verify stub compile succeeded");

            URL outUrl = UpdaterFreshnessRepairTest.class.getProtectionDomain().getCodeSource().getLocation();
            try (URLClassLoader cl = new URLClassLoader(new URL[] { stubOut.toUri().toURL(), outUrl },
                    UpdaterFreshnessRepairTest.class.getClassLoader()) {
                @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null && ("android.util.Log".equals(name) || name.startsWith("org.json.")
                            || name.startsWith("ha.chi.neo."))) {
                            try { c = findClass(name); } catch (ClassNotFoundException ignored) {}
                        }
                        if (c == null) return super.loadClass(name, resolve);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                }
            }) {
                Class<?> updCls = cl.loadClass("ha.chi.neo.Updater");
                Class<?> itemCls = cl.loadClass("ha.chi.neo.Updater$Item");
                Class<?> envCls = cl.loadClass("ha.chi.neo.Env");
                Class<?> instCls = cl.loadClass("ha.chi.neo.Installer");
                Class<?> ctxCls = cl.loadClass("ha.chi.neo.TestVerifyContext");

                Field unsafeF = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
                unsafeF.setAccessible(true);
                Object unsafe = unsafeF.get(null);
                Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);

                Object env = alloc.invoke(unsafe, envCls);
                setObjField(env, "home", homeDir.toFile());
                setObjField(env, "usr", usrDir.toFile());
                setObjField(env, "files", filesDir.toFile());
                setObjField(env, "loader", false);

                Object fakeCtx = alloc.invoke(unsafe, ctxCls);
                ctxCls.getMethod("initState").invoke(fakeCtx);
                @SuppressWarnings("unchecked")
                Map<String, Object> prefsMap = (Map<String, Object>) getObjField(fakeCtx, "prefs");
                java.util.concurrent.atomic.AtomicInteger writeCount =
                    (java.util.concurrent.atomic.AtomicInteger) getObjField(fakeCtx, "writeCount");

                Constructor<?> itemCtor = itemCls.getDeclaredConstructor(String.class, String.class);
                itemCtor.setAccessible(true);
                Object appItem = itemCtor.newInstance("app", "HachiNeo");
                Object devkitItem = itemCtor.newInstance("devkit", "devkit");
                Object claudeItem = itemCtor.newInstance("claude", "Codex CLI");

                Object u = alloc.invoke(unsafe, updCls);
                setObjField(u, "ctx", fakeCtx);
                setObjField(u, "env", env);
                setObjField(u, "app", appItem);
                setObjField(u, "devkit", devkitItem);
                setObjField(u, "claude", claudeItem);

                String sha = "d".repeat(64);
                long now = System.currentTimeMillis();
                prefsMap.put(UpdaterRepairGuard.PREF_FULL_FAIL_SHA, sha);
                prefsMap.put(UpdaterRepairGuard.PREF_FULL_FAIL_TAG, "devkit-2026.12.20");
                prefsMap.put(UpdaterRepairGuard.PREF_FULL_FAIL_AT, now - 10_000L);
                prefsMap.put(UpdaterRepairGuard.PREF_REPAIR_SHA, sha);
                prefsMap.put(UpdaterRepairGuard.PREF_REPAIR_TAG, "devkit-2026.12.20");
                prefsMap.put(UpdaterRepairGuard.PREF_REPAIR_AT, now - 20_000L);
                prefsMap.put(UpdaterRepairGuard.PREF_REPAIR_COUNT, 2);
                prefsMap.put(UpdaterRepairGuard.PREF_HIGH_WATER_WALL, now - 5_000L);
                setObjField(devkitItem, "state", "damaged");
                setObjField(u, "devkitRepairLoopBlocked", true);

                Method verifyAsyncM = updCls.getDeclaredMethod("verifyAsync", boolean.class);
                verifyAsyncM.setAccessible(true);

                // 场景 1：过期 full=true 完好回包（已被 devkitVerifyGen++ & taskId 变更取代）-> 绝不能清零 SharedPreferences 或覆盖状态！
                java.util.concurrent.CountDownLatch entered1 = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.CountDownLatch release1 = new java.util.concurrent.CountDownLatch(1);
                setObjField(null, instCls, "ENTERED", entered1);
                setObjField(null, instCls, "RELEASE", release1);
                setObjField(null, instCls, "NEXT_MISSING", 0);
                setObjField(null, instCls, "NEXT_CHANGED", 0);
                writeCount.set(0);

                verifyAsyncM.invoke(u, true);
                check(entered1.await(3, java.util.concurrent.TimeUnit.SECONDS), "B5 stale verify #1 entered");
                synchronized (u) {
                    long g = (Long) getObjField(u, "devkitVerifyGen");
                    setObjField(u, "devkitVerifyGen", g + 1L);
                    setObjField(u, "devkitVerifyTaskId", "superseded-task");
                    setObjField(devkitItem, "state", "installing");
                }
                release1.countDown();
                waitUntilVerifyThreadIdle("upd-verify");
                check(writeCount.get() == 0, "B5 stale full-pass verify had ZERO SharedPreferences writes");
                check(prefsMap.containsKey(UpdaterRepairGuard.PREF_FULL_FAIL_AT)
                    && Integer.valueOf(2).equals(prefsMap.get(UpdaterRepairGuard.PREF_REPAIR_COUNT)),
                    "B5 stale verify preserved full-fail and repairCount=2");
                check("installing".equals(getObjField(devkitItem, "state"))
                    && getObjField(u, "lastVerify") == null
                    && Boolean.TRUE.equals(getObjField(u, "devkitRepairLoopBlocked")),
                    "B5 stale verify had ZERO memory side effects");

                // 场景 2：taskId 不匹配但 vGen 相等的过期异常回包 -> 也必须零写入拦截！
                prefsMap.clear();
                writeCount.set(0);
                setObjField(devkitItem, "state", "uptodate");
                java.util.concurrent.CountDownLatch entered2 = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.CountDownLatch release2 = new java.util.concurrent.CountDownLatch(1);
                setObjField(null, instCls, "ENTERED", entered2);
                setObjField(null, instCls, "RELEASE", release2);
                setObjField(null, instCls, "NEXT_MISSING", 4);
                verifyAsyncM.invoke(u, true);
                check(entered2.await(3, java.util.concurrent.TimeUnit.SECONDS), "B5 stale verify #2 entered");
                synchronized (u) {
                    setObjField(u, "devkitVerifyTaskId", "different-task-id");
                }
                release2.countDown();
                waitUntilVerifyThreadIdle("upd-verify");
                check(writeCount.get() == 0 && prefsMap.isEmpty(),
                    "B5 taskId-mismatched stale verify wrote ZERO SharedPreferences entries");
                check("verifying".equals(getObjField(devkitItem, "state")) && getObjField(u, "lastVerify") == null,
                    "B5 taskId-mismatched stale verify did not commit lastVerify");

                // 场景 3：正常未过期 full=true 校验失败回包 -> 写入 PREF_FULL_FAIL_* 与 damaged 状态
                setObjField(devkitItem, "state", "uptodate");
                java.util.concurrent.CountDownLatch entered3 = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.CountDownLatch release3 = new java.util.concurrent.CountDownLatch(1);
                setObjField(null, instCls, "ENTERED", entered3);
                setObjField(null, instCls, "RELEASE", release3);
                setObjField(null, instCls, "NEXT_MISSING", 2);
                verifyAsyncM.invoke(u, true);
                check(entered3.await(3, java.util.concurrent.TimeUnit.SECONDS), "B5 live verify entered");
                release3.countDown();
                waitUntilVerifyThreadIdle("upd-verify");
                check(writeCount.get() > 0 && prefsMap.containsKey(UpdaterRepairGuard.PREF_FULL_FAIL_AT),
                    "B5 non-stale verify commits SharedPreferences full-fail record");
                check("damaged".equals(getObjField(devkitItem, "state")) && getObjField(u, "lastVerify") != null,
                    "B5 non-stale verify updates devkit state and lastVerify");
            }
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void waitUntilVerifyThreadIdle(String prefix) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline) {
            boolean alive = false;
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (prefix.equals(t.getName()) && t.isAlive()) { alive = true; break; }
            }
            if (!alive) return;
            Thread.sleep(10L);
        }
    }

    private static void setObjField(Object target, String name, Object val) throws Exception {
        setObjField(target, target.getClass(), name, val);
    }

    private static void setObjField(Object target, Class<?> cls, String name, Object val) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }

    private static Object getObjField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }
}
