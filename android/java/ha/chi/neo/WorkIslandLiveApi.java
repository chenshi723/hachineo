package ha.chi.neo;

import android.app.Notification;
import android.app.NotificationManager;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Android 16+（API 36+）Live Updates 标准接口反射封装：
 * 保持 compileSdk 35 可直接编译，同时在 Android 16/17 真机上完整调用标准 ProgressStyle、
 * MetricStyle 与实况通知推广 API。
 */
final class WorkIslandLiveApi {
    private static final String TAG = WorkIsland.TAG;
    private static final String EXTRA_PROMOTED = "android.requestPromotedOngoing";

    private static final Class<?> CLS_PROGRESS_STYLE;
    private static final Class<?> CLS_SEGMENT;
    private static final Constructor<?> CTOR_STYLE;
    private static final Constructor<?> CTOR_SEGMENT;
    private static final Method M_SET_STYLED;
    private static final Method M_SET_SEGMENTS;
    private static final Method M_SET_PROGRESS;
    private static final Method M_SET_INDETERMINATE;
    private static final Method M_SEG_SET_COLOR;
    private static final Class<?> CLS_METRIC_STYLE;
    private static final Constructor<?> CTOR_METRIC_STYLE;
    private static final Constructor<?> CTOR_METRIC;
    private static final Constructor<?> CTOR_FIXED_TEXT;
    private static final Method M_ADD_METRIC;
    private static final Method M_SET_CRIT_METRIC;
    private static final Method M_TIME_STOPWATCH;
    private static final int FORMAT_CHRONOMETER;
    private static final Method M_SHORT_TEXT;
    private static final Method M_REQ_PROMOTED;
    private static final Method M_CAN_POST;
    private static final Method M_HAS_PROMOTABLE;
    private static final int FLAG_PROMOTED;

    private WorkIslandLiveApi() {}

