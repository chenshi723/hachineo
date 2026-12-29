package ha.chi.neo;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.OpenableColumns;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 往外发文件：会话导出包、日志包，经系统分享面板交给别的应用。
 *
 * 自己写一个最小的 ContentProvider，不引 androidx 的 FileProvider（构建链里没有它）。
 * 不导出，只靠分享时随 Intent 发出的一次性读授权访问；只认三个目录，别的路径一概拒绝。
 */
public final class Share extends ContentProvider {
    static final String AUTH = AppConfig.APP_PKG + ".share";

    /** URI 第一段 → 允许的根目录 */
    private static File root(Context c, String name) {
        Env env = new Env(c);
        switch (name) {
            case "logs": return new File(env.files, "cache/share");
            case "exports": return new File(env.home, "exports");
            case "sexports": { File s = env.shared(); return s == null ? null : new File(s, "exports"); }
            case "camera": return Camera.dir(c);          // 拍照：系统相机往这里写（只有这个根可写）
            default: return null;
        }
    }

    /** 绝对路径 → content:// 地址；不在允许的目录里就返回 null */
    static Uri uriFor(Context c, File f) throws IOException {
        String p = f.getCanonicalPath();
        for (String r : new String[]{"logs", "exports", "sexports", "camera"}) {
            File d = root(c, r);
            if (d == null) continue;
            String dp = d.getCanonicalPath() + "/";
            if (p.startsWith(dp)) return new Uri.Builder().scheme("content").authority(AUTH).appendPath(r).appendEncodedPath(Uri.encode(p.substring(dp.length()), "/")).build();
        }
        return null;
    }

    private File fileFor(Uri u) throws FileNotFoundException {
        java.util.List<String> seg = u.getPathSegments();
        if (seg.size() < 2) throw new FileNotFoundException();
        File d = root(getContext(), seg.get(0));
        if (d == null) throw new FileNotFoundException();
        try {
            File f = new File(d, String.join("/", seg.subList(1, seg.size()))).getCanonicalFile();
            if (!f.getPath().startsWith(d.getCanonicalPath() + "/") || !f.isFile()) throw new FileNotFoundException();
            return f;
        } catch (IOException e) { throw new FileNotFoundException(); }
    }

    /** 不往外分享的：本应用的令牌与厂商密钥配置（审查 10-29 第六份 低7），Claude 登录凭据、SSH/GPG 目录、私钥与证书库（v0.5.7 独立审查 L7）。
     *  名称与路径统一转小写后匹配：/sdcard（FUSE）大小写不敏感，.SSH/ID_RSA 等大小写变体同样拦截。 */
    static boolean secret(File f) {
        String nm = f.getName().toLowerCase(Locale.ROOT), p = f.getPath().replace('\\', '/').toLowerCase(Locale.ROOT);
        return nm.equals(".gateway-token") || nm.matches("\\.?ccapp-(providers|config|seed|peer-bridge|peer-sessions).*\\.json.*") || nm.equals("ccapp-key") || nm.equals("llama-api-key")
            || nm.equals(".credentials.json") || nm.matches("id_(rsa|dsa|ecdsa|ed25519)(_sk)?") || nm.matches(".*\\.(pem|key|p12|pfx|jks|keystore)")
            || nm.equals(".netrc") || nm.equals(".git-credentials")
            // Claude 的登录与设置（.claude.json 里有 OAuth 刷新令牌，settings.json 常放 ANTHROPIC_AUTH_TOKEN）、npm / pip 的令牌（审查 v0513b 低-19）
            || nm.equals(".claude.json") || nm.matches("\\.claude\\.json\\.backup.*") || p.matches(".*/\\.claude/settings(\\.local)?\\.json")
            || nm.equals(".npmrc") || nm.equals(".pypirc") || nm.equals("hosts.yml") && p.contains("/gh/")
            // 其他常见的包管理 / 数据库 / 云凭据（10-31 复核）
            || nm.equals(".yarnrc.yml") || nm.equals("pip.conf") || nm.equals(".pgpass") || nm.equals(".my.cnf") || nm.equals(".s3cfg") || nm.equals(".boto")
            || nm.equals(".terraformrc") || nm.equals("credentials.tfrc.json") || p.matches(".*/\\.m2/settings(-security)?\\.xml") || p.matches(".*/\\.gradle/gradle\\.properties")
            || p.matches(".*/\\.cargo/credentials(\\.toml)?")
            // Antigravity / HachiNeo / Codex 登录凭据与配置（C-07 + P2-08 + Wave 4 C5-09）
            || nm.equals("hachineo-auth.json") || p.matches(".*/\\.gemini/settings(\\.local)?\\.json") || p.matches(".*/\\.gemini/antigravity-cli/settings(\\.local)?\\.json")
            || p.contains("/.gemini/antigravity-cli/accounts/")
            || ShareCodexHelper.isCodexSecret(nm, p)
            || ((p.contains("/.gemini/antigravity-cli/") || p.contains("/.config/antigravity/") || p.contains("/.antigravity/"))
                && nm.matches(".*(oauth|token|cred|auth|session|profile|google_accounts|plugin-secrets).*"))
            || p.matches(".*/\\.(ssh|gnupg|aws|docker|kube|azure)/.*") || p.matches(".*/\\.config/gcloud/.*");
    }

