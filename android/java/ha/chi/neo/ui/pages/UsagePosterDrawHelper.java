package ha.chi.neo.ui.pages;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeTokens;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;

/** 1080×H 使用月报海报离屏 Canvas 绘制器。 */
final class UsagePosterDrawHelper {
    private static final int POSTER_WIDTH = UsagePosterRenderer.POSTER_WIDTH;
    private static final int PAD = 72;

    private UsagePosterDrawHelper() {}

    static Bitmap renderPoster(
            UsageModels.MonthStats st, NativeTheme theme, UsagePosterRenderer.LocalProfile who) {
        boolean dark = theme.dark;
        int bg0 = dark ? theme.tokens.bg2 : theme.bg;
        int bg1 = dark ? theme.bg : theme.tokens.bg2;
        int acc = theme.accent;
        int fg = theme.fg;
        int fg2 = theme.fgSub;
        int fg3 = theme.tokens.fg3Decor;
        int on = theme.bg;
        int acc2 = dark
                ? SkinRules.mixColors(ha.chi.neo.ui.theme.UiColorTokens.INK_WHITE, acc, 0.30f)
                : SkinRules.mixColors(ha.chi.neo.ui.theme.UiColorTokens.INK_PURE_BLACK, acc, 0.15f);
        int tileCol = ThemeTokens.withAlpha(fg, dark ? 14 : 13);
        int calRows = Math.max(1, (st.firstWeekdayMon0() + st.cal().size() + 6) / 7);
        int cell = (POSTER_WIDTH - 2 * PAD - 6 * 14) / 7;
        int calH = 52 + calRows * (cell + 14);
        int mdRows = Math.min(st.models().size(), 4);
        int h = 880 + calH + 70 + 300 + (mdRows > 0 ? 90 + mdRows * 64 : 0) + 110;

        Bitmap bmp = Bitmap.createBitmap(POSTER_WIDTH, h, Bitmap.Config.ARGB_8888);
        boolean ok = false;
        try {
            Canvas c = new Canvas(bmp);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
            Typeface reg = theme.uiTypeface != null ? theme.uiTypeface : Typeface.SANS_SERIF;
            Typeface bold = theme.uiBoldTypeface != null ? theme.uiBoldTypeface : Typeface.DEFAULT_BOLD;
            RectF rf = new RectF();

            p.setShader(new LinearGradient(0f, 0f, 0f, h, bg0, bg1, Shader.TileMode.CLAMP));
            c.drawRect(0f, 0f, POSTER_WIDTH, h, p);
            p.setShader(new RadialGradient(
                    POSTER_WIDTH - 120f,
                    60f,
                    560f,
                    ThemeTokens.withAlpha(acc, dark ? 77 : 41),
                    ThemeTokens.withAlpha(acc, 0),
                    Shader.TileMode.CLAMP));
            c.drawRect(0f, 0f, POSTER_WIDTH, h, p);
            p.setShader(null);

            float y = PAD + 34f;
            String brandTitle = NativeTheme.appLabel() + " · " + NativeTheme.t("使用月报");
            drawTxt(c, tp, brandTitle, PAD, y, 30f, reg, fg2, Paint.Align.LEFT);
            if (who != null) {
                UsagePosterWidgets.drawProfileBadge(c, p, tp, who, y, acc, fg, on, bold);
            }
            y += 92f;
            drawTxt(c, tp, UsagePosterRenderer.formatMonthTitle(st.year(), st.month0()), PAD, y, 76f, bold, fg, Paint.Align.LEFT);

            y += 190f;
            String hero = UsageModels.formatGrouped(st.tot().m());
            tp.setTypeface(bold);
            tp.setTextSize(168f);
            tp.setTextAlign(Paint.Align.LEFT);
            float nw = tp.measureText(hero);
            tp.setShader(new LinearGradient(PAD, y - 150f, PAD + Math.max(1f, nw), y, acc2, acc, Shader.TileMode.CLAMP));
            c.drawText(hero, PAD - 6f, y, tp);
            tp.setShader(null);
            drawTxt(c, tp, NativeTheme.t("次对话"), PAD + nw + 20f, y - 12f, 44f, bold, fg, Paint.Align.LEFT);

            Integer dp = st.deltaPercent();
            y += 62f;
            String deltaText;
            if (dp == null) {
                deltaText = NativeTheme.t("本月使用概览");
            } else {
                String pctStr = (dp >= 0 ? "+" : "") + dp + "%";
                deltaText = st.partial()
                        ? NativeTheme.f("比上月同期 {0}", pctStr)
                        : NativeTheme.f("比上月 {0}", pctStr);
            }
            int deltaCol = dp == null ? fg2 : (dp >= 0 ? theme.okColor : theme.errColor);
            drawTxt(c, tp, deltaText, PAD, y, 32f, reg, deltaCol, Paint.Align.LEFT);

            y += 50f;
            drawSummaryTiles(c, p, tp, rf, st, y, tileCol, fg, fg3, reg, bold);

            y += 380f;
            drawCalendarGrid(c, p, tp, rf, st, y, cell, acc, acc2, fg, fg2, fg3, on, reg, bold);

            y += calH + 70f;
            drawHourlyBars(c, p, tp, rf, st, y, acc, fg, fg3, reg, bold);

            y += 300f;
            if (mdRows > 0) {
                drawModelBars(c, p, tp, rf, st, mdRows, y, acc, fg, fg2, reg, bold);
                y += 90f + mdRows * 64f;
            }
            p.setColor(ThemeTokens.withAlpha(fg, 20));
            c.drawRect(PAD, y, POSTER_WIDTH - PAD, y + 2f, p);
            String footLeft = NativeTheme.f(
                    "{0} 轮回复 · 读了 {1} token",
                    UsageModels.formatGrouped(st.tot().t()),
                    UsageModels.formatCompactCount(st.tot().inTok()));
            drawTxt(c, tp, fitText(tp, footLeft, 24f, reg, 480f), PAD, y + 56f, 24f, reg, fg3, Paint.Align.LEFT);
            String footRight = NativeTheme.isCodex() ? "Codnexture" : "github.com/chenshi723/hachineo";
            drawTxt(c, tp, footRight, POSTER_WIDTH - PAD, y + 56f, 22f, bold, fg2, Paint.Align.RIGHT);
            ok = true;
            return bmp;
        } finally {
            if (!ok) {
                UsagePosterRenderer.recycleQuiet(bmp);
            }
        }
    }

