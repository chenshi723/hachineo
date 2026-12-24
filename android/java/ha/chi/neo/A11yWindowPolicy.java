package ha.chi.neo;

import android.view.accessibility.AccessibilityWindowInfo;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 无障碍窗口身份与安全决策单一真源、截图异步交付闸门与专属缓存轮转存储。
 * 读屏、动作、WebView 延迟重试与截图前后双检均复用同一保守策略：
 * - 无法确认窗口身份、窗口列表获取失败或节点刷新失败一律 fail-closed 拒绝；
 * - 保留 com.android.systemui 保护规则，仅豁免确认为常驻非活动薄边缘系统装饰栏（状态栏/导航栏），
 *   任何活动、聚焦、含密码节点、缺几何边界或遮挡主窗中心的 SystemUI 窗口一律拦截。
 */
final class A11yWindowPolicy {
    static final String SYSTEM_UI_PKG = "com.android.systemui";
    private static final float CHROME_MAX_EDGE_RATIO = 0.08f;
    private static final int CHROME_MIN_EDGE_PX = 160;
    private static final int CHROME_EDGE_SLOP_PX = 32;
    private static final double CHROME_MAX_OVERLAP_RATIO = 0.08d;

    private A11yWindowPolicy() {}

    record Bounds(int left, int top, int right, int bottom) {
        int width() { return Math.max(0, right - left); }
        int height() { return Math.max(0, bottom - top); }
        boolean isEmpty() { return width() <= 0 || height() <= 0; }
        long area() { return (long) width() * (long) height(); }
        int centerX() { return left + width() / 2; }
        int centerY() { return top + height() / 2; }

        boolean containsPoint(int x, int y) {
            return !isEmpty() && x >= left && x < right && y >= top && y < bottom;
        }

        long intersectionArea(Bounds other) {
            if (other == null || isEmpty() || other.isEmpty()) return 0L;
            int il = Math.max(left, other.left);
            int it = Math.max(top, other.top);
            int ir = Math.min(right, other.right);
            int ib = Math.min(bottom, other.bottom);
            if (ir <= il || ib <= it) return 0L;
            return (long) (ir - il) * (long) (ib - it);
        }
    }

    record WindowEntry(
        String packageName,
        int type,
        boolean active,
        boolean focused,
        boolean accessibilityFocused,
        Bounds bounds,
        boolean rootAvailable,
        boolean hasPasswordNode
    ) {}

    record ScreenSnapshot(
        boolean serviceConnected,
        String callerPkg,
        boolean activeRootAvailable,
        String activePackage,
        Bounds activeBounds,
        boolean activeHasPasswordNode,
        boolean windowsFetchFailed,
        List<WindowEntry> windows,
        long authEpoch
    ) {
        boolean anyPasswordNode() {
            if (activeHasPasswordNode) return true;
            if (windows == null) return false;
            for (WindowEntry w : windows) {
                if (w != null && w.hasPasswordNode()) return true;
            }
            return false;
        }

        String identityKey() {
            String act = normalizePkg(activePackage);
            Bounds display = computeDisplayBounds(activeBounds, windows);
            Set<String> visibleApps = new TreeSet<>();
            if (!act.isEmpty()) visibleApps.add(act);
            if (windows != null) {
                for (WindowEntry w : windows) {
                    if (w == null) continue;
                    String wp = normalizePkg(w.packageName());
                    if (wp.isEmpty()) continue;
                    if (SYSTEM_UI_PKG.equals(wp) && isBenignSystemUiChromeBar(w, activeBounds, display)) continue;
                    visibleApps.add(wp + "#" + w.type());
                }
            }
            return act + "|" + String.join(",", visibleApps);
        }
    }

    enum BlockKind {
        NONE,
        SERVICE_OFF,
        UNKNOWN_IDENTITY,
        PROTECTED_PACKAGE,
        PASSWORD_VISIBLE,
        AUTH_REVOKED,
        WINDOW_CHANGED,
        REFRESH_FAILED
    }

    record Decision(boolean allowed, BlockKind kind, String blockedPackage, String detail) {
        static Decision allow() { return new Decision(true, BlockKind.NONE, null, null); }
        static Decision deny(BlockKind kind, String pkg, String detail) {
            return new Decision(false, kind, pkg, detail);
        }
    }

