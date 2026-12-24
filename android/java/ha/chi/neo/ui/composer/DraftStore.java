package ha.chi.neo.ui.composer;

import android.content.Context;
import android.content.SharedPreferences;

import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerTextUtil;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 每会话草稿与 7 天 lost 留底槽持久化存储（对齐 05-composer.js 草稿与幂等键契约）：
 * - 切会话、进程被杀或发送超时后正文与附件均不丢失；
 * - 同进程按 SharedPreferences 共享内存缓存与锁，多实例不会互覆无关会话；
 * - 按 (sid, idem) 保留多条未确认 lost 留底，连发/插话不覆盖未确认消息。
 */
public final class DraftStore {
    private static final String PREF = "native_composer_drafts_v1";
    private static final String KEY_MAP = "drafts_json";
    private static final int MAX_SESSIONS = 30;
    private static final int MAX_PENDING_LOST = 8;

    private static final class SharedState {
        final Map<String, ComposerModels.DraftSlot> cache;
        long persistSeq;
        SharedState(Map<String, ComposerModels.DraftSlot> cache) { this.cache = cache; }
    }

    private static final Object LOCK = new Object();
    private static final Map<SharedPreferences, SharedState> SHARED_STATES = new WeakHashMap<>();
    private static final ExecutorService ASYNC_WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hachineo-draft-io");
        t.setDaemon(true);
        return t;
    });

    private final SharedPreferences sp;
    private final SharedState state;
    private final Map<String, ComposerModels.DraftSlot> cache;

    public DraftStore(Context ctx) {
        this(ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE));
    }

    private DraftStore(SharedPreferences sp) {
        this.sp = sp;
        synchronized (LOCK) {
            SharedState existing = SHARED_STATES.get(sp);
            if (existing == null) {
                existing = new SharedState(loadAll(sp));
                SHARED_STATES.put(sp, existing);
            }
            this.state = existing;
            this.cache = existing.cache;
        }
    }

    public static DraftStore forPreferences(SharedPreferences sp) {
        return new DraftStore(sp);
    }

    public ComposerModels.DraftSlot get(String sessionId) {
        synchronized (LOCK) {
            return cache.get(keyOf(sessionId));
        }
    }

    public void saveDraft(String sessionId, String text, List<ComposerModels.AttachmentItem> atts) {
        saveDraftInternal(sessionId, text, atts, false);
    }

    /** 后台串行编码落盘版本：内存缓存同步生效、JSON 序列化移出主线程，旧异步写入按单调序号自动作废。 */
    public void saveDraftAsync(String sessionId, String text, List<ComposerModels.AttachmentItem> atts) {
        saveDraftInternal(sessionId, text, atts, true);
    }

    /** 仅供单测同步等待后台草稿队列清空，不阻塞生产主线程。 */
    public static void awaitPendingAsyncWritesForTest() {
        try {
            ASYNC_WRITER.submit(() -> {}).get();
        } catch (Exception ignored) {
            /* 测试栅栏异常不向外抛出 */
        }
    }

    private void saveDraftInternal(String sessionId, String text, List<ComposerModels.AttachmentItem> atts, boolean async) {
        synchronized (LOCK) {
            String k = keyOf(sessionId);
            long now = System.currentTimeMillis();
            ComposerModels.DraftSlot old = cache.get(k);
            List<ComposerModels.LostSlot> liveLost = old != null ? old.aliveLost(now) : List.of();
            ComposerModels.LostSlot latestLost = liveLost.isEmpty() ? null : liveLost.get(liveLost.size() - 1);
            String t = text == null ? "" : text;
            List<ComposerModels.AttachmentItem> list = atts == null ? List.of() : List.copyOf(atts);

            if (t.trim().isEmpty() && list.isEmpty()) {
                if (old == null) return;
                if (!liveLost.isEmpty()) {
                    if (old.text().isEmpty() && old.attachments().isEmpty() && old.pendingLost().equals(liveLost)) return;
                    cache.put(k, new ComposerModels.DraftSlot("", List.of(), old.at(), latestLost, liveLost));
                } else {
                    cache.remove(k);
                }
            } else {
                if (old != null && old.text().equals(t) && old.attachments().equals(list) && old.pendingLost().equals(liveLost)) {
                    return;
                }
                cache.put(k, new ComposerModels.DraftSlot(t, list, now, latestLost, liveLost));
            }
            if (async) {
                pruneAndPersistAsync(now);
            } else {
                pruneAndPersist(now);
            }
        }
    }

    /** 发送前将原文与附件写入 lost 留底队列并清空草稿，不覆盖同会话尚未确认的旧消息。 */
    public void keepSent(
        String sessionId,
        String text,
        List<ComposerModels.AttachmentItem> atts,
        String idem
    ) {
        synchronized (LOCK) {
            String k = keyOf(sessionId);
            long now = System.currentTimeMillis();
            String safeIdem = idem == null ? "" : idem;
            ComposerModels.LostSlot lost = new ComposerModels.LostSlot(
                text == null ? "" : text,
                atts == null ? List.of() : List.copyOf(atts),
                now,
                safeIdem
            );
            ComposerModels.DraftSlot old = cache.get(k);
            List<ComposerModels.LostSlot> nextLost = new ArrayList<>();
            if (old != null) {
                for (ComposerModels.LostSlot s : old.aliveLost(now)) {
                    if (!safeIdem.isEmpty() && safeIdem.equals(s.idem())) continue;
                    nextLost.add(s);
                }
            }
            nextLost.add(lost);
            while (nextLost.size() > MAX_PENDING_LOST) nextLost.remove(0);
            cache.put(k, new ComposerModels.DraftSlot("", List.of(), now, lost, nextLost));
            pruneAndPersist(now);
        }
    }

    /** 按规范化正文与有序附件清单精准匹配待确认 lost，避免带附件重试失配或不同附件误复用 idem。 */
    public String reuseIdemIfSame(String sessionId, String typed, List<ComposerModels.AttachmentItem> atts) {
        synchronized (LOCK) {
            String norm = typed == null ? "" : typed.trim();
            List<ComposerModels.AttachmentItem> list = atts == null ? List.of() : atts;
            List<ComposerModels.LostSlot> alive = getAliveLostListLocked(sessionId, System.currentTimeMillis());
            for (int i = alive.size() - 1; i >= 0; i--) {
                ComposerModels.LostSlot lost = alive.get(i);
                if (!lost.idem().isEmpty() && lost.text().trim().equals(norm) && sameAttachmentPaths(lost.attachments(), list)) {
                    return lost.idem();
                }
            }
            return null;
        }
    }

    /** 兼容入口：拿合成消息文本与 lost 合成文本比对复用原幂等键 idem。 */
    public String reuseIdemIfSame(String sessionId, String fullSendText) {
        synchronized (LOCK) {
            if (fullSendText == null || fullSendText.isEmpty()) return null;
            List<ComposerModels.LostSlot> alive = getAliveLostListLocked(sessionId, System.currentTimeMillis());
            for (int i = alive.size() - 1; i >= 0; i--) {
                ComposerModels.LostSlot lost = alive.get(i);
                if (!lost.idem().isEmpty()
                    && ComposerTextUtil.composeSendText(lost.text().trim(), lost.attachments()).equals(fullSendText)) {
                    return lost.idem();
                }
            }
            return null;
        }
    }

    /** 网关确认受理后仅移除精确匹配的非空 idem 对应记录，空/null idem 不得误删未确认留底。 */
    public void dropLost(String sessionId, String idem) {
        if (idem == null || idem.isEmpty()) return;
        synchronized (LOCK) {
            String k = keyOf(sessionId);
            ComposerModels.DraftSlot cur = cache.get(k);
            if (cur == null || cur.pendingLost().isEmpty()) return;
            long now = System.currentTimeMillis();
            List<ComposerModels.LostSlot> remain = new ArrayList<>();
            boolean removed = false;
            for (ComposerModels.LostSlot s : cur.pendingLost()) {
                if (idem.equals(s.idem())) { removed = true; continue; }
                if (s.isAlive(now)) remain.add(s);
            }
            if (!removed) return;
            if (cur.text().trim().isEmpty() && cur.attachments().isEmpty() && remain.isEmpty()) {
                cache.remove(k);
            } else {
                ComposerModels.LostSlot latest = remain.isEmpty() ? null : remain.get(remain.size() - 1);
                cache.put(k, new ComposerModels.DraftSlot(cur.text(), cur.attachments(), cur.at(), latest, remain));
            }
            pruneAndPersist(now);
        }
    }

    public ComposerModels.LostSlot getAliveLost(String sessionId) {
        synchronized (LOCK) {
            List<ComposerModels.LostSlot> alive = getAliveLostListLocked(sessionId, System.currentTimeMillis());
            return alive.isEmpty() ? null : alive.get(alive.size() - 1);
        }
    }

    public List<ComposerModels.LostSlot> getAliveLostList(String sessionId) {
        synchronized (LOCK) {
            return List.copyOf(getAliveLostListLocked(sessionId, System.currentTimeMillis()));
        }
    }

    private List<ComposerModels.LostSlot> getAliveLostListLocked(String sessionId, long now) {
        ComposerModels.DraftSlot cur = cache.get(keyOf(sessionId));
        return cur == null ? List.of() : cur.aliveLost(now);
    }

    /** 不在眼前会话的失败原文或迟到附件追加回对应会话草稿槽。 */
    public void putAway(String sessionId, String appendText, List<ComposerModels.AttachmentItem> appendAtts) {
        synchronized (LOCK) {
            String k = keyOf(sessionId);
            long now = System.currentTimeMillis();
            ComposerModels.DraftSlot old = cache.get(k);
            String curText = old == null ? "" : old.text();
            String nextText = curText;
            if (appendText != null && !appendText.trim().isEmpty()) {
                nextText = curText.trim().isEmpty() ? appendText : (curText.replaceAll("\\s+$", "") + "\n\n" + appendText);
            }
            List<ComposerModels.AttachmentItem> merged = new ArrayList<>(old == null ? List.of() : old.attachments());
            if (appendAtts != null) {
                for (ComposerModels.AttachmentItem a : appendAtts) {
                    boolean exists = false;
                    for (ComposerModels.AttachmentItem e : merged) {
                        if (e.path().equals(a.path())) { exists = true; break; }
                    }
                    if (!exists) merged.add(a);
                }
            }
            List<ComposerModels.LostSlot> liveLost = old != null ? old.aliveLost(now) : List.of();
            ComposerModels.LostSlot latest = liveLost.isEmpty() ? null : liveLost.get(liveLost.size() - 1);
            cache.put(k, new ComposerModels.DraftSlot(nextText, merged, now, latest, liveLost));
            pruneAndPersist(now);
        }
    }

    /** 新会话首次拿到真实 sessionId 后，将 "" 名下草稿与全部未确认 lost 留底迁移合并过去。 */
    public void adoptNewSession(String newSessionId) {
        adoptSessionAlias("", newSessionId);
    }

    public void adoptSwitchedSession(String fromSessionId, String newSessionId) {
        adoptSessionAlias(fromSessionId == null ? "" : fromSessionId, newSessionId);
    }

    private void adoptSessionAlias(String fromKey, String newSessionId) {
        if (newSessionId == null || newSessionId.isEmpty() || fromKey.equals(newSessionId)) return;
        synchronized (LOCK) {
            ComposerModels.DraftSlot blank = cache.get(fromKey);
            if (blank == null) return;
            long now = System.currentTimeMillis();
            ComposerModels.DraftSlot target = cache.get(newSessionId);
            if (target == null) {
                cache.put(newSessionId, blank);
            } else {
                List<ComposerModels.LostSlot> mergedLost = new ArrayList<>(target.aliveLost(now));
                for (ComposerModels.LostSlot s : blank.aliveLost(now)) {
                    boolean dup = false;
                    for (ComposerModels.LostSlot e : mergedLost) {
                        if ((!s.idem().isEmpty() && s.idem().equals(e.idem())) || s.equals(e)) { dup = true; break; }
                    }
                    if (!dup) mergedLost.add(s);
                }
                while (mergedLost.size() > MAX_PENDING_LOST) mergedLost.remove(0);
                String t = target.text().trim().isEmpty() ? blank.text() : target.text();
                List<ComposerModels.AttachmentItem> a = target.attachments().isEmpty() ? blank.attachments() : target.attachments();
                ComposerModels.LostSlot latest = mergedLost.isEmpty() ? null : mergedLost.get(mergedLost.size() - 1);
                cache.put(newSessionId, new ComposerModels.DraftSlot(t, a, Math.max(target.at(), blank.at()), latest, mergedLost));
            }
            cache.remove(fromKey);
            pruneAndPersist(now);
        }
    }

    private static boolean sameAttachmentPaths(List<ComposerModels.AttachmentItem> a, List<ComposerModels.AttachmentItem> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).path().equals(b.get(i).path())) return false;
        }
        return true;
    }

    private static Map<String, ComposerModels.DraftSlot> loadAll(SharedPreferences sp) {
        String raw = sp.getString(KEY_MAP, "");
        if (raw == null || raw.isEmpty()) return new LinkedHashMap<>();
        try {
            return new LinkedHashMap<>(ComposerCodec.decodeDraftMap(raw));
        } catch (Exception ignored) { /* 损坏的本地草稿安全降级为空 */
            return new LinkedHashMap<>();
        }
    }

    private void pruneLocked(long now) {
        if (cache.size() > MAX_SESSIONS) {
            List<Map.Entry<String, ComposerModels.DraftSlot>> entries = new ArrayList<>(cache.entrySet());
            entries.sort(Comparator.comparingLong(e -> e.getValue().at()));
            int drop = cache.size() - MAX_SESSIONS;
            for (int i = 0; i < drop; i++) {
                cache.remove(entries.get(i).getKey());
            }
        }
        List<String> dead = new ArrayList<>();
        for (Map.Entry<String, ComposerModels.DraftSlot> e : cache.entrySet()) {
            if (e.getValue() == null || e.getValue().isEmpty(now)) dead.add(e.getKey());
        }
        for (String k : dead) cache.remove(k);
    }

    private void pruneAndPersist(long now) {
        pruneLocked(now);
        state.persistSeq++;
        sp.edit().putString(KEY_MAP, ComposerCodec.encodeDraftMap(cache)).apply();
    }

    private void pruneAndPersistAsync(long now) {
        pruneLocked(now);
        final long seq = ++state.persistSeq;
        final Map<String, ComposerModels.DraftSlot> snap = new LinkedHashMap<>(cache);
        ASYNC_WRITER.execute(() -> {
            String encoded = ComposerCodec.encodeDraftMap(snap);
            synchronized (LOCK) {
                if (seq != state.persistSeq) return;
                sp.edit().putString(KEY_MAP, encoded).apply();
            }
        });
    }

    private static String keyOf(String sessionId) {
        return sessionId == null ? "" : sessionId;
    }
}