    /** 路径是否在 root 目录内：同时比规范路径前缀与 (st_dev, st_ino) 目录身份，识别 /data/data/<pkg> ↔ /data/user/0/<pkg> 绑定挂载别名 */
    static boolean underDir(File cf, File root) {
        if (root == null) return false;
        try {
            String p = cf.getPath(), rp = root.getCanonicalPath();
            if (p.equals(rp) || p.startsWith(rp + "/")) return true;
        } catch (IOException ignored) {}
        try {
            android.system.StructStat rst = android.system.Os.stat(root.getPath());
            for (File cur = cf; cur != null; cur = cur.getParentFile()) {
                try {
                    android.system.StructStat cst = android.system.Os.stat(cur.getPath());
                    if (cst.st_dev == rst.st_dev && cst.st_ino == rst.st_ino) return true;
                } catch (android.system.ErrnoException ignored) {}
            }
        } catch (android.system.ErrnoException ignored) {}
        return false;
    }

    private static boolean sameInode(File a, File b) {
        try {
            android.system.StructStat sa = android.system.Os.stat(a.getPath());
            android.system.StructStat sb = android.system.Os.stat(b.getPath());
            return sa.st_dev == sb.st_dev && sa.st_ino == sb.st_ino;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 是否为 Antigravity 产物目录（~/.gemini/antigravity-cli/brain/<conv-id>/...）内的普通非内部产物（对齐 gateway/gw/pathguard.mjs）。
     *  仅用于分享白名单，绝不放行 APK 安装、写入、删除、隐藏段或 .system_generated。 */
    static boolean isBrainArtifact(File home, File f) {
        if (home == null || f == null) return false;
        File gemini = new File(home, ".gemini");
        File agy = new File(gemini, "antigravity-cli");
        File brainDir = new File(agy, "brain");
        for (File d : new File[]{gemini, agy, brainDir}) {
            if (!java.nio.file.Files.isDirectory(d.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
        }
        File cf;
        File brainReal;
        try {
            cf = f.getCanonicalFile();
            brainReal = brainDir.getCanonicalFile();
        } catch (IOException e) {
            return false;
        }
        if (!java.nio.file.Files.isRegularFile(cf.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
        String brainPath = brainReal.getPath();
        java.util.ArrayList<String> segs = new java.util.ArrayList<>();
        boolean matched = false;
        File cur = cf;
        while (cur != null) {
            File parent = cur.getParentFile();
            if (parent == null || parent.equals(cur)) break;
            segs.add(cur.getName());
            cur = parent;
            if (cur.getPath().equals(brainPath) || sameInode(cur, brainReal)) {
                matched = true;
                break;
            }
        }
        if (!matched || segs.size() < 2) return false;
        java.util.Collections.reverse(segs);
        for (String seg : segs) {
            if (seg == null || seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
        }
        if (segs.get(0).startsWith(".")) return false;
        for (int i = 1; i < segs.size(); i++) {
            String seg = segs.get(i);
            if (seg.startsWith(".") && !(".user_uploaded".equals(seg) && i < segs.size() - 1)) return false;
        }
        File step = brainReal;
        for (String seg : segs) {
            step = new File(step, seg);
            if (java.nio.file.Files.isSymbolicLink(step.toPath())) return false;
        }
        return true;
    }

    /** 能不能交出本应用（分享、「保存到」）：凭据按真实路径拦（软链指过去的也算）；
     *  私有目录里只交工作区和导出目录的，别的（配置、登录态、日志、会话记录）和网关 /api/file 一样不往外给（审查 v0513b 低-19）。
     *  「私有目录」是整个应用数据目录（shared_prefs、databases、files 下 home 以外的都算，含 /data/data/<pkg> 别名），不只 home（审查 v0.5.20 09-015）；
     *  诊断包和拍照那两个分享根照常能交；allowBrain 仅由 shareable 开启以放行 brain/ 普通产物 */
    static void guard(Context c, File f) throws IOException { guard(c, f, false); }

    static void guard(Context c, File f, boolean allowBrain) throws IOException {
        File cf = f.getCanonicalFile();
        if (secret(cf)) throw new IOException(Tr.t("这是凭据或私钥文件，不分享"));
        String p = cf.getPath();
        String pkg = c.getPackageName();
        boolean priv = p.equals("/data/data/" + pkg) || p.startsWith("/data/data/" + pkg + "/");
        if (!priv) {
            for (File d : new File[]{c.getDataDir(), c.createDeviceProtectedStorageContext().getDataDir()})
                if (underDir(cf, d)) { priv = true; break; }
        }
        if (priv) {
            Env env = new Env(c);
            boolean ok = false;
            for (File d : new File[]{new File(env.home, "workspace"), new File(env.home, "exports"), root(c, "logs"), Camera.dir(c)})
                if (underDir(cf, d)) { ok = true; break; }
            if (!ok && allowBrain && isBrainArtifact(env.home, cf)) ok = true;
            if (!ok) throw new IOException(Tr.t("应用私有目录里的这个文件不分享"));
            // 硬链接不改真实路径：工作区里一个硬链接就能指到凭据文件上（10-31 复核）。私有目录里正常的文件只有一个名字
            try { if (android.system.Os.stat(cf.getPath()).st_nlink > 1) throw new IOException(Tr.t("这个文件有多个硬链接，不分享")); }
            catch (android.system.ErrnoException ignored) {}
        }
    }

    /** 保留中文与常规标点的安全分享文件名：剔除路径分隔符、控制字符与前导点，并按 UTF-8 字节预算截断。 */
    static String sanitizeShareName(String rawName) {
        String s = rawName == null ? "" : rawName.trim();
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0) s = s.substring(slash + 1);
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            sb.append((ch < 0x20 || ch == 0x7f || ch == '/' || ch == '\\' || ch == '\0') ? '_' : ch);
        }
        s = sb.toString().trim();
        while (s.startsWith(".")) s = s.substring(1).trim();
        if (s.isEmpty() || ".".equals(s) || "..".equals(s)) return "file";
        if (s.getBytes(StandardCharsets.UTF_8).length <= 200) return s;
        int dot = s.lastIndexOf('.');
        String ext = (dot > 0 && s.length() - dot <= 16 && s.substring(dot).getBytes(StandardCharsets.UTF_8).length <= 64) ? s.substring(dot) : "";
        String stem = ext.isEmpty() ? s : s.substring(0, dot);
        int maxStem = Math.max(1, 200 - ext.getBytes(StandardCharsets.UTF_8).length), used = 0, i = 0;
        while (i < stem.length()) {
            int cp = stem.codePointAt(i), b = cp <= 0x7F ? 1 : (cp <= 0x7FF ? 2 : (cp <= 0xFFFF ? 3 : 4));
            if (used + b > maxStem) break;
            used += b;
            i += Character.charCount(cp);
        }
        return (i > 0 ? stem.substring(0, i) : "file") + ext;
    }

    /** 不在允许目录里的文件（工作区、/sdcard、brain 产物）：拷一份到 exports/shared 再分享，别的应用拿到的是这一份的只读授权 */
    static File shareable(Context c, File f) throws Exception {
        if (!f.isFile()) throw new FileNotFoundException(Tr.t("文件不存在：") + f);
        guard(c, f, true);
        if (uriFor(c, f) != null) return f;
        if (f.length() > 512L << 20) throw new IOException(Tr.t("文件超过 512 MB，不分享"));
        java.nio.file.Path dir = ShareCleanupHelper.ensureRealSubdir(new Env(c).home, "exports", "shared");
        // 拷出来的副本放一天就清（严格 NOFOLLOW_LINKS，绝不跟随目录软链清理外部文件，R2-M07）
        ShareCleanupHelper.pruneExpiredChildrenNoFollow(dir, System.currentTimeMillis() - 24L * 3600 * 1000);
        // 每次分享一个新的子目录：同名的两次分享以前共用一个副本，后一次会把前一次接收方还没读的内容换掉（审查 v0.5.20 09-004）
        java.nio.file.Path sub = ShareCleanupHelper.createUniqueSubdir(dir);
        java.nio.file.Path dst = sub.resolve(sanitizeShareName(f.getName()));
        try {
            java.nio.file.Files.copy(f.toPath(), dst);
            return dst.toFile();
        } catch (Exception e) {
            ShareCleanupHelper.deleteNoFollow(sub, 1);
            throw e;
        }
    }

    /** 按扩展名猜类型；猜不出就当二进制 */
    static String mimeOf(File f) { return mimeOfName(f.getName()); }
    /** 只看最后一个点后面的后缀。以前先 Uri.encode 再交给 getFileExtensionFromUrl：后者整名只认 [a-zA-Z_0-9.\-()%]，
     *  O'Reilly.pdf、report~draft.pdf、photo!.jpg 这种普通名字就取不到后缀，一律报成二进制（#147-2） */
    static String mimeOfName(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        if (ext.isEmpty() || !ext.matches("[a-z0-9]{1,16}")) return "application/octet-stream";
        String m = null;
        try {
            android.webkit.MimeTypeMap map = android.webkit.MimeTypeMap.getSingleton();
            if (map != null) m = map.getMimeTypeFromExtension(ext);
        } catch (Throwable ignored) {}
        if (m != null && !m.isEmpty()) return m;
        return switch (ext) {
            case "md", "markdown", "mdx", "txt", "log", "yaml", "yml", "toml", "ini", "cfg", "conf",
                 "sh", "bash", "zsh", "py", "js", "mjs", "cjs", "ts", "tsx", "jsx", "java", "kt", "kts",
                 "c", "h", "cc", "cpp", "hpp", "go", "rs", "rb", "php", "sql", "css", "scss", "less",
                 "xml", "gradle", "properties" -> "text/plain";
            case "html", "htm" -> "text/html";
            case "csv" -> "text/csv";
            case "json" -> "application/json";
            case "pdf" -> "application/pdf";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "doc" -> "application/msword";
            case "xls" -> "application/vnd.ms-excel";
            case "ppt" -> "application/vnd.ms-powerpoint";
            case "zip" -> "application/zip";
            case "apk" -> "application/vnd.android.package-archive";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            case "avif" -> "image/avif";
            case "heic" -> "image/heic";
            case "heif" -> "image/heif";
            case "svg" -> "image/svg+xml";
            case "mp3" -> "audio/mpeg";
            case "wav" -> "audio/wav";
            case "ogg", "opus" -> "audio/ogg";
            case "m4a", "aac" -> "audio/mp4";
            case "mp4" -> "video/mp4";
            case "webm" -> "video/webm";
            case "mkv" -> "video/x-matroska";
            default -> "application/octet-stream";
        };
    }

    /** 分享面板按类型筛目标应用：text/markdown、text/x-python 这类冷门文本类型，有的应用（实测 QQ 的「发送给好友」）不接，
     *  只剩收藏 / 发到电脑。文本统一按 text/plain 报（html、csv 各家都认，保留）；接收方按文件名认格式，内容不变 */
    static String sendMime(String mime) {
        if (mime == null || mime.isEmpty()) return "application/octet-stream";
        String base = mime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (base.isEmpty() || "*/*".equals(base)) return "application/octet-stream";
        return base.startsWith("text/") && !base.equals("text/html") && !base.equals("text/csv") ? "text/plain" : base;
    }

    /** 弹系统分享面板（补齐 ClipData、EXTRA_SUBJECT 与 chooser 读权限，兼容 QQ 等接收方） */
    static JSONObject send(Context c, File f, String mime) throws Exception {
        Uri u = uriFor(c, f);
        if (u == null || !f.isFile()) return new JSONObject().put("ok", false).put("message", Tr.t("这个文件不能分享：") + f);
        String resolved = (mime == null || mime.isEmpty()) ? mimeOf(f) : mime;
        Intent send = new Intent(Intent.ACTION_SEND).setType(sendMime(resolved))
            .putExtra(Intent.EXTRA_STREAM, u).putExtra(Intent.EXTRA_SUBJECT, f.getName())
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(android.content.ClipData.newRawUri(f.getName(), u));
        Intent chooser = Intent.createChooser(send, f.getName()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (!(c instanceof android.app.Activity)) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(chooser);
        return new JSONObject().put("ok", true).put("file", f.getPath());
    }

    // ── 日志包 ──────────────────────────────────────────────────────────
    // 密钥、令牌、邮箱抹掉再打包。JSON 里键名像密钥的（apiKey、"token": …）整对抹掉，带数字、短值也算（审查 10-29 L17、v0.5.3 L23）。提问开头那几十个字网关日志里有，界面上发之前会提醒
    private static final Pattern SECRET = Pattern.compile(
        "(sk-[A-Za-z0-9_\\-]{4,}|sk-ant-[A-Za-z0-9_\\-]+|gh[pousr]_[A-Za-z0-9]{8,}|\\b(?:hnp_|hpt_)[A-Za-z0-9_\\-]{12,}|\\b(?:AIza[0-9A-Za-z_\\-]{20,}|hf_[0-9A-Za-z]{20,}|xai-[0-9A-Za-z_\\-]{20,}|tp-[0-9A-Za-z_\\-]{20,}|glpat-[0-9A-Za-z_\\-]{16,})|Bearer\\s+[A-Za-z0-9._\\-]{8,}|\"[A-Za-z0-9_\\-]*(?i:key|token|secret|passw(?:or)?d|pin|auth(?:orization)?)[A-Za-z0-9_\\-]*\"\\s*:\\s*\"[^\"]+\"|cc_t_\\d+=[^;\\s]+|(?i:X-CC-(?:Token|Peer-(?:Token|Sig|Ticket|Resp-Sig|Body))):?\\s*\\S+)");
    // 网址里带的口令参数（预览凭证 ?t=、外壳口令 ?k=、OAuth 回调 code= 之类）：日志里常有完整网址（审查 #49 待确认-7）
    private static final Pattern QSECRET = Pattern.compile("(?i)([?&#;](?:t|k|token|key|api_?key|code|state|access_token|refresh_token|id_token|auth|sig|signature|secret|password|pass|pwd)=)[^&#\\s'\"<>]+");
    // 网址里的账号口令：http://user:pass@host（自定义接口地址可能这么写）
    private static final Pattern USERINFO = Pattern.compile("(?i)(\\b[a-z][a-z0-9+.\\-]*://)[^/\\s@'\"<>]+@");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");
    // 网关日志里记着每条提问 / 插话的开头几十个字：那是用户的对话内容，诊断用不着，抹掉
    private static final Pattern ASK = Pattern.compile("(▶ (?:提问|命令) ).*?(  \\((?:续 [0-9a-f]{8}|新会话)\\))", Pattern.DOTALL);
    private static final Pattern INJ = Pattern.compile("(↪ 插话 ).*");
    // 本地命令的参数、工具确认带的命令 / 路径 / 网址：新版网关不再记，旧日志里还有（审查 v0.5.20 08-001）
    private static final Pattern LOCAL_CMD = Pattern.compile("(⌘ 本地命令 /[A-Za-z]+)[^\\n]*");
    private static final Pattern TOOL_ARG = Pattern.compile("((?:✗ 无人值守，自动拒绝|✓ 全部放行，自动允许|⏸ 等确认|✓ 敏感操作本轮已允许过，放行) [^\\s（]+(?:（子代理）)?)[^\\n]*");
    // 私钥块、.env 式的「名字里带 KEY/TOKEN/SECRET/PASSWORD 的变量=值」（审查 10-30 第九份 安卓低11）
    private static final Pattern PEM = Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?(-----END [A-Z0-9 ]*PRIVATE KEY-----|\\z)", Pattern.DOTALL);
    private static final Pattern ENVKV = Pattern.compile("(?m)\\b([A-Z0-9_]*(?:KEY|TOKEN|SECRET|PASSWORD|PASSWD|PWD|CREDENTIALS?)[A-Z0-9_]*\\s*[=:]\\s*)[\"']?[^\\s\"']{4,}[\"']?");
    static String scrub(String s) {
        s = PEM.matcher(s).replaceAll("«私钥已抹去»");
        s = ENVKV.matcher(s).replaceAll("$1«已抹去»");
        s = INJ.matcher(ASK.matcher(s).replaceAll("$1«内容已抹去»$2")).replaceAll("$1«内容已抹去»");
        s = TOOL_ARG.matcher(LOCAL_CMD.matcher(s).replaceAll("$1")).replaceAll("$1");
        s = QSECRET.matcher(s).replaceAll("$1«已抹去»");
        s = ShareCodexHelper.scrubExtra(s);
        s = USERINFO.matcher(s).replaceAll("$1«已抹去»@");
        return EMAIL.matcher(SECRET.matcher(s).replaceAll("«已抹去»")).replaceAll("«邮箱»");
    }

    /** 包里有什么、去掉了什么 —— 「我卡住了」打包前给用户看的就是这份（README.txt 也放一份进包里） */
    static String contents() { return
        Tr.t("包含：\n") +
        Tr.t("· 版本与机型、工具包与自检状态\n") +
        Tr.t("· 近期脱敏日志、修复账本、网络连通结果\n") +
        Tr.t("\n不含：\n") +
        Tr.t("· 密钥、令牌、凭据、邮箱\n") +
        Tr.t("· 消息正文与会话记录\n"); }

    static final class WebViewInfo {
        final String pkg;
        final String versionName;
        final long versionCode;
        final String error;
        WebViewInfo(String pkg, String versionName, long versionCode, String error) {
            this.pkg = pkg; this.versionName = versionName; this.versionCode = versionCode; this.error = error;
        }
    }

    /** 读当前系统 WebView 提供方包名与版本（API 26+ 标准接口，不初始化 Chromium，后台线程安全） */
    static WebViewInfo webViewInfo() {
        try {
            android.content.pm.PackageInfo pi = android.webkit.WebView.getCurrentWebViewPackage();
            if (pi == null) return new WebViewInfo(null, null, -1L, null);
            long vc = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            return new WebViewInfo(pi.packageName, pi.versionName, vc, null);
        } catch (Throwable t) {
            String msg = t.getMessage();
            return new WebViewInfo(null, null, -1L, msg != null && !msg.isEmpty() ? msg : t.getClass().getSimpleName());
        }
    }

    /** 纯逻辑格式化（供 diagnostics.txt 与无安卓运行时单测共用） */
    static String formatWebViewLine(String pkg, String versionName, long versionCode, String error) {
        String p = pkg == null ? "" : pkg.trim();
        if (!p.isEmpty()) {
            StringBuilder sb = new StringBuilder("WebView ").append(p);
            String vn = versionName == null ? "" : versionName.trim();
            if (!vn.isEmpty()) sb.append(' ').append(vn);
            if (versionCode >= 0) sb.append(" (").append(versionCode).append(')');
            return sb.toString();
        }
        String err = error == null ? "" : error.trim();
        if (!err.isEmpty()) return "WebView （获取失败：" + err + "）";
        return "WebView （未知）";
    }

    /** 打包：诊断信息 + WebView 版本 + 本应用 logcat + 网关/Codex 日志尾部 + 修复账本 → files/cache/share/<slug>-logs-*.zip */
    static File bundleLogs(Context c) throws Exception {
        Env env = new Env(c);
        boolean isCodex = EngineMeta.currentIsCodex();
        long cutoff = System.currentTimeMillis() - 10 * 60_000L;
        File dir = ShareCleanupHelper.ensureRealLogShareDir(env.files, cutoff, name -> ShareCodexHelper.isOldLogZipName(name));
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date());
        File out = new File(dir, ShareCodexHelper.logZipPrefix() + stamp + ".zip");
        WebViewInfo wv = webViewInfo();
        JSONObject parts = new JSONObject();
        try (ZipOutputStream z = new ZipOutputStream(java.nio.file.Files.newOutputStream(
                out.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE))) {
            parts.put("README.txt", put(z, "README.txt", ShareCodexHelper.readmeHeader(EngineMeta.currentAppLabel()) + contents()));
            parts.put("diagnostics.txt", put(z, "diagnostics.txt", diagnostics(c, env, wv)));
            parts.put("logcat.txt", put(z, "logcat.txt", scrub(logcat())));
            if (env.log.isFile()) parts.put("gateway.log", put(z, "gateway.log", scrub(tail(env.log, 1024 * 1024))));
            File gout = new File(env.home, "gateway.out");
            if (gout.isFile()) parts.put("gateway.out", put(z, "gateway.out", scrub(tail(gout, 512 * 1024))));
            if (isCodex) ShareCodexHelper.collectCodexLogs(env.home, z, parts);
            File led = Ledger.file(env);
            if (led.isFile()) parts.put("ledger.jsonl", put(z, "ledger.jsonl", scrub(tail(led, 512 * 1024))));
        }
        Ledger.add(env, "logs", true, Tr.f("打包日志用于分享（压缩后 {0} KB）", out.length() / 1024), parts);
        return out;
    }

    /** @return 写进去的字节数（账本里记一笔，方便核对包里到底有什么） */
    static int put(ZipOutputStream z, String name, String text) throws IOException {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        z.putNextEntry(new ZipEntry(name));
        z.write(b);
        z.closeEntry();
        return b.length;
    }

    private static String diagnostics(Context c, Env env, WebViewInfo wv) {
        StringBuilder sb = new StringBuilder();
        try {
            boolean isCodex = EngineMeta.currentIsCodex();
            sb.append(EngineMeta.currentAppLabel()).append(' ').append(c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName).append('\n');
            sb.append("Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")  ")
              .append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append("  ").append(Build.SUPPORTED_ABIS[0]).append('\n');
            sb.append(formatWebViewLine(wv.pkg, wv.versionName, wv.versionCode, wv.error)).append('\n');
            sb.append("user=").append(android.os.Process.myUid() / 100000).append("  files=").append(c.getFilesDir().getAbsolutePath())
              .append(MainActivity.secondaryUser(c) ? "  （非主空间）" : "").append('\n');
            sb.append("SoC ").append(Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : "?").append("  内核 ").append(System.getProperty("os.version")).append('\n');
            StatFs st = new StatFs(env.files.getPath());
            sb.append("私有目录剩余 ").append(st.getAvailableBytes() >> 20).append(" MB\n");
            sb.append(ShareCodexHelper.readyStatusLine(env.devkitReady(), isCodex, env.codexReady(), env.claudeReady(),
                isCodex ? CodexFirstRunHelper.installedCodexVersion(env.home) : ""));
            File ok = new File(env.usr, ".devkit-ok");
            if (ok.isFile()) sb.append(".devkit-ok ").append(new String(java.nio.file.Files.readAllBytes(ok.toPath()), StandardCharsets.UTF_8).trim()).append('\n');
            sb.append("安全模式 ").append(new File(env.home, ".ccapp-safe-mode").exists()).append('\n');
            sb.append("\n更新状态\n").append(Updater.get(c).status().toString(1)).append('\n');
        } catch (Exception e) { sb.append("（诊断信息不全：").append(e).append("）\n"); }
        envFails(env, sb);
        netProbe(c, env, sb);
        return scrub(sb.toString());
    }

    /** 本机自检没过的项（网关跑完写在 ~/.cccodroid-env.json；以前诊断包只看得到「失败 10 项」） */
    private static void envFails(Env env, StringBuilder sb) {
        File f = new File(env.home, ".cccodroid-env.json");
        if (!f.isFile()) return;
        try {
            JSONObject j = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            org.json.JSONArray fail = j.optJSONArray("fail");
            sb.append("\n本机自检：通过 ").append(j.optInt("pass")).append(" 项，失败 ").append(fail == null ? 0 : fail.length()).append(" 项\n");
            for (int i = 0; fail != null && i < Math.min(fail.length(), 40); i++) sb.append("  ✗ ").append(fail.optString(i)).append('\n');
        } catch (Exception e) { sb.append("（读不了自检结果：").append(e.getMessage()).append("）\n"); }
    }

    /** 网络：系统看到的网络状态 + Java 解析 + 应用自己的 curl 连一下（并行，总共最多十来秒）。 */
    private static void netProbe(Context c, Env env, StringBuilder sb) {
        sb.append("\n网络\n");
        try {
            android.net.ConnectivityManager cm = c.getSystemService(android.net.ConnectivityManager.class);
            android.net.Network n = cm.getActiveNetwork();
            android.net.NetworkCapabilities nc = n == null ? null : cm.getNetworkCapabilities(n);
            String kind = nc == null ? "无" : nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ? "WLAN"
                : nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ? "移动数据" : "其他";
            sb.append("当前网络 ").append(kind)
              .append("  VPN ").append(nc != null && nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN))
              .append("  系统已验证可上网 ").append(nc != null && nc.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED))
              .append("  后台数据限制 ").append(cm.getRestrictBackgroundStatus()).append("（1=未限制 2=白名单 3=受限）\n");
        } catch (Exception e) { sb.append("（读不了网络状态：").append(e.getMessage()).append("）\n"); }
        File curl = new File(env.usr, "bin/curl");
        String[] hosts = ShareCodexHelper.probeHosts(EngineMeta.currentIsCodex());
        final String[] res = new String[hosts.length];
        Thread[] ts = new Thread[hosts.length];
        for (int i = 0; i < hosts.length; i++) {
            final int k = i;
            ts[i] = new Thread(() -> res[k] = probeHost(env, curl, hosts[k]), "probe");
            ts[i].start();
        }
        long end = System.nanoTime() + 15_000_000_000L;
        for (int i = 0; i < ts.length; i++) {
            try { ts[i].join(Math.max(1, (end - System.nanoTime()) / 1_000_000L)); } catch (InterruptedException ignored) {}
            sb.append("  ").append(hosts[i]).append("  ").append(res[i] != null ? res[i] : "（没来得及测完）").append('\n');
        }
    }

    private static String probeHost(Env env, File curl, String host) {
        StringBuilder r = new StringBuilder();
        long t0 = System.currentTimeMillis();
        try {
            // getAllByName 没有超时：DNS 黑洞时会一直卡，单独放个线程只等 4 秒
            java.util.concurrent.FutureTask<java.net.InetAddress[]> dns = new java.util.concurrent.FutureTask<>(() -> java.net.InetAddress.getAllByName(host));
            Thread dt = new Thread(dns, "probe-dns"); dt.setDaemon(true); dt.start();
            java.net.InetAddress[] a = dns.get(4, java.util.concurrent.TimeUnit.SECONDS);
            r.append("Java 解析 ").append(a.length > 0 ? a[0].getHostAddress() : "空").append(" ").append(System.currentTimeMillis() - t0).append("ms");
        } catch (java.util.concurrent.TimeoutException e) { r.append("Java 解析超时（4 秒）");
        } catch (java.util.concurrent.ExecutionException e) { r.append("Java 解析失败 ").append(e.getCause() == null ? "?" : e.getCause().getClass().getSimpleName());
        } catch (Exception e) { r.append("Java 解析失败 ").append(e.getClass().getSimpleName()); }
        if (!curl.isFile()) return r.append("  （没有 curl）").toString();
        Process p = null;
        try {
            ProcessBuilder pb = env.proc(curl.getPath(), "-sS", "-o", "/dev/null", "-w", "HTTP %{http_code} %{remote_ip} %{time_total}s",
                "--connect-timeout", "5", "--max-time", "10", "https://" + host + "/");
            pb.environment().remove("CCAPP_TOKEN_FILE");
            pb.directory(env.home);
            pb.redirectErrorStream(true);
            p = pb.start();
            final Process fp = p;
            final String[] outBuf = { "" };
            Thread rd = new Thread(() -> {
                try (InputStream in = fp.getInputStream()) { outBuf[0] = readAll(in).trim().replace('\n', ' '); }
                catch (Exception ignored) {}
            }, "probe-read");
            rd.setDaemon(true);
            rd.start();
            if (!p.waitFor(12, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                try { p.getInputStream().close(); } catch (IOException ignored) {}
                p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
                rd.join(500);
                return r.append("  curl 卡住").toString();
            }
            rd.join(1000);
            String out = outBuf[0];
            r.append("  curl rc=").append(p.exitValue()).append(' ').append(out.length() > 200 ? out.substring(0, 200) : out);
        } catch (Exception e) {
            r.append("  curl 起不来：").append(e.getMessage());
            if (p != null) { p.destroyForcibly(); try { p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {} }
        }
        return r.toString();
    }

    /** 本进程能读到的只有自己的日志（安卓 4.1 起），正好 */
    private static String logcat() {
        Process p = null;
        try {
            p = new ProcessBuilder("logcat", "-d", "-v", "time", "-t", "8000").redirectErrorStream(true).start();
            final Process fp = p;
            final String[] out = { "" };
            Thread rd = new Thread(() -> {
                try (InputStream in = fp.getInputStream()) { out[0] = readAll(in); }
                catch (Exception ignored) {}
            }, "logcat-read");
            rd.setDaemon(true);
            rd.start();
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                try { p.getInputStream().close(); } catch (IOException ignored) {}
                rd.join(500);
                return out[0].isEmpty() ? "（读 logcat 超时）" : out[0];
            }
            rd.join(1000);
            return out[0];
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return "（读不到 logcat：" + e + "）";
        }
    }

    static String tail(File f, int max) throws IOException {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long n = r.length(), from = Math.max(0, n - max);
            byte[] b = new byte[(int) (n - from)];
            r.seek(from); r.readFully(b);
            return (from > 0 ? "…（前面省略 " + from / 1024 + " KB）\n" : "") + new String(b, StandardCharsets.UTF_8);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[65536];
        for (int k; (k = in.read(b)) > 0; ) o.write(b, 0, k);
        return o.toString("UTF-8");
    }

    // ── ContentProvider ────────────────────────────────────────────────
    @Override public boolean onCreate() { return true; }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if ("r".equals(mode)) {
            // 交出去之前照「分享」的规矩再查一遍（凭据、私有目录、硬链接），不只看在不在分享根下面（11-03 审查 L-12）
            File f = fileFor(uri);
            try { guard(getContext(), f); } catch (IOException e) { throw new FileNotFoundException(e.getMessage()); }
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        // 只有拍照目录可写：相机按 EXTRA_OUTPUT 写进我们事先建好的空文件
        if (uri.getPathSegments().size() == 2 && "camera".equals(uri.getPathSegments().get(0)))
            return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.parseMode(mode));
        throw new FileNotFoundException("只读");
    }
    @Override public Cursor query(Uri uri, String[] proj, String sel, String[] args, String sort) {
        File f;
        try { f = fileFor(uri); } catch (FileNotFoundException e) { return null; }
        String[] cols = proj != null ? proj : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
        }
        c.addRow(row);
        return c;
    }
    @Override public String getType(Uri uri) {
        // 和发出去时 Intent 里写的类型同一套（月报 PNG、PDF 以前在这里都报成二进制，按类型打开的接收方会被系统拒掉，#147-3）
        return mimeOfName(uri.getLastPathSegment());
    }
    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
