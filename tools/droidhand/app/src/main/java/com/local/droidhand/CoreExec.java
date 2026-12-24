package com.local.droidhand;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * 核心子进程执行与输出裁剪工具（R-136）：
 * 供 {@link CoreLaunch}、{@link CoreInput} 及 {@link VsCore} 共享，
 * 避免反射与命令兜底逻辑各自复制进程读取与超时销毁。
 */
final class CoreExec {

    private static final int MAX_OUTPUT_BYTES = 16384;

    interface Runner {
        ExecResult exec(long timeoutMs, String... argv) throws Exception;
    }

    static final Runner SYSTEM_RUNNER = CoreExec::exec;

    static final class ExecResult {
        final int exit;
        final String output;

        ExecResult(int exit, String output) {
            this.exit = exit;
            this.output = output == null ? "" : output;
        }
    }

    private CoreExec() {
    }

    static ExecResult exec(long timeoutMs, String... argv) throws Exception {
        Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread readerThread = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] buffer = new byte[2048];
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    synchronized (output) {
                        if (output.size() < MAX_OUTPUT_BYTES) {
                            output.write(buffer, 0, Math.min(n, MAX_OUTPUT_BYTES - output.size()));
                        }
                    }
                }
            } catch (IOException ignored) {
                // 子进程流关闭或超时强杀时忽略读取尾错
            }
        }, "droidhand-vscreen-exec");
        readerThread.setDaemon(true);
        readerThread.start();
        boolean ended = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!ended) {
            process.destroy();
            process.destroyForcibly();
        }
        readerThread.join(400L);
        String text;
        synchronized (output) {
            text = new String(output.toByteArray(), StandardCharsets.UTF_8).trim();
        }
        return new ExecResult(ended ? process.exitValue() : -1, text);
    }

    static String trim(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
