package ha.chi.neo.ui.model;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 扩展页纯 JVM 生命周期状态机与策略（H09/H10/M05/M09/M10/M11，零 android.* 依赖，≤ 300 行）：
 * - RevisionSnapshot：不可拆分 (items, revision) 快照，409 永不单独升级旧列表修订号；
 * - CommandContextState：项目切换立即失效旧指令行与弹窗，绑定 workspace/scope/代次防跨项目误改删；
 * - OffStatusState：区分已知为空与读取失败，保留最后成功值并暂禁启停开关；
 * - DialogInteractionGate：所有弹窗/异步详情/离页共享交互代次，防迟到详情关掉新表单；
 * - dependentSectionsFor：变更到扩展关联区域的失效映射表。
 */
public final class ExtLifecyclePolicy {
    private ExtLifecyclePolicy() {}

    /** 变更类型 → 需要联动的扩展页关联区域（M09）。 */
    public static List<String> dependentSectionsFor(String mutationKind) {
        if (mutationKind == null) return List.of();
        return switch (mutationKind) {
            case "plugin" -> List.of("skills");
            case "comp_toggle", "comp_remove", "comp_install_done" -> List.of("skills", "mcp");
            case "mod_done" -> List.of("comp");
            default -> List.of();
        };
    }

    /** 不可拆分 (items, revision) 列表快照（H09）：409 标只读待刷新，仅同代 GET 成功才更新修订号并解除只读。 */
    public static final class RevisionListState<T> {
        private List<T> items = List.of();
        private String revision = "";
        private boolean loaded;
        private boolean staleConflict;
        private String loadError = "";
        private int loadSeq;

        public int beginLoad() { return ++loadSeq; }
        public int currentLoadSeq() { return loadSeq; }
        public void invalidateLoads() { loadSeq++; }

        public boolean onLoadSuccess(int seq, List<T> nextItems, String nextRev) {
            if (seq != loadSeq) return false;
            this.items = nextItems == null ? List.of() : List.copyOf(nextItems);
            this.revision = nextRev == null ? "" : nextRev;
            this.loaded = true;
            this.staleConflict = false;
            this.loadError = "";
            return true;
        }

        public boolean onLoadFailure(int seq, String err) {
            if (seq != loadSeq) return false;
            this.loaded = true;
            this.loadError = err == null ? "" : err;
            // 若此前因 409 处于待刷新态，刷新失败必须维持只读待刷新，绝不把旧列表解锁或升级版本
            return true;
        }

        /** 收到 409 冲突：绝不把响应里的最新 revision 配给旧列表，标记只读待刷新并等待同代 GET 成功。 */
        public void markConflictStale() {
            this.staleConflict = true;
        }

        public List<T> items() { return items; }
        public String revision() { return revision; }
        public boolean loaded() { return loaded; }
        public boolean staleConflict() { return staleConflict; }
        public String loadError() { return loadError; }
        public boolean canMutateRow() { return loaded && !staleConflict; }
    }

    /** 编辑弹窗遇到 409 后的二次详情刷新裁决（M05 + H09）：绝不把 EIO/读取失败当已删除关闭草稿。 */
    public enum ConflictDetailAction { DISMISS_DELETED, APPLY_REFRESHED, KEEP_DRAFT_RETRY }

    public static ConflictDetailAction decideConflictDetailAction(boolean detailOk, boolean hasDetail, boolean notFound) {
        if (notFound) return ConflictDetailAction.DISMISS_DELETED;
        if (detailOk && hasDetail) return ConflictDetailAction.APPLY_REFRESHED;
        return ConflictDetailAction.KEEP_DRAFT_RETRY;
    }

    /** 跨项目常用指令上下文守卫（H10）：切项目立即清空旧行并递增代次，提交/删除前复核上下文未漂移。 */
    public static final class CommandContextState {
        private ExtManageModels.CommandsResponse data = ExtManageModels.CommandsResponse.EMPTY;
        private String observedHostWorkspace = "";
        private String activeWorkspace = "";
        private boolean hasObserved;
        private boolean loaded;
        private String loadError = "";
        private int loadSeq;
        private int contextGen;

        public record BoundTarget(int contextGen, String workspace, String scope, String itemName) {}

        /** 切换或进入工作区时调用：若规范化工作区变化，立刻清空旧行、置未加载并递增上下文代次；默认空工作区重载不误判切项目。 */
        public boolean onWorkspaceObserved(String rawWorkspace) {
            String norm = ExtManageModels.normalizeWorkspaceKey(rawWorkspace);
            if (!hasObserved) {
                hasObserved = true;
                observedHostWorkspace = norm;
                activeWorkspace = norm;
                if (!norm.isEmpty()) { contextGen++; return true; }
                return false;
            }
            if (norm.equals(observedHostWorkspace)) return false;
            if (observedHostWorkspace.isEmpty() && !norm.isEmpty() && norm.equals(activeWorkspace)) {
                observedHostWorkspace = norm;
                return false;
            }
            observedHostWorkspace = norm;
            activeWorkspace = norm;
            data = ExtManageModels.CommandsResponse.EMPTY;
            loaded = false;
            loadError = "";
            loadSeq++;
            contextGen++;
            return true;
        }

