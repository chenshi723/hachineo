import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  freezePlanRecord,
  restorePlanRecord,
  toLockPackageEntry,
} from "./plan-records.mjs";
import {
  buildSourcePlan,
  requiresCorrespondingSource,
} from "./archive-sources.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));

const MAIN_REPO = {
  name: "main",
  base: "https://packages-cf.termux.dev/apt/termux-main/",
  dist: "stable",
  component: "main",
  arch: "aarch64",
};

const X11_REPO = {
  name: "x11",
  base: "https://packages-cf.termux.dev/apt/termux-x11/",
  dist: "x11",
  component: "main",
  arch: "aarch64",
};

const ROOT_REPO = {
  name: "root",
  base: "https://packages-cf.termux.dev/apt/termux-root/",
  dist: "root",
  component: "stable",
  arch: "aarch64",
};

const SHA_RIPGREP = "11".repeat(32);
const SHA_BASH = "22".repeat(32);
const SHA_CUSTOM = "33".repeat(32);
const SHA_LEGACY = "44".repeat(32);

test("freezePlanRecord: preserves known licenses, normalizes empty license and repo", () => {
  const ripgrepPkg = {
    name: "ripgrep",
    version: "14.1.1",
    license: "Apache-2.0",
    file: "pool/main/r/ripgrep/ripgrep_14.1.1_aarch64.deb",
    sha256: SHA_RIPGREP,
    size: 1420000,
    isize: 4194304,
    source: "ripgrep",
    homepage: "https://github.com/BurntSushi/ripgrep",
    deps: "pcre2",
    repo: MAIN_REPO,
  };

  const frozenRipgrep = freezePlanRecord(ripgrepPkg);
  assert.deepEqual(frozenRipgrep, {
    version: "14.1.1",
    file: "pool/main/r/ripgrep/ripgrep_14.1.1_aarch64.deb",
    sha256: SHA_RIPGREP,
    size: 1420000,
    isize: 4194304,
    source: "ripgrep",
    homepage: "https://github.com/BurntSushi/ripgrep",
    deps: "pcre2",
    repo: "main",
    license: "Apache-2.0",
  });

  const x11GplPkg = {
    name: "tigervnc",
    version: "1.14.1-2",
    license: "GPL-3.0",
    file: "pool/main/t/tigervnc/tigervnc_1.14.1-2_aarch64.deb",
    sha256: SHA_BASH,
    size: 980000,
    isize: 3145728,
    source: "tigervnc",
    homepage: "https://tigervnc.org/",
    deps: "libx11, zlib",
    repo: X11_REPO,
  };

  assert.deepEqual(freezePlanRecord(x11GplPkg), {
    version: "1.14.1-2",
    file: "pool/main/t/tigervnc/tigervnc_1.14.1-2_aarch64.deb",
    sha256: SHA_BASH,
    size: 980000,
    isize: 3145728,
    source: "tigervnc",
    homepage: "https://tigervnc.org/",
    deps: "libx11, zlib",
    repo: "x11",
    license: "GPL-3.0",
  });

  const emptyLicensePkg = {
    name: "tshark-helper",
    version: "1.0.0",
    license: "",
    file: "pool/stable/t/tshark-helper/tshark-helper_1.0.0_aarch64.deb",
    sha256: SHA_CUSTOM,
    size: 4096,
    isize: 16384,
    source: "tshark-helper",
    homepage: "",
    deps: "",
    repo: "root",
  };

  assert.deepEqual(freezePlanRecord(emptyLicensePkg), {
    version: "1.0.0",
    file: "pool/stable/t/tshark-helper/tshark-helper_1.0.0_aarch64.deb",
    sha256: SHA_CUSTOM,
    size: 4096,
    isize: 16384,
    source: "tshark-helper",
    homepage: "",
    deps: "",
    repo: "root",
    license: "",
  });

  const unnamedRepoPkg = {
    ...emptyLicensePkg,
    license: undefined,
    repo: { base: "https://example.invalid/" },
  };
  assert.equal(freezePlanRecord(unnamedRepoPkg).repo, "main");
  assert.equal(freezePlanRecord(unnamedRepoPkg).license, "");
});

