package ha.chi.neo.ui.net;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/** Content-Range + unified read-only retry budget contracts without Android or a live gateway. */
public final class WorkspaceFileClientTest {
    private static int passed;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        passed++;
    }

    private static WorkspaceFileClient.Reply reply(int status, String body, boolean partial) {
        return new WorkspaceFileClient.Reply(
            status, new WorkspaceFileClient.Sample(body.getBytes(StandardCharsets.UTF_8), partial));
    }

    private static void testRangeHasMore() {
        check(WorkspaceFileClient.rangeHasMore("bytes 0-7/64", 8), "file has more than the prefix");
        check(!WorkspaceFileClient.rangeHasMore("bytes 0-7/8", 8), "206 can contain the entire small file");
        check(WorkspaceFileClient.rangeHasMore("bytes 0-7/*", 8), "unknown total is conservatively marked partial");
        check(WorkspaceFileClient.rangeHasMore(null, 8), "missing header cannot be declared complete");
        check(WorkspaceFileClient.rangeHasMore("invalid", 8), "malformed header cannot be declared complete");
        check(WorkspaceFileClient.rangeHasMore("bytes 100-107/8", 8), "invalid offsets are not treated as complete");
    }

    private static void assertSingleAttemptException(IOException toThrow, boolean preInterrupt, String label) {
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger refreshes = new AtomicInteger();
        Throwable caught = null;
        try {
            if (preInterrupt) Thread.currentThread().interrupt();
            WorkspaceFileClient.requestWith(() -> {
                attempts.incrementAndGet();
                throw toThrow;
            }, refreshes::incrementAndGet, false);
        } catch (Throwable t) {
            caught = t;
        } finally {
            if (preInterrupt) Thread.interrupted();
        }
        check(caught == toThrow, label + ": rethrows exact exception");
        check(attempts.get() == 1 && refreshes.get() == 0,
            label + ": expected 1 attempt / 0 refreshes, got " + attempts.get() + "/" + refreshes.get());
    }

    private static void testWorkspaceFileRequestWith() throws IOException {
        // 1) 206 Partial Content succeeds in 1 attempt and preserves partial flag
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            WorkspaceFileClient.Reply out = WorkspaceFileClient.requestWith(() -> {
                attempts.incrementAndGet();
                return reply(206, "prefix", true);
            }, refreshes::incrementAndGet, false);
            check(out.status() == 206 && out.sample().partial() && "prefix".equals(out.sample().utf8()),
                "206 partial Range preserves payload and partial flag");
            check(attempts.get() == 1 && refreshes.get() == 0, "206 partial Range takes 1 attempt / 0 refreshes");
        }

        // 2) Non-retryable read exceptions: 1 attempt, 0 retries
        assertSingleAttemptException(new SocketTimeoutException("read timeout"), false, "SocketTimeoutException");
        assertSingleAttemptException(new InterruptedIOException("cancelled"), false, "InterruptedIOException");
        assertSingleAttemptException(new ConnectException("broken while interrupted"), true, "pre-interrupted IOException");
        assertSingleAttemptException(new DevBridgeClient.ResponseTooLargeException("too large"), false, "ResponseTooLargeException");

        // 3) HTTP 500: 1 attempt, 0 retries
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            boolean threw = false;
            try {
                WorkspaceFileClient.requestWith(() -> {
                    attempts.incrementAndGet();
                    return reply(500, "{\"error\":\"boom\"}", false);
                }, refreshes::incrementAndGet, false);
            } catch (IOException e) {
                threw = "boom".equals(e.getMessage());
            }
            check(threw, "HTTP 500 throws IOException with parsed message");
            check(attempts.get() == 1 && refreshes.get() == 0, "HTTP 500 takes 1 attempt / 0 refreshes");
        }

        // 4) ConnectException -> 1 refresh -> 200 OK (2 attempts + 1 refresh)
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            WorkspaceFileClient.Reply out = WorkspaceFileClient.requestWith(() -> {
                if (attempts.incrementAndGet() == 1) throw new ConnectException("refused");
                return reply(200, "recovered", false);
            }, refreshes::incrementAndGet, false);
            check(out.ok() && "recovered".equals(out.sample().utf8()), "ConnectException recovers on retry");
            check(attempts.get() == 2 && refreshes.get() == 1, "ConnectException takes 2 attempts / 1 refresh");
        }

        // 5) 401 and 403 -> 1 refresh -> 200 OK (2 attempts + 1 refresh)
        for (int authCode : new int[] { 401, 403 }) {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            WorkspaceFileClient.Reply out = WorkspaceFileClient.requestWith(() -> {
                if (attempts.incrementAndGet() == 1) return reply(authCode, "", false);
                return reply(200, "ok-" + authCode, false);
            }, refreshes::incrementAndGet, false);
            check(out.ok() && ("ok-" + authCode).equals(out.sample().utf8()), authCode + " recovers on retry");
            check(attempts.get() == 2 && refreshes.get() == 1, authCode + " takes 2 attempts / 1 refresh");
        }

        // 6) No 3rd attempt on repeated ConnectException, ConnectException -> 401, or repeated 401/403
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            boolean threw = false;
            try {
                WorkspaceFileClient.requestWith(() -> {
                    attempts.incrementAndGet();
                    throw new ConnectException("still down");
                }, refreshes::incrementAndGet, false);
            } catch (ConnectException e) {
                threw = true;
            }
            check(threw && attempts.get() == 2 && refreshes.get() == 1, "repeated ConnectException stops after 2 attempts");
        }
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            boolean threw = false;
            try {
                WorkspaceFileClient.requestWith(() -> {
                    if (attempts.incrementAndGet() == 1) throw new ConnectException("restarting");
                    return reply(401, "", false);
                }, refreshes::incrementAndGet, false);
            } catch (IOException e) {
                threw = "HTTP 401".equals(e.getMessage());
            }
            check(threw && attempts.get() == 2 && refreshes.get() == 1,
                "ConnectException followed by 401 never stacks a 3rd attempt");
        }
        for (int authCode : new int[] { 401, 403 }) {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            boolean threw = false;
            try {
                WorkspaceFileClient.requestWith(() -> {
                    attempts.incrementAndGet();
                    return reply(authCode, "", false);
                }, refreshes::incrementAndGet, false);
            } catch (IOException e) {
                threw = ("HTTP " + authCode).equals(e.getMessage());
            }
            check(threw && attempts.get() == 2 && refreshes.get() == 1,
                "repeated " + authCode + " stops after 2 attempts");
        }

        // 7) initialRenewed=true consumes single retry budget upfront -> 1 attempt / 0 refreshes
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            boolean threw = false;
            try {
                WorkspaceFileClient.requestWith(() -> {
                    attempts.incrementAndGet();
                    throw new ConnectException("already renewed");
                }, refreshes::incrementAndGet, true);
            } catch (ConnectException e) {
                threw = true;
            }
            check(threw && attempts.get() == 1 && refreshes.get() == 0,
                "initialRenewed=true skips retry on ConnectException");
        }
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            boolean threw = false;
            try {
                WorkspaceFileClient.requestWith(() -> {
                    attempts.incrementAndGet();
                    return reply(401, "", false);
                }, refreshes::incrementAndGet, true);
            } catch (IOException e) {
                threw = true;
            }
            check(threw && attempts.get() == 1 && refreshes.get() == 0,
                "initialRenewed=true skips retry on 401");
        }
    }

    private static void testNativeChatFetchLocalImageWith() {
        byte[] png = new byte[] { (byte) 0x89, 0x50, 0x4E, 0x47 };

        // 1) Non-retryable kinds -> 1 attempt / 0 refreshes
        DevBridgeClient.ReadFailureKind[] nonRetryable = new DevBridgeClient.ReadFailureKind[] {
            DevBridgeClient.ReadFailureKind.READ_TIMEOUT,
            DevBridgeClient.ReadFailureKind.INTERRUPTED,
            DevBridgeClient.ReadFailureKind.RESPONSE_TOO_LARGE,
            DevBridgeClient.ReadFailureKind.HTTP_ERROR,
        };
        int[] statuses = new int[] { 0, 0, 413, 500 };
        for (int i = 0; i < nonRetryable.length; i++) {
            DevBridgeClient.ReadFailureKind kind = nonRetryable[i];
            int status = statuses[i];
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            NativeChatClient.BytesResult out = NativeChatClient.fetchLocalImageWith(() -> {
                attempts.incrementAndGet();
                return new NativeChatClient.ImageAttempt(
                    new NativeChatClient.BytesResult(false, null, status, kind.name()), kind);
            }, () -> {
                refreshes.incrementAndGet();
                return null;
            });
            check(!out.ok() && out.statusCode() == status && kind.name().equals(out.error()),
                "NativeChatClient " + kind + " returns original failure");
            check(attempts.get() == 1 && refreshes.get() == 0,
                "NativeChatClient " + kind + " takes 1 attempt / 0 refreshes");
        }

        // 2) DISCONNECTED & AUTH_EXPIRED -> 2 attempts + 1 refresh
        for (DevBridgeClient.ReadFailureKind kind : new DevBridgeClient.ReadFailureKind[] {
                DevBridgeClient.ReadFailureKind.DISCONNECTED,
                DevBridgeClient.ReadFailureKind.AUTH_EXPIRED }) {
            int firstCode = kind == DevBridgeClient.ReadFailureKind.AUTH_EXPIRED ? 401 : 0;
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            NativeChatClient.BytesResult out = NativeChatClient.fetchLocalImageWith(() -> {
                if (attempts.incrementAndGet() == 1) {
                    return new NativeChatClient.ImageAttempt(
                        new NativeChatClient.BytesResult(false, null, firstCode, "first fail"), kind);
                }
                return new NativeChatClient.ImageAttempt(
                    new NativeChatClient.BytesResult(true, png, 200, null),
                    DevBridgeClient.ReadFailureKind.NONE);
            }, () -> {
                refreshes.incrementAndGet();
                return null;
            });
            check(out.ok() && out.statusCode() == 200 && out.data() == png,
                "NativeChatClient " + kind + " recovers on retry");
            check(attempts.get() == 2 && refreshes.get() == 1,
                "NativeChatClient " + kind + " takes 2 attempts / 1 refresh");
        }

        // 3) Single budget: repeated AUTH_EXPIRED stops at 2 attempts + 1 refresh
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            NativeChatClient.BytesResult out = NativeChatClient.fetchLocalImageWith(() -> {
                attempts.incrementAndGet();
                return new NativeChatClient.ImageAttempt(
                    new NativeChatClient.BytesResult(false, null, 403, "HTTP 403"),
                    DevBridgeClient.ReadFailureKind.AUTH_EXPIRED);
            }, () -> {
                refreshes.incrementAndGet();
                return null;
            });
            check(!out.ok() && out.statusCode() == 403, "NativeChatClient repeated 403 returns failed 403");
            check(attempts.get() == 2 && refreshes.get() == 1, "NativeChatClient stops after 2 attempts");
        }

        // 4) Aborts on refresh error without 2nd attempt
        {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger refreshes = new AtomicInteger();
            NativeChatClient.BytesResult out = NativeChatClient.fetchLocalImageWith(() -> {
                attempts.incrementAndGet();
                return new NativeChatClient.ImageAttempt(
                    new NativeChatClient.BytesResult(false, null, 401, "HTTP 401"),
                    DevBridgeClient.ReadFailureKind.AUTH_EXPIRED);
            }, () -> {
                refreshes.incrementAndGet();
                return "本地网关未就绪";
            });
            check(!out.ok() && out.statusCode() == 401 && "本地网关未就绪".equals(out.error()),
                "NativeChatClient aborts on refresh error preserving original status");
            check(attempts.get() == 1 && refreshes.get() == 1,
                "NativeChatClient failed refresh does not run 2nd attempt");
        }
    }

    public static void main(String[] args) throws IOException {
        testRangeHasMore();
        testWorkspaceFileRequestWith();
        testNativeChatFetchLocalImageWith();
        System.out.println("PASS WorkspaceFileClientTest (" + passed + " assertions)");
    }
}
