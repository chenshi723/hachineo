package ha.chi.neo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/**
 * ShizukuSetup 的无状态通知渲染、残影清理与设置页跳转助手（对应根包 README §2 约定）。
 * 仅负责构造/发送/清理 Notification 与构造设置页 Intent；状态机 busy、交接与 NSD 句柄寿命仍由 ShizukuSetup 独占。
 */
final class ShizukuSetupNotice {
    private static final String CH_QUIET = "shizuku_quiet";
    private static final String EXTRA_PROGRESS = AppConfig.APP_PKG + ".progress";

    private ShizukuSetupNotice() {}

    static void ensureNotificationChannel(Context c) {
        NotificationChannel ch = new NotificationChannel(ShizukuSetup.CH, Tr.t("Shizuku 激活"), NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription(Tr.t("无线调试配对码输入框、激活结果"));
        c.getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    /**
     * 进程刚起来不可能有配对线程在跑，上个进程留下的「配对中…」都是孤儿。
     * 光 cancel 不够：实测（联想 ZUI，Android 15）通知服务里早就没有这条了，下拉栏里却还挂着、划不掉 ——
     * 是 SystemUI 自己留的残影。对同一个键先发一条静默的再延迟取消，SystemUI 收到「更新→删除」才会把残影丢掉。
     * 带输入框、还在等配对码的那条（通知服务里真实存在、没有进度标记）留着，它的广播会把流程重新拉起来。
     */
    static void flushStaleNote(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        try {
            for (StatusBarNotification n : nm.getActiveNotifications())
                if (n.getId() == ShizukuSetup.NOTE && !n.getNotification().extras.getBoolean(EXTRA_PROGRESS)) return;
            NotificationChannel q = new NotificationChannel(CH_QUIET, Tr.t("Shizuku（静默）"), NotificationManager.IMPORTANCE_MIN);
            nm.createNotificationChannel(q);
            nm.notify(ShizukuSetup.NOTE, new Notification.Builder(c, CH_QUIET).setSmallIcon(android.R.drawable.ic_secure)
                .setContentTitle("Shizuku").setOnlyAlertOnce(true).build());
            // 通知服务的 notify 是异步入队的：紧跟着 cancel 会把还在队里的那条直接撤掉，SystemUI 根本收不到更新。
            new Handler(Looper.getMainLooper()).postDelayed(() -> nm.cancel(ShizukuSetup.NOTE), 1500);
        } catch (Exception ignored) { /* 系统通知查询受限时忽略残影清理 */ }
    }

    static void showPairNote(Context ctx, ShizukuSetup shz, String text, boolean withInput) {
        Notification.Builder b = new Notification.Builder(ctx, ShizukuSetup.CH)
            .setSmallIcon(android.R.drawable.ic_secure)
            .setContentTitle(Tr.t("Shizuku 无线调试配对"))
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(false)
            // 不能用 CATEGORY_CALL：「来电」类通知在部分 ROM 的 SystemUI 里被特殊钉住，取消传不到，留下划不掉的残影
            .setCategory(withInput ? Notification.CATEGORY_REMINDER : Notification.CATEGORY_PROGRESS)
            // 过期由系统收：进程被厂商冻结器冻住 / 被杀时我们的代码根本跑不了，常驻通知会一直挂着「配对中…」。
            // 进度类通知允许划掉、90 秒过期；等填码的那条给 10 分钟（配对码本身几分钟就失效）
            .setOngoing(withInput)
            .setTimeoutAfter(withInput ? 600_000 : 90_000);
        if (!withInput) { Bundle x = new Bundle(); x.putBoolean(EXTRA_PROGRESS, true); b.addExtras(x); }
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (withInput) {
            RemoteInput ri = new RemoteInput.Builder(Events.KEY_CODE).setLabel(Tr.t("6 位配对码 空格 端口")).build();
            int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, ShizukuSetup.NOTE, new Intent(ctx, Events.class).setAction(Events.ACTION_PAIR), fl);
            b.addAction(new Notification.Action.Builder(null, Tr.t("填配对码"), pi).addRemoteInput(ri).build());
            b.setContentIntent(PendingIntent.getActivity(ctx, ShizukuSetup.NOTE + 1,
                MainActivity.internal(ctx, MainActivity.ACTION_SHIZUKU).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            boolean fsiOk = ShizukuSetup.canUseFullScreen(Build.VERSION.SDK_INT, Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent());
            if (fsiOk) {
                shz.fullScreenDenied = false;
                // 设置页会隐藏其他应用的悬浮窗（安卓 12 起防点击劫持，实测无线调试页也藏），所以输入只能放在通知里；
                // 带 fullScreenIntent 的通知在亮屏使用中会一直悬在顶部、不自动收起 —— 配对码对话框和输入框同时在屏幕上
                b.setFullScreenIntent(PendingIntent.getActivity(ctx, ShizukuSetup.NOTE + 2,
                    MainActivity.internal(ctx, MainActivity.ACTION_SHIZUKU_NOOP).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT), true);
            } else {
                shz.fullScreenDenied = true;
                Log.w(ShizukuSetup.TAG, "USE_FULL_SCREEN_INTENT 未授予，降级为高优先级普通配对通知");
            }
        }
        nm.notify(ShizukuSetup.NOTE, b.build());
    }

    static void showFailNote(Context ctx, String text) {
        PendingIntent pi = PendingIntent.getActivity(ctx, ShizukuSetup.NOTE + 1,
            MainActivity.internal(ctx, MainActivity.ACTION_SHIZUKU).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        ctx.getSystemService(NotificationManager.class).notify(ShizukuSetup.NOTE, new Notification.Builder(ctx, ShizukuSetup.CH)
            .setSmallIcon(android.R.drawable.ic_secure)
            .setContentTitle("Shizuku")
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build());
    }

    /** 自动切回前台。安卓 10 起后台起 Activity 受限，但离开前台 10 秒宽限内允许；被拦就留条通知，点一下回来同样触发补投 */
    static void bounceBack(Context ctx, ShizukuSetup shz) {
        try {
            ctx.startActivity(MainActivity.internal(ctx, MainActivity.ACTION_SHIZUKU_NOOP)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } catch (Exception e) {
            try {
                PendingIntent pi = PendingIntent.getActivity(ctx, ShizukuSetup.NOTE + 1,
                    MainActivity.internal(ctx, MainActivity.ACTION_SHIZUKU_NOOP).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                String backMsg = EngineMeta.currentIsCodex() ? Tr.t("点此返回 Codnexture 完成 Shizuku 连接") : Tr.t("点此返回 HachiNeo 完成 Shizuku 连接");
                ctx.getSystemService(NotificationManager.class).notify(ShizukuSetup.NOTE, new Notification.Builder(ctx, ShizukuSetup.CH)
                    .setSmallIcon(android.R.drawable.ic_secure)
                    .setContentTitle("Shizuku")
                    .setContentText(backMsg)
                    .setStyle(new Notification.BigTextStyle().bigText(backMsg))
                    .setContentIntent(pi).setAutoCancel(true).build());
            } catch (Exception ignored) { /* 回退通知发送失败忽略 */ }
            shz.log("自动切回被拦，留了通知：" + e.getMessage());
        }
    }

    static void cancelNote(Context ctx) { ctx.getSystemService(NotificationManager.class).cancel(ShizukuSetup.NOTE); }

    static void startActivity(Context ctx, Intent i) {
        try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (Exception e) { Log.w(ShizukuSetup.TAG, "打不开设置页", e); }
    }

    static void openWirelessDebugSettings(Context ctx) {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        Bundle b = new Bundle();
        b.putString(":settings:fragment_args_key", "toggle_adb_wireless");     // 设置里高亮"无线调试"那一项
        i.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
        i.putExtra(":settings:show_fragment_args", b);
        startActivity(ctx, i);
    }
}
