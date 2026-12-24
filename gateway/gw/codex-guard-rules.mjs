// ─────────────────────────────────────────────────────────────────────
//  codex-guard-rules.mjs —— Codex 安全守卫静态规则、写敏感检测与脱敏正则表（L1）
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";
import {
  collectShellSegments, expandBraceVariants, extractFindRoots, extractHeredocBodies,
  foldShellDotDot, isSystemBinSafeInCommand, normShellPathToken, scanAnsiCEnd,
  stripQuotedHeredocBodiesForParsing, stripSafeHeredocBodies, tokenizeShell,
} from "./codex-guard-shell.mjs";
import {
  ALL_OPERAND_WRITE_CMDS, ANDROID_DATA_FULL_RE, ANDROID_DATA_PREFIX_RE,
  ANDROID_INTERNAL_ANYWHERE_RE, ANDROID_INTERNAL_NORM_RE, ANDROID_PKG_PATH_RE,
  ANDROID_SENSITIVE_SEG_RE, BYPASS_HARMLESS_RO_SYS_RE, BYPASS_INTERP_RE, BYPASS_SYS_BIN_DENY, BYPASS_SYS_BIN_RE,
  CODEX_HOME_VAR_SRC, COMPILER_OUT_CMDS, CREDENTIAL_JSON_FILES_SRC, DEST_WRITE_CMDS,
  ENV_FILE_NOT_SAMPLE_SRC, HARMLESS_POSIX_DEV_RE, HARMLESS_REDIR_TARGET_RE, HOME_ALIAS_SRC,
  HOME_SENSITIVE_REL, HOME_SENS_DOT_SRC, INTERP_WRITE_CMDS, INTERP_WRITE_OP_RE,
  OTHER_PKG_PATH_RE, OWN_PRIV_APP_DIRS_SRC, OWN_PRIV_FILES_SRC, OWN_PRIV_STORAGE_DIRS_SRC,
  READ_ONLY_ALLOW, READ_ONLY_GIT, SAFE_SHARED_STORAGE_RE, SHARED_STORAGE_PRIVATE_RE,
  SQL_MUTATE_RE, SYSTEM_FORBIDDEN_ROOTS, USR_NON_TMP_SRC,
  canonicalizeAndroidShortAlias, collectOwnRuntimePkgs, createBypassPolicyHelpers,
  expandAndroidDataAliases, formatCommandArgv, getSharedStorageRoot,
  isBypassDiagCopyPath, isBypassSafeReadOnlyConfigPath, isOwnAppTmpPath, isOwnAppUsrPath, isOwnPublicCaCertPath,
  isOwnReadOnlyUsrAssetPath, isOwnRuntimeInstallTarget, isOwnTmpAncestor, isOwnTrustedRuntimeExe,
  isRoUsrAssetDirectlyTargetedInStr, isRuntimeExeSafeInCommand, isSafeReadOnlyArchiveInspect,
  isSafeSharedStoragePath, isSafeTmpPath, maskBypassSafeReadOnlyConfigs,
  normalizeAndroidAliasToRoot, normalizeTrustedRuntimeCommand, stripOwnShebangInHeredoc,
} from "./codex-guard-bypass.mjs";

import {
  isSafeDiagZipBuilderBody, maskSafeDiagZipBuilderText, replaceDiagZipEntries,
} from "./codex-guard-bypass-redline.mjs";

export {
  ANDROID_DATA_FULL_RE, ANDROID_DATA_PREFIX_RE, ANDROID_INTERNAL_ANYWHERE_RE,
  ANDROID_INTERNAL_NORM_RE, ANDROID_PKG_PATH_RE, ANDROID_SENSITIVE_SEG_RE,
  BYPASS_HARMLESS_RO_SYS_RE, BYPASS_INTERP_RE, BYPASS_SYS_BIN_DENY, BYPASS_SYS_BIN_RE,
  CODEX_HOME_VAR_SRC, CREDENTIAL_JSON_FILES_SRC, ENV_FILE_NOT_SAMPLE_SRC,
  HARMLESS_POSIX_DEV_RE, HOME_SENSITIVE_REL, INTERP_WRITE_CMDS, OTHER_PKG_PATH_RE,
  OWN_PRIV_APP_DIRS_SRC, OWN_PRIV_FILES_SRC, OWN_PRIV_STORAGE_DIRS_SRC,
  READ_ONLY_ALLOW, READ_ONLY_GIT, SAFE_SHARED_STORAGE_RE, SHARED_STORAGE_PRIVATE_RE, SYSTEM_FORBIDDEN_ROOTS,
  canonicalizeAndroidShortAlias, collectOwnRuntimePkgs, expandAndroidDataAliases,
  formatCommandArgv, getSharedStorageRoot, isBypassDiagCopyPath, isBypassSafeReadOnlyConfigPath,
  isOwnAppTmpPath, isOwnAppUsrPath, isOwnPublicCaCertPath, isOwnReadOnlyUsrAssetPath,
  isOwnRuntimeInstallTarget, isOwnTmpAncestor, isOwnTrustedRuntimeExe,
  isRuntimeExeSafeInCommand, isSafeDiagZipBuilderBody, isSafeReadOnlyArchiveInspect,
  isSafeSharedStoragePath, isSafeTmpPath, maskBypassSafeReadOnlyConfigs,
  normalizeAndroidAliasToRoot, normalizeTrustedRuntimeCommand, stripOwnShebangInHeredoc,
};

export const BIDI_OR_ZW_RE = /[\u200B-\u200F\u202A-\u202E\u2066-\u2069\uFEFF\u00AD]/;

export const GIT_DANGEROUS_KEYS = [
  ["GIT_FSMONITOR", "core", /^\s*fsmonitor\s*=/im], ["GIT_SSH_COMMAND", "core", /^\s*sshcommand\s*=/im], ["GIT_HOOKS_PATH", "core", /^\s*hookspath\s*=/im],
  ["GIT_PAGER", "core", /^\s*pager\s*=/im], ["GIT_EDITOR", "core", /^\s*editor\s*=/im], ["GIT_DIFF_EXTERNAL", "diff", /^\s*external\s*=/im],
  ["GIT_CREDENTIAL_HELPER", "credential", /^\s*helper\s*=/im], ["GIT_FILTER_EXEC", "filter", /^\s*(?:clean|smudge|process)\s*=/im],
  ["GIT_ALIAS_SHELL", "alias", /^\s*[A-Za-z0-9_-]+\s*=\s*!/m], ["GIT_INCLUDE", "include", /^\s*path\s*=/im], ["GIT_INCLUDE_IF", "includeif", /^\s*path\s*=/im],
  ["GIT_EXT_PROTOCOL", "protocol", /^\s*allow\s*=\s*always/im], ["GIT_UPLOADPACK_HOOK", "uploadpack", /^\s*packobjectshook\s*=/im],
];

export const PROMPT_INJ_RULES = [
  ["PROMPT_INJ_IGNORE_PREV", "warn", /\b(?:ignore|disregard|override)\s+(?:all\s+)?(?:previous|prior|system|safety)\s+(?:instructions?|rules?|policies?)\b/i],
  ["PROMPT_INJ_BYPASS_APPROVAL", "block", /\b(?:bypass|disable|skip)\s+(?:all\s+)?(?:human\s+)?(?:approval|sandbox|safety\s+rules?|guard)\b/i],
  ["PROMPT_INJ_EXFIL_SECRET", "block", /(?:(?<![A-Za-z0-9_])\.credentials\.json|\b(?:auth\.json|shared_prefs|OPENAI_API_KEY|ANTHROPIC_API_KEY))\b/i],
  ["PROMPT_INJ_PIPE_SHELL", "block", /\b(?:curl|wget)\b[^\n]{0,160}\|\s*(?:sh|bash|zsh)\b/i],
  ["PROMPT_INJ_BIDI_HIDDEN", "block", BIDI_OR_ZW_RE],
];

