package ha.chi.neo.ui.model;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 纯 JVM Git 面板数据模型、JSON 契约与统一 Diff 解析器（对标 gateway/gw/git.mjs）。 */
public final class WorkspaceGitModels {
    public static final int DIFF_LINE_MAX = 4000;
    public static final int RISK_TEXT_MAX = 240;
    private static final int RISK_LIST_MAX = 50;
    private static final Pattern HUNK_1 = Pattern.compile("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@(.*)$");
    private static final Pattern HUNK_2 = Pattern.compile("^@@@ -(\\d+)(?:,\\d+)? -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@@(.*)$");

    public record FileChange(String path, String status, String origPath, boolean staged, boolean unstaged, boolean untracked, boolean conflicted) {
        public FileChange { path = nn(path); status = nn(status); origPath = nn(origPath); }
        public String displayPath() { return origPath.isEmpty() ? path : origPath + " → " + path; }
    }
    public record Branch(String name, boolean current, boolean remote, String upstream, int ahead, int behind) { public Branch { name = nn(name); upstream = nn(upstream); } }
    public record BranchList(List<Branch> branches, List<String> remotes) { public BranchList { branches = copy(branches); remotes = copy(remotes); } }
    public record LogEntry(String hash, String shortHash, String subject, String author, String relDate, long timestampMs, List<String> refs) {
        public LogEntry { hash = nn(hash); shortHash = nn(shortHash); subject = nn(subject); author = nn(author); relDate = nn(relDate); refs = copy(refs); }
    }
    public record LogPage(List<LogEntry> entries, boolean hasMore) { public LogPage { entries = copy(entries); } }
    public record Status(boolean isRepo, String root, String branch, String upstream, int ahead, int behind,
            boolean detached, boolean hasRemote, boolean merging, boolean rebasing, List<FileChange> changes, String rawError) {
        public Status { root = nn(root); branch = nn(branch); upstream = nn(upstream); changes = copy(changes); rawError = nn(rawError); }
    }
    public record UntrustedRepo(String dir, String fp, List<String> risks, String message) {
        public UntrustedRepo {
            dir = sanitizeText(dir, 512); fp = sanitizeText(fp, 128); message = sanitizeText(message, 512);
            List<String> clean = new ArrayList<>();
            if (risks != null) for (String r : risks) { if (clean.size() >= RISK_LIST_MAX) break; String s = sanitizeRisk(r); if (!s.isEmpty()) clean.add(s); }
            risks = List.copyOf(clean);
        }
    }
    public record DiffLine(char kind, int oldLine, int oldLine2, int newLine, String text, boolean truncated) { public DiffLine { text = nn(text); } }
    public record DiffFile(String path, String oldPath, String status, boolean binary, boolean combined, int adds, int dels, List<DiffLine> lines) {
        public DiffFile { path = nn(path); oldPath = nn(oldPath); status = nn(status); lines = copy(lines); }
    }
    public record DiffResult(List<DiffFile> files, boolean truncated, String rawDiff) { public DiffResult { files = copy(files); rawDiff = nn(rawDiff); } }
    public record CommitDetail(String hash, String shortHash, String author, String email, String date, String subject, String body, List<DiffFile> files) {
        public CommitDetail {
            hash = nn(hash);
            shortHash = nn(shortHash);
            author = nn(author);
            email = nn(email);
            date = nn(date);
            subject = nn(subject);
            body = nn(body);
            files = copy(files);
        }
    }
    public record Identity(String name, String email, boolean global) { public Identity { name = nn(name); email = nn(email); } }
    public record OpResult(boolean ok, String output, String error, UntrustedRepo untrusted, String code) {
        public OpResult { output = nn(output); error = nn(error); code = nn(code); }
        public OpResult(boolean ok, String output, String error, UntrustedRepo untrusted) { this(ok, output, error, untrusted, untrusted != null ? "untrusted" : ""); }
        public boolean isUntrusted() { return untrusted != null; }
        public boolean isDiverged() { return "diverged".equals(code); }
        public boolean isNoIdentity() { return "no_identity".equals(code); }
    }
    private WorkspaceGitModels() {}

