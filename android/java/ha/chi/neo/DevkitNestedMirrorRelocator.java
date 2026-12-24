package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MiniJson;
import org.json.JSONArray;
import org.json.JSONObject;

/** 跨包嵌套镜像目录路径规范化、事务冲突安全搬移与元数据原地自愈协作者。 */
public final class DevkitNestedMirrorRelocator {
    private DevkitNestedMirrorRelocator() {}

    static final class MirrorSpec {
        final String appPkg, targetUsr, targetDataDir, targetMirrorUsr, targetMirrorData;
        final Set<String> mirrorPkgs, foreignPkgs;

        MirrorSpec(
            String appPkg, String targetUsr, String targetDataDir, String targetMirrorUsr,
            String targetMirrorData, Set<String> mirrorPkgs, Set<String> foreignPkgs
        ) {
            this.appPkg = appPkg; this.targetUsr = targetUsr; this.targetDataDir = targetDataDir;
            this.targetMirrorUsr = targetMirrorUsr; this.targetMirrorData = targetMirrorData;
            this.mirrorPkgs = mirrorPkgs; this.foreignPkgs = foreignPkgs;
        }
    }

    @FunctionalInterface
    interface VerifyRunner {
        JSONObject run(boolean[] sawMirrorMissing) throws Exception;
    }

    static final long HEAL_LOCK_STALE_MS = 120_000L;
    private static final String[] KNOWN_MIRROR_ROOTS = { "lib/racket/compiled", "share/gdb/auto-load" };
    private static final Pattern ANDROID_USR_TAIL_RE = Pattern.compile("(?:^|/)(data/(?:data|user/\\d+|user_de/\\d+)/([^/]+)/files/usr)$");
    private static final Pattern NESTED_MIRROR_SEG_RE = Pattern.compile("(^|/)data/(?:data|user/\\d+|user_de/\\d+)/([^/]+)(/files/(?:usr|home)|/files)?(?=/|$)");
    private static final Pattern MIRROR_ROOT_EXTRACT_RE = Pattern.compile("^(.*?)(?:^|/)data/(?:data|user/\\d+|user_de/\\d+)/([^/]+)(?:/|$)");
    private static final Pattern MIRROR_CONTAINER_RE = Pattern.compile("^(?:(.*)/)?data/(?:data|user(?:/\\d+)?|user_de(?:/\\d+)?)$");
    private static final Pattern LIST_OUTER_USR_RE = Pattern.compile("^(/data/(?:data|user/\\d+|user_de/\\d+)/([^/]+)/files/usr)(?:/(.*))?$");
    private static final Pattern LIST_OUTER_DATA_RE = Pattern.compile("^/data/(?:data|user/\\d+|user_de/\\d+)/([^/]+)(/files)?$");

    static boolean isManifestOrFilesMeta(String rel) {
        if (rel == null) return false;
        if (".devkit-manifest".equals(rel) || "libexec/devkit/MANIFEST".equals(rel) || "libexec/devkit/FILES".equals(rel)
            || DevkitCrossPkgRelocator.TX_STATE_FILE.equals(rel)
            || rel.startsWith(DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR + "/")) {
            return true;
        }
        if (!rel.startsWith("libexec/devkit/modules/") && !rel.startsWith("libexec/devkit/components/")) return false;
        String base = rel.substring(rel.lastIndexOf('/') + 1);
        return "MANIFEST".equals(base) || "MANIFEST.local".equals(base) || "FILES".equals(base);
    }

    static boolean isDpkgListPath(String rel) {
        return rel != null && rel.startsWith("var/lib/dpkg/info/") && rel.endsWith(".list");
    }

    static boolean looksLikeMirrorPath(String rel) {
        return rel != null && (rel.contains("data/data/") || rel.contains("data/user/") || rel.contains("data/user_de/"));
    }

