package ha.chi.neo.ui.model;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Wave 6 pure-JVM Tier-1 regression tests for ViewerModels
 * (zero android.* / androidx.* / org.json.* imports).
 */
public final class ViewerModelsWave6Test {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testConstantsAndPathHelpers();
        testFileKindClassify();
        testBinarySniffAndDecodeEncode();
        testParseGitDiffHunks();
        testDraftPayloadAndUiPrefsCodecCompatibility();
        testSaveOutcomeHelpers();
        System.out.println("PASS ViewerModelsWave6Test (" + passed + " assertions)");
    }

    private static void testConstantsAndPathHelpers() {
        check(ViewerModels.MAX_VIEW_BYTES == (16L << 20), "MAX_VIEW_BYTES == 16 MiB");
        check(ViewerModels.BINARY_SNIFF_BYTES == 64 * 1024, "BINARY_SNIFF_BYTES == 64 KiB");
        check(ViewerModels.GUTTER_MAX_BYTES == 2 * 1024 * 1024, "GUTTER_MAX_BYTES == 2 MiB");
        check(ViewerModels.GUTTER_MAX_LINES == 20_000, "GUTTER_MAX_LINES == 20000");

        check("".equals(ViewerModels.extensionOf(null)), "extensionOf(null)");
        check("".equals(ViewerModels.extensionOf("")), "extensionOf(empty)");
        check(".md".equals(ViewerModels.extensionOf("/ws/README.MD")), "extensionOf lowercases .MD");
        check(".gz".equals(ViewerModels.extensionOf("/ws/pkg.tar.gz")), "extensionOf takes last dot");
        check("".equals(ViewerModels.extensionOf("/ws/.gitignore")), "dotfile has no extension");
        check("".equals(ViewerModels.extensionOf(".env")), "bare dotfile has no extension");
        check(".md".equals(ViewerModels.extensionOf("/ws/notes .md")), "space in stem keeps .md");
        check(".md ".equals(ViewerModels.extensionOf("/ws/notes .md ")), "trailing space preserved in extensionOf");

        check("".equals(ViewerModels.basenameOf(null)), "basenameOf(null)");
        check("".equals(ViewerModels.basenameOf("")), "basenameOf(empty)");
        check("notes .md ".equals(ViewerModels.basenameOf("/ws/dir/notes .md ")), "basenameOf preserves trailing space");
        check("plain.txt".equals(ViewerModels.basenameOf("plain.txt")), "basenameOf without slash");
        check("/".equals(ViewerModels.basenameOf("/")), "basenameOf root slash");

        check(ViewerModels.isMarkdownPath("/a/doc.md") && ViewerModels.isMarkdownPath("/a/doc.MDX"), "isMarkdownPath");
        check(!ViewerModels.isMarkdownPath("/a/notes .md "), "trailing-space .md not misclassified as markdown");
        check(ViewerModels.isHtmlPath("/a/index.html") && ViewerModels.isHtmlPath("/a/page.HTM"), "isHtmlPath");
        check(ViewerModels.isKnownBinaryExtension("/a/app.apk") && ViewerModels.isKnownBinaryExtension("/a/lib.so"), "isKnownBinaryExtension true");
        check(!ViewerModels.isKnownBinaryExtension("/a/data.xyz") && !ViewerModels.isKnownBinaryExtension("/a/notes .md "), "isKnownBinaryExtension false");

        check(!ViewerModels.canOpenAsTextFallback("/a/file.xyz", -1L), "canOpenAsTextFallback rejects negative size");
        check(ViewerModels.canOpenAsTextFallback("/a/file.xyz", 0L), "canOpenAsTextFallback accepts 0 bytes");
        check(ViewerModels.canOpenAsTextFallback("/a/file.xyz", ViewerModels.MAX_VIEW_BYTES), "canOpenAsTextFallback accepts exact 16 MiB");
        check(!ViewerModels.canOpenAsTextFallback("/a/file.xyz", ViewerModels.MAX_VIEW_BYTES + 1L), "canOpenAsTextFallback rejects >16 MiB");
        check(!ViewerModels.canOpenAsTextFallback("/a/app.apk", 1024L), "canOpenAsTextFallback rejects .apk");
        check(!ViewerModels.canOpenAsTextFallback("/a/arc.zip", 1024L), "canOpenAsTextFallback rejects .zip");
        check(!ViewerModels.canOpenAsTextFallback("/a/pic.png", 1024L), "canOpenAsTextFallback rejects .png");
        check(ViewerModels.canOpenAsTextFallback("/a/doc.pdf", 4096L), "canOpenAsTextFallback allows non-known-bin .pdf under cap");
        check(ViewerModels.canOpenAsTextFallback("/a/notes .md ", 128L), "canOpenAsTextFallback allows trailing-space filename");
    }

    private static void testFileKindClassify() {
        long small = 1024L;
        long exactMax = ViewerModels.MAX_VIEW_BYTES;
        long overMax = ViewerModels.MAX_VIEW_BYTES + 1L;

        check(ViewerModels.classify("/ws/readme.md", "", small) == ViewerModels.FileKind.MARKDOWN, "classify .md");
        check(ViewerModels.classify("/ws/guide.MARKDOWN", "", small) == ViewerModels.FileKind.MARKDOWN, "classify .MARKDOWN");
        check(ViewerModels.classify("/ws/post.mdx", "", small) == ViewerModels.FileKind.MARKDOWN, "classify .mdx");
        check(ViewerModels.classify("/ws/notes .md", "", small) == ViewerModels.FileKind.MARKDOWN, "classify stem-space .md");

        check(ViewerModels.classify("/ws/index.html", "", small) == ViewerModels.FileKind.HTML, "classify .html");
        check(ViewerModels.classify("/ws/page.HTM", "", small) == ViewerModels.FileKind.HTML, "classify .HTM");

        check(ViewerModels.classify("/ws/app.apk", "", small) == ViewerModels.FileKind.APK, "classify .apk");
        check(ViewerModels.classify("/ws/payload", "application/vnd.android.package-archive", small) == ViewerModels.FileKind.APK, "classify APK mime");

        check(ViewerModels.classify("/ws/a.zip", "", small) == ViewerModels.FileKind.ARCHIVE, "classify .zip");
        check(ViewerModels.classify("/ws/a.7z", "", small) == ViewerModels.FileKind.ARCHIVE, "classify .7z");
        check(ViewerModels.classify("/ws/a.tar.gz", "", small) == ViewerModels.FileKind.ARCHIVE, "classify .tar.gz");
        check(ViewerModels.classify("/ws/blob", "", "archive", small) == ViewerModels.FileKind.ARCHIVE, "classify archive serverKind");

        check(ViewerModels.classify("/ws/manual.pdf", "", small) == ViewerModels.FileKind.PDF, "classify .pdf");
        check(ViewerModels.classify("/ws/doc", "application/pdf; charset=binary", small) == ViewerModels.FileKind.PDF, "classify pdf mime with params");
        check(ViewerModels.classify("/ws/doc", "", "pdf", small) == ViewerModels.FileKind.PDF, "classify pdf serverKind");

        check(ViewerModels.classify("/ws/report.docx", "", small) == ViewerModels.FileKind.OFFICE, "classify .docx");
        check(ViewerModels.classify("/ws/sheet.xlsx", "", small) == ViewerModels.FileKind.OFFICE, "classify .xlsx");
        check(ViewerModels.classify("/ws/deck.pptx", "", small) == ViewerModels.FileKind.OFFICE, "classify .pptx");
        check(ViewerModels.classify("/ws/doc", "", "office", small) == ViewerModels.FileKind.OFFICE, "classify office serverKind");
        check(ViewerModels.classify("/ws/doc", "", "sheet", small) == ViewerModels.FileKind.OFFICE, "classify sheet serverKind");

        check(ViewerModels.classify("/ws/photo.png", "", small) == ViewerModels.FileKind.IMAGE, "classify .png");
        check(ViewerModels.classify("/ws/photo.heic", "", small) == ViewerModels.FileKind.IMAGE, "classify .heic");
        check(ViewerModels.classify("/ws/blob", "image/webp", small) == ViewerModels.FileKind.IMAGE, "classify image/* mime");
        check(ViewerModels.classify("/ws/blob", "", "image", small) == ViewerModels.FileKind.IMAGE, "classify image serverKind");

        check(ViewerModels.classify("/ws/clip.mp4", "", small) == ViewerModels.FileKind.VIDEO, "classify .mp4");
        check(ViewerModels.classify("/ws/blob", "video/webm", small) == ViewerModels.FileKind.VIDEO, "classify video/* mime");
        check(ViewerModels.classify("/ws/blob", "", "video", small) == ViewerModels.FileKind.VIDEO, "classify video serverKind");

        check(ViewerModels.classify("/ws/song.mp3", "", small) == ViewerModels.FileKind.AUDIO, "classify .mp3");
        check(ViewerModels.classify("/ws/song.flac", "", small) == ViewerModels.FileKind.AUDIO, "classify .flac");
        check(ViewerModels.classify("/ws/blob", "audio/ogg", small) == ViewerModels.FileKind.AUDIO, "classify audio/* mime");
        check(ViewerModels.classify("/ws/blob", "", "audio", small) == ViewerModels.FileKind.AUDIO, "classify audio serverKind");

        check(ViewerModels.classify("/ws/App.java", "", small) == ViewerModels.FileKind.TEXT, "classify .java");
        check(ViewerModels.classify("/ws/icon.svg", "image/svg+xml", small) == ViewerModels.FileKind.TEXT, "classify .svg as TEXT");
        check(ViewerModels.classify("/ws/Makefile", "", "text", small) == ViewerModels.FileKind.TEXT, "classify unknown ext via serverKind=text");
        check(ViewerModels.classify("/ws/raw", "text/plain; charset=utf-8", small) == ViewerModels.FileKind.TEXT, "classify text/plain mime");
        check(ViewerModels.classify("/ws/raw", "application/json", small) == ViewerModels.FileKind.TEXT, "classify application/json mime");
        check(ViewerModels.classify("/ws/raw", "application/toml", small) == ViewerModels.FileKind.TEXT, "classify application/toml mime");

        // Unknown / trailing-space filename preservation
        check(ViewerModels.classify("/ws/mystery.binx", "", small) == ViewerModels.FileKind.BINARY, "unknown ext -> BINARY");
        check(ViewerModels.classify("/ws/notes .md ", "", small) == ViewerModels.FileKind.BINARY, "trailing space '.md ' not trimmed into MARKDOWN");
        check(ViewerModels.classify("/ws/notes .md ", "", "text", small) == ViewerModels.FileKind.TEXT, "trailing space file with serverKind=text -> TEXT");

        // > 16 MiB TOO_LARGE boundary
        check(ViewerModels.classify("/ws/big.txt", "", exactMax) == ViewerModels.FileKind.TEXT, "16 MiB exact TEXT stays TEXT");
        check(ViewerModels.classify("/ws/big.txt", "", overMax) == ViewerModels.FileKind.TOO_LARGE, ">16 MiB TEXT -> TOO_LARGE");
        check(ViewerModels.classify("/ws/big.md", "", overMax) == ViewerModels.FileKind.TOO_LARGE, ">16 MiB MARKDOWN -> TOO_LARGE");
        check(ViewerModels.classify("/ws/big.html", "", overMax) == ViewerModels.FileKind.TOO_LARGE, ">16 MiB HTML -> TOO_LARGE");
        check(ViewerModels.classify("/ws/movie.mp4", "", overMax) == ViewerModels.FileKind.VIDEO, ">16 MiB VIDEO stays VIDEO");
        check(ViewerModels.classify("/ws/pack.zip", "", overMax) == ViewerModels.FileKind.ARCHIVE, ">16 MiB ARCHIVE stays ARCHIVE");
        check(ViewerModels.classify("/ws/app.apk", "", overMax) == ViewerModels.FileKind.APK, ">16 MiB APK stays APK");
    }

    private static void testBinarySniffAndDecodeEncode() {
        // looksBinary boundaries
        check(!ViewerModels.looksBinary(null), "looksBinary(null) == false");
        check(!ViewerModels.looksBinary(new byte[0]), "looksBinary(empty) == false");
        check(!ViewerModels.looksBinary(new byte[] { (byte) 0xFF, (byte) 0xFE, 'A', 0 }), "UTF-16LE BOM allowed despite NUL");
        check(!ViewerModels.looksBinary(new byte[] { (byte) 0xFE, (byte) 0xFF, 0, 'A' }), "UTF-16BE BOM allowed despite NUL");
        check(ViewerModels.looksBinary(new byte[] { 'a', 'b', 0, 'c' }), "NUL byte triggers binary");

        // Exact 64 KiB sniff window
        byte[] at64k = new byte[ViewerModels.BINARY_SNIFF_BYTES + 16];
        Arrays.fill(at64k, (byte) 'a');
        at64k[ViewerModels.BINARY_SNIFF_BYTES] = 0; // byte 65536 is outside sniff window
        check(!ViewerModels.looksBinary(at64k), "NUL byte after 64 KiB sniff window ignored");
        at64k[ViewerModels.BINARY_SNIFF_BYTES - 1] = 0; // byte 65535 is inside sniff window
        check(ViewerModels.looksBinary(at64k), "NUL byte at 64 KiB - 1 detected");

        // Control ratio boundary (ctl * 10 > n)
        byte[] ctl10 = new byte[100];
        Arrays.fill(ctl10, (byte) 'x');
        for (int i = 0; i < 10; i++) ctl10[i] = 0x07;
        check(!ViewerModels.looksBinary(ctl10), "exact 10% control chars not binary");
        ctl10[10] = 0x07;
        check(ViewerModels.looksBinary(ctl10), "11% control chars detected as binary");

        // Valid whitespace controls (9..13) & UTF-8 CJK + emoji not flagged binary
        byte[] wsAndCjk = ("\t\n\u000B\f\r你好世界 🚀 こんにちは 한국어\n").getBytes(StandardCharsets.UTF_8);
        check(!ViewerModels.looksBinary(wsAndCjk), "whitespace controls & UTF-8 CJK/emoji not binary");

        // decodeBytes: null & empty
        ViewerModels.DecodedText empty = ViewerModels.decodeBytes(null);
        check("".equals(empty.text()) && "UTF-8".equals(empty.encodingLabel()) && !empty.readonly() && !empty.binary(), "decodeBytes(null)");

        // UTF-16LE BOM read-only
        byte[] leBody = "Hi中\r\n2".getBytes(StandardCharsets.UTF_16LE);
        byte[] leRaw = new byte[leBody.length + 2];
        leRaw[0] = (byte) 0xFF; leRaw[1] = (byte) 0xFE;
        System.arraycopy(leBody, 0, leRaw, 2, leBody.length);
        ViewerModels.DecodedText dLe = ViewerModels.decodeBytes(leRaw);
        check("Hi中\n2".equals(dLe.text()) && "UTF-16LE".equals(dLe.encodingLabel()) && dLe.readonly()
            && "UTF-16LE".equals(dLe.readonlyReason()) && dLe.pureCrlf() && !dLe.hasUtf8Bom() && !dLe.binary(),
            "decodeBytes UTF-16LE read-only & CRLF normalized");

        // UTF-16BE BOM read-only
        byte[] beBody = "Be界\n3".getBytes(StandardCharsets.UTF_16BE);
        byte[] beRaw = new byte[beBody.length + 2];
        beRaw[0] = (byte) 0xFE; beRaw[1] = (byte) 0xFF;
        System.arraycopy(beBody, 0, beRaw, 2, beBody.length);
        ViewerModels.DecodedText dBe = ViewerModels.decodeBytes(beRaw);
        check("Be界\n3".equals(dBe.text()) && "UTF-16BE".equals(dBe.encodingLabel()) && dBe.readonly()
            && "UTF-16BE".equals(dBe.readonlyReason()) && !dBe.pureCrlf() && !dBe.binary(),
            "decodeBytes UTF-16BE read-only");

        // UTF-8 BOM strip & byte-identical round-trip (LF)
        byte[] utf8BomBody = "第一行\n第二行".getBytes(StandardCharsets.UTF_8);
        byte[] utf8BomRaw = new byte[utf8BomBody.length + 3];
        utf8BomRaw[0] = (byte) 0xEF; utf8BomRaw[1] = (byte) 0xBB; utf8BomRaw[2] = (byte) 0xBF;
        System.arraycopy(utf8BomBody, 0, utf8BomRaw, 3, utf8BomBody.length);
        ViewerModels.DecodedText dBom = ViewerModels.decodeBytes(utf8BomRaw);
        check("第一行\n第二行".equals(dBom.text()) && dBom.hasUtf8Bom() && !dBom.pureCrlf()
            && !dBom.readonly() && !dBom.binary() && "UTF-8".equals(dBom.encodingLabel()),
            "UTF-8 BOM stripped on decode");
        byte[] reBom = ViewerModels.encodeForSave(dBom.text(), dBom.hasUtf8Bom(), dBom.pureCrlf());
        check(Arrays.equals(utf8BomRaw, reBom), "UTF-8 BOM byte-identical round-trip");

        // UTF-8 BOM + pure CRLF byte-identical round-trip
        byte[] crlfBody = "line1\r\nline2\r\nline3".getBytes(StandardCharsets.UTF_8);
        byte[] bomCrlfRaw = new byte[crlfBody.length + 3];
        bomCrlfRaw[0] = (byte) 0xEF; bomCrlfRaw[1] = (byte) 0xBB; bomCrlfRaw[2] = (byte) 0xBF;
        System.arraycopy(crlfBody, 0, bomCrlfRaw, 3, crlfBody.length);
        ViewerModels.DecodedText dBomCrlf = ViewerModels.decodeBytes(bomCrlfRaw);
        check("line1\nline2\nline3".equals(dBomCrlf.text()) && dBomCrlf.hasUtf8Bom() && dBomCrlf.pureCrlf() && !dBomCrlf.readonly(),
            "UTF-8 BOM + pure CRLF decoded");
        check(Arrays.equals(bomCrlfRaw, ViewerModels.encodeForSave(dBomCrlf.text(), dBomCrlf.hasUtf8Bom(), dBomCrlf.pureCrlf())),
            "UTF-8 BOM + pure CRLF byte-identical round-trip");

        // Pure CRLF without BOM vs mixed CRLF+LF
        ViewerModels.DecodedText dPureCrlf = ViewerModels.decodeBytes("a\r\nb\r\n".getBytes(StandardCharsets.UTF_8));
        check(dPureCrlf.pureCrlf() && "a\nb\n".equals(dPureCrlf.text()), "pure CRLF detected");
        check(Arrays.equals("a\r\nb\r\n".getBytes(StandardCharsets.UTF_8), ViewerModels.encodeForSave(dPureCrlf.text(), false, dPureCrlf.pureCrlf())),
            "pure CRLF preserved on encodeForSave");

        ViewerModels.DecodedText dMixed = ViewerModels.decodeBytes("a\r\nb\nc".getBytes(StandardCharsets.UTF_8));
        check(!dMixed.pureCrlf() && "a\nb\nc".equals(dMixed.text()), "mixed CRLF+LF yields pureCrlf=false");
        check(Arrays.equals("a\nb\nc".getBytes(StandardCharsets.UTF_8), ViewerModels.encodeForSave(dMixed.text(), false, dMixed.pureCrlf())),
            "mixed EOL saves as LF");

        // encodeForSave CRLF idempotency (no \r\r\n) & null safety
        check("a\r\nb\r\nc".equals(new String(ViewerModels.encodeForSave("a\r\nb\nc", false, true), StandardCharsets.UTF_8)),
            "encodeForSave(pureCrlf=true) does not double existing CRLF");
        check(ViewerModels.encodeForSave(null, false, false).length == 0, "encodeForSave(null, false, false) empty");
        check(ViewerModels.encodeForSave(null, true, false).length == 3, "encodeForSave(null, true, false) BOM only");

        // GB18030 read-only fallback
        if (Charset.isSupported("GB18030")) {
            String zh = "你好世界：编码回退测试\r\n第二行";
            byte[] gbBytes = zh.getBytes(Charset.forName("GB18030"));
            ViewerModels.DecodedText dGb = ViewerModels.decodeBytes(gbBytes);
            check("你好世界：编码回退测试\n第二行".equals(dGb.text()) && dGb.readonly() && !dGb.binary()
                && dGb.pureCrlf() && ("GB18030".equals(dGb.encodingLabel()) || "GBK".equals(dGb.encodingLabel())),
                "GB18030 decoded accurately as read-only: " + dGb.encodingLabel());
        }

        // ISO-8859-1 fallback when neither valid UTF-8 nor valid GB18030/GBK
        byte[] isoBytes = new byte[] { (byte) 0x80, (byte) 0xFF, 'O', 'K' };
        ViewerModels.DecodedText dIso = ViewerModels.decodeBytes(isoBytes);
        check("ISO-8859-1".equals(dIso.encodingLabel()) && dIso.readonly()
            && "ISO-8859-1".equals(dIso.readonlyReason()) && !dIso.binary() && dIso.text().endsWith("OK"),
            "ISO-8859-1 read-only fallback on invalid UTF-8/GB18030 bytes");

        // Binary rejected by decodeBytes
        ViewerModels.DecodedText dBin = ViewerModels.decodeBytes(new byte[] { 'P', 'K', 3, 4, 0, 1 });
        check(dBin.binary() && dBin.readonly() && "binary".equals(dBin.readonlyReason()) && "".equals(dBin.text()),
            "decodeBytes marks binary as readonly & empty text");
    }

    private static void testParseGitDiffHunks() {
        check(ViewerModels.parseGitDiffHunks(null).isEmpty(), "parseGitDiffHunks(null) empty");
        check(ViewerModels.parseGitDiffHunks("").isEmpty(), "parseGitDiffHunks(empty) empty");
        check(ViewerModels.parseGitDiffHunks("diff --git a/x b/x\n--- a/x\n+++ b/x\n").isEmpty(), "headers only empty");

        // Pure ADDED
        String addDiff = ""
            + "diff --git a/new.txt b/new.txt\n"
            + "--- /dev/null\n"
            + "+++ b/new.txt\n"
            + "@@ -0,0 +1,3 @@\n"
            + "+alpha\n"
            + "+beta\n"
            + "+gamma\n";
        List<ViewerModels.GitHunkMark> adds = ViewerModels.parseGitDiffHunks(addDiff);
        check(adds.size() == 1, "ADDED hunk count == 1");
        ViewerModels.GitHunkMark a0 = adds.get(0);
        check(a0.kind() == ViewerModels.GitHunkMark.Kind.ADDED && a0.startLine() == 1 && a0.endLine() == 3 && a0.deletedLines().isEmpty(),
            "ADDED hunk lines 1..3");
        check(!a0.coversLine(0) && a0.coversLine(1) && a0.coversLine(2) && a0.coversLine(3) && !a0.coversLine(4),
            "GitHunkMark.coversLine boundaries");

        // MODIFIED + DELETED + trailing EOF deletion + no-newline marker
        String mixedDiff = ""
            + "diff --git a/f.java b/f.java\n"
            + "--- a/f.java\n"
            + "+++ b/f.java\n"
            + "@@ -1,7 +1,6 @@\n"
            + " line1\n"
            + "-old2\n"
            + "-old3\n"
            + "+new2\n"
            + "+new3\n"
            + "+new4\n"
            + " line5\n"
            + "-goneA\n"
            + " line6\n"
            + "-eof1\n"
            + "-eof2\n"
            + "\\ No newline at end of file\n";
        List<ViewerModels.GitHunkMark> mx = ViewerModels.parseGitDiffHunks(mixedDiff);
        check(mx.size() == 3, "mixed diff produces 3 marks (got " + mx.size() + ")");
        check(mx.get(0).kind() == ViewerModels.GitHunkMark.Kind.MODIFIED && mx.get(0).startLine() == 2 && mx.get(0).endLine() == 4
            && List.of("old2", "old3").equals(mx.get(0).deletedLines()), "MODIFIED mark lines 2..4 with 2 deleted lines");
        check(mx.get(1).kind() == ViewerModels.GitHunkMark.Kind.DELETED && mx.get(1).startLine() == 6 && mx.get(1).endLine() == 6
            && List.of("goneA").equals(mx.get(1).deletedLines()), "mid-file DELETED mark anchored at line 6");
        check(mx.get(2).kind() == ViewerModels.GitHunkMark.Kind.DELETED && mx.get(2).startLine() == 7 && mx.get(2).endLine() == 7
            && List.of("eof1", "eof2").equals(mx.get(2).deletedLines()), "trailing EOF DELETED mark anchored at line 7");

        // Regression: "-- " and "++ " lines inside hunk body (appearing as "--- ..." / "+++ ...") must NOT be misparsed as headers
        String dashPlusDiff = ""
            + "diff --git a/doc.md b/doc.md\r\n"
            + "--- a/doc.md\r\n"
            + "+++ b/doc.md\r\n"
            + "@@ -1,4 +1,4 @@\r\n"
            + " keep1\r\n"
            + "--- old-rule\r\n"
            + "+++ new-rule\r\n"
            + " keep3\r\n"
            + "--- trailing-del\r\n"
            + " keep4\r\n";
        List<ViewerModels.GitHunkMark> dp = ViewerModels.parseGitDiffHunks(dashPlusDiff);
        check(dp.size() == 2, "'-- ' / '++ ' body lines parsed as 2 marks (got " + dp.size() + ")");
        check(dp.get(0).kind() == ViewerModels.GitHunkMark.Kind.MODIFIED && dp.get(0).startLine() == 2 && dp.get(0).endLine() == 2
            && List.of("-- old-rule").equals(dp.get(0).deletedLines()),
            "'--- old-rule' & '+++ new-rule' in hunk body treated as MODIFIED at line 2");
        check(dp.get(1).kind() == ViewerModels.GitHunkMark.Kind.DELETED && dp.get(1).startLine() == 4 && dp.get(1).endLine() == 4
            && List.of("-- trailing-del").equals(dp.get(1).deletedLines()),
            "'--- trailing-del' in hunk body treated as DELETED at line 4 without shifting line numbers");

        // Multi-file flush isolation (diff --git / diff --cc)
        String multiFile = ""
            + "diff --git a/a.txt b/a.txt\n"
            + "@@ -1,1 +1,0 @@\n"
            + "-aOld\n"
            + "diff --cc b.txt\n"
            + "@@ -1,0 +1,1 @@\n"
            + "+bNew\n";
        List<ViewerModels.GitHunkMark> mf = ViewerModels.parseGitDiffHunks(multiFile);
        check(mf.size() == 2 && mf.get(0).kind() == ViewerModels.GitHunkMark.Kind.DELETED && mf.get(1).kind() == ViewerModels.GitHunkMark.Kind.ADDED,
            "multi-file diff flushes deletions before next diff header");

        // GitHunkMark record null safety & immutability
        List<String> mutable = new ArrayList<>(List.of("x"));
        ViewerModels.GitHunkMark mk = new ViewerModels.GitHunkMark(3, 3, null, mutable);
        mutable.add("y");
        check(mk.kind() == ViewerModels.GitHunkMark.Kind.MODIFIED && List.of("x").equals(mk.deletedLines()),
            "GitHunkMark defaults null kind to MODIFIED and defensively copies deletedLines");
    }

    private static void testDraftPayloadAndUiPrefsCodecCompatibility() {
        String body = "Line 1 \"quoted\" \\\n中文 & trailing spaces   ";
        ViewerModels.DraftPayload orig = new ViewerModels.DraftPayload(body, 1700000001234L, 1700000005678L);
        String json = orig.toJson();
        check(json.contains("\"at\":1700000005678"), "DraftPayload.toJson emits \"at\" field");
        ViewerModels.DraftPayload rt = ViewerModels.DraftPayload.fromJson(json);
        check(orig.equals(rt), "DraftPayload JSON exact round-trip");

        // Legacy savedAt fallback & invalid inputs
        ViewerModels.DraftPayload legacy = ViewerModels.DraftPayload.fromJson("{\"text\":\"ok\",\"baseMtime\":10,\"savedAt\":20}");
        check(legacy != null && "ok".equals(legacy.text()) && legacy.baseMtime() == 10L && legacy.savedAt() == 20L,
            "DraftPayload.fromJson supports legacy savedAt fallback");
        check(ViewerModels.DraftPayload.fromJson(null) == null
            && ViewerModels.DraftPayload.fromJson("") == null
            && ViewerModels.DraftPayload.fromJson("{broken") == null
            && ViewerModels.DraftPayload.fromJson("{\"at\":123}") == null
            && ViewerModels.DraftPayload.fromJson("{\"text\":42}") == null,
            "DraftPayload.fromJson safely returns null on invalid payloads");

        // UiPrefsCodec LRU eviction compatibility via "at" field + trailing-space path key preservation
        String kOld = UiPrefsCodec.draftKeyForPath("/sdcard/old.txt");
        String kMid = UiPrefsCodec.draftKeyForPath("/sdcard/notes .md ");
        String kNew = UiPrefsCodec.draftKeyForPath("/sdcard/new.txt");
        check("cc.draft:/sdcard/notes .md ".equals(kMid) && "/sdcard/notes .md ".equals(UiPrefsCodec.extractDraftPath(kMid)),
            "UiPrefsCodec preserves trailing space in draft key");

        Map<String, String> store = new LinkedHashMap<>();
        store = UiPrefsCodec.mergeDraftUpdate(store, kOld, new ViewerModels.DraftPayload("old", 1L, 1000L).toJson(), 2);
        store = UiPrefsCodec.mergeDraftUpdate(store, kNew, new ViewerModels.DraftPayload("new", 2L, 3000L).toJson(), 2);
        store = UiPrefsCodec.mergeDraftUpdate(store, kMid, new ViewerModels.DraftPayload("mid", 3L, 2000L).toJson(), 2);
        check(store.size() == 2 && !store.containsKey(kOld) && store.containsKey(kMid) && store.containsKey(kNew),
            "UiPrefsCodec LRU evicts oldest DraftPayload by \"at\" field");
        ViewerModels.DraftPayload midOut = ViewerModels.DraftPayload.fromJson(store.get(kMid));
        check(midOut != null && "mid".equals(midOut.text()) && midOut.savedAt() == 2000L,
            "surviving DraftPayload parses cleanly from UiPrefsCodec map");
    }

    private static void testSaveOutcomeHelpers() {
        ViewerModels.SaveOutcome ok = new ViewerModels.SaveOutcome(true, 1700000099999L, "", "");
        check(ok.ok() && ok.newMtime() == 1700000099999L && !ok.isConflict() && !ok.isGone() && !ok.isChanged(),
            "SaveOutcome success helpers");

        ViewerModels.SaveOutcome changed = new ViewerModels.SaveOutcome(false, 1700000099999L, "changed", "mtime mismatch");
        check(!changed.ok() && changed.isConflict() && changed.isChanged() && !changed.isGone(),
            "SaveOutcome conflict=changed helpers");

        ViewerModels.SaveOutcome gone = new ViewerModels.SaveOutcome(false, 0L, "gone", "missing");
        check(!gone.ok() && gone.isConflict() && gone.isGone() && !gone.isChanged(),
            "SaveOutcome conflict=gone helpers");

        ViewerModels.SaveOutcome nullSafe = new ViewerModels.SaveOutcome(false, 0L, null, null);
        check("".equals(nullSafe.conflictKind()) && "".equals(nullSafe.error()) && !nullSafe.isConflict(),
            "SaveOutcome null sanitization");
    }
}
