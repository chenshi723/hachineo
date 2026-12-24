import ha.chi.neo.ui.model.BlockCodec;
import ha.chi.neo.ui.model.DrawerCodec;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.LiveStatusCodec;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.StreamEventCodec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * High-volume randomized, nested, truncated, Unicode, and adversarial fuzzer for
 * pure-JVM parsers in android/java/ha/chi/neo/ui/model/:
 *   - MiniJson (+ JsonWriter round-trip)
 *   - StreamEventCodec (+ BlockCodec)
 *   - DrawerCodec
 *   - LiveStatusCodec
 */
public final class JavaParserFuzzer {
    private static final int ITERS_PER_TARGET = Integer.getInteger("fuzz.iters", 60_000);
    private static final long SEED = Long.getLong("fuzz.seed", 0x5EED20261211L);

    private static final List<String> FINDINGS = new ArrayList<>();
    private static int unexpectedCrashes = 0;

    private static final String[] EVENT_TYPES = {
        "hello", "sync", "patch_blocks", "update_block", "reset_msg", "reset_live",
        "session_created", "session_meta", "sessions_changed", "session_gone",
        "run_start", "run_end", "state", "tasks", "perm_mode", "session_model",
        "bookmarks_changed", "usage", "compacted", "compacting", "session_switched",
        "quota", "billing", "run_tokens", "ag", "sub_done", "bg_done", "", "unknown_ev",
        "null", "\u0000", "🔥"
    };

    private static final String[] BLOCK_TYPES = {
        "msg_header", "paragraph", "msg_prose", "code", "table", "math",
        "image", "tool_group", "ag_mark", "perm_card", "note", "divider",
        "msg_footer", "unknown_future_type", ""
    };

    private static final String[] INTERESTING_STRINGS = {
        "", " ", "0", "-0", "1", "-1", "true", "false", "null", "NaN", "Infinity",
        "run Bash(ls)", "RUN ", "run ", "İrun ", "AskUserQuestion(x)", "ExitPlanMode()",
        "Bash()", "(foo)", "a(b)c", "a((b))", "\u0000", "\uD800", "\uDC00", "\uD83D\uDE80",
        "中文测试🚀\n\r\t\"\\", "a".repeat(256), "completed", "cancelled", "canceled",
        "stopped", "error", "failed", "done", "spawn", "resume", "msg", "msg_ok", "summary",
        "tool_use", "tool_result", "assistant", "setMode", "addRules", "acceptEdits"
    };

    private static final String[] JSON_KEYS = {
        "type", "boot", "cid", "busSeq", "schemaEpoch", "resume", "msgId", "sessionId",
        "runId", "fromIndex", "deleteCount", "blocks", "blockId", "patch", "cwd", "op",
        "title", "pinned", "misc", "ids", "id", "usage", "contextTokens", "context_tokens",
        "contextWindow", "context_window", "outputTokens", "output_tokens", "durationMs",
        "aborted", "tasks", "mode", "model", "effort", "provider", "used", "post",
        "postTokens", "fromSessionId", "out", "k", "name", "by", "status", "why", "file",
        "at", "ok", "toolId", "parent", "summary", "error", "q", "results", "snippet",
        "count", "inTitle", "mtime", "sizeKb", "total", "items", "deletedAt", "size",
        "purgePending", "keepDays", "sid", "uuid", "off", "para", "role", "excerpt",
        "records", "mid", "from", "to", "err", "tool", "depth", "steps", "input", "text",
        "cancelled", "runs", "queue", "interrupted", "acpBg", "maxParallel", "lastSessionId",
        "permMode", "perms", "bgList", "startedAt", "idle", "sealed", "held", "intr",
        "sched", "storageHold", "unstarted", "started", "card", "cause", "textCut",
        "sideTools", "req", "projectId", "pin", "subject", "active", "activeForm", "blocked",
        "suggestions", "rules", "toolName", "ruleContent", "guard", "cat", "what",
        "questions", "question", "options", "label", "description", "multiSelect",
        "is_multi_select", "blockedPath", "reason", "answersUnsupported", "bytes",
        "observable", "logPath", "lastActiveAt", "expiresAt", "oneShot", "plan", "Plan",
        "CommandLine", "command", "toolSummary", "spans", "tokens", "headers", "rows",
        "alignments", "s", "e", "start", "end", "c", "cls", "a", "arg", "toolResults",
        "variant", "level", "indent", "marker", "checked", "lang", "code", "closed",
        "lineCount", "truncated", "tex", "unicode", "complex", "path", "url", "alt",
        "width", "height", "missing", "expanded", "permId", "detail", "decision",
        "resolved", "noteKey", "kind", "meta", "copyText", "streaming", "label", "badge"
    };

