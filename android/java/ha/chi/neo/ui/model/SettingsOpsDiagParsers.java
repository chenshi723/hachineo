package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** SettingsOpsModels 同包排障/运行时状态纯 JVM JSON 解码辅助（零 android.* / org.json.* 依赖）。 */
final class SettingsOpsDiagParsers {
    private SettingsOpsDiagParsers() {}

    static SettingsOpsModels.IssueDraft parseIssueDraft(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        String body = SettingsOpsModelParsers.s(m, "body");
        boolean truncated = m.get("truncated") instanceof Boolean tr ? tr : body.length() > 7000;
        return new SettingsOpsModels.IssueDraft(
            SettingsOpsModelParsers.s(m, "title"), body, SettingsOpsModelParsers.s(m, "url"), truncated);
    }

    static SettingsOpsModels.EnvFacts parseEnvFacts(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        return new SettingsOpsModels.EnvFacts(
            SettingsOpsModelParsers.b(m, "supported", false),
            SettingsOpsModelParsers.b(m, "running", false),
            MiniJson.numTimestampMs(m, "startedAt", 0L),
            MiniJson.numTimestampMs(m, "at", MiniJson.numTimestampMs(m, "checkedAt", 0L)),
            SettingsOpsModelParsers.ni(m, "pass", 0),
            SettingsOpsModelParsers.strList(m.get("fail")),
            SettingsOpsModelParsers.strList(m.get("info")),
            SettingsOpsModelParsers.b(m, "stale", false),
            SettingsOpsModelParsers.s(m, "error"));
    }

    static SettingsOpsModels.ReconcileStatus parseReconcile(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        List<SettingsOpsModels.ReconcileFinding> list = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("findings"))) {
            Map<String, Object> fm = MiniJson.asObj(o);
            list.add(new SettingsOpsModels.ReconcileFinding(
                SettingsOpsModelParsers.s(fm, "key"),
                MiniJson.str(fm, "level", "info"),
                SettingsOpsModelParsers.s(fm, "msg"),
                SettingsOpsModelParsers.s(fm, "fix"),
                SettingsOpsModelParsers.strList(fm.get("samples")),
                SettingsOpsModelParsers.s(fm, "act")));
        }
        return new SettingsOpsModels.ReconcileStatus(
            SettingsOpsModelParsers.b(m, "ok", SettingsOpsModelParsers.s(m, "error").isEmpty()),
            SettingsOpsModelParsers.b(m, "supported", false),
            MiniJson.numTimestampMs(m, "at", 0L),
            SettingsOpsModelParsers.nonNegLong(m.get("ms")),
            list);
    }

    static SettingsOpsModels.ReconcileFixProgress parseReconcileFix(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        List<SettingsOpsModels.ReconcileFixStep> steps = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("steps"))) {
            Map<String, Object> sm = MiniJson.asObj(o);
            steps.add(new SettingsOpsModels.ReconcileFixStep(
                SettingsOpsModelParsers.s(sm, "act"),
                SettingsOpsModelParsers.s(sm, "msg"),
                MiniJson.str(sm, "state", "wait"),
                SettingsOpsModelParsers.s(sm, "note")));
        }
        boolean ok = SettingsOpsModelParsers.b(m, "ok", true);
        String err = ok ? "" : SettingsOpsModelParsers.firstNonEmpty(
            SettingsOpsModelParsers.s(m, "message"), SettingsOpsModelParsers.s(m, "error"));
        return new SettingsOpsModels.ReconcileFixProgress(
            ok,
            SettingsOpsModelParsers.b(m, "running", false),
            MiniJson.numTimestampMs(m, "at", 0L),
            MiniJson.numTimestampMs(m, "end", 0L),
            steps,
            err);
    }

    static SettingsOpsModels.LedgerPage parseLedger(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        if (!m.containsKey("items")) {
            return new SettingsOpsModels.LedgerPage(
                false, false, List.of(),
                SettingsOpsModelParsers.firstNonEmpty(
                    SettingsOpsModelParsers.s(m, "message"), SettingsOpsModelParsers.s(m, "error")));
        }
        Object rawItems = m.get("items");
        if (rawItems == null) {
            return new SettingsOpsModels.LedgerPage(true, false, List.of(), "");
        }
        List<SettingsOpsModels.LedgerEntry> out = new ArrayList<>();
        for (Object o : MiniJson.asArr(rawItems)) {
            Map<String, Object> em = MiniJson.asObj(o);
            Object dObj = em.get("detail");
            List<String> samples = new ArrayList<>();
            String detailStr = "";
            if (dObj instanceof Map<?, ?>) {
                Map<String, Object> dm = MiniJson.asObj(dObj);
                for (Object so : MiniJson.asArr(dm.get("samples"))) {
                    samples.add(so instanceof String st ? st : JsonWriter.stringify(so));
                }
                detailStr = JsonWriter.stringifyBounded(dm, 512);
            } else if (dObj instanceof String st) {
                detailStr = st;
            }
            out.add(new SettingsOpsModels.LedgerEntry(
                MiniJson.numTimestampMs(em, "at", 0L),
                MiniJson.str(em, "kind", SettingsOpsModelParsers.s(em, "action")),
                SettingsOpsModelParsers.b(em, "ok", false),
                MiniJson.str(em, "msg", SettingsOpsModelParsers.s(em, "target")),
                samples,
                detailStr));
        }
        return new SettingsOpsModels.LedgerPage(true, true, out, "");
    }

    static SettingsOpsModels.RuntimeStatusBox parseRuntimeStatus(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        Map<String, Object> am = MiniJson.asObj(m.get("auth"));
        SettingsOpsModels.AuthBrief auth = am.isEmpty() ? SettingsOpsModels.AuthBrief.ABSENT
            : new SettingsOpsModels.AuthBrief(
                true,
                SettingsOpsModelParsers.b(am, "loggedIn", false),
                SettingsOpsModelParsers.b(am, "unknown", false),
                SettingsOpsModelParsers.b(am, "stale", false),
                SettingsOpsModelParsers.b(am, "verificationRequired", false),
                SettingsOpsModelParsers.s(am, "verifyUrl"),
                MiniJson.numTimestampMs(am, "at", 0L));
        return new SettingsOpsModels.RuntimeStatusBox(
            SettingsOpsModelParsers.s(m, "product"),
            SettingsOpsModelParsers.s(m, "appVersion"),
            SettingsOpsModelParsers.s(m, "version"),
            SettingsOpsModelParsers.ni(m, "pid", 0),
            SettingsOpsModelParsers.b(m, "ready", false),
            SettingsOpsModelParsers.s(m, "provider"),
            SettingsOpsModelParsers.s(m, "providerLabel"),
            SettingsOpsModelParsers.s(m, "providerLabelEn"),
            SettingsOpsModelParsers.s(m, "upstream"),
            SettingsOpsModelParsers.s(m, "keyMode"),
            SettingsOpsModelParsers.b(m, "hasKey", false),
            auth,
            SettingsOpsModelParsers.s(m, "model"),
            SettingsOpsModelParsers.b(m, "busy", false),
            SettingsOpsModelParsers.ni(m, "running", 0),
            SettingsOpsModelParsers.ni(m, "queued", 0),
            SettingsOpsModelParsers.ni(m, "held", 0),
            SettingsOpsModelParsers.s(m, "workspace"),
            SettingsOpsModelParsers.b(m, "safeMode", false),
            SettingsOpsModelParsers.b(m, "hasLedger", false),
            SettingsOpsModelParsers.nonNegLong(m.get("uptimeMs")),
            SettingsOpsModelParsers.b(m, "noGuard", false));
    }
}
