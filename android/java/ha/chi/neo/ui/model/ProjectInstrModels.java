package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 纯 JVM 多目标项目说明与乐观锁保存结果模型（零 Android 依赖，配合 ProjectModels 与 NativePagesClient）。 */
public final class ProjectInstrModels {
    private ProjectInstrModels() {}

    public record InstrSource(String targetId, String name, boolean editable, boolean exists, String revision) {
        public InstrSource {
            targetId = UiBlock.safe(targetId);
            name = UiBlock.safe(name);
            revision = UiBlock.safe(revision);
        }
    }

    public record InstrSaveResult(
        boolean ok,
        boolean conflict,
        String revision,
        String currentRevision,
        boolean exists,
        List<InstrSource> sources,
        String error
    ) {
        public InstrSaveResult {
            revision = UiBlock.safe(revision);
            currentRevision = UiBlock.safe(currentRevision);
            sources = sources == null ? List.of() : List.copyOf(sources);
            error = UiBlock.safe(error);
        }
    }

    public static List<InstrSource> parseSources(Object raw) {
        List<Object> arr = MiniJson.asArr(raw);
        if (arr.isEmpty()) return List.of();
        List<InstrSource> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> m = MiniJson.asObj(o);
            String tid = MiniJson.str(m, "targetId", "");
            if (tid.isEmpty()) continue;
            out.add(new InstrSource(
                tid,
                MiniJson.str(m, "name", tid),
                MiniJson.bool(m, "editable", false),
                MiniJson.bool(m, "exists", false),
                MiniJson.str(m, "revision", "")
            ));
        }
        return out;
    }

    public static InstrSource findSource(List<InstrSource> sources, String targetId) {
        if (sources == null || targetId == null || targetId.isEmpty()) return null;
        for (InstrSource s : sources) {
            if (targetId.equals(s.targetId())) return s;
        }
        return null;
    }

    public static String defaultTargetId(boolean isCodex) {
        return isCodex ? "agents" : "gemini";
    }
}
