package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Markdown 表格块（供单 View Canvas TableBlockView 零 GC 绘制）。 */
public record TableBlock(
    String blockId,
    String msgId,
    String role,
    List<String> headers,
    List<List<String>> rows,
    List<String> alignments
) implements UiBlock {
    public TableBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        headers = headers == null ? List.of() : List.copyOf(headers);
        alignments = alignments == null ? List.of() : List.copyOf(alignments);
        if (rows == null) {
            rows = List.of();
        } else {
            List<List<String>> copy = new ArrayList<>(rows.size());
            for (List<String> r : rows) copy.add(r == null ? List.of() : List.copyOf(r));
            rows = Collections.unmodifiableList(copy);
        }
    }

    @Override public String blockType() { return "table"; }

    @Override
    public String fallbackPlainText() {
        StringBuilder sb = new StringBuilder();
        if (!headers.isEmpty()) sb.append(String.join(" | ", headers));
        for (List<String> r : rows) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(String.join(" | ", r));
        }
        return sb.toString();
    }
}
