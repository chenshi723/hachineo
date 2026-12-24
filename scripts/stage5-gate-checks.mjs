/**
 * scripts/stage5-gate-checks.mjs —— Stage 5 候选产物与发布准入校验器集合（只读）
 *
 * 职责：
 *   - 子进程统一调用与命令型检查工厂（runSubprocess / makeCmdCheck）
 *   - Candidate 校验器（candidate-inputs / candidate-apks-no-devbridge / candidate-codex-protocol / candidate-device-matrix）
 *   - Release-Check 校验器（release-signed-manifest / release-staging-readback / release-signoff）
 */
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";

import {
  HEX64_RE,
  hasKey,
  isExactInt,
  isNonEmptyString,
  isPlainObject,
  sha256File,
  validateInputsManifest,
} from "./stage5-gate-schema.mjs";
import { evaluateDeviceMatrixCsv } from "./stage5-gate-matrix.mjs";

export function runSubprocess(cmd, args, { cwd, env, timeoutMs = 300_000 }) {
  const started = Date.now();
  const r = spawnSync(cmd, args, {
    cwd,
    env,
    encoding: "utf8",
    timeout: timeoutMs,
    maxBuffer: 32 * 1024 * 1024,
  });
  const durationMs = Date.now() - started;
  const stdout = r.stdout || "";
  const stderr = r.stderr || "";
  if (r.error) {
    return {
      exitCode: -1,
      durationMs,
      output: `[spawn error] ${r.error.message}\n${stdout}\n${stderr}`,
      stdout,
      stderr,
      error: r.error,
    };
  }
  return {
    exitCode: typeof r.status === "number" ? r.status : -1,
    durationMs,
    output: `${stdout}${stderr ? `\n--- STDERR ---\n${stderr}` : ""}`,
    stdout,
    stderr,
    error: null,
  };
}

export function makeCmdCheck(def, cmd, args, opts = {}) {
  const scriptPaths = Array.isArray(opts.scriptPaths) ? [...opts.scriptPaths] : [];
  if (scriptPaths.length === 0 && Array.isArray(args)) {
    for (const a of args) {
      if (typeof a === "string" && !a.startsWith("-") && (a.includes("/") || a.endsWith(".mjs") || a.endsWith(".sh") || a.endsWith(".py"))) {
        scriptPaths.push(a);
      }
    }
  }
  return {
    caseId: def.caseId,
    group: def.group,
    profiles: def.profiles,
    dependsOn: def.dependsOn || [],
    requiresAndroidJar: Boolean(opts.requiresAndroidJar),
    scriptPaths,
    run(ctx) {
      if (opts.requiresAndroidJar && !ctx.androidJar) {
        return {
          status: "BLOCKED",
          exitCode: -1,
          reason: "android.jar not found (pass --android-jar <path>; ALLOW_NO_ANDROID_JAR=1 is forbidden)",
          log: "BLOCKED: android.jar missing. Refusing to set ALLOW_NO_ANDROID_JAR=1.\n",
          durationMs: 0,
        };
      }
      const finalArgs = typeof args === "function" ? args(ctx) : args;
      const res = runSubprocess(cmd, finalArgs, {
        cwd: ctx.repoRoot,
        env: ctx.childEnv,
        timeoutMs: opts.timeoutMs || 300_000,
      });
      if (opts.postCheck) {
        return opts.postCheck(res, ctx);
      }
      return {
        status: res.exitCode === 0 ? "PASS" : "FAIL",
        exitCode: res.exitCode,
        reason: res.exitCode === 0 ? "" : `Command exited with code ${res.exitCode}`,
        log: `$ ${cmd} ${finalArgs.join(" ")}\n\n${res.output}`,
        durationMs: res.durationMs,
      };
    },
  };
}