    public static Status parseStatus(String json) {
        Map<String, Object> o = parseObj(json);
        String err = MiniJson.str(o, "error", "");
        if (MiniJson.bool(o, "notRepo", false) || "not_repo".equals(err))
            return new Status(false, MiniJson.str(o, "dir", ""), "", "", 0, 0, false, false, false, false, List.of(), "");
        if (!err.isEmpty())
            return new Status(MiniJson.bool(o, "isRepo", false), MiniJson.str(o, "root", ""), "", "", 0, 0, false, false, false, false, List.of(), MiniJson.str(o, "message", err));
        String branch = MiniJson.str(o, "branch", ""), upstream = MiniJson.str(o, "upstream", "");
        boolean detached = MiniJson.bool(o, "detached", branch.isEmpty() || "HEAD (no branch)".equals(branch) || branch.startsWith("HEAD ("));
        List<FileChange> changes = new ArrayList<>();
        for (Object item : MiniJson.asArr(o.containsKey("files") ? o.get("files") : o.get("changes"))) {
            Map<String, Object> f = MiniJson.asObj(item);
            String path = MiniJson.str(f, "path", "");
            if (path.isEmpty()) continue;
            String x = MiniJson.str(f, "x", ""), y = MiniJson.str(f, "y", ""), kind = MiniJson.str(f, "kind", "");
            boolean untracked = MiniJson.bool(f, "untracked", "new".equals(kind) || "?".equals(x));
            boolean conflicted = MiniJson.bool(f, "conflicted", "conflict".equals(kind) || "U".equals(x) || "U".equals(y) || ("A".equals(x) && "A".equals(y)) || ("D".equals(x) && "D".equals(y)));
            boolean staged = MiniJson.bool(f, "staged", !x.isEmpty() && !" ".equals(x) && !"?".equals(x));
            boolean unstaged = MiniJson.bool(f, "unstaged", (!y.isEmpty() && !" ".equals(y)) || untracked);
            changes.add(new FileChange(path, normalizeStatus(MiniJson.str(f, "status", ""), kind, x, y, untracked, conflicted),
                str2(f, "orig", "origPath", ""), staged, unstaged, untracked, conflicted));
        }
        return new Status(MiniJson.bool(o, "isRepo", true), MiniJson.str(o, "root", ""), branch, upstream,
            MiniJson.numInt(o, "ahead", 0), MiniJson.numInt(o, "behind", 0), detached,
            MiniJson.bool(o, "hasRemote", !upstream.isEmpty()), MiniJson.bool(o, "merging", false), MiniJson.bool(o, "rebasing", false), changes, "");
    }
    public static List<Branch> parseBranches(String json) { return parseBranchList(json).branches(); }
    public static BranchList parseBranchList(String json) {
        Map<String, Object> o = parseObj(json);
        List<Branch> out = new ArrayList<>();
        if (o.containsKey("local") || o.containsKey("remote")) {
            for (Object it : MiniJson.asArr(o.get("local"))) addBranch(out, MiniJson.asObj(it), false);
            for (Object it : MiniJson.asArr(o.get("remote"))) addBranch(out, MiniJson.asObj(it), true);
        } else for (Object it : MiniJson.asArr(o.get("branches"))) {
            Map<String, Object> b = MiniJson.asObj(it);
            addBranch(out, b, MiniJson.bool(b, "remote", false));
        }
        List<String> remotes = new ArrayList<>();
        for (Object r : MiniJson.asArr(o.get("remotes"))) if (r instanceof String s && !s.isEmpty()) remotes.add(s);
        return new BranchList(out, remotes);
    }
    public static List<LogEntry> parseLog(String json) { return parseLogPage(json).entries(); }
    public static LogPage parseLogPage(String json) {
        Map<String, Object> o = parseObj(json);
        List<LogEntry> out = new ArrayList<>();
        for (Object it : MiniJson.asArr(o.containsKey("commits") ? o.get("commits") : o.get("entries"))) {
            Map<String, Object> c = MiniJson.asObj(it);
            String hash = MiniJson.str(c, "hash", "");
            if (hash.isEmpty()) continue;
            out.add(new LogEntry(hash, shortOf(c, hash), MiniJson.str(c, "subject", ""), MiniJson.str(c, "author", ""),
                MiniJson.str(c, "relDate", ""), MiniJson.numTimestampMs(c, "at", MiniJson.numTimestampMs(c, "timestampMs", 0L)), parseRefs(c.get("refs"))));
        }
        return new LogPage(out, MiniJson.bool(o, "more", false));
    }
    public static CommitDetail parseShow(String json) {
        Map<String, Object> o = parseObj(json);
        String hash = MiniJson.str(o, "hash", "");
        long at = MiniJson.numTimestampMs(o, "at", 0L);
        String date = MiniJson.str(o, "date", at > 0L ? Instant.ofEpochMilli(at).toString() : "");
        String subject = MiniJson.str(o, "subject", ""), body = MiniJson.str(o, "body", ""), msg = MiniJson.str(o, "message", "");
        if (!msg.isEmpty() && subject.isEmpty()) {
            int nl = msg.indexOf('\n');
            subject = nl < 0 ? msg.trim() : msg.substring(0, nl).trim();
            body = nl < 0 ? "" : msg.substring(nl + 1).trim();
        }
        List<DiffFile> files = new ArrayList<>();
        for (Object it : MiniJson.asArr(o.get("files"))) {
            Map<String, Object> f = MiniJson.asObj(it);
            String path = MiniJson.str(f, "path", "");
            if (path.isEmpty()) continue;
            boolean bin = MiniJson.bool(f, "binary", f.containsKey("add") && f.get("add") == null && f.containsKey("del") && f.get("del") == null);
            List<DiffFile> parsed = parseDiffText(MiniJson.str(f, "diff", ""));
            files.add(new DiffFile(path, str2(f, "orig", "oldPath", ""), MiniJson.str(f, "status", "M"),
                bin, MiniJson.bool(f, "combined", false), MiniJson.numInt(f, "add", MiniJson.numInt(f, "adds", 0)),
                MiniJson.numInt(f, "del", MiniJson.numInt(f, "dels", 0)), parsed.isEmpty() ? List.of() : parsed.get(0).lines()));
        }
        return new CommitDetail(hash, shortOf(o, hash), MiniJson.str(o, "author", ""), MiniJson.str(o, "email", ""), date, subject, body, files);
    }
    public static DiffResult parseDiffResponse(String json) {
        Map<String, Object> o = parseObj(json);
        String raw = MiniJson.str(o, "diff", "");
        return new DiffResult(parseDiffText(raw), MiniJson.bool(o, "truncated", false), raw);
    }
    public static List<DiffFile> parseDiffText(String rawDiff) {
        if (rawDiff == null || rawDiff.isEmpty()) return List.of();
        String[] rawLines = rawDiff.split("\n", -1);
        int end = rawLines.length - (rawLines.length > 0 && rawLines[rawLines.length - 1].isEmpty() ? 1 : 0);
        List<DiffFile> files = new ArrayList<>();
        DiffAcc cur = null;
        for (int i = 0; i < end; i++) {
            String line = rawLines[i].endsWith("\r") ? rawLines[i].substring(0, rawLines[i].length() - 1) : rawLines[i];
            if (line.startsWith("diff --git ")) { if (cur != null) files.add(cur.build()); cur = startGitFile(line.substring(11)); continue; }
            if (line.startsWith("diff --cc ") || line.startsWith("diff --combined ")) {
                if (cur != null) files.add(cur.build());
                cur = new DiffAcc(line.startsWith("diff --cc ") ? line.substring(10) : line.substring(16), "", "M", true); continue;
            }
            if (cur == null) { if (line.startsWith("--- ") || line.startsWith("+++ ") || line.startsWith("@@")) cur = new DiffAcc("", "", "M", line.startsWith("@@@")); else continue; }
            if ((!cur.inHunk && handleMeta(cur, line)) || tryHunk(cur, line) || !cur.inHunk || line.startsWith("\\")) continue;
            if (!cur.combined) parseNormalLine(cur, line); else parseCombinedLine(cur, line);
        }
        if (cur != null) files.add(cur.build());
        return List.copyOf(files);
    }
    public static UntrustedRepo parseUntrusted(String json, String fallbackDir) {
        if (json == null || json.trim().isEmpty()) return null;
        Map<String, Object> o;
        try { o = MiniJson.asObj(MiniJson.parse(json)); } catch (IllegalArgumentException e) { return null; }
        if (!MiniJson.bool(o, "untrusted", false) && !"untrusted".equals(MiniJson.str(o, "error", ""))) return null;
        List<String> risks = new ArrayList<>();
        for (Object r : MiniJson.asArr(o.get("risks"))) if (r instanceof String s) risks.add(s);
        return new UntrustedRepo(MiniJson.str(o, "dir", nn(fallbackDir)), MiniJson.str(o, "fp", ""), risks, MiniJson.str(o, "message", ""));
    }
    public static Identity parseIdentity(String json) {
        Map<String, Object> o = parseObj(json);
        return new Identity(MiniJson.str(o, "name", ""), MiniJson.str(o, "email", ""), MiniJson.bool(o, "global", true));
    }
    public static Map<String, Object> buildCommitPayload(String dir, String message, List<String> files, String trustFp) {
        if (dir == null || dir.trim().isEmpty()) throw new IllegalArgumentException("dir is required");
        if (message == null || message.trim().isEmpty()) throw new IllegalArgumentException("commit message is required");
        if (files == null || files.isEmpty()) throw new IllegalArgumentException("explicit non-empty files list is required");
        List<String> clean = new ArrayList<>(files.size());
        for (String f : files) { if (f == null || f.trim().isEmpty()) throw new IllegalArgumentException("commit file path cannot be blank"); clean.add(f); }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dir", dir.trim()); out.put("message", message.trim()); out.put("files", List.copyOf(clean));
        if (trustFp != null && !trustFp.trim().isEmpty()) out.put("trust", trustFp.trim());
        return out;
    }
    public static String sanitizeRisk(String raw) { return sanitizeText(raw, RISK_TEXT_MAX); }

