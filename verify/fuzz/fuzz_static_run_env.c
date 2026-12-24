/*
 * Harness 3 (06-F Harness 4): libFuzzer + ASan + UBSan harness for security env parsers
 * Exercises static_run_parse_nodump (strict fail-closed, only exact "0" disables) and
 * static_run_parse_expected_ppid (strict positive int32, rejects leading 0, sign, spaces,
 * trailing garbage, and > INT32_MAX overflow).
 */
#include <assert.h>
#include <limits.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define STATIC_RUN_HOST_TEST
#include "../../android/native/static-run.c"

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    char buf[128];
    size_t n = size < sizeof(buf) - 1 ? size : sizeof(buf) - 1;
    if (n > 0) memcpy(buf, data, n);
    buf[n] = '\0';

    const char *s1 = buf;
    size_t l1 = strlen(s1);
    const char *s2 = (l1 + 1 < n) ? (buf + l1 + 1) : "";

    int nodump = 1;
    int rc_flag = static_run_parse_nodump(s1, &nodump);
    if (rc_flag != 0) {
        /* Security invariant: any invalid value MUST fail-closed to nodump=1 */
        assert(nodump == 1);
    } else {
        assert(nodump == 0 || nodump == 1);
    }
    if (nodump == 0) {
        /* Security invariant: ONLY exact "0" may disable PR_SET_DUMPABLE(0) */
        assert(strcmp(s1, "0") == 0);
    }

    int32_t ppid = 0;
    int rc_ppid = static_run_parse_expected_ppid(s2, &ppid);
    if (rc_ppid == 0) {
        assert(ppid >= 1 && ppid <= INT32_MAX);
        assert(s2[0] >= '1' && s2[0] <= '9');
        char roundtrip[16];
        int w = snprintf(roundtrip, sizeof(roundtrip), "%d", (int)ppid);
        assert(w > 0 && strcmp(roundtrip, s2) == 0);
    }
    return 0;
}

#ifdef FUZZ_STANDALONE
static uint64_t xs_state = 0xfeedfacecafebeefULL;
static uint64_t xs_next(void) {
    uint64_t x = xs_state;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    return (xs_state = x);
}

int main(void) {
    const char *seeds[] = {
        "1\0" "12345",
        "0\0" "2147483647",
        "false\0" "2147483648",
        "0 \0" "-1",
        "off\0" "0",
        "2\0" "0123",
        "invalid\0" "123abc",
        "\0" "1"
    };
    const size_t seed_lens[] = { 8, 13, 17, 6, 6, 7, 15, 3 };
    for (size_t i = 0; i < sizeof(seeds) / sizeof(seeds[0]); i++) {
        LLVMFuzzerTestOneInput((const uint8_t *)seeds[i], seed_lens[i]);
    }
    uint8_t buf[64];
    for (int iter = 0; iter < 10000; iter++) {
        size_t len = (size_t)(xs_next() % sizeof(buf));
        for (size_t j = 0; j < len; j++) buf[j] = (uint8_t)(xs_next() & 0xff);
        LLVMFuzzerTestOneInput(buf, len);
    }
    printf("PASS fuzz_static_run_env standalone (10008 runs)\n");
    return 0;
}
#endif
