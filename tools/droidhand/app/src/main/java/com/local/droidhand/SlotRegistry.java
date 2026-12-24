package com.local.droidhand;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 虚拟屏槽位注册表（R-135）：
 * - 作为 {@code SLOTS} 与 {@code primaryDisplayId} 的唯一写所有者；
 * - 统一系统回调销毁、HTTP 销毁与有序关闭的摘除路径：锁内摘除并返回不可变快照，锁外释放资源；
 * - 不直接触发进程退出，退出决策仍由 {@link VsCore} 独占。
 */
final class SlotRegistry {

    static final String DISPLAY_NAME = "DroidHand-VScreen";
    static final int MAX_SLOTS = 3;
    static final int MAX_DIMENSION = 2560;
    static final long MAX_PIXELS = 4_000_000L;
    private static final long DEFAULT_SNAPSHOT_RELEASE_WAIT_MS = 1500L;

    interface ErrorReporter { void report(Throwable t); }
    interface SlotStoppedListener { void onSlotStopped(int displayId, String reason); }
    interface FrameListener { void onImageAvailable(DisplaySlot slot, ImageReader source); }
    /** 包内测试桥：在无真机 VirtualDisplay 的 JVM 环境中验证空闲暂停/恢复状态机。 */
    interface IdleSurfaceBridge { void setIdle(boolean idle); }
    /** 包内测试观察点：验证“先锁内摘除、再锁外等待 snapshotLock 回收位图”的时序。 */
    interface ReleaseObserver {
        void onBeforeAcquireSnapshotLock(DisplaySlot slot);
        void onSnapshotLockResult(DisplaySlot slot, boolean acquired);
    }

    /** 单个虚拟屏槽位，资源与锁完全隔离。 */
    static final class DisplaySlot {
        final Object FRAME_LOCK = new Object();
        final Semaphore snapshotLock = new Semaphore(1);
        final int slotWidth, slotHeight, slotDensity;
        final boolean independentPower;

        int displayId = -1;
        VirtualDisplay virtualDisplay;
        ImageReader reader;
        HandlerThread frameThread;
        String missingFlags = "";
        volatile boolean displayPaused, idleSurface, destroyed;

        Image pendingImage;
        Bitmap paddedFrame;
        int paddedFrameStrideWidth;
        byte[] fallbackStaging;
        Bitmap workBitmap, dhashBitmap;
        Canvas workCanvas, dhashCanvas;
        int[] dhashPixels;

        long frameSeq;
        volatile long lastFrameAt;

        String encodedCacheKey, encodedMime, encodedETag, encodedDHash;
        byte[] encodedBytes;
        int encodedOutWidth, encodedOutHeight;

        long snapshotReleaseWaitMs = DEFAULT_SNAPSHOT_RELEASE_WAIT_MS;
        IdleSurfaceBridge idleBridge;
        ReleaseObserver releaseObserver;

        DisplaySlot(int width, int height, int density, boolean independentPower) {
            this.slotWidth = width;
            this.slotHeight = height;
            this.slotDensity = density;
            this.independentPower = independentPower;
        }
    }

    /** 锁内摘除的不可变快照：统一携带被移除槽位、剩余数与新首槽 ID。 */
    static final class DetachResult {
        final DisplaySlot removed;
        final int targetDisplayId, remainingSlots, primaryDisplayId;

        DetachResult(DisplaySlot removed, int targetDisplayId,
                     int remainingSlots, int primaryDisplayId) {
            this.removed = removed;
            this.targetDisplayId = targetDisplayId;
            this.remainingSlots = remainingSlots;
            this.primaryDisplayId = primaryDisplayId;
        }

        boolean wasRemoved() { return removed != null; }
        boolean isEmpty() { return remainingSlots == 0; }
    }

    private static final class FlagPlan {
        int flags, trustedFlag, ownFocusFlag, ownDisplayGroupFlag, alwaysUnlockedFlag;
        boolean trusted;
        String missingFlags;
    }

    private final Object SLOTS_LOCK = new Object();
    private final Map<Integer, DisplaySlot> SLOTS = new LinkedHashMap<>();
    private volatile int maxSlots;
    private volatile int primaryDisplayId = -1;
    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;

    SlotRegistry(int maxSlots) {
        this.maxSlots = maxSlots;
    }

