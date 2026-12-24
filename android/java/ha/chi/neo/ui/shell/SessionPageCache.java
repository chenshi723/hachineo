package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.model.NativeSessionPage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 近期访问会话尾页内存 LRU 缓存（纯 JVM 零 Android 依赖）：
 * - 切回近期访问过的会话时 0 帧直出历史尾页，消除切会话白屏闪烁；
 * - 随后后台静默刷新并与当前状态原子对齐（保留已上滑历史页）。
 */
public final class SessionPageCache {
    public static final int DEFAULT_CAPACITY = 20;

    private final int maxEntries;
    private final LinkedHashMap<String, NativeSessionPage> map;

    public SessionPageCache() {
        this(DEFAULT_CAPACITY);
    }

    public SessionPageCache(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
        this.map = new LinkedHashMap<>(this.maxEntries, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, NativeSessionPage> eldest) {
                return size() > SessionPageCache.this.maxEntries;
            }
        };
    }

    public synchronized NativeSessionPage get(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return null;
        return map.get(sessionId);
    }

    public synchronized void put(String sessionId, NativeSessionPage page) {
        if (sessionId == null || sessionId.isEmpty() || page == null) return;
        map.put(sessionId, page);
    }

    public synchronized void invalidate(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return;
        map.remove(sessionId);
    }

    public synchronized void clear() {
        map.clear();
    }

    public synchronized int size() {
        return map.size();
    }
}
