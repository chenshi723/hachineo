package ha.chi.neo;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.util.Log;
import android.view.WindowManager;
import java.util.function.Consumer;

/**
 * MainActivity 对话框与窗口安全守卫助手：
 * 统一封装 BadTokenException 防护、前台可见性门控，以及所有文件权限授予跃迁判断。
 */
final class MainActivityDialogHelper {
    private static final String TAG = "HachiNeo";

    private MainActivityDialogHelper() {}

    /** 纯 JVM 可测：当前界面是否处于可安全弹出引导/提示框的前台存活状态。 */
    static boolean canShowUi(boolean visible, boolean finishing, boolean destroyed) {
        return visible && !finishing && !destroyed;
    }

    static boolean canShowUi(Activity a, boolean visible) {
        return a != null && canShowUi(visible, a.isFinishing(), a.isDestroyed());
    }

    /** 纯 JVM 可测：检测 API 30+ 所有文件访问权限是否从 false 跃迁为 true。 */
    static boolean didAllFilesBecomeGranted(boolean known, boolean prevGranted, boolean nowGranted) {
        return known && !prevGranted && nowGranted;
    }

    /** 安全展示原生 Dialog：先查宿主存活并捕获 BadTokenException，避免异步回调崩掉进程。 */
    static boolean showSafely(Activity a, Dialog d) {
        if (a == null || d == null || a.isFinishing() || a.isDestroyed()) return false;
        try {
            d.show();
            return true;
        } catch (WindowManager.BadTokenException e) {
            Log.w(TAG, "窗口已失效，跳过展示对话框", e);
            return false;
        }
    }