    int maxSlots() { return maxSlots; }
    int primaryDisplayId() { return primaryDisplayId; }
    int size() { synchronized (SLOTS_LOCK) { return SLOTS.size(); } }
    boolean isEmpty() { synchronized (SLOTS_LOCK) { return SLOTS.isEmpty(); } }
    boolean contains(int displayId) { synchronized (SLOTS_LOCK) { return SLOTS.containsKey(displayId); } }
    List<DisplaySlot> snapshotSlots() { synchronized (SLOTS_LOCK) { return new ArrayList<>(SLOTS.values()); } }

    void configure(int newMaxSlots) {
        this.maxSlots = newMaxSlots;
    }

    DisplaySlot resolveSlot(int requestedDisplayId) {
        synchronized (SLOTS_LOCK) {
            int target = requestedDisplayId > 0 ? requestedDisplayId : primaryDisplayId;
            return target <= 0 ? null : SLOTS.get(target);
        }
    }

    static void validateDisplayParams(int w, int h, int dpi) {
        if (w < 320 || h < 320 || w > MAX_DIMENSION || h > MAX_DIMENSION
                || (long) w * h > MAX_PIXELS) {
            throw new IllegalArgumentException("INVALID_SIZE " + w + "x" + h
                    + " (max " + MAX_DIMENSION + " per side, " + MAX_PIXELS + " pixels)");
        }
        if (dpi < 120 || dpi > 640) {
            throw new IllegalArgumentException("INVALID_DPI " + dpi);
        }
    }

