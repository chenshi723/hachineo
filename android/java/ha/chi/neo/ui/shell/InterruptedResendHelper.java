package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.net.NativeDrawerClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 新会话中断消息重发恢复规划器（#2）：
 * 仅在当前仍为新会话（sessionId 为空）且中断记录携带 req 时恢复项目绑定与模型 pin，
 * 并统一判断截断提示条件。
 */
public final class InterruptedResendHelper {
    private InterruptedResendHelper() {}

    public record ResendPlan(
        boolean restoreProject, String projectId, String projectPath, String projectName,
        boolean restorePin, Map<String, String> pin, boolean showTextCutNotice
    ) {
        static final ResendPlan NONE = new ResendPlan(false, "", "", "", false, Map.of(), false);
    }

    static ResendPlan plan(
        String curSid,
        LiveStatusModels.InterruptedRun run,
        List<NativeDrawerClient.ProjectItem> projects,
        boolean hasText
    ) {
        if (run == null) return ResendPlan.NONE;
        boolean showCut = hasText && run.textCut();
        boolean isNewCtx = (curSid == null || curSid.isEmpty()) && run.sessionId().isEmpty();
        if (!isNewCtx) {
            return new ResendPlan(false, "", "", "", false, Map.of(), showCut);
        }
        String pid = run.projectId();
        boolean restoreProj = !pid.isEmpty();
        String pPath = "", pName = "";
        if (restoreProj) {
            NativeDrawerClient.ProjectItem found = WorkspaceProjectBinding.findProjectById(projects, pid);
            if (found != null) {
                pPath = found.path();
                pName = found.name();
            }
        }
        Map<String, String> pin = run.pin();
        boolean restorePin = pin != null && !pin.isEmpty();
        return new ResendPlan(
            restoreProj, pid, pPath, pName, restorePin,
            restorePin ? new LinkedHashMap<>(pin) : Map.of(), showCut);
    }

    static String continueIdem(String runId) {
        String raw = runId == null ? "" : runId;
        StringBuilder sb = new StringBuilder(raw.length() + 10);
        sb.append("intr_cont_");
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-';
            sb.append(ok ? c : '_');
        }
        String full = sb.toString();
        if (full.length() <= 64) return full;
        return full.substring(0, 54) + "_" + shortHexHash(raw);
    }

    private static String shortHexHash(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                int v = digest[i] & 0xFF;
                if (v < 16) hex.append('0');
                hex.append(Integer.toHexString(v));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException unreachable) {
            return String.format(Locale.ROOT, "%08x", raw.hashCode());
        }
    }
}
