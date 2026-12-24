package com.local.droidhand;

import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 文本输入统一编排流程（R-140）：
 * - 内聚三层结构化输入管线（Tier 1 {@code ACTION_SET_TEXT} -> Tier 2 隐形 IME 有序输入 ->
 *   Tier 3 敏感剪贴板 + {@code ACTION_PASTE}）与盲输入 {@code blindInput}；
 * - 强制安全与密码框前置/焦点后复检，明确拒绝后零后续动作；
 * - 保障本轮新申请的 IME 租约在拒绝/失败/异常路径上立即释放恢复，以及副屏剪贴板
 *   {@code VSCREEN_CLIPBOARD_SEQ} 序号保护的延时还原/清理不漏；
 * - 仅通过注入的 {@link Hooks} 协作，不持有 {@link DroidAccessibilityService} 单例，
 *   不接管手势锁、截图回调或后台线程池生命周期。
 */
final class TextInputFlow {

    static final int MAX_INPUT_CHARS = 16000;
    private static final AtomicLong VSCREEN_CLIPBOARD_SEQ = new AtomicLong(0L);

    interface ImeClient {
        boolean hasInputConnection();

        JSONObject commitText(String text, boolean clearFirst, boolean submit, int imeAction);
    }

    @FunctionalInterface
    interface WorkerTask<T> {
        T run(TraversalGuard guard) throws Exception;
    }

    @FunctionalInterface
    interface Clock {
        long nowMs();
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    @FunctionalInterface
    interface ImeCommitSettler {
        boolean waitAfterImeCommit(int display, long preFrameSeq, long preEventAt, boolean submit);
    }

    interface Hooks {
        JSONObject guardActionSafety(int display, int x, int y);

        JSONObject guardPasswordSafety(int display, int x, int y, String filter, boolean raw);

        JSONObject tapMain(int x, int y) throws Exception;

        JSONObject coreInput(int display, JSONObject payload) throws Exception;

        boolean waitForFocus(long timeoutMs);

        <T> T runA11y(WorkerTask<T> task, TraversalGuard guard, long timeoutMs) throws Exception;

        JSONObject setTextInSnapshot(int display, String text, int px, int py,
                                     String filter, boolean raw, boolean clear,
                                     boolean submit, boolean restoreClipboard,
                                     boolean allowClipboardFallback,
                                     TraversalGuard guard) throws Exception;

        boolean focusEditableInSnapshot(int display, int px, int py,
                                        String filter, boolean raw,
                                        TraversalGuard guard) throws Exception;

        JSONObject mapA11yException(Throwable t);

        boolean isImeSelectedAndConnected();

        boolean isImeConnected();

        JSONObject acquireLease(long leaseMs);

        void releaseImeLease();

        ImeClient getImeClient();

        long currentFrameSeq(int display);

        long lastAnyEventAtMs();

        JSONObject clipboardGet() throws Exception;

        JSONObject clipboardSet(String text, boolean sensitive) throws Exception;

        void scheduleDelayed(Runnable task, long delayMs);
    }

    private final Hooks hooks;
    private final ImeCommitSettler imeCommitSettler;
    private final Clock clock;
    private final Sleeper sleeper;

    TextInputFlow(Hooks hooks, ImeCommitSettler imeCommitSettler) {
        this(hooks, imeCommitSettler, SystemClock::elapsedRealtime, null);
    }

    TextInputFlow(Hooks hooks, ImeCommitSettler imeCommitSettler, Clock clock, Sleeper sleeper) {
        this.hooks = hooks;
        this.imeCommitSettler = imeCommitSettler;
        this.clock = clock != null ? clock : SystemClock::elapsedRealtime;
        this.sleeper = sleeper;
    }

    JSONObject inputText(String value, int x, int y, boolean tapFirst,
                         String packageFilter, boolean raw, int display,
                         boolean clear, boolean submit, boolean imeLease,
                         boolean restoreClipboard) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        final String text = value == null ? "" : value;
        if (text.length() > MAX_INPUT_CHARS) {
            return Json.error("text_too_long");
        }
        final int targetDisplay = Math.max(0, display);
        final String filter = packageFilter == null ? "" : packageFilter.trim();
        final boolean rawMode = raw;
        final int px = (x >= 0 && y >= 0) ? x : -1;
        final int py = (x >= 0 && y >= 0) ? y : -1;

        JSONObject preRefusal = checkPreInputSafety(
                targetDisplay, tapFirst ? px : -1, tapFirst ? py : -1, px, py, filter, rawMode);
        if (preRefusal != null) {
            return preRefusal;
        }

