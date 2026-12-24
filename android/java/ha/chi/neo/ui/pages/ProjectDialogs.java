package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** 项目整页弹窗、选择器与共用视图助手（新建 3 模式 + 防抖路径预览、重命名、换色、双确认删除、只读记忆 Markdown 查看器）。 */
public final class ProjectDialogs {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final long WHERE_DEBOUNCE_MS = 200L;

    record DialogHandle(FormControlsKit.GoldenDialog dialog, Runnable cleanup) {}
    record MenuSpec(String icon, String label, boolean danger, Runnable action) {}
    record PickOption(String value, String label) {}
    interface WhereLoader { void load(String name, Consumer<String> onPath); }
    interface CreateHandler {
        void submit(String name, String mode, String dir, String url, String instr, String color, Runnable onOk, Runnable onFail);
    }
    interface DeleteHandler { void submit(boolean withDir, Runnable onOk, Runnable onFail); }
    interface MemoryLoader {
        void loadList(Consumer<List<ProjectModels.MemoryEntry>> onOk, Consumer<String> onErr);
        void loadFile(String file, Consumer<ProjectModels.MemoryContent> onOk, Consumer<String> onErr);
    }

    private ProjectDialogs() {}

    static DialogHandle buildNewProjectDialog(
        Context ctx, NativeTheme t, String workspace, List<String> colors, int existingCount,
        Handler ui, WhereLoader whereLoader, CreateHandler onCreate, Consumer<String> onToast
    ) {
        String ws = workspace == null ? "" : workspace;
        String defName = NativeTheme.t("新项目");
        List<String> palette = colors == null || colors.isEmpty() ? ProjectModels.DEFAULT_COLORS : colors;
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(
            ctx, t, NativeTheme.t("新建项目"), SkinPageMetrics.SHEET_MAX_W_DP);
        LinearLayout body = dlg.body();

        body.addView(fieldLabel(ctx, t, NativeTheme.t("名称"), false));
        EditText nameEt = styledEditText(ctx, t, defName, false, false);
        nameEt.setText(defName);
        nameEt.setSelection(0, defName.length());
        body.addView(nameEt, new LinearLayout.LayoutParams(MP, WC));

        body.addView(fieldLabel(ctx, t, NativeTheme.t("目录"), true));
        String[] mode = { "new" };
        TextView whereTv = tv(ctx, t, 12f, false, t.fgMuted);
        whereTv.setTypeface(t.monoTypeface);
        whereTv.setText(ProjectModels.joinPath(ws, ProjectModels.slugName(defName)));
        List<ProjectDialogsHelper.RadioCardRef> radios = List.of(
            ProjectDialogsHelper.addRadioCard(ctx, t, body, "new", NativeTheme.t("在工作区新建"), whereTv, true),
            ProjectDialogsHelper.addRadioCard(ctx, t, body, "dir", NativeTheme.t("用已有的目录"),
                subTv(ctx, t, NativeTheme.t("以前在这个目录里开的对话自动归进来")), false),
            ProjectDialogsHelper.addRadioCard(ctx, t, body, "git", NativeTheme.t("从 git 克隆"),
                subTv(ctx, t, NativeTheme.t("填仓库地址，克隆到工作区")), false));

        EditText dirEt = styledEditText(ctx, t, ws.isEmpty() ? "/sdcard/…" : (ws + "/…"), true, false);
        if (!ws.isEmpty()) dirEt.setText(ws.endsWith("/") ? ws : (ws + "/"));
        dirEt.setVisibility(View.GONE);
        body.addView(dirEt, llp(MP, WC, 0, t.dp(8), 0, 0));
        EditText urlEt = styledEditText(ctx, t, "https://github.com/…", true, false);
        urlEt.setVisibility(View.GONE);
        body.addView(urlEt, llp(MP, WC, 0, t.dp(8), 0, 0));

        body.addView(fieldLabel(ctx, t, NativeTheme.t("换颜色"), true));
        String[] chosenColor = { palette.get(Math.max(0, existingCount) % palette.size()) };
        body.addView(ProjectDialogsHelper.buildColorChipsRow(ctx, t, palette, chosenColor), new LinearLayout.LayoutParams(MP, WC));

        body.addView(fieldLabel(ctx, t, NativeTheme.isCodex()
            ? NativeTheme.t("指令（写进 AGENTS.md，可留空）")
            : NativeTheme.t("指令（写进 GEMINI.md，可留空）"), true));
        EditText instrEt = styledEditText(ctx, t, NativeTheme.t("这个项目是什么、怎么构建、有什么规矩…"), true, true);
        instrEt.setMinLines(4);
        body.addView(instrEt, new LinearLayout.LayoutParams(MP, WC));

        int[] whereSeq = { 0 };
        Runnable[] pendingWhere = { null };
        boolean[] dismissed = { false };
        Runnable syncMode = () -> {
            dirEt.setVisibility("dir".equals(mode[0]) ? View.VISIBLE : View.GONE);
            urlEt.setVisibility("git".equals(mode[0]) ? View.VISIBLE : View.GONE);
            for (ProjectDialogsHelper.RadioCardRef rc : radios) rc.setChecked(rc.key.equals(mode[0]), t);
            String curName = textOf(nameEt);
            whereTv.setText(ProjectModels.joinPath(ws, ProjectModels.slugName(curName)));
            if (pendingWhere[0] != null) {
                ui.removeCallbacks(pendingWhere[0]);
                pendingWhere[0] = null;
            }
            final int q = ++whereSeq[0];
            if (!"new".equals(mode[0]) || whereLoader == null) return;
            pendingWhere[0] = () -> whereLoader.load(curName, p -> {
                if (!dismissed[0] && q == whereSeq[0] && p != null && !p.isEmpty()) whereTv.setText(p);
            });
            ui.postDelayed(pendingWhere[0], WHERE_DEBOUNCE_MS);
        };
        for (ProjectDialogsHelper.RadioCardRef rc : radios) {
            rc.box.setOnClickListener(v -> { mode[0] = rc.key; syncMode.run(); });
        }
        watchText(nameEt, ignored -> syncMode.run());
        syncMode.run();

        boolean[] busy = { false };
        TextView[] okBtn = new TextView[1];
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        okBtn[0] = dlg.addFooterButton(NativeTheme.t("创建"), "primary", () -> {
            if (busy[0]) return;
            String name = textOf(nameEt).trim();
            String dir = textOf(dirEt).trim();
            String url = textOf(urlEt).trim();
            String instr = textOf(instrEt);
            if (name.isEmpty()) { onToast.accept(NativeTheme.t("项目名不能为空")); return; }
            if ("dir".equals(mode[0]) && dir.isEmpty()) { onToast.accept(NativeTheme.f("目录不存在：{0}", "")); return; }
            if ("git".equals(mode[0]) && !ProjectModels.isValidGitUrl(url)) {
                onToast.accept(NativeTheme.t("仓库地址要以 https:// 或 git@ 开头"));
                return;
            }
            busy[0] = true;
            okBtn[0].setEnabled(false);
            okBtn[0].setAlpha(0.5f);
            okBtn[0].setText(NativeTheme.t("git".equals(mode[0]) ? "正在克隆…" : "创建中…"));
            onCreate.submit(
                name, mode[0], dir, url, instr, chosenColor[0],
                () -> { if (!dismissed[0] && dlg.isShowing()) dlg.dismiss(); },
                () -> {
                    busy[0] = false;
                    if (!dismissed[0]) {
                        okBtn[0].setEnabled(true);
                        okBtn[0].setAlpha(1f);
                        okBtn[0].setText(NativeTheme.t("创建"));
                    }
                });
        });
        return new DialogHandle(dlg, () -> {
            dismissed[0] = true;
            whereSeq[0]++;
            if (pendingWhere[0] != null) {
                ui.removeCallbacks(pendingWhere[0]);
                pendingWhere[0] = null;
            }
        });
    }

