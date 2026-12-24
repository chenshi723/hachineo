/*
 * libFuzzer + ASan + UBSan harness for android/native/exec-shim.c
 * Compiles cleanly in both default (glibc) and -DBIONIC modes without
 * modifying production source files.
 */
#include <stddef.h>
#include <stdint.h>
#include <string.h>

/* ---- Virtual filesystem & mock syscall state ---- */
#define MAX_VFILES 8
#define MAX_VFILE_SZ 1024
#define MAX_OPEN_FDS 16

typedef struct {
    char path[128];
    uint8_t data[MAX_VFILE_SZ];
    size_t len;
    unsigned int mode;
    int exists;
    int readable;
    int pread_err;
} vfile_t;

static vfile_t g_vfiles[MAX_VFILES];
static int g_vfile_count = 0;

typedef struct {
    int in_use;
    int vidx;
} vfd_t;

static vfd_t g_vfds[MAX_OPEN_FDS];

static int g_fuzz_errno = 0;
static int g_exec_err = 2; /* default ENOENT */
static int g_allow_exec_loop = 0;
static char g_cwd[2500] = "/data/user/0/ha.chi.neo/files/home/workspace";
static char g_self_link[600] = "/system/bin/linker64";
static int g_sys_sh_exists = 1;

/* Mock environment variables (sized to also exercise buf_[8192] & tmp[1024] boundaries) */
static char g_env_ld[256];
static char g_env_static_run[256];
static char g_env_glibc_lib[256];
static char g_env_glibc_preload[256];
static char g_env_bionic_preload[5000];
static char g_env_prefix[4200];
static char g_env_path[1500];
static char g_env_self_b[256];
static char g_env_self_g[256];
static int g_has_ld = 1;
static int g_has_static_run = 0;
static int g_has_bionic_preload = 1;
static int g_has_prefix = 1;
static int g_has_path = 1;
static int g_has_self_b = 1;
static int g_has_self_g = 1;

static char *g_default_envp[4] = {
    "PATH=/v:/system/bin",
    "LD_PRELOAD=/old/preload.so",
    "TERMUX_EXEC__PROC_SELF_EXE=/old/self",
    NULL
};
static char **fuzz_environ = g_default_envp;

static int *fuzz_errno_loc(void) { return &g_fuzz_errno; }

static char *fuzz_getenv(const char *name) {
    if (!name) return NULL;
    if (strcmp(name, "CCAPP_LD") == 0) return g_has_ld ? g_env_ld : NULL;
    if (strcmp(name, "CCAPP_STATIC_RUN") == 0) return g_has_static_run ? g_env_static_run : NULL;
    if (strcmp(name, "CCAPP_GLIBC_LIB") == 0) return g_env_glibc_lib[0] ? g_env_glibc_lib : NULL;
    if (strcmp(name, "CCAPP_GLIBC_PRELOAD") == 0) return g_env_glibc_preload[0] ? g_env_glibc_preload : NULL;
    if (strcmp(name, "CCAPP_BIONIC_PRELOAD") == 0) return g_has_bionic_preload ? g_env_bionic_preload : NULL;
    if (strcmp(name, "PREFIX") == 0) return g_has_prefix ? g_env_prefix : NULL;
    if (strcmp(name, "PATH") == 0) return g_has_path ? g_env_path : NULL;
    if (strcmp(name, "TERMUX_EXEC__PROC_SELF_EXE") == 0) return g_has_self_b ? g_env_self_b : NULL;
    if (strcmp(name, "CCAPP_SELF_EXE") == 0) return g_has_self_g ? g_env_self_g : NULL;
    return NULL;
}

