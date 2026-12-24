package ha.chi.neo.ui.model;

import java.util.Map;

/**
 * 纯 JVM 回归测试：覆盖 ToolEntry 单遍无异常 JSON 扫描在完整 JSON、键优先级、转义字符、
 * 嵌套干扰键、流式截断 JSON、数值边界与非法文本下的路径与起始行号提取。
 */
public final class ToolEntryInputExtractionTest {
    private static int checks;

    public static void main(String[] args) {
        testCompleteJsonAllPathAndLineKeys();
        testKeyPriorityAndEmptyFallthrough();
        testEscapesUnicodeAndWhitespaceTrim();
        testStartLineNumericEdgeCases();
        testNestedAndStringDecoysIgnored();
        testStreamingTruncatedJsonBoundaries();
        testDuplicateKeyOverwriteAndNullReset();
        testMalformedAndNonJsonInputs();
        testParityWithMiniJsonOnValidPayloads();
        System.out.println("PASS ToolEntryInputExtractionTest (" + checks + " assertions)");
    }

    private static ToolEntry entry(String inputPreview) {
        return new ToolEntry("t1", "tool", "view_file", "", inputPreview, "", "done");
    }

    private static void testCompleteJsonAllPathAndLineKeys() {
        String[] pathKeys = {
            "Path", "TargetFile", "AbsolutePath", "ScriptPath", "file_path", "notebook_path", "path"
        };
        for (String k : pathKeys) {
            ToolEntry e = entry("{\"" + k + "\":\"/repo/src/" + k + ".java\",\"StartLine\":12}");
            ToolEntry.InputLoc loc = e.inputLocation();
            checkEq("/repo/src/" + k + ".java", loc.path(), "完整 JSON 应提取键 " + k);
            checkEq(12, loc.startLine(), "完整 JSON 应提取 StartLine");
            checkEq(loc.path(), e.inputPath(), "inputPath 应与 inputLocation 一致");
            checkEq(loc.startLine(), e.inputStartLine(), "inputStartLine 应与 inputLocation 一致");
        }
        ToolEntry snake = entry("{\"file_path\":\"/repo/a.ts\",\"start_line\":37}");
        checkEq("/repo/a.ts", snake.inputLocation().path(), "file_path 提取");
        checkEq(37, snake.inputLocation().startLine(), "start_line 提取");
    }

    private static void testKeyPriorityAndEmptyFallthrough() {
        // Path 优先级高于 TargetFile / path，即便在 JSON 中出现更靠后
        ToolEntry prio = entry("{\"path\":\"/low.java\",\"TargetFile\":\"/mid.java\",\"Path\":\"/high.java\",\"start_line\":8,\"StartLine\":25}");
        checkEq("/high.java", prio.inputPath(), "Path 优先级应高于 TargetFile 与 path");
        checkEq(25, prio.inputStartLine(), "StartLine 优先级应高于 start_line");

        // 高优先级字段为空白或 0 时，顺延取次优先级有效值
        ToolEntry fall = entry("{\"Path\":\"   \",\"TargetFile\":\"/fallback.java\",\"StartLine\":0,\"start_line\":19}");
        checkEq("/fallback.java", fall.inputPath(), "空白 Path 应回退至 TargetFile");
        checkEq(19, fall.inputStartLine(), "StartLine=0 应回退至 start_line");
    }

    private static void testEscapesUnicodeAndWhitespaceTrim() {
        ToolEntry e = entry("  { \"AbsolutePath\" : \"  /work/\\u4e2d\\u6587/dir with spaces/a\\\"b\\\\c\\/d.java  \" , \"StartLine\" : 7 }  ");
        checkEq("/work/中文/dir with spaces/a\"b\\c/d.java", e.inputPath(), "应正确解码转义与 Unicode 并修剪首尾空白");
        checkEq(7, e.inputStartLine(), "带空白分隔的 JSON 应正确提取行号");
    }

