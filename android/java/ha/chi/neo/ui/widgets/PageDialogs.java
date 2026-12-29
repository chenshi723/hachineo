package ha.chi.neo.ui.widgets;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.function.Function;

/**
 * 页面与设置共享简单确认弹窗原语（复用 {@link FormControlsKit.GoldenDialog}）：
 * <ul>
 *   <li>每页独立持有 {@link Slot}，非全局单例；支持危险按钮样式与宿主视图附着态自动清理；</li>
 *   <li>确认 / 取消 / dismiss / 返回键 / 替换 / 窗口不可展示或展示抛错严格只结算一次；</li>
 *   <li>确认先结算再关闭，旧实例晚到 dismiss 绝不清空新弹窗，销毁后页面不触发任何回调；</li>
 *   <li>仅承接简单确认与单按钮提示弹窗，复杂表单/专用弹窗保持独立。</li>
 * </ul>
 */
public final class PageDialogs {
    public static final int DEFAULT_CONFIRM_WIDTH_DP = 430;
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private PageDialogs() {}

    /** 弹窗底层句柄抽象，便于将窗口生命周期与纯逻辑结算单测解耦。 */
    public interface DialogHandle {
        boolean isShowing();
        void show();
        void dismiss();
        void setOnDismiss(Runnable onDismiss);
    }

    /** 确认按钮变体映射：危险操作使用 danger，普通确认使用 primary。 */
    public static String okVariant(boolean danger) {
        return danger ? "danger" : "primary";
    }

    /** 检查 Context 关联的 Activity 是否仍处于可展示弹窗的有效生命周期内。 */
    public static boolean canShowInContext(Context c) {
        while (c instanceof ContextWrapper cw && !(c instanceof Activity)) {
            c = cw.getBaseContext();
        }
        if (c instanceof Activity act) {
            return !act.isFinishing() && !act.isDestroyed();
        }
        return c != null;
    }

    /** 安全关闭 GoldenDialog，忽略窗口已销毁或脱离视图树时的系统异常。 */
    public static void safeDismiss(FormControlsKit.GoldenDialog dlg) {
        if (dlg == null) return;
        try {
            if (dlg.isShowing()) dlg.dismiss();
        } catch (IllegalArgumentException | WindowManager.BadTokenException | IllegalStateException ignored) {
            /* 宿主窗口已销毁或脱离视图树时安全忽略关闭异常 */
        }
    }

    /** 安全展示 GoldenDialog，异常时返回 false 交由调用方回滚状态。 */
    public static boolean safeShow(FormControlsKit.GoldenDialog dlg) {
        if (dlg == null) return false;
        try {
            dlg.show();
            return dlg.isShowing();
        } catch (IllegalArgumentException | WindowManager.BadTokenException | IllegalStateException ignored) {
            /* 宿主窗口不可展示时安全降级为展示失败 */
            return false;
        }
    }

    /** 将 GoldenDialog 适配为统一 {@link DialogHandle}。 */
    public static DialogHandle wrap(FormControlsKit.GoldenDialog dlg) {
        if (dlg == null) return null;
        return new DialogHandle() {
            @Override public boolean isShowing() { return dlg.isShowing(); }
            @Override public void show() { dlg.show(); }
            @Override public void dismiss() { safeDismiss(dlg); }
            @Override public void setOnDismiss(Runnable onDismiss) { dlg.setOnDismiss(onDismiss); }
        };
    }

    private static void safeDismissHandle(DialogHandle handle) {
        if (handle == null) return;
        try {
            if (handle.isShowing()) handle.dismiss();
        } catch (RuntimeException ignored) {
            /* 窗口销毁或脱离视图树时安全忽略句柄关闭异常 */
        }
    }

    private interface SlotEntry {
        boolean isShowing();
        void dismissAsCancel();
        void abortForDestroy();
    }

    /** 单次确认弹窗的严格一次结算会话。 */
    public static final class ConfirmSession implements SlotEntry {
        private final Slot slot;
        private final Runnable onOk;
        private final Runnable onCancel;
        private DialogHandle handle;
        private boolean settled;
        private boolean confirmed;

        ConfirmSession(Slot slot, Runnable onOk, Runnable onCancel) {
            this.slot = slot;
            this.onOk = onOk;
            this.onCancel = onCancel;
        }

        void bindHandle(DialogHandle handle) {
            this.handle = handle;
        }

        public boolean isSettled() { return settled; }
        public boolean isConfirmed() { return settled && confirmed; }
        public boolean isCancelled() { return settled && !confirmed; }
        public boolean isActive() { return slot.isActiveEntry(this); }

