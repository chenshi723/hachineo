/*
 * loader-run (libccrun.so) —— targetSdk ≥ 29「经加载器」模式下给 Go 等直发裸 SYS_execve 的进程
 * 提供的可执行跳板（放入 APK 原生库目录 lib/arm64-v8a/libccrun.so，SELinux 允许直接 exec）。
 *
 * 为什么需要：
 *   Antigravity CLI (agy) 是 Go 编的 Android 原生程序，os/exec 直接发裸 svc 0 (SYS_execve)，
 *   完全绕过 LD_PRELOAD（libccexecshimb.so / libtermux-exec）。在 targetSdk 36（W^X）下，
 *   它直接 fork/exec $PREFIX/bin/bash、python3、git、npx、xdg-open 等数据目录里的文件会一律报
 *   EACCES (permission denied)。
 *
 * 做法：
 *   网关/包装脚本在 files/loader-bin/ 下为各个命令建指向本程序（$CCAPP_NATIVE_LIB/libccrun.so）
 *   的软链，并把 SHELL 指到 loader-bin/bash、把 loader-bin 挂到 agy 的 PATH 最前。
 *   Linux execve 查的是软链目标 inode（apk_data_file）的 SELinux 权限，所以 Go 可以直接 exec。
 *   本程序起来后：
 *     1. 按 argv[0] 的 basename 认出要跑的命令（前导 '-' 视作登录 shell；若被 realpath 成 libccrun.so 则回落 bash）
 *     2. 从 PATH 里剥掉 CCAPP_LOADER_BIN、把 SHELL 还原为 CCAPP_SHELL（让子进程里 which / $SHELL 与 28 包完全一致）
 *     3. 在清理后的 PATH 里找到真实目标文件（跳过与自身相同 dev/ino，杜绝自递归；用 stat 权限位而非 access(X_OK)，
 *        因为 targetSdk 36 下 SELinux 会拒掉对数据目录文件的 access(X_OK)）
 *     4. 按目标类型间接拉起（不依赖调用方是否保留了 LD_PRELOAD）：
 *        - #! 脚本：展开解释器（/usr/bin/<x>、/bin/<x> 缺省改指 $PREFIX/bin/<x>），继续按下面规则执行
 *        - bionic ELF（PT_INTERP 为 linker64）：补上 LD_PRELOAD=$CCAPP_BIONIC_PRELOAD、TERMUX_EXEC__PROC_SELF_EXE，
 *          经 /system/bin/linker64 启动
 *        - glibc ELF（PT_INTERP 为 ld-linux-aarch64.so.1）：去掉 LD_PRELOAD，经 $CCAPP_LD 启动
 *        - 静态 AArch64 ET_EXEC（无 PT_INTERP / PT_DYNAMIC）：若存在 $CCAPP_STATIC_RUN，经
 *          $CCAPP_STATIC_RUN --ccapp-static-exec <绝对路径> -- <argv0> ... 启动
 *        - libccstaticrun.so 本体或其软链（按 (st_dev, st_ino) 识别）：直接 execv，避开 linker64 与自递归
 *        - 系统目录程序（/system 等）：补上 LD_PRELOAD 直接 execv
 */
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static int starts_with(const char *s, const char *p) {
    return strncmp(s, p, strlen(p)) == 0;
}

static int ends_with(const char *s, const char *t) {
    size_t a = strlen(s), b = strlen(t);
    return a >= b && strcmp(s + a - b, t) == 0;
}

static int is_sysdir(const char *p) {
    return starts_with(p, "/system/") || starts_with(p, "/apex/") || starts_with(p, "/vendor/") ||
           starts_with(p, "/product/") || starts_with(p, "/odm/") || starts_with(p, "/data/app/") ||
           starts_with(p, "/system_ext/");
}

static void strip_data_alias(const char **p, size_t *len) {
    if (*len >= 13 && memcmp(*p, "/data/user/0/", 13) == 0) {
        *p += 13;
        *len -= 13;
    } else if (*len >= 11 && memcmp(*p, "/data/data/", 11) == 0) {
        *p += 11;
        *len -= 11;
    }
}