    private static void testStartLineNumericEdgeCases() {
        checkEq(1, entry("{\"StartLine\":1}").inputStartLine(), "正整数 1");
        checkEq(Integer.MAX_VALUE, entry("{\"StartLine\":2147483647}").inputStartLine(), "int 最大值边界");
        checkEq(42, entry("{\"StartLine\":42.0}").inputStartLine(), "精确整数浮点 42.0");
        checkEq(100, entry("{\"StartLine\":1e2}").inputStartLine(), "精确科学计数 1e2");
        checkEq(25, entry("{\"StartLine\":2.5e1}").inputStartLine(), "精确科学计数 2.5e1");

        // 下列非法或非正整数均应安全返回 0 且零异常
        String[] zeroCases = {
            "{\"StartLine\":0}",
            "{\"StartLine\":-5}",
            "{\"StartLine\":42.5}",
            "{\"StartLine\":2147483648}",
            "{\"StartLine\":999999999999}",
            "{\"StartLine\":\"42\"}",
            "{\"StartLine\":true}",
            "{\"StartLine\":null}",
            "{\"StartLine\":12abc}",
            "{\"StartLine\":1e999}"
        };
        for (String raw : zeroCases) {
            checkEq(0, entry(raw).inputStartLine(), "边界值应回退 0: " + raw);
        }
    }

    private static void testNestedAndStringDecoysIgnored() {
        String json = "{"
            + "\"nested\":{\"Path\":\"/fake/nested.java\",\"StartLine\":999},"
            + "\"list\":[{\"TargetFile\":\"/fake/arr.java\",\"start_line\":888}],"
            + "\"CodeContent\":\"const s = \\\"{\\\\\\\"Path\\\\\\\":\\\\\\\"/fake/str.java\\\\\\\",\\\\\\\"StartLine\\\\\\\":777}\\\";\","
            + "\"TargetFile\":\"/real/Main.java\","
            + "\"start_line\":17"
            + "}";
        ToolEntry.InputLoc loc = entry(json).inputLocation();
        checkEq("/real/Main.java", loc.path(), "应跳过嵌套对象、数组与字符串内同名干扰键");
        checkEq(17, loc.startLine(), "应跳过嵌套与字符串内的 StartLine 干扰键");
    }

    private static void testStreamingTruncatedJsonBoundaries() {
        // 1. write_to_file 常见形态：路径和行号在前，超长 CodeContent 在尾部被截断
        String truncContent = "{\"TargetFile\":\"/repo/android/App.java\",\"StartLine\":42,\"CodeContent\":\"public class App {\\n  String x = \\\"hello";
        ToolEntry.InputLoc loc1 = entry(truncContent).inputLocation();
        checkEq("/repo/android/App.java", loc1.path(), "尾部截断 CodeContent 时仍应提取 TargetFile");
        checkEq(42, loc1.startLine(), "尾部截断 CodeContent 时仍应提取 StartLine");

        // 2. 刚好截断在数字末尾（无闭合 }）
        String truncAtNum = "{\"Path\":\"/repo/a.java\",\"StartLine\":88";
        ToolEntry.InputLoc loc2 = entry(truncAtNum).inputLocation();
        checkEq("/repo/a.java", loc2.path(), "数字末尾截断应提取 Path");
        checkEq(88, loc2.startLine(), "数字末尾截断应提取 StartLine");

        // 3. 截断在路径字符串中间（无闭合引号）：绝不能返回半截残缺路径
        String truncMidPath = "{\"Path\":\"/repo/src/Incompl";
        checkEq("", entry(truncMidPath).inputPath(), "未闭合路径字符串必须返回空串");

        // 4. 截断在嵌套对象内部：已扫到的顶层键应保留，嵌套内部同名键不得误命中
        String truncInNested = "{\"file_path\":\"/repo/ok.md\",\"meta\":{\"Path\":\"/fake/nested.md\"";
        checkEq("/repo/ok.md", entry(truncInNested).inputPath(), "截断在嵌套对象中应保留已扫顶层键并屏蔽嵌套干扰");

        // 5. 截断在冒号或键名中间
        checkEq(ToolEntry.InputLoc.EMPTY, entry("{\"Path\":").inputLocation(), "冒号后截断安全返回 EMPTY");
        checkEq(ToolEntry.InputLoc.EMPTY, entry("{\"Pa").inputLocation(), "键名截断安全返回 EMPTY");
        checkEq(ToolEntry.InputLoc.EMPTY, entry("{").inputLocation(), "仅左花括号安全返回 EMPTY");
    }

