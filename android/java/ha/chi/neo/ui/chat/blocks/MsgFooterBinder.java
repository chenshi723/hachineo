package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.chat.contract.BlockActionSink;
import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.BlockShellFrame;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 消息底栏独立绑定器（1:1 对齐 Web .msg-acts 4 键栏）：
 * - 用户气泡（右对齐）：[复制, 重发, 书签, 删除]
 * - 助手回复（左对齐）：[复制, 转发, 书签, 删除]
 */
public final class MsgFooterBinder implements BlockBinder<MsgFooterBlock, LinearLayout> {
    private static final long COPY_RESET_DELAY_MS = 1400L;
    private static final class UiHandlerHolder {
        static final Handler INSTANCE = new Handler(Looper.getMainLooper());
    }

    private static final class StyleState {
        final ImageView copyBtn, secBtn, markBtn, forkBtn, delBtn;
        final TextView meta;
        final BlockShellFrame.CollapsibleContent collapse = new BlockShellFrame.CollapsibleContent();
        NativeTheme theme;
        float fontScale;
        boolean useSerif;
        String skin = "";
        int fgDecor;
        int accent;
        BlockHostCallbacks callbacks;
        BlockActionSink actionSink;
        MsgFooterBlock block;
        boolean isUser = false;
        boolean initialized;
        String lastMeta = "";
        boolean showCopy;
        boolean showSec;
        boolean canBookmark;
        boolean canFork;
        boolean canDelete;
        boolean bookmarked;
        boolean copyFeedbackActive;

        final Runnable resetCopyIcon;
        final View.OnClickListener copyClick;

        StyleState(ImageView copyBtn, ImageView secBtn, ImageView markBtn, ImageView forkBtn, ImageView delBtn, TextView meta) {
            this.copyBtn = copyBtn; this.secBtn = secBtn; this.markBtn = markBtn; this.forkBtn = forkBtn; this.delBtn = delBtn; this.meta = meta;
            this.resetCopyIcon = () -> {
                copyFeedbackActive = false;
                if (this.copyBtn != null && theme != null) {
                    ThemeIcons.applyTo(this.copyBtn, "ic_copy", theme.tokens.fg3Decor);
                }
            };
            this.copyClick = v -> {
                if (callbacks != null && block != null && !block.copyText().isEmpty()) {
                    String label = block.copyTextTruncated()
                        ? NativeTheme.t("消息正文（已节选前 60,000 字）")
                        : NativeTheme.t("消息正文");
                    callbacks.onCopyText(block.copyText(), label);
                    if (this.copyBtn != null && theme != null) {
                        UiHandlerHolder.INSTANCE.removeCallbacks(resetCopyIcon);
                        copyFeedbackActive = true;
                        ThemeIcons.applyTo(this.copyBtn, "ic_check", theme.tokens.accent);
                        UiHandlerHolder.INSTANCE.postDelayed(resetCopyIcon, COPY_RESET_DELAY_MS);
                    }
                }
            };
        }
        final View.OnClickListener secondaryClick = v -> {
            if (actionSink != null && block != null) {
                String action = "user".equals(block.role()) ? "resend_msg" : "share_msg";
                actionSink.onBlockAction(action, block.blockId(), buildPayload(block));
            }
        };
        final View.OnClickListener bookmarkClick = v -> {
            if (actionSink != null && block != null) {
                actionSink.onBlockAction("toggle_bookmark", block.blockId(), buildPayload(block));
            }
        };
        final View.OnClickListener forkClick = v -> {
            if (actionSink != null && block != null) {
                actionSink.onBlockAction("fork_msg", block.blockId(), buildPayload(block));
            }
        };
        final View.OnClickListener deleteClick = v -> {
            if (actionSink != null && block != null) {
                actionSink.onBlockAction("delete_msg", block.blockId(), buildPayload(block));
            }
        };

