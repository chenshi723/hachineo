package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Wave 4 pure-JVM regression tests for SettingsGeneralModels, SettingsProviderModels,
 * SettingsDeviceModels, SettingsOpsModels, and UiPrefsCodec (zero android.* / androidx.* / org.json.* imports).
 */
public final class SettingsModelsWave4Test {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkClose(double actual, double expected, double eps, String msg) {
        if (Math.abs(actual - expected) > eps) {
            throw new AssertionError("FAIL: " + msg + " (expected " + expected + ", got " + actual + ")");
        }
        passed++;
    }

    private static void checkThrowsIae(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    }

    public static void main(String[] args) {
        // 1. SettingsGeneralModels
        testGeneralLanguagesAndStaticOptions();
        testGeneralProfileSanitizationAndRoundtrip();
        testGeneralTopbarConfigTransitionsAndRoundtrip();
        testGeneralMsgActsFontsAndColorMath();

        // 2. SettingsProviderModels
        testProviderParsingFullAndPartial();
        testProviderLoginStatusStartAndBilling();
        testProviderKeyFormDraftAndSavePayload();
        testProviderAutoCompactMath();

        // 3. SettingsDeviceModels
        testDeviceCoreSettingsAndExecMode();
        testDeviceMemGuardWhitelistAndMemStatus();
        testDeviceBgFreezePrivAndAuditCap();
        testDeviceNotifyToolsA11yAndFontId();

        // 4. SettingsOpsModels
        testOpsStorageReportAndCleanResult();
        testOpsUpdateStatusAndCliVersions();
        testOpsTroubleshootingLedgerRuntimeAndBytes();

        // 5. UiPrefsCodec
        testUiPrefsCodecDraftLruAliasesAndUiHelpers();

        // 6. R-120 SettingsEnvelope & single-parse Map projection contracts
        testR120SettingsEnvelopeAndObjectProjections();

        // 7. R-122 ProviderKeyFormRules & maxConcurrency single-source-of-truth contracts
        testR122ProviderFormMaxConcurrencyConsolidation();

        System.out.println("PASS SettingsModelsWave4Test (" + passed + " assertions)");
    }

    // ── 1. SettingsGeneralModels ──────────────────────────────────────────

    private static void testGeneralLanguagesAndStaticOptions() {
        check(SettingsGeneralModels.LANGUAGES.size() == 10, "LANGUAGES has exactly 10 entries");
        List<String> expectedCodes = List.of("zh", "zh-Hant", "en", "fr", "es", "ru", "ar", "ja", "ko", "id");
        List<String> expectedNames = List.of(
            "简体中文", "繁體中文", "English", "Français", "Español",
            "Русский", "العربية", "日本語", "한국어", "Bahasa Indonesia"
        );
        int rtlCount = 0;
        for (int i = 0; i < expectedCodes.size(); i++) {
            SettingsGeneralModels.LangOption lo = SettingsGeneralModels.LANGUAGES.get(i);
            check(expectedCodes.get(i).equals(lo.code()), "language code at " + i + ": " + expectedCodes.get(i));
            check(expectedNames.get(i).equals(lo.nativeName()), "native name at " + i + ": " + expectedNames.get(i));
            boolean expectRtl = "ar".equals(lo.code());
            check(lo.rtl() == expectRtl, "rtl flag for " + lo.code());
            if (lo.rtl()) rtlCount++;
        }
        check(rtlCount == 1, "only ar is RTL among 10 languages");

        SettingsGeneralModels.LangOption ar = SettingsGeneralModels.findLanguage("ar");
        check(ar != null && ar.rtl() && "العربية".equals(ar.nativeName()), "findLanguage(ar) returns RTL Arabic");
        check(SettingsGeneralModels.findLanguage("zh-Hant") != null && !SettingsGeneralModels.findLanguage("zh-Hant").rtl(),
            "findLanguage(zh-Hant) returns LTR Traditional Chinese");
        check(SettingsGeneralModels.findLanguage("de") == null
            && SettingsGeneralModels.findLanguage("") == null
            && SettingsGeneralModels.findLanguage(null) == null,
            "findLanguage returns null for unsupported/empty/null");

        check("auto".equals(SettingsGeneralModels.normalizeLangPref(null)), "normalizeLangPref(null) -> auto");
        check("auto".equals(SettingsGeneralModels.normalizeLangPref("")), "normalizeLangPref(empty) -> auto");
        check("auto".equals(SettingsGeneralModels.normalizeLangPref("auto")), "normalizeLangPref(auto) -> auto");
        check("auto".equals(SettingsGeneralModels.normalizeLangPref("de")), "normalizeLangPref(unknown) -> auto");
        check("ar".equals(SettingsGeneralModels.normalizeLangPref("ar")), "normalizeLangPref(ar) preserved");
        check("zh-Hant".equals(SettingsGeneralModels.normalizeLangPref("zh-Hant")), "normalizeLangPref(zh-Hant) preserved");

        check(SettingsGeneralModels.UI_FONT_OPTIONS.size() == 2
            && SettingsGeneralModels.READ_FONT_OPTIONS.size() == 2
            && SettingsGeneralModels.MODE_OPTIONS.size() == 3
            && SettingsGeneralModels.FONT_SIZE_OPTIONS.size() == 4
            && SettingsGeneralModels.MOTION_OPTIONS.size() == 3
            && SettingsGeneralModels.ENTER_KEY_OPTIONS.size() == 2,
            "static general choice option list sizes");
        check(SettingsGeneralModels.MAX_PROFILE_NAME_CHARS == 24
            && SettingsGeneralModels.MAX_AVATAR_DATA_URL_CHARS == 65536
            && SettingsGeneralModels.FONT_MAX_COUNT == 10
            && SettingsGeneralModels.FONT_MAX_BYTES == 40L * 1024L * 1024L,
            "general model boundary constants");
    }

