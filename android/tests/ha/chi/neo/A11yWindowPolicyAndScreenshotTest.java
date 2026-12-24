package ha.chi.neo;

import android.view.accessibility.AccessibilityWindowInfo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 第二批无障碍窗口身份决策、SystemUI 细分、截屏隐私闭环、异步超时回收与专属缓存安全轮转行为测试。
 */
public final class A11yWindowPolicyAndScreenshotTest {
    private static int checks;

    private static final A11yWindowPolicy.Bounds SCREEN = new A11yWindowPolicy.Bounds(0, 0, 1080, 2400);
    private static final A11yWindowPolicy.Bounds STATUS_BAR = new A11yWindowPolicy.Bounds(0, 0, 1080, 96);
    private static final A11yWindowPolicy.Bounds NAV_BAR = new A11yWindowPolicy.Bounds(0, 2280, 1080, 2400);

    private static void ok(String msg, boolean cond) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static A11yWindowPolicy.WindowEntry chromeBar(A11yWindowPolicy.Bounds b) {
        return new A11yWindowPolicy.WindowEntry(
            A11yWindowPolicy.SYSTEM_UI_PKG, AccessibilityWindowInfo.TYPE_SYSTEM,
            false, false, false, b, true, false);
    }

    private static A11yWindowPolicy.WindowEntry appWin(String pkg, boolean active, A11yWindowPolicy.Bounds b, boolean pw) {
        return new A11yWindowPolicy.WindowEntry(
            pkg, AccessibilityWindowInfo.TYPE_APPLICATION, active, active, false, b, true, pw);
    }

    private static A11yWindowPolicy.ScreenSnapshot snap(
            String activePkg, boolean activePw, List<A11yWindowPolicy.WindowEntry> wins, long epoch) {
        return new A11yWindowPolicy.ScreenSnapshot(
            true, "ha.chi.neo", activePkg != null, activePkg, SCREEN, activePw, false, wins, epoch);
    }

    private static void testUnknownIdentityAndSystemUiSubdivision() {
        // 1) 空身份 / null / "null" 字面量 / 窗口列表获取失败一律 fail-closed
        ok("disconnected service rejected",
            A11yWindowPolicy.evaluate(new A11yWindowPolicy.ScreenSnapshot(
                false, "ha.chi.neo", true, "com.android.chrome", SCREEN, false, false, List.of(), 1L), false)
                .kind() == A11yWindowPolicy.BlockKind.SERVICE_OFF);
        ok("missing active root rejected",
            A11yWindowPolicy.evaluate(new A11yWindowPolicy.ScreenSnapshot(
                true, "ha.chi.neo", false, "", SCREEN, false, false, List.of(), 1L), false)
                .kind() == A11yWindowPolicy.BlockKind.UNKNOWN_IDENTITY);
        ok("blank active package rejected",
            A11yWindowPolicy.evaluate(snap("   ", false, List.of(), 1L), false)
                .kind() == A11yWindowPolicy.BlockKind.UNKNOWN_IDENTITY);
        ok("literal 'null' active package rejected",
            A11yWindowPolicy.evaluate(snap("null", false, List.of(), 1L), false)
                .kind() == A11yWindowPolicy.BlockKind.UNKNOWN_IDENTITY);
        ok("windows fetch failure rejected",
            A11yWindowPolicy.evaluate(new A11yWindowPolicy.ScreenSnapshot(
                true, "ha.chi.neo", true, "com.android.chrome", SCREEN, false, true, List.of(), 1L), false)
                .kind() == A11yWindowPolicy.BlockKind.UNKNOWN_IDENTITY);
        ok("unknown identity TYPE_APPLICATION split-screen window rejected",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, Arrays.asList(
                appWin("com.android.chrome", true, new A11yWindowPolicy.Bounds(0, 0, 1080, 1200), false),
                new A11yWindowPolicy.WindowEntry("", AccessibilityWindowInfo.TYPE_APPLICATION,
                    false, false, false, new A11yWindowPolicy.Bounds(0, 1200, 1080, 2400), false, false)
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.UNKNOWN_IDENTITY);

        // 2) SystemUI 保护规则仍在：作为活动窗口无条件拒绝，非活动薄状态栏/导航栏放行，活动/聚焦/遮挡/缺边界 SystemUI 拒绝
        ok("SystemUI package remains protected rule",
            A11y.isProtectedHostOrAutomationPackage(A11yWindowPolicy.SYSTEM_UI_PKG, "ha.chi.neo"));
        ok("SystemUI as active window is always blocked",
            A11yWindowPolicy.evaluate(snap(A11yWindowPolicy.SYSTEM_UI_PKG, false, List.of(chromeBar(STATUS_BAR)), 1L), false)
                .kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);
        ok("Normal app with non-active thin SystemUI status & nav bars is allowed",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, Arrays.asList(
                appWin("com.android.chrome", true, SCREEN, false),
                chromeBar(STATUS_BAR),
                chromeBar(NAV_BAR)
            ), 1L), false).allowed());

