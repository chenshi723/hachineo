package ha.chi.neo.ui.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** SettingsDeviceModels 的设备文案、厂商指引与无线 ADB 状态表助手（保持 ui/model 单文件 ≤ 300 行）。 */
public final class SettingsDeviceLabels {
    private SettingsDeviceLabels() {}

    static String detectVendorKey(String manufacturer) {
        if (manufacturer == null || manufacturer.isBlank()) return "default";
        String v = manufacturer.trim().toLowerCase(Locale.ROOT);
        if (v.contains("nubia") || v.contains("redmagic")) return "nubia";
        if (v.contains("zte")) return "zte";
        if (v.contains("xiaomi") || v.contains("redmi") || v.contains("poco")) return "xiaomi";
        if (v.contains("oppo") || v.contains("oneplus") || v.contains("realme")) return "oppo";
        if (v.contains("vivo") || v.contains("iqoo")) return "vivo";
        if (v.contains("huawei") || v.contains("honor")) return "huawei";
        return v.contains("samsung") ? "samsung" : (v.contains("meizu") ? "meizu" : "default");
    }

    public static String bgFreezeGuideText(String vendorKey) {
        return bgFreezeGuideText(vendorKey, false);
    }

    public static String bgFreezeGuideText(String vendorKey, boolean isCodex) {
        String app = isCodex ? "Codnexture" : "HachiNeo";
        return switch (vendorKey == null ? "default" : vendorKey) {
            case "nubia" -> "红魔 / 努比亚：应用信息 → 应用的电池用量 → 电池优化 → 后台运行：允许（自启动也选允许，开机激活 Shizuku、更新后自动恢复都靠它）";
            case "zte" -> "中兴：应用信息 → 应用的电池用量 → 电池优化 → 后台运行：允许，自启动：允许";
            case "xiaomi" -> "小米 / 红米：应用信息 → 省电策略：无限制，自启动打开（常见路径，可能因系统版本不同）";
            case "oppo" -> "OPPO / 一加 / 真我：应用信息 → 耗电管理 → 允许后台行为、允许自启动（常见路径）";
            case "vivo" -> "vivo / iQOO：设置 → 电池 → 后台耗电管理 → " + app + " 允许后台高耗电；i管家里允许自启动（常见路径）";
            case "huawei" -> "华为 / 荣耀：设置 → 应用启动管理 → " + app + " 关闭「自动管理」，手动允许自启动和后台活动（常见路径）";
            case "samsung" -> "三星：应用信息 → 电池 → 选择「不受限制」，并在设备维护的后台使用限制中将 " + app + " 加入永不休眠应用（常见路径）";
            case "meizu" -> "魅族：手机管家 → 权限管理 → 后台管理 → " + app + " 设为「允许后台运行」，并允许自启动（常见路径）";
            default -> "在系统设置里给 " + app + " 允许后台运行、关闭电池优化、允许自启动（各家叫法不同）。";
        };
    }

    static String adbKeepaliveStateLabelKey(String state) {
        if (state == null) return "";
        return switch (state) {
            case "ready" -> "本机 ADB 通道已就绪";
            case "preparing" -> "正在建立本机 ADB 通道…";
            case "conflict" -> "系统正在使用另一个 ADB 端口。";
            case "waiting" -> "等待本机 ADB 通道。手机重启后请先连 Wi-Fi 激活 Shizuku。";
            case "binder" -> "ADB 已连接，等待 Shizuku 授权就绪。";
            case "unauthorized" -> "本机 ADB 尚未获系统授权。请检查系统调试授权，需要时重新配对。";
            case "unavailable" -> "本机 ADB 通道暂不可用，将自动重试。如果调试授权已撤销，可重新配对。";
            default -> "";
        };
    }

    public static String privCallerLabelZh(String by) {
        return privCallerLabelZh(by, false);
    }

    public static String privCallerLabelZh(String by, boolean isCodex) {
        return by == null ? "" : switch (by) {
            case "claude", "agy" -> "Antigravity";
            case "codex" -> "Codex";
            case "terminal" -> "终端";
            case "gateway" -> isCodex ? "Codnexture" : "HachiNeo";
            case "cc-mem" -> "内存管家";
            case "other" -> "其他";
            default -> by;
        };
    }

    static Map<String, String> buildDeviceToolLabels() {
        String[] kv = {
            "device_status", "设备状态", "notify", "发通知", "clipboard_read", "读剪贴板",
            "clipboard_write", "写剪贴板", "open", "打开应用 / 链接 / 日历…", "share_file", "分享文件",
            "app_list", "已装应用列表", "screen_read", "读屏", "screen_tap", "点按",
            "screen_swipe", "滑动 / 滚动", "screen_type", "输入文字", "screen_key", "返回 / 主页等按键",
            "screenshot", "截屏"
        };
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return Collections.unmodifiableMap(m);
    }
}
