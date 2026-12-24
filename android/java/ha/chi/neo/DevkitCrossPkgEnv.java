package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 跨包复用 ha.chi.neo devkit 的最终合并环境归属校验与全量补齐协作者（纯 JVM 可测）：
 * - 区分系统提供（SYSTEM_PROVIDED）/ 应用托管（APP_MANAGED）/ 用户明确指定（USER_EXPLICIT）/ 旧包污染（FOREIGN_PKG）；
 * - 保留有效自定义 CA 与系统路径，对失效显式路径输出结构化诊断，严禁旧包路径覆盖或残留在新包环境；
 * - 覆盖 Git、CA/OpenSSL、Java、npm headers、TERMINFO、字体与 Bionic/glibc 启动器 7 大工具域。
 */
final class DevkitCrossPkgEnv {
    private DevkitCrossPkgEnv() {}

    enum EnvOwner {
        UNSET,
        SYSTEM_PROVIDED,
        APP_MANAGED,
        USER_EXPLICIT,
        FOREIGN_PKG
    }

    static final class EnvDiagnostic {
        final String key;
        final String code;
        final EnvOwner owner;
        final String previous;
        final String resolved;
        final String message;

        EnvDiagnostic(String key, String code, EnvOwner owner, String previous, String resolved, String message) {
            this.key = key;
            this.code = code;
            this.owner = owner;
            this.previous = previous;
            this.resolved = resolved;
            this.message = message;
        }
    }

    static final class EnvReport {
        final Map<String, EnvOwner> ownership = new LinkedHashMap<>();
        final List<EnvDiagnostic> diagnostics = new ArrayList<>();

        boolean hasDiagnostic(String key, String code) {
            for (EnvDiagnostic d : diagnostics) {
                if (key.equals(d.key) && code.equals(d.code)) return true;
            }
            return false;
        }
    }

    private static final Pattern ANDROID_DATA_PKG_RE =
        Pattern.compile("^/data/(?:data|user/\\d+|user_de/\\d+)/([^/]+)(?:/|$)");
    private static final Pattern ANDROID_DATA_ROOT_RE =
        Pattern.compile("^(/data/(?:data|user/\\d+|user_de/\\d+)/([^/]+))(?:/|$)");
    private static final Pattern VALID_ANDROID_PKG_RE =
        Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+$");
    private static final String[] SYSTEM_PREFIXES = {
        "/system/", "/apex/", "/vendor/", "/product/", "/system_ext/", "/odm/", "/etc/"
    };
    private static final String[] CA_KEYS = {
        "SSL_CERT_FILE", "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE", "GIT_SSL_CAINFO", "NODE_EXTRA_CA_CERTS"
    };

    static boolean isValidAndroidPkg(String pkg) {
        return pkg != null && !pkg.isEmpty() && VALID_ANDROID_PKG_RE.matcher(pkg).matches();
    }

    static String[] pairedTermuxDataDirs(String rawDataDir, String pkgName) {
        if (rawDataDir == null || rawDataDir.isEmpty()) return null;
        String norm = stripTrailing(rawDataDir);
        if (!isValidAndroidPkg(pkgName)) return new String[] { norm, norm };
        String legacy = "/data/data/" + pkgName;
        String primary = legacy.equals(norm) ? ("/data/user/0/" + pkgName) : norm;
        return new String[] { primary, legacy };
    }

    static void applyTermuxDataDirs(Map<String, String> env, File filesDir, String pkgName) {
        String dataDir = filesDir != null ? filesDir.getParent() : null;
        String[] pair = pairedTermuxDataDirs(dataDir, pkgName);
        if (env == null || pair == null) return;
        env.put("TERMUX_APP__DATA_DIR", pair[0]);
        env.put("TERMUX_APP__LEGACY_DATA_DIR", pair[1]);
    }

    static boolean isCrossPackage(String appPkg, String mainPkg) {
        return appPkg != null && mainPkg != null && !appPkg.equals(mainPkg);
    }

