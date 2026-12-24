package ha.chi.neo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Build;

import ha.chi.neo.ui.model.ImageTranscodePolicy;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.DigestOutputStream;
import java.security.MessageDigest;

/**
 * 统一位图解码与上传前 HEIF/HEIC（API 28+）、AVIF（API 31+）→ JPEG 转码辅助。
 * - 纯 JVM 可测部分委托给 ui/model/ImageTranscodePolicy（ISO BMFF ftyp 品牌嗅探、候选图片判定、扩展名改写、等比缩放）；
 * - Android 运行时部分将所有 API 28 ImageDecoder / ColorSpace / ByteBuffer 调用隔离在静态内部类 Api28，
 *   避免 API 26–27 ART verification soft-fail；解码一律使用 ALLOCATOR_SOFTWARE 并自动应用 EXIF/irot 旋转。
 */
public final class ImageTranscode {
    public static final int MAX_DECODE_DIM = 32768;
    public static final long MAX_DECODE_PIXELS = 120_000_000L;
    private static final long MAX_TRANSCODE_BYTES = 64L << 20;
    private static final int MAX_UPLOAD_DIM = 4096;
    private static final int AVATAR_DECODE_DIM = 25000;
    private static final long AVATAR_DECODE_PIXELS = 100_000_000L;
    private static final int JPEG_QUALITY = 90;
    private static final Object TRANSCODE_LOCK = new Object();

    public record PreparedUpload(File file, String displayName, String shaHex, long totalBytes) {}

    /** 超出防像素炸弹维度/像素上限时抛出，调用方不得再回退 BitmapFactory 二次硬解。 */
    public static final class OversizedImageException extends IllegalArgumentException {
        public OversizedImageException(String message) {
            super(message);
        }
    }

    private ImageTranscode() {}

    /** 纯 JVM 嗅探 ISO BMFF ftyp 头（major + compatible brands），返回 "heif" / "avif" 或 null。 */
    public static String sniffFtypFormat(byte[] head, int len) {
        return ImageTranscodePolicy.sniffFtypFormat(head, len);
    }

    /** 仅对图片扩展名、无扩展名、upload.bin 或 image/* MIME 的上传文件做头嗅探，避免误碰视频/文档。 */
    public static boolean isImageCandidate(String displayName, String mime) {
        return ImageTranscodePolicy.isImageCandidate(displayName, mime);
    }

    /** 将上传文件名扩展名替换为 .jpg（保留原有主名）。 */
    public static String replaceExtensionWithJpg(String displayName) {
        return ImageTranscodePolicy.replaceExtensionWithJpg(displayName);
    }

    /** 等比缩放到不超过 maxW × maxH（不放大原图）。 */
    public static int[] fitWithin(int srcW, int srcH, int maxW, int maxH) {
        return ImageTranscodePolicy.fitWithin(srcW, srcH, maxW, maxH);
    }

    /** 检查宽高是否超出防像素炸弹上限。 */
    public static boolean isDimensionsOversized(int w, int h) {
        return w <= 0 || h <= 0 || w > MAX_DECODE_DIM || h > MAX_DECODE_DIM
            || (long) w * (long) h > MAX_DECODE_PIXELS;
    }

    /** 通过 BitmapFactory inJustDecodeBounds 预检字节数组是否超过维度/像素上限。 */
    public static boolean isOversizedImage(byte[] data) {
        if (data == null || data.length == 0) return false;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        return o.outWidth > 0 && o.outHeight > 0 && isDimensionsOversized(o.outWidth, o.outHeight);
    }

