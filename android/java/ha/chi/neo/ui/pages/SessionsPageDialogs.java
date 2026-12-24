package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SessionsPageLogic;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 会话管理页的弹窗：确认、本地记录大小说明、重命名、移到项目。 */
final class SessionsPageDialogs {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private SessionsPageDialogs() {}

    static FormControlsKit.GoldenDialog buildConfirmDialog(Context c, NativeTheme t, String title, String msg, String confirm, String variant, Runnable onOk) {
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(c, t, title, 420);
        TextView body = SessionsListAdapter.tv(c, t, 13.5f, false, t.fgSub); body.setText(msg); body.setLineSpacing(t.dpF(2f), 1f);
        dlg.body().addView(body, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        dlg.addFooterButton(confirm, variant, () -> { dlg.dismiss(); onOk.run(); });
        return dlg;
    }

    static FormControlsKit.GoldenDialog buildSizeDialog(Context c, NativeTheme t) {
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(c, t, NativeTheme.t("本地记录大小"), 420);
        TextView body = SessionsListAdapter.tv(c, t, 13.5f, false, t.fgSub); body.setLineSpacing(t.dpF(2f), 1f);
        body.setText(NativeTheme.t("这条会话存在设备上的记录文件有多大，含聊天内容和工具调用。不是模型当前的上下文长度，也不是 token 用量或费用；压缩上下文后原始记录仍会保留，所以它会一直变大。"));
        dlg.body().addView(body, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(NativeTheme.t("关闭"), "primary", dlg::dismiss);
        return dlg;
    }

    static FormControlsKit.GoldenDialog buildRenameDialog(Context c, NativeTheme t, SessionSummary s, Consumer<String> onSave) {
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(c, t, NativeTheme.t("新的会话名称"), 420);
        EditText et = new EditText(c); et.setIncludeFontPadding(false); et.setSingleLine(true); et.setText(s.title()); et.setSelection(s.title().length());
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(14.5f)); et.setTypeface(t.uiTypeface); et.setTextColor(t.fg);
        et.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
        GradientDrawable bg = new GradientDrawable(); bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(10f));
        bg.setStroke(t.borderPx(1f), t.border);
        et.setBackground(bg); FormControlsKit.applyAccentCursor(et, t);
        dlg.body().addView(et, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        dlg.addFooterButton(NativeTheme.t("保存"), "primary", () -> {
            String next = et.getText() == null ? "" : et.getText().toString().trim();
            if (!next.isEmpty()) { dlg.dismiss(); onSave.accept(next); }
        });
        return dlg;
    }

    static FormControlsKit.GoldenDialog buildMoveProjectDialog(Context c, NativeTheme t, SessionSummary s, List<SessionsPageLogic.ProjectRef> projects, BiConsumer<String, String> onPick) {
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(c, t, NativeTheme.t("移到项目（会话记录跟着挪到项目目录）"), 440);
        SessionsPageLogic.ProjectRef cur = SessionsPageLogic.findProjectForCwd(projects, s.cwd());
        PageShellKit.CardList list = new PageShellKit.CardList(c, t);
        list.addRow(pickRow(c, t, (cur == null ? "✓ " : "") + NativeTheme.t("不放进项目"), () -> { dlg.dismiss(); onPick.accept(null, null); }));
        for (SessionsPageLogic.ProjectRef p : projects) {
            list.addRow(pickRow(c, t, ((cur != null && cur.id().equals(p.id())) ? "✓ " : "") + p.name(), () -> { dlg.dismiss(); onPick.accept(p.id(), p.name()); }));
        }
        dlg.body().addView(list, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        return dlg;
    }

    private static View pickRow(Context c, NativeTheme t, String label, Runnable onClick) {
        TextView v = SessionsListAdapter.tv(c, t, 14f, false, t.fg); v.setText(label); v.setPadding(0, t.dp(11), 0, t.dp(11));
        v.setClickable(true); v.setFocusable(true); v.setStateListAnimator(null); v.setOnClickListener(x -> onClick.run()); return v;
    }
}
