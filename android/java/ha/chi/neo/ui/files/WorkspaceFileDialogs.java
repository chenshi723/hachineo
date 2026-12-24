package ha.chi.neo.ui.files;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** 原生文件栏操作菜单、新建/重命名、删除确认与选择弹层（统一复用 GoldenDialog，适配 4 皮肤 × 2 模式）。 */
final class WorkspaceFileDialogs {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    record ActionSpec(String icon, String label, boolean danger, Runnable action) {}

    /**
     * 每 pane 独立持有的文件面板弹窗生命周期托管器（非全局单例）：
     * - 同时支持托管已展示的 Dialog（track）与待展示的 GoldenDialog（show）；
     * - 替换、退出或销毁时仅清理本 pane 弹窗，旧窗晚到 onDismiss 绝不清空新窗；
     * - 提供 guard 包装按钮回调，防止切换文档、取消或销毁后的悬挂回调执行。
     */
    static final class DialogHolder {
        interface Handle {
            boolean isShowing(); void show(); void dismiss(); void setOnDismiss(Runnable onDismiss);
        }

        private Handle active;
        private Object activeToken;
        private boolean activeIsPopover, destroyed;
        private long epoch;

        long epoch() { return epoch; }
        boolean isDestroyed() { return destroyed; }
        boolean isShowing() { return active != null && active.isShowing(); }
        boolean isPopoverShowing() { return activeIsPopover && isShowing(); }
        boolean isActiveToken(Object token) { return !destroyed && token != null && activeToken == token; }

        Runnable guard(FormControlsKit.GoldenDialog gd, Runnable action) { return guardToken(gd == null ? null : gd.dialog(), action); }

        Runnable guardToken(Object token, Runnable action) {
            final boolean[] ran = { false };
            return () -> {
                if (ran[0] || !isActiveToken(token)) return;
                ran[0] = true; dismiss();
                if (action != null) action.run();
            };
        }

        long show(FormControlsKit.GoldenDialog gd) { return show(gd, null); }
        long show(FormControlsKit.GoldenDialog gd, Runnable onDismissExtra) {
            if (gd == null) { dismiss(); return destroyed ? -1L : epoch; }
            Dialog raw = gd.dialog();
            if (raw != null && !ThemeDialogControls.isContextUsable(raw.getContext())) { dismiss(); return -1L; }
            return openHandle(new Handle() {
                @Override public boolean isShowing() { return gd.isShowing(); }
                @Override public void show() { gd.show(); }
                @Override public void dismiss() { ThemeDialogControls.safeDismiss(raw); }
                @Override public void setOnDismiss(Runnable cb) {
                    gd.setOnDismiss(() -> { if (onDismissExtra != null) onDismissExtra.run(); if (cb != null) cb.run(); });
                }
            }, raw, true, false);
        }

        long track(Dialog dlg) {
            if (dlg == null) { dismiss(); return destroyed ? -1L : epoch; }
            return openHandle(new Handle() {
                @Override public boolean isShowing() { return dlg.isShowing(); }
                @Override public void show() { dlg.show(); }
                @Override public void dismiss() { ThemeDialogControls.safeDismiss(dlg); }
                @Override public void setOnDismiss(Runnable onDismiss) { dlg.setOnDismissListener(onDismiss == null ? null : d -> onDismiss.run()); }
            }, dlg, false);
        }

        long openHandle(Handle handle, Object token, boolean callShow) { return openHandle(handle, token, callShow, false); }
        long openHandle(Handle handle, Object token, boolean callShow, boolean popover) {
            if (handle == null) { dismiss(); return destroyed ? -1L : epoch; }
            if (destroyed) {
                if (!callShow) { try { handle.dismiss(); } catch (Exception ignored) { /* 销毁后立刻关闭晚到弹窗 */ } }
                return -1L;
            }
            dismiss();
            final long myEpoch = ++epoch;
            active = handle; activeToken = token != null ? token : handle; activeIsPopover = popover;
            handle.setOnDismiss(() -> {
                if (epoch == myEpoch && active == handle) { active = null; activeToken = null; activeIsPopover = false; epoch++; }
            });
            if (callShow) {
                try { handle.show(); }
                catch (WindowManager.BadTokenException e) { clearIfMatch(myEpoch, handle); return -1L; }
                catch (RuntimeException e) { clearIfMatch(myEpoch, handle); throw e; }
            }
            return myEpoch;
        }

        private void clearIfMatch(long myEpoch, Handle handle) {
            if (epoch == myEpoch && active == handle) { active = null; activeToken = null; activeIsPopover = false; }
            epoch++;
        }

