package ha.chi.neo;

import android.app.ActivityOptions;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 一次性独立进程：等主进程死亡，再在跨进程文件锁内原子切换私有目录；结束后自身退出，不复用缓存进程。 */
public final class PrivateBackupService extends Service {
    private static final String TAG = "hachineo-backup";
    static final String EXTRA_DEATH = "death", EXTRA_RELAUNCH = "relaunch", EXTRA_WORK = "work",
        EXTRA_ROOTS = "roots", EXTRA_HARDLINKS = "hardlinks", EXTRA_PID = "pid";
    private static final AtomicBoolean STARTED = new AtomicBoolean();

    @Override public void onCreate() {
        super.onCreate();
        Tr.init(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("private-backup", Tr.t("导入并恢复私有备份"), NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "private-backup")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(AppConfig.APP_LABEL).setContentText(Tr.t("正在切换恢复后的私有数据…")).setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(94, n, 0x40000000 /* FOREGROUND_SERVICE_TYPE_SPECIAL_USE */);
        else startForeground(94, n);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!STARTED.compareAndSet(false, true)) return START_NOT_STICKY;
        if (intent == null) { STARTED.set(false); stopSelf(); return START_NOT_STICKY; }
        final Bundle extras = intent.getExtras();
        final IBinder death = extras == null ? null : extras.getBinder(EXTRA_DEATH);
        final PendingIntent relaunch = extras == null ? null : (PendingIntent) extras.getParcelable(EXTRA_RELAUNCH);
        final String path = intent.getStringExtra(EXTRA_WORK);
        final String[] roots = intent.getStringArrayExtra(EXTRA_ROOTS);
        final int hardlinks = intent.getIntExtra(EXTRA_HARDLINKS, 0), mainPid = intent.getIntExtra(EXTRA_PID, 0);
        new Thread(() -> execute(path, roots, hardlinks, mainPid, death, relaunch), "private-backup-commit").start();
        return START_NOT_STICKY;
    }

    private void execute(String path, String[] names, int hardlinks, int mainPid, IBinder death, PendingIntent relaunch) {
        File root = new File(getApplicationInfo().dataDir);
        try {
            // 从等待主进程死亡一直到提交/回滚收口都持锁；30 秒兜底 Activity 只能等，不能并发搬目录。
            PrivateBackupStore.withLock(root, () -> executeLocked(root, path, names, hardlinks, mainPid, death));
        } catch (Exception e) {
            say(Tr.f("备份操作失败：{0}", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        } finally {
            if (relaunch != null) {
                postTapToOpen(relaunch);
                try {
                    if (Build.VERSION.SDK_INT >= 34) {
                        Bundle opts = ActivityOptions.makeBasic()
                            .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                            .toBundle();
                        relaunch.send(this, 0, null, null, null, null, opts);
                    } else {
                        relaunch.send();
                    }
                    AlarmManager am = getSystemService(AlarmManager.class);
                    if (am != null) am.cancel(relaunch);   // 已立即拉起，撤掉 30 秒兜底，避免二次重启
                } catch (Exception ignored) { /* 拉起失败则保留 30 秒兜底闹钟与点按通知；用户也可手动打开 */ }
            }
            stopSelf();
            // stopSelf 不等于立刻杀死进程；本进程只执行一次，禁止 Android 复用它吞掉下次 STARTED 请求。
            android.os.Process.killProcess(android.os.Process.myPid());
            System.exit(0);
        }
    }

    private void executeLocked(File root, String path, String[] names, int hardlinks, int mainPid, IBinder death) {
        try {
            if (path == null || names == null || names.length == 0 || names.length > PrivateBackupStore.MAX_ROOTS || death == null) {
                throw new IOException("恢复交接参数不完整");
            }
            File workRoot = new File(root, PrivateBackupStore.WORK_NAME).getCanonicalFile();
            File dir = new File(path).getCanonicalFile();
            if (!workRoot.equals(dir.getParentFile()) || !dir.getName().startsWith("restore-")
                    || !new File(dir, "journal.bin").isFile() || !new File(dir, "payload").isDirectory()) {
                throw new IOException("恢复交接路径无效");
            }

            CountDownLatch gone = new CountDownLatch(1);
            try {
                death.linkToDeath(gone::countDown, 0);
                if (!death.isBinderAlive()) gone.countDown();
            } catch (RemoteException alreadyDead) { gone.countDown(); }
            if (!gone.await(15, TimeUnit.SECONDS)) {
                // 正常路径主进程会立即退出；若 ROM 拖延，则仅结束同 uid 的明确调用方并再次确认死亡。
                if (mainPid > 0) android.os.Process.sendSignal(mainPid, 9);
                if (!gone.await(5, TimeUnit.SECONDS)) throw new IOException("主进程尚未退出，取消恢复切换");
            }

            PrivateBackupStore.Work work = new PrivateBackupStore.Work(dir, new File(dir, "payload"), new ArrayList<>(Arrays.asList(names)));
            PrivateBackupStore.commitLocked(work, null);
            try { PrivateBackupStore.finishCommittedLocked(root, work); }
            catch (Exception deferred) { Log.w(TAG, "旧数据留底留待下次启动"); }
            String note = hardlinks > 0 ? Tr.f("；{0} 处硬链因系统限制按同内容独立文件恢复", hardlinks) : "";
            say(Tr.t("恢复完成，应用即将重启；旧数据已留底") + note);
        } catch (Exception e) {
            Log.w(TAG, "独立恢复失败（" + e.getClass().getSimpleName() + "）");
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (detail.length() > 500) detail = detail.substring(0, 500);
            try { PrivateBackupStore.recoverPendingLocked(root); }
            catch (Exception recovery) { detail += Tr.t("；恢复事务清理失败，请重启应用且不要继续使用"); }
            say(Tr.f("备份操作失败：{0}", detail));
        }
    }

    /** Android 14–17 后台启动限制下补一条可点按通知，避免 BAL 拦截后用户无入口重启应用。 */
    private void postTapToOpen(PendingIntent relaunch) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            Notification n = new Notification.Builder(this, "private-backup")
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(AppConfig.APP_LABEL)
                .setContentText(Tr.t("恢复完成，点击打开应用"))
                .setContentIntent(relaunch)
                .setAutoCancel(true)
                .build();
            nm.notify(95, n);
        } catch (RuntimeException ignored) { /* 通知未放行时不阻断重启流程 */ }
    }

    /** Toast 先交给主线程并入系统队列再结束本进程，避免异步 post 尚未执行就被杀。 */
    private void say(String text) {
        CountDownLatch shown = new CountDownLatch(1);
        new Handler(getMainLooper()).post(() -> {
            try { Toast.makeText(getApplicationContext(), text, Toast.LENGTH_LONG).show(); }
            finally { shown.countDown(); }
        });
        try { shown.await(2, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @Override public void onDestroy() { STARTED.set(false); stopForeground(true); super.onDestroy(); }
}
