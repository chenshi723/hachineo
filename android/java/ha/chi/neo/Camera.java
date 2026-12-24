package ha.chi.neo;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * ＋ 面板「拍照」：交给系统相机拍，照片写进 cache/camera（经 Share 的 camera 根授权写入），回来后缩小再交给页面。
 *
 * 不声明 CAMERA 权限 —— 清单里一旦声明了又没授权，ACTION_IMAGE_CAPTURE 会直接抛 SecurityException。
 * 手机原图常有 4–12 MB：长边缩到 2048、按 EXIF 转正、存 JPEG 85，发给模型够看清字，也不会超接口的图片上限。
 */
final class Camera {
    static final int MAX = 2048;

    static File dir(Context c) { return new File(new Env(c).files, "cache/camera"); }

    private static final java.util.concurrent.atomic.AtomicInteger SEQ = new java.util.concurrent.atomic.AtomicInteger();

    /** 新建一个空文件给相机写；顺手清掉一天前没用上的 */
    static File newFile(Context c) throws Exception {
        return newFileInDir(dir(c));
    }

    /** 在指定目录原子创建不重名的拍照临时文件（毫秒 + 递增序号 + createNewFile） */
    static File newFileInDir(File d) throws Exception {
        d.mkdirs();
        File[] old = d.listFiles();
        if (old != null) for (File f : old) if (System.currentTimeMillis() - f.lastModified() > 86_400_000L) f.delete();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
        for (int tries = 0; tries < 100; tries++) {
            int seq = SEQ.getAndIncrement() & 0xffff;
            File f = new File(d, "IMG_" + ts + "_" + seq + ".jpg");
            if (f.createNewFile()) return f;
        }
        throw new java.io.IOException("cannot create unique camera file");
    }

    static Intent intent(Context c, File f) throws Exception {
        Uri u = Share.uriFor(c, f);
        Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, u)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(ClipData.newRawUri(f.getName(), u));
        return i;
    }

    /** 缩小、转正、重存。读不出图（相机没写、写坏了）返回 false */
    static boolean shrink(File f) {
        if (f == null || !f.isFile() || f.length() == 0) return false;
        byte[] head = ImageTranscode.readHead(f, 256);
        boolean isHeifOrAvif = ImageTranscode.sniffFtypFormat(head, head.length) != null;
        if (Build.VERSION.SDK_INT >= 28) {
            if (!isHeifOrAvif) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getPath(), o);
                if (o.outWidth > 0 && o.outHeight > 0) {
                    if (ImageTranscode.isDimensionsOversized(o.outWidth, o.outHeight)) return false;
                    int ori = readExifOrientation(f);
                    if (Math.max(o.outWidth, o.outHeight) <= MAX && isUprightOrientation(ori)) return true;
                }
            }
            Bitmap decoded;
            try {
                decoded = ImageTranscode.decodeFile(f, MAX);
            } catch (ImageTranscode.OversizedImageException | OutOfMemoryError fatal) {
                return false;
            }
            if (decoded != null) return writeJpegAtomic(decoded, f);
            if (isHeifOrAvif) return false;
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        if (o.outWidth <= 0 || o.outHeight <= 0 || ImageTranscode.isDimensionsOversized(o.outWidth, o.outHeight)) return false;
        int ori = readExifOrientation(f);
        int longSide = Math.max(o.outWidth, o.outHeight);
        if (!isHeifOrAvif && longSide <= MAX && isUprightOrientation(ori)) return true; // 本来就不大、方向也对且非 HEIF/AVIF：原样用
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = 1;
        while (longSide / (d.inSampleSize * 2) >= MAX) d.inSampleSize *= 2;   // 先按 2 的幂粗缩，省内存
        Bitmap b = BitmapFactory.decodeFile(f.getPath(), d);
        if (b == null) return false;
        float s = Math.min(1f, (float) MAX / Math.max(b.getWidth(), b.getHeight()));
        Matrix m = new Matrix();
        m.postScale(s, s);
        applyExifOrientation(m, ori);
        Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
        if (r != b) b.recycle();
        return writeJpegAtomic(r, f);
    }

    private static int readExifOrientation(File f) {
        try {
            return new ExifInterface(f.getPath()).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Exception ignored) {
            /* 无 EXIF 信息或读取失败时按默认正向处理 */
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private static boolean isUprightOrientation(int ori) {
        return ori == ExifInterface.ORIENTATION_NORMAL || ori == ExifInterface.ORIENTATION_UNDEFINED;
    }

    private static void applyExifOrientation(Matrix m, int ori) {
        switch (ori) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.postScale(-1f, 1f); break;
            case ExifInterface.ORIENTATION_ROTATE_180: m.postRotate(180f); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.postScale(1f, -1f); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: m.postRotate(90f); m.postScale(-1f, 1f); break;
            case ExifInterface.ORIENTATION_ROTATE_90: m.postRotate(90f); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: m.postRotate(270f); m.postScale(-1f, 1f); break;
            case ExifInterface.ORIENTATION_ROTATE_270: m.postRotate(270f); break;
            default: break;
        }
    }

    private static boolean writeJpegAtomic(Bitmap src, File f) {
        Bitmap toWrite = src;
        boolean recycleToWrite = false;
        File tmp = new File(f.getParentFile(), "." + f.getName() + ".tmp");
        try {
            if (src.hasAlpha() || src.getConfig() != Bitmap.Config.ARGB_8888) {
                Bitmap flat = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
                Canvas cv = new Canvas(flat);
                cv.drawColor(Color.WHITE);
                cv.drawBitmap(src, 0f, 0f, null);
                toWrite = flat;
                recycleToWrite = true;
            }
            boolean ok;
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                ok = toWrite.compress(Bitmap.CompressFormat.JPEG, 85, out);
                out.flush();
                try { out.getFD().sync(); } catch (Exception ignored) { /* 底层不支持 fsync 时忽略 */ }
            }
            if (!ok) {
                tmp.delete();
                return false;
            }
            if (!tmp.renameTo(f)) {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
            return true;
        } catch (Exception e) {
            tmp.delete();
            return false;
        } finally {
            if (recycleToWrite && toWrite != null && !toWrite.isRecycled()) toWrite.recycle();
            if (src != null && !src.isRecycled()) src.recycle();
        }
    }
}
