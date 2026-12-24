/*
 * libFuzzer + ASan + UBSan harness for android/native/loader-run.c
 * Includes production loader-run.c directly with in-memory VFS & syscall mocks.
 */
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

/* ---- Virtual filesystem & mock environment ---- */
#define LR_MAX_VFILES 8
#define LR_MAX_VFILE_SZ 1024
#define LR_MAX_FDS 16
#define LR_MAX_ENV 16

typedef struct {
    char path[256];
    char link_target[256];
    uint8_t data[LR_MAX_VFILE_SZ];
    size_t len;
    mode_t mode;
    dev_t dev;
    ino_t ino;
    int exists;
    int is_symlink;
    int readable;
    int pread_err;
} lr_vfile_t;

static lr_vfile_t g_vfiles[LR_MAX_VFILES];
static int g_vfile_count = 0;

typedef struct {
    int in_use;
    int vidx;
} lr_vfd_t;

static lr_vfd_t g_vfds[LR_MAX_FDS];

typedef struct {
    char key[64];
    char val[512];
    int set;
} lr_env_t;

static lr_env_t g_envs[LR_MAX_ENV];
static int g_exec_err = ENOEXEC;
static volatile size_t g_sink = 0;

static void lr_setenv_raw(const char *k, const char *v) {
    if (!k) return;
    for (int i = 0; i < LR_MAX_ENV; i++) {
        if (g_envs[i].set && strcmp(g_envs[i].key, k) == 0) {
            if (!v) { g_envs[i].set = 0; return; }
            snprintf(g_envs[i].val, sizeof g_envs[i].val, "%s", v);
            return;
        }
    }
    if (!v) return;
    for (int i = 0; i < LR_MAX_ENV; i++) {
        if (!g_envs[i].set) {
            snprintf(g_envs[i].key, sizeof g_envs[i].key, "%s", k);
            snprintf(g_envs[i].val, sizeof g_envs[i].val, "%s", v);
            g_envs[i].set = 1;
            return;
        }
    }
}

static char *fuzz_getenv(const char *k) {
    if (!k) return NULL;
    for (int i = 0; i < LR_MAX_ENV; i++) {
        if (g_envs[i].set && strcmp(g_envs[i].key, k) == 0) return g_envs[i].val;
    }
    return NULL;
}

static int fuzz_setenv(const char *k, const char *v, int overwrite) {
    if (!k || !*k || strchr(k, '=')) { errno = EINVAL; return -1; }
    if (!overwrite && fuzz_getenv(k)) return 0;
    lr_setenv_raw(k, v ? v : "");
    return 0;
}

static int fuzz_unsetenv(const char *k) {
    if (!k || !*k || strchr(k, '=')) { errno = EINVAL; return -1; }
    lr_setenv_raw(k, NULL);
    return 0;
}

static int lr_lookup(const char *path) {
    if (!path || !*path) return -1;
    for (int i = 0; i < g_vfile_count; i++) {
        if (g_vfiles[i].exists && strcmp(g_vfiles[i].path, path) == 0) return i;
    }
    const char *sl = strrchr(path, '/');
    const char *bn = sl ? sl + 1 : path;
    if (bn[0] == 'f' && bn[1] >= '0' && bn[1] <= '7' && bn[2] == '\0') {
        int idx = bn[1] - '0';
        if (idx < g_vfile_count && g_vfiles[idx].exists) return idx;
    }
    if (strcmp(bn, "bash") == 0 && g_vfile_count > 0 && g_vfiles[0].exists) return 0;
    if (strcmp(bn, "sh") == 0 && g_vfile_count > 1 && g_vfiles[1].exists) return 1;
    return -1;
}

static int fuzz_open(const char *path, int flags, ...) {
    (void)flags;
    int idx = lr_lookup(path);
    if (idx < 0) { errno = ENOENT; return -1; }
    if (!g_vfiles[idx].readable) { errno = EACCES; return -1; }
    for (int i = 0; i < LR_MAX_FDS; i++) {
        if (!g_vfds[i].in_use) {
            g_vfds[i].in_use = 1;
            g_vfds[i].vidx = idx;
            return 200 + i;
        }
    }
    errno = EMFILE;
    return -1;
}

static ssize_t fuzz_pread(int fd, void *buf, size_t count, off_t off) {
    int slot = fd - 200;
    if (slot < 0 || slot >= LR_MAX_FDS || !g_vfds[slot].in_use) { errno = EBADF; return -1; }
    if (off < 0) { errno = EINVAL; return -1; }
    lr_vfile_t *vf = &g_vfiles[g_vfds[slot].vidx];
    if (vf->pread_err) { errno = vf->pread_err; return -1; }
    if ((size_t)off >= vf->len) return 0;
    size_t avail = vf->len - (size_t)off;
    size_t take = count < avail ? count : avail;
    if (take > 0) memcpy(buf, vf->data + (size_t)off, take);
    return (ssize_t)take;
}

