package ha.chi.neo;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import ha.chi.neo.ui.model.FirstRunInstallPlan;
import ha.chi.neo.ui.model.FirstRunInstallPlan.ModuleSpec;
import ha.chi.neo.ui.model.FirstRunInstallPlan.PlanTotals;
import ha.chi.neo.ui.model.FirstRunInstallPlan.Preset;
import ha.chi.neo.ui.model.FirstRunInstallPlan.Savings;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 首装视图的选择区渲染与控件构造助手（从 FirstRunView 拆出以严守行数上限）：
 * - 负责「GitHub 下载加速」开关卡片（复用 files/.gh-proxy，绝不削弱 SHA-256 校验）；
 * - 负责来源选择卡片与三档轻量安装预设（标准开发版 / 轻量日常版 / 自定义）及姐妹应用检测推荐；
 * - 严守单向边界：零反向引用 MainActivity / GatewayService / Updater / NativeHostBridge。
 */
final class FirstRunChooserHelper {
    private FirstRunChooserHelper() {}

    /** 复用 files/.gh-proxy 的首装下载加速开关卡片控制器。 */
    static final class GhProxyCard {
        final LinearLayout root;
        private final Switch toggle;
        private final File filesDir;
        private boolean syncing;

        private GhProxyCard(LinearLayout root, Switch toggle, File filesDir) {
            this.root = root;
            this.toggle = toggle;
            this.filesDir = filesDir;
        }

        void syncFromDisk() {
            syncing = true;
            try {
                toggle.setChecked(FirstRunInstallPlan.isGhProxyEnabled(filesDir));
            } finally {
                syncing = false;
            }
        }
    }

    /** 检测设备是否已安装双持姐妹应用（需在 AndroidManifest <queries> 声明对端包名）。 */
    static boolean isSisterAppInstalled(Context ctx) {
        if (ctx == null) return false;
        String sisterPkg = resolveSisterPkg(ctx);
        if (sisterPkg.isEmpty()) return false;
        try {
            ctx.getPackageManager().getPackageInfo(sisterPkg, 0);
            return true;
        } catch (Exception ignored) { /* 姐妹应用未安装或系统未授权可见 */ }
        return false;
    }

    static String sisterAppLabel(Context ctx) {
        String pkg = ctx != null ? ctx.getPackageName() : "";
        String label = FirstRunInstallPlan.sisterAppLabelOf(pkg);
        return label.isEmpty() ? FirstRunInstallPlan.sisterAppLabelOf(AppConfig.APP_PKG) : label;
    }

    private static String resolveSisterPkg(Context ctx) {
        String pkg = ctx != null ? ctx.getPackageName() : "";
        String sister = FirstRunInstallPlan.sisterPackageOf(pkg);
        return sister.isEmpty() ? FirstRunInstallPlan.sisterPackageOf(AppConfig.APP_PKG) : sister;
    }

    static List<ModuleSpec> parseCatalog(org.json.JSONObject mj) {
        List<ModuleSpec> out = new ArrayList<>();
        org.json.JSONArray all = mj == null ? null : mj.optJSONArray("modules");
        if (all == null) return out;
        for (int i = 0; i < all.length(); i++) {
            org.json.JSONObject m = all.optJSONObject(i);
            if (m == null) continue;
            org.json.JSONObject gz = m.optJSONObject("gz");
            org.json.JSONArray depsArr = m.optJSONArray("deps");
            List<String> deps = new ArrayList<>();
            if (depsArr != null) {
                for (int j = 0; j < depsArr.length(); j++) {
                    String dep = depsArr.optString(j, "");
                    if (!dep.isEmpty()) deps.add(dep);
                }
            }
            out.add(new ModuleSpec(
                m.optString("id"),
                m.optString("kind"),
                m.optBoolean("required"),
                gz != null ? gz.optLong("bytes") : 0L,
                m.optLong("installed"),
                deps
            ));
        }
        return out;
    }

