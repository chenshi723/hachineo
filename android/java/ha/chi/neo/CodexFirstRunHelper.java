package ha.chi.neo;

import ha.chi.neo.ui.model.MiniJson;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Codnexture（APP_ENGINE="codex"）首装分流与更新协作者：
 * 跳过 Antigravity CLI (install-agy.sh)，检测并经 install-codex.mjs 从公开仓（支持 .gh-proxy 兜底）
 * 多路并发安装/更新 16KB Codex 二进制，并结合 CodexVersionProbe 执行 >= 0.177.4 与 16KB ELF PT_LOAD 校验。
 */
final class CodexFirstRunHelper {
    static final String CODEX_RELEASE_BASE =
        "https://github.com/chenshi723/codex-android-16k/releases/latest/download";
    static final String CODEX_MANIFEST_URL = CODEX_RELEASE_BASE + "/manifest.json";
    static final String CODEX_UNINSTALLED_FLAG = ".codex-uninstalled";
    private static final String LEGACY_UNINSTALLED_FLAG = ".agy-uninstalled";
    private static final int ELF_HEADER_PROBE_BYTES = 20;
    private static final int EM_AARCH64 = 183;
    static final byte[] CODEX_MANIFEST_PUBKEY = Base64.getDecoder().decode(Ed25519.INDEX_PUBKEY_B64);

    /** 远端 codex-android-16k manifest.json 摘要（含版本、二进制 sha256、构建时间与 tag）。 */
    record RemoteManifest(String version, String sha256Bin, String builtAt, String tag) {
        RemoteManifest(String version, String sha256Bin, String builtAt) { this(version, sha256Bin, builtAt, version); }
    }

    private CodexFirstRunHelper() {}

    static boolean isCodexEngine() {
        return isCodexEngine(AppConfig.APP_ENGINE);
    }

    static boolean isCodexEngine(String engine) {
        return "codex".equals(engine);
    }

    static void applyCodexEnv(File homeDir, Map<String, String> e) {
        if (homeDir == null || e == null) return;
        CodexGenerationStore.ResolvedGeneration rg = CodexGenerationStore.resolveGeneration(homeDir);
        if ("generation".equals(rg.source()) || rg.corruptPointer()) {
            e.remove("CCAPP_CODEX_BIN");
            e.remove("CCAPP_CODEX");
            return;
        }
        String p = codexBinary(homeDir).getPath();
        e.put("CCAPP_CODEX_BIN", p);
        e.put("CCAPP_CODEX", p);
    }

    /** 返回当前生效的 Codex 16KB 二进制路径（优先解析 current.path 指向代，无指针时兼容读旧布局）。 */
    static File codexBinary(File homeDir) {
        if (homeDir == null) return new File(".codnexture/bin/codex");
        CodexGenerationStore.ResolvedGeneration rg = CodexGenerationStore.resolveGeneration(homeDir);
        if (rg.corruptPointer()) return new File(CodexGenerationStore.codexRootDir(homeDir), ".corrupt-current-pointer");
        if ("generation".equals(rg.source()) && rg.binaryPath() != null) return rg.binaryPath();
        return CodexGenerationStore.legacyBinaryFile(homeDir);
    }

    static File codexInstallStateFile(File homeDir) {
        if (homeDir == null) return new File(".codnexture/codex-install.json");
        CodexGenerationStore.ResolvedGeneration rg = CodexGenerationStore.resolveGeneration(homeDir);
        if ("generation".equals(rg.source()) && rg.receiptPath() != null) return rg.receiptPath();
        return CodexGenerationStore.legacyStateFile(homeDir);
    }

    static File installScript(File appDir) {
        return new File(appDir, "scripts/install-codex.mjs");
    }

    static File codexOffFlag(File filesDir) {
        return filesDir == null ? null : new File(filesDir, CODEX_UNINSTALLED_FLAG);
    }