    void initDisplayManager(Context context, Handler mainHandler,
                            BooleanSupplier isRunning,
                            ErrorReporter errorReporter,
                            SlotStoppedListener stoppedListener) {
        displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager == null) {
            throw new IllegalStateException("DISPLAY_MANAGER_UNAVAILABLE");
        }
        displayListener = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) { }
            @Override public void onDisplayChanged(int id) { }
            @Override
            public void onDisplayRemoved(int id) {
                if (isRunning.getAsBoolean() && contains(id)) {
                    spawnStopWorker(stoppedListener, id, "display_removed", "droidhand-vscreen-removed");
                }
            }
        };
        try {
            displayManager.registerDisplayListener(displayListener, mainHandler);
        } catch (Throwable t) {
            errorReporter.report(t);
        }
    }

    void unregisterDisplayListener() {
        try {
            if (displayManager != null && displayListener != null) {
                displayManager.unregisterDisplayListener(displayListener);
                displayListener = null;
            }
        } catch (Throwable ignored) {
            // 关闭清理阶段忽略注销监听异常
        }
    }

    DisplaySlot createSlot(Context context, Handler mainHandler,
                           int w, int h, int dpi, boolean independentPower,
                           BooleanSupplier isRunning,
                           FrameListener frameListener,
                           ErrorReporter errorReporter,
                           SlotStoppedListener stoppedListener) throws Exception {
        validateDisplayParams(w, h, dpi);
        synchronized (SLOTS_LOCK) {
            if (SLOTS.size() >= maxSlots) {
                throw new IllegalStateException("SLOT_LIMIT_REACHED");
            }
        }
        final DisplaySlot slot = new DisplaySlot(w, h, dpi, independentPower);
        slot.reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        slot.frameThread = new HandlerThread("droidhand-vscreen-frames");
        slot.frameThread.start();
        Handler frameHandler = new Handler(slot.frameThread.getLooper());
        slot.reader.setOnImageAvailableListener(
                src -> frameListener.onImageAvailable(slot, src), frameHandler);

        VirtualDisplay.Callback displayCallback = new VirtualDisplay.Callback() {
            @Override public void onPaused() { slot.displayPaused = true; }
            @Override public void onResumed() { slot.displayPaused = false; }
            @Override
            public void onStopped() {
                slot.displayPaused = true;
                if (isRunning.getAsBoolean() && slot.displayId > 0) {
                    spawnStopWorker(stoppedListener, slot.displayId, "display_stopped",
                            "droidhand-vscreen-stopped");
                }
            }
        };

        FlagPlan plan = buildDisplayFlags(context, independentPower);
        slot.missingFlags = plan.missingFlags;

        VirtualDisplay createdVd = createVirtualDisplayWithFallback(
                slot, w, h, dpi, plan, displayCallback, mainHandler, errorReporter);
        if (createdVd == null) {
            releaseSlotResources(slot);
            throw new IllegalStateException("DISPLAY_CREATE_NULL");
        }
        slot.virtualDisplay = createdVd;
        Display created = createdVd.getDisplay();
        slot.displayId = created == null ? -1 : created.getDisplayId();
        if (slot.displayId <= 0) {
            releaseSlotResources(slot);
            throw new IllegalStateException("DISPLAY_CREATE_INVALID_ID");
        }

        registerSlot(slot);
        return slot;
    }

    private static void spawnStopWorker(SlotStoppedListener listener, int displayId,
                                        String reason, String threadName) {
        Thread t = new Thread(() -> listener.onSlotStopped(displayId, reason), threadName);
        t.setDaemon(true);
        t.start();
    }

    /** 锁内登记已创建槽位；并发达上限时在锁外释放资源，避免持 SLOTS_LOCK 阻塞。 */
    void registerSlot(DisplaySlot slot) {
        boolean limitReached = false;
        synchronized (SLOTS_LOCK) {
            if (SLOTS.size() >= maxSlots) {
                limitReached = true;
            } else {
                SLOTS.put(slot.displayId, slot);
                if (primaryDisplayId <= 0) {
                    primaryDisplayId = slot.displayId;
                }
            }
        }
        if (limitReached) {
            releaseSlotResources(slot);
            throw new IllegalStateException("SLOT_LIMIT_REACHED");
        }
    }

    /** 仅在锁内摘除目标槽位并重选首槽，返回原子快照，绝不在锁内释放资源。 */
    DetachResult detach(int requestedDisplayId) {
        synchronized (SLOTS_LOCK) {
            int targetId = requestedDisplayId > 0 ? requestedDisplayId : primaryDisplayId;
            if (targetId <= 0) {
                return new DetachResult(null, targetId, SLOTS.size(), primaryDisplayId);
            }
            DisplaySlot removed = SLOTS.remove(targetId);
            if (removed == null) {
                return new DetachResult(null, targetId, SLOTS.size(), primaryDisplayId);
            }
            if (targetId == primaryDisplayId) {
                primaryDisplayId = SLOTS.isEmpty() ? -1 : SLOTS.keySet().iterator().next();
            }
            return new DetachResult(removed, targetId, SLOTS.size(), primaryDisplayId);
        }
    }

    /** 统一正常摘除入口：先在锁内摘除快照，再在锁外释放资源。 */
    DetachResult detachAndRelease(int requestedDisplayId) {
        DetachResult result = detach(requestedDisplayId);
        if (result.removed != null) {
            releaseSlotResources(result.removed);
        }
        return result;
    }

    /** 锁内摘除全部槽位快照并清空集合，供有序关闭在锁外批量回收。 */
    List<DisplaySlot> drainAll() {
        synchronized (SLOTS_LOCK) {
            List<DisplaySlot> snapshot = new ArrayList<>(SLOTS.values());
            SLOTS.clear();
            primaryDisplayId = -1;
            return snapshot;
        }
    }

    int drainAllAndRelease() {
        List<DisplaySlot> toRelease = drainAll();
        for (DisplaySlot slot : toRelease) {
            releaseSlotResources(slot);
        }
        return toRelease.size();
    }

    JSONObject setSlotIdle(int requestedDisplayId, boolean idle) throws JSONException {
        DisplaySlot slot = resolveSlot(requestedDisplayId);
        if (slot == null || slot.destroyed) {
            JSONObject err = Json.error("display_not_found");
            err.put("display_id", requestedDisplayId);
            return err;
        }
        if (slot.idleBridge != null) {
            slot.idleBridge.setIdle(idle);
        } else {
            if (slot.virtualDisplay == null || slot.reader == null) {
                return Json.error("display_not_found");
            }
            slot.virtualDisplay.setSurface(idle ? null : slot.reader.getSurface());
        }
        slot.idleSurface = idle;
        JSONObject res = Json.ok();
        res.put("display_id", slot.displayId);
        res.put("idle_surface", idle);
        return res;
    }

    JSONObject slotsListJson() throws JSONException {
        JSONArray arr = slotsSummaryArray();
        JSONObject res = Json.ok();
        res.put("max_slots", maxSlots);
        res.put("primary_display_id", primaryDisplayId);
        res.put("count", arr.length());
        res.put("slots", arr);
        return res;
    }

    JSONArray slotsSummaryArray() throws JSONException {
        JSONArray arr = new JSONArray();
        for (DisplaySlot slot : snapshotSlots()) {
            arr.put(slotSummaryJson(slot));
        }
        return arr;
    }

    static JSONObject slotSummaryJson(DisplaySlot slot) throws JSONException {
        JSONObject item = new JSONObject();
        item.put("display_id", slot.displayId);
        item.put("width", slot.slotWidth);
        item.put("height", slot.slotHeight);
        item.put("density", slot.slotDensity);
        item.put("independent_power", slot.independentPower);
        item.put("paused", slot.displayPaused);
        item.put("idle_surface", slot.idleSurface);
        item.put("display_state", displayState(slot));
        CoreFrames.putFrameSummary(slot, item);
        item.put("missing_display_flags", slot.missingFlags);
        return item;
    }

    static String displayState(DisplaySlot slot) {
        try {
            if (slot == null || slot.virtualDisplay == null
                    || slot.virtualDisplay.getDisplay() == null) {
                return "unknown";
            }
            int state = slot.virtualDisplay.getDisplay().getState();
            switch (state) {
                case Display.STATE_ON: return "on";
                case Display.STATE_OFF: return "off";
                case Display.STATE_DOZE: return "doze";
                case Display.STATE_DOZE_SUSPEND: return "doze_suspend";
                default: return "state_" + state;
            }
        } catch (Throwable t) {
            return "unknown";
        }
    }

    static void releaseSlotResources(DisplaySlot slot) {
        if (slot == null) {
            return;
        }
        slot.destroyed = true;
        try {
            if (slot.virtualDisplay != null) {
                slot.virtualDisplay.release();
                slot.virtualDisplay = null;
            }
        } catch (Throwable ignored) {
            // 释放 VirtualDisplay 阶段忽略异常，确保后续资源继续清理
        }
        try {
            if (slot.reader != null) {
                slot.reader.close();
                slot.reader = null;
            }
        } catch (Throwable ignored) {
            // 关闭 ImageReader 阶段忽略异常
        }
        synchronized (slot.FRAME_LOCK) {
            if (slot.pendingImage != null) {
                try {
                    slot.pendingImage.close();
                } catch (Throwable ignored) {
                    // 关闭挂起帧阶段忽略异常
                }
                slot.pendingImage = null;
            }
            slot.FRAME_LOCK.notifyAll();
        }
        if (slot.releaseObserver != null) {
            slot.releaseObserver.onBeforeAcquireSnapshotLock(slot);
        }
        boolean locked = false;
        try {
            locked = slot.snapshotLock.tryAcquire(
                    slot.snapshotReleaseWaitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            if (locked) {
                try {
                    if (slot.paddedFrame != null && !slot.paddedFrame.isRecycled()) {
                        slot.paddedFrame.recycle();
                    }
                } catch (Throwable ignored) {
                    // 回收 paddedFrame 阶段忽略异常
                }
                try {
                    if (slot.workBitmap != null && !slot.workBitmap.isRecycled()) {
                        slot.workBitmap.recycle();
                    }
                } catch (Throwable ignored) {
                    // 回收 workBitmap 阶段忽略异常
                }
                try {
                    if (slot.dhashBitmap != null && !slot.dhashBitmap.isRecycled()) {
                        slot.dhashBitmap.recycle();
                    }
                } catch (Throwable ignored) {
                    // 回收 dhashBitmap 阶段忽略异常
                }
            }
            if (slot.releaseObserver != null) {
                slot.releaseObserver.onSnapshotLockResult(slot, locked);
            }
            slot.paddedFrame = null;
            slot.workBitmap = null;
            slot.workCanvas = null;
            slot.dhashBitmap = null;
            slot.dhashCanvas = null;
            slot.fallbackStaging = null;
            slot.encodedBytes = null;
            slot.encodedCacheKey = null;
        } finally {
            if (locked) {
                slot.snapshotLock.release();
            }
        }
        try {
            if (slot.frameThread != null) {
                slot.frameThread.quitSafely();
                slot.frameThread = null;
            }
        } catch (Throwable ignored) {
            // 退出帧线程阶段忽略异常
        }
    }

    private static boolean hasPermission(Context context, String perm) {
        try {
            return context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            // 权限查询异常时保守降级为未授予
            return false;
        }
    }

    private static FlagPlan buildDisplayFlags(Context context, boolean independentPower) {
        FlagPlan plan = new FlagPlan();
        List<String> absent = new ArrayList<>();
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | flag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", absent)
                | flag("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL", absent);

        boolean trusted = hasPermission(context, "android.permission.ADD_TRUSTED_DISPLAY");
        int trustedFlag = 0;
        int ownFocusFlag = 0;
        if (trusted) {
            trustedFlag = flag("VIRTUAL_DISPLAY_FLAG_TRUSTED", absent);
            flags |= trustedFlag;
            if (Build.VERSION.SDK_INT >= 34) {
                ownFocusFlag = flag("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS", absent);
                flags |= ownFocusFlag;
            }
        }

        int ownDisplayGroupFlag = 0;
        int alwaysUnlockedFlag = 0;
        if (independentPower) {
            ownDisplayGroupFlag = flag("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP", absent);
            flags |= ownDisplayGroupFlag;
            if (hasPermission(context, "android.permission.ADD_ALWAYS_UNLOCKED_DISPLAY")) {
                alwaysUnlockedFlag = flag("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", absent);
                flags |= alwaysUnlockedFlag;
            }
        }
        plan.flags = flags;
        plan.trusted = trusted;
        plan.trustedFlag = trustedFlag;
        plan.ownFocusFlag = ownFocusFlag;
        plan.ownDisplayGroupFlag = ownDisplayGroupFlag;
        plan.alwaysUnlockedFlag = alwaysUnlockedFlag;
        plan.missingFlags = String.join(",", absent);
        return plan;
    }

    private VirtualDisplay openDisplay(DisplaySlot slot, int w, int h, int dpi, int flags,
                                       VirtualDisplay.Callback cb, Handler mainHandler) {
        return displayManager.createVirtualDisplay(
                DISPLAY_NAME, w, h, dpi, slot.reader.getSurface(), flags, cb, mainHandler);
    }

    private VirtualDisplay createVirtualDisplayWithFallback(
            DisplaySlot slot, int w, int h, int dpi, FlagPlan plan,
            VirtualDisplay.Callback cb, Handler mainHandler, ErrorReporter errorReporter) {
        int flags = plan.flags;
        int trustedFlag = plan.trustedFlag;
        int ownFocusFlag = plan.ownFocusFlag;
        try {
            return openDisplay(slot, w, h, dpi, flags, cb, mainHandler);
        } catch (SecurityException | IllegalArgumentException denied) {
            errorReporter.report(denied);
            try {
                if ((flags & (plan.ownDisplayGroupFlag | plan.alwaysUnlockedFlag)) != 0) {
                    flags &= ~(plan.ownDisplayGroupFlag | plan.alwaysUnlockedFlag);
                    try {
                        return openDisplay(slot, w, h, dpi, flags, cb, mainHandler);
                    } catch (SecurityException | IllegalArgumentException denied2) {
                        if (!plan.trusted) {
                            throw denied2;
                        }
                        errorReporter.report(denied2);
                        flags &= ~(trustedFlag | ownFocusFlag);
                        return openDisplay(slot, w, h, dpi, flags, cb, mainHandler);
                    }
                }
                if (!plan.trusted) {
                    throw denied;
                }
                // TRUSTED / OWN_FOCUS 被 ROM 拒绝时同时清除两者，退回普通 public 显示。
                flags &= ~(trustedFlag | ownFocusFlag);
                return openDisplay(slot, w, h, dpi, flags, cb, mainHandler);
            } catch (RuntimeException | Error fail) {
                releaseSlotResources(slot);
                throw fail;
            }
        }
    }

    private static int flag(String name, List<String> absent) {
        try {
            Field field = DisplayManager.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.getInt(null);
        } catch (Throwable t) {
            absent.add(name);
            switch (name) {
                case "VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH": return 1 << 6;
                case "VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL": return 1 << 8;
                case "VIRTUAL_DISPLAY_FLAG_TRUSTED": return 1 << 10;
                case "VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP": return 1 << 11;
                case "VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED": return 1 << 12;
                case "VIRTUAL_DISPLAY_FLAG_OWN_FOCUS": return 1 << 14;
                default: return 0;
            }
        }
    }
}
