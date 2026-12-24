package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 纯 JVM 原生输入框、草稿/lost 槽、附件与模型额度不可变模型（零 Android 依赖）。
 */
public final class ComposerModels {
    public static final long BIG_ATTACH_BYTES = 20L << 20;
    public static final long LOST_KEEP_MS = 7L * 24L * 3600L * 1000L;

    private ComposerModels() {}

    public record AttachmentItem(String path, String name, String kind, long size, boolean big) {
        public AttachmentItem {
            path = UiBlock.safe(path);
            name = name == null || name.isEmpty() ? ComposerTextUtil.basename(path) : name;
            kind = kind == null || kind.isEmpty() ? (ComposerTextUtil.isImagePath(path) ? "image" : "other") : kind;
            size = Math.max(0L, size);
        }

        public boolean isBig() {
            return big || size > BIG_ATTACH_BYTES;
        }

        public boolean isImage() {
            return "image".equals(kind) || ComposerTextUtil.isImagePath(path);
        }
    }

    public record LostSlot(String text, List<AttachmentItem> attachments, long at, String idem) {
        public LostSlot {
            text = UiBlock.safe(text);
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            idem = UiBlock.safe(idem);
        }

        public boolean isAlive(long nowMs) {
            return (!text.trim().isEmpty() || !attachments.isEmpty()) && (nowMs - at) < LOST_KEEP_MS;
        }
    }

    public record DraftSlot(String text, List<AttachmentItem> attachments, long at, LostSlot lost, List<LostSlot> pendingLost) {
        public DraftSlot(String text, List<AttachmentItem> attachments, long at, LostSlot lost) {
            this(text, attachments, at, lost, lost == null ? List.of() : List.of(lost));
        }

        public DraftSlot {
            text = UiBlock.safe(text);
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            List<LostSlot> list = new ArrayList<>();
            if (pendingLost != null) {
                for (LostSlot s : pendingLost) if (s != null) list.add(s);
            }
            if (lost != null) {
                boolean has = false;
                for (LostSlot s : list) {
                    if ((!lost.idem().isEmpty() && lost.idem().equals(s.idem())) || s.equals(lost)) { has = true; break; }
                }
                if (!has) list.add(lost);
            }
            pendingLost = List.copyOf(list);
            lost = pendingLost.isEmpty() ? null : pendingLost.get(pendingLost.size() - 1);
        }

        public List<LostSlot> aliveLost(long nowMs) {
            if (pendingLost.isEmpty()) return List.of();
            List<LostSlot> out = new ArrayList<>(pendingLost.size());
            for (LostSlot s : pendingLost) if (s.isAlive(nowMs)) out.add(s);
            return out;
        }

        public boolean isEmpty(long nowMs) {
            return text.trim().isEmpty() && attachments.isEmpty() && aliveLost(nowMs).isEmpty();
        }
    }

    public record SlashCommandItem(String name, String cat, String desc, String hint, boolean custom) {
        public SlashCommandItem {
            name = UiBlock.safe(name);
            cat = UiBlock.safe(cat);
            desc = UiBlock.safe(desc);
            hint = UiBlock.safe(hint);
        }
    }

    public record FileEntryItem(String name, boolean dir, long size) {
        public FileEntryItem {
            name = UiBlock.safe(name);
            size = Math.max(0L, size);
        }
    }

    public record ModelItem(
        String id, String name, int contextWindow, boolean supportsImage, boolean configured,
        List<String> effortLevels, String defaultEffort
    ) {
        public ModelItem(String id, String name, int contextWindow, boolean supportsImage, boolean configured) {
            this(id, name, contextWindow, supportsImage, configured, List.of(), "");
        }

        public ModelItem {
            id = UiBlock.safe(id);
            name = UiBlock.safe(name);
            contextWindow = Math.max(0, contextWindow);
            effortLevels = effortLevels == null ? List.of() : List.copyOf(effortLevels);
            defaultEffort = UiBlock.safe(defaultEffort).trim();
        }
    }

    public record ProviderBrief(
        String id,
        String label,
        String labelEn,
        boolean usable,
        boolean hidden,
        String keyMode,
        String defaultModel
    ) {
        public ProviderBrief {
            id = UiBlock.safe(id);
            label = UiBlock.safe(label);
            labelEn = UiBlock.safe(labelEn);
            keyMode = UiBlock.safe(keyMode);
            defaultModel = UiBlock.safe(defaultModel);
        }
    }

    public record SessionModelInfo(
        String provider,
        String model,
        String defaultModel,
        String effort,
        String effortRun,
        boolean own,
        String inheritedProvider,
        String inheritedModel,
        String inheritedEffort
    ) {
        public static final SessionModelInfo EMPTY = new SessionModelInfo("", "", "", "", "", false, "", "", "");

        public SessionModelInfo {
            provider = UiBlock.safe(provider);
            model = UiBlock.safe(model);
            defaultModel = UiBlock.safe(defaultModel);
            effort = UiBlock.safe(effort);
            effortRun = UiBlock.safe(effortRun);
            inheritedProvider = UiBlock.safe(inheritedProvider);
            inheritedModel = UiBlock.safe(inheritedModel);
            inheritedEffort = UiBlock.safe(inheritedEffort);
        }

        public String effectiveModelName() {
            return effectiveModelName("");
        }

        public String effectiveModelName(String serverModelFallback) {
            if (!model.isEmpty()) return model;
            if (!defaultModel.isEmpty()) return defaultModel;
            if (serverModelFallback != null && !serverModelFallback.isEmpty()) return serverModelFallback;
            if (!inheritedModel.isEmpty() && (provider.isEmpty() || provider.equals(inheritedProvider))) {
                return inheritedModel;
            }
            return "默认";
        }
    }

