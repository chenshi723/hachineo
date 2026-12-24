package ha.chi.neo;

import android.graphics.Rect;
import android.os.Build;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.json.JSONObject;

/**
 * A11y 屏幕树遍历、节点编号缓存与窗口包名收集协作者。
 * 独占节点缓存锁 LOCK：每次读屏替换缓存并回收旧节点引用，动作前用签名校验防列表复用误点。
 */
final class A11yTreeHelper {
    private static final Object LOCK = new Object();
    private static final List<AccessibilityNodeInfo> nodes = new ArrayList<>();
    // 每个编号读屏那一刻长什么样（类名 + 文字 + 描述 + 资源名）。列表回收时同一个节点对象会换上别的内容，
    // refresh() 照样成功、编号照样有效，但已经不是模型看到的那个元素了：动作前比一下，对不上就不动手
    private static final List<String> sigs = new ArrayList<>();

    private A11yTreeHelper() {}

    static void clearNodes() {
        synchronized (LOCK) {
            clearNodesLocked();
        }
    }

    private static void clearNodesLocked() {
        recycleListExcept(nodes, null);
        nodes.clear();
        sigs.clear();
    }

    static void recycleListExcept(List<AccessibilityNodeInfo> list, AccessibilityNodeInfo keep) {
        for (int i = 0; i < list.size(); i++) {
            AccessibilityNodeInfo item = list.get(i);
            if (item != keep) A11y.safeRecycle(item);
        }
    }