    static FormControlsKit.GoldenDialog buildRenameDialog(
        Context ctx, NativeTheme t, ProjectModels.ProjectSummary p, Consumer<String> onSave
    ) {
        return ProjectDialogsHelper.buildRenameDialog(ctx, t, p, onSave);
    }

    static FormControlsKit.GoldenDialog buildColorPickerDialog(
        Context ctx, NativeTheme t, ProjectModels.ProjectSummary p, List<String> colors, Consumer<String> onPick
    ) {
        List<String> palette = colors == null || colors.isEmpty() ? ProjectModels.DEFAULT_COLORS : colors;
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(ctx, t, NativeTheme.t("换颜色"), 420);
        PageShellKit.CardList list = new PageShellKit.CardList(ctx, t);
        for (String hex : palette) {
            LinearLayout row = clickable(hBox(ctx));
            row.setPadding(0, t.dp(10), 0, t.dp(10));
            View dot = new View(ctx);
            GradientDrawable dbg = new GradientDrawable();
            dbg.setShape(GradientDrawable.OVAL);
            dbg.setColor(ProjectModels.parseHexColor(hex, t.accent));
            dot.setBackground(dbg);
            row.addView(dot, llp(t.dp(18), t.dp(18), 0, 0, t.dp(12), 0));
            TextView lbl = tv(ctx, t, 14f, hex.equalsIgnoreCase(p.color()), t.fg);
            lbl.setTypeface(t.monoTypeface);
            lbl.setText(hex);
            row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));
            if (hex.equalsIgnoreCase(p.color())) {
                ImageView ck = iv(ctx);
                ThemeIcons.applyTo(ck, "ic_check", t.accent);
                row.addView(ck, new LinearLayout.LayoutParams(t.dp(16), t.dp(16)));
            }
            row.setOnClickListener(v -> { dlg.dismiss(); onPick.accept(hex); });
            list.addRow(row);
        }
        dlg.body().addView(list, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(NativeTheme.t("关闭"), "ghost", dlg::dismiss);
        return dlg;
    }

    static FormControlsKit.GoldenDialog buildDeleteProjectDialog(
        Context ctx, NativeTheme t, ProjectModels.ProjectSummary p,
        Consumer<FormControlsKit.GoldenDialog> onTrackNested, DeleteHandler onDelete
    ) {
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(
            ctx, t, NativeTheme.f("删除项目「{0}」", p.name()), 480);
        String[] how = { "keep" };
        List<ProjectDialogsHelper.RadioCardRef> radios = List.of(
            ProjectDialogsHelper.addRadioCard(ctx, t, dlg.body(), "keep", NativeTheme.t("只删项目，目录和对话都留着"),
                subTv(ctx, t, NativeTheme.f("对话回到「不在项目里」，目录还在 {0}", p.path())), true),
            ProjectDialogsHelper.addRadioCard(ctx, t, dlg.body(), "dir", NativeTheme.t("连目录一起删"),
                subTv(ctx, t, NativeTheme.t("对话进回收站（可恢复），目录直接删掉，不可恢复")), false));
        for (ProjectDialogsHelper.RadioCardRef rc : radios) {
            rc.box.setOnClickListener(v -> {
                how[0] = rc.key;
                for (ProjectDialogsHelper.RadioCardRef x : radios) x.setChecked(x.key.equals(how[0]), t);
            });
        }
        boolean[] busy = { false };
        TextView[] delBtn = new TextView[1];
        Runnable exec = () -> {
            if (busy[0]) return;
            busy[0] = true;
            delBtn[0].setEnabled(false);
            delBtn[0].setAlpha(0.5f);
            onDelete.submit(
                "dir".equals(how[0]),
                () -> { if (dlg.isShowing()) dlg.dismiss(); },
                () -> {
                    busy[0] = false;
                    if (dlg.isShowing()) {
                        delBtn[0].setEnabled(true);
                        delBtn[0].setAlpha(1f);
                    }
                });
        };
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        delBtn[0] = dlg.addFooterButton(NativeTheme.t("删除"), "danger", () -> {
            if (busy[0]) return;
            if (!"dir".equals(how[0])) { exec.run(); return; }
            FormControlsKit.GoldenDialog cf = FormControlsKit.GoldenDialog.compact(ctx, t, NativeTheme.t("确认删除"), 420);
            TextView msg = tv(ctx, t, 13.5f, false, t.fgSub);
            msg.setText(NativeTheme.f("目录 {0} 会被直接删掉，不能恢复。确定？", p.path()));
            msg.setLineSpacing(t.dpF(2f), 1f);
            cf.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
            cf.addFooterButton(NativeTheme.t("取消"), "ghost", cf::dismiss);
            cf.addFooterButton(NativeTheme.t("删除"), "danger", () -> { cf.dismiss(); exec.run(); });
            if (onTrackNested != null) onTrackNested.accept(cf);
            cf.show();
        });
        return dlg;
    }

    static FormControlsKit.GoldenDialog buildConfirmDiscardDialog(Context ctx, NativeTheme t, Runnable onDiscard) {
        return ProjectDialogsHelper.buildConfirmDiscardDialog(ctx, t, onDiscard);
    }

    static DialogHandle buildMemoryViewerDialog(Context ctx, NativeTheme t, MemoryLoader loader, Consumer<String> onCopy) {
        return ProjectDialogsHelper.buildMemoryViewerDialog(ctx, t, loader, onCopy);
    }

    static PopupWindow showPopupMenu(View anchor, NativeTheme t, List<MenuSpec> items) {
        return ProjectDialogsHelper.showPopupMenu(anchor, t, items);
    }

    static PopupWindow showPickerPopup(View anchor, NativeTheme t, List<PickOption> options, String selected, Consumer<String> onPick) {
        return ProjectDialogsHelper.showPickerPopup(anchor, t, options, selected, onPick);
    }

    static LinearLayout twoLineRow(
        Context ctx, NativeTheme t, String icon, int iconTint, String title, boolean bold, String sub, View trailing
    ) {
        LinearLayout row = hBox(ctx);
        row.setPadding(0, t.dp(10), 0, t.dp(10));
        if (icon != null) {
            ImageView ic = iv(ctx);
            ThemeIcons.applyTo(ic, icon, iconTint);
            row.addView(ic, llp(t.dp(15), t.dp(15), 0, 0, t.dp(8), 0));
        }
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tt = tv(ctx, t, 14f, bold, t.fg);
        tt.setText(title);
        tt.setSingleLine(true);
        tt.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(tt);
        if (sub != null && !sub.isEmpty()) col.addView(subTv(ctx, t, sub), llp(MP, WC, 0, t.dp(2), 0, 0));
        row.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));
        if (trailing != null) row.addView(trailing, llp(WC, WC, t.dp(8), 0, 0, 0));
        return row;
    }

    static View makeDropdownRow(Context ctx, NativeTheme t, String label, String value, View.OnClickListener onClick) {
        LinearLayout row = hBox(ctx);
        row.setPadding(0, t.dp(10), 0, t.dp(10));
        TextView lbl = tv(ctx, t, 14f, true, t.fg);
        lbl.setText(label);
        row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));
        LinearLayout pill = clickable(hBox(ctx));
        pill.setPadding(t.dp(10), t.dp(6), t.dp(8), t.dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(8f));
        bg.setStroke(t.borderPx(1f), t.border);
        pill.setBackground(bg);
        TextView val = tv(ctx, t, 13f, false, t.fg);
        val.setText(value);
        val.setSingleLine(true);
        val.setEllipsize(TextUtils.TruncateAt.END);
        val.setMaxWidth(t.dp(180));
        pill.addView(val, new LinearLayout.LayoutParams(WC, WC));
        ImageView ch = iv(ctx);
        ThemeIcons.applyTo(ch, "ic_chev_down", t.tokens.fg3Decor);
        pill.addView(ch, llp(t.dp(14), t.dp(14), t.dp(6), 0, 0, 0));
        if (onClick == null) {
            pill.setEnabled(false); pill.setClickable(false); pill.setFocusable(false); pill.setAlpha(0.5f);
        } else {
            pill.setOnClickListener(onClick);
        }
        row.addView(pill, llp(WC, WC, t.dp(8), 0, 0, 0));
        return row;
    }

    static EditText styledEditText(Context ctx, NativeTheme t, String hint, boolean mono, boolean multiLine) {
        EditText et = new EditText(ctx);
        et.setIncludeFontPadding(false);
        et.setSingleLine(!multiLine);
        if (multiLine) et.setGravity(Gravity.TOP | Gravity.START);
        et.setHint(hint == null ? "" : hint);
        et.setTextColor(t.fg);
        et.setHintTextColor(t.tokens.fg3Decor);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(mono ? 13f : 14.5f));
        et.setTypeface(mono ? t.monoTypeface : t.uiTypeface);
        et.setPadding(t.dp(11), t.dp(9), t.dp(11), t.dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(10f));
        bg.setStroke(t.borderPx(1f), t.border);
        et.setBackground(bg);
        FormControlsKit.applyAccentCursor(et, t);
        return et;
    }

    static void watchText(EditText et, Consumer<String> onChange) {
        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { onChange.accept(s == null ? "" : s.toString()); }
        });
    }

    static String formatRelTime(long ms) { return ProjectDialogsHelper.formatRelTime(ms); }
    static String formatFreqText(ProjectModels.SchedFreq f) { return ProjectDialogsHelper.formatFreqText(f); }

    static TextView tv(Context c, NativeTheme t, float sp, boolean bold, int col) {
        TextView v = new TextView(c);
        v.setIncludeFontPadding(false);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        v.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        v.setTextColor(col);
        return v;
    }

    static ImageView iv(Context c) {
        ImageView v = new ImageView(c);
        v.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        return v;
    }

    static LinearLayout hBox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setBaselineAligned(false);
        return l;
    }

    static <V extends View> V clickable(V v) {
        v.setClickable(true);
        v.setFocusable(true);
        v.setStateListAnimator(null);
        return v;
    }

    static LinearLayout.LayoutParams llp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }

    static Locale appLocale() {
        String l = NativeHostBridge.lang();
        return (l == null || l.trim().isEmpty()) ? Locale.getDefault() : Locale.forLanguageTag(l.trim().replace('_', '-'));
    }

    static TextView noticeTv(Context ctx, NativeTheme t, String text) {
        TextView v = tv(ctx, t, 12.5f, false, t.fgMuted);
        v.setText(text);
        v.setPadding(0, t.dp(10), 0, t.dp(10));
        return v;
    }

    static ImageView iconBtn(
        Context ctx, NativeTheme t, String icon, String desc, int tint, int szDp, int padDp, View.OnClickListener fn
    ) {
        ImageView iv = clickable(iv(ctx));
        iv.setContentDescription(desc);
        int p = t.dp(padDp);
        iv.setPadding(p, p, p, p);
        ThemeIcons.applyTo(iv, icon, tint);
        iv.setLayoutParams(new LinearLayout.LayoutParams(t.dp(szDp), t.dp(szDp)));
        iv.setOnClickListener(fn);
        return iv;
    }

    static TextView subTv(Context ctx, NativeTheme t, String text) {
        TextView v = tv(ctx, t, 12f, false, t.fgMuted);
        v.setText(text);
        return v;
    }

    private static TextView fieldLabel(Context ctx, NativeTheme t, String text, boolean topGap) {
        TextView l = tv(ctx, t, 13f, true, t.fgSub);
        l.setText(text);
        l.setLayoutParams(llp(MP, WC, 0, t.dp(topGap ? 14 : 2), 0, t.dp(5)));
        return l;
    }

    private static String textOf(EditText et) {
        return et.getText() == null ? "" : et.getText().toString();
    }
}