    private static void testGeneralProfileSanitizationAndRoundtrip() {
        // Control chars (<0x20 and 0x7F) stripped, trimmed, clamped to 24 chars
        check("".equals(SettingsGeneralModels.sanitizeProfileName(null)), "sanitizeProfileName(null)");
        check("AliceBob".equals(SettingsGeneralModels.sanitizeProfileName("  \u0000\u0007Alice\t\n\r\u001FBob\u007F  ")),
            "sanitizeProfileName strips control chars and trims");
        String raw30 = "abcdefghijklmnopqrstuvwxyz1234";
        String clamped = SettingsGeneralModels.sanitizeProfileName(raw30);
        check(clamped.length() == 24 && "abcdefghijklmnopqrstuvwx".equals(clamped),
            "sanitizeProfileName clamps ASCII to 24 chars");
        String cjk30 = "哈".repeat(30);
        check(SettingsGeneralModels.sanitizeProfileName(cjk30).length() == 24,
            "sanitizeProfileName clamps CJK to 24 chars");

        // Raster avatar data URLs accepted (all 6 raster subtypes, case-insensitive, trimmed)
        String pngUrl = "data:image/png;base64,iVBORw0KGgo=";
        check(pngUrl.equals(SettingsGeneralModels.sanitizeAvatarDataUrl("  " + pngUrl + "  ")), "accepts png data URL");
        check("data:image/jpeg;base64,ABCD".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("data:image/jpeg;base64,ABCD")), "accepts jpeg");
        check("data:image/jpg;base64,ABCD==".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("data:image/jpg;base64,ABCD==")), "accepts jpg");
        check("data:image/gif;base64,R0lGODlh".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("data:image/gif;base64,R0lGODlh")), "accepts gif");
        check("data:image/webp;base64,UklGRg==".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("data:image/webp;base64,UklGRg==")), "accepts webp");
        check("data:image/avif;base64,AAAA".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("data:image/avif;base64,AAAA")), "accepts avif");
        check("DATA:IMAGE/BMP;BASE64,Qk0=".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("DATA:IMAGE/BMP;BASE64,Qk0=")), "accepts case-insensitive bmp");

        // Unsafe / non-raster schemes rejected
        check("".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=")),
            "rejects svg+xml data URL");
        check("".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("javascript:alert(1)")),
            "rejects javascript: URL");
        check("".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("https://example.com/a.png")),
            "rejects remote https URL");
        check("".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("data:text/html;base64,PGgxPg==")),
            "rejects text/html data URL");
        check("".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("data:image/png;base64,bad*char")),
            "rejects non-base64 chars");
        check("".equals(SettingsGeneralModels.sanitizeAvatarDataUrl("data:image/png;base64,AA===")),
            "rejects >2 padding '=' chars");
        check("".equals(SettingsGeneralModels.sanitizeAvatarDataUrl(null)), "rejects null avatar");

        // Exact 64 KiB boundary: 65536 accepted, 65537 rejected
        String prefix = "data:image/png;base64,";
        String exact64k = prefix + "A".repeat(SettingsGeneralModels.MAX_AVATAR_DATA_URL_CHARS - prefix.length());
        String over64k = exact64k + "A";
        check(exact64k.length() == 65536 && exact64k.equals(SettingsGeneralModels.sanitizeAvatarDataUrl(exact64k)),
            "accepts avatar at exact 64 KiB cap (65536 chars)");
        check(over64k.length() == 65537 && "".equals(SettingsGeneralModels.sanitizeAvatarDataUrl(over64k)),
            "rejects avatar exceeding 64 KiB cap (65537 chars)");

        // ProfileData displayName, initial, JSON roundtrip, corrupt JSON fallback
        check(SettingsGeneralModels.ProfileData.EMPTY.isEmpty(), "ProfileData.EMPTY isEmpty");
        SettingsGeneralModels.ProfileData p = new SettingsGeneralModels.ProfileData("  \u0001Mia\u007F ", pngUrl);
        check(!p.isEmpty() && "Mia".equals(p.name()) && pngUrl.equals(p.avatarDataUrl()), "ProfileData constructor sanitizes");
        check("Mia".equals(p.displayName("alice@x.com", "Fallback")), "displayName prefers profile name");
        check("M".equals(p.initial("alice@x.com", "Fallback")), "initial uses profile name");

        SettingsGeneralModels.ProfileData empty = SettingsGeneralModels.ProfileData.EMPTY;
        check("alice".equals(empty.displayName("alice@example.com", "Fallback")), "displayName extracts email local part");
        check("A".equals(empty.initial("alice@example.com", "Fallback")), "initial uppercases email local part");
        check("Fallback".equals(empty.displayName("   ", "Fallback")), "displayName falls back to fallbackLabel");
        check("HachiNeo".equals(empty.displayName("", "")), "displayName falls back to HachiNeo");
        check("H".equals(empty.initial("", "")), "initial falls back to H");

        String json = p.toJson();
        SettingsGeneralModels.ProfileData rt = SettingsGeneralModels.ProfileData.parse(json);
        check(p.equals(rt), "ProfileData JSON roundtrip preserves name & avatar");
        check("{}".equals(SettingsGeneralModels.ProfileData.EMPTY.toJson()), "EMPTY.toJson() is {}");

        SettingsGeneralModels.ProfileData sanitizedJson = SettingsGeneralModels.ProfileData.parse(
            "{\"name\":\"Bob\\n\\t\",\"av\":\"data:image/svg+xml;base64,PHN2Zz4=\"}"
        );
        check("Bob".equals(sanitizedJson.name()) && "".equals(sanitizedJson.avatarDataUrl()),
            "ProfileData.parse sanitizes SVG avatar and control chars");
        check(SettingsGeneralModels.ProfileData.EMPTY.equals(SettingsGeneralModels.ProfileData.parse("{bad json")),
            "ProfileData.parse returns EMPTY on malformed JSON");
        check(SettingsGeneralModels.ProfileData.EMPTY.equals(SettingsGeneralModels.ProfileData.parse("   ")),
            "ProfileData.parse returns EMPTY on blank string");
    }

    private static void testGeneralTopbarConfigTransitionsAndRoundtrip() {
        SettingsGeneralModels.TopbarConfig def = SettingsGeneralModels.TopbarConfig.DEFAULT;
        check(def.isDefault() && def.order().equals(SettingsGeneralModels.TOPBAR_DEFAULT_ORDER)
            && def.pin().isEmpty() && def.off().isEmpty() && def.toUiPatchValue() == null,
            "TopbarConfig.DEFAULT invariants");

        // normalizeState aliases: pin / fold / menu / off / hide
        check("pin".equals(SettingsGeneralModels.TopbarConfig.normalizeState("pin")), "normalizeState(pin)");
        check("fold".equals(SettingsGeneralModels.TopbarConfig.normalizeState("fold")), "normalizeState(fold)");
        check("fold".equals(SettingsGeneralModels.TopbarConfig.normalizeState("menu")), "normalizeState(menu -> fold)");
        check("off".equals(SettingsGeneralModels.TopbarConfig.normalizeState("off")), "normalizeState(off)");
        check("off".equals(SettingsGeneralModels.TopbarConfig.normalizeState("hide")), "normalizeState(hide -> off)");
        check("fold".equals(SettingsGeneralModels.TopbarConfig.normalizeState("bogus")), "normalizeState(unknown -> fold)");
        check("fold".equals(SettingsGeneralModels.TopbarConfig.normalizeState(null)), "normalizeState(null -> fold)");

        // Constructor sanitization: filters unknown, deduplicates, completes missing, off beats pin
        SettingsGeneralModels.TopbarConfig sanitized = new SettingsGeneralModels.TopbarConfig(
            List.of("new", "bogus", "new", "files"),
            List.of("files", "term", "ghost"),
            List.of("term", "ghost")
        );
        check(List.of("new", "files", "term", "web", "palette").equals(sanitized.order()),
            "TopbarConfig order filters unknown, deduplicates, appends missing");
        check(List.of("files").equals(sanitized.pin()) && List.of("term").equals(sanitized.off()),
            "TopbarConfig off takes precedence over pin");
        check(List.of("files", "new", "web", "palette", "term").equals(sanitized.groupedOrder()),
            "groupedOrder groups into pin + fold + off preserving relative order");

        // Group transitions: pin appends to pin; hide/off prepends to off; menu/fold prepends to fold
        SettingsGeneralModels.TopbarConfig c1 = def.setState("web", "pin").setState("files", "pin");
        check(List.of("web", "files").equals(c1.groupItems("pin")), "pin appends to pin group");
        check(List.of("term", "palette", "new").equals(c1.groupItems("menu")), "groupItems(menu) matches fold group");

        SettingsGeneralModels.TopbarConfig c2 = c1.setState("new", "hide").setState("palette", "off");
        check(List.of("palette", "new").equals(c2.groupItems("off")), "off/hide prepends to off group");
        check("off".equals(c2.stateOf("new")) && "off".equals(c2.stateOf("palette")), "stateOf off items");

        SettingsGeneralModels.TopbarConfig c3 = c2.setState("new", "menu");
        check(List.of("new", "term").equals(c3.groupItems("fold")), "menu/fold prepends to fold group");
        check(List.of("web", "files", "new", "term", "palette").equals(c3.order()),
            "setState rebuilds order as [pin..., fold..., off...]");

        // No-ops on unknown id / same state
        check(c3 == c3.setState("unknown", "pin"), "setState ignores unknown id");
        check(c3 == c3.setState(null, "pin"), "setState ignores null id");
        check(c3 == c3.setState("web", "pin"), "setState no-op when state unchanged");

        // reorder & moveWithinGroup
        SettingsGeneralModels.TopbarConfig c4 = c3.reorder("pin", 0, 1);
        check(List.of("files", "web").equals(c4.groupItems("pin")), "reorder swaps items inside pin group");
        check(c4 == c4.reorder("pin", -1, 0) && c4 == c4.reorder("pin", 0, 5) && c4 == c4.reorder("pin", 1, 1),
            "reorder ignores out-of-bounds and identical indices");

        SettingsGeneralModels.TopbarConfig c5 = c4.moveWithinGroup("web", -1);
        check(List.of("web", "files").equals(c5.groupItems("pin")), "moveWithinGroup(-1) moves up");
        SettingsGeneralModels.TopbarConfig c6 = c5.moveWithinGroup("new", +1);
        check(List.of("term", "new").equals(c6.groupItems("fold")), "moveWithinGroup(+1) moves down");
        check(c6 == c6.moveWithinGroup("web", -1) && c6 == c6.moveWithinGroup("web", 0)
            && c6 == c6.moveWithinGroup("nope", 1),
            "moveWithinGroup boundary/zero/unknown no-ops");

        // JSON & Map roundtrip
        check(!c6.isDefault() && c6.toUiPatchValue() != null, "non-default TopbarConfig emits patch value");
        String tbJson = JsonWriter.stringify(c6.toJsonObj());
        SettingsGeneralModels.TopbarConfig parsedStr = SettingsGeneralModels.TopbarConfig.parse(tbJson);
        SettingsGeneralModels.TopbarConfig parsedMap = SettingsGeneralModels.TopbarConfig.parse(c6.toJsonObj());
        check(c6.equals(parsedStr) && c6.equals(parsedMap), "TopbarConfig roundtrips via JSON string and Map");
        check(def.equals(SettingsGeneralModels.TopbarConfig.parse(null))
            && def.equals(SettingsGeneralModels.TopbarConfig.parse("  "))
            && def.equals(SettingsGeneralModels.TopbarConfig.parse("{bad"))
            && def.equals(SettingsGeneralModels.TopbarConfig.parse(Map.of())),
            "TopbarConfig.parse falls back to DEFAULT on null/blank/invalid/empty");
    }

    private static void testGeneralMsgActsFontsAndColorMath() {
        // MsgActsConfig
        SettingsGeneralModels.MsgActsConfig defActs = SettingsGeneralModels.MsgActsConfig.DEFAULT;
        check(defActs.isDefault() && defActs.toUiPatchValue() == null, "MsgActsConfig.DEFAULT");
        SettingsGeneralModels.MsgActsConfig toggled = defActs.toggle(true, "resend").toggle(false, "share");
        check(!toggled.isDefault() && toggled.isHidden(true, "resend") && !toggled.isHidden(true, "copy")
            && toggled.isHidden(false, "share") && !toggled.isHidden(false, "del"),
            "MsgActsConfig.toggle adds hidden actions");
        check(toggled == toggled.toggle(true, "share") && toggled == toggled.toggle(false, "resend"),
            "MsgActsConfig.toggle rejects cross-role invalid action");

        Map<String, Object> patch = toggled.toUiPatchValue();
        check(patch != null && toggled.equals(SettingsGeneralModels.MsgActsConfig.parse(patch)),
            "MsgActsConfig toUiPatchValue -> parse roundtrip");
        SettingsGeneralModels.MsgActsConfig backToDef = toggled.toggle(true, "resend").toggle(false, "share");
        check(backToDef.isDefault() && backToDef.toUiPatchValue() == null,
            "MsgActsConfig toggling back returns to default");

        SettingsGeneralModels.MsgActsConfig filtered = SettingsGeneralModels.MsgActsConfig.parse(
            Map.of("user", List.of("copy", "copy", "share", "bogus"), "bot", List.of("mark", "resend", "mark"))
        );
        check(List.of("copy").equals(filtered.hiddenUser()) && List.of("mark").equals(filtered.hiddenBot()),
            "MsgActsConfig.parse filters invalid actions and deduplicates");
        check(defActs.equals(SettingsGeneralModels.MsgActsConfig.parse(null)), "MsgActsConfig.parse(null) -> DEFAULT");

        // UserFontItem & parseFontsList
        check(SettingsGeneralModels.UserFontItem.isValidId("0123456789ab"), "valid 12-hex font id");
        check(!SettingsGeneralModels.UserFontItem.isValidId("0123456789AB"), "uppercase rejected by UserFontItem.isValidId");
        check(!SettingsGeneralModels.UserFontItem.isValidId("0123456789a")
            && !SettingsGeneralModels.UserFontItem.isValidId("0123456789abc")
            && !SettingsGeneralModels.UserFontItem.isValidId("0123456789ag")
            && !SettingsGeneralModels.UserFontItem.isValidId(null),
            "invalid font ids rejected");

        String fontsJson = "{"
            + "\"items\":["
            + "  {\"id\":\"AABBCCDDEEFF\",\"name\":\"LXGW WenKai\",\"family\":\"CCU Custom\",\"size\":512000,\"fmt\":\"WOFF2\"},"
            + "  {\"id\":\"0123456789ab\",\"file\":\"mono.otf\",\"size\":-50,\"ext\":\"badext\"},"
            + "  {\"id\":\"short\",\"name\":\"SkipMe\"}"
            + "]}";
        SettingsGeneralModels.FontsList fl = SettingsGeneralModels.parseFontsList(fontsJson);
        check(fl.error().isEmpty() && fl.items().size() == 2, "parseFontsList keeps 2 valid items, skips invalid id");
        SettingsGeneralModels.UserFontItem f0 = fl.items().get(0);
        check("aabbccddeeff".equals(f0.id()) && "u:aabbccddeeff".equals(f0.prefValue())
            && "LXGW WenKai".equals(f0.name()) && "CCU Custom".equals(f0.family())
            && f0.sizeBytes() == 512000L && "woff2".equals(f0.ext()),
            "parseFontsList lowercases id/ext and parses fields");
        SettingsGeneralModels.UserFontItem f1 = fl.items().get(1);
        check("mono.otf".equals(f1.name()) && "CCU 0123456789ab".equals(f1.family())
            && f1.sizeBytes() == 0L && "ttf".equals(f1.ext()),
            "parseFontsList fallback name/family/size/ext");
        check(f0.equals(fl.findByPref("u:aabbccddeeff"))
            && fl.findByPref("aabbccddeeff") == null
            && fl.findByPref("u:missing") == null
            && fl.findByPref(null) == null,
            "FontsList.findByPref");
        check(SettingsGeneralModels.FontsList.EMPTY.equals(SettingsGeneralModels.parseFontsList("  ")),
            "parseFontsList blank -> EMPTY");
        SettingsGeneralModels.FontsList errFl = SettingsGeneralModels.parseFontsList("{bad");
        check(errFl.items().isEmpty() && !errFl.error().isEmpty(), "parseFontsList malformed returns error");

        // ACCENT_PRESETS & normalizeHex6
        check(SettingsGeneralModels.ACCENT_PRESETS.size() == 8, "ACCENT_PRESETS has 8 presets");
        for (SettingsGeneralModels.AccentPreset ap : SettingsGeneralModels.ACCENT_PRESETS) {
            check(SettingsGeneralModels.isPresetAccent(ap.hex()), "isPresetAccent true for " + ap.hex());
            check(ap.hex().equals(SettingsGeneralModels.normalizeHex6(ap.hex().toUpperCase())),
                "preset hex is canonical lowercase #rrggbb: " + ap.hex());
        }
        check(SettingsGeneralModels.isPresetAccent("4285F4")
            && SettingsGeneralModels.isPresetAccent("#FF4285F4")
            && !SettingsGeneralModels.isPresetAccent("#123456")
            && !SettingsGeneralModels.isPresetAccent(""),
            "isPresetAccent accepts bare/ARGB hex and rejects non-presets");

        check("#4285f4".equals(SettingsGeneralModels.normalizeHex6(" #4285F4 ")), "normalizeHex6 trimmed #6");
        check("#4285f4".equals(SettingsGeneralModels.normalizeHex6("4285F4")), "normalizeHex6 bare 6");
        check("#4285f4".equals(SettingsGeneralModels.normalizeHex6("#804285F4")), "normalizeHex6 #8 ARGB strips alpha");
        check("".equals(SettingsGeneralModels.normalizeHex6("#fff"))
            && "".equals(SettingsGeneralModels.normalizeHex6("#12345g"))
            && "".equals(SettingsGeneralModels.normalizeHex6("12345678"))
            && "".equals(SettingsGeneralModels.normalizeHex6(null)),
            "normalizeHex6 rejects short/non-hex/bare8/null");

        check(SettingsGeneralModels.hexToRgb("#4285f4", 0) == 0xFF4285F4, "hexToRgb valid");
        check(SettingsGeneralModels.hexToRgb("bad", 0xFF112233) == 0xFF112233, "hexToRgb fallback");
        check("#00ff80".equals(SettingsGeneralModels.rgbToHex(-10, 300, 128)), "rgbToHex clamps channels to 0..255");

        // HSV <-> RGB <-> Hex roundtrips across all 8 presets & primary/corner colors
        List<String> roundtripHexes = new ArrayList<>(List.of(
            "#000000", "#ffffff", "#808080", "#ff0000", "#ffff00", "#00ff00", "#00ffff", "#0000ff", "#ff00ff"
        ));
        for (SettingsGeneralModels.AccentPreset ap : SettingsGeneralModels.ACCENT_PRESETS) roundtripHexes.add(ap.hex());
        for (String hex : roundtripHexes) {
            int argb = SettingsGeneralModels.hexToRgb(hex, 0);
            float[] hsv = SettingsGeneralModels.rgbToHsv(argb);
            check(hsv[0] >= 0f && hsv[0] < 360f && hsv[1] >= 0f && hsv[1] <= 1f && hsv[2] >= 0f && hsv[2] <= 1f,
                "rgbToHsv range valid for " + hex);
            String rtHex = SettingsGeneralModels.hsvToHex(hsv[0], hsv[1], hsv[2]);
            check(hex.equals(rtHex), "HSV<->RGB<->Hex exact roundtrip for " + hex + " (got " + rtHex + ")");
        }
        // Check exact hues of primaries
        checkClose(SettingsGeneralModels.hexToHsv("#ff0000")[0], 0f, 1e-4, "red H=0");
        checkClose(SettingsGeneralModels.hexToHsv("#ffff00")[0], 60f, 1e-4, "yellow H=60");
        checkClose(SettingsGeneralModels.hexToHsv("#00ff00")[0], 120f, 1e-4, "green H=120");
        checkClose(SettingsGeneralModels.hexToHsv("#00ffff")[0], 180f, 1e-4, "cyan H=180");
        checkClose(SettingsGeneralModels.hexToHsv("#0000ff")[0], 240f, 1e-4, "blue H=240");
        checkClose(SettingsGeneralModels.hexToHsv("#ff00ff")[0], 300f, 1e-4, "magenta H=300");

        // Hue wrap-around & NaN / out-of-range clamping
        check("#ff00ff".equals(SettingsGeneralModels.hsvToHex(-60f, 1f, 1f)), "hsvToHex wraps -60 -> 300 (magenta)");
        check("#ffff00".equals(SettingsGeneralModels.hsvToHex(420f, 1f, 1f)), "hsvToHex wraps 420 -> 60 (yellow)");
        check("#ff0000".equals(SettingsGeneralModels.hsvToHex(360f, 1.5f, 2f)), "hsvToHex wraps 360 and clamps s/v");
        check("#000000".equals(SettingsGeneralModels.hsvToHex(Float.NaN, Float.NaN, Float.NaN)), "hsvToHex NaN safe -> black");
        check("#4285f4".equals(SettingsGeneralModels.hsvToHex(
            SettingsGeneralModels.hexToHsv("invalid")[0],
            SettingsGeneralModels.hexToHsv("invalid")[1],
            SettingsGeneralModels.hexToHsv("invalid")[2])),
            "hexToHsv invalid falls back to DEFAULT_ACCENT_HEX");
    }

    // ── 2. SettingsProviderModels ─────────────────────────────────────────

    private static void testProviderParsingFullAndPartial() {
        String fullJson = "{"
            + "\"active\":\"custom1\",\"migratedFrom\":\"legacy\",\"configFound\":true,"
            + "\"providers\":["
            + "  {\"id\":\"agy\",\"label\":\"Antigravity 账号\",\"labelEn\":\"Antigravity\",\"group\":\"antigravity\","
            + "   \"login\":true,\"nativeModels\":true,\"active\":false,\"hint\":\"登录即可\",\"hintEn\":\"Sign in\"},"
            + "  {\"id\":\"anthropic\",\"label\":\"Anthropic\",\"protocol\":\"anthropic\",\"hasKey\":true,"
            + "   \"keyTail\":\"9f3a\",\"keyUrl\":\"https://console.anthropic.com/keys\",\"active\":false},"
            + "  {\"id\":\"custom1\",\"label\":\"自建网关\",\"labelEn\":\"Custom GW\",\"group\":\"custom\","
            + "   \"custom\":true,\"protocol\":\"openai\",\"baseUrl\":\"https://api.example.com/v1\","
            + "   \"modelsUrl\":\"https://api.example.com/v1/models\",\"authStyle\":\"bearer\","
            + "   \"defaultModel\":\"gpt-4o\",\"fastModel\":\"gpt-4o-mini\",\"inlineImages\":true,"
            + "   \"contextWindow\":262144,\"maxConcurrency\":4,"
            + "   \"extraModels\":[{\"id\":\"o3\",\"contextWindow\":200000},{\"id\":\"o3-mini\",\"contextWindow\":-10},{\"id\":\"  \"}],"
            + "   \"keyUrl\":\"javascript:alert(1)\",\"hasKey\":true,\"active\":true},"
            + "  {\"id\":\"\",\"label\":\"SkipEmpty\"}"
            + "]}";
        SettingsProviderModels.ProvidersData pd = SettingsProviderModels.parseProviders(fullJson);
        check("custom1".equals(pd.activeId()) && "legacy".equals(pd.migratedFrom()) && pd.configFound(),
            "parseProviders metadata");
        check(pd.providers().size() == 3, "parseProviders keeps 3 entries, skips empty id");

        SettingsProviderModels.ProviderEntry agy = pd.find("agy");
        SettingsProviderModels.ProviderEntry ant = pd.find("anthropic");
        SettingsProviderModels.ProviderEntry cus = pd.find("custom1");
        check(agy != null && ant != null && cus != null && pd.find("missing") == null && pd.find("") == null,
            "ProvidersData.find");
        check(cus.equals(pd.activeEntry()), "activeEntry returns activeId match");

        check("Antigravity".equals(agy.localizedLabel(true)) && "Antigravity 账号".equals(agy.localizedLabel(false))
            && "Sign in".equals(agy.localizedHint(true)) && "登录即可".equals(agy.localizedHint(false)),
            "ProviderEntry localizedLabel and localizedHint");
        check(agy.supportsLogin() && !agy.supportsBilling() && agy.autoExpanded(),
            "inactive login provider supportsLogin, !supportsBilling, autoExpanded=true");
        check(!ant.supportsLogin() && ant.supportsBilling()
            && "https://console.anthropic.com/keys".equals(ant.keyUrl()) && ant.autoExpanded(),
            "inactive keyed provider supportsBilling, preserves https keyUrl, autoExpanded=true");
        check(cus.custom() && cus.isOpenAi() && cus.supportsBilling() && !cus.autoExpanded()
            && "".equals(cus.keyUrl()) && cus.inlineImages() && cus.contextWindow() == 262144
            && cus.maxConcurrency() == 4,
            "active custom openai provider: autoExpanded=false, javascript: keyUrl stripped");
        check(cus.extraModels().size() == 2 && cus.extraModels().get(1).contextWindow() == 0
            && "o3 200000\no3-mini".equals(cus.extraModelsText()),
            "extraModels clamps negative window, skips blank id, formats extraModelsText");

        // Active but unconfigured (neither login nor hasKey) auto-expands
        SettingsProviderModels.ProvidersData uncfg = SettingsProviderModels.parseProviders(
            "{\"providers\":[{\"id\":\"p1\",\"active\":true,\"login\":false,\"hasKey\":false}]}");
        check(uncfg.activeEntry() != null && "p1".equals(uncfg.activeEntry().id())
            && uncfg.activeEntry().autoExpanded(),
            "active provider without login/key stays autoExpanded, activeEntry falls back to p.active()");

        // Partial/empty payload defaults
        SettingsProviderModels.ProvidersData partial = SettingsProviderModels.parseProviders(
            "{\"providers\":[{\"id\":\"min\"}]}");
        SettingsProviderModels.ProviderEntry min = partial.activeEntry();
        check(min != null && "min".equals(min.label()) && "antigravity".equals(min.group())
            && "".equals(min.extraModelsText()),
            "partial provider defaults label=id, group=antigravity");
        check(SettingsProviderModels.parseProviders("{}").activeEntry() == null,
            "empty providers activeEntry is null");
        checkThrowsIae(() -> SettingsProviderModels.parseProviders("{bad"),
            "parseProviders throws IAE on malformed JSON");
    }

    private static void testProviderLoginStatusStartAndBilling() {
        // parseLoginStatus with VerificationRequired, URL scheme validation, quota limits, lastFailed
        String statusJson = "{"
            + "\"loggedIn\":true,\"unknown\":false,\"stale\":true,\"authMethod\":\"oauth\","
            + "\"email\":\"dev@example.com\",\"org\":\"Acme\",\"plan\":\"pro\","
            + "\"pending\":true,\"waitingCode\":false,\"codeSent\":false,"
            + "\"url\":\"https://accounts.example.com/auth?k=1\","
            + "\"verificationRequired\":true,\"verifyUrl\":\"http://verify.example.com/step\","
            + "\"error\":\"warn\",\"last\":{\"ok\":false},"
            + "\"limits\":{\"at\":1700000000000,\"credits\":120,"
            + "  \"fiveHour\":{\"id\":\"5h\",\"used\":42.5,\"resetsAt\":1700010000},"
            + "  \"groups\":[{\"key\":\"gemini\",\"shortName\":\"Gemini\",\"sevenDay\":{\"used\":30}}]}"
            + "}";
        SettingsProviderModels.LoginStatus ls = SettingsProviderModels.parseLoginStatus(statusJson);
        check(ls.loggedIn() && !ls.unknown() && ls.stale() && "oauth".equals(ls.authMethod())
            && "dev@example.com".equals(ls.email()) && "Acme".equals(ls.org()) && "pro".equals(ls.plan()),
            "parseLoginStatus account fields");
        check(ls.pending() && ls.verificationRequired() && ls.lastFailed()
            && "https://accounts.example.com/auth?k=1".equals(ls.authUrl())
            && "http://verify.example.com/step".equals(ls.verifyUrl())
            && ls.needsCode(),
            "parseLoginStatus pending/verification/lastFailed/needsCode");
        check(ls.limits() != null && ls.limits().credits() == 120
            && ls.limits().fiveHour() != null && ls.limits().fiveHour().usedPercentRounded() == 43
            && ls.limits().groups().size() == 1,
            "parseLoginStatus parses nested QuotaLimits");

        // URL scheme rejection & needsCode combinations
        SettingsProviderModels.LoginStatus unsafeUrls = SettingsProviderModels.parseLoginStatus(
            "{\"loggedIn\":false,\"pending\":true,\"waitingCode\":false,\"codeSent\":false,"
            + "\"url\":\"javascript:alert(1)\",\"verifyUrl\":\"file:///etc/passwd\",\"last\":{\"ok\":true},"
            + "\"limits\":{\"credits\":99}}");
        check("".equals(unsafeUrls.authUrl()) && "".equals(unsafeUrls.verifyUrl())
            && !unsafeUrls.needsCode() && !unsafeUrls.lastFailed() && unsafeUrls.limits() == null,
            "unsafe URLs stripped, needsCode false without valid url/waitingCode, loggedOut limits=null");

        SettingsProviderModels.LoginStatus codeSent = SettingsProviderModels.parseLoginStatus(
            "{\"pending\":true,\"waitingCode\":false,\"codeSent\":true,\"url\":\"https://ok.example/a\"}");
        check(!codeSent.needsCode(), "needsCode false when codeSent=true and !waitingCode");
        SettingsProviderModels.LoginStatus waiting = SettingsProviderModels.parseLoginStatus(
            "{\"pending\":true,\"waitingCode\":true,\"codeSent\":true}");
        check(waiting.needsCode(), "needsCode true when pending && waitingCode");

        // parseLoginStart: url vs manualUrl fallback, VerificationRequired, URL scheme validation
        SettingsProviderModels.LoginStartInfo startFallback = SettingsProviderModels.parseLoginStart(
            "{\"ok\":true,\"pending\":true,\"alreadyLoggedIn\":false,\"waitingCode\":true,"
            + "\"verificationRequired\":true,\"url\":\"javascript:evil()\","
            + "\"manualUrl\":\"https://auth.example.com/manual\",\"verifyUrl\":\"https://v.example.com/go\","
            + "\"hint\":\"copy code\",\"error\":\"fallback err\"}");
        check(startFallback.ok() && startFallback.pending() && startFallback.waitingCode()
            && startFallback.verificationRequired()
            && "https://auth.example.com/manual".equals(startFallback.authUrl())
            && "https://v.example.com/go".equals(startFallback.verifyUrl())
            && "personal".equals(startFallback.method())
            && "fallback err".equals(startFallback.message()),
            "parseLoginStart falls back from unsafe url to manualUrl and error->message");

        String hugeUrl = "https://example.com/" + "a".repeat(4100);
        check("".equals(SettingsProviderModels.safeHttpUrl(hugeUrl)), "safeHttpUrl rejects >4096 char URL");
        check("".equals(SettingsProviderModels.safeHttpUrl("ftp://example.com/x")), "safeHttpUrl rejects ftp://");

        // parseBilling: today + old + tokOld, currency sanitization, negative clamping, error case
        long nowMs = System.currentTimeMillis();
        String billingJson = "{"
            + "\"id\":\"deepseek\",\"kind\":\"token\",\"hasKey\":true,\"since\":1700000000000,"
            + "\"todayCost\":1.25,\"balance\":48.5,\"currency\":\"USD123!@#extra\","
            + "\"tok\":[[" + nowMs + ",1000,500,200],[1000000,300,200,100]],"
            + "\"tokOld\":{\"in\":400,\"out\":100,\"cache\":50}"
            + "}";
        SettingsProviderModels.BillingSummary bs = SettingsProviderModels.parseBilling(billingJson, TimeZone.getTimeZone("UTC"));
        check("deepseek".equals(bs.providerId()) && "token".equals(bs.kind()) && bs.supported() && bs.hasKey()
            && bs.hasTok() && bs.todayTokens() == 1700L && bs.totalTokens() == 2850L
            && "USDextra".equals(bs.currency()),
            "parseBilling aggregates today/total tokens and sanitizes currency to <=8 ASCII letters");
        checkClose(bs.todayCost(), 1.25, 1e-6, "parseBilling todayCost");
        checkClose(bs.balance(), 48.5, 1e-6, "parseBilling balance");

        SettingsProviderModels.BillingSummary billErr = SettingsProviderModels.parseBilling(
            "{\"id\":\"x\",\"hasKey\":true,\"error\":\"quota_disabled\",\"balance\":-5,\"todayCost\":-1}");
        check(!billErr.supported() && "quota_disabled".equals(billErr.error())
            && billErr.balance() == -1.0 && billErr.todayCost() == -1.0,
            "parseBilling error disables supported and clamps negative amounts to -1");
        check(!SettingsProviderModels.parseBilling("{}").supported(), "empty billing unsupported");
    }

    private static void testProviderKeyFormDraftAndSavePayload() {
        SettingsProviderModels.ProviderEntry builtin = new SettingsProviderModels.ProviderEntry(
            "anthropic", "Anthropic", "", "anthropic", false, false, false,
            "", "", "", "anthropic", "", "", false, 0, 0, List.of(), "", "", "", false, "", false, false, false
        );
        SettingsProviderModels.ProviderEntry custom = new SettingsProviderModels.ProviderEntry(
            "mygw", "MyGW", "", "custom", true, false, false,
            "https://api.example.com", "https://api.example.com/models", "bearer", "openai",
            "gpt-4o", "gpt-4o-mini", false, 131072, 2,
            List.of(new SettingsProviderModels.ExtraModel("o3", 200000)),
            "", "", "", false, "", false, false, false
        );

        // fromProvider
        SettingsProviderModels.KeyFormDraft emptyFromNull = SettingsProviderModels.KeyFormDraft.fromProvider(null);
        check("".equals(emptyFromNull.providerId()) && !emptyFromNull.inlineImages(), "fromProvider(null) empty draft");
        SettingsProviderModels.KeyFormDraft snap = SettingsProviderModels.KeyFormDraft.fromProvider(custom);
        check("mygw".equals(snap.providerId()) && "".equals(snap.apiKey())
            && "131072".equals(snap.contextWindowText()) && "o3 200000".equals(snap.extraModelsText()),
            "fromProvider(custom) populates all fields");

        // hasChangedSince anti-race guard (BUG-UIFS-004): identical=false, null=true, each of 9 fields=true
        check(!snap.hasChangedSince(SettingsProviderModels.KeyFormDraft.fromProvider(custom)), "hasChangedSince identical=false");
        check(snap.hasChangedSince(null), "hasChangedSince(null)=true");
        check(new SettingsProviderModels.KeyFormDraft("other", snap.apiKey(), snap.baseUrl(), snap.defaultModel(), snap.fastModel(), snap.modelsUrl(), snap.contextWindowText(), snap.extraModelsText(), snap.inlineImages()).hasChangedSince(snap), "hasChangedSince detects providerId");
        check(new SettingsProviderModels.KeyFormDraft(snap.providerId(), "sk-1", snap.baseUrl(), snap.defaultModel(), snap.fastModel(), snap.modelsUrl(), snap.contextWindowText(), snap.extraModelsText(), snap.inlineImages()).hasChangedSince(snap), "hasChangedSince detects apiKey");
        check(new SettingsProviderModels.KeyFormDraft(snap.providerId(), snap.apiKey(), "https://b", snap.defaultModel(), snap.fastModel(), snap.modelsUrl(), snap.contextWindowText(), snap.extraModelsText(), snap.inlineImages()).hasChangedSince(snap), "hasChangedSince detects baseUrl");
        check(new SettingsProviderModels.KeyFormDraft(snap.providerId(), snap.apiKey(), snap.baseUrl(), "gpt-5", snap.fastModel(), snap.modelsUrl(), snap.contextWindowText(), snap.extraModelsText(), snap.inlineImages()).hasChangedSince(snap), "hasChangedSince detects defaultModel");
        check(new SettingsProviderModels.KeyFormDraft(snap.providerId(), snap.apiKey(), snap.baseUrl(), snap.defaultModel(), "mini2", snap.modelsUrl(), snap.contextWindowText(), snap.extraModelsText(), snap.inlineImages()).hasChangedSince(snap), "hasChangedSince detects fastModel");
        check(new SettingsProviderModels.KeyFormDraft(snap.providerId(), snap.apiKey(), snap.baseUrl(), snap.defaultModel(), snap.fastModel(), "https://m", snap.contextWindowText(), snap.extraModelsText(), snap.inlineImages()).hasChangedSince(snap), "hasChangedSince detects modelsUrl");
        check(new SettingsProviderModels.KeyFormDraft(snap.providerId(), snap.apiKey(), snap.baseUrl(), snap.defaultModel(), snap.fastModel(), snap.modelsUrl(), "256k", snap.extraModelsText(), snap.inlineImages()).hasChangedSince(snap), "hasChangedSince detects contextWindowText");
        check(new SettingsProviderModels.KeyFormDraft(snap.providerId(), snap.apiKey(), snap.baseUrl(), snap.defaultModel(), snap.fastModel(), snap.modelsUrl(), snap.contextWindowText(), "o4", snap.inlineImages()).hasChangedSince(snap), "hasChangedSince detects extraModelsText");
        check(new SettingsProviderModels.KeyFormDraft(snap.providerId(), snap.apiKey(), snap.baseUrl(), snap.defaultModel(), snap.fastModel(), snap.modelsUrl(), snap.contextWindowText(), snap.extraModelsText(), true).hasChangedSince(snap), "hasChangedSince detects inlineImages");

        // isDirtyCustom & needsSave
        check(!snap.isDirtyCustom(custom) && !snap.isDirtyCustom(builtin) && !snap.isDirtyCustom(null),
            "isDirtyCustom false for clean custom / builtin / null");
        SettingsProviderModels.KeyFormDraft dirtyCustom = new SettingsProviderModels.KeyFormDraft(
            "mygw", "", "https://api.example.com", "gpt-5", "gpt-4o-mini",
            "https://api.example.com/models", "256k", "m1 128k\n\nm2\nm1 64k", true
        );
        check(dirtyCustom.isDirtyCustom(custom) && dirtyCustom.needsSave(custom, false),
            "dirty custom provider triggers isDirtyCustom & needsSave");
        check(!snap.needsSave(custom, false) && snap.needsSave(custom, true),
            "clean custom draft needsSave only on explicit save");

        // parseWindowSpec
        check(SettingsProviderModels.parseWindowSpec(null) == 0
            && SettingsProviderModels.parseWindowSpec("") == 0
            && SettingsProviderModels.parseWindowSpec("0") == 0
            && SettingsProviderModels.parseWindowSpec("0.0") == 0,
            "parseWindowSpec blank/zero -> 0");
        check(SettingsProviderModels.parseWindowSpec("1024") == 1024
            && SettingsProviderModels.parseWindowSpec("256k") == 262_144
            && SettingsProviderModels.parseWindowSpec("256K") == 262_144
            && SettingsProviderModels.parseWindowSpec("1m") == 1_048_576
            && SettingsProviderModels.parseWindowSpec("16m") == 16_777_216
            && SettingsProviderModels.parseWindowSpec("131,072") == 131_072
            && SettingsProviderModels.parseWindowSpec("131_072") == 131_072
            && SettingsProviderModels.parseWindowSpec("1.5k") == 1536,
            "parseWindowSpec valid specs with units & separators");
        check(SettingsProviderModels.parseWindowSpec("1023") == -1
            && SettingsProviderModels.parseWindowSpec("16777217") == -1
            && SettingsProviderModels.parseWindowSpec("17m") == -1
            && SettingsProviderModels.parseWindowSpec("abc") == -1
            && SettingsProviderModels.parseWindowSpec("-1024") == -1,
            "parseWindowSpec out-of-range/invalid -> -1");

        // buildSavePayload: built-in & custom validation + payload shape
        SettingsProviderModels.KeyFormDraft emptyBuiltin = SettingsProviderModels.KeyFormDraft.fromProvider(builtin);
        SettingsProviderModels.SavePayloadResult rMissingKey = emptyBuiltin.buildSavePayload(builtin, true);
        check(!rMissingKey.ok() && rMissingKey.errorMessage().contains("API Key"),
            "builtin save without key rejected when !hasKey");
        SettingsProviderModels.SavePayloadResult rActivate = emptyBuiltin.buildSavePayload(builtin, false);
        check(rActivate.ok() && "anthropic".equals(rActivate.body().get("id")) && "".equals(rActivate.body().get("apiKey")),
            "builtin activate without key allowed");

        SettingsProviderModels.SavePayloadResult rCustomCleanNoKey = snap.buildSavePayload(custom, true);
        check(!rCustomCleanNoKey.ok() && rCustomCleanNoKey.errorMessage().contains("API Key"),
            "clean custom save without key rejected when !hasKey");

        SettingsProviderModels.SavePayloadResult rCustomDirty = dirtyCustom.buildSavePayload(custom, true);
        check(rCustomDirty.ok() && Integer.valueOf(262_144).equals(rCustomDirty.body().get("contextWindow"))
            && Boolean.TRUE.equals(rCustomDirty.body().get("inlineImages")),
            "dirty custom save allowed without key and parses 256k contextWindow");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> extras = (List<Map<String, Object>>) rCustomDirty.body().get("extraModels");
        check(extras != null && extras.size() == 2
            && "m1".equals(extras.get(0).get("id")) && Integer.valueOf(131_072).equals(extras.get(0).get("contextWindow"))
            && "m2".equals(extras.get(1).get("id")) && Integer.valueOf(0).equals(extras.get(1).get("contextWindow")),
            "extraModels deduplicates repeated id and handles omitted window");

        // Custom error cases: missing defaultModel, bad contextWindow, bad extra line syntax & OOB window
        SettingsProviderModels.KeyFormDraft noDefault = new SettingsProviderModels.KeyFormDraft(
            "mygw", "sk-1", "https://a", "  ", "", "", "", "", false);
        check(!noDefault.buildSavePayload(custom, true).ok()
            && noDefault.buildSavePayload(custom, true).errorMessage().contains("默认模型"),
            "custom missing defaultModel rejected");

        SettingsProviderModels.KeyFormDraft badWin = new SettingsProviderModels.KeyFormDraft(
            "mygw", "sk-1", "https://a", "gpt-4o", "", "", "512", "", false);
        check(!badWin.buildSavePayload(custom, true).ok() && badWin.buildSavePayload(custom, true).badExtraLine() == 0,
            "custom contextWindow < 1024 rejected");

        SettingsProviderModels.KeyFormDraft badExtraSyntax = new SettingsProviderModels.KeyFormDraft(
            "mygw", "sk-1", "https://a", "gpt-4o", "", "", "", "ok-model 128k\nbad model extra tokens", false);
        SettingsProviderModels.SavePayloadResult rBadSyn = badExtraSyntax.buildSavePayload(custom, true);
        check(!rBadSyn.ok() && "extra_line_invalid".equals(rBadSyn.errorMessage()) && rBadSyn.badExtraLine() == 2,
            "bad extra line syntax reports 1-based line number 2");

        SettingsProviderModels.KeyFormDraft badExtraRange = new SettingsProviderModels.KeyFormDraft(
            "mygw", "sk-1", "https://a", "gpt-4o", "", "", "", "m1\n\nm2 500", false);
        SettingsProviderModels.SavePayloadResult rBadRange = badExtraRange.buildSavePayload(custom, true);
        check(!rBadRange.ok() && rBadRange.badExtraLine() == 3,
            "extra line out-of-range window reports 1-based line number 3");

        // OpenAI extraModels save payload & underscore-in-model-ID regression (NUM_SEP_RE must not corrupt model IDs)
        SettingsProviderModels.KeyFormDraft underscoreOpenAi = new SettingsProviderModels.KeyFormDraft(
            "mygw", "sk-openai", "https://api.example.com/v1", "gpt-4o", "", "", "128k",
            "gpt_4o\nqwen_2.5_72b 128k\no3_2025_04_16 200_000\nclaude_3_7 131,072\no3_2025_04_16 64k", false
        );
        SettingsProviderModels.SavePayloadResult rUnderscore = underscoreOpenAi.buildSavePayload(custom, true);
        check(rUnderscore.ok() && "https://api.example.com/v1".equals(rUnderscore.body().get("baseUrl"))
            && "gpt-4o".equals(rUnderscore.body().get("defaultModel")),
            "OpenAI extraModels save payload succeeds with underscore model IDs");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> uExtras = (List<Map<String, Object>>) rUnderscore.body().get("extraModels");
        check(uExtras != null && uExtras.size() == 4
            && "gpt_4o".equals(uExtras.get(0).get("id")) && Integer.valueOf(0).equals(uExtras.get(0).get("contextWindow"))
            && "qwen_2.5_72b".equals(uExtras.get(1).get("id")) && Integer.valueOf(131_072).equals(uExtras.get(1).get("contextWindow"))
            && "o3_2025_04_16".equals(uExtras.get(2).get("id")) && Integer.valueOf(200_000).equals(uExtras.get(2).get("contextWindow"))
            && "claude_3_7".equals(uExtras.get(3).get("id")) && Integer.valueOf(131_072).equals(uExtras.get(3).get("contextWindow")),
            "underscore model IDs preserved verbatim while numeric separators in window spec still parse");

        SettingsProviderModels.KeyFormDraft commaInModelId = new SettingsProviderModels.KeyFormDraft(
            "mygw", "sk-1", "https://a", "gpt-4o", "", "", "", "gpt_4o\nfoo,bar 128k", false);
        SettingsProviderModels.SavePayloadResult rCommaId = commaInModelId.buildSavePayload(custom, true);
        check(!rCommaId.ok() && "extra_line_invalid".equals(rCommaId.errorMessage()) && rCommaId.badExtraLine() == 2,
            "comma inside model ID rejected as extra_line_invalid on line 2");

        // 1-arg overload & null guard
        check(!SettingsProviderModels.buildSavePayload(null).ok(), "buildSavePayload(null) fails safely");
        SettingsProviderModels.SavePayloadResult singleArg = SettingsProviderModels.buildSavePayload(
            new SettingsProviderModels.KeyFormDraft("openai", "  sk-abc  ", "", "", "", "", "", "", false));
        check(singleArg.ok() && "sk-abc".equals(singleArg.body().get("apiKey")), "1-arg buildSavePayload trims key");
    }

    private static void testProviderAutoCompactMath() {
        // isWindowKnown
        check(!SettingsProviderModels.AutoCompactMath.isWindowKnown(0)
            && !SettingsProviderModels.AutoCompactMath.isWindowKnown(-100)
            && !SettingsProviderModels.AutoCompactMath.isWindowKnown(100_000)
            && SettingsProviderModels.AutoCompactMath.isWindowKnown(100_001)
            && SettingsProviderModels.AutoCompactMath.isWindowKnown(200_000),
            "AutoCompactMath.isWindowKnown boundary at 100_000");

        // cap & clampTokens
        check(SettingsProviderModels.AutoCompactMath.cap(-50) == 0
            && SettingsProviderModels.AutoCompactMath.cap(200_000) == 200_000
            && SettingsProviderModels.AutoCompactMath.cap(2_000_000) == 1_000_000,
            "AutoCompactMath.cap");
        check(SettingsProviderModels.AutoCompactMath.clampTokens(0) == 100_000
            && SettingsProviderModels.AutoCompactMath.clampTokens(50_000) == 100_000
            && SettingsProviderModels.AutoCompactMath.clampTokens(250_000) == 250_000
            && SettingsProviderModels.AutoCompactMath.clampTokens(5_000_000) == 1_000_000,
            "AutoCompactMath.clampTokens");

        // step
        check(SettingsProviderModels.AutoCompactMath.step(100_000) == 1000
            && SettingsProviderModels.AutoCompactMath.step(200_000) == 1000
            && SettingsProviderModels.AutoCompactMath.step(250_000) == 2000
            && SettingsProviderModels.AutoCompactMath.step(1_000_000) == 9000
            && SettingsProviderModels.AutoCompactMath.step(2_000_000) == 9000,
            "AutoCompactMath.step rounded to 1000s");

        // percentToTokens & tokensToPercent
        check(SettingsProviderModels.AutoCompactMath.percentToTokens(100_000, 50.0) == 100_000,
            "percentToTokens returns MIN_TOKENS when cap <= MIN_TOKENS");
        check(SettingsProviderModels.AutoCompactMath.percentToTokens(200_000, 0.0) == 100_000
            && SettingsProviderModels.AutoCompactMath.percentToTokens(200_000, 50.0) == 150_000
            && SettingsProviderModels.AutoCompactMath.percentToTokens(200_000, 100.0) == 200_000
            && SettingsProviderModels.AutoCompactMath.percentToTokens(200_000, -10.0) == 100_000
            && SettingsProviderModels.AutoCompactMath.percentToTokens(200_000, 150.0) == 200_000
            && SettingsProviderModels.AutoCompactMath.percentToTokens(200_000, Double.NaN) == 200_000,
            "percentToTokens 200k bounds & NaN");
        // 1M window: 100k + 900k * 0.5 = 550k, step 9000 -> round(550000/9000)*9000 = 61*9000 = 549_000
        check(SettingsProviderModels.AutoCompactMath.percentToTokens(1_000_000, 50.0) == 549_000,
            "percentToTokens snaps to step(1_000_000)=9000");

        checkClose(SettingsProviderModels.AutoCompactMath.tokensToPercent(100_000, 100_000), 100.0, 1e-6,
            "tokensToPercent when cap<=MIN returns 100");
        checkClose(SettingsProviderModels.AutoCompactMath.tokensToPercent(200_000, 100_000), 0.0, 1e-6, "tokensToPercent 0%");
        checkClose(SettingsProviderModels.AutoCompactMath.tokensToPercent(200_000, 150_000), 50.0, 1e-6, "tokensToPercent 50%");
        checkClose(SettingsProviderModels.AutoCompactMath.tokensToPercent(200_000, 200_000), 100.0, 1e-6, "tokensToPercent 100%");
        checkClose(SettingsProviderModels.AutoCompactMath.tokensToPercent(200_000, 50_000), 0.0, 1e-6, "tokensToPercent clamps low");
        checkClose(SettingsProviderModels.AutoCompactMath.tokensToPercent(200_000, 500_000), 100.0, 1e-6, "tokensToPercent clamps high");

        // sliderPercent, windowPercent, defaultAcpLine
        checkClose(SettingsProviderModels.AutoCompactMath.sliderPercent(200_000, 150_000, 160_000), 50.0, 1e-6,
            "sliderPercent prefers setTok over defTok");
        checkClose(SettingsProviderModels.AutoCompactMath.sliderPercent(200_000, 0, 160_000), 60.0, 1e-6,
            "sliderPercent falls back to defTok");
        checkClose(SettingsProviderModels.AutoCompactMath.sliderPercent(200_000, 0, 0), 100.0, 1e-6,
            "sliderPercent defaults to 100 when both unset");

        check(SettingsProviderModels.AutoCompactMath.windowPercent(0, 100_000) == 0
            && SettingsProviderModels.AutoCompactMath.windowPercent(200_000, 0) == 0
            && SettingsProviderModels.AutoCompactMath.windowPercent(200_000, 160_000) == 80,
            "windowPercent");
        check(SettingsProviderModels.AutoCompactMath.defaultAcpLine(0) == null
            && SettingsProviderModels.AutoCompactMath.defaultAcpLine(50_000) == null
            && Integer.valueOf(60_000).equals(SettingsProviderModels.AutoCompactMath.defaultAcpLine(100_000))
            && Integer.valueOf(160_000).equals(SettingsProviderModels.AutoCompactMath.defaultAcpLine(200_000))
            && Integer.valueOf(800_000).equals(SettingsProviderModels.AutoCompactMath.defaultAcpLine(1_000_000))
            && Integer.valueOf(1_000_000).equals(SettingsProviderModels.AutoCompactMath.defaultAcpLine(2_000_000)),
            "defaultAcpLine across window sizes");

        // parseManualInput
        SettingsProviderModels.AutoCompactMath.ManualParseResult mBlank = SettingsProviderModels.AutoCompactMath.parseManualInput("   ");
        check(mBlank.value() == null && mBlank.clampedFlag() == 0, "parseManualInput blank -> null");
        check(SettingsProviderModels.AutoCompactMath.parseManualInput("abc").value() == null
            && SettingsProviderModels.AutoCompactMath.parseManualInput("0").value() == null
            && SettingsProviderModels.AutoCompactMath.parseManualInput("-500").value() == null
            && SettingsProviderModels.AutoCompactMath.parseManualInput("NaN").value() == null
            && SettingsProviderModels.AutoCompactMath.parseManualInput("Infinity").value() == null,
            "parseManualInput non-positive/non-finite -> null");
        SettingsProviderModels.AutoCompactMath.ManualParseResult mLow = SettingsProviderModels.AutoCompactMath.parseManualInput("50000");
        check(Integer.valueOf(100_000).equals(mLow.value()) && mLow.clampedFlag() == -1, "parseManualInput clamps low with flag -1");
        SettingsProviderModels.AutoCompactMath.ManualParseResult mMid = SettingsProviderModels.AutoCompactMath.parseManualInput("250000.6");
        check(Integer.valueOf(250_001).equals(mMid.value()) && mMid.clampedFlag() == 0, "parseManualInput rounds in-range");
        SettingsProviderModels.AutoCompactMath.ManualParseResult mHigh = SettingsProviderModels.AutoCompactMath.parseManualInput("2500000");
        check(Integer.valueOf(1_000_000).equals(mHigh.value()) && mHigh.clampedFlag() == 1, "parseManualInput clamps high with flag +1");

        // formatTokens
        check("0".equals(SettingsProviderModels.AutoCompactMath.formatTokens(-10))
            && "0".equals(SettingsProviderModels.AutoCompactMath.formatTokens(0))
            && "999".equals(SettingsProviderModels.AutoCompactMath.formatTokens(999))
            && "1.0k".equals(SettingsProviderModels.AutoCompactMath.formatTokens(1000))
            && "9.9k".equals(SettingsProviderModels.AutoCompactMath.formatTokens(9949))
            && "10k".equals(SettingsProviderModels.AutoCompactMath.formatTokens(9950))
            && "100k".equals(SettingsProviderModels.AutoCompactMath.formatTokens(100_000))
            && "999k".equals(SettingsProviderModels.AutoCompactMath.formatTokens(999_499))
            && "1.00M".equals(SettingsProviderModels.AutoCompactMath.formatTokens(999_500))
            && "1.25M".equals(SettingsProviderModels.AutoCompactMath.formatTokens(1_250_000)),
            "AutoCompactMath.formatTokens thresholds");
    }

    // ── 3. SettingsDeviceModels ───────────────────────────────────────────

    private static void testDeviceCoreSettingsAndExecMode() {
        // Raw CoreSettings payload
        String rawJson = "{"
            + "\"model\":\"claude-opus-4-6\",\"permissionMode\":\"acceptEdits\",\"guard\":false,"
            + "\"addDirs\":[\"/ws/a\",\"\",\"/ws/b\"],\"effort\":\"high\",\"autoCompactWindow\":50000,"
            + "\"provider\":\"claude\",\"memGuard\":{\"enabled\":true,\"whitelist\":[\"com.tencent.mm\",\"badpkg\",\"com.tencent.mm\"]},"
            + "\"autoClean\":{\"enabled\":false,\"every\":\"day\"},\"maxParallel\":0,\"maxParallelCap\":-2,"
            + "\"idleCompaction\":false,\"titleModel\":\"haiku\",\"hiddenModels\":[\"p1\"],"
            + "\"remoteNotices\":false,\"ghProxy\":true,\"safeMode\":true,\"workspace\":\"/ws/main\""
            + "}";
        SettingsDeviceModels.CoreSettings csRaw = SettingsDeviceModels.parseCoreSettings(rawJson);
        check("claude-opus-4-6".equals(csRaw.model()) && "acceptEdits".equals(csRaw.permissionMode())
            && !csRaw.guard() && List.of("/ws/a", "/ws/b").equals(csRaw.addDirs()) && "high".equals(csRaw.effort())
            && csRaw.autoCompactWindow() == 100_000 && "claude".equals(csRaw.provider())
            && csRaw.memGuard().enabled() && List.of("com.tencent.mm").equals(csRaw.memGuard().whitelist())
            && !csRaw.autoCleanEnabled() && "day".equals(csRaw.autoCleanEvery())
            && csRaw.maxParallel() == 1 && csRaw.maxParallelCap() == 1
            && !csRaw.idleCompaction() && "haiku".equals(csRaw.titleModel())
            && List.of("p1").equals(csRaw.hiddenProviders())
            && !csRaw.remoteNotices() && csRaw.ghProxy() && csRaw.safeMode() && "/ws/main".equals(csRaw.workspace()),
            "parseCoreSettings raw JSON clamping & legacy hiddenModels fallback");

        // Wrapped {settings: {...}} payload with outer root fallbacks + autoCompactWindow upper clamp
        String wrappedJson = "{"
            + "\"provider\":\"outerProv\",\"maxParallel\":5,\"maxParallelCap\":12,\"safeMode\":true,\"workspace\":\"/outer\","
            + "\"settings\":{\"permissionMode\":\"bogus\",\"autoCompactWindow\":9999999,"
            + "  \"autoClean\":{\"every\":\"bogus\"},\"hiddenProviders\":[\"h1\",\"h2\"]}"
            + "}";
        SettingsDeviceModels.CoreSettings csWrap = SettingsDeviceModels.parseCoreSettings(wrappedJson);
        check("default".equals(csWrap.permissionMode()) && csWrap.autoCompactWindow() == 1_000_000
            && "outerProv".equals(csWrap.provider()) && "week".equals(csWrap.autoCleanEvery())
            && csWrap.maxParallel() == 5 && csWrap.maxParallelCap() == 12
            && csWrap.safeMode() && "/outer".equals(csWrap.workspace())
            && List.of("h1", "h2").equals(csWrap.hiddenProviders()),
            "parseCoreSettings wrapped {settings:{}} with root fallbacks and upper clamp");

        // clampAutoCompact boundary checks & empty JSON defaults
        check(SettingsDeviceModels.clampAutoCompact(0) == 0
            && SettingsDeviceModels.clampAutoCompact(-5) == 0
            && SettingsDeviceModels.clampAutoCompact(1) == 100_000
            && SettingsDeviceModels.clampAutoCompact(250_000) == 250_000
            && SettingsDeviceModels.clampAutoCompact(2_000_000) == 1_000_000,
            "clampAutoCompact boundaries");
        check(SettingsDeviceModels.CoreSettings.DEFAULT.equals(SettingsDeviceModels.parseCoreSettings("{}")),
            "parseCoreSettings({}) equals DEFAULT");

        // ExecModeStatus
        SettingsDeviceModels.ExecModeStatus em = SettingsDeviceModels.parseExecMode(
            "{\"pref\":\"loader\",\"active\":\"loader\",\"must\":true,\"targetSdk\":36,"
            + "\"ldso\":\"differ\",\"pid\":12345,\"supported\":true,\"restarting\":true,\"note\":\"api36\"}");
        check("loader".equals(em.mode()) && "loader".equals(em.active()) && em.directDisabled()
            && em.targetSdk() == 36 && em.ldsoMismatch() && em.pid() == 12345L && em.supported()
            && List.of("auto", "loader").equals(em.modes()) && em.restarting() && "api36".equals(em.note()),
            "parseExecMode full with must=true fallback modes and ldsoMismatch=differ");

        SettingsDeviceModels.ExecModeStatus emAlias = SettingsDeviceModels.parseExecMode(
            "{\"mode\":\"direct\",\"ldso\":\"missing\",\"restart\":true,\"message\":\"restarting\"}");
        check("direct".equals(emAlias.pref()) && emAlias.ldsoMismatch() && emAlias.restarting()
            && "restarting".equals(emAlias.note()) && SettingsDeviceModels.EXEC_MODES.equals(emAlias.modes()),
            "parseExecMode legacy aliases mode/restart/message & ldso=missing");

        SettingsDeviceModels.ExecModeStatus emEmpty = SettingsDeviceModels.parseExecMode("{}");
        check(!emEmpty.supported() && !emEmpty.ldsoMismatch() && "auto".equals(emEmpty.pref()),
            "parseExecMode({}) unsupported");
    }

    private static void testDeviceMemGuardWhitelistAndMemStatus() {
        // Package name validation
        check(SettingsDeviceModels.isValidPackageName("com.tencent.mm")
            && SettingsDeviceModels.isValidPackageName("ha.chi.neo")
            && SettingsDeviceModels.isValidPackageName("a.b_1.c2"),
            "valid Android package names");
        check(!SettingsDeviceModels.isValidPackageName(null)
            && !SettingsDeviceModels.isValidPackageName("")
            && !SettingsDeviceModels.isValidPackageName("singleword")
            && !SettingsDeviceModels.isValidPackageName("1com.bad")
            && !SettingsDeviceModels.isValidPackageName("com..bad")
            && !SettingsDeviceModels.isValidPackageName(".com.bad")
            && !SettingsDeviceModels.isValidPackageName("com.bad.")
            && !SettingsDeviceModels.isValidPackageName("com.bad-dash")
            && !SettingsDeviceModels.isValidPackageName("com.中文"),
            "invalid Android package names rejected");

        // parseAndValidateWhitelist: ASCII comma, CJK comma ，, whitespace/newline, deduplication
        SettingsDeviceModels.WhitelistValidation emptyWl = SettingsDeviceModels.parseAndValidateWhitelist("   ");
        check(emptyWl.ok() && emptyWl.valid().isEmpty() && emptyWl.invalid().isEmpty(),
            "parseAndValidateWhitelist blank is ok and empty");
        check(SettingsDeviceModels.parseAndValidateWhitelist(null).ok(), "parseAndValidateWhitelist(null) ok");

        SettingsDeviceModels.WhitelistValidation mixedWl = SettingsDeviceModels.parseAndValidateWhitelist(
            "com.tencent.mm，ha.chi.neo,  badpkg\ncom.tencent.mm\t1bad.pkg，com.a.b , badpkg"
        );
        check(!mixedWl.ok()
            && List.of("com.tencent.mm", "ha.chi.neo", "com.a.b").equals(mixedWl.valid())
            && List.of("badpkg", "1bad.pkg").equals(mixedWl.invalid()),
            "parseAndValidateWhitelist splits ASCII/CJK commas & whitespace, deduplicates valid/invalid");

        // MemStatus & MemClearResult & formatGb
        String memJson = "{"
            + "\"ok\":true,\"enabled\":true,\"whitelist\":[\"com.tencent.mm\",\"not-valid\"],"
            + "\"mem\":{\"total\":12884901888,\"available\":4294967296,\"free\":1073741824,"
            + "  \"anon\":5368709120,\"fileCache\":2147483648,\"swapUsed\":536870912},"
            + "\"apps\":["
            + "  {\"pkg\":\"ha.chi.neo\",\"pss\":200000000,\"protect\":true,\"reason\":\"self\"},"
            + "  {\"pkg\":\"com.app.a\",\"pss\":300000000,\"protect\":false,\"reason\":\"\"},"
            + "  {\"pkg\":\"com.app.b\",\"pss\":150000000,\"protect\":false,\"reason\":\"\"},"
            + "  {\"pkg\":\"com.app.neg\",\"pss\":-999,\"protect\":false},"
            + "  {\"pkg\":\"\",\"pss\":999}"
            + "]}";
        SettingsDeviceModels.MemStatus ms = SettingsDeviceModels.parseMemStatus(memJson);
        check(ms.ok() && ms.enabled() && List.of("com.tencent.mm").equals(ms.whitelist())
            && ms.totalBytes() == 12884901888L && ms.availableBytes() == 4294967296L
            && ms.freeBytes() == 1073741824L && ms.anonBytes() == 5368709120L
            && ms.fileCacheBytes() == 2147483648L && ms.swapUsedBytes() == 536870912L
            && ms.apps().size() == 4 && ms.stoppableApps().size() == 3
            && ms.stoppablePssBytes() == 450_000_000L,
            "parseMemStatus metrics, whitelist filter, stoppableApps & stoppablePssBytes");

        SettingsDeviceModels.MemClearResult mcr = SettingsDeviceModels.parseMemClear(
            "{\"ok\":true,\"dryRun\":true,\"stopped\":[\"com.app.a\"],\"failed\":[\"com.app.b\"],"
            + "\"availableBefore\":1000,\"availableAfter\":2000,\"error\":\"partial\"}");
        check(mcr.ok() && mcr.dryRun() && "stop-app".equals(mcr.mode())
            && List.of("com.app.a").equals(mcr.stopped()) && List.of("com.app.b").equals(mcr.failed())
            && mcr.availableBefore() == 1000L && mcr.availableAfter() == 2000L && "partial".equals(mcr.message()),
            "parseMemClear fields and defaults");

        check("0.0G".equals(SettingsDeviceModels.formatGb(-10))
            && "0.0G".equals(SettingsDeviceModels.formatGb(0))
            && "1.0G".equals(SettingsDeviceModels.formatGb(1_073_741_824L))
            && "4.5G".equals(SettingsDeviceModels.formatGb(4_831_838_208L)),
            "formatGb formatting");
    }

    private static void testDeviceBgFreezePrivAndAuditCap() {
        // detectVendorKey across all OEMs
        check("nubia".equals(SettingsDeviceModels.detectVendorKey("nubia")), "detectVendorKey nubia");
        check("nubia".equals(SettingsDeviceModels.detectVendorKey("REDMAGIC 9 Pro")), "detectVendorKey redmagic -> nubia");
        check("nubia".equals(SettingsDeviceModels.detectVendorKey("ZTE Nubia")), "detectVendorKey nubia before zte");
        check("zte".equals(SettingsDeviceModels.detectVendorKey("ZTE")), "detectVendorKey zte");
        check("xiaomi".equals(SettingsDeviceModels.detectVendorKey("Xiaomi"))
            && "xiaomi".equals(SettingsDeviceModels.detectVendorKey("Redmi"))
            && "xiaomi".equals(SettingsDeviceModels.detectVendorKey("POCO")),
            "detectVendorKey xiaomi/redmi/poco");
        check("oppo".equals(SettingsDeviceModels.detectVendorKey("OPPO"))
            && "oppo".equals(SettingsDeviceModels.detectVendorKey("OnePlus"))
            && "oppo".equals(SettingsDeviceModels.detectVendorKey("realme")),
            "detectVendorKey oppo/oneplus/realme");
        check("vivo".equals(SettingsDeviceModels.detectVendorKey("vivo"))
            && "vivo".equals(SettingsDeviceModels.detectVendorKey("iQOO")),
            "detectVendorKey vivo/iqoo");
        check("huawei".equals(SettingsDeviceModels.detectVendorKey("HUAWEI"))
            && "huawei".equals(SettingsDeviceModels.detectVendorKey("HONOR")),
            "detectVendorKey huawei/honor");
        check("samsung".equals(SettingsDeviceModels.detectVendorKey("Samsung")), "detectVendorKey samsung");
        check("meizu".equals(SettingsDeviceModels.detectVendorKey("Meizu")), "detectVendorKey meizu");
        check("default".equals(SettingsDeviceModels.detectVendorKey("Google"))
            && "default".equals(SettingsDeviceModels.detectVendorKey(""))
            && "default".equals(SettingsDeviceModels.detectVendorKey(null)),
            "detectVendorKey default/blank/null");

        for (String key : List.of("nubia", "zte", "xiaomi", "oppo", "vivo", "huawei", "samsung", "meizu", "default")) {
            check(!SettingsDeviceModels.bgFreezeGuideText(key).isEmpty(), "bgFreezeGuideText non-empty for " + key);
        }
        check(SettingsDeviceModels.bgFreezeGuideText("default").equals(SettingsDeviceModels.bgFreezeGuideText(null)),
            "bgFreezeGuideText(null) equals default");

        check(!SettingsDeviceModels.parseBgFreeze(null).isFrozen()
            && !SettingsDeviceModels.parseBgFreeze(Map.of()).isFrozen(),
            "parseBgFreeze null/empty -> NONE");

        // PrivStatus + setup busy + needsPairing + frozen
        String privJson = "{"
            + "\"state\":\"ok\",\"installed\":true,\"running\":true,\"granted\":true,\"sui\":false,"
            + "\"uid\":2000,\"version\":13,\"keepalive\":true,\"noask\":true,\"noaskUntil\":1700099999000,"
            + "\"lastPermission\":\"granted\",\"autostart\":true,\"paired\":false,\"pairOk\":0,"
            + "\"wss\":true,\"bootMissed\":false,\"bootAt\":12,\"wireless\":true,\"dev\":false,"
            + "\"setup\":{\"phase\":\"idle\",\"message\":\"ready\",\"done\":10,\"total\":10,\"log\":[\"ok\"]},"
            + "\"frozen\":{\"at\":1700001000000,\"ms\":45600,\"count\":2,\"vendor\":\"RedMagic\"}"
            + "}";
        SettingsDeviceModels.PrivStatus ps = SettingsDeviceModels.parsePrivStatus(privJson);
        check(ps.isOk() && !ps.isUnsupported() && !ps.isSetupBusy() && ps.needsPairing()
            && ps.uid() == 2000 && ps.version() == 13 && ps.keepalive() && ps.noask()
            && ps.frozen().isFrozen() && ps.frozen().durationSec() == 46L
            && "nubia".equals(ps.frozen().vendorKey())
            && ps.frozen().guideZh().contains("红魔"),
            "parsePrivStatus ok/needsPairing/frozen");

        for (String busyPhase : List.of("downloading", "installing", "connecting", "pairing", "starting", "permission")) {
            SettingsDeviceModels.PrivStatus busyPs = SettingsDeviceModels.parsePrivStatus(
                "{\"state\":\"ok\",\"wireless\":true,\"paired\":false,\"setup\":{\"phase\":\"" + busyPhase + "\"}}");
            check(busyPs.isSetupBusy() && !busyPs.needsPairing(), "setup busy suppresses needsPairing for " + busyPhase);
        }
        check(SettingsDeviceModels.parsePrivStatus("{\"state\":\"unsupported\"}").isUnsupported(), "PrivStatus unsupported");
        check("unreachable".equals(SettingsDeviceModels.parsePrivStatus("{}").state()), "empty PrivStatus -> unreachable");
        check("unreachable".equals(SettingsDeviceModels.parsePrivStatus("{\"ok\":false}").state()), "ok:false -> unreachable");
        check("unknown".equals(SettingsDeviceModels.parsePrivStatus("{\"ok\":true}").state()), "ok:true no state -> unknown");

        // 300-entry PrivAuditResponse cap
        StringBuilder auditSb = new StringBuilder("{\"ok\":true,\"supported\":true,\"items\":[");
        for (int i = 0; i < 350; i++) {
            if (i > 0) auditSb.append(',');
            auditSb.append("{\"t\":").append(1700000000000L + i)
                .append(",\"by\":\"").append(i == 0 ? "claude" : "terminal")
                .append("\",\"cmd\":\"cmd-").append(i).append("\",\"rc\":").append(i % 2).append(",\"ms\":12}");
        }
        auditSb.append("]}");
        SettingsDeviceModels.PrivAuditResponse audit = SettingsDeviceModels.parsePrivAudit(auditSb.toString());
        check(audit.ok() && audit.supported() && audit.items().size() == SettingsDeviceModels.MAX_AUDIT_ENTRIES
            && audit.items().size() == 300,
            "parsePrivAudit caps items at MAX_AUDIT_ENTRIES (300)");
        check("cmd-0".equals(audit.items().get(0).cmd()) && "cmd-299".equals(audit.items().get(299).cmd())
            && "Antigravity".equals(audit.items().get(0).callerLabelZh())
            && "终端".equals(audit.items().get(1).callerLabelZh()),
            "parsePrivAudit preserves first 300 items and maps caller labels");
        check("Antigravity".equals(SettingsDeviceModels.privCallerLabelZh("agy"))
            && "HachiNeo".equals(SettingsDeviceModels.privCallerLabelZh("gateway"))
            && "内存管家".equals(SettingsDeviceModels.privCallerLabelZh("cc-mem"))
            && "其他".equals(SettingsDeviceModels.privCallerLabelZh("other"))
            && "custom".equals(SettingsDeviceModels.privCallerLabelZh("custom"))
            && "".equals(SettingsDeviceModels.privCallerLabelZh(null)),
            "privCallerLabelZh all mappings");
        check(SettingsDeviceModels.normalizeNoaskHours(1) == 1
            && SettingsDeviceModels.normalizeNoaskHours(168) == 168
            && SettingsDeviceModels.normalizeNoaskHours(99) == 24,
            "normalizeNoaskHours");
    }

    private static void testDeviceNotifyToolsA11yAndFontId() {
        // NotifyStatus
        SettingsDeviceModels.NotifyStatus nsSysOff = SettingsDeviceModels.parseNotifyStatus(
            "{\"ok\":true,\"done\":true,\"ask\":true,\"system\":false,\"chDone\":false,\"chAsk\":false}");
        check(!nsSysOff.isUnsupported() && nsSysOff.hasSystemDisabledWarning() && !nsSysOff.hasChannelWarning(),
            "NotifyStatus system disabled triggers system warning, not channel warning");

        SettingsDeviceModels.NotifyStatus nsChWarn = SettingsDeviceModels.parseNotifyStatus(
            "{\"ok\":true,\"done\":true,\"ask\":false,\"system\":true,\"chDone\":false,\"chAsk\":true}");
        check(!nsChWarn.hasSystemDisabledWarning() && nsChWarn.hasChannelWarning(),
            "NotifyStatus disabled active channel triggers channel warning");

        SettingsDeviceModels.NotifyStatus nsNoWarn = SettingsDeviceModels.parseNotifyStatus(
            "{\"ok\":true,\"done\":false,\"ask\":true,\"system\":true,\"chDone\":false,\"chAsk\":true}");
        check(!nsNoWarn.hasChannelWarning(), "NotifyStatus ignores disabled channel when toggle is off");

        check(SettingsDeviceModels.parseNotifyStatus("{\"state\":\"unsupported\"}").isUnsupported()
            && SettingsDeviceModels.parseNotifyStatus("{\"ok\":false}").isUnsupported()
            && !SettingsDeviceModels.parseNotifyStatus("{\"ok\":false,\"error\":\"boom\"}").isUnsupported(),
            "NotifyStatus.isUnsupported logic");

        // DeviceToolsStatus: all 13 tools + A11yStatus idle clamping
        List<String> nonScreenTools = List.of(
            "device_status", "notify", "clipboard_read", "clipboard_write", "open", "share_file", "app_list");
        List<String> screenTools = List.of(
            "screen_read", "screen_tap", "screen_swipe", "screen_type", "screen_key", "screenshot");
        check(SettingsDeviceModels.DEVICE_TOOL_LABELS.size() == 13, "DEVICE_TOOL_LABELS has all 13 tools");

        StringBuilder toolsJson = new StringBuilder("{\"ok\":true,\"on\":true,\"tools\":[");
        int idx = 0;
        for (String name : nonScreenTools) {
            if (idx++ > 0) toolsJson.append(',');
            toolsJson.append("{\"name\":\"").append(name).append("\",\"enabled\":true}");
        }
        for (String name : screenTools) {
            toolsJson.append(",{\"name\":\"").append(name).append("\",\"enabled\":false}");
        }
        toolsJson.append(",{\"name\":\"\"}],\"a11y\":{\"mode\":\"auto\",\"idle\":45,\"connected\":true,\"canToggle\":true,\"screenshot\":true}}");

        SettingsDeviceModels.DeviceToolsStatus dts = SettingsDeviceModels.parseDeviceToolsStatus(toolsJson.toString());
        check(dts.ok() && dts.on() && dts.hasTools() && !dts.isUnsupported() && dts.tools().size() == 13,
            "parseDeviceToolsStatus parses all 13 tools and skips empty name");
        for (int i = 0; i < 7; i++) {
            SettingsDeviceModels.DeviceToolToggle t = dts.tools().get(i);
            check(!t.screen() && t.enabled() && !t.label().equals(t.name()), "non-screen tool " + t.name());
        }
        for (int i = 7; i < 13; i++) {
            SettingsDeviceModels.DeviceToolToggle t = dts.tools().get(i);
            check(t.screen() && !t.enabled() && !t.label().equals(t.name()), "screen tool " + t.name());
        }
        check("auto".equals(dts.a11y().mode()) && dts.a11y().idleMinutes() == 45
            && dts.a11y().connected() && dts.a11y().canToggle() && dts.a11y().screenshotSupported(),
            "A11yStatus parsed in-range");

        // A11yStatus idle clamping: <1 -> 1, >240 -> 240, missing -> 10, bad mode -> off
        SettingsDeviceModels.DeviceToolsStatus a11yLow = SettingsDeviceModels.parseDeviceToolsStatus(
            "{\"ok\":true,\"a11y\":{\"mode\":\"bad\",\"idle\":0}}");
        check("off".equals(a11yLow.a11y().mode()) && a11yLow.a11y().idleMinutes() == 1 && !a11yLow.hasTools(),
            "A11yStatus clamps idle 0 -> 1 and normalizes bad mode -> off");
        SettingsDeviceModels.DeviceToolsStatus a11yHigh = SettingsDeviceModels.parseDeviceToolsStatus(
            "{\"ok\":true,\"a11y\":{\"mode\":\"on\",\"idle\":999}}");
        check("on".equals(a11yHigh.a11y().mode()) && a11yHigh.a11y().idleMinutes() == 240,
            "A11yStatus clamps idle 999 -> 240");
        SettingsDeviceModels.DeviceToolsStatus a11yDef = SettingsDeviceModels.parseDeviceToolsStatus("{\"ok\":true}");
        check(a11yDef.a11y().idleMinutes() == 10, "A11yStatus missing idle defaults to 10");
        check("custom_tool".equals(SettingsDeviceModels.deviceToolLabelZh("custom_tool"))
            && "".equals(SettingsDeviceModels.deviceToolLabelZh(null)),
            "deviceToolLabelZh fallback");

        // isValidFontId & parseUserFontList
        check(SettingsDeviceModels.isValidFontId("abcdef012345")
            && !SettingsDeviceModels.isValidFontId("ABCDEF012345")
            && !SettingsDeviceModels.isValidFontId("abcdef01234")
            && !SettingsDeviceModels.isValidFontId("abcdef0123456")
            && !SettingsDeviceModels.isValidFontId("abcdef01234g")
            && !SettingsDeviceModels.isValidFontId(null),
            "SettingsDeviceModels.isValidFontId strict 12 lowercase hex");

        SettingsDeviceModels.UserFontList ufl = SettingsDeviceModels.parseUserFontList(
            "{\"items\":[{\"id\":\"abcdef012345\",\"name\":\"\",\"file\":\"a.ttf\",\"fmt\":\"ttf\",\"size\":2048,\"at\":1700000000000},"
            + "{\"id\":\"INVALID\"}],\"max\":0,\"count\":0}");
        check(ufl.items().size() == 1 && "abcdef012345".equals(ufl.items().get(0).name())
            && ufl.maxBytes() == (40L << 20) && ufl.maxCount() == 1,
            "parseUserFontList filters invalid id and applies defaults/clamps");
    }

    // ── 4. SettingsOpsModels ──────────────────────────────────────────────

    private static void testOpsStorageReportAndCleanResult() {
        // Unscanned payload + autoClean history override
        SettingsOpsModels.StorageReport unscanned = SettingsOpsModels.parseStorage(
            "{\"ok\":true,\"scanning\":true,\"auto\":{\"enabled\":true,\"every\":\"invalid\",\"lastAt\":100},"
            + "\"history\":[{\"auto\":false,\"at\":200,\"freed\":50},{\"auto\":true,\"at\":300,\"freed\":4096}]}");
        check(unscanned.ok() && unscanned.scanning() && !unscanned.hasScan() && unscanned.totalBytes() == -1L
            && unscanned.categories().isEmpty()
            && "week".equals(unscanned.autoClean().every())
            && unscanned.autoClean().lastAtMs() == 300L && unscanned.autoClean().lastFreedBytes() == 4096L,
            "parseStorage unscanned & autoClean history override");

        // Full scanned payload: 6 categories, temp picks, 15 sessions -> Top 10 cap, orphan comps
        StringBuilder sessArr = new StringBuilder();
        for (int i = 1; i <= 15; i++) {
            if (i > 1) sessArr.append(',');
            String title = (i == 1) ? "Long Session" : "";
            String id = (i == 2) ? "123456789abcdef" : ("s" + i);
            sessArr.append("{\"id\":\"").append(id).append("\",\"title\":\"").append(title)
                .append("\",\"bytes\":").append(i * 1000).append('}');
        }
        String storageJson = "{"
            + "\"ok\":true,\"scanning\":false,"
            + "\"auto\":{\"enabled\":true,\"every\":\"month\",\"lastAt\":1700000000000},"
            + "\"scan\":{\"at\":1700001000000,\"ms\":125,\"app\":500000,"
            + "  \"device\":{\"free\":10000000,\"total\":64000000},"
            + "  \"cache\":{\"bytes\":20000,\"items\":[{\"id\":\"npm\",\"path\":\"/tmp/npm\",\"bytes\":20000,\"count\":4}]},"
            + "  \"tmp\":{\"bytes\":30000,\"auto\":12000,\"count\":4,\"top\":["
            + "    {\"rel\":\"a.tmp\",\"bytes\":10000,\"newest\":1700000001000,\"inUse\":false,\"active\":false,\"auto\":true},"
            + "    {\"rel\":\"b.tmp\",\"bytes\":8000,\"newest\":1700000002000,\"inUse\":false,\"active\":false,\"auto\":false},"
            + "    {\"rel\":\"c.tmp\",\"bytes\":6000,\"inUse\":true,\"active\":false,\"auto\":true},"
            + "    {\"rel\":\"d.tmp\",\"bytes\":6000,\"inUse\":false,\"active\":true,\"auto\":true}"
            + "  ]},"
            + "  \"junk\":{\"bytes\":5000,\"auto\":4000,\"count\":3,\"autoCount\":2},"
            + "  \"sessions\":{\"bytes\":150000,\"count\":15,\"top\":[" + sessArr + "]},"
            + "  \"programs\":{\"toolkit\":50000,\"components\":30000,\"compData\":0,\"agy\":[{\"version\":\"2.1.0\",\"bytes\":40000,\"current\":true}],"
            + "    \"pkgs\":[{\"name\":\"ripgrep\",\"version\":\"14\",\"bytes\":10000}],\"workspace\":20000,\"shared\":5000,"
            + "    \"home\":[{\"path\":\".cache\",\"bytes\":2000}]},"
            + "  \"entries\":{\"trash\":{\"count\":2,\"bytes\":8000},"
            + "    \"compData\":{\"items\":[{\"id\":\"orph1\",\"path\":\"/d/o1\",\"bytes\":3000}]},"
            + "    \"usage\":{\"bytes\":1000}}"
            + "}}";
        SettingsOpsModels.StorageReport sr = SettingsOpsModels.parseStorage(storageJson);
        check(sr.hasScan() && sr.totalBytes() == 500000L && sr.deviceFreeBytes() == 10000000L
            && sr.deviceTotalBytes() == 64000000L && "month".equals(sr.autoClean().every()),
            "parseStorage scan summary & device stats");
        check(sr.categories().size() == 6
            && sr.category("cache") != null && sr.category("tmp") != null && sr.category("junk") != null
            && sr.category("sessions") != null && sr.category("programs") != null && sr.category("entries") != null
            && sr.category("nonexistent") == null,
            "parseStorage builds all 6 categories");

        // Temp picks selectability & filtering
        check(sr.tempPicks().size() == 4
            && Set.of("a.tmp", "b.tmp").equals(sr.selectableTempPickRels())
            && Set.of("a.tmp").equals(sr.defaultTempPickRels()),
            "tempPicks excludes inUse and active from selectable/default");
        check(List.of("a.tmp", "b.tmp").equals(
            sr.filterSelectablePicks(List.of("a.tmp", "c.tmp", "d.tmp", "b.tmp", "a.tmp", "missing"))),
            "filterSelectablePicks keeps only selectable picks without duplicates");

        // Top 10 sessions cap & displayTitle
        check(sr.topSessions().size() == 10
            && "Long Session".equals(sr.topSessions().get(0).displayTitle())
            && "12345678".equals(sr.topSessions().get(1).displayTitle())
            && "s3".equals(sr.topSessions().get(2).displayTitle()),
            "topSessions capped at 10 with displayTitle truncation");

        // Programs sum & agy fallback & entries orphans/trash/usage
        check(sr.category("programs").bytes() == 157000L && sr.category("programs").items().size() == 7,
            "programs sums positive rows and parses agy fallback");
        check(sr.orphanComponents().size() == 1 && "orph1".equals(sr.orphanComponents().get(0).id())
            && sr.trashCount() == 2 && sr.trashBytes() == 8000L && sr.usageBytes() == 1000L
            && sr.category("entries").bytes() == 12000L && sr.category("entries").cleanableCount() == 1,
            "entries parses trash, orphanComponents, usage");

        // StorageCleanResult
        SettingsOpsModels.StorageCleanResult scr = SettingsOpsModels.parseStorageClean(
            "{\"ok\":true,\"freed\":65536,\"n\":5,\"skipped\":1,\"at\":1700002000000,\"error\":\"1 busy\"}");
        check(scr.ok() && scr.freedBytes() == 65536L && scr.deletedCount() == 5 && scr.skippedCount() == 1
            && scr.atMs() == 1700002000000L && "1 busy".equals(scr.message()),
            "parseStorageClean fields");

        // StorageReport error propagation when ok=false or top-level error
        SettingsOpsModels.StorageReport srErrMsg = SettingsOpsModels.parseStorage(
            "{\"ok\":false,\"message\":\"storage locked\",\"error\":\"ebusy\"}");
        check(!srErrMsg.ok() && "storage locked".equals(srErrMsg.error()),
            "parseStorage surfaces message over error when ok=false");
        SettingsOpsModels.StorageReport srImplicitErr = SettingsOpsModels.parseStorage(
            "{\"error\":\"disk full\"}");
        check(!srImplicitErr.ok() && "disk full".equals(srImplicitErr.error()),
            "parseStorage treats non-empty error without ok key as !ok");
    }

    private static void testOpsUpdateStatusAndCliVersions() {
        // UpdateStatus: app / devkit / cli, verify, availableCount, isBusy, withPrefs
        String updJson = "{"
            + "\"ok\":true,\"checking\":false,\"checkedOnce\":true,\"auto\":true,\"remoteNotices\":true,\"ghProxy\":false,"
            + "\"channel\":\"pinned\",\"pin\":\"2.0.5\",\"flavor\":\"api36\",\"flavorPref\":\"api36\",\"only36\":true,"
            + "\"lastCheck\":1700001000000,\"lastAutoCheck\":1700000500000,"
            + "\"items\":["
            + "  {\"id\":\"app\",\"name\":\"HachiNeo\",\"current\":\"1.0.0\",\"latest\":\"1.1.0\",\"state\":\"available\"},"
            + "  {\"id\":\"devkit\",\"name\":\"Devkit\",\"current\":\"2.0\",\"latest\":\"2.0\",\"state\":\"ready\"},"
            + "  {\"id\":\"claude\",\"name\":\"CLI\",\"current\":\"\",\"latest\":\"\",\"state\":\"missing\",\"done\":25,\"total\":100}"
            + "],"
            + "\"verify\":{\"manifest\":true,\"total\":10,\"missing\":1,\"changed\":0,\"full\":true,\"at\":1700001000000,\"samples\":[\"bin/a\"]}"
            + "}";
        SettingsOpsModels.UpdateStatus us = SettingsOpsModels.parseUpdateStatus(updJson);
        check(us.ok() && us.supported() && us.appItem() != null && us.devkitItem() != null && us.cliItem() != null
            && "claude".equals(us.cliItem().id()) && us.availableCount() == 2 && !us.isBusy()
            && us.hasFlavor() && us.isOnly36() && us.verify() != null && us.verify().hasProblems()
            && us.cliItem().progressPct() == 25,
            "parseUpdateStatus app/devkit/cli/verify/only36/availableCount");

        // resolvedCliInstallVersion all branches
        check("2.0.5".equals(us.resolvedCliInstallVersion()),
            "resolvedCliInstallVersion uses pin when channel=pinned and cli.latest empty");

        SettingsOpsModels.UpdateStatus usLatestVer = SettingsOpsModels.parseUpdateStatus(
            "{\"ok\":true,\"channel\":\"stable\",\"items\":[{\"id\":\"agy\",\"current\":\"\",\"latest\":\"2.3.0\",\"state\":\"missing\"}]}");
        check("2.3.0".equals(usLatestVer.resolvedCliInstallVersion()),
            "resolvedCliInstallVersion prefers cli.latest when non-empty");

        SettingsOpsModels.UpdateStatus usLatestCh = SettingsOpsModels.parseUpdateStatus(
            "{\"ok\":true,\"channel\":\"latest\",\"items\":[{\"id\":\"agy\",\"current\":\"\",\"latest\":\"\",\"state\":\"error\"}]}");
        check("latest".equals(usLatestCh.resolvedCliInstallVersion()),
            "resolvedCliInstallVersion error+emptyCurrent with channel=latest -> latest");

        SettingsOpsModels.UpdateStatus usStableDef = SettingsOpsModels.parseUpdateStatus(
            "{\"ok\":true,\"channel\":\"stable\",\"items\":[{\"id\":\"agy\",\"current\":\"\",\"latest\":\"\",\"state\":\"missing\"}]}");
        check("stable".equals(usStableDef.resolvedCliInstallVersion()),
            "resolvedCliInstallVersion falls back to stable");

        SettingsOpsModels.UpdateStatus usInstalled = SettingsOpsModels.parseUpdateStatus(
            "{\"ok\":true,\"items\":[{\"id\":\"agy\",\"current\":\"2.0.0\",\"latest\":\"2.1.0\",\"state\":\"downloading\",\"done\":50,\"total\":0}]}");
        check("".equals(usInstalled.resolvedCliInstallVersion()) && usInstalled.isBusy()
            && usInstalled.cliItem().progressPct() == -1,
            "resolvedCliInstallVersion empty when installed; isBusy true when downloading; progressPct -1 when total=0");

        // withPrefs
        SettingsOpsModels.UpdateStatus wp1 = us.withPrefs(false, Boolean.TRUE);
        check(!wp1.notices() && wp1.proxy() && us.notices() && !us.proxy(), "withPrefs updates notices and proxy immutably");
        SettingsOpsModels.UpdateStatus wp2 = wp1.withPrefs(true, null);
        check(wp2.notices() && wp2.proxy(), "withPrefs(null ghProxy) preserves existing proxy");

        check(!SettingsOpsModels.parseUpdateStatus("{\"ok\":false,\"state\":\"unsupported\"}").supported(),
            "parseUpdateStatus state=unsupported -> !supported");

        // P1-1: when !ok (e.g. refused upd_set flavor=28), prefer refusal message over stale check error
        SettingsOpsModels.UpdateStatus refusedSt = SettingsOpsModels.parseUpdateStatus(
            "{\"ok\":false,\"refused\":true,\"message\":\"该机型仅支持 targetSdk 36\",\"error\":\"stale network error\",\"items\":[]}");
        check(!refusedSt.ok() && refusedSt.refused() && refusedSt.supported()
            && "该机型仅支持 targetSdk 36".equals(refusedSt.error()),
            "P1-1: parseUpdateStatus prefers message over stale error when !ok");
        SettingsOpsModels.UpdateStatus refusedFallback = SettingsOpsModels.parseUpdateStatus(
            "{\"ok\":false,\"refused\":true,\"message\":\"\",\"error\":\"fallback err\",\"items\":[]}");
        check(!refusedFallback.ok() && refusedFallback.refused()
            && "fallback err".equals(refusedFallback.error()),
            "P1-1: parseUpdateStatus falls back to error when message is empty and !ok");
        SettingsOpsModels.UpdateStatus okWithErr = SettingsOpsModels.parseUpdateStatus(
            "{\"ok\":true,\"message\":\"ignored\",\"error\":\"last check failed\",\"items\":[]}");
        check(okWithErr.ok() && "last check failed".equals(okWithErr.error()),
            "P1-1: parseUpdateStatus preserves check error when ok=true");

        // CliVersionsCatalog: parse, verified/bad maps, withSelection, filter & 200 cap
        String cliJson = "{"
            + "\"ok\":true,\"stable\":\"2.1.0\",\"latest\":\"2.2.0\","
            + "\"verified\":{\"2.1.0\":[{\"device\":\"RedMagic\",\"android\":\"15\",\"at\":\"2026-12-01\",\"app\":\"1.0\",\"targetSdk\":36}]},"
            + "\"bad\":{\"2.0.0\":{\"text\":\"hangs on exit\",\"fixed\":\"2.1.0\"}},"
            + "\"versions\":[\"2.2.0\",\"2.1.0\",{\"version\":\"2.0.0\",\"date\":\"2026-11-01\",\"notes\":\"old\"}]"
            + "}";
        SettingsOpsModels.CliVersionsCatalog cat = SettingsOpsModels.parseCliVersions(cliJson, "2.1.0", "2.0.0");
        check(cat.ok() && cat.items().size() == 3
            && cat.items().get(0).latest() && !cat.items().get(0).stable()
            && cat.items().get(1).stable() && cat.items().get(1).current() && cat.items().get(1).verified()
            && cat.items().get(1).targetSdk() == 36 && cat.verifiedOf("2.1.0").size() == 1
            && cat.items().get(2).pinned() && cat.items().get(2).hasKnownIssue()
            && "hangs on exit".equals(cat.items().get(2).knownIssue())
            && "2.1.0".equals(cat.items().get(2).fixedIn())
            && cat.badOf("2.0.0") != null,
            "parseCliVersions parses string/object versions, verified/bad maps, flags");

        SettingsOpsModels.CliVersionsCatalog catSel = cat.withSelection("2.2.0", "2.1.0");
        check(catSel.items().get(0).current() && !catSel.items().get(1).current()
            && catSel.items().get(1).pinned() && !catSel.items().get(2).pinned(),
            "CliVersionsCatalog.withSelection updates current and pinned immutably");

        check(catSel.filter("2.1").size() == 1 && "2.1.0".equals(catSel.filter("  2.1  ").get(0).version()),
            "CliVersionsCatalog.filter trims and matches substring");

        // 200-entry CLI_VERSION_LIST_LIMIT cap
        List<SettingsOpsModels.CliVersionItem> many = new ArrayList<>();
        for (int i = 0; i < 230; i++) {
            many.add(new SettingsOpsModels.CliVersionItem("1.0." + i, "", false, 0, List.of(), "", "", false, false, false, false, ""));
        }
        check(SettingsOpsModels.filterCliVersions(many, "").size() == SettingsOpsModels.CLI_VERSION_LIST_LIMIT,
            "filterCliVersions caps results at CLI_VERSION_LIST_LIMIT (200)");
        check(SettingsOpsModels.filterCliVersions(many, "1.0.22").size() == 11,
            "filterCliVersions matches 1.0.22 and 1.0.220..1.0.229");
    }

    private static void testOpsTroubleshootingLedgerRuntimeAndBytes() {
        // IssueDraft
        String draftBody = "Intro\n### Device\nModel: Pixel\nAndroid: 15\n<sub>auto</sub>";
        SettingsOpsModels.IssueDraft id1 = SettingsOpsModels.parseIssueDraft(
            "{\"title\":\"Bug\",\"body\":\"" + draftBody.replace("\n", "\\n") + "\",\"url\":\"https://github.com/x\"}");
        check("Bug".equals(id1.title()) && !id1.truncated()
            && "### Device\nModel: Pixel\nAndroid: 15".equals(id1.previewDeviceSection(200))
            && "### Device…".equals(id1.previewDeviceSection(10)),
            "IssueDraft extracts ### Device section and caps with ellipsis");
        String longBody = "a".repeat(7001);
        SettingsOpsModels.IssueDraft idLong = SettingsOpsModels.parseIssueDraft("{\"body\":\"" + longBody + "\"}");
        check(idLong.truncated(), "IssueDraft infers truncated=true when body > 7000");

        // EnvFacts
        check("unsupported".equals(SettingsOpsModels.EnvFacts.UNSUPPORTED.summary()), "EnvFacts.UNSUPPORTED summary");
        check("running".equals(SettingsOpsModels.parseEnvFacts("{\"supported\":true,\"running\":true}").summary()),
            "EnvFacts running summary");
        SettingsOpsModels.EnvFacts efDone = SettingsOpsModels.parseEnvFacts(
            "{\"supported\":true,\"running\":false,\"checkedAt\":1700000000000,\"pass\":8,\"fail\":[\"a\",\"b\"],\"info\":[\"i\"],\"stale\":true}");
        check(efDone.hasResult() && efDone.failCount() == 2 && "pass=8, fail=2".equals(efDone.summary()) && efDone.stale(),
            "EnvFacts checkedAt fallback and pass/fail summary");
        check("empty".equals(SettingsOpsModels.parseEnvFacts("{\"supported\":true}").summary())
            && "err!".equals(SettingsOpsModels.parseEnvFacts("{\"supported\":true,\"error\":\"err!\"}").summary()),
            "EnvFacts empty vs error summary");

        // ReconcileStatus & ReconcileFixProgress
        SettingsOpsModels.ReconcileStatus rec = SettingsOpsModels.parseReconcile(
            "{\"ok\":true,\"supported\":true,\"at\":1700000000000,\"ms\":40,\"findings\":["
            + "{\"key\":\"k1\",\"level\":\"info\",\"msg\":\"ok\"},"
            + "{\"key\":\"k2\",\"level\":\"warn\",\"msg\":\"drift\",\"act\":\"fix_drift\",\"samples\":[\"s1\"]},"
            + "{\"key\":\"k3\",\"level\":\"error\",\"msg\":\"manual\",\"act\":\"\"}"
            + "]}");
        check(rec.badCount() == 2 && rec.fixableFindings().size() == 1
            && "k2".equals(rec.fixableFindings().get(0).key()) && !rec.isClean(),
            "ReconcileStatus badCount/fixableFindings/!isClean");
        check(SettingsOpsModels.parseReconcile("{\"ok\":true,\"supported\":true,\"findings\":[{\"key\":\"a\"}]}").isClean()
            && !SettingsOpsModels.ReconcileStatus.UNSUPPORTED.isClean(),
            "ReconcileStatus isClean");

        SettingsOpsModels.ReconcileFixProgress rfp = SettingsOpsModels.parseReconcileFix(
            "{\"ok\":false,\"running\":true,\"at\":100,\"end\":0,\"message\":\"step failed\",\"steps\":["
            + "{\"act\":\"a1\",\"msg\":\"one\",\"state\":\"ok\"},"
            + "{\"act\":\"a2\",\"msg\":\"two\",\"state\":\"fail\",\"note\":\"err\"},"
            + "{\"act\":\"a3\",\"msg\":\"three\",\"state\":\"handed\"},"
            + "{\"act\":\"a4\",\"msg\":\"four\",\"state\":\"run\"},"
            + "{\"act\":\"a5\",\"msg\":\"five\",\"state\":\"wait\"}"
            + "]}");
        check(!rfp.ok() && rfp.running() && rfp.doneCount() == 3 && rfp.failedCount() == 1 && rfp.hasHanded()
            && rfp.currentStep() != null && "a4".equals(rfp.currentStep().act())
            && "step failed".equals(rfp.error()),
            "ReconcileFixProgress counts, hasHanded, currentStep, error");

        // LedgerPage: items:null vs items:[] vs missing items vs populated
        SettingsOpsModels.LedgerPage lpNull = SettingsOpsModels.parseLedger("{\"items\":null}");
        check(lpNull.ok() && !lpNull.supported() && lpNull.items().isEmpty(),
            "LedgerPage items:null -> ok=true, supported=false");
        SettingsOpsModels.LedgerPage lpEmpty = SettingsOpsModels.parseLedger("{\"items\":[]}");
        check(lpEmpty.ok() && lpEmpty.supported() && lpEmpty.items().isEmpty(),
            "LedgerPage items:[] -> ok=true, supported=true");
        SettingsOpsModels.LedgerPage lpMissing = SettingsOpsModels.parseLedger("{\"error\":\"no ledger\"}");
        check(!lpMissing.ok() && !lpMissing.supported() && "no ledger".equals(lpMissing.error()),
            "LedgerPage missing items -> ok=false, supported=false");
        SettingsOpsModels.LedgerPage lpFull = SettingsOpsModels.parseLedger(
            "{\"items\":["
            + "{\"at\":1700000000000,\"kind\":\"clean\",\"ok\":true,\"msg\":\"freed\",\"detail\":{\"samples\":[\"a\",{\"n\":1}]}},"
            + "{\"at\":1700000001000,\"action\":\"fix\",\"ok\":false,\"target\":\"t1\",\"detail\":\"raw text\"}"
            + "]}");
        check(lpFull.ok() && lpFull.supported() && lpFull.items().size() == 2
            && "clean".equals(lpFull.items().get(0).action()) && lpFull.items().get(0).samples().size() == 2
            && "fix".equals(lpFull.items().get(1).action()) && "t1".equals(lpFull.items().get(1).msg())
            && "raw text".equals(lpFull.items().get(1).detail()),
            "LedgerPage parses Map detail+samples, String detail, and action/target aliases");

        // RuntimeStatusBox: 8 rows, gatewayDisplay, localizedProvider, all 9 credentialStateKey states
        SettingsOpsModels.RuntimeStatusBox box = SettingsOpsModels.parseRuntimeStatus(
            "{\"product\":\"HachiNeo\",\"appVersion\":\"0.9.5\",\"version\":\"v1.2.3\",\"pid\":777,"
            + "\"ready\":true,\"provider\":\"agy\",\"providerLabel\":\"蚂蚁\",\"providerLabelEn\":\"Antigravity\","
            + "\"upstream\":\"https://up\",\"keyMode\":\"login\",\"hasKey\":false,"
            + "\"auth\":{\"loggedIn\":true,\"unknown\":false,\"stale\":false,\"verificationRequired\":false,\"at\":100},"
            + "\"model\":\"claude-opus-4-6\",\"busy\":true,\"running\":1,\"queued\":2,\"held\":0,"
            + "\"workspace\":\"/ws\",\"safeMode\":false,\"hasLedger\":true,\"uptimeMs\":9000}");
        check(box.isApp() && "0.9.5 · v1.2.3 (pid 777)".equals(box.gatewayDisplay())
            && "Antigravity".equals(box.localizedProvider(true)) && "蚂蚁".equals(box.localizedProvider(false)),
            "RuntimeStatusBox isApp, gatewayDisplay, localizedProvider");
        List<SettingsOpsModels.RuntimeRow> rowsEn = box.rows(true);
        check(rowsEn.size() == 8
            && "gateway".equals(rowsEn.get(0).key()) && "0.9.5 · v1.2.3 (pid 777)".equals(rowsEn.get(0).value())
            && "runtime".equals(rowsEn.get(1).key()) && "ready".equals(rowsEn.get(1).value())
            && "provider".equals(rowsEn.get(2).key()) && "Antigravity".equals(rowsEn.get(2).value())
            && "upstream".equals(rowsEn.get(3).key()) && "https://up".equals(rowsEn.get(3).value())
            && "credentials".equals(rowsEn.get(4).key()) && "login_in".equals(rowsEn.get(4).value())
            && "model".equals(rowsEn.get(5).key()) && "claude-opus-4-6".equals(rowsEn.get(5).value())
            && "generation".equals(rowsEn.get(6).key()) && "busy:2".equals(rowsEn.get(6).value())
            && "workspace".equals(rowsEn.get(7).key()) && "/ws".equals(rowsEn.get(7).value()),
            "RuntimeStatusBox builds exact 8 rows");

        // All 9 credentialStateKey branches
        check("key_configured".equals(SettingsOpsModels.parseRuntimeStatus("{\"keyMode\":\"key\",\"hasKey\":true}").credentialStateKey())
            && "key_missing".equals(SettingsOpsModels.parseRuntimeStatus("{\"keyMode\":\"key\",\"hasKey\":false}").credentialStateKey())
            && "login_basic".equals(SettingsOpsModels.parseRuntimeStatus("{\"keyMode\":\"login\"}").credentialStateKey())
            && "login_verify_required".equals(SettingsOpsModels.parseRuntimeStatus("{\"keyMode\":\"login\",\"auth\":{\"verificationRequired\":true}}").credentialStateKey())
            && "login_unknown".equals(SettingsOpsModels.parseRuntimeStatus("{\"keyMode\":\"login\",\"auth\":{\"unknown\":true}}").credentialStateKey())
            && "login_stale_in".equals(SettingsOpsModels.parseRuntimeStatus("{\"keyMode\":\"login\",\"auth\":{\"stale\":true,\"loggedIn\":true}}").credentialStateKey())
            && "login_stale_out".equals(SettingsOpsModels.parseRuntimeStatus("{\"keyMode\":\"login\",\"auth\":{\"stale\":true,\"loggedIn\":false}}").credentialStateKey())
            && "login_in".equals(SettingsOpsModels.parseRuntimeStatus("{\"keyMode\":\"login\",\"auth\":{\"loggedIn\":true}}").credentialStateKey())
            && "login_out".equals(SettingsOpsModels.parseRuntimeStatus("{\"keyMode\":\"login\",\"auth\":{\"loggedIn\":false}}").credentialStateKey()),
            "RuntimeStatusBox.credentialStateKey all 9 states");

        // formatBytes & formatBytesOrDash
        check("0 B".equals(SettingsOpsModels.formatBytes(-5))
            && "0 B".equals(SettingsOpsModels.formatBytes(0))
            && "512 B".equals(SettingsOpsModels.formatBytes(512))
            && "1023 B".equals(SettingsOpsModels.formatBytes(1023))
            && "1.0 KB".equals(SettingsOpsModels.formatBytes(1024))
            && "1.0 MB".equals(SettingsOpsModels.formatBytes(1_048_576))
            && "1.5 MB".equals(SettingsOpsModels.formatBytes(1_572_864))
            && "1.00 GB".equals(SettingsOpsModels.formatBytes(1_073_741_824L))
            && "2.50 GB".equals(SettingsOpsModels.formatBytes(2_684_354_560L)),
            "SettingsOpsModels.formatBytes");
        check("—".equals(SettingsOpsModels.formatBytesOrDash(-1))
            && "0 B".equals(SettingsOpsModels.formatBytesOrDash(0))
            && "2.0 KB".equals(SettingsOpsModels.formatBytesOrDash(2048)),
            "SettingsOpsModels.formatBytesOrDash");

        // RuntimeStatusBox & LiveSnapshot noGuard decoding and backward-compatible ctors
        SettingsOpsModels.RuntimeStatusBox ngBox = SettingsOpsModels.parseRuntimeStatus("{\"safeMode\":false,\"noGuard\":true}");
        check(!box.noGuard() && ngBox.noGuard(), "RuntimeStatusBox decodes noGuard flag cleanly");
        LiveStatusModels.LiveSnapshot ngSnap = LiveStatusCodec.decodeSnapshotObj(
            MiniJson.asObj(MiniJson.parse("{\"permMode\":\"bypassPermissions\",\"noGuard\":true}")));
        LiveStatusModels.LiveSnapshot legacySnap = new LiveStatusModels.LiveSnapshot(
            List.of(), List.of(), List.of(), Map.of(), 3, "", "", "", "bypassPermissions", "b1", 1L);
        check(ngSnap.noGuard() && !legacySnap.noGuard() && !LiveStatusModels.LiveSnapshot.EMPTY.noGuard(),
            "LiveSnapshot decodes noGuard and keeps 11-arg ctor default false");
    }

    // ── 5. UiPrefsCodec ───────────────────────────────────────────────────

    private static void testUiPrefsCodecDraftLruAliasesAndUiHelpers() {
        // Draft key validation & path extraction
        check(UiPrefsCodec.isDraftKey("cc.draft:/sdcard/a.txt")
            && UiPrefsCodec.isDraftKey("cc.vw.draft./sdcard/a.txt")
            && !UiPrefsCodec.isDraftKey("cc.draft:")
            && !UiPrefsCodec.isDraftKey("cc.draft:rel.txt")
            && !UiPrefsCodec.isDraftKey("cc.draft:/a\nb")
            && !UiPrefsCodec.isDraftKey("cc.draft:/a\rb")
            && !UiPrefsCodec.isDraftKey("cc.draft:/a\0b")
            && !UiPrefsCodec.isDraftKey(null),
            "isDraftKey prefix/root/control-char checks");
        String maxKey = "cc.draft:/" + "a".repeat(4096 - 10);
        check(maxKey.length() == 4096 && UiPrefsCodec.isDraftKey(maxKey)
            && !UiPrefsCodec.isDraftKey(maxKey + "a"),
            "isDraftKey 4096-char boundary");
        check("/sdcard/a.txt".equals(UiPrefsCodec.extractDraftPath("cc.draft:/sdcard/a.txt"))
            && "/sdcard/b.txt".equals(UiPrefsCodec.extractDraftPath("cc.vw.draft./sdcard/b.txt"))
            && "".equals(UiPrefsCodec.extractDraftPath("bad")),
            "extractDraftPath");
        check("cc.draft:/x/y".equals(UiPrefsCodec.draftKeyForPath("/x/y"))
            && "".equals(UiPrefsCodec.draftKeyForPath("rel"))
            && "".equals(UiPrefsCodec.draftKeyForPath("/bad\n")),
            "draftKeyForPath");

        // Pref allowlist & size caps
        check(UiPrefsCodec.isAllowedPrefKey("cc.ui")
            && UiPrefsCodec.isAllowedPrefKey("cc.draft:/a")
            && !UiPrefsCodec.isAllowedPrefKey("cc.evil"),
            "isAllowedPrefKey");
        check(UiPrefsCodec.isAllowedPref("cc.ui", "x".repeat(UiPrefsCodec.MAX_PREF_VALUE_CHARS))
            && !UiPrefsCodec.isAllowedPref("cc.ui", "x".repeat(UiPrefsCodec.MAX_PREF_VALUE_CHARS + 1))
            && UiPrefsCodec.isAllowedPref("cc.draft:/a", "x".repeat(UiPrefsCodec.MAX_DRAFT_VALUE_CHARS))
            && !UiPrefsCodec.isAllowedPref("cc.draft:/a", "x".repeat(UiPrefsCodec.MAX_DRAFT_VALUE_CHARS + 1))
            && UiPrefsCodec.isAllowedPref("cc.ui", null),
            "isAllowedPref 64 KiB pref cap vs 1.5 MiB draft cap");

        // /sdcard <-> /storage/emulated/0 aliases
        check(UiPrefsCodec.draftAliasPaths(null).isEmpty() && UiPrefsCodec.draftAliasPaths("").isEmpty(),
            "draftAliasPaths empty/null");
        List<String> sdSub = UiPrefsCodec.draftAliasPaths("/sdcard/hachineo/notes.md");
        check(sdSub.contains("/sdcard/hachineo/notes.md") && sdSub.contains("/storage/emulated/0/hachineo/notes.md"),
            "draftAliasPaths /sdcard subpath -> /storage/emulated/0");
        List<String> sdRoot = UiPrefsCodec.draftAliasPaths("/sdcard");
        check(sdRoot.contains("/sdcard") && sdRoot.contains("/storage/emulated/0"),
            "draftAliasPaths /sdcard root");
        List<String> emuSub = UiPrefsCodec.draftAliasPaths("/storage/emulated/0/docs/a.txt");
        check(emuSub.contains("/storage/emulated/0/docs/a.txt") && emuSub.contains("/sdcard/docs/a.txt"),
            "draftAliasPaths /storage/emulated/0 -> /sdcard");
        List<String> notSd = UiPrefsCodec.draftAliasPaths("/sdcard2/foo.txt");
        check(notSd.contains("/sdcard2/foo.txt") && !notSd.contains("/storage/emulated/02/foo.txt"),
            "draftAliasPaths does not corrupt /sdcard2 prefix");

        // Draft LRU eviction by 'at' timestamp (out-of-order + malformed draft as oldest + 16-entry cap)
        Map<String, String> drafts = new LinkedHashMap<>();
        drafts = UiPrefsCodec.mergeDraftUpdate(drafts, "cc.draft:/a", "{\"at\":300}", 3);
        drafts = UiPrefsCodec.mergeDraftUpdate(drafts, "cc.draft:/b", "{\"at\":100}", 3);
        drafts = UiPrefsCodec.mergeDraftUpdate(drafts, "cc.draft:/c", "{\"at\":200}", 3);
        drafts = UiPrefsCodec.mergeDraftUpdate(drafts, "cc.draft:/d", "{\"at\":400}", 3);
        check(drafts.size() == 3 && !drafts.containsKey("cc.draft:/b")
            && drafts.containsKey("cc.draft:/a") && drafts.containsKey("cc.draft:/c") && drafts.containsKey("cc.draft:/d"),
            "mergeDraftUpdate evicts oldest 'at' timestamp (not insertion order)");

        // Malformed JSON draft has at=0 and is evicted before valid timestamps
        drafts.put("cc.draft:/corrupt", "{bad");
        Map<String, String> afterCorrupt = UiPrefsCodec.mergeDraftUpdate(drafts, "cc.draft:/e", "{\"at\":500}", 3);
        check(afterCorrupt.size() == 3 && !afterCorrupt.containsKey("cc.draft:/corrupt"),
            "mergeDraftUpdate treats malformed draft as oldest (at=0)");

        // Full MAX_STORED_DRAFTS (16) cap + oversized & null eviction + invalid key ignore
        Map<String, String> cap16 = new LinkedHashMap<>();
        for (int i = 1; i <= 18; i++) {
            cap16 = UiPrefsCodec.mergeDraftUpdate(cap16, "cc.draft:/f" + i, "{\"at\":" + (1000L + i) + "}",
                UiPrefsCodec.MAX_STORED_DRAFTS);
        }
        check(cap16.size() == 16 && !cap16.containsKey("cc.draft:/f1") && !cap16.containsKey("cc.draft:/f2")
            && cap16.containsKey("cc.draft:/f3") && cap16.containsKey("cc.draft:/f18"),
            "mergeDraftUpdate enforces MAX_STORED_DRAFTS (16)");
        String tooBig = "{\"at\":9999,\"v\":\"" + "x".repeat(UiPrefsCodec.MAX_DRAFT_VALUE_CHARS) + "\"}";
        Map<String, String> afterBig = UiPrefsCodec.mergeDraftUpdate(cap16, "cc.draft:/f18", tooBig, 16);
        check(afterBig.size() == 15 && !afterBig.containsKey("cc.draft:/f18"), "oversized draft evicts existing entry");
        Map<String, String> afterDel = UiPrefsCodec.mergeDraftUpdate(afterBig, "cc.draft:/f17", null, 16);
        check(afterDel.size() == 14 && !afterDel.containsKey("cc.draft:/f17"), "null value removes draft");
        check(afterDel.equals(UiPrefsCodec.mergeDraftUpdate(afterDel, "not.a.draft", "{\"at\":1}", 16)),
            "invalid draft key leaves map unchanged");

        // cc.ui helpers
        check(UiPrefsCodec.parseUiMap("{bad").isEmpty() && UiPrefsCodec.parseUiMap("[1,2]").isEmpty(),
            "parseUiMap falls back to empty map");
        String ui1 = UiPrefsCodec.withUiField("{\"extImg\":true}", "motion", "off");
        check(Boolean.TRUE.equals(UiPrefsCodec.parseUiMap(ui1).get("extImg"))
                && "off".equals(UiPrefsCodec.motionModeFromUi(ui1)),
            "withUiField adds field while preserving siblings and motionModeFromUi reads back");
        String ui2 = UiPrefsCodec.withUiField(ui1, "extImg", null);
        check(!UiPrefsCodec.parseUiMap(ui2).containsKey("extImg")
                && "off".equals(UiPrefsCodec.motionModeFromUi(ui2)),
            "withUiField(null) removes target field while preserving siblings");
        check("auto".equals(UiPrefsCodec.normalizeMotionMode("invalid"))
            && "on".equals(UiPrefsCodec.normalizeMotionMode("on"))
            && "off".equals(UiPrefsCodec.normalizeMotionMode("off")),
            "normalizeMotionMode");
        check(List.of("new", "files", "term", "web", "palette").equals(
            UiPrefsCodec.topbarOrderFromUi("{\"topbar\":{\"order\":[\"new\",\"bogus\",\"new\",\"files\"]}}"))
            && UiPrefsCodec.DEFAULT_TOPBAR_ORDER.equals(UiPrefsCodec.topbarOrderFromUi((String) null)),
            "topbarOrderFromUi normalizes and completes default order");
    }

    private static void testR120SettingsEnvelopeAndObjectProjections() {
        // 1. SettingsEnvelope.requireObjectRoot rejects non-object roots (array/null/primitive/malformed)
        Map<String, Object> objRoot = SettingsEnvelope.requireObjectRoot("{\"k\":1}");
        check(MiniJson.numInt(objRoot, "k", 0) == 1, "R-120: requireObjectRoot accepts JSON object");
        for (String badRoot : List.of("[]", "[1,2]", "null", "\"str\"", "123", "true", "{bad", "")) {
            checkThrowsIae(() -> SettingsEnvelope.requireObjectRoot(badRoot, "bad root"),
                "R-120: requireObjectRoot rejects non-object root: " + badRoot);
        }
        checkThrowsIae(() -> SettingsEnvelope.requireObjectRoot(null, "null json"),
            "R-120: requireObjectRoot rejects Java null");
        check(SettingsEnvelope.optionalObject(null).isEmpty()
                && SettingsEnvelope.optionalObject(List.of(1)).isEmpty()
                && SettingsEnvelope.optionalObject(objRoot).size() == 1,
            "R-120: optionalObject explicitly allows absent/non-map sub-objects");

        // 2. SettingsEnvelope.settingsPayload, optionalNestedSettings, hiddenProvidersRaw, isErrorObject
        Map<String, Object> flatRoot = SettingsEnvelope.requireObjectRoot(
            "{\"provider\":\"p1\",\"model\":\"m1\",\"hiddenModels\":[\"h1\"]}");
        check(SettingsEnvelope.settingsPayload(flatRoot) == flatRoot
                && SettingsEnvelope.optionalNestedSettings(flatRoot) == null
                && SettingsEnvelope.hasFlatProviderSettings(flatRoot)
                && List.of("h1").equals(SettingsEnvelope.hiddenProvidersRaw(flatRoot)),
            "R-120: flat settings root uses root directly and resolves hiddenModels alias");

        Map<String, Object> nestedRoot = SettingsEnvelope.requireObjectRoot(
            "{\"ok\":true,\"provider\":\"outer\",\"settings\":{\"model\":\"m2\",\"hiddenProviders\":[],\"hiddenModels\":[\"ignored\"]}}");
        Map<String, Object> nestedPayload = SettingsEnvelope.settingsPayload(nestedRoot);
        check(nestedPayload != nestedRoot && "m2".equals(nestedPayload.get("model"))
                && SettingsEnvelope.optionalNestedSettings(nestedRoot) != null
                && List.of().equals(SettingsEnvelope.hiddenProvidersRaw(nestedPayload)),
            "R-120: nested settings extracted and explicit empty hiddenProviders overrides hiddenModels");

        Map<String, Object> nullNestedRoot = SettingsEnvelope.requireObjectRoot(
            "{\"provider\":\"flatFallback\",\"settings\":null}");
        check(SettingsEnvelope.settingsPayload(nullNestedRoot) == nullNestedRoot
                && SettingsEnvelope.optionalNestedSettings(nullNestedRoot) == null,
            "R-120: settings:null falls back to root in settingsPayload while optionalNestedSettings returns null");

        check(SettingsEnvelope.isErrorObject(SettingsEnvelope.requireObjectRoot("{\"ok\":false,\"message\":\"m\"}"))
                && SettingsEnvelope.isErrorObject(SettingsEnvelope.requireObjectRoot("{\"error\":\"e\"}"))
                && !SettingsEnvelope.isErrorObject(SettingsEnvelope.requireObjectRoot("{\"ok\":true}"))
                && !SettingsEnvelope.isErrorObject(SettingsEnvelope.requireObjectRoot("{}"))
                && "m".equals(SettingsEnvelope.rawMessageOrError(
                    SettingsEnvelope.requireObjectRoot("{\"message\":\"m\",\"error\":\"e\"}")))
                && "e".equals(SettingsEnvelope.rawMessageOrError(
                    SettingsEnvelope.requireObjectRoot("{\"message\":\"\",\"error\":\"e\"}"))),
            "R-120: isErrorObject and rawMessageOrError contract");

        // 3. SettingsDeviceModels: Map projection parity with String wrappers & non-object rejection
        String coreNestedJson = "{\"provider\":\"outerP\",\"maxParallel\":6,\"safeMode\":true,\"workspace\":\"/w\","
            + "\"settings\":{\"model\":\"sonnet\",\"permissionMode\":\"plan\",\"hiddenModels\":[\"legacyP\"]}}";
        Map<String, Object> coreRoot = SettingsEnvelope.requireObjectRoot(coreNestedJson);
        SettingsDeviceModels.CoreSettings csFromObj = SettingsDeviceModels.parseCoreSettingsFromObject(coreRoot);
        SettingsDeviceModels.CoreSettings csFromStr = SettingsDeviceModels.parseCoreSettings(coreNestedJson);
        check(csFromObj.equals(csFromStr) && "outerP".equals(csFromObj.provider())
                && List.of("legacyP").equals(csFromObj.hiddenProviders()) && csFromObj.safeMode(),
            "R-120: parseCoreSettingsFromObject matches parseCoreSettings(String) with aliases and fallbacks");
        check(SettingsDeviceModels.CoreSettings.DEFAULT.equals(SettingsDeviceModels.parseCoreSettingsFromObject(null)),
            "R-120: parseCoreSettingsFromObject(null) safely yields DEFAULT");

        String execJson = "{\"mode\":\"loader\",\"restart\":true,\"message\":\"restarting\",\"ldso\":\"missing\"}";
        check(SettingsDeviceModels.parseExecModeFromObject(SettingsEnvelope.requireObjectRoot(execJson))
                .equals(SettingsDeviceModels.parseExecMode(execJson)),
            "R-120: parseExecModeFromObject matches String wrapper with legacy aliases");
        String memJson = "{\"ok\":true,\"enabled\":true,\"mem\":{\"total\":4096},\"apps\":[{\"pkg\":\"a.b\",\"pss\":12}]}";
        check(SettingsDeviceModels.parseMemStatusFromObject(SettingsEnvelope.requireObjectRoot(memJson))
                .equals(SettingsDeviceModels.parseMemStatus(memJson)),
            "R-120: parseMemStatusFromObject matches String wrapper");
        String clearJson = "{\"ok\":true,\"dryRun\":true,\"stopped\":[\"a.b\"]}";
        check(SettingsDeviceModels.parseMemClearFromObject(SettingsEnvelope.requireObjectRoot(clearJson))
                .equals(SettingsDeviceModels.parseMemClear(clearJson)),
            "R-120: parseMemClearFromObject matches String wrapper");
        String auditJson = "{\"ok\":true,\"supported\":true,\"items\":[{\"t\":1000,\"by\":\"gateway\",\"cmd\":\"ls\",\"rc\":0,\"ms\":5}]}";
        check(SettingsDeviceModels.parsePrivAuditFromObject(SettingsEnvelope.requireObjectRoot(auditJson))
                .equals(SettingsDeviceModels.parsePrivAudit(auditJson)),
            "R-120: parsePrivAuditFromObject matches String wrapper");
        String notifyJson = "{\"ok\":true,\"done\":true,\"ask\":false,\"system\":true,\"chDone\":true,\"chAsk\":true}";
        check(SettingsDeviceModels.parseNotifyStatusFromObject(SettingsEnvelope.requireObjectRoot(notifyJson))
                .equals(SettingsDeviceModels.parseNotifyStatus(notifyJson)),
            "R-120: parseNotifyStatusFromObject matches String wrapper");
        String devToolsJson = "{\"ok\":true,\"on\":true,\"tools\":[{\"name\":\"screenshot\",\"enabled\":true}]}";
        check(SettingsDeviceModels.parseDeviceToolsStatusFromObject(SettingsEnvelope.requireObjectRoot(devToolsJson))
                .equals(SettingsDeviceModels.parseDeviceToolsStatus(devToolsJson)),
            "R-120: parseDeviceToolsStatusFromObject matches String wrapper");
        String fontsJson = "{\"items\":[{\"id\":\"0123456789ab\",\"name\":\"Mono\",\"size\":100}],\"max\":1024,\"count\":5}";
        check(SettingsDeviceModels.parseUserFontListFromObject(SettingsEnvelope.requireObjectRoot(fontsJson))
                .equals(SettingsDeviceModels.parseUserFontList(fontsJson)),
            "R-120: parseUserFontListFromObject matches String wrapper");
        check("unreachable".equals(SettingsDeviceModels.parsePrivStatusMap(null).state()),
            "R-120: parsePrivStatusMap(null) fails closed to unreachable");

        // 4. SettingsProviderModels & UsageModels: single-parse Map projections (including nested limits & timezone billing)
        String provsJson = "{\"active\":\"agy\",\"providers\":[{\"id\":\"agy\",\"label\":\"AGY\",\"login\":true,\"active\":true}]}";
        check(SettingsProviderModels.parseProvidersFromObject(SettingsEnvelope.requireObjectRoot(provsJson))
                .equals(SettingsProviderModels.parseProviders(provsJson)),
            "R-120: parseProvidersFromObject matches String wrapper");

        Map<String, Object> syntheticLogin = new LinkedHashMap<>();
        syntheticLogin.put("loggedIn", Boolean.TRUE);
        syntheticLogin.put("email", "u@example.com");
        syntheticLogin.put("limits", Map.of("credits", 77, "fiveHour", Map.of("used", 42.0, "resetsAt", 9999)));
        SettingsProviderModels.LoginStatus synLogin = SettingsProviderModels.parseLoginStatusFromObject(syntheticLogin);
        UsageModels.LoginStatus usageSynLogin = UsageModels.parseLoginStatusFromObject(syntheticLogin);
        check(synLogin.loggedIn() && synLogin.limits() != null && synLogin.limits().equals(usageSynLogin.limits())
                && synLogin.limits().credits() == 77,
            "R-120: parseLoginStatusFromObject projects quota limits from same Map without re-parsing JSON");

        String startAliasJson = "{\"ok\":true,\"pending\":true,\"url\":\"javascript:evil\",\"manualUrl\":\"https://auth.example/ok\"}";
        check(SettingsProviderModels.parseLoginStartFromObject(SettingsEnvelope.requireObjectRoot(startAliasJson))
                .equals(SettingsProviderModels.parseLoginStart(startAliasJson)),
            "R-120: parseLoginStartFromObject matches String wrapper with manualUrl fallback");

        TimeZone tzTokyo = TimeZone.getTimeZone("Asia/Tokyo");
        long nowMs = System.currentTimeMillis();
        Map<String, Object> syntheticBilling = new LinkedHashMap<>();
        syntheticBilling.put("id", "deepseek");
        syntheticBilling.put("kind", "token");
        syntheticBilling.put("hasKey", Boolean.TRUE);
        syntheticBilling.put("balance", 9.5);
        syntheticBilling.put("currency", "USD");
        syntheticBilling.put("tok", List.of(List.of(nowMs + 5000L, 100L, 50L, 25L)));
        syntheticBilling.put("tokOld", Map.of("in", 200L, "out", 100L, "cache", 50L));
        SettingsProviderModels.BillingSummary synBill = SettingsProviderModels.parseBillingFromObject(syntheticBilling, tzTokyo);
        UsageModels.BillingInfo usageBill = UsageModels.parseBillingFromObject(syntheticBilling, tzTokyo);
        check(synBill.supported() && synBill.todayTokens() == usageBill.todayTotal() && synBill.totalTokens() == 525L,
            "R-120: parseBillingFromObject projects UsageModels billing from same Map with TimeZone preserved");

        // 5. String wrappers reject non-object JSON roots consistently
        for (String bad : List.of("[]", "null", "123")) {
            checkThrowsIae(() -> SettingsDeviceModels.parseCoreSettings(bad), "R-120: parseCoreSettings rejects " + bad);
            checkThrowsIae(() -> SettingsDeviceModels.parseExecMode(bad), "R-120: parseExecMode rejects " + bad);
            checkThrowsIae(() -> SettingsDeviceModels.parseUserFontList(bad), "R-120: parseUserFontList rejects " + bad);
            checkThrowsIae(() -> SettingsProviderModels.parseProviders(bad), "R-120: parseProviders rejects " + bad);
            checkThrowsIae(() -> SettingsProviderModels.parseLoginStatus(bad), "R-120: parseLoginStatus rejects " + bad);
            checkThrowsIae(() -> SettingsProviderModels.parseBilling(bad, tzTokyo), "R-120: parseBilling rejects " + bad);
            checkThrowsIae(() -> UsageModels.parseLoginStatus(bad), "R-120: UsageModels.parseLoginStatus rejects " + bad);
            checkThrowsIae(() -> UsageModels.parseBilling(bad, tzTokyo), "R-120: UsageModels.parseBilling rejects " + bad);
        }
    }

    private static void testR122ProviderFormMaxConcurrencyConsolidation() {
        // 1. Strict parser boundaries aligned with gateway/gw/openaicompat.mjs (1..16 integer only)
        check(ProviderKeyFormRules.parseMaxConcurrencySpec(null).isBlank()
                && ProviderKeyFormRules.parseMaxConcurrencySpec("").isBlank()
                && ProviderKeyFormRules.parseMaxConcurrencySpec("   ").isBlank(),
            "R-122: blank/null maxConcurrency parses as BLANK");
        check(ProviderKeyFormRules.parseMaxConcurrencySpec("1").isValid()
                && ProviderKeyFormRules.parseMaxConcurrencySpec("1").value() == 1
                && ProviderKeyFormRules.parseMaxConcurrencySpec("16").isValid()
                && ProviderKeyFormRules.parseMaxConcurrencySpec("16").value() == 16
                && ProviderKeyFormRules.parseMaxConcurrencySpec(" 9 ").isValid()
                && ProviderKeyFormRules.parseMaxConcurrencySpec(" 9 ").value() == 9
                && ProviderKeyFormRules.parseMaxConcurrencySpec("06").isValid()
                && ProviderKeyFormRules.parseMaxConcurrencySpec("06").value() == 6,
            "R-122: valid boundaries 1..16 (with trim/leading-zero) parse accurately");
        for (String bad : List.of("0", "00", "-1", "+4", "17", "1.5", "abc", "6a", "99999999999")) {
            check(ProviderKeyFormRules.parseMaxConcurrencySpec(bad).isInvalid(),
                "R-122: invalid/OOB maxConcurrency rejected: " + bad);
        }

        // 2. Non-OpenAI providers never expose, dirty-check, validate, or emit maxConcurrency
        SettingsProviderModels.ProviderEntry customGemini = new SettingsProviderModels.ProviderEntry(
            "custom", "Custom Gemini", "", "custom", true, false, false,
            "https://proxy.example.com", "", "gemini-api-key", "gemini",
            "gemini-2.5-pro", "", false, 0, 8, List.of(), "", "", "", true, "9999", false, false, false
        );
        check(!ProviderKeyFormRules.isMaxConcurrencyWritable(customGemini)
                && "".equals(SettingsProviderModels.KeyFormDraft.fromProvider(customGemini).maxConcurrencyText()),
            "R-122: non-OpenAI provider treats maxConcurrency as non-writable and blank");
        SettingsProviderModels.KeyFormDraft geminiWithBadConc = new SettingsProviderModels.KeyFormDraft(
            "custom", "", "https://proxy.example.com", "gemini-2.5-pro", "", "", "", "", false, "999"
        );
        check(!geminiWithBadConc.isDirtyCustom(customGemini) && !geminiWithBadConc.needsSave(customGemini, false),
            "R-122: non-OpenAI ignores maxConcurrencyText in dirty/needsSave checks");
        SettingsProviderModels.SavePayloadResult geminiSave = geminiWithBadConc.buildSavePayload(customGemini, true);
        check(geminiSave.ok() && !geminiSave.body().containsKey("maxConcurrency"),
            "R-122: non-OpenAI payload omits maxConcurrency and does not fail on stale text");

        // 3. OpenAI omit vs explicit clear vs update vs OOB rejection
        SettingsProviderModels.ProviderEntry openAiUnset = new SettingsProviderModels.ProviderEntry(
            "openai", "OpenAI", "", "custom", true, false, false,
            "https://api.openai.com/v1", "", "bearer", "openai",
            "gpt-4o", "", false, 128000, 0, List.of(), "", "", "", true, "1234", false, false, true
        );
        SettingsProviderModels.ProviderEntry openAiWith12 = new SettingsProviderModels.ProviderEntry(
            "openai", "OpenAI", "", "custom", true, false, false,
            "https://api.openai.com/v1", "", "bearer", "openai",
            "gpt-4o", "", false, 128000, 12, List.of(), "", "", "", true, "1234", false, false, true
        );
        SettingsProviderModels.KeyFormDraft unsetSnap = SettingsProviderModels.KeyFormDraft.fromProvider(openAiUnset);
        check("".equals(unsetSnap.maxConcurrencyText())
                && !unsetSnap.isDirtyCustom(openAiUnset)
                && !unsetSnap.needsSave(openAiUnset, false),
            "R-122: unset OpenAI baseline yields blank clean draft");
        SettingsProviderModels.SavePayloadResult unsetSave = unsetSnap.buildSavePayload(openAiUnset, true);
        check(unsetSave.ok() && !unsetSave.body().containsKey("maxConcurrency"),
            "R-122: untouched blank OpenAI baseline omits maxConcurrency instead of sending null");

        SettingsProviderModels.KeyFormDraft snap12 = SettingsProviderModels.KeyFormDraft.fromProvider(openAiWith12);
        check("12".equals(snap12.maxConcurrencyText())
                && !snap12.isDirtyCustom(openAiWith12)
                && !snap12.needsSave(openAiWith12, false),
            "R-122: fromProvider populates OpenAI maxConcurrency=12 as clean baseline");
        SettingsProviderModels.SavePayloadResult unchanged12 = snap12.buildSavePayload(openAiWith12, true);
        check(unchanged12.ok() && !unchanged12.body().containsKey("maxConcurrency"),
            "R-122: unchanged OpenAI maxConcurrency omits key so server value stays untouched");

        SettingsProviderModels.KeyFormDraft padded12 = new SettingsProviderModels.KeyFormDraft(
            snap12.providerId(), "", snap12.baseUrl(), snap12.defaultModel(), snap12.fastModel(),
            snap12.modelsUrl(), snap12.contextWindowText(), snap12.extraModelsText(), snap12.inlineImages(), " 12 "
        );
        check(!padded12.isDirtyCustom(openAiWith12), "R-122: whitespace-padded identical concurrency stays clean");

        // Explicit clear (12 -> "" or "   ")
        SettingsProviderModels.KeyFormDraft cleared = new SettingsProviderModels.KeyFormDraft(
            snap12.providerId(), "", snap12.baseUrl(), snap12.defaultModel(), snap12.fastModel(),
            snap12.modelsUrl(), snap12.contextWindowText(), snap12.extraModelsText(), snap12.inlineImages(), "   "
        );
        check(cleared.isDirtyCustom(openAiWith12) && cleared.needsSave(openAiWith12, false),
            "R-122: clearing non-zero maxConcurrency marks dirty and triggers save before test");
        SettingsProviderModels.SavePayloadResult clearPayload = cleared.buildSavePayload(openAiWith12, false);
        check(clearPayload.ok()
                && clearPayload.body().containsKey("maxConcurrency")
                && clearPayload.body().get("maxConcurrency") == null,
            "R-122: explicit clear emits maxConcurrency=null (distinct from omit)");

        // Valid boundary updates (1 and 16)
        for (int bound : new int[] { 1, 16 }) {
            SettingsProviderModels.KeyFormDraft upd = new SettingsProviderModels.KeyFormDraft(
                snap12.providerId(), "", snap12.baseUrl(), snap12.defaultModel(), snap12.fastModel(),
                snap12.modelsUrl(), snap12.contextWindowText(), snap12.extraModelsText(), snap12.inlineImages(),
                String.valueOf(bound)
            );
            check(upd.isDirtyCustom(openAiWith12) && upd.needsSave(openAiWith12, false),
                "R-122: editing maxConcurrency to boundary " + bound + " marks dirty");
            SettingsProviderModels.SavePayloadResult res = upd.buildSavePayload(openAiWith12, false);
            check(res.ok() && Integer.valueOf(bound).equals(res.body().get("maxConcurrency")),
                "R-122: boundary " + bound + " emitted as Integer");
        }

        // Invalid / OOB inputs fail both Save and Test paths with canonical error code
        for (String bad : List.of("0", "-2", "17", "1.5", "xyz")) {
            SettingsProviderModels.KeyFormDraft badDraft = new SettingsProviderModels.KeyFormDraft(
                snap12.providerId(), "", snap12.baseUrl(), snap12.defaultModel(), snap12.fastModel(),
                snap12.modelsUrl(), snap12.contextWindowText(), snap12.extraModelsText(), snap12.inlineImages(), bad
            );
            check(badDraft.isDirtyCustom(openAiWith12) && badDraft.needsSave(openAiWith12, false),
                "R-122: invalid maxConcurrency '" + bad + "' treated as dirty so Test does not silently skip validation");
            SettingsProviderModels.SavePayloadResult res = badDraft.buildSavePayload(openAiWith12, false);
            check(!res.ok() && ProviderKeyFormRules.ERR_BAD_MAX_CONCURRENCY.equals(res.errorMessage()),
                "R-122: invalid maxConcurrency '" + bad + "' returns ERR_BAD_MAX_CONCURRENCY");
        }

        // 4. hasChangedSince anti-race guard detects maxConcurrencyText edits alone
        SettingsProviderModels.KeyFormDraft concOnlyEdit = new SettingsProviderModels.KeyFormDraft(
            snap12.providerId(), snap12.apiKey(), snap12.baseUrl(), snap12.defaultModel(), snap12.fastModel(),
            snap12.modelsUrl(), snap12.contextWindowText(), snap12.extraModelsText(), snap12.inlineImages(), "8"
        );
        check(concOnlyEdit.hasChangedSince(snap12)
                && !snap12.hasChangedSince(SettingsProviderModels.KeyFormDraft.fromProvider(openAiWith12)),
            "R-122: hasChangedSince detects in-flight maxConcurrencyText edits without external card checks");

        // 5. Save -> gateway response read-back echo consistency (set=14 and clear->default=6)
        Map<String, Object> saved14Obj = SettingsEnvelope.requireObjectRoot(
            "{\"id\":\"openai\",\"label\":\"OpenAI\",\"custom\":true,\"protocol\":\"openai\","
                + "\"baseUrl\":\"https://api.openai.com/v1\",\"defaultModel\":\"gpt-4o\","
                + "\"contextWindow\":128000,\"maxConcurrency\":14,\"hasKey\":true,\"active\":true}"
        );
        SettingsProviderModels.ProviderEntry saved14 = SettingsProviderModels.parseProviderEntry(saved14Obj);
        SettingsProviderModels.KeyFormDraft echo14 = SettingsProviderModels.KeyFormDraft.fromProvider(saved14);
        check("14".equals(echo14.maxConcurrencyText())
                && !echo14.isDirtyCustom(saved14)
                && !echo14.needsSave(saved14, false),
            "R-122: save-then-read echoes maxConcurrency=14 and returns clean state");

        Map<String, Object> clearedDefaultObj = SettingsEnvelope.requireObjectRoot(
            "{\"id\":\"openai\",\"label\":\"OpenAI\",\"custom\":true,\"protocol\":\"openai\","
                + "\"baseUrl\":\"https://api.openai.com/v1\",\"defaultModel\":\"gpt-4o\","
                + "\"contextWindow\":128000,\"maxConcurrency\":6,\"hasKey\":true,\"active\":true}"
        );
        SettingsProviderModels.ProviderEntry clearedDefault = SettingsProviderModels.parseProviderEntry(clearedDefaultObj);
        SettingsProviderModels.KeyFormDraft echoDefault = SettingsProviderModels.KeyFormDraft.fromProvider(clearedDefault);
        check("6".equals(echoDefault.maxConcurrencyText()) && !echoDefault.isDirtyCustom(clearedDefault),
            "R-122: clear-then-read echoes gateway default 6 and returns clean state");

        // 6. 1-arg buildSavePayload validates & emits maxConcurrency when present
        SettingsProviderModels.SavePayloadResult singleValid = SettingsProviderModels.buildSavePayload(
            new SettingsProviderModels.KeyFormDraft("openai", "sk-1", "https://api.openai.com/v1", "gpt-4o", "", "", "", "", false, "8")
        );
        check(singleValid.ok() && Integer.valueOf(8).equals(singleValid.body().get("maxConcurrency")),
            "R-122: 1-arg buildSavePayload emits valid maxConcurrency");
        SettingsProviderModels.SavePayloadResult singleInvalid = SettingsProviderModels.buildSavePayload(
            new SettingsProviderModels.KeyFormDraft("openai", "sk-1", "https://api.openai.com/v1", "gpt-4o", "", "", "", "", false, "99")
        );
        check(!singleInvalid.ok() && ProviderKeyFormRules.ERR_BAD_MAX_CONCURRENCY.equals(singleInvalid.errorMessage()),
            "R-122: 1-arg buildSavePayload rejects out-of-range maxConcurrency");
    }
}
