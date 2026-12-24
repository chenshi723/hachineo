package ha.chi.neo;

import ha.chi.neo.ui.model.MiniJson;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * S1 分代安装存储的底层原子 I/O、哈希、进程存活、租约与回收助手（保持 CodexGenerationStore <= 600 行）。
 */
final class CodexGenerationIo {
    private CodexGenerationIo() {}

    static CodexGenerationStore.GenerationLease acquireLease(File home, String generationId, long ownerPid) throws IOException {
        if (!CodexGenerationStore.isValidGenerationId(generationId)) {
            throw new IOException("invalid generationId for lease");
        }
        File dir = CodexGenerationStore.leasesDir(home);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdir leases failed");
        String leaseId = ownerPid + "-" + UUID.randomUUID().toString().substring(0, 8);
        String startTime = readProcStartTime(ownerPid);
        long now = System.currentTimeMillis();
        File lf = new File(dir, leaseId + ".lease.json");
        String json = "{\"leaseId\":" + jsonStr(leaseId)
            + ",\"token\":" + jsonStr(leaseId)
            + ",\"generationId\":" + jsonStr(generationId)
            + ",\"pid\":" + ownerPid
            + ",\"ownerPid\":" + ownerPid
            + ",\"ownerStartTime\":" + jsonStr(startTime)
            + ",\"owner\":\"java\""
            + ",\"acquiredAt\":" + now
            + ",\"createdAt\":" + now + "}\n";
        writeBytesSynced(lf, json.getBytes(StandardCharsets.UTF_8));
        return new CodexGenerationStore.GenerationLease(leaseId, generationId, ownerPid, startTime, lf);
    }

    static void releaseLease(CodexGenerationStore.GenerationLease lease) {
        if (lease != null && lease.leaseFile() != null && lease.leaseFile().exists()) {
            lease.leaseFile().delete();
        }
    }

    static Set<String> listActiveLeasedGenerations(File home) {
        Set<String> active = new HashSet<>();
        File dir = CodexGenerationStore.leasesDir(home);
        File[] files = dir.isDirectory() ? dir.listFiles() : null;
        if (files == null) return active;
        for (File f : files) {
            String nm = f.getName();
            if (!f.isFile() || (!nm.endsWith(".lease.json") && !nm.endsWith(".json"))) continue;
            Map<String, Object> m = readJsonObject(f);
            if (m == null) {
                f.delete();
                continue;
            }
            String genId = MiniJson.str(m, "generationId", "");
            long pid = MiniJson.numLong(m, "ownerPid", -1L);
            if (pid <= 0L) pid = MiniJson.numLong(m, "pid", -1L);
            String st = MiniJson.str(m, "ownerStartTime", "");
            if (st.isEmpty()) st = MiniJson.str(m, "procStartTime", "");
            if (CodexGenerationStore.isValidGenerationId(genId) && isPidAlive(pid, st)) {
                active.add(genId);
            } else {
                f.delete();
            }
        }
        return active;
    }

    static int gcUnretainedGenerations(File home) {
        if (home == null) return 0;
        Set<String> keep = new HashSet<>(listActiveLeasedGenerations(home));
        String cur = CodexGenerationStore.readCurrentGenerationId(home);
        if (cur != null) keep.add(cur);
        Map<String, Object> lh = readJsonObject(CodexGenerationStore.lastHealthyFile(home));
        if (lh != null) {
            for (String k : List.of("currentGenerationId", "previousGenerationId")) {
                String id = MiniJson.str(lh, k, "");
                if (CodexGenerationStore.isValidGenerationId(id)) keep.add(id);
            }
        }
        Map<String, Object> tx = readJsonObject(CodexGenerationStore.installTxFile(home));
        if (tx != null) {
            String ph = MiniJson.str(tx, "phase", "");
            if ("staging".equals(ph) || "committing".equals(ph)) {
                for (String k : List.of("oldId", "nextId")) {
                    String id = MiniJson.str(tx, k, "");
                    if (CodexGenerationStore.isValidGenerationId(id)) keep.add(id);
                }
            }
        }
        File[] dirs = CodexGenerationStore.versionsDir(home).listFiles();
        if (dirs == null) return 0;
        int removed = 0;
        for (File d : dirs) {
            if (!d.isDirectory() || keep.contains(d.getName())) continue;
            deleteTree(d);
            removed++;
        }
        return removed;
    }