        @Override
        public boolean isShowing() {
            return !settled && handle != null && handle.isShowing();
        }

        /** 确认：先置已结算并释放句柄，再关闭窗口并回调 onOk（最多执行一次）。 */
        public void confirm() {
            if (settled) return;
            settled = true;
            confirmed = true;
            boolean runCb = !slot.isDestroyed();
            slot.releaseIfActive(this);
            safeDismissHandle(handle);
            if (runCb && !slot.isDestroyed() && onOk != null) onOk.run();
        }

        /** 取消：先置已结算并释放句柄，再关闭窗口并回调 onCancel（最多执行一次）。 */
        public void cancel() {
            if (settled) return;
            settled = true;
            confirmed = false;
            boolean runCb = !slot.isDestroyed();
            slot.releaseIfActive(this);
            safeDismissHandle(handle);
            if (runCb && !slot.isDestroyed() && onCancel != null) onCancel.run();
        }

        /** 底层弹窗 dismiss 通知：仅释放自身句柄；若尚未结算则按取消结算一次。 */
        void onDismissed() {
            slot.releaseIfActive(this);
            if (settled) return;
            settled = true;
            confirmed = false;
            if (!slot.isDestroyed() && onCancel != null) onCancel.run();
        }

        void failShow() {
            cancel();
        }

        @Override
        public void dismissAsCancel() {
            cancel();
        }

        @Override
        public void abortForDestroy() {
            settled = true;
            confirmed = false;
            slot.releaseIfActive(this);
            safeDismissHandle(handle);
        }
    }

    private static final class TrackedEntry implements SlotEntry {
        private final Slot slot;
        private final DialogHandle handle;

        TrackedEntry(Slot slot, DialogHandle handle) {
            this.slot = slot;
            this.handle = handle;
        }

        @Override
        public boolean isShowing() {
            return handle != null && handle.isShowing();
        }

        void onDismissed() {
            slot.releaseIfActive(this);
        }

        @Override
        public void dismissAsCancel() {
            slot.releaseIfActive(this);
            safeDismissHandle(handle);
        }

        @Override
        public void abortForDestroy() {
            slot.releaseIfActive(this);
            safeDismissHandle(handle);
        }
    }

    /** 每页/每设置面板独立持有的弹窗槽位，负责替换、返回拦截、附着态清理与销毁隔离。 */
    public static final class Slot {
        private SlotEntry active;
        private boolean destroyed;
        private View attachedHost;
        private View.OnAttachStateChangeListener attachListener;

        public boolean isDestroyed() { return destroyed; }
        public boolean isShowing() { return active != null && active.isShowing(); }
        boolean isActiveEntry(SlotEntry entry) { return !destroyed && entry != null && active == entry; }

        void releaseIfActive(SlotEntry entry) {
            if (active == entry) active = null;
        }

        /** 绑定宿主视图附着态：视图脱离窗口时自动清理并按取消单次结算，防止 WindowLeaked。 */
        public void attachHost(View hostView) {
            detachHost();
            if (destroyed || hostView == null) return;
            View.OnAttachStateChangeListener listener = new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {}
                @Override public void onViewDetachedFromWindow(View v) { dismiss(); }
            };
            attachedHost = hostView;
            attachListener = listener;
            hostView.addOnAttachStateChangeListener(listener);
        }

        private void detachHost() {
            View host = attachedHost;
            View.OnAttachStateChangeListener listener = attachListener;
            attachedHost = null;
            attachListener = null;
            if (host != null && listener != null) {
                host.removeOnAttachStateChangeListener(listener);
            }
        }

        private boolean isHostAttached() {
            return attachedHost == null || attachedHost.isAttachedToWindow();
        }

        /** 响应返回键：若存在展示中的弹窗则按取消结算并关闭。 */
        public boolean onBackPressed() {
            SlotEntry cur = active;
            if (cur == null || !cur.isShowing()) return false;
            cur.dismissAsCancel();
            return true;
        }

        /** 离开页面或替换弹窗时关闭当前弹窗，并在页面未销毁时按取消单次结算。 */
        public void dismiss() {
            SlotEntry cur = active;
            if (cur == null) return;
            cur.dismissAsCancel();
        }

        /** 销毁槽位：解绑附着监听、关闭当前弹窗，并屏蔽后续一切确认/取消回调。 */
        public void destroy() {
            destroyed = true;
            detachHost();
            SlotEntry cur = active;
            active = null;
            if (cur != null) cur.abortForDestroy();
        }

