package ha.chi.neo.ui.theme;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import android.graphics.fonts.FontStyle;
import android.os.Build;

import java.io.File;

/**
 * 进程级字体加载与缓存（对齐 Web style.css 内置字体链）：
 * - 界面 / 无衬线：CC Inter（西文）→ CC Hei（思源黑体）→ 系统 sans-serif（600 落 Medium，700 为 Bold）
 * - 回复衬线：CC Spectral（西文含斜体）→ CC Song（思源宋体）→ 系统 serif（600/700 落 SemiBold）
 * - 等宽：CC Mono → CC Hei（中文兜底）→ 系统 monospace
 * 低版本或资源缺失时静默降级至公开系统字体 /system/fonts/ 与系统默认族。
 */
public final class NativeFontLoader {
    public static final float LINE_SPACING_MULTIPLIER = 1.48f;
    public static final String MONO_FONT_FEATURE_SETTINGS = "tnum";
    private static final String ASSET_DIR = "native-fonts/";

    public static float readLineSpacingMultiplier(boolean useSerif) { return useSerif ? 1.54f : LINE_SPACING_MULTIPLIER; }
    public static float readLetterSpacing(boolean useSerif) { return useSerif ? 0.01f : 0f; }
    /** Web 仅对内置 CC Inter / CC Hei 设 size-adjust: 93%，跟随系统与导入字体 u:<id> 均保持 100%。 */
    public static float uiFontSizeAdjust() {
        return (useSystemUiFont || !activeUiFontId.isEmpty()) ? 1.0f : NativeTheme.UI_SIZE_ADJUST;
    }

    private static final String[] BODY_FONT_PATHS = {
        "/system/fonts/NotoSansCJK-Regular.ttc", "/system/fonts/NotoSansSC-Regular.otf",
        "/system/fonts/MiSans-Regular.ttf", "/system/fonts/Roboto-Regular.ttf", "/system/fonts/DroidSansFallback.ttf",
    };
    private static final String[] SERIF_FONT_PATHS = {
        "/system/fonts/NotoSerifCJK-Regular.ttc", "/system/fonts/NotoSerif-Regular.ttf", "/system/fonts/DroidSerif-Regular.ttf",
    };
    private static final String[] MONO_FONT_PATHS = {
        "/system/fonts/JetBrainsMono-Regular.ttf", "/system/fonts/RobotoMono-Regular.ttf", "/system/fonts/DroidSansMono.ttf",
    };

    private static final Object LOCK = new Object();
    private static volatile Typeface cachedBody, cachedBodyBold, cachedSystemBold, cachedSerif, cachedSerifBold, cachedMono;
    private static volatile boolean useSystemUiFont;
    private static volatile String activeUiFontId = "", activeReadFontId = "";

    private NativeFontLoader() {}

    public static void setFontSlots(String uifont, String readfont) {
        useSystemUiFont = ThemePrefs.useSystemUiFont(uifont);
        activeUiFontId = UserFontStore.userFontId(uifont);
        activeReadFontId = UserFontStore.userFontId(readfont);
    }
    public static String activeFontTag() {
        return (useSystemUiFont ? "sys" : activeUiFontId) + "/" + activeReadFontId + "#" + UserFontStore.generation();
    }

    public static float bodySpForFs(String fs) {
        if (fs == null) return 14.5f;
        return switch (fs) {
            case "s" -> 13.5f;
            case "l" -> 16.0f;
            case "xl" -> 18.0f;
            default -> 14.5f;
        };
    }

    public static Typeface bodyTypeface(Context ctx) { return bodyTypeface(ctx, false); }

    public static Typeface bodyTypeface(Context ctx, boolean useSerif) {
        if (useSerif) {
            String rid = activeReadFontId;
            if (!rid.isEmpty()) {
                Typeface uf = UserFontStore.resolveTypeface(ctx, rid, true, false);
                if (uf != null) return uf;
            }
            return serifTypeface(ctx);
        }
        String uid = activeUiFontId;
        if (!uid.isEmpty()) {
            Typeface uf = UserFontStore.resolveTypeface(ctx, uid, false, false);
            if (uf != null) return uf;
        }
        if (useSystemUiFont) return Typeface.SANS_SERIF != null ? Typeface.SANS_SERIF : Typeface.DEFAULT;
        Typeface tf = cachedBody;
        if (tf != null) return tf;
        synchronized (LOCK) {
            if (cachedBody != null) return cachedBody;
            Typeface loaded = loadBundledChain(ctx, false);
            if (loaded == null) loaded = probeFirstFont(BODY_FONT_PATHS);
            if (loaded == null) loaded = Typeface.SANS_SERIF != null ? Typeface.SANS_SERIF : Typeface.DEFAULT;
            cachedBody = loaded;
            return loaded;
        }
    }

