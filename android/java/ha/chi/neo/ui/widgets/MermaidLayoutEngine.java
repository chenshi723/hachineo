package ha.chi.neo.ui.widgets;

import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;

import ha.chi.neo.ui.model.MermaidDiagram;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MermaidCanvasView 几何排版引擎（DAG 分层布局 + 重心排序 + 时序图列排版，零 WebView）。
 */
final class MermaidLayoutEngine {
    static final class NodeBox {
        final MermaidDiagram.Node node;
        final List<String> lines;
        float x, y, w, h;
        NodeBox(MermaidDiagram.Node node, List<String> lines, float w, float h) {
            this.node = node; this.lines = lines; this.w = w; this.h = h;
        }
        float cx() { return x + w * 0.5f; }
        float cy() { return y + h * 0.5f; }
    }

    static final class SgBox {
        final String title;
        final RectF rect;
        SgBox(String title, RectF rect) { this.title = title; this.rect = rect; }
    }

    static final class Result {
        final float contentW, contentH;
        final List<NodeBox> nodes;
        final Map<String, NodeBox> byId;
        final List<SgBox> subgraphs;
        final float[] seqColX;
        final float[] seqColW;
        final List<List<String>> seqPartLines;
        final float seqTopY, seqBotY, seqBoxH, seqRowStep;

        Result(float w, float h, List<NodeBox> nodes, Map<String, NodeBox> byId, List<SgBox> sgs,
               float[] colX, float[] colW, List<List<String>> partLines,
               float topY, float botY, float boxH, float rowStep) {
            this.contentW = Math.max(1f, w); this.contentH = Math.max(1f, h);
            this.nodes = nodes; this.byId = byId; this.subgraphs = sgs;
            this.seqColX = colX; this.seqColW = colW; this.seqPartLines = partLines;
            this.seqTopY = topY; this.seqBotY = botY; this.seqBoxH = boxH; this.seqRowStep = rowStep;
        }
    }

    private MermaidLayoutEngine() {}

    static Result compute(MermaidDiagram diag, NativeTheme theme, TextPaint textPaint, TextPaint labelPaint) {
        TextPaint lp = labelPaint != null ? labelPaint : textPaint;
        return diag.kind() == MermaidDiagram.Kind.SEQUENCE
            ? layoutSequence(diag, theme, textPaint, lp)
            : layoutFlowchart(diag, theme, textPaint, lp);
    }

