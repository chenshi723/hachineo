package ha.chi.neo;

import android.content.ComponentName;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 无障碍防护与组件名规范化协作者（M-20 / C5-12）。
 * - 保护支付、网银、2FA、密码管理与系统授权界面；
 * - 额外在自动化读屏/点按/输入/截屏入口拦截系统设置（com.android.settings）、Shizuku 与 HachiNeo/Codnexture 双生应用；
 * - 统一规范长短写无障碍组件名（pkg/.Cls 与 pkg/ha.chi.neo.Cls），避免双包共存时启用重复或关闭漏删。
 */
final class A11yProtect {
    private static final Set<String> SENSITIVE_APP_PACKAGES = new HashSet<>(Arrays.asList(
        // 系统权限、安装包确认、凭据与 VPN 授权框
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller", "com.miui.packageinstaller",
        "com.miui.securitycenter", "com.oplus.appdetail", "com.vivo.permissionmanager", "com.huawei.systemmanager",
        "com.android.vpndialogs", "com.android.credentialmanager", "com.android.keychain",
        // 支付与数字钱包
        "com.eg.android.AlipayGphone", "com.unionpay", "com.paypal.android.p2pmobile",
        "com.google.android.apps.walletnfcrel", "com.mipay.wallet", "com.huawei.wallet",
        "com.finshell.wallet", "com.nearme.atlas", "com.vivo.wallet",
        // 手机银行与金融客户端
        "com.icbc", "com.chinamworld.main", "com.chinamworld.bocmbci", "com.android.bankabc",
        "com.bankcomm.Bankcomm", "cmb.pb", "com.yitong.mbank.psbc", "com.ecitic.bank.mobile",
        "cn.com.spdb.mobilebank.per", "cn.com.cmbc.newmbank", "com.cebbank.mobile.cemb",
        "com.pingan.paces.ccms", "com.cib.cibmb", "com.hxb.mobile.client",
        "com.webank.wemoney", "com.mybank.android.phone", "hk.com.hsbc.hsbchkmobilebanking", "com.chase.sig.android",
        // 2FA 动态口令与密码管理器（TOTP 数字与明文密码条目常为普通 TextView，isPassword 拦不住）
        "com.google.android.apps.authenticator2", "com.azure.authenticator", "com.duosecurity.duomobile",
        "com.authy.authy", "com.beemdevelopment.aegis", "org.fedorahosted.freeotp", "org.fedorahosted.freeotpplus",
        "me.jmh.authenticatorpro", "com.twofasapp",
        "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.dashlane", "com.lastpass.lpandroid",
        "proton.android.pass", "com.kunzisoft.keepass.free", "com.kunzisoft.keepass.libre"
    ));

    private static final Set<String> SYSTEM_AND_SHIZUKU_PACKAGES = new HashSet<>(Arrays.asList(
        "com.android.settings",
        "moe.shizuku.privileged.api",
        "rikka.shizuku"
    ));

    private A11yProtect() {}

    /** 支付、网银、2FA、密码管理与系统权限/凭据界面检查。 */
    static boolean isSensitiveAppPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String p = pkg.trim();
        return SENSITIVE_APP_PACKAGES.contains(p) || p.startsWith("keepass2android.");
    }

    static String firstSensitiveAppPackage(Iterable<String> pkgs) {
        if (pkgs == null) return null;
        for (String pkg : pkgs) {
            if (isSensitiveAppPackage(pkg)) return pkg;
        }
        return null;
    }

    /** 系统设置、Shizuku 与同源双生应用（ha.chi.neo / ha.chi.codnexture）自保护检查。 */
    static boolean isSystemOrSiblingPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String p = pkg.trim();
        return SYSTEM_AND_SHIZUKU_PACKAGES.contains(p)
            || p.startsWith("rikka.shizuku.")
            || EngineMeta.isKnownCompanionPkg(p);
    }

    /** 自动化读屏、点按、输入与截屏总拦截：涵盖金融/2FA/权限框 + 系统设置 + Shizuku + 双生应用。 */
    static boolean isProtectedFromAutomation(String pkg) {
        return isSensitiveAppPackage(pkg) || isSystemOrSiblingPackage(pkg);
    }

    static String firstProtectedFromAutomation(Iterable<String> pkgs) {
        if (pkgs == null) return null;
        for (String pkg : pkgs) {
            if (isProtectedFromAutomation(pkg)) return pkg;
        }
        return null;
    }

    /**
     * 将无障碍组件名规范为全限定形式 pkg/full.ClassName。
     * 优先走 Android ComponentName.unflattenFromString；在宿主 JVM android.jar stub 下回退等价纯 Java 展开。
     */
    static String normalizeComponentName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        try {
            ComponentName cn = ComponentName.unflattenFromString(s);
            if (cn != null) {
                String p = cn.getPackageName();
                String c = cn.getClassName();
                if (p != null && !p.isEmpty() && c != null && !c.isEmpty()) {
                    return p + "/" + c;
                }
            }
        } catch (Throwable ignored) {
            /* 宿主单测使用 android.jar stub 时回退等价展开逻辑 */
        }
        int sep = s.indexOf('/');
        if (sep <= 0 || sep + 1 >= s.length()) return "";
        String pkg = s.substring(0, sep).trim();
        String cls = s.substring(sep + 1).trim();
        if (pkg.isEmpty() || cls.isEmpty() || cls.indexOf('/') >= 0) return "";
        if (cls.charAt(0) == '.') cls = pkg + cls;
        return pkg + "/" + cls;
    }

    static boolean componentMatches(String a, String b) {
        String na = normalizeComponentName(a);
        String nb = normalizeComponentName(b);
        return !na.isEmpty() && na.equalsIgnoreCase(nb);
    }

    /** 在 enabled_accessibility_services 冒号列表中添加目标服务（按规范化组件名去重）。 */
    static String addEnabledService(String currentEnabled, String targetComponent) {
        String target = normalizeComponentName(targetComponent);
        if (target.isEmpty()) target = targetComponent == null ? "" : targetComponent.trim();
        if (target.isEmpty()) return currentEnabled == null ? "" : currentEnabled;
        if (currentEnabled == null || currentEnabled.isEmpty()) return target;
        for (String entry : currentEnabled.split(":")) {
            if (componentMatches(entry, target)) return currentEnabled;
        }
        return currentEnabled + ":" + target;
    }

    /** 从 enabled_accessibility_services 冒号列表中移除与目标等价（含长短写）的条目。 */
    static String removeEnabledService(String currentEnabled, String targetComponent) {
        if (currentEnabled == null || currentEnabled.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String entry : currentEnabled.split(":")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty() || componentMatches(trimmed, targetComponent)) continue;
            if (sb.length() > 0) sb.append(':');
            sb.append(trimmed);
        }
        return sb.toString();
    }

    static String notEnabledMessage(String appLabel) {
        String label = (appLabel == null || appLabel.trim().isEmpty()) ? EngineMeta.currentAppLabel() : appLabel.trim();
        return Tr.f("无障碍没开。到 设置 → 设备工具 里打开（要先激活 Shizuku），或自己去系统的无障碍设置里打开 {0}", label);
    }
}
