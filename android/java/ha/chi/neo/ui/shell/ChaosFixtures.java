package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.CodeToken;
import ha.chi.neo.ui.model.DividerBlock;
import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.TableBlock;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.UiBlock;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 正式包内置的本地手动压测确定性数据与毒丸工厂（严格按 Seed 可 100% 复现，零真实接口调用）。
 */
final class ChaosFixtures {
    static final String TG_50_ID = "chaos-tg-50";
    static final String TG_200_ID = "chaos-tg-200";

    private ChaosFixtures() {}

    /** 构建高密度混合长会话（含行内代码胶囊、链接、真实语法高亮 CodeToken、6 列表格与 50/200 步工具组）。 */
    static List<UiBlock> buildDenseConversation(int turns, long seed) {
        Random rnd = new Random(seed);
        List<UiBlock> list = new ArrayList<>(turns * 10 + 16);
        for (int t = 0; t < turns; t++) {
            String um = "cm-u-" + t;
            String am = "cm-a-" + t;
            list.add(new ParagraphBlock("cu-" + t, um, "user", "body", 0, 0, "", false,
                "第 " + (t + 1) + " 轮压测提问 (seed=" + seed + ")：请验证 144Hz 滚动、虚拟化工具组展开与高频流式吐字是否零掉帧。",
                List.of()));
            list.add(new MsgFooterBlock("cuf-" + t, um, "user", "", "copy-u-" + t, false));
            list.add(new MsgHeaderBlock("cah-" + t, am, "assistant", "Antigravity", (12 + rnd.nextInt(40)) + ".4s", false));

            if (t == turns - 1) {
                list.add(buildHugeToolGroup(TG_50_ID, am, 50, rnd));
                list.add(buildHugeToolGroup(TG_200_ID, am, 200, rnd));
            } else if (t % 3 == 0) {
                list.add(buildHugeToolGroup("ctg-" + t, am, 18, rnd));
            }

            list.add(new ParagraphBlock("ch-" + t, am, "assistant", "heading", 2, 0, "", false,
                "性能剖析 #" + (t + 1) + "：视口虚拟化与 GPU 零卡顿核验", List.of()));
            list.add(buildDensePillParagraph("cp-" + t, am, t));
            list.add(new ParagraphBlock("cq-" + t, am, "assistant", "quote", 0, 0, "", false,
                "指标基线：144Hz 预算 6.94ms，120Hz 预算 8.33ms，严禁主线程同步创建数百隐藏 View 或编译正则表达式。",
                List.of()));

            if (t % 2 == 0) {
                list.add(buildTokenizedCode("cc-" + t, am, "java", 36, t));
            }
            if (t % 3 == 1) {
                list.add(buildDenseTable("ct-" + t, am, 10, 6));
            }
            list.add(new DividerBlock("cd-" + t, am, "assistant"));
            list.add(new MsgFooterBlock("caf-" + t, am, "assistant", "", "copy-a-" + t, false));
        }
        return list;
    }

    /** 专攻行内代码胶囊 + 链接 + 衬线中文（CC Song）的 20 连续段落压测集。 */
    static List<UiBlock> buildDensePillsConversation() {
        List<UiBlock> list = new ArrayList<>(24);
        for (int i = 0; i < 20; i++) {
            list.add(buildDensePillParagraph("pill-p-" + i, "pm-" + (i / 4), i));
        }
        return list;
    }

    static ParagraphBlock buildDensePillParagraph(String bid, String mid, int idx) {
        String s = "第 " + (idx + 1) + " 项核验：修改 ToolStepRowBinder.java、ChatAdapter.java、CodeBlockView.java 与 TableBlockView.java，"
            + "消除 BREAK_STRATEGY_HIGH_QUALITY 与 MiniJson.parse 异常开销，并同步核对 /sdcard/hachineo/parity/perf-report.json "
            + "与文档 https://example.com/bench/" + idx + " 的 144Hz 实测帧率表现。";
        List<InlineSpan> spans = new ArrayList<>(8);
        addSpan(spans, s, "ToolStepRowBinder.java", "code", "");
        addSpan(spans, s, "ChatAdapter.java", "code", "");
        addSpan(spans, s, "CodeBlockView.java", "code", "");
        addSpan(spans, s, "TableBlockView.java", "code", "");
        addSpan(spans, s, "BREAK_STRATEGY_HIGH_QUALITY", "code", "");
        addSpan(spans, s, "MiniJson.parse", "code", "");
        addSpan(spans, s, "/sdcard/hachineo/parity/perf-report.json", "code", "");
        addSpan(spans, s, "https://example.com/bench/" + idx, "link", "https://example.com/bench/" + idx);
        addSpan(spans, s, "144Hz", "bold", "");
        return new ParagraphBlock(bid, mid, "assistant", idx % 2 == 0 ? "list" : "body",
            0, 0, idx % 2 == 0 ? "•" : "", false, s, spans);
    }

