/*
 * libFuzzer + ASan + UBSan harness for android/native/seccomp-enosys-run.c
 * Exercises loader_target, wants_ptrace, detach_name, base_of, ends_with,
 * known-PID table, set_return_enosys, supervise, and CLI argument parsing.
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>

#ifndef PTRACE_GETREGSET
#define PTRACE_GETREGSET 0x4204
#endif
#ifndef PTRACE_SETREGSET
#define PTRACE_SETREGSET 0x4205
#endif
#ifndef PTRACE_GET_SYSCALL_INFO
#define PTRACE_GET_SYSCALL_INFO 0x420e
#endif

/* Matches Linux UAPI ptrace_syscall_info / cc_syscall_info without pulling <linux/ptrace.h> (conflicts with glibc <sys/ptrace.h>). */
struct fuzz_syscall_info {
    uint8_t op;
    uint8_t pad[3];
    uint32_t arch;
    uint64_t instruction_pointer;
    uint64_t stack_pointer;
    uint64_t payload[8];
};

typedef struct {
    const uint8_t *p;
    size_t n;
    size_t off;
} se_cur_t;

static se_cur_t g_cur;
static uint8_t g_cmdline[4200];
static size_t g_cmdline_len = 0;
static char g_exe_link[600];
static char g_env_detach[512];
static char g_env_pidfd[64];
static int g_has_detach = 0;
static int g_has_pidfd = 0;
static int g_wait_steps = 0;
static volatile size_t g_sink = 0;

static uint8_t se_u8(void) {
    return g_cur.off < g_cur.n ? g_cur.p[g_cur.off++] : 0;
}

static size_t se_str(char *out, size_t cap) {
    if (!cap) return 0;
    size_t want = se_u8();
    if (want >= cap) want = cap - 1;
    size_t i = 0;
    while (i < want && g_cur.off < g_cur.n) {
        uint8_t b = g_cur.p[g_cur.off++];
        if (!b) break;
        out[i++] = (char)b;
    }
    out[i] = 0;
    return i;
}

static int fuzz_open(const char *path, int flags, ...) {
    (void)flags;
    if (path && strstr(path, "/cmdline")) return 300;
    errno = ENOENT;
    return -1;
}

static ssize_t fuzz_read(int fd, void *buf, size_t count) {
    if (fd != 300) { errno = EBADF; return -1; }
    size_t take = g_cmdline_len < count ? g_cmdline_len : count;
    if (take > 0) memcpy(buf, g_cmdline, take);
    return (ssize_t)take;
}

static int fuzz_close(int fd) { (void)fd; return 0; }

static ssize_t fuzz_readlink(const char *path, char *buf, size_t sz) {
    if (!path || !strstr(path, "/exe") || !g_exe_link[0]) { errno = ENOENT; return -1; }
    size_t l = strlen(g_exe_link);
    size_t take = l < sz ? l : sz;
    if (take > 0) memcpy(buf, g_exe_link, take);
    return (ssize_t)take;
}

static char *fuzz_getenv(const char *k) {
    if (!k) return NULL;
    if (strcmp(k, "ENOSYS_RUN_DETACH") == 0) return g_has_detach ? g_env_detach : NULL;
    if (strcmp(k, "ENOSYS_RUN_PIDFD") == 0) return g_has_pidfd ? g_env_pidfd : NULL;
    return NULL;
}

static int fuzz_unsetenv(const char *k) {
    if (k && strcmp(k, "ENOSYS_RUN_PIDFD") == 0) g_has_pidfd = 0;
    return 0;
}

static pid_t fuzz_fork(void) { return 5000; }
static pid_t fuzz_getppid(void) { return 1000; }
static int fuzz_prctl(int op, ...) { (void)op; return 0; }
static int fuzz_kill(pid_t pid, int sig) { g_sink += (size_t)(pid ^ sig); return 0; }
static int fuzz_sigaction(int sig, const struct sigaction *act, struct sigaction *old) {
    (void)sig; (void)act; (void)old;
    return 0;
}
static int fuzz_fflush(FILE *f) { (void)f; return 0; }
static int fuzz_execvp(const char *f, char *const a[]) { (void)f; (void)a; errno = ENOENT; return -1; }
static void fuzz_exit(int code) { (void)code; }
static void fuzz_perror(const char *s) { if (s) g_sink += strlen(s); }

static int fuzz_dprintf(int fd, const char *fmt, ...) {
    (void)fd;
    char tmp[128];
    va_list ap;
    va_start(ap, fmt);
    int r = vsnprintf(tmp, sizeof tmp, fmt, ap);
    va_end(ap);
    g_sink += (size_t)(r > 0 ? r : 0);
    return r;
}

