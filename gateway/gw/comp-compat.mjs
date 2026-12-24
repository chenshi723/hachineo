// 组件运行时兼容补丁与 JAVA_HOME 探测（L1：仅依赖 node:fs / node:path / ./config.mjs）
// - BUG-001: targetSdk 36 下 PATH 首位是 loader-bin/java -> /data/app/.../libccrun.so，
//            android-build 调 realpath(shutil.which("java")) 会把 JAVA_HOME 误判为 /data/app/.../lib。
// - BUG-002: kotlinc 默认加载随包 glibc 版 libjansi.so，在 Android Bionic 上缺 libc.so.6 抛 UnsatisfiedLinkError。
import fs from "node:fs";
import path from "node:path";
import { log } from "./config.mjs";

export const ANDROID_BUILD_MARKER = "# codnexture-android-java-home-v1";
export const KOTLINC_MARKER = "# codnexture-android-no-jansi-v1";

const ANDROID_DATA_PKG_RE = /^\/data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)(?:\/|$)/;
const ANDROID_DATA_ROOT_RE = /^(\/data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+))(?:\/|$)/;
const VALID_ANDROID_PKG_RE = /^[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+$/;
const NESTED_PREFIX_PKG_RE = /\/data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)\/files\/usr$/;
const SYSTEM_PREFIXES = ["/system", "/apex", "/vendor", "/product", "/system_ext", "/odm", "/etc"];

function stripTrailingSlash(p) {
  if (typeof p !== "string" || !p) return "";
  return p.replace(/\/+$/, "") || "/";
}

function isSameOrUnder(target, root) {
  if (!target || !root) return false;
  return target === root || target.startsWith(`${root}/`);
}

function safeRealpath(p) {
  if (typeof p !== "string" || !p) return "";
  try { return stripTrailingSlash(fs.realpathSync(p)); }
  catch { /* 路径尚不存在或不可规范化时返回空串 */ return ""; }
}

/** 从 Android 应用数据路径提取包名（非 /data/(data|user|user_de)/... 返回空串）。 */
export function extractAndroidPkg(p) {
  if (typeof p !== "string" || !p) return "";
  const m = ANDROID_DATA_PKG_RE.exec(p);
  return m ? m[1] : "";
}

function inferOwnPkg(prefix, explicitPkg = "") {
  if (typeof explicitPkg === "string" && explicitPkg.trim()) return explicitPkg.trim();
  const pfx = stripTrailingSlash(prefix);
  if (!pfx) return "";
  const nested = NESTED_PREFIX_PKG_RE.exec(pfx);
  if (nested) return nested[1];
  return extractAndroidPkg(pfx);
}

function isElfRelocatablePkg(pkg) {
  if (typeof pkg !== "string" || !pkg || /[^\x20-\x7e]|[/\\]/.test(pkg)) return false;
  const bytes = Buffer.byteLength(pkg, "utf8");
  return bytes >= 10 && bytes <= 18;
}

const aliasNormKey = (p) => stripTrailingSlash(p).replace(/^\/data\/user\/0(?=\/|$)/, "/data/data");

function resolveDataDir(pfx, filesDir, ownPkg) {
  if (!filesDir || filesDir === pfx) return "";
  if (path.basename(filesDir) === "files") return path.dirname(filesDir);
  const m = ANDROID_DATA_ROOT_RE.exec(pfx);
  return m && (!ownPkg || m[2] === ownPkg) ? m[1] : "";
}

function isForeignPkgPath(p, ownPkg) {
  if (!ownPkg || typeof p !== "string" || !p) return false;
  const pkg = extractAndroidPkg(p);
  return Boolean(pkg && pkg !== ownPkg);
}

/**
 * 校验环境变量路径归属：
 * - unset: 空值
 * - system_provided: /system、/apex、/vendor、/product、/system_ext、/odm、/etc
 * - app_managed: 当前应用 $PREFIX、files/loader-bin、files/app 及其已核短链别名
 * - foreign_pkg: 指向或软链逃逸到其他 Android 包私有目录
 * - user_explicit: 当前包 $HOME、外部存储或其他用户显式路径
 */
