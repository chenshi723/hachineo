package ha.chi.neo;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * P0 桥接隔离与包名参数化纯逻辑回归（零 aapt2）：
 * 验证 AppConfig 参数化常量、Env.port()/host() 非内联访问、退役桥接空桩彻底移除及 Env.resetBoot() 凭据失效保护。
 */
public final class P0BridgeEnvTest {
    private static int fail = 0;

    private static void check(String name, boolean ok) {
        if (!ok) {
            fail++;
            System.out.println("FAIL " + name);
        }
    }

    private static void eq(String name, Object got, Object want) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (!ok) {
            fail++;
            System.out.println("FAIL " + name + ": got=" + got + " want=" + want);
        }
    }

    public static void main(String[] args) {
        // 1. 包名参数化常量一致（纯 JVM 回归使用正式包桩 ha.chi.neo）
        eq("Docs.AUTH parameterized", Docs.AUTH, AppConfig.APP_PKG + ".docs");
        eq("Share.AUTH parameterized", Share.AUTH, AppConfig.APP_PKG + ".share");
        eq("Events.ACTION_INSTALLED", Events.ACTION_INSTALLED, AppConfig.APP_PKG + ".INSTALLED");
        eq("Events.ACTION_PAIR", Events.ACTION_PAIR, AppConfig.APP_PKG + ".PAIR");
        eq("GatewayService.ACTION_STOP", GatewayService.ACTION_STOP, AppConfig.APP_PKG + ".STOP");
        eq("GatewayService.ACTION_BOOT", GatewayService.ACTION_BOOT, AppConfig.APP_PKG + ".BOOT");
        eq("Notify.ACTION_DENY", Notify.ACTION_DENY, AppConfig.APP_PKG + ".PERM_DENY");
        eq("Notify.ACTION_OPEN", Notify.ACTION_OPEN, AppConfig.APP_PKG + ".OPEN_SESSION");
        eq("Usb.ACTION", Usb.ACTION, AppConfig.APP_PKG + ".USB_PERMISSION");
        eq("MainActivity.ACTION_APPLY_DEVKIT", MainActivity.ACTION_APPLY_DEVKIT, AppConfig.APP_PKG + ".APPLY_DEVKIT");

        // 2. Env.port() / Env.host() 直连本机网关，且退役桥接桩已移除（防回潮）
        eq("Env.port default", Env.port(), AppConfig.PORT);
        eq("Env.host default", Env.host(), Env.HOST);
        eq("NativeHostBridge.gatewayPort", NativeHostBridge.gatewayPort(), AppConfig.PORT);
        check("NativeHostBridge.bridgeOnly retired", noDeclaredMethod(NativeHostBridge.class, "bridgeOnly"));
        check("NativeHostBridge.shareMimeFor retired", noDeclaredMethod(NativeHostBridge.class, "shareMimeFor",
            String.class, String.class));
        check("NativeHostBridge.guardServiceWorkers retired", noDeclaredMethod(NativeHostBridge.class, "guardServiceWorkers"));
        check("Env.applyBridge retired", noDeclaredMethod(Env.class, "applyBridge",
            String.class, int.class, String.class, String.class, String.class));
        check("NativeHostBridge.appPkg retired", noDeclaredMethod(NativeHostBridge.class, "appPkg"));
        check("NativeHostBridge.resetGatewayBoot retired", noDeclaredMethod(NativeHostBridge.class, "resetGatewayBoot"));

        // 3. Env 无 static final int PORT 编译期内联字段
        boolean hasPortField = true;
        try {
            Env.class.getDeclaredField("PORT");
        } catch (NoSuchFieldException e) {
            hasPortField = false;
        }
        check("Env.PORT compile-time final field removed", !hasPortField);

        // 4. P4 单包配置与 DevBridgeProvider 彻底退场校验
        eq("AppConfig.BRIDGE_ONLY is false", AppConfig.BRIDGE_ONLY, false);
        eq("AppConfig.WITH_DEV_BRIDGE is false", AppConfig.WITH_DEV_BRIDGE, false);
        eq("AppConfig.APP_PKG is ha.chi.neo", AppConfig.APP_PKG, "ha.chi.neo");
        eq("NativeHostBridge.withDevBridge", NativeHostBridge.withDevBridge(), false);
        boolean devBridgeAbsent = false;
        try {
            Class.forName("ha.chi.neo.DevBridgeProvider");
        } catch (ClassNotFoundException expected) {
            devBridgeAbsent = true;
        }
        check("DevBridgeProvider class absent", devBridgeAbsent);

        // 5. Env.resetBoot() 必须立即失效 NativeHostBridge.hasProvedGatewayCredentials()
        try {
            Field tfField = Env.class.getDeclaredField("tokenFile");
            tfField.setAccessible(true);
            File origTokenFile = (File) tfField.get(null);
            Field bcField = Env.class.getDeclaredField("bootCookie");
            bcField.setAccessible(true);
            String origBootCookie = (String) bcField.get(null);
            String origSpawnKey = Env.spawnKey;
            File tmpTok = Files.createTempFile("p0-env-tok-", ".tmp").toFile();
            try {
                Files.writeString(tmpTok.toPath(), "test-gw-token", StandardCharsets.UTF_8);
                tfField.set(null, tmpTok);
                Env.spawnKey = "test-spawn-key";
                bcField.set(null, "test-boot-cookie");
                NativeHostBridge.notifyGatewayReady();
                check("NativeHostBridge.hasProvedGatewayCredentials true after notifyGatewayReady",
                    NativeHostBridge.hasProvedGatewayCredentials());
                Env.resetBoot();
                check("Env.resetBoot clears currentCookie and invalidates hasProvedGatewayCredentials",
                    Env.currentCookie().isEmpty() && !NativeHostBridge.hasProvedGatewayCredentials());
                bcField.set(null, "stale-cookie");
                check("Env.resetBoot invalidated gateway proof generation",
                    !NativeHostBridge.hasProvedGatewayCredentials());
            } finally {
                bcField.set(null, origBootCookie);
                Env.spawnKey = origSpawnKey;
                tfField.set(null, origTokenFile);
                Env.resetBoot();
                tmpTok.delete();
            }
        } catch (Exception e) {
            fail++;
            System.out.println("FAIL Env.resetBoot proof invalidation: " + e);
        }

        if (fail > 0) System.exit(1);
        System.out.println("PASS P0BridgeEnvTest");
    }

    private static boolean noDeclaredMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            cls.getDeclaredMethod(name, params);
            return false;
        } catch (NoSuchMethodException expected) {
            return true;
        }
    }
}
