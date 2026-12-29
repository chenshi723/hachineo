package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.net.NativeUsageClient;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** 1080×H 使用月报海报离屏 Bitmap 渲染器（移植 11-usage.js usDraw）、月报预览/管理弹层及额度消费卡绑定器。 */
public final class UsagePosterRenderer {
    public static final int POSTER_WIDTH = 1080;
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private static final ExecutorService POSTER_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hachineo-usage-poster");
        t.setDaemon(true);
        return t;
    });

    public record LocalProfile(String name, String avatarDataUri) {}

    public interface ManageCallbacks {
        void onToggleRecording(boolean enabled, Consumer<Boolean> done);
        void onReimport();
        void onClearMonth(int year, int month0, String monthLabel);
        void onClearAll();
        void onShowDialog(FormControlsKit.GoldenDialog dialog);
    }

    private UsagePosterRenderer() {}

    public static LocalProfile readLocalProfile(Context appCtx, String loginEmail) {
        String raw = UiPrefsStore.getString(appCtx, "cc.profile", "{}");
        String name = "";
        String av = "";
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(raw == null || raw.isEmpty() ? "{}" : raw));
            name = MiniJson.str(m, "name", "").trim();
            av = MiniJson.str(m, "av", "").trim();
        } catch (RuntimeException ignored) {
            /* 损坏的 cc.profile 回退默认值 */
        }
        if (name.isEmpty() && loginEmail != null && !loginEmail.isEmpty()) {
            int at = loginEmail.indexOf('@');
            name = at > 0 ? loginEmail.substring(0, at) : loginEmail;
        }
        return new LocalProfile(name.isEmpty() ? NativeTheme.appLabel() : name, av);
    }

    /** 离屏线程调用：按当前皮肤与主题生成 1080×H ARGB_8888 月报海报 Bitmap。 */
    public static Bitmap renderPoster(UsageModels.MonthStats st, NativeTheme theme, LocalProfile who) {
        return UsagePosterDrawHelper.renderPoster(st, theme, who);
    }

    /** 弹出 12 个月切换 + 离屏渲染预览 + 保存 / 分享 GoldenDialog（单线程串行防 OOM + 严格 swap-before-recycle）。 */
    public static FormControlsKit.GoldenDialog showPreviewDialog(
            Context ctx,
            NativeTheme theme,
            CenterPageHost host,
            UsageModels.UsageData data,
            String loginEmail,
            Handler mainHandler,
            Runnable onDismissed) {
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(ctx, theme, NativeTheme.t("月报"), 540);
        Context appCtx = ctx.getApplicationContext();
        TimeZone tz = TimeZone.getDefault();
        long nowMs = System.currentTimeMillis();
        Calendar nowCal = UsageModels.localDayStart(nowMs, tz);
        final int curY = nowCal.get(Calendar.YEAR);
        final int curM = nowCal.get(Calendar.MONTH);
        final int[] sel = { curY, curM };
        final Bitmap[] activeBmp = { null };
        final AtomicReference<Bitmap> inflightBmp = new AtomicReference<>();
        final AtomicBoolean dismissed = new AtomicBoolean(false);
        final AtomicInteger gen = new AtomicInteger(0);
        final boolean[] exporting = { false };
        final TextView[] expBtns = new TextView[2];

        UsagePosterWidgets.MonthStripView strip = new UsagePosterWidgets.MonthStripView(ctx, theme);
        strip.setData(UsageModels.last12Months(data, nowMs, tz), sel[0], sel[1]);
        dlg.body().addView(strip, new LinearLayout.LayoutParams(MP, WC));

        LinearLayout nav = new LinearLayout(ctx);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        ImageView prevBtn = makeNavBtn(ctx, theme, "ic_chev_left", NativeTheme.t("上个月"));
        ImageView nextBtn = makeNavBtn(ctx, theme, "ic_chev_right", NativeTheme.t("下个月"));
        TextView monthTv = makeTv(ctx, theme, 15f, true, theme.fg, false, "");
        monthTv.setGravity(Gravity.CENTER);
        nav.addView(prevBtn, new LinearLayout.LayoutParams(theme.dp(36), theme.dp(36)));
        nav.addView(monthTv, new LinearLayout.LayoutParams(0, WC, 1f));
        nav.addView(nextBtn, new LinearLayout.LayoutParams(theme.dp(36), theme.dp(36)));
        dlg.body().addView(nav, mlp(MP, WC, 0, theme.dp(8), 0, theme.dp(8)));

        TextView statusTv = makeTv(ctx, theme, 12.5f, false, theme.tokens.fg3Decor, false, UiCopy.loading());
        statusTv.setGravity(Gravity.CENTER);
        dlg.body().addView(statusTv, new LinearLayout.LayoutParams(MP, WC));

        ImageView previewIv = new ImageView(ctx);
        previewIv.setAdjustViewBounds(true);
        previewIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        dlg.body().addView(previewIv, mlp(MP, WC, 0, theme.dp(6), 0, 0));

        Runnable renderNow = () -> {
            if (dismissed.get()) {
                return;
            }
            int y = sel[0];
            int m = sel[1];
            monthTv.setText(formatMonthTitle(y, m));
            boolean atMax = y > curY || (y == curY && m >= curM);
            nextBtn.setEnabled(!atMax);
            nextBtn.setAlpha(atMax ? 0.3f : 1f);
            strip.setSelected(y, m);
            statusTv.setText(UiCopy.loading());
            statusTv.setTextColor(theme.tokens.fg3Decor);
            statusTv.setVisibility(View.VISIBLE);
            int myGen = gen.incrementAndGet();
            try {
                POSTER_IO.execute(() -> {
                    if (dismissed.get() || myGen != gen.get()) {
                        return;
                    }
                    Bitmap fresh = null;
                    try {
                        UsageModels.MonthStats stats = UsageModels.monthStats(
                                data, y, m, System.currentTimeMillis(), tz);
                        fresh = renderPoster(stats, theme, readLocalProfile(appCtx, loginEmail));
                        final Bitmap posted = fresh;
                        recycleQuiet(inflightBmp.getAndSet(posted));
                        fresh = null;
                        if (dismissed.get() || myGen != gen.get()) {
                            if (inflightBmp.compareAndSet(posted, null)) recycleQuiet(posted);
                            return;
                        }
                        if (!mainHandler.post(() -> {
                            if (!inflightBmp.compareAndSet(posted, null)) return;
                            if (dismissed.get() || myGen != gen.get()) {
                                recycleQuiet(posted);
                                return;
                            }
                            Bitmap old = activeBmp[0];
                            activeBmp[0] = posted;
                            previewIv.setImageBitmap(posted);
                            if (old != null && old != posted) recycleQuiet(old);
                            statusTv.setVisibility(View.GONE);
                        })) {
                            if (inflightBmp.compareAndSet(posted, null)) recycleQuiet(posted);
                        }
                    } catch (Throwable t) {
                        recycleQuiet(fresh);
                        String err = (t.getMessage() == null || t.getMessage().isEmpty())
                                ? UiCopy.failed()
                                : t.getMessage();
                        mainHandler.post(() -> {
                            if (!dismissed.get() && myGen == gen.get()) {
                                statusTv.setText("✗ " + err);
                                statusTv.setTextColor(theme.errColor);
                                statusTv.setVisibility(View.VISIBLE);
                            }
                        });
                    }
                });
            } catch (RejectedExecutionException ignored) {
                /* 渲染队列关闭后跳过渲染 */
            }
        };

        Consumer<Boolean> setBusy = busy -> {
            exporting[0] = busy;
            for (TextView b : expBtns) {
                if (b != null) {
                    b.setEnabled(!busy);
                    b.setAlpha(busy ? 0.45f : 1f);
                }
            }
        };

        strip.setOnPick((y, m) -> {
            sel[0] = y;
            sel[1] = m;
            renderNow.run();
        });
        prevBtn.setOnClickListener(v -> {
            Calendar c = UsageModels.localMonthStart(sel[0], sel[1] - 1, tz);
            sel[0] = c.get(Calendar.YEAR);
            sel[1] = c.get(Calendar.MONTH);
            renderNow.run();
        });
        nextBtn.setOnClickListener(v -> {
            if (sel[0] > curY || (sel[0] == curY && sel[1] >= curM)) {
                return;
            }
            Calendar c = UsageModels.localMonthStart(sel[0], sel[1] + 1, tz);
            sel[0] = c.get(Calendar.YEAR);
            sel[1] = c.get(Calendar.MONTH);
            renderNow.run();
        });
        expBtns[0] = dlg.addFooterButton(UiCopy.share(), "ghost", () -> {
            if (exporting[0] || dismissed.get()) {
                return;
            }
            setBusy.accept(true);
            exportPoster(
                    appCtx, host, data, theme, loginEmail, sel[0], sel[1], true, dismissed, mainHandler,
                    () -> setBusy.accept(false));
        });
        expBtns[1] = dlg.addFooterButton(NativeTheme.t("保存图片"), "primary", () -> {
            if (exporting[0] || dismissed.get()) {
                return;
            }
            setBusy.accept(true);
            exportPoster(
                    appCtx, host, data, theme, loginEmail, sel[0], sel[1], false, dismissed, mainHandler,
                    () -> setBusy.accept(false));
        });
        dlg.setOnDismiss(() -> {
            dismissed.set(true);
            gen.incrementAndGet();
            recycleQuiet(inflightBmp.getAndSet(null));
            Bitmap old = activeBmp[0];
            activeBmp[0] = null;
            previewIv.setImageDrawable(null);
            recycleQuiet(old);
            if (onDismissed != null) onDismissed.run();
        });
        renderNow.run();
        return dlg;
    }

    /** 弹出「管理统计数据」GoldenDialog（记录开关 + 重补 + 清除本月 + 清空全部）。 */
    public static FormControlsKit.GoldenDialog showManageDialog(
            Context ctx, NativeTheme theme, UsageModels.UsageData data, int curY, int curM, ManageCallbacks cb) {
        return UsageAccountCardHelper.showManageDialog(ctx, theme, data, curY, curM, cb);
    }

    /** 绑定「额度与消费」卡片内容（当前接口进度条/账本 + 可折叠其他接口明细）。 */
    public static void bindAccountCard(
            Context ctx,
            NativeTheme t,
            NativeUsageClient.AccountOverview ov,
            UsageModels.QuotaLimits cachedLimits,
            TextView acctNameTv,
            LinearLayout curBox,
            LinearLayout othersBox,
            Set<String> expandedOthers) {
        UsageAccountCardHelper.bindAccountCard(ctx, t, ov, cachedLimits, acctNameTv, curBox, othersBox, expandedOthers);
    }

    public static String formatResetTime(long sec, boolean weekly) {
        Date d = new Date(sec * 1000L);
        Calendar a = Calendar.getInstance();
        Calendar n = Calendar.getInstance();
        a.setTime(d);
        Locale loc = appLocale();
        if (weekly) {
            return new SimpleDateFormat("EEE HH:mm", loc).format(d);
        }
        boolean sameDay = a.get(Calendar.YEAR) == n.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == n.get(Calendar.DAY_OF_YEAR);
        return new SimpleDateFormat(sameDay ? "HH:mm" : "M/d HH:mm", loc).format(d);
    }

    private static void exportPoster(
            Context appCtx,
            CenterPageHost host,
            UsageModels.UsageData data,
            NativeTheme theme,
            String loginEmail,
            int year,
            int month0,
            boolean share,
            AtomicBoolean dismissed,
            Handler mainHandler,
            Runnable onDone) {
        if (host == null || data == null || dismissed.get()) {
            onDone.run();
            return;
        }
        String brand = NativeTheme.isCodex() ? "codnexture" : "hachineo";
        String fileName = String.format(Locale.ROOT, "%s-usage-%04d-%02d.png", brand, year, month0 + 1);
        try {
            POSTER_IO.execute(() -> {
                Bitmap bmp = null;
                try {
                    if (dismissed.get()) {
                        mainHandler.post(onDone);
                        return;
                    }
                    UsageModels.MonthStats stats = UsageModels.monthStats(
                            data, year, month0, System.currentTimeMillis(), TimeZone.getDefault());
                    bmp = renderPoster(stats, theme, readLocalProfile(appCtx, loginEmail));
                    if (dismissed.get()) {
                        mainHandler.post(onDone);
                        return;
                    }
                    ByteArrayOutputStream bos = new ByteArrayOutputStream(128 * 1024);
                    if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)) {
                        throw new IllegalStateException(NativeTheme.t(share ? "分享失败" : "保存失败"));
                    }
                    recycleQuiet(bmp);
                    bmp = null;
                    byte[] png = bos.toByteArray();
                    if (share) {
                        NativeUsageClient.ExportFileResult up = NativeUsageClient.uploadUsageCardPng(appCtx, fileName, png);
                        mainHandler.post(() -> {
                            onDone.run();
                            if (dismissed.get()) {
                                return;
                            }
                            if (up.ok()) {
                                host.shareGatewayFile(up.file(), "image/png");
                            } else {
                                host.toast(up.error().isEmpty() ? NativeTheme.t("分享失败") : up.error());
                            }
                        });
                    } else {
                        NativeUsageClient.uploadUsageCardPng(appCtx, fileName, png);
                        mainHandler.post(() -> {
                            onDone.run();
                            if (!dismissed.get()) {
                                host.saveAsBytes(png, fileName, "image/png");
                            }
                        });
                    }
                } catch (Throwable t) {
                    String err = (t.getMessage() == null || t.getMessage().isEmpty())
                            ? NativeTheme.t(share ? "分享失败" : "保存失败")
                            : t.getMessage();
                    mainHandler.post(() -> {
                        onDone.run();
                        if (!dismissed.get()) {
                            host.toast(err);
                        }
                    });
                } finally {
                    recycleQuiet(bmp);
                }
            });
        } catch (RejectedExecutionException ignored) {
            /* 导出队列关闭时恢复按钮状态 */
            onDone.run();
        }
    }

    static Locale appLocale() {
        String l = NativeHostBridge.lang();
        return (l == null || l.isEmpty()) ? Locale.getDefault() : Locale.forLanguageTag(l);
    }

    public static String formatMonthTitle(int y, int m) {
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(y, m, 1);
        Locale loc = appLocale();
        String fmt = "zh".equals(loc.getLanguage()) ? "yyyy年M月" : "MMMM yyyy";
        return new SimpleDateFormat(fmt, loc).format(c.getTime());
    }

    static void recycleQuiet(Bitmap b) {
        if (b != null && !b.isRecycled()) {
            b.recycle();
        }
    }

    private static ImageView makeNavBtn(Context ctx, NativeTheme t, String icon, String desc) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setContentDescription(desc);
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setStateListAnimator(null);
        int pad = t.dp(8);
        iv.setPadding(pad, pad, pad, pad);
        ThemeIcons.applyTo(iv, icon, t.fgSub);
        return iv;
    }

    static TextView makeTv(
            Context ctx, NativeTheme t, float sp, boolean bold, int col, boolean mono, String text) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(mono ? t.monoTypeface : (bold ? t.uiBoldTypeface : t.uiTypeface));
        if (mono) {
            tv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        }
        tv.setTextColor(col);
        tv.setText(text);
        return tv;
    }

    static LinearLayout.LayoutParams mlp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }
}
