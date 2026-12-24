package ha.chi.neo.ui.web;

import ha.chi.neo.ui.net.TerminalGatewayClient.Session;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 终端会话列表合并、默认选中与退出标签修剪辅助器（纯集合维护，从 TerminalPane 拆出以控行）。 */
final class TerminalPaneSessions {
    private TerminalPaneSessions() {}

    static String reconcile(
        Map<String, Session> sessions,
        List<Session> remote,
        boolean disposedOnHide,
        int maxSessions,
        TerminalCanvas canvas,
        String selected
    ) {
        Map<String, Session> next = new LinkedHashMap<>();
        for (Session session : remote) {
            if (session.alive() || sessions.containsKey(session.id())) next.put(session.id(), session);
        }
        if (!disposedOnHide) {
            for (Session old : sessions.values()) {
                if (next.size() >= maxSessions) break;
                next.putIfAbsent(old.id(), old.ended());
            }
        }
        if (canvas != null) {
            for (String id : sessions.keySet()) {
                if (!next.containsKey(id)) canvas.dismiss(id);
            }
        }
        sessions.clear();
        sessions.putAll(next);
        return chooseSelection(sessions, selected);
    }

    static String chooseSelection(Map<String, Session> sessions, String selected) {
        if (sessions.containsKey(selected)) return selected;
        String latest = "", latestActive = "";
        for (Session session : sessions.values()) {
            latest = session.id();
            if (session.alive()) latestActive = latest;
        }
        return latestActive.isEmpty() ? latest : latestActive;
    }

    static void trimTabs(Map<String, Session> sessions, String selected, int maxSessions, TerminalCanvas canvas) {
        if (sessions.size() <= maxSessions) return;
        Iterator<Session> iterator = sessions.values().iterator();
        while (sessions.size() > maxSessions && iterator.hasNext()) {
            Session session = iterator.next();
            if (!session.alive() && !session.id().equals(selected)) {
                iterator.remove();
                if (canvas != null) canvas.dismiss(session.id());
            }
        }
    }
}
