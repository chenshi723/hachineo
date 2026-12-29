package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.SessionForkClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/**
 * 封装消息删除/撤回确认弹窗与底部撤销横幅 UI（抽离自 NativeWorkspaceSessionOps）。
 */
final class NativeWorkspaceSessionUi {
    private static final Map<NativeChatView, WeakReference<UndoBannerHandle>> ACTIVE_BANNERS = new WeakHashMap<>();

    private static final class UndoBannerHandle {
        final Handler ui;
        final NativeChatView chatView;
        View banner;
        Runnable dismissTask;

        UndoBannerHandle(Handler ui, NativeChatView chatView) {
            this.ui = ui;
            this.chatView = chatView;
        }

        void dismiss() {
            WeakReference<UndoBannerHandle> cur = ACTIVE_BANNERS.get(chatView);
            if (cur != null && cur.get() == this) ACTIVE_BANNERS.remove(chatView);
            if (dismissTask != null) {
                ui.removeCallbacks(dismissTask);
                dismissTask = null;
            }
            if (banner != null) {
                if (banner.getParent() instanceof ViewGroup parent) parent.removeView(banner);
                banner = null;
            }
        }
    }

    private NativeWorkspaceSessionUi() {}

    static void showDeleteConfirmDialog(Activity act, NativeTheme theme, boolean isUser, String which,
                                        Runnable onRewind, Runnable onDelete) {
        SkinRules rules = theme.tokens.rules;
        Dialog dlg = ThemeDialogHelper.createDialog(act, ThemeDialogHelper.resolveNoAnimDialogTheme(act, theme.dark));
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setCancelable(true);
        dlg.setCanceledOnTouchOutside(true);

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(theme.dp(20), theme.dp(18), theme.dp(20), theme.dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.bg);
        bg.setCornerRadius(theme.dpF(SkinPageMetrics.dialogCornerDp(rules)));
        int sw = theme.borderPx(SkinPageMetrics.dialogStrokeDp(rules));
        bg.setStroke(sw, sw > 0 ? theme.border : 0);
        card.setBackground(bg);
        card.setClipToOutline(true);
        ThemeDialogHelper.applyLowElevation(card, theme.dpF(10f), SkinVisuals.cardShadowColor(rules, theme.dark));

        int mp = ViewGroup.LayoutParams.MATCH_PARENT, wc = ViewGroup.LayoutParams.WRAP_CONTENT;
        TextView titleTv = new TextView(act);
        titleTv.setIncludeFontPadding(false);
        titleTv.setText(NativeTheme.t(isUser ? "删除或撤回" : "删除"));
        titleTv.setTextColor(theme.fg);
        titleTv.setTypeface(theme.uiBoldTypeface);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(16.5f));
        card.addView(titleTv, new LinearLayout.LayoutParams(mp, wc));

        TextView msgTv = new TextView(act);
        msgTv.setIncludeFontPadding(false);
        msgTv.setText(isUser
            ? NativeTheme.t("仅删这条提问会保留回复；撤回整轮会删掉本轮及之后的对话并把原话放回输入框（绝不动磁盘文件）。")
            : deleteConfirmMessage(which));
        msgTv.setTextColor(theme.fgSub);
        msgTv.setTypeface(theme.uiTypeface);
        msgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
        msgTv.setLineSpacing(theme.dpF(3f), 1.22f);
        card.addView(msgTv, topMarginLp(mp, wc, theme.dp(8)));

