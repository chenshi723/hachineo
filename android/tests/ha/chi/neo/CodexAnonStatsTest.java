package ha.chi.neo;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * Codnexture 开源版零隐私匿名日活纯逻辑与双引擎隔离单元测试。
 */
public final class CodexAnonStatsTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        // 1. 引擎隔离：仅 codex 启用，agy(HachiNeo) 严格零遥测
        check(CodexAnonStats.isAllowedEngine("codex"), "codex engine allows opt-out anonymous DAU");
        check(!CodexAnonStats.isAllowedEngine("agy"), "agy (HachiNeo) strictly blocks telemetry");
        check(!CodexAnonStats.isAllowedEngine(""), "empty engine rejected");
        check(!CodexAnonStats.isAllowedEngine(null), "null engine rejected");
        check(!CodexAnonStats.isEnabled(null), "isEnabled(null) returns false safely");

        // 2. 匿名 ID 校验（仅接受本地随机 UUID / 16-64 位合法字符）
        String uid = UUID.randomUUID().toString();
        check(CodexAnonStats.isValidAnonId(uid), "standard UUID accepted");
        check(!CodexAnonStats.isValidAnonId(null), "null anon_id rejected");
        check(!CodexAnonStats.isValidAnonId("short"), "too-short anon_id rejected");
        check(!CodexAnonStats.isValidAnonId("a".repeat(65)), "too-long anon_id rejected");
        check(!CodexAnonStats.isValidAnonId("invalid space 123456"), "whitespace anon_id rejected");

        // 3. 版本号归一化
        check("0.4.2".equals(CodexAnonStats.normalizeVersion(" 0.4.2 ")), "valid version trimmed");
        check("0.0.0".equals(CodexAnonStats.normalizeVersion("")), "empty version falls back to 0.0.0");
        check("0.0.0".equals(CodexAnonStats.normalizeVersion("bad\"ver")), "unsafe chars fall back to 0.0.0");

        // 4. UTC+8 自然日切换边界（2026-12-24 15:59:59Z = 23:59:59+08；16:00:00Z = 次日 00:00:00+08）
        long beforeMidnightUtc8 = 1798127999_000L; // 2026-12-24T15:59:59Z -> 2026-12-24 23:59:59+08
        long atMidnightUtc8 = 1798128000_000L;      // 2026-12-24T16:00:00Z -> 2026-12-25 00:00:00+08
        check("2026-12-24".equals(CodexAnonStats.todayDateStr(beforeMidnightUtc8)),
            "23:59:59 UTC+8 stays on 2026-12-24");
        check("2026-12-25".equals(CodexAnonStats.todayDateStr(atMidnightUtc8)),
            "00:00:00 UTC+8 rolls over to 2026-12-25");

        // 5. 每日去重与升级补发策略
        check(CodexAnonStats.shouldPingToday(true, "", "", "2026-12-24", "0.4.2"),
            "first launch sends ping");
        check(!CodexAnonStats.shouldPingToday(true, "2026-12-24", "0.4.2", "2026-12-24", "0.4.2"),
            "same day & same version skips ping");
        check(CodexAnonStats.shouldPingToday(true, "2026-12-24", "0.4.1", "2026-12-24", "0.4.2"),
            "same day after upgrade sends once");
        check(CodexAnonStats.shouldPingToday(true, "2026-12-24", "0.4.2", "2026-12-25", "0.4.2"),
            "next day sends once");
        check(!CodexAnonStats.shouldPingToday(false, "", "", "2026-12-24", "0.4.2"),
            "disabled toggle never sends");

        // 6. 载荷格式与体积上限（仅 3 字段，<= 512B，不含任何硬件/隐私字段）
        String payload = CodexAnonStats.buildPayloadJson(uid, "0.4.2", 35);
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        check(bytes.length <= CodexAnonStats.MAX_BODY_BYTES, "payload <= 512 bytes");
        check(("{\"anon_id\":\"" + uid + "\",\"app_version\":\"0.4.2\",\"os_api\":35}").equals(payload),
            "payload matches strict 3-field zero-privacy schema");

        // 7. 响应判定
        check(CodexAnonStats.isSuccessResponse(200, "{\"ok\":true}"), "HTTP 200 ok:true succeeds");
        check(!CodexAnonStats.isSuccessResponse(429, "{\"ok\":false,\"error\":\"rate_limited\"}"), "HTTP 429 ignored");
        check(!CodexAnonStats.isSuccessResponse(500, "{\"ok\":true}"), "HTTP 500 ignored");
        check(!CodexAnonStats.isSuccessResponse(200, "{\"ok\":false}"), "ok:false ignored");

        // 8. 源码边界：设置页仅在 NativeHostBridge.isCodex() 挂载开关，HachiNeo 零入口
        Path cardsPath = Path.of("android/java/ha/chi/neo/ui/settings/GeneralSettingsCards.java");
        if (Files.isRegularFile(cardsPath)) {
            String src = Files.readString(cardsPath, StandardCharsets.UTF_8);
            check(src.contains("if (NativeHostBridge.isCodex()) buildPrivacyCard(root);"),
                "GeneralSettingsCards mounts anonymous DAU toggle strictly under isCodex()");
        }

        System.out.println("PASS CodexAnonStatsTest (" + passed + " assertions)");
    }
}
