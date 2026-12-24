package ha.chi.neo.ui.theme;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.widget.ImageView;

import ha.chi.neo.NativeHostBridge;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 矢量图标解析与着色缓存：
 * - applyTo(ImageView) 优先共享未 mutate 的 ConstantState + ImageView.setImageTintList，避免批量复制 VectorDrawable 树；
 * - get(Context, name, tint) 返回独立 .mutate() + .setTint() 实例供复合作图/CompoundDrawable 使用。
 */
public final class ThemeIcons {
    private static final int MAX_CACHE_ENTRIES = 128;
    private static final Map<String, Drawable.ConstantState> BASE_CACHE = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Drawable.ConstantState> eldest) {
            return size() > MAX_CACHE_ENTRIES;
        }
    };

    private ThemeIcons() {}

    public static Drawable get(Context ctx, String name, int tintColor) {
        Drawable base = newBaseDrawable(ctx, name);
        if (base == null) return null;
        Drawable tinted = base.mutate();
        tinted.setTint(tintColor);
        return tinted;
    }

    public static boolean applyTo(ImageView iv, String name, int tintColor) {
        if (iv == null) return false;
        Drawable base = newBaseDrawable(iv.getContext(), name);
        if (base == null) return false;
        iv.setImageDrawable(base);
        iv.setImageTintList(ColorStateList.valueOf(tintColor));
        return true;
    }

    public static void clearCache() {
        synchronized (BASE_CACHE) {
            BASE_CACHE.clear();
        }
    }

    private static Drawable newBaseDrawable(Context ctx, String name) {
        if (ctx == null || name == null || name.isEmpty()) return null;
        Drawable.ConstantState cs;
        synchronized (BASE_CACHE) {
            cs = BASE_CACHE.get(name);
        }
        if (cs != null) {
            return cs.newDrawable(ctx.getResources());
        }
        int id = NativeHostBridge.drawableId(ctx, name);
        if (id == 0) return null;
        Drawable loaded;
        try {
            loaded = ctx.getDrawable(id);
        } catch (Exception ignored) {
            /* 资源缺失或宿主机 Stub 环境下安全返回 null */
            return null;
        }
        if (loaded == null) return null;
        Drawable.ConstantState fresh = loaded.getConstantState();
        if (fresh != null) {
            synchronized (BASE_CACHE) {
                BASE_CACHE.put(name, fresh);
            }
            return fresh.newDrawable(ctx.getResources());
        }
        return loaded;
    }
}
