/*
 * exec-shim.so —— 「经加载器」执行方式下，给 glibc 程序（claude 本体 / Bun）用的 exec 垫片。
 *
 * 为什么需要：targetSdk ≥ 29 的应用不能直接 exec 数据目录里的文件（SELinux 拒绝，EACCES），
 * 只能经 /system/bin/linker64（bionic 程序）或 APK 里自带的 glibc ld.so（glibc 程序）间接启动。
 * bionic 那边有 termux-exec 的 linker 模式代劳；glibc 程序它管不到 —— Bun 拉 shell、拉 rg、拉 MCP
 * 全部是 glibc 的 execve / execvp / posix_spawn / posix_spawnp，就在这里拦下来改写：
 *
 *   ELF，解释器是 linker64        →  /system/bin/linker64 <绝对路径> 参数…        （环境里补上 bionic 的 LD_PRELOAD）
 *   ELF，解释器是 glibc ld.so     →  $CCAPP_LD --argv0 … --library-path … --preload … <路径> 参数…（环境里去掉 LD_PRELOAD）
 *   直接 exec glibc 的 ld.so 本身  →  换成 $CCAPP_LD
 *   静态 AArch64 ET_EXEC（无 PT_INTERP / PT_DYNAMIC）→  $CCAPP_STATIC_RUN --ccapp-static-exec <绝对路径> -- <argv0> 参数…
 *   libccstaticrun.so 本体或指向它的软链（如 apply_patch，按 (st_dev, st_ino) 识别）→  直接 exec，避开 linker64 拒加载与自递归
 *   #! 脚本                       →  解释器 [参数] <路径> 参数…，解释器再按上面几条处理（/usr/bin/env、/bin/x 改指 $PREFIX/bin）
 *   系统目录里的程序               →  原样执行（只补 bionic 的 LD_PRELOAD，让它再往下拉的子进程也走 linker）
 *
 * 配置全走环境变量（Env.java / NativeLibEnv.java 设好）：
 *   CCAPP_LD            APK 里的 glibc ld.so（libldlinux.so）
 *   CCAPP_STATIC_RUN    APK 里的静态 ET_EXEC 加载器（libccstaticrun.so）
 *   CCAPP_GLIBC_LIB     glibc 库目录（给 --library-path）
 *   CCAPP_GLIBC_PRELOAD glibc 子进程要挂的 --preload 列表（seccomp-enosys.so 和本库，冒号分隔）
 *   CCAPP_BIONIC_PRELOAD bionic 子进程的 LD_PRELOAD（termux-exec 的 linker 版）
 *   PREFIX              工具包前缀
 *
 * 和 seccomp-enosys.so 一样不链 libc（-nostdlib），只在运行时从 glibc 取 getenv / dlsym / __errno_location，
 * 其余用裸系统调用。execve 可能在 vfork 出来的子进程里被调，所以全程只用栈，不 malloc。
 *
 * 同一份源码加 -DBIONIC 编出 exec-shim-bionic.so，挂在 bionic 进程的 LD_PRELOAD 里、排在 termux-exec 前面：
 * termux-exec 的 linker 模式把一切都改成「linker64 <程序>」，可 glibc 程序和 glibc 的 ld.so 交给 linker64 只会报
 * "Could not find a PHDR"。所以 bionic 这边接三种：glibc 程序、直接 exec 工具包里的 ld.so（组件脚本常这么起），
 * 改走 $CCAPP_LD；系统程序原样 exec 但保住 LD_PRELOAD（termux-exec 起系统脚本时会摘掉它）。其余交给下一个 execve（termux-exec）。
 */
typedef unsigned long size_t;
typedef long ssize_t;

extern char *getenv(const char *);
extern void *dlsym(void *, const char *);
#ifdef BIONIC
extern int *__errno(void);
#define ERRNO (*__errno())
#else
extern int *__errno_location(void);
#define ERRNO (*__errno_location())
#endif

#define RTLD_NEXT ((void *)-1l)
#define AT_FDCWD -100
#define NR_getcwd 17
#define NR_faccessat 48
#define NR_openat 56
#define NR_close 57
#define NR_pread64 67
#define NR_newfstatat 79
#define NR_execve 221
#define ENOENT_ 2
#define E2BIG_ 7
#define ENOEXEC_ 8
#define EBADF_ 9
#define ENOMEM_ 12
#define EACCES_ 13
#define EFAULT_ 14
#define ENOTDIR_ 20
#define ETXTBSY_ 26
#define ELOOP_ 40
#define AT_EMPTY_PATH_ 0x1000
#define NR_execveat 281

static long sc(long n, long a, long b, long c, long d) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory");
    return x0;
}

static size_t slen(const char *s) { size_t n = 0; while (s[n]) n++; return n; }
static int pre(const char *s, const char *p) { while (*p) if (*s++ != *p++) return 0; return 1; }
static int ends(const char *s, const char *t) { size_t a = slen(s), b = slen(t); return a >= b && pre(s + a - b, t); }
static int streq(const char *a, const char *b) {
    if (!a || !b) return a == b;
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}
static int has(const char *s, char c) { for (; *s; s++) if (*s == c) return 1; return 0; }
static int exists(const char *p) { return sc(NR_faccessat, AT_FDCWD, (long)p, 0, 0) == 0; }
static int path_exists(const char *p) {
    unsigned char st[128] __attribute__((aligned(8)));
    return sc(NR_newfstatat, AT_FDCWD, (long)p, (long)st, 0) == 0;
}