    public static Typeface serifTypeface(Context ctx) {
        Typeface tf = cachedSerif;
        if (tf != null) return tf;
        synchronized (LOCK) {
            if (cachedSerif != null) return cachedSerif;
            Typeface loaded = loadBundledChain(ctx, true);
            if (loaded == null) loaded = probeFirstFont(SERIF_FONT_PATHS);
            if (loaded == null) loaded = Typeface.SERIF != null ? Typeface.SERIF : Typeface.DEFAULT;
            cachedSerif = loaded;
            return loaded;
        }
    }

    public static Typeface bodyBoldTypeface(Context ctx) { return bodyBoldTypeface(ctx, false); }

    public static Typeface bodyBoldTypeface(Context ctx, boolean useSerif) {
        String id = useSerif ? activeReadFontId : activeUiFontId;
        if (!id.isEmpty()) {
            Typeface uf = UserFontStore.resolveTypeface(ctx, id, useSerif, true);
            if (uf != null) return uf;
        }
        if (!useSerif && useSystemUiFont) {
            if (cachedSystemBold != null) return cachedSystemBold;
            Typeface sb = createMediumBold(Typeface.SANS_SERIF != null ? Typeface.SANS_SERIF : Typeface.DEFAULT);
            cachedSystemBold = sb;
            return sb;
        }
        Typeface cached = useSerif ? cachedSerifBold : cachedBodyBold;
        if (cached != null) return cached;
        Typeface base = bodyTypeface(ctx, useSerif);
        synchronized (LOCK) {
            cached = useSerif ? cachedSerifBold : cachedBodyBold;
            if (cached != null) return cached;
            Typeface bold = loadBundledBoldChain(ctx, useSerif);
            if (bold == null) bold = createMediumBold(base);
            if (useSerif) cachedSerifBold = bold;
            else cachedBodyBold = bold;
            return bold;
        }
    }

    static Typeface createMediumBold(Typeface base) {
        try {
            if (base != null) {
                Typeface bold = Build.VERSION.SDK_INT >= 28
                    ? Typeface.create(base, 600, false)
                    : Typeface.create(base, Typeface.BOLD);
                if (bold != null) return bold;
            }
        } catch (Throwable ignored) { /* fallback to system bold typeface */ }
        return Typeface.DEFAULT_BOLD;
    }

    public static Typeface monoTypeface(Context ctx) {
        Typeface tf = cachedMono;
        if (tf != null) return tf;
        synchronized (LOCK) {
            if (cachedMono != null) return cachedMono;
            Typeface loaded = loadBundledMono(ctx);
            if (loaded == null) loaded = probeFirstFont(MONO_FONT_PATHS);
            if (loaded == null) loaded = Typeface.MONOSPACE != null ? Typeface.MONOSPACE : Typeface.DEFAULT;
            cachedMono = loaded;
            return loaded;
        }
    }

    static FontFamily[] buildBundledSansFamilies(AssetManager am) throws Exception {
        return new FontFamily[] {
            buildFamily(am, new String[] { "inter-400.otf", "inter-500.otf", "inter-500.otf", "inter-700.otf" },
                new int[] { 400, 500, 600, 700 }, new int[] { 0, 0, 0, 0 }),
            buildFamily(am, new String[] { "hei-400.otf", "hei-500.otf", "hei-500.otf", "hei-700.otf" },
                new int[] { 400, 500, 600, 700 }, new int[] { 0, 0, 0, 0 })
        };
    }

    static FontFamily[] buildBundledSerifFamilies(AssetManager am) throws Exception {
        return new FontFamily[] {
            buildFamily(am, new String[] { "spectral-400.otf", "spectral-400i.otf", "spectral-500.otf", "spectral-600.otf", "spectral-600.otf" },
                new int[] { 400, 400, 500, 600, 700 }, new int[] { 0, 1, 0, 0, 0 }),
            buildFamily(am, new String[] { "song-400.otf", "song-600.otf", "song-600.otf" },
                new int[] { 400, 600, 700 }, new int[] { 0, 0, 0 })
        };
    }

    static FontFamily[] buildBundledBoldSansFamilies(AssetManager am, int weight) throws Exception {
        return new FontFamily[] {
            buildFamily(am, new String[] { "inter-500.otf" }, new int[] { weight }, new int[] { 0 }),
            buildFamily(am, new String[] { "hei-500.otf" }, new int[] { weight }, new int[] { 0 })
        };
    }

