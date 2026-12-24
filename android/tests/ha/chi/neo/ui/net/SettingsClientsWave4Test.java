package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.ui.model.ProjectInstrModels;
import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.model.SessionsPageLogic;
import ha.chi.neo.ui.model.DevkitActionPolicy;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsEnvelope;
import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.model.SettingsProviderModels;
import ha.chi.neo.ui.settings.NoGuardUnlockHelper;
import ha.chi.neo.ui.settings.ProviderFetchModelsHelper;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Wave 4/5 Tier-2 contract unit tests for SettingsProviderClient, SettingsCoreClient,
 * and SettingsOpsClient pure payload/path builders & response parsers (zero Android runtime/network).
 */
public final class SettingsClientsWave4Test {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        // 1. SettingsProviderClient
        testProviderUrlBuildersAndModelsCatalogHelpers();
        testProviderClientAll12ResponseParsers();

        // 2. SettingsCoreClient
        testCoreClientAllowlistTimeoutsAndConstants();
        testCoreClientSettingsUiSafeFontsAndUploadIsolation();
        testCoreClientExecMemPrivNotifyDeviceToolsAndOp();

        // 3. SettingsOpsClient
        testOpsClientPayloadAndPathBuilders();
        testOpsClientUpdateStorageReconcileDoctorAndAllParsers();

        // 4. R-120 Core/Provider unified object-root, flat/nested/alias, 409 & single-parse contracts
        testR120UnifiedSettingsRootParityAndSingleParse();

        // 5. R-121 Explicit per-endpoint success/failure response contracts
        testR121EndpointResponseContracts();

        // 6. Upload staging lifecycle, cleanup & caller source-reading differences
        testUploadStagingLifecycleAndCallerDifferences();

        // 7. Devkit verify vs repair distinct receipts, non-completion handoff & single primary entry per state (R-130)
        testR130DevkitVerifyRepairReceiptsAndSinglePrimaryPolicy();

