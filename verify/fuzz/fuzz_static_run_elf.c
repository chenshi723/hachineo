/*
 * Harness 1: libFuzzer + ASan + UBSan harness for android/native/static-run.c
 * Targets ELF64 header, PT_LOAD / PT_PHDR / PT_INTERP / PT_GNU_STACK validation,
 * integer overflow protection, W^X enforcement, and 16KB page congruence/non-overlap.
 *
 * Supports both libFuzzer (-fsanitize=fuzzer,address,undefined) and deterministic
 * standalone regression (-DFUZZ_STANDALONE -fsanitize=address,undefined).
 */
#include <assert.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#define STATIC_RUN_HOST_TEST
#include "../../android/native/static-run.c"

static void verify_plan_invariants(const StaticRunElfPlan *plan, uint64_t pgsz) {
    assert(plan->nloads >= 1 && plan->nloads <= SR_MAX_LOADS);
    assert(plan->at_phdr != 0 && plan->entry != 0);
    assert(plan->phent == sizeof(StaticRunPhdr));
    assert(plan->phnum >= 1 && plan->phnum <= SR_MAX_PHDRS);

    uint64_t mask = pgsz - 1ULL;
    int entry_found = 0;
    for (size_t i = 0; i < plan->nloads; i++) {
        const StaticRunLoadSeg *a = &plan->loads[i];
        assert(a->map_lo >= pgsz);
        assert(a->map_lo < a->map_hi);
        assert(a->map_hi <= SR_USER_VA_LIMIT);
        assert((a->map_lo & mask) == 0);
        assert((a->map_hi & mask) == 0);
        assert((a->p_vaddr & mask) == (a->p_offset & mask));
        assert(a->p_filesz <= a->p_memsz);
        assert(a->p_vaddr <= UINT64_MAX - a->p_memsz);
        assert(a->p_offset <= UINT64_MAX - a->p_filesz);
        assert((a->p_flags & (SR_PF_W | SR_PF_X)) != (SR_PF_W | SR_PF_X));
        if ((a->p_flags & SR_PF_X) &&
            plan->entry >= a->p_vaddr &&
            plan->entry < a->p_vaddr + a->p_filesz) {
            entry_found = 1;
        }
        for (size_t j = i + 1; j < plan->nloads; j++) {
            const StaticRunLoadSeg *b = &plan->loads[j];
            assert(a->map_hi <= b->map_lo || b->map_hi <= a->map_lo);
        }
    }
    assert(entry_found == 1);
}

static size_t synth_structured_elf(const uint8_t *in, size_t in_len, uint8_t *out, size_t out_cap) {
    if (out_cap < 1024 || in_len < 16) return 0;
    memset(out, 0, 1024);

    StaticRunEhdr eh;
    memset(&eh, 0, sizeof(eh));
    eh.e_ident[0] = 0x7f; eh.e_ident[1] = 'E'; eh.e_ident[2] = 'L'; eh.e_ident[3] = 'F';
    eh.e_ident[SR_EI_CLASS] = (in[0] & 7) ? SR_ELFCLASS64 : in[1];
    eh.e_ident[SR_EI_DATA]  = (in[0] & 8) ? SR_ELFDATA2LSB : in[2];
    eh.e_type      = (in[0] & 16) ? SR_ET_EXEC : (uint16_t)(in[3] & 7);
    eh.e_machine   = (in[0] & 32) ? SR_EM_AARCH64 : (uint16_t)in[4];
    eh.e_version   = 1;
    eh.e_phoff     = 64;
    eh.e_ehsize    = sizeof(StaticRunEhdr);
    eh.e_phentsize = sizeof(StaticRunPhdr);

    uint16_t nph = (uint16_t)((in[5] % 5) + 1);
    eh.e_phnum = nph;

    uint64_t base_va = 0x400000ULL + ((uint64_t)(in[6] & 0x0f) << 12);
    eh.e_entry = base_va + ((uint64_t)(in[7] & 0x3f) * 4ULL);

    StaticRunPhdr phs[5];
    memset(phs, 0, sizeof(phs));
    for (uint16_t i = 0; i < nph; i++) {
        uint8_t sel = (i < in_len - 8) ? in[8 + i] : (uint8_t)i;
        if (i == 0) {
            phs[i].p_type   = SR_PT_LOAD;
            phs[i].p_flags  = (sel & 1) ? (SR_PF_R | SR_PF_X) : (SR_PF_R | SR_PF_W | SR_PF_X);
            phs[i].p_offset = 0;
            phs[i].p_vaddr  = base_va;
            phs[i].p_filesz = 512;
            phs[i].p_memsz  = (sel & 2) ? 512 : 256;
            phs[i].p_align  = (sel & 4) ? 16384ULL : 4096ULL;
        } else if ((sel & 0x07) == 0) {
            phs[i].p_type   = SR_PT_LOAD;
            phs[i].p_flags  = SR_PF_R | SR_PF_W;
            phs[i].p_offset = (uint64_t)((sel >> 3) & 3) * 128ULL;
            phs[i].p_vaddr  = base_va + ((uint64_t)((sel >> 5) & 7) * 4096ULL) + phs[i].p_offset;
            phs[i].p_filesz = 128;
            phs[i].p_memsz  = 256;
            phs[i].p_align  = 16384ULL;
        } else if ((sel & 0x07) == 1) {
            phs[i].p_type   = SR_PT_PHDR;
            phs[i].p_flags  = SR_PF_R;
            phs[i].p_offset = 64;
            phs[i].p_vaddr  = (sel & 8) ? (base_va + 64) : 0xdead0000ULL;
            phs[i].p_filesz = (uint64_t)nph * sizeof(StaticRunPhdr);
            phs[i].p_memsz  = phs[i].p_filesz;
        } else if ((sel & 0x07) == 2) {
            phs[i].p_type   = SR_PT_INTERP;
        } else if ((sel & 0x07) == 3) {
            phs[i].p_type   = SR_PT_GNU_STACK;
            phs[i].p_flags  = (sel & 8) ? (SR_PF_R | SR_PF_W) : (SR_PF_R | SR_PF_W | SR_PF_X);
        } else {
            phs[i].p_type   = SR_PT_GNU_RELRO;
            phs[i].p_flags  = SR_PF_R;
        }
    }

    memcpy(out, &eh, sizeof(eh));
    memcpy(out + 64, phs, (size_t)nph * sizeof(StaticRunPhdr));
    return 1024;
}

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size < 2) return 0;
    uint64_t pgsz = (data[0] & 1) ? 16384ULL : 4096ULL;

    StaticRunElfPlan plan;
    int rc = static_run_parse_elf_buf(data + 1, size - 1, pgsz, &plan);
    if (rc == SR_OK) {
        verify_plan_invariants(&plan, pgsz);
    }

    if ((data[0] & 2) && size >= 17) {
        uint8_t synth[1024];
        size_t slen = synth_structured_elf(data + 1, size - 1, synth, sizeof(synth));
        if (slen > 0) {
            int src = static_run_parse_elf_buf(synth, slen, pgsz, &plan);
            if (src == SR_OK) {
                verify_plan_invariants(&plan, pgsz);
            }
        }
    }
    return 0;
}

