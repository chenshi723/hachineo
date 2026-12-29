package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.graphics.Color;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiSessionTitles;

/**
 * 左栏抽屉各行 ViewHolder 创建与绑定器（抽离自 DrawerListAdapter，零 NativeHostBridge 依赖）。
 * 标准最近对话行严格对齐 Web 单行 .sr-item（~35dp 高、6,12 内边距、7dp 状态点、uiSp(14f)）。
 */
final class DrawerRowBinder {
    DrawerListAdapter.GroupVH createGroupHolder(Context c, NativeTheme theme) {
        LinearLayout box = DrawerRowStyleHelper.rowBox(c, theme, LinearLayout.HORIZONTAL, 12, 10, 12, 4);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setLayoutParams(DrawerRowStyleHelper.matchWrap());
        ImageView chev = DrawerRowStyleHelper.iconView(c, theme, 13, 0, 4);
        box.addView(chev);
        TextView label = DrawerRowStyleHelper.text(c, theme, theme.uiSp(12f), true, 1);
        box.addView(label);
        TextView countBadge = DrawerRowStyleHelper.text(c, theme, theme.uiSp(10.5f), false, 1);
        countBadge.setGravity(Gravity.CENTER);
        countBadge.setMinHeight(theme.dp(16));
        countBadge.setPadding(theme.dp(6), 0, theme.dp(6), 0);
        countBadge.setVisibility(View.GONE);
        box.addView(countBadge, DrawerRowStyleHelper.wrapLeft(theme, 4));
        box.addView(new View(c), DrawerRowStyleHelper.weight1Wrap());
        TextView clearBtn = DrawerRowStyleHelper.makeRowBtn(
            c, theme, NativeTheme.t("清空杂项"), theme.uiSp(11.5f), false, 8, 2);
        clearBtn.setVisibility(View.GONE);
        box.addView(clearBtn);
        return new DrawerListAdapter.GroupVH(box, chev, label, countBadge, clearBtn);
    }

    void bindGroup(DrawerListAdapter.GroupVH h, DrawerRow.GroupHeader g,
                   NativeTheme theme, DrawerListAdapter.RowListener listener) {
        boolean isPin = "pin".equals(g.key());
        h.label.setText(DrawerRowStyleHelper.formatGroupLabel(g));
        h.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        if (g.folded()) {
            h.countBadge.setVisibility(View.VISIBLE);
            h.countBadge.setText(String.valueOf(g.count()));
            h.countBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(10.5f));
        } else {
            h.countBadge.setVisibility(View.GONE);
        }

