package ha.chi.neo.ui.files;

import android.content.Context;
import android.os.Handler;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.AsyncListDiffer;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;
import ha.chi.neo.ui.model.ToolBrowserPolicy;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.NativeMarkdownListHelper;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** WorkspaceViewerPanel 的 Markdown 分块列表适配器、快捷格式栏与安全链接解析辅助。 */
final class WorkspaceViewerMdHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final String PAYLOAD_THEME = "theme";

    record MdChunkItem(int index, String raw, List<NativeMarkdownListHelper.MdBlock> blocks) {}
    record ResolvedLink(String externalUrl, String localPath, int line) {}

    private static final DiffUtil.ItemCallback<MdChunkItem> MD_DIFF = new DiffUtil.ItemCallback<>() {
        @Override
        public boolean areItemsTheSame(@NonNull MdChunkItem a, @NonNull MdChunkItem b) {
            return a.index() == b.index();
        }

        @Override
        public boolean areContentsTheSame(@NonNull MdChunkItem a, @NonNull MdChunkItem b) {
            return a.raw().equals(b.raw());
        }
    };

    private WorkspaceViewerMdHelper() {}

    static List<MdChunkItem> parseMarkdownChunks(String text) {
        if (text == null || text.isEmpty()) return List.of();
        List<String> parts = NativeMarkdownListHelper.splitChunks(text);
        List<MdChunkItem> out = new ArrayList<>(parts.size());
        for (int i = 0; i < parts.size(); i++) {
            out.add(new MdChunkItem(i, parts.get(i), NativeMarkdownListHelper.parseBlocks(parts.get(i))));
        }
        return List.copyOf(out);
    }

    static void renderMarkdownAsync(ExecutorService io, Handler main,
                                    String text, BooleanSupplier stillValid, Consumer<List<MdChunkItem>> onReady) {
        WorkspaceViewerPanelHelper.submit(io, () -> {
            List<MdChunkItem> items = parseMarkdownChunks(text);
            main.post(() -> {
                if (stillValid.getAsBoolean()) onReady.accept(items);
            });
        });
    }

    static void dispatchMarkdownLink(String rawUrl, String currentPath,
                                     WorkspaceViewerBackend.Callbacks callbacks,
                                     BiConsumer<String, Integer> onOpenLocal) {
        ResolvedLink link = resolveMarkdownLink(rawUrl, currentPath);
        if (link == null) return;
        if (!link.externalUrl().isEmpty()) callbacks.openExternalUrl(link.externalUrl());
        else if (!link.localPath().isEmpty()) onOpenLocal.accept(link.localPath(), link.line());
    }

    static void buildMdFormatBar(Context ctx, NativeTheme theme, LinearLayout row,
                                 List<TextView> buttons, WorkspaceEditorPane editorPane) {
        addMdFmtBtn(ctx, theme, row, buttons, "H", "标题", () -> editorPane.insertLinePrefix("## "));
        addMdFmtBtn(ctx, theme, row, buttons, "B", "粗体", () -> editorPane.insertSnippet("**", "**"));
        addMdFmtBtn(ctx, theme, row, buttons, "I", "斜体", () -> editorPane.insertSnippet("*", "*"));
        addMdFmtBtn(ctx, theme, row, buttons, "`", "代码", () -> editorPane.insertSnippet("`", "`"));
        addMdFmtBtn(ctx, theme, row, buttons, "Code", "代码", () -> editorPane.insertSnippet("```\n", "\n```"));
        addMdFmtBtn(ctx, theme, row, buttons, "-", "无序列表", () -> editorPane.insertLinePrefix("- "));
        addMdFmtBtn(ctx, theme, row, buttons, "Link", "链接", () -> editorPane.insertSnippet("[", "](https://)"));
        addMdFmtBtn(ctx, theme, row, buttons, "Quote", "引用", () -> editorPane.insertLinePrefix("> "));
    }

    private static void addMdFmtBtn(Context ctx, NativeTheme theme, LinearLayout row,
                                    List<TextView> buttons, String label, String descKey, Runnable action) {
        TextView b = PageShellKit.StyledButton.makeButton(ctx, theme, label, "subtle", true, action);
        String d = NativeTheme.t(descKey);
        b.setContentDescription(d);
        b.setTooltipText(d);
        buttons.add(b);
        int startMargin = buttons.size() == 1 ? 0 : theme.dp(6);
        row.addView(b, WorkspaceViewerPanelHelper.llp(WC, WC, startMargin, 0, 0, 0, 0f));
    }

    /** 安全分流 Markdown 链接：仅放行校验后的 http(s) 外链或安全规范化的本地/相对路径。 */
    static ResolvedLink resolveMarkdownLink(String rawUrl, String currentPath) {
        if (rawUrl == null) return null;
        StringBuilder clean = new StringBuilder(rawUrl.length());
        for (int i = 0; i < rawUrl.length(); i++) {
            char c = rawUrl.charAt(i);
            if (c > 0x1F && c != 0x7F) clean.append(c);
        }
        String s = clean.toString().trim();
        if (s.isEmpty() || s.startsWith("#") || s.startsWith("//")) return null;
        String low = s.toLowerCase(Locale.ROOT);
        if (low.startsWith("http://") || low.startsWith("https://")) {
            URI u = ToolBrowserPolicy.webUrl(s);
            return u != null ? new ResolvedLink(u.toASCIIString(), "", 0) : null;
        }
        if (low.startsWith("file://")) {
            s = s.substring(7);
            if (s.regionMatches(true, 0, "localhost/", 0, 10)) s = s.substring(9);
            else if (!s.startsWith("/")) return null;
        } else if (hasUriScheme(s)) {
            return null;
        }
        if (s.indexOf('\\') >= 0) return null;
        int line = 0;
        int hash = s.indexOf('#');
        if (hash >= 0) {
            line = parseLineFragment(s.substring(hash + 1));
            s = s.substring(0, hash);
        }
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        if (s.isEmpty()) return null;
        List<String> stack = new ArrayList<>();
        if (!s.startsWith("/")) {
            if (currentPath == null || currentPath.isEmpty()) return null;
            int sl = currentPath.lastIndexOf('/');
            if (sl > 0) {
                for (String base : currentPath.substring(0, sl).split("/")) {
                    if (!base.isEmpty()) stack.add(base);
                }
            }
        }
        for (String rawSeg : s.split("/", -1)) {
            if (rawSeg.isEmpty()) continue;
            String dec = decodePercentSegment(rawSeg);
            if (dec == null || dec.isEmpty()) return null;
            if (".".equals(dec)) continue;
            if ("..".equals(dec)) {
                if (!stack.isEmpty()) stack.remove(stack.size() - 1);
            } else {
                stack.add(dec);
            }
        }
        if (stack.isEmpty()) return null;
        return new ResolvedLink("", "/" + String.join("/", stack), line);
    }

    private static boolean hasUriScheme(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ':') return i > 0;
            if (c == '/' || c == '?' || c == '#') return false;
            boolean alpha = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
            boolean tail = i > 0 && ((c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.');
            if (!alpha && !tail) return false;
        }
        return false;
    }

    private static int parseLineFragment(String f) {
        if (f == null || f.length() < 2 || (f.charAt(0) != 'L' && f.charAt(0) != 'l')) return 0;
        int e = 1;
        while (e < f.length() && f.charAt(e) >= '0' && f.charAt(e) <= '9') e++;
        if (e == 1 || (e < f.length() && f.charAt(e) != '-')) return 0;
        try {
            return Math.max(0, Integer.parseInt(f.substring(1, e)));
        } catch (NumberFormatException ignored) {
            /* 忽略溢出 */
            return 0;
        }
    }

    private static String decodePercentSegment(String seg) {
        int n = seg.length();
        byte[] buf = null;
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; ) {
            if (seg.charAt(i) == '%') {
                if (buf == null) buf = new byte[n];
                int bi = 0;
                while (i < n && seg.charAt(i) == '%') {
                    if (i + 2 >= n) return null;
                    int hi = Character.digit(seg.charAt(i + 1), 16);
                    int lo = Character.digit(seg.charAt(i + 2), 16);
                    if (hi < 0 || lo < 0) return null;
                    buf[bi++] = (byte) ((hi << 4) | lo);
                    i += 3;
                }
                sb.append(new String(buf, 0, bi, StandardCharsets.UTF_8));
            } else {
                sb.append(seg.charAt(i++));
            }
        }
        String dec = sb.toString();
        for (int i = 0; i < dec.length(); i++) {
            char ch = dec.charAt(i);
            if (ch <= 0x1F || ch == 0x7F || ch == '/' || ch == '\\') return null;
        }
        return dec;
    }

    static final class MdChunkAdapter extends RecyclerView.Adapter<MdChunkAdapter.MdChunkHolder> {
        private final AsyncListDiffer<MdChunkItem> differ = new AsyncListDiffer<>(this, MD_DIFF);
        private final Consumer<String> onLink;
        private NativeTheme theme;
        private int themeEpoch;

        MdChunkAdapter(NativeTheme initialTheme, Consumer<String> onLink) {
            this.theme = initialTheme;
            this.onLink = onLink;
        }

        void submit(List<MdChunkItem> next) {
            differ.submitList(next == null || next.isEmpty() ? null : List.copyOf(next));
        }

        void applyTheme(NativeTheme next) {
            this.theme = next;
            this.themeEpoch++;
            int n = differ.getCurrentList().size();
            if (n > 0) notifyItemRangeChanged(0, n, PAYLOAD_THEME);
        }

        @Override
        public int getItemCount() {
            return differ.getCurrentList().size();
        }

        @NonNull
        @Override
        public MdChunkHolder onCreateViewHolder(@NonNull ViewGroup p, int vt) {
            return new MdChunkHolder(p.getContext());
        }

        @Override
        public void onBindViewHolder(@NonNull MdChunkHolder h, int pos) {
            h.bind(differ.getCurrentList().get(pos));
        }

        @Override
        public void onBindViewHolder(@NonNull MdChunkHolder h, int pos, @NonNull List<Object> payloads) {
            h.bind(differ.getCurrentList().get(pos));
        }

        final class MdChunkHolder extends RecyclerView.ViewHolder {
            private final LinearLayout box;
            private String boundRaw = "";
            private int boundEpoch = -1;

            MdChunkHolder(Context ctx) {
                super(WorkspaceViewerPanelHelper.vCol(ctx));
                box = (LinearLayout) itemView;
                box.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
            }

            void bind(MdChunkItem item) {
                if (boundEpoch == themeEpoch && item.raw().equals(boundRaw)) return;
                box.removeAllViews();
                NativeMarkdownListHelper.renderBlocks(
                    itemView.getContext(), theme, box, item.blocks(), onLink, null);
                boundRaw = item.raw();
                boundEpoch = themeEpoch;
            }
        }
    }
}