    /** 检查用户是否手动卸载了 Codex CLI（复用 Env.isCliOff 同时兼容 .codex-uninstalled 与 .agy-uninstalled）。 */
    static boolean isCodexUninstalled(Env env) {
        return env != null && env.files != null && Env.isCliOff(env.files, true);
    }

    /** 重装成功后同时清理新旧两类卸载标记，确保下次启动与更新检查恢复正常。 */
    static void clearUninstallFlags(Env env) {
        if (env == null) return;
        File claudeFlag = env.claudeOffFlag();
        if (claudeFlag != null) claudeFlag.delete();
        if (env.files != null) {
            new File(env.files, CODEX_UNINSTALLED_FLAG).delete();
            new File(env.files, LEGACY_UNINSTALLED_FLAG).delete();
        }
    }

    /** 按 files/.gh-proxy 开关构造候选下载列表（直连优先，开启代理时追加 gh-proxy.com 兜底）。 */
    static List<String> buildCandidates(File filesDir, String url) {
        List<String> cands = new ArrayList<>();
        if (url != null && !url.isEmpty()) cands.add(url);
        if (InstallDownload.ghProxyEnabled(filesDir)) {
            String proxy = InstallDownload.ghProxy(url);
            if (proxy != null && !proxy.isEmpty() && !cands.contains(proxy)) {
                cands.add(proxy);
            }
        }
        return cands;
    }

    static List<String> buildCandidates(Env env, String url) {
        return buildCandidates(env != null ? env.files : null, url);
    }

    /** 读取本机已安装的 Codex CLI 版本号（统一走 current.path 代收据，兼容旧布局）。 */
    static String installedCodexVersion(File homeDir) {
        if (homeDir == null) return "";
        CodexGenerationStore.ResolvedGeneration rg = CodexGenerationStore.resolveGeneration(homeDir);
        if (rg.corruptPointer() || rg.binaryPath() == null || !isElf64Aarch64File(rg.binaryPath())) return "";
        Map<String, Object> j = rg.receipt();
        if (j != null) {
            String v = normalizeCodexVersion(MiniJson.str(j, "codexVersion", ""));
            if (v.isEmpty()) v = normalizeCodexVersion(MiniJson.str(j, "version", ""));
            if (v.isEmpty()) v = normalizeCodexVersion(MiniJson.str(j, "tag", ""));
            if (!v.isEmpty()) return v;
        }
        return "installed";
    }

    static String normalizeCodexVersion(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (s.startsWith("codex-cli ")) s = s.substring("codex-cli ".length()).trim();
        if (s.startsWith("rust-v")) s = s.substring("rust-v".length()).trim();
        else if (s.startsWith("v") && s.length() > 1 && Character.isDigit(s.charAt(1))) s = s.substring(1).trim();
        return s;
    }

    /** 语义化版本比较：优先走 CodexVersionProbe.SemVer（支持 prerelease），异常格式退回 Updater.cmpVer。 */
    static int compareSemver(String a, String b) {
        String na = normalizeCodexVersion(a);
        String nb = normalizeCodexVersion(b);
        if (na.equals(nb)) return 0;
        CodexVersionProbe.SemVer va = CodexVersionProbe.parseVersionOutput(na);
        CodexVersionProbe.SemVer vb = CodexVersionProbe.parseVersionOutput(nb);
        if (va != null && vb != null) return va.compareTo(vb);
        return Updater.cmpVer(na, nb);
    }

    /** 仅当远端版本严格高于本地版本（或本地缺失/无版本元数据）时判定有更新；本地更新构建绝不催降级。 */
    static boolean isUpdateAvailable(String latest, String current) {
        String nl = normalizeCodexVersion(latest);
        if (nl.isEmpty()) return false;
        String nc = normalizeCodexVersion(current);
        if (nc.isEmpty() || "installed".equals(nc)) return true;
        return compareSemver(nl, nc) > 0;
    }

