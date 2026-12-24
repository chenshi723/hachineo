package ha.chi.neo.ui.model;

import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * 开发工具包「校验（verify）」与「修复（repair）」状态与回执策略（R-130，纯 JVM 零 Android 依赖）：
 * 1. 逐状态只露出一个明确主入口，避免顶栏与工具包行重复/歧义按钮；
 * 2. 严格区分校验与修复的异步交接回执：HTTP 2xx ok=true 仅表示已交接（HANDED）或进行中（IN_PROGRESS），
 *    绝不假报完成（completed 恒为 false）；
 * 3. 管理确认取消、失败可重试与轮询恢复状态转换。
 */
public final class DevkitActionPolicy {
    private DevkitActionPolicy() {}

    public enum ActionKind { VERIFY, REPAIR }
    public enum ReceiptPhase { HANDED, IN_PROGRESS, FAILED }
    public enum SlotKind { NONE, APPLY_UPDATE, VERIFY, REPAIR }

    public record ActionReceipt(
        ActionKind kind, ReceiptPhase phase,
        boolean ok, boolean handed, boolean completed, String message, String error
    ) {
        public ActionReceipt {
            kind = kind == null ? ActionKind.VERIFY : kind;
            phase = phase == null ? ReceiptPhase.FAILED : phase;
            message = message == null ? "" : message;
            error = error == null ? "" : error;
            // 校验与修复均交由 Updater 后台线程执行，HTTP 回执绝不可假报完成
            completed = false;
        }
        public boolean isVerify() { return kind == ActionKind.VERIFY; }
        public boolean isRepair() { return kind == ActionKind.REPAIR; }
        public boolean inProgress() { return phase == ReceiptPhase.IN_PROGRESS; }
        public boolean shouldPoll() { return ok && handed; }
        public boolean canRetry() { return !ok || phase == ReceiptPhase.FAILED; }
    }

    public record ActionPlan(
        SlotKind primaryKind, String primaryLabelKey, boolean primaryEnabled,
        SlotKind secondaryKind, String secondaryLabelKey, boolean secondaryEnabled
    ) {
        public ActionPlan {
            primaryKind = primaryKind == null ? SlotKind.NONE : primaryKind;
            primaryLabelKey = primaryLabelKey == null ? "" : primaryLabelKey;
            secondaryKind = secondaryKind == null ? SlotKind.NONE : secondaryKind;
            secondaryLabelKey = secondaryLabelKey == null ? "" : secondaryLabelKey;
        }
        public boolean hasPrimary() { return primaryKind != SlotKind.NONE && !primaryLabelKey.isEmpty(); }
        public boolean hasSecondary() { return secondaryKind != SlotKind.NONE && !secondaryLabelKey.isEmpty(); }
    }

    public record ReceiptTransition(
        boolean handed, boolean shouldPoll, boolean mutated, boolean retryable, boolean rebuildErrorRow
    ) {}

    public static ActionReceipt failedReceipt(ActionKind kind, String error) {
        String err = error == null || error.isEmpty() ? "?" : error;
        return new ActionReceipt(kind, ReceiptPhase.FAILED, false, false, false, "", err);
    }

    /** 解析 /api/app/upd_verify 与 /api/app/upd_repair 响应，严格要求显式 ok:true 且绝不假报完成。 */
    public static ActionReceipt parseReceipt(
        ActionKind kind, String body, int statusCode, String fallbackErr, String inProgressHint
    ) {
        ActionKind k = kind == null ? ActionKind.VERIFY : kind;
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(
            body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.EXPLICIT_OK);
        if (!v.ok()) return failedReceipt(k, v.error());
        Map<String, Object> root = v.root();
        String msg = v.message();
        String st = root == null ? "" : MiniJson.str(root, "state", "");
        boolean alreadyBusy = (root != null && MiniJson.bool(root, "inProgress", false))
            || "in_progress".equalsIgnoreCase(st) || "busy".equalsIgnoreCase(st)
            || isInProgressText(msg, inProgressHint);
        ReceiptPhase phase = alreadyBusy ? ReceiptPhase.IN_PROGRESS : ReceiptPhase.HANDED;
        return new ActionReceipt(k, phase, true, true, false, msg, "");
    }

