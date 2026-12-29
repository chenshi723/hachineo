package ha.chi.neo.ui.settings;

import android.content.Context;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsDeviceModels.PrivSetupState;
import ha.chi.neo.ui.model.SettingsDeviceModels.PrivStatus;
import ha.chi.neo.ui.net.SettingsCoreClient.PrivActionResult;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.text.DateFormat;
import java.util.Date;
import java.util.Map;

/** {@link DeviceShizukuCard} 的状态文案推导、操作按钮编排与数据格式化辅助。 */
final class DeviceShizukuCardHelper {
    record TextWithKind(String kind, String text) {}

    interface ActionHost {
        TextView addActBtn(String label, String variant, boolean enabled, Runnable onClick);
        void runPrivOp(String ep, Map<String, Object> body, long pollMs);
        void openDownloadUrl();
        void onRequestPermission();
        void openAppSettings();
        void ackBootMissed(long bootAtMin, TextView ackBtn);
        boolean isPairBoxVisible();
        void togglePairManual(PrivStatus st);
        void refreshStatus();
        void toggleAuditPanel();
        boolean isBootAcked(long bootAtMin);
    }

    private DeviceShizukuCardHelper() {}

    static PrivStatus unreachableStatus(String err) {
        return new PrivStatus(
            "unreachable", false, false, false, false, -1, 0,
            false, false, 0L, "", false, false, -1, false, false, 0L,
            true, false, err, PrivSetupState.IDLE, SettingsDeviceModels.BgFreezeGuide.NONE
        );
    }

    static boolean isWarnState(String state) {
        return "no_permission".equals(state) || "not_running".equals(state) || "not_installed".equals(state);
    }

    static String pillKind(PrivStatus st) {
        if (st.isUnsupported()) return "neutral";
        if (st.isSetupBusy()) return "warn";
        if (st.isOk()) return "ok";
        return isWarnState(st.state()) ? "warn" : "err";
    }

    static String pillLabel(PrivStatus st) {
        if (st.isUnsupported()) return NativeTheme.t("不可用");
        if (st.isSetupBusy()) return NativeTheme.t("进行中…");
        if (st.isOk()) return NativeTheme.t("已就绪");
        String key = switch (st.state()) {
            case "no_permission" -> "未授权";
            case "not_running" -> "未运行";
            case "not_installed" -> "未安装";
            case "unreachable" -> "连不上";
            default -> "状态未知";
        };
        return NativeTheme.t(key);
    }

    static TextWithKind resolveStateText(PrivStatus st) {
        if (st.isOk()) {
            String who = st.uid() == 0 ? "root" : (st.uid() == 2000 ? "shell" : "uid " + st.uid());
            String suffix = st.sui() ? " · Sui" : (st.version() > 0 ? " · Shizuku v" + st.version() : "");
            return new TextWithKind("ok", NativeTheme.f("✓ 已就绪 · 以 {0} 身份执行", who) + suffix);
        }
        if (st.isUnsupported()) return new TextWithKind("", NativeTheme.t("不可用"));
        String kind = isWarnState(st.state()) ? "warn" : "err";
        String base = switch (st.state()) {
            case "not_installed" -> NativeTheme.t("没装 Shizuku");
            case "not_running" -> NativeTheme.t("Shizuku 已安装，但服务没在运行（重启手机后需要在 Shizuku 里重新启动）");
            case "no_permission" -> NativeTheme.isCodex()
                ? NativeTheme.t("Shizuku 在运行，还没授权给 Codnexture")
                : NativeTheme.t("Shizuku 在运行，还没授权给 HachiNeo");
            case "unreachable" -> NativeTheme.t("连不上应用的后台服务")
                + (st.message().isEmpty() ? "" : "（" + st.message() + "）");
            default -> st.message().isEmpty() ? NativeTheme.t("状态未知") : st.message();
        };
        String suffix = "denied".equals(st.lastPermission()) ? NativeTheme.t("（上次被拒绝了）") : "";
        return new TextWithKind(kind, base + suffix);
    }

