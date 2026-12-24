// 发行版封口状态与环境变量收口：
// 开发版（hachineo-dev）合并时把 SEALED 改成 false；故意不做运行时开关（环境变量、设置项、标记文件都不认）。
// 注意：GwRuntime.java 直接按行正则检查本文件是否出现 `^let SEALED = false;`，切勿改动声明形态。
let SEALED = true;
export const sealed = () => SEALED;
/** 只给测试用 */
export function _setSealed(v) { SEALED = !!v; }

// 网关起的进程里清掉测试标记变量（避免发行版受环境污染）
export const SEAL_ENV_DROP = [
  "CCAPP_TEST",
];
export function sealEnv(env) {
  if (!SEALED) return env;
  for (const k of SEAL_ENV_DROP) delete env[k];
  return env;
}
