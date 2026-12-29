package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 纯 JVM 抽屉时间分组、筛选合并、书签与搜索块精准定位逻辑（零 Android 依赖）。
 */
public final class DrawerLogic {
    /** 侧栏与会话管理整页共享的 6 个单会话菜单动作 ID 与固定顺序（仅共享标识与顺序，不合并日期分组语义）。 */
    public enum SessionMenuAction {
        PIN("pin"), MOVE_PROJECT("move_project"), RENAME("rename"),
        MISC("misc"), EXPORT("export"), TRASH("trash");
        public final String id;
        SessionMenuAction(String id) { this.id = id; }
    }

    public static final List<SessionMenuAction> SESSION_MENU_ORDER = List.of(
        SessionMenuAction.PIN, SessionMenuAction.MOVE_PROJECT, SessionMenuAction.RENAME,
        SessionMenuAction.MISC, SessionMenuAction.EXPORT, SessionMenuAction.TRASH);

    private DrawerLogic() {}

    /** 按与 Web 端 07-sessions.js 一致的口径分组：置顶 → 今天 / 7 天内 / 30 天内 / YYYY年M月 → 杂项。 */
    public static List<DrawerModels.SessionGroup> groupSessions(
        List<SessionSummary> sessions, long todayStartMs, long weekStartMs, long monthStartMs
    ) {
        if (sessions == null || sessions.isEmpty()) return List.of();
        List<SessionSummary> pins = new ArrayList<>(), misc = new ArrayList<>();
        Map<String, List<SessionSummary>> timed = new LinkedHashMap<>();
        Map<String, String> labels = new LinkedHashMap<>();
        for (SessionSummary s : sessions) {
            if (s == null) continue;
            if (s.pinned() > 0L) pins.add(s);
            else if (s.misc()) misc.add(s);
            else {
                String[] gk = timeBucket(s.mtime(), todayStartMs, weekStartMs, monthStartMs);
                timed.computeIfAbsent(gk[0], k -> new ArrayList<>()).add(s);
                labels.putIfAbsent(gk[0], gk[1]);
            }
        }
        List<DrawerModels.SessionGroup> out = new ArrayList<>();
        if (!pins.isEmpty()) out.add(new DrawerModels.SessionGroup("pin", "置顶", pins));
        for (Map.Entry<String, List<SessionSummary>> e : timed.entrySet()) {
            out.add(new DrawerModels.SessionGroup(e.getKey(), labels.get(e.getKey()), e.getValue()));
        }
        if (!misc.isEmpty()) out.add(new DrawerModels.SessionGroup("misc", "杂项", misc));
        return Collections.unmodifiableList(out);
    }