        /** 打开标准简单确认弹窗（复用 GoldenDialog，支持 danger 样式与单次结算）。 */
        public ConfirmSession confirm(
            Context ctx, NativeTheme theme, String title, CharSequence bodyText,
            String okLabel, boolean danger, Runnable onOk, Runnable onCancel
        ) {
            return confirm(ctx, theme, title, bodyText, okLabel, danger, DEFAULT_CONFIRM_WIDTH_DP, onOk, onCancel);
        }

        /** 打开指定宽度的简单确认弹窗（okLabel 为空时降级为单按钮「关闭」提示）。 */
        public ConfirmSession confirm(
            Context ctx, NativeTheme theme, String title, CharSequence bodyText,
            String okLabel, boolean danger, int maxWidthDp, Runnable onOk, Runnable onCancel
        ) {
            boolean canShow = ctx != null && theme != null && canShowInContext(ctx) && isHostAttached();
            int widthDp = maxWidthDp > 0 ? maxWidthDp : DEFAULT_CONFIRM_WIDTH_DP;
            return openConfirm(canShow, session -> {
                FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(ctx, theme, title, widthDp);
                TextView tv = PageShellKit.uiTv(ctx, theme, 14f, false, theme.fgSub);
                tv.setLineSpacing(theme.dpF(3f), 1f);
                tv.setText(bodyText == null ? "" : bodyText);
                dlg.body().addView(tv, new LinearLayout.LayoutParams(MP, WC));
                if (okLabel == null || okLabel.isEmpty()) {
                    dlg.addFooterButton(UiCopy.close(), "primary", session::cancel);
                } else {
                    dlg.addFooterButton(UiCopy.cancel(), "ghost", session::cancel);
                    dlg.addFooterButton(okLabel, okVariant(danger), session::confirm);
                }
                return wrap(dlg);
            }, onOk, onCancel);
        }

        /** 打开单按钮提示弹窗（如服务端拒绝说明）。 */
        public ConfirmSession notice(Context ctx, NativeTheme theme, String title, CharSequence bodyText, int maxWidthDp) {
            return confirm(ctx, theme, title, bodyText, null, false, maxWidthDp, null, null);
        }

        /** 托管自定义 GoldenDialog（如复杂表单弹窗），与同页确认槽共享互斥与旧 dismiss 隔离。 */
        public boolean showTracked(Context ctx, FormControlsKit.GoldenDialog dlg) {
            if (destroyed) {
                safeDismiss(dlg);
                return false;
            }
            dismiss();
            if (destroyed || dlg == null || !canShowInContext(ctx) || !isHostAttached()) {
                safeDismiss(dlg);
                return false;
            }
            return openTracked(true, wrap(dlg));
        }

        /** 可单测的简单确认核心状态机入口。 */
        public ConfirmSession openConfirm(
            boolean canShow, Function<ConfirmSession, DialogHandle> handleFactory,
            Runnable onOk, Runnable onCancel
        ) {
            if (destroyed) return null;
            dismiss();
            if (destroyed) return null;
            ConfirmSession session = new ConfirmSession(this, onOk, onCancel);
            if (!canShow || handleFactory == null) {
                session.failShow();
                return session;
            }
            DialogHandle handle;
            try {
                handle = handleFactory.apply(session);
            } catch (RuntimeException ignored) {
                /* 构造弹窗失败时统一按取消单次结算 */
                handle = null;
            }
            if (destroyed) {
                session.bindHandle(handle);
                session.abortForDestroy();
                return session;
            }
            if (handle == null) {
                session.failShow();
                return session;
            }
            session.bindHandle(handle);
            active = session;
            boolean shown = false;
            try {
                handle.setOnDismiss(session::onDismissed);
                handle.show();
                shown = handle.isShowing();
            } catch (RuntimeException ignored) {
                /* 展示阶段抛错时统一按取消单次结算 */
                shown = false;
            }
            if (!shown && !session.isSettled()) {
                session.failShow();
            }
            return session;
        }

        /** 可单测的托管弹窗核心入口。 */
        public boolean openTracked(boolean canShow, DialogHandle handle) {
            if (destroyed) {
                safeDismissHandle(handle);
                return false;
            }
            dismiss();
            if (destroyed || !canShow || handle == null) {
                safeDismissHandle(handle);
                return false;
            }
            TrackedEntry entry = new TrackedEntry(this, handle);
            active = entry;
            boolean shown = false;
            try {
                handle.setOnDismiss(entry::onDismissed);
                handle.show();
                shown = handle.isShowing();
            } catch (RuntimeException ignored) {
                /* 展示失败时安全回收句柄 */
                shown = false;
            }
            if (!shown) {
                releaseIfActive(entry);
                safeDismissHandle(handle);
                return false;
            }
            return true;
        }
    }
}
