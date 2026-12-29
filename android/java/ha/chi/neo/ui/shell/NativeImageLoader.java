package ha.chi.neo.ui.shell;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.chat.contract.ImageFetcher;
import ha.chi.neo.ui.net.NativeChatClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 144Hz 异步降采样图片加载器（实现 ui/chat/contract/ImageFetcher）：
 * - 后台双遍 BitmapFactory.Options inSampleSize 降采样 + 等比缩放到展示框尺寸，绝不在主线程解码；
 * - 32~64 MB 动态有界 LruCache + 同步 peekCached + 同 key 并发请求去重，快速上下甩动零灰底闪屏与重复 IO。
 */
public final class NativeImageLoader implements ImageFetcher {
    private static final int MAX_IMAGE_BYTES = 12 * 1024 * 1024;
    private static final int MAX_LOCAL_IMAGE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_EXT_REDIRECTS = 4;
    public static final String ERR_EXT_IMG_BLOCKED = "__EXT_IMG_CONFIRM__:";
    public static int maxImageBytes(boolean isRemoteUrl) { return isRemoteUrl ? MAX_IMAGE_BYTES : MAX_LOCAL_IMAGE_BYTES; }

    private volatile boolean extImgAuto;
    private final Set<String> allowedExternalUrls = Collections.synchronizedSet(new HashSet<>());

