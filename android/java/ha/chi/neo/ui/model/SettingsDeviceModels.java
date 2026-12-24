package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Pure-JVM models and parsers for Behavior, Run, Device, Fonts & Core Settings (zero android.* / org.json.*). */
public final class SettingsDeviceModels {
    public static final int COMPACT_MIN = 100_000, COMPACT_MAX = 1_000_000, MAX_AUDIT_ENTRIES = 300;
    public static final int A11Y_IDLE_MIN = 1, A11Y_IDLE_MAX = 240, A11Y_IDLE_DEFAULT = 10;
    public static final List<String> PERM_MODES = List.of("default", "acceptEdits", "plan", "auto", "dontAsk", "bypassPermissions");
    public static final List<String> EXEC_MODES = List.of("auto", "direct", "loader");
    public static final List<Integer> NOASK_HOURS_OPTIONS = List.of(1, 4, 24, 72, 168);
    public static final List<String> A11Y_MODES = List.of("off", "auto", "on");

    private static final Set<String> SETUP_BUSY = Set.of("downloading", "installing", "connecting", "pairing", "starting", "permission");
    private static final Set<String> SCREEN_TOOLS = Set.of("screen_read", "screen_tap", "screen_swipe", "screen_type", "screen_key", "screenshot");
    private static final Pattern PKG_RE = Pattern.compile("^[A-Za-z][\\w]*(\\.[\\w]+)+$"),
        WL_SPLIT = Pattern.compile("[\\s,，]+"), FONT_ID_RE = Pattern.compile("^[0-9a-f]{12}$");
    public static final Map<String, String> DEVICE_TOOL_LABELS = SettingsDeviceLabels.buildDeviceToolLabels();
    private SettingsDeviceModels() {}

