package ha.chi.neo;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 用户点过头的安全开关（特权命令免确认、保活增强、设备工具总开关、读屏模式、无线 ADB 保活等）存在哪。
 * 支持硬件密钥认证单次签名、同一次「设备与权限」停留的 PageConsent 委托复用，以及弹窗内到期续期验证。
 */
final class Consent {
    static final String TAG = "hachineo-consent";
    static final String NOASK = "noask", KEEPALIVE = "keepalive", DEV_ON = "dev.on", DEV_A11Y = "dev.a11y",
        WEBDEBUG = "webdebug", SHZ_AUTO = "shz.autostart", SHZ_TCP = "shz.adb.keepalive";
    private static final String PREFS = "consent", ALIAS = "cc_consent_";
    /** 本次运行确认过或验过签的：名字 → 值 */
    private static final Map<String, String> MEM = new ConcurrentHashMap<>();
    /** 等着弹锁屏验证去签名的（只由 grant 放进来，外面没法塞） */
    private static final ArrayDeque<String[]> PENDING = new ArrayDeque<>();
    private static final Map<String, String[]> PAGE_REQUESTS = new java.util.HashMap<>();
    private static final Object LOCK = new Object();
    private static final Object KS_LOCK = new Object();
    /** Google 硬件密钥认证根的公钥（SubjectPublicKeyInfo 的 SHA-256）：RSA 老根，和 2025 年起的 EC P-384 根。 */
    static final java.util.Set<String> ROOTS = new java.util.HashSet<>(java.util.Arrays.asList(
        "feb2ea7551ee316ed4bb443c8293b884dbfdea40b603ee3e4f4a897e4580fbae",
        "3ee44512a1af2beb39c889490c60ea3f82e43f5d5a5532f5ab9419f676cd07ec"));

