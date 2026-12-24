package ha.chi.neo.pbt;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Deterministic Property-Based Stateful Testing (PBT) engine with automatic ddmin shrinking.
 */
public final class PbtCore {
    private PbtCore() {}

    /** SplitMix64 deterministic PRNG. */
    public static final class Rng {
        private long state;

        public Rng(long seed) {
            this.state = seed;
        }

        public long nextLong() {
            long z = (state += 0x9e3779b97f4a7c15L);
            z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
            z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
            return z ^ (z >>> 31);
        }

        public int nextInt(int bound) {
            if (bound <= 0) throw new IllegalArgumentException("bound must be > 0");
            return (int) Long.remainderUnsigned(nextLong(), bound);
        }

        public int nextInt(int minInclusive, int maxInclusive) {
            if (minInclusive >= maxInclusive) return minInclusive;
            long span = (long) maxInclusive - (long) minInclusive + 1L;
            return (int) (minInclusive + Long.remainderUnsigned(nextLong(), span));
        }

        public boolean nextBool() {
            return (nextLong() & 1L) != 0L;
        }

        public boolean chance(double p) {
            double u = (nextLong() >>> 11) * 0x1.0p-53;
            return u < p;
        }

        @SafeVarargs
        public final <T> T pick(T... arr) {
            return arr[nextInt(arr.length)];
        }

        public <T> T pick(List<T> list) {
            return list.get(nextInt(list.size()));
        }

        public String randAscii(int minLen, int maxLen) {
            int len = nextInt(minLen, maxLen);
            StringBuilder sb = new StringBuilder(len);
            for (int i = 0; i < len; i++) {
                sb.append((char) ('a' + nextInt(26)));
            }
            return sb.toString();
        }
    }

    public record Failure(
        String property,
        String category,
        long seed,
        int origSteps,
        int shrunkSteps,
        String message,
        List<String> shrunkTrace
    ) {}

    public static final class SuiteReport {
        public final String suiteName;
        public final long baseSeed;
        public int propertiesRun;
        public long totalTrials;
        public long totalSteps;
        public final Map<String, Failure> distinctFailures = new LinkedHashMap<>();

        public SuiteReport(String suiteName, long baseSeed) {
            this.suiteName = suiteName;
            this.baseSeed = baseSeed;
        }

        public void recordRun(long trials, long steps) {
            this.propertiesRun++;
            this.totalTrials += trials;
            this.totalSteps += steps;
        }

        public boolean hasFailureKey(String key) {
            return distinctFailures.containsKey(key);
        }

        public void recordFailure(String key, Failure f) {
            distinctFailures.putIfAbsent(key, f);
        }

        public void printSummary() {
            System.out.println("============================================================");
            System.out.printf("PBT SUITE: %s (baseSeed=%d)%n", suiteName, baseSeed);
            System.out.printf("  Properties: %d | Trials: %d | Total Steps: %d | Distinct Violations: %d%n",
                propertiesRun, totalTrials, totalSteps, distinctFailures.size());
            if (distinctFailures.isEmpty()) {
                System.out.println("  STATUS: PASS (0 invariant violations)");
            } else {
                System.out.println("  STATUS: FOUND " + distinctFailures.size() + " DISTINCT VIOLATION(S)");
                int idx = 1;
                for (Failure f : distinctFailures.values()) {
                    System.out.println("------------------------------------------------------------");
                    System.out.printf("  [%d] Property: %s | Category: %s%n", idx++, f.property(), f.category());
                    System.out.printf("      Seed: %d | Shrunk: %d -> %d step(s)%n", f.seed(), f.origSteps(), f.shrunkSteps());
                    System.out.printf("      Violation: %s%n", f.message());
                    System.out.println("      Minimal Counterexample Trace:");
                    for (int i = 0; i < f.shrunkTrace().size(); i++) {
                        System.out.printf("        %d. %s%n", i + 1, f.shrunkTrace().get(i));
                    }
                }
            }
            System.out.println("============================================================");
        }
    }