    public record MemGuardConfig(boolean enabled, List<String> whitelist) {
        public static final MemGuardConfig DEFAULT = new MemGuardConfig(false, List.of());
        public MemGuardConfig { whitelist = copyOf(whitelist); }
    }
    public record WhitelistValidation(List<String> valid, List<String> invalid) {
        public WhitelistValidation { valid = copyOf(valid); invalid = copyOf(invalid); }
        public boolean ok() { return invalid.isEmpty(); }
    }
    public record CoreSettings(String model, String permissionMode, boolean guard, List<String> addDirs, String effort, int autoCompactWindow,
        String provider, MemGuardConfig memGuard, boolean autoCleanEnabled, String autoCleanEvery, int maxParallel, int maxParallelCap,
        boolean idleCompaction, String titleModel, List<String> hiddenProviders, boolean remoteNotices, boolean ghProxy, boolean safeMode, String workspace) {
        public static final CoreSettings DEFAULT = new CoreSettings("", "default", true, List.of(), "", 0, "",
            MemGuardConfig.DEFAULT, true, "week", 3, 16, true, "", List.of(), true, false, false, "");
        public CoreSettings { addDirs = copyOf(addDirs); hiddenProviders = copyOf(hiddenProviders); memGuard = memGuard == null ? MemGuardConfig.DEFAULT : memGuard; }
    }
    public record ExecModeStatus(String pref, String active, boolean must, int targetSdk, String ldso, long pid, boolean supported, List<String> modes, boolean restarting, String note) {
        public static final ExecModeStatus EMPTY = new ExecModeStatus("auto", "direct", false, 0, "", 0L, false, EXEC_MODES, false, "");
        public ExecModeStatus { modes = modes == null ? EXEC_MODES : List.copyOf(modes); }
        public String mode() { return pref; }
        public boolean directDisabled() { return must; }
        public boolean ldsoMismatch() { return "differ".equals(ldso) || "missing".equals(ldso); }
    }
    public record MemAppEntry(String pkg, long pssBytes, boolean protect, String reason) {}
    public record MemStatus(boolean ok, boolean enabled, List<String> whitelist, long totalBytes, long availableBytes,
        long freeBytes, long anonBytes, long fileCacheBytes, long swapUsedBytes, List<MemAppEntry> apps, String message) {
        public static final MemStatus EMPTY = new MemStatus(false, false, List.of(), 0L, 0L, 0L, 0L, 0L, 0L, List.of(), "");
        public MemStatus { whitelist = copyOf(whitelist); apps = copyOf(apps); }
        public List<MemAppEntry> stoppableApps() {
            List<MemAppEntry> out = new ArrayList<>();
            for (MemAppEntry a : apps) if (!a.protect()) out.add(a);
            return Collections.unmodifiableList(out);
        }
        public long stoppablePssBytes() { long sum = 0L; for (MemAppEntry a : apps) if (!a.protect()) sum += a.pssBytes(); return sum; }
    }
    public record MemClearResult(boolean ok, boolean dryRun, String mode, List<String> stopped, List<String> failed, long availableBefore, long availableAfter, String message) {
        public MemClearResult { stopped = copyOf(stopped); failed = copyOf(failed); }
    }
    public record BgFreezeGuide(long atMs, long durationMs, int count, String rawVendor, String vendorKey) {
        public static final BgFreezeGuide NONE = new BgFreezeGuide(0L, 0L, 0, "", "default");
        public boolean isFrozen() { return count > 0; }
        public long durationSec() { return Math.round(Math.max(0L, durationMs) / 1000.0); }
        public String guideZh() { return bgFreezeGuideText(vendorKey); }
    }
    public record SplitPairingStatus(boolean supported, int sdk, String phase, String path, String message) {
        public static final SplitPairingStatus EMPTY = new SplitPairingStatus(false, 0, "idle", "", "");
        public boolean canSplit() { return supported && sdk >= 24; }
    }
    public record PrivSetupState(String phase, String message, long done, long total, List<String> log) {
        public static final PrivSetupState IDLE = new PrivSetupState("idle", "", 0L, 0L, List.of());
        public PrivSetupState { log = copyOf(log); }
        public boolean isBusy() { return SETUP_BUSY.contains(phase); }
    }
    public record PrivStatus(String state, boolean installed, boolean running, boolean granted, boolean sui, int uid, int version,
        boolean keepalive, boolean noask, long noaskUntilMs, String lastPermission, boolean autostart, boolean paired, int pairOk,
        boolean wss, boolean bootMissed, long bootAtMin, boolean wireless, boolean dev, String message, PrivSetupState setup,
        BgFreezeGuide frozen, boolean adbKeepalive, String adbKeepaliveState, boolean adbKeepaliveSupported,
        boolean pairedBefore, SplitPairingStatus splitPairing) {
        public PrivStatus {
            setup = setup == null ? PrivSetupState.IDLE : setup;
            frozen = frozen == null ? BgFreezeGuide.NONE : frozen;
            adbKeepaliveState = adbKeepaliveState == null ? "" : adbKeepaliveState;
            splitPairing = splitPairing == null ? SplitPairingStatus.EMPTY : splitPairing;
        }
        public PrivStatus(String state, boolean installed, boolean running, boolean granted, boolean sui, int uid, int version,
            boolean keepalive, boolean noask, long noaskUntilMs, String lastPermission, boolean autostart, boolean paired, int pairOk,
            boolean wss, boolean bootMissed, long bootAtMin, boolean wireless, boolean dev, String message, PrivSetupState setup,
            BgFreezeGuide frozen) {
            this(state, installed, running, granted, sui, uid, version, keepalive, noask, noaskUntilMs, lastPermission, autostart,
                paired, pairOk, wss, bootMissed, bootAtMin, wireless, dev, message, setup, frozen, false, "", false, false, SplitPairingStatus.EMPTY);
        }
        public boolean isOk() { return "ok".equals(state); }
        public boolean isUnsupported() { return "unsupported".equals(state); }
        public boolean isSetupBusy() { return setup.isBusy(); }
        public boolean needsPairing() { return isOk() && wireless && !paired && !setup.isBusy(); }
        public boolean pairingWasLost() { return pairOk == 0 || (!paired && pairedBefore); }
        public boolean adbKeepaliveNeedsRepair() {
            return adbKeepalive && (pairingWasLost() || "unauthorized".equals(adbKeepaliveState) || "unavailable".equals(adbKeepaliveState));
        }
    }
    public record PrivAuditEntry(long timeMs, String by, String cmd, int rc, long durationMs) {
        public String callerLabelZh() { return privCallerLabelZh(by); }
    }
    public record PrivAuditResponse(boolean ok, boolean supported, List<PrivAuditEntry> items) {
        public static final PrivAuditResponse EMPTY = new PrivAuditResponse(false, false, List.of());
        public PrivAuditResponse { items = copyOf(items); }
    }
    public record NotifyStatus(boolean ok, boolean done, boolean ask, boolean systemEnabled, boolean channelDoneEnabled, boolean channelAskEnabled, String state, String message) {
        public boolean isUnsupported() { return "unsupported".equals(state) || (!ok && message.isEmpty()); }
        public boolean hasSystemDisabledWarning() { return ok && !systemEnabled; }
        public boolean hasChannelWarning() { return ok && systemEnabled && ((ask && !channelAskEnabled) || (done && !channelDoneEnabled)); }
    }
    public record DeviceToolToggle(String name, String label, boolean enabled, boolean screen) {}
    public record A11yStatus(String mode, int idleMinutes, boolean connected, boolean canToggle, boolean screenshotSupported) {
        public static final A11yStatus OFF = new A11yStatus("off", A11Y_IDLE_DEFAULT, false, false, false);
    }
    public record DeviceToolsStatus(boolean ok, boolean on, boolean hasTools, List<DeviceToolToggle> tools, A11yStatus a11y, String state, String message) {
        public DeviceToolsStatus { tools = copyOf(tools); a11y = a11y == null ? A11yStatus.OFF : a11y; }
        public boolean isUnsupported() { return "unsupported".equals(state) || (!ok && message.isEmpty()); }
    }
    public record UserFontItem(String id, String name, String file, String fmt, long sizeBytes, long addedAtMs) {}
    public record UserFontList(List<UserFontItem> items, long maxBytes, int maxCount) {
        public static final UserFontList EMPTY = new UserFontList(List.of(), 40L << 20, 10);
        public UserFontList { items = copyOf(items); }
    }