export function classifyEnvOwnership(rawPath, prefix, appPkg = "") {
  if (typeof rawPath !== "string" || !rawPath.trim()) return "unset";
  const p = stripTrailingSlash(rawPath.trim());
  const pfx = stripTrailingSlash(prefix);
  const ownPkg = inferOwnPkg(pfx, appPkg);
  const filesDir = pfx ? stripTrailingSlash(path.dirname(pfx)) : "";
  const dataDir = stripTrailingSlash(resolveDataDir(pfx, filesDir, ownPkg));
  const realDataDir = safeRealpath(dataDir);
  const real = safeRealpath(p);

  const realUnderOwn = Boolean((filesDir && isSameOrUnder(real, filesDir)) || (dataDir && isSameOrUnder(real, dataDir)) || (realDataDir && isSameOrUnder(real, realDataDir)));
  const realEscapesForeign = Boolean(ownPkg && real && !realUnderOwn && isForeignPkgPath(real, ownPkg));
  if (realEscapesForeign) return "foreign_pkg";

  if (pfx) {
    const realPfx = safeRealpath(pfx);
    const realFilesDir = safeRealpath(filesDir);
    const underAny = (sub) => isSameOrUnder(p, path.join(filesDir, sub))
      || (realFilesDir && isSameOrUnder(p, path.join(realFilesDir, sub)));
    if (isSameOrUnder(p, pfx) || (realPfx && isSameOrUnder(p, realPfx)) || underAny("loader-bin") || underAny("app")
      || (filesDir && (aliasNormKey(p) === aliasNormKey(filesDir) || (realFilesDir && aliasNormKey(p) === aliasNormKey(realFilesDir))))
      || (dataDir && (aliasNormKey(p) === aliasNormKey(dataDir) || (realDataDir && aliasNormKey(p) === aliasNormKey(realDataDir))))) {
      return "app_managed";
    }
    if (underAny("home")) return "user_explicit";
  }

  for (const sysRoot of SYSTEM_PREFIXES) {
    if (isSameOrUnder(p, sysRoot)) return "system_provided";
  }

  const pkg = extractAndroidPkg(p);
  if (ownPkg && pkg) {
    if (pkg !== ownPkg) return "foreign_pkg";
    if (/\/(?:files\/(?:usr|loader-bin|app)|us|f\/usr)(?:\/|$)/.test(p)) return "app_managed";
    if (/\/(?:files\/home|hom|f\/home)(?:\/|$)/.test(p)) return "user_explicit";
    return "app_managed";
  }
  return "user_explicit";
}

function isBlockedJavaHomePath(p) {
  return p === "/data/app"
    || p.startsWith("/data/app/")
    || p.endsWith("/loader-bin")
    || p.includes("/loader-bin/");
}

function isValidJavaHomeDir(dir, ownPkg = "", realOwnPkg = "", prefix = "") {
  if (typeof dir !== "string" || !dir || isBlockedJavaHomePath(dir)) return false;
  if (prefix) {
    if (classifyEnvOwnership(dir, prefix, ownPkg) === "foreign_pkg") return false;
  } else if (isForeignPkgPath(dir, ownPkg)) {
    return false;
  }
  try {
    // targetSdk 36 下 SELinux 会让数据目录里的 access(X_OK) 返回 false，只能判 isFile()（stat）
    if (!fs.statSync(path.join(dir, "bin", "java")).isFile()) return false;
  } catch { /* 目标目录或 bin/java 不存在 */ return false; }
  try {
    const real = fs.realpathSync(dir);
    if (isBlockedJavaHomePath(real)) return false;
    return prefix
      ? classifyEnvOwnership(real, prefix, ownPkg) !== "foreign_pkg"
      : !isForeignPkgPath(real, realOwnPkg || ownPkg);
  } catch { /* 规范化失败时保留原路径判定结果 */ return true; }
}

