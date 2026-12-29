package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

/** 书签列表四类行 ViewHolder（从 BookmarksPageView 拆分，保持单文件 <= 450 行）。 */
final class BookmarksRowHolders {
    private static final int MP = BookmarksPageHelper.MP;
    private static final int WC = BookmarksPageHelper.WC;

    interface ItemAction { void run(DrawerModels.BookmarkItem item); }
    interface GroupAction { void run(String sid); }

    private BookmarksRowHolders() {}

    static final class BannerVH extends RecyclerView.ViewHolder {
        final PageShellKit.BannerView banner;
        BannerVH(Context c, NativeTheme t) {
            super(new PageShellKit.BannerView(c, t, "warn", ""));
            banner = (PageShellKit.BannerView) itemView;
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(MP, WC);
            lp.bottomMargin = t.dp(SkinPageMetrics.G3_DP);
            banner.setLayoutParams(lp);
        }
        void bind(BookmarksPageView.BannerRow row, NativeTheme t) {
            banner.applyTheme(t);
            banner.setBanner("warn", row.msg());
        }
    }

    static final class EmptyVH extends RecyclerView.ViewHolder {
        final FrameLayout card;
        final PageShellKit.EmptyState empty;
        final GradientDrawable gd = new GradientDrawable();
        EmptyVH(Context c, NativeTheme t) {
            super(new FrameLayout(c));
            card = (FrameLayout) itemView;
            card.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
            empty = new PageShellKit.EmptyState(c, t, "ic_bookmark", "", "");
            card.addView(empty, new FrameLayout.LayoutParams(MP, WC));
        }
        void bind(BookmarksPageView.EmptyRow row, NativeTheme t, Runnable onRetry) {
            PageShellKit.applyCardChrome(card, t, gd, 12, 8);
            empty.applyTheme(t);
            empty.setContent(row.error() ? "ic_warn" : "ic_bookmark", row.msg(), "");
            empty.setAction(row.error() ? UiCopy.retry() : null, row.error() ? onRetry : null);
        }
    }