    static GhProxyCard buildGhProxyCard(Activity act, File filesDir, boolean dark) {
        int fg = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "fg");
        int dim = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "dim");
        int line = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "line");
        int accent = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "accent");

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(act, 14), dp(act, 10), dp(act, 12), dp(act, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(act, 10));
        bg.setStroke(dp(act, 1), line);
        card.setBackground(bg);

        LinearLayout textCol = new LinearLayout(act);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(act);
        title.setText(Tr.t("GitHub 下载加速"));
        title.setTextColor(fg);
        title.setTextSize(14);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        TextView desc = new TextView(act);
        desc.setText(Tr.t("走第三方加速代理（gh-proxy.com），代理服务器可见请求 IP；下载后仍会完整校验 SHA-256。"));
        desc.setTextColor(dim);
        desc.setTextSize(11.5f);
        desc.setPadding(0, dp(act, 2), dp(act, 8), 0);
        textCol.addView(title);
        textCol.addView(desc);
        card.addView(textCol, new LinearLayout.LayoutParams(0, -2, 1));

        Switch sw = new Switch(act);
        int[][] states = { { android.R.attr.state_checked }, {} };
        sw.setThumbTintList(new ColorStateList(states, new int[] { accent, dim }));
        sw.setTrackTintList(new ColorStateList(states, new int[] { withAlpha(accent, 110), line }));
        card.addView(sw, new LinearLayout.LayoutParams(-2, -2));

        GhProxyCard holder = new GhProxyCard(card, sw, filesDir);
        holder.syncFromDisk();
        sw.setOnCheckedChangeListener((v, checked) -> {
            if (holder.syncing) return;
            boolean saved = FirstRunInstallPlan.setGhProxyEnabled(filesDir, checked);
            if (saved != checked) holder.syncFromDisk();
        });
        card.setClickable(true);
        card.setOnClickListener(v -> sw.toggle());
        return holder;
    }

    static void populateSourceChooser(
        Activity act, LinearLayout chooser, LinearLayout chooserFoot,
        org.json.JSONObject pin, File partFile, String lastSrc, boolean dark,
        BooleanSupplier isDetached, Runnable hideChooser, Consumer<String> onSelected
    ) {
        int fg = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "fg");
        int dim = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "dim");
        int line = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "line");
        int accent = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "accent");
        org.json.JSONObject gz = pin.optJSONObject("gz");
        org.json.JSONObject tar = pin.optJSONObject("tar");

        chooser.removeAllViews();
        chooserFoot.removeAllViews();
        TextView q = new TextView(act);
        q.setTextColor(fg);
        q.setTextSize(14);
        q.setPadding(0, dp(act, 4), 0, dp(act, 8));
        String txt = Tr.f("开发工具包约 {0} MB（解开后约 {1} GB），从哪里装？",
            String.valueOf(gz != null ? (gz.optLong("bytes") >> 20) : 0L),
            String.format(Locale.ROOT, "%.1f", (tar != null ? tar.optLong("bytes") : 0L) / 1073741824.0));
        if (partFile != null && partFile.length() > 0) {
            txt += "\n" + Tr.f("已经下了 {0} MB，会接着续传。", String.valueOf(partFile.length() >> 20));
        }
        q.setText(txt);
        chooser.addView(q);

        final boolean[] picked = { false };
        String[][] opts = {
            { "github", Tr.t("从 GitHub 下载"), Tr.t("海外网络一般最快") },
            { "local", Tr.t("选择本地文件…"), Tr.t("已经下好的 devkit-ha.chi.neo.tar.gz（或 .tar）；装之前核对是不是发布版") },
        };
        for (String[] o : opts) {
            LinearLayout card = makeOptionCard(act, o[1] + (o[0].equals(lastSrc) ? "  · " + Tr.t("上次选的") : ""),
                o[2], fg, dim, o[0].equals(lastSrc) ? accent : line);
            card.setOnClickListener(v -> {
                if (isDetached.getAsBoolean() || picked[0]) return;
                picked[0] = true;
                hideChooser.run();
                if (onSelected != null) onSelected.accept(o[0]);
            });
            addWithBottomMargin(act, chooser, card, 8);
        }
        GhProxyCard proxyCard = buildGhProxyCard(act, act.getFilesDir(), dark);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(act, 4);
        lp.bottomMargin = dp(act, 8);
        chooser.addView(proxyCard.root, lp);
    }

    static void populateCodexSourceChooser(
        Activity act, LinearLayout chooser, LinearLayout chooserFoot,
        long resumableBytes, String lastSrc, boolean dark,
        BooleanSupplier isDetached, Runnable hideChooser, Consumer<String> onSelected
    ) {
        int fg = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "fg");
        int dim = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "dim");
        int line = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "line");
        int accent = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "accent");

        chooser.removeAllViews();
        chooserFoot.removeAllViews();
        TextView q = new TextView(act);
        q.setTextColor(fg);
        q.setTextSize(14);
        q.setPadding(0, dp(act, 4), 0, dp(act, 8));
        String txt = Tr.t("Codex CLI 约 85 MB，从哪里装？");
        if (resumableBytes >= (1L << 20)) {
            txt += "\n" + Tr.f("已经下了 {0} MB，选在线下载会接着续传。", String.valueOf(resumableBytes >> 20));
        }
        q.setText(txt);
        chooser.addView(q);

        final boolean[] picked = { false };
        boolean localHint = "local-hint".equals(lastSrc);
        String[][] opts = {
            { "github", Tr.t("从 GitHub 下载"), Tr.t("海外网络一般最快；下载不顺可改用本地离线包") },
            { "local", Tr.t("选择本地文件…"), Tr.t("已经下好的 Codex 离线包（.zip）；装之前会核验官方签名与校验和") },
        };
        for (String[] o : opts) {
            boolean hl = o[0].equals(lastSrc) || (localHint && "local".equals(o[0]));
            String suffix = o[0].equals(lastSrc) ? "  · " + Tr.t("上次选的")
                : (localHint && "local".equals(o[0]) ? "  · " + Tr.t("推荐") : "");
            LinearLayout card = makeOptionCard(act, o[1] + suffix, o[2], fg, dim, hl ? accent : line);
            card.setOnClickListener(v -> {
                if (isDetached.getAsBoolean() || picked[0]) return;
                picked[0] = true;
                hideChooser.run();
                if (onSelected != null) onSelected.accept(o[0]);
            });
            addWithBottomMargin(act, chooser, card, 8);
        }
        GhProxyCard proxyCard = buildGhProxyCard(act, act.getFilesDir(), dark);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(act, 4);
        lp.bottomMargin = dp(act, 8);
        chooser.addView(proxyCard.root, lp);
    }

    static void populateModuleChooser(
        Activity act, LinearLayout chooser, LinearLayout chooserFoot,
        org.json.JSONObject mj, Set<String> initialSelected, boolean dark,
        BooleanSupplier isDetached, Runnable hideChooser, Consumer<List<String>> onConfirm
    ) {
        org.json.JSONArray all = mj == null ? null : mj.optJSONArray("modules");
        if (all == null) return;
        int fg = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "fg");
        int dim = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "dim");
        int line = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "line");
        int accent = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "accent");

        List<ModuleSpec> catalog = parseCatalog(mj);
        boolean sisterInstalled = isSisterAppInstalled(act);
        PlanTotals stdTotals = FirstRunInstallPlan.computePresetTotals(catalog, Preset.STANDARD);
        PlanTotals liteTotals = FirstRunInstallPlan.computePresetTotals(catalog, Preset.LITE);
        Savings savings = FirstRunInstallPlan.computeLiteSavings(catalog);
        Preset[] activePreset = { FirstRunInstallPlan.initialPreset(initialSelected, catalog, sisterInstalled) };
        final Set<String> on = new LinkedHashSet<>(
            activePreset[0] == Preset.CUSTOM
                ? (initialSelected == null ? Set.of() : initialSelected)
                : FirstRunInstallPlan.optionalModulesForPreset(activePreset[0], catalog)
        );

        chooser.removeAllViews();
        chooserFoot.removeAllViews();
        TextView q = new TextView(act);
        q.setTextColor(fg);
        q.setTextSize(14);
        q.setPadding(0, dp(act, 4), 0, dp(act, 8));
        q.setText(Tr.t("开发工具包按用途分成了模块。勾上要装的，以后也可以在「扩展」页随时加装或卸载。"));
        chooser.addView(q);

        if (FirstRunInstallPlan.shouldShowSisterHint(sisterInstalled, savings)) {
            TextView tip = new TextView(act);
            tip.setText(Tr.f(
                "检测到本机已安装 {0}，推荐先选「轻量日常版」，约可省下 {1} MB 空间（随时可切回标准开发版，两款应用目录完全独立）。",
                sisterAppLabel(act), String.valueOf(savings.installedSavedBytes() >> 20)
            ));
            tip.setTextColor(fg);
            tip.setTextSize(12);
            tip.setPadding(dp(act, 12), dp(act, 8), dp(act, 12), dp(act, 8));
            GradientDrawable tipBg = new GradientDrawable();
            tipBg.setCornerRadius(dp(act, 8));
            tipBg.setColor(withAlpha(accent, 26));
            tipBg.setStroke(dp(act, 1), withAlpha(accent, 90));
            tip.setBackground(tipBg);
            addWithBottomMargin(act, chooser, tip, 10);
        }

        String stdTitle = Tr.t("标准开发版") + (!sisterInstalled ? "  · " + Tr.t("推荐") : "");
        String stdSub = Tr.f("基础环境 + 命令行 + 编译工具 · 约下 {0} MB，占约 {1} GB",
            formatMbInt(stdTotals.downloadBytes()), formatGb(stdTotals.installedBytes()));
        String liteTitle = Tr.t("轻量日常版") + (sisterInstalled ? "  · " + Tr.t("推荐") : "");
        String liteSub = savings.installedSavedBytes() > 0L
            ? Tr.f("基础环境 + 命令行 · 约下 {0} MB，占约 {1} GB（少占约 {2} MB，后续可在「扩展」页补装）",
                formatMbInt(liteTotals.downloadBytes()), formatGb(liteTotals.installedBytes()),
                formatMbInt(savings.installedSavedBytes()))
            : Tr.f("基础环境 + 命令行 · 约下 {0} MB，占约 {1} GB",
                formatMbInt(liteTotals.downloadBytes()), formatGb(liteTotals.installedBytes()));

        Map<Preset, GradientDrawable> cardBgs = new LinkedHashMap<>();
        LinearLayout stdCard = makePresetCard(act, stdTitle, stdSub, fg, dim, line, cardBgs, Preset.STANDARD);
        LinearLayout liteCard = makePresetCard(act, liteTitle, liteSub, fg, dim, line, cardBgs, Preset.LITE);
        LinearLayout customCard = makePresetCard(act, Tr.t("自定义"),
            Tr.t("自由勾选需要的模块，随时可在「扩展」页增删"), fg, dim, line, cardBgs, Preset.CUSTOM);
        addWithBottomMargin(act, chooser, stdCard, 8);
        addWithBottomMargin(act, chooser, liteCard, 8);
        addWithBottomMargin(act, chooser, customCard, 8);

        LinearLayout customBox = new LinearLayout(act);
        customBox.setOrientation(LinearLayout.VERTICAL);
        customBox.setPadding(dp(act, 4), 0, 0, dp(act, 4));
        chooser.addView(customBox, new LinearLayout.LayoutParams(-1, -2));

        TextView sum = new TextView(act);
        Runnable recalc = () -> {
            long dl = 0L, inst = 0L;
            try {
                for (org.json.JSONObject b : Installer.moduleOrder(mj, on)) {
                    dl += b.getJSONObject("gz").optLong("bytes");
                    inst += b.optLong("installed");
                }
            } catch (Exception ignored) { /* 缺字段时回落已累计大小 */ }
            sum.setText(Tr.f("合计下载约 {0} MB，装好后约 {1} GB", formatMbInt(dl), formatGb(inst)));
        };

        Map<String, CheckBox> optBoxes = new LinkedHashMap<>();
        boolean[] syncingBoxes = { false };
        for (int i = 0; i < all.length(); i++) {
            org.json.JSONObject m = all.optJSONObject(i);
            if (m == null || "shared".equals(m.optString("kind"))) continue;
            String id = m.optString("id");
            boolean req = m.optBoolean("required");
            CheckBox cb = new CheckBox(act);
            org.json.JSONObject d = m.optJSONObject("desc");
            String desc = d == null ? "" : d.optString(Tr.lang().startsWith("zh") ? "zh" : "en", d.optString("zh"));
            cb.setText(Installer.moduleName(m) + (req ? "  · " + Tr.t("必装") : "")
                + "  · " + Tr.f("约 {0} MB", formatMbInt(m.optLong("installed"))) + "\n" + desc);
            cb.setTextColor(req ? dim : fg);
            cb.setTextSize(13);
            cb.setChecked(req || on.contains(id));
            cb.setEnabled(!req);
            cb.setPadding(dp(act, 6), dp(act, 6), 0, dp(act, 6));
            if (!req) {
                optBoxes.put(id, cb);
                cb.setOnCheckedChangeListener((v, checked) -> {
                    if (syncingBoxes[0]) return;
                    if (checked) on.add(id);
                    else on.remove(id);
                    recalc.run();
                });
            }
            customBox.addView(cb, new LinearLayout.LayoutParams(-1, -2));
        }

        Runnable syncUi = () -> {
            for (Map.Entry<Preset, GradientDrawable> e : cardBgs.entrySet()) {
                boolean sel = e.getKey() == activePreset[0];
                e.getValue().setStroke(dp(act, sel ? 2 : 1), sel ? accent : line);
                e.getValue().setColor(sel ? withAlpha(accent, 18) : 0);
            }
            customBox.setVisibility(activePreset[0] == Preset.CUSTOM ? View.VISIBLE : View.GONE);
            syncingBoxes[0] = true;
            try {
                for (Map.Entry<String, CheckBox> e : optBoxes.entrySet()) {
                    e.getValue().setChecked(on.contains(e.getKey()));
                }
            } finally {
                syncingBoxes[0] = false;
            }
            recalc.run();
        };

        stdCard.setOnClickListener(v -> {
            activePreset[0] = Preset.STANDARD;
            on.clear();
            on.addAll(FirstRunInstallPlan.optionalModulesForPreset(Preset.STANDARD, catalog));
            syncUi.run();
        });
        liteCard.setOnClickListener(v -> {
            activePreset[0] = Preset.LITE;
            on.clear();
            on.addAll(FirstRunInstallPlan.optionalModulesForPreset(Preset.LITE, catalog));
            syncUi.run();
        });
        customCard.setOnClickListener(v -> {
            activePreset[0] = Preset.CUSTOM;
            syncUi.run();
        });

        GhProxyCard proxyCard = buildGhProxyCard(act, act.getFilesDir(), dark);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, -2);
        plp.topMargin = dp(act, 4);
        plp.bottomMargin = dp(act, 8);
        chooser.addView(proxyCard.root, plp);

        sum.setTextColor(dim);
        sum.setTextSize(12);
        sum.setPadding(0, dp(act, 8), 0, dp(act, 8));
        chooserFoot.addView(sum);
        syncUi.run();

        final boolean[] confirmed = { false };
        TextView go = new TextView(act);
        go.setText(Tr.t("开始安装"));
        go.setTextColor(accent);
        go.setTextSize(15);
        go.setGravity(Gravity.CENTER);
        go.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(act, 10));
        bg.setStroke(dp(act, 1), accent);
        go.setBackground(bg);
        go.setOnClickListener(v -> {
            if (isDetached.getAsBoolean() || confirmed[0]) return;
            confirmed[0] = true;
            hideChooser.run();
            if (onConfirm != null) onConfirm.accept(new ArrayList<>(on));
        });
        chooserFoot.addView(go, new LinearLayout.LayoutParams(-1, -2));
    }

    private static LinearLayout makePresetCard(
        Activity act, String title, String subtitle, int fg, int dim, int line,
        Map<Preset, GradientDrawable> bgs, Preset key
    ) {
        LinearLayout card = makeOptionCard(act, title, subtitle, fg, dim, line);
        bgs.put(key, (GradientDrawable) card.getBackground());
        return card;
    }

    private static LinearLayout makeOptionCard(Activity act, String title, String subtitle, int fg, int dim, int stroke) {
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(act, 10));
        bg.setStroke(dp(act, 1), stroke);
        card.setBackground(bg);
        TextView t1 = new TextView(act);
        t1.setText(title);
        t1.setTextColor(fg);
        t1.setTextSize(15);
        t1.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        TextView t2 = new TextView(act);
        t2.setText(subtitle);
        t2.setTextColor(dim);
        t2.setTextSize(12);
        t2.setPadding(0, dp(act, 2), 0, 0);
        card.addView(t1);
        card.addView(t2);
        card.setClickable(true);
        return card;
    }

    private static void addWithBottomMargin(Activity act, LinearLayout parent, View child, int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(act, bottomDp);
        parent.addView(child, lp);
    }

    private static String formatMbInt(long bytes) {
        return String.valueOf(Math.max(0L, bytes) >> 20);
    }

    private static String formatGb(long bytes) {
        return String.format(Locale.ROOT, "%.1f", Math.max(0L, bytes) / 1073741824.0);
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    private static int dp(Activity act, int v) {
        return Math.round(act.getResources().getDisplayMetrics().density * v);
    }
}
