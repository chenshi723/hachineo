package ha.chi.neo.ui.model;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/**
 * 纯 JVM 行为回归测试：覆盖扩展页生命周期状态机（H09/H10/M01/M05/M09/M10/M11）、
 * Codex 工具权限别名归一化（M07）与预览 HTML5 头注入/外开交接策略（H11/M02/L02）。
 */
public final class ExtLifecycleAndPreviewPolicyTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testRevisionListStateConflictAndRecovery();
        testConflictDetailAction();
        testCommandContextStateSwitchAndStaleRejection();
        testOffListStateFailurePreservation();
        testDialogInteractionGate();
        testDirtySectionTrackerAndDependencies();
        testMcpDroppedEnvOnHttpSwitch();
        testCodexToolPermAliasNormalization();
        testPreviewHtml5TokenizerAndEncodingGate();
        testPreviewHandoffPathAndVisibilityGuard();
        System.out.println("PASS ExtLifecycleAndPreviewPolicyTest (" + passed + " assertions)");
    }

    private static void testRevisionListStateConflictAndRecovery() {
        ExtLifecyclePolicy.RevisionListState<String> st = new ExtLifecyclePolicy.RevisionListState<>();
        check(!st.loaded() && !st.staleConflict() && !st.canMutateRow(), "initial state not loaded and cannot mutate");

        int s1 = st.beginLoad();
        check(st.onLoadSuccess(s1, List.of("a", "b"), "rev-1"), "first load commits");
        check(st.loaded() && "rev-1".equals(st.revision()) && st.canMutateRow(), "loaded with rev-1 can mutate");

        // 409 冲突：只标只读，绝不升级旧列表的 revision
        st.markConflictStale();
        check(st.staleConflict() && !st.canMutateRow(), "409 conflict locks row actions");
        check("rev-1".equals(st.revision()), "409 conflict must not upgrade stale list revision");

        // 刷新失败（超时/断网）：保持只读与旧列表，不误清 staleConflict
        int s2 = st.beginLoad();
        check(st.onLoadFailure(s2, "timeout"), "refresh failure recorded");
        check(st.staleConflict() && !st.canMutateRow(), "failed refresh keeps stale read-only lock");
        check(List.of("a", "b").equals(st.items()) && "rev-1".equals(st.revision()), "failed refresh keeps previous list and revision");
        check("timeout".equals(st.loadError()), "loadError surfaced");

        // 并发乱序回包：新请求发出后旧请求返回必须被丢弃
        int s3 = st.beginLoad();
        int s4 = st.beginLoad();
        check(!st.onLoadSuccess(s3, List.of("stale"), "rev-old"), "older load seq rejected");
        check(st.staleConflict() && !st.canMutateRow(), "rejected older seq does not unlock");

        // 最新刷新成功：原子替换 items + rev-2 并解锁
        check(st.onLoadSuccess(s4, List.of("a", "c"), "rev-2"), "latest load commits");
        check(!st.staleConflict() && st.canMutateRow() && "rev-2".equals(st.revision()) && List.of("a", "c").equals(st.items()),
            "successful refresh atomically updates items and revision and unlocks");
    }

    private static void testConflictDetailAction() {
        check(ExtLifecyclePolicy.decideConflictDetailAction(false, false, true)
                == ExtLifecyclePolicy.ConflictDetailAction.DISMISS_DELETED,
            "notFound=true dismisses deleted MCP dialog");
        check(ExtLifecyclePolicy.decideConflictDetailAction(false, false, false)
                == ExtLifecyclePolicy.ConflictDetailAction.KEEP_DRAFT_RETRY,
            "transient EIO/timeout (notFound=false) preserves user draft for retry");
        check(ExtLifecyclePolicy.decideConflictDetailAction(true, true, false)
                == ExtLifecyclePolicy.ConflictDetailAction.APPLY_REFRESHED,
            "ok detail refreshes form");
        check(ExtLifecyclePolicy.decideConflictDetailAction(true, false, false)
                == ExtLifecyclePolicy.ConflictDetailAction.KEEP_DRAFT_RETRY,
            "ok without detail falls back to keep draft");
    }

    private static void testCommandContextStateSwitchAndStaleRejection() {
        ExtLifecyclePolicy.CommandContextState st = new ExtLifecyclePolicy.CommandContextState();
        ExtManageModels.CommandsResponse respA = ExtManageModels.parseCommands(
            "{\"workspace\":\"/ws/alpha\",\"user\":{\"items\":[]},\"project\":{\"dir\":\"/ws/alpha/.claude/commands\",\"items\":[{\"name\":\"deploy\",\"body\":\"alpha\"}]}}");
        ExtManageModels.CommandsResponse respB = ExtManageModels.parseCommands(
            "{\"workspace\":\"/ws/beta\",\"user\":{\"items\":[]},\"project\":{\"dir\":\"/ws/beta/.claude/commands\",\"items\":[{\"name\":\"deploy\",\"body\":\"beta\"}]}}");

        check(st.onWorkspaceObserved("/ws/alpha/"), "first workspace observation triggers context bind");
        check(!st.onWorkspaceObserved("/ws/alpha"), "trailing slash normalizes to same workspace");
        int seqA = st.beginLoad("/ws/alpha");
        check(st.onLoadSuccess(seqA, respA), "alpha load succeeds");
        check(st.loaded() && "/ws/alpha".equals(st.activeWorkspace()), "alpha data loaded");

        ExtLifecyclePolicy.CommandContextState.BoundTarget targetA = st.bindRow("project", "deploy");
        check(st.isTargetStillValid(targetA, "/ws/alpha/"), "target valid in alpha");

        // 切项目到 beta：立刻清空旧项目行并递增代次，使 alpha 的编辑/删除绑定失效
        int seqLateAlpha = st.beginLoad("/ws/alpha");
        check(st.onWorkspaceObserved("/ws/beta"), "switching to beta returns true");
        check(!st.loaded() && st.data().totalCount() == 0, "switching workspace immediately clears old project commands");
        check(!st.onLoadSuccess(seqLateAlpha, respA), "in-flight alpha response dropped after switching to beta");
        check(!st.isTargetStillValid(targetA, "/ws/beta"), "alpha bound target rejected in beta");
        check(!st.isTargetStillValid(targetA, "/ws/alpha"), "old epoch bound target rejected even if workspace string spoofed");

        // beta 正常加载并可操作
        int seqB = st.beginLoad("/ws/beta");
        check(st.onLoadSuccess(seqB, respB), "beta load succeeds");
        ExtLifecyclePolicy.CommandContextState.BoundTarget targetB = st.bindRow("project", "deploy");
        check(st.isTargetStillValid(targetB, "/ws/beta"), "beta target valid");
        check("/ws/beta".equals(targetB.workspace()) && "deploy".equals(targetB.itemName()), "bound target captures workspace & name");

        // 默认空工作区（""）重载不误判切项目，切到具体项目时立即清空
        ExtLifecyclePolicy.CommandContextState defSt = new ExtLifecyclePolicy.CommandContextState();
        check(!defSt.onWorkspaceObserved(""), "initial empty default workspace does not trigger switch");
        int seqDef = defSt.beginLoad("");
        check(defSt.onLoadSuccess(seqDef, respA), "default workspace load succeeds");
        int genBeforeReload = defSt.contextGen();
        check(!defSt.onWorkspaceObserved(""), "subsequent reload on default empty workspace must not clear rows or bump contextGen");
        check(defSt.loaded() && defSt.contextGen() == genBeforeReload, "default workspace rows and contextGen preserved across reloads");
        check(!defSt.onWorkspaceObserved("/ws/alpha"), "resolving default workspace to same explicit path does not wipe");
        check(defSt.onWorkspaceObserved("/ws/beta"), "switching from resolved default workspace to beta clears old rows");
        check(!defSt.loaded() && defSt.contextGen() > genBeforeReload, "switch to beta clears loaded flag and bumps contextGen");
    }

    private static void testOffListStateFailurePreservation() {
        ExtLifecyclePolicy.OffListState st = new ExtLifecyclePolicy.OffListState();
        check(!st.known() && !st.stale() && !st.canToggle() && st.offIds().isEmpty(), "initial off state unknown and disabled");

        // 首次加载 /api/ext/off 失败：绝不当作“全部启用”，保持未知并禁开关
        st.onFailure("timeout");
        check(!st.known() && st.stale() && !st.canToggle() && "timeout".equals(st.error()), "first failure marks stale and disables toggle");

        // 成功读取：停用 c1
        st.onSuccess(Set.of("c1"));
        check(st.known() && !st.stale() && st.canToggle() && st.offIds().contains("c1") && !st.offIds().contains("c2"), "success records off set");

        // 后续 /api/ext/off 单独失败：保留上次 c1，暂禁开关，绝不清空为全启用
        st.onFailure("HTTP 503");
        check(st.known() && st.stale() && !st.canToggle(), "subsequent failure pauses toggles");
        check(st.offIds().equals(Set.of("c1")), "subsequent failure retains last known disabled IDs");
        check("HTTP 503".equals(st.error()), "error message kept");

        // 恢复成功：刷新为最新集合并解锁
        st.onSuccess(Set.of("c2"));
        check(!st.stale() && st.canToggle() && !st.offIds().contains("c1") && st.offIds().contains("c2"), "recovery updates off set and unlocks");
    }

    private static void testDialogInteractionGate() {
        ExtLifecyclePolicy.DialogInteractionGate gate = new ExtLifecyclePolicy.DialogInteractionGate();
        int editAToken = gate.beginAsyncDetail();
        // 编辑 A 详情尚未返回，用户点了“添加 MCP”打开表单
        gate.onDialogOpened();
        check(!gate.canPresentDetail(editAToken, true, false), "stale detail callback blocked after Add form opened");
        gate.onDialogDismissed();
        check(!gate.canPresentDetail(editAToken, true, false), "stale detail callback still blocked after Add form dismissed");

        int editBToken = gate.beginAsyncDetail();
        check(gate.canPresentDetail(editBToken, true, false), "fresh detail callback allowed when visible and idle");
        check(!gate.canPresentDetail(editBToken, true, true), "blocked while saving");
        check(!gate.canPresentDetail(editBToken, false, false), "blocked while page hidden");

        gate.onDialogDismissed();
        check(!gate.canPresentDetail(editBToken, true, false), "blocked after dismiss/cancel");

        int editCToken = gate.beginAsyncDetail();
        gate.onLeave();
        check(!gate.canPresentDetail(editCToken, true, false), "blocked after leaving page");
    }

    private static void testDirtySectionTrackerAndDependencies() {
        check(List.of("skills").equals(ExtLifecyclePolicy.dependentSectionsFor("plugin")), "plugin invalidates skills");
        check(List.of("skills", "mcp").equals(ExtLifecyclePolicy.dependentSectionsFor("comp_toggle")), "comp_toggle invalidates skills+mcp");
        check(List.of("skills", "mcp").equals(ExtLifecyclePolicy.dependentSectionsFor("comp_remove")), "comp_remove invalidates skills+mcp");
        check(List.of("skills", "mcp").equals(ExtLifecyclePolicy.dependentSectionsFor("comp_install_done")), "comp_install_done invalidates skills+mcp");
        check(List.of("comp").equals(ExtLifecyclePolicy.dependentSectionsFor("mod_done")), "mod_done invalidates comp");
        check(ExtLifecyclePolicy.dependentSectionsFor("unknown").isEmpty(), "unknown event has no dependents");

        ExtLifecyclePolicy.DirtySectionTracker tr = new ExtLifecyclePolicy.DirtySectionTracker();
        // 离页期间只记脏标记不立即刷新
        check(tr.recordMutation("plugin", false).isEmpty(), "off-page mutation defers refresh");
        check(tr.recordMutation("comp_remove", false).isEmpty(), "second off-page mutation accumulates dirty");
        check(Set.of("skills", "mcp").equals(tr.pendingDirty()), "pendingDirty accumulates skills + mcp");
        check(List.of("skills", "mcp").equals(tr.drainOnEnter()), "drainOnEnter flushes accumulated dirty set once");
        check(tr.pendingDirty().isEmpty(), "drainOnEnter clears tracker");

        // 在页期间立即返回关联区域列表
        check(List.of("skills", "mcp").equals(tr.recordMutation("comp_toggle", true)), "on-page mutation refreshes immediately");
    }

    private static void testMcpDroppedEnvOnHttpSwitch() {
        List<String> env = List.of("API_KEY", "ORG_TOKEN", "DEBUG");
        check(List.of("API_KEY", "ORG_TOKEN").equals(
            ExtManageModels.droppedEnvOnHttpSwitch("http", env, Set.of("DEBUG"))),
            "switching stdio -> http warns about remaining non-dropped env vars");
        check(ExtManageModels.droppedEnvOnHttpSwitch("stdio", env, Set.of("DEBUG")).isEmpty(),
            "staying stdio does not warn about env vars");
    }

    private static void testCodexToolPermAliasNormalization() {
        // M07：与 gateway/gw/codex-turn-approval-payload.mjs 严格一致的别名归一化与大小写规则
        check("edit".equals(CapsModels.normalizeToolCategory("Write"))
            && "edit".equals(CapsModels.normalizeToolCategory("apply_patch"))
            && "edit".equals(CapsModels.normalizeToolCategory("ApplyPatch"))
            && "edit".equals(CapsModels.normalizeToolCategory("edit_file")),
            "edit category aliases unified");
        check("bash".equals(CapsModels.normalizeToolCategory("exec_command"))
            && "bash".equals(CapsModels.normalizeToolCategory("shell_command"))
            && "bash".equals(CapsModels.normalizeToolCategory("Bash"))
            && "bash".equals(CapsModels.normalizeToolCategory("run_command")),
            "bash category aliases unified");

        CapsModels.PermRules deniedCodex = new CapsModels.PermRules(List.of(), List.of(), List.of("Write", "exec_command"));
        check("deny".equals(CapsModels.toolPerm("apply_patch", "acceptEdits", deniedCodex)),
            "disallowedTools=[Write] denies apply_patch even under acceptEdits");
        check("deny".equals(CapsModels.toolPerm("edit_file", "acceptEdits", deniedCodex)),
            "disallowedTools=[Write] denies edit_file under acceptEdits");
        check("deny".equals(CapsModels.toolPerm("shell_command", "default", deniedCodex)),
            "disallowedTools=[exec_command] denies shell_command under default");
        check("deny".equals(CapsModels.toolPerm("Bash", "bypassPermissions", deniedCodex)),
            "disallowedTools=[exec_command] denies Bash even under bypassPermissions");
        check("deny".equals(CapsModels.toolPerm("APPLY_PATCH", "acceptEdits", deniedCodex)),
            "case-insensitive category matching");
        check("allow".equals(CapsModels.toolPerm("READ_FILE", "default", CapsModels.PermRules.EMPTY)),
            "case-insensitive READ_TOOLS matching for READ_FILE");
        check("allow".equals(CapsModels.toolPerm("imageView", "default", CapsModels.PermRules.EMPTY)),
            "case-insensitive READ_TOOLS matching for imageView");
        check("deny".equals(CapsModels.toolPerm("apply_patch", "acceptEdits", new CapsModels.PermRules(List.of(), List.of(), List.of("write_file")))),
            "write_file alias denies apply_patch");
        check("deny".equals(CapsModels.toolPerm("shell_command", "default", new CapsModels.PermRules(List.of(), List.of(), List.of("run_command")))),
            "run_command alias denies shell_command");

        // 有限范围规则（含括号）显示为 rule，绝不误推成无条件 allow
        CapsModels.PermRules scopedDeny = new CapsModels.PermRules(List.of(), List.of(), List.of("Write(secrets/*)"));
        check("rule".equals(CapsModels.toolPerm("apply_patch", "acceptEdits", scopedDeny)),
            "scoped Write(...) deny renders apply_patch as rule, not unconditional allow");
        CapsModels.PermRules scopedAllow = new CapsModels.PermRules(List.of("exec_command(ls *)"), List.of(), List.of());
        check("rule".equals(CapsModels.toolPerm("shell_command", "default", scopedAllow)),
            "scoped exec_command(...) allow renders shell_command as rule");

        // MCP 服务器前缀不误伤其他服务器，泛化 mcp 命中全部 mcp__*
        CapsModels.PermRules mcpScoped = new CapsModels.PermRules(List.of(), List.of(), List.of("mcp__gh"));
        check("deny".equals(CapsModels.toolPerm("mcp__gh__list_issues", "default", mcpScoped)),
            "mcp__gh denies its tools");
        check("ask".equals(CapsModels.toolPerm("mcp__other__read", "default", mcpScoped)),
            "mcp__gh does not deny unrelated mcp__other server");
        CapsModels.PermRules mcpAll = new CapsModels.PermRules(List.of(), List.of(), List.of("mcp"));
        check("deny".equals(CapsModels.toolPerm("mcp__other__read", "default", mcpAll)),
            "generic mcp deny blocks mcp__* tools");
    }

    private static void testPreviewHtml5TokenizerAndEncodingGate() {
        // 1) 属性内含 > 不得截断 <head> 标签
        String attrGt = "<!doctype html><html><head data-label='n > 0' title=\"a > b\"><script>ok()</script></head></html>";
        PreviewHandoffPolicy.HeadInsertResult r1 = PreviewHandoffPolicy.findHtmlHeadInsertOffset(attrGt.getBytes(StandardCharsets.UTF_8));
        check(r1.ok() && r1.offset() == attrGt.indexOf("<script>"),
            "quoted '>' inside <head> attributes must not split tag (got " + r1 + ")");

        // 2) 注释内假 <head> 被跳过
        String commentHead = "<!-- <head> --><!doctype html><html><head><title>t</title></head></html>";
        PreviewHandoffPolicy.HeadInsertResult r2 = PreviewHandoffPolicy.findHtmlHeadInsertOffset(commentHead.getBytes(StandardCharsets.UTF_8));
        check(r2.ok() && r2.offset() == commentHead.indexOf("<title>"), "commented <head> skipped");

        // 3) UTF-8 BOM + 无显式 <head>：插在 <html> 之后、<script> 之前
        byte[] bomPrefix = new byte[] { (byte) 0xEF, (byte) 0xBB, (byte) 0xBF };
        byte[] noHeadBody = "<html><script>first()</script></html>".getBytes(StandardCharsets.UTF_8);
        byte[] bomNoHead = new byte[bomPrefix.length + noHeadBody.length];
        System.arraycopy(bomPrefix, 0, bomNoHead, 0, bomPrefix.length);
        System.arraycopy(noHeadBody, 0, bomNoHead, bomPrefix.length, noHeadBody.length);
        PreviewHandoffPolicy.HeadInsertResult r3 = PreviewHandoffPolicy.findHtmlHeadInsertOffset(bomNoHead);
        check(r3.ok() && r3.offset() == bomPrefix.length + "<html>".length(), "UTF-8 BOM + no <head> inserts right after <html>");

        // 4) 既无 <html> 也无 <head>，首个即为 <script>：插在偏移 0
        PreviewHandoffPolicy.HeadInsertResult r4 = PreviewHandoffPolicy.findHtmlHeadInsertOffset("<script>early()</script>".getBytes(StandardCharsets.UTF_8));
        check(r4.ok() && r4.offset() == 0, "bare script page inserts at offset 0");

        // 5) 非 ASCII 兼容编码（UTF-16LE / UTF-16BE / NUL / ESC / <meta charset="utf-16">）一律拒绝（415）
        byte[] utf16le = new byte[] { (byte) 0xFF, (byte) 0xFE, '<', 0, 'h', 0 };
        byte[] utf16be = new byte[] { (byte) 0xFE, (byte) 0xFF, 0, '<', 0, 'h' };
        byte[] nulBytes = "<html>\0<head></head></html>".getBytes(StandardCharsets.ISO_8859_1);
        byte[] escBytes = "<html>\u001B$B<head></head></html>".getBytes(StandardCharsets.ISO_8859_1);
        byte[] metaUtf16 = "<html><head><meta charset=\"utf-16\"></head></html>".getBytes(StandardCharsets.UTF_8);
        check(!PreviewHandoffPolicy.findHtmlHeadInsertOffset(utf16le).ok(), "UTF-16LE BOM rejected");
        check(!PreviewHandoffPolicy.findHtmlHeadInsertOffset(utf16be).ok(), "UTF-16BE BOM rejected");
        check(!PreviewHandoffPolicy.findHtmlHeadInsertOffset(nulBytes).ok(), "NUL byte encoding rejected");
        check(!PreviewHandoffPolicy.findHtmlHeadInsertOffset(escBytes).ok(), "ISO-2022 ESC rejected");
        check(!PreviewHandoffPolicy.findHtmlHeadInsertOffset(metaUtf16).ok(), "meta charset=utf-16 rejected");

        // 6) 未闭合注释/标签安全拒绝；<script> 内的假 <meta charset="utf-16"> 字符串不误拒（与 preview.mjs 对齐）
        check(!PreviewHandoffPolicy.findHtmlHeadInsertOffset("<!-- unclosed".getBytes(StandardCharsets.UTF_8)).ok(), "unclosed comment rejected");
        check(!PreviewHandoffPolicy.findHtmlHeadInsertOffset("<html><head attr='x".getBytes(StandardCharsets.UTF_8)).ok(), "unclosed head tag rejected");
        String scriptWithFakeMeta = "<!doctype html><html><head><script>var s='<meta charset=\"utf-16\">';</script></head></html>";
        PreviewHandoffPolicy.HeadInsertResult rScriptMeta = PreviewHandoffPolicy.findHtmlHeadInsertOffset(scriptWithFakeMeta.getBytes(StandardCharsets.UTF_8));
        check(rScriptMeta.ok() && rScriptMeta.offset() == scriptWithFakeMeta.indexOf("<script>"),
            "fake <meta charset=utf-16> inside <script> string must not trigger false 415");
    }

    private static void testPreviewHandoffPathAndVisibilityGuard() {
        // M02：提取同源当前路径与拼回查询串/锚点
        URI origin = URI.create("https://abc123.preview.local");
        check("/parent.html".equals(PreviewHandoffPolicy.extractVirtualPreviewPath(
            origin, origin + "/parent.html?k=1#sec")), "extractVirtualPreviewPath strips query+fragment");
        check("/sub/%E6%B1%9F%E5%8D%97.html".equals(PreviewHandoffPolicy.extractVirtualPreviewPath(
            origin, origin + "/sub/%E6%B1%9F%E5%8D%97.html#h")), "preserves percent-encoded CJK path");
        check(PreviewHandoffPolicy.extractVirtualPreviewPath(origin, "https://evil.example/a.html") == null,
            "rejects foreign origin");

        URI granted = URI.create("http://127.0.0.1:9999/deadbeef/parent.html");
        check("http://127.0.0.1:9999/deadbeef/parent.html?k=1#sec".equals(
            PreviewHandoffPolicy.attachQueryAndFragment(granted, origin, origin + "/parent.html?k=1#sec")),
            "attachQueryAndFragment preserves query and fragment");

        // L02：切走标签页、销毁、导航切页、联网态变更或代次过期一律禁止唤起外部浏览器
        URI urlA = URI.create(origin + "/sub/a.html");
        URI urlB = URI.create(origin + "/parent.html");
        check(PreviewHandoffPolicy.canCommitExternalOpen(false, true, 5, 5, urlA, urlA, false, false),
            "matching visible/gen/url/net permits external open");
        check(!PreviewHandoffPolicy.canCommitExternalOpen(false, false, 5, 5, urlA, urlA, false, false),
            "hidden tab (setVisible(false)) blocks external open");
        check(!PreviewHandoffPolicy.canCommitExternalOpen(true, true, 5, 5, urlA, urlA, false, false),
            "disposed controller blocks external open");
        check(!PreviewHandoffPolicy.canCommitExternalOpen(false, true, 5, 6, urlA, urlA, false, false),
            "stale externalOpenGen blocks external open");
        check(!PreviewHandoffPolicy.canCommitExternalOpen(false, true, 5, 5, urlA, urlB, false, false),
            "navigated-away document blocks external open");
        check(!PreviewHandoffPolicy.canCommitExternalOpen(false, true, 5, 5, urlA, urlA, false, true),
            "changed net permission blocks external open");
    }
}
