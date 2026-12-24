package ha.chi.neo.ui.net;

import android.content.Context;
import android.net.Uri;

import ha.chi.neo.ui.model.EnergyModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SettingsEnvelope;
import ha.chi.neo.ui.model.SettingsEnvelope.ResponseContract;
import ha.chi.neo.ui.model.UsageModels;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;

/**
 * 原生「用量」整页网关客户端（零 View / WebView 依赖）。
 * 严格对齐 gateway/gw/{usage,login,providers,caps}.mjs 与 11-usage.js / 09b-quota-brief.js。
 */
public final class NativeUsageClient {
    private static final int TIMEOUT_STATUS_MS = 8_000;
    private static final int TIMEOUT_STD_MS = 12_000;
    private static final int TIMEOUT_USAGE_MS = 15_000;
    private static final int TIMEOUT_QUOTA_REFRESH_MS = 30_000;
    private static final int TIMEOUT_CARD_MS = 20_000;
    private static final int TIMEOUT_ENERGY_SYS_MS = 65_000;
    private static final int TIMEOUT_IMPORT_MS = 120_000;

    private NativeUsageClient() {}

    public record ProviderEntry(String id, String label, String labelEn, boolean login, boolean hasKey, boolean active) {
        public String localizedLabel(boolean english) {
            return (english && !labelEn.isEmpty()) ? labelEn : (!label.isEmpty() ? label : id);
        }
    }

    public record ServerStatusBrief(String providerId, String providerLabel, String providerLabelEn, boolean loginMode, String model) {
        public String localizedLabel(boolean english) {
            return (english && !providerLabelEn.isEmpty()) ? providerLabelEn : (!providerLabel.isEmpty() ? providerLabel : providerId);
        }
    }

    public record OtherProviderState(ProviderEntry provider, UsageModels.LoginStatus loginStatus, UsageModels.BillingInfo billing) {}

    public record AccountOverview(
        ProviderEntry activeProvider, String activeModel,
        UsageModels.LoginStatus loginStatus, UsageModels.BillingInfo activeBilling,
        List<OtherProviderState> others
    ) {}

    public record UsageResult(boolean ok, UsageModels.UsageData data, String error) {}
    public record ImportResult(boolean ok, int files, long prompts, boolean aborted, String error) {}
    public record OpResult(boolean ok, String message, String error) {}
    public record ExportFileResult(boolean ok, String file, String error) {}
    public record LoginStatusResult(boolean ok, UsageModels.LoginStatus status, String error) {}
    public record BillingResult(boolean ok, UsageModels.BillingInfo info, String error) {}
    public record ProvidersResult(boolean ok, String activeId, List<ProviderEntry> providers, String error) {}
    public record StatusResult(boolean ok, ServerStatusBrief status, String error) {}
    public record AccountOverviewResult(boolean ok, AccountOverview overview, String error) {}
    public record EnergyResult(boolean ok, EnergyModels.EnergyReport report, String error) {}
    public record EnergyPairResult(EnergyResult today, EnergyResult detail) {}
    public record EnergySystemResult(boolean ok, EnergyModels.EnergySystemStats sys, String message, String error) {}
    public record SessionTitlesResult(boolean ok, Map<String, String> titles, String error) {}

    interface OverviewFetcher {
        StatusResult fetchServerStatus();
        ProvidersResult fetchProviders();
        LoginStatusResult fetchQuota(boolean forceRefresh);
        BillingResult fetchBilling(String providerId, boolean forceRefresh);
    }

    private record ActiveAccountPart(UsageModels.LoginStatus loginStatus, UsageModels.BillingInfo activeBill, String activeErr) {}
    private record OverviewTask(int kind, String providerId) {}

    public static UsageResult fetchUsage(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/usage?detail=quarter", TIMEOUT_USAGE_MS);
        return res.ok() ? parseUsageBody(res.body(), TimeZone.getDefault()) : new UsageResult(false, null, errOf(res.error()));
    }

    public static ImportResult importUsage(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/usage/import", Map.of(), TIMEOUT_IMPORT_MS);
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseImportBody(res.body(), res.statusCode(), res.error());
        return new ImportResult(false, 0, 0L, false, errOf(res.error()));
    }