    private static void drawSummaryTiles(
            Canvas c,
            Paint p,
            Paint tp,
            RectF rf,
            UsageModels.MonthStats st,
            float y,
            int tileCol,
            int fg,
            int fg3,
            Typeface reg,
            Typeface bold) {
        String topDayLbl = st.topDayOfMonth() > 0
                ? NativeTheme.f("最忙的一天 · {0} 次", UsageModels.formatGrouped(st.topMsgs()))
                : NativeTheme.t("最忙的一天");
        String topDayVal = st.topDayOfMonth() > 0
                ? formatShortDay(st.year(), st.month0(), st.topDayOfMonth())
                : "—";
        String[][] tiles = {
                { NativeTheme.t("活跃天数"), NativeTheme.f("{0} / {1} 天", st.activeDays(), st.daysInMonth()) },
                { NativeTheme.t("会话"), NativeTheme.f("{0} 个", UsageModels.formatGrouped(st.tot().sessions().size())) },
                { NativeTheme.t("最长连续"), NativeTheme.f("{0} 天", st.bestStreak()) },
                { topDayLbl, topDayVal },
                { NativeTheme.t("工具调用"), NativeTheme.f("{0} 次", UsageModels.formatCompactCount(st.tot().tl())) },
                { NativeTheme.t("模型写了"), UsageModels.formatCompactCount(st.tot().outTok()) + " token" },
        };
        float tw = (POSTER_WIDTH - 2f * PAD - 48f) / 3f;
        for (int i = 0; i < 6; i++) {
            float tx = PAD + (i % 3) * (tw + 24f);
            float ty = y + (i / 3) * 170f;
            p.setStyle(Paint.Style.FILL);
            p.setColor(tileCol);
            rf.set(tx, ty, tx + tw, ty + 146f);
            c.drawRoundRect(rf, 26f, 26f, p);
            drawTxt(c, tp, tiles[i][0], tx + 28f, ty + 52f, 26f, reg, fg3, Paint.Align.LEFT);
            drawTxt(c, tp, fitText(tp, tiles[i][1], 40f, bold, tw - 56f), tx + 28f, ty + 110f, 40f, bold, fg, Paint.Align.LEFT);
        }
    }

