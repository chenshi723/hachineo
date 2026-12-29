package ha.chi.neo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/**
 * 内置工作岛（全厂商通用，无需伴侣应用与厂商私有白名单）：
 *   1. Android 17+（API >= 37）：优先标准 Live Updates 三栏指标仪表盘（Notification.MetricStyle +
 *      原生秒表 TimeDifference + setRequestPromotedOngoing + setShortCriticalText）；
 *   2. Android 16（API 36）：标准 Notification.ProgressStyle 单段平滑进度条 + 10 套语义专属纯白矢量图标 /
 *      动态进度圆环 + 按需确认按钮，直接接入荣耀 MagicOS、OPPO/一加 ColorOS、小米 HyperOS 3+、Pixel / OneUI；
 *   3. 可选悬浮胶囊兜底（WorkIslandOverlay，默认关闭）：供 Android 16 以下或未放行系统实况通知的机型使用；
 *   4. 普通同卡进度通知兜底：零额外权限，点击直达对应会话，任务结束自动收起。
 *
 * 为兼容现有 compileSdk 35（android-35）构建链路，API 36+ 新增方法经由 WorkIslandLiveApi 轻量反射调用。
 */
final class WorkIsland {
    static final String TAG = "HachiNeo";
    static final String CH_ISLAND = "work_island";
    private static final String TAG_ISLAND = "work_island";
    private static final int ID_ISLAND = 81;
    private static final String ACTION_PROMO_SETTINGS = "android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS";

    static final int COLOR_WORKING = ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_WORKING;
    static final int COLOR_WAITING = ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_WAITING;
    static final int COLOR_DONE = ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_DONE;
    static final int COLOR_ERROR = ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_ERROR;

    private final Context ctx;
    private final NotificationManager nm;
    private final SharedPreferences sp;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Runnable> previewTasks = new ArrayList<>(8);
    private final WorkIslandOverlay overlay;

    private int previewGen;
    private volatile long renderGen;
    private Runnable pendingPromoteTask;
    private volatile boolean previewActive;
    private volatile boolean previewAllowInFg;
    private volatile boolean lastPromotable;
    private volatile boolean lastPromoted;
    private volatile boolean showingReal;
    private volatile boolean foreground;
    private volatile String activeSessionId = "";
    private volatile JSONObject lastFrame;
    private PendingIntent lastOpen;

    WorkIsland(Context c, NotificationManager nm, SharedPreferences sp) {
        this.ctx = c.getApplicationContext();
        this.nm = nm;
        this.sp = sp;
        this.overlay = new WorkIslandOverlay(this.ctx);
        ensureChannel();
    }