test("restorePlanRecord: restores multi-repo records and legacy records missing license key", () => {
  const reposByName = new Map([
    ["main", MAIN_REPO],
    ["x11", X11_REPO],
    ["root", ROOT_REPO],
  ]);

  const legacyRecordWithoutLicense = {
    version: "5.2.37",
    file: "pool/main/b/bash/bash_5.2.37_aarch64.deb",
    sha256: SHA_LEGACY,
    size: 612345,
    isize: 2097152,
    source: "bash",
    homepage: "https://www.gnu.org/software/bash/",
    deps: "ncurses, readline",
    repo: "main",
  };
  assert.equal(Object.prototype.hasOwnProperty.call(legacyRecordWithoutLicense, "license"), false);

  const restoredLegacy = restorePlanRecord("bash", legacyRecordWithoutLicense, reposByName);
  assert.deepEqual(restoredLegacy, {
    name: "bash",
    version: "5.2.37",
    file: "pool/main/b/bash/bash_5.2.37_aarch64.deb",
    sha256: SHA_LEGACY,
    size: 612345,
    isize: 2097152,
    source: "bash",
    homepage: "https://www.gnu.org/software/bash/",
    deps: "ncurses, readline",
    repo: MAIN_REPO,
    license: "",
  });

  const x11Rec = {
    version: "1.14.1-2",
    file: "pool/main/t/tigervnc/tigervnc_1.14.1-2_aarch64.deb",
    sha256: SHA_BASH,
    size: 980000,
    isize: 3145728,
    source: "tigervnc",
    homepage: "https://tigervnc.org/",
    deps: "libx11, zlib",
    repo: "x11",
    license: "GPL-3.0",
  };

  const restoredFromMap = restorePlanRecord("tigervnc", x11Rec, reposByName);
  assert.strictEqual(restoredFromMap.repo, X11_REPO);
  assert.equal(restoredFromMap.license, "GPL-3.0");

  const restoredFromObj = restorePlanRecord("tigervnc", x11Rec, { main: MAIN_REPO, x11: X11_REPO });
  assert.strictEqual(restoredFromObj.repo, X11_REPO);
  assert.equal(restoredFromObj.license, "GPL-3.0");
});

test("JSON roundtrip: freezePlanRecord -> JSON -> restorePlanRecord -> toLockPackageEntry", () => {
  const reposByName = new Map([
    ["main", MAIN_REPO],
    ["x11", X11_REPO],
  ]);

  const rawPkgs = [
    {
      name: "ripgrep",
      version: "14.1.1",
      license: "Apache-2.0",
      file: "pool/main/r/ripgrep/ripgrep_14.1.1_aarch64.deb",
      sha256: SHA_RIPGREP,
      size: 1420000,
      isize: 4194304,
      source: "ripgrep",
      homepage: "https://github.com/BurntSushi/ripgrep",
      deps: "pcre2",
      repo: MAIN_REPO,
    },
    {
      name: "tigervnc",
      version: "1.14.1-2",
      license: "GPL-3.0",
      file: "pool/main/t/tigervnc/tigervnc_1.14.1-2_aarch64.deb",
      sha256: SHA_BASH,
      size: 980000,
      isize: 3145728,
      source: "tigervnc",
      homepage: "https://tigervnc.org/",
      deps: "libx11, zlib",
      repo: X11_REPO,
    },
    {
      name: "mystery-tool",
      version: "0.9.0",
      license: "",
      file: "pool/main/m/mystery-tool/mystery-tool_0.9.0_aarch64.deb",
      sha256: SHA_CUSTOM,
      size: 12345,
      isize: 65536,
      source: "mystery",
      homepage: "",
      deps: "",
      repo: MAIN_REPO,
    },
  ];

  const frozenPlan = {
    snapshot: "Sun, 13 Dec 2026 00:00:00 UTC",
    records: {
      ...Object.fromEntries(rawPkgs.map((p) => [p.name, freezePlanRecord(p)])),
      // Legacy frozen record with no `license` property at all
      "legacy-pkg": {
        version: "2.0.1",
        file: "pool/main/l/legacy-pkg/legacy-pkg_2.0.1_aarch64.deb",
        sha256: SHA_LEGACY,
        size: 54321,
        isize: 131072,
        source: "legacy-pkg",
        homepage: "https://example.org/legacy",
        deps: "",
        repo: "x11",
      },
    },
  };

  const wire = JSON.parse(JSON.stringify(frozenPlan));
  const restored = Object.fromEntries(
    Object.entries(wire.records).map(([n, rec]) => [n, restorePlanRecord(n, rec, reposByName)]),
  );
  const lockEntries = Object.fromEntries(
    Object.entries(restored).map(([n, pkg]) => [n, toLockPackageEntry(pkg)]),
  );

  assert.deepEqual(lockEntries.ripgrep, {
    name: "ripgrep",
    repo: "main",
    version: "14.1.1",
    license: "Apache-2.0",
    source: "ripgrep",
    file: "pool/main/r/ripgrep/ripgrep_14.1.1_aarch64.deb",
    sha256: SHA_RIPGREP,
    size: 1420000,
    homepage: "https://github.com/BurntSushi/ripgrep",
    recipe: "https://github.com/termux/termux-packages/tree/master/packages/ripgrep",
  });

  assert.deepEqual(lockEntries.tigervnc, {
    name: "tigervnc",
    repo: "x11",
    version: "1.14.1-2",
    license: "GPL-3.0",
    source: "tigervnc",
    file: "pool/main/t/tigervnc/tigervnc_1.14.1-2_aarch64.deb",
    sha256: SHA_BASH,
    size: 980000,
    homepage: "https://tigervnc.org/",
    recipe: "https://github.com/termux/termux-packages/tree/master/packages/tigervnc",
  });

  assert.deepEqual(lockEntries["mystery-tool"], {
    name: "mystery-tool",
    repo: "main",
    version: "0.9.0",
    license: "-",
    source: "mystery",
    file: "pool/main/m/mystery-tool/mystery-tool_0.9.0_aarch64.deb",
    sha256: SHA_CUSTOM,
    size: 12345,
    homepage: "",
    recipe: "https://github.com/termux/termux-packages/tree/master/packages/mystery",
  });

  assert.deepEqual(lockEntries["legacy-pkg"], {
    name: "legacy-pkg",
    repo: "x11",
    version: "2.0.1",
    license: "-",
    source: "legacy-pkg",
    file: "pool/main/l/legacy-pkg/legacy-pkg_2.0.1_aarch64.deb",
    sha256: SHA_LEGACY,
    size: 54321,
    homepage: "https://example.org/legacy",
    recipe: "https://github.com/termux/termux-packages/tree/master/packages/legacy-pkg",
  });
});

