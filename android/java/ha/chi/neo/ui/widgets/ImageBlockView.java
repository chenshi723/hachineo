package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiToast;

/**
 * 144Hz 锁宽高比图片块控件（防图片加载把文字顶跳）：
 * - 网关已窥探本地图片宽高时，首帧 onMeasure 即锁死准确高度；
 * - 行内大图使用 10dp 圆角 + 1dp border 描边 + #000 底色 + 460dp 高上限；
 * - 缺图展示为可点击虚线等宽胶囊，点击提示本机读不到路径。
 */
public final class ImageBlockView extends FrameLayout {
    private static final int INLINE_BG = 0xFF000000;

    private final ImageView imageView;
    private final LinearLayout statusBox;
    private final ImageView statusIcon;
    private final TextView statusLabel;
    private final GradientDrawable cardBg = new GradientDrawable();

    private NativeTheme theme;
    private NativeTheme boundTheme;
    private NativeTheme lastChromeTheme;
    private boolean lastChromeMissing;
    private boolean lastChromeLoaded;
    private boolean lastChromeThumb;
    private int aspectW;
    private int aspectH;
    private boolean missingMode;
    private boolean blockedExtMode;
    private boolean hasLoadedBitmap;
    private String missingToastText = "";
    private String boundSourceKey = "";
    private long bindGen;
    private Bitmap boundBitmap;
    private String lastStatusText = "";
    private String lastStatusIcon = "";
    private int lastStatusIconTint;
    private boolean suppressChildRelayout;
    private boolean userThumbMode;
    private boolean compactUserImages;

    public boolean isBlockedExternalMode() {
        return blockedExtMode;
    }

    public static int userThumbSizeDp(boolean compact) {
        return compact ? 68 : 89;
    }