        boolean dismissIfShowing() { if (!isShowing()) return false; dismiss(); return true; }
        boolean dismissPopoverIfShowing() { if (!isPopoverShowing()) return false; dismiss(); return true; }
        void dismiss() {
            epoch++; Handle cur = active; active = null; activeToken = null; activeIsPopover = false;
            if (cur != null) { try { cur.dismiss(); } catch (Exception ignored) { /* 窗口已摘除时忽略关闭异常 */ } }
        }
        void destroy() { destroyed = true; dismiss(); }
    }

    private WorkspaceFileDialogs() {}

    static boolean isValidFileName(String raw) { return validateFileNameError(raw).isEmpty(); }

    static String validateFileNameError(String raw) {
        if (raw == null) return NativeTheme.t("名称无效");
        String val = raw.trim();
        if (val.isEmpty() || ".".equals(val) || "..".equals(val) || val.indexOf('\0') >= 0) return NativeTheme.t("名称无效");
        if (val.indexOf('/') >= 0) return NativeTheme.t("名称里不能有 /");
        if (val.getBytes(StandardCharsets.UTF_8).length > 255) return NativeTheme.t("文件名太长（最多 255 字节，中文一个字算 3 个）");
        return "";
    }

    /** 重命名初始选区终点：目录与隐藏文件全选，普通文件仅选主干保留后缀（支持 .tar.gz 等双后缀）。 */
    static int computeRenameSelectionEnd(String name, boolean isDir) {
        if (name == null || name.isEmpty()) return 0;
        if (isDir) return name.length();
        String lower = name.toLowerCase(Locale.ROOT);
        for (String ext : new String[] { ".tar.gz", ".tar.bz2", ".tar.xz" }) {
            if (lower.endsWith(ext) && name.length() > ext.length()) return name.length() - ext.length();
        }
        int dot = name.lastIndexOf('.');
        return (dot > 0 && dot < name.length() - 1) ? dot : name.length();
    }

    /** 折叠应用私有主目录与共享目录前缀，避免弹窗副标题被冗长路径占满（自动适配 HachiNeo / Codnexture 双应用）。 */
    static String compactDisplayPath(String path) { return compactDisplayPath(path, NativeHostBridge.isCodex()); }

