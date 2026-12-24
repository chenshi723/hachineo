package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.IntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 定时任务纯 JVM 模型、编解码、表单校验与排期摘要（零 android.* / androidx.* / org.json.* 依赖）。 */
public final class SchedModels {
    private static final Pattern PRETTY_CLAUDE = Pattern.compile("^claude-(opus|sonnet|haiku|fable)-(\\d+)-(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEX_COLOR = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final List<String> DEFAULT_EFFORTS = List.of("low", "medium", "high", "xhigh");

    private SchedModels() {}

    public record Freq(String kind, String time, List<Integer> days, String day, int hours, String from, String to, String date, String cron) {
        public static final Freq DEFAULT = new Freq("daily", "09:00", List.of(1), "1", 2, "", "", "", "");
        public Freq {
            kind = normKind(kind); time = safe(time).isEmpty() ? "09:00" : safe(time); days = normDays(days); day = safe(day).isEmpty() ? "1" : safe(day);
            hours = hours >= 1 && hours <= 24 ? hours : 2; from = safe(from); to = safe(to); date = safe(date); cron = safe(cron);
        }
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>(); m.put("kind", kind);
            if ("daily".equals(kind) || "weekly".equals(kind) || "monthly".equals(kind) || "once".equals(kind)) m.put("time", time);
            if ("weekly".equals(kind)) m.put("days", new ArrayList<>(days));
            if ("monthly".equals(kind)) m.put("day", "last".equals(day) ? "last" : parseIntOr(day, 1));
            if ("every".equals(kind)) { m.put("hours", hours); m.put("from", from.isEmpty() ? "08:00" : from); m.put("to", to.isEmpty() ? "23:00" : to); }
            if ("once".equals(kind)) m.put("date", date);
            if ("cron".equals(kind)) m.put("cron", cron.trim());
            return m;
        }
    }
    public record Cond(boolean wifi, boolean charging, int battery) {
        public static final Cond DEFAULT = new Cond(false, false, 0);
        public Cond { battery = (battery == 15 || battery == 30 || battery == 50) ? battery : 0; }
    }
    public record Until(String kind, String date, int count) {
        public static final Until DEFAULT = new Until("ever", "", 10);
        public Until { kind = ("date".equals(kind) || "count".equals(kind)) ? kind : "ever"; date = safe(date); count = Math.max(0, count); }
    }
    public record LastRun(String st, long at, String msg, String sid) { public LastRun { st = safe(st); msg = safe(msg); sid = safe(sid); } }

