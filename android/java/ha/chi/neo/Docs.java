package ha.chi.neo;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 把应用私有目录借给别的文件管理器：MT 管理器、系统「文件」这些应用经系统文件访问框架
 * （SAF）主动选一次「HachiNeo」，就能浏览、复制、改名、删除 workspace/ 里的东西。
 *
 * 为什么不直接 chmod：安卓上应用私有目录是 0700 加上 SELinux 的 untrusted_app 上下文，
 * 别的应用就算拿到路径也读不了，改权限没用。非 root 的唯一正路就是 DocumentsProvider。
 *
 * 作用域只有 home/workspace（用户的项目和产出）：home/ 底下还有网关令牌、厂密钥、
 * Claude 凭据和 .ssh，授权一次目录就等于把这些交给那个文件管理器，不能整体开放。
 * 也别给这个 provider 加导出之外的口子 —— 授权只经系统选择器一次性给出。
 */
public final class Docs extends DocumentsProvider {
    static final String AUTH = AppConfig.APP_PKG + ".docs";
    private static final String ROOT_ID = "workspace";

    private File home;

    @Override
    public boolean onCreate() {
        Tr.init(getContext());
        home = new File(new File(getContext().getFilesDir(), "home"), "workspace");   // 和 Env.home 同一处：files/home/workspace
        return home.isDirectory();
    }

    // ── 文档 ID 就是相对 workspace/ 的路径；空串是根 ──

    private File fileOf(String docId) throws FileNotFoundException {
        if (docId == null || docId.isEmpty() || ROOT_ID.equals(docId)) return home;
        String rel = docId.startsWith(ROOT_ID + "/") ? docId.substring(ROOT_ID.length() + 1) : docId;
        return checked(new File(home, rel));
    }

    /** 拼出来的路径一律过一遍 canonical 检查：父目录可能是软链接，指到作用域外就不认。 */
    private File checked(File f) throws FileNotFoundException {
        try {
            String base = home.getCanonicalPath();
            String path = f.getCanonicalPath();
            if (!path.equals(base) && !path.startsWith(base + File.separator)) {
                throw new FileNotFoundException("越界：" + f.getName());
            }
            return f;
        } catch (java.io.IOException e) {
            throw new FileNotFoundException(f.getName());
        }
    }

    /** 名字是文件管理器直接给的：带 /、\0，或者等于 . / .. 的一律拒绝，
     *  否则 ../ 能写到作用域外面去（改网关代码、覆盖令牌）。 */
    private static String safeName(String displayName) throws FileNotFoundException {
        if (displayName == null || displayName.isEmpty()
            || displayName.equals(".") || displayName.equals("..")
            || displayName.indexOf('/') >= 0 || displayName.indexOf('\0') >= 0
            || displayName.indexOf(File.separatorChar) >= 0) {
            throw new FileNotFoundException("文件名不合法");
        }
        return displayName;
    }

    /** 软链接不跟进去：workspace 里自己建的链接可能指到作用域外，删除不能顺着删出去。 */
    private static boolean isSymlink(File f) {
        try { return java.nio.file.Files.isSymbolicLink(f.toPath()); }
        catch (Exception e) { return false; }
    }

