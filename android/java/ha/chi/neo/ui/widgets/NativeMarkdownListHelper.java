package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.MarkdownInlineParser;
import ha.chi.neo.ui.model.MarkdownLineRules;
import ha.chi.neo.ui.model.TableBlock;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 纯 ui/widgets Markdown 块级解析与 3 皮肤原生渲染器（复用 MarkdownInlineParser / ParagraphTextView / TableBlockView / CodeBlockView）。
 * 支持 H1-H4 锚点 TOC、段落、列表、任务复选框、引用/Callout、GFM 表格、围栏代码、&lt;details&gt; 折叠卡、图片与 24KiB 分块虚拟化。
 */
public final class NativeMarkdownListHelper {
    public static final int DEFAULT_CHUNK_BYTES = 24 * 1024;
    private static final int MAX_DEPTH = 12;
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    public record HeadingAnchor(String id, int level, String title, View view) {}
    public enum BlockKind { HEADING, PARAGRAPH, BULLET, ORDERED, TASK, QUOTE, CALLOUT, TABLE, CODE, DETAILS, IMAGE, DIVIDER }
    public record MdBlock(
        BlockKind kind, int level, int indent, String marker, String meta, String text,
        boolean flag, List<InlineSpan> spans, TableBlock table, List<MdBlock> children
    ) {
        public MdBlock {
            marker = marker == null ? "" : marker; meta = meta == null ? "" : meta; text = text == null ? "" : text;
            spans = spans == null || spans.isEmpty() ? List.of() : List.copyOf(spans);
            children = children == null || children.isEmpty() ? List.of() : List.copyOf(children);
        }
    }

    private NativeMarkdownListHelper() {}

    private static MdBlock blk(BlockKind k, int lv, int ind, String mk, String meta, String txt, boolean f, List<InlineSpan> sp) {
        return new MdBlock(k, lv, ind, mk, meta, txt, f, sp, null, List.of());
    }

    /** 按目标字节数（默认 24KiB）切分大 Markdown，严格避开围栏代码块、&lt;details&gt; 与 GFM 表格内部断点。 */
    public static List<String> splitChunks(String md) { return splitChunks(md, DEFAULT_CHUNK_BYTES); }

    public static List<String> splitChunks(String md, int targetChunkBytes) {
        if (md == null || md.isEmpty()) return List.of();
        int cap = Math.max(512, targetChunkBytes), curBytes = 0, detailsDepth = 0;
        String[] lines = MarkdownLineRules.splitLines(md);
        List<String> chunks = new ArrayList<>(); StringBuilder cur = new StringBuilder(); String activeFence = null;
        boolean hasLine = false;
        for (String line : lines) {
            String trimmed = line.trim();
            int lineBytes = line.getBytes(StandardCharsets.UTF_8).length + 1;
            boolean safe = activeFence == null && detailsDepth == 0 && !looksLikeTable(trimmed)
                && (trimmed.isEmpty() || MarkdownLineRules.headingLevel(line) > 0 || curBytes >= cap * 2);
            if (hasLine && curBytes + lineBytes > cap && safe) { chunks.add(cur.toString()); cur.setLength(0); curBytes = 0; hasLine = false; }
            if (hasLine) cur.append('\n');
            cur.append(line); curBytes += lineBytes; hasLine = true;
            if (activeFence != null) { if (MarkdownLineRules.isClosingFence(line, activeFence)) activeFence = null; }
            else {
                String f = MarkdownLineRules.matchFence(line);
                if (f != null) activeFence = f;
                else {
                    String low = trimmed.toLowerCase(Locale.ROOT);
                    detailsDepth = Math.max(0, detailsDepth + countDetailsOpen(low) - countDetailsClose(low));
                }
            }
        }
        if (hasLine) chunks.add(cur.toString());
        return chunks;
    }

