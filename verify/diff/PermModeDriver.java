import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.PermModeScopeTracker;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class PermModeDriver {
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

    static LiveStatusModels.ActiveRunInfo mkRun(String id, String sid, String pm) {
        return new LiveStatusModels.ActiveRunInfo(id, "", sid, "", "", "", 0L, false, false, pm, List.of(), List.of());
    }

    static List<LiveStatusModels.ActiveRunInfo> parseRuns(String spec) {
        List<LiveStatusModels.ActiveRunInfo> out = new ArrayList<>();
        if (spec.isEmpty() || spec.equals("EMPTY")) return out;
        for (String item : spec.split(";", -1)) {
            if (item.isEmpty()) continue;
            String[] f = item.split(",", -1);
            if (f.length == 3) {
                out.add(mkRun(unesc(f[0]), unesc(f[1]), unesc(f[2])));
            }
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("Usage: PermModeDriver <inPath> <outPath>");
            System.exit(1);
        }
        PermModeScopeTracker tr = new PermModeScopeTracker();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(args[0]), StandardCharsets.UTF_8));
             BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(args[1]), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] p = line.split("\t", -1);
                switch (p[0]) {
                    case "RESET" -> tr = new PermModeScopeTracker();
                    case "APPLY_GLOBAL" -> tr.applyGlobal(unesc(p[1]));
                    case "LOCAL_GLOBAL" -> tr.onLocalGlobalModeChanged(unesc(p[1]));
                    case "SNAP_STATE" -> tr.onSnapshotState(unesc(p[1]));
                    case "SNAP_HELLO" -> tr.onSnapshotHello(p[1].equals("1"), unesc(p[2]));
                    case "SESSION_GONE" -> tr.onSessionGone(unesc(p[1]));
                    case "RUN_ENDED" -> tr.onRunEnded(unesc(p[1]), unesc(p[2]));
                    case "PERM_EVENT" -> {
                        var ev = new NativeStreamEvent.PermModeChanged(unesc(p[1]), unesc(p[2]), unesc(p[3]));
                        boolean r = tr.onPermModeEvent(ev, unesc(p[4]), unesc(p[5]), unesc(p[6]));
                        bw.write(r ? "true\n" : "false\n");
                    }
                    case "SYNC_RUNS" -> tr.syncFromRuns(parseRuns(p[1]));
                    case "Q_GLOBAL" -> bw.write(esc(tr.globalMode()) + "\n");
                    case "Q_EFF" -> bw.write(esc(tr.effectiveMode(unesc(p[1]), unesc(p[2]))) + "\n");
                    case "Q_EFF_RUN" -> {
                        LiveStatusModels.ActiveRunInfo ar = p[2].equals("1")
                            ? mkRun(unesc(p[3]), unesc(p[4]), unesc(p[5]))
                            : null;
                        String trk = p[6].equals("NULL") ? null : unesc(p[6]);
                        bw.write(esc(tr.effectiveModeForRun(unesc(p[1]), ar, trk)) + "\n");
                    }
                    default -> bw.write("ERR_CMD:" + line + "\n");
                }
            }
        }
    }
}
