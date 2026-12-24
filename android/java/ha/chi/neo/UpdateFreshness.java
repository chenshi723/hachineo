package ha.chi.neo;

import java.net.SocketTimeoutException;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * S2.1 更新新鲜度合同（Java 侧）：
 * 明确区分本地已装可用态与远端更新检查新鲜度，断网/超时/限流/无效清单/无发布均：
 *   - 保留历史 lastVerifiedAt（绝不续鲜）；
 *   - 绝不把本地已装版本假报为 latestVerified；
 *   - 在本地可用时展示「本地可用，更新检查失败」；
 *   - AGY 与 Codex 使用独立缓存键且绝不缓存失败结果。
 */
final class UpdateFreshness {
    static final String STATUS_UNKNOWN = "unknown";
    static final String STATUS_VERIFIED = "verified";
    static final String STATUS_UPDATE_AVAILABLE = "update_available";
    static final String STATUS_NETWORK_ERROR = "network_error";
    static final String STATUS_TIMEOUT = "timeout";
    static final String STATUS_RATE_LIMIT = "rate_limit";
    static final String STATUS_INVALID_MANIFEST = "invalid_manifest";
    static final String STATUS_NO_RELEASE = "no_release";

    static final String ERR_NONE = "";
    static final String ERR_NETWORK = "network";
    static final String ERR_TIMEOUT = "timeout";
    static final String ERR_RATE_LIMIT = "rate_limit";
    static final String ERR_INVALID_MANIFEST = "invalid_manifest";
    static final String ERR_SIGNATURE_INVALID = "signature_invalid";
    static final String ERR_NO_RELEASE = "no_release";
    static final String ERR_HTTP = "http_error";

    private final String installed;
    private final boolean localUsable;
    private final String remoteStatus;
    private final String latestVerified;
    private final long checkedAt;
    private final long lastVerifiedAt;
    private final String errorKind;
    private final String statusText;
    private final boolean sameVersionRebuild;
    private final String installedDigest;
    private final String latestDigest;
    private final String installedTag;
    private final String latestTag;

    record Comparison(boolean hasUpdate, boolean sameVersionRebuild) {}

    private UpdateFreshness(
        String installed,
        boolean localUsable,
        String remoteStatus,
        String latestVerified,
        long checkedAt,
        long lastVerifiedAt,
        String errorKind,
        String statusText,
        boolean sameVersionRebuild,
        String installedDigest,
        String latestDigest,
        String installedTag,
        String latestTag
    ) {
        this.installed = nonNull(installed);
        this.localUsable = localUsable;
        this.remoteStatus = nonNull(remoteStatus);
        this.latestVerified = nonNull(latestVerified);
        this.checkedAt = Math.max(0L, checkedAt);
        this.lastVerifiedAt = Math.max(0L, lastVerifiedAt);
        this.errorKind = nonNull(errorKind);
        this.statusText = nonNull(statusText);
        this.sameVersionRebuild = sameVersionRebuild;
        this.installedDigest = nonNull(installedDigest);
        this.latestDigest = nonNull(latestDigest);
        this.installedTag = nonNull(installedTag);
        this.latestTag = nonNull(latestTag);
    }

    String installed() { return installed; }
    boolean localUsable() { return localUsable; }
    String remoteStatus() { return remoteStatus; }
    String latestVerified() { return latestVerified; }
    long checkedAt() { return checkedAt; }
    long lastVerifiedAt() { return lastVerifiedAt; }
    String errorKind() { return errorKind; }
    String statusText() { return statusText; }
    boolean sameVersionRebuild() { return sameVersionRebuild; }
    String installedDigest() { return installedDigest; }
    String latestDigest() { return latestDigest; }
    String installedTag() { return installedTag; }
    String latestTag() { return latestTag; }
    boolean checkFailed() { return !errorKind.isEmpty(); }

    static boolean isLocalUsable(CodexGenerationStore.VerificationResult vr) {
        return vr != null && vr.ok() && "full".equals(vr.level());
    }

