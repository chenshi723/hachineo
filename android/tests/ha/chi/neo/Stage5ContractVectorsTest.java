package ha.chi.neo;

import ha.chi.neo.ui.model.MiniJson;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Stage 5 S0: Cross-end contract vector verifier (pure JVM, Tier-1).
 * Reads the exact same 6 JSON fixtures under gateway/tests/fixtures/stage5-contracts/
 * and protocol-v3.json as gateway/tests/stage5-contract-vectors.test.mjs and enforces
 * identical acceptance and deterministic rejection codes (ERR_MISSING_FIELD, ERR_UNKNOWN_VERSION, ERR_CORRUPTED_INPUT).
 */
public final class Stage5ContractVectorsTest {
    private static final Pattern HEX64_RE = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern HEX40_RE = Pattern.compile("^[0-9a-f]{40}$");
    private static final Pattern BASE64_RE = Pattern.compile("^[A-Za-z0-9+/=]{64,}$");
    private static final Pattern SAFE_TOKEN_RE = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final Pattern ISO_UTC_RE = Pattern.compile(
        "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?(?:Z|[+-]\\d{2}:\\d{2})$"
    );

    private static final Set<String> VALID_ENGINES = Set.of("codex", "agy");
    private static final Set<String> VALID_GEN_SOURCES = Set.of("generation", "legacy", "override", "none");
    private static final Set<String> VALID_VERIFY_LEVELS = Set.of("full", "quick");
    private static final Set<String> VALID_VERIFY_STATES = Set.of("ok", "damaged", "incompatible", "unverified", "missing");
    private static final Set<String> VALID_GUARD_STATES = Set.of("uptodate", "damaged", "error", "unknown");
    private static final Set<String> VALID_REMOTE_STATUSES = Set.of(
        "unknown",
        "verified",
        "update_available",
        "network_error",
        "timeout",
        "rate_limit",
        "invalid_manifest",
        "no_release"
    );
    private static final Set<String> VALID_ERROR_KINDS = Set.of(
        "",
        "network",
        "timeout",
        "rate_limit",
        "invalid_manifest",
        "signature_invalid",
        "no_release",
        "http_error"
    );
    private static final Set<String> VALID_PROFILES = Set.of("offline", "candidate", "release-check");
    private static final Set<String> VALID_CODE_VERDICTS = Set.of("PASS", "FAIL", "PENDING");
    private static final Set<String> VALID_RELEASE_VERDICTS = Set.of("ADMITTED", "BLOCKED", "FAIL");
    private static final Set<String> VALID_CHECK_STATUSES = Set.of("PASS", "FAIL", "BLOCKED", "NOT_RUN", "N_A");
    private static final Set<String> DEVICE_CAPABILITY_OWNERS_EXTRA = Set.of(
        "device_status", "notify", "open", "share_file", "app_list",
        "screen_type", "screen_key", "clipboard_read", "clipboard_write"
    );

    private static final List<String> CONTRACT_FILES = List.of(
        "release-manifest.json",
        "install-generation.json",
        "repair-state.json",
        "update-check.json",
        "device-handshake.json",
        "gate-result.json"
    );

    private static final List<String> REQUIRED_KINDS = List.of(
        "success",
        "missing_field",
        "unknown_version",
        "corrupted_input"
    );

    private static Set<String> knownDeviceFeatures = Set.of();
    private static Set<String> requiredHostPackages = Set.of("ha.chi.neo", "ha.chi.codnexture");
    private static int passed = 0;

    private record ValidationResult(boolean valid, String errorCode, String detail) {
        static ValidationResult ok() {
            return new ValidationResult(true, "", "");
        }

