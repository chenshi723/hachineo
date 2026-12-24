package ha.chi.neo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Updater 的纯逻辑版本比较、降级基线、安装包文件校验与网关忙闲探针协作者。
 */
final class UpdaterVersionHelper {
    private UpdaterVersionHelper() {}

    static boolean isSha(String h) {
        return h != null && h.matches("[0-9a-f]{64}");
    }

    static boolean hasZipHeader(File f) {
        if (f == null || !f.isFile() || f.length() < 4) return false;
        try (InputStream in = new FileInputStream(f)) {
            byte[] h = new byte[4];
            int n = 0;
            while (n < 4) {
                int r = in.read(h, n, 4 - n);
                if (r <= 0) return false;
                n += r;
            }
            return h[0] == 0x50 && h[1] == 0x4b && h[2] == 0x03 && h[3] == 0x04;
        } catch (Exception e) {
            return false;
        }
    }

    /** 后台线程检查 updates/*.apk 是否确实完整可用：非空匹配长度、ZIP 头 PK\x03\x04，若提供期望 sha256 则同步核对 */
    static boolean isReadyApk(File f, long expectedSize, String expectedSha) {
        if (f == null || !f.isFile() || expectedSize <= 0 || f.length() != expectedSize) return false;
        if (!hasZipHeader(f)) return false;
        if (isSha(expectedSha)) {
            try { return expectedSha.equals(Installer.sha256(f)); }
            catch (Exception e) { return false; }
        }
        return true;
    }

    /** 列表里最新的 App 版本号（不带 v），没有返回 "0" */
    static String latestApp(JSONArray rels, String appTagRe) {
        for (int i = 0; i < rels.length(); i++) {
            JSONObject r = rels.optJSONObject(i);
            if (r == null) continue;
            String tag = r.optString("tag_name");
            if (!r.optBoolean("draft") && tag.matches(appTagRe)) return tag.substring(1);
        }
        return "0";
    }

    /** 线上检查与自动暂存的最低版本基线：已装的与本 APK 钉的工具包取较新者 */
    static String devkitFloorOf(String installedTag, String pinTag) {
        String floor = null;
        for (String f : new String[] { installedTag, pinTag }) {
            if (f != null && f.startsWith("devkit-") && (floor == null || cmpVer(f.substring(7), floor.substring(7)) > 0)) {
                floor = f;
            }
        }
        return floor;
    }

    /** 暂存待装的工具包是否已过期（标签非法，或比线上/APK 基线 floor 旧） */
    static boolean stagedDevkitOutdated(String stagedTag, String floorTag) {
        if (stagedTag == null || !stagedTag.startsWith("devkit-")) return true;
        return floorTag != null && floorTag.startsWith("devkit-")
            && cmpVer(stagedTag.substring(7), floorTag.substring(7)) < 0;
    }

    /** 已有 ready 暂存包时是否继续保留：仅当暂存包版本 >= 线上 best 时保留，否则允许被验过签的新版计划替换 */
    static boolean stagedKeepsOver(String stagedTag, String bestTag) {
        if (stagedTag == null || !stagedTag.startsWith("devkit-")) return false;
        if (bestTag == null || !bestTag.startsWith("devkit-")) return true;
        return cmpVer(stagedTag.substring(7), bestTag.substring(7)) >= 0;
    }

    /**
     * 实际安装（本地包 / 手动装 / 修复）时是否构成降级：返回被降级的基准 tag，不构成降级返回 null。
     * · 修复（repairing=true）重装当前已装同版本绝不算降级（哪怕已装版本比新 APK 钉子旧）；
     * · 已知当前已装版本 installedTag 时，以真实已装版本为准（从 10.28 本地升到 11.21.1 是升级而非降级）；
     * · 已装版本未知时，退回以本 APK 钉子 pinTag 兜底防回退（0.6.9 审计 14-03）。
     */
    static String downgradeFloorForInstall(String targetTag, String installedTag, String pinTag, boolean repairing) {
        if (targetTag == null || !targetTag.startsWith("devkit-")) return null;
        boolean hasInstalled = installedTag != null && installedTag.startsWith("devkit-");
        if (hasInstalled) {
            if (repairing && targetTag.equals(installedTag)) return null;
            return cmpVer(targetTag.substring(7), installedTag.substring(7)) < 0 ? installedTag : null;
        }
        if (repairing && pinTag != null && targetTag.equals(pinTag)) return null;
        if (pinTag != null && pinTag.startsWith("devkit-") && cmpVer(targetTag.substring(7), pinTag.substring(7)) < 0) {
            return pinTag;
        }
        return null;
    }

