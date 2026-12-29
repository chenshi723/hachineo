package ha.chi.neo.ui.files;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 1:1 对齐主力 .fs-item 卡片式文件列表（144Hz RecyclerView + 同步 DiffUtil，乐观删除零残影，支持单选高亮与多选复选框）。 */
final class WorkspaceFileListView extends RecyclerView {
    record RowItem(WorkspaceFileTree.Row row, boolean selected, boolean multiMode, boolean picked, long treeGen) {}

    private final Rows rows;
    private boolean pendingTop;

    WorkspaceFileListView(Context context, NativeTheme theme, Consumer<RowItem> onRow,
                          BiConsumer<RowItem, View> onLongPress) {
        super(context);
        rows = new Rows(theme, onRow, onLongPress);
        setLayoutManager(new LinearLayoutManager(context));
        setAdapter(rows);
        setItemAnimator(null);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setHasFixedSize(true);
        setVerticalScrollBarEnabled(true);
        setClipToPadding(false);
        setPadding(theme.dp(10), theme.dp(2), theme.dp(10), theme.dp(8));
    }

    void submit(List<RowItem> items) {
        rows.submitSync(items);
        if (pendingTop) { pendingTop = false; scrollToPosition(0); }
    }

    void toTop() { pendingTop = true; scrollToPosition(0); }

    void applyTheme(NativeTheme theme) {
        if (rows.theme == theme) return;
        rows.theme = theme;
        setPadding(theme.dp(10), theme.dp(2), theme.dp(10), theme.dp(8));
        if (rows.getItemCount() > 0) rows.notifyItemRangeChanged(0, rows.getItemCount(), "theme");
    }

    private static final class Rows extends Adapter<NodeHolder> {
        private List<RowItem> items = List.of();
        private final Consumer<RowItem> onRow;
        private final BiConsumer<RowItem, View> onLongPress;
        NativeTheme theme;

        Rows(NativeTheme theme, Consumer<RowItem> onRow, BiConsumer<RowItem, View> onLongPress) {
            this.theme = theme;
            this.onRow = onRow;
            this.onLongPress = onLongPress;
        }

        void submitSync(List<RowItem> nextRaw) {
            List<RowItem> prev = items;
            List<RowItem> next = nextRaw == null || nextRaw.isEmpty() ? List.of() : new ArrayList<>(nextRaw);
            DiffUtil.DiffResult diff = DiffUtil.calculateDiff(new DiffUtil.Callback() {
                @Override public int getOldListSize() { return prev.size(); }
                @Override public int getNewListSize() { return next.size(); }
                @Override public boolean areItemsTheSame(int o, int n) {
                    return prev.get(o).row().path().equals(next.get(n).row().path());
                }
                @Override public boolean areContentsTheSame(int o, int n) {
                    return prev.get(o).equals(next.get(n));
                }
            }, false);
            items = next;
            diff.dispatchUpdatesTo(this);
        }

        @Override public int getItemCount() { return items.size(); }

        @NonNull @Override public NodeHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            NodeView v = new NodeView(parent.getContext(), theme);
            NodeHolder holder = new NodeHolder(v);
            v.setOnClickListener(view -> {
                int i = holder.getBindingAdapterPosition();
                if (i != NO_POSITION && i < items.size()) onRow.accept(items.get(i));
            });
            v.setOnLongClickListener(view -> {
                int i = holder.getBindingAdapterPosition();
                if (i == NO_POSITION || i >= items.size()) return false;
                onLongPress.accept(items.get(i), view);
                return true;
            });
            return holder;
        }