    static void updateLastHealthy(File home, String curGenId, String oldGenId) throws IOException {
        Map<String, Object> prev = readJsonObject(CodexGenerationStore.lastHealthyFile(home));
        String prevGen = (oldGenId != null && CodexGenerationStore.isValidGenerationId(oldGenId) && !oldGenId.equals(curGenId))
            ? oldGenId
            : (prev != null ? MiniJson.str(prev, "currentGenerationId", "") : "");
        if (curGenId.equals(prevGen)) {
            prevGen = prev != null ? MiniJson.str(prev, "previousGenerationId", "") : "";
        }
        CodexGenerationStore.stateDir(home).mkdirs();
        String json = "{\"currentGenerationId\":" + jsonStr(curGenId)
            + ",\"previousGenerationId\":" + jsonStr(prevGen)
            + ",\"updatedAt\":" + System.currentTimeMillis() + "}\n";
        writeAtomicFile(CodexGenerationStore.lastHealthyFile(home), json.getBytes(StandardCharsets.UTF_8));
    }

    static void writeTxState(
        File home, String opId, String oldId, String nextId, String phase, String digest, String err
    ) throws IOException {
        CodexGenerationStore.stateDir(home).mkdirs();
        String json = "{\"operationId\":" + jsonStr(opId)
            + ",\"engine\":\"codex\",\"oldId\":" + jsonStr(oldId)
            + ",\"nextId\":" + jsonStr(nextId)
            + ",\"phase\":" + jsonStr(phase)
            + ",\"expectedDigest\":" + jsonStr(digest)
            + ",\"updatedAt\":" + System.currentTimeMillis()
            + ",\"lastError\":" + jsonStr(err) + "}\n";
        writeAtomicFile(CodexGenerationStore.installTxFile(home), json.getBytes(StandardCharsets.UTF_8));
    }