/* 往 buf 里拼字符串，返回起点；放不下返回 0 */
typedef struct { char *b; size_t n, cap; } arena;
static char *put(arena *a, const char *x, const char *y, const char *z) {
    size_t lx = x ? slen(x) : 0, ly = y ? slen(y) : 0, lz = z ? slen(z) : 0;
    if (a->n + lx + ly + lz + 1 > a->cap) return 0;
    char *r = a->b + a->n, *w = r;
    for (size_t i = 0; i < lx; i++) *w++ = x[i];
    for (size_t i = 0; i < ly; i++) *w++ = y[i];
    for (size_t i = 0; i < lz; i++) *w++ = z[i];
    *w++ = 0; a->n = w - a->b;
    return r;
}

static int sysdir(const char *p) {
    return pre(p, "/system/") || pre(p, "/apex/") || pre(p, "/vendor/") || pre(p, "/product/") ||
           pre(p, "/odm/") || pre(p, "/data/app/") || pre(p, "/system_ext/");
}

static int match_usr_pkg(const char *s, const char **pkg_out, size_t *pkg_len_out, const char **rest_out) {
    const char *p = 0;
    if (pre(s, "/data/data/")) {
        p = s + 11;
    } else if (pre(s, "/data/user/")) {
        p = s + 11;
        const char *d = p;
        while (*p >= '0' && *p <= '9') p++;
        if (p == d || *p != '/') return 0;
        p++;
    } else if (pre(s, "/data/user_de/")) {
        p = s + 14;
        const char *d = p;
        while (*p >= '0' && *p <= '9') p++;
        if (p == d || *p != '/') return 0;
        p++;
    } else {
        return 0;
    }
    const char *pkg = p;
    while (*p && *p != '/') p++;
    size_t plen = (size_t)(p - pkg);
    if (plen == 0 || !pre(p, "/files/usr")) return 0;
    const char *rest = p + 10;
    if (*rest != 0 && *rest != '/') return 0;
    *pkg_out = pkg;
    *pkg_len_out = plen;
    *rest_out = rest;
    return 1;
}

static int eq_nn(const char *a, size_t alen, const char *b, size_t blen) {
    if (alen != blen) return 0;
    for (size_t i = 0; i < alen; i++) if (a[i] != b[i]) return 0;
    return 1;
}

/* 识别异包工具包路径（ha.chi.neo / cc.codroid），且其包名与当前 $PREFIX 不同时返回 1 */
static int is_foreign_devkit_path(const char *p, const char *pf, const char **rest_out) {
    if (!p || !pf || !*pf) return 0;
    size_t pfl = slen(pf);
    while (pfl > 1 && pf[pfl - 1] == '/') pfl--;
    if (eq_nn(p, pfl, pf, pfl) && (p[pfl] == 0 || p[pfl] == '/')) return 0;
    const char *pkg = 0, *rest = 0;
    size_t plen = 0;
    if (!match_usr_pkg(p, &pkg, &plen, &rest)) return 0;
    if (!eq_nn(pkg, plen, "ha.chi.neo", 10) && !eq_nn(pkg, plen, "cc.codroid", 10)) return 0;
    const char *cur_pkg = 0, *cur_rest = 0;
    size_t cur_len = 0;
    if (match_usr_pkg(pf, &cur_pkg, &cur_len, &cur_rest)) {
        int only_slash = 1;
        for (const char *q = cur_rest; *q; q++) if (*q != '/') { only_slash = 0; break; }
        if (only_slash && eq_nn(pkg, plen, cur_pkg, cur_len)) return 0;
    }
    *rest_out = rest;
    return 1;
}

static char *rewrite_foreign_arena(const char *p, const char *pf, arena *a, int *err) {
    const char *rest = 0;
    if (!is_foreign_devkit_path(p, pf, &rest)) return 0;
    size_t pl = slen(pf);
    while (pl > 1 && pf[pl - 1] == '/') pl--;
    size_t rl = slen(rest);
    if (a->n + pl + rl + 1 > a->cap) { if (err) *err = -E2BIG_; return 0; }
    char *r = a->b + a->n, *w = r;
    for (size_t i = 0; i < pl; i++) *w++ = pf[i];
    for (size_t i = 0; i < rl; i++) *w++ = rest[i];
    *w++ = 0;
    /* 避免临时/暂存 PREFIX（如 PREFIX=/tmp/stage）把已存在的真实路径改写到不存在的目标导致 ENOENT */
    if (!path_exists(r) && path_exists(p)) return 0;
    a->n = (size_t)(w - a->b);
    return r;
}

static int rewrite_foreign_buf(const char *p, const char *pf, char *out, size_t cap) {
    const char *rest = 0;
    if (!is_foreign_devkit_path(p, pf, &rest)) return 0;
    size_t pl = slen(pf);
    while (pl > 1 && pf[pl - 1] == '/') pl--;
    size_t rl = slen(rest);
    if (pl + rl + 1 > cap) return 0;
    for (size_t i = 0; i < pl; i++) out[i] = pf[i];
    for (size_t i = 0; i <= rl; i++) out[pl + i] = rest[i];
    if (!path_exists(out) && path_exists(p)) return 0;
    return 1;
}

static const char *find_prefix(char *const *envp) {
    const char *pf = getenv("PREFIX");
    if (pf && *pf) return pf;
    for (int i = 0; envp && envp[i]; i++)
        if (pre(envp[i], "PREFIX=") && envp[i][7]) return envp[i] + 7;
    return 0;
}

