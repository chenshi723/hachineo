package ha.chi.neo.ui.net;

import android.content.Context;
import android.net.Uri;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SchedModels;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 原生定时任务整页网络客户端（零 View / WebView 依赖）。
 * 覆盖 /api/sched 全部读写接口，以及任务表单所需的 /api/projects 与 /api/models（含 browse）。
 */
public final class NativeSchedClient {
    private static final int TIMEOUT_GET_MS = 10_000;
    private static final int TIMEOUT_WRITE_MS = 12_000;
    private static final int TIMEOUT_RUN_MS = 15_000;
    private static final int TIMEOUT_PREVIEW_MS = 8_000;
    private static final int TIMEOUT_MODELS_MS = 15_000;

    public record ListResult(boolean ok, SchedModels.SchedList data, String error) {}
    public record DetailResult(boolean ok, int statusCode, SchedModels.TaskDetail detail, String error) {}
    public record TaskResult(boolean ok, SchedModels.SchedTask task, String error) {}
    public record RunResult(boolean ok, boolean queued, String runId, String error) {}
    public record PreviewResult(boolean ok, SchedModels.PreviewResult preview, String error) {}
    public record OpResult(boolean ok, String error) {}
    public record ProjectsResult(boolean ok, List<SchedModels.ProjectBrief> projects, String error) {}
    public record ModelsResult(boolean ok, SchedModels.ModelsSnapshot snapshot, String error) {}

    private NativeSchedClient() {}

    public static ListResult fetchSchedList(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/sched", TIMEOUT_GET_MS);
        return res.ok() ? parseListBody(res.body()) : new ListResult(false, null, errOf(res));
    }

