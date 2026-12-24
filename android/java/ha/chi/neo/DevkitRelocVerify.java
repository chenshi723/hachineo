package ha.chi.neo;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MiniJson;

/**
 * 跨包重定位事务账本（.devkit-reloc-tx.json）、别名软链与 fullVerified 终验、
 * 以及保留原始来源基线摘要的 MANIFEST / MANIFEST.local 校验重算协作者。
 */
final class DevkitRelocVerify {
    private DevkitRelocVerify() {}

    static String readDevkitSha(File usrDir) {
        if (usrDir == null) return "";
        File ok = new File(usrDir, ".devkit-ok");
        if (!ok.isFile() || Files.isSymbolicLink(ok.toPath())) return "";
        try {
            Object parsed = MiniJson.parse(new String(Files.readAllBytes(ok.toPath()), StandardCharsets.UTF_8));
            if (parsed instanceof Map<?, ?>) {
                Object s = MiniJson.asObj(parsed).get("sha256");
                if (s instanceof String str) return str;
            }
        } catch (Exception ignored) { /* 早期纯文本 .devkit-ok 无 JSON 摘要时返回空串 */ }
        return "";
    }

    static Map<String, Object> readTransactionState(File usrDir) {
        if (usrDir == null) return null;
        File f = new File(usrDir, DevkitCrossPkgRelocator.TX_STATE_FILE);
        if (!f.isFile() || Files.isSymbolicLink(f.toPath())) return null;
        try {
            Object parsed = MiniJson.parse(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            return parsed instanceof Map<?, ?> ? MiniJson.asObj(parsed) : null;
        } catch (Exception ignored) { /* 事务状态损坏时按不可用处理 */ return null; }
    }

    static Map<String, String[]> loadProvenTxDigests(File usrDir) {
        Map<String, String[]> out = new HashMap<>();
        Map<String, Object> tx = readTransactionState(usrDir);
        if (tx == null || !(tx.get("entries") instanceof List<?> list)) return out;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            if (m.get("rel") instanceof String rel
                && m.get("beforeDigest") instanceof String before
                && m.get("afterDigest") instanceof String after
                && !rel.isEmpty() && !before.isEmpty() && !after.isEmpty()) {
                out.put(rel, new String[] { before, after });
            }
        }
        return out;
    }

    static void persistTransactionState(
        File usrDir, DevkitCrossPkgRelocator.RelocationPlan plan, String phase,
        DevkitCrossPkgRelocator.RelocateStats stats, DevkitCrossPkgRelocator.PhaseObserver observer
    ) throws IOException {
        persistTransactionState(usrDir, plan, phase, DevkitCrossPkgRelocator.ALGORITHM_REV,
            stats != null ? stats.entries : List.of(), stats, observer);
    }

    static void persistTransactionState(
        File usrDir, DevkitCrossPkgRelocator.RelocationPlan plan, String phase, int rev,
        List<Map<String, Object>> entries, DevkitCrossPkgRelocator.RelocateStats stats,
        DevkitCrossPkgRelocator.PhaseObserver observer
    ) throws IOException {
        if (observer != null) observer.onPhase(phase);
        if (usrDir == null || !usrDir.isDirectory()) return;
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("phase", phase);
        doc.put("algorithmRev", rev);
        doc.put("updatedAtMs", System.currentTimeMillis());
        if (plan != null) doc.put("plan", plan.toJsonMap());
        doc.put("entries", entries != null ? entries : List.of());
        doc.put("conflicts", stats != null ? stats.conflicts : List.of());
        doc.put("refusals", stats != null ? stats.refusals : List.of());
        byte[] out = (JsonWriter.stringify(doc) + "\n").getBytes(StandardCharsets.UTF_8);
        DevkitRelocIo.writeAtomicPreserveMode(new File(usrDir, DevkitCrossPkgRelocator.TX_STATE_FILE), out, 0, out.length);
    }

