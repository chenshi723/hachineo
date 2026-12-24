package ha.chi.neo.ui.shell;

/**
 * 纯 JVM 顶部加载胶囊延迟防抖与最小显示时长状态机：
 * - 本地快甩翻页（< SHOW_DELAY_MS = 280ms）彻底不显示加载胶囊，零闪动；
 * - 一旦显示加载胶囊，至少保持 MIN_VISIBLE_MS = 400ms 再消失，消除单帧频闪；
 * - 错误与空态立即穿透展示并重置加载计时器。
 */
public final class BannerDebounce {
    public static final int MODE_GONE = 0;
    public static final int MODE_ERROR = 1;
    public static final int MODE_LOADING_OLDER = 2;
    public static final int MODE_EMPTY = 3;

    public static final long SHOW_DELAY_MS = 280L;
    public static final long MIN_VISIBLE_MS = 400L;

    public record Decision(int visibleMode, long nextCheckDelayMs) {}

    private boolean loadingActive;
    private boolean loadingShown;
    private long loadingStartedAtMs;
    private long loadingShownAtMs;

    public Decision update(int rawMode, long nowMs) {
        if (rawMode == MODE_ERROR || rawMode == MODE_EMPTY) {
            loadingActive = false;
            loadingShown = false;
            return new Decision(rawMode, -1L);
        }

        if (rawMode == MODE_LOADING_OLDER) {
            if (!loadingActive) {
                loadingActive = true;
                loadingStartedAtMs = nowMs;
            }
            if (loadingShown) {
                return new Decision(MODE_LOADING_OLDER, -1L);
            }
            long elapsed = Math.max(0L, nowMs - loadingStartedAtMs);
            if (elapsed >= SHOW_DELAY_MS) {
                loadingShown = true;
                loadingShownAtMs = nowMs;
                return new Decision(MODE_LOADING_OLDER, -1L);
            }
            return new Decision(MODE_GONE, SHOW_DELAY_MS - elapsed);
        }

        loadingActive = false;
        if (!loadingShown) {
            return new Decision(MODE_GONE, -1L);
        }
        long shownElapsed = Math.max(0L, nowMs - loadingShownAtMs);
        if (shownElapsed >= MIN_VISIBLE_MS) {
            loadingShown = false;
            return new Decision(MODE_GONE, -1L);
        }
        return new Decision(MODE_LOADING_OLDER, MIN_VISIBLE_MS - shownElapsed);
    }

    public void reset() {
        loadingActive = false;
        loadingShown = false;
        loadingStartedAtMs = 0L;
        loadingShownAtMs = 0L;
    }
}