/** 从 $PREFIX 探测真实 JDK 目录（排除 /data/app/、loader-bin 与异包残留路径）。 */
export function detectJavaHome(prefix, appPkg = "") {
  if (typeof prefix !== "string" || !prefix) return null;
  const pfx = stripTrailingSlash(prefix);
  const ownPkg = inferOwnPkg(pfx, appPkg);
  const realPrefix = safeRealpath(pfx);
  const realOwnPkg = inferOwnPkg(realPrefix, appPkg) || ownPkg;

  const binJava = path.join(pfx, "bin", "java");
  try {
    if (fs.statSync(binJava).isFile()) {
      const real = fs.realpathSync(binJava);
      const cand = path.dirname(path.dirname(real));
      if (cand && cand !== pfx && cand !== realPrefix && isValidJavaHomeDir(cand, ownPkg, realOwnPkg, pfx)) return cand;
    }
  } catch { /* usr/bin/java 不存在或软链失效时回落扫描 lib/jvm */ }

  const jvmDir = path.join(pfx, "lib", "jvm");
  let names = [];
  try { names = fs.readdirSync(jvmDir); } catch { /* lib/jvm 不存在或不可读 */ return null; }
  names.sort((a, b) => {
    const a21 = a.includes("java-21");
    const b21 = b.includes("java-21");
    if (a21 !== b21) return a21 ? -1 : 1;
    return b < a ? -1 : b > a ? 1 : 0;
  });
  for (const name of names) {
    const cand = path.join(jvmDir, name);
    if (isValidJavaHomeDir(cand, ownPkg, realOwnPkg, pfx)) return cand;
  }
  return null;
}

/** 若 env.JAVA_HOME 缺失、无效（如误指 /data/app/）或指向异包路径，自动探测并写入真实 JDK 路径。 */
export function syncJavaHomeEnv(prefix, env = process.env, appPkg = "") {
  if (!env || typeof env !== "object") return null;
  const pfx = stripTrailingSlash(prefix);
  const ownPkg = inferOwnPkg(pfx, appPkg);
  const realOwnPkg = inferOwnPkg(safeRealpath(pfx), appPkg) || ownPkg;
  const cur = env.JAVA_HOME;
  if (cur && isValidJavaHomeDir(cur, ownPkg, realOwnPkg, pfx)) return cur;
  const found = detectJavaHome(pfx, ownPkg);
  if (found) {
    env.JAVA_HOME = found;
    return found;
  }
  return null;
}

function statKind(p) {
  try {
    const st = fs.statSync(p);
    return st.isFile() ? "file" : st.isDirectory() ? "dir" : "";
  } catch { /* 目标路径不存在或不可访问 */ return ""; }
}

function isValidPathValue(key, p, expectKind) {
  try {
    const st = fs.statSync(p);
    if (key === "npm_config_nodedir") return st.isDirectory() && statKind(path.join(p, "include", "node")) === "dir";
    return expectKind === "dir" ? st.isDirectory() : (st.isFile() && st.size > 0);
  } catch { /* 路径不存在或不可访问 */ return false; }
}

/**
 * 最终合并环境归属校验与补齐（与 DevkitCrossPkgEnv.java 对齐）：
 * - 区分 system_provided / app_managed / user_explicit / foreign_pkg；
 * - 保留有效用户自定义 CA 与系统路径，失效显式路径给出结构化诊断不静默覆盖；
 * - 异包路径与冒号列表异包段强制替换/清理，绝不覆盖新包值；
 * - 覆盖 Git、CA/OpenSSL、Java、npm headers、TERMINFO、Fonts、Bionic/glibc 启动器 7 大域。
 */
