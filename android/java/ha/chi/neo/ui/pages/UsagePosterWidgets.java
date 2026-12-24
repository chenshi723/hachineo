package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeTokens;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/** 月报头像徽章解码绘制与近 12 个月缩略柱条视图（零 onDraw 分配）。 */
final class UsagePosterWidgets {
    private static final int POSTER_WIDTH = UsagePosterRenderer.POSTER_WIDTH;
    private static final int PAD = 72;
    private static final int MAX_AVATAR_BYTES = 512 * 1024;
    private static final int MAX_AVATAR_PX = 256;

    private UsagePosterWidgets() {}

    static void drawProfileBadge(
            Canvas c,
            Paint p,
            Paint tp,
            UsagePosterRenderer.LocalProfile who,
            float y,
            int acc,
            int fg,
            int on,
            Typeface bold) {
        float r0 = 34f;
        float cx = POSTER_WIDTH - PAD - r0;
        float cy = y - 11f;
        Bitmap av = decodeLocalAvatar(who.avatarDataUri());
        try {
            c.save();
            Path clip = new Path();
            clip.addCircle(cx, cy, r0, Path.Direction.CW);
            if (av != null) {
                c.clipPath(clip);
                int s = Math.min(av.getWidth(), av.getHeight());
                int sx = (av.getWidth() - s) / 2;
                int sy = (av.getHeight() - s) / 2;
                c.drawBitmap(av, new Rect(sx, sy, sx + s, sy + s), new RectF(cx - r0, cy - r0, cx + r0, cy + r0), p);
            } else {
                p.setStyle(Paint.Style.FILL);
                p.setColor(acc);
                c.drawCircle(cx, cy, r0, p);
                String tr = who.name().trim();
                String ch = (tr.isEmpty() ? "C" : tr.substring(0, 1)).toUpperCase(Locale.ROOT);
                UsagePosterDrawHelper.drawTxt(c, tp, ch, cx, cy + 12f, 32f, bold, on, Paint.Align.CENTER);
            }
            c.restore();
        } finally {
            UsagePosterRenderer.recycleQuiet(av);
        }
        String fitted = UsagePosterDrawHelper.fitText(tp, who.name(), 30f, bold, 360f);
        UsagePosterDrawHelper.drawTxt(c, tp, fitted, cx - r0 - 18f, y, 30f, bold, fg, Paint.Align.RIGHT);
    }

    private static Bitmap decodeLocalAvatar(String dataUri) {
        if (dataUri == null || !dataUri.startsWith("data:image/")) {
            return null;
        }
        int idx = dataUri.indexOf(";base64,");
        if (idx < 0 || dataUri.length() > MAX_AVATAR_BYTES * 2) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(dataUri.substring(idx + 8));
            if (raw.length == 0 || raw.length > MAX_AVATAR_BYTES) {
                return null;
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
            if (o.outWidth <= 0
                    || o.outHeight <= 0
                    || o.outWidth > 8192
                    || o.outHeight > 8192
                    || (long) o.outWidth * o.outHeight > 16_000_000L) {
                return null;
            }
            int sample = 1;
            while ((o.outWidth / sample) > MAX_AVATAR_PX * 2 || (o.outHeight / sample) > MAX_AVATAR_PX * 2) {
                sample <<= 1;
            }
            BitmapFactory.Options dec = new BitmapFactory.Options();
            dec.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(raw, 0, raw.length, dec);
        } catch (Throwable ignored) {
            /* 非法或超大头像回退首字母徽章 */
            return null;
        }
    }

    /** 近 12 个月缩略柱条（零 onDraw 分配，点击切月）。 */
    static final class MonthStripView extends View {
        interface Picker {
            void onPick(int year, int month0);
        }

        private final Paint barP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint txtP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rf = new RectF();
        private final int[] years = new int[12];
        private final int[] months = new int[12];
        private final long[] counts = new long[12];
        private final String[] labels = new String[12];
        private final NativeTheme theme;
        private int count;
        private int selY;
        private int selM;
        private long maxN = 1L;
        private Picker picker;

        MonthStripView(Context ctx, NativeTheme t) {
            super(ctx);
            this.theme = t;
            barP.setStyle(Paint.Style.FILL);
            txtP.setTextAlign(Paint.Align.CENTER);
            txtP.setTextSize(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, t.uiSp(10f), getResources().getDisplayMetrics()));
        }

        void setOnPick(Picker p) {
            picker = p;
        }

        void setSelected(int y, int m) {
            selY = y;
            selM = m;
            invalidate();
        }

        void setData(List<UsageModels.MonthBar> bars, int y, int m) {
            selY = y;
            selM = m;
            count = bars == null ? 0 : Math.min(12, bars.size());
            maxN = 1L;
            for (int i = 0; i < count; i++) {
                UsageModels.MonthBar b = bars.get(i);
                years[i] = b.year();
                months[i] = b.month0();
                counts[i] = b.msgs();
                labels[i] = String.valueOf(b.month0() + 1);
                if (b.msgs() > maxN) {
                    maxN = b.msgs();
                }
            }
            invalidate();
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            setMeasuredDimension(resolveSize(getSuggestedMinimumWidth(), ws), resolveSize(theme.dp(68), hs));
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (count <= 0 || picker == null) {
                return false;
            }
            if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                float w = getWidth();
                if (w > 0f) {
                    int idx = Math.max(0, Math.min(count - 1, (int) (ev.getX() / (w / count))));
                    picker.onPick(years[idx], months[idx]);
                }
                performClick();
                return true;
            }
            return ev.getActionMasked() == MotionEvent.ACTION_DOWN;
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth();
            float h = getHeight();
            float d = theme.density;
            if (w <= 0f || h <= 0f || count <= 0) {
                return;
            }
            float slot = w / count;
            float bw = Math.max(4f * d, slot * 0.65f);
            float barBot = h - 16f * d;
            float maxH = Math.max(8f * d, barBot - 6f * d);
            float cr = theme.dpF(3f);
            int dimAcc = ThemeTokens.withAlpha(theme.accent, 0x59);
            for (int i = 0; i < count; i++) {
                boolean on = years[i] == selY && months[i] == selM;
                float frac = Math.max(counts[i] > 0L ? 0.08f : 0.03f, (float) counts[i] / maxN);
                float bh = maxH * frac;
                float bx = i * slot + (slot - bw) * 0.5f;
                barP.setColor(on ? theme.accent : dimAcc);
                rf.set(bx, barBot - bh, bx + bw, barBot);
                c.drawRoundRect(rf, cr, cr, barP);
                txtP.setTypeface(on ? theme.uiBoldTypeface : theme.uiTypeface);
                txtP.setColor(on ? theme.fg : theme.tokens.fg3Decor);
                c.drawText(labels[i], i * slot + slot * 0.5f, h - 3f * d, txtP);
            }
        }
    }
}
