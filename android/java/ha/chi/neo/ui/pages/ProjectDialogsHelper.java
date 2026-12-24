package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.NativeMarkdownListHelper;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.text.DateFormat;
import java.text.DateFormatSymbols;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 项目弹窗的记忆查看器、弹出菜单/选择器、单选卡、色板行与时间频率格式化辅助（从 ProjectDialogs 拆分）。 */
final class ProjectDialogsHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private ProjectDialogsHelper() {}

    static FormControlsKit.GoldenDialog buildRenameDialog(
        Context ctx, NativeTheme t, ProjectModels.ProjectSummary p, Consumer<String> onSave
    ) {
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(ctx, t, NativeTheme.t("重命名"), 420);
        EditText et = ProjectDialogs.styledEditText(ctx, t, NativeTheme.t("项目名称"), false, false);
        et.setText(p.name());
        et.setSelection(p.name().length());
        dlg.body().addView(et, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        dlg.addFooterButton(NativeTheme.t("保存"), "primary", () -> {
            String n = et.getText() == null ? "" : et.getText().toString().trim();
            if (!n.isEmpty()) {
                dlg.dismiss();
                onSave.accept(n);
            }
        });
        return dlg;
    }

    static FormControlsKit.GoldenDialog buildConfirmDiscardDialog(Context ctx, NativeTheme t, Runnable onDiscard) {
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(
            ctx, t, NativeTheme.t("有未保存的修改，丢弃？"), 420);
        TextView msg = ProjectDialogs.tv(ctx, t, 13.5f, false, t.fgSub);
        msg.setText(NativeTheme.t("项目指令还没保存，返回会丢掉这次修改。确定返回？"));
        msg.setLineSpacing(t.dpF(2f), 1f);
        dlg.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        boolean[] fired = { false };
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        dlg.addFooterButton(NativeTheme.t("确定"), "danger", () -> {
            if (fired[0]) return;
            fired[0] = true;
            dlg.dismiss();
            if (onDiscard != null) onDiscard.run();
        });
        return dlg;
    }

    static ProjectDialogs.DialogHandle buildMemoryViewerDialog(
        Context ctx,
        NativeTheme t,
        ProjectDialogs.MemoryLoader loader,
        Consumer<String> onCopy
    ) {
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(
            ctx, t, NativeTheme.t("记忆"), SkinPageMetrics.SHEET_MAX_W_DP);
        int[] seq = { 0 };
        boolean[] dismissed = { false };
        @SuppressWarnings("unchecked") List<ProjectModels.MemoryEntry>[] cached = new List[1];
        @SuppressWarnings("unchecked") Consumer<String>[] openFile = new Consumer[1];
        String[] curText = { "" };
        Runnable[] showList = new Runnable[1];

        BiConsumer<Runnable, Runnable> setFoot = (backFn, copyFn) -> {
            dlg.footer().removeAllViews();
            if (backFn != null) dlg.addFooterButton(NativeTheme.t("返回"), "ghost", backFn);
            if (copyFn != null) dlg.addFooterButton(NativeTheme.t("复制"), "ghost", copyFn);
            dlg.addFooterButton(NativeTheme.t("关闭"), copyFn != null ? "primary" : "ghost", dlg::dismiss);
        };
        showList[0] = () -> {
            dlg.setTitle(NativeTheme.t("记忆"));
            LinearLayout b = dlg.body();
            b.removeAllViews();
            setFoot.accept(null, null);
            String desc = NativeTheme.t("只读") + " · " + (NativeTheme.isCodex()
                ? NativeTheme.t("Codex 在这个项目里记下的事")
                : NativeTheme.t("Claude 在这个项目里记下的事"));
            b.addView(ProjectDialogs.subTv(ctx, t, desc), ProjectDialogs.llp(MP, WC, 0, 0, 0, t.dp(10)));
            PageShellKit.CardList card = new PageShellKit.CardList(ctx, t);
            List<ProjectModels.MemoryEntry> list = cached[0];
            if (list == null || list.isEmpty()) {
                card.addRow(ProjectDialogs.noticeTv(ctx, t, NativeTheme.t("没有")));
            } else {
                for (ProjectModels.MemoryEntry m : list) {
                    LinearLayout row = ProjectDialogs.clickable(ProjectDialogs.hBox(ctx));
                    row.setPadding(0, t.dp(10), 0, t.dp(10));
                    LinearLayout col = new LinearLayout(ctx);
                    col.setOrientation(LinearLayout.VERTICAL);
                    LinearLayout top = ProjectDialogs.hBox(ctx);
                    TextView nt = ProjectDialogs.tv(ctx, t, 14f, true, t.fg);
                    nt.setText(m.isIndex() ? m.file() : m.name());
                    nt.setSingleLine(true);
                    nt.setEllipsize(TextUtils.TruncateAt.END);
                    top.addView(nt, new LinearLayout.LayoutParams(WC, WC));
                    if (m.isIndex()) {
                        top.addView(
                            new PageShellKit.StatusPill(ctx, t, "neutral", NativeTheme.t("索引"), false),
                            ProjectDialogs.llp(WC, WC, t.dp(6), 0, 0, 0));
                    }
                    col.addView(top, new LinearLayout.LayoutParams(MP, WC));
                    String meta = joinMeta(m.isIndex() ? "" : m.file(), ProjectModels.formatSize(m.size()), formatRelTime(m.mtime()));
                    col.addView(ProjectDialogs.subTv(ctx, t, meta), ProjectDialogs.llp(MP, WC, 0, t.dp(2), 0, 0));
                    row.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));
                    ImageView ch = ProjectDialogs.iv(ctx);
                    ThemeIcons.applyTo(ch, "ic_chev_right", t.tokens.fg3Decor);
                    row.addView(ch, ProjectDialogs.llp(t.dp(16), t.dp(16), t.dp(8), 0, 0, 0));
                    row.setOnClickListener(v -> openFile[0].accept(m.file()));
                    card.addRow(row);
                }
            }
            b.addView(card, new LinearLayout.LayoutParams(MP, WC));
            if (b.getParent() instanceof ScrollView sv) sv.scrollTo(0, 0);
        };
        Runnable loadList = () -> {
            final int q = ++seq[0];
            dlg.setTitle(NativeTheme.t("记忆"));
            LinearLayout b = dlg.body();
            b.removeAllViews();
            setFoot.accept(null, null);
            b.addView(ProjectDialogs.noticeTv(ctx, t, NativeTheme.t("加载中…")));
            loader.loadList(
                files -> {
                    if (!dismissed[0] && q == seq[0]) {
                        cached[0] = files == null ? List.of() : files;
                        showList[0].run();
                    }
                },
                err -> {
                    if (!dismissed[0] && q == seq[0]) {
                        b.removeAllViews();
                        b.addView(new PageShellKit.BannerView(ctx, t, "err", err == null ? "?" : err));
                    }
                });
        };
        Runnable goBack = () -> {
            seq[0]++;
            if (cached[0] != null) showList[0].run();
            else loadList.run();
        };
        openFile[0] = file -> {
            final int q = ++seq[0];
            curText[0] = "";
            dlg.setTitle(file);
            LinearLayout b = dlg.body();
            b.removeAllViews();
            setFoot.accept(goBack, null);
            b.addView(ProjectDialogs.noticeTv(ctx, t, NativeTheme.t("加载中…")));
            loader.loadFile(
                file,
                ct -> {
                    if (dismissed[0] || q != seq[0] || ct == null) return;
                    curText[0] = ct.text();
                    dlg.setTitle(ct.isIndex() ? ct.file() : ct.name());
                    b.removeAllViews();
                    String meta = joinMeta(NativeTheme.t("只读"), ct.file(), ProjectModels.formatSize(ct.size()), formatRelTime(ct.mtime()));
                    b.addView(ProjectDialogs.subTv(ctx, t, meta), ProjectDialogs.llp(MP, WC, 0, 0, 0, t.dp(10)));
                    if (curText[0].trim().isEmpty()) {
                        b.addView(ProjectDialogs.noticeTv(ctx, t, NativeTheme.t("（空）")));
                    } else {
                        LinearLayout md = new LinearLayout(ctx);
                        md.setOrientation(LinearLayout.VERTICAL);
                        NativeMarkdownListHelper.renderInto(ctx, t, md, curText[0], null, null);
                        b.addView(md, new LinearLayout.LayoutParams(MP, WC));
                    }
                    setFoot.accept(goBack, () -> { if (onCopy != null) onCopy.accept(curText[0]); });
                    if (b.getParent() instanceof ScrollView sv) sv.scrollTo(0, 0);
                },
                err -> {
                    if (!dismissed[0] && q == seq[0]) {
                        b.removeAllViews();
                        b.addView(new PageShellKit.BannerView(ctx, t, "err", err == null ? "?" : err));
                    }
                });
        };
        loadList.run();
        return new ProjectDialogs.DialogHandle(dlg, () -> { dismissed[0] = true; seq[0]++; });
    }

    static PopupWindow showPopupMenu(View anchor, NativeTheme t, List<ProjectDialogs.MenuSpec> items) {
        if (anchor == null || !anchor.isAttachedToWindow() || items == null || items.isEmpty()) return null;
        Context c = anchor.getContext();
        LinearLayout card = makePopupCard(c, t);
        PopupWindow pop = createPopup(c, t, card, 236);
        for (ProjectDialogs.MenuSpec ms : items) {
            LinearLayout row = ProjectDialogs.clickable(ProjectDialogs.hBox(c));
            row.setPadding(t.dp(10), t.dp(9), t.dp(10), t.dp(9));
            ImageView ic = ProjectDialogs.iv(c);
            ThemeIcons.applyTo(ic, ms.icon(), ms.danger() ? t.errColor : t.fgSub);
            row.addView(ic, ProjectDialogs.llp(t.dp(17), t.dp(17), 0, 0, t.dp(10), 0));
            TextView lbl = ProjectDialogs.tv(c, t, 13.5f, false, ms.danger() ? t.errColor : t.fg);
            lbl.setText(ms.label());
            lbl.setSingleLine(true);
            lbl.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));
            row.setOnClickListener(v -> {
                pop.dismiss();
                ms.action().run();
            });
            card.addView(row, new LinearLayout.LayoutParams(MP, WC));
        }
        positionPopup(anchor, t, pop, card, 236);
        return pop;
    }

    static PopupWindow showPickerPopup(
        View anchor,
        NativeTheme t,
        List<ProjectDialogs.PickOption> options,
        String selected,
        Consumer<String> onPick
    ) {
        if (anchor == null || !anchor.isAttachedToWindow() || options == null || options.isEmpty()) return null;
        Context c = anchor.getContext();
        LinearLayout outer = makePopupCard(c, t);
        ScrollView sv = new ScrollView(c);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list, new ViewGroup.LayoutParams(MP, WC));
        outer.addView(sv, new LinearLayout.LayoutParams(MP, WC));
        PopupWindow pop = createPopup(c, t, outer, 260);
        String sel = selected == null ? "" : selected;
        for (ProjectDialogs.PickOption opt : options) {
            boolean on = sel.equals(opt.value());
            LinearLayout row = ProjectDialogs.clickable(ProjectDialogs.hBox(c));
            row.setPadding(t.dp(10), t.dp(9), t.dp(10), t.dp(9));
            TextView lbl = ProjectDialogs.tv(c, t, 13.5f, on, on ? t.accent : t.fg);
            lbl.setText(opt.label());
            lbl.setSingleLine(true);
            lbl.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));
            if (on) {
                ImageView ck = ProjectDialogs.iv(c);
                ThemeIcons.applyTo(ck, "ic_check", t.accent);
                row.addView(ck, ProjectDialogs.llp(t.dp(15), t.dp(15), t.dp(8), 0, 0, 0));
            }
            row.setOnClickListener(v -> {
                pop.dismiss();
                onPick.accept(opt.value());
            });
            list.addView(row, new LinearLayout.LayoutParams(MP, WC));
        }
        positionPopup(anchor, t, pop, outer, 260);
        return pop;
    }

    static HorizontalScrollView buildColorChipsRow(Context ctx, NativeTheme t, List<String> palette, String[] chosen) {
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout row = ProjectDialogs.hBox(ctx);
        hsv.addView(row, new ViewGroup.LayoutParams(WC, WC));
        List<FrameLayout> chips = new ArrayList<>(palette.size());
        List<ImageView> checks = new ArrayList<>(palette.size());
        Runnable sync = () -> {
            for (int i = 0; i < palette.size(); i++) {
                boolean on = palette.get(i).equalsIgnoreCase(chosen[0]);
                checks.get(i).setVisibility(on ? View.VISIBLE : View.GONE);
                if (chips.get(i).getBackground() instanceof GradientDrawable gd) {
                    gd.setStroke(on ? t.borderPx(2f) : 0, t.fg);
                }
            }
        };
        for (String hex : palette) {
            FrameLayout chip = ProjectDialogs.clickable(new FrameLayout(ctx));
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(ProjectModels.parseHexColor(hex, t.accent));
            chip.setBackground(bg);
            ImageView ck = ProjectDialogs.iv(ctx);
            ThemeIcons.applyTo(ck, "ic_check", 0xFFFFFFFF);
            chip.addView(ck, new FrameLayout.LayoutParams(t.dp(14), t.dp(14), Gravity.CENTER));
            chip.setOnClickListener(v -> {
                chosen[0] = hex;
                sync.run();
            });
            row.addView(chip, ProjectDialogs.llp(t.dp(28), t.dp(28), chips.isEmpty() ? 0 : t.dp(8), 0, 0, 0));
            chips.add(chip);
            checks.add(ck);
        }
        sync.run();
        return hsv;
    }

    static final class RadioCardRef {
        final String key;
        final LinearLayout box;
        final GradientDrawable bg = new GradientDrawable();
        final GradientDrawable dotBg = new GradientDrawable();

        RadioCardRef(String key, LinearLayout box) {
            this.key = key;
            this.box = box;
        }

        void setChecked(boolean on, NativeTheme t) {
            bg.setColor(on ? ThemeTokens.withAlpha(t.accent, t.dark ? 0x26 : 0x16) : SkinPageMetrics.panelBgColor(t.tokens, t.dark));
            bg.setCornerRadius(t.dpF(12f));
            bg.setStroke(t.borderPx(on ? 1.5f : 1f), on ? t.accent : t.border);
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(0);
            dotBg.setStroke(t.borderPx(on ? 5f : 2f), on ? t.accent : t.tokens.fg3Decor);
        }
    }

    static RadioCardRef addRadioCard(
        Context ctx, NativeTheme t, LinearLayout parent, String key, String title, View desc, boolean on
    ) {
        LinearLayout box = ProjectDialogs.clickable(new LinearLayout(ctx));
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.TOP);
        box.setPadding(t.dp(10), t.dp(9), t.dp(12), t.dp(9));
        View dot = new View(ctx);
        RadioCardRef ref = new RadioCardRef(key, box);
        box.setBackground(ref.bg);
        dot.setBackground(ref.dotBg);
        box.addView(dot, ProjectDialogs.llp(t.dp(16), t.dp(16), 0, t.dp(2), t.dp(10), 0));
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tt = ProjectDialogs.tv(ctx, t, 14f, true, t.fg);
        tt.setText(title);
        col.addView(tt, new LinearLayout.LayoutParams(MP, WC));
        if (desc != null) col.addView(desc, ProjectDialogs.llp(MP, WC, 0, t.dp(2), 0, 0));
        box.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));
        ref.setChecked(on, t);
        parent.addView(box, ProjectDialogs.llp(MP, WC, 0, parent.getChildCount() > 0 ? t.dp(6) : 0, 0, 0));
        return ref;
    }

    static String formatRelTime(long ms) {
        if (ms <= 0L) return "";
        long d = Math.max(0L, System.currentTimeMillis() - ms);
        if (d < 60_000L) return NativeTheme.t("刚刚");
        if (d < 3_600_000L) return NativeTheme.f("{0} 分钟前", d / 60_000L);
        if (d < 86_400_000L) return NativeTheme.f("{0} 小时前", d / 3_600_000L);
        if (d < 2_592_000_000L) return NativeTheme.f("{0} 天前", d / 86_400_000L);
        return DateFormat.getDateInstance(DateFormat.SHORT, ProjectDialogs.appLocale()).format(new Date(ms));
    }

    static String formatFreqText(ProjectModels.SchedFreq f) {
        if (f == null) return "";
        String tm = f.time();
        return switch (f.kind()) {
            case "daily" -> NativeTheme.f("每天 {0}", tm);
            case "weekly" -> {
                List<Integer> ds = new ArrayList<>(f.days());
                Collections.sort(ds);
                if (ds.size() == 7) yield NativeTheme.f("每天 {0}", tm);
                if (ds.equals(List.of(1, 2, 3, 4, 5))) yield NativeTheme.f("工作日 {0}", tm);
                Locale loc = ProjectDialogs.appLocale();
                String[] wds = DateFormatSymbols.getInstance(loc).getShortWeekdays();
                List<String> ns = new ArrayList<>(ds.size());
                for (int d : ds) {
                    int i = (d % 7) + 1;
                    String s = i >= 1 && i < wds.length ? wds[i] : String.valueOf(d);
                    ns.add("zh".equals(loc.getLanguage()) ? s.replaceFirst("^(周|週|星期)", "") : s);
                }
                String sep = ("zh".equals(loc.getLanguage()) || "ja".equals(loc.getLanguage())) ? "、" : ", ";
                yield NativeTheme.f("每周{0} {1}", String.join(sep, ns), tm);
            }
            case "monthly" -> "last".equals(f.day())
                ? NativeTheme.f("每月最后一天 {0}", tm)
                : NativeTheme.f("每月 {0} 号 {1}", f.day().isEmpty() ? "1" : f.day(), tm);
            case "every" -> NativeTheme.f("每隔 {0} 小时（{1}–{2}）", f.hours(), f.from(), f.to());
            case "once" -> NativeTheme.f("仅一次 · {0} {1}", f.date(), tm);
            case "cron" -> "cron " + f.cron();
            default -> "";
        };
    }

    private static String joinMeta(String... parts) {
        List<String> o = new ArrayList<>();
        for (String p : parts) if (p != null && !p.isEmpty()) o.add(p);
        return String.join(" · ", o);
    }

    private static LinearLayout makePopupCard(Context c, NativeTheme t) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(t.dp(6), t.dp(6), t.dp(6), t.dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.panelBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(12f));
        bg.setStroke(t.borderPx(1f), t.border);
        card.setBackground(bg);
        return card;
    }

    private static PopupWindow createPopup(Context c, NativeTheme t, View content, int maxWDp) {
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        PopupWindow pop = new PopupWindow(content, Math.min(t.dp(maxWDp), dm.widthPixels - t.dp(16)), WC, true);
        ThemeDialogHelper.preparePopupWindow(pop, c, null, 0f);
        return pop;
    }

    private static void positionPopup(View anchor, NativeTheme t, PopupWindow pop, View content, int maxWDp) {
        DisplayMetrics dm = anchor.getContext().getResources().getDisplayMetrics();
        int popW = Math.min(t.dp(maxWDp), dm.widthPixels - t.dp(16));
        int maxH = Math.min(t.dp(360), dm.heightPixels - t.dp(32));
        content.measure(
            View.MeasureSpec.makeMeasureSpec(popW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
        int h = Math.min(maxH, content.getMeasuredHeight());
        pop.setHeight(h);
        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        int x = Math.max(t.dp(8), Math.min(loc[0] + anchor.getWidth() - popW, dm.widthPixels - popW - t.dp(8)));
        int y = loc[1] + anchor.getHeight() + t.dp(2);
        if (y + h > dm.heightPixels - t.dp(8)) y = Math.max(t.dp(8), loc[1] - h - t.dp(2));
        pop.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
    }
}