    public record SchedTask(
        String id, String name, String prompt, String projectId, boolean on, long created, long nextAt, long lastFiredAt,
        int runsDone, long pausedUntil, boolean skipNext, long skipAt, String lastSid, String lostSid, Freq freq,
        String session, String perm, String tools, String model, String effort, String provider, Cond cond, String busy,
        double limitCost, int limitMin, int retry, String missed, String notifyMode, String quiet,
        boolean saveSession, boolean carryLast, Until until, LastRun last, int runsCount
    ) {
        public SchedTask {
            id = safe(id); name = safe(name); prompt = safe(prompt); projectId = safe(projectId);
            lastSid = safe(lastSid); lostSid = safe(lostSid); freq = freq == null ? Freq.DEFAULT : freq;
            session = "same".equals(session) ? "same" : "new";
            perm = ("proj".equals(perm) || "custom".equals(perm)) ? perm : "ro";
            tools = safe(tools); model = safe(model); effort = safe(effort); provider = safe(provider);
            cond = cond == null ? Cond.DEFAULT : cond; busy = ("skip".equals(busy) || "run".equals(busy)) ? busy : "queue";
            limitCost = Math.max(0.0, limitCost); limitMin = limitMin > 0 ? limitMin : 15; retry = Math.max(0, retry);
            missed = ("run".equals(missed) || "skip".equals(missed)) ? missed : "ask";
            notifyMode = ("fail".equals(notifyMode) || "found".equals(notifyMode) || "none".equals(notifyMode)) ? notifyMode : "all";
            quiet = safe(quiet); until = until == null ? Until.DEFAULT : until;
        }
        public String pauseMode(long nowMs) { return skipNext ? "skip" : (pausedUntil > nowMs ? "until" : "none"); }
        public String exportJson() { Map<String, Object> m = buildTaskPayload(TaskDraft.fromTask(this, ""), ""); m.put("on", on); return JsonWriter.stringify(m); }
    }
    public record MissedItem(String taskId, long at) { public MissedItem { taskId = safe(taskId); } }
    public record MonthStats(double cost, int runs, int ok, int err, int skip) { public static final MonthStats EMPTY = new MonthStats(0.0, 0, 0, 0, 0); }
    public record Budget(double daily, double today, MonthStats month) {
        public static final Budget EMPTY = new Budget(0.0, 0.0, MonthStats.EMPTY);
        public Budget { month = month == null ? MonthStats.EMPTY : month; }
    }
    public record SchedList(List<SchedTask> tasks, List<MissedItem> missed, List<String> sids, Budget budget, boolean allowLogin, Set<String> loginTasks, Set<String> running, double fxRate) {
        public static final SchedList EMPTY = new SchedList(List.of(), List.of(), List.of(), Budget.EMPTY, false, Set.of(), Set.of(), 0.0);
        public SchedList {
            tasks = tasks == null ? List.of() : List.copyOf(tasks); missed = missed == null ? List.of() : List.copyOf(missed);
            sids = sids == null ? List.of() : List.copyOf(sids); budget = budget == null ? Budget.EMPTY : budget;
            loginTasks = loginTasks == null ? Set.of() : Set.copyOf(loginTasks); running = running == null ? Set.of() : Set.copyOf(running);
        }
        public SchedTask findTask(String id) {
            if (id != null && !id.isEmpty()) for (SchedTask t : tasks) if (id.equals(t.id())) return t;
            return null;
        }
    }
    public record RunRecord(String taskId, long at, long scheduledAt, String runId, String st, String msg, String full, double cost, long dur, String sid, int attempt, boolean trial) {
        public RunRecord { taskId = safe(taskId); runId = safe(runId); st = safe(st); msg = safe(msg); full = safe(full); sid = safe(sid); }
        public String expandKey() { return at + ":" + attempt + ":" + full.hashCode(); }
    }
    public record TaskDetail(SchedTask task, List<RunRecord> runs, int runsTotal, boolean running) { public TaskDetail { runs = runs == null ? List.of() : List.copyOf(runs); } }
    public record PreviewResult(List<Long> nextRuns, String error) { public PreviewResult { nextRuns = nextRuns == null ? List.of() : List.copyOf(nextRuns); error = safe(error); } }
    public record ProjectBrief(String id, String name, String path, String color, String provider, boolean exists) {
        public ProjectBrief { id = safe(id); name = safe(name); path = safe(path); color = isHexColor(color) ? color : ""; provider = safe(provider); }
    }
    public record ProviderBrief(String id, String label, String labelEn, boolean login, boolean nativeModels, boolean usable, boolean hidden, String defaultModel) {
        public ProviderBrief { id = safe(id); label = safe(label); labelEn = safe(labelEn); defaultModel = safe(defaultModel); }
        public String displayLabel(boolean en) { return (en && !labelEn.isEmpty()) ? labelEn : (!label.isEmpty() ? label : id); }
    }
    public record ModelBrief(String id, String name) { public ModelBrief { id = safe(id); name = safe(name); } }
    public record ModelsSnapshot(List<ModelBrief> models, String provider, String listProvider, String globalProvider, List<ProviderBrief> providers, List<String> effortLevels) {
        public static final ModelsSnapshot EMPTY = new ModelsSnapshot(List.of(), "", "", "", List.of(), DEFAULT_EFFORTS);
        public ModelsSnapshot {
            models = models == null ? List.of() : List.copyOf(models); provider = safe(provider); listProvider = safe(listProvider);
            globalProvider = safe(globalProvider); providers = providers == null ? List.of() : List.copyOf(providers);
            effortLevels = (effortLevels == null || effortLevels.isEmpty()) ? DEFAULT_EFFORTS : List.copyOf(effortLevels);
        }
    }