    /** 通过 BitmapFactory inJustDecodeBounds 预检本地文件是否超过维度/像素上限。 */
    public static boolean isOversizedFile(File file) {
        if (file == null || !file.isFile()) return false;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), o);
        return o.outWidth > 0 && o.outHeight > 0 && isDimensionsOversized(o.outWidth, o.outHeight);
    }

    /** 上传前若内容实为 HEIF/HEIC（API 28+）或 AVIF（API 31+）且系统支持 ImageDecoder，转码为标准 sRGB JPEG。失败返回 null 回退原文件。 */
    public static PreparedUpload maybeTranscodeToJpeg(Context ctx, Uri uri, File part, String displayName, long totalBytes) {
        if (Build.VERSION.SDK_INT < 28 || part == null || !part.isFile()) return null;
        if (totalBytes <= 0 || totalBytes > MAX_TRANSCODE_BYTES) return null;
        String mime = null;
        if (ctx != null && uri != null) {
            try { mime = ctx.getContentResolver().getType(uri); }
            catch (Exception ignored) { /* ContentProvider 查询 MIME 失败时按文件名兜底 */ }
        }
        if (!isImageCandidate(displayName, mime)) return null;
        byte[] head = readHead(part, 256);
        if (sniffFtypFormat(head, head.length) == null) return null;

        File jpgPart = new File(part.getParentFile(), part.getName() + ".jpg.part");
        synchronized (TRANSCODE_LOCK) {
            Bitmap bmp = null;
            Bitmap toCompress = null;
            try {
                bmp = Api28.decodeFile(part, MAX_UPLOAD_DIM, MAX_UPLOAD_DIM, true);
                if (bmp == null) return null;
                if (bmp.hasAlpha() || bmp.getConfig() != Bitmap.Config.ARGB_8888) {
                    toCompress = Bitmap.createBitmap(bmp.getWidth(), bmp.getHeight(), Bitmap.Config.ARGB_8888);
                    Canvas cv = new Canvas(toCompress);
                    cv.drawColor(Color.WHITE);
                    cv.drawBitmap(bmp, 0f, 0f, null);
                    bmp.recycle();
                    bmp = null;
                } else {
                    toCompress = bmp;
                    bmp = null;
                }
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                boolean ok;
                try (OutputStream raw = new FileOutputStream(jpgPart);
                     DigestOutputStream dos = new DigestOutputStream(new BufferedOutputStream(raw, 32768), md)) {
                    ok = toCompress.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, dos);
                    dos.flush();
                }
                if (!ok || jpgPart.length() < 4) {
                    deleteQuiet(jpgPart);
                    return null;
                }
                byte[] magic = readHead(jpgPart, 3);
                if (magic.length < 3 || (magic[0] & 0xFF) != 0xFF || (magic[1] & 0xFF) != 0xD8 || (magic[2] & 0xFF) != 0xFF) {
                    deleteQuiet(jpgPart);
                    return null;
                }
                PreparedUpload res = new PreparedUpload(
                    jpgPart,
                    replaceExtensionWithJpg(displayName),
                    hexBytes(md.digest()),
                    jpgPart.length()
                );
                deleteQuiet(part);
                return res;
            } catch (Throwable ignored) {
                /* HEIF/AVIF 转码失败或内存不足时安全回退原文件上传，不阻断用户操作 */
                deleteQuiet(jpgPart);
                return null;
            } finally {
                if (toCompress != null && !toCompress.isRecycled()) toCompress.recycle();
                if (bmp != null && !bmp.isRecycled()) bmp.recycle();
            }
        }
    }

    /** API 28+ 内存字节解码（支持 HEIC/HEIF API 28+、AVIF API 31+ 并自动应用 EXIF/irot 旋转），超维度/OOM 直接抛出防止回退硬解。 */
    public static Bitmap decodeBytes(byte[] data, int reqW, int reqH, boolean lowRam) {
        if (Build.VERSION.SDK_INT < 28 || data == null || data.length == 0) return null;
        int limW = reqW > 0 ? reqW : MAX_UPLOAD_DIM;
        int limH = reqH > 0 ? reqH : MAX_UPLOAD_DIM;
        try {
            return Api28.decodeBytes(data, limW, limH, lowRam);
        } catch (OversizedImageException | OutOfMemoryError fatal) {
            throw fatal;
        } catch (Throwable t) {
            if (t.getCause() instanceof OversizedImageException oversized) throw oversized;
            /* 交由 BitmapFactory 路径兜底 */
            return null;
        }
    }

    /** API 28+ 本地文件解码（支持 HEIC/HEIF API 28+、AVIF API 31+ 及 EXIF/irot 旋转），超维度/OOM 直接抛出防止回退硬解。 */
    public static Bitmap decodeFile(File file, int targetPx) {
        if (Build.VERSION.SDK_INT < 28 || file == null || !file.isFile()) return null;
        int lim = targetPx > 0 ? targetPx : MAX_UPLOAD_DIM;
        try {
            return Api28.decodeFile(file, lim, lim, true);
        } catch (OversizedImageException | OutOfMemoryError fatal) {
            throw fatal;
        } catch (Throwable t) {
            if (t.getCause() instanceof OversizedImageException oversized) throw oversized;
            /* 交由 BitmapFactory 兜底 */
            return null;
        }
    }

    /** API 28+ Content Uri 头像解码（支持 HEIC/HEIF API 28+、AVIF API 31+ 自动旋转 + 防维度炸弹），超维度/OOM 直接抛出。 */
    public static Bitmap decodeUri(Context ctx, Uri uri, int maxDim) {
        if (Build.VERSION.SDK_INT < 28 || ctx == null || uri == null || maxDim <= 0) return null;
        try {
            return Api28.decodeUri(ctx, uri, maxDim, AVATAR_DECODE_DIM, AVATAR_DECODE_PIXELS);
        } catch (OversizedImageException | OutOfMemoryError fatal) {
            throw fatal;
        } catch (Throwable t) {
            if (t.getCause() instanceof OversizedImageException oversized) throw oversized;
            /* 交由 BitmapFactory + ExifInterface 兜底 */
            return null;
        }
    }

    static byte[] readHead(File f, int max) {
        byte[] buf = new byte[max];
        try (InputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < max) {
                int n = in.read(buf, off, max - off);
                if (n <= 0) break;
                off += n;
            }
            if (off == max) return buf;
            byte[] out = new byte[off];
            System.arraycopy(buf, 0, out, 0, off);
            return out;
        } catch (IOException ignored) {
            /* 读取文件头失败时按非目标格式处理 */
            return new byte[0];
        }
    }

    private static void deleteQuiet(File f) {
        if (f != null && f.exists() && !f.delete()) { /* 临时转码文件清理失败可忽略 */ }
    }

    private static String hexBytes(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    /** 隔离 API 28+ ImageDecoder / ColorSpace / ByteBuffer 调用，防止 API 26–27 上 ART verification soft-fail。 */
    private static final class Api28 {
        private Api28() {}

        static Bitmap decodeFile(File file, int maxW, int maxH, boolean forceSrgb) throws IOException {
            ImageDecoder.Source source = ImageDecoder.createSource(file);
            return decodeSource(source, maxW, maxH, false, forceSrgb, MAX_DECODE_DIM, MAX_DECODE_PIXELS);
        }

        static Bitmap decodeBytes(byte[] data, int maxW, int maxH, boolean lowRam) throws IOException {
            ImageDecoder.Source source = ImageDecoder.createSource(ByteBuffer.wrap(data));
            return decodeSource(source, maxW, maxH, lowRam, false, MAX_DECODE_DIM, MAX_DECODE_PIXELS);
        }

        static Bitmap decodeUri(Context ctx, Uri uri, int maxDim, int boundDim, long boundPixels) throws IOException {
            ImageDecoder.Source source = ImageDecoder.createSource(ctx.getContentResolver(), uri);
            return decodeSource(source, maxDim, maxDim, false, false, boundDim, boundPixels);
        }

        private static Bitmap decodeSource(
            ImageDecoder.Source source, int reqW, int reqH, boolean lowRam,
            boolean forceSrgb, int boundDim, long boundPixels
        ) throws IOException {
            return ImageDecoder.decodeBitmap(source, (decoder, info, src) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                if (lowRam) decoder.setMemorySizePolicy(ImageDecoder.MEMORY_POLICY_LOW_RAM);
                if (forceSrgb) decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                if (w <= 0 || h <= 0 || w > boundDim || h > boundDim || (long) w * (long) h > boundPixels) {
                    throw new OversizedImageException("image dimensions out of bounds");
                }
                int[] sz = fitWithin(w, h, reqW, reqH);
                if (sz[0] < w || sz[1] < h) decoder.setTargetSize(sz[0], sz[1]);
            });
        }
    }
}