    static TextWithKind resolveSetupText(PrivStatus st, boolean bootAcked) {
        PrivSetupState su = st.setup();
        String sKind = "", sText = "";
        if (!su.message().isEmpty() && !(st.isOk() && !"done".equals(su.phase()))) {
            sKind = "error".equals(su.phase()) ? "err" : ("done".equals(su.phase()) ? "ok" : "warn");
            String prog = "downloading".equals(su.phase()) && su.total() > 0L
                ? "（" + fmtSize(su.done()) + " / " + fmtSize(su.total()) + "）"
                : "";
            sText = su.message() + prog;
        }
        if (st.needsPairing()) {
            sKind = "warn";
            String raw = st.pairingWasLost()
                ? NativeTheme.t("无线调试里 HachiNeo 的配对已被取消：现在还能用，但重启手机后没法自动激活。")
                : NativeTheme.t("Shizuku 不是由 HachiNeo 激活的：重启手机后 HachiNeo 没法自动激活它。配对一次即可。");
            sText = raw.replace("HachiNeo", NativeTheme.appLabel());
        }
        if (st.bootMissed() && !bootAcked) {
            sKind = "warn";
            String raw = NativeTheme.t("这次开机系统没通知 HachiNeo（被系统的「自启动」管理拦了），所以开机没能自动激活；打开 HachiNeo 时会补上。")
                + NativeTheme.t("想开机就激活：在应用详情里允许 HachiNeo 自启动 / 后台启动，下次开机生效。");
            sText = raw.replace("HachiNeo", NativeTheme.appLabel());
        }
        if (st.dev() && !st.isOk()) {
            sKind = "warn";
            sText = NativeTheme.t("在 Shizuku 应用里启动服务（建议开「开机启动（无线调试）」），并确认已授权给本应用。")
                + (st.message().isEmpty() ? "" : "（" + st.message() + "）");
        }
        return new TextWithKind(sKind, sText);
    }

    static void renderActions(PrivStatus st, ActionHost h) {
        boolean busy = st.isSetupBusy(), wl = st.wireless();
        if (!st.dev() && !st.isUnsupported()) {
            if (st.needsPairing() || st.adbKeepaliveNeedsRepair()) {
                String lbl = NativeTheme.t(st.pairingWasLost() || st.adbKeepaliveNeedsRepair() ? "重新配对" : "配对");
                h.addActBtn(lbl, "primary", !busy, () -> h.runPrivOp("/api/app/shz_repair", Map.of(), 500L));
            }
            if ("not_installed".equals(st.state())) {
                h.addActBtn(NativeTheme.t("一键安装并激活"), "primary", !busy, () -> h.runPrivOp("/api/app/shz_activate", Map.of(), 500L));
                h.addActBtn(UiCopy.install(), "ghost", !busy, () -> h.runPrivOp("/api/app/shz_install", Map.of(), 500L));
                h.addActBtn(NativeTheme.t("手动下载") + " ↗", "ghost", true, h::openDownloadUrl);
            } else if ("not_running".equals(st.state())) {
                if (wl) h.addActBtn(NativeTheme.t("一键激活（无线调试）"), "primary", !busy, () -> h.runPrivOp("/api/app/shz_activate", Map.of(), 500L));
                h.addActBtn(NativeTheme.t("打开 Shizuku"), "ghost", true, () -> h.runPrivOp("/api/priv/open", Map.of(), 0L));
            } else if ("no_permission".equals(st.state())) {
                String authLbl = NativeTheme.isCodex() ? NativeTheme.t("授权给 Codnexture") : NativeTheme.t("授权给 HachiNeo");
                h.addActBtn(authLbl, "primary", true, h::onRequestPermission);
            }
            if (st.bootMissed() && !h.isBootAcked(st.bootAtMin())) {
                h.addActBtn(NativeTheme.t("去允许自启动"), "ghost", true, h::openAppSettings);
                if (st.bootAtMin() > 0L) {
                    TextView ack = h.addActBtn(NativeTheme.t("已允许，下次开机再看"), "ghost", true, null);
                    ack.setOnClickListener(v -> h.ackBootMissed(st.bootAtMin(), ack));
                }
            } else {
                h.addActBtn(NativeTheme.t("去系统设置"), "ghost", true, h::openAppSettings);
            }
            if (wl && !"not_installed".equals(st.state())) {
                String pairLbl = NativeTheme.t(h.isPairBoxVisible() ? "收起" : "Shizuku 无线调试配对");
                h.addActBtn(pairLbl, "ghost", true, () -> h.togglePairManual(st));
            }
        }
        h.addActBtn(UiCopy.refresh(), "ghost", true, h::refreshStatus);
        if (!st.dev() && !st.isUnsupported()) h.addActBtn(NativeTheme.t("特权命令记录"), "ghost", true, h::toggleAuditPanel);
    }

