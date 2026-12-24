// ── 项目目录名纯编码（无 IO、零网关配置依赖，供 projects / session-meta / sessionops / acp-store 共用） ──
// 规则与 claude / seal.mjs 对齐：已选路径字符串中非 [A-Za-z0-9] 字符一律替换为 '-'；
// 长度 <= 200 保持原样，超过 200 则取前 200 字符并附原始路径字符串的 SHA-256 前 8 位十六进制。
// 路径选择（默认 cwd、realpathSync、旧未截断目录回退）仍由各调用入口各自保有。
import crypto from "node:crypto";

export const PROJECT_SLUG_MAX = 200;

export function projectSlug(selectedPath) {
  const p = String(selectedPath);
  const s = p.replace(/[^A-Za-z0-9]/g, "-");
  return s.length <= PROJECT_SLUG_MAX
    ? s
    : s.slice(0, PROJECT_SLUG_MAX) + "-" + crypto.createHash("sha256").update(p).digest("hex").slice(0, 8);
}
