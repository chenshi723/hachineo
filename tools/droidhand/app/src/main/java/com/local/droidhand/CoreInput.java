package com.local.droidhand;

import android.content.Context;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * 虚拟屏核心输入注入模块（R-136）：
 * - 独占串行输入锁 {@code INPUT_LOCK} 与进程内 {@link InputInjector} 反射缓存；
 * - 原样保留 InputManagerGlobal（API 34+）/ InputManager（API 30-33）/ InputEvent.setDisplayId
 *   和 KeyCharacterMap.VIRTUAL_KEYBOARD 系统版本适配及 /system/bin/input 兜底；
 * - 严格保留 key/text 显式 display=0 主屏特例，绝不将其泛化到手势动作。
 */
final class CoreInput {

    /** 归一化后的输入请求参数，将输入领域逻辑与 HTTP/Uri 解析解耦。 */
    static final class InputParams {
        int requestedDisplay = -1;
        String action = "";
        int x = Integer.MIN_VALUE, y = Integer.MIN_VALUE;
        int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE;
        int x2 = Integer.MIN_VALUE, y2 = Integer.MIN_VALUE;
        int cx = Integer.MIN_VALUE, cy = Integer.MIN_VALUE;
        boolean hasCtrlPt;
        float ctrlX, ctrlY, curve, scale, angle;
        float startDist = -1f, endDist = -1f;
        int duration = Integer.MIN_VALUE;
        int holdStart = 300, dwellEnd = 150;
        String keySpec = "", text = "";
        int explicitMeta;
    }

    /** 底层事件注入后端，默认直连 InputInjector 反射缓存；单测可注入替身验证分支与串行锁。 */
    interface Backend {
        boolean tap(Context ctx, int d, float x, float y, SlotRegistry.ErrorReporter err);
        boolean longpress(Context ctx, int d, float x, float y, int dur, SlotRegistry.ErrorReporter err);
        boolean swipe(Context ctx, int d, float x1, float y1, float x2, float y2, int dur,
                      float curve, boolean hasCtrl, float cx, float cy, SlotRegistry.ErrorReporter err);
        boolean drag(Context ctx, int d, float x1, float y1, float x2, float y2,
                     int hold, int dwell, int dur, SlotRegistry.ErrorReporter err);
        boolean pinch(Context ctx, int d, float cx, float cy, float sd, float ed,
                      float angle, int dur, SlotRegistry.ErrorReporter err);
        boolean key(Context ctx, int d, int code, int meta, SlotRegistry.ErrorReporter err);
        boolean text(Context ctx, int d, String text, SlotRegistry.ErrorReporter err);
    }

    private final Object INPUT_LOCK = new Object();
    private final Backend backend;
    private final CoreExec.Runner execRunner;

    CoreInput() {
        this(new InputInjector(), CoreExec.SYSTEM_RUNNER);
    }

    CoreInput(Backend backend, CoreExec.Runner execRunner) {
        this.backend = backend;
        this.execRunner = execRunner;
    }

    JSONObject inject(Context context, SlotRegistry slots, InputParams p,
                      SlotRegistry.ErrorReporter errorReporter) throws Exception {
        String action = p.action == null ? "" : p.action.toLowerCase(Locale.ROOT);
        // key / text 显式传 display_id=0 时允许注入主屏，其余动作必须命中有效虚拟屏槽位
        boolean allowDisplayZero = "key".equals(action) || "text".equals(action);
        int targetDisplayId;
        SlotRegistry.DisplaySlot slot = null;
        if (allowDisplayZero && p.requestedDisplay == 0) {
            targetDisplayId = 0;
        } else {
            slot = slots.resolveSlot(p.requestedDisplay);
            if (slot == null) {
                return Json.error("display_not_found");
            }
            targetDisplayId = slot.displayId;
        }

        if ("tap".equals(action) || "longpress".equals(action) || "long_press".equals(action)
                || "swipe".equals(action) || "drag".equals(action) || "pinch".equals(action)) {
            return executePointerAction(context, slot, targetDisplayId, action, p, errorReporter);
        }
        if ("key".equals(action)) {
            return executeKeyAction(context, targetDisplayId, p, errorReporter);
        }
        if ("text".equals(action)) {
            return executeTextAction(context, targetDisplayId, p, errorReporter);
        }
        JSONObject unknown = Json.error("unknown_action");
        unknown.put("supported", "tap,longpress,swipe,drag,pinch,key,text");
        return unknown;
    }