static int path_eq_norm(const char *a, size_t alen, const char *b) {
    if (!b) return 0;
    size_t blen = strlen(b);
    while (alen > 1 && a[alen - 1] == '/') alen--;
    while (blen > 1 && b[blen - 1] == '/') blen--;
    if (alen == blen && memcmp(a, b, alen) == 0) return 1;
    const char *ap = a, *bp = b;
    size_t al = alen, bl = blen;
    strip_data_alias(&ap, &al);
    strip_data_alias(&bp, &bl);
    return ap != a && bp != b && al == bl && memcmp(ap, bp, al) == 0;
}

static int path_has_dir_prefix_alias(const char *path, const char *dir) {
    if (!path || !dir || !*dir) return 0;
    size_t plen = strlen(path), dlen = strlen(dir);
    while (dlen > 1 && dir[dlen - 1] == '/') dlen--;
    if (plen >= dlen && memcmp(path, dir, dlen) == 0 && (path[dlen] == '/' || path[dlen] == 0)) return 1;
    const char *pp = path, *dp = dir;
    size_t pl = plen, dl = dlen;
    strip_data_alias(&pp, &pl);
    strip_data_alias(&dp, &dl);
    return pp != path && dp != dir && pl >= dl && memcmp(pp, dp, dl) == 0 && (pp[dl] == '/' || pp[dl] == 0);
}

