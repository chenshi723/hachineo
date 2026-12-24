package ha.chi.neo;

import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SessionSummary;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 回归（零 android.jar / 零 aapt2）：验证 ui/model/MiniJson 与 SessionSummary 解码契约。
 */
public final class MiniJsonAndSessionModelTest {
    private static int fail = 0;

    private static void check(String name, boolean ok) {
        if (!ok) {
            fail++;
            System.out.println("FAIL " + name);
        }
    }

    private static void eq(String name, Object got, Object want) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (!ok) {
            fail++;
            System.out.println("FAIL " + name + ": got=" + got + " want=" + want);
        }
    }

    public static void main(String[] args) {
        // 1. 基本类型、转义、Unicode 与代理对（emoji）
        Object raw = MiniJson.parse(
            "{\"str\":\"hi\\n\\\"\\\\\\u4e2d\\u6587\\uD83D\\uDE80\",\"int\":42,\"neg\":-7,\"flt\":3.14e1,\"t\":true,\"f\":false,\"n\":null,\"arr\":[1,{\"k\":\"v\"}]}"
        );
        Map<String, Object> obj = MiniJson.asObj(raw);
        eq("string escapes + CJK + surrogate", MiniJson.str(obj, "str", ""), "hi\n\"\\中文\uD83D\uDE80");
        eq("long value", MiniJson.numLong(obj, "int", 0), 42L);
        eq("neg int", MiniJson.numInt(obj, "neg", 0), -7);
        check("float value", Math.abs(((Number) obj.get("flt")).doubleValue() - 31.4) < 1e-9);
        eq("bool true", MiniJson.bool(obj, "t", false), true);
        eq("bool false", MiniJson.bool(obj, "f", true), false);
        check("null key", obj.containsKey("n") && obj.get("n") == null);
        List<Object> arr = MiniJson.asArr(obj.get("arr"));
        eq("arr size", arr.size(), 2);
        eq("nested obj", MiniJson.str(MiniJson.asObj(arr.get(1)), "k", ""), "v");

        // 2. 非法 JSON 抛异常
        for (String bad : new String[]{"", "{", "{\"a\":1,}", "\"unterminated", "123 trailing", "[1 2]"}) {
            boolean threw = false;
            try { MiniJson.parse(bad); } catch (IllegalArgumentException e) { threw = true; }
            check("reject malformed JSON: " + bad, threw);
        }

        // 3. /api/sessions 真实载荷解析与缺标题兜底
        String sessionsJson = "{"
            + "\"workspace\":\"/data/user/0/ha.chi.neo/files/home/workspace\","
            + "\"count\":2,\"total\":12,"
            + "\"sessions\":["
            + "{\"id\":\"abc-1\",\"title\":\"原生改造 P0\",\"mtime\":1796520000000,\"pinned\":1,\"misc\":false,\"sizeKb\":18,\"cwd\":\"/ws\"},"
            + "{\"id\":\"abc-2\",\"title\":\"   \",\"mtime\":1796510000000,\"pinned\":0,\"misc\":true,\"sizeKb\":3}"
            + "]}";
        SessionSummary.Page page = SessionSummary.parsePage(sessionsJson);
        eq("total", page.total(), 12);
        eq("workspace", page.workspace(), "/data/user/0/ha.chi.neo/files/home/workspace");
        eq("sessions size", page.sessions().size(), 2);
        SessionSummary s0 = page.sessions().get(0);
        eq("s0 id", s0.id(), "abc-1");
        eq("s0 title", s0.title(), "原生改造 P0");
        eq("s0 pinned", s0.pinned(), 1L);
        eq("s0 sizeKb", s0.sizeKb(), 18);
        SessionSummary s1 = page.sessions().get(1);
        eq("s1 blank title fallback", s1.title(), "(无标题)");
        eq("s1 misc", s1.misc(), true);
        eq("s1 equals", s1, new SessionSummary("abc-2", "(无标题)", 1796510000000L, 0L, true, 3, ""));

        // 4. 校验 -Drepo.root 已由 java-tests.sh 传入
        String repoRoot = System.getProperty("repo.root", "");
        check("repo.root property passed", !repoRoot.isEmpty());

        timestampMsAndFloatMtimeRegressions();
        if (fail > 0) System.exit(1);
        System.out.println("PASS MiniJsonAndSessionModelTest");
    }

    private static void timestampMsAndFloatMtimeRegressions() {
        Map<String, Object> parsed = MiniJson.asObj(MiniJson.parse(
            "{\"intMs\":1796936815257,\"floatMs\":1796936815257.4175,\"highFrac\":1796936815257.999,"
            + "\"zero\":0,\"zeroF\":0.0,\"negZero\":-0.0,\"negInt\":-5,\"negFloat\":-0.25,"
            + "\"maxSafe\":9007199254740991.0,\"overSafe\":9007199254740992.0,\"sciOver\":1e30,"
            + "\"str\":\"1796936815257\",\"nil\":null}"
        ));
        // B6-13 invariant: exactLong / numLong MUST still reject fractional doubles and overflows
        eq("B6-13 exactLong still rejects floatMs", MiniJson.exactLong(parsed, "floatMs"), null);
        eq("B6-13 numLong still rejects floatMs", MiniJson.numLong(parsed, "floatMs", 0L), 0L);

        // numTimestampMs accepts non-negative integer & floating-point ms (floored), rejects invalid bounds
        eq("numTimestampMs intMs", MiniJson.numTimestampMs(parsed, "intMs", -1L), 1796936815257L);
        eq("numTimestampMs floatMs floors fraction", MiniJson.numTimestampMs(parsed, "floatMs", 0L), 1796936815257L);
        eq("numTimestampMs highFrac floors without rounding up", MiniJson.numTimestampMs(parsed, "highFrac", 0L), 1796936815257L);
        eq("numTimestampMs zero", MiniJson.numTimestampMs(parsed, "zero", 99L), 0L);
        eq("numTimestampMs zeroF", MiniJson.numTimestampMs(parsed, "zeroF", 99L), 0L);
        eq("numTimestampMs negZero", MiniJson.numTimestampMs(parsed, "negZero", 99L), 0L);
        eq("numTimestampMs rejects negInt", MiniJson.numTimestampMs(parsed, "negInt", 77L), 77L);
        eq("numTimestampMs rejects negFloat", MiniJson.numTimestampMs(parsed, "negFloat", 77L), 77L);
        eq("numTimestampMs accepts MAX_EXACT_DOUBLE_INT", MiniJson.numTimestampMs(parsed, "maxSafe", 0L), 9007199254740991L);
        eq("numTimestampMs rejects overSafe 2^53", MiniJson.numTimestampMs(parsed, "overSafe", 77L), 77L);
        eq("numTimestampMs rejects sciOver 1e30", MiniJson.numTimestampMs(parsed, "sciOver", 77L), 77L);
        eq("numTimestampMs rejects string", MiniJson.numTimestampMs(parsed, "str", 77L), 77L);
        eq("numTimestampMs rejects null", MiniJson.numTimestampMs(parsed, "nil", 77L), 77L);
        eq("numTimestampMs rejects missing", MiniJson.numTimestampMs(parsed, "missing", 77L), 77L);

        Map<String, Object> nonFinite = new LinkedHashMap<>();
        nonFinite.put("nan", Double.NaN);
        nonFinite.put("posInf", Double.POSITIVE_INFINITY);
        nonFinite.put("negInf", Double.NEGATIVE_INFINITY);
        eq("numTimestampMs rejects NaN", MiniJson.numTimestampMs(nonFinite, "nan", 55L), 55L);
        eq("numTimestampMs rejects +Inf", MiniJson.numTimestampMs(nonFinite, "posInf", 55L), 55L);
        eq("numTimestampMs rejects -Inf", MiniJson.numTimestampMs(nonFinite, "negInf", 55L), 55L);

        // Regression: floating-point mtimeMs from Node fs.statSync must NOT degrade to 0L ("更早")
        long nowMs = 1796936815257L;
        String floatSessionsJson = "{\"workspace\":\"/ws\",\"total\":1,\"sessions\":["
            + "{\"id\":\"s-today-float\",\"title\":\"今日浮点 mtime\",\"mtime\":1796936815257.4175,\"pinned\":0,\"misc\":false,\"sizeKb\":4,\"cwd\":\"/ws\"}"
            + "]}";
        SessionSummary.Page floatPage = SessionSummary.parsePage(floatSessionsJson);
        eq("float mtime parsed as today ms", floatPage.sessions().get(0).mtime(), 1796936815257L);
        List<DrawerModels.SessionGroup> sidebarGroups = DrawerLogic.groupSidebarSessions(floatPage.sessions(), nowMs);
        eq("float mtime lands in today group", sidebarGroups.size(), 1);
        eq("float mtime group key is today", sidebarGroups.get(0).key(), "today");
        eq("float mtime group label is 今天", sidebarGroups.get(0).label(), "今天");
    }
}
