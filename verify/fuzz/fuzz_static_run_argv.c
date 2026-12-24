/*
 * Harness 4 (06-F Harness 2 + Harness 3): libFuzzer + ASan + UBSan harness for
 * path normalization, static-run launch/argv/arg0/linker64 resolver, (st_dev, st_ino)
 * anti-recursion guard, and seccomp-enosys-run strict CLI/static-loader parser.
 */
#include <assert.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#define STATIC_RUN_HOST_TEST
#include "../../android/native/static-run.c"

#define SECCOMP_CLI_HOST_TEST
#include "../../android/native/seccomp-enosys-run.c"

#define MAX_FUZZ_TOKENS 48

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size < 20) return 0;

    uint8_t flags = data[0];
    StaticRunFileId self_id, tgt_id;
    memcpy(&self_id, data + 1, 16);
    tgt_id = (flags & 1) ? self_id : (StaticRunFileId){ self_id.dev ^ 1ULL, self_id.ino ^ 2ULL };
    if (flags & 1) {
        assert(static_run_same_file_id(self_id, tgt_id) == 1);
    }

    char buf[512];
    size_t n = size - 17;
    if (n >= sizeof(buf)) n = sizeof(buf) - 1;
    memcpy(buf, data + 17, n);
    buf[n] = '\0';

    char *tokens[MAX_FUZZ_TOKENS + 2];
    int ntok = 0;
    size_t pos = 0;
    while (pos < n && ntok < MAX_FUZZ_TOKENS) {
        tokens[ntok++] = buf + pos;
        pos += strlen(buf + pos) + 1;
    }
    tokens[ntok] = NULL;

    /* 1. Path normalization invariants */
    if (ntok >= 1) {
        char norm[256];
        int nrc = static_run_normalize_abs_path(tokens[0], norm, sizeof(norm));
        if (nrc == 0) {
            assert(norm[0] == '/');
            assert(strstr(norm, "/../") == NULL);
            assert(strstr(norm, "//") == NULL);
            size_t nl = strlen(norm);
            assert(nl < sizeof(norm));
            assert(!(nl >= 3 && strcmp(norm + nl - 3, "/..") == 0));
        }
    }

    /* 2. static-run launch resolver (direct, linker64 trampoline, explicit, arg0 env) */
    char *argv_buf[MAX_FUZZ_TOKENS + 4];
    int ac = 0;
    if ((flags & 6) == 2) {
        argv_buf[ac++] = (char *)"/system/bin/linker64";
    } else if ((flags & 6) == 4) {
        argv_buf[ac++] = (char *)"/apex/com.android.runtime/bin/linker64";
    }
    if (flags & 8) {
        argv_buf[ac++] = (char *)"/data/app/libccstaticrun.so";
        if (flags & 16) argv_buf[ac++] = (char *)"--ccapp-static-exec";
    }
    for (int i = 0; i < ntok && ac < MAX_FUZZ_TOKENS; i++) {
        argv_buf[ac++] = tokens[i];
    }
    argv_buf[ac] = NULL;

    char env_str[300];
    char *envp_buf[3];
    int ec = 0;
    if (ntok >= 1 && (flags & 32)) {
        const char *pfx = "STATIC_RUN_TARGET_ELF=";
        size_t pl = strlen(pfx);
        size_t tl = strlen(tokens[0]);
        if (pl + tl < sizeof(env_str)) {
            memcpy(env_str, pfx, pl);
            memcpy(env_str + pl, tokens[0], tl + 1);
            envp_buf[ec++] = env_str;
        }
    }
    envp_buf[ec] = NULL;

    StaticRunLaunch launch;
    int lrc = static_run_resolve_launch((uint64_t)ac, argv_buf, envp_buf, &launch);
    if (lrc == 0) {
        assert(launch.target_elf != NULL && launch.target_elf[0] == '/');
        assert(!static_run_has_dotdot(launch.target_elf));
        assert(launch.target_argc >= 1);
        assert(launch.target_argv != NULL && launch.target_argv[0] != NULL);
        char check[512];
        assert(static_run_normalize_abs_path(launch.target_elf, check, sizeof(check)) == 0);
        assert(check[0] == '/');
    }

    /* 3. seccomp-enosys-run strict CLI & --static-loader parser */
    const char *cli_argv[MAX_FUZZ_TOKENS + 2];
    int cli_argc = 0;
    cli_argv[cli_argc++] = "seccomp-enosys-run";
    for (int i = 0; i < ntok && cli_argc < MAX_FUZZ_TOKENS; i++) {
        cli_argv[cli_argc++] = tokens[i];
    }
    cli_argv[cli_argc] = NULL;

    SeccompCliPlan cli;
    int crc = parse_seccomp_cli(cli_argc, cli_argv, &cli);
    if (crc == 0 && !cli.help) {
        assert(cli.target_path != NULL && cli.target_path[0] != '\0');
        assert(cli.target_argi >= 1 && cli.target_argi < cli_argc);
        assert(cli.target_argc == cli_argc - cli.target_argi);
        assert(cli_argv[cli.target_argi] == cli.target_path);
        if (cli.mode == SECCOMP_ROUTE_STATIC_RUN) {
            assert(cli.loader_path != NULL && cli.loader_path[0] == '/');
        }
    }
    return 0;
}

#ifdef FUZZ_STANDALONE
#include <stdio.h>

static uint64_t xs_state = 0x55aa33cc11ee7799ULL;
static uint64_t xs_next(void) {
    uint64_t x = xs_state;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    return (xs_state = x);
}

int main(void) {
    const uint8_t seed1[] = {
        0x3a, 1,2,3,4,5,6,7,8, 9,10,11,12,13,14,15,16,
        '/','a','/','b','/','.','.','/','.','.','/','c','/','/','/','d', 0,
        '-','-', 0, 'a','p','p','l','y','_','p','a','t','c','h', 0
    };
    const uint8_t seed2[] = {
        0x00, 1,0,0,0,0,0,0,0, 2,0,0,0,0,0,0,0,
        '-','-','s','t','a','t','i','c','-','l','o','a','d','e','r', 0,
        '/','d','a','t','a','/','a','p','p','/','l','i','b','c','c','s','t','a','t','i','c','r','u','n','.','s','o', 0,
        '-','-', 0, '/','d','a','t','a','/','a','p','p','/','c','o','d','e','x', 0, '-','-','v','e','r','s','i','o','n', 0
    };
    LLVMFuzzerTestOneInput(seed1, sizeof(seed1));
    LLVMFuzzerTestOneInput(seed2, sizeof(seed2));

    uint8_t buf[256];
    for (int iter = 0; iter < 10000; iter++) {
        size_t len = 20 + (size_t)(xs_next() % (sizeof(buf) - 20));
        for (size_t j = 0; j < len; j++) buf[j] = (uint8_t)(xs_next() & 0xff);
        LLVMFuzzerTestOneInput(buf, len);
    }
    printf("PASS fuzz_static_run_argv standalone (10002 runs)\n");
    return 0;
}
#endif