    static boolean verifyAndEnsureShortSymlinks(
        File dataDir, File usrDir, File homeDir, String appPkg, DevkitCrossPkgRelocator.RelocateStats stats
    ) throws IOException {
        if (dataDir == null || DevkitCrossPkgRelocator.isNativeOrEmpty(appPkg)) return true;
        String u = DevkitCrossPkgRelocator.shortUsrName(appPkg);
        String h = DevkitCrossPkgRelocator.shortHomeName(appPkg);
        boolean ok = true;
        if (u != null) ok &= verifyOneAliasSymlink(new File(dataDir, u), "files/usr", usrDir, u, stats);
        if (h != null) ok &= verifyOneAliasSymlink(new File(dataDir, h), "files/home", homeDir, h, stats);
        return ok;
    }

    private static boolean verifyOneAliasSymlink(
        File link, String expectedTarget, File canonicalDir, String aliasName, DevkitCrossPkgRelocator.RelocateStats stats
    ) throws IOException {
        Path lp = link.toPath();
        if (Files.exists(lp, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(lp)) {
            addIssue(stats != null ? stats.conflicts : null, aliasName, "alias_blocked", link.getPath(),
                "short alias path blocked by existing non-symlink entry");
            return false;
        }
        String oldTarget = null;
        boolean needUpdate = true;
        if (Files.isSymbolicLink(lp)) {
            try {
                oldTarget = Files.readSymbolicLink(lp).toString();
                if (expectedTarget.equals(oldTarget)) needUpdate = false;
            } catch (IOException ignored) { /* 无法读取旧软链时执行安全重建 */ }
        }
        if (needUpdate) {
            DevkitCrossPkgRelocator.replaceSymlinkSafe(link, expectedTarget);
            String verified = Files.readSymbolicLink(lp).toString();
            if (!expectedTarget.equals(verified)) {
                addIssue(stats != null ? stats.conflicts : null, aliasName, "symlink_verify_failed", link.getPath(),
                    "alias symlink readback mismatch: " + verified);
                return false;
            }
            if (stats != null && oldTarget != null) recordSymlinkEntry(stats, "../" + aliasName, oldTarget, expectedTarget);
        }
        if (canonicalDir != null && canonicalDir.isDirectory()) {
            try {
                if (!link.getCanonicalPath().equals(canonicalDir.getCanonicalPath())) {
                    addIssue(stats != null ? stats.conflicts : null, aliasName, "alias_unverified", link.getPath(),
                        "alias symlink does not resolve to canonical target");
                    return false;
                }
            } catch (IOException ignored) { /* 无法规范化别名软链时视为未验证 */ return false; }
        }
        return true;
    }

    static boolean verifyFullRelocationResult(
        File dataDir, File usrDir, File homeDir, String appPkg, DevkitCrossPkgRelocator.RelocateStats stats
    ) throws IOException {
        if (!verifyAndEnsureShortSymlinks(dataDir, usrDir, homeDir, appPkg, stats)) return false;
        MessageDigest sha = DevkitRelocIo.newSha256();
        byte[] buf = new byte[65536];
        for (Map.Entry<String, String> e : stats.modifiedHashes.entrySet()) {
            File f = new File(usrDir, e.getKey());
            if (!f.isFile() || Files.isSymbolicLink(f.toPath())) {
                addIssue(stats.conflicts, e.getKey(), "missing_after_reloc", null, "modified file missing during fullVerified");
                return false;
            }
            String actual = DevkitRelocIo.sha256File(f, buf, sha) + " " + f.length();
            if (!actual.equals(e.getValue())) {
                addIssue(stats.conflicts, e.getKey(), "digest_mismatch_after_reloc", null, "expected " + e.getValue() + " got " + actual);
                return false;
            }
        }
        for (Map<String, Object> entry : stats.entries) {
            if (!"symlink".equals(entry.get("entryType"))) continue;
            if (entry.get("rel") instanceof String rel && entry.get("newLinkTarget") instanceof String want && !rel.startsWith("../")) {
                Path lp = new File(usrDir, rel).toPath();
                if (!Files.isSymbolicLink(lp) || !want.equals(Files.readSymbolicLink(lp).toString())) {
                    addIssue(stats.conflicts, rel, "symlink_verify_failed", null, "symlink readback mismatch in fullVerified");
                    return false;
                }
            }
        }
        return !stats.hasConflictsOrRefusals();
    }

    static void addIssue(List<Map<String, Object>> list, String rel, String kind, String target, String msg) {
        if (list == null) return;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("rel", rel); item.put("kind", kind); item.put("message", msg);
        if (target != null) item.put("target", target);
        list.add(item);
    }

    static void recordFileEntry(DevkitCrossPkgRelocator.RelocateStats stats, String rel, String entryType, String before, String after) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("rel", rel); e.put("entryType", entryType);
        if (before != null) e.put("beforeDigest", before);
        if (after != null) e.put("afterDigest", after);
        stats.entries.add(e);
    }