        static ValidationResult fail(String code, String detail) {
            return new ValidationResult(false, code, detail);
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path fixturesDir = repoRoot.resolve("gateway/tests/fixtures/stage5-contracts");
        check(Files.isDirectory(fixturesDir), "stage5-contracts directory exists: " + fixturesDir);
        loadProtocolV3Ssot(repoRoot.resolve("tools/droidhand/tests/contracts/protocol-v3.json"));

        int totalVectors = 0;
        for (String file : CONTRACT_FILES) {
            Path p = fixturesDir.resolve(file);
            check(Files.isRegularFile(p), "fixture exists: " + file);
            Map<String, Object> doc = MiniJson.asObj(MiniJson.parse(Files.readString(p, StandardCharsets.UTF_8)));
            check(MiniJson.numInt(doc, "schemaVersion", -1) == 1, file + ": schemaVersion == 1");
            String contractId = MiniJson.str(doc, "contractId", "");
            check(!contractId.isEmpty(), file + ": non-empty contractId");

            List<Object> vectors = MiniJson.asArr(doc.get("vectors"));
            check(vectors.size() >= 4, file + ": at least 4 vectors");

            Set<String> seenKinds = new HashSet<>();
            Set<String> seenIds = new HashSet<>();
            for (Object rawVec : vectors) {
                Map<String, Object> vec = MiniJson.asObj(rawVec);
                String id = MiniJson.str(vec, "id", "");
                String kind = MiniJson.str(vec, "kind", "");
                check(!id.isEmpty() && seenIds.add(id), file + ": unique vector id " + id);
                seenKinds.add(kind);

                boolean expectedValid = MiniJson.bool(vec, "expectedValid", false);
                String expectedErrorCode = MiniJson.str(vec, "expectedErrorCode", "");

                ValidationResult res = validateContractVector(contractId, vec);
                check(
                    res.valid() == expectedValid,
                    file + "/" + id + ": expected valid=" + expectedValid + ", got " + res
                );
                check(
                    res.errorCode().equals(expectedErrorCode),
                    file + "/" + id + ": expected errorCode=" + expectedErrorCode + ", got " + res
                );
                totalVectors++;
            }
            for (String reqKind : REQUIRED_KINDS) {
                check(seenKinds.contains(reqKind), file + ": contains required kind " + reqKind);
            }
        }

        check(totalVectors == 40, "expected 40 total vectors across 6 contracts, got " + totalVectors);
        System.out.println("PASS Stage5ContractVectorsTest (" + passed + " assertions, " + totalVectors + " vectors verified across 6 contracts)");
    }

    private static void loadProtocolV3Ssot(Path protocolPath) throws Exception {
        check(Files.isRegularFile(protocolPath), "protocol-v3.json exists");
        Map<String, Object> proto = MiniJson.asObj(MiniJson.parse(Files.readString(protocolPath, StandardCharsets.UTF_8)));
        Set<String> feats = new HashSet<>(DEVICE_CAPABILITY_OWNERS_EXTRA);
        Map<String, Object> hs = MiniJson.asObj(proto.get("handshake"));
        Map<String, Object> hsFeats = MiniJson.asObj(hs.get("features"));
        feats.addAll(hsFeats.keySet());
        knownDeviceFeatures = Set.copyOf(feats);

        Map<String, Object> sec = MiniJson.asObj(proto.get("security"));
        Set<String> hosts = new HashSet<>();
        for (Object h : MiniJson.asArr(sec.get("host_packages"))) {
            if (h instanceof String s && !s.isEmpty()) hosts.add(s);
        }
        requiredHostPackages = Set.copyOf(hosts);
    }

    private static Path resolveRepoRoot() {
        String prop = System.getProperty("repo.root", "");
        if (!prop.isEmpty()) return Path.of(prop);
        Path cwd = Path.of("").toAbsolutePath();
        if (Files.isDirectory(cwd.resolve("gateway/tests/fixtures/stage5-contracts"))) return cwd;
        throw new AssertionError("Cannot locate repo root (pass -Drepo.root=...)");
    }

    private static boolean hasKey(Map<String, Object> m, String key) {
        return m != null && m.containsKey(key) && m.get(key) != null;
    }

