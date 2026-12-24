package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.WorkspaceGitModels;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 原生 Git 面板网关客户端（对标 gateway/gw/git.mjs）：
 * - 基于 DevBridgeClient 完成签名与 /__proof 自动续期（写操作绝不自动重试）
 * - 按规范仓库路径维护并发互斥锁，写/远端操作冲突立即抛出 GitBusyException (GIT_BUSY)
 * - 统一识别 HTTP 409 untrusted 风险清单与指纹确认（POST body.trust）
 */
public final class WorkspaceGitClient {
    public static final int REMOTE_TIMEOUT_MS = 185_000;
    public static final int LOCAL_TIMEOUT_MS = 65_000;
    private static final int MAX_TRUST_CACHE = 200;

    private static final ConcurrentHashMap<String, String> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> TRUSTED_FPS = new ConcurrentHashMap<>();

    private final Context context;

    public static final class GitBusyException extends IOException {
        public static final String CODE = "GIT_BUSY";
        private final String repoDir;
        private final String activeOp;

        public GitBusyException(String repoDir, String activeOp) {
            super(CODE + ": " + activeOp + " already running for " + repoDir);
            this.repoDir = repoDir == null ? "" : repoDir;
            this.activeOp = activeOp == null ? "" : activeOp;
        }
        public String code() { return CODE; }
        public String repoDir() { return repoDir; }
        public String activeOp() { return activeOp; }
    }

    public static final class UntrustedRepoException extends IOException {
        private final WorkspaceGitModels.UntrustedRepo untrusted;

        public UntrustedRepoException(WorkspaceGitModels.UntrustedRepo untrusted) {
            super(untrusted != null && !untrusted.message().isEmpty() ? untrusted.message() : "untrusted git repository");
            this.untrusted = untrusted;
        }
        public WorkspaceGitModels.UntrustedRepo untrusted() { return untrusted; }
    }

    @FunctionalInterface
    private interface LockedCall<T> {
        T run() throws IOException;
    }

    public WorkspaceGitClient(Context context) {
        this.context = context == null ? null : context.getApplicationContext();
    }