/* Touch every byte of exec arguments so ASan verifies no OOB / uninitialized / dangling ptrs */
static volatile size_t g_sink = 0;
static void touch_exec_args(const char *path, char *const argv[], char *const envp[]) {
    size_t acc = 0;
    if (path) acc += strlen(path);
    if (argv) {
        for (int i = 0; i < 512 && argv[i]; i++) acc += strlen(argv[i]);
    }
    if (envp) {
        for (int i = 0; i < 512 && envp[i]; i++) acc += strlen(envp[i]);
    }
    g_sink += acc;
}

static int mock_next_execve(const char *p, char *const a[], char *const e[]) {
    touch_exec_args(p, a, e);
    g_fuzz_errno = g_exec_err;
    return -1;
}

static int mock_real_spawn(int *pid, const char *p, const void *fa, const void *at,
                           char *const a[], char *const e[]) {
    (void)fa; (void)at;
    touch_exec_args(p, a, e);
    if (pid) *pid = 12345;
    return g_exec_err;
}

static void *fuzz_dlsym(void *handle, const char *sym) {
    (void)handle;
    if (!sym) return NULL;
    if (strcmp(sym, "execve") == 0) return (void *)mock_next_execve;
    if (strcmp(sym, "posix_spawn") == 0) return (void *)mock_real_spawn;
    if (strcmp(sym, "posix_spawnp") == 0) return (void *)mock_real_spawn;
    return NULL;
}

static int lookup_vfile(const char *path) {
    if (!path || !*path) return -1;
    for (int i = 0; i < g_vfile_count; i++) {
        if (g_vfiles[i].exists && strcmp(g_vfiles[i].path, path) == 0) return i;
    }
    /* Map /proc/self/fd/N directly to virtual file N % count if valid */
    if (strncmp(path, "/proc/self/fd/", 14) == 0) {
        const char *num = path + 14;
        if (*num >= '0' && *num <= '9') {
            int idx = (*num - '0') % (g_vfile_count > 0 ? g_vfile_count : 1);
            if (idx < g_vfile_count && g_vfiles[idx].exists) return idx;
        }
    }
    /* Map $PREFIX/bin/fN or /v/fN or basename fN so rewritten shebangs resolve into fuzzed files */
    const char *sl = strrchr(path, '/');
    const char *bn = sl ? sl + 1 : path;
    if (bn[0] == 'f' && bn[1] >= '0' && bn[1] <= '7' && bn[2] == '\0') {
        int idx = bn[1] - '0';
        if (idx < g_vfile_count && g_vfiles[idx].exists) return idx;
    }
    if (strcmp(bn, "ld-linux-aarch64.so.1") == 0 && g_vfile_count > 0 && g_vfiles[0].exists) {
        return 0;
    }
    return -1;
}

/* File-scope dummy x4 so our volatile(...) macro works in both sc() (x0..x3) and sc5() (x0..x4) */
static long x4 = 0;

