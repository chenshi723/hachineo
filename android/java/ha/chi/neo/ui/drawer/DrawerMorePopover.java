package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/** 左栏抽屉底部账户应用图标头像构造器（原「更多」浮卡已改为 DrawerNavViews 内联手风琴）。 */
final class DrawerMorePopover {
    private static final int AVATAR_MAX_DIM = 8192;
    private static final long AVATAR_MAX_PIXELS = 16_000_000L;
    private static final int AVATAR_TARGET_PX = 128;
    private static final int AVATAR_MAX_DATA_URL_CHARS = 128 * 1024;
    private static final ExecutorService AVATAR_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "drawer-avatar-decode");
        t.setDaemon(true);
        return t;
    });

    private DrawerMorePopover() {}

    static final class AvatarBadge {
        final FrameLayout box;
        private final ImageView icon;
        private final TextView text;
        private final GradientDrawable fillDr = new GradientDrawable();
        private final Drawable defaultAppIcon;
        private final AtomicLong decodeGen = new AtomicLong(0L);
        private boolean showingImage, destroyed;
        private NativeTheme theme;
        private Bitmap currentBmp;
        private String lastDisplayName, lastAvatarUrl;

        private final FrameLayout.LayoutParams match = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);

        AvatarBadge(Context ctx, NativeTheme initTheme, String cleanTitle) {
            this.theme = initTheme;
            box = new FrameLayout(ctx);
            box.setBackground(fillDr);
            icon = new ImageView(ctx);
            icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
            icon.setClipToOutline(true);
            icon.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), view.getWidth() * 0.5f);
                }
            });
            defaultAppIcon = loadAppIconSafely(ctx);
            showingImage = defaultAppIcon != null;
            icon.setImageDrawable(defaultAppIcon);
            icon.setVisibility(showingImage ? View.VISIBLE : View.GONE);
            box.addView(icon, match);

            text = new TextView(ctx);
            text.setText(initialOf(cleanTitle));
            text.setGravity(Gravity.CENTER);
            text.setIncludeFontPadding(false);
            text.setVisibility(showingImage ? View.GONE : View.VISIBLE);
            box.addView(text, match);
        }

        void setProfile(String displayName, String avatarDataUrl) {
            if (destroyed) return;
            String dn = displayName == null ? "" : displayName;
            String av = avatarDataUrl == null ? "" : avatarDataUrl;
            if (dn.equals(lastDisplayName) && av.equals(lastAvatarUrl)) return;
            boolean avChanged = !av.equals(lastAvatarUrl);
            lastDisplayName = dn;
            lastAvatarUrl = av;
            if (!avChanged && av.startsWith("data:image/") && currentBmp != null) return;
            long gen = decodeGen.incrementAndGet();
            if (!av.startsWith("data:image/")) {
                applyFallbackVisual(dn);
                return;
            }
            if (currentBmp == null) applyFallbackVisual(dn);
            final Handler main = resolveMainHandler();
            AVATAR_IO.execute(() -> {
                Bitmap bmp = decodeDataUrl(av);
                Runnable apply = () -> {
                    if (destroyed || decodeGen.get() != gen) { recycleQuietly(bmp); return; }
                    if (bmp != null) {
                        currentBmp = bmp;
                        icon.setImageBitmap(bmp);
                        showingImage = true;
                        icon.setVisibility(View.VISIBLE);
                        text.setVisibility(View.GONE);
                        if (theme != null) applyTheme(theme);
                    } else {
                        applyFallbackVisual(dn);
                    }
                };
                if (main != null) main.post(apply); else apply.run();
            });
        }

        void destroy() {
            destroyed = true;
            decodeGen.incrementAndGet();
            icon.setImageDrawable(null);
            currentBmp = null;
        }

        private void applyFallbackVisual(String dn) {
            // 先解绑 ImageView 再释放引用，且不对曾交给 HWUI 的旧位图手动 recycle，避免 RenderThread 绘制已回收位图崩溃
            icon.setImageDrawable(null);
            currentBmp = null;
            if (!dn.trim().isEmpty() && !isDefaultBrandName(dn.trim())) {
                showingImage = false;
                text.setText(initialOf(dn));
                icon.setVisibility(View.GONE);
                text.setVisibility(View.VISIBLE);
            } else if (defaultAppIcon != null) {
                showingImage = true;
                icon.setImageDrawable(defaultAppIcon);
                icon.setVisibility(View.VISIBLE);
                text.setVisibility(View.GONE);
            } else {
                showingImage = false;
                text.setText(initialOf(dn));
                icon.setVisibility(View.GONE);
                text.setVisibility(View.VISIBLE);
            }
            if (theme != null) applyTheme(theme);
        }

        private static void recycleQuietly(Bitmap b) {
            if (b != null) { try { if (!b.isRecycled()) b.recycle(); } catch (Throwable ignored) { /* 释放未挂载的过期头像位图 */ } }
        }

        private static Handler resolveMainHandler() {
            try { Looper l = Looper.getMainLooper(); return l != null ? new Handler(l) : null; }
            catch (RuntimeException ignored) { /* 无头 JVM 桩环境直接同步回落 */ return null; }
        }

        private static boolean isDefaultBrandName(String trimmed) {
            if ("HachiNeo".equalsIgnoreCase(trimmed) || "HachiNeo dev".equalsIgnoreCase(trimmed)) return true;
            String label = NativeTheme.appLabel();
            return label != null && !label.isEmpty()
                && (label.equalsIgnoreCase(trimmed) || (label + " dev").equalsIgnoreCase(trimmed));
        }

        private static String initialOf(String s) {
            String t = s == null ? "" : s.trim();
            return t.isEmpty() ? "H" : t.substring(0, 1).toUpperCase(Locale.ROOT);
        }

        static Bitmap decodeDataUrl(String dataUrl) {
            if (dataUrl == null || dataUrl.length() > AVATAR_MAX_DATA_URL_CHARS || !dataUrl.startsWith("data:image/")) return null;
            int comma = dataUrl.indexOf(";base64,");
            if (comma < 0) return null;
            try {
                byte[] bytes = Base64.decode(dataUrl.substring(comma + 8), Base64.DEFAULT);
                if (bytes == null || bytes.length == 0) return null;
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                int w = bounds.outWidth, h = bounds.outHeight;
                if (w <= 0 || h <= 0 || w > AVATAR_MAX_DIM || h > AVATAR_MAX_DIM || (long) w * (long) h > AVATAR_MAX_PIXELS) return null;
                int sample = 1;
                while ((w / sample) > AVATAR_TARGET_PX || (h / sample) > AVATAR_TARGET_PX) sample <<= 1;
                BitmapFactory.Options dec = new BitmapFactory.Options();
                dec.inSampleSize = sample;
                dec.inPreferredConfig = Bitmap.Config.ARGB_8888;
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, dec);
            } catch (Throwable ignored) { /* invalid base64 or oversized bitmap falls back to letter */ }
            return null;
        }

        void applyTheme(NativeTheme nextTheme) {
            this.theme = nextTheme;
            int avSize = theme.dp(32);
            if (box.getLayoutParams() instanceof LinearLayout.LayoutParams alp && (alp.width != avSize || alp.height != avSize)) {
                alp.width = avSize; alp.height = avSize; box.setLayoutParams(alp);
            }
            box.setPadding(0, 0, 0, 0);
            fillDr.setCornerRadius(theme.dpF(16f));
            fillDr.setColor(showingImage ? Color.TRANSPARENT : theme.tokens.accentBtn);
            fillDr.setStroke(0, 0);
            icon.invalidateOutline();
            text.setTextColor(theme.tokens.onAccent);
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
            text.setTypeface(theme.uiBoldTypeface);
        }

        private static Drawable loadAppIconSafely(Context ctx) {
            if (ctx == null) return null;
            try {
                if (ctx.getPackageManager() != null && ctx.getApplicationInfo() != null)
                    return ctx.getPackageManager().getApplicationIcon(ctx.getApplicationInfo());
            } catch (Exception ignored) { /* 无头 JVM 单测或图标缺失时回退字母头像 */ }
            return null;
        }
    }
}