static int fuzz_fprintf(FILE *s, const char *fmt, ...) {
    (void)s;
    char tmp[256];
    va_list ap;
    va_start(ap, fmt);
    int r = vsnprintf(tmp, sizeof tmp, fmt, ap);
    va_end(ap);
    g_sink += (size_t)(r > 0 ? r : 0);
    return r;
}

static long fuzz_ptrace(int req, ...) {
    va_list ap;
    va_start(ap, req);
    pid_t pid = va_arg(ap, pid_t);
    void *addr = va_arg(ap, void *);
    void *data = va_arg(ap, void *);
    va_end(ap);
    (void)pid;

    if (req == PTRACE_GETSIGINFO && data) {
        siginfo_t *si = (siginfo_t *)data;
        memset(si, 0, sizeof *si);
        uint8_t b = se_u8();
        si->si_code = (b & 1) ? 1 : (int)(b & 7);
        si->si_errno = (b & 2) ? 0 : (int)(b >> 4);
#ifdef si_arch
        si->si_arch = (b & 4) ? AUDIT_ARCH_AARCH64 : 0x40000028u;
#endif
#ifdef si_syscall
        si->si_syscall = 439;
#endif
        return (b & 8) ? -1 : 0;
    }
    if (req == PTRACE_GET_SYSCALL_INFO && data) {
        struct fuzz_syscall_info *sci = (struct fuzz_syscall_info *)data;
        memset(sci, 0, sizeof *sci);
        uint8_t b = se_u8();
        sci->arch = (b & 1) ? AUDIT_ARCH_AARCH64 : 0x40000028u;
        return (b & 2) ? (long)sizeof(*sci) : -1;
    }
    if (req == PTRACE_GETREGSET && data) {
        struct iovec *iov = (struct iovec *)data;
        uint8_t b = se_u8();
        if (b & 1) { errno = ESRCH; return -1; }
        if (iov->iov_base && iov->iov_len >= 272) {
            memset(iov->iov_base, 0, iov->iov_len);
            if (b & 2) iov->iov_len -= 8; /* short regset */
            if (b & 4) ((unsigned long *)iov->iov_base)[33] = 0x10UL; /* PSR_MODE32_BIT */
        }
        return 0;
    }
    if (req == PTRACE_SETREGSET) {
        return (se_u8() & 7) == 0 ? -1 : 0;
    }
    if (req == PTRACE_CONT) {
        uint8_t b = se_u8();
        if (b == 255) { errno = ESRCH; return -1; }
        return 0;
    }
    (void)addr;
    return 0;
}

static pid_t fuzz_waitpid(pid_t who, int *status, int options) {
    (void)options;
    if (g_wait_steps >= 33) {
        errno = ECHILD;
        return -1;
    }
    if (g_wait_steps++ >= 32 || g_cur.off >= g_cur.n) {
        g_wait_steps = 33;
        if (status) *status = 0; /* WIFEXITED(0) */
        return who > 0 ? who : 5000;
    }
    uint8_t ev = se_u8();
    pid_t pid = (who > 0) ? who : (pid_t)(5000 + (ev & 7));
    if (status) {
        switch ((ev >> 3) & 7) {
            case 0: *status = (SIGTRAP << 8) | 0x7f; break;
            case 1: *status = (4 << 16) | (SIGTRAP << 8) | 0x7f; break; /* PTRACE_EVENT_EXEC */
            case 2: *status = (SIGSYS << 8) | 0x7f; break;
            case 3: *status = (SIGSTOP << 8) | 0x7f; break;
            case 4: *status = (3 << 16) | (SIGTRAP << 8) | 0x7f; break; /* PTRACE_EVENT_CLONE */
            case 5: *status = (ev & 1) ? (2 << 8) : SIGTERM; break;    /* exit or signal */
            case 6: *status = (SIGUSR1 << 8) | 0x7f; break;
            default: *status = 0; break;
        }
    }
    return pid;
}

#define main seccomp_enosys_main
#define open fuzz_open
#define read fuzz_read
#define close fuzz_close
#define readlink fuzz_readlink
#define getenv fuzz_getenv
#define unsetenv fuzz_unsetenv
#define ptrace fuzz_ptrace
#define waitpid fuzz_waitpid
#define fork fuzz_fork
#define getppid fuzz_getppid
#define prctl fuzz_prctl
#define kill fuzz_kill
#define sigaction(a, b, c) fuzz_sigaction((a), (b), (c))
#define fflush fuzz_fflush
#define execvp fuzz_execvp
#define _exit fuzz_exit
#define perror fuzz_perror
#define dprintf fuzz_dprintf
#define fprintf fuzz_fprintf

#include "../../android/native/seccomp-enosys-run.c"