static int match_usr_pkg(const char *s, const char **pkg_out, size_t *pkg_len_out, const char **rest_out) {
    const char *p = NULL;
    if (starts_with(s, "/data/data/")) {
        p = s + 11;
    } else if (starts_with(s, "/data/user/")) {
        p = s + 11;
        const char *d = p;
        while (*p >= '0' && *p <= '9') p++;
        if (p == d || *p != '/') return 0;
        p++;
    } else if (starts_with(s, "/data/user_de/")) {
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
    if (plen == 0 || !starts_with(p, "/files/usr")) return 0;
    const char *rest = p + 10;
    if (*rest != 0 && *rest != '/') return 0;
    *pkg_out = pkg;
    *pkg_len_out = plen;
    *rest_out = rest;
    return 1;
}

static int file_exists_stat(const char *p) {
    struct stat st;
    return stat(p, &st) == 0;
}

/* 识别异包工具包路径（ha.chi.neo / cc.codroid），与当前 $PREFIX 不同时改写到 $PREFIX/<subpath> */
static int rewrite_foreign_prefix(const char *p, const char *prefix, char *out, size_t cap) {
    if (!p || !prefix || !*prefix) return 0;
    size_t pfl = strlen(prefix);
    while (pfl > 1 && prefix[pfl - 1] == '/') pfl--;
    if (strncmp(p, prefix, pfl) == 0 && (p[pfl] == 0 || p[pfl] == '/')) return 0;
    const char *pkg = NULL, *rest = NULL;
    size_t plen = 0;
    if (!match_usr_pkg(p, &pkg, &plen, &rest)) return 0;
    int known = (plen == 10 && memcmp(pkg, "ha.chi.neo", 10) == 0) ||
                (plen == 10 && memcmp(pkg, "cc.codroid", 10) == 0);
    if (!known) return 0;
    const char *cur_pkg = NULL, *cur_rest = NULL;
    size_t cur_len = 0;
    if (match_usr_pkg(prefix, &cur_pkg, &cur_len, &cur_rest)) {
        int only_slash = 1;
        for (const char *q = cur_rest; *q; q++) if (*q != '/') { only_slash = 0; break; }
        if (only_slash && cur_len == plen && memcmp(pkg, cur_pkg, plen) == 0) return 0;
    }
    size_t rl = strlen(rest);
    if (pfl + rl + 1 > cap) return 0;
    memcpy(out, prefix, pfl);
    memcpy(out + pfl, rest, rl + 1);
    /* 避免临时/暂存 PREFIX（如 PREFIX=/tmp/stage）把已存在的真实路径改写到不存在的目标导致 ENOENT */
    if (!file_exists_stat(out) && file_exists_stat(p)) return 0;
    return 1;
}

enum { K_OTHER, K_BIONIC, K_GLIBC, K_LDSO, K_STATIC, K_STATIC_RUN, K_SCRIPT };

static int is_static_run_target(const char *cand, const char *static_run) {
    if (!cand || !*cand || !static_run || !*static_run) return 0;
    if (strcmp(cand, static_run) == 0) return 1;
    struct stat sc, ss;
    if (stat(cand, &sc) != 0 || stat(static_run, &ss) != 0) return 0;
    return (sc.st_dev != 0 || sc.st_ino != 0) && sc.st_dev == ss.st_dev && sc.st_ino == ss.st_ino;
}

static int inspect_file(const char *path, const char *static_run, char *line, size_t cap) {
    if (is_static_run_target(path, static_run)) return K_STATIC_RUN;
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return K_OTHER;
    unsigned char h[64];
    int k = K_OTHER;
    ssize_t hn = pread(fd, h, sizeof h, 0);
    if (hn == 64 && h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F' && h[4] == 2) {
        unsigned short etype = 0, emach = 0, phent = 0, phnum = 0;
        unsigned long phoff = 0;
        memcpy(&etype, h + 16, sizeof etype);
        memcpy(&emach, h + 18, sizeof emach);
        memcpy(&phoff, h + 32, sizeof phoff);
        memcpy(&phent, h + 54, sizeof phent);
        memcpy(&phnum, h + 56, sizeof phnum);
        k = ends_with(path, "ld-linux-aarch64.so.1") ? K_LDSO : K_OTHER;
        int has_load = 0, has_interp = 0, has_dynamic = 0, ph_ok = 1;
        if (phent >= 56) {
            for (int i = 0; i < phnum && i < 128; i++) {
                unsigned long step = (unsigned long)i * phent;
                if (phoff > ULONG_MAX - step) { ph_ok = 0; break; }
                unsigned char ph[56];
                if (pread(fd, ph, sizeof ph, (off_t)(phoff + step)) != (ssize_t)sizeof ph) { ph_ok = 0; break; }
                unsigned int ptype = 0;
                memcpy(&ptype, ph, sizeof ptype);
                if (ptype == 1 /* PT_LOAD */) has_load = 1;
                else if (ptype == 2 /* PT_DYNAMIC */) has_dynamic = 1;
                if (ptype != 3 /* PT_INTERP */) continue;
                has_interp = 1;
                unsigned long off = 0, sz = 0;
                memcpy(&off, ph + 8, sizeof off);
                memcpy(&sz, ph + 32, sizeof sz);
                char ip[128];
                if (sz == 0 || sz >= sizeof ip) break;
                if (pread(fd, ip, sz, (off_t)off) != (ssize_t)sz) break;
                ip[sz] = 0;
                k = ends_with(ip, "linker64") ? K_BIONIC : ends_with(ip, "ld-linux-aarch64.so.1") ? K_GLIBC : K_OTHER;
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
        ssize_t n = pread(fd, line, cap - 1, 2);
        if (n > 0) {
            line[n] = 0;
            for (ssize_t i = 0; i < n; i++) {
                if (line[i] == '\n' || line[i] == '\r') { line[i] = 0; break; }
            }
            k = K_SCRIPT;
        }
    }
    close(fd);
    return k;
}

static int is_plain_script(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return 0;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) { close(fd); return 0; }
    unsigned char h[4];
    ssize_t n = pread(fd, h, sizeof h, 0);
    close(fd);
    if (n >= 4 && h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F') return 0;
    if (n >= 2 && h[0] == '#' && h[1] == '!') return 0;
    return 1;
}

static int is_ccrun_target(const char *cand) {
    if (ends_with(cand, "/libccrun.so") || strcmp(cand, "libccrun.so") == 0) return 1;
    struct stat lst;
    if (lstat(cand, &lst) == 0 && S_ISLNK(lst.st_mode)) {
        char target[PATH_MAX];
        ssize_t n = readlink(cand, target, sizeof target - 1);
        if (n > 0) {
            target[n] = 0;
            if (strcmp(target, "libccrun.so") == 0 || ends_with(target, "/libccrun.so")) return 1;
        }
    }
    return 0;
}

static int is_exec_candidate(const char *cand, int have_self, const struct stat *self_st) {
    if (is_ccrun_target(cand)) return 0;
    struct stat st;
    if (stat(cand, &st) != 0) return 0;
    if (!S_ISREG(st.st_mode)) return 0;
    if ((st.st_mode & 0111) == 0) return 0;
    if (have_self && st.st_dev == self_st->st_dev && st.st_ino == self_st->st_ino) return 0;
    return 1;
}

static char *strip_loader_bin_from_path(const char *raw_path, const char *loader_bin) {
    if (!raw_path || !*raw_path) return strdup("");
    size_t n_colons = 0;
    for (const char *q = raw_path; *q; q++) if (*q == ':') n_colons++;
    size_t cap = strlen(raw_path) + n_colons + 2;
    char *out = malloc(cap);
    if (!out) return NULL;
    out[0] = 0;
    size_t out_len = 0;
    const char *p = raw_path;
    for (;;) {
        const char *sep = strchr(p, ':');
        size_t len = sep ? (size_t)(sep - p) : strlen(p);
        if (len == 0) {
            if (out_len > 0) out[out_len++] = ':';
            out[out_len++] = '.';
            out[out_len] = 0;
        } else if (!(loader_bin && *loader_bin && path_eq_norm(p, len, loader_bin))) {
            if (out_len > 0) out[out_len++] = ':';
            memcpy(out + out_len, p, len);
            out_len += len;
            out[out_len] = 0;
        }
        if (!sep) break;
        p = sep + 1;
    }
    return out;
}

static int resolve_in_path(const char *clean_path, const char *name, const char *prefix,
                           int have_self, const struct stat *self_st, char *out, size_t out_cap) {
    if (!clean_path || !*clean_path || !name || !*name) return 0;
    const char *p = clean_path;
    for (;;) {
        const char *sep = strchr(p, ':');
        size_t len = sep ? (size_t)(sep - p) : strlen(p);
        const char *dir = len > 0 ? p : ".";
        size_t dlen = len > 0 ? len : 1;
        size_t need = dlen + 1 + strlen(name) + 1;
        char cand[PATH_MAX];
        if (need <= sizeof cand) {
            memcpy(cand, dir, dlen);
            cand[dlen] = '/';
            strcpy(cand + dlen + 1, name);
            if (rewrite_foreign_prefix(cand, prefix, out, out_cap)) {
                if (is_exec_candidate(out, have_self, self_st)) return 1;
            } else if (need <= out_cap) {
                memcpy(out, cand, need);
                if (is_exec_candidate(out, have_self, self_st)) return 1;
            }
        }
        if (!sep) break;
        p = sep + 1;
    }
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 1 || !argv[0]) return 127;

    const char *orig_argv0 = argv[0];
    const char *slash = strrchr(orig_argv0, '/');
    const char *base = slash ? slash + 1 : orig_argv0;
    int login_dash = 0;
    if (base[0] == '-') {
        login_dash = 1;
        base++;
    }
    if (!*base || strcmp(base, "libccrun.so") == 0) {
        base = "bash";
    }

    struct stat self_st;
    int have_self = 0;
    const char *self_env = getenv("CCAPP_LOADER_RUN");
    if (self_env && *self_env && stat(self_env, &self_st) == 0) have_self = 1;
    else if (slash && stat(orig_argv0, &self_st) == 0) have_self = 1;
    else if (stat("/proc/self/exe", &self_st) == 0) have_self = 1;

    /* clean_path 仅用于本进程内部跳过 loader-bin 查找真实目标；不修改子进程 PATH 环境变量，
     * 确保 bash 拉起的二级 Go 程序（如 gh → git / xdg-open）在裸 SYS_execve 时仍能命中 loader-bin 跳板 */
    const char *loader_bin = getenv("CCAPP_LOADER_BIN");
    char inferred_lb[PATH_MAX];
    if ((!loader_bin || !*loader_bin) && slash && slash > orig_argv0) {
        size_t dir_len = (size_t)(slash - orig_argv0);
        if (dir_len < sizeof inferred_lb &&
            ((dir_len == 10 && memcmp(orig_argv0, "loader-bin", 10) == 0) ||
             (dir_len >= 11 && memcmp(orig_argv0 + dir_len - 11, "/loader-bin", 11) == 0))) {
            memcpy(inferred_lb, orig_argv0, dir_len);
            inferred_lb[dir_len] = 0;
            loader_bin = inferred_lb;
        }
    }
    char *clean_path = strip_loader_bin_from_path(getenv("PATH"), loader_bin);

    const char *ccapp_ld = getenv("CCAPP_LD");
    const char *ccapp_exec = getenv("CCAPP_EXEC");
    int use_loader = (ccapp_ld && *ccapp_ld) || (ccapp_exec && strcmp(ccapp_exec, "loader") == 0);

    const char *real_shell = getenv("CCAPP_SHELL");
    if (use_loader && loader_bin && *loader_bin) {
        const char *cur_sh = getenv("SHELL");
        if (!cur_sh || !*cur_sh || strstr(cur_sh, "libccrun.so") != NULL) {
            char lb_sh[PATH_MAX];
            int w = snprintf(lb_sh, sizeof lb_sh, "%s/bash", loader_bin);
            if (w < 0 || (size_t)w >= sizeof lb_sh) {
                if (real_shell && *real_shell) setenv("SHELL", real_shell, 1);
            } else {
                setenv("SHELL", lb_sh, 1);
            }
        }
    } else if (real_shell && *real_shell) {
        setenv("SHELL", real_shell, 1);
    }

    const char *prefix = getenv("PREFIX");
    char target[PATH_MAX];
    int found = 0;
    if (clean_path && *clean_path) {
        found = resolve_in_path(clean_path, base, prefix, have_self, &self_st, target, sizeof target);
    }
    if (!found && (strcmp(base, "bash") == 0 || strcmp(base, "sh") == 0)) {
        char mapped_sh[PATH_MAX];
        const char *cand_sh = real_shell;
        if (cand_sh && *cand_sh && rewrite_foreign_prefix(cand_sh, prefix, mapped_sh, sizeof mapped_sh)) {
            cand_sh = mapped_sh;
        }
        if (cand_sh && *cand_sh && is_exec_candidate(cand_sh, have_self, &self_st)) {
            int w = snprintf(target, sizeof target, "%s", cand_sh);
            if (!(w < 0 || (size_t)w >= sizeof target)) found = 1;
        }
        if (!found && prefix && *prefix) {
            int w = snprintf(target, sizeof target, "%s/bin/%s", prefix, base);
            if (!(w < 0 || (size_t)w >= sizeof target) && is_exec_candidate(target, have_self, &self_st)) found = 1;
        }
        if (!found && is_exec_candidate("/system/bin/sh", have_self, &self_st)) {
            int w = snprintf(target, sizeof target, "/system/bin/sh");
            if (!(w < 0 || (size_t)w >= sizeof target)) found = 1;
        }
    }
    if (!found) {
        fprintf(stderr, "libccrun: %s: not found\n", base);
        return 127;
    }

    int add_login_flag = 0;
    if (login_dash && (strcmp(base, "bash") == 0 || strcmp(base, "sh") == 0)) {
        int has_l = (argc >= 2 && (strcmp(argv[1], "-l") == 0 || strcmp(argv[1], "--login") == 0));
        if (!has_l) add_login_flag = 1;
    }

    const int head_room = 24;
    int max_av = argc + head_room + 4;
    char **av = calloc((size_t)max_av, sizeof(char *));
    if (!av) return 127;
    int s = head_room, e = head_room;
    av[e++] = target;
    if (add_login_flag) av[e++] = "-l";
    for (int i = 1; i < argc; i++) av[e++] = argv[i];
    av[e] = NULL;

    const char *bionic_preload = getenv("CCAPP_BIONIC_PRELOAD");
    const char *glibc_lib = getenv("CCAPP_GLIBC_LIB");
    const char *glibc_preload = getenv("CCAPP_GLIBC_PRELOAD");
    const char *static_run = getenv("CCAPP_STATIC_RUN");

    int depth = 0;
    for (; depth < 5; depth++) {
        char *cur = av[s];
        char cur_mapped[PATH_MAX];
        if (rewrite_foreign_prefix(cur, prefix, cur_mapped, sizeof cur_mapped)) {
            char *cm = strdup(cur_mapped);
            if (!cm) { errno = ENOMEM; break; }
            av[s] = cm;
            cur = cm;
        }
        if (ccapp_ld && *ccapp_ld && strcmp(cur, ccapp_ld) == 0) {
            unsetenv("LD_PRELOAD");
            unsetenv("CCAPP_SELF_EXE");
            execv(cur, av + s);
            break;
        }
        if (is_static_run_target(cur, static_run)) {
            if (bionic_preload && *bionic_preload) setenv("LD_PRELOAD", bionic_preload, 1);
            else unsetenv("LD_PRELOAD");
            execv(cur, av + s);
            break;
        }
        if (is_sysdir(cur)) {
            if (bionic_preload && *bionic_preload) setenv("LD_PRELOAD", bionic_preload, 1);
            else unsetenv("LD_PRELOAD");
            execv(cur, av + s);
            break;
        }
        char line[512];
        int k = inspect_file(cur, static_run, line, sizeof line);
        if (k == K_STATIC_RUN) {
            if (bionic_preload && *bionic_preload) setenv("LD_PRELOAD", bionic_preload, 1);
            else unsetenv("LD_PRELOAD");
            execv(cur, av + s);
            break;
        }
        if (k == K_SCRIPT) {
            char *q = line;
            while (*q == ' ' || *q == '\t') q++;
            char *ip = q;
            while (*q && *q != ' ' && *q != '\t') q++;
            char *opt = NULL;
            if (*q) {
                *q++ = 0;
                while (*q == ' ' || *q == '\t') q++;
                if (*q) {
                    opt = q;
                    char *t = q + strlen(q);
                    while (t > q && (t[-1] == ' ' || t[-1] == '\t' || t[-1] == '\r')) *--t = 0;
                }
            }
            if (!*ip || s < 10) { errno = ELOOP; break; }
            char mapped[PATH_MAX];
            if (rewrite_foreign_prefix(ip, prefix, mapped, sizeof mapped)) {
                ip = mapped;
            } else {
                const char *nm = starts_with(ip, "/usr/bin/") ? ip + 9 : starts_with(ip, "/bin/") ? ip + 5 : NULL;
                if (nm && prefix && *prefix && !file_exists_stat(ip)) {
                    int w = snprintf(mapped, sizeof mapped, "%s/bin/%s", prefix, nm);
                    if (w < 0 || (size_t)w >= sizeof mapped) { errno = ENAMETOOLONG; break; }
                    ip = mapped;
                }
            }
            char *ip_copy = strdup(ip);
            char *opt_copy = opt ? strdup(opt) : NULL;
            if (!ip_copy || (opt && !opt_copy)) { errno = ENOMEM; break; }
            if (opt_copy) av[--s] = opt_copy;
            av[--s] = ip_copy;
            continue;
        }
        if (k == K_BIONIC) {
            if (bionic_preload && *bionic_preload) setenv("LD_PRELOAD", bionic_preload, 1);
            else unsetenv("LD_PRELOAD");
            if (use_loader) {
                setenv("TERMUX_EXEC__PROC_SELF_EXE", cur, 1);
                av[--s] = "/system/bin/linker64";
                execv("/system/bin/linker64", av + s);
                break;
            }
            execv(cur, av + s);
            break;
        }
        if (k == K_GLIBC) {
            unsetenv("LD_PRELOAD");
            if (use_loader && ccapp_ld && *ccapp_ld) {
                setenv("CCAPP_SELF_EXE", cur, 1);
                if (glibc_preload && *glibc_preload) {
                    av[--s] = (char *)glibc_preload;
                    av[--s] = "--preload";
                }
                if (glibc_lib && *glibc_lib) {
                    av[--s] = (char *)glibc_lib;
                    av[--s] = "--library-path";
                }
                const char *g_argv0 = (depth == 0) ? orig_argv0 : cur;
                if (depth == 0 && loader_bin && *loader_bin && path_has_dir_prefix_alias(orig_argv0, loader_bin)) {
                    g_argv0 = cur;
                }
                av[--s] = (char *)g_argv0;
                av[--s] = "--argv0";
                av[--s] = (char *)ccapp_ld;
                execv(ccapp_ld, av + s);
                break;
            }
            execv(cur, av + s);
            break;
        }
        if (k == K_STATIC) {
            if (bionic_preload && *bionic_preload) setenv("LD_PRELOAD", bionic_preload, 1);
            else unsetenv("LD_PRELOAD");
            if (use_loader && static_run && static_run[0] == '/' && !is_static_run_target(cur, static_run)) {
                char abs_target[PATH_MAX];
                char *tgt_arg = cur;
                if (cur[0] != '/') {
                    char cwd[PATH_MAX];
                    if (!getcwd(cwd, sizeof cwd)) { errno = ENAMETOOLONG; break; }
                    int w = snprintf(abs_target, sizeof abs_target, "%s/%s", cwd, cur);
                    if (w < 0 || (size_t)w >= sizeof abs_target) { errno = ENAMETOOLONG; break; }
                    tgt_arg = abs_target;
                }
                if (is_static_run_target(tgt_arg, static_run)) { errno = ELOOP; break; }
                const char *s_argv0 = (depth == 0) ? orig_argv0 : cur;
                if (depth == 0 && loader_bin && *loader_bin && path_has_dir_prefix_alias(orig_argv0, loader_bin)) {
                    s_argv0 = cur;
                }
                av[s] = (char *)s_argv0;
                av[--s] = "--";
                av[--s] = tgt_arg;
                av[--s] = "--ccapp-static-exec";
                av[--s] = (char *)static_run;
                execv(static_run, av + s);
                break;
            }
            execv(cur, av + s);
            break;
        }
        if (k == K_LDSO) {
            unsetenv("LD_PRELOAD");
            unsetenv("CCAPP_SELF_EXE");
            if (use_loader && ccapp_ld && *ccapp_ld) {
                av[s] = (char *)ccapp_ld;
                execv(ccapp_ld, av + s);
                break;
            }
            execv(cur, av + s);
            break;
        }
        if (!bionic_preload || !*bionic_preload) unsetenv("LD_PRELOAD");
        execv(cur, av + s);
        if ((errno == ENOEXEC || (errno == EACCES && is_plain_script(cur))) && s > 0) {
            const char *sh = file_exists_stat("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
            if (bionic_preload && *bionic_preload) setenv("LD_PRELOAD", bionic_preload, 1);
            else unsetenv("LD_PRELOAD");
            av[s] = cur;
            av[--s] = (char *)sh;
            execv(sh, av + s);
        }
        break;
    }

    if (depth == 5) errno = ELOOP;
    fprintf(stderr, "libccrun: exec %s: %s\n", av[s], strerror(errno));
    return 127;
}