static long fuzz_sc(long n, long a, long b, long c, long d, long e) {
    (void)e;
    switch (n) {
        case 17: { /* NR_getcwd */
            char *buf = (char *)a;
            size_t cap = (size_t)b;
            size_t l = strlen(g_cwd) + 1;
            if (!buf || cap < l) return -34; /* -ERANGE */
            memcpy(buf, g_cwd, l);
            return (long)l;
        }
        case 48: { /* NR_faccessat */
            const char *p = (const char *)b;
            long mode = c;
            if (!p) return -14; /* -EFAULT */
            if (strcmp(p, "/system/bin/sh") == 0) return g_sys_sh_exists ? 0 : -2;
            int idx = lookup_vfile(p);
            if (idx < 0) return -2; /* -ENOENT */
            if ((mode & 4) && !g_vfiles[idx].readable) return -13; /* -EACCES */
            return 0;
        }
        case 56: { /* NR_openat */
            const char *p = (const char *)b;
            if (!p) return -14;
            int idx = lookup_vfile(p);
            if (idx < 0) return -2;
            if (!g_vfiles[idx].readable) return -13;
            for (int fd = 0; fd < MAX_OPEN_FDS; fd++) {
                if (!g_vfds[fd].in_use) {
                    g_vfds[fd].in_use = 1;
                    g_vfds[fd].vidx = idx;
                    return 100 + fd;
                }
            }
            return -24; /* -EMFILE */
        }
        case 57: { /* NR_close */
            int fd = (int)a - 100;
            if (fd >= 0 && fd < MAX_OPEN_FDS) g_vfds[fd].in_use = 0;
            return 0;
        }
        case 67: { /* NR_pread64 */
            int fd = (int)a - 100;
            char *dst = (char *)b;
            size_t cnt = (size_t)c;
            long off = d;
            if (fd < 0 || fd >= MAX_OPEN_FDS || !g_vfds[fd].in_use) return -9; /* -EBADF */
            if (off < 0) return -22; /* -EINVAL */
            vfile_t *vf = &g_vfiles[g_vfds[fd].vidx];
            if (vf->pread_err) return -vf->pread_err;
            if ((size_t)off >= vf->len) return 0;
            size_t avail = vf->len - (size_t)off;
            size_t take = cnt < avail ? cnt : avail;
            if (take > 0) memcpy(dst, vf->data + (size_t)off, take);
            return (long)take;
        }
        case 78: { /* NR_readlinkat */
            const char *p = (const char *)b;
            char *dst = (char *)c;
            size_t sz = (size_t)d;
            if (!p || !dst) return -14;
            if (strcmp(p, "/proc/self/exe") == 0 && g_self_link[0]) {
                size_t l = strlen(g_self_link);
                size_t take = l < sz ? l : sz;
                if (take > 0) memcpy(dst, g_self_link, take);
                return (long)take;
            }
            return -2;
        }
        case 79: { /* NR_newfstatat */
            const char *p = (const char *)b;
            unsigned char *st = (unsigned char *)c;
            if (!p || !st) return -14;
            if (g_has_static_run && strcmp(p, g_env_static_run) == 0) {
                memset(st, 0, 128);
                unsigned long dev = 7, ino = 777;
                unsigned int mode = 0100755u;
                memcpy(st + 0, &dev, sizeof(dev));
                memcpy(st + 8, &ino, sizeof(ino));
                memcpy(st + 16, &mode, sizeof(mode));
                return 0;
            }
            int idx = lookup_vfile(p);
            if (idx < 0) return -2;
            memset(st, 0, 128);
            unsigned long dev = 7, ino = (unsigned long)(100 + idx);
            unsigned int mode = g_vfiles[idx].mode;
            memcpy(st + 0, &dev, sizeof(dev));
            memcpy(st + 8, &ino, sizeof(ino));
            memcpy(st + 16, &mode, sizeof(mode));
            return 0;
        }
        case 221: { /* NR_execve */
            touch_exec_args((const char *)a, (char *const *)b, (char *const *)c);
            return -g_exec_err;
        }
        case 281: { /* NR_execveat */
            touch_exec_args((const char *)b, (char *const *)c, (char *const *)d);
            return -g_exec_err;
        }
        default:
            return -38; /* -ENOSYS */
    }
}

/* ---- Redirect libc entrypoints & inline svc 0 before including production exec-shim.c ---- */
#define getenv fuzz_getenv
#define dlsym fuzz_dlsym
#define environ fuzz_environ
#define __errno_location fuzz_errno_loc
#define __errno fuzz_errno_loc
#define readlink fuzz_readlink
#define readlinkat fuzz_readlinkat
#define execve fuzz_execve
#define execv fuzz_execv
#define execvp fuzz_execvp
#define execvpe fuzz_execvpe
#define execl fuzz_execl
#define execlp fuzz_execlp
#define execle fuzz_execle
#define fexecve fuzz_fexecve
#define execveat fuzz_execveat
#define posix_spawn fuzz_posix_spawn
#define posix_spawnp fuzz_posix_spawnp
/* Strip AArch64 register bindings (__asm__("xN")) on non-ARM64 hosts while keeping __asm__ volatile(...) intercepted */
#define __asm__(...)
#define volatile(...) (""); x0 = fuzz_sc(x8, x0, x1, x2, x3, x4)