    static MirrorSpec buildMirrorSpec(File usrDir, String appPkg) {
        if (usrDir == null || !usrDir.isDirectory() || DevkitCrossPkgRelocator.isNativeOrEmpty(appPkg)) return null;
        String targetUsr = DevkitCrossPkgRelocator.stripTrailingSlashes(usrDir.getPath());
        String targetDataDir = targetUsr.endsWith("/files/usr") ? targetUsr.substring(0, targetUsr.length() - 10) : null;
        Matcher m = ANDROID_USR_TAIL_RE.matcher(targetUsr);
        String targetMirrorUsr = m.find() ? m.group(1) : ("data/data/" + appPkg + "/files/usr");
        String targetMirrorData = targetMirrorUsr.substring(0, targetMirrorUsr.length() - 10);
        Set<String> mirrorPkgs = new HashSet<>();
        Set<String> foreignPkgs = new HashSet<>();
        for (String p : DevkitCrossPkgRelocator.FOREIGN_DEVKIT_PKGS) {
            mirrorPkgs.add(p);
            if (!p.equals(appPkg)) foreignPkgs.add(p);
        }
        mirrorPkgs.add(appPkg);
        return new MirrorSpec(appPkg, targetUsr, targetDataDir, targetMirrorUsr, targetMirrorData, mirrorPkgs, foreignPkgs);
    }