    private static boolean isInProgressText(String msg, String hint) {
        String m = msg == null ? "" : msg.trim();
        if (m.isEmpty()) return false;
        if ("进行中".equals(m) || "進行中".equals(m) || "in progress".equalsIgnoreCase(m)) return true;
        return hint != null && !hint.trim().isEmpty() && m.equalsIgnoreCase(hint.trim());
    }

    /** 逐状态唯一解析开发工具包主入口与非重复次入口：忙碌态零入口，损坏主修复，正常主校验，出错可重试。 */
    public static ActionPlan resolveActions(
        SettingsOpsModels.UpdateItem dk, SettingsOpsModels.UpdateVerify verify,
        ActionKind lastFailed, boolean actionBusy
    ) {
        if (dk == null || dk.isBusy()) {
            return new ActionPlan(SlotKind.NONE, "", false, SlotKind.NONE, "", false);
        }
        boolean en = !actionBusy;
        boolean installed = !dk.current().isEmpty();
        return switch (dk.state()) {
            case "missing", "ready" ->
                new ActionPlan(SlotKind.APPLY_UPDATE, "安装", en, SlotKind.NONE, "", false);
            case "available" ->
                new ActionPlan(SlotKind.APPLY_UPDATE, "下载并安装", en, SlotKind.NONE, "", false);
            case "damaged" -> new ActionPlan(
                SlotKind.REPAIR, "修复", en,
                installed ? SlotKind.VERIFY : SlotKind.NONE, installed ? "校验" : "", installed && en);
            case "uptodate", "unknown" -> installed
                ? new ActionPlan(SlotKind.VERIFY, "完整校验", en, SlotKind.REPAIR, "修复开发工具包", en)
                : new ActionPlan(SlotKind.NONE, "", false, SlotKind.NONE, "", false);
            case "error" -> resolveErrorActions(dk, verify, lastFailed, installed, en);
            default -> new ActionPlan(SlotKind.NONE, "", false, SlotKind.NONE, "", false);
        };
    }

    private static ActionPlan resolveErrorActions(
        SettingsOpsModels.UpdateItem dk, SettingsOpsModels.UpdateVerify verify,
        ActionKind lastFailed, boolean installed, boolean en
    ) {
        if (lastFailed == ActionKind.REPAIR) {
            return new ActionPlan(SlotKind.REPAIR, "重试", en,
                installed ? SlotKind.VERIFY : SlotKind.NONE, installed ? "校验" : "", installed && en);
        }
        if (lastFailed == ActionKind.VERIFY) {
            return new ActionPlan(SlotKind.VERIFY, "重试", en,
                installed ? SlotKind.REPAIR : SlotKind.NONE, installed ? "修复开发工具包" : "", installed && en);
        }
        if (!dk.latest().isEmpty()) {
            return new ActionPlan(SlotKind.APPLY_UPDATE, "重试", en,
                installed ? SlotKind.VERIFY : SlotKind.NONE, installed ? "校验" : "", installed && en);
        }
        if (verify != null && verify.hasProblems()) {
            return new ActionPlan(SlotKind.REPAIR, "修复", en,
                installed ? SlotKind.VERIFY : SlotKind.NONE, installed ? "校验" : "", installed && en);
        }
        if (installed) {
            return new ActionPlan(SlotKind.VERIFY, "完整校验", en, SlotKind.REPAIR, "修复开发工具包", en);
        }
        return new ActionPlan(SlotKind.REPAIR, "修复", en, SlotKind.NONE, "", false);
    }

    /** 区分校验与修复的异步交接 / 进行中 / 失败文案，交接绝不假报完成。 */
    public static String formatReceiptToast(ActionReceipt r, UnaryOperator<String> t) {
        if (r == null) return t.apply("失败");
        if (r.ok()) {
            if (!r.message().isEmpty()) return r.message();
            if (r.inProgress()) return t.apply("进行中");
            return r.isVerify()
                ? t.apply("开始核对")
                : (t.apply("修复开发工具包") + " · " + t.apply("进行中…"));
        }
        if (!r.error().isEmpty()) return r.error();
        return r.isVerify() ? t.apply("核对失败") : (t.apply("修复没开始：") + t.apply("失败"));
    }

    private static final Map<String, String> STATE_KEYS = Map.of(
        "uptodate", "已是最新", "available", "有新版本", "downloading", "下载中", "ready", "已下载，待安装", "installing", "安装中",
        "error", "出错", "unknown", "未检查", "verifying", "校验中", "damaged", "已损坏", "missing", "未安装");