    private void ensureChannel() {
        try {
            // IMPORTANCE_DEFAULT + 无声无振：满足 Android 16+ Live Updates 对渠道重要度的要求，同时保持安静不弹横幅
            NotificationChannel ch = new NotificationChannel(CH_ISLAND, Tr.t("工作岛（实时状态）"),
                NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription(EngineMeta.currentIsCodex()
                ? Tr.t("实时显示 Codex 正在执行的操作、清单进度和待确认状态")
                : Tr.t("实时显示 Antigravity 正在执行的操作、清单进度和待确认状态"));
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (RuntimeException e) {
            Log.w(TAG, "创建工作岛通知渠道失败", e);
        }
    }

    boolean systemIslandOn() { return sp.getBoolean("island_sys", true); }
    String iconMode() { return normalizeIconMode(sp.getString("island_icon_mode", "action")); }
    boolean overlayOn() { return sp.getBoolean("island_overlay", false); }
    float overlayY() { return WorkIslandOverlay.clampY(sp.getFloat("island_overlay_y", 0.02f)); }
    float overlayOpacity() { return WorkIslandOverlay.clampOpacity(sp.getFloat("island_overlay_opacity", 0.78f)); }

    static String normalizeIconMode(String raw) {
        if ("ring".equals(raw)) return "ring";
        if ("classic".equals(raw)) return "classic";
        return "action";
    }

    /** 仅运行中帧允许随开关或切后台重播；已完成(DONE)与空闲(IDLE)帧绝不重放。 */
    static boolean isActiveAction(String action) {
        return action != null && !action.isEmpty() && !"IDLE".equals(action) && !"DONE".equals(action);
    }

    static boolean isActiveFrame(JSONObject f) {
        return f != null && isActiveAction(f.optString("action"));
    }

    /** 仅当工作岛正在展示且对应同一会话（或双方无会话号）时返回 true，供 Notify 精准延后防重。 */
    boolean isShowingRealForSession(String sid) {
        if (!showingReal) return false;
        String cur = activeSessionId;
        if (sid == null || sid.isEmpty()) return cur == null || cur.isEmpty();
        return sid.equals(cur);
    }

    boolean canPostPromoted() { return WorkIslandLiveApi.canPostPromoted(nm); }
    boolean canDrawOverlays() {
        try { return Settings.canDrawOverlays(ctx); } catch (RuntimeException e) { return false; }
    }
    boolean systemLiveActive() {
        return Build.VERSION.SDK_INT >= 36 && systemIslandOn() && nm.areNotificationsEnabled() && canPostPromoted();
    }

    JSONObject status() throws Exception {
        NotificationChannel ch = null;
        try { ch = nm.getNotificationChannel(CH_ISLAND); } catch (RuntimeException e) { Log.w(TAG, "读取工作岛渠道失败", e); }
        boolean canDraw = canDrawOverlays();
        if (canDraw && !previewActive && isActiveFrame(lastFrame) && WorkIslandOverlay.shouldUseOverlay(systemLiveActive(), overlayOn(), true)) {
            pushFrameToOverlay(lastFrame, false);
        }
        return new JSONObject()
            .put("ok", true).put("builtin", true).put("sdk", Build.VERSION.SDK_INT)
            .put("systemSupported", Build.VERSION.SDK_INT >= 36).put("canPostPromoted", canPostPromoted())
            .put("lastPromotable", lastPromotable)
            .put("lastPromoted", WorkIslandLiveApi.isActuallyPromoted(nm, TAG_ISLAND, ID_ISLAND) || lastPromoted)
            .put("notifEnabled", nm.areNotificationsEnabled())
            .put("chEnabled", ch == null || ch.getImportance() != NotificationManager.IMPORTANCE_NONE)
            .put("systemIsland", systemIslandOn()).put("iconMode", iconMode())
            .put("overlay", overlayOn()).put("canDrawOverlays", canDraw)
            .put("overlayY", overlayY()).put("overlayOpacity", overlayOpacity());
    }

    synchronized void set(JSONObject req) {
        SharedPreferences.Editor e = sp.edit();
        if (req.has("systemIsland")) e.putBoolean("island_sys", req.optBoolean("systemIsland", true));
        if (req.has("iconMode")) e.putString("island_icon_mode", normalizeIconMode(req.optString("iconMode", "action")));
        if (req.has("overlay")) e.putBoolean("island_overlay", req.optBoolean("overlay", false));
        if (req.has("overlayY")) e.putFloat("island_overlay_y", WorkIslandOverlay.clampY((float) req.optDouble("overlayY", 0.02)));
        if (req.has("overlayOpacity")) e.putFloat("island_overlay_opacity", WorkIslandOverlay.clampOpacity((float) req.optDouble("overlayOpacity", 0.78)));
        e.apply();
        overlay.setStyle(overlayY(), overlayOpacity());
        if (!WorkIslandOverlay.shouldUseOverlay(systemLiveActive(), overlayOn(), canDrawOverlays())) overlay.hide();
        // 非试播且有运行中帧时立即刷新通知与悬浮胶囊，确保切换即刻生效且绝不重放已结束的 DONE 帧
        if (!previewActive && isActiveFrame(lastFrame)) renderFrame(lastFrame, lastOpen, false);
    }

    void openPromoSettings() {
        String pkg = ctx.getPackageName();
        openSettingsWithFallback(
            new Intent(ACTION_PROMO_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg),
            new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg),
            "打开实时通知设置失败"
        );
    }

    void openOverlaySettings() {
        Uri uri = Uri.parse("package:" + ctx.getPackageName());
        openSettingsWithFallback(
            new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri),
            new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri),
            "打开悬浮窗权限设置失败"
        );
    }

    private void openSettingsWithFallback(Intent primary, Intent fallback, String errLog) {
        try {
            ctx.startActivity(primary.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            try { ctx.startActivity(fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            catch (RuntimeException ignored) { Log.w(TAG, errLog, ignored); }
        }
    }

    private void clearRealFrame() {
        showingReal = false; activeSessionId = "";
        lastFrame = null; lastOpen = null;
    }

    /** 无锁前后台切换：避免主线程 onResume/onPause 撞上后台线程持锁调 Binder IPC。 */
    void setForeground(boolean fg) {
        this.foreground = fg;
        if (fg) {
            previewAllowInFg = false;
            if (lastFrame != null && !isActiveFrame(lastFrame)) {
                clearRealFrame(); renderGen++; safeCancelNotification();
            }
        }
        overlay.setForeground(fg);
        if (!fg && !previewActive) {
            JSONObject snap = lastFrame;
            if (isActiveFrame(snap) && WorkIslandOverlay.shouldUseOverlay(systemLiveActive(), overlayOn(), canDrawOverlays())) {
                pushFrameToOverlay(snap, false);
            }
        }
    }

    synchronized void render(JSONObject frame, PendingIntent open) {
        clearPreviewTasks();
        previewGen++;
        previewActive = false;
        renderFrame(frame, open, false);
    }

    synchronized void cancel() {
        clearPreviewTasks(); cancelPromoteCheck();
        renderGen++; previewGen++; previewActive = false; lastPromoted = false;
        clearRealFrame();
        safeCancelNotification();
        overlay.hide();
    }

    /** 试播演示：无需发起真实对话，切到桌面依次验证原生胶囊多状态专属图标、进度环与简洁通知卡片效果 */
    synchronized JSONObject preview(PendingIntent open) throws Exception {
        clearPreviewTasks();
        final int gen = ++previewGen;
        previewActive = true;
        previewAllowInFg = true;
        final long since = System.currentTimeMillis();
        renderFrame(previewFrame("UPDATE", Tr.t("思考中"), Tr.t("正在想…"), since, "thinking", 0, 0), open, true);
        schedulePreview(() -> stepPreview(gen, previewFrame("UPDATE", Tr.t("查资料"), Tr.t("正在检索资料…"), since, "searching", 0, 0), open), 2200);
        schedulePreview(() -> stepPreview(gen, previewFrame("UPDATE", Tr.t("读文件"), Tr.t("清单 1/3"), since, "reading", 1, 3), open), 4400);
        schedulePreview(() -> stepPreview(gen, previewFrame("UPDATE", Tr.t("写回复"), Tr.t("清单 2/3"), since, "writing", 2, 3), open), 6600);
        schedulePreview(() -> stepPreview(gen, previewFrame("UPDATE", Tr.t("执行命令"), Tr.t("清单 2/3"), since, "running", 2, 3), open), 8800);
        schedulePreview(() -> stepPreview(gen, previewFrame("UPDATE", Tr.t("等你确认"), Tr.t("清单 2/3"), since, "waiting", 2, 3), open), 10800);
        schedulePreview(() -> stepPreview(gen, previewFrame("DONE", Tr.t("任务完成"), Tr.t("用时 12 秒"), 0, "done", 3, 3), open), 12600);
        schedulePreview(() -> {
            synchronized (WorkIsland.this) {
                if (gen != previewGen) return;
                previewActive = false;
                previewTasks.clear();
                if (!isActiveFrame(lastFrame)) {
                    cancelPromoteCheck(); renderGen++;
                    safeCancelNotification(); overlay.setForeground(foreground); overlay.hide();
                } else {
                    renderFrame(lastFrame, lastOpen, false);
                }
            }
        }, 16000);
        return status().put("preview", true);
    }

    private void schedulePreview(Runnable task, long delayMs) { previewTasks.add(task); main.postDelayed(task, delayMs); }
    private void clearPreviewTasks() { for (Runnable r : previewTasks) main.removeCallbacks(r); previewTasks.clear(); }
    private void cancelPromoteCheck() { if (pendingPromoteTask != null) { main.removeCallbacks(pendingPromoteTask); pendingPromoteTask = null; } }

    private synchronized void stepPreview(int gen, JSONObject frame, PendingIntent open) {
        if (gen != previewGen || !previewActive) return;
        renderFrame(frame, open, true);
    }

    private static JSONObject previewFrame(String action, String title, String text, long since, String state, int done, int total) {
        JSONObject o = new JSONObject();
        try {
            o.put("action", action).put("title", title).put("text", text)
                .put("since", since).put("state", state)
                .put("todoDone", done).put("todoTotal", total);
        } catch (Exception ignored) {
            // 静态字面量键写入 JSONObject 不会触发 JSONException
        }
        return o;
    }

    private void safeCancelNotification() {
        try { nm.cancel(TAG_ISLAND, ID_ISLAND); }
        catch (RuntimeException e) { Log.w(TAG, "撤回工作岛通知失败", e); }
    }

    private void renderFrame(JSONObject frame, PendingIntent open, boolean isPreview) {
        String action = frame == null ? "" : frame.optString("action");
        if ("IDLE".equals(action) || action.isEmpty()) {
            cancelPromoteCheck();
            renderGen++;
            if (!isPreview) { showingReal = false; activeSessionId = ""; lastFrame = null; lastOpen = null; }
            lastPromoted = false;
            safeCancelNotification();
            overlay.hide();
            return;
        }
        if (!isPreview) {
            showingReal = true;
            activeSessionId = frame.isNull("sessionId") ? "" : frame.optString("sessionId", "");
            lastFrame = frame;
            lastOpen = open;
        }
        boolean done = "DONE".equals(action);
        String state = frame.optString("state", done ? "done" : "working");
        String title = clip(frame.optString("title", done ? Tr.t("任务完成") : Tr.t("正在干活")), 40);
        String text = clip(frame.optString("text", ""), 80);
        long since = frame.optLong("since", 0L);
        int todoDone = Math.max(0, frame.optInt("todoDone", 0));
        int todoTotal = Math.max(0, frame.optInt("todoTotal", 0));
        if (todoTotal > 0 && todoDone > todoTotal) todoDone = todoTotal;

        cancelPromoteCheck();
        final long myRenderGen = ++renderGen;
        final boolean sysLive = systemLiveActive();
        try {
            Notification n = buildNotification(title, text, since, done, state, todoDone, todoTotal, open);
            lastPromotable = WorkIslandLiveApi.hasPromotable(n);
            nm.notify(TAG_ISLAND, ID_ISLAND, n);
            if (Build.VERSION.SDK_INT >= 36 && systemIslandOn()) {
                final String chipDbg = shortChip(title, todoDone, todoTotal, done);
                final boolean canPost = canPostPromoted();
                final JSONObject frameSnap = frame;
                final boolean previewSnap = isPreview;
                Runnable promoteCheck = () -> {
                    boolean activePromoted = WorkIslandLiveApi.isActuallyPromoted(nm, TAG_ISLAND, ID_ISLAND);
                    lastPromoted = activePromoted;
                    Log.i(TAG, "work_island: sdk=" + Build.VERSION.SDK_INT
                        + " canPost=" + canPost + " promotable=" + lastPromotable
                        + " promoted=" + activePromoted + " chip=" + chipDbg);
                    if (myRenderGen != renderGen) return;
                    if (activePromoted) {
                        overlay.hide();
                    } else if (WorkIslandOverlay.shouldUseOverlay(false, overlayOn(), canDrawOverlays())) {
                        pushFrameToOverlay(frameSnap, previewSnap);
                    }
                };
                pendingPromoteTask = promoteCheck;
                main.postDelayed(promoteCheck, 180L);
            } else {
                lastPromoted = false;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "发送工作岛通知失败", e);
        }

        if (WorkIslandOverlay.shouldUseOverlay(sysLive, overlayOn(), canDrawOverlays())) {
            overlay.setStyle(overlayY(), overlayOpacity());
            overlay.setForeground((!isPreview || !previewAllowInFg) && foreground);
            overlay.update(title, text, since, done, state, statusColor(state), todoDone, todoTotal);
        } else {
            overlay.hide();
        }
    }

    private void pushFrameToOverlay(JSONObject frame, boolean isPreview) {
        if (frame == null) return;
        String action = frame.optString("action");
        if ("IDLE".equals(action) || action.isEmpty()) return;
        boolean done = "DONE".equals(action);
        String state = frame.optString("state", done ? "done" : "working");
        String title = clip(frame.optString("title", done ? Tr.t("任务完成") : Tr.t("正在干活")), 40);
        String text = clip(frame.optString("text", ""), 80);
        long since = frame.optLong("since", 0L);
        int todoDone = Math.max(0, frame.optInt("todoDone", 0));
        int todoTotal = Math.max(0, frame.optInt("todoTotal", 0));
        if (todoTotal > 0 && todoDone > todoTotal) todoDone = todoTotal;
        overlay.setStyle(overlayY(), overlayOpacity());
        overlay.setForeground((!isPreview || !previewAllowInFg) && foreground);
        overlay.update(title, text, since, done, state, statusColor(state), todoDone, todoTotal);
    }

    private Notification buildNotification(String title, String text, long since, boolean done,
                                           String state, int todoDone, int todoTotal, PendingIntent open) {
        int color = statusColor(state);
        boolean okDone = done && !"error".equals(state);
        String mode = iconMode();
        String iconName = stateIconName(state, done, mode);
        int fallbackRes = okDone ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_notify_chat;
        int appRes = iconRes(ctx, iconName, iconRes(ctx, "ic_work_island", 0));
        int smallRes = appRes != 0 ? appRes : fallbackRes;
        boolean useRing = shouldUseProgressRingIcon(mode, done, state, todoTotal);
        Icon smallIconObj = useRing ? createProgressRingIcon(todoDone, todoTotal) : null;
        String chip = shortChip(title, todoDone, todoTotal, done);
        String displayTitle = formatDisplayTitle(title, todoDone, todoTotal, done);

        Notification.Builder b = new Notification.Builder(ctx, CH_ISLAND)
            .setContentTitle(displayTitle)
            .setContentText(text.isEmpty() ? displayTitle : text)
            .setColor(color)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setTimeoutAfter(done ? 8000L : 30 * 60_000L)
            .setShowWhen(true)
            .setWhen(since > 0 ? since : System.currentTimeMillis())
            .setUsesChronometer(!done && !"error".equals(state) && since > 0);
        if (smallIconObj != null) b.setSmallIcon(smallIconObj);
        else b.setSmallIcon(smallRes);

        if (open != null) {
            b.setContentIntent(open);
            // 卡片本身点击即直达会话，仅在等待确认态展示醒目的快捷按钮，避免普通运行态渲染冗余全宽描边按钮
            if (shouldShowActionButton(state, done)) {
                b.addAction(new Notification.Action.Builder((Icon) null, Tr.t("去确认"), open).build());
            }
        }

        boolean promotedRequested = Build.VERSION.SDK_INT >= 36 && systemIslandOn();
        boolean styled = false;
        if (promotedRequested) {
            if (Build.VERSION.SDK_INT >= 37 && WorkIslandLiveApi.supportsMetricStyle()) {
                List<WorkIslandMetrics.MetricSpec> specs = WorkIslandMetrics.buildSpecs(
                    title, text, since, done, state, todoDone, todoTotal);
                if (WorkIslandLiveApi.applyMetricStyle(b, specs, since)) {
                    styled = true;
                    b.setContentTitle(WorkIslandMetrics.headerTitle(title, state, done, todoTotal));
                    if (WorkIslandMetrics.hasActiveStopwatch(specs, since) && WorkIslandLiveApi.supportsMetricStopwatch()) {
                        b.setShowWhen(false).setUsesChronometer(false);
                    }
                }
            }
            if (!styled) {
                styled = WorkIslandLiveApi.applyProgressStyle(b, done, todoDone, todoTotal, color);
            }
            WorkIslandLiveApi.applyPromoted(b, chip);
        }
        if (!styled) {
            if (done) b.setProgress(0, 0, false);
            else if (todoTotal > 0) b.setProgress(todoTotal, todoDone, false);
            else b.setProgress(0, 0, true);
        }
        return b.build();
    }

    /** 纯 JVM 可测：按当前状态与用户所选图标模式（action / ring / classic）返回专属矢量资源名。 */
    static String stateIconName(String state, boolean done, String iconMode) {
        String st = state == null ? "" : state;
        if (done) return "error".equals(st) ? "ic_work_error" : "ic_work_done";
        if ("classic".equals(iconMode)) {
            return "error".equals(st) ? "ic_work_error" : "ic_work_island";
        }
        switch (st) {
            case "thinking": return "ic_work_thinking";
            case "searching": return "ic_work_searching";
            case "reading": return "ic_work_reading";
            case "writing": return "ic_work_writing";
            case "running": return "ic_work_running";
            case "planning": return "ic_work_planning";
            case "subtask": return "ic_work_subtask";
            case "waiting": return "ic_work_waiting";
            case "error": return "ic_work_error";
            case "done": return "ic_work_done";
            default: return "ic_work_island";
        }
    }

    /** 纯 JVM 可测：进度环模式下有步骤进度且非紧急等待/报错态时，左侧小图标切换为动态进度圆环。 */
    static boolean shouldUseProgressRingIcon(String iconMode, boolean done, String state, int todoTotal) {
        return "ring".equals(iconMode) && !done && todoTotal > 0
            && !"waiting".equals(state) && !"error".equals(state);
    }

    /** 纯 JVM 可测：动态进度环扫掠角度（42°–360°，避免 0/3 时空环不可见）。 */
    static float progressRingSweep(int todoDone, int todoTotal) {
        if (todoTotal <= 0) return 0f;
        int d = Math.max(0, Math.min(todoDone, todoTotal));
        return Math.max(42f, 360f * d / (float) todoTotal);
    }

    /** 生成纯白高对比动态圆环 Icon（96×96px），直接喂给 Android 16/17 原生灵动胶囊小图标槽。 */
    private Icon createProgressRingIcon(int todoDone, int todoTotal) {
        try {
            final int size = 96;
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            float stroke = 12f;
            float inset = stroke * 0.5f + 8f;
            RectF rect = new RectF(inset, inset, size - inset, size - inset);
            Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
            track.setStyle(Paint.Style.STROKE);
            track.setStrokeWidth(stroke);
            track.setColor(ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_RING_TRACK);
            c.drawOval(rect, track);

            Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
            arc.setStyle(Paint.Style.STROKE);
            arc.setStrokeWidth(stroke);
            arc.setStrokeCap(Paint.Cap.ROUND);
            arc.setColor(ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_RING_ARC);
            c.drawArc(rect, -90f, progressRingSweep(todoDone, todoTotal), false, arc);
            return Icon.createWithBitmap(bmp);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** 纯 JVM 可测：展开卡片标题以空格衔接进度，避免中圆点与系统时间分隔点撞车。 */
    static String formatDisplayTitle(String title, int todoDone, int todoTotal, boolean done) {
        String base = sanitizeText(title);
        if (!done && todoTotal > 0) {
            String prog = Math.max(0, Math.min(todoDone, todoTotal)) + "/" + todoTotal;
            if (!base.contains(prog)) {
                return base.isEmpty() ? prog : (base + " " + prog);
            }
        }
        return base;
    }

    /** 纯 JVM 可测：仅在待用户确认态展示底部快捷按钮；普通进行态与完成态点整卡即可直达会话。 */
    static boolean shouldShowActionButton(String state, boolean done) {
        return !done && "waiting".equals(state);
    }

    /** 纯 JVM 可测：进度条总长度（完成态保底 100；进行态有清单取 todoTotal；无清单返回 0 表示不确定进度）。 */
    static int progressMax(boolean done, int todoTotal) {
        if (done) return todoTotal > 0 ? todoTotal : 100;
        return Math.max(0, todoTotal);
    }

    /** 纯 JVM 可测：进度条当前值（完成态满格；进行态夹在 0..todoTotal 区间内）。 */
    static int progressValue(boolean done, int todoDone, int todoTotal) {
        int max = progressMax(done, todoTotal);
        if (max <= 0) return 0;
        return done ? max : Math.max(0, Math.min(max, todoDone));
    }

    /** 按名字查应用内 drawable 资源（避免在独立 javac 单测里强依赖 R.java），缺失时回退系统图标 */
    static int iconRes(Context ctx, String name, int fallback) {
        if (ctx != null) {
            try {
                int id = ctx.getResources().getIdentifier(name, "drawable", ctx.getPackageName());
                if (id != 0) return id;
            } catch (RuntimeException ignored) {
                // 资源查不到时直接回退系统图标
            }
        }
        return fallback;
    }

    /**
     * 胶囊折叠态短标签（Android 16/17 setShortCriticalText，系统状态栏芯片上限约 96dp / ≤7 字符）：
     * 严格控制视觉宽度预算，优先完整保留进度数字（如 2/3），避免超宽时被系统直接丢弃文字只留图标。
     */
    static String shortChip(String title, int todoDone, int todoTotal, boolean done) {
        final float maxUnits = 9.5f;
        String base = sanitizeText(title);
        if (base.isEmpty()) base = done ? "Done" : "Working";
        String prog = (!done && todoTotal > 0) ? (Math.min(todoDone, todoTotal) + "/" + todoTotal) : "";
        if (!prog.isEmpty() && !base.contains(prog)) {
            String withSpace = base + " " + prog;
            if (chipUnits(withSpace) <= maxUnits) return withSpace;
            String tight = base + prog;
            if (chipUnits(tight) <= maxUnits) return tight;
            float remain = maxUnits - chipUnits(prog) - 1.5f;
            if (remain >= 2.4f) return clipByUnits(base, remain) + " " + prog;
            return prog;
        }
        return chipUnits(base) <= maxUnits ? base : clipByUnits(base, maxUnits);
    }

    /** 去除换行/控制符与双向覆写字符（Bidi RLO/Isolate），避免工作岛胶囊伪装文字或断行。 */
    static String sanitizeText(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\n' || cp == '\r' || cp == '\t') { sb.append(' '); continue; }
            if (cp < 0x20 || cp == 0x7F || (cp >= 0x202A && cp <= 0x202E)
                    || (cp >= 0x2066 && cp <= 0x2069) || cp == 0x200E || cp == 0x200F || cp == 0x061C) {
                continue;
            }
            sb.appendCodePoint(cp);
        }
        return sb.toString().trim();
    }

    private static float chipUnits(String s) {
        float u = 0f;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == ' ') u += 0.5f;
            else if (cp > 0x7F) u += 1.6f;
            else u += 1.0f;
        }
        return u;
    }

    private static String clipByUnits(String s, float limit) {
        float u = 0f;
        float ellip = 1.0f;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            float cu = cp == ' ' ? 0.5f : (cp > 0x7F ? 1.6f : 1.0f);
            if (u + cu + ellip > limit) break;
            sb.appendCodePoint(cp);
            u += cu;
            i += Character.charCount(cp);
        }
        String out = sb.toString().trim();
        if (out.isEmpty()) {
            int first = s.codePointAt(0);
            return new String(Character.toChars(first));
        }
        return out + "…";
    }

    static int statusColor(String state) {
        if ("waiting".equals(state)) return COLOR_WAITING;
        if ("done".equals(state)) return COLOR_DONE;
        if ("error".equals(state)) return COLOR_ERROR;
        return COLOR_WORKING;
    }

    private static String clip(String s, int n) {
        s = sanitizeText(s);
        if (s.length() <= n) return s;
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int cc = Character.charCount(cp);
            if (sb.length() + cc > n - 1) break;
            sb.appendCodePoint(cp);
            i += cc;
        }
        return sb + "…";
    }
}
