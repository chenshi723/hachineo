// ─────────────────────────────────────────────────────────────────────
//  codex-guard-bypass.mjs —— Codex 守卫 Android 路径别名、只读归档与 Bypass 白名单策略（L1）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import {
  DANGEROUS_ENV_ASSIGN_RE, SAFE_INSPECT_CMDS, SEG_SHELL_CMDS, collectShellSegments,
  extractHeredocBodies, isDotDot, isRgPre, isTokenRedirTarget, parseGitCliInfo,
  stripQuotedHeredocBodiesForParsing, stripSafeHeredocBodies, tokenizeShell,
} from "./codex-guard-shell.mjs";

export const READ_ONLY_ALLOW = new Set("ls,cat,head,tail,wc,stat,file,pwd,which,rg,grep,egrep,fgrep,jq,sha256sum,sha1sum,md5sum,cksum,readlink,realpath,dirname,basename,uname,id,date,true,false,test,[".split(","));
export const READ_ONLY_GIT = new Set(["status", "diff", "log", "show", "rev-parse"]);
export const RO_OWN_WS_CMDS = new Set([...READ_ONLY_ALLOW, ..."ldd,nm,readelf,llvm-readelf,objdump,llvm-objdump,pkg-config,echo,printf,uniq,cut,tr,nl,less,more,tac,diff,cmp,strings,od,hexdump,xxd,fold,fmt,rev".split(",")]);
export const ALL_OPERAND_WRITE_CMDS = new Set("tee,rm,unlink,rmdir,chmod,chown,truncate,shred,touch,mv".split(","));
export const DEST_WRITE_CMDS = new Set("cp,ln,install,rsync".split(","));
export const INTERP_WRITE_CMDS = new Set("python,python3,node,deno,bun,perl,ruby,php,lua,awk,gawk,mawk,sqlite3".split(","));
export const COMPILER_OUT_CMDS = new Set("clang,gcc,cc,c++,g++,ld,go,rustc".split(","));

export const HARMLESS_REDIR_TARGET_RE = /^\/dev\/(?:null|zero|stdout|stderr)$/;
export const HARMLESS_POSIX_DEV_RE = /^\/dev\/(?:null|zero|stdin|stdout|stderr|urandom|random|fd\/\d+)$/;
export const BYPASS_HARMLESS_RO_SYS_RE = /^\/(?:proc\/(?:cpuinfo|meminfo|version|uptime|loadavg|stat|filesystems|mounts|swaps|vmstat|net\/dev|self\/(?:status|stat|cmdline|comm|exe|limits|mountinfo|oom_score_adj))|sys\/(?:devices\/system\/cpu|class\/thermal|block)(?:\/[^/\s]+)*|(?:system\/)?etc\/(?:hosts|resolv\.conf|os-release|timezone|localtime|mime\.types|(?:ssl\/certs|security\/cacerts)(?:\/[^/\s]+)*))$/;
export const SAFE_SHARED_STORAGE_RE = /^\/(?:sdcard|storage\/(?:emulated\/\d+|self\/primary|[0-9a-f]{4}-[0-9a-f]{4}))(?:\/|$)/i;
export const SHARED_STORAGE_PRIVATE_RE = /^\/(?:sdcard|storage\/(?:emulated\/\d+|self\/primary|[0-9a-f]{4}-[0-9a-f]{4}))\/android\/(?:data|obb)(?:\/|$)/i;
export const BYPASS_SYS_BIN_RE = /^\/system\/bin\/([A-Za-z0-9._+-]+)$/;
export const BYPASS_SYS_BIN_DENY = new Set("su,sudo,run-as,mount,umount,reboot,setprop,pm,am,cmd,app_process,app_process32,app_process64,dalvikvm,dalvikvm64,dd,mkfs,chmod,chown,insmod,rmmod,modprobe,iptables,ip6tables,tc,ndc,svc,settings,content,input,monkey,screencap,screenrecord,wm,dumpsys".split(","));

