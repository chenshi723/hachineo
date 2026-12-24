package ha.chi.neo.ui.files;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.CodeBlockView;

import java.io.File;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 原生文件浏览器（1:1 对齐主力 #files：× / 面包屑 / ↑新建文件新建目录Git刷新 + 过滤/隐藏项/多选/选文件/PDF + 卡片列表 + 底部插入栏）。 */
final class WorkspaceFilesPane extends LinearLayout {
    interface Actions {
        void browse();
        void reload();
        void close();
        void up();
        void code();
        void diff();
        void root(String path);
        default void filter(String query) {}
        default void insertCurrentPath() {}
        default void editCurrentFile() {}
        default void shareCurrentFile() {}
        default void toggleHidden() {}
        default void toggleMulti() {}
        default void pickSystemFile() {}
        default void newFile() {}
        default void newFolder() {}
        default void openGit() {}
        default void openPdfToolbox() {}
        default void openSelected() {}
        default void shareSelected() {}
        default void openSelectedMenu(View anchor) {}
        default void renameSelected() {}
        default void clearSelection() {}
        default void insertSelected() {}
        default void deletePicked() {}
        default void grantStoragePermission() {}
        default void onHostResumeCheck() {}
    }

    private final LinearLayout toolbar, permBanner, docBox, tabs;
    private final WorkspaceFilesChromeHelper chrome;
    private final TextView title, permText, permBtn, previewPath, treeStatus, docStatus;
    private final TextView codeTab, diffTab, refBtn, editBtn, shareBtn;
    private final ImageView close, back, up, newFile, mkdir, git, refresh, permIcon;
    private final WorkspaceFileListView list;
    private final View footDivider;
    private final ScrollView preview;
    private CodeBlockView code;
    private NativeTheme theme;
    private WorkspaceFiles.Document document;
    private boolean previewMode, expanded, permBannerVisible, triedRuntimePerm;
    private int scrollX;
    private final Actions actions;