    // ── Parsers ───────────────────────────────────────────────────────────────
    public static CoreSettings parseCoreSettings(String json) { return parseCoreSettingsFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid settings object")); }
    public static CoreSettings parseCoreSettingsFromObject(Map<String, Object> root) {
        Map<String, Object> r = obj(root), m = SettingsEnvelope.settingsPayload(r);
        String perm = s(m, "permissionMode", "default");
        if (!PERM_MODES.contains(perm)) perm = "default";
        Map<String, Object> mg = obj(m.get("memGuard")), ac = obj(m.get("autoClean"));
        String every = s(ac, "every", "week");
        if (!"day".equals(every) && !"week".equals(every) && !"month".equals(every)) every = "week";
        return new CoreSettings(s(m, "model", ""), perm, b(m, "guard", true), stringList(m.get("addDirs")), s(m, "effort", ""),
            clampAutoCompact(ni(m, "autoCompactWindow", 0)), s(m, "provider", s(r, "provider", "")),
            new MemGuardConfig(b(mg, "enabled", false), validPkgList(mg.get("whitelist"))), b(ac, "enabled", true), every,
            Math.max(1, ni(m, "maxParallel", ni(r, "maxParallel", 3))), Math.max(1, ni(m, "maxParallelCap", ni(r, "maxParallelCap", 16))),
            b(m, "idleCompaction", true), s(m, "titleModel", ""), stringList(SettingsEnvelope.hiddenProvidersRaw(m)), b(m, "remoteNotices", true),
            b(m, "ghProxy", false), b(m, "safeMode", b(r, "safeMode", false)), s(m, "workspace", s(r, "workspace", "")));
    }
    public static ExecModeStatus parseExecMode(String json) { return parseExecModeFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid exec-mode object")); }
    public static ExecModeStatus parseExecModeFromObject(Map<String, Object> root) {
        Map<String, Object> m = obj(root);
        String pref = s(m, "pref", s(m, "mode", "auto"));
        if (!EXEC_MODES.contains(pref)) pref = "auto";
        boolean must = b(m, "must", false);
        List<String> modes = stringList(m.get("modes"));
        if (modes.isEmpty()) modes = must ? List.of("auto", "loader") : EXEC_MODES;
        return new ExecModeStatus(pref, s(m, "active", "direct"), must, ni(m, "targetSdk", 0), s(m, "ldso", ""),
            Math.max(0L, MiniJson.numLong(m, "pid", 0L)), b(m, "supported", !m.isEmpty()), modes,
            b(m, "restarting", b(m, "restart", false)), s(m, "note", s(m, "message", "")));
    }
    public static MemStatus parseMemStatus(String json) { return parseMemStatusFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid mem status object")); }
    public static MemStatus parseMemStatusFromObject(Map<String, Object> root) {
        Map<String, Object> m = obj(root), mem = obj(m.get("mem"));
        List<MemAppEntry> apps = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("apps"))) {
            Map<String, Object> a = obj(o);
            String pkg = s(a, "pkg", "");
            if (!pkg.isEmpty()) apps.add(new MemAppEntry(pkg, nonNegLong(a.get("pss")), b(a, "protect", false), s(a, "reason", "")));
        }
        return new MemStatus(b(m, "ok", false), b(m, "enabled", false), validPkgList(m.get("whitelist")),
            nonNegLong(mem.get("total")), nonNegLong(mem.get("available")), nonNegLong(mem.get("free")),
            nonNegLong(mem.get("anon")), nonNegLong(mem.get("fileCache")), nonNegLong(mem.get("swapUsed")),
            apps, s(m, "message", s(m, "error", "")));
    }
    public static MemClearResult parseMemClear(String json) { return parseMemClearFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid mem clear object")); }
    public static MemClearResult parseMemClearFromObject(Map<String, Object> root) {
        Map<String, Object> m = obj(root);
        return new MemClearResult(b(m, "ok", false), b(m, "dryRun", false), s(m, "mode", "stop-app"),
            stringList(m.get("stopped")), stringList(m.get("failed")), nonNegLong(m.get("availableBefore")),
            nonNegLong(m.get("availableAfter")), s(m, "message", s(m, "error", "")));
    }
    public static BgFreezeGuide parseBgFreeze(Map<String, Object> fz) {
        if (fz == null || fz.isEmpty()) return BgFreezeGuide.NONE;
        String raw = s(fz, "vendor", "");
        return new BgFreezeGuide(ts(fz, "at"), nonNegLong(fz.get("ms")), Math.max(0, ni(fz, "count", 0)), raw, detectVendorKey(raw));
    }
    public static PrivStatus parsePrivStatus(String json) { return parsePrivStatusMap(SettingsEnvelope.requireObjectRoot(json, "invalid priv status object")); }
    public static PrivStatus parsePrivStatusMap(Map<String, Object> raw) {
        Map<String, Object> m = obj(raw);
        String state = s(m, "state", "");
        if (state.isEmpty()) state = (m.isEmpty() || !b(m, "ok", true)) ? "unreachable" : "unknown";
        Map<String, Object> su = obj(m.get("setup"));
        PrivSetupState setup = su.isEmpty() ? PrivSetupState.IDLE : new PrivSetupState(
            s(su, "phase", "idle"), s(su, "message", ""), nonNegLong(su.get("done")), nonNegLong(su.get("total")), stringList(su.get("log")));
        Map<String, Object> sp = obj(m.get("splitPairing"));
        SplitPairingStatus split = sp.isEmpty() ? SplitPairingStatus.EMPTY : new SplitPairingStatus(
            b(sp, "supported", false), ni(sp, "sdk", 0), s(sp, "phase", "idle"), s(sp, "path", ""), s(sp, "message", ""));
        return new PrivStatus(state, b(m, "installed", false), b(m, "running", false), b(m, "granted", false),
            b(m, "sui", false), ni(m, "uid", -1), ni(m, "version", 0), b(m, "keepalive", false), b(m, "noask", false),
            ts(m, "noaskUntil"), s(m, "lastPermission", ""), b(m, "autostart", false), b(m, "paired", false),
            ni(m, "pairOk", -1), b(m, "wss", false), b(m, "bootMissed", false), nonNegLong(m.get("bootAt")),
            b(m, "wireless", true), b(m, "dev", false), s(m, "message", s(m, "error", "")), setup,
            parseBgFreeze(obj(m.get("frozen"))), b(m, "adbKeepalive", false), s(m, "adbKeepaliveState", ""),
            b(m, "adbKeepaliveSupported", false), b(m, "pairedBefore", false), split);
    }
    public static PrivAuditResponse parsePrivAudit(String json) { return parsePrivAuditFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid priv audit object")); }
    public static PrivAuditResponse parsePrivAuditFromObject(Map<String, Object> root) {
        Map<String, Object> m = obj(root);
        List<PrivAuditEntry> items = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("items"))) {
            if (items.size() >= MAX_AUDIT_ENTRIES) break;
            Map<String, Object> e = obj(o);
            items.add(new PrivAuditEntry(ts(e, "t"), s(e, "by", ""), s(e, "cmd", ""), ni(e, "rc", 0), nonNegLong(e.get("ms"))));
        }
        return new PrivAuditResponse(b(m, "ok", true), b(m, "supported", false), items);
    }
    public static NotifyStatus parseNotifyStatus(String json) { return parseNotifyStatusFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid notify status object")); }
    public static NotifyStatus parseNotifyStatusFromObject(Map<String, Object> root) {
        Map<String, Object> m = obj(root);
        return new NotifyStatus(b(m, "ok", false), b(m, "done", false), b(m, "ask", false), b(m, "system", true),
            b(m, "chDone", true), b(m, "chAsk", true), s(m, "state", ""), s(m, "message", s(m, "error", "")));
    }
    public static DeviceToolsStatus parseDeviceToolsStatus(String json) { return parseDeviceToolsStatusFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid device tools object")); }
    public static DeviceToolsStatus parseDeviceToolsStatusFromObject(Map<String, Object> root) {
        Map<String, Object> m = obj(root), a = obj(m.get("a11y"));
        List<DeviceToolToggle> tools = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("tools"))) {
            Map<String, Object> t = obj(o);
            String name = s(t, "name", "");
            if (!name.isEmpty()) tools.add(new DeviceToolToggle(name, deviceToolLabelZh(name), b(t, "enabled", false), b(t, "screen", SCREEN_TOOLS.contains(name))));
        }
        int idle = Math.max(A11Y_IDLE_MIN, Math.min(A11Y_IDLE_MAX, ni(a, "idle", A11Y_IDLE_DEFAULT)));
        A11yStatus a11y = new A11yStatus(normalizeA11yMode(s(a, "mode", "off")), idle, b(a, "connected", false), b(a, "canToggle", false), b(a, "screenshot", false));
        return new DeviceToolsStatus(b(m, "ok", false), b(m, "on", false), m.get("tools") instanceof List<?>, tools, a11y, s(m, "state", ""), s(m, "message", s(m, "error", "")));
    }
    public static UserFontList parseUserFontList(String json) { return parseUserFontListFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid fonts object")); }
    public static UserFontList parseUserFontListFromObject(Map<String, Object> root) {
        Map<String, Object> m = obj(root);
        List<UserFontItem> items = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("items"))) { UserFontItem f = parseUserFontMap(obj(o)); if (f != null) items.add(f); }
        long max = nonNegLong(m.get("max"));
        return new UserFontList(items, max > 0L ? max : (40L << 20), Math.max(1, ni(m, "count", 10)));
    }
    public static UserFontItem parseUserFontMap(Map<String, Object> m) {
        String id = s(m, "id", "");
        if (!isValidFontId(id)) return null;
        String name = s(m, "name", id);
        return new UserFontItem(id, name.isEmpty() ? id : name, s(m, "file", ""), s(m, "fmt", ""), nonNegLong(m.get("size")), ts(m, "at"));
    }
    // ── Pure Helpers ──────────────────────────────────────────────────────────