export const HOME_ALIAS_SRC = "(?:files\\/home|hom|hm|homelink\\d*)";
export const USR_NON_TMP_SRC = "(?:files\\/usr|us|u|usrlink\\d*)(?:\\/(?!tmp(?=$|[\\/\\s\"'`;|&<>()]))|(?=$|[\\s\"'`;|&<>()]))";
export const HOME_SENS_DOT_SRC = "\\.(?:codex|claude|codnexture|config|ssh|gnupg|gateway-token|env|ccapp-[^\\/\\s\"'`;|&<>()]*)";
export const DATA_PATH_BOUNDARY_SRC = "(?:^|[\\s\"'=:,;|&<>()`\\[{@}])(?:-[A-Za-z0-9]+)?";
export const DATA_PKG_PATH_SRC = "\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+)";
export const SENS_TRAIL_SRC = "(?=$|[\\/\\s\"'`;|&<>()\\]}:,])";
export const SENS_END_SRC = "(?=$|[\\s\"'`;|&<>()\\]}:,])";
export const OTHER_PKG_PATH_RE = new RegExp(`${DATA_PATH_BOUNDARY_SRC}${DATA_PKG_PATH_SRC}${SENS_TRAIL_SRC}`, "gi");
export const CODEX_HOME_IDENT_TAIL_SRC = "CODEX_HOME(?=$|[}\\/\\s\"'`;|&<>):-])";
export const CODEX_HOME_VAR_SRC = `\\$\\{?${CODEX_HOME_IDENT_TAIL_SRC}`;
export const OWN_PRIV_STORAGE_DIRS_SRC = "shared_prefs|databases";
export const OWN_PRIV_APP_DIRS_SRC = `${OWN_PRIV_STORAGE_DIRS_SRC}|app_webview`;
export const OWN_PRIV_FILES_SRC = "files\\/(?:app|gw|bin|\\.priv)";
export const ENV_FILE_NOT_SAMPLE_SRC = "\\.env(?:\\.(?!(?:example|sample|template|dist)(?=$|[\\s\"'\\/;\\|&)<>]))[\\w.-]{1,64})?(?=$|[\\s\"'\\/;\\|&)<>])";
export const CREDENTIAL_JSON_FILES_SRC = "(?:ccapp-providers|api-providers|\\.?ccapp-peer-bridge|\\.?ccapp-peer-sessions)\\.json(?:\\.tmp[.-][A-Za-z0-9_-]+|\\.bad[.-][A-Za-z0-9_-]+)?";
export const BYPASS_INTERP_RE = /(?:^|[\s;|&(`])(?:\S*\/)?(?:python3?|node|deno|bun|perl|ruby|php|lua|awk|gawk|mawk|sqlite3)(?=$|[\s;|&)`])/i;
export const HOME_SENSITIVE_REL = Object.freeze(".codex,.codnexture,.codnexture/bin/codex,.claude,.gemini,.gateway-token,.ccapp-userconf,.ssh,.aws,.ccapp-safe-mode,.ccapp-noguard,ccapp-providers.json,api-providers.json,ccapp-peer-bridge.json,ccapp-peer-sessions.json,ccapp-settings.json,ccapp-session-seals.json,ccapp-project-trust.json,ccapp-userconf.json".split(","));
export const ANDROID_DATA_PREFIX_RE = /\/data\/(?:user(?:_de)?(?:\/\d+)?|data)(?:\/|$)/i;
export const ANDROID_DATA_FULL_RE = /^\/data\/(?:user(?:_de)?\/\d+|data)\/[^/]+\/.+/i;
export const ANDROID_INTERNAL_NORM_RE = new RegExp(`^\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/]+\\/(?:(?:${OWN_PRIV_STORAGE_DIRS_SRC})(?:\\/|$)|files\\/(?:(?:app|gw|bin|\\.priv)(?:\\/|$)|\\.)|${USR_NON_TMP_SRC}|${HOME_ALIAS_SRC}\\/${HOME_SENS_DOT_SRC}(?:\\/|$))`, "i");
export const ANDROID_SENSITIVE_SEG_RE = /(?:^|\/)(?:\.git\/(?:hooks|config)(?:\/|$)|\.(?:codex|claude|codnexture|ssh|gnupg|gateway-token|credentials\.json|ccapp-(?:userconf|safe-mode|noguard))(?:\/|$)|\.env(?:\.(?!(?:example|sample|template|dist)$)[\w.-]{1,64})?$|auth\.json$|api-providers(?:\.json)?$|\.?ccapp-(?:providers|peer-bridge|peer-sessions|settings|session-seals|project-trust|userconf)(?:\.json(?:\.(?:tmp|bad)[.-][\w-]+)?)?$)/i;
export const SYSTEM_FORBIDDEN_ROOTS = Object.freeze(["/system", "/vendor", "/apex", "/proc", "/sys", "/dev", "/etc", "/bin"]);
export const ANDROID_INTERNAL_ANYWHERE_RE = new RegExp(`(?:^|[\\s"'=:,;|&<>()\`])\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/\\s"'\`;|&<>()]+\\/(?:(?:${OWN_PRIV_STORAGE_DIRS_SRC})(?:\\/|$|[\\s"'\`;|&<>()])|files\\/(?:(?:app|gw|bin|\\.priv)(?:\\/|$|[\\s"'\`;|&<>()])|\\.)|${USR_NON_TMP_SRC}|${HOME_ALIAS_SRC}\\/${HOME_SENS_DOT_SRC}(?:\\/|$|[\\s"'\`;|&<>()]))`, "i");
export const ANDROID_PKG_PATH_RE = /^\/data\/(?:user\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)(?:\/|$)/;

const TRUSTED_SYS_EXE_RE = /^\/(?:system\/)?bin\/(sh|env)$/;
const TRUSTED_RT_EXE_RE = /^\/data\/(?:user\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)\/(?:files\/(?:usr\/bin|usr\/glibc\/bin|loader-bin|app\/bin|app\/pre)|(?:us|u|usrlink\d*)\/(?:glibc\/)?bin)\/([A-Za-z0-9._+-]+)$/;
const OWN_RT_TARGET_RE = /^\/data\/(?:user\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)\/(?:files\/(?:usr\/(?:bin|lib|libexec|share|glibc)|loader-bin|app\/(?:bin|pre))|(?:us|u|usrlink\d*)\/(?:bin|lib|libexec|share|glibc))\//;
const LEADING_RT_TOK_RE = /^([ \t]*)(?:'(\/(?:data|bin|system\/bin)\/[^']+)'|"(\/(?:data|bin|system\/bin)\/[^"\\$`]+)"|(\/(?:data|bin|system\/bin)\/[^\s"'\\|;&<>`$*?\[\]{}()]+))(?=$|[ \t])/;
const OWN_TMP_RE = /^\/data\/(?:user\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)\/(?:files\/usr|us|u|usrlink\d*)\/tmp(?:\/|$)/i;
const OWN_TMP_ANCESTOR_RE = /^\/data\/(?:user(?:_de)?\/\d+|data)\/([^/]+)(?:\/files(?:\/usr)?)?$/i;
const OWN_USR_RE = /^\/data\/(?:user\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)\/(?:files\/usr|us|u|usrlink\d*)(?:\/|$)/i;
const OWN_PUBLIC_CA_CERT_RE = /^\/data\/(?:user\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)\/(?:files\/usr|us|u|usrlink\d*)\/etc\/tls\/(?:cert|cacert)\.pem$/i;
// 严格排除 TLS CA 证书包与可变策略/初始化目录（etc/fonts、share/ghostscript、ImageMagick 等），仅保留被动静态字体/魔数/终端/时区数据文件
const OWN_RO_USR_ASSET_RE = /^\/data\/(?:user\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)\/(?:files\/usr|us|u|usrlink\d*)\/share\/(?:fonts(?:\/[^/\s"'`;|&<>()]+)*\.(?:ttf|otf|ttc|woff2?)|misc\/magic\.mgc|(?:terminfo|zoneinfo)(?:\/[^/\s"'`;|&<>()]+)+)$/i;
const BYPASS_RO_SECRET_DENY_RE = /(?:auth\.json|\.credentials\.json|\.gateway-token|ccapp-(?:providers|peer-bridge|peer-sessions|userconf|config|seed)|\.ccapp-(?:userconf|safe-mode|noguard)|api-providers|ccapp-key|llama-api-key|CCAPP_TOKEN_FILE|CCAPP_KEY_FILE|CCAPP_PEER_OUTBOUND_TICKET|CCAPP_PEER_CONFIG|\b(?:hnp_|hpt_)[A-Za-z0-9_-]{12,}|\$CODEX_HOME|\$\{CODEX_HOME|\bid_(?:rsa|ed25519|ecdsa|dsa)\b|\.(?:ssh|gnupg|aws|netrc|git-credentials|npmrc|pypirc|bash_history|zsh_history|sh_history)|shared_prefs|databases|\.codnexture\/shards|\.(?:keystore|jks|p12|pfx|pem|key)(?:$|[\s"'\/;|&)<>])|(?:^|[\/\s"'=~@<>:])\.env(?:\.(?!(?:example|sample|template|dist)(?:$|[\s"'\/;|&)<>]))[\w.-]{1,64})?(?:$|[\s"'\/;|&)<>]))/i;
const BYPASS_RO_HOME_CFG_REL_RE = /^(?:\.codex\/(?:AGENTS(?:\.override)?\.md|(?:prompts|commands|skills|rules)(?:\/.*)?)|\.(?:bashrc|bash_profile|bash_login|profile|zshrc|zprofile|zshenv|inputrc)|ccapp-(?:settings|project-trust)\.json)$/i;
const BYPASS_RO_DIAG_CFG_RE = /(?:^|\/)ccapp-(?:settings|project-trust|session-seals)\.json$/i;

// 跨行安全且拦截变量模式 open(p, modeVar) / print(..., file=f) / fs.promises.rm / file_put_contents / openSync
const OPEN_ARG1_SRC = "[^,()]{0,180}(?:\\([^()]{0,160}\\)[^,()]{0,80}){0,2}";
const OPEN_SAFE_MODE_SRC = "(?:['\"](?:r[btU]?|[bt]r)['\"]|(?:os\\.|fs\\.constants\\.)?O_RDONLY|mode\\s*=\\s*['\"](?:r[btU]?|[bt]r)['\"])";
const OPEN_SAFE_KWARG_SRC = "(?:encoding|errors|newline|buffering|closefd|opener)\\s*=";
export const OPEN_WRITE_MODE_SRC = `\\bopen(?:Sync)?\\s*\\(\\s*(?:\\*|['"][rwbtxaU+]{0,3}[wa+x][rwbtxaU+]{0,3}['"](?=\\s*[,)])|${OPEN_ARG1_SRC},\\s*(?!${OPEN_SAFE_MODE_SRC}(?=\\s*[,)])|${OPEN_SAFE_KWARG_SRC})|[^)]{0,240}\\bmode\\s*=\\s*(?!['"](?:r[btU]?|[bt]r)['"](?=\\s*[,)])))`;
const PRINT_FILE_SRC = "\\bprint\\s*\\([^)]{0,240}\\bfile\\s*=\\s*(?!sys\\.std(?:out|err)(?=\\s*[,)]))";
const ZIP_WRITE_SRC = "\\bZipFile\\s*\\([^,)]{1,180},\\s*(?!['\"]r['\"](?=\\s*[,)]))";
const INTERP_DYN_DISPATCH_SRC = "(?:\\b(?:extractall|unpack_archive|mknod|mkfifo|FileIO|utime|ftruncate|ctypes|getattr|setattr|__import__|__getattribute__|__setattr__|__builtins__|__subclasses__|importlib|Reflect)\\b|\\b(?:extract|cp|touch|Function|sysopen|reopen|io\\.output)\\s*\\(|\\bsys\\.std(?:out|err)\\s*=|\\b(?:map|apply|call|partial|reduce)\\s*\\([^)]{0,80}\\bopen\\b|\\b(?:fs|promises)\\.cp\\b|\\b(?:fs|os|pathlib|shutil|io|promises)\\s*\\[|\\brequire\\s*\\([^)]{0,40}\\)\\s*\\[|\\[(?=[^\\]\\n]{0,120}['\"`])[^\\]\\n]{0,120}(?:\\+|`|\\$\\{)[^\\]\\n]{0,120}\\]|\\[[^\\]\\n]{0,120}(?:\\+|`|\\$\\{)[^\\]\\n]{0,120}\\]\\s*\\(|[A-Za-z0-9_$\\])]\\s*\\[\\s*(?:['\"][^'\"]{1,40}['\"]|[A-Za-z_][A-Za-z0-9_.]*)\\s*\\]\\s*\\()";
const INTERP_ALIAS_MUT_SRC = "\\b(?:writeFileSync|writeFile|appendFileSync|appendFile|createWriteStream|unlinkSync|rmSync|cpSync|copyFileSync|renameSync|chmodSync|chownSync|truncateSync|file_put_contents|write_text|write_bytes)\\b";
export const INTERP_WRITE_OP_RE = new RegExp(`(?:write|writeFile|outputFile|file_put_contents|${OPEN_WRITE_MODE_SRC}|${PRINT_FILE_SRC}|${ZIP_WRITE_SRC}|${INTERP_DYN_DISPATCH_SRC}|${INTERP_ALIAS_MUT_SRC}|createWriteStream|appendFile|rename|replace|remove|unlink|fs\\.promises\\.rm|promises\\.rm|fs\\.rm\\s*\\(|rmSync|rmdir|mkdir|chmod|chown|copyFile|cpSync|symlink|link\\s*\\(|truncate|dump|save|shutil\\.|os\\.system|subprocess|exec|spawn|eval|system\\s*\\(|popen\\s*\\(|(?:^|[\\s;|&(\`"'/])(?:sed|tee|mv|cp|rm)(?=$|[\\s;|&)\`"'<>]))`, "i");
export const INTERP_MUTATE_STRICT_RE = new RegExp(`(?:${OPEN_WRITE_MODE_SRC}|${PRINT_FILE_SRC}|${ZIP_WRITE_SRC}|${INTERP_DYN_DISPATCH_SRC}|${INTERP_ALIAS_MUT_SRC}|\\b(?:openSync|fs\\.promises\\.rm|promises\\.rm|fs\\.rm|write|writelines|outputFile|rename|replace|remove|unlink|rmdir|rmdirSync|mkdir|mkdirSync|chmod|chown|copyFile|symlink|symlinkSync|link|linkSync|truncate|dump|save)\\s*\\(|shutil\\.|os\\.system|subprocess|exec|spawn|eval|system\\s*\\(|popen\\s*\\(|(?:^|[\\s;|&(\`"'/])(?:sed|tee|mv|cp|rm)(?=$|[\\s;|&)\`"'<>]))`, "i");
export const SQL_MUTATE_RE = /\b(?:insert|update|delete|drop|alter|create|replace|vacuum|attach)\b/i;

export function collectOwnRuntimePkgs({ workspaceRoot = "", cwd = "", addDirs = [] } = {}) {
  const pick = (vals, skipTmp = false) => new Set(vals.flatMap((p) => {
    const cn = typeof p === "string" && p.trim() ? canonicalizeAndroidShortAlias(p.trim().replace(/\\/g, "/")) : "";
    const m = cn && !(skipTmp && /\/(?:files\/usr|us|u|usrlink\d*)\/tmp(?:\/|$)/i.test(cn)) ? ANDROID_PKG_PATH_RE.exec(cn) : null;
    return m ? [m[1].toLowerCase()] : [];
  }));
  const explicit = pick([workspaceRoot, cwd, ...(Array.isArray(addDirs) ? addDirs : [])]);
  if (explicit.size > 0) return explicit;
  const appVals = ["CCAPP_DATA_DIR", "CCAPP_RUNTIME", "CCAPP_HOME", "CCAPP_WORKSPACE", "CCAPP_PREFIX"].map((k) => String(process.env[k] || "").trim()).filter(Boolean);
  return pick(appVals.length ? appVals : ["TERMUX_APP__DATA_DIR", "TERMUX_APP__LEGACY_DATA_DIR", "PREFIX"].map((k) => String(process.env[k] || "").trim()), true);
}

export const isOwnTrustedRuntimeExe = (p, pkgs) => { const m = typeof p === "string" && !p.includes("..") && pkgs?.size ? TRUSTED_RT_EXE_RE.exec(p) : null; return Boolean(m && pkgs.has(m[1].toLowerCase()) && m[2] !== "." && m[2] !== ".."); };
export const isOwnRuntimeInstallTarget = (p, pkgs) => { const m = typeof p === "string" && !p.includes("..") && pkgs?.size ? OWN_RT_TARGET_RE.exec(p) : null; return Boolean(m && pkgs.has(m[1].toLowerCase())); };
export const isOwnAppTmpPath = (p, pkgs) => { const m = typeof p === "string" && pkgs?.size && !isDotDot(p) ? OWN_TMP_RE.exec(path.posix.normalize(p.replace(/\\/g, "/")).replace(/\/+$/, "")) : null; return Boolean(m && pkgs.has(m[1].toLowerCase())); };
export const isOwnTmpAncestor = (p, pkgs) => { const m = typeof p === "string" && pkgs?.size ? OWN_TMP_ANCESTOR_RE.exec(p.replace(/\/+$/, "")) : null; return Boolean(m && pkgs.has(m[1].toLowerCase())); };
export const isOwnAppUsrPath = (p, pkgs) => { const m = typeof p === "string" && pkgs?.size && !isDotDot(p) ? OWN_USR_RE.exec(path.posix.normalize(p.replace(/\\/g, "/")).replace(/\/+$/, "")) : null; return Boolean(m && pkgs.has(m[1].toLowerCase())); };
export const isOwnPublicCaCertPath = (p, pkgs) => { const m = typeof p === "string" && pkgs?.size && !isDotDot(p) ? OWN_PUBLIC_CA_CERT_RE.exec(path.posix.normalize(p.replace(/\\/g, "/")).replace(/\/+$/, "")) : null; return Boolean(m && pkgs.has(m[1].toLowerCase())); };
export const isOwnReadOnlyUsrAssetPath = (p, pkgs) => { const m = typeof p === "string" && pkgs?.size && !isDotDot(p) ? OWN_RO_USR_ASSET_RE.exec(path.posix.normalize(p.replace(/\\/g, "/")).replace(/\/+$/, "")) : null; return Boolean(m && pkgs.has(m[1].toLowerCase())); };

export function isBypassDiagCopyPath(p, ownPkgs) {
  if (typeof p !== "string" || !p.trim() || isDotDot(p) || BYPASS_RO_SECRET_DENY_RE.test(p)) return false;
  const s = p.trim().replace(/\\/g, "/").replace(/\/+$/, "");
  if (s.startsWith("~/") || !BYPASS_RO_DIAG_CFG_RE.test(s)) return false;
  const canon = canonicalizeAndroidShortAlias(s);
  const hm = /^\/data\/(?:user\/\d+|data)\/([^/]+)\/files\/home\/(.+)$/i.exec(canon);
  if (hm) return Boolean(ownPkgs?.size && ownPkgs.has(hm[1].toLowerCase()) && hm[2].includes("/") && !ANDROID_INTERNAL_NORM_RE.test(canon));
  const norm = path.posix.normalize(s).replace(/\/+$/, "");
  const parent = path.posix.dirname(norm);
  return (!norm.startsWith("/") && norm.includes("/")) || isSafeSharedStoragePath(parent) || isSafeTmpPath(parent, ownPkgs);
}

export function isBypassSafeReadOnlyConfigPath(p, ownPkgs) {
  if (typeof p !== "string" || !p.trim() || isDotDot(p) || BYPASS_RO_SECRET_DENY_RE.test(p)) return false;
  const s = p.trim().replace(/\\/g, "/").replace(/\/+$/, "");
  if (s.startsWith("~/")) return BYPASS_RO_HOME_CFG_REL_RE.test(s.slice(2));
  const canon = canonicalizeAndroidShortAlias(s);
  const hm = /^\/data\/(?:user\/\d+|data)\/([^/]+)\/files\/home\/(.+)$/i.exec(canon);
  if (hm) {
    if (!ownPkgs?.size || !ownPkgs.has(hm[1].toLowerCase())) return false;
    if (BYPASS_RO_HOME_CFG_REL_RE.test(hm[2])) return true;
    return hm[2].includes("/") && BYPASS_RO_DIAG_CFG_RE.test(hm[2]) && !ANDROID_INTERNAL_NORM_RE.test(canon);
  }
  const norm = path.posix.normalize(s).replace(/\/+$/, "");
  if (BYPASS_RO_HOME_CFG_REL_RE.test(norm)) return true;
  if (BYPASS_RO_DIAG_CFG_RE.test(norm)) {
    const parent = path.posix.dirname(norm);
    if ((!norm.startsWith("/") && norm.includes("/")) || isSafeSharedStoragePath(parent) || isSafeTmpPath(parent, ownPkgs)) return true;
  }
  return false;
}

export function isSafeSharedStoragePath(p) {
  if (typeof p !== "string" || !p.trim() || isDotDot(p)) return false;
  const norm = path.posix.normalize(p.trim().replace(/\\/g, "/")).replace(/\/+$/, "") || "/";
  return SAFE_SHARED_STORAGE_RE.test(norm) && !SHARED_STORAGE_PRIVATE_RE.test(norm) && !ANDROID_SENSITIVE_SEG_RE.test(norm) && !/(?:^|\/)\.git(?:\/|$)/i.test(norm);
}

export function getSharedStorageRoot(p) {
  if (typeof p !== "string") return "";
  const norm = path.posix.normalize(p.trim().replace(/\\/g, "/")).replace(/\/+$/, "");
  const m = /^(\/(?:sdcard|storage\/(?:emulated\/\d+|self\/primary|[0-9a-f]{4}-[0-9a-f]{4})))(?:\/|$)/i.exec(norm);
  return m ? m[1] : "";
}

export function isSafeTmpPath(p, pkgs) {
  if (typeof p !== "string" || !p.trim() || isDotDot(p)) return false;
  const norm = path.posix.normalize(p.trim().replace(/\\/g, "/")).replace(/\/+$/, "") || "/";
  if (ANDROID_SENSITIVE_SEG_RE.test(norm) || /(?:^|\/)\.git(?:\/|$)/i.test(norm)) return false;
  return isOwnAppTmpPath(norm, pkgs) || /^\/(?:private\/)?tmp(?:\/|$)/.test(norm);
}

export function stripOwnShebangInHeredoc(body, ownPkgs) {
  if (typeof body !== "string" || !body.startsWith("#!") || !ownPkgs?.size) return String(body ?? "");
  const nl = body.indexOf("\n");
  const first = nl < 0 ? body : body.slice(0, nl);
  const m = /^#!\s*(\/data\/(?:user\/\d+|data)\/[^\s]+)/.exec(first);
  if (!m || !isOwnTrustedRuntimeExe(m[1], ownPkgs)) return body;
  return nl < 0 ? "" : body.slice(nl + 1);
}

export function isSafeReadOnlyArchiveInspect(base, args) {
  if (!Array.isArray(args)) return false;
  if (base === "unzip") {
    let roFlag = false, stop = false;
    for (let i = 0; i < args.length; i++) {
      const a = args[i];
      if (!stop && a === "--") { stop = true; continue; }
      if (!stop && a.startsWith("-") && a.length > 1) {
        if (a === "-d" || a.startsWith("-d") || a === "-P" || a.startsWith("-P")) return false;
        if (a.startsWith("-Z")) { roFlag = true; continue; }
        if (/[donufjLP]/.test(a.slice(1))) return false;
        if (/^-[A-Za-z]*[lptv]/.test(a)) roFlag = true;
      }
    }
    return roFlag;
  }
  if (base === "tar") {
    let isList = false, stop = false;
    for (let i = 0; i < args.length; i++) {
      const a = args[i];
      if (!stop && a === "--") { stop = true; continue; }
      if (!stop && a.startsWith("--")) {
        if (a === "--list") { isList = true; continue; }
        if (/^--(?:extract|get|create|append|update|delete|concatenate|catenate|to-command|checkpoint-action|use-compress-program|rsh-command|index-file|info-script|new-volume-script|rmt-command|listed-incremental)(?:=|$)/.test(a)) return false;
        continue;
      }
      if (!stop && (a.startsWith("-") || i === 0)) {
        const flags = a.startsWith("-") ? a.slice(1) : a;
        if (/^[A-Za-z]+$/.test(flags) || a.startsWith("-")) {
          if (/[xcruIAFg]/.test(flags)) return false;
          if (flags.includes("t")) isList = true;
          if (flags.endsWith("f") || flags.endsWith("C")) i++;
        }
      }
    }
    return isList;
  }
  return false;
}

export function canonicalizeAndroidShortAlias(p) {
  const norm = path.posix.normalize(String(p || "")).replace(/\/+$/, "");
  const m = norm && /^(\/data\/(?:user\/\d+|data)\/[^/]+)\/(?:(hom|hm|homelink\d*)|(us|u|usrlink\d*))(\/.*)?$/i.exec(norm);
  return m ? `${m[1]}/files/${m[2] ? "home" : "usr"}${m[4] || ""}` : norm;
}

function sameDirIdentity(a, b) {
  try { const sa = fs.statSync(a), sb = fs.statSync(b); return sa.dev === sb.dev && sa.ino === sb.ino; }
  catch { /* 目录不存在视为不相同 */ return false; }
}

/** 将 /data/(data|user/N)/<pkg>/(hom|hm|homelink*|us|u|usrlink*) 经 inode 核验归一化至 realRoot 根形态 */
export function normalizeAndroidAliasToRoot(absTarget, realRoot) {
  const mT = /^(\/data\/(?:user\/\d+|data)\/([^/]+))(\/.*)?$/.exec(absTarget);
  const mR = /^(\/data\/(?:user\/\d+|data)\/([^/]+))(\/.*)?$/.exec(realRoot);
  if (!mT || !mR || mT[2] !== mR[2]) return absTarget;
  let prefix = mT[1], rest = mT[3] || "";
  if (mT[1] !== mR[1]) { if (!sameDirIdentity(mT[1], mR[1])) return absTarget; prefix = mR[1]; }
  const sm = /^\/(?:(hom|hm|homelink\d*)|(us|u|usrlink\d*))(\/.*)?$/i.exec(rest);
  if (sm) {
    const canonSub = sm[1] ? "files/home" : "files/usr";
    if (!sameDirIdentity(`${mT[1]}/${sm[1] || sm[2]}`, `${mR[1]}/${canonSub}`)) return absTarget;
    rest = `/${canonSub}${sm[3] || ""}`;
  }
  return `${prefix}${rest}`;
}

export function expandAndroidDataAliases(p) {
  const canon = canonicalizeAndroidShortAlias(p);
  if (!canon) return [];
  const u = /^\/data\/user\/(\d+)\/([^/]+)(\/.*)?$/.exec(canon);
  if (u) return u[1] === "0" ? [canon, `/data/data/${u[2]}${u[3] || ""}`] : [canon];
  const d = /^\/data\/data\/([^/]+)(\/.*)?$/.exec(canon);
  return d ? [canon, `/data/user/0/${d[1]}${d[2] || ""}`] : [canon];
}

/** 校验本应用运行时二进制路径在命令中仅作为非写入/调用令牌出现（绝非 > / >> / rm / mv / cp / chmod 等写入目标） */
export function isRuntimeExeSafeInCommand(raw, rtPath) {
  const canonTarget = canonicalizeAndroidShortAlias(rtPath);
  let saw = false;
  for (const seg of collectShellSegments(stripQuotedHeredocBodiesForParsing(raw))) {
    for (let i = 0; i < seg.toks.length; i++) {
      if (i === seg.wrapperPayloadIdx) continue;
      const t = seg.toks[i], canonT = canonicalizeAndroidShortAlias(t);
      if (!t.includes(rtPath) && canonT !== canonTarget) continue;
      saw = true;
      if (isTokenRedirTarget(seg.toks, i) || !((i === seg.hi || (i < seg.hi && !/^[A-Za-z_][A-Za-z0-9_]*=/.test(t)) || (SAFE_INSPECT_CMDS.has(seg.headBase) && !isRgPre(seg.headBase, seg.args))) && canonT === canonTarget)) return false;
    }
  }
  return saw;
}

export function maskBypassSafeReadOnlyConfigs(text, ownPkgs) {
  const s = String(text ?? "");
  if (!s) return "";
  return s.replace(
    /(?:~\/|\/data\/(?:user\/\d+|data)\/|\/(?:sdcard|storage|tmp|private\/tmp)\/)[^\s"'`;|&<>()]+|(?:^|(?<=[\s"'=(,]))(?:\.?\/)?(?:[\w.-]+\/)*ccapp-(?:settings|project-trust|session-seals)\.json(?=$|[\s"'`),;|&<>])/gi,
    (m) => (isBypassSafeReadOnlyConfigPath(m, ownPkgs) ? "OWN_RO_CFG" : m),
  );
}

export const formatCommandArgv = (command) => (!Array.isArray(command) ? String(command ?? "") : command.map((item) => {
  const s = String(item ?? "");
  return !s ? "''" : (/[\s"'\\|;&<>`$*?\[\]{}()]/.test(s) ? `'${s.replace(/'/g, "'\\''")}'` : s);
}).join(" "));

/** 将受信任系统 shell (/bin/sh, /system/bin/sh, env) 及本应用运行时可执行文件 argv[0] 归一化为基名 */
export function normalizeTrustedRuntimeCommand(command, opts = {}) {
  const ownPkgs = collectOwnRuntimePkgs(opts);
  const matchExe = (p) => {
    if (typeof p !== "string" || !p || p.includes("..")) return "";
    const sm = TRUSTED_SYS_EXE_RE.exec(p); if (sm) return sm[1];
    const m = TRUSTED_RT_EXE_RE.exec(p); return m && ownPkgs.has(m[1].toLowerCase()) && m[2] !== "." && m[2] !== ".." ? m[2] : "";
  };
  if (Array.isArray(command)) { const base = typeof command[0] === "string" ? matchExe(command[0]) : ""; return formatCommandArgv(base ? [base, ...command.slice(1)] : command); }
  const raw = String(command ?? ""), m = LEADING_RT_TOK_RE.exec(raw), base = m ? matchExe(m[2] || m[3] || m[4] || "") : "";
  return base ? `${m[1]}${base}${raw.slice(m[0].length)}` : raw;
}

const escRe = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");

const SAFE_USR_ASSET_LOADER_RE = /(?:^|\.)(?:TTFont|FreeType|Face|truetype|registerFont|FontProperties|add_font|load_font|Magic|exists|isfile|stat|lstat|print|len)$/i;

/** 检查只读静态资产路径（或绑定变量/间接函数实参）是否在文本中被直接或间接作为写/删/改权调用目标 */
export function isRoUsrAssetDirectlyTargetedInStr(str, assetPath) {
  if (!str || !assetPath) return false;
  const esc = escRe(assetPath);
  if (new RegExp(`(?:>>?|\\btee\\s+(?:-[A-Za-z]+\\s+)*)['"]?${esc}['"]?`, "i").test(str)) return true;
  const targets = [esc];
  const varRe = new RegExp(`(?:^|[\\s;{("'])(?:(?:const|let|var|my|local)\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*([^;\\r\\n]{0,80})['"\`]${esc}['"\`]`, "g");
  const boundVars = [];
  for (const vm of str.matchAll(varRe)) {
    const rhsHead = vm[2].replace(/\s*\([^()]*$/, "").trim();
    if (!rhsHead || !SAFE_USR_ASSET_LOADER_RE.test(rhsHead)) { boundVars.push(vm[1]); targets.push(`\\b${escRe(vm[1])}\\b`); }
  }
  const mutCallHead = "(?:writeFile|writeFileSync|appendFile|appendFileSync|outputFile|createWriteStream|file_put_contents|unlink|unlinkSync|remove|fs\\.promises\\.rm|promises\\.rm|fs\\.rm|rmSync|rmdir|rmdirSync|rename|renameSync|replace|chmod|chmodSync|chown|chownSync|truncate|truncateSync|symlink|symlinkSync|link|linkSync|copyFile|copyFileSync|cp|cpSync|fs\\.promises\\.cp|promises\\.cp|shutil\\.[A-Za-z_]+|io\\.FileIO|FileIO|os\\.(?:remove|unlink|rename|replace|chmod|chown|rmdir|truncate|ftruncate|mknod|mkfifo|utime|open))";
  for (const t of targets) {
    if (new RegExp(`\\bopen(?:Sync)?\\s*\\([^,)]{0,160}${t}[^,)]{0,80},\\s*(?!${OPEN_SAFE_MODE_SRC}(?=\\s*[,)])|${OPEN_SAFE_KWARG_SRC})`, "i").test(str)) return true;
    if (new RegExp(`\\bopen(?:Sync)?\\s*\\([^)]{0,240}${t}[^)]{0,240}\\bmode\\s*=\\s*(?!['"](?:r[btU]?|[bt]r)['"](?=\\s*[,)]))`, "i").test(str)) return true;
    if (new RegExp(`\\bopen(?:Sync)?\\s*\\(\\s*['"][rwbtxaU+]{0,3}[wa+x][rwbtxaU+]{0,3}['"]\\s*,[^)]{0,160}${t}`, "i").test(str)) return true;
    if (new RegExp(`(?:(?:[A-Za-z_]\\w*\\.)*Path\\s*\\([^)]{0,120}${t}[^)]{0,60}\\)|${t})\\s*\\.\\s*(?:write_|unlink|chmod|rename|replace|rmdir|mkdir|touch|symlink_to|hardlink_to|open\\s*\\(\\s*(?:['"][rwbtxaU+]{0,3}[wa+x]|[^)]{0,160}\\bmode\\s*=\\s*(?!['"](?:r[btU]?|[bt]r)['"])))`, "i").test(str)) return true;
    if (new RegExp(`\\b${mutCallHead}\\s*\\([^)]{0,240}${t}`, "i").test(str)) return true;
  }
  if (INTERP_WRITE_OP_RE.test(str) || INTERP_MUTATE_STRICT_RE.test(str)) {
    const callRe = new RegExp(`([A-Za-z_][A-Za-z0-9_.]*)\\s*\\([^()\\r\\n]{0,160}['"\`]${esc}['"\`]`, "g");
    for (const cm of str.matchAll(callRe)) if (!SAFE_USR_ASSET_LOADER_RE.test(cm[1])) return true;
    for (const v of boundVars) {
      const vCallRe = new RegExp(`([A-Za-z_][A-Za-z0-9_.]*)\\s*\\([^()\\r\\n]{0,160}\\b${escRe(v)}\\b`, "g");
      for (const cm of str.matchAll(vCallRe)) if (!SAFE_USR_ASSET_LOADER_RE.test(cm[1])) return true;
    }
    const hasNonLitMutTarget = /\b(?:open(?:Sync)?|writeFile(?:Sync)?|appendFile(?:Sync)?|unlink(?:Sync)?|rm(?:Sync)?|cp(?:Sync)?|copyFile(?:Sync)?|rename(?:Sync)?|chmod(?:Sync)?|truncate(?:Sync)?|FileIO)\s*\(\s*(?!['"`])|\bPath\s*\(\s*(?!['"`])[^)\r\n]{1,80}\)\s*\.\s*(?:write_|unlink|chmod|rename|replace|touch|open)/i.test(str);
    if (hasNonLitMutTarget) {
      const rest = str.replace(varRe, " ").replace(/(?:\b[A-Za-z_]\w*\.)*\b(?:TTFont|FreeType|Face|truetype|registerFont|FontProperties|add_font|load_font|Magic|exists|isfile|stat|lstat|print|len)\s*\([^()\r\n]{0,160}\)/gi, " ");
      if (rest.includes(assetPath) || boundVars.some((v) => new RegExp(`\\b${escRe(v)}\\b`).test(rest))) return true;
    }
  }
  return false;
}

export const hasSortOutputFlag = (args) => Array.isArray(args) && args.some((a) => a === "-o" || a === "--output" || a.startsWith("--output=") || (!a.startsWith("--") && /^-[A-Za-z]*o/.test(a)));

/** 严格校验解释器段是否为内联执行（-c/-e/--eval，可选是否允许 heredoc -；绝不允许脚本文件如 python3 evil.py 或 perl -i） */
export function isInlineInterpreterSeg(seg, allowHeredoc = true) {
  const hb = seg.headBase;
  if (!INTERP_WRITE_CMDS.has(hb) || hb === "sqlite3") return false;
  const hasHere = allowHeredoc && seg.rawToks.some((t) => t.includes("<<"));
  const args = [];
  for (let k = seg.hi + 1; k < seg.toks.length; k++) {
    if (k === seg.wrapperPayloadIdx) continue;
    const nt = seg.toks[k];
    if (/^\d*(?:>\||&?>>?|<>|<<-?|<<<|<)$/.test(nt)) { k++; continue; }
    if (!/^\d*(?:>\||&?>>?|<>|<<-?|<<<|<)/.test(nt)) args.push(nt);
  }
  if (hb === "deno") return args[0] === "eval";
  if (hb === "awk" || hb === "gawk" || hb === "mawk") {
    for (let i = 0; i < args.length; i++) {
      const a = args[i];
      if (a === "--") break;
      if (/^(?:-[fi]|--(?:file|include)(?:=|$))$/.test(a) || (!a.startsWith("--") && /^-[A-Za-z]*[fi]/.test(a))) return false;
      if (a === "-F" || a === "-v") i++;
    }
    return !args.some((a) => /[>|]/.test(a));
  }
  if (hb === "python" || hb === "python3" || hb === "php" || hb === "lua") {
    for (let i = 0; i < args.length; i++) {
      const a = args[i];
      if (a === "-" || a === "--") break;
      if (hb === "python" || hb === "python3") {
        const cm = !a.startsWith("--") && /^-[A-Za-z]*?([cm])/.exec(a);
        if (cm) return cm[1] === "c";
        if (a === "-W" || a === "-X" || a === "--check-hash-based-pycs") { i++; continue; }
      } else if (hb === "php") {
        if (a === "-f" || a === "--file" || a.startsWith("--file=")) return false;
        if (a === "-r") return true;
      } else {
        if (a === "-l") return false;
        if (a === "-e" || (!a.startsWith("--") && /^-[A-Za-z]*e/.test(a))) return true;
      }
      if (!a.startsWith("-")) return false;
    }
    return hasHere;
  }
  const isNode = hb === "node" || hb === "bun";
  const deny = isNode ? /^(?:-r|--(?:require|import|loader|experimental-loader|preload)(?:=|$))/ : /^(?:-[iMmr]|--in-place(?:=|$))/;
  const valInl = isNode ? /^(?:-[ep]|--(?:eval|print))$/ : (hb === "perl" ? /^-[eE]$/ : /^-e$/);
  const attInl = isNode ? /^-[A-Za-z]*[ep]/ : (hb === "perl" ? /^-[A-Za-z]*[eE]/ : /^-[A-Za-z]*e/);
  let sawInline = false;
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === "-" || a === "--") break;
    if (deny.test(a) || (!isNode && !a.startsWith("--") && /^-[A-Za-z]*[iMmr]/.test(a))) return false;
    if (valInl.test(a)) { sawInline = true; i++; continue; }
    if ((isNode && /^--(?:eval|print)=/.test(a)) || (!a.startsWith("--") && attInl.test(a))) { sawInline = true; continue; }
    if (!a.startsWith("-")) return sawInline;
  }
  return sawInline || hasHere;
}

const isDangerousSegPrefix = (seg) => seg.toks.slice(0, seg.hi).some((t) => DANGEROUS_ENV_ASSIGN_RE.test(t) || /^(?:xargs|parallel|eval)$/.test(path.posix.basename(t).toLowerCase()));
const isCurlWgetNonOutputTok = (toks, i, t) => !((i > 0 && /^(?:-o|--output|-O|--output-document|-P|--directory-prefix|-D|--dump-header|-c|--cookie-jar|--output-dir|-a|--append-output)$/.test(toks[i - 1])) || /^(?:--(?:output|output-document|directory-prefix|dump-header|cookie-jar|output-dir|output-file|append-output)=|-[A-Za-z]*[oOP])/.test(t));

export function createBypassPolicyHelpers({ hasSensitiveWrite, isSafeReadOnlyFind, isSafeReadOnlySed, extractUnquotedRedirectInfo, parseCmdOperands, isSafeDiagZipBuilderBody = null }) {
  const isReadOnlyBasicHead = (hb, args) => (!isRgPre(hb, args) && RO_OWN_WS_CMDS.has(hb)) || isSafeReadOnlyFind(hb, args) || isSafeReadOnlySed(hb, args) || isSafeReadOnlyArchiveInspect(hb, args) || (hb === "sort" && !hasSortOutputFlag(args));
  const isReadOnlyGit = (args) => { const gi = parseGitCliInfo(args); return READ_ONLY_GIT.has(gi.sub) && !gi.hasOutput && !gi.dangerousCfg && !gi.isWrapper; };

  /** 校验本应用 files/usr 路径仅用于白名单安全环境变量赋值、受信任运行时调用或只读检查/读取 */
  function isOwnUsrReadOrEnvSafeInCommand(raw, usrPath, ownPkgs) {
    if (!ownPkgs?.size || !isOwnAppUsrPath(usrPath, ownPkgs) || hasSensitiveWrite(raw, ownPkgs)) return false;
    const canonTarget = canonicalizeAndroidShortAlias(usrPath);
    const segs = collectShellSegments(stripQuotedHeredocBodiesForParsing(raw));
    let saw = false;
    for (const seg of segs) {
      const hb = seg.headBase;
      const isAssignCmd = /^(?:export|declare|typeset|local|readonly)$/.test(hb);
      for (let i = 0; i < seg.toks.length; i++) {
        if (i === seg.wrapperPayloadIdx) continue;
        const t = seg.toks[i], eq = t.indexOf("="), rhs = eq > 0 ? t.slice(eq + 1) : t;
        const canonT = canonicalizeAndroidShortAlias(rhs);
        if (!t.includes(usrPath) && !t.includes(canonTarget) && canonT !== canonTarget) continue;
        saw = true;
        if (isTokenRedirTarget(seg.toks, i) || isDangerousSegPrefix(seg)) return false;
        if (i < seg.hi || isAssignCmd) { if (!/^[A-Za-z_][A-Za-z0-9_]*=/.test(t) || DANGEROUS_ENV_ASSIGN_RE.test(t)) return false; continue; }
        if (i === seg.hi) { if (!isOwnTrustedRuntimeExe(canonTarget, ownPkgs)) return false; continue; }
        if (!hb || hb.includes("{")) return false;
        if (isReadOnlyBasicHead(hb, seg.args) || (hb === "git" && isReadOnlyGit(seg.args))) continue;
        if ((hb === "curl" || hb === "wget") && isCurlWgetNonOutputTok(seg.toks, i, t)) continue;
        if (DEST_WRITE_CMDS.has(hb)) {
          const vf = hb === "rsync"
            ? new Set(["-e", "--rsh", "--exclude", "--include", "--log-file", "--backup-dir", "--temp-dir", "-T"])
            : new Set(["-S", "--suffix", "-m", "-o", "-g", "--backup", "--context"]);
          const { pos, flagVals, targetDir } = parseCmdOperands(seg.args, vf, hb !== "rsync");
          const hitUsr = (v) => Boolean(v && (v.includes(usrPath) || v.includes(canonTarget) || canonicalizeAndroidShortAlias(v) === canonTarget));
          if (hb === "rsync" && flagVals.some(([k, v]) => /^(?:--log-file|--backup-dir|--temp-dir|-T)$/.test(k) && hitUsr(v))) return false;
          if (hitUsr(targetDir) || pos.length < 2 || hitUsr(pos[pos.length - 1])) return false;
          continue;
        }
        if (INTERP_WRITE_CMDS.has(hb) && hb !== "sqlite3") {
          const isNoInPlace = !((hb === "perl" || hb === "ruby") && seg.args.some((a) => a === "-i" || a === "--in-place" || a.startsWith("--in-place=") || (!a.startsWith("--") && /^-[A-Za-z]*i/.test(a))));
          const roAssetOk = isNoInPlace && isOwnReadOnlyUsrAssetPath(usrPath, ownPkgs) && !isRoUsrAssetDirectlyTargetedInStr(raw, usrPath);
          const inlineRoOk = isInlineInterpreterSeg(seg) && !INTERP_MUTATE_STRICT_RE.test(raw);
          if (roAssetOk || inlineRoOk) continue;
        }
        return false;
      }
    }
    if (!saw && isOwnReadOnlyUsrAssetPath(usrPath, ownPkgs) && !isRoUsrAssetDirectlyTargetedInStr(raw, usrPath)) {
      const body = extractHeredocBodies(raw);
      if (body && (body.includes(usrPath) || body.includes(canonTarget))) {
        return segs.some((s) => INTERP_WRITE_CMDS.has(s.headBase) && s.headBase !== "sqlite3");
      }
    }
    return saw;
  }

  const isSafeCdSeg = (seg, ownPkgs) => {
    if (seg.headBase !== "cd" || seg.prevOp === "(" || seg.nextOp === ")") return false;
    const pos = seg.args.filter((a) => a && a !== "--" && !a.startsWith("-"));
    if (pos.length !== 1) return false;
    const d = pos[0];
    if (isDotDot(d) || /[$`*?\[\]{}\x00-\x1F\x7F]/.test(d) || ANDROID_INTERNAL_NORM_RE.test(d) || ANDROID_SENSITIVE_SEG_RE.test(d)) return false;
    return isSafeTmpPath(d, ownPkgs) || isSafeSharedStoragePath(d) || (!d.startsWith("/") && !d.startsWith("~"));
  };

  /** 校验整条命令均为只读文件/归档检查（无写重定向、无危险前缀、无写命令），用于跨工作区只读本应用 workspace */
  function isSafeReadOnlyCommandForOwnWs(raw, ownPkgs) {
    const s = stripSafeHeredocBodies(String(raw ?? "")).trim();
    if (!s || hasSensitiveWrite(s, ownPkgs)) return false;
    const parseStr = stripQuotedHeredocBodiesForParsing(s);
    if (tokenizeShell(parseStr) === null) return false;
    const segs = collectShellSegments(parseStr);
    if (!segs.length) return false;
    for (const seg of segs) {
      if (isDangerousSegPrefix(seg) || extractUnquotedRedirectInfo(seg.rawToks, seg.wrapperPayloadIdx).hasWriteRedirect) return false;
      const hb = seg.headBase;
      if (SEG_SHELL_CMDS.has(hb) && seg.wrapperPayloadIdx >= 0) continue;
      if (isSafeCdSeg(seg, ownPkgs)) continue;
      if (!isReadOnlyBasicHead(hb, seg.args)) return false;
    }
    return true;
  }

  const HOME_CFG_STRICT_RE = /(?:^|[\/\s"'=~@<>:])(?:\.codex\/(?:rules|skills|prompts|commands|AGENTS(?:\.override)?\.md)|\.(?:bashrc|bash_profile|bash_login|profile|zshrc|zprofile|zshenv|inputrc))/i;
  const hasUnsafeInterpImportForHomeCfg = (s) => /\b(?:require|import)\s*\(/.test(s)
    || [...s.matchAll(/\b(?:import|from)\s+([A-Za-z0-9_.]+)/g)].some((m) => !/^(?:json|sys|re|os\.path)$/.test(m[1]));

  /** 校验整条命令在 bypass 模式下仅为纯只读检查/读取（解释器仅限严格内联非 heredoc 且无任何写/动态派发） */
  function isPureReadOnlyBypassCommand(raw, ownPkgs) {
    if (isSafeReadOnlyCommandForOwnWs(raw, ownPkgs)) return true;
    const s = stripSafeHeredocBodies(String(raw ?? "")).trim();
    if (!s || hasSensitiveWrite(s, ownPkgs) || INTERP_MUTATE_STRICT_RE.test(s)) return false;
    const parseStr = stripQuotedHeredocBodiesForParsing(s);
    if (tokenizeShell(parseStr) === null) return false;
    const segs = collectShellSegments(parseStr);
    if (!segs.length) return false;
    let sawInterp = false, sawNonPyInterp = false;
    for (const seg of segs) {
      if (isDangerousSegPrefix(seg) || extractUnquotedRedirectInfo(seg.rawToks, seg.wrapperPayloadIdx).hasWriteRedirect) return false;
      const hb = seg.headBase;
      if (SEG_SHELL_CMDS.has(hb) && seg.wrapperPayloadIdx >= 0) continue;
      if (isSafeCdSeg(seg, ownPkgs)) continue;
      if (INTERP_WRITE_CMDS.has(hb)) {
        if (!isInlineInterpreterSeg(seg, false) || (/^(?:awk|gawk|mawk)$/.test(hb) && />>?/.test(seg.args.join(" "))) || (hb === "perl" && /\b(?:open|sysopen)\b/i.test(seg.args.join(" ")))) return false;
        sawInterp = true;
        if (hb !== "python" && hb !== "python3") sawNonPyInterp = true;
        continue;
      }
      if (!isReadOnlyBasicHead(hb, seg.args)) return false;
    }
    if (sawInterp && (/\bchdir\s*\(/i.test(s) || (HOME_CFG_STRICT_RE.test(s) && (sawNonPyInterp || hasUnsafeInterpImportForHomeCfg(s))))) return false;
    return true;
  }

  /** 在 bypass 非纯只读链（如 unzip -d /tmp/diag && cat /tmp/diag/ccapp-settings.json 或 cd /tmp/diag && cat ccapp-settings.json）中精准脱敏只读段里的安全诊断配置副本 */
  function maskSafeDiagReadInBypassCommand(raw, text, ownPkgs) {
    const src = String(text ?? ""), diagSubRe = /ccapp-(?:settings|project-trust|session-seals)\.json/i;
    if (!src || !diagSubRe.test(src) || hasSensitiveWrite(raw, ownPkgs, { allowDiagZipBuilder: true })) return src;
    const rawStr = String(raw ?? ""), hereBody = extractHeredocBodies(rawStr);
    if (hereBody && diagSubRe.test(hereBody) && !(typeof isSafeDiagZipBuilderBody === "function" && isSafeDiagZipBuilderBody(hereBody))) return src;
    const segs = collectShellSegments(stripQuotedHeredocBodiesForParsing(rawStr));
    if (!segs.length) return src;
    const safeTokens = new Set(), unsafeTokens = new Set();
    let curCd = "";
    for (const seg of segs) {
      if (/^(?:\||\|\||&|\(|\))$/.test(seg.prevOp || "")) curCd = "";
      const hb = seg.headBase;
      if (SEG_SHELL_CMDS.has(hb) && seg.wrapperPayloadIdx >= 0) continue;
      if (hb === "cd") {
        curCd = (seg.nextOp !== ")" && seg.nextOp !== "(" && isSafeCdSeg(seg, ownPkgs)) ? (seg.args.find((a) => a && a !== "--" && !a.startsWith("-")) || "") : "";
        continue;
      }
      const redir = extractUnquotedRedirectInfo(seg.rawToks, seg.wrapperPayloadIdx);
      const segRo = !isDangerousSegPrefix(seg) && !redir.hasWriteRedirect && isReadOnlyBasicHead(hb, seg.args);
      for (let i = seg.hi + 1; i < seg.toks.length; i++) {
        if (i === seg.wrapperPayloadIdx) continue;
        const t = seg.toks[i];
        if (!segRo && diagSubRe.test(t)) {
          if ((hb === "python" || hb === "python3") && seg.toks[i - 1] === "-c" && typeof isSafeDiagZipBuilderBody === "function" && isSafeDiagZipBuilderBody(t)) continue;
          return src;
        }
        if (!BYPASS_RO_DIAG_CFG_RE.test(t)) continue;
        if (!segRo || isTokenRedirTarget(seg.toks, i) || isDotDot(t) || BYPASS_RO_SECRET_DENY_RE.test(t)) { unsafeTokens.add(t); continue; }
        const eff = (!t.includes("/") && curCd) ? path.posix.join(curCd, t) : t;
        if (isBypassDiagCopyPath(eff, ownPkgs)) safeTokens.add(t); else unsafeTokens.add(t);
      }
      if (seg.nextOp === ")" || seg.nextOp === "(") curCd = "";
    }
    let out = src;
    for (const t of safeTokens) {
      if (!unsafeTokens.has(t)) out = out.replace(new RegExp(`(?<=^|[\\s"'=(,])${escRe(t)}(?=$|[\\s"'\x60),;|&<>])`, "g"), "OWN_RO_CFG");
    }
    return out;
  }

  /** 校验本应用默认工作区路径在命令全部段中仅作为白名单只读输入/解包源/复制源出现 */
  function isOwnWsReadOnlyTargetInCommand(raw, wsPath, ownPkgs) {
    if (!ownPkgs?.size || !wsPath || isDotDot(wsPath) || hasSensitiveWrite(raw, ownPkgs)) return false;
    const canonTarget = canonicalizeAndroidShortAlias(wsPath);
    const targetAliases = new Set(expandAndroidDataAliases(canonTarget));
    const matchesTarget = (tok) => {
      if (!tok) return false;
      if (tok.includes(wsPath) || tok.includes(canonTarget)) return true;
      const ct = canonicalizeAndroidShortAlias(tok);
      return targetAliases.has(ct) || [...targetAliases].some((a) => tok.includes(a));
    };
    let saw = false;
    for (const seg of collectShellSegments(stripQuotedHeredocBodiesForParsing(raw))) {
      const hb = seg.headBase;
      for (let i = 0; i < seg.toks.length; i++) {
        if (i === seg.wrapperPayloadIdx) continue;
        const t = seg.toks[i];
        if (!matchesTarget(t)) continue;
        saw = true;
        if (isTokenRedirTarget(seg.toks, i) || i === seg.hi || isDangerousSegPrefix(seg) || !hb || hb.includes("{")) return false;
        if (isReadOnlyBasicHead(hb, seg.args) || (hb === "git" && isReadOnlyGit(seg.args))) continue;
        if ((hb === "curl" || hb === "wget") && isCurlWgetNonOutputTok(seg.toks, i, t)) continue;
        if (hb === "unzip") {
          const hasPass = seg.args.some((a) => a === "-P" || a.startsWith("-P"));
          const isDest = (i > 0 && seg.toks[i - 1] === "-d") || (t.startsWith("-d") && t.length > 2);
          if (!hasPass && !isDest) continue;
          return false;
        }
        if (hb === "tar") {
          const hasExtract = seg.args.some((a, idx) => a === "--extract" || /^-[A-Za-z]*x/.test(a) || (idx === 0 && /^[a-z]*x[a-z]*$/.test(a)));
          const hasDanger = seg.args.some((a, idx) => /^--(?:create|append|update|delete|concatenate|catenate|to-command|checkpoint-action|use-compress-program|rsh-command|index-file|info-script|new-volume-script|rmt-command|listed-incremental)(?:=|$)/.test(a)
            || (!a.startsWith("--") && /^-[A-Za-z]*[cruIAFg]/.test(a)) || (idx === 0 && /^[a-z]*[cruIAFg][a-z]*$/.test(a)));
          const isCFlag = (i > 0 && (seg.toks[i - 1] === "-C" || seg.toks[i - 1] === "--directory"))
            || t.startsWith("--directory=") || (t.startsWith("-C") && t.length > 2) || (!t.startsWith("--") && /^-[A-Za-z]*C.+/.test(t));
          if (hasExtract && !hasDanger && !isCFlag) continue;
          return false;
        }
        if (DEST_WRITE_CMDS.has(hb)) {
          const vf = hb === "rsync"
            ? new Set(["-e", "--rsh", "--exclude", "--include", "--log-file", "--backup-dir", "--temp-dir", "-T"])
            : new Set(["-S", "--suffix", "-m", "-o", "-g", "--backup", "--context"]);
          const { pos, flagVals, targetDir } = parseCmdOperands(seg.args, vf, hb !== "rsync");
          if (hb === "rsync" && flagVals.some(([k, v]) => /^(?:--log-file|--backup-dir|--temp-dir|-T)$/.test(k) && matchesTarget(v))) return false;
          if ((targetDir && matchesTarget(targetDir)) || pos.length < 2 || matchesTarget(pos[pos.length - 1])) return false;
          continue;
        }
        if (INTERP_WRITE_CMDS.has(hb) && isInlineInterpreterSeg(seg, false) && !INTERP_MUTATE_STRICT_RE.test(raw) && !(/^(?:awk|gawk|mawk)$/.test(hb) && />>?/.test(raw)) && !(hb === "perl" && /\b(?:open|sysopen)\b/i.test(raw))) continue;
        return false;
      }
    }
    return saw;
  }

  return { isOwnUsrReadOrEnvSafeInCommand, isSafeReadOnlyCommandForOwnWs, isPureReadOnlyBypassCommand, isOwnWsReadOnlyTargetInCommand, maskSafeDiagReadInBypassCommand };
}