    public static String canonicalRepoKey(String dir) {
        String s = dir == null ? "" : dir.trim();
        while (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if ("/sdcard".equals(s)) return "/storage/emulated/0";
        if (s.startsWith("/sdcard/")) return "/storage/emulated/0" + s.substring(7);
        return s;
    }

    /**
     * 记录用户已确认的仓库风险指纹。
     * 注：gateway/gw/git.mjs 无独立 /api/git/trust 端点，信任通过下一次受控 POST 的 body.trust 字段提交，
     * 网关接受后记入其内存 GIT_TRUST；本方法同步缓存指纹供后续受控操作自动携带。
     */
    public void trustRepo(String dir, String fp) {
        String key = canonicalRepoKey(requireDir(dir));
        String clean = fp == null ? "" : fp.trim();
        if (clean.isEmpty()) {
            TRUSTED_FPS.remove(key);
            return;
        }
        if (TRUSTED_FPS.size() >= MAX_TRUST_CACHE && !TRUSTED_FPS.containsKey(key)) {
            TRUSTED_FPS.clear();
        }
        TRUSTED_FPS.put(key, clean);
    }

    public WorkspaceGitModels.Status status(String dir, String trustFp) throws IOException {
        String d = requireDir(dir);
        DevBridgeClient.FetchResult res = getGit("/api/git/status?dir=" + enc(d), d, trustFp);
        return WorkspaceGitModels.parseStatus(res.body());
    }

    public List<WorkspaceGitModels.Branch> branches(String dir, String trustFp) throws IOException {
        return branchesWithRemotes(dir, trustFp).branches();
    }

    public WorkspaceGitModels.BranchList branchesWithRemotes(String dir, String trustFp) throws IOException {
        String d = requireDir(dir);
        DevBridgeClient.FetchResult res = getGit("/api/git/branches?dir=" + enc(d), d, trustFp);
        return WorkspaceGitModels.parseBranchList(res.body());
    }

    public WorkspaceGitModels.DiffResult diff(String dir, String filePath, boolean staged, String trustFp) throws IOException {
        String d = requireDir(dir);
        StringBuilder q = new StringBuilder("/api/git/diff?dir=").append(enc(d));
        if (filePath != null && !filePath.trim().isEmpty()) q.append("&file=").append(enc(filePath.trim()));
        if (staged) q.append("&staged=1");
        DevBridgeClient.FetchResult res = getGit(q.toString(), d, trustFp);
        return WorkspaceGitModels.parseDiffResponse(res.body());
    }

    public WorkspaceGitModels.DiffResult diffCommit(String dir, String commitHash, String filePath, String trustFp) throws IOException {
        String d = requireDir(dir);
        String c = requireNonBlank(commitHash, "commit hash is required");
        StringBuilder q = new StringBuilder("/api/git/diff?dir=").append(enc(d)).append("&commit=").append(enc(c));
        if (filePath != null && !filePath.trim().isEmpty()) q.append("&file=").append(enc(filePath.trim()));
        DevBridgeClient.FetchResult res = getGit(q.toString(), d, trustFp);
        return WorkspaceGitModels.parseDiffResponse(res.body());
    }

    public List<WorkspaceGitModels.LogEntry> log(String dir, String filePath, int limit, String trustFp) throws IOException {
        return logPage(dir, filePath, limit, 0, trustFp).entries();
    }

    public WorkspaceGitModels.LogPage logPage(String dir, String filePath, int limit, int skip, String trustFp) throws IOException {
        String d = requireDir(dir);
        int n = Math.max(1, Math.min(200, limit <= 0 ? 50 : limit));
        int sk = Math.max(0, skip);
        StringBuilder q = new StringBuilder("/api/git/log?dir=").append(enc(d)).append("&n=").append(n).append("&skip=").append(sk);
        if (filePath != null && !filePath.trim().isEmpty()) q.append("&file=").append(enc(filePath.trim()));
        DevBridgeClient.FetchResult res = getGit(q.toString(), d, trustFp);
        return WorkspaceGitModels.parseLogPage(res.body());
    }

    public WorkspaceGitModels.CommitDetail show(String dir, String hash, String trustFp) throws IOException {
        String d = requireDir(dir);
        String c = requireNonBlank(hash, "commit hash is required");
        DevBridgeClient.FetchResult res = getGit("/api/git/show?dir=" + enc(d) + "&commit=" + enc(c), d, trustFp);
        return WorkspaceGitModels.parseShow(res.body());
    }

    public WorkspaceGitModels.Identity getIdentity(String dir, String trustFp) throws IOException {
        String d = requireDir(dir);
        DevBridgeClient.FetchResult res = rawGet("/api/git/identity?dir=" + enc(d), trustFp);
        if (res.statusCode() == 404) return new WorkspaceGitModels.Identity("", "", true);
        ensureReadOk(res, d);
        return WorkspaceGitModels.parseIdentity(res.body());
    }

    public WorkspaceGitModels.OpResult initRepo(String dir) throws IOException {
        String d = requireDir(dir);
        return withRepoLock(d, "init", () -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dir", d);
            return postOp("/api/git/init", d, body, "", LOCAL_TIMEOUT_MS);
        });
    }

    public WorkspaceGitModels.OpResult fetch(String dir, String trustFp) throws IOException {
        String d = requireDir(dir);
        return withRepoLock(d, "fetch", () -> postSimple(d, "/api/git/fetch", trustFp, REMOTE_TIMEOUT_MS));
    }

    public WorkspaceGitModels.OpResult pull(String dir, String trustFp) throws IOException {
        String d = requireDir(dir);
        return withRepoLock(d, "pull", () -> postSimple(d, "/api/git/pull", trustFp, REMOTE_TIMEOUT_MS));
    }

    public WorkspaceGitModels.OpResult push(String dir, boolean setUpstream, String trustFp) throws IOException {
        String d = requireDir(dir);
        return withRepoLock(d, "push", () -> {
            String fp = resolveTrust(d, trustFp);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dir", d);
            if (setUpstream) body.put("setUpstream", true);
            if (!fp.isEmpty()) body.put("trust", fp);
            return postOp("/api/git/push", d, body, fp, REMOTE_TIMEOUT_MS);
        });
    }