    private static void drawCalendarGrid(
            Canvas c,
            Paint p,
            Paint tp,
            RectF rf,
            UsageModels.MonthStats st,
            float y,
            int cell,
            int acc,
            int acc2,
            int fg,
            int fg2,
            int fg3,
            int on,
            Typeface reg,
            Typeface bold) {
        drawTxt(c, tp, NativeTheme.t("每天"), PAD, y + 10f, 30f, bold, fg, Paint.Align.LEFT);
        String[] wk = narrowWeekdaysMonFirst();
        for (int i = 0; i < 7; i++) {
            drawTxt(c, tp, wk[i], PAD + i * (cell + 14f) + cell * 0.5f, y + 58f, 22f, reg, fg3, Paint.Align.CENTER);
        }
        long maxDay = 1L;
        for (UsageModels.CalDay d : st.cal()) {
            if (d.msgs() > maxDay) {
                maxDay = d.msgs();
            }
        }
        int[] lv = {
                ThemeTokens.withAlpha(fg, 15),
                ThemeTokens.withAlpha(acc, 71),
                ThemeTokens.withAlpha(acc, 122),
                ThemeTokens.withAlpha(acc, 179),
                ThemeTokens.withAlpha(acc, 230),
                acc2
        };
        int futCol = ThemeTokens.withAlpha(fg, 6);
        for (int i = 0; i < st.cal().size(); i++) {
            UsageModels.CalDay d = st.cal().get(i);
            int k = i + st.firstWeekdayMon0();
            float cx = PAD + (k % 7) * (cell + 14f);
            float cy = y + 76f + (k / 7) * (cell + 14f);
            int l = d.msgs() > 0L ? Math.min(5, 1 + (int) ((d.msgs() / (double) maxDay) * 4.999)) : 0;
            p.setStyle(Paint.Style.FILL);
            p.setColor(d.future() ? futCol : lv[l]);
            rf.set(cx, cy, cx + cell, cy + cell);
            c.drawRoundRect(rf, 18f, 18f, p);
            if (d.isToday()) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(3f);
                p.setColor(fg);
                rf.set(cx + 1.5f, cy + 1.5f, cx + cell - 1.5f, cy + cell - 1.5f);
                c.drawRoundRect(rf, 17f, 17f, p);
                p.setStyle(Paint.Style.FILL);
            }
            int dayCol = l >= 4 ? on : (d.future() ? fg3 : fg2);
            drawTxt(c, tp, String.valueOf(d.dayOfMonth()), cx + 16f, cy + 34f, 22f, bold, dayCol, Paint.Align.LEFT);
            if (d.msgs() > 0L) {
                String msgCount = UsageModels.formatGrouped(d.msgs());
                drawTxt(c, tp, msgCount, cx + cell - 16f, cy + cell - 18f, 28f, bold, l >= 4 ? on : fg, Paint.Align.RIGHT);
            }
        }
    }

    private static void drawHourlyBars(
            Canvas c,
            Paint p,
            Paint tp,
            RectF rf,
            UsageModels.MonthStats st,
            float y,
            int acc,
            int fg,
            int fg3,
            Typeface reg,
            Typeface bold) {
        long hmax = 1L;
        for (long v : st.tot().hours24()) {
            if (v > hmax) {
                hmax = v;
            }
        }
        drawTxt(c, tp, NativeTheme.t("一天里什么时候聊"), PAD, y, 30f, bold, fg, Paint.Align.LEFT);
        if (st.tot().m() > 0L) {
            String peak = NativeTheme.f("最常在 {0} 点前后", st.peakHour());
            drawTxt(c, tp, peak, POSTER_WIDTH - PAD, y, 26f, reg, acc, Paint.Align.RIGHT);
        }
        float bw = (POSTER_WIDTH - 2f * PAD) / 24f;
        float by = y + 200f;
        int hrMid = ThemeTokens.withAlpha(acc, 115);
        int hrOff = ThemeTokens.withAlpha(fg, 18);
        for (int i = 0; i < 24; i++) {
            long v = st.tot().hours24()[i];
            float bh = Math.max(4f, (float) ((v / (double) hmax) * 150.0));
            p.setColor(v == hmax && v > 0L ? acc : (v > 0L ? hrMid : hrOff));
            rf.set(PAD + i * bw + 4f, by - bh, PAD + (i + 1) * bw - 4f, by);
            c.drawRoundRect(rf, 6f, 6f, p);
            if (i % 6 == 0) {
                String lbl = String.format(Locale.ROOT, "%02d", i);
                drawTxt(c, tp, lbl, PAD + i * bw + bw * 0.5f, by + 40f, 22f, reg, fg3, Paint.Align.CENTER);
            }
        }
    }

    private static void drawModelBars(
            Canvas c,
            Paint p,
            Paint tp,
            RectF rf,
            UsageModels.MonthStats st,
            int mdRows,
            float y,
            int acc,
            int fg,
            int fg2,
            Typeface reg,
            Typeface bold) {
        drawTxt(c, tp, NativeTheme.t("用得最多的模型"), PAD, y, 30f, bold, fg, Paint.Align.LEFT);
        long sum = 0L;
        for (UsageModels.NameValue nv : st.models()) {
            sum += nv.value();
        }
        float barX = PAD + 420f;
        float barMaxW = POSTER_WIDTH - 2f * PAD - 420f - 110f;
        int trackC = ThemeTokens.withAlpha(fg, 18);
        int subBarC = ThemeTokens.withAlpha(acc, 140);
        for (int i = 0; i < mdRows; i++) {
            UsageModels.NameValue nv = st.models().get(i);
            float ry = y + 50f + i * 64f;
            float pct = sum > 0L ? (float) nv.value() / sum : 0f;
            String mName = fitText(tp, UsageModels.shortPosterModel(nv.name()), 28f, reg, 400f);
            drawTxt(c, tp, mName, PAD, ry + 30f, 28f, reg, fg2, Paint.Align.LEFT);
            p.setColor(trackC);
            rf.set(barX, ry + 8f, barX + barMaxW, ry + 34f);
            c.drawRoundRect(rf, 13f, 13f, p);
            p.setColor(i == 0 ? acc : subBarC);
            rf.set(barX, ry + 8f, barX + Math.max(26f, barMaxW * pct), ry + 34f);
            c.drawRoundRect(rf, 13f, 13f, p);
            String pctLbl = pct < 0.01f ? "<1%" : (Math.round(pct * 100f) + "%");
            drawTxt(c, tp, pctLbl, POSTER_WIDTH - PAD, ry + 32f, 28f, bold, fg, Paint.Align.RIGHT);
        }
    }

    private static String formatShortDay(int y, int m, int d) {
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(y, m, d);
        Locale loc = UsagePosterRenderer.appLocale();
        String fmt = "zh".equals(loc.getLanguage()) ? "M月d日" : "MMM d";
        return new SimpleDateFormat(fmt, loc).format(c.getTime());
    }

    private static String[] narrowWeekdaysMonFirst() {
        String[] out = new String[7];
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(2024, Calendar.JANUARY, 1);
        SimpleDateFormat f = new SimpleDateFormat("EEEEE", UsagePosterRenderer.appLocale());
        for (int i = 0; i < 7; i++) {
            out[i] = f.format(c.getTime());
            c.add(Calendar.DAY_OF_MONTH, 1);
        }
        return out;
    }

    static void drawTxt(
            Canvas c, Paint tp, String s, float x, float y, float px, Typeface tf, int col, Paint.Align align) {
        tp.setTypeface(tf);
        tp.setTextSize(px);
        tp.setColor(col);
        tp.setTextAlign(align);
        c.drawText(s, x, y, tp);
    }

    static String fitText(Paint tp, String s, float px, Typeface tf, float maxW) {
        if (s == null) {
            return "";
        }
        tp.setTypeface(tf);
        tp.setTextSize(px);
        String out = s;
        while (tp.measureText(out) > maxW && out.length() > 2) {
            out = out.substring(0, out.length() - 2) + "…";
        }
        return out;
    }
}