    public record TaskDraft(
        String name, String prompt, String projectId, Freq freq, String session, String perm, String tools, String model,
        String effort, String provider, Cond cond, String busy, double limitCost, int limitMin, int retry,
        String missed, String notifyMode, String quiet, boolean saveSession, boolean carryLast, Until until
    ) {
        public static TaskDraft fromTask(SchedTask t, String tomorrowYmd) {
            String defDate = safe(tomorrowYmd);
            if (t == null) {
                return new TaskDraft("", "", "", new Freq("daily", "09:00", List.of(1), "1", 2, "08:00", "23:00", defDate, "30 8 * * 1-5"),
                    "new", "ro", "", "", "", "", Cond.DEFAULT, "queue", 0.0, 15, 0, "ask", "all", "", true, false, Until.DEFAULT);
            }
            Freq f = t.freq();
            Freq formFreq = new Freq(f.kind(), f.time(), f.days().isEmpty() ? List.of(1) : f.days(), f.day(),
                f.hours(), f.from().isEmpty() ? "08:00" : f.from(), f.to().isEmpty() ? "23:00" : f.to(),
                f.date().isEmpty() ? defDate : f.date(), f.cron().isEmpty() ? "30 8 * * 1-5" : f.cron());
            Until u = new Until(t.until().kind(), t.until().date(), t.until().count() > 0 ? t.until().count() : 10);
            return new TaskDraft(t.name(), t.prompt(), t.projectId(), formFreq, t.session(), t.perm(), t.tools(), t.model(),
                t.effort(), t.provider(), t.cond(), t.busy(), t.limitCost(), t.limitMin(), t.retry(), t.missed(), t.notifyMode(),
                t.quiet(), t.saveSession(), t.carryLast(), u);
        }
    }