    /** 仅当跨包且无法通过 ELF DT_RUNPATH 等长重定位（10B 同长或 11..18B 短链）时，才需要全局 LD_LIBRARY_PATH=$PREFIX/lib 兜底。 */
    static boolean needsFallbackLdLibraryPath(String appPkg, String mainPkg) {
        if (!isCrossPackage(appPkg, mainPkg)) return false;
        if (!DevkitCrossPkgRelocator.isPureAsciiPkg(appPkg)) return true;
        int len = DevkitCrossPkgRelocator.utf8ByteLength(appPkg);
        return len != DevkitCrossPkgRelocator.SRC_PKG_LEN && DevkitCrossPkgRelocator.shortUsrName(appPkg) == null;
    }

    static String extractAndroidPkg(String path) {
        if (path == null || path.isEmpty()) return "";
        Matcher m = ANDROID_DATA_PKG_RE.matcher(path);
        return m.find() ? m.group(1) : "";
    }

    private static File resolveDataParent(File usrDir, File filesParent, String ownPkg) {
        if (filesParent != null && "files".equals(filesParent.getName())) return filesParent.getParentFile();
        if (usrDir == null) return null;
        Matcher m = ANDROID_DATA_ROOT_RE.matcher(usrDir.getPath());
        return m.find() && (ownPkg == null || ownPkg.isEmpty() || ownPkg.equals(m.group(2))) ? new File(m.group(1)) : null;
    }

    static EnvOwner classifyOwner(String rawPath, File usrDir, String appPkg) {
        if (rawPath == null || rawPath.isEmpty()) return EnvOwner.UNSET;
        String p = stripTrailing(rawPath.trim());
        if (p.isEmpty()) return EnvOwner.UNSET;
        String ownPkg = (appPkg != null && !appPkg.isEmpty())
            ? appPkg : (usrDir != null ? extractAndroidPkg(usrDir.getPath()) : "");

        if (usrDir != null) {
            File filesDir = usrDir.getParentFile();
            File dataDir = resolveDataParent(usrDir, filesDir, ownPkg);
            boolean appManaged = isSameOrUnderAlias(p, stripTrailing(usrDir.getPath()))
                || (dataDir != null && isSamePathAlias(p, stripTrailing(dataDir.getPath())))
                || (filesDir != null && (isSamePathAlias(p, stripTrailing(filesDir.getPath()))
                    || isSameOrUnderAlias(p, stripTrailing(new File(filesDir, "loader-bin").getPath()))
                    || isSameOrUnderAlias(p, stripTrailing(new File(filesDir, "app").getPath()))));
            boolean userHome = filesDir != null && isSameOrUnderAlias(p, stripTrailing(new File(filesDir, "home").getPath()));
            if (appManaged || userHome) {
                String real = safeCanonical(new File(p));
                String usrCanon = safeCanonical(usrDir);
                String filesCanon = filesDir != null ? safeCanonical(filesDir) : null;
                if (real != null && !isUnderCanon(real, usrCanon) && !isUnderCanon(real, filesCanon) && isForeignPkgPath(real, ownPkg)) {
                    return EnvOwner.FOREIGN_PKG;
                }
                return appManaged ? EnvOwner.APP_MANAGED : EnvOwner.USER_EXPLICIT;
            }
            if (dataDir != null && !ownPkg.isEmpty()) {
                String shortU = DevkitCrossPkgRelocator.shortUsrName(ownPkg);
                if (shortU != null && isSameOrUnderAlias(p, stripTrailing(new File(dataDir, shortU).getPath()))) {
                    return EnvOwner.APP_MANAGED;
                }
            }
        }

        String pathPkg = extractAndroidPkg(p);
        String real = safeCanonical(new File(p));
        if (real != null && isForeignPkgPath(real, ownPkg)) return EnvOwner.FOREIGN_PKG;
        if (!pathPkg.isEmpty()) {
            if (!ownPkg.isEmpty() && !pathPkg.equals(ownPkg)) return EnvOwner.FOREIGN_PKG;
            if (!ownPkg.isEmpty()) return p.contains("/files/home") ? EnvOwner.USER_EXPLICIT : EnvOwner.APP_MANAGED;
        }

        for (String sp : SYSTEM_PREFIXES) {
            if (p.equals(sp.substring(0, sp.length() - 1)) || p.startsWith(sp)) return EnvOwner.SYSTEM_PROVIDED;
        }
        return EnvOwner.USER_EXPLICIT;
    }

