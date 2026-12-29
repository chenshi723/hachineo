package ha.chi.neo.ui.files;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.List;
import java.util.function.Consumer;

/** 文件栏头部面包屑、过滤控制行、快捷目录 chips、内联选中预览条与底部状态/插入栏（1:1 对齐主力 #files）。 */
final class WorkspaceFilesChromeHelper {
    final HorizontalScrollView crumbsScroll, rootsScroll;
    final LinearLayout crumbsRow, toolsWrap, rootsBox, previewCard, footer;
    final LinearLayout searchBox;
    final ImageView searchIcon, searchClear;
    final EditText filterInput;
    final TextView hiddenBox, hiddenLabel, multiBtn, pickBtn, pdfBtn;
    final TextView countLabel, deleteBtn, insertBtn;
    final TextView prevName, prevMeta, prevOpenBtn, prevRenameBtn, prevMoreBtn, prevCloseBtn;
    final ImageView prevShareBtn;

    private final Context ctx;
    private NativeTheme theme;
    private boolean suppressFilter, hiddenChecked, multiActive;
    private String lastCrumbFolder;
    private List<String> lastRoots;

    WorkspaceFilesChromeHelper(Context ctx, NativeTheme theme, WorkspaceFilesPane.Actions actions) {
        this.ctx = ctx;
        this.theme = theme;

        crumbsScroll = new HorizontalScrollView(ctx);
        crumbsScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        crumbsScroll.setHorizontalScrollBarEnabled(false);
        crumbsRow = hRow();
        crumbsScroll.addView(crumbsRow, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        toolsWrap = new LinearLayout(ctx);
        toolsWrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout row1 = hRow();
        toolsWrap.addView(row1, matchWrap());

        searchBox = hRow();
        searchIcon = new ImageView(ctx);
        searchIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams silp = new LinearLayout.LayoutParams(theme.dp(15), theme.dp(15));
        silp.setMarginEnd(theme.dp(6));
        searchBox.addView(searchIcon, silp);

        filterInput = new EditText(ctx);
        filterInput.setSingleLine(true);
        filterInput.setBackground(null);
        filterInput.setIncludeFontPadding(false);
        filterInput.setHint(NativeTheme.t("过滤当前目录…"));
        filterInput.setPadding(0, 0, 0, 0);
        filterInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                String q = s == null ? "" : s.toString();
                searchClear.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                if (!suppressFilter) actions.filter(q);
            }
        });
        searchBox.addView(filterInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        searchClear = new ImageView(ctx);
        searchClear.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        searchClear.setContentDescription(UiCopy.clear());
        searchClear.setVisibility(View.GONE);
        searchClear.setOnClickListener(v -> filterInput.setText(""));
        searchBox.addView(searchClear, new LinearLayout.LayoutParams(theme.dp(24), theme.dp(24)));

        row1.addView(searchBox, new LinearLayout.LayoutParams(0, theme.dp(36), 1f));

        LinearLayout hiddenWrap = hRow();
        hiddenWrap.setFocusable(true);
        hiddenBox = label(10.5f);
        hiddenBox.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hblp = new LinearLayout.LayoutParams(theme.dp(15), theme.dp(15));
        hblp.setMarginEnd(theme.dp(5));
        hiddenWrap.addView(hiddenBox, hblp);
        hiddenLabel = label(11.5f);
        hiddenLabel.setText(NativeTheme.t("隐藏项"));
        hiddenWrap.addView(hiddenLabel);
        hiddenWrap.setOnClickListener(v -> actions.toggleHidden());
        row1.addView(hiddenWrap, lpStart(ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(32), 6));

        multiBtn = ghostPill("多选", actions::toggleMulti);
        row1.addView(multiBtn, lpStart(ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(32), 6));

        pickBtn = ghostPill("选文件…", actions::pickSystemFile);
        row1.addView(pickBtn, lpStart(ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(32), 6));

        LinearLayout row2 = hRow();
        LinearLayout.LayoutParams r2lp = matchWrap();
        r2lp.topMargin = theme.dp(6);
        toolsWrap.addView(row2, r2lp);

        pdfBtn = ghostPill("PDF 工具箱", actions::openPdfToolbox);
        row2.addView(pdfBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(30)));

        rootsScroll = new HorizontalScrollView(ctx);
        rootsScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        rootsScroll.setHorizontalScrollBarEnabled(false);
        rootsScroll.setFocusable(false);
        rootsBox = hRow();
        rootsScroll.addView(rootsBox, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rootsScroll.setVisibility(View.GONE);

        previewCard = hRow();
        previewCard.setVisibility(View.GONE);
        prevName = label(12f);
        prevName.setSingleLine();
        prevName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        previewCard.addView(prevName, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        prevMeta = label(10.5f);
        previewCard.addView(prevMeta, lpStart(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 6));
        prevOpenBtn = ghostPill("打开 / 编辑", actions::openSelected);
        previewCard.addView(prevOpenBtn, lpStart(ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(28), 6));
        prevRenameBtn = ghostPill("重命名", actions::renameSelected);
        previewCard.addView(prevRenameBtn, lpStart(ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(28), 4));
        prevShareBtn = new ImageView(ctx);
        prevShareBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int sp = theme.dp(6);
        prevShareBtn.setPadding(sp, sp, sp, sp);
        prevShareBtn.setContentDescription(UiCopy.share());
        prevShareBtn.setTooltipText(UiCopy.share());
        prevShareBtn.setFocusable(true);
        prevShareBtn.setOnClickListener(v -> actions.shareSelected());
        previewCard.addView(prevShareBtn, lpStart(theme.dp(28), theme.dp(28), 4));
        prevMoreBtn = ghostPill("⋮", null);
        prevMoreBtn.setOnClickListener(v -> actions.openSelectedMenu(v));
        previewCard.addView(prevMoreBtn, lpStart(theme.dp(28), theme.dp(28), 4));
        prevCloseBtn = ghostPill("×", actions::clearSelection);
        previewCard.addView(prevCloseBtn, lpStart(theme.dp(28), theme.dp(28), 4));

        footer = hRow();
        countLabel = label(11.5f);
        countLabel.setSingleLine();
        countLabel.setEllipsize(TextUtils.TruncateAt.END);
        footer.addView(countLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        deleteBtn = ghostPill("删除", actions::deletePicked);
        deleteBtn.setVisibility(View.GONE);
        footer.addView(deleteBtn, lpStart(ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(34), 8));

        insertBtn = ghostPill("插入到输入框", actions::insertSelected);
        footer.addView(insertBtn, lpStart(ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(34), 8));
    }

    void applyTheme(NativeTheme next) {
        theme = next;
        float r9 = theme.dpF(9f);
        crumbsScroll.setBackground(borderedBox(theme.tokens.bg2, theme.tokens.border, r9));
        crumbsScroll.setPadding(theme.dp(8), theme.dp(5), theme.dp(8), theme.dp(5));
        toolsWrap.setPadding(theme.dp(10), 0, theme.dp(10), theme.dp(6));
        searchBox.setBackground(borderedBox(theme.tokens.bg2, theme.tokens.border, r9));
        searchBox.setPadding(theme.dp(9), 0, theme.dp(6), 0);
        ThemeIcons.applyTo(searchIcon, "ic_search", theme.fgMuted);
        ThemeIcons.applyTo(searchClear, "ic_close", theme.fgMuted);
        filterInput.setTextColor(theme.fg);
        filterInput.setHintTextColor(theme.fgMuted);
        filterInput.setTypeface(theme.uiTypeface);
        filterInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13f));
        hiddenLabel.setTextColor(theme.fgSub);
        hiddenLabel.setTypeface(theme.uiTypeface);
        syncHiddenBox();
        styleGhostPill(pickBtn, false);
        styleGhostPill(pdfBtn, false);
        styleGhostPill(multiBtn, multiActive);
        styleGhostPill(prevRenameBtn, false);
        ThemeIcons.applyTo(prevShareBtn, "ic_share", theme.fg);
        prevShareBtn.setBackground(pillRipple(theme.tokens.bg2, theme.tokens.border, theme.dpF(8f)));
        styleGhostPill(prevMoreBtn, false);
        styleGhostPill(prevCloseBtn, false);
        styleAccentPill(prevOpenBtn, theme.accent, theme.tokens.onAccent, true);
        previewCard.setBackground(borderedBox(theme.tokens.bg2, theme.tokens.border, theme.dpF(10f)));
        previewCard.setPadding(theme.dp(10), theme.dp(7), theme.dp(8), theme.dp(7));
        prevName.setTextColor(theme.fg);
        prevName.setTypeface(theme.monoTypeface);
        prevMeta.setTextColor(theme.fgMuted);
        prevMeta.setTypeface(theme.uiTypeface);
        footer.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        countLabel.setTextColor(theme.fgMuted);
        countLabel.setTypeface(theme.uiTypeface);
        styleAccentPill(deleteBtn, theme.errColor, theme.tokens.onAccent, deleteBtn.isEnabled());
        styleAccentPill(insertBtn, theme.accent, theme.tokens.onAccent, insertBtn.isEnabled());
        lastCrumbFolder = null;
        lastRoots = null;
    }

    void renderCrumbs(String folder, Consumer<String> onNavigate) {
        String safe = folder == null ? "" : folder;
        if (safe.equals(lastCrumbFolder)) return;
        lastCrumbFolder = safe;
        crumbsRow.removeAllViews();
        List<WorkspaceFiles.Crumb> list = WorkspaceFiles.pathSegments(safe);
        for (int i = 0; i < list.size(); i++) {
            if (WorkspaceFiles.needsCrumbSeparator(list, i)) {
                TextView sep = label(12f);
                sep.setText("/");
                sep.setTextColor(ThemeTokens.withAlpha(theme.fgMuted, 130));
                sep.setTypeface(theme.monoTypeface);
                sep.setPadding(theme.dp(2), 0, theme.dp(2), 0);
                crumbsRow.addView(sep);
            }
            WorkspaceFiles.Crumb c = list.get(i);
            TextView tv = label(12f);
            tv.setText(c.label());
            tv.setTypeface(c.current() ? theme.uiBoldTypeface : theme.monoTypeface);
            tv.setTextColor(c.current() ? theme.accent : theme.fgSub);
            tv.setPadding(theme.dp(3), theme.dp(1), theme.dp(3), theme.dp(1));
            tv.setOnClickListener(v -> onNavigate.accept(c.path()));
            crumbsRow.addView(tv);
        }
        crumbsScroll.post(() -> crumbsScroll.scrollTo(Math.max(0, crumbsRow.getWidth() - crumbsScroll.getWidth()), 0));
    }

    void renderRoots(List<String> roots, Consumer<String> onNavigate) {
        List<String> safe = roots == null ? List.of() : roots;
        if (safe.equals(lastRoots)) return;
        lastRoots = List.copyOf(safe);
        rootsBox.removeAllViews();
        if (safe.isEmpty()) {
            rootsScroll.setVisibility(View.GONE);
            return;
        }
        float r = theme.dpF(8f);
        rootsBox.setPadding(theme.dp(10), theme.dp(2), theme.dp(10), theme.dp(2));
        for (int i = 0; i < safe.size(); i++) {
            String dir = safe.get(i);
            TextView chip = label(11.5f);
            chip.setText(WorkspaceFiles.displayRoot(dir));
            chip.setContentDescription(dir);
            chip.setSingleLine();
            chip.setMaxWidth(theme.dp(190));
            chip.setEllipsize(TextUtils.TruncateAt.START);
            chip.setTextColor(theme.fgSub);
            chip.setTypeface(theme.monoTypeface);
            chip.setPadding(theme.dp(9), theme.dp(5), theme.dp(9), theme.dp(5));
            chip.setBackground(pillRipple(theme.bg, theme.tokens.border, r));
            chip.setOnClickListener(v -> onNavigate.accept(dir));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) clp.setMarginStart(theme.dp(6));
            rootsBox.addView(chip, clp);
        }
        ViewGroup.LayoutParams rlp = rootsScroll.getLayoutParams();
        if (rlp instanceof LinearLayout.LayoutParams llp) {
            int bm = theme.dp(6);
            if (llp.height != ViewGroup.LayoutParams.WRAP_CONTENT || llp.bottomMargin != bm) {
                llp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                llp.bottomMargin = bm;
                rootsScroll.setLayoutParams(llp);
            }
        }
        rootsScroll.setVisibility(View.VISIBLE);
        rootsScroll.scrollTo(0, 0);
    }

    void setHiddenChecked(boolean checked) {
        hiddenChecked = checked;
        syncHiddenBox();
    }

    private void syncHiddenBox() {
        float r = theme.dpF(3.5f);
        hiddenBox.setText(hiddenChecked ? "✓" : "");
        hiddenBox.setTypeface(theme.uiBoldTypeface);
        hiddenBox.setTextColor(theme.tokens.onAccent);
        hiddenBox.setBackground(borderedBox(hiddenChecked ? theme.accent : 0, hiddenChecked ? theme.accent : theme.fgMuted, r));
    }

    void clearFilter() {
        suppressFilter = true;
        try { if (filterInput.length() > 0) filterInput.setText(""); } finally { suppressFilter = false; }
    }

    void updateSelectionBar(int visibleCount, String folder, boolean truncated,
                            WorkspaceFileTree.Row selected, boolean multi, int pickedCount) {
        multiActive = multi;
        styleGhostPill(multiBtn, multi);
        String base = NativeTheme.f("{0} 项 · {1}", visibleCount, folder == null ? "" : folder);
        if (truncated) base += " · " + NativeTheme.t("只显示了前 1000 项");
        countLabel.setText(base);

        if (!multi && selected != null && !selected.entry().directory()) {
            previewCard.setVisibility(View.VISIBLE);
            prevName.setText(selected.entry().name());
            prevMeta.setText(WorkspaceFiles.formatSize(selected.entry().size()));
            String openLbl = WorkspaceFileActionsHelper.selectionOpenLabelKey(selected);
            prevOpenBtn.setText(NativeTheme.t(openLbl));
        } else {
            previewCard.setVisibility(View.GONE);
        }

        if (multi) {
            deleteBtn.setVisibility(View.VISIBLE);
            deleteBtn.setText(NativeTheme.f("删除（{0}）", pickedCount));
            deleteBtn.setEnabled(pickedCount > 0);
            styleAccentPill(deleteBtn, theme.errColor, theme.tokens.onAccent, pickedCount > 0);
            insertBtn.setText(NativeTheme.f("插入（{0}）", pickedCount));
            insertBtn.setEnabled(pickedCount > 0);
            styleAccentPill(insertBtn, theme.accent, theme.tokens.onAccent, pickedCount > 0);
        } else {
            deleteBtn.setVisibility(View.GONE);
            boolean canInsert = selected != null;
            insertBtn.setText(NativeTheme.t("插入到输入框"));
            insertBtn.setEnabled(canInsert);
            styleAccentPill(insertBtn, theme.accent, theme.tokens.onAccent, canInsert);
        }
    }

    private TextView label(float sp) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp));
        return tv;
    }

    private TextView ghostPill(String key, Runnable action) {
        TextView tv = label(12f);
        tv.setText(NativeTheme.t(key));
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine();
        tv.setPadding(theme.dp(8), 0, theme.dp(8), 0);
        tv.setFocusable(true);
        if (action != null) tv.setOnClickListener(v -> action.run());
        return tv;
    }

    private void styleGhostPill(TextView tv, boolean active) {
        float r = theme.dpF(8f);
        tv.setTypeface(theme.uiTypeface);
        tv.setTextColor(active ? theme.tokens.onAccent : theme.fg);
        tv.setBackground(pillRipple(active ? theme.accent : theme.tokens.bg2, active ? theme.accent : theme.tokens.border, r));
        tv.setAlpha(1f);
    }

    private void styleAccentPill(TextView tv, int bgCol, int fgCol, boolean enabled) {
        float r = theme.dpF(9f);
        tv.setTypeface(theme.uiBoldTypeface);
        tv.setTextColor(fgCol);
        tv.setBackground(pillRipple(bgCol, bgCol, r));
        tv.setAlpha(enabled ? 1f : .4f);
    }

    private GradientDrawable borderedBox(int fill, int stroke, float r) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(r);
        d.setStroke(theme.borderPx(1f), stroke);
        return d;
    }

    private RippleDrawable pillRipple(int fill, int stroke, float r) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xffffffff);
        mask.setCornerRadius(r);
        return new RippleDrawable(ColorStateList.valueOf(ThemeTokens.withAlpha(theme.fg, 22)), borderedBox(fill, stroke, r), mask);
    }

    private LinearLayout hRow() {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.HORIZONTAL);
        ll.setGravity(Gravity.CENTER_VERTICAL);
        return ll;
    }

    private LinearLayout.LayoutParams lpStart(int w, int h, int marginStartDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(theme.dp(marginStartDp));
        return lp;
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /** Flex-wrap chip container matching CSS `.chips { display: flex; flex-wrap: wrap; gap: 5px }`. */
    static final class FlowWrapLayout extends ViewGroup {
        private int gapPx;
        FlowWrapLayout(Context ctx) { super(ctx); }
        void setGap(int px) { gapPx = Math.max(0, px); }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            int maxW = MeasureSpec.getMode(wSpec) == MeasureSpec.UNSPECIFIED ? Integer.MAX_VALUE : MeasureSpec.getSize(wSpec);
            int padL = getPaddingLeft(), padR = getPaddingRight(), padT = getPaddingTop(), padB = getPaddingBottom();
            int avail = Math.max(0, maxW - padL - padR);
            int x = 0, y = padT, rowH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (c.getVisibility() == GONE) continue;
                c.measure(MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int cw = c.getMeasuredWidth(), ch = c.getMeasuredHeight();
                if (x > 0 && x + gapPx + cw > avail) { y += rowH + gapPx; x = 0; rowH = 0; }
                x = x == 0 ? cw : (x + gapPx + cw);
                rowH = Math.max(rowH, ch);
            }
            int totalH = y + rowH + padB;
            setMeasuredDimension(resolveSize(maxW, wSpec), resolveSize(totalH, hSpec));
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int padL = getPaddingLeft(), padR = getPaddingRight(), avail = Math.max(0, (r - l) - padL - padR);
            int x = 0, y = getPaddingTop(), rowH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (c.getVisibility() == GONE) continue;
                int cw = c.getMeasuredWidth(), ch = c.getMeasuredHeight();
                if (x > 0 && x + gapPx + cw > avail) { y += rowH + gapPx; x = 0; rowH = 0; }
                int left = padL + (x == 0 ? 0 : x + gapPx);
                c.layout(left, y, left + cw, y + ch);
                x = left - padL + cw;
                rowH = Math.max(rowH, ch);
            }
        }
    }
}