    private static Result layoutFlowchart(
        MermaidDiagram diag, NativeTheme theme, TextPaint textPaint, TextPaint labelPaint
    ) {
        float d = theme.density;
        float maxTextW = 160f * d;
        float padX = 16f * d, padY = 10f * d;
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float lineH = (fm.descent - fm.ascent) * 1.15f;

        List<NodeBox> boxes = new ArrayList<>(diag.nodes().size());
        Map<String, NodeBox> byId = new HashMap<>();
        Map<String, Integer> orderIdx = new HashMap<>();
        for (int i = 0; i < diag.nodes().size(); i++) {
            MermaidDiagram.Node n = diag.nodes().get(i);
            List<String> lines = wrapLabel(n.label(), maxTextW, textPaint);
            float tw = 0f;
            for (String l : lines) tw = Math.max(tw, textPaint.measureText(l));
            float w = Math.max(64f * d, tw + padX * 2f);
            float h = Math.max(38f * d, lines.size() * lineH + padY * 2f);
            if (n.shape() == MermaidDiagram.Shape.DIAMOND) { w *= 1.42f; h *= 1.48f; }
            else if (n.shape() == MermaidDiagram.Shape.CIRCLE) { float s = Math.max(w, h); w = s; h = s; }
            NodeBox nb = new NodeBox(n, lines, w, h);
            boxes.add(nb);
            byId.put(n.id(), nb);
            orderIdx.put(n.id(), i);
        }

        Map<String, Integer> layer = new HashMap<>();
        for (MermaidDiagram.Node n : diag.nodes()) layer.put(n.id(), 0);
        int maxIter = Math.min(diag.nodes().size() + 2, 48);
        for (int iter = 0; iter < maxIter; iter++) {
            boolean changed = false;
            for (MermaidDiagram.Edge e : diag.edges()) {
                if (e.from().equals(e.to())) continue;
                Integer lf = layer.get(e.from()), lt = layer.get(e.to());
                if (lf != null && lt != null && lt < lf + 1 && lf + 1 < diag.nodes().size()) {
                    layer.put(e.to(), lf + 1);
                    changed = true;
                }
            }
            if (!changed) break;
        }

        int maxLayer = 0;
        for (int l : layer.values()) maxLayer = Math.max(maxLayer, l);
        List<List<NodeBox>> layers = new ArrayList<>(maxLayer + 1);
        for (int i = 0; i <= maxLayer; i++) layers.add(new ArrayList<>());
        for (NodeBox nb : boxes) layers.get(layer.getOrDefault(nb.node.id(), 0)).add(nb);

        Map<String, List<String>> parents = new HashMap<>();
        for (MermaidDiagram.Edge e : diag.edges()) {
            parents.computeIfAbsent(e.to(), k -> new ArrayList<>()).add(e.from());
        }
        Map<String, Integer> rankInLayer = new HashMap<>();
        for (int l = 0; l < layers.size(); l++) {
            List<NodeBox> row = layers.get(l);
            if (l > 0) {
                row.sort(Comparator.comparingDouble(nb -> {
                    List<String> ps = parents.get(nb.node.id());
                    if (ps == null || ps.isEmpty()) return orderIdx.getOrDefault(nb.node.id(), 0);
                    double sum = 0; int cnt = 0;
                    for (String p : ps) { Integer r = rankInLayer.get(p); if (r != null) { sum += r; cnt++; } }
                    return cnt > 0 ? sum / cnt : orderIdx.getOrDefault(nb.node.id(), 0);
                }));
            }
            for (int r = 0; r < row.size(); r++) rankInLayer.put(row.get(r).node.id(), r);
        }

        boolean reverse = diag.direction() == MermaidDiagram.Direction.BT || diag.direction() == MermaidDiagram.Direction.RL;
        if (reverse) Collections.reverse(layers);
        boolean horiz = diag.direction() == MermaidDiagram.Direction.LR || diag.direction() == MermaidDiagram.Direction.RL;

        Map<String, Integer> finalLayer = new HashMap<>();
        for (int l = 0; l < layers.size(); l++) {
            for (NodeBox nb : layers.get(l)) finalLayer.put(nb.node.id(), l);
        }

        float baseGapPrimary = horiz ? 50f * d : 44f * d;
        float gapCross = 26f * d, outerPad = 24f * d;
        float[] gapAfterLayer = new float[layers.size()];
        for (int l = 0; l < layers.size(); l++) gapAfterLayer[l] = baseGapPrimary;
        for (MermaidDiagram.Edge e : diag.edges()) {
            if (e.label().isEmpty() || e.from().equals(e.to())) continue;
            Integer lu = finalLayer.get(e.from()), lv = finalLayer.get(e.to());
            if (lu == null || lv == null) continue;
            int lo = Math.min(lu, lv), hi = Math.max(lu, lv);
            if (hi == lo + 1 && lo < gapAfterLayer.length) {
                String t = trimEdgeLabel(e.label());
                float need = horiz ? (labelPaint.measureText(t) + 38f * d) : 56f * d;
                gapAfterLayer[lo] = Math.max(gapAfterLayer[lo], need);
            }
        }

        float[] layerCrossSpan = new float[layers.size()];
        float[] layerPrimarySpan = new float[layers.size()];
        float maxCross = 0f;
        for (int l = 0; l < layers.size(); l++) {
            List<NodeBox> row = layers.get(l);
            float cross = 0f, prim = 0f;
            for (int i = 0; i < row.size(); i++) {
                NodeBox nb = row.get(i);
                if (i > 0) cross += gapCross;
                cross += horiz ? nb.h : nb.w;
                prim = Math.max(prim, horiz ? nb.w : nb.h);
            }
            layerCrossSpan[l] = cross;
            layerPrimarySpan[l] = prim;
            maxCross = Math.max(maxCross, cross);
        }

        float cursorP = outerPad;
        for (int l = 0; l < layers.size(); l++) {
            List<NodeBox> row = layers.get(l);
            float cursorC = outerPad + (maxCross - layerCrossSpan[l]) * 0.5f;
            for (NodeBox nb : row) {
                if (horiz) {
                    nb.x = cursorP + (layerPrimarySpan[l] - nb.w) * 0.5f;
                    nb.y = cursorC;
                    cursorC += nb.h + gapCross;
                } else {
                    nb.x = cursorC;
                    nb.y = cursorP + (layerPrimarySpan[l] - nb.h) * 0.5f;
                    cursorC += nb.w + gapCross;
                }
            }
            cursorP += layerPrimarySpan[l] + gapAfterLayer[l];
        }

        List<SgBox> sgBoxes = new ArrayList<>();
        for (MermaidDiagram.Subgraph sg : diag.subgraphs()) {
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (NodeBox nb : boxes) {
                if (sg.id().equals(nb.node.subgraphId())) {
                    minX = Math.min(minX, nb.x); minY = Math.min(minY, nb.y);
                    maxX = Math.max(maxX, nb.x + nb.w); maxY = Math.max(maxY, nb.y + nb.h);
                }
            }
            if (minX < maxX) {
                sgBoxes.add(new SgBox(sg.title(), new RectF(minX - 10f * d, minY - 24f * d, maxX + 10f * d, maxY + 10f * d)));
            }
        }

        float minX = outerPad, minY = outerPad, maxX = outerPad, maxY = outerPad;
        for (NodeBox nb : boxes) {
            minX = Math.min(minX, nb.x); minY = Math.min(minY, nb.y);
            maxX = Math.max(maxX, nb.x + nb.w); maxY = Math.max(maxY, nb.y + nb.h);
        }
        for (SgBox sg : sgBoxes) {
            minX = Math.min(minX, sg.rect.left); minY = Math.min(minY, sg.rect.top);
            maxX = Math.max(maxX, sg.rect.right); maxY = Math.max(maxY, sg.rect.bottom);
        }
        float shiftX = outerPad - minX, shiftY = outerPad - minY;
        if (Math.abs(shiftX) > 0.5f || Math.abs(shiftY) > 0.5f) {
            for (NodeBox nb : boxes) { nb.x += shiftX; nb.y += shiftY; }
            for (SgBox sg : sgBoxes) sg.rect.offset(shiftX, shiftY);
            maxX += shiftX; maxY += shiftY;
        }
        return new Result(maxX + outerPad, maxY + outerPad, boxes, byId, sgBoxes, null, null, List.of(), 0, 0, 0, 0);
    }