export function resolveMergedCrossPkgEnv(prefix, env = process.env, { appPkg = "", baseEnv = null, overlayEnv = null } = {}) {
  const applied = {};
  const ownership = {};
  const diagnostics = [];
  if (typeof prefix !== "string" || !prefix || !env || typeof env !== "object") {
    return { applied, ownership, diagnostics };
  }
  const pfx = stripTrailingSlash(prefix);
  const filesDir = path.dirname(pfx);
  const ownPkg = inferOwnPkg(pfx, appPkg);
  const isCrossPkg = Boolean(ownPkg && ownPkg !== "ha.chi.neo");
  const syncOverlay = (key, val, remove = false) => {
    if (!overlayEnv || typeof overlayEnv !== "object") return;
    if (remove) delete overlayEnv[key];
    else overlayEnv[key] = val;
  };
  const setApp = (key, val) => { env[key] = val; applied[key] = val; ownership[key] = "app_managed"; syncOverlay(key, val); };
  const resolvePathVar = (key, target, expectKind, appValue = target, { scrubOnly = false } = {}) => {
    const cur = env[key];
    const owner = classifyEnvOwnership(cur, pfx, ownPkg);
    const appExists = Boolean(target && statKind(target) === expectKind);
    if (owner === "unset") {
      if (!scrubOnly && appExists && appValue) setApp(key, appValue);
      return;
    }
    if (owner === "foreign_pkg") {
      if (appExists && appValue) {
        setApp(key, appValue);
        diagnostics.push({ key, code: "replaced_foreign_pkg", owner, before: cur, after: appValue, detail: "replaced foreign-package path" });
      } else {
        delete env[key];
        ownership[key] = "unset";
        syncOverlay(key, "", true);
        diagnostics.push({ key, code: "removed_foreign_pkg", owner, before: cur, after: null, detail: "removed foreign-package path" });
      }
      return;
    }
    const isTermuxDataKey = key === "TERMUX_APP__DATA_DIR" || key === "TERMUX_APP__LEGACY_DATA_DIR";
    if (isTermuxDataKey && owner === "app_managed" && appExists && appValue && stripTrailingSlash(cur) !== stripTrailingSlash(appValue)) {
      setApp(key, appValue);
      return;
    }
    ownership[key] = owner;
    const termuxAliasOk = isTermuxDataKey && appExists && Boolean(appValue) && stripTrailingSlash(cur) === stripTrailingSlash(appValue);
    if (!termuxAliasOk && !isValidPathValue(key, cur, expectKind)) {
      diagnostics.push({ key, code: "invalid_explicit_path", owner, before: cur, after: cur, detail: `explicit path invalid or missing: ${cur}` });
    } else if (overlayEnv && baseEnv && baseEnv[key] === cur && Object.hasOwn(overlayEnv, key) && overlayEnv[key] !== cur) {
      delete overlayEnv[key];
    }
  };
  const resolveColonList = (key, ensureEntry = "") => {
    const cur = env[key];
    if (!cur) { if (ensureEntry) setApp(key, ensureEntry); return; }
    const kept = [];
    const seen = new Set();
    let scrubbed = false;
    let primary = "unset";
    for (const seg of String(cur).split(":")) {
      if (!seg) continue;
      const segOwner = classifyEnvOwnership(seg, pfx, ownPkg);
      if (segOwner === "foreign_pkg") { scrubbed = true; continue; }
      if (primary === "unset") primary = segOwner;
      if (segOwner === "user_explicit" && statKind(seg) !== "dir") {
        diagnostics.push({ key, code: "invalid_explicit_path", owner: segOwner, before: seg, after: seg, detail: `explicit segment missing: ${seg}` });
      }
      const normSeg = aliasNormKey(seg);
      if (!seen.has(normSeg)) { seen.add(normSeg); kept.push(seg); }
    }
    if (ensureEntry && !seen.has(aliasNormKey(ensureEntry))) {
      kept.unshift(ensureEntry);
      if (primary === "unset") primary = "app_managed";
    }
    const joined = kept.join(":");
    if (!joined) {
      delete env[key];
      ownership[key] = "unset";
      if (scrubbed) syncOverlay(key, "", true);
    } else {
      env[key] = joined;
      ownership[key] = primary === "unset" ? "app_managed" : primary;
      if (joined !== cur) {
        applied[key] = joined;
        syncOverlay(key, joined);
      }
    }
    if (scrubbed) {
      diagnostics.push({ key, code: "scrubbed_foreign_segment", owner: "foreign_pkg", before: cur, after: joined, detail: `scrubbed foreign segment from ${key}` });
    }
  };

  // 1) Bionic / glibc 启动器与核心前缀（ELF DT_RUNPATH 已等长重定位时不再注入全局 LD_LIBRARY_PATH=$PREFIX/lib）
  const libDir = path.join(pfx, "lib");
  const needLdFallback = isCrossPkg && !isElfRelocatablePkg(ownPkg);
  resolveColonList("LD_LIBRARY_PATH", needLdFallback && statKind(libDir) === "dir" ? libDir : "");
  const dataDir = resolveDataDir(pfx, filesDir, ownPkg);
  if (dataDir && dataDir !== filesDir) {
    const normData = stripTrailingSlash(dataDir), validPkg = VALID_ANDROID_PKG_RE.test(ownPkg);
    const legacyDataDir = validPkg ? `/data/data/${ownPkg}` : normData;
    const primaryDataDir = validPkg && normData === legacyDataDir ? `/data/user/0/${ownPkg}` : normData;
    resolvePathVar("TERMUX_APP__DATA_DIR", dataDir, "dir", primaryDataDir);
    resolvePathVar("TERMUX_APP__LEGACY_DATA_DIR", dataDir, "dir", legacyDataDir);
  }
  if (isCrossPkg) {
    if (!env.GIT_CONFIG_NOSYSTEM) setApp("GIT_CONFIG_NOSYSTEM", "1");
    else ownership.GIT_CONFIG_NOSYSTEM = "user_explicit";
  }
  const pfxOpt = isCrossPkg ? {} : { scrubOnly: true };
  resolvePathVar("TERMUX__PREFIX", pfx, "dir", pfx, pfxOpt);
  if (filesDir && filesDir !== pfx) resolvePathVar("TERMUX__ROOTFS", filesDir, "dir", filesDir, pfxOpt);
  resolvePathVar("CCAPP_LOADER", path.join(pfx, "glibc/lib/ld-linux-aarch64.so.1"), "file", undefined, { scrubOnly: true });
  resolvePathVar("CCAPP_GLIBC_LIB", path.join(pfx, "glibc/lib"), "dir", undefined, { scrubOnly: true });
  resolvePathVar("CCAPP_LOADER_BIN", path.join(filesDir, "loader-bin"), "dir", undefined, { scrubOnly: true });
  resolvePathVar("CCAPP_SHELL", path.join(pfx, "bin/bash"), "file", undefined, { scrubOnly: true });
  resolvePathVar("SHELL", path.join(pfx, "bin/bash"), "file", undefined, { scrubOnly: true });
  if (Object.hasOwn(env, "PATH")) resolveColonList("PATH", "");

  // 2) CA / OpenSSL
  const caBundle = path.join(pfx, "etc/tls/cert.pem");
  for (const k of ["SSL_CERT_FILE", "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE", "GIT_SSL_CAINFO", "NODE_EXTRA_CA_CERTS"]) {
    resolvePathVar(k, caBundle, "file");
  }
  resolvePathVar("OPENSSL_CONF", path.join(pfx, "etc/tls/openssl.cnf"), "file");
  resolvePathVar("OPENSSL_MODULES", path.join(pfx, "lib/ossl-modules"), "dir");
  resolvePathVar("SSL_CERT_DIR", path.join(pfx, "etc/tls/certs"), "dir");

  // 3) Git
  resolvePathVar("GIT_EXEC_PATH", path.join(pfx, "libexec/git-core"), "dir");
  resolvePathVar("GIT_TEMPLATE_DIR", path.join(pfx, "share/git-core/templates"), "dir");

  // 4) Java
  const curJh = env.JAVA_HOME;
  const jhOwner = classifyEnvOwnership(curJh, pfx, ownPkg);
  const foundJh = detectJavaHome(pfx, ownPkg);
  if (jhOwner === "unset") {
    if (foundJh) {
      env.JAVA_HOME = foundJh;
      applied.JAVA_HOME = foundJh;
      ownership.JAVA_HOME = "app_managed";
      syncOverlay("JAVA_HOME", foundJh);
    }
  } else if (jhOwner === "foreign_pkg") {
    if (foundJh) {
      env.JAVA_HOME = foundJh;
      applied.JAVA_HOME = foundJh;
      ownership.JAVA_HOME = "app_managed";
      syncOverlay("JAVA_HOME", foundJh);
      diagnostics.push({ key: "JAVA_HOME", code: "replaced_foreign_pkg", owner: jhOwner, before: curJh, after: foundJh, detail: "replaced foreign JAVA_HOME" });
    } else {
      delete env.JAVA_HOME;
      ownership.JAVA_HOME = "unset";
      syncOverlay("JAVA_HOME", "", true);
      diagnostics.push({ key: "JAVA_HOME", code: "removed_foreign_pkg", owner: jhOwner, before: curJh, after: null, detail: "removed foreign JAVA_HOME" });
    }
  } else if (isValidJavaHomeDir(curJh, ownPkg, ownPkg, pfx)) {
    ownership.JAVA_HOME = jhOwner;
  } else {
    diagnostics.push({ key: "JAVA_HOME", code: "invalid_explicit_path", owner: jhOwner, before: curJh, after: foundJh || curJh, detail: `invalid JAVA_HOME: ${curJh}` });
    if (foundJh) {
      env.JAVA_HOME = foundJh;
      applied.JAVA_HOME = foundJh;
      ownership.JAVA_HOME = "app_managed";
      syncOverlay("JAVA_HOME", foundJh);
    } else {
      ownership.JAVA_HOME = jhOwner;
    }
  }

  // 5) npm headers
  resolvePathVar("npm_config_nodedir", path.join(pfx, "include/node"), "dir", pfx);

  // 6) TERMINFO
  const terminfo = path.join(pfx, "share/terminfo");
  resolvePathVar("TERMINFO", terminfo, "dir");
  resolveColonList("TERMINFO_DIRS", statKind(terminfo) === "dir" ? terminfo : "");

  // 7) Fonts + 其余工具链目录
  resolvePathVar("FONTCONFIG_FILE", path.join(pfx, "etc/fonts/fonts.conf"), "file");
  if (Object.hasOwn(env, "TYPST_FONT_PATHS")) resolveColonList("TYPST_FONT_PATHS", "");
  resolvePathVar("MAGIC", path.join(pfx, "share/misc/magic.mgc"), "file");
  resolvePathVar("AWKPATH", path.join(pfx, "share/awk"), "dir");
  resolvePathVar("AWKLIBPATH", path.join(pfx, "lib/gawk"), "dir");
  resolvePathVar("MAGICK_CONFIGURE_PATH", path.join(pfx, "etc/ImageMagick-7"), "dir");

  return { applied, ownership, diagnostics };
}

