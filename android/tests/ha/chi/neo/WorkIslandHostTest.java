package ha.chi.neo;

import ha.chi.neo.ui.net.WorkIslandClient;

/** Tier-2 Android-jar contract tests for WorkIsland, Priv gate & WorkIslandClient. */
public final class WorkIslandHostTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        // 1. WorkIsland pure helpers (Android 16/17 96dp shortCriticalText budget)
        check("读文件".equals(WorkIsland.shortChip("读文件", 0, 0, false)), "shortChip plain");
        check("读文件 2/5".equals(WorkIsland.shortChip("读文件", 2, 5, false)), "shortChip with todo");
        check("清单 2/5".equals(WorkIsland.shortChip("清单 2/5", 2, 5, false)), "shortChip avoids duplicate progress");
        check("执行命令2/3".equals(WorkIsland.shortChip("执行命令", 2, 3, false)), "shortChip tightens space for 4 CJK + progress");
        String longZh = WorkIsland.shortChip("整理上下文", 2, 3, false);
        check(longZh.endsWith(" 2/3") && longZh.length() <= 8, "shortChip preserves progress for long CJK title: " + longZh);
        check("Done".equals(WorkIsland.shortChip("", 0, 0, true)), "shortChip empty done fallback");
        check("Working".equals(WorkIsland.shortChip(null, 0, 0, false)), "shortChip null working fallback");
        String clipped = WorkIsland.shortChip("0123456789ABCDEFGH", 0, 0, false);
        check(clipped.length() <= 10 && clipped.endsWith("…"), "shortChip clipped within 96dp budget: " + clipped);

        check(WorkIsland.statusColor("waiting") == WorkIsland.COLOR_WAITING, "waiting color");
        check(WorkIsland.statusColor("done") == WorkIsland.COLOR_DONE, "done color");
        check(WorkIsland.statusColor("error") == WorkIsland.COLOR_ERROR, "error color");
        check(WorkIsland.statusColor("thinking") == WorkIsland.COLOR_WORKING, "default working color");

        // 1a. Native capsule exclusive state icons & dynamic progress ring helpers
        check("action".equals(WorkIsland.normalizeIconMode(null)), "normalizeIconMode null -> action");
        check("ring".equals(WorkIsland.normalizeIconMode("ring")), "normalizeIconMode ring");
        check("classic".equals(WorkIsland.normalizeIconMode("classic")), "normalizeIconMode classic");
        check("ic_work_thinking".equals(WorkIsland.stateIconName("thinking", false, "action")), "thinking icon");
        check("ic_work_searching".equals(WorkIsland.stateIconName("searching", false, "action")), "searching icon");
        check("ic_work_reading".equals(WorkIsland.stateIconName("reading", false, "action")), "reading icon");
        check("ic_work_writing".equals(WorkIsland.stateIconName("writing", false, "action")), "writing icon");
        check("ic_work_running".equals(WorkIsland.stateIconName("running", false, "action")), "running icon");
        check("ic_work_planning".equals(WorkIsland.stateIconName("planning", false, "action")), "planning icon");
        check("ic_work_subtask".equals(WorkIsland.stateIconName("subtask", false, "action")), "subtask icon");
        check("ic_work_waiting".equals(WorkIsland.stateIconName("waiting", false, "action")), "waiting icon");
        check("ic_work_error".equals(WorkIsland.stateIconName("error", false, "action")), "error icon");
        check("ic_work_done".equals(WorkIsland.stateIconName("done", true, "action")), "done icon");
        check("ic_work_error".equals(WorkIsland.stateIconName("error", true, "action")), "done+error keeps error icon");
        check("ic_work_island".equals(WorkIsland.stateIconName("searching", false, "classic")), "classic mode uses sparkle");
        check("ic_work_done".equals(WorkIsland.stateIconName("done", true, "classic")), "classic done uses checkmark");
        check(WorkIsland.shouldUseProgressRingIcon("ring", false, "writing", 3), "ring mode uses ring when todoTotal>0");
        check(!WorkIsland.shouldUseProgressRingIcon("ring", false, "waiting", 3), "ring mode keeps urgent bell for waiting");
        check(!WorkIsland.shouldUseProgressRingIcon("ring", false, "error", 3), "ring mode keeps alert for error");
        check(!WorkIsland.shouldUseProgressRingIcon("ring", true, "done", 3), "ring mode uses done icon when finished");
        check(!WorkIsland.shouldUseProgressRingIcon("action", false, "writing", 3), "action mode does not override with ring");
        check(Math.abs(WorkIsland.progressRingSweep(0, 3) - 42f) < 1e-4f, "ring sweep 0/3 keeps visible floor");
        check(Math.abs(WorkIsland.progressRingSweep(1, 3) - 120f) < 1e-4f, "ring sweep 1/3 = 120 deg");
        check(Math.abs(WorkIsland.progressRingSweep(2, 3) - 240f) < 1e-4f, "ring sweep 2/3 = 240 deg");
        check(Math.abs(WorkIsland.progressRingSweep(5, 3) - 360f) < 1e-4f, "ring sweep clamped to 360 deg");

        // 1b. Clean notification card layout helpers (no dot collision, waiting-only action, continuous progress)
        check("思考中 4/6".equals(WorkIsland.formatDisplayTitle("思考中", 4, 6, false)), "displayTitle joins progress with space");
        check("清单 2/3".equals(WorkIsland.formatDisplayTitle("清单 2/3", 2, 3, false)), "displayTitle avoids duplicate progress");
        check("思考中 6/6".equals(WorkIsland.formatDisplayTitle("思考中", 9, 6, false)), "displayTitle clamps done to total");
        check("思考中".equals(WorkIsland.formatDisplayTitle("思考中", 0, 0, false)), "displayTitle plain when no todo");
        check("任务完成".equals(WorkIsland.formatDisplayTitle("任务完成", 3, 3, true)), "displayTitle omits progress when done");
        check(WorkIsland.shouldShowActionButton("waiting", false), "waiting state keeps confirm action");
        check(!WorkIsland.shouldShowActionButton("thinking", false), "normal running state omits redundant action");
        check(!WorkIsland.shouldShowActionButton("waiting", true), "done state omits action");
        check(WorkIsland.progressMax(false, 6) == 6 && WorkIsland.progressValue(false, 4, 6) == 4, "running todo progress");
        check(WorkIsland.progressMax(false, 6) == 6 && WorkIsland.progressValue(false, 9, 6) == 6, "running progress clamped");
        check(WorkIsland.progressMax(false, 0) == 0 && WorkIsland.progressValue(false, 0, 0) == 0, "indeterminate when no todo");
        check(WorkIsland.progressMax(true, 0) == 100 && WorkIsland.progressValue(true, 0, 0) == 100, "done fallback full bar");
        check(WorkIsland.progressMax(true, 6) == 6 && WorkIsland.progressValue(true, 4, 6) == 6, "done with todo fills max");

        // 1c. Android 17 MetricStyle 3-column dashboard helpers
        check(WorkIslandMetrics.extractBgTaskCount("后台任务还在跑（13 个）…") == 13, "extractBgTaskCount zh");
        check(WorkIslandMetrics.extractBgTaskCount("Background tasks running (4)…") == 4, "extractBgTaskCount en");
        check(WorkIslandMetrics.extractBgTaskCount("清单 2/3") == 0, "extractBgTaskCount ignores non-bg text");
        check("12 秒".equals(WorkIslandMetrics.extractDoneDuration("用时 12 秒")), "extractDoneDuration zh");
        check("2m 5s".equals(WorkIslandMetrics.extractDoneDuration("Took 2m 5s")), "extractDoneDuration en");
        check("HachiNeo · 执行中".equals(WorkIslandMetrics.headerTitle("思考中", "thinking", false, 0)), "metric header running no todo");
        check("HachiNeo · 后台任务".equals(WorkIslandMetrics.headerTitle("后台任务", "subtask", false, 7)), "metric header running with todo");
        check("HachiNeo · 等你确认".equals(WorkIslandMetrics.headerTitle("等你确认", "waiting", false, 3)), "metric header waiting");
        check("HachiNeo · 任务完成".equals(WorkIslandMetrics.headerTitle("任务完成", "done", true, 3)), "metric header done");
        check("HachiNeo · 出错了".equals(WorkIslandMetrics.headerTitle("出错了", "error", true, 0)), "metric header error");
        check("HachiNeo · 出错了".equals(WorkIslandMetrics.headerTitle("出错了", "error", false, 0)), "metric header live error no todo");
        check("HachiNeo · 出错了".equals(WorkIslandMetrics.headerTitle("执行命令", "error", false, 3)), "metric header live error with todo");
        java.util.List<WorkIslandMetrics.MetricSpec> mBg = WorkIslandMetrics.buildSpecs(
            "后台任务", "后台任务还在跑（13 个）…", 1000L, false, "subtask", 3, 7);
        check(mBg.size() == 3 && "3/7".equals(mBg.get(0).value) && mBg.get(1).stopwatch && "13 个".equals(mBg.get(2).value),
            "metric specs bg+todo 3 cols");
        check(WorkIslandMetrics.hasActiveStopwatch(mBg, 1000L), "metric specs flags active stopwatch");
        java.util.List<WorkIslandMetrics.MetricSpec> mTodo = WorkIslandMetrics.buildSpecs(
            "读文件", "清单 1/3", 1000L, false, "reading", 1, 3);
        check(mTodo.size() == 3 && "1/3".equals(mTodo.get(0).value) && mTodo.get(1).stopwatch && "33%".equals(mTodo.get(2).value),
            "metric specs todo pct 3 cols");
        java.util.List<WorkIslandMetrics.MetricSpec> mWait = WorkIslandMetrics.buildSpecs(
            "等你确认", "清单 2/3", 1000L, false, "waiting", 2, 3);
        check(mWait.size() == 3 && "待确认".equals(mWait.get(2).value), "metric specs waiting col");
        java.util.List<WorkIslandMetrics.MetricSpec> mPlain = WorkIslandMetrics.buildSpecs(
            "思考中", "正在想…", 1000L, false, "thinking", 0, 0);
        check(mPlain.size() == 2 && "思考中".equals(mPlain.get(0).value) && mPlain.get(1).stopwatch,
            "metric specs no-todo 2 cols");
        java.util.List<WorkIslandMetrics.MetricSpec> mErrLive = WorkIslandMetrics.buildSpecs(
            "出错了", "这一轮出错了", 1000L, false, "error", 0, 0);
        check(!WorkIslandMetrics.hasActiveStopwatch(mErrLive, 1000L),
            "metric specs error state does not attach active stopwatch");
        java.util.List<WorkIslandMetrics.MetricSpec> mDone = WorkIslandMetrics.buildSpecs(
            "任务完成", "用时 12 秒", 0L, true, "done", 3, 3);
        check(mDone.size() == 3 && "3/3".equals(mDone.get(0).value) && "12 秒".equals(mDone.get(1).value) && "100%".equals(mDone.get(2).value),
            "metric specs done 3 cols");

        // 1d. Legacy Android floating capsule overlay fallback policy & touch-through alpha clamping
        check(WorkIslandOverlay.shouldUseOverlay(true, true), "overlay active when enabled and permitted");
        check(!WorkIslandOverlay.shouldUseOverlay(true, false), "overlay blocked without permission");
        check(!WorkIslandOverlay.shouldUseOverlay(false, true), "overlay disabled when opt-in switch off");
        check(!WorkIslandOverlay.shouldUseOverlay(true, true, true), "overlay suppressed when Android 16+ system Live Updates active (no double island)");
        check(WorkIslandOverlay.shouldUseOverlay(false, true, true), "overlay active when system Live Updates inactive");
        check(Math.abs(WorkIslandOverlay.clampY(-0.5f) - 0f) < 1e-5f, "overlayY lower clamp");
        check(Math.abs(WorkIslandOverlay.clampY(1.2f) - 0.8f) < 1e-5f, "overlayY upper clamp");
        check(Math.abs(WorkIslandOverlay.clampY(Float.NaN) - 0.02f) < 1e-5f, "overlayY NaN fallback");
        check(Math.abs(WorkIslandOverlay.clampOpacity(0.1f) - 0.4f) < 1e-5f, "overlayOpacity lower clamp");
        check(Math.abs(WorkIslandOverlay.clampOpacity(1.0f) - 0.8f) < 1e-5f, "overlayOpacity upper clamp");
        check(Math.abs(WorkIslandOverlay.effectiveAlpha(0.78f, 0.65f) - 0.65f) < 1e-5f, "effectiveAlpha respects system touch-through ceiling");
        check(Math.abs(WorkIslandOverlay.effectiveAlpha(0.78f, 0.95f) - 0.78f) < 1e-5f, "effectiveAlpha keeps requested within 0.8 ceiling");
        check(Math.abs(WorkIslandOverlay.effectiveAlpha(0.78f, 0.20f) - 0.20f) < 1e-5f, "effectiveAlpha never exceeds low (<0.4) system touch cap");
        check(Math.abs(WorkIslandOverlay.effectiveAlpha(0.78f, 0.0f) - 0.0f) < 1e-5f, "effectiveAlpha respects zero system touch cap");
        check(WorkIslandOverlay.shouldTickElapsed(false, "working"), "overlay ticks while working");
        check(!WorkIslandOverlay.shouldTickElapsed(false, "error"), "overlay stops ticking in live error state");
        check(!WorkIslandOverlay.shouldTickElapsed(true, "done"), "overlay stops ticking when done");
        check("1:05".equals(WorkIslandOverlay.formatElapsed(false, "working", 1000L, 66_000L)), "overlay formats elapsed while working");
        check("".equals(WorkIslandOverlay.formatElapsed(false, "error", 1000L, 66_000L)), "overlay hides elapsed in live error state");
        check("".equals(WorkIslandOverlay.formatElapsed(true, "done", 1000L, 66_000L)), "overlay hides elapsed when done");
        check("".equals(WorkIslandOverlay.formatElapsed(false, "working", 0L, 66_000L)), "overlay hides elapsed when since<=0");
        String sanitizedChip = WorkIsland.shortChip("A\u202EB\nC", 0, 0, false);
        check(!sanitizedChip.contains("\u202E") && !sanitizedChip.contains("\n"), "shortChip strips Bidi RLO and newlines: " + sanitizedChip);
        String emojiChip = WorkIsland.shortChip("\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80", 0, 0, false);
        boolean loneSurrogate = false;
        for (int i = 0; i < emojiChip.length(); i++) {
            char c = emojiChip.charAt(i);
            if (Character.isHighSurrogate(c) && (i + 1 >= emojiChip.length() || !Character.isLowSurrogate(emojiChip.charAt(i + 1)))) loneSurrogate = true;
        }
        check(!loneSurrogate, "shortChip never splits UTF-16 emoji surrogate pairs");

        // Verify empty-message priv failure is NOT treated as unsupported
        check(!WorkIslandClient.parseHostBody("{\"ok\":false,\"message\":\"\"}").ok(), "empty priv error stays ok=false");

        // 2. Priv gateway-peer gate protects all mutating/activity island ops
        for (String op : new String[] { "island_set", "island_preview", "island_promo_settings", "island_overlay_settings" }) {
            check(Priv.requiresGatewayPeer(op), "Priv.requiresGatewayPeer(" + op + ")");
            check(Priv.hostOpGateError(op, false, true) != null, "non-gateway peer blocked for " + op);
            check(Priv.hostOpGateError(op, true, true) == null, "gateway peer allowed for " + op);
        }

        // 3. WorkIslandClient body parsers
        WorkIslandClient.GatewayResult gwOk = WorkIslandClient.parseGatewayBody(
            "{\"supported\":true,\"builtin\":true,\"wanted\":true,\"started\":true,\"error\":null}");
        check(gwOk.ok() && gwOk.status() != null && gwOk.status().wanted(), "client parseGatewayBody ok");
        check(!WorkIslandClient.parseGatewayBody("[]").ok(), "client parseGatewayBody rejects array");
        check(!WorkIslandClient.parseGatewayBody("{\"error\":\"forbidden\"}").ok(), "client parseGatewayBody error");

        WorkIslandClient.HostResult hostOk = WorkIslandClient.parseHostBody(
            "{\"ok\":true,\"builtin\":true,\"sdk\":36,\"systemSupported\":true,\"canPostPromoted\":true,\"iconMode\":\"action\"}");
        check(hostOk.ok() && hostOk.status() != null && hostOk.status().systemSupported()
            && "action".equals(hostOk.status().iconMode()), "client parseHostBody ok");
        WorkIslandClient.HostResult hostUnsup = WorkIslandClient.parseHostBody("{\"ok\":true,\"state\":\"unsupported\"}");
        check(hostUnsup.ok() && hostUnsup.status() != null && hostUnsup.status().isUnsupported(), "client parseHostBody unsupported");
        check(!WorkIslandClient.parseHostBody("{\"ok\":false,\"message\":\"boom\"}").ok(), "client parseHostBody error");

        WorkIslandClient.OpResult opOk = WorkIslandClient.parseOpBody("{\"ok\":true}");
        check(opOk.ok(), "client parseOpBody ok");
        check(!WorkIslandClient.parseOpBody("{\"ok\":false,\"error\":\"fail\"}").ok(), "client parseOpBody error");

        // 7. isActiveAction/isActiveFrame rejects DONE / IDLE / empty / null so toggles & backgrounding never replay finished notifications
        check(!WorkIsland.isActiveFrame(null), "isActiveFrame(null) is false");
        check(!WorkIsland.isActiveAction(null), "isActiveAction(null) is false");
        check(!WorkIsland.isActiveAction(""), "isActiveAction(empty) is false");
        check(!WorkIsland.isActiveAction("IDLE"), "isActiveAction(IDLE) is false");
        check(!WorkIsland.isActiveAction("DONE"), "isActiveAction(DONE) is false");
        check(WorkIsland.isActiveAction("UPDATE"), "isActiveAction(UPDATE) is true");

        System.out.println("PASS WorkIslandHostTest (" + passed + " checks)");
    }
}
