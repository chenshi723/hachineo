package ha.chi.neo.ui.model;

/** 权限确认卡块（支持增量决议状态与 Codex 审批元数据回填）。 */
public record PermCardBlock(
    String blockId,
    String msgId,
    String role,
    String permId,
    String toolName,
    String summary,
    String detail,
    String decision,
    boolean resolved,
    long serverEpoch,
    Boolean hasAlways,
    boolean isHumanCheckpoint,
    String cwd,
    String reason,
    String bootId
) implements UiBlock {
    public PermCardBlock(
        String blockId,
        String msgId,
        String role,
        String permId,
        String toolName,
        String summary,
        String detail,
        String decision,
        boolean resolved
    ) {
        this(blockId, msgId, role, permId, toolName, summary, detail, decision, resolved, 0L, null, false, "", "", "");
    }

    public PermCardBlock(
        String blockId,
        String msgId,
        String role,
        String permId,
        String toolName,
        String summary,
        String detail,
        String decision,
        boolean resolved,
        long serverEpoch,
        Boolean hasAlways,
        boolean isHumanCheckpoint,
        String cwd,
        String reason
    ) {
        this(blockId, msgId, role, permId, toolName, summary, detail, decision, resolved,
            serverEpoch, hasAlways, isHumanCheckpoint, cwd, reason, "");
    }

    public PermCardBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        permId = UiBlock.safe(permId);
        toolName = UiBlock.safe(toolName);
        summary = UiBlock.safe(summary);
        detail = UiBlock.safe(detail);
        decision = UiBlock.safe(decision);
        serverEpoch = Math.max(0L, serverEpoch);
        cwd = UiBlock.safe(cwd);
        reason = UiBlock.safe(reason);
        bootId = UiBlock.safe(bootId);
    }

    @Override public String blockType() { return "perm_card"; }

    @Override
    public String fallbackPlainText() {
        String st = resolved ? ("[" + decision + "] ") : "[待确认] ";
        return st + toolName + (summary.isEmpty() ? "" : ("：" + summary));
    }

    public PermCardBlock withDecision(String nextDecision, boolean nextResolved) {
        return new PermCardBlock(
            blockId, msgId, role, permId, toolName, summary, detail,
            nextDecision != null ? nextDecision : decision,
            nextResolved,
            serverEpoch, hasAlways, isHumanCheckpoint, cwd, reason, bootId
        );
    }

    public PermCardBlock withPatch(
        String nextDecision,
        boolean nextResolved,
        long nextServerEpoch,
        Boolean nextHasAlways,
        boolean nextHumanCheckpoint,
        String nextCwd,
        String nextReason
    ) {
        return withPatch(nextDecision, nextResolved, nextServerEpoch, nextHasAlways, nextHumanCheckpoint, nextCwd, nextReason, bootId);
    }

    public PermCardBlock withPatch(
        String nextDecision,
        boolean nextResolved,
        long nextServerEpoch,
        Boolean nextHasAlways,
        boolean nextHumanCheckpoint,
        String nextCwd,
        String nextReason,
        String nextBootId
    ) {
        return new PermCardBlock(
            blockId, msgId, role, permId, toolName, summary, detail,
            nextDecision != null ? nextDecision : decision,
            nextResolved,
            nextServerEpoch,
            nextHasAlways,
            nextHumanCheckpoint,
            nextCwd != null ? nextCwd : cwd,
            nextReason != null ? nextReason : reason,
            nextBootId != null ? nextBootId : bootId
        );
    }
}