    private static final char[] RAW_JSON_ALPHABET = (
        "{}[]\":,0123456789-+.eEtfnualsrb\\/\n\r\t " +
        "abcdefABCDEFxyz\u0000\u001f\u007f\uD800\uDC00\uFF10\u0661🔥"
    ).toCharArray();

    private static final class Stats {
        final String name;
        int total;
        int ok;
        int expectedIae;
        int unexpected;
        long totalNanos;
        long maxNanos;
        long[] sampleNanos;
        int sampleIdx;

        Stats(String name, int capacity) {
            this.name = name;
            this.sampleNanos = new long[capacity];
        }

        void record(long nanos, boolean passed, boolean isIae) {
            total++;
            if (passed) ok++;
            else if (isIae) expectedIae++;
            else unexpected++;
            totalNanos += nanos;
            if (nanos > maxNanos) maxNanos = nanos;
            if (sampleIdx < sampleNanos.length) sampleNanos[sampleIdx++] = nanos;
        }

        void print() {
            long[] s = Arrays.copyOf(sampleNanos, sampleIdx);
            Arrays.sort(s);
            long p50 = s.length > 0 ? s[s.length / 2] : 0;
            long p99 = s.length > 0 ? s[(int) ((s.length - 1) * 0.99)] : 0;
            System.out.printf(
                "TARGET %-18s iters=%d ok=%d iae=%d unexpected=%d total=%.1fms p50=%.3fms p99=%.3fms max=%.3fms%n",
                name, total, ok, expectedIae, unexpected,
                totalNanos / 1e6, p50 / 1e6, p99 / 1e6, maxNanos / 1e6
            );
        }
    }

    public static void main(String[] args) {
        Random rng = new Random(SEED);
        System.out.println("=== JavaParserFuzzer seed=" + SEED + " iters_per_target=" + ITERS_PER_TARGET + " ===");

        runMiniJsonAdversarialProbes();
        fuzzMiniJson(rng);
        fuzzStreamEventCodec(rng);
        fuzzDrawerCodec(rng);
        fuzzLiveStatusCodec(rng);
        runComplexityProbes();

        System.out.println("=== FINDINGS (" + FINDINGS.size() + ") ===");
        for (String f : FINDINGS) {
            System.out.println("FINDING: " + f);
        }
        System.out.println("=== UNEXPECTED_CRASHES=" + unexpectedCrashes + " ===");
        if (unexpectedCrashes > 0) {
            System.exit(2);
        }
    }

    private static void recordUnexpected(String target, String input, Throwable t) {
        unexpectedCrashes++;
        String preview = input.length() > 160 ? input.substring(0, 160) + "...(len=" + input.length() + ")" : input;
        String msg = target + " threw " + t.getClass().getName() + ": " + t.getMessage() + " | input=" + escapeVis(preview);
        if (FINDINGS.size() < 40) FINDINGS.add(msg);
    }

