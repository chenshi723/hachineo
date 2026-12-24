package ha.chi.neo.ui.files;

import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.TextWatcher;
import android.text.method.KeyListener;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import ha.chi.neo.ui.model.ViewerModels;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

/** WorkspaceEditorPane 的视图层级、滚动容器（禁用 overscroll）与布局/换行协调器。 */
final class WorkspaceEditorPaneViews {
    interface Hooks {
        void onRestoreDraft();
        void onDismissDraft();
        void onHunkClick(ViewerModels.GitHunkMark mark);
        void onTextChanged(Editable s);
        boolean hasPendingGoLine();
        void onLayoutMaybeGoLine();
        void onViewportChanged();
    }

    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    final LinearLayout draftRow;
    final PageShellKit.BannerView draftBanner;
    final TextView draftRestoreBtn;
    final TextView draftDismissBtn;
    final EditorVScroll vScroll;
    final WorkspaceEditorGutterView gutter;
    final EditorHScroll hScroll;
    final WorkspaceEditorPaneHelper.HighlightEditText editText;
    final KeyListener editableKeyListener;

    private final Hooks hooks;

    WorkspaceEditorPaneViews(Context ctx, LinearLayout root, NativeTheme theme, Hooks hooks) {
        this.hooks = hooks;
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);

        draftRow = new LinearLayout(ctx);
        draftRow.setOrientation(LinearLayout.VERTICAL);
        draftRow.setVisibility(View.GONE);
        draftBanner = new PageShellKit.BannerView(ctx, theme, "warn", "");
        draftRow.addView(draftBanner, new LinearLayout.LayoutParams(MP, WC));

        LinearLayout draftBtns = new LinearLayout(ctx);
        draftBtns.setOrientation(LinearLayout.HORIZONTAL);
        draftBtns.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        draftRestoreBtn = PageShellKit.StyledButton.makeButton(
            ctx, theme, NativeTheme.t("找回"), "primary", true, hooks::onRestoreDraft);
        draftDismissBtn = PageShellKit.StyledButton.makeButton(
            ctx, theme, NativeTheme.t("忽略"), "ghost", true, hooks::onDismissDraft);
        draftBtns.addView(draftRestoreBtn, new LinearLayout.LayoutParams(WC, WC));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(WC, WC);
        dlp.setMarginStart(theme.dp(8));
        draftBtns.addView(draftDismissBtn, dlp);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(MP, WC);
        blp.topMargin = theme.dp(6);
        draftRow.addView(draftBtns, blp);
        root.addView(draftRow, new LinearLayout.LayoutParams(MP, WC));

        LinearLayout editorRow = new LinearLayout(ctx);
        editorRow.setOrientation(LinearLayout.HORIZONTAL);
        editorRow.setGravity(Gravity.TOP);

