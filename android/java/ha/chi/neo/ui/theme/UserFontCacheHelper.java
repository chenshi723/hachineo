package ha.chi.neo.ui.theme;

import android.content.Context;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Atomic disk caching helper for newly uploaded user fonts (keeps UserFontStore.java within 300 lines).
 */
public final class UserFontCacheHelper {
    private static final AtomicLong TMP_SEQ = new AtomicLong(0L);
    private static final int MAX_FONT_BYTES = 64 * 1024 * 1024;
    private static final int MAGIC_TTF = 0x00010000;
    private static final int MAGIC_OTTO = 0x4F54544F;
    private static final int MAGIC_TRUE = 0x74727565;
    private static final int MAGIC_TTCF = 0x74746366;
    private static final int MAGIC_WOF2 = 0x774F4632;

    private UserFontCacheHelper() {}

    /**
     * Validates, unpacks WOFF 1.0 -> SFNT if needed, atomically caches to filesDir/user-fonts/<id>.font,
     * and invalidates UserFontStore cache entries for {@code id}.
     */
    public static boolean cacheUploadedFontBytes(Context ctx, String id, byte[] rawBytes) {
        if (ctx == null || !UserFontStore.isValidId(id)) return false;
        File target = UserFontStore.cacheFile(ctx, id);
        if (!writeCachedFontBytes(target, rawBytes)) return false;
        UserFontStore.invalidate(id);
        return true;
    }

    /** Atomically writes validated font bytes (unpacking WOFF 1.0 -> SFNT) to {@code target}. */
    public static boolean writeCachedFontBytes(File target, byte[] rawBytes) {
        if (target == null || rawBytes == null || rawBytes.length < 12 || rawBytes.length > MAX_FONT_BYTES) {
            return false;
        }
        byte[] toStore = UserFontStore.unpackWoffIfNeeded(rawBytes);
        if (toStore == null || toStore.length < 12 || toStore.length > MAX_FONT_BYTES) return false;
        if (!hasValidFontMagic(toStore)) return false;
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs() && !dir.isDirectory()) return false;
        File tmp = new File(dir, target.getName() + "." + System.nanoTime() + "." + TMP_SEQ.incrementAndGet() + ".up.tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(toStore);
            }
            UserFontStore.replaceFileAtomically(tmp, target);
            return true;
        } catch (IOException ignored) {
            /* Failed write/move; temporary file cleaned up in finally */
            return false;
        } finally {
            if (tmp.exists() && !tmp.delete()) { /* Ignore stale temp cleanup failure */ }
        }
    }

    static boolean isMainThread() {
        try {
            Looper main = Looper.getMainLooper();
            return main != null && Looper.myLooper() == main;
        } catch (RuntimeException ignored) { /* 无头 JVM 桩环境按非主线程处理 */ return false; }
    }

    static File ensureUnpackedOnDisk(Context ctx, String id, File file) {
        try {
            byte[] head = new byte[4];
            try (var in = Files.newInputStream(file.toPath())) {
                if (in.read(head) < 4) return null;
            }
            if (!UserFontStore.isWoffHeader(head, 4)) return file;
            int genBefore = UserFontStore.idGeneration(id);
            byte[] raw = Files.readAllBytes(file.toPath());
            byte[] sfnt = UserFontStore.unpackWoffIfNeeded(raw);
            if (sfnt == null) return null;
            File target = UserFontStore.cacheFile(ctx, id);
            if (target == null) return null;
            File dir = target.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            File tmp = new File(dir, id + "." + System.nanoTime() + "." + TMP_SEQ.incrementAndGet() + ".sfnt.tmp");
            try {
                try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(sfnt); }
                if (UserFontStore.idGeneration(id) != genBefore) return null;
                return UserFontStore.replaceFileAtomically(tmp, target);
            } finally {
                if (tmp.exists() && !tmp.delete()) { /* 忽略清理临时解包文件 */ }
            }
        } catch (IOException ignored) {
            return file;
        }
    }

    public static boolean hasValidFontMagic(byte[] bytes) {
        if (bytes == null || bytes.length < 4) return false;
        int magic = ((bytes[0] & 0xFF) << 24)
            | ((bytes[1] & 0xFF) << 16)
            | ((bytes[2] & 0xFF) << 8)
            | (bytes[3] & 0xFF);
        return magic == MAGIC_TTF
            || magic == MAGIC_OTTO
            || magic == MAGIC_TRUE
            || magic == MAGIC_TTCF
            || magic == MAGIC_WOF2;
    }
}