    /** 为标题生成稳定 URL 锚点 slug（保留 CJK 与 ASCII 字母数字）。 */
    public static String slugify(String title) {
        if (title == null || title.isEmpty()) return "sec";
        StringBuilder sb = new StringBuilder(); boolean dash = false;
        for (int i = 0; i < title.length(); i++) {
            char c = Character.toLowerCase(title.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || MarkdownLineRules.isCjk(c)) { sb.append(c); dash = false; }
            else if (!dash && sb.length() > 0 && (Character.isWhitespace(c) || c == '-' || c == '_' || c == '/')) { sb.append('-'); dash = true; }
        }
        int len = sb.length(); while (len > 0 && sb.charAt(len - 1) == '-') len--;
        return len == 0 ? "sec" : sb.substring(0, len);
    }

    /** 纯 JVM 块级 Markdown 解析器（支持标题锚点/表格/任务项/Callout/围栏代码/折叠卡/图片/列表/引用）。 */
    public static List<MdBlock> parseBlocks(String md) {
        if (md == null || md.isEmpty()) return List.of();
        return parseLines(MarkdownLineRules.splitLines(md), new HashMap<>(), 0);
    }

    private static List<MdBlock> parseLines(String[] lines, Map<String, Integer> slugs, int recDepth) {
        List<MdBlock> out = new ArrayList<>(); StringBuilder para = new StringBuilder();
        int i = 0, tblSeq = 0;
        while (i < lines.length) {
            String line = lines[i], trimmed = line.trim();
            if (trimmed.isEmpty()) { flushPara(para, out); i++; continue; }
            String fence = MarkdownLineRules.matchFence(line);
            if (fence != null) {
                flushPara(para, out); String lang = MarkdownLineRules.fenceLang(line, fence);
                StringBuilder code = new StringBuilder(); i++;
                while (i < lines.length) {
                    String r = lines[i++]; if (MarkdownLineRules.isClosingFence(r, fence)) break;
                    if (code.length() > 0) code.append('\n'); code.append(r);
                }
                out.add(blk(BlockKind.CODE, 0, 0, "", lang, code.toString(), false, List.of())); continue;
            }
            if (recDepth < MAX_DEPTH && isDetailsOpen(trimmed)) {
                flushPara(para, out);
                String low = trimmed.toLowerCase(Locale.ROOT);
                int openGt = trimmed.indexOf('>');
                boolean openAttr = openGt > 0 && low.substring(0, openGt).contains("open");
                String summary = extractSummary(trimmed); StringBuilder inner = new StringBuilder();
                int nextD = low.indexOf("<details", 8), sIdx = openGt >= 0 ? low.indexOf("<summary", openGt + 1) : -1;
                int sEnd = (sIdx >= 0 && (nextD < 0 || sIdx < nextD)) ? low.indexOf("</summary>", sIdx) : -1;
                int bodyStart = sEnd >= 0 ? sEnd + 10 : (openGt >= 0 ? openGt + 1 : trimmed.length());
                int delta = countDetailsOpen(low) - countDetailsClose(low);
                if (delta <= 0) {
                    int dEnd = lastDetailsClose(trimmed);
                    if (bodyStart > 0 && bodyStart < dEnd) inner.append(trimmed, bodyStart, dEnd);
                    i++;
                } else {
                    if (bodyStart > 0 && bodyStart < trimmed.length()) { String tail = trimmed.substring(bodyStart).trim(); if (!tail.isEmpty()) inner.append(tail).append('\n'); }
                    int depth = delta; i++;
                    while (i < lines.length && depth > 0) {
                        String r = lines[i++], rt = r.trim(), rl = rt.toLowerCase(Locale.ROOT);
                        int opens = countDetailsOpen(rl), closes = countDetailsClose(rl);
                        if (opens > 0 || closes > 0) {
                            depth += opens - closes;
                            if (depth > 0) inner.append(r).append('\n');
                            else { int lc = lastDetailsClose(r); if (lc > 0 && !r.substring(0, lc).trim().isEmpty()) inner.append(r, 0, lc).append('\n'); }
                            continue;
                        }
                        if (depth == 1 && summary.isEmpty() && rl.startsWith("<summary")) {
                            StringBuilder sb = new StringBuilder(r);
                            while (!rl.contains("</summary>") && i < lines.length) { r = lines[i++]; sb.append(' ').append(r.trim()); rl = r.toLowerCase(Locale.ROOT); }
                            summary = stripSummary(sb.toString()); continue;
                        }
                        inner.append(r).append('\n');
                    }
                }
                out.add(new MdBlock(BlockKind.DETAILS, 0, 0, "", summary, "", openAttr, List.of(), null,
                    parseLines(inner.toString().split("\\n", -1), slugs, recDepth + 1))); continue;
            }
            if (MarkdownLineRules.isHorizontalRule(trimmed)) { flushPara(para, out); out.add(blk(BlockKind.DIVIDER, 0, 0, "", "", "", false, List.of())); i++; continue; }
            int hLv = MarkdownLineRules.headingLevel(line);
            if (hLv > 0) {
                flushPara(para, out); MarkdownInlineParser.ParsedInline in = MarkdownInlineParser.parseInline(MarkdownLineRules.stripHeadingText(line, hLv));
                if (!in.text().isEmpty()) {
                    String base = slugify(in.text()); int n = slugs.merge(base, 1, Integer::sum);
                    out.add(blk(BlockKind.HEADING, Math.min(4, hLv), 0, "", n == 1 ? base : base + "-" + n, in.text(), false, in.spans()));
                }
                i++; continue;
            }
            String[] img = matchImage(trimmed);
            if (img != null) { flushPara(para, out); out.add(blk(BlockKind.IMAGE, 0, 0, "", img[1], img[0], false, List.of())); i++; continue; }
            if (i + 1 < lines.length && looksLikeTable(trimmed) && isTableSep(lines[i + 1].trim())) {
                flushPara(para, out);
                List<String> headers = splitCells(trimmed), aligns = parseAligns(lines[i + 1].trim());
                List<List<String>> rows = new ArrayList<>(); i += 2;
                while (i < lines.length && looksLikeTable(lines[i].trim()) && !lines[i].trim().isEmpty()) rows.add(splitCells(lines[i++].trim()));
                out.add(new MdBlock(BlockKind.TABLE, 0, 0, "", "", "", false, List.of(),
                    new TableBlock("md-tbl-" + (++tblSeq), "", "assistant", headers, rows, aligns), List.of())); continue;
            }
            if (MarkdownLineRules.isQuoteLine(line)) {
                flushPara(para, out); List<String> qs = new ArrayList<>();
                while (i < lines.length && MarkdownLineRules.isQuoteLine(lines[i])) qs.add(MarkdownLineRules.stripQuotePrefix(lines[i++]));
                String callout = !qs.isEmpty() ? matchCallout(qs.get(0).trim()) : null;
                if (callout != null) {
                    String body = qs.size() > 1 ? String.join("\n", qs.subList(1, qs.size())).trim() : "";
                    MarkdownInlineParser.ParsedInline in = MarkdownInlineParser.parseInline(body);
                    out.add(blk(BlockKind.CALLOUT, 0, 0, "", callout, in.text(), false, in.spans()));
                } else {
                    MarkdownInlineParser.ParsedInline in = MarkdownInlineParser.parseInline(String.join("\n", qs).trim());
                    if (!in.text().isEmpty()) out.add(blk(BlockKind.QUOTE, 0, 0, "", "", in.text(), false, in.spans()));
                }
                continue;
            }
            ListMatch lm = matchList(line);
            if (lm != null) {
                flushPara(para, out); StringBuilder item = new StringBuilder(lm.body); i++;
                while (i < lines.length && isListCont(lines[i])) MarkdownLineRules.appendJoined(item, lines[i++].trim());
                MarkdownInlineParser.ParsedInline in = MarkdownInlineParser.parseInline(item.toString().trim());
                BlockKind k = lm.task ? BlockKind.TASK : (lm.ordered ? BlockKind.ORDERED : BlockKind.BULLET);
                out.add(blk(k, 0, lm.indent, lm.marker, "", in.text(), lm.checked, in.spans())); continue;
            }
            MarkdownLineRules.appendJoined(para, trimmed); i++;
        }
        flushPara(para, out); return List.copyOf(out);
    }

