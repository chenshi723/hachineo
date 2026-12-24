package ha.chi.neo.ui.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Bounded framing for the existing PTY protocol. A complete event is delivered before EOF. */
public final class TerminalSseReader {
    // The gateway replay ring holds 256K UTF-16 units; JSON can escape each in six characters.
    private static final int MAX_FRAME = 6 * 256 * 1024 + 1024;

    @FunctionalInterface public interface Receiver {
        boolean receive(String event, String json) throws IOException;
    }

    private TerminalSseReader() {}

    public static void read(InputStream stream, Receiver receiver) throws IOException {
        var reader = new InputStreamReader(stream, StandardCharsets.UTF_8);
        char[] buffer = new char[8192];
        Frame frame = new Frame();
        boolean first = true, afterCr = false;
        for (int count; (count = reader.read(buffer)) != -1; ) {
            for (int i = 0; i < count; i++) {
                char ch = buffer[i];
                if (first) {
                    first = false;
                    if (ch == 0xfeff) continue;
                }
                if (afterCr && ch == '\n') { afterCr = false; continue; }
                afterCr = ch == '\r';
                if (ch == '\r' || ch == '\n') {
                    if (!frame.finishLine(receiver)) return;
                } else frame.append(ch);
            }
        }
        // Unterminated events are discarded, then the caller reconnects and asks for replay.
    }

    private static final class Frame {
        private final StringBuilder line = new StringBuilder(), data = new StringBuilder();
        private String event = "";
        private boolean hasData;
        private int size;

        void append(char ch) throws IOException {
            if (++size > MAX_FRAME) throw new IOException("Terminal event exceeds the replay limit");
            line.append(ch);
        }

        boolean finishLine(Receiver receiver) throws IOException {
            if (line.length() == 0) {
                boolean next = !hasData || !known() || receiver.receive(event, data.toString());
                event = "";
                size = 0;
                hasData = false;
                data.setLength(0);
                return next;
            }
            // Count line endings too, including empty data fields joined into one event.
            if (++size > MAX_FRAME) throw new IOException("Terminal event exceeds the replay limit");
            int colon = line.indexOf(":");
            int end = colon < 0 ? line.length() : colon;
            int start = colon < 0 ? end : colon + 1;
            if (start < line.length() && line.charAt(start) == ' ') start++;
            if (end == 5 && matches("event")) {
                event = line.length() - start <= 6 ? line.substring(start) : "";
            } else if (end == 4 && matches("data")) {
                if (hasData) data.append('\n');
                hasData = true;
                data.append(line, start, line.length());
            }
            line.setLength(0);
            return true;
        }

        private boolean matches(String field) {
            for (int i = 0; i < field.length(); i++) if (line.charAt(i) != field.charAt(i)) return false;
            return true;
        }

        private boolean known() { return "replay".equals(event) || "o".equals(event) || "exit".equals(event); }
    }
}
