package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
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

/** 左栏抽屉底部账户应用图标头像构造器（原「更多」浮卡已改为 DrawerNavViews 内联手风琴）。 */
final class DrawerMorePopover {
    private DrawerMorePopover() {}

    static final class AvatarBadge {
        final FrameLayout box;
        private final ImageView icon;
        private final TextView text;
        private final GradientDrawable fillDr = new GradientDrawable();
        private final Drawable defaultAppIcon;
        private boolean showingImage;
        private NativeTheme theme;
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
            String dn = displayName == null ? "" : displayName;
            String av = avatarDataUrl == null ? "" : avatarDataUrl;
            if (dn.equals(lastDisplayName) && av.equals(lastAvatarUrl)) return;
            lastDisplayName = dn;
            lastAvatarUrl = av;
            Bitmap bmp = decodeDataUrl(av);
            if (bmp != null) {
                showingImage = true;
                icon.setImageBitmap(bmp);
                icon.setVisibility(View.VISIBLE);
                text.setVisibility(View.GONE);
            } else if (!dn.trim().isEmpty()
                && !isDefaultBrandName(dn.trim())) {
                showingImage = false;
                icon.setImageDrawable(null);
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
                icon.setImageDrawable(null);
                text.setText(initialOf(dn));
                icon.setVisibility(View.GONE);
                text.setVisibility(View.VISIBLE);
            }
            if (theme != null) applyTheme(theme);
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

        private static Bitmap decodeDataUrl(String dataUrl) {
            if (dataUrl == null || !dataUrl.startsWith("data:image/")) return null;
            int comma = dataUrl.indexOf(";base64,");
            if (comma < 0) return null;
            try {
                byte[] bytes = Base64.decode(dataUrl.substring(comma + 8), Base64.DEFAULT);
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            } catch (RuntimeException ignored) { /* invalid base64 falls back to letter */ }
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
