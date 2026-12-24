package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 左栏抽屉行样式着色、胶囊描边、元数据格式化与轻量视图构造助手（抽离自 DrawerRowBinder）。 */
final class DrawerRowStyleHelper {
    private static final ThreadLocal<SimpleDateFormat> FMT_STAMP =
        ThreadLocal.withInitial(() -> new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()));

    private DrawerRowStyleHelper() {}

    static void styleTv(TextView tv, int color, Typeface tf) {
        tv.setTextColor(color);
        if (tv.getTypeface() != tf) tv.setTypeface(tf);
    }

    static void applyPill(GradientDrawable bg, NativeTheme theme, int fill, int strokeCol, float cornerDp) {
        bg.setColor(fill);
        bg.setCornerRadius(theme.dpF(cornerDp));
        bg.setStroke(0, strokeCol);
    }

    static void applyPinTint(ImageView pinIcon, boolean active, NativeTheme theme) {
        ThemeIcons.applyTo(pinIcon, "ic_pin", theme.tokens.rules.pinActiveColor(theme.tokens, active));
    }

    static int resolveStatusDotColor(int badgeTone, NativeTheme theme) {
        if (badgeTone == 3) return theme.errColor;
        if (badgeTone == 2) return theme.warnColor;
        return badgeTone == 1 ? theme.okColor : theme.tokens.dotIdle;
    }

    static String formatGroupLabel(DrawerRow.GroupHeader g) {
        return g.key().startsWith("m:") ? g.label() : NativeTheme.t(g.label());
    }

    static boolean isSrHintSeen(Context ctx) {
        if (ctx == null) return false;
        try {
            return "1".equals(ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("srHintSeen", ""));
        } catch (Exception ignored) { /* 桩环境或读取失败回退未读 */
            return false;
        }
    }

    static void markSrHintSeen(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putString("srHintSeen", "1").apply();
        } catch (Exception ignored) { /* 桩环境忽略 */ }
    }

    static String formatSnippet(DrawerRow.SessionRow r) {
        return r.hitCount() > 1 ? (r.snippet() + NativeTheme.f(" · {0} 处", r.hitCount())) : r.snippet();
    }

    static String formatTrashMeta(DrawerModels.TrashItem t) {
        String when = t.deletedAt() > 0L ? FMT_STAMP.get().format(new Date(t.deletedAt())) : "";
        return NativeTheme.f("删除于 {0} · {1} KB", when, Math.max(1L, t.sizeBytes() / 1024L));
    }

    static String formatBookmarkMeta(DrawerModels.BookmarkItem b) {
        String who = "user".equals(b.role()) ? NativeTheme.t("提问") : NativeTheme.t("回复");
        String when = b.at() > 0L ? FMT_STAMP.get().format(new Date(b.at())) : "";
        return who + (when.isEmpty() ? "" : (" · " + when));
    }

    static LinearLayout rowBox(Context c, NativeTheme theme, int orientation, int l, int t, int r, int b) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(orientation);
        if (orientation == LinearLayout.HORIZONTAL) box.setBaselineAligned(false);
        box.setPadding(theme.dp(l), theme.dp(t), theme.dp(r), theme.dp(b));
        return box;
    }

    static ImageView iconView(Context c, NativeTheme theme, int sizeDp, int leftDp, int rightDp) {
        ImageView iv = new ImageView(c);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(theme.dp(sizeDp), theme.dp(sizeDp));
        lp.leftMargin = theme.dp(leftDp);
        lp.rightMargin = theme.dp(rightDp);
        iv.setLayoutParams(lp);
        return iv;
    }

    static ImageView makeCompactIconTarget(Context c, NativeTheme theme, String desc, int sizeDp, int padDp) {
        ImageView iv = iconView(c, theme, sizeDp, 0, 0);
        iv.setContentDescription(desc);
        int pad = theme.dp(padDp);
        iv.setPadding(pad, pad, pad, pad);
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setStateListAnimator(null);
        return iv;
    }

    static TextView text(Context c, NativeTheme theme, float sp, boolean bold, int maxLines) {
        TextView tv = new TextView(c);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        if (maxLines > 0) {
            tv.setMaxLines(maxLines);
            tv.setEllipsize(TextUtils.TruncateAt.END);
        }
        return tv;
    }

    static TextView makeRowBtn(Context c, NativeTheme theme, String label, float sp, boolean bold, int hDp, int vDp) {
        TextView tv = text(c, theme, sp, bold, 1);
        tv.setText(label);
        tv.setPadding(theme.dp(hDp), theme.dp(vDp), theme.dp(hDp), theme.dp(vDp));
        tv.setStateListAnimator(null);
        return tv;
    }

    static RecyclerView.LayoutParams cardLp(NativeTheme theme, int bottomMarginDp) {
        RecyclerView.LayoutParams lp = matchWrap();
        lp.bottomMargin = theme.dp(bottomMarginDp);
        return lp;
    }

    static LinearLayout.LayoutParams wrapLeft(NativeTheme theme, int dp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = theme.dp(dp);
        return lp;
    }

    static LinearLayout.LayoutParams weight1Wrap() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    static RecyclerView.LayoutParams matchWrap() {
        return new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