    public static OpResult setUsageRecording(Context ctx, boolean enabled) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/usage/set", Map.of("off", !enabled), TIMEOUT_STD_MS);
        return parseOpResponse(res);
    }

    public static OpResult clearUsageMonth(Context ctx, long fromMs, long toMs) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("from", fromMs);
        body.put("to", toMs);
        return parseOpResponse(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/usage/clear", body, TIMEOUT_USAGE_MS));
    }

    public static OpResult clearUsageAll(Context ctx) {
        return parseOpResponse(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/usage/clear", Map.of("all", true), TIMEOUT_USAGE_MS));
    }

    public static ExportFileResult uploadUsageCardPng(Context ctx, String fileName, byte[] pngBytes) {
        if (fileName == null || fileName.isEmpty() || pngBytes == null || pngBytes.length < 100) {
            return new ExportFileResult(false, "", "bad image");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", fileName);
        body.put("data", Base64.getEncoder().encodeToString(pngBytes));
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/usage/card", body, TIMEOUT_CARD_MS);
        return parseExportFileResponse(res);
    }

    public static LoginStatusResult fetchQuota(Context ctx, boolean forceRefresh) {
        String path = forceRefresh ? "/api/login/status?refresh=quota" : "/api/login/status";
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path, forceRefresh ? TIMEOUT_QUOTA_REFRESH_MS : TIMEOUT_STD_MS);
        return res.ok() ? parseLoginStatusBody(res.body()) : new LoginStatusResult(false, null, errOf(res.error()));
    }

    public static BillingResult fetchBilling(Context ctx, String providerId, boolean forceRefresh) {
        String id = providerId == null ? "" : providerId.trim();
        String path = "/api/billing?id=" + Uri.encode(id) + (forceRefresh ? "&refresh=1" : "");
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path, TIMEOUT_STD_MS);
        return res.ok() ? parseBillingBody(res.body(), TimeZone.getDefault()) : new BillingResult(false, null, errOf(res.error()));
    }

    public static ProvidersResult fetchProviders(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/providers", TIMEOUT_STD_MS);
        return res.ok() ? parseProvidersBody(res.body()) : new ProvidersResult(false, "", List.of(), errOf(res.error()));
    }

    public static StatusResult fetchServerStatus(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/status", TIMEOUT_STATUS_MS);
        return res.ok() ? parseServerStatusBody(res.body()) : new StatusResult(false, null, errOf(res.error()));
    }

    /** 对齐 09b-quota-brief.js loadAcctCard：拉当前活跃接口额度/账单 + 其他已配接口明细。 */
    public static AccountOverviewResult fetchAccountOverview(Context ctx, boolean forceRefresh) {
        return fetchAccountOverviewInternal(ctx, forceRefresh, true);
    }

    /** 仅拉取当前活跃接口的额度/账单摘要（/api/status + /api/providers + 当前活跃接口），跳过其他接口顺序轮询。 */
    public static AccountOverviewResult fetchActiveAccountBrief(Context ctx, boolean forceRefresh) {
        return fetchAccountOverviewInternal(ctx, forceRefresh, false);
    }

    private static AccountOverviewResult fetchAccountOverviewInternal(Context ctx, boolean forceRefresh, boolean includeOthers) {
        OverviewFetcher fetcher = new OverviewFetcher() {
            @Override public StatusResult fetchServerStatus() { return NativeUsageClient.fetchServerStatus(ctx); }
            @Override public ProvidersResult fetchProviders() { return NativeUsageClient.fetchProviders(ctx); }
            @Override public LoginStatusResult fetchQuota(boolean force) { return NativeUsageClient.fetchQuota(ctx, force); }
            @Override public BillingResult fetchBilling(String providerId, boolean force) { return NativeUsageClient.fetchBilling(ctx, providerId, force); }
        };
        return fetchAccountOverviewWith(fetcher, forceRefresh, includeOthers, null);
    }

    static AccountOverviewResult fetchAccountOverviewWith(
        OverviewFetcher fetcher, boolean forceRefresh, boolean includeOthers, ExecutorService executor
    ) {
        ParallelNet.Pair<StatusResult, ProvidersResult> meta = ParallelNet.pair(
            executor,
            fetcher::fetchServerStatus, () -> new StatusResult(false, null, "?"),
            fetcher::fetchProviders, () -> new ProvidersResult(false, "", List.of(), "?"));
        StatusResult stRes = meta.first() != null ? meta.first() : new StatusResult(false, null, "?");
        ProvidersResult pvRes = meta.second() != null ? meta.second() : new ProvidersResult(false, "", List.of(), "?");
        if (!stRes.ok() && !pvRes.ok()) {
            String err = (stRes.error() != null && !stRes.error().isEmpty()) ? stRes.error() : errOf(pvRes.error());
            return new AccountOverviewResult(false, null, err);
        }
        ServerStatusBrief st = stRes.status();
        List<ProviderEntry> all = pvRes.ok() ? pvRes.providers() : List.of();
        ProviderEntry active = null;
        String activeId = st != null && !st.providerId().isEmpty() ? st.providerId() : pvRes.activeId();
        for (ProviderEntry p : all) {
            if (p.id().equals(activeId) || (active == null && p.active())) active = p;
        }
        if (active == null && st != null && !st.providerId().isEmpty()) {
            active = new ProviderEntry(st.providerId(), st.providerLabel(), st.providerLabelEn(), st.loginMode(), !st.loginMode(), true);
        }
        if (active == null) {
            return new AccountOverviewResult(true, new AccountOverview(null, st == null ? "" : st.model(), null, null, List.of()), "");
        }

        if (!includeOthers) {
            ActiveAccountPart ap = fetchActivePart(fetcher, active, forceRefresh);
            return new AccountOverviewResult(true,
                new AccountOverview(active, st == null ? "" : st.model(), ap.loginStatus(), ap.activeBill(), List.of()), ap.activeErr());
        }

        boolean needOtherLogin = false;
        List<OverviewTask> tasks = new ArrayList<>();
        tasks.add(new OverviewTask(0, active.id()));
        for (ProviderEntry p : all) {
            if (!p.id().equals(active.id()) && p.login()) { needOtherLogin = true; break; }
        }
        int otherLoginTaskIdx = -1;
        if (needOtherLogin && !active.login()) {
            otherLoginTaskIdx = tasks.size();
            tasks.add(new OverviewTask(1, ""));
        }
        int otherBillingStartIdx = tasks.size();
        for (ProviderEntry p : all) {
            if (!p.id().equals(active.id()) && !p.login() && p.hasKey()) {
                tasks.add(new OverviewTask(2, p.id()));
            }
        }

        final ProviderEntry activeEntry = active;
        List<Object> results = ParallelNet.mapOrdered(executor, tasks, t -> switch (t.kind()) {
            case 0 -> fetchActivePart(fetcher, activeEntry, forceRefresh);
            case 1 -> fetcher.fetchQuota(false);
            default -> fetcher.fetchBilling(t.providerId(), forceRefresh);
        }, t -> switch (t.kind()) {
            case 0 -> new ActiveAccountPart(null, null, "?");
            case 1 -> new LoginStatusResult(false, null, "?");
            default -> new BillingResult(false, null, "?");
        });

        ActiveAccountPart ap = (ActiveAccountPart) results.get(0);
        UsageModels.LoginStatus loginStatus = ap.loginStatus();
        UsageModels.BillingInfo activeBill = ap.activeBill();
        String activeErr = ap.activeErr();

        UsageModels.LoginStatus otherLogin = loginStatus;
        if (otherLoginTaskIdx >= 0) {
            LoginStatusResult lRes = (LoginStatusResult) results.get(otherLoginTaskIdx);
            if (lRes != null && lRes.ok()) otherLogin = lRes.status();
        } else if (needOtherLogin && otherLogin == null && !Thread.currentThread().isInterrupted()) {
            try {
                LoginStatusResult lRes = fetcher.fetchQuota(false);
                if (lRes != null && lRes.ok()) otherLogin = lRes.status();
            } catch (RuntimeException ignored) { /* 隔离其他登录态回退拉取异常 */ }
        }

        List<OtherProviderState> others = new ArrayList<>();
        int billingCursor = otherBillingStartIdx;
        for (ProviderEntry p : all) {
            if (p.id().equals(active.id())) continue;
            if (p.login()) {
                if (otherLogin != null && otherLogin.loggedIn()) others.add(new OtherProviderState(p, otherLogin, null));
            } else if (p.hasKey()) {
                BillingResult bRes = (BillingResult) results.get(billingCursor++);
                UsageModels.BillingInfo bi = (bRes != null && bRes.ok() && bRes.info() != null && bRes.info().error().isEmpty())
                    ? bRes.info() : null;
                others.add(new OtherProviderState(p, null, bi));
            }
        }
        AccountOverview ov = new AccountOverview(active, st == null ? "" : st.model(), loginStatus, activeBill, Collections.unmodifiableList(others));
        return new AccountOverviewResult(true, ov, activeErr);
    }

    private static ActiveAccountPart fetchActivePart(OverviewFetcher fetcher, ProviderEntry active, boolean forceRefresh) {
        UsageModels.LoginStatus loginStatus = null;
        UsageModels.BillingInfo activeBill = null;
        String activeErr = "";
        if (active.login()) {
            LoginStatusResult lRes = fetcher.fetchQuota(forceRefresh);
            if (lRes != null && lRes.ok()) loginStatus = lRes.status();
            else activeErr = lRes == null ? "?" : lRes.error();
            if ((loginStatus == null || loginStatus.limits() == null) && !Thread.currentThread().isInterrupted()) {
                BillingResult bRes = fetcher.fetchBilling(active.id(), false);
                if (bRes != null && bRes.ok() && bRes.info() != null && bRes.info().error().isEmpty()) activeBill = bRes.info();
            }
        } else {
            BillingResult bRes = fetcher.fetchBilling(active.id(), forceRefresh);
            if (bRes != null && bRes.ok() && bRes.info() != null && bRes.info().error().isEmpty()) activeBill = bRes.info();
            else activeErr = bRes == null ? "?" : (bRes.ok() && bRes.info() != null ? bRes.info().error() : bRes.error());
        }
        return new ActiveAccountPart(loginStatus, activeBill, activeErr);
    }

    public static EnergyResult fetchEnergy(Context ctx, String view) {
        String v = EnergyModels.normalizeView(view);
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/energy?view=" + v, TIMEOUT_USAGE_MS);
        return res.ok() ? parseEnergyBody(res.body()) : new EnergyResult(false, null, errOf(res.error()));
    }

    /** 并行拉取「今日能耗」与详情视图能耗（当二者视图不同时并发执行，相同时复用单次请求）。 */
    public static EnergyPairResult fetchEnergyPair(Context ctx, boolean fetchToday, boolean needDetail, String view) {
        return fetchEnergyPairWith(v -> fetchEnergy(ctx, v), fetchToday, needDetail, view, null);
    }

    static EnergyPairResult fetchEnergyPairWith(
        Function<String, EnergyResult> fetcher, boolean fetchToday, boolean needDetail, String view, ExecutorService executor
    ) {
        String normView = EnergyModels.normalizeView(view);
        if (fetchToday && needDetail && !EnergyModels.VIEW_DAY.equals(normView)) {
            ParallelNet.Pair<EnergyResult, EnergyResult> pair = ParallelNet.pair(
                executor,
                () -> fetcher.apply(EnergyModels.VIEW_DAY), () -> new EnergyResult(false, null, "?"),
                () -> fetcher.apply(normView), () -> new EnergyResult(false, null, "?"));
            return new EnergyPairResult(pair.first(), pair.second());
        }
        EnergyResult tdR = fetchToday ? fetcher.apply(EnergyModels.VIEW_DAY) : null;
        EnergyResult detR = needDetail ? (fetchToday && EnergyModels.VIEW_DAY.equals(normView) ? tdR : fetcher.apply(normView)) : null;
        return new EnergyPairResult(tdR, detR);
    }

    public static EnergySystemResult queryEnergySystem(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/energy/system", Map.of(), TIMEOUT_ENERGY_SYS_MS);
        return res.ok() ? parseEnergySystemBody(res.body()) : new EnergySystemResult(false, null, errOf(res.error()), errOf(res.error()));
    }

    public static SessionTitlesResult fetchSessionTitles(Context ctx) {
        DevBridgeClient.SessionsResult res = DevBridgeClient.fetchSessions(ctx, 500);
        if (!res.ok() || res.page() == null) return new SessionTitlesResult(false, Map.of(), errOf(res.error()));
        Map<String, String> out = new LinkedHashMap<>();
        for (SessionSummary s : res.page().sessions()) {
            if (s != null && !s.id().isEmpty() && !s.title().isEmpty()) out.put(s.id(), s.title());
        }
        return new SessionTitlesResult(true, Collections.unmodifiableMap(out), "");
    }

    // ── 纯 JVM 可测响应解析器（按端点显式绑定 SettingsEnvelope 响应契约） ──

    public static UsageResult parseUsageBody(String body, TimeZone tz) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR);
        if (!v.ok()) return new UsageResult(false, null, errOf(v.error()));
        return new UsageResult(true, UsageModels.parseUsageFromObject(v.root(), tz), "");
    }

    public static ImportResult parseImportBody(String body) { return parseImportBody(body, 200, ""); }

    public static ImportResult parseImportBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.UsageImportVerdict v = SettingsEnvelope.evaluateUsageImport(body, statusCode, fallbackErr);
        return new ImportResult(v.ok(), v.files(), v.prompts(), v.aborted(), v.ok() ? "" : errOf(v.error()));
    }

    public static LoginStatusResult parseLoginStatusBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.DIAGNOSTIC_PAYLOAD, "loggedIn");
        if (!v.ok()) return new LoginStatusResult(false, null, errOf(v.error()));
        return new LoginStatusResult(true, UsageModels.parseLoginStatusFromObject(v.root()), "");
    }

    public static BillingResult parseBillingBody(String body, TimeZone tz) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR);
        if (v.root() == null) return new BillingResult(false, null, errOf(v.error()));
        UsageModels.BillingInfo b = UsageModels.parseBillingFromObject(v.root(), tz);
        if (!v.ok()) return new BillingResult(false, b, errOf(v.error()));
        return b.error().isEmpty() ? new BillingResult(true, b, "") : new BillingResult(false, b, b.error());
    }

    public static ProvidersResult parseProvidersBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR);
        if (!v.ok()) return new ProvidersResult(false, "", List.of(), errOf(v.error()));
        Map<String, Object> root = v.root();
        String active = MiniJson.str(root, "active", "");
        List<Object> arr = MiniJson.asArr(root.get("providers"));
        List<ProviderEntry> list = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> m = MiniJson.asObj(o);
            String id = MiniJson.str(m, "id", "");
            if (!id.isEmpty()) {
                list.add(new ProviderEntry(id, MiniJson.str(m, "label", id), MiniJson.str(m, "labelEn", ""),
                    MiniJson.bool(m, "login", false), MiniJson.bool(m, "hasKey", false), MiniJson.bool(m, "active", false)));
            }
        }
        return new ProvidersResult(true, active, Collections.unmodifiableList(list), "");
    }

    public static StatusResult parseServerStatusBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR);
        if (!v.ok()) return new StatusResult(false, null, errOf(v.error()));
        Map<String, Object> m = v.root();
        String pid = MiniJson.str(m, "provider", "");
        ServerStatusBrief s = new ServerStatusBrief(pid, MiniJson.str(m, "providerLabel", pid),
            MiniJson.str(m, "providerLabelEn", ""), "login".equals(MiniJson.str(m, "keyMode", "")), MiniJson.str(m, "model", ""));
        return new StatusResult(true, s, "");
    }

    public static EnergyResult parseEnergyBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR);
        if (!v.ok()) return new EnergyResult(false, null, errOf(v.error()));
        try { return new EnergyResult(true, EnergyModels.parseEnergyReport(body), ""); }
        catch (Exception e) { return new EnergyResult(false, null, errOf(e.getMessage())); }
    }

    public static EnergySystemResult parseEnergySystemBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.EXPLICIT_OK, "sys");
        if (!v.ok()) {
            String err = errOf(v.error());
            return new EnergySystemResult(false, null, v.message().isEmpty() ? err : v.message(), err);
        }
        try {
            EnergyModels.SystemQueryResult r = EnergyModels.parseSystemResult(body);
            return new EnergySystemResult(r.ok(), r.sys(), r.message(), r.ok() ? "" : errOf(r.message()));
        } catch (Exception e) {
            return new EnergySystemResult(false, null, errOf(e.getMessage()), errOf(e.getMessage()));
        }
    }

    public static OpResult parseOpBody(String body) { return parseOpBody(body, 200, ""); }

    public static OpResult parseOpBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, statusCode, fallbackErr, ResponseContract.EXPLICIT_OK);
        return new OpResult(v.ok(), v.message(), v.ok() ? "" : errOf(v.error()));
    }

    public static ExportFileResult parseExportFileBody(String body) { return parseExportFileBody(body, 200, ""); }

    public static ExportFileResult parseExportFileBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, statusCode, fallbackErr, ResponseContract.EXPLICIT_OK, "file");
        if (!v.ok()) return new ExportFileResult(false, "", errOf(v.error()));
        String file = MiniJson.str(v.root(), "file", "");
        return file.isEmpty() ? new ExportFileResult(false, "", errOf(v.message())) : new ExportFileResult(true, file, "");
    }

    private static OpResult parseOpResponse(DevBridgeClient.FetchResult res) {
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseOpBody(res.body(), res.statusCode(), res.error());
        return new OpResult(false, "", errOf(res.error()));
    }

    private static ExportFileResult parseExportFileResponse(DevBridgeClient.FetchResult res) {
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseExportFileBody(res.body(), res.statusCode(), res.error());
        return new ExportFileResult(false, "", errOf(res.error()));
    }

    private static String errOf(String s) { return s == null || s.isEmpty() ? "?" : s; }
}
