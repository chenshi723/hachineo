package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.UiBlock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 会话级附属缓存（子代理联络簿与书签索引，支持 live 消息认领绑定与同正文不串号取消）。
 */
public final class SessionAuxCache {
    private final List<DrawerModels.AgentRecord> allAgents = new ArrayList<>();
    private final List<DrawerModels.BookmarkItem> currentBookmarks = new ArrayList<>();
    private final Set<String> bookmarkedUuids = new HashSet<>();
    private final Map<String, List<String>> bookmarkIdsByUuid = new HashMap<>();
    private final Map<String, String> liveMsgToUuid = new HashMap<>();
    private final AtomicLong bookmarksReadTicket = new AtomicLong();

    public long nextBookmarksTicket() { return bookmarksReadTicket.incrementAndGet(); }
    public void invalidateBookmarksReads() { bookmarksReadTicket.incrementAndGet(); }
    public boolean isBookmarksTicketCurrent(long ticket) { return ticket == bookmarksReadTicket.get(); }

    public void clear() {
        invalidateBookmarksReads();
        allAgents.clear();
        currentBookmarks.clear();
        bookmarkedUuids.clear();
        bookmarkIdsByUuid.clear();
        liveMsgToUuid.clear();
    }

    public void replaceAgents(List<DrawerModels.AgentRecord> list) {
        allAgents.clear();
        if (list != null) allAgents.addAll(list);
    }

    public void setBookmarks(String sid, List<DrawerModels.BookmarkItem> list) {
        replaceBookmarks(list);
    }

    public void replaceBookmarks(List<DrawerModels.BookmarkItem> list) {
        currentBookmarks.clear();
        bookmarkedUuids.clear();
        bookmarkIdsByUuid.clear();
        if (list != null) {
            currentBookmarks.addAll(list);
            for (DrawerModels.BookmarkItem bm : list) {
                if (!bm.uuid().isEmpty()) {
                    bookmarkedUuids.add(bm.uuid());
                    bookmarkIdsByUuid.computeIfAbsent(bm.uuid(), k -> new ArrayList<>()).add(bm.id());
                }
            }
        }
    }

    public void bindBookmarkForMsg(String sid, String msgId, DrawerModels.BookmarkItem bm) {
        if (bm == null || bm.uuid().isEmpty()) return;
        invalidateBookmarksReads();
        if (msgId != null && !msgId.isEmpty() && DrawerLogic.extractUuidFromMsgId(msgId).isEmpty()) {
            liveMsgToUuid.put(msgId, bm.uuid());
        }
        bookmarkedUuids.add(bm.uuid());
        List<String> ids = bookmarkIdsByUuid.computeIfAbsent(bm.uuid(), k -> new ArrayList<>());
        if (!bm.id().isEmpty() && !ids.contains(bm.id())) ids.add(bm.id());
        if (!bm.id().isEmpty()) {
            currentBookmarks.removeIf(x -> bm.id().equals(x.id()));
            currentBookmarks.add(bm);
        }
    }

    public void removeBookmark(String sid, String bmId, String msgId) {
        invalidateBookmarksReads();
        if (bmId != null && !bmId.isEmpty()) {
            currentBookmarks.removeIf(x -> bmId.equals(x.id()));
            for (Map.Entry<String, List<String>> e : bookmarkIdsByUuid.entrySet()) {
                e.getValue().remove(bmId);
                if (e.getValue().isEmpty()) bookmarkedUuids.remove(e.getKey());
            }
        }
        if (msgId != null && !msgId.isEmpty()) {
            String u = liveMsgToUuid.get(msgId);
            if (u != null && !bookmarkedUuids.contains(u)) liveMsgToUuid.remove(msgId);
        }
    }

    public DrawerModels.BookmarkItem resolveBookmarkForMsg(
        String sid, String msgId, int para, String role, String copyText, List<UiBlock> blocks
    ) {
        String uuid = resolveUuid(msgId);
        if (uuid.isEmpty()) return null;
        for (DrawerModels.BookmarkItem bm : currentBookmarks) {
            if (uuid.equals(bm.uuid()) && (para <= 0 || bm.para() == para)) return bm;
        }
        return null;
    }

    private String resolveUuid(String msgId) {
        String uuid = DrawerLogic.extractUuidFromMsgId(msgId);
        if (!uuid.isEmpty()) return uuid;
        return msgId == null ? "" : liveMsgToUuid.getOrDefault(msgId, "");
    }

    public List<DrawerModels.AgentRecord> agentsForToolIds(List<String> toolIds) {
        if (toolIds == null || toolIds.isEmpty() || allAgents.isEmpty()) return List.of();
        Set<String> tset = new HashSet<>(toolIds);
        List<DrawerModels.AgentRecord> out = new ArrayList<>();
        Set<String> rootIds = new HashSet<>();
        for (DrawerModels.AgentRecord a : allAgents) {
            if (tset.contains(a.tool())) { out.add(a); rootIds.add(a.id()); }
        }
        if (out.isEmpty()) return List.of();
        for (DrawerModels.AgentRecord a : allAgents) {
            if (!a.parent().isEmpty() && rootIds.contains(a.parent()) && !out.contains(a)) out.add(a);
        }
        return out;
    }

    public boolean isMessageBookmarked(String msgId) {
        String uuid = resolveUuid(msgId);
        return !uuid.isEmpty() && bookmarkedUuids.contains(uuid);
    }

    public List<String> bookmarkIdsForMsg(String msgId) {
        String uuid = resolveUuid(msgId);
        if (uuid.isEmpty()) return List.of();
        List<String> ids = bookmarkIdsByUuid.get(uuid);
        return ids == null ? List.of() : List.copyOf(ids);
    }
}
