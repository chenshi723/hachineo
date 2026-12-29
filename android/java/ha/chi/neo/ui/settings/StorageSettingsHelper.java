package ha.chi.neo.ui.settings;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** 「存储」分类页辅助模块：摘要卡片区块、通用视图构造、文案格式化与线程工具。 */
final class StorageSettingsHelper {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private StorageSettingsHelper() {}

    static final class SummarySection {
        private final PageShellKit.CardList summaryCard;
        private final FormControlsKit.SettingRow spaceRow, keepRow, autoRow;
        private final FormControlsKit.SegmentedBar autoCleanSeg;
        private final TextView scanBtn, resultView;
        private NativeTheme theme;
        private String resultKind = "", resultText = "";

        SummarySection(Context ctx, NativeTheme theme, Runnable onScan, Consumer<String> onAutoClean) {
            this.theme = theme;
            summaryCard = makeCard(ctx, theme);
            scanBtn = makeBtn(ctx, theme, "", "primary", onScan);
            spaceRow = new FormControlsKit.SettingRow(ctx, theme, "", "", scanBtn);
            spaceRow.setCompactControl(true);
            keepRow = new FormControlsKit.SettingRow(ctx, theme, "", "", null);
            keepRow.setClampDescription(true);
            autoCleanSeg = new FormControlsKit.SegmentedBar(ctx, theme);
            autoCleanSeg.setOnSelect(onAutoClean);
            autoRow = new FormControlsKit.SettingRow(ctx, theme, "", "", autoCleanSeg);
            autoRow.setClampDescription(true);
            summaryCard.addRow(spaceRow);
            summaryCard.addRow(keepRow);
            summaryCard.addRow(autoRow);

            resultView = makeTv(ctx, theme, 12.5f, false, theme.fgMuted, false, "");
            resultView.setLineSpacing(theme.dpF(2f), 1f);
            resultView.setVisibility(View.GONE);
        }

        void mountInto(LinearLayout wrap) {
            wrap.addView(summaryCard, lp(MP, WC, 0, 0, 0, theme.dp(10)));
            wrap.addView(resultView, lp(MP, WC, 0, 0, 0, theme.dp(10)));
        }

        void applyTheme(NativeTheme next, boolean scanEnabled) {
            theme = next;
            summaryCard.applyTheme(next);
            spaceRow.applyTheme(next);
            keepRow.applyTheme(next);
            autoRow.applyTheme(next);
            autoCleanSeg.applyTheme(next);
            PageShellKit.StyledButton.styleButton(scanBtn, next, "primary", true);
            syncScanButton(scanEnabled);
            syncResultView();
        }

        void refreshStaticCopy(String committedAutoClean) {
            spaceRow.setTitle(NativeTheme.t("占用空间"));
            scanBtn.setText(NativeTheme.t("扫描"));
            keepRow.setTitle(NativeTheme.t("会话保留"));
            keepRow.setDescription(NativeTheme.t("永久保留") + " · " + NativeTheme.t("默认永久保留本地会话，仅手动删除时移入回收站。"));
            autoRow.setTitle(NativeTheme.t("自动清理"));
            autoCleanSeg.setOptions(
                new String[] { "off", "day", "week", "month" },
                new String[] { NativeTheme.t("关"), NativeTheme.t("每天"), NativeTheme.t("每周"), NativeTheme.t("每月") });
            autoCleanSeg.setSelected(committedAutoClean);
        }

        void paint(SettingsOpsModels.StorageReport report, boolean scanning, boolean scanEnabled, String autoCleanToSelect) {
            syncScanButton(scanEnabled);
            spaceRow.setDescription(formatSpaceDesc(report, scanning));
            if (autoCleanToSelect != null) autoCleanSeg.setSelected(autoCleanToSelect);
            autoRow.setDescription(formatAutoCleanDesc(report.autoClean()));
        }

        void setSelectedAutoClean(String val) { autoCleanSeg.setSelected(val); }
        void syncScanButton(boolean enabled) { setBtnEnabled(scanBtn, enabled); }

        void setResult(String kind, String text) {
            resultKind = kind == null ? "" : kind;
            resultText = text == null ? "" : text;
            syncResultView();
        }

        void syncResultView() {
            resultView.setText(resultText);
            resultView.setVisibility(resultText.isEmpty() ? View.GONE : View.VISIBLE);
            int col = "ok".equals(resultKind) ? theme.okColor : ("err".equals(resultKind) ? theme.errColor : theme.fgMuted);
            styleTv(resultView, theme, 12.5f, false, col, false);
        }
    }

    static boolean canShowInContext(Context c) {
        while (c instanceof ContextWrapper cw && !(c instanceof Activity)) {
            c = cw.getBaseContext();
        }
        return !(c instanceof Activity act) ? c != null : (!act.isFinishing() && !act.isDestroyed());
    }

