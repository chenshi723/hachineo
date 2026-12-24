package ha.chi.neo.ui.net;

import ha.chi.neo.ui.files.WorkspaceViewerBackend;
import ha.chi.neo.ui.model.ViewerModels;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Wave 6 Tier-2 contract tests for WorkspaceViewerClient's 10 pure URL/parser helpers
 * plus RawFileResult TOO_LARGE contentLength invariants (zero Android runtime/network).
 */
public final class WorkspaceViewerClientWave6Test {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testEncodeQueryParam();
        testUrlBuilders();
        testParseStatBody();
        testParseSaveBody();
        testParseGitDiffBody();
        testParseSimpleBody();
        testParseMtimeHeader();
        testRawFileResultTooLargeSize();
        testFetchFileRawWith();
        System.out.println("PASS WorkspaceViewerClientWave6Test (" + passed + " assertions)");
    }

    private static void testEncodeQueryParam() {
        check("".equals(WorkspaceViewerClient.encodeQueryParam(null)), "encodeQueryParam null");
        check("".equals(WorkspaceViewerClient.encodeQueryParam("")), "encodeQueryParam empty");
        check("azAZ09-_.~".equals(WorkspaceViewerClient.encodeQueryParam("azAZ09-_.~")),
            "encodeQueryParam preserves RFC 3986 unreserved chars");
        check("file%20name.txt%20".equals(WorkspaceViewerClient.encodeQueryParam("file name.txt ")),
            "encodeQueryParam encodes spaces and trailing space as %20");
        check("trail%20%20".equals(WorkspaceViewerClient.encodeQueryParam("trail  ")),
            "encodeQueryParam preserves multiple trailing spaces");
        check("%2Fa%2Bb%25c%3Fd%26e%23f%3Dg".equals(WorkspaceViewerClient.encodeQueryParam("/a+b%c?d&e#f=g")),
            "encodeQueryParam percent-encodes reserved chars uppercase");
        check("%E4%B8%AD%E6%96%87%2F%E6%B5%8B%E8%AF%95%20.md%20".equals(
            WorkspaceViewerClient.encodeQueryParam("中文/测试 .md ")),
            "encodeQueryParam UTF-8 multibyte and trailing space");
    }

    private static void testUrlBuilders() {
        // buildStatUrl
        check("/api/file/stat?path=%2Fsdcard%2Fwork%2Fnote.md".equals(
            WorkspaceViewerClient.buildStatUrl("/sdcard/work/note.md")),
            "buildStatUrl normal path");
        check("/api/file/stat?path=%2Fsdcard%2Fspace%20".equals(
            WorkspaceViewerClient.buildStatUrl("/sdcard/space ")),
            "buildStatUrl preserves trailing space");
        check("/api/file/stat?path=".equals(WorkspaceViewerClient.buildStatUrl(null)),
            "buildStatUrl null path");

        // buildFileUrl
        check("/api/file?path=%2Fsdcard%2Fa%20b%2F%E6%96%87%E6%A1%A3.txt%20".equals(
            WorkspaceViewerClient.buildFileUrl("/sdcard/a b/文档.txt ")),
            "buildFileUrl spaces UTF-8 and trailing space");
        check("/api/file?path=".equals(WorkspaceViewerClient.buildFileUrl(null)),
            "buildFileUrl null path");

        // buildSaveUrl (with/without force, negative mtime, trailing space)
        check("/api/file/save?path=%2Fa%2Fb.txt&mtime=1700000000123".equals(
            WorkspaceViewerClient.buildSaveUrl("/a/b.txt", 1700000000123L, false)),
            "buildSaveUrl without force");
        check("/api/file/save?path=%2Fa%2Fb.txt&mtime=1700000000123&force=1".equals(
            WorkspaceViewerClient.buildSaveUrl("/a/b.txt", 1700000000123L, true)),
            "buildSaveUrl with force=1");
        check("/api/file/save?path=%2Fa%2Ftrail%20&mtime=0&force=1".equals(
            WorkspaceViewerClient.buildSaveUrl("/a/trail ", -99L, true)),
            "buildSaveUrl clamps negative mtime to 0 and preserves trailing space");

        // buildGitDiffUrl
        check("/api/git/diff?dir=%2Frepo%2Fsrc&file=%2Frepo%2Fsrc%2FApp.java".equals(
            WorkspaceViewerClient.buildGitDiffUrl("/repo/src/App.java")),
            "buildGitDiffUrl nested file");
        check("/api/git/diff?dir=%2F&file=%2FREADME.md".equals(
            WorkspaceViewerClient.buildGitDiffUrl("/README.md")),
            "buildGitDiffUrl root-level file");
        check("/api/git/diff?dir=%2F&file=rel.txt".equals(
            WorkspaceViewerClient.buildGitDiffUrl("rel.txt")),
            "buildGitDiffUrl relative path falls back to / dir");
        check("/api/git/diff?dir=%2Frepo%20&file=%2Frepo%20%2Ffile%20".equals(
            WorkspaceViewerClient.buildGitDiffUrl("/repo /file ")),
            "buildGitDiffUrl preserves trailing spaces in dir and file");
    }

    private static void testParseStatBody() {
        WorkspaceViewerClient.StatResult ok = WorkspaceViewerClient.parseStatBody(
            "{\"path\":\"/w/a.md\",\"dir\":false,\"kind\":\"text\",\"size\":4096,\"mtime\":1700000000123.75,\"readonly\":true}");
        check(ok.ok() && "/w/a.md".equals(ok.path()) && !ok.dir() && "text".equals(ok.kind())
            && ok.size() == 4096L && ok.mtime() == 1700000000123L && ok.readonly()
            && ok.statusCode() == 200 && ok.error().isEmpty(),
            "parseStatBody 1-arg happy path");

        WorkspaceViewerClient.StatResult dir = WorkspaceViewerClient.parseStatBody(
            200, "{\"path\":\"/w/sub\",\"dir\":true}", "", "/fallback");
        check(dir.ok() && dir.dir() && "dir".equals(dir.kind()) && "/w/sub".equals(dir.path()),
            "parseStatBody directory defaults kind to dir");

        WorkspaceViewerClient.StatResult fallback = WorkspaceViewerClient.parseStatBody(
            200, "{\"size\":-50,\"mtime\":12}", "", "/w/trail ");
        check(fallback.ok() && "/w/trail ".equals(fallback.path()) && fallback.size() == 0L && fallback.mtime() == 12L,
            "parseStatBody fallbackPath and negative size clamp");

        WorkspaceViewerClient.StatResult apiErr = WorkspaceViewerClient.parseStatBody(
            200, "{\"error\":\"forbidden\",\"message\":\"permission denied\"}", "", "/secret");
        check(!apiErr.ok() && "permission denied".equals(apiErr.error()) && "/secret".equals(apiErr.path()),
            "parseStatBody 200 with error prefers message");

        WorkspaceViewerClient.StatResult err403 = WorkspaceViewerClient.parseStatBody(
            403, "{\"error\":\"forbidden\"}", "HTTP 403", "/p");
        check(!err403.ok() && err403.statusCode() == 403 && "forbidden".equals(err403.error()),
            "parseStatBody 403 error");

        WorkspaceViewerClient.StatResult err500 = WorkspaceViewerClient.parseStatBody(500, "", "gateway down", "/p");
        check(!err500.ok() && err500.statusCode() == 500 && "gateway down".equals(err500.error()),
            "parseStatBody 500 preserves fallbackErr");

        WorkspaceViewerClient.StatResult bad200 = WorkspaceViewerClient.parseStatBody(200, "{bad", "", "/p");
        check(!bad200.ok() && !bad200.error().isEmpty(), "parseStatBody rejects malformed JSON on 200");

        WorkspaceViewerClient.StatResult empty200 = WorkspaceViewerClient.parseStatBody(200, "", "", "/p");
        check(!empty200.ok() && !empty200.error().isEmpty(), "parseStatBody rejects empty body on 200");
    }

    private static void testParseSaveBody() {
        ViewerModels.SaveOutcome ok = WorkspaceViewerClient.parseSaveBody(
            200, "{\"ok\":true,\"mtime\":1700000000555.9}", "");
        check(ok.ok() && ok.newMtime() == 1700000000555L && !ok.isConflict() && ok.error().isEmpty(),
            "parseSaveBody 200 happy path with float mtime");

        ViewerModels.SaveOutcome okFalse = WorkspaceViewerClient.parseSaveBody(
            200, "{\"ok\":false,\"error\":\"disk_full\",\"message\":\"No space left\"}", "");
        check(!okFalse.ok() && !okFalse.isConflict() && "No space left".equals(okFalse.error()),
            "parseSaveBody 200 ok=false");

        ViewerModels.SaveOutcome gone = WorkspaceViewerClient.parseSaveBody(
            409, "{\"error\":\"gone\"}", "");
        check(!gone.ok() && gone.isConflict() && gone.isGone() && !gone.isChanged() && "gone".equals(gone.error()),
            "parseSaveBody 409 gone");

        ViewerModels.SaveOutcome changed = WorkspaceViewerClient.parseSaveBody(
            409, "{\"error\":\"changed on disk\",\"mtime\":1700000009999.4,\"message\":\"modified externally\"}", "");
        check(!changed.ok() && changed.isConflict() && changed.isChanged() && !changed.isGone()
            && changed.newMtime() == 1700000009999L && "modified externally".equals(changed.error()),
            "parseSaveBody 409 changed on disk");

        ViewerModels.SaveOutcome notLoaded = WorkspaceViewerClient.parseSaveBody(
            409, "{\"error\":\"not loaded\",\"mtime\":12345}", "");
        check(!notLoaded.ok() && notLoaded.isConflict() && notLoaded.isChanged() && notLoaded.newMtime() == 12345L,
            "parseSaveBody 409 not loaded maps to changed conflict");

        ViewerModels.SaveOutcome bad409 = WorkspaceViewerClient.parseSaveBody(409, "{bad", "");
        check(!bad409.ok() && bad409.isConflict() && bad409.isChanged(),
            "parseSaveBody 409 malformed body degrades safely to changed conflict");

        ViewerModels.SaveOutcome err500Json = WorkspaceViewerClient.parseSaveBody(
            500, "{\"error\":\"EIO\",\"message\":\"write failed\"}", "HTTP 500");
        check(!err500Json.ok() && !err500Json.isConflict() && "write failed".equals(err500Json.error()),
            "parseSaveBody 500 JSON error");

        ViewerModels.SaveOutcome err500Malformed = WorkspaceViewerClient.parseSaveBody(500, "{bad", "net timeout");
        check(!err500Malformed.ok() && "net timeout".equals(err500Malformed.error()),
            "parseSaveBody 500 malformed preserves fallbackErr");

        ViewerModels.SaveOutcome err500Empty = WorkspaceViewerClient.parseSaveBody(500, "", "");
        check(!err500Empty.ok() && "HTTP 500".equals(err500Empty.error()),
            "parseSaveBody 500 empty falls back to HTTP 500");

        ViewerModels.SaveOutcome bad200 = WorkspaceViewerClient.parseSaveBody(200, "{bad", "");
        check(!bad200.ok() && !bad200.error().isEmpty(),
            "parseSaveBody 200 malformed JSON never fakes ok=true");

        ViewerModels.SaveOutcome arr200 = WorkspaceViewerClient.parseSaveBody(200, "[]", "");
        check(!arr200.ok() && !arr200.error().isEmpty(),
            "parseSaveBody 200 non-object JSON never fakes ok=true");
    }

    private static void testParseGitDiffBody() {
        String sampleDiff = "@@ -1,2 +1,2 @@\n-old\n+new\n";
        check(sampleDiff.equals(WorkspaceViewerClient.parseGitDiffBody(
            200, "{\"diff\":\"@@ -1,2 +1,2 @@\\n-old\\n+new\\n\"}")),
            "parseGitDiffBody normal diff");
        check("".equals(WorkspaceViewerClient.parseGitDiffBody(
            200, "{\"notRepo\":true,\"diff\":\"should ignore\"}")),
            "parseGitDiffBody notRepo returns empty");
        check("".equals(WorkspaceViewerClient.parseGitDiffBody(
            200, "{\"error\":\"git failed\",\"diff\":\"should ignore\"}")),
            "parseGitDiffBody error field returns empty");
        check("".equals(WorkspaceViewerClient.parseGitDiffBody(500, "{\"diff\":\"x\"}")),
            "parseGitDiffBody non-2xx returns empty");
        check("".equals(WorkspaceViewerClient.parseGitDiffBody(200, "{bad")),
            "parseGitDiffBody malformed JSON returns empty");
        check("".equals(WorkspaceViewerClient.parseGitDiffBody(200, "")),
            "parseGitDiffBody empty returns empty");
    }

    private static void testParseSimpleBody() {
        WorkspaceViewerClient.SimpleResult ok = WorkspaceViewerClient.parseSimpleBody(
            200, "{\"ok\":true,\"message\":\"install started\"}", "");
        check(ok.ok() && "install started".equals(ok.message()) && ok.statusCode() == 200,
            "parseSimpleBody 200 ok=true");

        WorkspaceViewerClient.SimpleResult empty200 = WorkspaceViewerClient.parseSimpleBody(200, "", "");
        check(empty200.ok() && empty200.message().isEmpty(), "parseSimpleBody 200 empty body -> ok=true");

        WorkspaceViewerClient.SimpleResult failMsg = WorkspaceViewerClient.parseSimpleBody(
            200, "{\"ok\":false,\"error\":\"code\",\"message\":\"blocked\"}", "");
        check(!failMsg.ok() && "blocked".equals(failMsg.message()),
            "parseSimpleBody 200 ok=false prefers message");

        WorkspaceViewerClient.SimpleResult failErr = WorkspaceViewerClient.parseSimpleBody(
            200, "{\"ok\":false,\"error\":\"no_shizuku\"}", "");
        check(!failErr.ok() && "no_shizuku".equals(failErr.message()),
            "parseSimpleBody 200 ok=false falls back to error");

        WorkspaceViewerClient.SimpleResult implicitErr = WorkspaceViewerClient.parseSimpleBody(
            200, "{\"error\":\"denied\"}", "");
        check(!implicitErr.ok() && "denied".equals(implicitErr.message()),
            "parseSimpleBody 200 error without ok key -> ok=false");

        WorkspaceViewerClient.SimpleResult bad200 = WorkspaceViewerClient.parseSimpleBody(200, "{bad", "");
        check(!bad200.ok() && !bad200.message().isEmpty(), "parseSimpleBody 200 malformed JSON -> ok=false");

        WorkspaceViewerClient.SimpleResult err500 = WorkspaceViewerClient.parseSimpleBody(500, "{bad", "conn reset");
        check(!err500.ok() && err500.statusCode() == 500 && "conn reset".equals(err500.message()),
            "parseSimpleBody 500 preserves fallbackErr");
    }

    private static void testParseMtimeHeader() {
        check(WorkspaceViewerClient.parseMtimeHeader("1700000000123.789") == 1700000000123L,
            "parseMtimeHeader float ms floors to long");
        check(WorkspaceViewerClient.parseMtimeHeader("1700000000123") == 1700000000123L,
            "parseMtimeHeader integer ms");
        check(WorkspaceViewerClient.parseMtimeHeader("  1700000000456.2  ") == 1700000000456L,
            "parseMtimeHeader trims surrounding whitespace");
        check(WorkspaceViewerClient.parseMtimeHeader("0") == 0L
            && WorkspaceViewerClient.parseMtimeHeader("0.9") == 0L,
            "parseMtimeHeader zero");
        check(WorkspaceViewerClient.parseMtimeHeader("9007199254740991") == 9007199254740991L,
            "parseMtimeHeader max safe JS integer");
        for (String bad : new String[] { null, "", "   ", "-1", "-0.1", "NaN", "Infinity", "-Infinity", "abc", "9007199254740992" }) {
            check(WorkspaceViewerClient.parseMtimeHeader(bad) == 0L,
                "parseMtimeHeader rejects invalid/null: " + bad);
        }
    }

    private static void testRawFileResultTooLargeSize() {
        long twentyFiveMb = 25L << 20;
        WorkspaceViewerClient.RawFileResult clientExact = new WorkspaceViewerClient.RawFileResult(
            false, null, "text/plain", 100L, true, twentyFiveMb, 200, "");
        check(clientExact.tooLarge() && clientExact.contentLength() == twentyFiveMb && clientExact.size() == twentyFiveMb,
            "P1-7: client RawFileResult preserves exact Content-Length when tooLarge");

        WorkspaceViewerClient.RawFileResult clientChunked = new WorkspaceViewerClient.RawFileResult(
            false, null, "text/plain", 100L, true, -1L, 200, "");
        check(clientChunked.tooLarge() && clientChunked.size() == ViewerModels.MAX_VIEW_BYTES + 1L,
            "P1-7: client RawFileResult clamps unknown Content-Length to MAX_VIEW_BYTES+1 when tooLarge");

        WorkspaceViewerClient.RawFileResult clientStaleSmall = new WorkspaceViewerClient.RawFileResult(
            false, null, "text/plain", 100L, true, 10_240L, 200, "");
        check(clientStaleSmall.size() == ViewerModels.MAX_VIEW_BYTES + 1L,
            "P1-7: client RawFileResult never reports stale 10KB size when tooLarge");

        byte[] hello = "hello".getBytes(StandardCharsets.UTF_8);
        WorkspaceViewerClient.RawFileResult clientNormal = new WorkspaceViewerClient.RawFileResult(
            true, hello, "text/plain", 100L, false, 0L, 200, "");
        check(clientNormal.ok() && !clientNormal.tooLarge() && clientNormal.size() == 5L,
            "P1-7: client RawFileResult normal file size falls back to bytes.length");

        WorkspaceViewerBackend.RawFileResult backendExact = new WorkspaceViewerBackend.RawFileResult(
            false, null, "text/plain", 100L, true, twentyFiveMb, 200, "");
        check(backendExact.tooLarge() && backendExact.size() == twentyFiveMb,
            "P1-7: backend RawFileResult preserves exact Content-Length when tooLarge");

        WorkspaceViewerBackend.RawFileResult backendCompat = new WorkspaceViewerBackend.RawFileResult(
            false, null, "text/plain", 100L, true, 200, "");
        check(backendCompat.tooLarge() && backendCompat.size() == ViewerModels.MAX_VIEW_BYTES + 1L,
            "P1-7: backend RawFileResult 7-arg compat constructor clamps to MAX_VIEW_BYTES+1 when tooLarge");
    }

    private static void testFetchFileRawWith() {
        byte[] mdBytes = "# hello\n".getBytes(StandardCharsets.UTF_8);

        // 1) 200 OK with X-Mtime preserves mtime/contentType/bytes in 1 attempt
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            WorkspaceViewerClient.RawFileResult out = WorkspaceViewerClient.fetchFileRawWith(() -> {
                attempts.incrementAndGet();
                return new WorkspaceViewerClient.RawAttempt(
                    new WorkspaceViewerClient.RawFileResult(
                        true, mdBytes, "text/markdown; charset=utf-8", 1700000001234L, false, mdBytes.length, 200, ""),
                    DevBridgeClient.ReadFailureKind.NONE);
            }, () -> {
                refreshes.incrementAndGet();
                return null;
            });
            check(out.ok() && out.mtime() == 1700000001234L
                && "text/markdown; charset=utf-8".equals(out.contentType())
                && out.bytes() == mdBytes,
                "fetchFileRawWith 200 preserves mtime, contentType, and bytes");
            check(attempts.get() == 1 && refreshes.get() == 0, "fetchFileRawWith 200 takes 1 attempt / 0 refreshes");
        }

        // 2) tooLarge -> 1 attempt / 0 refreshes
        {
            long exact = 24L << 20;
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            WorkspaceViewerClient.RawFileResult out = WorkspaceViewerClient.fetchFileRawWith(() -> {
                attempts.incrementAndGet();
                return new WorkspaceViewerClient.RawAttempt(
                    new WorkspaceViewerClient.RawFileResult(
                        false, null, "application/octet-stream", 1700000009999L, true, exact, 200, ""),
                    DevBridgeClient.ReadFailureKind.RESPONSE_TOO_LARGE);
            }, () -> {
                refreshes.incrementAndGet();
                return null;
            });
            check(!out.ok() && out.tooLarge() && out.size() == exact && out.mtime() == 1700000009999L,
                "fetchFileRawWith tooLarge returns original result");
            check(attempts.get() == 1 && refreshes.get() == 0, "fetchFileRawWith tooLarge takes 1 attempt / 0 refreshes");
        }

        // 3) READ_TIMEOUT / INTERRUPTED / HTTP_ERROR -> 1 attempt / 0 refreshes
        DevBridgeClient.ReadFailureKind[] nonRetryable = new DevBridgeClient.ReadFailureKind[] {
            DevBridgeClient.ReadFailureKind.READ_TIMEOUT,
            DevBridgeClient.ReadFailureKind.INTERRUPTED,
            DevBridgeClient.ReadFailureKind.HTTP_ERROR,
        };
        int[] statuses = new int[] { 0, 0, 500 };
        for (int i = 0; i < nonRetryable.length; i++) {
            DevBridgeClient.ReadFailureKind kind = nonRetryable[i];
            int status = statuses[i];
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            WorkspaceViewerClient.RawFileResult out = WorkspaceViewerClient.fetchFileRawWith(() -> {
                attempts.incrementAndGet();
                return new WorkspaceViewerClient.RawAttempt(
                    new WorkspaceViewerClient.RawFileResult(false, null, "", 0L, false, status, kind.name()),
                    kind);
            }, () -> {
                refreshes.incrementAndGet();
                return null;
            });
            check(!out.ok() && out.statusCode() == status && kind.name().equals(out.error()),
                "fetchFileRawWith " + kind + " returns original failure");
            check(attempts.get() == 1 && refreshes.get() == 0,
                "fetchFileRawWith " + kind + " takes 1 attempt / 0 refreshes");
        }

        // 4) DISCONNECTED & AUTH_EXPIRED -> 2 attempts + 1 refresh
        for (DevBridgeClient.ReadFailureKind kind : new DevBridgeClient.ReadFailureKind[] {
                DevBridgeClient.ReadFailureKind.DISCONNECTED,
                DevBridgeClient.ReadFailureKind.AUTH_EXPIRED }) {
            int firstStatus = kind == DevBridgeClient.ReadFailureKind.AUTH_EXPIRED ? 401 : 0;
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            WorkspaceViewerClient.RawFileResult out = WorkspaceViewerClient.fetchFileRawWith(() -> {
                if (attempts.incrementAndGet() == 1) {
                    return new WorkspaceViewerClient.RawAttempt(
                        new WorkspaceViewerClient.RawFileResult(false, null, "", 0L, false, firstStatus, "first"),
                        kind);
                }
                return new WorkspaceViewerClient.RawAttempt(
                    new WorkspaceViewerClient.RawFileResult(
                        true, mdBytes, "text/plain", 1700000002222L, false, mdBytes.length, 200, ""),
                    DevBridgeClient.ReadFailureKind.NONE);
            }, () -> {
                refreshes.incrementAndGet();
                return null;
            });
            check(out.ok() && out.mtime() == 1700000002222L, "fetchFileRawWith " + kind + " recovers on retry");
            check(attempts.get() == 2 && refreshes.get() == 1,
                "fetchFileRawWith " + kind + " takes 2 attempts / 1 refresh");
        }

        // 5) No stacked 3rd attempt (DISCONNECTED -> AUTH_EXPIRED, AUTH_EXPIRED -> AUTH_EXPIRED)
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            WorkspaceViewerClient.RawFileResult out = WorkspaceViewerClient.fetchFileRawWith(() -> {
                if (attempts.incrementAndGet() == 1) {
                    return new WorkspaceViewerClient.RawAttempt(
                        new WorkspaceViewerClient.RawFileResult(false, null, "", 0L, false, 0, "conn reset"),
                        DevBridgeClient.ReadFailureKind.DISCONNECTED);
                }
                return new WorkspaceViewerClient.RawAttempt(
                    new WorkspaceViewerClient.RawFileResult(false, null, "", 0L, false, 401, "HTTP 401"),
                    DevBridgeClient.ReadFailureKind.AUTH_EXPIRED);
            }, () -> {
                refreshes.incrementAndGet();
                return null;
            });
            check(!out.ok() && out.statusCode() == 401, "fetchFileRawWith returns 2nd attempt 401");
            check(attempts.get() == 2 && refreshes.get() == 1,
                "fetchFileRawWith DISCONNECTED -> AUTH_EXPIRED never stacks a 3rd attempt");
        }

        // 6) Failed refresh preserves original status (403 and 0) without 2nd attempt
        for (int origStatus : new int[] { 403, 0 }) {
            DevBridgeClient.ReadFailureKind kind = origStatus == 403
                ? DevBridgeClient.ReadFailureKind.AUTH_EXPIRED
                : DevBridgeClient.ReadFailureKind.DISCONNECTED;
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            WorkspaceViewerClient.RawFileResult out = WorkspaceViewerClient.fetchFileRawWith(() -> {
                attempts.incrementAndGet();
                return new WorkspaceViewerClient.RawAttempt(
                    new WorkspaceViewerClient.RawFileResult(false, null, "", 0L, false, origStatus, "orig"),
                    kind);
            }, () -> {
                refreshes.incrementAndGet();
                return "本地网关未就绪";
            });
            check(!out.ok() && out.statusCode() == origStatus && "本地网关未就绪".equals(out.error()),
                "fetchFileRawWith failed refresh preserves status " + origStatus);
            check(attempts.get() == 1 && refreshes.get() == 1,
                "fetchFileRawWith failed refresh stops after 1 attempt / 1 refresh");
        }
    }
}