    private static boolean isNonEmptyStr(Object v) {
        return v instanceof String s && !s.isEmpty();
    }

    private static boolean isBool(Map<String, Object> m, String key) {
        return m.get(key) instanceof Boolean;
    }

    private static boolean isSafeSingleSegment(String s) {
        if (s == null || s.isEmpty()) return false;
        if (s.equals(".") || s.equals("..") || s.contains("/") || s.contains("\\") || s.indexOf('\0') >= 0) {
            return false;
        }
        return SAFE_TOKEN_RE.matcher(s).matches();
    }

    private static boolean isSafeRelPath(String s) {
        if (s == null || s.isEmpty()) return false;
        if (s.startsWith("/") || s.contains("\\") || s.indexOf('\0') >= 0 || s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0) {
            return false;
        }
        String[] parts = s.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parsePayload(Map<String, Object> vec) {
        boolean rawJson = MiniJson.bool(vec, "rawJson", false);
        Object raw = vec.get("input");
        if (rawJson) {
            if (!(raw instanceof String s)) return null;
            try {
                Object parsed = MiniJson.parse(s);
                return parsed instanceof Map<?, ?> ? (Map<String, Object>) parsed : null;
            } catch (RuntimeException ex) {
                return null;
            }
        }
        return raw instanceof Map<?, ?> ? (Map<String, Object>) raw : null;
    }

    private static ValidationResult checkVersionAndRequired(
        Map<String, Object> obj,
        int expectedSchemaVersion,
        String... requiredFields
    ) {
        if (!hasKey(obj, "schemaVersion")) {
            return ValidationResult.fail("ERR_MISSING_FIELD", "missing schemaVersion");
        }
        Integer sv = MiniJson.exactInt(obj, "schemaVersion");
        if (sv == null) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "schemaVersion not integer");
        }
        if (sv != expectedSchemaVersion) {
            return ValidationResult.fail("ERR_UNKNOWN_VERSION", "unsupported schemaVersion=" + sv);
        }
        for (String field : requiredFields) {
            if (!hasKey(obj, field)) {
                return ValidationResult.fail("ERR_MISSING_FIELD", "missing " + field);
            }
        }
        return null;
    }