    private static String escapeVis(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c >= 0x7f) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.toString();
    }

    private static void runMiniJsonAdversarialProbes() {
        // 1. Deep nesting > MAX_DEPTH (128) must throw IllegalArgumentException, NEVER StackOverflowError
        for (int depth : new int[] { 128, 129, 256, 2000, 10_000 }) {
            String arr = "[".repeat(depth) + "]".repeat(depth);
            try {
                MiniJson.parse(arr);
                if (depth > 128) FINDINGS.add("MiniJson accepted nesting depth=" + depth + " exceeding MAX_DEPTH=128");
            } catch (IllegalArgumentException expected) {
                // OK
            } catch (Throwable t) {
                recordUnexpected("MiniJson(deep-array-" + depth + ")", arr, t);
            }
            String obj = "{\"a\":".repeat(depth) + "1" + "}".repeat(depth);
            try {
                MiniJson.parse(obj);
                if (depth > 128) FINDINGS.add("MiniJson accepted object depth=" + depth + " exceeding MAX_DEPTH=128");
            } catch (IllegalArgumentException expected) {
                // OK
            } catch (Throwable t) {
                recordUnexpected("MiniJson(deep-obj-" + depth + ")", obj, t);
            }
        }

        // 2. RFC 8259 hex-escape validation: Character.digit accepts non-ASCII Unicode digits!
        String[] badUnicodeHex = {
            "\"\\u\uFF10\uFF10\uFF14\uFF11\"", // fullwidth digits ００４１
            "\"\\u\u0660\u0660\u0664\u0661\"", // Arabic-Indic digits ٠٠٤١
            "\"\\u\uFF21\uFF22\uFF23\uFF24\"", // fullwidth hex ＡＢＣＤ
            "\"\\u\u0966\u0966\u096A\u0967\""  // Devanagari digits
        };
        for (String sample : badUnicodeHex) {
            try {
                Object parsed = MiniJson.parse(sample);
                FINDINGS.add("MiniJson RFC8259 non-ASCII \\uXXXX accepted: input=" + escapeVis(sample)
                    + " -> parsed=" + escapeVis(String.valueOf(parsed)));
            } catch (IllegalArgumentException expected) {
                // strict RFC 8259 would reject
            } catch (Throwable t) {
                recordUnexpected("MiniJson(unicode-hex)", sample, t);
            }
        }

        // 3. Number edge cases & exactLong/exactInt/numTimestampMs
        String[] numCases = {
            "0", "-0", "9223372036854775807", "-9223372036854775808",
            "9223372036854775808", "-9223372036854775809",
            "9007199254740991.0", "9007199254740992.0", "-9007199254740992.0",
            "1e308", "1e309", "-1e309", "1e-400", "1e99999999",
            "01", "-01", ".5", "1.", "1e", "1e+", "1e-", "-", "--1", "+1",
            "1." + "0".repeat(100_000)
        };
        for (String nc : numCases) {
            try {
                Object v = MiniJson.parse(nc);
                Map<String, Object> m = Map.of("v", v);
                MiniJson.exactLong(m, "v");
                MiniJson.exactInt(m, "v");
                MiniJson.numTimestampMs(m, "v", -1L);
                String out = JsonWriter.stringify(v);
                MiniJson.parse(out);
            } catch (IllegalArgumentException expected) {
                // OK for invalid JSON numbers
            } catch (Throwable t) {
                recordUnexpected("MiniJson(num-edge)", nc, t);
            }
        }

        // 4. Null / empty / budget boundary cases
        try {
            MiniJson.parse(null);
            FINDINGS.add("MiniJson.parse(null) did not throw");
        } catch (IllegalArgumentException expected) {
        } catch (Throwable t) {
            recordUnexpected("MiniJson(null)", "<null>", t);
        }

        // 5. StreamEventCodec / DrawerCodec / LiveStatusCodec null & non-object root probes
        try {
            StreamEventCodec.decodeStreamEventObj(null);
            LiveStatusCodec.decodeSnapshotObj(null);
            LiveStatusCodec.decodeTaskItems(null);
            LiveStatusCodec.decodePerms(null, null);
            LiveStatusCodec.decodeSinglePerm(null, null);
        } catch (Throwable t) {
            recordUnexpected("Codec(null-arg)", "<null>", t);
        }

        // 6. JsonWriter.stringifyBounded truncation on surrogate pairs (test both even & odd caps)
        String emojis = "\uD83D\uDE80".repeat(30);
        for (int cap : new int[] { 19, 20, 21 }) {
            String bounded = JsonWriter.stringifyBounded(Map.of("k", emojis), cap);
            for (int i = 0; i < bounded.length(); i++) {
                char c = bounded.charAt(i);
                if (Character.isHighSurrogate(c) && (i + 1 >= bounded.length() || !Character.isLowSurrogate(bounded.charAt(i + 1)))) {
                    FINDINGS.add("JsonWriter.stringifyBounded(cap=" + cap + ") splits UTF-16 surrogate pair leaving lone high surrogate at index " + i);
                    break;
                }
            }
        }

        // 7. DrawerCodec.parseAgentSteps with non-empty input & JsonWriter.stringify depth/size
        try {
            String deepInp = "{\"items\":[{\"role\":\"tool_use\",\"id\":\"1\",\"name\":\"Bash\",\"input\":"
                + "{\"a\":".repeat(120) + "1" + "}".repeat(120) + "}]}";
            DrawerCodec.parseAgentSteps(deepInp);
        } catch (Throwable t) {
            recordUnexpected("DrawerCodec.parseAgentSteps(deep)", "depth=120", t);
        }
    }

    private static void fuzzMiniJson(Random rng) {
        Stats st = new Stats("MiniJson", ITERS_PER_TARGET);
        for (int i = 0; i < ITERS_PER_TARGET; i++) {
            String s = switch (i % 5) {
                case 0 -> genRandomJsonChars(rng, rng.nextInt(200));
                case 1 -> mutateTruncateOrCorrupt(rng, genValidJson(rng, 0));
                case 2 -> genValidJson(rng, 0);
                case 3 -> genUnicodeStringJson(rng);
                default -> genNestedOrNumericJson(rng);
            };
            long t0 = System.nanoTime();
            try {
                Object parsed = MiniJson.parse(s, 65536, 4096, 32768);
                // Also verify JsonWriter round-trip doesn't throw on valid parsed values
                String re = JsonWriter.stringifyBounded(parsed, 1024);
                if (re == null) throw new AssertionError("null from stringifyBounded");
                if (i % 5 == 2) {
                    String full = JsonWriter.stringify(parsed);
                    MiniJson.parse(full, 131072, 8192, 65536);
                }
                st.record(System.nanoTime() - t0, true, false);
            } catch (IllegalArgumentException e) {
                st.record(System.nanoTime() - t0, false, true);
            } catch (Throwable t) {
                st.record(System.nanoTime() - t0, false, false);
                recordUnexpected("MiniJson", s, t);
            }
        }
        st.print();
    }

    private static void fuzzStreamEventCodec(Random rng) {
        Stats st = new Stats("StreamEventCodec", ITERS_PER_TARGET);
        for (int i = 0; i < ITERS_PER_TARGET; i++) {
            String s = switch (i % 4) {
                case 0 -> genStreamEventJson(rng);
                case 1 -> mutateTruncateOrCorrupt(rng, genStreamEventJson(rng));
                case 2 -> genValidJson(rng, 0);
                default -> genRandomJsonChars(rng, rng.nextInt(180));
            };
            long t0 = System.nanoTime();
            try {
                StreamEventCodec.decodeStreamEvent(s);
                if ((i & 3) == 0) {
                    BlockCodec.decodeSessionPage(s);
                }
                st.record(System.nanoTime() - t0, true, false);
            } catch (IllegalArgumentException e) {
                st.record(System.nanoTime() - t0, false, true);
            } catch (Throwable t) {
                st.record(System.nanoTime() - t0, false, false);
                recordUnexpected("StreamEventCodec", s, t);
            }
        }
        st.print();
    }

    private static void fuzzDrawerCodec(Random rng) {
        Stats st = new Stats("DrawerCodec", ITERS_PER_TARGET);
        for (int i = 0; i < ITERS_PER_TARGET; i++) {
            String s = switch (i % 4) {
                case 0 -> genDrawerJson(rng, i % 5);
                case 1 -> mutateTruncateOrCorrupt(rng, genDrawerJson(rng, i % 5));
                case 2 -> genValidJson(rng, 0);
                default -> genRandomJsonChars(rng, rng.nextInt(180));
            };
            long t0 = System.nanoTime();
            try {
                switch (i % 5) {
                    case 0 -> DrawerCodec.parseSearchResults(s);
                    case 1 -> DrawerCodec.parseTrashPage(s);
                    case 2 -> DrawerCodec.parseBookmarks(s);
                    case 3 -> DrawerCodec.parseAgentsLedger(s);
                    default -> DrawerCodec.parseAgentSteps(s);
                }
                st.record(System.nanoTime() - t0, true, false);
            } catch (IllegalArgumentException e) {
                st.record(System.nanoTime() - t0, false, true);
            } catch (Throwable t) {
                st.record(System.nanoTime() - t0, false, false);
                recordUnexpected("DrawerCodec(" + (i % 5) + ")", s, t);
            }
        }
        st.print();
    }

    private static void fuzzLiveStatusCodec(Random rng) {
        Stats st = new Stats("LiveStatusCodec", ITERS_PER_TARGET);
        for (int i = 0; i < ITERS_PER_TARGET; i++) {
            String s = switch (i % 4) {
                case 0 -> genLiveStatusJson(rng);
                case 1 -> mutateTruncateOrCorrupt(rng, genLiveStatusJson(rng));
                case 2 -> genValidJson(rng, 0);
                default -> genRandomJsonChars(rng, rng.nextInt(180));
            };
            long t0 = System.nanoTime();
            try {
                Object parsed = MiniJson.parse(s, 65536, 4096, 32768);
                Map<String, Object> m = MiniJson.asObj(parsed);
                LiveStatusCodec.decodeSnapshotObj(m);
                LiveStatusCodec.decodeTaskItems(MiniJson.asArr(m.get("tasks")));
                LiveStatusCodec.decodePerms(MiniJson.str(m, "runId", null), MiniJson.asArr(m.get("perms")));
                LiveStatusCodec.decodeSinglePerm("r1", m);
                st.record(System.nanoTime() - t0, true, false);
            } catch (IllegalArgumentException e) {
                st.record(System.nanoTime() - t0, false, true);
            } catch (Throwable t) {
                st.record(System.nanoTime() - t0, false, false);
                recordUnexpected("LiveStatusCodec", s, t);
            }
        }
        st.print();
    }

    private static void runComplexityProbes() {
        // Check DrawerCodec.parseAgentsLedger O(agents * msgs) scaling within MiniJson budget
        for (int n : new int[] { 500, 2000, 5000 }) {
            StringBuilder sb = new StringBuilder(n * 80);
            sb.append("{\"records\":[");
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                sb.append("{\"k\":\"spawn\",\"id\":\"a").append(i).append("\",\"at\":").append(i).append('}');
                sb.append(",{\"k\":\"msg\",\"mid\":\"m").append(i).append("\",\"from\":\"a").append(i)
                  .append("\",\"to\":\"a0\",\"at\":").append(i).append('}');
            }
            sb.append("]}");
            String payload = sb.toString();
            long t0 = System.nanoTime();
            DrawerCodec.parseAgentsLedger(payload);
            double ms = (System.nanoTime() - t0) / 1e6;
            System.out.printf("PROBE DrawerCodec.parseAgentsLedger n=%d+n_msgs=%d bytes=%d time=%.2fms%n",
                n, n, payload.length(), ms);
            if (n == 5000 && ms > 200.0) {
                FINDINGS.add(String.format(
                    "DrawerCodec.parseAgentsLedger quadratic O(A*M) loop: %d agents x %d msgs (%d KB) took %.1fms",
                    n, n, payload.length() / 1024, ms));
            }
        }
    }

    private static String genRandomJsonChars(Random rng, int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(RAW_JSON_ALPHABET[rng.nextInt(RAW_JSON_ALPHABET.length)]);
        }
        return sb.toString();
    }

    private static String genUnicodeStringJson(Random rng) {
        StringBuilder sb = new StringBuilder("\"");
        int n = rng.nextInt(40);
        for (int i = 0; i < n; i++) {
            int kind = rng.nextInt(8);
            switch (kind) {
                case 0 -> sb.append("\\u").append(String.format("%04x", rng.nextInt(0x10000)));
                case 1 -> sb.append("\\").append("nrtbf\"\\/x0u".charAt(rng.nextInt(11)));
                case 2 -> sb.append((char) (0xD800 + rng.nextInt(0x800))); // surrogates
                case 3 -> sb.append((char) rng.nextInt(0x30));             // control chars
                case 4 -> sb.append('\uFF10');
                case 5 -> sb.append("🔥");
                default -> sb.append((char) (0x20 + rng.nextInt(95)));
            }
        }
        if (rng.nextInt(5) != 0) sb.append('"');
        return sb.toString();
    }

    private static String genNestedOrNumericJson(Random rng) {
        if (rng.nextBoolean()) {
            int d = rng.nextInt(160);
            StringBuilder sb = new StringBuilder();
            boolean obj = rng.nextBoolean();
            for (int i = 0; i < d; i++) sb.append(obj ? "{\"k\":" : "[");
            sb.append(genValidPrimitive(rng));
            int close = rng.nextBoolean() ? d : Math.max(0, d - rng.nextInt(4));
            for (int i = 0; i < close; i++) sb.append(obj ? "}" : "]");
            return sb.toString();
        }
        StringBuilder sb = new StringBuilder();
        if (rng.nextBoolean()) sb.append('-');
        int digits = 1 + rng.nextInt(25);
        for (int i = 0; i < digits; i++) sb.append((char) ('0' + rng.nextInt(10)));
        if (rng.nextBoolean()) {
            sb.append('.');
            int fd = rng.nextInt(10);
            for (int i = 0; i < fd; i++) sb.append((char) ('0' + rng.nextInt(10)));
        }
        if (rng.nextInt(3) == 0) {
            sb.append(rng.nextBoolean() ? 'e' : 'E');
            int s = rng.nextInt(3);
            if (s == 1) sb.append('+');
            else if (s == 2) sb.append('-');
            int ed = rng.nextInt(6);
            for (int i = 0; i < ed; i++) sb.append((char) ('0' + rng.nextInt(10)));
        }
        return sb.toString();
    }

    private static String genValidJson(Random rng, int depth) {
        if (depth >= 4) return genValidPrimitive(rng);
        int kind = rng.nextInt(6);
        if (kind == 0) {
            int n = rng.nextInt(5);
            StringBuilder sb = new StringBuilder("{");
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                sb.append(JsonWriter.quote(JSON_KEYS[rng.nextInt(JSON_KEYS.length)]));
                sb.append(':').append(genValidJson(rng, depth + 1));
            }
            sb.append('}');
            return sb.toString();
        } else if (kind == 1) {
            int n = rng.nextInt(5);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                sb.append(genValidJson(rng, depth + 1));
            }
            sb.append(']');
            return sb.toString();
        }
        return genValidPrimitive(rng);
    }

    private static String genValidPrimitive(Random rng) {
        return switch (rng.nextInt(8)) {
            case 0 -> "null";
            case 1 -> "true";
            case 2 -> "false";
            case 3 -> String.valueOf(rng.nextLong());
            case 4 -> switch (rng.nextInt(6)) {
                case 0 -> "0";
                case 1 -> "-1";
                case 2 -> "2147483648";
                case 3 -> "9007199254740992.0";
                case 4 -> "1e309";
                default -> String.valueOf(rng.nextDouble() * 1e9);
            };
            case 5 -> JsonWriter.quote(INTERESTING_STRINGS[rng.nextInt(INTERESTING_STRINGS.length)]);
            case 6 -> JsonWriter.quote(EVENT_TYPES[rng.nextInt(EVENT_TYPES.length)]);
            default -> JsonWriter.quote(BLOCK_TYPES[rng.nextInt(BLOCK_TYPES.length)]);
        };
    }

    private static String genStreamEventJson(Random rng) {
        Map<String, Object> m = new LinkedHashMap<>();
        String type = EVENT_TYPES[rng.nextInt(EVENT_TYPES.length)];
        m.put("type", rng.nextInt(10) == 0 ? rng.nextInt(5) : type);
        int extra = 1 + rng.nextInt(8);
        for (int i = 0; i < extra; i++) {
            String k = JSON_KEYS[rng.nextInt(JSON_KEYS.length)];
            m.put(k, genRandomJavaVal(rng, 0));
        }
        if ("patch_blocks".equals(type) || "reset_msg".equals(type)) {
            if (rng.nextBoolean()) m.put("msgId", "m" + rng.nextInt(5));
            if (rng.nextBoolean()) {
                List<Object> bl = new ArrayList<>();
                int nb = rng.nextInt(4);
                for (int j = 0; j < nb; j++) {
                    if (rng.nextInt(6) == 0) {
                        bl.add(genRandomJavaVal(rng, 2));
                    } else {
                        Map<String, Object> bm = new LinkedHashMap<>();
                        bm.put("type", BLOCK_TYPES[rng.nextInt(BLOCK_TYPES.length)]);
                        bm.put("blockId", "b" + j);
                        bm.put("msgId", rng.nextInt(4) == 0 ? "other" : m.getOrDefault("msgId", "m0"));
                        for (int k = 0; k < 3; k++) {
                            bm.put(JSON_KEYS[rng.nextInt(JSON_KEYS.length)], genRandomJavaVal(rng, 1));
                        }
                        bl.add(bm);
                    }
                }
                m.put("blocks", bl);
            }
        }
        if ("update_block".equals(type) && rng.nextBoolean()) {
            m.put("blockId", "b1");
            m.put("patch", genRandomJavaVal(rng, 1));
        }
        return JsonWriter.stringify(m);
    }

    private static String genDrawerJson(Random rng, int methodIdx) {
        Map<String, Object> root = new LinkedHashMap<>();
        String arrKey = switch (methodIdx) {
            case 0 -> "results";
            case 1, 2, 4 -> "items";
            default -> "records";
        };
        List<Object> items = new ArrayList<>();
        int n = rng.nextInt(6);
        for (int i = 0; i < n; i++) {
            if (rng.nextInt(6) == 0) {
                items.add(genRandomJavaVal(rng, 2));
                continue;
            }
            Map<String, Object> it = new LinkedHashMap<>();
            if (methodIdx == 3) {
                String[] ks = { "spawn", "done", "resume", "msg", "msg_ok", "summary", "" };
                it.put("k", ks[rng.nextInt(ks.length)]);
            } else if (methodIdx == 4) {
                String[] rs = { "tool_use", "tool_result", "assistant", "other", "" };
                it.put("role", rs[rng.nextInt(rs.length)]);
            }
            if (rng.nextBoolean()) it.put("id", "id" + rng.nextInt(3));
            for (int j = 0; j < 5; j++) {
                it.put(JSON_KEYS[rng.nextInt(JSON_KEYS.length)], genRandomJavaVal(rng, 1));
            }
            items.add(it);
        }
        root.put(arrKey, items);
        root.put("q", INTERESTING_STRINGS[rng.nextInt(INTERESTING_STRINGS.length)]);
        root.put("total", genRandomJavaVal(rng, 2));
        root.put("keepDays", genRandomJavaVal(rng, 2));
        return JsonWriter.stringify(root);
    }

    private static String genLiveStatusJson(Random rng) {
        Map<String, Object> m = new LinkedHashMap<>();
        String[] topKeys = { "runs", "queue", "interrupted", "acpBg", "tasks", "perms", "guard", "tool", "input", "suggestions", "id" };
        for (String tk : topKeys) {
            if (rng.nextBoolean()) m.put(tk, genRandomJavaVal(rng, 0));
        }
        if (rng.nextBoolean()) m.put("id", "p" + rng.nextInt(4));
        if (rng.nextBoolean()) m.put("tool", INTERESTING_STRINGS[rng.nextInt(INTERESTING_STRINGS.length)]);
        return JsonWriter.stringify(m);
    }

    private static Object genRandomJavaVal(Random rng, int depth) {
        if (depth >= 3) {
            return switch (rng.nextInt(7)) {
                case 0 -> null;
                case 1 -> rng.nextBoolean();
                case 2 -> rng.nextLong();
                case 3 -> rng.nextInt(200) - 100;
                case 4 -> rng.nextDouble() * 1e12;
                case 5 -> Double.POSITIVE_INFINITY;
                default -> INTERESTING_STRINGS[rng.nextInt(INTERESTING_STRINGS.length)];
            };
        }
        int kind = rng.nextInt(8);
        if (kind == 0) {
            Map<String, Object> m = new LinkedHashMap<>();
            int n = rng.nextInt(4);
            for (int i = 0; i < n; i++) {
                m.put(JSON_KEYS[rng.nextInt(JSON_KEYS.length)], genRandomJavaVal(rng, depth + 1));
            }
            return m;
        }
        if (kind == 1) {
            List<Object> l = new ArrayList<>();
            int n = rng.nextInt(4);
            for (int i = 0; i < n; i++) l.add(genRandomJavaVal(rng, depth + 1));
            return l;
        }
        return genRandomJavaVal(rng, 3);
    }

    private static String mutateTruncateOrCorrupt(Random rng, String s) {
        if (s.isEmpty()) return s;
        int op = rng.nextInt(4);
        if (op == 0) {
            return s.substring(0, rng.nextInt(s.length())); // truncate
        } else if (op == 1) {
            int pos = rng.nextInt(s.length());
            return s.substring(0, pos) + RAW_JSON_ALPHABET[rng.nextInt(RAW_JSON_ALPHABET.length)] + s.substring(pos);
        } else if (op == 2) {
            return s + " trailing";
        } else {
            int pos = rng.nextInt(s.length());
            return s.substring(0, pos) + s.substring(Math.min(s.length(), pos + 1 + rng.nextInt(5)));
        }
    }
}
