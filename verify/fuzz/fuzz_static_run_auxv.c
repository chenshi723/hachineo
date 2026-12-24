/*
 * Harness 2: libFuzzer + ASan + UBSan harness for static-run.c auxv builder
 * Exercises static_run_build_auxv: AT_BASE/AT_EXECFD stripping, AT_SYSINFO_EHDR
 * vDSO alignment/overflow/PT_LOAD overlap checks, scalar allowlist passthrough,
 * guaranteed AT_PAGESZ / rewritten entries, and strict output capacity bounds.
 */
#include <assert.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#define STATIC_RUN_HOST_TEST
#include "../../android/native/static-run.c"

static void verify_auxv_invariants(const StaticRunAuxv *out, size_t n, size_t cap,
                                   const StaticRunAuxvIn *in) {
    assert(n >= 9 && n <= cap);
    assert(out[n - 1].a_type == SR_AT_NULL && out[n - 1].a_val == 0);

    int pagesz_cnt = 0, phdr_cnt = 0, phent_cnt = 0, phnum_cnt = 0;
    int entry_cnt = 0, flags_cnt = 0, rand_cnt = 0, execfn_cnt = 0;
    int vdso_cnt = 0;

    for (size_t i = 0; i + 1 < n; i++) {
        uint64_t t = out[i].a_type;
        uint64_t v = out[i].a_val;
        assert(t != SR_AT_NULL);
        assert(t != SR_AT_BASE);
        assert(t != 2); /* AT_EXECFD must never pass through */

        if (t == SR_AT_PAGESZ) { pagesz_cnt++; assert(v == in->pgsz); }
        else if (t == SR_AT_PHDR) { phdr_cnt++; assert(v == in->at_phdr); }
        else if (t == SR_AT_PHENT) { phent_cnt++; assert(v == in->phent); }
        else if (t == SR_AT_PHNUM) { phnum_cnt++; assert(v == in->phnum); }
        else if (t == SR_AT_ENTRY) { entry_cnt++; assert(v == in->entry); }
        else if (t == SR_AT_FLAGS) { flags_cnt++; assert(v == 0); }
        else if (t == SR_AT_RANDOM) { rand_cnt++; assert(v == in->new_random_addr); }
        else if (t == SR_AT_EXECFN) { execfn_cnt++; assert(v == in->new_execfn_addr); }
        else if (t == SR_AT_PLATFORM) { assert(v == in->new_platform_addr && v != 0); }
        else if (t == SR_AT_BASE_PLATFORM) { assert(v == in->new_base_platform_addr && v != 0); }
        else if (t == SR_AT_SYSINFO_EHDR) {
            vdso_cnt++;
            assert(v == in->old_vdso && v != 0);
            assert((v & (in->pgsz - 1ULL)) == 0);
            assert(v <= UINT64_MAX - in->pgsz * 2ULL);
            uint64_t vhi = v + in->pgsz * 2ULL;
            for (size_t j = 0; j < in->nloads; j++) {
                assert(v >= in->loads[j].map_hi || in->loads[j].map_lo >= vhi);
            }
        } else {
            assert(static_run_is_passthrough_scalar_aux(t));
        }
    }

    assert(pagesz_cnt == 1);
    assert(phdr_cnt == 1);
    assert(phent_cnt == 1);
    assert(phnum_cnt == 1);
    assert(entry_cnt == 1);
    assert(flags_cnt == 1);
    assert(rand_cnt == 1);
    assert(execfn_cnt == 1);
    assert(vdso_cnt <= 1);
}

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size < 16) return 0;

    uint64_t pgsz = (data[0] & 1) ? 16384ULL : 4096ULL;
    size_t out_cap = (size_t)(data[1] % (SR_MAX_AUXV + 1));

    StaticRunLoadSeg loads[4];
    size_t nloads = (size_t)(data[2] % 5);
    for (size_t i = 0; i < nloads; i++) {
        memset(&loads[i], 0, sizeof(loads[i]));
        uint64_t lo = ((uint64_t)(i + 1) * 0x100000ULL) + ((uint64_t)(data[3 + i] & 0x0f) * pgsz);
        loads[i].map_lo = lo;
        loads[i].map_hi = lo + pgsz * ((uint64_t)(data[3 + i] >> 4) + 1ULL);
    }

    uint64_t old_vdso = 0;
    uint8_t vsel = data[7] & 7;
    if (vsel == 0) old_vdso = 0x7f00000000ULL;
    else if (vsel == 1) old_vdso = loads[0].map_lo; /* deliberate collision */
    else if (vsel == 2) old_vdso = UINT64_MAX - pgsz + 1ULL; /* wraparound attempt */
    else if (vsel == 3) old_vdso = 0x7f00000123ULL; /* misaligned */
    else if (vsel == 4) old_vdso = 0;
    else {
        memcpy(&old_vdso, data + 8, sizeof(old_vdso));
    }

    StaticRunAuxv old_aux[48];
    size_t old_n = 0;
    size_t off = 16;
    while (off + 10 <= size && old_n + 1 < 48) {
        uint8_t tag = data[off++];
        uint64_t val = 0;
        memcpy(&val, data + off, 8);
        off += 8;
        uint8_t sel = data[off++];
        uint64_t t = (sel & 1) ? (uint64_t)(tag & 63) : (uint64_t)tag;
        if (t == SR_AT_NULL && (sel & 2)) t = SR_AT_BASE;
        old_aux[old_n].a_type = t;
        old_aux[old_n].a_val  = val;
        old_n++;
        if (t == SR_AT_NULL) break;
    }
    old_aux[old_n].a_type = SR_AT_NULL;
    old_aux[old_n].a_val  = 0;

    StaticRunAuxvIn in;
    memset(&in, 0, sizeof(in));
    in.pgsz = pgsz;
    in.old_vdso = old_vdso;
    in.at_phdr = 0x400040ULL;
    in.phent = 56;
    in.phnum = 4;
    in.entry = 0x400200ULL;
    in.new_random_addr = 0x7fffff0000ULL;
    in.new_execfn_addr = 0x7ffffef000ULL;
    in.new_platform_addr = (data[0] & 4) ? 0x7ffffee000ULL : 0;
    in.new_base_platform_addr = (data[0] & 8) ? 0x7ffffed000ULL : 0;
    in.loads = loads;
    in.nloads = nloads;

    StaticRunAuxv out_aux[SR_MAX_AUXV];
    memset(out_aux, 0xaa, sizeof(out_aux));
    size_t out_n = 0;

    int rc = static_run_build_auxv(old_aux, old_n + 1, &in, out_aux, out_cap, &out_n);
    if (out_cap < 12) {
        assert(rc != 0);
    } else {
        assert(rc == 0);
        verify_auxv_invariants(out_aux, out_n, out_cap, &in);
    }
    return 0;
}

#ifdef FUZZ_STANDALONE
#include <stdio.h>

static uint64_t xs_state = 0x123456789abcdef0ULL;
static uint64_t xs_next(void) {
    uint64_t x = xs_state;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    return (xs_state = x);
}

int main(void) {
    uint8_t buf[512];
    for (int iter = 0; iter < 10000; iter++) {
        size_t len = 16 + (size_t)(xs_next() % (sizeof(buf) - 16));
        for (size_t i = 0; i < len; i++) buf[i] = (uint8_t)(xs_next() & 0xff);
        LLVMFuzzerTestOneInput(buf, len);
    }
    printf("PASS fuzz_static_run_auxv standalone (10000 runs)\n");
    return 0;
}
#endif
