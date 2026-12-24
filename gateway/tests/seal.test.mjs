// 发行版封口：环境变量收口（gw/edition.mjs）
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import { _setSealed, sealEnv } from "../gw/edition.mjs";

test("sealEnv：发行版清掉测试环境变量，开发版保留", () => {
  const e = { PATH: "/bin", CCAPP_TEST: "1" };
  _setSealed(true); sealEnv(e);
  assert.deepEqual(e, { PATH: "/bin" });

  const devEnv = { PATH: "/bin", CCAPP_TEST: "1" };
  _setSealed(false); sealEnv(devEnv);
  assert.deepEqual(devEnv, { PATH: "/bin", CCAPP_TEST: "1" });
  _setSealed(true);
});