        if (!h.lastFoldInit || h.lastFolded != g.folded()) {
            h.chevIcon.setRotation(g.folded() ? -90f : 0f);
            h.lastFolded = g.folded();
            h.lastFoldInit = true;
        }
        if (h.lastTheme != theme || h.lastPin != isPin || h.lastShowClear != g.showClearMisc()) {
            int col = isPin ? theme.fgSub : theme.fgMuted;
            ThemeIcons.applyTo(h.chevIcon, "ic_chev_down", col);
            DrawerRowStyleHelper.styleTv(h.label, col, theme.uiBoldTypeface);
            DrawerRowStyleHelper.styleTv(h.countBadge, theme.fgMuted, theme.uiTypeface);
            h.countBadgeBg.setColor(theme.tokens.bg3);
            h.countBadgeBg.setCornerRadius(theme.dpF(8f));
            if (g.showClearMisc()) {
                h.clearBtn.setVisibility(View.VISIBLE);
                DrawerRowStyleHelper.styleTv(h.clearBtn, theme.errColor, theme.uiTypeface);
                DrawerRowStyleHelper.applyPill(
                    h.clearBtnBg, theme, theme.tokens.bg3, theme.tokens.border, theme.tokens.cornerChipDp);
            } else {
                h.clearBtn.setVisibility(View.GONE);
            }
            h.lastTheme = theme;
            h.lastPin = isPin;
            h.lastShowClear = g.showClearMisc();
        }
        h.itemView.setOnClickListener(v -> { if (listener != null) listener.onToggleGroup(g.key()); });
        h.clearBtn.setOnClickListener(g.showClearMisc()
            ? v -> { if (listener != null) listener.onClearMiscClicked(); }
            : null);
    }

    DrawerListAdapter.SessionVH createSessionHolder(Context c, NativeTheme theme) {
        LinearLayout inner = DrawerRowStyleHelper.rowBox(c, theme, LinearLayout.HORIZONTAL, 12, 6, 12, 6);
        inner.setLayoutParams(DrawerRowStyleHelper.matchWrap());
        inner.setGravity(Gravity.CENTER_VERTICAL);
        inner.setMinimumHeight(theme.dp(35));

        ImageView pinIcon = DrawerRowStyleHelper.iconView(c, theme, 12, 0, 5);
        pinIcon.setVisibility(View.GONE);
        inner.addView(pinIcon);

        LinearLayout main = new LinearLayout(c);
        main.setOrientation(LinearLayout.VERTICAL);
        inner.addView(main, DrawerRowStyleHelper.weight1Wrap());

        TextView title = DrawerRowStyleHelper.text(c, theme, theme.uiSp(14f), false, 1);
        title.setSingleLine(true);
        title.setIncludeFontPadding(false);
        main.addView(title, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView snippet = DrawerRowStyleHelper.text(c, theme, theme.uiSp(12f), false, 2);
        snippet.setPadding(0, theme.dp(2), 0, 0);
        snippet.setVisibility(View.GONE);
        main.addView(snippet);

        // meta/badge 保留供 SessionVH 契约兼容，标准最近对话行隐藏以维持单行 35dp
        TextView meta = DrawerRowStyleHelper.text(c, theme, theme.uiSp(11f), false, 1);
        meta.setVisibility(View.GONE);
        main.addView(meta);

        TextView badge = DrawerRowStyleHelper.text(c, theme, theme.uiSp(10.5f), true, 1);
        badge.setVisibility(View.GONE);
        main.addView(badge);

        View statusDot = new View(c);
        statusDot.setVisibility(View.GONE);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(theme.dp(7), theme.dp(7));
        dlp.leftMargin = theme.dp(7);
        inner.addView(statusDot, dlp);

        return new DrawerListAdapter.SessionVH(inner, null, pinIcon, title, snippet, meta, statusDot, badge, null);
    }

    void bindSession(
        DrawerListAdapter.SessionVH h,
        DrawerRow.SessionRow r,
        boolean active,
        NativeTheme theme,
        DrawerListAdapter.RowListener listener
    ) {
        SessionSummary s = r.summary();
        boolean pinned = s.pinned() > 0L;
        String shownTitle = UiSessionTitles.displayTitle(s.title());
        h.title.setText(shownTitle.isEmpty() ? NativeTheme.t("(无标题)") : shownTitle);
        h.title.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
        applySessionActive(h, active, theme);

        boolean themeChanged = h.lastBindTheme != theme;
        if (themeChanged || h.lastPinned != pinned || h.lastPinActive != active) {
            if (pinned) {
                h.pinIcon.setVisibility(View.VISIBLE);
                DrawerRowStyleHelper.applyPinTint(h.pinIcon, active, theme);
            } else {
                h.pinIcon.setVisibility(View.GONE);
            }
            h.lastPinned = pinned;
            h.lastPinActive = active;
        }

        if (!r.snippet().isEmpty()) {
            h.snippet.setVisibility(View.VISIBLE);
            h.snippet.setText(DrawerRowStyleHelper.formatSnippet(r));
            h.snippet.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
            if (themeChanged) DrawerRowStyleHelper.styleTv(h.snippet, theme.fgSub, theme.uiTypeface);
        } else {
            h.snippet.setVisibility(View.GONE);
        }

        boolean hasBadge = !r.statusBadge().isEmpty();
        if (hasBadge) {
            h.statusDot.setVisibility(View.VISIBLE);
            if (themeChanged || !h.lastHasBadge || h.lastBadgeTone != r.badgeTone()) {
                h.dotBg.setColor(DrawerRowStyleHelper.resolveStatusDotColor(r.badgeTone(), theme));
            }
            UiMotion.setPulseRunning(h.statusDot, r.badgeTone() == 1 || r.badgeTone() == 2);
        } else {
            UiMotion.setPulseRunning(h.statusDot, false);
            h.statusDot.setVisibility(View.GONE);
        }
        h.lastHasBadge = hasBadge;
        h.lastBadgeTone = r.badgeTone();
        h.lastBindTheme = theme;

        h.itemView.setOnClickListener(v -> { if (listener != null) listener.onSessionClicked(s, r.hitCount() > 0); });
        h.itemView.setOnLongClickListener(v -> { if (listener != null) listener.onSessionMenuClicked(h.itemView, s); return true; });
    }

    void applySessionActive(DrawerListAdapter.SessionVH h, boolean active, NativeTheme theme) {
        if (h.lastActiveInit && h.lastActiveTheme == theme && h.lastActive == active) return;
        SkinRules rules = theme.tokens.rules;
        SkinRules.DrawerStyle ds = rules.drawerStyle();
        float radius = theme.dpF(ds.sessionActiveCornerDp());
        int fill = rules.sessionActiveFill(theme.tokens, active);
        int textCol = rules.sessionActiveTextColor(theme.tokens, active);

        DrawerChromeDrawable bgDr = (h.itemView.getBackground() instanceof DrawerChromeDrawable d)
            ? d : new DrawerChromeDrawable();
        if (h.itemView.getBackground() != bgDr) h.itemView.setBackground(bgDr);
        bgDr.setStyle(fill, radius, 0, Color.TRANSPARENT, 0, theme.accent);

        DrawerRowStyleHelper.styleTv(h.title, textCol, active ? theme.uiBoldTypeface : theme.uiTypeface);
        if (h.pinIcon.getVisibility() == View.VISIBLE) {
            DrawerRowStyleHelper.applyPinTint(h.pinIcon, active, theme);
            h.lastPinActive = active;
        }
        h.lastActiveTheme = theme;
        h.lastActive = active;
        h.lastActiveInit = true;
    }

    DrawerListAdapter.TrashVH createTrashHolder(Context c, NativeTheme theme) {
        LinearLayout card = DrawerRowStyleHelper.rowBox(c, theme, LinearLayout.VERTICAL, 12, 10, 12, 10);
        card.setLayoutParams(DrawerRowStyleHelper.cardLp(theme, 6));
        TextView title = DrawerRowStyleHelper.text(c, theme, theme.uiSp(14f), false, 2);
        card.addView(title);
        TextView meta = DrawerRowStyleHelper.text(c, theme, theme.uiSp(11.5f), false, 1);
        meta.setPadding(0, theme.dp(3), 0, theme.dp(6));
        card.addView(meta);
        LinearLayout acts = new LinearLayout(c);
        acts.setOrientation(LinearLayout.HORIZONTAL);
        card.addView(acts);
        TextView restore = DrawerRowStyleHelper.makeRowBtn(c, theme, NativeTheme.t("恢复"), theme.uiSp(12f), true, 10, 5);
        TextView purge = DrawerRowStyleHelper.makeRowBtn(c, theme, NativeTheme.t("彻底删除"), theme.uiSp(12f), true, 10, 5);
        acts.addView(restore);
        acts.addView(purge, DrawerRowStyleHelper.wrapLeft(theme, 8));
        return new DrawerListAdapter.TrashVH(card, title, meta, restore, purge);
    }

    void bindTrash(DrawerListAdapter.TrashVH h, DrawerRow.TrashRow row,
                   NativeTheme theme, DrawerListAdapter.RowListener listener) {
        DrawerModels.TrashItem t = row.item();
        h.title.setText(t.title());
        h.title.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
        h.meta.setText(DrawerRowStyleHelper.formatTrashMeta(t));
        h.meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        h.restoreBtn.setVisibility(t.purgePending() ? View.GONE : View.VISIBLE);

        if (h.lastTheme != theme) {
            DrawerRowStyleHelper.applyPill(
                h.cardBg, theme, theme.tokens.bg3, theme.tokens.border, theme.tokens.cornerCardDp);
            DrawerRowStyleHelper.styleTv(h.title, theme.fg, theme.uiTypeface);
            DrawerRowStyleHelper.styleTv(h.meta, theme.fgMuted, theme.uiTypeface);
            DrawerRowStyleHelper.styleTv(h.restoreBtn, theme.tokens.onAccent, theme.uiBoldTypeface);
            DrawerRowStyleHelper.applyPill(
                h.restoreBg, theme, theme.tokens.accentBtn, theme.fg, theme.tokens.cornerChipDp);
            DrawerRowStyleHelper.styleTv(h.purgeBtn, theme.errColor, theme.uiBoldTypeface);
            DrawerRowStyleHelper.applyPill(
                h.purgeBg, theme, theme.tokens.bg4, theme.tokens.border, theme.tokens.cornerChipDp);
            h.lastTheme = theme;
        }
        h.restoreBtn.setOnClickListener(v -> { if (listener != null) listener.onRestoreTrash(t.id()); });
        h.purgeBtn.setOnClickListener(v -> { if (listener != null) listener.onPurgeTrash(t.id()); });
    }

    DrawerListAdapter.TextVH createBmGroupHolder(Context c, NativeTheme theme) {
        TextView tv = DrawerRowStyleHelper.text(c, theme, theme.uiSp(12f), true, 1);
        tv.setPadding(theme.dp(8), theme.dp(10), theme.dp(8), theme.dp(4));
        tv.setLayoutParams(DrawerRowStyleHelper.matchWrap());
        return new DrawerListAdapter.TextVH(tv);
    }

    void bindBmGroup(DrawerListAdapter.TextVH h, DrawerRow.BookmarkGroup g, NativeTheme theme) {
        h.tv.setText(g.title().isEmpty() ? NativeTheme.t("(无标题会话)") : g.title());
        h.tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        if (h.lastTheme != theme) {
            DrawerRowStyleHelper.styleTv(h.tv, theme.accent, theme.uiBoldTypeface);
            h.lastTheme = theme;
        }
        h.tv.setOnClickListener(null);
    }

    DrawerListAdapter.BookmarkVH createBmRowHolder(Context c, NativeTheme theme) {
        LinearLayout card = DrawerRowStyleHelper.rowBox(c, theme, LinearLayout.HORIZONTAL, 12, 9, 6, 9);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setLayoutParams(DrawerRowStyleHelper.cardLp(theme, 5));
        LinearLayout main = new LinearLayout(c);
        main.setOrientation(LinearLayout.VERTICAL);
        card.addView(main, DrawerRowStyleHelper.weight1Wrap());
        TextView ex = DrawerRowStyleHelper.text(c, theme, theme.uiSp(13.5f), false, 2);
        main.addView(ex);
        TextView sub = DrawerRowStyleHelper.text(c, theme, theme.uiSp(11.5f), false, 1);
        sub.setPadding(0, theme.dp(3), 0, 0);
        main.addView(sub);
        ImageView del = DrawerRowStyleHelper.makeCompactIconTarget(c, theme, NativeTheme.t("删除书签"), 34, 8);
        card.addView(del);
        return new DrawerListAdapter.BookmarkVH(card, ex, sub, del);
    }

    void bindBookmark(DrawerListAdapter.BookmarkVH h, DrawerRow.BookmarkRow row,
                      NativeTheme theme, DrawerListAdapter.RowListener listener) {
        DrawerModels.BookmarkItem b = row.item();
        h.excerpt.setText(b.excerpt().isEmpty() ? "…" : b.excerpt());
        h.excerpt.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f));
        h.sub.setText(DrawerRowStyleHelper.formatBookmarkMeta(b));
        h.sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));

        if (h.lastTheme != theme) {
            DrawerRowStyleHelper.applyPill(
                h.cardBg, theme, theme.tokens.bg3, theme.tokens.border, theme.tokens.cornerChipDp);
            DrawerRowStyleHelper.styleTv(h.excerpt, theme.fg, theme.uiTypeface);
            DrawerRowStyleHelper.styleTv(h.sub, theme.fgMuted, theme.uiTypeface);
            ThemeIcons.applyTo(h.delBtn, "ic_close", theme.fgMuted);
            h.lastTheme = theme;
        }
        h.delBtn.setOnClickListener(v -> { if (listener != null) listener.onDeleteBookmark(b.id()); });
        h.itemView.setOnClickListener(v -> { if (listener != null) listener.onBookmarkClicked(b); });
    }

    DrawerListAdapter.TextVH createFooterHolder(Context c, NativeTheme theme) {
        TextView tv = DrawerRowStyleHelper.text(c, theme, theme.uiSp(12.5f), false, 3);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(theme.dp(12), theme.dp(14), theme.dp(12), theme.dp(14));
        tv.setStateListAnimator(null);
        tv.setLayoutParams(DrawerRowStyleHelper.matchWrap());
        return new DrawerListAdapter.TextVH(tv);
    }

    void bindFooter(DrawerListAdapter.TextVH h, DrawerRow.FooterRow f,
                    NativeTheme theme, DrawerListAdapter.RowListener listener) {
        h.tv.setText(f.text());
        boolean isSrHint = "sr-hint".equals(f.id());
        h.tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(isSrHint ? 11.5f : 12.5f));
        boolean click = f.clickableLoadMore();
        if (!h.lastInit || h.lastTheme != theme || h.lastClickable != click || h.lastIsSrHint != isSrHint) {
            if (isSrHint) {
                h.tv.setGravity(Gravity.START);
                h.tv.setPadding(theme.dp(12), theme.dp(10), theme.dp(12), 0);
            } else {
                h.tv.setGravity(Gravity.CENTER);
                h.tv.setPadding(theme.dp(12), theme.dp(14), theme.dp(12), theme.dp(14));
            }
            DrawerRowStyleHelper.styleTv(h.tv, click ? theme.accent : theme.fgMuted, theme.uiTypeface);
            if (click) {
                DrawerRowStyleHelper.applyPill(
                    h.footerBg, theme, theme.tokens.bg3, theme.tokens.border, theme.tokens.cornerChipDp);
                h.tv.setBackground(h.footerBg);
            } else {
                h.tv.setBackground(null);
            }
            h.lastTheme = theme;
            h.lastClickable = click;
            h.lastIsSrHint = isSrHint;
            h.lastInit = true;
        }
        h.tv.setOnClickListener(click ? v -> { if (listener != null) listener.onLoadMoreClicked(); } : null);
    }
}