test("whole-bundle vs module lock projection consistency for same package", () => {
  const reposByName = new Map([
    ["main", MAIN_REPO],
    ["x11", X11_REPO],
  ]);

  const liveIndexPkg = {
    name: "bash",
    version: "5.2.37",
    license: "GPL-3.0",
    file: "pool/main/b/bash/bash_5.2.37_aarch64.deb",
    sha256: SHA_BASH,
    size: 612345,
    isize: 2097152,
    source: "bash",
    homepage: "https://www.gnu.org/software/bash/",
    deps: "ncurses, readline",
    repo: MAIN_REPO,
  };

  const planJson = JSON.stringify({
    snapshot: "Sun, 13 Dec 2026 00:00:00 UTC",
    full: ["bash"],
    records: { bash: freezePlanRecord(liveIndexPkg) },
    blocks: [{ id: "base", kind: "base", deps: [], packages: ["bash"] }],
  });

  const wholePlan = JSON.parse(planJson);
  const wholeRestored = restorePlanRecord("bash", wholePlan.records.bash, reposByName);
  const wholeBundleEntry = toLockPackageEntry(wholeRestored);

  const modulePlan = JSON.parse(planJson);
  const moduleRestored = restorePlanRecord("bash", modulePlan.records.bash, reposByName);
  const moduleBlockEntry = toLockPackageEntry(moduleRestored);

  const directIndexEntry = toLockPackageEntry(liveIndexPkg);

  const expected = {
    name: "bash",
    repo: "main",
    version: "5.2.37",
    license: "GPL-3.0",
    source: "bash",
    file: "pool/main/b/bash/bash_5.2.37_aarch64.deb",
    sha256: SHA_BASH,
    size: 612345,
    homepage: "https://www.gnu.org/software/bash/",
    recipe: "https://github.com/termux/termux-packages/tree/master/packages/bash",
  };

  assert.deepEqual(directIndexEntry, expected);
  assert.deepEqual(wholeBundleEntry, expected);
  assert.deepEqual(moduleBlockEntry, expected);
  assert.deepEqual(wholeBundleEntry, moduleBlockEntry);

  const toSbomRow = (l) => [l.name, l.version, l.license || "-", l.source, l.homepage, l.recipe, l.sha256].join("\t");
  assert.equal(toSbomRow(wholeBundleEntry), toSbomRow(moduleBlockEntry));
  assert.equal(
    toSbomRow(wholeBundleEntry),
    `bash\t5.2.37\tGPL-3.0\tbash\thttps://www.gnu.org/software/bash/\thttps://github.com/termux/termux-packages/tree/master/packages/bash\t${SHA_BASH}`,
  );
});

