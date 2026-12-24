package ha.chi.neo.ui.model;

import java.util.List;
import java.util.Map;

/**
 * Wave 1 Slice 1A pure-JVM tests for WorkspaceGitModels and WorkspaceArchiveModels.
 */
public final class Wave1GitArchiveTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkThrowsIae(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    }

    public static void main(String[] args) {
        testDiffNormalMultiFile();
        testDiffCombinedAndCc();
        testDiffLineClamp4000();
        testGitStatusAndBranches();
        testGitLogShowUntrustedIdentity();
        testGitBuildCommitPayload();
        testArchiveFormatsAndRequests();
        testArchiveParsers();
        System.out.println("PASS Wave1GitArchiveTest (" + passed + " assertions)");
    }

    private static void testDiffNormalMultiFile() {
        check(WorkspaceGitModels.parseDiffText("").isEmpty(), "empty diff -> empty list");
        check(WorkspaceGitModels.parseDiffText(null).isEmpty(), "null diff -> empty list");

        String raw = ""
            + "diff --git a/src/App.java b/src/App.java\r\n"
            + "index 1111111..2222222 100644\r\n"
            + "--- a/src/App.java\r\n"
            + "+++ b/src/App.java\r\n"
            + "@@ -10,4 +10,5 @@ class App {\r\n"
            + " int a = 1;\r\n"
            + "--- old comment\r\n"
            + "+++ new comment\r\n"
            + "+int b = 2;\r\n"
            + "\\ No newline at end of file\r\n"
            + "diff --git a/old.txt b/new.txt\n"
            + "similarity index 90%\n"
            + "rename from old.txt\n"
            + "rename to new.txt\n"
            + "--- a/old.txt\n"
            + "+++ b/new.txt\n"
            + "@@ -1,1 +1,1 @@\n"
            + "-hello\n"
            + "+world\n"
            + "diff --git a/logo.png b/logo.png\n"
            + "new file mode 100644\n"
            + "Binary files /dev/null and b/logo.png differ\n";

        List<WorkspaceGitModels.DiffFile> files = WorkspaceGitModels.parseDiffText(raw);
        check(files.size() == 3, "parsed 3 diff files");

        WorkspaceGitModels.DiffFile f0 = files.get(0);
        check("src/App.java".equals(f0.path()) && "".equals(f0.oldPath()), "modified file path");
        check("M".equals(f0.status()) && !f0.binary() && !f0.combined(), "modified flags");
        check(f0.adds() == 2 && f0.dels() == 1, "modified adds/dels counts (includes ---/+++ body lines)");
        check(f0.lines().size() == 5, "hunk + 4 body lines (no-newline marker skipped)");
        check(f0.lines().get(0).kind() == '@', "line 0 is hunk header");
        WorkspaceGitModels.DiffLine ctx = f0.lines().get(1);
        check(ctx.kind() == ' ' && ctx.oldLine() == 10 && ctx.oldLine2() == -1 && ctx.newLine() == 10 && "int a = 1;".equals(ctx.text()), "context line numbers");
        WorkspaceGitModels.DiffLine delBody = f0.lines().get(2);
        check(delBody.kind() == '-' && delBody.oldLine() == 11 && delBody.newLine() == -1 && "-- old comment".equals(delBody.text()), "body starting with --- parsed as del");
        WorkspaceGitModels.DiffLine addBody = f0.lines().get(3);
        check(addBody.kind() == '+' && addBody.oldLine() == -1 && addBody.newLine() == 11 && "++ new comment".equals(addBody.text()), "body starting with +++ parsed as add");
        WorkspaceGitModels.DiffLine add2 = f0.lines().get(4);
        check(add2.kind() == '+' && add2.newLine() == 12 && "int b = 2;".equals(add2.text()), "second add line number");

        WorkspaceGitModels.DiffFile f1 = files.get(1);
        check("new.txt".equals(f1.path()) && "old.txt".equals(f1.oldPath()) && "R".equals(f1.status()), "renamed file metadata");
        check(f1.adds() == 1 && f1.dels() == 1, "renamed file counts");

        WorkspaceGitModels.DiffFile f2 = files.get(2);
        check("logo.png".equals(f2.path()) && "A".equals(f2.status()) && f2.binary(), "binary added file");
        check(f2.lines().size() == 2 && f2.lines().get(0).kind() == 'm' && f2.lines().get(1).kind() == 'm', "binary meta lines");
    }

    private static void testDiffCombinedAndCc() {
        String cc = ""
            + "diff --cc merge.txt\n"
            + "index aaa,bbb..ccc\n"
            + "--- a/merge.txt\n"
            + "+++ b/merge.txt\n"
            + "@@@ -10,4 -20,4 +30,4 @@@ header\n"
            + "  ctx\n"
            + "+ fromP2\n"
            + " +fromP1\n"
            + "++brandNew\n"
            + "- delP1\n"
            + " -delP2\n"
            + "--delBoth\n"
            + "diff --combined other.txt\n"
            + "@@@ -1,1 -5,1 +9,2 @@@\n"
            + "  keep\n"
            + "++extra\n";

        List<WorkspaceGitModels.DiffFile> files = WorkspaceGitModels.parseDiffText(cc);
        check(files.size() == 2, "parsed both diff --cc and diff --combined");

        WorkspaceGitModels.DiffFile f0 = files.get(0);
        check("merge.txt".equals(f0.path()) && f0.combined(), "diff --cc sets combined=true");
        check(f0.adds() == 3 && f0.dels() == 3, "combined adds=3 dels=3");
        List<WorkspaceGitModels.DiffLine> ls = f0.lines();
        check(ls.size() == 8 && ls.get(0).kind() == '@', "hunk + 7 combined lines");
        // "  ctx": o1=10, o2=20, n=30
        check(ls.get(1).kind() == ' ' && ls.get(1).oldLine() == 10 && ls.get(1).oldLine2() == 20 && ls.get(1).newLine() == 30 && "ctx".equals(ls.get(1).text()), "cc context");
        // "+ fromP2": o1=-1, o2=21, n=31
        check(ls.get(2).kind() == '+' && ls.get(2).oldLine() == -1 && ls.get(2).oldLine2() == 21 && ls.get(2).newLine() == 31 && "fromP2".equals(ls.get(2).text()), "cc '+ '");
        // " +fromP1": o1=11, o2=-1, n=32
        check(ls.get(3).kind() == '+' && ls.get(3).oldLine() == 11 && ls.get(3).oldLine2() == -1 && ls.get(3).newLine() == 32 && "fromP1".equals(ls.get(3).text()), "cc ' +'");
        // "++brandNew": o1=-1, o2=-1, n=33
        check(ls.get(4).kind() == '+' && ls.get(4).oldLine() == -1 && ls.get(4).oldLine2() == -1 && ls.get(4).newLine() == 33 && "brandNew".equals(ls.get(4).text()), "cc '++'");
        // "- delP1": o1=12, o2=-1, n=-1
        check(ls.get(5).kind() == '-' && ls.get(5).oldLine() == 12 && ls.get(5).oldLine2() == -1 && ls.get(5).newLine() == -1 && "delP1".equals(ls.get(5).text()), "cc '- '");
        // " -delP2": o1=-1, o2=22, n=-1
        check(ls.get(6).kind() == '-' && ls.get(6).oldLine() == -1 && ls.get(6).oldLine2() == 22 && ls.get(6).newLine() == -1 && "delP2".equals(ls.get(6).text()), "cc ' -'");
        // "--delBoth": o1=13, o2=23, n=-1
        check(ls.get(7).kind() == '-' && ls.get(7).oldLine() == 13 && ls.get(7).oldLine2() == 23 && ls.get(7).newLine() == -1 && "delBoth".equals(ls.get(7).text()), "cc '--'");

        WorkspaceGitModels.DiffFile f1 = files.get(1);
        check("other.txt".equals(f1.path()) && f1.combined() && f1.adds() == 1, "diff --combined parsed");
        check(f1.lines().get(1).oldLine() == 1 && f1.lines().get(1).oldLine2() == 5 && f1.lines().get(1).newLine() == 9, "combined line numbers");
    }

    private static void testDiffLineClamp4000() {
        String exact4000 = "x".repeat(4000);
        String over4500 = "a".repeat(4500);
        String surSplit = "b".repeat(3999) + "\uD83D\uDE00" + "tail";
        String diff = "diff --git a/big.txt b/big.txt\n@@ -1,3 +1,3 @@\n " + exact4000 + "\n+" + over4500 + "\n-" + surSplit + "\n";
        List<WorkspaceGitModels.DiffFile> files = WorkspaceGitModels.parseDiffText(diff);
        List<WorkspaceGitModels.DiffLine> ls = files.get(0).lines();
        check(!ls.get(1).truncated() && ls.get(1).text().length() == 4000, "exact 4000 chars not truncated");
        check(ls.get(2).truncated() && ls.get(2).text().length() == 4000, ">4000 chars clamped at 4000 with truncated=true");
        check(ls.get(3).truncated() && ls.get(3).text().length() == 3999 && !Character.isHighSurrogate(ls.get(3).text().charAt(3998)),
            "surrogate pair at boundary clamped cleanly without dangling high surrogate");
    }

    private static void testGitStatusAndBranches() {
        WorkspaceGitModels.Status notRepo = WorkspaceGitModels.parseStatus("{\"error\":\"not_repo\",\"notRepo\":true,\"dir\":\"/tmp/x\"}");
        check(!notRepo.isRepo() && "/tmp/x".equals(notRepo.root()) && notRepo.rawError().isEmpty(), "parseStatus notRepo");

        String statusJson = "{\"root\":\"/work/app\",\"branch\":\"main\",\"upstream\":\"origin/main\",\"ahead\":2,\"behind\":1,\"files\":["
            + "{\"path\":\"a.java\",\"x\":\"M\",\"y\":\"M\",\"kind\":\"modified\",\"staged\":true},"
            + "{\"path\":\"new.txt\",\"x\":\"?\",\"y\":\"?\",\"kind\":\"new\",\"staged\":false},"
            + "{\"path\":\"dst.java\",\"orig\":\"src.java\",\"x\":\"R\",\"y\":\" \",\"kind\":\"renamed\",\"staged\":true},"
            + "{\"path\":\"conf.java\",\"x\":\"U\",\"y\":\"U\",\"kind\":\"conflict\",\"staged\":true}"
            + "]}";
        WorkspaceGitModels.Status st = WorkspaceGitModels.parseStatus(statusJson);
        check(st.isRepo() && "/work/app".equals(st.root()) && "main".equals(st.branch()) && "origin/main".equals(st.upstream()), "status repo metadata");
        check(st.ahead() == 2 && st.behind() == 1 && !st.detached() && st.hasRemote(), "status ahead/behind/remote");
        check(st.changes().size() == 4, "status 4 changes");
        check("M".equals(st.changes().get(0).status()) && st.changes().get(0).staged() && st.changes().get(0).unstaged(), "staged+unstaged M");
        check("U".equals(st.changes().get(1).status()) && st.changes().get(1).untracked() && !st.changes().get(1).staged(), "untracked new");
        check("R".equals(st.changes().get(2).status()) && "src.java".equals(st.changes().get(2).origPath()) && "src.java → dst.java".equals(st.changes().get(2).displayPath()), "renamed origPath");
        check("!".equals(st.changes().get(3).status()) && st.changes().get(3).conflicted(), "conflict change");

        WorkspaceGitModels.Status det = WorkspaceGitModels.parseStatus("{\"root\":\"/work/app\",\"branch\":\"HEAD (no branch)\",\"upstream\":\"\",\"files\":[]}");
        check(det.detached() && !det.hasRemote(), "detached HEAD detection");

        String brJson = "{\"root\":\"/work/app\",\"local\":[{\"name\":\"main\",\"current\":true,\"upstream\":\"origin/main\",\"ahead\":1,\"behind\":0}],\"remote\":[{\"name\":\"origin/dev\"}],\"remotes\":[\"origin\"]}";
        WorkspaceGitModels.BranchList bl = WorkspaceGitModels.parseBranchList(brJson);
        check(bl.branches().size() == 2 && bl.remotes().equals(List.of("origin")), "parseBranchList count & remotes");
        check("main".equals(bl.branches().get(0).name()) && bl.branches().get(0).current() && !bl.branches().get(0).remote() && bl.branches().get(0).ahead() == 1, "local branch");
        check("origin/dev".equals(bl.branches().get(1).name()) && !bl.branches().get(1).current() && bl.branches().get(1).remote(), "remote branch");
        check(WorkspaceGitModels.parseBranches(brJson).size() == 2, "parseBranches convenience");
    }

    private static void testGitLogShowUntrustedIdentity() {
        String logJson = "{\"root\":\"/work/app\",\"commits\":[{\"hash\":\"1234567890abcdef\",\"short\":\"1234567\",\"author\":\"Ada\",\"at\":1700000000000,\"subject\":\"Init\",\"refs\":\"HEAD -> main, tag: v1\"}],\"more\":true}";
        WorkspaceGitModels.LogPage lp = WorkspaceGitModels.parseLogPage(logJson);
        check(lp.hasMore() && lp.entries().size() == 1, "parseLogPage hasMore");
        WorkspaceGitModels.LogEntry le = lp.entries().get(0);
        check("1234567890abcdef".equals(le.hash()) && "1234567".equals(le.shortHash()) && "Ada".equals(le.author()) && le.timestampMs() == 1700000000000L, "log entry fields");
        check(le.refs().equals(List.of("HEAD -> main", "tag: v1")), "log refs split");
        check(WorkspaceGitModels.parseLog(logJson).size() == 1, "parseLog convenience");

        String showJson = "{\"root\":\"/work/app\",\"hash\":\"abcdef1234567890\",\"author\":\"Bob\",\"email\":\"bob@x.io\",\"at\":1700000000000,\"message\":\"Fix bug\\n\\nDetailed body\",\"files\":["
            + "{\"status\":\"M\",\"path\":\"a.java\",\"add\":5,\"del\":2},"
            + "{\"status\":\"R\",\"path\":\"b.java\",\"orig\":\"a0.java\",\"add\":1,\"del\":1},"
            + "{\"status\":\"A\",\"path\":\"bin.dat\",\"add\":null,\"del\":null}"
            + "]}";
        WorkspaceGitModels.CommitDetail cd = WorkspaceGitModels.parseShow(showJson);
        check("abcdef1".equals(cd.shortHash()) && "Bob".equals(cd.author()) && "bob@x.io".equals(cd.email()), "show meta");
        check("Fix bug".equals(cd.subject()) && "Detailed body".equals(cd.body()) && !cd.date().isEmpty(), "show subject/body/date");
        check(cd.files().size() == 3 && cd.files().get(0).adds() == 5 && cd.files().get(0).dels() == 2, "show file 0");
        check("a0.java".equals(cd.files().get(1).oldPath()) && "R".equals(cd.files().get(1).status()), "show rename file");
        check(cd.files().get(2).binary() && cd.files().get(2).adds() == 0, "show binary file");

        String longRisk = "hook: " + "R".repeat(300);
        String untrustedJson = "{\"error\":\"untrusted\",\"fp\":\"deadbeef1234\",\"risks\":[\"core.sshCommand = \\u0007\\u001b[31m\\u202Eevil\\nline\",\"" + longRisk + "\"],\"message\":\"Risk\\u0000Msg\"}";
        WorkspaceGitModels.UntrustedRepo u = WorkspaceGitModels.parseUntrusted(untrustedJson, "/work/untrusted");
        check(u != null && "/work/untrusted".equals(u.dir()) && "deadbeef1234".equals(u.fp()), "parseUntrusted gateway 409 shape");
        check("RiskMsg".equals(u.message()), "untrusted message control chars stripped");
        check(u.risks().size() == 2, "untrusted risks parsed");
        String r0 = u.risks().get(0);
        check(r0.indexOf('\u0007') < 0 && r0.indexOf('\u001b') < 0 && r0.indexOf('\u202E') < 0 && r0.contains("core.sshCommand"), "risk control/bidi chars stripped");
        String r1 = u.risks().get(1);
        check(r1.length() <= WorkspaceGitModels.RISK_TEXT_MAX && r1.endsWith("…"), "long risk capped with ellipsis");
        check(WorkspaceGitModels.parseUntrusted("{\"error\":\"conflict\"}", "/x") == null, "non-untrusted 409 returns null");

        WorkspaceGitModels.Identity id = WorkspaceGitModels.parseIdentity("{\"name\":\"Linus\",\"email\":\"linus@kernel.org\",\"global\":false}");
        check("Linus".equals(id.name()) && "linus@kernel.org".equals(id.email()) && !id.global(), "parseIdentity");
    }

    private static void testGitBuildCommitPayload() {
        checkThrowsIae(() -> WorkspaceGitModels.buildCommitPayload("/repo", "msg", null, null), "reject null files");
        checkThrowsIae(() -> WorkspaceGitModels.buildCommitPayload("/repo", "msg", List.of(), null), "reject empty files");
        checkThrowsIae(() -> WorkspaceGitModels.buildCommitPayload("/repo", "msg", List.of("  "), null), "reject blank file path");
        checkThrowsIae(() -> WorkspaceGitModels.buildCommitPayload("", "msg", List.of("a.txt"), null), "reject blank dir");
        checkThrowsIae(() -> WorkspaceGitModels.buildCommitPayload("/repo", "   ", List.of("a.txt"), null), "reject blank message");

        Map<String, Object> p1 = WorkspaceGitModels.buildCommitPayload("/repo", "feat: add", List.of("a.java", "b.java"), null);
        check("/repo".equals(p1.get("dir")) && "feat: add".equals(p1.get("message")) && List.of("a.java", "b.java").equals(p1.get("files")) && !p1.containsKey("trust"),
            "buildCommitPayload explicit files without trust");
        Map<String, Object> p2 = WorkspaceGitModels.buildCommitPayload("/repo", "feat: add", List.of("a.java"), "fp123");
        check("fp123".equals(p2.get("trust")), "buildCommitPayload includes trust when provided");
    }

    private static void testArchiveFormatsAndRequests() {
        check(WorkspaceArchiveModels.FORMATS.size() == 6, "all 6 archive formats present");
        for (String id : List.of("zip", "tar.gz", "tar", "7z", "tar.bz2", "tar.xz")) {
            check(WorkspaceArchiveModels.formatById(id) != null, "format lookup: " + id);
        }
        WorkspaceArchiveModels.FormatSpec zip = WorkspaceArchiveModels.formatById("zip");
        WorkspaceArchiveModels.FormatSpec s7z = WorkspaceArchiveModels.formatById("7z");
        WorkspaceArchiveModels.FormatSpec tar = WorkspaceArchiveModels.formatById("tar");
        WorkspaceArchiveModels.FormatSpec tgz = WorkspaceArchiveModels.formatById("tar.gz");
        check(zip.supportsPassword() && !zip.supportsEncryptNames() && zip.supportsLevel(), "zip capabilities");
        check(s7z.supportsPassword() && s7z.supportsEncryptNames() && s7z.supportsLevel(), "7z capabilities");
        check(!tar.supportsPassword() && !tar.supportsEncryptNames() && !tar.supportsLevel(), "tar capabilities");
        check(!tgz.supportsPassword() && !tgz.supportsEncryptNames() && tgz.supportsLevel(), "tar.gz capabilities");

        Map<String, Object> cp7z = new WorkspaceArchiveModels.CreateRequest(List.of("/w/a"), "/w/out.7z", "7z", 15, "sec", true).toPayload();
        check("7z".equals(cp7z.get("format")) && Integer.valueOf(9).equals(cp7z.get("level")) && "sec".equals(cp7z.get("password")) && Boolean.TRUE.equals(cp7z.get("encryptNames")),
            "CreateRequest 7z payload clamps level and includes encryptNames");
        Map<String, Object> cpZip = new WorkspaceArchiveModels.CreateRequest(List.of("/w/a"), "/w/out.zip", "zip", -3, "pw", true).toPayload();
        check(Integer.valueOf(0).equals(cpZip.get("level")) && "pw".equals(cpZip.get("password")) && !cpZip.containsKey("encryptNames"),
            "CreateRequest zip strips unsupported encryptNames");
        Map<String, Object> cpTar = new WorkspaceArchiveModels.CreateRequest(List.of("/w/a"), "/w/out.tar", "tar", 5, "pw", true).toPayload();
        check(!cpTar.containsKey("level") && !cpTar.containsKey("password") && !cpTar.containsKey("encryptNames"),
            "CreateRequest tar strips unsupported level/password/encryptNames");
        checkThrowsIae(() -> new WorkspaceArchiveModels.CreateRequest(List.of(), "/w/a.zip", "zip", 5, "", false).toPayload(), "CreateRequest rejects empty items");
        checkThrowsIae(() -> new WorkspaceArchiveModels.CreateRequest(List.of("/w/a"), "/w/a.rar", "rar", 5, "", false).toPayload(), "CreateRequest rejects unsupported format");

        Map<String, Object> epFull = new WorkspaceArchiveModels.ExtractRequest("/w/a.zip", "/w/out", List.of(), "", "").toPayload();
        check("/w/a.zip".equals(epFull.get("path")) && "/w/out".equals(epFull.get("dest")) && "auto".equals(epFull.get("enc")) && !epFull.containsKey("entries") && !epFull.containsKey("password"),
            "ExtractRequest full payload matches archiver.mjs");
        Map<String, Object> epSel = new WorkspaceArchiveModels.ExtractRequest("/w/a.zip", "/w/out", List.of("dir/f.txt"), "pw1", "gbk").toPayload();
        check(List.of("dir/f.txt").equals(epSel.get("entries")) && "pw1".equals(epSel.get("password")) && "gbk".equals(epSel.get("enc")),
            "ExtractRequest selective payload uses entries & enc keys");
        checkThrowsIae(() -> new WorkspaceArchiveModels.ExtractRequest("", "/w/out", null, "", "").toPayload(), "ExtractRequest rejects blank path");
    }

    private static void testArchiveParsers() {
        WorkspaceArchiveModels.ArchiveInfo cap = WorkspaceArchiveModels.parseInfo(
            "{\"have\":true,\"formats\":[\"zip\",\"7z\"],\"encodings\":[\"auto\",\"utf-8\",\"gbk\"]}", "");
        check(cap.error().isEmpty() && cap.encodings().equals(List.of("auto", "utf-8", "gbk")), "parseInfo gateway capabilities");
        WorkspaceArchiveModels.ArchiveInfo no7z = WorkspaceArchiveModels.parseInfo("{\"have\":false,\"encodings\":[\"auto\"]}", "/w/a.7z");
        check(!no7z.error().isEmpty(), "parseInfo flags missing 7-Zip");
        WorkspaceArchiveModels.ArchiveInfo meta = WorkspaceArchiveModels.parseInfo(
            "{\"path\":\"/w/a.zip\",\"type\":\"zip\",\"bytes\":4096,\"encrypted\":true,\"needPassword\":true,\"wrongPassword\":false,\"legacy\":true,\"encoding\":\"gbk\"}", "/w/a.zip");
        check("zip".equals(meta.format()) && meta.size() == 4096L && meta.encrypted() && meta.headerEncrypted() && !meta.wrongPassword() && meta.needsEncoding() && "gbk".equals(meta.detectedEncoding()),
            "parseInfo from /api/arc/list metadata");

        String listJson = "{\"path\":\"/w/a.zip\",\"dir\":\"sub\",\"total\":20,\"count\":2,\"truncated\":true,\"wrongPassword\":false,\"entries\":["
            + "{\"name\":\"inner\",\"dir\":true,\"size\":0,\"mtime\":1700000000000,\"kind\":\"dir\"},"
            + "{\"name\":\"nested.7z\",\"dir\":false,\"size\":500,\"packed\":200,\"mtime\":1700000001000,\"enc\":true,\"kind\":\"archive\"}"
            + "]}";
        WorkspaceArchiveModels.EntryPage page = WorkspaceArchiveModels.parseList(listJson, "/w/a.zip", "sub");
        check("/w/a.zip".equals(page.archivePath()) && "sub".equals(page.subDir()) && page.truncated() && page.totalCount() == 2 && !page.wrongPassword(), "parseList page fields");
        check(page.entries().size() == 2, "parseList 2 entries");
        check("sub/inner".equals(page.entries().get(0).path()) && page.entries().get(0).dir() && !page.entries().get(0).isNestedArchive(), "dir entry");
        WorkspaceArchiveModels.Entry e1 = page.entries().get(1);
        check("sub/nested.7z".equals(e1.path()) && e1.size() == 500L && e1.packedSize() == 200L && e1.encrypted() && e1.isNestedArchive(), "nested encrypted archive entry");

        WorkspaceArchiveModels.EntryPage needPw = WorkspaceArchiveModels.parseList("{\"path\":\"/w/sec.7z\",\"dir\":\"\",\"entries\":[],\"needPassword\":true,\"wrongPassword\":false}", "/w/sec.7z", "");
        check(needPw.needsPassword() && !needPw.wrongPassword(), "parseList needPassword without wrongPassword");

        WorkspaceArchiveModels.PreviewResult pvText = WorkspaceArchiveModels.parsePreview(
            "{\"path\":\"/w/.cache/archive-preview/abc/note.md\",\"size\":120,\"kind\":\"text\"}", "docs/note.md");
        check(pvText.ok() && "note.md".equals(pvText.name()) && "text/markdown".equals(pvText.mime()) && !pvText.binary() && !pvText.nestedArchive()
            && "/w/.cache/archive-preview/abc/note.md".equals(pvText.tempPath()), "parsePreview text entry");
        WorkspaceArchiveModels.PreviewResult filled = pvText.withText("# hi", true);
        check("# hi".equals(filled.text()) && filled.truncated() && !filled.binary(), "PreviewResult.withText");
        WorkspaceArchiveModels.PreviewResult pvNest = WorkspaceArchiveModels.parsePreview(
            "{\"path\":\"/w/.cache/archive-preview/abc/sub.zip\",\"size\":10,\"kind\":\"archive\"}", "sub.zip");
        check(pvNest.ok() && pvNest.nestedArchive() && pvNest.binary(), "parsePreview nested archive");
        WorkspaceArchiveModels.PreviewResult pvWrong = WorkspaceArchiveModels.parsePreview(
            "{\"error\":\"wrong password\",\"wrongPassword\":true}", "secret.txt");
        check(!pvWrong.ok() && pvWrong.needsPassword(), "parsePreview wrong password");
    }
}
