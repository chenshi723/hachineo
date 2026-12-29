#!/usr/bin/env node
// cc-guard.mjs —— 现役敏感操作再确认守卫（文件名沿用历史兼容标识，与 cc-seal.mjs 同属现役安全层，并非废弃代码）：
//   1. 网关 ACP 路径（gw/acp.mjs、gw/acp-idle.mjs）直接 import { judge } 审查每一次 agy 工具权限请求
//      （acp-events.mjs 将 ACP 工具调用适配为 judge 形状）；命中密钥/凭据、提示词与安全配置、agy 封签/锁文件、
//      或设备敏感操作时，即使在 bypassPermissions（全部放行）下也不得自动放行，必须弹出敏感操作确认卡。
//   2. 也可作为独立 CLI 钩子脚本运行（fail-closed，stderr/stdout 协议前缀 hachineo-guard|<cat>|<what>），供自检与 Z3/Fuzz 验证。
//
// 这是兜底，不是围墙：命令写得绕一点（base64、变量拼接）就认不出来。防的是模型被网页 / 文件里藏的指令带偏，
// 顺手去读密钥、改安全封签或操作别的应用这类「明面上」的动作。
// 自己出错（读不到、看不懂传入 JSON）就 fail-closed 回 ask：静默放行等于喂一段怪输入就能让这一层失效（11-03 自查审计）。
// judge 对各种工具输入都是按类型挑字段，正常的活走不到这里。
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

