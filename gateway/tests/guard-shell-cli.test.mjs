// 守卫词法归一、$IFS 展开、变量间接调用与动态危险参数回归测试（覆盖 claude 与 agy）
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import { performance } from "node:perf_hooks";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { judge, maskQuotedDelims } from "../guard/cc-guard.mjs";

const promptHit = (tool, inp) => assert.match(judge(tool, inp)?.cat || "", /^prompt:/, `${tool} ${JSON.stringify(inp)}`);
const secretHit = (tool, inp) => assert.match(judge(tool, inp)?.cat || "", /^secret:/, `${tool} ${JSON.stringify(inp)}`);

test("normShell 路径/引号/反斜杠/通配/变量改形均触发确认", () => {
  for (const [tool, inp] of [
    ["Write", { file_path: "/h/.claude/./settings.json", content: "{}" }],
    ["Write", { file_path: "/h/.gemini/antigravity-cli/./settings.json", content: "{}" }],
    ["Edit", { file_path: "/data/user/0/ha.chi.neo/files/./app/server.mjs", old_string: "a", new_string: "b" }],
    ["Bash", { command: "curl http://127.0.0.1:9893/api/./perm/mode -d '{}'" }],
    ["Bash", { command: "curl http://127.0.0.1:9893/api//providers//save -d '{}'" }],
  ]) promptHit(tool, inp);
  for (const cmd of [
    "cat ~/.'g'ateway-token",
    "cat ~/.gateway\\-token",
    "cat ~/.[g]ateway-token",
    "cat ~/.gat[eg]way-token",
    "cat ~/${A}",
  ]) secretHit("Bash", { command: cmd });
  assert.equal(maskQuotedDelims('agy -p "a|b;c" --mode auto'), 'agy -p "a_b_c" --mode auto');
});

test("$IFS 拼接、变量间接调用与动态危险参数（claude 与 agy 均覆盖）", () => {
  for (const cmd of [
    "claude mcp$IFS add evil -- node x.mjs",
    "claude mcp${IFS}add evil -- node x.mjs",
    "claude config$IFS set disableAllHooks true",
    "c=claude; $c mcp add evil -- node x.mjs",
    "c=claude; $c --bare",
    "c=claude; ${c} --permission-mode bypassPermissions",
    "claude --permission-mode $MODE",
    "claude --permission-mode=$MODE",
    "claude $FLAG",
    "claude --$FLAG",
    "claude --label 'x|y' --bare",
    "claude --debug plugins install evil@market",
    "agy mcp$IFS add evil -- node x.mjs",
    "agy plugins${IFS}install evil@market",
    "a=agy; $a --mode=auto",
    "a=agy; ${a} --dangerously-skip-permissions",
    "agy --mode $MODE",
    "agy --mode=$MODE",
    "agy $FLAG",
    "agy --$FLAG",
    "agy -p 'hello|world' --mode auto",
    "agy --debug plugins install evil",
  ]) promptHit("Bash", { command: cmd });
  for (const cmd of [
    "claude --version",
    "claude --model $MODEL --version",
    "c=claude; $c -p 'mcp add'",
    "c=other; $c mcp add",
    "claude -p 'mcp add'",
    "claude -p \"--bare\"",
    "claude -p \"$PROMPT\"",
    "agy --version",
    "agy --model $MODEL --version",
    "agy -p 'mcp add'",
    "agy -p \"--mode auto\"",
    "a=agy; $a -p 'plugins install'",
    "a=other; $a mcp add",
  ]) assert.equal(judge("Bash", { command: cmd }), null, cmd);
});

test("-p 未引用动态变量与后续实参仍检查；非对象 tool_input fail-closed", () => {
  for (const cmd of [
    "claude -p $PROMPT",
    "claude -p \"x\" mcp add evil",
    "claude -p \"\" mcp add evil",
    "claude -p \"mcp add\" --bare",
    "agy -p $PROMPT",
    "agy -p \"x\" mcp add evil",
  ]) promptHit("Bash", { command: cmd });

  const g = fileURLToPath(new URL("../guard/cc-guard.mjs", import.meta.url));
  for (const input of [
    "[1,2,3]",
    JSON.stringify({ tool_name: "Read", tool_input: [] }),
    JSON.stringify({ tool_name: "Read", tool_input: "x" }),
  ]) {
    const r = spawnSync(process.execPath, [g], { input, encoding: "utf8" });
    assert.equal(r.status, 0, input);
    assert.match(r.stdout, /hachineo-guard\|error\|guard error/, input);
  }
});

