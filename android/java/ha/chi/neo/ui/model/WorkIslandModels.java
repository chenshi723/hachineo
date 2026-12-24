package ha.chi.neo.ui.model;

import java.util.List;
import java.util.Map;

/** Pure-JVM models, parsers and status classifier for Built-in Work Island (zero android.* / org.json.*). */
public final class WorkIslandModels {
    public static final String ICON_MODE_ACTION = "action";
    public static final String ICON_MODE_RING = "ring";
    public static final String ICON_MODE_CLASSIC = "classic";
    public static final List<String> ICON_MODE_KEYS = List.of(ICON_MODE_ACTION, ICON_MODE_RING, ICON_MODE_CLASSIC);

    private WorkIslandModels() {}

    public record GatewayIslandStatus(boolean supported, boolean builtin, boolean wanted, boolean started, String error) {
        public static final GatewayIslandStatus EMPTY = new GatewayIslandStatus(false, false, false, false, "");
    }

    public record HostIslandStatus(
            boolean ok,
            boolean builtin,
            int sdk,
            boolean systemSupported,
            boolean canPostPromoted,
            boolean lastPromotable,
            boolean notifEnabled,
            boolean chEnabled,
            boolean systemIsland,
            String iconMode,
            boolean overlay,
            boolean canDrawOverlays,
            double overlayY,
            double overlayOpacity,
            String state,
            String message) {
        public static final HostIslandStatus UNSUPPORTED = new HostIslandStatus(
            false, false, 0, false, false, false, true, true, true, ICON_MODE_ACTION,
            false, false, 0.02, 0.78, "unsupported", "");

        public boolean isUnsupported() {
            return "unsupported".equals(state);
        }
    }

    public record StatusSummary(
            String pillKind,
            String pillLabelKey,
            String detailKey,
            boolean showNotifBtn,
            boolean showPromoBtn,
            boolean showOverlayBtn) {}

    public static GatewayIslandStatus parseGatewayStatus(String json) {
        Map<String, Object> m = obj(MiniJson.parse(json));
        if (m.isEmpty()) return GatewayIslandStatus.EMPTY;
        String err = "";
        Object rawErr = m.get("error");
        if (rawErr instanceof Map<?, ?> em) {
            Map<String, Object> eo = obj(em);
            err = s(eo, "detail", s(eo, "code", ""));
        } else if (rawErr != null) {
            err = String.valueOf(rawErr);
        }
        return new GatewayIslandStatus(
            b(m, "supported", false),
            b(m, "builtin", false),
            b(m, "wanted", false),
            b(m, "started", false),
            err);
    }

    public static HostIslandStatus parseHostStatus(String json) {
        Map<String, Object> m = obj(MiniJson.parse(json));
        if (m.isEmpty()) return HostIslandStatus.UNSUPPORTED;
        return new HostIslandStatus(
            b(m, "ok", false),
            b(m, "builtin", false),
            Math.max(0, ni(m, "sdk", 0)),
            b(m, "systemSupported", false),
            b(m, "canPostPromoted", false),
            b(m, "lastPromotable", false),
            b(m, "notifEnabled", true),
            b(m, "chEnabled", true),
            b(m, "systemIsland", true),
            normalizeIconMode(s(m, "iconMode", ICON_MODE_ACTION)),
            b(m, "overlay", false),
            b(m, "canDrawOverlays", false),
            nd(m, "overlayY", 0.02),
            nd(m, "overlayOpacity", 0.78),
            s(m, "state", ""),
            s(m, "message", s(m, "error", "")));
    }

    public static StatusSummary classify(HostIslandStatus st) {
        if (st == null || !st.ok()) {
            return new StatusSummary("warn", "未就绪", "读取失败", false, false, false);
        }
        boolean needNtf = !st.notifEnabled() || !st.chEnabled();
        boolean systemLiveReady = st.systemSupported() && st.systemIsland() && !needNtf && st.canPostPromoted();
        boolean overlayReady = st.overlay() && st.canDrawOverlays();
        boolean needPromo = st.systemSupported() && st.systemIsland() && !needNtf && !st.canPostPromoted();
        boolean needOverlay = !systemLiveReady && st.overlay() && !st.canDrawOverlays();
        if (needNtf) {
            return new StatusSummary("warn", "待授权", "系统设置里关掉了本应用通知或工作岛渠道。", true, false, needOverlay);
        }
        if (systemLiveReady) {
            return new StatusSummary("ok", "已就绪", "系统实时通知已就绪", false, false, false);
        }
        if (needPromo && overlayReady) {
            return new StatusSummary("ok", "已就绪", "悬浮胶囊兜底已就绪", false, true, false);
        }
        if (needPromo) {
            return new StatusSummary("warn", "待授权", "系统尚未允许本应用显示实时通知，未开启前将以普通进度通知显示。", false, true, needOverlay);
        }
        if (needOverlay) {
            return new StatusSummary("warn", "待授权", "已开启悬浮胶囊兜底，但尚未授予悬浮窗权限。", false, false, true);
        }
        if (overlayReady) {
            return new StatusSummary("ok", "已就绪", "悬浮胶囊兜底已就绪", false, false, false);
        }
        if (st.systemSupported()) {
            return new StatusSummary("neutral", "进度通知", "已关闭系统实时通知，当前以同卡进度通知显示，也可开启悬浮胶囊兜底。", false, false, false);
        }
        return new StatusSummary("neutral", "进度通知", "当前系统低于 Android 16，将以同卡进度通知显示，也可开启悬浮胶囊兜底。", false, false, false);
    }

    public static String normalizeIconMode(String raw) {
        if (ICON_MODE_RING.equals(raw)) return ICON_MODE_RING;
        if (ICON_MODE_CLASSIC.equals(raw)) return ICON_MODE_CLASSIC;
        return ICON_MODE_ACTION;
    }

    private static Map<String, Object> obj(Object o) { return MiniJson.asObj(o); }
    private static String s(Map<String, Object> m, String k, String d) { return MiniJson.str(m, k, d); }
    private static boolean b(Map<String, Object> m, String k, boolean d) { return MiniJson.bool(m, k, d); }
    private static int ni(Map<String, Object> m, String k, int d) { return MiniJson.numInt(m, k, d); }
    private static double nd(Map<String, Object> m, String k, double d) {
        Object v = m == null ? null : m.get(k);
        if (v instanceof Number n) {
            double x = n.doubleValue();
            if (Double.isFinite(x)) return x;
        }
        return d;
    }
}