    static int adbKeepaliveStateColor(NativeTheme theme, String state) {
        if ("ready".equals(state)) return theme.okColor;
        if ("unauthorized".equals(state) || "conflict".equals(state)) return theme.warnColor;
        return theme.fgMuted;
    }

    static String formatNoaskUntil(long untilMs) {
        String ts = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, DeviceShizukuViews.appLocale()).format(new Date(untilMs));
        return NativeTheme.f("已打开，{0} 自动关闭", ts);
    }

    static String autoRowTitle() {
        return NativeTheme.isCodex()
            ? NativeTheme.t("重启手机后自动重新激活（需连着 Wi‑Fi；会在开机时启动 Codnexture 后台服务）")
            : NativeTheme.t("重启手机后自动重新激活（需连着 Wi‑Fi；会在开机时启动 HachiNeo 后台服务）");
    }

    static String keepaliveConfirmBody() {
        return NativeTheme.t("开启后台保活增强？\n\n会改几项系统设置：幽灵进程上限（影响所有应用）、本应用的电池白名单与后台运行限制。关掉开关会恢复前两项。");
    }

    static String keepaliveResultMessage(boolean on, PrivActionResult r) {
        if (!r.ok()) return "✗ " + (r.message().isEmpty() ? UiCopy.failed() : r.message());
        if (!on) return NativeTheme.t("✓ 已恢复");
        String suffix = r.phantom().isEmpty() ? "" : NativeTheme.f("（幽灵进程上限 {0}）", r.phantom());
        return NativeTheme.t("✓ 已应用") + suffix;
    }

    static String noaskResultMessage(boolean on, PrivActionResult r) {
        if (!r.ok()) return "✗ " + (r.message().isEmpty() ? UiCopy.failed() : r.message());
        return NativeTheme.t(on ? "已打开：特权命令不再逐条确认" : "✓ 已关闭，恢复逐条确认");
    }

    static boolean isBootAcked(Context appCtx, long bootAt) {
        if (bootAt <= 0L) return false;
        try {
            long acked = Long.parseLong(UiPrefsStore.getString(appCtx, "cc.bootAck", "").trim());
            return Math.abs(bootAt - acked) <= 1L;
        } catch (NumberFormatException ignored) {
            /* 忽略空或格式错误的 bootAck 值 */
            return false;
        }
    }

    static CharSequence buildDescText(NativeTheme t) {
        String head = NativeTheme.isCodex()
            ? NativeTheme.t("开启后，终端里可用 <code>priv '命令'</code> 以 shell 身份执行（pm / am / settings / dumpsys / logcat / screencap…），Codex 也会用它。 没有 Shizuku 时基础开发功能照常，只是这些调试能力用不了。")
            : NativeTheme.t("开启后，终端里可用 <code>priv '命令'</code> 以 shell 身份执行（pm / am / settings / dumpsys / logcat / screencap…），Antigravity 也会用它。 没有 Shizuku 时基础开发功能照常，只是这些调试能力用不了。");
        return FormControlsKit.RichInlineText.parse(t,
            head + "<br>" + NativeTheme.t("荣耀 / 华为等系统会冻住后台的 Shizuku、拖慢激活：到系统应用管理 → Shizuku 里打开「忽略电池优化」防冻。"));
    }

    static String fmtSize(long bytes) {
        if (bytes <= 0L) return "0 MB";
        if (bytes >= (1L << 20)) return String.format(DeviceShizukuViews.appLocale(), "%.1f MB", bytes / 1048576.0);
        return String.format(DeviceShizukuViews.appLocale(), "%.0f KB", bytes / 1024.0);
    }

    static String digitsOnly(CharSequence cs) {
        StringBuilder sb = new StringBuilder();
        if (cs != null) {
            for (int i = 0; i < cs.length(); i++) {
                char c = cs.charAt(i);
                if (c >= '0' && c <= '9') sb.append(c);
            }
        }
        return sb.toString();
    }

    static int colorForKind(NativeTheme t, String k, int fb) {
        if ("ok".equals(k)) return t.okColor;
        if ("warn".equals(k)) return t.warnColor;
        if ("err".equals(k)) return t.errColor;
        return fb;
    }
}
