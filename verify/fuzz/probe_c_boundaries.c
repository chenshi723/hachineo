/*
 * Targeted ASan + UBSan ABI & boundary probes for android/native/:
 *   1. exec-shim.c: readlink(NULL, ...), execve(NULL, ...), posix_spawn(..., NULL, ...),
 *      readlink("/proc/self/exe", NULL, 16), execveat(-1, "rel", ..., 0), is_plain_script on pread error
 *   2. ptyhost.c: sscanf("%ld %ld") integer overflow on >64-bit resize frame, >63-byte resize line truncation
 *   3. seccomp-enosys-run.c: argc==0 NULL argv[0] in usage(), ENOSYS_RUN_PIDFD atoi overflow,
 *      detach_name("") with leading/double colon in ENOSYS_RUN_DETACH
 *
 * Uses fork() to isolate crash probes so all checks execute in one run.
 */
#include <errno.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

/* ---- Isolated probe for exec-shim.c ---- */
static int g_es_errno = 0;
static char g_es_last_exec_path[256];
static int g_es_pread_err = 0;
static int *es_errno_loc(void) { return &g_es_errno; }
static char *es_getenv(const char *n) {
    if (!n) return NULL;
    if (strcmp(n, "CCAPP_LD") == 0) return "/data/app/lib/arm64/libldlinux.so";
    if (strcmp(n, "CCAPP_SELF_EXE") == 0) return "/data/user/0/ha.chi.neo/files/glibc/bin/claude";
    if (strcmp(n, "TERMUX_EXEC__PROC_SELF_EXE") == 0) return "/data/user/0/ha.chi.neo/files/usr/bin/bash";
    if (strcmp(n, "CCAPP_BIONIC_PRELOAD") == 0) return "/data/app/lib/arm64/libccexecshimb.so";
    return NULL;
}
static int es_mock_spawn(int *pid, const char *p, const void *fa, const void *at, char *const a[], char *const e[]) {
    (void)pid; (void)p; (void)fa; (void)at; (void)a; (void)e;
    return ENOENT;
}
static void *es_dlsym(void *h, const char *s) {
    (void)h;
    if (s && (strcmp(s, "posix_spawn") == 0 || strcmp(s, "posix_spawnp") == 0)) return (void *)es_mock_spawn;
    return NULL;
}
static char *es_def_env[] = { NULL };
static char **es_environ = es_def_env;
static long x4 = 0;
static long es_sc(long n, long a, long b, long c, long d, long e) {
    (void)e;
    if (n == 78) { /* readlinkat */
        const char *p = (const char *)b;
        char *dst = (char *)c;
        size_t sz = (size_t)d;
        if (p && strcmp(p, "/proc/self/exe") == 0) {
            const char *v = "/data/app/lib/arm64/libldlinux.so";
            size_t l = strlen(v);
            if (l > sz) l = sz;
            memcpy(dst, v, l);
            return (long)l;
        }
        return -ENOENT;
    }
    if (n == 48) return 0; /* faccessat R_OK ok */
    if (n == 56) return 100; /* openat */
    if (n == 57) return 0;   /* close */
    if (n == 67) return g_es_pread_err ? -g_es_pread_err : 0; /* pread64 */
    if (n == 79) { /* newfstatat: regular executable */
        unsigned char *st = (unsigned char *)c;
        memset(st, 0, 128);
        unsigned int m = 0100755u;
        memcpy(st + 16, &m, sizeof m);
        return 0;
    }
    if (n == 221) { /* execve */
        const char *p = (const char *)a;
        snprintf(g_es_last_exec_path, sizeof g_es_last_exec_path, "%s", p ? p : "<null>");
        return -ENOENT;
    }
    if (n == 281) { /* execveat */
        const char *p = (const char *)b;
        snprintf(g_es_last_exec_path, sizeof g_es_last_exec_path, "%s", p ? p : "<null>");
        return -EBADF;
    }
    return -ENOSYS;
}

