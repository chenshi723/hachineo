package ha.chi.neo;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * 通用悬浮胶囊兜底（无系统灵动岛或 Android 16 以下设备可选开启）：
 *   - 触摸完全穿透（FLAG_NOT_TOUCHABLE + alpha 限制在系统最大遮挡透明度以内），不挡下方任何操作；
 *   - 应用在前台、锁屏或息屏时自动隐藏；
 *   - 底部按清单进度绘分段进度条，右侧显示实时计时。
 */
final class WorkIslandOverlay {
    private static final String TAG = "HachiNeo";

    private final Context ctx;
    private final WindowManager wm;
    private final PowerManager power;
    private final KeyguardManager keyguard;
    private final Handler main = new Handler(Looper.getMainLooper());
    private CapsuleView view;

    private WindowManager.LayoutParams params;
    private boolean attached;
    private boolean screenListening;
    private boolean hasContent;
    private boolean foreground;
    private float yRatio = 0.02f;
    private float opacity = 0.78f;
    private String pendingTitle = "";
    private String pendingText = "";
    private long pendingSince;
    private boolean pendingDone;
    private String pendingState = "working";
    private int pendingAccent = WorkIsland.COLOR_WORKING;
    private int pendingTodoDone;
    private int pendingTodoTotal;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!shouldShow() || view == null || view.done || view.error) return;
            view.invalidate();
            main.postDelayed(this, 1000L);
        }
    };

    private final Runnable autoHide = () -> {
        hasContent = false;
        main.removeCallbacks(ticker);
        detach();
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            main.post(WorkIslandOverlay.this::syncVisibility);
        }
    };

    WorkIslandOverlay(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.wm = this.ctx.getSystemService(WindowManager.class);
        this.power = this.ctx.getSystemService(PowerManager.class);
        this.keyguard = this.ctx.getSystemService(KeyguardManager.class);
    }

    /** 纯 JVM 可测：兼容两参签名（默认无系统实况通知激活）。 */
    static boolean shouldUseOverlay(boolean overlayEnabled, boolean canDrawOverlays) {
        return shouldUseOverlay(false, overlayEnabled, canDrawOverlays);
    }

    /** 纯 JVM 可测：仅当系统实况通知未激活、用户开启兜底且已授予悬浮窗权限时启用悬浮胶囊（杜绝 Android 16+/17 双岛同显）。 */
    static boolean shouldUseOverlay(boolean systemLiveActive, boolean overlayEnabled, boolean canDrawOverlays) {
        return !systemLiveActive && overlayEnabled && canDrawOverlays;
    }

    /** 纯 JVM 可测：纵向位置比例夹紧在 [0, 0.8]。 */
    static float clampY(float v) {
        if (Float.isNaN(v)) return 0.02f;
        return Math.max(0f, Math.min(0.8f, v));
    }

    /** 纯 JVM 可测：透明度夹紧在 [0.4, 0.8]。 */
    static float clampOpacity(float v) {
        if (Float.isNaN(v)) return 0.78f;
        return Math.max(0.4f, Math.min(0.8f, v));
    }

    /** 纯 JVM 可测：受系统最大遮挡透明度限制的最终窗口 alpha，严禁超过系统上限破坏触摸穿透。 */
    static float effectiveAlpha(float requestedOpacity, float maxSystemAlpha) {
        float sysCap = Float.isNaN(maxSystemAlpha) ? 0.8f : Math.max(0f, Math.min(0.8f, maxSystemAlpha));
        return Math.min(clampOpacity(requestedOpacity), sysCap);
    }

    /** 纯 JVM 可测：仅运行态（未完成且未出错）驱动 1 秒计时器与已用时显示。 */
    static boolean shouldTickElapsed(boolean done, String state) {
        return !done && !"error".equals(state);
    }

    /** 纯 JVM 可测：格式化胶囊右侧计时文本，完成或出错态一律返回空串。 */
    static String formatElapsed(boolean done, String state, long since, long nowMs) {
        if (!shouldTickElapsed(done, state) || since <= 0L) return "";
        long sec = Math.max(0L, (nowMs - since) / 1000L);
        return (sec / 60L) + ":" + ((sec % 60L) < 10L ? "0" : "") + (sec % 60L);
    }

    void setStyle(float yRatio, float opacity) {
        main.post(() -> {
            this.yRatio = clampY(yRatio);
            this.opacity = clampOpacity(opacity);
            if (attached) applyLayout();
        });
    }

    void setForeground(boolean fg) {
        main.post(() -> {
            if (this.foreground == fg) return;
            this.foreground = fg;
            syncVisibility();
        });
    }

    void update(String title, String text, long since, boolean done, String state, int accent, int todoDone, int todoTotal) {
        main.post(() -> {
            main.removeCallbacks(autoHide);
            if (!canDraw()) {
                hasContent = false;
                main.removeCallbacks(ticker);
                detach();
                return;
            }
            pendingTitle = title == null ? "" : title;
            pendingText = text == null ? "" : text;
            pendingSince = since;
            pendingDone = done;
            pendingState = state == null ? "working" : state;
            pendingAccent = accent;
            pendingTodoDone = todoDone;
            pendingTodoTotal = todoTotal;
            hasContent = true;
            if (view != null) {
                view.setContent(pendingTitle, pendingText, pendingSince, pendingDone, pendingState, pendingAccent, pendingTodoDone, pendingTodoTotal);
            }
            main.postDelayed(autoHide, done ? 8500L : 30 * 60_000L);
            syncVisibility();
        });
    }

    void hide() {
        main.post(() -> {
            hasContent = false;
            main.removeCallbacks(autoHide);
            main.removeCallbacks(ticker);
            detach();
        });
    }

    private CapsuleView ensureView() {
        if (view == null) {
            view = new CapsuleView(ctx, () -> {
                if (attached) applyLayout();
            });
            view.setContent(pendingTitle, pendingText, pendingSince, pendingDone, pendingState, pendingAccent, pendingTodoDone, pendingTodoTotal);
        }
        return view;
    }

    private boolean canDraw() {
        try { return Settings.canDrawOverlays(ctx); } catch (RuntimeException e) { return false; }
    }

    private boolean shouldShow() {
        if (!hasContent || foreground || !canDraw()) return false;
        if (power != null && !power.isInteractive()) return false;
        if (keyguard != null && keyguard.isKeyguardLocked()) return false;
        return effectiveAlpha(opacity, maxTouchThroughAlpha()) > 0.05f;
    }

    private void syncVisibility() {
        main.removeCallbacks(ticker);
        if (!canDraw()) {
            hasContent = false;
            main.removeCallbacks(autoHide);
            detach();
            return;
        }
        if (shouldShow()) {
            if (attached && view != null && !view.isAttachedToWindow()) detach();
            if (!attached) attach();
            if (!attached || view == null) return;
            view.setContent(pendingTitle, pendingText, pendingSince, pendingDone, pendingState, pendingAccent, pendingTodoDone, pendingTodoTotal);
            if (view.getVisibility() != View.VISIBLE) {
                view.setVisibility(View.VISIBLE);
                if (ha.chi.neo.ui.theme.UiMotion.enabled()) {
                    view.setAlpha(0f);
                    view.animate().alpha(1f).setDuration(220L)
                        .setInterpolator(ha.chi.neo.ui.theme.UiMotion.linearOutSlowIn()).start();
                } else {
                    view.setAlpha(1f);
                }
            }
            view.invalidate();
            if (!view.done && !view.error) main.postDelayed(ticker, 1000L);
        } else {
            if (view != null && view.getVisibility() == View.VISIBLE) {
                view.animate().cancel();
                view.setVisibility(View.GONE);
            }
            if (!hasContent) detach();
        }
    }

    private float maxTouchThroughAlpha() {
        float max = 0.8f;
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                InputManager im = ctx.getSystemService(InputManager.class);
                if (im != null) max = im.getMaximumObscuringOpacityForTouch();
            } catch (RuntimeException ignored) {
                // 个别 ROM 查询系统最大遮挡透明度异常时回退 0.8f
            }
        }
        return Math.min(0.8f, max);
    }

    private void attach() {
        if (attached || wm == null) return;
        float alpha = effectiveAlpha(opacity, maxTouchThroughAlpha());
        if (alpha <= 0.05f) return;
        CapsuleView v = ensureView();
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            dp(200), dp(40),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.setTitle("hachineo-work-island");
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        computeLayout(lp, dm);
        v.setVisibility(View.GONE);
        try {
            wm.addView(v, lp);
        } catch (RuntimeException e) {
            Log.w(TAG, "悬浮胶囊挂载失败", e);
            params = null;
            attached = false;
            return;
        }
        params = lp;
        attached = true;
        if (!screenListening) {
            try {
                IntentFilter f = new IntentFilter();
                f.addAction(Intent.ACTION_SCREEN_ON);
                f.addAction(Intent.ACTION_SCREEN_OFF);
                f.addAction(Intent.ACTION_USER_PRESENT);
                if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED);
                else ctx.registerReceiver(screenReceiver, f);
                screenListening = true;
            } catch (RuntimeException e) {
                Log.w(TAG, "悬浮胶囊注册亮灭屏监听失败，回滚挂载", e);
                detach();
            }
        }
    }

    private void applyLayout() {
        if (!attached || params == null || wm == null || view == null) return;
        computeLayout(params, ctx.getResources().getDisplayMetrics());
        if (params.alpha <= 0.05f) { detach(); return; }
        try {
            wm.updateViewLayout(view, params);
        } catch (RuntimeException e) {
            // 窗口已被系统移除或权限刚撤销：立即清理状态与监听器，恢复后可重新挂载
            detach();
            if (shouldShow()) syncVisibility();
        }
    }

    private void computeLayout(WindowManager.LayoutParams p, DisplayMetrics dm) {
        p.width = Math.min(dp(248), Math.max(dp(160), dm.widthPixels - dp(32)));
        p.height = dp(40);
        int topInset = statusBarHeight();
        int avail = Math.max(0, dm.heightPixels - topInset - p.height - dp(16));
        p.y = topInset + dp(4) + Math.round(avail * yRatio);
        p.alpha = effectiveAlpha(opacity, maxTouchThroughAlpha());
    }

    private int statusBarHeight() {
        int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? ctx.getResources().getDimensionPixelSize(id) : dp(28);
    }

    private void detach() {
        main.removeCallbacks(ticker);
        if (screenListening) {
            try {
                ctx.unregisterReceiver(screenReceiver);
            } catch (RuntimeException ignored) {
                // 广播未注册或上下文已释放时忽略
            }
            screenListening = false;
        }
        if (view != null) {
            view.animate().cancel();
            view.setVisibility(View.GONE);
        }
        if (attached && wm != null && view != null) {
            try {
                wm.removeViewImmediate(view);
            } catch (RuntimeException ignored) {
                // 悬浮视图已分离时忽略
            }
        }
        attached = false;
        params = null;
    }

    private int dp(float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private static final class CapsuleView extends View {
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint seg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint titleP = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint textP = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint timeP = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF pill = new RectF();
        private final RectF bar = new RectF();
        private final Runnable onConfigChanged;

        String title = "";
        String text = "";
        long since;
        boolean done;
        boolean error;
        int accent = WorkIsland.COLOR_WORKING;
        int todoDone;
        int todoTotal;

        CapsuleView(Context c, Runnable onConfigChanged) {
            super(c);
            this.onConfigChanged = onConfigChanged;
            setClickable(false);
            setFocusable(false);
            bg.setColor(ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_OVERLAY_BG);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(dp(1f));
            border.setColor(ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_OVERLAY_BORDER);
            titleP.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            titleP.setColor(ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_OVERLAY_TITLE);
            textP.setColor(ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_OVERLAY_TEXT);
            timeP.setColor(ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_OVERLAY_TIME);
            applyTextSizes();
        }

        private void applyTextSizes() {
            titleP.setTextSize(spCapped(11f));
            textP.setTextSize(spCapped(9.5f));
            timeP.setTextSize(spCapped(9.5f));
        }

        @Override protected void onConfigurationChanged(Configuration newConfig) {
            super.onConfigurationChanged(newConfig);
            applyTextSizes();
            if (onConfigChanged != null) onConfigChanged.run();
            invalidate();
        }

        void setContent(String title, String text, long since, boolean done, String state, int accent, int todoDone, int todoTotal) {
            this.title = WorkIsland.sanitizeText(title);
            this.text = WorkIsland.sanitizeText(text);
            this.since = since;
            this.done = done;
            this.error = "error".equals(state);
            this.accent = accent;
            this.todoDone = todoDone;
            this.todoTotal = todoTotal;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            float pad = dp(1f), r = (h - pad * 2) / 2f;
            pill.set(pad, pad, w - pad, h - pad);
            c.drawRoundRect(pill, r, r, bg);
            c.drawRoundRect(pill, r, r, border);

            float dotR = dp(4f);
            float dotX = rtl ? (w - dp(14f)) : dp(14f);
            float cy = h / 2f - (todoTotal > 0 ? dp(1.5f) : 0f);
            dot.setColor(accent);
            c.drawCircle(dotX, cy, dotR, dot);

            String elapsed = formatElapsed();
            float timeEdge = rtl ? dp(12f) : (w - dp(12f));
            float timeW = elapsed.isEmpty() ? 0f : timeP.measureText(elapsed) + dp(8f);
            float textAnchor = rtl ? (dotX - dotR - dp(8f)) : (dotX + dotR + dp(8f));
            float textMax = rtl ? Math.max(0f, textAnchor - (timeEdge + timeW)) : Math.max(0f, timeEdge - timeW - textAnchor);

            titleP.setTextAlign(rtl ? Paint.Align.RIGHT : Paint.Align.LEFT);
            textP.setTextAlign(rtl ? Paint.Align.RIGHT : Paint.Align.LEFT);
            timeP.setTextAlign(rtl ? Paint.Align.LEFT : Paint.Align.RIGHT);

            if (textMax > dp(8f)) {
                CharSequence t1 = TextUtils.ellipsize(title, titleP, textMax, TextUtils.TruncateAt.END);
                boolean twoLines = !text.isEmpty() && !text.equals(title);
                if (twoLines) {
                    CharSequence t2 = TextUtils.ellipsize(text, textP, textMax, TextUtils.TruncateAt.END);
                    c.drawText(t1, 0, t1.length(), textAnchor, cy - dp(1.5f), titleP);
                    c.drawText(t2, 0, t2.length(), textAnchor, cy + dp(10.5f), textP);
                } else {
                    Paint.FontMetrics fm = titleP.getFontMetrics();
                    c.drawText(t1, 0, t1.length(), textAnchor, cy - (fm.ascent + fm.descent) / 2f, titleP);
                }
            }
            if (!elapsed.isEmpty()) {
                Paint.FontMetrics fm = timeP.getFontMetrics();
                c.drawText(elapsed, timeEdge, cy - (fm.ascent + fm.descent) / 2f, timeP);
            }

            if (todoTotal > 0) {
                int segs = Math.min(8, todoTotal);
                int filled = todoTotal <= 8 ? todoDone : Math.round((float) todoDone * segs / todoTotal);
                float bx0 = dp(16f), bx1 = w - dp(16f);
                float gap = dp(3f), bw = (bx1 - bx0 - gap * (segs - 1)) / segs;
                float by1 = h - dp(4f), by0 = by1 - dp(2.2f);
                for (int i = 0; i < segs; i++) {
                    int idx = rtl ? (segs - 1 - i) : i;
                    seg.setColor(idx < filled ? accent : ha.chi.neo.ui.theme.UiColorTokens.WORK_ISLAND_OVERLAY_SEG_EMPTY);
                    float sx = bx0 + i * (bw + gap);
                    bar.set(sx, by0, sx + bw, by1);
                    c.drawRoundRect(bar, dp(1f), dp(1f), seg);
                }
            }
        }

        private String formatElapsed() {
            if (done || error || since <= 0) return "";
            return WorkIslandOverlay.formatElapsed(done, error ? "error" : "", since, System.currentTimeMillis());
        }

        private float dp(float v) { return v * getResources().getDisplayMetrics().density; }
        /** 40dp 固定高度胶囊内限制最大字体倍率（≤1.2x），避免 2.0x 无障碍大字体下双行重叠与上下裁切。 */
        private float spCapped(float v) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            float scale = Math.min(1.2f, dm.scaledDensity / Math.max(0.5f, dm.density));
            return v * dm.density * scale;
        }
    }
}
