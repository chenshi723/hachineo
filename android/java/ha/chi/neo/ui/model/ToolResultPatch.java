package ha.chi.neo.ui.model;

/** 跨页或增量回填的 tool_result 补丁。 */
public record ToolResultPatch(String id, boolean ok, boolean cancelled, String text) {
    public ToolResultPatch {
        id = id == null ? "" : id;
        text = text == null ? "" : text;
    }
}