    private static SharedPreferences sp(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    private static byte[] msg(Context c, String name, String value) {
        return (c.getPackageName() + "\0consent\0" + name + "\0" + value).getBytes(StandardCharsets.UTF_8);
    }
    /** 生成钥匙时放进认证扩展的 challenge：绑定这条同意的名字和值 */
    private static byte[] challenge(Context c, String name, String value) throws Exception {
        return java.security.MessageDigest.getInstance("SHA-256").digest(msg(c, name, value));
    }
    /** 这条的认证链验不验得过：过了返回叶子证书，不过返回 null（原因进日志） */
    private static java.security.cert.X509Certificate attested(Context c, KeyStore ks, String name, String value) throws Exception {
        java.security.cert.Certificate[] ch = ks.getCertificateChain(ALIAS + name);
        java.util.Date d = ks.getCreationDate(ALIAS + name);
        if (ch == null || d == null) { Log.w(TAG, name + " 没有认证链"); return null; }
        java.security.cert.X509Certificate[] x = new java.security.cert.X509Certificate[ch.length];
        for (int i = 0; i < ch.length; i++) {
            if (!(ch[i] instanceof java.security.cert.X509Certificate)) return null;
            x[i] = (java.security.cert.X509Certificate) ch[i];
        }
        String why = KeyAttest.check(x, ROOTS, challenge(c, name, value), c.getPackageName(), d.getTime());
        if (!why.isEmpty()) { Log.w(TAG, name + " 的认证链验不过：" + why); return null; }
        return x[0];
    }

    private static final Map<String, String> BAD_SIG = new ConcurrentHashMap<>();

    /** 当前值；没同意过（或签名验不过）返回 null */
    static String get(Context c, String name) {
        String v = MEM.get(name);
        if (v != null) return v;
        SharedPreferences p = sp(c);
        String page = p.getString("page." + name, null);
        if (page != null && !page.equals(BAD_SIG.get(name))) {
            boolean[] permanent = new boolean[1];
            String restored = PageConsent.restore(c, name, page, permanent);
            if (restored != null) {
                synchronized (LOCK) {
                    String current = MEM.get(name);
                    if (current != null) return current;
                    if (page.equals(p.getString("page." + name, null))) {
                        MEM.put(name, restored);
                        return restored;
                    }
                }
            } else if (permanent[0]) {
                synchronized (LOCK) {
                    if (page.equals(p.getString("page." + name, null))) BAD_SIG.put(name, page);
                }
            }
        }
        String val = p.getString("v." + name, null), sig = p.getString("s." + name, null);
        if (val == null || sig == null) return null;
        String token = val + "\0" + sig;
        if (token.equals(BAD_SIG.get(name))) return null;
        Boolean verified = verify(c, name, val, sig);
        if (verified != Boolean.TRUE) {
            if (verified == Boolean.FALSE) BAD_SIG.put(name, token);
            Log.w(TAG, name + (verified == Boolean.FALSE ? " 的签名验不过，当作没同意" : " 的签名这次核不了，当作没同意"));
            return null;
        }
        synchronized (LOCK) {
            String cur = MEM.get(name);
            if (cur != null) return cur;
            SharedPreferences p2 = sp(c);
            if (val.equals(p2.getString("v." + name, null)) && sig.equals(p2.getString("s." + name, null))) {
                MEM.put(name, val);
                return val;
            }
            return null;
        }
    }
    static boolean on(Context c, String name) { return get(c, name) != null; }

    /** 能不能存到下次启动：安卓 11+（每次验证的钥匙 + 锁屏密码验证）且设了锁屏 */
    static boolean persistable(Context c) {
        if (Build.VERSION.SDK_INT < 30) return false;
        KeyguardManager km = c.getSystemService(KeyguardManager.class);
        return km != null && km.isDeviceSecure();
    }

    private static final Map<String, Long> GEN = new java.util.HashMap<>();
    private static final Map<String, Long> KEY_GEN = new java.util.HashMap<>();
    private static long genSeq = 0;

    private static long nextGenLocked(String name) {
        long g = ++genSeq;
        GEN.put(name, g);
        return g;
    }

    static void grant(Context c, String name, String value) { grant(c, name, value, null); }

    static void grant(Context c, String name, String value, String pageVisit) {
        final long dropGen;
        final boolean canPersist;
        synchronized (LOCK) {
            dropGen = nextGenLocked(name);
            PAGE_REQUESTS.remove(name);
            if (verifiedGrant != null && verifiedGrant.name.equals(name)) verifiedGrant = null;
            MEM.put(name, value);
            clearSavedPrefsLocked(c, name);
            canPersist = persistable(c);
            PENDING.removeIf((x) -> x[0].equals(name));
            if (canPersist) {
                final long jobGen = nextGenLocked(name);
                String[] request = new String[]{ name, value, pageVisit, String.valueOf(jobGen) };
                if (pageVisit != null) PAGE_REQUESTS.put(name, request);
                PENDING.add(request);
            }
        }
        dropKeyOutsideLock(name, dropGen);
        if (!canPersist) return;
        try { c.startActivity(MainActivity.internal(c, MainActivity.ACTION_CONSENT).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (Exception e) { Log.w(TAG, "弹不出锁屏验证", e); }
    }

    /** 关掉：内存、存档、钥匙一起清。不用验证 */
    static void revoke(Context c, String name) {
        final long dropGen;
        synchronized (LOCK) {
            dropGen = nextGenLocked(name);
            PAGE_REQUESTS.remove(name);
            if (verifiedGrant != null && verifiedGrant.name.equals(name)) verifiedGrant = null;
            MEM.remove(name);
            PENDING.removeIf((x) -> x[0].equals(name));
            clearSavedPrefsLocked(c, name);
        }
        dropKeyOutsideLock(name, dropGen);
    }

    private static void deleteKeyUpToGen(String name, long dropGen) {
        synchronized (KS_LOCK) {
            Long kg = KEY_GEN.get(name);
            if (kg != null && kg > dropGen) return;
            try { KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null); ks.deleteEntry(ALIAS + name); }
            catch (Exception e) { Log.w(TAG, "删钥匙失败 " + name, e); }
            KEY_GEN.put(name, dropGen);
        }
    }

    private static void clearSavedPrefsLocked(Context c, String name) {
        PageConsent.removeMarker(name);
        BAD_SIG.remove(name);
        SharedPreferences p = sp(c);
        boolean hasLegacy = p.contains("v." + name) || p.contains("s." + name);
        boolean hasPage = p.contains("page." + name);
        if (hasLegacy || hasPage) {
            p.edit().remove("page." + name).remove("v." + name).remove("s." + name).commit();
        }
        if (hasPage) PageConsent.pruneUnusedRootsAsync(c);
    }

    private static void dropKeyOutsideLock(String name, long dropGen) {
        boolean onMain = false;
        try { onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper(); }
        catch (Throwable ignored) { /* 非 Android Looper 环境按非主线程处理 */ }
        if (onMain) new Thread(() -> deleteKeyUpToGen(name, dropGen), "consent-drop").start();
        else deleteKeyUpToGen(name, dropGen);
    }

    /** 老版本明文存的开关：一律不认，删掉。返回删掉了几项，给更新说明 / 日志用 */
    static int dropLegacy(Context c) {
        int n = 0;
        SharedPreferences pr = c.getSharedPreferences("priv", Context.MODE_PRIVATE), dv = c.getSharedPreferences(DeviceTools.PREFS, Context.MODE_PRIVATE);
        if (pr.contains("noask") || pr.contains("keepalive")) {
            n += (pr.getBoolean("noask", false) ? 1 : 0) + (pr.getBoolean("keepalive", false) ? 1 : 0);
            pr.edit().remove("noask").remove("keepalive").commit();
        }
        if (dv.contains("on") || dv.contains("a11y") || dv.contains("a11yOk")) {
            n += (dv.getBoolean("on", false) ? 1 : 0) + ("off".equals(dv.getString("a11y", "off")) ? 0 : 1);
            dv.edit().remove("on").remove("a11y").remove("a11yOk").commit();
        }
        if (n > 0) Log.w(TAG, "老版本明文存的 " + n + " 项同意已作废，要重新打开");
        return n;
    }

    private static String label(String name, String value) {
        switch (name) {
            case NOASK: return Tr.t("特权命令不再逐条确认");
            case KEEPALIVE: return Tr.t("后台保活增强");
            case SHZ_AUTO: return Tr.t("开机后自动激活 Shizuku");
            case SHZ_TCP: return Tr.t("无线 ADB 保活");
            case DEV_ON: return Tr.t("设备工具");
            case WEBDEBUG: return Tr.t("网页调试");
            case DEV_A11Y: return "on".equals(value) ? Tr.t("读屏和点按：常开") : Tr.t("读屏和点按：用时自动开");
            default: return name;
        }
    }

    // ── 弹窗内到期续期验证（验证通过前不发布内存态或落盘态）──
    private static boolean running;
    private static final class VerifiedGrant {
        final String name, value;
        final BooleanSupplier current;
        final Consumer<Boolean> complete;
        final CancellationSignal cancel = new CancellationSignal();
        boolean finished;

        VerifiedGrant(String name, String value, BooleanSupplier current, Consumer<Boolean> complete) {
            this.name = name; this.value = value; this.current = current; this.complete = complete;
        }
    }
    private static VerifiedGrant verifiedGrant;

    /** 60 秒特权确认超时或弹窗关闭时主动取消仍在显示的续期 BiometricPrompt，防孤儿验证框锁死 Consent.running。 */
    static void cancelVerifiedGrant() {
        CancellationSignal sig;
        synchronized (LOCK) {
            sig = verifiedGrant != null && !verifiedGrant.finished ? verifiedGrant.cancel : null;
        }
        if (sig != null) {
            try { sig.cancel(); } catch (RuntimeException ignored) { /* 取消信号异常忽略 */ }
        }
    }

    static void grantAfterVerification(Activity a, String name, String value, BooleanSupplier current, Consumer<Boolean> complete) {
        VerifiedGrant request = new VerifiedGrant(name, value, current, complete);
        final long reqGen;
        synchronized (LOCK) {
            if (running || !PENDING.isEmpty() || !persistable(a) || !current.getAsBoolean() || MEM.containsKey(name)) {
                complete.accept(false);
                return;
            }
            reqGen = nextGenLocked(name);
            verifiedGrant = request;
            running = true;
        }
        new Thread(() -> {
            try {
                if (get(a, name) != null) {
                    a.runOnUiThread(() -> finishVerifiedGrant(a, request, false));
                    return;
                }
                Signature signature = signing(a, name, value, reqGen);
                a.runOnUiThread(() -> verifyGrant(a, request, signature));
            } catch (Exception e) {
                Log.w(TAG, "无法准备续期验证", e);
                a.runOnUiThread(() -> finishVerifiedGrant(a, request, false));
            }
        }, "consent-renewal").start();
    }

    private static void verifyGrant(Activity a, VerifiedGrant request, Signature signature) {
        boolean abort = false;
        synchronized (LOCK) {
            if (signature == null || verifiedGrant != request || !request.current.getAsBoolean() || a.isFinishing() || a.isDestroyed()) {
                abort = true;
            }
        }
        if (abort) { finishVerifiedGrant(a, request, false); return; }
        try {
            BiometricPrompt prompt = new BiometricPrompt.Builder(a)
                .setTitle(Tr.t("用锁屏验证保存这项设置"))
                .setSubtitle(label(request.name, request.value))
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build();
            prompt.authenticate(new BiometricPrompt.CryptoObject(signature), request.cancel, a.getMainExecutor(),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                        boolean saved = false;
                        try {
                            Signature signer = r.getCryptoObject().getSignature();
                            signer.update(msg(a, request.name, request.value));
                            String sig = Base64.encodeToString(signer.sign(), Base64.NO_WRAP);
                            synchronized (LOCK) {
                                if (verifiedGrant == request && request.current.getAsBoolean() && !a.isFinishing() && !a.isDestroyed()) {
                                    PageConsent.removeMarker(request.name);
                                    saved = sp(a).edit().remove("page." + request.name)
                                        .putString("v." + request.name, request.value)
                                        .putString("s." + request.name, sig).commit();
                                    if (saved) {
                                        BAD_SIG.remove(request.name);
                                        MEM.put(request.name, request.value);
                                    } else {
                                        sp(a).edit().remove("v." + request.name).remove("s." + request.name).commit();
                                    }
                                }
                            }
                        } catch (Exception e) { Log.w(TAG, "续期签名保存失败", e); }
                        finishVerifiedGrant(a, request, saved);
                    }
                    @Override public void onAuthenticationError(int code, CharSequence message) {
                        finishVerifiedGrant(a, request, false);
                    }
                });
        } catch (RuntimeException e) {
            Log.w(TAG, "无法显示续期验证", e);
            finishVerifiedGrant(a, request, false);
        }
    }

