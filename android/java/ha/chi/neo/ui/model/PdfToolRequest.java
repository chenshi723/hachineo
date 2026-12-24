package ha.chi.neo.ui.model;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A typed form, not arbitrary commands or endpoint parameters. The gateway still validates all paths. */
public record PdfToolRequest(Operation operation, List<String> files, String dest, String pages,
                             int angle, String quality, int dpi, String format) {
    public enum Operation {
        MERGE("merge", "合并 PDF"), EXTRACT("extract", "提取页面"), SPLIT("split", "拆成单页"),
        ROTATE("rotate", "旋转页面"), COMPRESS("compress", "压缩 PDF"), IMAGES("images", "PDF 转图片");
        private final String id, label;
        Operation(String id, String label) { this.id = id; this.label = label; }
        public String id() { return id; }
        public String label() { return label; }
        public boolean needsPages() { return this == EXTRACT || this == SPLIT || this == ROTATE || this == IMAGES; }
    }
    public PdfToolRequest { files = List.copyOf(files); }

    public static boolean file(String input) {
        ToolDocument doc = ToolDocument.of(input);
        return doc != null && doc.kind() == ToolDocument.Kind.PDF && absolute(input);
    }

    public static boolean absolute(String value) {
        if (value == null || !value.startsWith("/") || value.length() < 2 || value.length() > 4096
                || value.indexOf('\\') >= 0 || value.codePoints().anyMatch(Character::isISOControl)) return false;
        for (String piece : value.substring(1).split("/", -1)) {
            if (piece.isEmpty() || piece.equals(".") || piece.equals("..")) return false;
        }
        return true;
    }

    public Map<String, Object> body() {
        if (operation == Operation.MERGE ? files.size() < 2 || files.size() > 20 : files.size() != 1) {
            throw new IllegalArgumentException("files");
        }
        if (files.stream().anyMatch(path -> !file(path)) || new HashSet<>(files).size() != files.size()) throw new IllegalArgumentException("files");
        if (!absolute(dest)) throw new IllegalArgumentException("destination");
        Map<String, Object> b = new LinkedHashMap<>(Map.of("operation", operation.id(), "files", files, "dest", dest));
        if (operation.needsPages()) {
            if (pages.length() > 4000 || !validPages(pages)) throw new IllegalArgumentException("pages");
            b.put("pages", pages);
        }
        if (operation == Operation.ROTATE) {
            if (angle != 90 && angle != 180 && angle != 270) throw new IllegalArgumentException("angle");
            b.put("angle", angle);
        } else if (operation == Operation.COMPRESS) {
            if (!List.of("screen", "ebook", "printer").contains(quality)) throw new IllegalArgumentException("quality");
            b.put("quality", quality);
        } else if (operation == Operation.IMAGES) {
            if (dpi != 72 && dpi != 150 || !List.of("png", "jpeg").contains(format)) throw new IllegalArgumentException("image-options");
            b.put("dpi", dpi); b.put("format", format);
        }
        return b;
    }

    private static boolean validPages(String text) {
        if (text.trim().isEmpty()) return true;
        for (String p : text.split(",", -1)) {
            String[] parts = p.trim().split("\\s*-\\s*", -1);
            if (parts.length > 2 || !parts[0].matches("[1-9][0-9]{0,3}")) return false;
            if (parts.length == 2 && (!parts[1].matches("[1-9][0-9]{0,3}") || Integer.parseInt(parts[1]) < Integer.parseInt(parts[0]))) return false;
        }
        return true;
    }

    public static boolean jobId(String id) { return id != null && id.matches("[0-9a-f]{24}"); }
}
