import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.PageWindowReducer;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.UiBlock;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class PageWindowDriver {
    static String unesc(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') {
                int semi = s.indexOf(';', i + 1);
                if (semi > i + 1) {
                    int cp = Integer.parseInt(s.substring(i + 1, semi), 16);
                    sb.appendCodePoint(cp);
                    i = semi;
                    continue;
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    static String esc(String s) {
        if (s == null) return "NULL";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '%' || cp < 32 || cp >= 127) {
                sb.append('%').append(Integer.toHexString(cp)).append(';');
            } else {
                sb.append((char) cp);
            }
        }
        return sb.toString();
    }

    static List<UiBlock> parseBlocks(String spec) {
        List<UiBlock> out = new ArrayList<>();
        if (spec.isEmpty() || spec.equals("EMPTY")) return out;
        for (String item : spec.split(";", -1)) {
            if (item.isEmpty()) continue;
            String[] f = item.split(",", -1);
            if (f.length == 2) {
                out.add(new ParagraphBlock(unesc(f[0]), unesc(f[1]), "assistant", "body", 0, 0, "", false, "", List.of()));
            }
        }
        return out;
    }

    static List<BlockReducer.PageSlice> parsePages(String spec) {
        List<BlockReducer.PageSlice> out = new ArrayList<>();
        if (spec.isEmpty() || spec.equals("EMPTY")) return out;
        for (String item : spec.split(";", -1)) {
            if (item.isEmpty()) continue;
            String[] f = item.split(",", -1);
            if (f.length == 2) {
                out.add(new BlockReducer.PageSlice(unesc(f[0]), Integer.parseInt(f[1])));
            }
        }
        return out;
    }

    static String fmtBlocks(List<UiBlock> bs) {
        if (bs.isEmpty()) return "EMPTY";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < bs.size(); i++) {
            if (i > 0) sb.append(';');
            sb.append(esc(bs.get(i).blockId())).append(',').append(esc(bs.get(i).msgId()));
        }
        return sb.toString();
    }

    static String fmtPages(List<BlockReducer.PageSlice> ps) {
        if (ps.isEmpty()) return "EMPTY";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ps.size(); i++) {
            if (i > 0) sb.append(';');
            sb.append(esc(ps.get(i).pageCursor())).append(',').append(ps.get(i).blockCount());
        }
        return sb.toString();
    }

    static String fmtBool(boolean b) { return b ? "1" : "0"; }

    static String fmtWindow(BlockReducer.PagedWindow w) {
        return fmtBlocks(w.blocks()) + "|"
            + fmtPages(w.pages()) + "|"
            + esc(w.oldestCursor()) + "|"
            + fmtBool(w.hasMoreOlder()) + "|"
            + w.droppedFromBottom();
    }

    static String fmtState(ChatState s) {
        return fmtBlocks(s.blocks()) + "|"
            + fmtPages(s.pages()) + "|"
            + esc(s.oldestCursor()) + "|"
            + fmtBool(s.hasMoreOlder()) + "|"
            + fmtBool(s.liveStreaming()) + "|"
            + s.blocksSeq() + "|"
            + s.droppedFromBottom() + "|"
            + esc(s.nextCursor()) + "|"
            + fmtBool(s.hasMoreNewer());
    }

    static ChatState mkState(String[] p) {
        return new ChatState(
            1L, "s1", "title", "", 1,
            parseBlocks(p[1]),
            parsePages(p[2]),
            Collections.emptyMap(),
            unesc(p[3]),
            p[4].equals("1"),
            false, false,
            p[5].equals("1"),
            true, "",
            Collections.emptySet(),
            Long.parseLong(p[6]),
            0L,
            Integer.parseInt(p[7]),
            ContextUsageState.EMPTY,
            0L, 0,
            unesc(p[8]),
            p[9].equals("1")
        );
    }

    static NativeSessionPage mkPage(String[] p) {
        return new NativeSessionPage(
            "s1", "title", "", 1,
            parseBlocks(p[10]),
            unesc(p[11]),
            p[12].equals("1"),
            0L,
            unesc(p[13]),
            Collections.emptyMap(),
            "", 0L, -1, 0L, 0,
            unesc(p[14]),
            p[15].equals("1"),
            false,
            List.of()
        );
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("Usage: PageWindowDriver <inPath> <outPath>");
            System.exit(1);
        }
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(args[0]), StandardCharsets.UTF_8));
             BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(args[1]), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] p = line.split("\t", -1);
                String res = switch (p[0]) {
                    case "TRIM_BOT" -> fmtWindow(PageWindowReducer.trimPagesFromBottom(
                        parseBlocks(p[1]), parsePages(p[2]), unesc(p[3]), p[4].equals("1"), Integer.parseInt(p[5])));
                    case "TRIM_TOP" -> fmtWindow(PageWindowReducer.trimPagesFromTop(
                        parseBlocks(p[1]), parsePages(p[2]), unesc(p[3]), p[4].equals("1"), Integer.parseInt(p[5])));
                    case "REFRESH" -> fmtState(PageWindowReducer.refreshTailPage(mkState(p), mkPage(p)));
                    case "APPEND" -> fmtState(PageWindowReducer.appendNewerPage(mkState(p), mkPage(p)));
                    default -> "ERR_CMD:" + line;
                };
                bw.write(res);
                bw.write('\n');
            }
        }
    }
}
