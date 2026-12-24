package ha.chi.neo.ui.model;

import java.util.Locale;

/** 工具组内的单个步骤条目（思考 / 工具调用 / 钩子上下文）。 */
public record ToolEntry(
    String id,
    String kind,
    String name,
    String summary,
    String inputPreview,
    String outputPreview,
    String status
) {
    /** 单次扫描提取的路径与起始行号，避免流式截断 JSON 反复抛异常。 */
    public record InputLoc(String path, int startLine) {
        public static final InputLoc EMPTY = new InputLoc("", 0);
    }

    private static final String[] PATH_KEYS = {
        "Path", "TargetFile", "AbsolutePath", "ScriptPath", "file_path", "notebook_path", "path"
    };
    private static final String[] START_LINE_KEYS = { "StartLine", "start_line" };

    public ToolEntry {
        id = id == null ? "" : id;
        kind = kind == null ? "tool" : kind;
        name = name == null ? "" : name;
        summary = summary == null ? "" : summary;
        inputPreview = inputPreview == null ? "" : inputPreview;
        outputPreview = outputPreview == null ? "" : outputPreview;
        status = status == null ? "done" : status;
    }

    public ToolEntry withResult(boolean ok, boolean cancelled, String output) {
        String st = cancelled ? "cancelled" : (ok ? "done" : "error");
        return new ToolEntry(id, kind, name, summary, inputPreview, output == null ? "" : output, st);
    }

    public boolean isThinking() {
        return "thinking".equals(kind) || "think".equals(kind);
    }

    public boolean isRunning() { return "running".equals(status); }

    public boolean isBackground() { return "background".equals(status); }

    public boolean isInterrupted() { return "interrupted".equals(status); }

    public boolean isUnknown() { return "unknown".equals(status); }

    public boolean isError() { return "error".equals(status) || "failed".equals(status); }

    public boolean isDone() { return "done".equals(status) || "completed".equals(status); }

    public String category() {
        if (isThinking()) return "thinking";
        String n = name.toLowerCase(Locale.ROOT);
        if (n.equals("todowrite") || n.equals("update_steps") || n.equals("ask_question")
            || n.equals("askuserquestion") || n.equals("exitplanmode")
            || n.equals("send_message") || n.equals("invoke_subagent")
            || n.equals("run_workflow") || n.equals("manage_task") || n.equals("schedule")) {
            return "other";
        }
        if (n.equals("read_url_content") || n.equals("webfetch") || n.equals("search_web")
            || n.equals("websearch") || n.equals("find_by_name") || n.equals("list_dir") || n.equals("ls")
            || n.contains("web") || n.contains("fetch")
            || n.contains("grep") || n.contains("glob") || n.contains("search")) {
            return "search";
        }
        if (n.contains("bash") || n.contains("shell") || n.contains("command") || n.equals("read_terminal")) {
            return "shell";
        }
        if (n.contains("read") || n.equals("view_file") || n.equals("view_file_outline") || n.equals("view_code_item")) {
            return "read";
        }
        if (n.contains("edit") || n.contains("write") || n.contains("replace_file")) {
            return "edit";
        }
        return "other";
    }

    public String targetPath() {
        String s = firstLineTrimmed(summary);
        if (!s.isEmpty() && !s.endsWith("…")) return s;
        String fromInput = inputPath();
        if (!fromInput.isEmpty()) return fromInput;
        if (!s.isEmpty()) return s;
        return firstLineTrimmed(inputPreview);
    }

    /**
     * 单遍轻量顶层 JSON 扫描：一次提取最高优先级路径与起始行号，兼容完整 JSON 与流式截断 JSON，
     * 零 MiniJson.parse 异常开销，同时屏蔽嵌套对象/字符串内的同名干扰键。
     */
    public InputLoc inputLocation() {
        return ToolInputJsonScanner.extract(inputPreview, PATH_KEYS, START_LINE_KEYS);
    }

    /** 直接从工具参数 JSON（含超长截断 JSON 兜底）提取完整原路径，避免展示摘要被 90 字截断或受 cwd 影响。 */
    public String inputPath() {
        return inputLocation().path();
    }

    /** 从工具参数 JSON 提取起始行号（StartLine / start_line），无则返回 0。 */
    public int inputStartLine() {
        return inputLocation().startLine();
    }

    /** 失败结果是否为明确的文件不存在错误（避免对不存在的文件仍挂可点 ↗）。 */
    public boolean isNotFoundError() {
        if (!isError()) return false;
        String out = outputPreview.toLowerCase(Locale.ROOT);
        return out.contains("file does not exist")
            || out.contains("no such file")
            || out.contains("enoent")
            || out.contains("not found");
    }

    private static String firstLineTrimmed(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int nl = raw.indexOf('\n');
        return (nl >= 0 ? raw.substring(0, nl) : raw).trim();
    }
}