    /** 将 Markdown 文本直接渲染入容器并返回 HeadingAnchor 列表（供 Markdown 文档预览 / TOC 定位）。 */
    public static List<HeadingAnchor> renderInto(Context ctx, NativeTheme t, LinearLayout box, String md, Consumer<String> onLink) {
        return renderInto(ctx, t, box, md, onLink, null);
    }

    public static List<HeadingAnchor> renderInto(
        Context ctx, NativeTheme t, LinearLayout box, String md, Consumer<String> onLink, BiConsumer<ImageView, String> imageLoader
    ) { return renderBlocks(ctx, t, box, parseBlocks(md), onLink, imageLoader); }

    public static List<HeadingAnchor> renderBlocks(
        Context ctx, NativeTheme t, LinearLayout box, List<MdBlock> blocks, Consumer<String> onLink, BiConsumer<ImageView, String> imageLoader
    ) {
        List<HeadingAnchor> anchors = new ArrayList<>();
        if (ctx == null || t == null || box == null || blocks == null || blocks.isEmpty()) return anchors;
        int bodyLh = RichTextFormatter.computeLineHeightPx(t, t.bodySp, RichTextFormatter.cssLineHeightRatio(t.useSerif));
        int codeSeq = 0;
        for (int idx = 0; idx < blocks.size(); idx++) {
            MdBlock b = blocks.get(idx);
            switch (b.kind()) {
                case HEADING -> addHeading(ctx, t, box, b, idx == 0, onLink, anchors);
                case PARAGRAPH -> box.addView(buildRich(ctx, t, b.text(), b.spans(), t.bodySp, bodyLh, t.fg, t.readTypeface, onLink), PageShellKit.llp(MP, WC, 0, t.dp(4), 0, t.dp(7)));
                case BULLET, ORDERED -> addList(ctx, t, box, b, bodyLh, onLink);
                case TASK -> addTask(ctx, t, box, b, bodyLh, onLink);
                case QUOTE -> addQuote(ctx, t, box, b, bodyLh, onLink);
                case CALLOUT -> addCallout(ctx, t, box, b, bodyLh, onLink);
                case TABLE -> {
                    if (b.table() != null) {
                        TableBlockView tv = new TableBlockView(ctx, t);
                        tv.bind(b.table(), t, null, null);
                        box.addView(tv, PageShellKit.llp(MP, WC, 0, t.dp(8), 0, t.dp(8)));
                    }
                }
                case CODE -> addCode(ctx, t, box, b, ++codeSeq);
                case DETAILS -> addDetails(ctx, t, box, b, onLink, imageLoader, anchors);
                case IMAGE -> addImage(ctx, t, box, b, imageLoader);
                case DIVIDER -> { View v = new View(ctx); v.setBackgroundColor(t.divider); box.addView(v, PageShellKit.llp(MP, t.borderPx(1f), 0, t.dp(10), 0, t.dp(10))); }
            }
        }
        return anchors;
    }