    private static void finishVerifiedGrant(Activity a, VerifiedGrant request, boolean saved) {
        synchronized (LOCK) {
            if (request.finished) return;
            request.finished = true;
            verifiedGrant = null;
            running = false;
        }
        request.complete.accept(saved);
        runNext(a);
    }

    private static Signature signing(Context c, String name, String value, long jobGen) throws Exception {
        PrivateKey k;
        synchronized (KS_LOCK) {
            Long kg = KEY_GEN.get(name);
            if (jobGen > 0 && kg != null && kg > jobGen) return null;
            KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            g.initialize(new KeyGenParameterSpec.Builder(ALIAS + name, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .setInvalidatedByBiometricEnrollment(false)
                .setAttestationChallenge(challenge(c, name, value))
                .build());
            k = g.generateKeyPair().getPrivate();
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null);
            if (attested(c, ks, name, value) == null) {
                try { ks.deleteEntry(ALIAS + name); } catch (Exception ignored) { /* 清理未通过认证的临时钥匙 */ }
                return null;
            }
            if (jobGen > 0) KEY_GEN.put(name, jobGen);
        }
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(k);
        return signature;
    }

    // ── 签名（主线程，MainActivity 收到 ACTION_CONSENT 时调）──
    static void runNext(Activity a) {
        try { runNext0(a); }
        catch (Throwable t) {
            Log.w(TAG, "锁屏签名出错", t);
            synchronized (LOCK) { running = false; }
        }
    }