        // 横屏右侧细导航条放行
        A11yWindowPolicy.Bounds landScreen = new A11yWindowPolicy.Bounds(0, 0, 2400, 1080);
        A11yWindowPolicy.Bounds sideNav = new A11yWindowPolicy.Bounds(2280, 0, 2400, 1080);
        ok("Landscape thin side nav bar is allowed",
            A11yWindowPolicy.evaluate(new A11yWindowPolicy.ScreenSnapshot(
                true, "ha.chi.neo", true, "com.android.chrome", landScreen, false, false,
                Arrays.asList(appWin("com.android.chrome", true, landScreen, false), chromeBar(sideNav)), 1L), false)
                .allowed());

        // 活动 / 聚焦 / 无障碍聚焦 SystemUI（即使是薄条）必须拦截
        ok("Active SystemUI thin bar is blocked",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                new A11yWindowPolicy.WindowEntry(A11yWindowPolicy.SYSTEM_UI_PKG, AccessibilityWindowInfo.TYPE_SYSTEM,
                    true, false, false, STATUS_BAR, true, false)
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);
        ok("Focused SystemUI thin bar is blocked",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                new A11yWindowPolicy.WindowEntry(A11yWindowPolicy.SYSTEM_UI_PKG, AccessibilityWindowInfo.TYPE_SYSTEM,
                    false, true, false, STATUS_BAR, true, false)
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);
        ok("A11y-focused SystemUI thin bar is blocked",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                new A11yWindowPolicy.WindowEntry(A11yWindowPolicy.SYSTEM_UI_PKG, AccessibilityWindowInfo.TYPE_SYSTEM,
                    false, false, true, STATUS_BAR, true, false)
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);

        // 下拉通知栏 / 锁屏 / 顶部悬浮通知横幅 / 居中弹窗遮挡主窗的 SystemUI 必须拦截
        ok("Occluding SystemUI notification shade is blocked",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                chromeBar(new A11yWindowPolicy.Bounds(0, 0, 1080, 1800))
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);
        ok("Top-edge SystemUI heads-up notification banner (260px) is blocked",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                chromeBar(new A11yWindowPolicy.Bounds(0, 0, 1080, 260))
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);
        ok("Centered SystemUI modal dialog covering active center is blocked",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                chromeBar(new A11yWindowPolicy.Bounds(100, 950, 980, 1450))
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);
        ok("SystemUI missing bounds fails closed",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                chromeBar(new A11yWindowPolicy.Bounds(0, 0, 0, 0))
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);
        ok("SystemUI non-TYPE_SYSTEM window is blocked",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                new A11yWindowPolicy.WindowEntry(A11yWindowPolicy.SYSTEM_UI_PKG, AccessibilityWindowInfo.TYPE_APPLICATION,
                    false, false, false, STATUS_BAR, true, false)
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);
        ok("SystemUI with password node is blocked even if thin",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                new A11yWindowPolicy.WindowEntry(A11yWindowPolicy.SYSTEM_UI_PKG, AccessibilityWindowInfo.TYPE_SYSTEM,
                    false, false, false, STATUS_BAR, true, true)
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);