    private static boolean isForeignPkgPath(String path, String ownPkg) {
        String pkg = extractAndroidPkg(path);
        return !pkg.isEmpty() && !ownPkg.isEmpty() && !pkg.equals(ownPkg);
    }

    private static String safeCanonical(File f) {
        if (f == null) return null;
        try { return stripTrailing(f.getCanonicalPath()); }
        catch (IOException ignored) { /* 路径暂不存在时跳过规范化 */ return null; }
    }

    private static boolean isUnderCanon(String path, String root) {
        return root != null && isSameOrUnder(path, root);
    }

    /** 补齐并校验 $PREFIX 下全部跨包路径环境变量（向后兼容无返回值入口）。 */
    static void apply(Map<String, String> env, File usrDir, String appPkg, String mainPkg) {
        applyWithReport(env, usrDir, appPkg, mainPkg);
    }

    /** 最终合并环境归属校验与补齐，返回各变量归属分类与失效/污染诊断清单。 */
    static EnvReport applyWithReport(Map<String, String> env, File usrDir, String appPkg, String mainPkg) {
        EnvReport report = new EnvReport();
        if (env == null || usrDir == null) return report;
        boolean crossPkg = isCrossPackage(appPkg, mainPkg);
        String ownPkg = (appPkg != null && !appPkg.isEmpty()) ? appPkg : extractAndroidPkg(usrDir.getPath());
        File filesParent = usrDir.getParentFile();

        // 1) Bionic / glibc 启动器与核心前缀
        File libDir = new File(usrDir, "lib");
        boolean needLdFallback = needsFallbackLdLibraryPath(appPkg, mainPkg);
        resolveColonList(env, report, "LD_LIBRARY_PATH", usrDir, ownPkg, needLdFallback && libDir.isDirectory() ? libDir.getPath() : null, true);
        if (crossPkg) {
            String curNoSys = env.get("GIT_CONFIG_NOSYSTEM");
            if (curNoSys == null || curNoSys.isEmpty()) {
                env.put("GIT_CONFIG_NOSYSTEM", "1");
                report.ownership.put("GIT_CONFIG_NOSYSTEM", EnvOwner.APP_MANAGED);
            } else {
                report.ownership.put("GIT_CONFIG_NOSYSTEM", EnvOwner.USER_EXPLICIT);
            }
        }
        resolvePathVar(env, report, "TERMUX__PREFIX", usrDir, ownPkg, usrDir, true, usrDir.getPath(), crossPkg);
        if (filesParent != null) {
            resolvePathVar(env, report, "TERMUX__ROOTFS", usrDir, ownPkg, filesParent, true, filesParent.getPath(), crossPkg);
            File dataParent = resolveDataParent(usrDir, filesParent, ownPkg);
            String[] termuxPair = dataParent != null ? pairedTermuxDataDirs(dataParent.getPath(), ownPkg) : null;
            if (termuxPair != null) {
                resolvePathVar(env, report, "TERMUX_APP__DATA_DIR", usrDir, ownPkg, dataParent, true, termuxPair[0], true);
                resolvePathVar(env, report, "TERMUX_APP__LEGACY_DATA_DIR", usrDir, ownPkg, dataParent, true, termuxPair[1], true);
            }
        }
        resolvePathVar(env, report, "CCAPP_LOADER", usrDir, ownPkg, new File(usrDir, "glibc/lib/ld-linux-aarch64.so.1"), false, null, false);
        resolvePathVar(env, report, "CCAPP_GLIBC_LIB", usrDir, ownPkg, new File(usrDir, "glibc/lib"), true, null, false);
        File loaderBin = filesParent != null ? new File(filesParent, "loader-bin") : null;
        resolvePathVar(env, report, "CCAPP_LOADER_BIN", usrDir, ownPkg, loaderBin, true, null, false);
        resolvePathVar(env, report, "CCAPP_SHELL", usrDir, ownPkg, new File(usrDir, "bin/bash"), false, null, false);
        resolvePathVar(env, report, "SHELL", usrDir, ownPkg, new File(usrDir, "bin/bash"), false, null, false);
        if (env.containsKey("PATH")) resolveColonList(env, report, "PATH", usrDir, ownPkg, null, true);

        // 2) CA / OpenSSL
        File caBundle = new File(usrDir, "etc/tls/cert.pem");
        for (String k : CA_KEYS) resolvePathVar(env, report, k, usrDir, ownPkg, caBundle, false, caBundle.getPath(), true);
        resolvePathVar(env, report, "OPENSSL_CONF", usrDir, ownPkg, new File(usrDir, "etc/tls/openssl.cnf"), false, null, true);
        resolvePathVar(env, report, "OPENSSL_MODULES", usrDir, ownPkg, new File(usrDir, "lib/ossl-modules"), true, null, true);
        resolvePathVar(env, report, "SSL_CERT_DIR", usrDir, ownPkg, new File(usrDir, "etc/tls/certs"), true, null, true);

        // 3) Git  4) Java  5) npm headers
        resolvePathVar(env, report, "GIT_EXEC_PATH", usrDir, ownPkg, new File(usrDir, "libexec/git-core"), true, null, true);
        resolvePathVar(env, report, "GIT_TEMPLATE_DIR", usrDir, ownPkg, new File(usrDir, "share/git-core/templates"), true, null, true);
        resolveJavaHome(env, report, usrDir, ownPkg);
        resolvePathVar(env, report, "npm_config_nodedir", usrDir, ownPkg, new File(usrDir, "include/node"), true, usrDir.getPath(), true);

        // 6) TERMINFO  7) Fonts  8) 其余工具链目录
        File terminfo = new File(usrDir, "share/terminfo");
        resolvePathVar(env, report, "TERMINFO", usrDir, ownPkg, terminfo, true, terminfo.getPath(), true);
        resolveColonList(env, report, "TERMINFO_DIRS", usrDir, ownPkg, terminfo.isDirectory() ? terminfo.getPath() : null, true);
        resolvePathVar(env, report, "FONTCONFIG_FILE", usrDir, ownPkg, new File(usrDir, "etc/fonts/fonts.conf"), false, null, true);
        if (env.containsKey("TYPST_FONT_PATHS")) resolveColonList(env, report, "TYPST_FONT_PATHS", usrDir, ownPkg, null, true);
        resolvePathVar(env, report, "MAGIC", usrDir, ownPkg, new File(usrDir, "share/misc/magic.mgc"), false, null, true);
        resolvePathVar(env, report, "AWKPATH", usrDir, ownPkg, new File(usrDir, "share/awk"), true, null, true);
        resolvePathVar(env, report, "AWKLIBPATH", usrDir, ownPkg, new File(usrDir, "lib/gawk"), true, null, true);
        resolvePathVar(env, report, "MAGICK_CONFIGURE_PATH", usrDir, ownPkg, new File(usrDir, "etc/ImageMagick-7"), true, null, true);
        return report;
    }