    private static ValidationResult validateContractVector(String contractId, Map<String, Object> vec) {
        Map<String, Object> obj = parsePayload(vec);
        if (obj == null) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "malformed json or non-object payload");
        }
        return switch (contractId) {
            case "release-manifest" -> validateReleaseManifest(obj);
            case "install-generation" -> validateInstallGeneration(obj);
            case "repair-state" -> validateRepairState(obj);
            case "update-check" -> validateUpdateCheck(obj);
            case "device-handshake" -> validateDeviceHandshake(obj);
            case "gate-result" -> validateGateResult(obj);
            default -> ValidationResult.fail("ERR_CORRUPTED_INPUT", "unknown contractId=" + contractId);
        };
    }

    private static ValidationResult validateReleaseManifest(Map<String, Object> obj) {
        ValidationResult pre = checkVersionAndRequired(
            obj, 1,
            "engine", "target", "abi", "page_size_align", "version", "tag", "codex_version",
            "buildRevision", "upstreamCommit", "raw_filename", "asset", "url", "built_at",
            "sizeZst", "sizeBin", "sha256Zst", "sha256Bin", "noticesSha256", "signature"
        );
        if (pre != null) return pre;

        String engine = MiniJson.str(obj, "engine", null);
        if (engine == null || !VALID_ENGINES.contains(engine)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid engine");
        String target = MiniJson.str(obj, "target", null);
        if (!isNonEmptyStr(target) || !SAFE_TOKEN_RE.matcher(target).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid target");
        if (!"arm64-v8a".equals(MiniJson.str(obj, "abi", null))) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid abi");
        Integer align = MiniJson.exactInt(obj, "page_size_align");
        if (align == null || (align != 16384 && align != 65536)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid page_size_align");
        String version = MiniJson.str(obj, "version", null);
        if (!isNonEmptyStr(version) || !SAFE_TOKEN_RE.matcher(version).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid version");
        String tag = MiniJson.str(obj, "tag", null);
        if (!isNonEmptyStr(tag) || !SAFE_TOKEN_RE.matcher(tag).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid tag");
        if (!isNonEmptyStr(obj.get("codex_version"))) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid codex_version");
        String rev = MiniJson.str(obj, "buildRevision", null);
        if (!isNonEmptyStr(rev) || !SAFE_TOKEN_RE.matcher(rev).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid buildRevision");
        String commit = MiniJson.str(obj, "upstreamCommit", null);
        if (commit == null || !HEX40_RE.matcher(commit).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid upstreamCommit");
        if (!isSafeSingleSegment(MiniJson.str(obj, "raw_filename", null))) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid raw_filename");
        String asset = MiniJson.str(obj, "asset", null);
        if (!isSafeSingleSegment(asset) || !asset.endsWith(".zst")) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid asset");
        String url = MiniJson.str(obj, "url", null);
        if (url == null || !url.startsWith("https://") || url.matches(".*\\s.*")) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "url must use https");
        String builtAt = MiniJson.str(obj, "built_at", null);
        if (builtAt == null || !ISO_UTC_RE.matcher(builtAt).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid built_at");
        Long sizeZst = MiniJson.exactLong(obj, "sizeZst");
        Long sizeBin = MiniJson.exactLong(obj, "sizeBin");
        if (sizeZst == null || sizeZst <= 0 || sizeBin == null || sizeBin < sizeZst) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid sizes");
        }
        String shaZst = MiniJson.str(obj, "sha256Zst", null);
        String shaBin = MiniJson.str(obj, "sha256Bin", null);
        String shaNot = MiniJson.str(obj, "noticesSha256", null);
        if (shaZst == null || !HEX64_RE.matcher(shaZst).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid sha256Zst");
        if (shaBin == null || !HEX64_RE.matcher(shaBin).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid sha256Bin");
        if (shaNot == null || !HEX64_RE.matcher(shaNot).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid noticesSha256");
        String sig = MiniJson.str(obj, "signature", null);
        if (sig == null || !BASE64_RE.matcher(sig).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid signature");
        return ValidationResult.ok();
    }

    private static ValidationResult validateInstallGeneration(Map<String, Object> obj) {
        ValidationResult pre = checkVersionAndRequired(
            obj, 1,
            "engine", "source", "pointerFile", "generationId", "expectedDigest",
            "binaryRelPath", "manifestRelPath", "receiptRelPath", "noticesRelDir",
            "level", "state", "reason", "verifierRev", "compat"
        );
        if (pre != null) return pre;

        String engine = MiniJson.str(obj, "engine", null);
        if (engine == null || !VALID_ENGINES.contains(engine)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid engine");
        String src = MiniJson.str(obj, "source", null);
        if (src == null || !VALID_GEN_SOURCES.contains(src)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid source");
        if (!"current.path".equals(MiniJson.str(obj, "pointerFile", null))) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "pointerFile must be current.path");
        }
        String genId = MiniJson.str(obj, "generationId", null);
        if (genId == null || !HEX64_RE.matcher(genId).matches()) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid generationId");
        }
        String expDig = MiniJson.str(obj, "expectedDigest", null);
        if (expDig == null || !HEX64_RE.matcher(expDig).matches()) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid expectedDigest");
        }
        String binRel = MiniJson.str(obj, "binaryRelPath", null);
        String manRel = MiniJson.str(obj, "manifestRelPath", null);
        String recRel = MiniJson.str(obj, "receiptRelPath", null);
        String notRel = MiniJson.str(obj, "noticesRelDir", null);
        if (!isSafeRelPath(binRel) || !binRel.equals("versions/" + genId + "/bin/" + engine)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "binaryRelPath mismatch");
        }
        if (!isSafeRelPath(manRel) || !manRel.equals("versions/" + genId + "/manifest.json")) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "manifestRelPath mismatch");
        }
        if (!isSafeRelPath(recRel) || !recRel.equals("versions/" + genId + "/receipt.json")) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "receiptRelPath mismatch");
        }
        if (!isSafeRelPath(notRel) || !notRel.equals("versions/" + genId + "/notices")) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "noticesRelDir mismatch");
        }
        String level = MiniJson.str(obj, "level", null);
        String state = MiniJson.str(obj, "state", null);
        if (level == null || !VALID_VERIFY_LEVELS.contains(level)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid level");
        if (state == null || !VALID_VERIFY_STATES.contains(state)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid state");
        String reason = MiniJson.str(obj, "reason", null);
        if (reason == null) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "reason must be string");
        if ("ok".equals(state) && !reason.isEmpty()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "ok state requires empty reason");
        if (!"ok".equals(state) && reason.isEmpty()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "non-ok state requires reason");
        Object vRev = obj.get("verifierRev");
        Integer vRevInt = MiniJson.exactInt(obj, "verifierRev");
        if (!isNonEmptyStr(vRev) && (vRevInt == null || vRevInt < 1)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid verifierRev");
        }
        Integer compat = MiniJson.exactInt(obj, "compat");
        if (compat == null || compat < 1) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid compat");
        return ValidationResult.ok();
    }

    private static ValidationResult validateRepairState(Map<String, Object> obj) {
        ValidationResult pre = checkVersionAndRequired(
            obj, 1,
            "generationId", "expectedDigest", "level", "state", "guardState", "reason",
            "checkedAt", "verifierRev", "hasFullFailureEvidence", "repairAttempts24h",
            "maxAutoRepairs24h", "repairLoopBlocked", "lastFullFailureAtMs"
        );
        if (pre != null) return pre;

        String genId = MiniJson.str(obj, "generationId", null);
        String expDig = MiniJson.str(obj, "expectedDigest", null);
        if (genId == null || !HEX64_RE.matcher(genId).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid generationId");
        if (expDig == null || !HEX64_RE.matcher(expDig).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid expectedDigest");
        String level = MiniJson.str(obj, "level", null);
        String state = MiniJson.str(obj, "state", null);
        String guardState = MiniJson.str(obj, "guardState", null);
        if (level == null || !VALID_VERIFY_LEVELS.contains(level)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid level");
        if (state == null || !VALID_VERIFY_STATES.contains(state)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid state");
        if (guardState == null || !VALID_GUARD_STATES.contains(guardState)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid guardState");
        String reason = MiniJson.str(obj, "reason", null);
        if (reason == null) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "reason must be string");
        if (!"ok".equals(state) && reason.isEmpty()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "non-ok requires reason");
        Long checkedAt = MiniJson.exactLong(obj, "checkedAt");
        Object vRev = obj.get("verifierRev");
        Integer vRevInt = MiniJson.exactInt(obj, "verifierRev");
        Integer attempts = MiniJson.exactInt(obj, "repairAttempts24h");
        Integer maxRepairs = MiniJson.exactInt(obj, "maxAutoRepairs24h");
        Long lastFullFail = MiniJson.exactLong(obj, "lastFullFailureAtMs");
        if (checkedAt == null || checkedAt <= 0) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid checkedAt");
        if (!isNonEmptyStr(vRev) && (vRevInt == null || vRevInt < 1)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid verifierRev");
        if (!isBool(obj, "hasFullFailureEvidence")) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "hasFullFailureEvidence must be boolean");
        if (attempts == null || attempts < 0) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid repairAttempts24h");
        if (maxRepairs == null || maxRepairs < 1) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid maxAutoRepairs24h");
        if (!isBool(obj, "repairLoopBlocked")) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "repairLoopBlocked must be boolean");
        boolean hasFullFail = MiniJson.bool(obj, "hasFullFailureEvidence", false);
        boolean loopBlocked = MiniJson.bool(obj, "repairLoopBlocked", false);
        if (lastFullFail == null || lastFullFail < 0) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid lastFullFailureAtMs");

        if ("quick".equals(level) && lastFullFail > 0 && (!hasFullFail || "uptodate".equals(guardState))) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "quick verify cannot clear full-verify failure");
        }
        if (loopBlocked && "ok".equals(state)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "repairLoopBlocked cannot coexist with ok");
        }
        if ("error".equals(guardState) && (!loopBlocked || attempts < maxRepairs)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "error guardState requires repairLoopBlocked and cap reached");
        }
        return ValidationResult.ok();
    }

    private static ValidationResult validateUpdateCheck(Map<String, Object> obj) {
        ValidationResult pre = checkVersionAndRequired(
            obj, 1,
            "engine", "installed", "localUsable", "remoteStatus", "latestVerified",
            "checkedAt", "lastVerifiedAt", "errorKind", "sameVersionRebuild", "checkFailed"
        );
        if (pre != null) return pre;

        String engine = MiniJson.str(obj, "engine", null);
        if (engine == null || !VALID_ENGINES.contains(engine)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid engine");
        String installed = MiniJson.str(obj, "installed", null);
        if (installed == null) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "installed must be string");
        if (!isBool(obj, "localUsable")) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "localUsable must be boolean");
        boolean localUsable = MiniJson.bool(obj, "localUsable", false);
        if (installed.isEmpty() && localUsable) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "absent install cannot be localUsable");

        String remoteStatus = MiniJson.str(obj, "remoteStatus", null);
        if (remoteStatus == null || !VALID_REMOTE_STATUSES.contains(remoteStatus)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid remoteStatus");
        }
        String latest = MiniJson.str(obj, "latestVerified", null);
        if (latest == null) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "latestVerified must be string");
        if (("verified".equals(remoteStatus) || "update_available".equals(remoteStatus)) && latest.isEmpty()) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "verified status requires latestVerified");
        }
        Long checkedAt = MiniJson.exactLong(obj, "checkedAt");
        Long lastVerifiedAt = MiniJson.exactLong(obj, "lastVerifiedAt");
        if (checkedAt == null || checkedAt <= 0) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid checkedAt");
        if (lastVerifiedAt == null || lastVerifiedAt < 0 || lastVerifiedAt > checkedAt) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid lastVerifiedAt");
        }
        String errKind = MiniJson.str(obj, "errorKind", null);
        if (errKind == null || !VALID_ERROR_KINDS.contains(errKind)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid errorKind");
        }
        if (!isBool(obj, "sameVersionRebuild") || !isBool(obj, "checkFailed")) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "sameVersionRebuild/checkFailed must be boolean");
        }
        boolean checkFailed = MiniJson.bool(obj, "checkFailed", false);
        boolean hasErr = !errKind.isEmpty();
        if (checkFailed != hasErr) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "checkFailed must match non-empty errorKind");
        if (hasErr && ("verified".equals(remoteStatus) || "update_available".equals(remoteStatus))) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "errorKind cannot report verified/update_available");
        }
        if (!hasErr && !"verified".equals(remoteStatus) && !"update_available".equals(remoteStatus) && !"unknown".equals(remoteStatus)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "error remoteStatus requires non-empty errorKind");
        }
        if (hasErr && lastVerifiedAt >= checkedAt) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "failed check must not advance lastVerifiedAt");
        }
        return ValidationResult.ok();
    }

    private static ValidationResult validateDeviceHandshake(Map<String, Object> obj) {
        ValidationResult pre = checkVersionAndRequired(
            obj, 1,
            "protocolVersion", "buildId", "bridgeVersion", "apkVersionCode",
            "features", "protectedHosts", "perActionConfirmRequired", "leaseRevokedOnBackground"
        );
        if (pre != null) return pre;

        Integer pv = MiniJson.exactInt(obj, "protocolVersion");
        if (pv == null) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "protocolVersion not integer");
        if (pv <= 0 || pv > 3) return ValidationResult.fail("ERR_UNKNOWN_VERSION", "unsupported protocolVersion=" + pv);

        if (!isNonEmptyStr(obj.get("buildId")) || !isNonEmptyStr(obj.get("bridgeVersion"))) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid buildId/bridgeVersion");
        }
        Integer vc = MiniJson.exactInt(obj, "apkVersionCode");
        if (vc == null || vc < 1) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid apkVersionCode");

        if (!(obj.get("features") instanceof Map<?, ?>)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "features must be map");
        Map<String, Object> features = MiniJson.asObj(obj.get("features"));
        if (features.isEmpty()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "features empty");
        for (Map.Entry<String, Object> fe : features.entrySet()) {
            if (!knownDeviceFeatures.contains(fe.getKey()) || !(fe.getValue() instanceof Boolean)) {
                return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid or unknown feature: " + fe.getKey());
            }
        }

        if (!(obj.get("protectedHosts") instanceof List<?>)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "protectedHosts must be array");
        Set<String> hosts = new HashSet<>();
        for (Object h : MiniJson.asArr(obj.get("protectedHosts"))) {
            if (!isNonEmptyStr(h)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid protectedHost entry");
            hosts.add((String) h);
        }
        for (String reqHost : requiredHostPackages) {
            if (!hosts.contains(reqHost)) {
                return ValidationResult.fail("ERR_CORRUPTED_INPUT", "protectedHosts missing " + reqHost);
            }
        }
        if (!isBool(obj, "perActionConfirmRequired") || !MiniJson.bool(obj, "perActionConfirmRequired", false)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "perActionConfirmRequired must be true");
        }
        if (!isBool(obj, "leaseRevokedOnBackground") || !MiniJson.bool(obj, "leaseRevokedOnBackground", false)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "leaseRevokedOnBackground must be true");
        }
        return ValidationResult.ok();
    }

    private static ValidationResult validateGateResult(Map<String, Object> obj) {
        ValidationResult pre = checkVersionAndRequired(
            obj, 1,
            "profile", "sourceSha", "treeSha", "generatedAt",
            "codeVerdict", "releaseVerdict", "exitCode", "counts", "checks"
        );
        if (pre != null) return pre;

        String profile = MiniJson.str(obj, "profile", null);
        if (profile == null || !VALID_PROFILES.contains(profile)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid profile");
        String sourceSha = MiniJson.str(obj, "sourceSha", null);
        String treeSha = MiniJson.str(obj, "treeSha", null);
        if (sourceSha == null || !HEX40_RE.matcher(sourceSha).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid sourceSha");
        if (treeSha == null || !HEX40_RE.matcher(treeSha).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid treeSha");
        String genAt = MiniJson.str(obj, "generatedAt", null);
        if (genAt == null || !ISO_UTC_RE.matcher(genAt).matches()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid generatedAt");
        String codeVerdict = MiniJson.str(obj, "codeVerdict", null);
        String releaseVerdict = MiniJson.str(obj, "releaseVerdict", null);
        if (codeVerdict == null || !VALID_CODE_VERDICTS.contains(codeVerdict)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid codeVerdict");
        if (releaseVerdict == null || !VALID_RELEASE_VERDICTS.contains(releaseVerdict)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid releaseVerdict");
        Integer exitCode = MiniJson.exactInt(obj, "exitCode");
        if (exitCode == null || exitCode < 0) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid exitCode");

        if (!(obj.get("counts") instanceof Map<?, ?>)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "counts must be object");
        Map<String, Object> counts = MiniJson.asObj(obj.get("counts"));
        for (String k : List.of("pass", "fail", "blocked", "notRun", "na")) {
            if (!hasKey(counts, k)) return ValidationResult.fail("ERR_MISSING_FIELD", "missing counts." + k);
            Integer cv = MiniJson.exactInt(counts, k);
            if (cv == null || cv < 0) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid counts." + k);
        }

        if (!(obj.get("checks") instanceof List<?>)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "checks must be array");
        List<Object> checks = MiniJson.asArr(obj.get("checks"));
        if (checks.isEmpty()) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "checks empty");

        int tPass = 0, tFail = 0, tBlocked = 0, tNotRun = 0, tNa = 0;
        int reqFail = 0, reqIncomplete = 0, reqNa = 0;
        Set<String> seenIds = new HashSet<>();

        for (Object rawItem : checks) {
            if (!(rawItem instanceof Map<?, ?>)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "check item not object");
            Map<String, Object> item = MiniJson.asObj(rawItem);
            for (String k : List.of("caseId", "required", "status", "exitCode", "logRelPath", "reason")) {
                if (!hasKey(item, k)) return ValidationResult.fail("ERR_MISSING_FIELD", "missing check." + k);
            }
            String caseId = MiniJson.str(item, "caseId", null);
            if (!isNonEmptyStr(caseId) || !seenIds.add(caseId)) {
                return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid or duplicate caseId");
            }
            if (!isBool(item, "required")) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "check.required not bool");
            boolean required = MiniJson.bool(item, "required", false);
            String status = MiniJson.str(item, "status", null);
            if (status == null || !VALID_CHECK_STATUSES.contains(status)) {
                return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid check.status");
            }
            if (MiniJson.exactInt(item, "exitCode") == null) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid check.exitCode");
            if (!isSafeRelPath(MiniJson.str(item, "logRelPath", null))) {
                return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid check.logRelPath");
            }
            if (!(item.get("reason") instanceof String)) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "invalid check.reason");

            switch (status) {
                case "PASS" -> tPass++;
                case "FAIL" -> tFail++;
                case "BLOCKED" -> tBlocked++;
                case "NOT_RUN" -> tNotRun++;
                case "N_A" -> tNa++;
                default -> { /* validated above */ }
            }
            if (required) {
                if ("FAIL".equals(status)) reqFail++;
                else if ("BLOCKED".equals(status) || "NOT_RUN".equals(status)) reqIncomplete++;
                else if ("N_A".equals(status)) reqNa++;
            }
        }

        if (tPass != MiniJson.numInt(counts, "pass", -1)
            || tFail != MiniJson.numInt(counts, "fail", -1)
            || tBlocked != MiniJson.numInt(counts, "blocked", -1)
            || tNotRun != MiniJson.numInt(counts, "notRun", -1)
            || tNa != MiniJson.numInt(counts, "na", -1)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "counts mismatch");
        }
        if (reqNa > 0) return ValidationResult.fail("ERR_CORRUPTED_INPUT", "required check cannot be N_A");
        if (reqFail > 0) {
            if (!"FAIL".equals(codeVerdict) || exitCode == 0 || "ADMITTED".equals(releaseVerdict)) {
                return ValidationResult.fail("ERR_CORRUPTED_INPUT", "required FAIL must yield FAIL and non-zero exit");
            }
        } else if (reqIncomplete > 0) {
            if ("PASS".equals(codeVerdict) || exitCode == 0 || "ADMITTED".equals(releaseVerdict)) {
                return ValidationResult.fail("ERR_CORRUPTED_INPUT", "required BLOCKED/NOT_RUN must not pass");
            }
        } else if (!"PASS".equals(codeVerdict) || exitCode != 0) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "all required PASS must yield codeVerdict=PASS and exitCode=0");
        }

        if (!"release-check".equals(profile) && "ADMITTED".equals(releaseVerdict)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "only release-check may set ADMITTED");
        }
        if ("ADMITTED".equals(releaseVerdict) && (!"PASS".equals(codeVerdict) || exitCode != 0)) {
            return ValidationResult.fail("ERR_CORRUPTED_INPUT", "ADMITTED requires codeVerdict=PASS and exitCode=0");
        }
        return ValidationResult.ok();
    }
}
