package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import ha.chi.neo.ui.theme.UiToast;

import ha.chi.neo.ui.chat.core.ChatAdapter;
import ha.chi.neo.ui.chat.core.ChatLightboxDialog;
import ha.chi.neo.ui.chat.core.ChatLiveFooterHelper;
import ha.chi.neo.ui.chat.core.ChatPaginationController;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.theme.NativeTheme;

/**
 * v0.2.13 聊天尾项活跃态与 run_start 即时贴底同步协调器（抽离自 NativeChatView，保持 ≤ 450 行）。
 */
final class ChatLivenessSync {
    private static final long WAIT_TICK_MS = 1000L;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final NativeChatController controller;
    private final NativeChatChrome chrome;
    private final ChatAdapter adapter;
    private final ChatPaginationController pagination;

    private boolean lastFooterVisible;
    private boolean lastLive;
    private boolean destroyed;

    private final Runnable waitTick;

    ChatLivenessSync(
        NativeChatController controller,
        NativeChatChrome chrome,
        ChatAdapter adapter,
        ChatPaginationController pagination
    ) {
        this.controller = controller;
        this.chrome = chrome;
        this.adapter = adapter;
        this.pagination = pagination;
        this.waitTick = () -> {
            if (!destroyed) sync(this.controller.store().getState(), false);
        };
    }

    /** 页脚变更滚动条件（D || T）：只依据业务态文档流式 D 与 tracker 活跃 T，绝不因视觉揭示 R 伪造 run。 */
    public static boolean isFooterLivenessActive(boolean docLiveStreaming, boolean trackerLive) {
        return docLiveStreaming || trackerLive;
    }

    /** 纯 JVM 可测：run_start（含 blocksSeq 未变）或尾项从无到有时若贴底则立即滚底露出生存指示。 */
    public static boolean shouldScrollForLivenessChange(
        boolean prevFooterVisible,
        boolean nextFooterVisible,
        boolean prevLive,
        boolean nextLive,
        boolean stickToBottom
    ) {
        return stickToBottom && ((nextFooterVisible && !prevFooterVisible) || (nextLive && !prevLive));
    }

    /** 纯 JVM 可测：活跃轮次且页脚可见（含 STREAMING 初期空标签 TAIL）时每秒续订 waitTick 以驱动 4s/30s 静默计时。 */
    static boolean shouldScheduleWaitTick(ChatLiveFooterHelper.FooterState next, boolean nextLive) {
        return nextLive && next != null && next.showFooter();
    }

    void onStateOrLivenessChanged(ChatState state) {
        sync(state, true);
    }

    void reset() {
        ui.removeCallbacks(waitTick);
        lastFooterVisible = false;
        lastLive = false;
    }

    void destroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
    }

    private void sync(ChatState s, boolean syncTopbar) {
        if (destroyed || s == null) return;
        ui.removeCallbacks(waitTick);

        boolean trackerLive = controller.liveness().isLive();
        if (syncTopbar && trackerLive && !s.liveStreaming()) {
            chrome.renderChrome(s.withDocument(s.toDocument(), true));
        }

        ChatLiveFooterHelper.FooterState next =
            controller.liveness().resolveFooterState(s, System.currentTimeMillis());
        boolean nextLive = isFooterLivenessActive(s.liveStreaming(), trackerLive);
        boolean needScroll = shouldScrollForLivenessChange(
            lastFooterVisible, next.showFooter(), lastLive, nextLive, pagination.isStickingToBottom()
        );
        lastFooterVisible = next.showFooter();
        lastLive = nextLive;

        adapter.setLiveFooter(next);
        if (needScroll) {
            pagination.scrollToBottomImmediate();
        }
        if (shouldScheduleWaitTick(next, nextLive)) {
            ui.postDelayed(waitTick, WAIT_TICK_MS);
        }
    }

    static void copyText(Context ctx, String text, String label) {
        if (ctx == null || text == null || text.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label == null ? NativeTheme.appLabel() : label, text));
            UiToast.show(ctx, "已复制" + (label == null ? "" : label));
        }
    }

    static void openLink(Activity act, String url, NativeImageLoader imageLoader, NativeTheme theme) {
        if (act == null || url == null || url.isEmpty()) return;
        NativeChatView.LinkAction action = NativeChatView.classifyLinkTarget(url);
        switch (action.kind()) {
            case EXTERNAL -> {
                try {
                    act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(action.target())));
                } catch (Exception e) {
                    UiToast.show(act, theme, "无法打开链接：" + action.target());
                }
            }
            case LOCAL_IMAGE -> ChatLightboxDialog.show(
                act,
                new ImageBlock("link:" + action.target().hashCode(), "", "assistant",
                    action.target(), "", action.target(), 0, 0, false),
                imageLoader, theme, NativePathRouteHelper.LIGHTBOX_SHARE
            );
            case LOCAL_FILE -> NativePathRouteHelper.openLocalFallback(act, action, imageLoader, theme);
            case UNSUPPORTED -> UiToast.show(act, theme, "暂不支持打开链接：" + url);
        }
    }
}
