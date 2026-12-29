package ha.chi.neo.ui.web;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.ToolBrowserPolicy;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeAnchorMenu;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** 原生浏览器面板地址栏与空态视图装配及主题着色（供 BrowserToolPanel 复用）。 */
final class BrowserPaneChrome {
    final LinearLayout barWrap;
    final EditText address;
    final LinearLayout emptyState;

    private final LinearLayout addressBox;
    private final ImageView urlIcon, clearBtn, emptyIcon;
    private final TextView goBtn, emptyTitle, emptyDesc, emptyHint;
    private final ProgressBar progress;
    private final View barDivider;
    private NativeTheme theme;
    private String lastCommittedUrl = "";

    BrowserPaneChrome(Context ctx, NativeTheme initTheme, Runnable onSubmit, Consumer<Boolean> onHasTextChanged) {
        this.theme = initTheme;

        barWrap = new LinearLayout(ctx);
        barWrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));

        addressBox = new LinearLayout(ctx);
        addressBox.setOrientation(LinearLayout.HORIZONTAL);
        addressBox.setGravity(Gravity.CENTER_VERTICAL);
        addressBox.setPadding(theme.dp(10), 0, theme.dp(6), 0);

        urlIcon = new ImageView(ctx);
        urlIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(theme.dp(15), theme.dp(15));
        ulp.setMarginEnd(theme.dp(7));
        addressBox.addView(urlIcon, ulp);

        address = new EditText(ctx);
        address.setSingleLine(true);
        address.setBackground(null);
        address.setIncludeFontPadding(false);
        address.setPadding(0, 0, 0, 0);
        address.setSelectAllOnFocus(true);
        address.setHint(NativeTheme.t("网址，或 127.0.0.1:端口"));
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        address.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8192)});
        address.setOnEditorActionListener((v, id, event) -> {
            if (event != null && event.getAction() != KeyEvent.ACTION_DOWN) return true;
            onSubmit.run();
            return true;
        });
        address.setOnFocusChangeListener((v, hasFocus) -> {
            styleAddressBox(hasFocus);
            if (!hasFocus && !lastCommittedUrl.isEmpty() && !lastCommittedUrl.equals(trimmedAddress())) {
                address.setText(lastCommittedUrl);
            }
        });
        addressBox.addView(address, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        clearBtn = new ImageView(ctx);
        clearBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        clearBtn.setPadding(theme.dp(4), theme.dp(4), theme.dp(4), theme.dp(4));
        clearBtn.setContentDescription(UiCopy.clear());
        clearBtn.setVisibility(View.GONE);
        clearBtn.setOnClickListener(v -> { address.setText(""); focusAddress(); });
        addressBox.addView(clearBtn, new LinearLayout.LayoutParams(theme.dp(24), theme.dp(24)));

        address.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                clearBtn.setVisibility(s != null && s.length() > 0 ? View.VISIBLE : View.GONE);
                onHasTextChanged.accept(s != null && !s.toString().trim().isEmpty());
            }
        });
        bar.addView(addressBox, new LinearLayout.LayoutParams(0, theme.dp(36), 1f));

        goBtn = makeText(ctx, UiCopy.open());
        goBtn.setGravity(Gravity.CENTER);
        goBtn.setSingleLine(true);
        goBtn.setMinWidth(theme.dp(54));
        goBtn.setPadding(theme.dp(12), 0, theme.dp(12), 0);
        goBtn.setFocusable(true);
        goBtn.setOnClickListener(v -> onSubmit.run());
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(36));
        glp.setMarginStart(theme.dp(8));
        bar.addView(goBtn, glp);

        barWrap.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        barDivider = new View(ctx);
        barWrap.addView(barDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, theme.borderPx(1)));
        progress = makeProgressBar(ctx, theme);
        barWrap.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, theme.dp(2.5f)));

        emptyState = new LinearLayout(ctx);
        emptyState.setOrientation(LinearLayout.VERTICAL);
        emptyState.setGravity(Gravity.CENTER);
        emptyState.setPadding(theme.dp(24), theme.dp(24), theme.dp(24), theme.dp(36));

        emptyIcon = new ImageView(ctx);
        emptyIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        emptyIcon.setAlpha(0.45f);
        LinearLayout.LayoutParams eilp = new LinearLayout.LayoutParams(theme.dp(34), theme.dp(34));
        eilp.bottomMargin = theme.dp(12);
        emptyState.addView(emptyIcon, eilp);

        emptyTitle = makeText(ctx, NativeTheme.t("浏览器"));
        LinearLayout.LayoutParams etlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        etlp.bottomMargin = theme.dp(6);
        emptyState.addView(emptyTitle, etlp);

        emptyDesc = makeText(ctx, NativeTheme.t("输入网址、关键词，或 127.0.0.1:端口"));
        LinearLayout.LayoutParams edlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        edlp.bottomMargin = theme.dp(12);
        emptyState.addView(emptyDesc, edlp);

        emptyHint = makeText(ctx, NativeTheme.t("网址，或 127.0.0.1:端口"));
        emptyHint.setPadding(theme.dp(10), theme.dp(5), theme.dp(10), theme.dp(5));
        emptyHint.setOnClickListener(v -> focusAddress());
        emptyState.addView(emptyHint, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    void attachEmptyTo(FrameLayout body) {
        body.addView(emptyState, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    void setEmptyVisible(boolean visible) {
        emptyState.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    void setProgress(int value) {
        updateProgressBar(progress, value);
    }

    void setAddressText(String url) {
        lastCommittedUrl = url == null ? "" : url;
        if (!address.hasFocus()) address.setText(lastCommittedUrl);
    }

    static ProgressBar makeProgressBar(Context ctx, NativeTheme t) {
        ProgressBar pb = new ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setVisibility(View.INVISIBLE);
        styleProgressBar(pb, t);
        return pb;
    }

    static void attachOverlayProgress(FrameLayout body, ProgressBar pb, NativeTheme t) {
        if (body == null || pb == null || t == null) return;
        body.addView(pb, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, t.dp(2.5f), Gravity.TOP));
    }

    static void styleProgressBar(ProgressBar pb, NativeTheme t) {
        if (pb == null || t == null) return;
        pb.setProgressTintList(ColorStateList.valueOf(t.accent));
        pb.setProgressBackgroundTintList(ColorStateList.valueOf(t.bg));
    }

    static void updateProgressBar(ProgressBar pb, int value) {
        if (pb == null) return;
        if (value <= 0 || value >= 100) {
            pb.setProgress(0);
            pb.setVisibility(View.INVISIBLE);
        } else {
            pb.setVisibility(View.VISIBLE);
            pb.setProgress(value);
        }
    }

    /** 仅构造允许交给系统浏览器的 http/https ACTION_VIEW Intent；拒绝危险协议、网关端口与内部虚拟域。 */
    public static Intent resolveExternalWebIntent(String rawUrl) {
        String target = ToolBrowserPolicy.externalWebLaunchUrl(rawUrl, NativeHostBridge.gatewayPort());
        if (target == null) return null;
        Intent intent = BrowserWebViewHelper.sanitizeExternalIntent(target);
        if (intent == null) return null;
        Uri data = intent.getData();
        String sc = data == null || data.getScheme() == null ? "" : data.getScheme().toLowerCase(Locale.ROOT);
        return ("http".equals(sc) || "https".equals(sc)) ? intent : null;
    }

    /** 直接跳外部浏览器打开（兼容 targetSdk 28/36：不做 resolveActivity 预判，按异常精准区分无浏览器与其他失败）。 */
    static void openExternalWebDirect(Context ctx, String rawUrl, Runnable onNoBrowser, Runnable onFailed) {
        if (ctx == null) { if (onFailed != null) onFailed.run(); return; }
        Intent intent = resolveExternalWebIntent(rawUrl);
        if (intent == null) { if (onFailed != null) onFailed.run(); return; }
        try {
            ctx.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            if (onNoBrowser != null) onNoBrowser.run();
            else if (onFailed != null) onFailed.run();
        } catch (SecurityException | IllegalArgumentException e) {
            if (onFailed != null) onFailed.run();
        }
    }

    /** 解析普通网页模式外部打开目标并直接调系统浏览器；内部或非法地址按系统浏览器口径回报错误。 */
    static void openExternalFromAddressBar(Context ctx, String typed, String currentUrl, Consumer<String> onError) {
        String candidate = currentUrl == null ? "" : currentUrl;
        if (typed != null && !typed.isEmpty() && !typed.equals(candidate)) {
            URI direct = ToolBrowserPolicy.address(typed);
            URI resolved = direct != null ? direct : ToolBrowserPolicy.resolveAddressOrSearch(typed);
            if (resolved == null) { onError.accept(NativeTheme.t("这个地址不能用系统浏览器打开")); return; }
            candidate = resolved.toASCIIString();
        }
        if (candidate.isEmpty()) return;
        if (BrowserWebViewHelper.isForbiddenUrl(candidate)) {
            onError.accept(NativeTheme.t("这个地址是 HachiNeo 自己用的，不能用系统浏览器打开").replace("HachiNeo", NativeTheme.appLabel()));
            return;
        }
        openExternalWebDirect(ctx, candidate,
            () -> onError.accept(NativeTheme.t("这台设备上没有能处理它的应用")),
            () -> onError.accept(NativeTheme.t("网页未能打开")));
    }

    /** P2-2：窄屏预览顶栏将次要按钮（调试/代码/分享）收进溢出菜单，保留核心按钮（联网/刷新/拾取/外部打开/关闭）不溢出。 */
    static void syncPreviewHeaderLayout(
        NativeTheme theme, int widthPx, View devtoolsBtn, View codeBtn, View shareBtn, View moreBtn
    ) {
        if (theme == null || moreBtn == null) return;
        boolean narrow = widthPx > 0 && widthPx < theme.dp(440);
        int secVis = narrow ? View.GONE : View.VISIBLE;
        if (devtoolsBtn != null) devtoolsBtn.setVisibility(secVis);
        if (codeBtn != null) codeBtn.setVisibility(secVis);
        if (shareBtn != null) shareBtn.setVisibility(secVis);
        moreBtn.setVisibility(narrow ? View.VISIBLE : View.GONE);
    }

    static void showPreviewOverflowMenu(
        Context ctx, NativeTheme theme, View anchor, BrowserWebViewHelper.DialogHost dialogs,
        boolean devtools, Runnable onDevtools, Runnable onCode, Runnable onShare
    ) {
        if (dialogs == null || !dialogs.canShow()) return;
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        final boolean[] settled = { false };
        int screenW = ThemeAnchorMenu.effectiveWindowWidthPx(ctx, anchor);
        if (ThemeAnchorMenu.shouldUseAnchorPopover(screenW, t.density, anchor != null && anchor.isAttachedToWindow())) {
            List<ThemeAnchorMenu.MenuItem> items = new ArrayList<>();
            items.add(new ThemeAnchorMenu.MenuItem("ic_term", NativeTheme.t("开发者工具"), false, devtools, onDevtools));
            if (onCode != null) items.add(new ThemeAnchorMenu.MenuItem("ic_tool_edit", NativeTheme.t("代码"), false, false, onCode));
            if (onShare != null) items.add(new ThemeAnchorMenu.MenuItem("ic_share", UiCopy.share(), false, false, onShare));
            ThemeAnchorMenu.Built built = ThemeAnchorMenu.build(ctx, t, NativeTheme.t("更多操作"), null, null, 212, items,
                (pop, action) -> () -> {
                    if (settled[0]) return;
                    settled[0] = true;
                    pop.dismiss();
                    if (action != null) action.run();
                });
            dialogs.showManagedPopup(built.popup(), () -> built.showAt(anchor));
            return;
        }
        ThemeCompactDialog dlg = ThemeCompactDialog.create(ctx, t, NativeTheme.t("更多操作"));
        addOverflowRow(dlg, t, "ic_term", NativeTheme.t("开发者工具") + (devtools ? " ✓" : ""), onDevtools, settled);
        if (onCode != null) addOverflowRow(dlg, t, "ic_tool_edit", NativeTheme.t("代码"), onCode, settled);
        if (onShare != null) addOverflowRow(dlg, t, "ic_share", UiCopy.share(), onShare, settled);
        dialogs.showManaged(dlg.dialog(), null);
    }

    private static void addOverflowRow(
        ThemeCompactDialog dlg, NativeTheme t, String iconName, String label, Runnable action, boolean[] settled
    ) {
        Context ctx = dlg.dialog().getContext();
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(t.dp(44));
        row.setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8));
        row.setClickable(true);
        row.setFocusable(true);
        row.setStateListAnimator(null);
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(t.tokens.bg3);
        pressed.setCornerRadius(t.dpF(10f));
        GradientDrawable idle = new GradientDrawable();
        idle.setColor(Color.TRANSPARENT);
        idle.setCornerRadius(t.dpF(10f));
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { android.R.attr.state_pressed }, pressed);
        bg.addState(new int[] { android.R.attr.state_focused }, pressed);
        bg.addState(new int[0], idle);
        row.setBackground(bg);
        row.setOnClickListener(v -> {
            if (settled[0]) return;
            settled[0] = true;
            dlg.dialog().dismiss();
            if (action != null) action.run();
        });
        ImageView icon = new ImageView(ctx);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ThemeIcons.applyTo(icon, iconName, t.fgSub);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(t.dp(17), t.dp(17));
        ilp.setMarginEnd(t.dp(10));
        row.addView(icon, ilp);
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(14.5f));
        tv.setTextColor(t.fg);
        tv.setTypeface(t.uiTypeface);
        tv.setIncludeFontPadding(false);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        dlg.body().addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    String trimmedAddress() {
        CharSequence cs = address.getText();
        return cs == null ? "" : cs.toString().trim();
    }

    void focusAddress() {
        address.requestFocus();
        InputMethodManager imm = address.getContext().getSystemService(InputMethodManager.class);
        if (imm != null) imm.showSoftInput(address, InputMethodManager.SHOW_IMPLICIT);
    }

    void hideKeyboard() {
        InputMethodManager imm = address.getContext().getSystemService(InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(address.getWindowToken(), 0);
        address.clearFocus();
    }

    void applyTheme(NativeTheme next) {
        this.theme = next;
        styleAddressBox(address.hasFocus());
        ThemeIcons.applyTo(urlIcon, "ic_tool_web", theme.fgMuted);
        ThemeIcons.applyTo(clearBtn, "ic_close", theme.fgMuted);
        address.setTextColor(theme.fg);
        address.setHintTextColor(theme.fgMuted);
        address.setTypeface(theme.uiTypeface);
        address.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f));

        float r10 = theme.dpF(10f);
        GradientDrawable goFill = new GradientDrawable();
        goFill.setColor(theme.tokens.accentBtn);
        goFill.setCornerRadius(r10);
        GradientDrawable goMask = new GradientDrawable();
        goMask.setColor(0xFFFFFFFF);
        goMask.setCornerRadius(r10);
        goBtn.setBackground(new RippleDrawable(
            ColorStateList.valueOf(ThemeTokens.withAlpha(theme.tokens.onAccent, 42)), goFill, goMask));
        goBtn.setTextColor(theme.tokens.onAccent);
        goBtn.setTypeface(theme.uiBoldTypeface);
        goBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13f));
        barDivider.setBackgroundColor(theme.divider);
        styleProgressBar(progress, theme);

        ThemeIcons.applyTo(emptyIcon, "ic_tool_web", theme.fgMuted);
        emptyTitle.setTextColor(theme.fgSub);
        emptyTitle.setTypeface(theme.uiBoldTypeface);
        emptyTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14.5f));
        emptyDesc.setTextColor(theme.fgMuted);
        emptyDesc.setTypeface(theme.uiTypeface);
        emptyDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        emptyHint.setTextColor(theme.fgMuted);
        emptyHint.setTypeface(theme.monoTypeface);
        emptyHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        GradientDrawable chip = new GradientDrawable();
        chip.setColor(theme.tokens.bg2);
        chip.setCornerRadius(theme.dpF(8f));
        chip.setStroke(theme.borderPx(1f), theme.tokens.border);
        emptyHint.setBackground(chip);
    }

    private void styleAddressBox(boolean focused) {
        if (theme == null) return;
        GradientDrawable box = new GradientDrawable();
        box.setColor(theme.tokens.bg2);
        box.setCornerRadius(theme.dpF(10f));
        box.setStroke(theme.borderPx(1f), focused ? theme.accent : theme.tokens.border);
        addressBox.setBackground(box);
    }

    private static TextView makeText(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setIncludeFontPadding(false);
        return tv;
    }
}
