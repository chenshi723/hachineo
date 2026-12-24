package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 纯 JVM 设置页运维模型与解码器（存储、更新与 CLI 版本、排障；零 android.* / org.json.* 依赖）。 */
public final class SettingsOpsModels {
    public static final int CLI_VERSION_LIST_LIMIT = 200, TOP_SESSIONS_LIMIT = 10;
    private SettingsOpsModels() {}

    // ── 存储（/api/storage, /api/storage/clean） ─────────────────────────
    public record AutoCleanConfig(boolean enabled, String every, long lastAtMs, long lastFreedBytes) {
        public static final AutoCleanConfig DEFAULT = new AutoCleanConfig(true, "week", 0L, 0L);
        public AutoCleanConfig { every = "day".equals(every) || "month".equals(every) ? every : "week"; }
    }
    public record StorageDetailRow(String kind, String id, String label, String detail, long bytes, int count, boolean active) {}
    public record StorageCat(
        String id, long bytes, long cleanableBytes, int count, int cleanableCount, boolean cleanable, List<StorageDetailRow> items
    ) {
        public StorageCat {
            id = safe(id);
            items = copyList(items);
        }
    }
    public record TempPickItem(String rel, long bytes, long newestMs, boolean inUse, boolean active, boolean auto) { public boolean selectable() { return !inUse && !active; } }
    public record TopSessionItem(String id, String title, long bytes) { public String displayTitle() { return title != null && !title.isEmpty() ? title : (id.length() > 8 ? id.substring(0, 8) : id); } }
    public record OrphanCompItem(String id, String path, long bytes) {}
    public record StorageReport(boolean ok, boolean scanning, boolean hasScan, long scannedAt, long scanMs, long totalBytes, long deviceFreeBytes, long deviceTotalBytes, AutoCleanConfig autoClean, List<StorageCat> categories, List<TempPickItem> tempPicks, List<TopSessionItem> topSessions, List<OrphanCompItem> orphanComponents, int trashCount, long trashBytes, long usageBytes, String error) {
        public static final StorageReport EMPTY = new StorageReport(false, false, false, 0L, 0L, -1L, -1L, -1L, AutoCleanConfig.DEFAULT, List.of(), List.of(), List.of(), List.of(), 0, -1L, -1L, "");
        public StorageReport {
            autoClean = autoClean == null ? AutoCleanConfig.DEFAULT : autoClean;
            categories = copyList(categories);
            tempPicks = copyList(tempPicks);
            topSessions = copyList(topSessions);
            orphanComponents = copyList(orphanComponents);
            error = safe(error);
        }
        public StorageReport(boolean ok, boolean scanning, boolean hasScan, long scannedAt, long scanMs, long totalBytes, long deviceFreeBytes, long deviceTotalBytes, AutoCleanConfig autoClean, List<StorageCat> categories, List<TempPickItem> tempPicks, List<TopSessionItem> topSessions, List<OrphanCompItem> orphanComponents, int trashCount, long trashBytes, long usageBytes) { this(ok, scanning, hasScan, scannedAt, scanMs, totalBytes, deviceFreeBytes, deviceTotalBytes, autoClean, categories, tempPicks, topSessions, orphanComponents, trashCount, trashBytes, usageBytes, ""); }
        public StorageCat category(String id) { for (StorageCat c : categories) if (c.id().equals(id)) return c; return null; }
        public Set<String> selectableTempPickRels() { return pickRels(false); }
        public Set<String> defaultTempPickRels() { return pickRels(true); }
        private Set<String> pickRels(boolean autoOnly) {
            Set<String> out = new LinkedHashSet<>();
            for (TempPickItem t : tempPicks) {
                if (t.selectable() && (!autoOnly || t.auto()) && !safe(t.rel()).isEmpty()) out.add(t.rel());
            }
            return Collections.unmodifiableSet(out);
        }
        public List<String> filterSelectablePicks(Collection<String> chosen) {
            if (chosen == null || chosen.isEmpty()) return List.of();
            Set<String> allow = selectableTempPickRels(); List<String> out = new ArrayList<>();
            for (String rel : chosen) if (rel != null && allow.contains(rel) && !out.contains(rel)) out.add(rel);
            return List.copyOf(out);
        }
    }
    public record StorageCleanResult(boolean ok, long freedBytes, int deletedCount, int skippedCount, long atMs, String message) {}