    public static DetailResult fetchSchedDetail(Context ctx, String id) {
        if (id == null || id.isEmpty()) return new DetailResult(false, 400, null, "empty task id");
        String path = "/api/sched/" + Uri.encode(id);
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path, TIMEOUT_GET_MS);
        return res.ok() ? parseDetailBody(res.body(), res.statusCode())
            : new DetailResult(false, res.statusCode(), null, errOf(res));
    }

    public static TaskResult createTask(Context ctx, Map<String, Object> body) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/sched", body, TIMEOUT_WRITE_MS);
        return res.ok() ? parseTaskBody(res.body()) : new TaskResult(false, null, errOf(res));
    }

    public static TaskResult updateTask(Context ctx, String id, Map<String, Object> body) {
        if (id == null || id.isEmpty()) return new TaskResult(false, null, "empty task id");
        String path = "/api/sched/" + Uri.encode(id);
        DevBridgeClient.FetchResult res = DevBridgeClient.patchJsonWithAutoRefresh(ctx, path, body, TIMEOUT_WRITE_MS);
        return res.ok() ? parseTaskBody(res.body()) : new TaskResult(false, null, errOf(res));
    }

    public static OpResult deleteTask(Context ctx, String id) {
        if (id == null || id.isEmpty()) return new OpResult(false, "empty task id");
        String path = "/api/sched/" + Uri.encode(id);
        DevBridgeClient.FetchResult res = DevBridgeClient.deleteWithAutoRefresh(ctx, path);
        return res.ok() ? new OpResult(true, "") : new OpResult(false, errOf(res));
    }

    public static TaskResult toggleTask(Context ctx, String id, boolean on) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("on", on);
        return updateTask(ctx, id, body);
    }

    public static TaskResult pauseTask(Context ctx, String id, String mode) {
        if (id == null || id.isEmpty()) return new TaskResult(false, null, "empty task id");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", mode == null ? "none" : mode);
        String path = "/api/sched/" + Uri.encode(id) + "/pause";
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, path, body, TIMEOUT_WRITE_MS);
        return res.ok() ? parseTaskBody(res.body()) : new TaskResult(false, null, errOf(res));
    }

    public static RunResult runTaskNow(Context ctx, String id, boolean trial) {
        if (id == null || id.isEmpty()) return new RunResult(false, false, "", "empty task id");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("trial", trial);
        String path = "/api/sched/" + Uri.encode(id) + "/run";
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, path, body, TIMEOUT_RUN_MS);
        return res.ok() ? parseRunBody(res.body()) : new RunResult(false, false, "", errOf(res));
    }

    public static OpResult handleMissed(Context ctx, String taskId, long at, String act) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("taskId", taskId == null ? "" : taskId);
        body.put("at", at);
        body.put("act", act == null ? "skip" : act);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/sched/missed", body, TIMEOUT_WRITE_MS);
        return res.ok() ? new OpResult(true, "") : new OpResult(false, errOf(res));
    }

    public static OpResult updateBudget(Context ctx, double daily) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("daily", Double.isFinite(daily) ? Math.max(0.0, daily) : 0.0);
        DevBridgeClient.FetchResult res = DevBridgeClient.putJsonWithAutoRefresh(ctx, "/api/sched/budget", body, TIMEOUT_WRITE_MS);
        return res.ok() ? new OpResult(true, "") : new OpResult(false, errOf(res));
    }

    public static OpResult setAllowLogin(Context ctx, boolean on) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("on", on);
        DevBridgeClient.FetchResult res = DevBridgeClient.putJsonWithAutoRefresh(ctx, "/api/sched/allow-login", body, TIMEOUT_WRITE_MS);
        return res.ok() ? new OpResult(true, "") : new OpResult(false, errOf(res));
    }

    public static PreviewResult previewFreq(Context ctx, Map<String, Object> freqMap) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("freq", freqMap == null ? Map.of() : freqMap);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/sched/preview", body, TIMEOUT_PREVIEW_MS);
        return res.ok() ? parsePreviewBody(res.body()) : new PreviewResult(false, null, errOf(res));
    }

    public static ProjectsResult fetchProjects(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/projects", TIMEOUT_GET_MS);
        return res.ok() ? parseProjectsBody(res.body()) : new ProjectsResult(false, List.of(), errOf(res));
    }

    public static ModelsResult fetchModels(Context ctx, String browseProviderId) {
        String path = (browseProviderId == null || browseProviderId.isEmpty())
            ? "/api/models"
            : "/api/models?browse=" + Uri.encode(browseProviderId);
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path, TIMEOUT_MODELS_MS);
        return res.ok() ? parseModelsBody(res.body()) : new ModelsResult(false, null, errOf(res));
    }

    /** 纯 JVM 可测解析：/api/sched 列表响应体。 */
    public static ListResult parseListBody(String body) {
        try {
            return new ListResult(true, SchedModels.parseSchedList(body), "");
        } catch (Exception e) {
            return new ListResult(false, null, parseErr(e));
        }
    }

    /** 纯 JVM 可测解析：/api/sched/:id 详情响应体。 */
    public static DetailResult parseDetailBody(String body, int statusCode) {
        try {
            return new DetailResult(true, statusCode, SchedModels.parseTaskDetail(body), "");
        } catch (Exception e) {
            return new DetailResult(false, statusCode, null, parseErr(e));
        }
    }

    /** 纯 JVM 可测解析：单任务写操作响应体。 */
    public static TaskResult parseTaskBody(String body) {
        try {
            return new TaskResult(true, SchedModels.parseTaskResponse(body), "");
        } catch (Exception e) {
            return new TaskResult(false, null, parseErr(e));
        }
    }

    /** 纯 JVM 可测解析：/api/sched/:id/run 响应体。 */
    public static RunResult parseRunBody(String body) {
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(body));
            boolean ok = MiniJson.bool(m, "ok", false);
            boolean queued = MiniJson.bool(m, "queued", false);
            String runId = MiniJson.str(m, "id", "");
            String err = MiniJson.str(m, "error", "");
            return new RunResult(ok, queued, runId, err);
        } catch (Exception e) {
            return new RunResult(false, false, "", parseErr(e));
        }
    }

    /** 纯 JVM 可测解析：/api/sched/preview 响应体。 */
    public static PreviewResult parsePreviewBody(String body) {
        try {
            return new PreviewResult(true, SchedModels.parsePreview(body), "");
        } catch (Exception e) {
            return new PreviewResult(false, null, parseErr(e));
        }
    }

    /** 纯 JVM 可测解析：/api/projects 响应体。 */
    public static ProjectsResult parseProjectsBody(String body) {
        try {
            return new ProjectsResult(true, SchedModels.parseProjects(body), "");
        } catch (Exception e) {
            return new ProjectsResult(false, List.of(), parseErr(e));
        }
    }

    /** 纯 JVM 可测解析：/api/models 响应体。 */
    public static ModelsResult parseModelsBody(String body) {
        try {
            return new ModelsResult(true, SchedModels.parseModels(body), "");
        } catch (Exception e) {
            return new ModelsResult(false, null, parseErr(e));
        }
    }

    private static String errOf(DevBridgeClient.FetchResult res) {
        return res == null || res.error() == null || res.error().isEmpty() ? "?" : res.error();
    }

    private static String parseErr(Exception e) {
        return e.getMessage() == null || e.getMessage().isEmpty() ? "parse error" : e.getMessage();
    }

    // ── 本地化排期 / 时间 / 费用 / 详情 KV 文案（零 View/WebView 依赖） ──

    public static boolean isZhLang() { String l = NativeHostBridge.lang(); return l == null || l.isEmpty() || l.startsWith("zh"); }
    public static boolean isEnLang() { String l = NativeHostBridge.lang(); return l != null && l.startsWith("en"); }
    private static Locale curLocale() { String l = NativeHostBridge.lang(); return (l == null || l.isEmpty()) ? Locale.getDefault() : Locale.forLanguageTag(l); }

    public static String dayShort(int isoDay) {
        Calendar cal = Calendar.getInstance(); cal.set(2024, Calendar.JANUARY, 7 + (isoDay % 7), 12, 0, 0);
        String s = new SimpleDateFormat("EEE", curLocale()).format(cal.getTime());
        return isZhLang() ? s.replaceFirst("^(周|週|星期)", "") : s;
    }

    public static String freqText(SchedModels.Freq f) {
        String l = NativeHostBridge.lang();
        String join = (l == null || l.isEmpty() || l.startsWith("zh") || l.startsWith("ja")) ? "、" : ", ";
        return SchedModels.formatFreq(f, NativeHostBridge::f, NativeSchedClient::dayShort, join);
    }

    public static String whenText(long ms) {
        if (ms <= 0L) return "—";
        Calendar d = Calendar.getInstance(), d0 = Calendar.getInstance(); d.setTimeInMillis(ms);
        String hm = String.format(Locale.US, "%02d:%02d", d.get(Calendar.HOUR_OF_DAY), d.get(Calendar.MINUTE));
        d0.set(Calendar.HOUR_OF_DAY, 0); d0.set(Calendar.MINUTE, 0); d0.set(Calendar.SECOND, 0); d0.set(Calendar.MILLISECOND, 0);
        Calendar dd = (Calendar) d.clone(); dd.set(Calendar.HOUR_OF_DAY, 0); dd.set(Calendar.MINUTE, 0); dd.set(Calendar.SECOND, 0); dd.set(Calendar.MILLISECOND, 0);
        long diff = Math.round((dd.getTimeInMillis() - d0.getTimeInMillis()) / 86_400_000.0);
        if (diff == 0L) return NativeHostBridge.f("今天 {0}", hm);
        if (diff == 1L) return NativeHostBridge.f("明天 {0}", hm);
        if (diff == -1L) return NativeHostBridge.f("昨天 {0}", hm);
        return (d.get(Calendar.MONTH) + 1) + "-" + d.get(Calendar.DAY_OF_MONTH) + " " + new SimpleDateFormat("EEE", curLocale()).format(d.getTime()) + " " + hm;
    }

    public static String costText(double usd, double fxRate) { return SchedModels.formatCost(usd, fxRate, isZhLang()); }

    public static String durText(long ms) {
        if (ms <= 0L) return "—";
        if (ms < 60_000L) return NativeHostBridge.f("{0} 秒", Math.round(ms / 1000.0));
        long m = ms / 60_000L, s = Math.round((ms % 60_000L) / 1000.0);
        if (s >= 60L) { m++; s = 0L; }
        return NativeHostBridge.f("{0} 分 {1} 秒", m, String.format(Locale.US, "%02d", s));
    }

    public static String pauseLabel(String m) {
        return switch (m) {
            case "skip" -> NativeHostBridge.t("跳过下一次"); case "1d" -> NativeHostBridge.t("暂停 1 天");
            case "1w" -> NativeHostBridge.t("暂停 1 周"); case "until" -> NativeHostBridge.t("暂停中");
            default -> NativeHostBridge.t("不暂停");
        };
    }

    public static String tomorrowYmd() {
        Calendar c = Calendar.getInstance(); c.add(Calendar.DAY_OF_MONTH, 1);
        return String.format(Locale.US, "%04d-%02d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    public static int[] parseHm(String s) {
        String[] p = (s == null ? "09:00" : s).split(":");
        return new int[]{ Math.max(0, Math.min(23, parseIntOr(p[0], 9))), p.length > 1 ? Math.max(0, Math.min(59, parseIntOr(p[1], 0))) : 0 };
    }
    public static int parseIntOr(String s, int def) { try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { /* 非法整数回退默认 */ return def; } }
    public static double parseDblOr(String s, double def) {
        try {
            double v = Double.parseDouble(s);
            return Double.isFinite(v) ? v : def;
        } catch (NumberFormatException ignored) {
            /* 非法浮点回退默认 */
            return def;
        }
    }
    public static String monthDayLbl(String d) { return "last".equals(d) ? NativeHostBridge.t("最后一天") : NativeHostBridge.f("{0} 号", d); }
    public static String minLbl(int m) {
        if (m < 60) return NativeHostBridge.f("{0} 分钟", m);
        if (m % 60 == 0) return NativeHostBridge.f("{0} 小时", m / 60);
        if (m % 60 == 30) return NativeHostBridge.f("{0} 小时", String.format(Locale.US, "%.1f", m / 60.0));
        return NativeHostBridge.f("{0} 分钟", m);
    }
    public static String retryLbl(int r) { return r == 0 ? NativeHostBridge.t("不重试") : (r == 1 ? NativeHostBridge.t("重试 1 次") : (r == 2 ? NativeHostBridge.t("重试 2 次") : NativeHostBridge.f("重试 {0} 次", r))); }
    public static String missedLbl(String k) { return "run".equals(k) ? NativeHostBridge.t("开机后立刻补跑一次") : ("skip".equals(k) ? NativeHostBridge.t("跳过") : NativeHostBridge.t("下次打开问我")); }
    public static String notifyLbl(String k) {
        return switch (k) {
            case "fail" -> NativeHostBridge.t("只在失败时");
            case "found" -> NativeHostBridge.t("只在有发现时");
            case "none" -> NativeHostBridge.t("不通知");
            default -> NativeHostBridge.t("每次都通知");
        };
    }
    public static String costOptLbl(double c, double fx) { return c <= 0.0 ? NativeHostBridge.t("不限") : costText(c, fx); }

    public static List<String[]> monthDayOpts(String cur) {
        List<String[]> o = new ArrayList<>(); boolean has = "last".equals(cur);
        for (int i = 1; i <= 28; i++) { String v = String.valueOf(i); if (v.equals(cur)) has = true; o.add(new String[]{v, NativeHostBridge.f("{0} 号", i)}); }
        o.add(new String[]{"last", NativeHostBridge.t("最后一天")}); if (!has) o.add(new String[]{cur, monthDayLbl(cur)}); return o;
    }
    public static List<String[]> hourOpts(int cur) {
        int[] ps = { 1, 2, 3, 4, 6, 8, 12 }; List<String[]> o = new ArrayList<>(); boolean has = false;
        for (int h : ps) { if (h == cur) has = true; o.add(new String[]{String.valueOf(h), String.valueOf(h)}); }
        if (!has) o.add(new String[]{String.valueOf(cur), String.valueOf(cur)}); return o;
    }
    public static List<String[]> batOpts() {
        int[] ps = { 0, 15, 30, 50 }; List<String[]> o = new ArrayList<>();
        for (int v : ps) o.add(new String[]{String.valueOf(v), v == 0 ? NativeHostBridge.t("不管") : (v + "%")}); return o;
    }
    public static List<String[]> costOpts(double cur, double fx) {
        double[] ps = { 0.0, 0.1, 0.3, 0.5, 1.0, 2.0, 5.0 }; List<String[]> o = new ArrayList<>(); boolean has = false;
        for (double c : ps) { if (Math.abs(c - cur) < 1e-6) has = true; o.add(new String[]{String.valueOf(c), costOptLbl(c, fx)}); }
        if (!has) o.add(new String[]{String.valueOf(cur), costOptLbl(cur, fx)}); return o;
    }
    public static List<String[]> minOpts(int cur) {
        int[] ps = { 5, 15, 30, 60, 90, 180 }; List<String[]> o = new ArrayList<>(); boolean has = false;
        for (int m : ps) { if (m == cur) has = true; o.add(new String[]{String.valueOf(m), minLbl(m)}); }
        if (!has) o.add(new String[]{String.valueOf(cur), minLbl(cur)}); return o;
    }
    public static List<String[]> retryOpts(int cur) {
        List<String[]> o = new ArrayList<>(); for (int r = 0; r <= 2; r++) o.add(new String[]{String.valueOf(r), retryLbl(r)});
        if (cur > 2) o.add(new String[]{String.valueOf(cur), retryLbl(cur)}); return o;
    }

    public static String[][] buildKvPairs(SchedModels.SchedTask x, SchedModels.ProjectBrief p, double fx) {
        return buildKvPairs(x, p, fx, true);
    }

    public static String[][] buildKvPairs(SchedModels.SchedTask x, SchedModels.ProjectBrief p, double fx, boolean projectsLoaded) {
        boolean warn = p == null && !x.projectId().isEmpty() && projectsLoaded;
        String where = p != null ? p.name()
            : (warn ? NativeHostBridge.t("项目已删除：到点会跳过，编辑任务重新选个项目")
            : (!x.projectId().isEmpty() ? NativeHostBridge.t("加载中…") : NativeHostBridge.t("工作区")));
        String sess = ("same".equals(x.session()) ? NativeHostBridge.t("接着同一个对话（带着上次的上下文）") : NativeHostBridge.t("每次新开一个对话"))
            + ("same".equals(x.session()) && !x.lostSid().isEmpty() ? " " + NativeHostBridge.t("原来接着的对话已经删了，下次新开一个") : "");
        String permBase = "proj".equals(x.perm()) ? NativeHostBridge.t("可以改项目目录里的文件")
            : ("custom".equals(x.perm()) ? NativeHostBridge.f("只允许：{0}", x.tools().isEmpty() ? "—" : x.tools()) : NativeHostBridge.t("只读"));
        List<String> conds = new ArrayList<>(3);
        if (x.cond().wifi()) conds.add(NativeHostBridge.t("只在 Wi-Fi 下"));
        if (x.cond().charging()) conds.add(NativeHostBridge.t("只在充电时"));
        if (x.cond().battery() > 0) conds.add(NativeHostBridge.f("电量低于 {0}% 跳过", x.cond().battery()));
        String busy = "skip".equals(x.busy()) ? NativeHostBridge.t("跳过这次") : ("run".equals(x.busy()) ? NativeHostBridge.t("照跑（占一个并行名额）") : NativeHostBridge.t("排队等它跑完"));
        String miss = "run".equals(x.missed()) ? NativeHostBridge.t("开机后立刻补跑一次") : ("skip".equals(x.missed()) ? NativeHostBridge.t("跳过") : NativeHostBridge.t("下次打开问我"));
        String not = "fail".equals(x.notifyMode()) ? NativeHostBridge.t("只在失败时") : ("none".equals(x.notifyMode()) ? NativeHostBridge.t("不通知")
            : ("found".equals(x.notifyMode()) ? NativeHostBridge.f("只在有发现时（回复不是「{0}」）", x.quiet().isEmpty() ? "—" : x.quiet()) : NativeHostBridge.t("每次都通知")));
        String until = "once".equals(x.freq().kind()) ? NativeHostBridge.t("跑完自动关")
            : ("date".equals(x.until().kind()) && !x.until().date().isEmpty() ? NativeHostBridge.f("到 {0} 为止", x.until().date())
            : ("count".equals(x.until().kind()) ? NativeHostBridge.f("跑满 {0} 次就关（已跑 {1} 次）", Math.max(1, x.until().count()), x.runsDone()) : NativeHostBridge.t("一直有效")));
        return new String[][] {
            { NativeHostBridge.t("在哪"), where }, { NativeHostBridge.t("会话"), sess },
            { NativeHostBridge.t("型号"), (x.model().isEmpty() ? NativeHostBridge.t("跟随项目 / 全局") : SchedModels.prettyModel(x.model())) + (x.effort().isEmpty() ? "" : " · " + x.effort()) },
            { NativeHostBridge.t("权限"), permBase + NativeHostBridge.t("；要问你的操作一律当作拒绝") },
            { NativeHostBridge.t("条件"), conds.isEmpty() ? NativeHostBridge.t("连着网就跑") : String.join(" · ", conds) },
            { NativeHostBridge.t("撞上别的对话"), busy },
            { NativeHostBridge.t("上限"), (x.limitCost() > 0.0 ? costText(x.limitCost(), fx) : NativeHostBridge.t("花费不限")) + " · " + NativeHostBridge.f("{0} 分钟", x.limitMin()) },
            { NativeHostBridge.t("失败"), x.retry() > 0 ? NativeHostBridge.f("重试 {0} 次", x.retry()) : NativeHostBridge.t("不重试") },
            { NativeHostBridge.t("错过"), miss }, { NativeHostBridge.t("通知"), not },
            { NativeHostBridge.t("结果存成对话"), NativeHostBridge.t(x.saveSession() ? "是" : "否") }, { NativeHostBridge.t("有效期"), until }
        };
    }
}