        public int beginLoad(String rawWorkspace) {
            onWorkspaceObserved(rawWorkspace);
            return ++loadSeq;
        }

        public void invalidateLoads() { loadSeq++; }

        public boolean onLoadSuccess(int seq, ExtManageModels.CommandsResponse next) {
            if (seq != loadSeq || next == null) return false;
            String respWs = ExtManageModels.normalizeWorkspaceKey(next.workspace());
            if (!activeWorkspace.isEmpty() && !respWs.isEmpty() && !respWs.equals(activeWorkspace)) {
                activeWorkspace = respWs;
                contextGen++;
            } else if (activeWorkspace.isEmpty() && !respWs.isEmpty()) {
                activeWorkspace = respWs;
            }
            data = next;
            loaded = true;
            loadError = "";
            return true;
        }

        public boolean onLoadFailure(int seq, String err) {
            if (seq != loadSeq) return false;
            loadError = err == null ? "" : err;
            return true;
        }

        public BoundTarget bindRow(String scope, String itemName) {
            String ws = !data.workspace().isEmpty() ? data.workspace() : activeWorkspace;
            return new BoundTarget(contextGen, ExtManageModels.normalizeWorkspaceKey(ws),
                "project".equals(scope) ? "project" : "user", itemName == null ? "" : itemName);
        }

        /** 提交保存或确认删除前校验：上下文代次与当前工作区必须与打开行/弹窗时严格一致。 */
        public boolean isTargetStillValid(BoundTarget target, String currentRawWorkspace) {
            if (target == null || target.contextGen() != contextGen) return false;
            if (!"project".equals(target.scope())) return true;
            String cur = ExtManageModels.normalizeWorkspaceKey(currentRawWorkspace);
            if (!cur.isEmpty() && !target.workspace().isEmpty() && !cur.equals(target.workspace())) return false;
            return activeWorkspace.isEmpty() || target.workspace().isEmpty() || activeWorkspace.equals(target.workspace());
        }

        public ExtManageModels.CommandsResponse data() { return data; }
        public boolean loaded() { return loaded; }
        public String loadError() { return loadError; }
        public String activeWorkspace() { return activeWorkspace; }
        public int contextGen() { return contextGen; }
    }

    /** 停用名单状态机（M10）：区分“已知为空”与“读取失败/未知”，失败保留上次值并暂禁切换开关。 */
    public static final class OffListState {
        private Set<String> offIds = Set.of();
        private boolean known;
        private boolean stale;
        private String error = "";

        public void onSuccess(Set<String> next) {
            this.offIds = next == null ? Set.of() : Set.copyOf(next);
            this.known = true;
            this.stale = false;
            this.error = "";
        }

        public void onFailure(String err) {
            this.stale = true;
            this.error = (err == null || err.isEmpty()) ? "?" : err;
        }

        public Set<String> offIds() { return offIds; }
        public boolean known() { return known; }
        public boolean stale() { return stale; }
        public String error() { return error; }
        public boolean canToggle() { return known && !stale; }
    }

    /** 扩展页弹窗与异步详情共享交互代次（M11）：任何开窗/关窗/离页都会使迟到的旧详情回调失效。 */
    public static final class DialogInteractionGate {
        private int gen;
        private boolean dialogShowing;

        public int beginAsyncDetail() { return ++gen; }
        public int onDialogOpened() { dialogShowing = true; return ++gen; }
        public void onDialogDismissed() { dialogShowing = false; gen++; }
        public void onLeave() { dialogShowing = false; gen++; }
        public boolean canPresentDetail(int token, boolean pageVisible, boolean saving) {
            return pageVisible && !saving && !dialogShowing && token == gen;
        }
        public int currentGen() { return gen; }
        public boolean isDialogShowing() { return dialogShowing; }
    }

    /** 关联刷新去重队列（M09）：离页只保留脏标记，在页时立即取出刷新集合。 */
    public static final class DirtySectionTracker {
        private final Set<String> dirty = new LinkedHashSet<>();

        public List<String> recordMutation(String mutationKind, boolean pageVisible) {
            List<String> deps = dependentSectionsFor(mutationKind);
            if (deps.isEmpty()) return List.of();
            if (!pageVisible) {
                dirty.addAll(deps);
                return List.of();
            }
            dirty.removeAll(deps);
            return deps;
        }

        public List<String> drainOnEnter() {
            if (dirty.isEmpty()) return List.of();
            List<String> out = List.copyOf(dirty);
            dirty.clear();
            return out;
        }

        public Set<String> pendingDirty() { return Set.copyOf(dirty); }
    }
}
