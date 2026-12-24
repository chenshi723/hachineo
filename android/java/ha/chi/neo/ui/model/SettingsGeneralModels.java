package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯 JVM「设置 → 通用」数据模型与色彩/布局运算器（零 android.* / androidx.* / org.json.*）。
 * 对齐 gateway/web/{langs,theme}.js 与 app/{09c-settings-appearance,13-nav-menus,19-boot}.js。
 */
public final class SettingsGeneralModels {
    public static final int MAX_PROFILE_NAME_CHARS = 24, MAX_AVATAR_DATA_URL_CHARS = 64 * 1024, FONT_MAX_COUNT = 10;
    public static final long FONT_MAX_BYTES = 40L * 1024L * 1024L;
    public static final String DEFAULT_ACCENT_HEX = "#4285f4";
    public static final List<String> TOPBAR_DEFAULT_ORDER = UiPrefsCodec.DEFAULT_TOPBAR_ORDER;
    public static final List<String> MSG_ACTS_USER = List.of("copy", "resend", "mark", "del"), MSG_ACTS_BOT = List.of("copy", "share", "mark", "del");
    private static final Pattern AVATAR_DATA_URL_RE = Pattern.compile("^data:image/(?:png|jpe?g|gif|webp|avif|bmp);base64,[A-Za-z0-9+/]++={0,2}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern FONT_ID_RE = Pattern.compile("^[0-9a-f]{12}$"), HEX6_RE = Pattern.compile("^#?([0-9a-fA-F]{6})$"), HEX8_RE = Pattern.compile("^#[0-9a-fA-F]{2}([0-9a-fA-F]{6})$");
    private static final Set<String> VALID_FONT_EXTS = Set.of("ttf", "otf", "woff", "woff2");

    public record LangOption(String code, String nativeName, boolean rtl) { public LangOption { code = UiBlock.safe(code); nativeName = UiBlock.safe(nativeName); } }
    public record ChoiceOption(String value, String label) { public ChoiceOption { value = UiBlock.safe(value); label = UiBlock.safe(label); } }
    public record AccentPreset(String hex, String label) { public AccentPreset { hex = normalizeHex6(hex); label = UiBlock.safe(label); } }

    /** 精确对齐 gateway/web/langs.js 的 10 种受支持语言及原生语言名（永不翻译）。 */
    public static final List<LangOption> LANGUAGES = List.of(
        new LangOption("zh", "简体中文", false), new LangOption("zh-Hant", "繁體中文", false),
        new LangOption("en", "English", false), new LangOption("fr", "Français", false),
        new LangOption("es", "Español", false), new LangOption("ru", "Русский", false),
        new LangOption("ar", "العربية", true), new LangOption("ja", "日本語", false),
        new LangOption("ko", "한국어", false), new LangOption("id", "Bahasa Indonesia", false));

    /** 精确对齐 gateway/web/app/09c-settings-appearance.js:160 的 8 个强调色预设。 */
    public static final List<AccentPreset> ACCENT_PRESETS = List.of(
        new AccentPreset("#4285f4", "蓝"), new AccentPreset("#0f8b8d", "青"),
        new AccentPreset("#2f8a4c", "绿"), new AccentPreset("#b7791f", "琥珀"),
        new AccentPreset("#d9622b", "橙"), new AccentPreset("#d23a2f", "红"),
        new AccentPreset("#c2408a", "品红"), new AccentPreset("#7a4fd0", "紫"));

    public static List<AccentPreset> accentPresets(boolean isCodex) {
        if (isCodex) return ACCENT_PRESETS;
        List<AccentPreset> agy = new ArrayList<>(ACCENT_PRESETS);
        agy.set(0, new AccentPreset("#4285f4", "AGY 蓝"));
        return Collections.unmodifiableList(agy);
    }

    public static final List<ChoiceOption> UI_FONT_OPTIONS = List.of(new ChoiceOption("cc", "默认"), new ChoiceOption("system", "跟随系统"));
    public static final List<ChoiceOption> READ_FONT_OPTIONS = List.of(new ChoiceOption("serif", "衬线"), new ChoiceOption("sans", "无衬线"));
    public static final List<ChoiceOption> MODE_OPTIONS = List.of(new ChoiceOption("auto", "跟随系统"), new ChoiceOption("light", "浅"), new ChoiceOption("dark", "深"));
    public static final List<ChoiceOption> FONT_SIZE_OPTIONS = List.of(new ChoiceOption("s", "小"), new ChoiceOption("m", "中"), new ChoiceOption("l", "大"), new ChoiceOption("xl", "特大"));
    public static final List<ChoiceOption> MOTION_OPTIONS = List.of(new ChoiceOption("auto", "跟随系统"), new ChoiceOption("on", "开"), new ChoiceOption("off", "关"));
    public static final List<ChoiceOption> ENTER_KEY_OPTIONS = List.of(new ChoiceOption("send", "发送（Shift + 回车换行）"), new ChoiceOption("newline", "换行（Ctrl + 回车或点发送键发出）"));

    private SettingsGeneralModels() {}

    public static LangOption findLanguage(String code) {
        if (code != null && !code.isEmpty()) for (LangOption l : LANGUAGES) if (l.code().equals(code)) return l;
        return null;
    }
    public static String normalizeLangPref(String raw) { return (raw == null || raw.isEmpty() || "auto".equals(raw) || findLanguage(raw) == null) ? "auto" : raw; }

    /** 本地头像与昵称（cc.profile：{ name, av }）。 */
    public record ProfileData(String name, String avatarDataUrl) {
        public static final ProfileData EMPTY = new ProfileData("", "");
        public ProfileData { name = sanitizeProfileName(name); avatarDataUrl = sanitizeAvatarDataUrl(avatarDataUrl); }
        public boolean isEmpty() { return name.isEmpty() && avatarDataUrl.isEmpty(); }
        public String displayName(String loginEmail, String fallbackLabel) {
            if (!name.isEmpty()) return name;
            if (loginEmail != null && !loginEmail.isEmpty()) {
                int at = loginEmail.indexOf('@');
                String local = (at > 0 ? loginEmail.substring(0, at) : loginEmail).trim();
                if (!local.isEmpty()) return local;
            }
            return (fallbackLabel != null && !fallbackLabel.isEmpty()) ? fallbackLabel : "HachiNeo";
        }
        public String initial(String loginEmail, String fallbackLabel) {
            String d = displayName(loginEmail, fallbackLabel).trim();
            return d.isEmpty() ? "H" : new String(Character.toChars(d.codePointAt(0))).toUpperCase(Locale.ROOT);
        }
        public String toJson() {
            Map<String, Object> out = new LinkedHashMap<>();
            if (!name.isEmpty()) out.put("name", name);
            if (!avatarDataUrl.isEmpty()) out.put("av", avatarDataUrl);
            return JsonWriter.stringify(out);
        }
        public static ProfileData parse(String json) {
            if (json == null || json.isBlank()) return EMPTY;
            try {
                Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
                return new ProfileData(MiniJson.str(m, "name", ""), MiniJson.str(m, "av", ""));
            } catch (RuntimeException ignored) { /* 损坏的 cc.profile JSON 回退为空 */ return EMPTY; }
        }
    }

    public static String sanitizeProfileName(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_PROFILE_NAME_CHARS));
        for (int i = 0; i < raw.length(); i++) { char c = raw.charAt(i); if (c >= 0x20 && c != 0x7F) sb.append(c); }
        String s = sb.toString().trim();
        if (s.length() <= MAX_PROFILE_NAME_CHARS) return s;
        int end = MAX_PROFILE_NAME_CHARS;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end).trim();
    }
    public static String sanitizeAvatarDataUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        return (!s.isEmpty() && s.length() <= MAX_AVATAR_DATA_URL_CHARS && AVATAR_DATA_URL_RE.matcher(s).matches()) ? s : "";
    }

    /** 顶栏 5 键分组重排与可见性（topbar：{ order, pin, off }，对齐 09c-settings-appearance.js 与 NativeUiSyncHelper）。 */
    public record TopbarConfig(List<String> order, List<String> pin, List<String> off) {
        public static final String STATE_PIN = "pin", STATE_FOLD = "fold", STATE_MENU = "fold", STATE_OFF = "off", STATE_HIDE = "off";
        public static final TopbarConfig DEFAULT = new TopbarConfig(TOPBAR_DEFAULT_ORDER, List.of(), List.of());
        public TopbarConfig {
            List<String> ord = filterKnown(order), offList = filterKnown(off), pinList = new ArrayList<>();
            for (String k : TOPBAR_DEFAULT_ORDER) if (!ord.contains(k)) ord.add(k);
            for (String k : filterKnown(pin)) if (!offList.contains(k)) pinList.add(k);
            order = List.copyOf(ord); pin = List.copyOf(pinList); off = List.copyOf(offList);
        }
        public static String normalizeState(String s) {
            return STATE_PIN.equals(s) ? STATE_PIN : ((STATE_OFF.equals(s) || "hide".equals(s)) ? STATE_OFF : STATE_FOLD);
        }
        public String stateOf(String id) { return off.contains(id) ? STATE_OFF : (pin.contains(id) ? STATE_PIN : STATE_FOLD); }
        public boolean isDefault() { return order.equals(TOPBAR_DEFAULT_ORDER) && pin.isEmpty() && off.isEmpty(); }
        public List<String> groupItems(String group) {
            String target = normalizeState(group);
            List<String> out = new ArrayList<>();
            for (String k : order) if (stateOf(k).equals(target)) out.add(k);
            return List.copyOf(out);
        }
        public List<String> groupedOrder() {
            List<String> out = new ArrayList<>(order.size());
            out.addAll(groupItems(STATE_PIN)); out.addAll(groupItems(STATE_FOLD)); out.addAll(groupItems(STATE_OFF));
            return List.copyOf(out);
        }
        public TopbarConfig setState(String id, String state) {
            if (id == null || !TOPBAR_DEFAULT_ORDER.contains(id)) return this;
            String to = normalizeState(state);
            if (stateOf(id).equals(to)) return this;
            List<String> p = new ArrayList<>(groupItems(STATE_PIN)), f = new ArrayList<>(groupItems(STATE_FOLD)), o = new ArrayList<>(groupItems(STATE_OFF));
            p.remove(id); f.remove(id); o.remove(id);
            if (STATE_PIN.equals(to)) p.add(id); else if (STATE_OFF.equals(to)) o.add(0, id); else f.add(0, id);
            return fromGroups(p, f, o);
        }
        public TopbarConfig reorder(String group, int fromIdx, int toIdx) {
            String target = normalizeState(group);
            List<String> p = new ArrayList<>(groupItems(STATE_PIN)), f = new ArrayList<>(groupItems(STATE_FOLD)), o = new ArrayList<>(groupItems(STATE_OFF));
            List<String> list = STATE_PIN.equals(target) ? p : (STATE_OFF.equals(target) ? o : f);
            if (fromIdx < 0 || fromIdx >= list.size() || toIdx < 0 || toIdx >= list.size() || fromIdx == toIdx) return this;
            list.add(toIdx, list.remove(fromIdx));
            return fromGroups(p, f, o);
        }
        public TopbarConfig moveWithinGroup(String id, int delta) {
            if (id == null || delta == 0 || !TOPBAR_DEFAULT_ORDER.contains(id)) return this;
            String g = stateOf(id);
            int from = groupItems(g).indexOf(id);
            return from < 0 ? this : reorder(g, from, from + delta);
        }
        public Map<String, Object> toJsonObj() { Map<String, Object> m = new LinkedHashMap<>(); m.put("order", order); m.put("pin", pin); m.put("off", off); return m; }
        public Map<String, Object> toUiPatchValue() { return isDefault() ? null : toJsonObj(); }
        public static TopbarConfig parse(Object raw) {
            if (raw == null) return DEFAULT;
            Map<String, Object> m;
            if (raw instanceof String s) {
                if (s.isBlank()) return DEFAULT;
                try { m = MiniJson.asObj(MiniJson.parse(s)); } catch (RuntimeException ignored) { /* 非法 topbar JSON 回退默认 */ return DEFAULT; }
            } else m = MiniJson.asObj(raw);
            return m.isEmpty() ? DEFAULT : new TopbarConfig(toStrList(m.get("order")), toStrList(m.get("pin")), toStrList(m.get("off")));
        }
        private static TopbarConfig fromGroups(List<String> p, List<String> f, List<String> o) {
            List<String> merged = new ArrayList<>(TOPBAR_DEFAULT_ORDER.size()); merged.addAll(p); merged.addAll(f); merged.addAll(o);
            return new TopbarConfig(merged, p, o);
        }
        private static List<String> filterKnown(List<String> src) {
            List<String> out = new ArrayList<>();
            if (src != null) for (String k : src) if (TOPBAR_DEFAULT_ORDER.contains(k) && !out.contains(k)) out.add(k);
            return out;
        }
    }

    /** 消息下方操作按钮隐藏配置（msgActs：{ user, bot }）。 */
    public record MsgActsConfig(List<String> hiddenUser, List<String> hiddenBot) {
        public static final MsgActsConfig DEFAULT = new MsgActsConfig(List.of(), List.of());
        public MsgActsConfig { hiddenUser = filterValid(hiddenUser, MSG_ACTS_USER); hiddenBot = filterValid(hiddenBot, MSG_ACTS_BOT); }
        public boolean isDefault() { return hiddenUser.isEmpty() && hiddenBot.isEmpty(); }
        public boolean isHidden(boolean isUser, String act) { return (isUser ? hiddenUser : hiddenBot).contains(act); }
        public MsgActsConfig toggle(boolean isUser, String act) {
            if (!(isUser ? MSG_ACTS_USER : MSG_ACTS_BOT).contains(act)) return this;
            List<String> next = new ArrayList<>(isUser ? hiddenUser : hiddenBot);
            if (!next.remove(act)) next.add(act);
            return isUser ? new MsgActsConfig(next, hiddenBot) : new MsgActsConfig(hiddenUser, next);
        }
        public Map<String, Object> toUiPatchValue() {
            if (isDefault()) return null;
            Map<String, Object> m = new LinkedHashMap<>(); m.put("user", hiddenUser); m.put("bot", hiddenBot); return m;
        }
        public static MsgActsConfig parse(Object raw) {
            Map<String, Object> m = MiniJson.asObj(raw);
            return m.isEmpty() ? DEFAULT : new MsgActsConfig(toStrList(m.get("user")), toStrList(m.get("bot")));
        }
        private static List<String> filterValid(List<String> src, List<String> allow) {
            Set<String> out = new LinkedHashSet<>(); if (src != null) for (String s : src) if (allow.contains(s)) out.add(s); return List.copyOf(out);
        }
    }

    /** 用户导入字体条目与清单（GET /api/fonts）。 */
    public record UserFontItem(String id, String name, String family, long sizeBytes, String ext) {
        public UserFontItem {
            id = UiBlock.safe(id).toLowerCase(Locale.ROOT);
            name = (name == null || name.isEmpty()) ? id : name;
            family = (family == null || family.isEmpty()) ? ("CCU " + id) : family;
            sizeBytes = Math.max(0L, sizeBytes);
            String e = UiBlock.safe(ext).toLowerCase(Locale.ROOT);
            ext = VALID_FONT_EXTS.contains(e) ? e : "ttf";
        }
        public String prefValue() { return "u:" + id; }
        public static boolean isValidId(String id) { return id != null && FONT_ID_RE.matcher(id).matches(); }
    }
    public record FontsList(List<UserFontItem> items, String error) {
        public static final FontsList EMPTY = new FontsList(List.of(), "");
        public FontsList { items = items == null ? List.of() : List.copyOf(items); error = UiBlock.safe(error); }
        public UserFontItem findByPref(String pref) {
            if (pref == null || !pref.startsWith("u:")) return null;
            String id = pref.substring(2);
            for (UserFontItem it : items) if (it.id().equals(id)) return it;
            return null;
        }
    }
    public static FontsList parseFontsList(String json) {
        if (json == null || json.isBlank()) return FontsList.EMPTY;
        try {
            Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
            String err = MiniJson.str(root, "message", MiniJson.str(root, "error", ""));
            List<UserFontItem> out = new ArrayList<>();
            for (Object o : MiniJson.asArr(root.get("items"))) {
                Map<String, Object> m = MiniJson.asObj(o);
                String id = MiniJson.str(m, "id", "").toLowerCase(Locale.ROOT);
                if (!UserFontItem.isValidId(id)) continue;
                out.add(new UserFontItem(id, MiniJson.str(m, "name", MiniJson.str(m, "file", id)),
                    MiniJson.str(m, "family", "CCU " + id), Math.max(0L, MiniJson.numLong(m, "size", 0L)),
                    MiniJson.str(m, "fmt", MiniJson.str(m, "ext", "ttf"))));
            }
            return new FontsList(Collections.unmodifiableList(out), err);
        } catch (RuntimeException e) { return new FontsList(List.of(), e.getMessage() == null ? "parse error" : e.getMessage()); }
    }

    /** 强调色规范化与 HSV ↔ RGB ↔ Hex 纯 JVM 运算（供自定取色弹窗使用）。 */
    public static String normalizeHex6(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        Matcher m6 = HEX6_RE.matcher(s);
        if (m6.matches()) return "#" + m6.group(1).toLowerCase(Locale.ROOT);
        Matcher m8 = HEX8_RE.matcher(s);
        return m8.matches() ? "#" + m8.group(1).toLowerCase(Locale.ROOT) : "";
    }
    public static boolean isPresetAccent(String hex) {
        String norm = normalizeHex6(hex);
        for (AccentPreset p : ACCENT_PRESETS) {
            if (!norm.isEmpty() && p.hex().equals(norm)) return true;
        }
        return false;
    }
    public static int hexToRgb(String hex, int fallbackArgb) {
        String norm = normalizeHex6(hex);
        return norm.isEmpty() ? fallbackArgb : (0xFF000000 | Integer.parseInt(norm.substring(1), 16));
    }
    public static String rgbToHex(int argb) { return rgbToHex((argb >> 16) & 0xFF, (argb >> 8) & 0xFF, argb & 0xFF); }
    public static String rgbToHex(int r, int g, int b) { return String.format(Locale.ROOT, "#%02x%02x%02x", clampByte(r), clampByte(g), clampByte(b)); }
    public static float[] rgbToHsv(int argb) { return rgbToHsv((argb >> 16) & 0xFF, (argb >> 8) & 0xFF, argb & 0xFF); }
    public static float[] rgbToHsv(int r, int g, int b) {
        float rf = clampByte(r) / 255f, gf = clampByte(g) / 255f, bf = clampByte(b) / 255f;
        float mx = Math.max(rf, Math.max(gf, bf)), mn = Math.min(rf, Math.min(gf, bf)), d = mx - mn, h = 0f;
        if (d > 0f) { h = 60f * (mx == rf ? (((gf - bf) / d) % 6f) : (mx == gf ? (((bf - rf) / d) + 2f) : (((rf - gf) / d) + 4f))); if (h < 0f) h += 360f; }
        return new float[] { h >= 360f ? 0f : h, mx == 0f ? 0f : d / mx, mx };
    }
    public static int hsvToRgb(float h, float s, float v) {
        float hh = ((Float.isFinite(h) ? h : 0f) % 360f + 360f) % 360f, ss = Math.max(0f, Math.min(1f, Float.isFinite(s) ? s : 0f)), vv = Math.max(0f, Math.min(1f, Float.isFinite(v) ? v : 0f));
        float c = vv * ss, x = c * (1f - Math.abs((hh / 60f) % 2f - 1f)), m = vv - c;
        float r1 = hh < 60f || hh >= 300f ? c : (hh < 120f || hh >= 240f ? x : 0f), g1 = hh < 60f ? x : (hh < 180f ? c : (hh < 240f ? x : 0f)), b1 = hh < 120f ? 0f : (hh < 180f ? x : (hh < 300f ? c : x));
        return 0xFF000000 | (clampByte(Math.round((r1 + m) * 255f)) << 16) | (clampByte(Math.round((g1 + m) * 255f)) << 8) | clampByte(Math.round((b1 + m) * 255f));
    }
    public static float[] hexToHsv(String hex) { return rgbToHsv(hexToRgb(hex, 0xFF4285F4)); }
    public static String hsvToHex(float h, float s, float v) { return rgbToHex(hsvToRgb(h, s, v)); }
    private static int clampByte(int v) { return Math.max(0, Math.min(255, v)); }
    private static List<String> toStrList(Object raw) {
        List<Object> arr = MiniJson.asArr(raw); if (arr.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(arr.size()); for (Object o : arr) if (o instanceof String s && !s.isEmpty()) out.add(s); return out;
    }
}