#ifdef FUZZ_STANDALONE
#include <stdio.h>

static uint64_t xs_state = 0x9e3779b97f4a7c15ULL;
static uint64_t xs_next(void) {
    uint64_t x = xs_state;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    return (xs_state = x);
}

int main(void) {
    /* 1. Valid 16KB-aligned 2-segment ELF seed */
    uint8_t valid[1 + 1024];
    memset(valid, 0, sizeof(valid));
    valid[0] = 1; /* 16KB page */
    StaticRunEhdr eh;
    memset(&eh, 0, sizeof(eh));
    eh.e_ident[0] = 0x7f; eh.e_ident[1] = 'E'; eh.e_ident[2] = 'L'; eh.e_ident[3] = 'F';
    eh.e_ident[SR_EI_CLASS] = SR_ELFCLASS64;
    eh.e_ident[SR_EI_DATA]  = SR_ELFDATA2LSB;
    eh.e_type = SR_ET_EXEC;
    eh.e_machine = SR_EM_AARCH64;
    eh.e_version = 1;
    eh.e_entry = 0x400200ULL;
    eh.e_phoff = 64;
    eh.e_ehsize = sizeof(StaticRunEhdr);
    eh.e_phentsize = sizeof(StaticRunPhdr);
    eh.e_phnum = 2;

    StaticRunPhdr ph[2];
    memset(ph, 0, sizeof(ph));
    ph[0].p_type = SR_PT_LOAD; ph[0].p_flags = SR_PF_R | SR_PF_X;
    ph[0].p_offset = 0; ph[0].p_vaddr = 0x400000ULL;
    ph[0].p_filesz = 0x300; ph[0].p_memsz = 0x300; ph[0].p_align = 16384ULL;
    ph[1].p_type = SR_PT_LOAD; ph[1].p_flags = SR_PF_R | SR_PF_W;
    ph[1].p_offset = 0x300; ph[1].p_vaddr = 0x404300ULL;
    ph[1].p_filesz = 0x100; ph[1].p_memsz = 0x200; ph[1].p_align = 16384ULL;
    memcpy(valid + 1, &eh, sizeof(eh));
    memcpy(valid + 1 + 64, ph, sizeof(ph));

    StaticRunElfPlan p;
    assert(static_run_parse_elf_buf(valid + 1, 1024, 16384ULL, &p) == SR_OK);
    verify_plan_invariants(&p, 16384ULL);
    LLVMFuzzerTestOneInput(valid, sizeof(valid));

    /* 2. Deterministic mutation loop */
    uint8_t mut[1025];
    for (int iter = 0; iter < 10000; iter++) {
        memcpy(mut, valid, sizeof(mut));
        mut[0] = (uint8_t)(xs_next() & 0xff);
        int flips = (int)(xs_next() % 8) + 1;
        for (int f = 0; f < flips; f++) {
            size_t idx = (size_t)(xs_next() % sizeof(mut));
            mut[idx] ^= (uint8_t)(xs_next() & 0xff);
        }
        size_t sz = (xs_next() & 7) ? sizeof(mut) : (size_t)(xs_next() % sizeof(mut));
        LLVMFuzzerTestOneInput(mut, sz);
    }
    printf("PASS fuzz_static_run_elf standalone (10001 runs)\n");
    return 0;
}
#endif
