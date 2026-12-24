import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import { resolveAcpToolName, translateAcpUpdate } from "../gw/acp.mjs";
import { permView } from "../gw/queue.mjs";
import { pathWatch } from "../gw/pathnote.mjs";

test("resolveAcpToolName 将 agy acp 命令行、Run 前缀与 TargetFile 标题归一为简短工具名", () => {
  assert.equal(
    resolveAcpToolName(
      { title: "ls -la\n/data/user/0/ha.chi.neo/files/home/workspace", kind: "execute" },
      { CommandLine: "ls -la /data/user/0/ha.chi.neo/files/home/workspace", toolSummary: "List workspace directories" },
    ),
    "run_command",
  );
  assert.equal(
    resolveAcpToolName(
      { title: "Run invoke_subagent", kind: "other" },
      { TypeName: "research", Prompt: "audit" },
    ),
    "invoke_subagent",
  );
  assert.equal(
    resolveAcpToolName({ title: "Run grep_search", kind: "search" }, { Query: "foo", SearchPath: "/a" }),
    "grep_search",
  );
  assert.equal(
    resolveAcpToolName(
      { title: "Read /data/user/0/ha.chi.neo/files/home/workspace/very/long/path/file.js", kind: "read" },
      { Path: "/data/user/0/ha.chi.neo/files/home/workspace/very/long/path/file.js", StartLine: 1, EndLine: 50 },
    ),
    "read_file",
  );
  assert.equal(
    resolveAcpToolName(
      { title: "Edit /data/user/0/ha.chi.neo/files/home/workspace/app.js", kind: "edit" },
      { TargetFile: "/data/user/0/ha.chi.neo/files/home/workspace/app.js", TargetContent: "a", ReplacementContent: "b" },
    ),
    "edit_file",
  );
  assert.equal(
    resolveAcpToolName(
      { title: "Write /data/user/0/ha.chi.neo/files/home/workspace/new.js", kind: "edit" },
      { TargetFile: "/data/user/0/ha.chi.neo/files/home/workspace/new.js", CodeContent: "hi", Overwrite: true },
    ),
    "write_file",
  );
  assert.equal(resolveAcpToolName({ title: "run_shell" }, { command: "echo hi" }), "run_shell");
  assert.equal(resolveAcpToolName({ title: "run_command (step 2)" }, { CommandLine: "echo 1" }), "run_command (step 2)");
});

test("translateAcpUpdate 对命令行 title 发射简短 tool_use.name 并在补齐 rawInput 后收口，后台任务保留 rawTitle 描述", () => {
  const bg = new Map();
  const st = {
    text: "", thinking: "", tools: new Map(), usage: null, sessionId: "s-compact",
    onBgAdd: (t) => bg.set(t.id, t),
    onBgRemove: (id) => bg.delete(id),
  };
  const evs = [];
  const emit = (e) => evs.push(e);

  translateAcpUpdate({
    sessionUpdate: "tool_call",
    toolCallId: "tc-ls",
    kind: "execute",
    title: "ls -la\n/data/user/0/ha.chi.neo/files/home/workspace /sdcard/hachineo 2>/dev/null",
    rawInput: {},
    status: "pending",
  }, st, emit);

  const use = evs.find((e) => e.type === "tool_use" && e.id === "tc-ls");
  assert.equal(use.name, "run_command");

  translateAcpUpdate({
    sessionUpdate: "tool_call_update",
    toolCallId: "tc-ls",
    rawInput: { CommandLine: "ls -la /data/user/0/ha.chi.neo/files/home/workspace /sdcard/hachineo 2>/dev/null", toolSummary: "List workspace directories" },
    status: "in_progress",
  }, st, emit);

  const upd = evs.find((e) => e.type === "tool_update" && e.id === "tc-ls");
  assert.equal(upd.name, "run_command");
  assert.equal(upd.input.toolSummary, "List workspace directories");

  translateAcpUpdate({
    sessionUpdate: "tool_call",
    toolCallId: "tc-bg-title",
    kind: "execute",
    title: "python3 -m http.server 8080\n--bind 127.0.0.1",
    rawInput: {},
    status: "in_progress",
  }, st, emit);
  translateAcpUpdate({
    sessionUpdate: "tool_call_update",
    toolCallId: "tc-bg-title",
    status: "completed",
    rawOutput: "Tool is running in the background\nTaskId: bg-1",
  }, st, emit);
  assert.equal(bg.get("bg-1")?.desc, "python3 -m http.server 8080");
});

test("permView 与 pathnote 对 ACP 工具名与字段全适配", async () => {
  // 1. permView 截断大字段 Content / CodeContent / ReplacementChunks
  const big = "x\n".repeat(40000);
  const pv = permView({
    id: "p1",
    tool: "write_file",
    input: { TargetFile: "/a.txt", CodeContent: big },
  });
  assert.ok(pv.input.CodeContent.length <= 65536);
  assert.ok(pv.inputCut?.CodeContent?.lines > 1000);

  const pv2 = permView({
    id: "p2",
    tool: "multi_replace_file_content",
    input: { TargetFile: "/b.txt", ReplacementChunks: [{ TargetContent: big, ReplacementContent: big }] },
  });
  assert.ok(pv2.input.ReplacementChunks[0].TargetContent.length <= 65536);

  // 3. pathWatch 识别 write_file / edit_file / TargetFile（未获自动链接边界时记提醒；可自动链接时不误报 [41]）
  const pw = pathWatch();
  pw.feed({
    type: "assistant",
    message: {
      role: "assistant",
      content: [
        { type: "tool_use", id: "w1", name: "edit_file", input: { TargetFile: "/data/user/0/ha.chi.neo/files/home/workspace/foo.js" } },
        { type: "text", text: "已修改foo.js" },
      ],
    },
  });
  assert.deepEqual(pw.lazy().map((x) => x.said), ["foo.js"]);
  const pwAuto = pathWatch();
  pwAuto.feed({
    type: "assistant",
    message: {
      role: "assistant",
      content: [
        { type: "tool_use", id: "w2", name: "edit_file", input: { TargetFile: "/data/user/0/ha.chi.neo/files/home/workspace/foo.js" } },
        { type: "text", text: "已修改 foo.js" },
      ],
    },
  });
  assert.deepEqual(pwAuto.lazy(), []);
});
