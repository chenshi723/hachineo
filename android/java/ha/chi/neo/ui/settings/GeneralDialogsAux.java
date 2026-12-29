package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.Locale;
import java.util.function.Consumer;

/** {@link GeneralDialogsHelper} 的 HSV / RGB / Hex 自定义强调色取色器弹窗与自定义色盘画布。 */
final class GeneralDialogsAux {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int[] HUE_COLORS = {
        0xFFFF0000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF, 0xFFFF00FF, 0xFFFF0000
    };

    private interface SvListener {
        void onSv(float s, float v);
    }

    private GeneralDialogsAux() {}

    static FormControlsKit.GoldenDialog showAccentPicker(
        Context ctx,
        NativeTheme t,
        String initialHex,
        Consumer<String> onApply,
        Consumer<FormControlsKit.GoldenDialog> onDismiss
    ) {
        String init = SettingsGeneralModels.normalizeHex6(initialHex);
        float[] hsv = SettingsGeneralModels.hexToHsv(init.isEmpty() ? SettingsGeneralModels.DEFAULT_ACCENT_HEX : init);
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(ctx, t, NativeTheme.t("自定颜色"), 420);
        LinearLayout body = dlg.body();
        SvCanvasView svView = new SvCanvasView(ctx, t);
        HueBarView hueView = new HueBarView(ctx, t);
        View swatch = new View(ctx);
        GradientDrawable swBg = new GradientDrawable();
        GradientDrawable hexBg = new GradientDrawable();
        float cr = t.dpF(8f);
        swBg.setCornerRadius(cr);
        swBg.setStroke(t.borderPx(1f), t.border);
        swatch.setBackground(swBg);
        hexBg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        hexBg.setCornerRadius(cr);
        hexBg.setStroke(t.borderPx(1f), t.border);

        EditText hexEdit = new EditText(ctx);
        hexEdit.setIncludeFontPadding(false);
        hexEdit.setSingleLine(true);
        hexEdit.setTypeface(t.monoTypeface);
        hexEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(14.5f));
        hexEdit.setTextColor(t.fg);
        hexEdit.setHint(SettingsGeneralModels.DEFAULT_ACCENT_HEX);
        hexEdit.setHintTextColor(t.tokens.fg3Decor);
        hexEdit.setFilters(new InputFilter[] { new InputFilter.LengthFilter(7) });
        hexEdit.setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8));
        hexEdit.setBackground(hexBg);
        FormControlsKit.applyAccentCursor(hexEdit, t);

        TextView rgbTv = GeneralDialogsHelper.tv(ctx, t, 12f, false, t.fgMuted);
        rgbTv.setTypeface(t.monoTypeface);
        final boolean[] syncing = { false };
        final Runnable sync = () -> {
            int argb = SettingsGeneralModels.hsvToRgb(hsv[0], hsv[1], hsv[2]);
            swBg.setColor(argb);
            rgbTv.setText(String.format(Locale.ROOT, "RGB(%d, %d, %d)", (argb >> 16) & 0xFF, (argb >> 8) & 0xFF, argb & 0xFF));
            if (!syncing[0]) {
                syncing[0] = true;
                String hx = SettingsGeneralModels.rgbToHex(argb);
                hexEdit.setText(hx);
                hexEdit.setSelection(hx.length());
                syncing[0] = false;
            }
        };
        svView.setHsv(hsv[0], hsv[1], hsv[2]);
        hueView.setHue(hsv[0]);
        svView.onChange = (s, v) -> { hsv[1] = s; hsv[2] = v; sync.run(); };
        hueView.onChange = h -> { hsv[0] = h; svView.setHue(h); sync.run(); };
        hexEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override
            public void afterTextChanged(Editable s) {
                if (syncing[0]) return;
                String norm = SettingsGeneralModels.normalizeHex6(s == null ? "" : s.toString());
                if (norm.isEmpty()) return;
                float[] p = SettingsGeneralModels.hexToHsv(norm);
                hsv[0] = p[0];
                hsv[1] = p[1];
                hsv[2] = p[2];
                svView.setHsv(hsv[0], hsv[1], hsv[2]);
                hueView.setHue(hsv[0]);
                syncing[0] = true;
                sync.run();
                syncing[0] = false;
            }
        });
        body.addView(svView, new LinearLayout.LayoutParams(MP, t.dp(176)));
        body.addView(hueView, GeneralDialogsHelper.llp(MP, t.dp(28), 0, t.dp(12), 0, 0));

        LinearLayout hexRow = new LinearLayout(ctx);
        hexRow.setOrientation(LinearLayout.HORIZONTAL);
        hexRow.setGravity(Gravity.CENTER_VERTICAL);
        hexRow.addView(swatch, GeneralDialogsHelper.llp(t.dp(36), t.dp(36), 0, 0, t.dp(10), 0));
        hexRow.addView(hexEdit, new LinearLayout.LayoutParams(0, WC, 1f));
        body.addView(hexRow, GeneralDialogsHelper.llp(MP, WC, 0, t.dp(14), 0, 0));
        body.addView(rgbTv, GeneralDialogsHelper.llp(MP, WC, 0, t.dp(6), 0, 0));
        sync.run();

        dlg.addFooterButton(UiCopy.cancel(), "ghost", () -> GeneralDialogsHelper.safeDismiss(dlg));
        dlg.addFooterButton(UiCopy.confirm(), "primary", () -> {
            String typed = SettingsGeneralModels.normalizeHex6(hexEdit.getText() == null ? "" : hexEdit.getText().toString());
            GeneralDialogsHelper.safeDismiss(dlg);
            if (onApply != null) {
                onApply.accept(typed.isEmpty() ? SettingsGeneralModels.hsvToHex(hsv[0], hsv[1], hsv[2]) : typed);
            }
        });
        dlg.setOnDismiss(onDismiss == null ? null : () -> onDismiss.accept(dlg));
        return GeneralDialogsHelper.safeShow(dlg);
    }

    private static final class SvCanvasView extends View {
        private final Paint satP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint valP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringOut = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringIn = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final float strokeW, ringR;
        private float hue, sat = 1f, val = 1f;
        private int lastW, lastH;
        SvListener onChange;

        SvCanvasView(Context ctx, NativeTheme t) {
            super(ctx);
            strokeW = t.borderPx(1f);
            ringR = t.dpF(7f);
            borderP.setStyle(Paint.Style.STROKE);
            borderP.setStrokeWidth(strokeW);
            borderP.setColor(t.border);
            ringOut.setStyle(Paint.Style.STROKE);
            ringOut.setStrokeWidth(t.dpF(2.5f));
            ringOut.setColor(ha.chi.neo.ui.theme.UiColorTokens.PICKER_RING_OUTER);
            ringIn.setStyle(Paint.Style.STROKE);
            ringIn.setStrokeWidth(t.dpF(1.5f));
            ringIn.setColor(ha.chi.neo.ui.theme.UiColorTokens.PICKER_RING_INNER);
        }

        void setHsv(float h, float s, float v) {
            hue = h; sat = clamp01(s); val = clamp01(v);
            rebuildSatShader();
            invalidate();
        }

        void setHue(float h) {
            hue = h;
            rebuildSatShader();
            invalidate();
        }

        private void rebuildSatShader() {
            if (lastW > 0 && lastH > 0) {
                int hueRgb = SettingsGeneralModels.hsvToRgb(hue, 1f, 1f);
                satP.setShader(new LinearGradient(rect.left, 0f, rect.right, 0f, Color.WHITE, hueRgb, Shader.TileMode.CLAMP));
            }
        }

        private void rebuildValShader() {
            if (lastW > 0 && lastH > 0) {
                valP.setShader(new LinearGradient(0f, rect.top, 0f, rect.bottom, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP));
            }
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            lastW = w; lastH = h;
            float hf = strokeW * 0.5f;
            rect.set(hf, hf, Math.max(hf, w - hf), Math.max(hf, h - hf));
            rebuildSatShader();
            rebuildValShader();
        }

        @Override
        protected void onDraw(Canvas c) {
            if (rect.width() <= 0f || rect.height() <= 0f) return;
            c.drawRect(rect, satP);
            c.drawRect(rect, valP);
            c.drawRect(rect, borderP);
            float cx = rect.left + sat * rect.width();
            float cy = rect.top + (1f - val) * rect.height();
            c.drawCircle(cx, cy, ringR, ringOut);
            c.drawCircle(cx, cy, ringR - 1f, ringIn);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) disallowParent(this, true);
            else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) disallowParent(this, false);
            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_MOVE || act == MotionEvent.ACTION_UP) {
                sat = clamp01((ev.getX() - rect.left) / Math.max(1f, rect.width()));
                val = clamp01(1f - (ev.getY() - rect.top) / Math.max(1f, rect.height()));
                invalidate();
                if (onChange != null) onChange.onSv(sat, val);
                return true;
            }
            return super.onTouchEvent(ev);
        }
    }

    private static final class HueBarView extends View {
        private final Paint barP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final float strokeW, thumbHalf;
        private float hue;
        Consumer<Float> onChange;

        HueBarView(Context ctx, NativeTheme t) {
            super(ctx);
            strokeW = t.borderPx(1f);
            thumbHalf = t.dpF(3.5f);
            borderP.setStyle(Paint.Style.STROKE);
            borderP.setStrokeWidth(strokeW);
            borderP.setColor(t.border);
            thumbP.setStyle(Paint.Style.STROKE);
            thumbP.setStrokeWidth(t.dpF(2.5f));
            thumbP.setColor(ha.chi.neo.ui.theme.UiColorTokens.PICKER_THUMB);
        }

        void setHue(float h) {
            hue = ((h % 360f) + 360f) % 360f;
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            float hf = strokeW * 0.5f;
            rect.set(hf, hf, Math.max(hf, w - hf), Math.max(hf, h - hf));
            if (rect.width() > 0f) {
                barP.setShader(new LinearGradient(rect.left, 0f, rect.right, 0f, HUE_COLORS, null, Shader.TileMode.CLAMP));
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            if (rect.width() <= 0f || rect.height() <= 0f) return;
            c.drawRect(rect, barP);
            c.drawRect(rect, borderP);
            float tx = rect.left + (hue / 360f) * rect.width();
            c.drawRect(tx - thumbHalf, rect.top, tx + thumbHalf, rect.bottom, thumbP);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) disallowParent(this, true);
            else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) disallowParent(this, false);
            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_MOVE || act == MotionEvent.ACTION_UP) {
                hue = clamp01((ev.getX() - rect.left) / Math.max(1f, rect.width())) * 359.9f;
                invalidate();
                if (onChange != null) onChange.accept(hue);
                return true;
            }
            return super.onTouchEvent(ev);
        }
    }

    static float clamp01(float v) { return Math.max(0f, Math.min(1f, v)); }

    static void disallowParent(View v, boolean d) {
        ViewParent p = v.getParent();
        if (p != null) p.requestDisallowInterceptTouchEvent(d);
    }
}