        if (tapFirst && targetDisplay <= 0 && px >= 0 && py >= 0) {
            JSONObject tapped = hooks.tapMain(px, py);
            if (tapped == null || !tapped.optBoolean("ok")) {
                return tapped != null ? tapped : Json.error("tap_failed");
            }
            hooks.waitForFocus(350L);
        }

        // Tier 1: ACTION_SET_TEXT（先不走剪贴板兜底，以便 Tier 2 IME 优先接入）
        final TraversalGuard tier1Guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                rawMode ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                        : TraversalGuard.DEFAULT_MAX_VISITED,
                9500L);
        JSONObject tier1;
        try {
            tier1 = hooks.runA11y(
                    g -> hooks.setTextInSnapshot(targetDisplay, text, px, py, filter, rawMode,
                            clear, submit, restoreClipboard, false, g),
                    tier1Guard, 10000L);
        } catch (Throwable t) {
            JSONObject mapped = hooks.mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        }

        String tier1Err = tier1.optString("error", "");
        if (isTerminalTier1Error(tier1Err)) {
            return tier1;
        }
        if (tier1.optBoolean("ok", false)) {
            maybeSubmitWithEnterFallback(tier1, targetDisplay, submit);
            WindowCollector.invalidateRequestScope();
            return tier1;
        }

        // Tier 2: DroidHandImeService（严格按 "switch IME -> tap/focus -> commitText" 顺序）
        if (imeLease) {
            JSONObject tier2 = tryImeInputOrdered(
                    text, px, py, targetDisplay, filter, rawMode, clear, submit);
            if (tier2 != null) {
                String t2Err = tier2.optString("error", "");
                if (isTerminalTier2Error(t2Err) || tier2.optBoolean("ok", false)) {
                    if (tier2.optBoolean("ok", false)) {
                        tier2.put("display", targetDisplay);
                        WindowCollector.invalidateRequestScope();
                    }
                    return tier2;
                }
            }
        }

        // Tier 3: 敏感剪贴板 + ACTION_PASTE（含 backup/restore，独立分配全新 TraversalGuard）
        if (!"no_editable_field".equals(tier1Err)) {
            final TraversalGuard tier3Guard = TraversalGuard.withTimeout(
                    TraversalGuard.DEFAULT_MAX_DEPTH,
                    rawMode ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                            : TraversalGuard.DEFAULT_MAX_VISITED,
                    9500L);
            JSONObject tier3;
            try {
                tier3 = hooks.runA11y(g -> {
                    return hooks.setTextInSnapshot(targetDisplay, text, px, py, filter, rawMode,
                            clear, submit, restoreClipboard, true, g);
                }, tier3Guard, 10000L);
            } catch (Throwable t) {
                JSONObject mapped = hooks.mapA11yException(t);
                if (mapped != null) {
                    return mapped;
                }
                throw t;
            }
            maybeSubmitWithEnterFallback(tier3, targetDisplay, submit);
            WindowCollector.invalidateRequestScope();
            return tier3;
        }