#undef main
#undef open
#undef read
#undef close
#undef readlink
#undef getenv
#undef unsetenv
#undef ptrace
#undef waitpid
#undef fork
#undef getppid
#undef prctl
#undef kill
#undef sigaction
#undef fflush
#undef execvp
#undef _exit
#undef perror
#undef dprintf
#undef fprintf

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size < 8) return 0;

    /* Reset production statics between iterations */
    verbose = 0;
    follow = 0;
    g_leader = 0;
    free(known);
    known = NULL;
    nknown = 0;
    capknown = 0;

    g_cur.p = data;
    g_cur.n = size;
    g_cur.off = 0;
    g_wait_steps = 0;

    uint8_t flags = se_u8();
    g_has_detach = (flags & 1) != 0;
    g_has_pidfd = (flags & 2) != 0;

    if (g_has_detach) se_str(g_env_detach, sizeof g_env_detach);
    else g_env_detach[0] = 0;
    if (g_has_pidfd) se_str(g_env_pidfd, sizeof g_env_pidfd);
    else g_env_pidfd[0] = 0;

    /* 1. Prepare /proc/<pid>/exe and /proc/<pid>/cmdline */
    uint8_t exe_sel = se_u8() & 7;
    if (exe_sel == 0) strcpy(g_exe_link, "/system/bin/linker64");
    else if (exe_sel == 1) strcpy(g_exe_link, "/data/app/lib/arm64/libldlinux.so");
    else if (exe_sel == 2) strcpy(g_exe_link, "/data/user/0/ha.chi.neo/files/glibc/lib/ld-linux-aarch64.so.1");
    else if (exe_sel == 3) strcpy(g_exe_link, "/usr/bin/gdb");
    else if (exe_sel == 4) strcpy(g_exe_link, "/system/bin/linker");
    else if (exe_sel == 5) strcpy(g_exe_link, "/data/app/lib/arm64/libccstaticrun.so");
    else se_str(g_exe_link, sizeof g_exe_link);

    if (flags & 4) {
        /* Test exact boundary lengths near 4095 bytes (no NUL in buffer) */
        size_t fill = (size_t)se_u8() * 16 + 4000;
        if (fill > sizeof g_cmdline) fill = sizeof g_cmdline;
        memset(g_cmdline, 'a', fill);
        if (flags & 8) g_cmdline[10] = 0;
        g_cmdline_len = fill;
    } else {
        uint16_t clen = se_u8() | (((uint16_t)(se_u8() & 3)) << 8);
        if (clen > sizeof g_cmdline) clen = sizeof g_cmdline;
        size_t avail = g_cur.n - g_cur.off;
        if (clen > avail) clen = (uint16_t)avail;
        if (clen) {
            memcpy(g_cmdline, g_cur.p + g_cur.off, clen);
            g_cur.off += clen;
        }
        g_cmdline_len = clen;
    }

    /* 2. Directly fuzz loader_target, static_loader_target, wants_ptrace, detach_name, known table */
    char prog[512];
    (void)loader_target(5000, prog, sizeof prog);
    (void)loader_target(5000, prog, 1); /* tiny cap boundary */
    (void)static_loader_target(5000, prog, sizeof prog);
    (void)static_loader_target(5000, prog, 1);
    (void)wants_ptrace(5000);
    (void)detach_name(base_of(g_exe_link));

    int ops = se_u8() % 80;
    for (int i = 0; i < ops; i++) {
        uint8_t op = se_u8();
        pid_t p = (pid_t)(op & 0x3f);
        if (op & 0x80) add_known(p);
        else if (op & 0x40) del_known(p);
        else g_sink += (size_t)is_known(p);
    }

    /* Reset known before running seccomp_enosys_main */
    free(known);
    known = NULL;
    nknown = 0;
    capknown = 0;

    /* 3. Fuzz CLI parsing & supervise loop */
    char arg_buf[6][64];
    char *argv_arr[7];
    int argc = (se_u8() % 5) + 1;
    strcpy(arg_buf[0], "seccomp-enosys-run");
    argv_arr[0] = arg_buf[0];
    for (int i = 1; i < argc; i++) {
        uint8_t sel = se_u8() & 7;
        if (sel == 0) strcpy(arg_buf[i], "-v");
        else if (sel == 1) strcpy(arg_buf[i], "-f");
        else if (sel == 2) strcpy(arg_buf[i], "-h");
        else if (sel == 3) strcpy(arg_buf[i], "--static-loader");
        else if (sel == 4) strcpy(arg_buf[i], "--");
        else if (sel == 5) strcpy(arg_buf[i], "-");
        else se_str(arg_buf[i], sizeof arg_buf[i]);
        argv_arr[i] = arg_buf[i];
    }
    argv_arr[argc] = NULL;

    (void)seccomp_enosys_main(argc, argv_arr);

    free(known);
    known = NULL;
    nknown = 0;
    capknown = 0;
    return 0;
}