    public static String stateLabelKey(String st) {
        String k = STATE_KEYS.get(st == null ? "" : st);
        return k != null ? k : (st == null ? "" : st);
    }

    public static String statePillKind(String st) {
        if ("error".equals(st) || "damaged".equals(st) || "missing".equals(st)) return "err";
        if ("uptodate".equals(st)) return "ok";
        return "unknown".equals(st) ? "neutral" : "warn";
    }

    public static String stageDetail(SettingsOpsModels.UpdateItem it) {
        if (it == null) return "";
        StringBuilder sb = new StringBuilder();
        int pct = it.progressPct();
        if ("downloading".equals(it.state()) && it.total() > 0L) {
            sb.append(SettingsOpsModels.formatBytes(it.done())).append(" / ")
                .append(SettingsOpsModels.formatBytes(it.total())).append(" · ").append(pct).append('%');
        } else if (("installing".equals(it.state()) || "verifying".equals(it.state())) && pct >= 0) {
            sb.append(pct).append('%');
        }
        if (!it.message().isEmpty()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(it.message());
        }
        return sb.toString();
    }

    /** 校验 / 修复动作状态机：管确认取消、在途互斥、失败重试与状态恢复。 */
    public static final class ActionController {
        private ActionKind inFlight;
        private ActionKind lastFailed;
        private boolean repairConfirmPending;

        public ActionKind inFlight() { return inFlight; }
        public ActionKind lastFailed() { return lastFailed; }
        public boolean isBusy() { return inFlight != null; }
        public boolean isRepairConfirmPending() { return repairConfirmPending; }

        public ActionPlan planFor(SettingsOpsModels.UpdateItem dk, SettingsOpsModels.UpdateVerify verify) {
            return resolveActions(dk, verify, lastFailed, inFlight != null);
        }

        public boolean beginVerify(SettingsOpsModels.UpdateItem dk) {
            if (inFlight != null || (dk != null && dk.isBusy())) return false;
            repairConfirmPending = false;
            inFlight = ActionKind.VERIFY;
            return true;
        }

        public boolean openRepairConfirm(SettingsOpsModels.UpdateItem dk) {
            if (inFlight != null || (dk != null && dk.isBusy())) return false;
            repairConfirmPending = true;
            return true;
        }

        public void cancelRepairConfirm() { repairConfirmPending = false; }

        public boolean confirmRepair(SettingsOpsModels.UpdateItem dk) {
            repairConfirmPending = false;
            if (inFlight != null || (dk != null && dk.isBusy())) return false;
            inFlight = ActionKind.REPAIR;
            return true;
        }

        public ReceiptTransition finishAction(ActionKind kind, ActionReceipt receipt, SettingsOpsModels.UpdateItem dk) {
            inFlight = null;
            if (receipt != null && receipt.shouldPoll()) {
                lastFailed = null;
                return new ReceiptTransition(true, true, true, false, false);
            }
            lastFailed = kind;
            boolean inErr = dk != null && "error".equals(dk.state());
            return new ReceiptTransition(false, true, false, true, inErr);
        }

        public void abortRejected(ActionKind kind) {
            inFlight = null;
            lastFailed = kind;
        }

        public void onStatusObserved(SettingsOpsModels.UpdateItem dk) {
            if (dk == null || !"error".equals(dk.state())) lastFailed = null;
        }
    }

    /** 返回普通更新项（App / CLI）的主操作按钮文案键；空串表示当前状态无主操作按钮。 */
    public static String primaryActionLabelKey(SettingsOpsModels.UpdateItem it) {
        if (it == null) return "";
        return switch (it.state()) {
            case "missing", "ready" -> "安装";
            case "available" -> it.isCli() ? "更新" : "下载并安装";
            case "damaged" -> "修复";
            case "error" -> (it.isCli() || !it.latest().isEmpty()) ? "重试" : "";
            default -> "";
        };
    }

    /** Codnexture 下 Codex CLI 处于已是最新或未知状态时展示幽灵「重新安装」按钮，便于随时强制重装或修复。 */
    public static boolean shouldShowCodexReinstall(SettingsOpsModels.UpdateItem it, boolean isCodex) {
        if (!isCodex || it == null || !it.isCli() || it.isBusy()) return false;
        String st = it.state();
        return "uptodate".equals(st) || "unknown".equals(st);
    }
}