    /** 不通过文件访问框架交出去的文件：workspace 下的 .claude/settings(.local).json 里常放 ANTHROPIC_AUTH_TOKEN，
     *  settings 还能挂 hooks —— 目录授权给文件管理器一次，就等于把令牌和「下次运行什么命令」一起交了出去。
     *  敏感目录本身（.claude/.gemini/.codex/.codnexture/.agents/.ssh/.gnupg/.ccapp-userconf/.local/share/hachineo/{agy,codex} 等）
     *  及凭据文件与包含敏感项的目录一并拦住（0.6.10 审计 199-1-01 + Wave 3 + Wave 4 C5-04/C4-P0-04）。 */
    static boolean sensitive(File f) {
        if (f == null) return false;
        String nm = f.getName().toLowerCase(java.util.Locale.ROOT);
        String p = f.getPath().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        File parent = f.getParentFile();
        String pn = parent != null ? parent.getName().toLowerCase(java.util.Locale.ROOT) : "";
        if (".claude".equals(nm) || ".gemini".equals(nm) || ".codex".equals(nm) || ".codnexture".equals(nm) || ".agents".equals(nm)
            || ".ssh".equals(nm) || ".gnupg".equals(nm) || ".ccapp-userconf".equals(nm)) return true;
        if ("antigravity-cli".equals(nm) && ".gemini".equals(pn)) return true;
        if (p.endsWith("/.gemini/antigravity-cli") || p.contains("/.gemini/antigravity-cli/")) return true;
        if (p.endsWith("/.local/share/hachineo/agy") || p.contains("/.local/share/hachineo/agy/")) return true;
        if (p.equals(".local/share/hachineo/codex") || p.startsWith(".local/share/hachineo/codex/")
            || p.endsWith("/.local/share/hachineo/codex") || p.contains("/.local/share/hachineo/codex/")) return true;
        if (p.endsWith("/.local/share/cccodroid/claude") || p.contains("/.local/share/cccodroid/claude/")) return true;
        if (p.contains("/.claude/") || p.startsWith(".claude/") || p.contains("/.gemini/") || p.startsWith(".gemini/")
            || p.contains("/.codex/") || p.startsWith(".codex/") || p.contains("/.codnexture/") || p.startsWith(".codnexture/")
            || p.contains("/.agents/") || p.startsWith(".agents/")) return true;
        if (p.contains("/.ssh/") || p.contains("/.gnupg/") || p.contains("/.ccapp-userconf/")) return true;
        if ("auth.json".equals(nm) || nm.startsWith("auth.json.") || "codex-install.json".equals(nm)
            || (nm.startsWith("api-providers") && nm.endsWith(".json"))) return true;
        if (".codex".equals(pn) && "config.toml".equals(nm)) return true;
        return (".claude".equals(pn) || ".gemini".equals(pn) || "antigravity-cli".equals(pn)) && nm.matches("settings(\\.local)?\\.json");
    }

    /** 软链接按真实路径再认一遍：工作区里自己建的别名可以指向 .claude/settings.json 或敏感目录，只看名字会漏。 */
    private static void denySensitive(File f) throws FileNotFoundException {
        if (sensitive(f)) throw new FileNotFoundException(Tr.t("这个文件不通过文件访问提供"));
        try {
            if (sensitive(f.getCanonicalFile())) throw new FileNotFoundException(Tr.t("这个文件不通过文件访问提供"));
        } catch (java.io.IOException ignored) { /* 悬空链接：交给后面存在性 / 越界检查 */ }
    }

    /** 目录树内是否包含敏感文件/目录（供删/改名拦截：改名父目录会把受保护文件带走并绕过路径名匹配）。 */
    static boolean containsSensitive(File f) {
        if (f == null) return false;
        if (sensitive(f)) return true;
        try { if (sensitive(f.getCanonicalFile())) return true; } catch (java.io.IOException ignored) {}
        if (isSymlink(f) || !f.isDirectory()) return false;
        File[] kids = f.listFiles();
        if (kids == null) return false;
        for (File k : kids) {
            if (containsSensitive(k)) return true;
        }
        return false;
    }

    static void denySensitiveTree(File f) throws FileNotFoundException {
        denySensitive(f);
        if (containsSensitive(f)) throw new FileNotFoundException(Tr.t("这个文件不通过文件访问提供"));
    }

    static boolean wantsTruncate(String mode) {
        return mode != null && mode.contains("w") && !mode.contains("a") && (mode.indexOf('r') < 0 || mode.indexOf('t') >= 0);
    }

    /** ID 用名字本身的路径（不解开软链接），越界检查照旧按真实路径（checked）。
     *  以前 ID 用真实路径：工作区里 alias.txt → target.txt，列出来名字是 alias.txt、ID 却是 target.txt，
     *  在文件管理器里删「别名」实际删掉了原文件（审查 v0.5.20 06-002） */
    private String idOf(File f) throws FileNotFoundException {
        // 指到作用域外的软链接：不给 ID（列目录时跳过这一条）
        checked(f);
        String base = home.getAbsoluteFile().toPath().normalize().toString();
        String path = f.getAbsoluteFile().toPath().normalize().toString();
        if (path.equals(base)) return ROOT_ID;
        if (!path.startsWith(base + File.separator)) throw new FileNotFoundException("越界：" + f.getName());
        return ROOT_ID + "/" + path.substring(base.length() + 1);
    }

