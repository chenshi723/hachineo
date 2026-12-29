package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.FrameMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.UiColorTokens;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 正式包内置的本地手动混沌压测控制台、战报评分弹窗、上次阵亡黑匣子弹窗与实时 FPS/掉帧悬浮监视条：
 * - 唯一人工入口：左下角账户菜单（NativeSettingsEntry，由 NativeWorkspaceShell 注入回调）；冷启仅由 checkCrashWalOnStart 检查残留 WAL；
 * - 单关处决 + 4 档一键连跑 + 固定 Seed 复现 + Activity.recreate() 冷恢复按钮，战报红/黄/绿灯评分 + [一键复制 AI 手术刀修复工单]；
 * - 悬浮监视条严格在真实交互帧才节流刷新（静置 0 帧空转）。
 */
final class ChaosConsoleUi {
    private static final String[][] SINGLE_STAGES = {
        { "cold_scroll_dense", "高密滚动" },
        { "dense_pills_scroll", "行内胶囊" },
        { "tool_group_expand_50", "50步展开" },
        { "tool_group_expand_200", "200步展开" },
        { "l1_stream_chaos", "L1 极速流" },
        { "l2_ansi_code_waterfall", "L2 ANSI瀑布" },
        { "l3_huge_diff_switch", "L3 1.2万Diff" },
        { "l4_layout_theme_shred", "L4 布局粉碎" },
        { "l7_byte_split_poison", "L7 毒丸核弹" },
        { "l8_multitouch_2mb_binder", "L8 多指/2MB" },
        { "l9_trim_memory_recovery", "L9 低内存" },
        { "l10_freeze_avalanche", "L10 雪崩恢复" },
        { "idle_zero_redraw", "静置0帧" }
    };

    private static NativePerfBench.RunResult lastRun;
    private static LiveHud activeHud;
    private ChaosConsoleUi() {}

    static List<String> singleStageIds() {
        List<String> out = new ArrayList<>(SINGLE_STAGES.length);
        for (String[] item : SINGLE_STAGES) out.add(item[0]);
        return List.copyOf(out);
    }

    static void verifyStageCatalog() { NativePerfBench.verifyStageRegistry(singleStageIds()); }

    static void recordLastRun(NativePerfBench.RunResult result) { lastRun = result; }

    static NativePerfBench.RunResult lastRun() { return lastRun; }

    static void onHostDestroy(Activity act) {
        if (activeHud != null && activeHud.belongsTo(act)) {
            activeHud.detach();
            activeHud = null;
        }
    }

    private static void onBenchCompleted(Activity act, NativeTheme t, NativePerfBench.RunResult res) {
        if (res == null) return;
        recordLastRun(res);
        showResultDialog(act, t, res);
    }

    /** 冷启或打开控制台时检测是否存在上次崩溃遗言 WAL，若有则直接弹出阵亡诊断工单（绝不自动启动压测）。 */
    static void checkCrashWalOnStart(Activity act, NativeTheme theme) {
        if (act == null || act.isFinishing() || theme == null) return;
        String wal = ChaosBlackbox.consumeCrashReport(act);
        if (!wal.isEmpty()) showCrashWalDialog(act, theme, wal);
    }

