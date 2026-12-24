package ha.chi.neo;

import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsDeviceModels.PrivStatus;
import ha.chi.neo.ui.net.SettingsCoreClient;
import java.io.IOException;
import java.security.spec.InvalidKeySpecException;
import java.util.ArrayDeque;
import java.util.Arrays;

/** Tier-2 behavioral tests for Batch 4: SplitPairing, ShizukuKeepalive, PageConsent, NoAskDuration & Priv gates. */
public final class ShizukuUpgradeTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL [" + checks + "]: " + msg);
        checks++;
    }

    private static final class FakeSplitHost implements SplitPairing.Host {
        int sdk = 32, opens, hints;
        boolean front = true, multi, visible = true, fail;
        final ArrayDeque<Runnable> pending = new ArrayDeque<>();

        @Override public int sdk() { return sdk; }
        @Override public boolean foreground() { return front; }
        @Override public boolean visibleInMultiWindow() { return multi && visible; }
        @Override public void openAdjacent() throws Exception { opens++; if (fail) throw new Exception("blocked"); }
        @Override public void later(Runnable task, int delay) { check(delay == 250, "check delay 250ms"); pending.add(task); }
        @Override public void showManualHint() { hints++; }
        void tick() { pending.remove().run(); }
        void finish() { while (!pending.isEmpty()) tick(); }
    }

    public static void main(String[] args) {
        // 1. SplitPairing state machine
        SplitPairing p = new SplitPairing();
        FakeSplitHost h = new FakeSplitHost();
        h.sdk = 23;
        check(!SplitPairing.supported(23) && SplitPairing.supported(24), "split MIN_SDK=24");
        check(!p.start(h).ok() && h.opens == 0 && h.pending.isEmpty(), "unsupported sdk rejected");

        h.sdk = 24;
        check("adjacent".equals(p.start(h).path), "sdk 24 adjacent path");
        h.multi = true; h.finish();
        check("multiwindow".equals(p.snapshot().phase) && h.opens == 1 && h.hints == 0, "multiwindow reached");

        p = new SplitPairing(); h = new FakeSplitHost(); h.sdk = 31;
        p.start(h); h.finish();
        check("manual".equals(p.snapshot().phase) && h.opens == 1 && h.hints == 1, "timeout triggers manual hint");

        p = new SplitPairing(); h = new FakeSplitHost();
        check("fullscreen".equals(p.start(h).path), "sdk 32+ fullscreen path");
        check("opening".equals(p.start(h).phase) && h.opens == 1, "duplicate start ignored while opening");
        h.tick(); h.multi = true; h.finish();
        check("multiwindow".equals(p.snapshot().phase) && h.hints == 0, "entered multiwindow mid-poll");

        p = new SplitPairing(); h = new FakeSplitHost(); h.front = false;
        SplitPairing.Result fg = p.start(h);
        check("foreground".equals(fg.phase) && !fg.ok() && h.opens == 0, "background launch blocked");
        check(fg.message().contains("HachiNeo") && !fg.message().toLowerCase().contains("cccodroid"), "HachiNeo brand in split message");

        p = new SplitPairing(); h = new FakeSplitHost(); h.fail = true;
        p.start(h);
        check("manual".equals(p.snapshot().phase) && h.opens == 1 && h.hints == 1 && h.pending.isEmpty(), "open exception falls back to manual");

        p = new SplitPairing(); h = new FakeSplitHost();
        p.start(h); h.finish();
        SplitPairing.Result timedOut = p.snapshot();
        check("manual".equals(timedOut.phase) && h.hints == 1, "manual after timeout");
        check(p.multiWindowDetected() && p.snapshot() != timedOut && "multiwindow".equals(p.snapshot().phase), "late multiwindow supersedes timeout");
        check(!p.multiWindowDetected(), "second multiWindowDetected is no-op");
        p.reset();
        check("idle".equals(p.snapshot().phase), "reset returns to idle");

        // 2. NoAskDuration fixed durations & encoding/decoding
        check(Arrays.equals(NoAskDuration.options(), new int[] { 60, 240, 1440, 4320, 10080 }), "fixed duration options");
        check(NoAskDuration.supports(60) && NoAskDuration.supports(1440) && NoAskDuration.supports(10080), "valid durations supported");
        check(!NoAskDuration.supports(2) && !NoAskDuration.supports(10081), "invalid durations rejected");
        long now = 1_780_000_000_000L;
        String encoded = NoAskDuration.value(4320, now);
        check(NoAskDuration.until(encoded) == now + 4320L * 60_000L, "until decoded accurately");
        check(NoAskDuration.minutes(encoded) == 4320, "minutes decoded accurately");
        check(NoAskDuration.until(String.valueOf(now)) == now && NoAskDuration.minutes(String.valueOf(now)) == 0, "legacy value without minutes");
        check(NoAskDuration.until("invalid:60") == 0 && NoAskDuration.minutes(now + ":2") == 0, "malformed value safe");
        boolean rejectedBadDur = false;
        try { NoAskDuration.value(Integer.MAX_VALUE, Long.MAX_VALUE - 1000L); } catch (IllegalArgumentException | ArithmeticException e) { rejectedBadDur = true; }
        check(rejectedBadDur, "NoAskDuration.value rejects unsupported duration and overflow");
        boolean rejectedOverflow = false;
        try { NoAskDuration.value(60, Long.MAX_VALUE - 1000L); } catch (ArithmeticException e) { rejectedOverflow = true; }
        check(rejectedOverflow, "NoAskDuration.value rejects signed long wrap");
        check(PageConsent.AUTHORITY_TTL_MS > 0 && PageConsent.AUTHORITY_TTL_MS <= 10 * 60_000L, "PageConsent authority TTL bounded");
        check(PageConsent.PROMPT_RESUME_WINDOW_MS > 0 && PageConsent.PROMPT_RESUME_WINDOW_MS <= 10_000L, "PageConsent prompt resume window bounded");

        // 3. ShizukuKeepalive bounded probe constants, backoff & state gating (v0.7.20 hotfix)
        check(ShizukuKeepalive.PREPARE_NSD_MS <= 4_000 && ShizukuKeepalive.PREPARE_NSD_MAX <= 3, "bounded NSD prepare");
        check(ShizukuKeepalive.PREPARE_PROBE_SEC <= 8 && ShizukuKeepalive.PREPARE_CANDIDATE_MAX <= 3, "bounded loopback probe");
        check(ShizukuKeepalive.backoffDelayMs(1) == 30_000L, "backoff streak 1 = 30s");
        check(ShizukuKeepalive.backoffDelayMs(2) == 60_000L, "backoff streak 2 = 60s");
        check(ShizukuKeepalive.backoffDelayMs(3) == 120_000L, "backoff streak 3 = 120s");
        check(ShizukuKeepalive.backoffDelayMs(4) == 240_000L, "backoff streak 4 = 240s");
        check(ShizukuKeepalive.backoffDelayMs(5) == 300_000L && ShizukuKeepalive.backoffDelayMs(9) == 300_000L, "backoff capped at 300s");
        check("unauthorized".equals(ShizukuKeepalive.classifyTransportFailure("failed to authenticate to 127.0.0.1:5555")), "classify auth failure");
        check("unauthorized".equals(ShizukuKeepalive.classifyTransportFailure("device unauthorized")), "classify unauthorized");
        check("unavailable".equals(ShizukuKeepalive.classifyTransportFailure("cannot connect")), "classify generic unavailable");
        check(ShizukuKeepalive.isAllowedState(30, false, true, true, true, true), "keepalive allowed on API 30+");
        check(!ShizukuKeepalive.isAllowedState(29, false, true, true, true, true), "keepalive blocked below API 30");
        check(!ShizukuKeepalive.isAllowedState(34, true, true, true, true, true), "keepalive blocked on Sui");
        check(!ShizukuKeepalive.isAllowedState(34, false, false, true, true, true), "keepalive blocked when toggle off");
        check(!ShizukuKeepalive.isAllowedState(34, false, true, true, false, true), "keepalive blocked without WSS");
        check(!ShizukuKeepalive.isAllowedState(34, false, true, true, true, false), "keepalive blocked without pairing");

        // 4. PageConsent permanent vs transient restore failure classification
        check(PageConsent.isPermanentRestoreFailure(true, new RuntimeException("parse")), "parse stage always permanent");
        check(PageConsent.isPermanentRestoreFailure(false, new InvalidKeySpecException("bad")), "InvalidKeySpecException permanent");
        check(!PageConsent.isPermanentRestoreFailure(false, new IOException("keystore busy")), "transient IO error not permanent");

        // 5. Priv gateway-peer gate + SettingsCoreClient & SettingsDeviceModels contracts
        for (String op : new String[] { "shz_adb_keepalive", "shz_split_settings" }) {
            check(Priv.requiresGatewayPeer(op), "Priv.requiresGatewayPeer(" + op + ")");
            check(Priv.hostOpGateError(op, false, true) != null, "non-gateway blocked for " + op);
            check(Priv.hostOpGateError(op, true, true) == null, "gateway allowed for " + op);
        }
        check(SettingsCoreClient.isAllowedPrivEndpoint("/api/app/shz_adb_keepalive"), "client allows shz_adb_keepalive");
        check(SettingsCoreClient.isAllowedPrivEndpoint("/api/app/shz_split_settings"), "client allows shz_split_settings");
        check(SettingsCoreClient.timeoutForPrivEndpoint("/api/app/shz_adb_keepalive") == 70_000, "shz_adb_keepalive timeout = 70s");

        PrivStatus st = SettingsDeviceModels.parsePrivStatus(
            "{\"state\":\"ok\",\"installed\":true,\"running\":true,\"granted\":true,\"wss\":true,\"paired\":true,"
            + "\"pairedBefore\":true,\"adbKeepalive\":true,\"adbKeepaliveState\":\"unauthorized\",\"adbKeepaliveSupported\":true,"
            + "\"splitPairing\":{\"supported\":true,\"sdk\":34,\"phase\":\"opening\",\"path\":\"fullscreen\",\"message\":\"opening\"}}");
        check(st.adbKeepalive() && "unauthorized".equals(st.adbKeepaliveState()) && st.adbKeepaliveSupported(), "PrivStatus parses adbKeepalive");
        check(st.adbKeepaliveNeedsRepair(), "adbKeepaliveNeedsRepair true on unauthorized");
        check(st.splitPairing().canSplit() && "opening".equals(st.splitPairing().phase()), "PrivStatus parses splitPairing");
        check("本机 ADB 通道已就绪".equals(SettingsDeviceModels.adbKeepaliveStateLabelKey("ready")), "adbKeepalive ready label");
        check("系统正在使用另一个 ADB 端口。".equals(SettingsDeviceModels.adbKeepaliveStateLabelKey("conflict")), "adbKeepalive conflict label");

        System.out.println("PASS ShizukuUpgradeTest (" + checks + " checks)");
    }
}