    private static ParagraphTextView buildRich(
        Context ctx, NativeTheme t, String text, List<InlineSpan> spans, float cssSp, int lhPx, int col, Typeface tf, Consumer<String> onLink
    ) {
        ParagraphTextView tv = new ParagraphTextView(ctx); tv.applyTheme(t); tv.setIncludeFontPadding(false);
        tv.setTextColor(col); tv.setTypeface(tf, Typeface.NORMAL); tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.readSp(cssSp));
        ParagraphBindHelper.applyCssLineBase(tv); tv.setLetterSpacing(NativeFontLoader.readLetterSpacing(t.useSerif));
        RichTextFormatter.bindToView(tv, RichTextFormatter.format(text, spans, t, lhPx, t.useSerif), null, null, onLink);
        return tv;
    }

    private static void addHeading(Context ctx, NativeTheme t, LinearLayout parent, MdBlock b, boolean first, Consumer<String> onLink, List<HeadingAnchor> anchors) {
        float cssSp = UserBubbleHelper.textSizeSpForParagraph(t, "heading", b.level());
        ParagraphTextView tv = buildRich(ctx, t, b.text(), b.spans(), cssSp, RichTextFormatter.computeLineHeightPx(t, cssSp, 1.35f), t.fg, t.readBoldTypeface, onLink);
        parent.addView(tv, PageShellKit.llp(MP, WC, 0, t.dp(first ? 0 : (b.level() <= 2 ? 18 : 13)), 0, t.dp(b.level() <= 2 ? 7 : 5)));
        anchors.add(new HeadingAnchor(b.meta(), b.level(), b.text(), tv));
    }

    private static void addList(Context ctx, NativeTheme t, LinearLayout parent, MdBlock b, int bodyLh, Consumer<String> onLink) {
        LinearLayout row = new LinearLayout(ctx); row.setOrientation(LinearLayout.HORIZONTAL); row.setBaselineAligned(false); row.setGravity(Gravity.START);
        if (b.indent() > 0) row.setPaddingRelative(t.dp(b.indent() * 18), 0, 0, 0);
        TextView mv = new TextView(ctx); mv.setLayoutParams(new LinearLayout.LayoutParams(WC, WC));
        ParagraphBindHelper.bindMarker(mv, new ParagraphBindHelper.MarkerState(), t, "list", false, b.marker(), false, b.indent());
        ((LinearLayout.LayoutParams) mv.getLayoutParams()).setMarginEnd(t.dp(b.kind() == BlockKind.BULLET ? 9 : 7));
        row.addView(mv); row.addView(buildRich(ctx, t, b.text(), b.spans(), t.bodySp, bodyLh, t.fg, t.readTypeface, onLink), new LinearLayout.LayoutParams(0, WC, 1f));
        parent.addView(row, PageShellKit.llp(MP, WC, 0, t.dp(2), 0, t.dp(6)));
    }

    private static void addTask(Context ctx, NativeTheme t, LinearLayout parent, MdBlock b, int bodyLh, Consumer<String> onLink) {
        SkinRules r = t.tokens.rules; boolean checked = b.flag();
        LinearLayout row = new LinearLayout(ctx); row.setOrientation(LinearLayout.HORIZONTAL); row.setBaselineAligned(false);
        if (b.indent() > 0) row.setPaddingRelative(t.dp(b.indent() * 18), 0, 0, 0);
        ImageView box = PageShellKit.iconView(ctx); int sz = t.dp(16), pad = t.dp(2); box.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable(); bg.setCornerRadius(t.dpF(4f));
        if (checked) { bg.setColor(r.listMarkerColor(t.tokens, "task", false, true)); ThemeIcons.applyTo(box, "ic_check", t.tokens.onAccent); }
        else { bg.setColor(0); bg.setStroke(t.borderPx(1.5f), t.tokens.fg3Decor); }
        box.setBackground(bg); row.addView(box, PageShellKit.llp(sz, sz, 0, t.dp(3), t.dp(8), 0));
        row.addView(buildRich(ctx, t, b.text(), b.spans(), t.bodySp, bodyLh, checked ? t.fgSub : t.fg, t.readTypeface, onLink), new LinearLayout.LayoutParams(0, WC, 1f));
        parent.addView(row, PageShellKit.llp(MP, WC, 0, t.dp(2), 0, t.dp(6)));
    }

    private static void addQuote(Context ctx, NativeTheme t, LinearLayout parent, MdBlock b, int bodyLh, Consumer<String> onLink) {
        boolean card = t.tokens.rules.blockquoteHasCard();
        LinearLayout box = new LinearLayout(ctx); box.setOrientation(LinearLayout.HORIZONTAL);
        box.setPadding(card ? t.dp(12) : 0, card ? t.dp(9) : t.dp(3), card ? t.dp(12) : 0, card ? t.dp(9) : t.dp(3));
        if (card) { GradientDrawable bg = new GradientDrawable(); bg.setColor(t.quoteBg); bg.setCornerRadius(UserBubbleHelper.quoteCornerPx(t)); box.setBackground(bg); }
        View bar = new View(ctx);
        bar.setBackground(UserBubbleHelper.applyQuoteBarBackground(new GradientDrawable(), t, t.quoteBar));
        box.addView(bar, PageShellKit.llp(t.dp(3), MP, 0, 0, t.dp(10), 0));
        box.addView(buildRich(ctx, t, b.text(), b.spans(), t.bodySp, bodyLh, t.fgSub, t.readTypeface, onLink), new LinearLayout.LayoutParams(0, WC, 1f));
        parent.addView(box, PageShellKit.llp(MP, WC, 0, t.dp(6), 0, t.dp(8)));
    }

    private static void addCallout(Context ctx, NativeTheme t, LinearLayout parent, MdBlock b, int bodyLh, Consumer<String> onLink) {
        String kind = b.meta();
        int tone = switch (kind) { case "TIP" -> t.okColor; case "WARNING" -> t.warnColor; case "CAUTION" -> t.errColor; default -> t.accent; };
        LinearLayout box = new LinearLayout(ctx); box.setOrientation(LinearLayout.HORIZONTAL); box.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
        GradientDrawable bg = new GradientDrawable(); bg.setColor(ThemeTokens.withAlpha(tone, t.dark ? 0x22 : 0x16));
        bg.setCornerRadius(t.dpF(10f)); bg.setStroke(t.borderPx(1f), ThemeTokens.withAlpha(tone, 0x55));
        box.setBackground(bg);
        View bar = new View(ctx);
        bar.setBackground(UserBubbleHelper.applyQuoteBarBackground(new GradientDrawable(), t, tone));
        box.addView(bar, PageShellKit.llp(t.dp(3), MP, 0, 0, t.dp(10), 0));
        LinearLayout col = new LinearLayout(ctx); col.setOrientation(LinearLayout.VERTICAL);
        TextView head = PageShellKit.uiTv(ctx, t, 12f, true, tone); head.setText(kind); col.addView(head, new LinearLayout.LayoutParams(MP, WC));
        if (!b.text().isEmpty()) col.addView(buildRich(ctx, t, b.text(), b.spans(), t.bodySp, bodyLh, t.fg, t.readTypeface, onLink), PageShellKit.llp(MP, WC, 0, t.dp(4), 0, 0));
        box.addView(col, new LinearLayout.LayoutParams(0, WC, 1f)); parent.addView(box, PageShellKit.llp(MP, WC, 0, t.dp(6), 0, t.dp(8)));
    }

    private static void addCode(Context ctx, NativeTheme t, LinearLayout parent, MdBlock b, int seq) {
        int lines = 1; for (int i = 0; i < b.text().length(); i++) if (b.text().charAt(i) == '\n') lines++;
        CodeBlockView cv = new CodeBlockView(ctx, t);
        cv.bind(new CodeBlock("md-code-" + seq, "", "assistant", b.meta(), b.text(), List.of(), true, lines, false), t, 0, null, null, null);
        parent.addView(cv, PageShellKit.llp(MP, WC, 0, t.dp(6), 0, t.dp(8)));
    }

    private static void addDetails(
        Context ctx, NativeTheme t, LinearLayout parent, MdBlock b, Consumer<String> onLink, BiConsumer<ImageView, String> loader, List<HeadingAnchor> anchors
    ) {
        LinearLayout card = new LinearLayout(ctx); card.setOrientation(LinearLayout.VERTICAL); card.setClipChildren(false); card.setClipToPadding(false);
        PageShellKit.applyCardChrome(card, t, new GradientDrawable(), 13, 8);
        LinearLayout head = new LinearLayout(ctx); head.setOrientation(LinearLayout.HORIZONTAL); head.setGravity(Gravity.CENTER_VERTICAL);
        head.setClickable(true); head.setFocusable(true); head.setPadding(0, t.dp(4), 0, t.dp(4));
        ImageView chev = PageShellKit.iconView(ctx); head.addView(chev, PageShellKit.llp(t.dp(16), t.dp(16), 0, 0, t.dp(8), 0));
        TextView sum = PageShellKit.uiTv(ctx, t, 14f, true, t.fg); sum.setText(b.meta().isEmpty() ? NativeTheme.t("展开") : b.meta());
        head.addView(sum, new LinearLayout.LayoutParams(0, WC, 1f)); card.addView(head, new LinearLayout.LayoutParams(MP, WC));
        LinearLayout inner = new LinearLayout(ctx); inner.setOrientation(LinearLayout.VERTICAL); inner.setPadding(0, t.dp(6), 0, t.dp(2));
        anchors.addAll(renderBlocks(ctx, t, inner, b.children(), onLink, loader));
        boolean[] open = { b.flag() }; inner.setVisibility(open[0] ? View.VISIBLE : View.GONE);
        ThemeIcons.applyTo(chev, open[0] ? "ic_chev_down" : "ic_chev_right", t.fgSub);
        head.setOnClickListener(v -> { open[0] = !open[0]; inner.setVisibility(open[0] ? View.VISIBLE : View.GONE); ThemeIcons.applyTo(chev, open[0] ? "ic_chev_down" : "ic_chev_right", t.fgSub); });
        card.addView(inner, new LinearLayout.LayoutParams(MP, WC)); parent.addView(card, PageShellKit.llp(MP, WC, 0, t.dp(6), 0, t.dp(8)));
    }

    private static void addImage(Context ctx, NativeTheme t, LinearLayout parent, MdBlock b, BiConsumer<ImageView, String> loader) {
        LinearLayout wrap = new LinearLayout(ctx); wrap.setOrientation(LinearLayout.VERTICAL);
        ImageView iv = new ImageView(ctx); iv.setAdjustViewBounds(true); iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setMaxHeight(t.dp(420)); iv.setMinimumHeight(t.dp(72));
        GradientDrawable bg = new GradientDrawable(); bg.setColor(t.tokens.bg3);
        bg.setCornerRadius(t.dpF(10f)); bg.setStroke(t.borderPx(1f), t.border);
        iv.setBackground(bg); iv.setClipToOutline(true);
        if (!b.text().isEmpty()) iv.setContentDescription(b.text());
        if (loader != null) loader.accept(iv, b.meta());
        else { int p = t.dp(20); iv.setPadding(p, p, p, p); ThemeIcons.applyTo(iv, "ic_tool_img", t.fgMuted); }
        wrap.addView(iv, new LinearLayout.LayoutParams(MP, WC));
        if (!b.text().isEmpty()) {
            TextView cap = PageShellKit.uiTv(ctx, t, 12f, false, t.tokens.fg3Decor); cap.setText(b.text()); cap.setGravity(Gravity.CENTER_HORIZONTAL);
            wrap.addView(cap, PageShellKit.llp(MP, WC, 0, t.dp(4), 0, 0));
        }
        parent.addView(wrap, PageShellKit.llp(MP, WC, 0, t.dp(6), 0, t.dp(8)));
    }

    private static void flushPara(StringBuilder para, List<MdBlock> out) {
        if (para.length() == 0) return;
        MarkdownInlineParser.ParsedInline in = MarkdownInlineParser.parseInline(para.toString().trim()); para.setLength(0);
        if (!in.text().isEmpty()) out.add(blk(BlockKind.PARAGRAPH, 0, 0, "", "", in.text(), false, in.spans()));
    }
    private static String matchCallout(String line) {
        if (!line.startsWith("[!") || !line.endsWith("]") || line.length() < 4) return null;
        return switch (line.substring(2, line.length() - 1).trim().toUpperCase(Locale.ROOT)) {
            case "NOTE", "TIP", "IMPORTANT", "WARNING", "CAUTION" -> line.substring(2, line.length() - 1).trim().toUpperCase(Locale.ROOT);
            default -> null;
        };
    }
    private static boolean isDetailsOpen(String t) { String l = t.toLowerCase(Locale.ROOT); return l.equals("<details>") || l.startsWith("<details ") || l.startsWith("<details>"); }
    private static int countDetailsOpen(String low) {
        int n = 0, idx = 0, len = low.length();
        while ((idx = low.indexOf("<details", idx)) >= 0) {
            int end = idx + 8;
            if (end < len && (low.charAt(end) == '>' || low.charAt(end) == ' ' || low.charAt(end) == '\t')) n++;
            idx = end;
        }
        return n;
    }
    private static int countDetailsClose(String low) { int n = 0, idx = 0; while ((idx = low.indexOf("</details>", idx)) >= 0) { n++; idx += 10; } return n; }
    private static int lastDetailsClose(String s) { for (int p = s.length() - 10; p >= 0; p--) if (s.regionMatches(true, p, "</details>", 0, 10)) return p; return -1; }
    private static String extractSummary(String line) {
        String l = line.toLowerCase(Locale.ROOT); int openGt = line.indexOf('>'), nextD = l.indexOf("<details", 8);
        int s = openGt >= 0 ? l.indexOf("<summary", openGt + 1) : -1, e = (s >= 0 && (nextD < 0 || s < nextD)) ? l.indexOf("</summary>", s) : -1;
        return (s >= 0 && e > s) ? stripSummary(line.substring(s, e + 10)) : "";
    }
    private static String stripSummary(String raw) {
        int gt = raw.indexOf('>'), end = raw.toLowerCase(Locale.ROOT).lastIndexOf("</summary>");
        return gt < 0 ? raw.trim() : raw.substring(gt + 1, end > gt ? end : raw.length()).trim();
    }
    private static String[] matchImage(String t) {
        if (!t.startsWith("![") || !t.endsWith(")")) return null;
        int mid = t.indexOf("]("); if (mid < 2 || mid + 2 >= t.length() - 1) return null;
        String alt = t.substring(2, mid).trim(), raw = t.substring(mid + 2, t.length() - 1).trim();
        int sp = raw.indexOf(' '); String url = sp > 0 ? raw.substring(0, sp).trim() : raw;
        return url.isEmpty() ? null : new String[] { alt, url };
    }
    private static boolean looksLikeTable(String t) { return t.indexOf('|') >= 0 && t.length() >= 2; }
    private static boolean isTableSep(String t) {
        if (t.indexOf('|') < 0 || t.indexOf('-') < 0) return false;
        List<String> cells = splitCells(t); if (cells.isEmpty()) return false;
        for (String c : cells) {
            String s = c.trim(); if (s.isEmpty()) return false;
            int st = s.startsWith(":") ? 1 : 0, en = s.endsWith(":") ? s.length() - 1 : s.length();
            if (en - st < 1) return false;
            for (int i = st; i < en; i++) if (s.charAt(i) != '-') return false;
        }
        return true;
    }
    private static List<String> splitCells(String line) {
        String s = line.trim(); if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.substring(0, s.length() - 1);
        List<String> out = new ArrayList<>(); StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '|') { cur.append('|'); i++; }
            else if (c == '|') { out.add(cur.toString().trim()); cur.setLength(0); } else cur.append(c);
        }
        out.add(cur.toString().trim()); return out;
    }
    private static List<String> parseAligns(String line) {
        List<String> out = new ArrayList<>();
        for (String c : splitCells(line)) { String s = c.trim(); boolean l = s.startsWith(":"), r = s.endsWith(":"); out.add(l && r ? "center" : (r ? "right" : "left")); }
        return out;
    }
    private record ListMatch(boolean ordered, boolean task, boolean checked, int indent, String marker, String body) {}
    private static ListMatch matchList(String line) {
        MarkdownLineRules.ListLine base = MarkdownLineRules.matchListItem(line);
        if (base == null) return null;
        if (!base.ordered()) {
            String rest = base.content();
            if (rest.length() >= 3 && rest.charAt(0) == '[' && rest.charAt(2) == ']'
                && (rest.charAt(1) == ' ' || rest.charAt(1) == 'x' || rest.charAt(1) == 'X')
                && (rest.length() == 3 || rest.charAt(3) == ' ' || rest.charAt(3) == '\t')) {
                return new ListMatch(false, true, rest.charAt(1) != ' ', base.indent(), "",
                    rest.length() > 3 ? rest.substring(4).trim() : "");
            }
        }
        return new ListMatch(base.ordered(), false, false, base.indent(), base.marker(), base.content());
    }
    private static boolean isListCont(String line) {
        String t = line.trim();
        return MarkdownLineRules.isBaseListContinuation(line) && !isDetailsOpen(t) && matchImage(t) == null;
    }
}