    static {
        Class<?> cStyle = null, cSeg = null, cMetricStyle = null;
        Constructor<?> ctStyle = null, ctSeg = null, ctMetricStyle = null, ctMetric = null, ctFixedText = null;
        Method mStyled = null, mSegs = null, mProg = null, mIndet = null, mSegColor = null;
        Method mAddMetric = null, mSetCritMetric = null, mStopwatch = null;
        Method mShort = null, mReq = null, mCan = null, mHas = null;
        int flagPromoted = 0, fmtChrono = 0;
        if (Build.VERSION.SDK_INT >= 36) {
            try {
                cStyle = Class.forName("android.app.Notification$ProgressStyle");
                cSeg = Class.forName("android.app.Notification$ProgressStyle$Segment");
                ctStyle = cStyle.getConstructor();
                ctSeg = cSeg.getConstructor(int.class);
                mSegs = cStyle.getMethod("setProgressSegments", List.class);
                mProg = cStyle.getMethod("setProgress", int.class);
                mIndet = cStyle.getMethod("setProgressIndeterminate", boolean.class);
                mSegColor = cSeg.getMethod("setColor", int.class);
            } catch (Throwable t) {
                Log.w(TAG, "ProgressStyle reflect init failed: " + t.getMessage());
                cStyle = null;
            }
            if (cStyle != null) {
                try { mStyled = cStyle.getMethod("setStyledByProgress", boolean.class); }
                catch (Throwable ignored) { /* 可选进度着色缺省时降级跳过 */ }
            }
            if (Build.VERSION.SDK_INT >= 37) {
                try {
                    cMetricStyle = Class.forName("android.app.Notification$MetricStyle");
                    Class<?> cMetric = Class.forName("android.app.Notification$Metric");
                    Class<?> cMetricVal = Class.forName("android.app.Notification$Metric$MetricValue");
                    Class<?> cFixedText = Class.forName("android.app.Notification$Metric$FixedText");
                    ctMetricStyle = cMetricStyle.getConstructor();
                    ctMetric = cMetric.getConstructor(cMetricVal, CharSequence.class);
                    ctFixedText = cFixedText.getConstructor(CharSequence.class);
                    mAddMetric = cMetricStyle.getMethod("addMetric", cMetric);
                    try { mSetCritMetric = cMetricStyle.getMethod("setCriticalMetric", int.class); }
                    catch (Throwable ignored) { /* 主指标索引缺省时使用系统默认 0 */ }
                    try {
                        Class<?> cTimeDiff = Class.forName("android.app.Notification$Metric$TimeDifference");
                        mStopwatch = cTimeDiff.getMethod("forStopwatch", Instant.class, int.class);
                        fmtChrono = cTimeDiff.getField("FORMAT_CHRONOMETER").getInt(null);
                    } catch (Throwable ignored) { mStopwatch = null; }
                } catch (Throwable t) {
                    Log.w(TAG, "MetricStyle reflect init failed: " + t.getMessage());
                    cMetricStyle = null;
                }
            }
            try {
                mShort = Notification.Builder.class.getMethod("setShortCriticalText", String.class);
            } catch (Throwable ignored) {
                try { mShort = Notification.Builder.class.getMethod("setShortCriticalText", CharSequence.class); }
                catch (Throwable ignored2) { /* 某些预览版无此方法，降级跳过 */ }
            }
            try { mReq = Notification.Builder.class.getMethod("setRequestPromotedOngoing", boolean.class); }
            catch (Throwable ignored) { /* 缺失时仅走 EXTRA_PROMOTED */ }
            try { mCan = NotificationManager.class.getMethod("canPostPromotedNotifications"); }
            catch (Throwable ignored) { /* 缺失时返回 false */ }
            try { mHas = Notification.class.getMethod("hasPromotableCharacteristics"); }
            catch (Throwable ignored) { /* 缺失时返回 false */ }
            try { flagPromoted = Notification.class.getField("FLAG_PROMOTED_ONGOING").getInt(null); }
            catch (Throwable ignored) { flagPromoted = 0; }
        }
        CLS_PROGRESS_STYLE = cStyle;
        CLS_SEGMENT = cSeg;
        CTOR_STYLE = ctStyle;
        CTOR_SEGMENT = ctSeg;
        M_SET_STYLED = mStyled;
        M_SET_SEGMENTS = mSegs;
        M_SET_PROGRESS = mProg;
        M_SET_INDETERMINATE = mIndet;
        M_SEG_SET_COLOR = mSegColor;
        CLS_METRIC_STYLE = cMetricStyle;
        CTOR_METRIC_STYLE = ctMetricStyle;
        CTOR_METRIC = ctMetric;
        CTOR_FIXED_TEXT = ctFixedText;
        M_ADD_METRIC = mAddMetric;
        M_SET_CRIT_METRIC = mSetCritMetric;
        M_TIME_STOPWATCH = mStopwatch;
        FORMAT_CHRONOMETER = fmtChrono;
        M_SHORT_TEXT = mShort;
        M_REQ_PROMOTED = mReq;
        M_CAN_POST = mCan;
        M_HAS_PROMOTABLE = mHas;
        FLAG_PROMOTED = flagPromoted;
    }

    static boolean supportsMetricStyle() {
        return CLS_METRIC_STYLE != null && CTOR_METRIC_STYLE != null
            && CTOR_METRIC != null && CTOR_FIXED_TEXT != null && M_ADD_METRIC != null;
    }

    static boolean supportsMetricStopwatch() {
        return M_TIME_STOPWATCH != null;
    }