    static String compactDisplayPath(String path, boolean codex) {
        if (path == null || path.isEmpty()) return "";
        String clean = path;
        while (clean.length() > 1 && clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        String pkg = codex ? "ha.chi.codnexture" : "ha.chi.neo";
        String shared = codex ? "codnexture" : "hachineo";
        String homePrefix = matchPrivateHomePrefix(clean, pkg);
        if (homePrefix != null) return clean.length() == homePrefix.length() ? "~" : "~" + clean.substring(homePrefix.length());
        for (String sh : new String[] { "/storage/emulated/0/" + shared, "/sdcard/" + shared }) {
            if (clean.equals(sh)) return "~/" + shared;
            if (clean.startsWith(sh + "/")) return "~/" + shared + clean.substring(sh.length());
        }
        if (clean.equals("/storage/emulated/0")) return "/sdcard";
        if (clean.startsWith("/storage/emulated/0/")) return "/sdcard" + clean.substring("/storage/emulated/0".length());
        return clean;
    }

    private static String matchPrivateHomePrefix(String clean, String pkg) {
        String dataHome = "/data/data/" + pkg + "/files/home";
        if (clean.equals(dataHome) || clean.startsWith(dataHome + "/")) return dataHome;
        String userPrefix = "/data/user/";
        if (!clean.startsWith(userPrefix)) return null;
        int start = userPrefix.length(), slash = clean.indexOf('/', start);
        if (slash <= start) return null;
        for (int i = start; i < slash; i++) if (clean.charAt(i) < '0' || clean.charAt(i) > '9') return null;
        String userHome = clean.substring(0, slash) + "/" + pkg + "/files/home";
        return (clean.equals(userHome) || clean.startsWith(userHome + "/")) ? userHome : null;
    }

    static FormControlsKit.GoldenDialog buildActionMenu(Context ctx, NativeTheme theme, String title, String subtitle, List<ActionSpec> items, DialogHolder holder) {
        return buildActionMenu(ctx, theme, title, subtitle, null, items, holder);
    }

    static FormControlsKit.GoldenDialog buildActionMenu(
        Context ctx, NativeTheme theme, String title, String subtitle, String headerIcon,
        List<ActionSpec> items, DialogHolder holder
    ) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(ctx, t, title, 380);
        if (headerIcon != null && !headerIcon.isEmpty()) gd.header().addView(ThemeDialogControls.makeIconBadge(ctx, t, headerIcon, t.accent), 0);
        addCompactSubtitle(ctx, t, gd.body(), subtitle, 8);
        if (items != null) {
            boolean seenNormal = false, dividedDanger = false;
            final boolean[] settled = { false };
            for (ActionSpec spec : items) {
                if (spec == null) continue;
                if (spec.danger() && seenNormal && !dividedDanger) {
                    dividedDanger = true;
                    View div = new View(ctx); div.setBackgroundColor(t.divider);
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MP, t.borderPx(1f));
                    dlp.setMargins(t.dp(4), t.dp(6), t.dp(4), t.dp(6));
                    gd.body().addView(div, dlp);
                }
                if (!spec.danger()) seenNormal = true;
                LinearLayout row = makeInteractiveRow(ctx, t, spec.danger(), false);
                ImageView iv = new ImageView(ctx); iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                ThemeIcons.applyTo(iv, spec.icon(), spec.danger() ? t.errColor : t.fgSub);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(t.dp(18), t.dp(18)); ilp.setMarginEnd(t.dp(12));
                row.addView(iv, ilp);
                TextView lbl = ThemeDialogControls.makeText(ctx, t, 14.5f, false, spec.danger() ? t.errColor : t.fg);
                lbl.setSingleLine(true); lbl.setEllipsize(TextUtils.TruncateAt.END); lbl.setText(spec.label());
                row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));
                Runnable run = wrapAction(gd, holder, settled, spec.action());
                row.setOnClickListener(v -> run.run());
                gd.body().addView(row, new LinearLayout.LayoutParams(MP, WC));
            }
        }
        return gd;
    }

    static FormControlsKit.GoldenDialog buildNamePrompt(
        Context ctx, NativeTheme theme, String title, String initial, Consumer<String> onConfirm, DialogHolder holder
    ) { return buildNamePrompt(ctx, theme, title, initial, null, null, false, onConfirm, holder); }

    static FormControlsKit.GoldenDialog buildNamePrompt(
        Context ctx, NativeTheme theme, String title, String initial, String contextPath,
        String headerIcon, boolean isDir, Consumer<String> onConfirm, DialogHolder holder
    ) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(ctx, t, NativeTheme.t(title), 420);
        if (headerIcon != null && !headerIcon.isEmpty()) gd.header().addView(ThemeDialogControls.makeIconBadge(ctx, t, headerIcon, t.accent), 0);
        addCompactSubtitle(ctx, t, gd.body(), compactDisplayPath(contextPath), 10);
        ThemeDialogControls.InputField field = ThemeDialogControls.makeInputField(
            ctx, t, NativeTheme.t("名称"), initial, computeRenameSelectionEnd(initial, isDir));
        gd.body().addView(field.container, new LinearLayout.LayoutParams(MP, WC));
        ThemeDialogControls.attachAutoKeyboard(gd.dialog(), field.input);
        final String[] accepted = { "" };
        final boolean[] settled = { false };
        Runnable guardedCommit = wrapAction(gd, holder, settled, () -> { if (onConfirm != null) onConfirm.accept(accepted[0]); });
        Runnable submit = () -> {
            String raw = field.input.getText() == null ? "" : field.input.getText().toString();
            String err = validateFileNameError(raw);
            if (!err.isEmpty()) { field.setError(err); field.input.requestFocus(); return; }
            accepted[0] = raw.trim(); guardedCommit.run();
        };
        field.input.setOnEditorActionListener((v, actionId, ev) -> {
            if (actionId != EditorInfo.IME_ACTION_DONE && actionId != EditorInfo.IME_ACTION_GO) return false;
            submit.run(); return true;
        });
        gd.addFooterButton(NativeTheme.t("取消"), t.tokens.rules.isSoftTonal() ? "subtle" : "ghost", cancelAction(gd, holder, settled));
        TextView okBtn = gd.addFooterButton(NativeTheme.t("确定"), "primary", submit);
        Runnable syncBtn = () -> {
            String raw = field.input.getText() == null ? "" : field.input.getText().toString();
            boolean blank = raw.trim().isEmpty();
            String err = blank ? "" : validateFileNameError(raw);
            field.setError(err);
            boolean ready = !blank && err.isEmpty();
            okBtn.setEnabled(ready); okBtn.setAlpha(ready ? 1f : 0.42f);
        };
        syncBtn.run();
        field.input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { syncBtn.run(); }
        });
        return gd;
    }

    static FormControlsKit.GoldenDialog buildDeleteConfirm(
        Context ctx, NativeTheme theme, String path, boolean dir, Runnable onConfirm, DialogHolder holder
    ) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        String name = WorkspaceFiles.name(path);
        String tpl = NativeTheme.t(dir ? "将永久删除文件夹「{0}」及其全部内容，无法恢复。" : "将永久删除文件「{0}」，无法恢复。");
        return buildDangerConfirm(ctx, t, NativeTheme.t("确认删除"),
            highlightSegment(tpl, tpl.replace("{0}", name), name, t.fg), NativeTheme.t("删除"), onConfirm, holder);
    }

    static FormControlsKit.GoldenDialog buildBatchDeleteConfirm(
        Context ctx, NativeTheme theme, int count, Runnable onConfirm, DialogHolder holder
    ) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        String tpl = NativeTheme.t("将永久删除选中的 {0} 项，无法恢复。"), num = String.valueOf(count);
        return buildDangerConfirm(ctx, t, NativeTheme.t("确认删除"),
            highlightSegment(tpl, tpl.replace("{0}", num), num, t.fg), NativeTheme.f("删除（{0}）", count), onConfirm, holder);
    }

    static FormControlsKit.GoldenDialog buildSingleChoiceDialog(
        Context ctx, NativeTheme theme, String title, String[] labels, int checkedIndex, IntConsumer onPick
    ) { return buildSingleChoiceDialog(ctx, theme, title, labels, checkedIndex, onPick, null); }

    static FormControlsKit.GoldenDialog buildSingleChoiceDialog(
        Context ctx, NativeTheme theme, String title, String[] labels, int checkedIndex, IntConsumer onPick, DialogHolder holder
    ) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(ctx, t, title, 380);
        int n = labels == null ? 0 : labels.length;
        final boolean[] settled = { false };
        for (int i = 0; i < n; i++) {
            final int idx = i; boolean active = i == checkedIndex;
            LinearLayout row = makeInteractiveRow(ctx, t, false, active);
            TextView lbl = ThemeDialogControls.makeText(ctx, t, 14.5f, active, active ? t.accent : t.fg);
            lbl.setSingleLine(true); lbl.setEllipsize(TextUtils.TruncateAt.END);
            lbl.setText(labels[i] == null ? "" : labels[i]);
            row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));
            if (active) {
                ImageView ck = new ImageView(ctx); ck.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                ThemeIcons.applyTo(ck, "ic_check", t.accent);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(t.dp(16), t.dp(16)); clp.setMarginStart(t.dp(8));
                row.addView(ck, clp);
            }
            Runnable pick = wrapAction(gd, holder, settled, () -> { if (onPick != null) onPick.accept(idx); });
            row.setOnClickListener(v -> pick.run());
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(MP, WC);
            if (i > 0) rlp.topMargin = t.dp(2);
            gd.body().addView(row, rlp);
        }
        return gd;
    }

    static FormControlsKit.GoldenDialog buildMultiChoiceDialog(
        Context ctx, NativeTheme theme, String title, String[] names, boolean[] picked, Runnable onConfirm
    ) { return buildMultiChoiceDialog(ctx, theme, title, names, picked, onConfirm, null); }

    static FormControlsKit.GoldenDialog buildMultiChoiceDialog(
        Context ctx, NativeTheme theme, String title, String[] names, boolean[] picked, Runnable onConfirm, DialogHolder holder
    ) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(ctx, t, title, 460);
        PageShellKit.CardList card = new PageShellKit.CardList(ctx, t); card.setContentPaddingDp(6, 4);
        int n = names == null || picked == null ? 0 : Math.min(names.length, picked.length);
        for (int i = 0; i < n; i++) {
            final int idx = i;
            LinearLayout row = makeInteractiveRow(ctx, t, false, false);
            TextView chk = ThemeDialogControls.makeText(ctx, t, 11.5f, true, t.tokens.onAccent); chk.setGravity(Gravity.CENTER);
            GradientDrawable chkBg = new GradientDrawable(); chkBg.setCornerRadius(t.dpF(5f)); chk.setBackground(chkBg);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(t.dp(18), t.dp(18)); clp.setMarginEnd(t.dp(10));
            row.addView(chk, clp);
            TextView lbl = ThemeDialogControls.makeText(ctx, t, 14f, false, t.fg);
            lbl.setSingleLine(true); lbl.setEllipsize(TextUtils.TruncateAt.END); lbl.setText(names[i] == null ? "" : names[i]);
            row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));
            Runnable sync = () -> {
                boolean on = picked[idx];
                chk.setText(on ? "✓" : ""); chkBg.setColor(on ? t.accent : Color.TRANSPARENT);
                chkBg.setStroke(t.borderPx(1.5f), on ? t.accent : t.fgMuted);
            };
            sync.run();
            row.setOnClickListener(v -> { picked[idx] = !picked[idx]; sync.run(); });
            card.addRow(row);
        }
        gd.body().addView(card, new LinearLayout.LayoutParams(MP, WC));
        final boolean[] settled = { false };
        gd.addFooterButton(NativeTheme.t("取消"), t.tokens.rules.isSoftTonal() ? "subtle" : "ghost", cancelAction(gd, holder, settled));
        gd.addFooterButton(NativeTheme.t("确定"), "primary", wrapAction(gd, holder, settled, onConfirm));
        return gd;
    }

    private static FormControlsKit.GoldenDialog buildDangerConfirm(
        Context ctx, NativeTheme t, String title, CharSequence message,
        String okLabel, Runnable onConfirm, DialogHolder holder
    ) {
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(ctx, t, title, 420);
        gd.header().addView(ThemeDialogControls.makeIconBadge(ctx, t, "ic_trash", t.errColor), 0);
        TextView msg = ThemeDialogControls.makeText(ctx, t, 14f, false, t.fgSub);
        msg.setLineSpacing(t.dpF(4f), 1f); msg.setText(message);
        gd.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        final boolean[] settled = { false };
        gd.addFooterButton(NativeTheme.t("取消"), t.tokens.rules.isSoftTonal() ? "subtle" : "ghost", cancelAction(gd, holder, settled));
        gd.addFooterButton(okLabel, "danger", wrapAction(gd, holder, settled, onConfirm));
        return gd;
    }

    private static void addCompactSubtitle(Context ctx, NativeTheme t, LinearLayout body, String text, int marginBotDp) {
        if (text == null || text.isEmpty()) return;
        TextView sub = ThemeDialogControls.makeText(ctx, t, 12f, false, t.fgMuted); sub.setTypeface(t.monoTypeface);
        sub.setSingleLine(true); sub.setEllipsize(TextUtils.TruncateAt.START); sub.setText(text);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MP, WC); slp.bottomMargin = t.dp(marginBotDp);
        body.addView(sub, slp);
    }

    /** 纯 JVM 可测：按本地化模板的 {0} 槽位精确定位高亮起点（回退引号包裹匹配），避免短文件名如 "a" 误高亮正文首字母。 */
    static int findHighlightStart(String template, String text, String needle) {
        if (text == null || needle == null || needle.isEmpty()) return -1;
        if (template != null) {
            int slot = template.indexOf("{0}");
            if (slot >= 0 && text.startsWith(needle, slot)) return slot;
        }
        for (String[] pair : new String[][] { { "「", "」" }, { "\"", "\"" }, { "« ", " »" }, { "«", "»" } }) {
            int q = text.indexOf(pair[0] + needle + pair[1]);
            if (q >= 0) return q + pair[0].length();
        }
        return text.indexOf(needle);
    }

    private static CharSequence highlightSegment(String template, String text, String needle, int fgColor) {
        int idx = findHighlightStart(template, text, needle);
        if (idx < 0) return text == null ? "" : text;
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        int end = idx + needle.length();
        sb.setSpan(new StyleSpan(Typeface.BOLD), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new ForegroundColorSpan(fgColor), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    private static Runnable cancelAction(FormControlsKit.GoldenDialog gd, DialogHolder holder, boolean[] settled) {
        return () -> { settled[0] = true; if (holder != null) holder.dismiss(); else ThemeDialogControls.safeDismiss(gd.dialog()); };
    }

    private static Runnable wrapAction(
        FormControlsKit.GoldenDialog gd, DialogHolder holder, boolean[] settled, Runnable action
    ) {
        if (holder != null) return holder.guard(gd, action);
        return () -> {
            if (settled[0]) return;
            settled[0] = true; ThemeDialogControls.safeDismiss(gd.dialog());
            if (action != null) action.run();
        };
    }

    private static LinearLayout makeInteractiveRow(Context ctx, NativeTheme t, boolean danger, boolean active) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(t.dp(44)); row.setPadding(t.dp(10), t.dp(9), t.dp(10), t.dp(9));
        row.setClickable(true); row.setFocusable(true); row.setStateListAnimator(null);
        int idleCol = active ? ThemeTokens.withAlpha(t.accent, t.dark ? 0x24 : 0x14) : Color.TRANSPARENT;
        int pressCol = danger
            ? ThemeTokens.withAlpha(t.errColor, t.dark ? 0x28 : 0x16)
            : ThemeTokens.withAlpha(active ? t.accent : t.fg, t.dark ? 0x26 : 0x12);
        row.setBackground(ThemeDialogControls.makePressableBg(idleCol, pressCol, 0, 0, t.dpF(10f)));
        return row;
    }
}