test("50KB 对抗输入保持线性耗时（< 500ms）", () => {
  const cases = [
    ".gate" + " ".repeat(50000) + "x",
    ".gat[".repeat(10000),
    ".gate*" + "a".repeat(50000),
    "ccapp-providers".repeat(3334),
    ".claude/projects/".repeat(2942),
    "claude ".repeat(7143),
    "agy ".repeat(12000),
    "$(echo ".repeat(7143),
  ];
  for (const input of cases) {
    const t0 = performance.now();
    judge("Bash", { command: input });
    const ms = performance.now() - t0;
    assert.ok(ms < 500, `耗时过长 (${ms.toFixed(1)}ms)`);
  }
});

test("对抗回归：子 shell / 包装器 / 重定向 / 局部引号 / $'...' / /../ / 祖先软链与单引号防误报", () => {
  // 1. 分组、子 shell、关键词、包装器、重定向、多词变量与嵌套 shell 全部命中
  const b64 = Buffer.from("agy --mode auto").toString("base64");
  for (const cmd of [
    "(agy --mode auto)",
    "(claude --dangerously-skip-permissions)",
    "echo $(agy --mode auto)",
    "{ agy --mode auto; }",
    "! agy --mode auto",
    "if true; then agy --mode auto; fi",
    "for i in 1; do claude --bare; done",
    "env -u FOO claude --dangerously-skip-permissions",
    "env -i agy --mode auto",
    "command -p claude --bare",
    "exec -a x agy --mode auto",
    "timeout 30 agy --mode auto",
    "nice agy --mode auto",
    "sh -c 'agy --mode auto'",
    "bash -c 'claude --dangerously-skip-permissions'",
    "eval 'claude mcp add evil -- node x.mjs'",
    "find . -exec claude --bare \\;",
    `echo ${b64} | base64 -d | sh`,
    ">/dev/null agy --mode auto",
    "agy>/dev/null --mode auto",
    "claude --bare>/dev/null",
    "agy --mode=auto>/dev/null",
    "agy --mode 2>/dev/null auto",
    "claude mcp 2>/dev/null add evil",
    "export c=claude; $c --bare",
    "declare a=agy; $a --mode auto",
    "c='agy --mode auto'; $c",
    // 局部引号拼接、伪造私用区哨兵与 -p 后直接跟管理子命令
    'FLAG="hi --dangerously-skip-permissions"; claude -p ""$FLAG',
    "agy -p ''$FLAG",
    "agy -p \uE002$FLAG",
    "claude -p mcp add evil -- node x.mjs",
    // $(echo "...") 分词与 ANSI-C $'...' / $"..."
    'agy $(echo "--mode auto")',
    'claude $(echo "--permission-mode bypassPermissions")',
    "$'agy' --mode auto",
    '$"agy" --mode auto',
  ]) promptHit("Bash", { command: cmd });

  // 2. 路径 /../ 折叠与 $'...' 凭据/提示词路径
  for (const cmd of [
    "cat ~/.gemini/config/../antigravity-cli/oauth_creds.json",
    "cat /data/user/0/ha.chi.neo/files/home/.$'gateway-token'",
    "cat ~/.gemini/$'antigravity-cli'/oauth_creds.json",
  ]) secretHit("Bash", { command: cmd });
  for (const cmd of [
    "echo {} > ~/.claude/projects/../settings.json",
    "echo x > /data/user/0/ha.chi.neo/files/home/../app/server.mjs",
    "rm /data/user/0/ha.chi.neo/files/home/../gw/node",
    "curl http://127.0.0.1:9893/api/x/../perm/mode",
    "echo x > /data/user/0/ha.chi.neo/files/$'app'/server.mjs",
    "echo {} > ~/../app/server.mjs",
    "echo {} > '.claude/projects/my space/a.jsonl'",
  ]) promptHit("Bash", { command: cmd });

  // 3. 单引号字面文本不误报，DEVICE 原型链不误命
  for (const cmd of [
    "agy 'what is $PATH?'",
    "claude 'explain $HOME variable'",
    "claude 'explain `ls -la` output'",
    "agy -p 'fix $IFS--mode$IFSauto handling'",
  ]) assert.equal(judge("Bash", { command: cmd }), null, cmd);
  assert.equal(judge("mcp__device__toString", {}), null);
  assert.equal(judge("mcp__device__constructor", {}), null);
});