    static void writeVerifyEvidence(
        File home, String genId, String expected, String actual, String reason, long checkedAt
    ) {
        try {
            CodexGenerationStore.stateDir(home).mkdirs();
            String json = "{\"ok\":false,\"generationId\":" + jsonStr(genId)
                + ",\"expectedDigest\":" + jsonStr(expected)
                + ",\"actualDigest\":" + jsonStr(actual)
                + ",\"reason\":" + jsonStr(reason)
                + ",\"checkedAt\":" + checkedAt
                + ",\"verifierRev\":" + CodexGenerationStore.VERIFIER_REV + "}\n";
            writeAtomicFile(CodexGenerationStore.verifyEvidenceFile(home), json.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) { /* 失败证据写盘异常不影响本次失败返回 */ }
    }

    static void clearVerifyEvidence(File home) {
        File ev = CodexGenerationStore.verifyEvidenceFile(home);
        if (ev.exists()) ev.delete();
    }

    static boolean isMatchingFailureEvidence(Map<String, Object> ev, String genId, String expected) {
        if (ev == null || Boolean.TRUE.equals(ev.get("ok"))) return false;
        String evGen = MiniJson.str(ev, "generationId", "");
        String evExp = MiniJson.str(ev, "expectedDigest", "");
        if (!evGen.isEmpty() && !genId.isEmpty() && !evGen.equals(genId)) return false;
        return evExp.isEmpty() || expected.isEmpty() || evExp.equals(expected);
    }

    static Map<String, String> writeGenerationNotices(
        File noticesDir, Map<String, String> notices, String genId, Map<String, Object> manifestMap, CodexFirstRunHelper.RemoteManifest rm
    ) throws IOException {
        if (!noticesDir.isDirectory() && !noticesDir.mkdirs()) throw new IOException("mkdir notices failed");
        String ver = firstStr(manifestMap, "version");
        if (ver.isEmpty() && rm != null) ver = rm.version();
        String licCustom = notices != null ? notices.get("LICENSE") : null;
        String licMeta = firstStr(manifestMap, "license");
        String licText = (licCustom != null && !licCustom.isEmpty()) ? licCustom
            : (licMeta.isEmpty() ? "Apache-2.0\n" : licMeta + "\n");
        String modCustom = notices != null ? notices.get("MODIFICATIONS.txt") : null;
        String modText = (modCustom != null && !modCustom.isEmpty()) ? modCustom
            : ("generationId=" + genId + "\nversion=" + ver + "\n");
        TreeMap<String, String> digests = new TreeMap<>();
        byte[] licBytes = licText.getBytes(StandardCharsets.UTF_8);
        writeAtomicFile(new File(noticesDir, "LICENSE"), licBytes);
        digests.put("LICENSE", sha256Hex(licBytes));
        byte[] modBytes = modText.getBytes(StandardCharsets.UTF_8);
        writeAtomicFile(new File(noticesDir, "MODIFICATIONS.txt"), modBytes);
        digests.put("MODIFICATIONS.txt", sha256Hex(modBytes));
        if (notices != null) {
            for (Map.Entry<String, String> ne : notices.entrySet()) {
                String name = safeNoticeName(ne.getKey());
                if (name.isEmpty() || "LICENSE".equals(name) || "MODIFICATIONS.txt".equals(name) || ne.getValue() == null || ne.getValue().isEmpty()) {
                    continue;
                }
                byte[] b = ne.getValue().getBytes(StandardCharsets.UTF_8);
                writeAtomicFile(new File(noticesDir, name), b);
                digests.put(name, sha256Hex(b));
            }
        }
        return digests;
    }

    static String buildReceiptJson(
        String genId, String opId, CodexFirstRunHelper.RemoteManifest rm, Map<String, Object> manifestMap, String shaBin, int sizeBin
    ) {
        return buildReceiptJson(genId, opId, rm, manifestMap, shaBin, sizeBin, null);
    }

    static String buildReceiptJson(
        String genId, String opId, CodexFirstRunHelper.RemoteManifest rm, Map<String, Object> manifestMap, String shaBin, int sizeBin,
        Map<String, String> noticeDigests
    ) {
        String ver = MiniJson.str(manifestMap, "version", rm.version());
        String tag = MiniJson.str(manifestMap, "tag", "");
        if (tag.isEmpty()) tag = ver;
        StringBuilder sb = new StringBuilder(384);
        sb.append("{\"generationId\":").append(jsonStr(genId))
            .append(",\"operationId\":").append(jsonStr(opId))
            .append(",\"version\":").append(jsonStr(ver))
            .append(",\"tag\":").append(jsonStr(tag))
            .append(",\"codexVersion\":").append(jsonStr(rm.version()))
            .append(",\"sha256Bin\":").append(jsonStr(shaBin))
            .append(",\"sizeBin\":").append(sizeBin)
            .append(",\"builtAt\":").append(jsonStr(rm.builtAt()))
            .append(",\"committedAt\":").append(System.currentTimeMillis());
        if (noticeDigests != null && !noticeDigests.isEmpty()) {
            sb.append(",\"noticeDigests\":{");
            boolean first = true;
            for (Map.Entry<String, String> e : noticeDigests.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(jsonStr(e.getKey())).append(':').append(jsonStr(e.getValue()));
            }
            sb.append('}');
        }
        return sb.append("}\n").toString();
    }

    static String extractReceiptSha256(Map<String, Object> receipt) {
        if (receipt == null) return "";
        for (String k : List.of("sha256Bin", "sha256_bin", "binSha256", "raw_sha256")) {
            String s = CodexFirstRunHelper.normalizeSha256(MiniJson.str(receipt, k, ""));
            if (!s.isEmpty()) return s;
        }
        return "";
    }

    static String safeNoticeName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.contains("/") || s.contains("\\") || s.contains("..")) return "";
        return s;
    }

    static String firstStr(Map<String, Object> m, String... keys) {
        if (m == null) return "";
        for (String k : keys) {
            String v = MiniJson.str(m, k, "").trim();
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    static long firstPosLong(Map<String, Object> m, long defVal, String... keys) {
        if (m == null) return defVal;
        for (String k : keys) {
            long v = MiniJson.numLong(m, k, -1L);
            if (v > 0L) return v;
        }
        return defVal;
    }

    private static String normTagVer(String raw) {
        return raw == null ? "" : raw.trim().replaceFirst("(?i)^(?:codex-cli\\s+|rust-v|v)", "");
    }

    static void setUpdaterItemState(Updater.Item item, String state, String msg) {
        if (item == null) return;
        try {
            item.set(state, msg);
        } catch (RuntimeException e) {
            if (!"Stub!".equals(e.getMessage())) throw e;
            item.state = state;
            item.message = msg == null ? "" : msg;
        }
    }

    static void validateManifestPolicy(Map<String, Object> j) throws IOException {
        if (j == null) throw new IOException("ERR_MANIFEST_INVALID: manifest invalid JSON");
        Object svRaw = j.containsKey("schemaVersion") ? j.get("schemaVersion") : j.get("schema_version");
        if (svRaw != null && !(svRaw instanceof String s && s.trim().isEmpty())) {
            long sv = svRaw instanceof Number n ? n.longValue() : -1L;
            if (svRaw instanceof String s) {
                try { sv = Long.parseLong(s.trim()); } catch (NumberFormatException ignored) { sv = -1L; }
            }
            if (sv != 1L) throw new IOException("ERR_UNKNOWN_VERSION: unsupported manifest schemaVersion=" + svRaw);
        }
        for (String ak : List.of("asset", "assetName", "file", "zst_filename")) {
            String asset = MiniJson.str(j, ak, "").trim();
            if (!asset.isEmpty() && (asset.contains("..") || asset.contains("/") || asset.contains("\\")
                    || asset.startsWith(".") || asset.indexOf('\0') >= 0)) {
                throw new IOException("ERR_MANIFEST_INVALID: invalid manifest asset path");
            }
        }
    }

    static String verifyGenerationMeta(CodexGenerationStore.ResolvedGeneration rg, String expected) {
        Map<String, Object> rec = rg.receipt();
        if (rec == null) return "missing_install_seal";
        String recTag = firstStr(rec, "tag", "version");
        if (recTag.isEmpty()) return "invalid_seal";
        if (rg.manifestPath() != null) {
            if (Files.isSymbolicLink(rg.manifestPath().toPath())) return "missing_manifest";
            Map<String, Object> man = readJsonObject(rg.manifestPath());
            if (man == null) return "missing_manifest";
            String mSha = CodexFirstRunHelper.normalizeSha256(firstStr(man, "sha256Bin", "sha256_bin", "binSha256", "raw_sha256"));
            String mTag = firstStr(man, "tag", "version", "codex_version");
            if (!expected.equals(mSha) || mTag.isEmpty() || !normTagVer(mTag).equals(normTagVer(recTag))) {
                return "manifest_digest_mismatch";
            }
        }
        File notices = rg.noticesDir();
        if (notices == null || !notices.isDirectory() || Files.isSymbolicLink(notices.toPath())) return "missing_or_invalid_notices";
        Set<String> reqNotices = new LinkedHashSet<>(List.of("LICENSE", "MODIFICATIONS.txt"));
        Map<String, Object> digests = (rec.get("noticeDigests") instanceof Map<?, ?>) ? MiniJson.asObj(rec.get("noticeDigests")) : null;
        if (digests != null) {
            for (String k : digests.keySet()) {
                if (safeNoticeName(k).isEmpty() || !k.equals(safeNoticeName(k))) return "missing_or_invalid_notices";
                reqNotices.add(k);
            }
        }
        for (String name : reqNotices) {
            File nf = new File(notices, name);
            if (!nf.isFile() || Files.isSymbolicLink(nf.toPath()) || nf.length() <= 0L) return "missing_or_invalid_notices";
            if (digests != null) {
                String expDigest = CodexFirstRunHelper.normalizeSha256(MiniJson.str(digests, name, ""));
                if (!expDigest.isEmpty()) {
                    try {
                        if (!constantTimeEquals(sha256File(nf), expDigest)) return "notices_digest_mismatch";
                    } catch (IOException e) {
                        return "notices_digest_mismatch";
                    }
                }
            }
        }
        return "";
    }

    static void performUninstallFiles(File home, File filesDir) throws IOException {
        if (!CodexGenerationStore.stateDir(home).isDirectory() && !CodexGenerationStore.stateDir(home).mkdirs()) {
            throw new IOException("mkdir state dir failed");
        }
        File intent = CodexGenerationStore.uninstallIntentFile(home);
        writeBytesSynced(intent, ("{\"startedAt\":" + System.currentTimeMillis() + ",\"reason\":\"user_uninstall\"}\n").getBytes(StandardCharsets.UTF_8));
        if (!intent.isFile()) throw new IOException("uninstall intent write verification failed");
        if (filesDir != null) {
            File flag = CodexFirstRunHelper.codexOffFlag(filesDir);
            if (flag != null) {
                File p = flag.getParentFile();
                if (p != null && !p.isDirectory() && !p.mkdirs()) throw new IOException("mkdir files dir failed");
                writeBytesSynced(flag, ("{\"at\":" + System.currentTimeMillis() + "}\n").getBytes(StandardCharsets.UTF_8));
                if (!flag.isFile()) throw new IOException("uninstall flag write verification failed");
            }
        }
        CodexGenerationStore.currentPathFile(home).delete();
        CodexGenerationStore.legacyBinaryFile(home).delete();
        CodexGenerationStore.legacyStateFile(home).delete();
        CodexGenerationStore.lastHealthyFile(home).delete();
        CodexGenerationStore.verifyEvidenceFile(home).delete();
        gcUnretainedGenerations(home);
        intent.delete();
    }

    static String readUtf8(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    static long currentPid() {
        try {
            String name = new File("/proc/self").getCanonicalFile().getName();
            long pid = Long.parseLong(name);
            if (pid > 0L) return pid;
        } catch (Throwable ignored) { /* 非 /proc 平台回落 */ }
        try {
            int p = android.os.Process.myPid();
            if (p > 0) return p;
        } catch (Throwable ignored) { /* 宿主单元测试无 android.os.Process 真实实现时忽略 */ }
        return 0L;
    }

    static String[] parseProcStatTail(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        int rp = raw.lastIndexOf(')');
        if (rp < 0 || rp + 1 >= raw.length()) return null;
        String tail = raw.substring(rp + 1).trim();
        return tail.isEmpty() ? null : tail.split("\\s+");
    }

    static boolean isProcStatAlive(String raw, String expectedStartTime) {
        String[] fields = parseProcStatTail(raw);
        if (fields == null || fields.length == 0) return true;
        if ("Z".equals(fields[0]) || "X".equals(fields[0]) || "x".equals(fields[0])) return false;
        if (expectedStartTime != null && !expectedStartTime.isEmpty() && fields.length > 19) {
            if (!fields[19].isEmpty() && !fields[19].equals(expectedStartTime)) return false;
        }
        return true;
    }

    static String readProcStartTime(long pid) {
        if (pid <= 0L) return "";
        File stat = new File("/proc/" + pid + "/stat");
        if (!stat.isFile()) return "";
        try {
            String[] fields = parseProcStatTail(readUtf8(stat.toPath()));
            return fields != null && fields.length > 19 ? fields[19] : "";
        } catch (IOException e) {
            return "";
        }
    }

    static boolean isPidAlive(long pid, String expectedStartTime) {
        if (pid <= 0L || pid > Integer.MAX_VALUE) return false;
        File procDir = new File("/proc/" + pid);
        if (!procDir.isDirectory()) {
            try { android.system.Os.kill((int) pid, 0); return true; }
            catch (Throwable ignored) { /* 进程已退出、异 UID 或宿主 Stub */ }
            return false;
        }
        File stat = new File(procDir, "stat");
        if (stat.isFile()) {
            try {
                return isProcStatAlive(readUtf8(stat.toPath()), expectedStartTime);
            } catch (IOException e) {
                if (!procDir.isDirectory()) return false;
            }
        }
        return true;
    }

    static Map<String, Object> readJsonObject(File f) {
        if (f == null || !f.isFile() || Files.isSymbolicLink(f.toPath())) return null;
        try {
            return MiniJson.asObj(MiniJson.parse(readUtf8(f.toPath())));
        } catch (Exception e) {
            return null;
        }
    }

    static void writeAtomicFile(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File tmp = new File(parent, target.getName() + ".tmp." + Thread.currentThread().getId() + "." + System.nanoTime());
        try {
            writeBytesSynced(tmp, data);
            moveAtomic(tmp.toPath(), target.toPath());
            if (parent != null) fsyncDirBestEffort(parent.toPath());
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    static void writeBytesSynced(File f, byte[] data) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f); FileChannel ch = fos.getChannel()) {
            ByteBuffer buf = ByteBuffer.wrap(data);
            while (buf.hasRemaining()) ch.write(buf);
            ch.force(true);
        }
    }

    static void moveAtomic(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static void moveDir(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(src, dst);
        }
    }

    static void fsyncDirBestEffort(Path dir) {
        try (FileChannel dc = FileChannel.open(dir, StandardOpenOption.READ)) {
            dc.force(true);
        } catch (IOException ignored) { /* Android 部分文件系统不支持目录 fsync 时忽略 */ }
    }

    static String sha256Hex(byte[] data) {
        try {
            return hexLower(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static String sha256File(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            return hexLower(md.digest());
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("SHA-256 failed", e);
        }
    }

    static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) diff |= a.charAt(i) ^ b.charAt(i);
        return diff == 0;
    }

    static String jsonStr(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    static void deleteTree(File f) {
        if (f == null || (!f.exists() && !Files.isSymbolicLink(f.toPath()))) return;
        if (!Files.isSymbolicLink(f.toPath()) && f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    static void cleanOrphanStaging(File home) {
        File[] kids = CodexGenerationStore.stagingDir(home).listFiles();
        if (kids != null) {
            for (File k : kids) deleteTree(k);
        }
    }

    private static String hexLower(byte[] dig) {
        StringBuilder sb = new StringBuilder(dig.length * 2);
        for (byte b : dig) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    /** 从 install-codex.mjs 输出中提取真实错误原因（优先 "✗ "，其次 Error/ERR_ 错误头，避开 Node.js 版本尾行与栈帧）。 */
    static String extractInstallError(List<String> lines) {
        if (lines == null || lines.isEmpty()) return "";
        String errHead = "", fallback = "";
        for (int i = lines.size() - 1; i >= 0; i--) {
            String s = lines.get(i) == null ? "" : lines.get(i).trim();
            if (s.isEmpty()) continue;
            if (s.startsWith("✗")) {
                String clean = s.substring(1).trim();
                if (!clean.isEmpty()) return clipError(clean);
                continue;
            }
            if (errHead.isEmpty() && isErrorHeaderLine(s)) errHead = s;
            if (fallback.isEmpty() && !isInstallErrorNoise(s)) fallback = s;
        }
        String out = !errHead.isEmpty() ? errHead : fallback;
        return out.isEmpty() ? "" : clipError(out);
    }

    private static boolean isErrorHeaderLine(String s) {
        if (s.startsWith("Error:") || s.startsWith("Error [") || s.startsWith("ERR_")) return true;
        int colon = s.indexOf(':');
        if (colon <= 0 || colon > 48) return false;
        String head = s.substring(0, colon).trim();
        String name = head.indexOf(' ') > 0 ? head.substring(0, head.indexOf(' ')) : head;
        return name.endsWith("Error") || name.endsWith("Exception");
    }

    private static boolean isInstallErrorNoise(String s) {
        return s.startsWith("@progress ") || s.startsWith("✓") || s.endsWith("…")
            || s.startsWith("Node.js v") || s.startsWith("at ") || "{".equals(s) || "}".equals(s);
    }

    private static String clipError(String s) { return s.length() > 240 ? s.substring(0, 240) + "…" : s; }
}
