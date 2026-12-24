package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;

import java.lang.ref.WeakReference;

/**
 * 右侧文件行「保存到…」待导出源路径持久化与恢复仓库：
 * 兼顾同进程 Activity 重建（静态槽 + Bundle）与进程被杀重启（SharedPreferences 同步落盘），
 * 并在极端状态丢失时清理空目标文档并明确提示用户重新保存（绝不静默吞掉）。
 */
public final class PathSaveAsStore {
    public enum Outcome { READY, STATE_LOST, CANCELLED }
    public record Resolution(Outcome outcome, String sourcePath) {}

    private static final String PREF_NAME = "hachineo_native_ui";
    private static final String KEY_PREF_SAVE_AS = "pending_path_save_as";
    private static final String KEY_BUNDLE_SAVE_AS = "hachineo_pending_path_save_as";

    private static volatile String memPendingPath = "";
    private static WeakReference<Activity> pendingOwner;

    private PathSaveAsStore() {}

    public static Resolution resolveOnActivityResult(
        int res, boolean hasDataUri, String memPath, String bundlePath, String prefsPath
    ) {
        if (res != Activity.RESULT_OK || !hasDataUri) {
            return new Resolution(Outcome.CANCELLED, "");
        }
        String src = firstNonEmpty(memPath, bundlePath, prefsPath);
        if (src.isEmpty()) {
            return new Resolution(Outcome.STATE_LOST, "");
        }
        return new Resolution(Outcome.READY, src);
    }

    public static void savePendingForTest(String path) { savePending(null, path); }
    public static String peekMemPendingForTest() { return memPendingPath; }

    public static boolean canBeginPending(String memPath, boolean ownerAlive) {
        return memPath == null || memPath.trim().isEmpty() || !ownerAlive;
    }

    static synchronized boolean tryBegin(Activity act, String path) {
        if (act == null || act.isFinishing() || act.isDestroyed() || path == null || path.trim().isEmpty()) return false;
        Activity owner = pendingOwner == null ? null : pendingOwner.get();
        if (!canBeginPending(memPendingPath, owner != null && !owner.isDestroyed())) {
            UiToast.show(act, NativeTheme.t("正在保存，请稍后再试。"));
            return false;
        }
        savePending(act, path);
        pendingOwner = new WeakReference<>(act);
        return true;
    }

    static synchronized void savePending(Context ctx, String path) {
        String safe = (path == null || path.trim().isEmpty()) ? "" : path;
        memPendingPath = safe;
        if (ctx != null && !safe.isEmpty()) {
            try {
                ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit().putString(KEY_PREF_SAVE_AS, safe).commit();
            } catch (RuntimeException ignored) { /* 无持久化环境仅保留内存槽 */ }
        }
    }

    static synchronized void clearPending(Context ctx) {
        memPendingPath = "";
        pendingOwner = null;
        if (ctx != null) {
            try {
                ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit().remove(KEY_PREF_SAVE_AS).commit();
            } catch (RuntimeException ignored) { /* 忽略测试/无效上下文清理异常 */ }
        }
    }

    static void writeToBundle(Bundle out, Context ctx, String bundleFallback) {
        if (out == null) return;
        String val = firstNonEmpty(memPendingPath, bundleFallback, readPref(ctx));
        if (!val.isEmpty()) out.putString(KEY_BUNDLE_SAVE_AS, val);
    }

    static String readFromBundle(Bundle in) {
        if (in == null) return "";
        String val = in.getString(KEY_BUNDLE_SAVE_AS, "");
        return val == null ? "" : val;
    }

    static Resolution consumeAndResolve(Activity act, int res, Intent data, String bundleFallback) {
        String mem = memPendingPath;
        String pref = readPref(act);
        clearPending(act);
        boolean hasUri = data != null && data.getData() != null;
        return resolveOnActivityResult(res, hasUri, mem, bundleFallback, pref);
    }

    static void handleLostState(Activity act, Intent data) {
        if (act == null) return;
        if (data != null && data.getData() != null) {
            NativeSaveAsHelper.deleteIfEmpty(act.getContentResolver(), data.getData());
        }
        UiToast.showLong(act, NativeTheme.t("导出状态已丢失，请重新保存"));
    }

    private static String readPref(Context ctx) {
        if (ctx == null) return "";
        try {
            String s = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_PREF_SAVE_AS, "");
            return s == null ? "" : s;
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private static String firstNonEmpty(String a, String b, String c) {
        if (a != null && !a.trim().isEmpty()) return a;
        if (b != null && !b.trim().isEmpty()) return b;
        if (c != null && !c.trim().isEmpty()) return c;
        return "";
    }
}