export function buildCandidateChecks(profiles) {
  return [
    {
      caseId: "candidate-inputs",
      group: "candidate",
      profiles,
      run(ctx) {
        if (!ctx.inputsPath) {
          return {
            status: "BLOCKED",
            exitCode: -1,
            reason: "Missing required --inputs <manifest.json> for candidate/release-check profile",
            log: "BLOCKED: --inputs <manifest.json> was not provided.\n",
            durationMs: 0,
          };
        }
        if (ctx.inputsLoadError) {
          return {
            status: "FAIL",
            exitCode: 1,
            reason: `Failed to load inputs manifest: ${ctx.inputsLoadError}`,
            log: `FAIL: ${ctx.inputsLoadError}\n`,
            durationMs: 0,
          };
        }
        const v = validateInputsManifest(ctx.inputs, {
          sourceSha: ctx.repoMeta.sourceSha,
          treeSha: ctx.repoMeta.treeSha,
        });
        const extraErrors = [...v.errors];
        const artJsonPath = ctx.inputs?.artifacts?.manifestPath || ctx.inputs?.evidence?.artifactsJsonPath || ctx.inputs?.artifactsPath;
        if (isNonEmptyString(artJsonPath)) {
          if (!fs.existsSync(String(artJsonPath))) {
            extraErrors.push(`referenced artifacts.json missing: ${artJsonPath}`);
          } else {
            try {
              const artDoc = JSON.parse(fs.readFileSync(String(artJsonPath), "utf8"));
              if (!isPlainObject(artDoc)) extraErrors.push("referenced artifacts.json is not a JSON object");
              if (artDoc?.sourceSha && artDoc.sourceSha !== ctx.repoMeta.sourceSha) {
                extraErrors.push(`artifacts.json sourceSha mismatch: ${artDoc.sourceSha} != ${ctx.repoMeta.sourceSha}`);
              }
              if (artDoc?.treeSha && artDoc.treeSha !== ctx.repoMeta.treeSha) {
                extraErrors.push(`artifacts.json treeSha mismatch: ${artDoc.treeSha} != ${ctx.repoMeta.treeSha}`);
              }
              const wantArtSha = String(ctx.inputs?.artifacts?.manifestSha256 || ctx.inputs?.evidence?.artifactsJsonSha256 || "").toLowerCase();
              if (wantArtSha && sha256File(String(artJsonPath)) !== wantArtSha) {
                extraErrors.push("artifacts.json sha256 mismatch");
              }
            } catch (e) {
              extraErrors.push(`malformed referenced artifacts.json: ${e.message}`);
            }
          }
        }
        const wantJarSha = String(ctx.inputs?.toolchain?.androidJar?.sha256 || "").toLowerCase();
        if (wantJarSha && ctx.androidJar && fs.existsSync(ctx.androidJar)) {
          const actualJarSha = sha256File(ctx.androidJar);
          if (actualJarSha !== wantJarSha) {
            extraErrors.push(`android.jar sha256 mismatch: actual=${actualJarSha} inputs=${wantJarSha}`);
          }
        }
        const codexArt = ctx.inputs?.artifacts?.codex || ctx.inputs?.artifacts?.codexBinary;
        if (isPlainObject(codexArt) && isNonEmptyString(codexArt.path)) {
          const wantCodexSha = String(codexArt.sha256Bin || codexArt.sha256 || "").toLowerCase();
          if (!HEX64_RE.test(wantCodexSha)) {
            extraErrors.push("artifacts.codex missing valid 64-hex sha256");
          } else if (fs.existsSync(String(codexArt.path))) {
            const actualCodexSha = sha256File(String(codexArt.path));
            if (actualCodexSha !== wantCodexSha) {
              extraErrors.push(`artifacts.codex sha256 mismatch: actual=${actualCodexSha} expected=${wantCodexSha}`);
            }
          }
        }
        const ok = extraErrors.length === 0;
        return {
          status: ok ? "PASS" : "FAIL",
          exitCode: ok ? 0 : 1,
          reason: ok ? "" : `Invalid inputs manifest: ${extraErrors.join("; ")}`,
          log: ok
            ? `PASS: inputs manifest valid (${ctx.inputsPath}, sha256=${ctx.inputsSha256})\n`
            : `FAIL: ${extraErrors.join("\n")}\n`,
          durationMs: 0,
        };
      },
    },
    {
      caseId: "candidate-apks-no-devbridge",
      group: "candidate",
      profiles,
      dependsOn: ["candidate-inputs"],
      scriptPaths: ["scripts/verify-apk-no-devbridge.mjs"],
      run(ctx) {
        const apks = ctx.inputs?.artifacts?.apks;
        if (!isPlainObject(apks) || Object.keys(apks).length === 0) {
          return {
            status: "BLOCKED",
            exitCode: -1,
            reason: "No candidate APKs declared under inputs.artifacts.apks",
            log: "BLOCKED: inputs.artifacts.apks is empty or missing.\n",
            durationMs: 0,
          };
        }
        const reqVariants = Array.isArray(ctx.inputs?.artifacts?.requiredApks)
          ? ctx.inputs.artifacts.requiredApks.map(String)
          : [];
        const missingVariants = reqVariants.filter((v) => !hasKey(apks, v));
        if (missingVariants.length > 0) {
          return {
            status: "BLOCKED",
            exitCode: -1,
            reason: `Missing required candidate APK variant(s): ${missingVariants.join(", ")}`,
            log: `BLOCKED: missing required APK variants: ${missingVariants.join(", ")}\n`,
            durationMs: 0,
          };
        }
        const logs = [];
        let totalMs = 0;
        for (const [variantId, entry] of Object.entries(apks)) {
          if (!isPlainObject(entry)) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: `Invalid APK entry for variant ${variantId}`,
              log: logs.join("\n") + `\nFAIL: APK entry ${variantId} must be object\n`,
              durationMs: totalMs,
            };
          }
          const apkPath = String(entry.path || "");
          const wantSha = String(entry.sha256 || "").trim().toLowerCase();
          if (!apkPath || !fs.existsSync(apkPath)) {
            return {
              status: "BLOCKED",
              exitCode: -1,
              reason: `Candidate APK missing on disk for variant ${variantId}: ${apkPath || "(empty)"}`,
              log: logs.join("\n") + `\nBLOCKED: missing APK ${variantId} -> ${apkPath}\n`,
              durationMs: totalMs,
            };
          }
          let st;
          try {
            st = fs.statSync(apkPath);
          } catch {
            st = null;
          }
          if (!st || !st.isFile() || st.size === 0) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: `Candidate APK is empty or non-regular file for ${variantId}`,
              log: logs.join("\n") + `\nFAIL: ${variantId} empty or non-regular file (${apkPath})\n`,
              durationMs: totalMs,
            };
          }
          if (isExactInt(entry.sizeBytes) && st.size !== entry.sizeBytes) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: `Size mismatch for APK ${variantId}: expected=${entry.sizeBytes} actual=${st.size}`,
              log: logs.join("\n") + `\nFAIL: ${variantId} size expected=${entry.sizeBytes} actual=${st.size}\n`,
              durationMs: totalMs,
            };
          }
          if (!HEX64_RE.test(wantSha)) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: `Missing or invalid sha256 digest for APK ${variantId}`,
              log: logs.join("\n") + `\nFAIL: ${variantId} requires 64-hex sha256\n`,
              durationMs: totalMs,
            };
          }
          const actualSha = sha256File(apkPath);
          if (actualSha !== wantSha) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: `SHA-256 mismatch for APK ${variantId}`,
              log: logs.join("\n") + `\nFAIL: ${variantId} expected=${wantSha} actual=${actualSha}\n`,
              durationMs: totalMs,
            };
          }
          const r = runSubprocess("node", ["scripts/verify-apk-no-devbridge.mjs", apkPath], {
            cwd: ctx.repoRoot,
            env: ctx.childEnv,
            timeoutMs: 120_000,
          });
          totalMs += r.durationMs;
          logs.push(`[${variantId}] sha256=${actualSha} size=${st.size} exit=${r.exitCode}\n${r.output}`);
          if (r.exitCode !== 0) {
            return {
              status: "FAIL",
              exitCode: r.exitCode,
              reason: `verify-apk-no-devbridge failed for ${variantId}`,
              log: logs.join("\n"),
              durationMs: totalMs,
            };
          }
          if (entry.packageName || entry.versionCode || entry.targetSdk) {
            const badging = runSubprocess("aapt2", ["dump", "badging", apkPath], {
              cwd: ctx.repoRoot,
              env: ctx.childEnv,
              timeoutMs: 30_000,
            });
            if (badging.exitCode === 0) {
              const out = badging.stdout;
              if (entry.packageName && !out.includes(`package: name='${entry.packageName}'`)) {
                return {
                  status: "FAIL",
                  exitCode: 1,
                  reason: `APK packageName mismatch for ${variantId} (expected ${entry.packageName})`,
                  log: logs.join("\n") + `\nFAIL: aapt2 badging mismatch for ${variantId}\n`,
                  durationMs: totalMs,
                };
              }
              if (entry.versionCode && !out.includes(`versionCode='${entry.versionCode}'`)) {
                return {
                  status: "FAIL",
                  exitCode: 1,
                  reason: `APK versionCode mismatch for ${variantId} (expected ${entry.versionCode})`,
                  log: logs.join("\n") + `\nFAIL: aapt2 versionCode mismatch for ${variantId}\n`,
                  durationMs: totalMs,
                };
              }
              if (entry.targetSdk && !out.includes(`targetSdkVersion:'${entry.targetSdk}'`)) {
                return {
                  status: "FAIL",
                  exitCode: 1,
                  reason: `APK targetSdk mismatch for ${variantId} (expected ${entry.targetSdk})`,
                  log: logs.join("\n") + `\nFAIL: aapt2 targetSdk mismatch for ${variantId}\n`,
                  durationMs: totalMs,
                };
              }
            }
          }
        }
        return {
          status: "PASS",
          exitCode: 0,
          reason: "",
          log: logs.join("\n"),
          durationMs: totalMs,
        };
      },
    },
    {
      caseId: "candidate-codex-protocol",
      group: "candidate",
      profiles,
      dependsOn: ["candidate-inputs"],
      run(ctx) {
        const proto = ctx.inputs?.evidence?.codexProtocol;
        if (!isPlainObject(proto) || !proto.reportPath || !fs.existsSync(String(proto.reportPath))) {
          return {
            status: "BLOCKED",
            exitCode: -1,
            reason: "Missing real candidate Codex app-server loopback protocol evidence (inputs.evidence.codexProtocol.reportPath)",
            log: "BLOCKED: real candidate codex protocol evidence missing.\n",
            durationMs: 0,
          };
        }
        const reportPath = String(proto.reportPath);
        try {
          const st = fs.statSync(reportPath);
          if (!st.isFile() || st.size === 0) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: "Codex protocol evidence file is empty",
              log: "FAIL: empty codex protocol evidence file\n",
              durationMs: 0,
            };
          }
          if (proto.sha256) {
            const actualReportSha = sha256File(reportPath);
            if (actualReportSha !== String(proto.sha256).toLowerCase()) {
              return {
                status: "FAIL",
                exitCode: 1,
                reason: "Codex protocol evidence file SHA-256 mismatch",
                log: `FAIL: report sha256 expected=${proto.sha256} actual=${actualReportSha}\n`,
                durationMs: 0,
              };
            }
          }
          const doc = JSON.parse(fs.readFileSync(reportPath, "utf8"));
          const binSha = String(doc?.binarySha256 || "").trim().toLowerCase();
          if (doc?.status !== "PASS" || !HEX64_RE.test(binSha)) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: "Codex protocol evidence report is not PASS or lacks valid binarySha256",
              log: `FAIL: ${JSON.stringify(doc, null, 2)}\n`,
              durationMs: 0,
            };
          }
          if (doc.sourceSha && doc.sourceSha !== ctx.repoMeta.sourceSha) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: `Codex protocol evidence sourceSha mismatch (${doc.sourceSha} != ${ctx.repoMeta.sourceSha})`,
              log: "FAIL: sourceSha mismatch\n",
              durationMs: 0,
            };
          }
          const expectedBinSha = String(
            proto.expectedBinarySha256 ||
            ctx.inputs?.artifacts?.codex?.sha256Bin ||
            ctx.inputs?.artifacts?.codex?.sha256 ||
            ctx.inputs?.artifacts?.codexBinary?.sha256 ||
            ""
          ).trim().toLowerCase();
          if (expectedBinSha && binSha !== expectedBinSha) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: `Codex protocol binarySha256 mismatch (${binSha} != ${expectedBinSha})`,
              log: "FAIL: binarySha256 mismatch against declared codex artifact\n",
              durationMs: 0,
            };
          }
          const manPath = ctx.inputs?.artifacts?.releaseManifestPath;
          if (isNonEmptyString(manPath) && fs.existsSync(String(manPath))) {
            try {
              const manDoc = JSON.parse(fs.readFileSync(String(manPath), "utf8"));
              if (manDoc?.sha256Bin && String(manDoc.sha256Bin).toLowerCase() !== binSha) {
                return {
                  status: "FAIL",
                  exitCode: 1,
                  reason: "Codex protocol binarySha256 does not match releaseManifest sha256Bin",
                  log: `FAIL: binarySha256=${binSha} != manifest.sha256Bin=${manDoc.sha256Bin}\n`,
                  durationMs: 0,
                };
              }
            } catch {
              // Malformed releaseManifest handled by release-signed-manifest.
            }
          }
          if (Array.isArray(doc.checks)) {
            if (doc.checks.length === 0) {
              return {
                status: "FAIL",
                exitCode: 1,
                reason: "Codex protocol evidence checks array is empty",
                log: "FAIL: checks array is empty\n",
                durationMs: 0,
              };
            }
            const badCheck = doc.checks.find((c) => (c?.status && c.status !== "PASS") || c?.ok === false);
            if (badCheck) {
              return {
                status: "FAIL",
                exitCode: 1,
                reason: "Codex protocol evidence contains failed subcheck",
                log: `FAIL: subcheck failed: ${JSON.stringify(badCheck)}\n`,
                durationMs: 0,
              };
            }
          }
          return {
            status: "PASS",
            exitCode: 0,
            reason: "",
            log: `PASS: codex protocol evidence verified (binarySha256=${binSha})\n`,
            durationMs: 0,
          };
        } catch (err) {
          return {
            status: "FAIL",
            exitCode: 1,
            reason: `Malformed codex protocol evidence JSON: ${err.message}`,
            log: `FAIL: ${err.message}\n`,
            durationMs: 0,
          };
        }
      },
    },
    {
      caseId: "candidate-device-matrix",
      group: "candidate",
      profiles,
      dependsOn: ["candidate-inputs"],
      run(ctx) {
        const dmPath = ctx.inputs?.evidence?.deviceMatrixPath;
        if (!dmPath || !fs.existsSync(String(dmPath))) {
          return {
            status: "BLOCKED",
            exitCode: -1,
            reason: "Missing device matrix evidence file (inputs.evidence.deviceMatrixPath)",
            log: "BLOCKED: deviceMatrixPath missing.\n",
            durationMs: 0,
          };
        }
        const text = fs.readFileSync(String(dmPath), "utf8");
        return evaluateDeviceMatrixCsv(text, ctx);
      },
    },
  ];
}