/* 按 (st_dev, st_ino) 比对两路径是否指向同一真实文件（用于识别 libccstaticrun.so 及其 apply_patch 软链） */
static int same_inode(const char *a, const char *b) {
    if (!a || !b || !*a || !*b) return 0;
    unsigned char sa[128] __attribute__((aligned(8)));
    unsigned char sb[128] __attribute__((aligned(8)));
    if (sc(NR_newfstatat, AT_FDCWD, (long)a, (long)sa, 0) != 0) return 0;
    if (sc(NR_newfstatat, AT_FDCWD, (long)b, (long)sb, 0) != 0) return 0;
    unsigned long da = 0, ia = 0, db = 0, ib = 0;
    __builtin_memcpy(&da, sa + 0, sizeof(da));
    __builtin_memcpy(&ia, sa + 8, sizeof(ia));
    __builtin_memcpy(&db, sb + 0, sizeof(db));
    __builtin_memcpy(&ib, sb + 8, sizeof(ib));
    return (da != 0 || ia != 0) && da == db && ia == ib;
}

enum { K_OTHER, K_BIONIC, K_GLIBC, K_LDSO, K_STATIC, K_STATIC_RUN, K_SCRIPT, K_BAD_SCRIPT };

/* 看文件头：ELF 取 PT_INTERP / 静态 AArch64 ET_EXEC，脚本取 #! 行（写进 line） */
static int kind(const char *path, const char *static_run, char *line, size_t cap) {
    if (static_run && *static_run && (streq(path, static_run) || same_inode(path, static_run))) {
        return K_STATIC_RUN;
    }
    // O_NONBLOCK：目标是 FIFO 时普通 open 会等写端，exec 直接挂死；非普通文件会在下面的 pread 处返回 ESPIPE
    int fd = (int)sc(NR_openat, AT_FDCWD, (long)path, 0x80800 /* O_CLOEXEC|O_NONBLOCK */, 0);
    if (fd < 0) return K_OTHER;
    unsigned char h[64];
    int k = K_OTHER;
    long hn = sc(NR_pread64, fd, (long)h, 64, 0);   /* 短文件读不满 64 字节：只看读到的（11-04 报告 二） */
    if (hn == 64 && h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F' && h[4] == 2) {
        unsigned short etype = 0, emach = 0, phent = 0, phnum = 0;
        unsigned long phoff = 0;
        __builtin_memcpy(&etype, h + 16, sizeof(etype));
        __builtin_memcpy(&emach, h + 18, sizeof(emach));
        __builtin_memcpy(&phoff, h + 32, sizeof(phoff));
        __builtin_memcpy(&phent, h + 54, sizeof(phent));
        __builtin_memcpy(&phnum, h + 56, sizeof(phnum));
        k = ends(path, "ld-linux-aarch64.so.1") ? K_LDSO : K_OTHER;
        int has_load = 0, has_interp = 0, has_dynamic = 0, ph_ok = 1;
        if (phent >= 56) {
            for (int i = 0; i < phnum && i < 128; i++) {
                unsigned long step = (unsigned long)i * phent;
                if (phoff > ~0UL - step) { ph_ok = 0; break; }
                unsigned char ph[56];
                if (sc(NR_pread64, fd, (long)ph, 56, (long)(phoff + step)) != 56) { ph_ok = 0; break; }
                unsigned int ptype = 0;
                __builtin_memcpy(&ptype, ph, sizeof(ptype));
                if (ptype == 1 /* PT_LOAD */) has_load = 1;
                else if (ptype == 2 /* PT_DYNAMIC */) has_dynamic = 1;
                if (ptype != 3 /* PT_INTERP */) continue;
                has_interp = 1;
                unsigned long off = 0, sz = 0;
                __builtin_memcpy(&off, ph + 8, sizeof(off));
                __builtin_memcpy(&sz, ph + 32, sizeof(sz));
                char ip[128];
                if (sz == 0 || sz >= sizeof ip) break;
                if (sc(NR_pread64, fd, (long)ip, (long)sz, (long)off) != (long)sz) break;
                ip[sz] = 0;
                k = ends(ip, "linker64") ? K_BIONIC : ends(ip, "ld-linux-aarch64.so.1") ? K_GLIBC : K_OTHER;
                break;
            }
            /* 收紧 K_STATIC：严格 ELF64 LSB + AArch64 + ET_EXEC + 有 PT_LOAD + 无 PT_INTERP/PT_DYNAMIC */
            if (k == K_OTHER && ph_ok && !has_interp && !has_dynamic && has_load &&
                h[5] == 1 && etype == 2 /* ET_EXEC */ && emach == 183 /* EM_AARCH64 */ &&
                phent == 56 && phnum > 0 && phnum <= 128) {
                k = K_STATIC;
            }
        }
    } else if (hn >= 2 && h[0] == '#' && h[1] == '!') {
        long n = sc(NR_pread64, fd, (long)line, cap - 1, 2);
        if (n > 0) {
            int eol = 0;
            line[n] = 0;
            for (long i = 0; i < n; i++) if (line[i] == '\n' || line[i] == '\r') { line[i] = 0; eol = 1; break; }
            if (!eol && n == (long)(cap - 1)) {
                unsigned char extra = 0;
                if (sc(NR_pread64, fd, (long)&extra, 1, 2 + n) > 0 && extra != '\n' && extra != '\r')
                    k = K_BAD_SCRIPT;
                else
                    k = K_SCRIPT;
            } else {
                k = K_SCRIPT;
            }
        }
    }
    sc(NR_close, fd, 0, 0, 0);
    return k;
}