        // 金融/双生宿主包无豁免（哪怕小窗非活动也必拦）
        ok("Protected banking app even in small non-active window is blocked",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                new A11yWindowPolicy.WindowEntry("com.eg.android.AlipayGphone", AccessibilityWindowInfo.TYPE_SYSTEM,
                    false, false, false, STATUS_BAR, true, false)
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);
        ok("Sibling Codnexture package is blocked",
            A11yWindowPolicy.evaluate(snap("com.android.chrome", false, List.of(
                appWin("ha.chi.codnexture", false, STATUS_BAR, false)
            ), 1L), false).kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE);
    }

    private static void testContinuationPasswordAndRevocation() {
        List<A11yWindowPolicy.WindowEntry> normalWins = Arrays.asList(
            appWin("com.android.chrome", true, SCREEN, false),
            chromeBar(STATUS_BAR)
        );
        A11yWindowPolicy.ScreenSnapshot before = snap("com.android.chrome", false, normalWins, 10L);
        A11yWindowPolicy.ScreenSnapshot afterSame = snap("com.android.chrome", false, Arrays.asList(
            appWin("com.android.chrome", true, SCREEN, false),
            chromeBar(STATUS_BAR),
            chromeBar(NAV_BAR)
        ), 10L);

        // 读屏允许含密码框（脱敏占位），截屏拒绝含密码框
        A11yWindowPolicy.ScreenSnapshot withPw = snap("com.android.chrome", true, normalWins, 10L);
        ok("screen_read allows password window with redaction", A11yWindowPolicy.evaluate(withPw, false).allowed());
        ok("screenshot rejects visible password node",
            A11yWindowPolicy.evaluate(withPw, true).kind() == A11yWindowPolicy.BlockKind.PASSWORD_VISIBLE);

        // 正常续期（窗口未切换、授权代次未变、刷新成功）放行
        ok("continuation allowed when unchanged",
            A11yWindowPolicy.evaluateContinuation(before, afterSame, true, true, true).allowed());

        // WebView 延迟期间 root.refresh() 失败 -> 拒绝
        ok("WebView refresh failure rejected",
            A11yWindowPolicy.evaluateContinuation(before, afterSame, false, false, true)
                .kind() == A11yWindowPolicy.BlockKind.REFRESH_FAILED);

        // 延迟/截屏期间窗口切换到另一普通应用 -> 拒绝
        A11yWindowPolicy.ScreenSnapshot switched = snap("org.mozilla.firefox", false, List.of(
            appWin("org.mozilla.firefox", true, SCREEN, false), chromeBar(STATUS_BAR)), 10L);
        ok("window switch mid-operation rejected",
            A11yWindowPolicy.evaluateContinuation(before, switched, true, true, true)
                .kind() == A11yWindowPolicy.BlockKind.WINDOW_CHANGED);

        // 延迟/截屏期间弹出密码框 -> 截屏复核拒绝
        ok("password field appeared before screenshot delivery rejected",
            A11yWindowPolicy.evaluateContinuation(before, withPw, true, true, true)
                .kind() == A11yWindowPolicy.BlockKind.PASSWORD_VISIBLE);

        // 延迟/截屏期间撤销授权（epoch 变化或 stillAuthorized=false）-> 拒绝
        A11yWindowPolicy.ScreenSnapshot revokedSnap = snap("com.android.chrome", false, normalWins, 11L);
        ok("auth epoch revocation rejected",
            A11yWindowPolicy.evaluateContinuation(before, revokedSnap, true, true, true)
                .kind() == A11yWindowPolicy.BlockKind.AUTH_REVOKED);
        ok("stillAuthorized=false rejected",
            A11yWindowPolicy.evaluateContinuation(before, afterSame, true, true, false)
                .kind() == A11yWindowPolicy.BlockKind.AUTH_REVOKED);
    }

    private static final class FakeBitmap {
        final AtomicInteger recycled = new AtomicInteger();
        void recycle() { recycled.incrementAndGet(); }
    }

    private static void testScreenshotDeliveryGate() throws Exception {
        // 1) 超时后迟到回调必须立刻回收 Bitmap
        A11yWindowPolicy.ScreenshotDeliveryGate<FakeBitmap> timeoutGate =
            new A11yWindowPolicy.ScreenshotDeliveryGate<>(FakeBitmap::recycle);
        A11yWindowPolicy.ScreenshotDeliveryGate.Outcome<FakeBitmap> timedOut = timeoutGate.awaitAndTake(15L);
        ok("timed out outcome flagged", timedOut.timedOut() && timedOut.value() == null);
        ok("gate is closed after timeout", timeoutGate.isClosed());
        FakeBitmap lateBmp = new FakeBitmap();
        boolean accepted = timeoutGate.complete(lateBmp);
        ok("late delivery rejected", !accepted);
        ok("late bitmap immediately recycled exactly once", lateBmp.recycled.get() == 1);

        // 2) 先交付后取消（未取走前）必须立即回收
        A11yWindowPolicy.ScreenshotDeliveryGate<FakeBitmap> cancelGate =
            new A11yWindowPolicy.ScreenshotDeliveryGate<>(FakeBitmap::recycle);
        FakeBitmap buffered = new FakeBitmap();
        ok("buffered delivery accepted before cancel", cancelGate.complete(buffered));
        cancelGate.cancel();
        ok("cancel recycles untaken buffered bitmap", buffered.recycled.get() == 1);

        // 2b) 等待期间被中断（InterruptedException）必须立即关闭闸门，迟到 Bitmap 立刻回收不泄漏
        A11yWindowPolicy.ScreenshotDeliveryGate<FakeBitmap> intrGate =
            new A11yWindowPolicy.ScreenshotDeliveryGate<>(FakeBitmap::recycle);
        Thread.currentThread().interrupt();
        boolean gotInterrupted = false;
        try {
            intrGate.awaitAndTake(5000L);
        } catch (InterruptedException expected) {
            gotInterrupted = true;
        } finally {
            Thread.interrupted(); // 清理中断位
        }
        ok("interrupted awaitAndTake throws InterruptedException", gotInterrupted);
        ok("gate is closed after InterruptedException", intrGate.isClosed());
        FakeBitmap lateAfterIntr = new FakeBitmap();
        ok("late delivery after interrupt rejected", !intrGate.complete(lateAfterIntr));
        ok("late bitmap after interrupt recycled exactly once", lateAfterIntr.recycled.get() == 1);

        // 3) 并发竞态压测：200 轮并发 complete vs awaitAndTake(0)，零泄漏且零重复回收
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 200; i++) {
                A11yWindowPolicy.ScreenshotDeliveryGate<FakeBitmap> g =
                    new A11yWindowPolicy.ScreenshotDeliveryGate<>(FakeBitmap::recycle);
                FakeBitmap b = new FakeBitmap();
                CountDownLatch go = new CountDownLatch(1);
                Future<Boolean> producer = pool.submit(() -> {
                    go.await();
                    return g.complete(b);
                });
                Future<A11yWindowPolicy.ScreenshotDeliveryGate.Outcome<FakeBitmap>> consumer = pool.submit(() -> {
                    go.await();
                    return g.awaitAndTake(0L);
                });
                go.countDown();
                producer.get(5, TimeUnit.SECONDS);
                A11yWindowPolicy.ScreenshotDeliveryGate.Outcome<FakeBitmap> res = consumer.get(5, TimeUnit.SECONDS);
                if (res.value() != null) {
                    ok("taken bitmap not yet recycled before caller finishes", b.recycled.get() == 0);
                    res.value().recycle();
                }
                ok("every allocated bitmap recycled exactly once (iter=" + i + ")", b.recycled.get() == 1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void testScreenshotCacheStoreAndConcurrency() throws Exception {
        Path tmp = Files.createTempDirectory("a11y-screen-store-test-");
        try {
            Path outside = Files.createDirectory(tmp.resolve("outside"));
            Path victim = Files.write(outside.resolve("victim.txt"), "keep-me".getBytes(StandardCharsets.UTF_8));

            // 1) 拒绝软链父目录与软链目标目录
            Path symBase = Files.createSymbolicLink(tmp.resolve("sym-base"), outside);
            boolean threw = false;
            try {
                A11yWindowPolicy.ScreenCacheStore.saveAndRotate(symBase, "a11y-screens", new byte[] { 1, 2, 3 }, 5);
            } catch (IOException expected) {
                threw = true;
            }
            ok("symlink baseDir rejected", threw);

            Path realBase = Files.createDirectory(tmp.resolve("cache"));
            Files.createSymbolicLink(realBase.resolve("a11y-screens"), outside);
            threw = false;
            try {
                A11yWindowPolicy.ScreenCacheStore.saveAndRotate(realBase, "a11y-screens", new byte[] { 1, 2, 3 }, 5);
            } catch (IOException expected) {
                threw = true;
            }
            ok("symlink targetDir rejected", threw);
            ok("outside victim untouched", Files.exists(victim));
            Files.delete(realBase.resolve("a11y-screens"));

            // 1b) 祖先目录含系统软链（模拟 Android /data/user/0 -> /data/data 下的 getCacheDir）必须正常工作，同时继续拒绝子目录软链
            Path realParent = Files.createDirectory(tmp.resolve("real-data"));
            Path pkgCache = Files.createDirectories(realParent.resolve("pkg").resolve("cache"));
            Path symUser0 = Files.createSymbolicLink(tmp.resolve("user-0"), realParent);
            Path androidStyleBase = symUser0.resolve("pkg").resolve("cache");
            Path savedViaAlias = A11yWindowPolicy.ScreenCacheStore.saveAndRotate(
                androidStyleBase, "a11y-screens", new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9 }, 5);
            ok("ancestor-symlink baseDir (/data/user/0 style) succeeds",
                Files.isRegularFile(savedViaAlias, LinkOption.NOFOLLOW_LINKS)
                    && savedViaAlias.getParent().equals(pkgCache.toRealPath().resolve("a11y-screens")));

            // 2) 混入无关文件、子目录与伪装同名的软链：轮转清理严禁误删
            Path screensDir = Files.createDirectory(realBase.resolve("a11y-screens"));
            Path unrelatedTxt = Files.write(screensDir.resolve("notes.txt"), "user-note".getBytes(StandardCharsets.UTF_8));
            Path unrelatedJpg = Files.write(screensDir.resolve("photo.jpg"), "not-ours".getBytes(StandardCharsets.UTF_8));
            Path subDir = Files.createDirectory(screensDir.resolve("a11y-screen-1700000000000-11111111.jpg"));
            Path symDisguised = Files.createSymbolicLink(
                screensDir.resolve("a11y-screen-1700000000001-22222222.jpg"), victim);
            // 放入一个旧的本功能普通截图，确认会被轮转删除
            Path oldOwn = Files.write(screensDir.resolve("a11y-screen-1700000000002-33333333.jpg"),
                "old-own".getBytes(StandardCharsets.UTF_8));
            Files.setLastModifiedTime(oldOwn, FileTime.fromMillis(1700000000002L));

            byte[] sampleJpg = new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9 };
            for (int i = 0; i < 8; i++) {
                Path saved = A11yWindowPolicy.ScreenCacheStore.saveAndRotate(realBase, "a11y-screens", sampleJpg, 5);
                ok("saved file matches own naming",
                    A11yWindowPolicy.ScreenCacheStore.OWN_SCREEN_FILE.matcher(saved.getFileName().toString()).matches());
                ok("saved file is regular non-symlink",
                    Files.isRegularFile(saved, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(saved));
            }
            ok("old own screenshot rotated out", !Files.exists(oldOwn, LinkOption.NOFOLLOW_LINKS));
            ok("unrelated notes.txt preserved", Files.exists(unrelatedTxt, LinkOption.NOFOLLOW_LINKS));
            ok("unrelated photo.jpg preserved", Files.exists(unrelatedJpg, LinkOption.NOFOLLOW_LINKS));
            ok("disguised subdir preserved", Files.isDirectory(subDir, LinkOption.NOFOLLOW_LINKS));
            ok("disguised symlink preserved and target intact",
                Files.isSymbolicLink(symDisguised) && Files.exists(victim));

            long ownedRegularCount = 0;
            try (var ds = Files.newDirectoryStream(screensDir)) {
                for (Path p : ds) {
                    if (A11yWindowPolicy.ScreenCacheStore.OWN_SCREEN_FILE.matcher(p.getFileName().toString()).matches()
                        && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isSymbolicLink(p)) {
                        ownedRegularCount++;
                    }
                }
            }
            ok("owned regular screenshots capped at maxKeep=5 (got " + ownedRegularCount + ")", ownedRegularCount == 5);

            // 3) 多线程读写与轮转清理并发压力测试
            ExecutorService pool = Executors.newFixedThreadPool(8);
            CopyOnWriteArrayList<Path> produced = new CopyOnWriteArrayList<>();
            List<Future<?>> futs = new ArrayList<>();
            try {
                for (int t = 0; t < 4; t++) {
                    final int tid = t;
                    futs.add(pool.submit(() -> {
                        for (int k = 0; k < 15; k++) {
                            byte[] payload = ("JPEG-" + tid + "-" + k).getBytes(StandardCharsets.UTF_8);
                            try {
                                Path p = A11yWindowPolicy.ScreenCacheStore.saveAndRotate(realBase, "a11y-screens", payload, 6);
                                produced.add(p);
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                        }
                    }));
                }
                for (int r = 0; r < 4; r++) {
                    futs.add(pool.submit(() -> {
                        for (int k = 0; k < 40; k++) {
                            if (!produced.isEmpty()) {
                                Path p = produced.get(Math.max(0, produced.size() - 1));
                                try {
                                    byte[] data = Files.readAllBytes(p);
                                    String s = new String(data, StandardCharsets.UTF_8);
                                    if (!s.startsWith("JPEG-")) {
                                        throw new AssertionError("corrupted screenshot content: " + s);
                                    }
                                } catch (IOException ignored) {
                                    // 已被后续并发轮转删除属正常，绝不允许读到半截损坏文件
                                }
                            }
                            Thread.yield();
                        }
                    }));
                }
                for (Future<?> f : futs) f.get(15, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            long finalOwned = 0;
            try (var ds = Files.newDirectoryStream(screensDir)) {
                for (Path p : ds) {
                    if (A11yWindowPolicy.ScreenCacheStore.OWN_SCREEN_FILE.matcher(p.getFileName().toString()).matches()
                        && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isSymbolicLink(p)) {
                        finalOwned++;
                    }
                }
            }
            ok("concurrent writes+rotation capped at 6 (got " + finalOwned + ")", finalOwned == 6);
            ok("unrelated files survive concurrent rotation",
                Files.exists(unrelatedTxt) && Files.exists(unrelatedJpg) && Files.isSymbolicLink(symDisguised));
        } finally {
            try (var s = Files.walk(tmp)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }

    public static void main(String[] args) throws Exception {
        testUnknownIdentityAndSystemUiSubdivision();
        testContinuationPasswordAndRevocation();
        testScreenshotDeliveryGate();
        testScreenshotCacheStoreAndConcurrency();
        System.out.println("A11yWindowPolicyAndScreenshotTest OK (" + checks + " checks)");
    }
}