    static String normalizePkg(CharSequence raw) {
        if (raw == null) return "";
        String s = raw.toString().trim();
        if (s.isEmpty() || "null".equals(s)) return "";
        return s;
    }

    static Bounds computeDisplayBounds(Bounds activeBounds, List<WindowEntry> windows) {
        int l = Integer.MAX_VALUE, t = Integer.MAX_VALUE, r = Integer.MIN_VALUE, b = Integer.MIN_VALUE;
        if (activeBounds != null && !activeBounds.isEmpty()) {
            l = Math.min(l, activeBounds.left());
            t = Math.min(t, activeBounds.top());
            r = Math.max(r, activeBounds.right());
            b = Math.max(b, activeBounds.bottom());
        }
        if (windows != null) {
            for (WindowEntry w : windows) {
                if (w == null || w.bounds() == null || w.bounds().isEmpty()) continue;
                l = Math.min(l, w.bounds().left());
                t = Math.min(t, w.bounds().top());
                r = Math.max(r, w.bounds().right());
                b = Math.max(b, w.bounds().bottom());
            }
        }
        return (l < r && t < b) ? new Bounds(l, t, r, b) : new Bounds(0, 0, 0, 0);
    }

    static boolean isBenignChromeBounds(Bounds win, Bounds activeBounds, Bounds displayBounds) {
        if (win == null || win.isEmpty()) return false;
        int dispW = Math.max(displayBounds == null ? 0 : displayBounds.width(),
            activeBounds == null ? 0 : activeBounds.width());
        int dispH = Math.max(displayBounds == null ? 0 : displayBounds.height(),
            activeBounds == null ? 0 : activeBounds.height());
        if (dispW <= 0 || dispH <= 0) return false;
        if (activeBounds != null && !activeBounds.isEmpty()) {
            if (win.containsPoint(activeBounds.centerX(), activeBounds.centerY())) return false;
            long activeArea = activeBounds.area();
            if (activeArea > 0L) {
                double ratio = (double) win.intersectionArea(activeBounds) / (double) activeArea;
                if (ratio > CHROME_MAX_OVERLAP_RATIO) return false;
            }
        }
        int maxH = Math.max(CHROME_MIN_EDGE_PX, Math.round(dispH * CHROME_MAX_EDGE_RATIO));
        int maxW = Math.max(CHROME_MIN_EDGE_PX, Math.round(dispW * CHROME_MAX_EDGE_RATIO));
        int dLeft = displayBounds != null && !displayBounds.isEmpty() ? displayBounds.left() : 0;
        int dTop = displayBounds != null && !displayBounds.isEmpty() ? displayBounds.top() : 0;
        int dRight = displayBounds != null && !displayBounds.isEmpty() ? displayBounds.right() : dispW;
        int dBottom = displayBounds != null && !displayBounds.isEmpty() ? displayBounds.bottom() : dispH;
        boolean horizontalEdge = win.height() <= maxH
            && (win.top() <= dTop + CHROME_EDGE_SLOP_PX || win.bottom() >= dBottom - CHROME_EDGE_SLOP_PX);
        boolean verticalEdge = win.width() <= maxW
            && (win.left() <= dLeft + CHROME_EDGE_SLOP_PX || win.right() >= dRight - CHROME_EDGE_SLOP_PX);
        return horizontalEdge || verticalEdge;
    }

    /** 保留 com.android.systemui 保护规则，仅豁免非活动、非聚焦、无密码节点且位于边缘薄条的常驻系统装饰栏。 */
    static boolean isBenignSystemUiChromeBar(WindowEntry w, Bounds activeBounds, Bounds displayBounds) {
        if (w == null) return false;
        if (!SYSTEM_UI_PKG.equals(normalizePkg(w.packageName()))) return false;
        if (w.type() != AccessibilityWindowInfo.TYPE_SYSTEM) return false;
        if (w.active() || w.focused() || w.accessibilityFocused()) return false;
        if (w.hasPasswordNode()) return false;
        return isBenignChromeBounds(w.bounds(), activeBounds, displayBounds);
    }