test("archive-sources selection: preserves permissive exclusion, conservatively selects unknown/missing, supports includeAll", () => {
  assert.equal(requiresCorrespondingSource("Apache-2.0"), false);
  assert.equal(requiresCorrespondingSource("GPL-3.0"), true);
  assert.equal(requiresCorrespondingSource(""), true);
  assert.equal(requiresCorrespondingSource("-"), true);
  assert.equal(requiresCorrespondingSource(undefined), true);

  const reposByName = new Map([
    ["main", MAIN_REPO],
    ["x11", X11_REPO],
  ]);

  const plan = JSON.parse(JSON.stringify({
    records: {
      ripgrep: freezePlanRecord({
        name: "ripgrep",
        version: "14.1.1",
        license: "Apache-2.0",
        file: "pool/main/r/ripgrep/ripgrep_14.1.1_aarch64.deb",
        sha256: SHA_RIPGREP,
        size: 1420000,
        isize: 4194304,
        source: "ripgrep",
        homepage: "https://github.com/BurntSushi/ripgrep",
        deps: "pcre2",
        repo: MAIN_REPO,
      }),
      bash: freezePlanRecord({
        name: "bash",
        version: "5.2.37",
        license: "GPL-3.0",
        file: "pool/main/b/bash/bash_5.2.37_aarch64.deb",
        sha256: SHA_BASH,
        size: 612345,
        isize: 2097152,
        source: "bash",
        homepage: "https://www.gnu.org/software/bash/",
        deps: "ncurses",
        repo: MAIN_REPO,
      }),
      "empty-lic": freezePlanRecord({
        name: "empty-lic",
        version: "1.0.0",
        license: "",
        file: "pool/main/e/empty-lic/empty-lic_1.0.0_aarch64.deb",
        sha256: SHA_CUSTOM,
        size: 1024,
        isize: 4096,
        source: "empty-lic",
        homepage: "",
        deps: "",
        repo: X11_REPO,
      }),
      "legacy-no-lic": {
        version: "2.0.0",
        file: "pool/main/l/legacy-no-lic/legacy-no-lic_2.0.0_aarch64.deb",
        sha256: SHA_LEGACY,
        size: 2048,
        isize: 8192,
        source: "legacy-no-lic",
        homepage: "",
        deps: "",
        repo: "main",
      },
    },
  }));

  const lockPackages = Object.entries(plan.records).map(([n, rec]) =>
    toLockPackageEntry(restorePlanRecord(n, rec, reposByName)),
  );
  const lockObj = { release: "devkit-2026.12.13", packages: lockPackages };

  const conservative = buildSourcePlan(lockObj, {
    includeAll: false,
    termuxRef: "deadbeef1234567890",
  });
  assert.equal(conservative.policy, "copyleft-and-unknown");
  assert.deepEqual(
    conservative.devkitPackages.map((p) => ({ name: p.name, license: p.license, repo: p.repo })),
    [
      { name: "bash", license: "GPL-3.0", repo: "main" },
      { name: "empty-lic", license: "-", repo: "x11" },
      { name: "legacy-no-lic", license: "-", repo: "main" },
    ],
  );

  const all = buildSourcePlan(lockObj, {
    includeAll: true,
    termuxRef: "deadbeef1234567890",
  });
  assert.equal(all.policy, "all-packages");
  assert.deepEqual(
    all.devkitPackages.map((p) => ({ name: p.name, license: p.license, repo: p.repo })),
    [
      { name: "ripgrep", license: "Apache-2.0", repo: "main" },
      { name: "bash", license: "GPL-3.0", repo: "main" },
      { name: "empty-lic", license: "-", repo: "x11" },
      { name: "legacy-no-lic", license: "-", repo: "main" },
    ],
  );
});

test("devkit.mjs imports and uses freezePlanRecord, restorePlanRecord, and toLockPackageEntry", () => {
  const src = fs.readFileSync(path.join(HERE, "devkit.mjs"), "utf8");
  assert.match(src, /from\s+["']\.\/plan-records\.mjs["']/);
  assert.match(src, /\bfreezePlanRecord\s*\(/);
  assert.match(src, /\brestorePlanRecord\s*\(/);
  assert.match(src, /\btoLockPackageEntry\s*\(/);
});