    /** Android 17+ 原生三栏指标仪表盘（Notification.MetricStyle + 原生秒表 TimeDifference）。 */
    static boolean applyMetricStyle(Notification.Builder b, List<WorkIslandMetrics.MetricSpec> specs, long since) {
        if (!supportsMetricStyle() || specs == null || specs.isEmpty()) return false;
        try {
            Object style = CTOR_METRIC_STYLE.newInstance();
            int added = 0;
            long safeSince = since > 0L ? Math.min(since, System.currentTimeMillis()) : 0L;
            for (WorkIslandMetrics.MetricSpec spec : specs) {
                if (added >= 3 || spec == null || spec.label == null || spec.label.isEmpty()) continue;
                Object val;
                if (spec.stopwatch) {
                    if (M_TIME_STOPWATCH == null || safeSince <= 0L) continue;
                    val = M_TIME_STOPWATCH.invoke(null, Instant.ofEpochMilli(safeSince), FORMAT_CHRONOMETER);
                } else {
                    if (spec.value == null || spec.value.isEmpty()) continue;
                    val = CTOR_FIXED_TEXT.newInstance(spec.value);
                }
                if (val == null) continue;
                M_ADD_METRIC.invoke(style, CTOR_METRIC.newInstance(val, spec.label));
                added++;
            }
            if (added == 0) return false;
            if (M_SET_CRIT_METRIC != null) {
                try { M_SET_CRIT_METRIC.invoke(style, 0); } catch (Throwable ignored) { /* 可选 */ }
            }
            b.setStyle((Notification.Style) style);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "applyMetricStyle failed: " + t.getMessage());
            return false;
        }
    }

    static boolean canPostPromoted(NotificationManager nm) {
        if (M_CAN_POST == null || nm == null) return false;
        try { return Boolean.TRUE.equals(M_CAN_POST.invoke(nm)); }
        catch (Throwable ignored) { return false; }
    }

    static boolean hasPromotable(Notification n) {
        if (M_HAS_PROMOTABLE == null || n == null) return false;
        try { return Boolean.TRUE.equals(M_HAS_PROMOTABLE.invoke(n)); }
        catch (Throwable ignored) { return false; }
    }

    static boolean isActuallyPromoted(NotificationManager nm, String tag, int id) {
        if (FLAG_PROMOTED == 0 || nm == null) return false;
        try {
            StatusBarNotification[] list = nm.getActiveNotifications();
            if (list == null) return false;
            for (StatusBarNotification sbn : list) {
                if (sbn != null && sbn.getId() == id && tag.equals(sbn.getTag()) && sbn.getNotification() != null) {
                    return (sbn.getNotification().flags & FLAG_PROMOTED) != 0;
                }
            }
        } catch (Throwable ignored) {
            // 查询活跃通知异常时视为未推广
        }
        return false;
    }

    /**
     * 单段平滑 ProgressStyle（无纯白起终点/滑块图标、无逐格大里程碑方块）：
     * 避免浅色通知卡上纯白图标隐身留白或裁切，并让进度条左右对齐边缘、保持全厂商一致的克制观感。
     */
    static boolean applyProgressStyle(Notification.Builder b, boolean done,
                                      int todoDone, int todoTotal, int color) {
        if (CLS_PROGRESS_STYLE == null || CTOR_STYLE == null) return false;
        try {
            Object style = CTOR_STYLE.newInstance();
            int max = WorkIsland.progressMax(done, todoTotal);
            if (max > 0) {
                List<Object> segs = new ArrayList<>(1);
                Object seg = CTOR_SEGMENT.newInstance(max);
                M_SEG_SET_COLOR.invoke(seg, color);
                segs.add(seg);
                if (M_SET_STYLED != null) M_SET_STYLED.invoke(style, true);
                M_SET_SEGMENTS.invoke(style, segs);
                M_SET_INDETERMINATE.invoke(style, false);
                M_SET_PROGRESS.invoke(style, WorkIsland.progressValue(done, todoDone, todoTotal));
            } else {
                M_SET_INDETERMINATE.invoke(style, true);
            }
            b.setStyle((Notification.Style) style);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "applyProgressStyle failed: " + t.getMessage());
            return false;
        }
    }

    static void applyPromoted(Notification.Builder b, String shortText) {
        if (M_SHORT_TEXT != null && shortText != null && !shortText.isEmpty()) {
            try { M_SHORT_TEXT.invoke(b, shortText); } catch (Throwable ignored) { /* 降级跳过 */ }
        }
        Bundle extras = new Bundle();
        extras.putBoolean(EXTRA_PROMOTED, true);
        b.addExtras(extras);
        if (M_REQ_PROMOTED != null) {
            try { M_REQ_PROMOTED.invoke(b, true); } catch (Throwable ignored) { /* 已有 EXTRA_PROMOTED 兜底 */ }
        }
    }
}