    private static JSONObject okResult(String action, String method, int targetDisplayId)
            throws Exception {
        return finish(action, method, targetDisplayId, new CoreExec.ExecResult(0, ""));
    }

    private static JSONObject finish(String action, String method, int targetDisplayId,
                                     CoreExec.ExecResult result) throws Exception {
        return (result.exit == 0 ? Json.ok() : Json.error("input_failed"))
                .put("action", action)
                .put("method", method)
                .put("display_id", targetDisplayId)
                .put("exit", result.exit)
                .put("output", CoreExec.trim(result.output, 800));
    }

    private JSONObject executePointerAction(Context ctx, SlotRegistry.DisplaySlot slot,
                                            int displayId, String action, InputParams p,
                                            SlotRegistry.ErrorReporter err) throws Exception {
        if ("tap".equals(action)) {
            if (!validPoint(slot, p.x, p.y)) return Json.error("invalid_coordinates");
            synchronized (INPUT_LOCK) {
                return backend.tap(ctx, displayId, p.x, p.y, err)
                        ? okResult(action, "input_manager", displayId)
                        : finish(action, "input_cli", displayId, execRunner.exec(6000L, "/system/bin/input",
                                "-d", String.valueOf(displayId), "tap", String.valueOf(p.x), String.valueOf(p.y)));
            }
        }
        if ("longpress".equals(action) || "long_press".equals(action)) {
            if (!validPoint(slot, p.x, p.y)) return Json.error("invalid_coordinates");
            int dur = clamp(p.duration == Integer.MIN_VALUE ? 800 : p.duration, 500, 3000);
            synchronized (INPUT_LOCK) {
                return backend.longpress(ctx, displayId, p.x, p.y, dur, err)
                        ? okResult(action, "input_manager", displayId)
                        : finish(action, "input_cli", displayId, execRunner.exec(8000L, "/system/bin/input",
                                "-d", String.valueOf(displayId), "swipe", String.valueOf(p.x), String.valueOf(p.y),
                                String.valueOf(p.x), String.valueOf(p.y), String.valueOf(dur)));
            }
        }
        if ("swipe".equals(action)) {
            if (!validPoint(slot, p.x1, p.y1) || !validPoint(slot, p.x2, p.y2)) {
                return Json.error("invalid_coordinates");
            }
            int dur = clamp(p.duration == Integer.MIN_VALUE ? 300 : p.duration, 50, 3000);
            synchronized (INPUT_LOCK) {
                return backend.swipe(ctx, displayId, p.x1, p.y1, p.x2, p.y2,
                                dur, p.curve, p.hasCtrlPt, p.ctrlX, p.ctrlY, err)
                        ? okResult(action, "input_manager", displayId)
                        : finish(action, "input_cli", displayId, execRunner.exec(8000L, "/system/bin/input",
                                "-d", String.valueOf(displayId), "swipe", String.valueOf(p.x1), String.valueOf(p.y1),
                                String.valueOf(p.x2), String.valueOf(p.y2), String.valueOf(dur)));
            }
        }
        if ("drag".equals(action)) {
            if (!validPoint(slot, p.x1, p.y1) || !validPoint(slot, p.x2, p.y2)) {
                return Json.error("invalid_coordinates");
            }
            int hold = clamp(p.holdStart, 50, 2000);
            int dwell = clamp(p.dwellEnd, 0, 2000);
            int dur = clamp(p.duration == Integer.MIN_VALUE ? 500 : p.duration, 80, 3000);
            synchronized (INPUT_LOCK) {
                return backend.drag(ctx, displayId, p.x1, p.y1, p.x2, p.y2, hold, dwell, dur, err)
                        ? okResult(action, "input_manager", displayId)
                        : finish(action, "input_cli", displayId,
                                new CoreExec.ExecResult(-1, "input_manager_drag_unavailable"));
            }
        }
        if (!validPoint(slot, p.cx, p.cy)) return Json.error("invalid_coordinates");
        float startDist = p.startDist;
        float endDist = p.endDist;
        if (startDist <= 0f || endDist <= 0f) {
            if (p.scale > 0f) {
                startDist = p.scale >= 1.0f ? 100f : 300f;
                endDist = p.scale >= 1.0f
                        ? Math.min(800f, 100f * p.scale)
                        : Math.max(20f, 300f * p.scale);
            } else {
                startDist = 120f;
                endDist = 260f;
            }
        }
        int dur = clamp(p.duration == Integer.MIN_VALUE ? 300 : p.duration, 80, 3000);
        synchronized (INPUT_LOCK) {
            return backend.pinch(ctx, displayId, p.cx, p.cy, startDist, endDist, p.angle, dur, err)
                    ? okResult(action, "input_manager", displayId)
                    : finish(action, "input_cli", displayId,
                            new CoreExec.ExecResult(-1, "input_manager_pinch_unavailable"));
        }
    }

