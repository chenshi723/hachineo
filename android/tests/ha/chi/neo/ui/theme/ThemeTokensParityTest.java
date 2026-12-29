package ha.chi.neo.ui.theme;

import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.PermDisplayLabels;
import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.pages.TrashUiStyle;
import ha.chi.neo.ui.pages.UsageChartsView;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 纯 JVM 配色与公共文案单一真相源契约回归测试（Tier-2，零 android.graphics.Color Stub! 调用）：
 * - 验证 UiPaletteCompat 冷启动 8 槽色与 ThemePalettes / OklchMonet 运行态逐比特一致；
 * - 验证 4 套皮肤共享同一语法高亮 10 色表与默认种子色；
 * - 验证 AccentAdjuster.contrastInk、SkinRules 语义表面/强调/墨色助手、UiColorTokens 防御拷贝与边界值；
 * - 验证 UiCopy 全部公共动作/状态/导航文案与格式化模板在正常/空/null 输入下无异常且无残留占位符。
 */
public final class ThemeTokensParityTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testColdStartRuntimeEightSlotParity();
        testSyntaxHighlightAndDefaultSeedParity();
        testSkinPageMetricsAndRulesSemanticTokens();
        testCustomAccentEmphasisContrastAllSkins();
        testContrastInkBoundaries();
        testUiColorTokensContracts();
        testUiCopyContractsAndEdgeCases();
        testDynamicKeysPresentInEnglishDictionary();
        System.out.println("PASS ThemeTokensParityTest (" + passed + " assertions)");
    }

    private static void testColdStartRuntimeEightSlotParity() {
        String[] keys = { "bg", "card", "field", "line", "fg", "dim", "hint", "accent" };
        for (String skin : ThemePalettes.WEB_SKINS) {
            for (boolean dark : new boolean[] { false, true }) {
                Map<String, String> prefs = new LinkedHashMap<>();
                prefs.put(ThemePrefs.KEY_SKIN, skin);
                ThemeTokens rt = NativeTheme.resolveTokens(prefs, null, OklchMonet.DEFAULT_SEED, dark, 1.0f, false);
                int[] expected = { rt.bg, rt.bg2, rt.bg4, rt.borderSubtle, rt.fg, rt.fgSub, rt.fg3Decor, rt.accent };
                for (int i = 0; i < keys.length; i++) {
                    int cold = UiPaletteCompat.palFromPrefs(prefs, dark, keys[i]);
                    check(cold == expected[i],
                        "default 8-slot parity " + skin + "/" + dark + "/" + keys[i]
                            + " cold=" + ThemeTokens.toLowerHex(cold) + " rt=" + ThemeTokens.toLowerHex(expected[i]));
                }
                int wantDot = ThemePrefs.SKIN_ZHUYUE.equals(skin) ? rt.zyBlue : rt.accent;
                check(UiPaletteCompat.dotColorFromPrefs(prefs, dark) == wantDot,
                    "default dotColor parity " + skin + "/" + dark);

                // With custom accent override
                Map<String, String> custom = new LinkedHashMap<>(prefs);
                custom.put(ThemePrefs.KEY_ACCENT, "#0f8b8d");
                ThemeTokens rtAcc = NativeTheme.resolveTokens(custom, null, OklchMonet.DEFAULT_SEED, dark, 1.0f, false);
                int[] expAcc = {
                    rtAcc.bg, rtAcc.bg2, rtAcc.bg4, rtAcc.borderSubtle,
                    rtAcc.fg, rtAcc.fgSub, rtAcc.fg3Decor, rtAcc.accent
                };
                for (int i = 0; i < keys.length; i++) {
                    check(UiPaletteCompat.palFromPrefs(custom, dark, keys[i]) == expAcc[i],
                        "custom-accent 8-slot parity " + skin + "/" + dark + "/" + keys[i]);
                }
                check(UiPaletteCompat.dotColorFromPrefs(custom, dark) == rtAcc.accent,
                    "custom-accent dotColor follows adjusted accent " + skin + "/" + dark);
            }
        }

        // Edge cases: null prefs map and invalid slot key
        int nullBg = UiPaletteCompat.palFromPrefs(null, false, "bg");
        check(nullBg == ThemePalettes.defaultSkinTokens(ThemePrefs.SKIN_SHISE, false).bg,
            "null prefs falls back to default shise light bg");
        boolean threw = false;
        try {
            UiPaletteCompat.palFromPrefs(Map.of(), false, "invalid_slot");
        } catch (IllegalArgumentException expectedEx) {
            threw = true;
        }
        check(threw, "unknown cold-start slot key throws IllegalArgumentException");
    }

    private static void testSyntaxHighlightAndDefaultSeedParity() {
        check(SettingsGeneralModels.DEFAULT_ACCENT_HEX.equals(OklchMonet.DEFAULT_SEED),
            "OklchMonet.DEFAULT_SEED matches SettingsGeneralModels.DEFAULT_ACCENT_HEX");

        for (boolean dark : new boolean[] { false, true }) {
            ThemeTokens ref = ThemePalettes.defaultSkinTokens(ThemePrefs.SKIN_SHISE, dark);
            for (String skin : ThemePalettes.WEB_SKINS) {
                ThemeTokens cur = ThemePalettes.defaultSkinTokens(skin, dark);
                check(cur.hlKeyword == ref.hlKeyword
                        && cur.hlString == ref.hlString
                        && cur.hlNumber == ref.hlNumber
                        && cur.hlComment == ref.hlComment
                        && cur.hlTitle == ref.hlTitle
                        && cur.hlType == ref.hlType
                        && cur.hlAttr == ref.hlAttr
                        && cur.hlMeta == ref.hlMeta
                        && cur.hlAdd == ref.hlAdd
                        && cur.hlDel == ref.hlDel,
                    "syntax highlight 10-color palette unified for " + skin + "/" + dark);
            }
        }
    }

    private static void testSkinPageMetricsAndRulesSemanticTokens() {
        for (String skin : ThemePalettes.WEB_SKINS) {
            SkinRules r = SkinRules.forSkin(skin);
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens t = ThemePalettes.defaultSkinTokens(skin, dark);
                check(ThemePalettes.defaultAccent(skin, dark) == t.accent,
                    "ThemePalettes.defaultAccent matches defaultSkinTokens.accent for " + skin + "/" + dark);
                check(SkinPageMetrics.defaultAccentFor(r, dark) == t.accent,
                    "SkinPageMetrics.defaultAccentFor matches defaultSkinTokens.accent for " + skin + "/" + dark);
                if (!r.isSoftTonal()) {
                    check(SkinPageMetrics.accentDimColor(t, dark) == ThemePalettes.defaultAccentDim(skin, dark),
                        "SkinPageMetrics.accentDimColor matches ThemePalettes.defaultAccentDim for " + skin + "/" + dark);
                } else {
                    check(ThemePalettes.defaultAccentDim(skin, dark) == t.accentSoft,
                        "ThemePalettes.defaultAccentDim(shise) derives from shise accentSoft for dark=" + dark);
                }
                check((r.elevatedCardBg(t, dark) & 0xFF000000) == 0xFF000000,
                    "elevatedCardBg opaque for " + skin + "/" + dark);
                check((r.dialogCardBg(t, dark) & 0xFF000000) == 0xFF000000,
                    "dialogCardBg opaque for " + skin + "/" + dark);
                check((r.optionTileBg(t, dark) & 0xFF000000) == 0xFF000000,
                    "optionTileBg opaque for " + skin + "/" + dark);
                int empFill = r.emphasisFill(t);
                int empOn = r.onEmphasisFill(t);
                check(ThemeTokens.contrastRatio(empOn, empFill) >= 3.0,
                    "onEmphasisFill readable on emphasisFill for " + skin + "/" + dark);
                check(r.emphasisInk(t) == (r.isCrispMono() ? t.zyBlue : t.accent),
                    "emphasisInk resolves zyBlue for crispMono else accent");
                check(r.strongTextInk(dark) == (dark ? UiColorTokens.INK_WHITE : UiColorTokens.INK_PURE_BLACK),
                    "strongTextInk matches pure white/black");
                if (r.isMinimal() && !dark) {
                    check(r.toolCardBorderColor(t, false) == t.bg4,
                        "qiusuo light toolCardBorderColor derives from t.bg4");
                }
            }
        }
        check(SkinPageMetrics.defaultAccentFor(null, false) == ThemePalettes.defaultAccent(ThemePrefs.SKIN_SHISE, false),
            "null SkinRules defaultAccentFor safely falls back to shise");

        // NativeTheme.resolveCacheKey must diverge when language switches so views never short-circuit on lang change
        ThemePrefs samplePrefs = ThemePrefs.readFrom(Map.of(ThemePrefs.KEY_SKIN, ThemePrefs.SKIN_SHISE));
        String ckEn = NativeTheme.resolveCacheKey(samplePrefs, false, "#4285f4", "", "",
            SurfaceToneAdjuster.DEFAULT, 3.0f, 3.0f, 1, "en");
        String ckZh = NativeTheme.resolveCacheKey(samplePrefs, false, "#4285f4", "", "",
            SurfaceToneAdjuster.DEFAULT, 3.0f, 3.0f, 1, "zh");
        check(!ckEn.equals(ckZh), "NativeTheme.resolveCacheKey invalidates when language switches en <-> zh");
    }

    private static void testCustomAccentEmphasisContrastAllSkins() {
        // M12：覆盖全部 4 皮肤 × 明暗 × 极值自定义强调色（含逐月深色 #ffffff / #ffe082）对最终 emphasisFill/onEmphasisFill 消费配对验对比度
        String[] customAccents = { "#ffffff", "#000000", "#ffe082", "#00ff88", "#ff00ff", "#123456" };
        for (String skin : ThemePalettes.WEB_SKINS) {
            SkinRules r = SkinRules.forSkin(skin);
            for (boolean dark : new boolean[] { false, true }) {
                for (String hex : customAccents) {
                    Map<String, String> prefs = new LinkedHashMap<>();
                    prefs.put(ThemePrefs.KEY_SKIN, skin);
                    prefs.put(ThemePrefs.KEY_ACCENT, hex);
                    ThemeTokens t = NativeTheme.resolveTokens(prefs, null, OklchMonet.DEFAULT_SEED, dark, 1.0f, false);
                    int fill = r.emphasisFill(t);
                    int ink = r.onEmphasisFill(t);
                    double cr = ThemeTokens.contrastRatio(ink, fill);
                    check(cr >= 4.5,
                        "M12 onEmphasisFill/emphasisFill contrast >= 4.5 for " + skin + "/dark=" + dark
                            + "/accent=" + hex + " (got " + cr + ", ink=" + ThemeTokens.toLowerHex(ink)
                            + ", fill=" + ThemeTokens.toLowerHex(fill) + ")");
                }
            }
        }
        // 明确断言逐月深色自定义 #ffffff 与 #ffe082 切换为近黑墨色（高对比，绝非 1.0:1 白底白字）
        Map<String, String> zyWhite = Map.of(ThemePrefs.KEY_SKIN, ThemePrefs.SKIN_ZHUYUE, ThemePrefs.KEY_ACCENT, "#ffffff");
        ThemeTokens tZyW = NativeTheme.resolveTokens(zyWhite, null, OklchMonet.DEFAULT_SEED, true, 1.0f, false);
        SkinRules zyR = SkinRules.forSkin(ThemePrefs.SKIN_ZHUYUE);
        check(ThemeTokens.contrastRatio(zyR.onEmphasisFill(tZyW), zyR.emphasisFill(tZyW)) >= 15.0,
            "M12 zhuyue dark #ffffff uses near-black ink with >= 15:1 contrast");
        Map<String, String> zyYellow = Map.of(ThemePrefs.KEY_SKIN, ThemePrefs.SKIN_ZHUYUE, ThemePrefs.KEY_ACCENT, "#ffe082");
        ThemeTokens tZyY = NativeTheme.resolveTokens(zyYellow, null, OklchMonet.DEFAULT_SEED, true, 1.0f, false);
        check(ThemeTokens.contrastRatio(zyR.onEmphasisFill(tZyY), zyR.emphasisFill(tZyY)) >= 12.0,
            "M12 zhuyue dark #ffe082 uses near-black ink with >= 12:1 contrast");
    }

    private static void testContrastInkBoundaries() {
        int[] samples = {
            0xFF000000, 0xFFFFFFFF, 0xFF757575, 0xFF808080, 0xFF888888,
            0xFF4285F4, 0xFF0F8B8D, 0xFF2F8A4C, 0xFFB7791F, 0xFFD9622B, 0xFFD23A2F, 0xFFC2408A, 0xFF7A4FD0
        };
        for (int bg : samples) {
            int ink = AccentAdjuster.contrastInk(bg);
            check(ink == UiColorTokens.INK_WHITE || ink == UiColorTokens.INK_NEAR_BLACK,
                "contrastInk returns white or near-black for " + ThemeTokens.toLowerHex(bg));
            int other = ink == UiColorTokens.INK_WHITE ? UiColorTokens.INK_NEAR_BLACK : UiColorTokens.INK_WHITE;
            double chosenCr = ThemeTokens.contrastRatio(ink, bg);
            double otherCr = ThemeTokens.contrastRatio(other, bg);
            check(chosenCr >= otherCr && chosenCr >= 4.0,
                "contrastInk chooses higher contrast ink for " + ThemeTokens.toLowerHex(bg));
        }
        check(AccentAdjuster.contrastInk(0xFF000000) == UiColorTokens.INK_WHITE, "black bg picks white ink");
        check(AccentAdjuster.contrastInk(0xFFFFFFFF) == UiColorTokens.INK_NEAR_BLACK, "white bg picks near-black ink");
    }

    private static void testUiColorTokensContracts() {
        // Defensive copy on chart colors
        int[] first = UiColorTokens.usageModelChartColors();
        check(first.length == 4, "usageModelChartColors has 4 series colors");
        check(UsageChartsView.MODEL_COLORS.length == 4 && UsageChartsView.MODEL_COLORS[0] == first[0],
            "UsageChartsView.MODEL_COLORS matches UiColorTokens");
        int orig0 = first[0];
        first[0] = 0xFF000000;
        check(UiColorTokens.usageModelChartColors()[0] == orig0,
            "usageModelChartColors returns defensive copy");

        // Extension category colors including null/unknown fallback
        for (String cat : new String[] { "gpu", "cad", "media", "office", "net", "science", "mcp", "eda", "ai", "other", "", null }) {
            int col = UiColorTokens.extCategoryColor(cat);
            check((col & 0xFF000000) == 0xFF000000, "extCategoryColor opaque for " + cat);
        }
        check(UiColorTokens.extCategoryColor(null) == UiColorTokens.CAT_NEUTRAL,
            "null category falls back to CAT_NEUTRAL");

        // Scrim & quote dim ordering (dark scrim denser than light scrim)
        for (String skin : ThemePalettes.WEB_SKINS) {
            SkinRules r = SkinRules.forSkin(skin);
            int lightScrimA = (UiColorTokens.settingsScrimColor(r, false) >>> 24) & 0xFF;
            int darkScrimA = (UiColorTokens.settingsScrimColor(r, true) >>> 24) & 0xFF;
            check(darkScrimA > lightScrimA && lightScrimA > 0, "settings scrim darker in dark mode for " + skin);
            check(UiColorTokens.quoteDialogDimAmount(r, true) > UiColorTokens.quoteDialogDimAmount(r, false),
                "quote dialog dim deeper in dark mode for " + skin);
        }
        check(UiColorTokens.settingsScrimColor(null, false) == UiColorTokens.SCRIM_SETTINGS_LIGHT,
            "null rules settingsScrimColor falls back to light scrim");
        check(((UiColorTokens.drawerScrimColor(true) >>> 24) & 0xFF)
                > ((UiColorTokens.drawerScrimColor(false) >>> 24) & 0xFF),
            "drawer scrim darker in dark mode");

        // Trash palette parity with TrashUiStyle
        check(TrashUiStyle.LIGHT_CARD_BG == UiColorTokens.TRASH_LIGHT_CARD_BG
                && TrashUiStyle.LIGHT_CARD_BORDER == UiColorTokens.TRASH_LIGHT_CARD_BORDER
                && TrashUiStyle.LIGHT_TITLE_COLOR == UiColorTokens.TRASH_LIGHT_TITLE
                && TrashUiStyle.LIGHT_META_COLOR == UiColorTokens.TRASH_LIGHT_META
                && TrashUiStyle.LIGHT_DOT_COLOR == UiColorTokens.TRASH_LIGHT_DOT,
            "TrashUiStyle card tokens derive from UiColorTokens");

        // Context bar alert ink, FPS HUD pill, crop/picker overlays, and WorkIsland palette invariants
        check((UiColorTokens.CONTEXT_BAR_ALERT_INK & 0xFF000000) == 0xFF000000, "context bar alert ink opaque");
        check(((UiColorTokens.HUD_FPS_BG >>> 24) & 0xFF) > 0xA0
                && UiColorTokens.HUD_FPS_FG == UiColorTokens.INK_WHITE
                && ThemeTokens.contrastRatio(UiColorTokens.HUD_FPS_FG, UiColorTokens.HUD_FPS_BG | 0xFF000000) >= 7.0,
            "FPS HUD overlay pill colors valid with high contrast");
        check(((UiColorTokens.CROP_MASK >>> 24) & 0xFF) > 0 && ((UiColorTokens.CROP_GRID >>> 24) & 0xFF) > 0,
            "crop overlay translucent colors valid");
        check(((UiColorTokens.PICKER_RING_OUTER >>> 24) & 0xFF) > 0 && UiColorTokens.PICKER_THUMB == UiColorTokens.INK_WHITE,
            "color picker reticle tokens valid");
        check((UiColorTokens.WORK_ISLAND_WORKING & 0xFF000000) == 0xFF000000
                && (UiColorTokens.WORK_ISLAND_WAITING & 0xFF000000) == 0xFF000000
                && (UiColorTokens.WORK_ISLAND_DONE & 0xFF000000) == 0xFF000000
                && (UiColorTokens.WORK_ISLAND_ERROR & 0xFF000000) == 0xFF000000
                && ((UiColorTokens.WORK_ISLAND_OVERLAY_BG >>> 24) & 0xFF) > 0xA0,
            "WorkIsland palette tokens valid");
    }

    private static void testUiCopyContractsAndEdgeCases() {
        String[] labels = {
            UiCopy.cancel(), UiCopy.close(), UiCopy.confirm(), UiCopy.delete(), UiCopy.save(),
            UiCopy.copy(), UiCopy.refresh(), UiCopy.share(), UiCopy.done(), UiCopy.cont(),
            UiCopy.retry(), UiCopy.open(), UiCopy.clear(), UiCopy.allow(), UiCopy.defaultLabel(),
            UiCopy.enable(), UiCopy.disable(), UiCopy.install(), UiCopy.uninstall(), UiCopy.readOnly(),
            UiCopy.loading(), UiCopy.reading(), UiCopy.saved(), UiCopy.copied(), UiCopy.cancelled(),
            UiCopy.failed(), UiCopy.opFailed(), UiCopy.readFailed(), UiCopy.saveFailed(), UiCopy.unknownError(),
            UiCopy.navSessions(), UiCopy.navProjects(), UiCopy.navBookmarks(),
            UiCopy.navExt(), UiCopy.navUsage(), UiCopy.navTrash(), UiCopy.navSettings()
        };
        for (int i = 0; i < labels.length; i++) {
            check(labels[i] != null && !labels[i].isEmpty(), "UiCopy zero-arg label #" + i + " non-empty");
        }

        // Formatted error templates with normal, empty, and null inputs
        String[] formatted = {
            UiCopy.failed("E1"), UiCopy.opFailed("E2"), UiCopy.loadFailed("E3"),
            UiCopy.saveFailed("E4"), UiCopy.deleteFailed("E5"),
            UiCopy.failed(""), UiCopy.failed((Object) null),
            UiCopy.opFailed((Object) null), UiCopy.loadFailed(null),
            UiCopy.saveFailed((Object) null), UiCopy.deleteFailed(null)
        };
        for (String s : formatted) {
            check(s != null && !s.isEmpty() && !s.contains("{0}"),
                "UiCopy formatted message expands placeholder cleanly: " + s);
        }
        check(UiCopy.failed("HTTP 500").contains("HTTP 500"), "UiCopy.failed preserves reason");
        check(UiCopy.deleteFailed("busy").contains("busy"), "UiCopy.deleteFailed preserves reason");
        check(UiCopy.copied().equals(UiCopy.copied(null))
                && UiCopy.copied().equals(UiCopy.copied(""))
                && UiCopy.copied().equals(UiCopy.copied("   ")),
            "UiCopy.copied(empty/null) falls back to bare copied label");
        String copiedFile = UiCopy.copied("Main.java");
        check(copiedFile.contains("Main.java") && !copiedFile.contains("{0}"),
            "UiCopy.copied(label) expands cleanly: " + copiedFile);

        // Nav page title single source of truth
        check(UiCopy.navPageTitle("sessions").equals(UiCopy.navSessions()), "navPageTitle sessions");
        check(UiCopy.navPageTitle("projects").equals(UiCopy.navProjects()), "navPageTitle projects");
        check(UiCopy.navPageTitle("bookmarks").equals(UiCopy.navBookmarks()), "navPageTitle bookmarks");
        check(UiCopy.navPageTitle("ext").equals(UiCopy.navExt()), "navPageTitle ext");
        check(UiCopy.navPageTitle("usage").equals(UiCopy.navUsage()), "navPageTitle usage");
        check(UiCopy.navPageTitle("trash").equals(UiCopy.navTrash()), "navPageTitle trash");
        check(UiCopy.navPageTitle("settings").equals(UiCopy.navSettings()), "navPageTitle settings");
        check("".equals(UiCopy.navPageTitle(null)), "navPageTitle null safe");
        check("custom".equals(UiCopy.navPageTitle("custom")), "navPageTitle unknown passthrough");

        // Quota label localization helpers (safe passthrough on custom strings + null/empty)
        check("".equals(UiCopy.localizeQuotaAccountLabel(null)), "localizeQuotaAccountLabel null");
        check("user@example.com".equals(UiCopy.localizeQuotaAccountLabel("user@example.com")),
            "localizeQuotaAccountLabel preserves custom email");
        check(!UiCopy.localizeQuotaAccountLabel("ChatGPT 账户登录 (Codex)").isEmpty(), "codex account label");
        check(!UiCopy.localizeQuotaAccountLabel("Google Antigravity 订阅登录").isEmpty(), "agy account label");
        check("".equals(UiCopy.localizeQuotaBucketLabel(null)), "localizeQuotaBucketLabel null");
        check("Gemini · 5 小时".equals(UiCopy.localizeQuotaBucketLabel("Gemini · 5 小时")), "bucket 5h suffix");
        check("Gemini · 每周".equals(UiCopy.localizeQuotaBucketLabel("Gemini · 每周")), "bucket weekly suffix");
        check("每周 · claude".equals(UiCopy.localizeQuotaBucketLabel("每周 · claude")), "bucket weekly prefix");
        check("".equals(UiCopy.localizeQuotaSummary(null)), "localizeQuotaSummary null");
        check("额度 40%".equals(UiCopy.localizeQuotaSummary("额度 40%")), "summary quota");
        check("余额 $12.34".equals(UiCopy.localizeQuotaSummary("余额 $12.34")), "summary balance");
        check("今日 12k".equals(UiCopy.localizeQuotaSummary("今日 12k")), "summary today");
        check("累计 100k".equals(UiCopy.localizeQuotaSummary("累计 100k")), "summary total");
        check("AI Credits 剩余：50".equals(UiCopy.localizeQuotaSummary("AI Credits 剩余：50")), "summary credits");
        check("本机账本 · 今日 12k · 累计 100k tokens".equals(
            UiCopy.localizeQuotaSummary("本机账本 · 今日 12k · 累计 100k tokens")), "summary full ledger");
        check("本机账本 今日 12k tokens".equals(
            UiCopy.localizeQuotaSummary("本机账本 今日 12k tokens")), "summary short ledger");
    }

    private static void testDynamicKeysPresentInEnglishDictionary() throws Exception {
        String root = System.getProperty("repo.root", ".");
        Path enPath = Path.of(root, "android", "assets", "i18n", "java-en.json");
        Map<String, Object> en = MiniJson.asObj(MiniJson.parse(Files.readString(enPath, StandardCharsets.UTF_8)));
        check(!en.isEmpty(), "java-en.json loaded");

        // Dynamic keys passed through NativeTheme.t(var) / ternary / PermDisplayLabels
        String[] tools = {
            "screen_read", "screen_tap", "screen_swipe", "screen_type", "screen_key", "screenshot",
            "clipboard_read", "clipboard_write", "open", "share_file", "device_status", "app_list", "notify"
        };
        for (String tool : tools) {
            String key = PermDisplayLabels.deviceToolLabelKey(tool);
            check(!key.isEmpty() && en.get(key) instanceof String s && !s.isEmpty(),
                "java-en.json has PermDisplayLabels device tool key: " + key);
        }

        String[] guards = {
            "cross_app_private_data_access", "sensitive_private_data_access", "git_hook_or_config_mutation",
            "git_dangerous_config_override", "dangerous_env_override", "hard_deny_destructive_or_priv_esc",
            "pipe_to_shell_forbidden", "outside_workspace", "outside_workspace_exec_cwd",
            "exec_cwd_sensitive_or_forbidden", "abnormal_short_flag_cluster", "path_resolve_failed",
            "brace_expansion_truncated", "mcp:args_truncated", "env_prefix_assignment",
            "shell_metachar_or_redirect", "path_qualified_executable", "forbidden_auto_wrapper",
            "network_command", "rg_preprocessor_exec", "find_exec_or_delete", "tar_exec_callback",
            "sed_inplace_or_exec", "git_output_write", "git_destructive", "device:screen",
            "device:clipboard", "device:share", "sensitive_target_write_forbidden",
            "unparseable_shell_syntax", "codex:human_checkpoint", "codex:policy",
            "prompt:", "prompt:app settings", "prompt:network", "prompt:conversation history",
            "prompt:this safety check", "prompt:safe mode (turns this check off)",
            "prompt:gateway control endpoint (changes global state)", "prompt:hachineo gateway code",
            "prompt:conversation integrity seals", "prompt:trusted project list",
            "prompt:project mcp servers", "prompt:shell startup files (run in every new terminal)",
            "prompt:device facts in the system prompt", "prompt:codex binary install seal",
            "prompt:hooks and agents", "prompt:claude code config via cli"
        };
        for (String code : guards) {
            String key = PermDisplayLabels.translateGuardCodeKey(code);
            check(!key.isEmpty() && en.get(key) instanceof String s && !s.isEmpty(),
                "java-en.json has PermDisplayLabels guard key: " + key);
        }

        for (String extra : new String[] { "返回对话", "流畅度压测台", "已复制 {0}", "{0}失败：{1}" }) {
            check(en.get(extra) instanceof String s && !s.isEmpty(),
                "java-en.json has dynamic UI key: " + extra);
        }
        // Cat 8：核对扩展生命周期新文案的明确英文译文及 {0} 占位符保持
        Map<String, String> expectedSubs = Map.of(
            "当前项目已切换，请重新操作", "project",
            "配置已在别处修改且刷新未完成，已暂禁操作，请先重试刷新", "refresh",
            "http 不保存环境变量：{0} 会被丢掉，继续吗？", "{0}",
            "停用状态读取失败，已暂禁启停开关（保留上次状态）", "disabled",
            "配置已在别处修改，刷新最新内容失败：{0}（请重试）", "{0}"
        );
        for (Map.Entry<String, String> e : expectedSubs.entrySet()) {
            Object raw = en.get(e.getKey());
            check(raw instanceof String s && !s.isEmpty() && !s.equals(e.getKey())
                    && s.toLowerCase(java.util.Locale.ROOT).contains(e.getValue()),
                "java-en.json explicit translation check for: " + e.getKey() + " -> " + raw);
        }
    }
}