    private static Result layoutSequence(
        MermaidDiagram diag, NativeTheme theme, TextPaint textPaint, TextPaint labelPaint
    ) {
        float d = theme.density;
        int n = diag.participants().size();
        float[] colW = new float[n];
        float[] colX = new float[n];
        float[] colStep = new float[Math.max(0, n - 1)];
        List<List<String>> partLines = new ArrayList<>(n);
        float boxH = 38f * d, outerPad = 24f * d, minGap = 40f * d;
        for (int i = 0; i < n; i++) {
            String lbl = diag.participants().get(i).label();
            float tw = textPaint.measureText(lbl);
            colW[i] = Math.max(82f * d, Math.min(168f * d, tw + 28f * d));
            partLines.add(wrapLabel(lbl, colW[i] - 14f * d, textPaint));
        }
        for (int i = 0; i < n - 1; i++) {
            colStep[i] = (colW[i] + colW[i + 1]) * 0.5f + minGap;
        }
        float extraRight = 0f;
        for (MermaidDiagram.SeqMessage m : diag.messages()) {
            if (m.label().isEmpty()) continue;
            float lw = labelPaint.measureText(trimEdgeLabel(m.label())) + 42f * d;
            int lo = Math.min(m.fromIdx(), m.toIdx());
            int hi = Math.max(m.fromIdx(), m.toIdx());
            if (lo == hi) {
                if (hi == n - 1) extraRight = Math.max(extraRight, lw + 36f * d);
                continue;
            }
            int span = hi - lo;
            float perStep = lw / span;
            for (int i = lo; i < hi && i < colStep.length; i++) {
                colStep[i] = Math.max(colStep[i], perStep);
            }
        }
        colX[0] = outerPad + colW[0] * 0.5f;
        for (int i = 1; i < n; i++) {
            colX[i] = colX[i - 1] + colStep[i - 1];
        }
        float rightEdge = colX[n - 1] + colW[n - 1] * 0.5f + outerPad + extraRight;
        float rowStep = 46f * d;
        float topY = outerPad;
        float botY = topY + boxH + Math.max(1, diag.messages().size()) * rowStep + 22f * d;
        return new Result(rightEdge, botY + boxH + outerPad,
            List.of(), Map.of(), List.of(), colX, colW, partLines, topY, botY, boxH, rowStep);
    }

    static String trimEdgeLabel(String text) {
        if (text == null) return "";
        return text.length() > 28 ? text.substring(0, 27) + "…" : text;
    }

    static List<String> wrapLabel(String raw, float maxW, TextPaint textPaint) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String para : raw.split("\n")) {
            String t = para.trim();
            if (t.isEmpty()) continue;
            if (textPaint.measureText(t) <= maxW) { out.add(t); continue; }
            int start = 0;
            while (start < t.length() && out.size() < 4) {
                int cnt = textPaint.breakText(t, start, t.length(), true, maxW, null);
                if (cnt <= 0) cnt = 1;
                out.add(t.substring(start, start + cnt).trim());
                start += cnt;
            }
        }
        return out.isEmpty() ? List.of(raw) : out;
    }
}
