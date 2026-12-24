// ─────────────────────────────────────────────────────────────────────
//  codex-guard-bypass-safe.mjs —— 全部放行模式段级 CA 证书与本包内置可执行文件安全遮蔽（L1）
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";
import {
  DANGEROUS_ENV_ASSIGN_RE, canonicalizeShortAliasesInText, collectShellSegments,
  extractHeredocBodies, isRgPre, isTokenRedirTarget, normShellPathToken,
  stripQuotedHeredocBodiesForParsing, tokenizeShell,
} from "./codex-guard-shell.mjs";
import {
  INTERP_MUTATE_STRICT_RE, INTERP_WRITE_CMDS, INTERP_WRITE_OP_RE, READ_ONLY_ALLOW, RO_OWN_WS_CMDS,
  canonicalizeAndroidShortAlias, expandAndroidDataAliases, isInlineInterpreterSeg, isOwnTrustedRuntimeExe,
} from "./codex-guard-bypass.mjs";

const SAFE_CA_CLIENTS = new Set("curl,wget,pip,pip3,git,npm,pnpm,yarn,uv,cargo,openssl".split(","));
const SAFE_CA_ENV_RE = /^(?:SSL_CERT_FILE|CURL_CA_BUNDLE|REQUESTS_CA_BUNDLE|NODE_EXTRA_CA_CERTS|GIT_SSL_CAINFO|PIP_CERT|AWS_CA_BUNDLE|DENO_CERT|CARGO_HTTP_CAINFO|NPM_CONFIG_CAFILE)=/i;
const SAFE_CA_FLAG_RE = /^(?:--?(?:cacert|ca-?cert(?:ificate)?|ca-?file|ca-?bundle|cert|in)|http\.sslcainfo)$/i;
const SAFE_CA_FLAG_EQ_RE = /^(?:--?(?:cacert|ca-?cert(?:ificate)?|ca-?file|ca-?bundle|cert|in)|(?:http\.)?sslcainfo)=/i;
const PREFIX_CA_CERT_RE = /\$(?:\{(?:PREFIX|TERMUX__PREFIX)\}|(?:PREFIX|TERMUX__PREFIX))\/etc\/(?:tls\/(?:cert|cacert)\.pem|ssl\/certs\/ca-certificates\.crt)(?=$|[\s"'`;|&<>()\]}:,])/g;
const PREFIX_CA_CERT_TEST_RE = /\$(?:\{(?:PREFIX|TERMUX__PREFIX)\}|(?:PREFIX|TERMUX__PREFIX))\/etc\/(?:tls\/(?:cert|cacert)\.pem|ssl\/certs\/ca-certificates\.crt)(?=$|[\s"'`;|&<>()\]}:,])/;
const PREFIX_CA_CERT_EXACT_RE = /^\$(?:\{(?:PREFIX|TERMUX__PREFIX)\}|(?:PREFIX|TERMUX__PREFIX))\/etc\/(?:tls\/(?:cert|cacert)\.pem|ssl\/certs\/ca-certificates\.crt)$/;
const PREFIX_RAW_MUTATE_RE = /\\\r?\n|(?:^|[\s;|&(`'"={:])(?:PREFIX|TERMUX__PREFIX)(?:\[[^\]]*\])?\s*(?:\+?=|:=)|(?:^|[\s;|&(`'"])(?:for|select)\s+(?:PREFIX|TERMUX__PREFIX)\b/;
const PREFIX_MUTATE_HEADS = new Set(["eval", "source", ".", "mapfile", "readarray", "read", "unset", "trap", "alias", "shopt", "enable", "let", "coproc", "getopts"]);
const PREFIX_DECL_HEADS = new Set(["export", "declare", "typeset", "local", "readonly"]);
const CA_RO_EXCLUDE = new Set(["echo", "printf"]);
const OWN_APP_RT_EXE_RE = /\/data\/(?:user\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)\/files\/app\/(?:bin|pre)\/([A-Za-z0-9._+-]+)(?=$|[\s"'`;|&<>()\]}:,])/g;
const OWN_APP_RT_EXACT_RE = /^\/data\/(?:user\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)\/files\/app\/(?:bin|pre)\/([A-Za-z0-9._+-]+)$/;
const APP_RT_RO_HEADS = new Set("ls,stat,file,ldd,readelf,llvm-readelf,objdump,llvm-objdump,nm,readlink,realpath,which,type".split(","));

export function isSafeRoPipeChain(segs, si, extraSafeCmds = null) {
  if (segs[si].nextOp !== "|") return true;
  if (si + 1 >= segs.length || segs[si + 1].prevOp !== "|") return false;
  for (let j = si + 1; j < segs.length && segs[j].prevOp === "|"; j++) {
    const ds = segs[j];
    const okCmd = Boolean(extraSafeCmds?.has(ds.headBase) || READ_ONLY_ALLOW.has(ds.headBase) || RO_OWN_WS_CMDS.has(ds.headBase));
    if (!okCmd || isRgPre(ds.headBase, ds.args)) return false;
    if (ds.toks.slice(0, ds.hi).some((x) => DANGEROUS_ENV_ASSIGN_RE.test(x) || /^(?:xargs|parallel|eval)$/.test(path.posix.basename(x).toLowerCase()))) return false;
    if (ds.nextOp === "|" && (j + 1 >= segs.length || segs[j + 1].prevOp !== "|")) return false;
    if (ds.nextOp !== "|") break;
  }
  return true;
}

export function isInterpMutatingSeg(seg, probe) {
  const txt = String(probe ?? "");
  if (INTERP_WRITE_OP_RE.test(txt) || INTERP_MUTATE_STRICT_RE.test(txt)) return true;
  if (/^(?:awk|gawk|mawk)$/.test(seg.headBase) && />>?/.test(txt)) return true;
  if (seg.headBase === "perl" && /\b(?:open|sysopen)\b/i.test(txt)) return true;
  return false;
}

function hasSegWriteRedir(seg) {
  const rtoks = Array.isArray(seg?.rawToks) ? seg.rawToks : [];
  for (let i = 0; i < rtoks.length; i++) {
    if (i === seg.wrapperPayloadIdx) continue;
    const rt = String(rtoks[i] || "");
    if (/^\d*(?:>\||&?>>?|<>)/.test(rt)) {
      const m = /^\d*(?:>\||&?>>?|<>)(.+)$/.exec(rt);
      const tgt = m ? m[1] : String(rtoks[i + 1] || "");
      if (!/^['"]?\/dev\/(?:null|zero|stdout|stderr)['"]?$/.test(tgt) && !/^&\d+$/.test(tgt)) return true;
    }
  }
  return false;
}

function isSafePrefixCaAssign(rawTok) {
  const rt = String(rawTok || "");
  if (/`|\$\(/.test(rt)) return false;
  const nt = normShellPathToken(rt);
  return SAFE_CA_ENV_RE.test(nt) && PREFIX_CA_CERT_EXACT_RE.test(nt.slice(nt.indexOf("=") + 1));
}

function hasPrefixShadowRisk(rawCmd, parseCmd, segs) {
  if (PREFIX_RAW_MUTATE_RE.test(rawCmd) || PREFIX_RAW_MUTATE_RE.test(parseCmd)) return true;
  const isUnsafeEnvArg = (rawTok, tok) => {
    const rt = String(rawTok || tok || ""), nt = normShellPathToken(tok);
    if (isSafePrefixCaAssign(rt)) return false;
    return /(?:PREFIX|TERMUX__PREFIX)/.test(nt)
      || /^-(?:[A-Za-z]*[iuS]|-(?:ignore-environment|unset|split-string)(?:=|$))/.test(nt)
      || /[$`{}]/.test(rt) || /[$`{}]/.test(nt);
  };
  for (const seg of segs) {
    const rtoks = Array.isArray(seg.rawToks) ? seg.rawToks : seg.toks;
    const normHead = path.posix.basename(normShellPathToken(seg.toks[seg.hi] || seg.headBase || "")).toLowerCase();
    if (PREFIX_MUTATE_HEADS.has(normHead)) return true;
    if (normHead === "printf") {
      for (let k = seg.hi + 1; k < seg.toks.length; k++) {
        const rt = String(rtoks[k] || seg.toks[k] || ""), na = normShellPathToken(seg.toks[k]);
        if (/^\d*(?:>\||&?>>?|<>|<<-?|<<<|<)$/.test(rt)) { k++; continue; }
        if (/^\d*(?:>\||&?>>?|<>|<<-?|<<<|<)/.test(rt)) continue;
        if (na === "--") break;
        if (/^-[A-Za-z]*v/.test(na) || /[$`{}]/.test(rt) || /[$`{}]/.test(na)) return true;
        if (!na.startsWith("-")) break;
      }
    }
    for (let k = 0; k < seg.hi; k++) {
      if (path.posix.basename(normShellPathToken(seg.toks[k] || "")).toLowerCase() === "env") {
        for (let j = k + 1; j < seg.hi; j++) {
          if (isUnsafeEnvArg(rtoks[j], seg.toks[j])) return true;
        }
        break;
      }
    }
    if (PREFIX_DECL_HEADS.has(normHead)) {
      for (let k = seg.hi + 1; k < seg.toks.length; k++) {
        const rt = String(rtoks[k] || seg.toks[k] || ""), na = normShellPathToken(seg.toks[k]);
        if (isSafePrefixCaAssign(rt)) continue;
        if (/(?:PREFIX|TERMUX__PREFIX)/.test(na) || /^-.*n/.test(na) || /[$`{}]/.test(rt) || /[$`{}]/.test(na)) return true;
      }
    }
    if (normHead === "env") {
      for (let k = seg.hi + 1; k < seg.toks.length; k++) {
        if (isUnsafeEnvArg(rtoks[k], seg.toks[k])) return true;
      }
    }
    for (let i = 0; i < seg.toks.length; i++) {
      if (i === seg.wrapperPayloadIdx) continue;
      const nt = normShellPathToken(seg.toks[i]);
      if (/^(?:PREFIX|TERMUX__PREFIX)(?:\[[^\]]*\])?(?:\+?=|:=)/.test(nt)) return true;
      if ((nt === "for" || nt === "select") && /^(?:PREFIX|TERMUX__PREFIX)$/.test(normShellPathToken(seg.toks[i + 1] || ""))) return true;
    }
  }
  return false;
}

/** 全部放行模式段级公共 CA 证书引用校验（仅放行纯只读、显式 TLS 客户端只读旗标与无环境写回的安全 TLS 环境变量） */
export function isBypassSafeCaCertInCommand(rawCmd, certPath, isBypassPureRo) {
  const isPrefixVar = PREFIX_CA_CERT_EXACT_RE.test(certPath);
  const parseCmd = stripQuotedHeredocBodiesForParsing(rawCmd);
  if (isPrefixVar && (PREFIX_RAW_MUTATE_RE.test(rawCmd) || PREFIX_RAW_MUTATE_RE.test(parseCmd))) return false;
  if (isBypassPureRo && !isPrefixVar) return true;
  const hereBody = extractHeredocBodies(rawCmd);
  if (tokenizeShell(parseCmd.trim()) === null) return false;
  const aliases = isPrefixVar ? [certPath] : expandAndroidDataAliases(canonicalizeAndroidShortAlias(certPath.replace(/\\/g, "/")));
  const hasCert = (s) => {
    const str = String(s || "");
    if (isPrefixVar) return str.includes(certPath) || PREFIX_CA_CERT_TEST_RE.test(str);
    const cn = canonicalizeShortAliasesInText(normShellPathToken(str));
    return aliases.some((a) => str.includes(a) || cn.includes(a));
  };
  if (hasCert(hereBody)) return false;
  const segs = collectShellSegments(parseCmd);
  if (!segs.length) return false;
  if (isPrefixVar && hasPrefixShadowRisk(rawCmd, parseCmd, segs)) return false;
  const caVars = new Set();
  let sawCert = false;
  for (let si = 0; si < segs.length; si++) {
    const seg = segs[si];
    const normHead = path.posix.basename(normShellPathToken(seg.toks[seg.hi] || seg.headBase || "")).toLowerCase();
    const isRo = !CA_RO_EXCLUDE.has(normHead) && !hasSegWriteRedir(seg)
      && (READ_ONLY_ALLOW.has(normHead) || RO_OWN_WS_CMDS.has(normHead))
      && !isRgPre(normHead, seg.args) && isSafeRoPipeChain(segs, si);
    for (let i = 0; i < seg.toks.length; i++) {
      if (i === seg.wrapperPayloadIdx || !hasCert(seg.toks[i])) continue;
      const t = seg.toks[i];
      sawCert = true;
      if (isTokenRedirTarget(seg.toks, i) || />/.test(t)) return false;
      if ((i < seg.hi || PREFIX_DECL_HEADS.has(normHead)) && SAFE_CA_ENV_RE.test(t)) {
        if (isPrefixVar && !PREFIX_CA_CERT_EXACT_RE.test(t.slice(t.indexOf("=") + 1))) return false;
        caVars.add(t.split("=")[0]);
        continue;
      }
      if (isRo && (!isPrefixVar || PREFIX_CA_CERT_EXACT_RE.test(t))) continue;
      if (SAFE_CA_CLIENTS.has(normHead) && i > seg.hi) {
        const prev = i > seg.hi + 1 ? seg.toks[i - 1] : "";
        if (SAFE_CA_FLAG_EQ_RE.test(t) && (!isPrefixVar || PREFIX_CA_CERT_EXACT_RE.test(t.slice(t.indexOf("=") + 1)))) continue;
        if (SAFE_CA_FLAG_RE.test(prev) && (!isPrefixVar || PREFIX_CA_CERT_EXACT_RE.test(t))) continue;
      }
      return false;
    }
  }
  if (!sawCert) return false;
  if (caVars.size) {
    if (/\$\{!/.test(rawCmd) || /\$\{!/.test(parseCmd)) return false;
    const vSrc = [...caVars].join("|");
    const shRefRe = new RegExp(`\\$\\{?(?:${vSrc})(?=$|[}\\/\\s"'\`;|&<>):-])`);
    for (let si = 0; si < segs.length; si++) {
      const seg = segs[si];
      const normHead = path.posix.basename(normShellPathToken(seg.toks[seg.hi] || seg.headBase || "")).toLowerCase();
      if (normHead === "printenv" || PREFIX_MUTATE_HEADS.has(normHead)) return false;
      const probe = `${seg.args.join(" ")} ${hereBody}`;
      if (INTERP_WRITE_CMDS.has(normHead)) {
        const isVersionOnly = seg.args.length === 1 && /^-(?:V|-version)$/.test(seg.args[0]);
        if (!isInlineInterpreterSeg(seg, false) && !isVersionOnly) return false;
        if (isInterpMutatingSeg(seg, probe)) return false;
      }
      const isAssign = PREFIX_DECL_HEADS.has(normHead);
      const isSafeVarRo = !hasSegWriteRedir(seg) && (READ_ONLY_ALLOW.has(normHead) || RO_OWN_WS_CMDS.has(normHead))
        && !isRgPre(normHead, seg.args) && isSafeRoPipeChain(segs, si);
      for (let i = 0; i < seg.toks.length; i++) {
        if (i === seg.wrapperPayloadIdx || !shRefRe.test(seg.toks[i])) continue;
        if ((i < seg.hi || isAssign) && SAFE_CA_ENV_RE.test(seg.toks[i]) && !isTokenRedirTarget(seg.toks, i) && !/>/.test(seg.toks[i])) continue;
        if (isTokenRedirTarget(seg.toks, i) || />/.test(seg.toks[i]) || !isSafeVarRo) return false;
      }
    }
  }
  return true;
}

/** 全部放行模式段级 $PREFIX/etc/tls/cert.pem 公共 CA 证书遮蔽（严禁 PREFIX 被重赋或用于非只读/非 TLS 客户端） */
export function maskSafePrefixCaCertInBypassCommand(rawCmd, ccProbeRaw, isBypassPureRo) {
  if (!PREFIX_CA_CERT_TEST_RE.test(ccProbeRaw) || PREFIX_RAW_MUTATE_RE.test(rawCmd)) return ccProbeRaw;
  return ccProbeRaw.replace(PREFIX_CA_CERT_RE, (m) => (
    isBypassSafeCaCertInCommand(rawCmd, m, isBypassPureRo) ? "OWN_CA_CERT" : m
  ));
}

/** 全部放行模式段级本包内置可执行文件（files/app/bin|pre/<exe>）遮蔽：仅当全命令每处引用均为安全命令头或无破坏下游的只读探查时放行 */
export function maskSafeOwnAppRtExeInBypassCommand(rawCmd, ccProbeRaw, ownPkgs) {
  if (!ownPkgs?.size || !/\/files\/app\/(?:bin|pre)\//i.test(ccProbeRaw)) return ccProbeRaw;
  if (/\/files\/app\/(?:bin|pre)\//i.test(extractHeredocBodies(rawCmd))) return ccProbeRaw;
  const parseCmd = stripQuotedHeredocBodiesForParsing(rawCmd);
  if (tokenizeShell(parseCmd.trim()) === null) return ccProbeRaw;
  const segs = collectShellSegments(parseCmd);
  if (!segs.length) return ccProbeRaw;
  let saw = false;
  for (let si = 0; si < segs.length; si++) {
    const seg = segs[si];
    for (let i = 0; i < seg.toks.length; i++) {
      if (i === seg.wrapperPayloadIdx || !/\/files\/app\/(?:bin|pre)\//i.test(seg.toks[i])) continue;
      const t = seg.toks[i], em = OWN_APP_RT_EXACT_RE.exec(t);
      saw = true;
      if (!em || !ownPkgs.has(em[1].toLowerCase()) || em[2] === "." || em[2] === ".." || isTokenRedirTarget(seg.toks, i)) return ccProbeRaw;
      if (i === seg.hi && isOwnTrustedRuntimeExe(t, ownPkgs)) continue;
      if (i > seg.hi && APP_RT_RO_HEADS.has(seg.headBase) && isSafeRoPipeChain(segs, si)) continue;
      return ccProbeRaw;
    }
  }
  return saw ? ccProbeRaw.replace(OWN_APP_RT_EXE_RE, (m, pkg, exe) => (ownPkgs.has(pkg.toLowerCase()) && exe !== "." && exe !== ".." ? "OWN_APP_RT_EXE" : m)) : ccProbeRaw;
}
