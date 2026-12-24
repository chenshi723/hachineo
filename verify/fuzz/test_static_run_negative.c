/*
 * 12 Negative Security Test Cases (06-F Section 2, Cases 1..12)
 * Directly tests production code across:
 *   - android/native/static-run.c (ELF64 16KB validator, path/arg0/anti-recursion, nodump & ppid env)
 *   - android/native/exec-shim.c  (K_STATIC / K_STATIC_RUN (st_dev, st_ino) guard & arena overflow)
 *   - android/native/seccomp-enosys-run.c (strict CLI --static-loader & option-smuggling guard)
 */
#include <assert.h>
#include <limits.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

/* ---- 1. Include production static-run.c & seccomp-enosys-run.c pure validators ---- */
#define STATIC_RUN_HOST_TEST
#include "../../android/native/static-run.c"

#define SECCOMP_CLI_HOST_TEST
#include "../../android/native/seccomp-enosys-run.c"

/* ---- 2. Isolated mock harness for production exec-shim.c (Cases 5, 6, 7) ---- */
static int g_neg_errno = 0;
static int *neg_errno_loc(void) { return &g_neg_errno; }
static char g_neg_static_run[256] = "/data/app/lib/arm64/libccstaticrun.so";
static char g_neg_ld[256] = "/data/app/lib/arm64/libldlinux.so";
static char g_neg_bionic_preload[256] = "/data/app/lib/arm64/libccexecshimb.so";
static unsigned long g_neg_tgt_dev = 77;
static unsigned long g_neg_tgt_ino = 8888;
static unsigned long g_neg_loader_dev = 77;
static unsigned long g_neg_loader_ino = 8888;
static uint8_t g_neg_elf_bytes[512];
static size_t g_neg_elf_len = 0;

static char *neg_getenv(const char *name) {
    if (!name) return NULL;
    if (strcmp(name, "CCAPP_STATIC_RUN") == 0) return g_neg_static_run[0] ? g_neg_static_run : NULL;
    if (strcmp(name, "CCAPP_LD") == 0) return g_neg_ld[0] ? g_neg_ld : NULL;
    if (strcmp(name, "CCAPP_BIONIC_PRELOAD") == 0) return g_neg_bionic_preload[0] ? g_neg_bionic_preload : NULL;
    return NULL;
}
static void *neg_dlsym(void *h, const char *s) { (void)h; (void)s; return NULL; }
static char *neg_def_env[] = { NULL };
static char **neg_environ = neg_def_env;
static long x4 = 0;

static long neg_sc(long n, long a, long b, long c, long d, long e) {
    (void)e;
    if (n == 17) { /* getcwd */
        const char *cwd = "/data/user/0/ha.chi.neo/files/home";
        size_t l = strlen(cwd) + 1;
        if ((size_t)b < l) return -34;
        memcpy((void *)a, cwd, l);
        return (long)l;
    }
    if (n == 56) { /* openat */
        const char *p = (const char *)b;
        if (p && (strcmp(p, "/data/user/0/ha.chi.neo/files/codex") == 0 ||
                  strcmp(p, "/data/user/0/ha.chi.neo/files/self_link") == 0)) {
            return 100;
        }
        return -2;
    }
    if (n == 57) return 0; /* close */
    if (n == 67) { /* pread64 */
        if (a != 100 || d < 0) return -9;
        if ((size_t)d >= g_neg_elf_len) return 0;
        size_t avail = g_neg_elf_len - (size_t)d;
        size_t take = (size_t)c < avail ? (size_t)c : avail;
        memcpy((void *)b, g_neg_elf_bytes + (size_t)d, take);
        return (long)take;
    }
    if (n == 79) { /* newfstatat */
        const char *p = (const char *)b;
        unsigned char *st = (unsigned char *)c;
        memset(st, 0, 128);
        unsigned long dev = 0, ino = 0;
        unsigned int mode = 0100755u;
        if (p && strcmp(p, g_neg_static_run) == 0) {
            dev = g_neg_loader_dev;
            ino = g_neg_loader_ino;
        } else if (p && strcmp(p, "/data/user/0/ha.chi.neo/files/self_link") == 0) {
            dev = g_neg_tgt_dev;
            ino = g_neg_tgt_ino;
        } else if (p && strcmp(p, "/data/user/0/ha.chi.neo/files/codex") == 0) {
            dev = 77;
            ino = 9999;
        } else {
            return -2;
        }
        memcpy(st + 0, &dev, sizeof(dev));
        memcpy(st + 8, &ino, sizeof(ino));
        memcpy(st + 16, &mode, sizeof(mode));
        return 0;
    }
    return -38;
}