    private static void resolvePathVar(
        Map<String, String> env, EnvReport report, String key, File usrDir, String ownPkg,
        File appTarget, boolean expectDir, String appValueOverride, boolean fillWhenUnset
    ) {
        String cur = env.get(key);
        EnvOwner owner = classifyOwner(cur, usrDir, ownPkg);
        boolean appExists = appTarget != null && (expectDir ? appTarget.isDirectory() : appTarget.isFile());
        String appVal = appValueOverride != null ? appValueOverride : (appTarget != null ? appTarget.getPath() : null);

        if (owner == EnvOwner.UNSET) {
            if (fillWhenUnset && appExists && appVal != null) {
                env.put(key, appVal);
                report.ownership.put(key, EnvOwner.APP_MANAGED);
            }
            return;
        }
        if (owner == EnvOwner.FOREIGN_PKG) {
            if (appExists && appVal != null) {
                env.put(key, appVal);
                report.ownership.put(key, EnvOwner.APP_MANAGED);
                report.diagnostics.add(new EnvDiagnostic(key, "replaced_foreign_pkg", EnvOwner.FOREIGN_PKG, cur, appVal,
                    "replaced foreign-package path with current package path"));
            } else {
                env.remove(key);
                report.ownership.put(key, EnvOwner.UNSET);
                report.diagnostics.add(new EnvDiagnostic(key, "removed_foreign_pkg", EnvOwner.FOREIGN_PKG, cur, null,
                    "removed foreign-package path because target is absent in current package"));
            }
            return;
        }
        boolean isTermuxDataKey = "TERMUX_APP__DATA_DIR".equals(key) || "TERMUX_APP__LEGACY_DATA_DIR".equals(key);
        if (isTermuxDataKey && owner == EnvOwner.APP_MANAGED
            && appExists && appVal != null && !stripTrailing(cur).equals(stripTrailing(appVal))) {
            env.put(key, appVal);
            report.ownership.put(key, EnvOwner.APP_MANAGED);
            return;
        }
        File curFile = new File(cur);
        boolean termuxAliasOk = isTermuxDataKey
            && appExists && appVal != null && stripTrailing(cur).equals(stripTrailing(appVal));
        boolean valid = termuxAliasOk || ("npm_config_nodedir".equals(key)
            ? (curFile.isDirectory() && new File(curFile, "include/node").isDirectory())
            : (expectDir ? curFile.isDirectory() : (curFile.isFile() && (!fillWhenUnset || curFile.length() > 0L))));
        report.ownership.put(key, owner);
        if (!valid) {
            report.diagnostics.add(new EnvDiagnostic(key, "invalid_explicit_path", owner, cur, cur,
                "explicit path does not exist or has wrong file type: " + cur));
        }
    }

