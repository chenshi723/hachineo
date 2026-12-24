// All backend imports run under scripts/test.mjs's isolated home.
import { test } from "node:test";
import assert from "node:assert/strict";
import { tamperRecord, tamperPending, tamperAck, tamperNote, tamperRetell, onTamper } from "../gw/tamper.mjs";

function reset() { tamperAck(); tamperNote(); onTamper(null); }
test("record merges pending same-source files, preserves first time and only notifies for new files", () => {
  reset(); const pushes = []; onTamper((events) => pushes.push(structuredClone(events)));
  const first = tamperRecord("runtime", ["ccapp-settings.json"]), at = first.at;
  assert.equal(tamperRecord("runtime", ["ccapp-settings.json"]), first);
  assert.equal(pushes.length, 1);
  assert.equal(tamperRecord("runtime", ["ccapp-providers.json"]), first);
  assert.equal(first.at, at);
  assert.deepEqual(first.files, ["ccapp-settings.json", "ccapp-providers.json"]);
  assert.equal(pushes.length, 2);
  const app = tamperRecord("app", ["TOOLS.md"]);
  assert.notEqual(app.id, first.id);
  tamperAck(String(first.id));
  assert.deepEqual(tamperPending().map((e) => e.id), [app.id]);
  assert.notEqual(tamperRecord("runtime", ["ccapp-settings.json"]).id, first.id);
  tamperAck(); assert.deepEqual(tamperPending(), []); onTamper(null);
});
test("ack does not silence model note; retell and added files re-enable delivery", () => {
  reset(); const ev = tamperRecord("runtime", ["ccapp-providers.json"]);
  tamperAck(ev.id); const ids = [];
  assert.match(tamperNote(ids), /POST \/api\/providers\/save/);
  assert.deepEqual(ids, [ev.id]); assert.equal(tamperNote(), "");
  tamperRetell(ids); assert.match(tamperNote(), /current settings/);
  const open = tamperRecord("runtime", ["ccapp-providers.json"]);
  tamperNote(); tamperRecord("runtime", ["ccapp-settings.json"]);
  const again = []; assert.match(tamperNote(again), /ccapp-settings.json/);
  assert.deepEqual(again, [open.id]);
});
test("model notes describe each source without claiming package restoration for runtime or claude", () => {
  reset(); tamperRecord("runtime", ["ccapp-providers.json"]);
  const runtime = tamperNote(); assert.match(runtime, /current settings/); assert.doesNotMatch(runtime, /installed package/);
  tamperRecord("claude", ["claude"]);
  const claude = tamperNote(); assert.match(claude, /Refused to start/); assert.doesNotMatch(claude, /restored|undone/);
  tamperRecord("app", ["TOOLS.md"]); assert.match(tamperNote(), /installed package/);
  tamperRecord("runtime", ["web/index.html"]); assert.match(tamperNote(), /idle restart/);
  reset(); tamperRecord("app", ["TOOLS.md"]); tamperRecord("claude", ["claude"]); tamperRecord("runtime", ["ccapp-providers.json"]);
  const mixed = tamperNote(); for (const text of [/current settings/, /installed package/, /Refused to start/]) assert.match(mixed, text);

  reset(); tamperRecord("codex", ["codex"]);
  const codex = tamperNote(null, "codex");
  assert.match(codex, /Codnexture/);
  assert.match(codex, /modified Codex binary \(codex\)/);
});
