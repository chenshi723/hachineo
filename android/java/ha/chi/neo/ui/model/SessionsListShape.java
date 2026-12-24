package ha.chi.neo.ui.model;

import java.util.Calendar;
import java.util.Locale;
import java.util.Map;

/** 会话管理页列表的「长相」规则：置顶预览条数 / 展开状态，以及行尾短时间与菜单头完整时间的格式。纯 JVM。 */
public final class SessionsListShape {
    /** 置顶超过 PIN_PREVIEW + 1 条时只先列 PIN_PREVIEW 条，其余收进「还有 N 个」。 */
    public static final int PIN_PREVIEW = 5;
    /** 展开状态与分组折叠一起存进 cc.sessFold，键名不会与任何分组键（pin/today/m:…）冲突。 */
    public static final String PIN_EXPAND_KEY = "pin:all";
    /** pinCap 返回值：不裁剪。 */
    public static final int NO_TRIM = -1;
    /** pinCap 返回值：可以裁剪但用户已展开（全列，尾部给「收起」）。 */
    public static final int EXPANDED = 0;

    private SessionsListShape() {}

    public static int pinCap(String groupKey, int groupSize, boolean folded, boolean selecting, String filter, Map<String, Boolean> foldMap) {
        return pinCap(groupKey, groupSize, false, folded, selecting, filter, foldMap);
    }

    /**
     * 某个分组要不要只列前几条：只对未折叠的置顶分组生效；多选时、筛选「置顶」时全列，免得全选漏掉。
     * 当当前会话排在前 5 条之后且总条数恰好为 7 时，若裁剪只藏 1 条反而不如全列，直接返回 NO_TRIM。
     * @return NO_TRIM 不裁剪；EXPANDED 已展开；正数表示只列前 N 条（当前会话始终额外保留）。
     */
    public static int pinCap(String groupKey, int groupSize, boolean activeBeyondPreview, boolean folded, boolean selecting, String filter, Map<String, Boolean> foldMap) {
        int minToTrim = activeBeyondPreview ? PIN_PREVIEW + 3 : PIN_PREVIEW + 2;
        if (!"pin".equals(groupKey) || folded || selecting || "pin".equals(filter) || groupSize < minToTrim) return NO_TRIM;
        return SessionsPageLogic.isGroupFolded(foldMap, PIN_EXPAND_KEY) ? EXPANDED : PIN_PREVIEW;
    }

    /** 菜单头用的完整时间：今年显示「月-日 时:分」，更早带年份。 */
    public static String formatStamp(long ms, long nowMs) {
        if (ms <= 0L) return "—";
        Calendar d = cal(ms), n = cal(nowMs > 0L ? nowMs : System.currentTimeMillis());
        String md = String.format(Locale.ROOT, "%02d-%02d %02d:%02d",
            d.get(Calendar.MONTH) + 1, d.get(Calendar.DAY_OF_MONTH), d.get(Calendar.HOUR_OF_DAY), d.get(Calendar.MINUTE));
        return d.get(Calendar.YEAR) == n.get(Calendar.YEAR) ? md : (d.get(Calendar.YEAR) + "-" + md);
    }

    /** 列表行尾的短时间：当天只显示「时:分」，今年显示「月-日」，更早显示「年-月-日」。 */
    public static String formatShortStamp(long ms, long nowMs) {
        if (ms <= 0L) return "—";
        Calendar d = cal(ms), n = cal(nowMs > 0L ? nowMs : System.currentTimeMillis());
        boolean sameYear = d.get(Calendar.YEAR) == n.get(Calendar.YEAR);
        if (sameYear && d.get(Calendar.DAY_OF_YEAR) == n.get(Calendar.DAY_OF_YEAR)) {
            return String.format(Locale.ROOT, "%02d:%02d", d.get(Calendar.HOUR_OF_DAY), d.get(Calendar.MINUTE));
        }
        String md = String.format(Locale.ROOT, "%02d-%02d", d.get(Calendar.MONTH) + 1, d.get(Calendar.DAY_OF_MONTH));
        return sameYear ? md : (d.get(Calendar.YEAR) + "-" + md);
    }

    private static Calendar cal(long ms) { Calendar c = Calendar.getInstance(); c.setTimeInMillis(ms); return c; }
}