    static void showConsole(Activity act, NativeTheme t) {
        if (act == null || t == null) return;
        String wal = ChaosBlackbox.consumeCrashReport(act);

        Dialog dlg = createStyledDialog(act, t);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(t.dp(16), t.dp(14), t.dp(16), t.dp(16));

        addHeader(act, t, body, "Dev · 地狱级流畅度与混沌压测台", dlg::dismiss);

        boolean dbg = ChaosBlackbox.isAppDebuggable(act);
        String envLine = String.format(Locale.ROOT,
            "环境：%s · PSS %.0fMB · Heap %.0f%% · 温度 %.1f°C",
            dbg ? "⚠️ Debuggable(帧耗偏高)" : "Profileable/Release",
            ChaosBlackbox.readPssMb(), ChaosBlackbox.readHeapRatio() * 100.0, ChaosBlackbox.readBatteryTempC(act));
        addSubText(act, t, body, envLine, dbg ? t.errColor : t.fgMuted);

        if (!wal.isEmpty()) {
            addActionBtn(act, t, body, "🚨 检测到上次压测阵亡黑匣子遗言 · 点此查看诊断工单", t.errColor,
                () -> showCrashWalDialog(act, t, wal));
        }

        LinearLayout seedRow = new LinearLayout(act);
        seedRow.setOrientation(LinearLayout.HORIZONTAL);
        seedRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView seedLbl = new TextView(act);
        seedLbl.setText("复现 Seed：");
        seedLbl.setTextColor(t.fgSub);
        seedLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12.5f));
        seedRow.addView(seedLbl);

        EditText seedEdit = new EditText(act);
        seedEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        seedEdit.setSingleLine(true);
        seedEdit.setTextColor(t.fg);
        seedEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12.5f));
        long initSeed = (lastRun != null && lastRun.seed() > 0) ? lastRun.seed() : (System.currentTimeMillis() & 0x7FFFFFL);
        seedEdit.setText(String.valueOf(initSeed));
        seedEdit.setPadding(t.dp(8), t.dp(4), t.dp(8), t.dp(4));
        seedRow.addView(seedEdit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.topMargin = t.dp(8);
        body.addView(seedRow, sLp);

        addSectionTitle(act, t, body, "档位连跑（全自动 + 熔断保护 + 战报导出）");
        addPresetBtn(act, t, body, seedEdit, dlg, "▶ 标准全套流畅度压测（8 关 · 约 10s）", t.accent, NativePerfBench.PRESET_STANDARD);
        addPresetBtn(act, t, body, seedEdit, dlg, "🔥 削峰档 L1~L4（极速流 / 5万行ANSI / 1.2万Diff / 布局粉碎）", t.accent, NativePerfBench.PRESET_PEAK);
        addPresetBtn(act, t, body, seedEdit, dlg, "💣 毁灭档 L7~L10（劈裂毒丸 / 30万字 / 多指2MB / 低内存 / 雪崩）", t.warnColor, NativePerfBench.PRESET_CHAOS);
        addPresetBtn(act, t, body, seedEdit, dlg, "☠️ 全开炼狱模式（全部 14 关连跑 · 约 35s）", t.errColor, NativePerfBench.PRESET_HELL);

        addSectionTitle(act, t, body, "单关独立处决");
        LinearLayout grid = new LinearLayout(act);
        grid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = null;
        for (int i = 0; i < SINGLE_STAGES.length; i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(act);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rLp.topMargin = t.dp(6);
                grid.addView(row, rLp);
            }
            final String sid = SINGLE_STAGES[i][0];
            TextView chip = makeChipBtn(act, t, SINGLE_STAGES[i][1], t.fg);
            chip.setOnClickListener(v -> {
                long seed = parseSeed(seedEdit); dlg.dismiss();
                NativePerfBench.runSingle(act, t, sid, seed, res -> onBenchCompleted(act, t, res));
            });
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i % 3 != 0) cLp.leftMargin = t.dp(6);
            row.addView(chip, cLp);
        }
        body.addView(grid);

        addSectionTitle(act, t, body, "实时监控与重建自检");
        String hudLabel = activeHud != null ? "■ 关闭实时 FPS / 掉帧 / Views 悬浮监视条" : "● 开启实时 FPS / 掉帧 / Views 悬浮监视条";
        addActionBtn(act, t, body, hudLabel, t.fgSub, () -> {
            toggleLiveHud(act, t);
            dlg.dismiss();
        });
        addActionBtn(act, t, body, "↻ L9 真实 Activity.recreate() 销毁重建防失忆测试", t.fgSub, () -> {
            dlg.dismiss();
            act.recreate();
        });
        if (lastRun != null && !lastRun.ticket().isEmpty()) {
            final NativePerfBench.RunResult snap = lastRun;
            addActionBtn(act, t, body, "📋 查看上次压测战报与 AI 手术刀工单", t.okColor, () -> {
                dlg.dismiss();
                showResultDialog(act, t, snap);
            });
        }

        ScrollView sv = new ScrollView(act);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.addView(body);
        dlg.setContentView(sv);
        sizeDialog(act, dlg, t);
        ThemeDialogHelper.showZeroAnim(dlg, null);
    }

    static void showResultDialog(Activity act, NativeTheme t, NativePerfBench.RunResult res) {
        if (act == null || act.isFinishing() || t == null || res == null) return;
        Dialog dlg = createStyledDialog(act, t);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(t.dp(16), t.dp(14), t.dp(16), t.dp(16));

        addHeader(act, t, body, "压测战报 · " + res.preset(), dlg::dismiss);
        addSubText(act, t, body, "Seed: " + res.seed() + " · 刷新率 " + Math.round(res.refreshHz()) + "Hz · 已落盘 " + res.outDir(), t.fgMuted);

        addActionBtn(act, t, body, "📋 一键复制 AI 手术刀修复工单（贴回 agy 开刀）", t.accent, () -> {
            copyToClipboard(act, "hachineo-chaos-ticket", res.ticket());
            Toast.makeText(act, "已复制 AI 手术刀修复工单到剪贴板", Toast.LENGTH_SHORT).show();
        });

        for (ChaosMetrics.Bucket b : res.buckets()) {
            TextView card = new TextView(act);
            card.setIncludeFontPadding(false);
            card.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(11.5f));
            card.setTypeface(t.monoTypeface);
            card.setTextColor(t.fg);
            card.setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(t.tokens.bg2);
            bg.setCornerRadius(t.dpF(8));
            int borderCol = ChaosMetrics.GRADE_RED.equals(b.grade) ? t.errColor
                : (ChaosMetrics.GRADE_YELLOW.equals(b.grade) ? t.warnColor : t.tokens.border);
            bg.setStroke(t.borderPx(1f), borderCol);
            card.setBackground(bg);
            card.setText(ChaosMetrics.formatBucketSummary(b, res.refreshHz()));

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = t.dp(8);
            body.addView(card, lp);
        }

        ScrollView sv = new ScrollView(act);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.addView(body);
        dlg.setContentView(sv);
        sizeDialog(act, dlg, t);
        ThemeDialogHelper.showZeroAnim(dlg, null);
    }

    private static void showCrashWalDialog(Activity act, NativeTheme t, String walText) {
        Dialog dlg = createStyledDialog(act, t);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(t.dp(16), t.dp(14), t.dp(16), t.dp(16));
        addHeader(act, t, body, "🚨 上次压测阵亡黑匣子遗言", dlg::dismiss);
        TextView tv = new TextView(act);
        tv.setText(walText);
        tv.setTextColor(t.fg);
        tv.setTypeface(t.monoTypeface);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(11.5f));
        body.addView(tv);
        addActionBtn(act, t, body, "📋 复制黑匣子遗言发给 agy", t.errColor, () -> {
            copyToClipboard(act, "hachineo-crash-wal", "### 🚨 HachiNeo 压测崩溃黑匣子遗言\n```text\n" + walText + "\n```\n");
            Toast.makeText(act, "已复制崩溃遗言到剪贴板", Toast.LENGTH_SHORT).show();
        });
        ScrollView sv = new ScrollView(act);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.addView(body);
        dlg.setContentView(sv);
        sizeDialog(act, dlg, t);
        ThemeDialogHelper.showZeroAnim(dlg, null);
    }

    static void toggleLiveHud(Activity act, NativeTheme t) {
        if (activeHud != null) {
            activeHud.detach();
            activeHud = null;
            Toast.makeText(act, "已关闭实时 FPS 监视条", Toast.LENGTH_SHORT).show();
            return;
        }
        activeHud = new LiveHud(act, t);
        activeHud.attach();
        Toast.makeText(act, "已开启实时 FPS 监视条（静置 0 帧空转）", Toast.LENGTH_SHORT).show();
    }

    /** 零空转实时 FPS / 帧耗时 / 掉帧 / Views 悬浮条（仅真实帧到达时 450ms 节流刷新，静置不自触发重绘）。 */
    private static final class LiveHud {
        private final Activity act;
        private final Handler ui = new Handler(Looper.getMainLooper());
        private final TextView pill;
        private Window.OnFrameMetricsAvailableListener listener;
        private long lastUpdateMs;
        private int winFrames, winJank;
        private double winMaxMs;
        private boolean selfFrameGuard;

        LiveHud(Activity act, NativeTheme t) {
            this.act = act;
            pill = new TextView(act);
            pill.setClickable(false);
            pill.setFocusable(false);
            pill.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            pill.setTextColor(UiColorTokens.HUD_FPS_FG);
            pill.setTypeface(t.monoTypeface);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            pill.setPadding(t.dp(8), t.dp(4), t.dp(8), t.dp(4));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(UiColorTokens.HUD_FPS_BG);
            bg.setCornerRadius(t.dpF(10));
            pill.setBackground(bg);
            pill.setText("HUD · ready");
        }

        void attach() {
            Window w = act.getWindow();
            if (w == null || !(w.getDecorView() instanceof ViewGroup decor)) return;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
            lp.topMargin = Math.round(act.getResources().getDisplayMetrics().density * 46f);
            lp.rightMargin = Math.round(act.getResources().getDisplayMetrics().density * 10f);
            decor.addView(pill, lp);
            if (Build.VERSION.SDK_INT >= 24) {
                listener = (win, fm, drop) -> {
                    if (selfFrameGuard) { selfFrameGuard = false; return; }
                    double ms = fm.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000.0;
                    if (ms <= 0.0 || ms > 5000.0) return;
                    winFrames++;
                    if (ms > 8.33) winJank++;
                    if (ms > winMaxMs) winMaxMs = ms;
                    long now = SystemClock.uptimeMillis();
                    if (now - lastUpdateMs >= 450L) {
                        double dtSec = Math.max(0.1, (now - lastUpdateMs) / 1000.0);
                        int fps = lastUpdateMs == 0L ? 0 : (int) Math.round(winFrames / dtSec);
                        int views = NativePerfBenchFixtures.countViews(w.getDecorView());
                        String txt = String.format(Locale.ROOT, "%dfps max:%.1fms jank:%d V:%d", fps, winMaxMs, winJank, views);
                        lastUpdateMs = now;
                        winFrames = 0; winJank = 0; winMaxMs = 0.0;
                        selfFrameGuard = true;
                        pill.setText(txt);
                    }
                };
                w.addOnFrameMetricsAvailableListener(listener, ui);
            }
        }

        boolean belongsTo(Activity other) { return act == other; }

        void detach() {
            Window w = act.getWindow();
            if (w != null) {
                if (listener != null && Build.VERSION.SDK_INT >= 24) {
                    try { w.removeOnFrameMetricsAvailableListener(listener); } catch (Throwable ignored) { /* 忽略窗口已销毁 */ }
                }
                if (pill.getParent() instanceof ViewGroup vg) vg.removeView(pill);
            }
        }
    }

    private static long parseSeed(EditText et) {
        try {
            String s = et.getText() == null ? "" : et.getText().toString().trim();
            return s.isEmpty() ? (System.currentTimeMillis() & 0x7FFFFFL) : Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return 424242L;
        }
    }

    private static void copyToClipboard(Context ctx, String label, String text) {
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(label, text));
    }

    private static Dialog createStyledDialog(Activity act, NativeTheme t) {
        Dialog dlg = new Dialog(act, ThemeDialogHelper.resolveNoAnimDialogTheme(act, t.dark));
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        return dlg;
    }

    private static void sizeDialog(Activity act, Dialog dlg, NativeTheme t) {
        Window w = dlg.getWindow();
        if (w == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(t.bg);
        bg.setCornerRadius(t.dpF(14));
        bg.setStroke(t.borderPx(1f), t.tokens.border);
        w.setBackgroundDrawable(bg);
        int maxW = act.getResources().getDisplayMetrics().widthPixels;
        int maxH = act.getResources().getDisplayMetrics().heightPixels;
        w.setLayout(Math.min(maxW - t.dp(24), t.dp(480)), Math.min(maxH - t.dp(48), WindowManager.LayoutParams.WRAP_CONTENT));
    }

    private static void addHeader(Activity act, NativeTheme t, LinearLayout parent, String title, Runnable onClose) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
        TextView tv = new TextView(act);
        tv.setText(title); tv.setTextColor(t.fg); tv.setTypeface(t.uiBoldTypeface);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(15.5f));
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = makeChipBtn(act, t, "关闭", t.fgSub);
        close.setOnClickListener(v -> onClose.run());
        row.addView(close);
        parent.addView(row);
    }

    private static void addSubText(Activity act, NativeTheme t, LinearLayout parent, String txt, int color) {
        TextView tv = new TextView(act);
        tv.setText(txt); tv.setTextColor(color); tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(11.5f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = t.dp(6); parent.addView(tv, lp);
    }

    private static void addSectionTitle(Activity act, NativeTheme t, LinearLayout parent, String txt) {
        TextView tv = new TextView(act);
        tv.setText(txt); tv.setTextColor(t.fgSub); tv.setTypeface(t.uiBoldTypeface);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = t.dp(12); parent.addView(tv, lp);
    }

    private static void addPresetBtn(Activity act, NativeTheme t, LinearLayout parent, EditText seedEdit, Dialog dlg, String txt, int color, String preset) {
        addActionBtn(act, t, parent, txt, color, () -> {
            long seed = parseSeed(seedEdit); dlg.dismiss();
            NativePerfBench.runPreset(act, t, preset, seed, res -> onBenchCompleted(act, t, res));
        });
    }

    private static void addActionBtn(Activity act, NativeTheme t, LinearLayout parent, String txt, int color, Runnable onClick) {
        TextView btn = makeChipBtn(act, t, txt, color);
        btn.setOnClickListener(v -> onClick.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = t.dp(7); parent.addView(btn, lp);
    }

    private static TextView makeChipBtn(Activity act, NativeTheme t, String txt, int color) {
        TextView tv = new TextView(act);
        tv.setText(txt); tv.setGravity(Gravity.CENTER); tv.setIncludeFontPadding(false);
        tv.setTextColor(color); tv.setTypeface(t.uiTypeface); tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12.5f));
        tv.setPadding(t.dp(10), t.dp(9), t.dp(10), t.dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(t.tokens.bg2); bg.setCornerRadius(t.dpF(9)); bg.setStroke(t.borderPx(1f), t.tokens.border);
        tv.setBackground(bg); tv.setClickable(true); tv.setFocusable(true); tv.setStateListAnimator(null);
        return tv;
    }
}