    static void recordSymlinkEntry(DevkitCrossPkgRelocator.RelocateStats stats, String rel, String oldTarget, String newTarget) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("rel", rel); e.put("entryType", "symlink");
        e.put("oldLinkTarget", oldTarget); e.put("newLinkTarget", newTarget);
        stats.entries.add(e);
    }

    // ── MANIFEST / MANIFEST.local 保留原始来源基线摘要的重算与完整性校验 ──────

    static boolean rebaseAllManifests(
        File usrDir, File homeDir, String appPkg, Set<String> modified, Map<String, String> modifiedHashes,
        Map<String, String> beforeDigests, Map<String, String[]> txProvenDigests,
        boolean scanFallback, Runnable heartbeat, BooleanSupplier shouldCancel, List<Map<String, Object>> baselineConflictsOut
    ) throws IOException {
        return rebaseAllManifests(usrDir, homeDir, appPkg, modified, modifiedHashes, beforeDigests,
            txProvenDigests, scanFallback, null, heartbeat, shouldCancel, baselineConflictsOut);
    }

    static boolean rebaseAllManifests(
        File usrDir, File homeDir, String appPkg, Set<String> modified, Map<String, String> modifiedHashes,
        Map<String, String> beforeDigests, Map<String, String[]> txProvenDigests,
        boolean scanFallback, Predicate<String> fallbackFilter, Runnable heartbeat, BooleanSupplier shouldCancel,
        List<Map<String, Object>> baselineConflictsOut
    ) throws IOException {
        if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return false;
        DevkitByteScanner.NeedleScanner elfOwn = scanFallback ? new DevkitByteScanner.NeedleScanner(buildOwnNeedles(usrDir, homeDir, appPkg, true)) : null;
        DevkitByteScanner.NeedleScanner textOwn = scanFallback ? new DevkitByteScanner.NeedleScanner(buildOwnNeedles(usrDir, homeDir, appPkg, false)) : null;
        byte[] ioBuf = scanFallback ? new byte[DevkitByteScanner.ELF_CHUNK_BYTES + DevkitByteScanner.ELF_OVERLAP_BYTES] : new byte[65536];
        MessageDigest sha = DevkitRelocIo.newSha256();
        DevkitNestedMirrorRelocator.MirrorSpec mirrorSpec = DevkitNestedMirrorRelocator.buildMirrorSpec(usrDir, appPkg);
        for (File[] p : DevkitRelocIo.manifestPairs(usrDir)) {
            if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return false;
            File src = p[1].isFile() ? p[1] : p[0];
            if (!src.isFile()) continue;
            if (!rebaseOneManifest(usrDir, homeDir, appPkg, mirrorSpec, src, p[1], loadManifestMap(p[0], usrDir, mirrorSpec),
                    modified, modifiedHashes, beforeDigests, txProvenDigests, elfOwn, textOwn, fallbackFilter,
                    ioBuf, sha, heartbeat, shouldCancel, baselineConflictsOut)) {
                return false;
            }
        }
        return !DevkitCrossPkgRelocator.isCancelled(shouldCancel);
    }

    static Map<String, String> loadAllOriginalManifestDigests(File usrDir, DevkitNestedMirrorRelocator.MirrorSpec mirrorSpec) {
        Map<String, String> out = new HashMap<>();
        if (usrDir == null || !usrDir.isDirectory()) return out;
        for (File[] p : DevkitRelocIo.manifestPairs(usrDir)) {
            out.putAll(loadManifestMap(p[0], usrDir, mirrorSpec));
            loadManifestMap(p[1], usrDir, mirrorSpec).forEach(out::putIfAbsent);
        }
        return out;
    }

    private static Map<String, String> loadManifestMap(File mf, File usrDir, DevkitNestedMirrorRelocator.MirrorSpec mirrorSpec) {
        Map<String, String> map = new HashMap<>();
        if (mf == null || !mf.isFile() || Files.isSymbolicLink(mf.toPath())) return map;
        try {
            for (String line : Files.readAllLines(mf.toPath(), StandardCharsets.UTF_8)) {
                int sp1 = line.indexOf(' ');
                int sp2 = sp1 > 0 ? line.indexOf(' ', sp1 + 1) : -1;
                if (sp2 <= sp1) continue;
                String digestAndLen = line.substring(0, sp2);
                String rel = line.substring(sp2 + 1);
                map.put(rel, digestAndLen);
                if (mirrorSpec != null) {
                    String mapped = DevkitNestedMirrorRelocator.resolveExistingMirrorRel(usrDir, mirrorSpec, rel);
                    if (!mapped.equals(rel)) map.putIfAbsent(mapped, digestAndLen);
                    String canon = DevkitNestedMirrorRelocator.canonicalizeMirrorRel(rel, mirrorSpec);
                    if (!canon.equals(rel)) map.putIfAbsent(canon, digestAndLen);
                }
            }
        } catch (IOException ignored) { /* 无法读取清单时返回已收集条目 */ }
        return map;
    }

    private static boolean rebaseOneManifest(
        File usrDir, File homeDir, String appPkg, DevkitNestedMirrorRelocator.MirrorSpec mirrorSpec,
        File src, File dst, Map<String, String> origMap, Set<String> modified, Map<String, String> modifiedHashes,
        Map<String, String> beforeDigests, Map<String, String[]> txProvenDigests,
        DevkitByteScanner.NeedleScanner elfOwn, DevkitByteScanner.NeedleScanner textOwn, Predicate<String> fallbackFilter,
        byte[] ioBuf, MessageDigest sha, Runnable heartbeat, BooleanSupplier shouldCancel, List<Map<String, Object>> baselineConflictsOut
    ) throws IOException {
        List<String> lines = Files.readAllLines(src.toPath(), StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(lines.size() * 96);
        boolean changed = false;
        int checked = 0;
        for (String line : lines) {
            if ((checked & 63) == 0 && DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return false;
            int sp1 = line.indexOf(' ');
            int sp2 = sp1 > 0 ? line.indexOf(' ', sp1 + 1) : -1;
            if (sp2 > sp1) {
                String lineShaLen = line.substring(0, sp2);
                String rel = line.substring(sp2 + 1);
                String origShaLen = origMap != null ? origMap.getOrDefault(rel, lineShaLen) : lineShaLen;
                String mappedRel = DevkitNestedMirrorRelocator.resolveExistingMirrorRel(usrDir, mirrorSpec, rel);
                if (!mappedRel.equals(rel)) {
                    rel = mappedRel;
                    line = lineShaLen + " " + rel;
                    changed = true;
                }
                if (modified.contains(rel)) {
                    String before = beforeDigests != null ? beforeDigests.get(rel) : null;
                    boolean metaRel = DevkitNestedMirrorRelocator.isManifestOrFilesMeta(rel) || DevkitNestedMirrorRelocator.isDpkgListPath(rel);
                    if (before != null && !metaRel && !before.equals(lineShaLen) && !before.equals(origShaLen)) {
                        recordBaselineConflict(baselineConflictsOut, rel, origShaLen, before, "pre_reloc_source_digest_mismatch");
                    } else {
                        String cached = modifiedHashes.get(rel);
                        String updated = cached != null ? (cached + " " + rel) : null;
                        if (updated == null) {
                            File t = new File(usrDir, rel);
                            if (t.isFile() && !Files.isSymbolicLink(t.toPath())) {
                                updated = DevkitRelocIo.sha256File(t, ioBuf, sha) + " " + t.length() + " " + rel;
                            }
                        }
                        if (updated != null && !updated.equals(line)) { line = updated; changed = true; }
                    }
                } else if (elfOwn != null && (fallbackFilter == null || fallbackFilter.test(rel))) {
                    String updated = rebaseFallbackEntryVerified(
                        usrDir, homeDir, appPkg, rel, lineShaLen, origShaLen, txProvenDigests, elfOwn, textOwn, ioBuf, sha, baselineConflictsOut);
                    if (updated != null && !updated.equals(line)) { line = updated; changed = true; }
                    if (heartbeat != null && (checked & 255) == 0) heartbeat.run();
                }
            }
            checked++;
            sb.append(line).append('\n');
        }
        if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return false;
        if (changed) {
            byte[] out = sb.toString().getBytes(StandardCharsets.UTF_8);
            DevkitRelocIo.writeAtomicPreserveMode(dst, out, 0, out.length);
        }
        return true;
    }

    private static void recordBaselineConflict(List<Map<String, Object>> out, String rel, String expected, String actual, String reason) {
        if (out == null) return;
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("rel", rel); c.put("kind", "baseline_mismatch");
        c.put("expected", expected); c.put("actual", actual); c.put("message", reason);
        out.add(c);
    }

    private static String rebaseFallbackEntryVerified(
        File usrDir, File homeDir, String appPkg, String rel, String lineShaLen, String origShaLen,
        Map<String, String[]> txProvenDigests, DevkitByteScanner.NeedleScanner elfOwn, DevkitByteScanner.NeedleScanner textOwn,
        byte[] ioBuf, MessageDigest sha, List<Map<String, Object>> baselineConflictsOut
    ) throws IOException {
        String name = rel.substring(rel.lastIndexOf('/') + 1);
        boolean maybeElf = elfOwn.count > 0 && !DevkitCrossPkgRelocator.isElfSkipPath(rel) && DevkitByteScanner.mayContainElf(rel, name);
        boolean maybeText = textOwn != null && textOwn.count > 0 && DevkitCrossPkgRelocator.isRelocatableTextPath(rel);
        if (!maybeElf && !maybeText && !DevkitRelocArchive.looksLikeZip(name)) return null;
        File target = new File(usrDir, rel);
        BasicFileAttributes attrs;
        try { attrs = Files.readAttributes(target.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (IOException ignored) { /* 缺失或不可读条目跳过 */ return null; }
        if (!attrs.isRegularFile()) return null;
        long fileSize = attrs.size();

        String[] proven = txProvenDigests != null ? txProvenDigests.get(rel) : null;
        if (proven != null && proven.length >= 2 && (proven[0].equals(origShaLen) || proven[0].equals(lineShaLen))) {
            String curDigest = DevkitRelocIo.sha256File(target, ioBuf, sha) + " " + fileSize;
            if (curDigest.equals(proven[1])) return curDigest + " " + rel;
        }
        boolean wantElf = maybeElf && fileSize >= 4L;
        boolean wantText = maybeText && fileSize > 0L && fileSize <= DevkitCrossPkgRelocator.MAX_TEXT_RELOC_BYTES;
        if (!wantElf && !wantText) return null;

        byte[] readData = null;
        int readLen = 0;
        boolean isElf = false;
        try (InputStream in = new FileInputStream(target)) {
            int hdrLen = DevkitRelocIo.readFullyUpTo(in, ioBuf, 0, 4);
            if (DevkitByteScanner.isElfMagic(ioBuf, hdrLen)) {
                isElf = true;
                if (!wantElf) return null;
                if (fileSize <= ioBuf.length) {
                    readLen = hdrLen + DevkitRelocIo.readFullyUpTo(in, ioBuf, hdrLen, ioBuf.length - hdrLen);
                    readData = ioBuf;
                    if (!elfOwn.containsAny(ioBuf, readLen)) return null;
                } else if (!elfOwn.fileContainsAnyFromOpen(in, ioBuf, hdrLen)) {
                    return null;
                }
            } else {
                if (!wantText) return null;
                byte[] data = fileSize <= ioBuf.length ? ioBuf : new byte[(int) fileSize];
                if (data != ioBuf) System.arraycopy(ioBuf, 0, data, 0, hdrLen);
                readLen = hdrLen + DevkitRelocIo.readFullyUpTo(in, data, hdrLen, data.length - hdrLen);
                if (DevkitCrossPkgRelocator.isBinaryContent(data, readLen) || !textOwn.containsAny(data, readLen)) return null;
                readData = data;
            }
        }
        String actualShaLen = (readData != null ? DevkitRelocIo.sha256Hex(sha, readData, 0, readLen) : DevkitRelocIo.sha256File(target, ioBuf, sha)) + " " + fileSize;
        if (actualShaLen.equals(origShaLen) || actualShaLen.equals(lineShaLen)) return null;
        if (readData != null && verifyReversedMatchesOriginal(readData, readLen, isElf, usrDir, homeDir, appPkg, origShaLen, sha)) {
            return actualShaLen + " " + rel;
        }
        recordBaselineConflict(baselineConflictsOut, rel, origShaLen, actualShaLen, "unproven_relocated_file_cannot_rebase_baseline");
        return null;
    }

    private static boolean verifyReversedMatchesOriginal(
        byte[] data, int len, boolean isElf, File usrDir, File homeDir, String appPkg, String origShaLen, MessageDigest sha
    ) {
        if (origShaLen == null || origShaLen.isEmpty()) return false;
        if (isElf) {
            int sp = origShaLen.indexOf(' ');
            if (sp <= 0) return false;
            try { if (Long.parseLong(origShaLen.substring(sp + 1)) != len) return false; } catch (NumberFormatException e) { return false; }
            boolean sameLen = DevkitCrossPkgRelocator.utf8ByteLength(appPkg) == DevkitCrossPkgRelocator.SRC_PKG_LEN;
            String uTail = sameLen ? "files/usr" : DevkitCrossPkgRelocator.shortUsrName(appPkg);
            String hTail = sameLen ? "files/home" : DevkitCrossPkgRelocator.shortHomeName(appPkg);
            if (uTail == null || hTail == null) return false;
            for (String srcPkg : DevkitCrossPkgRelocator.FOREIGN_DEVKIT_PKGS) {
                if (srcPkg.equals(appPkg)) continue;
                List<byte[][]> rev = new ArrayList<>(4);
                DevkitRelocIo.addEqualPair(rev, "/data/data/" + appPkg + "/" + uTail, "/data/data/" + srcPkg + "/files/usr");
                DevkitRelocIo.addEqualPair(rev, "/data/user/0/" + appPkg + "/" + uTail, "/data/user/0/" + srcPkg + "/files/usr");
                DevkitRelocIo.addEqualPair(rev, "/data/data/" + appPkg + "/" + hTail, "/data/data/" + srcPkg + "/files/home");
                DevkitRelocIo.addEqualPair(rev, "/data/user/0/" + appPkg + "/" + hTail, "/data/user/0/" + srcPkg + "/files/home");
                if (rev.isEmpty()) continue;
                byte[] copy = Arrays.copyOf(data, len);
                new DevkitByteScanner.PairScanner(rev).patchRegion(copy, len, len, true, true);
                if ((DevkitRelocIo.sha256Hex(sha, copy, 0, len) + " " + len).equals(origShaLen)) return true;
            }
            return false;
        }
        String text = new String(data, 0, len, StandardCharsets.ISO_8859_1);
        String targetUsr = DevkitCrossPkgRelocator.stripTrailingSlashes(usrDir.getPath());
        String altUsr = DevkitCrossPkgRelocator.swapDataUser0Alias(targetUsr);
        File rh = homeDir != null ? homeDir : (usrDir.getParentFile() != null ? new File(usrDir.getParentFile(), "home") : null);
        String targetHome = rh != null ? DevkitCrossPkgRelocator.stripTrailingSlashes(rh.getPath()) : null;
        String altHome = DevkitCrossPkgRelocator.swapDataUser0Alias(targetHome);
        String[] roots = { "/data/data/", "/data/user/0/" };
        for (String srcPkg : DevkitCrossPkgRelocator.FOREIGN_DEVKIT_PKGS) {
            if (srcPkg.equals(appPkg)) continue;
            for (String uRoot : roots) {
                for (String hRoot : roots) {
                    String cand = text.replace(targetUsr, uRoot + srcPkg + "/files/usr");
                    if (altUsr != null) cand = cand.replace(altUsr, uRoot + srcPkg + "/files/usr");
                    if (targetHome != null) cand = cand.replace(targetHome, hRoot + srcPkg + "/files/home");
                    if (altHome != null) cand = cand.replace(altHome, hRoot + srcPkg + "/files/home");
                    byte[] cb = cand.getBytes(StandardCharsets.ISO_8859_1);
                    if ((DevkitRelocIo.sha256Hex(sha, cb, 0, cb.length) + " " + cb.length).equals(origShaLen)) return true;
                }
            }
        }
        return false;
    }

    private static List<byte[]> buildOwnNeedles(File usrDir, File homeDir, String appPkg, boolean elf) {
        List<byte[]> out = new ArrayList<>(4);
        if (elf) {
            boolean sameLen = DevkitCrossPkgRelocator.utf8ByteLength(appPkg) == DevkitCrossPkgRelocator.SRC_PKG_LEN;
            String u = sameLen ? "files/usr" : DevkitCrossPkgRelocator.shortUsrName(appPkg);
            String h = sameLen ? "files/home" : DevkitCrossPkgRelocator.shortHomeName(appPkg);
            if (u != null) out.add(("/" + appPkg + "/" + u).getBytes(StandardCharsets.UTF_8));
            if (h != null) out.add(("/" + appPkg + "/" + h).getBytes(StandardCharsets.UTF_8));
            String ge = u == null ? DevkitCrossPkgRelocator.glibcEtcEqualLenReplacement(appPkg) : null;
            if (ge != null) out.add(ge.getBytes(StandardCharsets.UTF_8));
            return out;
        }
        out.add(("/" + appPkg + "/files/usr").getBytes(StandardCharsets.ISO_8859_1));
        out.add(("/" + appPkg + "/files/home").getBytes(StandardCharsets.ISO_8859_1));
        out.add(DevkitCrossPkgRelocator.stripTrailingSlashes(usrDir.getPath()).getBytes(StandardCharsets.ISO_8859_1));
        File rh = homeDir != null ? homeDir : (usrDir.getParentFile() != null ? new File(usrDir.getParentFile(), "home") : null);
        if (rh != null) out.add(DevkitCrossPkgRelocator.stripTrailingSlashes(rh.getPath()).getBytes(StandardCharsets.ISO_8859_1));
        return out;
    }
}
