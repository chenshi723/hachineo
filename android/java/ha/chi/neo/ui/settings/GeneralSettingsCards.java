package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.Outline;
import android.graphics.drawable.GradientDrawable;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.model.UiPrefsCodec;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** {@link GeneralSettingsPane} 的 5 组设置卡片构建、多语言文案同步与主题刷新辅助。 */
final class GeneralSettingsCards {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    interface Actions {
        void openLanguagePicker();
        void startAvatarPick();
        void onProfileNameFocusLost();
        void commitNickname();
        void resetProfile();
        void saveWebTheme(ThemePrefs next);
        void openAccentPicker();
        void applyAccentHex(String key);
        void openFontPicker(String slot);
        void applyFontSlot(String slot, String val);
        void startFontImport(String slotKey);
        void commitMsgActs(SettingsGeneralModels.MsgActsConfig next);
        void commitTopbar(SettingsGeneralModels.TopbarConfig next);
        void openEnterKeyPicker();
    }

    private final Context ctx, appCtx;
    private final SettingsHost host;
    private final Actions act;
    final PageShellKit.SectionHeader header;
    final List<PageShellKit.CardList> cards = new ArrayList<>(5);
    final List<FormControlsKit.SettingRow> settingRows = new ArrayList<>(12);
    final List<FormControlsKit.SettingBlock> settingBlocks = new ArrayList<>(4);
    final List<FormControlsKit.SegmentedBar> segBars = new ArrayList<>(7);
    final List<TextView> ghostBtns = new ArrayList<>(9);
    final List<GeneralSettingsHelper.AccentSwatch> accentSwatches = new ArrayList<>(10);
    final GradientDrawable avatarBg = new GradientDrawable(), profileNameBg = new GradientDrawable();

    FormControlsKit.SettingRow langRow, skinRow, modeRow, accentRow, uiFontRow, readFontRow, fsRow, motionRow, foldRow, enterRow, anonStatsRow;
    FormControlsKit.SettingBlock profileBlock, fontsBlock, msgActsBlock, topbarBlock;
    FormControlsKit.SegmentedBar skinSeg, modeSeg, uiFontSeg, readFontSeg, fsSeg, motionSeg, foldSeg, anonStatsSeg;
    TextView langBtn, avatarInitialTv, pickAvatarBtn, resetProfileBtn, importFontBtn, msgActsResetBtn, topbarResetBtn, enterBtn;
    FrameLayout avatarBox;
    ImageView avatarIv;
    EditText profileNameEdit;
    GeneralDialogsHelper.WrapRow accentWrap;
    LinearLayout fontsListBox, msgActsBox;
    TopbarReorderWidget topbarWidget;
    GeneralSurfaceTuneHelper surfaceTune;
    private NativeTheme theme;

    GeneralSettingsCards(Context ctx, Context appCtx, NativeTheme theme, SettingsHost host, LinearLayout root, Actions act) {
        this.ctx = ctx;
        this.appCtx = appCtx;
        this.theme = theme;
        this.host = host;
        this.act = act;
        header = new PageShellKit.SectionHeader(ctx, theme, "ic_set_general", theme.accent, "", null);
        ((LinearLayout.LayoutParams) header.getLayoutParams()).topMargin = theme.dp(4);
        root.addView(header);
        buildProfileCard(root);
        buildAppearanceCard(root);
        buildTypographyCard(root);
        buildChromeCard(root);
        buildInteractionCard(root);
        if (NativeHostBridge.isCodex()) buildPrivacyCard(root);
    }

    void applyTheme(NativeTheme nextTheme) {
        theme = nextTheme;
        header.setIcon("ic_set_general", theme.accent);
        header.applyTheme(theme);
        for (PageShellKit.CardList c : cards) c.applyTheme(theme);
        for (FormControlsKit.SettingRow r : settingRows) r.applyTheme(theme);
        for (FormControlsKit.SettingBlock b : settingBlocks) b.applyTheme(theme);
        for (FormControlsKit.SegmentedBar s : segBars) s.applyTheme(theme);
        for (TextView b : ghostBtns) PageShellKit.StyledButton.styleButton(b, theme, "ghost", true);
        GeneralSettingsHelper.styleProfile(theme, avatarBg, avatarIv, avatarInitialTv, profileNameBg, profileNameEdit);
        if (surfaceTune != null) surfaceTune.applyTheme(theme);
        topbarWidget.applyTheme(theme);
    }