    private static void testDuplicateKeyOverwriteAndNullReset() {
        ToolEntry dup = entry("{\"Path\":\"/old.java\",\"Path\":\"/new.java\",\"StartLine\":3,\"StartLine\":14}");
        checkEq("/new.java", dup.inputPath(), "重复顶层 Path 应以最后一次为准");
        checkEq(14, dup.inputStartLine(), "重复顶层 StartLine 应以最后一次为准");

        ToolEntry nulled = entry("{\"Path\":\"/old.java\",\"Path\":null,\"TargetFile\":\"/second.java\",\"StartLine\":9,\"StartLine\":null,\"start_line\":4}");
        checkEq("/second.java", nulled.inputPath(), "高优先级键被 null 覆盖后应顺延次优先级");
        checkEq(4, nulled.inputStartLine(), "StartLine 被 null 覆盖后应顺延 start_line");
    }

    private static void testMalformedAndNonJsonInputs() {
        String[] badInputs = {
            null,
            "",
            "   \n\t ",
            "ls -la /data/local/tmp",
            "[{\"Path\":\"/arr.java\"}]",
            "{Path:/unquoted.java}",
            "{\"Path\":\"/bad\\uZZZZ.java\"}",
            "{\"Path\":\"/truncated\\u12\"}",
            "{\"Path\":12345,\"StartLine\":{\"n\":5}}"
        };
        for (String raw : badInputs) {
            ToolEntry.InputLoc loc = entry(raw).inputLocation();
            checkEq("", loc.path(), "非法输入路径应为空: " + raw);
            checkEq(0, loc.startLine(), "非法输入行号应为 0: " + raw);
        }
    }

    private static void testParityWithMiniJsonOnValidPayloads() {
        String[] payloads = {
            "{\"Path\":\"/a/b.java\",\"StartLine\":10}",
            "{\"TargetFile\":\"/x/y.kt\",\"start_line\":20.0,\"extra\":{\"Path\":\"/ignored\"}}",
            "{\"path\":\"/p.txt\",\"AbsolutePath\":\"/abs.txt\",\"StartLine\":-1,\"start_line\":5}",
            "{\"notebook_path\":\"/nb.ipynb\",\"ScriptPath\":\"/s.sh\",\"StartLine\":3.5}",
            "{\"Path\":\"\",\"file_path\":\"/f.py\",\"StartLine\":\"not-int\"}"
        };
        String[] pathKeys = {
            "Path", "TargetFile", "AbsolutePath", "ScriptPath", "file_path", "notebook_path", "path"
        };
        String[] lineKeys = { "StartLine", "start_line" };
        for (String json : payloads) {
            Map<String, Object> obj = MiniJson.asObj(MiniJson.parse(json));
            String expectedPath = "";
            for (String k : pathKeys) {
                String v = MiniJson.str(obj, k, "").trim();
                if (!v.isEmpty()) { expectedPath = v; break; }
            }
            int expectedLine = 0;
            for (String k : lineKeys) {
                int v = MiniJson.numInt(obj, k, 0);
                if (v > 0) { expectedLine = v; break; }
            }
            ToolEntry.InputLoc actual = entry(json).inputLocation();
            checkEq(expectedPath, actual.path(), "完整 JSON 路径应与 MiniJson 严格一致: " + json);
            checkEq(expectedLine, actual.startLine(), "完整 JSON 行号应与 MiniJson 严格一致: " + json);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkEq(int expected, int actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
        }
    }
}
