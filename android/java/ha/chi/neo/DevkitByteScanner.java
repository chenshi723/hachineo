package ha.chi.neo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 跨包工具包重定位的单遍字节扫描器与非 ELF 预过滤器（纯 Java 8，零 Android 依赖）：
 * 1) 基于最长公共前缀（如 "/data/" 或 "/data/data/"）的 Boyer-Moore-Horspool 单遍扫描，
 *    将原 13 遍×2 次读的逐字节扫盘压缩为单遍跳跃扫描；
 * 2) PairScanner 支持跨分块 startOffset 续扫，确保流式分块扫描与整缓冲单遍扫描逐字节等价；
 * 3) 保守非 ELF 预过滤表，跳过明确不可能为 ELF 的头文件/文档/压缩包等，减少 ~90% 无效 open()。
 */
final class DevkitByteScanner {
    private DevkitByteScanner() {}

    static final int ELF_CHUNK_BYTES = 2 << 20;
    static final int ELF_OVERLAP_BYTES = 64;
    static final NeedleScanner DATA_PREFIX_SCANNER = new NeedleScanner(
        Collections.singletonList("/data/".getBytes(StandardCharsets.US_ASCII)));

    private static final boolean[] PATH_BOUNDARY = new boolean[256];
    static {
        byte[] bs = { 0, '/', ':', ' ', '\t', '\n', '\r', '"', '\'', '`', ';', ',', ')', ']', '}', '>', '=' };
        for (byte b : bs) PATH_BOUNDARY[b & 0xff] = true;
    }

    /** 明确不可能为 ELF 的扩展名集合（排除 .go/.o/.a/.so/.syso/数字后缀与无扩展名，且永不跳过 bin/ 与 libexec/）。 */
    private static final Set<String> NON_ELF_EXTS = new HashSet<>(Arrays.asList(
        ".h", ".hpp", ".hxx", ".hh", ".inl", ".inc", ".tcc", ".ipp",
        ".c", ".cc", ".cpp", ".cxx", ".m", ".mm", ".s", ".rs", ".cr", ".nim", ".py", ".pyi", ".pyc", ".pyo",
        ".js", ".mjs", ".cjs", ".ts", ".mts", ".cts", ".jsx", ".tsx", ".rb", ".pl", ".pm", ".php", ".lua",
        ".scm", ".el", ".elc", ".vim", ".awk", ".sed", ".sh", ".bash", ".zsh", ".fish", ".java", ".kt", ".scala",
        ".swift", ".dart", ".hs", ".lhs", ".qlf", ".f", ".f90", ".for", ".ml", ".mli", ".erl", ".ex", ".exs",
        ".gz", ".bz2", ".xz", ".zst", ".lz4", ".zip", ".jar", ".jmod", ".whl", ".tar", ".tgz", ".deb", ".rpm",
        ".hi", ".p_hi", ".dyn_hi", ".p_dyn_hi", ".rlib", ".rmeta", ".d", ".class", ".bc", ".ll", ".mir", ".td", ".def",
        ".rst", ".md", ".markdown", ".txt", ".html", ".htm", ".xhtml", ".css", ".scss", ".less", ".xml", ".xsl", ".xslt",
        ".xsd", ".dtd", ".svg", ".json", ".jsonl", ".toml", ".yaml", ".yml", ".ini", ".cfg", ".conf", ".properties",
        ".csv", ".tsv", ".tex", ".texi", ".info", ".po", ".pot", ".mo", ".gmo", ".man", ".pod", ".rdoc", ".roff",
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".ico", ".tif", ".tiff", ".pdf", ".ps", ".eps",
        ".ttf", ".otf", ".woff", ".woff2", ".pfb", ".afm", ".enc", ".tfm", ".vf", ".pk", ".fd", ".sty", ".cls", ".bst", ".bib",
        ".cmake", ".pc", ".la", ".list", ".md5sums", ".m4", ".ac", ".am", ".in", ".mk", ".mak", ".map", ".lock",
        ".sum", ".mod", ".patch", ".diff", ".pem", ".crt", ".cer", ".key", ".der", ".log", ".sql", ".proto", ".wasm", ".wat"
    ));

    static boolean isPathBoundaryByte(int b) {
        return b < 0 || (b < 256 && PATH_BOUNDARY[b]);
    }

    static boolean isElfMagic(byte[] buf, int len) {
        return len >= 4 && buf[0] == 0x7f && buf[1] == 'E' && buf[2] == 'L' && buf[3] == 'F';
    }

