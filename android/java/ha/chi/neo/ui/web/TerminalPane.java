package ha.chi.neo.ui.web;

import android.app.Dialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;

import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.TerminalCanvasLifecycle;
import ha.chi.neo.ui.net.TerminalGatewayClient;
import ha.chi.neo.ui.net.TerminalGatewayClient.Session;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.UiCopy;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One lazily mounted terminal surface. Hiding it never ends a gateway PTY. */
public final class TerminalPane extends FrameLayout implements TerminalCanvas.Listener {
    private static final int MAX_SESSIONS = 8;
    private static final long LOAD_TIMEOUT = 12000;

    @FunctionalInterface private interface Work { void run() throws IOException; }
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final TerminalGatewayClient gateway;
    private final TerminalPaneChrome chrome;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(12), r -> new Thread(r, "native-terminal-requests"));
    private final Map<String, Session> sessions = new LinkedHashMap<>();
    private final TerminalCanvasLifecycle lifecycle = new TerminalCanvasLifecycle();
    private final Runnable onVisibilityChanged;
    private final Runnable loadingTimeout = this::onLoadTimeout;
    private Runnable delayedReleaseTask;
    private NativeTheme theme;
    private TerminalCanvas canvas;
    private Dialog confirm;
    private boolean busy, initialized, refreshOnReturn;
    private String selected = "", pendingCwd = "", pendingLogin = "";
    private long lastInputWarning;

    public TerminalPane(Context context, NativeTheme theme, Runnable onVisibilityChanged) {
        super(context);
        this.theme = theme;
        this.onVisibilityChanged = onVisibilityChanged;
        gateway = new TerminalGatewayClient(context);
        chrome = new TerminalPaneChrome(context, () -> hide(false), this::retry,
            this::openTextView, this::create, this::select, this::confirmFinish);
        addView(chrome, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        setClickable(true);
        setVisibility(GONE);
        applyTheme(theme);
        updateControls();
    }

    public static int clampFontSize(int size) { return TerminalCanvas.clampFontSize(size); }
    public static int parseFontSize(String raw) { return TerminalCanvas.parseFontSize(raw); }
    public static int maxCopyChars() { return TerminalCanvas.MAX_COPY_CHARS; }
    public static String copyToastMessage(boolean selected, boolean lineCut, boolean charCut) { return TerminalCanvas.copyToastMessage(selected, lineCut, charCut); }

    public boolean isOpen() { return lifecycle.isVisible(); }
    public void focusHeader() { if (!hasFocus()) chrome.requestBarFocus(); }

    public void show(boolean modal) { show(modal, "", ""); }

    public void show(boolean modal, String cwd) { show(modal, cwd, ""); }

    public void show(boolean modal, String cwd, String login) {
        if (lifecycle.isDestroyed()) return;
        if (cwd != null && cwd.startsWith("/")) pendingCwd = cwd;
        String safeLogin = login == null ? "" : login.trim();
        if (!safeLogin.isEmpty()) pendingLogin = safeLogin;
        TerminalCanvasLifecycle.ShowPlan plan = lifecycle.onShow();
        if (!plan.newlyVisible()) {
            if ((!pendingCwd.isEmpty() || !pendingLogin.isEmpty()) && inForeground() && readyNow() && !busy) create();
            return;
        }
        if (plan.cancelPendingRelease()) cancelDelayedRelease();
        setVisibility(VISIBLE);
        onVisibilityChanged.run();
        if (modal) focusHeader();
        if (plan.needMount() || canvas == null) mount();
        resumeCanvas();
    }

    private void resumeCanvas() {
        if (!inForeground()) return;
        canvas.setActive(true);
        if (!readyNow()) waitForPage();
        else if (!busy) refresh(!initialized);
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (!lifecycle.isVisible() || lifecycle.isDestroyed()) return;
        if (visibility == VISIBLE) {
            if (canvas == null) mount();
            resumeCanvas();
        } else {
            lifecycle.onWindowHiddenWhileVisible();
            refreshOnReturn = true;
            ui.removeCallbacks(loadingTimeout);
            if (canvas != null) canvas.setActive(false);
        }
    }

    private boolean inForeground() { return lifecycle.isVisible() && getWindowVisibility() == VISIBLE; }

    /** When releaseView is true the next open uses the gateway replay, not the local scrollback. */
    public void hide(boolean releaseView) {
        TerminalCanvasLifecycle.HidePlan plan = lifecycle.onHide(releaseView);
        if (!plan.changed()) return;
        if (plan.cancelPendingRelease()) cancelDelayedRelease();
        ui.removeCallbacks(loadingTimeout);
        dismissConfirm();
        if (hasFocus()) {
            InputMethodManager ime = getContext().getSystemService(InputMethodManager.class);
            if (ime != null && getWindowToken() != null) ime.hideSoftInputFromWindow(getWindowToken(), 0);
        }
        if (canvas != null) canvas.setActive(false);
        setVisibility(GONE);
        if (plan.unmountNow()) unmount();
        else if (plan.scheduleDelayedRelease()) scheduleDelayedRelease(plan.releaseGeneration());
        onVisibilityChanged.run();
    }

    /** 幂等卸载隐藏态 WebView 画布（绝不终止或干扰网关后台 PTY 会话；终端可见时安全空转）。 */
    public void releaseHiddenCanvas() {
        TerminalCanvasLifecycle.ReleasePlan plan = lifecycle.releaseHiddenCanvas();
        if (plan.cancelPendingRelease()) cancelDelayedRelease();
        if (plan.unmountNow()) unmount();
    }

    private void scheduleDelayedRelease(long generation) {
        cancelDelayedRelease();
        Runnable task = () -> {
            delayedReleaseTask = null;
            if (lifecycle.onDelayedReleaseTimeout(generation).unmountNow()) unmount();
        };
        delayedReleaseTask = task;
        ui.postDelayed(task, TerminalCanvasLifecycle.HIDDEN_RELEASE_DELAY_MS);
    }

    private void cancelDelayedRelease() {
        if (delayedReleaseTask != null) {
            ui.removeCallbacks(delayedReleaseTask);
            delayedReleaseTask = null;
        }
    }

    public void destroy() {
        lifecycle.onDestroy();
        cancelDelayedRelease();
        dismissConfirm();
        ui.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        unmount();
    }

    public void applyTheme(NativeTheme next) {
        theme = next;
        setBackgroundColor(theme.bg);
        chrome.applyTheme(theme);
        if (canvas != null) canvas.theme(theme);
    }

    private boolean readyNow() { return canvas != null && canvas.isReady(); }

    private void mount() {
        canvas = new TerminalCanvas(getContext(), gateway, ui, this);
        chrome.body().addView(canvas.view(), new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        lifecycle.onCanvasMounted();
        canvas.start(theme.bg);
    }

    private void unmount() {
        if (canvas == null) {
            lifecycle.onCanvasUnmounted();
            return;
        }
        canvas.destroy();
        chrome.body().removeView(canvas.view());
        canvas = null;
        lifecycle.onCanvasUnmounted();
    }

    private void waitForPage() {
        chrome.status(UiCopy.loading(), false);
        ui.removeCallbacks(loadingTimeout);
        ui.postDelayed(loadingTimeout, LOAD_TIMEOUT);
    }

    private void onLoadTimeout() { if (!readyNow() && lifecycle.isVisible()) failed(); }
    @Override public void ready() { ui.removeCallbacks(loadingTimeout); canvas.theme(theme); if (inForeground() && !busy) refresh(!initialized); }
    @Override public void failed() { ui.removeCallbacks(loadingTimeout); unmount(); if (lifecycle.isVisible()) showProblem("终端组件未能加载"); }

    private void retry() {
        if (!inForeground() || busy) return;
        if (!readyNow()) { unmount(); mount(); }
        resumeCanvas();
    }

    private void openTextView() {
        if (inForeground() && readyNow() && !selected.isEmpty()) canvas.openTextView();
    }

    private void refresh(boolean allowCreate) {
        if (!inForeground() || !readyNow() || busy) return;
        refreshOnReturn = false;
        long generation = lifecycle.visibilityGeneration();
        beginWork();
        submit(() -> {
            var result = gateway.list();
            ui.post(() -> {
                if (lifecycle.isDestroyed()) return;
                busy = false;
                selected = TerminalPaneSessions.reconcile(
                    sessions, result.sessions(), lifecycle.consumeDisposedOnHide(), MAX_SESSIONS, canvas, selected);
                if (!inForeground() || !readyNow()) return;
                if (generation != lifecycle.visibilityGeneration()) { refresh(allowCreate); return; }
                boolean hasLive = sessions.values().stream().anyMatch(Session::alive);
                if (!result.available() && sessions.isEmpty()) showProblem("网关没有可用的终端程序");
                else if (!pendingCwd.isEmpty() || !pendingLogin.isEmpty() || (!hasLive && allowCreate && !initialized)) create();
                else { initialized = true; showSelection(); }
            });
        }, "终端连接失败");
    }

    private void create() {
        if (!inForeground() || !readyNow() || busy) return;
        if (sessions.values().stream().filter(Session::alive).count() >= MAX_SESSIONS) {
            showProblem("打开的终端已达上限");
            return;
        }
        initialized = true;
        String cwd = pendingCwd, login = pendingLogin;
        pendingCwd = "";
        pendingLogin = "";
        beginWork();
        submit(() -> {
            Session created = gateway.create(80, 24, cwd, login);
            ui.post(() -> {
                if (lifecycle.isDestroyed()) return;
                busy = false;
                sessions.put(created.id(), created);
                selected = created.id();
                TerminalPaneSessions.trimTabs(sessions, selected, MAX_SESSIONS, canvas);
                completeSelection();
            });
        }, "新建终端失败");
    }

    private void select(String id) {
        if (!lifecycle.isVisible() || busy || !sessions.containsKey(id) || selected.equals(id)) return;
        selected = id;
        showSelection();
    }

    private void completeSelection() {
        if (!inForeground() || !readyNow()) return;
        if (refreshOnReturn) refresh(false);
        else showSelection();
    }

    private void showSelection() {
        updateControls();
        chrome.status(selected.isEmpty() ? NativeTheme.t("没有打开的终端") : UiCopy.loading(), false);
        Session cur = sessions.get(selected);
        if (readyNow()) canvas.show(cur, cur != null && cur.alive());
    }

    @Override public void exited(TerminalCanvas.Binding binding) { markExited(binding.id()); }
    @Override public void outputState(TerminalOutput.State state) {
        if (busy || !inForeground()) return;
        switch (state) {
            case CONNECTED -> chrome.streamStatus("");
            case WAITING -> chrome.streamStatus(NativeTheme.t("终端正在重连…"));
            case FAILED -> showProblem("终端输出未能加载");
            case MISSING -> { /* The canvas reports a definitive exit separately. */ }
        }
    }
    @Override public void inputLost() { if (!lifecycle.isDestroyed()) warnInput(); }
    @Override public void message(TerminalCanvas.Binding binding, String type, Map<String, Object> data) {
        if (lifecycle.isDestroyed()) return;
        if (!inForeground()) {
            if ("input".equals(type) || "inputLost".equals(type)) warnInput();
            return;
        }
        switch (type) {
            case "input" -> { if (binding.writable()) sendInput(binding, MiniJson.str(data, "text", "")); }
            case "inputLost" -> warnInput();
            case "resize" -> {
                if (binding.writable()) resize(binding, MiniJson.numInt(data, "cols", 0), MiniJson.numInt(data, "rows", 0));
            }
            case "copy" -> canvas.copy(MiniJson.str(data, "text", ""),
                MiniJson.bool(data, "selected", false),
                MiniJson.bool(data, "cut", false),
                MiniJson.bool(data, "charCut", false));
            case "paste" -> { if (binding.writable() && binding.scope().isOpen()) canvas.paste(binding); }
            case "pasteTooLong" -> chrome.toast(NativeTheme.t("终端粘贴内容过长"));
            default -> { /* A tool cannot choose a destination, send HTTP headers or invoke other host capabilities. */ }
        }
    }

    private void sendInput(TerminalCanvas.Binding binding, String input) {
        Session session = sessions.get(binding.id());
        if (input.isEmpty()) return;
        if (session == null || !session.alive() || !binding.scope().isOpen()) { warnInput(); return; }
        try {
            worker.execute(() -> {
                if (!binding.scope().isOpen()) {
                    ui.post(() -> { if (!lifecycle.isDestroyed()) warnInput(); });
                    return;
                }
                try { gateway.send(binding.id(), input); }
                catch (IOException error) {
                    ui.post(() -> {
                        if (lifecycle.isDestroyed()) return;
                        if (error instanceof TerminalGatewayClient.Failure rejected && rejected.status == 404) {
                            if (canvas != null) canvas.unavailable(binding);
                        }
                        warnInput();
                    });
                }
            });
        } catch (RejectedExecutionException full) { warnInput(); }
    }

    private void warnInput() {
        long now = SystemClock.elapsedRealtime();
        if (lastInputWarning > 0 && now - lastInputWarning < 1200) return;
        lastInputWarning = now;
        chrome.toast(NativeTheme.t("未确认终端收到输入，不会自动重发"));
    }

    private void resize(TerminalCanvas.Binding binding, int cols, int rows) {
        if (cols < 20 || rows < 5) return;
        try {
            worker.execute(() -> {
                if (binding.scope().isOpen()) {
                    try { gateway.resize(binding.id(), cols, rows); }
                    catch (IOException error) { /* The next reconnect or viewport change resends geometry. */ }
                }
            });
        } catch (RejectedExecutionException full) { /* An input backlog must not grow to fit resize requests. */ }
    }

    private void markExited(String id) {
        Session old = sessions.get(id);
        if (old != null) sessions.put(id, old.ended());
        if (!busy && selected.equals(id)) chrome.streamStatus(NativeTheme.t("终端进程已退出"));
        if (lifecycle.isVisible()) updateControls();
    }

    private void confirmFinish(String id) {
        if (!lifecycle.isVisible() || busy || id == null || id.isEmpty() || confirm != null) return;
        Session session = sessions.get(id);
        if (session == null) return;
        if (!session.alive()) { finish(session.id()); return; }
        if (hasFocus()) {
            InputMethodManager ime = getContext().getSystemService(InputMethodManager.class);
            if (ime != null && getWindowToken() != null) ime.hideSoftInputFromWindow(getWindowToken(), 0);
        }
        Dialog dialog = ThemeCompactDialog.showConfirm(
            getContext(), theme,
            NativeTheme.t("结束终端"),
            NativeTheme.t("关闭这个终端？里面正在跑的程序会被结束。"),
            NativeTheme.t("结束终端"), true,
            () -> finish(session.id()));
        if (dialog == null) return;
        confirm = dialog;
        dialog.setOnDismissListener(d -> { if (confirm == dialog) confirm = null; });
    }

    private void dismissConfirm() { Dialog d = confirm; confirm = null; ThemeDialogControls.safeDismiss(d); }

    private void finish(String id) {
        if (!lifecycle.isVisible() || busy || !sessions.containsKey(id)) return;
        if (id.equals(selected) && canvas != null) canvas.show(null, false);
        beginWork();
        submit(() -> {
            try { gateway.finish(id); }
            catch (TerminalGatewayClient.Failure missing) { if (missing.status != 404) throw missing; }
            ui.post(() -> {
                if (lifecycle.isDestroyed()) return;
                busy = false;
                sessions.remove(id);
                if (canvas != null) canvas.dismiss(id);
                if (id.equals(selected)) selected = "";
                selected = TerminalPaneSessions.chooseSelection(sessions, selected);
                if (selected.isEmpty()) hide(false);
                else completeSelection();
            });
        }, "结束终端失败");
    }

    private void beginWork() {
        busy = true;
        chrome.status(UiCopy.loading(), false);
        updateControls();
    }

    private void submit(Work work, String failure) {
        try {
            worker.execute(() -> {
                try { work.run(); }
                catch (IOException error) { ui.post(() -> workFailed(failure)); }
            });
        } catch (RejectedExecutionException full) { workFailed(failure); }
    }

    private void workFailed(String failure) {
        if (lifecycle.isDestroyed()) return;
        busy = false;
        if (inForeground()) {
            if (refreshOnReturn && readyNow()) refresh(false);
            else {
                if (readyNow()) showSelection();
                showProblem(failure);
            }
        }
    }

    private void showProblem(String key) {
        chrome.status(NativeTheme.t(key), true);
        updateControls();
    }

    private void updateControls() {
        chrome.sessions(List.copyOf(sessions.values()), selected, readyNow() && !busy);
    }
}
