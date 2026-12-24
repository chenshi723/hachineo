package ha.chi.neo;

import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** 本机无线调试 ADB 端口探测与 NSD 解析辅助（从 ShizukuSetup 拆出以控制根文件行数）。 */
final class ShizukuProbe {
    private ShizukuProbe() {}

    /**
     * 扫 127.0.0.1 上开着的端口，挑出无线调试的 adbd：发一个 ADB CNXN 包，它会回 STLS（要求升级 TLS）。
     * 优先扫 Android 无线调试临时端口段（32768..65535），使用守护线程并在超时后强制关闭活跃 Socket 解除阻塞。
     */
    static List<Integer> probeLocalAdb(int timeoutSeconds) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(64, r -> {
            Thread t = new Thread(r, "shz-adb-probe");
            t.setDaemon(true);
            return t;
        });
        List<Integer> hits = Collections.synchronizedList(new ArrayList<>());
        Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();
        final int totalPorts = 65535 - 1024 + 1;
        AtomicInteger next = new AtomicInteger(0);
        try {
            for (int t = 0; t < 64; t++) pool.execute(() -> {
                for (int idx; !Thread.currentThread().isInterrupted() && (idx = next.getAndIncrement()) < totalPorts; ) {
                    int p = idx < 32768 ? (32768 + idx) : (1024 + (idx - 32768));
                    if (p == Env.port() || p == 5037) continue;
                    Socket so = new Socket(Proxy.NO_PROXY);
                    activeSockets.add(so);
                    try (Socket s = so) {
                        s.connect(new InetSocketAddress("127.0.0.1", p), 200);
                        s.setSoTimeout(800);
                        s.getOutputStream().write(cnxn());
                        byte[] h = new byte[4];
                        InputStream in = s.getInputStream();
                        int off = 0;
                        while (off < 4) {
                            int n = in.read(h, off, 4 - off);
                            if (n < 0) break;
                            off += n;
                        }
                        if (off == 4 && h[0] == 'S' && h[1] == 'T' && h[2] == 'L' && h[3] == 'S') hits.add(p);
                    } catch (Exception ignored) { /* 未监听、超时关闭或非 adbd 端口跳过 */ }
                    finally { activeSockets.remove(so); }
                }
            });
            pool.shutdown();
            pool.awaitTermination(timeoutSeconds, TimeUnit.SECONDS);
            synchronized (hits) { return new ArrayList<>(hits); }
        } finally {
            pool.shutdownNow();
            for (Socket s : activeSockets) {
                try { s.close(); } catch (Exception ignored) { /* 强制解除超时后仍阻塞的 Socket.read/connect */ }
            }
            activeSockets.clear();
        }
    }

    /** ADB 协议的 CNXN 消息：24 字节头（小端）+ "host::\0" */
    private static byte[] cnxn() {
        byte[] body = "host::\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer b = ByteBuffer.allocate(24 + body.length).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = 0x4e584e43, sum = 0;
        for (byte x : body) sum += x & 0xff;
        b.putInt(cmd).putInt(0x01000001).putInt(256 * 1024).putInt(body.length).putInt(sum).putInt(cmd ^ 0xffffffff).put(body);
        return b.array();
    }

    /** resolveService 同一时间只能有一个在跑（否则 FAILURE_ALREADY_ACTIVE），所以串行 */
    @SuppressWarnings("deprecation")
    static synchronized NsdServiceInfo resolve(NsdManager nm, NsdServiceInfo s, Consumer<String> logger) {
        final NsdServiceInfo[] out = new NsdServiceInfo[1];
        CountDownLatch done = new CountDownLatch(1);
        try {
            nm.resolveService(s, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo i, int e) {
                    if (logger != null) logger.accept("resolve 失败 " + i.getServiceName() + " " + e);
                    done.countDown();
                }
                @Override public void onServiceResolved(NsdServiceInfo i) { out[0] = i; done.countDown(); }
            });
            done.await(5, TimeUnit.SECONDS);
        } catch (Exception e) { Log.w(ShizukuSetup.TAG, "resolve", e); }
        return out[0];
    }

    static Set<String> localAddrs() {
        Set<String> s = new HashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(ni.getInetAddresses())) s.add(a.getHostAddress());
            }
        } catch (Exception ignored) { /* 枚举网卡异常时退回空集 */ }
        return s;
    }
}