    private static void resolveColonList(
        Map<String, String> env, EnvReport report, String key, File usrDir, String ownPkg, String ensureEntry, boolean expectDir
    ) {
        String cur = env.get(key);
        if (cur == null || cur.isEmpty()) {
            if (ensureEntry != null && !ensureEntry.isEmpty()) {
                env.put(key, ensureEntry);
                report.ownership.put(key, EnvOwner.APP_MANAGED);
            }
            return;
        }
        Set<String> kept = new LinkedHashSet<>();
        Set<String> keptNorm = new LinkedHashSet<>();
        boolean scrubbedForeign = false;
        EnvOwner primaryOwner = EnvOwner.UNSET;
        for (String seg : cur.split(":")) {
            if (seg.isEmpty()) continue;
            EnvOwner segOwner = classifyOwner(seg, usrDir, ownPkg);
            if (segOwner == EnvOwner.FOREIGN_PKG) { scrubbedForeign = true; continue; }
            if (primaryOwner == EnvOwner.UNSET) primaryOwner = segOwner;
            File sf = new File(seg);
            if (segOwner == EnvOwner.USER_EXPLICIT && (expectDir ? !sf.isDirectory() : !sf.exists())) {
                report.diagnostics.add(new EnvDiagnostic(key, "invalid_explicit_path", EnvOwner.USER_EXPLICIT, seg, seg,
                    "explicit path segment does not exist: " + seg));
            }
            String normKey = aliasKey(seg);
            if (keptNorm.add(normKey)) kept.add(seg);
        }
        if (ensureEntry != null && !ensureEntry.isEmpty() && !keptNorm.contains(aliasKey(ensureEntry))) {
            List<String> ordered = new ArrayList<>(kept.size() + 1);
            ordered.add(ensureEntry);
            ordered.addAll(kept);
            kept = new LinkedHashSet<>(ordered);
            if (primaryOwner == EnvOwner.UNSET) primaryOwner = EnvOwner.APP_MANAGED;
        }
        String joined = String.join(":", kept);
        if (joined.isEmpty()) {
            env.remove(key);
            report.ownership.put(key, EnvOwner.UNSET);
        } else {
            env.put(key, joined);
            report.ownership.put(key, primaryOwner == EnvOwner.UNSET ? EnvOwner.APP_MANAGED : primaryOwner);
        }
        if (scrubbedForeign) {
            report.diagnostics.add(new EnvDiagnostic(key, "scrubbed_foreign_segment", EnvOwner.FOREIGN_PKG, cur, joined,
                "scrubbed foreign-package segment from " + key));
        }
    }