    public static boolean isValidPackageName(String pkg) { return pkg != null && !pkg.isEmpty() && PKG_RE.matcher(pkg).matches(); }
    public static boolean isValidFontId(String id) { return id != null && FONT_ID_RE.matcher(id).matches(); }
    public static int clampAutoCompact(int n) { return n <= 0 ? 0 : Math.max(COMPACT_MIN, Math.min(COMPACT_MAX, n)); }
    public static int normalizeNoaskHours(int h) { return NOASK_HOURS_OPTIONS.contains(h) ? h : 24; }
    public static String normalizeA11yMode(String m) { return ("auto".equals(m) || "on".equals(m)) ? m : "off"; }
    public static String formatGb(long bytes) { return String.format(Locale.US, "%.1fG", Math.max(0L, bytes) / 1073741824.0); }
    public static String deviceToolLabelZh(String key) { return DEVICE_TOOL_LABELS.getOrDefault(key, key == null ? "" : key); }
    public static WhitelistValidation parseAndValidateWhitelist(String rawText) {
        if (rawText == null || rawText.isBlank()) return new WhitelistValidation(List.of(), List.of());
        Set<String> valid = new LinkedHashSet<>(), invalid = new LinkedHashSet<>();
        for (String tok : WL_SPLIT.split(rawText.trim())) { String t = tok.trim(); if (!t.isEmpty()) (isValidPackageName(t) ? valid : invalid).add(t); }
        return new WhitelistValidation(new ArrayList<>(valid), new ArrayList<>(invalid));
    }
    public static String detectVendorKey(String manufacturer) { return SettingsDeviceLabels.detectVendorKey(manufacturer); }
    public static String bgFreezeGuideText(String vendorKey) { return SettingsDeviceLabels.bgFreezeGuideText(vendorKey); }
    public static String adbKeepaliveStateLabelKey(String state) { return SettingsDeviceLabels.adbKeepaliveStateLabelKey(state); }
    public static String privCallerLabelZh(String by) { return SettingsDeviceLabels.privCallerLabelZh(by); }
    private static Map<String, Object> obj(Object v) { return MiniJson.asObj(v); }
    private static String s(Map<String, Object> m, String k, String d) { return MiniJson.str(m, k, d); }
    private static boolean b(Map<String, Object> m, String k, boolean d) { return MiniJson.bool(m, k, d); }
    private static int ni(Map<String, Object> m, String k, int d) { return MiniJson.numInt(m, k, d); }
    private static long ts(Map<String, Object> m, String k) { return MiniJson.numTimestampMs(m, k, 0L); }
    private static <T> List<T> copyOf(List<T> src) { return src == null ? List.of() : List.copyOf(src); }
    private static List<String> stringList(Object raw) {
        List<String> out = new ArrayList<>();
        for (Object o : MiniJson.asArr(raw)) if (o instanceof String v && !v.isEmpty()) out.add(v);
        return out;
    }
    private static List<String> validPkgList(Object raw) {
        Set<String> out = new LinkedHashSet<>();
        for (Object o : MiniJson.asArr(raw)) if (o instanceof String v && isValidPackageName(v.trim())) out.add(v.trim());
        return new ArrayList<>(out);
    }
    private static long nonNegLong(Object v) {
        if (!(v instanceof Number n)) return 0L;
        return n instanceof Long l ? Math.max(0L, l) : (Double.isFinite(n.doubleValue()) && n.doubleValue() > 0.0 ? Math.round(n.doubleValue()) : 0L);
    }
}
