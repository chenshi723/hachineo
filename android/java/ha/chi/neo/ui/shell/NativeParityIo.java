package ha.chi.neo.ui.shell;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

/**
 * 正式包内置的本地手动压测战报落盘 I/O 辅助：
 * - 优先直写 /sdcard/hachineo/parity/；无所有文件权限时自动改用零权限 MediaStore.Downloads
 *   输出到 /sdcard/Download/hachineo-parity/（Android 10+ 零权限、宿主 shell 可直接读取）。
 */
final class NativeParityIo {
    private static final String SUBDIR = "hachineo-parity";
    private static final String REL_PATH = Environment.DIRECTORY_DOWNLOADS + "/" + SUBDIR;

    private final Context ctx;
    private final File directDir;
    private final boolean useMediaStore;

    private NativeParityIo(Context ctx, File directDir, boolean useMediaStore) {
        this.ctx = ctx.getApplicationContext();
        this.directDir = directDir;
        this.useMediaStore = useMediaStore;
    }

    static NativeParityIo open(Context ctx) {
        File preferred = new File("/sdcard/hachineo/parity");
        try {
            if (preferred.exists() || preferred.mkdirs()) {
                File probe = new File(preferred, ".write_probe");
                try (FileOutputStream fos = new FileOutputStream(probe)) { fos.write('1'); }
                probe.delete();
                return new NativeParityIo(ctx, preferred, false);
            }
        } catch (Exception ignored) { /* 无直写权限时改走零权限 MediaStore.Downloads */ }
        if (Build.VERSION.SDK_INT >= 29) {
            return new NativeParityIo(ctx, null, true);
        }
        File ext = ctx.getExternalFilesDir("parity");
        File dir = ext != null ? ext : new File(ctx.getFilesDir(), "parity");
        dir.mkdirs();
        return new NativeParityIo(ctx, dir, false);
    }

    String displayLocation() {
        if (useMediaStore) return "/sdcard/" + REL_PATH;
        return directDir != null ? directDir.getAbsolutePath() : "";
    }

    void writeBytes(String fileName, String mime, byte[] data) throws Exception {
        if (!useMediaStore) {
            if (directDir != null && !directDir.exists()) directDir.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(new File(directDir, fileName))) {
                fos.write(data);
            }
            return;
        }
        if (Build.VERSION.SDK_INT < 29) throw new IllegalStateException("MediaStore.Downloads requires API 29+");
        ContentResolver cr = ctx.getContentResolver();
        Uri col = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        String sel = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND ("
            + MediaStore.MediaColumns.RELATIVE_PATH + "=? OR "
            + MediaStore.MediaColumns.RELATIVE_PATH + "=?)";
        try {
            cr.delete(col, sel, new String[] { fileName, REL_PATH + "/", REL_PATH });
        } catch (Exception ignored) { /* 忽略非本应用历史记录删除限制 */ }

        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, REL_PATH);
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(col, cv);
        if (uri == null) throw new IllegalStateException("MediaStore.insert failed for " + fileName);
        try (OutputStream os = cr.openOutputStream(uri, "w")) {
            if (os == null) throw new IllegalStateException("openOutputStream null for " + fileName);
            os.write(data);
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(uri, done, null, null);
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