        return tier1;
    }

    /** 严格执行 Tier 2 顺序：1. 切换 IME 租约 -> 2. 点击/聚焦输入框 -> 3. 焦点后复检 -> 4. commitText。 */
    JSONObject tryImeInputOrdered(String text, int px, int py, int display,
                                  String filter, boolean rawMode,
                                  boolean clear, boolean submit) {
        boolean acquiredLease = false;
        boolean committedOk = false;
        try {
            // 1. Switch IME（若尚未切至 DroidHandImeService，申请 8s 租约）
            if (!hooks.isImeSelectedAndConnected()) {
                JSONObject lease = hooks.acquireLease(
                        DroidHandImeService.ImeLeaseManager.DEFAULT_LEASE_MS);
                if (lease == null || !lease.optBoolean("ok", false)) {
                    return null;
                }
                acquiredLease = true;
                long waitBindDeadline = clock.nowMs() + 700L;
                while (!hooks.isImeConnected() && clock.nowMs() < waitBindDeadline) {
                    if (!sleepQuietly(35L)) {
                        return null;
                    }
                }
            }
            ImeClient ime = hooks.getImeClient();
            if (ime == null) {
                return null;
            }

            // 2. Tap / Focus 目标输入框，触发 Android 将新 IME 绑定到 InputConnection
            if (px >= 0 && py >= 0) {
                JSONObject pwdSafety = hooks.guardPasswordSafety(display, px, py, filter, rawMode);
                if (pwdSafety != null) {
                    return pwdSafety;
                }
                if (display > 0) {
                    JSONObject tapPayload = new JSONObject();
                    tapPayload.put("action", "tap");
                    tapPayload.put("x", px);
                    tapPayload.put("y", py);
                    hooks.coreInput(display, tapPayload);
                } else {
                    hooks.tapMain(px, py);
                }
                hooks.waitForFocus(450L);
            } else {
                TraversalGuard guard = TraversalGuard.withTimeout(
                        TraversalGuard.DEFAULT_MAX_DEPTH,
                        TraversalGuard.DEFAULT_MAX_VISITED, 2500L);
                hooks.runA11y(g -> hooks.focusEditableInSnapshot(
                        display, px, py, filter, rawMode, g), guard, 3000L);
                hooks.waitForFocus(300L);
            }

            long icDeadline = clock.nowMs() + 300L;
            while (!ime.hasInputConnection() && clock.nowMs() < icDeadline) {
                if (!sleepQuietly(30L)) {
                    break;
                }
            }

            // 焦点变化保护：点击/聚焦之后再次核查当前窗口与目标坐标，防落入受保护包或密码框
            JSONObject postSafety = hooks.guardActionSafety(display, px, py);
            if (postSafety != null) {
                return postSafety;
            }
            if (px >= 0 && py >= 0) {
                JSONObject postPwd = hooks.guardPasswordSafety(display, px, py, filter, rawMode);
                if (postPwd != null) {
                    return postPwd;
                }
            }

            // 3. Commit text via in-process DroidHandImeService（内部自带密码 inputType 与受保护包拦截）
            // 在 commitText 之前记录 frameSeq / event 时间戳，确保后续 observation 等待新文本渲染落地
            long preCommitFrameSeq = display > 0 ? hooks.currentFrameSeq(display) : 0L;
            long preCommitEventAt = display == 0 ? hooks.lastAnyEventAtMs() : 0L;
            JSONObject committed = ime.commitText(text, clear, submit, 0);
            if (committed != null && committed.optBoolean("ok", false)) {
                committedOk = true;
                if (clear || submit || (text != null && !text.isEmpty())) {
                    boolean settled = imeCommitSettler.waitAfterImeCommit(
                            display, preCommitFrameSeq, preCommitEventAt, submit);
                    Json.put(committed, "post_commit_settled", settled);
                }
            }
            return committed;
        } catch (Throwable ignored) {
            // Tier 2 IME 管线异常时降级返回 null，交由上层按策略回退或报错，并在 finally 归还租约
            return null;
        } finally {
            if (acquiredLease && !committedOk) {
                try {
                    hooks.releaseImeLease();
                } catch (Throwable ignored) {
                    // 清理型忽略：释放失败由 ImeLeaseManager 本地守护定时器兜底恢复
                }
            }
        }
    }

    JSONObject blindInput(String text, int x, int y, boolean tapFirst,
                          boolean submit, boolean restoreClipboard, int display)
            throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        String value = text == null ? "" : text;
        if (ClipboardHelper.isTooLarge(value)) {
            return Json.error("clipboard_too_large");
        }
        int targetDisplay = Math.max(0, display);
        int px = (x >= 0 && y >= 0) ? x : -1;
        int py = (x >= 0 && y >= 0) ? y : -1;

        JSONObject preRefusal = checkPreInputSafety(
                targetDisplay, tapFirst ? px : -1, tapFirst ? py : -1, px, py, "", false);
        if (preRefusal != null) {
            return preRefusal;
        }

        if (targetDisplay == 0) {
            // 主屏优先尝试隐形 IME（switch IME -> tap -> commitText），不可用则返回 priv_required 供 CLI 回退。
            JSONObject imeRes = tryImeInputOrdered(value, px, py, 0, "", false, false, submit);
            if (imeRes != null && (imeRes.optBoolean("ok", false)
                    || isTerminalBlindImeError(imeRes.optString("error", "")))) {
                WindowCollector.invalidateRequestScope();
                return imeRes;
            }
            return Json.error("priv_required");
        }

        // 副屏盲输入：tap -> waitForFocus -> 焦点后复检 -> 剪贴板备份 -> 写入敏感剪贴板 -> paste -> 延时恢复/清理
        if (tapFirst && px >= 0 && py >= 0) {
            JSONObject tapPayload = new JSONObject();
            tapPayload.put("action", "tap");
            tapPayload.put("x", px);
            tapPayload.put("y", py);
            JSONObject tapped = hooks.coreInput(targetDisplay, tapPayload);
            if (tapped == null || !tapped.optBoolean("ok", false)) {
                return tapped != null ? tapped : Json.error("core_unreachable");
            }
            hooks.waitForFocus(450L);
        }

        JSONObject postRefusal = checkPreInputSafety(
                targetDisplay, px, py, px, py, "", false);
        if (postRefusal != null) {
            return postRefusal;
        }

        String backupText = null;
        boolean backupSensitive = false;
        boolean hasBackup = false;
        if (restoreClipboard) {
            try {
                JSONObject prev = hooks.clipboardGet();
                if (prev != null && prev.optBoolean("ok", false)) {
                    backupText = prev.optString("text", "");
                    backupSensitive = prev.optBoolean("sensitive", false);
                    hasBackup = true;
                }
            } catch (Throwable ignored) {
                // 读取原剪贴板失败时退化为延时清空，避免阻塞合法盲输入
            }
        }

        final long clipSeq = VSCREEN_CLIPBOARD_SEQ.incrementAndGet();
        JSONObject clipSet = hooks.clipboardSet(value, true);
        if (clipSet == null || !clipSet.optBoolean("ok", false)) {
            return clipSet != null ? clipSet : Json.error("clipboard_write_failed");
        }

        JSONObject pastePayload = new JSONObject();
        pastePayload.put("action", "key");
        pastePayload.put("key", "paste");
        JSONObject pasted = hooks.coreInput(targetDisplay, pastePayload);

        boolean submitted = false;
        if (pasted != null && pasted.optBoolean("ok", false) && submit) {
            submitted = tryEnterKeyFallback(targetDisplay);
        }

        final boolean shouldRestore = hasBackup;
        final String prevText = backupText;
        final boolean prevSens = backupSensitive;
        hooks.scheduleDelayed(() -> {
            if (VSCREEN_CLIPBOARD_SEQ.get() != clipSeq) {
                return;
            }
            try {
                if (shouldRestore) {
                    hooks.clipboardSet(prevText, prevSens);
                } else {
                    hooks.clipboardSet("", false);
                }
            } catch (Throwable ignored) {
                // 延时剪贴板清理/恢复失败时静默降级，避免崩溃主线程
            }
        }, ClipboardHelper.DEFAULT_CLEAR_DELAY_MS);

        WindowCollector.invalidateRequestScope();
        if (pasted == null) {
            return Json.error("core_unreachable");
        }
        pasted.put("method", "blind_paste_core");
        pasted.put("chars", value.length());
        pasted.put("display", targetDisplay);
        pasted.put("clipboard_restore_scheduled", true);
        if (submit) {
            pasted.put("submitted", submitted);
        }
        return pasted;
    }

    private JSONObject checkPreInputSafety(int display, int actionX, int actionY,
                                           int pwdX, int pwdY, String filter, boolean raw) {
        JSONObject safety = hooks.guardActionSafety(display, actionX, actionY);
        if (safety != null) {
            return safety;
        }
        if (pwdX >= 0 && pwdY >= 0) {
            return hooks.guardPasswordSafety(display, pwdX, pwdY, filter, raw);
        }
        return null;
    }

    private void maybeSubmitWithEnterFallback(JSONObject result, int targetDisplay, boolean submit)
            throws JSONException {
        if (result != null && result.optBoolean("ok", false)
                && submit && !result.optBoolean("submitted", false)) {
            boolean fallbackEnter = tryEnterKeyFallback(targetDisplay);
            result.put("submitted", fallbackEnter);
            if (fallbackEnter) {
                result.put("submit_method", "vscreen_enter_key");
            }
        }
    }

    private boolean tryEnterKeyFallback(int display) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("action", "key");
            payload.put("key", "enter");
            JSONObject res = hooks.coreInput(Math.max(0, display), payload);
            return res != null && res.optBoolean("ok", false);
        } catch (Throwable ignored) {
            // 核心 Enter 键兜底失败时返回 false，由调用方如实上报 submitted=false
            return false;
        }
    }

    private boolean sleepQuietly(long millis) {
        try {
            if (sleeper != null) {
                sleeper.sleep(millis);
            } else {
                Thread.sleep(millis);
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean isTerminalTier1Error(String err) {
        return "protected_package_blocked".equals(err)
                || "password_field_refused".equals(err)
                || "field_disabled".equals(err);
    }

    private static boolean isTerminalTier2Error(String err) {
        return "protected_package_blocked".equals(err)
                || "password_field_blocked".equals(err)
                || "password_field_refused".equals(err)
                || "kill_switch_active".equals(err);
    }

    private static boolean isTerminalBlindImeError(String err) {
        return "protected_package_blocked".equals(err)
                || "password_field_blocked".equals(err)
                || "password_field_refused".equals(err)
                || "kill_switch_active".equals(err);
    }
}
