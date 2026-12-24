package ha.chi.neo.ui.model;

import java.net.URI;
import java.util.Locale;
import java.util.Map;

/** Dev file-to-tool dispatch. Unrecognized files remain in the native code/Diff viewer. */
public record ToolDocument(Kind kind, String path) {
    public enum Kind { PDF, DOCX, SHEET, OFFICE, HTML }
    public static final long PDF_LIMIT = 256L << 20;
    public static final long OFFICE_LIMIT = 32L << 20;

    public static ToolDocument of(String path) {
        if (path == null || !path.startsWith("/") || path.length() > 4096 || path.indexOf(0) >= 0) return null;
        String name = WorkspaceFiles.name(path).toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        Kind kind = switch (dot < 0 ? "" : name.substring(dot + 1)) {
            case "pdf" -> Kind.PDF;
            case "docx", "docm", "dotx" -> Kind.DOCX;
            case "xlsx", "xls", "xlsb", "xlsm", "ods" -> Kind.SHEET;
            case "doc", "dot", "ppt", "pptx", "pps", "ppsx", "potx", "odt", "odp", "rtf",
                "wps", "et", "dps", "pages", "numbers" -> Kind.OFFICE;
            case "htm", "html" -> Kind.HTML;
            default -> null;
        };
        return kind == null ? null : new ToolDocument(kind, path);
    }

    public String name() { return WorkspaceFiles.name(path); }
    public String query() { return WorkspaceFiles.fileRequest(path).substring("/api/file".length()); }
    public String fileRequest() { return "/api/file" + query(); }
    public String statRequest() { return "/api/file/stat" + query(); }
    public Map<String, String> pathBody() { return Map.of("path", path); }

    /** Trust only the cache key minted by Office; never request the response URL verbatim. */
    public String convertedRequest(String replyUrl) {
        URI url = URI.create(replyUrl);
        if (url.isAbsolute() || url.getRawAuthority() != null || url.getRawFragment() != null
                || !"/api/office/pdf".equals(url.getRawPath()) || url.getRawQuery() == null) {
            throw new IllegalArgumentException("Invalid Office preview reply");
        }
        String key = "";
        for (String field : url.getRawQuery().split("&")) {
            if (field.matches("k=[0-9a-f]{20}")) {
                if (!key.isEmpty()) throw new IllegalArgumentException("Duplicate Office cache key");
                key = field.substring(2);
            }
        }
        if (key.isEmpty()) throw new IllegalArgumentException("Missing Office cache key");
        return "/api/office/pdf" + query() + "&k=" + key;
    }
}
