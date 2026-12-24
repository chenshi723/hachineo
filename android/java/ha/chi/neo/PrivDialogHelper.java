package ha.chi.neo;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 原生安全确认弹窗助手（特权命令确认 + 到期授权验证续期 + 设备工具 / 无障碍开启确认）：
 * 从 MainActivity 拆出以控制根文件行数并集中承载续期交互逻辑。
 */
final class PrivDialogHelper {
    private static final Map<String, Dialog> PRIV_DLG = new ConcurrentHashMap<>();
    private static AlertDialog a11yDialog;

    private PrivDialogHelper() {}

    static void dropPriv(String id) {
        new Handler(Looper.getMainLooper()).post(() -> {
            Dialog d = PRIV_DLG.remove(id);
            if (d != null) {
                Consent.cancelVerifiedGrant();
                try { d.dismiss(); } catch (Exception ignored) { /* 窗口已销毁时忽略 */ }
            }
        });
    }

    static void confirmA11y(MainActivity act, String mode, boolean on, String pageVisit) {
        boolean screen = "auto".equals(mode) || "on".equals(mode);
        if (!screen && !on) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            new Handler(Looper.getMainLooper()).post(() -> confirmA11y(act, mode, on, pageVisit));
            return;
        }
        if (act.isFinishing() || act.isDestroyed()) return;
        if (a11yDialog != null) { Log.i("HachiNeo", "无障碍确认框正在显示，忽略重复请求"); return; }
        boolean cx = EngineMeta.currentIsCodex();
        final AlertDialog d = new AlertDialog.Builder(act)
            .setTitle(screen ? (cx ? Tr.t("允许 Codex 读屏和点按？") : Tr.t("允许 Antigravity 读屏和点按？")) : Tr.t("打开设备工具？"))
            .setMessage(screen
                ? (cx ? Tr.t("打开后，Codex 能看到屏幕上的内容（包括别的应用里的），也能替你点按、输入。Codnexture 会直接打开无障碍服务，系统不会再提示。\n\n随时可以在 设置 → 设备工具 里关掉。")
                    : Tr.t("打开后，Antigravity 能看到屏幕上的内容（包括别的应用里的），也能替你点按、输入。HachiNeo 会直接打开无障碍服务，系统不会再提示。\n\n随时可以在 设置 → 设备工具 里关掉。"))
                : (cx ? Tr.t("打开后，Codex 能读写剪贴板、发通知、打开应用、列出已装应用、分享文件。\n\n随时可以在 设置 → 设备工具 里关掉。")
                    : Tr.t("打开后，Antigravity 能读写剪贴板、发通知、打开应用、列出已装应用、分享文件。\n\n随时可以在 设置 → 设备工具 里关掉。")))
            .setPositiveButton(Tr.t("允许"), (x, w) -> DeviceTools.a11yConfirmed(act, screen ? mode : "", on, pageVisit))
            .setNegativeButton(Tr.t("取消"), null)
            .create();
        a11yDialog = d;
        d.setOnDismissListener((x) -> { if (a11yDialog == d) a11yDialog = null; });
        try {
            if (!act.guardDialog(d, DialogInterface.BUTTON_POSITIVE)) { if (a11yDialog == d) a11yDialog = null; }
        } catch (RuntimeException ex) {
            if (a11yDialog == d) a11yDialog = null;
            throw ex;
        }
    }

    static String[] privDialogCopy(String kind, boolean apk, String cmd) {
        return MainActivity.privDialogCopy(kind, apk, cmd);
    }

    static void confirmPriv(MainActivity act, String id, String cmd, String who, boolean trustable,
                            boolean sess, String kind, boolean noAskBox, boolean apk) {
        if (id == null) return;
        boolean clipGet = "clip_get".equals(kind) || Tr.t("设备工具：读取剪贴板").equals(cmd),
            clipSet = "clip_set".equals(kind), openUrl = "url".equals(kind),
            devOpen = "dev_open".equals(kind), shareFile = "share_file".equals(kind),
            screen = "screen".equals(kind), downgrade = "downgrade".equals(kind);
        String by = ("agy".equals(who) || "claude".equals(who)) ? "Antigravity"
            : "codex".equals(who) ? "Codex"
            : "terminal".equals(who) ? Tr.t("终端")
            : "cc-mem".equals(who) ? "cc-mem"
            : "gateway".equals(who) ? (EngineMeta.currentIsCodex() ? Tr.t("Codnexture 网关接口（Codex 也能调用）") : Tr.t("HachiNeo 网关接口（Antigravity 也能调用）"))
            : Tr.t("不明程序");
        String noAskHead = Tr.t("特权命令不再逐条确认（风险自负）");
        if (noAskBox && cmd != null && cmd.startsWith(noAskHead + "\n\n")) {
            final boolean[] said0 = { false };
            AlertDialog d0 = new AlertDialog.Builder(act)
                .setTitle(noAskHead)
                .setMessage(Tr.t("发起方（自报，仅供参考）：") + by + "\n\n" + cmd.substring(noAskHead.length() + 2))
                .setPositiveButton(Tr.t("我了解风险，打开"), (x, w) -> { said0[0] = true; Priv.answer(id, 1); })
                .setNegativeButton(Tr.t("不打开"), (x, w) -> { said0[0] = true; Priv.answer(id, 0); })
                .create();
            d0.setOnDismissListener((x) -> { PRIV_DLG.remove(id); if (!said0[0]) Priv.answer(id, 0); });
            PRIV_DLG.put(id, d0);
            if (!act.guardDialog(d0, DialogInterface.BUTTON_POSITIVE)) { PRIV_DLG.remove(id); Priv.answer(id, 0); }
            return;
        }
        final boolean[] said = { false };
        String[] copy = MainActivity.privDialogCopy(kind, apk, cmd);
        AlertDialog.Builder b = new AlertDialog.Builder(act)
            .setTitle(copy[0])
            .setMessage(Tr.t("发起方（自报，仅供参考）：") + by + "\n\n" + copy[1])
            .setNegativeButton(Tr.t("拒绝"), (x, w) -> { said[0] = true; Priv.answer(id, 0); });
        final CheckBox all = sess && !clipGet && !clipSet && !openUrl && !devOpen && !shareFile && !screen && !downgrade && !apk
            ? new CheckBox(act) : null;
        boolean canRenew = Priv.renewalDuration(id) > 0;
        int[] durations = canRenew ? NoAskDuration.options() : new int[0];
        Spinner duration = canRenew ? new Spinner(act) : null;
        if (all != null || canRenew) {
            float dens = act.getResources().getDisplayMetrics().density;
            LinearLayout box = new LinearLayout(act);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(Math.round(24 * dens), Math.round(12 * dens), Math.round(24 * dens), canRenew ? Math.round(16 * dens) : 0);
            if (all != null) {
                all.setText(Tr.t("这个会话后面的特权命令都允许，不再逐条问（应用重启后失效）"));
                box.addView(all);
            }
            if (canRenew) {
                String label = Tr.t("放行所有特权指令（指定期限）");
                TextView heading = new TextView(act);
                heading.setText(label);
                LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
                if (all != null) hlp.topMargin = Math.round(12 * dens);
                box.addView(heading, hlp);
                String[] labels = new String[durations.length + 1];
                labels[0] = Tr.t("关闭");
                for (int i = 0; i < durations.length; i++) labels[i + 1] = Priv.noAskDurationLabel(durations[i]);
                duration.setContentDescription(label);
                duration.setMinimumHeight(Math.round(48 * dens));
                ArrayAdapter<String> options = new ArrayAdapter<>(act, android.R.layout.simple_spinner_item, labels);
                options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
                duration.setAdapter(options);
                duration.setSelection(0);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, -2);
                plp.topMargin = Math.round(6 * dens);
                box.addView(duration, plp);
                TextView note = new TextView(act);
                note.setText(Tr.t("选定时长后，点「允许」并验证。授权对所有会话和终端生效，后台也一样。涉及应用自身、Shizuku / Sui 的命令仍需确认。"));
                LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(-1, -2);
                nlp.topMargin = Math.round(8 * dens);
                box.addView(note, nlp);
            }
            b.setView(box);
        }
        Runnable allow = () -> { said[0] = true; Priv.answer(id, all != null && all.isChecked() ? 3 : 1); };
        b.setPositiveButton(copy[2], (x, w) -> allow.run());
        if (canRenew) b.setNegativeButton(Tr.t("取消"), (x, w) -> { said[0] = true; Priv.answer(id, 0); });
        if (trustable) b.setNeutralButton(Tr.t("允许，这条命令 10 分钟内不再问"), (x, w) -> { said[0] = true; Priv.answer(id, 2); });
        AlertDialog d = b.create();
        d.setOnDismissListener((x) -> {
            PRIV_DLG.remove(id);
            if (!said[0]) {
                Consent.cancelVerifiedGrant();
                Priv.answer(id, 0);
            }
        });
        PRIV_DLG.put(id, d);
        if (!act.guardDialog(d, DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEUTRAL)) {
            PRIV_DLG.remove(id);
            Priv.answer(id, 0);
        } else if (canRenew) {
            Button action = d.getButton(DialogInterface.BUTTON_POSITIVE);
            Button limited = d.getButton(DialogInterface.BUTTON_NEUTRAL);
            duration.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long rowId) {
                    if (all != null) all.setEnabled(position == 0);
                    if (limited != null) limited.setVisibility(position == 0 ? View.VISIBLE : View.GONE);
                }
                @Override public void onNothingSelected(AdapterView<?> parent) { /* 保持原选择 */ }
            });
            action.setOnClickListener(v -> {
                int position = duration.getSelectedItemPosition();
                if (position <= 0) {
                    allow.run();
                    d.dismiss();
                    return;
                }
                if (position > durations.length) return;
                action.setEnabled(false);
                duration.setEnabled(false);
                Priv.renewAndAllow(act, id, durations[position - 1], saved -> {
                    if (PRIV_DLG.get(id) != d || !d.isShowing()) return;
                    if (saved) {
                        said[0] = true;
                        d.dismiss();
                    } else {
                        duration.setSelection(0);
                        duration.setEnabled(true);
                        action.setEnabled(true);
                        Toast.makeText(act, Tr.t("没有续期，仍可单独确认这条命令"), Toast.LENGTH_SHORT).show();
                    }
                });
            });
        }
    }
}