    static void safeDismiss(FormControlsKit.GoldenDialog d) {
        if (d == null) return;
        try {
            if (d.isShowing()) d.dismiss();
        } catch (WindowManager.BadTokenException | IllegalArgumentException ignored) {
            /* 窗口已销毁时安全忽略弹窗关闭异常 */
        }
    }

    static PageShellKit.CardList makeCard(Context ctx, NativeTheme theme) {
        PageShellKit.CardList c = new PageShellKit.CardList(ctx, theme);
        c.setContentPaddingDp(14, 2);
        return c;
    }

    static View buildCardHead(Context ctx, NativeTheme theme, String title, String desc, View... actions) {
        LinearLayout box = vCol(ctx);
        box.setPadding(0, theme.dp(12), 0, theme.dp(12));
        box.addView(makeTv(ctx, theme, 14.5f, true, theme.fg, false, title), new LinearLayout.LayoutParams(MP, WC));
        if (desc != null && !desc.isEmpty()) {
            TextView dv = makeTv(ctx, theme, 12.5f, false, theme.fgMuted, false, desc);
            dv.setLineSpacing(theme.dpF(2f), 1f);
            box.addView(dv, lp(MP, WC, 0, theme.dp(3), 0, 0));
        }
        if (actions != null && actions.length > 0) {
            box.addView(wrapBar(ctx, theme, theme.dp(8), actions));
        }
        return box;
    }

