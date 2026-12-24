/**
 * Deterministic Property-Based Stateful Testing (PBT) engine for Node.js
 * with automatic ddmin + 1-minimal counterexample shrinking.
 */

export class Rng {
  constructor(seed) {
    this.state = (Number(seed) >>> 0) || 0x9e3779b9;
  }

  /** Mulberry32 deterministic 32-bit PRNG */
  nextU32() {
    let t = (this.state = (this.state + 0x6d2b79f5) >>> 0);
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0);
  }

  nextFloat() {
    return this.nextU32() / 4294967296;
  }

  nextInt(bound) {
    if (bound <= 0) throw new Error("bound must be > 0");
    return this.nextU32() % bound;
  }

  range(minInc, maxInc) {
    if (minInc >= maxInc) return minInc;
    return minInc + this.nextInt(maxInc - minInc + 1);
  }

  bool() {
    return (this.nextU32() & 1) === 1;
  }

  chance(p) {
    return this.nextFloat() < p;
  }

  pick(arr) {
    return arr[this.nextInt(arr.length)];
  }

  randStr(minLen, maxLen, alphabet = "abcdefghijklmnopqrstuvwxyz0123456789_- ") {
    const n = this.range(minLen, maxLen);
    let out = "";
    for (let i = 0; i < n; i++) out += alphabet[this.nextInt(alphabet.length)];
    return out;
  }
}

export function categoryOf(msg) {
  if (!msg) return "";
  const i = msg.indexOf(" :: ");
  return i > 0 ? msg.slice(0, i) : msg;
}

/**
 * Automatic ddmin chunk-removal + 1-minimal sequence shrinker (supports sync & async checkers).
 */
export async function shrinkAsync(original, runAndCheck, targetCategory) {
  let cur = original.slice();
  const stillFails = async (seq) => {
    if (!seq.length) return false;
    const err = await runAndCheck(seq);
    if (!err) return false;
    return !targetCategory || categoryOf(err) === targetCategory;
  };

  let n = 2;
  while (cur.length >= 2) {
    const chunk = Math.max(1, Math.floor(cur.length / n));
    let reduced = false;
    for (let start = 0; start < cur.length; start += chunk) {
      const end = Math.min(cur.length, start + chunk);
      if (start === 0 && end === cur.length) continue;
      const cand = cur.slice(0, start).concat(cur.slice(end));
      if (await stillFails(cand)) {
        cur = cand;
        n = Math.max(2, n - 1);
        reduced = true;
        break;
      }
    }
    if (!reduced) {
      if (n >= cur.length) break;
      n = Math.min(cur.length, n * 2);
    }
  }

  let progress = true;
  while (progress && cur.length > 1) {
    progress = false;
    for (let i = cur.length - 1; i >= 0; i--) {
      const cand = cur.slice(0, i).concat(cur.slice(i + 1));
      if (await stillFails(cand)) {
        cur = cand;
        progress = true;
        break;
      }
    }
  }
  return cur;
}

export function shrinkSync(original, runAndCheck, targetCategory) {
  let cur = original.slice();
  const stillFails = (seq) => {
    if (!seq.length) return false;
    const err = runAndCheck(seq);
    if (!err) return false;
    return !targetCategory || categoryOf(err) === targetCategory;
  };

  let n = 2;
  while (cur.length >= 2) {
    const chunk = Math.max(1, Math.floor(cur.length / n));
    let reduced = false;
    for (let start = 0; start < cur.length; start += chunk) {
      const end = Math.min(cur.length, start + chunk);
      if (start === 0 && end === cur.length) continue;
      const cand = cur.slice(0, start).concat(cur.slice(end));
      if (stillFails(cand)) {
        cur = cand;
        n = Math.max(2, n - 1);
        reduced = true;
        break;
      }
    }
    if (!reduced) {
      if (n >= cur.length) break;
      n = Math.min(cur.length, n * 2);
    }
  }

  let progress = true;
  while (progress && cur.length > 1) {
    progress = false;
    for (let i = cur.length - 1; i >= 0; i--) {
      const cand = cur.slice(0, i).concat(cur.slice(i + 1));
      if (stillFails(cand)) {
        cur = cand;
        progress = true;
        break;
      }
    }
  }
  return cur;
}

export class SuiteReport {
  constructor(suiteName, baseSeed) {
    this.suiteName = suiteName;
    this.baseSeed = baseSeed;
    this.propertiesRun = 0;
    this.totalTrials = 0;
    this.totalSteps = 0;
    this.distinctFailures = new Map();
  }

  recordRun(trials, steps) {
    this.propertiesRun++;
    this.totalTrials += trials;
    this.totalSteps += steps;
  }

  hasFailureKey(key) {
    return this.distinctFailures.has(key);
  }

  recordFailure(key, failure) {
    if (!this.distinctFailures.has(key)) this.distinctFailures.set(key, failure);
  }

  printSummary() {
    console.log("============================================================");
    console.log(`PBT SUITE: ${this.suiteName} (baseSeed=${this.baseSeed})`);
    console.log(
      `  Properties: ${this.propertiesRun} | Trials: ${this.totalTrials} | Total Steps: ${this.totalSteps} | Distinct Violations: ${this.distinctFailures.size}`,
    );
    if (this.distinctFailures.size === 0) {
      console.log("  STATUS: PASS (0 invariant violations)");
    } else {
      console.log(`  STATUS: FOUND ${this.distinctFailures.size} DISTINCT VIOLATION(S)`);
      let idx = 1;
      for (const f of this.distinctFailures.values()) {
        console.log("------------------------------------------------------------");
        console.log(`  [${idx++}] Property: ${f.property} | Category: ${f.category}`);
        console.log(`      Seed: ${f.seed} | Shrunk: ${f.origSteps} -> ${f.shrunkSteps} step(s)`);
        console.log(`      Violation: ${f.message}`);
        console.log("      Minimal Counterexample Trace:");
        for (let i = 0; i < f.shrunkTrace.length; i++) {
          console.log(`        ${i + 1}. ${f.shrunkTrace[i]}`);
        }
      }
    }
    console.log("============================================================");
  }
}

export function parseCliArgs(defaultSeed, defaultSteps) {
  const args = process.argv.slice(2);
  let seed = process.env.PBT_SEED ? Number(process.env.PBT_SEED) : defaultSeed;
  let steps = process.env.PBT_STEPS ? Number(process.env.PBT_STEPS) : defaultSteps;
  for (let i = 0; i + 1 < args.length; i++) {
    if (args[i] === "--seed") seed = Number(args[i + 1]);
    else if (args[i] === "--steps") steps = Number(args[i + 1]);
  }
  return { seed, steps: Math.max(100, steps) };
}
