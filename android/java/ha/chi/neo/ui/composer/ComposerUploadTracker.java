package ha.chi.neo.ui.composer;

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerTextUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 跟踪当前草稿代次（draftEpoch）、新会话认领映射（epoch -> realSessionId）、单次发送快照与各会话/草稿的上传计数（#6 / #13）。
 */
public final class ComposerUploadTracker {
    private static final String PREFIX_EP = "ep:";
    private static final String PREFIX_AW = "aw:";
    private static final String PREFIX_SID = "sid:";
    private static final int MAX_ALIASES = 64;

    public record OwnerResolution(String storageSessionId, String uploadKey, boolean matchesCurrent) {}

    /** 单次发送不可变快照：校验、幂等比对、留底落盘与派发发送共用同一份输入和附件。 */
    public record SendSnapshot(
        String ownerSessionId,
        String ownerToken,
        String typed,
        List<ComposerModels.AttachmentItem> attachments,
        String mode
    ) {
        public SendSnapshot {
            ownerSessionId = ownerSessionId == null ? "" : ownerSessionId;
            ownerToken = ownerToken == null ? "" : ownerToken;
            typed = typed == null ? "" : typed.trim();
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            mode = (mode == null || mode.isEmpty()) ? "auto" : mode;
        }

        public String composedSendText() {
            return ComposerTextUtil.composeSendText(typed, attachments);
        }

        public boolean isEmpty() {
            return composedSendText().isEmpty();
        }
    }

    private long draftEpoch = 1L;
    private long awaySeq = 0L;
    private String currentSessionId = "";
    private final Map<Long, String> adoptedEpochToSid = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Long, String> awayTokenToSid = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, Integer> uploadingByToken = new HashMap<>();

    public String currentSessionId() { return currentSessionId; }

    public long draftEpoch() { return draftEpoch; }

    public boolean isCurrentOwner(String ownerOrToken) { return resolve(ownerOrToken).matchesCurrent(); }

    public String resolveStorageSessionId(String ownerOrToken) { return resolve(ownerOrToken).storageSessionId(); }

    public SendSnapshot captureSendSnapshot(String rawText, List<ComposerModels.AttachmentItem> attachments, String mode) {
        return new SendSnapshot(currentSessionId, captureOwnerToken(), rawText, attachments, mode);
    }

    public String captureOwnerToken() {
        if (!currentSessionId.isEmpty()) {
            adoptedEpochToSid.putIfAbsent(draftEpoch, currentSessionId);
            evictIdleAliases(adoptedEpochToSid, PREFIX_EP);
        }
        return PREFIX_EP + draftEpoch;
    }

    public String captureOwnerTokenFor(String sessionId) {
        if (sessionId != null && !sessionId.isEmpty()) {
            if (sessionId.equals(currentSessionId)) {
                adoptedEpochToSid.putIfAbsent(draftEpoch, currentSessionId);
                evictIdleAliases(adoptedEpochToSid, PREFIX_EP);
                return PREFIX_EP + draftEpoch;
            }
            long id = ++awaySeq;
            awayTokenToSid.put(id, sessionId);
            evictIdleAliases(awayTokenToSid, PREFIX_AW);
            return PREFIX_AW + id;
        }
        return currentSessionId.isEmpty() ? PREFIX_EP + draftEpoch : "";
    }

    public boolean switchSession(String nextSessionId) {
        String next = nextSessionId == null ? "" : nextSessionId;
        if (next.equals(currentSessionId)) return false;
        draftEpoch++;
        currentSessionId = next;
        if (!next.isEmpty()) {
            adoptedEpochToSid.put(draftEpoch, next);
            evictIdleAliases(adoptedEpochToSid, PREFIX_EP);
        }
        return true;
    }

    public boolean adoptNewSessionId(String realSessionId) {
        if (realSessionId == null || realSessionId.isEmpty() || !currentSessionId.isEmpty()) return false;
        adoptedEpochToSid.put(draftEpoch, realSessionId);
        evictIdleAliases(adoptedEpochToSid, PREFIX_EP);
        currentSessionId = realSessionId;
        return true;
    }

