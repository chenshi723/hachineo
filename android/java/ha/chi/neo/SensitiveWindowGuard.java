package ha.chi.neo;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.PersistableBundle;
import android.view.Window;
import android.view.WindowManager;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * 敏感窗体与剪贴板加固工具：
 * 1) 引用计数管理 FLAG_SECURE（仅 0->1 添加、1->0 清除），防止多敏感面板重叠关闭时提前泄露；
 * 2) Android 13+（API 33）自动标记 ClipDescription.EXTRA_IS_SENSITIVE，防止系统浮窗预览明文泄露，同时兼容 minSdk 26。
 */
public final class SensitiveWindowGuard {
    /** 等价于 ClipDescription.EXTRA_IS_SENSITIVE（API 33 常量值，minSdk 26 安全内联）。 */
    public static final String EXTRA_IS_SENSITIVE_KEY = "android.content.extra.IS_SENSITIVE";
    public static final int API_CLIP_SENSITIVE = 33;

    /** 可测试的窗体标志操作抽象（生产代码封装 Window，JVM 单测可直接注入桩实现）。 */
    public interface FlagTarget {
        void addSecureFlag();
        void clearSecureFlag();
    }

    private static final Object LOCK = new Object();
    private static final Map<Window, Integer> WINDOW_REFS = new WeakHashMap<>();
    private static final Map<FlagTarget, Integer> TARGET_REFS = new WeakHashMap<>();

    private SensitiveWindowGuard() {}

    /** 为 Activity 窗口申请一次 FLAG_SECURE 引用；返回申请后的引用计数。 */
    public static int acquire(Activity activity) {
        if (activity == null) return 0;
        return acquire(activity.getWindow());
    }

    /** 释放 Activity 窗口的一次 FLAG_SECURE 引用；返回释放后的引用计数。 */
    public static int release(Activity activity) {
        if (activity == null) return 0;
        return release(activity.getWindow());
    }

    /** 强制清空 Activity 窗口全部引用并立即撤销 FLAG_SECURE（用于销毁/兜底清理）。 */
    public static void forceReleaseAll(Activity activity) {
        if (activity == null) return;
        forceReleaseAll(activity.getWindow());
    }

    /** 查询 Activity 窗口当前持有的 FLAG_SECURE 引用计数。 */
    public static int refCount(Activity activity) {
        if (activity == null) return 0;
        return refCount(activity.getWindow());
    }

    /** 为 Window 申请一次 FLAG_SECURE 引用（仅 0 -> 1 施加旗标）。 */
    public static int acquire(Window window) {
        if (window == null) return 0;
        int next;
        synchronized (LOCK) {
            Integer cur = WINDOW_REFS.get(window);
            next = (cur == null ? 0 : cur) + 1;
            WINDOW_REFS.put(window, next);
        }
        if (next == 1) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        return next;
    }

    /** 释放 Window 的一次 FLAG_SECURE 引用（仅 1 -> 0 清除旗标，重复释放幂等安全）。 */
    public static int release(Window window) {
        if (window == null) return 0;
        int next;
        boolean shouldClear = false;
        synchronized (LOCK) {
            Integer cur = WINDOW_REFS.get(window);
            if (cur == null || cur <= 0) return 0;
            next = cur - 1;
            if (next == 0) {
                WINDOW_REFS.remove(window);
                shouldClear = true;
            } else {
                WINDOW_REFS.put(window, next);
            }
        }
        if (shouldClear) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        return next;
    }

    /** 强制清空 Window 的全部引用并在先前持有引用时清除 FLAG_SECURE。 */
    public static void forceReleaseAll(Window window) {
        if (window == null) return;
        boolean hadRef;
        synchronized (LOCK) {
            Integer prev = WINDOW_REFS.remove(window);
            hadRef = prev != null && prev > 0;
        }
        if (hadRef) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    /** 查询 Window 当前持有的 FLAG_SECURE 引用计数。 */
    public static int refCount(Window window) {
        if (window == null) return 0;
        synchronized (LOCK) {
            Integer cur = WINDOW_REFS.get(window);
            return cur == null ? 0 : cur;
        }
    }

    /** 通用 FlagTarget 引用计数：0 -> 1 触发 addSecureFlag()。 */
    public static int acquire(FlagTarget target) {
        if (target == null) return 0;
        int next;
        synchronized (LOCK) {
            Integer cur = TARGET_REFS.get(target);
            next = (cur == null ? 0 : cur) + 1;
            TARGET_REFS.put(target, next);
        }
        if (next == 1) {
            target.addSecureFlag();
        }
        return next;
    }

    /** 通用 FlagTarget 引用计数：1 -> 0 触发 clearSecureFlag()。 */
    public static int release(FlagTarget target) {
        if (target == null) return 0;
        int next;
        boolean shouldClear = false;
        synchronized (LOCK) {
            Integer cur = TARGET_REFS.get(target);
            if (cur == null || cur <= 0) return 0;
            next = cur - 1;
            if (next == 0) {
                TARGET_REFS.remove(target);
                shouldClear = true;
            } else {
                TARGET_REFS.put(target, next);
            }
        }
        if (shouldClear) {
            target.clearSecureFlag();
        }
        return next;
    }

    /** 通用 FlagTarget 强制清空引用并在先前持有引用时清除旗标。 */
    public static void forceReleaseAll(FlagTarget target) {
        if (target == null) return;
        boolean hadRef;
        synchronized (LOCK) {
            Integer prev = TARGET_REFS.remove(target);
            hadRef = prev != null && prev > 0;
        }
        if (hadRef) {
            target.clearSecureFlag();
        }
    }

    /** 查询 FlagTarget 当前引用计数。 */
    public static int refCount(FlagTarget target) {
        if (target == null) return 0;
        synchronized (LOCK) {
            Integer cur = TARGET_REFS.get(target);
            return cur == null ? 0 : cur;
        }
    }

    /** 判断指定 SDK 版本是否应写入 ClipDescription.EXTRA_IS_SENSITIVE（Android 13 / API 33+）。 */
    public static boolean shouldMarkClipSensitive(int sdkInt) {
        return sdkInt >= API_CLIP_SENSITIVE;
    }

    /**
     * 为 ClipData 标记敏感属性（Android 13+ 隐藏剪贴板浮窗明文预览）。
     * 低版本（API 26-32）安全跳过，不抛 NoSuchFieldError/NoSuchMethodError。
     */
    public static ClipData markClipSensitive(ClipData clipData) {
        if (clipData == null) return null;
        if (!shouldMarkClipSensitive(Build.VERSION.SDK_INT)) return clipData;
        ClipDescription desc = clipData.getDescription();
        if (desc == null) return clipData;
        PersistableBundle existing = desc.getExtras();
        PersistableBundle extras = existing != null ? new PersistableBundle(existing) : new PersistableBundle();
        extras.putBoolean(EXTRA_IS_SENSITIVE_KEY, true);
        desc.setExtras(extras);
        return clipData;
    }

    /** 将敏感文本写入系统剪贴板并自动附加 Android 13+ 敏感标记。 */
    public static boolean copySensitiveText(Context ctx, CharSequence label, CharSequence text) {
        if (ctx == null || text == null) return false;
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return false;
        ClipData clip = ClipData.newPlainText(label == null ? "sensitive" : label, text);
        markClipSensitive(clip);
        cm.setPrimaryClip(clip);
        return true;
    }
}
