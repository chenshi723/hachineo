package ha.chi.neo.ui.composer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerTextUtil;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 附件横向 66dp 预览卡条与 20 秒草稿/lost 找回状态管理（恢复链接渲染于 #hint-row）。
 */
final class ComposerAttachmentBar extends LinearLayout {
    interface Listener {
        void onAttachmentsChanged();
        void onRestoreRecovery(String text, List<ComposerModels.AttachmentItem> atts);
        void onPreviewAttachment(ComposerModels.AttachmentItem att);
        boolean onLoadThumbnail(String path, int reqPx, Consumer<Bitmap> onLoaded);
        void onRecoveryChanged(String label, boolean visible);
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> thumbCache = new LruCache<>(24);
    private final ExecutorService thumbExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "att-thumb");
        t.setDaemon(true);
        return t;
    });
    private NativeTheme theme;
    private NativeTheme lastTheme;

    private final HorizontalScrollView attachScroll;
    private final LinearLayout attachRow;

    private final List<ComposerModels.AttachmentItem> items = new ArrayList<>();
    private String recoveryLabelText = "";
    private String recoveryText = "";
    private List<ComposerModels.AttachmentItem> recoveryAtts = List.of();
    private final Runnable hideRecoveryTask = this::hideRecovery;

    ComposerAttachmentBar(Context ctx, NativeTheme theme, Listener listener) {
        super(ctx);
        this.ctx = ctx;
        this.theme = theme;
        this.listener = listener;
        setOrientation(VERTICAL);
        setClipChildren(false);
        setClipToPadding(false);

        attachScroll = new HorizontalScrollView(ctx);
        attachScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        attachScroll.setHorizontalScrollBarEnabled(false);
        attachScroll.setClipChildren(false);
        attachScroll.setClipToPadding(false);
        attachScroll.setVisibility(GONE);

        attachRow = new LinearLayout(ctx);
        attachRow.setOrientation(HORIZONTAL);
        attachRow.setGravity(Gravity.CENTER_VERTICAL);
        attachRow.setClipChildren(false);
        attachRow.setClipToPadding(false);
        attachRow.setPadding(theme.dp(1), theme.dp(2), theme.dp(6), theme.dp(2));
        attachScroll.addView(attachRow);

        LayoutParams aslp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aslp.bottomMargin = theme.dp(6);
        addView(attachScroll, aslp);

        applyTheme(theme);
    }

    List<ComposerModels.AttachmentItem> snapshot() {
        return List.copyOf(items);
    }

    boolean isEmpty() {
        return items.isEmpty();
    }

    void setItems(List<ComposerModels.AttachmentItem> next) {
        items.clear();
        if (next != null) items.addAll(next);
        rebuild();
    }

    boolean addItem(ComposerModels.AttachmentItem item) {
        if (item == null || item.path().isEmpty()) return false;
        for (ComposerModels.AttachmentItem existing : items) {
            if (existing.path().equals(item.path())) return false;
        }
        items.add(item);
        rebuild();
        return true;
    }

    void clearItems() {
        if (items.isEmpty()) return;
        items.clear();
        rebuild();
    }

    record RecoveryPayload(String label, String text, List<ComposerModels.AttachmentItem> attachments) {}

    static RecoveryPayload mergeRecovery(
        String curLabel, String curText, List<ComposerModels.AttachmentItem> curAtts,
        String nextLabel, String nextText, List<ComposerModels.AttachmentItem> nextAtts
    ) {
        String cText = curText == null ? "" : curText, nText = nextText == null ? "" : nextText;
        List<ComposerModels.AttachmentItem> cAtts = curAtts == null ? List.of() : curAtts;
        List<ComposerModels.AttachmentItem> nAtts = nextAtts == null ? List.of() : nextAtts;
        boolean hasCur = !cText.trim().isEmpty() || !cAtts.isEmpty();
        if (nText.trim().isEmpty() && nAtts.isEmpty()) {
            return new RecoveryPayload(curLabel == null ? "" : curLabel, cText, List.copyOf(cAtts));
        }
        String mergedText = (!hasCur || cText.trim().isEmpty()) ? nText
            : (nText.trim().isEmpty() ? cText : (cText.replaceAll("\\s+$", "") + "\n\n" + nText));
        List<ComposerModels.AttachmentItem> mergedAtts = new ArrayList<>(cAtts.size() + nAtts.size());
        HashSet<String> seen = new HashSet<>();
        for (ComposerModels.AttachmentItem a : cAtts) if (a != null && !a.path().isEmpty() && seen.add(a.path())) mergedAtts.add(a);
        for (ComposerModels.AttachmentItem a : nAtts) if (a != null && !a.path().isEmpty() && seen.add(a.path())) mergedAtts.add(a);
        String effLabel = (nextLabel != null && !nextLabel.isEmpty()) ? nextLabel : (curLabel == null ? "" : curLabel);
        return new RecoveryPayload(effLabel, mergedText, Collections.unmodifiableList(mergedAtts));
    }

    private boolean hasRecovery() {
        return !recoveryText.trim().isEmpty() || !recoveryAtts.isEmpty();
    }

    void offerRecovery(String label, String text, List<ComposerModels.AttachmentItem> atts) {
        String safeText = text == null ? "" : text;
        List<ComposerModels.AttachmentItem> safeAtts = atts == null ? List.of() : List.copyOf(atts);
        if (safeText.trim().isEmpty() && safeAtts.isEmpty()) return;
        String nextLbl = (label == null || label.isEmpty()) ? NativeTheme.t("↩ 恢复刚清空的草稿") : label;
        RecoveryPayload merged = mergeRecovery(recoveryLabelText, recoveryText, recoveryAtts, nextLbl, safeText, safeAtts);
        recoveryLabelText = merged.label();
        recoveryText = merged.text();
        recoveryAtts = merged.attachments();
        ui.removeCallbacks(hideRecoveryTask);
        ui.postDelayed(hideRecoveryTask, 20000L);
        if (listener != null) listener.onRecoveryChanged(recoveryLabelText, true);
    }

    void triggerRecovery() {
        if (!hasRecovery()) return;
        String t = recoveryText;
        List<ComposerModels.AttachmentItem> a = recoveryAtts;
        hideRecovery();
        if (listener != null) listener.onRestoreRecovery(t, a);
    }

    void hideRecovery() {
        ui.removeCallbacks(hideRecoveryTask);
        boolean wasVisible = hasRecovery();
        recoveryLabelText = "";
        recoveryText = "";
        recoveryAtts = List.of();
        if (wasVisible && listener != null) listener.onRecoveryChanged("", false);
    }

    void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null || nextTheme == lastTheme) return;
        this.theme = nextTheme;
        this.lastTheme = nextTheme;
        restyleAttachChildren();
    }

    void destroy() {
        ui.removeCallbacksAndMessages(null);
        thumbExec.shutdownNow();
        thumbCache.evictAll();
    }

    private void rebuild() {
        attachRow.removeAllViews();
        if (items.isEmpty()) {
            attachScroll.setVisibility(GONE);
            return;
        }
        attachScroll.setVisibility(VISIBLE);
        for (ComposerModels.AttachmentItem a : items) {
            attachRow.addView(buildItemCard(a), cardMargin());
        }
    }

    private FrameLayout buildItemCard(ComposerModels.AttachmentItem a) {
        FrameLayout wrapper = new FrameLayout(ctx);
        wrapper.setClipChildren(false);
        wrapper.setClipToPadding(false);

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(theme.dp(5), theme.dp(5), theme.dp(5), theme.dp(4));
        card.setClickable(true);
        card.setFocusable(true);
        card.setStateListAnimator(null);
        card.setOnClickListener(v -> {
            if (listener != null) listener.onPreviewAttachment(a);
        });
        GradientDrawable cardBg = new GradientDrawable();
        card.setBackground(cardBg);

        int boxPx = theme.dp(54);
        ImageView thumb = null;
        TextView extBadge = null;
        GradientDrawable extBg = null;
        if (a.isImage()) {
            thumb = new ImageView(ctx);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackgroundColor(theme.tokens.bg4);
            thumb.setClipToOutline(true);
            thumb.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    float rPx = theme.dpF(7f);
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), rPx);
                }
            });
            card.addView(thumb, new LayoutParams(boxPx, boxPx));
            loadThumbnail(thumb, a.path());
        } else {
            extBadge = new TextView(ctx);
            extBadge.setGravity(Gravity.CENTER);
            extBadge.setText(extractExt(a.name()));
            extBadge.setSingleLine(true);
            extBadge.setEllipsize(TextUtils.TruncateAt.END);
            extBadge.setIncludeFontPadding(false);
            extBadge.setPadding(theme.dp(3), theme.dp(7), theme.dp(3), theme.dp(5));
            extBadge.setCompoundDrawablePadding(theme.dp(2));
            extBg = new GradientDrawable();
            extBadge.setBackground(extBg);
            card.addView(extBadge, new LayoutParams(boxPx, boxPx));
        }

        TextView nameView = new TextView(ctx);
        String prefix = a.isBig() ? (NativeTheme.t("[大文件]") + " ") : "";
        nameView.setText(prefix + ComposerTextUtil.displayAttachmentName(a.path(), a.name()));
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(9.5f));
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        nameView.setIncludeFontPadding(false);
        nameView.setMaxWidth(theme.dp(56));
        LayoutParams nlp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = theme.dp(3);
        card.addView(nameView, nlp);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(theme.dp(66), ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = theme.dp(8);
        clp.setMarginEnd(theme.dp(8));
        wrapper.addView(card, clp);

        TextView closeBtn = new TextView(ctx);
        closeBtn.setText("×");
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f);
        closeBtn.setIncludeFontPadding(false);
        closeBtn.setContentDescription(NativeTheme.t("移除附件"));
        closeBtn.setClickable(true);
        closeBtn.setFocusable(true);
        closeBtn.setStateListAnimator(null);
        GradientDrawable closeBg = new GradientDrawable();
        int closePad = theme.dp(5);
        closeBtn.setBackground(new InsetDrawable(closeBg, closePad, closePad, closePad, closePad));
        closeBtn.setPadding(closePad, closePad, closePad, closePad);
        closeBtn.setOnClickListener(v -> {
            items.remove(a);
            rebuild();
            if (listener != null) listener.onAttachmentsChanged();
        });
        int xSz = theme.dp(28);
        FrameLayout.LayoutParams xlp = new FrameLayout.LayoutParams(xSz, xSz, Gravity.TOP | Gravity.END);
        wrapper.addView(closeBtn, xlp);

        CardTag tag = new CardTag(cardBg, thumb, extBg, extBadge, nameView, closeBg, closeBtn);
        wrapper.setTag(tag);
        styleCardTag(tag);
        return wrapper;
    }

    private void loadThumbnail(ImageView iv, String path) {
        if (path == null || path.isEmpty()) return;
        iv.setTag(path);
        Bitmap cached = thumbCache.get(path);
        if (cached != null && !cached.isRecycled()) {
            iv.setImageBitmap(cached);
            return;
        }
        final int targetPx = Math.max(120, theme.dp(54));
        if (listener != null && listener.onLoadThumbnail(path, targetPx, bmp -> {
            if (bmp == null || bmp.isRecycled()) return;
            thumbCache.put(path, bmp);
            Runnable apply = () -> {
                if (path.equals(iv.getTag()) && !bmp.isRecycled()) iv.setImageBitmap(bmp);
            };
            if (Looper.myLooper() == Looper.getMainLooper()) apply.run();
            else ui.post(apply);
        })) {
            return;
        }
        try {
            thumbExec.execute(() -> {
                Bitmap bmp = decodeThumb(path, targetPx);
                if (bmp != null) {
                    thumbCache.put(path, bmp);
                    ui.post(() -> {
                        if (path.equals(iv.getTag())) iv.setImageBitmap(bmp);
                    });
                }
            });
        } catch (Exception ignored) { /* 视图销毁后线程池关闭 */ }
    }

    private static Bitmap decodeThumb(String path, int targetPx) {
        try {
            File f = new File(path);
            if (!f.isFile()) return null;
            Bitmap dec28 = NativeHostBridge.decodeBitmapFile(f, targetPx);
            if (dec28 != null) return dec28;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, opts);
            if (opts.outWidth <= 0 || opts.outHeight <= 0
                || opts.outWidth > 16384 || opts.outHeight > 16384
                || (long) opts.outWidth * (long) opts.outHeight > 64_000_000L) {
                return null;
            }
            int maxDim = Math.max(opts.outWidth, opts.outHeight), sample = 1;
            while (maxDim / (sample * 2) >= targetPx) sample *= 2;
            BitmapFactory.Options dec = new BitmapFactory.Options();
            dec.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, dec);
        } catch (Throwable ignored) { /* 本地解码失败或 OOM 时保持占位 */ return null; }
    }

    private static String extractExt(String name) {
        if (name == null) return "FILE";
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < name.length()) {
            String ext = name.substring(dot + 1).trim().toUpperCase(Locale.ROOT);
            if (!ext.isEmpty()) return ext.length() > 5 ? ext.substring(0, 5) : ext;
        }
        return "FILE";
    }

    private void restyleAttachChildren() {
        int count = attachRow.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = attachRow.getChildAt(i);
            if (child.getTag() instanceof CardTag tag) styleCardTag(tag);
        }
    }

    private void styleCardTag(CardTag tag) {
        int strokeCol = theme.tokens.border;
        int strokeW = theme.borderPx(1f);
        tag.cardBg.setColor(theme.tokens.bg2);
        tag.cardBg.setCornerRadius(theme.dpF(10f));
        tag.cardBg.setStroke(strokeW, strokeCol);
        if (tag.thumb != null) {
            tag.thumb.setBackgroundColor(theme.tokens.bg4);
            tag.thumb.invalidateOutline();
        }

        if (tag.extBg != null && tag.extBadge != null) {
            tag.extBg.setColor(theme.tokens.bg4);
            tag.extBg.setCornerRadius(theme.dpF(7f));
            tag.extBadge.setTextColor(theme.fgSub);
            tag.extBadge.setTypeface(theme.monoTypeface, android.graphics.Typeface.BOLD);
            tag.extBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f);
            Drawable ic = ThemeIcons.get(ctx, "ic_file", theme.fgSub);
            if (ic != null) { int sz = theme.dp(17); ic.setBounds(0, 0, sz, sz); }
            tag.extBadge.setCompoundDrawables(null, ic, null, null);
        }

        tag.nameView.setTextColor(theme.fgMuted);
        tag.nameView.setTypeface(theme.uiTypeface);
        tag.nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(9.5f));

        tag.closeBg.setColor(theme.tokens.bg);
        tag.closeBg.setCornerRadius(theme.dpF(999f));
        tag.closeBg.setStroke(theme.borderPx(1f), strokeCol);
        tag.closeBtn.setTextColor(theme.fgSub);
        tag.closeBtn.setTypeface(theme.uiTypeface);
        tag.closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f);
    }

    private LayoutParams cardMargin() {
        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = theme.dp(2);
        return lp;
    }

    private record CardTag(
        GradientDrawable cardBg, ImageView thumb, GradientDrawable extBg, TextView extBadge,
        TextView nameView, GradientDrawable closeBg, TextView closeBtn
    ) {}
}