    private static void resolveJavaHome(Map<String, String> env, EnvReport report, File usrDir, String ownPkg) {
        String cur = env.get("JAVA_HOME");
        EnvOwner owner = classifyOwner(cur, usrDir, ownPkg);
        String detected = detectJavaHome(usrDir, ownPkg);
        if (owner == EnvOwner.UNSET) {
            if (detected != null) {
                env.put("JAVA_HOME", detected);
                report.ownership.put("JAVA_HOME", EnvOwner.APP_MANAGED);
            }
            return;
        }
        if (owner == EnvOwner.FOREIGN_PKG) {
            if (detected != null) {
                env.put("JAVA_HOME", detected);
                report.ownership.put("JAVA_HOME", EnvOwner.APP_MANAGED);
                report.diagnostics.add(new EnvDiagnostic("JAVA_HOME", "replaced_foreign_pkg", EnvOwner.FOREIGN_PKG, cur, detected,
                    "replaced foreign-package JAVA_HOME"));
            } else {
                env.remove("JAVA_HOME");
                report.ownership.put("JAVA_HOME", EnvOwner.UNSET);
                report.diagnostics.add(new EnvDiagnostic("JAVA_HOME", "removed_foreign_pkg", EnvOwner.FOREIGN_PKG, cur, null,
                    "removed foreign-package JAVA_HOME"));
            }
            return;
        }
        if (isValidJavaHome(new File(cur), usrDir, ownPkg)) {
            report.ownership.put("JAVA_HOME", owner);
            return;
        }
        report.diagnostics.add(new EnvDiagnostic("JAVA_HOME", "invalid_explicit_path", owner, cur, detected,
            "JAVA_HOME invalid or blocked: " + cur));
        if (detected != null) {
            env.put("JAVA_HOME", detected);
            report.ownership.put("JAVA_HOME", EnvOwner.APP_MANAGED);
        } else {
            report.ownership.put("JAVA_HOME", owner);
        }
    }

    static String detectJavaHome(File usrDir, String ownPkg) {
        if (usrDir == null || !usrDir.isDirectory()) return null;
        File binJava = new File(usrDir, "bin/java");
        if (binJava.isFile()) {
            try {
                File p1 = binJava.getCanonicalFile().getParentFile();
                File cand = p1 != null ? p1.getParentFile() : null;
                if (cand != null && !cand.equals(usrDir) && isValidJavaHome(cand, usrDir, ownPkg)) return cand.getPath();
            } catch (IOException ignored) { /* bin/java 不可规范化时回落扫描 lib/jvm */ }
        }
        File jvmDir = new File(usrDir, "lib/jvm");
        String[] names = jvmDir.isDirectory() ? jvmDir.list() : null;
        if (names == null || names.length == 0) return null;
        Arrays.sort(names, (a, b) -> {
            boolean a21 = a.contains("java-21"), b21 = b.contains("java-21");
            return a21 != b21 ? (a21 ? -1 : 1) : b.compareTo(a);
        });
        for (String name : names) {
            File cand = new File(jvmDir, name);
            if (isValidJavaHome(cand, usrDir, ownPkg)) return cand.getPath();
        }
        return null;
    }

    private static boolean isBlockedJavaPath(String p) {
        return p.equals("/data/app") || p.startsWith("/data/app/") || p.endsWith("/loader-bin") || p.contains("/loader-bin/");
    }

    private static boolean isValidJavaHome(File dir, File usrDir, String ownPkg) {
        if (dir == null || isBlockedJavaPath(dir.getPath())) return false;
        if (classifyOwner(dir.getPath(), usrDir, ownPkg) == EnvOwner.FOREIGN_PKG || !new File(dir, "bin/java").isFile()) return false;
        String real = safeCanonical(dir);
        return real == null || (!isBlockedJavaPath(real) && classifyOwner(real, usrDir, ownPkg) != EnvOwner.FOREIGN_PKG);
    }

    private static String stripTrailing(String s) {
        int end = s.length();
        while (end > 1 && s.charAt(end - 1) == '/') end--;
        return s.substring(0, end);
    }

    private static boolean isSameOrUnder(String p, String root) {
        return p.equals(root) || p.startsWith(root + "/");
    }

    private static String aliasKey(String p) {
        String s = stripTrailing(p);
        return s.startsWith("/data/user/0/") ? ("/data/data/" + s.substring("/data/user/0/".length())) : s;
    }

    private static boolean isSamePathAlias(String p, String root) {
        return aliasKey(p).equals(aliasKey(root));
    }

    private static boolean isSameOrUnderAlias(String p, String root) {
        return isSameOrUnder(aliasKey(p), aliasKey(root));
    }
}