#undef AT_FDCWD
#define getenv neg_getenv
#define dlsym neg_dlsym
#define environ neg_environ
#define __errno_location neg_errno_loc
#define __errno neg_errno_loc
#define readlink neg_readlink
#define readlinkat neg_readlinkat
#define execve neg_execve
#define execv neg_execv
#define execvp neg_execvp
#define execvpe neg_execvpe
#define execl neg_execl
#define execlp neg_execlp
#define execle neg_execle
#define fexecve neg_fexecve
#define execveat neg_execveat
#define posix_spawn neg_posix_spawn
#define posix_spawnp neg_posix_spawnp
#define __asm__(...)
#define volatile(...) (""); x0 = neg_sc(x8, x0, x1, x2, x3, x4)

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

static void build_base_elf(uint8_t *buf, size_t cap, StaticRunEhdr *eh,
                           const StaticRunPhdr *phdrs, uint16_t phnum) {
    assert(cap >= 64 + (size_t)phnum * sizeof(StaticRunPhdr));
    memset(buf, 0, cap);
    memset(eh, 0, sizeof(*eh));
    eh->e_ident[0] = 0x7f; eh->e_ident[1] = 'E'; eh->e_ident[2] = 'L'; eh->e_ident[3] = 'F';
    eh->e_ident[SR_EI_CLASS] = SR_ELFCLASS64;
    eh->e_ident[SR_EI_DATA]  = SR_ELFDATA2LSB;
    eh->e_type = SR_ET_EXEC;
    eh->e_machine = SR_EM_AARCH64;
    eh->e_version = 1;
    eh->e_entry = 0x400200ULL;
    eh->e_phoff = 64;
    eh->e_ehsize = sizeof(StaticRunEhdr);
    eh->e_phentsize = sizeof(StaticRunPhdr);
    eh->e_phnum = phnum;
    memcpy(buf, eh, sizeof(*eh));
    memcpy(buf + 64, phdrs, (size_t)phnum * sizeof(StaticRunPhdr));
}