    static Decision evaluate(ScreenSnapshot snap, boolean rejectPassword) {
        if (snap == null || !snap.serviceConnected()) {
            return Decision.deny(BlockKind.SERVICE_OFF, null, "service_off");
        }
        if (!snap.activeRootAvailable()) {
            return Decision.deny(BlockKind.UNKNOWN_IDENTITY, null, "active_root_missing");
        }
        String activePkg = normalizePkg(snap.activePackage());
        if (activePkg.isEmpty()) {
            return Decision.deny(BlockKind.UNKNOWN_IDENTITY, null, "active_package_empty");
        }
        if (A11y.isProtectedHostOrAutomationPackage(activePkg, snap.callerPkg())) {
            return Decision.deny(BlockKind.PROTECTED_PACKAGE, activePkg, "active_protected");
        }
        if (snap.windowsFetchFailed()) {
            return Decision.deny(BlockKind.UNKNOWN_IDENTITY, null, "windows_fetch_failed");
        }
        Bounds displayBounds = computeDisplayBounds(snap.activeBounds(), snap.windows());
        if (snap.windows() != null) {
            for (WindowEntry w : snap.windows()) {
                if (w == null) continue;
                String wp = normalizePkg(w.packageName());
                if (wp.isEmpty()) {
                    boolean mustIdentify = w.active() || w.focused() || w.accessibilityFocused()
                        || w.type() == AccessibilityWindowInfo.TYPE_APPLICATION
                        || ((w.type() == AccessibilityWindowInfo.TYPE_SYSTEM
                            || w.type() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)
                            && !isBenignChromeBounds(w.bounds(), snap.activeBounds(), displayBounds));
                    if (mustIdentify) {
                        return Decision.deny(BlockKind.UNKNOWN_IDENTITY, null, "window_identity_missing");
                    }
                    continue;
                }
                if (SYSTEM_UI_PKG.equals(wp)) {
                    if (!isBenignSystemUiChromeBar(w, snap.activeBounds(), displayBounds)) {
                        return Decision.deny(BlockKind.PROTECTED_PACKAGE, SYSTEM_UI_PKG, "systemui_interactive_or_occluding");
                    }
                    continue;
                }
                if (A11y.isProtectedHostOrAutomationPackage(wp, snap.callerPkg())) {
                    return Decision.deny(BlockKind.PROTECTED_PACKAGE, wp, "window_protected");
                }
            }
        }
        if (rejectPassword && snap.anyPasswordNode()) {
            return Decision.deny(BlockKind.PASSWORD_VISIBLE, activePkg, "password_node_visible");
        }
        return Decision.allow();
    }

    /** 异步延迟重试（WebView）或异步截屏交付前二次复核：授权、刷新、安全策略与窗口快照身份缺一不可。 */
    static Decision evaluateContinuation(ScreenSnapshot before, ScreenSnapshot after,
                                         boolean refreshSucceeded, boolean rejectPassword,
                                         boolean stillAuthorized) {
        if (!stillAuthorized || before == null || after == null || after.authEpoch() != before.authEpoch()) {
            return Decision.deny(BlockKind.AUTH_REVOKED, null, "auth_revoked");
        }
        if (!refreshSucceeded) {
            return Decision.deny(BlockKind.REFRESH_FAILED, null, "refresh_failed");
        }
        Decision afterDec = evaluate(after, rejectPassword);
        if (!afterDec.allowed()) return afterDec;
        if (!before.identityKey().equals(after.identityKey())) {
            return Decision.deny(BlockKind.WINDOW_CHANGED, normalizePkg(after.activePackage()), "window_changed");
        }
        return Decision.allow();
    }

    static String formatBlockMessage(Decision d, String protectedPrefix) {
        if (d == null || d.allowed()) return "";
        return switch (d.kind()) {
            case SERVICE_OFF -> A11yProtect.notEnabledMessage(EngineMeta.currentAppLabel());
            case PROTECTED_PACKAGE -> protectedPrefix + (d.blockedPackage() == null ? "" : d.blockedPackage());
            case PASSWORD_VISIBLE -> Tr.t("当前界面包含密码输入框，为保护隐私已拒绝截屏");
            case AUTH_REVOKED -> Tr.t("授权已撤销或无障碍服务已断开，已取消本次操作");
            case WINDOW_CHANGED -> Tr.t("操作期间界面发生切换，为保护隐私已取消本次结果");
            case REFRESH_FAILED -> Tr.t("界面已变化或刷新失败，已拒绝读取旧窗口内容");
            default -> Tr.t("拿不到当前界面（锁屏、或者是不让读的安全界面）");
        };
    }