/** 补齐/修复跨包工具链运行时环境变量（向后兼容入口，返回写入键值表）。 */
export function syncCrossPkgEnv(prefix, env = process.env) {
  return resolveMergedCrossPkgEnv(prefix, env).applied;
}

/** 超越裸 isFile() 的工具真实可用性探测（核查软链归属、非空、ELF 魔数或 #! 解释器有效性）。 */
export function probeToolUsability(toolPath, prefix = "", appPkg = "") {
  if (typeof toolPath !== "string" || !toolPath) return { usable: false, kind: "invalid", reason: "empty_path" };
  const ownPkg = inferOwnPkg(prefix, appPkg);
  let lst;
  try { lst = fs.lstatSync(toolPath); }
  catch { /* 目标工具不存在或不可 lstat */ return { usable: false, kind: "invalid", reason: "missing" }; }
  if (lst.isSymbolicLink()) {
    let target = "";
    try { target = fs.readlinkSync(toolPath); }
    catch { /* 读取软链目标失败 */ return { usable: false, kind: "invalid", reason: "unreadable_symlink" }; }
    const resolvedTarget = path.isAbsolute(target) ? target : path.resolve(path.dirname(toolPath), target);
    if (classifyEnvOwnership(resolvedTarget, prefix, ownPkg) === "foreign_pkg") {
      return { usable: false, kind: "invalid", reason: "foreign_pkg_symlink", target };
    }
  }
  let st;
  try { st = fs.statSync(toolPath); }
  catch { /* 软链悬空或目标不可 stat */ return { usable: false, kind: "invalid", reason: lst.isSymbolicLink() ? "dangling_symlink" : "unreadable" }; }
  if (!st.isFile()) return { usable: false, kind: "invalid", reason: "not_regular_file" };
  if (st.size <= 0) return { usable: false, kind: "invalid", reason: "empty_file" };
  const real = safeRealpath(toolPath);
  if (real && classifyEnvOwnership(real, prefix, ownPkg) === "foreign_pkg") {
    return { usable: false, kind: "invalid", reason: "foreign_pkg_realpath", target: real };
  }
  let fd = -1;
  const buf = Buffer.alloc(256);
  let n = 0;
  try {
    fd = fs.openSync(toolPath, "r");
    n = fs.readSync(fd, buf, 0, buf.length, 0);
  } catch { /* 读取工具头字节失败 */ return { usable: false, kind: "invalid", reason: "unreadable_header" }; }
  finally {
    if (fd >= 0) {
      try { fs.closeSync(fd); } catch { /* 关闭只读 fd 失败忽略 */ }
    }
  }
  if (n >= 4 && buf[0] === 0x7f && buf[1] === 0x45 && buf[2] === 0x4c && buf[3] === 0x46) {
    return { usable: true, kind: "elf", reason: "ok" };
  }
  if (n >= 2 && buf[0] === 0x23 && buf[1] === 0x21) {
    const line = buf.subarray(2, n).toString("utf8").split(/\r?\n/, 1)[0].trim();
    const interp = line.split(/\s+/)[0] || "";
    if (!interp) return { usable: false, kind: "invalid", reason: "empty_shebang" };
    if (classifyEnvOwnership(interp, prefix, ownPkg) === "foreign_pkg") {
      return { usable: false, kind: "invalid", reason: "foreign_pkg_shebang", target: interp };
    }
    if (interp.startsWith("/") && statKind(interp) !== "file") {
      return { usable: false, kind: "invalid", reason: "missing_shebang_interpreter", target: interp };
    }
    return { usable: true, kind: "script", reason: "ok", target: interp };
  }
  return { usable: true, kind: "file", reason: "ok" };
}

