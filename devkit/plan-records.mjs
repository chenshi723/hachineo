// ─────────────────────────────────────────────────────────────────────
//  plan-records.mjs —— devkit plan.records 的冻结、恢复与 lock/SBOM 投影
//  纯函数、零依赖；整包与各模块共用同一套包记录投影，避免 plan 冻结丢字段。
// ─────────────────────────────────────────────────────────────────────

function normalizeRepoName(repo) {
  if (typeof repo === "string") return repo.trim() || "main";
  if (repo && typeof repo === "object" && typeof repo.name === "string") {
    return repo.name.trim() || "main";
  }
  return "main";
}

function normalizeLicense(license) {
  return typeof license === "string" ? license.trim() : "";
}

function resolveRepo(repoRef, reposByName) {
  const key = normalizeRepoName(repoRef);
  if (reposByName instanceof Map) {
    return reposByName.get(key) || reposByName.get("main") || reposByName.values().next().value || { name: key };
  }
  if (Array.isArray(reposByName)) {
    return reposByName.find((r) => normalizeRepoName(r) === key) || reposByName[0] || { name: key };
  }
  if (reposByName && typeof reposByName === "object") {
    if (Object.prototype.hasOwnProperty.call(reposByName, key)) return reposByName[key];
    if (Object.prototype.hasOwnProperty.call(reposByName, "main")) return reposByName.main;
    const first = Object.values(reposByName)[0];
    if (first) return first;
  }
  return { name: key };
}

/** 将索引包对象冻结为可写入 modules.plan.json 的记录。 */
export function freezePlanRecord(pkg) {
  return {
    version: pkg.version,
    file: pkg.file,
    sha256: pkg.sha256,
    size: pkg.size,
    isize: pkg.isize,
    source: pkg.source,
    homepage: pkg.homepage ?? "",
    deps: pkg.deps ?? "",
    repo: normalizeRepoName(pkg.repo),
    license: normalizeLicense(pkg.license),
  };
}

/** 从 modules.plan.json 的冻结记录恢复索引包对象（兼容不含 license 键的旧 plan）。 */
export function restorePlanRecord(name, rec, reposByName) {
  return {
    ...rec,
    name,
    license: normalizeLicense(rec.license),
    repo: resolveRepo(rec.repo, reposByName),
  };
}

/** 统一的包级 lock/SBOM 投影（整包、模块与组件共用）；空或缺失 license 回落为 "-"。 */
export function toLockPackageEntry(pkg) {
  const source = pkg.source || pkg.name;
  return {
    name: pkg.name,
    repo: normalizeRepoName(pkg.repo),
    version: pkg.version,
    license: normalizeLicense(pkg.license) || "-",
    source,
    file: pkg.file,
    sha256: pkg.sha256,
    size: pkg.size,
    homepage: pkg.homepage ?? "",
    recipe: `https://github.com/termux/termux-packages/tree/master/packages/${source}`,
  };
}