    /**
     * 异步截屏结果接收器：严格保证所有权唯一，超时/取消后迟到的结果立即调用 disposer 回收，绝不泄漏。
     */
    static final class ScreenshotDeliveryGate<T> {
        record Outcome<T>(T value, String error, boolean timedOut) {}

        private enum State { PENDING, DELIVERED, CLOSED }

        private final Consumer<T> disposer;
        private final CountDownLatch latch = new CountDownLatch(1);
        private State state = State.PENDING;
        private T payload;
        private String error;

        ScreenshotDeliveryGate(Consumer<T> disposer) {
            this.disposer = disposer != null ? disposer : (v -> {});
        }

        synchronized boolean isClosed() {
            return state == State.CLOSED;
        }

        boolean complete(T value) {
            boolean disposeNow = false;
            synchronized (this) {
                if (state == State.PENDING) {
                    payload = value;
                    state = State.DELIVERED;
                    latch.countDown();
                    return true;
                }
                disposeNow = (value != null);
            }
            if (disposeNow) disposer.accept(value);
            return false;
        }

        void fail(String errMsg) {
            synchronized (this) {
                if (state == State.PENDING) {
                    error = errMsg;
                    state = State.DELIVERED;
                    latch.countDown();
                }
            }
        }

        void cancel() {
            T leftover = null;
            synchronized (this) {
                leftover = payload;
                payload = null;
                state = State.CLOSED;
                latch.countDown();
            }
            if (leftover != null) disposer.accept(leftover);
        }

        Outcome<T> awaitAndTake(long timeoutMs) throws InterruptedException {
            boolean done;
            try {
                done = latch.await(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                cancel();
                throw ie;
            }
            synchronized (this) {
                if (done && state == State.DELIVERED) {
                    T taken = payload;
                    String err = error;
                    payload = null;
                    state = State.CLOSED;
                    return new Outcome<>(taken, err, false);
                }
                T leftover = payload;
                payload = null;
                state = State.CLOSED;
                if (leftover != null) {
                    // 极窄竞态：超时返回瞬间恰好完成交付，立刻回收避免泄露
                    disposer.accept(leftover);
                }
                return new Outcome<>(null, "timeout", true);
            }
        }
    }

    /**
     * 截屏专属缓存目录存储与安全轮转：
     * - 校验父目录与目标目录均非软链且为真实目录；
     * - 独占创建临时文件后无覆盖原子落盘；
     * - 轮转清理严格限定仅删除本功能命名（a11y-screen-*.jpg）且 NOFOLLOW 确认为普通文件的截图。
     */
    static final class ScreenCacheStore {
        static final String DEFAULT_SUBDIR = "a11y-screens";
        static final Pattern OWN_SCREEN_FILE = Pattern.compile("^a11y-screen-(\\d{13,19})-([0-9a-f]{8,16})\\.jpg$");
        private static final Object STORE_LOCK = new Object();
        private static final SecureRandom RNG = new SecureRandom();
        private static final AtomicLong SEQ = new AtomicLong(1L);

        private ScreenCacheStore() {}