    static String normalizeSha256(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.length() != 64) return "";
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return "";
        }
        return s;
    }

    /** 读取本机当前代收据（或兼容旧布局）中的二进制 sha256 封签；缺失或损坏时返回空串。 */
    static String installedCodexSha256(File homeDir) {
        if (homeDir == null) return "";
        CodexGenerationStore.ResolvedGeneration rg = CodexGenerationStore.resolveGeneration(homeDir);
        Map<String, Object> j = rg.corruptPointer() ? null : rg.receipt();
        if (j == null) return "";
        String sha = normalizeSha256(MiniJson.str(j, "sha256Bin", ""));
        if (sha.isEmpty()) sha = normalizeSha256(MiniJson.str(j, "sha256_bin", ""));
        if (sha.isEmpty()) sha = normalizeSha256(MiniJson.str(j, "binSha256", ""));
        if (sha.isEmpty()) sha = normalizeSha256(MiniJson.str(j, "raw_sha256", ""));
        return sha;
    }

    /** 同版本号但远端构建的二进制 sha256 与本地安装封签不一致（如补丁重建）时判定可更新。 */
    static boolean isSameVersionRebuild(String latestVersion, String remoteSha256, String currentVersion, String localSha256) {
        String nl = normalizeCodexVersion(latestVersion);
        String nc = normalizeCodexVersion(currentVersion);
        if (nl.isEmpty() || nc.isEmpty() || "installed".equals(nc)) return false;
        if (compareSemver(nl, nc) != 0) return false;
        String rSha = normalizeSha256(remoteSha256);
        if (rSha.isEmpty()) return false;
        String lSha = normalizeSha256(localSha256);
        return lSha.isEmpty() || !rSha.equals(lSha);
    }

    /** 构造与 install-codex.mjs canonicalManifestPayload 一致的确定性签名原文（顶层键字典序，剔除 signature/sig）。 */
    static byte[] canonicalManifestPayload(Map<String, Object> manifest) {
        TreeMap<String, Object> ordered = new TreeMap<>();
        if (manifest != null) {
            for (Map.Entry<String, Object> e : manifest.entrySet()) {
                String k = e.getKey();
                if ("signature".equals(k) || "sig".equals(k)) continue;
                ordered.put(k, e.getValue());
            }
        }
        StringBuilder sb = new StringBuilder(256);
        writeCanonicalJson(sb, ordered);
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void writeCanonicalJson(StringBuilder sb, Object v) {
        if (v == null) { sb.append("null"); return; }
        if (v instanceof Boolean b) { sb.append(b.booleanValue() ? "true" : "false"); return; }
        if (v instanceof Long l) { sb.append(l.longValue()); return; }
        if (v instanceof Integer i) { sb.append(i.intValue()); return; }
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && Math.rint(d) == d && Math.abs(d) <= 9007199254740991.0) {
                sb.append((long) d);
            } else {
                sb.append(n);
            }
            return;
        }
        if (v instanceof String s) { writeJsonString(sb, s); return; }
        if (v instanceof List<?> list) {
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(',');
                writeCanonicalJson(sb, list.get(i));
            }
            sb.append(']');
            return;
        }
        if (v instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeJsonString(sb, String.valueOf(e.getKey()));
                sb.append(':');
                writeCanonicalJson(sb, e.getValue());
            }
            sb.append('}');
            return;
        }
        writeJsonString(sb, String.valueOf(v));
    }

    private static void writeJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }

    /** 解析并验证 Ed25519 签名的 codex-android-16k manifest.json，提取版本、二进制 sha256 与构建时间。 */
    static RemoteManifest parseManifest(byte[] raw) throws IOException {
        return parseManifest(raw, CODEX_MANIFEST_PUBKEY);
    }

    static RemoteManifest parseManifest(byte[] raw, byte[] pubKey32) throws IOException {
        if (raw == null || raw.length == 0) throw new IOException("manifest empty");
        try {
            Map<String, Object> j = MiniJson.asObj(MiniJson.parse(new String(raw, StandardCharsets.UTF_8)));
            if (j == null) throw new IOException("manifest invalid JSON");
            String sig = MiniJson.str(j, "signature", "").trim();
            if (sig.isEmpty()) sig = MiniJson.str(j, "sig", "").trim();
            if (sig.isEmpty()) throw new IOException("manifest missing Ed25519 signature");
            byte[] sigBytes;
            try {
                sigBytes = Base64.getDecoder().decode(sig);
            } catch (IllegalArgumentException badB64) {
                throw new IOException("manifest invalid Ed25519 signature encoding", badB64);
            }
            if (pubKey32 == null || pubKey32.length != 32 || sigBytes.length != 64
                    || !Ed25519.verify(pubKey32, canonicalManifestPayload(j), sigBytes)) {
                throw new IOException("manifest Ed25519 signature verification failed");
            }
            CodexGenerationIo.validateManifestPolicy(j);
            String v = normalizeCodexVersion(CodexGenerationIo.firstStr(j, "codex_version", "version", "tag"));
            if (v.isEmpty()) throw new IOException("manifest missing version");
            String sha = normalizeSha256(CodexGenerationIo.firstStr(j, "sha256Bin", "sha256_bin", "binSha256", "raw_sha256"));
            String builtAt = CodexGenerationIo.firstStr(j, "built_at", "builtAt");
            String rawTag = CodexGenerationIo.firstStr(j, "tag");
            return new RemoteManifest(v, sha, builtAt, rawTag.isEmpty() ? v : rawTag);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("manifest invalid JSON: " + e.getMessage(), e);
        }
    }

    /** 解析并验签 codex-android-16k manifest.json，提取规范化版本号。 */
    static String parseManifestVersion(byte[] raw) throws IOException {
        return parseManifest(raw).version();
    }

    static String parseManifestVersion(byte[] raw, byte[] pubKey32) throws IOException {
        return parseManifest(raw, pubKey32).version();
    }

    static String formatRebuildDetail(String builtAt) {
        String b = builtAt == null ? "" : builtAt.trim();
        return b.isEmpty() ? Tr.t("发现同版本修复构建") : Tr.f("发现同版本修复构建（{0}）", b);
    }

    /** 从公开仓 codex-android-16k 拉取最新 manifest.json 并解析版本与封签哈希（开启 .gh-proxy 时自动回落代理）。 */
    static RemoteManifest fetchLatestCodexManifest(File filesDir) throws IOException {
        List<String> cands = buildCandidates(filesDir, CODEX_MANIFEST_URL);
        IOException lastErr = null;
        for (String cand : cands) {
            try {
                byte[] raw = InstallDownload.httpGetSmall(cand, 15_000);
                return parseManifest(raw);
            } catch (IOException e) {
                lastErr = e;
            }
        }
        throw lastErr != null ? lastErr : new IOException("manifest fetch failed");
    }

    static RemoteManifest fetchLatestCodexManifest(Env env) throws IOException {
        return fetchLatestCodexManifest(env != null ? env.files : null);
    }

    /** 从公开仓 codex-android-16k 拉取最新 manifest.json 并提取版本号（开启 .gh-proxy 时自动回落代理）。 */
    static String fetchLatestCodexVersion(File filesDir) throws IOException {
        return fetchLatestCodexManifest(filesDir).version();
    }

    static String fetchLatestCodexVersion(Env env) throws IOException {
        return fetchLatestCodexVersion(env != null ? env.files : null);
    }

    static String fetchLatestCodexVersion() throws IOException {
        return fetchLatestCodexVersion((File) null);
    }

    /** 结合 CodexVersionProbe 检查已装 Codex 二进制的版本基线（>= 0.177.4）与 16KB ELF PT_LOAD 对齐。 */
    static CodexVersionProbe.CapabilityReport probeInstalledCodex(File homeDir) {
        if (homeDir == null) {
            return new CodexVersionProbe.CapabilityReport(false, null, false, false, false, false, false, "", "home dir missing");
        }
        File bin = codexBinary(homeDir);
        boolean elf64 = isElf64Aarch64File(bin);
        boolean aligned16k = elf64 && CodexVersionProbe.isElf16kAligned(bin);
        String cur = installedCodexVersion(homeDir);
        if (cur.isEmpty()) {
            return new CodexVersionProbe.CapabilityReport(false, null, false, false, false, false, false, "", "codex binary missing");
        }
        if ("installed".equals(cur)) {
            return new CodexVersionProbe.CapabilityReport(
                false, null, false, false, false, false, aligned16k, "",
                aligned16k ? "version metadata missing" : "binary PT_LOAD p_align is below 16KB"
            );
        }
        return CodexVersionProbe.probeCapabilities(cur, aligned16k);
    }

    /** 校验本机 Codex 二进制是否满足 AArch64 ELF64、16KB 对齐、可执行位及最低版本 >= 0.177.4；通过返回 null。 */
    static String validateInstalledCodex(File homeDir, boolean loaderMode) {
        if (homeDir == null) return "Codex home missing";
        File bin = codexBinary(homeDir);
        if (!isElf64Aarch64File(bin)) return "Codex CLI 二进制缺失或非 AArch64 ELF64";
        if (!loaderMode && !bin.canExecute()) return "Codex CLI 二进制缺少可执行权限";
        if (!CodexVersionProbe.isElf16kAligned(bin)) return "Codex CLI 未满足 16KB 页对齐（PT_LOAD p_align < 16384）";
        String cur = installedCodexVersion(homeDir);
        if (!cur.isEmpty() && !"installed".equals(cur)) {
            CodexVersionProbe.SemVer sv = CodexVersionProbe.parseVersionOutput(cur);
            if (sv != null && !CodexVersionProbe.isVersionSupported(sv)) {
                return Tr.f("Codex CLI 版本 {0} 低于最低要求 {1}", sv.formatted(), CodexVersionProbe.MIN_SUPPORTED_VERSION.formatted());
            }
        }
        return null;
    }

    /** 更新页检测 Codex CLI 最新版本与本地 16KB/版本合规状态，并写回 Updater.Item 与新鲜度合同。 */
    static void checkCodexUpdate(Env env, Updater.Item item) {
        checkCodexUpdate(env != null ? env.home : null, env != null ? env.files : null, env == null || env.loader, item, null);
    }

    static void checkCodexUpdate(File home, File filesDir, boolean loaderMode, Updater.Item item, RemoteManifest manifestOverride) {
        if (home != null && (CodexGenerationStore.uninstallIntentFile(home).isFile() || CodexGenerationStore.installTxFile(home).isFile())) {
            try { CodexGenerationStore.recoverTransaction(home, filesDir); } catch (IOException ignored) { /* 状态检查恢复失败交由后续校验暴露 */ }
        }
        String cur = installedCodexVersion(home);
        CodexGenerationStore.VerificationResult verRes = CodexGenerationStore.verifyInstallation(home, "full", false, loaderMode);
        boolean usable = !cur.isEmpty() && UpdateFreshness.isLocalUsable(verRes);
        long now = System.currentTimeMillis();
        item.current = cur;
        if (filesDir != null && Env.isCliOff(filesDir, true) && cur.isEmpty()) {
            item.latest = "";
            if (!"installing".equals(item.state)) item.set("missing", "");
            return;
        }
        try {
            RemoteManifest manifest = manifestOverride != null ? manifestOverride : fetchLatestCodexManifest(filesDir);
            String latest = manifest.version();
            item.latest = latest;
            CodexVersionProbe.CapabilityReport probe = probeInstalledCodex(home);
            String localSha = installedCodexSha256(home);
            CodexGenerationStore.ResolvedGeneration rg = home != null ? CodexGenerationStore.resolveGeneration(home) : null;
            String localTag = (rg != null && rg.receipt() != null) ? CodexGenerationIo.firstStr(rg.receipt(), "tag", "version") : cur;
            String latestTag = (manifest.tag() != null && !manifest.tag().isEmpty()) ? manifest.tag() : latest;
            item.freshness = UpdateFreshness.onRemoteVerified(cur, usable, localSha, localTag, latest, manifest.sha256Bin(), latestTag, now);
            if (!"installing".equals(item.state)) {
                if (cur.isEmpty()) CodexGenerationIo.setUpdaterItemState(item, "available", "");
                else if (!probe.pageSize16kSafe()) CodexGenerationIo.setUpdaterItemState(item, "available", Tr.t("当前 Codex CLI 未满足 16KB 页对齐，请更新重装"));
                else if (probe.parsed() && !probe.supported()) CodexGenerationIo.setUpdaterItemState(item, "available", Tr.f("当前 Codex CLI 版本低于最低要求 {0}，请更新", CodexVersionProbe.MIN_SUPPORTED_VERSION.formatted()));
                else if (isUpdateAvailable(latest, cur)) CodexGenerationIo.setUpdaterItemState(item, "available", "");
                else if (isSameVersionRebuild(latest, manifest.sha256Bin(), cur, localSha)) CodexGenerationIo.setUpdaterItemState(item, "available", formatRebuildDetail(manifest.builtAt()));
                else CodexGenerationIo.setUpdaterItemState(item, "uptodate", "");
            }
        } catch (Exception ex) {
            item.freshness = UpdateFreshness.onRemoteFailure(item.freshness, cur, usable, UpdateFreshness.classifyException(ex), ex.getMessage(), now);
            if (!"installing".equals(item.state)) {
                CodexGenerationIo.setUpdaterItemState(item, "error", usable ? item.freshness.statusText() : Tr.t("检查 Codex CLI 更新失败：") + ex.getMessage());
            }
        }
    }

    /** 从 install-codex.mjs 合并输出中提取真实错误原因（优先 "✗ "，其次 Error/ERR_ 错误头，避开 Node.js 版本尾行与栈帧）。 */
    static String extractInstallError(List<String> lines) {
        return CodexGenerationIo.extractInstallError(lines);
    }

    private static Installer capturingInstaller(Env env, Installer base, Installer.Progress ui, Updater.Item item, List<String> lines) {
        return new Installer(env, new Installer.Progress() {
            public void step(String m) {
                if (m != null) {
                    String s = m.trim();
                    if (!s.isEmpty()) {
                        if (lines.size() >= 64) lines.remove(0);
                        lines.add(s);
                    }
                }
                if (ui != null) ui.step(m);
                else if (base != null) base.step(m);
            }
            public void bytes(long d, long t) {
                if (item != null) { item.done = d; item.total = t; }
                if (ui != null) ui.bytes(d, t);
            }
        });
    }

    /** 更新页安装或重装 Codex CLI（走 scripts/install-codex.mjs --force，支持 .gh-proxy 回落并做 16KB 复核）。 */
    static boolean reinstallCodex(Env env, Installer ins, Updater.Item item) {
        item.set("installing", "");
        item.done = 0;
        item.total = 0;
        try {
            File script = installScript(env.app);
            if (!script.isFile()) throw new IOException("Missing scripts/install-codex.mjs");
            List<String> output = new ArrayList<>();
            Installer runner = capturingInstaller(env, ins, null, item, output);
            int rc = runInstallCandidates(env, runner, script, true, null);
            String cur = installedCodexVersion(env.home);
            item.current = cur;
            String err = validateInstalledCodex(env.home, env.loader);
            if (rc != 0 || cur.isEmpty() || err != null) {
                String detail = rc != 0 ? extractInstallError(output) : "";
                throw new IOException(err != null && rc == 0 ? err : (!detail.isEmpty() ? detail : Tr.f("Codex CLI 安装失败（rc={0}）", rc)));
            }
            clearUninstallFlags(env);
            item.set("uptodate", Tr.f("已更新到 {0}（下一轮对话起生效）", cur));
            return true;
        } catch (Exception e) {
            item.set("error", e.getMessage());
            return false;
        }
    }

    /** 卸载 Codex CLI 受管代与安装记录，并持久化卸载意图与标记（绝不触碰登录态、会话、凭据和设置）。 */
    static void uninstallCodex(Env env) throws IOException {
        if (env == null) return;
        CodexGenerationStore.uninstallManagedGenerations(env.home, env.files);
        CodexLocalImportHelper.cleanDlCache(env.home);
    }

    /** 严格校验目标路径为非空 ELF64 Little-Endian AArch64 二进制文件。 */
    static boolean isElf64Aarch64File(File f) {
        if (f == null || !f.isFile() || f.length() < 64L) return false;
        byte[] h = new byte[ELF_HEADER_PROBE_BYTES];
        try (FileInputStream in = new FileInputStream(f)) {
            int got = 0;
            while (got < h.length) {
                int n = in.read(h, got, h.length - got);
                if (n <= 0) return false;
                got += n;
            }
        } catch (IOException ignored) {
            /* 读取失败按未就绪处理 */
            return false;
        }
        return h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F'
            && h[4] == 2 && h[5] == 1
            && ((h[18] & 0xff) | ((h[19] & 0xff) << 8)) == EM_AARCH64;
    }

    static boolean isCodexReady(Env env) {
        if (env == null || env.home == null) return false;
        return validateInstalledCodex(env.home, env.loader) == null;
    }

    /**
     * 确保 Codex CLI 已就绪；用户已手动卸载或本机已合规就绪时跳过并返回 false，执行了下载安装则返回 true。
     */
    static boolean ensureCodexInstalled(Env env, Installer ins, Installer.Progress ui) throws IOException {
        if (env != null && env.home != null && (CodexGenerationStore.uninstallIntentFile(env.home).isFile() || CodexGenerationStore.installTxFile(env.home).isFile())) {
            CodexGenerationStore.recoverTransaction(env.home, env.files);
        }
        if (isCodexUninstalled(env)) return false;
        if (isCodexReady(env)) return false;
        File script = installScript(env.app);
        if (!script.isFile()) {
            throw new IOException("Missing scripts/install-codex.mjs");
        }
        if (ui != null) ui.step(Tr.t("从公开仓下载 16KB Codex CLI…"));
        List<String> output = new ArrayList<>();
        Installer runner = capturingInstaller(env, ins, ui, null, output);
        int rc = runInstallCandidates(env, runner, script, false, ui);
        String err = validateInstalledCodex(env.home, env.loader);
        if (rc != 0 || err != null) {
            String detail = rc != 0 ? extractInstallError(output) : "";
            throw new IOException(err != null && rc == 0 ? err : (!detail.isEmpty() ? detail : Tr.f("Codex CLI 安装失败（rc={0}）", rc)));
        }
        return true;
    }

    private static int runInstallCandidates(Env env, Installer ins, File script, boolean force, Installer.Progress ui) throws IOException {
        List<String> bases = buildCandidates(env, CODEX_RELEASE_BASE);
        try (CodexInstallCoordinator.LockLease lock = CodexInstallCoordinator.acquireFileLock(
            env.home, "codex-install-" + System.currentTimeMillis(), "install"
        )) {
            if (lock == null) throw new IOException("ERR_INSTALL_LOCK_BUSY: install lock held by another operation");
            int rc = -1;
            for (int i = 0; i < bases.size(); i++) {
                String base = bases.get(i);
                if (i > 0 && ui != null) {
                    ui.step(Tr.t("直连失败，尝试通过 gh-proxy 代理下载 Codex CLI…"));
                }
                List<String> argv = new ArrayList<>();
                argv.add(env.bin("node").getPath());
                argv.add(script.getPath());
                if (force) argv.add("--force");
                argv.add("--release-base");
                argv.add(base);
                argv.add("--coordinator-pid");
                argv.add(String.valueOf(lock.holderPid()));
                argv.add("--coordinator-token");
                argv.add(lock.token());
                rc = ins.run(argv.toArray(new String[0]));
                if (rc == 0 && validateInstalledCodex(env.home, env.loader) == null) {
                    return 0;
                }
            }
            return rc;
        }
    }
}