typedef struct { const char *path; char **argv; char **envp; } plan;
enum { ENV_KEEP, ENV_BIONIC, ENV_GLIBC };

/* 环境：去掉旧的 LD_PRELOAD，bionic 目标再补上 termux-exec */
/*
 * 经加载器起的程序，/proc/self/exe 指向加载器（bionic：linker64；glibc：APK 里的 ld.so），真实路径记进环境变量
 * （见下面的 readlink）：bionic 用 termux-exec 的 TERMUX_EXEC__PROC_SELF_EXE，glibc 用 CCAPP_SELF_EXE。
 * var=要改的变量（"X="），val=新值；val 为 0 表示删掉（程序是谁不知道时，别让旧值冒充）
 */
static char **fixenv2(char *const *envp, char **ev, int mode, arena *a, const char *var, const char *val) {
    int n = 0;
    for (int i = 0; envp && envp[i]; i++)
        if (!pre(envp[i], "LD_PRELOAD=") && !(var && pre(envp[i], var))) ev[n++] = envp[i];
    const char *bp = getenv("CCAPP_BIONIC_PRELOAD");
    if (mode == ENV_BIONIC && bp && *bp) {
        char *s = put(a, "LD_PRELOAD=", bp, 0);
        if (!s) return 0;
        ev[n++] = s;
    }
    if (var && val) {
        char *s = put(a, var, val, 0);
        if (!s) return 0;
        ev[n++] = s;
    }
    ev[n] = 0;
    return ev;
}
#define SELF_B "TERMUX_EXEC__PROC_SELF_EXE="
#define SELF_G "CCAPP_SELF_EXE="
static char **fixenv(char *const *envp, char **ev, int mode, arena *a) {
    return fixenv2(envp, ev, mode, a, 0, 0);
}

/*
 * 算出真正要 exec 的东西。av / ev / a 都是调用方栈上的空间：
 * av 至少 argc + 24 格，ev 至少 envc + 2 格。返回 1 表示已改写、0 表示原样执行、负数表示 -errno 失败。
 */