    static Comparison compareVersionAndDigest(
        String installedVer,
        String installedDigest,
        String installedTag,
        String remoteVer,
        String remoteDigest,
        String remoteTag
    ) {
        String rv = CodexFirstRunHelper.normalizeCodexVersion(remoteVer);
        if (rv.isEmpty()) return new Comparison(false, false);
        String iv = CodexFirstRunHelper.normalizeCodexVersion(installedVer);
        if (iv.isEmpty() || "installed".equals(iv)) return new Comparison(true, false);
        int cmp = CodexFirstRunHelper.compareSemver(rv, iv);
        if (cmp > 0) return new Comparison(true, false);
        if (cmp < 0) return new Comparison(false, false);
        String rSha = CodexFirstRunHelper.normalizeSha256(remoteDigest);
        String lSha = CodexFirstRunHelper.normalizeSha256(installedDigest);
        if (!rSha.isEmpty()) {
            if (lSha.isEmpty() || !rSha.equals(lSha)) return new Comparison(true, true);
            return new Comparison(false, false);
        }
        String rTag = nonNull(remoteTag).trim();
        String lTag = nonNull(installedTag).trim();
        if (!rTag.isEmpty() && !lTag.isEmpty() && !rTag.equals(lTag)) return new Comparison(true, true);
        return new Comparison(false, false);
    }

    boolean isCacheable() {
        return STATUS_VERIFIED.equals(remoteStatus) || STATUS_UPDATE_AVAILABLE.equals(remoteStatus);
    }

    static String cacheKey(String engine) {
        String e = engine == null ? "" : engine.trim().toLowerCase(Locale.ROOT);
        return "update_freshness:" + (CodexFirstRunHelper.isCodexEngine(e) ? "codex" : "agy");
    }

    static UpdateFreshness initial(String installed, boolean localUsable) {
        return new UpdateFreshness(installed, localUsable, STATUS_UNKNOWN, "", 0L, 0L, ERR_NONE, "", false, "", "", "", "");
    }

    static UpdateFreshness onRemoteVerified(
        String installed,
        boolean localUsable,
        String remoteLatest,
        boolean hasUpdate,
        long checkedAt
    ) {
        return onRemoteVerified(installed, localUsable, "", "", remoteLatest, "", "", hasUpdate, false, checkedAt);
    }

    static UpdateFreshness onRemoteVerified(
        String installed,
        boolean localUsable,
        String installedDigest,
        String installedTag,
        String remoteLatest,
        String remoteDigest,
        String remoteTag,
        long checkedAt
    ) {
        Comparison cmp = compareVersionAndDigest(installed, installedDigest, installedTag, remoteLatest, remoteDigest, remoteTag);
        return onRemoteVerified(installed, localUsable, installedDigest, installedTag, remoteLatest, remoteDigest, remoteTag, cmp.hasUpdate(), cmp.sameVersionRebuild(), checkedAt);
    }

    private static UpdateFreshness onRemoteVerified(
        String installed,
        boolean localUsable,
        String installedDigest,
        String installedTag,
        String remoteLatest,
        String remoteDigest,
        String remoteTag,
        boolean hasUpdate,
        boolean sameVersionRebuild,
        long checkedAt
    ) {
        String latest = nonNull(remoteLatest).trim();
        if (latest.isEmpty()) {
            return onNoRelease(initial(installed, localUsable), installed, localUsable, checkedAt);
        }
        String st = hasUpdate ? STATUS_UPDATE_AVAILABLE : STATUS_VERIFIED;
        return new UpdateFreshness(
            installed, localUsable, st, latest, checkedAt, checkedAt, ERR_NONE, "",
            hasUpdate && sameVersionRebuild,
            CodexFirstRunHelper.normalizeSha256(installedDigest),
            CodexFirstRunHelper.normalizeSha256(remoteDigest),
            nonNull(installedTag).trim(),
            nonNull(remoteTag).trim()
        );
    }

    static UpdateFreshness onRemoteFailure(
        UpdateFreshness prev,
        String installed,
        boolean localUsable,
        String errorKind,
        String detail,
        long checkedAt
    ) {
        String ek = normalizeErrorKind(errorKind);
        String status = mapErrorToRemoteStatus(ek);
        String prevLatest = prev != null ? prev.latestVerified : "";
        long prevVerifiedAt = prev != null ? prev.lastVerifiedAt : 0L;
        String msg = buildFailureText(localUsable, detail);
        return new UpdateFreshness(installed, localUsable, status, prevLatest, checkedAt, prevVerifiedAt, ek, msg, false,
            prev != null ? prev.installedDigest : "", prev != null ? prev.latestDigest : "",
            prev != null ? prev.installedTag : "", prev != null ? prev.latestTag : "");
    }