    private static void addSpan(List<InlineSpan> out, String text, String needle, String kind, String arg) {
        int s = text.indexOf(needle);
        if (s >= 0) out.add(new InlineSpan(s, s + needle.length(), kind, arg));
    }

    static ToolGroupBlock buildHugeToolGroup(String blockId, String msgId, int stepCount, Random rnd) {
        List<ToolEntry> entries = new ArrayList<>(stepCount);
        for (int i = 0; i < stepCount; i++) {
            int k = i % 5;
            if (k == 0) {
                String truncJson = "{\"Path\":\"/ws/android/java/ha/chi/neo/ui/widgets/ToolStepViewHelper.java\","
                    + "\"Replacement\":\"truncated chaos preview seed=" + rnd.nextInt(99999) + " without closing quote...";
                entries.add(new ToolEntry(blockId + "-e" + i, "tool", "edit_file",
                    "修改 ToolStepViewHelper.java", truncJson, "ok", "done"));
            } else if (k == 1 || k == 2) {
                entries.add(new ToolEntry(blockId + "-e" + i, "tool", "read_file",
                    "读取 NativeChatView.java:" + (i * 10) + "-" + (i * 10 + 40),
                    "{\"Path\":\"/ws/android/java/ha/chi/neo/ui/shell/NativeChatView.java\"}",
                    "Showing lines...", "done"));
            } else if (k == 3) {
                entries.add(new ToolEntry(blockId + "-e" + i, "tool", "run_command",
                    "运行门禁与帧率探测 #" + i, "{\"CommandLine\":\"sh scripts/java-tests.sh\"}",
                    "Command exited with code 0.\nALL PASS", "done"));
            } else {
                entries.add(new ToolEntry(blockId + "-e" + i, "thinking", "thinking",
                    "思考过程 " + (120 + (i % 7) * 80) + " 字", "",
                    "核对 144Hz 视口虚拟化与零异常解析路径，步号 #" + i, "done"));
            }
        }
        return new ToolGroupBlock(blockId, msgId, "assistant",
            stepCount + " 个步骤", "读取 · 修改 · 运行命令", "done", false, entries);
    }

    /** 生成带真实语法高亮 CodeToken 的代码块（支持 36 行常规块与 12,000 行巨型 Diff 块）。 */
    static CodeBlock buildTokenizedCode(String bid, String mid, String lang, int lines, int seed) {
        StringBuilder sb = new StringBuilder(lines * 64);
        List<CodeToken> toks = new ArrayList<>(Math.min(lines * 2, 1600));
        boolean isDiff = "diff".equals(lang);
        for (int i = 0; i < lines; i++) {
            int lineStart = sb.length();
            if (isDiff) {
                String pfx = (i % 3 == 0) ? "+ " : ((i % 3 == 1) ? "- " : "  ");
                sb.append(pfx).append("final int metric_").append(i).append(" = ").append(i * 13 + seed)
                  .append("; // diff line ").append(i).append('\n');
                if (toks.size() < 1500) {
                    toks.add(new CodeToken(lineStart, lineStart + 2, (i % 3 == 0) ? "str" : "kw"));
                }
            } else {
                sb.append("    public static final int V_").append(i).append(" = ").append(i * 17 + seed)
                  .append("; // 144Hz check\n");
                if (toks.size() < 1200) {
                    toks.add(new CodeToken(lineStart + 4, lineStart + 10, "kw"));
                    int eq = sb.indexOf("= ", lineStart);
                    if (eq > 0) toks.add(new CodeToken(eq + 2, eq + 4, "num"));
                }
            }
        }
        return new CodeBlock(bid, mid, "assistant", lang, sb.toString(), toks, true, lines, false);
    }

    static TableBlock buildDenseTable(String bid, String mid, int rows, int cols) {
        List<String> headers = new ArrayList<>(cols);
        List<String> aligns = new ArrayList<>(cols);
        for (int c = 0; c < cols; c++) {
            headers.add("指标列 #" + (c + 1));
            aligns.add(c == 0 ? "left" : (c % 2 == 0 ? "right" : "center"));
        }
        List<List<String>> body = new ArrayList<>(rows);
        for (int r = 0; r < rows; r++) {
            List<String> row = new ArrayList<>(cols);
            for (int c = 0; c < cols; c++) {
                row.add(c == 0 ? ("压测场景 #" + (r + 1)) : (String.format(java.util.Locale.ROOT, "%.2fms", 2.1 + ((r + c) % 6) * 0.7)));
            }
            body.add(row);
        }
        return new TableBlock(bid, mid, "assistant", headers, body, aligns);
    }

    /** L2-P2：生成 50,000 行含 ANSI TrueColor、进度条覆写与宽字符 Emoji 的终端输出块。 */
    static String buildAnsiWaterfall(int lineCount) {
        StringBuilder sb = new StringBuilder(Math.min(lineCount * 48, 2_400_000));
        for (int i = 0; i < lineCount; i++) {
            sb.append("\u001B[38;2;64;180;255m[编译 ").append(i).append("]\u001B[0m ");
            if (i % 10 == 0) {
                sb.append("\r\u001B[K进度 ").append((i * 100) / Math.max(1, lineCount)).append("% 🚀 中日韩宽字 ✅ ");
            }
            sb.append("/data/user/0/ha.chi.nat/files/tmp/hell-sandbox/mod_").append(i % 64).append(".java\n");
        }
        return sb.toString();
    }

