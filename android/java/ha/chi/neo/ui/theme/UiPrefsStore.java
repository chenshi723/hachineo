package ha.chi.neo.ui.theme;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.UiPrefsCodec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 原生偏好与草稿存储（零数据丢失兼容 native_surface_ls_v1 / native_surface_drafts_v1，
 * 并与 "ui" SharedPreferences 及 UiMotion 保持锁步同步）。
 */
public final class UiPrefsStore {
    public static final String PREF_LS = "native_surface_ls_v1";
    public static final String PREF_DRAFTS = "native_surface_drafts_v1";

    public interface Listener {
        void onPrefChanged(String key, String value);
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Object UI_SYNC_LOCK = new Object();
    private static final Object DRAFT_LOCK = new Object();
    private static final AtomicLong UI_EDIT_GEN = new AtomicLong(0L);
    private static volatile Handler mainHandler;

    private UiPrefsStore() {}

    public static void addListener(Listener listener) {
        if (listener != null && !LISTENERS.contains(listener)) LISTENERS.add(listener);
    }

    public static void removeListener(Listener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    public static SharedPreferences lsPrefs(Context ctx) {
        return appContext(ctx).getSharedPreferences(PREF_LS, Context.MODE_PRIVATE);
    }

    public static SharedPreferences draftPrefs(Context ctx) {
        return appContext(ctx).getSharedPreferences(PREF_DRAFTS, Context.MODE_PRIVATE);
    }

    public static String getString(Context ctx, String key, String def) {
        if (ctx == null || key == null || key.isEmpty()) return def;
        if (UiPrefsCodec.isDraftKey(key)) {
            synchronized (DRAFT_LOCK) {
                String val = draftPrefs(ctx).getString(key, def);
                return val == null ? def : val;
            }
        }
        String val = lsPrefs(ctx).getString(key, def);
        return val == null ? def : val;
    }

    public static long uiEditGeneration() { return UI_EDIT_GEN.get(); }

    public static void putString(Context ctx, String key, String value) {
        if (ctx == null || key == null || key.isEmpty()) return;
        if (UiPrefsCodec.isDraftKey(key)) { saveDraftByKey(ctx, key, value); return; }
        if (!UiPrefsCodec.isAllowedPref(key, value)) return;
        if ("cc.ui".equals(key)) {
            synchronized (UI_SYNC_LOCK) {
                UI_EDIT_GEN.incrementAndGet();
                writeLsPref(ctx, key, value);
            }
        } else {
            writeLsPref(ctx, key, value);
        }
    }

    /** 仅当本地 cc.ui 未在远端拉取期间被更新时应用远端快照，防止旧 GET /api/ui 覆盖新本地修改。 */
    public static boolean applyRemoteUiJsonIfUnchanged(Context ctx, String mergedJson, long expectedGen) {
        if (ctx == null || mergedJson == null || !UiPrefsCodec.isAllowedPref("cc.ui", mergedJson)) return false;
        synchronized (UI_SYNC_LOCK) {
            if (UI_EDIT_GEN.get() != expectedGen) return false;
            writeLsPref(ctx, "cc.ui", mergedJson);
            return true;
        }
    }

    private static void writeLsPref(Context ctx, String key, String value) {
        SharedPreferences.Editor ed = lsPrefs(ctx).edit();
        if (value == null) ed.remove(key); else ed.putString(key, value);
        if ("ccapp.lang".equals(key)) ed.commit(); else ed.apply();
        syncMirror(ctx, key, value);
        dispatchChanged(key, value);
    }

    public static void remove(Context ctx, String key) { putString(ctx, key, null); }

    public static String getDraft(Context ctx, String path) {
        if (ctx == null || path == null || path.isEmpty()) return null;
        synchronized (DRAFT_LOCK) {
            SharedPreferences dp = draftPrefs(ctx);
            for (String alias : UiPrefsCodec.draftAliasPaths(path)) {
                for (String prefix : new String[] { UiPrefsCodec.DRAFT_KEY_PREFIX, UiPrefsCodec.VW_DRAFT_KEY_PREFIX }) {
                    String k = prefix + alias;
                    if (UiPrefsCodec.isDraftKey(k)) {
                        String v = dp.getString(k, null);
                        if (v != null && UiPrefsCodec.isAllowedPref(k, v)) return v;
                    }
                }
            }
            return null;
        }
    }

    public static void saveDraft(Context ctx, String path, String jsonOrNull) {
        if (ctx == null || path == null || path.isEmpty()) return;
        String key = UiPrefsCodec.draftKeyForPath(path);
        if (!key.isEmpty()) saveDraftByKey(ctx, key, jsonOrNull);
    }

    public static String getUiJson(Context ctx) {
        String raw = getString(ctx, "cc.ui", "{}");
        return (raw == null || raw.isEmpty()) ? "{}" : raw;
    }

    public static void updateUiField(Context ctx, String field, Object val) {
        if (ctx == null || field == null || field.isEmpty()) return;
        putString(ctx, "cc.ui", UiPrefsCodec.withUiField(getUiJson(ctx), field, val));
    }

    private static void saveDraftByKey(Context ctx, String key, String value) {
        boolean evict;
        synchronized (DRAFT_LOCK) {
            SharedPreferences sp = draftPrefs(ctx);
            Map<String, String> orig = new LinkedHashMap<>();
            for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
                if (e.getKey() != null && e.getValue() instanceof String s) orig.put(e.getKey(), s);
            }
            Map<String, String> cur = new LinkedHashMap<>(orig);
            evict = value == null || !UiPrefsCodec.isAllowedPref(key, value);
            List<String> aliasKeys = collectDraftAliasKeys(UiPrefsCodec.extractDraftPath(key));
            for (String ak : aliasKeys) if (evict || !ak.equals(key)) cur.remove(ak);
            Map<String, String> next = UiPrefsCodec.mergeDraftUpdate(
                cur, key, evict ? null : value, UiPrefsCodec.MAX_STORED_DRAFTS);
            SharedPreferences.Editor ed = sp.edit();
            for (String oldKey : orig.keySet()) if (!next.containsKey(oldKey)) ed.remove(oldKey);
            if (evict) {
                ed.remove(key);
                for (String ak : aliasKeys) ed.remove(ak);
            } else if (next.containsKey(key)) {
                ed.putString(key, value);
            }
            ed.apply();
        }
        dispatchChanged(key, evict ? null : value);
    }