        private static String buildPayload(MsgFooterBlock block) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("msgId", block.msgId());
            m.put("role", block.role());
            m.put("copyText", block.copyText());
            return JsonWriter.stringify(m);
        }
    }

    /** 纯 JVM 可测消息底栏动作可见性决策（区分 user / assistant / system 角色与隐藏掩码）。 */
    public record FooterActions(
        boolean visible,
        boolean showCopy,
        boolean showSecondary,
        boolean canBookmark,
        boolean canDelete
    ) {}

    public static FooterActions resolveFooterActions(MsgFooterBlock fb) {
        return resolveFooterActions(fb, 0);
    }

    public static FooterActions resolveFooterActions(MsgFooterBlock fb, int hideMask) {
        if (fb == null) return new FooterActions(false, false, false, false, false);
        boolean isUser = "user".equals(fb.role());
        boolean isSystem = "system".equals(fb.role());
        boolean hasCopy = !fb.copyText().isEmpty();
        boolean canDelete = !fb.streaming() && !isSystem && (hideMask & BlockHostCallbacks.HIDE_DEL) == 0;
        boolean canBookmark = hasCopy && !isSystem && (hideMask & BlockHostCallbacks.HIDE_MARK) == 0;
        boolean showCopy = hasCopy && (hideMask & BlockHostCallbacks.HIDE_COPY) == 0;
        boolean showSec = hasCopy && (hideMask & (isUser ? BlockHostCallbacks.HIDE_RESEND : BlockHostCallbacks.HIDE_SHARE)) == 0;
        boolean visible = showCopy || showSec || canBookmark || canDelete || !fb.meta().isEmpty();
        return new FooterActions(visible, showCopy, showSec, canBookmark, canDelete);
    }

    /** 仅在已落定的助手回复底栏展示「分叉」图标（不挤占用户气泡底栏，也不在流式生成中触发）。 */
    public static boolean canFork(MsgFooterBlock fb) {
        if (fb == null) return false;
        return !fb.streaming() && !"user".equals(fb.role()) && !"system".equals(fb.role());
    }

    private NativeTheme theme;

    public MsgFooterBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        row.setPadding(theme.dp(12), 0, theme.dp(12), theme.dp(12));
        row.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ImageView copyBtn = makeIconBtn(ctx, NativeTheme.t("复制"));
        row.addView(copyBtn, iconLp(0));

        ImageView secBtn = makeIconBtn(ctx, NativeTheme.t("转发"));
        row.addView(secBtn, iconLp(2));

        ImageView markBtn = makeIconBtn(ctx, NativeTheme.t("书签"));
        row.addView(markBtn, iconLp(2));

        ImageView forkBtn = makeIconBtn(ctx, NativeTheme.t("从此处分叉"));
        row.addView(forkBtn, iconLp(2));

        ImageView delBtn = makeIconBtn(ctx, NativeTheme.t("删除"));
        row.addView(delBtn, iconLp(2));

        TextView meta = new TextView(ctx);
        meta.setIncludeFontPadding(false);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
        meta.setTypeface(theme.uiTypeface);
        meta.setVisibility(View.GONE);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.setMarginStart(theme.dp(6));
        row.addView(meta, mlp);

        StyleState state = new StyleState(copyBtn, secBtn, markBtn, forkBtn, delBtn, meta);
        copyBtn.setOnClickListener(state.copyClick);
        secBtn.setOnClickListener(state.secondaryClick);
        markBtn.setOnClickListener(state.bookmarkClick);
        forkBtn.setOnClickListener(state.forkClick);
        delBtn.setOnClickListener(state.deleteClick);
        row.setTag(state);
        return row;
    }

    private LinearLayout.LayoutParams iconLp(int marginStartDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(theme.dp(32), theme.dp(30));
        if (marginStartDp > 0) lp.setMarginStart(theme.dp(marginStartDp));
        return lp;
    }

    private ImageView makeIconBtn(Context ctx, String desc) {
        ImageView btn = new ImageView(ctx);
        int padH = theme.dp(8);
        int padV = theme.dp(7);
        btn.setPadding(padH, padV, padH, padV);
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        btn.setBackground(null);
        btn.setStateListAnimator(null);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setContentDescription(desc);
        btn.setVisibility(View.GONE);
        return btn;
    }

    @Override
    public void bind(LinearLayout row, MsgFooterBlock block, BlockBindContext ctx) {
        if (!(row.getTag() instanceof StyleState state)) {
            throw new IllegalStateException("MsgFooterBinder missing StyleState");
        }
        ImageView copyBtn = state.copyBtn;
        ImageView secBtn = state.secBtn;
        ImageView markBtn = state.markBtn;
        ImageView forkBtn = state.forkBtn;
        ImageView delBtn = state.delBtn;
        TextView meta = state.meta;

        state.callbacks = ctx.callbacks();
        state.actionSink = ctx.actionSink();
        state.block = block;

        boolean resetFromFeedback = false;
        if (state.copyFeedbackActive) {
            UiHandlerHolder.INSTANCE.removeCallbacks(state.resetCopyIcon);
            state.copyFeedbackActive = false;
            resetFromFeedback = true;
        }

        boolean isUser = "user".equals(block.role());
        int hideMask = ctx.callbacks() != null ? ctx.callbacks().getMsgActsHideMask(isUser) : 0;
        FooterActions actions = resolveFooterActions(block, hideMask);
        boolean showCopy = actions.showCopy();
        boolean showSec = actions.showSecondary();
        boolean showMark = actions.canBookmark();
        boolean showFork = canFork(block);
        boolean showDel = actions.canDelete();
        String nextMeta = block.meta();
        boolean anyVisible = actions.visible() || showFork;
        boolean uncollapsed = state.collapse.sync(row, !anyVisible);
        if (!anyVisible) return;

        boolean marked = ctx.callbacks() != null && ctx.callbacks().isMessageBookmarked(block.msgId());
        boolean themeChanged = state.theme != theme
            || Float.compare(state.fontScale, theme.fontScale) != 0
            || state.useSerif != theme.useSerif
            || !Objects.equals(state.skin, theme.skin);
        boolean colorChanged = state.fgDecor != theme.tokens.fg3Decor || state.accent != theme.tokens.accent;
        boolean roleChanged = !state.initialized || state.isUser != isUser || uncollapsed;

        if (roleChanged || themeChanged) {
            int padH = theme.dp(12);
            row.setGravity((isUser ? Gravity.END : Gravity.START) | Gravity.CENTER_VERTICAL);
            row.setPadding(padH, 0, padH, theme.dp(isUser ? 6 : 12));
            if (meta.getLayoutParams() instanceof LinearLayout.LayoutParams mlp) {
                int ms = theme.dp(6);
                if (mlp.getMarginStart() != ms) {
                    mlp.setMarginStart(ms);
                    meta.setLayoutParams(mlp);
                }
            }
            state.isUser = isUser;
        }

        if (themeChanged || colorChanged) {
            meta.setTextColor(theme.tokens.fg3Decor);
            if (themeChanged) {
                meta.setTypeface(theme.uiTypeface);
                meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
            }
            ThemeIcons.applyTo(forkBtn, "ic_git_branch", theme.tokens.fg3Decor);
            ThemeIcons.applyTo(delBtn, "ic_trash", theme.tokens.fg3Decor);
        }
        if (themeChanged || colorChanged || roleChanged) {
            ThemeIcons.applyTo(secBtn, isUser ? "ic_resend" : "ic_share", theme.tokens.fg3Decor);
            secBtn.setContentDescription(NativeTheme.t(isUser ? "重发" : "转发"));
        }
        if (themeChanged || colorChanged || !state.initialized || state.bookmarked != marked) {
            ThemeIcons.applyTo(markBtn, marked ? "ic_bookmark_filled" : "ic_bookmark",
                marked ? theme.tokens.accent : theme.tokens.fg3Decor);
            state.bookmarked = marked;
        }
        if (themeChanged || colorChanged || !state.initialized || resetFromFeedback) {
            ThemeIcons.applyTo(copyBtn, "ic_copy", theme.tokens.fg3Decor);
        }
        if (themeChanged || colorChanged) {
            state.theme = theme;
            state.fontScale = theme.fontScale;
            state.useSerif = theme.useSerif;
            state.skin = theme.skin;
            state.fgDecor = theme.tokens.fg3Decor;
            state.accent = theme.tokens.accent;
        }

        if (!nextMeta.equals(state.lastMeta)) {
            state.lastMeta = nextMeta;
            meta.setText(nextMeta);
            meta.setVisibility(nextMeta.isEmpty() ? View.GONE : View.VISIBLE);
        }

        if (!state.initialized || state.showCopy != showCopy) {
            state.showCopy = showCopy;
            copyBtn.setVisibility(showCopy ? View.VISIBLE : View.GONE);
        }
        if (!state.initialized || state.showSec != showSec) {
            state.showSec = showSec;
            secBtn.setVisibility(showSec ? View.VISIBLE : View.GONE);
        }
        if (!state.initialized || state.canBookmark != showMark) {
            state.canBookmark = showMark;
            markBtn.setVisibility(showMark ? View.VISIBLE : View.GONE);
        }
        if (!state.initialized || state.canFork != showFork) {
            state.canFork = showFork;
            forkBtn.setVisibility(showFork ? View.VISIBLE : View.GONE);
        }
        if (!state.initialized || state.canDelete != showDel) {
            state.canDelete = showDel;
            delBtn.setVisibility(showDel ? View.VISIBLE : View.GONE);
        }
        state.initialized = true;
    }

    @Override
    public void bindPayload(LinearLayout row, MsgFooterBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) {
            if (row.getTag() instanceof StyleState s) s.collapse.reapplySelectionOnly(row);
            return;
        }
        bind(row, block, ctx);
    }
}