function writeFileAtomicKeepMode(filePath, content, mode) {
  const perm = (mode & 0o777) || 0o755;
  const tmp = `${filePath}.compat-${process.pid}-${Date.now()}-${Math.random().toString(16).slice(2, 8)}.tmp`;
  try {
    fs.writeFileSync(tmp, content, { encoding: "utf8", mode: perm });
    fs.chmodSync(tmp, perm);
    fs.renameSync(tmp, filePath);
  } catch (e) {
    try { fs.rmSync(tmp, { force: true }); } catch { /* 清理临时文件失败忽略 */ }
    throw e;
  }
}

const OLD_JAVA_HOME_RE = /^def[ \t]+java_home\(\s*\):[ \t]*\r?\n(?:[ \t]+[^\r\n]*\r?\n|[ \t]*\r?\n)*?[ \t]+return[ \t]+os\.path\.dirname\(\s*os\.path\.dirname\(\s*os\.path\.realpath\(\s*java\s*\)\s*\)\s*\)[ \t]*$/m;

const PATCHED_JAVA_HOME_LINES = [
  `def java_home():  ${ANDROID_BUILD_MARKER}`,
  `    def _pkg(p):`,
  `        if not p:`,
  `            return ""`,
  `        parts = p.split("/")`,
  `        if len(parts) >= 4 and parts[1] == "data" and parts[2] == "data":`,
  `            return parts[3]`,
  `        if len(parts) >= 5 and parts[1] == "data" and parts[2] in ("user", "user_de") and parts[3].isdigit():`,
  `            return parts[4]`,
  `        return ""`,
  `    own_pkg = _pkg(PREFIX)`,
  `    real_own_pkg = _pkg(os.path.realpath(PREFIX)) or own_pkg`,
  `    def _bad(p, expect_pkg):`,
  `        if not p or p == "/data/app" or p.startswith("/data/app/") or p.endswith("/loader-bin") or "/loader-bin/" in p:`,
  `            return True`,
  `        pk = _pkg(p)`,
  `        return bool(expect_pkg and pk and pk != expect_pkg)`,
  `    def _ok(d):`,
  `        if _bad(d, own_pkg) or not os.path.isfile(os.path.join(d, "bin", "java")):`,
  `            return False`,
  `        return not _bad(os.path.realpath(d), real_own_pkg)`,
  `    env_jh = os.environ.get("JAVA_HOME")`,
  `    if _ok(env_jh):`,
  `        return env_jh`,
  `    cand_bin = os.path.join(BIN, "java")`,
  `    if os.path.isfile(cand_bin):`,
  `        cand = os.path.dirname(os.path.dirname(os.path.realpath(cand_bin)))`,
  `        if _ok(cand) and cand != os.path.realpath(PREFIX):`,
  `            return cand`,
  `    jvm_dir = os.path.join(PREFIX, "lib", "jvm")`,
  `    if os.path.isdir(jvm_dir):`,
  `        names = sorted(os.listdir(jvm_dir), reverse=True)`,
  `        names.sort(key=lambda n: 0 if "java-21" in n else 1)`,
  `        for name in names:`,
  `            cand = os.path.join(jvm_dir, name)`,
  `            if _ok(cand):`,
  `                return cand`,
  `    java = shutil.which("java")`,
  `    if java:`,
  `        cand = os.path.dirname(os.path.dirname(os.path.realpath(java)))`,
  `        if _ok(cand):`,
  `            return cand`,
  `    return None`,
];