    private static List<String> collectDraftAliasKeys(String path) {
        List<String> out = new ArrayList<>(4);
        if (path == null || path.isEmpty()) return out;
        for (String alias : UiPrefsCodec.draftAliasPaths(path)) {
            String pKey = UiPrefsCodec.DRAFT_KEY_PREFIX + alias;
            if (UiPrefsCodec.isDraftKey(pKey)) out.add(pKey);
            String vKey = UiPrefsCodec.VW_DRAFT_KEY_PREFIX + alias;
            if (UiPrefsCodec.isDraftKey(vKey)) out.add(vKey);
        }
        return out;
    }

    private static void syncMirror(Context ctx, String key, String value) {
        switch (key) {
            case "ccapp.uifont" -> ThemePrefs.saveUiFont(ctx, value == null ? "cc" : value);
            case "ccapp.readfont" -> ThemePrefs.saveReadFont(ctx, value == null ? "serif" : value);
            case "ccapp.fs" -> ThemePrefs.saveFontSize(ctx, value == null ? "m" : value);
            case "ccapp.lang" -> NativeHostBridge.writeUiPref(
                ctx, "lang", (value == null || value.isEmpty()) ? "auto" : value);
            case "ccapp.theme" -> syncThemePref(ctx, value);
            case "cc.motion" -> UiMotion.setMode(UiPrefsCodec.normalizeMotionMode(value));
            case "cc.ui" -> syncUiJson(ctx, value);
            default -> { /* Non-mirrored pref stays only in native_surface_ls_v1 */ }
        }
    }

    private static void syncThemePref(Context ctx, String pref) {
        if (pref == null || pref.isEmpty()) return;
        String skin, mode;
        if (pref.startsWith("qs-")) { skin = ThemePrefs.SKIN_QIUSUO; mode = pref.substring(3); }
        else if (pref.startsWith("zy-")) { skin = ThemePrefs.SKIN_ZHUYUE; mode = pref.substring(3); }
        else if (pref.startsWith("sj-")) { skin = ThemePrefs.SKIN_SUJIAN; mode = pref.substring(3); }
        else if (pref.startsWith("gc-")) { skin = ThemePrefs.SKIN_SHISE; mode = pref.substring(3); }
        else if (pref.startsWith("ss-")) { skin = ThemePrefs.SKIN_SHISE; mode = pref.substring(3); }
        else if ("auto".equals(pref) || "light".equals(pref) || "dark".equals(pref)) {
            skin = ThemePrefs.SKIN_SHISE; mode = pref;
        } else return;
        ThemePrefs.saveSkin(ctx, skin);
        ThemePrefs.saveMode(ctx, mode);
    }

    private static void syncUiJson(Context ctx, String value) {
        Map<String, Object> uiMap = UiPrefsCodec.parseUiMap(value);
        Map<String, String> curUi = NativeHostBridge.readUiPrefs(ctx);
        String nextAccent = AccentAdjuster.normalizeHex6(MiniJson.str(uiMap, "accent", ""));
        String curAccent = AccentAdjuster.normalizeHex6(curUi.get(ThemePrefs.KEY_ACCENT));
        if (!nextAccent.equals(curAccent)) ThemePrefs.saveAccent(ctx, nextAccent);
        if (uiMap.containsKey("motion")) UiMotion.setMode(UiPrefsCodec.motionModeFromUi(uiMap));
    }

    private static void dispatchChanged(String key, String value) {
        if (LISTENERS.isEmpty() || key == null || key.isEmpty()) return;
        try {
            Looper main = Looper.getMainLooper();
            if (main == null || Looper.myLooper() == main) { notifyNow(key, value); return; }
            Handler h = mainHandler;
            if (h == null) { h = new Handler(main); mainHandler = h; }
            h.post(() -> notifyNow(key, value));
        } catch (RuntimeException e) {
            if ("Stub!".equals(e.getMessage())) notifyNow(key, value); else throw e;
        }
    }

    private static void notifyNow(String key, String value) {
        for (Listener l : LISTENERS) l.onPrefChanged(key, value);
    }

    private static Context appContext(Context ctx) {
        Context app = ctx.getApplicationContext();
        return app != null ? app : ctx;
    }
}
