package ha.chi.neo.ui.model;

import ha.chi.neo.ui.shell.NativeSaveAsHelper;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiPaletteCompat;
import ha.chi.neo.ui.theme.UserFontCacheHelper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Wave 0 foundation regression tests (pure JVM execution, zero Android runtime / View construction).
 */
public final class Wave0FoundationTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testDraftKeysAliasesAndLru();
        testUiMapAndAllowlist();
        testMotionThreeModes();
        testPaletteCompat();
        testUserFontCacheHelper();
        testNativeSaveAsHelpers();
        testSkinRulesAndPageMetrics();
        testStreamEventCodecWave0();

        System.out.println("PASS Wave0FoundationTest (" + passed + " assertions)");
    }

    private static void testDraftKeysAliasesAndLru() {
        check(UiPrefsCodec.isDraftKey("cc.draft:/sdcard/notes.md"), "accepts cc.draft:/...");
        check(UiPrefsCodec.isDraftKey("cc.vw.draft./sdcard/notes.md"), "accepts cc.vw.draft./...");
        check(!UiPrefsCodec.isDraftKey("cc.draft:"), "rejects empty cc.draft:");
        check(!UiPrefsCodec.isDraftKey("cc.vw.draft."), "rejects empty cc.vw.draft.");
        check(!UiPrefsCodec.isDraftKey("cc.draft:relative.txt"), "rejects relative path");
        check(!UiPrefsCodec.isDraftKey("cc.vw.draft.relative.txt"), "rejects relative vw draft path");
        check(!UiPrefsCodec.isDraftKey("cc.draft:/bad\npath"), "rejects newline in draft key");
        check(!UiPrefsCodec.isDraftKey("cc.draft:/bad\0path"), "rejects NUL in draft key");

        List<String> fromSd = UiPrefsCodec.draftAliasPaths("/sdcard/docs/a.md");
        check(fromSd.contains("/sdcard/docs/a.md") && fromSd.contains("/storage/emulated/0/docs/a.md"),
            "draftAliasPaths maps /sdcard -> /storage/emulated/0");
        List<String> fromEmu = UiPrefsCodec.draftAliasPaths("/storage/emulated/0/docs/a.md");
        check(fromEmu.contains("/storage/emulated/0/docs/a.md") && fromEmu.contains("/sdcard/docs/a.md"),
            "draftAliasPaths maps /storage/emulated/0 -> /sdcard");

        Map<String, String> drafts = new LinkedHashMap<>();
        for (int i = 1; i <= 17; i++) {
            drafts = UiPrefsCodec.mergeDraftUpdate(
                drafts,
                "cc.draft:/w/f" + i + ".txt",
                "{\"at\":" + (1000L + i) + ",\"text\":\"v" + i + "\"}",
                16
            );
        }
        check(drafts.size() == 16, "mergeDraftUpdate caps entries at 16");
        check(!drafts.containsKey("cc.draft:/w/f1.txt"), "mergeDraftUpdate evicts oldest entry by at timestamp");
        check(drafts.containsKey("cc.draft:/w/f2.txt") && drafts.containsKey("cc.draft:/w/f17.txt"),
            "mergeDraftUpdate keeps newest 16 entries");

        // Oversized > 1.5 MiB draft evicts existing entry
        String oversized = "{\"at\":9999,\"text\":\"" + "x".repeat(UiPrefsCodec.MAX_DRAFT_VALUE_CHARS) + "\"}";
        Map<String, String> afterOver = UiPrefsCodec.mergeDraftUpdate(drafts, "cc.draft:/w/f17.txt", oversized, 16);
        check(!afterOver.containsKey("cc.draft:/w/f17.txt") && afterOver.size() == 15,
            "mergeDraftUpdate evicts oversized >1.5 MiB draft");

        // Null removes entry
        Map<String, String> afterNull = UiPrefsCodec.mergeDraftUpdate(drafts, "cc.draft:/w/f2.txt", null, 16);
        check(!afterNull.containsKey("cc.draft:/w/f2.txt") && afterNull.size() == 15,
            "mergeDraftUpdate removes draft on null");
    }

    private static void testUiMapAndAllowlist() {
        for (String key : List.of("ccapp.theme", "ccapp.lang", "ccapp.fs", "ccapp.uifont", "ccapp.readfont",
                "ccapp.ufonts", "cc.ui", "cc.enterKey", "cc.motion", "cc.qbWarn", "cc.qbWarned", "cc_lay_fold",
                "cc.vw.wrap", "cc.vw.mdmode", "cc.vw.htmlmode")) {
            check(UiPrefsCodec.isAllowedPrefKey(key), "isAllowedPrefKey covers core pref key: " + key);
        }
        for (String extra : List.of("cc.ext.gh", "cc.us.warn", "ccapp.navPins", "ccapp.wall",
                "cc.draft:/sdcard/a.md", "cc.vw.draft./sdcard/a.md")) {
            check(UiPrefsCodec.isAllowedPrefKey(extra), "isAllowedPrefKey covers extra/draft key: " + extra);
        }
        check(!UiPrefsCodec.isAllowedPrefKey("cc.unknown.evil"), "isAllowedPrefKey rejects unknown key");
        check(!UiPrefsCodec.isAllowedPrefKey(null), "isAllowedPrefKey rejects null");

        String ui = UiPrefsCodec.withUiField("{}", "extImg", true);
        check(Boolean.TRUE.equals(UiPrefsCodec.parseUiMap(ui).get("extImg")), "withUiField persists extImg=true");
        ui = UiPrefsCodec.withUiField(ui, "motion", "on");
        check("on".equals(UiPrefsCodec.motionModeFromUi(ui)), "motionModeFromUi reads on");
        ui = UiPrefsCodec.withUiField(ui, "extImg", null);
        check(!UiPrefsCodec.parseUiMap(ui).containsKey("extImg"), "withUiField(null) removes extImg field");

        check("auto".equals(UiPrefsCodec.normalizeMotionMode(null)), "normalizeMotionMode(null) == auto");
        check("auto".equals(UiPrefsCodec.normalizeMotionMode("invalid")), "normalizeMotionMode(invalid) == auto");
        check("on".equals(UiPrefsCodec.normalizeMotionMode("on")), "normalizeMotionMode(on) == on");
        check("off".equals(UiPrefsCodec.normalizeMotionMode("off")), "normalizeMotionMode(off) == off");

        check(UiPrefsCodec.DEFAULT_TOPBAR_ORDER.equals(UiPrefsCodec.topbarOrderFromUi("{}")),
            "topbarOrderFromUi returns default 5-key order");
        String customTb = "{\"topbar\":{\"order\":[\"new\",\"files\",\"unknown\"]}}";
        check(List.of("new", "files", "term", "web", "palette").equals(UiPrefsCodec.topbarOrderFromUi(customTb)),
            "topbarOrderFromUi preserves valid prefix and appends remaining default keys");
    }

    private static void testMotionThreeModes() {
        UiMotion.setMode("on");
        check("on".equals(UiMotion.mode()) && UiMotion.enabled(), "UiMotion mode=on forces enabled=true");
        UiMotion.setMode("off");
        check("off".equals(UiMotion.mode()) && !UiMotion.enabled(), "UiMotion mode=off forces enabled=false");
        UiMotion.setMode("auto");
        check("auto".equals(UiMotion.mode()) && UiMotion.enabled(), "UiMotion mode=auto follows system (Stub!=true)");
        UiMotion.setMode("unknown");
        check("auto".equals(UiMotion.mode()), "UiMotion invalid mode normalizes to auto");
        UiMotion.setEnabled(false);
        check("off".equals(UiMotion.mode()) && !UiMotion.enabled(), "UiMotion.setEnabled(false) -> off");
        UiMotion.setEnabled(true);
        check("auto".equals(UiMotion.mode()) && UiMotion.enabled(), "UiMotion.setEnabled(true) -> auto");
    }

    private static void testPaletteCompat() {
        String[] skins = { ThemePrefs.SKIN_SHISE, ThemePrefs.SKIN_NATIVE, ThemePrefs.SKIN_QIUSUO,
            ThemePrefs.SKIN_ZHUYUE };
        String[] keys = { "bg", "card", "field", "line", "fg", "dim", "hint", "accent" };
        for (String skin : skins) {
            for (boolean dark : new boolean[] { false, true }) {
                Map<String, String> prefs = Map.of("skin", skin);
                for (String k : keys) {
                    int c = UiPaletteCompat.palFromPrefs(prefs, dark, k);
                    check((c & 0xFF000000) == 0xFF000000, "UiPaletteCompat opaque color " + skin + "/" + dark + "/" + k);
                }
            }
        }
        int shiseLightBg = UiPaletteCompat.palFromPrefs(Map.of("skin", ThemePrefs.SKIN_SHISE), false, "bg");
        int shiseDarkBg = UiPaletteCompat.palFromPrefs(Map.of("skin", ThemePrefs.SKIN_SHISE), true, "bg");
        check(UiPaletteCompat.palFromPrefs(Map.of("skin", "goucheng"), false, "bg") == shiseLightBg,
            "UiPaletteCompat falls back legacy goucheng light bg to shise light bg");
        check(UiPaletteCompat.palFromPrefs(Map.of("skin", "goucheng"), true, "bg") == shiseDarkBg,
            "UiPaletteCompat falls back legacy goucheng dark bg to shise dark bg");
        String customPalLight = "#f1f2f3,#e1e2e3,#d1d2d3,#c1c2c3,#111213,#414243,#616263,#2152a3";
        check(UiPaletteCompat.palFromPrefs(Map.of("skin", "goucheng", "pal_light", customPalLight), false, "bg") == 0xFFF1F2F3,
            "UiPaletteCompat honors pal_light override after falling back legacy goucheng to shise");
        check(UiPaletteCompat.palFromPrefs(Map.of("skin", ThemePrefs.SKIN_NATIVE, "accent_light", "#123456"),
                false, "accent") == 0xFF123456,
            "UiPaletteCompat honors custom accent_light override");
        boolean threwUnknown = false;
        try {
            UiPaletteCompat.palFromPrefs(Map.of(), false, "nope");
        } catch (IllegalArgumentException expected) {
            threwUnknown = true;
        }
        check(threwUnknown, "UiPaletteCompat throws IllegalArgumentException on unknown key");
    }

    private static void testUserFontCacheHelper() throws Exception {
        check(UserFontCacheHelper.hasValidFontMagic(new byte[] { 0x00, 0x01, 0x00, 0x00 }), "magic TrueType");
        check(UserFontCacheHelper.hasValidFontMagic(new byte[] { 'O', 'T', 'T', 'O' }), "magic OTTO");
        check(UserFontCacheHelper.hasValidFontMagic(new byte[] { 't', 'r', 'u', 'e' }), "magic true");
        check(UserFontCacheHelper.hasValidFontMagic(new byte[] { 't', 't', 'c', 'f' }), "magic ttcf");
        check(UserFontCacheHelper.hasValidFontMagic(new byte[] { 'w', 'O', 'F', '2' }), "magic wOF2");
        check(!UserFontCacheHelper.hasValidFontMagic(new byte[] { '<', 'h', 't', 'm' }), "rejects HTML magic");
        check(!UserFontCacheHelper.hasValidFontMagic(new byte[] { 'O', 'T', 'T' }), "rejects <4 bytes");

        File tmpDir = Files.createTempDirectory("wave0-font-test").toFile();
        try {
            File target = new File(tmpDir, "0123456789ab.font");
            byte[] validTtf = new byte[16];
            validTtf[1] = 0x01; // 00 01 00 00
            check(UserFontCacheHelper.writeCachedFontBytes(target, validTtf) && target.isFile() && target.length() == 16,
                "writeCachedFontBytes atomically writes valid SFNT");
            check(!UserFontCacheHelper.writeCachedFontBytes(target, "<html>not-font</html>".getBytes()),
                "writeCachedFontBytes rejects invalid magic");

            // Minimal WOFF 1.0 wrapping 1 uncompressed 4-byte table -> unpacks to SFNT
            ByteArrayOutputStream woff = new ByteArrayOutputStream();
            woff.write(new byte[] { 'w', 'O', 'F', 'F' }); // signature
            woff.write(new byte[] { 0x00, 0x01, 0x00, 0x00 }); // flavor TrueType
            woff.write(new byte[] { 0, 0, 0, 68 }); // length
            woff.write(new byte[] { 0, 1 }); // numTables = 1
            woff.write(new byte[30]); // rest of 44-byte header
            woff.write(new byte[] { 'h', 'e', 'a', 'd', 0, 0, 0, 64, 0, 0, 0, 4, 0, 0, 0, 4, 0, 0, 0, 0 });
            woff.write(new byte[] { 1, 2, 3, 4 });
            File woffTarget = new File(tmpDir, "abcdef012345.font");
            check(UserFontCacheHelper.writeCachedFontBytes(woffTarget, woff.toByteArray()) && woffTarget.isFile(),
                "writeCachedFontBytes unpacks WOFF 1.0 -> SFNT");
            byte[] stored = Files.readAllBytes(woffTarget.toPath());
            check(stored[0] == 0x00 && stored[1] == 0x01 && stored[2] == 0x00 && stored[3] == 0x00,
                "unpacked WOFF starts with SFNT flavor");
        } finally {
            for (File f : tmpDir.listFiles() == null ? new File[0] : tmpDir.listFiles()) f.delete();
            tmpDir.delete();
        }
    }

    private static void testNativeSaveAsHelpers() {
        check(NativeSaveAsHelper.REQ_NATIVE_SAVE_AS == 1803, "REQ_NATIVE_SAVE_AS == 1803");
        check("/sdcard/a.zip".equals(NativeSaveAsHelper.normalizeSourcePath("/sdcard/a.zip")), "normalizeSourcePath");
        check("report.csv".equals(NativeSaveAsHelper.resolveFileName("/sdcard/report.csv", "", "text/csv")),
            "resolveFileName from path");
        check("export.png".equals(NativeSaveAsHelper.resolveFileName("data:image/png;base64,AA==", "", "image/png")),
            "resolveFileName from data URL");
        check(NativeSaveAsHelper.querySize(null, null) == -1L, "querySize(null, null) == -1L");
        AtomicInteger delCount = new AtomicInteger();
        check(NativeSaveAsHelper.cleanupFailedDestinationCore(true, () -> 12L, () -> { delCount.incrementAndGet(); return true; })
                && delCount.get() == 1,
            "cleanupFailedDestinationCore deletes brand-new failed partial file");
        check(!NativeSaveAsHelper.cleanupFailedDestinationCore(false, () -> 100L, () -> { delCount.incrementAndGet(); return true; })
                && delCount.get() == 1,
            "cleanupFailedDestinationCore preserves pre-existing non-empty file");
        check(NativeSaveAsHelper.deleteIfEmptyCore(() -> 0L, () -> { delCount.incrementAndGet(); return true; })
                && delCount.get() == 2,
            "deleteIfEmptyCore deletes 0-byte file");
    }

    private static void testSkinRulesAndPageMetrics() {
        ThemeTokens shLight = ThemePalettes.forWebSkin(ThemePrefs.SKIN_SHISE, "#4285f4", false, 1.0f, false);
        ThemeTokens zyLight = ThemePalettes.forWebSkin(ThemePrefs.SKIN_ZHUYUE, "#4285f4", false, 1.0f, false);
        ThemeTokens zyDark = ThemePalettes.forWebSkin(ThemePrefs.SKIN_ZHUYUE, "#4285f4", true, 1.0f, false);

        check(shLight.rules.panelBgColor(shLight, false) == shLight.bg2, "shise light panelBgColor == t.bg2");
        check(zyDark.rules.panelBgColor(zyDark, true) == zyDark.bg3, "zhuyue dark panelBgColor == t.bg3");
        check(zyLight.rules.pageBgColor(zyLight, false) == zyLight.bg2, "zhuyue light pageBgColor == t.bg2");
        check(zyDark.rules.pageBgColor(zyDark, true) == zyDark.bg, "zhuyue dark pageBgColor == t.bg");

        String[] skins = { ThemePrefs.SKIN_SHISE, ThemePrefs.SKIN_NATIVE, ThemePrefs.SKIN_QIUSUO,
            ThemePrefs.SKIN_ZHUYUE };
        for (String skin : skins) {
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens t = ThemePalettes.forWebSkin(skin, "#4285f4", dark, 1.0f, false);
                int pageBg = SkinPageMetrics.pageBgColor(t, dark);
                int panelBg = SkinPageMetrics.panelBgColor(t, dark);
                int inputBg = SkinPageMetrics.inputBgColor(t, dark);
                int accentDim = SkinPageMetrics.accentDimColor(t, dark);
                int errBg = SkinPageMetrics.errBtnBgColor(t, dark);
                int onErr = SkinPageMetrics.onErrBtnColor(t, dark);
                check((pageBg & 0xFF000000) == 0xFF000000, "SkinPageMetrics pageBg opaque " + skin + "/" + dark);
                check((panelBg & 0xFF000000) == 0xFF000000, "SkinPageMetrics panelBg opaque " + skin + "/" + dark);
                check((inputBg & 0xFF000000) == 0xFF000000, "SkinPageMetrics inputBg opaque " + skin + "/" + dark);
                check((accentDim & 0xFF000000) == 0xFF000000, "SkinPageMetrics accentDim opaque " + skin + "/" + dark);
                check((errBg & 0xFF000000) == 0xFF000000, "SkinPageMetrics errBtnBg opaque " + skin + "/" + dark);
                check((onErr & 0xFF000000) == 0xFF000000, "SkinPageMetrics onErrBtn opaque " + skin + "/" + dark);
                check(SkinPageMetrics.chipActiveBg(t) != 0 && SkinPageMetrics.chipActiveFg(t) != 0,
                    "SkinPageMetrics chip active colors non-zero " + skin + "/" + dark);
                check(SkinPageMetrics.subnavActiveBg(t) != 0 && SkinPageMetrics.subnavActiveFg(t) != 0,
                    "SkinPageMetrics subnav active colors non-zero " + skin + "/" + dark);
                for (String kind : List.of("ok", "err", "warn", "acc", "muted")) {
                    check(SkinPageMetrics.statusPillBg(t, kind, dark) != 0
                            && SkinPageMetrics.statusPillFg(t, kind, dark) != 0,
                        "SkinPageMetrics statusPill(" + kind + ") non-zero " + skin + "/" + dark);
                }
            }
        }
    }

    private static void testStreamEventCodecWave0() {
        NativeStreamEvent sched = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"sched\",\"taskId\":\"t-1\",\"runId\":\"r-9\",\"status\":\"running\"}");
        check(sched instanceof NativeStreamEvent.SchedSignal s
                && "sched".equals(s.kind())
                && "t-1".equals(s.taskId())
                && "r-9".equals(s.runId())
                && "running".equals(s.status()),
            "StreamEventCodec decodes sched event");

        NativeStreamEvent schedNote = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"sched_note\",\"id\":\"t-2\",\"op\":\"done\"}");
        check(schedNote instanceof NativeStreamEvent.SchedSignal s
                && "sched_note".equals(s.kind())
                && "t-2".equals(s.taskId())
                && "done".equals(s.status()),
            "StreamEventCodec decodes sched_note event with id/op fallbacks");

        NativeStreamEvent caps = StreamEventCodec.decodeStreamEvent("{\"type\":\"caps_updated\"}");
        check(caps instanceof NativeStreamEvent.CapsUpdated, "StreamEventCodec decodes caps_updated event");
    }
}