export function buildReleaseChecks(profiles) {
  return [
    {
      caseId: "release-signed-manifest",
      group: "release",
      profiles,
      dependsOn: ["candidate-inputs"],
      run(ctx) {
        const manPath = ctx.inputs?.artifacts?.releaseManifestPath;
        const sumsPath = ctx.inputs?.artifacts?.sha256SumsPath;
        if (!manPath || !fs.existsSync(String(manPath)) || !sumsPath || !fs.existsSync(String(sumsPath))) {
          return {
            status: "BLOCKED",
            exitCode: -1,
            reason: "Missing releaseManifestPath or sha256SumsPath for release-check",
            log: `BLOCKED: releaseManifestPath=${manPath || "(missing)"} sha256SumsPath=${sumsPath || "(missing)"}\n`,
            durationMs: 0,
          };
        }
        try {
          const manStat = fs.statSync(String(manPath));
          const sumsStat = fs.statSync(String(sumsPath));
          if (!manStat.isFile() || manStat.size === 0 || !sumsStat.isFile() || sumsStat.size === 0) {
            return { status: "FAIL", exitCode: 1, reason: "release manifest or SHA256SUMS is empty", log: "FAIL: empty release artifact\n", durationMs: 0 };
          }
          if (ctx.inputs?.artifacts?.releaseManifestSha256) {
            const actualManSha = sha256File(String(manPath));
            if (actualManSha !== String(ctx.inputs.artifacts.releaseManifestSha256).toLowerCase()) {
              return { status: "FAIL", exitCode: 1, reason: "releaseManifestPath SHA-256 mismatch", log: "FAIL: releaseManifestSha256 mismatch\n", durationMs: 0 };
            }
          }
          if (ctx.inputs?.artifacts?.sha256SumsSha256) {
            const actualSumsSha = sha256File(String(sumsPath));
            if (actualSumsSha !== String(ctx.inputs.artifacts.sha256SumsSha256).toLowerCase()) {
              return { status: "FAIL", exitCode: 1, reason: "sha256SumsPath SHA-256 mismatch", log: "FAIL: sha256SumsSha256 mismatch\n", durationMs: 0 };
            }
          }
          const doc = JSON.parse(fs.readFileSync(String(manPath), "utf8"));
          const reqFields = ["schemaVersion", "engine", "tag", "sha256Zst", "sha256Bin", "signature", "noticesSha256"];
          for (const k of reqFields) {
            if (!hasKey(doc, k)) {
              return { status: "FAIL", exitCode: 1, reason: `release manifest missing ${k}`, log: `FAIL: missing ${k}\n`, durationMs: 0 };
            }
          }
          const shaZst = String(doc.sha256Zst).toLowerCase();
          const shaBin = String(doc.sha256Bin).toLowerCase();
          const shaNotices = String(doc.noticesSha256).toLowerCase();
          if (
            doc.schemaVersion !== 1 ||
            !isNonEmptyString(doc.engine) ||
            !isNonEmptyString(doc.tag) ||
            !HEX64_RE.test(shaZst) ||
            !HEX64_RE.test(shaBin) ||
            !HEX64_RE.test(shaNotices)
          ) {
            return { status: "FAIL", exitCode: 1, reason: "release manifest schema or digest invalid", log: "FAIL: invalid schema/digest\n", durationMs: 0 };
          }
          const sigBytes = Buffer.from(String(doc.signature), "base64");
          if (sigBytes.length !== 64) {
            return { status: "FAIL", exitCode: 1, reason: "release manifest signature must decode to 64 bytes", log: `FAIL: signature byte length=${sigBytes.length}\n`, durationMs: 0 };
          }
          const pubPem = ctx.inputs?.artifacts?.releasePublicKeyPem || doc.publicKeyPem;
          if (isNonEmptyString(pubPem)) {
            const payload = Buffer.from(`${doc.tag}\n${doc.assetName || doc.asset || ""}\n${shaZst}\n${shaBin}\n${shaNotices}\n`, "utf8");
            let sigOk = false;
            try {
              sigOk = crypto.verify(null, payload, String(pubPem), sigBytes);
            } catch {
              sigOk = false;
            }
            if (!sigOk) {
              return { status: "FAIL", exitCode: 1, reason: "release manifest Ed25519 signature verification failed", log: "FAIL: Ed25519 signature invalid\n", durationMs: 0 };
            }
          }

          const sumsLines = fs.readFileSync(String(sumsPath), "utf8").split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
          if (sumsLines.length === 0) {
            return { status: "FAIL", exitCode: 1, reason: "SHA256SUMS is empty", log: "FAIL: empty SHA256SUMS\n", durationMs: 0 };
          }
          const sumsDigests = new Set();
          const sumsByName = new Map();
          for (const line of sumsLines) {
            const m = /^([0-9a-f]{64})\s+\*?(.+)$/i.exec(line);
            if (!m) {
              return { status: "FAIL", exitCode: 1, reason: `Malformed SHA256SUMS line: ${line}`, log: "FAIL: malformed SHA256SUMS line\n", durationMs: 0 };
            }
            const d = m[1].toLowerCase();
            const f = path.basename(m[2].trim());
            sumsDigests.add(d);
            sumsByName.set(f, d);
          }
          if (!sumsDigests.has(shaZst) || !sumsDigests.has(shaBin)) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: "SHA256SUMS must contain both sha256Zst and sha256Bin digests",
              log: "FAIL: SHA256SUMS missing sha256Zst or sha256Bin\n",
              durationMs: 0,
            };
          }
          const assetBase = path.basename(String(doc.assetName || doc.asset || ""));
          if (assetBase && sumsByName.has(assetBase) && sumsByName.get(assetBase) !== shaZst) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: `SHA256SUMS digest for ${assetBase} does not match manifest sha256Zst`,
              log: `FAIL: asset ${assetBase} digest mismatch in SHA256SUMS\n`,
              durationMs: 0,
            };
          }
          const expectedCodexBinSha = String(
            ctx.inputs?.artifacts?.codex?.sha256Bin ||
            ctx.inputs?.artifacts?.codex?.sha256 ||
            ctx.inputs?.artifacts?.codexBinary?.sha256 ||
            ""
          ).trim().toLowerCase();
          if (expectedCodexBinSha && shaBin !== expectedCodexBinSha) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: "release manifest sha256Bin does not match inputs.artifacts.codex digest",
              log: `FAIL: manifest sha256Bin=${shaBin} != inputs.artifacts.codex=${expectedCodexBinSha}\n`,
              durationMs: 0,
            };
          }
          return { status: "PASS", exitCode: 0, reason: "", log: `PASS: release manifest & SHA256SUMS verified (${doc.tag})\n`, durationMs: 0 };
        } catch (err) {
          return { status: "FAIL", exitCode: 1, reason: `Malformed release manifest: ${err.message}`, log: `FAIL: ${err.message}\n`, durationMs: 0 };
        }
      },
    },
    {
      caseId: "release-staging-readback",
      group: "release",
      profiles,
      dependsOn: ["release-signed-manifest"],
      run(ctx) {
        const rbPath = ctx.inputs?.evidence?.stagingReadbackPath;
        if (!rbPath || !fs.existsSync(String(rbPath))) {
          return {
            status: "BLOCKED",
            exitCode: -1,
            reason: "Missing staging readback evidence (inputs.evidence.stagingReadbackPath)",
            log: "BLOCKED: stagingReadbackPath missing.\n",
            durationMs: 0,
          };
        }
        try {
          const st = fs.statSync(String(rbPath));
          if (!st.isFile() || st.size === 0) {
            return { status: "FAIL", exitCode: 1, reason: "Staging readback file is empty", log: "FAIL: empty staging readback file\n", durationMs: 0 };
          }
          if (ctx.inputs?.evidence?.stagingReadbackSha256) {
            const actualRbSha = sha256File(String(rbPath));
            if (actualRbSha !== String(ctx.inputs.evidence.stagingReadbackSha256).toLowerCase()) {
              return { status: "FAIL", exitCode: 1, reason: "Staging readback file SHA-256 mismatch", log: "FAIL: stagingReadbackSha256 mismatch\n", durationMs: 0 };
            }
          }
          const doc = JSON.parse(fs.readFileSync(String(rbPath), "utf8"));
          if (doc.status !== "PASS" || doc.sourceSha !== ctx.repoMeta.sourceSha) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: "Staging readback is not PASS or sourceSha does not match candidate",
              log: `FAIL: readback=${JSON.stringify(doc)}\n`,
              durationMs: 0,
            };
          }
          if (doc.treeSha && doc.treeSha !== ctx.repoMeta.treeSha) {
            return {
              status: "FAIL",
              exitCode: 1,
              reason: `Staging readback treeSha mismatch (${doc.treeSha} != ${ctx.repoMeta.treeSha})`,
              log: "FAIL: treeSha mismatch\n",
              durationMs: 0,
            };
          }
          const rawAssets = doc.assets ?? doc.artifacts;
          const readbackDigests = new Set();
          if (Array.isArray(rawAssets)) {
            if (rawAssets.length === 0) {
              return { status: "FAIL", exitCode: 1, reason: "Staging readback assets array is empty", log: "FAIL: empty assets\n", durationMs: 0 };
            }
            for (const item of rawAssets) {
              const s = String(item?.sha256 || "").trim().toLowerCase();
              if (!HEX64_RE.test(s) || (item?.sizeBytes !== undefined && (!isExactInt(item.sizeBytes) || item.sizeBytes <= 0))) {
                return { status: "FAIL", exitCode: 1, reason: "Staging readback asset entry has invalid sha256 or sizeBytes", log: `FAIL: invalid asset ${JSON.stringify(item)}\n`, durationMs: 0 };
              }
              readbackDigests.add(s);
            }
          } else if (isPlainObject(rawAssets)) {
            const entries = Object.entries(rawAssets);
            if (entries.length === 0) {
              return { status: "FAIL", exitCode: 1, reason: "Staging readback assets object is empty", log: "FAIL: empty assets\n", durationMs: 0 };
            }
            for (const [name, val] of entries) {
              const s = isPlainObject(val) ? String(val.sha256 || "").trim().toLowerCase() : String(val || "").trim().toLowerCase();
              if (!HEX64_RE.test(s) || (isPlainObject(val) && val.sizeBytes !== undefined && (!isExactInt(val.sizeBytes) || val.sizeBytes <= 0))) {
                return { status: "FAIL", exitCode: 1, reason: `Staging readback asset ${name} has invalid sha256 or sizeBytes`, log: `FAIL: invalid asset ${name}\n`, durationMs: 0 };
              }
              readbackDigests.add(s);
            }
          } else {
            return { status: "FAIL", exitCode: 1, reason: "Staging readback missing assets/artifacts digest list", log: "FAIL: missing assets/artifacts\n", durationMs: 0 };
          }

          if (isPlainObject(ctx.inputs?.artifacts?.apks)) {
            for (const [variantId, entry] of Object.entries(ctx.inputs.artifacts.apks)) {
              const wantSha = String(entry?.sha256 || "").trim().toLowerCase();
              if (HEX64_RE.test(wantSha) && !readbackDigests.has(wantSha)) {
                return {
                  status: "FAIL",
                  exitCode: 1,
                  reason: `Staging readback missing APK digest for ${variantId}`,
                  log: `FAIL: missing APK ${variantId} digest (${wantSha}) in readback\n`,
                  durationMs: 0,
                };
              }
            }
          }
          const manPath = ctx.inputs?.artifacts?.releaseManifestPath;
          if (isNonEmptyString(manPath) && fs.existsSync(String(manPath))) {
            const manDoc = JSON.parse(fs.readFileSync(String(manPath), "utf8"));
            const zstSha = String(manDoc?.sha256Zst || "").toLowerCase();
            if (HEX64_RE.test(zstSha) && !readbackDigests.has(zstSha)) {
              return {
                status: "FAIL",
                exitCode: 1,
                reason: "Staging readback missing release manifest sha256Zst",
                log: `FAIL: missing release sha256Zst (${zstSha}) in readback\n`,
                durationMs: 0,
              };
            }
          }
          return { status: "PASS", exitCode: 0, reason: "", log: `PASS: staging readback verified for same candidate SHA (${readbackDigests.size} assets)\n`, durationMs: 0 };
        } catch (err) {
          return { status: "FAIL", exitCode: 1, reason: `Malformed staging readback JSON: ${err.message}`, log: `FAIL: ${err.message}\n`, durationMs: 0 };
        }
      },
    },
    {
      caseId: "release-signoff",
      group: "release",
      profiles,
      dependsOn: ["release-staging-readback", "candidate-device-matrix"],
      run(ctx) {
        const signoff = ctx.inputs?.signoff;
        if (!isPlainObject(signoff) || signoff.approved !== true || !isNonEmptyString(signoff.releaseOwner)) {
          return {
            status: "BLOCKED",
            exitCode: -1,
            reason: "Missing release owner signoff (inputs.signoff.approved=true & releaseOwner)",
            log: "BLOCKED: release owner signoff missing.\n",
            durationMs: 0,
          };
        }
        if (signoff.testingSignatureOnly === true) {
          return {
            status: "FAIL",
            exitCode: 1,
            reason: "Testing signature cannot be admitted as release signoff",
            log: "FAIL: testingSignatureOnly=true is forbidden for release-check.\n",
            durationMs: 0,
          };
        }
        return {
          status: "PASS",
          exitCode: 0,
          reason: "",
          log: `PASS: release signoff recorded (owner=${signoff.releaseOwner})\n`,
          durationMs: 0,
        };
      },
    },
  ];
}