    /** L7-A：UTF-8 劈裂字节毒丸验证（将 4 字节 Emoji + 3 字节汉字按 1~2 字节随机劈碎流式解码，严查 0 处 \uFFFD）。 */
    static int runByteSplitUtf8Torture(long seed) {
        Random rnd = new Random(seed ^ 0x7777L);
        StringBuilder src = new StringBuilder(16384);
        for (int i = 0; i < 400; i++) {
            src.append("{\"t\":\"第").append(i).append("帧🚀🔥🧪中文汉字👨‍👩‍👧‍👦\",\"k\":\"\\u001b[38;2;255;0;128m\"}\n");
        }
        byte[] bytes = src.toString().getBytes(StandardCharsets.UTF_8);
        CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
        ByteBuffer carry = ByteBuffer.allocate(16);
        CharBuffer out = CharBuffer.allocate(64);
        StringBuilder decoded = new StringBuilder(src.length());
        int pos = 0;
        while (pos < bytes.length) {
            int chunk = Math.min(bytes.length - pos, 1 + rnd.nextInt(3));
            carry.put(bytes, pos, chunk);
            pos += chunk;
            carry.flip();
            out.clear();
            CoderResult cr = dec.decode(carry, out, pos >= bytes.length);
            out.flip();
            decoded.append(out);
            carry.compact();
            if (cr.isError()) return 999;
        }
        carry.flip();
        out.clear();
        dec.decode(carry, out, true);
        dec.flush(out);
        out.flip();
        decoded.append(out);

        int corrupt = 0;
        for (int i = 0; i < decoded.length(); i++) {
            if (decoded.charAt(i) == '\uFFFD') corrupt++;
        }
        if (!decoded.toString().equals(src.toString())) corrupt++;
        return corrupt;
    }

    /** L7-B：构造 400 层嵌套引号/列表 + 单行 300,000 字符无空格代码 + ZWJ/50 层 Zalgo/RTL/NUL 排版核弹块。 */
    static List<UiBlock> buildL7PoisonBlocks() {
        List<UiBlock> out = new ArrayList<>(8);
        StringBuilder nest = new StringBuilder(1200);
        for (int i = 0; i < 400; i++) nest.append("> ");
        nest.append("400层嵌套引用与未闭合围栏 ```java public class Poison {");
        out.add(new ParagraphBlock("l7-nest", "m-l7", "assistant", "quote", 0, 8, "", false, nest.toString(), List.of()));

        StringBuilder zalgo = new StringBuilder(4096);
        zalgo.append("RTL\u202E翻转毒丸\u202C + NUL\u0000安全截断 + ZWJ👨‍👩‍👧‍👦 + Zalgo:");
        for (int c = 0; c < 40; c++) {
            zalgo.append('A');
            for (int d = 0; d < 50; d++) zalgo.append((char) (0x0300 + (d % 48)));
        }
        out.add(new ParagraphBlock("l7-zalgo", "m-l7", "assistant", "body", 0, 0, "", false, zalgo.toString(),
            List.of(new InlineSpan(0, 12, "code", ""))));

        // 单行 300,000 字符无空格压缩代码（直接考验 CodeBlockView / TextView 极限单行测量不 ANR）
        int len = 300_000;
        char[] huge = new char[len];
        String pat = "const_x0123456789abcdef_minify(";
        for (int i = 0; i < len; i++) huge[i] = pat.charAt(i % pat.length());
        String hugeSingleLine = new String(huge);
        out.add(new CodeBlock("l7-300k", "m-l7", "assistant", "js", hugeSingleLine, List.of(), false, 1, false));
        return out;
    }

    /** L8：构造 2MB 混合代码与 Emoji 的输入框核弹文本。 */
    static String buildTwoMbPastePayload() {
        int target = 2 * 1024 * 1024;
        String chunk = "function nuke(x){return '🔥中文测试_' + x;} // 2MB composer stress\n";
        StringBuilder sb = new StringBuilder(target + 128);
        while (sb.length() < target) sb.append(chunk);
        return sb.toString();
    }

    static List<SessionSummary> buildDrawerSessions(int count) {
        List<SessionSummary> out = new ArrayList<>(count);
        long now = System.currentTimeMillis();
        for (int i = 0; i < count; i++) {
            long ageMs = i < 10 ? (i * 60_000L) : (i < 35 ? (90_000_000L + i * 60_000L) : (350_000_000L + i * 60_000L));
            out.add(new SessionSummary("cs-" + i, "混沌压测会话 #" + (i + 1) + " · 144Hz 全链路验证",
                now - ageMs, 0L, i < 3, 15 + i, ""));
        }
        return out;
    }
}