    static boolean containsRef(List<AccessibilityNodeInfo> list, AccessibilityNodeInfo target) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == target) return true;
        }
        return false;
    }

    static List<String> visiblePackages(A11y s) {
        List<String> pkgs = new ArrayList<>();
        if (s == null) return pkgs;
        AccessibilityNodeInfo active = null;
        try {
            active = s.getRootInActiveWindow();
            if (active != null && active.getPackageName() != null) {
                String p = String.valueOf(active.getPackageName()).trim();
                if (!p.isEmpty()) pkgs.add(p);
            }
        } catch (Throwable ignored) {
            /* 无法取活动窗口时继续从窗口列表收集 */
        } finally {
            A11y.safeRecycle(active);
        }
        try {
            List<AccessibilityWindowInfo> wins = s.getWindows();
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    if (w == null) continue;
                    AccessibilityNodeInfo wr = null;
                    try {
                        wr = w.getRoot();
                        if (wr != null && wr.getPackageName() != null) {
                            String p = String.valueOf(wr.getPackageName()).trim();
                            if (!p.isEmpty() && !pkgs.contains(p)) pkgs.add(p);
                        }
                    } catch (Throwable ignored) {
                        /* 单窗口读根失败忽略，其余窗口照常检查 */
                    } finally {
                        A11y.safeRecycle(wr);
                        A11y.safeRecycle(w);
                    }
                }
            }
        } catch (Throwable ignored) {
            /* 无窗口列表权限或服务已断开 */
        }
        return pkgs;
    }

    private static final String READ_PROTECTED_PREFIX =
        Tr.t("当前界面属于支付、网银、动态口令、密码管理或系统授权受保护应用，已拒绝读取：");
    private static final int PASSWORD_SCAN_MAX_NODES = 4000;

    static A11yWindowPolicy.ScreenSnapshot captureSnapshot(A11y s, boolean scanPasswords) {
        if (s == null) {
            return new A11yWindowPolicy.ScreenSnapshot(
                false, null, false, "", null, false, false, List.of(), DeviceTools.revocationEpoch());
        }
        AccessibilityNodeInfo active = null;
        try {
            active = s.getRootInActiveWindow();
            return captureSnapshotWithRoot(s, active, scanPasswords);
        } catch (Throwable ignored) {
            return new A11yWindowPolicy.ScreenSnapshot(
                true, A11y.selfPackageName(s), false, "", null, scanPasswords, true, List.of(),
                DeviceTools.revocationEpoch());
        } finally {
            A11y.safeRecycle(active);
        }
    }

    static A11yWindowPolicy.ScreenSnapshot captureSnapshotWithRoot(
            A11y s, AccessibilityNodeInfo activeRoot, boolean scanPasswords) {
        long epoch = DeviceTools.revocationEpoch();
        if (s == null) {
            return new A11yWindowPolicy.ScreenSnapshot(
                false, null, false, "", null, false, false, List.of(), epoch);
        }
        String callerPkg = A11y.selfPackageName(s);
        boolean activeAvailable = activeRoot != null;
        String activePkg = "";
        A11yWindowPolicy.Bounds activeBounds = null;
        boolean activeHasPw = false;
        if (activeAvailable) {
            try {
                activePkg = A11yWindowPolicy.normalizePkg(activeRoot.getPackageName());
                Rect rb = new Rect();
                activeRoot.getBoundsInScreen(rb);
                activeBounds = new A11yWindowPolicy.Bounds(rb.left, rb.top, rb.right, rb.bottom);
                if (scanPasswords) activeHasPw = containsVisiblePasswordNode(activeRoot);
            } catch (Throwable ignored) {
                activePkg = "";
                activeHasPw = scanPasswords;
            }
        }
        boolean windowsFetchFailed = false;
        List<A11yWindowPolicy.WindowEntry> entries = new ArrayList<>();
        try {
            List<AccessibilityWindowInfo> wins = s.getWindows();
            if (wins == null) {
                windowsFetchFailed = true;
            } else {
                for (AccessibilityWindowInfo w : wins) {
                    if (w == null) continue;
                    AccessibilityNodeInfo wr = null;
                    try {
                        int type = w.getType();
                        boolean isActive = w.isActive();
                        boolean isFocused = w.isFocused();
                        boolean isA11yFocused = w.isAccessibilityFocused();
                        Rect wb = new Rect();
                        w.getBoundsInScreen(wb);
                        A11yWindowPolicy.Bounds wBounds = new A11yWindowPolicy.Bounds(wb.left, wb.top, wb.right, wb.bottom);
                        wr = w.getRoot();
                        String wPkg = wr != null ? A11yWindowPolicy.normalizePkg(wr.getPackageName()) : "";
                        boolean wHasPw = scanPasswords && wr != null && containsVisiblePasswordNode(wr);
                        entries.add(new A11yWindowPolicy.WindowEntry(
                            wPkg, type, isActive, isFocused, isA11yFocused, wBounds, wr != null, wHasPw));
                    } catch (Throwable ignored) {
                        // 单窗口检查异常按 fail-closed 记为未知活动窗口，禁止静默放行
                        entries.add(new A11yWindowPolicy.WindowEntry(
                            "", AccessibilityWindowInfo.TYPE_APPLICATION, true, true, false, null, false, scanPasswords));
                    } finally {
                        A11y.safeRecycle(wr);
                        A11y.safeRecycle(w);
                    }
                }
            }
        } catch (Throwable ignored) {
            windowsFetchFailed = true;
        }
        return new A11yWindowPolicy.ScreenSnapshot(
            true, callerPkg, activeAvailable, activePkg, activeBounds, activeHasPw,
            windowsFetchFailed, entries, epoch);
    }

    static boolean containsVisiblePasswordNode(AccessibilityNodeInfo root) {
        if (root == null) return false;
        Deque<AccessibilityNodeInfo> stack = new ArrayDeque<>();
        stack.push(root);
        int visited = 0;
        try {
            while (!stack.isEmpty()) {
                AccessibilityNodeInfo cur = stack.pop();
                try {
                    if (++visited > PASSWORD_SCAN_MAX_NODES) return true;
                    if (!cur.isVisibleToUser()) continue;
                    if (cur.isPassword()) return true;
                    int count = cur.getChildCount();
                    for (int i = count - 1; i >= 0; i--) {
                        AccessibilityNodeInfo child = cur.getChild(i);
                        if (child != null) stack.push(child);
                    }
                } finally {
                    if (cur != root) A11y.safeRecycle(cur);
                }
            }
            return false;
        } catch (Throwable ignored) {
            // 密码节点检查异常一律 fail-closed，避免截屏漏检敏感密码框
            return true;
        } finally {
            while (!stack.isEmpty()) {
                AccessibilityNodeInfo rem = stack.pop();
                if (rem != root) A11y.safeRecycle(rem);
            }
        }
    }

    static JSONObject read(A11y s, boolean all) throws Exception {
        if (s == null) return A11yActionsHelper.fail(A11yProtect.notEnabledMessage(EngineMeta.currentAppLabel()));
        A11y.touch();
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) {
            clearNodes();
            return A11yActionsHelper.fail(Tr.t("拿不到当前界面（锁屏、或者是不让读的安全界面）"));
        }
        List<AccessibilityNodeInfo> localNodes = new ArrayList<>();
        List<String> localSigs = new ArrayList<>();
        boolean transferred = false;
        try {
            A11yWindowPolicy.ScreenSnapshot preSnap = captureSnapshotWithRoot(s, root, false);
            A11yWindowPolicy.Decision preDec = A11yWindowPolicy.evaluate(preSnap, false);
            if (!preDec.allowed()) {
                clearNodes();
                return A11yActionsHelper.fail(A11yWindowPolicy.formatBlockMessage(preDec, READ_PROTECTED_PREFIX));
            }
            JSONObject r = new JSONObject().put("ok", true);
            r.put("package", preSnap.activePackage());
            fillActiveWindowTitle(s, r);
            StringBuilder out = new StringBuilder();
            walk(root, 0, all, out, localNodes, localSigs);
            // 网页（WebView / 浏览器）在无障碍刚打开时还没生成内容树，只露出一个空壳：等一下再按同一保守策略复核重读
            if (localNodes.size() <= 2 && out.indexOf("WebView") >= 0) {
                Thread.sleep(800);
                boolean refreshed = false;
                try { refreshed = root.refresh(); } catch (Throwable ignored) { refreshed = false; }
                A11yWindowPolicy.ScreenSnapshot postSnap = captureSnapshot(s, false);
                String rootPkgAfter = "";
                if (refreshed) {
                    try { rootPkgAfter = A11yWindowPolicy.normalizePkg(root.getPackageName()); }
                    catch (Throwable ignored) { rootPkgAfter = ""; }
                }
                boolean refreshValid = refreshed
                    && !rootPkgAfter.isEmpty()
                    && rootPkgAfter.equals(postSnap.activePackage());
                boolean stillAuth = (A11y.self == s)
                    && (postSnap.authEpoch() == preSnap.authEpoch())
                    && (DeviceTools.revocationEpoch() == preSnap.authEpoch());
                A11yWindowPolicy.Decision contDec = A11yWindowPolicy.evaluateContinuation(
                    preSnap, postSnap, refreshValid, false, stillAuth);
                if (!contDec.allowed()) {
                    clearNodes();
                    return A11yActionsHelper.fail(A11yWindowPolicy.formatBlockMessage(contDec, READ_PROTECTED_PREFIX));
                }
                out.setLength(0);
                recycleListExcept(localNodes, root);
                localNodes.clear();
                localSigs.clear();
                walk(root, 0, all, out, localNodes, localSigs);
            }
            // 在交出节点所有权并释放 LOCK 前读取 root 边界，防止并发 clearNodes() 提前回收 root 触发异常
            Rect sc = new Rect();
            root.getBoundsInScreen(sc);
            int count;
            synchronized (LOCK) {
                clearNodesLocked();
                nodes.addAll(localNodes);
                sigs.addAll(localSigs);
                transferred = true;
                count = nodes.size();
            }
            r.put("screen", sc.width() + "x" + sc.height());
            r.put("count", count);
            String txt = out.toString();
            if (txt.length() > 60000) txt = txt.substring(0, 60000) + "\n…(" + Tr.t("太长，截断了") + ")";
            return r.put("tree", txt);
        } finally {
            if (!transferred) recycleListExcept(localNodes, root);
            if (!transferred || !containsRef(localNodes, root)) A11y.safeRecycle(root);
        }
    }

    private static void fillActiveWindowTitle(A11y s, JSONObject r) {
        try {
            List<AccessibilityWindowInfo> wins = s.getWindows();
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    if (w == null) continue;
                    try {
                        if (!r.has("window") && w.isActive()) {
                            CharSequence title = w.getTitle();
                            if (title != null) r.put("window", title.toString());
                        }
                    } finally {
                        A11y.safeRecycle(w);
                    }
                }
            }
        } catch (Throwable ignored) {
            /* 读窗口标题失败不影响主树返回 */
        }
    }

    private static void walk(AccessibilityNodeInfo n, int depth, boolean all, StringBuilder out,
                             List<AccessibilityNodeInfo> localNodes, List<String> localSigs) {
        if (n == null || localNodes.size() >= 800) return;
        if (!n.isVisibleToUser()) return;
        CharSequence text = n.getText(), desc = n.getContentDescription();
        // 密码框的内容不交给模型：有的应用 getText 给的是明文，不是圆点，也有把明文放进描述的，两样都不读
        // （框本身照样列出，标 password，还能填）
        boolean pw = n.isPassword();
        if (pw) { text = null; desc = null; }
        boolean click = n.isClickable() || n.isLongClickable(), edit = n.isEditable(), scroll = n.isScrollable();
        boolean useful = all || pw || click || edit || scroll || n.isCheckable()
            || (text != null && text.length() > 0) || (desc != null && desc.length() > 0);
        int nextDepth = depth;
        if (useful) {
            int id = localNodes.size();
            localNodes.add(n);
            localSigs.add(sig(n));
            Rect b = new Rect();
            n.getBoundsInScreen(b);
            for (int i = Math.min(depth, 12); i > 0; i--) out.append("  ");
            out.append('[').append(id).append("] ");
            String cls = String.valueOf(n.getClassName());
            out.append(cls.substring(cls.lastIndexOf('.') + 1));
            if (text != null && text.length() > 0) out.append(" \"").append(clip(text)).append('"');
            if (desc != null && desc.length() > 0 && !String.valueOf(desc).equals(String.valueOf(text))) {
                out.append(" (").append(clip(desc)).append(')');
            }
            String rid = n.getViewIdResourceName();
            if (rid != null) out.append(" #").append(rid.substring(rid.indexOf('/') + 1));
            out.append(" @").append(b.centerX()).append(',').append(b.centerY());
            if (click) out.append(" click");
            if (edit) out.append(" edit");
            if (pw) out.append(" password");
            if (scroll) out.append(" scroll");
            if (n.isCheckable()) out.append(n.isChecked() ? " checked" : " unchecked");
            if (n.isFocused()) out.append(" focused");
            if (n.isSelected()) out.append(" selected");
            if (!n.isEnabled()) out.append(" disabled");
            out.append('\n');
            nextDepth = depth + 1;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo child = n.getChild(i);
            if (child == null) continue;
            int beforeCount = localNodes.size();
            try {
                walk(child, nextDepth, all, out, localNodes, localSigs);
            } finally {
                if (localNodes.size() == beforeCount || localNodes.get(beforeCount) != child) {
                    A11y.safeRecycle(child);
                }
            }
        }
    }

    /** 编号的指纹：模型从屏幕树里认这个元素靠的那几样。输入框的文字会随输入变，不算；密码框的内容本来就不读 */
    private static String sig(AccessibilityNodeInfo n) {
        boolean pw = n.isPassword();
        CharSequence t = pw || n.isEditable() ? null : n.getText();
        CharSequence d = pw ? null : n.getContentDescription();
        return n.getClassName() + "\u0001" + t + "\u0001" + d + "\u0001" + n.getViewIdResourceName();
    }

    private static String clip(CharSequence c) {
        // 控制字符（应用里偶尔混着 \u0000、方向控制符之类）不交给模型，换成空格
        String s = c.toString().replaceAll("[\\p{Cc}\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]", " ");
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }

    static AccessibilityNodeInfo node(int id, String[] missOut) {
        synchronized (LOCK) {
            if (missOut != null && missOut.length > 0) {
                missOut[0] = Tr.t("找不到这个编号的元素：界面变了，先重新 screen_read");
            }
            if (id < 0 || id >= nodes.size()) return null;
            AccessibilityNodeInfo n = nodes.get(id);
            if (!n.refresh()) return null;
            if (!sig(n).equals(sigs.get(id))) {
                if (missOut != null && missOut.length > 0) {
                    missOut[0] = Tr.t("这个编号上的元素已经换了内容（列表滚动或刷新过），没有动手：按新屏幕重新选");
                }
                return null;
            }
            return Build.VERSION.SDK_INT < 33 ? AccessibilityNodeInfo.obtain(n) : n;
        }
    }
}
