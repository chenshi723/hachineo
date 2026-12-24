package ha.chi.neo;

import ha.chi.neo.ui.model.BlockCodec;
import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.CodexLoginModels;
import ha.chi.neo.ui.model.CodexSessionGuard;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerQuotaCodec;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.LiveStatusCodec;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.NoteBlock;
import ha.chi.neo.ui.model.PageWindowReducer;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.model.ProviderKeyFormRules;
import ha.chi.neo.ui.model.SchedModels;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsEnvelope;
import ha.chi.neo.ui.model.SettingsProviderModels;
import ha.chi.neo.ui.model.StreamEventCodec;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolResultPatch;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.model.UnknownBlock;
import ha.chi.neo.ui.model.WorkspaceDirPolicy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * R-148: Cross-end unified contract manifest & consumer receipt verifier (pure JVM, Tier-1).
 * Reads the exact same gateway/tests/fixtures/contract-manifest.json and shared fixtures as
 * gateway/tests/shared-contract-manifest.test.mjs, runs real Android pure-JVM models/reducers,
 * and enforces 100% receipt coverage plus negative counterexamples.
 */
public final class SharedContractManifestTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private record ManifestCheck(boolean ok, List<String> errors, Map<String, Map<String, Object>> entriesById) {}

    private record ReceiptCheck(
        boolean ok, List<String> errors, List<String> missing, List<String> extra, List<String> duplicates, int verifiedCount
    ) {}

    public static void main(String[] args) throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path fixturesDir = repoRoot.resolve("gateway/tests/fixtures");
        Path manifestPath = fixturesDir.resolve("contract-manifest.json");
        check(Files.isRegularFile(manifestPath), "contract-manifest.json exists");

        Map<String, Object> manifest = MiniJson.asObj(MiniJson.parse(Files.readString(manifestPath, StandardCharsets.UTF_8)));
        ManifestCheck mc = validateManifest(manifest, fixturesDir);
        check(mc.ok(), "real contract-manifest.json validates cleanly: " + mc.errors());

        Map<String, Object> disp = MiniJson.asObj(
            MiniJson.parse(Files.readString(fixturesDir.resolve("native-event-disposition.json"), StandardCharsets.UTF_8))
        );
        Map<String, Object> sp = MiniJson.asObj(
            MiniJson.parse(Files.readString(fixturesDir.resolve("settings-projects-vectors.json"), StandardCharsets.UTF_8))
        );
        Map<String, Object> cdx = MiniJson.asObj(
            MiniJson.parse(Files.readString(fixturesDir.resolve("codex-contract-vectors.json"), StandardCharsets.UTF_8))
        );

        List<String> consumerReceipt = new ArrayList<>();
        verifyBlocksDomain(manifest, fixturesDir, consumerReceipt);
        verifyStreamEventsDomain(manifest, disp, sp, consumerReceipt);
        verifySettingsDomain(sp, consumerReceipt);
        verifyProjectsDomain(sp, consumerReceipt);
        verifyCodexDomain(cdx, consumerReceipt);

        ReceiptCheck rc = verifyReceipt(manifest, consumerReceipt, "consumer");
        check(rc.ok(), "consumer receipt covers 100% of manifest entries: " + rc.errors());
        check(rc.verifiedCount() == mc.entriesById().size(),
            "consumer verified count matches manifest entry count: " + rc.verifiedCount() + " vs " + mc.entriesById().size());

        verifyNegativeCounterexamples(manifest, fixturesDir);

        System.out.println("PASS SharedContractManifestTest (" + passed + " assertions, "
            + rc.verifiedCount() + "/" + mc.entriesById().size() + " consumer receipt IDs verified)");
    }

    private static Path resolveRepoRoot() {
        String prop = System.getProperty("repo.root", "");
        if (!prop.isEmpty()) return Path.of(prop);
        Path cwd = Path.of("").toAbsolutePath();
        if (Files.isRegularFile(cwd.resolve("gateway/tests/fixtures/contract-manifest.json"))) return cwd;
        throw new AssertionError("Cannot locate repo root (pass -Drepo.root=...)");
    }

    private static ManifestCheck validateManifest(Map<String, Object> manifest, Path fixturesDir) throws Exception {
        List<String> errors = new ArrayList<>();
        if (manifest == null || manifest.isEmpty()) {
            return new ManifestCheck(false, List.of("manifest_not_object"), Map.of());
        }
        if (MiniJson.numInt(manifest, "schemaVersion", -1) != 1) {
            errors.add("bad_schema_version");
        }
        Set<String> allowedDomains = new LinkedHashSet<>();
        for (Object o : MiniJson.asArr(manifest.get("allowedDomains"))) {
            if (o instanceof String s && !s.isEmpty()) allowedDomains.add(s);
        }
        if (allowedDomains.isEmpty()) errors.add("missing_allowed_domains");

        Map<String, Set<String>> allowedCats = new LinkedHashMap<>();
        Map<String, Object> rawCats = MiniJson.asObj(manifest.get("allowedCategories"));
        if (rawCats.isEmpty()) {
            errors.add("missing_allowed_categories");
        } else {
            for (Map.Entry<String, Object> kv : rawCats.entrySet()) {
                if (!allowedDomains.contains(kv.getKey())) errors.add("unknown_category_domain:" + kv.getKey());
                Set<String> cset = new LinkedHashSet<>();
                for (Object c : MiniJson.asArr(kv.getValue())) {
                    if (c instanceof String cs && !cs.isEmpty()) cset.add(cs);
                }
                if (cset.isEmpty()) errors.add("empty_allowed_categories:" + kv.getKey());
                allowedCats.put(kv.getKey(), cset);
            }
        }

        List<Object> entries = MiniJson.asArr(manifest.get("entries"));
        if (entries.isEmpty()) {
            errors.add("empty_entries");
            return new ManifestCheck(false, errors, Map.of());
        }

        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (int i = 0; i < entries.size(); i++) {
            Map<String, Object> e = MiniJson.asObj(entries.get(i));
            if (e.isEmpty()) {
                errors.add("entry_not_object:" + i);
                continue;
            }
            String id = MiniJson.str(e, "id", "").trim();
            if (id.isEmpty()) {
                errors.add("missing_id:index_" + i);
                continue;
            }
            if (byId.containsKey(id)) {
                errors.add("duplicate_id:" + id);
                continue;
            }
            byId.put(id, e);
            if (MiniJson.numInt(e, "version", 0) < 1) errors.add("bad_version:" + id);
            String domain = MiniJson.str(e, "domain", "");
            String cat = MiniJson.str(e, "category", "");
            if (!allowedDomains.contains(domain)) {
                errors.add("unknown_domain:" + id + ":" + domain);
            } else {
                Set<String> cs = allowedCats.get(domain);
                if (cs == null || !cs.contains(cat)) errors.add("unknown_category:" + id + ":" + domain + ":" + cat);
            }
            if (MiniJson.str(e, "sourceFile", "").trim().isEmpty()) errors.add("missing_source_file:" + id);
            if (MiniJson.str(e, "sourceKey", "").trim().isEmpty()) errors.add("missing_source_key:" + id);
            if (MiniJson.str(e, "methodOrType", "").trim().isEmpty()) errors.add("missing_method_or_type:" + id);
            if (MiniJson.str(e, "compatReason", "").trim().isEmpty()) errors.add("missing_compat_reason:" + id);
            if (!(e.get("providerRequired") instanceof Boolean) || !(e.get("consumerRequired") instanceof Boolean)) {
                errors.add("missing_side_flags:" + id);
            }
        }

        if (fixturesDir != null) {
            // 1) native-blocks/*.json <-> manifest blocks
            Set<String> diskBlocks = new LinkedHashSet<>();
            try (Stream<Path> s = Files.list(fixturesDir.resolve("native-blocks"))) {
                s.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .forEach(p -> diskBlocks.add(p.getFileName().toString()));
            }
            Set<String> manifestBlocks = new LinkedHashSet<>();
            for (Map<String, Object> e : byId.values()) {
                if ("blocks".equals(MiniJson.str(e, "domain", ""))) {
                    String sk = MiniJson.str(e, "sourceKey", "");
                    manifestBlocks.add(sk);
                    if (!Files.isRegularFile(fixturesDir.resolve(MiniJson.str(e, "sourceFile", "")))) {
                        errors.add("orphan_manifest_entry:" + MiniJson.str(e, "id", ""));
                    }
                }
            }
            for (String f : diskBlocks) if (!manifestBlocks.contains(f)) errors.add("unmanifested_fixture:native-blocks/" + f);
            for (String f : manifestBlocks) if (!diskBlocks.contains(f)) errors.add("orphan_manifest_entry:native-blocks/" + f);

            // 2) native-event-disposition.json <-> manifest (events + controlEvents + codexEvents)
            Map<String, Object> disp = MiniJson.asObj(
                MiniJson.parse(Files.readString(fixturesDir.resolve("native-event-disposition.json"), StandardCharsets.UTF_8))
            );
            Set<String> diskEvs = new LinkedHashSet<>();
            for (Object o : MiniJson.asArr(disp.get("events"))) diskEvs.add(MiniJson.str(MiniJson.asObj(o), "id", ""));
            for (Object o : MiniJson.asArr(disp.get("controlEvents"))) diskEvs.add(MiniJson.str(MiniJson.asObj(o), "id", ""));
            for (Object o : MiniJson.asArr(disp.get("codexEvents"))) diskEvs.add(MiniJson.str(MiniJson.asObj(o), "id", ""));
            Set<String> manifestEvs = new LinkedHashSet<>();
            for (Map<String, Object> e : byId.values()) {
                if ("native-event-disposition.json".equals(MiniJson.str(e, "sourceFile", ""))) {
                    manifestEvs.add(MiniJson.str(e, "sourceKey", ""));
                }
            }
            for (String k : diskEvs) if (!manifestEvs.contains(k)) errors.add("unmanifested_fixture:native-event-disposition.json#" + k);
            for (String k : manifestEvs) if (!diskEvs.contains(k)) errors.add("orphan_manifest_entry:native-event-disposition.json#" + k);

            // 3) settings-projects-vectors.json <-> manifest
            Map<String, Object> sp = MiniJson.asObj(
                MiniJson.parse(Files.readString(fixturesDir.resolve("settings-projects-vectors.json"), StandardCharsets.UTF_8))
            );
            Set<String> diskSp = new LinkedHashSet<>();
            for (String sec : List.of("settings", "projects", "reconnect")) {
                for (Object o : MiniJson.asArr(sp.get(sec))) diskSp.add(MiniJson.str(MiniJson.asObj(o), "id", ""));
            }
            Set<String> manifestSp = new LinkedHashSet<>();
            for (Map<String, Object> e : byId.values()) {
                if ("settings-projects-vectors.json".equals(MiniJson.str(e, "sourceFile", ""))) {
                    manifestSp.add(MiniJson.str(e, "sourceKey", ""));
                }
            }
            for (String k : diskSp) if (!manifestSp.contains(k)) errors.add("unmanifested_fixture:settings-projects-vectors.json#" + k);
            for (String k : manifestSp) if (!diskSp.contains(k)) errors.add("orphan_manifest_entry:settings-projects-vectors.json#" + k);

            // 4) codex-contract-vectors.json <-> manifest
            Path cdxPath = fixturesDir.resolve("codex-contract-vectors.json");
            if (!Files.isRegularFile(cdxPath)) {
                errors.add("missing_fixture:codex-contract-vectors.json");
            } else {
                Map<String, Object> cdx = MiniJson.asObj(MiniJson.parse(Files.readString(cdxPath, StandardCharsets.UTF_8)));
                Set<String> diskCdx = new LinkedHashSet<>();
                for (String sec : List.of("permAnswer", "codexApi")) {
                    for (Object o : MiniJson.asArr(cdx.get(sec))) diskCdx.add(MiniJson.str(MiniJson.asObj(o), "id", ""));
                }
                Set<String> manifestCdx = new LinkedHashSet<>();
                for (Map<String, Object> e : byId.values()) {
                    if ("codex-contract-vectors.json".equals(MiniJson.str(e, "sourceFile", ""))) {
                        manifestCdx.add(MiniJson.str(e, "sourceKey", ""));
                    }
                }
                for (String k : diskCdx) if (!manifestCdx.contains(k)) errors.add("unmanifested_fixture:codex-contract-vectors.json#" + k);
                for (String k : manifestCdx) if (!diskCdx.contains(k)) errors.add("orphan_manifest_entry:codex-contract-vectors.json#" + k);
            }
        }

        return new ManifestCheck(errors.isEmpty(), errors, byId);
    }

    private static ReceiptCheck verifyReceipt(Map<String, Object> manifest, List<String> receiptIds, String side) {
        if (!"provider".equals(side) && !"consumer".equals(side)) {
            return new ReceiptCheck(false, List.of("unknown_side:" + side), List.of(), List.of(), List.of(), 0);
        }
        String reqKey = "provider".equals(side) ? "providerRequired" : "consumerRequired";
        Set<String> allIds = new LinkedHashSet<>();
        Set<String> requiredIds = new LinkedHashSet<>();
        for (Object o : MiniJson.asArr(manifest.get("entries"))) {
            Map<String, Object> e = MiniJson.asObj(o);
            String id = MiniJson.str(e, "id", "");
            allIds.add(id);
            if (MiniJson.bool(e, reqKey, false)) requiredIds.add(id);
        }
        Set<String> seen = new LinkedHashSet<>();
        List<String> duplicates = new ArrayList<>();
        List<String> extra = new ArrayList<>();
        for (String id : receiptIds) {
            if (!seen.add(id)) duplicates.add(id);
            if (!allIds.contains(id)) extra.add(id);
        }
        List<String> missing = new ArrayList<>();
        for (String req : requiredIds) if (!seen.contains(req)) missing.add(req);
        Collections.sort(missing);
        Collections.sort(extra);
        Collections.sort(duplicates);
        List<String> errors = new ArrayList<>();
        for (String m : missing) errors.add("missing_receipt:" + side + ":" + m);
        for (String x : extra) errors.add("extra_receipt:" + side + ":" + x);
        for (String d : duplicates) errors.add("duplicate_receipt:" + side + ":" + d);
        return new ReceiptCheck(errors.isEmpty(), errors, missing, extra, duplicates, seen.size());
    }

    private static void verifyBlocksDomain(
        Map<String, Object> manifest, Path fixturesDir, List<String> receipt
    ) throws Exception {
        for (Object o : MiniJson.asArr(manifest.get("entries"))) {
            Map<String, Object> entry = MiniJson.asObj(o);
            if (!"blocks".equals(MiniJson.str(entry, "domain", ""))) continue;
            String id = MiniJson.str(entry, "id", "");
            String cat = MiniJson.str(entry, "category", "");
            Path fixPath = fixturesDir.resolve(MiniJson.str(entry, "sourceFile", ""));
            Map<String, Object> fix = MiniJson.asObj(MiniJson.parse(Files.readString(fixPath, StandardCharsets.UTF_8)));
            String kind = MiniJson.str(fix, "kind", "");
            check(cat.equals(kind), id + " manifest category matches fixture kind");

            switch (kind) {
                case "markdown", "items" -> {
                    List<UiBlock> blocks = BlockCodec.decodeBlockList(MiniJson.asArr(fix.get("expectedBlocks")));
                    check(!blocks.isEmpty(), id + " decoded blocks non-empty");
                }
                case "stream_equivalence" -> {
                    BlockReducer.Document doc = BlockReducer.Document.empty(1);
                    for (Object pObj : MiniJson.asArr(fix.get("expectedPatches"))) {
                        doc = BlockReducer.applyEvent(doc, StreamEventCodec.decodeStreamEventObj(MiniJson.asObj(pObj)));
                    }
                    List<UiBlock> expected = BlockCodec.decodeBlockList(MiniJson.asArr(fix.get("expectedBlocks")));
                    check(Objects.equals(doc.blocks(), expected), id + " stream_equivalence reducer matches expectedBlocks");
                }
                case "reducer_patches" -> {
                    BlockReducer.Document doc = new BlockReducer.Document(
                        MiniJson.numInt(fix, "initialEpoch", 1),
                        BlockCodec.decodeBlockList(MiniJson.asArr(fix.get("initialBlocks"))),
                        Map.of()
                    );
                    for (Object pObj : MiniJson.asArr(fix.get("patches"))) {
                        doc = BlockReducer.applyEvent(doc, StreamEventCodec.decodeStreamEventObj(MiniJson.asObj(pObj)));
                    }
                    check(doc.schemaEpoch() == MiniJson.numInt(fix, "expectedEpoch", 1), id + " expectedEpoch matches");
                    List<UiBlock> expected = BlockCodec.decodeBlockList(MiniJson.asArr(fix.get("expectedBlocks")));
                    check(Objects.equals(doc.blocks(), expected), id + " reducer_patches blocks match");
                }
                case "compound_cursor" -> {
                    check(MiniJson.numInt(fix, "totalBlocks", 0) == 260, id + " totalBlocks == 260");
                    UiBlock first = BlockCodec.decodeBlock(MiniJson.asObj(fix.get("sampleFirstBlock")));
                    UiBlock last = BlockCodec.decodeBlock(MiniJson.asObj(fix.get("sampleLastBlock")));
                    check(first instanceof ParagraphBlock && "a:big200k:b0".equals(first.blockId()), id + " sampleFirstBlock");
                    check(last instanceof ParagraphBlock && "a:big200k:b259".equals(last.blockId()), id + " sampleLastBlock");
                    List<Object> slices = MiniJson.asArr(fix.get("slices"));
                    check(slices.size() == 3, id + " has 3 reverse slices");
                    int[] wantCounts = { 120, 120, 20 };
                    String[] wantCursors = { "1024:140", "1024:20", "1024:0" };
                    int total = 0;
                    for (int i = 0; i < 3; i++) {
                        Map<String, Object> sl = MiniJson.asObj(slices.get(i));
                        check(wantCursors[i].equals(MiniJson.str(sl, "cursor", "")), id + " slice[" + i + "] cursor");
                        int cnt = MiniJson.numInt(sl, "count", 0);
                        check(cnt == wantCounts[i], id + " slice[" + i + "] count");
                        total += cnt;
                    }
                    check(total == 260, id + " slice counts sum to 260");
                }
                case "cross_page_and_unknown" -> {
                    NativeSessionPage older = BlockCodec.decodeSessionPageObj(MiniJson.asObj(fix.get("olderPage")));
                    NativeSessionPage newer = BlockCodec.decodeSessionPageObj(MiniJson.asObj(fix.get("newerPage")));
                    ChatState st = ChatState.initial(1L, "s-cross", "Cross").withInitialPage(newer).withOlderPage(older);
                    String wantTid = MiniJson.str(fix, "expectedCorrelatedToolId", "");
                    String wantStatus = MiniJson.str(fix, "expectedCorrelatedStatus", "");
                    String wantOut = MiniJson.str(fix, "expectedCorrelatedOutput", "");
                    String wantUnkType = MiniJson.str(fix, "expectedUnknownType", "");
                    String wantUnkFallback = MiniJson.str(fix, "expectedUnknownFallback", "");
                    boolean foundTool = false;
                    boolean foundUnk = false;
                    for (UiBlock b : st.blocks()) {
                        if (b instanceof ToolGroupBlock tg) {
                            for (ToolEntry te : tg.items()) {
                                if (wantTid.equals(te.id())) {
                                    foundTool = wantStatus.equals(te.status()) && wantOut.equals(te.outputPreview());
                                }
                            }
                        } else if (b instanceof UnknownBlock ub) {
                            if (wantUnkType.equals(ub.rawType()) && wantUnkFallback.equals(ub.fallbackPlainText())) {
                                foundUnk = true;
                            }
                        }
                    }
                    check(foundTool, id + " cross-page tool correlation applied");
                    check(foundUnk, id + " unknown block fallback preserved");
                }
                default -> throw new AssertionError("Unknown block fixture kind: " + kind);
            }
            receipt.add(id);
        }
    }

    private static void verifyStreamEventsDomain(
        Map<String, Object> manifest, Map<String, Object> disp, Map<String, Object> sp, List<String> receipt
    ) {
        Map<String, Map<String, Object>> dispById = new LinkedHashMap<>();
        Set<String> codexEventIds = new LinkedHashSet<>();
        for (Object o : MiniJson.asArr(disp.get("events"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            dispById.put(MiniJson.str(m, "id", ""), m);
        }
        for (Object o : MiniJson.asArr(disp.get("controlEvents"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            dispById.put(MiniJson.str(m, "id", ""), m);
        }
        for (Object o : MiniJson.asArr(disp.get("codexEvents"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            String cid = MiniJson.str(m, "id", "");
            dispById.put(cid, m);
            codexEventIds.add(cid);
        }

        for (Object o : MiniJson.asArr(manifest.get("entries"))) {
            Map<String, Object> entry = MiniJson.asObj(o);
            if (!"native-event-disposition.json".equals(MiniJson.str(entry, "sourceFile", ""))) continue;
            String id = MiniJson.str(entry, "id", "");
            Map<String, Object> evDef = dispById.get(MiniJson.str(entry, "sourceKey", ""));
            check(evDef != null, id + " exists in native-event-disposition.json");
            String wantClass = MiniJson.str(evDef, "javaEventClass", "");
            String disposition = MiniJson.str(evDef, "disposition", "");

            if (codexEventIds.contains(id)) {
                verifyCodexStreamEvent(id, evDef, wantClass);
                receipt.add(id);
                continue;
            }

            NativeStreamEvent decoded = StreamEventCodec.decodeStreamEventObj(MiniJson.asObj(evDef.get("sample")));
            check(wantClass.equals(decoded.getClass().getSimpleName()),
                id + " decodes to " + wantClass + " (got " + decoded.getClass().getSimpleName() + ")");
            if ("ctrl-01-hello".equals(id)) {
                check(decoded instanceof NativeStreamEvent.Hello h
                    && "boot1".equals(h.bootId()) && h.engineEpoch() == 2L,
                    "ctrl-01-hello decodes bootId and engineEpoch");
            }
            if ("direct".equals(disposition)) {
                check(!(decoded instanceof NativeStreamEvent.Heartbeat), id + " direct event must not decode as Heartbeat");
            } else if ("patched".equals(disposition) || "ignored".equals(disposition)) {
                check(decoded instanceof NativeStreamEvent.Heartbeat, id + " patched/ignored event decodes as Heartbeat");
            }
            receipt.add(id);
        }

        // Cross-page reconnect vectors (reconn-01..04)
        Map<String, Map<String, Object>> reconnById = indexById(sp.get("reconnect"));

        // reconn-01 & reconn-02: >32-page bottom trim + compound forward continuation + gapped cursor rejection
        Map<String, Object> r1 = reconnById.get("reconn-01-compound-cursor-continuity");
        Map<String, Object> r2 = reconnById.get("reconn-02-stale-cursor-gap-reject");
        Map<String, Object> r1In = MiniJson.asObj(r1.get("input"));
        Map<String, Object> r1Exp = MiniJson.asObj(r1.get("expected"));
        Map<String, Object> r2In = MiniJson.asObj(r2.get("input"));

        ChatState trimmed = ChatState.initial(148L, "s-r148-reconn", "Reconn").withInitialPage(
            mkPage(MiniJson.str(r1In, "trimNextCursor", ""), true,
                List.of(mkPara("c120", "m_big", "120"), mkPara("c121", "m_big", "121")), "", false)
        );
        trimmed = trimmed.withOlderPage(
            mkPage(MiniJson.str(r1In, "midPageCursor", ""), true,
                List.of(mkPara("c0", "m_big", "0"), mkPara("c1", "m_big", "1")), "", false)
        );
        for (int p = 30; p >= 0; p--) {
            trimmed = trimmed.withOlderPage(
                mkPage((p * 100) + ":0", p > 0, List.of(mkPara("old_" + p, "m_old_" + p, "old " + p)), "", false)
            );
        }
        check(trimmed.droppedFromBottom() == 2 && MiniJson.str(r1In, "trimNextCursor", "").equals(trimmed.nextCursor()),
            "reconn-01 bottom trim keeps compound nextCursor=8192:120");

        // Counterexample reconn-02: gapped cursor after bottom trim MUST be rejected unchanged
        NativeSessionPage gapped = mkPage(
            MiniJson.str(r2In, "gappedActualCursor", ""), true,
            List.of(mkPara("gap_0", "m_gap", "gap")),
            MiniJson.str(r2In, "gappedNextCursor", ""), true
        );
        ChatState afterGap = PageWindowReducer.appendNewerPage(trimmed, gapped);
        check(afterGap == trimmed
            && afterGap.droppedFromBottom() == trimmed.droppedFromBottom()
            && MiniJson.str(r2In, "expectedNextCursor", "").equals(afterGap.nextCursor()),
            "reconn-02 gapped forward cursor rejected unchanged");
        receipt.add("reconn-02-stale-cursor-gap-reject");

        // Contiguous forward mid + tail clears droppedFromBottom & hasMoreNewer
        ChatState fwdMid = PageWindowReducer.appendNewerPage(trimmed, mkPage(
            MiniJson.str(r1In, "midPageCursor", ""), true,
            List.of(mkPara("c0", "m_big", "0"), mkPara("c1", "m_big", "1"), mkPara("c120", "m_big", "120"), mkPara("c121", "m_big", "121")),
            MiniJson.str(r1In, "midPageNextCursor", ""), true
        ));
        check(fwdMid.hasMoreNewer() == MiniJson.bool(r1Exp, "afterMidHasMoreNewer", true)
            && MiniJson.str(r1Exp, "afterMidNextCursor", "").equals(fwdMid.nextCursor()),
            "reconn-01 mid forward page advances nextCursor");
        NativeSessionPage tailPage = new NativeSessionPage(
            "s-r148-reconn", "Reconn", "/ws", 1,
            List.of(mkPara("tail_0", "m_tail", "tail"), mkPara("live:r148:a1:b0", "live:r148:a1", "live")),
            MiniJson.str(r1In, "tailPageCursor", ""), true, 9500L, "r148", Map.of(), "b1", 10L, -1, 0L, 0, "", false, false, List.of()
        );
        ChatState fwdTail = fwdMid.withNewerPage(tailPage);
        check(fwdTail.hasMoreNewer() == MiniJson.bool(r1Exp, "afterTailHasMoreNewer", false)
            && fwdTail.droppedFromBottom() == MiniJson.numInt(r1Exp, "afterTailDropped", 0)
            && fwdTail.liveStreaming(),
            "reconn-01 tail page clears droppedFromBottom/hasMoreNewer and attaches live");
        receipt.add("reconn-01-compound-cursor-continuity");

        // reconn-03: anchored multi-page refreshTailPage gap preserves older pages without jumping
        Map<String, Object> r3 = reconnById.get("reconn-03-anchored-tail-refresh-gap");
        Map<String, Object> r3In = MiniJson.asObj(r3.get("input"));
        Map<String, Object> r3Exp = MiniJson.asObj(r3.get("expected"));
        ChatState multi = ChatState.initial(149L, "s-anchor", "Anchor")
            .withInitialPage(mkPage(MiniJson.str(r3In, "prevTailCursor", ""), true, List.of(mkPara("p_tail", "m2", "t")), "", false))
            .withOlderPage(mkPage(MiniJson.str(r3In, "olderCursor", ""), false, List.of(mkPara("p_old", "m1", "o")), "", false));
        NativeSessionPage disjoint = mkPage(
            MiniJson.str(r3In, "disjointNewTailCursor", ""), true, List.of(mkPara("p_new", "m9", "new")), "", false
        );
        ChatState afterDisjoint = PageWindowReducer.refreshTailPage(multi, disjoint);
        check(afterDisjoint.blocks().size() == MiniJson.numInt(r3Exp, "preservesBlockCount", 2)
            && afterDisjoint.hasMoreNewer() == MiniJson.bool(r3Exp, "hasMoreNewer", true)
            && afterDisjoint.droppedFromBottom() >= MiniJson.numInt(r3Exp, "droppedAtLeast", 1)
            && MiniJson.str(r3Exp, "nextCursor", "").equals(afterDisjoint.nextCursor()),
            "reconn-03 anchored refreshTailPage gap preserves older pages and marks hasMoreNewer");
        receipt.add("reconn-03-anchored-tail-refresh-gap");

        // reconn-04: reset_live schemaEpoch isolation in BlockReducer
        Map<String, Object> r4 = reconnById.get("reconn-04-reset-live-epoch-isolation");
        Map<String, Object> r4In = MiniJson.asObj(r4.get("input"));
        int ep0 = MiniJson.numInt(r4In, "initialEpoch", 3);
        int ep1 = MiniJson.numInt(r4In, "resetEpoch", 4);
        int epStale = MiniJson.numInt(r4In, "stalePatchEpoch", 3);
        int epFresh = MiniJson.numInt(r4In, "freshPatchEpoch", 4);
        UiBlock hist = mkPara("a:h1:b0", "a:h1", "persisted");
        UiBlock live = mkPara("live:r1:a1:b0", "live:r1:a1", "live");
        BlockReducer.Document doc0 = new BlockReducer.Document(ep0, List.of(hist, live), Map.of());
        BlockReducer.Document sameReset = BlockReducer.applyEvent(doc0, new NativeStreamEvent.ResetLive(ep0));
        check(sameReset.blocks().equals(List.of(hist, live)), "reconn-04 same epoch reset_live ignored");
        BlockReducer.Document bumped = BlockReducer.applyEvent(doc0, new NativeStreamEvent.ResetLive(ep1));
        check(bumped.schemaEpoch() == ep1 && bumped.blocks().equals(List.of(hist)), "reconn-04 higher epoch keeps persisted");
        BlockReducer.Document staleRes = BlockReducer.applyEvent(
            bumped, new NativeStreamEvent.PatchBlocks("s", "r1", "live:r1:a1", epStale, 0, 0, List.of(live))
        );
        check(staleRes.blocks().equals(List.of(hist)), "reconn-04 stale patch dropped");
        UiBlock freshLive = mkPara("live:r2:a1:b0", "live:r2:a1", "fresh");
        BlockReducer.Document freshRes = BlockReducer.applyEvent(
            bumped, new NativeStreamEvent.PatchBlocks("s", "r2", "live:r2:a1", epFresh, 0, 0, List.of(freshLive))
        );
        check(freshRes.blocks().equals(List.of(hist, freshLive)), "reconn-04 fresh patch accepted");
        receipt.add("reconn-04-reset-live-epoch-isolation");
    }

    private static void verifySettingsDomain(Map<String, Object> sp, List<String> receipt) {
        Map<String, Map<String, Object>> byId = indexById(sp.get("settings"));

        // set-01: idem conflict 409 envelope + LostSlot dedup by idem
        {
            Map<String, Object> v = byId.get("set-01-idem-resend-conflict");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            Map<String, Object> cr = MiniJson.asObj(in.get("conflictResponse"));
            String crJson = JsonWriter.stringify(cr.get("body"));
            SettingsEnvelope.EnvelopeVerdict ev = SettingsEnvelope.evaluate(
                crJson, MiniJson.numInt(cr, "status", 409), "", SettingsEnvelope.ResponseContract.EXPLICIT_OK
            );
            check(!ev.ok() && ev.isConflict() && MiniJson.str(exp, "conflictErrorCode", "").equals(ev.errorCode()),
                "set-01 409 idem_conflict envelope verdict");
            String idem = MiniJson.str(in, "idem", "");
            ComposerModels.LostSlot l1 = new ComposerModels.LostSlot("/model", List.of(), 1000L, idem);
            ComposerModels.LostSlot l2 = new ComposerModels.LostSlot("/model retry", List.of(), 2000L, idem);
            ComposerModels.DraftSlot ds = new ComposerModels.DraftSlot("", List.of(), 2000L, l2, List.of(l1));
            check(ds.pendingLost().size() == 1, "set-01 DraftSlot deduplicates LostSlot by idem");
            receipt.add("set-01-idem-resend-conflict");
        }

        // set-02: provider models selectable filter + default efforts
        {
            Map<String, Object> v = byId.get("set-02-provider-model-effort");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            ProjectModels.ProviderModelsOption opt = ProjectModels.parseProviderModels(
                JsonWriter.stringify(in.get("providerModelsPayload"))
            );
            List<String> usableIds = new ArrayList<>();
            for (ProjectModels.ProviderChoice p : opt.usableProviders()) usableIds.add(p.id());
            check(usableIds.equals(strList(exp.get("usableVisibleProviderIds"))), "set-02 usableVisibleProviderIds");
            check(opt.effectiveEffortLevels().equals(strList(exp.get("agyDefaultEfforts"))), "set-02 agyDefaultEfforts");
            ProjectModels.ProviderModelsOption emptyEff = new ProjectModels.ProviderModelsOption("antigravity", "", "", List.of(), List.of(), List.of());
            check(emptyEff.effectiveEffortLevels().equals(strList(exp.get("defaultFallbackEfforts"))), "set-02 default fallback efforts");
            receipt.add("set-02-provider-model-effort");
        }

        // set-03: unknown context window & clamp [100k, 1M]
        {
            Map<String, Object> v = byId.get("set-03-unknown-context-window");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            check(SettingsProviderModels.AutoCompactMath.MIN_TOKENS == MiniJson.numInt(exp, "minTokens", 0)
                && SettingsProviderModels.AutoCompactMath.MAX_TOKENS == MiniJson.numInt(exp, "maxTokens", 0),
                "set-03 min/max token bounds");
            for (Object co : MiniJson.asArr(in.get("clampCases"))) {
                Map<String, Object> c = MiniJson.asObj(co);
                int raw = MiniJson.numInt(c, "raw", 0);
                int want = MiniJson.numInt(c, "expected", 0);
                int wantFlag = MiniJson.numInt(c, "clampedFlag", 0);
                check(SettingsDeviceModels.clampAutoCompact(raw) == want, "set-03 clampAutoCompact(" + raw + ")");
                SettingsProviderModels.AutoCompactMath.ManualParseResult mr =
                    SettingsProviderModels.AutoCompactMath.parseManualInput(String.valueOf(raw));
                check(mr.value() != null && mr.value() == want && mr.clampedFlag() == wantFlag,
                    "set-03 parseManualInput(" + raw + ")");
            }
            check(SettingsDeviceModels.clampAutoCompact(0) == MiniJson.numInt(exp, "clearedJavaValue", 0), "set-03 clear 0");
            for (Object dObj : MiniJson.asArr(in.get("displayCases"))) {
                Map<String, Object> dc = MiniJson.asObj(dObj);
                SettingsProviderModels.AutoCompactMath.DisplayState ds = SettingsProviderModels.AutoCompactMath.resolveDisplay(
                    MiniJson.numInt(dc, "win", 0), MiniJson.numInt(dc, "set", 0),
                    MiniJson.numInt(dc, "def", 0), MiniJson.bool(dc, "acp", false)
                );
                check(MiniJson.str(dc, "expectedMode", "").equals(ds.mode().name())
                    && ds.showSlider() == MiniJson.bool(dc, "showSlider", false)
                    && ds.showClear() == MiniJson.bool(dc, "showClear", false),
                    "set-03 display mode " + ds.mode());
            }
            receipt.add("set-03-unknown-context-window");
        }

        // set-04: sched fx:null -> fxRate=0.0 & USD formatting
        {
            Map<String, Object> v = byId.get("set-04-sched-fx-null");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            SchedModels.SchedList list = SchedModels.parseSchedList(JsonWriter.stringify(in.get("schedListPayload")));
            check(list.fxRate() == 0.0, "set-04 fx:null parses to fxRate=0.0");
            double usd = ((Number) in.get("sampleUsd")).doubleValue();
            check(MiniJson.str(exp, "formattedZhCost", "").equals(SchedModels.formatCost(usd, list.fxRate(), true)),
                "set-04 formatCost falls back to USD");
            receipt.add("set-04-sched-fx-null");
        }

        // set-05: maxConcurrency omitted vs explicit blank clear vs range & allowWorkflow absent
        {
            Map<String, Object> v = byId.get("set-05-max-concurrency-empty-vs-omitted");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            check(ProviderKeyFormRules.OPENAI_MAX_CONCURRENCY_DEFAULT == MiniJson.numInt(exp, "defaultMaxConcurrency", 0)
                && ProviderKeyFormRules.OPENAI_MAX_CONCURRENCY_MIN == MiniJson.numInt(exp, "minMaxConcurrency", 0)
                && ProviderKeyFormRules.OPENAI_MAX_CONCURRENCY_MAX == MiniJson.numInt(exp, "maxMaxConcurrency", 0),
                "set-05 maxConcurrency constants");
            SettingsProviderModels.ProviderEntry baseProv = SettingsProviderModels.parseProviderEntry(MiniJson.asObj(in.get("baseProvider")));
            check(baseProv != null && baseProv.maxConcurrency() == 9, "set-05 parse baseProvider maxConcurrency=9");
            for (Object iv : MiniJson.asArr(in.get("validValues"))) {
                int val = ((Number) iv).intValue();
                ProviderKeyFormRules.ConcurrencySpec spec = ProviderKeyFormRules.parseMaxConcurrencySpec(String.valueOf(val));
                check(spec.isValid() && spec.value() == val, "set-05 valid maxConcurrency=" + val);
            }
            for (Object bv : MiniJson.asArr(in.get("invalidValues"))) {
                String raw = String.valueOf(bv);
                ProviderKeyFormRules.ConcurrencySpec spec = ProviderKeyFormRules.parseMaxConcurrencySpec(raw);
                check(spec.isInvalid(), "set-05 invalid maxConcurrency=" + raw);
                SettingsProviderModels.KeyFormDraft badDraft = new SettingsProviderModels.KeyFormDraft(
                    baseProv.id(), "", baseProv.baseUrl(), baseProv.defaultModel(), "", "", "", "", false, raw
                );
                SettingsProviderModels.SavePayloadResult badRes = ProviderKeyFormRules.buildSavePayload(badDraft, baseProv, true);
                check(!badRes.ok() && MiniJson.str(exp, "errorCode", "").equals(badRes.errorMessage()),
                    "set-05 buildSavePayload rejects invalid maxConcurrency=" + raw);
            }
            // Unchanged maxConcurrency ("9") must omit maxConcurrency from payload
            SettingsProviderModels.KeyFormDraft unchanged = SettingsProviderModels.KeyFormDraft.fromProvider(baseProv);
            SettingsProviderModels.SavePayloadResult omitRes = ProviderKeyFormRules.buildSavePayload(unchanged, baseProv, true);
            check(omitRes.ok() && !omitRes.body().containsKey("maxConcurrency") && !omitRes.body().containsKey("allowWorkflow"),
                "set-05 unchanged omits maxConcurrency and never emits allowWorkflow");
            // Blank string clears explicitly with maxConcurrency: null
            SettingsProviderModels.KeyFormDraft blankClear = new SettingsProviderModels.KeyFormDraft(
                baseProv.id(), "", baseProv.baseUrl(), baseProv.defaultModel(), "", "", "", "", false,
                MiniJson.str(in, "blankClearValue", "   ")
            );
            SettingsProviderModels.SavePayloadResult clrRes = ProviderKeyFormRules.buildSavePayload(blankClear, baseProv, true);
            check(clrRes.ok() && clrRes.body().containsKey("maxConcurrency") && clrRes.body().get("maxConcurrency") == null
                && !clrRes.body().containsKey("allowWorkflow"),
                "set-05 blank clear emits explicit maxConcurrency:null and keeps allowWorkflow absent");
            receipt.add("set-05-max-concurrency-empty-vs-omitted");
        }

        // set-06: settings 200 echo, 409 busy, malformed array, 200 with error
        {
            Map<String, Object> v = byId.get("set-06-settings-409-and-echo");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            String echoJson = JsonWriter.stringify(in.get("echoResponse"));
            SettingsEnvelope.EnvelopeVerdict okEv = SettingsEnvelope.evaluate(
                echoJson, 200, "", SettingsEnvelope.ResponseContract.EXPLICIT_OK
            );
            check(okEv.ok(), "set-06 200 echo passes SettingsEnvelope");
            SettingsDeviceModels.CoreSettings cs = SettingsDeviceModels.parseCoreSettingsFromObject(okEv.root());
            check(MiniJson.str(exp, "echoModel", "").equals(cs.model())
                && MiniJson.str(exp, "echoPerm", "").equals(cs.permissionMode())
                && MiniJson.str(exp, "echoEffort", "").equals(cs.effort())
                && MiniJson.numInt(exp, "echoCompact", 0) == cs.autoCompactWindow()
                && MiniJson.numInt(exp, "echoMaxParallel", 0) == cs.maxParallel()
                && MiniJson.bool(exp, "echoIdleCompaction", true) == cs.idleCompaction(),
                "set-06 CoreSettings parses nested echo faithfully");

            Map<String, Object> busy = MiniJson.asObj(in.get("busyConflictResponse"));
            SettingsEnvelope.EnvelopeVerdict busyEv = SettingsEnvelope.evaluate(
                JsonWriter.stringify(busy.get("body")), MiniJson.numInt(busy, "status", 409), "",
                SettingsEnvelope.ResponseContract.EXPLICIT_OK
            );
            check(!busyEv.ok() && busyEv.isConflict() && MiniJson.str(exp, "busyErrorCode", "").equals(busyEv.errorCode()),
                "set-06 409 busy conflict verdict");

            SettingsEnvelope.EnvelopeVerdict arrEv = SettingsEnvelope.evaluate(
                MiniJson.str(in, "malformedArrayBody", "[]"), 200, "", SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR
            );
            check(!arrEv.ok(), "set-06 array root rejected");

            SettingsEnvelope.EnvelopeVerdict err200 = SettingsEnvelope.evaluate(
                MiniJson.str(in, "errorIn200Body", ""), 200, "", SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR
            );
            check(!err200.ok(), "set-06 top-level error in 200 rejected");
            receipt.add("set-06-settings-409-and-echo");
        }

        // set-07: exec-mode targetSdk>=29 must:true -> directDisabled
        {
            Map<String, Object> v = byId.get("set-07-exec-mode-target-sdk");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            SettingsDeviceModels.ExecModeStatus st = SettingsDeviceModels.parseExecMode(
                JsonWriter.stringify(in.get("getPayload"))
            );
            check(st.must() == MiniJson.bool(exp, "must", true)
                && st.directDisabled() == MiniJson.bool(exp, "directDisabled", true)
                && st.modes().equals(strList(exp.get("allowedModes"))),
                "set-07 exec-mode targetSdk>=29 disables direct");
            receipt.add("set-07-exec-mode-target-sdk");
        }
    }

    private static void verifyProjectsDomain(Map<String, Object> sp, List<String> receipt) {
        Map<String, Map<String, Object>> byId = indexById(sp.get("projects"));

        // proj-01: move API + SSE parity, percent-decoding, foreground vs background sid
        {
            Map<String, Object> v = byId.get("proj-01-move-api-and-sse-parity");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            NativeStreamEvent ev = StreamEventCodec.decodeStreamEventObj(MiniJson.asObj(in.get("sseEvent")));
            check(ev instanceof NativeStreamEvent.SessionsChanged sc
                && MiniJson.str(exp, "sseOp", "").equals(sc.op())
                && strList(exp.get("sseIds")).equals(sc.ids())
                && MiniJson.str(exp, "sseCwd", "").equals(sc.cwd()),
                "proj-01 SSE sessions_changed(move) parity");
            check(MiniJson.str(exp, "decodedSid", "").equals(
                WorkspaceDirPolicy.parseMovedSessionIdFromApiPath(MiniJson.str(in, "encodedApiPath", ""))),
                "proj-01 parseMovedSessionIdFromApiPath decodedSid");
            check(MiniJson.str(exp, "decodedPlusSpaceSid", "").equals(
                WorkspaceDirPolicy.parseMovedSessionIdFromApiPath(MiniJson.str(in, "encodedPlusSpaceApiPath", ""))),
                "proj-01 parseMovedSessionIdFromApiPath preserves literal '+' and decodes '%20'");
            String sid = MiniJson.str(in, "sid", "");
            check(WorkspaceDirPolicy.shouldApplyMovedProjectToActive(sid, MiniJson.str(in, "foregroundSid", ""))
                == MiniJson.bool(exp, "appliesToForeground", true), "proj-01 foreground sid applies");
            check(WorkspaceDirPolicy.shouldApplyMovedProjectToActive(sid, MiniJson.str(in, "backgroundSid", ""))
                == MiniJson.bool(exp, "appliesToBackground", false), "proj-01 background sid ignored");
            receipt.add("proj-01-move-api-and-sse-parity");
        }

        // proj-02: create project instrSkipped, slugName, duplicate 409
        {
            Map<String, Object> v = byId.get("proj-02-create-duplicate-and-where");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            check(MiniJson.str(exp, "slug", "").equals(ProjectModels.slugName(MiniJson.str(in, "rawName", ""))),
                "proj-02 slugName parity");
            ProjectModels.CreateProjectData cpd = ProjectModels.parseCreateProject(
                JsonWriter.stringify(in.get("createPayload"))
            );
            check(cpd.instrSkipped() == MiniJson.bool(exp, "instrSkipped", true) && !cpd.project().id().isEmpty(),
                "proj-02 parseCreateProject instrSkipped");
            Map<String, Object> dup = MiniJson.asObj(in.get("duplicateConflict"));
            SettingsEnvelope.EnvelopeVerdict dv = SettingsEnvelope.evaluate(
                JsonWriter.stringify(dup.get("body")), MiniJson.numInt(dup, "status", 409), "",
                SettingsEnvelope.ResponseContract.EXPLICIT_OK
            );
            check(!dv.ok() && dv.isConflict() == MiniJson.bool(exp, "envelopeIsConflict", true), "proj-02 duplicate 409");
            receipt.add("proj-02-create-duplicate-and-where");
        }

        // proj-03: DELETE ?withDir=1 recognition & path decode
        {
            Map<String, Object> v = byId.get("proj-03-delete-with-dir");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            String withDirApi = MiniJson.str(in, "withDirApiPath", "");
            String withoutDirApi = MiniJson.str(in, "withoutDirApiPath", "");
            check(WorkspaceDirPolicy.isProjectDeleteWithDirApi(withDirApi) == MiniJson.bool(exp, "withDirRecognized", true),
                "proj-03 withDir=1 recognized");
            check(WorkspaceDirPolicy.isProjectDeleteWithDirApi(withoutDirApi) == MiniJson.bool(exp, "withoutDirRecognized", false),
                "proj-03 withDir=0 not treated as withDir");
            check(MiniJson.str(exp, "decodedDeletedPath", "").equals(WorkspaceDirPolicy.parseDeletedProjectDirFromApiPath(withDirApi)),
                "proj-03 decodedDeletedPath");
            check(MiniJson.str(exp, "normalizedAlias", "").equals(WorkspaceDirPolicy.normStoragePath(MiniJson.str(in, "sdcardAlias", ""))),
                "proj-03 /sdcard alias normalized");
            receipt.add("proj-03-delete-with-dir");
        }

        // proj-04: anchored older page does not jump & active project cwd not overwritten by global workspace
        {
            Map<String, Object> v = byId.get("proj-04-anchored-page-stability");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            String activeSid = MiniJson.str(in, "activeSid", "");
            String activeCwd = MiniJson.str(in, "activeProjectCwd", "");
            String globalWs = MiniJson.str(in, "globalWorkspace", "");
            String draftPath = MiniJson.str(in, "draftProjectPath", "");
            check(MiniJson.str(exp, "activeSessionIgnoresGlobalWorkspace", "").equals(
                WorkspaceDirPolicy.resolveDetectedGlobalWorkspace(activeSid, activeCwd, "", globalWs)),
                "proj-04 active project session ignores global workspace");
            check(MiniJson.str(exp, "draftProjectIgnoresGlobalWorkspace", "").equals(
                WorkspaceDirPolicy.resolveDetectedGlobalWorkspace("", "", draftPath, globalWs)),
                "proj-04 draft project ignores global workspace");
            check(MiniJson.str(exp, "blankNoDraftUsesGlobalWorkspace", "").equals(
                WorkspaceDirPolicy.resolveDetectedGlobalWorkspace("", "", "", globalWs)),
                "proj-04 blank no-draft uses global workspace");
            ChatState anchored = ChatState.initial(150L, activeSid, "Anchored")
                .withInitialPage(mkPage("2000:0", true, List.of(mkPara("b2", "m2", "new")), "", false))
                .withOlderPage(mkPage("1000:0", false, List.of(mkPara("b1", "m1", "old")), "", false));
            ChatState refreshed = anchored.withRefreshedInitialPage(
                mkPage("3000:0", true, List.of(mkPara("b3", "m3", "bg")), "", false)
            );
            check(refreshed.pages().size() == anchored.pages().size()
                && refreshed.blocks().equals(anchored.blocks())
                && refreshed.oldestCursor().equals(anchored.oldestCursor()),
                "proj-04 anchored multi-page does not jump on background refresh");
            receipt.add("proj-04-anchored-page-stability");
        }
    }

    private static void verifyCodexStreamEvent(String id, Map<String, Object> evDef, String wantClass) {
        String evType = MiniJson.str(evDef, "type", "");
        Map<String, Object> sample = MiniJson.asObj(evDef.get("sample"));
        Map<String, Object> projected = MiniJson.asObj(evDef.get("projectedSample"));
        switch (evType) {
            case "plan_delta" -> {
                String msgId = "live:r-cdx-1:a1";
                Map<String, Object> paraBlk = new LinkedHashMap<>();
                paraBlk.put("blockId", msgId + ":s0b0");
                paraBlk.put("msgId", msgId);
                paraBlk.put("role", "assistant");
                paraBlk.put("type", MiniJson.str(evDef, "expectedBlockType", "paragraph"));
                paraBlk.put("variant", "list");
                paraBlk.put("marker", "1.");
                paraBlk.put("text", "Inspect contract manifest");
                paraBlk.put("spans", List.of());
                Map<String, Object> patchFrame = new LinkedHashMap<>();
                patchFrame.put("type", "patch_blocks");
                patchFrame.put("sessionId", MiniJson.str(sample, "sessionId", ""));
                patchFrame.put("runId", MiniJson.str(sample, "runId", ""));
                patchFrame.put("msgId", msgId);
                patchFrame.put("schemaEpoch", 1);
                patchFrame.put("fromIndex", 0);
                patchFrame.put("deleteCount", 0);
                patchFrame.put("blocks", List.of(paraBlk));
                NativeStreamEvent decoded = StreamEventCodec.decodeStreamEventObj(patchFrame);
                check(wantClass.equals(decoded.getClass().getSimpleName()) && decoded instanceof NativeStreamEvent.PatchBlocks,
                    id + " decodes PatchBlocks");
                BlockReducer.Document doc = BlockReducer.applyEvent(new BlockReducer.Document(1, List.of(), Map.of()), decoded);
                check(doc.blocks().size() == 1 && doc.blocks().get(0) instanceof ParagraphBlock pb
                    && "list".equals(pb.variant()) && "1.".equals(pb.marker()) && pb.text().contains("Inspect contract manifest"),
                    id + " BlockReducer applies plan Markdown ParagraphBlock");
            }
            case "plan_steps" -> {
                NativeStreamEvent decoded = StreamEventCodec.decodeStreamEventObj(projected);
                check(wantClass.equals(decoded.getClass().getSimpleName())
                    && decoded instanceof NativeStreamEvent.TasksUpdate tu
                    && MiniJson.str(sample, "sessionId", "").equals(tu.sessionId())
                    && tu.tasks().size() == 2
                    && "completed".equals(tu.tasks().get(0).status())
                    && "in_progress".equals(tu.tasks().get(1).status()),
                    id + " projected tasks frame decodes TasksUpdate");
            }
            case "codex_diff" -> {
                String msgId = "live:r-cdx-1:a1";
                Map<String, Object> diffNote = new LinkedHashMap<>();
                diffNote.put("blockId", msgId + ":note:diff:turn-1");
                diffNote.put("msgId", msgId);
                diffNote.put("role", "note");
                diffNote.put("type", "note");
                diffNote.put("noteKey", "diff:turn-1");
                diffNote.put("kind", "diff");
                diffNote.put("text", "变更摘要 · 1 个文件 (+1 -1)");
                Map<String, Object> diffCode = new LinkedHashMap<>();
                diffCode.put("blockId", msgId + ":diff:turn-1");
                diffCode.put("msgId", msgId);
                diffCode.put("role", "assistant");
                diffCode.put("type", "code");
                diffCode.put("lang", "diff");
                diffCode.put("code", MiniJson.str(sample, "diff", ""));
                diffCode.put("tokens", List.of());
                diffCode.put("closed", true);
                diffCode.put("lineCount", 5);
                diffCode.put("truncated", false);
                Map<String, Object> patchFrame = new LinkedHashMap<>();
                patchFrame.put("type", "patch_blocks");
                patchFrame.put("sessionId", MiniJson.str(sample, "sessionId", ""));
                patchFrame.put("runId", MiniJson.str(sample, "runId", ""));
                patchFrame.put("msgId", msgId);
                patchFrame.put("schemaEpoch", 1);
                patchFrame.put("fromIndex", 0);
                patchFrame.put("deleteCount", 0);
                patchFrame.put("blocks", List.of(diffNote, diffCode));
                NativeStreamEvent decoded = StreamEventCodec.decodeStreamEventObj(patchFrame);
                check(wantClass.equals(decoded.getClass().getSimpleName()) && decoded instanceof NativeStreamEvent.PatchBlocks,
                    id + " decodes PatchBlocks");
                BlockReducer.Document doc = BlockReducer.applyEvent(new BlockReducer.Document(1, List.of(), Map.of()), decoded);
                check(doc.blocks().size() == 2
                    && doc.blocks().get(0) instanceof NoteBlock nb && "diff".equals(nb.kind())
                    && doc.blocks().get(1) instanceof CodeBlock cb && "diff".equals(cb.lang()) && cb.code().contains("+new"),
                    id + " BlockReducer applies diff NoteBlock + CodeBlock");
            }
            case "command_delta" -> {
                String msgId = "live:r-cdx-1:a1";
                String tgId = msgId + ":tg0";
                String toolId = MiniJson.str(sample, "id", "toolu_cmd_1");
                String delta = MiniJson.str(sample, "delta", "");
                ToolEntry initialEntry = new ToolEntry(toolId, "tool", "Bash", "npm test", "npm test", "", "running");
                ToolGroupBlock initialGroup = new ToolGroupBlock(tgId, msgId, "assistant", "Tools", "npm test", "running", false, List.of(initialEntry));
                Map<String, Object> ep = new LinkedHashMap<>();
                ep.put("id", toolId);
                ep.put("outputPreview", delta);
                Map<String, Object> updFrame = new LinkedHashMap<>();
                updFrame.put("type", "update_block");
                updFrame.put("sessionId", MiniJson.str(sample, "sessionId", ""));
                updFrame.put("runId", MiniJson.str(sample, "runId", ""));
                updFrame.put("msgId", msgId);
                updFrame.put("schemaEpoch", 1);
                updFrame.put("blockId", tgId);
                updFrame.put("patch", Map.of("entryPatches", List.of(ep)));
                NativeStreamEvent decoded = StreamEventCodec.decodeStreamEventObj(updFrame);
                check(wantClass.equals(decoded.getClass().getSimpleName()) && decoded instanceof NativeStreamEvent.UpdateBlock,
                    id + " decodes UpdateBlock");
                BlockReducer.Document doc = BlockReducer.applyEvent(
                    new BlockReducer.Document(1, List.of(initialGroup), Map.of()), decoded
                );
                check(doc.blocks().size() == 1 && doc.blocks().get(0) instanceof ToolGroupBlock tg
                    && tg.items().size() == 1 && delta.equals(tg.items().get(0).outputPreview()),
                    id + " BlockReducer merges command_delta entryPatch");
            }
            case "context_compacted" -> {
                NativeStreamEvent decoded = StreamEventCodec.decodeStreamEventObj(projected);
                check(wantClass.equals(decoded.getClass().getSimpleName())
                    && decoded instanceof NativeStreamEvent.Compacted comp
                    && MiniJson.str(sample, "sessionId", "").equals(comp.sessionId())
                    && comp.postTokens() == MiniJson.numInt(sample, "post", -1),
                    id + " projected compacted frame decodes Compacted with postTokens");
            }
            case "compact_recommended" -> {
                NativeStreamEvent decoded = StreamEventCodec.decodeStreamEventObj(sample);
                check(wantClass.equals(decoded.getClass().getSimpleName())
                    && decoded instanceof NativeStreamEvent.Heartbeat hb
                    && "compact_recommended".equals(hb.rawType()),
                    id + " non-passthrough compact_recommended degrades safely to Heartbeat");
            }
            default -> throw new AssertionError("Unhandled codex event type: " + evType);
        }
    }

    private static void verifyCodexDomain(Map<String, Object> cdx, List<String> receipt) {
        Map<String, Map<String, Object>> permById = indexById(cdx.get("permAnswer"));
        Map<String, Map<String, Object>> apiById = indexById(cdx.get("codexApi"));

        // cdx-perm-01: command/file approval behavior=allow|deny + always + serverEpoch & humanCheckpoint guard
        {
            Map<String, Object> v = permById.get("cdx-perm-01-command-file-approval");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            long ep = MiniJson.numLong(in, "serverEpoch", 2L);
            Map<String, Object> allowOnce = MiniJson.asObj(in.get("allowOnceBody"));
            Map<String, Object> allowSess = MiniJson.asObj(in.get("allowSessionBody"));
            Map<String, Object> denyBody = MiniJson.asObj(in.get("denyBody"));
            Map<String, Object> legacyBad = MiniJson.asObj(in.get("legacyBrokenDecisionBody"));
            check("allow".equals(MiniJson.str(allowOnce, "behavior", "")) && !MiniJson.bool(allowOnce, "always", true)
                && MiniJson.numLong(allowOnce, "serverEpoch", 0L) == ep, "cdx-perm-01 allowOnce wire schema");
            check("allow".equals(MiniJson.str(allowSess, "behavior", "")) && MiniJson.bool(allowSess, "always", false)
                && MiniJson.numLong(allowSess, "serverEpoch", 0L) == ep, "cdx-perm-01 allowSession wire schema");
            check("deny".equals(MiniJson.str(denyBody, "behavior", "")) && !MiniJson.bool(denyBody, "always", true)
                && MiniJson.numLong(denyBody, "serverEpoch", 0L) == ep, "cdx-perm-01 deny wire schema");
            check(!legacyBad.containsKey("behavior") && "approve".equals(MiniJson.str(legacyBad, "decision", "")),
                "cdx-perm-01 legacy broken decision fixture omits behavior");

            // R2-C-P0-01: 经 LiveStatusCodec + BlockCodec 真实解码链路验证 serverEpoch/hasAlways/isHumanCheckpoint/cwd/reason
            String cmdStr = MiniJson.str(in, "command", "npm test");
            String cwdStr = MiniJson.str(in, "cwd", "/workspace/demo");
            LiveStatusModels.PendingPermInfo decodedLiveNorm = LiveStatusCodec.decodeSinglePerm("r-cdx-1", MiniJson.asObj(MiniJson.parse(
                JsonWriter.stringify(Map.of(
                    "id", "perm_cmd_once", "tool", "ApplyPatch", "serverEpoch", ep,
                    "hasAlways", true, "isHumanCheckpoint", false, "cwd", cwdStr, "reason", "Edit file",
                    "suggestions", List.of(Map.of("type", "addRules", "rules", List.of(Map.of("toolName", "ApplyPatch")))),
                    "input", Map.of("cwd", cwdStr, "reason", "Edit file")
                ))
            )));
            LiveStatusModels.PendingPermInfo decodedLiveCp = LiveStatusCodec.decodeSinglePerm("r-cdx-1", MiniJson.asObj(MiniJson.parse(
                JsonWriter.stringify(Map.of(
                    "id", "perm_cmd_guard", "tool", "Bash", "serverEpoch", ep,
                    "hasAlways", false, "isHumanCheckpoint", true, "cwd", cwdStr, "reason", "Guarded",
                    "input", Map.of("command", cmdStr, "cwd", cwdStr)
                ))
            )));
            PermCardBlock decodedBlkCp = (PermCardBlock) BlockCodec.decodeBlock(MiniJson.asObj(MiniJson.parse(
                JsonWriter.stringify(Map.ofEntries(
                    Map.entry("type", "perm_card"), Map.entry("blockId", "b-cdx-1"), Map.entry("msgId", "m-cdx-1"),
                    Map.entry("role", "assistant"), Map.entry("permId", "perm_cmd_guard"), Map.entry("toolName", "Bash"),
                    Map.entry("summary", cmdStr), Map.entry("detail", "{truncated"), Map.entry("decision", ""),
                    Map.entry("resolved", false), Map.entry("serverEpoch", ep), Map.entry("hasAlways", false),
                    Map.entry("isHumanCheckpoint", true), Map.entry("cwd", cwdStr), Map.entry("reason", "Guarded")
                ))
            )));
            check(decodedLiveNorm != null && decodedLiveNorm.serverEpoch() == ep && decodedLiveNorm.hasAlways()
                && !decodedLiveNorm.isHumanCheckpoint() && cwdStr.equals(decodedLiveNorm.cwd())
                && decodedLiveNorm.isQuickAllowable() && decodedLiveNorm.isSimpleBatchAllowable(),
                "cdx-perm-01 LiveStatusCodec decodes normal Codex approval with full metadata");
            check(decodedLiveCp != null && decodedLiveCp.serverEpoch() == ep && !decodedLiveCp.hasAlways()
                && decodedLiveCp.isHumanCheckpoint() && cwdStr.equals(decodedLiveCp.cwd())
                && !decodedLiveCp.isQuickAllowable() && !decodedLiveCp.isSimpleBatchAllowable()
                && decodedBlkCp.serverEpoch() == ep && Boolean.FALSE.equals(decodedBlkCp.hasAlways())
                && decodedBlkCp.isHumanCheckpoint() && cwdStr.equals(decodedBlkCp.cwd()),
                "cdx-perm-01 LiveStatusCodec + BlockCodec propagate humanCheckpoint & no-always guard");

            CodexLoginModels.ApprovalElicitationCard normalCard = new CodexLoginModels.ApprovalElicitationCard(
                decodedLiveNorm.id(), decodedLiveNorm.serverEpoch(), CodexLoginModels.ApprovalLifecycle.PENDING,
                decodedLiveNorm.tool(), decodedLiveNorm.reason(), "", decodedLiveNorm.cwd(),
                decodedLiveNorm.isHumanCheckpoint(), List.of(),
                CodexLoginModels.FileDiffPreview.unified("--- a/x\n+++ b/x\n+b", 1, 0), List.of()
            );
            CodexLoginModels.ApprovalElicitationCard checkpointCard = new CodexLoginModels.ApprovalElicitationCard(
                decodedBlkCp.permId(), decodedBlkCp.serverEpoch(), CodexLoginModels.ApprovalLifecycle.PENDING,
                decodedBlkCp.toolName(), decodedBlkCp.reason(), cmdStr, decodedBlkCp.cwd(),
                decodedBlkCp.isHumanCheckpoint() || !decodedLiveCp.hasAlways(), List.of("high · sensitive"),
                null, List.of()
            );
            check(normalCard.canApproveForSession(ep) == MiniJson.bool(exp, "normalCardCanApproveForSession", true),
                "cdx-perm-01 normal approval card allows session grant");
            check(checkpointCard.canApproveForSession(ep) == MiniJson.bool(exp, "humanCheckpointCanApproveForSession", false),
                "cdx-perm-01 humanCheckpoint card forbids session grant");
            receipt.add("cdx-perm-01-command-file-approval");
        }

        // cdx-perm-02: stale serverEpoch -> CodexSessionGuard + ApprovalElicitationCard + SettingsEnvelope 409
        {
            Map<String, Object> v = permById.get("cdx-perm-02-stale-server-epoch");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            long reqEp = MiniJson.numLong(in, "requestServerEpoch", 1L);
            long curEp = MiniJson.numLong(in, "currentServerEpoch", 2L);
            LiveStatusModels.PendingPermInfo decodedStaleLive = LiveStatusCodec.decodeSinglePerm("r-cdx-2", MiniJson.asObj(MiniJson.parse(
                JsonWriter.stringify(Map.of(
                    "id", "perm_stale_1", "tool", "Bash", "serverEpoch", reqEp, "cwd", "/ws",
                    "input", Map.of("command", "npm test", "cwd", "/ws")
                ))
            )));
            PermCardBlock decodedStaleBlk = (PermCardBlock) BlockCodec.decodeBlock(MiniJson.asObj(MiniJson.parse(
                JsonWriter.stringify(Map.ofEntries(
                    Map.entry("type", "perm_card"), Map.entry("blockId", "b-cdx-2"), Map.entry("msgId", "m-cdx-2"),
                    Map.entry("role", "assistant"), Map.entry("permId", "perm_stale_1"), Map.entry("toolName", "Bash"),
                    Map.entry("summary", "npm test"), Map.entry("detail", "npm test"), Map.entry("decision", ""),
                    Map.entry("resolved", false), Map.entry("serverEpoch", reqEp), Map.entry("cwd", "/ws")
                ))
            )));
            check(decodedStaleLive != null && decodedStaleLive.serverEpoch() == reqEp && decodedStaleBlk.serverEpoch() == reqEp,
                "cdx-perm-02 LiveStatusCodec + BlockCodec preserve requestServerEpoch");
            CodexSessionGuard.GuardVerdict verdict = CodexSessionGuard.checkApprovalEpoch(decodedStaleLive.serverEpoch(), curEp);
            check(!verdict.allowed()
                && MiniJson.str(exp, "javaBlockReason", "").equals(verdict.reason().name()),
                "cdx-perm-02 checkApprovalEpoch blocks stale epoch");
            CodexLoginModels.ApprovalElicitationCard staleCard = new CodexLoginModels.ApprovalElicitationCard(
                decodedStaleBlk.permId(), decodedStaleBlk.serverEpoch(), CodexLoginModels.ApprovalLifecycle.PENDING,
                decodedStaleBlk.toolName(), "", "npm test", decodedStaleBlk.cwd(), false, List.of(), null, List.of()
            );
            check(staleCard.isExpiredByRestart(curEp) == MiniJson.bool(exp, "cardExpiredByRestart", true)
                && staleCard.canApproveForSession(curEp) == MiniJson.bool(exp, "cardCanApproveForSession", false),
                "cdx-perm-02 stale ApprovalElicitationCard expires on restart");
            Map<String, Object> cr = MiniJson.asObj(in.get("conflictResponse"));
            SettingsEnvelope.EnvelopeVerdict ev = SettingsEnvelope.evaluate(
                JsonWriter.stringify(cr.get("body")), MiniJson.numInt(cr, "status", 409), "",
                SettingsEnvelope.ResponseContract.EXPLICIT_OK
            );
            check(!ev.ok() && ev.isConflict() && MiniJson.str(exp, "errorCode", "").equals(ev.errorCode()),
                "cdx-perm-02 409 stale_epoch envelope verdict");
            receipt.add("cdx-perm-02-stale-server-epoch");
        }

        // cdx-perm-03: item/tool/requestUserInput nested answers + required validation + no session grant
        {
            Map<String, Object> v = permById.get("cdx-perm-03-request-user-input");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            long ep = MiniJson.numLong(in, "serverEpoch", 2L);
            LiveStatusModels.PendingPermInfo ruiLive = LiveStatusCodec.decodeSinglePerm("r-cdx-3", MiniJson.asObj(MiniJson.parse(
                JsonWriter.stringify(Map.of(
                    "id", "perm_rui_1", "tool", "item/tool/requestUserInput", "serverEpoch", ep,
                    "hasAlways", false, "isHumanCheckpoint", true,
                    "input", Map.of("questions", MiniJson.asArr(in.get("questions")))
                ))
            )));
            PermCardBlock ruiBlk = (PermCardBlock) BlockCodec.decodeBlock(MiniJson.asObj(MiniJson.parse(
                JsonWriter.stringify(Map.ofEntries(
                    Map.entry("type", "perm_card"), Map.entry("blockId", "b-cdx-3"), Map.entry("msgId", "m-cdx-3"),
                    Map.entry("role", "assistant"), Map.entry("permId", "perm_rui_1"),
                    Map.entry("toolName", "item/tool/requestUserInput"), Map.entry("summary", ""), Map.entry("detail", "{}"),
                    Map.entry("decision", ""), Map.entry("resolved", false), Map.entry("serverEpoch", ep),
                    Map.entry("hasAlways", false), Map.entry("isHumanCheckpoint", true)
                ))
            )));
            check(ruiLive != null && ruiLive.isAsk() && ruiLive.serverEpoch() == ep && !ruiLive.hasAlways()
                && ruiLive.isHumanCheckpoint() && !ruiLive.isQuickAllowable() && !ruiLive.isSimpleBatchAllowable()
                && ruiLive.questions().size() == 2 && ruiBlk.serverEpoch() == ep && ruiBlk.isHumanCheckpoint(),
                "cdx-perm-03 LiveStatusCodec + BlockCodec decode requestUserInput as non-batchable checkpoint");
            List<CodexLoginModels.ElicitationField> fields = new ArrayList<>();
            for (Object qo : MiniJson.asArr(in.get("questions"))) {
                Map<String, Object> qm = MiniJson.asObj(qo);
                List<String> opts = new ArrayList<>();
                for (Object oo : MiniJson.asArr(qm.get("options"))) opts.add(MiniJson.str(MiniJson.asObj(oo), "label", ""));
                CodexLoginModels.FieldType ft = MiniJson.bool(qm, "multiSelect", false)
                    ? CodexLoginModels.FieldType.MULTI_SELECT : CodexLoginModels.FieldType.SINGLE_SELECT;
                fields.add(new CodexLoginModels.ElicitationField(
                    MiniJson.str(qm, "id", ""), MiniJson.str(qm, "question", ""),
                    ft, MiniJson.bool(qm, "required", true), false, opts, ""
                ));
            }
            CodexLoginModels.ApprovalElicitationCard card = new CodexLoginModels.ApprovalElicitationCard(
                ruiBlk.permId(), ruiLive.serverEpoch(), CodexLoginModels.ApprovalLifecycle.PENDING, "requestUserInput", "",
                "", "", ruiLive.isHumanCheckpoint(), List.of(), null, fields
            );
            check(card.canApproveForSession(ep) == MiniJson.bool(exp, "canApproveForSession", false),
                "cdx-perm-03 requestUserInput forbids session grant");
            check(card.findMissingRequiredLabels(Map.of()).size() == MiniJson.numInt(exp, "missingRequiredWhenEmptyCount", 2),
                "cdx-perm-03 empty answers reports missing required fields");
            check(card.findMissingRequiredLabels(Map.of("q_env", "staging", "q_checks", "lint,test")).isEmpty(),
                "cdx-perm-03 filled answers satisfies required fields");
            Map<String, Object> answerBody = MiniJson.asObj(in.get("answerBody"));
            Map<String, Object> nested = MiniJson.asObj(answerBody.get("answers"));
            check("allow".equals(MiniJson.str(answerBody, "behavior", ""))
                && strList(MiniJson.asObj(nested.get("q_env")).get("answers")).equals(List.of("staging"))
                && strList(MiniJson.asObj(nested.get("q_checks")).get("answers")).equals(List.of("lint", "test")),
                "cdx-perm-03 nested answers wire schema");
            receipt.add("cdx-perm-03-request-user-input");
        }

        // cdx-perm-04: mcpServer/elicitation/request accept+content/decline/cancel + sensitive key flagging
        {
            Map<String, Object> v = permById.get("cdx-perm-04-mcp-elicitation");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            long ep = MiniJson.numLong(in, "serverEpoch", 2L);
            LiveStatusModels.PendingPermInfo elicLive = LiveStatusCodec.decodeSinglePerm("r-cdx-4", MiniJson.asObj(MiniJson.parse(
                JsonWriter.stringify(Map.of(
                    "id", "perm_elic_1", "tool", "mcpServer/elicitation/request", "serverEpoch", ep,
                    "hasAlways", false, "isHumanCheckpoint", true, "reason", MiniJson.str(in, "message", ""),
                    "input", Map.of("message", MiniJson.str(in, "message", ""), "fields", MiniJson.asArr(in.get("fields")))
                ))
            )));
            PermCardBlock elicBlk = (PermCardBlock) BlockCodec.decodeBlock(MiniJson.asObj(MiniJson.parse(
                JsonWriter.stringify(Map.ofEntries(
                    Map.entry("type", "perm_card"), Map.entry("blockId", "b-cdx-4"), Map.entry("msgId", "m-cdx-4"),
                    Map.entry("role", "assistant"), Map.entry("permId", "perm_elic_1"),
                    Map.entry("toolName", "mcpServer/elicitation/request"), Map.entry("summary", ""), Map.entry("detail", "{}"),
                    Map.entry("decision", ""), Map.entry("resolved", false), Map.entry("serverEpoch", ep),
                    Map.entry("hasAlways", false), Map.entry("isHumanCheckpoint", true),
                    Map.entry("reason", MiniJson.str(in, "message", ""))
                ))
            )));
            check(elicLive != null && elicLive.isAsk() && elicLive.serverEpoch() == ep && !elicLive.hasAlways()
                && elicLive.isHumanCheckpoint() && !elicLive.isQuickAllowable() && !elicLive.isSimpleBatchAllowable()
                && elicBlk.serverEpoch() == ep && elicBlk.isHumanCheckpoint()
                && MiniJson.str(in, "message", "").equals(elicBlk.reason()),
                "cdx-perm-04 LiveStatusCodec + BlockCodec decode mcpServer/elicitation/request with full guards");
            List<CodexLoginModels.ElicitationField> fields = new ArrayList<>();
            for (Object fo : MiniJson.asArr(in.get("fields"))) {
                Map<String, Object> fm = MiniJson.asObj(fo);
                String t = MiniJson.str(fm, "type", "text");
                CodexLoginModels.FieldType ft = "boolean".equals(t) ? CodexLoginModels.FieldType.BOOLEAN
                    : ("number".equals(t) ? CodexLoginModels.FieldType.NUMBER : CodexLoginModels.FieldType.TEXT);
                fields.add(new CodexLoginModels.ElicitationField(
                    MiniJson.str(fm, "key", ""), MiniJson.str(fm, "label", ""),
                    ft, MiniJson.bool(fm, "required", false), MiniJson.bool(fm, "sensitive", false), List.of(), ""
                ));
            }
            CodexLoginModels.ApprovalElicitationCard card = new CodexLoginModels.ApprovalElicitationCard(
                elicBlk.permId(), elicLive.serverEpoch(), CodexLoginModels.ApprovalLifecycle.PENDING, "MCP Elicitation",
                elicBlk.reason(), "", "", elicLive.isHumanCheckpoint(), List.of(), null, fields
            );
            check(card.containsSensitiveField() == MiniJson.bool(exp, "containsSensitiveField", true)
                && CodexLoginModels.looksLikeSensitiveKey(MiniJson.str(exp, "sensitiveKeyDetected", "")),
                "cdx-perm-04 auto-detects sensitive elicitation field");
            check(card.canApproveForSession(ep) == MiniJson.bool(exp, "canApproveForSession", false),
                "cdx-perm-04 elicitation forbids session grant");
            Map<String, Object> accBody = MiniJson.asObj(in.get("acceptBody"));
            Map<String, Object> decBody = MiniJson.asObj(in.get("declineBody"));
            Map<String, Object> canBody = MiniJson.asObj(in.get("cancelBody"));
            check("allow".equals(MiniJson.str(accBody, "behavior", "")) && "accept".equals(MiniJson.str(accBody, "action", ""))
                && !MiniJson.asObj(accBody.get("content")).isEmpty(), "cdx-perm-04 accept payload");
            check("deny".equals(MiniJson.str(decBody, "behavior", "")) && "decline".equals(MiniJson.str(decBody, "action", "")),
                "cdx-perm-04 decline payload");
            check("deny".equals(MiniJson.str(canBody, "behavior", "")) && "cancel".equals(MiniJson.str(canBody, "action", "")),
                "cdx-perm-04 cancel payload");
            receipt.add("cdx-perm-04-mcp-elicitation");
        }

        // cdx-api-01: GET /api/codex/login/status nested limits.rateLimits.{primary,secondary}
        {
            Map<String, Object> v = apiById.get("cdx-api-01-login-status-quota");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            String json = JsonWriter.stringify(in.get("responseSample"));
            ComposerModels.QuotaBrief qb = ComposerQuotaCodec.parseLoginQuota(json, MiniJson.str(in, "activeModel", ""), true);
            check(qb.hasData(), "cdx-api-01 QuotaBrief hasData");
            check(Math.round(qb.fiveHourPct()) == MiniJson.numInt(exp, "primaryUsedPercent", -1),
                "cdx-api-01 primary 5h usedPercent");
            check(Math.round(qb.sevenDayPct()) == MiniJson.numInt(exp, "secondaryUsedPercent", -1),
                "cdx-api-01 secondary 7d usedPercent");
            check(Math.round(qb.percent()) == MiniJson.numInt(exp, "maxPercent", -1),
                "cdx-api-01 maxPercent");
            check(qb.warn() == MiniJson.bool(exp, "warning", false)
                && qb.buckets().size() == MiniJson.numInt(exp, "bucketCount", 2)
                && MiniJson.str(exp, "accountLabel", "").equals(qb.accountLabel()),
                "cdx-api-01 buckets and accountLabel");
            receipt.add("cdx-api-01-login-status-quota");
        }

        // cdx-api-02: POST /api/codex/login/device/start + GET /api/codex/login/device/poll
        {
            Map<String, Object> v = apiById.get("cdx-api-02-device-code-start-poll");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            Map<String, Object> start = MiniJson.asObj(in.get("startResponseSample"));
            long t0 = 10_000L;
            CodexLoginModels.DeviceCodeState issued = CodexLoginModels.DeviceCodeState.issued(
                MiniJson.str(start, "deviceAuthId", ""),
                MiniJson.str(start, "userCode", ""),
                MiniJson.str(start, "verificationUri", ""),
                MiniJson.str(start, "verificationUriComplete", ""),
                MiniJson.numLong(start, "expiresInSec", 600L),
                MiniJson.numInt(start, "intervalSec", 5),
                t0
            );
            check(issued.isAwaitingVerification() == MiniJson.bool(exp, "awaitingWithUserCode", true)
                && issued.remainingSeconds(t0 + 120_000L) == MiniJson.numLong(exp, "remainingAfter120s", 480L),
                "cdx-api-02 device code issued state and monotonic countdown");
            CodexLoginModels.DeviceCodeState paused = issued.startPolling(t0 + 5_000L).onBackgroundPause();
            CodexLoginModels.DeviceCodeState resumed = paused.onForegroundResume(t0 + 120_000L);
            check(resumed.phase() == CodexLoginModels.DeviceCodePhase.POLLING && resumed.isAwaitingVerification(),
                "cdx-api-02 survives background pause and resumes polling");
            Map<String, Object> pollOk = MiniJson.asObj(in.get("pollSucceededSample"));
            CodexLoginModels.DeviceCodeState done = resumed.onSucceeded(MiniJson.str(pollOk, "accountLabel", ""));
            check(done.phase() == CodexLoginModels.DeviceCodePhase.SUCCEEDED
                && MiniJson.str(in, "accountEmail", "").equals(done.accountLabel()),
                "cdx-api-02 poll succeeded transitions to SUCCEEDED");
            receipt.add("cdx-api-02-device-code-start-poll");
        }

        // cdx-api-03: POST /api/codex/login/oauth/start (browser OAuth without userCode)
        {
            Map<String, Object> v = apiById.get("cdx-api-03-browser-oauth-awaiting");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            Map<String, Object> start = MiniJson.asObj(in.get("startResponseSample"));
            CodexLoginModels.DeviceCodeState oauthState = CodexLoginModels.DeviceCodeState.issued(
                MiniJson.str(start, "deviceAuthId", ""),
                "",
                MiniJson.str(start, "verificationUri", ""),
                MiniJson.str(start, "authUrl", ""),
                MiniJson.numLong(start, "expiresInSec", 300L),
                MiniJson.numInt(start, "intervalSec", 3),
                5_000L
            );
            check(oauthState.userCode().isEmpty()
                && oauthState.isAwaitingVerification() == MiniJson.bool(exp, "awaitingWithoutUserCode", true)
                && MiniJson.str(exp, "preferredLaunchUri", "").equals(oauthState.preferredLaunchUri()),
                "cdx-api-03 browser OAuth without userCode stays awaiting verification");
            receipt.add("cdx-api-03-browser-oauth-awaiting");
        }

        // cdx-api-04: POST /api/codex/provider/save (relay save, explicit baseUrl="", clearKey=true)
        {
            Map<String, Object> v = apiById.get("cdx-api-04-provider-save-clear");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            Map<String, Object> clearBaseReq = MiniJson.asObj(in.get("clearBaseUrlRequest"));
            Map<String, Object> clearKeyReq = MiniJson.asObj(in.get("clearKeyRequest"));
            check(clearBaseReq.containsKey("baseUrl") && "".equals(MiniJson.str(clearBaseReq, "baseUrl", "nonempty")),
                "cdx-api-04 clearBaseUrlRequest explicitly sends empty baseUrl");
            check(MiniJson.bool(clearKeyReq, "clearKey", false),
                "cdx-api-04 clearKeyRequest explicitly sends clearKey=true");
            SettingsEnvelope.EnvelopeVerdict vSave = SettingsEnvelope.evaluate(
                JsonWriter.stringify(in.get("savedResponseSample")), 200, "", SettingsEnvelope.ResponseContract.EXPLICIT_OK
            );
            SettingsEnvelope.EnvelopeVerdict vClearedBase = SettingsEnvelope.evaluate(
                JsonWriter.stringify(in.get("clearedBaseResponseSample")), 200, "", SettingsEnvelope.ResponseContract.EXPLICIT_OK
            );
            SettingsEnvelope.EnvelopeVerdict vClearedKey = SettingsEnvelope.evaluate(
                JsonWriter.stringify(in.get("clearedKeyResponseSample")), 200, "", SettingsEnvelope.ResponseContract.EXPLICIT_OK
            );
            check(vSave.ok()
                && MiniJson.str(exp, "savedBaseUrl", "").equals(MiniJson.str(vSave.root(), "baseUrl", ""))
                && MiniJson.bool(vSave.root(), "hasKey", false) == MiniJson.bool(exp, "savedHasKey", true),
                "cdx-api-04 saved response DTO");
            check(vClearedBase.ok()
                && MiniJson.str(exp, "clearedBaseUrl", "x").equals(MiniJson.str(vClearedBase.root(), "baseUrl", "x")),
                "cdx-api-04 cleared baseUrl response DTO");
            check(vClearedKey.ok()
                && MiniJson.bool(vClearedKey.root(), "hasKey", true) == MiniJson.bool(exp, "clearedKeyHasKey", false),
                "cdx-api-04 cleared key response DTO");
            receipt.add("cdx-api-04-provider-save-clear");
        }

        // cdx-api-05: POST /api/codex/trim-memory
        {
            Map<String, Object> v = apiById.get("cdx-api-05-trim-memory");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            Map<String, Object> req = MiniJson.asObj(in.get("request"));
            check(MiniJson.str(exp, "level", "").equals(MiniJson.str(req, "level", ""))
                && MiniJson.numInt(req, "androidLevel", -1) == MiniJson.numInt(exp, "androidLevel", 40),
                "cdx-api-05 trim-memory request carries level and androidLevel");
            SettingsEnvelope.EnvelopeVerdict ev = SettingsEnvelope.evaluate(
                JsonWriter.stringify(in.get("responseSample")), 200, "", SettingsEnvelope.ResponseContract.EXPLICIT_OK
            );
            check(ev.ok()
                && MiniJson.str(exp, "level", "").equals(MiniJson.str(ev.root(), "level", ""))
                && MiniJson.numInt(ev.root(), "androidLevel", -1) == MiniJson.numInt(exp, "androidLevel", 40)
                && MiniJson.numLong(ev.root(), "engineEpoch", 0L) >= MiniJson.numLong(exp, "minEngineEpoch", 1L),
                "cdx-api-05 trim-memory response DTO");
            receipt.add("cdx-api-05-trim-memory");
        }

        // cdx-api-06: POST /api/codex/network-reset
        {
            Map<String, Object> v = apiById.get("cdx-api-06-network-reset");
            Map<String, Object> in = MiniJson.asObj(v.get("input"));
            Map<String, Object> exp = MiniJson.asObj(v.get("expected"));
            Map<String, Object> req = MiniJson.asObj(in.get("request"));
            check(MiniJson.str(exp, "reason", "").equals(MiniJson.str(req, "reason", "")),
                "cdx-api-06 network-reset request carries reason");
            SettingsEnvelope.EnvelopeVerdict ev = SettingsEnvelope.evaluate(
                JsonWriter.stringify(in.get("responseSample")), 200, "", SettingsEnvelope.ResponseContract.EXPLICIT_OK
            );
            check(ev.ok()
                && MiniJson.str(exp, "reason", "").equals(MiniJson.str(ev.root(), "reason", ""))
                && !MiniJson.asObj(ev.root().get("reset")).isEmpty()
                && MiniJson.numLong(ev.root(), "engineEpoch", 0L) >= MiniJson.numLong(exp, "minEngineEpoch", 1L),
                "cdx-api-06 network-reset response DTO");
            receipt.add("cdx-api-06-network-reset");
        }
    }

    private static void verifyNegativeCounterexamples(Map<String, Object> base, Path fixturesDir) throws Exception {
        String baseJson = JsonWriter.stringify(base);

        // 1) Missing ID -> MUST fail
        Map<String, Object> mMissing = MiniJson.asObj(MiniJson.parse(baseJson));
        List<Object> eMissing = new ArrayList<>(MiniJson.asArr(mMissing.get("entries")));
        Map<String, Object> firstMissing = new LinkedHashMap<>(MiniJson.asObj(eMissing.get(0)));
        firstMissing.put("id", "  ");
        eMissing.set(0, firstMissing);
        mMissing.put("entries", eMissing);
        ManifestCheck rMissing = validateManifest(mMissing, null);
        check(!rMissing.ok() && rMissing.errors().stream().anyMatch(s -> s.startsWith("missing_id:")),
            "counterexample: missing ID fails manifest check");

        // 2) Duplicate ID -> MUST fail
        Map<String, Object> mDup = MiniJson.asObj(MiniJson.parse(baseJson));
        List<Object> eDup = new ArrayList<>(MiniJson.asArr(mDup.get("entries")));
        eDup.add(eDup.get(0));
        mDup.put("entries", eDup);
        ManifestCheck rDup = validateManifest(mDup, null);
        check(!rDup.ok() && rDup.errors().stream().anyMatch(s -> s.startsWith("duplicate_id:")),
            "counterexample: duplicate ID fails manifest check");

        // 3) Unknown domain & unknown category -> MUST fail
        Map<String, Object> mBadDom = MiniJson.asObj(MiniJson.parse(baseJson));
        List<Object> eDom = new ArrayList<>(MiniJson.asArr(mBadDom.get("entries")));
        Map<String, Object> firstDom = new LinkedHashMap<>(MiniJson.asObj(eDom.get(0)));
        firstDom.put("domain", "mystery_domain");
        eDom.set(0, firstDom);
        mBadDom.put("entries", eDom);
        ManifestCheck rDom = validateManifest(mBadDom, null);
        check(!rDom.ok() && rDom.errors().stream().anyMatch(s -> s.startsWith("unknown_domain:")),
            "counterexample: unknown domain fails manifest check");

        Map<String, Object> mBadCat = MiniJson.asObj(MiniJson.parse(baseJson));
        List<Object> eCat = new ArrayList<>(MiniJson.asArr(mBadCat.get("entries")));
        Map<String, Object> firstCat = new LinkedHashMap<>(MiniJson.asObj(eCat.get(0)));
        firstCat.put("category", "mystery_category");
        eCat.set(0, firstCat);
        mBadCat.put("entries", eCat);
        ManifestCheck rCat = validateManifest(mBadCat, null);
        check(!rCat.ok() && rCat.errors().stream().anyMatch(s -> s.startsWith("unknown_category:")),
            "counterexample: unknown category fails manifest check");

        // 4) Missing / extra / duplicate receipt -> MUST fail
        List<String> allIds = new ArrayList<>();
        for (Object o : MiniJson.asArr(base.get("entries"))) allIds.add(MiniJson.str(MiniJson.asObj(o), "id", ""));
        ReceiptCheck rSkip = verifyReceipt(base, allIds.subList(1, allIds.size()), "consumer");
        check(!rSkip.ok() && rSkip.missing().equals(List.of(allIds.get(0))), "counterexample: missing receipt ID fails");

        List<String> withExtra = new ArrayList<>(allIds);
        withExtra.add("ghost-unregistered-id");
        ReceiptCheck rExtra = verifyReceipt(base, withExtra, "consumer");
        check(!rExtra.ok() && rExtra.extra().equals(List.of("ghost-unregistered-id")), "counterexample: extra receipt ID fails");

        List<String> withDup = new ArrayList<>(allIds);
        withDup.add(allIds.get(0));
        ReceiptCheck rDupRec = verifyReceipt(base, withDup, "consumer");
        check(!rDupRec.ok() && rDupRec.duplicates().equals(List.of(allIds.get(0))), "counterexample: duplicate receipt ID fails");

        // 5) Unmanifested fixtures on disk (blocks, codex SSE event, codex vector) -> MUST fail
        Map<String, Object> mDropped = MiniJson.asObj(MiniJson.parse(baseJson));
        List<Object> eDropped = new ArrayList<>();
        for (Object o : MiniJson.asArr(mDropped.get("entries"))) {
            if (!"blk-12-cross-page-tool-result-and-unknown".equals(MiniJson.str(MiniJson.asObj(o), "id", ""))) {
                eDropped.add(o);
            }
        }
        mDropped.put("entries", eDropped);
        ManifestCheck rUnman = validateManifest(mDropped, fixturesDir);
        check(!rUnman.ok() && rUnman.errors().stream().anyMatch(s -> s.contains("unmanifested_fixture:native-blocks/12-cross-page-tool-result-and-unknown.json")),
            "counterexample: unmanifested disk fixture fails");

        Map<String, Object> mDroppedCdxEv = MiniJson.asObj(MiniJson.parse(baseJson));
        List<Object> eDroppedCdxEv = new ArrayList<>();
        for (Object o : MiniJson.asArr(mDroppedCdxEv.get("entries"))) {
            if (!"cdx-ev-01-plan_delta".equals(MiniJson.str(MiniJson.asObj(o), "id", ""))) {
                eDroppedCdxEv.add(o);
            }
        }
        mDroppedCdxEv.put("entries", eDroppedCdxEv);
        ManifestCheck rUnmanCdxEv = validateManifest(mDroppedCdxEv, fixturesDir);
        check(!rUnmanCdxEv.ok() && rUnmanCdxEv.errors().stream().anyMatch(s -> s.contains("unmanifested_fixture:native-event-disposition.json#cdx-ev-01-plan_delta")),
            "counterexample: unmanifested codex SSE event fails");

        Map<String, Object> mDroppedCdxVec = MiniJson.asObj(MiniJson.parse(baseJson));
        List<Object> eDroppedCdxVec = new ArrayList<>();
        for (Object o : MiniJson.asArr(mDroppedCdxVec.get("entries"))) {
            if (!"cdx-perm-01-command-file-approval".equals(MiniJson.str(MiniJson.asObj(o), "id", ""))) {
                eDroppedCdxVec.add(o);
            }
        }
        mDroppedCdxVec.put("entries", eDroppedCdxVec);
        ManifestCheck rUnmanCdxVec = validateManifest(mDroppedCdxVec, fixturesDir);
        check(!rUnmanCdxVec.ok() && rUnmanCdxVec.errors().stream().anyMatch(s -> s.contains("unmanifested_fixture:codex-contract-vectors.json#cdx-perm-01-command-file-approval")),
            "counterexample: unmanifested codex vector fails");

        // 6) Malformed reconnect patch_blocks (mismatched block msgId) -> MUST throw
        boolean threw = false;
        try {
            StreamEventCodec.decodeStreamEvent(
                "{\"type\":\"patch_blocks\",\"msgId\":\"m1\",\"schemaEpoch\":1,\"fromIndex\":0,\"deleteCount\":0,"
                    + "\"blocks\":[{\"type\":\"paragraph\",\"blockId\":\"b1\",\"msgId\":\"m_other\",\"text\":\"bad\"}]}"
            );
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "counterexample: reconnect patch_blocks with mismatched msgId throws");
    }

    private static Map<String, Map<String, Object>> indexById(Object rawList) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Object o : MiniJson.asArr(rawList)) {
            Map<String, Object> m = MiniJson.asObj(o);
            out.put(MiniJson.str(m, "id", ""), m);
        }
        return out;
    }

    private static List<String> strList(Object raw) {
        List<String> out = new ArrayList<>();
        for (Object o : MiniJson.asArr(raw)) if (o instanceof String s) out.add(s);
        return out;
    }

    private static ParagraphBlock mkPara(String blockId, String msgId, String text) {
        return new ParagraphBlock(blockId, msgId, "assistant", "body", 0, 0, "", false, text, List.of());
    }

    private static NativeSessionPage mkPage(String cursor, boolean hasMore, List<UiBlock> blocks, String nextCursor, boolean hasMoreNewer) {
        return new NativeSessionPage(
            "s-r148", "T", "/ws", 1, blocks, cursor, hasMore, 4096L, "", Map.of(), "b1", 1L, -1, 0L, 0,
            nextCursor, hasMoreNewer, false, List.of()
        );
    }
}