    private static void runNext0(Activity a) {
        String[] job;
        synchronized (LOCK) {
            if (running) return;
            if (a.isDestroyed() || a.isFinishing()) return;
            job = PENDING.poll();
            if (job == null) return;
            if (!job[1].equals(MEM.get(job[0]))) { a.runOnUiThread(() -> runNext(a)); return; }
            running = true;
        }
        final String name = job[0], value = job[1];
        if (job[2] != null) {
            PageConsent.runJob(a, job, label(name, value), LOCK,
                () -> currentPageRequest(a, job),
                toast -> finishPage(a, job, toast));
            return;
        }
        long parsedGen = 0;
        try { if (job.length > 3 && job[3] != null) parsedGen = Long.parseLong(job[3]); }
        catch (Exception ignored) { /* 忽略非数字代次 */ }
        final long jobGen = parsedGen;
        new Thread(() -> {
            final Signature s;
            try {
                if (jobGen > 0) {
                    synchronized (KS_LOCK) {
                        Long kg = KEY_GEN.get(name);
                        if (kg != null && kg > jobGen) { a.runOnUiThread(() -> done(a, null)); return; }
                    }
                }
                s = signing(a, name, value, jobGen);
                if (s == null) {
                    a.runOnUiThread(() -> done(a, Tr.f("这台设备做不了硬件密钥认证，「{0}」只在这次运行有效", label(name, value))));
                    return;
                }
            } catch (Exception e) {
                Log.w(TAG, "生成签名钥匙失败", e);
                a.runOnUiThread(() -> done(a, Tr.f("没能保存「{0}」，只在这次运行有效：", label(name, value)) + e.getMessage()));
                return;
            }
            a.runOnUiThread(() -> {
                if (a.isDestroyed() || a.isFinishing()) {
                    synchronized (LOCK) {
                        if (value.equals(MEM.get(name))) {
                            PENDING.removeIf((x) -> x[0].equals(name));
                            PENDING.addFirst(job);
                        }
                        running = false;
                    }
                    return;
                }
                BiometricPrompt bp = new BiometricPrompt.Builder(a)
                    .setTitle(Tr.t("用锁屏验证保存这项设置"))
                    .setSubtitle(label(name, value))
                    .setDescription(EngineMeta.currentIsCodex()
                        ? Tr.t("验证后，重启 Codnexture 也会保持打开。不验证的话只在这次运行有效。这样别的程序就改不了这项设置。")
                        : Tr.t("验证后，重启 HachiNeo 也会保持打开。不验证的话只在这次运行有效。这样别的程序就改不了这项设置。"))
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                    .build();
                try {
                    bp.authenticate(new BiometricPrompt.CryptoObject(s), new CancellationSignal(), a.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                        @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                            try {
                                Signature sg = r.getCryptoObject().getSignature();
                                sg.update(msg(a, name, value));
                                String sig = Base64.encodeToString(sg.sign(), Base64.NO_WRAP);
                                synchronized (LOCK) {
                                    if (value.equals(MEM.get(name))) {
                                        BAD_SIG.remove(name);
                                        sp(a).edit().putString("v." + name, value).putString("s." + name, sig).commit();
                                    }
                                }
                                done(a, Tr.f("已保存「{0}」", label(name, value)));
                            } catch (Exception e) {
                                Log.w(TAG, "签名失败", e);
                                done(a, Tr.f("签名失败，「{0}」只在这次运行有效", label(name, value)));
                            }
                        }
                        @Override public void onAuthenticationError(int code, CharSequence err) {
                            Log.i(TAG, "锁屏验证取消/出错 " + code + ": " + err);
                            done(a, Tr.f("没有保存，「{0}」只在这次运行有效", label(name, value)));
                        }
                    });
                } catch (Exception e) {
                    Log.w(TAG, "弹锁屏验证失败", e);
                    done(a, Tr.f("没能弹出锁屏验证，「{0}」只在这次运行有效", label(name, value)));
                }
            });
        }, "consent-keygen").start();
    }

    private static boolean currentPageRequest(Activity a, String[] job) {
        synchronized (LOCK) {
            return PAGE_REQUESTS.get(job[0]) == job && PageConsent.current(a, job[2]);
        }
    }

    private static void finishPage(Activity a, String[] job, String toast) {
        synchronized (LOCK) {
            if (PAGE_REQUESTS.get(job[0]) != job) toast = null;
            else PAGE_REQUESTS.remove(job[0]);
        }
        done(a, toast);
    }

    private static void done(Activity a, String toast) {
        synchronized (LOCK) { running = false; }
        a.runOnUiThread(() -> {
            if (a.isDestroyed()) return;
            if (toast != null) {
                try { android.widget.Toast.makeText(a, toast, android.widget.Toast.LENGTH_LONG).show(); }
                catch (Exception ignored) { /* 忽略界面销毁期 Toast 异常 */ }
            }
            runNext(a);
        });
    }

    // ── 验签 ──
    private static Boolean verify(Context c, String name, String value, String sig) {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null);
            KeyStore.Entry e = ks.getEntry(ALIAS + name, null);
            if (!(e instanceof KeyStore.PrivateKeyEntry)) return false;
            KeyStore.PrivateKeyEntry pe = (KeyStore.PrivateKeyEntry) e;
            KeyInfo ki = KeyFactory.getInstance(pe.getPrivateKey().getAlgorithm(), "AndroidKeyStore").getKeySpec(pe.getPrivateKey(), KeyInfo.class);
            if (!keyOk(ki.getOrigin(), ki.isUserAuthenticationRequired(), ki.getUserAuthenticationValidityDurationSeconds())) return false;
            java.security.cert.X509Certificate leaf = attested(c, ks, name, value);
            if (leaf == null) return false;
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initVerify(leaf.getPublicKey());
            s.update(msg(c, name, value));
            return s.verify(Base64.decode(sig, Base64.NO_WRAP));
        } catch (Exception ex) { Log.w(TAG, "验签出错 " + name, ex); return null; }
    }

    /** 规则在 PrivRules（好在宿主上测） */
    static boolean keyOk(int origin, boolean authRequired, int validitySec) {
        return PrivRules.consentKeyOk(origin, authRequired, validitySec);
    }
}