/** 幂等修补 <usrDir>/bin/android-build 的 java_home()，避开 targetSdk 36 loader-bin 软链误判并尊重有效 JAVA_HOME。 */
export function patchAndroidBuildScript(usrDir) {
  if (typeof usrDir !== "string" || !usrDir) return false;
  const target = path.join(usrDir, "bin", "android-build");
  let st;
  try { st = fs.lstatSync(target); } catch { /* 文件不存在无需修补 */ return false; }
  if (!st.isFile()) return false;
  const src = fs.readFileSync(target, "utf8");
  if (src.includes(ANDROID_BUILD_MARKER)) return false;
  if (!OLD_JAVA_HOME_RE.test(src)) return false;
  const eol = src.includes("\r\n") ? "\r\n" : "\n";
  const replacement = PATCHED_JAVA_HOME_LINES.join(eol);
  const next = src.replace(OLD_JAVA_HOME_RE, () => replacement);
  if (next === src) return false;
  writeFileAtomicKeepMode(target, next, st.mode);
  return true;
}

const KOTLINC_EXEC_RE = /^([ \t]*(?:exec[ \t]+)?"\$\{JAVACMD:=java\}"[ \t]+\$JAVA_OPTS[ \t]+"?\$\{java_args\[@\]\}"?[^\r\n]*)$/m;

