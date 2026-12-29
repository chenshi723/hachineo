package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsProviderModels;
import ha.chi.neo.ui.model.UiPrefsCodec;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.ParallelNet;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** 原生设置「Antigravity 行为」分类页（catId = "claude"）：权限模式、外链图保护、压缩线只读摘要、空闲压缩、串行附加目录与安全模式。 */
public final class BehaviorSettingsPane extends FrameLayout implements SettingsCatPane {
    public static final String AUTO_COMPACT_TARGET_CAT = "provider";
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final Map<String, String> PERM_OPT_KEYS = Map.of(
        "default", "default · 逐项确认（默认）", "acceptEdits", "acceptEdits · 自动接受编辑", "plan", "plan · 只出计划不执行",
        "auto", "auto · 自动判断", "dontAsk", "dontAsk · 不询问（要确认的一律拒绝）", "bypassPermissions", "bypassPermissions · 全部放行");
    private static final Map<String, String> PERM_SHORT_KEYS = Map.of(
        "default", "逐项确认", "acceptEdits", "自动接受编辑", "plan", "只做计划",
        "auto", "自动判断", "dontAsk", "不询问", "bypassPermissions", "全部放行");

    private final Context appCtx;
    private final SettingsHost host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> { Thread th = new Thread(r, "hachineo-set-claude"); th.setDaemon(true); return th; });
    private final ScrollView scrollView;
    private final PageShellKit.CardList card;
    private final FormControlsKit.SettingRow permRow, extImgRow, compactRow, idleRow, safeRow;
    private final FormControlsKit.SettingRow[] allRows;
    private final NoGuardUnlockHelper noGuardHelper;
    private final FormControlsKit.SettingBlock dirBlock;
    private final LinearLayout permPickerBtn, dirListBox, dirAddRow;
    private final TextView headingView, permValueView, compactValueView, compactJumpBtn, dirToggleBtn, dirAddBtn;
    private final ImageView permChevView;
    private final GradientDrawable permBtnBg = new GradientDrawable(), dirInputBg = new GradientDrawable();
    private final FormControlsKit.ToggleSwitch extImgSwitch, idleSwitch, safeSwitch;
    private final EditText dirInput;
    private final AtomicInteger saveGen = new AtomicInteger(0), pendingSaves = new AtomicInteger(0), idleGen = new AtomicInteger(0), safeSeq = new AtomicInteger(0), safeInFlight = new AtomicInteger(0);
    private NativeTheme theme;
    private volatile SettingsDeviceModels.CoreSettings settings = SettingsDeviceModels.CoreSettings.DEFAULT;
    private String effectivePermMode = "default";
    private boolean safeMode, dirsExpanded, dirFocused, needsReloadAfterSaves;
    private volatile boolean destroyed;
    private int activeVisit;
    private FormControlsKit.GoldenDialog permDialog, dangerDialog;
    private final UiPrefsStore.Listener prefListener = (key, val) -> { if (!destroyed && "cc.ui".equals(key)) syncExtImgFromStore(); };

    public BehaviorSettingsPane(Context ctx, NativeTheme theme, SettingsHost host) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx; this.theme = theme; this.host = host;
        scrollView = new ScrollView(ctx); scrollView.setOverScrollMode(OVER_SCROLL_NEVER);
        scrollView.setFillViewport(true); scrollView.setClipChildren(false); scrollView.setClipToPadding(false);
        LinearLayout wrap = new LinearLayout(ctx); wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setClipChildren(false); wrap.setClipToPadding(false);
        wrap.setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(28));
        headingView = makeTv(ctx, theme, 17f, true, theme.fg);
        wrap.addView(headingView, lp(MP, WC, 0, 0, 0, theme.dp(10)));
        card = new PageShellKit.CardList(ctx, theme); card.setContentPaddingDp(14, 2);

        permPickerBtn = hRow(ctx); permPickerBtn.setClickable(true); permPickerBtn.setFocusable(true);
        permPickerBtn.setStateListAnimator(null); permPickerBtn.setBackground(permBtnBg);
        permValueView = makeTv(ctx, theme, 13.5f, false, theme.fg);
        permValueView.setSingleLine(true); permValueView.setEllipsize(TextUtils.TruncateAt.END);
        permPickerBtn.addView(permValueView, new LinearLayout.LayoutParams(0, WC, 1f));
        permChevView = new ImageView(ctx); permChevView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        permPickerBtn.addView(permChevView, lp(theme.dp(16), theme.dp(16), theme.dp(8), 0, 0, 0));
        permPickerBtn.setOnClickListener(v -> showPermPickerDialog());
        permRow = addRow(ctx, permPickerBtn, true);
        noGuardHelper = new NoGuardUnlockHelper(ctx, appCtx, theme, host, () -> safeMode, () -> destroyed, () -> activeVisit, this::submitIo, mainHandler);
        card.addRow(noGuardHelper.blockView());
        extImgSwitch = makeSwitch(ctx, this::onExtImgChanged); extImgRow = addRow(ctx, extImgSwitch, false);

        LinearLayout compactBox = hRow(ctx);
        compactValueView = makeTv(ctx, theme, 13f, true, theme.fgMuted);
        compactValueView.setSingleLine(true); compactValueView.setEllipsize(TextUtils.TruncateAt.END);
        compactValueView.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        compactJumpBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, () -> openAutoCompactSettings(host));
        compactBox.addView(compactValueView, new LinearLayout.LayoutParams(WC, WC, 1f));
        compactBox.addView(compactJumpBtn, lp(WC, WC, theme.dp(8), 0, 0, 0));
        compactRow = addRow(ctx, compactBox, true);
        idleSwitch = makeSwitch(ctx, this::onIdleCompactionChanged); idleRow = addRow(ctx, idleSwitch, true);
        dirBlock = new FormControlsKit.SettingBlock(ctx, theme, "", "");
        dirBlock.headerRow().setClampDescription(true);
        dirToggleBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, () -> { dirsExpanded = !dirsExpanded; syncDirExpansion(); });
        dirBlock.headerRow().setControl(dirToggleBtn); dirBlock.headerRow().setCompactControl(true);
        dirListBox = new LinearLayout(ctx); dirListBox.setOrientation(LinearLayout.VERTICAL); dirBlock.addBodyView(dirListBox);
        dirAddRow = hRow(ctx); dirAddRow.setPadding(0, theme.dp(8), 0, 0);
        dirInput = makeInput(ctx, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, dirInputBg,
            f -> { dirFocused = f; styleInputBg(dirInputBg, f); }, this::onAddDirClicked);
        dirAddBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "primary", true, this::onAddDirClicked);
        dirAddRow.addView(dirInput, new LinearLayout.LayoutParams(0, WC, 1f));
        dirAddRow.addView(dirAddBtn, lp(WC, WC, theme.dp(8), 0, 0, 0));
        dirBlock.addBodyView(dirAddRow); card.addRow(dirBlock);
        safeSwitch = makeSwitch(ctx, this::onSafeModeChanged); safeRow = addRow(ctx, safeSwitch, true);
        allRows = new FormControlsKit.SettingRow[] { permRow, extImgRow, compactRow, idleRow, safeRow };
        wrap.addView(card, new LinearLayout.LayoutParams(MP, WC));
        scrollView.addView(wrap, new ViewGroup.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));
        UiPrefsStore.addListener(prefListener);
        refreshTexts(); syncDirExpansion(); syncExtImgFromStore(); applyTheme(theme);
    }

    private FormControlsKit.ToggleSwitch makeSwitch(Context ctx, Consumer<Boolean> cb) {
        FormControlsKit.ToggleSwitch sw = new FormControlsKit.ToggleSwitch(ctx, theme); sw.setOnCheckedChange(cb); return sw;
    }
    private FormControlsKit.SettingRow addRow(Context ctx, View ctrl, boolean clamp) {
        FormControlsKit.SettingRow r = new FormControlsKit.SettingRow(ctx, theme, "", "", ctrl);
        if (clamp) r.setClampDescription(true);
        card.addRow(r); return r;
    }

    @Override public String catId() { return "claude"; }
    @Override public View asView() { return this; }
    @Override public void onEnter(int visitToken, boolean triggerAction, boolean focusTarget) {
        if (!destroyed) { activeVisit = visitToken; scrollView.scrollTo(0, 0); syncExtImgFromStore(); loadRemoteState(visitToken); }
    }
    @Override public void onLeave() { dismissDialogs(); noGuardHelper.onLeave(); }
    @Override public void onResume(int visitToken) { if (!destroyed) { activeVisit = visitToken; syncExtImgFromStore(); loadRemoteState(visitToken); } }
    @Override public boolean onBackPressed() {
        if (noGuardHelper.onBackPressed()) return true;
        if (dangerDialog != null && dangerDialog.isShowing()) { dangerDialog.dismiss(); return true; }
        if (permDialog != null && permDialog.isShowing()) { permDialog.dismiss(); return true; }
        return false;
    }
    @Override public void onLanguageChanged() { refreshTexts(); renderDirs(); }
    @Override public void destroy() {
        destroyed = true; UiPrefsStore.removeListener(prefListener); dismissDialogs(); noGuardHelper.destroy();
        mainHandler.removeCallbacksAndMessages(null); io.shutdownNow();
    }
    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next; styleTv(headingView, next, 17f, true, next.fg); card.applyTheme(next);
        for (FormControlsKit.SettingRow r : allRows) r.applyTheme(next);
        noGuardHelper.applyTheme(next); dirBlock.applyTheme(next); extImgSwitch.applyTheme(next); idleSwitch.applyTheme(next); safeSwitch.applyTheme(next);
        permPickerBtn.setPadding(next.dp(12), next.dp(8), next.dp(10), next.dp(8)); styleInputBg(permBtnBg, false);
        styleTv(permValueView, next, 13.5f, false, "bypassPermissions".equals(effectivePermMode) ? next.errColor : next.fg);
        ThemeIcons.applyTo(permChevView, "ic_chev_down", next.fgSub);
        styleTv(compactValueView, next, 13f, true, settings.autoCompactWindow() > 0 ? next.fg : next.fgMuted);
        styleEditText(dirInput, next, dirInputBg, dirFocused);
        PageShellKit.StyledButton.styleButton(compactJumpBtn, next, "ghost", true);
        PageShellKit.StyledButton.styleButton(dirToggleBtn, next, "ghost", true);
        PageShellKit.StyledButton.styleButton(dirAddBtn, next, "primary", true);
        compactRow.setDescription(FormControlsKit.RichInlineText.parse(next, NativeTheme.t("用量逼近这个值时自动摘要历史。留空即不干预；也可在输入框打 <code>/autocompact &lt;n&gt;k</code>。")));
        renderDirs();
    }

    private void refreshTexts() {
        headingView.setText(NativeTheme.isCodex() ? NativeTheme.t("Codex 行为") : NativeTheme.t("Antigravity 行为"));
        permRow.setTitle(NativeTheme.t("权限模式"));
        permRow.setDescription(NativeTheme.isCodex() ? NativeTheme.t("默认逐项确认，与官方 Codex 一致：改文件、跑命令前会在对话里问你。全部放行意味着 Codex 不问你就能删文件、跑任意命令。也可以点输入框下方的权限标签随时切换。") : NativeTheme.t("默认逐项确认，与官方 agy 一致：改文件、跑命令前会在对话里问你。全部放行意味着 Antigravity 不问你就能删文件、跑任意命令。也可以点输入框下方的权限标签随时切换。"));
        permValueView.setText(permOptionLabel(effectivePermMode));
        noGuardHelper.refreshTexts();
        setRow(extImgRow, "外链图片点一下才加载", "md 文件里引用的网络图片先显示成按钮，点了才去请求，对方服务器看不到你何时在读");
        compactRow.setTitle(NativeTheme.t("自动压缩窗口（token）"));
        compactRow.setDescription(FormControlsKit.RichInlineText.parse(theme,
            NativeTheme.t("用量逼近这个值时自动摘要历史。留空即不干预；也可在输入框打 <code>/autocompact &lt;n&gt;k</code>。")));
        compactJumpBtn.setText(NativeTheme.t("接口与型号"));
        paintAutoCompactSummary();
        setRow(idleRow, "空闲压缩", "超 20 万 token 的长会话闲置约 54 分钟自动压缩，减少续聊延迟与 token 消耗。");
        setRow(dirBlock.headerRow(), "附加目录", "通过 additionalDirectories 允许读写工作区外的目录，同时作为文件浏览器快捷入口。");
        dirInput.setHint(NativeTheme.t("/sdcard/某个目录")); dirAddBtn.setText(NativeTheme.t("添加"));
        setRow(safeRow, "安全模式", "将权限临时降回默认确认，并停用内置设备工具与自定义指令展开，不改本地文件，关闭即恢复。");
    }

    /** 只读自动压缩摘要文本格式化（纯 JVM 可测，不暴露重复写入口）。 */
    public static String formatAutoCompactSummary(int autoCompactWindow, String defaultLabel) {
        return autoCompactWindow > 0 ? SettingsProviderModels.AutoCompactMath.formatCompactWithExact(autoCompactWindow) : (defaultLabel == null ? "" : defaultLabel);
    }
    /** 跳转到「接口与型号」统一编辑自动压缩线。 */
    public static void openAutoCompactSettings(SettingsHost host) { if (host != null) host.switchCategory(AUTO_COMPACT_TARGET_CAT); }
    private static void setRow(FormControlsKit.SettingRow r, String tKey, String dKey) { r.setTitle(NativeTheme.t(tKey)); r.setDescription(NativeTheme.t(dKey)); }
    private void loadRemoteState(int visit) {
        submitIo(() -> {
            int gen = saveGen.get(), sSeq = safeSeq.get(), ngSeq = noGuardHelper.currentSeq();
            var pair = ParallelNet.pair(
                () -> SettingsCoreClient.fetchSettings(appCtx), () -> new SettingsCoreClient.SettingsResult(false, null, "?"),
                () -> SettingsOpsClient.fetchRuntimeStatus(appCtx), () -> new SettingsOpsClient.RuntimeStatusResult(false, null, "?"));
            SettingsCoreClient.SettingsResult sr = pair.first();
            SettingsOpsClient.RuntimeStatusResult st = pair.second();
            if (destroyed) return;
            mainHandler.post(() -> {
                if (destroyed || !host.isCatVisible("claude", visit)) return;
                boolean safeApplied = false;
                if (st.ok() && st.status() != null) {
                    if (safeInFlight.get() == 0 && sSeq == safeSeq.get()) {
                        safeMode = st.status().safeMode(); if (safeSwitch.isChecked() != safeMode) safeSwitch.setChecked(safeMode, false); safeApplied = true;
                    }
                    noGuardHelper.applyRemote(st.status().noGuard(), safeMode, ngSeq);
                }
                if (pendingSaves.get() > 0) { needsReloadAfterSaves = true; return; }
                if (gen != saveGen.get()) { loadRemoteState(visit); return; }
                if (sr.ok() && sr.settings() != null) {
                    settings = sr.settings();
                    effectivePermMode = NoGuardUnlockHelper.clampSafePerm(settings.permissionMode(), safeMode);
                    paintSettingsControls();
                } else if (safeApplied) {
                    effectivePermMode = NoGuardUnlockHelper.clampSafePerm(settings.permissionMode(), safeMode);
                    paintSettingsControls();
                }
            });
        });
    }

    private void paintSettingsControls() {
        permValueView.setText(permOptionLabel(effectivePermMode));
        permValueView.setTextColor("bypassPermissions".equals(effectivePermMode) ? theme.errColor : theme.fg);
        paintAutoCompactSummary(); idleSwitch.setChecked(settings.idleCompaction(), false); renderDirs();
    }
    private void paintAutoCompactSummary() {
        compactValueView.setText(formatAutoCompactSummary(settings.autoCompactWindow(), UiCopy.defaultLabel()));
        compactValueView.setTextColor(settings.autoCompactWindow() > 0 ? theme.fg : theme.fgMuted);
    }
    private void showPermPickerDialog() {
        if (destroyed) return;
        dismissDialogs();
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(getContext(), theme, NativeTheme.t("切换权限模式"));
        permDialog = dlg;
        for (String mode : SettingsDeviceModels.PERM_MODES) {
            boolean active = mode.equals(effectivePermMode), danger = "bypassPermissions".equals(mode);
            LinearLayout row = hRow(getContext()); row.setClickable(true); row.setFocusable(true);
            row.setPadding(theme.dp(12), theme.dp(11), theme.dp(12), theme.dp(11));
            GradientDrawable rbg = new GradientDrawable();
            rbg.setCornerRadius(theme.dpF(10f));
            rbg.setColor(active ? ThemeTokens.withAlpha(danger ? theme.errColor : theme.accent, theme.dark ? 0x2E : 0x1A) : 0);
            row.setBackground(rbg);
            TextView tv = makeTv(getContext(), theme, 14f, active, danger ? theme.errColor : theme.fg);
            tv.setText(permOptionLabel(mode)); row.addView(tv, new LinearLayout.LayoutParams(0, WC, 1f));
            if (active) {
                ImageView ck = new ImageView(getContext());
                ThemeIcons.applyTo(ck, "ic_check", danger ? theme.errColor : theme.accent);
                row.addView(ck, lp(theme.dp(18), theme.dp(18), theme.dp(8), 0, 0, 0));
            }
            row.setOnClickListener(v -> {
                dlg.dismiss();
                if ("bypassPermissions".equals(mode) && "bypassPermissions".equals(effectivePermMode)) return;
                if ("bypassPermissions".equals(mode)) showBypassDangerConfirm();
                else applyPermMode(mode);
            });
            dlg.body().addView(row, new LinearLayout.LayoutParams(MP, WC));
        }
        dlg.setOnDismiss(() -> { if (permDialog == dlg) permDialog = null; }); dlg.show();
    }
    private void showBypassDangerConfirm() {
        dismissDialogs();
        dangerDialog = NoGuardUnlockHelper.showBypassDangerConfirm(getContext(), theme,
            () -> applyPermMode("bypassPermissions"), () -> dangerDialog = null);
    }
    private void applyPermMode(String mode) {
        int visit = activeVisit; saveGen.incrementAndGet(); pendingSaves.incrementAndGet(); permPickerBtn.setEnabled(false);
        if (!submitIo(() -> {
            NativeActionClient.PermModeResult res = NativeActionClient.setPermMode(appCtx, mode);
            mainHandler.post(() -> {
                if (destroyed) return;
                try {
                    permPickerBtn.setEnabled(true);
                    if (!res.ok()) { paintSettingsControls(); toastIfVisible(visit, res.error().isEmpty() ? UiCopy.saveFailed() : res.error()); return; }
                    effectivePermMode = res.mode().isEmpty() ? mode : res.mode();
                    settings = NoGuardUnlockHelper.withPermissionMode(settings, res.wanted().isEmpty() ? effectivePermMode : res.wanted());
                    paintSettingsControls(); host.onDataMutated("/api/perm/mode"); host.onDataMutated("/api/settings");
                    if (!effectivePermMode.equals(mode)) toastIfVisible(visit, NativeTheme.t("安全模式下不问人的几档不生效，现在是「逐项确认」"));
                    else if (!res.saved()) toastIfVisible(visit, NativeTheme.t("设置没保存上，重启后会回到原来的权限模式"));
                    else toastIfVisible(visit, NativeTheme.f(res.live() ? "已切到「{0}」，这一轮当场生效" : "已切到「{0}」", permShortLabel(effectivePermMode)));
                } finally { onSaveSettled(); }
            });
        })) { permPickerBtn.setEnabled(true); onSaveSettled(); }
    }
    private void syncExtImgFromStore() {
        boolean want = !"auto".equals(MiniJson.str(UiPrefsCodec.parseUiMap(UiPrefsStore.getUiJson(appCtx)), "extImg", ""));
        if (extImgSwitch.isChecked() != want) extImgSwitch.setChecked(want, false);
    }
    private void onExtImgChanged(boolean checked) {
        Object val = checked ? null : "auto";
        UiPrefsStore.updateUiField(appCtx, "extImg", val); host.onUiPrefChanged("extImg", val);
        int visit = activeVisit;
        submitIo(() -> {
            Map<String, Object> patch = new LinkedHashMap<>(); patch.put("extImg", val);
            SettingsCoreClient.UiPrefsResult res = SettingsCoreClient.saveUiPrefs(appCtx, patch);
            if (!res.ok() && !destroyed) mainHandler.post(() -> toastIfVisible(visit, UiCopy.saveFailed(res.error())));
        });
    }
    private void onIdleCompactionChanged(boolean checked) {
        int myKeyGen = idleGen.incrementAndGet();
        runSaveTask(() -> SettingsCoreClient.saveSettings(appCtx, Map.of("idleCompaction", checked)), this::paintSettingsControls,
            () -> { if (idleGen.get() == myKeyGen) idleSwitch.setChecked(settings.idleCompaction(), false); });
    }
    private void onAddDirClicked() {
        String raw = dirInput.getText() == null ? "" : dirInput.getText().toString().trim();
        if (!raw.isEmpty()) enqueueDirMutation(base -> { List<String> n = new ArrayList<>(base); if (!n.contains(raw)) n.add(raw); return n; }, raw);
    }
    /** 串行化附加目录增删（单线程队列：先读网关最新 addDirs 再整组替换，防连点竞态覆盖）。 */
    private void enqueueDirMutation(UnaryOperator<List<String>> transform, String clearIfMatches) {
        runSaveTask(() -> {
            List<String> base = settings.addDirs();
            SettingsCoreClient.SettingsResult fresh = SettingsCoreClient.fetchSettings(appCtx);
            if (fresh.ok() && fresh.settings() != null) base = fresh.settings().addDirs();
            return SettingsCoreClient.saveSettings(appCtx, Map.of("addDirs", transform.apply(base)));
        }, () -> {
            String cur = dirInput.getText() == null ? "" : dirInput.getText().toString().trim();
            if (clearIfMatches != null && clearIfMatches.equals(cur)) dirInput.setText("");
            renderDirs();
        }, null);
    }
    private void runSaveTask(Supplier<SettingsCoreClient.SettingsResult> work, Runnable onOk, Runnable onErr) {
        int visit = activeVisit; saveGen.incrementAndGet(); pendingSaves.incrementAndGet();
        if (!submitIo(() -> {
            SettingsCoreClient.SettingsResult res = work.get();
            mainHandler.post(() -> {
                if (destroyed) return;
                try {
                    if (res.ok() && res.settings() != null) {
                        settings = res.settings(); if (onOk != null) onOk.run();
                        host.onDataMutated("/api/settings"); toastIfVisible(visit, UiCopy.saved());
                    } else {
                        if (onErr != null) onErr.run();
                        toastIfVisible(visit, res.error().isEmpty() ? UiCopy.saveFailed() : res.error());
                    }
                } finally { onSaveSettled(); }
            });
        })) onSaveSettled();
    }
    private void onSaveSettled() {
        if (pendingSaves.decrementAndGet() == 0 && needsReloadAfterSaves && !destroyed) {
            needsReloadAfterSaves = false; if (host.isCatVisible("claude", activeVisit)) loadRemoteState(activeVisit);
        }
    }
    private void syncDirExpansion() { int vis = dirsExpanded ? VISIBLE : GONE; dirListBox.setVisibility(vis); dirAddRow.setVisibility(vis); }
    private void renderDirs() {
        List<String> dirs = settings.addDirs();
        dirToggleBtn.setText(NativeTheme.f("{0} 个", dirs.size()));
        dirListBox.removeAllViews();
        if (dirs.isEmpty()) {
            TextView empty = makeTv(getContext(), theme, 12.5f, false, theme.fgMuted);
            empty.setText(NativeTheme.t("（没有附加目录）")); empty.setPadding(0, theme.dp(4), 0, theme.dp(4));
            dirListBox.addView(empty, new LinearLayout.LayoutParams(MP, WC)); return;
        }
        for (String dir : dirs) {
            LinearLayout row = hRow(getContext()); row.setPadding(0, theme.dp(6), 0, theme.dp(6));
            TextView pathTv = makeTv(getContext(), theme, 13f, false, theme.fg); pathTv.setTypeface(theme.monoTypeface); pathTv.setText(dir);
            row.addView(pathTv, new LinearLayout.LayoutParams(0, WC, 1f));
            TextView rmBtn = PageShellKit.StyledButton.makeButton(getContext(), theme, NativeTheme.t("移除"), "ghost", true, () ->
                enqueueDirMutation(base -> { List<String> n = new ArrayList<>(base.size()); for (String d : base) if (!dir.equals(d)) n.add(d); return n; }, null));
            row.addView(rmBtn, lp(WC, WC, theme.dp(8), 0, 0, 0)); dirListBox.addView(row, new LinearLayout.LayoutParams(MP, WC));
        }
    }
    private void onSafeModeChanged(boolean on) {
        int my = safeSeq.incrementAndGet(), visit = activeVisit; safeInFlight.incrementAndGet(); safeSwitch.setEnabled(false);
        if (!submitIo(() -> {
            SettingsCoreClient.SafeModeResult res = SettingsCoreClient.setSafeMode(appCtx, on);
            mainHandler.post(() -> {
                if (destroyed) return;
                safeInFlight.decrementAndGet();
                if (my == safeSeq.get()) safeSwitch.setEnabled(true);
                if (my != safeSeq.get()) return;
                if (!res.ok()) { safeSwitch.setChecked(safeMode, false); toastIfVisible(visit, res.error().isEmpty() ? UiCopy.saveFailed() : res.error()); return; }
                safeMode = res.safeMode(); safeSwitch.setChecked(safeMode, false); noGuardHelper.onSafeModeChanged(safeMode);
                effectivePermMode = NoGuardUnlockHelper.clampSafePerm(settings.permissionMode(), safeMode); paintSettingsControls();
                host.onDataMutated("/api/safe-mode"); host.onDataMutated("/api/perm/mode");
                toastIfVisible(visit, NativeTheme.t(safeMode ? "已进入安全模式，下一条消息生效" : "已退出安全模式，下一条消息生效"));
            });
        })) { safeInFlight.decrementAndGet(); safeSwitch.setEnabled(true); }
    }

    private void toastIfVisible(int visit, String msg) { if (!destroyed && host.isCatVisible("claude", visit) && msg != null && !msg.isEmpty()) host.toast(msg); }
    private void dismissDialogs() {
        if (dangerDialog != null && dangerDialog.isShowing()) dangerDialog.dismiss();
        if (permDialog != null && permDialog.isShowing()) permDialog.dismiss();
        dangerDialog = null; permDialog = null;
    }
    private boolean submitIo(Runnable task) {
        if (destroyed) return false;
        try { io.execute(task); return true; } catch (RejectedExecutionException ignored) { /* 销毁过程中忽略新任务 */ return false; }
    }
    private void styleInputBg(GradientDrawable bg, boolean focused) {
        SkinRules r = theme.tokens.rules; bg.setColor(SkinPageMetrics.inputBgColor(theme.tokens, theme.dark));
        bg.setCornerRadius(theme.dpF(r.isSoftTonal() ? 12f : 9f));
        int sw = theme.borderPx(focused ? 1.5f : (r.isSoftTonal() ? 0f : 1f));
        bg.setStroke(sw, sw > 0 ? (focused ? theme.accent : theme.border) : 0);
    }
    private void styleEditText(EditText et, NativeTheme t, GradientDrawable bg, boolean focused) {
        styleInputBg(bg, focused); et.setPadding(t.dp(10), t.dp(7), t.dp(10), t.dp(7));
        et.setTextColor(t.fg); et.setHintTextColor(t.fgMuted);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(13.5f)); et.setTypeface(t.uiTypeface); FormControlsKit.applyAccentCursor(et, t);
    }
    private static EditText makeInput(Context ctx, int inputType, GradientDrawable bg, Consumer<Boolean> onFocus, Runnable onDone) {
        EditText et = new EditText(ctx); et.setSingleLine(true); et.setIncludeFontPadding(false); et.setInputType(inputType);
        et.setImeOptions(EditorInfo.IME_ACTION_DONE); et.setBackground(bg); et.setOnFocusChangeListener((v, has) -> onFocus.accept(has));
        et.setOnEditorActionListener((v, act, ev) -> { if (act != EditorInfo.IME_ACTION_DONE) return false; onDone.run(); return true; });
        return et;
    }
    private static LinearLayout hRow(Context ctx) {
        LinearLayout l = new LinearLayout(ctx); l.setOrientation(LinearLayout.HORIZONTAL); l.setGravity(Gravity.CENTER_VERTICAL); return l;
    }
    private static String permOptionLabel(String m) { return NativeTheme.t(PERM_OPT_KEYS.getOrDefault(m == null ? "default" : m, PERM_OPT_KEYS.get("default"))); }
    private static String permShortLabel(String m) { return NativeTheme.t(PERM_SHORT_KEYS.getOrDefault(m == null ? "default" : m, PERM_SHORT_KEYS.get("default"))); }
    private static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col) {
        TextView tv = new TextView(ctx); tv.setIncludeFontPadding(false); styleTv(tv, t, sp, bold, col); return tv;
    }
    private static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        tv.setTextColor(col);
    }
    private static LinearLayout.LayoutParams lp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMarginStart(ms); p.topMargin = mt; p.setMarginEnd(me); p.bottomMargin = mb;
        return p;
    }
}