static int mkplan(const char *path, char *const *argv, char *const *envp, char **av, char **ev, arena *a, plan *p) {
    if (!path) return -EFAULT_;
    const char *ld = getenv("CCAPP_LD");
    const char *static_run = getenv("CCAPP_STATIC_RUN");
    int has_ld = (ld && *ld);
    int has_static = (static_run && static_run[0] == '/');
    if (!has_ld && !has_static) return 0;            /* 没开「经加载器」且未配静态加载器：什么都不改 */
    int argc = 0; while (argv && argv[argc]) argc++;
    /* 先把要跑的命令行放在 av 的后半段，每过一层脚本往前挪 */
    const int base = 20;
    int s = base, e = base;
    av[e++] = (char *)path;                          /* 槽 0 先放路径，最后再换成 argv[0] 或加载器 */
    for (int i = 1; i < argc; i++) av[e++] = argv[i];
    av[e] = 0;
    const char *cur = path, *argv0 = argc ? argv[0] : path;
    int scripted = 0;
    for (int depth = 0; depth < 5; depth++) {
        if (has_ld && streq(cur, ld)) {              /* 直接 exec APK 里的 ld.so（claude 包装脚本就这样）：原样，环境按 glibc 来（不许带回 bionic 的 LD_PRELOAD） */
            char **ne = fixenv2(envp, ev, ENV_GLIBC, a, SELF_G, 0);
            if (!ne) return -E2BIG_;
            if (!scripted) { p->path = path; p->argv = (char **)argv; p->envp = ne; return 1; }
            av[s] = (char *)cur;
            p->path = cur; p->argv = av + s; p->envp = ne;
            return 1;
        }
        if (has_static && (streq(cur, static_run) || same_inode(cur, static_run))) {
            /* 直接 exec libccstaticrun.so 或其软链（如 apply_patch）：原样直调，避开 linker64 拒加载与自递归 */
            char **ne = fixenv(envp, ev, ENV_BIONIC, a);
            if (!ne) return -E2BIG_;
            if (!scripted) { p->path = path; p->argv = (char **)argv; p->envp = ne; return 1; }
            av[s] = (char *)cur;
            p->path = cur; p->argv = av + s; p->envp = ne;
            return 1;
        }
        if (sysdir(cur)) {                           /* 系统程序：能直接 exec */
            if (!has_ld) return 0;
            /* bionic 这边也自己来：termux-exec 起系统脚本（如 /system/bin/pm）时会摘掉 LD_PRELOAD，
               脚本里再拉工具包里的同名程序（$PREFIX/bin/cmd）就被直接 exec、Permission denied */
            if (!scripted) {                         /* 原样执行，只把 termux-exec 塞进环境 */
                if (!getenv("CCAPP_BIONIC_PRELOAD")) return 0;
                char **ne = fixenv(envp, ev, ENV_BIONIC, a);
                if (!ne) return -E2BIG_;
                p->path = path; p->argv = (char **)argv; p->envp = ne;
                return 1;
            }
            char **ne = fixenv(envp, ev, ENV_BIONIC, a);
            if (!ne) return -E2BIG_;
            av[s] = (char *)cur;
            p->path = cur; p->argv = av + s; p->envp = ne;
            return 1;
        }
        char line[256];
        int k = kind(cur, has_static ? static_run : 0, line, sizeof line);
        if (k == K_BAD_SCRIPT) return -ENOEXEC_;
        if (k == K_STATIC_RUN) {
            char **ne = fixenv(envp, ev, ENV_BIONIC, a);
            if (!ne) return -E2BIG_;
            if (!scripted) { p->path = path; p->argv = (char **)argv; p->envp = ne; return 1; }
            av[s] = (char *)cur;
            p->path = cur; p->argv = av + s; p->envp = ne;
            return 1;
        }
        if (k == K_SCRIPT) {
            size_t ll = slen(line);
            while (ll > 0 && (line[ll - 1] == ' ' || line[ll - 1] == '\t' || line[ll - 1] == '\r' || line[ll - 1] == '\n'))
                line[--ll] = 0;
            char *q = line;
            while (*q == ' ' || *q == '\t') q++;
            char *ip = q; while (*q && *q != ' ' && *q != '\t') q++;
            char *arg = 0;
            if (*q) { *q++ = 0; while (*q == ' ' || *q == '\t') q++; if (*q) arg = q; }
            if (!*ip) return -ENOEXEC_;
            if (s < 10) return -ELOOP_;
            /* 异包硬编码前缀（/data/data/ha.chi.neo/files/usr/... 等）优先改指 $PREFIX/<subpath>；
               其余 /usr/bin/env、/bin/bash 这类安卓上没有的解释器改指 $PREFIX/bin（与 termux-exec 一致） */
            const char *pf = find_prefix(envp);
            int rw_err = 0;
            char *rw = rewrite_foreign_arena(ip, pf, a, &rw_err);
            if (rw_err) return rw_err;
            char *ipc = rw;
            if (!ipc) {
                const char *nm = pre(ip, "/usr/bin/") ? ip + 9 : pre(ip, "/bin/") ? ip + 5 : 0;
                if (nm && pf && !exists(ip)) {
                    ipc = put(a, pf, "/bin/", nm);
                    if (!ipc) return -E2BIG_;
                } else {
                    ipc = put(a, ip, 0, 0);
                    if (!ipc) return -E2BIG_;
                }
            }
            char *argc_ = arg ? put(a, arg, 0, 0) : 0;
            if (arg && !argc_) return -E2BIG_;
            av[s] = (char *)cur;                     /* 原来的槽 0 变成脚本路径 */
            if (argc_) av[--s] = argc_;
            av[--s] = ipc;
            cur = ipc; argv0 = ipc; scripted = 1;
            continue;
        }
        if (k == K_STATIC) {
            if (!has_static) return 0;
            char *abs = (char *)cur;
            if (cur[0] != '/') {
                char cwd[2048];
                if (sc(NR_getcwd, (long)cwd, sizeof cwd, 0, 0) <= 0) return -E2BIG_;
                abs = put(a, cwd, "/", cur); if (!abs) return -E2BIG_;
            }
            if (streq(abs, static_run) || same_inode(abs, static_run)) return -ELOOP_;
            av[s] = (char *)argv0;
            av[--s] = (char *)"--";
            av[--s] = abs;
            av[--s] = (char *)"--ccapp-static-exec";
            av[--s] = (char *)static_run;
            char **ne = fixenv(envp, ev, ENV_BIONIC, a);
            if (!ne) return -E2BIG_;
            p->path = static_run; p->argv = av + s; p->envp = ne;
            return 1;
        }
        if (!has_ld) return 0;
        if (k == K_BIONIC) {
#ifdef BIONIC
            return 0;
#endif
            char *abs = (char *)cur;
            if (cur[0] != '/') {
                char cwd[2048];
                if (sc(NR_getcwd, (long)cwd, sizeof cwd, 0, 0) <= 0) return -E2BIG_;
                abs = put(a, cwd, "/", cur); if (!abs) return -E2BIG_;
            }
            /* /system/bin/linker64 仅支持 [<--list>] PROGRAM [ARGS...]，无 --argv0：PROGRAM 必须留在 argv[1] 并会成为目标 argv[0]；
               对于 -bash/-sh 登录 shell，补入 -l 以保留登录语义（同 loader-run.c）。 */
            if (!scripted && argv0 && argv0[0] == '-' && (ends(abs, "/bash") || ends(abs, "/sh")) &&
                !(av[s + 1] && (streq(av[s + 1], "-l") || streq(av[s + 1], "--login")))) {
                av[s] = (char *)"-l";
                av[--s] = abs;
            } else {
                av[s] = abs;
            }
            av[--s] = "/system/bin/linker64";
            char **ne = fixenv2(envp, ev, ENV_BIONIC, a, SELF_B, abs);
            if (!ne) return -E2BIG_;
            p->path = "/system/bin/linker64"; p->argv = av + s; p->envp = ne;
            return 1;
        }
        if (k == K_GLIBC) {
            const char *lib = getenv("CCAPP_GLIBC_LIB"), *pl = getenv("CCAPP_GLIBC_PRELOAD");
            char *abs = (char *)cur;
            if (cur[0] != '/') {
                char cwd[2048];
                if (sc(NR_getcwd, (long)cwd, sizeof cwd, 0, 0) <= 0) return -E2BIG_;
                abs = put(a, cwd, "/", cur); if (!abs) return -E2BIG_;
            }
            av[s] = abs;
            if (pl && *pl) { av[--s] = (char *)pl; av[--s] = "--preload"; }
            if (lib && *lib) { av[--s] = (char *)lib; av[--s] = "--library-path"; }
            av[--s] = (char *)argv0; av[--s] = "--argv0";
            av[--s] = (char *)ld;
            char **ne = fixenv2(envp, ev, ENV_GLIBC, a, SELF_G, abs);
            if (!ne) return -E2BIG_;
            p->path = ld; p->argv = av + s; p->envp = ne;
            return 1;
        }
        if (k == K_LDSO) {                           /* 有人直接 exec 工具包里的 ld.so：换成 APK 里那份 */
            char **ne = fixenv2(envp, ev, ENV_GLIBC, a, SELF_G, 0);
            if (!ne) return -E2BIG_;
            av[s] = (char *)ld;
            p->path = ld; p->argv = av + s; p->envp = ne;
            return 1;
        }
        return 0;                                    /* 静态程序 / 不认识的：原样 */
    }
    return -ELOOP_;
}