static int fuzz_close(int fd) {
    int slot = fd - 200;
    if (slot >= 0 && slot < LR_MAX_FDS) g_vfds[slot].in_use = 0;
    return 0;
}

static void fill_stat(const lr_vfile_t *vf, struct stat *st, int as_lstat) {
    memset(st, 0, sizeof *st);
    st->st_dev = vf->dev;
    st->st_ino = vf->ino;
    st->st_mode = (as_lstat && vf->is_symlink) ? (S_IFLNK | 0777) : vf->mode;
    st->st_size = (off_t)vf->len;
}

static int fuzz_stat(const char *path, struct stat *st) {
    if (!path || !st) { errno = EFAULT; return -1; }
    if (strcmp(path, "/proc/self/exe") == 0) {
        memset(st, 0, sizeof *st);
        st->st_dev = 99;
        st->st_ino = 9999;
        st->st_mode = S_IFREG | 0755;
        return 0;
    }
    int idx = lr_lookup(path);
    if (idx < 0) { errno = ENOENT; return -1; }
    fill_stat(&g_vfiles[idx], st, 0);
    return 0;
}

static int fuzz_lstat(const char *path, struct stat *st) {
    if (!path || !st) { errno = EFAULT; return -1; }
    int idx = lr_lookup(path);
    if (idx < 0) { errno = ENOENT; return -1; }
    fill_stat(&g_vfiles[idx], st, 1);
    return 0;
}

static int fuzz_fstat(int fd, struct stat *st) {
    int slot = fd - 200;
    if (slot < 0 || slot >= LR_MAX_FDS || !g_vfds[slot].in_use || !st) { errno = EBADF; return -1; }
    fill_stat(&g_vfiles[g_vfds[slot].vidx], st, 0);
    return 0;
}

static ssize_t fuzz_readlink(const char *path, char *buf, size_t sz) {
    int idx = lr_lookup(path);
    if (idx < 0 || !g_vfiles[idx].is_symlink) { errno = EINVAL; return -1; }
    size_t l = strlen(g_vfiles[idx].link_target);
    size_t take = l < sz ? l : sz;
    if (take > 0) memcpy(buf, g_vfiles[idx].link_target, take);
    return (ssize_t)take;
}

static int fuzz_execv(const char *path, char *const argv[]) {
    size_t acc = 0;
    if (path) acc += strlen(path);
    if (argv) {
        for (int i = 0; i < 512 && argv[i]; i++) acc += strlen(argv[i]);
    }
    g_sink += acc;
    errno = g_exec_err;
    return -1;
}

static int fuzz_fprintf(FILE *stream, const char *fmt, ...) {
    (void)stream;
    char tmp[256];
    va_list ap;
    va_start(ap, fmt);
    int r = vsnprintf(tmp, sizeof tmp, fmt, ap);
    va_end(ap);
    g_sink += (size_t)(r > 0 ? r : 0);
    return r;
}

#define main loader_run_main
#define open fuzz_open
#define pread fuzz_pread
#define close fuzz_close
#define stat(p, s) fuzz_stat((p), (s))
#define lstat(p, s) fuzz_lstat((p), (s))
#define fstat(f, s) fuzz_fstat((f), (s))
#define readlink fuzz_readlink
#define execv fuzz_execv
#define getenv fuzz_getenv
#define setenv fuzz_setenv
#define unsetenv fuzz_unsetenv
#define fprintf fuzz_fprintf

#include "../../android/native/loader-run.c"

#undef main
#undef open
#undef pread
#undef close
#undef stat
#undef lstat
#undef fstat
#undef readlink
#undef execv
#undef getenv
#undef setenv
#undef unsetenv
#undef fprintf

typedef struct {
    const uint8_t *p;
    size_t n;
    size_t off;
} lr_cur_t;

static uint8_t u8(lr_cur_t *c) { return c->off < c->n ? c->p[c->off++] : 0; }

static size_t rstr(lr_cur_t *c, char *out, size_t cap) {
    if (!cap) return 0;
    size_t want = u8(c);
    if (want >= cap) want = cap - 1;
    size_t i = 0;
    while (i < want && c->off < c->n) {
        uint8_t b = c->p[c->off++];
        if (!b) break;
        out[i++] = (char)b;
    }
    out[i] = 0;
    return i;
}

