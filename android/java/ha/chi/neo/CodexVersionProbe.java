package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Codex 二进制版本解析、最低兼容校验（>= 0.177.4）与 16KB / App-Server 协议能力判定。
 */
public final class CodexVersionProbe {
    public static final SemVer MIN_SUPPORTED_VERSION = new SemVer(0, 177, 4, "");
    public static final long PAGE_SIZE_16K = 16_384L;

    private static final int ELF_CLASS_64 = 2;
    private static final int ELF_DATA_LSB = 1;
    private static final int PT_LOAD = 1;
    private static final int MAX_PHNUM = 512;

    // 线性无回溯 SemVer 匹配（支持 "codex-cli 0.178.0"、"rust-v0.177.4"、"0.178.0-beta.1+abc"）
    private static final Pattern SEMVER_RE = Pattern.compile(
        "(?:^|[\\s/vV-])(\\d{1,5})\\.(\\d{1,5})\\.(\\d{1,5})(?:-([0-9A-Za-z.-]{1,48}))?(?:\\+[0-9A-Za-z.-]{1,48})?(?=$|[\\s,);])"
    );

    private CodexVersionProbe() {}

    /** 不可变语义化版本号（支持标准 SemVer 2.0.0 比较：正式版高于同核心预发布版）。 */
    public record SemVer(int major, int minor, int patch, String prerelease) implements Comparable<SemVer> {
        public SemVer {
            major = Math.max(0, major);
            minor = Math.max(0, minor);
            patch = Math.max(0, patch);
            prerelease = prerelease == null ? "" : prerelease.trim();
        }

        public boolean isPrerelease() {
            return !prerelease.isEmpty();
        }

        public String formatted() {
            String core = major + "." + minor + "." + patch;
            return prerelease.isEmpty() ? core : core + "-" + prerelease;
        }

        @Override
        public int compareTo(SemVer other) {
            if (other == null) return 1;
            int cmp = Integer.compare(this.major, other.major);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(this.minor, other.minor);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(this.patch, other.patch);
            if (cmp != 0) return cmp;
            boolean aPre = this.isPrerelease();
            boolean bPre = other.isPrerelease();
            if (!aPre && !bPre) return 0;
            if (!aPre) return 1;
            if (!bPre) return -1;
            return comparePrerelease(this.prerelease, other.prerelease);
        }

        public boolean isAtLeast(SemVer minVersion) {
            return compareTo(minVersion) >= 0;
        }
    }

    /** 版本与协议/16KB 页大小能力判定报告。 */
    public record CapabilityReport(
        boolean parsed,
        SemVer version,
        boolean supported,
        boolean supportsAppServerV2,
        boolean supportsThreadRevert,
        boolean supportsGranularApproval,
        boolean pageSize16kSafe,
        String rawLine,
        String diagnostic
    ) {
        public boolean readyToRun() {
            return parsed && supported && pageSize16kSafe;
        }
    }