    void syncLabels() {
        header.setTitle(NativeTheme.t("通用"));
        GeneralSettingsHelper.setRowCopy(langRow, "语言", null);
        GeneralSettingsHelper.setRowCopy(profileBlock.headerRow(), "头像与昵称", "显示在侧栏左下角；导出使用月报时也会印上");
        avatarBox.setContentDescription(NativeTheme.t("换头像"));
        pickAvatarBtn.setText(NativeTheme.t("换头像"));
        resetProfileBtn.setText(NativeTheme.t("还原"));
        profileNameEdit.setHint(NativeTheme.t("昵称"));
        skinRow.setTitle(NativeTheme.t("外观"));
        skinRow.setDescription(GeneralSettingsHelper.skinDescription());
        skinSeg.setOptions(GeneralSettingsHelper.buildSkinOptions());
        GeneralSettingsHelper.setRowCopy(modeRow, "深浅", null);
        modeSeg.setOptions(GeneralSettingsHelper.toSegOptions(SettingsGeneralModels.MODE_OPTIONS));
        GeneralSettingsHelper.setRowCopy(accentRow, "强调色", "按钮、链接与选中项颜色（随深浅色自动适配对比度）");
        if (surfaceTune != null) surfaceTune.syncLabels();
        GeneralSettingsHelper.setRowCopy(uiFontRow, "界面字体", "菜单、按钮与输入框的字；默认仅英文用自带 Inter，其余随系统");
        readFontRow.setTitle(NativeTheme.t("回复字体"));
        readFontRow.setDescription(GeneralSettingsHelper.readFontDescription());
        GeneralSettingsHelper.setRowCopy(fontsBlock.headerRow(), "导入的字体", "支持 ttf / otf / woff / woff2（≤ 40 MB，最多 10 个），导入后在上方「自选…」启用");
        importFontBtn.setText(NativeTheme.t("导入字体…"));
        GeneralSettingsHelper.setRowCopy(fsRow, "正文字号", "对话和输入框里的字");
        fsSeg.setOptions(GeneralSettingsHelper.toSegOptions(SettingsGeneralModels.FONT_SIZE_OPTIONS));
        GeneralSettingsHelper.setRowCopy(msgActsBlock.headerRow(), "消息下面的按钮", "点一下切换显示或隐藏，用不上的可以藏起来");
        msgActsResetBtn.setText(NativeTheme.t("恢复默认"));
        GeneralSettingsHelper.setRowCopy(topbarBlock.headerRow(), "顶栏按钮", "可设为常驻、收进「⋯」或隐藏，拖动左侧把手排序");
        topbarResetBtn.setText(NativeTheme.t("恢复默认"));
        GeneralSettingsHelper.setRowCopy(motionRow, "界面动效", "侧栏、菜单、整页的进出和完成提示；跟随系统时，系统开了「减少动态效果」就不放");
        motionSeg.setOptions(GeneralSettingsHelper.toSegOptions(SettingsGeneralModels.MOTION_OPTIONS));
        GeneralSettingsHelper.setRowCopy(foldRow, "折叠屏适配（实验）", "展开时按折痕分栏，侧栏、对话、右侧窗格各占一扇；半开时弹窗不压折痕，立在桌上时输入框放到下半屏");
        foldSeg.setOptions(List.of(
            new FormControlsKit.SegmentedBar.Option("1", NativeTheme.t("开")),
            new FormControlsKit.SegmentedBar.Option("0", NativeTheme.t("关"))
        ));
        GeneralSettingsHelper.setRowCopy(enterRow, "回车键", "手机键盘没有 Shift，想多行输入就选换行");
        if (anonStatsRow != null && anonStatsSeg != null) {
            anonStatsRow.setTitle(NativeTheme.t("允许发送匿名日活统计"));
            anonStatsRow.setDescription(NativeTheme.t("每天首次启动最多发 1 次随机 UUID、版本号与 Android API 等级，仅用于统计日活与版本占比，不采集任何个人隐私或设备信息，可随时关闭。"));
            anonStatsSeg.setOptions(List.of(
                new FormControlsKit.SegmentedBar.Option("1", NativeTheme.t("开")),
                new FormControlsKit.SegmentedBar.Option("0", NativeTheme.t("关"))
            ));
        }
    }

    void syncToneFromPrefs() {
        if (surfaceTune != null) surfaceTune.syncFromPrefs();
    }

    void syncCodexPrefs() {
        if (anonStatsSeg != null) anonStatsSeg.setSelected(NativeHostBridge.anonStatsEnabled(appCtx) ? "1" : "0");
    }