const KOTLINC_INJECT_LINES = [
  `${KOTLINC_MARKER}: Android Bionic lacks glibc libc.so.6 needed by bundled libjansi.so`,
  `if [ -e /system/bin/linker64 ]; then`,
  `    case " $JAVA_OPTS \${java_args[*]} " in`,
  `        *"-Dkotlin.colors.enabled="*) ;;`,
  `        *) java_args=("\${java_args[@]}" "-Dkotlin.colors.enabled=false") ;;`,
  `    esac`,
  `fi`,
];

/** 幂等修补 <usrDir>/opt/kotlin/bin/kotlinc，在 Android Bionic 下默认禁用 jansi 原生库加载。 */
export function patchKotlincScript(usrDir) {
  if (typeof usrDir !== "string" || !usrDir) return false;
  const target = path.join(usrDir, "opt", "kotlin", "bin", "kotlinc");
  let st;
  try { st = fs.lstatSync(target); } catch { /* 文件不存在无需修补 */ return false; }
  if (!st.isFile()) return false;
  const src = fs.readFileSync(target, "utf8");
  if (src.includes(KOTLINC_MARKER)) return false;
  if (!KOTLINC_EXEC_RE.test(src)) return false;
  const eol = src.includes("\r\n") ? "\r\n" : "\n";
  const inject = KOTLINC_INJECT_LINES.join(eol) + eol;
  const next = src.replace(KOTLINC_EXEC_RE, (line) => inject + line);
  if (next === src) return false;
  writeFileAtomicKeepMode(target, next, st.mode);
  return true;
}

/** 对暂存区或 $PREFIX 统一应用组件兼容补丁；内部兜底不抛出，避免阻塞启动或安装。 */
export function applyComponentCompatPatches(usrDir) {
  const res = { androidBuildPatched: false, kotlincPatched: false };
  if (typeof usrDir !== "string" || !usrDir) return res;
  try {
    res.androidBuildPatched = patchAndroidBuildScript(usrDir);
    if (res.androidBuildPatched) log("[comp-compat] 已修补 android-build 的 JAVA_HOME 探测逻辑");
  } catch (e) {
    log(`[comp-compat] 修补 android-build 失败：${e?.message || e}`);
  }
  try {
    res.kotlincPatched = patchKotlincScript(usrDir);
    if (res.kotlincPatched) log("[comp-compat] 已修补 kotlinc 禁用 Android Bionic jansi 加载");
  } catch (e) {
    log(`[comp-compat] 修补 kotlinc 失败：${e?.message || e}`);
  }
  return res;
}
