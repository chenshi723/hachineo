/*
 * libFuzzer + ASan + UBSan harness for android/native/ptyhost.c
 * Exercises parse_dim, clamp_dim, setsize, the txbuf[65536] ring/shift loop,
 * and fd 3 resize frame parsing (line[64] + sscanf) with mocked syscalls.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

typedef struct {
    const uint8_t *p;
    size_t n;
    size_t off;
} ph_cur_t;

static ph_cur_t g_cur;
static int g_steps = 0;
static int g_max_steps = 48;
static int g_child_status = 0;
static int g_has_ctl = 1;
static int g_has_in = 1;
static volatile size_t g_sink = 0;

static uint8_t ph_u8(void) {
    return g_cur.off < g_cur.n ? g_cur.p[g_cur.off++] : 0;
}

static int fuzz_posix_openpt(int flags) { (void)flags; return 10; }
static int fuzz_grantpt(int fd) { (void)fd; return 0; }
static int fuzz_unlockpt(int fd) { (void)fd; return 0; }
static int fuzz_ptsname_r(int fd, char *buf, size_t sz) {
    (void)fd;
    if (sz < 12) return ERANGE;
    strcpy(buf, "/dev/pts/99");
    return 0;
}
static pid_t fuzz_fork(void) { return 4242; }
static int fuzz_setsid(void) { return 4242; }
static int fuzz_dup2(int a, int b) { (void)a; return b; }
static int fuzz_open(const char *p, int f, ...) { (void)p; (void)f; return 11; }
static int fuzz_close(int fd) { (void)fd; return 0; }
static int fuzz_execvp(const char *f, char *const a[]) { (void)f; (void)a; errno = ENOENT; return -1; }
static void fuzz_exit(int code) { (void)code; }
static int fuzz_usleep(useconds_t usec) { (void)usec; return 0; }
static void (*fuzz_signal(int sig, void (*h)(int)))(int) { (void)sig; return h; }
static int fuzz_kill(pid_t pid, int sig) { g_sink += (size_t)(pid ^ sig); return 0; }
static void fuzz_perror(const char *s) { if (s) g_sink += strlen(s); }

static int fuzz_fprintf(FILE *stream, const char *fmt, ...) {
    (void)stream;
    char tmp[128];
    va_list ap;
    va_start(ap, fmt);
    int r = vsnprintf(tmp, sizeof tmp, fmt, ap);
    va_end(ap);
    g_sink += (size_t)(r > 0 ? r : 0);
    return r;
}

static int fuzz_fcntl(int fd, int cmd, ...) {
    if (cmd == F_GETFD) {
        if (fd == 0) return g_has_in ? 0 : -1;
        if (fd == 3) return g_has_ctl ? 0 : -1;
        return 0;
    }
    if (cmd == F_GETFL) return 0;
    if (cmd == F_SETFL) return 0;
    if (cmd == F_DUPFD_CLOEXEC) return 10;
    return 0;
}

static int fuzz_ioctl(int fd, unsigned long req, ...) {
    (void)fd;
    if (req == TIOCSWINSZ) {
        va_list ap;
        va_start(ap, req);
        struct winsize *ws = va_arg(ap, struct winsize *);
        va_end(ap);
        if (ws) g_sink += ws->ws_row + ws->ws_col;
    }
    return 0;
}

static pid_t fuzz_waitpid(pid_t pid, int *status, int options) {
    (void)options;
    if (status) *status = g_child_status;
    return pid;
}

static int fuzz_poll(struct pollfd *fds, nfds_t nfds, int timeout) {
    (void)timeout;
    if (g_steps++ >= g_max_steps || g_cur.off >= g_cur.n) {
        /* Trigger clean exit via pty POLLHUP */
        for (nfds_t i = 0; i < nfds; i++) fds[i].revents = 0;
        if (nfds > 0) fds[0].revents = POLLHUP;
        return 1;
    }
    uint8_t ev = ph_u8();
    if ((ev & 0x3f) == 0x3f) { errno = EINTR; return -1; }
    int ready = 0;
    for (nfds_t i = 0; i < nfds; i++) {
        fds[i].revents = 0;
        if (fds[i].fd == 10) {
            if ((fds[i].events & POLLOUT) && (ev & 1)) fds[i].revents |= POLLOUT;
            if (ev & 2) fds[i].revents |= POLLIN;
        } else if (fds[i].fd == 0) {
            if (ev & 4) fds[i].revents |= POLLIN;
        } else if (fds[i].fd == 3) {
            if (ev & 8) fds[i].revents |= POLLIN;
        }
        if (fds[i].revents) ready++;
    }
    if (!ready && nfds > 0) {
        /* Default to ctl if present, else pty */
        fds[nfds - 1].revents = POLLIN;
        ready = 1;
    }
    return ready;
}