    static FontFamily[] buildBundledBoldSerifFamilies(AssetManager am, int weight) throws Exception {
        return new FontFamily[] {
            buildFamily(am, new String[] { "spectral-600.otf" }, new int[] { weight }, new int[] { 0 }),
            buildFamily(am, new String[] { "song-600.otf" }, new int[] { weight }, new int[] { 0 })
        };
    }

    private static Typeface loadBundledBoldChain(Context ctx, boolean serif) {
        AssetManager am = assetsOf(ctx);
        if (am == null || Build.VERSION.SDK_INT < 29) return null;
        try {
            FontFamily[] fams = serif ? buildBundledBoldSerifFamilies(am, 600) : buildBundledBoldSansFamilies(am, 600);
            if (fams[0] != null && fams[1] != null) {
                return new Typeface.CustomFallbackBuilder(fams[0]).addCustomFallback(fams[1])
                    .setSystemFallback(serif ? "serif" : "sans-serif")
                    .setStyle(new FontStyle(600, FontStyle.FONT_SLANT_UPRIGHT)).build();
            }
        } catch (Throwable ignored) { /* fall through to createMediumBold */ }
        return null;
    }

    private static Typeface loadBundledChain(Context ctx, boolean serif) {
        AssetManager am = assetsOf(ctx);
        if (am == null) return null;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                FontFamily[] fams = serif ? buildBundledSerifFamilies(am) : buildBundledSansFamilies(am);
                if (fams[0] != null && fams[1] != null) {
                    return new Typeface.CustomFallbackBuilder(fams[0]).addCustomFallback(fams[1])
                        .setSystemFallback(serif ? "serif" : "sans-serif")
                        .setStyle(new FontStyle(400, FontStyle.FONT_SLANT_UPRIGHT)).build();
                }
            } catch (Throwable ignored) { /* fall through */ }
        }
        return loadLegacyAsset(am, serif ? "song-400.otf" : "hei-400.otf");
    }

    private static Typeface loadBundledMono(Context ctx) {
        AssetManager am = assetsOf(ctx);
        if (am == null) return null;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                FontFamily mono = buildFamily(am, new String[] { "ccmono.ttf" }, new int[] { 400 }, new int[] { 0 });
                FontFamily hei = buildFamily(am, new String[] { "hei-400.otf", "hei-500.otf", "hei-700.otf" },
                    new int[] { 400, 500, 700 }, new int[] { 0, 0, 0 });
                if (mono != null) {
                    Typeface.CustomFallbackBuilder b = new Typeface.CustomFallbackBuilder(mono);
                    if (hei != null) b.addCustomFallback(hei);
                    return b.setSystemFallback("monospace").setStyle(new FontStyle(400, FontStyle.FONT_SLANT_UPRIGHT)).build();
                }
            } catch (Throwable ignored) { /* fall through */ }
        }
        return loadLegacyAsset(am, "ccmono.ttf");
    }

    private static FontFamily buildFamily(AssetManager am, String[] names, int[] weights, int[] italicFlags)
        throws Exception {
        if (Build.VERSION.SDK_INT < 29 || names.length == 0) return null;
        FontFamily.Builder fb = null;
        for (int i = 0; i < names.length; i++) {
            int slant = italicFlags[i] != 0 ? FontStyle.FONT_SLANT_ITALIC : FontStyle.FONT_SLANT_UPRIGHT;
            Font f = new Font.Builder(am, ASSET_DIR + names[i])
                .setWeight(weights[i])
                .setSlant(slant)
                .build();
            if (fb == null) fb = new FontFamily.Builder(f);
            else fb.addFont(f);
        }
        return fb != null ? fb.build() : null;
    }

    static AssetManager assetsOf(Context ctx) {
        if (ctx == null) return null;
        try { return ctx.getAssets(); } catch (Throwable ignored) { return null; }
    }

    private static Typeface loadLegacyAsset(AssetManager am, String fileName) {
        try { return Typeface.createFromAsset(am, ASSET_DIR + fileName); } catch (Throwable ignored) { return null; }
    }

    private static Typeface probeFirstFont(String[] paths) {
        for (String path : paths) {
            try {
                File f = new File(path);
                if (f.isFile() && f.canRead()) {
                    Typeface tf = Typeface.createFromFile(f);
                    if (tf != null) return tf;
                }
            } catch (Throwable ignored) { /* skip unreadable or unsupported system font */ }
        }
        return null;
    }
}
