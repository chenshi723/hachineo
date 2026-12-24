package ha.chi.neo.ui.model;

import java.util.Locale;
import java.util.Set;

/**
 * 纯 JVM 图片上传转码策略（零 android.* / org.json.* 依赖，供 ImageTranscode 与 Tier-1 单测共用）：
 * - ISO BMFF ftyp 品牌嗅探（32 位 size + 64 位 largesize，防视频伪装与 mif1/msf1 提前短路）；
 * - 候选图片判定、安全扩展名改写与等比尺寸计算。
 */
public final class ImageTranscodePolicy {
    private static final Set<String> CANDIDATE_EXT = Set.of(
        "", "png", "jpg", "jpeg", "gif", "webp", "heic", "heif", "hif", "heics", "heifs", "avif", "bmp"
    );
    private static final Set<String> REPLACEABLE_EXT = Set.of(
        "png", "jpg", "jpeg", "jpe", "jfif", "gif", "webp", "heic", "heif",
        "hif", "heics", "heifs", "avif", "bmp", "ico", "tif", "tiff", "bin"
    );
    private static final Set<String> VIDEO_MAJORS = Set.of(
        "mp41", "mp42", "qt  ", "m4v ", "m4a ", "m4b ",
        "3gp4", "3gp5", "3gp6", "3gp7", "3g2a", "3g2b",
        "f4v ", "isom", "iso2", "iso5", "iso6", "dash", "avc1", "mp4v"
    );
    private static final Set<String> VIDEO_COMPAT_BRANDS = Set.of(
        "mp41", "mp42", "qt  ", "m4v "
    );
    private static final Set<String> AVIF_BRANDS = Set.of("avif", "avis");
    private static final Set<String> EXPLICIT_HEIF_BRANDS = Set.of(
        "heic", "heix", "heim", "heis", "hevm", "hevs"
    );

    private ImageTranscodePolicy() {}

    /** 纯 JVM 嗅探 ISO BMFF ftyp 头（支持 32 位 size 与 boxSize==1 64 位 largesize），返回 "heif" / "avif" 或 null。 */
    public static String sniffFtypFormat(byte[] head, int len) {
        if (head == null || len < 16) return null;
        int avail = Math.min(head.length, len);
        if (avail < 16 || head[4] != 'f' || head[5] != 't' || head[6] != 'y' || head[7] != 'p') return null;
        long boxSize = ((head[0] & 0xFFL) << 24) | ((head[1] & 0xFFL) << 16)
            | ((head[2] & 0xFFL) << 8) | (head[3] & 0xFFL);
        int majorOff;
        int compatOff;
        int end;
        if (boxSize == 1L) {
            if (avail < 24) return null;
            long largeSize = ((head[8] & 0xFFL) << 56) | ((head[9] & 0xFFL) << 48)
                | ((head[10] & 0xFFL) << 40) | ((head[11] & 0xFFL) << 32)
                | ((head[12] & 0xFFL) << 24) | ((head[13] & 0xFFL) << 16)
                | ((head[14] & 0xFFL) << 8) | (head[15] & 0xFFL);
            if (largeSize < 24L) return null;
            majorOff = 16;
            compatOff = 24;
            end = (int) Math.min((long) avail, largeSize);
        } else {
            if (boxSize == 0L || boxSize < 16L) return null;
            majorOff = 8;
            compatOff = 16;
            end = (int) Math.min((long) avail, boxSize);
        }
        if (majorOff + 4 > end) return null;
        String major = brand4(head, majorOff);
        if (VIDEO_MAJORS.contains(major)) return null;
        if (AVIF_BRANDS.contains(major)) return "avif";
        if (EXPLICIT_HEIF_BRANDS.contains(major)) return "heif";

        boolean isHeifContainerMajor = "mif1".equals(major) || "msf1".equals(major);
        boolean isMiafMajor = "miaf".equals(major);
        boolean hasAvif = false;
        boolean hasAvis = false;
        boolean hasExplicitHeif = false;
        boolean hasMifCompat = false;
        boolean hasPureVideoCompat = false;
        for (int off = compatOff; off + 4 <= end; off += 4) {
            String cb = brand4(head, off);
            if ("avif".equals(cb)) hasAvif = true;
            else if ("avis".equals(cb)) hasAvis = true;
            else if (EXPLICIT_HEIF_BRANDS.contains(cb)) hasExplicitHeif = true;
            else if ("mif1".equals(cb) || (isMiafMajor && "msf1".equals(cb))) hasMifCompat = true;
            if (VIDEO_COMPAT_BRANDS.contains(cb)) hasPureVideoCompat = true;
        }
        if (hasAvif) return "avif";
        if (hasPureVideoCompat && !hasExplicitHeif) return null;
        if (hasAvis) return "avif";
        if (hasExplicitHeif) return "heif";
        if (isHeifContainerMajor || hasMifCompat) return "heif";
        return null;
    }

