package ha.chi.neo.ui.model;

import ha.chi.neo.ui.model.WorkIslandModels.GatewayIslandStatus;
import ha.chi.neo.ui.model.WorkIslandModels.HostIslandStatus;
import ha.chi.neo.ui.model.WorkIslandModels.StatusSummary;

/** Tier-1 Pure-JVM regression tests for WorkIslandModels. */
public final class WorkIslandModelsTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        // 1. Gateway status parsing
        GatewayIslandStatus gw = WorkIslandModels.parseGatewayStatus(
            "{\"supported\":true,\"builtin\":true,\"wanted\":true,\"started\":true,\"error\":null}");
        check(gw.supported() && gw.builtin() && gw.wanted() && gw.started() && gw.error().isEmpty(), "gateway ok status");

        GatewayIslandStatus gwErr = WorkIslandModels.parseGatewayStatus(
            "{\"supported\":false,\"builtin\":false,\"wanted\":false,\"started\":false,\"error\":{\"code\":\"blocked\",\"detail\":\"denied\"}}");
        check(!gwErr.supported() && "denied".equals(gwErr.error()), "gateway nested error parsing");

        // 2. Host status parsing
        HostIslandStatus host = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"builtin\":true,\"sdk\":36,\"systemSupported\":true,\"canPostPromoted\":true,"
            + "\"lastPromotable\":true,\"notifEnabled\":true,\"chEnabled\":true,\"systemIsland\":true,\"iconMode\":\"ring\"}");
        check(host.ok() && host.sdk() == 36 && host.systemSupported() && host.canPostPromoted(), "host API 36 ok");
        check("ring".equals(host.iconMode()), "iconMode parsed as ring");

        HostIslandStatus unsup = WorkIslandModels.parseHostStatus("{\"ok\":true,\"state\":\"unsupported\"}");
        check(unsup.isUnsupported(), "unsupported state recognized");
        HostIslandStatus emptyErr = WorkIslandModels.parseHostStatus("{\"ok\":false,\"message\":\"\"}");
        check(!emptyErr.isUnsupported() && !emptyErr.ok(), "empty priv error must NOT be misclassified as unsupported");

        // 3. Status classification across all UI states
        StatusSummary s1 = WorkIslandModels.classify(host);
        check("ok".equals(s1.pillKind()) && "系统实时通知已就绪".equals(s1.detailKey())
            && !s1.showNotifBtn() && !s1.showPromoBtn() && !s1.showOverlayBtn(), "API 36 promoted ready");

        HostIslandStatus noPromo = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"sdk\":36,\"systemSupported\":true,\"canPostPromoted\":false,\"notifEnabled\":true,\"chEnabled\":true,\"systemIsland\":true}");
        StatusSummary s2 = WorkIslandModels.classify(noPromo);
        check("warn".equals(s2.pillKind()) && s2.showPromoBtn() && !s2.showNotifBtn() && !s2.showOverlayBtn(), "API 36 promo missing");

        HostIslandStatus noNotif = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"sdk\":36,\"systemSupported\":true,\"canPostPromoted\":false,\"notifEnabled\":false,\"chEnabled\":true,\"systemIsland\":true}");
        StatusSummary s3 = WorkIslandModels.classify(noNotif);
        check("warn".equals(s3.pillKind()) && s3.showNotifBtn() && !s3.showPromoBtn() && !s3.showOverlayBtn(), "notif disabled warning");

        HostIslandStatus api36SysOff = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"sdk\":36,\"systemSupported\":true,\"notifEnabled\":true,\"chEnabled\":true,\"systemIsland\":false}");
        StatusSummary s4 = WorkIslandModels.classify(api36SysOff);
        check("neutral".equals(s4.pillKind()) && "已关闭系统实时通知，当前以同卡进度通知显示，也可开启悬浮胶囊兜底。".equals(s4.detailKey()),
            "API 36 systemIsland=false message accurate");

        HostIslandStatus progressOnly = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"sdk\":34,\"systemSupported\":false,\"notifEnabled\":true,\"chEnabled\":true,\"systemIsland\":true}");
        StatusSummary s5 = WorkIslandModels.classify(progressOnly);
        check("neutral".equals(s5.pillKind()) && "进度通知".equals(s5.pillLabelKey())
            && "当前系统低于 Android 16，将以同卡进度通知显示，也可开启悬浮胶囊兜底。".equals(s5.detailKey())
            && !s5.showOverlayBtn(), "API < 36 progress fallback");

        // 3b. Floating capsule overlay fallback states (Android < 16 & API 36 unpromoted)
        HostIslandStatus ovNeedPerm = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"sdk\":34,\"systemSupported\":false,\"notifEnabled\":true,\"chEnabled\":true,"
            + "\"overlay\":true,\"canDrawOverlays\":false,\"overlayY\":0.12,\"overlayOpacity\":0.72}");
        check(ovNeedPerm.overlay() && !ovNeedPerm.canDrawOverlays()
            && Math.abs(ovNeedPerm.overlayY() - 0.12) < 1e-6 && Math.abs(ovNeedPerm.overlayOpacity() - 0.72) < 1e-6,
            "overlay fields parsed accurately");
        StatusSummary s6 = WorkIslandModels.classify(ovNeedPerm);
        check("warn".equals(s6.pillKind()) && "待授权".equals(s6.pillLabelKey())
            && "已开启悬浮胶囊兜底，但尚未授予悬浮窗权限。".equals(s6.detailKey())
            && s6.showOverlayBtn() && !s6.showPromoBtn() && !s6.showNotifBtn(), "overlay permission missing");

        HostIslandStatus ovReady = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"sdk\":34,\"systemSupported\":false,\"notifEnabled\":true,\"chEnabled\":true,"
            + "\"overlay\":true,\"canDrawOverlays\":true}");
        StatusSummary s7 = WorkIslandModels.classify(ovReady);
        check("ok".equals(s7.pillKind()) && "已就绪".equals(s7.pillLabelKey())
            && "悬浮胶囊兜底已就绪".equals(s7.detailKey()) && !s7.showOverlayBtn(), "overlay ready on Android < 16");

        HostIslandStatus api36NoPromoAndNoOv = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"sdk\":36,\"systemSupported\":true,\"canPostPromoted\":false,\"notifEnabled\":true,"
            + "\"chEnabled\":true,\"systemIsland\":true,\"overlay\":true,\"canDrawOverlays\":false}");
        StatusSummary s8 = WorkIslandModels.classify(api36NoPromoAndNoOv);
        check("warn".equals(s8.pillKind()) && s8.showPromoBtn() && s8.showOverlayBtn(),
            "API 36 unpromoted + overlay unpermitted surfaces both grant buttons");

        HostIslandStatus api36SysOffOvReady = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"sdk\":36,\"systemSupported\":true,\"notifEnabled\":true,\"chEnabled\":true,"
            + "\"systemIsland\":false,\"overlay\":true,\"canDrawOverlays\":true}");
        StatusSummary s9 = WorkIslandModels.classify(api36SysOffOvReady);
        check("ok".equals(s9.pillKind()) && "悬浮胶囊兜底已就绪".equals(s9.detailKey()),
            "API 36 systemIsland=false with overlay ready");

        HostIslandStatus api36NoPromoOvReady = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"sdk\":36,\"systemSupported\":true,\"canPostPromoted\":false,\"notifEnabled\":true,"
            + "\"chEnabled\":true,\"systemIsland\":true,\"overlay\":true,\"canDrawOverlays\":true}");
        StatusSummary s10 = WorkIslandModels.classify(api36NoPromoOvReady);
        check("ok".equals(s10.pillKind()) && "悬浮胶囊兜底已就绪".equals(s10.detailKey()) && s10.showPromoBtn() && !s10.showOverlayBtn(),
            "API 36 unpromoted with overlay ready shows ok fallback + optional promo upgrade");

        HostIslandStatus api36LiveReadyOvUnperm = WorkIslandModels.parseHostStatus(
            "{\"ok\":true,\"sdk\":36,\"systemSupported\":true,\"canPostPromoted\":true,\"notifEnabled\":true,"
            + "\"chEnabled\":true,\"systemIsland\":true,\"overlay\":true,\"canDrawOverlays\":false}");
        StatusSummary s11 = WorkIslandModels.classify(api36LiveReadyOvUnperm);
        check("ok".equals(s11.pillKind()) && "系统实时通知已就绪".equals(s11.detailKey()) && !s11.showOverlayBtn(),
            "API 36 system Live Update ready is NOT downgraded by unpermitted overlay");

        // 4. Icon mode normalization
        check("action".equals(WorkIslandModels.normalizeIconMode(null)), "iconMode null -> action");
        check("action".equals(WorkIslandModels.normalizeIconMode("bogus")), "iconMode invalid -> action");
        check("ring".equals(WorkIslandModels.normalizeIconMode("ring")), "iconMode ring");
        check("classic".equals(WorkIslandModels.normalizeIconMode("classic")), "iconMode classic");
        check("action".equals(WorkIslandModels.parseHostStatus("{\"ok\":true}").iconMode()), "missing iconMode defaults action");

        System.out.println("PASS WorkIslandModelsTest (" + passed + " checks)");
    }
}