#define PLAN_SPACE(argv, envp)                                              \
    int ac_ = 0, ec_ = 0;                                                   \
    while ((argv) && (argv)[ac_]) ac_++;                                    \
    while ((envp) && (envp)[ec_]) ec_++;                                    \
    char *av_[ac_ + 24]; /* 前 20 格留给加载器和解释器 */ char *ev_[ec_ + 3]; char buf_[8192]; \
    arena ar_ = { buf_, 0, sizeof buf_ }; plan pl_

static long raw_execve(const char *p, char *const *a, char *const *e) { return sc(NR_execve, (long)p, (long)a, (long)e, 0); }

#ifdef BIONIC
typedef int (*execve_fn)(const char *, char *const[], char *const[]);
static execve_fn next_execve;
/* 装载时就取好：第一次 execve 可能发生在 vfork 出来的子进程里，那时再 dlsym 要拿 loader 的锁（11-04 报告 二） */
__attribute__((constructor)) static void init_next(void) { next_execve = (execve_fn)dlsym(RTLD_NEXT, "execve"); }
#endif

/*
 * 经 linker64 起的程序，/proc/self/exe 指向 /system/bin/linker64（glibc 程序则是 APK 里的 ld.so）。按它找自己目录的程序就找错地方：
 * Chromium 去 /system/bin 找 icudtl.dat（报 Invalid file descriptor to ICU data），Yosys 去 /system/bin 找 yosys-abc；
 * Chromium 拉子进程还直接 exec /proc/self/exe。真实路径在 TERMUX_EXEC__PROC_SELF_EXE（termux-exec 和本库改写时都会写）
 */
#define NR_readlinkat 78
static const char *realself(void) {
    char b[512];
    long n = sc(NR_readlinkat, AT_FDCWD, (long)"/proc/self/exe", (long)b, sizeof b - 1);
    if (n <= 0) return 0;
    b[n] = 0;
#ifdef BIONIC
    if (!ends(b, "/linker64")) return 0;
    const char *e = getenv("TERMUX_EXEC__PROC_SELF_EXE");
#else
    const char *ld = getenv("CCAPP_LD");
    if (!ld || !ends(b, "libldlinux.so") || !ends(ld, "libldlinux.so")) return 0;
    const char *e = getenv("CCAPP_SELF_EXE");
#endif
    return e && *e == '/' ? e : 0;
}
static ssize_t fakelink(const char *p, char *buf, size_t sz) {
    if (!p || (!buf && sz > 0) || !streq(p, "/proc/self/exe")) return -1;
    const char *e = realself();
    if (!e) return -1;
    size_t n = slen(e); if (n > sz) n = sz;
    for (size_t i = 0; i < n; i++) buf[i] = e[i];
    return (ssize_t)n;
}
ssize_t readlink(const char *p, char *buf, size_t sz) {
    if (!p || (!buf && sz > 0)) { ERRNO = EFAULT_; return -1; }
    ssize_t n = fakelink(p, buf, sz);
    if (n >= 0) return n;
    long r = sc(NR_readlinkat, AT_FDCWD, (long)p, (long)buf, (long)sz);
    if (r < 0) { ERRNO = (int)-r; return -1; }
    return r;
}
ssize_t readlinkat(int fd, const char *p, char *buf, size_t sz) {
    if (!p || (!buf && sz > 0)) { ERRNO = EFAULT_; return -1; }
    ssize_t n = p[0] == '/' ? fakelink(p, buf, sz) : -1;
    if (n >= 0) return n;
    long r = sc(NR_readlinkat, fd, (long)p, (long)buf, (long)sz);
    if (r < 0) { ERRNO = (int)-r; return -1; }
    return r;
}

int execve(const char *path, char *const argv[], char *const envp[]) {
    if (!path) { ERRNO = EFAULT_; return -1; }
    if (streq(path, "/proc/self/exe")) { const char *e = realself(); if (e) path = e; }
    PLAN_SPACE(argv, envp);
    int rw_err = 0;
    char *rw = rewrite_foreign_arena(path, find_prefix(envp), &ar_, &rw_err);
    if (rw_err) { ERRNO = -rw_err; return -1; }
    if (rw) path = rw;
    int mr = mkplan(path, argv, envp, av_, ev_, &ar_, &pl_);
    if (mr < 0) { ERRNO = -mr; return -1; }
    if (mr > 0) { ERRNO = (int)-raw_execve(pl_.path, pl_.argv, pl_.envp); return -1; }
#ifdef BIONIC
    if (!next_execve) next_execve = (execve_fn)dlsym(RTLD_NEXT, "execve");
    if (next_execve) return next_execve(path, argv, envp);
#endif
    ERRNO = (int)-raw_execve(path, argv, envp);
    return -1;
}

extern char **environ;

int execv(const char *path, char *const argv[]) { return execve(path, argv, environ); }