    private final Context appCtx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = new ThreadPoolExecutor(
        2, 2, 0L, TimeUnit.MILLISECONDS,
        new LinkedBlockingDeque<Runnable>() {
            @Override public boolean offer(Runnable r) { return offerFirst(r); }
        },
        r -> {
            Thread t = new Thread(r, "native-img-decode");
            t.setDaemon(true);
            return t;
        }
    );
    private final Object inFlightLock = new Object();
    private final Map<String, List<Callback>> inFlight = new HashMap<>();
    private final LruCache<String, Bitmap> cache = new LruCache<>(
        computeCacheBudgetBytes(Runtime.getRuntime().maxMemory())
    ) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value == null ? 0 : value.getAllocationByteCount();
        }
    };
    private volatile boolean closed;

    public NativeImageLoader(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
    }

    public static int computeCacheBudgetBytes(long maxHeapBytes) {
        long sixth = maxHeapBytes > 0 ? (maxHeapBytes / 6L) : (32L * 1024L * 1024L);
        return (int) Math.max(32L * 1024L * 1024L, Math.min(64L * 1024L * 1024L, sixth));
    }

    @Override
    public Bitmap peekCached(String path, String url, int reqWidthPx, int reqHeightPx) {
        if (closed) return null;
        String key = buildCacheKey(path, url, reqWidthPx, reqHeightPx);
        if (key.isEmpty()) return null;
        Bitmap cached = cache.get(key);
        return (cached != null && !cached.isRecycled()) ? cached : null;
    }

    public void setExtImgAuto(boolean auto) { this.extImgAuto = auto; }
    public boolean isExtImgAuto() { return extImgAuto; }
    public void allowExternalUrl(String url) { if (url != null && !url.isEmpty()) allowedExternalUrls.add(url); }

    public static boolean isExtImgAuto(String prefValue) {
        return "auto".equals(prefValue);
    }

    public static boolean isSafeExternalImageUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return false;
        for (int i = 0; i < rawUrl.length(); i++) {
            char c = rawUrl.charAt(i);
            if (c <= 0x20 || c == 0x7f) return false;
        }
        URI uri;
        try { uri = new URI(rawUrl); }
        catch (Exception e) { return false; }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) return false;
        if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) return false;
        String host = uri.getHost();
        if (host == null || host.isEmpty()) return false;
        String bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        while (bare.endsWith(".")) bare = bare.substring(0, bare.length() - 1);
        if (bare.isEmpty()) return false;
        String lower = bare.toLowerCase(Locale.ROOT);
        if (lower.equals("localhost") || lower.endsWith(".localhost") || lower.endsWith(".local")) return false;
        if (isUnsafeIpLiteral(bare)) return false;
        try {
            android.net.Uri.parse("https://a.invalid");
            if (NativeHostBridge.isGatewayUrl(rawUrl)) return false;
        } catch (RuntimeException e) {
            if (!"Stub!".equals(e.getMessage())) return false;
        } catch (Throwable ignored) { /* 桩环境网关未初始化时继续检查 */ }
        return true;
    }

    private static boolean isUnsafeIpLiteral(String bare) {
        if (bare.indexOf(':') >= 0) {
            try { return isUnsafeAddress(InetAddress.getByName(bare)); }
            catch (Exception e) { return true; }
        }
        String[] parts = bare.split("\\.", -1);
        if (!isNumericIpAlias(parts)) return false;
        if (parts.length != 4) return true;
        int[] oct = new int[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (!p.matches("^(?:0|[1-9][0-9]{0,2})$")) return true;
            int v = Integer.parseInt(p);
            if (v > 255) return true;
            oct[i] = v;
        }
        return isUnsafeIpv4Bytes((byte) oct[0], (byte) oct[1]);
    }

    private static boolean isNumericIpAlias(String[] parts) {
        if (parts.length == 0) return true;
        for (String p : parts) if (!p.matches("^(?:0[xX][0-9a-fA-F]+|[0-9]+)$")) return false;
        return true;
    }

    private static boolean isUnsafeAddress(InetAddress addr) {
        if (addr == null || addr.isAnyLocalAddress() || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress() || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (addr instanceof Inet4Address && b.length == 4) return isUnsafeIpv4Bytes(b[0], b[1]);
        if (b.length == 16) {
            if ((b[0] & 0xFE) == 0xFC) return true; // IPv6 ULA fc00::/7
            if (b[0] == 0 && b[1] == 0x64 && b[2] == (byte) 0xFF && b[3] == (byte) 0x9B) return true; // NAT64 64:ff9b::/32
            if ((b[0] | b[1] | b[2] | b[3] | b[4] | b[5] | b[6] | b[7]) == 0) {
                if ((b[8] | b[9] | b[10] | b[11]) == 0) return true; // IPv4-compatible ::/96
                if (b[8] == -1 && b[9] == -1 && b[10] == 0 && b[11] == 0) return true; // SIIT ::ffff:0:0/96
                if (b[8] == 0 && b[9] == 0 && b[10] == -1 && b[11] == -1) return isUnsafeIpv4Bytes(b[12], b[13]);
            }
        }
        return false;
    }

    private static boolean isUnsafeIpv4Bytes(byte b0, byte b1) {
        int a = b0 & 0xFF, b = b1 & 0xFF;
        return a == 0 || a == 10 || a == 127 || (a == 100 && b >= 64 && b <= 127)
            || (a == 169 && b == 254) || (a == 172 && b >= 16 && b <= 31)
            || (a == 192 && b == 168) || a >= 224;
    }

    private static String safeHostOf(String url) {
        try {
            String h = new URI(url).getHost();
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public void loadImage(String path, String url, int reqWidthPx, int reqHeightPx, Callback callback) {
        if (callback == null || closed) return;
        final String cleanPath = path == null ? "" : path;
        final String cleanUrl = url == null ? "" : url;
        String src = !cleanPath.isEmpty() ? cleanPath : cleanUrl;
        if (src.isEmpty()) {
            callback.onError(NativeHostBridge.t("空图片路径"));
            return;
        }
        if (cleanPath.isEmpty()) {
            if (!isSafeExternalImageUrl(cleanUrl)) {
                callback.onError(NativeHostBridge.t("已拦截不安全的外链图片"));
                return;
            }
            if (!extImgAuto && !allowedExternalUrls.contains(cleanUrl)) {
                callback.onError(ERR_EXT_IMG_BLOCKED + safeHostOf(cleanUrl));
                return;
            }
        }
        int rw = Math.max(120, reqWidthPx);
        int rh = Math.max(120, reqHeightPx);
        String key = src + "@" + rw + "x" + rh;
        Bitmap cached = cache.get(key);
        if (cached != null && !cached.isRecycled()) {
            callback.onLoaded(cached);
            return;
        }

        Bitmap fastHit = null;
        synchronized (inFlightLock) {
            if (closed) return;
            Bitmap doubleChecked = cache.get(key);
            if (doubleChecked != null && !doubleChecked.isRecycled()) {
                fastHit = doubleChecked;
            } else {
                List<Callback> existing = inFlight.get(key);
                if (existing != null) {
                    existing.add(callback);
                    return;
                }
                List<Callback> waiters = new ArrayList<>(2);
                waiters.add(callback);
                inFlight.put(key, waiters);
            }
        }
        if (fastHit != null) {
            callback.onLoaded(fastHit);
            return;
        }

        try {
            pool.execute(() -> runLoadTask(key, cleanPath, cleanUrl, rw, rh));
        } catch (RejectedExecutionException rej) {
            List<Callback> dropped;
            synchronized (inFlightLock) {
                dropped = inFlight.remove(key);
            }
            if (!closed && dropped != null && !dropped.isEmpty()) {
                ui.post(() -> {
                    if (closed) return;
                    for (Callback cb : dropped) cb.onError(NativeHostBridge.t("图片加载已取消"));
                });
            }
        }
    }

    private void runLoadTask(String key, String path, String url, int rw, int rh) {
        if (closed) { synchronized (inFlightLock) { inFlight.remove(key); } return; }
        Bitmap resultBmp = null;
        String errMsg = null;
        NativeChatClient.BytesResult res = !path.isEmpty()
            ? NativeChatClient.fetchLocalImage(appCtx, path, MAX_LOCAL_IMAGE_BYTES)
            : fetchExternalImageBytes(url);
        if (!res.ok() || res.data() == null || res.data().length == 0) {
            errMsg = res.error() == null ? NativeHostBridge.t("读取失败") : res.error();
        } else {
            String[] errOut = new String[1];
            resultBmp = decodeSampled(res.data(), rw, rh, errOut);
            if (resultBmp == null) {
                errMsg = errOut[0] != null ? errOut[0] : NativeHostBridge.t("不支持的图片格式");
            }
        }

        List<Callback> waiters;
        synchronized (inFlightLock) {
            if (resultBmp != null && !resultBmp.isRecycled()) {
                if (!closed) {
                    cache.put(key, resultBmp);
                } else {
                    resultBmp.recycle();
                    resultBmp = null;
                }
            }
            waiters = inFlight.remove(key);
        }
        if (closed || waiters == null || waiters.isEmpty()) return;

        final Bitmap finalBmp = resultBmp;
        final String finalErr = errMsg != null ? errMsg : NativeHostBridge.t("解码失败");
        ui.post(() -> {
            if (closed) return;
            for (Callback cb : waiters) {
                if (finalBmp != null) {
                    cb.onLoaded(finalBmp);
                } else {
                    cb.onError(finalErr);
                }
            }
        });
    }

    public void destroy() {
        closed = true;
        synchronized (inFlightLock) { inFlight.clear(); }
        pool.shutdownNow();
        cache.evictAll();
    }

    private static NativeChatClient.BytesResult fetchExternalImageBytes(String initialUrl) {
        String cur = initialUrl;
        for (int hop = 0; hop <= MAX_EXT_REDIRECTS; hop++) {
            if (!isSafeExternalImageUrl(cur)) {
                return new NativeChatClient.BytesResult(false, null, 403, NativeHostBridge.t("已拦截不安全的外链图片"));
            }
            HttpURLConnection conn = null;
            try {
                URI uri = new URI(cur);
                InetAddress[] resolved = InetAddress.getAllByName(uri.getHost());
                if (resolved == null || resolved.length == 0) {
                    return new NativeChatClient.BytesResult(false, null, 0, NativeHostBridge.t("域名解析失败"));
                }
                for (InetAddress a : resolved) {
                    if (isUnsafeAddress(a)) return new NativeChatClient.BytesResult(false, null, 403, NativeHostBridge.t("已拦截私网地址"));
                }
                conn = (HttpURLConnection) new URL(cur).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(12000);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) return new NativeChatClient.BytesResult(false, null, code, NativeHostBridge.t("重定向地址为空"));
                    cur = uri.resolve(loc).toString();
                    continue;
                }
                if (code != 200) return new NativeChatClient.BytesResult(false, null, code, "HTTP " + code);
                if (conn.getContentLengthLong() > MAX_IMAGE_BYTES) {
                    return new NativeChatClient.BytesResult(false, null, 413, NativeHostBridge.t("图片体积超过 12 MB 上限"));
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int total = 0;
                try (InputStream in = conn.getInputStream()) {
                    for (int n; (n = in.read(buf)) > 0; ) {
                        total += n;
                        if (total > MAX_IMAGE_BYTES) return new NativeChatClient.BytesResult(false, null, 413, NativeHostBridge.t("图片体积超过 12 MB 上限"));
                        out.write(buf, 0, n);
                    }
                }
                return new NativeChatClient.BytesResult(true, out.toByteArray(), 200, null);
            } catch (IOException e) {
                return new NativeChatClient.BytesResult(false, null, 0, e.getMessage() == null ? NativeHostBridge.t("读取失败") : e.getMessage());
            } catch (Exception e) {
                return new NativeChatClient.BytesResult(false, null, 0, NativeHostBridge.t("无效的外链地址"));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return new NativeChatClient.BytesResult(false, null, 310, NativeHostBridge.t("外链重定向次数过多"));
    }

    public static Bitmap.Config preferredBitmapConfig() {
        return Bitmap.Config.ARGB_8888;
    }

    public static int[] computeScaledDimensions(int outW, int outH, int reqW, int reqH) {
        if (outW <= 0 || outH <= 0 || reqW <= 0 || reqH <= 0) {
            return new int[] { Math.max(1, outW), Math.max(1, outH) };
        }
        if (outW <= reqW && outH <= reqH) {
            return new int[] { outW, outH };
        }
        float scale = Math.min((float) reqW / (float) outW, (float) reqH / (float) outH);
        return new int[] {
            Math.max(1, Math.round(outW * scale)),
            Math.max(1, Math.round(outH * scale))
        };
    }

    public static int computeFitSampleSize(int outW, int outH, int targetW, int targetH) {
        if (outW <= 0 || outH <= 0 || targetW <= 0 || targetH <= 0) return 1;
        int sample = 1;
        int halfW = outW / 2;
        int halfH = outH / 2;
        while ((halfW / sample) >= targetW && (halfH / sample) >= targetH) {
            sample *= 2;
        }
        return Math.max(1, sample);
    }

    private static String buildCacheKey(String path, String url, int reqWidthPx, int reqHeightPx) {
        String src = path != null && !path.isEmpty() ? path : (url == null ? "" : url);
        if (src.isEmpty()) return "";
        int rw = Math.max(120, reqWidthPx);
        int rh = Math.max(120, reqHeightPx);
        return src + "@" + rw + "x" + rh;
    }

    private static Bitmap decodeSampled(byte[] data, int reqW, int reqH, String[] errOut) {
        try {
            Bitmap dec28 = NativeHostBridge.decodeBitmapBytes(data, reqW, reqH, preferredBitmapConfig() == Bitmap.Config.RGB_565);
            if (dec28 != null) return dec28;
        } catch (IllegalArgumentException oversized) {
            if (errOut != null && errOut.length > 0) errOut[0] = NativeHostBridge.t("图片尺寸超出上限"); return null;
        } catch (OutOfMemoryError oom) {
            if (errOut != null && errOut.length > 0) errOut[0] = NativeHostBridge.t("图片内存不足"); return null;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
        if (opts.outWidth > 32768 || opts.outHeight > 32768 || (long) opts.outWidth * (long) opts.outHeight > 120_000_000L) {
            if (errOut != null && errOut.length > 0) errOut[0] = NativeHostBridge.t("图片尺寸超出上限"); return null;
        }
        int[] target = computeScaledDimensions(opts.outWidth, opts.outHeight, reqW, reqH);
        int targetW = target[0], targetH = target[1];
        BitmapFactory.Options dec = new BitmapFactory.Options();
        dec.inSampleSize = computeFitSampleSize(opts.outWidth, opts.outHeight, targetW, targetH);
        dec.inPreferredConfig = preferredBitmapConfig();
        Bitmap bmp;
        try {
            bmp = BitmapFactory.decodeByteArray(data, 0, data.length, dec);
        } catch (OutOfMemoryError oom) {
            if (errOut != null && errOut.length > 0) errOut[0] = NativeHostBridge.t("图片内存不足");
            return null;
        }
        if (bmp == null) return null;
        int bw = bmp.getWidth(), bh = bmp.getHeight();
        boolean tooBig = (long) bw * bh > (long) targetW * targetH * 2L || bw > targetW * 1.35f || bh > targetH * 1.35f;
        if (tooBig) {
            int scaledW = Math.max(1, Math.min(targetW, bw)), scaledH = Math.max(1, Math.min(targetH, bh));
            if (scaledW < bw || scaledH < bh) {
                try {
                    Bitmap scaled = Bitmap.createScaledBitmap(bmp, scaledW, scaledH, true);
                    if (scaled != null && scaled != bmp) { bmp.recycle(); bmp = scaled; }
                } catch (OutOfMemoryError oom) {
                    bmp.recycle();
                    if (errOut != null && errOut.length > 0) errOut[0] = NativeHostBridge.t("图片内存不足");
                    return null;
                }
            }
        }
        return bmp;
    }
}