    private JSONObject executeKeyAction(Context ctx, int displayId, InputParams p,
                                        SlotRegistry.ErrorReporter err) throws Exception {
        int[] parsed = parseKeySpec(p.keySpec, p.explicitMeta);
        int code = parsed[0];
        int metaState = parsed[1];
        if (code <= 0) {
            return Json.error("unknown_key").put("supported",
                    "back,home,recents,enter,delete,tab,escape,paste,up,down,left,right,ctrl+a/c/v/z");
        }
        synchronized (INPUT_LOCK) {
            if (backend.key(ctx, displayId, code, metaState, err)) {
                return okResult("key", "input_manager", displayId);
            }
            if (metaState == 0) {
                return finish("key", "input_cli", displayId, execRunner.exec(6000L, "/system/bin/input",
                        "-d", String.valueOf(displayId), "keyevent", String.valueOf(code)));
            }
            return finish("key", "input_cli", displayId,
                    new CoreExec.ExecResult(-1, "input_manager_meta_key_unavailable"));
        }
    }

    private JSONObject executeTextAction(Context ctx, int displayId, InputParams p,
                                         SlotRegistry.ErrorReporter err) throws Exception {
        String text = p.text == null ? "" : p.text;
        if (text.isEmpty()) return Json.error("missing_text");
        if (text.length() > 500) return Json.error("text_too_long");
        synchronized (INPUT_LOCK) {
            if (backend.text(ctx, displayId, text, err)) {
                return okResult("text", "key_character_map", displayId);
            }
            if (text.matches("[\\x20-\\x7E]{1,500}")) {
                return finish("text", "input_cli", displayId, execRunner.exec(6000L, "/system/bin/input",
                        "-d", String.valueOf(displayId), "text", text.replace(" ", "%s")));
            }
            return Json.error("text_requires_accessibility");
        }
    }