    private static String mimeOf(File f) {
        if (f.isDirectory()) return Document.MIME_TYPE_DIR;
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (m != null && !m.isEmpty()) return m;
            switch (ext) {
                case "md": case "markdown": return "text/markdown";
                case "yml": case "yaml": return "text/yaml";
                case "toml": return "text/plain";
                case "mjs": return "text/javascript";
                case "jsonl": return "application/json";
                case "heic": return "image/heic";
                case "heif": return "image/heif";
                case "avif": return "image/avif";
                case "webp": return "image/webp";
                case "ico": return "image/x-icon";
                case "svg": return "image/svg+xml";
            }
        }
        return "application/octet-stream";
    }

    /** 先算 ID 再建行：ID 算不出来（越界的链接）就整条不加，不留空行 */
    private void row(MatrixCursor c, File f) throws FileNotFoundException {
        denySensitive(f);   // 敏感文件连列表和搜索里都不出现（0.6.10 审计 199-1-01）
        String id = idOf(f);
        MatrixCursor.RowBuilder r = c.newRow();
        r.add(Document.COLUMN_DOCUMENT_ID, id);
        r.add(Document.COLUMN_DISPLAY_NAME, f.getName().isEmpty() ? ROOT_ID : f.getName());
        r.add(Document.COLUMN_MIME_TYPE, mimeOf(f));
        r.add(Document.COLUMN_SIZE, f.isDirectory() ? 0 : f.length());
        r.add(Document.COLUMN_LAST_MODIFIED, f.lastModified());
        int flags = Document.FLAG_SUPPORTS_RENAME | Document.FLAG_SUPPORTS_DELETE;
        flags |= f.isDirectory() ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE;
        r.add(Document.COLUMN_FLAGS, flags);
    }

    @Override
    public Cursor queryRoots(String[] projection) throws FileNotFoundException {
        String[] cols = projection != null ? projection : new String[] {
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
            Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES };
        MatrixCursor c = new MatrixCursor(cols, 1);
        MatrixCursor.RowBuilder r = c.newRow();
        r.add(Root.COLUMN_ROOT_ID, ROOT_ID);
        r.add(Root.COLUMN_DOCUMENT_ID, ROOT_ID);
        r.add(Root.COLUMN_TITLE, Tr.f("内部文件"));
        r.add(Root.COLUMN_SUMMARY, "workspace/ · " + Tr.f("读写"));
        r.add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_CREATE
            | Root.FLAG_SUPPORTS_SEARCH | Root.FLAG_SUPPORTS_IS_CHILD);
        r.add(Root.COLUMN_ICON, getContext().getApplicationInfo().icon);
        r.add(Root.COLUMN_AVAILABLE_BYTES, home.getUsableSpace());
        return c;
    }

    @Override
    public Cursor queryDocument(String docId, String[] projection) throws FileNotFoundException {
        File f = fileOf(docId);
        if (!f.exists()) throw new FileNotFoundException(docId);
        String[] cols = projection != null ? projection : new String[] {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS };
        MatrixCursor c = new MatrixCursor(cols, 1);
        row(c, f);
        return c;
    }

    @Override
    public Cursor queryChildDocuments(String parentId, String[] projection, String sortOrder) throws FileNotFoundException {
        File dir = fileOf(parentId);
        denySensitive(dir);
        String[] cols = projection != null ? projection : new String[] {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS };
        MatrixCursor c = new MatrixCursor(cols, 64);
        // 登记这一层的通知地址：新建、改名、删除后 changed() 一喊，文件管理器自己刷新（不然新建完列表里看不到）
        c.setNotificationUri(getContext().getContentResolver(), DocumentsContract.buildChildDocumentsUri(AUTH, idOf(dir)));
        File[] list = dir.listFiles();
        if (list == null) return c;
        // 目录在前、同类按名字；文件管理器的排序还能再覆盖
        Arrays.sort(list, (a, b) -> a.isDirectory() != b.isDirectory()
            ? (a.isDirectory() ? -1 : 1)
            : a.getName().compareToIgnoreCase(b.getName()));
        for (File f : list) {
            try { row(c, f); } catch (FileNotFoundException ignored) {}
        }
        return c;
    }

    @Override
    public Cursor querySearchDocuments(String rootId, String query, String[] projection) throws FileNotFoundException {
        String[] cols = projection != null ? projection : new String[] {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS };
        MatrixCursor c = new MatrixCursor(cols, 16);
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT);
        List<File> queue = new ArrayList<>();
        queue.add(home);
        int found = 0, visited = 0;
        // 家目录里有 node_modules、工具包这类深树：只翻四层、最多两千个目录，够用也不至于卡死
        for (int i = 0; i < queue.size() && found < 100 && visited < 2000; i++) {
            File f = queue.get(i);
            File[] list = f.listFiles();
            if (list == null) continue;
            visited++;
            for (File k : list) {
                if (k.getName().startsWith(".git")) continue;
                if (sensitive(k)) continue;
                if (k.isDirectory() && !isSymlink(k)) { if (depthOf(k) < 4) queue.add(k); }   // 不顺着链接翻到作用域外
                if (k.getName().toLowerCase(Locale.ROOT).contains(q)) {
                    try { row(c, k); found++; } catch (FileNotFoundException ignored) {}
                    if (found >= 100) break;
                }
            }
        }
        return c;
    }

    private int depthOf(File f) {
        int n = 0;
        File p = f;
        while (p != null && !p.equals(home)) { p = p.getParentFile(); n++; }
        return n;
    }

    @Override
    public String getDocumentType(String docId) throws FileNotFoundException {
        File f = fileOf(docId);
        denySensitive(f);
        return mimeOf(f);
    }

    /** 供单测直接核验的打开策略模型：openDocument 永不带 O_CREAT 与 O_TRUNC，写模式强制 O_NOFOLLOW + O_NONBLOCK。 */
    record OpenPlan(boolean isWrite, boolean isReadWrite, boolean append, boolean trunc, boolean noFollow, boolean nonBlock) {}

    static OpenPlan planOpen(String mode, int pfdMode) {
        int rwMask = ParcelFileDescriptor.MODE_READ_ONLY | ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_READ_WRITE;
        int rw = pfdMode & rwMask;
        boolean isWrite = rw == ParcelFileDescriptor.MODE_WRITE_ONLY || rw == ParcelFileDescriptor.MODE_READ_WRITE;
        boolean isReadWrite = rw == ParcelFileDescriptor.MODE_READ_WRITE;
        boolean append = (pfdMode & ParcelFileDescriptor.MODE_APPEND) != 0;
        boolean trunc = wantsTruncate(mode) && (pfdMode & ParcelFileDescriptor.MODE_TRUNCATE) != 0;
        return new OpenPlan(isWrite, isReadWrite, append, trunc, isWrite, true);
    }

    @Override
    public ParcelFileDescriptor openDocument(String docId, String mode, CancellationSignal signal) throws FileNotFoundException {
        File target = fileOf(docId);
        denySensitive(target);   // 读和写都不给（0.6.10 审计 199-1-01）
        if (mode == null) throw new FileNotFoundException("invalid mode");
        OpenPlan plan = planOpen(mode, ParcelFileDescriptor.parseMode(mode));
        // SAF 新建统一经 createDocument，openDocument 永不传 O_CREAT 与 O_TRUNC：
        // 写模式带 O_NOFOLLOW + O_NONBLOCK，在 /proc/self/fd 真路径 + S_ISREG + st_nlink == 1 复核通过前零文件系统副作用，
        // 既消除父软链越界建文件 TOCTOU，又兼容工作区内合法软链子目录的读写一致
        int flags = android.system.OsConstants.O_CLOEXEC
            | (plan.nonBlock() ? android.system.OsConstants.O_NONBLOCK : 0)
            | (plan.noFollow() ? android.system.OsConstants.O_NOFOLLOW : 0);
        if (plan.isReadWrite()) flags |= android.system.OsConstants.O_RDWR;
        else if (plan.isWrite()) flags |= android.system.OsConstants.O_WRONLY;
        else flags |= android.system.OsConstants.O_RDONLY;
        if (plan.append()) flags |= android.system.OsConstants.O_APPEND;

        ParcelFileDescriptor pfd;
        try {
            java.io.FileDescriptor rawFd = android.system.Os.open(target.getPath(), flags, 0600);
            try {
                pfd = ParcelFileDescriptor.dup(rawFd);
            } finally {
                try { android.system.Os.close(rawFd); } catch (Exception ignored) { /* 关闭临时 rawFd */ }
            }
        } catch (Exception e) {
            throw new FileNotFoundException(target.getName());
        }

        // fileOf 查过真实路径，但查完到打开之间文件可能被换成指向作用域外的软链（审查 v0.5.7 L8）：
        // 打开以后按 fd 反查它实际是哪个文件，仅放行常规文件（拒绝 FIFO/目录/设备节点）且必须在作用域内
        try {
            String real = android.system.Os.readlink("/proc/self/fd/" + pfd.getFd()), base = realHome();
            // 硬链接不改真实路径：工作区里一个硬链接就能指到凭据文件上，和 Share 一样，普通文件有多个名字就不给（11-04 报告 A9）
            android.system.StructStat st = android.system.Os.fstat(pfd.getFileDescriptor());
            boolean isReg = android.system.OsConstants.S_ISREG(st.st_mode);
            boolean linked = isReg && st.st_nlink > 1;
            // 打开的可能是指向 .claude/settings*.json 的软链：按 fd 的真实路径再挡一次（0.6.10 审计 199-1-01）
            if (sensitive(new File(real))) throw new FileNotFoundException(Tr.t("这个文件不通过文件访问提供"));
            if (isReg && !linked && (real.equals(base) || real.startsWith(base + "/"))) {
                if (plan.trunc()) {
                    android.system.Os.ftruncate(pfd.getFileDescriptor(), 0);
                }
                return pfd;
            }
        } catch (Exception e) { /* 落到下面：查不了也不给 */ }
        try { pfd.close(); } catch (java.io.IOException ignored) { /* 关闭越界拒绝的 pfd */ }
        throw new FileNotFoundException("越界：" + docId);
    }

    private String realHomeCache;
    private String realHome() throws Exception {
        if (realHomeCache != null) return realHomeCache;
        try (ParcelFileDescriptor d = ParcelFileDescriptor.open(home, ParcelFileDescriptor.MODE_READ_ONLY)) {
            return realHomeCache = android.system.Os.readlink("/proc/self/fd/" + d.getFd());
        }
    }

    /** 同名（含悬空软链，NOFOLLOW_LINKS）自动另起名「名字 (n).扩展名」，避免跟随悬空软链或冲掉已有文件。 */
    static File pickUniqueTarget(File baseHome, File parent, String mimeType, String displayName) throws FileNotFoundException {
        String name = safeName(displayName == null || displayName.isEmpty() ? "未命名" : displayName);
        File f = checkedAgainst(baseHome, new File(parent, name));
        for (int n = 1; exists(f) && n < 1000; n++) {
            int dot = Document.MIME_TYPE_DIR.equals(mimeType) ? -1 : name.lastIndexOf('.');
            String alt = dot > 0 ? name.substring(0, dot) + " (" + n + ")" + name.substring(dot) : name + " (" + n + ")";
            f = checkedAgainst(baseHome, new File(parent, alt));
        }
        return f;
    }

    private static File checkedAgainst(File baseHome, File f) throws FileNotFoundException {
        try {
            String base = baseHome.getCanonicalPath();
            String path = f.getCanonicalPath();
            if (!path.equals(base) && !path.startsWith(base + File.separator)) {
                throw new FileNotFoundException("越界：" + f.getName());
            }
            return f;
        } catch (java.io.IOException e) {
            throw new FileNotFoundException(f.getName());
        }
    }

    @Override
    public String createDocument(String parentId, String mimeType, String displayName) throws FileNotFoundException {
        File parent = fileOf(parentId);
        if (!parent.isDirectory()) parent = parent.getParentFile();
        denySensitive(parent);
        File f = pickUniqueTarget(home, parent, mimeType, displayName);
        denySensitive(f);   // 不许在 .claude/ 下新建 settings*.json（0.6.10 审计 199-1-01）
        try {
            if (Document.MIME_TYPE_DIR.equals(mimeType)) {
                if (!f.mkdirs()) throw new java.io.IOException("建目录失败");
            } else {
                int cflags = android.system.OsConstants.O_WRONLY | android.system.OsConstants.O_CREAT
                    | android.system.OsConstants.O_EXCL | android.system.OsConstants.O_NOFOLLOW
                    | android.system.OsConstants.O_CLOEXEC | android.system.OsConstants.O_NONBLOCK;
                java.io.FileDescriptor rawFd = android.system.Os.open(f.getPath(), cflags, 0600);
                try (ParcelFileDescriptor pfd = ParcelFileDescriptor.dup(rawFd)) {
                    String real = android.system.Os.readlink("/proc/self/fd/" + pfd.getFd());
                    String base = realHome();
                    android.system.StructStat st = android.system.Os.fstat(pfd.getFileDescriptor());
                    boolean ok = android.system.OsConstants.S_ISREG(st.st_mode) && st.st_nlink == 1
                        && !sensitive(new File(real)) && (real.equals(base) || real.startsWith(base + "/"));
                    if (!ok) {
                        try { java.nio.file.Files.deleteIfExists(new File(real).toPath()); }
                        catch (Exception ignored) { /* 越界新建立即回滚 */ }
                        throw new FileNotFoundException("越界：" + f.getName());
                    }
                } finally {
                    try { android.system.Os.close(rawFd); } catch (Exception ignored) { /* 关闭新建临时 rawFd */ }
                }
            }
            changed(parent);
            return idOf(f);
        } catch (FileNotFoundException fnf) {
            throw fnf;
        } catch (Exception e) {
            throw new FileNotFoundException("创建失败：" + f.getName());
        }
    }

    @Override
    public void deleteDocument(String docId) throws FileNotFoundException {
        File f = fileOf(docId);
        denySensitiveTree(f);   // 看不见的文件及含敏感项的目录也不给删（0.6.10 审计 199-1-01 + Wave 3）
        // 用规范路径判根：docId 里的 "."/".." 会让未规范化的 File 不等于 home，从而递归删掉整个工作区
        try { if (f.getCanonicalFile().equals(home.getCanonicalFile())) throw new FileNotFoundException("不能删根"); }
        catch (java.io.IOException e) { throw new FileNotFoundException("不能删根"); }
        // 链接只删它本身，别顺着删到链接指向的地方（可能在作用域外）
        // 删不掉要报出去（审查 #105 06-003）：以前不看返回值，删失败也当成功。删了一半的照样通知刷新，让文件管理器看到剩下的
        boolean ok = isSymlink(f) ? f.delete() || !exists(f) : deleteTree(f);
        changed(f.getParentFile());
        if (!ok) throw new FileNotFoundException("删除失败：" + f.getName());
    }

    /** 连悬空链接也算在（File.exists 跟着链接走，悬空的会说不在） */
    private static boolean exists(File f) {
        return java.nio.file.Files.exists(f.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    /** 这个目录的内容变了：通知正在看它的文件管理器刷新 */
    private void changed(File dir) {
        try { getContext().getContentResolver().notifyChange(DocumentsContract.buildChildDocumentsUri(AUTH, idOf(dir)), null); }
        catch (FileNotFoundException ignored) {}
    }

    /** 全删掉了返回 true；有一项删不掉（或本来就不在之外的失败）返回 false，其余能删的照删 */
    private static boolean deleteTree(File f) {
        boolean ok = true;
        if (!isSymlink(f) && f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids == null) ok = false;
            else for (File k : kids) ok &= deleteTree(k);
        }
        return (f.delete() || !exists(f)) && ok;
    }

    @Override
    public String renameDocument(String docId, String displayName) throws FileNotFoundException {
        File f = fileOf(docId);
        denySensitiveTree(f);   // 改名等于换个名字把内容交出去（源）；也不许把别的文件或含敏感项的目录改成敏感名（目标）（0.6.10 审计 199-1-01 + Wave 3）
        File to = checked(new File(f.getParentFile(), safeName(displayName)));
        denySensitiveTree(to);
        if (!isSymlink(f) && f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    if (sensitive(new File(to, k.getName()))) throw new FileNotFoundException(Tr.t("这个文件不通过文件访问提供"));
                }
            }
        }
        try { if (f.getCanonicalFile().equals(home.getCanonicalFile())) throw new FileNotFoundException("改名失败"); }
        catch (java.io.IOException e) { throw new FileNotFoundException("改名失败"); }
        if (to.equals(f)) return idOf(f);
        // 不覆盖同名：以前直接 renameTo，改成已有文件的名字就把那个文件顶掉了（审查 v0.5.20 06-001）。
        // Files.move 不带 REPLACE_EXISTING：目标在就报错；软链按读目标→重建→删源挪（禁 rename 防魅族 Flyme 内核死锁）
        if (exists(to)) throw new FileNotFoundException("已经有叫这个名字的文件了");
        try { DevkitCrossPkgRelocator.moveEntryNoSymlinkRename(f, to, false); }
        catch (Exception e) { throw new FileNotFoundException("改名失败"); }
        changed(to.getParentFile());
        return idOf(to);
    }

    @Override
    public boolean isChildDocument(String parentId, String docId) {
        try {
            String p = fileOf(parentId).getCanonicalPath();
            String c = fileOf(docId).getCanonicalPath();
            return c.equals(p) || c.startsWith(p + File.separator);
        } catch (Exception e) {
            return false;
        }
    }
}