    /** 通知被系统屏蔽时的引导弹窗；返回是否成功展示（仅成功时调用方才写 askedNotifySettings）。 */
    static boolean showNotifySettingsDialog(Activity a) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return false;
        AlertDialog d = new AlertDialog.Builder(a)
            .setTitle(Tr.t("开启通知"))
            .setMessage(Tr.f("{0} 在后台跑任务时靠一条常驻通知保活；任务完成或需要你确认时也通过通知提醒。\n\n系统目前屏蔽了本应用的通知，去设置里打开吧。", EngineMeta.currentAppLabel()))
            .setPositiveButton(Tr.t("去开启"), (dlg, w) -> {
                try {
                    a.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, a.getPackageName()));
                } catch (Exception e) {
                    try {
                        a.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + a.getPackageName())));
                    } catch (Exception ignored) { /* 无匹配设置页时忽略 */ }
                }
            })
            .setNegativeButton(Tr.t("以后再说"), null)
            .create();
        return showSafely(a, d);
    }

    /** 共享存储「所有文件访问」引导弹窗；返回是否成功展示（仅成功时调用方才写 askedAllFiles）。 */
    static boolean showAllFilesDialog(Activity a, Runnable onGoToSettings) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return false;
        AlertDialog d = new AlertDialog.Builder(a)
            .setTitle(Tr.t("允许访问共享存储"))
            .setMessage(Tr.f("{0} 和其他应用交换文件（交付的 APK、截图、离线工具包）用的是 /sdcard/{1}。这个版本的安卓要你在设置里打开「所有文件访问」才能读写它。\n\n不开也能用，只是这些文件只留在应用私有目录里。", EngineMeta.currentAppLabel(), EngineMeta.currentSlug()))
            .setPositiveButton(Tr.t("去开启"), (dlg, w) -> {
                if (onGoToSettings != null) onGoToSettings.run();
                try {
                    a.startActivity(new Intent("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION",
                        Uri.parse("package:" + a.getPackageName())));
                } catch (Exception e) {
                    try {
                        a.startActivity(new Intent("android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION"));
                    } catch (Exception ignored) { /* 机型缺少对应设置页时忽略 */ }
                }
            })
            .setNegativeButton(Tr.t("以后再说"), null)
            .create();
        return showSafely(a, d);
    }

    /** 首装/排障页的诊断信息弹窗。 */
    static boolean showDiagnosticsDialog(Activity a, Runnable onExport, Runnable onFactoryReset) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return false;
        AlertDialog d = new AlertDialog.Builder(a)
            .setTitle(Tr.t("打包诊断信息"))
            .setMessage(Share.contents())
            .setPositiveButton(Tr.t("打包并分享"), (dlg, w) -> { if (onExport != null) onExport.run(); })
            .setNeutralButton(Tr.t("恢复初始设置"), (dlg, w) -> { if (onFactoryReset != null) onFactoryReset.run(); })
            .setNegativeButton(Tr.t("取消"), null)
            .create();
        return showSafely(a, d);
    }

    /** 网关被占/运行库受阻说明弹窗；展示失败返回 null，避免残留无效弹窗引用。 */
    static AlertDialog showGatewayBlockedDialog(
        Activity a, String msg, Runnable onExport, Runnable onFactoryReset, Consumer<AlertDialog> onDismiss
    ) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return null;
        AlertDialog d = new AlertDialog.Builder(a)
            .setMessage(msg)
            .setPositiveButton(Tr.t("导出诊断包"), (dlg, w) -> { if (onExport != null) onExport.run(); })
            .setNeutralButton(Tr.t("恢复初始设置"), (dlg, w) -> { if (onFactoryReset != null) onFactoryReset.run(); })
            .setNegativeButton(Tr.t("关闭"), null)
            .create();
        d.setOnDismissListener(x -> { if (onDismiss != null) onDismiss.accept(d); });
        return showSafely(a, d) ? d : null;
    }

    /** 恢复初始设置完成后的结果提示弹窗。 */
    static boolean showFactoryResetResult(Activity a, String msg) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return false;
        AlertDialog d = new AlertDialog.Builder(a)
            .setMessage(msg)
            .setPositiveButton(Tr.t("好"), null)
            .create();
        return showSafely(a, d);
    }

    /** 构造「恢复初始设置」确认对话框（由调用方经 guard() 展示）。 */
    static AlertDialog buildFactoryResetDialog(Activity a, Consumer<Boolean> onConfirm) {
        android.widget.CheckBox keys = new android.widget.CheckBox(a);
        keys.setText(Tr.t("同时清除厂商配置和密钥（恢复后要重新填）"));
        int pad = (int) (20 * a.getResources().getDisplayMetrics().density);
        android.widget.FrameLayout box = new android.widget.FrameLayout(a);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(keys);
        return new AlertDialog.Builder(a)
            .setTitle(Tr.t("恢复初始设置？"))
            .setMessage(Tr.t("重置为初始配置（网关会短暂重启并中断当前运行任务）。") + "\n\n"
                + (EngineMeta.currentIsCodex()
                    ? Tr.t("重置范围：Codex CLI 用户级配置（AGENTS.md、config.toml、rules、skills、prompts、hooks、MCP、记忆）、应用与端侧设置、shell 启动文件；应用自带文件按安装包重铺，并退出安全模式。")
                    : Tr.t("重置范围：Antigravity CLI 用户级配置（CLAUDE.md、rules、技能、插件、命令、子代理、钩子、settings、MCP、记忆）、应用与端侧设置、shell 启动文件；应用自带文件按安装包重铺，并退出安全模式。")) + "\n\n"
                + Tr.t("保留内容：原配置备份至 ~/.ccapp-reset/<时间>；会话、工作区、工具包、组件及 ssh/git 配置不受影响。"))
            .setView(box)
            .setPositiveButton(Tr.t("恢复"), (x, w) -> { if (onConfirm != null) onConfirm.accept(keys.isChecked()); })
            .setNegativeButton(Tr.t("取消"), null)
            .create();
    }

    /** 根据 Priv.dialogKind 生成原生确认框的标题、正文与确认按钮文案。 */
    static String[] privDialogCopy(String kind, boolean apk, String cmd) {
        boolean clipGet = "clip_get".equals(kind) || Tr.t("设备工具：读取剪贴板").equals(cmd),
            clipSet = "clip_set".equals(kind), openUrl = "url".equals(kind),
            devOpen = "dev_open".equals(kind), shareFile = "share_file".equals(kind),
            screen = "screen".equals(kind), downgrade = "downgrade".equals(kind);
        String title = clipGet ? Tr.t("允许读取剪贴板？")
            : clipSet ? Tr.t("允许写入剪贴板？")
            : openUrl ? Tr.t("用系统浏览器打开")
            : devOpen ? Tr.t("设备工具：打开")
            : shareFile ? Tr.t("设备工具") + " · share_file"
            : screen ? Tr.f("允许 {0} 读屏和点按？", EngineMeta.currentEngineDisplayName())
            : downgrade ? Tr.t("需要确认：") + Tr.t("更新")
            : apk ? Tr.t("安装这个应用？")
            : Tr.t("允许执行这条特权命令？");
        String body = clipGet ? Tr.t("剪贴板里可能有你从别的应用复制的密码、验证码。不是你发起的就拒绝。")
            : clipSet ? cmd + "\n\n" + Tr.t("确认后这段内容会覆盖系统剪贴板。不是你发起的就拒绝。")
            : openUrl ? cmd + "\n\n" + Tr.t("确认后会用系统浏览器打开这个地址。不认识就拒绝。")
            : (devOpen || shareFile || screen || downgrade) ? cmd
            : apk ? cmd + "\n\n" + Tr.t("点「允许」后还会弹出系统的安装确认。不是你自己点的「安装」、或者不认识这个安装包，就拒绝。")
            : cmd + "\n\n" + Tr.t("它会以 Shizuku（shell）身份运行，能装卸应用、改权限或系统设置。不认识这条命令就拒绝。");
        String pos = (openUrl || devOpen) ? Tr.t("打开") : Tr.t("允许");
        return new String[] { title, body, pos };
    }
}