    public static Map<String, Object> buildTaskPayload(TaskDraft d, String preservedDeletedProjectId) {
        Map<String, Object> m = new LinkedHashMap<>(), cond = new LinkedHashMap<>(), u = new LinkedHashMap<>();
        m.put("name", safe(d.name()).trim()); m.put("prompt", safe(d.prompt()).trim());
        String pid = safe(d.projectId());
        if (!(preservedDeletedProjectId != null && !preservedDeletedProjectId.isEmpty() && preservedDeletedProjectId.equals(pid))) m.put("projectId", pid.isEmpty() ? null : pid);
        m.put("freq", d.freq().toMap()); m.put("session", d.session()); m.put("perm", d.perm());
        m.put("tools", safe(d.tools()).trim()); m.put("model", safe(d.model())); m.put("effort", safe(d.effort())); m.put("provider", safe(d.provider()));
        cond.put("wifi", d.cond().wifi()); cond.put("charging", d.cond().charging()); cond.put("battery", d.cond().battery()); m.put("cond", cond);
        m.put("busy", d.busy()); m.put("limitCost", d.limitCost()); m.put("limitMin", d.limitMin()); m.put("retry", d.retry());
        m.put("missed", d.missed()); m.put("notify", d.notifyMode()); m.put("quiet", safe(d.quiet()).trim());
        m.put("saveSession", d.saveSession()); m.put("carryLast", d.carryLast());
        u.put("kind", d.until().kind()); u.put("date", d.until().date()); u.put("count", d.until().count()); m.put("until", u);
        return m;
    }
    public static boolean isDirty(TaskDraft initial, TaskDraft current) { return !Objects.equals(initial, current); }
    public static String validateDraft(TaskDraft d, boolean modelsLoading) {
        if ("count".equals(d.until().kind()) && d.until().count() < 1) return "次数至少填 1";
        if ("date".equals(d.until().kind()) && d.until().date().isEmpty()) return "到期日要填一个日期";
        if (safe(d.name()).trim().isEmpty() || safe(d.prompt()).trim().isEmpty()) return "名称和要做的事都要填";
        if (modelsLoading) return "型号清单还在加载，稍等再保存";
        if ("weekly".equals(d.freq().kind()) && d.freq().days().isEmpty()) return "每周至少挑一天";
        if ("found".equals(d.notifyMode()) && safe(d.quiet()).trim().isEmpty()) return "「只在有发现时」要填没发现时它回的那句话";
        return "";
    }
    public static String formatFreq(Freq f, BiFunction<String, Object[], String> fmt, IntFunction<String> dayShort, String dayJoin) {
        Freq fq = f == null ? Freq.DEFAULT : f; String tm = fq.time().isEmpty() ? "09:00" : fq.time();
        return switch (fq.kind()) {
            case "daily" -> fmt.apply("每天 {0}", new Object[]{ tm });
            case "weekly" -> {
                List<Integer> ds = fq.days();
                if (ds.size() == 7) yield fmt.apply("每天 {0}", new Object[]{ tm });
                if (ds.equals(List.of(1, 2, 3, 4, 5))) yield fmt.apply("工作日 {0}", new Object[]{ tm });
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < ds.size(); i++) { if (i > 0) sb.append(dayJoin); sb.append(dayShort.apply(ds.get(i))); }
                yield fmt.apply("每周{0} {1}", new Object[]{ sb.toString(), tm });
            }
            case "monthly" -> "last".equals(fq.day()) ? fmt.apply("每月最后一天 {0}", new Object[]{ tm }) : fmt.apply("每月 {0} 号 {1}", new Object[]{ fq.day(), tm });
            case "every" -> fmt.apply("每隔 {0} 小时（{1}–{2}）", new Object[]{ fq.hours(), fq.from().isEmpty() ? "00:00" : fq.from(), fq.to().isEmpty() ? "23:59" : fq.to() });
            case "once" -> fmt.apply("仅一次 · {0} {1}", new Object[]{ fq.date(), tm });
            case "cron" -> "cron " + fq.cron();
            default -> "";
        };
    }
    public static String formatCost(double usd, double fxRate, boolean zhLang) {
        boolean approx = zhLang && fxRate > 0.0; double v = approx ? usd * fxRate : usd;
        return (approx ? "≈ ¥" : "$") + (Math.abs(v) < 1.0 ? trimSmallDecimals(v) : String.format(Locale.US, "%.2f", v));
    }
    public static String prettyModel(String name) {
        String s = safe(name); Matcher m = PRETTY_CLAUDE.matcher(s);
        if (!m.find()) return s;
        String fam = m.group(1); return Character.toUpperCase(fam.charAt(0)) + fam.substring(1).toLowerCase(Locale.ROOT) + " " + m.group(2) + "." + m.group(3);
    }
    public static boolean isHexColor(String c) { return c != null && HEX_COLOR.matcher(c).matches(); }

    public static SchedList parseSchedList(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<SchedTask> tasks = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("tasks"))) { Map<String, Object> tm = MiniJson.asObj(o); if (!MiniJson.str(tm, "id", "").isEmpty()) tasks.add(parseTaskObj(tm)); }
        List<MissedItem> missed = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("missed"))) {
            Map<String, Object> mm = MiniJson.asObj(o);
            String tid = MiniJson.str(mm, "taskId", "");
            if (!tid.isEmpty()) missed.add(new MissedItem(tid, MiniJson.numTimestampMs(mm, "at", 0L)));
        }
        Map<String, Object> bm = MiniJson.asObj(root.get("budget")), mon = MiniJson.asObj(bm.get("month"));
        Budget budget = new Budget(dbl(bm, "daily", 0.0), dbl(bm, "today", 0.0),
            new MonthStats(dbl(mon, "cost", 0.0), MiniJson.numInt(mon, "runs", 0), MiniJson.numInt(mon, "ok", 0), MiniJson.numInt(mon, "err", 0), MiniJson.numInt(mon, "skip", 0)));
        return new SchedList(tasks, missed, strList(root.get("sids")), budget, MiniJson.bool(root, "allowLogin", false),
            new LinkedHashSet<>(strList(root.get("loginTasks"))), new LinkedHashSet<>(strList(root.get("running"))), dbl(MiniJson.asObj(root.get("fx")), "rate", 0.0));
    }

    public static TaskDetail parseTaskDetail(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<RunRecord> runs = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("runs"))) {
            Map<String, Object> rm = MiniJson.asObj(o);
            runs.add(new RunRecord(MiniJson.str(rm, "taskId", ""), MiniJson.numTimestampMs(rm, "at", 0L), MiniJson.numTimestampMs(rm, "scheduledAt", 0L),
                MiniJson.str(rm, "runId", ""), MiniJson.str(rm, "st", ""), MiniJson.str(rm, "msg", ""), MiniJson.str(rm, "full", ""),
                dbl(rm, "cost", 0.0), MiniJson.numTimestampMs(rm, "dur", 0L), MiniJson.str(rm, "sid", ""), MiniJson.numInt(rm, "attempt", 0), MiniJson.bool(rm, "trial", false)));
        }
        return new TaskDetail(parseTaskObj(MiniJson.asObj(root.get("task"))), runs, MiniJson.numInt(root, "runsTotal", runs.size()), MiniJson.bool(root, "running", false));
    }

    public static SchedTask parseTaskResponse(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json)); Object sub = root.get("task");
        return parseTaskObj(sub instanceof Map<?, ?> ? MiniJson.asObj(sub) : root);
    }
    public static PreviewResult parsePreview(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json)); List<Long> next = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("next"))) if (o instanceof Number n && n.longValue() > 0L) next.add(n.longValue());
        return new PreviewResult(next, MiniJson.str(root, "error", ""));
    }
    public static List<ProjectBrief> parseProjects(String json) {
        List<ProjectBrief> out = new ArrayList<>();
        for (Object o : MiniJson.asArr(MiniJson.asObj(MiniJson.parse(json)).get("projects"))) {
            Map<String, Object> pm = MiniJson.asObj(o); String id = MiniJson.str(pm, "id", "");
            if (!id.isEmpty()) out.add(new ProjectBrief(id, MiniJson.str(pm, "name", id), MiniJson.str(pm, "path", ""), MiniJson.str(pm, "color", ""), MiniJson.str(pm, "provider", ""), MiniJson.bool(pm, "exists", true)));
        }
        return Collections.unmodifiableList(out);
    }
    public static ModelsSnapshot parseModels(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json)); List<ModelBrief> models = new ArrayList<>(); List<ProviderBrief> provs = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("models"))) {
            Map<String, Object> mm = MiniJson.asObj(o);
            String id = MiniJson.str(mm, "id", "");
            if (!id.isEmpty()) models.add(new ModelBrief(id, MiniJson.str(mm, "name", id)));
        }
        for (Object o : MiniJson.asArr(root.get("providers"))) {
            Map<String, Object> pm = MiniJson.asObj(o); String id = MiniJson.str(pm, "id", "");
            if (!id.isEmpty()) provs.add(new ProviderBrief(id, MiniJson.str(pm, "label", id), MiniJson.str(pm, "labelEn", ""),
                MiniJson.bool(pm, "login", false), MiniJson.bool(pm, "nativeModels", false), MiniJson.bool(pm, "usable", false), MiniJson.bool(pm, "hidden", false), MiniJson.str(pm, "defaultModel", "")));
        }
        return new ModelsSnapshot(models, MiniJson.str(root, "provider", ""), MiniJson.str(root, "listProvider", ""), MiniJson.str(root, "globalProvider", ""), provs, strList(root.get("effortLevels")));
    }

    private static SchedTask parseTaskObj(Map<String, Object> m) {
        Map<String, Object> fm = MiniJson.asObj(m.get("freq")), cm = MiniJson.asObj(m.get("cond")), um = MiniJson.asObj(m.get("until"));
        List<Integer> days = new ArrayList<>();
        for (Object d : MiniJson.asArr(fm.get("days"))) if (d instanceof Number n) days.add(n.intValue());
        Object dayObj = fm.get("day");
        String dayStr = dayObj instanceof String s ? s : (dayObj instanceof Number n ? String.valueOf(n.intValue()) : "1");
        Freq freq = new Freq(MiniJson.str(fm, "kind", "daily"), MiniJson.str(fm, "time", "09:00"), days, dayStr,
            MiniJson.numInt(fm, "hours", 2), MiniJson.str(fm, "from", ""), MiniJson.str(fm, "to", ""), MiniJson.str(fm, "date", ""), MiniJson.str(fm, "cron", ""));
        Cond cond = new Cond(MiniJson.bool(cm, "wifi", false), MiniJson.bool(cm, "charging", false), MiniJson.numInt(cm, "battery", 0));
        Until until = new Until(MiniJson.str(um, "kind", "ever"), MiniJson.str(um, "date", ""), MiniJson.numInt(um, "count", 10));
        Object lo = m.get("last");
        Map<String, Object> lm = lo instanceof Map<?, ?> ? MiniJson.asObj(lo) : null;
        LastRun last = lm != null ? new LastRun(MiniJson.str(lm, "st", ""), MiniJson.numTimestampMs(lm, "at", 0L), MiniJson.str(lm, "msg", ""), MiniJson.str(lm, "sid", "")) : null;
        return new SchedTask(MiniJson.str(m, "id", ""), MiniJson.str(m, "name", ""), MiniJson.str(m, "prompt", ""), MiniJson.str(m, "projectId", ""),
            MiniJson.bool(m, "on", true), MiniJson.numTimestampMs(m, "created", 0L), MiniJson.numTimestampMs(m, "nextAt", 0L), MiniJson.numTimestampMs(m, "lastFiredAt", 0L),
            MiniJson.numInt(m, "runsDone", 0), MiniJson.numTimestampMs(m, "pausedUntil", 0L), MiniJson.bool(m, "skipNext", false), MiniJson.numTimestampMs(m, "skipAt", 0L),
            MiniJson.str(m, "lastSid", ""), MiniJson.str(m, "lostSid", ""), freq, MiniJson.str(m, "session", "new"), MiniJson.str(m, "perm", "ro"),
            MiniJson.str(m, "tools", ""), MiniJson.str(m, "model", ""), MiniJson.str(m, "effort", ""), MiniJson.str(m, "provider", ""), cond,
            MiniJson.str(m, "busy", "queue"), dbl(m, "limitCost", 0.0), MiniJson.numInt(m, "limitMin", 15), MiniJson.numInt(m, "retry", 0),
            MiniJson.str(m, "missed", "ask"), MiniJson.str(m, "notify", "all"), MiniJson.str(m, "quiet", ""), MiniJson.bool(m, "saveSession", true),
            MiniJson.bool(m, "carryLast", false), until, last, MiniJson.numInt(m, "runs", 0));
    }

    private static List<String> strList(Object raw) {
        List<String> out = new ArrayList<>();
        for (Object o : MiniJson.asArr(raw)) if (o instanceof String s && !s.isEmpty()) out.add(s);
        return out;
    }
    private static List<Integer> normDays(List<Integer> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        TreeSet<Integer> s = new TreeSet<>();
        for (Integer d : raw) if (d != null && d >= 1 && d <= 7) s.add(d);
        return List.copyOf(s);
    }
    private static String normKind(String k) { return ("weekly".equals(k) || "monthly".equals(k) || "every".equals(k) || "once".equals(k) || "cron".equals(k)) ? k : "daily"; }
    private static String trimSmallDecimals(double v) {
        String s = String.format(Locale.US, "%.4f", v); int dot = s.indexOf('.'), end = s.length();
        while (end > dot + 3 && s.charAt(end - 1) == '0') end--;
        return s.substring(0, end);
    }
    private static double dbl(Map<String, Object> m, String k, double def) {
        Object v = m == null ? null : m.get(k);
        return v instanceof Number n && Double.isFinite(n.doubleValue()) ? n.doubleValue() : def;
    }
    private static int parseIntOr(String s, int def) { try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { /* 非数字退回默认 */ return def; } }
    private static String safe(String s) { return s == null ? "" : s; }
}
