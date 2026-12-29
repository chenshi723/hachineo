package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯 JVM 会话标题去噪与附件概要提取助手（零 android.* 依赖）。
 */
public final class SessionTitleHelper {
    private static final Pattern SINGLE_PATH_WITH_EXT = Pattern.compile("^@(/[^\\r\\n@]+\\.[A-Za-z0-9]{1,8})$");
    private static final Pattern INLINE_ATTACH = Pattern.compile("(?:^|(?<=\\s))@(/[^\\s]+)");
    private static final Pattern GENERIC_MEDIA_STEM = Pattern.compile(
        "^(?:img|vid|pxl|dsc|screenshot|screenrecording|screen_recording|photo|image|video|audio|recording"
            + "|mmexport|wx_camera|file|clip|capture|tmp|temp|attachment|upload|media)[_\\-\\s0-9a-f]*$"
            + "|^[0-9a-f\\-]{8,}$",
        Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> IMG_EXTS = Set.of(
        "png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif", "svg", "ico");
    private static final Set<String> VID_EXTS = Set.of("mp4", "mov", "mkv", "webm", "avi", "m4v", "3gp");
    private static final Set<String> AUD_EXTS = Set.of("mp3", "wav", "m4a", "aac", "ogg", "opus", "flac");

    private record AttachInfo(String cleanBase, String kind, boolean generic) {}
    private record Parsed(List<AttachInfo> attaches, String rest) {}

    private SessionTitleHelper() {}

    public static String denoiseTitle(String raw) { return denoiseTitle(raw, null); }

    /** 把形如 `@/data/user/0/.../uploads/20261224-xxx.png` 的默认标题清洗为可读文件名或附件类型标签。 */
    public static String denoiseTitle(String raw, UnaryOperator<String> tr) {
        String flat = collapseSpaces(raw);
        if (flat.isEmpty()) return "";
        if (!flat.contains("@/")) return clamp(flat, 90);
        Parsed parsed = parse(flat);
        if (parsed.attaches.isEmpty()) return clamp(flat, 90);
        if (!parsed.rest.isEmpty()) return clamp(parsed.rest, 90);
        if (parsed.attaches.size() == 1) {
            AttachInfo a = parsed.attaches.get(0);
            if (!a.generic && !a.cleanBase.isEmpty()) return clamp(a.cleanBase, 90);
            return localize(singleKindLabel(a.kind), tr);
        }
        String kinds = summarizeKinds(parsed.attaches, tr);
        if (kinds.isEmpty()) return localize("文件附件", tr);
        if (kinds.contains("·")) return kinds;
        return localize(singleKindLabel(parsed.attaches.get(0).kind), tr);
    }

    public static String extractAttachmentSummary(String raw) { return extractAttachmentSummary(raw, null); }

    public static String extractAttachmentSummary(String raw, UnaryOperator<String> tr) {
        if (raw == null || !raw.contains("@/")) return "";
        Parsed parsed = parse(raw);
        return summarizeKinds(parsed.attaches, tr);
    }

    /** 由正在跑但尚未落盘的活会话构造干净摘要，确保首轮切到列表页也不会露出内部路径。 */
    public static SessionSummary fromLiveRun(LiveStatusModels.ActiveRunInfo r) {
        String raw = r.text() == null ? "" : r.text();
        String title = denoiseTitle(raw);
        if (title.isEmpty()) title = "新对话";
        return new SessionSummary(r.sessionId(), title, r.startedAt(), 0L, false, 0, r.cwd());
    }

    private static Parsed parse(String text) {
        String s = text == null ? "" : text.trim();
        Matcher single = SINGLE_PATH_WITH_EXT.matcher(s);
        if (single.matches()) return new Parsed(List.of(classify(single.group(1))), "");
        List<AttachInfo> list = new ArrayList<>();
        Matcher m = INLINE_ATTACH.matcher(s);
        StringBuilder rest = new StringBuilder();
        int last = 0;
        while (m.find()) {
            rest.append(s, last, m.start()).append(' ');
            list.add(classify(m.group(1)));
            last = m.end();
        }
        rest.append(s, last, s.length());
        return new Parsed(list, collapseSpaces(rest.toString()));
    }

    private static AttachInfo classify(String path) {
        String p = path == null ? "" : path;
        while (p.length() > 1 && (p.endsWith("/") || p.endsWith("\\"))) p = p.substring(0, p.length() - 1);
        int slash = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
        String rawBase = slash >= 0 ? p.substring(slash + 1) : p;
        String base = ComposerTextUtil.stripUploadStamp(rawBase);
        int dot = base.lastIndexOf('.');
        String ext = (dot >= 0 && dot + 1 < base.length()) ? base.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        String kind = IMG_EXTS.contains(ext) ? "image"
            : VID_EXTS.contains(ext) ? "video"
            : AUD_EXTS.contains(ext) ? "audio" : "file";
        String stem = dot > 0 ? base.substring(0, dot) : base;
        boolean generic = base.isEmpty() || GENERIC_MEDIA_STEM.matcher(stem).matches();
        return new AttachInfo(base, kind, generic);
    }

    private static String summarizeKinds(List<AttachInfo> attaches, UnaryOperator<String> tr) {
        if (attaches.isEmpty()) return "";
        Set<String> seen = new LinkedHashSet<>();
        for (AttachInfo a : attaches) seen.add(shortKindLabel(a.kind));
        StringBuilder sb = new StringBuilder();
        for (String zh : seen) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(localize(zh, tr));
        }
        return sb.toString();
    }

    private static String shortKindLabel(String kind) {
        return switch (kind) {
            case "image" -> "图片";
            case "video" -> "视频";
            case "audio" -> "音频";
            default -> "文件";
        };
    }

    private static String singleKindLabel(String kind) {
        return switch (kind) {
            case "image" -> "图片附件";
            case "video" -> "视频附件";
            case "audio" -> "音频附件";
            default -> "文件附件";
        };
    }

    private static String localize(String zh, UnaryOperator<String> tr) {
        if (tr == null) return zh;
        String out = tr.apply(zh);
        return (out == null || out.isEmpty()) ? zh : out;
    }

    private static String collapseSpaces(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.replaceAll("\\s+", " ").trim();
    }

    private static String clamp(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