#include "../../android/native/exec-shim.c"

#undef volatile
#undef __asm__
#undef getenv
#undef dlsym
#undef environ
#undef __errno_location
#undef __errno
#undef readlink
#undef readlinkat
#undef execve
#undef execv
#undef execvp
#undef execvpe
#undef execl
#undef execlp
#undef execle
#undef fexecve
#undef execveat
#undef posix_spawn
#undef posix_spawnp

/* ---- Fuzzer byte reader ---- */
typedef struct {
    const uint8_t *p;
    size_t n;
    size_t off;
} cursor_t;

static uint8_t next_u8(cursor_t *c) {
    return c->off < c->n ? c->p[c->off++] : 0;
}

static size_t next_str(cursor_t *c, char *out, size_t cap) {
    if (cap == 0) return 0;
    size_t maxl = next_u8(c);
    if (maxl >= cap) maxl = cap - 1;
    size_t i = 0;
    while (i < maxl && c->off < c->n) {
        uint8_t b = c->p[c->off++];
        if (b == 0) break;
        out[i++] = (char)b;
    }
    out[i] = 0;
    return i;
}

static size_t next_bytes(cursor_t *c, uint8_t *out, size_t cap) {
    uint16_t want = next_u8(c);
    want |= ((uint16_t)(next_u8(c) & 0x03)) << 8;
    if (want > cap) want = (uint16_t)cap;
    size_t avail = c->n - c->off;
    if (want > avail) want = (uint16_t)avail;
    if (want > 0) {
        memcpy(out, c->p + c->off, want);
        c->off += want;
    }
    return want;
}

static void reset_state(void) {
    memset(g_vfds, 0, sizeof(g_vfds));
    memset(g_vfiles, 0, sizeof(g_vfiles));
    g_vfile_count = 0;
    g_fuzz_errno = 0;
    g_allow_exec_loop = 0;
    strcpy(g_cwd, "/data/user/0/ha.chi.neo/files/home/workspace");
    strcpy(g_self_link, "/system/bin/linker64");
    strcpy(g_env_ld, "/data/app/lib/arm64/libldlinux.so");
    strcpy(g_env_static_run, "/data/app/lib/arm64/libccstaticrun.so");
    strcpy(g_env_glibc_lib, "/data/user/0/ha.chi.neo/files/glibc/lib");
    strcpy(g_env_glibc_preload, "/data/app/lib/arm64/libccseccomp.so:/data/app/lib/arm64/libccexecshim.so");
    strcpy(g_env_bionic_preload, "/data/app/lib/arm64/libccexecshimb.so:/data/app/lib/arm64/libtermux-exec.so");
    strcpy(g_env_prefix, "/data/user/0/ha.chi.neo/files/usr");
    strcpy(g_env_path, ":/v:/data/user/0/ha.chi.neo/files/usr/bin:/system/bin:");
    strcpy(g_env_self_b, "/data/user/0/ha.chi.neo/files/usr/bin/bash");
    strcpy(g_env_self_g, "/data/user/0/ha.chi.neo/files/glibc/bin/claude");
    g_has_ld = g_has_bionic_preload = g_has_prefix = g_has_path = g_has_self_b = g_has_self_g = 1;
    g_has_static_run = 0;
    g_sys_sh_exists = 1;
}

