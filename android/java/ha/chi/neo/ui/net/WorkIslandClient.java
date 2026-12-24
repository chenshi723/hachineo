package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.WorkIslandModels;
import ha.chi.neo.ui.model.WorkIslandModels.GatewayIslandStatus;
import ha.chi.neo.ui.model.WorkIslandModels.HostIslandStatus;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;

/** HTTP client for Built-in Work Island gateway & host status / toggles / 10s preview. */
public final class WorkIslandClient {
    private static final int TIMEOUT_FAST_MS = 10_000, TIMEOUT_STD_MS = 15_000;

    private WorkIslandClient() {}

    public record GatewayResult(boolean ok, GatewayIslandStatus status, String error) {}
    public record HostResult(boolean ok, HostIslandStatus status, String error) {}
    public record OpResult(boolean ok, String message) {}
    public record Bundle(GatewayResult gateway, HostResult host) {}

    public static GatewayResult fetchGatewayStatus(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/work-island", TIMEOUT_FAST_MS);
        return r.ok() ? parseGatewayBody(r.body()) : new GatewayResult(false, null, errOf(r.error()));
    }

    public static HostResult fetchHostStatus(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/app/island_status", TIMEOUT_STD_MS);
        return r.ok() ? parseHostBody(r.body()) : new HostResult(false, null, errOf(r.error()));
    }

    /** 并行拉取网关开关态与宿主权限态（/api/work-island + /api/app/island_status）。 */
    public static Bundle fetchBundle(Context ctx) {
        return fetchBundleWith(() -> fetchGatewayStatus(ctx), () -> fetchHostStatus(ctx), null);
    }

    static Bundle fetchBundleWith(Supplier<GatewayResult> gwCall, Supplier<HostResult> hostCall, ExecutorService exec) {
        var pair = ParallelNet.pair(exec,
            gwCall, () -> new GatewayResult(false, null, "?"),
            hostCall, () -> new HostResult(false, null, "?"));
        return new Bundle(pair.first(), pair.second());
    }

    public static OpResult setEnabled(Context ctx, boolean enabled) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/settings", Map.of("builtinWorkIsland", enabled), TIMEOUT_STD_MS);
        return r.ok() ? parseOpBody(r.body()) : new OpResult(false, errOf(r.error()));
    }

    public static HostResult setHostOption(Context ctx, Map<String, Object> patchMap) {
        Map<String, Object> body = patchMap == null ? Collections.emptyMap() : patchMap;
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/app/island_set", body, TIMEOUT_STD_MS);
        return r.ok() ? parseHostBody(r.body()) : new HostResult(false, null, errOf(r.error()));
    }

    public static HostResult preview(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/app/island_preview", Map.of(), TIMEOUT_STD_MS);
        return r.ok() ? parseHostBody(r.body()) : new HostResult(false, null, errOf(r.error()));
    }

    public static OpResult openPromoSettings(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/app/island_promo_settings", Map.of(), TIMEOUT_FAST_MS);
        return r.ok() ? parseOpBody(r.body()) : new OpResult(false, errOf(r.error()));
    }

    public static OpResult openOverlaySettings(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/app/island_overlay_settings", Map.of(), TIMEOUT_FAST_MS);
        return r.ok() ? parseOpBody(r.body()) : new OpResult(false, errOf(r.error()));
    }

    // ── Pure-JVM Testable Parsers ────────────────────────────────────────────

    public static GatewayResult parseGatewayBody(String body) {
        try {
            Object raw = MiniJson.parse(body);
            if (!(raw instanceof Map<?, ?>)) return new GatewayResult(false, null, "invalid work-island object");
            Map<String, Object> m = MiniJson.asObj(raw);
            if (isErrorObj(m)) return new GatewayResult(false, null, extractMsg(m));
            return new GatewayResult(true, WorkIslandModels.parseGatewayStatus(body), "");
        } catch (Exception e) {
            return new GatewayResult(false, null, parseErr(e));
        }
    }

    public static HostResult parseHostBody(String body) {
        try {
            Object raw = MiniJson.parse(body);
            if (!(raw instanceof Map<?, ?>)) return new HostResult(false, null, "invalid island status object");
            Map<String, Object> m = MiniJson.asObj(raw);
            HostIslandStatus st = WorkIslandModels.parseHostStatus(body);
            if (st.isUnsupported()) return new HostResult(true, st, "");
            if (!st.ok()) return new HostResult(false, st, extractMsg(m));
            return new HostResult(true, st, "");
        } catch (Exception e) {
            return new HostResult(false, null, parseErr(e));
        }
    }

    public static OpResult parseOpBody(String body) {
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(body));
            boolean ok = !isErrorObj(m);
            return new OpResult(ok, extractMsg(m));
        } catch (Exception e) {
            return new OpResult(false, parseErr(e));
        }
    }

    private static boolean isErrorObj(Map<String, Object> m) {
        if (m.get("ok") instanceof Boolean b && !b) return true;
        Object err = m.get("error");
        return err instanceof String s && !s.isEmpty();
    }

    private static String extractMsg(Map<String, Object> m) {
        String msg = MiniJson.str(m, "message", "");
        if (!msg.isEmpty()) return msg;
        Object err = m.get("error");
        return err instanceof String s ? s : "";
    }

    private static String errOf(String e) { return (e == null || e.isEmpty()) ? "request failed" : e; }
    private static String parseErr(Exception e) {
        String m = e == null ? null : e.getMessage();
        return (m == null || m.isEmpty()) ? "invalid json" : m;
    }
}