        @Override public void onBindViewHolder(@NonNull NodeHolder holder, int position) {
            holder.node.bind(items.get(position), theme);
        }
    }

    private static final class NodeHolder extends ViewHolder {
        final NodeView node;
        NodeHolder(NodeView node) { super(node); this.node = node; }
    }

    private static final class NodeView extends LinearLayout {
        private final TextView checkMark;
        private final ImageView icon;
        private final TextView name, meta;
        private final GradientDrawable cardFill = new GradientDrawable();
        private final GradientDrawable cardMask = new GradientDrawable();
        private final GradientDrawable chkBg = new GradientDrawable();
        private NativeTheme theme;

        NodeView(Context ctx, NativeTheme theme) {
            super(ctx);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(theme.dp(42));
            setFocusable(true);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = theme.dp(6);
            setLayoutParams(lp);
            setPaddingRelative(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));

            checkMark = new TextView(ctx);
            checkMark.setGravity(Gravity.CENTER);
            checkMark.setIncludeFontPadding(false);
            checkMark.setBackground(chkBg);
            checkMark.setVisibility(GONE);
            LayoutParams clp = new LayoutParams(theme.dp(18), theme.dp(18));
            clp.setMarginEnd(theme.dp(9));
            addView(checkMark, clp);

            icon = new ImageView(ctx);
            icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            LayoutParams ilp = new LayoutParams(theme.dp(18), theme.dp(18));
            ilp.setMarginEnd(theme.dp(9));
            addView(icon, ilp);

            name = text(ctx);
            addView(name, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

            meta = text(ctx);
            LayoutParams mlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            mlp.setMarginStart(theme.dp(8));
            addView(meta, mlp);
        }

        private static TextView text(Context ctx) {
            TextView tv = new TextView(ctx);
            tv.setIncludeFontPadding(false);
            tv.setSingleLine();
            tv.setEllipsize(TextUtils.TruncateAt.END);
            return tv;
        }

        void bind(RowItem item, NativeTheme next) {
            WorkspaceFileTree.Row row = item.row();
            WorkspaceFiles.Entry entry = row.entry();
            boolean active = item.selected() || item.picked();
            if (theme != next) {
                theme = next;
                float r = theme.dpF(10f);
                cardFill.setCornerRadius(r);
                cardMask.setColor(0xffffffff);
                cardMask.setCornerRadius(r);
                setBackground(new RippleDrawable(ColorStateList.valueOf(ThemeTokens.withAlpha(theme.fg, 18)), cardFill, cardMask));
                chkBg.setCornerRadius(theme.dpF(5f));
                checkMark.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
                checkMark.setTypeface(theme.uiBoldTypeface);
                name.setTextColor(theme.fg);
                name.setTypeface(theme.uiTypeface);
                name.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f));
                meta.setTextColor(theme.fgMuted);
                meta.setTypeface(theme.uiTypeface);
                meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(10.5f));
            }
            cardFill.setColor(active ? theme.tokens.accentSoft : theme.bg);
            cardFill.setStroke(theme.borderPx(1f), active ? theme.accent : theme.tokens.border);

            checkMark.setVisibility(item.multiMode() ? VISIBLE : GONE);
            if (item.multiMode()) {
                checkMark.setText(item.picked() ? "✓" : "");
                checkMark.setTextColor(theme.tokens.onAccent);
                chkBg.setColor(item.picked() ? theme.accent : 0);
                chkBg.setStroke(theme.borderPx(1.5f), item.picked() ? theme.accent : theme.fgMuted);
            }

            boolean dir = entry.directory();
            String glyph = dir ? "ic_folder" : iconForEntry(entry);
            ThemeIcons.applyTo(icon, glyph, dir ? theme.accent : theme.fgSub);
            name.setText(dir ? (entry.name() + "/") : entry.name());
            String sizeText = dir ? "" : WorkspaceFiles.formatSize(entry.size());
            meta.setText(sizeText);
            meta.setVisibility(sizeText.isEmpty() ? GONE : VISIBLE);
            setContentDescription(dir ? (entry.name() + "/") : entry.name());
            setSelected(active);
        }

        private static String iconForEntry(WorkspaceFiles.Entry e) {
            if (e.isImage()) return "ic_tool_img";
            if (e.isArchive()) return "ic_archive";
            return switch (e.kind()) {
                case "video" -> "ic_media_video";
                case "audio" -> "ic_media_audio";
                default -> "ic_file";
            };
        }
    }
}