int main(void) {
    uint8_t elf[1024];
    StaticRunEhdr eh;
    StaticRunElfPlan elf_plan;

    /* Case 1: static-run.c — p_vaddr + p_memsz unsigned overflow (-13) */
    {
        StaticRunPhdr ph[1];
        memset(ph, 0, sizeof(ph));
        ph[0].p_type = SR_PT_LOAD; ph[0].p_flags = SR_PF_R | SR_PF_X;
        ph[0].p_offset = 0; ph[0].p_vaddr = 0xfffffffffffff000ULL;
        ph[0].p_filesz = 0x100; ph[0].p_memsz = 0x2000; ph[0].p_align = 16384ULL;
        build_base_elf(elf, sizeof(elf), &eh, ph, 1);
        int rc = static_run_parse_elf_buf(elf, sizeof(elf), 16384ULL, &elf_plan);
        assert(rc == SR_ERR_VADDR_OVERFLOW);
        printf("[PASS 01/12] static-run: p_vaddr+p_memsz overflow rejected (%d)\n", rc);
    }

    /* Case 2: static-run.c — p_filesz > p_memsz (-12) */
    {
        StaticRunPhdr ph[1];
        memset(ph, 0, sizeof(ph));
        ph[0].p_type = SR_PT_LOAD; ph[0].p_flags = SR_PF_R | SR_PF_X;
        ph[0].p_offset = 0; ph[0].p_vaddr = 0x400000ULL;
        ph[0].p_filesz = 0x8000; ph[0].p_memsz = 0x4000; ph[0].p_align = 16384ULL;
        build_base_elf(elf, sizeof(elf), &eh, ph, 1);
        int rc = static_run_parse_elf_buf(elf, sizeof(elf), 16384ULL, &elf_plan);
        assert(rc == SR_ERR_FILESZ_GT_MEMSZ);
        printf("[PASS 02/12] static-run: p_filesz > p_memsz rejected (%d)\n", rc);
    }

    /* Case 3: static-run.c — 4KB-linked ELF on 16KB page: congruence (-16) & overlap (-19) */
    {
        StaticRunPhdr ph[1];
        memset(ph, 0, sizeof(ph));
        ph[0].p_type = SR_PT_LOAD; ph[0].p_flags = SR_PF_R | SR_PF_X;
        ph[0].p_offset = 0x0000; ph[0].p_vaddr = 0x401000ULL;
        ph[0].p_filesz = 0x300; ph[0].p_memsz = 0x300; ph[0].p_align = 4096ULL;
        build_base_elf(elf, sizeof(elf), &eh, ph, 1);
        int rc_cong = static_run_parse_elf_buf(elf, sizeof(elf), 16384ULL, &elf_plan);
        assert(rc_cong == SR_ERR_PAGE_CONGRUENCE);

        StaticRunPhdr ph2[2];
        memset(ph2, 0, sizeof(ph2));
        ph2[0].p_type = SR_PT_LOAD; ph2[0].p_flags = SR_PF_R | SR_PF_X;
        ph2[0].p_offset = 0x0; ph2[0].p_vaddr = 0x400000ULL;
        ph2[0].p_filesz = 0x200; ph2[0].p_memsz = 0x200; ph2[0].p_align = 4096ULL;
        ph2[1].p_type = SR_PT_LOAD; ph2[1].p_flags = SR_PF_R | SR_PF_W;
        ph2[1].p_offset = 0x200; ph2[1].p_vaddr = 0x400200ULL; /* same 16KB page! */
        ph2[1].p_filesz = 0x100; ph2[1].p_memsz = 0x100; ph2[1].p_align = 4096ULL;
        build_base_elf(elf, sizeof(elf), &eh, ph2, 2);
        int rc_ovl = static_run_parse_elf_buf(elf, sizeof(elf), 16384ULL, &elf_plan);
        assert(rc_ovl == SR_ERR_PAGE_OVERLAP);
        printf("[PASS 03/12] static-run: 4KB ELF on 16KB page rejected (cong=%d, ovl=%d)\n", rc_cong, rc_ovl);
    }

    /* Case 4: static-run.c — PT_INTERP (-9) & W+X PT_LOAD (-11) & exec PT_GNU_STACK (-24) */
    {
        StaticRunPhdr ph_interp[2];
        memset(ph_interp, 0, sizeof(ph_interp));
        ph_interp[0].p_type = SR_PT_INTERP;
        ph_interp[1].p_type = SR_PT_LOAD; ph_interp[1].p_flags = SR_PF_R | SR_PF_X;
        ph_interp[1].p_offset = 0; ph_interp[1].p_vaddr = 0x400000ULL;
        ph_interp[1].p_filesz = 0x300; ph_interp[1].p_memsz = 0x300; ph_interp[1].p_align = 16384ULL;
        build_base_elf(elf, sizeof(elf), &eh, ph_interp, 2);
        int rc_interp = static_run_parse_elf_buf(elf, sizeof(elf), 16384ULL, &elf_plan);
        assert(rc_interp == SR_ERR_PT_INTERP);

        StaticRunPhdr ph_wx[1];
        memset(ph_wx, 0, sizeof(ph_wx));
        ph_wx[0].p_type = SR_PT_LOAD; ph_wx[0].p_flags = SR_PF_R | SR_PF_W | SR_PF_X;
        ph_wx[0].p_offset = 0; ph_wx[0].p_vaddr = 0x400000ULL;
        ph_wx[0].p_filesz = 0x300; ph_wx[0].p_memsz = 0x300; ph_wx[0].p_align = 16384ULL;
        build_base_elf(elf, sizeof(elf), &eh, ph_wx, 1);
        int rc_wx = static_run_parse_elf_buf(elf, sizeof(elf), 16384ULL, &elf_plan);
        assert(rc_wx == SR_ERR_WX_SEGMENT);

        StaticRunPhdr ph_stk[2];
        memset(ph_stk, 0, sizeof(ph_stk));
        ph_stk[0].p_type = SR_PT_LOAD; ph_stk[0].p_flags = SR_PF_R | SR_PF_X;
        ph_stk[0].p_offset = 0; ph_stk[0].p_vaddr = 0x400000ULL;
        ph_stk[0].p_filesz = 0x300; ph_stk[0].p_memsz = 0x300; ph_stk[0].p_align = 16384ULL;
        ph_stk[1].p_type = SR_PT_GNU_STACK; ph_stk[1].p_flags = SR_PF_R | SR_PF_W | SR_PF_X;
        build_base_elf(elf, sizeof(elf), &eh, ph_stk, 2);
        int rc_stk = static_run_parse_elf_buf(elf, sizeof(elf), 16384ULL, &elf_plan);
        assert(rc_stk == SR_ERR_EXEC_STACK);
        printf("[PASS 04/12] static-run: PT_INTERP (%d), W+X (%d), execstack (%d) rejected\n",
               rc_interp, rc_wx, rc_stk);
    }

    /* Case 5: exec-shim.c + static-run.c — same (st_dev, st_ino) self-recursion guard */
    {
        StaticRunFileId loader_id = { 77, 8888 };
        StaticRunFileId target_id = { 77, 8888 };
        assert(static_run_same_file_id(loader_id, target_id) == 1);

        /* Also verify exec-shim.c K_STATIC_RUN recognizes symlink with same (dev, ino)
         * and executes it directly without recursively wrapping --ccapp-static-exec */
        StaticRunPhdr ph_ok[1];
        memset(ph_ok, 0, sizeof(ph_ok));
        ph_ok[0].p_type = SR_PT_LOAD; ph_ok[0].p_flags = SR_PF_R | SR_PF_X;
        ph_ok[0].p_offset = 0; ph_ok[0].p_vaddr = 0x400000ULL;
        ph_ok[0].p_filesz = 0x100; ph_ok[0].p_memsz = 0x100; ph_ok[0].p_align = 16384ULL;
        build_base_elf(g_neg_elf_bytes, sizeof(g_neg_elf_bytes), &eh, ph_ok, 1);
        g_neg_elf_len = sizeof(g_neg_elf_bytes);

        char *av_in[] = { "apply_patch", "patch.txt", NULL };
        char *ev_in[] = { "STATIC_RUN_TARGET_ELF=/data/user/0/ha.chi.neo/files/codex", NULL };
        char *av_sp[32], *ev_sp[8], buf_sp[4096];
        arena ar = { buf_sp, 0, sizeof(buf_sp) };
        plan pl;
        int mr = mkplan("/data/user/0/ha.chi.neo/files/self_link", av_in, ev_in, av_sp, ev_sp, &ar, &pl);
        assert(mr == 1);
        assert(strcmp(pl.path, "/data/user/0/ha.chi.neo/files/self_link") == 0);
        assert(strcmp(pl.argv[0], "apply_patch") == 0); /* NOT wrapped in --ccapp-static-exec or linker64 */

        /* Meanwhile a distinct static ET_EXEC IS routed through CCAPP_STATIC_RUN */
        char *av_codex[] = { "codex", "--version", NULL };
        arena ar2 = { buf_sp, 0, sizeof(buf_sp) };
        plan pl2;
        int mr2 = mkplan("/data/user/0/ha.chi.neo/files/codex", av_codex, ev_in, av_sp, ev_sp, &ar2, &pl2);
        assert(mr2 == 1);
        assert(strcmp(pl2.path, g_neg_static_run) == 0);
        assert(strcmp(pl2.argv[1], "--ccapp-static-exec") == 0);
        assert(strcmp(pl2.argv[2], "/data/user/0/ha.chi.neo/files/codex") == 0);
        assert(strcmp(pl2.argv[3], "--") == 0);
        assert(strcmp(pl2.argv[4], "codex") == 0);
        printf("[PASS 05/12] exec-shim + static-run: same (st_dev, st_ino) recursion blocked & static ET_EXEC routed\n");
    }

    /* Case 6: exec-shim / static-run — path traversal & relative path rejected */
    {
        char norm[128];
        assert(static_run_normalize_abs_path("/data/app/../../../system/bin/sh", norm, sizeof(norm)) == 0);
        assert(strcmp(norm, "/system/bin/sh") == 0);
        assert(static_run_normalize_abs_path("./codex", norm, sizeof(norm)) == -1);
        assert(static_run_has_dotdot("/data/app/../../../system/bin/sh") == 1);

        char *av_rel[] = { "apply_patch", NULL };
        char *ev_rel[] = { "STATIC_RUN_TARGET_ELF=./codex", NULL };
        char *ev_trav[] = { "STATIC_RUN_TARGET_ELF=/data/app/../../../system/bin/sh", NULL };
        StaticRunLaunch launch;
        assert(static_run_resolve_launch(1, av_rel, ev_rel, &launch) == 102);
        assert(static_run_resolve_launch(1, av_rel, ev_trav, &launch) == 102);
        char *av_exp_trav[] = { "/app/libccstaticrun.so", "--ccapp-static-exec", "/data/app/../system/bin/sh", "--", "sh", NULL };
        assert(static_run_resolve_launch(5, av_exp_trav, NULL, &launch) == 103);
        printf("[PASS 06/12] static-run: path traversal & relative target_env rejected (102/103)\n");
    }

    /* Case 7: exec-shim / static-run — oversized path / arena overflow without silent truncation */
    {
        char huge_path[512];
        huge_path[0] = '/';
        memset(huge_path + 1, 'a', sizeof(huge_path) - 2);
        huge_path[sizeof(huge_path) - 1] = '\0';
        char tiny_out[64];
        assert(static_run_normalize_abs_path(huge_path, tiny_out, sizeof(tiny_out)) == -2);

        /* Oversized arena in exec-shim.c must return -E2BIG_ (no truncation) */
        char *av_codex[] = { "codex", NULL };
        char *ev_empty[] = { NULL };
        char *av_sp[32], *ev_sp[8], tiny_arena_buf[8];
        arena tiny_ar = { tiny_arena_buf, 0, sizeof(tiny_arena_buf) };
        plan pl;
        int mr = mkplan("/data/user/0/ha.chi.neo/files/codex", av_codex, ev_empty, av_sp, ev_sp, &tiny_ar, &pl);
        assert(mr == -E2BIG_);
        printf("[PASS 07/12] exec-shim + static-run: oversized path/arena fails closed (-2 / -E2BIG)\n");
    }

    /* Case 8: seccomp-enosys-run.c — --static-loader relative/path rejected (-3) */
    {
        const char *av[] = { "seccomp-enosys-run", "--static-loader", "relative/path", "--", "/app/codex", NULL };
        SeccompCliPlan cli;
        int rc = parse_seccomp_cli(5, av, &cli);
        assert(rc == -3);
        const char *av_missing[] = { "seccomp-enosys-run", "--static-loader", NULL };
        assert(parse_seccomp_cli(2, av_missing, &cli) == -3);
        printf("[PASS 08/12] seccomp-enosys-run: relative/missing --static-loader rejected (%d)\n", rc);
    }

    /* Case 9: seccomp-enosys-run.c — unknown option or bare -target before -- rejected (-4) */
    {
        const char *av1[] = { "seccomp-enosys-run", "--bypass-filter", "/app/codex", NULL };
        const char *av2[] = { "seccomp-enosys-run", "-target", NULL };
        SeccompCliPlan cli;
        int rc1 = parse_seccomp_cli(3, av1, &cli);
        int rc2 = parse_seccomp_cli(2, av2, &cli);
        assert(rc1 == -4 && rc2 == -4);
        /* Verify explicit -- allows target starting with '-' safely */
        const char *av3[] = { "seccomp-enosys-run", "--", "-evil-but-explicit", NULL };
        assert(parse_seccomp_cli(3, av3, &cli) == 0 && strcmp(cli.target_path, "-evil-but-explicit") == 0);
        printf("[PASS 09/12] seccomp-enosys-run: unknown option / option smuggling rejected (%d, %d)\n", rc1, rc2);
    }

    /* Case 10: seccomp-enosys-run.c — missing target after -- rejected (-5) */
    {
        const char *av1[] = { "seccomp-enosys-run", "--static-loader", "/app/libccstaticrun.so", "--", NULL };
        const char *av2[] = { "seccomp-enosys-run", "--static-loader", "/app/libccstaticrun.so", "--", "", NULL };
        SeccompCliPlan cli;
        int rc1 = parse_seccomp_cli(4, av1, &cli);
        int rc2 = parse_seccomp_cli(5, av2, &cli);
        assert(rc1 == -5 && rc2 == -5);
        printf("[PASS 10/12] seccomp-enosys-run: missing/empty target after -- rejected (%d, %d)\n", rc1, rc2);
    }

    /* Case 11: nodump env — invalid values fail-closed to nodump=1; only exact "0" disables */
    {
        const char *bad_vals[] = { "0 ", " 0", "off", "2", "false", "no", "true", "00", "invalid" };
        for (size_t i = 0; i < sizeof(bad_vals) / sizeof(bad_vals[0]); i++) {
            int nd = 0;
            int rc = static_run_parse_nodump(bad_vals[i], &nd);
            assert(rc == -1 && nd == 1);
        }
        int nd = -1;
        assert(static_run_parse_nodump(NULL, &nd) == 0 && nd == 1);
        assert(static_run_parse_nodump("", &nd) == 0 && nd == 1);
        assert(static_run_parse_nodump("1", &nd) == 0 && nd == 1);
        assert(static_run_parse_nodump("0", &nd) == 0 && nd == 0);
        printf("[PASS 11/12] static-run: CCAPP_NODUMP fail-closed (only exact \"0\" disables)\n");
    }

    /* Case 12: EXPECTED_PPID env — strict positive int32 bounds */
    {
        int32_t pid = 0;
        assert(static_run_parse_expected_ppid(NULL, &pid) == -1);
        assert(static_run_parse_expected_ppid("", &pid) == -1);
        assert(static_run_parse_expected_ppid("0", &pid) == -1);
        assert(static_run_parse_expected_ppid("-1", &pid) == -1);
        assert(static_run_parse_expected_ppid("+1", &pid) == -1);
        assert(static_run_parse_expected_ppid(" 123", &pid) == -1);
        assert(static_run_parse_expected_ppid("0123", &pid) == -1);
        assert(static_run_parse_expected_ppid("123abc", &pid) == -2);
        assert(static_run_parse_expected_ppid("123 ", &pid) == -2);
        assert(static_run_parse_expected_ppid("2147483648", &pid) == -3);
        assert(static_run_parse_expected_ppid("99999999999999999999", &pid) == -3);
        assert(static_run_parse_expected_ppid("1", &pid) == 0 && pid == 1);
        assert(static_run_parse_expected_ppid("2147483647", &pid) == 0 && pid == INT32_MAX);
        printf("[PASS 12/12] static-run: CCAPP_EXPECTED_PPID strict positive int32 bounds enforced\n");
    }

    printf("SUMMARY: 12/12 negative security cases PASSED\n");
    return 0;
}
