package ha.chi.neo.ui.model;

import java.util.List;
import java.util.Map;

/** Tier-1 纯 JVM 契约测试：PathTarget 路径规范化/分类优先级与 AdminRequest 相对路径校验。 */
public final class PathTargetTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void expectInvalidAdmin(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    }

    public static void main(String[] args) {
        testFileUrlDecodingAndStripping();
        testLineColonBeforeExtensionCheck();
        testApkPrioritizedBeforeArchive();
        testDirectoryDocumentMediaTextRouting();
        testExplicitLineFallback();
        testHashLineFragmentAndDottedDirs();
        testNullAndNonLocalInputsDoNotCrash();
        testBatch05FileUrlSingleDecodeAndSpacePreview();
        testRedTeamB04ExactBareLocalAndEncodedColon();
        testInteractiveBrowserPolicy();
        testHeicAndAttachmentDisplayHelpers();
        testImageTranscodePolicyBoundaries();

        System.out.println("PASS PathTargetTest (" + passed + " assertions)");
    }

    private static void testFileUrlDecodingAndStripping() {
        PathTarget t1 = PathTarget.parse("file:///storage/emulated/0/%E6%96%87%E4%BB%B6.txt:8", 0);
        check(t1 != null && "/storage/emulated/0/文件.txt".equals(t1.path())
                && t1.line() == 8 && t1.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "file:/// UTF-8 percent decoding + :8 line extraction");

        PathTarget t2 = PathTarget.parse("file://localhost/sdcard/dir%20name/shot.png:12:4?v=1#top", 0);
        check(t2 != null && "/sdcard/dir name/shot.png".equals(t2.path())
                && t2.line() == 12 && t2.kind() == PathTarget.Kind.IMAGE,
            "file://localhost/ decoding + ?q#f and :line:col stripping -> IMAGE");

        PathTarget t3 = PathTarget.parse("FILE:///sdcard/build%20out/app-debug.apk?t=9#frag", 0);
        check(t3 != null && "/sdcard/build out/app-debug.apk".equals(t3.path())
                && t3.line() == 0 && t3.kind() == PathTarget.Kind.APK,
            "FILE:/// uppercase + query/frag stripping -> APK");
    }

    private static void testLineColonBeforeExtensionCheck() {
        PathTarget imgWithLine = PathTarget.parse("/sdcard/a.png:10", 0);
        check(imgWithLine != null && "/sdcard/a.png".equals(imgWithLine.path())
                && imgWithLine.line() == 10 && imgWithLine.kind() == PathTarget.Kind.IMAGE,
            "/sdcard/a.png:10 strips :10 before extension classification -> IMAGE");

        PathTarget webpWithCol = PathTarget.parse("/sdcard/photo.WEBP:3:7?raw=1#view", 0);
        check(webpWithCol != null && "/sdcard/photo.WEBP".equals(webpWithCol.path())
                && webpWithCol.line() == 3 && webpWithCol.kind() == PathTarget.Kind.IMAGE,
            "/sdcard/photo.WEBP:3:7?raw=1#view -> IMAGE at line 3");

        PathTarget spacedCode = PathTarget.parse("/data/a b.ts:12:4", 0);
        check(spacedCode != null && "/data/a b.ts".equals(spacedCode.path())
                && spacedCode.line() == 12 && spacedCode.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "/data/a b.ts:12:4 -> TEXT_OR_CODE at line 12");

        PathTarget shellScript = PathTarget.parse("/sdcard/deploy.sh:99", 0);
        check(shellScript != null && "/sdcard/deploy.sh".equals(shellScript.path())
                && shellScript.line() == 99 && shellScript.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "/sdcard/deploy.sh:99 -> TEXT_OR_CODE at line 99");
    }

    private static void testApkPrioritizedBeforeArchive() {
        for (String apk : List.of("/sdcard/app.apk", "/sdcard/Download/Release.APK?dl=1#end")) {
            PathTarget t = PathTarget.parse(apk, 0);
            check(t != null && t.kind() == PathTarget.Kind.APK, apk + " classified as APK before ARCHIVE");
        }

        for (String arc : List.of(
            "/sdcard/a.zip", "/sdcard/a.7z", "/sdcard/a.tar", "/sdcard/a.tgz",
            "/sdcard/a.tar.gz", "/sdcard/a.gz", "/sdcard/a.bz2", "/sdcard/a.xz",
            "/sdcard/a.rar", "/sdcard/a.jar"
        )) {
            PathTarget t = PathTarget.parse(arc, 0);
            check(t != null && t.kind() == PathTarget.Kind.ARCHIVE, arc + " classified as ARCHIVE");
        }
    }

    private static void testDirectoryDocumentMediaTextRouting() {
        for (String dir : List.of("/sdcard/Download/", "/", "/sdcard/sub/?q=1")) {
            PathTarget t = PathTarget.parse(dir, 0);
            check(t != null && t.kind() == PathTarget.Kind.DIRECTORY, dir + " -> DIRECTORY");
        }

        for (String doc : List.of(
            "/sdcard/report.pdf", "/sdcard/spec.docx", "/sdcard/budget.xlsx",
            "/sdcard/deck.pptx", "/sdcard/index.html", "/sdcard/page.htm"
        )) {
            PathTarget t = PathTarget.parse(doc, 0);
            check(t != null && t.kind() == PathTarget.Kind.DOCUMENT, doc + " -> DOCUMENT");
        }

        for (String media : List.of(
            "/sdcard/song.mp3", "/sdcard/clip.wav", "/sdcard/voice.ogg", "/sdcard/track.m4a",
            "/sdcard/lossless.flac", "/sdcard/audio.aac", "/sdcard/msg.opus",
            "/sdcard/video.mp4", "/sdcard/web.webm", "/sdcard/movie.mkv", "/sdcard/cam.mov"
        )) {
            PathTarget t = PathTarget.parse(media, 0);
            check(t != null && t.kind() == PathTarget.Kind.MEDIA, media + " -> MEDIA");
        }

        for (String text : List.of("/sdcard/README.md", "/sdcard/notes.txt", "/sdcard/Makefile", "/sdcard/data.json")) {
            PathTarget t = PathTarget.parse(text, 0);
            check(t != null && t.kind() == PathTarget.Kind.TEXT_OR_CODE, text + " -> TEXT_OR_CODE");
        }
    }

    private static void testExplicitLineFallback() {
        PathTarget explicit = PathTarget.parse("/sdcard/Main.java", 42);
        check(explicit != null && "/sdcard/Main.java".equals(explicit.path())
                && explicit.line() == 42 && explicit.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "explicitLine used when path has no embedded :line");

        PathTarget embedded = PathTarget.parse("/sdcard/Main.java:17", 0);
        check(embedded != null && "/sdcard/Main.java".equals(embedded.path()) && embedded.line() == 17,
            "embedded :17 used when explicitLine <= 0");
    }

    private static void testHashLineFragmentAndDottedDirs() {
        PathTarget hashRange = PathTarget.parse("file:///sdcard/notes.md#L10-L20", 0);
        check(hashRange != null && "/sdcard/notes.md".equals(hashRange.path())
                && hashRange.line() == 10 && hashRange.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "file:///sdcard/notes.md#L10-L20 extracts start line 10");

        PathTarget hashSingle = PathTarget.parse("/path/bili_upload.py?raw=1#L10", 0);
        check(hashSingle != null && "/path/bili_upload.py".equals(hashSingle.path())
                && hashSingle.line() == 10 && hashSingle.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "/path/bili_upload.py?raw=1#L10 extracts line 10");

        PathTarget nonLineFrag = PathTarget.parse("file:///sdcard/notes.md#heading", 0);
        check(nonLineFrag != null && "/sdcard/notes.md".equals(nonLineFrag.path())
                && nonLineFrag.line() == 0 && nonLineFrag.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "non-line #heading fragment yields line 0");

        PathTarget invalidHashLine = PathTarget.parse("/sdcard/notes.md#L0", 0);
        check(invalidHashLine != null && invalidHashLine.line() == 0, "#L0 yields line 0");

        PathTarget malformedHash = PathTarget.parse("/sdcard/notes.md#L10abc", 0);
        check(malformedHash != null && malformedHash.line() == 0, "#L10abc yields line 0");

        // Dotted directories without trailing slash classify as TEXT_OR_CODE so NativeWorkspaceTools stats them
        for (String dottedDir : List.of(
            "/data/data/ha.chi.neo/files/home/workspace/v0.2.16",
            "/data/data/ha.chi.neo/files/home/workspace/ha.chi.neo",
            "/data/data/ha.chi.neo/files/home/workspace/release.d"
        )) {
            PathTarget t = PathTarget.parse(dottedDir, 0);
            check(t != null && dottedDir.equals(t.path()) && t.line() == 0
                    && t.kind() == PathTarget.Kind.TEXT_OR_CODE,
                "dotted dir without slash -> TEXT_OR_CODE for remote stat: " + dottedDir);
        }

        // Large file with line number still classifies as TEXT_OR_CODE and preserves line
        PathTarget largeLine = PathTarget.parse("/data/data/ha.chi.neo/files/home/workspace/MainActivity.java:2000", 0);
        check(largeLine != null && largeLine.line() == 2000 && largeLine.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "MainActivity.java:2000 preserves line 2000 as TEXT_OR_CODE");
    }

    private static void testNullAndNonLocalInputsDoNotCrash() {
        PathTarget nil = PathTarget.parse(null, 0);
        check(nil == null || nil.path().isEmpty(), "null input handled without throwing");

        PathTarget empty = PathTarget.parse("", 0);
        check(empty == null || empty.path().isEmpty(), "empty input handled without throwing");
    }

    private static void testBatch05FileUrlSingleDecodeAndSpacePreview() {
        // #23: file:// URLs with %23, %3F, %2523 and #L12C3 row/col anchors
        PathTarget hashAndQ = PathTarget.parse("file:///sdcard/dir%20name/a%23b%3Fc.txt#L12", 0);
        check(hashAndQ != null && "/sdcard/dir name/a#b?c.txt".equals(hashAndQ.path())
                && hashAndQ.line() == 12 && hashAndQ.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "#23 file:// %23 and %3F decoded once with #L12");

        PathTarget rowCol = PathTarget.parse("file:///sdcard/notes.md#L12C3", 0);
        check(rowCol != null && "/sdcard/notes.md".equals(rowCol.path())
                && rowCol.line() == 12 && rowCol.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "#23 #L12C3 extracts line 12");

        PathTarget rowColRange = PathTarget.parse("file:///sdcard/notes.md#L12C3-L15C8", 0);
        check(rowColRange != null && "/sdcard/notes.md".equals(rowColRange.path())
                && rowColRange.line() == 12,
            "#23 #L12C3-L15C8 extracts start line 12");

        PathTarget classified = PathTarget.parseClassifiedLocal("/sdcard/dir name/a#b?c.txt:12");
        check(classified != null && "/sdcard/dir name/a#b?c.txt".equals(classified.path())
                && classified.line() == 12 && classified.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "#23 parseClassifiedLocal preserves literal # and ? and extracts :12");

        PathTarget literalPct = PathTarget.parseClassifiedLocal("/sdcard/a%23b.txt");
        check(literalPct != null && "/sdcard/a%23b.txt".equals(literalPct.path()) && literalPct.line() == 0,
            "#23 parseClassifiedLocal does not double-decode %23");
    }

    private static void testRedTeamB04ExactBareLocalAndEncodedColon() {
        PathTarget exactSpecial = PathTarget.ofExactPath("/workspace/a #1?b .txt ", 12);
        check(exactSpecial != null && "/workspace/a #1?b .txt ".equals(exactSpecial.path())
                && exactSpecial.line() == 12 && exactSpecial.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "RT-B04 ofExactPath preserves #, ?, trailing space, and line 12");

        PathTarget exactColon = PathTarget.ofExactPath("/workspace/log:12", 0);
        check(exactColon != null && "/workspace/log:12".equals(exactColon.path()) && exactColon.line() == 0,
            "RT-B04 ofExactPath preserves literal :12 filename");

        PathTarget bareSpecial = PathTarget.parseBareLocal("/workspace/a #1?b .txt ");
        check(bareSpecial != null && "/workspace/a #1?b .txt ".equals(bareSpecial.path()) && bareSpecial.line() == 0,
            "RT-B04 parseBareLocal preserves #, ? and trailing space");

        PathTarget bareHash = PathTarget.parseBareLocal("/workspace/a#1.txt");
        check(bareHash != null && "/workspace/a#1.txt".equals(bareHash.path()) && bareHash.line() == 0,
            "RT-B04 parseBareLocal preserves literal # inside filename");

        PathTarget bareQuestion = PathTarget.parseBareLocal("/workspace/a?b.txt");
        check(bareQuestion != null && "/workspace/a?b.txt".equals(bareQuestion.path()) && bareQuestion.line() == 0,
            "RT-B04 parseBareLocal preserves literal ? inside filename");

        PathTarget bareUrlPng = PathTarget.parseBareLocal("/path/a.PNG?t=123#frag");
        check(bareUrlPng != null && "/path/a.PNG".equals(bareUrlPng.path())
                && bareUrlPng.kind() == PathTarget.Kind.IMAGE && bareUrlPng.line() == 0,
            "RT-B04 parseBareLocal strips URL query/fragment after extension -> IMAGE");

        PathTarget bareUrlSection = PathTarget.parseBareLocal("/path/bili_upload.py?raw=1#section");
        check(bareUrlSection != null && "/path/bili_upload.py".equals(bareUrlSection.path()) && bareUrlSection.line() == 0,
            "RT-B04 parseBareLocal strips URL query/fragment -> TEXT_OR_CODE");

        PathTarget bareUrlLine = PathTarget.parseBareLocal("/path/bili_upload.py?raw=1#L10");
        check(bareUrlLine != null && "/path/bili_upload.py".equals(bareUrlLine.path()) && bareUrlLine.line() == 10,
            "RT-B04 parseBareLocal extracts #L10 line number");

        PathTarget encodedColon = PathTarget.parse("file:///workspace/time%3A12", 0);
        check(encodedColon != null && "/workspace/time:12".equals(encodedColon.path()) && encodedColon.line() == 0,
            "RT-B04 file:// %3A12 decoded after literal :line stripping preserves :12");

        PathTarget encodedColonWithLine = PathTarget.parse("file:///workspace/time%3A12:44", 0);
        check(encodedColonWithLine != null && "/workspace/time:12".equals(encodedColonWithLine.path())
                && encodedColonWithLine.line() == 44,
            "RT-B04 file:// %3A12:44 extracts literal :44 while preserving %3A12");

        // R2B-08: parseBareLocal dot in query/fragment vs dual-extension filenames
        PathTarget bareQueryDot = PathTarget.parseBareLocal("/workspace/a.png?v=1.2");
        check(bareQueryDot != null && "/workspace/a.png".equals(bareQueryDot.path())
                && bareQueryDot.kind() == PathTarget.Kind.IMAGE && bareQueryDot.line() == 0,
            "R2B-08 parseBareLocal strips ?v=1.2 query from a.png");
        PathTarget bareFragDot = PathTarget.parseBareLocal("/workspace/doc.md#v1.2");
        check(bareFragDot != null && "/workspace/doc.md".equals(bareFragDot.path())
                && bareFragDot.kind() == PathTarget.Kind.TEXT_OR_CODE && bareFragDot.line() == 0,
            "R2B-08 parseBareLocal strips #v1.2 numeric version fragment from doc.md");
        PathTarget dualExtSpecial = PathTarget.parseBareLocal("/workspace/a.v1#2.txt");
        check(dualExtSpecial != null && "/workspace/a.v1#2.txt".equals(dualExtSpecial.path())
                && dualExtSpecial.line() == 0,
            "R2B-08 parseBareLocal preserves dual-extension special filename /workspace/a.v1#2.txt");
    }

    private static void testInteractiveBrowserPolicy() {
        check(ToolBrowserPolicy.address("some search terms") == null,
            "strict address() still rejects plain search terms");
        java.net.URI direct = ToolBrowserPolicy.resolveAddressOrSearch("127.0.0.1:5173/app");
        check(direct != null && "http://127.0.0.1:5173/app".equals(direct.toASCIIString()),
            "resolveAddressOrSearch resolves loopback dev server");
        java.net.URI domain = ToolBrowserPolicy.resolveAddressOrSearch("example.com/docs");
        check(domain != null && "https://example.com/docs".equals(domain.toASCIIString()),
            "resolveAddressOrSearch upgrades bare domain to https");
        java.net.URI spaced = ToolBrowserPolicy.resolveAddressOrSearch("https://example.com/a b");
        check(spaced != null && "https://example.com/a%20b".equals(spaced.toASCIIString()),
            "resolveAddressOrSearch encodes spaces in pasted http(s) URL");
        java.net.URI bracketed = ToolBrowserPolicy.resolveAddressOrSearch("https://example.com/a[1]?q=a|b");
        check(bracketed != null && "https://example.com/a%5B1%5D?q=a%7Cb".equals(bracketed.toASCIIString()),
            "resolveAddressOrSearch encodes RFC-unsafe non-authority chars in pasted URL");
        java.net.URI search = ToolBrowserPolicy.resolveAddressOrSearch("hello world");
        check(search != null && "https://www.bing.com/search?q=hello%20world".equals(search.toASCIIString()),
            "resolveAddressOrSearch converts keywords to Bing search");
        java.net.URI numSearch = ToolBrowserPolicy.resolveAddressOrSearch("2026");
        check(numSearch != null && numSearch.toASCIIString().startsWith("https://www.bing.com/search?q="),
            "resolveAddressOrSearch treats plain numbers as search, not numeric IPv4");
        java.net.URI verSearch = ToolBrowserPolicy.resolveAddressOrSearch("v0.2.17");
        check(verSearch != null && verSearch.toASCIIString().startsWith("https://www.bing.com/search?q="),
            "resolveAddressOrSearch treats version strings as search, not bare domain");
        java.net.URI colonSearch = ToolBrowserPolicy.resolveAddressOrSearch("site:github.com HachiNeo");
        check(colonSearch != null && colonSearch.toASCIIString().startsWith("https://www.bing.com/search?q="),
            "resolveAddressOrSearch allows colon search queries like site:github.com");
        check(ToolBrowserPolicy.resolveAddressOrSearch("file:///etc/passwd") == null,
            "resolveAddressOrSearch rejects file:// scheme");
        check(ToolBrowserPolicy.resolveAddressOrSearch("javascript:alert(1)") == null,
            "resolveAddressOrSearch rejects javascript: scheme");
        check(ToolBrowserPolicy.resolveAddressOrSearch("http://user:pass@example.com") == null,
            "resolveAddressOrSearch rejects userinfo credentials without leaking to Bing");

        check(!ToolBrowserPolicy.allowed(java.net.URI.create("https://abc.surface.hachineo.invalid/x"), 9893),
            "allowed() blocks *.surface.hachineo.invalid");
        check(!ToolBrowserPolicy.allowed(java.net.URI.create("https://hachineo.invalid/"), 9893),
            "allowed() blocks hachineo.invalid");
        check(ToolBrowserPolicy.isBlockedInternalUrl("https://abc.surface.hachineo.invalid/surface.html", 9893),
            "isBlockedInternalUrl blocks virtual surface origin");
        check(ToolBrowserPolicy.isBlockedInternalUrl("http://127.0.0.1:9893/api/status", 9893),
            "isBlockedInternalUrl blocks gateway port");
        check(ToolBrowserPolicy.isBlockedInternalUrl("http://0x7f000002\\@evil.com/", 9893),
            "isBlockedInternalUrl blocks backslash authority confusion");
        check(ToolBrowserPolicy.isBlockedInternalUrl("file:///sdcard/a.html", 9893),
            "isBlockedInternalUrl blocks file://");
        check(ToolBrowserPolicy.isBlockedInternalUrl("content://ha.chi.neo.docs/x", 9893),
            "isBlockedInternalUrl blocks content://");
        check(!ToolBrowserPolicy.isBlockedInternalUrl("https://zh.wikipedia.org/wiki/哈基米?a=1", 9893),
            "isBlockedInternalUrl allows normal UTF-8 URLs");
        check(!ToolBrowserPolicy.isBlockedInternalUrl("http://127.0.0.1:5173/index.html", 9893),
            "isBlockedInternalUrl allows non-gateway local dev server");

        java.net.URI pv = java.net.URI.create("http://localhost:41234/0123456789abcdef01234567/index.html");
        check("0123456789abcdef01234567".equals(ToolBrowserPolicy.extractPreviewCap(pv)),
            "extractPreviewCap extracts 24-hex capability token");
        check("example.com/a".equals(ToolBrowserPolicy.safeDisplayOrigin("https://example.com/a?token=secret#frag")),
            "safeDisplayOrigin strips query and fragment");
    }

    private static void testHeicAndAttachmentDisplayHelpers() {
        for (String img : List.of("/ws/uploads/20261211083626-comment.heic", "/ws/photo.HEIF", "/ws/anim.avif")) {
            PathTarget t = PathTarget.parse(img, 0);
            check(t != null && t.kind() == PathTarget.Kind.IMAGE && t.isImage(), img + " -> IMAGE");
            check(ComposerTextUtil.isImagePath(img), "ComposerTextUtil.isImagePath: " + img);
        }
        check("image/heic".equals(PathTarget.guessMime("/ws/a.heic")), "guessMime .heic -> image/heic");
        check("image/heif".equals(PathTarget.guessMime("/ws/a.heif")), "guessMime .heif -> image/heif");
        check(ViewerModels.classify("/ws/a.heif", "", 1024) == ViewerModels.FileKind.IMAGE, "ViewerModels.classify .heif");
        check(new WorkspaceFiles.Entry("a.heif", false, "other", 100).isImage(), "WorkspaceFiles.Entry.isImage .heif");
        check(new WorkspaceFiles.Entry("a.heic", false, "other", 100).isImage(), "WorkspaceFiles.Entry.isImage .heic");

        check("巨婴模型完整解释.docx".equals(ComposerTextUtil.stripUploadStamp("20261211092356-巨婴模型完整解释.docx")),
            "stripUploadStamp removes 14-digit YYYYMMDDHHmmss- prefix");
        check("20261211-notes.docx".equals(ComposerTextUtil.stripUploadStamp("20261211-notes.docx")),
            "stripUploadStamp leaves 8-digit date prefix untouched");
        check("巨婴模型完整解释.docx".equals(ComposerTextUtil.displayAttachmentName(
                "/data/home/workspace/uploads/20261211092356-巨婴模型完整解释.docx",
                "20261211092356-巨婴模型完整解释.docx")),
            "displayAttachmentName strips stamp inside /uploads/");
        check("20261211092356-raw.log".equals(ComposerTextUtil.displayAttachmentName(
                "/data/home/workspace/logs/20261211092356-raw.log",
                "20261211092356-raw.log")),
            "displayAttachmentName preserves non-uploads filename");

        PathTarget exactHeic = PathTarget.ofExactPath("/photo.heic", 0);
        check(exactHeic != null && exactHeic.kind() == PathTarget.Kind.IMAGE && exactHeic.isImage(),
            "PathTarget.ofExactPath(\"/photo.heic\", 0) -> IMAGE");
        PathTarget exactIco = PathTarget.ofExactPath("/favicon.ico", 0);
        check(exactIco != null && exactIco.kind() == PathTarget.Kind.IMAGE && exactIco.isImage(),
            "PathTarget.ofExactPath(\"/favicon.ico\", 0) -> IMAGE");
        check("image/x-icon".equals(PathTarget.guessMime("/ws/favicon.ico")),
            "PathTarget.guessMime .ico -> image/x-icon");
        check("image/svg+xml".equals(PathTarget.guessMime("/ws/icon.svg")),
            "PathTarget.guessMime .svg -> image/svg+xml");
        PathTarget exactSvg = PathTarget.ofExactPath("/ws/icon.svg", 0);
        check(exactSvg != null && exactSvg.kind() == PathTarget.Kind.TEXT_OR_CODE,
            "PathTarget.ofExactPath .svg stays TEXT_OR_CODE for text viewer");
        check(new WorkspaceFiles.Entry("favicon.ico", false, "other", 100).isImage(),
            "WorkspaceFiles.Entry.isImage .ico");
        check("image/x-icon".equals(WorkspaceArchiveModels.parsePreview(
                "{\"ok\":true,\"name\":\"favicon.ico\",\"tempPath\":\"/tmp/favicon.ico\"}", "favicon.ico").mime()),
            "WorkspaceArchiveModels.parsePreview infers image/x-icon for .ico");
        check("image/svg+xml".equals(WorkspaceArchiveModels.parsePreview(
                "{\"ok\":true,\"name\":\"icon.svg\",\"tempPath\":\"/tmp/icon.svg\"}", "icon.svg").mime()),
            "WorkspaceArchiveModels.parsePreview infers image/svg+xml for .svg");
        PathTarget utf8Heic = PathTarget.parse("file:///ws/%E5%9B%BE%E7%89%87.heic", 0);
        check(utf8Heic != null && "/ws/图片.heic".equals(utf8Heic.path()) && utf8Heic.isImage(),
            "file:/// UTF-8 percent decoding via String UTF-8 overload -> IMAGE");
    }

    private static void testImageTranscodePolicyBoundaries() {
        // 1. mif1/msf1 must NOT short-circuit to heif before scanning compatible_brands
        byte[] mif1Avif = ftypBox(24, "mif1", "miaf", "avif");
        check("avif".equals(ImageTranscodePolicy.sniffFtypFormat(mif1Avif, mif1Avif.length)),
            "sniffFtypFormat mif1+avif -> avif");
        byte[] msf1Avis = ftypBox(24, "msf1", "miaf", "avis");
        check("avif".equals(ImageTranscodePolicy.sniffFtypFormat(msf1Avis, msf1Avis.length)),
            "sniffFtypFormat msf1+avis -> avif");
        byte[] mif1Miaf = ftypBox(20, "mif1", "miaf");
        check("heif".equals(ImageTranscodePolicy.sniffFtypFormat(mif1Miaf, mif1Miaf.length)),
            "sniffFtypFormat mif1+miaf -> heif");

        // 2. boxSize == 1 64-bit largesize support & boundary checks
        byte[] largeAvif = ftypLargeBox(32L, "mif1", "miaf", "avif");
        check("avif".equals(ImageTranscodePolicy.sniffFtypFormat(largeAvif, largeAvif.length)),
            "sniffFtypFormat boxSize==1 largesize mif1+avif -> avif");
        byte[] largeHeic = ftypLargeBox(28L, "heic", "mif1");
        check("heif".equals(ImageTranscodePolicy.sniffFtypFormat(largeHeic, largeHeic.length)),
            "sniffFtypFormat boxSize==1 largesize heic -> heif");
        byte[] largeTooSmall = ftypLargeBox(20L, "heic");
        check(ImageTranscodePolicy.sniffFtypFormat(largeTooSmall, largeTooSmall.length) == null,
            "sniffFtypFormat boxSize==1 largesize<24 rejected");
        check(ImageTranscodePolicy.sniffFtypFormat(largeHeic, 20) == null,
            "sniffFtypFormat boxSize==1 avail<24 rejected");

        // 3. Invalid 32-bit boxSize == 0 / 8 / 12 / 15 rejected
        for (int badSize : new int[] { 0, 8, 12, 15 }) {
            byte[] bad = ftypBox(badSize, "heic", "mif1");
            check(ImageTranscodePolicy.sniffFtypFormat(bad, bad.length) == null,
                "sniffFtypFormat rejects boxSize==" + badSize);
        }

        // 4. Video containers rejected (isom/iso2/mp41/mif1, pure video compat brands, bare hevc/hevx)
        byte[] isomVideo = ftypBox(28, "isom", "iso2", "mp41", "mif1");
        check(ImageTranscodePolicy.sniffFtypFormat(isomVideo, isomVideo.length) == null,
            "sniffFtypFormat rejects isom+iso2+mp41+mif1 video");
        for (String vidMajor : List.of("isom", "iso2", "iso5", "iso6", "dash", "avc1", "3gp7", "3g2b", "m4b ", "mp4v")) {
            byte[] v = ftypBox(20, vidMajor, "mif1");
            check(ImageTranscodePolicy.sniffFtypFormat(v, v.length) == null,
                "sniffFtypFormat rejects video major: " + vidMajor);
        }
        byte[] mif1Mp41 = ftypBox(24, "mif1", "mp41", "hevc");
        check(ImageTranscodePolicy.sniffFtypFormat(mif1Mp41, mif1Mp41.length) == null,
            "sniffFtypFormat rejects mif1+mp41+hevc without explicit still brand");
        byte[] mif1Mp41Heic = ftypBox(24, "mif1", "mp41", "heic");
        check("heif".equals(ImageTranscodePolicy.sniffFtypFormat(mif1Mp41Heic, mif1Mp41Heic.length)),
            "sniffFtypFormat accepts mif1+mp41+heic with explicit still brand");
        byte[] bareHevc = ftypBox(16, "hevc");
        check(ImageTranscodePolicy.sniffFtypFormat(bareHevc, bareHevc.length) == null,
            "sniffFtypFormat removes bare hevc from unconditional still image brands");
        byte[] bareHevx = ftypBox(16, "hevx");
        check(ImageTranscodePolicy.sniffFtypFormat(bareHevx, bareHevx.length) == null,
            "sniffFtypFormat removes bare hevx from unconditional still image brands");

        // 5. Long ftyp box > 64 bytes (supported by 256B head read)
        String[] manyCompat = new String[16];
        for (int i = 0; i < 15; i++) manyCompat[i] = "miaf";
        manyCompat[15] = "avif";
        byte[] longFtyp = ftypBox(16 + 16 * 4, "mif1", manyCompat);
        check("avif".equals(ImageTranscodePolicy.sniffFtypFormat(longFtyp, longFtyp.length)),
            "sniffFtypFormat scans compatible_brands past 64 bytes");

        // 6. isImageCandidate MIME & extension boundaries
        check(!ImageTranscodePolicy.isImageCandidate("video_no_ext", "video/mp4"),
            "isImageCandidate rejects video/mp4 even without extension");
        check(!ImageTranscodePolicy.isImageCandidate("audio_no_ext", "audio/mpeg"),
            "isImageCandidate rejects audio/mpeg without extension");
        check(!ImageTranscodePolicy.isImageCandidate("report", "application/pdf"),
            "isImageCandidate rejects application/pdf without extension");
        check(ImageTranscodePolicy.isImageCandidate("upload.bin", null),
            "isImageCandidate accepts upload.bin with null MIME");
        check(ImageTranscodePolicy.isImageCandidate("upload.bin", "application/octet-stream"),
            "isImageCandidate accepts upload.bin with application/octet-stream");
        check(ImageTranscodePolicy.isImageCandidate("upload.bin", "binary/octet-stream"),
            "isImageCandidate accepts upload.bin with binary/octet-stream");
        check(ImageTranscodePolicy.isImageCandidate("upload.bin", "*/*"),
            "isImageCandidate accepts upload.bin with */*");
        check(!ImageTranscodePolicy.isImageCandidate("upload.bin", "video/mp4"),
            "isImageCandidate rejects upload.bin with video/mp4 MIME");
        check(ImageTranscodePolicy.isImageCandidate("shot.hif", null),
            "isImageCandidate accepts .hif");
        check(ImageTranscodePolicy.isImageCandidate("burst.heics", null),
            "isImageCandidate accepts .heics");
        check(ImageTranscodePolicy.isImageCandidate("seq.heifs", null),
            "isImageCandidate accepts .heifs");
        check(!ImageTranscodePolicy.isImageCandidate("clip.mp4", null),
            "isImageCandidate rejects .mp4 with null MIME");

        // 7. replaceExtensionWithJpg extreme filenames
        check("2026.12.11.jpg".equals(ImageTranscodePolicy.replaceExtensionWithJpg("2026.12.11")),
            "replaceExtensionWithJpg preserves date segments 2026.12.11 -> 2026.12.11.jpg");
        check("dir.jpg".equals(ImageTranscodePolicy.replaceExtensionWithJpg("dir/")),
            "replaceExtensionWithJpg strips trailing slash dir/ -> dir.jpg");
        check("image.jpg".equals(ImageTranscodePolicy.replaceExtensionWithJpg("..")),
            "replaceExtensionWithJpg .. -> image.jpg");
        check("image.jpg".equals(ImageTranscodePolicy.replaceExtensionWithJpg(".")),
            "replaceExtensionWithJpg . -> image.jpg");
        check("image.jpg".equals(ImageTranscodePolicy.replaceExtensionWithJpg(".HEIC")),
            "replaceExtensionWithJpg .HEIC -> image.jpg");
        check("photo.jpg".equals(ImageTranscodePolicy.replaceExtensionWithJpg("photo.hif")),
            "replaceExtensionWithJpg photo.hif -> photo.jpg");
        check("burst.jpg".equals(ImageTranscodePolicy.replaceExtensionWithJpg("burst.heics")),
            "replaceExtensionWithJpg burst.heics -> burst.jpg");
        check("upload.jpg".equals(ImageTranscodePolicy.replaceExtensionWithJpg("upload.bin")),
            "replaceExtensionWithJpg upload.bin -> upload.jpg");
    }

    private static byte[] ftypBox(int declaredSize, String major, String... compats) {
        int len = 16 + compats.length * 4;
        byte[] b = new byte[len];
        b[0] = (byte) ((declaredSize >>> 24) & 0xFF);
        b[1] = (byte) ((declaredSize >>> 16) & 0xFF);
        b[2] = (byte) ((declaredSize >>> 8) & 0xFF);
        b[3] = (byte) (declaredSize & 0xFF);
        b[4] = 'f'; b[5] = 't'; b[6] = 'y'; b[7] = 'p';
        putBrand4(b, 8, major);
        for (int i = 0; i < compats.length; i++) putBrand4(b, 16 + i * 4, compats[i]);
        return b;
    }

    private static byte[] ftypLargeBox(long largeSize, String major, String... compats) {
        int len = 24 + compats.length * 4;
        byte[] b = new byte[len];
        b[3] = 1;
        b[4] = 'f'; b[5] = 't'; b[6] = 'y'; b[7] = 'p';
        for (int i = 0; i < 8; i++) b[8 + i] = (byte) ((largeSize >>> (56 - i * 8)) & 0xFFL);
        putBrand4(b, 16, major);
        for (int i = 0; i < compats.length; i++) putBrand4(b, 24 + i * 4, compats[i]);
        return b;
    }

    private static void putBrand4(byte[] dst, int off, String brand) {
        for (int i = 0; i < 4; i++) dst[off + i] = (byte) brand.charAt(i);
    }
}