    static boolean validPoint(SlotRegistry.DisplaySlot slot, int x, int y) {
        return slot != null && x >= 0 && y >= 0 && x < slot.slotWidth && y < slot.slotHeight;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    static int[] parseKeySpec(String name, int initialMeta) throws VsCore.InvalidParameterException {
        String raw = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (raw.isEmpty()) {
            return new int[]{-1, initialMeta};
        }
        int meta = initialMeta;
        String base = raw;
        if (raw.contains("+")) {
            String[] parts = raw.split("\\+");
            base = parts[parts.length - 1].trim();
            for (int i = 0; i < parts.length - 1; i++) {
                String mod = parts[i].trim();
                switch (mod) {
                    case "ctrl":
                    case "control":
                        meta |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
                        break;
                    case "shift":
                        meta |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
                        break;
                    case "alt":
                        meta |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
                        break;
                    default:
                        return new int[]{-1, meta};
                }
            }
        }
        return new int[]{keyCode(base), meta};
    }

    static int keyCode(String name) throws VsCore.InvalidParameterException {
        String key = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (key.matches("\\d{1,5}")) {
            int parsed = Integer.parseInt(key);
            if (parsed <= 0) {
                throw new VsCore.InvalidParameterException("key code must be > 0");
            }
            return parsed;
        }
        switch (key) {
            case "back": return 4;
            case "home": return 3;
            case "recents":
            case "recent": return 187;
            case "enter": return 66;
            case "delete":
            case "del": return 67;
            case "tab": return 61;
            case "escape":
            case "esc": return 111;
            case "paste": return 279;
            case "up": return KeyEvent.KEYCODE_DPAD_UP;
            case "down": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "left": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "right": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "space": return KeyEvent.KEYCODE_SPACE;
            case "move_home": return KeyEvent.KEYCODE_MOVE_HOME;
            case "move_end":
            case "end": return KeyEvent.KEYCODE_MOVE_END;
            default:
                if (key.length() == 1 && key.charAt(0) >= 'a' && key.charAt(0) <= 'z') {
                    return KeyEvent.KEYCODE_A + (key.charAt(0) - 'a');
                }
                int fromStr = KeyEvent.keyCodeFromString("KEYCODE_" + key.toUpperCase(Locale.ROOT));
                return fromStr > 0 ? fromStr : -1;
        }
    }

    /**
     * 进程内输入注入器：反射 InputManagerGlobal（API 34+）/ InputManager（API 30-33）
     * 与 InputEvent.setDisplayId(int)，支持单指、多指 pinch、drag、Bezier 曲线、metaState 与 KCM 文本。
     */
    private static final class InputInjector implements Backend {
        private static final int MODE_WAIT_FOR_FINISH = 2;
        private static final int MODE_ASYNC = 0;
        private static final Object INIT_LOCK = new Object();
        private static boolean initialized;
        private static Object managerInstance;
        private static Method injectMethod;
        private static Method setDisplayIdMethod;
        private static KeyCharacterMap virtualKcm;

        private static boolean ensureReady(Context context, SlotRegistry.ErrorReporter err) {
            synchronized (INIT_LOCK) {
                if (initialized) {
                    return managerInstance != null && injectMethod != null && setDisplayIdMethod != null;
                }
                initialized = true;
                try {
                    setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
                    setDisplayIdMethod.setAccessible(true);
                    Object instance = null;
                    Method inject = null;
                    String[] classes = new String[] {
                            "android.hardware.input.InputManagerGlobal",
                            "android.hardware.input.InputManager"
                    };
                    for (String clsName : classes) {
                        try {
                            Class<?> cls = Class.forName(clsName);
                            Method getInst = cls.getMethod("getInstance");
                            getInst.setAccessible(true);
                            instance = getInst.invoke(null);
                            if (instance != null) {
                                inject = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
                                inject.setAccessible(true);
                                break;
                            }
                        } catch (Throwable ignored) {
                            // 跨 Android 版本尝试下一 InputManager 候选类
                            instance = null;
                            inject = null;
                        }
                    }
                    if (instance == null && context != null) {
                        Object svc = context.getSystemService(Context.INPUT_SERVICE);
                        if (svc != null) {
                            inject = svc.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
                            inject.setAccessible(true);
                            instance = svc;
                        }
                    }
                    managerInstance = instance;
                    injectMethod = inject;
                    return managerInstance != null && injectMethod != null;
                } catch (Throwable t) {
                    err.report(t);
                    managerInstance = null;
                    injectMethod = null;
                    return false;
                }
            }
        }

        @Override
        public boolean tap(Context ctx, int d, float x, float y, SlotRegistry.ErrorReporter err) {
            if (!ensureReady(ctx, err)) return false;
            try {
                long downTime = SystemClock.uptimeMillis();
                return injectMotion(d, downTime, downTime, MotionEvent.ACTION_DOWN, x, y, MODE_WAIT_FOR_FINISH)
                        && injectMotion(d, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, MODE_WAIT_FOR_FINISH);
            } catch (Throwable t) {
                return reportFailure(err, t);
            }
        }

        @Override
        public boolean longpress(Context ctx, int d, float x, float y, int durationMs,
                                 SlotRegistry.ErrorReporter err) {
            if (!ensureReady(ctx, err)) return false;
            try {
                long downTime = SystemClock.uptimeMillis();
                if (!injectMotion(d, downTime, downTime, MotionEvent.ACTION_DOWN, x, y, MODE_WAIT_FOR_FINISH)) return false;
                sleepQuietly(durationMs);
                return injectMotion(d, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, MODE_WAIT_FOR_FINISH);
            } catch (Throwable t) {
                return reportFailure(err, t);
            }
        }

        @Override
        public boolean swipe(Context ctx, int d, float x1, float y1, float x2, float y2,
                             int durationMs, float curve, boolean hasCtrlPt, float ctrlX, float ctrlY,
                             SlotRegistry.ErrorReporter err) {
            if (!ensureReady(ctx, err)) return false;
            try {
                boolean curved = hasCtrlPt || Math.abs(curve) > 0.5f;
                float cx = ctrlX, cy = ctrlY;
                if (!hasCtrlPt && curved) {
                    float dx = x2 - x1, dy = y2 - y1;
                    float len = (float) Math.hypot(dx, dy);
                    if (len > 1f) {
                        cx = (x1 + x2) * 0.5f - (dy / len) * curve;
                        cy = (y1 + y2) * 0.5f + (dx / len) * curve;
                    } else {
                        curved = false;
                    }
                }
                int steps = clamp(durationMs / 16, 4, 60);
                long downTime = SystemClock.uptimeMillis();
                if (!injectMotion(d, downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, MODE_WAIT_FOR_FINISH)) return false;
                for (int i = 1; i <= steps; i++) {
                    sleepQuietly(downTime + (long) durationMs * i / steps - SystemClock.uptimeMillis());
                    float t = i / (float) steps;
                    float u = 1f - t;
                    float x = curved ? (u * u * x1 + 2f * u * t * cx + t * t * x2) : (x1 + (x2 - x1) * t);
                    float y = curved ? (u * u * y1 + 2f * u * t * cy + t * t * y2) : (y1 + (y2 - y1) * t);
                    if (!injectMotion(d, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y, MODE_ASYNC)) return false;
                }
                return injectMotion(d, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2, MODE_WAIT_FOR_FINISH);
            } catch (Throwable t) {
                return reportFailure(err, t);
            }
        }

        @Override
        public boolean drag(Context ctx, int d, float x1, float y1, float x2, float y2,
                            int holdStartMs, int dwellEndMs, int durationMs,
                            SlotRegistry.ErrorReporter err) {
            if (!ensureReady(ctx, err)) return false;
            try {
                long downTime = SystemClock.uptimeMillis();
                if (!injectMotion(d, downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, MODE_WAIT_FOR_FINISH)) return false;
                sleepQuietly(holdStartMs);
                int steps = clamp(durationMs / 16, 6, 60);
                long moveStart = SystemClock.uptimeMillis();
                for (int i = 1; i <= steps; i++) {
                    sleepQuietly(moveStart + (long) durationMs * i / steps - SystemClock.uptimeMillis());
                    float t = i / (float) steps;
                    float eased = t * t * (3f - 2f * t);
                    if (!injectMotion(d, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
                            x1 + (x2 - x1) * eased, y1 + (y2 - y1) * eased, MODE_ASYNC)) return false;
                }
                sleepQuietly(dwellEndMs);
                return injectMotion(d, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2, MODE_WAIT_FOR_FINISH);
            } catch (Throwable t) {
                return reportFailure(err, t);
            }
        }

        @Override
        public boolean pinch(Context ctx, int d, float cx, float cy, float startDist, float endDist,
                             float angleDeg, int durationMs, SlotRegistry.ErrorReporter err) {
            if (!ensureReady(ctx, err)) return false;
            try {
                double rad = Math.toRadians(angleDeg);
                float cos = (float) Math.cos(rad), sin = (float) Math.sin(rad);
                float hs = startDist * 0.5f;
                float curX0 = cx - hs * cos, curY0 = cy - hs * sin;
                float curX1 = cx + hs * cos, curY1 = cy + hs * sin;
                long downTime = SystemClock.uptimeMillis();
                if (!injectMotion(d, downTime, downTime, MotionEvent.ACTION_DOWN, curX0, curY0, MODE_WAIT_FOR_FINISH)) return false;
                int ptrDown = MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                if (!injectTwoFingerMotion(d, downTime, SystemClock.uptimeMillis(),
                        ptrDown, curX0, curY0, curX1, curY1, MODE_WAIT_FOR_FINISH)) return false;
                int steps = clamp(durationMs / 16, 6, 60);
                long moveStart = SystemClock.uptimeMillis();
                for (int i = 1; i <= steps; i++) {
                    sleepQuietly(moveStart + (long) durationMs * i / steps - SystemClock.uptimeMillis());
                    float half = (startDist + (endDist - startDist) * (i / (float) steps)) * 0.5f;
                    curX0 = cx - half * cos;
                    curY0 = cy - half * sin;
                    curX1 = cx + half * cos;
                    curY1 = cy + half * sin;
                    if (!injectTwoFingerMotion(d, downTime, SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_MOVE, curX0, curY0, curX1, curY1, MODE_ASYNC)) return false;
                }
                int ptrUp = MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                if (!injectTwoFingerMotion(d, downTime, SystemClock.uptimeMillis(),
                        ptrUp, curX0, curY0, curX1, curY1, MODE_WAIT_FOR_FINISH)) return false;
                return injectMotion(d, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, curX0, curY0, MODE_WAIT_FOR_FINISH);
            } catch (Throwable t) {
                return reportFailure(err, t);
            }
        }

        @Override
        public boolean key(Context ctx, int d, int keyCode, int metaState,
                           SlotRegistry.ErrorReporter err) {
            if (!ensureReady(ctx, err)) return false;
            try {
                long downTime = SystemClock.uptimeMillis();
                return injectKey(d, downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, metaState)
                        && injectKey(d, downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, metaState);
            } catch (Throwable t) {
                return reportFailure(err, t);
            }
        }

        @Override
        public boolean text(Context ctx, int d, String text, SlotRegistry.ErrorReporter err) {
            if (!ensureReady(ctx, err) || text == null || text.isEmpty()) return false;
            try {
                if (virtualKcm == null) {
                    virtualKcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
                }
                KeyEvent[] events = virtualKcm.getEvents(text.toCharArray());
                if (events == null || events.length == 0) return false;
                long baseTime = SystemClock.uptimeMillis();
                for (int i = 0; i < events.length; i++) {
                    KeyEvent src = events[i];
                    KeyEvent ev = new KeyEvent(baseTime, baseTime + i, src.getAction(), src.getKeyCode(),
                            src.getRepeatCount(), src.getMetaState(), KeyCharacterMap.VIRTUAL_KEYBOARD,
                            0, src.getFlags(), InputDevice.SOURCE_KEYBOARD);
                    setDisplayIdMethod.invoke(ev, d);
                    if (!Boolean.TRUE.equals(injectMethod.invoke(managerInstance, ev, MODE_WAIT_FOR_FINISH))) {
                        return false;
                    }
                }
                return true;
            } catch (Throwable t) {
                return reportFailure(err, t);
            }
        }

        private static boolean reportFailure(SlotRegistry.ErrorReporter err, Throwable t) {
            err.report(t);
            return false;
        }

        private static boolean injectMotion(int d, long downTime, long eventTime,
                                            int action, float x, float y, int mode) throws Exception {
            float pressure = action == MotionEvent.ACTION_UP ? 0.0f : 1.0f;
            MotionEvent event = MotionEvent.obtain(
                    downTime, eventTime, action, x, y, pressure, 1.0f, 0, 1.0f, 1.0f, 0, 0);
            try {
                event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                setDisplayIdMethod.invoke(event, d);
                return Boolean.TRUE.equals(injectMethod.invoke(managerInstance, event, mode));
            } finally {
                event.recycle();
            }
        }

        private static boolean injectTwoFingerMotion(int d, long downTime, long eventTime, int action,
                                                     float x0, float y0, float x1, float y1, int mode)
                throws Exception {
            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[2];
            for (int i = 0; i < 2; i++) {
                props[i] = new MotionEvent.PointerProperties();
                props[i].id = i;
                props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            }
            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[2];
            coords[0] = pointerCoord(x0, y0);
            coords[1] = pointerCoord(x1, y1);
            MotionEvent event = MotionEvent.obtain(downTime, eventTime, action, 2, props, coords,
                    0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            try {
                setDisplayIdMethod.invoke(event, d);
                return Boolean.TRUE.equals(injectMethod.invoke(managerInstance, event, mode));
            } finally {
                event.recycle();
            }
        }

        private static MotionEvent.PointerCoords pointerCoord(float x, float y) {
            MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
            c.x = x;
            c.y = y;
            c.pressure = 1.0f;
            c.size = 1.0f;
            return c;
        }

        private static boolean injectKey(int d, long downTime, long eventTime,
                                         int action, int keyCode, int metaState) throws Exception {
            KeyEvent event = new KeyEvent(downTime, eventTime, action, keyCode, 0, metaState,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
            setDisplayIdMethod.invoke(event, d);
            return Boolean.TRUE.equals(injectMethod.invoke(managerInstance, event, MODE_WAIT_FOR_FINISH));
        }

        private static void sleepQuietly(long ms) {
            if (ms <= 0L) return;
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