    /** 从 `codex --version` 输出中提取语义化版本；无法解析返回 null。 */
    public static SemVer parseVersionOutput(String output) {
        if (output == null || output.isEmpty()) return null;
        String[] lines = output.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            SemVer v = extractSemVer(trimmed);
            if (v != null) return v;
        }
        return null;
    }

    /** 校验版本是否满足最低兼容基线（>= 0.177.4）。 */
    public static boolean isVersionSupported(SemVer version) {
        return version != null && version.isAtLeast(MIN_SUPPORTED_VERSION);
    }

    /** 仅基于 `--version` 文本生成能力报告（默认假设目标 ELF 已满足 16KB 对齐）。 */
    public static CapabilityReport probeCapabilities(String versionOutput) {
        return probeCapabilities(versionOutput, true);
    }

    /** 结合 `--version` 文本与 ELF 16KB 对齐结果生成完整能力报告。 */
    public static CapabilityReport probeCapabilities(String versionOutput, boolean elf16kAligned) {
        String firstLine = firstNonBlankLine(versionOutput);
        SemVer ver = parseVersionOutput(versionOutput);
        if (ver == null) {
            return new CapabilityReport(
                false, null, false, false, false, false, elf16kAligned,
                firstLine, "unrecognized codex version output"
            );
        }
        boolean supported = isVersionSupported(ver);
        String diag;
        if (!supported) {
            diag = "version " + ver.formatted() + " is below minimum " + MIN_SUPPORTED_VERSION.formatted();
        } else if (!elf16kAligned) {
            diag = "binary PT_LOAD p_align is below 16KB";
        } else {
            diag = "ok";
        }
        return new CapabilityReport(
            true,
            ver,
            supported,
            supported,
            supported,
            supported,
            elf16kAligned,
            firstLine,
            diag
        );
    }

    /**
     * 纯 Java 检查 ELF64 (little-endian) 二进制全部 PT_LOAD 段是否满足 16KB 页对齐（p_align >= 16384）。
     * 用于 Android 15+ 16KB 页设备预检，避免运行期 SIGSEGV/装载失败。
     */
    public static boolean isElf16kAligned(File elfFile) {
        if (elfFile == null || !elfFile.isFile() || elfFile.length() < 64L) return false;
        try (RandomAccessFile raf = new RandomAccessFile(elfFile, "r")) {
            byte[] ehdr = new byte[64];
            if (raf.read(ehdr) != 64) return false;
            if (ehdr[0] != 0x7f || ehdr[1] != 'E' || ehdr[2] != 'L' || ehdr[3] != 'F') return false;
            if ((ehdr[4] & 0xff) != ELF_CLASS_64 || (ehdr[5] & 0xff) != ELF_DATA_LSB) return false;
            long ePhoff = readU64Le(ehdr, 32);
            int ePhentsize = readU16Le(ehdr, 54);
            int ePhnum = readU16Le(ehdr, 56);
            if (ePhoff < 64L || ePhentsize < 56 || ePhnum <= 0 || ePhnum > MAX_PHNUM) return false;
            long tableEnd = ePhoff + (long) ePhentsize * (long) ePhnum;
            if (tableEnd < ePhoff || tableEnd > raf.length()) return false;
            byte[] phdr = new byte[ePhentsize];
            int loadSegments = 0;
            for (int i = 0; i < ePhnum; i++) {
                raf.seek(ePhoff + (long) i * ePhentsize);
                if (raf.read(phdr) != ePhentsize) return false;
                int pType = readU32Le(phdr, 0);
                if (pType == PT_LOAD) {
                    loadSegments++;
                    long pOffset = readU64Le(phdr, 8);
                    long pVaddr = readU64Le(phdr, 16);
                    long pAlign = readU64Le(phdr, 48);
                    if (pAlign < PAGE_SIZE_16K || (pAlign & (pAlign - 1L)) != 0L) {
                        return false;
                    }
                    if ((pOffset & (PAGE_SIZE_16K - 1L)) != (pVaddr & (PAGE_SIZE_16K - 1L))) {
                        return false;
                    }
                }
            }
            return loadSegments > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static SemVer extractSemVer(String text) {
        Matcher m = SEMVER_RE.matcher(text);
        if (!m.find()) return null;
        try {
            int major = Integer.parseInt(m.group(1));
            int minor = Integer.parseInt(m.group(2));
            int patch = Integer.parseInt(m.group(3));
            String pre = m.group(4) == null ? "" : m.group(4);
            return new SemVer(major, minor, patch, pre);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int comparePrerelease(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        int len = Math.min(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            String sa = pa[i];
            String sb = pb[i];
            if (sa.equals(sb)) continue;
            boolean aNum = isAsciiDigits(sa);
            boolean bNum = isAsciiDigits(sb);
            if (aNum && bNum) {
                int c = compareNumericStrings(sa, sb);
                if (c != 0) return c;
            } else if (aNum) {
                return -1;
            } else if (bNum) {
                return 1;
            } else {
                int c = sa.toLowerCase(Locale.ROOT).compareTo(sb.toLowerCase(Locale.ROOT));
                if (c != 0) return c;
            }
        }
        return Integer.compare(pa.length, pb.length);
    }

    private static boolean isAsciiDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static int compareNumericStrings(String a, String b) {
        String na = stripLeadingZeros(a);
        String nb = stripLeadingZeros(b);
        if (na.length() != nb.length()) return Integer.compare(na.length(), nb.length());
        return na.compareTo(nb);
    }

    private static String stripLeadingZeros(String s) {
        int i = 0;
        while (i < s.length() - 1 && s.charAt(i) == '0') i++;
        return s.substring(i);
    }

    private static String firstNonBlankLine(String s) {
        if (s == null || s.isEmpty()) return "";
        for (String line : s.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.isEmpty()) return t;
        }
        return "";
    }

    private static int readU16Le(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static int readU32Le(byte[] b, int off) {
        return (b[off] & 0xff)
            | ((b[off + 1] & 0xff) << 8)
            | ((b[off + 2] & 0xff) << 16)
            | ((b[off + 3] & 0xff) << 24);
    }

    private static long readU64Le(byte[] b, int off) {
        long lo = readU32Le(b, off) & 0xffffffffL;
        long hi = readU32Le(b, off + 4) & 0xffffffffL;
        return lo | (hi << 32);
    }
}