    /** 对齐主力 12-model-caps.js prettyModel：claude-(opus|sonnet|haiku|fable)-M-N → Opus M.N。 */
    public static String prettyModelName(String name) {
        if (name == null || name.isEmpty()) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("^claude-(opus|sonnet|haiku|fable)-(\\d+)-(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE)
            .matcher(name);
        if (!m.find()) return name;
        String fam = m.group(1);
        return Character.toUpperCase(fam.charAt(0)) + fam.substring(1).toLowerCase(java.util.Locale.ROOT)
            + " " + m.group(2) + "." + m.group(3);
    }

    public record ModelsCatalog(
        String provider, String current, String defaultModel, String effort, boolean nativeModels,
        List<String> effortLevels, List<ModelItem> models, List<ProviderBrief> providers,
        int contextWindow, int compactLine, String listProvider
    ) {
        public ModelsCatalog(
            String provider, String current, String defaultModel, String effort, boolean nativeModels,
            List<String> effortLevels, List<ModelItem> models, List<ProviderBrief> providers
        ) {
            this(provider, current, defaultModel, effort, nativeModels, effortLevels, models, providers, 0, 0, "");
        }

        public ModelsCatalog(
            String provider, String current, String defaultModel, String effort, boolean nativeModels,
            List<String> effortLevels, List<ModelItem> models, List<ProviderBrief> providers,
            int contextWindow, int compactLine
        ) {
            this(provider, current, defaultModel, effort, nativeModels, effortLevels, models, providers, contextWindow, compactLine, "");
        }

        public ModelsCatalog {
            provider = UiBlock.safe(provider);
            current = UiBlock.safe(current);
            defaultModel = UiBlock.safe(defaultModel);
            effort = UiBlock.safe(effort);
            effortLevels = effortLevels == null ? List.of() : List.copyOf(effortLevels);
            models = models == null ? List.of() : List.copyOf(models);
            providers = providers == null ? List.of() : List.copyOf(providers);
            contextWindow = Math.max(0, contextWindow);
            compactLine = Math.max(0, compactLine);
            listProvider = UiBlock.safe(listProvider);
        }

        public String effectiveListProvider() {
            return !listProvider.isEmpty() ? listProvider : provider;
        }

        public ModelItem findModel(String id) {
            if (id == null || id.isEmpty()) return null;
            for (ModelItem m : models) {
                if (m != null && id.equals(m.id())) return m;
            }
            return null;
        }
    }

    public record QuotaBucket(String key, String label, double usedPct, String resetAt) {
        public QuotaBucket {
            key = UiBlock.safe(key);
            label = UiBlock.safe(label);
            resetAt = UiBlock.safe(resetAt);
        }
    }

    public record QuotaBrief(
        String shortLabel,
        String detail,
        double percent,
        boolean warn,
        double fiveHourPct,
        double sevenDayPct,
        String accountLabel,
        long updatedAtMs,
        int credits,
        List<QuotaBucket> buckets,
        boolean stale,
        String staleReason
    ) {
        public static final QuotaBrief EMPTY = new QuotaBrief("", "", -1.0, false, -1.0, -1.0, "", 0L, -1, List.of(), false, "");

        public QuotaBrief(String shortLabel, String detail, double percent, boolean warn) {
            this(shortLabel, detail, percent, warn, -1.0, -1.0, "", 0L, -1, List.of(), false, "");
        }

        public QuotaBrief(
            String shortLabel,
            String detail,
            double percent,
            boolean warn,
            double fiveHourPct,
            double sevenDayPct
        ) {
            this(shortLabel, detail, percent, warn, fiveHourPct, sevenDayPct, "", 0L, -1, List.of(), false, "");
        }

        public QuotaBrief(
            String shortLabel,
            String detail,
            double percent,
            boolean warn,
            double fiveHourPct,
            double sevenDayPct,
            String accountLabel,
            long updatedAtMs,
            int credits,
            List<QuotaBucket> buckets
        ) {
            this(shortLabel, detail, percent, warn, fiveHourPct, sevenDayPct, accountLabel, updatedAtMs, credits, buckets, false, "");
        }

        public QuotaBrief {
            shortLabel = UiBlock.safe(shortLabel);
            detail = UiBlock.safe(detail);
            accountLabel = UiBlock.safe(accountLabel);
            updatedAtMs = Math.max(0L, updatedAtMs);
            buckets = buckets == null ? List.of() : List.copyOf(buckets);
            staleReason = UiBlock.safe(staleReason);
        }

        public boolean hasData() {
            return !shortLabel.isEmpty() || fiveHourPct >= 0.0 || sevenDayPct >= 0.0 || !buckets.isEmpty() || credits >= 0;
        }
    }

    public record CompletionMatch(String mode, int tokenStart, int tokenEnd, String query) {}

    public record ReplaceResult(String text, int nextCaret) {}
}