    WorkspaceFilesPane(Context context, NativeTheme theme, Actions actions,
                       Consumer<WorkspaceFileListView.RowItem> onRow,
                       BiConsumer<WorkspaceFileListView.RowItem, View> onLongPress) {
        super(context);
        this.theme = theme;
        this.actions = actions;
        setOrientation(VERTICAL);
        setClickable(true);
        setFocusableInTouchMode(true);

        toolbar = new LinearLayout(context);
        toolbar.setOrientation(HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(theme.dp(10), theme.dp(4), theme.dp(10), theme.dp(6));
        toolbar.setMinimumHeight(theme.dp(44));
        addView(toolbar, matchWrap());

        chrome = new WorkspaceFilesChromeHelper(context, theme, actions);
        close = icon("ic_close", "关闭", actions::close);
        back = icon("ic_chev_down", "返回文件列表", actions::browse);
        LayoutParams crumbLp = new LayoutParams(0, theme.dp(34), 1f);
        crumbLp.setMarginStart(theme.dp(4));
        crumbLp.setMarginEnd(theme.dp(4));
        toolbar.addView(chrome.crumbsScroll, crumbLp);

        title = text(14.5f, theme.fg);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        LayoutParams titleLp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMarginStart(theme.dp(6));
        titleLp.setMarginEnd(theme.dp(6));
        toolbar.addView(title, titleLp);

        up = icon("ic_arrow_up", "上级目录", actions::up);
        newFile = icon("ic_file_plus", "新建文件", actions::newFile);
        mkdir = icon("ic_folder_plus", "新建文件夹", actions::newFolder);
        git = icon("ic_git_branch", "版本（git）", actions::openGit);
        refresh = icon("ic_refresh", "刷新", actions::reload);

        addView(chrome.toolsWrap, matchWrap());
        addView(chrome.rootsScroll, matchWrap());

        LayoutParams prevCardLp = matchWrap();
        prevCardLp.setMargins(theme.dp(10), 0, theme.dp(10), theme.dp(8));
        addView(chrome.previewCard, prevCardLp);

        permBanner = new LinearLayout(context);
        permBanner.setGravity(Gravity.CENTER_VERTICAL);
        permBanner.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        permBanner.setVisibility(GONE);
        permIcon = new ImageView(context);
        permIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        permIcon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LayoutParams permIconLp = new LayoutParams(theme.dp(16), theme.dp(16));
        permIconLp.setMarginEnd(theme.dp(8));
        permBanner.addView(permIcon, permIconLp);
        permText = text(12f, theme.fg);
        permText.setLineSpacing(theme.dpF(2f), 1f);
        permBanner.addView(permText, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        permBtn = text(12f, theme.tokens.onAccent);
        permBtn.setText(NativeTheme.t("去开启"));
        permBtn.setSingleLine(); permBtn.setGravity(Gravity.CENTER); permBtn.setFocusable(true);
        permBtn.setMinimumHeight(theme.dp(30));
        permBtn.setPadding(theme.dp(10), theme.dp(5), theme.dp(10), theme.dp(5));
        permBtn.setOnClickListener(v -> actions.grantStoragePermission());
        LayoutParams permBtnLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        permBtnLp.setMarginStart(theme.dp(8));
        permBanner.addView(permBtn, permBtnLp);
        LayoutParams permLp = matchWrap();
        permLp.setMargins(theme.dp(10), 0, theme.dp(10), theme.dp(6));
        addView(permBanner, permLp);

        treeStatus = text(12f, theme.fgSub);
        treeStatus.setVisibility(GONE);
        treeStatus.setPadding(theme.dp(12), theme.dp(4), theme.dp(12), theme.dp(6));
        addView(treeStatus, matchWrap());

        list = new WorkspaceFileListView(context, theme, onRow, onLongPress);
        addView(list, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        footDivider = new View(context);
        addView(footDivider, new LayoutParams(LayoutParams.MATCH_PARENT, theme.borderPx(1f)));
        addView(chrome.footer, matchWrap());

        previewPath = text(11.5f, theme.fgSub);
        previewPath.setSingleLine();
        previewPath.setEllipsize(TextUtils.TruncateAt.START);
        previewPath.setPadding(theme.dp(12), 0, theme.dp(12), theme.dp(4));
        addView(previewPath, matchWrap());

        tabs = new LinearLayout(context);
        tabs.setGravity(Gravity.CENTER_VERTICAL);
        tabs.setPadding(theme.dp(12), theme.dp(4), theme.dp(12), theme.dp(4));
        codeTab = tab("代码", actions::code);
        diffTab = tab("改动", actions::diff);
        tabs.addView(new View(context), new LayoutParams(0, 1, 1f));
        refBtn = tab("@引用", actions::insertCurrentPath);
        editBtn = tab("编辑", actions::editCurrentFile);
        shareBtn = tab("分享", actions::shareCurrentFile);
        int compactPad = theme.dp(9);
        for (TextView b : new TextView[] { refBtn, editBtn, shareBtn }) b.setPadding(compactPad, 0, compactPad, 0);
        addView(tabs, matchWrap());

        preview = new ScrollView(context);
        preview.setOverScrollMode(View.OVER_SCROLL_NEVER);
        preview.setFillViewport(true);
        preview.setVerticalScrollBarEnabled(true);
        docBox = new LinearLayout(context);
        docBox.setOrientation(VERTICAL);
        docBox.setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(16));
        preview.addView(docBox, new ViewGroup.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        docStatus = text(12f, theme.fgSub);
        docStatus.setPadding(theme.dp(4), theme.dp(4), theme.dp(4), theme.dp(9));
        docBox.addView(docStatus, matchWrap());
        addView(preview, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        setPreviewMode(false);
        applyTheme(theme);
    }

    private ImageView icon(String glyph, String description, Runnable action) {
        ImageView view = new ImageView(getContext());
        view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = theme.dp(7);
        view.setPadding(pad, pad, pad, pad);
        view.setContentDescription(NativeTheme.t(description));
        view.setTooltipText(NativeTheme.t(description));
        view.setFocusable(true);
        view.setOnClickListener(v -> action.run());
        view.setTag(glyph);
        toolbar.addView(view, new LayoutParams(theme.dp(32), theme.dp(34)));
        return view;
    }

    private TextView text(float sp, int color) {
        TextView view = new TextView(getContext());
        view.setIncludeFontPadding(false);
        view.setTextColor(color);
        view.setTypeface(theme.uiTypeface);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp));
        return view;
    }

    private TextView tab(String key, Runnable action) {
        TextView view = text(13f, theme.fg);
        view.setText(NativeTheme.t(key));
        view.setGravity(Gravity.CENTER);
        view.setPadding(theme.dp(12), 0, theme.dp(12), 0);
        view.setMinimumHeight(theme.dp(36));
        view.setFocusable(true);
        view.setOnClickListener(v -> action.run());
        LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(theme.dp(4));
        tabs.addView(view, lp);
        return view;
    }

    void setInsets(int left, int top, int right, int bottom) {
        if (getPaddingLeft() != left || getPaddingTop() != top || getPaddingRight() != right || getPaddingBottom() != bottom) {
            setPadding(left, top, right, bottom);
        }
    }

    void applyTheme(NativeTheme next) {
        theme = next;
        setBackgroundColor(theme.bg);
        footDivider.setBackgroundColor(theme.tokens.border);
        for (ImageView icon : new ImageView[] { close, back, up, newFile, mkdir, git, refresh }) {
            ThemeIcons.applyTo(icon, (String) icon.getTag(), theme.fgSub);
            icon.setBackground(ripple(theme, 8, 0));
        }
        back.setRotation(getLayoutDirection() == LAYOUT_DIRECTION_RTL ? -90f : 90f);
        title.setTextColor(theme.fg);
        title.setTypeface(theme.uiBoldTypeface);
        for (TextView view : new TextView[] { previewPath, treeStatus, docStatus }) {
            view.setTextColor(theme.fgSub);
            view.setTypeface(theme.uiTypeface);
        }
        for (TextView b : new TextView[] { refBtn, editBtn, shareBtn }) {
            b.setTextColor(theme.fgSub);
            b.setTypeface(theme.uiTypeface);
            b.setBackground(ripple(theme, 8, 0));
        }
        syncTabStyle();
        GradientDrawable permBg = new GradientDrawable();
        permBg.setColor(ThemeTokens.withAlpha(theme.warnColor, theme.dark ? 0x24 : 0x1A));
        permBg.setCornerRadius(theme.dpF(9));
        permBg.setStroke(theme.borderPx(1f), ThemeTokens.withAlpha(theme.warnColor, 0x60));
        permBanner.setBackground(permBg);
        ThemeIcons.applyTo(permIcon, "ic_warn", theme.warnColor);
        permText.setTextColor(theme.fg); permText.setTypeface(theme.uiTypeface);
        permBtn.setTextColor(theme.tokens.onAccent); permBtn.setTypeface(theme.uiBoldTypeface);
        permBtn.setBackground(ripple(theme, 8, theme.accent));
        chrome.applyTheme(theme);
        list.applyTheme(theme);
        if (code != null && document != null) bindCode();
    }

    private void syncTabStyle() {
        for (TextView tab : new TextView[] { codeTab, diffTab }) {
            boolean selected = tab.isSelected();
            tab.setTextColor(selected ? theme.accent : theme.fgSub);
            tab.setTypeface(selected ? theme.uiBoldTypeface : theme.uiTypeface);
            tab.setBackground(ripple(theme, 8, selected ? theme.tokens.navActiveBg : 0));
        }
    }

    void setDirectoryView(String folder, boolean canUp, boolean truncated, List<String> roots,
                          List<WorkspaceFileListView.RowItem> items, String status,
                          WorkspaceFileTree.Row selected, boolean multi, int pickedCount) {
        if (!previewMode) {
            chrome.renderCrumbs(folder, actions::root);
            chrome.renderRoots(roots, actions::root);
            chrome.updateSelectionBar(items.size(), folder, truncated, selected, multi, pickedCount);
        }
        syncStorageBanner(folder);
        up.setEnabled(canUp);
        up.setAlpha(canUp ? 1f : 0.36f);
        treeStatus.setText(status);
        treeStatus.setVisibility(!previewMode && !status.isEmpty() ? VISIBLE : GONE);
        list.submit(items);
    }

    void scrollTreeToTop() { list.toTop(); }
    void setShowHidden(boolean value) { chrome.setHiddenChecked(value); }
    void clearFilter() { chrome.clearFilter(); }
    boolean dismissLocations() { return false; }

    void showTree(String folder) {
        setPreviewMode(false);
        chrome.renderCrumbs(folder, actions::root);
        syncStorageBanner(folder);
        clearDocument();
    }

    void showPreview(String file, boolean diff, WorkspaceFiles.Document next, String status) {
        setPreviewMode(true);
        title.setText(WorkspaceFiles.name(file));
        previewPath.setText(file);
        codeTab.setSelected(!diff);
        diffTab.setSelected(diff);
        syncTabStyle();
        docStatus.setText(status);
        docStatus.setVisibility(status.isEmpty() ? GONE : VISIBLE);
        if (next == null || next.block().code().isEmpty()) {
            clearDocument();
            return;
        }
        if (document == null || !next.block().blockId().equals(document.block().blockId())) {
            scrollX = 0;
            expanded = true;
            preview.scrollTo(0, 0);
        }
        document = next;
        if (code == null) {
            code = new CodeBlockView(getContext(), theme);
            docBox.addView(code, matchWrap());
        }
        bindCode();
    }

    private void bindCode() {
        code.bind(document.block(), theme, scrollX, expanded, x -> scrollX = x,
            next -> expanded = next, null, null);
    }

    private void clearDocument() { if (code != null) docBox.removeView(code); code = null; document = null; }

    private void setPreviewMode(boolean value) {
        previewMode = value;
        int treeVis = value ? GONE : VISIBLE, prevVis = value ? VISIBLE : GONE;
        for (View v : new View[] { close, chrome.crumbsScroll, up, newFile, mkdir, git, chrome.toolsWrap, list, footDivider, chrome.footer }) v.setVisibility(treeVis);
        for (View v : new View[] { back, title, previewPath, tabs, preview }) v.setVisibility(prevVis);
        chrome.rootsScroll.setVisibility(value ? GONE : (chrome.rootsBox.getChildCount() > 0 ? VISIBLE : GONE));
        if (value) chrome.previewCard.setVisibility(GONE);
        permBanner.setVisibility(!value && permBannerVisible ? VISIBLE : GONE);
        treeStatus.setVisibility(!value && treeStatus.length() > 0 ? VISIBLE : GONE);
    }

    static LayoutParams matchWrap() { return new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT); }

    static RippleDrawable ripple(NativeTheme theme, int radiusDp, int baseColor) {
        GradientDrawable mask = new GradientDrawable(), fill = new GradientDrawable();
        mask.setColor(0xffffffff); mask.setCornerRadius(theme.dpF(radiusDp));
        fill.setColor(baseColor); fill.setCornerRadius(theme.dpF(radiusDp));
        return new RippleDrawable(ColorStateList.valueOf(ThemeTokens.withAlpha(theme.fg, 22)), fill, mask);
    }

    void syncStorageBanner(String folder) {
        boolean show = shouldShowStorageBanner(getContext(), folder);
        permBannerVisible = show;
        if (show) permText.setText(storageBannerMessage(getContext()));
        permBanner.setVisibility(!previewMode && show ? VISIBLE : GONE);
    }

    void launchStoragePermission() { if (requestStoragePermission(getContext(), triedRuntimePerm)) triedRuntimePerm = true; }

    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus) actions.onHostResumeCheck();
    }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) actions.onHostResumeCheck();
    }

    static String externalStorageRoot() {
        try { File ext = Environment.getExternalStorageDirectory(); return ext != null ? ext.getPath() : ""; }
        catch (RuntimeException ignored) { return ""; /* 无外部存储根时回退内置路径表 */ }
    }
    static boolean needsAllFilesAccessMode(Context ctx) { return WorkspaceFiles.needsAllFilesAccessMode(Build.VERSION.SDK_INT, targetSdk(ctx)); }

    static boolean hasFullExternalStorageAccess(Context ctx) {
        int sdk = Build.VERSION.SDK_INT;
        boolean extMgr = sdk >= 30 && Environment.isExternalStorageManager();
        boolean read = ctx != null && ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        return WorkspaceFiles.hasFullExternalStorageAccess(sdk, targetSdk(ctx), extMgr, read);
    }
    static boolean shouldShowStorageBanner(Context ctx, String path) {
        return WorkspaceFiles.isExternalSharedPath(path, externalStorageRoot()) && !hasFullExternalStorageAccess(ctx);
    }
    static String storageBannerMessage(Context ctx) {
        return needsAllFilesAccessMode(ctx)
            ? NativeTheme.t("未授予「所有文件访问」权限，系统会隐藏共享存储里的部分文件，导致子目录可能显示为空。")
            : NativeTheme.t("未授予存储读取权限，共享存储里的文件和子目录可能显示为空。");
    }

    static boolean requestStoragePermission(Context ctx, boolean triedRuntime) {
        if (ctx == null) return false;
        String pkg = ctx.getPackageName();
        if (needsAllFilesAccessMode(ctx)) {
            if (!startSettingsIntent(ctx, new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + pkg)))
                && !startSettingsIntent(ctx, new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))) {
                startSettingsIntent(ctx, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg)));
            }
            return false;
        }
        Activity act = unwrapActivity(ctx);
        if (act != null && !act.isFinishing() && !act.isDestroyed()
            && (!triedRuntime || act.shouldShowRequestPermissionRationale(Manifest.permission.READ_EXTERNAL_STORAGE))) {
            try {
                act.requestPermissions(new String[] { Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE }, 3);
                return true;
            } catch (RuntimeException ignored) { /* 窗口暂不可弹窗时回退应用详情页 */ }
        }
        startSettingsIntent(ctx, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg)));
        return false;
    }

    private static int targetSdk(Context ctx) {
        return ctx != null && ctx.getApplicationInfo() != null ? ctx.getApplicationInfo().targetSdkVersion : Build.VERSION.SDK_INT;
    }
    private static Activity unwrapActivity(Context ctx) {
        Context cur = ctx;
        while (cur instanceof ContextWrapper cw && !(cur instanceof Activity)) cur = cw.getBaseContext();
        return cur instanceof Activity act ? act : null;
    }
    private static boolean startSettingsIntent(Context ctx, Intent intent) {
        try {
            Activity act = unwrapActivity(ctx);
            if (act != null) { act.startActivity(intent); return true; }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(intent); return true;
        } catch (Exception ignored) { return false; /* 机型缺少该设置页时尝试下一兜底项 */ }
    }
}