    static final class GroupVH extends RecyclerView.ViewHolder {
        final LinearLayout row;
        final BookmarksPageHelper.CheckBoxWidget check;
        final ImageView warnIv;
        final TextView titleTv, countTv;
        final GradientDrawable countBg = new GradientDrawable();
        private boolean a11yCheckable, a11yChecked;
        GroupVH(Context c, NativeTheme t) {
            super(new LinearLayout(c));
            row = (LinearLayout) itemView;
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBaselineAligned(false);
            row.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
            row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setCheckable(a11yCheckable);
                    info.setChecked(a11yCheckable && a11yChecked);
                }
            });
            check = new BookmarksPageHelper.CheckBoxWidget(c, t);
            row.addView(check.box, BookmarksPageHelper.llp(t.dp(18), t.dp(18), 0, 0, t.dp(8), 0));
            warnIv = new ImageView(c);
            warnIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            row.addView(warnIv, BookmarksPageHelper.llp(t.dp(15), t.dp(15), 0, 0, t.dp(6), 0));
            titleTv = BookmarksPageHelper.makeTv(c, t, 13f, true, t.tokens.fg3Decor, 1);
            row.addView(titleTv, new LinearLayout.LayoutParams(0, WC, 1f));
            countTv = BookmarksPageHelper.makeTv(c, t, 11.5f, false, t.tokens.fg3Decor, 1);
            countTv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
            countTv.setBackground(countBg);
            row.addView(countTv, BookmarksPageHelper.llp(WC, WC, t.dp(8), 0, 0, 0));
        }
        void bind(BookmarksPageView.GroupRow g, NativeTheme t, GroupAction onGroupTap) {
            RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) row.getLayoutParams();
            lp.topMargin = t.dp(g.first() ? 2 : (g.selectMode() ? 4 : SkinPageMetrics.G3_DP));
            lp.bottomMargin = t.dp(g.selectMode() ? 2 : SkinPageMetrics.G2_DP);
            row.setLayoutParams(lp);
            row.setMinimumHeight(g.selectMode() ? t.dp(44) : 0);
            int vPad = g.selectMode() ? t.dp(8) : 0;
            row.setPadding(0, vPad, 0, vPad);
            check.bind(t, g.selectMode(), g.allSelected());
            a11yCheckable = g.selectMode();
            a11yChecked = g.selectMode() && g.allSelected();
            row.setOnClickListener(g.selectMode() ? (v -> onGroupTap.run(g.sid())) : null);
            row.setClickable(g.selectMode());
            row.setFocusable(g.selectMode());
            row.setSelected(a11yChecked);
            row.setContentDescription(g.selectMode()
                ? NativeTheme.f("{0}，{1} 个书签，{2}", g.title(), g.count(),
                    NativeTheme.t(g.allSelected() ? "已全选，轻触取消全选" : "未全选，轻触全选本组"))
                : null);
            warnIv.setVisibility(g.stale() ? View.VISIBLE : View.GONE);
            if (g.stale()) ThemeIcons.applyTo(warnIv, "ic_warn", t.warnColor);
            BookmarksPageHelper.styleTv(titleTv, t, 13f, true, g.stale() ? t.warnColor : t.tokens.fg3Decor);
            titleTv.setText(g.title());
            countTv.setText(String.valueOf(g.count()));
            countTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(11.5f));
            countTv.setTypeface(t.monoTypeface);
            countTv.setTextColor(t.tokens.fg3Decor);
            countTv.setPadding(t.dp(7), t.dp(2), t.dp(7), t.dp(2));
            countBg.setColor(t.tokens.bg3);
            countBg.setCornerRadius(t.dpF(999f));
        }
    }

    static final class ItemVH extends RecyclerView.ViewHolder {
        final LinearLayout card;
        final BookmarksPageHelper.CheckBoxWidget check;
        final TextView excerptTv, timeTv;
        final PageShellKit.StatusPill rolePill;
        final ImageView delBtn;
        final GradientDrawable gd = new GradientDrawable();
        private boolean a11yCheckable, a11yChecked;
        ItemVH(Context c, NativeTheme t) {
            super(new LinearLayout(c));
            card = (LinearLayout) itemView;
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBaselineAligned(false);
            card.setClickable(true);
            card.setFocusable(true);
            card.setStateListAnimator(null);
            card.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
            card.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setCheckable(a11yCheckable);
                    info.setChecked(a11yCheckable && a11yChecked);
                }
            });
            check = new BookmarksPageHelper.CheckBoxWidget(c, t);
            card.addView(check.box, BookmarksPageHelper.llp(t.dp(19), t.dp(19), 0, 0, t.dp(10), 0));
            LinearLayout body = new LinearLayout(c);
            body.setOrientation(LinearLayout.VERTICAL);
            excerptTv = BookmarksPageHelper.makeTv(c, t, 14.5f, false, t.fg, 2);
            body.addView(excerptTv, new LinearLayout.LayoutParams(MP, WC));
            LinearLayout meta = new LinearLayout(c);
            meta.setOrientation(LinearLayout.HORIZONTAL);
            meta.setGravity(Gravity.CENTER_VERTICAL);
            meta.setBaselineAligned(false);
            rolePill = new PageShellKit.StatusPill(c, t, "neutral", "", false);
            meta.addView(rolePill, new LinearLayout.LayoutParams(WC, WC));
            timeTv = BookmarksPageHelper.makeTv(c, t, 12f, false, t.tokens.fg3Decor, 1);
            meta.addView(timeTv, BookmarksPageHelper.llp(WC, WC, t.dp(8), 0, 0, 0));
            body.addView(meta, BookmarksPageHelper.llp(MP, WC, 0, t.dp(6), 0, 0));
            card.addView(body, new LinearLayout.LayoutParams(0, WC, 1f));
            delBtn = new ImageView(c);
            delBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            delBtn.setClickable(true);
            delBtn.setFocusable(true);
            delBtn.setStateListAnimator(null);
            int pad = t.dp(9);
            delBtn.setPadding(pad, pad, pad, pad);
            card.addView(delBtn, BookmarksPageHelper.llp(t.dp(36), t.dp(36), t.dp(6), 0, 0, 0));
        }
        void bind(BookmarksPageView.ItemRow r, NativeTheme t, ItemAction onOpen, ItemAction onLongPress, ItemAction onDelete) {
            DrawerModels.BookmarkItem b = r.item();
            PageShellKit.applyCardChrome(card, t, gd, SkinPageMetrics.G3_DP, 10);
            if (r.selectMode() && r.selected()) gd.setStroke(t.borderPx(1.5f), t.tokens.accentBtn);
            RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) card.getLayoutParams();
            lp.bottomMargin = t.dp(r.lastInGroup() ? SkinPageMetrics.G2_DP : 6);
            card.setLayoutParams(lp);
            card.setAlpha(r.deleting() ? 0.45f : 1f);
            a11yCheckable = r.selectMode();
            a11yChecked = r.selectMode() && r.selected();
            card.setSelected(a11yChecked);
            check.bind(t, r.selectMode(), r.selected());
            excerptTv.setText(b.excerpt().isEmpty() ? "…" : b.excerpt());
            BookmarksPageHelper.styleTv(excerptTv, t, 14.5f, false, t.fg);
            boolean isUser = "user".equals(b.role());
            rolePill.applyTheme(t);
            rolePill.setStatus(isUser ? "acc" : "neutral", NativeTheme.t(isUser ? "提问" : "回复"));
            String rel = BookmarksPageHelper.formatRelTime(b.at());
            timeTv.setText(rel.isEmpty() ? "" : ("· " + rel));
            BookmarksPageHelper.styleTv(timeTv, t, 12f, false, t.tokens.fg3Decor);
            delBtn.setVisibility(r.selectMode() ? View.GONE : View.VISIBLE);
            delBtn.setContentDescription(UiCopy.delete());
            delBtn.setEnabled(!r.deleting());
            ThemeIcons.applyTo(delBtn, "ic_close", t.tokens.fg3Decor);
            card.setOnClickListener(v -> { if (!r.deleting()) onOpen.run(b); });
            card.setOnLongClickListener(v -> { if (!r.deleting()) { onLongPress.run(b); return true; } return false; });
            delBtn.setOnClickListener(v -> { if (!r.deleting() && !r.selectMode()) onDelete.run(b); });
        }
    }
}
