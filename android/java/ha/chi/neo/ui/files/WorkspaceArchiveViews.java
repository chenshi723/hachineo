package ha.chi.neo.ui.files;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;
import ha.chi.neo.ui.model.WorkspaceArchiveModels;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.Locale;
import java.util.function.Consumer;

/** WorkspaceArchivePanel 的列表适配器、条目视图与基础控件/路径辅助工具。 */
final class WorkspaceArchiveViews {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    record RowItem(
        String id, String name, boolean dir, long size, long packedSize,
        boolean encrypted, boolean nestedArchive, boolean checkable,
        boolean checked, boolean selected, boolean folderArchive
    ) {}

    private WorkspaceArchiveViews() {}

    static boolean isFolderArchive(WorkspaceFiles.Entry e) {
        return !e.directory() && (e.isArchive() || WorkspaceArchiveModels.isArchiveFileName(e.name()));
    }

    static String trimPath(String p) {
        String t = p == null ? "" : p.trim();
        while (t.length() > 1 && t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    static String trimSubDir(String d) {
        String t = d == null ? "" : d.trim();
        while (t.startsWith("/")) t = t.substring(1);
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    static String joinChild(String dir, String name) {
        return "/".equals(dir) ? ("/" + name) : (dir + "/" + name);
    }

    static int parseLevel(String id) {
        try { return Integer.parseInt(id); }
        catch (Exception ignored) { return 5; /* 默认标准压缩级别 */ }
    }

    static String archiveStem(String name) {
        if (name == null || name.isEmpty()) return "archive";
        String low = name.toLowerCase(Locale.ROOT);
        String[] exts = {
            ".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst", ".tar.lzma",
            ".tbz2", ".tzst", ".tgz", ".tbz", ".txz"
        };
        for (String ext : exts) {
            if (low.endsWith(ext) && name.length() > ext.length()) {
                return name.substring(0, name.length() - ext.length());
            }
        }
        int dot = name.lastIndexOf('.');
        return (dot > 0 && name.length() - dot <= 7) ? name.substring(0, dot) : name;
    }

    static LinearLayout hRow(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout vBox(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams llp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }

    static TextView mkBtn(Context ctx, NativeTheme t, String key, String var, Runnable cb) {
        return PageShellKit.StyledButton.makeButton(ctx, t, NativeTheme.t(key), var, true, cb);
    }

    static void addField(LinearLayout host, Context ctx, NativeTheme t, String key, View v, int mbDp) {
        TextView lbl = makeTv(ctx, t, 12.5f, true, t.fgSub, null);
        lbl.setText(NativeTheme.t(key));
        host.addView(lbl, llp(MP, WC, 0, 0, 0, t.dp(4)));
        host.addView(v, llp(MP, WC, 0, 0, 0, t.dp(mbDp)));
    }

    static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col, TextUtils.TruncateAt ell) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        styleTv(tv, t, sp, bold, col);
        if (ell != null) {
            tv.setSingleLine(true);
            tv.setEllipsize(ell);
        }
        return tv;
    }

    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        tv.setTextColor(col);
    }

    static EditText styledInput(Context ctx, NativeTheme t, String hint, boolean secret) {
        EditText et = new EditText(ctx);
        et.setSingleLine(true);
        et.setIncludeFontPadding(false);
        et.setHint(hint);
        et.setInputType(secret
            ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
            : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        et.setTextColor(t.fg);
        et.setHintTextColor(t.tokens.fg3Decor);
        et.setTypeface(t.uiTypeface);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(14f));
        et.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
        GradientDrawable bg = new GradientDrawable();
        SkinRules r = t.tokens.rules;
        bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(SkinPageMetrics.searchCornerDp(r)));
        int sw = t.borderPx(SkinPageMetrics.searchStrokeDp(r));
        bg.setStroke(sw, sw > 0 ? t.border : 0);
        et.setBackground(bg);
        FormControlsKit.applyAccentCursor(et, t);
        et.clearFocus();
        return et;
    }

