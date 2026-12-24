import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { describe, it } from "node:test";

const UI_BLOCKS_SRC = fs.readFileSync(path.resolve("gateway/gw/ui-blocks.js"), "utf8");

function loadUiBlocks() {
  const exports = {};
  const ctx = vm.createContext({ console, exports, module: { exports } });
  vm.runInContext(UI_BLOCKS_SRC, ctx, { filename: "ui-blocks.js", timeout: 1000 });
  return ctx.module.exports;
}

describe("review wave 3B: ui-blocks live reducer state invariants", () => {
  it("B5-09: closed tool_group late tool_result updates server groupEntries so run_end never flips group back to running", () => {
    const ub = loadUiBlocks();
    const st = ub.createLiveTurnState({ runId: "r1", sessionId: "s1", schemaEpoch: 1, compactToolPatches: true });
    let client = { schemaEpoch: 1, blocks: [] };
    const feed = (ev) => {
      const patches = ub.reduceLiveEvent(st, ev);
      for (const p of patches) client = ub.applyNativePatch(client, p);
      return patches;
    };

    feed({ type: "run_start", sessionId: "s1", runId: "r1", at: 1000 });
    feed({ type: "tool_use", id: "t1", name: "Read", input: { file_path: "/a.txt" } });
    feed({ type: "tool_use", id: "t2", name: "Read", input: { file_path: "/b.txt" } });
    // Assistant text closes the active tool group before either result arrives
    feed({ type: "delta", text: "reading files..." });
    assert.equal(st.activeToolGroupId, "");
    // t1 arrives after group is closed
    feed({ type: "tool_result", id: "t1", ok: true, text: "alpha" });
    const gid = st.toolToGroup.t1;
    const srvT1 = st.groupEntries[gid].find((e) => e.id === "t1");
    assert.equal(srvT1.status, "done", "server groupEntries must update t1 status even after group closed");
    assert.equal(srvT1.outputPreview, "alpha");
    // run_end finalizes remaining t2 -> group must become done, NOT running!
    feed({ type: "run_end", sessionId: "s1", runId: "r1", at: 2000, durationMs: 1000 });
    const cliGroup = client.blocks.find((b) => b.blockId === gid);
    assert.ok(cliGroup, "tool group block exists");
    assert.equal(cliGroup.status, "done");
    for (const item of cliGroup.items) {
      assert.notEqual(item.status, "running", `item ${item.id} must not remain running`);
    }
    for (const item of st.groupEntries[gid]) {
      assert.notEqual(item.status, "running", `server item ${item.id} must not remain running`);
    }
  });

  it("B5-10: openPerms persists across inject so perm_resolved and run_end target original perm card", () => {
    const ub = loadUiBlocks();
    const st = ub.createLiveTurnState({ runId: "r2", sessionId: "s1", schemaEpoch: 1, compactToolPatches: true });
    let client = { schemaEpoch: 1, blocks: [] };
    const feed = (ev) => {
      const patches = ub.reduceLiveEvent(st, ev);
      for (const p of patches) client = ub.applyNativePatch(client, p);
      return patches;
    };

    feed({ type: "run_start", sessionId: "s1", runId: "r2", at: 1000 });
    feed({ type: "perm_request", id: "p1", tool: "Bash", input: { command: "ls" } });
    feed({ type: "perm_request", id: "p2", tool: "Bash", input: { command: "pwd" } });
    const p1Before = client.blocks.find((b) => b.type === "perm_card" && b.permId === "p1");
    const p2Before = client.blocks.find((b) => b.type === "perm_card" && b.permId === "p2");
    assert.ok(p1Before && p2Before);

    // Inject creates a new assistant message (new st.msgId)
    feed({ type: "inject", text: "also check git status" });
    assert.notEqual(st.msgId, p1Before.msgId);

    // Late perm_resolved for p1 must update original pre-inject blockId
    const resPatches = feed({ type: "perm_resolved", id: "p1", behavior: "allow" });
    assert.equal(resPatches.length, 1);
    assert.equal(resPatches[0].blockId, p1Before.blockId);
    assert.equal(resPatches[0].msgId, p1Before.msgId);
    const p1After = client.blocks.find((b) => b.blockId === p1Before.blockId);
    assert.equal(p1After.resolved, true);
    assert.equal(p1After.decision, "allow");

    // run_end must close still-open p2 on its original blockId
    feed({ type: "run_end", sessionId: "s1", runId: "r2", at: 3000 });
    const p2After = client.blocks.find((b) => b.blockId === p2Before.blockId);
    assert.equal(p2After.resolved, true);
    assert.equal(p2After.decision, "stopped");
    assert.equal(client.blocks.filter((b) => b.type === "perm_card").length, 2, "no ghost perm cards");
  });

  it("B5-11: discard_partial trims thinking preview by remaining total length and allows empty string clear", () => {
    const ub = loadUiBlocks();
    const st = ub.createLiveTurnState({ runId: "r3", sessionId: "s1", schemaEpoch: 1, compactToolPatches: true });
    let client = { schemaEpoch: 1, blocks: [] };
    const feed = (ev) => {
      const patches = ub.reduceLiveEvent(st, ev);
      for (const p of patches) client = ub.applyNativePatch(client, p);
      return patches;
    };

    feed({ type: "run_start", sessionId: "s1", runId: "r3", at: 1000 });
    const prefix = "A".repeat(2000);
    const suffix = "B".repeat(1000);
    feed({ type: "thinking_delta", text: prefix + suffix });
    const gid = st.activeToolGroupId;
    let thCli = client.blocks.find((b) => b.blockId === gid).items[0];
    assert.equal(thCli.outputPreview.length, 2000);

    // Discard 500 chars from 3000-char thinking -> 2500 remain >= 2000 preview cap -> preview untouched!
    feed({ type: "discard_partial", think: 500 });
    thCli = client.blocks.find((b) => b.blockId === gid).items[0];
    assert.equal(thCli.outputPreview, prefix, "discarding unshown suffix must not corrupt 2000-char preview");

    // Discard 1000 more chars -> 1500 remain < 2000 -> preview trimmed to 1500!
    feed({ type: "discard_partial", think: 1000 });
    thCli = client.blocks.find((b) => b.blockId === gid).items[0];
    assert.equal(thCli.outputPreview.length, 1500);
    assert.equal(thCli.outputPreview, "A".repeat(1500));

    // Discard remaining 1500 -> 0 remain -> emptied 0-char thinking tool_group block must be deleted!
    feed({ type: "discard_partial", think: 1500 });
    assert.equal(client.blocks.find((b) => b.blockId === gid), undefined, "emptied 0-char thinking block must be removed");
    assert.equal(st.activeToolGroupId, "");
    feed({ type: "run_end", sessionId: "s1", runId: "r3", at: 2000 });
    assert.ok(client.blocks.some((b) => b.type === "paragraph" && b.text === "（无输出）"), "truly empty turn after removing 0-char think must render （无输出）");
  });

  it("Audit3 P0-3 / Audit4 P1-3: empty Codex reasoning leaves zero 0-char thinking blocks (standalone, mixed, closed by itemId)", () => {
    const ub = loadUiBlocks();

    // 1) Standalone thinking("") + discard_partial -> zero tool_group blocks + （无输出） on run_end
    {
      const st = ub.createLiveTurnState({ runId: "r-empty-1", sessionId: "s1", schemaEpoch: 1, compactToolPatches: true });
      let client = { schemaEpoch: 1, blocks: [] };
      const feed = (ev) => {
        const ps = ub.reduceLiveEvent(st, ev);
        for (const p of ps) client = ub.applyNativePatch(client, p);
        return ps;
      };
      feed({ type: "run_start", sessionId: "s1", runId: "r-empty-1", at: 1000 });
      feed({ type: "thinking", itemId: "rs_1", text: "" });
      feed({ type: "discard_partial", itemId: "rs_1", think: true });
      assert.equal(client.blocks.filter((b) => b.type === "tool_group").length, 0, "standalone empty thinking group deleted");
      feed({ type: "run_end", sessionId: "s1", runId: "r-empty-1", at: 1500 });
      assert.equal(client.blocks.filter((b) => b.type === "tool_group").length, 0);
      assert.ok(client.blocks.some((b) => b.type === "paragraph" && b.text === "（无输出）"));
    }

    // 2) Mixed tool_use + thinking("") + discard_partial -> full items replacement (not entryPatches), zero 0-char entries
    {
      const st = ub.createLiveTurnState({ runId: "r-mix-1", sessionId: "s1", schemaEpoch: 1, compactToolPatches: true });
      let client = { schemaEpoch: 1, blocks: [] };
      const feed = (ev) => {
        const ps = ub.reduceLiveEvent(st, ev);
        for (const p of ps) client = ub.applyNativePatch(client, p);
        return ps;
      };
      feed({ type: "run_start", sessionId: "s1", runId: "r-mix-1", at: 1000 });
      feed({ type: "tool_use", id: "t_read", name: "Read", input: { file_path: "/a.txt" } });
      feed({ type: "tool_result", id: "t_read", ok: true, text: "ok" });
      feed({ type: "thinking", itemId: "rs_2", text: "" });
      const ps = feed({ type: "discard_partial", itemId: "rs_2", think: true });
      const upd = ps.find((p) => p.type === "update_block");
      assert.ok(upd && Array.isArray(upd.patch.items) && !upd.patch.entryPatches, "mixed group prune must emit full items replacement");
      const tg = client.blocks.find((b) => b.type === "tool_group");
      assert.ok(tg && tg.items.length === 1 && tg.items[0].id === "t_read");
      assert.ok(tg.items.every((it) => it.kind !== "thinking"), "no 0-char thinking entry remains");
    }

    // 3) Closed tool_group matched by ev.itemId after text_delta shifts segBaseIndex cleanly
    {
      const st = ub.createLiveTurnState({ runId: "r-closed-1", sessionId: "s1", schemaEpoch: 1, compactToolPatches: true });
      let client = { schemaEpoch: 1, blocks: [] };
      const feed = (ev) => {
        const ps = ub.reduceLiveEvent(st, ev);
        for (const p of ps) client = ub.applyNativePatch(client, p);
        return ps;
      };
      feed({ type: "run_start", sessionId: "s1", runId: "r-closed-1", at: 1000 });
      feed({ type: "thinking_delta", itemId: "rs_3", text: "abc" });
      feed({ type: "text_delta", text: "Hello " });
      assert.equal(st.activeToolGroupId, "", "tool group already closed by text_delta");
      feed({ type: "discard_partial", itemId: "rs_3", think: 3 });
      assert.equal(client.blocks.filter((b) => b.type === "tool_group").length, 0, "closed group deleted by itemId");
      feed({ type: "text_delta", text: "world" });
      feed({ type: "run_end", sessionId: "s1", runId: "r-closed-1", at: 2000 });
      const paras = client.blocks.filter((b) => b.type === "paragraph");
      assert.equal(paras.length, 1);
      assert.equal(paras[0].text, "Hello world");
    }

    // 4) Un-discarded empty thinking("") pruned on text_delta and run_end
    {
      const st = ub.createLiveTurnState({ runId: "r-nondisc-1", sessionId: "s1", schemaEpoch: 1, compactToolPatches: true });
      let client = { schemaEpoch: 1, blocks: [] };
      const feed = (ev) => {
        const ps = ub.reduceLiveEvent(st, ev);
        for (const p of ps) client = ub.applyNativePatch(client, p);
        return ps;
      };
      feed({ type: "run_start", sessionId: "s1", runId: "r-nondisc-1", at: 1000 });
      feed({ type: "thinking", text: "" });
      feed({ type: "text_delta", text: "Direct answer" });
      feed({ type: "run_end", sessionId: "s1", runId: "r-nondisc-1", at: 1200 });
      assert.equal(client.blocks.filter((b) => b.type === "tool_group").length, 0);
      assert.ok(client.blocks.some((b) => b.type === "paragraph" && b.text === "Direct answer"));
    }

    // 5) P1 #3: Consecutive reasoning rs_1 ("real thought") -> rs_2 (empty) + discard_partial(emptyOnly) preserves rs_1 intact
    {
      const st = ub.createLiveTurnState({ runId: "r-consec-1", sessionId: "s1", schemaEpoch: 1, compactToolPatches: true });
      let client = { schemaEpoch: 1, blocks: [] };
      const feed = (ev) => {
        const ps = ub.reduceLiveEvent(st, ev);
        for (const p of ps) client = ub.applyNativePatch(client, p);
        return ps;
      };
      feed({ type: "run_start", sessionId: "s1", runId: "r-consec-1", at: 1000 });
      feed({ type: "thinking", itemId: "rs_1", text: "" });
      feed({ type: "thinking_delta", itemId: "rs_1", text: "real thought" });
      feed({ type: "thinking", itemId: "rs_2", text: "", status: "running" });
      feed({ type: "discard_partial", think: true, itemId: "rs_2", emptyOnly: true });
      feed({ type: "discard_partial", think: true, itemId: "rs_unknown" });
      feed({ type: "discard_partial", think: true, itemId: "rs_1", emptyOnly: true });
      const tg = client.blocks.find((b) => b.type === "tool_group");
      assert.ok(tg && tg.items.length === 1, "rs_1 thinking group must remain intact");
      assert.equal(tg.items[0].kind, "thinking");
      assert.equal(tg.items[0].outputPreview, "real thought");
      feed({ type: "text_delta", text: "Final reply" });
      feed({ type: "run_end", sessionId: "s1", runId: "r-consec-1", at: 1500 });
      const tgEnd = client.blocks.find((b) => b.type === "tool_group");
      assert.ok(tgEnd && tgEnd.items.some((it) => it.kind === "thinking" && it.outputPreview === "real thought"));
    }
  });
});
