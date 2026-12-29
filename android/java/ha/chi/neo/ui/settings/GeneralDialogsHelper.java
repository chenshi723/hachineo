package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UserFontCacheHelper;
import ha.chi.neo.ui.theme.UserFontStore;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 「设置 → 通用」子弹窗与视图辅助（HSV/RGB/Hex 取色器、字体选择与导入管理、160×160 JPEG 方形头像裁剪器、消息按钮与字体清单渲染）。 */
public final class GeneralDialogsHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    public static final SettingsCoreClient.FontCacheSink FONT_CACHE_SINK = new SettingsCoreClient.FontCacheSink() {
        @Override
        public boolean onFontUploaded(Context ctx, String id, byte[] rawBytes) {
            return UserFontCacheHelper.cacheUploadedFontBytes(ctx, id, rawBytes);
        }

        @Override
        public void onFontDeleted(Context ctx, String id) {
            UserFontStore.deleteCached(ctx, id);
        }
    };

    public record ChoiceItem(String value, String label, String sub) {}

    public interface FontPickerCallback {
        void onSelect(String prefValue);
        void onRequestImport(String slotKey);
        void onRequestDelete(SettingsDeviceModels.UserFontItem item);
    }

    private GeneralDialogsHelper() {}

    public static boolean shouldUseCompactChoiceDialog(int itemCount) {
        return itemCount <= 5;
    }

    static FormControlsKit.GoldenDialog showChoiceDialog(
        Context ctx,
        NativeTheme t,
        String title,
        List<ChoiceItem> items,
        String selected,
        Consumer<String> onPick,
        Consumer<FormControlsKit.GoldenDialog> onDismiss
    ) {
        int count = items == null ? 0 : items.size();
        FormControlsKit.GoldenDialog dlg = shouldUseCompactChoiceDialog(count)
            ? FormControlsKit.GoldenDialog.compact(ctx, t, title, 400)
            : new FormControlsKit.GoldenDialog(ctx, t, title, 400);
        LinearLayout body = dlg.body();
        for (int i = 0; i < items.size(); i++) {
            ChoiceItem it = items.get(i);
            if (i > 0) body.addView(div(ctx, t));
            Runnable pick = () -> {
                safeDismiss(dlg);
                if (onPick != null) onPick.accept(it.value());
            };
            body.addView(optionRow(ctx, t, it.label(), it.sub(), it.value().equals(selected), pick), new LinearLayout.LayoutParams(MP, WC));
        }
        dlg.addFooterButton(UiCopy.close(), "ghost", () -> safeDismiss(dlg));
        dlg.setOnDismiss(onDismiss == null ? null : () -> onDismiss.accept(dlg));
        return safeShow(dlg);
    }

    static FormControlsKit.GoldenDialog showConfirmDialog(
        Context ctx,
        NativeTheme t,
        String title,
        String msg,
        String okLabel,
        boolean danger,
        Runnable onOk,
        Consumer<FormControlsKit.GoldenDialog> onDismiss
    ) {
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(ctx, t, title, 400);
        TextView msgTv = tv(ctx, t, 14f, false, t.fgSub);
        msgTv.setText(msg);
        msgTv.setLineSpacing(t.dpF(3f), 1f);
        dlg.body().addView(msgTv, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(UiCopy.cancel(), "ghost", () -> safeDismiss(dlg));
        dlg.addFooterButton(okLabel, danger ? "danger" : "primary", () -> {
            safeDismiss(dlg);
            if (onOk != null) onOk.run();
        });
        dlg.setOnDismiss(onDismiss == null ? null : () -> onDismiss.accept(dlg));
        return safeShow(dlg);
    }

    // ── 1. HSV / RGB / Hex 自定义强调色取色器（委托 GeneralDialogsAux） ─────────
    static FormControlsKit.GoldenDialog showAccentPicker(
        Context ctx,
        NativeTheme t,
        String initialHex,
        Consumer<String> onApply,
        Consumer<FormControlsKit.GoldenDialog> onDismiss
    ) {
        return GeneralDialogsAux.showAccentPicker(ctx, t, initialHex, onApply, onDismiss);
    }

    // ── 2. 字体选择与导入管理弹窗 ─────────────────────────────────────────────
    static FormControlsKit.GoldenDialog showFontPicker(
        Context ctx,
        NativeTheme t,
        String slotKey,
        String currentPref,
        List<SettingsDeviceModels.UserFontItem> userFonts,
        FontPickerCallback cb,
        Consumer<FormControlsKit.GoldenDialog> onDismiss
    ) {
        boolean isUi = "uifont".equals(slotKey);
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(ctx, t, NativeTheme.t(isUi ? "界面字体" : "回复字体"), 420);
        LinearLayout body = dlg.body();
        List<SettingsGeneralModels.ChoiceOption> builtins = isUi ? SettingsGeneralModels.UI_FONT_OPTIONS : SettingsGeneralModels.READ_FONT_OPTIONS;
        for (int i = 0; i < builtins.size(); i++) {
            SettingsGeneralModels.ChoiceOption o = builtins.get(i);
            if (i > 0) body.addView(div(ctx, t));
            Runnable pick = () -> {
                safeDismiss(dlg);
                if (cb != null) cb.onSelect(o.value());
            };
            body.addView(optionRow(ctx, t, NativeTheme.t(o.label()), "", o.value().equals(currentPref), pick), new LinearLayout.LayoutParams(MP, WC));
        }
        View sep = div(ctx, t);
        ((LinearLayout.LayoutParams) sep.getLayoutParams()).setMargins(0, t.dp(8), 0, t.dp(8));
        body.addView(sep);
        TextView head = tv(ctx, t, 12.5f, true, t.fgMuted);
        head.setText(NativeTheme.t("导入的字体"));
        body.addView(head, new LinearLayout.LayoutParams(MP, WC));
        if (userFonts == null || userFonts.isEmpty()) {
            TextView empty = tv(ctx, t, 13f, false, t.fgMuted);
            empty.setText(NativeTheme.t("支持 ttf / otf / woff / woff2（≤ 40 MB，最多 10 个），导入后在上方「自选…」启用"));
            empty.setPadding(0, t.dp(8), 0, t.dp(4));
            body.addView(empty, new LinearLayout.LayoutParams(MP, WC));
        } else {
            for (int i = 0; i < userFonts.size(); i++) {
                SettingsDeviceModels.UserFontItem f = userFonts.get(i);
                if (i > 0) body.addView(div(ctx, t));
                String pref = "u:" + f.id();
                String meta = (f.fmt().isEmpty() ? "font" : f.fmt()) + " · " + formatFileSize(f.sizeBytes());
                LinearLayout row = optionRow(ctx, t, f.name(), meta, pref.equals(currentPref), () -> {
                    safeDismiss(dlg);
                    if (cb != null) cb.onSelect(pref);
                });
                ImageView delBtn = iconBtn(ctx, "ic_trash", t.errColor, UiCopy.delete(), t.dp(8), () -> {
                    safeDismiss(dlg);
                    if (cb != null) cb.onRequestDelete(f);
                });
                row.addView(delBtn, new LinearLayout.LayoutParams(t.dp(34), t.dp(34)));
                body.addView(row, new LinearLayout.LayoutParams(MP, WC));
            }
        }
        dlg.addFooterButton(NativeTheme.t("导入字体…"), "ghost", () -> {
            safeDismiss(dlg);
            if (cb != null) cb.onRequestImport(slotKey);
        });
        dlg.addFooterButton(UiCopy.close(), "primary", () -> safeDismiss(dlg));
        dlg.setOnDismiss(onDismiss == null ? null : () -> onDismiss.accept(dlg));
        return safeShow(dlg);
    }

    // ── 3. 160×160 JPEG 方形头像安全解码与交互裁剪器（委托 GeneralAvatarCropHelper）
    static Bitmap decodeAvatarDataUrl(String dataUrl) {
        return GeneralAvatarCropHelper.decodeAvatarDataUrl(dataUrl);
    }

    static Bitmap decodeAvatarBitmapSafely(Context ctx, Uri uri) {
        return GeneralAvatarCropHelper.decodeAvatarBitmapSafely(ctx, uri);
    }

    static FormControlsKit.GoldenDialog showAvatarCropper(
        Context ctx,
        NativeTheme t,
        Bitmap sourceBitmap,
        Consumer<String> onCroppedDataUrl,
        Consumer<FormControlsKit.GoldenDialog> onDismiss
    ) {
        return GeneralAvatarCropHelper.showAvatarCropper(ctx, t, sourceBitmap, onCroppedDataUrl, onDismiss);
    }

    // ── Shared Section Renderers & Package Helpers ───────────────────────────
    static void renderMsgActsBox(LinearLayout box, NativeTheme t, SettingsGeneralModels.MsgActsConfig cfg, BiConsumer<Boolean, String> onToggle) {
        box.removeAllViews();
        Context ctx = box.getContext();
        addMsgActsGroup(ctx, box, t, cfg, true, NativeTheme.t("你的消息"), SettingsGeneralModels.MSG_ACTS_USER, onToggle);
        String botTitle = NativeTheme.isCodex() ? NativeTheme.t("Codex 的回复") : NativeTheme.t("Antigravity 的回复");
        addMsgActsGroup(ctx, box, t, cfg, false, botTitle, SettingsGeneralModels.MSG_ACTS_BOT, onToggle);
    }

    private static void addMsgActsGroup(
        Context ctx,
        LinearLayout box,
        NativeTheme t,
        SettingsGeneralModels.MsgActsConfig cfg,
        boolean isUser,
        String title,
        List<String> acts,
        BiConsumer<Boolean, String> onToggle
    ) {
        TextView who = tv(ctx, t, 12.5f, false, t.fgMuted);
        who.setText(title);
        box.addView(who, llp(MP, WC, 0, isUser ? 0 : t.dp(8), 0, t.dp(6)));
        WrapRow wrap = new WrapRow(ctx, t.dp(6), t.dp(6));
        SkinRules r = t.tokens.rules;
        float cr = t.dpF(SkinPageMetrics.chipCornerDp(r));
        for (String act : acts) {
            boolean shown = !cfg.isHidden(isUser, act);
            LinearLayout chip = new LinearLayout(ctx);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(t.dp(8), t.dp(5), t.dp(10), t.dp(5));
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setStateListAnimator(null);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(cr);
            bg.setColor(shown ? SkinPageMetrics.panelBgColor(t.tokens, t.dark) : Color.TRANSPARENT);
            bg.setStroke(t.borderPx(1f), shown ? t.border : t.tokens.borderSubtle);
            chip.setBackground(bg);

            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            String ic = switch (act) {
                case "copy" -> "ic_copy";
                case "resend" -> "ic_resend";
                case "mark" -> "ic_bookmark";
                case "del" -> "ic_trash";
                case "share" -> "ic_share";
                default -> "ic_check";
            };
            String lb = switch (act) {
                case "copy" -> "复制";
                case "resend" -> "重发";
                case "mark" -> "书签";
                case "del" -> "删除";
                case "share" -> "转发";
                default -> act;
            };
            ThemeIcons.applyTo(iv, ic, shown ? t.fgSub : t.fgMuted);
            chip.addView(iv, llp(t.dp(15), t.dp(15), 0, 0, t.dp(5), 0));

            TextView lbl = tv(ctx, t, 12.5f, false, shown ? t.fg : t.fgMuted);
            lbl.setText(NativeTheme.t(lb));
            int flags = lbl.getPaintFlags();
            lbl.setPaintFlags(shown ? (flags & ~Paint.STRIKE_THRU_TEXT_FLAG) : (flags | Paint.STRIKE_THRU_TEXT_FLAG));
            chip.addView(lbl, new LinearLayout.LayoutParams(WC, WC));
            chip.setOnClickListener(v -> onToggle.accept(isUser, act));
            wrap.addView(chip, new ViewGroup.LayoutParams(WC, WC));
        }
        box.addView(wrap, new LinearLayout.LayoutParams(MP, WC));
    }

    static void renderImportedFontsBox(LinearLayout box, NativeTheme t, List<SettingsDeviceModels.UserFontItem> fonts, Consumer<SettingsDeviceModels.UserFontItem> onDel) {
        box.removeAllViews();
        if (fonts == null || fonts.isEmpty()) { box.setVisibility(View.GONE); return; }
        box.setVisibility(View.VISIBLE);
        Context ctx = box.getContext();
        for (int i = 0; i < fonts.size(); i++) {
            SettingsDeviceModels.UserFontItem f = fonts.get(i);
            if (i > 0) box.addView(div(ctx, t));
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, t.dp(6), 0, t.dp(6));
            TextView nm = tv(ctx, t, 14f, false, t.fg);
            nm.setText(f.name());
            nm.setSingleLine(true);
            nm.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(nm, new LinearLayout.LayoutParams(0, WC, 1f));
            TextView meta = tv(ctx, t, 12f, false, t.fgMuted);
            meta.setText((f.fmt().isEmpty() ? "font" : f.fmt()) + " · " + formatFileSize(f.sizeBytes()));
            row.addView(meta, llp(WC, WC, t.dp(8), 0, 0, 0));
            ImageView del = iconBtn(ctx, "ic_trash", t.errColor, UiCopy.delete(), t.dp(7), () -> onDel.accept(f));
            row.addView(del, llp(t.dp(32), t.dp(32), t.dp(4), 0, 0, 0));
            box.addView(row, new LinearLayout.LayoutParams(MP, WC));
        }
    }

    static String formatFileSize(long b) {
        if (b >= 1048576L) return String.format(Locale.US, "%.1f MB", b / 1048576.0);
        if (b >= 1024L) return String.format(Locale.US, "%.0f KB", b / 1024.0);
        return b + " B";
    }

    static TextView tv(Context ctx, NativeTheme t, float sp, boolean bold, int col) {
        TextView v = new TextView(ctx);
        v.setIncludeFontPadding(false);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        v.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        v.setTextColor(col);
        return v;
    }

    static View div(Context ctx, NativeTheme t) {
        View d = new View(ctx);
        d.setBackgroundColor(t.divider);
        d.setLayoutParams(new LinearLayout.LayoutParams(MP, t.borderPx(1f)));
        return d;
    }

    static LinearLayout.LayoutParams llp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms); lp.topMargin = mt; lp.setMarginEnd(me); lp.bottomMargin = mb;
        return lp;
    }

    static ImageView iconBtn(Context ctx, String icon, int tint, String desc, int pad, Runnable cb) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setContentDescription(desc);
        iv.setClickable(true); iv.setFocusable(true); iv.setStateListAnimator(null);
        if (pad > 0) iv.setPadding(pad, pad, pad, pad);
        ThemeIcons.applyTo(iv, icon, tint);
        iv.setOnClickListener(v -> cb.run());
        return iv;
    }

    static FormControlsKit.GoldenDialog safeShow(FormControlsKit.GoldenDialog dlg) {
        try { dlg.show(); return dlg; }
        catch (RuntimeException ignored) { /* 窗口无效或销毁阶段忽略展示异常 */ return null; }
    }

    static void safeDismiss(FormControlsKit.GoldenDialog dlg) {
        if (dlg != null) {
            try { if (dlg.isShowing()) dlg.dismiss(); }
            catch (IllegalArgumentException ignored) { /* 窗口分离阶段忽略 */ }
        }
    }

    private static LinearLayout optionRow(Context ctx, NativeTheme t, String label, String sub, boolean active, Runnable cb) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(t.dp(4), t.dp(10), t.dp(4), t.dp(10));
        row.setClickable(true); row.setFocusable(true); row.setStateListAnimator(null);
        row.setOnClickListener(v -> cb.run());
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView ttl = tv(ctx, t, 14.5f, active, active ? t.accent : t.fg);
        ttl.setText(label); ttl.setSingleLine(true); ttl.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(ttl, new LinearLayout.LayoutParams(MP, WC));
        if (sub != null && !sub.isEmpty()) {
            TextView st = tv(ctx, t, 12f, false, t.fgMuted);
            st.setText(sub); st.setSingleLine(true); st.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(st, new LinearLayout.LayoutParams(MP, WC));
        }
        row.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));
        ImageView chk = new ImageView(ctx);
        chk.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        if (active) ThemeIcons.applyTo(chk, "ic_check", t.accent);
        chk.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
        row.addView(chk, llp(t.dp(18), t.dp(18), t.dp(8), 0, 0, 0));
        return row;
    }

    static final class WrapRow extends ViewGroup {
        private final int hGap, vGap;
        WrapRow(Context ctx, int hGap, int vGap) { super(ctx); this.hGap = hGap; this.vGap = vGap; }

        @Override
        protected void onMeasure(int ws, int hs) {
            int maxW = MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED ? Integer.MAX_VALUE : MeasureSpec.getSize(ws);
            int x = 0, y = 0, lh = 0, usedW = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (c.getVisibility() == GONE) continue;
                measureChild(c, ws, hs);
                int cw = c.getMeasuredWidth(), ch = c.getMeasuredHeight();
                if (x > 0 && x + cw > maxW) { y += lh + vGap; x = 0; lh = 0; }
                x += cw; usedW = Math.max(usedW, x); x += hGap; lh = Math.max(lh, ch);
            }
            setMeasuredDimension(resolveSize(usedW, ws), resolveSize(y + lh, hs));
        }

        @Override
        protected void onLayout(boolean chg, int l, int t, int r, int b) {
            int w = r - l, x = 0, y = 0, lh = 0;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (c.getVisibility() == GONE) continue;
                int cw = c.getMeasuredWidth(), ch = c.getMeasuredHeight();
                if (x > 0 && x + cw > w) { y += lh + vGap; x = 0; lh = 0; }
                int cl = rtl ? (w - x - cw) : x;
                c.layout(cl, y, cl + cw, y + ch);
                x += cw + hGap; lh = Math.max(lh, ch);
            }
        }
    }
}
