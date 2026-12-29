package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;

/**
 * Codex / Codnexture 分享拦截、日志脱敏扩展与诊断包协作者（M-20 / C2-13 / C5-09）。
 * 从 Share.java 拆分以保持主类行数在上限内，同时支持宿主单测同时覆盖 AGY 与 Codex 双路径。
 */
final class ShareCodexHelper {
    private static final int MAX_CODEX_LOG_FILES = 8;
    private static final int MAX_CODEX_LOG_BYTES = 256 * 1024;

    private static final String[] AGY_PROBE_HOSTS = {
        "github.com", "objects.githubusercontent.com", "antigravity.google", "registry.npmjs.org"
    };
    private static final String[] CODEX_PROBE_HOSTS = {
        "api.openai.com", "chatgpt.com", "github.com"
    };

    // Authorization / Proxy-Authorization: Basic <token>（大小写不敏感）
    private static final Pattern BASIC_AUTH = Pattern.compile(
        "(?i)\\b((?:Proxy-)?Authorization\\s*:\\s*Basic\\s+)[A-Za-z0-9+/=._\\-]{4,}");
    // 含账号口令的 URL（兼容用户名或密码中带 @ 的情形，保留 scheme 与 host）
    private static final Pattern URL_CREDS = Pattern.compile(
        "(?i)(\\b[a-z][a-z0-9+.\\-]*://)[^/\\s?#'\"<>]+@");
    // 裸 JWT（header.payload.signature，不以 Base64URL 字符紧邻前后，兼容尾部 -/_）
    private static final Pattern RAW_JWT = Pattern.compile(
        "(?<![A-Za-z0-9_\\-])eyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}(?![A-Za-z0-9_\\-])");

    private ShareCodexHelper() {}

    /**
     * 判断路径/文件名是否属于 Codex 敏感凭据或分片目录：
     * - 任意位置的 auth.json / auth.json.*、api-providers*.json、codex-install.json
     * - .codnexture/shards/** 及 codnexture-shards / hachineo-codex-shards 下的所有文件
     * - .codex/ 下的 auth.json* / .credentials.json / config.toml / api-providers*.json
     */
    static boolean isCodexSecret(File file) {
        if (file == null) return false;
        return isCodexSecret(file.getName(), file.getPath());
    }

    static boolean isCodexSecret(String nmLower, String pathLower) {
        String nm = nmLower == null ? "" : nmLower.toLowerCase(Locale.ROOT);
        String p = pathLower == null ? "" : pathLower.replace('\\', '/').toLowerCase(Locale.ROOT);
        if ("auth.json".equals(nm) || nm.startsWith("auth.json.")) return true;
        if ("codex-install.json".equals(nm)) return true;
        if (nm.startsWith("api-providers") && nm.endsWith(".json")) return true;
        if (p.contains("/.codnexture/state/") || p.endsWith("/.codnexture/state")
            || p.startsWith(".codnexture/state/") || ".codnexture/state".equals(p)) return true;
        if (p.contains("/.codnexture/staging/") || p.endsWith("/.codnexture/staging")
            || p.startsWith(".codnexture/staging/") || ".codnexture/staging".equals(p)) return true;
        if (p.contains("/.codnexture/dl-cache/") || p.endsWith("/.codnexture/dl-cache")
            || p.startsWith(".codnexture/dl-cache/") || ".codnexture/dl-cache".equals(p)) return true;
        if (p.endsWith("/.codnexture/current.path") || ".codnexture/current.path".equals(p)) return true;
        if (p.contains("/.codnexture/versions/") && "receipt.json".equals(nm)) return true;
        if (p.contains("/.codnexture/shards/") || p.endsWith("/.codnexture/shards")
            || p.startsWith(".codnexture/shards/") || ".codnexture/shards".equals(p)) return true;
        if (p.contains("codnexture-shards/") || p.contains("hachineo-codex-shards/")
            || "codnexture-shards".equals(nm) || "hachineo-codex-shards".equals(nm)) return true;
        if (p.endsWith("/.codex/config.toml") || ".codex/config.toml".equals(p)
            || p.endsWith("/.codex/.credentials.json") || ".codex/.credentials.json".equals(p)) return true;
        return p.matches(".*/\\.codex/(auth\\.json(\\..*)?|\\.credentials\\.json|config\\.toml|api-providers.*\\.json)");
    }

    /** 追加脱敏：Basic 认证头、URL 账号口令与裸 JWT。 */
    static String scrubExtra(String s) {
        if (s == null || s.isEmpty()) return s;
        s = BASIC_AUTH.matcher(s).replaceAll("$1«已抹去»");
        s = URL_CREDS.matcher(s).replaceAll("$1«已抹去»@");
        s = RAW_JWT.matcher(s).replaceAll("«已抹去»");
        return s;
    }

    static String logZipPrefix(boolean codex) {
        return (codex ? "codnexture" : "hachineo") + "-logs-";
    }

    static String logZipPrefix() {
        return EngineMeta.currentSlug() + "-logs-";
    }

    static boolean isOldLogZipName(String name) {
        return name != null && (name.startsWith("hachineo-logs-") || name.startsWith("codnexture-logs-"));
    }

    static String readmeHeader(String appLabel) {
        String label = (appLabel == null || appLabel.trim().isEmpty()) ? EngineMeta.currentAppLabel() : appLabel.trim();
        return Tr.f("{0} 诊断包\n\n", label);
    }

    static String readyStatusLine(boolean devkitReady, boolean codex, boolean codexReady, boolean claudeReady, String codexVersion) {
        if (codex) {
            String ver = codexVersion == null ? "" : codexVersion.trim();
            return "开发工具包就绪 " + devkitReady + "  codexReady=" + codexReady
                + (ver.isEmpty() ? "" : "  codexVersion=" + ver) + "\n";
        }
        return "开发工具包就绪 " + devkitReady + "  claude 就绪 " + claudeReady + "\n";
    }

    static String[] probeHosts(boolean codex) {
        return codex ? CODEX_PROBE_HOSTS.clone() : AGY_PROBE_HOSTS.clone();
    }

    /** 将 ~/.codex/log/* 中近期常规日志文件尾部脱敏写入诊断 zip（跳过软链与敏感凭据）。 */
    static int collectCodexLogs(File home, ZipOutputStream z, JSONObject parts) {
        if (home == null || z == null) return 0;
        File logDir = new File(home, ".codex/log");
        if (!logDir.isDirectory() || Files.isSymbolicLink(logDir.toPath())) return 0;
        File[] raw = logDir.listFiles();
        if (raw == null || raw.length == 0) return 0;
        List<File> files = new ArrayList<>();
        for (File f : raw) {
            if (f == null || !f.isFile() || Files.isSymbolicLink(f.toPath())) continue;
            if (Share.secret(f)) continue;
            files.add(f);
        }
        files.sort(Comparator.comparingLong(File::lastModified).reversed());
        int added = 0;
        Set<String> usedNames = new HashSet<>();
        for (File f : files) {
            if (added >= MAX_CODEX_LOG_FILES) break;
            String base = Share.sanitizeShareName(f.getName());
            String entry = "codex-log/" + base;
            int idx = 1;
            while (!usedNames.add(entry)) {
                entry = "codex-log/" + idx + "-" + base;
                idx++;
            }
            try {
                int written = Share.put(z, entry, Share.scrub(Share.tail(f, MAX_CODEX_LOG_BYTES)));
                if (parts != null) parts.put(entry, written);
                added++;
            } catch (Exception ignored) {
                /* 单份 Codex 日志不可读时不中断整个诊断包导出 */
            }
        }
        return added;
    }
}