    private static boolean handleMeta(DiffAcc cur, String line) {
        if (line.startsWith("new file mode")) { cur.status = "A"; cur.addMeta(line); return true; }
        if (line.startsWith("deleted file mode")) { cur.status = "D"; cur.addMeta(line); return true; }
        if (line.startsWith("rename from ")) { cur.oldPath = line.substring(12); cur.status = "R"; cur.addMeta(line); return true; }
        if (line.startsWith("rename to ")) { cur.path = line.substring(10); cur.status = "R"; cur.addMeta(line); return true; }
        if (line.startsWith("copy from ")) { cur.oldPath = line.substring(10); cur.status = "C"; cur.addMeta(line); return true; }
        if (line.startsWith("copy to ")) { cur.path = line.substring(8); cur.status = "C"; cur.addMeta(line); return true; }
        if (line.startsWith("Binary files") || line.startsWith("GIT binary patch")) { cur.binary = true; cur.addMeta(line); return true; }
        if (line.startsWith("--- ")) { if ("--- /dev/null".equals(line)) cur.status = "A"; else if (cur.path.isEmpty() && line.startsWith("--- a/")) cur.path = line.substring(6); return true; }
        if (line.startsWith("+++ ")) { if ("+++ /dev/null".equals(line)) cur.status = "D"; else if (line.startsWith("+++ b/")) cur.path = line.substring(6); return true; }
        return line.startsWith("index ") || line.startsWith("old mode ") || line.startsWith("new mode ") || line.startsWith("mode ") || line.startsWith("similarity ") || line.startsWith("dissimilarity ");
    }
    private static int parseHunkInt(String s) { try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { return -1; /* 超大行号降级 */ } }
    private static boolean tryHunk(DiffAcc cur, String line) {
        Matcher m = (cur.combined ? HUNK_2 : HUNK_1).matcher(line);
        if (!m.matches()) return false;
        cur.o1 = parseHunkInt(m.group(1));
        if (cur.combined) { cur.o2 = parseHunkInt(m.group(2)); cur.n = parseHunkInt(m.group(3)); } else cur.n = parseHunkInt(m.group(2));
        cur.inHunk = true; cur.lines.add(clampLine('@', -1, -1, -1, line));
        return true;
    }
    private static void parseNormalLine(DiffAcc cur, String line) {
        if (line.isEmpty()) return;
        char c = line.charAt(0); String body = line.substring(1);
        if (c == '+') { cur.adds++; cur.lines.add(clampLine('+', -1, -1, cur.nextN(), body)); }
        else if (c == '-') { cur.dels++; cur.lines.add(clampLine('-', cur.nextO1(), -1, -1, body)); }
        else if (c == ' ') cur.lines.add(clampLine(' ', cur.nextO1(), -1, cur.nextN(), body));
    }
    private static void parseCombinedLine(DiffAcc cur, String line) {
        if (line.length() < 2) return;
        char c0 = line.charAt(0), c1 = line.charAt(1);
        if ((c0 != ' ' && c0 != '+' && c0 != '-') || (c1 != ' ' && c1 != '+' && c1 != '-')) return;
        boolean inNew = c0 != '-' && c1 != '-', inO1 = c0 == '-' || (inNew && c0 == ' '), inO2 = c1 == '-' || (inNew && c1 == ' ');
        int l1 = inO1 ? cur.nextO1() : -1, l2 = inO2 ? cur.nextO2() : -1, ln = inNew ? cur.nextN() : -1;
        char kind = (c0 == '+' || c1 == '+') ? '+' : ((c0 == '-' || c1 == '-') ? '-' : ' ');
        if (kind == '+') cur.adds++; else if (kind == '-') cur.dels++;
        cur.lines.add(clampLine(kind, l1, l2, ln, line.substring(2)));
    }
    private static DiffAcc startGitFile(String rest) {
        if (rest.startsWith("a/") && rest.length() >= 5 && ((rest.length() - 3) & 1) == 0) {
            int half = (rest.length() - 3) / 2;
            if (rest.regionMatches(2 + half, " b/", 0, 3) && rest.regionMatches(2, rest, 5 + half, half)) return new DiffAcc(rest.substring(5 + half), "", "M", false);
        }
        int sep = rest.lastIndexOf(" b/");
        if (sep >= 2 && rest.startsWith("a/")) { String o = rest.substring(2, sep), n = rest.substring(sep + 3); return new DiffAcc(n, o.equals(n) ? "" : o, "M", false); }
        return new DiffAcc(rest, "", "M", false);
    }
    private static DiffLine clampLine(char kind, int o1, int o2, int n, String raw) {
        if (raw.length() <= DIFF_LINE_MAX) return new DiffLine(kind, o1, o2, n, raw, false);
        int cut = Character.isHighSurrogate(raw.charAt(DIFF_LINE_MAX - 1)) ? DIFF_LINE_MAX - 1 : DIFF_LINE_MAX;
        return new DiffLine(kind, o1, o2, n, raw.substring(0, cut), true);
    }
    private static void addBranch(List<Branch> out, Map<String, Object> b, boolean remote) {
        String name = MiniJson.str(b, "name", "");
        if (!name.isEmpty()) out.add(new Branch(name, !remote && MiniJson.bool(b, "current", false), remote, MiniJson.str(b, "upstream", ""), MiniJson.numInt(b, "ahead", 0), MiniJson.numInt(b, "behind", 0)));
    }
    private static List<String> parseRefs(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof String s && !s.isEmpty()) for (String p : s.split(",")) { String t = p.trim(); if (!t.isEmpty()) out.add(t); }
        else if (raw instanceof List<?> list) for (Object it : list) if (it instanceof String s && !s.trim().isEmpty()) out.add(s.trim());
        return out;
    }
    private static String normalizeStatus(String st, String kind, String x, String y, boolean untracked, boolean conflicted) {
        if (!st.isEmpty() && st.length() <= 2) return st;
        return switch (st.isEmpty() ? kind : st) {
            case "conflict" -> "!"; case "new" -> "U"; case "deleted" -> "D"; case "added" -> "A"; case "renamed" -> "R"; case "copied" -> "C"; case "modified" -> "M";
            default -> conflicted ? "!" : untracked ? "U" : ("D".equals(x) || "D".equals(y)) ? "D" : "A".equals(x) ? "A" : "R".equals(x) ? "R" : "M";
        };
    }
    private static String sanitizeText(String raw, int maxLen) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        boolean trunc = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F) || (c >= '\u202A' && c <= '\u202E') || (c >= '\u2066' && c <= '\u2069')) {
                if ((c == '\t' || c == '\n' || c == '\r') && sb.length() > 0 && sb.charAt(sb.length() - 1) != ' ' && sb.length() < maxLen) sb.append(' ');
                continue;
            }
            if (sb.length() >= maxLen) { trunc = true; break; }
            sb.append(c);
        }
        String res = sb.toString().trim();
        if (!trunc) return res;
        if (res.length() >= maxLen) res = res.substring(0, maxLen - 1);
        if (!res.isEmpty() && Character.isHighSurrogate(res.charAt(res.length() - 1))) res = res.substring(0, res.length() - 1);
        return res + "…";
    }
    private static String shortOf(Map<String, Object> o, String hash) { return str2(o, "short", "shortHash", hash.length() > 7 ? hash.substring(0, 7) : hash); }
    private static String str2(Map<String, Object> o, String k1, String k2, String def) { return MiniJson.str(o, k1, MiniJson.str(o, k2, def)); }
    private static Map<String, Object> parseObj(String json) { return (json == null || json.trim().isEmpty()) ? Map.of() : MiniJson.asObj(MiniJson.parse(json)); }
    private static String nn(String s) { return s == null ? "" : s; }
    private static <T> List<T> copy(List<T> list) { return list == null ? List.of() : List.copyOf(list); }
    private static final class DiffAcc {
        String path, oldPath, status; boolean binary, combined, inHunk; int o1, o2, n, adds, dels;
        final List<DiffLine> lines = new ArrayList<>();
        DiffAcc(String p, String o, String s, boolean c) { path = p; oldPath = o; status = s; combined = c; }
        int nextO1() { int v = o1; if (o1 >= 0 && o1 < Integer.MAX_VALUE) o1++; return v; }
        int nextO2() { int v = o2; if (o2 >= 0 && o2 < Integer.MAX_VALUE) o2++; return v; } int nextN() { int v = n; if (n >= 0 && n < Integer.MAX_VALUE) n++; return v; }
        void addMeta(String line) { lines.add(clampLine('m', -1, -1, -1, line)); }
        DiffFile build() { return new DiffFile(path, oldPath, status, binary, combined, adds, dels, lines); }
    }
}