static long sc5(long n, long a, long b, long c, long d, long e) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4) : "memory");
    return x0;
}
/* targetSdk 36 下 SELinux 拒绝 app_data_file 的 faccessat(X_OK)，改用 NR_newfstatat 检查普通文件且含可执行位（对齐 loader-run.c，A-01） */
static int executable(const char *p) {
    unsigned char st[128] __attribute__((aligned(8)));
    if (sc(NR_newfstatat, AT_FDCWD, (long)p, (long)st, 0) != 0) return 0;
    unsigned int mode = 0;
    __builtin_memcpy(&mode, st + 16, sizeof(mode));
    return (mode & 0170000u) == 0100000u && (mode & 0111u) != 0;
}

/* PATH 里第 skip 个（从 0 数）可执行的候选；没有了返回 0。空项（开头、中间、结尾的冒号）是当前目录，同 execvp（审查 #108 09-007）。
 * 只认能执行的（X_OK）：前面一个同名的普通文件不能把后面的真身挡住（11-04 报告 二） */
static const char *which_nth(const char *f, char *out, size_t cap, int skip) {
    const char *pf = getenv("PREFIX");
    if (has(f, '/')) {
        if (skip) return 0;
        if (rewrite_foreign_buf(f, pf, out, cap)) return out;
        return f;
    }
    const char *P = getenv("PATH");
    if (!P) P = "/system/bin";
    size_t fl = slen(f);
    for (;;) {
        size_t n = 0;
        while (P[n] && P[n] != ':') n++;
        const char *d = n ? P : ".";
        size_t dl = n ? n : 1;
        char cand[2048];
        if (dl + 1 + fl + 1 <= sizeof cand) {
            for (size_t i = 0; i < dl; i++) cand[i] = d[i];
            cand[dl] = '/';
            for (size_t i = 0; i <= fl; i++) cand[dl + 1 + i] = f[i];
            const char *use = 0;
            if (rewrite_foreign_buf(cand, pf, out, cap)) {
                use = out;
            } else if (dl + 1 + fl + 1 <= cap) {
                for (size_t i = 0; i <= dl + 1 + fl; i++) out[i] = cand[i];
                use = out;
            }
            if (use && executable(use) && skip-- == 0) return use;
        }
        if (!P[n]) break;
        P += n + 1;
    }
    return 0;
}
__attribute__((unused)) static const char *which(const char *f, char *out, size_t cap) { return which_nth(f, out, cap, 0); }

