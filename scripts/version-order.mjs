// version-order.mjs —— 构建与发版脚本共用的版本号排序模块（零外部依赖，R-98）
// 语义范围与 android/java/ha/chi/neo/Updater.java#cmpVer 通过 scripts/version-order-vectors.json 对拍一致：
//   1. 主版本段（首个 "-" 之前）按 "." 拆段做无符号整数比较，缺段补 0（1.2 == 1.2.0，1.2.10 > 1.2.9）；
//   2. 主版本相同时，无预发布后缀的正式版 > 有预发布后缀的版本（0.2.0 > 0.2.0-rc1）；
//   3. 均有预发布后缀时剥离 "+..." 构建元数据，按 "." 分段再按数字/非数字子段逐段比较
//      （数字段按无符号整数，数字段 < 非数字段，非数字段忽略大小写字典序：beta2 < beta10 < rc1）。

function cmpUnsignedDecimal(a, b) {
  const p = a.replace(/^0+/, "");
  const q = b.replace(/^0+/, "");
  if (p.length !== q.length) return p.length < q.length ? -1 : 1;
  return p < q ? -1 : p > q ? 1 : 0;
}

function cmpPrePart(a, b) {
  const sa = a.match(/\d+|\D+/g) || [];
  const sb = b.match(/\d+|\D+/g) || [];
  const n = Math.min(sa.length, sb.length);
  for (let i = 0; i < n; i++) {
    const u = sa[i];
    const v = sb[i];
    const nu = /^\d/.test(u);
    const nv = /^\d/.test(v);
    let c;
    if (nu && nv) {
      c = cmpUnsignedDecimal(u, v);
    } else if (nu !== nv) {
      c = nu ? -1 : 1;
    } else {
      const lu = u.toLowerCase();
      const lv = v.toLowerCase();
      c = lu < lv ? -1 : lu > lv ? 1 : 0;
    }
    if (c !== 0) return c;
  }
  return sa.length < sb.length ? -1 : sa.length > sb.length ? 1 : 0;
}

/** 提取版本号去除预发布后缀后的基础版本（如 "0.1.17-beta2" -> "0.1.17"）。 */
export function baseOf(v) {
  const s = String(v ?? "");
  const i = s.indexOf("-");
  return i < 0 ? s : s.slice(0, i);
}

/** 比较两个版本号，返回 -1 / 0 / 1。 */
export function cmpVer(a, b) {
  const sa = String(a ?? "");
  const sb = String(b ?? "");
  const da = sa.indexOf("-");
  const db = sb.indexOf("-");
  const ma = da < 0 ? sa : sa.slice(0, da);
  const mb = db < 0 ? sb : sb.slice(0, db);

  const xa = ma.split(/[^0-9]+/);
  const xb = mb.split(/[^0-9]+/);
  const len = Math.max(xa.length, xb.length);
  for (let i = 0; i < len; i++) {
    const c = cmpUnsignedDecimal(xa[i] || "", xb[i] || "");
    if (c !== 0) return c;
  }

  const hasPreA = da >= 0;
  const hasPreB = db >= 0;
  if (hasPreA !== hasPreB) return hasPreA ? -1 : 1;
  if (!hasPreA) return 0;

  const pa = sa.slice(da + 1).split("+", 1)[0].split(".");
  const pb = sb.slice(db + 1).split("+", 1)[0].split(".");
  const pn = Math.min(pa.length, pb.length);
  for (let i = 0; i < pn; i++) {
    const c = cmpPrePart(pa[i], pb[i]);
    if (c !== 0) return c;
  }
  return pa.length < pb.length ? -1 : pa.length > pb.length ? 1 : 0;
}
