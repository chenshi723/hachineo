package ha.chi.neo;

import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerQuotaCodec;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.LiveStatusQueries;

import java.util.Calendar;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 额度与账本解码单测（覆盖 R5 stale/staleReason 与 R7 tok/tokOld）。
 */
public final class ComposerQuotaCodecTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testLoginQuotaStaleAndGroups();
        testBillingQuotaErrorsAndLegacyPaths();
        testBillingQuotaTokAndTokOld();
        testQueueForSessionExcludesOtherActiveRunFollow();
        testModelsCatalogListProvider();
        System.out.println("PASS ComposerQuotaCodecTest (" + passed + " assertions)");
    }

    private static void testLoginQuotaStaleAndGroups() {
        check(!ComposerQuotaCodec.parseLoginQuota("{\"loggedIn\":false}", "").hasData(),
            "loggedIn=false returns EMPTY");
        check(!ComposerQuotaCodec.parseLoginQuota("{\"loggedIn\":true,\"limits\":{}}", "").hasData(),
            "empty limits returns EMPTY");

        ComposerModels.QuotaBrief fresh = ComposerQuotaCodec.parseLoginQuota(
            "{\"loggedIn\":true,\"limits\":{\"fiveHour\":{\"used\":12.0},\"sevenDay\":{\"used\":34.0}}}",
            "gemini-2.5-pro");
        check(fresh.hasData() && !fresh.stale() && fresh.staleReason().isEmpty(),
            "fresh quota has stale=false and empty staleReason");
        check(Math.abs(fresh.fiveHourPct() - 12.0) < 1e-6 && Math.abs(fresh.sevenDayPct() - 34.0) < 1e-6,
            "fresh quota parses fiveHour/sevenDay");

        ComposerModels.QuotaBrief staleElig = ComposerQuotaCodec.parseLoginQuota(
            "{\"loggedIn\":true,\"limits\":{\"stale\":true,\"staleReason\":\"eligibility\","
                + "\"groups\":["
                + "  {\"key\":\"gemini\",\"shortName\":\"Gemini\",\"fiveHour\":{\"used\":8.0},\"sevenDay\":{\"used\":20.0}},"
                + "  {\"key\":\"3p\",\"shortName\":\"Claude/GPT\",\"fiveHour\":{\"used\":3.0},\"sevenDay\":{\"used\":5.0}}"
                + "]}}",
            "claude-sonnet-4-6");
        check(staleElig.hasData(), "stale quota still hasData");
        check(staleElig.stale(), "stale=true parsed from limits.stale");
        check("eligibility".equals(staleElig.staleReason()), "staleReason parsed: " + staleElig.staleReason());
        check(Math.abs(staleElig.fiveHourPct() - 3.0) < 1e-6 && Math.abs(staleElig.sevenDayPct() - 5.0) < 1e-6,
            "claude model still selects 3p group when stale");
        check(!staleElig.warn(), "low usage stale quota keeps warn=false (handled via stale())");
    }

    private static void testBillingQuotaErrorsAndLegacyPaths() {
        check(!ComposerQuotaCodec.parseBillingQuota("{\"error\":\"没有这家厂商\"}").hasData(),
            "error payload returns EMPTY");

        ComposerModels.QuotaBrief bal = ComposerQuotaCodec.parseBillingQuota("{\"balance\":0.42,\"currency\":\"$\"}");
        check(bal.hasData() && bal.warn() && "余额 $0.42".equals(bal.shortLabel()) && bal.buckets().isEmpty(),
            "balance path works and keeps buckets empty");

        ComposerModels.QuotaBrief legacyToday = ComposerQuotaCodec.parseBillingQuota("{\"todayTokens\":2500000}");
        check(legacyToday.hasData() && "今日 2.5M".equals(legacyToday.shortLabel()) && legacyToday.buckets().isEmpty(),
            "explicit todayTokens path works");
    }

    private static void testBillingQuotaTokAndTokOld() {
        long todayStartMs = localMidnightMs();
        long yesterdayBucket = todayStartMs - 3_600_000L; // yesterday 23:00 -> hourMs + 3600s == todayStartMs (excluded)
        long todayBucket0 = todayStartMs;                  // today 00:00 -> included
        long todayBucket1 = todayStartMs + 3_600_000L;     // today 01:00 -> included

        // 1. Today + yesterday + tokOld -> shortLabel "今日 ...", buckets MUST be empty
        String json1 = "{"
            + "\"id\":\"minimax\",\"kind\":\"none\",\"hasKey\":true,\"since\":1700000000000,"
            + "\"tok\":["
            + "  [" + yesterdayBucket + ", 1000, 500, 500],"
            + "  [" + todayBucket0 + ", 600, 400, 200],"
            + "  [" + todayBucket1 + ", 200, 100, 0]"
            + "],"
            + "\"tokOld\":{\"in\":3000,\"out\":1000,\"cache\":1000}"
            + "}";
        // today = 1200 + 300 = 1500 -> 1.5k
        // total = 2000 + 1500 + 5000 = 8500 -> 8.5k
        ComposerModels.QuotaBrief q1 = ComposerQuotaCodec.parseBillingQuota(json1);
        check(q1.hasData(), "tok + tokOld returns hasData");
        check(q1.buckets().isEmpty(), "CRITICAL: billing tok/tokOld MUST keep buckets empty");
        check(!q1.warn(), "billing tok summary is not warn");
        check("今日 1.5k".equals(q1.shortLabel()), "shortLabel formats todayTok: " + q1.shortLabel());
        check("本机账本 · 今日 1.5k · 累计 8.5k tokens".equals(q1.detail()),
            "detail formats today & total: " + q1.detail());

        // 2. Only historical tok + tokOld (todayTok == 0, totalTok > 0) -> shortLabel "累计 ..."
        String jsonHistOnly = "{"
            + "\"id\":\"openai\",\"kind\":\"none\","
            + "\"tok\":[[" + (todayStartMs - 7_200_000L) + ", 500000, 250000, 250000]],"
            + "\"tokOld\":{\"in\":1000000,\"out\":500000,\"cache\":0}"
            + "}";
        // today = 0, total = 2,500,000 -> 2.5M
        ComposerModels.QuotaBrief qHist = ComposerQuotaCodec.parseBillingQuota(jsonHistOnly);
        check(qHist.hasData() && qHist.buckets().isEmpty(), "historical-only tokOld hasData with empty buckets");
        check("累计 2.5M".equals(qHist.shortLabel()), "historical-only uses 累计 prefix: " + qHist.shortLabel());
        check("本机账本 · 今日 0 · 累计 2.5M tokens".equals(qHist.detail()),
            "historical-only detail: " + qHist.detail());

        // 3. Large numbers + small numbers (<1000 and >=1B)
        String jsonSmallAndBillion = "{"
            + "\"tok\":[[" + todayBucket0 + ", 400, 120, 80]],"
            + "\"tokOld\":{\"in\":2000000000,\"out\":500000000,\"cache\":0}"
            + "}";
        ComposerModels.QuotaBrief qBig = ComposerQuotaCodec.parseBillingQuota(jsonSmallAndBillion);
        check("今日 600".equals(qBig.shortLabel()), "sub-1k formatted as plain integer: " + qBig.shortLabel());
        check("本机账本 · 今日 600 · 累计 2.5B tokens".equals(qBig.detail()),
            "multi-billion total formatted with B: " + qBig.detail());

        // 4. Empty / zero tok + tokOld -> EMPTY
        check(!ComposerQuotaCodec.parseBillingQuota("{\"id\":\"none\",\"tok\":[],\"tokOld\":{\"in\":0,\"out\":0,\"cache\":0}}").hasData(),
            "zero tok and tokOld returns EMPTY");
        check(!ComposerQuotaCodec.parseBillingQuota("{\"id\":\"none\"}").hasData(),
            "missing tok and tokOld returns EMPTY");
    }

    private static void testQueueForSessionExcludesOtherActiveRunFollow() {
        LiveStatusModels.ActiveRunInfo runB = new LiveStatusModels.ActiveRunInfo(
            "runB", "c-b", "", "running task B", "/ws", "", 1000L, false, false, "default", List.of(), List.of());
        LiveStatusModels.ActiveRunInfo runSidB = new LiveStatusModels.ActiveRunInfo(
            "runSidB", "c-sb", "sidB", "running sidB", "/ws", "", 1200L, false, false, "default", List.of(), List.of());
        LiveStatusModels.QueueEntry qOrphan = new LiveStatusModels.QueueEntry(
            "q-orphan", "c1", "orphan msg", "", "", 10L, false, false, false, false);
        LiveStatusModels.QueueEntry qFollowB = new LiveStatusModels.QueueEntry(
            "q-followB", "c2", "queued for B", "", "runB", 20L, false, false, false, false);
        LiveStatusModels.QueueEntry qChainB = new LiveStatusModels.QueueEntry(
            "q-chainB", "c3", "chained behind q-followB", "", "q-followB", 25L, false, false, false, false);
        LiveStatusModels.QueueEntry qIntr = new LiveStatusModels.QueueEntry(
            "q-intr", "c4", "interrupted blank", "", "", 30L, true, true, false, false);
        LiveStatusModels.QueueEntry qDeadFollow = new LiveStatusModels.QueueEntry(
            "q-dead", "c5", "dead follow orphan", "", "runDead", 35L, false, false, false, false);
        LiveStatusModels.QueueEntry qOtherSid = new LiveStatusModels.QueueEntry(
            "q-sidC", "c6", "sidC item", "sidC", "", 40L, false, false, false, false);
        LiveStatusModels.QueueEntry qFollowSidB = new LiveStatusModels.QueueEntry(
            "q-followSidB", "c7", "follow runSidB", "", "runSidB", 45L, false, false, false, false);

        LiveStatusModels.LiveSnapshot snap = new LiveStatusModels.LiveSnapshot(
            List.of(runB, runSidB),
            List.of(qOrphan, qFollowB, qChainB, qIntr, qDeadFollow, qOtherSid, qFollowSidB),
            List.of(), Map.of(), 3, "antigravity", "gemini", ""
        );

        // Blank new page (sessionId="", trackedRunId=""):
        // Must include claimable orphan, intr, dead-follow orphan; MUST EXCLUDE follow=runB, chain->runB, follow=runSidB, sidC.
        List<LiveStatusModels.QueueEntry> blankQueue = LiveStatusQueries.queueForSession(snap, "", "");
        check(blankQueue.stream().anyMatch(q -> "q-orphan".equals(q.id())), "blank page includes claimable orphan");
        check(blankQueue.stream().anyMatch(q -> "q-intr".equals(q.id())), "blank page includes interrupted orphan");
        check(blankQueue.stream().anyMatch(q -> "q-dead".equals(q.id())), "blank page includes orphan whose followed run already ended");
        check(blankQueue.stream().noneMatch(q -> "q-followB".equals(q.id())),
            "blank page MUST exclude non-intr item following active runB");
        check(blankQueue.stream().noneMatch(q -> "q-chainB".equals(q.id())),
            "blank page MUST exclude item transitively following active runB");
        check(blankQueue.stream().noneMatch(q -> "q-followSidB".equals(q.id())),
            "blank page MUST exclude non-intr item following active runSidB");
        check(blankQueue.stream().noneMatch(q -> "q-sidC".equals(q.id())),
            "blank page MUST exclude item owned by sidC");

        // Blank page actively tracking runA: excludes follow=runB too
        List<LiveStatusModels.QueueEntry> trackAQueue = LiveStatusQueries.queueForSession(snap, "", "runA");
        check(trackAQueue.stream().noneMatch(q -> "q-followB".equals(q.id())),
            "blank page tracking runA MUST exclude follow=runB");

        // Existing session sidB sees q-followSidB via runSidB.sessionId == sidB
        List<LiveStatusModels.QueueEntry> sidBQueue = LiveStatusQueries.queueForSession(snap, "sidB", "");
        check(sidBQueue.stream().anyMatch(q -> "q-followSidB".equals(q.id())),
            "session sidB includes item following runSidB");
    }

    private static void testModelsCatalogListProvider() {
        String json = "{"
            + "\"provider\":\"antigravity\","
            + "\"listProvider\":\"gemini-key\","
            + "\"current\":\"gemini-4-neon\","
            + "\"defaultModel\":\"gemini-3.8-flash\","
            + "\"nativeModels\":true,"
            + "\"models\":[{\"id\":\"gemini-3.1-pro\",\"name\":\"Gemini 3.1 Pro\",\"context_window\":1048576}],"
            + "\"providers\":["
            + "  {\"id\":\"antigravity\",\"label\":\"Antigravity\",\"usable\":true},"
            + "  {\"id\":\"gemini-key\",\"label\":\"Gemini Key\",\"usable\":true}"
            + "]"
            + "}";
        ComposerModels.ModelsCatalog cat = ComposerCodec.parseModelsCatalog(json);
        check("antigravity".equals(cat.provider()), "session provider remains antigravity: " + cat.provider());
        check("gemini-key".equals(cat.listProvider()), "listProvider decoded as gemini-key: " + cat.listProvider());
        check("gemini-key".equals(cat.effectiveListProvider()),
            "effectiveListProvider returns gemini-key when browsing cross-provider: " + cat.effectiveListProvider());
    }

    private static long localMidnightMs() {
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }
}