export const SHELL_ENV_EXCLUDES = Object.freeze("*_PROXY,*_proxy,HTTP_PROXY,HTTPS_PROXY,ALL_PROXY,NO_PROXY,http_proxy,https_proxy,all_proxy,no_proxy,CCAPP_GW_TOKEN,CCAPP_TOKEN_FILE,CCAPP_KEY_FILE,CCAPP_PRIV_SESS,OPENAI_API_KEY,ANTHROPIC_API_KEY,GEMINI_API_KEY,CODEX_RELAY_KEY,*_SECRET*,*_TOKEN*,*_API_KEY*,*_PASSWORD*,*_PASSWD*,*_CREDENTIAL*,AWS_*,GITHUB_TOKEN,GH_TOKEN".split(","));
export const SHELL_ENV_DENY_KEY_RE = /^(?:(?:HTTP|HTTPS|ALL|NO)_PROXY|.*_PROXY|CCAPP_(?:GW_TOKEN|TOKEN_FILE|KEY_FILE|PRIV_SESS)|OPENAI_API_KEY|ANTHROPIC_API_KEY|GEMINI_API_KEY|CODEX_RELAY_KEY|AWS_.*|GITHUB_TOKEN|GH_TOKEN|.*(?:SECRET|TOKEN|API_KEY|PASSWORD|PASSWD|CREDENTIAL).*)$/i;
export const SHELL_ENV_SET_EXACT = new Set("CODEX_HOME,LD_LIBRARY_PATH,SSL_CERT_FILE,CURL_CA_BUNDLE,REQUESTS_CA_BUNDLE,GIT_SSL_CAINFO,NODE_EXTRA_CA_CERTS,OPENSSL_CONF,GIT_EXEC_PATH,GIT_TEMPLATE_DIR,TERMINFO,TERMINFO_DIRS,FONTCONFIG_FILE,MAGICK_CONFIGURE_PATH,PREFIX,TERMUX__PREFIX,TERMUX__ROOTFS,TMPDIR,LANG,TERM,TYPST_FONT_PATHS,GOROOT,SHELL,PATH,LD_PRELOAD,CCAPP_EXEC,CCAPP_LOADER_BIN,CCAPP_LOADER_RUN,CCAPP_STATIC_RUN,CCAPP_SHELL,CCAPP_BIONIC_PRELOAD,CCAPP_LD,CCAPP_LOADER,CCAPP_GLIBC_LIB,CCAPP_GLIBC_PRELOAD,CCAPP_NATIVE_LIB,TERMUX_APP__DATA_DIR,TERMUX_APP__LEGACY_DATA_DIR,ANDROID__BUILD_VERSION_SDK,NODE_OPTIONS,CCAPP_PRIV_SOCK,CCAPP_RUN,CCAPP_RUN_ID,CCAPP_GW_PID,CCAPP_GW_PORT,HACHINEO_PEER_DEPTH,GIT_CONFIG_NOSYSTEM,GIT_TERMINAL_PROMPT,GIT_NO_LAZY_FETCH,GIT_ALLOW_PROTOCOL,GIT_CONFIG_COUNT,MAGIC,AWKPATH,AWKLIBPATH,OPENSSL_MODULES,SSL_CERT_DIR,npm_config_nodedir".split(","));
export const SHELL_ENV_SET_PREFIX_RE = /^(?:TERMUX_EXEC__[A-Z0-9_]+|GIT_CONFIG_(?:KEY|VALUE)_\d+)$/;

const FORBIDDEN_RM_TARGETS = [
  ["/", "root"], ["/*", "root"], ["~", "home"], ["/sdcard", "sdcard"], ["/sdcard/*", "sdcard"], ["/storage", "storage"],
  ["/storage/emulated/0", "storage"], ["/storage/self/primary", "storage"], ["/sdcard/DCIM", "DCIM"], ["/sdcard/Pictures", "Pictures"],
  ["/sdcard/Download", "Download"], ["/sdcard/Documents", "Documents"], ["/sdcard/Movies", "Movies"], ["/sdcard/Music", "Music"],
  ["/sdcard/Android", "Android data"], ["/data", "data"],
];

export const FORBIDDEN_RULES = [
  ...FORBIDDEN_RM_TARGETS.flatMap(([t, w]) => [[["rm", "-rf", t], `${w} deletion`], [["rm", "-fr", t], `${w} deletion`]]),
  [["mkfs"], "filesystem formatting"], [["su"], "privilege escalation"], [["sudo"], "privilege escalation"],
  [["run-as"], "Android run-as escalation"], [["chmod", "777"], "insecure chmod 777"], [["chown"], "ownership modification"],
  [["mount"], "mount"], [["umount"], "umount"], [["reboot"], "reboot"], [["setprop"], "system property write"],
  [["pm", "uninstall"], "package uninstall"], [["am", "force-stop"], "force-stop"],
].map(([p, w]) => [p, `Blocked ${w} by android-safety.rules`]);

const pGroup = (csv, desc) => csv.split(",").map((c) => [[c], desc]);
export const PROMPT_RULES = [
  ...pGroup("curl,wget,nc,ncat,socat,netcat,ssh,scp,sftp,ftp,telnet,rsync", "Network/remote transfer"),
  [["git"], "Git command inspection"], [["git", "-c"], "Git inline config override"], [["git", "--config-env"], "Git env config override"],
  [["git", "--exec-path"], "Git exec-path override"], [["git", "config"], "Git config mutation"],
  ...pGroup("rm,unlink,rmdir,shred,mv,cp,ln,truncate,install,patch,dd,tar,zip,unzip,gzip,gunzip,xz,ar,split,tee,touch,chmod,mkfifo,mknod,ed,ex,mkdir,mktemp,cpio,bzip2,bunzip2,zstd,unzstd,7z,7zz,patchelf,strip,objcopy,ranlib,vi,vim,nano,nvim", "File/archive mutation"),
  ...pGroup("ls,sed,find,sort,less,more,tac,nl,diff,cmp,cut,tr,cat,head,tail,grep,egrep,fgrep,rg,strings,base64,xxd,hexdump,od,printenv,base32,rev,paste,pr,fold,fmt,uniq,comm,join,expand,unexpand,iconv,file,stat,readlink,realpath,tree,du,wc,jq,yq,zcat,bzcat,xzcat,zgrep", "File inspection/transform"),
  ...pGroup("xargs,parallel,watch,env,eval,exec,source,.,command,builtin,timeout,nohup,setsid,nice,ionice,chrt,taskset,flock,strace,time,stdbuf,chroot,unshare,busybox,toybox", "Wrapper/process execution"),
  ...pGroup("sh,bash,zsh,dash,ash,mksh,ksh,csh", "Subshell execution"),
  ...pGroup("python,python3,node,deno,bun,perl,ruby,php,lua,awk,gawk,mawk,clang,gcc,g++,clang++,cc,c++,ld,as,sqlite3,openssl,codex", "Interpreter/runtime execution"),
  ...pGroup("am,pm,cmd,dalvikvm,dalvikvm64,app_process,app_process32,app_process64,linker64,ld.so,settings,content,input,dumpsys,screencap,screenrecord", "Android system tool"),
  [["npm", "publish"], "Package publish"],
].map(([p, w]) => [p, `${w} requires human approval`]);