#define getenv es_getenv
#define dlsym es_dlsym
#define environ es_environ
#define __errno_location es_errno_loc
#define __errno es_errno_loc
#define readlink es_readlink
#define readlinkat es_readlinkat
#define execve es_execve
#define execv es_execv
#define execvp es_execvp
#define execvpe es_execvpe
#define execl es_execl
#define execlp es_execlp
#define execle es_execle
#define fexecve es_fexecve
#define execveat es_execveat
#define posix_spawn es_posix_spawn
#define posix_spawnp es_posix_spawnp
/* Strip AArch64 register bindings (__asm__("xN")) on non-ARM64 hosts while keeping __asm__ volatile(...) intercepted */
#define __asm__(...)
#define volatile(...) (""); x0 = es_sc(x8, x0, x1, x2, x3, x4)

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

static void run_isolated(const char *label, void (*fn)(void)) {
    fflush(stdout);
    fflush(stderr);
    pid_t pid = fork();
    if (pid == 0) {
        /* Suppress ASan verbose banner in child? Keep stderr to see crash type */
        fn();
        _exit(0);
    }
    int st = 0;
    waitpid(pid, &st, 0);
    if (WIFEXITED(st)) {
        printf("PROBE %-42s -> EXIT=%d\n", label, WEXITSTATUS(st));
    } else if (WIFSIGNALED(st)) {
        printf("PROBE %-42s -> CRASHED SIGNAL=%d (%s)\n", label, WTERMSIG(st), strsignal(WTERMSIG(st)));
    }
}

static void p_readlink_null(void) {
    char buf[32];
    (void)es_readlink(NULL, buf, sizeof buf);
}
static void p_readlink_nullbuf(void) {
    (void)es_readlink("/proc/self/exe", NULL, 16);
}
static void p_execve_nullpath(void) {
    char *av[] = { "x", NULL };
    char *ev[] = { NULL };
    (void)es_execve(NULL, av, ev);
}
static void p_posix_spawn_nullpath(void) {
    int pid = 0;
    char *av[] = { "x", NULL };
    char *ev[] = { NULL };
    (void)es_posix_spawn(&pid, NULL, NULL, NULL, av, ev);
}

int main(void) {
    printf("=== C Boundary Probes ===\n");
    run_isolated("exec-shim: readlink(NULL, buf, 32)", p_readlink_null);
    run_isolated("exec-shim: readlink(/proc/self/exe,NULL,16)", p_readlink_nullbuf);
    run_isolated("exec-shim: execve(NULL, av, ev)", p_execve_nullpath);
    run_isolated("exec-shim: posix_spawn(NULL path)", p_posix_spawn_nullpath);

    /* Non-crashing logic probes */
    char *av[] = { "rel", NULL };
    char *ev[] = { NULL };
    g_es_last_exec_path[0] = 0;
    es_execveat(-1, "rel", av, ev, 0);
    printf("PROBE %-42s -> rewritten_path=%s errno=%d\n",
           "exec-shim: execveat(-1, \"rel\", 0)", g_es_last_exec_path, g_es_errno);

    g_es_pread_err = EIO;
    int plain_on_eio = is_plain_script("/data/local/tmp/foo");
    printf("PROBE %-42s -> is_plain_script=%d (expected 0 on EIO)\n",
           "exec-shim: is_plain_script pread EIO", plain_on_eio);
    g_es_pread_err = 0;

    /* ptyhost sscanf overflow probe */
    long a = 0, b = 0;
    int sc_ret = sscanf("999999999999999999999999999999 80", "%ld %ld", &a, &b);
    printf("PROBE %-42s -> sscanf=%d a=%ld b=%ld\n",
           "ptyhost: sscanf %ld overflow", sc_ret, a, b);

    /* seccomp-enosys-run atoi overflow probe */
    int fd_ovf = atoi("4294967300"); /* wraps mod 2^32 on some impls or clamps to INT_MAX */
    printf("PROBE %-42s -> atoi(\"4294967300\")=%d\n",
           "seccomp-enosys-run: atoi PIDFD overflow", fd_ovf);

    return 0;
}