    /** #17：ACP 在已有会话上回落换号（A -> B）时按在途令牌原地重定向映射，不跨桶盲目合并静态 sid: 计数。 */
    public boolean adoptSwitchedSession(String fromSid, String toSid) {
        if (toSid == null || toSid.isEmpty()) return false;
        if (currentSessionId.isEmpty()) return adoptNewSessionId(toSid);
        if (fromSid != null && !fromSid.isEmpty() && !fromSid.equals(currentSessionId)) return false;
        if (toSid.equals(currentSessionId)) return false;
        String oldSid = currentSessionId;
        adoptedEpochToSid.put(draftEpoch, toSid);
        for (Map.Entry<Long, String> e : new ArrayList<>(adoptedEpochToSid.entrySet())) {
            if (oldSid.equals(e.getValue()) && countForKey(PREFIX_EP + e.getKey()) > 0) {
                adoptedEpochToSid.put(e.getKey(), toSid);
            }
        }
        for (Map.Entry<Long, String> e : new ArrayList<>(awayTokenToSid.entrySet())) {
            if (oldSid.equals(e.getValue()) && countForKey(PREFIX_AW + e.getKey()) > 0) {
                awayTokenToSid.put(e.getKey(), toSid);
            }
        }
        evictIdleAliases(adoptedEpochToSid, PREFIX_EP);
        evictIdleAliases(awayTokenToSid, PREFIX_AW);
        currentSessionId = toSid;
        return true;
    }

    public OwnerResolution resolve(String ownerOrToken) {
        if (ownerOrToken != null && ownerOrToken.startsWith(PREFIX_EP)) {
            long ep = parseEpoch(ownerOrToken.substring(PREFIX_EP.length()));
            if (ep > 0L) {
                String tokenKey = PREFIX_EP + ep;
                String adopted = adoptedEpochToSid.get(ep);
                if (adopted != null && !adopted.isEmpty()) {
                    return new OwnerResolution(adopted, tokenKey, adopted.equals(currentSessionId));
                }
                return new OwnerResolution("", tokenKey, currentSessionId.isEmpty() && draftEpoch == ep);
            }
        }
        if (ownerOrToken != null && ownerOrToken.startsWith(PREFIX_AW)) {
            long awId = parseEpoch(ownerOrToken.substring(PREFIX_AW.length()));
            if (awId > 0L) {
                String tokenKey = PREFIX_AW + awId;
                String sid = awayTokenToSid.get(awId);
                if (sid != null && !sid.isEmpty()) {
                    return new OwnerResolution(sid, tokenKey, sid.equals(currentSessionId));
                }
                return new OwnerResolution("", tokenKey, false);
            }
        }
        if (ownerOrToken != null && ownerOrToken.startsWith(PREFIX_SID)) {
            String sid = ownerOrToken.substring(PREFIX_SID.length());
            if (!sid.isEmpty()) {
                return new OwnerResolution(sid, PREFIX_SID + sid, sid.equals(currentSessionId));
            }
            ownerOrToken = "";
        }
        String raw = ownerOrToken == null ? "" : ownerOrToken;
        if (raw.isEmpty()) {
            String key = currentSessionId.isEmpty() ? (PREFIX_EP + draftEpoch) : "";
            return new OwnerResolution("", key, currentSessionId.isEmpty());
        }
        return new OwnerResolution(raw, PREFIX_SID + raw, raw.equals(currentSessionId));
    }

    public int uploadingCountForCurrent() {
        int total = 0;
        for (Map.Entry<String, Integer> e : uploadingByToken.entrySet()) {
            Integer n = e.getValue();
            if (n != null && n > 0 && resolve(e.getKey()).matchesCurrent()) {
                total += n;
            }
        }
        return total;
    }

    public int setUploadingCount(String ownerOrToken, int count) {
        OwnerResolution r = resolve(ownerOrToken);
        int next = Math.max(0, count);
        if (!r.uploadKey().isEmpty()) {
            if (next == 0) {
                uploadingByToken.remove(r.uploadKey());
                evictIdleAliases(adoptedEpochToSid, PREFIX_EP);
                evictIdleAliases(awayTokenToSid, PREFIX_AW);
            } else {
                uploadingByToken.put(r.uploadKey(), next);
            }
        }
        return r.matchesCurrent() ? uploadingCountForCurrent() : -1;
    }

    public int adjustUploadingCount(String ownerOrToken, int delta) {
        OwnerResolution r = resolve(ownerOrToken);
        return setUploadingCount(ownerOrToken, countForKey(r.uploadKey()) + delta);
    }

    private void evictIdleAliases(Map<Long, String> map, String prefix) {
        if (map.size() <= MAX_ALIASES) return;
        int idle = 0;
        for (Long k : map.keySet()) {
            if (countForKey(prefix + k) == 0) idle++;
        }
        if (idle <= MAX_ALIASES) return;
        Iterator<Map.Entry<Long, String>> it = map.entrySet().iterator();
        while (it.hasNext() && idle > MAX_ALIASES) {
            Map.Entry<Long, String> e = it.next();
            if (countForKey(prefix + e.getKey()) == 0) {
                it.remove();
                idle--;
            }
        }
    }

    private int countForKey(String key) {
        Integer n = uploadingByToken.get(key);
        return n == null ? 0 : Math.max(0, n);
    }

    private static long parseEpoch(String s) {
        try { return Long.parseLong(s); }
        catch (NumberFormatException ignored) { /* 非法代次令牌退回空草稿键 */ return -1L; }
    }
}