    /**
     * Extract short failure category tag (prefix before " :: " if present) so shrinking preserves the same bug class.
     */
    public static String categoryOf(String failureMsg) {
        if (failureMsg == null) return "";
        int cut = failureMsg.indexOf(" :: ");
        return cut > 0 ? failureMsg.substring(0, cut) : failureMsg;
    }

    /**
     * Automatic ddmin + 1-minimal sequence shrinker with optional per-command simplification.
     */
    public static <T> List<T> shrink(
        List<T> original,
        Function<List<T>, String> runAndCheck,
        String targetCategory,
        Function<T, List<T>> cmdShrinker
    ) {
        List<T> cur = new ArrayList<>(original);
        Function<List<T>, Boolean> stillFails = seq -> {
            if (seq.isEmpty()) return false;
            String err = runAndCheck.apply(seq);
            if (err == null) return false;
            return targetCategory == null || targetCategory.isEmpty() || targetCategory.equals(categoryOf(err));
        };

        // Phase 1: Delta-debugging chunk removal
        int n = 2;
        while (cur.size() >= 2) {
            int chunk = Math.max(1, cur.size() / n);
            boolean reduced = false;
            for (int start = 0; start < cur.size(); start += chunk) {
                int end = Math.min(cur.size(), start + chunk);
                if (start == 0 && end == cur.size()) continue;
                List<T> cand = new ArrayList<>(cur.size() - (end - start));
                cand.addAll(cur.subList(0, start));
                cand.addAll(cur.subList(end, cur.size()));
                if (stillFails.apply(cand)) {
                    cur = cand;
                    n = Math.max(2, n - 1);
                    reduced = true;
                    break;
                }
            }
            if (!reduced) {
                if (n >= cur.size()) break;
                n = Math.min(cur.size(), n * 2);
            }
        }

        // Phase 2: 1-minimal single-step deletion until fixed point
        boolean progress = true;
        while (progress && cur.size() > 1) {
            progress = false;
            for (int i = cur.size() - 1; i >= 0; i--) {
                List<T> cand = new ArrayList<>(cur.size() - 1);
                cand.addAll(cur.subList(0, i));
                cand.addAll(cur.subList(i + 1, cur.size()));
                if (stillFails.apply(cand)) {
                    cur = cand;
                    progress = true;
                    break;
                }
            }
        }

        // Phase 3: Command parameter shrinking
        if (cmdShrinker != null) {
            boolean cmdProgress = true;
            int guard = 0;
            while (cmdProgress && guard++ < 64) {
                cmdProgress = false;
                for (int i = 0; i < cur.size(); i++) {
                    List<T> smaller = cmdShrinker.apply(cur.get(i));
                    if (smaller == null || smaller.isEmpty()) continue;
                    for (T repl : smaller) {
                        List<T> cand = new ArrayList<>(cur);
                        cand.set(i, repl);
                        if (stillFails.apply(cand)) {
                            cur = cand;
                            cmdProgress = true;
                            break;
                        }
                    }
                    if (cmdProgress) break;
                }
            }
        }
        return cur;
    }

    public static long parseSeed(String[] args, long defaultSeed) {
        for (int i = 0; i + 1 < args.length; i++) {
            if ("--seed".equals(args[i])) return Long.parseLong(args[i + 1]);
        }
        String env = System.getenv("PBT_SEED");
        if (env != null && !env.isBlank()) return Long.parseLong(env.trim());
        return defaultSeed;
    }

    public static int parseSteps(String[] args, int defaultSteps) {
        for (int i = 0; i + 1 < args.length; i++) {
            if ("--steps".equals(args[i])) return Math.max(100, Integer.parseInt(args[i + 1]));
        }
        String env = System.getenv("PBT_STEPS");
        if (env != null && !env.isBlank()) return Math.max(100, Integer.parseInt(env.trim()));
        return defaultSteps;
    }
}