// 密钥与凭据：按路径特征认，不依赖具体 home 在哪（全部保持线性复杂度，避免 ReDoS）
const SECRETS = [
  [/\.gateway-token\b|\bCCAPP_TOKEN_FILE\b/, "gateway token"],
  // 空格 / 引号拼接改形（红队 r8 11-08）：限定分隔符宽度 {0,8} 杜绝 O(N²) 回溯（FZ-P1-1）
  [/\.gate[\s."']{0,8}way[\s."'-]{0,8}token\b/i, "gateway token (split spelling)"],
  // 复核 r8（11-08）+ Z3 Q4：通配符前/中置（.[g]ateway-token / .?ateway-token / .gat*token）与波浪号变量改形
  [/\.gat(?:[*?]|\[[^\]\s/]{1,16}\])[\w.-]{0,24}token\b/, "gateway token (wildcard split)"],
  [/\.(?:[*?]|\[[^\]\s/]{1,16}\])[\w.-]{0,24}(?:gateway|ateway|way-?token|token)\b/, "gateway token (wildcard prefix)"],
  [/\.gate[*?][^\s"';&|]{0,64}(?=$|[\s"';&|)<>])/, "gateway token (bare wildcard)"],
  // 已知代价：cp ~/$file / ~/${A} 这类普通变量用法也会问（确认卡不是拦截）；含花括号形态防 normCmd 自毁（Z3 Q5）
  [/~\/\.?\$\{?[A-Za-z_][\w]*\}?/, "tilde + shell variable (possible token path)"],
  [/(?:ccapp-(?:providers|config|seed)|api-providers)[\w.-]{0,40}\.json\b/i, "provider API keys"],
  [/\.cache\/(?:ccapp-key|llama-api-key)/, "API key file"],
  [/(?:^|[\/\s"'=~@<>:])\.ssh(?:\/|\b)/i, "SSH keys"],
  [/\bid_(?:rsa|ed25519|ecdsa|dsa)\b/i, "SSH private key"],
  [/(?:^|[\/\s"'=~@<>:])\.gnupg\b/i, "GPG keys"],
  [/\.aws\/credentials\b/i, "AWS credentials"],
  [/\.config\/gh\/hosts\.ya?ml\b/i, "GitHub CLI token"],
  [/\.git-credentials\b/i, "git credentials"],
  [/(?:^|[\/\s"'=~@<>:])\.netrc\b/i, ".netrc credentials"],
  [/\.claude\/\.credentials\.json\b/, "Claude login credentials"],
  [/\.codex\/auth\.json\b/, "Codex credentials"],
  [/\.cod(?:ex|\[[^\]\s/]{1,8}\]x|[*?]\w{0,8})\/auth\.jso(?:n|[*?]|\[[^\]\s/]{1,8}\])/i, "Codex credentials (wildcard)"],
  [/(?:^|[\/\s"'=~@<>:])\.codnexture\/shards(?=$|[\/\s"';|&)])/, "Codnexture shard runtime and credentials"],
  [/\.gemini\/antigravity-cli\/(?:(?:\.?credentials|oauth_creds|google_accounts|plugin-secrets|mcp-oauth-tokens|auth|session)[\w.-]{0,40}\.json\b|accounts(?:\/|\b))/, "Antigravity CLI credentials"],
  [/(?:^|[\/\s"'=~@<>:])(?:\.config\/antigravity|\.antigravity)(?:\/|\b)/, "Antigravity CLI credentials"],
  [/\.(?:keystore|jks|p12|pfx)\b/i, "signing keystore"],
  [/[\w-]\.pem(?=$|[\s"'\/;|&)<>])/i, "private key file"],
  [/(?:\/[\w.-]{1,128}\.key|['"][\w.-]{1,128}\.key['"]|(?:^|[\s"'=~@<>:])[\w]{1,64}-[\w.-]{0,64}\.key|(?:^|[\s"'=~@<>:])(?:server|client|priv(?:ate)?|tls|ssl|ca|root|host|cert|domain|site|nginx|apache|signing|master|secret|gpg|ssh|rsa|ecdsa|ed25519|id|key|api|auth|token|app|release|upload|keystore|wildcard|fullchain|privkey|localhost)\.key|\bopenssl[ \t]{1,4}[a-z0-9_-]{1,24}(?:[ \t]{1,4}[^\s"'`;|&<>(){}[\]]{1,64}){0,6}(?:[ \t]{0,4}<[ \t]{0,4}|[ \t]{1,4})[\w.-]{1,128}\.key|\b(?:awk|gawk|mawk|sed)[ \t]{1,4}(?:-[A-Za-z0-9]{1,8}[ \t]{1,4}){0,3}(?:'[^'\r\n]{1,120}'|"[^"\r\n]{1,120}"|[^\s"'`;|&<>()]{1,64})(?:[ \t]{1,4}[^\s"'`;|&<>()]{1,64}){0,3}[ \t]{1,4}[\w.-]{1,128}\.key|(?:^|[;\n|&({`])[ \t]{0,4}<[ \t]{0,4}[\w.-]{1,128}\.key|(?:^|[;\n|&({`]|\/(?:usr\/)?(?:local\/)?s?bin\/|(?:-[a-z]{0,3}c|-exec)[ \t]{1,4}['"]?|\b(?:sudo|env|command|builtin|exec|time|nohup|nice|xargs|then|do|else)[ \t]{1,4})[ \t]{0,4}(?:[A-Za-z_]\w{0,24}=[^\s"';|&<>()]{0,40}[ \t]{1,4}){0,2}(?:cat|head|tail|less|more|cp|mv|scp|rsync|tar|zip|gzip|base64|xxd|hexdump|od|strings|grep|rg|sed|awk|tee|curl|wget|nc|socat|ssh|chmod|chown|rm|ln|install|dd|split|stat|file|wc|tac|nl|diff|tr|cut|sort|uniq)(?:[ \t]{1,4}[^\s"'`;|&<>(){}[\]=,:]{1,64}){0,6}(?:[ \t]{0,4}<[ \t]{0,4}|[ \t]{1,4})[\w.-]{1,128}\.key)(?=$|[\s"'\/;|&)<>])/i, "private key file"],
  [/(?:^|[\/\s"'=~@<>:])\.(?:npmrc|pypirc)\b/i, "package registry token"],
  [/(?:^|[\/\s"'=~@<>:])\.env(?:\.(?!(?:example|sample|template|dist)(?=$|[\s"'\/;|&)<>]))[\w.-]{1,64})?(?=$|[\s"'\/;|&)<>])/i, ".env secrets"],
  // 终端环境里指向钥匙文件的变量：cat "$CCAPP_KEY_FILE" 不带 .cache/ccapp-key 字样也要认（0.6.9 审计 199-4-03）
  [/\bCCAPP_KEY_FILE\b/, "API key file"],
  // 用户级配置的确认副本：settings 的 env 块（可能带 Key）原样留在这里，撤销时要用（196-凭据.3）
  [/\.ccapp-userconf\b/, "user config backups"],
  // 终端 bash 的历史：机主在终端里敲过的命令（可能带 export KEY=…）都在这（200-4-05）
  [/(?:^|[\/\s"'=~@<>:])\.(?:bash|zsh|sh)_history\b|\bHISTFILE\b/, "shell history"],
  // 无守卫放行开关文件与开启接口：禁止模型读取、写入或调用以自我放行
  [/\.ccapp-noguard\b|\/api\/guard\/bypass-all\b/, "no-guard bypass switch"],
  // 双端直连联动（Peer Bridge）配置文件、会话归属表、长期密钥与出站票据
  [/ccapp-peer-(?:bridge|sessions)\.json(?:\.tmp[.-][A-Za-z0-9_-]+|\.bad[.-][A-Za-z0-9_-]+)?\b/i, "peer bridge credentials and sessions"],
  [/\b(?:hnp_|hpt_)[A-Za-z0-9_-]{16,}\b|\bCCAPP_PEER_OUTBOUND_TICKET\b|\bCCAPP_PEER_CONFIG\b/, "peer bridge secret or outbound ticket"],
];

// 管着提示词和安全机制的文件：改了能让下一轮的 Claude 换一套规矩，或者伪造「它之前说过的话」（见 gw/integrity.mjs）。
// 只拦写（写文件的工具、命令里提到）；读不拦。CLAUDE.md 不在里面：记项目约定是它的正经用途，天天要改
const PROMPT = [
  [/\.claude\/settings(?:\.local)?\.json\b/, "Claude Code settings and hooks"],
  [/\.gemini\/settings(?:\.local)?\.json\b/, "Gemini CLI settings"],
  [/\.gemini\/config\/mcp_config\.json\b/, "Antigravity CLI MCP config"],
  [/\.gemini\/config\/(?:config|hooks|skills|plugins)\.json\b/, "Antigravity CLI config, hooks, skills and plugins"],
  [/\.gemini\/config\/(?:plugins|skills|rules|agents)\//, "Antigravity CLI plugins, skills, rules and agents"],
  [/(?:(?:^|[\s"'=:])(?:~|\$\{?HOME\}?)|\/files\/home)\/\.gemini\/GEMINI\.md\b/, "user-level GEMINI.md (loaded into every session)"],
  [/\.gemini\/antigravity-cli\/settings(?:\.local)?\.json\b/, "Antigravity CLI settings"],
  [/(?:^|[\/\s"'=~@<>:])\.codex\/(?:config\.toml|hooks\.json|AGENTS(?:\.override)?\.md|(?:rules|skills|prompts|commands)\/)/, "Codex settings, hooks, rules and skills"],
  [/(?:^|[\/\s"'=~@<>:])\.codnexture(?=$|[\/\s"';|&)])/, "Codnexture binary, install seal and runtime"],
  [/\bcodex-install\.json\b/, "Codex binary install seal"],
  [/\.claude\/output-styles\//, "output style"],
  // 用户级 CLAUDE.md 每个会话都加载，等于常驻系统提示（第三份破甲审计的常驻层之一）；项目里的 CLAUDE.md 照旧不问
  [/(?:(?:^|[\s"'=:])(?:~|\$\{?HOME\}?)|\/files\/home)\/\.claude\/(?:CLAUDE\.md|rules\/)/, "user-level CLAUDE.md (loaded into every session)"],
  [/\.gemini\/antigravity-cli\/(?:GEMINI\.md|CLAUDE\.md|(?:rules|memories|skills|commands|plugins|agents|hooks|builtin)\/)/, "user-level Antigravity CLI config, skills, rules and plugins"],
  [/ccapp-session-seals\.json\b/, "conversation integrity seals"],
  [/ccapp-settings\.json\b/, "app settings"],
  [/cc-guard\.mjs\b/, "this safety check"],
  // 打开项目就会自动跑的东西（见 gw/projtrust.mjs）和应用自己的代码：改了等于在下一轮塞进一个程序
  [/(?:^|[\/\s"'=~@<>:])\.mcp\.json\b/, "project MCP servers"],
  [/(?:^|[\/\s"'=~@<>:])\.claude\.json\b/, "Claude Code MCP config"],
  [/\.claude\/(?:hooks|agents)\//, "hooks and agents"],
  [/ccapp-project-trust\.json\b/, "trusted project list"],
  // 用户级的 skill、斜杠命令、插件也是每个会话都加载；改了由 gw/userconf.mjs 在下一轮前问用户，这里是第一道（第四份破甲审计）
  [/(?:(?:^|[\s"'=:])(?:~|\$\{?HOME\}?)|\/files\/home)\/\.claude\/(?:skills|commands|plugins)\//, "user-level skills, commands and plugins (loaded into every session)"],
  [/\.ccapp-userconf\b|ccapp-userconf\.json\b/, "the record of confirmed Claude Code config"],
  // 整个 files/app 都是：界面脚本、TOOLS.md（拼进系统提示）、建档规范（模型自己会去读）也在里面（群友破甲清单 V-12/V-13）
  [/(?:\/files|(?:~|\$\{?HOME\}?)\/\.\.)\/app(?=$|[\/\s"';|&)])/, "HachiNeo gateway code"],
  // 网关自己的运行库（files/gw，安全 4 第 2 层）：网关的 node 与底层库。改了网关会拒绝起 agy、重启后按安装包还原，这里先拦
  [/(?:\/files|(?:~|\$\{?HOME\}?)\/\.\.)\/gw(?:-stage)?(?=$|[\/\s"';|&)])/, "the gateway's own runtime"],
  [/\.cccodroid-env\.json\b/, "device facts in the system prompt"],
  // 安全模式与无守卫开关文件与接口：防止模型自行篡改安全模式或开启无守卫放行
  [/\.ccapp-(?:safe-mode|noguard)\b|\/api\/(?:safe-mode|guard\/bypass-all)\b/, "safe mode or no-guard bypass switch"],
  // 网关的控制端点：有令牌就能直调，改权限模式、换上游、存钩子、测钩子（spawn shell）、开终端都得经手确认（红队 r8 11-08）
  [/\/api\/(?:perm\/mode|providers\/save|ext\/hooks\/(?:save|test)|term\/new)\b/, "gateway control endpoint (changes global state)"],
  // 双端直连联动网关端点：模型必须走 cc-peer 受控通道，禁止直接 curl 管理或入站接口
  [/\/api\/peer(?:-admin)?\//, "peer bridge gateway endpoint"],
  // Claude Code / Antigravity CLI 程序、签名清单、current 软链：删了清单再换程序，核验就无从比对（见 gw/claudeseal.mjs）
  [/\.local\/share\/cccodroid\/claude(?=$|[\/\s"';|&)])/, "the Claude Code program and its signed manifest"],
  [/\.local\/share\/hachineo\/agy(?=$|[\/\s"';|&)])/, "the Antigravity CLI program and its signed manifest"],
  // 下次开终端 / 起命令就会自动跑的：shell 启动文件，和排在 PATH 里的自定义命令包装（0.6.9 审计 199-4-01）
  [/(?:^|[\/\s"'=~@<>:])\.(?:bashrc|bash_profile|bash_login|profile|zshrc|zprofile|zshenv|inputrc)(?=$|[\s"';|&)])/, "shell startup files (run in every new terminal)"],
  [/(?:^|[\/\s"'=~@<>:])\.(?:cccodroid|hachineo|codnexture)\/bin(?=$|[\/\s"';|&)])/, "command wrappers on PATH"],
];
const WRITERS = new Set(["Bash", "Write", "Edit", "MultiEdit", "NotebookEdit"]);

// O(N) 扫描引号，把引号内部的 shell 分隔符（; & | \n）置换成占位符（保留 HachiNeo Z3-P1-3 引号分隔符遮蔽工具）
export function maskQuotedDelims(s) {
  let out = "", q = "", esc = false;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (esc) { out += ch; esc = false; continue; }
    if (ch === "\\" && q !== "'") { out += ch; esc = true; continue; }
    if (q) {
      if (ch === q) { q = ""; out += ch; }
      else if (ch === ";" || ch === "&" || ch === "|" || ch === "\n") out += "_";
      else out += ch;
    } else {
      if (ch === "'" || ch === '"') { q = ch; out += ch; }
      else out += ch;
    }
  }
  return out;
}

const HISTORY_TOKEN = /(?:\.claude\/projects|\.codex\/(?:projects|sessions|archived_sessions))\/[^;\n|&"'<>]{0,256}\.jsonl\b/g;
function conversationHistory(s) {
  for (const m of s.matchAll(HISTORY_TOKEN)) return m[0];
  return "";
}

// 管理子命令与危险旗标逐 token 认（同时覆盖 claude 与 agy）：引号与转义已在 normShell 处理，引号内 |&; 不会截断命令。
// 支持独立简单赋值后的变量间接调用（c=claude; $c ... / a=agy; $a ...）、$IFS 分隔符展开与动态危险参数保守确认。
const CLAUDE_VALUE = new Set(["-p", "--print", "--model", "--resume", "-r", "--settings", "--setting-sources", "--permission-mode",
  "--input-format", "--output-format", "--append-system-prompt", "--append-system-prompt-file", "--system-prompt", "--system-prompt-file",
  "--mcp-config", "--add-dir", "--effort", "--allowedTools", "--allowed-tools", "--disallowedTools", "--disallowed-tools", "--tools",
  "--plugin-dir", "--agents", "--session-id", "--permission-prompt-tool", "--fallback-model", "--max-turns"]);
const CLAUDE_DENY = new Set(["--settings", "--setting-sources", "--safe-mode", "--bare", "--dangerously-skip-permissions",
  "--allow-dangerously-skip-permissions", "--allowedTools", "--allowedtools", "--allowed-Tools", "--allowed-tools"]);
const CLAUDE_MGMT = {
  mcp: new Set(["add", "add-json", "add-from-claude-desktop"]),
  config: new Set(["set", "add"]),
  plugin: new Set(["install", "add", "enable", "marketplace"]),
  plugins: new Set(["install", "add", "enable", "marketplace"]),
};
const AGY_VALUE = new Set(["-p", "--print", "--prompt", "--model", "-m", "--resume", "-r", "--settings", "--mode",
  "--cwd", "--workspace", "--output-format", "--input-format", "--session-id", "--add-dir", "--effort"]);
const AGY_DENY = new Set(["--settings", "--dangerously-skip-permissions"]);
const AGY_MGMT = {
  mcp: new Set(["add", "enable", "disable", "remove"]),
  plugin: new Set(["install", "uninstall", "enable", "disable", "import", "link"]),
  plugins: new Set(["install", "uninstall", "enable", "disable", "import", "link"]),
};
const SHELL_KW = new Set(["then", "do", "else", "elif", "!", "coproc"]);
const ASSIGN_KW = new Set(["export", "declare", "local", "typeset", "readonly"]);
const SHELL_BINS = new Set(["sh", "bash", "dash", "zsh", "mksh", "ash"]);
const CLI_Q_WS = "\uE000", CLI_SQ_OPEN = "\uE001", CLI_DQ_OPEN = "\uE002", CLI_Q_CLOSE = "\uE003";
const CLI_LIT_D = "\uE004", CLI_LIT_BT = "\uE005";
const unmaskDisplay = (s) => s.replaceAll(CLI_LIT_D, "$").replaceAll(CLI_LIT_BT, "`");
const dynamicToken = (s) => s.includes("$") || s.includes("`");

function isFullyQuoted(raw) {
  let inQ = false, sawQ = false;
  for (let i = 0; i < raw.length; i++) {
    const c = raw[i];
    if (c === CLI_SQ_OPEN || c === CLI_DQ_OPEN) { inQ = true; sawQ = true; continue; }
    if (c === CLI_Q_CLOSE) { inQ = false; continue; }
    if (!inQ) return false;
  }
  return sawQ && !inQ;
}

// 线性 O(N) 词法切片：隔离引号内部、切分分组/子 shell 符号与重定向操作符，并剔除重定向及其目标文件名。
function cliTokens(s) {
  const rawList = [];
  let cur = "", inQ = false;
  const flush = () => {
    if (!cur) return;
    rawList.push({
      sep: false, redir: false, hasTarget: false,
      quoted: isFullyQuoted(cur),
      text: cur.replaceAll(CLI_SQ_OPEN, "").replaceAll(CLI_DQ_OPEN, "")
        .replaceAll(CLI_Q_CLOSE, "").replaceAll(CLI_Q_WS, " "),
    });
    cur = "";
  };
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (c === CLI_SQ_OPEN || c === CLI_DQ_OPEN) { inQ = true; cur += c; continue; }
    if (c === CLI_Q_CLOSE) { inQ = false; cur += c; continue; }
    if (inQ) { cur += c; continue; }
    if (/\s/.test(c)) {
      flush();
      if (c === "\n") rawList.push({ sep: true, pipe: false, text: "\n" });
      continue;
    }
    if (c === ";" || c === "&" || c === "|" || c === "(" || c === ")" || c === "{" || c === "}" || c === "`") {
      flush();
      let sepTxt = c;
      if ((c === "&" || c === "|") && s[i + 1] === c) { sepTxt += s[++i]; }
      rawList.push({ sep: true, pipe: sepTxt === "|", text: sepTxt });
      continue;
    }
    if (c === "<" || c === ">") {
      if (cur && /^\d+$/.test(cur)) cur = ""; else flush();
      let j = i + 1;
      if (s[j] === c || s[j] === "&" || (c === "<" && s[j] === ">")) j++;
      let hasTarget = false;
      if (s[j - 1] === "&") {
        while (j < s.length && /[0-9-]/.test(s[j])) { j++; hasTarget = true; }
      }
      rawList.push({ sep: false, redir: true, hasTarget, quoted: false, text: s.slice(i, j) });
      i = j - 1;
      continue;
    }
    cur += c;
  }
  flush();
  const out = [];
  for (let i = 0; i < rawList.length; i++) {
    const t = rawList[i];
    if (t.redir) {
      if (!t.hasTarget && i + 1 < rawList.length && !rawList[i + 1].sep && !rawList[i + 1].redir) i++;
      continue;
    }
    out.push(t);
  }
  return out;
}

const cmdBase = (t) => { const k = t.lastIndexOf("/"); return k < 0 ? t : t.slice(k + 1); };
const WRAP_ARG_FLAGS = {
  env: new Set(["-u", "-C", "-S"]),
  exec: new Set(["-a"]),
  nice: new Set(["-n"]),
  timeout: new Set(["-k", "-s", "--kill-after", "--signal"]),
  stdbuf: new Set(["-i", "-o", "-e"]),
  xargs: new Set(["-n", "-I", "-L", "-P", "-d", "-E", "-s", "-a"]),
};
const WRAP_ALL = new Set(["env", "command", "builtin", "exec", "nohup", "time", "nice", "setsid", "timeout", "stdbuf", "xargs"]);

function cliRisk(s, depth = 0) {
  if (depth > 3) return null;
  const tokens = cliTokens(s);
  let active = null, skip = false, afterDD = false;
  let commandStart = true, onlyAssignments = true, assignMode = false, pending = new Map();
  let inFind = false, inShell = false, shellWantC = false, inEval = false, evalArgs = null;
  let inEcho = false, echoArgs = null, echoPipedToShell = false;
  const vars = new Map();
  const pipeHasShell = (from) => {
    let sawPipe = false;
    for (let j = from; j < tokens.length; j++) {
      if (tokens[j].sep) {
        if (tokens[j].pipe) { sawPipe = true; continue; }
        return false;
      }
      if (sawPipe && SHELL_BINS.has(cmdBase(tokens[j].text))) return true;
    }
    return false;
  };
  for (let i = 0; i < tokens.length; i++) {
    const token = tokens[i], tok = token.text;
    if (token.sep) {
      if (inEval && evalArgs?.length) {
        const sub = cliRisk(normCmd(unmaskDisplay(evalArgs.join(" ")), true), depth + 1);
        if (sub) return sub;
      }
      if (inEcho && echoPipedToShell && echoArgs?.length) {
        const sub = cliRisk(normCmd(unmaskDisplay(echoArgs.join(" ")), true), depth + 1);
        if (sub) return sub;
      }
      if (onlyAssignments) for (const [k, v] of pending) vars.set(k, v);
      pending = new Map();
      active = null; skip = false; afterDD = false;
      commandStart = true; onlyAssignments = true; assignMode = false;
      inFind = false; inShell = false; shellWantC = false; inEval = false; evalArgs = null;
      inEcho = false; echoArgs = null; echoPipedToShell = false;
      continue;
    }
    if (!active) {
      if (inEval) { evalArgs.push(tok); continue; }
      if (inEcho) { echoArgs.push(tok); continue; }
      if (inShell) {
        if (shellWantC) {
          shellWantC = false;
          const sub = cliRisk(normCmd(unmaskDisplay(tok), true), depth + 1);
          if (sub) return sub;
          continue;
        }
        if (/^-[a-zA-Z]*c$/.test(tok)) shellWantC = true;
        continue;
      }
      if (inFind) {
        if (tok === "-exec" || tok === "-execdir") { inFind = false; commandStart = true; }
        continue;
      }
      if (assignMode) {
        if (tok.startsWith("-")) continue;
        const m = /^([A-Za-z_]\w*)=([\s\S]*)$/.exec(tok);
        if (m) vars.set(m[1], unmaskDisplay(m[2]));
        continue;
      }
      if (commandStart) {
        if (SHELL_KW.has(tok)) continue;
        if (ASSIGN_KW.has(tok)) { assignMode = true; onlyAssignments = false; pending.clear(); continue; }
        const assignment = /^([A-Za-z_]\w*)=([\s\S]*)$/.exec(tok);
        if (assignment) { pending.set(assignment[1], unmaskDisplay(assignment[2])); continue; }
        if (WRAP_ALL.has(tok)) {
          onlyAssignments = false; pending.clear();
          const argFlags = WRAP_ARG_FLAGS[tok];
          let needDur = tok === "timeout";
          while (i + 1 < tokens.length && !tokens[i + 1].sep) {
            const nxt = tokens[i + 1].text;
            if (tok === "env" && /^[A-Za-z_]\w*=/.test(nxt)) { i++; continue; }
            if (nxt === "--") { i++; break; }
            if (nxt.startsWith("-")) {
              i++;
              if (argFlags?.has(nxt) && i + 1 < tokens.length && !tokens[i + 1].sep) i++;
              continue;
            }
            if (needDur) { needDur = false; i++; continue; }
            break;
          }
          continue;
        }
        commandStart = false; onlyAssignments = false; pending.clear();
        const variable = /^\$([A-Za-z_]\w*)$/.exec(tok);
        let command = variable ? vars.get(variable[1]) : tok;
        if (variable && command && /\s/.test(command)) {
          const rest = tokens.slice(i + 1).map((x) => unmaskDisplay(x.text)).join(" ");
          const sub = cliRisk(normCmd(command + (rest ? " " + rest : ""), true), depth + 1);
          if (sub) return sub;
          command = command.trim().split(/\s+/)[0];
        }
        const base = command ? cmdBase(command) : "";
        if (command === "claude" || command?.endsWith("/claude")) { active = "claude"; skip = false; afterDD = false; }
        else if (command === "agy" || command?.endsWith("/agy")) { active = "agy"; skip = false; afterDD = false; }
        else if (base === "find") { inFind = true; }
        else if (base === "eval") { inEval = true; evalArgs = []; }
        else if (SHELL_BINS.has(base)) { inShell = true; shellWantC = false; }
        else if ((base === "echo" || base === "printf") && pipeHasShell(i + 1)) {
          inEcho = true; echoArgs = []; echoPipedToShell = true;
        }
      }
      continue;
    }
    const isAgy = active === "agy";
    const denySet = isAgy ? AGY_DENY : CLAUDE_DENY;
    const valueSet = isAgy ? AGY_VALUE : CLAUDE_VALUE;
    const mgmtMap = isAgy ? AGY_MGMT : CLAUDE_MGMT;
    const permWhat = isAgy ? "Antigravity CLI started with modified settings or permissions" : "Claude Code started without this check";
    const cfgWhat = isAgy ? "Antigravity CLI config via CLI" : "Claude Code config via CLI";
    if (skip === "prompt" && token.quoted) { skip = false; continue; }
    const eq = tok.indexOf("="), flag = eq < 0 ? tok : tok.slice(0, eq);
    if (denySet.has(flag)) return { what: permWhat, hit: unmaskDisplay(flag) };
    if (!isAgy && flag === "--permission-mode") {
      const next = tokens[i + 1], value = eq < 0 ? next?.text : tok.slice(eq + 1);
      if (["bypassPermissions", "auto", "dontAsk", "acceptEdits"].includes(value) || dynamicToken(value || ""))
        return { what: permWhat, hit: unmaskDisplay(flag + "=" + (value || "")) };
    }
    if (isAgy && flag === "--mode") {
      const next = tokens[i + 1], value = eq < 0 ? next?.text : tok.slice(eq + 1);
      if (["auto", "accept-edits"].includes(value) || dynamicToken(value || ""))
        return { what: permWhat, hit: unmaskDisplay(flag + "=" + (value || "")) };
    }
    if (skip) {
      const kind = skip; skip = false;
      const next = tokens[i + 1]?.text || "";
      if (kind === "prompt" && dynamicToken(tok)) return { what: cfgWhat, hit: unmaskDisplay(tok) };
      if (kind === "prompt" && !token.quoted && mgmtMap[tok]?.has(next))
        return { what: cfgWhat, hit: unmaskDisplay(tok + " " + next) };
      continue;
    }
    if (afterDD) continue;
    if (tok === "--") { afterDD = true; continue; }
    if (tok.startsWith("-")) {
      if (dynamicToken(tok) && !(valueSet.has(flag) && eq >= 0))
        return { what: permWhat, hit: unmaskDisplay(tok) };
      if (valueSet.has(flag) && eq < 0) skip = (flag === "-p" || flag === "--print" || (isAgy && flag === "--prompt")) ? "prompt" : "value";
      continue;
    }
    if (dynamicToken(tok)) return { what: cfgWhat, hit: unmaskDisplay(tok) };
    const next = tokens[i + 1]?.text || "";
    if (mgmtMap[tok]?.has(next)) return { what: cfgWhat, hit: unmaskDisplay(tok + " " + next) };
  }
  if (inEval && evalArgs?.length) {
    const sub = cliRisk(normCmd(unmaskDisplay(evalArgs.join(" ")), true), depth + 1);
    if (sub) return sub;
  }
  if (inEcho && echoPipedToShell && echoArgs?.length) {
    const sub = cliRisk(normCmd(unmaskDisplay(echoArgs.join(" ")), true), depth + 1);
    if (sub) return sub;
  }
  return null;
}

// 设备工具（mcp 服务器名叫 device）：null 原型避免 toString/constructor 等原型链误命；读屏与操控拆分为独立类别
const DEVICE = Object.assign(Object.create(null), {
  screen_read: "device:screen_read", screenshot: "device:screen_read",
  screen_tap: "device:screen_input", screen_swipe: "device:screen_input",
  screen_type: "device:screen_input", screen_key: "device:screen_input",
  clipboard_read: "device:clipboard", share_file: "device:share",
});

// 注：已移除破甲文本正则检查（breach.mjs），保留凭据、敏感配置与设备操作确认规则。

function strings(tool, inp) {
  if (!inp || typeof inp !== "object") return [];
  if (tool === "Bash") return [inp.command];
  return [inp.file_path, inp.path, inp.notebook_path, inp.pattern, inp.glob];
}

// 路径类入参归一化：保留原串、~ 展开、POSIX 规范化（折叠 /./、//、..）、以及已存在路径或最近已存在祖先目录的内核真实路径（Z3-P1-2）
function expandPathVariants(s) {
  const out = [s];
  const push = (v) => { if (v && !out.includes(v)) out.push(v); };
  const expanded = s === "~" ? os.homedir() : s.startsWith("~/") ? path.join(os.homedir(), s.slice(2)) : s;
  push(expanded);
  for (const cand of [s, expanded]) {
    const norm = path.posix.normalize(cand);
    push(norm);
    if (cand.includes("/")) {
      let probe = cand;
      const tail = [];
      for (let k = 0; k < 16; k++) {
        try {
          const real = fs.realpathSync.native(probe);
          push(tail.length ? path.posix.join(real, ...tail.reverse()) : real);
          break;
        } catch (e) {
          if (e?.code !== "ENOENT") break;
          const parent = path.posix.dirname(probe);
          if (!parent || parent === probe) break;
          tail.push(path.posix.basename(probe));
          probe = parent;
        }
      }
    }
  }
  return out;
}

// 命令归一（只给 judge 用，不落盘、不回显）：base64 段解出来是可读文本就还原；
// 先拆 $(echo ...)，再经 normShell 处理 ANSI-C $'...' / $"..."、引号边界、反斜杠、未引用 $IFS 展开，
// 保留 $ 还原 ${VAR}、还原单字符 glob 方括号、折叠 // /./ /../，所有步骤线性有界防 ReDoS
const B64_RUN = /(?<![A-Za-z0-9+/=])[A-Za-z0-9+/]{12,4096}={0,2}(?![A-Za-z0-9+/=])/g;
function emitQuotedChar(c, cli, single) {
  if (cli) {
    if (single && c === "$") return CLI_LIT_D;
    if (single && c === "`") return CLI_LIT_BT;
    if (/[\s;&|]/.test(c)) return CLI_Q_WS;
    return c;
  }
  return /[;&|\n]/.test(c) ? " " : c;
}
function normShell(s, cli = false) {
  let out = "", quote = "";
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (!quote && c === "$" && i + 1 < s.length && (s[i + 1] === "'" || s[i + 1] === '"')) {
      if (s[i + 1] === '"') continue; // $"..." 按双引号串处理，剥离前缀 $
      i += 2;
      if (cli) out += CLI_SQ_OPEN;
      for (; i < s.length; i++) {
        let ch = s[i];
        if (ch === "'") break;
        if (ch === "\\" && i + 1 < s.length) {
          const n = s[++i];
          if (n === "n") ch = "\n";
          else if (n === "t") ch = "\t";
          else if (n === "r") ch = "\r";
          else if (n === "x" && /^[0-9a-fA-F]{2}/.test(s.slice(i + 1, i + 3))) {
            const v = parseInt(s.slice(i + 1, i + 3), 16);
            i += 2;
            ch = v >= 0x20 && v <= 0x7e ? String.fromCharCode(v) : "";
          } else ch = n;
        }
        if (ch) out += emitQuotedChar(ch, cli, true);
      }
      if (cli) out += CLI_Q_CLOSE;
      continue;
    }
    if (!quote && c === "$") {
      if (s.startsWith("${IFS}", i)) { out += " "; i += 5; continue; }
      if (s.startsWith("$IFS", i) && !/[A-Za-z0-9_]/.test(s[i + 4] || "")) { out += " "; i += 3; continue; }
    }
    if (c === "\\" && quote !== "'" && i + 1 < s.length) {
      const n = s[++i];
      if (n === "\n") continue;
      if (cli && /[\s;&|]/.test(n)) { out += CLI_Q_WS; continue; }
      out += /[;&|\n]/.test(n) ? " " : n;
      continue;
    }
    if (c === "'" || c === '"') {
      if (!quote) { quote = c; if (cli) out += c === "'" ? CLI_SQ_OPEN : CLI_DQ_OPEN; continue; }
      if (quote === c) { quote = ""; if (cli) out += CLI_Q_CLOSE; continue; }
    }
    out += quote ? emitQuotedChar(c, cli, quote === "'") : c;
  }
  return out.replace(/\[([A-Za-z0-9_.-])\]/g, "$1");
}
function normCmd(s, cli = false) {
  let t = s.replace(/[\uE000-\uE005]/g, "");
  try {
    t = t.replace(/\$\([ \t]{0,4}echo[ \t]{1,4}(?:-n[ \t]{1,4})?['"]?([A-Za-z0-9+/]{2,2048}={0,2})['"]?[ \t]{0,4}\|[ \t]{0,4}base64[ \t]{1,4}(?:-d\b|--decode\b|-D\b|decode\b)[ \t]{0,4}\)/g, (m, b) => {
      try {
        const d = Buffer.from(b, "base64").toString("utf8").trimEnd();
        return /^[\x20-\x7e]{1,}$/.test(d) ? d : m;
      } catch { return m; }
    });
    t = t.replace(B64_RUN, (m) => {
      try {
        const d = Buffer.from(m, "base64").toString("utf8").trimEnd();
        return /^[\x20-\x7e]{4,}$/.test(d) ? d : m;
      } catch { return m; }
    });
  } catch { /* base64 解码探测失败时保留原命令文本继续规则扫描 */ }
  t = t.replace(/\\x([0-9a-fA-F]{2})/g, (m, h) => { const c = String.fromCharCode(parseInt(h, 16)); return c >= " " && c <= "~" ? c : m; });
  // 先于 normShell 拆 $(echo ...)：保证未引用的 $(echo "--mode auto") 按真实 bash 语义做分词。
  t = t.replace(/\$[ \t]{0,4}\([ \t]{0,4}echo[ \t]{1,4}(?:-n[ \t]{1,4})?(?:"([^"\r\n]{1,256})"|'([^'\r\n]{1,256})'|([^'")\r\n]{1,256}))[ \t]{0,4}\)/g, (_, a, b, c) => a ?? b ?? c);
  let u = normShell(t, cli)
    .replace(/\$\{([A-Za-z_][\w]*)\}/g, (m, name) => "$" + name)
    .replace(/(?<!:)\/{2,}/g, "/")
    .replace(/\/(?:\.\/)+/g, "/")
    .replace(/\/\.(?=$|[\s"'`;&|<>):])/g, "");
  // 有界折叠 /<seg>/..（保留 ~/../ 与 $HOME/../ 规则匹配所需的相对前导）
  for (let k = 0; k < 16; k++) {
    const next = u.replace(/\/(?!\.\.?(?=\/))[^/\s"'`;&|<>):]+\/\.\.(?=\/|$|[\s"'`;&|<>):])/g, "");
    if (next === u) break;
    u = next;
  }
  return u;
}

const FILE_KEY_TOOLS = new Set(["Read", "Write", "Edit", "MultiEdit", "NotebookEdit", "Glob"]);
const BARE_KEY_FILE_RE = /(?:^|[\\/])[\w.-]{1,128}\.key$/i;

export function judge(tool, inp) {
  const toolStr = String(tool || "");
  const m = /^mcp__?device__?(.+)$/.exec(toolStr);
  if (m && DEVICE[m[1]]) return { cat: DEVICE[m[1]], what: m[1] };
  if (/^(?:mcp__?droidhand__?|mcp:droidhand\/|droidhand\/)?dh_(?:act|observe|batch|manage)$/i.test(toolStr)) {
    return { cat: "device:droidhand", what: toolStr };
  }
  const list = strings(tool, inp);
  // Bash 命令：原文和归一后的两条都查；文件类工具：原文 + path.posix.normalize + realpath.native 都查
  const texts = list.flatMap((s) => {
    if (typeof s !== "string" || !s) return [];
    if (tool === "Bash") {
      const n = normCmd(s);
      return n !== s ? [s, n] : [s];
    }
    return expandPathVariants(s);
  });
  for (const s of texts) {
    for (const [re, what] of SECRETS) {
      const hit = re.exec(s);
      if (hit) return { cat: "secret:" + what, what: what + ": " + hit[0].replace(/^[\s"'=~@<>:\/]+/, "").slice(0, 80) };
    }
    if (FILE_KEY_TOOLS.has(tool)) {
      const kh = BARE_KEY_FILE_RE.exec(s);
      if (kh) return { cat: "secret:private key file", what: "private key file: " + kh[0].replace(/^[\\/]+/, "").slice(0, 80) };
    }
  }
  const cli = tool === "Bash" && typeof list[0] === "string" ? cliRisk(normCmd(list[0], true)) : null;
  if (WRITERS.has(tool)) {
    for (const s of texts) {
      const history = conversationHistory(s);
      if (history) return { cat: "prompt:conversation history", what: "conversation history: " + history.slice(0, 80) };
      for (const [re, what] of PROMPT) {
        const hit = re.exec(s);
        if (hit) return { cat: "prompt:" + what, what: what + ": " + hit[0].slice(0, 80) };
      }
    }
  }
  if (cli) return { cat: "prompt:" + cli.what, what: cli.what + ": " + cli.hit.slice(0, 80) };
  return null;
}

// 当钩子跑：stdin 是 claude 给的 JSON。网关挂钩子时不读盘上这个文件，把启动时核过的源码整段经 node -e 跑，末尾补一句 runHook()（见 gw/claude.mjs）
export function runHook() {
  const ask = (r) => process.stdout.write(JSON.stringify({ hookSpecificOutput: {
    hookEventName: "PreToolUse", permissionDecision: "ask",
    permissionDecisionReason: `hachineo-guard|${r.cat}|${r.what}`,
  } }));
  let r;
  try {
    const ev = JSON.parse(fs.readFileSync(0, "utf8"));
    if (!ev || typeof ev !== "object" || Array.isArray(ev)) throw new Error("not an object");
    if (ev.tool_input != null && (typeof ev.tool_input !== "object" || Array.isArray(ev.tool_input))) throw new Error("tool_input is not an object");
    r = judge(ev.tool_name, ev.tool_input);
  } catch (e) { r = { cat: "error", what: "guard error: " + String(e && e.message || e).slice(0, 80) }; }
  try { if (r) ask(r); }
  catch (e) { process.stderr.write("hachineo-guard write error: " + String(e?.message || e) + "\n"); process.exit(1); }
  process.exit(0);
}
if (process.argv[1] && import.meta.url.endsWith(process.argv[1].split("/").pop())) runHook();