static const char *sh_path(void) { return exists("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh"; }

/* targetSdk 36 W^X 下无 #! 脚本直调 execve 返回 EACCES 而非 ENOEXEC：仅对非系统目录、普通可执行且可读的非 ELF 非 #! 文件放行回退 sh */
static int plain_script_header(long n, const unsigned char *h) {
    if (n < 0 || !h) return 0;                       /* pread64 失败不是「纯文本脚本」：保持原 EACCES，别误走 sh */
    if (n >= 4 && h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F') return 0;
    if (n >= 2 && h[0] == '#' && h[1] == '!') return 0;
    return 1;
}
static int is_plain_script(const char *p) {
    if (!p || !*p || sysdir(p) || !executable(p)) return 0;
    if (sc(NR_faccessat, AT_FDCWD, (long)p, 4 /* R_OK */, 0) != 0) return 0;
    int fd = (int)sc(NR_openat, AT_FDCWD, (long)p, 0x80800 /* O_CLOEXEC|O_NONBLOCK */, 0);
    if (fd < 0) return 0;
    unsigned char h[4];
    long n = sc(NR_pread64, fd, (long)h, 4, 0);
    sc(NR_close, fd, 0, 0, 0);
    return plain_script_header(n, h);
}

int execvpe(const char *file, char *const argv[], char *const envp[]) {
    char tmp[2048];
    if (!file) { ERRNO = EFAULT_; return -1; }
    if (!*file) { ERRNO = ENOENT_; return -1; }
    int eacces = 0;
    for (int i = 0; i < 256; i++) {
        const char *p = which_nth(file, tmp, sizeof tmp, i);
        if (!p) break;
        execve(p, argv, envp);
        int e = ERRNO;
        if (e == ENOEXEC_ || (e == EACCES_ && is_plain_script(p))) {
            /* 没有 #! 的脚本：同 bionic / glibc 的 execvp，交给 sh 跑；sh 也起不来再接着找 */
            int ac = 0; while (argv && argv[ac]) ac++;
            if (ac < 4096) {
                char *sv[ac + 3]; sv[0] = (char *)"sh"; sv[1] = (char *)p;
                for (int j = 1; j <= ac; j++) sv[j + 1] = argv[j];
                if (ac == 0) sv[2] = 0;
                execve(sh_path(), sv, envp);
                e = ERRNO;
            }
        }
        /* 这几种换下一个接着试（同 glibc execvpe）；别的错误直接报 */
        if (has(file, '/')) { ERRNO = e; return -1; }
        if (e == EACCES_) eacces = 1;
        else if (e != ENOENT_ && e != ENOTDIR_ && e != ENOEXEC_ && e != ETXTBSY_) return -1;
    }
    ERRNO = eacces ? EACCES_ : ENOENT_;
    return -1;
}

int execvp(const char *file, char *const argv[]) { return execvpe(file, argv, environ); }

/* execl / execle / execlp：参数表收进栈上的数组再走 execve / execvp（11-04 报告 二：以前这几个绕过了垫片） */
#define EXECL_ARGS(first, ap, av, n)                                             \
    __builtin_va_list ap; char *av[256]; int n = 0; av[n++] = (char *)(first);   \
    __builtin_va_start(ap, first);                                               \
    if (first) {                                                                 \
        while (n < 255 && (av[n] = __builtin_va_arg(ap, char *))) n++;           \
        if (n >= 255) { __builtin_va_end(ap); ERRNO = E2BIG_; return -1; }       \
    }                                                                            \
    av[n] = 0
int execl(const char *path, const char *arg0, ...) {
    EXECL_ARGS(arg0, ap, av, n);
    __builtin_va_end(ap);
    return execve(path, av, environ);
}
int execlp(const char *file, const char *arg0, ...) {
    EXECL_ARGS(arg0, ap, av, n);
    __builtin_va_end(ap);
    return execvp(file, av);
}
int execle(const char *path, const char *arg0, ...) {
    EXECL_ARGS(arg0, ap, av, n);
    char **envp = __builtin_va_arg(ap, char **);   /* NULL 后面跟着环境 */
    __builtin_va_end(ap);
    return execve(path, av, envp);
}

/* 按 fd 执行：/proc/self/fd/N 是个能 open、能读头的路径，照常改写 */
static char *fdpath(char *out, int fd) {
    const char *pre_ = "/proc/self/fd/"; int i = 0;
    while (pre_[i]) { out[i] = pre_[i]; i++; }
    char d[12]; int k = 0; unsigned v = (unsigned)fd;
    do { d[k++] = (char)('0' + v % 10); v /= 10; } while (v && k < 11);
    while (k) out[i++] = d[--k];
    out[i] = 0;
    return out;
}
int fexecve(int fd, char *const argv[], char *const envp[]) {
    char p[32];
    if (fd < 0) { ERRNO = EBADF_; return -1; }
    return execve(fdpath(p, fd), argv, envp);
}
int execveat(int dirfd, const char *path, char *const argv[], char *const envp[], int flags) {
    if (!path) { ERRNO = EFAULT_; return -1; }
    if (*path && path[0] != '/' && dirfd < 0 && dirfd != AT_FDCWD) { ERRNO = EBADF_; return -1; }
    if (!*path && (flags & AT_EMPTY_PATH_) && !(flags & ~AT_EMPTY_PATH_)) return fexecve(dirfd, argv, envp);
    if (*path && !flags) {
        if (path[0] == '/' || dirfd == AT_FDCWD) return execve(path, argv, envp);
        char p[1024]; fdpath(p, dirfd);
        size_t a = slen(p), b = slen(path);
        if (a + 1 + b + 1 <= sizeof p) { p[a] = '/'; for (size_t i = 0; i <= b; i++) p[a + 1 + i] = path[i]; return execve(p, argv, envp); }
    }
    /* 别的组合（AT_SYMLINK_NOFOLLOW 等）不改写，原样交给内核 */
    long r = sc5(NR_execveat, dirfd, (long)path, (long)argv, (long)envp, flags);
    ERRNO = (int)-r;
    return -1;
}

#ifndef BIONIC   /* bionic 的 posix_spawn 在 libc 里头直接 execve，拦不到也不用拦 */
typedef int (*spawn_fn)(int *, const char *, const void *, const void *, char *const[], char *const[]);
static spawn_fn real_spawn, real_spawnp;

int posix_spawn(int *pid, const char *path, const void *fa, const void *at, char *const argv[], char *const envp[]) {
    /* POSIX 的 posix_spawn 直接返回错误号，不经过 -1/errno；pid / fa / at 按 POSIX 均允许 NULL。 */
    if (!path || !argv || !envp) return EFAULT_;
    if (!real_spawn) real_spawn = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawn");
    if (streq(path, "/proc/self/exe")) { const char *e = realself(); if (e) path = e; }
    PLAN_SPACE(argv, envp);
    int rw_err = 0;
    char *rw = rewrite_foreign_arena(path, find_prefix(envp), &ar_, &rw_err);
    if (rw_err) return -rw_err;
    if (rw) path = rw;
    int mr = mkplan(path, argv, envp, av_, ev_, &ar_, &pl_);
    if (mr < 0) return -mr;
    if (!real_spawn) return ENOEXEC_;
    if (mr > 0) return real_spawn(pid, pl_.path, fa, at, pl_.argv, pl_.envp);
    return real_spawn(pid, path, fa, at, argv, envp);
}

int posix_spawnp(int *pid, const char *file, const void *fa, const void *at, char *const argv[], char *const envp[]) {
    if (!file || !argv || !envp) return EFAULT_;
    if (!real_spawnp) real_spawnp = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawnp");
    if (!*file) return ENOENT_;
    int eacces = 0;
    char tmp[2048];
    for (int i = 0; i < 256; i++) {
        const char *p = which_nth(file, tmp, sizeof tmp, i);
        if (!p) break;
        int e = posix_spawn(pid, p, fa, at, argv, envp);
        if (e == 0) return 0;
        if (e == ENOEXEC_ || (e == EACCES_ && is_plain_script(p))) {
            int ac = 0; while (argv && argv[ac]) ac++;
            if (ac < 4096) {
                char *sv[ac + 3]; sv[0] = (char *)"sh"; sv[1] = (char *)p;
                for (int j = 1; j <= ac; j++) sv[j + 1] = argv[j];
                if (ac == 0) sv[2] = 0;
                int se = posix_spawn(pid, sh_path(), fa, at, sv, envp);
                if (se == 0) return 0;
            }
        }
        if (has(file, '/')) return e;
        if (e == EACCES_) eacces = 1;
        else if (e != ENOENT_ && e != ENOTDIR_ && e != ENOEXEC_ && e != ETXTBSY_) return e;
    }
    return eacces ? EACCES_ : ENOENT_;
}
#endif
