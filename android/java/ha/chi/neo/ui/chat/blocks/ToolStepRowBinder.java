package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import ha.chi.neo.ui.chat.contract.BlockActionSink;
import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolStepRowBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.AgentsMiniStripView;
import ha.chi.neo.ui.widgets.ToolGroupHeadHelper;
import ha.chi.neo.ui.widgets.ToolStepBatchHelper;
import ha.chi.neo.ui.widgets.ToolStepViewHelper;

import java.util.List;
import java.util.function.Consumer;

/**
 * 展开态多步工具组的单行虚拟化绑定器（独立积木，零同级 Block 引用）：
 * - 每个折叠步或同类批次占一个 RecyclerView ViewHolder，超长 50~500 步工具组仅实例化视口内 ~12 行；
 * - 复用 ToolStepViewHelper.RowViews + ToolGroupHeadHelper.LeftLineDrawable，1:1 保持视觉与交互。
 */
public final class ToolStepRowBinder implements BlockBinder<ToolStepRowBlock, LinearLayout> {
    private static final class RowState {
        final ToolGroupHeadHelper.LeftLineDrawable guideLineBg = new ToolGroupHeadHelper.LeftLineDrawable();
        final ToolStepViewHelper.RowViews rv;
        final FrameLayout guidedStep;
        AgentsMiniStripView agentsStrip;
        NativeTheme theme;
        BlockHostCallbacks callbacks;
        BlockActionSink actionSink;
        String groupBlockId = "";
        boolean hasSpacing;
        boolean lastFirst;
        boolean lastLast;
        final ToolStepViewHelper.StepExpandState expandState = new ToolStepViewHelper.StepExpandState() {
            @Override public boolean isExpanded(String entryId) {
                return callbacks != null && callbacks.isToolStepExpanded(entryId);
            }
            @Override public void setExpanded(String entryId, boolean expanded) {
                if (callbacks != null) callbacks.setToolStepExpanded(entryId, expanded);
            }
        };
        final Consumer<String> onLinkClick = url -> {
            if (callbacks != null && url != null && !url.isEmpty()) callbacks.onLinkClick(url);
        };

        final Consumer<Boolean> onAgentsToggle = next -> {
            if (callbacks != null) callbacks.setAgentsStripExpanded(groupBlockId, next);
        };
        final AgentsMiniStripView.OnAgentClick onAgentClick = (toolId, name) -> {
            if (actionSink != null) actionSink.onBlockAction("agent_open", groupBlockId, toolId + "|" + name);
        };

        RowState(ToolStepViewHelper.RowViews rv, FrameLayout guidedStep) {
            this.rv = rv;
            this.guidedStep = guidedStep;
        }
    }

    private NativeTheme theme;

    public ToolStepRowBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wrap.setLayoutParams(lp);
        wrap.setPaddingRelative(theme.dp(14), 0, theme.dp(14), 0);

        FrameLayout guidedStep = new FrameLayout(ctx);
        LinearLayout.LayoutParams stepLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stepLp.setMarginStart(theme.dp(12));
        wrap.addView(guidedStep, stepLp);
        ToolStepViewHelper.RowViews rv = new ToolStepViewHelper.RowViews(ctx, theme);
        guidedStep.addView(rv.box, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        RowState state = new RowState(rv, guidedStep);
        guidedStep.setBackground(state.guideLineBg);
        wrap.setTag(state);
        return wrap;
    }

    @Override
    public void bind(LinearLayout wrap, ToolStepRowBlock block, BlockBindContext ctx) {
        RowState state = (RowState) wrap.getTag();
        state.callbacks = ctx.callbacks();
        state.actionSink = ctx.actionSink();
        state.groupBlockId = block.groupBlockId();

        boolean themeChanged = state.theme != theme;
        if (themeChanged) {
            state.theme = theme;
            state.guideLineBg.configure(
                theme.tokens.rules.toolCardBorderColor(theme.tokens, theme.dark),
                theme.borderPx(1f)
            );
        }

        boolean first = block.first();
        boolean lastBottom = block.last() && !block.hasTrailingPage();
        if (themeChanged || !state.hasSpacing || state.lastFirst != first || state.lastLast != lastBottom) {
            state.hasSpacing = true;
            state.lastFirst = first;
            state.lastLast = lastBottom;
            wrap.setPaddingRelative(theme.dp(14), first ? theme.dp(6) : 0,
                theme.dp(14), lastBottom ? theme.dp(5) : 0);
            state.guidedStep.setPaddingRelative(theme.dp(8), first ? 0 : theme.dp(6), 0, 0);
        }

        String cwd = ctx.cwd();
        if (block.isBatch()) {
            ToolStepBatchHelper.FoldedStep fs = new ToolStepBatchHelper.FoldedStep(
                true, block.category(), block.allImages(), block.stepKey(), block.entries(), block.startIndex());
            boolean expanded = state.expandState.isExpanded(block.stepKey());
            ToolStepBatchHelper.bindBatchRow(
                wrap.getContext(), state.rv, fs, block.groupBlockId(), theme, cwd, expanded,
                state.expandState, null, state.onLinkClick);
        } else if (!block.entries().isEmpty()) {
            ToolEntry step = block.entries().get(0);
            boolean expanded = state.expandState.isExpanded(block.stepKey());
            ToolStepViewHelper.bindSingleRowInteractive(
                state.rv, step, block.stepKey(), theme, expanded, cwd,
                state.expandState, null, state.onLinkClick);
        }
        bindAgents(wrap, state, block.trailingAgentToolIds());
    }

    private void bindAgents(LinearLayout wrap, RowState state, List<String> toolIds) {
        List<DrawerModels.AgentRecord> agents = state.callbacks != null && !toolIds.isEmpty()
            ? state.callbacks.getAgentsForToolIds(toolIds) : List.of();
        if (agents.isEmpty()) {
            clearAgents(state);
            return;
        }
        if (state.agentsStrip == null) {
            state.agentsStrip = new AgentsMiniStripView(wrap.getContext(), theme);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = theme.dp(6);
            wrap.addView(state.agentsStrip, lp);
        }
        state.agentsStrip.bind(agents, theme, state.callbacks.isAgentsStripExpanded(state.groupBlockId),
            state.onAgentsToggle, state.onAgentClick, state.onLinkClick);
    }

    private void clearAgents(RowState state) {
        if (state.agentsStrip != null) state.agentsStrip.bind(List.of(), theme, null);
    }

    @Override
    public void unbind(LinearLayout wrap) {
        RowState state = (RowState) wrap.getTag();
        ToolStepViewHelper.releaseRowForRecycle(state.rv);
        clearAgents(state);
        state.callbacks = null;
        state.actionSink = null;
    }

    @Override
    public void bindPayload(LinearLayout wrap, ToolStepRowBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) return;
        bind(wrap, block, ctx);
    }
}
