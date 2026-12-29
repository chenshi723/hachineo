package ha.chi.neo.ui.files;

import android.app.Dialog;
import android.content.Context;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.WorkspaceArchiveModels;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** WorkspaceArchivePanel 的弹窗集合（预览文本、文件名编码、密码、解压目标、项多选、6 格式打包）。 */
final class WorkspaceArchiveDialogs {
    private static final int MP = WorkspaceArchiveViews.MP;
    private static final int WC = WorkspaceArchiveViews.WC;

    private WorkspaceArchiveDialogs() {}

    static void showTextPreviewDialog(
        Context ctx, NativeTheme theme, WorkspaceArchiveModels.PreviewResult pv,
        String archivePath, WorkspaceArchiveBackend.Callbacks callbacks,
        WorkspaceFileDialogs.DialogHolder dialogs
    ) {
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(ctx, theme, pv.name());
        TextView tv = WorkspaceArchiveViews.makeTv(ctx, theme, 12.5f, false, theme.fg, null);
        tv.setTypeface(theme.monoTypeface);
        tv.setText(pv.truncated() ? pv.text() + "\n…(" + NativeTheme.t("只显示开头的一部分") + ")" : pv.text());
        gd.body().addView(tv, new LinearLayout.LayoutParams(MP, WC));
        if (!pv.tempPath().isEmpty() && callbacks != null) {
            gd.addFooterButton(NativeTheme.t("查看"), "primary", () -> {
                gd.dismiss();
                callbacks.onOpenPreviewFile(pv.tempPath(), pv.name(), archivePath);
            });
        }
        gd.addFooterButton(UiCopy.close(), "ghost", gd::dismiss);
        dialogs.show(gd, null);
    }

    static void showEncodingDialog(
        Context ctx, NativeTheme theme, View anchor, WorkspaceArchiveModels.ArchiveInfo info,
        String curEncoding, Consumer<String> onPick, WorkspaceFileDialogs.DialogHolder dialogs
    ) {
        List<String> encs = (info != null && info.encodings().size() > 1)
            ? info.encodings() : WorkspaceArchiveModels.DEFAULT_ENCODINGS;
        String[] labels = new String[encs.size()];
        int checked = 0;
        for (int i = 0; i < encs.size(); i++) {
            String e = encs.get(i);
            labels[i] = "auto".equalsIgnoreCase(e) ? NativeTheme.t("自动") : e.toUpperCase(Locale.ROOT);
            if (e.equalsIgnoreCase(curEncoding)) checked = i;
        }
        WorkspaceFileMenuPopover.showSingleChoice(
            ctx, theme, anchor, NativeTheme.t("文件名编码"), labels, checked,
            i -> onPick.accept(encs.get(i)), dialogs);
    }