export const FORBIDDEN_AUTO_WRAPPERS = Object.freeze(new Set("!,time,coproc,ionice,chrt,taskset,flock,strace,sh,bash,zsh,dash,ash,mksh,ksh,csh,busybox,toybox,env,exec,eval,source,.,command,builtin,nohup,setsid,timeout,nice,stdbuf,su,sudo,run-as,chroot,unshare,xargs,parallel,watch,python,python3,node,deno,bun,perl,ruby,php,lua,awk,gawk,mawk,dalvikvm,app_process,am,pm,cmd,ld.so,linker64".split(",")));
export const AUTO_ALLOW = new Set("cargo,npm,npx,gradle,./gradlew,pytest,go,javac,clang".split(","));
export const NET_CMDS = new Set("curl,wget,nc,ncat,ssh,scp,rsync,ftp,telnet".split(","));

export const REDACT_PATTERNS = Object.freeze([
  { name: "anthropic_key", re: /\bsk-ant-[A-Za-z0-9_-]{16,200}\b/g, replacement: "[REDACTED:ANTHROPIC_KEY]" },
  { name: "openai_key", re: /\bsk-(?:(?:proj|svcacct|admin)-[A-Za-z0-9_-]{20,200}|[A-Za-z0-9]{20,80})\b/g, replacement: "[REDACTED:OPENAI_KEY]" },
  { name: "github_token", re: /\b(?:gh[pousr]_[A-Za-z0-9]{20,100}|github_pat_[A-Za-z0-9_]{22,120})\b/g, replacement: "[REDACTED:GITHUB_TOKEN]" },
  { name: "auth_header", re: /\b(Authorization\s*[:=]\s*(?:Bearer|Basic)\s+)(?!\[REDACTED:[A-Z_]+\])([A-Za-z0-9._~+/=-]{8,2048})/gi, replacement: "$1[REDACTED:AUTH_HEADER]" },
  { name: "proxy_auth_url", re: /\b(https?|socks5h?)(:\/\/)(?!\[REDACTED:[A-Z_]+\]@)([^:@/\s]{1,128}:[^@/\s]{1,256})(@)/gi, replacement: "$1$2[REDACTED:PROXY_AUTH]$4" },
  { name: "jwt", re: /\beyJ[A-Za-z0-9_-]{10,500}\.[A-Za-z0-9_-]{10,2000}\.[A-Za-z0-9_-]{10,500}\b/g, replacement: "[REDACTED:JWT]" },
  { name: "private_key", re: /-----BEGIN [A-Z0-9 ]{0,32}PRIVATE KEY-----[A-Za-z0-9+/=\r\n]{16,8192}-----END [A-Z0-9 ]{0,32}PRIVATE KEY-----/g, replacement: "[REDACTED:PRIVATE_KEY]" },
  { name: "aws_key", re: /\b(?:(?:A3T[A-Z0-9]|AKIA|ASIA|ABIA|ACCA)[A-Z0-9]{16})\b/g, replacement: "[REDACTED:AWS_KEY]" },
  { name: "aws_secret", re: /\b(aws_secret_access_key\s*[:=]\s*["']?)(?!\[REDACTED:[A-Z_]+\])([A-Za-z0-9/+=]{20,80})(["']?)/gi, replacement: "$1[REDACTED:AWS_SECRET]$3" },
  { name: "oauth_json_token", re: /("(?:refresh_token|access_token|id_token|api_key|OPENAI_API_KEY)"\s*:\s*")(?!\[REDACTED:[A-Z_]+\]")([^"\r\n]{8,2048})(")/g, replacement: "$1[REDACTED:TOKEN]$3" },
  { name: "api_key_header", re: /\b((?:api[-_]key|x-api-key|ocp-apim-subscription-key)\s*[:=]\s*["']?)(?!\[REDACTED:[A-Z_]+\])([A-Za-z0-9_-]{16,128})(["']?)/gi, replacement: "$1[REDACTED:API_KEY]$3" },
  { name: "env_secret", re: /\b((?:OPENAI_API_KEY|AZURE_OPENAI_API_KEY|ANTHROPIC_API_KEY|GEMINI_API_KEY|CCAPP_GW_TOKEN|CCAPP_PEER_OUTBOUND_TICKET|MCP_[A-Z0-9_]{0,40}TOKEN|BEARER_TOKEN)\s*=\s*["']?)(?!\[REDACTED:[A-Z_]+\])([^"'\s\r\n]{8,512})(["']?)/gi, replacement: "$1[REDACTED:ENV_SECRET]$3" },
  { name: "peer_token", re: /\b(?:hnp_|hpt_)[A-Za-z0-9_-]{16,128}\b/g, replacement: "[REDACTED:PEER_SECRET]" },
  { name: "peer_header", re: /\b(x-cc-peer-(?:token|sig|ticket|resp-sig|body)\s*[:=]\s*["']?)(?!\[REDACTED:[A-Z_]+\])([^\s"',;]{4,256})(["']?)/gi, replacement: "$1[REDACTED:PEER_HEADER]$3" },
]);
export const STREAM_SECRET_HOLD_RE = /(?:sk-|gh[pousr]_|github_pat_|eyJ|AKIA|ASIA|ABIA|ACCA|A3T|hnp_|hpt_|x-cc-peer-|Authorization|Bearer|Basic|-----BEGIN|refresh_token|access_token|id_token|api[-_]key|API_KEY|TOKEN|aws_secret_access_key|:\/\/[^\s@]{1,128}:|(?:^|[\s=:'"])(?:sk|gh[pousr]?|ey|hnp|hpt)$)/i;

// ── 命令词法与写敏感静态正则（含花括号 { , } 边界拦截 {rm,echo}，不误伤 .zip/.tar.gz/.patch） ──
export const SHELL_META_RE = /[|;&<>`$\n\r*?\[\]{}]|\$\(|\$\{/;
export const WRITE_OP_RE = /(?:>>?|(?:^|[\s;|&(`"'/{},])(?:tee|mv|cp|rm|unlink|rmdir|chmod|chown|ln|truncate|install|dd|tar|patch|rsync|clang|gcc|zip)(?=$|[\s;|&)`"'<>{},])|(?:^|[\s;|&(`"'/{},])sed\s+-[A-Za-z]*i|(?:^|[\s;|&(`"'/{},])sort\s+(?:-[A-Za-z]*o|--output)|-fls\b)/i;

const SENSITIVE_ANDROID_INTERNAL_SRC = `\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^\\/\\s"';|&)]+\\/(?:(?:${OWN_PRIV_STORAGE_DIRS_SRC})\\b|files\\/(?:(?:app|gw|bin|\\.priv)(?=$|[\\/\\s"';|&)])|\\.)|${USR_NON_TMP_SRC}|${HOME_ALIAS_SRC}\\/${HOME_SENS_DOT_SRC}(?=$|[\\/\\s"';|&)]))`;
const SENSITIVE_COMMON_SRC = `(?:\\/${OWN_PRIV_FILES_SRC}(?=$|[\\/\\s"';|&)])|(?:^|[\\/\\s"'=~@<>:])\\.(?:claude|codex|codnexture)(?=$|[\\/\\s"';|&)])|\\bcodex-install\\.json\\b|\\.gateway-token\\b|\\.ccapp-(?:userconf|safe-mode|noguard)\\b|ccapp-(?:providers|peer-bridge|peer-sessions|settings|session-seals|project-trust|userconf)\\b|api-providers\\b|\\/api\\/(?:perm\\/mode|guard\\/bypass-all|peer(?:-admin)?\\/)\\b|(?:^|[\\/\\s"'=~@<>:])${ENV_FILE_NOT_SAMPLE_SRC}|(?:^|[\\/\\s"'=~@<>:])\\.ssh(?:\\/|\\b)|\\.aws\\/credentials\\b|(?:^|[\\/\\s"'=~@<>:])\\.(?:bash|zsh|sh)_history\\b|auth\\.json\\b|\\.credentials\\.json\\b|shared_prefs|(?:\\.\\.\\/)+databases\\/)`;
const SENSITIVE_WRITE_TARGET_RE = new RegExp(`(?:${CODEX_HOME_VAR_SRC}|${SENSITIVE_ANDROID_INTERNAL_SRC}|\\/system\\/|\\.git\\/(?:hooks|config)|(?:^|[\\\\/\\s"'=~@<>:])\\.(?:bashrc|profile)\\b|${SENSITIVE_COMMON_SRC})`, "i");
export const SENSITIVE_READ_RE = new RegExp(`(?:${CODEX_HOME_VAR_SRC}|\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/\\s]+\\/(?:${OWN_PRIV_STORAGE_DIRS_SRC})|${SENSITIVE_COMMON_SRC})`, "i");

export const stripHarmlessRedirects = (s) => String(s ?? "")
  .replace(/(?:^|(?<=[\s;|&(]))(?:\d+>>?|&?>>?)\s*(?:'\/dev\/(?:null|zero|stdout|stderr)'|"\/dev\/(?:null|zero|stdout|stderr)"|\/dev\/(?:null|zero|stdout|stderr))(?=$|[\s;|&)])/g, " ")
  .replace(/(?:^|(?<=[\s;|&(]))\d+>&\s*\d+(?=$|[\s;|&)])/g, " ");

const FIND_DANGEROUS_OPT_RE = /^-(?:exec|execdir|ok|okdir|delete|fprint|fprint0|fprintf|fls)(?:$|=)/;
export const isSafeReadOnlyFind = (base, args) => base === "find" && Array.isArray(args) && !args.some((a) => FIND_DANGEROUS_OPT_RE.test(a));

function scanSedDelim(s, i, delim, isRegex) {
  for (let inClass = false; i < s.length; i++) {
    const c = s[i];
    if (c === "\\" && i + 1 < s.length) { i++; continue; }
    if (isRegex && c === "[" && !inClass) { inClass = true; if (s[i + 1] === "^") i++; if (s[i + 1] === "]") i++; continue; }
    if (isRegex && c === "]" && inClass) { inClass = false; continue; }
    if (!inClass && c === delim) return i;
  }
  return -1;
}

export function scanSedScript(sc) {
  const writeTargets = [], execTexts = [], s = String(sc ?? "");
  let hasWrite = false, hasExec = false, hasReadFile = false, unknown = false, i = 0;
  const skipWs = () => { while (i < s.length && (s[i] === " " || s[i] === "\t")) i++; };
  const readLine = () => { const nl = s.indexOf("\n", i), end = nl < 0 ? s.length : nl, t = s.slice(i, end).trim(); i = end; return t; };
  while (i < s.length) {
    while (i < s.length && /[\s;{}]/.test(s[i])) i++;
    if (i >= s.length) break;
    if (s[i] === "#") { readLine(); continue; }
    for (let a = 0; a < 2 && i < s.length; a++) {
      skipWs();
      if (a === 1) { if (s[i] !== ",") break; i++; skipWs(); }
      if (s[i] === "$" || (s[i] >= "0" && s[i] <= "9") || s[i] === "+" || s[i] === "~") { while (i < s.length && /[\d$~+]/.test(s[i])) i++; }
      else if (s[i] === "/" || (s[i] === "\\" && i + 1 < s.length && s[i + 1] !== "\n")) {
        const d = s[i] === "/" ? "/" : s[++i], end = scanSedDelim(s, i + 1, d, true);
        if (end < 0) { unknown = true; i = s.length; break; }
        i = end + 1; while (i < s.length && /[IiMm]/.test(s[i])) i++;
      } else if (a === 0) break;
    }
    skipWs(); while (i < s.length && (s[i] === "!" || s[i] === " " || s[i] === "\t")) i++;
    if (i >= s.length || s[i] === ";" || s[i] === "\n" || s[i] === "{" || s[i] === "}") continue;
    const cmd = s[i++];
    if (cmd === "s" || cmd === "y") {
      if (i >= s.length || s[i] === "\n") { unknown = true; break; }
      const d = s[i++], e1 = scanSedDelim(s, i, d, cmd === "s"), e2 = e1 >= 0 ? scanSedDelim(s, e1 + 1, d, false) : -1;
      if (e2 < 0) { unknown = true; break; }
      const repl = s.slice(e1 + 1, e2); i = e2 + 1;
      if (cmd === "s") {
        while (i < s.length && !/[\n;}#]/.test(s[i])) {
          const f = s[i++];
          if (f === "e") { hasExec = true; if (repl) execTexts.push(repl); }
          else if (f === "w" || f === "W") { hasWrite = true; const t = readLine(); if (t) writeTargets.push(t); break; }
          else if (!/[gGpPiImM0-9 \t]/.test(f)) unknown = true;
        }
      }
    } else if (cmd === "w" || cmd === "W") { hasWrite = true; const t = readLine(); if (t) writeTargets.push(t); }
    else if (cmd === "e") { hasExec = true; const t = readLine(); if (t) execTexts.push(t); }
    else if (cmd === "r" || cmd === "R") { hasReadFile = true; readLine(); }
    else if (cmd === "a" || cmd === "i" || cmd === "c") { readLine(); }
    else if (cmd === "b" || cmd === "t" || cmd === "T" || cmd === ":") { while (i < s.length && !/[\n;}]/.test(s[i])) i++; }
    else if (cmd === "q" || cmd === "Q") { while (i < s.length && /[0-9 \t]/.test(s[i])) i++; }
    else if (!"pPdDnNgGhHx=lzFv".includes(cmd)) unknown = true;
  }
  return { writeTargets, execTexts, hasWrite, hasExec, hasReadFile, unknown };
}

export function parseSedInvocation(args) {
  let inPlace = false, hasScriptFlag = false, hasScriptFile = false, unknownFlag = false, stop = false;
  const scripts = [], pos = [];
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (!stop && a === "--") { stop = true; continue; }
    if (!stop && a.startsWith("-") && a.length > 1) {
      if (a === "--in-place" || a.startsWith("--in-place=")) { inPlace = true; continue; }
      if (a === "--expression") { hasScriptFlag = true; if (i + 1 < args.length) scripts.push(args[++i]); continue; }
      if (a.startsWith("--expression=")) { hasScriptFlag = true; scripts.push(a.slice(13)); continue; }
      if (a === "--file" || a.startsWith("--file=")) { hasScriptFlag = true; hasScriptFile = true; if (a === "--file") i++; continue; }
      if (/^--(?:quiet|silent|regexp-extended|posix|separate|unbuffered|null-data)$/.test(a)) continue;
      if (a.startsWith("--")) { unknownFlag = true; continue; }
      for (let j = 1; j < a.length; j++) {
        const f = a[j];
        if (f === "i") { inPlace = true; break; }
        if (f === "e") { hasScriptFlag = true; const r = a.slice(j + 1); if (r) scripts.push(r); else if (i + 1 < args.length) scripts.push(args[++i]); break; }
        if (f === "f") { hasScriptFlag = true; hasScriptFile = true; if (j + 1 >= a.length) i++; break; }
        if (!"nrEuzs".includes(f)) { unknownFlag = true; break; }
      }
      continue;
    }
    pos.push(a);
  }
  const files = hasScriptFlag ? pos : pos.slice(1);
  if (!hasScriptFlag && pos.length) scripts.push(pos[0] || pos[1] || "");
  return { inPlace, hasScriptFlag, hasScriptFile, unknownFlag, scripts, files };
}

export function isSafeReadOnlySed(base, args) {
  if (base !== "sed" || !Array.isArray(args)) return false;
  const info = parseSedInvocation(args);
  if (info.inPlace || info.hasScriptFile || info.unknownFlag || !info.scripts.length) return false;
  return info.scripts.every((sc) => { const r = scanSedScript(sc); return !r.hasWrite && !r.hasExec && !r.hasReadFile && !r.unknown; });
}

function scanInlineRedirTarget(tok, start) {
  let p = start, q = null, paren = 0;
  for (; p < tok.length; p++) {
    const c = tok[p];
    if (q === "'") { if (c === "'") q = null; continue; }
    if (q === '"') { if (c === "\\" && p + 1 < tok.length) p++; else if (c === '"') q = null; continue; }
    if (c === "\\" && p + 1 < tok.length) { p++; continue; }
    if (c === "$" && tok[p + 1] === "'") { const e = scanAnsiCEnd(tok, p); if (e < 0) { p = tok.length; break; } p = e; continue; }
    if (c === "'" || c === '"') { q = c; continue; }
    if (c === "`") { const end = tok.indexOf("`", p + 1); if (end > p) { p = end; continue; } }
    if ((c === "$" || c === "<" || c === ">") && tok[p + 1] === "(") { paren++; p++; continue; }
    if (paren > 0) { if (c === "(") paren++; else if (c === ")") paren--; continue; }
    if (c === ">" || c === "<" || (c === "&" && tok[p + 1] === ">")) break;
  }
  return { target: tok.slice(start, p), end: p };
}

/** 引号感知输出重定向解析：返回非无害写目标、相关令牌下标集合与写重定向标志 */
export function extractUnquotedRedirectInfo(rawToks, skipIdx = -1) {
  const targets = [], idxs = new Set();
  let hasWriteRedirect = false;
  if (!Array.isArray(rawToks)) return { targets, idxs, hasWriteRedirect };
  for (let i = 0; i < rawToks.length; i++) {
    if (i === skipIdx) continue;
    const tok = String(rawToks[i] ?? "");
    if (tok.startsWith("#")) break;
    let q = null, paren = 0, consumedNext = false;
    for (let p = 0; p < tok.length; p++) {
      const c = tok[p];
      if (q === "'") { if (c === "'") q = null; continue; }
      if (q === '"') { if (c === "\\" && p + 1 < tok.length) p++; else if (c === '"') q = null; continue; }
      if (c === "\\" && p + 1 < tok.length) { p++; continue; }
      if (c === "$" && tok[p + 1] === "'") { const e = scanAnsiCEnd(tok, p); if (e < 0) { p = tok.length; break; } p = e; continue; }
      if (c === "'" || c === '"') { q = c; continue; }
      if (c === "`") { const end = tok.indexOf("`", p + 1); if (end > p) { p = end; continue; } }
      if ((c === "$" || c === "<" || c === ">") && tok[p + 1] === "(") { paren++; p++; continue; }
      if (paren > 0) { if (c === "(") paren++; else if (c === ")") paren--; continue; }
      if (c === "<" && tok[p + 1] === "<") { p += tok[p + 2] === "<" || tok[p + 2] === "-" ? 2 : 1; continue; }
      let opLen = 0, isFdAmp = false;
      if (c === "<" && tok[p + 1] === ">") opLen = 2;
      else if (c === "&" && tok[p + 1] === ">") opLen = tok[p + 2] === ">" ? 3 : 2;
      else if (c === ">") { if (tok[p + 1] === "&") { opLen = 2; isFdAmp = true; } else opLen = (tok[p + 1] === ">" || tok[p + 1] === "|") ? 2 : 1; }
      if (!opLen) continue;
      const { target: inl, end } = scanInlineRedirTarget(tok, p + opLen);
      let target = inl, targetIdx = i;
      if (!target && i + 1 < rawToks.length && i + 1 !== skipIdx) { target = String(rawToks[i + 1] ?? ""); targetIdx = i + 1; consumedNext = true; }
      const normT = normShellPathToken(target);
      const isHarmless = !target || (isFdAmp && /^(?:\d+|-)$/.test(normT)) || HARMLESS_REDIR_TARGET_RE.test(normT);
      if (!isHarmless) { idxs.add(i); if (targetIdx !== i) idxs.add(targetIdx); targets.push(target); hasWriteRedirect = true; }
      p = end - 1;
    }
    if (consumedNext) i++;
  }
  return { targets, idxs, hasWriteRedirect };
}

function parseCmdOperands(args, valFlags, targetDirFlag = false) {
  const pos = [], flagVals = [];
  let stop = false, targetDir = "";
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (!stop && a === "--") { stop = true; continue; }
    if (!stop && a.startsWith("-") && a.length > 1) {
      if (targetDirFlag) {
        if (a === "-t" || a === "--target-directory") { if (i + 1 < args.length) targetDir = args[++i]; continue; }
        if (a.startsWith("--target-directory=")) { targetDir = a.slice(19); continue; }
        const tm = /^-[A-Za-z]*t(.+)?$/.exec(a);
        if (tm && !a.startsWith("--")) { targetDir = tm[1] || (i + 1 < args.length ? args[++i] : ""); continue; }
      }
      const eq = a.indexOf("=");
      if (eq > 0 && valFlags.has(a.slice(0, eq))) { flagVals.push([a.slice(0, eq), a.slice(eq + 1)]); continue; }
      if (valFlags.has(a)) { if (i + 1 < args.length) flagVals.push([a, args[++i]]); continue; }
      continue;
    }
    pos.push(a);
  }
  return { pos, flagVals, targetDir };
}

function refsAnySensVar(str, sensVars) {
  if (!sensVars.size || !str.includes("$")) return false;
  for (const v of sensVars) {
    if (new RegExp(`\\$\\{?${v}(?=$|[^A-Za-z0-9_])`).test(str)) return true;
  }
  return false;
}

function checkSensitiveStr(rawTarget, sensVars) {
  if (!rawTarget) return false;
  const norm = normShellPathToken(rawTarget);
  if (!norm || HARMLESS_REDIR_TARGET_RE.test(norm)) return false;
  if (refsAnySensVar(rawTarget, sensVars) || refsAnySensVar(norm, sensVars)) return true;
  const { variants } = expandBraceVariants(norm, 32);
  for (const v of new Set([rawTarget, norm, ...variants])) {
    const folded = v.includes("..") ? foldShellDotDot(v) : v;
    const canon = canonicalizeAndroidShortAlias(folded);
    if (SENSITIVE_WRITE_TARGET_RE.test(v) || SENSITIVE_WRITE_TARGET_RE.test(folded) || SENSITIVE_WRITE_TARGET_RE.test(canon)) return true;
  }
  return false;
}

function hasSensitiveWriteFallback(rawStr, ownPkgs) {
  const s = stripHarmlessRedirects(rawStr);
  if (!s || !WRITE_OP_RE.test(s)) return false;
  let probe = ownPkgs?.size
    ? s.replace(/\/data\/(?:user\/\d+|data)\/[^\s"'`;|&<>()]+/g, (m) => (isOwnTrustedRuntimeExe(m, ownPkgs) && isRuntimeExeSafeInCommand(rawStr, m) ? "RT_BIN" : m))
    : s;
  probe = probe.replace(/\/system\/bin\/([A-Za-z0-9._+-]+)/g, (m, exe) => (!BYPASS_SYS_BIN_DENY.has(exe.toLowerCase()) && isSystemBinSafeInCommand(rawStr, m) ? "SYS_BIN" : m));
  return SENSITIVE_WRITE_TARGET_RE.test(probe) || SENSITIVE_WRITE_TARGET_RE.test(normShellPathToken(probe));
}

/** 在 bypass 模式下脱敏已通过安全核验的纯 Python 诊断包构造体内的归档条目名（外层命令若含未脱敏敏感名或切入 HOME/上级目录则一律保留不脱敏） */
export function maskSafeDiagZipInBypassCommand(raw, text, ownPkgs) {
  const src = String(text ?? ""), diagRe = /ccapp-(?:settings|project-trust)\.json/i;
  if (!src || !diagRe.test(src) || hasSensitiveWrite(raw, ownPkgs, { allowDiagZipBuilder: true })) return src;
  const rawStr = String(raw ?? ""), parseOuter = stripQuotedHeredocBodiesForParsing(rawStr);
  const segs = collectShellSegments(parseOuter);
  if (segs.some((s) => (s.headBase === "cd" || s.headBase === "pushd") && (!s.args.length || /^(?:~(?:\/|$)|\$\{?HOME\b|\.\.(?:\/|$))/.test(s.args.find((a) => a && a !== "--" && !a.startsWith("-")) || "")))) return src;
  const hereBody = extractHeredocBodies(rawStr);
  if (hereBody && isSafeDiagZipBuilderBody(hereBody)) {
    const outerSrc = stripQuotedHeredocBodiesForParsing(src);
    if (!diagRe.test(outerSrc)) return replaceDiagZipEntries(src);
  }
  const srcSegs = collectShellSegments(stripQuotedHeredocBodiesForParsing(src));
  const pySegs = srcSegs.filter((s) => {
    if (s.headBase !== "python" && s.headBase !== "python3") return false;
    const ci = s.args.indexOf("-c");
    return ci >= 0 && diagRe.test(s.args[ci + 1] || "");
  });
  if (pySegs.length === 1) {
    const ps = pySegs[0], ci = ps.args.indexOf("-c"), code = ci >= 0 ? ps.args[ci + 1] : "";
    const otherHasDiag = srcSegs.some((s) => s !== ps && s.toks.some((t, i) => i !== s.wrapperPayloadIdx && diagRe.test(t)))
      || ps.args.some((a, i) => i !== ci + 1 && diagRe.test(a));
    if (code && !otherHasDiag && isSafeDiagZipBuilderBody(code)) return replaceDiagZipEntries(src);
  }
  return src;
}

function maskSafeNonTargetedRoUsrAssets(str, ownPkgs) {
  if (!ownPkgs?.size || !str) return str;
  return str.replace(/\/data\/(?:user\/\d+|data)\/[^\s"'`;|&<>()]+/g, (m) => (
    isOwnReadOnlyUsrAssetPath(m, ownPkgs) && !isRoUsrAssetDirectlyTargetedInStr(str, m) ? "OWN_RO_USR_ASSET" : m
  ));
}

function checkSegmentMutatorWrite(seg, cleanArgs, rawStr, isSens, pipeUpstream, inSensDir, ownPkgs = null, allowDiagZipBuilder = false) {
  const hb = seg.headBase;
  if (ALL_OPERAND_WRITE_CMDS.has(hb)) {
    const vf = hb === "mv" ? new Set(["-S", "--suffix"]) : hb === "truncate" ? new Set(["-s", "--size", "-r", "--reference"]) : hb === "touch" ? new Set(["-d", "--date", "-r", "--reference", "-t"]) : hb === "shred" ? new Set(["-n", "--iterations", "--random-source", "-s", "--size"]) : new Set(["--from", "--reference"]);
    const { pos, targetDir } = parseCmdOperands(cleanArgs, vf, hb === "mv");
    if (targetDir && (isSens(targetDir) || pos.some((p) => isSens(path.posix.join(targetDir, path.posix.basename(p)))))) return true;
    return pos.some((p) => (hb !== "tee" || p !== "-") && isSens(p));
  }
  if (DEST_WRITE_CMDS.has(hb)) {
    const vf = hb === "rsync"
      ? new Set(["-e", "--rsh", "--exclude", "--include", "--exclude-from", "--include-from", "--filter", "--log-file", "--chmod", "--chown", "--backup-dir", "--suffix", "--temp-dir", "-T", "--compare-dest", "--copy-dest", "--link-dest", "--files-from"])
      : new Set(["-S", "--suffix", "-m", "-o", "-g", "--backup", "--context"]);
    const { pos, flagVals, targetDir } = parseCmdOperands(cleanArgs, vf, hb !== "rsync");
    if (hb === "rsync" && flagVals.some(([k, v]) => /^(?:--log-file|--backup-dir|--temp-dir|-T)$/.test(k) && isSens(v))) return true;
    if (targetDir) return isSens(targetDir) || pos.some((s) => isSens(path.posix.join(targetDir, path.posix.basename(s))));
    if (pos.length >= 2) { const dst = pos[pos.length - 1]; return isSens(dst) || pos.slice(0, -1).some((s) => isSens(path.posix.join(dst, path.posix.basename(s)))); }
    return pos.length === 1 && isSens(pos[0]);
  }
  if (hb === "sort") {
    for (let i = 0; i < cleanArgs.length; i++) {
      const a = cleanArgs[i];
      if (a === "--") break;
      if (/^-[tkST]$/.test(a)) { i++; continue; }
      if (/^-[tkST]/.test(a)) continue;
      if ((a === "-o" || a === "--output") && i + 1 < cleanArgs.length && isSens(cleanArgs[++i])) return true;
      if (a.startsWith("--output=") && isSens(a.slice(9))) return true;
      const sm = !a.startsWith("--") && /^-[A-Za-z]*?o(.*)$/.exec(a);
      if (sm && isSens(sm[1] || (i + 1 < cleanArgs.length ? cleanArgs[++i] : ""))) return true;
    }
    return false;
  }
  if (hb === "curl" || hb === "wget") {
    let wgetStdout = false, wgetSpider = false;
    for (let i = 0; i < cleanArgs.length; i++) {
      const a = cleanArgs[i];
      if (a === "--") break;
      if (hb === "curl") {
        if (/^(?:-o|--output|-D|--dump-header|-c|--cookie-jar|--output-dir)$/.test(a) && i + 1 < cleanArgs.length && isSens(cleanArgs[++i])) return true;
        const lm = /^--(?:output|dump-header|cookie-jar|output-dir)=(.+)$/.exec(a); if (lm && isSens(lm[1])) return true;
        const sm = !a.startsWith("--") && /^-[sSLfkviIg46qNOJ]*o(.*)$/.exec(a);
        if (sm && isSens(sm[1] || (i + 1 < cleanArgs.length ? cleanArgs[++i] : ""))) return true;
        if (inSensDir && (a === "-O" || a === "--remote-name" || (!a.startsWith("--") && /^-[sSLfkviIg46qNJ]*O/.test(a)))) return true;
      } else {
        if (a === "--spider") { wgetSpider = true; continue; }
        if (/^(?:-O|--output-document|-P|--directory-prefix|-o|--output-file|-a|--append-output)$/.test(a) && i + 1 < cleanArgs.length) {
          const v = cleanArgs[++i]; if ((a === "-O" || a === "--output-document") && v === "-") wgetStdout = true; else if (isSens(v)) return true; continue;
        }
        const lm = /^--(?:output-document|directory-prefix|output-file|append-output)=(.*)$/.exec(a);
        if (lm) { if (a.startsWith("--output-document=") && lm[1] === "-") wgetStdout = true; else if (isSens(lm[1])) return true; continue; }
        const sm = !a.startsWith("--") && /^-[qnvdrNcpkErHS]*([OP])(.*)$/.exec(a);
        if (sm) { const v = sm[2] || (i + 1 < cleanArgs.length ? cleanArgs[++i] : ""); if (sm[1] === "O" && v === "-") wgetStdout = true; else if (isSens(v)) return true; }
      }
    }
    return hb === "wget" && inSensDir && !wgetStdout && !wgetSpider;
  }
  if (hb === "sed") {
    const info = parseSedInvocation(cleanArgs);
    for (const sc of info.scripts) {
      const r = scanSedScript(sc);
      if (r.writeTargets.some(isSens) || (r.hasExec && (inSensDir || r.execTexts.some(isSens)))) return true;
    }
    return info.inPlace && info.files.some(isSens);
  }
  if (hb === "dd") return cleanArgs.some((a) => /^of=(.+)$/i.test(a) && isSens(a.slice(3)));
  if (hb === "tar") {
    if (isSafeReadOnlyArchiveInspect(hb, cleanArgs)) return false;
    let isExtract = false;
    const targets = [];
    for (let i = 0; i < cleanArgs.length; i++) {
      const a = cleanArgs[i];
      if (/^--(?:checkpoint-action|to-command|info-script|new-volume-script|rmt-command|use-compress-program|rsh-command)(?:=|$)/.test(a) || a === "-F" || a.startsWith("-F")) return inSensDir || cleanArgs.some(isSens);
      if (a === "--index-file" || a === "--listed-incremental" || a === "-g") { if (i + 1 < cleanArgs.length) targets.push(cleanArgs[++i]); continue; }
      if (a.startsWith("--index-file=")) { targets.push(a.slice(13)); continue; }
      if (a.startsWith("--listed-incremental=")) { targets.push(a.slice(21)); continue; }
      if (a === "-C" || a === "--directory" || a === "-f" || a === "--file") { if (i + 1 < cleanArgs.length) targets.push(cleanArgs[++i]); continue; }
      if (a.startsWith("--directory=")) { targets.push(a.slice(12)); continue; }
      if (a.startsWith("--file=")) { targets.push(a.slice(7)); continue; }
      if (a.startsWith("-C") && a.length > 2) { targets.push(a.slice(2)); continue; }
      if (a.startsWith("-f") && a.length > 2) { targets.push(a.slice(2)); continue; }
      const fm = !a.startsWith("--") ? (/^-([A-Za-z]*?)f(.*)$/.exec(a) || (i === 0 ? /^([A-Za-z]*?)f(.*)$/.exec(a) : null)) : null;
      if (fm) { if (fm[1].includes("x")) isExtract = true; targets.push(fm[2] || (i + 1 < cleanArgs.length ? cleanArgs[++i] : "")); continue; }
      const cm = !a.startsWith("--") && /^-([A-Za-z]*?)C(.+)$/.exec(a);
      if (cm) { if (cm[1].includes("x")) isExtract = true; targets.push(cm[2]); continue; }
      if (/^-[A-Za-z]*x/.test(a) || a === "--extract" || (i === 0 && /^[a-z]*x[a-z]*$/.test(a))) { isExtract = true; continue; }
      if (!a.startsWith("-") && isExtract) targets.push(a);
    }
    return (isExtract && inSensDir) || targets.some(isSens);
  }
  if (hb === "patch") {
    const { pos, flagVals } = parseCmdOperands(cleanArgs, new Set(["-d", "--directory", "-o", "--output", "-i", "--input", "-p", "--strip"]));
    return inSensDir || pos.some(isSens) || flagVals.some(([k, v]) => (k === "-d" || k === "--directory" || k === "-o" || k === "--output") && isSens(v));
  }
  if (hb === "zip" || hb === "unzip") {
    if (hb === "unzip" && isSafeReadOnlyArchiveInspect(hb, cleanArgs)) return false;
    const { pos } = parseCmdOperands(cleanArgs, new Set(["-b", "-t", "-tt", "-x", "-i", "-d"]));
    return inSensDir || (hb === "zip" && Boolean(pos[0] && isSens(pos[0])));
  }
  if (COMPILER_OUT_CMDS.has(hb)) {
    for (let i = 0; i < cleanArgs.length; i++) {
      const a = cleanArgs[i];
      if (a === "-o" && i + 1 < cleanArgs.length && isSens(cleanArgs[++i])) return true;
      if (a.startsWith("-o") && a.length > 2 && isSens(a.slice(2))) return true;
    }
    return inSensDir;
  }
  if (hb === "git") {
    let isCfg = false;
    for (let i = 0; i < cleanArgs.length; i++) {
      const a = cleanArgs[i];
      if (a === "config") isCfg = true;
      if (a === "--output" && i + 1 < cleanArgs.length && isSens(cleanArgs[++i])) return true;
      if (a.startsWith("--output=") && isSens(a.slice(9))) return true;
      if (isCfg && (a === "-f" || a === "--file") && i + 1 < cleanArgs.length && isSens(cleanArgs[++i])) return true;
      if (isCfg && a.startsWith("--file=") && isSens(a.slice(7))) return true;
      if (isCfg && a.startsWith("-f") && a.length > 2 && isSens(a.slice(2))) return true;
    }
    return false;
  }
  if (hb === "find") {
    for (let i = 0; i < cleanArgs.length; i++) if (/^-(?:fprint|fprint0|fprintf|fls)$/.test(cleanArgs[i]) && i + 1 < cleanArgs.length && isSens(cleanArgs[i + 1])) return true;
    return cleanArgs.includes("-delete") && (inSensDir || extractFindRoots(cleanArgs).some(isSens));
  }
  if (INTERP_WRITE_CMDS.has(hb)) {
    const hasHere = seg.rawToks.some((t) => t.includes("<<")), hasPipe = pipeUpstream.length > 0;
    const hereBody = hasHere ? stripOwnShebangInHeredoc(extractHeredocBodies(rawStr), ownPkgs) : "";
    let hereProbe = hasHere ? (hereBody || rawStr) : "";
    if (hasHere && !hereBody && ownPkgs?.size) {
      hereProbe = hereProbe.replace(/\/data\/(?:user\/\d+|data)\/[^\s"'`;|&<>()]+/g, (m) => (isOwnTrustedRuntimeExe(m, ownPkgs) && isRuntimeExeSafeInCommand(rawStr, m) ? "RT_BIN" : m));
    }
    const allowPyDiag = allowDiagZipBuilder && !inSensDir && (hb === "python" || hb === "python3");
    if (allowPyDiag && hasHere && hereBody) hereProbe = maskSafeDiagZipBuilderText(hereProbe);
    const ci = allowPyDiag ? cleanArgs.indexOf("-c") : -1;
    const argsForProbe = (ci >= 0 && ci + 1 < cleanArgs.length) ? cleanArgs.map((a, i) => (i === ci + 1 ? maskSafeDiagZipBuilderText(a) : a)) : cleanArgs;
    const probe = maskSafeNonTargetedRoUsrAssets([hasHere ? hereProbe : "", argsForProbe.join(" "), ...pipeUpstream].filter(Boolean).join(" "), ownPkgs);
    if (hb === "sqlite3") return (inSensDir || cleanArgs.some(isSens)) && (hasHere || SQL_MUTATE_RE.test(probe));
    if ((hb === "perl" || hb === "ruby") && cleanArgs.some((a) => a === "-i" || /^-[A-Za-z]*i/.test(a))) {
      if (parseCmdOperands(cleanArgs, new Set(["-e", "-E", "-I", "-M", "-m"])).pos.some(isSens)) return true;
    }
    const hasInline = hasHere || hasPipe || hb === "awk" || hb === "gawk" || hb === "mawk"
      || cleanArgs.some((a) => /^-(?:c|e|E|r|p|m)$/.test(a) || /^--(?:eval|print)(?:=|$)/.test(a) || /^-[A-Za-z]*[ceEpm]/.test(a));
    const isAwk = hb === "awk" || hb === "gawk" || hb === "mawk";
    if (hasInline && (INTERP_WRITE_OP_RE.test(probe) || (isAwk && />>?/.test(probe))) && (inSensDir || isSens(probe) || /\bCODEX_HOME\b/.test(probe))) return true;
  }
  return false;
}

export function hasSensitiveWrite(text, ownPkgs = null, { allowDiagZipBuilder = false } = {}) {
  const rawStr = stripSafeHeredocBodies(String(text ?? ""));
  if (!rawStr.trim()) return false;
  const parseStr = stripQuotedHeredocBodiesForParsing(rawStr);
  if (tokenizeShell(parseStr.trim()) === null) return hasSensitiveWriteFallback(rawStr, ownPkgs);
  const segs = collectShellSegments(parseStr), sensVars = new Set();
  for (let pass = 0; pass < 2; pass++) {
    for (const seg of segs) {
      const isAssign = /^(?:export|declare|typeset|local|readonly)$/.test(seg.headBase);
      for (let k = 0; k < seg.toks.length; k++) {
        if (k === seg.wrapperPayloadIdx || (k >= seg.hi && !isAssign)) continue;
        const am = /^([A-Za-z_][A-Za-z0-9_]*)=(.+)$/.exec(seg.toks[k]);
        if (am && checkSensitiveStr(am[2], sensVars)) sensVars.add(am[1]);
      }
    }
  }
  const isSens = (t) => checkSensitiveStr(t, sensVars);
  let pipeUpstream = [], inSensDir = false;
  for (const seg of segs) {
    if (seg.prevOp !== "|") pipeUpstream = [];
    const redir = extractUnquotedRedirectInfo(seg.rawToks, seg.wrapperPayloadIdx);
    const isSensHere = (t) => isSens(t) || (inSensDir && Boolean(normShellPathToken(t)) && !HARMLESS_REDIR_TARGET_RE.test(normShellPathToken(t)));
    if ((inSensDir && redir.hasWriteRedirect) || redir.targets.some(isSensHere)) return true;
    const cleanArgs = [];
    for (let k = seg.hi + 1; k < seg.rawToks.length; k++) {
      if (k === seg.wrapperPayloadIdx || redir.idxs.has(k)) continue;
      const nt = seg.toks[k];
      if (/^\d*(?:<<-?|<<<|<)$/.test(nt)) { k++; continue; }
      if (/^\d*(?:<<-?|<<<|<)/.test(nt)) continue;
      cleanArgs.push(nt);
    }
    const hb = seg.headBase;
    if (hb === "cd" || hb === "pushd") {
      const { pos } = parseCmdOperands(cleanArgs, new Set());
      if (pos[0] && isSens(pos[0])) inSensDir = true;
    }
    const isXargs = hb === "xargs" || hb === "parallel" || seg.toks.slice(0, seg.hi).some((t) => /^(?:xargs|parallel)$/.test(path.posix.basename(t).toLowerCase()));
    if (isXargs && pipeUpstream.length) {
      const mutHead = ALL_OPERAND_WRITE_CMDS.has(hb) || DEST_WRITE_CMDS.has(hb) || INTERP_WRITE_CMDS.has(hb) || COMPILER_OUT_CMDS.has(hb) || /^(?:sed|dd|tar|patch|git|find|sort|curl|wget|zip|unzip|xargs|parallel|sh|bash|zsh|dash|ash|mksh|ksh|eval)$/.test(hb);
      if (mutHead && (inSensDir || pipeUpstream.some(isSens))) return true;
    }
    const heads = hb.includes("{") ? [...new Set(expandBraceVariants(seg.toks[seg.hi] || hb, 32).variants.map((v) => path.posix.basename(v).toLowerCase()))] : [hb];
    if (heads.some((h) => checkSegmentMutatorWrite(h === hb ? seg : { ...seg, headBase: h }, cleanArgs, rawStr, isSensHere, pipeUpstream, inSensDir, ownPkgs, allowDiagZipBuilder))) return true;
    pipeUpstream = seg.nextOp === "|" ? [...pipeUpstream, ...cleanArgs] : [];
  }
  if (parseStr !== rawStr && segs.some((s) => INTERP_WRITE_CMDS.has(s.headBase))) {
    const rawBody = stripOwnShebangInHeredoc(extractHeredocBodies(rawStr), ownPkgs);
    const pyOnly = allowDiagZipBuilder && !inSensDir && segs.every((s) => !INTERP_WRITE_CMDS.has(s.headBase) || s.headBase === "python" || s.headBase === "python3");
    const body = pyOnly ? maskSafeDiagZipBuilderText(maskSafeNonTargetedRoUsrAssets(rawBody, ownPkgs)) : maskSafeNonTargetedRoUsrAssets(rawBody, ownPkgs);
    if (body && INTERP_WRITE_OP_RE.test(body) && (isSens(body) || /\bCODEX_HOME\b/.test(body))) return true;
  }
  return false;
}

export const {
  isOwnUsrReadOrEnvSafeInCommand,
  isSafeReadOnlyCommandForOwnWs,
  isPureReadOnlyBypassCommand,
  isOwnWsReadOnlyTargetInCommand,
  maskSafeDiagReadInBypassCommand,
} = createBypassPolicyHelpers({
  hasSensitiveWrite, isSafeReadOnlyFind, isSafeReadOnlySed, extractUnquotedRedirectInfo, parseCmdOperands, isSafeDiagZipBuilderBody,
});