/* Helper to build a valid-ish 64-bit ELF with fuzzed PT_INTERP / phoff / phent / phnum */
static size_t synth_elf(cursor_t *c, uint8_t *buf, size_t cap) {
    if (cap < 256) return 0;
    memset(buf, 0, 256);
    buf[0] = 0x7f; buf[1] = 'E'; buf[2] = 'L'; buf[3] = 'F';
    buf[4] = (next_u8(c) & 7) ? 2 : next_u8(c); /* EI_CLASS = ELFCLASS64 most of the time */
    buf[5] = 1; /* ELFDATA2LSB */
    uint16_t etype = (next_u8(c) & 1) ? 2 : 3;  /* ET_EXEC or ET_DYN */
    uint16_t emach = 183;                        /* EM_AARCH64 */
    memcpy(buf + 16, &etype, 2);
    memcpy(buf + 18, &emach, 2);
    uint64_t phoff = (next_u8(c) & 3) ? 64 : ((next_u8(c) & 1) ? (0xffffffffffffffe0ULL + (next_u8(c) & 0x1f)) : ((uint64_t)next_u8(c) << ((next_u8(c) & 7) * 8)));
    uint16_t phent = (next_u8(c) & 3) ? 56 : (uint16_t)(next_u8(c) | ((uint16_t)next_u8(c) << 8));
    uint16_t phnum = (next_u8(c) & 3) ? 2 : (uint16_t)(next_u8(c) | ((uint16_t)next_u8(c) << 8));
    memcpy(buf + 32, &phoff, 8);
    memcpy(buf + 54, &phent, 2);
    memcpy(buf + 56, &phnum, 2);

    uint32_t ptype0 = 1; /* PT_LOAD */
    uint32_t ptype1 = (next_u8(c) & 3) ? 3 : 1; /* PT_INTERP or static 2nd PT_LOAD */
    memcpy(buf + 64, &ptype0, 4);
    memcpy(buf + 64 + 56, &ptype1, 4);

    uint8_t interp_sel = next_u8(c) & 3;
    const char *interp = "/system/bin/linker64";
    char custom_ip[128];
    if (interp_sel == 1) interp = "/data/user/0/ha.chi.neo/files/glibc/lib/ld-linux-aarch64.so.1";
    else if (interp_sel == 2) interp = "/lib/custom-interp";
    else if (interp_sel == 3) {
        next_str(c, custom_ip, sizeof(custom_ip));
        interp = custom_ip;
    }
    uint64_t ioff = 176;
    uint64_t isz = strlen(interp) + 1;
    if ((next_u8(c) & 15) == 0) isz = next_u8(c); /* fuzz boundary sz: 0, 127, 128, 255 */
    if ((next_u8(c) & 15) == 0) ioff = (uint64_t)next_u8(c) * 16;
    memcpy(buf + 64 + 56 + 8, &ioff, 8);
    memcpy(buf + 64 + 56 + 32, &isz, 8);
    size_t copy_len = strlen(interp) + 1;
    if (176 + copy_len > cap) copy_len = cap - 176;
    memcpy(buf + 176, interp, copy_len);
    return 176 + copy_len;
}

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size < 8) return 0;
    reset_state();

    cursor_t c = { data, size, 0 };
    uint8_t mode_flags = next_u8(&c);
    uint8_t env_flags = next_u8(&c);
    uint8_t api_sel = next_u8(&c);
    uint8_t err_sel = next_u8(&c);

    static const int errs[8] = { 2, 7, 8, 13, 20, 26, 40, 22 };
    g_exec_err = errs[err_sel & 7];

    g_has_ld = (env_flags & 1) != 0;
    g_has_bionic_preload = (env_flags & 2) != 0;
    g_has_prefix = (env_flags & 4) != 0;
    g_has_path = (env_flags & 8) != 0;
    g_has_self_b = (env_flags & 16) != 0;
    g_has_self_g = (env_flags & 32) != 0;
    g_sys_sh_exists = (env_flags & 64) != 0;
    if (env_flags & 128) strcpy(g_self_link, "/data/app/lib/arm64/libldlinux.so");
    if (mode_flags & 1) g_env_glibc_lib[0] = 0;
    if (mode_flags & 2) g_env_glibc_preload[0] = 0;
    g_has_static_run = (mode_flags & 32) != 0;

    /* Optionally fuzz PATH, cwd, or oversized env strings to exercise arena/path caps */
    if (mode_flags & 4) next_str(&c, g_env_path, sizeof(g_env_path));
    if (mode_flags & 8) next_str(&c, g_cwd, sizeof(g_cwd));
    if ((mode_flags & 0xc0) == 0xc0) {
        size_t fill = (size_t)next_u8(&c) * 32;
        if (fill > 4800) fill = 4800;
        memset(g_env_bionic_preload, 'A', fill);
        g_env_bionic_preload[fill] = 0;
        size_t pfill = (size_t)next_u8(&c) * 16;
        if (pfill > 4000) pfill = 4000;
        if (pfill > 0) {
            g_env_prefix[0] = '/';
            memset(g_env_prefix + 1, 'p', pfill - 1);
            g_env_prefix[pfill] = 0;
        }
    }

    /* Populate virtual files /v/f0 .. /v/fN */
    int nf = (next_u8(&c) % 6) + 1;
    g_vfile_count = nf;
    for (int i = 0; i < nf; i++) {
        vfile_t *vf = &g_vfiles[i];
        vf->exists = 1;
        uint8_t fkind = next_u8(&c);
        vf->readable = (fkind & 0x80) == 0;
        vf->pread_err = ((fkind & 0x0f) == 0x0f) ? 5 /* EIO */ : 0;
        vf->mode = (fkind & 0x40) ? 0100644u : 0100755u; /* regular file, exec or non-exec */
        if ((fkind & 0x30) == 0x30) vf->mode = 0040755u; /* directory */

        /* Choose canonical path */
        if (i == 0 && (fkind & 0x08)) {
            strcpy(vf->path, "/v/bash");
        } else if (i == 1 && (fkind & 0x08)) {
            strcpy(vf->path, "/v/ld-linux-aarch64.so.1");
        } else {
            vf->path[0] = '/'; vf->path[1] = 'v'; vf->path[2] = '/';
            vf->path[3] = 'f'; vf->path[4] = (char)('0' + i); vf->path[5] = 0;
        }

        uint8_t content_type = fkind & 0x07;
        if (content_type == 0) {
            /* Raw fuzzer bytes (can hit arbitrary ELF, #!, plain script, empty, NULs) */
            vf->len = next_bytes(&c, vf->data, MAX_VFILE_SZ);
        } else if (content_type == 1) {
            /* Structured-mutated ELF */
            vf->len = synth_elf(&c, vf->data, MAX_VFILE_SZ);
        } else if (content_type == 2) {
            /* Chained #! script pointing into /v/f{next} or /usr/bin/f{next} or /bin/f{next} */
            int tgt = (i + 1) % nf;
            const char *pfx = (fkind & 0x10) ? "#!/usr/bin/f" : (fkind & 0x20) ? "#!/bin/f" : "#! /v/f";
            char opt[64];
            next_str(&c, opt, sizeof(opt));
            size_t pl = strlen(pfx);
            memcpy(vf->data, pfx, pl);
            vf->data[pl] = (char)('0' + tgt);
            size_t pos = pl + 1;
            if (opt[0] && pos + 2 + strlen(opt) < MAX_VFILE_SZ) {
                vf->data[pos++] = ' ';
                memcpy(vf->data + pos, opt, strlen(opt));
                pos += strlen(opt);
            }
            vf->data[pos++] = '\n';
            vf->len = pos;
        } else {
            /* #! with raw fuzzed line */
            vf->data[0] = '#'; vf->data[1] = '!';
            size_t body = next_bytes(&c, vf->data + 2, 300);
            vf->len = 2 + body;
        }
    }

    /* Construct target path, argv, envp */
    char path_buf[256];
    uint8_t psel = next_u8(&c) & 7;
    if (psel == 0) strcpy(path_buf, g_vfiles[0].path);
    else if (psel == 1) strcpy(path_buf, "f0"); /* relative PATH lookup */
    else if (psel == 2) strcpy(path_buf, "/proc/self/exe");
    else if (psel == 3) strcpy(path_buf, "/system/bin/sh");
    else if (psel == 4) strcpy(path_buf, g_env_ld);
    else if (psel == 5) strcpy(path_buf, "rel/f0");
    else if (psel == 6) strcpy(path_buf, "/v/bash");
    else next_str(&c, path_buf, sizeof(path_buf));

    char arg_storage[8][64];
    char *argv_arr[9];
    int argc = next_u8(&c) % 8;
    for (int i = 0; i < argc; i++) {
        next_str(&c, arg_storage[i], sizeof(arg_storage[i]));
        argv_arr[i] = arg_storage[i];
    }
    if (argc > 0 && (mode_flags & 16)) {
        /* Test login-shell dash convention */
        strcpy(arg_storage[0], "-bash");
    }
    argv_arr[argc] = NULL;

    char env_storage[6][64];
    char *envp_arr[7];
    int envc = next_u8(&c) % 6;
    for (int i = 0; i < envc; i++) {
        next_str(&c, env_storage[i], sizeof(env_storage[i]));
        envp_arr[i] = env_storage[i];
    }
    envp_arr[envc] = NULL;
    fuzz_environ = envp_arr;

    /* Allow NULL argv/envp on Linux (valid kernel ABI) */
    uint8_t ptr_flags = next_u8(&c);
    char *const *use_argv = (ptr_flags & 1) ? NULL : argv_arr;
    char *const *use_envp = (ptr_flags & 2) ? NULL : envp_arr;

    /* Dispatch to the real exec-shim entrypoints */
    switch (api_sel % 9) {
        case 0:
            (void)fuzz_execve(path_buf, use_argv, use_envp);
            break;
        case 1:
            (void)fuzz_execvpe(path_buf, use_argv, use_envp);
            break;
        case 2:
            (void)fuzz_execvp(path_buf, use_argv);
            break;
        case 3:
            (void)fuzz_execl(path_buf, argc > 0 ? argv_arr[0] : NULL,
                             argc > 1 ? argv_arr[1] : NULL,
                             argc > 2 ? argv_arr[2] : NULL, (char *)NULL);
            break;
        case 4:
            (void)fuzz_execle(path_buf, argc > 0 ? argv_arr[0] : NULL,
                              (char *)NULL, use_envp);
            break;
        case 5: {
            int fd = (int)(int8_t)next_u8(&c);
            (void)fuzz_fexecve(fd, use_argv, use_envp);
            break;
        }
        case 6: {
            int dirfd = (mode_flags & 32) ? -100 : (int)(int8_t)next_u8(&c);
            int flags = (mode_flags & 64) ? 0x1000 : (mode_flags & 128) ? 0x100 : 0;
            (void)fuzz_execveat(dirfd, path_buf, use_argv, use_envp, flags);
            break;
        }
        case 7: {
            char rbuf[256];
            size_t rsz = next_u8(&c);
            (void)fuzz_readlink(path_buf, rbuf, rsz);
            (void)fuzz_readlinkat(-100, path_buf, rbuf, rsz);
            break;
        }
        case 8: {
#ifndef BIONIC
            int pid = 0;
            (void)fuzz_posix_spawn(&pid, path_buf, NULL, NULL, use_argv, use_envp);
            (void)fuzz_posix_spawnp(&pid, path_buf, NULL, NULL, use_argv, use_envp);
#else
            (void)fuzz_execv(path_buf, use_argv);
            (void)fuzz_execlp(path_buf, argc > 0 ? argv_arr[0] : NULL, (char *)NULL);
#endif
            break;
        }
    }
    return 0;
}