    private PageShellKit.CardList newCard(LinearLayout root) {
        PageShellKit.CardList c = new PageShellKit.CardList(ctx, theme);
        root.addView(c, GeneralDialogsHelper.llp(MP, WC, 0, cards.isEmpty() ? 0 : theme.dp(SkinPageMetrics.G3_DP), 0, 0));
        cards.add(c);
        return c;
    }

    private void buildProfileCard(LinearLayout root) {
        PageShellKit.CardList card = newCard(root);
        langBtn = ghostBtn(act::openLanguagePicker);
        langRow = addRow(card, langBtn, true);
        profileBlock = addBlock(card, null);

        LinearLayout line = new LinearLayout(ctx);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        avatarBox = new FrameLayout(ctx);
        avatarBox.setBackground(avatarBg);
        avatarBox.setClickable(true);
        avatarBox.setFocusable(true);
        avatarBox.setOnClickListener(v -> act.startAvatarPick());
        avatarIv = new ImageView(ctx);
        avatarIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatarIv.setClipToOutline(true);
        avatarIv.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), v.getWidth() * 0.5f);
            }
        });
        avatarInitialTv = GeneralDialogsHelper.tv(ctx, theme, 16f, true, theme.tokens.onAccent);
        avatarInitialTv.setGravity(Gravity.CENTER);
        avatarBox.addView(avatarIv, new FrameLayout.LayoutParams(MP, MP));
        avatarBox.addView(avatarInitialTv, new FrameLayout.LayoutParams(MP, MP));
        line.addView(avatarBox, GeneralDialogsHelper.llp(theme.dp(40), theme.dp(40), 0, 0, theme.dp(10), 0));

        profileNameEdit = new EditText(ctx);
        profileNameEdit.setIncludeFontPadding(false);
        profileNameEdit.setSingleLine(true);
        profileNameEdit.setImeOptions(EditorInfo.IME_ACTION_DONE);
        profileNameEdit.setBackground(profileNameBg);
        profileNameEdit.setFilters(new InputFilter[] { new InputFilter.LengthFilter(SettingsGeneralModels.MAX_PROFILE_NAME_CHARS) });
        profileNameEdit.setOnFocusChangeListener((v, has) -> { if (!has) act.onProfileNameFocusLost(); });
        profileNameEdit.setOnEditorActionListener((v, actionId, ev) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) { act.commitNickname(); profileNameEdit.clearFocus(); return true; }
            return false;
        });
        line.addView(profileNameEdit, new LinearLayout.LayoutParams(0, WC, 1f));
        profileBlock.addBodyView(line);

        LinearLayout acts = new LinearLayout(ctx);
        acts.setOrientation(LinearLayout.HORIZONTAL);
        acts.setPadding(0, theme.dp(8), 0, 0);
        pickAvatarBtn = ghostBtn(act::startAvatarPick);
        resetProfileBtn = ghostBtn(act::resetProfile);
        acts.addView(pickAvatarBtn, new LinearLayout.LayoutParams(WC, WC));
        acts.addView(resetProfileBtn, GeneralDialogsHelper.llp(WC, WC, theme.dp(8), 0, 0, 0));
        profileBlock.addBodyView(acts);
    }

    private void buildAppearanceCard(LinearLayout root) {
        PageShellKit.CardList card = newCard(root);
        skinSeg = segBar(k -> { ThemePrefs n = ThemePrefs.read(appCtx).withSkin(k); ThemePrefs.saveSkin(appCtx, k); act.saveWebTheme(n); });
        skinRow = addRow(card, skinSeg, false);
        modeSeg = segBar(m -> { ThemePrefs n = ThemePrefs.read(appCtx).withMode(m); ThemePrefs.saveMode(appCtx, m); act.saveWebTheme(n); });
        modeRow = addRow(card, modeSeg, false);
        accentWrap = new GeneralDialogsHelper.WrapRow(ctx, theme.dp(7), theme.dp(7));
        addAccentSwatch("", "default");
        for (SettingsGeneralModels.AccentPreset p : SettingsGeneralModels.ACCENT_PRESETS) addAccentSwatch(p.hex(), p.label());
        addAccentSwatch("custom", "自定颜色");
        accentRow = addRow(card, accentWrap, false);
        surfaceTune = new GeneralSurfaceTuneHelper(ctx, appCtx, theme, host, card);
    }

    private void buildTypographyCard(LinearLayout root) {
        PageShellKit.CardList card = newCard(root);
        uiFontSeg = segBar(v -> { if ("pick".equals(v)) act.openFontPicker("uifont"); else act.applyFontSlot("uifont", v); });
        uiFontRow = addRow(card, uiFontSeg, false);
        readFontSeg = segBar(v -> { if ("pick".equals(v)) act.openFontPicker("readfont"); else act.applyFontSlot("readfont", v); });
        readFontRow = addRow(card, readFontSeg, false);
        importFontBtn = ghostBtn(() -> act.startFontImport(""));
        fontsBlock = addBlock(card, importFontBtn);
        fontsListBox = new LinearLayout(ctx);
        fontsListBox.setOrientation(LinearLayout.VERTICAL);
        fontsBlock.addBodyView(fontsListBox);
        fsSeg = segBar(fs -> {
            ThemePrefs.saveFontSize(appCtx, fs);
            UiPrefsStore.putString(appCtx, "ccapp.fs", fs);
            host.onThemePreferenceChanged();
        });
        fsRow = addRow(card, fsSeg, false);
    }

    private void buildChromeCard(LinearLayout root) {
        PageShellKit.CardList card = newCard(root);
        msgActsResetBtn = ghostBtn(() -> act.commitMsgActs(SettingsGeneralModels.MsgActsConfig.DEFAULT));
        msgActsBlock = addBlock(card, msgActsResetBtn);
        msgActsBox = new LinearLayout(ctx);
        msgActsBox.setOrientation(LinearLayout.VERTICAL);
        msgActsBlock.addBodyView(msgActsBox);
        topbarResetBtn = ghostBtn(() -> act.commitTopbar(SettingsGeneralModels.TopbarConfig.DEFAULT));
        topbarBlock = addBlock(card, topbarResetBtn);
        topbarWidget = new TopbarReorderWidget(ctx, theme, act::commitTopbar);
        topbarBlock.addBodyView(topbarWidget);
    }

    private void buildInteractionCard(LinearLayout root) {
        PageShellKit.CardList card = newCard(root);
        motionSeg = segBar(m -> {
            String norm = UiPrefsCodec.normalizeMotionMode(m);
            UiPrefsStore.putString(appCtx, "cc.motion", norm);
            UiMotion.setMode(norm);
        });
        motionRow = addRow(card, motionSeg, false);
        foldSeg = segBar(v -> UiPrefsStore.putString(appCtx, "cc_lay_fold", "0".equals(v) ? "0" : "1"));
        foldRow = addRow(card, foldSeg, false);
        enterBtn = ghostBtn(act::openEnterKeyPicker);
        enterRow = addRow(card, enterBtn, false);
    }

    private void buildPrivacyCard(LinearLayout root) {
        PageShellKit.CardList card = newCard(root);
        anonStatsSeg = segBar(v -> NativeHostBridge.setAnonStatsEnabled(appCtx, "1".equals(v)));
        anonStatsRow = addRow(card, anonStatsSeg, false);
    }

    private void addAccentSwatch(String key, String label) {
        accentSwatches.add(GeneralSettingsHelper.addAccentSwatch(
            ctx, theme, accentWrap, key, label,
            () -> { if ("custom".equals(key)) act.openAccentPicker(); else act.applyAccentHex(key); }
        ));
    }

    private FormControlsKit.SettingRow addRow(PageShellKit.CardList card, View ctrl, boolean compact) {
        FormControlsKit.SettingRow r = new FormControlsKit.SettingRow(ctx, theme, "", null, ctrl);
        r.setCompactControl(compact); settingRows.add(r); card.addRow(r); return r;
    }

    private FormControlsKit.SettingBlock addBlock(PageShellKit.CardList card, View headerCtrl) {
        FormControlsKit.SettingBlock b = new FormControlsKit.SettingBlock(ctx, theme, "", null);
        if (headerCtrl != null) { b.headerRow().setControl(headerCtrl); b.headerRow().setCompactControl(true); }
        settingBlocks.add(b); card.addRow(b); return b;
    }

    private FormControlsKit.SegmentedBar segBar(Consumer<String> onSelect) {
        FormControlsKit.SegmentedBar s = new FormControlsKit.SegmentedBar(ctx, theme);
        s.setOnSelect(onSelect); segBars.add(s); return s;
    }

    private TextView ghostBtn(Runnable cb) {
        TextView b = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, cb);
        ghostBtns.add(b); return b;
    }
}