        static Path saveAndRotate(Path trustedBaseDir, String subDirName, byte[] jpgBytes, int maxKeep) throws IOException {
            if (trustedBaseDir == null) throw new IOException("missing trusted cache base dir");
            if (jpgBytes == null || jpgBytes.length == 0) throw new IOException("empty screenshot bytes");
            int keep = Math.max(1, maxKeep);
            synchronized (STORE_LOCK) {
                Path realBase = resolveTrustedBaseLocked(trustedBaseDir);
                Path targetDir = ensureTrustedDirLocked(realBase, subDirName);
                long ts = System.currentTimeMillis();
                String suffix = Long.toHexString((RNG.nextLong() & 0xffffffffL) ^ SEQ.incrementAndGet());
                while (suffix.length() < 8) suffix = "0" + suffix;
                String finalName = "a11y-screen-" + ts + "-" + suffix + ".jpg";
                String tmpName = ".a11y-tmp-" + ts + "-" + suffix + ".part";
                Path tmpPath = targetDir.resolve(tmpName);
                Path finalPath = targetDir.resolve(finalName);
                try {
                    try (OutputStream os = Files.newOutputStream(
                        tmpPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        os.write(jpgBytes);
                        os.flush();
                    }
                    verifyRealDir(targetDir, realBase, subDirName);
                    try {
                        Files.move(tmpPath, finalPath, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(tmpPath, finalPath);
                    }
                } catch (Throwable t) {
                    try { Files.deleteIfExists(tmpPath); } catch (IOException ignored) { /* 清理失败保留主异常 */ }
                    if (t instanceof IOException io) throw io;
                    throw new IOException("screenshot save failed", t);
                }
                rotateOwnedFilesLocked(targetDir, finalPath, keep);
                return finalPath;
            }
        }

        private static Path resolveTrustedBaseLocked(Path baseDir) throws IOException {
            if (!Files.exists(baseDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("trusted base dir does not exist");
            }
            if (Files.isSymbolicLink(baseDir)) {
                throw new IOException("trusted base dir must not be symlink");
            }
            BasicFileAttributes baseAttr = Files.readAttributes(baseDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!baseAttr.isDirectory()) {
                throw new IOException("trusted base dir is not a directory");
            }
            // 允许系统级祖先软链（如 Android 的 /data/user/0 -> /data/data），规整后在真实目录上严格防子目录软链逃逸
            return baseDir.toRealPath();
        }

        private static Path ensureTrustedDirLocked(Path realBase, String subDirName) throws IOException {
            if (subDirName == null || subDirName.isEmpty() || subDirName.contains("/") || subDirName.contains("..")) {
                throw new IOException("invalid screenshot subdir");
            }
            Path target = realBase.resolve(subDirName);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(target)) {
                    throw new IOException("screenshot cache dir is a symlink");
                }
                BasicFileAttributes attr = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attr.isDirectory()) {
                    throw new IOException("screenshot cache path is not a directory");
                }
            } else {
                Files.createDirectory(target);
            }
            verifyRealDir(target, realBase, subDirName);
            return target;
        }

        private static void verifyRealDir(Path target, Path realBase, String subDirName) throws IOException {
            if (Files.isSymbolicLink(target)) throw new IOException("screenshot cache dir became symlink");
            Path expected = realBase.toRealPath().resolve(subDirName);
            Path actualNoFollow = target.toRealPath(LinkOption.NOFOLLOW_LINKS);
            Path actualFollow = target.toRealPath();
            if (!actualNoFollow.equals(expected) || !actualFollow.equals(expected)) {
                throw new IOException("screenshot cache dir realpath mismatch");
            }
        }

        private record OwnedFile(Path path, long mtimeMs, String name) {}

        private static void rotateOwnedFilesLocked(Path targetDir, Path keepPath, int maxKeep) throws IOException {
            List<OwnedFile> owned = new ArrayList<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(targetDir)) {
                for (Path entry : ds) {
                    String name = entry.getFileName().toString();
                    if (!OWN_SCREEN_FILE.matcher(name).matches()) continue;
                    BasicFileAttributes attr;
                    try {
                        attr = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    } catch (IOException ignored) {
                        continue;
                    }
                    if (!attr.isRegularFile() || attr.isSymbolicLink() || attr.isDirectory()) continue;
                    owned.add(new OwnedFile(entry, attr.lastModifiedTime().toMillis(), name));
                }
            }
            if (owned.size() <= maxKeep) return;
            owned.sort(Comparator.comparingLong(OwnedFile::mtimeMs).thenComparing(OwnedFile::name));
            int toDelete = owned.size() - maxKeep;
            for (OwnedFile item : owned) {
                if (toDelete <= 0) break;
                if (item.path().equals(keepPath)) continue;
                try {
                    BasicFileAttributes attr = Files.readAttributes(item.path(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attr.isRegularFile() && !attr.isSymbolicLink() && !attr.isDirectory()) {
                        Files.deleteIfExists(item.path());
                        toDelete--;
                    }
                } catch (IOException ignored) {
                    /* 单个旧文件删除失败不中断其余安全轮转 */
                }
            }
        }
    }
}
