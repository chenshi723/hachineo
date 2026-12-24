package ha.chi.neo.ui.composer;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;

/**
 * 跨引擎历史会话只读锁定助手（纯 ui/composer 内聚协作者，避免膨胀 ComposerView）：
 * 1) 维护只读锁定态与提示文案，提供纯方法供单测校验；
 * 2) 锁定时展示横幅、收起补全浮层、释放输入焦点并禁用输入框与全部操作按钮，解锁时完整恢复。
 */
public final class ComposerReadOnlyHelper {
    private final TextView banner;
    private final GradientDrawable bannerBg = new GradientDrawable();
    private boolean locked;
    private String reason = "";

    public ComposerReadOnlyHelper(Context ctx, NativeTheme theme) {
        banner = new TextView(ctx);
        banner.setIncludeFontPadding(false);
        banner.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = theme != null ? theme.dp(6) : 12;
        banner.setLayoutParams(lp);
        banner.setBackground(bannerBg);
        applyTheme(theme);
    }

    View bannerView() {
        return banner;
    }

    public boolean isLocked() {
        return locked;
    }

    public String reason() {
        return reason;
    }

    public static String resolveReason(String rawReason) {
        String trimmed = rawReason == null ? "" : rawReason.trim();
        return trimmed.isEmpty() ? NativeTheme.t("该历史会话来自旧引擎，当前仅支持只读查看。") : trimmed;
    }

    void applyTheme(NativeTheme theme) {
        if (theme == null) return;
        bannerBg.setColor(theme.tokens.bg2);
        bannerBg.setCornerRadius(theme.dpF(8f));
        bannerBg.setStroke(theme.borderPx(1f), theme.warnColor);
        banner.setPadding(theme.dp(10), theme.dp(7), theme.dp(10), theme.dp(7));
        banner.setTextColor(theme.warnColor);
        banner.setTypeface(theme.uiTypeface);
        banner.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
    }

    void apply(
        boolean lock,
        String rawReason,
        ComposerPillBar pillBar,
        ComposerCompletionController completionCtrl,
        Runnable clearFocus,
        NativeTheme theme
    ) {
        this.locked = lock;
        this.reason = lock ? resolveReason(rawReason) : "";
        applyTheme(theme);
        if (lock) {
            if (completionCtrl != null) completionCtrl.hide();
            if (clearFocus != null) clearFocus.run();
            banner.setText(this.reason);
            banner.setVisibility(View.VISIBLE);
            enforceDisabled(pillBar);
        } else {
            banner.setVisibility(View.GONE);
            restoreEnabled(pillBar);
        }
    }

    void enforceDisabled(ComposerPillBar pillBar) {
        if (pillBar == null) return;
        pillBar.setAlpha(0.45f);
        setSubtreeEnabled(pillBar, false);
        EditText edit = pillBar.inputEdit();
        if (edit != null) {
            edit.setEnabled(false);
            edit.setFocusable(false);
            edit.setFocusableInTouchMode(false);
            edit.setClickable(false);
        }
    }

    private void restoreEnabled(ComposerPillBar pillBar) {
        if (pillBar == null) return;
        pillBar.setAlpha(1f);
        setSubtreeEnabled(pillBar, true);
        EditText edit = pillBar.inputEdit();
        if (edit != null) {
            edit.setEnabled(true);
            edit.setFocusable(true);
            edit.setFocusableInTouchMode(true);
            edit.setClickable(true);
        }
    }

    boolean blockIfLocked(Context ctx, NativeTheme theme) {
        if (!locked) return false;
        if (ctx != null && !reason.isEmpty()) {
            UiToast.show(ctx, theme, reason);
        }
        return true;
    }

    private static void setSubtreeEnabled(View view, boolean enabled) {
        view.setEnabled(enabled);
        view.setClickable(enabled);
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child != null) setSubtreeEnabled(child, enabled);
            }
        }
    }
}
