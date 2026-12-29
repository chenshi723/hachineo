package ha.chi.neo;

import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.StreamEventCodec;
import ha.chi.neo.ui.net.SessionRecoveryClient;
import ha.chi.neo.ui.shell.NativeChatRecoveryHelper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * M8 Tier-2 UI/模型/网络恢复链路回归测试（Strict engine-neutral: 仅依赖 ui/model、ui/net、ui/shell，零 Codex* 根包导入）。
 */
public final class LargeContextRecoveryUiTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    private static void eq(Object a, Object b, String msg) {
        if (a == null ? b != null : !a.equals(b)) {
            throw new AssertionError(msg + ": expected=[" + b + "] actual=[" + a + "]");
        }
    }

    public static void main(String[] args) throws Exception {
        testStreamEventCodecPayloadTooLargeAndVolumeWarning();
        testRecoveryBannerModelsAndDetails();
        testSessionRecoveryClientContract();
        testI18nFilesContainAllM8Keys();
        System.out.println("PASS LargeContextRecoveryUiTest (4/4)");
    }

    private static void testStreamEventCodecPayloadTooLargeAndVolumeWarning() {
        // 1) Explicit payload_too_large event
        String rawPtl = """
            {"type":"payload_too_large","sessionId":"s-413","runId":"r-1","code":"CODEX_PAYLOAD_TOO_LARGE",
             "source":"local_proxy","limitBytes":67108864,"actualBytes":71303168,"recoveryAvailable":true,
             "message":"请求体超过 64 MiB 上限"}
            """;
        NativeStreamEvent ev1 = StreamEventCodec.decodeStreamEvent(rawPtl);
        check(ev1 instanceof NativeStreamEvent.PayloadTooLarge, "decode payload_too_large");
        NativeStreamEvent.PayloadTooLarge ptl = (NativeStreamEvent.PayloadTooLarge) ev1;
        eq(ptl.sessionId(), "s-413", "ptl sessionId");
        eq(ptl.runId(), "r-1", "ptl runId");
        eq(ptl.code(), "CODEX_PAYLOAD_TOO_LARGE", "ptl code");
        eq(ptl.source(), "local_proxy", "ptl source");
        eq(ptl.limitBytes(), 67108864L, "ptl limitBytes");
        eq(ptl.actualBytes(), 71303168L, "ptl actualBytes");
        check(ptl.recoveryAvailable(), "ptl recoveryAvailable");

        // 2) Upstream error folded via kind=payload_too_large -> decodes to PayloadTooLarge
        String rawErr413 = """
            {"type":"error","sessionId":"s-up","runId":"r-2","kind":"payload_too_large",
             "source":"upstream_413","limitBytes":33554432,"actualBytes":41943040,"recoveryAvailable":true,
             "message":"upstream 413"}
            """;
        NativeStreamEvent ev2 = StreamEventCodec.decodeStreamEvent(rawErr413);
        check(ev2 instanceof NativeStreamEvent.PayloadTooLarge, "error with kind=payload_too_large decodes to PayloadTooLarge");
        eq(((NativeStreamEvent.PayloadTooLarge) ev2).source(), "upstream_413", "upstream_413 source");

        // 3) Regular non-413 error remains Heartbeat (preserves existing behavior)
        NativeStreamEvent evTransient = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"error\",\"message\":\"HTTP 502 transient\"}"
        );
        check(evTransient instanceof NativeStreamEvent.Heartbeat, "regular error keeps Heartbeat disposition");

        // 4) volume_warning event
        String rawVw = """
            {"type":"volume_warning","sessionId":"s-vw","runId":"r-3","estimatedBytes":44040192,
             "limitBytes":67108864,"ratio":0.65625,"imageCount":45,"imageBytes":41943040,
             "message":"当前会话图片体积较大"}
            """;
        NativeStreamEvent ev3 = StreamEventCodec.decodeStreamEvent(rawVw);
        check(ev3 instanceof NativeStreamEvent.VolumeWarning, "decode volume_warning");
        NativeStreamEvent.VolumeWarning vw = (NativeStreamEvent.VolumeWarning) ev3;
        eq(vw.sessionId(), "s-vw", "vw sessionId");
        eq(vw.imageCount(), 45, "vw imageCount");
        eq(vw.estimatedBytes(), 44040192L, "vw estimatedBytes");
        eq(vw.limitBytes(), 67108864L, "vw limitBytes");
        check(vw.ratio() > 0.65 && vw.ratio() < 0.66, "vw ratio");
    }

    private static void testRecoveryBannerModelsAndDetails() {
        var ptl = new NativeStreamEvent.PayloadTooLarge(
            "s1", "r1", "CODEX_PAYLOAD_TOO_LARGE", "local_proxy",
            64L * 1024L * 1024L, 68L * 1024L * 1024L, true, "超过限制"
        );
        NativeChatRecoveryHelper.RecoveryBannerModel m1 = NativeChatRecoveryHelper.buildPayloadTooLargeModel(ptl);
        check(m1.showCompact(), "413 banner shows compact action");
        check(m1.showNewSession(), "413 banner shows new session action");
        check(m1.showDetail(), "413 banner shows detail action");
        check(m1.detailText().contains("68.0 MiB") && m1.detailText().contains("64.0 MiB"), "detail contains MiB sizes");
        check(m1.detailText().contains("CODEX_PAYLOAD_TOO_LARGE"), "detail contains error code");

        var vw = new NativeStreamEvent.VolumeWarning(
            "s1", "r1", 45L * 1024L * 1024L, 64L * 1024L * 1024L, 0.70, 50, 42L * 1024L * 1024L, ""
        );
        NativeChatRecoveryHelper.RecoveryBannerModel m2 = NativeChatRecoveryHelper.buildVolumeWarningModel(vw);
        check(m2.showCompact(), "volume warning shows compact");
        check(!m2.showNewSession(), "volume warning focuses on compact");
        check(m2.showDetail(), "volume warning shows detail");
        check(m2.detailText().contains("50"), "volume warning detail shows imageCount");

        eq(NativeChatRecoveryHelper.getSupportedRecoveryModesForTest(),
            List.of("auto", "compact", "new_session"), "supported modes");

        check(NativeChatRecoveryHelper.matchesActiveSession("sid-a", "sid-a"), "matching active session shows banner");
        check(!NativeChatRecoveryHelper.matchesActiveSession("sid-b", "sid-a"), "mismatched active session blocks stale banner");
        check(NativeChatRecoveryHelper.matchesActiveSession("sid-b", ""), "session-less event allowed");
        check(NativeChatRecoveryHelper.matchesActiveSession("", "sid-new", "run-1", "run-1"),
            "blank new chat first-turn 413 matched by trackedRunId shows banner");
        check(!NativeChatRecoveryHelper.matchesActiveSession("", "sid-old", "run-2", "run-1"),
            "blank new chat rejects stale 413 with mismatched runId");
        check(!NativeChatRecoveryHelper.matchesActiveSession("", "sid-old", "", "run-1"),
            "blank new chat without trackedRunId rejects stale session event");
    }

    private static void testSessionRecoveryClientContract() {
        Map<String, Object> b1 = SessionRecoveryClient.buildRecoverBody("sid-orig", "compact", "/ws");
        eq(b1.get("sessionId"), "sid-orig", "buildRecoverBody sid");
        eq(b1.get("mode"), "compact", "buildRecoverBody mode");
        eq(b1.get("cwd"), "/ws", "buildRecoverBody cwd");

        Map<String, Object> b2 = SessionRecoveryClient.buildRecoverBody("sid-orig", "unknown_mode", "");
        eq(b2.get("mode"), "auto", "unknown mode clamps to auto");
        check(!b2.containsKey("cwd"), "empty cwd omitted");

        // Tier-1 success
        String tier1Json = """
            {"ok":true,"recoveredKind":"in_place_compacted","originalSessionId":"sid-orig",
             "preservedOriginal":true,"message":"上下文已压缩"}
            """;
        SessionRecoveryClient.RecoveryResult r1 = SessionRecoveryClient.parseRecoverResponse(200, tier1Json, "", "sid-orig");
        check(r1.ok(), "tier1 ok");
        eq(r1.recoveredKind(), "in_place_compacted", "tier1 kind");
        check(r1.preservedOriginal(), "tier1 preserved");

        // Tier-2 success
        String tier2Json = """
            {"ok":true,"recoveredKind":"inherited_new_session","originalSessionId":"sid-orig",
             "newSessionId":"sid-new","title":"继承摘要 · sid-orig","cwd":"/ws",
             "summary":"Goal: fix 413","preservedOriginal":true,"message":"ok"}
            """;
        SessionRecoveryClient.RecoveryResult r2 = SessionRecoveryClient.parseRecoverResponse(200, tier2Json, "", "sid-orig");
        check(r2.ok(), "tier2 ok");
        eq(r2.recoveredKind(), "inherited_new_session", "tier2 kind");
        eq(r2.originalSessionId(), "sid-orig", "tier2 original preserved");
        eq(r2.newSessionId(), "sid-new", "tier2 new sid");
        check(r2.preservedOriginal(), "tier2 preservedOriginal=true");

        // Cancelled / empty error fallback
        SessionRecoveryClient.RecoveryResult rCancel = SessionRecoveryClient.parseRecoverResponse(499, "", "aborted", "sid-orig");
        check(!rCancel.ok(), "cancel not ok");
        check(rCancel.cancelled(), "499 sets cancelled");
        check(rCancel.preservedOriginal(), "cancel preserves original");
    }

    private static void testI18nFilesContainAllM8Keys() throws Exception {
        String rootProp = System.getProperty("repo.root", "");
        if (rootProp.isEmpty()) return;
        Path i18nDir = Path.of(rootProp, "android/assets/i18n");
        if (!Files.isDirectory(i18nDir)) return;
        List<String> requiredKeys = List.of(
            "压缩上下文",
            "新建会话并继承摘要",
            "查看详细原因",
            "请求体积超限",
            "上下文体积预警",
            "本地代理请求体超过容量限制",
            "中转站/上游返回 HTTP 413",
            "拦截来源",
            "当前请求体积",
            "单次容量上限",
            "错误码",
            "估算请求体积",
            "累计图片数量",
            "当前没有可恢复的会话",
            "正在压缩上下文…",
            "正在创建继承摘要的新会话…",
            "会话恢复失败，原始会话已完整保留",
            "上下文已压缩，可继续当前会话",
            "继承摘要会话",
            "已打开继承摘要的新会话，原会话仍已保留"
        );
        for (String lang : List.of("en")) {
            Path f = i18nDir.resolve("java-" + lang + ".json");
            check(Files.isRegularFile(f), "exists " + f);
            String txt = Files.readString(f, StandardCharsets.UTF_8);
            for (String k : requiredKeys) {
                check(txt.contains("\"" + k + "\""), f.getFileName() + " contains key " + k);
            }
        }
    }
}