    static String canonicalizeMirrorRel(String rel, MirrorSpec spec) {
        if (rel == null || spec == null || !rel.contains("data/")) return rel;
        Matcher m = NESTED_MIRROR_SEG_RE.matcher(rel);
        StringBuffer sb = null;
        while (m.find()) {
            if (!spec.mirrorPkgs.contains(m.group(2))) continue;
            String lead = m.group(1), sub = m.group(3);
            String repl = "/files/usr".equals(sub) ? lead + spec.targetMirrorUsr
                : "/files/home".equals(sub) ? lead + spec.targetMirrorData + "/files/home"
                : "/files".equals(sub) ? lead + spec.targetMirrorData + "/files" : lead + spec.targetMirrorData;
            if (sb == null) sb = new StringBuffer(rel.length() + 32);
            m.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        if (sb == null) return rel;
        m.appendTail(sb);
        return sb.toString();
    }

    static String resolveExistingMirrorRel(File usrDir, MirrorSpec spec, String rel) {
        if (rel == null || spec == null || !rel.contains("data/")) return rel;
        String cand = canonicalizeMirrorRel(rel, spec);
        return (!cand.equals(rel) && Files.exists(new File(usrDir, cand).toPath(), LinkOption.NOFOLLOW_LINKS)) ? cand : rel;
    }

    static String resolveExistingFileRel(File usrDir, MirrorSpec spec, String rel) {
        if (rel == null || spec == null || new File(usrDir, rel).isFile()) return rel;
        String mapped = resolveExistingMirrorRel(usrDir, spec, rel);
        return (!mapped.equals(rel) && new File(usrDir, mapped).isFile()) ? mapped : rel;
    }

    static boolean isSafeRelPath(String rel) {
        if (rel == null || rel.isEmpty() || rel.charAt(0) == '/' || rel.indexOf('\0') >= 0 || rel.indexOf('\\') >= 0) return false;
        for (int start = 0, len = rel.length(); start <= len; ) {
            int slash = rel.indexOf('/', start);
            int end = slash < 0 ? len : slash;
            int segLen = end - start;
            if (segLen == 0 || (segLen == 1 && rel.charAt(start) == '.') || (segLen == 2 && rel.charAt(start) == '.' && rel.charAt(start + 1) == '.')) {
                return false;
            }
            if (slash < 0) break;
            start = slash + 1;
        }
        return true;
    }

    private static String usrCanonicalPrefix(File usrDir) {
        try {
            String c = usrDir.getCanonicalPath();
            return c.endsWith(File.separator) ? c : (c + File.separator);
        } catch (IOException ignored) { /* 无法解析规范根路径时拒绝搬移 */ return null; }
    }

    static File resolveSafeSubdir(File baseDir, String usrCanonPrefix, String rel) {
        if (baseDir == null || usrCanonPrefix == null || !isSafeRelPath(rel)) return null;
        File cur = baseDir;
        for (int start = 0, len = rel.length(); start < len; ) {
            int slash = rel.indexOf('/', start);
            cur = new File(cur, slash < 0 ? rel.substring(start) : rel.substring(start, slash));
            if (Files.isSymbolicLink(cur.toPath())) return null;
            if (slash < 0) break;
            start = slash + 1;
        }
        try { return cur.getCanonicalPath().startsWith(usrCanonPrefix) ? cur : null; }
        catch (IOException ignored) { /* 规范路径越界或解析失败拒绝 */ return null; }
    }

    public static int healNestedMirrors(File usrDir, String appPkg) throws IOException {
        return healNestedMirrors(usrDir, appPkg, true);
    }

    static int healNestedMirrors(File usrDir, String appPkg, boolean scanMetadata) throws IOException {
        if (!scanMetadata && DevkitCrossPkgRelocator.isNativeOrEmpty(appPkg)) return 0;
        MirrorSpec spec = buildMirrorSpec(usrDir, appPkg);
        File tmpDir = spec != null ? new File(usrDir, "tmp") : null;
        if (spec == null || Files.isSymbolicLink(tmpDir.toPath())) return 0;
        DevkitRelocIo.RelocLock lock = DevkitRelocIo.tryAcquireExclusiveLock(new File(tmpDir, ".mirror-heal.lock"), HEAL_LOCK_STALE_MS);
        if (lock == null) return 0;
        try (DevkitRelocIo.RelocLock ignoredLock = lock) {
            String usrCanonPrefix = usrCanonicalPrefix(usrDir);
            if (usrCanonPrefix == null) return 0;
            Set<String> roots = new LinkedHashSet<>();
            for (String kr : KNOWN_MIRROR_ROOTS) {
                File krDir = resolveSafeSubdir(usrDir, usrCanonPrefix, kr);
                if (krDir != null && DevkitRelocIo.isRealDir(new File(krDir, "data"))) roots.add(kr);
            }
            if (scanMetadata) collectMetadataMirrorRoots(usrDir, spec, roots);
            List<String[]> textPairs = DevkitCrossPkgRelocator.buildTextPairs(usrDir, null, appPkg);
            List<String> prot = new ArrayList<>(2);
            prot.add(spec.targetUsr);
            if (spec.targetDataDir != null) prot.add(spec.targetDataDir + "/files/home");
            DevkitRelocArchive.MoveContext moveCtx = new DevkitRelocArchive.MoveContext(
                usrDir, new File(usrDir, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR),
                DevkitRelocVerify.loadAllOriginalManifestDigests(usrDir, spec), new ArrayList<>(), null, DevkitRelocIo.newSha256());
            int[] dirCount = new int[1];
            int movedFiles = relocateMirrorRoots(usrDir, usrCanonPrefix, roots, spec, textPairs, prot, moveCtx, dirCount);
            if (movedFiles == 0 && dirCount[0] == 0 && !scanMetadata) return 0;
            if (!scanMetadata && (movedFiles > 0 || dirCount[0] > 0)) {
                Set<String> extra = new LinkedHashSet<>();
                collectMetadataMirrorRoots(usrDir, spec, extra);
                extra.removeAll(roots);
                movedFiles += relocateMirrorRoots(usrDir, usrCanonPrefix, extra, spec, textPairs, prot, moveCtx, dirCount);
            }
            return movedFiles + dirCount[0] + syncAllMetadataForMirrors(usrDir, spec);
        }
    }

    static int healQuietly(File usrDir, String appPkg, boolean scanMetadata) {
        try { return healNestedMirrors(usrDir, appPkg, scanMetadata); }
        catch (IOException ignored) { /* 嵌套镜像自愈失败不阻断后续核对流程 */ return 0; }
    }

    static JSONObject verifyWithMirrorHeal(File usrDir, String appPkg, VerifyRunner runner) throws Exception {
        healQuietly(usrDir, appPkg, false);
        boolean[] saw = new boolean[1];
        JSONObject r = runner.run(saw);
        if (r.optBoolean("manifest") && r.optInt("missing") > 0 && saw[0] && healQuietly(usrDir, appPkg, true) > 0) {
            saw[0] = false;
            r = runner.run(saw);
        }
        return r;
    }

    static List<String> readVerifyManifestLines(File usrDir, JSONObject modulesJson) throws IOException {
        File man = new File(usrDir, Installer.LOCAL_MANIFEST);
        if (!man.isFile()) man = new File(usrDir, Installer.MANIFEST);
        if (!man.isFile()) return null;
        List<String> lines = new ArrayList<>(Files.readAllLines(man.toPath(), StandardCharsets.UTF_8));
        JSONArray all = modulesJson == null ? null : modulesJson.optJSONArray("modules");
        if (all != null) {
            for (int k = 0; k < all.length(); k++) {
                JSONObject m = all.optJSONObject(k);
                if (m == null || "base".equals(m.optString("kind"))) continue;
                File dir = new File(usrDir, m.optString("dir"));
                if (!new File(dir, ".ok").isFile()) continue;
                File mf = new File(dir, "MANIFEST.local");
                if (!mf.isFile()) mf = new File(dir, "MANIFEST");
                if (mf.isFile()) lines.addAll(Files.readAllLines(mf.toPath(), StandardCharsets.UTF_8));
            }
        }
        return lines;
    }

    static int mergeMoveDirNoSymlinkRename(File srcDir, File dstDir, List<String[]> textPairs, List<String> prot) throws IOException {
        return DevkitRelocArchive.mergeMoveDirNoSymlinkRename(srcDir, dstDir, textPairs, prot, null);
    }

    static int mergeMoveDirNoSymlinkRename(File srcDir, File dstDir, List<String[]> textPairs, List<String> prot, DevkitRelocArchive.MoveContext ctx) throws IOException {
        return DevkitRelocArchive.mergeMoveDirNoSymlinkRename(srcDir, dstDir, textPairs, prot, ctx);
    }

    private static File[] listDpkgListFiles(File usrDir) {
        File infoDir = new File(usrDir, "var/lib/dpkg/info");
        return infoDir.isDirectory() ? infoDir.listFiles((d, n) -> n.endsWith(".list")) : null;
    }

    private static File[] listComponentJsonFiles(File usrDir) {
        File compDir = usrDir.getParentFile() != null ? new File(usrDir.getParentFile(), "components") : null;
        return DevkitRelocIo.isRealDir(compDir) ? compDir.listFiles((d, n) -> n.endsWith(".json")) : null;
    }

    private static int relocateMirrorRoots(
        File usrDir, String usrCanonPrefix, Set<String> roots, MirrorSpec spec,
        List<String[]> textPairs, List<String> prot, DevkitRelocArchive.MoveContext moveCtx, int[] dirCount
    ) throws IOException {
        int moved = 0;
        for (String rootRel : roots) {
            File mr = resolveSafeSubdir(usrDir, usrCanonPrefix, rootRel);
            if (mr != null && DevkitRelocIo.isRealDir(new File(mr, "data"))) {
                moved += relocateMirrorsUnderDataDir(mr, usrCanonPrefix, spec, textPairs, prot, moveCtx, dirCount);
            }
        }
        return moved;
    }

    private static void addMirrorRootFromRel(String rel, MirrorSpec spec, Set<String> roots) {
        if (rel == null || !rel.contains("data/")) return;
        Matcher m = MIRROR_ROOT_EXTRACT_RE.matcher(rel);
        if (m.find() && spec.mirrorPkgs.contains(m.group(2))) {
            String root = m.group(1);
            while (root.endsWith("/")) root = root.substring(0, root.length() - 1);
            if (isSafeRelPath(root)) roots.add(root);
        }
    }

    private static void collectMetadataMirrorRoots(File usrDir, MirrorSpec spec, Set<String> roots) {
        List<File> metaFiles = new ArrayList<>();
        for (File[] mp : DevkitRelocIo.manifestPairs(usrDir)) { metaFiles.add(mp[1]); metaFiles.add(mp[0]); }
        metaFiles.add(new File(usrDir, "libexec/devkit/FILES"));
        for (File d : DevkitRelocIo.listModuleDirs(usrDir)) metaFiles.add(new File(d, "FILES"));
        File[] lists = listDpkgListFiles(usrDir);
        if (lists != null) for (File lf : lists) metaFiles.add(lf);
        for (File mf : metaFiles) {
            if (Files.isSymbolicLink(mf.toPath()) || !mf.isFile()) continue;
            boolean isList = mf.getName().endsWith(".list");
            boolean isMan = mf.getName().startsWith("MANIFEST") || ".devkit-manifest".equals(mf.getName());
            try {
                for (String line : Files.readAllLines(mf.toPath(), StandardCharsets.UTF_8)) {
                    if (!line.contains("data/")) continue;
                    String rel = line;
                    if (isList) {
                        if (line.startsWith(spec.targetUsr + "/")) rel = line.substring(spec.targetUsr.length() + 1);
                        else { int idx = line.indexOf("/files/usr/"); if (idx < 0) continue; rel = line.substring(idx + 11); }
                    } else if (isMan) {
                        int sp1 = line.indexOf(' '), sp2 = sp1 > 0 ? line.indexOf(' ', sp1 + 1) : -1;
                        if (sp2 <= sp1) continue;
                        rel = line.substring(sp2 + 1);
                    }
                    addMirrorRootFromRel(rel, spec, roots);
                }
            } catch (IOException ignored) { /* 忽略不可读清单继续探测其余根 */ }
        }
        File[] comps = listComponentJsonFiles(usrDir);
        if (comps != null) for (File cf : comps) {
            if (Files.isSymbolicLink(cf.toPath()) || !cf.isFile()) continue;
            try {
                String raw = new String(Files.readAllBytes(cf.toPath()), StandardCharsets.UTF_8);
                if (!raw.contains("data/")) continue;
                Map<String, Object> obj = MiniJson.asObj(MiniJson.parse(raw));
                for (String k : new String[] { "files", "shared" }) {
                    for (Object it : MiniJson.asArr(obj.get(k))) {
                        if (it instanceof String s) addMirrorRootFromRel(s, spec, roots);
                    }
                }
            } catch (Exception ignored) { /* 忽略损坏组件记录 */ }
        }
    }

    static int relocateAllNestedMirrors(
        File usrDir, MirrorSpec spec, List<String[]> textPairs, List<String> prot,
        DevkitRelocArchive.MoveContext moveCtx, BooleanSupplier shouldCancel, int[] dirCountOut
    ) throws IOException {
        String usrCanonPrefix = usrCanonicalPrefix(usrDir);
        if (usrCanonPrefix == null) return 0;
        List<File> mirrorRoots = new ArrayList<>();
        ArrayDeque<File> stack = new ArrayDeque<>();
        stack.push(usrDir);
        while (!stack.isEmpty()) {
            if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return 0;
            File cur = stack.pop();
            File[] kids = cur.listFiles();
            if (kids == null) continue;
            for (File k : kids) {
                String name = k.getName();
                if (!DevkitRelocIo.isRealDir(k)) continue;
                if (cur.equals(usrDir) && ("tmp".equals(name) || DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR.equals(name))) continue;
                if ("data".equals(name)) mirrorRoots.add(cur);
                else stack.push(k);
            }
        }
        int moved = 0;
        for (File mr : mirrorRoots) {
            if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return moved;
            moved += relocateMirrorsUnderDataDir(mr, usrCanonPrefix, spec, textPairs, prot, moveCtx, dirCountOut);
        }
        return moved;
    }

    private static int relocateMirrorsUnderDataDir(
        File mirrorRoot, String usrCanonPrefix, MirrorSpec spec,
        List<String[]> textPairs, List<String> prot, DevkitRelocArchive.MoveContext moveCtx, int[] dirCountOut
    ) throws IOException {
        File dataDir = new File(mirrorRoot, "data");
        if (!DevkitRelocIo.isRealDir(dataDir)) return 0;
        List<String> candDataRels = new ArrayList<>();
        collectPkgSubdirs(new File(dataDir, "data"), "data/data/", spec.mirrorPkgs, candDataRels);
        for (String uk : new String[] { "user", "user_de" }) {
            File[] uids = DevkitRelocIo.isRealDir(new File(dataDir, uk)) ? new File(dataDir, uk).listFiles() : null;
            if (uids != null) for (File u : uids) {
                if (DevkitRelocIo.isRealDir(u) && u.getName().matches("\\d+")) {
                    collectPkgSubdirs(u, "data/" + uk + "/" + u.getName() + "/", spec.mirrorPkgs, candDataRels);
                }
            }
        }
        int movedFiles = 0;
        for (String candData : candDataRels) {
            if (candData.equals(spec.targetMirrorData)) continue;
            File pkgDir = resolveSafeSubdir(mirrorRoot, usrCanonPrefix, candData);
            if (pkgDir == null || !DevkitRelocIo.isRealDir(pkgDir)) continue;
            File dstUsr = resolveSafeSubdir(mirrorRoot, usrCanonPrefix, spec.targetMirrorUsr);
            File dstHome = resolveSafeSubdir(mirrorRoot, usrCanonPrefix, spec.targetMirrorData + "/files/home");
            File dstData = resolveSafeSubdir(mirrorRoot, usrCanonPrefix, spec.targetMirrorData);
            if (dstUsr != null) movedFiles += moveSubMirror(new File(pkgDir, "files/usr"), dstUsr, mirrorRoot, textPairs, prot, moveCtx, dirCountOut);
            if (dstHome != null) movedFiles += moveSubMirror(new File(pkgDir, "files/home"), dstHome, mirrorRoot, textPairs, prot, moveCtx, dirCountOut);
            if (dstData != null) movedFiles += moveSubMirror(pkgDir, dstData, mirrorRoot, textPairs, prot, moveCtx, dirCountOut);
        }
        return movedFiles;
    }

    private static int moveSubMirror(
        File src, File dst, File mirrorRoot, List<String[]> textPairs, List<String> prot, DevkitRelocArchive.MoveContext moveCtx, int[] dirCountOut
    ) throws IOException {
        if (!DevkitRelocIo.isRealDir(src)) return 0;
        int n = DevkitRelocArchive.mergeMoveDirNoSymlinkRename(src, dst, textPairs, prot, moveCtx);
        dirCountOut[0]++;
        DevkitRelocArchive.pruneEmptyAncestorsUpTo(src, mirrorRoot);
        return n;
    }

    private static void collectPkgSubdirs(File parent, String prefix, Set<String> pkgs, List<String> out) {
        File[] kids = DevkitRelocIo.isRealDir(parent) ? parent.listFiles() : null;
        if (kids != null) for (File p : kids) if (DevkitRelocIo.isRealDir(p) && pkgs.contains(p.getName())) out.add(prefix + p.getName());
    }

    private static List<String> targetContainerRels(String rootPrefix, String targetMirrorData) {
        List<String> out = new ArrayList<>(2);
        int lastSlash = targetMirrorData.lastIndexOf('/');
        if (lastSlash <= 0) return out;
        String[] parts = targetMirrorData.substring(0, lastSlash).split("/");
        StringBuilder cur = new StringBuilder(rootPrefix);
        for (int i = 0; i < parts.length; i++) {
            if (cur.length() > 0 && cur.charAt(cur.length() - 1) != '/') cur.append('/');
            cur.append(parts[i]);
            if (i >= 1) out.add(cur.toString());
        }
        return out;
    }

    static String rewriteDpkgListContent(File usrDir, String content, MirrorSpec spec) {
        if (content == null || content.isEmpty() || spec == null) return content;
        boolean trailingNl = content.endsWith("\n"), changed = false;
        String[] rawLines = content.split("\n", -1);
        int limit = trailingNl ? rawLines.length - 1 : rawLines.length;
        StringBuilder sb = new StringBuilder(content.length() + 128);
        Set<String> emitted = new HashSet<>();
        for (int idx = 0; idx < limit; idx++) {
            String line = rawLines[idx];
            String clean = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            String eol = line.endsWith("\r") ? "\r\n" : "\n";
            String rel = null, outLine = clean;
            boolean matchedUsr = false, handled = false;
            if (clean.equals(spec.targetUsr)) {
                matchedUsr = true;
            } else if (clean.startsWith(spec.targetUsr + "/")) {
                rel = clean.substring(spec.targetUsr.length() + 1);
                matchedUsr = true;
            } else {
                Matcher mU = LIST_OUTER_USR_RE.matcher(clean);
                if (mU.matches() && spec.mirrorPkgs.contains(mU.group(2))) { rel = mU.group(3); matchedUsr = true; }
            }
            if (matchedUsr) {
                if (rel == null) {
                    outLine = spec.targetUsr;
                } else {
                    Matcher mc = MIRROR_CONTAINER_RE.matcher(rel);
                    if (mc.matches() && !Files.exists(new File(usrDir, rel).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        String root = mc.group(1) != null ? mc.group(1) + "/" : "";
                        if (Files.exists(new File(usrDir, root + spec.targetMirrorData).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                            changed = true;
                            for (String cr : targetContainerRels(root, spec.targetMirrorData)) {
                                String cLine = spec.targetUsr + "/" + cr;
                                if (emitted.add(cLine)) sb.append(cLine).append(eol);
                            }
                            handled = true;
                        }
                    }
                    if (!handled) outLine = spec.targetUsr + "/" + resolveExistingMirrorRel(usrDir, spec, rel);
                }
            } else {
                Matcher mD = LIST_OUTER_DATA_RE.matcher(clean);
                if (spec.targetDataDir != null && mD.matches() && spec.foreignPkgs.contains(mD.group(1))) {
                    outLine = spec.targetDataDir + (mD.group(2) != null ? mD.group(2) : "");
                }
            }
            if (!handled) {
                if (!outLine.equals(clean)) changed = true;
                if (emitted.add(outLine)) sb.append(outLine).append(eol);
                else changed = true;
            }
        }
        if (!changed) return content;
        if (!trailingNl && sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    static int syncAllFilesLists(
        File usrDir, MirrorSpec spec, Set<String> modifiedOut, Map<String, String> hashesOut, MessageDigest sha
    ) throws IOException {
        int synced = syncFilesList(usrDir, new File(usrDir, "libexec/devkit/FILES"), "libexec/devkit/FILES", spec, modifiedOut, hashesOut, sha) ? 1 : 0;
        for (File d : DevkitRelocIo.listModuleDirs(usrDir)) {
            if (syncFilesList(usrDir, new File(d, "FILES"), "libexec/devkit/modules/" + d.getName() + "/FILES", spec, modifiedOut, hashesOut, sha)) {
                synced++;
            }
        }
        return synced;
    }

    private static boolean syncFilesList(
        File usrDir, File filesList, String rel, MirrorSpec spec, Set<String> modifiedOut, Map<String, String> hashesOut, MessageDigest sha
    ) throws IOException {
        if (Files.isSymbolicLink(filesList.toPath()) || !filesList.isFile()) return false;
        List<String> lines = Files.readAllLines(filesList.toPath(), StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(lines.size() * 64);
        boolean changed = false;
        for (String line : lines) {
            String mapped = resolveExistingMirrorRel(usrDir, spec, line);
            if (!mapped.equals(line)) changed = true;
            sb.append(mapped).append('\n');
        }
        if (!changed) return false;
        byte[] out = sb.toString().getBytes(StandardCharsets.UTF_8);
        DevkitRelocIo.writeAtomicPreserveMode(filesList, out, 0, out.length);
        if (modifiedOut != null) modifiedOut.add(rel);
        if (hashesOut != null && sha != null) hashesOut.put(rel, DevkitRelocIo.sha256Hex(sha, out, 0, out.length) + " " + out.length);
        return true;
    }

    private static boolean syncManifestMirrorPaths(
        File usrDir, File srcMan, File dstMan, MirrorSpec spec, Map<String, String> rehashed
    ) throws IOException {
        if (Files.isSymbolicLink(srcMan.toPath()) || !srcMan.isFile()) return false;
        List<String> lines = Files.readAllLines(srcMan.toPath(), StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(lines.size() * 96);
        boolean changed = false;
        for (String line : lines) {
            int sp1 = line.indexOf(' '), sp2 = sp1 > 0 ? line.indexOf(' ', sp1 + 1) : -1;
            if (sp2 > sp1) {
                String rel = line.substring(sp2 + 1);
                String mapped = resolveExistingMirrorRel(usrDir, spec, rel);
                String newHash = rehashed != null ? rehashed.get(mapped) : null;
                if (newHash != null) {
                    String nl = newHash + " " + mapped;
                    if (!nl.equals(line)) { line = nl; changed = true; }
                } else if (!mapped.equals(rel)) {
                    line = line.substring(0, sp2 + 1) + mapped;
                    changed = true;
                }
            }
            sb.append(line).append('\n');
        }
        if (!changed) return false;
        byte[] out = sb.toString().getBytes(StandardCharsets.UTF_8);
        DevkitRelocIo.writeAtomicPreserveMode(dstMan, out, 0, out.length);
        return true;
    }

    private static int syncAllMetadataForMirrors(File usrDir, MirrorSpec spec) throws IOException {
        MessageDigest sha = DevkitRelocIo.newSha256();
        Map<String, String> rehashed = new HashMap<>();
        int synced = syncAllFilesLists(usrDir, spec, null, rehashed, sha);
        File[] lists = listDpkgListFiles(usrDir);
        if (lists != null) for (File lf : lists) {
            if (Files.isSymbolicLink(lf.toPath()) || !lf.isFile()) continue;
            String txt = new String(Files.readAllBytes(lf.toPath()), StandardCharsets.ISO_8859_1);
            if (!txt.contains("data/")) continue;
            String upd = rewriteDpkgListContent(usrDir, txt, spec);
            if (!upd.equals(txt)) {
                byte[] out = upd.getBytes(StandardCharsets.ISO_8859_1);
                DevkitRelocIo.writeAtomicPreserveMode(lf, out, 0, out.length);
                rehashed.put("var/lib/dpkg/info/" + lf.getName(), DevkitRelocIo.sha256Hex(sha, out, 0, out.length) + " " + out.length);
                synced++;
            }
        }
        for (File[] mp : DevkitRelocIo.manifestPairs(usrDir)) {
            if (syncManifestMirrorPaths(usrDir, mp[1].isFile() ? mp[1] : mp[0], mp[1], spec, rehashed)) synced++;
        }
        return synced + syncComponentRecordsForMirrors(usrDir, spec);
    }

    private static int syncComponentRecordsForMirrors(File usrDir, MirrorSpec spec) {
        File[] files = listComponentJsonFiles(usrDir);
        if (files == null) return 0;
        int synced = 0;
        for (File f : files) {
            Path fp = f.toPath();
            if (Files.isSymbolicLink(fp) || !f.isFile()) continue;
            try {
                String raw = new String(Files.readAllBytes(fp), StandardCharsets.UTF_8);
                if (!raw.contains("data/")) continue;
                Object parsed = MiniJson.parse(raw);
                if (!(parsed instanceof Map<?, ?>)) continue;
                Map<String, Object> obj = MiniJson.asObj(parsed);
                if (remapJsonStringArray(usrDir, spec, obj, "files") | remapJsonStringArray(usrDir, spec, obj, "shared")) {
                    byte[] out = (JsonWriter.stringify(obj) + "\n").getBytes(StandardCharsets.UTF_8);
                    DevkitRelocIo.writeAtomicPreserveMode(f, out, 0, out.length);
                    synced++;
                }
            } catch (Exception ignored) { /* 跳过损坏或不可读组件记录 */ }
        }
        return synced;
    }

    private static boolean remapJsonStringArray(File usrDir, MirrorSpec spec, Map<String, Object> obj, String key) {
        if (!(obj.get(key) instanceof List<?> rawList)) return false;
        boolean changed = false;
        List<Object> next = new ArrayList<>(rawList.size());
        for (Object it : rawList) {
            if (it instanceof String s) {
                String m = resolveExistingMirrorRel(usrDir, spec, s);
                if (!m.equals(s)) changed = true;
                next.add(m);
            } else {
                next.add(it);
            }
        }
        if (changed) obj.put(key, next);
        return changed;
    }
}