    static View buildItemRow(
            Context ctx, NativeTheme theme, String title, String meta, boolean monoMeta, View actionBtn) {
        LinearLayout row = hRow(ctx, Gravity.CENTER_VERTICAL);
        row.setPadding(0, theme.dp(9), 0, theme.dp(9));
        LinearLayout col = vCol(ctx);
        TextView tv = makeTv(ctx, theme, 13.5f, false, theme.fg, false, title);
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(tv, new LinearLayout.LayoutParams(MP, WC));
        if (meta != null && !meta.isEmpty()) {
            col.addView(makeTv(ctx, theme, 12f, false, theme.fgMuted, monoMeta, meta), lp(MP, WC, 0, theme.dp(2), 0, 0));
        }
        row.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));
        if (actionBtn != null) row.addView(actionBtn, lp(WC, WC, theme.dp(10), 0, 0, 0));
        return row;
    }

    static View wrapBar(Context ctx, NativeTheme theme, int topPx, View... btns) {
        GeneralDialogsHelper.WrapRow bar = new GeneralDialogsHelper.WrapRow(ctx, theme.dp(8), theme.dp(8));
        bar.setClipChildren(false);
        bar.setClipToPadding(false);
        bar.setLayoutParams(lp(MP, WC, 0, topPx, 0, 0));
        for (View b : btns) {
            if (b != null) bar.addView(b, new ViewGroup.LayoutParams(WC, WC));
        }
        return bar;
    }

    static void syncCheckBox(NativeTheme theme, TextView tv, GradientDrawable bg, boolean checked, boolean locked) {
        bg.setCornerRadius(theme.dpF(5f));
        bg.setColor(checked ? theme.accent : Color.TRANSPARENT);
        bg.setStroke(theme.borderPx(1.5f), checked ? theme.accent : theme.fgMuted);
        tv.setText(checked ? "✓" : "");
        tv.setAlpha(locked ? 0.4f : 1f);
    }

    static TextView makeBtn(Context ctx, NativeTheme theme, String label, String variant, Runnable cb) {
        return PageShellKit.StyledButton.makeButton(ctx, theme, label, variant, true, cb);
    }

    static void setBtnEnabled(View v, boolean en) {
        v.setEnabled(en);
        v.setAlpha(en ? 1f : 0.45f);
    }

    static String autoCleanValueOf(SettingsOpsModels.AutoCleanConfig ac) {
        return ac != null && ac.enabled() ? ac.every() : "off";
    }

    static String errMsg(String s) { return s == null || s.isEmpty() ? UiCopy.failed() : s; }

    static SettingsOpsModels.StorageReport withAutoClean(
            SettingsOpsModels.StorageReport r, SettingsOpsModels.AutoCleanConfig ac) {
        return new SettingsOpsModels.StorageReport(
            r.ok(), r.scanning(), r.hasScan(), r.scannedAt(), r.scanMs(), r.totalBytes(),
            r.deviceFreeBytes(), r.deviceTotalBytes(), ac, r.categories(), r.tempPicks(),
            r.topSessions(), r.orphanComponents(), r.trashCount(), r.trashBytes(), r.usageBytes(), r.error());
    }

    static String formatSpaceDesc(SettingsOpsModels.StorageReport report, boolean scanning) {
        String when = scanning
            ? NativeTheme.t("正在扫描…")
            : (report.hasScan() ? NativeTheme.f("上次扫描：{0}", relTime(report.scannedAt())) : NativeTheme.t("还没扫描过"));
        if (!report.hasScan()) return when;
        return NativeTheme.f(
                "本应用共占 {0}，设备还剩 {1}",
                SettingsOpsModels.formatBytesOrDash(report.totalBytes()),
                SettingsOpsModels.formatBytesOrDash(report.deviceFreeBytes()))
            + "\n" + when;
    }

    static String formatAutoCleanDesc(SettingsOpsModels.AutoCleanConfig ac) {
        String lastAuto = ac.lastAtMs() > 0L
            ? NativeTheme.f("上次自动清理：{0}，腾出 {1}", relTime(ac.lastAtMs()), SettingsOpsModels.formatBytes(ac.lastFreedBytes()))
            : NativeTheme.t("还没自动清理过");
        return NativeTheme.t("只清缓存、7 天没动过的临时文件与过期日志；会话、你的文件、程序永不自动删") + "\n" + lastAuto;
    }

    static String formatCleanResult(SettingsOpsModels.StorageCleanResult r) {
        String msg = NativeTheme.f("✓ 删了 {0} 项，腾出 {1}", r.deletedCount(), SettingsOpsModels.formatBytes(r.freedBytes()));
        if (r.skippedCount() > 0) {
            msg += "；" + NativeTheme.f("{0} 项没删（正在用或不在允许的范围里）", r.skippedCount());
        }
        return msg;
    }

    static String cacheLabel(String id) {
        return switch (id == null ? "" : id) {
            case "webview" -> NativeTheme.t("内置浏览器");
            case "gh" -> "GitHub CLI";
            case "pkg" -> NativeTheme.t("pkg 下载的安装包");
            default -> id == null ? "" : id;
        };
    }

    static String programRowTitle(SettingsOpsModels.StorageDetailRow r) {
        return switch (r.kind()) {
            case "toolkit" -> NativeTheme.t("工具包");
            case "components" -> NativeTheme.t("组件");
            case "compData" -> NativeTheme.f("组件的运行数据（{0}）", NativeTheme.isCodex() ? "~/.codex" : "~/.hachineo");
            case "cli" -> ("codex".equals(r.id()) ? "Codex CLI " : ("claude".equals(r.id()) ? "Claude Code " : "Antigravity CLI (agy) "))
                + r.label() + (r.active() ? " · " + NativeTheme.t("正在用") : "");
            case "pkg" -> NativeTheme.f("pkg 装的 {0}", r.id() + (r.label().isEmpty() ? "" : " " + r.label()));
            case "workspace" -> NativeTheme.t("工作区");
            case "shared" -> NativeTheme.isCodex()
                    && (r.id().endsWith("/Codnexture") || r.id().endsWith("/codnexture")
                        || r.id().endsWith("/HachiNeo") || r.id().endsWith("/hachineo"))
                ? NativeTheme.t("共享目录 /sdcard/codnexture")
                : ((r.id().endsWith("/HachiNeo") || r.id().endsWith("/hachineo"))
                    ? NativeTheme.t("共享目录 /sdcard/hachineo")
                    : (NativeTheme.t("共享目录") + " " + r.id()));
            default -> r.label().isEmpty() ? r.id() : r.label();
        };
    }

    static String relTime(long tsMs) {
        if (tsMs <= 0L) return "—";
        long d = Math.max(0L, System.currentTimeMillis() - tsMs);
        if (d < 60_000L) return NativeTheme.t("刚刚");
        if (d < 3_600_000L) return NativeTheme.f("{0} 分钟前", d / 60_000L);
        if (d < 86_400_000L) return NativeTheme.f("{0} 小时前", d / 3_600_000L);
        if (d < 30L * 86_400_000L) return NativeTheme.f("{0} 天前", d / 86_400_000L);
        return DateFormat.getDateInstance(DateFormat.MEDIUM, appLocale()).format(new Date(tsMs));
    }

    static Locale appLocale() {
        String c = NativeHostBridge.lang();
        Locale l = (c == null || c.isEmpty()) ? null : Locale.forLanguageTag(c);
        return (l == null || l.getLanguage().isEmpty()) ? Locale.getDefault() : l;
    }

    static ExecutorService daemonIo(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread th = new Thread(r, name);
            th.setDaemon(true);
            return th;
        });
    }

    static LinearLayout vCol(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setClipChildren(false);
        l.setClipToPadding(false);
        return l;
    }

    static LinearLayout hRow(Context ctx, int grav) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(grav);
        return l;
    }

    static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col, boolean mono, String text) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        styleTv(tv, t, sp, bold, col, mono);
        tv.setText(text);
        return tv;
    }

    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col, boolean mono) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(mono ? t.monoTypeface : (bold ? t.uiBoldTypeface : t.uiTypeface));
        if (mono) tv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        tv.setTextColor(col);
    }

    static LinearLayout.LayoutParams lp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMarginStart(ms);
        p.topMargin = mt;
        p.setMarginEnd(me);
        p.bottomMargin = mb;
        return p;
    }
}