static size_t rbytes(lr_cur_t *c, uint8_t *out, size_t cap) {
    uint16_t want = u8(c) | (((uint16_t)(u8(c) & 3)) << 8);
    if (want > cap) want = (uint16_t)cap;
    size_t avail = c->n - c->off;
    if (want > avail) want = (uint16_t)avail;
    if (want) { memcpy(out, c->p + c->off, want); c->off += want; }
    return want;
}

static size_t synth_elf(lr_cur_t *c, uint8_t *buf, size_t cap) {
    if (cap < 256) return 0;
    memset(buf, 0, 256);
    buf[0] = 0x7f; buf[1] = 'E'; buf[2] = 'L'; buf[3] = 'F';
    buf[4] = (u8(c) & 7) ? 2 : u8(c);
    buf[5] = 1;
    uint16_t etype = (u8(c) & 1) ? 2 : 3;
    uint16_t emach = 183;
    memcpy(buf + 16, &etype, 2);
    memcpy(buf + 18, &emach, 2);
    uint64_t phoff = (u8(c) & 3) ? 64 : ((u8(c) & 1) ? (0xffffffffffffffe0ULL + (u8(c) & 0x1f)) : ((uint64_t)u8(c) << ((u8(c) & 7) * 8)));
    uint16_t phent = (u8(c) & 3) ? 56 : (uint16_t)(u8(c) | ((uint16_t)u8(c) << 8));
    uint16_t phnum = (u8(c) & 3) ? 2 : (uint16_t)(u8(c) | ((uint16_t)u8(c) << 8));
    memcpy(buf + 32, &phoff, 8);
    memcpy(buf + 54, &phent, 2);
    memcpy(buf + 56, &phnum, 2);
    uint32_t pt0 = 1, pt1 = (u8(c) & 3) ? 3 : 1;
    memcpy(buf + 64, &pt0, 4);
    memcpy(buf + 64 + 56, &pt1, 4);
    uint8_t sel = u8(c) & 3;
    const char *interp = "/system/bin/linker64";
    char custom[128];
    if (sel == 1) interp = "/data/user/0/ha.chi.neo/files/glibc/lib/ld-linux-aarch64.so.1";
    else if (sel == 2) interp = "/lib/other";
    else if (sel == 3) { rstr(c, custom, sizeof custom); interp = custom; }
    uint64_t ioff = (u8(c) & 15) == 0 ? (uint64_t)u8(c) * 16 : 176;
    uint64_t isz = (u8(c) & 15) == 0 ? (uint64_t)u8(c) : strlen(interp) + 1;
    memcpy(buf + 64 + 56 + 8, &ioff, 8);
    memcpy(buf + 64 + 56 + 32, &isz, 8);
    size_t clen = strlen(interp) + 1;
    if (176 + clen > cap) clen = cap - 176;
    memcpy(buf + 176, interp, clen);
    return 176 + clen;
}

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size < 8) return 0;
    memset(g_vfiles, 0, sizeof g_vfiles);
    memset(g_vfds, 0, sizeof g_vfds);
    memset(g_envs, 0, sizeof g_envs);
    g_vfile_count = 0;

    lr_cur_t c = { data, size, 0 };
    uint8_t flags = u8(&c);
    uint8_t envf = u8(&c);
    uint8_t errsel = u8(&c);
    static const int errs[4] = { ENOEXEC, EACCES, ENOENT, E2BIG };
    g_exec_err = errs[errsel & 3];

    /* 1. Directly fuzz strip_loader_bin_from_path & path_eq_norm */
    char raw_path[300], lb[128];
    rstr(&c, raw_path, sizeof raw_path);
    rstr(&c, lb, sizeof lb);
    char *stripped = strip_loader_bin_from_path(raw_path, lb);
    if (stripped) {
        g_sink += strlen(stripped);
        free(stripped);
    }
    (void)path_eq_norm(raw_path, strlen(raw_path), lb);

    /* 2. Configure mock environment for loader_run_main */
    if (envf & 1) lr_setenv_raw("CCAPP_LD", "/data/app/lib/arm64/libldlinux.so");
    if (envf & 2) lr_setenv_raw("CCAPP_EXEC", "loader");
    if (envf & 4) lr_setenv_raw("CCAPP_BIONIC_PRELOAD", "/data/app/lib/arm64/libccexecshimb.so");
    if (envf & 8) lr_setenv_raw("CCAPP_GLIBC_LIB", "/data/user/0/ha.chi.neo/files/glibc/lib");
    if (envf & 16) lr_setenv_raw("CCAPP_GLIBC_PRELOAD", "/data/app/lib/arm64/libccseccomp.so");
    if (envf & 32) lr_setenv_raw("PREFIX", "/data/user/0/ha.chi.neo/files/usr");
    if (envf & 64) lr_setenv_raw("CCAPP_SHELL", "/v/bash");
    if (envf & 128) lr_setenv_raw("CCAPP_LOADER_BIN", lb[0] ? lb : "/files/loader-bin");
    if (flags & 16) lr_setenv_raw("CCAPP_STATIC_RUN", "/data/app/lib/arm64/libccstaticrun.so");

    if (flags & 1) {
        lr_setenv_raw("PATH", raw_path);
    } else {
        lr_setenv_raw("PATH", "/files/loader-bin::/v:/system/bin:");
    }
    if (flags & 2) lr_setenv_raw("SHELL", "/files/libccrun.so");

    /* 3. Populate virtual files */
    int nf = (u8(&c) % 6) + 1;
    g_vfile_count = nf;
    for (int i = 0; i < nf; i++) {
        lr_vfile_t *vf = &g_vfiles[i];
        vf->exists = 1;
        uint8_t fk = u8(&c);
        vf->readable = (fk & 0x80) == 0;
        vf->pread_err = ((fk & 0x0f) == 0x0f) ? EIO : 0;
        vf->mode = (fk & 0x40) ? (S_IFREG | 0644) : (S_IFREG | 0755);
        if ((fk & 0x30) == 0x30) vf->mode = S_IFDIR | 0755;
        vf->dev = (fk & 0x20) ? 99 : 1;
        vf->ino = (fk & 0x20) ? 9999 : (ino_t)(100 + i);
        vf->is_symlink = (fk & 0x10) != 0;
        if (vf->is_symlink) {
            if (fk & 0x08) strcpy(vf->link_target, "/data/app/lib/arm64/libccrun.so");
            else rstr(&c, vf->link_target, sizeof vf->link_target);
        }
        if (i == 0 && (fk & 0x08)) strcpy(vf->path, "/v/bash");
        else if (i == 1 && (fk & 0x08)) strcpy(vf->path, "/v/ld-linux-aarch64.so.1");
        else snprintf(vf->path, sizeof vf->path, "/v/f%d", i);

        uint8_t ctype = fk & 3;
        if (ctype == 0) {
            vf->len = rbytes(&c, vf->data, LR_MAX_VFILE_SZ);
        } else if (ctype == 1) {
            vf->len = synth_elf(&c, vf->data, LR_MAX_VFILE_SZ);
        } else if (ctype == 2) {
            int tgt = (i + 1) % nf;
            const char *pfx = (fk & 0x04) ? "#!/usr/bin/f" : (fk & 0x08) ? "#!/bin/f" : "#! /v/f";
            char opt[64];
            rstr(&c, opt, sizeof opt);
            int w = snprintf((char *)vf->data, LR_MAX_VFILE_SZ, "%s%d%s%s\n", pfx, tgt, opt[0] ? " " : "", opt);
            vf->len = w > 0 ? (size_t)w : 0;
        } else {
            vf->data[0] = '#'; vf->data[1] = '!';
            vf->len = 2 + rbytes(&c, vf->data + 2, 540);
        }
    }

    /* 4. Build fuzzed argv and invoke loader_run_main */
    char arg_buf[6][128];
    char *argv_arr[7];
    int argc = (u8(&c) % 6) + 1;
    uint8_t a0sel = u8(&c) & 7;
    if (a0sel == 0) strcpy(arg_buf[0], "/files/loader-bin/f0");
    else if (a0sel == 1) strcpy(arg_buf[0], "-bash");
    else if (a0sel == 2) strcpy(arg_buf[0], "loader-bin/libccrun.so");
    else if (a0sel == 3) strcpy(arg_buf[0], "/files/loader-bin/-sh");
    else if (a0sel == 4) strcpy(arg_buf[0], "-");
    else rstr(&c, arg_buf[0], sizeof arg_buf[0]);
    argv_arr[0] = arg_buf[0];
    for (int i = 1; i < argc; i++) {
        if (i == 1 && (flags & 4)) strcpy(arg_buf[i], "-l");
        else if (i == 1 && (flags & 8)) strcpy(arg_buf[i], "--login");
        else rstr(&c, arg_buf[i], sizeof arg_buf[i]);
        argv_arr[i] = arg_buf[i];
    }
    argv_arr[argc] = NULL;

    (void)loader_run_main(argc, argv_arr);
    return 0;
}