        if (useStackedDeleteActions(isUser)) {
            LinearLayout stack = new LinearLayout(act);
            stack.setOrientation(LinearLayout.VERTICAL);
            stack.addView(makeDeleteActionBtn(act, theme, NativeTheme.t("撤回整轮（回输入框）"), "ghost", () -> { dlg.dismiss(); onRewind.run(); }),
                new LinearLayout.LayoutParams(mp, wc));
            stack.addView(makeDeleteActionBtn(act, theme, NativeTheme.t("仅删这条"), "danger", () -> { dlg.dismiss(); onDelete.run(); }),
                topMarginLp(mp, wc, theme.dp(8)));
            stack.addView(makeDeleteActionBtn(act, theme, UiCopy.cancel(), "subtle", dlg::dismiss),
                topMarginLp(mp, wc, theme.dp(8)));
            card.addView(stack, topMarginLp(mp, wc, theme.dp(16)));
        } else {
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.addView(makeDeleteActionBtn(act, theme, UiCopy.cancel(), "subtle", dlg::dismiss),
                new LinearLayout.LayoutParams(0, wc, 1f));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, wc, 1f);
            dlp.setMarginStart(theme.dp(10));
            row.addView(makeDeleteActionBtn(act, theme, UiCopy.delete(), "danger", () -> { dlg.dismiss(); onDelete.run(); }), dlp);
            card.addView(row, topMarginLp(mp, wc, theme.dp(18)));
        }

        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        FrameLayout outer = new FrameLayout(act);
        outer.setClipChildren(false);
        outer.setClipToPadding(false);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(computeDeleteDialogWidthPx(dm.widthPixels, theme.density), wc, Gravity.CENTER);
        int m = theme.dp(16);
        clp.setMargins(m, m, m, m);
        outer.addView(card, clp);
        dlg.setContentView(outer);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(wc, wc);
            w.setGravity(Gravity.CENTER);
            MessageQuoteDialog.softenDialogBackdrop(w, theme);
        }
        ThemeDialogHelper.showZeroAnim(dlg);
        UiToast.bindDialog(dlg);
    }

    private static LinearLayout.LayoutParams topMarginLp(int w, int h, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = top;
        return p;
    }

    private static TextView makeDeleteActionBtn(Activity act, NativeTheme theme, String label, String variant, Runnable onClick) {
        TextView btn = PageShellKit.StyledButton.makeButton(act, theme, label, variant, false, onClick);
        btn.setSingleLine(false);
        btn.setMaxLines(2);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setMinHeight(theme.dp(40));
        return btn;
    }

    static int computeDeleteDialogWidthPx(int screenWidthPx, float density) {
        float d = density > 0f ? density : 1f;
        int sw = Math.max(1, screenWidthPx);
        return Math.max(1, Math.min(sw - Math.round(32f * d), Math.round(400f * d)));
    }

    static boolean useStackedDeleteActions(boolean isUser) { return isUser; }

    static String deleteConfirmMessage(String which) {
        return "user".equals(which)
            ? NativeTheme.t("删掉这条提问？（它的回复保留）")
            : NativeTheme.t("删掉这条回复？（连同工具调用和结果一起删）");
    }

    static void dismissUndoBannerFor(NativeChatView view) {
        if (view == null) return;
        WeakReference<UndoBannerHandle> ref = ACTIVE_BANNERS.remove(view);
        UndoBannerHandle h = ref == null ? null : ref.get();
        if (h != null) h.dismiss();
    }

    static void checkHistoryTxAsync(Activity act, Handler ui, ExecutorService io, NativeChatView chatView,
                                    String sessionId, Consumer<String> onToast) {
        if (act == null || ui == null || io == null || chatView == null || io.isShutdown()) return;
        if (sessionId == null || sessionId.isEmpty() || act.isFinishing() || act.isDestroyed()) return;
        io.execute(() -> {
            SessionForkClient.HistoryTxResult r = SessionForkClient.fetchHistoryTx(act, sessionId);
            ui.post(() -> {
                if (act.isFinishing() || act.isDestroyed()) return;
                if (!sessionId.equals(chatView.controller().store().getState().sessionId())) return;
                if (r.ok() && (r.locked() || r.corrupt() || !r.txStatus().isEmpty())) {
                    String label = r.corrupt()
                        ? NativeTheme.t("历史事务日志受损，会话已锁定，请点击对账")
                        : NativeTheme.t("撤回结果待对账，会话已锁定");
                    showReconcileBanner(act, ui, io, chatView, sessionId, label, onToast);
                }
            });
        });
    }

    static void showReconcileBanner(Activity act, Handler ui, ExecutorService io, NativeChatView chatView,
                                    String sessionId, String bannerLabel, Consumer<String> onToast) {
        showActionBanner(act, ui, chatView, bannerLabel, NativeTheme.t("立即对账"), 0L, (handle, btn) -> {
            if (io.isShutdown()) { btn.setEnabled(true); return; }
            io.execute(() -> {
                SessionForkClient.ReconcileResult rr = SessionForkClient.reconcileHistoryTx(act, sessionId);
                ui.post(() -> {
                    if (act.isFinishing() || act.isDestroyed()) return;
                    if (rr.ok() && !rr.locked()) {
                        handle.dismiss();
                        if (sessionId.equals(chatView.controller().store().getState().sessionId())) {
                            chatView.controller().reloadCurrent();
                        }
                        onToast.accept(NativeTheme.t("对账完成，会话已解锁"));
                    } else {
                        btn.setEnabled(true);
                        onToast.accept(NativeTheme.f("仍在对账中：{0}", rr.message()));
                    }
                });
            });
        });
    }

    static void showUndoBanner(Activity act, Handler ui, ExecutorService io, NativeChatView chatView,
                               String sessionId, String undoToken, String bannerLabel, long durationMs,
                               Consumer<String> onToast) {
        showActionBanner(act, ui, chatView, bannerLabel, NativeTheme.t("撤销"), durationMs, (handle, btn) -> {
            handle.dismiss();
            if (io.isShutdown()) return;
            io.execute(() -> {
                NativeActionClient.SimpleResult ur = NativeActionClient.undoDelete(act, sessionId, undoToken);
                ui.post(() -> {
                    if (act.isFinishing() || act.isDestroyed()) return;
                    if (ur.ok()) {
                        if (sessionId.equals(chatView.controller().store().getState().sessionId())) {
                            chatView.controller().reloadCurrent();
                        }
                        onToast.accept(NativeTheme.t("已恢复"));
                    } else {
                        onToast.accept(NativeTheme.f("撤销失败：{0}", ur.message()));
                    }
                });
            });
        });
    }

    private static void showActionBanner(Activity act, Handler ui, NativeChatView chatView,
                                         String bannerLabel, String actionText, long durationMs,
                                         java.util.function.BiConsumer<UndoBannerHandle, View> onAction) {
        if (act.isFinishing() || act.isDestroyed()) return;
        dismissUndoBannerFor(chatView);
        NativeTheme theme = chatView.currentTheme();
        SkinRules rules = theme.tokens.rules;
        LinearLayout banner = new LinearLayout(act);
        banner.setOrientation(LinearLayout.HORIZONTAL);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setPadding(theme.dp(14), theme.dp(10), theme.dp(14), theme.dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.tokens.bg2);
        bg.setCornerRadius(theme.dpF(SkinPageMetrics.cardCornerDp(rules)));
        int sw = theme.borderPx(SkinPageMetrics.cardStrokeDp(rules));
        bg.setStroke(sw, sw > 0 ? SkinPageMetrics.cardStrokeColor(theme.tokens) : 0);
        banner.setBackground(bg);
        banner.setElevation(0f);

        TextView label = new TextView(act);
        label.setIncludeFontPadding(false);
        label.setText(bannerLabel);
        label.setTextColor(theme.fg);
        label.setTypeface(theme.uiTypeface);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13f));
        banner.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        UndoBannerHandle handle = new UndoBannerHandle(ui, chatView);
        TextView actionBtn = new TextView(act);
        actionBtn.setIncludeFontPadding(false);
        actionBtn.setText(actionText);
        actionBtn.setTextColor(rules.isCrispMono() ? theme.tokens.zyBlue : theme.accent);
        actionBtn.setTypeface(theme.uiBoldTypeface);
        actionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13f));
        actionBtn.setPaddingRelative(theme.dp(14), theme.dp(4), theme.dp(4), theme.dp(4));
        actionBtn.setOnClickListener(v -> {
            actionBtn.setEnabled(false);
            onAction.accept(handle, actionBtn);
        });
        banner.addView(actionBtn);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        int margin = theme.dp(14);
        lp.setMargins(margin, 0, margin, margin);
        chatView.addView(banner, lp);
        handle.banner = banner;
        ACTIVE_BANNERS.put(chatView, new WeakReference<>(handle));
        if (durationMs > 0L) {
            handle.dismissTask = handle::dismiss;
            ui.postDelayed(handle.dismissTask, Math.max(3000L, durationMs));
        }
    }
}