    /**
     * upd_apply 不带版本号时装哪一版：先取当前渠道查到的 latest。
     * 用户卸载过（claudeOff）时 checkClaude 早退、latest 永远是空的，以前只会回「先检查更新」而检查又不查（死锁）：
     * 这时按渠道设置回落——固定了就装固定的那版，否则装 stable / latest 渠道当前版。返回空 = 确实得先检查
     */
    static String claudeApplyVer(String ver, String latest, boolean off, String channel, String pin) {
        String v = ver == null ? "" : ver.trim();
        if (!v.isEmpty()) return v;
        if (latest != null && !latest.isEmpty()) return latest;
        if (!off) return "";
        if ("pinned".equals(channel) && pin != null && !pin.trim().isEmpty()) return pin.trim();
        return "latest".equals(channel) ? "latest" : "stable";
    }

    static boolean pingGateway() {
        HttpURLConnection c = null;
        try {
            c = Env.gateway("/api/status");
            c.setConnectTimeout(800);
            c.setReadTimeout(1500);
            return c.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 网关在跑任务（或排着队）吗。问不到就当忙，宁可不打断 */
    static boolean gatewayBusy() {
        HttpURLConnection c = null;
        try {
            c = Env.gateway("/api/status");
            c.setConnectTimeout(800);
            c.setReadTimeout(3000);
            if (c.getResponseCode() != 200) return true;
            JSONObject o = new JSONObject(new String(readAll(c.getInputStream()), StandardCharsets.UTF_8));
            return o.optBoolean("busy") || o.optInt("queued") > 0;
        } catch (Exception e) {
            return pingGateway(); // 网关没起来 = 不忙；起着却问不清 = 当忙
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 比版本号。带后缀的预发布版（0.2.0-rc1）排在同号正式版（0.2.0）前面。
     *  0.2.0 以前把 "0.2.0-rc1" 整串拆成 0.2.0.1，判成比 0.2.0 还新，rc1 用户因此收不到 0.2.0 */
    static int cmpVer(String a, String b) {
        String[] pa = a.split("-", 2), pb = b.split("-", 2);
        int c = cmpNums(pa[0], pb[0]);
        if (c != 0) return c;
        boolean sa = pa.length > 1, sb = pb.length > 1;
        if (sa != sb) return sa ? -1 : 1;
        return sa ? cmpPre(pa[1], pb[1]) : 0;
    }

    private static int cmpPre(String a, String b) {
        String sa = a.split("\\+", 2)[0], sb = b.split("\\+", 2)[0];
        String[] x = sa.split("\\."), y = sb.split("\\.");
        int n = Math.min(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int c = cmpPrePart(x[i], y[i]);
            if (c != 0) return c;
        }
        return Integer.compare(x.length, y.length);
    }

    private static int cmpPrePart(String a, String b) {
        int ia = 0, ib = 0, la = a.length(), lb = b.length();
        while (ia < la && ib < lb) {
            boolean da = Character.isDigit(a.charAt(ia)), db = Character.isDigit(b.charAt(ib));
            if (da && db) {
                int ja = ia, jb = ib;
                while (ja < la && Character.isDigit(a.charAt(ja))) ja++;
                while (jb < lb && Character.isDigit(b.charAt(jb))) jb++;
                String p = a.substring(ia, ja).replaceFirst("^0+", "");
                String q = b.substring(ib, jb).replaceFirst("^0+", "");
                int c = p.length() != q.length() ? Integer.compare(p.length(), q.length()) : p.compareTo(q);
                if (c != 0) return c < 0 ? -1 : 1;
                ia = ja; ib = jb;
            } else if (da != db) {
                return da ? -1 : 1;
            } else {
                int ja = ia, jb = ib;
                while (ja < la && !Character.isDigit(a.charAt(ja))) ja++;
                while (jb < lb && !Character.isDigit(b.charAt(jb))) jb++;
                int c = a.substring(ia, ja).compareToIgnoreCase(b.substring(ib, jb));
                if (c != 0) return c < 0 ? -1 : 1;
                ia = ja; ib = jb;
            }
        }
        return Integer.compare(la - ia, lb - ib);
    }

    private static int cmpNums(String a, String b) {
        String[] x = a.split("[^0-9]+"), y = b.split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            // 按字符串比数值：超过 long 的数字段 parseLong 会抛（审查 10-30 第九份 安卓低16）
            String p = i < x.length ? x[i].replaceFirst("^0+", "") : "";
            String q = i < y.length ? y[i].replaceFirst("^0+", "") : "";
            int c = p.length() != q.length() ? Integer.compare(p.length(), q.length()) : p.compareTo(q);
            if (c != 0) return c < 0 ? -1 : 1;
        }
        return 0;
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int r; (r = in.read(buf)) > 0; ) b.write(buf, 0, r);
        return b.toByteArray();
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { /* 定时循环被中断时直接醒来 */ }
    }
}