    static void showPasswordDialog(
        Context ctx, NativeTheme theme, String archivePath, boolean wrong,
        Consumer<String> onSubmit, WorkspaceFileDialogs.DialogHolder dialogs
    ) {
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(ctx, theme, NativeTheme.t("输入密码"));
        if (gd.dialog().getWindow() != null) {
            gd.dialog().getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        TextView note = WorkspaceArchiveViews.makeTv(ctx, theme, 12.5f, false, theme.fgSub, null);
        note.setText(WorkspaceFiles.name(archivePath));
        gd.body().addView(note, WorkspaceArchiveViews.llp(MP, WC, 0, 0, 0, theme.dp(8)));
        if (wrong) {
            gd.body().addView(
                new PageShellKit.BannerView(ctx, theme, "err", NativeTheme.t("密码不对，再试一次")),
                WorkspaceArchiveViews.llp(MP, WC, 0, 0, 0, theme.dp(10)));
        }
        EditText pwIn = WorkspaceArchiveViews.styledInput(ctx, theme, NativeTheme.t("输入密码"), true);
        gd.body().setFocusableInTouchMode(true);
        gd.body().addView(pwIn, new LinearLayout.LayoutParams(MP, WC));
        pwIn.clearFocus();
        gd.addFooterButton(UiCopy.cancel(), "ghost", gd::dismiss);
        gd.addFooterButton(UiCopy.confirm(), "primary", () -> {
            String v = pwIn.getText() == null ? "" : pwIn.getText().toString();
            pwIn.setText("");
            gd.dismiss();
            onSubmit.accept(v);
        });
        dialogs.show(gd, () -> pwIn.setText(""));
    }

    static void showExtractDialog(
        Context ctx, NativeTheme theme, String archivePath, List<String> items,
        String password, String encoding, Consumer<WorkspaceArchiveModels.ExtractRequest> onConfirm,
        WorkspaceFileDialogs.DialogHolder dialogs
    ) {
        String baseDir = WorkspaceFiles.parent(archivePath);
        String stem = WorkspaceArchiveViews.archiveStem(WorkspaceFiles.name(archivePath));
        String defDest = WorkspaceArchiveViews.joinChild(baseDir, stem);
        String what = (items == null || items.isEmpty())
            ? NativeTheme.t("全部")
            : (items.size() == 1 ? WorkspaceFiles.name(items.get(0)) : NativeTheme.f("选中的 {0} 项", items.size()));
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(ctx, theme, NativeTheme.f("解压 {0}", what));
        gd.body().setFocusableInTouchMode(true);
        EditText destIn = WorkspaceArchiveViews.styledInput(ctx, theme, defDest, false);
        destIn.setTypeface(theme.monoTypeface);
        destIn.setText(defDest);
        destIn.setSelection(defDest.length());
        destIn.clearFocus();
        WorkspaceArchiveViews.addField(gd.body(), ctx, theme, "解压到", destIn, 8);
        LinearLayout q = WorkspaceArchiveViews.hRow(ctx);
        q.addView(PageShellKit.StyledButton.makeButton(ctx, theme, "./" + stem + "/", "ghost", true, () -> destIn.setText(defDest)));
        q.addView(WorkspaceArchiveViews.mkBtn(ctx, theme, "当前目录", "ghost", () -> destIn.setText(baseDir)),
            WorkspaceArchiveViews.llp(WC, WC, theme.dp(8), 0, 0, 0));
        gd.body().addView(q, WorkspaceArchiveViews.llp(MP, WC, 0, 0, 0, theme.dp(8)));
        TextView hint = WorkspaceArchiveViews.makeTv(ctx, theme, 11.5f, false, theme.tokens.fg3Decor, null);
        hint.setText(NativeTheme.t("目标里已有同名的文件不会被覆盖，新解出来的会改名为「名字 (2)」。软链接不解出。"));
        gd.body().addView(hint, new LinearLayout.LayoutParams(MP, WC));
        gd.addFooterButton(UiCopy.cancel(), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("解压"), "primary", () -> {
            String dest = WorkspaceArchiveViews.trimPath(destIn.getText() == null ? "" : destIn.getText().toString());
            if (!dest.startsWith("/")) {
                UiToast.show(ctx, NativeTheme.t("要写完整路径（以 / 开头）"));
                return;
            }
            gd.dismiss();
            onConfirm.accept(new WorkspaceArchiveModels.ExtractRequest(archivePath, dest, items, password, encoding));
        });
        dialogs.show(gd, null);
    }

    static void showPickItemsDialog(
        Context ctx, NativeTheme theme, String dir, List<WorkspaceFiles.Entry> ents,
        Consumer<List<String>> onChosen, WorkspaceFileDialogs.DialogHolder dialogs
    ) {
        String[] names = new String[ents.size()];
        boolean[] picked = new boolean[ents.size()];
        int nonArc = 0;
        for (int i = 0; i < ents.size(); i++) {
            WorkspaceFiles.Entry e = ents.get(i);
            names[i] = e.directory() ? e.name() + "/" : e.name();
            if (!WorkspaceArchiveViews.isFolderArchive(e)) {
                picked[i] = true;
                nonArc++;
            }
        }
        if (nonArc == 0) {
            for (int i = 0; i < picked.length; i++) picked[i] = true;
        }
        dialogs.show(WorkspaceFileDialogs.buildMultiChoiceDialog(
            ctx, theme, NativeTheme.t("选择要压缩的项"), names, picked, () -> {
                List<String> chosen = new ArrayList<>();
                for (int i = 0; i < ents.size(); i++) {
                    if (picked[i]) chosen.add(WorkspaceArchiveViews.joinChild(dir, ents.get(i).name()));
                }
                if (chosen.isEmpty()) UiToast.show(ctx, NativeTheme.t("请至少选择一项"));
                else onChosen.accept(chosen);
            }), null);
    }

    /** 6 格式压缩创建弹层（可被文件树多选直接复用；含密码输入栏时对窗口启用 FLAG_SECURE）。 */
    static FormControlsKit.GoldenDialog showCreateArchiveDialog(
        Context ctx, NativeTheme theme, String targetDir, List<String> items,
        Consumer<WorkspaceArchiveModels.CreateRequest> onConfirm, Consumer<Dialog> onDismiss
    ) {
        if (!ThemeDialogControls.isContextUsable(ctx)) return null;
        List<String> safe = items == null ? Collections.emptyList() : new ArrayList<>(items);
        String dir = WorkspaceArchiveViews.trimPath(targetDir);
        if (dir.isEmpty()) dir = "/sdcard";
        String title = safe.size() == 1
            ? NativeTheme.f("压缩「{0}」", WorkspaceFiles.name(safe.get(0)))
            : NativeTheme.f("压缩 {0} 项", safe.size());
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(ctx, theme, title);
        if (gd.dialog().getWindow() != null) {
            gd.dialog().getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        String def = safe.size() == 1
            ? WorkspaceArchiveViews.archiveStem(WorkspaceFiles.name(safe.get(0)))
            : WorkspaceFiles.name(dir);
        if (def.isEmpty() || "/".equals(def)) def = "archive";
        LinearLayout body = gd.body();
        LinearLayout lvlBox = WorkspaceArchiveViews.vBox(ctx);
        LinearLayout pwBox = WorkspaceArchiveViews.vBox(ctx);
        body.setFocusableInTouchMode(true);
        EditText nameIn = WorkspaceArchiveViews.styledInput(ctx, theme, def, false);
        nameIn.setText(def);
        nameIn.setSelection(def.length());
        nameIn.clearFocus();
        WorkspaceArchiveViews.addField(body, ctx, theme, "压缩包名称", nameIn, 10);
        FormControlsKit.SegmentedBar fmtBar = new FormControlsKit.SegmentedBar(ctx, theme);
        FormControlsKit.SegmentedBar lvlBar = new FormControlsKit.SegmentedBar(ctx, theme);
        List<FormControlsKit.SegmentedBar.Option> opts = new ArrayList<>();
        for (WorkspaceArchiveModels.FormatSpec sp : WorkspaceArchiveModels.FORMATS) {
            opts.add(new FormControlsKit.SegmentedBar.Option(sp.id(), sp.ext()));
        }
        fmtBar.setOptions(opts);
        fmtBar.setSelected("zip");
        WorkspaceArchiveViews.addField(body, ctx, theme, "格式", fmtBar, 10);
        lvlBar.setOptions(
            new String[] { "0", "1", "5", "9" },
            new String[] { NativeTheme.t("仅存储"), NativeTheme.t("最快"), NativeTheme.t("标准"), NativeTheme.t("极限") });
        lvlBar.setSelected("5");
        WorkspaceArchiveViews.addField(lvlBox, ctx, theme, "压缩级别", lvlBar, 0);
        body.addView(lvlBox, WorkspaceArchiveViews.llp(MP, WC, 0, 0, 0, theme.dp(10)));
        EditText pwIn = WorkspaceArchiveViews.styledInput(ctx, theme, NativeTheme.t("密码（没加密就留空）"), true);
        pwIn.clearFocus();
        WorkspaceArchiveViews.addField(pwBox, ctx, theme, "密码（可选，zip / 7z）", pwIn, 0);
        body.addView(pwBox, WorkspaceArchiveViews.llp(MP, WC, 0, 0, 0, theme.dp(6)));
        FormControlsKit.ToggleSwitch encSw = new FormControlsKit.ToggleSwitch(ctx, theme);
        FormControlsKit.SettingRow encRow = new FormControlsKit.SettingRow(
            ctx, theme, NativeTheme.t("连文件名一起加密（7z）"), null, encSw);
        body.addView(encRow, new LinearLayout.LayoutParams(MP, WC));
        TextView note = WorkspaceArchiveViews.makeTv(ctx, theme, 11.5f, false, theme.tokens.fg3Decor, null);
        note.setText(NativeTheme.t("zip 加密用 AES-256；老的解压软件可能打不开，要通用就别设密码。.ssh 这类凭据目录不会打进去。"));
        body.addView(note, WorkspaceArchiveViews.llp(MP, WC, 0, theme.dp(8), 0, 0));
        Consumer<String> syncFmt = id -> {
            WorkspaceArchiveModels.FormatSpec sp = WorkspaceArchiveModels.formatById(id);
            if (sp == null) return;
            lvlBox.setVisibility(sp.supportsLevel() ? View.VISIBLE : View.GONE);
            pwBox.setVisibility(sp.supportsPassword() ? View.VISIBLE : View.GONE);
            pwIn.setEnabled(sp.supportsPassword());
            if (!sp.supportsPassword()) pwIn.setText("");
            encRow.setVisibility(sp.supportsEncryptNames() ? View.VISIBLE : View.GONE);
            if (!sp.supportsEncryptNames()) encSw.setChecked(false);
        };
        fmtBar.setOnSelect(syncFmt);
        syncFmt.accept("zip");
        final String outDir = dir;
        gd.addFooterButton(UiCopy.cancel(), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("压缩"), "primary", () -> {
            WorkspaceArchiveModels.FormatSpec sp = WorkspaceArchiveModels.formatById(fmtBar.getSelectedId());
            if (sp == null || safe.isEmpty()) return;
            String raw = nameIn.getText() == null ? "" : nameIn.getText().toString().trim();
            if (raw.isEmpty() || ".".equals(raw) || "..".equals(raw) || raw.indexOf('/') >= 0 || raw.indexOf('\0') >= 0) {
                UiToast.show(ctx, NativeTheme.t("名称里不能有 /"));
                return;
            }
            String outName = raw.toLowerCase(Locale.ROOT).endsWith(sp.ext()) ? raw : (raw + sp.ext());
            String pw = sp.supportsPassword() && pwIn.getText() != null ? pwIn.getText().toString() : "";
            boolean encNames = sp.supportsEncryptNames() && !pw.isEmpty() && encSw.isChecked();
            pwIn.setText("");
            gd.dismiss();
            if (onConfirm != null) {
                onConfirm.accept(new WorkspaceArchiveModels.CreateRequest(
                    safe, WorkspaceArchiveViews.joinChild(outDir, outName), sp.id(),
                    WorkspaceArchiveViews.parseLevel(lvlBar.getSelectedId()), pw, encNames));
            }
        });
        gd.setOnDismiss(() -> {
            pwIn.setText("");
            if (onDismiss != null) onDismiss.accept(gd.dialog());
        });
        return WorkspaceFileMenuPopover.safeShowDialog(gd, ctx, theme) ? gd : null;
    }
}