    public ImageBlockView(Context ctx, NativeTheme theme) {
        super(ctx);
        this.theme = theme;
        LayoutParams lp = new LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(theme.dp(13), theme.dp(8), theme.dp(13), theme.dp(8));
        setLayoutParams(lp);
        setClipToOutline(true);

        imageView = new ImageView(ctx);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        imageView.setAdjustViewBounds(false);
        addView(imageView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        statusBox = new LinearLayout(ctx);
        statusBox.setOrientation(LinearLayout.VERTICAL);
        statusBox.setGravity(Gravity.CENTER);
        statusBox.setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(12));

        statusIcon = new ImageView(ctx);
        statusIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(theme.dp(24), theme.dp(24));
        icLp.bottomMargin = theme.dp(6);
        statusBox.addView(statusIcon, icLp);

        statusLabel = new TextView(ctx);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        statusLabel.setIncludeFontPadding(false);
        statusLabel.setGravity(Gravity.CENTER);
        statusLabel.setMaxLines(2);
        statusLabel.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        statusBox.addView(statusLabel, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(statusBox, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        setBackground(cardBg);
        applyTheme(theme);
    }

    public void applyTheme(NativeTheme t) {
        if (t == null) return;
        boolean changed = boundTheme != t;
        boundTheme = t;
        this.theme = t;
        applyCardChrome(t);
        if (changed) {
            applyStatusTextStyle(t);
            if (!lastStatusIcon.isEmpty()) {
                int tint = "ic_warn".equals(lastStatusIcon) ? t.warnColor : t.fgMuted;
                lastStatusIconTint = tint;
                ThemeIcons.applyTo(statusIcon, lastStatusIcon, tint);
            }
        }
    }

    private void applyCardChrome(NativeTheme t) {
        if (lastChromeTheme == t && lastChromeMissing == missingMode
                && lastChromeLoaded == hasLoadedBitmap && lastChromeThumb == userThumbMode) {
            return;
        }
        boolean onlyLoadedChanged = lastChromeTheme == t && lastChromeMissing == missingMode
            && lastChromeThumb == userThumbMode && lastChromeLoaded != hasLoadedBitmap;
        lastChromeTheme = t;
        lastChromeMissing = missingMode;
        lastChromeLoaded = hasLoadedBitmap;
        lastChromeThumb = userThumbMode;
        if (onlyLoadedChanged && !missingMode && !userThumbMode) {
            cardBg.setColor(hasLoadedBitmap ? INLINE_BG : t.tokens.bg3);
            return;
        }
        if (missingMode && !userThumbMode) {
            int strokePx = t.borderPx(1f);
            cardBg.setColor(0);
            cardBg.setCornerRadius(t.dpF(6f));
            cardBg.setStroke(strokePx, t.tokens.border, t.dpF(3f), t.dpF(3f));
            setPaddingIfChanged(this, strokePx, strokePx, strokePx, strokePx);
            setPaddingIfChanged(statusBox, t.dp(7), t.dp(3), t.dp(7), t.dp(3));
            applyStatusTextStyle(t);
            return;
        }
        float cornerDp = userThumbMode ? 13f : 10f;
        int strokePx = t.borderPx(1f);
        int strokeCol = t.tokens.border;
        int fill = (!userThumbMode && hasLoadedBitmap) ? INLINE_BG : t.tokens.bg3;
        cardBg.setColor(fill);
        cardBg.setCornerRadius(t.dpF(cornerDp));
        cardBg.setStroke(strokePx, strokeCol);
        setPaddingIfChanged(this, strokePx, strokePx, strokePx, strokePx);
        setPaddingIfChanged(statusBox, t.dp(16), t.dp(12), t.dp(16), t.dp(12));
        applyStatusTextStyle(t);
    }

    private static void setPaddingIfChanged(View v, int l, int t, int r, int b) {
        if (v.getPaddingLeft() != l || v.getPaddingTop() != t
                || v.getPaddingRight() != r || v.getPaddingBottom() != b) {
            v.setPadding(l, t, r, b);
        }
    }

    private void applyStatusTextStyle(NativeTheme t) {
        if (missingMode && !userThumbMode) {
            statusLabel.setTextColor(t.fgMuted);
            statusLabel.setTypeface(t.monoTypeface);
            statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(11.5f));
        } else {
            statusLabel.setTextColor(t.fgSub);
            statusLabel.setTypeface(t.uiTypeface);
            statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12.5f));
        }
        statusLabel.setIncludeFontPadding(false);
    }

    public void setUserThumbOptions(boolean userThumb, boolean compact) {
        if (this.userThumbMode == userThumb && this.compactUserImages == compact) return;
        this.userThumbMode = userThumb;
        this.compactUserImages = compact;
        imageView.setScaleType(userThumb ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        ViewGroup.LayoutParams lp = getLayoutParams();
        if (lp instanceof FrameLayout.LayoutParams flp && theme != null) {
            if (userThumb) {
                int sz = theme.dp(userThumbSizeDp(compact));
                flp.width = sz;
                flp.height = sz;
                flp.gravity = Gravity.END;
                flp.setMargins(theme.dp(14), theme.dp(3), theme.dp(14), theme.dp(4));
            } else {
                flp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                flp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                flp.gravity = Gravity.START;
                flp.setMargins(theme.dp(13), theme.dp(8), theme.dp(13), theme.dp(8));
            }
            setLayoutParams(flp);
        }
        if (theme != null) applyTheme(theme);
        super.requestLayout();
    }

    public long beginBind(ImageBlock block, NativeTheme t) {
        return beginBind(block, t, null);
    }

    public static boolean shouldRelayoutOnDeliver(int aspectW, int aspectH) {
        return aspectW <= 0 || aspectH <= 0;
    }

    public static boolean shouldRelayoutOnDeliver(int aspectW, int aspectH, int bmpW, int bmpH) {
        if (aspectW <= 0 || aspectH <= 0) return true;
        if (bmpW <= 0 || bmpH <= 0) return false;
        boolean flipped = (aspectW > aspectH && bmpW < bmpH) || (aspectW < aspectH && bmpW > bmpH);
        if (flipped) return true;
        double expected = (double) aspectW / (double) aspectH;
        double actual = (double) bmpW / (double) bmpH;
        return Math.abs(actual - expected) / expected > 0.05d;
    }

    public static boolean shouldSwapBitmap(Object curBmp, Object nextBmp) {
        return curBmp != nextBmp;
    }

    public static boolean shouldSuppressBeginBindRelayout(boolean layoutChanged, boolean laidOut, boolean nextStatusVisible) {
        return !layoutChanged && laidOut && !nextStatusVisible;
    }

    @Override
    public void requestLayout() {
        if (suppressChildRelayout) {
            invalidate();
            return;
        }
        super.requestLayout();
    }

    public long beginBind(ImageBlock block, NativeTheme t, Bitmap preloaded) {
        long gen = ++bindGen;
        boolean wasMissingMode = this.missingMode;
        int prevW = this.aspectW;
        int prevH = this.aspectH;

        boolean nextMissing = block.missing();
        int nextW = block.width();
        int nextH = block.height();
        String nextSourceKey = block.sourceKey();
        boolean hasPreloaded = !nextMissing && preloaded != null && !preloaded.isRecycled();
        if (hasPreloaded && (nextW <= 0 || nextH <= 0)) {
            nextW = preloaded.getWidth();
            nextH = preloaded.getHeight();
        }
        boolean sameSourceKey = !wasMissingMode && !nextMissing
            && !nextSourceKey.isEmpty() && nextSourceKey.equals(boundSourceKey);
        if (sameSourceKey && !hasPreloaded && (nextW <= 0 || nextH <= 0)) {
            if (boundBitmap != null && !boundBitmap.isRecycled()) {
                nextW = boundBitmap.getWidth();
                nextH = boundBitmap.getHeight();
            } else if (prevW > 0 && prevH > 0 && imageView.getDrawable() != null) {
                nextW = prevW;
                nextH = prevH;
            }
        }

        this.aspectW = nextW;
        this.aspectH = nextH;
        this.missingMode = nextMissing;
        this.blockedExtMode = false;
        this.hasLoadedBitmap = hasPreloaded || (sameSourceKey && imageView.getDrawable() != null);
        applyTheme(t);

        boolean nextStatusVisible = nextMissing
            || (!hasPreloaded && (!sameSourceKey || imageView.getDrawable() == null));
        boolean layoutChanged = prevW != nextW || prevH != nextH || wasMissingMode != nextMissing;
        boolean suppress = shouldSuppressBeginBindRelayout(layoutChanged, isLaidOut(), nextStatusVisible);
        if (suppress) suppressChildRelayout = true;
        try {
            if (nextMissing) {
                boundSourceKey = "";
                clearImageDrawable();
                setVisibilityIfChanged(imageView, View.GONE);
                setVisibilityIfChanged(statusBox, View.VISIBLE);
                setVisibilityIfChanged(statusIcon, userThumbMode ? View.VISIBLE : View.GONE);
                String name = block.missingDisplayName();
                String shown = name.isEmpty() ? NativeTheme.t("文件") : name;
                missingToastText = NativeTheme.f("本机读不到图片：{0}", shown);
                if (userThumbMode) setStatusIconIfChanged("ic_warn", t.warnColor);
                setStatusTextIfChanged(userThumbMode ? missingToastText : shown);
                updateMissingClick(true);
            } else if (hasPreloaded) {
                boundSourceKey = nextSourceKey;
                updateMissingClick(false);
                setVisibilityIfChanged(statusBox, View.GONE);
                setVisibilityIfChanged(imageView, View.VISIBLE);
                setImageBitmapIfChanged(preloaded);
            } else {
                updateMissingClick(false);
                if (!sameSourceKey || imageView.getDrawable() == null) {
                    clearImageDrawable();
                    setVisibilityIfChanged(imageView, View.VISIBLE);
                    setVisibilityIfChanged(statusBox, View.VISIBLE);
                    setVisibilityIfChanged(statusIcon, View.VISIBLE);
                    setStatusIconIfChanged("ic_tool_img", t.fgMuted);
                    setStatusTextIfChanged(NativeTheme.t("加载图片中…"));
                } else {
                    setVisibilityIfChanged(statusBox, View.GONE);
                    setVisibilityIfChanged(imageView, View.VISIBLE);
                }
                boundSourceKey = nextSourceKey;
            }
        } finally {
            if (suppress) suppressChildRelayout = false;
        }

        if (layoutChanged) {
            super.requestLayout();
        }
        return gen;
    }

    private void updateMissingClick(boolean enableMissingToast) {
        if (enableMissingToast) {
            statusBox.setClickable(true);
            statusBox.setOnClickListener(v -> {
                if (missingMode && !missingToastText.isEmpty()) {
                    UiToast.show(getContext(), theme, missingToastText);
                }
            });
        } else {
            statusBox.setClickable(false);
            statusBox.setOnClickListener(null);
        }
    }

    public void deliverBitmap(long gen, Bitmap bmp) {
        if (gen != bindGen) return;
        if (bmp == null || bmp.isRecycled()) {
            deliverError(gen, NativeTheme.t("解码失败"));
            return;
        }
        boolean needRelayout = shouldRelayoutOnDeliver(aspectW, aspectH, bmp.getWidth(), bmp.getHeight());
        if (needRelayout) {
            aspectW = bmp.getWidth();
            aspectH = bmp.getHeight();
            super.requestLayout();
        }
        hasLoadedBitmap = true;
        if (theme != null) applyCardChrome(theme);
        boolean suppress = !needRelayout && isLaidOut();
        if (suppress) suppressChildRelayout = true;
        try {
            setVisibilityIfChanged(statusBox, View.GONE);
            setVisibilityIfChanged(imageView, View.VISIBLE);
            setImageBitmapIfChanged(bmp);
        } finally {
            if (suppress) suppressChildRelayout = false;
        }
    }

    public void deliverError(long gen, String reason) {
        if (gen != bindGen) return;
        boundSourceKey = "";
        blockedExtMode = false;
        missingMode = true;
        hasLoadedBitmap = false;
        clearImageDrawable();
        if (theme != null) applyCardChrome(theme);
        setVisibilityIfChanged(imageView, View.GONE);
        setVisibilityIfChanged(statusBox, View.VISIBLE);
        setVisibilityIfChanged(statusIcon, userThumbMode ? View.VISIBLE : View.GONE);
        if (userThumbMode) setStatusIconIfChanged("ic_warn", theme.errColor);
        String msg = NativeTheme.f("图片加载失败：{0}",
            (reason == null || reason.isEmpty()) ? NativeTheme.t("未知原因") : reason);
        missingToastText = msg;
        setStatusTextIfChanged(msg);
        updateMissingClick(true);
        super.requestLayout();
    }

    public void deliverExternalBlocked(long gen, String host) {
        if (gen != bindGen) return;
        boundSourceKey = "";
        blockedExtMode = true;
        missingMode = true;
        hasLoadedBitmap = false;
        clearImageDrawable();
        if (theme != null) applyCardChrome(theme);
        setVisibilityIfChanged(imageView, View.GONE);
        setVisibilityIfChanged(statusBox, View.VISIBLE);
        setVisibilityIfChanged(statusIcon, View.VISIBLE);
        if (theme != null) setStatusIconIfChanged("ic_tool_img", theme.accent);
        String safeHost = (host == null || host.isEmpty()) ? NativeTheme.t("外链图片") : host;
        missingToastText = "";
        setStatusTextIfChanged(NativeTheme.f("点击加载外链图片 · {0}", safeHost));
        updateMissingClick(false);
        super.requestLayout();
    }

    /** 回池解绑：推进代次作废在途异步回调并清空位图引用，零视觉影响。 */
    public void unbind() {
        bindGen++;
        boundSourceKey = "";
        blockedExtMode = false;
        hasLoadedBitmap = false;
        clearImageDrawable();
    }

    private void clearImageDrawable() {
        if (boundBitmap != null || imageView.getDrawable() != null) {
            boundBitmap = null;
            imageView.setImageDrawable(null);
        }
    }

    private void setImageBitmapIfChanged(Bitmap bmp) {
        if (shouldSwapBitmap(boundBitmap, bmp)) {
            boundBitmap = bmp;
            imageView.setImageBitmap(bmp);
        }
    }

    private static void setVisibilityIfChanged(View v, int vis) {
        if (v.getVisibility() != vis) {
            v.setVisibility(vis);
        }
    }

    private void setStatusTextIfChanged(String next) {
        String s = next == null ? "" : next;
        if (!s.equals(lastStatusText)) {
            lastStatusText = s;
            statusLabel.setText(s);
        }
    }

    private void setStatusIconIfChanged(String iconName, int tint) {
        if (!iconName.equals(lastStatusIcon) || lastStatusIconTint != tint) {
            lastStatusIcon = iconName;
            lastStatusIconTint = tint;
            ThemeIcons.applyTo(statusIcon, iconName, tint);
        }
    }

    public int targetWidthPx() {
        if (userThumbMode && theme != null) {
            return Math.max(1, theme.dp(userThumbSizeDp(compactUserImages)));
        }
        int maxW = Math.min(getResources().getDisplayMetrics().widthPixels - theme.dp(26), theme.dp(460));
        return Math.max(theme.dp(180), maxW);
    }

    public int targetHeightPx() {
        if (userThumbMode && theme != null) {
            return Math.max(1, theme.dp(userThumbSizeDp(compactUserImages)));
        }
        return theme.dp(460);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (userThumbMode && theme != null) {
            int thumbPx = Math.max(1, theme.dp(userThumbSizeDp(compactUserImages)));
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(thumbPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(thumbPx, MeasureSpec.EXACTLY)
            );
            return;
        }
        int availW = MeasureSpec.getSize(widthMeasureSpec);
        if (availW <= 0) availW = targetWidthPx();
        int maxW = Math.min(availW, theme.dp(460));
        int maxH = theme.dp(460);
        if (missingMode) {
            int padH = getPaddingLeft() + getPaddingRight();
            int padV = getPaddingTop() + getPaddingBottom();
            statusBox.measure(
                MeasureSpec.makeMeasureSpec(Math.max(1, maxW - padH), MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            );
            int pillW = Math.min(maxW, statusBox.getMeasuredWidth() + padH);
            int pillH = Math.max(theme.dp(24), statusBox.getMeasuredHeight() + padV);
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(pillW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(pillH, MeasureSpec.EXACTLY)
            );
            return;
        }
        int outW = maxW;
        int outH;
        if (aspectW > 0 && aspectH > 0) {
            float ratio = (float) aspectH / (float) aspectW;
            outH = Math.round(maxW * ratio);
            if (outH > maxH) {
                outH = maxH;
                outW = Math.max(theme.dp(120), Math.round(maxH / ratio));
            }
            outH = Math.max(theme.dp(64), outH);
        } else {
            outH = Math.max(theme.dp(96), Math.min(maxH, Math.round(maxW * 0.56f)));
        }
        int ws = MeasureSpec.makeMeasureSpec(outW, MeasureSpec.EXACTLY);
        int hs = MeasureSpec.makeMeasureSpec(outH, MeasureSpec.EXACTLY);
        super.onMeasure(ws, hs);
    }
}
