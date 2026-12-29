package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.PdfToolRequest;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.net.ToolGatewayClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Read-only multi-select of PDFs already visible to the main gateway, without access to its private UID. */
final class PdfFileChooser {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Activity act;
    private final Supplier<NativeTheme> themeSupplier;
    private Session active;

    PdfFileChooser(Activity act, Supplier<NativeTheme> themeSupplier) {
        this.act = act;
        this.themeSupplier = themeSupplier;
    }

    void show(String folder, Consumer<List<String>> callback) {
        close();
        if (!ThemeDialogControls.isContextUsable(act)) return;
        NativeTheme theme = themeSupplier != null ? themeSupplier.get() : null;
        if (theme == null) theme = NativeTheme.resolve(act, null);
        Session s = new Session(theme, callback);
        if (s.closed) return;
        active = s;
        s.open(folder);
    }

    void close() {
        Session cur = active;
        active = null;
        if (cur == null) return;
        ThemeDialogControls.safeDismiss(cur.dialog.dialog());
        cur.dispose();
    }

    private final class Session {
        private final Handler ui = new Handler(Looper.getMainLooper());
        private final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "native-pdf-picker"));
        private final ToolGatewayClient gateway = new ToolGatewayClient(act);
        private final NativeTheme theme;
        private final FormControlsKit.GoldenDialog dialog;
        private final LinearLayout rowsBox;
        private final ScrollView scroll;
        private final TextView location, progress, upBtn;
        private final LinkedHashSet<String> selected = new LinkedHashSet<>();
        private String parent = "";
        private int generation;
        private boolean closed;

        Session(NativeTheme theme, Consumer<List<String>> callback) {
            this.theme = theme;
            dialog = new FormControlsKit.GoldenDialog(act, theme, NativeTheme.t("选择 PDF…"), 500);

            LinearLayout contents = new LinearLayout(act);
            contents.setOrientation(LinearLayout.VERTICAL);
            int padH = theme.dp(16);
            contents.setPadding(padH, theme.dp(12), padH, theme.dp(10));

            LinearLayout navRow = new LinearLayout(act);
            navRow.setOrientation(LinearLayout.HORIZONTAL);
            navRow.setGravity(Gravity.CENTER_VERTICAL);
            upBtn = PageShellKit.StyledButton.makeButton(act, theme, NativeTheme.t("上一级目录"), "ghost", true, () -> open(parent));
            LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(WC, WC);
            ulp.setMarginEnd(theme.dp(8));
            navRow.addView(upBtn, ulp);

            location = makeText(theme, 12f, false, theme.fgSub);
            location.setTypeface(theme.monoTypeface);
            location.setSingleLine(true);
            location.setEllipsize(TextUtils.TruncateAt.START);
            location.setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6));
            GradientDrawable locBg = new GradientDrawable();
            locBg.setColor(theme.tokens.bg2);
            locBg.setCornerRadius(theme.dpF(8f));
            locBg.setStroke(theme.borderPx(1f), theme.tokens.border);
            location.setBackground(locBg);
            navRow.addView(location, new LinearLayout.LayoutParams(0, WC, 1f));
            contents.addView(navRow, new LinearLayout.LayoutParams(MP, WC));

            progress = makeText(theme, 12.5f, false, theme.fgMuted);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(MP, WC);
            plp.topMargin = theme.dp(8);
            plp.bottomMargin = theme.dp(8);
            contents.addView(progress, plp);

            scroll = new ScrollView(act);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            rowsBox = new LinearLayout(act);
            rowsBox.setOrientation(LinearLayout.VERTICAL);
            scroll.addView(rowsBox, new ViewGroup.LayoutParams(MP, WC));
            contents.addView(scroll, new LinearLayout.LayoutParams(MP, 0, 1f));

            dialog.setBodyView(contents);
            final boolean[] settled = { false };
            dialog.addFooterButton(UiCopy.cancel(), "ghost", () -> {
                settled[0] = true;
                ThemeDialogControls.safeDismiss(dialog.dialog());
            });
            dialog.addFooterButton(NativeTheme.t("添加"), "primary", () -> {
                if (settled[0]) return;
                settled[0] = true;
                ThemeDialogControls.safeDismiss(dialog.dialog());
                if (callback != null) callback.accept(List.copyOf(selected));
            });
            dialog.setOnDismiss(this::dispose);
            ThemeDialogHelper.softenDetailDialog(dialog.dialog(), theme);
            if (ThemeDialogControls.safeShow(dialog.dialog(), act)) UiToast.bindDialog(dialog.dialog());
            else dispose();
        }

        void open(String folder) {
            int ticket = ++generation;
            setUpEnabled(false);
            rowsBox.removeAllViews();
            progress.setText(UiCopy.loading());
            io.execute(() -> {
                WorkspaceFiles.Directory dir = null;
                try {
                    var response = gateway.json("GET", WorkspaceFiles.listRequest(folder), null, 8000);
                    if (response.ok()) dir = WorkspaceFiles.parseDirectory(response.object());
                } catch (IOException | IllegalArgumentException ignored) { /* Show the read error on the picker. */ }
                var result = dir;
                ui.post(() -> { if (!closed && ticket == generation) render(result); });
            });
        }

        void render(WorkspaceFiles.Directory dir) {
            rowsBox.removeAllViews();
            if (dir == null) {
                progress.setText(UiCopy.readFailed());
                parent = "";
                setUpEnabled(true);
                return;
            }
            parent = dir.parent();
            setUpEnabled(!dir.path().equals(parent));
            location.setText(dir.path());

            var values = new ArrayList<String>();
            var labels = new ArrayList<String>();
            var directories = new ArrayList<Boolean>();
            for (var item : dir.entries()) {
                String path = WorkspaceFiles.child(dir.path(), item);
                if (!item.directory() && !PdfToolRequest.file(path)) continue;
                values.add(path);
                directories.add(item.directory());
                labels.add(item.name() + (item.directory() ? "/" : ""));
            }
            progress.setText(values.isEmpty() ? NativeTheme.t("此目录没有 PDF")
                : dir.truncated() ? NativeTheme.t("仅显示部分文件") : NativeTheme.f("已选 {0} 份 PDF", selected.size()));

            for (int i = 0; i < values.size(); i++) {
                String path = values.get(i);
                String label = labels.get(i);
                boolean isDir = directories.get(i);
                rowsBox.addView(buildRow(path, label, isDir));
            }
            scroll.scrollTo(0, 0);
        }

        private View buildRow(String path, String label, boolean isDir) {
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(theme.dp(42));
            row.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
            row.setClickable(true);
            row.setFocusable(true);
            row.setStateListAnimator(null);

            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(MP, WC);
            rlp.bottomMargin = theme.dp(6);
            row.setLayoutParams(rlp);

            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setCornerRadius(theme.dpF(10f));
            row.setBackground(cardBg);

            TextView chk = null;
            GradientDrawable chkBg = null;
            if (!isDir) {
                chk = makeText(theme, 11.5f, true, theme.tokens.onAccent);
                chk.setGravity(Gravity.CENTER);
                chkBg = new GradientDrawable();
                chkBg.setCornerRadius(theme.dpF(5f));
                chk.setBackground(chkBg);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(theme.dp(18), theme.dp(18));
                clp.setMarginEnd(theme.dp(9));
                row.addView(chk, clp);
            }

            ImageView iv = new ImageView(act);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(iv, isDir ? "ic_folder" : "ic_file", isDir ? theme.accent : theme.fgSub);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(theme.dp(18), theme.dp(18));
            ilp.setMarginEnd(theme.dp(9));
            row.addView(iv, ilp);

            TextView name = makeText(theme, 13.5f, false, theme.fg);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            name.setText(label);
            row.addView(name, new LinearLayout.LayoutParams(0, WC, 1f));

            if (isDir) {
                ImageView chev = new ImageView(act);
                chev.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                ThemeIcons.applyTo(chev, "ic_chev_right", theme.tokens.fg3Decor);
                LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(theme.dp(16), theme.dp(16));
                glp.setMarginStart(theme.dp(6));
                row.addView(chev, glp);
                cardBg.setColor(theme.bg);
                cardBg.setStroke(theme.borderPx(1f), theme.tokens.border);
                row.setOnClickListener(v -> open(path));
                return row;
            }

            final TextView fChk = chk;
            final GradientDrawable fChkBg = chkBg;
            Runnable sync = () -> {
                boolean on = selected.contains(path);
                cardBg.setColor(on ? theme.tokens.accentSoft : theme.bg);
                cardBg.setStroke(theme.borderPx(1f), on ? theme.accent : theme.tokens.border);
                fChk.setText(on ? "✓" : "");
                fChkBg.setColor(on ? theme.accent : Color.TRANSPARENT);
                fChkBg.setStroke(theme.borderPx(1.5f), on ? theme.accent : theme.fgMuted);
                ThemeIcons.applyTo(iv, "ic_file", on ? theme.accent : theme.fgSub);
            };
            sync.run();
            row.setOnClickListener(v -> {
                if (!selected.remove(path) && selected.size() < 20) selected.add(path);
                sync.run();
                progress.setText(NativeTheme.f("已选 {0} 份 PDF", selected.size()));
            });
            return row;
        }

        private void setUpEnabled(boolean enabled) {
            upBtn.setEnabled(enabled);
            upBtn.setAlpha(enabled ? 1f : 0.4f);
        }

        private TextView makeText(NativeTheme t, float sp, boolean bold, int color) {
            TextView tv = new TextView(act);
            tv.setIncludeFontPadding(false);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
            tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
            tv.setTextColor(color);
            return tv;
        }

        void dispose() {
            if (closed) return;
            closed = true;
            if (active == this) active = null;
            ui.removeCallbacksAndMessages(null);
            gateway.close();
            io.shutdownNow();
        }
    }
}