    /** 仅对图片扩展名、无扩展名、upload.bin 或 image/* MIME 的上传文件做头嗅探，明确拒绝非图非通用 MIME。 */
    public static boolean isImageCandidate(String displayName, String mime) {
        String m = normalizeMime(mime);
        if (!m.isEmpty()) {
            if (m.startsWith("image/")) return true;
            if (!isGenericBinaryMime(m)) return false;
        }
        String base = baseName(displayName);
        if ("upload.bin".equalsIgnoreCase(base)) return true;
        return CANDIDATE_EXT.contains(extensionOf(base));
    }

    /** 将上传文件名扩展名替换为 .jpg（仅替换已知候选/图片扩展名，清理尾斜杠并保护日期/目录名）。 */
    public static String replaceExtensionWithJpg(String displayName) {
        String s = displayName == null ? "" : displayName.trim();
        while (!s.isEmpty() && (s.endsWith("/") || s.endsWith("\\"))) {
            s = s.substring(0, s.length() - 1).trim();
        }
        if (s.isEmpty()) return "image.jpg";
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        String base = slash >= 0 ? s.substring(slash + 1) : s;
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) return "image.jpg";
        int dot = s.lastIndexOf('.');
        if (dot == slash + 1) return "image.jpg";
        if (dot > slash + 1) {
            String ext = s.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (REPLACEABLE_EXT.contains(ext)) {
                return s.substring(0, dot) + ".jpg";
            }
        }
        return s + ".jpg";
    }

    /** 等比缩放到不超过 maxW × maxH（不放大原图）。 */
    public static int[] fitWithin(int srcW, int srcH, int maxW, int maxH) {
        if (srcW <= 0 || srcH <= 0) return new int[] { 1, 1 };
        int limW = maxW > 0 ? maxW : srcW;
        int limH = maxH > 0 ? maxH : srcH;
        if (srcW <= limW && srcH <= limH) return new int[] { srcW, srcH };
        float scale = Math.min((float) limW / srcW, (float) limH / srcH);
        return new int[] {
            Math.max(1, Math.round(srcW * scale)),
            Math.max(1, Math.round(srcH * scale))
        };
    }

    private static String normalizeMime(String mime) {
        if (mime == null) return "";
        String m = mime.trim().toLowerCase(Locale.ROOT);
        int semi = m.indexOf(';');
        return (semi >= 0 ? m.substring(0, semi) : m).trim();
    }

    private static boolean isGenericBinaryMime(String m) {
        return "application/octet-stream".equals(m)
            || "binary/octet-stream".equals(m)
            || "*/*".equals(m);
    }

    private static String baseName(String name) {
        if (name == null) return "";
        String s = name.trim();
        while (!s.isEmpty() && (s.endsWith("/") || s.endsWith("\\"))) {
            s = s.substring(0, s.length() - 1).trim();
        }
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        return slash >= 0 ? s.substring(slash + 1) : s;
    }

    private static String extensionOf(String base) {
        if (base == null || base.isEmpty()) return "";
        int dot = base.lastIndexOf('.');
        if (dot <= 0 || dot + 1 >= base.length()) return "";
        return base.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String brand4(byte[] b, int off) {
        char[] c = new char[4];
        for (int i = 0; i < 4; i++) {
            int v = b[off + i] & 0xFF;
            c[i] = (v >= 'A' && v <= 'Z') ? (char) (v + 32) : (char) v;
        }
        return new String(c);
    }
}