    static boolean mayContainElf(String rel, String name) {
        if (name.endsWith(".syso")) return true;
        if (rel.startsWith("include/") || rel.startsWith("etc/") || rel.startsWith("var/") || rel.startsWith("tmp/")
            || rel.startsWith("share/man/") || rel.startsWith("share/doc/") || rel.startsWith("share/info/")
            || rel.startsWith("share/locale/") || rel.startsWith("share/terminfo/") || rel.startsWith("share/zoneinfo/")
            || rel.startsWith("glibc/include/") || rel.startsWith("glibc/etc/") || rel.startsWith("glibc/share/")
            || rel.startsWith("lib/go/src/")) {
            return false;
        }
        if (rel.startsWith("bin/") || rel.startsWith("glibc/bin/") || rel.startsWith("libexec/") || rel.contains("/bin/")) {
            return true;
        }
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            String ext = name.substring(dot).toLowerCase(Locale.ROOT);
            if (".go".equals(ext) && !rel.contains("guile")) return false;
            if (NON_ELF_EXTS.contains(ext)) return false;
        }
        return true;
    }

    static byte[] longestCommonPrefix(byte[][] items) {
        if (items == null || items.length == 0) return new byte[0];
        byte[] first = items[0];
        int len = first.length;
        for (int i = 1; i < items.length && len > 0; i++) {
            byte[] cur = items[i];
            int lim = Math.min(len, cur.length);
            int k = 0;
            while (k < lim && first[k] == cur[k]) k++;
            len = k;
        }
        return Arrays.copyOf(first, len);
    }

    static int computeSelfShift(byte[] anchor) {
        int len = anchor.length;
        for (int s = 1; s < len; s++) {
            boolean ok = true;
            for (int k = 0; k < len - s; k++) {
                if (anchor[s + k] != anchor[k]) { ok = false; break; }
            }
            if (ok) return s;
        }
        return len;
    }

    private static int[] buildHorspoolShift(byte[] pat) {
        int len = pat.length, last = len - 1;
        int[] sh = new int[256];
        Arrays.fill(sh, len);
        for (int k = 0; k < last; k++) sh[pat[k] & 0xff] = last - k;
        return sh;
    }

    /** 预编译的等长替换单遍扫描器：先按公共前缀 Horspool 跳跃，再对命中位置做精确规则与路径边界核对。 */
    static final class PairScanner {
        final byte[][] pats;
        final byte[][] repls;
        final int count;
        final int minPatLen;
        final int maxPatLen;
        final byte[] anchor;
        final int anchorLen;
        final int lastIdx;
        final int lastByte;
        final int[] shift;
        final int anchorMismatchShift;
        final int selfShift;

        PairScanner(List<byte[][]> pairs) {
            List<byte[]> ps = new ArrayList<>(pairs.size());
            List<byte[]> rs = new ArrayList<>(pairs.size());
            int minL = Integer.MAX_VALUE, maxL = 0;
            for (byte[][] pair : pairs) {
                if (pair == null || pair.length < 2 || pair[0] == null || pair[1] == null) continue;
                int pLen = pair[0].length;
                if (pLen == 0 || pLen != pair[1].length) continue;
                ps.add(pair[0]);
                rs.add(pair[1]);
                if (pLen < minL) minL = pLen;
                if (pLen > maxL) maxL = pLen;
            }
            this.count = ps.size();
            this.pats = ps.toArray(new byte[0][]);
            this.repls = rs.toArray(new byte[0][]);
            this.minPatLen = count == 0 ? 0 : minL;
            this.maxPatLen = maxL;
            this.anchor = longestCommonPrefix(this.pats);
            this.anchorLen = anchor.length;
            if (anchorLen >= 2) {
                this.lastIdx = anchorLen - 1;
                this.lastByte = anchor[lastIdx] & 0xff;
                this.shift = buildHorspoolShift(anchor);
                this.anchorMismatchShift = this.shift[this.lastByte];
                this.selfShift = computeSelfShift(anchor);
            } else {
                this.lastIdx = 0;
                this.lastByte = 0;
                this.shift = null;
                this.anchorMismatchShift = 1;
                this.selfShift = 1;
            }
        }

        int overlapBytes() {
            return Math.max(ELF_OVERLAP_BYTES, maxPatLen + 1);
        }

        static int unpackHits(long packed) { return (int) (packed >>> 32); }
        static int unpackLastEnd(long packed) { return (int) packed; }

        int patchRegion(byte[] buf, int scanLimit, int validLen, boolean isEof, boolean mutate) {
            return unpackHits(patchRegionPacked(buf, 0, scanLimit, validLen, isEof, mutate));
        }

        /** 返回打包结果：高 32 位为命中数 hits，低 32 位为末次命中结束下标 lastEnd（用于跨块续扫避免重扫已改写尾部）。 */
        long patchRegionPacked(byte[] buf, int startOffset, int scanLimit, int validLen, boolean isEof, boolean mutate) {
            int i = Math.max(0, startOffset);
            if (count == 0 || validLen < minPatLen || scanLimit <= i) return 0L;
            int maxStart = Math.min(scanLimit, validLen - minPatLen + 1);
            if (i >= maxStart) return 0L;
            if (anchorLen < 2) return patchRegionFallback(buf, i, maxStart, validLen, isEof, mutate);

            int hits = 0, lastEnd = 0;
            final int lIdx = lastIdx, lByte = lastByte, misShift = anchorMismatchShift, sShift = selfShift;
            final byte[] anc = anchor;
            final int[] sh = shift;
            while (i < maxStart) {
                int b = buf[i + lIdx] & 0xff;
                if (b != lByte) { i += sh[b]; continue; }
                boolean ancOk = true;
                for (int k = lIdx - 1; k >= 0; k--) {
                    if (buf[i + k] != anc[k]) { ancOk = false; break; }
                }
                if (!ancOk) { i += misShift; continue; }
                int matchedLen = matchAtAnchor(buf, i, validLen, isEof, mutate);
                if (matchedLen > 0) {
                    hits++;
                    lastEnd = i + matchedLen;
                    if (!mutate) return (((long) hits) << 32) | (lastEnd & 0xffffffffL);
                    i = lastEnd;
                } else {
                    i += sShift;
                }
            }
            return (((long) hits) << 32) | (lastEnd & 0xffffffffL);
        }

        private int matchAtAnchor(byte[] buf, int i, int validLen, boolean isEof, boolean mutate) {
            int avail = validLen - i;
            int nextB = i + anchorLen < validLen ? (buf[i + anchorLen] & 0xff) : -1;
            for (int p = 0; p < count; p++) {
                byte[] pat = pats[p];
                int pLen = pat.length;
                if (pLen > avail) continue;
                if (pLen > anchorLen && (pat[anchorLen] & 0xff) != nextB) continue;
                boolean ok = true;
                for (int j = anchorLen + 1; j < pLen; j++) {
                    if (buf[i + j] != pat[j]) { ok = false; break; }
                }
                if (!ok) continue;
                int afterIdx = i + pLen;
                if (afterIdx >= validLen && !isEof) continue;
                if (!isPathBoundaryByte(afterIdx < validLen ? (buf[afterIdx] & 0xff) : -1)) continue;
                if (mutate) System.arraycopy(repls[p], 0, buf, i, pLen);
                return pLen;
            }
            return 0;
        }

        private long patchRegionFallback(byte[] buf, int start, int maxStart, int validLen, boolean isEof, boolean mutate) {
            int hits = 0, lastEnd = 0;
            for (int i = start; i < maxStart; i++) {
                int avail = validLen - i;
                byte first = buf[i];
                for (int p = 0; p < count; p++) {
                    byte[] pat = pats[p];
                    int pLen = pat.length;
                    if (pLen > avail || pat[0] != first) continue;
                    boolean ok = true;
                    for (int j = 1; j < pLen; j++) {
                        if (buf[i + j] != pat[j]) { ok = false; break; }
                    }
                    if (!ok) continue;
                    int afterIdx = i + pLen;
                    if (afterIdx >= validLen && !isEof) continue;
                    if (!isPathBoundaryByte(afterIdx < validLen ? (buf[afterIdx] & 0xff) : -1)) continue;
                    if (mutate) System.arraycopy(repls[p], 0, buf, i, pLen);
                    hits++;
                    lastEnd = i + pLen;
                    if (!mutate) return (((long) hits) << 32) | (lastEnd & 0xffffffffL);
                    i = lastEnd - 1;
                    break;
                }
            }
            return (((long) hits) << 32) | (lastEnd & 0xffffffffL);
        }
    }

    /** 预编译的多模式存在性扫描器（文本 "/data/" 预筛与崩溃恢复 ownNeedles 扫描共用）。 */
    static final class NeedleScanner {
        final byte[][] needles;
        final int count;
        final int minLen;
        final int maxLen;
        final byte[] anchor;
        final int anchorLen;
        final int lastIdx;
        final int lastByte;
        final int[] shift;
        final int anchorMismatchShift;
        final int selfShift;
        final int[][] perNeedleShifts;

        NeedleScanner(List<byte[]> raw) {
            List<byte[]> list = new ArrayList<>(raw == null ? 0 : raw.size());
            int minL = Integer.MAX_VALUE, maxL = 0;
            if (raw != null) {
                for (byte[] p : raw) {
                    if (p == null || p.length == 0) continue;
                    list.add(p);
                    if (p.length < minL) minL = p.length;
                    if (p.length > maxL) maxL = p.length;
                }
            }
            this.count = list.size();
            this.needles = list.toArray(new byte[0][]);
            this.minLen = count == 0 ? 0 : minL;
            this.maxLen = maxL;
            this.anchor = longestCommonPrefix(this.needles);
            this.anchorLen = anchor.length;
            if (anchorLen >= 2) {
                this.lastIdx = anchorLen - 1;
                this.lastByte = anchor[lastIdx] & 0xff;
                this.shift = buildHorspoolShift(anchor);
                this.anchorMismatchShift = this.shift[this.lastByte];
                this.selfShift = computeSelfShift(anchor);
                this.perNeedleShifts = null;
            } else {
                this.lastIdx = 0;
                this.lastByte = 0;
                this.shift = null;
                this.anchorMismatchShift = 1;
                this.selfShift = 1;
                this.perNeedleShifts = new int[count][];
                for (int n = 0; n < count; n++) {
                    this.perNeedleShifts[n] = needles[n].length >= 2 ? buildHorspoolShift(needles[n]) : null;
                }
            }
        }

        boolean containsAny(byte[] buf, int len) {
            if (count == 0 || len < minLen) return false;
            if (anchorLen >= 2) {
                int maxStart = len - minLen + 1, i = 0;
                final int lIdx = lastIdx, lByte = lastByte, misShift = anchorMismatchShift, sShift = selfShift;
                final byte[] anc = anchor;
                final int[] sh = shift;
                while (i < maxStart) {
                    int b = buf[i + lIdx] & 0xff;
                    if (b != lByte) { i += sh[b]; continue; }
                    boolean ancOk = true;
                    for (int k = lIdx - 1; k >= 0; k--) {
                        if (buf[i + k] != anc[k]) { ancOk = false; break; }
                    }
                    if (!ancOk) { i += misShift; continue; }
                    if (anchorLen == minLen) return true;
                    int avail = len - i;
                    int nextB = i + anchorLen < len ? (buf[i + anchorLen] & 0xff) : -1;
                    for (int p = 0; p < count; p++) {
                        byte[] pat = needles[p];
                        int pLen = pat.length;
                        if (pLen > avail) continue;
                        if (pLen > anchorLen && (pat[anchorLen] & 0xff) != nextB) continue;
                        boolean ok = true;
                        for (int j = anchorLen + 1; j < pLen; j++) {
                            if (buf[i + j] != pat[j]) { ok = false; break; }
                        }
                        if (ok) return true;
                    }
                    i += sShift;
                }
                return false;
            }
            for (int p = 0; p < count; p++) {
                if (containsOne(buf, len, needles[p], perNeedleShifts[p])) return true;
            }
            return false;
        }

        private static boolean containsOne(byte[] buf, int len, byte[] pat, int[] sh) {
            int pLen = pat.length;
            if (pLen == 0 || len < pLen) return false;
            int maxStart = len - pLen + 1;
            if (sh == null) {
                byte b0 = pat[0];
                for (int i = 0; i < maxStart; i++) if (buf[i] == b0) return true;
                return false;
            }
            int lIdx = pLen - 1, lByte = pat[lIdx] & 0xff, misShift = sh[lByte], i = 0;
            while (i < maxStart) {
                int b = buf[i + lIdx] & 0xff;
                if (b != lByte) { i += sh[b]; continue; }
                boolean ok = true;
                for (int k = lIdx - 1; k >= 0; k--) {
                    if (buf[i + k] != pat[k]) { ok = false; break; }
                }
                if (ok) return true;
                i += misShift;
            }
            return false;
        }

        boolean fileContainsAnyFromOpen(InputStream in, byte[] buf, int prefilled) throws IOException {
            if (count == 0 || maxLen == 0) return false;
            int carry = prefilled;
            int keepTail = Math.max(0, maxLen - 1);
            while (true) {
                int valid = carry;
                boolean eof = false;
                while (valid < buf.length) {
                    int n = in.read(buf, valid, buf.length - valid);
                    if (n < 0) { eof = true; break; }
                    valid += n;
                }
                if (valid > 0 && containsAny(buf, valid)) return true;
                if (eof) return false;
                carry = Math.min(valid, keepTail);
                if (carry > 0) System.arraycopy(buf, valid - carry, buf, 0, carry);
            }
        }
    }
}