static ssize_t fuzz_read(int fd, void *buf, size_t count) {
    if (count == 0) return 0;
    if (g_cur.off >= g_cur.n) {
        if (fd == 10) { errno = EIO; return -1; }
        return 0;
    }
    uint8_t mode = ph_u8();
    if (mode == 255) { errno = EINTR; return -1; }
    if (mode == 254) { errno = EAGAIN; return -1; }
    if (mode == 253) {
        if (fd == 10) { errno = EIO; return -1; }
        return 0; /* EOF on stdin or ctl */
    }
    size_t want;
    if (fd == 0 && (mode & 0x80)) {
        /* Large fill to stress txbuf[65536] compaction & full condition */
        want = count < 16384 ? count : 16384;
        memset(buf, (int)(mode & 0x7f), want);
        return (ssize_t)want;
    }
    want = (size_t)(mode & 0x7f) + 1;
    if (want > count) want = count;
    size_t avail = g_cur.n - g_cur.off;
    if (want > avail) want = avail;
    if (want > 0) {
        memcpy(buf, g_cur.p + g_cur.off, want);
        g_cur.off += want;
    }
    return (ssize_t)want;
}

static ssize_t fuzz_write(int fd, const void *buf, size_t count) {
    if (count == 0) return 0;
    const uint8_t *b = (const uint8_t *)buf;
    /* Touch first and last byte to let ASan catch any OOB */
    g_sink += b[0] + b[count - 1];
    if (g_cur.off >= g_cur.n) return (ssize_t)count;
    uint8_t mode = ph_u8();
    if (fd == 10) {
        if ((mode & 7) == 0) { errno = EAGAIN; return -1; }
        if ((mode & 7) == 1) { errno = EINTR; return -1; }
        if ((mode & 7) == 2) { errno = EIO; return -1; }
        /* Partial write */
        size_t take = (size_t)((mode >> 3) + 1);
        if (take > count) take = count;
        return (ssize_t)take;
    }
    if ((mode & 15) == 1) { errno = EINTR; return -1; }
    if ((mode & 15) == 2) { errno = EPIPE; return -1; }
    return (ssize_t)count;
}

#define main ptyhost_main
#define posix_openpt fuzz_posix_openpt
#define grantpt fuzz_grantpt
#define unlockpt fuzz_unlockpt
#define ptsname_r fuzz_ptsname_r
#define fork fuzz_fork
#define setsid fuzz_setsid
#define dup2 fuzz_dup2
#define open fuzz_open
#define close fuzz_close
#define execvp fuzz_execvp
#define _exit fuzz_exit
#define usleep fuzz_usleep
#define signal fuzz_signal
#define kill fuzz_kill
#define perror fuzz_perror
#define fprintf fuzz_fprintf
#define fcntl fuzz_fcntl
#define ioctl fuzz_ioctl
#define waitpid fuzz_waitpid
#define poll fuzz_poll
#define read fuzz_read
#define write fuzz_write

#include "../../android/native/ptyhost.c"

#undef main
#undef posix_openpt
#undef grantpt
#undef unlockpt
#undef ptsname_r
#undef fork
#undef setsid
#undef dup2
#undef open
#undef close
#undef execvp
#undef _exit
#undef usleep
#undef signal
#undef kill
#undef perror
#undef fprintf
#undef fcntl
#undef ioctl
#undef waitpid
#undef poll
#undef read
#undef write

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size < 4) return 0;
    g_cur.p = data;
    g_cur.n = size;
    g_cur.off = 0;
    g_steps = 0;

    uint8_t cfg = ph_u8();
    g_has_in = (cfg & 1) != 0;
    g_has_ctl = (cfg & 2) != 0;
    g_child_status = (cfg & 4) ? (0 << 8) : (15);

    /* Read fuzzed rows & cols strings */
    char rows_s[64], cols_s[64];
    size_t rl = ph_u8() & 63;
    size_t i = 0;
    while (i < rl && g_cur.off < g_cur.n) {
        uint8_t b = g_cur.p[g_cur.off++];
        if (!b) break;
        rows_s[i++] = (char)b;
    }
    rows_s[i] = 0;

    size_t cl = ph_u8() & 63;
    i = 0;
    while (i < cl && g_cur.off < g_cur.n) {
        uint8_t b = g_cur.p[g_cur.off++];
        if (!b) break;
        cols_s[i++] = (char)b;
    }
    cols_s[i] = 0;

    /* Direct helper fuzzing */
    (void)parse_dim(rows_s, 24);
    (void)parse_dim(cols_s, 80);
    (void)parse_dim(NULL, 24);
    (void)clamp_dim((long)(int64_t)(uint64_t)cfg - 128, 24);

    /* Full event-loop + fd 3 resize frame parser + txbuf[65536] fuzzing */
    char *argv_arr[5] = { "ptyhost", rows_s, cols_s, "/bin/sh", NULL };
    (void)ptyhost_main(4, argv_arr);
    return 0;
}
