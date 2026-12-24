package ha.chi.neo;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;
import java.lang.ref.WeakReference;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;
import org.json.JSONObject;

/** Host coordinator bridging SplitPairing state machine with foreground MainActivity. */
final class SplitPairingHost {
    private static final SplitPairing ENGINE = new SplitPairing();
    private static volatile WeakReference<MainActivity> foregroundOwner;

    private SplitPairingHost() {}

    static void onResume(MainActivity activity) {
        foregroundOwner = new WeakReference<>(activity);
    }

    static void onStop(MainActivity activity) {
        WeakReference<MainActivity> ref = foregroundOwner;
        if (ref != null && ref.get() == activity) foregroundOwner = null;
    }

    static void onMultiWindow(Activity activity, boolean inMultiWindow) {
        if (inMultiWindow && ENGINE.multiWindowDetected()) {
            SplitPairingNotice.dismiss(activity);
        }
    }

    static void clear(Context context) {
        new Handler(Looper.getMainLooper()).post(() -> {
            ENGINE.reset();
            SplitPairingNotice.dismiss(context);
        });
    }

    static JSONObject status() throws JSONException {
        SplitPairing.Result r = ENGINE.snapshot();
        return new JSONObject()
            .put("supported", SplitPairing.supported(Build.VERSION.SDK_INT))
            .put("sdk", Build.VERSION.SDK_INT)
            .put("phase", r.phase)
            .put("path", r.path)
            .put("message", Tr.t(r.message()));
    }

    /** Socket worker delegates to the actual foreground Activity; no background task launch. */
    static JSONObject request() throws Exception {
        if (!SplitPairing.supported(Build.VERSION.SDK_INT)) {
            return status().put("ok", false).put("message", Tr.t("此 Android 版本不支持分屏。"));
        }
        WeakReference<MainActivity> ref = foregroundOwner;
        MainActivity a = ref == null ? null : ref.get();
        if (a == null || !MainActivity.visible || a.isFinishing() || a.isDestroyed()) {
            return status().put("ok", false).put("message", EngineMeta.currentIsCodex()
                ? Tr.t("请先回到 Codnexture 前台，再尝试分屏打开设置。") : Tr.t("请先回到 HachiNeo 前台，再尝试分屏打开设置。"));
        }
        final Handler main = new Handler(Looper.getMainLooper());
        FutureTask<SplitPairing.Result> work = new FutureTask<>(() -> ENGINE.start(new SplitPairing.Host() {
            @Override public int sdk() { return Build.VERSION.SDK_INT; }
            @Override public boolean foreground() {
                return MainActivity.visible && !a.isFinishing() && !a.isDestroyed()
                    && a.hasWindowFocus() && !MainActivity.guarding()
                    && "pairing".equals(ShizukuSetup.get(a).phase);
            }
            @Override public boolean visibleInMultiWindow() {
                return !a.isFinishing() && !a.isDestroyed() && MainActivity.visible && a.isInMultiWindowMode();
            }
            @Override public void openAdjacent() {
                SplitPairingNotice.dismiss(a);
                Intent target = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                Bundle args = new Bundle();
                args.putString(":settings:fragment_args_key", "toggle_adb_wireless");
                target.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
                target.putExtra(":settings:show_fragment_args", args);
                target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT);
                a.startActivity(target);
            }
            @Override public void later(Runnable task, int delay) { main.postDelayed(task, delay); }
            @Override public void showManualHint() {
                SplitPairing.Result result = ENGINE.snapshot();
                String message = Tr.t(result.message());
                Toast.makeText(a.getApplicationContext(), message, Toast.LENGTH_LONG).show();
                SplitPairingNotice.show(a, message, () -> ENGINE.snapshot() == result);
            }
        }));
        main.post(work);
        try {
            SplitPairing.Result r = work.get(3, TimeUnit.SECONDS);
            return status().put("ok", r.ok()).put("message", Tr.t(r.message()));
        } catch (Exception e) {
            work.cancel(false);
            return status().put("ok", false).put("message", Tr.t("分屏请求未完成，请回到应用后重试。"));
        }
    }
}
