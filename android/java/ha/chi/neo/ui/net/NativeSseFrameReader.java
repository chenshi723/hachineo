package ha.chi.neo.ui.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;

/**
 * 原生聊天 SSE 有界分块读帧器（纯 JVM 可测，B3-05 / B3-09）：
 * - 在追加字符之前检查单行与单帧字符上限，防止无换行巨行或无空行巨帧撑爆堆；
 * - 读取与投递前均校验 isStopped，确保取消后不向旧会话投递迟到帧；
 * - 兼容 UTF-8 BOM、CR/LF/CRLF、多行 data: 与 id: 字段；不限事件名白名单。
 */
public final class NativeSseFrameReader {
    public static final int DEFAULT_MAX_FRAME_CHARS = 8 * 1024 * 1024;
    public static final int MAX_ID_CHARS = 256;

    @FunctionalInterface
    public interface FrameReceiver {
        /** 返回 false 表示主动中止流（例如需要触发快照重同步）。 */
        boolean onFrame(String id, String dataJson);
    }

    private NativeSseFrameReader() {}

    public static void read(
        InputStream stream,
        int maxFrameChars,
        BooleanSupplier isStopped,
        FrameReceiver receiver
    ) throws IOException {
        int cap = maxFrameChars > 0 ? maxFrameChars : DEFAULT_MAX_FRAME_CHARS;
        InputStreamReader reader = new InputStreamReader(stream, StandardCharsets.UTF_8);
        char[] buf = new char[8192];
        StringBuilder line = new StringBuilder();
        StringBuilder data = new StringBuilder();
        String curId = null;
        boolean hasData = false;
        boolean first = true;
        boolean afterCr = false;
        int frameSize = 0;

        for (int n; !stopped(isStopped) && (n = reader.read(buf)) != -1; ) {
            for (int i = 0; i < n; i++) {
                if (stopped(isStopped)) return;
                char ch = buf[i];
                if (first) {
                    first = false;
                    if (ch == 0xfeff) continue;
                }
                if (afterCr && ch == '\n') {
                    afterCr = false;
                    continue;
                }
                afterCr = (ch == '\r');
                if (ch == '\r' || ch == '\n') {
                    if (line.length() == 0) {
                        if (hasData) {
                            if (stopped(isStopped)) return;
                            boolean cont = receiver.onFrame(curId, data.toString());
                            data.setLength(0);
                            hasData = false;
                            curId = null;
                            frameSize = 0;
                            if (!cont) return;
                        } else {
                            curId = null;
                            frameSize = 0;
                        }
                        continue;
                    }
                    if (++frameSize > cap) {
                        throw new IOException("SSE 帧超过大小上限（" + cap + " 字符）");
                    }
                    if (startsWith(line, "id:")) {
                        String trimmed = trimSlice(line, 3);
                        curId = trimmed.length() > MAX_ID_CHARS ? trimmed.substring(0, MAX_ID_CHARS) : trimmed;
                    } else if (startsWith(line, "data:")) {
                        if (hasData) {
                            if (++frameSize > cap) {
                                throw new IOException("SSE 帧超过大小上限（" + cap + " 字符）");
                            }
                            data.append('\n');
                        }
                        hasData = true;
                        appendTrimmed(data, line, 5);
                    }
                    line.setLength(0);
                } else {
                    if (++frameSize > cap) {
                        throw new IOException("SSE 帧超过大小上限（" + cap + " 字符）");
                    }
                    line.append(ch);
                }
            }
        }
        // 未以空行结尾的半帧直接丢弃，绝不投递半截 JSON
    }

    private static boolean stopped(BooleanSupplier isStopped) {
        return isStopped != null && isStopped.getAsBoolean();
    }

    private static boolean startsWith(StringBuilder sb, String prefix) {
        int len = prefix.length();
        if (sb.length() < len) return false;
        for (int i = 0; i < len; i++) {
            if (sb.charAt(i) != prefix.charAt(i)) return false;
        }
        return true;
    }

    private static String trimSlice(StringBuilder sb, int from) {
        int start = from, end = sb.length();
        while (start < end && sb.charAt(start) <= ' ') start++;
        while (end > start && sb.charAt(end - 1) <= ' ') end--;
        return sb.substring(start, end);
    }

    private static void appendTrimmed(StringBuilder dst, StringBuilder src, int from) {
        int start = from, end = src.length();
        while (start < end && src.charAt(start) <= ' ') start++;
        while (end > start && src.charAt(end - 1) <= ' ') end--;
        dst.append(src, start, end);
    }
}