    static ImageView iconBtn(Context ctx, NativeTheme t, String ic, String descKey, Runnable cb) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int p = t.dp(7);
        iv.setPadding(p, p, p, p);
        String d = NativeTheme.t(descKey);
        iv.setContentDescription(d);
        iv.setTooltipText(d);
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setTag(ic);
        iv.setOnClickListener(v -> cb.run());
        return iv;
    }

    static final class EntryAdapter extends ListAdapter<RowItem, EntryAdapter.Holder> {
        static final class Holder extends RecyclerView.ViewHolder {
            final EntryRowView view;
            Holder(EntryRowView v) { super(v); this.view = v; }
        }

        private static final DiffUtil.ItemCallback<RowItem> DIFF = new DiffUtil.ItemCallback<>() {
            @Override public boolean areItemsTheSame(@NonNull RowItem a, @NonNull RowItem b) { return a.id().equals(b.id()); }
            @Override public boolean areContentsTheSame(@NonNull RowItem a, @NonNull RowItem b) { return a.equals(b); }
        };

        private final Consumer<RowItem> onClick, onCheck;
        private NativeTheme theme;

        EntryAdapter(NativeTheme theme, Consumer<RowItem> onClick, Consumer<RowItem> onCheck) {
            super(DIFF);
            this.theme = theme;
            this.onClick = onClick;
            this.onCheck = onCheck;
        }

        void applyTheme(NativeTheme next) {
            if (theme != next) {
                theme = next;
                if (getItemCount() > 0) notifyItemRangeChanged(0, getItemCount(), "theme");
            }
        }

        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            EntryRowView v = new EntryRowView(parent.getContext(), theme);
            Holder h = new Holder(v);
            v.setOnClickListener(x -> {
                int i = h.getBindingAdapterPosition();
                if (i != RecyclerView.NO_POSITION) onClick.accept(getItem(i));
            });
            v.checkHit.setOnClickListener(x -> {
                int i = h.getBindingAdapterPosition();
                if (i != RecyclerView.NO_POSITION) onCheck.accept(getItem(i));
            });
            return h;
        }

        @Override public void onBindViewHolder(@NonNull Holder holder, int pos) {
            holder.view.bind(getItem(pos), theme);
        }
    }

    private static final class EntryRowView extends LinearLayout {
        final FrameLayout checkHit;
        private final TextView checkBox, nameView, metaView;
        private final ImageView iconView, lockView;
        private final GradientDrawable cardFill = new GradientDrawable(), chkBg = new GradientDrawable();
        private NativeTheme theme;

        EntryRowView(Context ctx, NativeTheme t) {
            super(ctx);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(t.dp(44));
            setFocusable(true);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(MP, WC);
            lp.bottomMargin = t.dp(6);
            setLayoutParams(lp);
            setPaddingRelative(t.dp(8), t.dp(7), t.dp(10), t.dp(7));
            checkHit = new FrameLayout(ctx);
            checkHit.setClickable(true);
            checkHit.setFocusable(true);
            checkBox = new TextView(ctx);
            checkBox.setGravity(Gravity.CENTER);
            checkBox.setIncludeFontPadding(false);
            checkBox.setBackground(chkBg);
            checkHit.addView(checkBox, new FrameLayout.LayoutParams(t.dp(18), t.dp(18), Gravity.CENTER));
            addView(checkHit, llp(t.dp(30), t.dp(30), 0, 0, t.dp(4), 0));
            iconView = new ImageView(ctx);
            iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            addView(iconView, llp(t.dp(18), t.dp(18), 0, 0, t.dp(8), 0));
            nameView = makeTv(ctx, t, 13.5f, false, t.fg, TextUtils.TruncateAt.END);
            addView(nameView, new LayoutParams(0, WC, 1f));
            lockView = new ImageView(ctx);
            lockView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            lockView.setVisibility(GONE);
            addView(lockView, llp(t.dp(14), t.dp(14), t.dp(6), 0, 0, 0));
            metaView = makeTv(ctx, t, 10.5f, false, t.fgMuted, TextUtils.TruncateAt.END);
            addView(metaView, llp(WC, WC, t.dp(8), 0, 0, 0));
        }

        void bind(RowItem item, NativeTheme next) {
            boolean active = item.selected() || item.checked();
            SkinRules r = next.tokens.rules;
            if (theme != next) {
                theme = next;
                cardFill.setCornerRadius(theme.dpF(10f));
                setBackground(cardFill);
                setForeground(WorkspaceFilesPane.ripple(theme, 10, 0));
                chkBg.setCornerRadius(theme.dpF(5f));
                styleTv(checkBox, theme, 11.5f, true, theme.tokens.onAccent);
                styleTv(nameView, theme, 13.5f, false, theme.fg);
                styleTv(metaView, theme, 10.5f, false, theme.fgMuted);
            }
            cardFill.setColor(active ? theme.tokens.accentSoft : SkinPageMetrics.panelBgColor(theme.tokens, theme.dark));
            int sw = theme.borderPx(active ? 1.5f : (r.isSoftTonal() ? 0f : 1f));
            cardFill.setStroke(sw, active ? theme.accent : (r.isSoftTonal() ? 0 : theme.border));
            checkHit.setVisibility(item.checkable() ? VISIBLE : GONE);
            if (item.checkable()) {
                checkBox.setText(item.checked() ? "✓" : "");
                chkBg.setColor(item.checked() ? theme.accent : 0);
                chkBg.setStroke(theme.borderPx(1.5f), item.checked() ? theme.accent : theme.fgMuted);
            }
            String ic = item.dir() ? "ic_folder" : (item.nestedArchive() ? "ic_archive" : "ic_file");
            int icCol = item.dir() ? theme.accent : (item.nestedArchive() ? theme.warnColor : theme.fgSub);
            ThemeIcons.applyTo(iconView, ic, icCol);
            nameView.setText(item.dir() ? (item.name() + "/") : item.name());
            lockView.setVisibility(item.encrypted() ? VISIBLE : GONE);
            if (item.encrypted()) ThemeIcons.applyTo(lockView, "ic_lock", theme.warnColor);
            String meta = item.dir() ? ""
                : (item.packedSize() > 0L && item.packedSize() != item.size()
                    ? (WorkspaceFiles.formatSize(item.size()) + " / " + WorkspaceFiles.formatSize(item.packedSize()))
                    : WorkspaceFiles.formatSize(item.size()));
            metaView.setText(meta);
            metaView.setVisibility(meta.isEmpty() ? GONE : VISIBLE);
            setSelected(active);
        }
    }
}
