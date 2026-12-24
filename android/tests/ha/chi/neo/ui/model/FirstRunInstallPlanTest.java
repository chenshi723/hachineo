package ha.chi.neo.ui.model;

import ha.chi.neo.ui.model.FirstRunInstallPlan.ModuleSpec;
import ha.chi.neo.ui.model.FirstRunInstallPlan.PlanTotals;
import ha.chi.neo.ui.model.FirstRunInstallPlan.Preset;
import ha.chi.neo.ui.model.FirstRunInstallPlan.Savings;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;

/**
 * 纯 JVM 单元测试：验证首装三档预设模块集合与依赖展开、姐妹应用双持推荐与无锁定切换、
 * `.gh-proxy` 开关读写行为，以及 AndroidManifest `<queries>` 包名声明。
 */
public final class FirstRunInstallPlanTest {
    private static int passed;
    private static int failed;

    private static void check(boolean cond, String msg) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + msg);
        }
    }

    private static List<ModuleSpec> sampleCatalog() {
        long mib = 1L << 20;
        return List.of(
            new ModuleSpec("base", "base", true, 120 * mib, 420 * mib, List.of()),
            new ModuleSpec("cli", "optional", false, 65 * mib, 190 * mib, List.of("base")),
            new ModuleSpec("lib-clang", "shared", false, 150 * mib, 520 * mib, List.of("base")),
            new ModuleSpec("build", "optional", false, 87 * mib, 302 * mib, List.of("base", "lib-clang")),
            new ModuleSpec("python", "optional", false, 48 * mib, 160 * mib, List.of("base"))
        );
    }

    public static void main(String[] args) throws Exception {
        testPresetsAndDependencyExpansion();
        testSisterAppRecommendation();
        testGhProxyFlagReadWrite();
        testCycleAndUnknownErrors();
        testManifestQueriesDeclaration();

        if (failed > 0) {
            throw new AssertionError("FirstRunInstallPlanTest failed: " + failed + " / " + (passed + failed));
        }
        System.out.println("PASS FirstRunInstallPlanTest (" + passed + " assertions)");
    }

    private static void testPresetsAndDependencyExpansion() {
        List<ModuleSpec> catalog = sampleCatalog();
        long mib = 1L << 20;

        Set<String> stdOpt = FirstRunInstallPlan.optionalModulesForPreset(Preset.STANDARD, catalog);
        check(stdOpt.equals(Set.of("cli", "build")), "standard preset selects cli + build");

        Set<String> liteOpt = FirstRunInstallPlan.optionalModulesForPreset(Preset.LITE, catalog);
        check(liteOpt.equals(Set.of("cli")), "lite preset selects only cli");

        Set<String> customOpt = FirstRunInstallPlan.optionalModulesForPreset(Preset.CUSTOM, catalog);
        check(customOpt.isEmpty(), "custom preset returns empty template set");

        PlanTotals stdTotals = FirstRunInstallPlan.computePresetTotals(catalog, Preset.STANDARD);
        check(stdTotals.resolvedIds().equals(List.of("base", "cli", "lib-clang", "build")),
            "standard dependency order includes required base and shared lib-clang before build");
        check(stdTotals.downloadBytes() == (120 + 65 + 150 + 87) * mib,
            "standard download bytes include base + cli + lib-clang + build");
        check(stdTotals.installedBytes() == (420 + 190 + 520 + 302) * mib,
            "standard installed bytes include base + cli + lib-clang + build");

        PlanTotals liteTotals = FirstRunInstallPlan.computePresetTotals(catalog, Preset.LITE);
        check(liteTotals.resolvedIds().equals(List.of("base", "cli")),
            "lite dependency order includes only base + cli (omits lib-clang and build)");
        check(liteTotals.downloadBytes() == (120 + 65) * mib,
            "lite download bytes include only base + cli");
        check(liteTotals.installedBytes() == (420 + 190) * mib,
            "lite installed bytes include only base + cli");

        Savings savings = FirstRunInstallPlan.computeLiteSavings(catalog);
        check(savings.downloadSavedBytes() == 237 * mib, "lite saves 237 MiB download over standard");
        check(savings.installedSavedBytes() == 822 * mib, "lite saves 822 MiB disk space over standard");
        check(savings.hasSavings(), "savings reports hasSavings=true");

        PlanTotals customTotals = FirstRunInstallPlan.computeTotals(catalog, List.of("cli", "python"));
        check(customTotals.resolvedIds().equals(List.of("base", "cli", "python")),
            "custom selection resolves base + cli + python");
        check(customTotals.installedBytes() == (420 + 190 + 160) * mib,
            "custom selection totals match selected modules + base");

        check(FirstRunInstallPlan.matchPreset(List.of("cli", "build"), catalog) == Preset.STANDARD,
            "matchPreset recognizes STANDARD");
        check(FirstRunInstallPlan.matchPreset(List.of("base", "cli", "build"), catalog) == Preset.STANDARD,
            "matchPreset ignores required base when matching STANDARD");
        check(FirstRunInstallPlan.matchPreset(List.of("cli"), catalog) == Preset.LITE,
            "matchPreset recognizes LITE");
        check(FirstRunInstallPlan.matchPreset(List.of("cli", "python"), catalog) == Preset.CUSTOM,
            "matchPreset recognizes CUSTOM");
        check(FirstRunInstallPlan.matchPreset(List.of(), catalog) == Preset.CUSTOM,
            "empty optional selection matches CUSTOM");
    }

    private static void testSisterAppRecommendation() {
        List<ModuleSpec> catalog = sampleCatalog();
        Savings savings = FirstRunInstallPlan.computeLiteSavings(catalog);

        check("ha.chi.codnexture".equals(FirstRunInstallPlan.sisterPackageOf("ha.chi.neo")),
            "HachiNeo sister package is ha.chi.codnexture");
        check("ha.chi.neo".equals(FirstRunInstallPlan.sisterPackageOf("ha.chi.codnexture")),
            "Codnexture sister package is ha.chi.neo");
        check("".equals(FirstRunInstallPlan.sisterPackageOf("com.example.other")),
            "unknown package has no sister package");
        check("Codnexture".equals(FirstRunInstallPlan.sisterAppLabelOf("ha.chi.neo")),
            "HachiNeo sister label is Codnexture");
        check("HachiNeo".equals(FirstRunInstallPlan.sisterAppLabelOf("ha.chi.codnexture")),
            "Codnexture sister label is HachiNeo");

        check(FirstRunInstallPlan.defaultPreset(false) == Preset.STANDARD,
            "without sister app default preset is STANDARD");
        check(FirstRunInstallPlan.defaultPreset(true) == Preset.LITE,
            "with sister app installed default preset is LITE");
        check(!FirstRunInstallPlan.shouldShowSisterHint(false, savings),
            "sister hint hidden when sister app not installed");
        check(FirstRunInstallPlan.shouldShowSisterHint(true, savings),
            "sister hint shown when sister app installed and savings > 0");
        check(!FirstRunInstallPlan.shouldShowSisterHint(true, new Savings(0L, 0L)),
            "sister hint hidden when manifest yields zero savings");

        // Initial preset recommends LITE when sister app installed and caller passes standard defaults,
        // while preserving explicit custom selections and never locking switching back to STANDARD.
        check(FirstRunInstallPlan.initialPreset(List.of("cli", "build"), catalog, false) == Preset.STANDARD,
            "initialPreset stays STANDARD when sister app absent");
        check(FirstRunInstallPlan.initialPreset(List.of("cli", "build"), catalog, true) == Preset.LITE,
            "initialPreset recommends LITE when sister app installed");
        check(FirstRunInstallPlan.initialPreset(List.of("cli", "python"), catalog, true) == Preset.CUSTOM,
            "initialPreset preserves explicit CUSTOM selection even when sister app installed");

        // User can always switch back to STANDARD after LITE recommendation
        Set<String> switchedBack = FirstRunInstallPlan.optionalModulesForPreset(Preset.STANDARD, catalog);
        check(switchedBack.equals(Set.of("cli", "build")),
            "switching back from LITE to STANDARD always yields full cli + build");
    }

    private static void testGhProxyFlagReadWrite() throws Exception {
        check(!FirstRunInstallPlan.isGhProxyEnabled(null), "null filesDir returns false");
        check(!FirstRunInstallPlan.setGhProxyEnabled(null, true), "setGhProxyEnabled(null, true) returns false");

        Path tmp = Files.createTempDirectory("gh-proxy-flag-test");
        try {
            File filesDir = tmp.resolve("files").toFile();
            check(!FirstRunInstallPlan.isGhProxyEnabled(filesDir),
                "missing filesDir defaults to disabled");

            boolean enabled = FirstRunInstallPlan.setGhProxyEnabled(filesDir, true);
            File flag = new File(filesDir, FirstRunInstallPlan.GH_PROXY_FLAG_FILE);
            check(enabled && flag.isFile(), "enabling creates files/.gh-proxy and returns true");
            check(FirstRunInstallPlan.isGhProxyEnabled(filesDir), "isGhProxyEnabled reads true after enable");
            check("1\n".equals(Files.readString(flag.toPath(), StandardCharsets.UTF_8)),
                ".gh-proxy content matches legacy '1\\n' format");

            // Idempotent re-enable
            check(FirstRunInstallPlan.setGhProxyEnabled(filesDir, true), "re-enabling remains true");

            // Disable deletes file
            boolean afterOff = FirstRunInstallPlan.setGhProxyEnabled(filesDir, false);
            check(!afterOff && !flag.exists(), "disabling deletes .gh-proxy and returns false");
            check(!FirstRunInstallPlan.isGhProxyEnabled(filesDir), "isGhProxyEnabled reads false after disable");

            // Idempotent re-disable
            check(!FirstRunInstallPlan.setGhProxyEnabled(filesDir, false), "re-disabling remains false");

            // Directory named .gh-proxy must not be treated as enabled
            check(flag.mkdirs(), "test setup created .gh-proxy directory");
            check(!FirstRunInstallPlan.isGhProxyEnabled(filesDir), "directory .gh-proxy treated as disabled");
            check(!FirstRunInstallPlan.setGhProxyEnabled(filesDir, true),
                "cannot enable when .gh-proxy is a directory");
            flag.delete();
        } finally {
            deleteRecursively(tmp.toFile());
        }
    }

    private static void testCycleAndUnknownErrors() {
        List<ModuleSpec> cyclic = List.of(
            new ModuleSpec("a", "optional", false, 10, 20, List.of("b")),
            new ModuleSpec("b", "optional", false, 10, 20, List.of("a"))
        );
        boolean threwCycle = false;
        try {
            FirstRunInstallPlan.resolveOrder(cyclic, List.of("a"));
        } catch (IllegalArgumentException expected) {
            threwCycle = true;
        }
        check(threwCycle, "cyclic module dependencies throw IllegalArgumentException");

        boolean threwUnknown = false;
        try {
            FirstRunInstallPlan.resolveOrder(sampleCatalog(), List.of("nonexistent"));
        } catch (IllegalArgumentException expected) {
            threwUnknown = true;
        }
        check(threwUnknown, "unknown module id throws IllegalArgumentException");
    }

    private static void testManifestQueriesDeclaration() throws Exception {
        Path manifest = locateRepoFile("android/AndroidManifest.xml");
        if (manifest == null) return;
        String xml = Files.readString(manifest, StandardCharsets.UTF_8);
        int qStart = xml.indexOf("<queries>");
        int qEnd = xml.indexOf("</queries>");
        check(qStart >= 0 && qEnd > qStart, "AndroidManifest.xml contains <queries> block");
        String queries = qStart >= 0 && qEnd > qStart ? xml.substring(qStart, qEnd) : "";
        check(queries.contains("android:name=\"ha.chi.neo\""),
            "AndroidManifest.xml <queries> declares ha.chi.neo for Android 11+ sister detection");
        check(queries.contains("android:name=\"ha.chi.codnexture\""),
            "AndroidManifest.xml <queries> declares ha.chi.codnexture for Android 11+ sister detection");
    }

    private static Path locateRepoFile(String rel) {
        String prop = System.getProperty("repo.root", "").trim();
        if (!prop.isEmpty()) {
            Path p = Paths.get(prop).resolve(rel);
            if (Files.exists(p)) return p;
        }
        Path cur = Paths.get("").toAbsolutePath();
        while (cur != null) {
            Path p = cur.resolve(rel);
            if (Files.exists(p)) return p;
            cur = cur.getParent();
        }
        return null;
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }
}