    static UpdateFreshness onNoRelease(
        UpdateFreshness prev,
        String installed,
        boolean localUsable,
        long checkedAt
    ) {
        String prevLatest = prev != null ? prev.latestVerified : "";
        long prevVerifiedAt = prev != null ? prev.lastVerifiedAt : 0L;
        String msg = buildFailureText(localUsable, "no matching release");
        return new UpdateFreshness(installed, localUsable, STATUS_NO_RELEASE, prevLatest, checkedAt, prevVerifiedAt, ERR_NO_RELEASE, msg, false,
            prev != null ? prev.installedDigest : "", prev != null ? prev.latestDigest : "",
            prev != null ? prev.installedTag : "", prev != null ? prev.latestTag : "");
    }

    static String classifyException(Throwable t) {
        if (t == null) return ERR_NETWORK;
        if (t instanceof SocketTimeoutException) return ERR_TIMEOUT;
        return classifyErrorMessage(t.getMessage(), false);
    }

    static String classifyErrorMessage(String rawMsg, boolean rateLimited) {
        if (rateLimited) return ERR_RATE_LIMIT;
        String msg = nonNull(rawMsg).toLowerCase(Locale.ROOT);
        if (msg.contains("timed out") || msg.contains("timeout") || msg.contains("超时")) return ERR_TIMEOUT;
        if (msg.contains("signature")) return ERR_SIGNATURE_INVALID;
        if (msg.contains("rate limit") || msg.contains("限流") || msg.contains("http 429")) return ERR_RATE_LIMIT;
        if (msg.contains("json") || msg.contains("manifest") || msg.contains("expected json") || msg.contains("清单")) {
            return ERR_INVALID_MANIFEST;
        }
        if (msg.contains("http 404")) return ERR_NO_RELEASE;
        if (msg.contains("http ")) return ERR_HTTP;
        return ERR_NETWORK;
    }

    void writeFieldsTo(JSONObject target) throws JSONException {
        if (target == null) return;
        target.put("installed", installed)
            .put("localUsable", localUsable)
            .put("remoteStatus", remoteStatus)
            .put("latestVerified", latestVerified)
            .put("checkedAt", checkedAt)
            .put("lastVerifiedAt", lastVerifiedAt)
            .put("errorKind", errorKind)
            .put("sameVersionRebuild", sameVersionRebuild);
        if (!installedDigest.isEmpty()) target.put("installedDigest", installedDigest);
        if (!latestDigest.isEmpty()) target.put("latestDigest", latestDigest);
        if (!installedTag.isEmpty()) target.put("installedTag", installedTag);
        if (!latestTag.isEmpty()) target.put("latestTag", latestTag);
    }

    private static String normalizeErrorKind(String raw) {
        String s = nonNull(raw).trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return ERR_NETWORK;
        return switch (s) {
            case ERR_TIMEOUT, ERR_RATE_LIMIT, ERR_INVALID_MANIFEST, ERR_SIGNATURE_INVALID, ERR_NO_RELEASE, ERR_HTTP, ERR_NETWORK -> s;
            default -> ERR_NETWORK;
        };
    }

    private static String mapErrorToRemoteStatus(String ek) {
        return switch (ek) {
            case ERR_TIMEOUT -> STATUS_TIMEOUT;
            case ERR_RATE_LIMIT -> STATUS_RATE_LIMIT;
            case ERR_INVALID_MANIFEST, ERR_SIGNATURE_INVALID -> STATUS_INVALID_MANIFEST;
            case ERR_NO_RELEASE -> STATUS_NO_RELEASE;
            default -> STATUS_NETWORK_ERROR;
        };
    }

    private static String buildFailureText(boolean localUsable, String detail) {
        String d = nonNull(detail).trim();
        if (localUsable) {
            return d.isEmpty() ? "本地可用，更新检查失败" : "本地可用，更新检查失败（" + d + "）";
        }
        return d.isEmpty() ? "更新检查失败" : d;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