        editText = new WorkspaceEditorPaneHelper.HighlightEditText(ctx);
        editText.setBackground(null);
        editText.setGravity(Gravity.TOP | Gravity.START);
        editText.setIncludeFontPadding(false);
        editText.setLineSpacing(0f, 1.38f);
        editText.setInputType(
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editableKeyListener = editText.getKeyListener();

        gutter = new WorkspaceEditorGutterView(ctx, editText, theme, hooks::onHunkClick);
        editorRow.addView(gutter, new LinearLayout.LayoutParams(WC, MP));

        vScroll = new EditorVScroll(ctx);
        hScroll = new EditorHScroll(ctx);
        hScroll.addView(editText, new ViewGroup.LayoutParams(MP, WC));
        vScroll.addView(hScroll, new ViewGroup.LayoutParams(MP, WC));
        vScroll.setOnScrollChangeListener((v, sx, sy, osx, osy) -> gutter.setScrollYOffset(sy));
        editorRow.addView(vScroll, new LinearLayout.LayoutParams(0, MP, 1f));
        root.addView(editorRow, new LinearLayout.LayoutParams(MP, 0, 1f));

        editText.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { hooks.onTextChanged(s); }
        });
        editText.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (gutter.getVisibility() == View.VISIBLE) {
                gutter.invalidate();
                gutter.postWidthSyncIfNeeded();
            }
            if (hooks.hasPendingGoLine()) hooks.onLayoutMaybeGoLine();
        });
    }

    void applyTheme(LinearLayout root, NativeTheme next) {
        root.setBackgroundColor(next.codeBg);
        draftRow.setPadding(next.dp(10), next.dp(8), next.dp(10), next.dp(6));
        draftBanner.applyTheme(next);
        PageShellKit.StyledButton.styleButton(draftRestoreBtn, next, "primary", true);
        PageShellKit.StyledButton.styleButton(draftDismissBtn, next, "ghost", true);
        editText.setTypeface(next.monoTypeface);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_SP, next.uiSp(13.5f));
        editText.setTextColor(next.fg);
        editText.setHintTextColor(next.fgMuted);
        editText.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        editText.setPadding(next.dp(10), next.dp(10), next.dp(12), next.dp(24));
        editText.setHighlightBandColor(ThemeTokens.withAlpha(next.accent, next.dark ? 0x33 : 0x24));
        FormControlsKit.applyAccentCursor(editText, next);
        gutter.applyTheme(next, editText.getTextSize());
    }

    void setReadOnlyUi(boolean ro) {
        editText.setKeyListener(ro ? null : editableKeyListener);
        editText.setFocusable(!ro);
        editText.setFocusableInTouchMode(!ro);
        editText.setCursorVisible(!ro);
    }

    void clearHighlight() {
        editText.clearHighlight();
        gutter.setHiLine(0);
    }

    void clearDocumentUi() {
        gutter.clear();
        editText.setLineStarts(new int[0]);
        editText.clearHighlight();
        resetScroll();
    }

    void resetScroll() {
        vScroll.scrollTo(0, 0);
        hScroll.scrollTo(0, 0);
        gutter.setScrollYOffset(0);
    }

    void showDraftBanner(String msg) {
        draftBanner.setBanner("warn", msg);
        draftRow.setVisibility(View.VISIBLE);
    }

    void hideDraftBanner() {
        draftRow.setVisibility(View.GONE);
    }

    void syncWrapLayout(boolean wrap) {
        hScroll.wrapMode = wrap;
        editText.setHorizontallyScrolling(!wrap);
        int vpW = hScroll.viewportW;
        ViewGroup.LayoutParams lp = editText.getLayoutParams();
        if (lp != null) {
            int nw = wrap ? (vpW > 0 ? vpW : MP) : WC;
            if (lp.width != nw) {
                lp.width = nw;
                editText.setLayoutParams(lp);
            }
        }
        if (vpW > 0) editText.setMinWidth(vpW);
        if (wrap) hScroll.scrollTo(0, 0);
        gutter.post(gutter::invalidate);
    }

    boolean applyGoLine(int line) {
        Layout layout = editText.getLayout();
        if (line <= 0 || layout == null || vScroll.getHeight() <= 0) return false;
        CharSequence s = editText.getText();
        int n = s == null ? 0 : s.length();
        int curLine = 1;
        int lineStart = 0;
        for (int i = 0; i < n && curLine < line; i++) {
            if (s.charAt(i) == '\n') {
                curLine++;
                lineStart = i + 1;
            }
        }
        int lineEnd = lineStart;
        while (lineEnd < n && s.charAt(lineEnd) != '\n') lineEnd++;
        int targetY = editText.getTotalPaddingTop()
            + layout.getLineTop(layout.getLineForOffset(Math.min(lineStart, n)))
            - vScroll.getHeight() / 3;
        vScroll.scrollTo(0, Math.max(0, targetY));
        gutter.setHiLine(curLine);
        editText.setHighlightRange(lineStart, lineEnd);
        return true;
    }

    final class EditorVScroll extends ScrollView {
        EditorVScroll(Context c) {
            super(c);
            setFillViewport(true);
            setOverScrollMode(OVER_SCROLL_NEVER);
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            if (h > 0) {
                hScroll.setMinimumHeight(h);
                editText.setMinHeight(h);
            }
            if (hooks.hasPendingGoLine()) post(hooks::onLayoutMaybeGoLine);
        }
    }

    final class EditorHScroll extends HorizontalScrollView {
        int viewportW;
        boolean wrapMode = true;

        EditorHScroll(Context c) {
            super(c);
            setFillViewport(true);
            setOverScrollMode(OVER_SCROLL_NEVER);
            setHorizontalScrollBarEnabled(true);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            return !wrapMode && super.onInterceptTouchEvent(ev);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            return !wrapMode && super.onTouchEvent(ev);
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            if (w > 0 && w != viewportW) {
                viewportW = w;
                post(hooks::onViewportChanged);
            }
        }
    }
}
