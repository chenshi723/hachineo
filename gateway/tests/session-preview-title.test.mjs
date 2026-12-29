import { CFG, PATHS } from "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";

const { denoiseAttachmentTitle, extractAttachmentSummary, peekSession } = await import("../gw/session-meta.mjs");
const { listSessions } = await import("../gw/sessions.mjs");

test("denoiseAttachmentTitle / extractAttachmentSummary 清洗附件路径且不伤正常标题", () => {
  assert.equal(
    denoiseAttachmentTitle("@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224072022-HachiNeo-UI体验优化清单.md"),
    "HachiNeo-UI体验优化清单.md",
  );
  assert.equal(
    denoiseAttachmentTitle("@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224072022-IMG_20261224_072022.jpg"),
    "图片附件",
  );
  assert.equal(
    denoiseAttachmentTitle("@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224072022-Screen_Recording_1.mp4"),
    "视频附件",
  );
  assert.equal(
    denoiseAttachmentTitle("@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224072022-recording_01.m4a"),
    "音频附件",
  );
  assert.equal(
    denoiseAttachmentTitle("@/data/user/0/ha.chi.neo/files/home/workspace/uploads/a.png 帮我看这个日志"),
    "帮我看这个日志",
  );
  assert.equal(
    denoiseAttachmentTitle("@/data/user/0/ha.chi.neo/files/home/workspace/uploads/a.png @/data/user/0/ha.chi.neo/files/home/workspace/uploads/b.pdf"),
    "图片 · 文件",
  );
  assert.equal(denoiseAttachmentTitle("正常用户的对话标题"), "正常用户的对话标题");
  assert.equal(
    extractAttachmentSummary("@/data/user/0/ha.chi.neo/files/home/workspace/uploads/a.png"),
    "图片",
  );
});

test("peekSession & listSessions 输出去噪标题且二次列表零重读", () => {
  const old = PATHS.projects;
  const root = fs.mkdtempSync(path.join(CFG.home, "preview-title-fixture-"));
  const dir = path.join(root, "proj");
  const smallFile = path.join(dir, "sess-small.jsonl");
  try {
    PATHS.projects = root;
    fs.mkdirSync(dir, { recursive: true });

    const smallLines = [
      JSON.stringify({
        type: "user", parentUuid: null, cwd: CFG.workspace,
        message: { role: "user", content: "@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224072022-需求清单.md" },
      }),
      JSON.stringify({
        type: "assistant",
        message: { role: "assistant", content: [{ type: "text", text: "已经按体验优化逐项改好啦！" }] },
      }),
    ].join("\n") + "\n";
    fs.writeFileSync(smallFile, smallLines);

    const pSmall = peekSession(smallFile);
    assert.equal(pSmall.title, "需求清单.md");

    const rows1 = listSessions(50);
    const rSmall = rows1.find((r) => r.id === "sess-small");
    assert.equal(rSmall?.title, "需求清单.md");

    // 二次 listSessions 必须命中 PEEK_CACHE，零额外 readSync
    const origRead = fs.readSync;
    let reads = 0;
    fs.readSync = function(...args) { reads++; return origRead.apply(this, args); };
    try {
      const rows2 = listSessions(50);
      assert.equal(rows2.length, 1);
      assert.equal(reads, 0, "二次 listSessions 必须命中缓存零额外读取");
    } finally {
      fs.readSync = origRead;
    }
  } finally {
    PATHS.projects = old;
    fs.rmSync(root, { recursive: true, force: true });
  }
});
