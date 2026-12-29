package ha.chi.neo.ui.theme;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import android.graphics.fonts.FontStyle;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * 用户导入字体（"u:<12位十六进制id>"）的本地缓存定位与回落链构造。
 * - 界面槽位：用户字体 → CC Inter → 系统 sans-serif
 * - 回复槽位：用户字体 → CC Spectral → 系统 serif
 */
public final class UserFontStore {
    private static final Object LOCK = new Object();
    private static final int MAX_CACHE_ENTRIES = 16;
    private static final Map<String, Typeface> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Typeface> e) { return size() > MAX_CACHE_ENTRIES; }
    };
    private static final Map<String, Integer> ID_GEN = new HashMap<>();
    private static final AtomicInteger GENERATION = new AtomicInteger(1);
    private static final int MAX_SFNT_BYTES = 64 * 1024 * 1024;

    private UserFontStore() {}

    public static int generation() { return GENERATION.get(); }
    public static int idGeneration(String id) {
        if (id == null || id.isEmpty()) return 0;
        synchronized (LOCK) { return ID_GEN.getOrDefault(id, 0); }
    }
    public static boolean isCached(Context ctx, String id) { return resolveExistingFile(ctx, id) != null; }
    public static String userFontId(String pref) { return isUserFontPref(pref) ? pref.substring(2) : ""; }

    public static void deleteCached(Context ctx, String id) {
        if (!isValidId(id)) return;
        File p = cacheFile(ctx, id), l = legacyCacheFile(ctx, id);
        if (p != null && p.exists()) p.delete();
        if (l != null && l.exists()) l.delete();
        invalidate(id);
    }

    public static boolean isValidId(String id) {
        if (id == null || id.length() != 12) return false;
        for (int i = 0; i < 12; i++) {
            char c = id.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    public static boolean isUserFontPref(String pref) {
        return pref != null && pref.length() == 14 && pref.startsWith("u:") && isValidId(pref.substring(2));
    }

    public static File cacheDir(Context ctx) {
        if (ctx == null) return null;
        try {
            File base = ctx.getFilesDir();
            if (base == null) base = ctx.getCacheDir();
            return base == null ? null : new File(base, "user-fonts");
        } catch (Throwable ignored) { return null; }
    }

    public static File cacheFile(Context ctx, String id) {
        if (!isValidId(id)) return null;
        File dir = cacheDir(ctx);
        return dir == null ? null : new File(dir, id + ".font");
    }

    private static File legacyCacheFile(Context ctx, String id) {
        if (ctx == null || !isValidId(id)) return null;
        try {
            File cBase = ctx.getCacheDir();
            return cBase == null ? null : new File(new File(cBase, "user-fonts"), id + ".font");
        } catch (Throwable ignored) { /* 忽略无缓存目录环境 */ return null; }
    }

    private static File resolveExistingFile(Context ctx, String id) {
        File primary = cacheFile(ctx, id);
        if (primary != null && primary.isFile() && primary.length() >= 12) return primary;
        File legacy = legacyCacheFile(ctx, id);
        return (legacy != null && legacy.isFile() && legacy.length() >= 12) ? legacy : null;
    }

    public static void invalidate(String id) {
        if (id == null || id.isEmpty()) return;
        synchronized (LOCK) {
            CACHE.keySet().removeIf(k -> k.startsWith(id + ":"));
            ID_GEN.merge(id, 1, Integer::sum);
            GENERATION.incrementAndGet();
        }
    }

    public static boolean isWoffHeader(byte[] head, int len) {
        return head != null && len >= 4
            && head[0] == 'w' && head[1] == 'O' && head[2] == 'F' && head[3] == 'F';
    }

    /** 将 WOFF 1.0（wOFF）无损解包为标准 SFNT（ttf/otf），非 WOFF 原样返回；损坏返回 null。 */
    public static byte[] unpackWoffIfNeeded(byte[] raw) {
        if (raw == null || raw.length < 12) return raw;
        if (!isWoffHeader(raw, raw.length)) return raw;
        if (raw.length < 44) return null;
        int flavor = be32(raw, 4);
        int numTables = be16(raw, 12);
        if (numTables <= 0 || numTables > 256 || 44 + numTables * 20 > raw.length) return null;
        int entrySel = 0, pow2 = 1;
        while ((pow2 << 1) <= numTables) { pow2 <<= 1; entrySel++; }
        int searchRange = pow2 * 16;
        int rangeShift = numTables * 16 - searchRange;
        int dataOffset = 12 + numTables * 16;
        byte[][] tableData = new byte[numTables][];
        int[] tags = new int[numTables], sums = new int[numTables], origLens = new int[numTables];
        long totalOut = dataOffset;
        for (int i = 0; i < numTables; i++) {
            int r = 44 + i * 20;
            tags[i] = be32(raw, r);
            int off = be32(raw, r + 4), clen = be32(raw, r + 8), olen = be32(raw, r + 12);
            sums[i] = be32(raw, r + 16);
            if (off < 44 || clen < 0 || olen < 0 || clen > olen || (long) off + clen > raw.length) return null;
            totalOut += (olen + 3L) & ~3L;
            if (totalOut > MAX_SFNT_BYTES) return null;
            origLens[i] = olen;
            if (clen == olen) {
                byte[] copy = new byte[olen];
                System.arraycopy(raw, off, copy, 0, olen);
                tableData[i] = copy;
            } else {
                byte[] inflated = inflateExact(raw, off, clen, olen);
                if (inflated == null) return null;
                tableData[i] = inflated;
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) totalOut);
        putBe32(out, flavor);
        putBe16(out, numTables);
        putBe16(out, searchRange);
        putBe16(out, entrySel);
        putBe16(out, rangeShift);
        int cur = dataOffset;
        for (int i = 0; i < numTables; i++) {
            putBe32(out, tags[i]);
            putBe32(out, sums[i]);
            putBe32(out, cur);
            putBe32(out, origLens[i]);
            cur += (origLens[i] + 3) & ~3;
        }
        for (int i = 0; i < numTables; i++) {
            out.write(tableData[i], 0, origLens[i]);
            int pad = ((origLens[i] + 3) & ~3) - origLens[i];
            for (int p = 0; p < pad; p++) out.write(0);
        }
        return out.toByteArray();
    }

    private static byte[] inflateExact(byte[] src, int off, int clen, int olen) {
        Inflater inf = new Inflater();
        try {
            inf.setInput(src, off, clen);
            byte[] dst = new byte[olen];
            int pos = 0;
            while (pos < olen && !inf.finished()) {
                int n = inf.inflate(dst, pos, olen - pos);
                if (n <= 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break;
                } else pos += n;
            }
            return pos == olen ? dst : null;
        } catch (DataFormatException e) {
            return null;
        } finally {
            inf.end();
        }
    }

    private static int be16(byte[] b, int o) { return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF); }
    private static int be32(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }
    private static void putBe16(ByteArrayOutputStream o, int v) { o.write((v >>> 8) & 0xFF); o.write(v & 0xFF); }
    private static void putBe32(ByteArrayOutputStream o, int v) {
        o.write((v >>> 24) & 0xFF); o.write((v >>> 16) & 0xFF); o.write((v >>> 8) & 0xFF); o.write(v & 0xFF);
    }

    /** 在后台线程预热指定字体的常规/粗体回落链并写入内存缓存，返回是否新写入了缓存项。 */
    public static boolean prewarmSync(Context ctx, String id, boolean serifFallback) {
        if (ctx == null || !isValidId(id)) return false;
        String baseKey = id + (serifFallback ? ":s" : ":u");
        synchronized (LOCK) { if (CACHE.containsKey(baseKey + ":r") && CACHE.containsKey(baseKey + ":b")) return false; }
        boolean[] added = { false };
        loadFromDiskAndCache(ctx, id, serifFallback, false, added);
        loadFromDiskAndCache(ctx, id, serifFallback, true, added);
        if (added[0]) { synchronized (LOCK) { GENERATION.incrementAndGet(); } return true; }
        return false;
    }

    static Typeface resolveTypeface(Context ctx, String id, boolean serifFallback, boolean bold) {
        if (ctx == null || !isValidId(id)) return null;
        String key = id + (serifFallback ? ":s" : ":u") + (bold ? ":b" : ":r");
        synchronized (LOCK) { Typeface hit = CACHE.get(key); if (hit != null) return hit; }
        // 主线程仅查内存缓存（零磁盘 stat/WOFF 解压/Font.Builder 解析阻塞 144Hz 帧），冷启动预热由 UserFontSync 后台完成
        if (UserFontCacheHelper.isMainThread()) return null;
        return loadFromDiskAndCache(ctx, id, serifFallback, bold, null);
    }

    private static Typeface loadFromDiskAndCache(Context ctx, String id, boolean serifFallback, boolean bold, boolean[] addedOut) {
        String key = id + (serifFallback ? ":s" : ":u") + (bold ? ":b" : ":r");
        int idGenBefore;
        synchronized (LOCK) {
            Typeface hit = CACHE.get(key);
            if (hit != null) return hit;
            idGenBefore = ID_GEN.getOrDefault(id, 0);
        }
        File file = resolveExistingFile(ctx, id);
        if (file == null) return null;
        File usable = UserFontCacheHelper.ensureUnpackedOnDisk(ctx, id, file);
        Typeface built = usable != null ? buildChain(ctx, usable, serifFallback, bold) : null;
        if (built == null) return null;
        synchronized (LOCK) {
            Typeface hit = CACHE.get(key);
            if (hit != null) return hit;
            if (ID_GEN.getOrDefault(id, 0) == idGenBefore) { CACHE.put(key, built); if (addedOut != null) addedOut[0] = true; }
            return built;
        }
    }

    /** 原子替换目标文件：绝不先删原件再改名，失败时保留原文件完整。 */
    public static File replaceFileAtomically(File tmp, File target) throws IOException {
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }

    private static Typeface buildChain(Context ctx, File file, boolean serifFallback, boolean bold) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Font f;
                try {
                    f = new Font.Builder(file)
                        .setWeight(400)
                        .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                        .build();
                } catch (Throwable retryIntrinsic) {
                    f = new Font.Builder(file).build();
                }
                FontFamily userFam = new FontFamily.Builder(f).build();
                Typeface.CustomFallbackBuilder builder = new Typeface.CustomFallbackBuilder(userFam);
                AssetManager am = NativeFontLoader.assetsOf(ctx);
                if (am != null) {
                    // 粗体槽：用户单字重字体留 400（与 700 差 300 触发 faux-bold），内置西文回落直接挂载 spectral-600 / inter-500 并标 700（零双层假粗）
                    FontFamily[] fallbacks = bold
                        ? (serifFallback
                            ? NativeFontLoader.buildBundledBoldSerifFamilies(am, 700)
                            : NativeFontLoader.buildBundledBoldSansFamilies(am, 700))
                        : (serifFallback
                            ? NativeFontLoader.buildBundledSerifFamilies(am)
                            : NativeFontLoader.buildBundledSansFamilies(am));
                    if (fallbacks != null) {
                        for (FontFamily fb : fallbacks) {
                            if (fb != null) builder.addCustomFallback(fb);
                        }
                    }
                }
                return builder
                    .setSystemFallback(serifFallback ? "serif" : "sans-serif")
                    .setStyle(new FontStyle(bold ? 700 : 400, FontStyle.FONT_SLANT_UPRIGHT))
                    .build();
            } catch (Throwable ignored) {
                /* 非 ttf/otf（如 woff/woff2）或损坏文件：静默回落内置字体 */
            }
        }
        try {
            Typeface base = Typeface.createFromFile(file);
            return (base != null && bold) ? NativeFontLoader.createMediumBold(base) : base;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