    private static Calendar startOfDay(long nowMs) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(nowMs);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c;
    }

    /** 侧栏精简分组（对齐 Web 13-nav-menus.js:410）：置顶 → 今天 / 昨天 / 更早（杂项按杂项桶保留）。 */
    public static List<DrawerModels.SessionGroup> groupSidebarSessions(List<SessionSummary> sessions, long nowMs) {
        if (sessions == null || sessions.isEmpty()) return List.of();
        Calendar c = startOfDay(nowMs);
        long todayStart = c.getTimeInMillis();
        c.add(Calendar.DAY_OF_MONTH, -1);
        long yesterdayStart = c.getTimeInMillis();

        List<SessionSummary> pins = new ArrayList<>(), today = new ArrayList<>(), yday = new ArrayList<>(),
            older = new ArrayList<>(), misc = new ArrayList<>();
        for (SessionSummary s : sessions) {
            if (s == null) continue;
            if (s.pinned() > 0L) pins.add(s);
            else if (s.misc()) misc.add(s);
            else if (s.mtime() >= todayStart) today.add(s);
            else if (s.mtime() >= yesterdayStart) yday.add(s);
            else older.add(s);
        }
        List<DrawerModels.SessionGroup> out = new ArrayList<>();
        if (!pins.isEmpty()) out.add(new DrawerModels.SessionGroup("pin", "置顶", pins));
        if (!today.isEmpty()) out.add(new DrawerModels.SessionGroup("today", "今天", today));
        if (!yday.isEmpty()) out.add(new DrawerModels.SessionGroup("yday", "昨天", yday));
        if (!older.isEmpty()) out.add(new DrawerModels.SessionGroup("older", "更早", older));
        if (!misc.isEmpty()) out.add(new DrawerModels.SessionGroup("misc", "杂项", misc));
        return Collections.unmodifiableList(out);
    }

    /** 计算本地日历的今天零点、7 天前零点、30 天前零点（对齐夏令时安全口径）。 */
    public static long[] localDayBoundaries(long nowMs) {
        Calendar c = startOfDay(nowMs);
        long today = c.getTimeInMillis();
        Calendar w = (Calendar) c.clone();
        w.add(Calendar.DAY_OF_MONTH, -7);
        Calendar m = (Calendar) c.clone();
        m.add(Calendar.DAY_OF_MONTH, -30);
        return new long[] { today, w.getTimeInMillis(), m.getTimeInMillis() };
    }

    /** 合并已落盘会话与正在跑但尚未落盘的新会话（防新会话首轮切走后找不到入口）。 */
    public static List<SessionSummary> mergeWithLiveRuns(
        List<SessionSummary> base,
        List<LiveStatusModels.ActiveRunInfo> runs
    ) {
        List<SessionSummary> src = base == null ? List.of() : base;
        if (runs == null || runs.isEmpty()) return src;
        Set<String> seen = new HashSet<>(src.size() + runs.size());
        for (SessionSummary s : src) seen.add(s.id());
        List<SessionSummary> extra = new ArrayList<>();
        for (LiveStatusModels.ActiveRunInfo r : runs) {
            if (r == null || r.sessionId().isEmpty() || !seen.add(r.sessionId())) continue;
            extra.add(SessionTitleHelper.fromLiveRun(r));
        }
        if (extra.isEmpty()) return src;
        List<SessionSummary> out = new ArrayList<>(extra.size() + src.size());
        out.addAll(extra);
        out.addAll(src);
        return Collections.unmodifiableList(out);
    }

    /** 过滤会话（all / live / pin）。 */
    public static List<SessionSummary> filterSessions(List<SessionSummary> sessions, String filter, Set<String> liveSids) {
        if (sessions == null || sessions.isEmpty()) return List.of();
        if ("live".equals(filter)) {
            List<SessionSummary> out = new ArrayList<>();
            for (SessionSummary s : sessions) if (liveSids != null && liveSids.contains(s.id())) out.add(s);
            return Collections.unmodifiableList(out);
        }
        if ("pin".equals(filter)) {
            List<SessionSummary> out = new ArrayList<>();
            for (SessionSummary s : sessions) if (s.pinned() > 0L) out.add(s);
            return Collections.unmodifiableList(out);
        }
        return sessions;
    }

    /** 在块列表里按书签 uuid+para 或摘录文本精准定位目标块下标（优先可读正文块，无正文时退回工具/整条消息，未找到返回 -1）。 */
    public static int findBookmarkBlockIndex(List<UiBlock> blocks, String uuid, int para, String excerpt) {
        if (blocks == null || blocks.isEmpty()) return -1;
        if (uuid != null && !uuid.isEmpty()) {
            String uId = "u:" + uuid;
            String aId = "a:" + uuid;
            List<Integer> readableBodyIdx = new ArrayList<>();
            List<Integer> fallbackBodyIdx = new ArrayList<>();
            int firstMsgIdx = -1;
            for (int i = 0; i < blocks.size(); i++) {
                UiBlock b = blocks.get(i);
                if (uId.equals(b.msgId()) || aId.equals(b.msgId())) {
                    if (firstMsgIdx < 0) firstMsgIdx = i;
                    if (!(b instanceof MsgHeaderBlock) && !(b instanceof MsgFooterBlock)) {
                        fallbackBodyIdx.add(i);
                        if (isReadableBookmarkBodyBlock(b)) readableBodyIdx.add(i);
                    }
                }
            }
            if (!readableBodyIdx.isEmpty()) return readableBodyIdx.get(Math.max(0, Math.min(readableBodyIdx.size() - 1, para)));
            if (!fallbackBodyIdx.isEmpty()) return fallbackBodyIdx.get(Math.max(0, Math.min(fallbackBodyIdx.size() - 1, para)));
            if (firstMsgIdx >= 0) return firstMsgIdx;
        }
        if (excerpt != null && !excerpt.trim().isEmpty()) {
            String trimmed = excerpt.trim();
            return findSearchHitBlockIndex(blocks, trimmed.substring(0, Math.min(36, trimmed.length())));
        }
        return -1;
    }

    private static boolean isReadableBookmarkBodyBlock(UiBlock b) {
        return !(b instanceof ToolGroupBlock || b instanceof ToolStepRowBlock || b instanceof ToolPageBlock
            || b instanceof AgMarkBlock || b instanceof DividerBlock || b instanceof NoteBlock || b instanceof PermCardBlock);
    }

    /** 在块列表里从新往旧搜索匹配关键词的块下标（空白归一化、不区分大小写，未找到返回 -1）。 */
    public static int findSearchHitBlockIndex(List<UiBlock> blocks, String query) {
        if (blocks == null || blocks.isEmpty() || query == null) return -1;
        String needle = normalizeForSearch(query);
        if (needle.isEmpty()) return -1;
        for (int i = blocks.size() - 1; i >= 0; i--) {
            UiBlock b = blocks.get(i);
            if (b instanceof MsgHeaderBlock || b instanceof MsgFooterBlock || b instanceof DividerBlock) continue;
            if (normalizeForSearch(b.fallbackPlainText()).contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    /** 从 msgId（如 u:<uuid> / a:<uuid>）提取消息 uuid，实时消息或无 uuid 返回空串。 */
    public static String extractUuidFromMsgId(String msgId) {
        if (msgId == null || msgId.length() < 10) return "";
        if (msgId.startsWith("u:") || msgId.startsWith("a:")) {
            return msgId.substring(2);
        }
        return "";
    }

    /** #8：统计当前块之后同角色、同正文前缀的消息页脚数，用于实时消息认领传给后端的 nth 参数。 */
    public static int countLaterBookmarkMatches(List<UiBlock> blocks, String clickedBlockId, String targetRole, String bodyText) {
        return countLaterBookmarkMatches(blocks, clickedBlockId, targetRole, bodyText, "");
    }

    /** 统一书签认领前缀规范化与 200 字符安全截断：先归一化换行并去除首尾空白再截断，保留边界空格且不拆分 UTF-16 代理对（R2-M02）。 */
    public static String normalizeBookmarkHead(String raw) {
        String norm = normalizeBookmarkFullText(raw);
        if (norm.length() <= 200) return norm;
        int cut = 200;
        if (Character.isHighSurrogate(norm.charAt(cut - 1))) cut--;
        return norm.substring(0, cut);
    }

    private static String normalizeBookmarkFullText(String raw) {
        return raw == null || raw.isEmpty() ? "" : raw.replace("\r\n", "\n").replace('\r', '\n').trim();
    }

    /** #8 / R2-A02 / R2-M02：仅跳过当前仍在运行中的 live:&lt;activeRunId&gt;: 用户未落盘块，使用与发送端一致的 200 字符前缀口径统计 nth。 */
    public static int countLaterBookmarkMatches(
        List<UiBlock> blocks, String clickedBlockId, String targetRole, String bodyText, String activeRunId
    ) {
        if (blocks == null || blocks.isEmpty() || clickedBlockId == null || clickedBlockId.isEmpty()) return 0;
        String want = normalizeBookmarkHead(bodyText);
        if (want.isEmpty()) return 0;
        String role = targetRole == null ? "" : targetRole;
        String activeLiveUserPrefix = (activeRunId != null && !activeRunId.isEmpty()) ? ("live:" + activeRunId + ":") : "";
        int start = -1;
        for (int i = 0; i < blocks.size(); i++) {
            if (clickedBlockId.equals(blocks.get(i).blockId())) {
                start = i;
                break;
            }
        }
        if (start < 0) return 0;
        int count = 0;
        for (int i = start + 1; i < blocks.size(); i++) {
            if (blocks.get(i) instanceof MsgFooterBlock fb && role.equals(fb.role())) {
                if (!activeLiveUserPrefix.isEmpty() && "user".equals(fb.role()) && fb.msgId().startsWith(activeLiveUserPrefix)) {
                    continue;
                }
                String txt = normalizeBookmarkFullText(fb.copyText());
                if (txt.startsWith(want)) count++;
            }
        }
        return count;
    }

    public enum BootAction { OPEN_SESSION, OPEN_NEW_CHAT, NO_OP }

    public record BootSessionDecision(BootAction action, SessionSummary session) {}

    /** #19：重启/重建首次会话列表到达时的恢复决策，避免列表延迟到达时强切回 list[0]。 */
    public static BootSessionDecision resolveBootSession(
        String savedSid,
        boolean hasSavedPref,
        List<SessionSummary> list,
        boolean userActedBeforeBoot
    ) {
        if (userActedBeforeBoot) return new BootSessionDecision(BootAction.NO_OP, null);
        if (hasSavedPref) {
            if (savedSid == null || savedSid.isEmpty()) {
                return new BootSessionDecision(BootAction.OPEN_NEW_CHAT, null);
            }
            if (list != null) {
                for (SessionSummary s : list) {
                    if (savedSid.equals(s.id())) return new BootSessionDecision(BootAction.OPEN_SESSION, s);
                }
            }
        }
        if (list != null && !list.isEmpty()) return new BootSessionDecision(BootAction.OPEN_SESSION, list.get(0));
        return new BootSessionDecision(BootAction.OPEN_NEW_CHAT, null);
    }

    private static String normalizeForSearch(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    private static String[] timeBucket(long mtime, long today, long week, long month) {
        if (mtime >= today) return new String[] { "today", "今天" };
        if (mtime >= week) return new String[] { "week", "7 天内" };
        if (mtime >= month) return new String[] { "month", "30 天内" };
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(mtime > 0L ? mtime : 0L);
        int y = c.get(Calendar.YEAR);
        int mo = c.get(Calendar.MONTH) + 1;
        return new String[] { "m:" + y + "-" + mo, y + "年" + mo + "月" };
    }
}