        System.out.println("PASS SettingsClientsWave4Test (" + passed + " assertions)");
    }

    // ── 1. SettingsProviderClient ─────────────────────────────────────────

    private static void testProviderUrlBuildersAndModelsCatalogHelpers() {
        // 3 URL builders
        check("/api/login/status".equals(SettingsProviderClient.buildLoginStatusPath(false)),
            "buildLoginStatusPath(false)");
        check("/api/login/status?refresh=1".equals(SettingsProviderClient.buildLoginStatusPath(true)),
            "buildLoginStatusPath(true)");

        check("/api/billing?id=deepseek".equals(SettingsProviderClient.buildBillingPath("deepseek", false)),
            "buildBillingPath basic");
        check("/api/billing?id=my%20gw%2F1&refresh=1".equals(SettingsProviderClient.buildBillingPath(" my gw/1 ", true)),
            "buildBillingPath trims, URL-encodes space as %20, appends refresh=1");
        check("/api/billing?id=".equals(SettingsProviderClient.buildBillingPath(null, false)),
            "buildBillingPath null id");

        check("/api/models".equals(SettingsProviderClient.buildModelsPath(null, false)),
            "buildModelsPath empty no refresh");
        check("/api/models?refresh=1".equals(SettingsProviderClient.buildModelsPath("  ", true)),
            "buildModelsPath blank with refresh");
        check("/api/models?browse=my%20prov".equals(SettingsProviderClient.buildModelsPath(" my prov ", false)),
            "buildModelsPath browse only");
        check("/api/models?browse=my%20prov&refresh=1".equals(SettingsProviderClient.buildModelsPath("my prov", true)),
            "buildModelsPath browse + refresh");

        // ModelsCatalog.effectiveCurrentId() & findModel()
        SettingsProviderClient.ModelOption m1 = new SettingsProviderClient.ModelOption(
            "gpt-4o", "GPT-4o", 128000, 16384, List.of("text", "image"), true, List.of("low", "high"), "low");
        SettingsProviderClient.ModelOption m2 = new SettingsProviderClient.ModelOption(
            "gpt-4o-mini", "", -10, -5, List.of("text"), false, List.of(), "");
        check(m1.supportsImage() && !m2.supportsImage() && "gpt-4o-mini".equals(m2.name())
            && m2.contextWindow() == 0 && m2.maxOutputTokens() == 0,
            "ModelOption supportsImage, name fallback, non-negative clamps");

        SettingsProviderClient.ModelsCatalog withCurrent = new SettingsProviderClient.ModelsCatalog(
            "p", "p", "p", "gpt-4o-mini", "gpt-4o", false, "low", "low", List.of("low"),
            128000, 16384, 0, 0, 0, true, List.of(m1, m2), List.of());
        check("gpt-4o-mini".equals(withCurrent.effectiveCurrentId()),
            "effectiveCurrentId prefers explicit current");
        check(m1.equals(withCurrent.findModel("gpt-4o")) && m2.equals(withCurrent.findModel("gpt-4o-mini"))
            && withCurrent.findModel("missing") == null && withCurrent.findModel("") == null
            && withCurrent.findModel(null) == null,
            "ModelsCatalog.findModel found/missing/empty/null");

        SettingsProviderClient.ModelsCatalog nonNativeDefault = new SettingsProviderClient.ModelsCatalog(
            "p", "p", "p", "", "gpt-4o", false, "", "", List.of(),
            0, 0, 0, 0, 0, false, List.of(m1, m2), List.of());
        check("gpt-4o".equals(nonNativeDefault.effectiveCurrentId()),
            "effectiveCurrentId falls back to defaultModel when !nativeModels");

        SettingsProviderClient.ModelsCatalog nonNativeFirst = new SettingsProviderClient.ModelsCatalog(
            "p", "p", "p", "", "", false, "", "", List.of(),
            0, 0, 0, 0, 0, false, List.of(m1, m2), List.of());
        check("gpt-4o".equals(nonNativeFirst.effectiveCurrentId()),
            "effectiveCurrentId falls back to first model when !nativeModels and defaultModel empty");

        SettingsProviderClient.ModelsCatalog nativeEmptyCurrent = new SettingsProviderClient.ModelsCatalog(
            "p", "p", "p", "", "gpt-4o", true, "", "", List.of(),
            0, 0, 0, 0, 0, true, List.of(m1, m2), List.of());
        check("".equals(nativeEmptyCurrent.effectiveCurrentId()),
            "effectiveCurrentId stays empty when nativeModels=true and current empty");
        check("".equals(SettingsProviderClient.ModelsCatalog.EMPTY.effectiveCurrentId()),
            "ModelsCatalog.EMPTY effectiveCurrentId is empty");
    }

    private static void testProviderClientAll12ResponseParsers() {
        // 1. parseProvidersBody
        SettingsProviderClient.ProvidersResult prOk = SettingsProviderClient.parseProvidersBody(
            "{\"active\":\"agy\",\"providers\":[{\"id\":\"agy\",\"label\":\"Antigravity\",\"login\":true,\"active\":true}]}");
        check(prOk.ok() && prOk.error().isEmpty() && "agy".equals(prOk.data().activeId())
            && prOk.data().providers().size() == 1,
            "parseProvidersBody happy path");
        SettingsProviderClient.ProvidersResult prBad = SettingsProviderClient.parseProvidersBody("{bad");
        check(!prBad.ok() && prBad.data().providers().isEmpty() && !prBad.error().isEmpty(),
            "parseProvidersBody malformed JSON");
        SettingsProviderClient.ProvidersResult prErr = SettingsProviderClient.parseProvidersBody(
            "{\"error\":\"gateway unavailable\"}");
        check(!prErr.ok() && prErr.data().activeId().isEmpty() && "gateway unavailable".equals(prErr.error()),
            "parseProvidersBody rejects error envelope");
        SettingsProviderClient.ProvidersResult prEmpty = SettingsProviderClient.parseProvidersBody("{}");
        check(prEmpty.ok() && prEmpty.data().activeId().isEmpty() && prEmpty.data().providers().isEmpty(),
            "parseProvidersBody empty object yields empty ProvidersData");

        // 2. parseSaveProviderBody
        SettingsProviderClient.SaveProviderResult spOk = SettingsProviderClient.parseSaveProviderBody(
            "{\"ok\":true,\"id\":\"c1\",\"keyCleared\":true,\"keyIgnored\":false,\"plainHttp\":true,"
            + "\"warning\":\"http only\",\"provider\":{\"id\":\"c1\",\"label\":\"Custom\",\"custom\":true,\"hasKey\":false}}");
        check(spOk.ok() && spOk.statusCode() == 200 && !spOk.isBusy() && "c1".equals(spOk.id())
            && spOk.provider() != null && spOk.keyCleared() && !spOk.keyIgnored()
            && spOk.plainHttp() && "http only".equals(spOk.warning()) && spOk.error().isEmpty(),
            "parseSaveProviderBody happy path");
        SettingsProviderClient.SaveProviderResult sp409 = SettingsProviderClient.parseSaveProviderBody(
            "{\"error\":\"busy\",\"message\":\"running turn\"}", 409, "HTTP 409");
        check(!sp409.ok() && sp409.isBusy() && sp409.statusCode() == 409
            && "busy".equals(sp409.errorCode()) && "running turn".equals(sp409.error()),
            "parseSaveProviderBody 409 isBusy()");
        SettingsProviderClient.SaveProviderResult spBusyCode = SettingsProviderClient.parseSaveProviderBody(
            "{\"ok\":false,\"error\":\"busy\"}", 200, "");
        check(!spBusyCode.ok() && spBusyCode.isBusy() && "busy".equals(spBusyCode.error()),
            "parseSaveProviderBody errorCode=busy isBusy()");
        SettingsProviderClient.SaveProviderResult spBad = SettingsProviderClient.parseSaveProviderBody("{bad", 500, "gateway 500");
        check(!spBad.ok() && spBad.statusCode() == 500 && "gateway 500".equals(spBad.error()),
            "parseSaveProviderBody malformed JSON preserves fallbackErr");

        // 3. parseTestProviderBody
        SettingsProviderClient.TestProviderResult tpOk = SettingsProviderClient.parseTestProviderBody(
            "{\"ok\":true,\"status\":200,\"message\":\"ok\"}");
        check(tpOk.ok() && tpOk.upstreamStatus() == 200 && "ok".equals(tpOk.message()) && tpOk.error().isEmpty(),
            "parseTestProviderBody happy path");
        SettingsProviderClient.TestProviderResult tpFail = SettingsProviderClient.parseTestProviderBody(
            "{\"ok\":false,\"status\":401,\"error\":\"invalid_api_key\"}");
        check(!tpFail.ok() && tpFail.upstreamStatus() == 401 && "invalid_api_key".equals(tpFail.error()),
            "parseTestProviderBody failure");
        SettingsProviderClient.TestProviderResult tpBad = SettingsProviderClient.parseTestProviderBody("{bad");
        check(!tpBad.ok() && tpBad.upstreamStatus() == 0 && !tpBad.error().isEmpty(),
            "parseTestProviderBody malformed JSON");

        // 4. parseLoginStatusBody
        SettingsProviderClient.LoginStatusResult lsOk = SettingsProviderClient.parseLoginStatusBody(
            "{\"loggedIn\":true,\"email\":\"a@b.c\",\"verificationRequired\":true,\"verifyUrl\":\"https://v.test/1\"}");
        check(lsOk.ok() && lsOk.status() != null && lsOk.status().loggedIn()
            && lsOk.status().verificationRequired() && "https://v.test/1".equals(lsOk.status().verifyUrl()),
            "parseLoginStatusBody happy path");
        SettingsProviderClient.LoginStatusResult lsBad = SettingsProviderClient.parseLoginStatusBody("{bad");
        check(!lsBad.ok() && lsBad.status() == null && !lsBad.error().isEmpty(),
            "parseLoginStatusBody malformed JSON");

        // 5. parseLoginStartBody
        SettingsProviderClient.LoginStartResult startOk = SettingsProviderClient.parseLoginStartBody(
            "{\"ok\":true,\"pending\":true,\"url\":\"https://auth.test/go\"}");
        check(startOk.ok() && startOk.info() != null && "https://auth.test/go".equals(startOk.info().authUrl())
            && startOk.error().isEmpty(),
            "parseLoginStartBody happy path");
        SettingsProviderClient.LoginStartResult startFail = SettingsProviderClient.parseLoginStartBody(
            "{\"ok\":false,\"message\":\"cli missing\"}");
        check(!startFail.ok() && startFail.info() != null && "cli missing".equals(startFail.error()),
            "parseLoginStartBody ok=false");
        SettingsProviderClient.LoginStartResult startBad = SettingsProviderClient.parseLoginStartBody("{bad");
        check(!startBad.ok() && startBad.info() == null && !startBad.error().isEmpty(),
            "parseLoginStartBody malformed JSON");

        // 6. parseLoginCodeBody
        SettingsProviderClient.OpResult codeOk = SettingsProviderClient.parseLoginCodeBody("{\"ok\":true,\"output\":\"accepted\"}");
        check(codeOk.ok() && "accepted".equals(codeOk.message()) && codeOk.error().isEmpty(),
            "parseLoginCodeBody happy path with output fallback");
        SettingsProviderClient.OpResult codeFail = SettingsProviderClient.parseLoginCodeBody("{\"ok\":false,\"error\":\"bad_code\",\"message\":\"expired\"}");
        check(!codeFail.ok() && "bad_code".equals(codeFail.errorCode()) && "expired".equals(codeFail.error()),
            "parseLoginCodeBody failure");
        check(!SettingsProviderClient.parseLoginCodeBody("{bad").ok(), "parseLoginCodeBody malformed JSON");

        // 7. parseCancelLoginBody
        check(SettingsProviderClient.parseCancelLoginBody("{\"ok\":true}").ok(), "parseCancelLoginBody happy path");
        SettingsProviderClient.OpResult cancelErr = SettingsProviderClient.parseCancelLoginBody("{\"error\":\"not_pending\"}");
        check(!cancelErr.ok() && "not_pending".equals(cancelErr.error()), "parseCancelLoginBody error");
        check(!SettingsProviderClient.parseCancelLoginBody("{bad").ok(), "parseCancelLoginBody malformed JSON");

        // 8. parseLogoutBody
        check(SettingsProviderClient.parseLogoutBody("{\"ok\":true,\"message\":\"signed out\"}").ok(),
            "parseLogoutBody happy path");
        SettingsProviderClient.OpResult lo409 = SettingsProviderClient.parseLogoutBody(
            "{\"error\":\"busy\",\"message\":\"turn active\"}", 409, "HTTP 409");
        check(!lo409.ok() && lo409.isBusy() && lo409.statusCode() == 409 && "turn active".equals(lo409.error()),
            "parseLogoutBody 409 isBusy()");
        SettingsProviderClient.OpResult loBad = SettingsProviderClient.parseLogoutBody("{bad", 502, "bad gw");
        check(!loBad.ok() && loBad.statusCode() == 502 && "bad gw".equals(loBad.error()),
            "parseLogoutBody malformed JSON preserves fallbackErr");

        // 9. parseBillingBody
        SettingsProviderClient.BillingResult bilOk = SettingsProviderClient.parseBillingBody(
            "{\"id\":\"deepseek\",\"kind\":\"token\",\"hasKey\":true,\"balance\":12.5,\"currency\":\"USD\"}",
            TimeZone.getTimeZone("UTC"));
        check(bilOk.ok() && bilOk.summary() != null && bilOk.summary().supported()
            && "deepseek".equals(bilOk.summary().providerId()),
            "parseBillingBody happy path");
        SettingsProviderClient.BillingResult bilErr = SettingsProviderClient.parseBillingBody(
            "{\"id\":\"x\",\"error\":\"unsupported\"}");
        check(!bilErr.ok() && bilErr.summary() != null && "unsupported".equals(bilErr.error()),
            "parseBillingBody error");
        SettingsProviderClient.BillingResult bilBad = SettingsProviderClient.parseBillingBody("{bad");
        check(!bilBad.ok() && bilBad.summary() == null && !bilBad.error().isEmpty(),
            "parseBillingBody malformed JSON");

        // 10. parseModelsBody
        String modelsJson = "{"
            + "\"provider\":\"agy\",\"listProvider\":\"agy\",\"globalProvider\":\"agy\","
            + "\"current\":\"claude-opus\",\"defaultModel\":\"claude-sonnet\",\"nativeModels\":true,"
            + "\"effort\":\"high\",\"effortDefault\":\"medium\",\"effortLevels\":[\"low\",\"medium\",\"high\"],"
            + "\"contextWindow\":200000,\"maxOutputTokens\":16384,\"autoCompactWindow\":150000,"
            + "\"compactLine\":140000,\"compactDefault\":160000,\"acpMode\":true,"
            + "\"models\":["
            + "  {\"id\":\"claude-opus\",\"name\":\"Claude Opus\",\"context_window\":200000,\"max_output_tokens\":16384,"
            + "   \"input_modalities\":[\"text\",\"image\"],\"configured\":true,"
            + "   \"effort\":{\"supported_levels\":[\"low\",\"high\"],\"default_level\":\"medium\"}},"
            + "  {\"id\":\"  \"}"
            + "],"
            + "\"providers\":["
            + "  {\"id\":\"agy\",\"label\":\"Antigravity\",\"labelEn\":\"AGY\",\"login\":true,\"nativeModels\":true,"
            + "   \"usable\":true,\"hidden\":false,\"noAcpKeyChannel\":false,\"active\":true,\"keyMode\":\"login\",\"defaultModel\":\"claude-sonnet\"},"
            + "  {\"id\":\"\"}"
            + "]}";
        SettingsProviderClient.ModelsResult mrOk = SettingsProviderClient.parseModelsBody(modelsJson);
        check(mrOk.ok() && mrOk.error().isEmpty() && "agy".equals(mrOk.catalog().provider())
            && "claude-opus".equals(mrOk.catalog().effectiveCurrentId())
            && mrOk.catalog().models().size() == 1 && mrOk.catalog().models().get(0).supportsImage()
            && List.of("low", "high").equals(mrOk.catalog().models().get(0).effortLevels())
            && mrOk.catalog().providers().size() == 1 && mrOk.catalog().providers().get(0).usable()
            && mrOk.catalog().autoCompactWindow() == 150000,
            "parseModelsBody happy path");
        SettingsProviderClient.ModelsResult mrBad = SettingsProviderClient.parseModelsBody("{bad");
        check(!mrBad.ok() && mrBad.catalog().models().isEmpty() && !mrBad.error().isEmpty(),
            "parseModelsBody malformed JSON");

        // 11. parseProviderSettingsBody
        SettingsProviderClient.SettingsResult psOk = SettingsProviderClient.parseProviderSettingsBody(
            "{\"provider\":\"agy\",\"model\":\"m1\",\"effort\":\"high\",\"titleModel\":\"off\","
            + "\"autoCompactWindow\":180000,\"hiddenProviders\":[\"old1\",\"old2\"]}");
        check(psOk.ok() && psOk.statusCode() == 200 && "agy".equals(psOk.activeProvider())
            && "m1".equals(psOk.settings().model()) && psOk.settings().autoCompactWindow() == 180000
            && psOk.settings().isProviderHidden("old1") && !psOk.settings().isProviderHidden("agy"),
            "parseProviderSettingsBody happy path");
        SettingsProviderClient.SettingsResult psBad = SettingsProviderClient.parseProviderSettingsBody("{bad");
        check(!psBad.ok() && psBad.statusCode() == 0 && !psBad.error().isEmpty(),
            "parseProviderSettingsBody malformed JSON");

        // 12. parseSaveSettingsBody
        SettingsProviderClient.SettingsResult ssOk = SettingsProviderClient.parseSaveSettingsBody(
            "{\"ok\":true,\"provider\":\"deepseek\",\"settings\":{\"provider\":\"deepseek\",\"model\":\"ds-chat\","
            + "\"effort\":\"medium\",\"titleModel\":\"\",\"autoCompactWindow\":200000,\"hiddenProviders\":[\"x\"]}}");
        check(ssOk.ok() && !ssOk.isBusy() && "deepseek".equals(ssOk.activeProvider())
            && "ds-chat".equals(ssOk.settings().model()) && ssOk.settings().isProviderHidden("x"),
            "parseSaveSettingsBody happy path");
        SettingsProviderClient.SettingsResult ss409 = SettingsProviderClient.parseSaveSettingsBody(
            "{\"error\":\"busy\",\"message\":\"generating\"}", 409, "HTTP 409");
        check(!ss409.ok() && ss409.isBusy() && ss409.statusCode() == 409
            && "busy".equals(ss409.errorCode()) && "generating".equals(ss409.error()),
            "parseSaveSettingsBody 409 isBusy()");
        SettingsProviderClient.SettingsResult ssBad = SettingsProviderClient.parseSaveSettingsBody("{bad", 500, "srv err");
        check(!ssBad.ok() && ssBad.statusCode() == 500 && "srv err".equals(ssBad.error()),
            "parseSaveSettingsBody malformed JSON preserves fallbackErr");

        // 13. parseFetchModelsBody
        SettingsProviderClient.FetchModelsResult fmOk = SettingsProviderClient.parseFetchModelsBody(
            "{\"ok\":true,\"models\":[{\"id\":\"gpt-4o\",\"contextWindow\":128000},"
            + "{\"id\":\"o3_2025_04_16\",\"contextWindow\":200000},"
            + "{\"id\":\"deepseek-chat\",\"contextWindow\":-10},"
            + "{\"id\":\"   \",\"contextWindow\":4096}]}");
        check(fmOk.ok() && fmOk.error().isEmpty() && fmOk.models().size() == 3
            && "gpt-4o".equals(fmOk.models().get(0).id()) && fmOk.models().get(0).contextWindow() == 128000
            && "o3_2025_04_16".equals(fmOk.models().get(1).id()) && fmOk.models().get(1).contextWindow() == 200000
            && "deepseek-chat".equals(fmOk.models().get(2).id()) && fmOk.models().get(2).contextWindow() == 0,
            "parseFetchModelsBody happy path skips blank id and clamps negative window");

        SettingsProviderClient.FetchModelsResult fmEmpty = SettingsProviderClient.parseFetchModelsBody(
            "{\"ok\":true,\"models\":[]}");
        check(fmEmpty.ok() && fmEmpty.models().isEmpty() && fmEmpty.error().isEmpty(),
            "parseFetchModelsBody empty models list");

        SettingsProviderClient.FetchModelsResult fmFail = SettingsProviderClient.parseFetchModelsBody(
            "{\"ok\":false,\"status\":401,\"message\":\"Invalid API key\",\"error\":\"unauthorized\"}");
        check(!fmFail.ok() && fmFail.models().isEmpty()
            && "Invalid API key".equals(fmFail.message()) && "unauthorized".equals(fmFail.error()),
            "parseFetchModelsBody failure preserves message and error");

        SettingsProviderClient.FetchModelsResult fmErrOnly = SettingsProviderClient.parseFetchModelsBody(
            "{\"ok\":false,\"status\":502,\"error\":\"upstream_unreachable\"}");
        check(!fmErrOnly.ok() && "upstream_unreachable".equals(fmErrOnly.message())
            && "upstream_unreachable".equals(fmErrOnly.error()),
            "parseFetchModelsBody error-only fallback");

        SettingsProviderClient.FetchModelsResult fmBad = SettingsProviderClient.parseFetchModelsBody("{bad");
        check(!fmBad.ok() && fmBad.models().isEmpty() && !fmBad.error().isEmpty(),
            "parseFetchModelsBody malformed JSON");

        // 14. ProviderFetchModelsHelper.mergePickedModels
        String[] mBlank = ProviderFetchModelsHelper.mergePickedModels("", "", List.of(
            new SettingsProviderModels.ExtraModel("gpt-4o", 128000),
            new SettingsProviderModels.ExtraModel("gemini-2.5-pro", 1_048_576),
            new SettingsProviderModels.ExtraModel("qwen_2.5_72b", 131_072),
            new SettingsProviderModels.ExtraModel("deepseek-chat", 0)
        ));
        check("gpt-4o".equals(mBlank[0])
            && "gemini-2.5-pro 1m\nqwen_2.5_72b 128k\ndeepseek-chat".equals(mBlank[1]),
            "mergePickedModels fills blank default with first model and formats remaining extras");

        String[] mDedup = ProviderFetchModelsHelper.mergePickedModels("gpt-4o", "o3-mini 200k\n", List.of(
            new SettingsProviderModels.ExtraModel("gpt-4o", 128000),
            new SettingsProviderModels.ExtraModel("o3-mini", 200000),
            new SettingsProviderModels.ExtraModel("o3_2025_04_16", 200000),
            new SettingsProviderModels.ExtraModel("tiny-win", 512)
        ));
        check("gpt-4o".equals(mDedup[0])
            && "o3-mini 200k\no3_2025_04_16 200000\ntiny-win".equals(mDedup[1]),
            "mergePickedModels deduplicates default/existing extras and omits out-of-range window");

        String[] mWithWin = ProviderFetchModelsHelper.mergePickedModels("", "", "", List.of(
            new SettingsProviderModels.ExtraModel("gpt-5.4", 262_144),
            new SettingsProviderModels.ExtraModel("o3-mini", 200_000)
        ));
        check("gpt-5.4".equals(mWithWin[0]) && "o3-mini 200000".equals(mWithWin[1]) && "256k".equals(mWithWin[2]),
            "4-arg mergePickedModels preserves index-0 default model contextWindow when ctxWin is empty");
        String[] mKeepWin = ProviderFetchModelsHelper.mergePickedModels("", "1m", "", List.of(
            new SettingsProviderModels.ExtraModel("gpt-5.4", 262_144)
        ));
        check("gpt-5.4".equals(mKeepWin[0]) && "1m".equals(mKeepWin[2]),
            "4-arg mergePickedModels does not overwrite existing explicit ctxWin");

        String[] mBackfillExistingDef = ProviderFetchModelsHelper.mergePickedModels("cn:deepseek-v3.2", "", "", List.of(
            new SettingsProviderModels.ExtraModel("cn:deepseek-v3.2", 131_072)
        ));
        check("cn:deepseek-v3.2".equals(mBackfillExistingDef[0])
            && "".equals(mBackfillExistingDef[1])
            && "128k".equals(mBackfillExistingDef[2]),
            "4-arg mergePickedModels backfills empty ctxWin when picking already-filled defaultModel");

        String[] mBackfillAndAdd = ProviderFetchModelsHelper.mergePickedModels("cn:deepseek-v3.2", "", "", List.of(
            new SettingsProviderModels.ExtraModel("cn:deepseek-v3.2", 131_072),
            new SettingsProviderModels.ExtraModel("gpt-5.4", 262_144)
        ));
        check("cn:deepseek-v3.2".equals(mBackfillAndAdd[0])
            && "gpt-5.4 256k".equals(mBackfillAndAdd[1])
            && "128k".equals(mBackfillAndAdd[2]),
            "4-arg mergePickedModels backfills existing default ctxWin while appending other picked models");

        String[] mNoOverwriteExistingDefWin = ProviderFetchModelsHelper.mergePickedModels("cn:deepseek-v3.2", "256k", "", List.of(
            new SettingsProviderModels.ExtraModel("cn:deepseek-v3.2", 131_072)
        ));
        check("256k".equals(mNoOverwriteExistingDefWin[2]),
            "4-arg mergePickedModels preserves explicit ctxWin when picking existing defaultModel");

        String[] mNoBadWinOrOtherModel = ProviderFetchModelsHelper.mergePickedModels("cn:deepseek-v3.2", "", "", List.of(
            new SettingsProviderModels.ExtraModel("cn:deepseek-v3.2", 512),
            new SettingsProviderModels.ExtraModel("gpt-5.4", 262_144)
        ));
        check("".equals(mNoBadWinOrOtherModel[2]) && "gpt-5.4 256k".equals(mNoBadWinOrOtherModel[1]),
            "4-arg mergePickedModels ignores out-of-range default window and does not backfill from non-default models");

        SettingsProviderModels.ExtraModel dsValid = new SettingsProviderModels.ExtraModel("cn:deepseek-v3.2", 131_072);
        SettingsProviderModels.ExtraModel dsInvalid = new SettingsProviderModels.ExtraModel("cn:deepseek-v3.2", 512);
        check(ProviderFetchModelsHelper.canBackfillDefaultWindow(dsValid, "cn:deepseek-v3.2", "", true)
            && ProviderFetchModelsHelper.canBackfillDefaultWindow(dsValid, "  cn:deepseek-v3.2  ", "   ", true)
            && !ProviderFetchModelsHelper.canBackfillDefaultWindow(dsValid, "cn:deepseek-v3.2", "128k", true)
            && !ProviderFetchModelsHelper.canBackfillDefaultWindow(dsValid, "cn:deepseek-v3.2", "", false)
            && !ProviderFetchModelsHelper.canBackfillDefaultWindow(dsInvalid, "cn:deepseek-v3.2", "", true)
            && !ProviderFetchModelsHelper.canBackfillDefaultWindow(dsValid, "other-model", "", true),
            "canBackfillDefaultWindow enables picker selection only for filled default with blank ctxWin and valid window");

        String[] mWsBackfill = ProviderFetchModelsHelper.mergePickedModels("  cn:deepseek-v3.2  ", "   ", "", List.of(dsValid));
        check("cn:deepseek-v3.2".equals(mWsBackfill[0]) && "".equals(mWsBackfill[1]) && "128k".equals(mWsBackfill[2]),
            "4-arg mergePickedModels trims padded defaultModel and whitespace ctxWin before backfilling");
    }

    // ── 2. SettingsCoreClient ─────────────────────────────────────────────

    private static void testCoreClientAllowlistTimeoutsAndConstants() {
        // Font upload limit aligned with gateway/gw/fonts.mjs (40 MB)
        check(SettingsCoreClient.MAX_FONT_UPLOAD_BYTES == (40L << 20),
            "MAX_FONT_UPLOAD_BYTES == 40 MB");

        // isAllowedPrivEndpoint: all 9 allowed endpoints
        List<String> allowed = List.of(
            "/api/priv/open", "/api/priv/request", "/api/priv/keepalive", "/api/priv/noask",
            "/api/app/shz_install", "/api/app/shz_repair", "/api/app/shz_activate",
            "/api/app/shz_pair", "/api/app/shz_autostart"
        );
        for (String ep : allowed) {
            check(SettingsCoreClient.isAllowedPrivEndpoint(ep), "allowed priv endpoint: " + ep);
        }
        for (String bad : Arrays.asList(null, "", "/api/priv/status", "/api/priv/audit",
            "/api/app/factory_reset", "/api/priv/open?x=1", "/api/priv/../settings")) {
            check(!SettingsCoreClient.isAllowedPrivEndpoint(bad), "rejected priv endpoint: " + bad);
        }

        // timeoutForPrivEndpoint
        check(SettingsCoreClient.timeoutForPrivEndpoint("/api/priv/noask") == 95_000, "timeout noask = 95s");
        check(SettingsCoreClient.timeoutForPrivEndpoint("/api/priv/keepalive") == 65_000, "timeout keepalive = 65s");
        check(SettingsCoreClient.timeoutForPrivEndpoint("/api/app/shz_activate") == 70_000, "timeout shz_activate = 70s");
        check(SettingsCoreClient.timeoutForPrivEndpoint("/api/app/shz_autostart") == 70_000, "timeout shz_autostart = 70s");
        check(SettingsCoreClient.timeoutForPrivEndpoint("/api/priv/open") == 25_000, "timeout default priv = 25s");
        check(SettingsCoreClient.timeoutForPrivEndpoint(null) == 25_000, "timeout null fallback = 25s");
    }

    private static void testCoreClientSettingsUiSafeFontsAndUploadIsolation() throws Exception {
        // parseSettingsBody (CoreSettings)
        SettingsCoreClient.SettingsResult srOk = SettingsCoreClient.parseSettingsBody(
            "{\"ok\":true,\"settings\":{\"provider\":\"agy\",\"model\":\"m1\",\"permissionMode\":\"plan\","
            + "\"autoCompactWindow\":200000,\"maxParallel\":4,\"ghProxy\":true}}");
        check(srOk.ok() && srOk.settings() != null && "agy".equals(srOk.settings().provider())
            && "plan".equals(srOk.settings().permissionMode()) && srOk.settings().ghProxy(),
            "parseSettingsBody happy path");
        SettingsCoreClient.SettingsResult srErr = SettingsCoreClient.parseSettingsBody(
            "{\"ok\":false,\"message\":\"write failed\"}");
        check(!srErr.ok() && srErr.settings() == null && "write failed".equals(srErr.error()),
            "parseSettingsBody ok=false");
        SettingsCoreClient.SettingsResult srErrField = SettingsCoreClient.parseSettingsBody(
            "{\"error\":\"unknown provider\"}");
        check(!srErrField.ok() && "unknown provider".equals(srErrField.error()),
            "parseSettingsBody top-level error field");
        check(!SettingsCoreClient.parseSettingsBody("[]").ok(), "parseSettingsBody rejects non-object JSON");
        check(!SettingsCoreClient.parseSettingsBody("{bad").ok(), "parseSettingsBody malformed JSON");

        // parseUiPrefsBody
        SettingsCoreClient.UiPrefsResult uiOk = SettingsCoreClient.parseUiPrefsBody("{\"theme\":\"dark\",\"fontSize\":15}");
        check(uiOk.ok() && "dark".equals(uiOk.prefs().get("theme")), "parseUiPrefsBody happy path");
        check(!SettingsCoreClient.parseUiPrefsBody("{\"error\":\"denied\"}").ok(), "parseUiPrefsBody error");
        check(!SettingsCoreClient.parseUiPrefsBody("[]").ok(), "parseUiPrefsBody rejects array");
        check(!SettingsCoreClient.parseUiPrefsBody("{bad").ok(), "parseUiPrefsBody malformed JSON");

        // parseSafeModeBody
        SettingsCoreClient.SafeModeResult smOk = SettingsCoreClient.parseSafeModeBody("{\"ok\":true,\"safeMode\":true}");
        check(smOk.ok() && smOk.safeMode() && smOk.error().isEmpty(), "parseSafeModeBody ok=true");
        SettingsCoreClient.SafeModeResult smFail = SettingsCoreClient.parseSafeModeBody("{\"ok\":false,\"error\":\"locked\"}");
        check(!smFail.ok() && "locked".equals(smFail.error()), "parseSafeModeBody ok=false");
        check(!SettingsCoreClient.parseSafeModeBody("{bad").ok(), "parseSafeModeBody malformed JSON");

        // parseFontsBody
        SettingsCoreClient.FontsResult frOk = SettingsCoreClient.parseFontsBody(
            "{\"items\":[{\"id\":\"0123456789ab\",\"name\":\"Mono\",\"file\":\"m.ttf\",\"fmt\":\"ttf\",\"size\":1024}],\"max\":41943040,\"count\":10}");
        check(frOk.ok() && frOk.data().items().size() == 1 && frOk.data().maxBytes() == (40L << 20),
            "parseFontsBody happy path");
        check(!SettingsCoreClient.parseFontsBody("{\"ok\":false,\"error\":\"io\"}").ok(), "parseFontsBody ok=false");
        check(!SettingsCoreClient.parseFontsBody("{bad").ok(), "parseFontsBody malformed JSON");

        // parseFontUploadBody
        SettingsCoreClient.FontUploadResult fuOk = SettingsCoreClient.parseFontUploadBody(
            "{\"ok\":true,\"dup\":true,\"font\":{\"id\":\"abcdef012345\",\"name\":\"WenKai\",\"file\":\"wk.ttf\",\"fmt\":\"ttf\",\"size\":4096,\"at\":1700000000000}}");
        check(fuOk.ok() && fuOk.duplicate() && fuOk.font() != null && "abcdef012345".equals(fuOk.font().id())
            && !fuOk.cachedLocally() && fuOk.uploadedBytes().length == 0 && fuOk.error().isEmpty(),
            "parseFontUploadBody happy path with dup=true");
        SettingsCoreClient.FontUploadResult fuBadFont = SettingsCoreClient.parseFontUploadBody(
            "{\"ok\":true,\"font\":{\"id\":\"INVALID\"}}");
        check(!fuBadFont.ok() && fuBadFont.font() == null && !fuBadFont.error().isEmpty(),
            "parseFontUploadBody rejects invalid font id");
        SettingsCoreClient.FontUploadResult fuFail = SettingsCoreClient.parseFontUploadBody(
            "{\"ok\":false,\"error\":\"too large\",\"message\":\"字体文件不能超过 40 MB\"}");
        check(!fuFail.ok() && "字体文件不能超过 40 MB".equals(fuFail.error()),
            "parseFontUploadBody prefers message over error");
        check(!SettingsCoreClient.parseFontUploadBody("{bad").ok(), "parseFontUploadBody malformed JSON");

        // P1-3: finalizeUploadedFont isolates post-commit cache failure & OutOfMemoryError
        File tmpPart = File.createTempFile("hachineo-font-test-", ".part");
        try {
            byte[] payload = "OTTO_TEST_FONT_BYTES".getBytes(StandardCharsets.UTF_8);
            Files.write(tmpPart.toPath(), payload);

            // (a) cacheSink succeeds
            SettingsCoreClient.FontUploadResult cachedOk = SettingsCoreClient.finalizeUploadedFont(
                null, tmpPart, fuOk, new SettingsCoreClient.FontCacheSink() {
                    @Override public boolean onFontUploaded(Context ctx, String id, byte[] rawBytes) {
                        return "abcdef012345".equals(id) && Arrays.equals(payload, rawBytes);
                    }
                    @Override public void onFontDeleted(Context ctx, String id) {}
                });
            check(cachedOk.ok() && cachedOk.cachedLocally() && cachedOk.duplicate()
                && cachedOk.uploadedBytes().length == 0 && cachedOk.error().isEmpty(),
                "P1-3: finalizeUploadedFont caches via sink");

            // (b) null sink returns raw bytes
            SettingsCoreClient.FontUploadResult noSink = SettingsCoreClient.finalizeUploadedFont(null, tmpPart, fuOk, null);
            check(noSink.ok() && !noSink.cachedLocally() && Arrays.equals(payload, noSink.uploadedBytes()),
                "P1-3: finalizeUploadedFont returns rawBytes when sink is null");

            // (c) sink throws RuntimeException -> gateway upload stays ok=true!
            SettingsCoreClient.FontUploadResult sinkThrows = SettingsCoreClient.finalizeUploadedFont(
                null, tmpPart, fuOk, new SettingsCoreClient.FontCacheSink() {
                    @Override public boolean onFontUploaded(Context ctx, String id, byte[] rawBytes) {
                        throw new IllegalStateException("disk full");
                    }
                    @Override public void onFontDeleted(Context ctx, String id) {}
                });
            check(sinkThrows.ok() && !sinkThrows.cachedLocally() && sinkThrows.font() != null
                && sinkThrows.duplicate() && sinkThrows.uploadedBytes().length == 0 && sinkThrows.error().isEmpty(),
                "P1-3: sink RuntimeException never flips succeeded upload to ok=false");

            // (d) sink throws OutOfMemoryError -> caught & upload stays ok=true!
            SettingsCoreClient.FontUploadResult sinkOom = SettingsCoreClient.finalizeUploadedFont(
                null, tmpPart, fuOk, new SettingsCoreClient.FontCacheSink() {
                    @Override public boolean onFontUploaded(Context ctx, String id, byte[] rawBytes) {
                        throw new OutOfMemoryError("simulated 40MB heap OOM");
                    }
                    @Override public void onFontDeleted(Context ctx, String id) {}
                });
            check(sinkOom.ok() && !sinkOom.cachedLocally() && sinkOom.font() != null
                && sinkOom.uploadedBytes().length == 0 && sinkOom.error().isEmpty(),
                "P1-3: OutOfMemoryError caught and upload stays ok=true");

            // (e) missing spool file IOException -> upload stays ok=true!
            File missing = new File(tmpPart.getParentFile(), tmpPart.getName() + ".missing");
            SettingsCoreClient.FontUploadResult missingFile = SettingsCoreClient.finalizeUploadedFont(null, missing, fuOk, null);
            check(missingFile.ok() && !missingFile.cachedLocally() && missingFile.uploadedBytes().length == 0,
                "P1-3: spool read IOException never flips succeeded upload to ok=false");
        } finally {
            if (tmpPart.exists() && !tmpPart.delete()) { /* cleanup best-effort */ }
        }
    }

    private static void testCoreClientExecMemPrivNotifyDeviceToolsAndOp() {
        // parseExecModeBody
        SettingsCoreClient.ExecModeResult emOk = SettingsCoreClient.parseExecModeBody(
            "{\"pref\":\"loader\",\"active\":\"loader\",\"must\":true,\"targetSdk\":36,\"pid\":999}");
        check(emOk.ok() && emOk.status() != null && "loader".equals(emOk.status().pref())
            && emOk.status().directDisabled() && emOk.status().pid() == 999L,
            "parseExecModeBody happy path");
        SettingsCoreClient.ExecModeResult emErr = SettingsCoreClient.parseExecModeBody(
            "{\"error\":\"bad mode\"}");
        check(!emErr.ok() && emErr.status() == null && "bad mode".equals(emErr.error()),
            "parseExecModeBody error field");
        SettingsCoreClient.ExecModeResult emFalse = SettingsCoreClient.parseExecModeBody(
            "{\"ok\":false,\"message\":\"disk err\"}");
        check(!emFalse.ok() && "disk err".equals(emFalse.error()), "parseExecModeBody ok=false");
        check(!SettingsCoreClient.parseExecModeBody("[]").ok(), "parseExecModeBody rejects non-object");
        check(!SettingsCoreClient.parseExecModeBody("{bad").ok(), "parseExecModeBody malformed JSON");

        // parseMemStatusBody & parseMemClearBody
        SettingsCoreClient.MemStatusResult msOk = SettingsCoreClient.parseMemStatusBody(
            "{\"ok\":true,\"enabled\":true,\"mem\":{\"total\":8589934592,\"available\":2147483648},\"apps\":[]}");
        check(msOk.ok() && msOk.status() != null && msOk.status().enabled()
            && msOk.status().totalBytes() == 8589934592L,
            "parseMemStatusBody happy path");
        SettingsCoreClient.MemStatusResult msFail = SettingsCoreClient.parseMemStatusBody(
            "{\"ok\":false,\"error\":\"shizuku needed\"}");
        check(!msFail.ok() && msFail.status() != null && "shizuku needed".equals(msFail.error()),
            "parseMemStatusBody ok=false");
        check(!SettingsCoreClient.parseMemStatusBody("{bad").ok(), "parseMemStatusBody malformed JSON");

        SettingsCoreClient.MemClearOutcome mcOk = SettingsCoreClient.parseMemClearBody(
            "{\"ok\":true,\"stopped\":[\"com.a.b\"],\"availableBefore\":100,\"availableAfter\":300}");
        check(mcOk.ok() && mcOk.result() != null && mcOk.result().stopped().size() == 1,
            "parseMemClearBody happy path");
        check(!SettingsCoreClient.parseMemClearBody("{\"ok\":false,\"message\":\"busy\"}").ok(),
            "parseMemClearBody ok=false");

        // parsePrivStatusBody (including P1-4 explicit ok:false with non-empty state!)
        SettingsCoreClient.PrivStatusResult privOk = SettingsCoreClient.parsePrivStatusBody(
            "{\"state\":\"ok\",\"installed\":true,\"running\":true,\"granted\":true,\"uid\":2000}");
        check(privOk.ok() && privOk.status() != null && privOk.status().isOk() && privOk.error().isEmpty(),
            "parsePrivStatusBody normal state=ok without ok key");

        SettingsCoreClient.PrivStatusResult privExplicitFalseWithState = SettingsCoreClient.parsePrivStatusBody(
            "{\"ok\":false,\"state\":\"ok\",\"installed\":true,\"message\":\"freeze_ack rejected\"}");
        check(!privExplicitFalseWithState.ok() && privExplicitFalseWithState.status() != null
            && "ok".equals(privExplicitFalseWithState.status().state())
            && "freeze_ack rejected".equals(privExplicitFalseWithState.error()),
            "P1-4: parsePrivStatusBody explicit ok:false with non-empty state returns ok=false + message");

        SettingsCoreClient.PrivStatusResult privExplicitFalseEmptyMsg = SettingsCoreClient.parsePrivStatusBody(
            "{\"ok\":false,\"state\":\"not_running\",\"message\":\"\",\"error\":\"daemon offline\"}");
        check(!privExplicitFalseEmptyMsg.ok() && "daemon offline".equals(privExplicitFalseEmptyMsg.error()),
            "P1-4: parsePrivStatusBody explicit ok:false falls back from empty message to error");

        SettingsCoreClient.PrivStatusResult privExplicitFalseBare = SettingsCoreClient.parsePrivStatusBody(
            "{\"ok\":false}");
        check(!privExplicitFalseBare.ok() && !privExplicitFalseBare.error().isEmpty(),
            "P1-4: parsePrivStatusBody bare ok:false returns ok=false with non-empty fallback");

        SettingsCoreClient.PrivStatusResult privUnreachable = SettingsCoreClient.parsePrivStatusBody(
            "{\"state\":\"unreachable\",\"error\":\"socket closed\"}");
        check(!privUnreachable.ok() && "socket closed".equals(privUnreachable.error()),
            "parsePrivStatusBody unreachable with error");

        // No-Guard Bypass parser & 7-tap unlock window
        check("I_ACCEPT_NO_GUARD_RISK".equals(SettingsCoreClient.NO_GUARD_CONFIRM), "NO_GUARD_CONFIRM constant");
        SettingsCoreClient.NoGuardResult ngOn = SettingsCoreClient.parseNoGuardBody(
            "{\"ok\":true,\"noGuard\":true,\"safeMode\":false}");
        check(ngOn.ok() && ngOn.noGuard() && !ngOn.safeMode() && ngOn.error().isEmpty(),
            "parseNoGuardBody ok=true noGuard=true");
        SettingsCoreClient.NoGuardResult ngSafeErr = SettingsCoreClient.parseNoGuardBody(
            "{\"ok\":false,\"noGuard\":false,\"safeMode\":true,\"error\":\"safe mode active\"}");
        check(!ngSafeErr.ok() && !ngSafeErr.noGuard() && ngSafeErr.safeMode()
            && "safe mode active".equals(ngSafeErr.error()),
            "parseNoGuardBody ok=false preserves safeMode and error");
        check(!SettingsCoreClient.parseNoGuardBody("{bad").ok(), "parseNoGuardBody malformed JSON");

        NoGuardUnlockHelper.TapWindow tw = new NoGuardUnlockHelper.TapWindow();
        long t = 10_000L;
        for (int i = 1; i <= 6; i++) {
            check(tw.tap(t + i * 200L) == 7 - i, "TapWindow tap #" + i + " returns remaining " + (7 - i));
        }
        check(tw.tap(t + 1_400L) == 0, "TapWindow 7th tap unlocks (0 remaining)");
        // Exceeding 2500ms window resets count to 1 (6 remaining)
        check(tw.tap(t + 5_000L) == 6, "TapWindow resets after >2500ms gap");
        // Backwards clock resets safely
        check(tw.tap(t + 1_000L) == 6, "TapWindow resets on backwards timestamp");
        tw.reset();
        check(tw.tap(t + 100L) == 6, "TapWindow reset clears state");

        SettingsCoreClient.PrivStatusResult privUnsupported = SettingsCoreClient.parsePrivStatusBody(
            "{\"state\":\"unsupported\"}");
        check(privUnsupported.ok() && privUnsupported.status() != null && privUnsupported.status().isUnsupported(),
            "parsePrivStatusBody unsupported remains ok=true with status.isUnsupported()");
        check(!SettingsCoreClient.parsePrivStatusBody("{bad").ok(), "parsePrivStatusBody malformed JSON");

        // parsePrivAuditBody
        check(SettingsCoreClient.parsePrivAuditBody("{\"ok\":true,\"supported\":true,\"items\":[]}").ok(),
            "parsePrivAuditBody happy path");
        SettingsCoreClient.PrivAuditResult paErr = SettingsCoreClient.parsePrivAuditBody(
            "{\"ok\":false,\"message\":\"audit unavailable\"}");
        check(!paErr.ok() && "audit unavailable".equals(paErr.error()),
            "parsePrivAuditBody preserves server message");
        SettingsCoreClient.PrivAuditResult paBare = SettingsCoreClient.parsePrivAuditBody("{\"ok\":false}");
        check(!paBare.ok() && "audit failed".equals(paBare.error()),
            "parsePrivAuditBody falls back to audit failed");

        // parsePrivActionBody
        SettingsCoreClient.PrivActionResult actWithState = SettingsCoreClient.parsePrivActionBody(
            "{\"ok\":true,\"message\":\"activated\",\"phantom\":\"warn\",\"state\":\"ok\",\"installed\":true,\"running\":true}");
        check(actWithState.ok() && "activated".equals(actWithState.message())
            && "warn".equals(actWithState.phantom()) && actWithState.hasStatus()
            && actWithState.status() != null && actWithState.status().isOk(),
            "parsePrivActionBody with embedded state");
        SettingsCoreClient.PrivActionResult actNoState = SettingsCoreClient.parsePrivActionBody(
            "{\"ok\":false,\"message\":\"\",\"error\":\"pair refused\"}");
        check(!actNoState.ok() && !actNoState.hasStatus() && actNoState.status() == null
            && "pair refused".equals(actNoState.message()),
            "parsePrivActionBody without state falls back from empty message to error");
        check(!SettingsCoreClient.parsePrivActionBody("{bad").ok(), "parsePrivActionBody malformed JSON");

        // parseNotifyBody
        SettingsCoreClient.NotifyResult nrOk = SettingsCoreClient.parseNotifyBody(
            "{\"ok\":true,\"done\":true,\"ask\":false,\"system\":true,\"chDone\":true,\"chAsk\":true}");
        check(nrOk.ok() && nrOk.status() != null && nrOk.status().done(), "parseNotifyBody happy path");
        SettingsCoreClient.NotifyResult nrFail = SettingsCoreClient.parseNotifyBody(
            "{\"ok\":false,\"error\":\"no perms\"}");
        check(!nrFail.ok() && "no perms".equals(nrFail.error()), "parseNotifyBody failure");

        // parseDeviceToolsBody (requireToolsArray=false vs true)
        String devWithTools = "{\"ok\":true,\"on\":true,\"tools\":[{\"name\":\"screenshot\",\"enabled\":true}],"
            + "\"a11y\":{\"mode\":\"auto\",\"idle\":15,\"connected\":true}}";
        SettingsCoreClient.DeviceToolsResult dtOk = SettingsCoreClient.parseDeviceToolsBody(devWithTools, true);
        check(dtOk.ok() && dtOk.status() != null && dtOk.status().hasTools()
            && dtOk.status().tools().size() == 1 && dtOk.error().isEmpty(),
            "parseDeviceToolsBody(..., true) succeeds when tools array present");

        String devNoTools = "{\"ok\":true,\"on\":true}";
        SettingsCoreClient.DeviceToolsResult dtRelaxed = SettingsCoreClient.parseDeviceToolsBody(devNoTools, false);
        check(dtRelaxed.ok() && dtRelaxed.status() != null && !dtRelaxed.status().hasTools(),
            "parseDeviceToolsBody(..., false) allows missing tools array");
        SettingsCoreClient.DeviceToolsResult dtStrict = SettingsCoreClient.parseDeviceToolsBody(devNoTools, true);
        check(!dtStrict.ok() && dtStrict.status() != null && !dtStrict.error().isEmpty(),
            "parseDeviceToolsBody(..., true) rejects missing tools array with localized save-failed error");

        SettingsCoreClient.DeviceToolsResult dtServerErr = SettingsCoreClient.parseDeviceToolsBody(
            "{\"ok\":false,\"message\":\"a11y blocked\"}", true);
        check(!dtServerErr.ok() && "a11y blocked".equals(dtServerErr.error()),
            "parseDeviceToolsBody(..., true) preserves server error message");
        check(!SettingsCoreClient.parseDeviceToolsBody("{bad", true).ok(),
            "parseDeviceToolsBody malformed JSON");

        // parseOpBody
        check(SettingsCoreClient.parseOpBody("").ok(), "SettingsCoreClient.parseOpBody empty -> ok");
        check(SettingsCoreClient.parseOpBody("{\"ok\":true,\"message\":\"done\"}").ok(), "parseOpBody ok=true");
        SettingsCoreClient.OpResult opImplicitErr = SettingsCoreClient.parseOpBody("{\"error\":\"not found\"}");
        check(!opImplicitErr.ok() && "not found".equals(opImplicitErr.message()),
            "parseOpBody treats error without ok key as failure");
        check(!SettingsCoreClient.parseOpBody("{bad").ok(), "parseOpBody malformed JSON");
    }

    // ── 3. SettingsOpsClient ──────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private static void testOpsClientPayloadAndPathBuilders() {
        // cliVersionsPath
        check("/api/claude/versions?lang=zh".equals(SettingsOpsClient.cliVersionsPath(null, false)),
            "cliVersionsPath null defaults to zh");
        check("/api/claude/versions?lang=zh&refresh=1".equals(SettingsOpsClient.cliVersionsPath("  ", true)),
            "cliVersionsPath blank + refresh");
        check("/api/claude/versions?lang=zh-Hant&refresh=1".equals(SettingsOpsClient.cliVersionsPath(" zh-Hant ", true)),
            "cliVersionsPath trims lang and adds refresh");
        check("/api/claude/versions?lang=en%20US".equals(SettingsOpsClient.cliVersionsPath("en US", false)),
            "cliVersionsPath URL-encodes spaces as %20");

        // buildCleanStoragePayload
        check(SettingsOpsClient.buildCleanStoragePayload("invalid", null) == null
            && SettingsOpsClient.buildCleanStoragePayload(null, null) == null,
            "buildCleanStoragePayload rejects unknown/null cat");
        Map<String, Object> cleanCache = SettingsOpsClient.buildCleanStoragePayload("cache", List.of("ignored"));
        check(cleanCache != null && "cache".equals(cleanCache.get("cat")) && !cleanCache.containsKey("picks"),
            "buildCleanStoragePayload cache omits picks");
        Map<String, Object> cleanJunk = SettingsOpsClient.buildCleanStoragePayload("junk", null);
        check(cleanJunk != null && "junk".equals(cleanJunk.get("cat")) && !cleanJunk.containsKey("picks"),
            "buildCleanStoragePayload junk");
        List<String> rawPicks = new ArrayList<>();
        rawPicks.add(null);
        rawPicks.add("");
        rawPicks.add("x".repeat(4096)); // rejected (>=4096)
        for (int i = 0; i < 210; i++) rawPicks.add("f" + i + ".tmp");
        Map<String, Object> cleanTmp = SettingsOpsClient.buildCleanStoragePayload("tmp", rawPicks);
        List<String> builtPicks = (List<String>) cleanTmp.get("picks");
        check("tmp".equals(cleanTmp.get("cat")) && builtPicks.size() == 200
            && "f0.tmp".equals(builtPicks.get(0)) && "f199.tmp".equals(builtPicks.get(199)),
            "buildCleanStoragePayload tmp filters invalid picks and caps at 200");

        // buildAutoCleanPayload (P1-2!)
        for (String sched : List.of("day", "week", "month", " WEEK ")) {
            Map<String, Object> ac = SettingsOpsClient.buildAutoCleanPayload(sched);
            check(ac != null && ac.get("autoClean") instanceof Map<?, ?>, "buildAutoCleanPayload(" + sched + ") non-null");
            Map<String, Object> inner = (Map<String, Object>) ac.get("autoClean");
            check(Boolean.TRUE.equals(inner.get("enabled"))
                && sched.trim().toLowerCase().equals(inner.get("every")),
                "P1-2: buildAutoCleanPayload(" + sched + ") emits BOTH enabled=true AND every=" + sched.trim().toLowerCase());
        }
        Map<String, Object> acOff = SettingsOpsClient.buildAutoCleanPayload("off");
        Map<String, Object> acOffInner = (Map<String, Object>) acOff.get("autoClean");
        check(Boolean.FALSE.equals(acOffInner.get("enabled")) && !acOffInner.containsKey("every"),
            "P1-2: buildAutoCleanPayload(off) emits enabled=false only");
        Map<String, Object> acFalseInner = (Map<String, Object>) SettingsOpsClient.buildAutoCleanPayload("FALSE").get("autoClean");
        check(Boolean.FALSE.equals(acFalseInner.get("enabled")), "buildAutoCleanPayload(FALSE) emits enabled=false");
        Map<String, Object> acOnInner = (Map<String, Object>) SettingsOpsClient.buildAutoCleanPayload("on").get("autoClean");
        check(Boolean.TRUE.equals(acOnInner.get("enabled")) && !acOnInner.containsKey("every"),
            "buildAutoCleanPayload(on) emits enabled=true only");
        check(SettingsOpsClient.buildAutoCleanPayload("yearly") == null
            && SettingsOpsClient.buildAutoCleanPayload((String) null) == null,
            "buildAutoCleanPayload rejects invalid/null single value");

        // 2-arg buildAutoCleanPayload(Boolean, String) remains intact
        Map<String, Object> ac2OnlyEvery = (Map<String, Object>) SettingsOpsClient.buildAutoCleanPayload(null, "month").get("autoClean");
        check(!ac2OnlyEvery.containsKey("enabled") && "month".equals(ac2OnlyEvery.get("every")),
            "2-arg buildAutoCleanPayload(null, month) preserves every-only semantics");
        Map<String, Object> ac2Both = (Map<String, Object>) SettingsOpsClient.buildAutoCleanPayload(Boolean.TRUE, "day").get("autoClean");
        check(Boolean.TRUE.equals(ac2Both.get("enabled")) && "day".equals(ac2Both.get("every")),
            "2-arg buildAutoCleanPayload(true, day)");
        check(SettingsOpsClient.buildAutoCleanPayload(null, null) == null
            && SettingsOpsClient.buildAutoCleanPayload(Boolean.TRUE, "bad") == null,
            "2-arg buildAutoCleanPayload rejects empty/bad every");

        // buildUpdatePrefPayload
        Map<String, Object> rawPatch = new LinkedHashMap<>();
        rawPatch.put("auto", Boolean.TRUE);
        rawPatch.put("ghProxy", Boolean.FALSE);
        rawPatch.put("channel", "pinned");
        rawPatch.put("version", "2.1.0");
        rawPatch.put("flavor", "36");
        rawPatch.put("unknown", "drop-me");
        Map<String, Object> updPayload = SettingsOpsClient.buildUpdatePrefPayload(rawPatch);
        check(updPayload.size() == 5 && Boolean.TRUE.equals(updPayload.get("auto"))
            && Boolean.FALSE.equals(updPayload.get("ghProxy")) && "pinned".equals(updPayload.get("channel"))
            && "2.1.0".equals(updPayload.get("version")) && "36".equals(updPayload.get("flavor"))
            && !updPayload.containsKey("unknown"),
            "buildUpdatePrefPayload keeps only whitelisted typed keys");
        Map<String, Object> badTypes = Map.of("auto", "yes", "channel", 123, "flavor", "a".repeat(4097));
        check(SettingsOpsClient.buildUpdatePrefPayload(badTypes).isEmpty()
            && SettingsOpsClient.buildUpdatePrefPayload(null).isEmpty(),
            "buildUpdatePrefPayload filters wrong types, overlong strings, null");

        // buildApplyUpdatePayload
        check(SettingsOpsClient.buildApplyUpdatePayload(null, "1.0") == null
            && SettingsOpsClient.buildApplyUpdatePayload("   ", "") == null,
            "buildApplyUpdatePayload rejects null/blank item");
        Map<String, Object> applyNoVer = SettingsOpsClient.buildApplyUpdatePayload(" app ", "  ");
        check("app".equals(applyNoVer.get("item")) && !applyNoVer.containsKey("version"),
            "buildApplyUpdatePayload trims item and omits blank version");
        Map<String, Object> applyWithVer = SettingsOpsClient.buildApplyUpdatePayload("agy", " 2.1.0 ");
        check("agy".equals(applyWithVer.get("item")) && "2.1.0".equals(applyWithVer.get("version")),
            "buildApplyUpdatePayload includes trimmed version");

        // buildReconcileFixPayload
        Map<String, Object> fixAll = SettingsOpsClient.buildReconcileFixPayload(true, List.of("ignored"));
        check("all".equals(fixAll.get("keys")), "buildReconcileFixPayload(true) emits keys=all");
        check(SettingsOpsClient.buildReconcileFixPayload(false, null) == null
            && SettingsOpsClient.buildReconcileFixPayload(false, List.of()) == null
            && SettingsOpsClient.buildReconcileFixPayload(false, Arrays.asList("", null, "k".repeat(201))) == null,
            "buildReconcileFixPayload rejects empty/all-invalid keys");
        List<String> manyKeys = new ArrayList<>();
        for (int i = 0; i < 205; i++) manyKeys.add("k" + i);
        Map<String, Object> fixMany = SettingsOpsClient.buildReconcileFixPayload(false, manyKeys);
        List<String> validKeys = (List<String>) fixMany.get("keys");
        check(validKeys.size() == 200 && "k0".equals(validKeys.get(0)) && "k199".equals(validKeys.get(199)),
            "buildReconcileFixPayload caps keys at 200");
    }

    private static void testOpsClientUpdateStorageReconcileDoctorAndAllParsers() {
        // parseUpdateStatusBody (including P1-1 refused message over stale error!)
        SettingsOpsClient.UpdateStatusResult updRefused = SettingsOpsClient.parseUpdateStatusBody(
            "{\"ok\":false,\"refused\":true,\"message\":\"只能装 targetSdk 36\",\"error\":\"old DNS timeout\",\"items\":[]}");
        check(!updRefused.ok() && updRefused.refused() && updRefused.status() != null
            && "只能装 targetSdk 36".equals(updRefused.error())
            && "只能装 targetSdk 36".equals(updRefused.status().error()),
            "P1-1: parseUpdateStatusBody surfaces refusal message over stale error");

        SettingsOpsClient.UpdateStatusResult updOk = SettingsOpsClient.parseUpdateStatusBody(
            "{\"ok\":true,\"error\":\"last check timed out\",\"items\":[{\"id\":\"app\",\"current\":\"1.0\",\"latest\":\"1.1\",\"state\":\"available\"}]}");
        check(updOk.ok() && !updOk.refused() && updOk.error().isEmpty()
            && "last check timed out".equals(updOk.status().error()),
            "parseUpdateStatusBody ok=true keeps status.error() while outer error is empty");
        check(!SettingsOpsClient.parseUpdateStatusBody("{bad").ok(), "parseUpdateStatusBody malformed JSON");

        // parseStorageBody (P2-4: report.ok()==false surfaces report.error()!)
        SettingsOpsClient.StorageResult stOk = SettingsOpsClient.parseStorageBody(
            "{\"ok\":true,\"scanning\":false,\"auto\":{\"enabled\":true,\"every\":\"week\"}}");
        check(stOk.ok() && stOk.error().isEmpty() && stOk.report().ok(),
            "parseStorageBody happy path");
        SettingsOpsClient.StorageResult stFailMsg = SettingsOpsClient.parseStorageBody(
            "{\"ok\":false,\"message\":\"storage busy\",\"error\":\"e_busy\"}");
        check(!stFailMsg.ok() && !stFailMsg.report().ok() && "storage busy".equals(stFailMsg.error())
            && "storage busy".equals(stFailMsg.report().error()),
            "P2-4: parseStorageBody returns ok=false and surfaces report.error() (message)");
        SettingsOpsClient.StorageResult stFailErr = SettingsOpsClient.parseStorageBody(
            "{\"ok\":false,\"error\":\"scan crashed\"}");
        check(!stFailErr.ok() && "scan crashed".equals(stFailErr.error()),
            "P2-4: parseStorageBody surfaces error when message absent");
        SettingsOpsClient.StorageResult stImplicitErr = SettingsOpsClient.parseStorageBody(
            "{\"error\":\"not allowed\"}");
        check(!stImplicitErr.ok() && "not allowed".equals(stImplicitErr.error()),
            "P2-4: parseStorageBody surfaces top-level error without ok key");
        SettingsOpsClient.StorageResult stBareFalse = SettingsOpsClient.parseStorageBody("{\"ok\":false}");
        check(!stBareFalse.ok() && "?".equals(stBareFalse.error()),
            "P2-4: parseStorageBody bare ok=false uses fallback '?'");
        check(!SettingsOpsClient.parseStorageBody("{bad").ok(), "parseStorageBody malformed JSON");

        // parseReconcileBody (P2-4: preserve server message/error instead of hardcoding!)
        SettingsOpsClient.ReconcileResult recOk = SettingsOpsClient.parseReconcileBody(
            "{\"ok\":true,\"supported\":true,\"at\":1700000000000,\"ms\":12,\"findings\":[]}");
        check(recOk.ok() && recOk.error().isEmpty() && recOk.status() != null && recOk.status().isClean(),
            "parseReconcileBody happy path");
        SettingsOpsClient.ReconcileResult recFailMsg = SettingsOpsClient.parseReconcileBody(
            "{\"ok\":false,\"message\":\"正在修补，请稍候\",\"error\":\"busy\"}");
        check(!recFailMsg.ok() && recFailMsg.status() != null && "正在修补，请稍候".equals(recFailMsg.error()),
            "P2-4: parseReconcileBody preserves server message over error");
        SettingsOpsClient.ReconcileResult recFailErr = SettingsOpsClient.parseReconcileBody(
            "{\"ok\":false,\"message\":\"\",\"error\":\"disk io error\"}");
        check(!recFailErr.ok() && "disk io error".equals(recFailErr.error()),
            "P2-4: parseReconcileBody preserves server error when message is empty");
        SettingsOpsClient.ReconcileResult recBareFalse = SettingsOpsClient.parseReconcileBody("{\"ok\":false}");
        check(!recBareFalse.ok() && "reconcile failed".equals(recBareFalse.error()),
            "P2-4: parseReconcileBody falls back to 'reconcile failed' when no server text");
        check(!SettingsOpsClient.parseReconcileBody("{bad").ok(), "parseReconcileBody malformed JSON");

        // parseCliDoctorBody
        SettingsOpsClient.CliDoctorResult docOk = SettingsOpsClient.parseCliDoctorBody(
            "{\"out\":\"agy 2.1.0\",\"err\":\"warn line\",\"code\":0,\"signal\":null,\"timeout\":false}");
        check(docOk.ok() && docOk.code() == 0 && !docOk.timeout() && docOk.error().isEmpty()
            && "agy 2.1.0\nwarn line".equals(docOk.combinedOutput()),
            "parseCliDoctorBody happy path and combinedOutput");
        SettingsOpsClient.CliDoctorResult docOutOnly = SettingsOpsClient.parseCliDoctorBody("{\"out\":\"only out\",\"code\":0}");
        check("only out".equals(docOutOnly.combinedOutput()), "combinedOutput out only");
        SettingsOpsClient.CliDoctorResult docErrOnly = SettingsOpsClient.parseCliDoctorBody("{\"err\":\"only err\",\"code\":1}");
        check(docErrOnly.ok() && docErrOnly.code() == 1 && "only err".equals(docErrOnly.combinedOutput()),
            "combinedOutput err only");
        SettingsOpsClient.CliDoctorResult docTimeout = SettingsOpsClient.parseCliDoctorBody(
            "{\"out\":\"\",\"err\":\"\",\"timeout\":true}");
        check(docTimeout.ok() && docTimeout.timeout() && docTimeout.code() == -1
            && "timeout".equals(docTimeout.error()),
            "parseCliDoctorBody timeout sets code=-1 and error=timeout");
        SettingsOpsClient.CliDoctorResult docSig = SettingsOpsClient.parseCliDoctorBody(
            "{\"out\":\"\",\"err\":\"\",\"signal\":\"SIGKILL\"}");
        check(docSig.ok() && docSig.code() == -1 && "SIGKILL".equals(docSig.signal()),
            "parseCliDoctorBody signal sets code=-1");
        SettingsOpsClient.CliDoctorResult docTopErr = SettingsOpsClient.parseCliDoctorBody(
            "{\"error\":\"agy missing\"}");
        check(!docTopErr.ok() && "agy missing".equals(docTopErr.error()),
            "parseCliDoctorBody top-level error without payload returns ok=false");
        check(!SettingsOpsClient.parseCliDoctorBody("{bad").ok(), "parseCliDoctorBody malformed JSON");

        // Remaining SettingsOpsClient parsers
        SettingsOpsClient.StorageCleanOutcome cleanOk = SettingsOpsClient.parseStorageCleanBody(
            "{\"ok\":true,\"freed\":1024,\"n\":2,\"skipped\":0}");
        check(cleanOk.ok() && cleanOk.result().freedBytes() == 1024L, "parseStorageCleanBody happy path");
        check(!SettingsOpsClient.parseStorageCleanBody("{\"ok\":false,\"message\":\"bad cat\"}").ok(),
            "parseStorageCleanBody ok=false");

        SettingsOpsClient.CliVersionsResult cvOk = SettingsOpsClient.parseCliVersionsBody(
            "{\"ok\":true,\"stable\":\"2.1.0\",\"latest\":\"2.2.0\",\"versions\":[\"2.2.0\",\"2.1.0\"]}",
            "2.1.0", "2.2.0");
        check(cvOk.ok() && cvOk.catalog().items().size() == 2 && cvOk.catalog().items().get(1).current()
            && cvOk.catalog().items().get(0).pinned(),
            "parseCliVersionsBody happy path with selection");
        check(!SettingsOpsClient.parseCliVersionsBody("{bad").ok(), "parseCliVersionsBody malformed JSON");

        SettingsOpsClient.IssueDraftResult idOk = SettingsOpsClient.parseIssueDraftBody(
            "{\"title\":\"t\",\"body\":\"b\",\"url\":\"https://github.com/org/repo/issues/new\"}");
        check(idOk.ok() && idOk.draft() != null, "parseIssueDraftBody happy path");
        check(!SettingsOpsClient.parseIssueDraftBody("{}").ok(), "parseIssueDraftBody empty fails");

        SettingsOpsClient.ReconcileFixResult rfOk = SettingsOpsClient.parseReconcileFixBody(
            "{\"ok\":true,\"running\":true,\"steps\":[{\"act\":\"mod\",\"msg\":\"repair\",\"state\":\"run\"}]}");
        check(rfOk.ok() && rfOk.progress() != null && rfOk.progress().running(),
            "parseReconcileFixBody happy path");
        check(!SettingsOpsClient.parseReconcileFixBody("{\"ok\":false,\"message\":\"busy\"}").ok(),
            "parseReconcileFixBody ok=false");

        SettingsOpsClient.EnvFactsResult efOk = SettingsOpsClient.parseEnvFactsBody(
            "{\"supported\":true,\"running\":false,\"pass\":5,\"fail\":[]}");
        check(efOk.ok() && efOk.facts() != null && efOk.facts().passCount() == 5, "parseEnvFactsBody happy path");
        check(!SettingsOpsClient.parseEnvFactsBody("{bad").ok(), "parseEnvFactsBody malformed JSON");

        SettingsOpsClient.LedgerResult lgOk = SettingsOpsClient.parseLedgerBody("{\"items\":[]}");
        check(lgOk.ok() && lgOk.supported() && lgOk.items().isEmpty(), "parseLedgerBody happy path");
        check(!SettingsOpsClient.parseLedgerBody("{\"error\":\"no ledger\"}").ok(), "parseLedgerBody missing items");

        SettingsOpsClient.RuntimeStatusResult rtOk = SettingsOpsClient.parseRuntimeStatusBody(
            "{\"product\":\"HachiNeo\",\"version\":\"v1.0\",\"pid\":42,\"ready\":true}");
        check(rtOk.ok() && rtOk.status() != null && rtOk.status().pid() == 42, "parseRuntimeStatusBody happy path");
        check(!SettingsOpsClient.parseRuntimeStatusBody("{bad").ok(), "parseRuntimeStatusBody malformed JSON");

        SettingsOpsClient.OpResult opFile = SettingsOpsClient.parseOpBody("{\"ok\":true,\"file\":\"diag.zip\"}");
        check(opFile.ok() && "diag.zip".equals(opFile.message()) && opFile.error().isEmpty(),
            "SettingsOpsClient.parseOpBody falls back to file when ok and message empty");
        SettingsOpsClient.OpResult opErr = SettingsOpsClient.parseOpBody("{\"ok\":false,\"message\":\"\",\"error\":\"boom\"}");
        check(!opErr.ok() && "boom".equals(opErr.error()),
            "SettingsOpsClient.parseOpBody falls back from empty message to error");
    }

    private static void testR120UnifiedSettingsRootParityAndSingleParse() {
        // 1. Core & Provider MUST agree on rejecting non-object roots ([], null, primitives)
        for (String nonObj : List.of("[]", "[{}]", "null", "\"text\"", "42", "false")) {
            check(!SettingsCoreClient.parseSettingsBody(nonObj).ok()
                    && !SettingsProviderClient.parseProviderSettingsBody(nonObj).ok()
                    && !SettingsProviderClient.parseSaveSettingsBody(nonObj).ok(),
                "R-120: Core & Provider settings parsers uniformly reject non-object root: " + nonObj);
            check(!SettingsProviderClient.parseProvidersBody(nonObj).ok()
                    && !SettingsProviderClient.parseLoginStatusBody(nonObj).ok()
                    && !SettingsProviderClient.parseLoginStartBody(nonObj).ok()
                    && !SettingsProviderClient.parseBillingBody(nonObj, TimeZone.getTimeZone("UTC")).ok()
                    && !SettingsProviderClient.parseModelsBody(nonObj).ok()
                    && !SettingsProviderClient.parseSaveProviderBody(nonObj, 200, "").ok()
                    && !SettingsProviderClient.parseLogoutBody(nonObj, 200, "").ok(),
                "R-120: SettingsProviderClient parsers uniformly reject non-object root: " + nonObj);
            check(!SettingsCoreClient.parseFontsBody(nonObj).ok()
                    && !SettingsCoreClient.parseFontUploadBody(nonObj).ok()
                    && !SettingsCoreClient.parseSafeModeBody(nonObj).ok()
                    && !SettingsCoreClient.parseMemStatusBody(nonObj).ok()
                    && !SettingsCoreClient.parseMemClearBody(nonObj).ok()
                    && !SettingsCoreClient.parsePrivStatusBody(nonObj).ok()
                    && !SettingsCoreClient.parsePrivAuditBody(nonObj).ok()
                    && !SettingsCoreClient.parsePrivActionBody(nonObj).ok()
                    && !SettingsCoreClient.parseNotifyBody(nonObj).ok()
                    && !SettingsCoreClient.parseDeviceToolsBody(nonObj).ok()
                    && !SettingsCoreClient.parseOpBody(nonObj).ok(),
                "R-120: SettingsCoreClient parsers uniformly reject non-object root: " + nonObj);
        }

        // 2. Flat settings with legacy hiddenModels alias: Core & Provider agree
        String flatJson = "{\"provider\":\"deepseek\",\"model\":\"ds-chat\",\"effort\":\"high\","
            + "\"titleModel\":\"off\",\"autoCompactWindow\":220000,\"hiddenModels\":[\"legacy1\",\"legacy2\"]}";
        SettingsCoreClient.SettingsResult coreFlat = SettingsCoreClient.parseSettingsBody(flatJson);
        SettingsProviderClient.SettingsResult provFlat = SettingsProviderClient.parseProviderSettingsBody(flatJson);
        check(coreFlat.ok() && provFlat.ok()
                && "deepseek".equals(coreFlat.settings().provider())
                && "deepseek".equals(provFlat.activeProvider())
                && "deepseek".equals(provFlat.settings().provider())
                && "ds-chat".equals(provFlat.settings().model())
                && List.of("legacy1", "legacy2").equals(coreFlat.settings().hiddenProviders())
                && List.of("legacy1", "legacy2").equals(provFlat.settings().hiddenProviders()),
            "R-120: flat settings & hiddenModels alias match across Core and Provider clients");

        // 3. Nested {ok:true, provider:..., settings:{...}} with outer provider fallback & alias: Core, Provider GET & Provider SAVE agree
        String nestedJson = "{\"ok\":true,\"provider\":\"outerProv\",\"settings\":{"
            + "\"model\":\"claude-sonnet\",\"effort\":\"medium\",\"titleModel\":\"mini\","
            + "\"autoCompactWindow\":180000,\"hiddenModels\":[\"h1\"]}}";
        SettingsCoreClient.SettingsResult coreNested = SettingsCoreClient.parseSettingsBody(nestedJson);
        SettingsProviderClient.SettingsResult provNested = SettingsProviderClient.parseProviderSettingsBody(nestedJson);
        SettingsProviderClient.SettingsResult saveNested = SettingsProviderClient.parseSaveSettingsBody(nestedJson);
        check(coreNested.ok() && provNested.ok() && saveNested.ok()
                && "outerProv".equals(coreNested.settings().provider())
                && "outerProv".equals(provNested.activeProvider())
                && "outerProv".equals(provNested.settings().provider())
                && "outerProv".equals(saveNested.activeProvider())
                && "outerProv".equals(saveNested.settings().provider())
                && "claude-sonnet".equals(provNested.settings().model())
                && "claude-sonnet".equals(saveNested.settings().model())
                && provNested.settings().isProviderHidden("h1")
                && saveNested.settings().isProviderHidden("h1"),
            "R-120: nested settings with outer provider fallback & hiddenModels alias match across Core/Provider GET/SAVE");

        // 4. Flat save response vs bare {ok:true, provider} save response vs settings:null fallback
        SettingsProviderClient.SettingsResult saveFlat = SettingsProviderClient.parseSaveSettingsBody(
            "{\"ok\":true,\"provider\":\"openai\",\"model\":\"gpt-4o\",\"hiddenModels\":[\"old\"]}");
        check(saveFlat.ok() && "openai".equals(saveFlat.activeProvider())
                && "gpt-4o".equals(saveFlat.settings().model()) && saveFlat.settings().isProviderHidden("old"),
            "R-120: parseSaveSettingsBody accepts flat settings save response");
        SettingsProviderClient.SettingsResult saveBare = SettingsProviderClient.parseSaveSettingsBody(
            "{\"ok\":true,\"provider\":\"openai\"}");
        check(saveBare.ok() && "openai".equals(saveBare.activeProvider())
                && SettingsProviderClient.ProviderSettingsSnapshot.EMPTY.equals(saveBare.settings()),
            "R-120: bare {ok:true,provider} keeps EMPTY snapshot and activeProvider");
        String nullNested = "{\"provider\":\"pNull\",\"model\":\"mNull\",\"settings\":null}";
        SettingsCoreClient.SettingsResult coreNullNested = SettingsCoreClient.parseSettingsBody(nullNested);
        SettingsProviderClient.SettingsResult provNullNested = SettingsProviderClient.parseProviderSettingsBody(nullNested);
        check(coreNullNested.ok() && provNullNested.ok()
                && "pNull".equals(coreNullNested.settings().provider())
                && "pNull".equals(provNullNested.settings().provider())
                && "mNull".equals(provNullNested.settings().model()),
            "R-120: settings:null falls back consistently to flat root in both Core and Provider");

        // 5. Error envelopes rejected uniformly by Core & Provider settings & providers
        for (String errBody : List.of("{\"ok\":false,\"message\":\"denied\"}", "{\"error\":\"bad_cfg\"}")) {
            SettingsCoreClient.SettingsResult ce = SettingsCoreClient.parseSettingsBody(errBody);
            SettingsProviderClient.SettingsResult pe = SettingsProviderClient.parseProviderSettingsBody(errBody);
            SettingsProviderClient.ProvidersResult pr = SettingsProviderClient.parseProvidersBody(errBody);
            check(!ce.ok() && !pe.ok() && !pr.ok() && !ce.error().isEmpty() && ce.error().equals(pe.error()),
                "R-120: error envelope rejected uniformly with matching message: " + errBody);
        }

        // 6. 409 busy details preserved across JSON object and non-object fallback
        SettingsProviderClient.SettingsResult busySave = SettingsProviderClient.parseSaveSettingsBody(
            "{\"error\":\"busy\",\"message\":\"turn in progress\"}", 409, "HTTP 409");
        check(!busySave.ok() && busySave.isBusy() && busySave.statusCode() == 409
                && "busy".equals(busySave.errorCode()) && "turn in progress".equals(busySave.error())
                && SettingsProviderClient.ProviderSettingsSnapshot.EMPTY.equals(busySave.settings()),
            "R-120: parseSaveSettingsBody preserves 409 busy errorCode, message and empty snapshot");
        SettingsProviderClient.SettingsResult busyNonObj = SettingsProviderClient.parseSaveSettingsBody(
            "[]", 409, "HTTP 409 busy");
        check(!busyNonObj.ok() && busyNonObj.isBusy() && busyNonObj.statusCode() == 409
                && "HTTP 409 busy".equals(busyNonObj.error()),
            "R-120: 409 with non-object body preserves statusCode=409, isBusy() and fallbackErr");
    }

    private static void testR121EndpointResponseContracts() {
        TimeZone utc = TimeZone.getTimeZone("UTC");

        // 1. SettingsEnvelope contract matrix directly (business message != error, 2xx error rejected, 409 preserved)
        SettingsEnvelope.EnvelopeVerdict hintOk = SettingsEnvelope.evaluate(
            "{\"ok\":true,\"message\":\"已加入队列\"}", SettingsEnvelope.ResponseContract.EXPLICIT_OK);
        check(hintOk.ok() && "已加入队列".equals(hintOk.message()) && hintOk.error().isEmpty(),
            "R-121: EXPLICIT_OK preserves business hint message without treating it as error");
        SettingsEnvelope.EnvelopeVerdict hintOnly = SettingsEnvelope.evaluate(
            "{\"message\":\"已安排后台扫描\"}", SettingsEnvelope.ResponseContract.OP_ALLOW_EMPTY);
        check(hintOnly.ok() && "已安排后台扫描".equals(hintOnly.message()) && hintOnly.error().isEmpty(),
            "R-121: OP_ALLOW_EMPTY does not treat standalone business message as error");
        SettingsEnvelope.EnvelopeVerdict okTrueWithErr = SettingsEnvelope.evaluate(
            "{\"ok\":true,\"error\":\"partial_write\",\"message\":\"磁盘已满\"}",
            SettingsEnvelope.ResponseContract.EXPLICIT_OK);
        check(!okTrueWithErr.ok() && "partial_write".equals(okTrueWithErr.errorCode())
                && "磁盘已满".equals(okTrueWithErr.error()),
            "R-121: 2xx with ok:true AND non-empty error is rejected");
        SettingsEnvelope.EnvelopeVerdict conflict409 = SettingsEnvelope.evaluate(
            "{\"error\":\"busy\",\"message\":\"正在生成，请稍候\"}", 409, "HTTP 409",
            SettingsEnvelope.ResponseContract.OP_ALLOW_EMPTY);
        check(!conflict409.ok() && conflict409.isConflict() && conflict409.statusCode() == 409
                && "busy".equals(conflict409.errorCode()) && "正在生成，请稍候".equals(conflict409.error()),
            "R-121: 409 conflict preserves statusCode, errorCode and localized message");

        // 2. NativeUsageClient: /api/usage/set & /api/usage/clear (EXPLICIT_OK)
        NativeUsageClient.OpResult usageOpOk = NativeUsageClient.parseOpBody(
            "{\"ok\":true,\"off\":true,\"message\":\"已暂停记录\"}");
        check(usageOpOk.ok() && "已暂停记录".equals(usageOpOk.message()) && usageOpOk.error().isEmpty(),
            "R-121: NativeUsageClient.parseOpBody succeeds on ok:true and keeps business message");
        NativeUsageClient.OpResult usageOp2xxErr = NativeUsageClient.parseOpBody("{\"error\":\"write_failed\"}");
        check(!usageOp2xxErr.ok() && "write_failed".equals(usageOp2xxErr.error()),
            "R-121: NativeUsageClient.parseOpBody rejects 2xx {error} without ok key");
        NativeUsageClient.OpResult usageOpOkAndErr = NativeUsageClient.parseOpBody(
            "{\"ok\":true,\"error\":\"disk_full\",\"message\":\"存储满了\"}");
        check(!usageOpOkAndErr.ok() && "存储满了".equals(usageOpOkAndErr.error()),
            "R-121: NativeUsageClient.parseOpBody rejects 2xx {ok:true, error}");
        check(!NativeUsageClient.parseOpBody("{}").ok()
                && !NativeUsageClient.parseOpBody("[]").ok()
                && !NativeUsageClient.parseOpBody("null").ok(),
            "R-121: NativeUsageClient.parseOpBody rejects missing ok and non-object roots");
        NativeUsageClient.OpResult usageOp409 = NativeUsageClient.parseOpBody(
            "{\"error\":\"busy\",\"message\":\"补算进行中\"}", 409, "HTTP 409");
        check(!usageOp409.ok() && "补算进行中".equals(usageOp409.error()) && "补算进行中".equals(usageOp409.message()),
            "R-121: NativeUsageClient.parseOpBody preserves 409 details");

        // 3. NativeUsageClient: /api/usage/import (S2-01 partial failure / aborted / commitFailed / capacityBlocked)
        NativeUsageClient.ImportResult impOk = NativeUsageClient.parseImportBody(
            "{\"ok\":true,\"files\":4,\"prompts\":128,\"message\":\"已跳过 0 条\"}");
        check(impOk.ok() && impOk.files() == 4 && impOk.prompts() == 128L && !impOk.aborted() && impOk.error().isEmpty(),
            "R-121: parseImportBody happy path keeps files/prompts and ignores business message as error");
        NativeUsageClient.ImportResult impAborted = NativeUsageClient.parseImportBody(
            "{\"ok\":false,\"error\":\"aborted\",\"files\":4,\"prompts\":0,\"aborted\":true,\"message\":\"补算期间统计被清空\"}");
        check(!impAborted.ok() && impAborted.aborted() && impAborted.files() == 4
                && "补算期间统计被清空".equals(impAborted.error()),
            "R-121: parseImportBody treats aborted response as failure with server message");
        NativeUsageClient.ImportResult impLegacyAbort = NativeUsageClient.parseImportBody(
            "{\"ok\":true,\"files\":2,\"prompts\":0,\"aborted\":true}");
        check(!impLegacyAbort.ok() && impLegacyAbort.aborted() && "aborted".equals(impLegacyAbort.error()),
            "R-121: parseImportBody rejects legacy {ok:true, aborted:true}");
        NativeUsageClient.ImportResult impCommit500 = NativeUsageClient.parseImportBody(
            "{\"ok\":false,\"error\":\"commit_failed\",\"phase\":\"bill\",\"commitFailed\":true,"
                + "\"files\":3,\"prompts\":50,\"message\":\"没保存上：存储满了\"}",
            500, "HTTP 500");
        check(!impCommit500.ok() && !impCommit500.aborted() && impCommit500.files() == 3 && impCommit500.prompts() == 50L
                && "没保存上：存储满了".equals(impCommit500.error()),
            "R-121: parseImportBody preserves structured 500 commit_failed details");
        NativeUsageClient.ImportResult imp200CommitFail = NativeUsageClient.parseImportBody(
            "{\"ok\":true,\"files\":3,\"prompts\":50,\"commitFailed\":true}");
        check(!imp200CommitFail.ok() && "commit_failed".equals(imp200CommitFail.error()),
            "R-121: parseImportBody rejects 2xx disguised commitFailed=true");
        NativeUsageClient.ImportResult imp200BrainCap = NativeUsageClient.parseImportBody(
            "{\"ok\":true,\"files\":3,\"prompts\":50,\"brain\":{\"ok\":false,\"capacityBlocked\":true,\"message\":\"账本上限\"}}");
        check(!imp200BrainCap.ok() && "账本上限".equals(imp200BrainCap.error()),
            "R-121: parseImportBody rejects 2xx nested brain capacityBlocked/ok:false");
        NativeUsageClient.ImportResult imp200BareErr = NativeUsageClient.parseImportBody("{\"error\":\"write_failed\"}");
        check(!imp200BareErr.ok() && "write_failed".equals(imp200BareErr.error()),
            "R-121: parseImportBody rejects 2xx bare error without ok");
        check(!NativeUsageClient.parseImportBody("{}").ok()
                && !NativeUsageClient.parseImportBody("[]").ok(),
            "R-121: parseImportBody rejects empty object and non-object");

        // 4. NativeUsageClient: export card, usage, login/status, billing, providers, status, energy
        check(NativeUsageClient.parseExportFileBody("{\"ok\":true,\"file\":\"/tmp/a.png\",\"message\":\"ok\"}").ok(),
            "R-121: parseExportFileBody succeeds with file and business message");
        check(!NativeUsageClient.parseExportFileBody("{\"ok\":true}").ok()
                && !NativeUsageClient.parseExportFileBody("{\"ok\":true,\"file\":\"/tmp/a.png\",\"error\":\"warn\"}").ok()
                && !NativeUsageClient.parseExportFileBody("[]").ok(),
            "R-121: parseExportFileBody rejects missing file, 2xx error, non-object");

        check(NativeUsageClient.parseUsageBody("{\"since\":1000,\"hours\":{},\"message\":\"ok\"}", utc).ok(),
            "R-121: parseUsageBody allows normal object with business message");
        check(!NativeUsageClient.parseUsageBody("{\"error\":\"denied\"}", utc).ok()
                && !NativeUsageClient.parseUsageBody("{\"ok\":false,\"message\":\"err\"}", utc).ok()
                && !NativeUsageClient.parseUsageBody("[]", utc).ok(),
            "R-121: parseUsageBody rejects 2xx error, ok:false, non-object");

        NativeUsageClient.LoginStatusResult uLoginDiag = NativeUsageClient.parseLoginStatusBody(
            "{\"loggedIn\":false,\"unknown\":true,\"error\":\"agy 未安装\"}");
        check(uLoginDiag.ok() && uLoginDiag.status() != null && !uLoginDiag.status().loggedIn()
                && uLoginDiag.status().unknown(),
            "R-121: NativeUsageClient.parseLoginStatusBody allows diagnostic error when loggedIn present");
        check(!NativeUsageClient.parseLoginStatusBody("{\"error\":\"gateway unavailable\"}").ok()
                && !NativeUsageClient.parseLoginStatusBody("{\"ok\":false,\"loggedIn\":false,\"message\":\"denied\"}").ok()
                && !NativeUsageClient.parseLoginStatusBody("{}").ok()
                && !NativeUsageClient.parseLoginStatusBody("[]").ok(),
            "R-121: NativeUsageClient.parseLoginStatusBody rejects bare error, ok:false, empty object, non-object");

        NativeUsageClient.BillingResult uBillErr = NativeUsageClient.parseBillingBody(
            "{\"id\":\"x\",\"error\":\"没有这家厂商\"}", utc);
        check(!uBillErr.ok() && uBillErr.info() != null && "没有这家厂商".equals(uBillErr.error()),
            "R-121: NativeUsageClient.parseBillingBody marks {error} as ok=false and preserves error");
        check(!NativeUsageClient.parseBillingBody("[]", utc).ok()
                && !NativeUsageClient.parseProvidersBody("{\"error\":\"down\"}").ok()
                && !NativeUsageClient.parseProvidersBody("[]").ok()
                && !NativeUsageClient.parseServerStatusBody("{\"error\":\"down\"}").ok()
                && !NativeUsageClient.parseServerStatusBody("[]").ok()
                && !NativeUsageClient.parseEnergyBody("{\"error\":\"down\"}").ok()
                && !NativeUsageClient.parseEnergyBody("[]").ok(),
            "R-121: NativeUsageClient billing/providers/status/energy reject 2xx error & non-object");

        check(!NativeUsageClient.parseEnergySystemBody("{\"ok\":true}").ok()
                && !NativeUsageClient.parseEnergySystemBody("{\"ok\":true,\"sys\":{},\"error\":\"fail\"}").ok()
                && !NativeUsageClient.parseEnergySystemBody("[]").ok(),
            "R-121: parseEnergySystemBody rejects missing sys, 2xx error, non-object");

        // 5. SettingsOpsClient explicit contracts across all endpoints
        SettingsOpsClient.OpResult opsHint = SettingsOpsClient.parseOpBody("{\"message\":\"扫描已排队\"}");
        check(opsHint.ok() && "扫描已排队".equals(opsHint.message()) && opsHint.error().isEmpty(),
            "R-121: SettingsOpsClient.parseOpBody treats standalone message as business hint, not error");
        check(!SettingsOpsClient.parseOpBody("{\"ok\":true,\"error\":\"partial\"}").ok()
                && !SettingsOpsClient.parseOpBody("[]").ok()
                && !SettingsOpsClient.parseOpBody("null").ok(),
            "R-121: SettingsOpsClient.parseOpBody rejects ok:true+error and non-object roots");
        SettingsOpsClient.OpResult ops409 = SettingsOpsClient.parseOpBody(
            "{\"error\":\"busy\",\"message\":\"正在清理\"}", 409, "HTTP 409");
        check(!ops409.ok() && "正在清理".equals(ops409.error()) && "正在清理".equals(ops409.message()),
            "R-121: SettingsOpsClient.parseOpBody preserves 409 conflict details");

        check(!SettingsOpsClient.parseStorageBody("[]").ok()
                && !SettingsOpsClient.parseStorageBody("{\"ok\":true,\"error\":\"io\"}").ok()
                && SettingsOpsClient.parseStorageBody("{\"ok\":true,\"scanning\":false,\"message\":\"cached\"}").ok(),
            "R-121: parseStorageBody rejects non-object & ok:true+error, allows business message");
        check(!SettingsOpsClient.parseStorageCleanBody("{}").ok()
                && !SettingsOpsClient.parseStorageCleanBody("{\"ok\":true,\"error\":\"skipped\"}").ok()
                && !SettingsOpsClient.parseUpdateStatusBody("[]").ok(),
            "R-121: parseStorageCleanBody & parseUpdateStatusBody enforce object & explicit ok");
        SettingsOpsClient.CliVersionsResult cvErr = SettingsOpsClient.parseCliVersionsBody("{\"error\":\"rate_limited\"}");
        check(!cvErr.ok() && "rate_limited".equals(cvErr.error())
                && !SettingsOpsClient.parseCliVersionsBody("{\"versions\":[\"1.0\"],\"error\":\"bad\"}").ok(),
            "R-121: parseCliVersionsBody surfaces bare error and rejects versions+error");
        SettingsOpsClient.IssueDraftResult idErr = SettingsOpsClient.parseIssueDraftBody("{\"error\":\"io_err\"}");
        check(!idErr.ok() && "io_err".equals(idErr.error())
                && !SettingsOpsClient.parseIssueDraftBody("{\"ok\":false,\"url\":\"https://x\",\"message\":\"denied\"}").ok(),
            "R-121: parseIssueDraftBody surfaces error before empty-draft fallback and rejects ok:false");
        check(!SettingsOpsClient.parseReconcileBody("[]").ok()
                && !SettingsOpsClient.parseReconcileBody("{\"ok\":true,\"error\":\"bad\"}").ok()
                && !SettingsOpsClient.parseReconcileFixBody("{\"error\":\"busy\"}").ok()
                && !SettingsOpsClient.parseReconcileFixBody("{\"ok\":true,\"error\":\"bad\"}").ok()
                && !SettingsOpsClient.parseReconcileFixBody("[]").ok(),
            "R-121: parseReconcile & parseReconcileFix reject 2xx error and non-object");
        SettingsOpsClient.EnvFactsResult efDiag = SettingsOpsClient.parseEnvFactsBody(
            "{\"supported\":true,\"running\":false,\"pass\":0,\"fail\":[],\"error\":\"timeout\"}");
        check(efDiag.ok() && efDiag.facts() != null && "timeout".equals(efDiag.facts().error()),
            "R-121: parseEnvFactsBody allows diagnostic error when supported key present");
        check(!SettingsOpsClient.parseEnvFactsBody("{\"error\":\"denied\"}").ok()
                && !SettingsOpsClient.parseEnvFactsBody("{}").ok()
                && !SettingsOpsClient.parseEnvFactsBody("[]").ok(),
            "R-121: parseEnvFactsBody rejects bare error, empty object, non-object");
        check(SettingsOpsClient.parseLedgerBody("{\"items\":null}").ok()
                && !SettingsOpsClient.parseLedgerBody("{\"ok\":false,\"items\":[],\"message\":\"denied\"}").ok()
                && !SettingsOpsClient.parseLedgerBody("{\"error\":\"denied\",\"items\":[]}").ok()
                && !SettingsOpsClient.parseRuntimeStatusBody("{\"error\":\"down\"}").ok()
                && !SettingsOpsClient.parseRuntimeStatusBody("[]").ok(),
            "R-121: parseLedgerBody & parseRuntimeStatusBody enforce contracts while preserving items:null");
        check(!SettingsOpsClient.parseCliDoctorBody("{\"error\":\"command not allowed\",\"cmd\":\"bad\"}").ok()
                && !SettingsOpsClient.parseCliDoctorBody("{\"ok\":false,\"out\":\"x\",\"message\":\"denied\"}").ok()
                && !SettingsOpsClient.parseCliDoctorBody("{}").ok()
                && !SettingsOpsClient.parseCliDoctorBody("[]").ok(),
            "R-121: parseCliDoctorBody rejects {error,cmd}, ok:false, empty object, non-object");

        // 6. NativePagesClient + CapsModels nested settings projection & project write/read contracts
        check(NativePagesClient.parseCapabilitiesBody("{\"ready\":true,\"message\":\"warm\"}").ok()
                && !NativePagesClient.parseCapabilitiesBody("{\"error\":\"not_ready\"}").ok()
                && !NativePagesClient.parseCapabilitiesBody("[]").ok(),
            "R-121: parseCapabilitiesBody enforces OBJECT_NO_ERROR");
        NativePagesClient.PermStateResult permNested = NativePagesClient.parseSettingsPermBody(
            "{\"ok\":true,\"settings\":{\"permissionMode\":\"plan\",\"allowedTools\":[\"Read\"]}}");
        check(permNested.ok() && permNested.permState() != null
                && "plan".equals(permNested.permState().permissionMode())
                && List.of("Read").equals(permNested.permState().rules().allow()),
            "R-121: parseSettingsPermBody & CapsModels unwrap nested settings payload");
        check(!NativePagesClient.parseSettingsPermBody("{\"error\":\"denied\"}").ok()
                && !NativePagesClient.parseSettingsPermBody("{\"ok\":false,\"message\":\"fail\"}").ok()
                && !NativePagesClient.parseSettingsPermBody("[]").ok(),
            "R-121: parseSettingsPermBody rejects 2xx error, ok:false, non-object");
        check(!NativePagesClient.parseMcpListBody("{\"error\":\"command not allowed\",\"cmd\":\"mcp list\"}").ok()
                && !NativePagesClient.parseMcpListBody("{}").ok()
                && !NativePagesClient.parseMcpListBody("[]").ok(),
            "R-121: parseMcpListBody rejects {error,cmd}, empty object, non-object");
        check(NativePagesClient.parseBookmarksPageBody("{\"items\":[]}").ok()
                && !NativePagesClient.parseBookmarksPageBody("{}").ok()
                && !NativePagesClient.parseBookmarksPageBody("{\"items\":\"not-array\"}").ok()
                && !NativePagesClient.parseBookmarksPageBody("{\"error\":\"io\",\"items\":[]}").ok(),
            "R-121: parseBookmarksPageBody requires items array and rejects error envelopes");

        NativePagesClient.ProjectOpResult projOpOk = NativePagesClient.parseProjectOpBody(
            "{\"ok\":true,\"message\":\"已更新 CLAUDE.md\"}");
        check(projOpOk.ok() && projOpOk.error().isEmpty(),
            "R-121: parseProjectOpBody succeeds on ok:true with business hint message");
        NativePagesClient.ProjectOpResult projOp409 = NativePagesClient.parseProjectOpBody(
            "{\"error\":\"busy\",\"message\":\"这个项目里有会话正在生成\"}", 409, "HTTP 409");
        check(!projOp409.ok() && "这个项目里有会话正在生成".equals(projOp409.error()),
            "R-121: parseProjectOpBody preserves 409 busy message on project delete/instr");
        check(!NativePagesClient.parseProjectOpBody("{\"error\":\"read_only\"}").ok()
                && !NativePagesClient.parseProjectOpBody("{\"ok\":false,\"message\":\"locked\"}").ok()
                && !NativePagesClient.parseProjectOpBody("{}").ok()
                && !NativePagesClient.parseProjectOpBody("[]").ok(),
            "R-121: parseProjectOpBody rejects 2xx error, ok:false, missing ok, non-object");

        check(!NativePagesClient.parseProjectsListBody("{}").ok()
                && !NativePagesClient.parseProjectsListBody("{\"projects\":[],\"error\":\"io\"}").ok()
                && NativePagesClient.parseProjectsListBody("{\"projects\":[]}").ok(),
            "R-121: parseProjectsListBody requires projects array and rejects error");
        check(!NativePagesClient.parseProjectDetailBody("{}").ok()
                && !NativePagesClient.parseProjectDetailBody("{\"project\":{}}").ok()
                && NativePagesClient.parseProjectDetailBody("{\"project\":{\"id\":\"p1\",\"name\":\"Demo\"}}").ok(),
            "R-121: parseProjectDetailBody requires project with non-empty id");
        check(!NativePagesClient.parseProjectInstrBody("{}", "/ws/p1").ok()
                && !NativePagesClient.parseProjectInstrBody("{\"error\":\"symlink\",\"text\":\"x\"}", "/ws/p1").ok()
                && NativePagesClient.parseProjectInstrBody("{\"text\":\"\",\"exists\":false}", "/ws/p1").ok(),
            "R-121: parseProjectInstrBody requires text/exists and rejects error");
        NativePagesClient.ProjectInstrResult multiInstr = NativePagesClient.parseProjectInstrBody(
            "{\"text\":\"legacy\",\"exists\":true,\"editable\":false,\"revision\":\"rev1\",\"sources\":"
                + "[{\"targetId\":\"gemini\",\"name\":\"GEMINI.md\",\"editable\":true,\"exists\":true,\"revision\":\"r_g\"},"
                + "{\"targetId\":\"claude_legacy\",\"name\":\"CLAUDE.md\",\"editable\":false,\"exists\":true,\"revision\":\"rev1\"}]}",
            "/ws/p1");
        check(multiInstr.ok()
                && !multiInstr.instr().editable()
                && multiInstr.instr().sources().size() == 2
                && "gemini".equals(multiInstr.instr().sources().get(0).targetId())
                && multiInstr.instr().sources().get(0).editable()
                && !multiInstr.instr().sources().get(1).editable()
                && ProjectInstrModels.findSource(multiInstr.instr().sources(), "claude_legacy") != null,
            "Stage 4.1: parseProjectInstr preserves editable flag and multi-target sources");
        ProjectInstrModels.InstrSaveResult saveOk = NativePagesClient.parseProjectInstrSaveBody(
            "{\"ok\":true,\"revision\":\"abc123\",\"exists\":true,\"sources\":"
                + "[{\"targetId\":\"gemini\",\"name\":\"GEMINI.md\",\"editable\":true,\"exists\":true,\"revision\":\"abc123\"}]}",
            200, "");
        check(saveOk.ok() && !saveOk.conflict() && "abc123".equals(saveOk.revision())
                && saveOk.exists() && saveOk.sources().size() == 1,
            "Stage 4.1: parseProjectInstrSaveBody parses 200 ok with revision and refreshed sources");
        ProjectInstrModels.InstrSaveResult saveConflict = NativePagesClient.parseProjectInstrSaveBody(
            "{\"ok\":false,\"error\":\"revision_conflict\",\"currentRevision\":\"rev999\",\"message\":\"文件已被更新\"}",
            409, "HTTP 409");
        check(!saveConflict.ok() && saveConflict.conflict() && "rev999".equals(saveConflict.currentRevision()),
            "Stage 4.1: parseProjectInstrSaveBody identifies 409 revision_conflict with currentRevision");
        ProjectInstrModels.InstrSaveResult saveReq = NativePagesClient.parseProjectInstrSaveBody(
            "{\"ok\":false,\"error\":\"revision_required\",\"currentRevision\":\"absent\",\"message\":\"缺少版本号\"}",
            409, "HTTP 409");
        check(!saveReq.ok() && saveReq.conflict() && "absent".equals(saveReq.currentRevision()),
            "Stage 4.1: parseProjectInstrSaveBody identifies 409 revision_required");
        ProjectInstrModels.InstrSaveResult saveBad = NativePagesClient.parseProjectInstrSaveBody(
            "{\"ok\":false,\"error\":\"missing_text\",\"message\":\"缺少内容\"}",
            400, "HTTP 400");
        check(!saveBad.ok() && !saveBad.conflict() && !saveBad.error().isEmpty(),
            "Stage 4.1: parseProjectInstrSaveBody keeps 400 missing_text as non-conflict error");
        check(!NativePagesClient.parsePatchProjectBody("{\"ok\":true}").ok()
                && !NativePagesClient.parsePatchProjectBody("{\"error\":\"bad\"}", 400, "HTTP 400").ok()
                && NativePagesClient.parsePatchProjectBody("{\"ok\":true,\"project\":{\"id\":\"p1\"}}").ok(),
            "R-121: parsePatchProjectBody requires project with id and preserves errors");
        NativePagesClient.ProjectCreateResult create409 = NativePagesClient.parseCreateProjectBody(
            "{\"error\":\"这个目录已经是一个项目了\"}", 409, "HTTP 409");
        check(!create409.ok() && "这个目录已经是一个项目了".equals(create409.error())
                && !NativePagesClient.parseCreateProjectBody("{\"ok\":true}").ok()
                && NativePagesClient.parseCreateProjectBody("{\"ok\":true,\"project\":{\"id\":\"p2\"}}").ok(),
            "R-121: parseCreateProjectBody preserves 409 error and requires project with id");
        check(!NativePagesClient.parseProjectWhereBody("{}").ok()
                && !NativePagesClient.parseProjectWhereBody("{\"path\":\"\"}").ok()
                && NativePagesClient.parseProjectWhereBody("{\"path\":\"/ws/demo\"}").ok()
                && !NativePagesClient.parseProjectMemoryListBody("{}").ok()
                && NativePagesClient.parseProjectMemoryListBody("{\"files\":[]}").ok()
                && !NativePagesClient.parseProjectMemoryFileBody("{}").ok()
                && NativePagesClient.parseProjectMemoryFileBody("{\"file\":\"MEMORY.md\",\"text\":\"hi\"}").ok()
                && !NativePagesClient.parseBrowseModelsBody("{\"error\":\"down\"}").ok()
                && !NativePagesClient.parseProjectSchedBody("{}").ok()
                && NativePagesClient.parseProjectSchedBody("{\"tasks\":[]}").ok(),
            "R-121: remaining NativePagesClient endpoints enforce required fields & reject 2xx error");

        // 7. SettingsCoreClient & SettingsProviderClient consistency on ok:true+error & diagnostic login status
        check(!SettingsCoreClient.parseOpBody("{\"ok\":true,\"error\":\"partial\"}").ok()
                && !SettingsCoreClient.parsePrivActionBody("{\"error\":\"denied\"}").ok()
                && SettingsCoreClient.parsePrivActionBody("{\"message\":\"ready\",\"state\":\"ok\"}").ok(),
            "R-121: SettingsCoreClient rejects ok:true+error and bare error on priv action");
        check(!SettingsProviderClient.parseSaveProviderBody("{\"ok\":true,\"error\":\"busy\"}", 200, "").ok()
                && !SettingsProviderClient.parseSaveSettingsBody("{\"ok\":true,\"error\":\"busy\"}", 200, "").ok()
                && !SettingsProviderClient.parseLogoutBody("{\"ok\":true,\"error\":\"busy\"}", 200, "").ok()
                && !SettingsProviderClient.parseModelsBody("{\"error\":\"bad provider\"}").ok()
                && !SettingsProviderClient.parseLoginStatusBody("{\"error\":\"gateway down\"}").ok()
                && SettingsProviderClient.parseLoginStatusBody(
                    "{\"loggedIn\":false,\"verificationRequired\":true,\"error\":\"verify\"}").ok(),
            "R-121: SettingsProviderClient rejects ok:true+error & bare error while preserving diagnostic login status");
    }

    // ── 6. UploadStaging Lifecycle & Caller Differences (R-128) ───────────

    private static void testUploadStagingLifecycleAndCallerDifferences() throws Exception {
        // 1. Default budgets preserve 56 MiB vs 64 MiB headroom, prefixes, max limits, and periodic space checks
        check("font_".equals(SettingsCoreClient.FONT_STAGE_BUDGET.prefix())
                && SettingsCoreClient.FONT_STAGE_BUDGET.maxBytes() == (40L << 20)
                && SettingsCoreClient.FONT_STAGE_BUDGET.headroomBytes() == (56L << 20)
                && SettingsCoreClient.FONT_STAGE_BUDGET.spaceCheckStepBytes() == 0L,
            "SettingsCoreClient font staging budget preserves 40 MiB max, 56 MiB headroom, and no mid-stream space check");
        check("imp_".equals(NativeDrawerClient.IMPORT_STAGE_BUDGET.prefix())
                && NativeDrawerClient.IMPORT_STAGE_BUDGET.headroomBytes() == (64L << 20)
                && NativeDrawerClient.IMPORT_STAGE_BUDGET.spaceCheckStepBytes() == (16L << 20),
            "NativeDrawerClient import staging budget preserves 64 MiB headroom and 16 MiB space-check step");
        check("skill_".equals(NativeExtClient.SKILL_STAGE_BUDGET.prefix())
                && NativeExtClient.SKILL_STAGE_BUDGET.maxBytes() == (64L << 20)
                && NativeExtClient.SKILL_STAGE_BUDGET.headroomBytes() == (64L << 20)
                && NativeExtClient.SKILL_STAGE_BUDGET.spaceCheckStepBytes() == (16L << 20),
            "NativeExtClient skill staging budget preserves 64 MiB max, 64 MiB headroom, and 16 MiB space-check step");

        File tmpRoot = Files.createTempDirectory("hachineo-upload-staging-").toFile();
        try {
            File spoolDir = new File(tmpRoot, "upload_tmp");
            check(spoolDir.mkdirs(), "create temp spoolDir");

            // 2. Prefix-scoped stale .part cleanup only deletes expired files matching caller prefix
            long nowMs = 1_700_000_000_000L;
            long oldMs = nowMs - (3L * 3600L * 1000L);
            File staleFont = new File(spoolDir, "font_old.part");
            File freshFont = new File(spoolDir, "font_fresh.part");
            File staleImp = new File(spoolDir, "imp_old.part");
            File staleSkill = new File(spoolDir, "skill_old.part");
            File staleHost = new File(spoolDir, "abcd1234.part");
            File nonPart = new File(spoolDir, "font_keep.txt");
            for (File f : List.of(staleFont, freshFont, staleImp, staleSkill, staleHost, nonPart)) {
                Files.writeString(f.toPath(), "x", StandardCharsets.UTF_8);
            }
            check(staleFont.setLastModified(oldMs)
                    && freshFont.setLastModified(nowMs - 60_000L)
                    && staleImp.setLastModified(oldMs)
                    && staleSkill.setLastModified(oldMs)
                    && staleHost.setLastModified(oldMs)
                    && nonPart.setLastModified(oldMs),
                "seed stale/fresh/sibling files in spoolDir");
            UploadStaging.cleanStaleParts(spoolDir, "font_", nowMs, UploadStaging.DEFAULT_STALE_AGE_MS);
            check(!staleFont.exists(), "stale font_*.part removed");
            check(freshFont.exists() && staleImp.exists() && staleSkill.exists()
                    && staleHost.exists() && nonPart.exists(),
                "fresh font, sibling prefixes, HostUpload uuid parts, and non-.part files preserved");
            for (File f : List.of(freshFont, staleImp, staleSkill, staleHost, nonPart)) {
                check(f.delete(), "clean fixture file " + f.getName());
            }

            // 3. Font upload success: temp file alive during send & cache handoff, deleted strictly after return
            byte[] fontPayload = "OTTO-font-bytes-test".getBytes(StandardCharsets.UTF_8);
            UploadStaging.Budget smallFontBudget = UploadStaging.Budget.of("font_", 64L, 1024L, 0L);
            UploadStaging.Env plentySpace = new UploadStaging.Env(d -> 1L << 30, () -> false, () -> nowMs);
            AtomicReference<File> stagedFontRef = new AtomicReference<>();
            AtomicBoolean fontFileAliveInCacheSink = new AtomicBoolean(false);
            AtomicReference<byte[]> cachedBytesRef = new AtomicReference<>();
            SettingsCoreClient.FontUploadResult fontOk = SettingsCoreClient.uploadFontFromSource(
                null, spoolDir, fontPayload.length,
                () -> new ByteArrayInputStream(fontPayload),
                (part, total) -> {
                    stagedFontRef.set(part);
                    check(part.isFile() && part.getName().startsWith("font_") && total == fontPayload.length,
                        "font staged file exists with exact size during send");
                    check(Arrays.equals(Files.readAllBytes(part.toPath()), fontPayload),
                        "font staged file content matches payload");
                    return new DevBridgeClient.FetchResult(true, 200,
                        "{\"ok\":true,\"dup\":false,\"font\":{\"id\":\"0123456789ab\",\"name\":\"Demo\",\"file\":\"d.otf\",\"fmt\":\"otf\",\"size\":20}}", "", "");
                },
                new SettingsCoreClient.FontCacheSink() {
                    @Override public boolean onFontUploaded(Context ctx, String id, byte[] rawBytes) {
                        File f = stagedFontRef.get();
                        fontFileAliveInCacheSink.set(f != null && f.exists());
                        cachedBytesRef.set(rawBytes);
                        return true;
                    }
                    @Override public void onFontDeleted(Context ctx, String id) {}
                },
                smallFontBudget, plentySpace);
            check(fontOk.ok() && fontOk.cachedLocally() && fontFileAliveInCacheSink.get()
                    && Arrays.equals(cachedBytesRef.get(), fontPayload),
                "font upload hands off staged bytes to cacheSink before stage cleanup");
            check(stagedFontRef.get() != null && !stagedFontRef.get().exists() && countParts(spoolDir) == 0,
                "font staged .part deleted after successful upload & cache handoff");

            // 4. Session ZIP import & skill import success: single-pass SHA-256 + strict cleanup
            byte[] zipPayload = "PK\003\004demo-session-archive".getBytes(StandardCharsets.UTF_8);
            String expectedZipSha = sha256Hex(zipPayload);
            UploadStaging.Budget smallImpBudget = UploadStaging.Budget.of("imp_", 128L, 1024L, 16L);
            AtomicReference<File> stagedImpRef = new AtomicReference<>();
            SessionsPageLogic.ImportResult impOk = NativeDrawerClient.importSessionsZipFromSource(
                spoolDir, () -> new ByteArrayInputStream(zipPayload),
                (part, shaHex, total, buf) -> {
                    stagedImpRef.set(part);
                    check(part.isFile() && part.getName().startsWith("imp_") && total == zipPayload.length,
                        "import staged file exists with exact size during send");
                    check(expectedZipSha.equals(shaHex), "import computes single-pass SHA-256 while spooling");
                    return new SessionsPageLogic.ImportResult(true, List.of("s1"), List.of(), false, "");
                },
                smallImpBudget, plentySpace);
            check(impOk.ok() && List.of("s1").equals(impOk.imported()), "session ZIP import succeeds");
            check(stagedImpRef.get() != null && !stagedImpRef.get().exists() && countParts(spoolDir) == 0,
                "session ZIP staged .part deleted on success");

            byte[] skillPayload = "---\nname: demo-skill\n---\nbody".getBytes(StandardCharsets.UTF_8);
            String expectedSkillSha = sha256Hex(skillPayload);
            UploadStaging.Budget smallSkillBudget = UploadStaging.Budget.of("skill_", 128L, 1024L, 16L);
            AtomicReference<File> stagedSkillRef = new AtomicReference<>();
            NativeExtClient.SkillImportOutcome skillOk = NativeExtClient.importSkillFromSource(
                spoolDir, "SKILL.md", skillPayload.length,
                () -> new ByteArrayInputStream(skillPayload),
                (part, fileName, shaHex, total, buf) -> {
                    stagedSkillRef.set(part);
                    check(part.isFile() && part.getName().startsWith("skill_")
                            && "SKILL.md".equals(fileName) && total == skillPayload.length,
                        "skill staged file exists with exact size during send");
                    check(expectedSkillSha.equals(shaHex), "skill import computes single-pass SHA-256 while spooling");
                    return new NativeExtClient.SkillImportOutcome(true, fileName, List.of("demo-skill"), List.of(), "");
                },
                smallSkillBudget, plentySpace);
            check(skillOk.ok() && List.of("demo-skill").equals(skillOk.dirs()), "skill import succeeds");
            check(stagedSkillRef.get() != null && !stagedSkillRef.get().exists() && countParts(spoolDir) == 0,
                "skill staged .part deleted on success");

            // 5. Oversize (hinted pre-check & streaming mid-read) maps caller error & cleans up .part
            AtomicInteger openedCount = new AtomicInteger(0);
            AtomicInteger sentCount = new AtomicInteger(0);
            SettingsCoreClient.FontUploadResult fontHintBig = SettingsCoreClient.uploadFontFromSource(
                null, spoolDir, 65L,
                () -> { openedCount.incrementAndGet(); return new ByteArrayInputStream(new byte[65]); },
                (p, t) -> { sentCount.incrementAndGet(); return new DevBridgeClient.FetchResult(true, 200, "{}", "", ""); },
                null, smallFontBudget, plentySpace);
            check(!fontHintBig.ok() && fontHintBig.error().contains("40 MB")
                    && openedCount.get() == 0 && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "font hinted oversize rejects before opening source and leaves 0 temp files");

            SettingsCoreClient.FontUploadResult fontStreamBig = SettingsCoreClient.uploadFontFromSource(
                null, spoolDir, -1L,
                () -> chunkedStream(new byte[30], new byte[40]),
                (p, t) -> { sentCount.incrementAndGet(); return new DevBridgeClient.FetchResult(true, 200, "{}", "", ""); },
                null, smallFontBudget, plentySpace);
            check(!fontStreamBig.ok() && fontStreamBig.error().contains("40 MB")
                    && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "font streaming oversize deletes partial .part and skips send");

            SessionsPageLogic.ImportResult impStreamBig = NativeDrawerClient.importSessionsZipFromSource(
                spoolDir, () -> chunkedStream(new byte[80], new byte[80]),
                (p, s, t, b) -> { sentCount.incrementAndGet(); return new SessionsPageLogic.ImportResult(true, List.of(), List.of(), false, ""); },
                smallImpBudget, plentySpace);
            check(!impStreamBig.ok() && impStreamBig.error().contains("4 GB")
                    && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "drawer import streaming oversize maps 4 GB error, deletes .part, skips send");

            NativeExtClient.SkillImportOutcome skillHintBig = NativeExtClient.importSkillFromSource(
                spoolDir, "big.zip", 129L,
                () -> { openedCount.incrementAndGet(); return new ByteArrayInputStream(new byte[129]); },
                (p, n, s, t, b) -> { sentCount.incrementAndGet(); return new NativeExtClient.SkillImportOutcome(true, n, List.of(), List.of(), ""); },
                smallSkillBudget, plentySpace);
            check(!skillHintBig.ok() && skillHintBig.error().contains("64 MB")
                    && openedCount.get() == 0 && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "skill hinted oversize rejects before opening source and leaves 0 temp files");

            NativeExtClient.SkillImportOutcome skillStreamBig = NativeExtClient.importSkillFromSource(
                spoolDir, "big.zip", -1L,
                () -> chunkedStream(new byte[80], new byte[80]),
                (p, n, s, t, b) -> { sentCount.incrementAndGet(); return new NativeExtClient.SkillImportOutcome(true, n, List.of(), List.of(), ""); },
                smallSkillBudget, plentySpace);
            check(!skillStreamBig.ok() && skillStreamBig.error().contains("64 MB")
                    && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "skill streaming oversize maps 64 MB error, deletes .part, skips send");

            // 6. Cancellation & thread interruption (pre-open, mid-read, post-spool) strictly delete .part
            AtomicBoolean cancelFlag = new AtomicBoolean(true);
            UploadStaging.Env cancelledEnv = new UploadStaging.Env(d -> 1L << 30, cancelFlag::get, () -> nowMs);
            SettingsCoreClient.FontUploadResult fontPreCancel = SettingsCoreClient.uploadFontFromSource(
                null, spoolDir, -1L,
                () -> { openedCount.incrementAndGet(); return new ByteArrayInputStream(fontPayload); },
                (p, t) -> { sentCount.incrementAndGet(); return new DevBridgeClient.FetchResult(true, 200, "{}", "", ""); },
                null, smallFontBudget, cancelledEnv);
            check(!fontPreCancel.ok() && openedCount.get() == 0 && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "pre-open cancellation creates 0 files and skips source/send");

            cancelFlag.set(false);
            AtomicInteger readsBeforeCancel = new AtomicInteger(0);
            InputStream cancellingStream = new InputStream() {
                @Override public int read() { return -1; }
                @Override public int read(byte[] b, int off, int len) {
                    int step = readsBeforeCancel.incrementAndGet();
                    if (step == 1) { b[off] = 1; b[off + 1] = 2; return 2; }
                    if (step == 2) { cancelFlag.set(true); b[off] = 3; return 1; }
                    return -1;
                }
            };
            SessionsPageLogic.ImportResult impMidCancel = NativeDrawerClient.importSessionsZipFromSource(
                spoolDir, () -> cancellingStream,
                (p, s, t, b) -> { sentCount.incrementAndGet(); return new SessionsPageLogic.ImportResult(true, List.of(), List.of(), false, ""); },
                smallImpBudget, cancelledEnv);
            check(!impMidCancel.ok() && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "mid-stream cancellation deletes partial .part and skips send");

            // Thread interrupt during skill spooling: cleans up .part and preserves thread interrupt flag
            AtomicInteger intReads = new AtomicInteger(0);
            InputStream interruptingStream = new InputStream() {
                @Override public int read() { return -1; }
                @Override public int read(byte[] b, int off, int len) {
                    int step = intReads.incrementAndGet();
                    if (step == 1) { b[off] = 9; return 1; }
                    if (step == 2) { Thread.currentThread().interrupt(); b[off] = 8; return 1; }
                    return -1;
                }
            };
            NativeExtClient.SkillImportOutcome skillInterrupted = NativeExtClient.importSkillFromSource(
                spoolDir, "int.zip", -1L, () -> interruptingStream,
                (p, n, s, t, b) -> { sentCount.incrementAndGet(); return new NativeExtClient.SkillImportOutcome(true, n, List.of(), List.of(), ""); },
                smallSkillBudget, plentySpace);
            boolean wasInterrupted = Thread.interrupted(); // clear interrupt flag for remaining tests
            check(!skillInterrupted.ok() && wasInterrupted && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "thread interruption mid-stream preserves interrupt flag, deletes .part, skips send");

            // 7. Read failures (null stream, IOException mid-read, 0-byte empty, sender failure) all delete .part
            SettingsCoreClient.FontUploadResult fontNullIn = SettingsCoreClient.uploadFontFromSource(
                null, spoolDir, -1L, () -> null,
                (p, t) -> { sentCount.incrementAndGet(); return new DevBridgeClient.FetchResult(true, 200, "{}", "", ""); },
                null, smallFontBudget, plentySpace);
            check(!fontNullIn.ok() && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "null InputStream fails cleanly with 0 leftover .part files");

            InputStream failingReadStream = new InputStream() {
                private int count;
                @Override public int read() { return -1; }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (count++ == 0) { b[off] = 7; b[off + 1] = 8; return 2; }
                    throw new IOException("simulated disk read error");
                }
            };
            SessionsPageLogic.ImportResult impReadFail = NativeDrawerClient.importSessionsZipFromSource(
                spoolDir, () -> failingReadStream,
                (p, s, t, b) -> { sentCount.incrementAndGet(); return new SessionsPageLogic.ImportResult(true, List.of(), List.of(), false, ""); },
                smallImpBudget, plentySpace);
            check(!impReadFail.ok() && impReadFail.error().contains("simulated disk read error")
                    && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "mid-stream IOException deletes partial .part and surfaces read error");

            NativeExtClient.SkillImportOutcome skillSendFail = NativeExtClient.importSkillFromSource(
                spoolDir, "err.zip", -1L, () -> new ByteArrayInputStream(skillPayload),
                (p, n, s, t, b) -> { throw new IOException("gateway reset"); },
                smallSkillBudget, plentySpace);
            check(!skillSendFail.ok() && skillSendFail.error().contains("gateway reset") && countParts(spoolDir) == 0,
                "sender IOException deletes staged .part");

            // Empty 0-byte source preserves caller-specific empty messages and deletes 0-byte .part
            SettingsCoreClient.FontUploadResult fontEmpty = SettingsCoreClient.uploadFontFromSource(
                null, spoolDir, 0L, () -> new ByteArrayInputStream(new byte[0]),
                (p, t) -> { sentCount.incrementAndGet(); return new DevBridgeClient.FetchResult(true, 200, "{}", "", ""); },
                null, smallFontBudget, plentySpace);
            SessionsPageLogic.ImportResult impEmpty = NativeDrawerClient.importSessionsZipFromSource(
                spoolDir, () -> new ByteArrayInputStream(new byte[0]),
                (p, s, t, b) -> { sentCount.incrementAndGet(); return new SessionsPageLogic.ImportResult(true, List.of(), List.of(), false, ""); },
                smallImpBudget, plentySpace);
            NativeExtClient.SkillImportOutcome skillEmpty = NativeExtClient.importSkillFromSource(
                spoolDir, "empty.zip", 0L, () -> new ByteArrayInputStream(new byte[0]),
                (p, n, s, t, b) -> { sentCount.incrementAndGet(); return new NativeExtClient.SkillImportOutcome(true, n, List.of(), List.of(), ""); },
                smallSkillBudget, plentySpace);
            check(!fontEmpty.ok() && !impEmpty.ok() && !skillEmpty.ok()
                    && !fontEmpty.error().equals(impEmpty.error())
                    && !impEmpty.error().equals(skillEmpty.error())
                    && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "0-byte empty sources preserve distinct caller messages and delete .part files");

            // 8. Source-reading difference: mid-stream headroom re-check active for drawer/skill, absent for font
            AtomicInteger spaceCallsFont = new AtomicInteger(0);
            UploadStaging.Env dropSpaceAfterOpenFont = new UploadStaging.Env(
                d -> spaceCallsFont.incrementAndGet() == 1 ? 2048L : 10L, () -> false, () -> nowMs);
            SettingsCoreClient.FontUploadResult fontNoMidProbe = SettingsCoreClient.uploadFontFromSource(
                null, spoolDir, -1L, () -> chunkedStream(new byte[20], new byte[20]),
                (p, t) -> new DevBridgeClient.FetchResult(true, 200,
                    "{\"ok\":true,\"dup\":false,\"font\":{\"id\":\"fedcba987654\",\"name\":\"D2\",\"file\":\"d2.ttf\",\"fmt\":\"ttf\",\"size\":40}}", "", ""),
                null, smallFontBudget, dropSpaceAfterOpenFont);
            check(fontNoMidProbe.ok() && spaceCallsFont.get() == 1 && countParts(spoolDir) == 0,
                "font upload keeps single initial headroom check (no mid-stream re-probe) and cleans up");

            AtomicInteger spaceCallsImp = new AtomicInteger(0);
            UploadStaging.Env dropSpaceAfterOpenImp = new UploadStaging.Env(
                d -> spaceCallsImp.incrementAndGet() == 1 ? 2048L : 10L, () -> false, () -> nowMs);
            SessionsPageLogic.ImportResult impMidLowSpace = NativeDrawerClient.importSessionsZipFromSource(
                spoolDir, () -> chunkedStream(new byte[20], new byte[20]),
                (p, s, t, b) -> { sentCount.incrementAndGet(); return new SessionsPageLogic.ImportResult(true, List.of(), List.of(), false, ""); },
                smallImpBudget, dropSpaceAfterOpenImp);
            check(!impMidLowSpace.ok() && spaceCallsImp.get() >= 2 && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "drawer import re-probes headroom mid-stream, aborts on low space, and deletes .part");

            AtomicInteger spaceCallsSkill = new AtomicInteger(0);
            UploadStaging.Env dropSpaceAfterOpenSkill = new UploadStaging.Env(
                d -> spaceCallsSkill.incrementAndGet() == 1 ? 2048L : 10L, () -> false, () -> nowMs);
            NativeExtClient.SkillImportOutcome skillMidLowSpace = NativeExtClient.importSkillFromSource(
                spoolDir, "drop.zip", -1L, () -> chunkedStream(new byte[20], new byte[20]),
                (p, n, s, t, b) -> { sentCount.incrementAndGet(); return new NativeExtClient.SkillImportOutcome(true, n, List.of(), List.of(), ""); },
                smallSkillBudget, dropSpaceAfterOpenSkill);
            check(!skillMidLowSpace.ok() && spaceCallsSkill.get() >= 2 && sentCount.get() == 0 && countParts(spoolDir) == 0,
                "skill import re-probes headroom mid-stream, aborts on low space, and deletes .part");
        } finally {
            deleteTree(tmpRoot);
        }
    }

    private static InputStream chunkedStream(byte[]... chunks) {
        return new InputStream() {
            private int idx = 0;
            @Override public int read() { return -1; }
            @Override public int read(byte[] b, int off, int len) {
                if (idx >= chunks.length) return -1;
                byte[] cur = chunks[idx++];
                int n = Math.min(len, cur.length);
                System.arraycopy(cur, 0, b, off, n);
                return n;
            }
        };
    }

    private static int countParts(File dir) {
        File[] files = dir == null || !dir.isDirectory() ? null : dir.listFiles();
        if (files == null) return 0;
        int n = 0;
        for (File f : files) if (f != null && f.getName().endsWith(".part")) n++;
        return n;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] dig = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(dig.length * 2);
        for (byte x : dig) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return sb.toString();
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.isDirectory() ? f.listFiles() : null;
        if (children != null) for (File c : children) deleteTree(c);
        if (!f.delete()) { /* 忽略清理临时测试目录失败 */ }
    }

    private static void testR130DevkitVerifyRepairReceiptsAndSinglePrimaryPolicy() {
        // 1. Distinct request payloads: verify carries {full}, repair carries {}
        check(Map.of("full", true).equals(SettingsOpsClient.buildVerifyDevkitPayload(true))
                && Map.of("full", false).equals(SettingsOpsClient.buildVerifyDevkitPayload(false)),
            "R-130: buildVerifyDevkitPayload carries explicit full flag");
        check(SettingsOpsClient.buildRepairDevkitPayload().isEmpty(),
            "R-130: buildRepairDevkitPayload sends empty map (no spurious full flag)");

        // 2. Distinct verify vs repair HANDED receipts; completed MUST ALWAYS be false
        DevkitActionPolicy.ActionReceipt verifyHanded = SettingsOpsClient.parseDevkitActionBody(
            DevkitActionPolicy.ActionKind.VERIFY, "{\"ok\":true,\"message\":\"开始逐个核对（一两分钟）\"}");
        DevkitActionPolicy.ActionReceipt repairHanded = SettingsOpsClient.parseDevkitActionBody(
            DevkitActionPolicy.ActionKind.REPAIR, "{\"ok\":true,\"message\":\"开始下载 v1.2 用于修复\"}");
        check(verifyHanded.ok() && verifyHanded.isVerify() && !verifyHanded.isRepair()
                && verifyHanded.phase() == DevkitActionPolicy.ReceiptPhase.HANDED
                && verifyHanded.handed() && !verifyHanded.completed()
                && verifyHanded.shouldPoll() && !verifyHanded.canRetry(),
            "R-130: verify ok=true is HANDED (not completed) and triggers poll");
        check(repairHanded.ok() && repairHanded.isRepair() && !repairHanded.isVerify()
                && repairHanded.phase() == DevkitActionPolicy.ReceiptPhase.HANDED
                && repairHanded.handed() && !repairHanded.completed()
                && repairHanded.shouldPoll() && !repairHanded.canRetry(),
            "R-130: repair ok=true is HANDED (not completed) and triggers poll");
        check(!verifyHanded.equals(repairHanded), "R-130: verify and repair receipts remain distinct");

        // Record invariant: even direct construction with completed=true forces completed=false
        DevkitActionPolicy.ActionReceipt forced = new DevkitActionPolicy.ActionReceipt(
            DevkitActionPolicy.ActionKind.REPAIR, DevkitActionPolicy.ReceiptPhase.HANDED,
            true, true, true, "started", "");
        check(!forced.completed(), "R-130: ActionReceipt invariant forbids completed=true on async handoff");

        // 3. Already-running responses map to IN_PROGRESS (still handed, never completed)
        DevkitActionPolicy.ActionReceipt busyZh = SettingsOpsClient.parseDevkitActionBody(
            DevkitActionPolicy.ActionKind.VERIFY, "{\"ok\":true,\"message\":\"进行中\"}");
        DevkitActionPolicy.ActionReceipt busyEn = SettingsOpsClient.parseDevkitActionBody(
            DevkitActionPolicy.ActionKind.REPAIR, "{\"ok\":true,\"message\":\"In progress\"}");
        DevkitActionPolicy.ActionReceipt busyLocalized = SettingsOpsClient.parseDevkitActionBody(
            DevkitActionPolicy.ActionKind.VERIFY, "{\"ok\":true,\"message\":\"En cours\"}", 200, "", "En cours");
        DevkitActionPolicy.ActionReceipt busyFlag = SettingsOpsClient.parseDevkitActionBody(
            DevkitActionPolicy.ActionKind.REPAIR, "{\"ok\":true,\"inProgress\":true,\"message\":\"busy\"}");
        for (DevkitActionPolicy.ActionReceipt b : List.of(busyZh, busyEn, busyLocalized, busyFlag)) {
            check(b.ok() && b.inProgress() && b.handed() && !b.completed() && b.shouldPoll(),
                "R-130: in-progress response is IN_PROGRESS, handed, not completed");
        }

        // 4. Failure envelopes (ok:false, empty body, missing ok, error field, HTTP 500, malformed) -> FAILED & retryable
        for (String badBody : List.of("", "{}", "{\"ok\":false,\"message\":\"开发工具包还没装好\"}",
                "{\"ok\":true,\"error\":\"busy_lock\"}", "not-json")) {
            DevkitActionPolicy.ActionReceipt fv = SettingsOpsClient.parseDevkitActionBody(
                DevkitActionPolicy.ActionKind.VERIFY, badBody);
            DevkitActionPolicy.ActionReceipt fr = SettingsOpsClient.parseDevkitActionBody(
                DevkitActionPolicy.ActionKind.REPAIR, badBody);
            check(!fv.ok() && !fv.handed() && !fv.completed() && !fv.shouldPoll() && fv.canRetry()
                    && fv.phase() == DevkitActionPolicy.ReceiptPhase.FAILED && fv.isVerify(),
                "R-130: verify rejects bad envelope as FAILED & retryable: " + badBody);
            check(!fr.ok() && !fr.handed() && !fr.completed() && !fr.shouldPoll() && fr.canRetry()
                    && fr.phase() == DevkitActionPolicy.ReceiptPhase.FAILED && fr.isRepair(),
                "R-130: repair rejects bad envelope as FAILED & retryable: " + badBody);
        }
        DevkitActionPolicy.ActionReceipt http500 = SettingsOpsClient.parseDevkitActionBody(
            DevkitActionPolicy.ActionKind.REPAIR, "{\"ok\":true,\"message\":\"ignored\"}", 500, "HTTP 500", "");
        check(!http500.ok() && !http500.handed() && http500.canRetry(),
            "R-130: non-2xx HTTP status fails even when body says ok:true");

        // 5. Distinct non-completion fallback toast copy when server message/error is empty
        DevkitActionPolicy.ActionReceipt vEmpty = SettingsOpsClient.parseDevkitActionBody(
            DevkitActionPolicy.ActionKind.VERIFY, "{\"ok\":true}");
        DevkitActionPolicy.ActionReceipt rEmpty = SettingsOpsClient.parseDevkitActionBody(
            DevkitActionPolicy.ActionKind.REPAIR, "{\"ok\":true}");
        String vToast = DevkitActionPolicy.formatReceiptToast(vEmpty, s -> s);
        String rToast = DevkitActionPolicy.formatReceiptToast(rEmpty, s -> s);
        check(!vToast.equals(rToast) && !vToast.contains("完成") && !rToast.contains("完成"),
            "R-130: empty-message verify & repair handoff toasts are distinct and never say 完成");
        String vFailToast = DevkitActionPolicy.formatReceiptToast(
            new DevkitActionPolicy.ActionReceipt(DevkitActionPolicy.ActionKind.VERIFY,
                DevkitActionPolicy.ReceiptPhase.FAILED, false, false, false, "", ""), s -> s);
        String rFailToast = DevkitActionPolicy.formatReceiptToast(
            new DevkitActionPolicy.ActionReceipt(DevkitActionPolicy.ActionKind.REPAIR,
                DevkitActionPolicy.ReceiptPhase.FAILED, false, false, false, "", ""), s -> s);
        check(!vFailToast.equals(rFailToast) && !vFailToast.isEmpty() && !rFailToast.isEmpty(),
            "R-130: empty-error verify & repair failure toasts are distinct");

        // 6. Per-state single primary entry & zero duplicate verify/repair buttons across all states
        SettingsOpsModels.UpdateItem missing = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "", "v2", "missing", "", 0, 0);
        SettingsOpsModels.UpdateItem ready = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "v1", "v2", "ready", "", 0, 0);
        SettingsOpsModels.UpdateItem available = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "v1", "v2", "available", "", 0, 0);
        SettingsOpsModels.UpdateItem uptodate = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "v1", "v1", "uptodate", "", 0, 0);
        SettingsOpsModels.UpdateItem unknownInstalled = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "v1", "", "unknown", "", 0, 0);
        SettingsOpsModels.UpdateItem unknownMissing = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "", "", "unknown", "", 0, 0);
        SettingsOpsModels.UpdateItem damaged = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "v1", "", "damaged", "缺 1 个文件", 0, 0);
        SettingsOpsModels.UpdateItem verifying = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "v1", "", "verifying", "", 50, 100);
        SettingsOpsModels.UpdateItem downloading = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "v1", "v2", "downloading", "", 1024, 2048);
        SettingsOpsModels.UpdateItem installing = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "v1", "v2", "installing", "", 80, 100);
        SettingsOpsModels.UpdateItem errNoLatest = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "v1", "", "error", "校验失败", 0, 0);
        SettingsOpsModels.UpdateItem errWithLatest = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "v1", "v2", "error", "下载失败", 0, 0);
        SettingsOpsModels.UpdateItem errUninstalled = new SettingsOpsModels.UpdateItem("devkit", "开发工具包", "", "", "error", "修复失败", 0, 0);
        SettingsOpsModels.UpdateVerify verifyBad = new SettingsOpsModels.UpdateVerify(true, 10, 2, 0, true, 1L, List.of("bin/a"));

        DevkitActionPolicy.ActionPlan pNull = DevkitActionPolicy.resolveActions(null, null, null, false);
        check(!pNull.hasPrimary() && !pNull.hasSecondary(), "R-130: null devkit exposes no actions");

        for (SettingsOpsModels.UpdateItem busyIt : List.of(verifying, downloading, installing)) {
            DevkitActionPolicy.ActionPlan bp = DevkitActionPolicy.resolveActions(busyIt, null, null, false);
            check(!bp.hasPrimary() && !bp.hasSecondary(), "R-130: busy state " + busyIt.state() + " exposes zero actions");
        }
        DevkitActionPolicy.ActionPlan pMissing = DevkitActionPolicy.resolveActions(missing, null, null, false);
        check(pMissing.primaryKind() == DevkitActionPolicy.SlotKind.APPLY_UPDATE && "安装".equals(pMissing.primaryLabelKey())
                && !pMissing.hasSecondary(), "R-130: missing exposes single APPLY_UPDATE primary and no verify/repair");
        DevkitActionPolicy.ActionPlan pReady = DevkitActionPolicy.resolveActions(ready, null, null, false);
        check(pReady.primaryKind() == DevkitActionPolicy.SlotKind.APPLY_UPDATE && "安装".equals(pReady.primaryLabelKey())
                && !pReady.hasSecondary(), "R-130: ready exposes single APPLY_UPDATE primary");
        DevkitActionPolicy.ActionPlan pAvail = DevkitActionPolicy.resolveActions(available, null, null, false);
        check(pAvail.primaryKind() == DevkitActionPolicy.SlotKind.APPLY_UPDATE && "下载并安装".equals(pAvail.primaryLabelKey())
                && !pAvail.hasSecondary(), "R-130: available exposes single APPLY_UPDATE primary");
        DevkitActionPolicy.ActionPlan pUp = DevkitActionPolicy.resolveActions(uptodate, null, null, false);
        check(pUp.primaryKind() == DevkitActionPolicy.SlotKind.VERIFY && "完整校验".equals(pUp.primaryLabelKey())
                && pUp.secondaryKind() == DevkitActionPolicy.SlotKind.REPAIR && pUp.primaryKind() != pUp.secondaryKind(),
            "R-130: uptodate exposes VERIFY primary and non-duplicate REPAIR secondary");
        DevkitActionPolicy.ActionPlan pUnkInst = DevkitActionPolicy.resolveActions(unknownInstalled, null, null, false);
        check(pUnkInst.primaryKind() == DevkitActionPolicy.SlotKind.VERIFY && pUnkInst.secondaryKind() == DevkitActionPolicy.SlotKind.REPAIR,
            "R-130: unknown (installed) exposes VERIFY primary");
        DevkitActionPolicy.ActionPlan pUnkMiss = DevkitActionPolicy.resolveActions(unknownMissing, null, null, false);
        check(!pUnkMiss.hasPrimary() && !pUnkMiss.hasSecondary(),
            "R-130: unknown (not installed) exposes no verify/repair");
        DevkitActionPolicy.ActionPlan pDmg = DevkitActionPolicy.resolveActions(damaged, verifyBad, null, false);
        check(pDmg.primaryKind() == DevkitActionPolicy.SlotKind.REPAIR && "修复".equals(pDmg.primaryLabelKey())
                && pDmg.secondaryKind() == DevkitActionPolicy.SlotKind.VERIFY && pDmg.primaryKind() != pDmg.secondaryKind(),
            "R-130: damaged promotes REPAIR as single primary with non-duplicate VERIFY secondary");
        DevkitActionPolicy.ActionPlan pErrRepairFail = DevkitActionPolicy.resolveActions(
            errNoLatest, null, DevkitActionPolicy.ActionKind.REPAIR, false);
        check(pErrRepairFail.primaryKind() == DevkitActionPolicy.SlotKind.REPAIR && "重试".equals(pErrRepairFail.primaryLabelKey()),
            "R-130: error after failed repair promotes REPAIR retry as primary");
        DevkitActionPolicy.ActionPlan pErrVerifyFail = DevkitActionPolicy.resolveActions(
            errNoLatest, null, DevkitActionPolicy.ActionKind.VERIFY, false);
        check(pErrVerifyFail.primaryKind() == DevkitActionPolicy.SlotKind.VERIFY && "重试".equals(pErrVerifyFail.primaryLabelKey()),
            "R-130: error after failed verify promotes VERIFY retry as primary");
        DevkitActionPolicy.ActionPlan pErrLatest = DevkitActionPolicy.resolveActions(errWithLatest, null, null, false);
        check(pErrLatest.primaryKind() == DevkitActionPolicy.SlotKind.APPLY_UPDATE && "重试".equals(pErrLatest.primaryLabelKey()),
            "R-130: error with latest promotes APPLY_UPDATE retry as primary");
        DevkitActionPolicy.ActionPlan pErrVerifyBad = DevkitActionPolicy.resolveActions(errNoLatest, verifyBad, null, false);
        check(pErrVerifyBad.primaryKind() == DevkitActionPolicy.SlotKind.REPAIR && "修复".equals(pErrVerifyBad.primaryLabelKey()),
            "R-130: error with verify problems promotes REPAIR as primary");
        DevkitActionPolicy.ActionPlan pErrUninst = DevkitActionPolicy.resolveActions(errUninstalled, null, null, false);
        check(pErrUninst.primaryKind() == DevkitActionPolicy.SlotKind.REPAIR && !pErrUninst.hasSecondary(),
            "R-130: uninstalled error state still offers single REPAIR recovery");
        DevkitActionPolicy.ActionPlan pInFlight = DevkitActionPolicy.resolveActions(uptodate, null, null, true);
        check(!pInFlight.primaryEnabled() && !pInFlight.secondaryEnabled(),
            "R-130: actionBusy disables both primary and secondary consistently");

        // 7. ActionController lifecycle: cancel confirm, handoff, failure->retry, executor reject, recovery
        DevkitActionPolicy.ActionController ctrl = new DevkitActionPolicy.ActionController();
        // Cancel repair confirm leaves controller idle and ready
        check(ctrl.openRepairConfirm(damaged) && ctrl.isRepairConfirmPending() && !ctrl.isBusy(),
            "R-130: openRepairConfirm enters confirm state without marking busy");
        ctrl.cancelRepairConfirm();
        check(!ctrl.isRepairConfirmPending() && !ctrl.isBusy() && ctrl.planFor(damaged, verifyBad).primaryEnabled(),
            "R-130: cancelRepairConfirm keeps actions enabled and sends no request");

        // Confirm repair -> fails -> retryable with REPAIR primary -> retry succeeds (HANDED) -> recovers on uptodate
        check(ctrl.openRepairConfirm(damaged) && ctrl.confirmRepair(damaged) && ctrl.isBusy()
                && ctrl.inFlight() == DevkitActionPolicy.ActionKind.REPAIR,
            "R-130: confirmRepair starts REPAIR in-flight");
        check(!ctrl.beginVerify(damaged), "R-130: concurrent verify blocked while repair is in-flight");
        DevkitActionPolicy.ActionReceipt repFail = DevkitActionPolicy.failedReceipt(
            DevkitActionPolicy.ActionKind.REPAIR, "修复没开始：offline");
        DevkitActionPolicy.ReceiptTransition failTr = ctrl.finishAction(
            DevkitActionPolicy.ActionKind.REPAIR, repFail, errNoLatest);
        check(!failTr.handed() && !failTr.mutated() && failTr.retryable() && failTr.rebuildErrorRow()
                && !ctrl.isBusy() && ctrl.lastFailed() == DevkitActionPolicy.ActionKind.REPAIR
                && ctrl.planFor(errNoLatest, null).primaryKind() == DevkitActionPolicy.SlotKind.REPAIR
                && "重试".equals(ctrl.planFor(errNoLatest, null).primaryLabelKey()),
            "R-130: failed repair unlocks retry, records failed kind, and rebuilds error row");

        // Retry after failure succeeds with HANDED (never completed)
        check(ctrl.openRepairConfirm(errNoLatest) && ctrl.confirmRepair(errNoLatest), "R-130: retry repair accepted");
        DevkitActionPolicy.ReceiptTransition okTr = ctrl.finishAction(
            DevkitActionPolicy.ActionKind.REPAIR, repairHanded, errNoLatest);
        check(okTr.handed() && okTr.shouldPoll() && okTr.mutated() && !okTr.retryable()
                && !ctrl.isBusy() && ctrl.lastFailed() == null,
            "R-130: handed repair clears lastFailed and arms polling");

        // Executor rejection unlocks retry
        check(ctrl.beginVerify(uptodate) && ctrl.isBusy(), "R-130: beginVerify starts VERIFY");
        ctrl.abortRejected(DevkitActionPolicy.ActionKind.VERIFY);
        check(!ctrl.isBusy() && ctrl.lastFailed() == DevkitActionPolicy.ActionKind.VERIFY,
            "R-130: abortRejected clears busy and records failed kind for retry");

        // Recovery on status update clears lastFailed
        ctrl.onStatusObserved(uptodate);
        check(ctrl.lastFailed() == null && !ctrl.beginVerify(verifying),
            "R-130: observing healthy status clears lastFailed; busy status blocks new verify");

        // 8. Stage detail & state pill helpers
        check("1.0 KB / 2.0 KB · 50%".equals(DevkitActionPolicy.stageDetail(downloading))
                && "50%".equals(DevkitActionPolicy.stageDetail(verifying))
                && "err".equals(DevkitActionPolicy.statePillKind("damaged"))
                && "ok".equals(DevkitActionPolicy.statePillKind("uptodate"))
                && "已损坏".equals(DevkitActionPolicy.stateLabelKey("damaged")),
            "R-130: stageDetail, statePillKind, stateLabelKey helpers work accurately");
    }
}