    public WorkspaceGitModels.OpResult switchBranch(String dir, String branch, boolean create, String trustFp) throws IOException {
        String d = requireDir(dir);
        String br = requireNonBlank(branch, "branch name is required");
        return withRepoLock(d, "switch", () -> {
            String fp = resolveTrust(d, trustFp);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dir", d);
            body.put("branch", br);
            body.put("create", create);
            if (!fp.isEmpty()) body.put("trust", fp);
            return postOp("/api/git/switch", d, body, fp, LOCAL_TIMEOUT_MS);
        });
    }

    public WorkspaceGitModels.OpResult commit(String dir, String message, List<String> files, String trustFp) throws IOException {
        String d = requireDir(dir);
        String fp = resolveTrust(d, trustFp);
        Map<String, Object> payload = WorkspaceGitModels.buildCommitPayload(d, message, files, fp);
        return withRepoLock(d, "commit", () -> postOp("/api/git/commit", d, payload, fp, LOCAL_TIMEOUT_MS));
    }

    public WorkspaceGitModels.OpResult discard(String dir, List<String> files, String trustFp) throws IOException {
        String d = requireDir(dir);
        if (files == null || files.isEmpty()) throw new IllegalArgumentException("files list is required");
        for (String f : files) {
            if (f == null || f.trim().isEmpty()) throw new IllegalArgumentException("discard file path cannot be blank");
        }
        return withRepoLock(d, "discard", () -> {
            String fp = resolveTrust(d, trustFp);
            String lastOutput = "";
            for (String f : files) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("dir", d);
                body.put("file", f);
                if (!fp.isEmpty()) body.put("trust", fp);
                WorkspaceGitModels.OpResult step = postOp("/api/git/discard", d, body, fp, LOCAL_TIMEOUT_MS);
                if (!step.ok()) return step;
                if (!step.output().isEmpty()) lastOutput = step.output();
            }
            return new WorkspaceGitModels.OpResult(true, lastOutput, "", null, "");
        });
    }

    public WorkspaceGitModels.OpResult setIdentity(String dir, String name, String email, boolean global, String trustFp) throws IOException {
        String d = requireDir(dir);
        String n = requireNonBlank(name, "user name is required");
        String em = requireNonBlank(email, "user email is required");
        return withRepoLock(d, "identity", () -> {
            String fp = resolveTrust(d, trustFp);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dir", d);
            body.put("name", n);
            body.put("email", em);
            body.put("global", global);
            if (!fp.isEmpty()) body.put("trust", fp);
            return postOp("/api/git/identity", d, body, fp, LOCAL_TIMEOUT_MS);
        });
    }

    private WorkspaceGitModels.OpResult postSimple(String dir, String path, String trustFp, int timeoutMs) {
        String fp = resolveTrust(dir, trustFp);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dir", dir);
        if (!fp.isEmpty()) body.put("trust", fp);
        return postOp(path, dir, body, fp, timeoutMs);
    }

    private WorkspaceGitModels.OpResult postOp(String path, String dir, Map<String, Object> payload, String sentTrust, int timeoutMs) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(context, path, payload, timeoutMs);
        if (res.statusCode() == 409) {
            WorkspaceGitModels.UntrustedRepo untrusted = WorkspaceGitModels.parseUntrusted(res.body(), dir);
            if (untrusted != null) {
                TRUSTED_FPS.remove(canonicalRepoKey(dir));
                return new WorkspaceGitModels.OpResult(false, "", untrusted.message(), untrusted, "untrusted");
            }
        }
        if (res.ok()) {
            if (sentTrust != null && !sentTrust.isEmpty()) trustRepo(dir, sentTrust);
            return parseSuccessOp(res.body());
        }
        return parseFailedOp(res);
    }

    private static WorkspaceGitModels.OpResult parseSuccessOp(String body) {
        if (body == null || body.trim().isEmpty()) return new WorkspaceGitModels.OpResult(true, "", "", null, "");
        try {
            Map<String, Object> o = MiniJson.asObj(MiniJson.parse(body));
            String err = MiniJson.str(o, "error", "");
            if (!err.isEmpty()) {
                return new WorkspaceGitModels.OpResult(false, "", MiniJson.str(o, "message", err), null, err);
            }
            String msg = MiniJson.str(o, "message", "");
            if (msg.isEmpty()) msg = MiniJson.str(o, "output", "");
            if (msg.isEmpty()) msg = MiniJson.str(o, "hash", "");
            if (msg.isEmpty()) msg = MiniJson.str(o, "branch", "");
            return new WorkspaceGitModels.OpResult(true, msg, "", null, "");
        } catch (IllegalArgumentException ignored) { /* 非 JSON 回执按成功正文返回 */ }
        return new WorkspaceGitModels.OpResult(true, body, "", null, "");
    }

    private static WorkspaceGitModels.OpResult parseFailedOp(DevBridgeClient.FetchResult res) {
        String code = "";
        String msg = "";
        if (res.body() != null && !res.body().trim().isEmpty()) {
            try {
                Map<String, Object> o = MiniJson.asObj(MiniJson.parse(res.body()));
                code = MiniJson.str(o, "code", "");
                String err = MiniJson.str(o, "error", "");
                msg = MiniJson.str(o, "message", "");
                if (code.isEmpty() && isMachineCode(err)) code = err;
                if (msg.isEmpty()) msg = err;
            } catch (IllegalArgumentException ignored) { /* 非 JSON 错误体回落到 FetchResult.error */ }
        }
        if (msg.isEmpty()) msg = res.error() != null && !res.error().isEmpty() ? res.error() : NativeHostBridge.t("操作失败");
        return new WorkspaceGitModels.OpResult(false, "", msg, null, code);
    }

    private DevBridgeClient.FetchResult getGit(String path, String dir, String trustFp) throws IOException {
        DevBridgeClient.FetchResult res = rawGet(path, trustFp);
        ensureReadOk(res, dir);
        return res;
    }

    private DevBridgeClient.FetchResult rawGet(String path, String trustFp) {
        String fp = trustFp == null ? "" : trustFp.trim();
        if (fp.isEmpty()) return DevBridgeClient.getJsonWithAutoRefresh(context, path, LOCAL_TIMEOUT_MS);
        return DevBridgeClient.requestWithHeaders(context, "GET", path, null, null, Map.of("X-Git-Trust", fp), LOCAL_TIMEOUT_MS);
    }

    private static void ensureReadOk(DevBridgeClient.FetchResult res, String dir) throws IOException {
        if (res.statusCode() == 409) {
            WorkspaceGitModels.UntrustedRepo untrusted = WorkspaceGitModels.parseUntrusted(res.body(), dir);
            if (untrusted != null) throw new UntrustedRepoException(untrusted);
        }
        if (res.ok()) return;
        String err = res.error();
        throw new IOException(err != null && !err.isEmpty() ? err : "HTTP " + res.statusCode());
    }

    private <T> T withRepoLock(String dir, String op, LockedCall<T> call) throws IOException {
        String key = canonicalRepoKey(dir);
        String active = IN_FLIGHT.putIfAbsent(key, op);
        if (active != null) throw new GitBusyException(dir, active);
        try {
            return call.run();
        } finally {
            IN_FLIGHT.remove(key, op);
        }
    }

    private String resolveTrust(String dir, String explicitFp) {
        if (explicitFp != null && !explicitFp.trim().isEmpty()) return explicitFp.trim();
        return TRUSTED_FPS.getOrDefault(canonicalRepoKey(dir), "");
    }

    private static boolean isMachineCode(String s) {
        if (s == null || s.isEmpty() || s.length() > 32) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) return false;
        }
        return true;
    }

    private static String requireDir(String dir) { return requireNonBlank(dir, "dir is required"); }
    private static String requireNonBlank(String value, String msg) {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(msg);
        return value.trim();
    }
    private static String enc(String value) {
        try { return URLEncoder.encode(value, "UTF-8"); }
        catch (UnsupportedEncodingException e) { throw new IllegalStateException(e); }
    }
}
