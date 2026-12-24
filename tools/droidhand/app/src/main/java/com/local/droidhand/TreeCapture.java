package com.local.droidhand;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 统一无障碍窗口树采集与快照提交（R-139）：
 * - 合流 {@code collectCompactSnapshot} 与 {@code dumpTree} 的收窗、安全拦截、空窗口处理、
 *   跨窗口上限遍历与版本提交路径，消除重复采集实现；
 * - 严格区分 {@code needActions=true}（动作/观察/SoM）与 {@code needActions=!textOnly}（读树）；
 * - 是服务侧唯一调用 {@link SnapshotCache#update} 的写点：单次采集精确提交一个快照版本；
 * - 所有活 {@link AccessibilityNodeInfo} 节点寿命严格限定在单次采集的 {@code try/finally} 内，
 *   {@link CapturedTree} 与 {@link CaptureResult} 仅携带纯数据描述符。
 */
final class TreeCapture {

    @FunctionalInterface
    interface WindowSource {
        WindowCollector.Snapshot collect(int display, boolean raw, String packageFilter);
    }

    @FunctionalInterface
    interface NodeWalker {
        void walk(AccessibilityNodeInfo root, int windowId, String packageName, Rect bounds,
                  List<TreeWalker.CompactNode> out, int limit, int depth, Set<String> seen,
                  boolean raw, boolean needActions, TraversalGuard guard);
    }

    @FunctionalInterface
    interface ActivityResolver {
        String resolve(String topPackage);
    }

    @FunctionalInterface
    interface ScreenSizeProvider {
        JSONArray screenSizeJson(int display);
    }

    @FunctionalInterface
    interface ImportantViewsController {
        void setImportant(boolean push);
    }

    @FunctionalInterface
    interface WorkerRunner {
        <T> T run(WorkerTask<T> task, TraversalGuard guard, long timeoutMs) throws Exception;
    }

    @FunctionalInterface
    interface WorkerTask<T> {
        T run(TraversalGuard guard) throws Exception;
    }

    @FunctionalInterface
    interface ErrorMapper {
        JSONObject map(Throwable t);
    }

    /** 归一化后的单次采集规格（纯值对象）。 */
    static final class CaptureSpec {
        final int display;
        final String packageFilter;
        final boolean raw;
        final int limit;
        final int depth;
        final boolean needActions;
        final boolean includeDiagnostics;

        CaptureSpec(int display, String packageFilter, boolean raw, int limit, int depth,
                    boolean needActions, boolean includeDiagnostics) {
            this.display = Math.max(0, display);
            this.packageFilter = packageFilter == null ? "" : packageFilter.trim();
            this.raw = raw;
            this.limit = limit <= 0 ? (raw ? 800 : 400) : Math.min(limit, raw ? 2000 : 1000);
            this.depth = depth <= 0
                    ? TraversalGuard.DEFAULT_MAX_DEPTH
                    : Math.min(depth, TraversalGuard.DEFAULT_MAX_DEPTH);
            this.needActions = needActions;
            this.includeDiagnostics = includeDiagnostics;
        }

        TraversalGuard createGuard() {
            return TraversalGuard.withTimeout(
                    depth,
                    raw ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                            : TraversalGuard.DEFAULT_MAX_VISITED,
                    9500L);
        }
    }

    /** 单次采集的纯数据结果，不持有任何活 AccessibilityNodeInfo 引用。 */
    static final class CapturedTree {
        final SnapshotCache.SnapshotResult snapshot;
        final List<TreeWalker.CompactNode> rawNodes;
        final String topPackage;
        final String activity;
        final int screenWidth;
        final int screenHeight;
        final int windowCount;
        final JSONArray windows;
        final JSONArray packages;
        final boolean truncated;
        final JSONObject error;

        private CapturedTree(SnapshotCache.SnapshotResult snapshot,
                             List<TreeWalker.CompactNode> rawNodes,
                             String topPackage, String activity,
                             int screenWidth, int screenHeight, int windowCount,
                             JSONArray windows, JSONArray packages,
                             boolean truncated, JSONObject error) {
            this.snapshot = snapshot;
            this.rawNodes = rawNodes == null
                    ? Collections.<TreeWalker.CompactNode>emptyList()
                    : rawNodes;
            this.topPackage = topPackage == null ? "" : topPackage;
            this.activity = activity == null ? "" : activity;
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.windowCount = windowCount;
            this.windows = windows;
            this.packages = packages;
            this.truncated = truncated;
            this.error = error;
        }

        static CapturedTree success(SnapshotCache.SnapshotResult snapshot,
                                    List<TreeWalker.CompactNode> rawNodes,
                                    String topPackage, String activity,
                                    int screenWidth, int screenHeight, int windowCount,
                                    JSONArray windows, JSONArray packages, boolean truncated) {
            return new CapturedTree(snapshot, rawNodes, topPackage, activity,
                    screenWidth, screenHeight, windowCount, windows, packages, truncated, null);
        }

        static CapturedTree failure(JSONObject error) {
            return new CapturedTree(null, null, "", "", 0, 0, 0, null, null, false, error);
        }

        boolean ok() {
            return snapshot != null && error == null;
        }
    }

    /** 紧凑快照结果视图（供 ObserveFlow 及服务门面使用）。 */
    static final class CaptureResult {
        final SnapshotCache.SnapshotResult snapshot;
        final JSONObject error;

        CaptureResult(SnapshotCache.SnapshotResult snapshot, JSONObject error) {
            this.snapshot = snapshot;
            this.error = error;
        }

        boolean ok() {
            return snapshot != null && error == null;
        }
    }

    private final WindowSource windowSource;
    private final NodeWalker nodeWalker;
    private final ActivityResolver activityResolver;
    private final ScreenSizeProvider screenSizeProvider;
    private final ImportantViewsController importantViews;
    private final WorkerRunner workerRunner;
    private final ErrorMapper safetyFailureMapper;
    private final ErrorMapper a11yExceptionMapper;

    TreeCapture(WindowSource windowSource,
                NodeWalker nodeWalker,
                ActivityResolver activityResolver,
                ScreenSizeProvider screenSizeProvider,
                ImportantViewsController importantViews,
                WorkerRunner workerRunner,
                ErrorMapper safetyFailureMapper,
                ErrorMapper a11yExceptionMapper) {
        this.windowSource = windowSource;
        this.nodeWalker = nodeWalker;
        this.activityResolver = activityResolver;
        this.screenSizeProvider = screenSizeProvider;
        this.importantViews = importantViews;
        this.workerRunner = workerRunner;
        this.safetyFailureMapper = safetyFailureMapper;
        this.a11yExceptionMapper = a11yExceptionMapper;
    }

    CaptureResult collectCompact(int display, String packageFilter, boolean raw,
                                 boolean important, int limit, int depth) {
        final CaptureSpec spec = new CaptureSpec(
                display, packageFilter, raw, limit, depth, true, false);
        final TraversalGuard guard = spec.createGuard();
        if (important && importantViews != null) {
            importantViews.setImportant(true);
        }
        try {
            return workerRunner.run(g -> {
                CapturedTree captured = capture(spec, g);
                return new CaptureResult(captured.snapshot, captured.error);
            }, guard, 10000L);
        } catch (Throwable t) {
            return new CaptureResult(null, safetyFailureMapper.map(t));
        } finally {
            if (important && importantViews != null) {
                importantViews.setImportant(false);
            }
        }
    }

    JSONObject dumpTree(int requestedLimit, int requestedDepth, String packageFilter,
                        boolean raw, int display, boolean textOnly, boolean norm,
                        boolean actionableOnly, boolean brief, boolean compact,
                        boolean important, long diffFromRev) throws Exception {
        final CaptureSpec spec = new CaptureSpec(
                display, packageFilter, raw, requestedLimit, requestedDepth, !textOnly, true);
        final TraversalGuard guard = spec.createGuard();
        if (important && importantViews != null) {
            importantViews.setImportant(true);
        }
        try {
            return workerRunner.run(
                    g -> dumpTreeInWorker(spec, textOnly, norm, actionableOnly, brief,
                            compact, diffFromRev, g),
                    guard, 10000L);
        } catch (Throwable t) {
            JSONObject mapped = a11yExceptionMapper.map(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        } finally {
            if (important && importantViews != null) {
                importantViews.setImportant(false);
            }
        }
    }

    /**
     * 唯一统一采集路径：收窗 -> 安全拒绝 -> 空窗诊断 -> 跨窗口去重与上限遍历 -> 单次提交 SnapshotCache.update。
     * 所有活窗口节点在 {@code finally} 内同步回收，不越出单次采集。
     */
    CapturedTree capture(CaptureSpec spec, TraversalGuard guard) throws JSONException {
        WindowCollector.Snapshot snapshot =
                windowSource.collect(spec.display, spec.raw, spec.packageFilter);
        if (snapshot == null) {
            JSONObject error = Json.error(spec.packageFilter.isEmpty()
                    ? "no_active_window" : "package_window_not_found");
            return CapturedTree.failure(error);
        }
        try {
            if (snapshot.hasProtectedPackage()) {
                SnapshotCache.clear(spec.display);
                return CapturedTree.failure(
                        WindowCollector.protectedBlockedError(snapshot.protectedPackage));
            }
            if (snapshot.hostActiveOrFocused) {
                SnapshotCache.clear(spec.display);
                return CapturedTree.failure(WindowCollector.hostBlockedError());
            }
            List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
            JSONArray windows = spec.includeDiagnostics
                    ? WindowCollector.windowsJson(snapshot.entries) : null;
            if (included.isEmpty()) {
                return CapturedTree.failure(buildEmptyWindowError(spec, windows));
            }

            String topPackage = WindowCollector.preferredPackage(included);
            String activity = activityResolver != null ? activityResolver.resolve(topPackage) : "";
            if (activity == null) {
                activity = "";
            }
            List<TreeWalker.CompactNode> rawNodes = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (WindowCollector.WindowEntry entry : included) {
                if (rawNodes.size() >= spec.limit) {
                    break;
                }
                nodeWalker.walk(entry.root, entry.id, entry.packageName, entry.bounds,
                        rawNodes, spec.limit, spec.depth, seen, spec.raw, spec.needActions, guard);
            }

            SnapshotCache.SnapshotResult snapResult = SnapshotCache.update(
                    spec.display, topPackage, activity,
                    snapshot.screenWidth, snapshot.screenHeight, rawNodes);
            JSONArray packages = spec.includeDiagnostics
                    ? WindowCollector.packagesJson(included) : null;
            boolean truncated = rawNodes.size() >= spec.limit
                    || (guard != null && guard.isTruncated());
            return CapturedTree.success(snapResult, rawNodes, topPackage, activity,
                    snapshot.screenWidth, snapshot.screenHeight, included.size(),
                    windows, packages, truncated);
        } finally {
            snapshot.recycle();
        }
    }

    /** 读树工作线程入口：复用 {@link #capture}，仅消费纯数据输出完整/紧凑/增量 Diff 响应。 */
    JSONObject dumpTreeInWorker(CaptureSpec spec, boolean textOnly, boolean norm,
                                boolean actionableOnly, boolean brief, boolean compact,
                                long diffFromRev, TraversalGuard guard) throws JSONException {
        CapturedTree captured = capture(spec, guard);
        if (!captured.ok()) {
            return captured.error;
        }
        int display = spec.display;
        String topPackage = captured.topPackage;
        SnapshotCache.SnapshotResult snapResult = captured.snapshot;

        boolean diffHit = diffFromRev > 0L
                && SnapshotCache.hasSnapshotRev(display, diffFromRev, topPackage);
        JSONArray diffArr = diffHit
                ? SnapshotCache.computeDiffJson(display, diffFromRev, topPackage, norm)
                : null;
        String diffTxt = diffHit
                ? SnapshotCache.computeDiffText(display, diffFromRev, topPackage, norm)
                : null;
        diffHit = diffHit && diffArr != null && diffTxt != null;

        JSONArray nodes = textOnly ? null : new JSONArray();
        StringBuilder text = new StringBuilder();
        StringBuilder compactTextBuf = new StringBuilder();
        int producedCount = formatTreeOutputs(
                captured, spec.raw, textOnly, norm, actionableOnly, brief, compact,
                nodes, text, compactTextBuf);

        JSONObject result = Json.ok();
        result.put("package", topPackage);
        result.put("packages", captured.packages);
        result.put("activity", captured.activity);
        result.put("display", display);
        result.put("screen", screenSizeProvider != null
                ? screenSizeProvider.screenSizeJson(display)
                : new JSONArray().put(captured.screenWidth).put(captured.screenHeight));
        result.put("windowCount", captured.windowCount);
        result.put("multiWindow", captured.windowCount > 1);
        result.put("windows", captured.windows);
        result.put("raw", spec.raw);
        result.put("rev", snapResult.rev);
        result.put("prev_rev", snapResult.prevRev);
        result.put("norm", norm);
        result.put("actionable_only", actionableOnly);
        result.put("brief", brief);
        result.put("compact", compact);
        result.put("actionable_count", snapResult.actionableCount);
        result.put("count", producedCount);
        result.put("truncated", captured.truncated);
        result.put("text_only", textOnly);
        if (diffHit) {
            result.put("mode", "diff");
            result.put("diff", diffArr);
            result.put("compact_text", diffTxt);
        } else {
            result.put("mode", "full");
            result.put("compact_text", compactTextBuf.toString());
        }
        if (!textOnly) {
            result.put("nodes", nodes);
        }
        result.put("text", compact ? compactTextBuf.toString() : text.toString());
        return result;
    }

    private static JSONObject buildEmptyWindowError(CaptureSpec spec, JSONArray windows)
            throws JSONException {
        JSONObject error = Json.error(spec.packageFilter.isEmpty()
                ? "no_active_window" : "package_window_not_found");
        if (spec.includeDiagnostics) {
            error.put("hint", spec.packageFilter.isEmpty()
                    ? "请解锁屏幕并保持一个可读的普通应用窗口在前台；可用 raw=1 查看全部窗口"
                    : "没有找到该包名的可读窗口；检查 windows 列表里的 package/included/reason");
            error.put("packageFilter", spec.packageFilter);
            error.put("windowCount", 0);
            error.put("windows", windows == null ? new JSONArray() : windows);
        }
        return error;
    }

    private static int formatTreeOutputs(CapturedTree captured, boolean raw, boolean textOnly,
                                         boolean norm, boolean actionableOnly, boolean brief,
                                         boolean compact, JSONArray nodes, StringBuilder text,
                                         StringBuilder compactTextBuf) throws JSONException {
        int producedCount = 0;
        boolean multi = captured.windowCount > 1;
        SnapshotCache.SnapshotResult snapResult = captured.snapshot;
        if (compact) {
            for (SnapshotCache.SnapshotEntry entry : snapResult.nodes) {
                if (actionableOnly && !entry.actionable) {
                    continue;
                }
                producedCount++;
                compactTextBuf.append(entry.toCompactLine(
                        norm, captured.screenWidth, captured.screenHeight)).append('\n');
                if (!textOnly && nodes != null) {
                    nodes.put(entry.toJson(norm, captured.screenWidth, captured.screenHeight));
                }
            }
            return producedCount;
        }
        for (TreeWalker.CompactNode cn : captured.rawNodes) {
            if (actionableOnly && !cn.actionable) {
                continue;
            }
            producedCount++;
            SnapshotCache.SnapshotEntry mapped = snapResult.findBySourceId(cn.id);
            String ref = mapped != null ? mapped.ref : null;
            String sig = mapped != null ? mapped.sig : null;
            if (!textOnly && nodes != null) {
                nodes.put(TreeWalker.compactNodeToJson(
                        cn, cn.id, raw, multi, norm,
                        captured.screenWidth, captured.screenHeight, ref, sig));
            }
            if (!cn.text.isEmpty() || !cn.agg.isEmpty() || cn.actionable) {
                TreeWalker.appendFormattedLine(text, cn, cn.id, multi, norm, brief,
                        captured.screenWidth, captured.screenHeight);
            }
        }
        for (SnapshotCache.SnapshotEntry entry : snapResult.nodes) {
            if (actionableOnly && !entry.actionable) {
                continue;
            }
            compactTextBuf.append(entry.toCompactLine(
                    norm, captured.screenWidth, captured.screenHeight)).append('\n');
        }
        return producedCount;
    }
}