    // ── 更新与 CLI 版本（/api/app/upd_*, /api/claude/versions） ──────────
    public record UpdateItem(String id, String name, String current, String latest, String state, String message, long done, long total) {
        public boolean isCli() { return "agy".equals(id) || "claude".equals(id) || "codex".equals(id); }
        public boolean isBusy() { return "downloading".equals(state) || "installing".equals(state) || "verifying".equals(state); }
        public int progressPct() { return total > 0L ? (int) Math.min(100L, Math.max(0L, (done * 100L) / total)) : -1; }
    }
    public record UpdateVerify(boolean manifest, int total, int missing, int changed, boolean full, long atMs, List<String> samples) {
        public UpdateVerify { samples = copyList(samples); }
        public boolean hasProblems() { return manifest && (missing > 0 || changed > 0); }
    }
    public record UpdateStatus(boolean ok, boolean supported, boolean checking, boolean checkedOnce, boolean auto, boolean notices, boolean proxy, String channel, String pin, String flavor, String flavorPref, String wantFlavor, String only36, long lastCheck, long lastAutoCheck, String error, String state, boolean refused, List<UpdateItem> items, UpdateVerify verify) {
        public static final UpdateStatus UNSUPPORTED = new UpdateStatus(false, false, false, false, true, true, false, "stable", "", "", "auto", "", "", 0L, 0L, "", "unsupported", false, List.of(), null);
        public UpdateStatus { channel = safeOr(channel, "stable"); flavorPref = safeOr(flavorPref, "auto"); items = copyList(items); }
        public UpdateItem item(String id) { for (UpdateItem it : items) if (it.id().equals(id)) return it; return null; }
        public UpdateItem appItem() { return item("app"); }
        public UpdateItem devkitItem() { return item("devkit"); }
        public UpdateItem cliItem() { for (UpdateItem it : items) if (it.isCli()) return it; return null; }
        public boolean isBusy() { if (checking) return true; for (UpdateItem it : items) if (it.isBusy()) return true; return false; }
        public boolean hasFlavor() { return !safe(flavor).isEmpty(); }
        public boolean isOnly36() { return !safe(only36).isEmpty(); }
        public int availableCount() { int n = 0; for (UpdateItem it : items) if ("available".equals(it.state()) || "ready".equals(it.state())) n++; return n; }
        public String resolvedCliInstallVersion() {
            UpdateItem cli = cliItem();
            if (cli == null || (!"missing".equals(cli.state()) && !("error".equals(cli.state()) && cli.current().isEmpty()))) return "";
            return !cli.latest().isEmpty() ? cli.latest() : ("pinned".equals(channel) && !safe(pin).isEmpty() ? pin : ("latest".equals(channel) ? "latest" : "stable"));
        }
        public UpdateStatus withPrefs(boolean remoteNotices, Boolean ghProxy) {
            return new UpdateStatus(ok, supported, checking, checkedOnce, auto, remoteNotices, ghProxy != null ? ghProxy : proxy, channel, pin, flavor, flavorPref, wantFlavor, only36, lastCheck, lastAutoCheck, error, state, refused, items, verify);
        }
    }
    public record VerifiedRecord(String device, String android, String at, String app, int targetSdk) {}
    public record BadVersionInfo(String text, String fixed) {}
    public record CliVersionItem(String version, String date, boolean verified, int targetSdk, List<VerifiedRecord> verifiedBy, String knownIssue, String fixedIn, boolean current, boolean stable, boolean latest, boolean pinned, String notes) {
        public CliVersionItem { verifiedBy = copyList(verifiedBy); }
        public boolean hasKnownIssue() { return knownIssue != null && !knownIssue.isEmpty(); }
    }
    public record CliVersionsCatalog(boolean ok, String stable, String latest, String message, String verifiedError, List<CliVersionItem> items, Map<String, List<VerifiedRecord>> verifiedMap, Map<String, BadVersionInfo> badMap) {
        public static final CliVersionsCatalog EMPTY = new CliVersionsCatalog(false, "", "", "", "", List.of(), Map.of(), Map.of());
        public CliVersionsCatalog {
            items = copyList(items); verifiedMap = verifiedMap == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(verifiedMap));
            badMap = badMap == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(badMap));
        }
        public List<CliVersionItem> filter(String query) { return filterCliVersions(items, query, CLI_VERSION_LIST_LIMIT); }
        public List<VerifiedRecord> verifiedOf(String v) { return verifiedMap.getOrDefault(safe(v), List.of()); }
        public BadVersionInfo badOf(String v) { return badMap.get(safe(v)); }
        public CliVersionsCatalog withSelection(String currentVer, String pinnedVer) {
            String cur = safe(currentVer), pin = safe(pinnedVer); List<CliVersionItem> next = new ArrayList<>(items.size());
            for (CliVersionItem it : items) next.add(new CliVersionItem(it.version(), it.date(), it.verified(), it.targetSdk(), it.verifiedBy(), it.knownIssue(), it.fixedIn(), !cur.isEmpty() && cur.equals(it.version()), it.stable(), it.latest(), !pin.isEmpty() && pin.equals(it.version()), it.notes()));
            return new CliVersionsCatalog(ok, stable, latest, message, verifiedError, next, verifiedMap, badMap);
        }
    }

    // ── 排障（issue-draft, env-facts, reconcile, ledger, /api/status） ───
    public record IssueDraft(String title, String body, String url, boolean truncated) {
        public String previewDeviceSection(int maxChars) {
            String b = safe(body); int s = b.indexOf("### Device"), e = b.indexOf("<sub>");
            String seg = (s >= 0 && e > s) ? b.substring(s, e).trim() : b.trim();
            int cap = maxChars > 0 ? maxChars : 1500; return seg.length() > cap ? seg.substring(0, cap) + "…" : seg;
        }
    }
    public record EnvFacts(boolean supported, boolean running, long startedAt, long checkedAt, int passCount, List<String> failItems, List<String> infoItems, boolean stale, String error) {
        public static final EnvFacts UNSUPPORTED = new EnvFacts(false, false, 0L, 0L, 0, List.of(), List.of(), false, "");
        public EnvFacts { failItems = copyList(failItems); infoItems = copyList(infoItems); error = safe(error); }
        public boolean hasResult() { return checkedAt > 0L; }
        public int failCount() { return failItems.size(); }
        public String summary() { return !supported ? "unsupported" : (running && checkedAt <= 0L ? "running" : (checkedAt > 0L ? ("pass=" + passCount + ", fail=" + failItems.size()) : safeOr(error, "empty"))); }
    }
    public record ReconcileFinding(String key, String level, String msg, String fix, List<String> samples, String act) {
        public ReconcileFinding { level = safeOr(level, "info"); samples = copyList(samples); act = safe(act); }
        public boolean isBad() { return !"info".equals(level); }
        public boolean isFixable() { return isBad() && !act.isEmpty(); }
    }
    public record ReconcileStatus(boolean ok, boolean supported, long atMs, long durationMs, List<ReconcileFinding> findings) {
        public static final ReconcileStatus UNSUPPORTED = new ReconcileStatus(true, false, 0L, 0L, List.of());
        public ReconcileStatus { findings = copyList(findings); }
        public int badCount() { int n = 0; for (ReconcileFinding f : findings) if (f.isBad()) n++; return n; }
        public List<ReconcileFinding> fixableFindings() {
            List<ReconcileFinding> out = new ArrayList<>();
            for (ReconcileFinding f : findings) {
                if (f.isFixable()) out.add(f);
            }
            return List.copyOf(out);
        }
        public boolean isClean() { return supported && badCount() == 0; }
    }
    public record ReconcileFixStep(String act, String msg, String state, String note) {}
    public record ReconcileFixProgress(boolean ok, boolean running, long atMs, long endMs, List<ReconcileFixStep> steps, String error) {
        public static final ReconcileFixProgress IDLE = new ReconcileFixProgress(true, false, 0L, 0L, List.of(), "");
        public ReconcileFixProgress { steps = copyList(steps); error = safe(error); }
        public int doneCount() { int n = 0; for (ReconcileFixStep s : steps) if ("ok".equals(s.state()) || "fail".equals(s.state()) || "handed".equals(s.state())) n++; return n; }
        public int failedCount() { int n = 0; for (ReconcileFixStep s : steps) if ("fail".equals(s.state())) n++; return n; }
        public boolean hasHanded() { for (ReconcileFixStep s : steps) if ("handed".equals(s.state())) return true; return false; }
        public ReconcileFixStep currentStep() { for (ReconcileFixStep s : steps) if ("run".equals(s.state())) return s; return null; }
    }
    public record LedgerEntry(long atMs, String kind, boolean ok, String msg, List<String> samples, String detail) {
        public LedgerEntry { samples = copyList(samples); }
        public String action() { return kind; }
    }
    public record LedgerPage(boolean ok, boolean supported, List<LedgerEntry> items, String error) { public LedgerPage { items = copyList(items); } }
    public record AuthBrief(boolean present, boolean loggedIn, boolean unknown, boolean stale, boolean verificationRequired, String verifyUrl, long atMs) { public static final AuthBrief ABSENT = new AuthBrief(false, false, false, false, false, "", 0L); }
    public record RuntimeRow(String key, String value) {}
    public record RuntimeStatusBox(String product, String appVersion, String version, int pid, boolean ready, String provider, String providerLabel, String providerLabelEn, String upstream, String keyMode, boolean hasKey, AuthBrief auth, String model, boolean busy, int running, int queued, int held, String workspace, boolean safeMode, boolean hasLedger, long uptimeMs, boolean noGuard) {
        public RuntimeStatusBox(String product, String appVersion, String version, int pid, boolean ready, String provider, String providerLabel, String providerLabelEn, String upstream, String keyMode, boolean hasKey, AuthBrief auth, String model, boolean busy, int running, int queued, int held, String workspace, boolean safeMode, boolean hasLedger, long uptimeMs) { this(product, appVersion, version, pid, ready, provider, providerLabel, providerLabelEn, upstream, keyMode, hasKey, auth, model, busy, running, queued, held, workspace, safeMode, hasLedger, uptimeMs, false); }
        public RuntimeStatusBox { auth = auth == null ? AuthBrief.ABSENT : auth; }
        public boolean isApp() { return "HachiNeo".equals(product) || "Codnexture".equals(product) || "cccodroid".equals(product); }
        public String localizedProvider(boolean en) { return (en && !safe(providerLabelEn).isEmpty()) ? providerLabelEn : (!safe(providerLabel).isEmpty() ? providerLabel : safe(provider)); }
        public String gatewayDisplay() {
            String v = safe(version).startsWith("v") ? version.substring(1) : safe(version);
            String head = !safe(appVersion).isEmpty() ? (appVersion + " · v" + v) : safe(version);
            return head + " (pid " + pid + ")";
        }
        public String credentialStateKey() {
            if (!"login".equals(keyMode)) return hasKey ? "key_configured" : "key_missing";
            if (!auth.present()) return "login_basic";
            if (auth.verificationRequired()) return "login_verify_required";
            if (auth.unknown()) return "login_unknown";
            return auth.stale() ? (auth.loggedIn() ? "login_stale_in" : "login_stale_out") : (auth.loggedIn() ? "login_in" : "login_out");
        }
        /** 对齐 19-boot.js status-box 的 8 行运行时状态摘要。 */
        public List<RuntimeRow> rows(boolean en) {
            return List.of(new RuntimeRow("gateway", gatewayDisplay()), new RuntimeRow("runtime", ready ? "ready" : "missing"),
                new RuntimeRow("provider", localizedProvider(en)), new RuntimeRow("upstream", safe(upstream)), new RuntimeRow("credentials", credentialStateKey()),
                new RuntimeRow("model", safe(model)), new RuntimeRow("generation", (busy ? "busy" : "idle") + (queued > 0 ? ":" + queued : "")), new RuntimeRow("workspace", safe(workspace)));
        }
    }

    // ── 纯 JVM 字节格式化 & CLI 版本搜索过滤 ────────────────────────────
    public static String formatBytes(long bytes) {
        if (bytes <= 0L) return "0 B";
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1_048_576L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return bytes < 1_073_741_824L ? String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0) : String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0);
    }
    public static String formatBytesOrDash(long bytes) { return bytes < 0L ? "—" : formatBytes(bytes); }
    public static List<CliVersionItem> filterCliVersions(List<CliVersionItem> items, String query) { return filterCliVersions(items, query, CLI_VERSION_LIST_LIMIT); }
    public static List<CliVersionItem> filterCliVersions(List<CliVersionItem> items, String query, int limit) {
        if (items == null || items.isEmpty()) return List.of();
        String kw = query == null ? "" : query.trim().toLowerCase(Locale.ROOT); int cap = limit > 0 ? limit : Integer.MAX_VALUE;
        List<CliVersionItem> out = new ArrayList<>();
        for (CliVersionItem it : items) if (it != null && (kw.isEmpty() || safe(it.version()).toLowerCase(Locale.ROOT).contains(kw))) { out.add(it); if (out.size() >= cap) break; }
        return List.copyOf(out);
    }

    // ── JSON 解码器（委托同包 SettingsOpsModelParsers） ─────────────────
    public static StorageReport parseStorage(String json) { return SettingsOpsModelParsers.parseStorage(json); }
    public static StorageCleanResult parseStorageClean(String json) { return SettingsOpsModelParsers.parseStorageClean(json); }
    public static UpdateStatus parseUpdateStatus(String json) { return SettingsOpsModelParsers.parseUpdateStatus(json); }
    public static CliVersionsCatalog parseCliVersions(String json) { return parseCliVersions(json, "", ""); }
    public static CliVersionsCatalog parseCliVersions(String json, String currentVer, String pinnedVer) {
        return SettingsOpsModelParsers.parseCliVersions(json, currentVer, pinnedVer);
    }
    public static IssueDraft parseIssueDraft(String json) { return SettingsOpsDiagParsers.parseIssueDraft(json); }
    public static EnvFacts parseEnvFacts(String json) { return SettingsOpsDiagParsers.parseEnvFacts(json); }
    public static ReconcileStatus parseReconcile(String json) { return SettingsOpsDiagParsers.parseReconcile(json); }
    public static ReconcileFixProgress parseReconcileFix(String json) { return SettingsOpsDiagParsers.parseReconcileFix(json); }
    public static LedgerPage parseLedger(String json) { return SettingsOpsDiagParsers.parseLedger(json); }
    public static RuntimeStatusBox parseRuntimeStatus(String json) { return SettingsOpsDiagParsers.parseRuntimeStatus(json); }

    private static String safe(String s) { return s == null ? "" : s; }
    private static String safeOr(String s, String def) { return s == null || s.isEmpty() ? def : s; }
    private static <T> List<T> copyList(List<T> list) { return list == null || list.isEmpty() ? List.of() : List.copyOf(list); }
}
