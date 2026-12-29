package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.graphics.Color;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.util.List;

/** 左栏底部账户行（.side-acct）：头像、昵称、当前接口名、设置高亮态与向上弹出账户菜单。 */
final class DrawerAccountFooter {
    private final LinearLayout acctSection, acctBar;
    private final View acctDivider;
    private final DrawerChromeDrawable acctBg = new DrawerChromeDrawable();
    private final DrawerMorePopover.AvatarBadge avatarBadge;
    private final TextView acctTitle, acctSub;
    private final ImageView acctChev;
    private final DrawerAccountPopover accountPopover = new DrawerAccountPopover();

    private NativeTheme theme;
    private List<DrawerAccountPopover.Action> accountActions = List.of();
    private long actionsVersion;
    private String accountSubtitle = "";
    private String accountDisplayName;
    private boolean settingsOpen;
    private int imeBackdropColor = Color.TRANSPARENT;

    DrawerAccountFooter(Context ctx, NativeTheme theme, String brandTitle, Runnable onFallbackClick) {
        this.theme = theme;
        String cleanTitle = (brandTitle == null || brandTitle.trim().isEmpty()) ? NativeTheme.appLabel() : brandTitle.trim();
        this.accountDisplayName = cleanTitle;

        acctSection = new LinearLayout(ctx);
        acctSection.setOrientation(LinearLayout.VERTICAL);
        acctDivider = new View(ctx);
        acctSection.addView(acctDivider, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, theme.borderPx(1f)));

        acctBar = new LinearLayout(ctx);
        acctBar.setOrientation(LinearLayout.HORIZONTAL);
        acctBar.setGravity(Gravity.CENTER_VERTICAL);
        acctBar.setMinimumHeight(theme.dp(68));
        acctBar.setClickable(true);
        acctBar.setFocusable(true);
        acctBar.setStateListAnimator(null);
        acctBar.setBackground(acctBg);
        acctBar.setOnClickListener(v -> {
            if (!accountActions.isEmpty()) accountPopover.show(acctBar, this.theme, accountActions, actionsVersion, () -> actionsVersion);
            else if (onFallbackClick != null) onFallbackClick.run();
        });
        acctSection.addView(acctBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        avatarBadge = new DrawerMorePopover.AvatarBadge(ctx, theme, cleanTitle);
        acctBar.addView(avatarBadge.box, new LinearLayout.LayoutParams(theme.dp(32), theme.dp(32)));

        LinearLayout acctTxt = new LinearLayout(ctx);
        acctTxt.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = theme.dp(10);
        acctBar.addView(acctTxt, tlp);

        acctTitle = new TextView(ctx);
        acctTitle.setText(cleanTitle);
        acctTitle.setSingleLine(true);
        acctTitle.setEllipsize(TextUtils.TruncateAt.END);
        acctTitle.setIncludeFontPadding(false);
        acctTxt.addView(acctTitle, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        acctSub = new TextView(ctx);
        acctSub.setSingleLine(true);
        acctSub.setEllipsize(TextUtils.TruncateAt.END);
        acctSub.setIncludeFontPadding(false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = theme.dp(2);
        acctTxt.addView(acctSub, slp);

        acctChev = new ImageView(ctx);
        acctChev.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(theme.dp(18), theme.dp(18));
        clp.leftMargin = theme.dp(8);
        acctBar.addView(acctChev, clp);
    }

    View view() { return acctSection; }
    void dismissPopover() { accountPopover.dismiss(); }

    void setImeTranslationY(float ty) {
        if (acctSection.getTranslationY() != ty) acctSection.setTranslationY(ty);
        int bg = ty != 0f ? theme.tokens.bg2 : Color.TRANSPARENT;
        if (imeBackdropColor != bg) {
            imeBackdropColor = bg;
            acctSection.setBackgroundColor(bg);
        }
    }

    void setActions(List<DrawerAccountPopover.Action> actions) {
        List<DrawerAccountPopover.Action> next = actions == null ? List.of() : List.copyOf(actions);
        if (!sameActions(accountActions, next)) {
            accountActions = next;
            actionsVersion++;
            accountPopover.dismiss();
        }
        acctBar.setContentDescription(accountActions.isEmpty() ? null : NativeTheme.t("账户菜单"));
    }

    private static boolean sameActions(List<DrawerAccountPopover.Action> a, List<DrawerAccountPopover.Action> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            DrawerAccountPopover.Action x = a.get(i), y = b.get(i);
            if (x.separated() != y.separated() || x.danger() != y.danger()
                || !java.util.Objects.equals(x.label(), y.label())
                || !java.util.Objects.equals(x.icon(), y.icon())
                || !java.util.Objects.equals(x.small(), y.small())
                || x.open() != y.open()) {
                return false;
            }
        }
        return true;
    }

    void setSubtitle(String subtitle) {
        accountSubtitle = subtitle == null ? "" : subtitle.trim();
        acctSub.setText(accountSubtitle.isEmpty() ? theme.presetLabel() : accountSubtitle);
    }

    void setProfile(String displayName, String avatarDataUrl) {
        String name = (displayName == null || displayName.trim().isEmpty()) ? NativeTheme.appLabel() : displayName.trim();
        accountDisplayName = name;
        acctTitle.setText(name);
        avatarBadge.setProfile(name, avatarDataUrl);
    }

    void destroy() {
        accountPopover.dismiss();
        avatarBadge.destroy();
    }

    void setSettingsOpen(boolean open) {
        if (settingsOpen == open) return;
        settingsOpen = open;
        syncHighlight();
    }

    void applyInsets(int insetL, int insetR, int insetB) {
        int pad = theme.dp(16);
        acctBar.setPadding(pad + insetL, pad, pad + insetR, pad + insetB);
    }

    void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        accountPopover.dismiss();
        this.theme = nextTheme;
        acctDivider.setBackgroundColor(theme.tokens.border);
        if (acctDivider.getLayoutParams() instanceof LinearLayout.LayoutParams adlp) {
            int ah = theme.borderPx(1f);
            if (adlp.height != ah) { adlp.height = ah; acctDivider.setLayoutParams(adlp); }
        }
        acctBar.setMinimumHeight(theme.dp(68));
        acctBar.setContentDescription(accountActions.isEmpty() ? null : NativeTheme.t("账户菜单"));
        avatarBadge.applyTheme(theme);
        acctTitle.setText(accountDisplayName);
        acctTitle.setTextColor(theme.fg);
        acctTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(15f));
        acctTitle.setTypeface(theme.uiBoldTypeface);
        acctSub.setText(accountSubtitle.isEmpty() ? theme.presetLabel() : accountSubtitle);
        acctSub.setTextColor(theme.fgMuted);
        acctSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        acctSub.setTypeface(theme.uiTypeface);
        ThemeIcons.applyTo(acctChev, "ic_chev_up", theme.fgSub);
        if (imeBackdropColor != Color.TRANSPARENT) {
            imeBackdropColor = theme.tokens.bg2;
            acctSection.setBackgroundColor(imeBackdropColor);
        }
        syncHighlight();
    }

    private void syncHighlight() {
        SkinRules rules = theme.tokens.rules;
        int fill = settingsOpen ? rules.navActiveFill(theme.tokens, true) : Color.TRANSPARENT;
        acctBg.setStyle(fill, 0f, 0, Color.TRANSPARENT, 0, theme.accent);
    }
}
